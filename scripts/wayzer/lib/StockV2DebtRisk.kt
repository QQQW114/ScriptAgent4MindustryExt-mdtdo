package wayzer.lib

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/** 股票行情与杠杆数学工具（全托管资金池版：已移除 3x 行情上限、空头 95% 边界与毛风险/负池名义限额）。 */
object StockV2DebtRisk {
    /** 仅作防 Long 溢出保护的价格安全上界（1 亿 MDC = 100,000,000,000 mMDC），不再按 3x 发行价锁死行情。 */
    const val MAX_PRICE_MILLI = 100_000_000_000L

    data class Bounds(val low: Long, val high: Long)

    fun priceBounds(baseMilli: Long): Bounds = Bounds(0L, MAX_PRICE_MILLI)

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

    fun notional(margin: Long, leverage: Int): Long {
        require(margin >= 0L && leverage >= 1)
        return if (margin > Long.MAX_VALUE / leverage) Long.MAX_VALUE else margin * leverage
    }

    fun plusGross(a: Long, b: Long): Long {
        require(a >= 0L && b >= 0L)
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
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
