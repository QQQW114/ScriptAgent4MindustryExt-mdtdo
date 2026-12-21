package wayzer.lib

import java.math.BigInteger

/** Public, symmetric admission limits; not a classification of individual players. */
object StockV2DebtRisk {
    private const val POLICY_CEILING = 1_000_000_000_000L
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
