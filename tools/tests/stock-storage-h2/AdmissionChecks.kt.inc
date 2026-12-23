// Shared admission contract for synthetic H2 and local PostgreSQL fixtures.
private fun admissionChecks() {
 val risk=wayzer.lib.StockV2DebtRisk
 val bounds=risk.priceBounds(100_000L)
 val bySymbol=EVENT_SCRIPTS.groupBy { it.symbol }
 test("all 24 stories remain selectable with zero mean impulse per symbol",
     bySymbol.size==8,EVENT_SCRIPTS.size==24,bySymbol.values.all { stories ->
       val weights=eventWeights(stories)
       weights.all { it>0 } && stories.zip(weights).sumOf { (e,w) -> (e.minBps+e.maxBps)*w }==0
     })
 val near=299_999L
 val cap=naturalLogCap(near,bounds.high)
 val up=kotlin.math.exp(eventLogImpulse(near,bounds.high,0.0,1200,1200))
 val down=kotlin.math.exp(eventLogImpulse(near,bounds.high,0.0,-1200,1200))
 test("one tick below the ceiling preserves symmetric headroom, at the ceiling quotes can retreat",
     cap>0.0,kotlin.math.abs(near*kotlin.math.exp(cap)-bounds.high)<1e-8,
     up>1.0,near*up<=bounds.high+1e-8,kotlin.math.abs(up+down-2.0)<1e-14,
     naturalLogCap(bounds.high,bounds.high)>0.0)
 // Independently integrate exp(clamp(x)) instead of repeating the closed-form offset.
 for (limit in listOf(0.3,0.025,cap)) {
   val width=0.28*0.95
   val integral=(0 until 100_000).sumOf { i ->
     val raw=width*((i+0.5)/50_000-1.0)
     kotlin.math.exp(raw.coerceIn(-limit,limit))
   } / 100_000
   test("scaled and clipped log return preserves expected price at cap $limit",
        kotlin.math.abs(integral/exactUniformCosh(width,limit)-1.0)<1e-10)
 }
 test("fractional tick liquidation ties round once for both directions",
     risk.liquidationPriceMilli(1_100L,"SHORT",100,0.75)==1_108L,
     risk.liquidationPriceMilli(1_000_200L,"SHORT",100,0.75)==1_007_702L,
     risk.liquidationPriceMilli(1_000_200L,"LONG",100,0.75)==992_699L)
 test("old range is traversable and upper quote remains bounded",
      bounds.low==0L,bounds.high==300_000L,risk.naturalClose(45_000L,-0.10,0.5,bounds.high)==40_718L,
      risk.naturalClose(45_000L,0.10,0.5,bounds.high)==49_733L,
      risk.naturalClose(300_000L,0.10,0.5,bounds.high)==300_000L,
      risk.naturalClose(risk.naturalClose(100_000L,0.25,0.5,bounds.high),-0.25,0.5,bounds.high) in 99_999L..100_001L)
 test("last positive pricing tick can naturally close at zero; zero is absorbing",
      risk.naturalClose(1L,-0.2,0.9,bounds.high)==0L,risk.naturalClose(1L,-0.2,0.1,bounds.high)==1L,
      risk.naturalClose(0L,0.5,0.0,bounds.high)==0L)
 test("admission uses both persisted closes with inclusive directional guards",
      !bounds.admits("LONG",45_000,1_000),bounds.admits("LONG",1_001,1_001),
      !bounds.admits("SHORT",285_000,284_999),bounds.admits("SHORT",284_999,284_999),
      !bounds.admits("SHORT",1_000,1_000),bounds.admits("SHORT",1_001,1_001),
      !bounds.admits("SHORT",bounds.low,bounds.low),
      !bounds.admits("SHORT",1_000,0),!bounds.admits("LONG",1_000,0))
 val huge=risk.priceBounds(Long.MAX_VALUE)
 val maxLiq=8_762_203_435_012_037_016L // floor(95% of Long.MAX_VALUE)
 test("95 percent liquidation threshold stays exact for a saturated upper bound",
      huge.high==Long.MAX_VALUE,huge.admitsShortLiquidation(maxLiq),!huge.admitsShortLiquidation(maxLiq+1),
      !huge.admitsShortLiquidation(0L),risk.liquidationPriceMilli(Long.MAX_VALUE,"SHORT",2,0.85)==Long.MAX_VALUE)
 fun quote(p:Long,v:Long,sym:String="A"){M.inTransaction{Y.update({Y.id eq sym}){it[lastPriceMilli]=p;it[prevPriceMilli]=v}}}
 fun lever(i:Int=1,p:M.StockPool=ordinary,margin:Long=100,side:String="LONG",allowance:Long=30000,which:String="A",ttl:Long=50)=
     M.openStockV2LeveragePosition("account:"+i,which,side,2,margin,0.85,0,0,ttl,0,true,{gatePolicy},tm,"192.0.2."+i,
        0,pool=p,poolDebtAllowanceMdc=allowance)
 fun spot(i:Int=1,p:M.StockPool=ordinary,n:Long=1,b:Long=30000,which:String="A")=
     M.executeStockV2SpotBuy("account:"+i,which,n,1000,0,pol,tm,"192.0.2."+i,pool=p,poolDebtAllowanceMdc=b)
 fixture("risk_admission",-100,3000)
 val first=lever(allowance=250);check(first.ok)
 val left=financialFingerprint();val another=lever(i=2,allowance=250);val after=financialFingerprint()
 test("exact pool budget fits, next commitment rejected, other pool independent",!another.ok,another.message.contains("预算"),
     left==after,lever(i=2,p=staff,allowance=250).ok)
 pulse(null);val exited=exit2(1,first.positionId);check(exited.ok)
 test("closing an existing position releases only its own risk reserve",lever(i=3,allowance=260).ok)
 fixture("risk_stop",-250,0)
 val prev=financialFingerprint();val block1=lever(allowance=250);val block2=spot(b=250)
 test("debt ceiling rejects spot and even low leverage without moving money",!block1.ok,!block2.ok,
     block1.message.contains("警戒线"),prev==financialFingerprint(),spot(i=2,p=staff,b=250).ok)
 fixture("risk_spot",0,0)
 check(spot(b=395).ok);quote(110_000,100_000)
 test("weighted replacement lot is counted once, including all remaining shares",spot(b=395).ok)
 val pre=financialFingerprint()
 test("hidden cross-symbol spot obligation cannot exceed aggregate risk",!spot(which="B",b=410).ok,pre==financialFingerprint())
 fixture("risk_race",0,0)
 val calls=java.util.concurrent.atomic.AtomicInteger()
 val opens=together(2){lever(i=calls.incrementAndGet(),allowance=200)}.map{it as M.StockV2TradeResult}
 test("pooled reservations serialize across accounts",opens.count{it.ok}==1,
     opens.count{it.message.contains("预算")}==1,cash2(1)+cash2(2)==199900L)
 fixture("risk_edge",0,0);quote(45_000,50_000)
 test("quote at the former 45 percent floor allows ordinary new spot",spot().ok)
 quote(1100,1000);val hold=financialFingerprint()
 test("one inside-band close is not enough to re-open long, short, or spot",!lever(i=2).ok,!lever(i=2,side="SHORT").ok,!spot().ok,hold==financialFingerprint())
 quote(1100,1100);test("two clear closes admit long",lever(i=2).ok)
 quote(285000,284999);test("near upper band blocks only new shorts",!lever(i=3,side="SHORT").ok,lever(i=3).ok)
 quote(240_000,240_000);val beforeLiqCap=financialFingerprint()
 val liqBlock=lever(i=4,side="SHORT")
 test("short whose liquidation exceeds 95 percent upper bound is rejected without moving money",
      !liqBlock.ok,liqBlock.message.contains("强平价"),beforeLiqCap==financialFingerprint(),lever(i=4).ok)
 fixture("risk_zero",1000,1000)
 val long=lever(i=1);val short=lever(i=2,p=staff,side="SHORT")
 check(long.ok&&short.ok&&spot(i=3,n=3).ok&&spot(i=4,p=staff,n=2).ok)
 // Preserve an unrelated open lot, which must not be swept on A's delisting.
 check(spot(i=4,p=staff,n=1,which="B").ok)
 val beforeSpot=listOf(cash2(3),cash2(4))
 val drop=M.StockV2PulseSymbolUpdate("A",100000,100000,0,0,0,100000,100000,day,"1:100000:100000:0:0","abs:200000","")
 fun commit(u:M.StockV2PulseSymbolUpdate,prev:Long=state().pulseSeq)=M.commitStockV2Pulse(
     listOf(u),0,false,null,::calcLeverageProfitTax,60,1000,day,tm,{""},expectedPreviousPulse=prev)
 val priorSeq=state().pulseSeq
 val events=commit(drop,priorSeq).settlements.associateBy{it.positionId}
 val tax=calcLeverageProfitTax(150L)
 test("zero close settles opposing leverage once at their original pools", events.size==2,
      events.getValue(long.positionId).status=="LIQUIDATED",events.getValue(long.positionId).payoutMdc==0L,
      events.getValue(short.positionId).status=="DELISTED",events.getValue(short.positionId).closePriceMilli==0L,
      events.getValue(short.positionId).payoutMdc==250L-tax,cash2(1)==99900L,cash2(2)==100150L-tax)
 val h=M.StockV2Holdings
 fun lotCount(sym:String)=M.inTransaction {h.selectAll().where{h.symbol eq sym}.count()}
 fun spotVoids()=M.inTransaction {P.selectAll().where{(P.symbol eq "A") and (P.kind eq "SPOT_LOG") and (P.status eq "DELISTED")}.map{
     listOf(it[P.poolKey],it[P.listingGeneration],it[P.realizedPnlMdc],it[P.payoutMdc],it[P.feeMdc])}.toSet()}
 val voids=spotVoids()
 test("all offline spot accounts are written off once without a second debit; accrual follows each original pool",
      voids==setOf(listOf(ordinary.key,1L,-300L,0L,0L),listOf(staff.key,1L,-200L,0L,0L)),
      listOf(cash2(3),cash2(4))==beforeSpot,lotCount("A")==0L,lotCount("B")==1L,
      fundOf(ordinary)==1240L,fundOf(staff)==1000L+120L-150L+tax*60/100)
 val captured=financialFingerprint()
 val dated=drop.copy(openMilli=100000,highMilli=200000,lowMilli=100000,closeMilli=200000,lastPriceMilli=200000)
 test("old sequence rejected, fresh sequence during halt cannot resurrect or pay twice",
      runCatching{commit(dated,priorSeq)}.isFailure,commit(dated).settlements.isEmpty(),spotVoids()==voids,
      !exit2(1,long.positionId).ok,!exit2(2,short.positionId).ok,captured==financialFingerprint())
 val quote=M.ensureStockV2Initialized(listOf(seed),1000,day).symbols.single{it.symbol=="A"}
 val stoppedAt=checkNotNull(quote.delistedAt)
 test("during cooldown no old risk returns, unrelated symbol remains open",
      quote.lastPriceMilli==0L && quote.drawQueueCompact.isEmpty(),!M.updateStockV2DrawQueue("A","abs:100000"),
      !spot().ok,!lever(i=2,p=staff,side="SHORT").ok,!lever().ok,spot(which="B",b=500).ok)
 test("full 30 minute wait, then one relist regardless of pulse count",M.relistDueStockV2Symbols(stoppedAt.plusSeconds(1799).plusMillis(999))==0,
      M.relistDueStockV2Symbols(stoppedAt.plusSeconds(1800))==1,M.relistDueStockV2Symbols(stoppedAt.plusSeconds(1801))==0)
 val reopened=M.loadStockV2MarketSnapshot().symbols.single{it.symbol=="A"}
 val guarded=financialFingerprint(); val beforeOldBar=state().pulseSeq
 test("relisting starts at original face value and old confirmations cannot trade, redraw or update it",
      reopened.listingGeneration==2L,reopened.lastPriceMilli==seed.basePriceMilli,reopened.prevPriceMilli==seed.basePriceMilli,
      reopened.dayOpenMilli==seed.basePriceMilli,reopened.barsCompact.isEmpty(),reopened.drawQueueCompact.isEmpty(),reopened.delistedAt==null,
      !spot().ok,!lever().ok,!M.updateStockV2DrawQueue("A","abs:170000",1),!M.updateStockV2DrawQueue("A","",1),
      runCatching{commit(dated,beforeOldBar)}.isFailure,state().pulseSeq==beforeOldBar,guarded==financialFingerprint(),spotVoids()==voids)
 M.inTransaction { A.update({A.id eq uid}){it[freeRegretLeft]=1;it[pnlEvents5h]=""} }
 val rejectedRefund=regretIn(long.positionId)
 test("old-period refund cannot consume a free card or payer funds after relisting",
      !rejectedRefund.ok,rejectedRefund.message.contains("上期"),guarded==financialFingerprint(),
      M.inTransaction{A.selectAll().where{A.id eq uid}.single()[A.freeRegretLeft]}==1)
 val fresh=M.executeStockV2SpotBuy("account:3","A",1,1000,0,pol,tm,"192.0.2.3",pool=ordinary,expectedGeneration=2L)
 val oldSell=M.executeStockV2SpotSell("account:3","A",1,::calcSpotSellFee,60,1000,day,tm,"192.0.2.3",{_,_,_->""},bypassUnlockPulse=true,expectedGeneration=1L)
 test("fresh listing can be purchased but stale sell cannot touch it",fresh.ok,!oldSell.ok,lotCount("A")==1L,spotVoids()==voids)
 val generations=M.loadStockV2MarketSnapshot().symbols.associate{it.symbol to it.listingGeneration}
 fun liveQueues()=M.loadStockV2MarketSnapshot().symbols.associate{it.symbol to it.drawQueueCompact}
 check(M.updateStockV2DrawQueue("A","abs:140000",2L))
 check(M.updateStockV2DrawQueue("B","abs:130000",generations.getValue("B")))
 val queued=liveQueues()
 val staleClear=M.clearAllStockV2DrawQueues(generations+("A" to 1L))
 val afterStale=liveQueues()
 test("stale global draw clear refuses every queue; fresh global clear succeeds for all",
      !staleClear,afterStale==queued,M.clearAllStockV2DrawQueues(generations),liveQueues().values.all{it.isEmpty()})
 // Direct admin delist & immediate relist (bypassing 30m cooldown while preserving generation & archive guards).
 test("force relist rejects already-listed symbol and stale generation",
      !M.forceRelistStockV2Symbol("A").ok,!M.forceRelistStockV2Symbol("A",expectedGeneration=1L).ok)
 val genBeforeForceDelist=M.loadStockV2MarketSnapshot().symbols.single{it.symbol=="A"}.listingGeneration
 val bBeforeForceDelist=M.loadStockV2MarketSnapshot().symbols.single{it.symbol=="B"}
 val forceDrop=M.StockV2PulseSymbolUpdate("A",seed.basePriceMilli,seed.basePriceMilli,0,0,0,seed.basePriceMilli,seed.basePriceMilli,day,"9:100000:100000:0:0","","收盘归零，标的已退市",genBeforeForceDelist)
 commit(forceDrop)
 val bAfterForceDelist=M.loadStockV2MarketSnapshot().symbols.single{it.symbol=="B"}
 val delistedA=M.loadStockV2MarketSnapshot().symbols.single{it.symbol=="A"}
 test("single-symbol admin delist leaves other symbols untouched and sets delistedAt",
      delistedA.lastPriceMilli==0L && delistedA.delistedAt!=null,
      bAfterForceDelist.lastPriceMilli==bBeforeForceDelist.lastPriceMilli && bAfterForceDelist.listingGeneration==bBeforeForceDelist.listingGeneration)
 val delistedTime=checkNotNull(delistedA.delistedAt)
 val staleForceRelist=M.forceRelistStockV2Symbol("A",expectedGeneration=genBeforeForceDelist-1L,asOf=delistedTime.plusSeconds(1))
 val immediateRelist=M.forceRelistStockV2Symbol("A",expectedGeneration=genBeforeForceDelist,asOf=delistedTime.plusSeconds(1))
 val relistedA=M.loadStockV2MarketSnapshot().symbols.single{it.symbol=="A"}
 val repeatRelist=M.forceRelistStockV2Symbol("A",asOf=delistedTime.plusSeconds(2))
 test("force relist bypasses 30m cooldown, increments generation, resets price, and rejects repeats",
      !staleForceRelist.ok,immediateRelist.ok,immediateRelist.listingGeneration==genBeforeForceDelist+1L,
      relistedA.listingGeneration==genBeforeForceDelist+1L,relistedA.lastPriceMilli==seed.basePriceMilli,
      relistedA.delistedAt==null,relistedA.barsCompact.isEmpty(),!repeatRelist.ok)
 // Dynamic new stock symbol creation via 4-level console.
 test("create stock validates code, name, price, tier, and rejects duplicates",
      !M.createStockV2Symbol("1BAD","错码",10_000L,"FREE").ok,
      !M.createStockV2Symbol("SILC","[red]坏名",10_000L,"FREE").ok,
      !M.createStockV2Symbol("SILC","低价",500L,"FREE").ok,
      !M.createStockV2Symbol("SILC","错档",10_000L,"VIP").ok,
      !M.createStockV2Symbol("A","重复",10_000L,"FREE").ok)
 val created=M.createStockV2Symbol("silc","硅晶科技",50_000L,"free",asOf=delistedTime.plusSeconds(5))
 val createdRec=M.loadStockV2MarketSnapshot().symbols.single{it.symbol=="SILC"}
 val buyCreated=M.executeStockV2SpotBuy("account:3","SILC",1,1000,0,pol,tm,"192.0.2.3",pool=ordinary,expectedGeneration=1L)
 test("created stock appears in snapshot, starts at base price gen=1, rejects duplicate, and is tradable",
      created.ok,created.symbol=="SILC",createdRec.name=="硅晶科技",createdRec.basePriceMilli==50_000L,
      createdRec.lastPriceMilli==50_000L,createdRec.listingGeneration==1L,
      !M.createStockV2Symbol("SILC","再建",50_000L,"FREE").ok,buyCreated.ok)

}
