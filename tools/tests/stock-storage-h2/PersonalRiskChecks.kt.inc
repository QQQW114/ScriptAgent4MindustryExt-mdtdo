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
    val opened = purchaseIn(ordinary)
    check(opened.ok)
    val persistedDay = M.inTransaction { A.selectAll().where { A.id eq uid }.single()[A.personalRiskDay] }
    test("normal admission persists recovery only once",
        persistedDay==M.shanghaiDateString(Instant.now()),
        snapshot(1).personalRiskBalanceMdc==3000L,
        snapshot(1).personalRiskReservedMdc?.signum()==1)
    rankOf(1,"3++")
    test("role change does not reset individual ledger", snapshot(1).personalRiskBalanceMdc==3000L)
    val oldNormal=fundOf(ordinary); val oldStaff=fundOf(staff)
    check(!M.setStockV2OpeningPaused("console",true))
    test("pause persists and does not change balances",
        snapshot(1).openingPaused,snapshot(2).openingPaused,fundOf(ordinary)==oldNormal,fundOf(staff)==oldStaff)
    val denied = placeIn(2,staff,lev=2,margin=100)
    check(!denied.ok && denied.message.contains("暂停"))
    pulse(110000)
    val closed = sell()
    check(closed.ok)
    test("ordinary exit still succeeds while paused with personal realized P&L",
        snapshot(1).personalRiskBalanceMdc==3000L-closed.realizedPnlMdc,
        snapshot(1).personalRiskReservedMdc==java.math.BigInteger.ZERO,
        snapshot(2).personalRiskBalanceMdc==10000L,
        fundOf(staff)==oldStaff)
    val riskAudit=M.StockV2PersonalRiskAudit
    test("risk adjustments have persisted audit entries", M.inTransaction {
        riskAudit.selectAll().where { riskAudit.uid eq uid }.map { it[riskAudit.reason] }
            .containsAll(listOf("DAY_REFRESH","SETTLEMENT"))
    })
    check(M.setStockV2OpeningPaused("console",false))
    test("explicit resume visible to both users",!snapshot(1).openingPaused,!snapshot(2).openingPaused)
    val pauseAudit=M.StockV2OpeningPauseAudit
    test("pause and explicit resume are both audited",M.inTransaction {
        pauseAudit.selectAll().orderBy(pauseAudit.id to SortOrder.ASC).map{it[pauseAudit.newPaused]}==listOf(true,false)
    })
}
