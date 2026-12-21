// Integration tests. Synthetic H2 only; pool ownership is an input on NEW exposures,
// never on close/settlement. Changing trust after entry must not move money.
private val ordinary = M.StockPool.NORMAL
private val staff = M.StockPool.STAFF
private fun fundOf(p:M.StockPool)=M.loadStockV2MarketSnapshot().poolState(p).payoutPoolMdc
private fun writePool(p:M.StockPool,amount:Long){M.inTransaction{check(S.update({S.id eq p.key}){it[payoutPoolMdc]=amount}==1)}}
private fun rankOf(i:Int,rank:String){M.inTransaction{check(M.TrustProfiles.update({M.TrustProfiles.id eq "account:"+i}){it[manualLevelCode]=rank}==1)}}
private fun fixture(tag:String,n:Long,s:Long){
 fresh2("part_"+tag,n)
 M.inTransaction{SchemaUtils.create(*M.tables())}
 writePool(staff,s)
}
private fun placeIn(i:Int,p:M.StockPool,lev:Int=2,margin:Long=500,ttl:Long=50)=M.openStockV2LeveragePosition(
 "account:"+i,"A","LONG",lev,margin,0.85,0,0,ttl,0,true,{gatePolicy},tm,"192.0.2."+i,0,pool=p)
private fun purchaseIn(p:M.StockPool,shares:Long=1)=M.executeStockV2SpotBuy(uid,"A",shares,1000,0,pol,tm,"192.0.2.1",pool=p)
private fun regretIn(id:Int)=M.applyStockV2RegretCard(uid,id,false,pol,86400,{_,_,_->600},{_,_,_->20},false,null,60,1000,day,tm,"192.0.2.1")

// Record only financial state, not incidental lock/refresh timestamps.
private fun financialFingerprint():List<Any> = M.inTransaction {
 val account=A.selectAll().where{A.id eq uid}.single()
 val trust=M.TrustProfiles.selectAll().where{M.TrustProfiles.id eq uid}.single()
 val pools=S.selectAll().orderBy(S.id to SortOrder.ASC).map{listOf(it[S.id].value,it[S.payoutPoolMdc],it[S.totalBurnedMdc],it[S.totalRecycledMdc],it[S.totalDailyInjectedMdc])}
 val h=M.StockV2Holdings;val holdings=h.selectAll().orderBy(h.id to SortOrder.ASC).map{listOf(it[h.id].value,it[h.shares],it[h.avgCostMilli],it[h.poolKey])}
 val positions=P.selectAll().orderBy(P.id to SortOrder.ASC).map{listOf(it[P.id].value,it[P.status],it[P.marginMdc],it[P.poolKey])}
 listOf(account[A.cashMdc],trust[M.TrustProfiles.currentPoints],account[A.planTier],account[A.planCycle],account[A.quotaTradeEvents],account[A.debtOpenEvents5h],holdings,positions,pools)
}

private fun partitionChecks(){
 fixture("expiry",-4000,-9000)
 rankOf(2,"3++")
 val one=placeIn(1,ordinary,margin=500,ttl=1); val two=placeIn(2,staff,margin=250,ttl=1)
 check(one.ok && two.ok)
 rankOf(1,"3++");rankOf(2,"3+")
 val ev=pulse(160000).settlements.associateBy{it.positionId}
 val x=ev.getValue(one.positionId);val y=ev.getValue(two.positionId)
 test("one shared pulse expires both offline positions against their original pool after role changes",
   ev.size==2,x.status=="EXPIRED",y.status=="EXPIRED",x.realizedPnlMdc==585L,y.realizedPnlMdc==300L-calcLeverageProfitTax(300L),
   cash2(1)==100000L+x.realizedPnlMdc,cash2(2)==100000L+y.realizedPnlMdc,
   fundOf(ordinary)==-4000L-x.realizedPnlMdc,fundOf(staff)==-9000L-y.realizedPnlMdc)
 check(pulse(null).settlements.isEmpty())
 fixture("debt",4000,-9000);rankOf(2,"4-")
 val s=placeIn(2,staff,lev=11,margin=10);val n=placeIn(1,ordinary,lev=11,margin=10)
 test("management debt alone cannot limit ordinary leverage",!s.ok,n.ok,cash2(2)==100000L)
 writePool(ordinary,-4000);writePool(staff,9000)
 val n2=placeIn(3,ordinary,lev=11,margin=10);rankOf(4,"4");val s2=placeIn(4,staff,lev=11,margin=10)
 test("ordinary debt alone cannot limit staff leverage",!n2.ok,s2.ok,cash2(3)==100000L)
 fixture("cross-limit",-4000,-9000)
 val strict=wayzer.lib.StockV2DebtRisk.Policy(symbolGrossCapMdc=1500)
 fun hard(i:Int,sym:String,p:M.StockPool,margin:Long)=M.openStockV2LeveragePosition("account:"+i,sym,"LONG",10,margin,0.85,0,0,50,0,true,{gatePolicy},tm,"192.0.2."+i,0,strict,pool=p)
 rankOf(2,"3++");val inN=hard(1,"A",ordinary,150);val inS=hard(2,"A",staff,150)
 rankOf(1,"3++");val shared=hard(1,"B",staff,101)
 test("matching symbol debt caps are pool-local; role switch cannot bypass personal gross cap",inN.ok,inS.ok,!shared.ok,cash2(1)==99850L,cash2(2)==99850L)
 fixture("turnover-transfer",-4000,-9000)
 val p1=placeIn(1,ordinary,10,250);check(p1.ok);pulse(null);check(exit2(1,p1.positionId).ok)
 rankOf(1,"3++");val p2=placeIn(1,staff,10,250);check(p2.ok);pulse(null);check(exit2(1,p2.positionId).ok)
 rankOf(1,"3+");val history=hist2(1);val third=placeIn(1,ordinary,10,1)
 test("personal rolling 5h debt-open quota survives closing and changing pool twice",!third.ok,hist2(1)==history)
 fixture("spot",-2000,-7000)
 check(purchaseIn(ordinary,2).ok)
 rankOf(1,"3++");val c=cash2(1);val cross=purchaseIn(staff)
 test("promotion cannot average a new pool into an existing spot lot",!cross.ok,cash2(1)==c)
 pulse(110000);val a=sell()
 test("selling one share of inherited lot debits original pool only",a.ok,a.payoutMdc==108L,fundOf(ordinary)==-2008L,fundOf(staff)==-7000L,!purchaseIn(staff).ok)
 val b=sell();check(b.ok);val afterOld=fundOf(ordinary);check(purchaseIn(staff).ok)
 rankOf(1,"3+");val crossDown=purchaseIn(ordinary);pulse(100000);val z=sell()
 test("after old shares exhausted a fresh staff lot can open and close after demotion",!crossDown.ok,z.ok,
    afterOld== -2016L,fundOf(ordinary)==afterOld,fundOf(staff)==-7000L+110L-z.payoutMdc,purchaseIn(ordinary).ok)
 fixture("manual",-20,-4000);rankOf(1,"3++");val live=placeIn(1,staff);check(live.ok)
 rankOf(1,"3+");pulse(160000);val exit=exit2(1,live.positionId)
 test("manual close after demotion pays precisely once from original staff pool",exit.ok,!exit2(1,live.positionId).ok,
   exit.realizedPnlMdc==585L,cash2(1)==100585L,fundOf(staff)==-4585L,fundOf(ordinary)==-20L)
 fixture("insurance",5000,-20)
 val loser=log("LEVERAGE","LONG",2,3000,100000,80000,-1200,1800,0,"loss fixture")
 M.inTransaction{P.update({P.id eq loser}){it[poolKey]=staff.key};A.update({A.id eq uid}){it[pnlEvents5h]="";it[freeRegretLeft]=1}}
 val prev=cash2(1)
 test("demoted account cannot draw a staff loss refund from a solvent ordinary pool",!regretIn(loser).ok,cash2(1)==prev,fundOf(ordinary)==5000L,fundOf(staff)==-20L)
 writePool(staff,2000);writePool(ordinary,-400)
 val returned=regretIn(loser)
 test("old staff loss refund uses only historical positive staff pool and is not duplicated",returned.ok,returned.refundMdc==600L,
   cash2(1)==prev+600L,fundOf(staff)==1400L,fundOf(ordinary)==-400L,!regretIn(loser).ok)
 fixture("sub",89,-30);rankOf(1,"3++")
 M.setStockPoolRefillOverride("console",60,pool=staff)
 val membership=M.purchaseStockV2Subscription(uid,"GO","DAY",86400,{100L},0,false,"3++",true,60,1000,day,tm,"192.0.2.1",100L,pool=staff)
 val snap=M.loadStockV2MarketSnapshot()
 test("subscription first retires selected pool debt then splits remainder, other pool unaffected",membership.ok,
   fundOf(ordinary)==89L,fundOf(staff)==42L,snap.poolState(staff).totalBurnedMdc==28L,snap.poolState(ordinary).totalBurnedMdc==0L)
 fixture("race",-5000,-10000);rankOf(2,"3++");val high=placeIn(2,staff);check(high.ok)
 pulse(null);price(160000)
 val preMid=Instant.parse("2025-11-10T15:59:59Z");val postMid=preMid.plusSeconds(1);val d=M.shanghaiDateString(postMid)
 check(M.shanghaiDateString(preMid)==day && d=="2025-11-11")
 val latch=java.util.concurrent.CountDownLatch(1)
 val workers=Executors.newFixedThreadPool(3)
 val seen:Long
 try {
   val adj=workers.submit(Callable{latch.await();M.setStockPoolBalance("audit-race",-20000,1000,postMid,staff)})
   val daily=workers.submit(Callable{latch.await();M.ensureStockV2Initialized(emptyList(),1000,d)})
   val close=workers.submit(Callable{latch.await();M.closeStockV2LeveragePosition("account:2",high.positionId,::calcLeverageProfitTax,60,1000,d,tm,"192.0.2.2",{_,_,_,_->""})})
   latch.countDown()
   val trade=close.get();check(trade.ok && trade.realizedPnlMdc==585L);daily.get();seen=adj.get()
 } finally {workers.shutdownNow()}
 val finalStaff=if(seen== -9000L) -20585L else -20000L
 // Simulate a process reconnect: use a new Exposed Database, same live in-memory DB, no account setup or extra funds.
 DBApi.db.value=Database.connect("jdbc:h2:mem:stage2_part_race;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",driver="org.h2.Driver",user="sa",password="")
 repeat(2){M.ensureStockV2Initialized(emptyList(),1000,d)}
 M.ensureStockV2Initialized(emptyList(),1000,day)
 val auditOk=M.inTransaction{
    val tab=M.StockV2PoolBalanceAudit;val row=tab.selectAll().single()
    val g=M.StockV2PoolDailyGrants;val receipts=g.selectAll().associateBy{it[g.id].value}
    row[tab.poolKey]==staff.key && row[tab.beforeMdc]==seen && row[tab.afterMdc]==-20000L && row[tab.actorUid]=="audit-race" &&
      receipts.keys==setOf(day,"staff:"+day,d,"staff:"+d) &&
      receipts.getValue("staff:"+d)[g.beforeMdc]== -10000L && receipts.getValue("staff:"+d)[g.afterMdc]== -9000L
 }
 test("Shanghai midnight grant + actual close + manual set serialize; reconnect/stale packet never duplicate either receipt",seen in setOf(-9000L,-9585L),
   fundOf(staff)==finalStaff,fundOf(ordinary)==-4000L,auditOk,cash2(2)==100585L)
 // Simulate a confirmation that was valid before a real DB role update. Run all
 // three entry routes with the SAME stale group. An already-bound exit stays legal.
 for((stale,fresh) in listOf(ordinary to staff,staff to ordinary)){
   fixture("stale_"+stale.key,4000,4000)
   rankOf(1,if(stale==ordinary)"3+" else "3++")
   val oldLever=placeIn(1,stale)
   check(oldLever.ok && purchaseIn(stale).ok)
   rankOf(1,if(fresh==ordinary)"3+" else "3++")
   fun matches(raw:String?)= when(raw){"3++","4-","4"->stale==staff;"1","2","3","3+"->stale==ordinary;else->false}
   val before=financialFingerprint()
   val rejectedBuy=M.executeStockV2SpotBuy(uid,"B",1,1000,0,pol,tm,"192.0.2.1",pool=stale,poolMatchesRole=::matches)
   val buyClean=financialFingerprint()==before
   val rejectedLev=M.openStockV2LeveragePosition(uid,"B","LONG",2,100,0.85,0,0,50,0,true,{gatePolicy},tm,"192.0.2.1",pool=stale,poolMatchesRole=::matches)
   val leverageClean=financialFingerprint()==before
   val rejectedSub=M.purchaseStockV2Subscription(uid,"GO","DAY",86400,{100L},0,false,null,true,60,1000,day,tm,"192.0.2.1",100L,pool=stale,poolMatchesRole=::matches)
   val subClean=financialFingerprint()==before
   test("stale "+stale.key+" confirmation: updated trust rank blocks spot, leverage and plan before any value moves",
       !rejectedBuy.ok,!rejectedLev.ok,!rejectedSub.ok,buyClean,leverageClean,subClean,listOf(rejectedBuy.message,rejectedLev.message,rejectedSub.message).all{it.contains("身份等级已变化")})
   pulse(110000)
   check(sell().ok && exit2(1,oldLever.positionId).ok)
   val accepted=M.executeStockV2SpotBuy(uid,"B",1,1000,0,pol,tm+2,"192.0.2.1",pool=fresh,poolMatchesRole={raw->if(fresh==staff)raw=="3++" else raw=="3+"})
   test("freshly recomputed role can trade after old "+stale.key+" exposure is closed",accepted.ok)
 }
 fixture("first_margin",-500,-2200);rankOf(2,"3++");val nextDay="2025-11-11"
 fun firstLev(i:Int,p:M.StockPool)=M.openStockV2LeveragePosition("account:"+i,"A","LONG",11,10,0.85,0,0,50,0,true,{gatePolicy},tm,"192.0.2."+i,pool=p,todayKey=nextDay)
 val rescued=firstLev(1,ordinary);val debtLeft=firstLev(2,staff)
 test("new-day first margin order evaluates its own post-grant balance",rescued.ok,!debtLeft.ok,
    fundOf(ordinary)==500L,fundOf(staff)==-1200L,cash2(1)==99990L,cash2(2)==100000L)
 M.ensureStockV2Initialized(emptyList(),1000,nextDay)
 test("normal init after first margin day rollover cannot double grant",fundOf(ordinary)==500L,fundOf(staff)==-1200L)
 fixture("legacyComp",2050,500);rankOf(1,"4-")
 val id=log("LEVERAGE","LONG",2,3000,100000,110000,288,3288,3,"（受全服水池封顶）")
 val t=Instant.now().epochSecond
 val w=listOf((t-1000).toString(),(t-5).toString(),R.SOURCE)
 fun invoke(vararg args:String)=R.command(args.toList(),"console",1000,day)
 fun token(out:String)=Regex("[a-f0-9]{64}$").find(out)?.value?:error(out)
 val code=token(invoke("preview",id.toString(),*w.toTypedArray()))
 val c0=cash2(1);invoke("apply",id.toString(),*w.toTypedArray(),code,"NO-PRIOR-CREDIT")
 test("historical shortfall on promoted account charged once to legacy ordinary pool",cash2(1)==c0+297L,
   fundOf(ordinary)==1753L,fundOf(staff)==500L)
 val undo=token(invoke("undo-preview",id.toString()))
 // Position retention is only 30 rows; a rolled-back reimbursement must consult its journal.
 M.inTransaction{check(P.deleteAll()==1)}
 rankOf(1,"4");invoke("undo",id.toString(),undo,"CONFIRM-REVERSAL")
 test("reversal after upgrade and position pruning returns to exact original pool",cash2(1)==c0,fundOf(ordinary)==2050L,fundOf(staff)==500L)
}
