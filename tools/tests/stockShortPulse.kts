@file:Depends("wayzer/mdtDatabase", "isolated H2 regression")
package wayzer.user

import coreLib.db.DBApi
import coreLibrary.lib.get
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import wayzer.lib.MdtStorage as M

// Test-only SA script. Use an empty disposable H2 server with a file named
// .allow-stock-short-test in its working directory. Copy this file into
// config/scripts/wayzer/user, then run "sa scan" and "sa load wayzer/user/stockShortPulse".
// Results go in stock-short-test.txt. Never install it as a gameplay script.
data class BarCase(
    val symbol: String, val side: String, val open: Long, val high: Long, val low: Long,
    val close: Long, val status: String, val tp: Int = 0, val sl: Int = 0, val life: Long = 10,
)

onEnable {
    if (File(".allow-stock-short-test").isFile) launch(Dispatchers.IO) {
        val output = File("stock-short-test.txt")
        val results = mutableListOf<String>()
        try {
            val db = DBApi.db.get()
            check(db.url.startsWith("jdbc:h2:", ignoreCase = true)) { "Test requires disposable H2" }
            val day = "2026-12-18"
            val now = System.currentTimeMillis() / 1000
            val cases = listOf(
                BarCase("FALLWICK", "SHORT", 10000, 11100, 9300, 9500, "OPEN"),
                BarCase("FALLEDGE", "SHORT", 10000, 10900, 9300, 9500, "OPEN"),
                BarCase("NOWICK", "SHORT", 10000, 10000, 9300, 9500, "OPEN"),
                BarCase("UPEDGE", "SHORT", 10000, 10900, 9900, 10500, "LIQUIDATED"),
                BarCase("UPUNDER", "SHORT", 10000, 10899, 9900, 10500, "OPEN"),
                BarCase("FLATEDGE", "SHORT", 10000, 10900, 9900, 10000, "LIQUIDATED"),
                BarCase("LONGDOWN", "LONG", 10000, 10100, 9100, 9500, "LIQUIDATED"),
                BarCase("LONGUP", "LONG", 10000, 10800, 9099, 10500, "OPEN"),
                BarCase("LONGFLAT", "LONG", 10000, 10100, 9100, 10000, "LIQUIDATED"),
                BarCase("LONGSAFE", "LONG", 10000, 10100, 9101, 9500, "OPEN"),
                BarCase("PROFIT", "SHORT", 10000, 11000, 9500, 9700, "AUTO_TP", tp = 30),
                BarCase("LOSS", "SHORT", 10000, 10500, 9900, 10250, "AUTO_SL", sl = 20),
                BarCase("DUE", "SHORT", 10000, 11000, 9400, 9500, "EXPIRED", life = 1),
            )
            transaction(db) {
                check(M.StockV2Positions.selectAll().empty()) { "Refusing to test a non-empty position table" }
                val account = checkNotNull(M.createAccount("stockShortFixture", "unused-test-only"))
                val uid = M.accountSubjectUid(account.id)
                M.StockV2Accounts.insert {
                    it[id] = uid
                    it[cashMdc] = 100000L
                }
                M.ensureStockV2Initialized(cases.map { M.StockV2SymbolSeed(it.symbol, it.symbol, "FREE", 10000) }, 50000, day)
                val ids = cases.associate { c ->
                    val trade = M.openStockV2LeveragePosition(uid, c.symbol, c.side, 10, 100,
                        0.9, c.tp, c.sl, c.life, 0, true, { M.StockV2TierPolicy(100000,100000,10,100,20) }, now, "")
                    check(trade.ok) { trade.message }
                    c.symbol to trade.positionId
                }
                fun update(c: BarCase) = M.StockV2PulseSymbolUpdate(c.symbol, c.open, c.high, c.low, c.close,
                    c.close, c.open, 10000, day, "", "", "")
                fun pulse(bars: List<BarCase>) = M.commitStockV2Pulse(bars.map(::update), 0, false, null,
                    { 0L }, 40, 50000, day, now, { it.status }, expectedPreviousPulse = M.loadStockV2MarketSnapshot().state.pulseSeq)
                val first = pulse(cases)
                val snap = M.loadPlayerStockV2Snapshot(uid, false, null, day, now)
                val positions = (snap.openPositions + snap.recentSettled).associateBy { it.id }
                for (c in cases) {
                    val pos = positions.getValue(ids.getValue(c.symbol))
                    val notice = first.settlements.singleOrNull { it.positionId == pos.id }
                    check(pos.status == c.status) { "${c.symbol}: expected ${c.status} got ${pos.status}" }
                    check((notice == null) == (c.status == "OPEN"))
                    if (notice != null) check(notice.status == c.status)
                    if (c.status == "LIQUIDATED") check(pos.payoutMdc == 0L && pos.realizedPnlMdc == -100L && pos.closePriceMilli == pos.liqPriceMilli)
                    results += "${c.symbol}: ${pos.status}"
                }
                val rebound = pulse(listOf(BarCase("FALLWICK","SHORT",9500,10900,9400,10800,"LIQUIDATED")))
                val n = rebound.settlements.single()
                check(n.positionId == ids["FALLWICK"] && n.status == "LIQUIDATED" && n.closePriceMilli == 10900L)
                results += "FALLWICK -> subsequent rebound: LIQUIDATED"
                rollback()
            }
            output.writeText("PASS\n" + results.joinToString("\n") + "\n")
        } catch (e: Throwable) {
            output.writeText("FAIL\n" + results.joinToString("\n") + "\n" + e.stackTraceToString())
        }
    }
}
