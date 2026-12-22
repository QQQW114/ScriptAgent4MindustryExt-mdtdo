// Appended to the harness so it sees the exact production tax callbacks extracted by run.py.
// Fixture never accepts a DB URL, credentials, or a real address.
private val gatePolicy = M.StockV2TierPolicy(5000000,5000000,100,500,20,true,3)
private fun fresh2(tag:String,initPool:Long) {
 DBApi.db.value=Database.connect("jdbc:h2:mem:stage2_"+tag+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",driver="org.h2.Driver",user="sa",password="")
 M.inTransaction {
   SchemaUtils.create(M.Accounts,M.TrustProfiles,S,A,P,Y,M.StockV2Holdings,M.StockV2PoolDailyGrants,M.StockV2PoolRatioAudit,M.StockV2PersonalRiskAudit,M.StockV2OpeningPauseAudit)
   for(i in 1..4) {
    M.Accounts.insert{it[username]="fixture"+i;it[passwordHash]="not-a-password"}
    M.TrustProfiles.insert {it[id]="account:"+i;it[currentPoints]=500000}
   }
 }
 for(i in 1..4) check(M.transferStockV2CashIn("account:"+i,100000,false,null,{500000},tm,"127.0.0.1").ok)
 M.ensureStockV2Initialized(listOf("A","B","C","D").map{M.StockV2SymbolSeed(it,it,"FREE",100000)},1000,day);setpool(initPool); M.configureStockV2PersonalRisk(1_000_000_000L, 0L)
}
private fun place2(i:Int=1,sym:String="A",direction:String="LONG",lev:Int=10,margin:Long=250,at:Long=tm,
  bps:Int=50,policy:wayzer.lib.StockV2DebtRisk.Policy=wayzer.lib.StockV2DebtRisk.Policy(),
  lifetime:Long=50,ip:String="192.0.2."+i) =
  M.openStockV2LeveragePosition("account:"+i,sym,direction,lev,margin,0.85,0,0,lifetime,0,true,{gatePolicy},at,ip,bps,policy)
private fun cash2(i:Int) = M.inTransaction { A.selectAll().where { A.id eq "account:"+i }.first()[A.cashMdc] }
private fun hist2(i:Int) = M.inTransaction { A.selectAll().where { A.id eq "account:"+i }.first()[A.debtOpenEvents5h] }
private fun exit2(i:Int,id:Int,at:Long=tm)=M.closeStockV2LeveragePosition("account:"+i,id,::calcLeverageProfitTax,60,1000,day,at,"192.0.2."+i,{_,_,_,_->""})
private fun phase2Checks() {
 val v=wayzer.lib.StockV2DebtRisk
 test("v2 tax combines progressive base + 50 bps before one ceil", v.profitTax(200,50)==3L,v.profitTax(201,50)==4L,v.profitTax(600,0)==15L,v.profitTax(600,50)==18L,v.profitTax(1,50)==1L)
 var last=0L; for(g in 1L..11000L){val n=g-v.profitTax(g,50);check(n>=last && n<=g);last=n}
 test("v2 net profit is monotone at all integer amounts through 11000",true)
 fresh2("freeze",0);val v1=place2(1,lev=2,margin=500,bps=0);val v2=place2(2,lev=2,margin=500,bps=50)
 check(v1.ok && v2.ok); price(160000);pulse(null);setpool(-10000)
 val c1=exit2(1,v1.positionId);val c2=exit2(2,v2.positionId)
 test("old and new contracts close into negative pool on originally agreed tax",c1.ok,c2.ok,c1.feeMdc==15L,c2.feeMdc==18L,c1.realizedPnlMdc==585L,c2.realizedPnlMdc==582L)
 fresh2("edge",0);val high=place2(1,lev=100,margin=500);val code=high.positionId
 val initialCash=cash2(1);setpool(-1);val denied=place2(2,lev=11,margin=20);val easy=place2(2,lev=5,margin=500)
 pulse(null);val done=exit2(1,code)
 test("zero permits legacy 100x; -1 rejects new 11x not 5x; old large position can exit",high.ok,!denied.ok,easy.ok,done.ok,cash2(1)==initialCash+done.payoutMdc,hist2(2).isEmpty())
 fresh2("limits",-20000);val a=place2(1,"A",lev=5,margin=300);check(a.ok);val no=place2(1,"B",lev=10,margin=101);val yes=place2(1,"B",lev=10,margin=100)
 test("all open nominal counts incl existing low leverage: 1500+1010 denied, +1000 allowed",!no.ok,yes.ok,hist2(1).isNotBlank())
 val crowd=M.loadStockV2MarketSnapshot()
 test("snapshot exposes absolute long notional per symbol",crowd.grossLongBySymbol["A"]==1500L,crowd.grossLongBySymbol["B"]==1000L,(crowd.grossShortBySymbol["A"]?:0)==0L)
 fresh2("symbolrace",-10000)
 val scoped=wayzer.lib.StockV2DebtRisk.Policy(symbolGrossCapMdc=2500)
 val es=Executors.newFixedThreadPool(2);val r=try {es.invokeAll(listOf(1,2).map{i->Callable{place2(i,"A",if(i==1)"LONG" else "SHORT",10,150,tm,50,scoped)}}).map{it.get()}}finally{es.shutdown()}
 test("negative-pool opposite-side cross-account admission checks gross atomically",r.count{it.ok}==1,cash2(1)+cash2(2)==199850L)
 fresh2("healthy-exposure",1000);val h=place2(1,"A","LONG",10,150,tm,50,scoped);check(h.ok);setpool(-1)
 val opposite=place2(2,"A","SHORT",10,150,tm,50,scoped)
 test("existing healthy high risk counts against later negative-pool symbol gross, without punishing original",!opposite.ok,cash2(2)==100000L)
 // Isolate the five-hour turnover contract: negative but above the separate debt admission line.
 fresh2("turnover",-10000);val p1=place2(at=tm);check(p1.ok);pulse(null);check(exit2(1,p1.positionId,tm+1).ok)
 val p2=place2(at=tm+2);check(p2.ok);pulse(null);check(exit2(1,p2.positionId,tm+3).ok)
 val hpre=hist2(1);val cpre=cash2(1);val pr=place2(at=tm+17999);val precheck=!pr.ok && cash2(1)==cpre && hist2(1)==hpre
 val expires=place2(at=tm+18000)
 test("closing does not free 5h nominal quota; failure side-effect free; exactly 5h expires",precheck,expires.ok)
 fresh2("spot",0);val buyOne=buy();check(buyOne.ok);setpool(-1)
 val bb=M.loadStockV2MarketSnapshot()
 pulse(200000);val sold=sell()
 test("spot holdings counted and normal exit with gains never blocked by debt",bb.spotSharesBySymbol["A"]==1L,sold.ok,sold.payoutMdc==198L,state().payoutPoolMdc<0)
 fresh2("double",0);val ip1="192.0.2.201";val f=place2(i=1,lev=10,margin=100,ip=ip1);check(f.ok)
 val ds=place2(i=1,direction="SHORT",lev=10,margin=100,ip=ip1);val ds2=place2(i=2,direction="SHORT",lev=10,margin=100,ip=ip1)
 test("existing same-account and shared-IP opposite exposure protections still active",!ds.ok,!ds2.ok)
 fresh2("snapshot",0);val first=place2(1,"A","LONG",10,200);val second=place2(2,"A","SHORT",10,200);check(first.ok&&second.ok)
 val all=M.loadStockV2MarketSnapshot()
 test("matched long/short remain two positive quantities even when signed net zero",all.grossLongBySymbol["A"]==2000L,all.grossShortBySymbol["A"]==2000L,(all.netLongBySymbol["A"]?:0)==0L)
 fresh2("auto-vintages",0);val oldAuto=place2(1,lev=2,margin=500,bps=0,lifetime=1);val newAuto=place2(2,lev=2,margin=500,bps=50,lifetime=1);check(oldAuto.ok && newAuto.ok)
 setpool(-10000);val au=pulse(160000).settlements.associateBy{it.positionId};val ao=au.getValue(oldAuto.positionId);val an=au.getValue(newAuto.positionId)
 test("expiration honors both contract vintages in debt exactly like manual close",au.size==2,ao.status=="EXPIRED",an.status=="EXPIRED",ao.feeMdc==15L,an.feeMdc==18L,ao.realizedPnlMdc==585L,an.realizedPnlMdc==582L,cash2(1)==100585L,cash2(2)==100582L)
 fresh2("auto-loss",0);val oldLoss=place2(1,lev=2,margin=500,bps=0,lifetime=1);val newLoss=place2(2,lev=2,margin=500,bps=50,lifetime=1);check(oldLoss.ok && newLoss.ok)
 setpool(-10000);val ls=pulse(90000).settlements.associateBy{it.positionId};val ol=ls.getValue(oldLoss.positionId);val nl=ls.getValue(newLoss.positionId)
 test("negative automatic PnL unaffected by new profit levy",ls.size==2,ol.realizedPnlMdc<0,ol.realizedPnlMdc==nl.realizedPnlMdc,ol.payoutMdc==nl.payoutMdc,ol.feeMdc==nl.feeMdc,cash2(1)==cash2(2))
}
