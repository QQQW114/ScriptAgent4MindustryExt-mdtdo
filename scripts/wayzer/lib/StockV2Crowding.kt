package wayzer.lib

/** Bounded, direction-neutral crowding discount for the size of an ordinary market move.
 * Inputs are aggregated per symbol; quantities contain no player or account identifier.
 */
object StockV2Crowding {
    // Fixed liquidity scale in game currency. Spot uses the symbol's base price, not its moving quote.
    private const val LIQUIDITY_MDC = 10_000.0

    fun brake(spotShares: Long, basePriceMilli: Long, longNotional: Long, shortNotional: Long,
              poolBalance: Long, capBps: Int): Double {
        require(spotShares >= 0 && basePriceMilli >= 0 && longNotional >= 0 && shortNotional >= 0)
        require(capBps in 0..500)
        val buy = spotShares.toDouble() * (basePriceMilli.toDouble() / 1_000.0) + longNotional.toDouble()
        val sell = shortNotional.toDouble()
        val gross = buy + sell
        val largerSide = maxOf(buy, sell)
        val pressure = 0.65 * (gross / (gross + LIQUIDITY_MDC)) +
            0.35 * (largerSide / (largerSide + LIQUIDITY_MDC))
        val debt = (-poolBalance.toDouble()).coerceAtLeast(0.0)
        val inDebt = debt / (debt + LIQUIDITY_MDC)
        return capBps / 10_000.0 * (pressure * (1.0 + 0.25 * inDebt)).coerceIn(0.0, 1.0)
    }

    fun smooth(prior: Double, target: Double, capBps: Int): Double {
        require(capBps in 0..500 && prior.isFinite() && target.isFinite())
        val ceiling = capBps / 10_000.0
        val old = prior.coerceIn(0.0, ceiling)
        return (old + ((target.coerceIn(0.0, ceiling) - old) * 0.25).coerceIn(-0.005, 0.005))
            .coerceIn(0.0, ceiling)
    }
}
