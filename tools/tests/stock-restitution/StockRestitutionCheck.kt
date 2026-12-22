package wayzer.lib
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import wayzer.lib.MdtStorage.StockV2Accounts as A
import wayzer.lib.MdtStorage.StockV2Positions as P
import wayzer.lib.MdtStorage.StockV2State as S
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Synthetic H2 fixture only. No external DB URL or credentials are accepted. */
fun main(){
    Database.connect("jdbc:h2:mem:rest-test;MODE=MySQL;DB_CLOSE_DELAY=-1","org.h2.Driver")
    val uid="account:1"
    val old=Instant.parse("2025-01-01T01:00:00Z")
    val w=listOf("2025-01-01T00:00:00Z","2025-01-02T00:00:00Z",StockV2Restitution.SOURCE)
    val t=StockV2Restitution
    fun cmd(vararg args:String)=t.command(args.toList(),"console")
    fun checkText(s:String,k:String){check(k in s){"missing [$k]: $s"}}
    fun state()=transaction { Triple(S.selectAll().where { S.id eq "global" }.single()[S.payoutPoolMdc],A.selectAll().single()[A.cashMdc],StockV2Restitution.Journal.selectAll().count()) }
    fun preview(id:Int)=t.command(listOf("preview","$id")+w,"console")
    fun token(id:Int)=Regex("[0-9a-f]{64}").find(preview(id))!!.value
    fun apply(id:Int,key:String)=t.command(listOf("apply","$id")+w+listOf(key,"NO-PRIOR-CREDIT"),"console")
    fun source(kind:String="LEVERAGE",side:String="LONG",margin:Long=3000,lev:Int=10,
               entry:Long=100000,close:Long=105000,status:String="CLOSED",gain:Long=288,payout:Long=3288,fee:Long=3,
               note:String="受全服水池封顶",ts:Instant=old)=transaction{
        P.insertAndGetId { it[P.uid]=uid;it[P.symbol]="SYNTH";it[P.kind]=kind;it[P.side]=side;it[P.marginMdc]=margin
            it[P.leverage]=lev;it[P.entryPriceMilli]=entry;it[P.closePriceMilli]=close;it[P.status]=status;it[P.realizedPnlMdc]=gain
            it[P.payoutMdc]=payout;it[P.feeMdc]=fee;it[P.note]=note;it[P.settledAt]=ts }.value
    }
    transaction { SchemaUtils.create(A,S,P,StockV2Restitution.Journal);S.insert { it[id]="global";it[payoutPoolMdc]=300 }
        A.insert {it[id]=uid;it[cashMdc]=0} }
    val leveraged=source()
    // This historic replay can never debit/credit the later staff pool, even with a lookalike source.
    val lookalike=source()
    transaction {
        S.insert { it[id]="staff"; it[payoutPoolMdc]=777 }
        P.update({P.id eq lookalike}) { it[poolKey]="staff" }
    }
    checkText(preview(lookalike),"未找到原单")
    check("#$lookalike " !in t.command(listOf("scan")+w,"console"))
    checkText(apply(lookalike,token(leveraged)),"未找到原单")

    checkText(preview(leveraged),"待补 1107 MDC")
    checkText(preview(leveraged),"应得 1395")
    checkText(t.command(listOf("scan")+w,"console"),"1107 MDC")
    checkText(t.command(listOf("preview","$leveraged",w[0],w[0],w[2]),"console"),"未执行")
    checkText(t.command(listOf("preview","$leveraged",w[0],w[1],"bad"),"console"),"未执行")
    checkText(preview(999),"未找到原单")
    val short=source(side="SHORT",close=95000,status="AUTO_TP",note="受水池封顶")
    checkText(preview(short),"待补 1107 MDC")
    val limited=source(margin=3000,lev=50,close=120000,gain=2595,payout=5595,fee=405)
    // historical +100% gross cap=3000; levy=5+150+250=405; uncapped profit would be 30000.
    checkText(preview(limited),"足额结清")
    checkText(preview(source(status="LIQUIDATED",gain=-3000,payout=0,fee=0)),"不补")
    checkText(preview(source(close=100000,gain=-30,payout=2970,fee=30)),"不补")
    checkText(preview(source(note="无截付标注")),"人工核查")
    checkText(preview(source(fee=7)),"人工核查")
    checkText(preview(source(ts=Instant.parse(w[1]))),"非事故窗口")
    val spot=source(kind="SPOT_LOG",side="SELL",lev=1,margin=1300,entry=90000,close=130000,gain=100,payout=1000,fee=20)
    checkText(preview(spot),"待补 280 MDC")
    checkText(preview(source(kind="SPOT_LOG",side="SELL",lev=1,margin=1000,gain=0,payout=980,fee=20)),"足额结清")
    // The original console commands remain valid. All in-game forms fit 150 UTF-16 units,
    // even using both 10-digit Unix timestamps, Int.MAX_VALUE order ID and the full SHA-256 ticket.
    val shortW=listOf(Instant.parse(w[0]).epochSecond.toString(),Instant.parse(w[1]).epochSecond.toString(),"820f9ea")
    val k=token(leveraged)
    fun prefixed(args:List<String>)="/stockadmin comp "+args.joinToString(" ")
    val maxId=Int.MAX_VALUE.toString()
    val longest=listOf("apply",maxId)+shortW+listOf(k,"NO-PRIOR-CREDIT")
    check(shortW.take(2).all {it.length==10} && k.length==64 && prefixed(longest).length==144)
    listOf(listOf("scan")+shortW+maxId,listOf("preview",maxId)+shortW, listOf("show",maxId),
        listOf("undo",maxId,k,"CONFIRM-REVERSAL")).forEach {check(prefixed(it).length<=150)}
    val sp=t.command(listOf("preview","$leveraged")+shortW,"console")
    checkText(sp,k)
    checkText(t.command(listOf("scan")+shortW,"console"),"1107 MDC")
    checkText(t.command(listOf("preview","$leveraged")+shortW.take(2)+"820f9e","console"),"未执行")
    val diffW=listOf((shortW[0].toLong()-1).toString())+shortW.drop(1)
    checkText(t.command(listOf("apply","$leveraged")+diffW+listOf(k,"NO-PRIOR-CREDIT"),"console"),"预览不符")
    checkText(apply(leveraged,"wrong"),"预览不符")
    check(state()==Triple(300L,0L,0L))
    val x=Executors.newFixedThreadPool(4)
    val results=try{x.invokeAll((1..4).map{ Callable{t.command(listOf("apply","$leveraged")+shortW+listOf(k,"NO-PRIOR-CREDIT"),"console")} }).map{it.get()}}finally{x.shutdown()}
    check(results.count{"已补 1107 MDC 至模拟盘" in it}==1){results}
    check(state()==Triple(-807L,1107L,1L))
    val spotToken=token(spot)
    // In-memory fault injection after journal insert and pool update: account credit constraint fails.
    transaction {exec("ALTER TABLE MdtStockV2Accounts ADD CONSTRAINT testLimit CHECK (cash_mdc <= 1107)")}
    check(runCatching { apply(spot,spotToken) }.isFailure)
    check(state()==Triple(-807L,1107L,1L))
    transaction {exec("ALTER TABLE MdtStockV2Accounts DROP CONSTRAINT testLimit")}
    checkText(apply(spot,spotToken),"已补 280 MDC")
    check(state()==Triple(-1087L,1387L,2L))
    // Source pruned: journal is still the proof; duplicate requests never replace it.
    transaction {P.deleteWhere { org.jetbrains.exposed.sql.SqlExpressionBuilder.run { P.id eq leveraged } }}
    val undoKey=Regex("[0-9a-f]{64}").find(cmd("undo-preview","$leveraged"))!!.value
    checkText(cmd("undo","$leveraged",undoKey,"missing"),"未执行")
    transaction {A.update({ A.id eq uid }) {it[cashMdc]=500} }
    checkText(cmd("undo","$leveraged",undoKey,"CONFIRM-REVERSAL"),"模拟盘现金不足")
    check(state()==Triple(-1087L,500L,2L))
    transaction {A.update({ A.id eq uid }) {it[cashMdc]=1387} }
    checkText(cmd("undo","$leveraged",undoKey,"CONFIRM-REVERSAL"),"已冲正 1107")
    checkText(cmd("undo","$leveraged",undoKey,"CONFIRM-REVERSAL"),"不会重复扣款")
    checkText(apply(leveraged,k),"已冲正，不可再补")
    check(state()==Triple(20L,280L,3L))
    check(transaction { S.selectAll().where { S.id eq "staff" }.single()[S.payoutPoolMdc] }==777L)
    println("PASS: isolated historic ordinary-pool replay, historic caps, progressive tax, spot/leveraged/short, no fabricated repayments, evidence/attestation, "+
        "dry-run, 144-char client confirmation with full SHA-256 and canonical window, negative pool, concurrent idempotency, rollback, pruning and explicit safe reversal")
}
