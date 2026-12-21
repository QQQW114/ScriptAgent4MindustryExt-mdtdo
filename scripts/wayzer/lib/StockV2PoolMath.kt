package wayzer.lib

import java.math.BigDecimal
import java.math.RoundingMode

/** Only the exchange's shared pool can owe MDC. Position limits and player balances stay independent. */
object StockV2PoolMath {
    data class Split(val toPool: Long, val burned: Long)
    data class Quote(val fee: Long, val net: Long)

    fun split(balance: Long, received: Long, normalPct: Int): Split {
        require(received >= 0L && normalPct in 0..100)
        // Avoid negating Long.MIN_VALUE (debt exceeds every representable positive receipt).
        val debtPart = if (balance == Long.MIN_VALUE) received else minOf(received, (-minOf(0L, balance)))
        val surplus = received - debtPart
        val normalPart = (surplus / 100L) * normalPct + ((surplus % 100L) * normalPct / 100L)
        return Split(debtPart + normalPart, surplus - normalPart)
    }

    /** Fixed daily grant capped only by Long.MAX_VALUE overflow protection (target kept for signature compatibility). */
    fun dailyGrant(balance: Long, target: Long, dailyLimit: Long): Long {
        require(target >= 0L && dailyLimit >= 0L)
        if (dailyLimit == 0L) return 0L
        return if (balance > 0L && balance > Long.MAX_VALUE - dailyLimit) Long.MAX_VALUE - balance else dailyLimit
    }

    /** Maximum contractual gross profit, before tax. Used for both settlement and new-risk reservation. */
    fun leverageCap(margin: Long, leverage: Int): Long =
        if (leverage > 20) margin else margin + minOf(margin / 2L, Long.MAX_VALUE - margin)

    fun leverageRaw(margin: Long, leverage: Int, side: String, entryMilli: Long, closeMilli: Long): Long {
        if (margin <= 0L || entryMilli <= 0L) return 0L
        val move = BigDecimal.valueOf(closeMilli).subtract(BigDecimal.valueOf(entryMilli))
        val signed = if (side.equals("SHORT", ignoreCase = true)) move.negate() else move
        val cap = leverageCap(margin, leverage)
        return BigDecimal.valueOf(margin).multiply(BigDecimal.valueOf(leverage.coerceAtLeast(1).toLong()))
            .multiply(signed).divide(BigDecimal.valueOf(entryMilli), 0, RoundingMode.HALF_UP)
            .coerceIn(BigDecimal.valueOf(-margin), BigDecimal.valueOf(cap)).longValueExact()
    }

    fun leverageQuote(raw: Long, margin: Long, tax: (Long) -> Long): Quote {
        require(margin > 0L && raw >= -margin)
        if (raw > 0L) {
            val fee = tax(raw).coerceIn(0L, raw)
            return Quote(fee, raw - fee)
        }
        val scheduled = margin / 100L + if (margin % 100L == 0L) 0L else 1L
        val available = margin + raw
        val fee = minOf(scheduled, available)
        return Quote(fee, raw - fee)
    }

    fun leverageNet(raw: Long, margin: Long, tax: (Long) -> Long): Long = leverageQuote(raw, margin, tax).net

    data class Spot(val netProceeds: Long, val grossProfit: Long, val recycle: Long)
    fun spot(gross: Long, basis: Long, tax: Long): Spot {
        require(basis >= 0L && gross >= 0L && tax in 0L..gross)
        return Spot(gross - tax, maxOf(0L, gross - basis), Math.addExact(maxOf(0L, basis - gross), tax))
    }
}
