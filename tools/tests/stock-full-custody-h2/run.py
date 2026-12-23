"""Standalone H2 logic test suite for the full-custody pool, 0% burn, negative-pool rules."""
import os, shutil, subprocess, sys, tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
H2_DIR = ROOT / "tools" / "tests" / "stock-storage-h2"
L = Path(sys.argv[1]).resolve()

def matches(glob):
    return sorted(L.glob(glob), reverse=True)

def one(glob):
    found = matches(glob)
    if not found:
        sys.exit("Missing prerequisite: " + glob)
    return found[0]

jars = [one(g) for g in ("exposed-core*.jar", "exposed-dao*.jar", "exposed-jdbc*.jar", "exposed-java-time*.jar", "h2*.jar", "slf4j-api*.jar")]
h2 = [j for j in matches("h2*.jar") if "mvstore" not in j.name]
if not h2:
    sys.exit("H2 JDBC engine is required")
jars[4] = h2[0]

java = os.environ.get("JAVA") or shutil.which("java")
if not java:
    sys.exit("java is required")

runtime = [one(g) for g in ("kotlin-stdlib-[0-9]*.jar", "kotlin-reflect-*.jar", "kotlinx-coroutines-core-jvm-*.jar", "annotations-*.jar")]
cp = os.pathsep.join(map(str, jars + runtime))
compiler = [one("kotlin-compiler-[0-9]*.jar"), one("kotlin-script-runtime-*.jar")] + runtime
compile_cmd = [java, "-Dfile.encoding=UTF-8", "-Xmx1536m", "-cp", os.pathsep.join(map(str, compiler)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect"]
run_cmd = [java, "-Dfile.encoding=UTF-8"]

core = ROOT / "scripts" / "wayzer" / "lib"
script = (ROOT / "scripts" / "wayzer" / "user" / "stockMarket.kts").read_text(encoding="utf-8")

def extract_fun(name):
    i = script.index("private fun " + name + "(")
    end = script.index("\n}", i) + 2
    return script[i:end]

TEST_KT = r'''
import coreLib.db.DBApi
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import wayzer.lib.MdtStorage as M
import wayzer.lib.StockV2PoolMath
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import kotlin.math.max
import kotlin.math.min

private var passed = 0
private fun checkRule(name: String, vararg conds: Boolean) {
    val bad = conds.indexOfFirst { !it }
    if (bad >= 0) error("FAIL [$name] condition #$bad")
    passed++
    println("PASS $name")
}

private val day = "2026-12-23"
private val tmInstant = Instant.parse("2026-12-23T08:00:00Z")
private val tm = tmInstant.epochSecond
private val tierPol = { _: String -> M.StockV2TierPolicy(1_000_000L, 1_000_000L, 100, 100_000L, 10, true, 2) }

private fun setupDb(name: String) {
    val db = Database.connect("jdbc:h2:mem:$name;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=8000", driver = "org.h2.Driver", user = "sa", password = "")
    DBApi.db.value = db
    M.inTransaction {
        SchemaUtils.create(*M.tables())
    }
    M.ensureStockV2Initialized(
        listOf(
            M.StockV2SymbolSeed("AAA", "测试A", "FREE", 100_000L),
            M.StockV2SymbolSeed("BBB", "测试B", "FREE", 100_000L),
        ),
        defaultPoolFloorMdc = 0L,
        todayKey = day,
    )
    M.setStockPoolBalance("console", 500L, 0L, ts = tmInstant, pool = M.StockPool.NORMAL)
    for (i in 1..6) {
        val uid = "account:$i"
        M.inTransaction {
            M.Accounts.insert { it[username] = "u$i"; it[passwordHash] = "hash" }
            M.TrustProfiles.insert { it[id] = uid; it[currentPoints] = 50_000 }
            M.StockV2Accounts.insert {
                it[id] = uid
                it[cashMdc] = 10_000L
                it[planTier] = "ULTRA"
            }
        }
    }
}

private fun poolBal(pool: M.StockPool = M.StockPool.NORMAL): Long =
    M.loadStockV2MarketSnapshot().poolState(pool).payoutPoolMdc

private fun poolBurned(pool: M.StockPool = M.StockPool.NORMAL): Long =
    M.loadStockV2MarketSnapshot().poolState(pool).totalBurnedMdc

private fun cashOf(uid: String): Long =
    M.inTransaction { M.StockV2Accounts.selectAll().where { M.StockV2Accounts.id eq uid }.single()[M.StockV2Accounts.cashMdc] }

private fun setPrice(sym: String, priceMilli: Long) {
    M.inTransaction {
        M.StockV2Symbols.update({ M.StockV2Symbols.id eq sym }) {
            it[lastPriceMilli] = priceMilli
            it[prevPriceMilli] = priceMilli
        }
    }
}

fun main() {
    // 1. 取消回收比例销毁
    val sp = StockV2PoolMath.split(10_000L, 1_000L, 60)
    checkRule("1. 取消比例销毁：100% 进池、0% 销毁", sp.toPool == 1_000L, sp.burned == 0L)

    setupDb("fc1")
    val u1 = "account:1"; val u2 = "account:2"; val u3 = "account:3"; val u4 = "account:4"; val u5 = "account:5"

    // 2. 买入全额投入水池，且关闭承诺毛风险与个人风险账本拦截
    val b1 = M.executeStockV2SpotBuy(u1, "AAA", 2, 100, 0, tierPol, tm, "192.0.2.1", pool = M.StockPool.NORMAL, todayKey = day)
    val b2 = M.executeStockV2SpotBuy(u2, "AAA", 2, 100, 0, tierPol, tm, "192.0.2.2", pool = M.StockPool.NORMAL, todayKey = day)
    val b3 = M.executeStockV2SpotBuy(u3, "BBB", 2, 100, 0, tierPol, tm, "192.0.2.3", pool = M.StockPool.NORMAL, todayKey = day)
    checkRule(
        "2. 买入现货全额进池（不截断毛风险与个人风险），交易行钱包扣款准确",
        b1.ok && b2.ok && b3.ok,
        poolBal() == 500L + 200L + 200L + 200L,
        poolBurned() == 0L,
        cashOf(u1) == 9_800L,
    )

    // 3. 水池为正时开杠杆，保证金全额投入水池
    val lev1 = M.openStockV2LeveragePosition(u4, "AAA", "LONG", 5, 200L, 0.90, 0, 0, 50L, 0, true, tierPol, tm, "192.0.2.4", 0, pool = M.StockPool.NORMAL, todayKey = day)
    checkRule(
        "3. 水池为正允许开杠杆且保证金全额进池",
        lev1.ok,
        poolBal() == 1_300L,
        cashOf(u4) == 9_800L,
    )

    // 4. 允许第一次盈利卖出现货把水池打成负数，并记录导致水池为空的玩家及操作
    setPrice("AAA", 1_000_000L) // 100 -> 1000 MDC (2 股 = 2000 MDC)
    val s1 = M.executeStockV2SpotSell(u1, "AAA", 2, ::calcSpotSellFee, 60, 0L, day, tm, "192.0.2.1", { _, _, _ -> "" }, bypassUnlockPulse = true)
    val depAfterSell = M.loadStockV2MarketSnapshot().poolState(M.StockPool.NORMAL).depletedBySummary
    // gross=2000, fee=ceil(2000*2%)=40, net=1960; pool: 1300 - 1960 = -660
    checkRule(
        "4. 水池为正时允许第一次卖出把水池打成负数，记录打空玩家与操作，税费 0% 销毁",
        s1.ok && !s1.poolCapped,
        s1.payoutMdc == 1_960L,
        poolBal() == 1_300L - 1_960L,
        poolBal() < 0L,
        poolBurned() == 0L,
        cashOf(u1) == 9_800L + 1_960L,
        depAfterSell.contains("u1") && depAfterSell.contains("卖出现货 AAA ×2股"),
    )

    // 5. 水池为负后，禁止新开杠杆
    val levBlocked = M.openStockV2LeveragePosition(u5, "AAA", "LONG", 5, 100L, 0.90, 0, 0, 50L, 0, true, tierPol, tm, "192.0.2.5", 0, pool = M.StockPool.NORMAL, todayKey = day)
    checkRule(
        "5. 水池为负时不允许新开杠杆",
        !levBlocked.ok,
        levBlocked.message.contains("不允许新开杠杆"),
        cashOf(u5) == 10_000L,
    )

    // 6. 水池为负时，盈利现货强行卖出只能获得 0 MDC
    val poolBeforeForceSell = poolBal()
    val s2 = M.executeStockV2SpotSell(u2, "AAA", 2, ::calcSpotSellFee, 60, 0L, day, tm, "192.0.2.2", { _, _, _ -> "" }, bypassUnlockPulse = true)
    checkRule(
        "6. 水池为负时盈利现货强行卖出实得 0 MDC，水池不扣款",
        s2.ok && s2.poolCapped,
        s2.payoutMdc == 0L,
        s2.feeMdc == 0L,
        poolBal() == poolBeforeForceSell,
        cashOf(u2) == 9_800L,
    )

    // 7. 水池为负时，亏损现货强行卖出也无法赎回，只能获得 0 MDC
    setPrice("BBB", 50_000L) // 100 -> 50 MDC (亏损)
    val s3 = M.executeStockV2SpotSell(u3, "BBB", 2, ::calcSpotSellFee, 60, 0L, day, tm, "192.0.2.3", { _, _, _ -> "" }, bypassUnlockPulse = true)
    checkRule(
        "7. 水池为负时亏损现货强行卖出同样实得 0 MDC，无法赎回",
        s3.ok && s3.poolCapped,
        s3.payoutMdc == 0L,
        poolBal() == poolBeforeForceSell,
        cashOf(u3) == 9_800L,
    )

    // 8. 水池为正时已开的杠杆单，即使现在水池为负，平仓也正常全额结算
    setPrice("AAA", 110_000L) // +10% * 5x = +50% => rawPnl=+100, tax=1, net=+99, payout=299
    val cLev = M.closeStockV2LeveragePosition(u4, lev1.positionId, ::calcLeverageProfitTax, 60, 0L, day, tm, "192.0.2.4", { _, _, _, _ -> "" }, bypassMinHoldPulse = true)
    checkRule(
        "8. 水池为正时已开的杠杆单，水池变负后平仓仍正常全额结算",
        cLev.ok && !cLev.poolCapped,
        cLev.payoutMdc == 299L,
        poolBal() == poolBeforeForceSell - 299L,
        poolBurned() == 0L,
        cashOf(u4) == 9_800L + 299L,
    )

    // 9. 水池重新转正后，现货恢复正常赎回、杠杆恢复可开仓
    M.setStockPoolBalance("console", 500L, 0L, ts = tmInstant, pool = M.StockPool.NORMAL)
    val b5 = M.executeStockV2SpotBuy(u5, "BBB", 2, 100, 0, tierPol, tm, "192.0.2.5", pool = M.StockPool.NORMAL, todayKey = day) // 2*50 = 100 -> pool 600
    val s5 = M.executeStockV2SpotSell(u5, "BBB", 2, ::calcSpotSellFee, 60, 0L, day, tm, "192.0.2.5", { _, _, _ -> "" }, bypassUnlockPulse = true) // gross=100, fee=1, net=99 -> pool 501
    val levAgain = M.openStockV2LeveragePosition(u5, "BBB", "LONG", 5, 100L, 0.90, 0, 0, 50L, 0, true, tierPol, tm, "192.0.2.5", 0, pool = M.StockPool.NORMAL, todayKey = day)
    checkRule(
        "9. 水池转正后恢复正常现货赎回与杠杆开仓（且 0% 销毁）",
        b5.ok && s5.ok && !s5.poolCapped && levAgain.ok,
        s5.payoutMdc == 99L,
        poolBal() == 500L + 100L - 99L + 100L,
        poolBurned() == 0L,
    )

    // 10. 归零退市现货核销与杠杆爆仓均不重复向水池加本金
    val poolBeforeDelist = poolBal()
    val bDelist = M.executeStockV2SpotBuy(u1, "BBB", 2, 100, 0, tierPol, tm, "192.0.2.1", pool = M.StockPool.NORMAL, todayKey = day) // +100进池
    val poolAfterBuy = poolBal()
    val seq = M.loadStockV2MarketSnapshot().state.pulseSeq
    val zeroBar = M.StockV2PulseSymbolUpdate("BBB", 50_000L, 50_000L, 0L, 0L, 0L, 50_000L, 50_000L, day, "1:50000:50000:0:0", "", "", 1L)
    val pulseRes = M.commitStockV2Pulse(listOf(zeroBar), 0L, false, null, ::calcLeverageProfitTax, 60, 0L, day, tm, { "" }, expectedPreviousPulse = seq)
    checkRule(
        "10. 归零退市现货作废与杠杆爆仓均不双算本金入池",
        bDelist.ok,
        poolAfterBuy == poolBeforeDelist + 100L,
        pulseRes.settlements.single().status == "LIQUIDATED",
        poolBal() == poolAfterBuy,
        poolBurned() == 0L,
    )

    // 11. 每日固定补给保留且无水位上限（高水位时依然照常 +1000）
    M.setStockPoolBalance("console", 50_000L, 0L, ts = tmInstant, pool = M.StockPool.NORMAL)
    val nextDay = "2026-12-24"
    val seq2 = M.loadStockV2MarketSnapshot().state.pulseSeq
    M.commitStockV2Pulse(emptyList(), 0L, false, null, ::calcLeverageProfitTax, 60, 1_000L, nextDay, tm + 86400L, { "" }, expectedPreviousPulse = seq2)
    checkRule(
        "11. 每日固定补给保留且关闭水位上限（50000 -> 51000，0% 销毁）",
        poolBal() == 51_000L,
        poolBurned() == 0L,
    )

    // 12. 负池下自动止盈/到期杠杆单仍正常结算（继续加深负池，不卡单）
    val nextInstant = tmInstant.plusSeconds(86400L)
    M.setStockPoolBalance("console", 200L, 0L, ts = nextInstant, pool = M.StockPool.NORMAL)
    setPrice("AAA", 100_000L)
    val levAuto = M.openStockV2LeveragePosition("account:6", "AAA", "LONG", 5, 200L, 0.90, 10, 0, 50L, 0, true, tierPol, tm + 86400L, "192.0.2.6", 0, pool = M.StockPool.NORMAL, todayKey = nextDay)
    M.setStockPoolBalance("console", -50L, 0L, ts = nextInstant, pool = M.StockPool.NORMAL)
    val seq3 = M.loadStockV2MarketSnapshot().state.pulseSeq
    val upBar = M.StockV2PulseSymbolUpdate("AAA", 100_000L, 110_000L, 100_000L, 110_000L, 110_000L, 100_000L, 100_000L, nextDay, "1:100000:110000:100000:110000", "", "", 1L)
    val pulseAuto = M.commitStockV2Pulse(listOf(upBar), 0L, false, null, ::calcLeverageProfitTax, 60, 1_000L, nextDay, tm + 86500L, { "" }, expectedPreviousPulse = seq3)
    val autoEvt = pulseAuto.settlements.single { it.positionId == levAuto.positionId }
    checkRule(
        "12. 水池变负后，原已开杠杆单触发脉冲自动止盈仍正常全额结算",
        levAuto.ok,
        autoEvt.status == "AUTO_TP",
        autoEvt.payoutMdc == 299L,
        poolBal() == -50L - 299L,
        cashOf("account:6") == 10_000L - 200L + 299L,
        poolBurned() == 0L,
    )

    // 13. 负池追加记录 & 转正后自动清空打空记录
    val depWhenNeg = M.loadStockV2MarketSnapshot().poolState(M.StockPool.NORMAL).depletedBySummary
    M.setStockPoolBalance("console", 100L, 0L, ts = nextInstant, pool = M.StockPool.NORMAL)
    val depAfterPositive = M.loadStockV2MarketSnapshot().poolState(M.StockPool.NORMAL).depletedBySummary
    checkRule(
        "13. 负池持续记录扣空操作（含自动止盈），水池转正后自动清空记录",
        depWhenNeg.contains("u6") && depWhenNeg.contains("自动止盈 AAA 5x 买涨"),
        depAfterPositive.isEmpty(),
    )

    // 14. 个人风险账本彻底停止数据库读写（observe 返回 false，快照固定 0）
    val obsRes = M.observeStockV2PersonalRiskDay(u1)
    val playerSnap = M.loadPlayerStockV2Snapshot(u1, false, null, nextDay, tm + 86500L)
    checkRule(
        "14. 个人风险账本不再读写库（observe=false，snapshot 风险字段固定 0）",
        !obsRes,
        playerSnap.personalRiskBalanceMdc == 0L,
        playerSnap.personalRiskReservedMdc == java.math.BigInteger.ZERO,
    )

    println("ALL $passed FULL-CUSTODY LOGIC CHECKS PASS")
}
'''

with tempfile.TemporaryDirectory() as t:
    tmp = Path(t)
    main_kt = tmp / "FullCustodyRun.kt"
    helpers = "\n".join(extract_fun(n) for n in ("calcLeverageProfitTax", "calcSpotSellFee", "ceilPercent"))
    main_kt.write_text(TEST_KT + "\n" + helpers, encoding="utf-8")
    files = [H2_DIR / (n + ".kt") for n in ("DB", "Get", "Json", "Map", "Player")]
    files.extend(core / (n + ".kt") for n in ("MdtStorage", "StockV2Restitution", "StockV2PoolMath", "StockV2DebtRisk"))
    jar = tmp / "run.jar"
    subprocess.run([*compile_cmd, "-cp", cp, *files, main_kt, "-d", jar], check=True)
    subprocess.run([*run_cmd, "-cp", str(jar) + os.pathsep + cp, "FullCustodyRunKt"], check=True)
