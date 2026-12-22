// Benign synthetic state checks; no live data, external services, or market scenarios.
private fun personalRiskChecks(){
    fixture("personal_ledger",10000L,10000L)
    M.configureStockV2PersonalRisk(10000L,1000L)
    fun snapshot(i:Int)=M.loadPlayerStockV2Snapshot("account:"+i,false,null,day,tm)
    test("separate default personal balances", snapshot(1).personalRiskBalanceMdc==10000L,snapshot(2).personalRiskBalanceMdc==10000L)
    M.inTransaction { A.update({ A.id eq "account:1" }) {
        it[personalRiskBalance]=2000L
        it[personalRiskDay]=M.shanghaiDateString(Instant.now())
    }}
    test("personal balance isolated from other UID and both real pool balances",
        snapshot(1).personalRiskBalanceMdc==2000L,snapshot(2).personalRiskBalanceMdc==10000L,
        fundOf(ordinary)==10000L,fundOf(staff)==10000L)
    M.inTransaction { A.update({ A.id eq "account:1" }) { it[personalRiskDay]="2000-01-01" } }
    test("one daily restore projection with no missed-day catch-up",
        snapshot(1).personalRiskBalanceMdc==3000L,snapshot(1).personalRiskBalanceMdc==3000L)
    check(!M.setStockV2OpeningPaused("console",true))
    test("pause persists and does not change balances",
        snapshot(1).openingPaused,snapshot(2).openingPaused,fundOf(ordinary)==10000L,fundOf(staff)==10000L)
    check(M.setStockV2OpeningPaused("console",false))
    test("explicit resume visible to both users",!snapshot(1).openingPaused,!snapshot(2).openingPaused)
}
