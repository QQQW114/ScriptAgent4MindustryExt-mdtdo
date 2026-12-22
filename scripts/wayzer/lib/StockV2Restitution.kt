package wayzer.lib

import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.javatime.timestamp
import wayzer.lib.MdtStorage.StockV2Accounts as A
import wayzer.lib.MdtStorage.StockV2Positions as P
import wayzer.lib.MdtStorage.StockV2State as S
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.Instant

/** Frozen replay of the historic pool ceiling; not an alternate settlement or grant API. */
object StockV2Restitution {
    const val SOURCE = "820f9ea84840a961d393aa7163952652d42e13b0"
    private const val POLICY = "stock-v2:pool-cap-only:v1"
    private const val PAGE = 64
    // No cascading FK: original order rows are pruned; the journal must survive pruning.
    object Journal : Table("MdtStockV2Restitution") {
        val sourceId = integer("source_position_id")
        val operation = varchar("operation", 12)
        override val primaryKey = PrimaryKey(sourceId, operation)
        val uid = varchar("uid", MdtStorage.UID_LENGTH)
        val actor = varchar("actor", MdtStorage.UID_LENGTH)
        val rule = varchar("rule", 64)
        val provenance = text("source_attestation")
        val snapshot = text("source_snapshot")
        val delta = long("stock_cash_delta")
        val cashBefore = long("cash_before")
        val cashAfter = long("cash_after")
        val poolBefore = long("pool_before")
        val poolAfter = long("pool_after")
        val created = timestamp("created_at")
    }

    private data class Window(val start: Instant, val end: Instant, val hash: String) {
        init {
            require(hash == SOURCE) { "历史部署 SHA 不匹配，不能使用这一版本的结算口径" }
            require(start < end && !end.isAfter(Instant.now())) { "事故窗口必须为已结束的 UTC 时间段 [开始,结束)" }
        }
        override fun toString() = "$start/$end/$hash"
    }
    private data class Source(val id:Int, val uid:String, val symbol:String, val kind:String, val side:String,
        val lev:Int, val margin:Long, val entry:Long, val close:Long, val status:String, val realized:Long,
        val payout:Long, val fee:Long, val regret:Boolean, val refund:Long, val note:String, val settled:Instant?) {
        fun canonical() = fields(id, uid, symbol, kind, side, lev, margin, entry, close, status,
            realized, payout, fee, regret, refund, note, settled)
    }
    private data class Quote(val due:Long, val why:String)
    // Length-prefix fields, avoiding punctuation collisions in notes and human-readable snapshots.
    private fun fields(vararg values:Any?):String = values.joinToString("") { v ->
        val t = v?.toString().orEmpty(); "${t.length}:$t"
    }
    private fun digest(s:String):String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    // Fixed alias for this reviewed deployment only. Never accept an arbitrary Git prefix.
    private fun windowTime(s:String):Instant =
        if (s.length in 1..10 && s.all { it in '0'..'9' }) Instant.ofEpochSecond(s.toLong()) else Instant.parse(s)
    private fun window(args:List<String>, i:Int):Window {
        val sha = if (args[i+2] == "820f9ea") SOURCE else args[i+2]
        return Window(windowTime(args[i]),windowTime(args[i+1]),sha)
    }
    private fun read(r:ResultRow) = Source(r[P.id].value,r[P.uid],r[P.symbol],r[P.kind],r[P.side],r[P.leverage],
        r[P.marginMdc],r[P.entryPriceMilli],r[P.closePriceMilli],r[P.status],r[P.realizedPnlMdc],r[P.payoutMdc],
        r[P.feeMdc],r[P.regretUsed],r[P.regretRefundMdc],r[P.note],r[P.settledAt])
    private fun readOne(id:Int, lock:Boolean=false):Source {
        // This frozen policy predates the staff pool. Existing journals always reverse to global, even after pruning.
        val q=P.selectAll().where { (P.id eq id) and (P.poolKey eq "global") }
        return (if (lock) q.forUpdate() else q).firstOrNull()?.let(::read)
            ?: throw IllegalArgumentException("未找到原单（可能已裁剪）；只列待核，不补")
    }
    private fun levy(gross:Long):Long {
        if (gross == 0L) return 0L
        require(gross > 0L)
        // Historical rates; one ceil after summing all brackets, minimum 1 and never above gross.
        val cents = gross.coerceAtMost(500).toBigInteger() +
            (gross-500).coerceIn(0,1500).toBigInteger()*10.toBigInteger() +
            (gross-2000).coerceIn(0,8000).toBigInteger()*25.toBigInteger() +
            (gross-10000).coerceAtLeast(0).toBigInteger()*45.toBigInteger()
        return ((cents+99.toBigInteger())/100.toBigInteger()).longValueExact().coerceIn(1,gross)
    }
    private fun quote(o:Source,w:Window):Quote {
        fun no(s:String)=Quote(0L,s)
        if (o.settled == null || o.settled < w.start || o.settled >= w.end) return no("非事故窗口内的已结算单")
        if (o.status == "OPEN" || o.status == "LIQUIDATED" || o.realized<0 || o.regret || o.refund!=0L)
            return no("未结、强平、正常亏损或后悔卡记录：不补")
        if (!MdtStorage.isPersistentAccountUid(o.uid) || o.margin<0 || o.fee<0 || o.payout<0) return no("人工核查：字段异常")
        val delta = when(o.kind) {
            "SPOT_LOG" -> {
                if (o.status!="CLOSED" || o.side!="SELL" || o.fee>o.margin || o.realized>o.payout)
                    return no("人工核查：现货原账不自洽")
                Math.subtractExact(o.margin-o.fee,o.payout)
            }
            "LEVERAGE" -> {
                if (o.status !in setOf("CLOSED","AUTO_TP","EXPIRED") || o.side !in setOf("LONG","SHORT") ||
                    o.lev !in 2..100 || o.margin<=0 || o.entry<=0 || o.close<=0 || o.payout<o.margin ||
                    o.payout-o.margin!=o.realized) return no("人工核查：杠杆原账不自洽")
                val m=o.margin.toBigDecimal()
                val signed=(if (o.side=="SHORT") o.entry-o.close else o.close-o.entry).toBigDecimal()
                val raw=m.multiply(o.lev.toBigDecimal()).multiply(signed)
                    .divide(o.entry.toBigDecimal(), 0, RoundingMode.HALF_UP)
                if (raw.signum()<=0) return no("无正毛利：不补")
                val lim=if (o.lev>20) m else m.multiply(BigDecimal("1.5")).setScale(0,RoundingMode.DOWN)
                val gross=raw.min(lim).longValueExact() // preserve historical per-position cap
                val priorGross=Math.addExact(o.realized,o.fee)
                if (priorGross>gross || levy(priorGross)!=o.fee) return no("人工核查：原税费、回款或成本不一致")
                gross-levy(gross)-o.realized
            }
            else -> return no("不支持该订单类型")
        }
        if (delta<0) return no("人工核查：实付超过该版应付")
        if (delta==0L) return no("足额结清：不补")
        if (!o.note.contains("受全服水池封顶") && !o.note.contains("受水池封顶"))
            return no("人工核查：差额 $delta，但旧封顶凭证缺失")
        return Quote(delta,"原单水池截断；按原等级毛利上限及原税率")
    }
    private fun qSafe(o:Source,w:Window) = try { quote(o,w) } catch (_:ArithmeticException) { Quote(0,"人工核查：金额溢出") }
    private fun token(o:Source,w:Window,q:Quote) = digest(fields(POLICY,w,o.canonical(),q.due))
    private fun journal(id:Int,op:String):ResultRow? = Journal.selectAll()
        .where { (Journal.sourceId eq id) and (Journal.operation eq op) }.firstOrNull()
    private fun status(id:Int):String? {
        val r=journal(id,"CREDIT") ?: return null
        val u=journal(id,"REVERSAL")
        return "#$id ${r[Journal.uid]} 已补 ${r[Journal.delta]} MDC（${r[Journal.created]}）；" +
            if(u==null) "未冲正" else "已冲正，不可再补"
    }
    private fun showQuote(o:Source,w:Window):String {
        status(o.id)?.let { return it }
        val q=qSafe(o,w)
        val srcNet=if(o.kind=="SPOT_LOG") o.payout else o.realized
        return "#${o.id} ${o.uid} ${o.kind}/${o.status} ${o.settled}，实际净额 $srcNet，" +
            "待补 ${q.due} MDC（${q.why}）" + if(q.due>0)
            "，按原规则应得 ${Math.addExact(srcNet,q.due)}，核对码 ${token(o,w,q)}" else ""
    }
    private fun lockPool(poolFloorMdc:Long,todayKey:String):Long =
        if (todayKey.isNotBlank()) MdtStorage.lockStockV2StateForRestitutionInTx(poolFloorMdc,todayKey)
        else S.selectAll().where { S.id eq "global" }.forUpdate().firstOrNull()?.get(S.payoutPoolMdc)
            ?: throw IllegalArgumentException("全服水池未初始化")
    private fun lockCash(uid:String):Long {
        require(MdtStorage.lockStockAccountLifecycleInTx(uid)) { "账号不存在或已注销" }
        return A.selectAll().where { A.id eq uid }.forUpdate().firstOrNull()?.get(A.cashMdc)
            ?: throw IllegalArgumentException("模拟盘账户不存在；不自动建号")
    }
    private fun post(id:Int,uid:String,actor:String,op:String,reason:String,snapshot:String,
        delta:Long,cash:Long,pool:Long) {
        val nCash=Math.addExact(cash,delta); val nPool=Math.subtractExact(pool,delta)
        require(nCash>=0) { "模拟盘现金不足，拒绝冲正，不扣主钱包" }
        val ts=Instant.now()
        Journal.insert {
            it[sourceId]=id; it[operation]=op; it[Journal.uid]=uid; it[Journal.actor]=actor
            it[rule]=POLICY; it[provenance]=reason; it[Journal.snapshot]=snapshot; it[Journal.delta]=delta
            it[cashBefore]=cash; it[cashAfter]=nCash; it[poolBefore]=pool; it[poolAfter]=nPool; it[created]=ts
        }
        check(S.update({ S.id eq "global" }) { it[payoutPoolMdc]=nPool; it[updatedAt]=ts }==1)
        check(A.update({ A.id eq uid }) { it[cashMdc]=nCash; it[updatedAt]=ts }==1)
    }
    private val help="comp scan <起UTC> <止UTC> <部署SHA> [afterID] | preview <单ID> <起UTC> <止UTC> <部署SHA> | " +
        "apply <单ID> <起UTC> <止UTC> <部署SHA> <原核对码> NO-PRIOR-CREDIT | show <单ID> | " +
        "undo-preview <单ID> | undo <单ID> <冲正核对码> CONFIRM-REVERSAL。游戏内请用 Unix 秒和 820f9ea，核对码保留64位。须先核实范围、版本及既往人工补发；默认不发放。"
    /** Caller must enforce stockMarket permission + core 4 / console for every mode, on the IO dispatcher. */
    fun command(args:List<String>,actor:String,poolFloorMdc:Long=1_000L,todayKey:String=""):String {
        val mode=args.firstOrNull() ?: return help
        return try {
            require(actor.isNotBlank() && actor.length<=MdtStorage.UID_LENGTH)
            when(mode) {
                "scan" -> {
                    require(args.size in 4..5) { help }; val w=window(args,1)
                    val after=if(args.size==5) args[4].toInt() else 0; require(after>=0)
                    MdtStorage.inTransaction {
                        val page=P.selectAll().where { (P.id greater after) and (P.poolKey eq "global") }.orderBy(P.id to SortOrder.ASC).limit(PAGE+1).toList()
                        val rows=page.take(PAGE).map(::read); val matched=rows.filter {
                            val t=it.settled; t!=null && t>=w.start && t<w.end
                        }
                        val text=matched.mapNotNull { o ->
                            val q=qSafe(o,w)
                            if(q.due==0L && !q.why.startsWith("人工核查")) null
                            else status(o.id) ?: "#${o.id} ${o.uid}: ${q.due} MDC (${q.why})"
                        }
                        "仅保留每人最近30笔，缺失请核原始备份；只读，本页：\n" +
                            text.joinToString("\n").ifEmpty { "无待补或待核项" } +
                            if(page.size>PAGE) "\n下一页 afterID=${rows.last().id}" else "\n本次扫描结束"
                    }
                }
                "show" -> { require(args.size==2){help}; val id=args[1].toInt()
                    MdtStorage.inTransaction { status(id) ?: "#$id 无本模块补偿记录（不代表没有人工补过）" } }
                "preview","apply" -> {
                    val apply=mode=="apply"; require(args.size==(if(apply) 7 else 5)){help}
                    val id=args[1].toInt(); require(id>0); val w=window(args,2)
                    if(apply) require(args[6]=="NO-PRIOR-CREDIT"){"须核实部署与重复人工补偿后明确确认"}
                    MdtStorage.inStockTransaction {
                        if(!apply) return@inStockTransaction showQuote(readOne(id),w)
                        val pool=lockPool(poolFloorMdc,todayKey); status(id)?.let { return@inStockTransaction it }
                        val first=readOne(id); val cash=lockCash(first.uid); val o=readOne(id,true)
                        require(o.uid==first.uid){"原单变化，请重做预览"}
                        val q=qSafe(o,w); require(q.due>0){q.why}; require(token(o,w,q)==args[5]){"预览不符，请重审"}
                        post(id,o.uid,actor,"CREDIT",fields(w,args[5],args[6]),o.canonical(),q.due,cash,pool)
                        "#$id 已补 ${q.due} MDC 至模拟盘；没有修改主钱包、当日/5h收益或累计积分"
                    }
                }
                "undo-preview","undo" -> {
                    val apply=mode=="undo"; require(args.size==(if(apply) 4 else 2)){help}
                    val id=args[1].toInt()
                    MdtStorage.inStockTransaction {
                        val pool=if(apply) lockPool(poolFloorMdc,todayKey) else 0L
                        val r=journal(id,"CREDIT") ?: return@inStockTransaction "无补偿可冲正"
                        if(journal(id,"REVERSAL")!=null) return@inStockTransaction "已冲正，不会重复扣款"
                        val uid=r[Journal.uid]; val amount=r[Journal.delta]
                        val key=digest(fields(POLICY,"reverse",id,uid,amount,r[Journal.provenance],r[Journal.snapshot]))
                        if(!apply) return@inStockTransaction "#$id $uid 可申请冲正 $amount MDC（只从模拟盘退回公共池），核对码 $key"
                        require(args[2]==key && args[3]=="CONFIRM-REVERSAL"){"冲正确认不匹配"}
                        post(id,uid,actor,"REVERSAL",fields("explicit reversal",key),r[Journal.snapshot],-amount,lockCash(uid),pool)
                        "#$id 已冲正 $amount MDC，原分录保留"
                    }
                }
                else -> help
            }
        } catch (e:IllegalArgumentException) { "未执行："+(e.message ?: "参数错误") }
          catch (_:java.time.DateTimeException) { "未执行：请用 UTC Unix 秒或 ISO 时间，例如 2026-12-01T00:00:00Z" }
          catch (_:ArithmeticException) { "未执行：金额溢出，请人工核查" }
    }
}
