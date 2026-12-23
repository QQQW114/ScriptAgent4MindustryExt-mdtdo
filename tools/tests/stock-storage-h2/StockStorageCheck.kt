import wayzer.lib.MdtStorage as M
import wayzer.lib.MdtStorage.StockV2State as S
import wayzer.lib.MdtStorage.StockV2Accounts as A
import wayzer.lib.MdtStorage.StockV2Positions as P
import wayzer.lib.MdtStorage.StockV2Symbols as Y
import wayzer.lib.StockV2Restitution as R
import java.time.Instant
import org.jetbrains.exposed.sql.*
import coreLib.db.DBApi
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import java.math.BigDecimal
import java.math.RoundingMode
var n=0
fun test(t:String,vararg c:Boolean){check(c.all{it}){t+" "+c.toList()};n+=1;println("PASS $t")}
val uid="account:1"; val day="2025-11-10";val tm=Instant.now().epochSecond
val seed=M.StockV2SymbolSeed("A","A","FREE",100000)
val pol:(String)->M.StockV2TierPolicy = { M.StockV2TierPolicy(10000000,10000000,100,1000000,10,true,4) }
fun state()=M.loadStockV2MarketSnapshot().state
fun setpool(x:Long){M.inTransaction {S.update({S.id eq "global"}){it[payoutPoolMdc]=x}}}
fun price(m:Long){M.inTransaction{Y.update({Y.id eq "A"}){it[lastPriceMilli]=m;it[prevPriceMilli]=m}}}
fun cash()=M.inTransaction{A.selectAll().where{A.id eq uid}.first()[A.cashMdc]}
fun wallet()=M.inTransaction {M.TrustProfiles.selectAll().first()[M.TrustProfiles.currentPoints]}
fun pulse(p:Long?,d:String=day)=M.commitStockV2Pulse(if(p==null) emptyList() else listOf(M.StockV2PulseSymbolUpdate("A",p,p,p,p,p,p,p,d,"","","")),0,false,null,::calcLeverageProfitTax,60,1000,d,tm,{""},expectedPreviousPulse=state().pulseSeq)
fun buy()=M.executeStockV2SpotBuy(uid,"A",1,1000,0,pol,tm,"127.0.0.1")
fun sell()=M.executeStockV2SpotSell(uid,"A",1,::calcSpotSellFee,60,1000,day,tm,"127.0.0.1",{_,_,_->""})
fun open(side:String="LONG",lev:Int=2,margin:Long=3000,maxP:Long=99,tp:Int=0,sl:Int=0)=M.openStockV2LeveragePosition(uid,"A",side,lev,margin,0.85,tp,sl,maxP,0,true,pol,tm,"127.0.0.1",profitSurchargeBps=0).also{check(it.ok){it.message}}
fun close(id:Int)=M.closeStockV2LeveragePosition(uid,id,::calcLeverageProfitTax,60,1000,day,tm,"127.0.0.1",{_,_,_,_->""})
fun log(t:String,side:String,lev:Int,m:Long,entry:Long,close:Long,real:Long,out:Long,fee:Long,msg:String):Int=M.inTransaction{P.insertAndGetId{it[P.uid]="account:1";it[symbol]="A";it[kind]=t;it[P.side]=side;it[leverage]=lev;it[marginMdc]=m;it[entryPriceMilli]=entry;it[closePriceMilli]=close;it[status]="CLOSED";it[realizedPnlMdc]=real;it[payoutMdc]=out;it[feeMdc]=fee;it[note]=msg;it[settledAt]=Instant.now().minusSeconds(100)}}.value
fun together(size:Int,f:()->Any):List<Any>{val ex=Executors.newFixedThreadPool(size);return try{ex.invokeAll((1..size).map{Callable(f)}).map{it.get()}}finally{ex.shutdown()}}
fun main(args:Array<String>){
 if(args.contentEquals(arrayOf("--postgres"))){
   DBApi.withPostgresFixtures(::admissionChecks)
   println("PASS PostgreSQL admission checks: $n")
   return
 }
 require(args.isEmpty())
 checkMigration()
 DBApi.db.value=Database.connect("jdbc:h2:mem:stock_endtoend;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=8000",driver="org.h2.Driver",user="sa",password="")
 M.inTransaction {SchemaUtils.create(*M.tables()); M.Accounts.insert{it[username]="synthetic";it[passwordHash]="unusable"}; M.TrustProfiles.insert{it[id]=uid;it[currentPoints]=60000}}
 val funding=M.transferStockV2CashIn(uid,50000,false,null,{100000},tm,"127.0.0.1")
 test("fund account from fixture wallet",funding.ok,cash()==50000L,wallet()==10000)
 M.stockPoolPolicy(1000)
 test("seed day top up",M.ensureStockV2Initialized(listOf(seed),1000,day).state.payoutPoolMdc==1000L)
 M.configureStockV2PersonalRisk(1_000_000_000L, 0L)
 setpool(291)
 val oldCash=cash()
 val pos=open();test("same pulse early close rejected",!close(pos.positionId).ok);pulse(110000)
 val closed=close(pos.positionId)
 test("3000 margin @2x long100→110, pool291, manual full 585",closed.ok,closed.realizedPnlMdc==585L,closed.feeMdc==15L,cash()==oldCash+585,state().payoutPoolMdc== -294L)
 test("second close cannot pay twice",!close(pos.positionId).ok,cash()==oldCash+585)
 val b=state();pulse(null);test("empty pulse preserves negative balance",state().payoutPoolMdc==b.payoutPoolMdc)
 price(100000);setpool(291);val op=open("SHORT",2,3000,1)
 val ar=pulse(90000).settlements.single()
 test("short auto expires full positive settlement, no pool cap",ar.positionId==op.positionId,ar.status=="EXPIRED",ar.realizedPnlMdc==585L,state().payoutPoolMdc== -294L,wallet()==10000)
 price(100000);setpool(291);val hi=open("LONG",21,3000);price(130000);pulse(null);val c=close(hi.positionId)
 test("independent >20x cap retained even with debt",c.realizedPnlMdc==3000L-calcLeverageProfitTax(3000),c.feeMdc==calcLeverageProfitTax(3000))
 price(100000);val l=open("LONG",2,3000,1);setpool(-1000);val before=cash()
 val lo=pulse(1000).settlements.single()
 test("liquidation cannot debit more than margin",lo.positionId==l.positionId,lo.status=="LIQUIDATED",lo.payoutMdc==0L,cash()==before,wallet()==10000)
 price(100000);setpool(5);test("spot buy succeeds",buy().ok)
 test("spot unlock gate",!sell().ok);pulse(89000);val sb=state();val loss=sell()
 test("100 cost, 89 gross, tax1, actual88; recycle12 not13",loss.ok,loss.payoutMdc==88L,loss.feeMdc==1L,state().payoutPoolMdc==12L,state().totalBurnedMdc-sb.totalBurnedMdc==5L)
 price(100000);setpool(-3);check(buy().ok);pulse(89000);val pre=state();sell()
 test("debt crosses zero and remainder split",state().payoutPoolMdc==5L,state().totalRecycledMdc-pre.totalRecycledMdc==12L,state().totalBurnedMdc-pre.totalBurnedMdc==4L)
 price(100000);setpool(0);check(buy().ok);pulse(110000);val w=sell()
 test("spot pays full gross gain and recycles tax once",w.payoutMdc==108L,w.feeMdc==2L,state().payoutPoolMdc== -8L)
 M.setStockPoolRefillOverride("console",25);price(100000);setpool(2);check(buy().ok);pulse(89000);sell()
 test("4级 adjustable normal pct persisted and audited",state().refillRatioOverridePct==25,state().payoutPoolMdc==5L,M.inTransaction{M.StockV2PoolRatioAudit.selectAll().count()}==1L)
 test("bad pct rejected unchanged",runCatching{M.setStockPoolRefillOverride("console",101)}.isFailure,state().refillRatioOverridePct==25)
 price(100000);setpool(-100);check(buy().ok);pulse(89000);sell();test("override does not replace debt priority",state().payoutPoolMdc== -88L)

 price(100000);setpool(-88);val t1=open(tp=10);val tpEvt=pulse(110000).settlements.single()
 test("real pulse AUTO_TP pays full net when pool is negative",tpEvt.status=="AUTO_TP",tpEvt.positionId==t1.positionId,tpEvt.realizedPnlMdc==585L,state().payoutPoolMdc== -673L)
 price(100000);setpool(-88);val t2=open(sl=10);val slEvt=pulse(90000).settlements.single()
 test("real pulse AUTO_SL collects only net loss from margin",slEvt.status=="AUTO_SL",slEvt.positionId==t2.positionId,slEvt.realizedPnlMdc== -630L,slEvt.payoutMdc==2370L,state().payoutPoolMdc==135L)
 price(100000);setpool(291);val t3=open();pulse(110000);val beforeR=cash()
 val race=together(2){close(t3.positionId)}.map{it as M.StockV2TradeResult}
 test("two real manual closes: one cash grant, one denial",race.count{it.ok}==1,cash()==beforeR+3585L,state().payoutPoolMdc== -294L)
 price(100000);setpool(0);check(buy().ok);setpool(Long.MIN_VALUE+50);pulse(200000);val beforeOverflow=cash()
 test("unrepresentable pool debit aborts transaction, leaves holdings and cash untouched",runCatching{sell()}.isFailure,state().payoutPoolMdc==Long.MIN_VALUE+50,cash()==beforeOverflow,M.inTransaction{M.StockV2Holdings.selectAll().count()}==1L)
 setpool(0);check(sell().ok)
 setpool(-88)
 val loser=log("LEVERAGE","LONG",2,3000,100000,80000,-1200,1800,0,"loss fixture")
 M.inTransaction{A.update({A.id eq uid}){it[pnlEvents5h]="";it[freeRegretLeft]=1}}
 val no=M.applyStockV2RegretCard(uid,loser,false,pol,86400,{_,_,_->600},{_,_,_->20},false,null,60,1000,day,tm,"127.0.0.1")
 test("regret refund denied on negative without erasing debt",!no.ok,no.message.contains("水池"),state().payoutPoolMdc== -88L,M.inTransaction{A.selectAll().first()[A.freeRegretLeft]}==1)
 setpool(-3000)
 together(3){M.ensureStockV2Initialized(emptyList(),1000,"2025-11-11").state.payoutPoolMdc}
 test("three concurrent daily refreshes +1000 once, debt intact",state().payoutPoolMdc== -2000L,M.inTransaction{M.StockV2PoolDailyGrants.selectAll().count()}==4L,state().totalDailyInjectedMdc==2000L)
 pulse(null,day);test("backdated packet does not reopen old day",state().payoutPoolMdc== -2000L)
 M.ensureStockV2Initialized(emptyList(),1000,"2025-11-15");test("no backlog after skipped days",state().payoutPoolMdc== -1000L,state().totalDailyInjectedMdc==3000L)
 setpool(1400);M.ensureStockV2Initialized(emptyList(),1000,"2025-11-16");test("positive pool also receives fixed +1000 daily grant",state().payoutPoolMdc==2400L,state().totalDailyInjectedMdc==4000L)
 val at=Instant.now().epochSecond;val past=Instant.ofEpochSecond(at-1000).toString();val end=Instant.ofEpochSecond(at-3).toString();val win=listOf(past,end,R.SOURCE);val shortW=listOf((at-1000).toString(),(at-3).toString(),R.SOURCE.take(7))
 val id=log("LEVERAGE","LONG",2,3000,100000,110000,288,3288,3,"（受全服水池封顶）")
 val ident=id.toString();val pv=R.command(listOf("preview",ident)+win,"console");val code=Regex("[a-f0-9]{32,64}$").find(pv)?.value ?: error(pv)
 val bef=cash();val p0=state().payoutPoolMdc; val apply=listOf("apply",ident)+shortW+listOf(code,"NO-PRIOR-CREDIT")
 val longest=(listOf("/stockadmin","comp","apply",Int.MAX_VALUE.toString())+shortW+listOf(code,"NO-PRIOR-CREDIT")).joinToString(" ");test("game client 150 char ceiling, long/compact bind same timestamp/window",longest.length<=150,pv==R.command(listOf("preview",ident)+shortW,"console"),code.length==64)
 test("preview 297 shortfall is read-only",pv.contains("待补 297"),cash()==bef)
 val inv=R.command(listOf("apply",ident)+win+listOf("000","NO-PRIOR-CREDIT"),"console")
 test("invalid compensation token rejected",inv.contains("未执行"),cash()==bef)
 together(3){R.command(apply,"console")}; val jour=R.Journal
 test("three concurrent compensations credit once",cash()==bef+297L,state().payoutPoolMdc==p0-297L,M.inTransaction{jour.selectAll().count()}==1L,wallet()==10000)
 val rkey=Regex("[a-f0-9]{32,64}$").find(R.command(listOf("undo-preview",ident),"console"))!!.value
 val undo=listOf("undo",ident,rkey,"CONFIRM-REVERSAL");together(2){R.command(undo,"console")};val repeat=R.command(apply,"console")
 test("reversal once and reapply is impossible",cash()==bef,state().payoutPoolMdc==p0,M.inTransaction{jour.selectAll().count()}==2L,repeat.contains("已冲正"))
 val ns=log("LEVERAGE","LONG",2,3000,100000,104850,288,3288,3,"（受全服水池封顶）")
 test("same 3000 and legitimate 288 is not reimbursed",R.command(listOf("preview",ns.toString())+win,"console").contains("足额"))
 val lost=log("LEVERAGE","LONG",2,3000,100000,110000,288,3288,3,"no evidence")
 test("no cap evidence and pruned orders go to manual review",R.command(listOf("preview",lost.toString())+win,"console").contains("人工核查"),R.command(listOf("preview","200000")+win,"console").contains("未找到"))
 manualPoolChecks()
 refundAndCostChecks()
 phase2Checks()
 println("ALL $n groups PASS")
}

// Exercise the production storage transaction against synthetic H2 data only.
private fun manualPoolChecks() {
 val log = M.StockV2PoolBalanceAudit
 val grants = M.StockV2PoolDailyGrants
 val t = Instant.parse("2098-08-07T15:59:59Z") // crosses Shanghai midnight one second later
 fun set(value:Long, at:Instant=t, actor:String="console") = M.setStockPoolBalance(actor,value,1000,at)
 fun audits() = M.inTransaction { log.selectAll().count() }
 fun grantCount() = M.inTransaction { grants.selectAll().count { !it[grants.id].value.startsWith("staff:") }.toLong() }
 val before=state(); val oldCash=cash(); val oldWallet=wallet(); val count=grantCount()
 val previous=set(-5000)
 val a=M.inTransaction { log.selectAll().single() }
 test("absolute negative target: due day grant first, separate adjustment audit",previous==before.payoutPoolMdc+1000,
    a[log.beforeMdc]==previous,a[log.afterMdc]== -5000L,a[log.actorUid]=="console",a[log.changedAt]==t,
    state().payoutPoolMdc== -5000L,grantCount()==count+1,state().totalDailyInjectedMdc==before.totalDailyInjectedMdc+1000)
 val after=state()
 test("manual balance alone does not change player assets, normal ratio or burn/recycle",
    oldCash==cash(),oldWallet==wallet(),after.refillRatioOverridePct==before.refillRatioOverridePct,
    after.totalBurnedMdc==before.totalBurnedMdc,after.totalRecycledMdc==before.totalRecycledMdc)
 val zero=set(0,actor=uid)
 val positive=set(270)
 M.ensureStockV2Initialized(emptyList(),1000,M.shanghaiDateString(t))
 test("zero and positive are absolute, including same-day refresh",zero== -5000L,positive==0L,state().payoutPoolMdc==270L,
    audits()==3L,grantCount()==count+1)
 val limit=M.STOCK_POOL_MANUAL_LIMIT
 val valid=set(limit)==270L && set(-limit)==limit
 val next=t.plusSeconds(1)
 val rejected=listOf(Long.MIN_VALUE,-limit-1,limit+1,Long.MAX_VALUE).all{runCatching{set(it,next)}.isFailure}
 test("signed boundaries; invalid amount and actor do not consume today's grant",valid,rejected,
    runCatching{set(4,next,"")}.isFailure,runCatching{set(4,next,"a".repeat(M.UID_LENGTH+1))}.isFailure,
    state().payoutPoolMdc== -limit,audits()==5L,grantCount()==count+1)
 val fresh=set(600,next)
 test("Shanghai rollover applies only ordinary fixed grant before setting level",fresh== -limit+1000,state().payoutPoolMdc==600L,
    grantCount()==count+2,state().totalDailyInjectedMdc==before.totalDailyInjectedMdc+2000)
 val seq=java.util.concurrent.atomic.AtomicInteger()
 val old=together(3){set((100+seq.incrementAndGet()).toLong(),next)}.map{it as Long}
 val rows=M.inTransaction {log.selectAll().where { log.afterMdc inList listOf(101L,102L,103L) }.orderBy(log.id to SortOrder.ASC).toList()}
 val final=state().payoutPoolMdc
 test("concurrent settings form one serial audit chain without rewriting grant history",old.distinct().size==3,
    rows.size==3 && rows.first()[log.beforeMdc]==600L && rows.zipWithNext().all{(l,r)->l[log.afterMdc]==r[log.beforeMdc]} &&
      rows.last()[log.afterMdc]==final,grantCount()==count+2,audits()==9L)
 // Force the journal INSERT to fail in the synthetic DB; both the balance and the pending day must roll back.
 M.inTransaction { exec("ALTER TABLE MdtStockV2PoolBalanceAudit ADD CONSTRAINT test_reject_444 CHECK (balance_after <> 444)") }
 val nextDay=next.plusSeconds(86400)
 val err=runCatching{set(444,nextDay)}.isFailure
 test("audit insertion failure rolls back both manual set and new-day grant",err,state().payoutPoolMdc==final,
    grantCount()==count+2,audits()==9L,state().totalDailyInjectedMdc==before.totalDailyInjectedMdc+2000)
}

private fun refundAndCostChecks() {
 fixture("reserved_refunds",100,1000)
 val loss=log("LEVERAGE","LONG",2,3000,100000,80000,-1200,1800,0,"synthetic normal-pool loss")
 M.inTransaction { A.update({A.id eq uid}){it[freeRegretLeft]=1;it[pnlEvents5h]=""} }
 check(placeIn(2,ordinary,lev=2,margin=100).ok)
 fun refund(paid:Boolean)=M.applyStockV2RegretCard(uid,loss,paid,pol,86400,{_,_,_->600},{_,_,_->20},false,null,60,1000,day,tm,"192.0.2.1",allowanceForPool={50})
 val stamp=financialFingerprint()
 test("reserved pool balance cannot fund free or paid refunds; zero charge and no card consumed",
      !refund(false).ok,!refund(true).ok,financialFingerprint()==stamp,
      M.inTransaction{A.selectAll().where{A.id eq uid}.single()[A.freeRegretLeft]}==1)
 writePool(ordinary,180)
 val cashBefore=cash2(1);val paid=refund(true);val free=refund(false)
 test("free card uses only uncommitted positive balance; a lower paid quote must not charge",
      !paid.ok,free.ok,free.refundMdc==80L,cash2(1)==cashBefore+80L,fundOf(ordinary)==100L,fundOf(staff)==1000L)
 fixture("fractional_cost",5000,5000)
 price(10150L);check(purchaseIn(ordinary,3).ok);pulse(null);price(10000L)
 fun part()=M.executeStockV2SpotSell(uid,"A",1,{_,_->0},60,1000,day,tm,"192.0.2.1",{_,_,_->""})
 val a=part();val b=part()
 val bar=M.StockV2PulseSymbolUpdate("A",10000,10000,0,0,0,10000,10000,day,"","","")
 M.commitStockV2Pulse(listOf(bar),0,false,null,::calcLeverageProfitTax,60,1000,day,tm,{""},expectedPreviousPulse=state().pulseSeq)
 val terminalLoss=M.inTransaction{P.selectAll().where{(P.uid eq uid) and (P.side eq "VOID")}.single()[P.realizedPnlMdc]}
 test("fractional book cost is allocated once over partial sales then full delisting",
      a.ok,b.ok,terminalLoss==-11L,a.realizedPnlMdc+b.realizedPnlMdc+terminalLoss==-11L,
      cash2(1)==100000L-31L+20L)
}
