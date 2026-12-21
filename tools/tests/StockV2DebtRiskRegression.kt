import wayzer.lib.StockV2DebtRisk as R
import java.math.BigDecimal
import java.math.RoundingMode

/** Pure contract arithmetic; independent oracle uses the original decimal marginal brackets. */
fun main() {
    fun expected(g: Long, bps: Int): Long {
        if (g <= 0) return 0
        val amt = BigDecimal.valueOf(g)
        val rates = listOf("0.01", "0.10", "0.25", "0.45")
        val cuts = listOf(0L, 500L, 2_000L, 10_000L, Long.MAX_VALUE)
        var base = BigDecimal.ZERO
        for (i in rates.indices) {
            val part = minOf(g, cuts[i + 1]) - minOf(g, cuts[i])
            base += BigDecimal.valueOf(part).multiply(BigDecimal(rates[i]))
        }
        return (base + amt.multiply(BigDecimal.valueOf(bps.toLong(), 4)))
            .setScale(0, RoundingMode.CEILING).longValueExact().coerceIn(1, g)
    }
    var n = 0
    for (bps in listOf(0, 1, 25, 50, 100))
        for (g in (0L..25_000L).asSequence() + sequenceOf(-1, Long.MIN_VALUE, Long.MAX_VALUE - 1, Long.MAX_VALUE)) {
            check(R.profitTax(g, bps) == expected(g, bps)) { "tax: $g / $bps" }; n++
        }
    check(R.profitTax(50, 50) == 1L) // separate rounded fees would be 2.
    check(R.profitTax(600, 0) == 15L && R.profitTax(600, 50) == 18L)
    check(R.profitTax(1_500, 0) == 105L && R.profitTax(1_500, 50) == 113L)
    check(runCatching { R.profitTax(1, 101) }.isFailure)
    val policy = R.Policy()
    check(policy.accountLimit(500) == 2_500L && policy.accountLimit(20_000) == 100_000L)
    check(R.rejectExposure(policy, 500, 500, 2000, 99_500, 4500) == null)
    check(R.rejectExposure(policy, 500, 501, 2000, 0, 0) != null)
    check(R.rejectExposure(policy, 500, 501, 0, 99_500, 0) != null)
    check(R.rejectExposure(policy, 500, 501, 0, 0, 4500) != null)
    check(R.rejectExposure(policy, 500, Long.MAX_VALUE, Long.MAX_VALUE, 0, 0) != null)
    check(R.plusGross(Long.MAX_VALUE - 1, 2) == Long.MAX_VALUE)
    check(R.notional(Long.MAX_VALUE, 100) == Long.MAX_VALUE)
    check(R.Policy(turnoverFactor=100).accountLimit(Long.MAX_VALUE) == 1_000_000_000_000L)
    check(runCatching { R.Policy(ordinaryMax=11, maxLeverage=10) }.isFailure)
    println("PASS $n tax comparisons, one rounding, fee bounds, exact limits, saturation, invalid policies")
}
