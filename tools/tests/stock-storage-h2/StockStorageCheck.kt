import coreLib.db.DBApi
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertAndGetId
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import wayzer.lib.MdtStorage as M
import wayzer.lib.MdtStorage.StockV2Accounts as A
import wayzer.lib.MdtStorage.StockV2Positions as P
import wayzer.lib.MdtStorage.StockV2State as S
import wayzer.lib.MdtStorage.StockV2Symbols as Y
import wayzer.lib.StockV2DebtRisk
import wayzer.lib.StockV2PoolMath
import wayzer.lib.StockV2Restitution as R
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

var n = 0
fun test(t: String, vararg c: Boolean) {
    check(c.all { it }) { "$t ${c.toList()}" }
    n += 1
    println("PASS $t")
}

private val day = "2026-12-23"
private val tmInstant = Instant.parse("2026-12-23T08:00:00Z")
private val tm = tmInstant.epochSecond
private val pol: (String) -> M.StockV2TierPolicy = { M.StockV2TierPolicy(10_000_000L, 10_000_000L, 100, 1_000_000L, 10, true, 4) }

private fun state(pool: M.StockPool = M.StockPool.NORMAL) = M.loadStockV2MarketSnapshot().poolState(pool)
private fun setpool(x: Long, pool: M.StockPool = M.StockPool.NORMAL, at: Instant = tmInstant) {
    M.setStockPoolBalance("console", x, 0L, ts = at, pool = pool)
}
private fun price(sym: String, m: Long) {
    M.inTransaction { Y.update({ Y.id eq sym }) { it[lastPriceMilli] = m; it[prevPriceMilli] = m } }
}
private fun cash(uid: String) = M.inTransaction { A.selectAll().where { A.id eq uid }.single()[A.cashMdc] }
private fun wallet(uid: String) = M.inTransaction { M.TrustProfiles.selectAll().where { M.TrustProfiles.id eq uid }.single()[M.TrustProfiles.currentPoints] }
fun together(size: Int, f: () -> Any): List<Any> {
    val ex = Executors.newFixedThreadPool(size)
    return try {
        ex.invokeAll((1..size).map { Callable(f) }).map { it.get() }
    } finally {
        ex.shutdown()
    }
}

private fun seedFixture(tag: String) {
    DBApi.db.value = DBApi.fixtureDatabase(tag)
    M.inTransaction { SchemaUtils.create(*M.tables()) }
    M.stockPoolPolicy(1_000L)
    M.ensureStockV2Initialized(
        listOf(
            M.StockV2SymbolSeed("AAA", "测试A", "FREE", 100_000L),
            M.StockV2SymbolSeed("BBB", "测试B", "FREE", 100_000L),
        ),
        defaultPoolFloorMdc = 0L,
        todayKey = day,
    )
    setpool(500L, M.StockPool.NORMAL)
    setpool(500L, M.StockPool.STAFF)
    for (i in 1..6) {
        val uid = "account:$i"
        M.inTransaction {
            M.Accounts.insert { it[username] = "u$i"; it[passwordHash] = "unusable" }
            M.TrustProfiles.insert { it[id] = uid; it[currentPoints] = 60_000 }
            A.insert { it[id] = uid; it[cashMdc] = 10_000L; it[planTier] = "ULTRA" }
        }
    }
}

private fun fullCustodySuite() {
    val sp = StockV2PoolMath.split(10_000L, 1_000L, 60)
    test("0% burn split: 100% recycled to pool", sp.toPool == 1_000L, sp.burned == 0L)
    test("no 3x price ceiling in priceBounds", StockV2DebtRisk.priceBounds(100_000L).high == StockV2DebtRisk.MAX_PRICE_MILLI)

    seedFixture("full_custody")
    val u1 = "account:1"; val u2 = "account:2"; val u3 = "account:3"; val u4 = "account:4"; val u5 = "account:5"; val u6 = "account:6"

    // 1. 买入全额投入水池（交易行钱包扣款，无毛风险与个人风险拦截）
    val b1 = M.executeStockV2SpotBuy(u1, "AAA", 2, 100, 0, pol, tm, "192.0.2.1", pool = M.StockPool.NORMAL, todayKey = day)
    val b2 = M.executeStockV2SpotBuy(u2, "AAA", 2, 100, 0, pol, tm, "192.0.2.2", pool = M.StockPool.NORMAL, todayKey = day)
    val b3 = M.executeStockV2SpotBuy(u3, "BBB", 2, 100, 0, pol, tm, "192.0.2.3", pool = M.StockPool.NORMAL, todayKey = day)
    test(
        "spot buy credits 100% into pool from trading wallet",
        b1.ok && b2.ok && b3.ok,
        state().payoutPoolMdc == 1_100L,
        state().totalBurnedMdc == 0L,
        cash(u1) == 9_800L,
    )

    // 2. 水池为正时允许开杠杆，保证金 100% 进池
    val lev1 = M.openStockV2LeveragePosition(u4, "AAA", "LONG", 5, 200L, 0.90, 0, 0, 50L, 0, true, pol, tm, "192.0.2.4", 0, pool = M.StockPool.NORMAL, todayKey = day)
    test("positive pool allows leverage open with 100% margin into pool", lev1.ok, state().payoutPoolMdc == 1_300L, cash(u4) == 9_800L)

    // 3. 水池为正时允许首次盈利卖出打负，记录打空玩家及操作，价格突破 3 倍发行价（100 -> 1000 MDC）
    price("AAA", 1_000_000L)
    val s1 = M.executeStockV2SpotSell(u1, "AAA", 2, ::calcSpotSellFee, 100, 0L, day, tm, "192.0.2.1", { _, _, _ -> "" }, bypassUnlockPulse = true)
    test(
        "first sell from positive pool may go negative and records depleting actor",
        s1.ok && !s1.poolCapped,
        s1.payoutMdc == 1_960L,
        state().payoutPoolMdc == -660L,
        state().totalBurnedMdc == 0L,
        cash(u1) == 9_800L + 1_960L,
        state().depletedBySummary.contains("u1") && state().depletedBySummary.contains("卖出现货 AAA ×2股"),
    )

    // 4. 负池禁止新开杠杆
    val levBlocked = M.openStockV2LeveragePosition(u5, "AAA", "LONG", 5, 100L, 0.90, 0, 0, 50L, 0, true, pol, tm, "192.0.2.5", 0, pool = M.StockPool.NORMAL, todayKey = day)
    test("negative pool blocks new leverage", !levBlocked.ok, levBlocked.message.contains("不允许新开杠杆"), cash(u5) == 10_000L)

    // 5. 负池盈利现货强行卖出实得 0 MDC；亏损现货强行卖出同样实得 0 MDC
    val poolNeg = state().payoutPoolMdc
    val s2 = M.executeStockV2SpotSell(u2, "AAA", 2, ::calcSpotSellFee, 100, 0L, day, tm, "192.0.2.2", { _, _, _ -> "" }, bypassUnlockPulse = true)
    price("BBB", 50_000L)
    val s3 = M.executeStockV2SpotSell(u3, "BBB", 2, ::calcSpotSellFee, 100, 0L, day, tm, "192.0.2.3", { _, _, _ -> "" }, bypassUnlockPulse = true)
    test(
        "negative pool forced spot sell yields 0 MDC for both profit and loss",
        s2.ok && s2.poolCapped && s2.payoutMdc == 0L && s2.feeMdc == 0L,
        s3.ok && s3.poolCapped && s3.payoutMdc == 0L && s3.feeMdc == 0L,
        state().payoutPoolMdc == poolNeg,
        cash(u2) == 9_800L && cash(u3) == 9_800L,
    )

    // 6. 水池为正时已开的杠杆单，水池变负后平仓仍正常全额结算，且并发平仓只结算一次
    price("AAA", 110_000L)
    val race = together(2) {
        M.closeStockV2LeveragePosition(u4, lev1.positionId, ::calcLeverageProfitTax, 100, 0L, day, tm, "192.0.2.4", { _, _, _, _ -> "" }, bypassMinHoldPulse = true)
    }.map { it as M.StockV2TradeResult }
    test(
        "existing leverage settles in full on negative pool and race pays once",
        race.count { it.ok } == 1,
        state().payoutPoolMdc == poolNeg - 299L,
        cash(u4) == 9_800L + 299L,
        state().totalBurnedMdc == 0L,
    )

    // 7. 管理池与普通池隔离：普通池为负不影响管理池开杠杆
    val staffLev = M.openStockV2LeveragePosition(u6, "BBB", "LONG", 2, 100L, 0.90, 0, 0, 50L, 0, true, pol, tm, "192.0.2.6", 0, pool = M.StockPool.STAFF, todayKey = day)
    test("staff pool remains open when normal pool is negative", staffLev.ok, state(M.StockPool.STAFF).payoutPoolMdc == 600L)

    // 8. 转正后清空打空记录，恢复正常现货赎回与杠杆开仓
    setpool(500L)
    test("positive balance clears depleted summary", state().depletedBySummary.isEmpty())
    val b5 = M.executeStockV2SpotBuy(u5, "BBB", 2, 100, 0, pol, tm, "192.0.2.5", pool = M.StockPool.NORMAL, todayKey = day)
    val s5 = M.executeStockV2SpotSell(u5, "BBB", 2, ::calcSpotSellFee, 100, 0L, day, tm, "192.0.2.5", { _, _, _ -> "" }, bypassUnlockPulse = true)
    val levAgain = M.openStockV2LeveragePosition(u5, "BBB", "LONG", 5, 100L, 0.90, 0, 0, 50L, 0, true, pol, tm, "192.0.2.5", 0, pool = M.StockPool.NORMAL, todayKey = day)
    test(
        "positive pool restores normal spot sell and leverage open",
        b5.ok && s5.ok && !s5.poolCapped && s5.payoutMdc == 99L && levAgain.ok,
        state().payoutPoolMdc == 500L + 100L - 99L + 100L,
        state().totalBurnedMdc == 0L,
    )

    // 9. 归零退市现货核销与杠杆爆仓均不双算本金入池
    val bDelist = M.executeStockV2SpotBuy(u1, "BBB", 2, 100, 0, pol, tm, "192.0.2.1", pool = M.StockPool.NORMAL, todayKey = day)
    val poolAfterBuy = state().payoutPoolMdc
    val seq = M.loadStockV2MarketSnapshot().state.pulseSeq
    val zeroBar = M.StockV2PulseSymbolUpdate("BBB", 50_000L, 50_000L, 0L, 0L, 0L, 50_000L, 50_000L, day, "1:50000:50000:0:0", "", "", 1L)
    val pulseRes = M.commitStockV2Pulse(listOf(zeroBar), 0L, false, null, ::calcLeverageProfitTax, 100, 0L, day, tm, { "" }, expectedPreviousPulse = seq)
    test(
        "delisting writeoff and liquidation do not double-credit pool",
        bDelist.ok,
        pulseRes.settlements.any { it.positionId == levAgain.positionId && it.status == "LIQUIDATED" },
        state().payoutPoolMdc == poolAfterBuy,
        state().totalBurnedMdc == 0L,
    )

    // 10. 每日固定补给保留且关闭水位上限
    setpool(50_000L)
    val nextDay = "2026-12-24"
    val nextInstant = tmInstant.plusSeconds(86_400L)
    val seq2 = M.loadStockV2MarketSnapshot().state.pulseSeq
    M.commitStockV2Pulse(emptyList(), 0L, false, null, ::calcLeverageProfitTax, 100, 1_000L, nextDay, tm + 86_400L, { "" }, expectedPreviousPulse = seq2)
    test("daily fixed +1000 grant has no ceiling", state().payoutPoolMdc == 51_000L, state().totalBurnedMdc == 0L)

    // 11. 水池变负后，原已开杠杆单脉冲自动止盈正常结算并追加打空记录
    setpool(200L, at = nextInstant)
    price("AAA", 100_000L)
    val levAuto = M.openStockV2LeveragePosition(u6, "AAA", "LONG", 5, 200L, 0.90, 10, 0, 50L, 0, true, pol, tm + 86_400L, "192.0.2.6", 0, pool = M.StockPool.NORMAL, todayKey = nextDay)
    setpool(-50L, at = nextInstant)
    val seq3 = M.loadStockV2MarketSnapshot().state.pulseSeq
    val upBar = M.StockV2PulseSymbolUpdate("AAA", 100_000L, 110_000L, 100_000L, 110_000L, 110_000L, 100_000L, 100_000L, nextDay, "1:100000:110000:100000:110000", "", "", 1L)
    val pulseAuto = M.commitStockV2Pulse(listOf(upBar), 0L, false, null, ::calcLeverageProfitTax, 100, 1_000L, nextDay, tm + 86_500L, { "" }, expectedPreviousPulse = seq3)
    val autoEvt = pulseAuto.settlements.single { it.positionId == levAuto.positionId }
    test(
        "auto TP settles in full on negative pool and records actor",
        levAuto.ok && autoEvt.status == "AUTO_TP" && autoEvt.payoutMdc == 299L,
        state().payoutPoolMdc == -349L,
        state().depletedBySummary.contains("u6") && state().depletedBySummary.contains("自动止盈 AAA 5x 买涨"),
    )

    // 12. 个人风险账本彻底关闭（快照固定为 0，零额外库写入）
    val snap = M.loadPlayerStockV2Snapshot(u1, false, null, nextDay, tm + 86_500L)
    test("personal risk ledger disabled in player snapshot", snap.personalRiskBalanceMdc == 0L, snap.personalRiskReservedMdc == BigInteger.ZERO)

    // 13. 后悔卡在负池拒赔，在正池 100% 进池（0% 销毁）
    val lossId = M.inTransaction {
        P.insertAndGetId {
            it[P.uid] = u1; it[symbol] = "AAA"; it[kind] = "LEVERAGE"; it[side] = "LONG"; it[leverage] = 2
            it[marginMdc] = 3_000L; it[entryPriceMilli] = 100_000L; it[closePriceMilli] = 80_000L
            it[status] = "CLOSED"; it[realizedPnlMdc] = -1_200L; it[payoutMdc] = 1_800L; it[feeMdc] = 0L
            it[note] = "loss fixture"; it[settledAt] = Instant.now().minusSeconds(60)
        }.value
    }
    M.inTransaction { A.update({ A.id eq u1 }) { it[pnlEvents5h] = ""; it[freeRegretLeft] = 0; it[paidRegretUsed] = 0 } }
    val deniedRegret = M.applyStockV2RegretCard(u1, lossId, true, pol, 86_400L, { _, _, _ -> 600L }, { _, _, _ -> 200L }, false, null, 100, 0L, nextDay, tm + 86_500L, "127.0.0.1")
    test("regret card denied on negative pool", !deniedRegret.ok, state().payoutPoolMdc == -349L)
    setpool(1_000L, at = nextInstant)
    val okRegret = M.applyStockV2RegretCard(u1, lossId, true, pol, 86_400L, { _, _, _ -> 600L }, { _, _, _ -> 200L }, false, null, 100, 0L, nextDay, tm + 86_500L, "127.0.0.1")
    test("paid regret card 100% enters pool with 0% burn", okRegret.ok, state().payoutPoolMdc == 1_000L + 200L - 600L, state().totalBurnedMdc == 0L)

    // 14. 历史补差与冲正
    val at = Instant.now().epochSecond
    val win = listOf(Instant.ofEpochSecond(at - 1000).toString(), Instant.ofEpochSecond(at - 3).toString(), R.SOURCE)
    val shortW = listOf((at - 1000).toString(), (at - 3).toString(), R.SOURCE.take(7))
    val compId = M.inTransaction {
        P.insertAndGetId {
            it[P.uid] = u1; it[symbol] = "AAA"; it[kind] = "LEVERAGE"; it[side] = "LONG"; it[leverage] = 2
            it[marginMdc] = 3_000L; it[entryPriceMilli] = 100_000L; it[closePriceMilli] = 110_000L
            it[status] = "CLOSED"; it[realizedPnlMdc] = 288L; it[payoutMdc] = 3_288L; it[feeMdc] = 3L
            it[note] = "（受全服水池封顶）"; it[settledAt] = Instant.now().minusSeconds(100)
        }.value
    }
    val pv = R.command(listOf("preview", compId.toString()) + win, "console")
    val code = Regex("[a-f0-9]{32,64}$").find(pv)?.value ?: error(pv)
    val cashBeforeComp = cash(u1); val poolBeforeComp = state().payoutPoolMdc
    val applyCmd = listOf("apply", compId.toString()) + shortW + listOf(code, "NO-PRIOR-CREDIT")
    together(3) { R.command(applyCmd, "console") }
    test("restitution credits once concurrently", cash(u1) == cashBeforeComp + 297L, state().payoutPoolMdc == poolBeforeComp - 297L, wallet(u1) == 60_000)
    val rkey = Regex("[a-f0-9]{32,64}$").find(R.command(listOf("undo-preview", compId.toString()), "console"))!!.value
    together(2) { R.command(listOf("undo", compId.toString(), rkey, "CONFIRM-REVERSAL"), "console") }
    test("restitution reversal once", cash(u1) == cashBeforeComp, state().payoutPoolMdc == poolBeforeComp)
}

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--postgres"))) {
        DBApi.withPostgresFixtures(::fullCustodySuite)
        println("PASS PostgreSQL full-custody suite: $n")
        return
    }
    require(args.isEmpty())
    checkMigration()
    fullCustodySuite()
    println("ALL $n groups PASS")
}
