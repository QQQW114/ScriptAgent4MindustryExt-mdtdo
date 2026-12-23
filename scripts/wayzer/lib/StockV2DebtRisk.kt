package wayzer.lib

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/** Public, symmetric admission limits; not a classification of individual players. */
object StockV2DebtRisk {
    private const val POLICY_CEILING = 1_000_000_000_000L
    const val DEFAULT_POOL_ALLOWANCE = 30_000L
    const val MAX_POOL_ALLOWANCE = 1_000_000_000_000L

    /** Ratios use exact integer HALF_UP; only the final unrepresentable upper price saturates. */
    data class Bounds(val low: Long, val high: Long) {
        private fun pct(x: Long, factor: Long) = BigInteger.valueOf(x).multiply(BigInteger.valueOf(factor))
        // A decision uses the persisted last two closes, so restarting never clears the hold.
        fun admits(side: String, previous: Long, current: Long): Boolean {
            // A single tick at very low prices can exceed the entire margin on a short.
            if (minOf(previous, current) <= 1_000L) return false
            return when (side) {
                "LONG" -> true
                "SHORT" -> pct(maxOf(previous,current),100L) < pct(high,95L)
                else -> false
            }
        }

        fun admitsShortLiquidation(liqPriceMilli: Long): Boolean =
            liqPriceMilli > 0L && pct(liqPriceMilli, 100L) <= pct(high, 95L)
    }

    fun priceBounds(baseMilli: Long): Bounds {
        val b = BigInteger.valueOf(baseMilli.coerceAtLeast(1_000L))
        fun rounded(n: Long): Long = b.multiply(BigInteger.valueOf(n)).add(BigInteger.valueOf(50))
            .divide(BigInteger.valueOf(100)).min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact()
        return Bounds(0L, maxOf(2_000L, rounded(300)))
    }

    /** Round the final price once, using the same contract for preview and storage. */
    fun liquidationPriceMilli(entryPriceMilli: Long, side: String, leverage: Int, cushion: Double): Long {
        val entry = BigDecimal.valueOf(entryPriceMilli.coerceAtLeast(1L))
        val lev = BigDecimal.valueOf(leverage.coerceAtLeast(1).toLong())
        val buffer = BigDecimal.valueOf(cushion.coerceIn(0.01, 0.99))
        val factor = if (side == "SHORT") lev + buffer else lev - buffer
        return (entry * factor).divide(lev, 0, RoundingMode.HALF_UP)
            .min(BigDecimal.valueOf(Long.MAX_VALUE)).longValueExact().coerceAtLeast(1L)
    }

    /** Unbiased rounding of the bounded price. At one tick a negative move can delist. */
    fun naturalClose(open: Long, delta: Double, draw01: Double, upper: Long): Long {
        require(open >= 0L && upper > 0L && delta.isFinite() && draw01 >= 0.0 && draw01 < 1.0)
        if (open == 0L) return 0L
        val raw = (open * kotlin.math.exp(delta.coerceIn(-10.0, 10.0))).coerceIn(0.0, upper.toDouble())
        val floor = raw.toLong().coerceIn(0L, upper)
        return if (floor < upper && draw01 < raw - floor.toDouble()) floor + 1 else floor
    }

    /** For any split, proceeds sum <= floor(total shares * ceiling / 1000), and each
     * sold share consumes at least floor(book average / 1000) of cost. Round conservatively
     * on fractional legacy book prices; later and unrelated trades cannot spend the residual as cash. */
    fun spotReserve(shares: Long, averageMilli: Long, upperMilli: Long): BigInteger {
        require(shares >= 0L && averageMilli > 0L && upperMilli >= 0L)
        if (averageMilli >= upperMilli) return BigInteger.ZERO
        val quantity = BigInteger.valueOf(shares)
        return quantity.multiply(BigInteger.valueOf(upperMilli)).divide(BigInteger.valueOf(1_000L))
            .subtract(quantity.multiply(BigInteger.valueOf(averageMilli / 1_000L)))
    }

    data class Policy(
        val maxLeverage: Int = 10,
        val ordinaryMax: Int = 5,
        val accountFloorMdc: Long = 2_500L,
        val accountMarginFactor: Int = 5,
        val symbolGrossCapMdc: Long = 100_000L,
        val turnoverFactor: Int = 2,
    ) {
        init {
            require(maxLeverage in 5..100 && ordinaryMax in 2..maxLeverage)
            require(accountFloorMdc in 1..POLICY_CEILING && symbolGrossCapMdc in 1..POLICY_CEILING)
            require(accountMarginFactor in 1..100 && turnoverFactor in 1..100)
        }
        fun accountLimit(tierMargin: Long): Long =
            maxOf(accountFloorMdc, notional(tierMargin, accountMarginFactor).coerceAtMost(POLICY_CEILING))
    }

    /** Saturation is conservative: policy limits are strictly below Long.MAX_VALUE. */
    fun notional(margin: Long, leverage: Int): Long {
        require(margin >= 0L && leverage >= 1)
        return if (margin > Long.MAX_VALUE / leverage) Long.MAX_VALUE else margin * leverage
    }

    fun plusGross(a: Long, b: Long): Long {
        require(a >= 0L && b >= 0L)
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    fun rejectExposure(
        policy: Policy, tierMargin: Long, requested: Long, accountOpen: Long, symbolHighOpen: Long, recentHighOpened: Long,
    ): String? {
        val cap = policy.accountLimit(tierMargin)
        val turnoverCap = cap * policy.turnoverFactor
        fun fits(used: Long, limit: Long) = used <= limit && requested <= limit - used
        return when {
            !fits(accountOpen, cap) -> "负池风控：账号未平总名义已用 $accountOpen / $cap MDC，本次新增 $requested MDC（多空不抵消）"
            !fits(symbolHighOpen, policy.symbolGrossCapMdc) -> "负池风控：该标的全服高倍总名义已用 $symbolHighOpen / ${policy.symbolGrossCapMdc} MDC，本次新增 $requested MDC"
            !fits(recentHighOpened, turnoverCap) -> "负池风控：账号近 5 小时负池高倍开仓名义已用 $recentHighOpened / $turnoverCap MDC，本次新增 $requested MDC"
            else -> null
        }
    }

    /** Old marginal rates plus the contract's surcharge; ceil the combined rational number ONCE. */
    fun profitTax(rawProfit: Long, surchargeBps: Int): Long {
        require(surchargeBps in 0..100)
        if (rawProfit <= 0L) return 0L
        fun weighted(size: Long, bps: Int) = BigInteger.valueOf(size).multiply(BigInteger.valueOf(bps.toLong()))
        val units = weighted(minOf(rawProfit, 500L), 100)
            .add(weighted((rawProfit - 500L).coerceIn(0L, 1_500L), 1_000))
            .add(weighted((rawProfit - 2_000L).coerceIn(0L, 8_000L), 2_500))
            .add(weighted((rawProfit - 10_000L).coerceAtLeast(0L), 4_500))
            .add(weighted(rawProfit, surchargeBps))
        return units.add(BigInteger.valueOf(9_999L)).divide(BigInteger.valueOf(10_000L)).longValueExact().coerceIn(1L, rawProfit)
    }
}
