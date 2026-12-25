"""Regression for the stock listing close; no service or database is needed.

Run with a Kotlin CLI and Java on PATH, or use --emit-kotlin to compile the
same generated test with the project's pinned offline Kotlin compiler.
--wiring-only verifies source wiring, not runtime behavior.
"""
import argparse
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
MARKET = (ROOT / "scripts/wayzer/user/stockMarket.kts").read_text(encoding="utf-8")
STORAGE = (ROOT / "scripts/wayzer/lib/MdtStorage.kt").read_text(encoding="utf-8")


def function(signature, following, source=MARKET):
    return source.split(signature, 1)[1].split(following, 1)[0]


def require_in_order(body, *parts):
    for part in parts:
        start = body.index(part)
        body = body[start + len(part):]


def wiring():
    pulse = function("private fun computeNextSymbolUpdate(", "private suspend fun refreshMarketSnapshotLocked")
    require_in_order(pulse, "if (listingCloseMilli(open) == 0L)", "close = 0L; high = open; low = 0L",
                     "else if (drawQueue.isNotEmpty())", "close = StockV2DebtRisk.naturalClose(",
                     "val settledClose = listingCloseMilli(close)",
                     "val effectiveLow = if (settledClose > 0L) low.coerceAtLeast(1L) else 0L",
                     "if (settledClose == 0L) { drawQueue.clear();", "StockV2Bar(nextPulseSeq, open, high, effectiveLow, settledClose)",
                     "lowMilli = effectiveLow", "closeMilli = settledClose", "lastPriceMilli = settledClose",
                     "barsCompact = encodeBarsCompact(bars)", "drawQueueCompact = encodeDrawQueueCompact(drawQueue)")
    for start, end, call in (("doSpotBuy", "doSpotSell", "executeStockV2SpotBuy"),
                             ("doOpenLeverage", "doCloseLeverage", "openStockV2LeveragePosition")):
        fn = function("private suspend fun "+start+"(", "private suspend fun "+end+"(")
        require_in_order(fn, "newOrderQuoteError(cachedMarketSnapshot, spec.symbol, expectedGeneration)",
                         "MdtStorage."+call+"(")
    assert MARKET.count("it.isAbs && listingCloseMilli(it.value) == 0L") == 2
    event = function("private suspend fun executeSinglePulseLocked(", "val generations = snap.symbols")
    assert event.count("listingCloseMilli(it.lastPriceMilli) > 0L") == 2
    append_draw = function("private suspend fun doAdminDrawAppend(", "private suspend fun doAdminDrawSet(")
    set_draw = function("private suspend fun doAdminDrawSet(", "private suspend fun doAdminDrawPopLast(")
    require_in_order(append_draw, "if (listingCloseMilli(cur.lastPriceMilli) == 0L)", "MdtStorage.updateStockV2DrawQueue(")
    require_in_order(set_draw, "if (listingCloseMilli(current.lastPriceMilli) == 0L)", "MdtStorage.updateStockV2DrawQueue(")
    preview = function("private fun simulatePendingBars(", "private class StockTradeDockState(")
    require_in_order(preview, "if (listingCloseMilli(open) == 0L) break", "val close = listingCloseMilli(rawClose)",
                     "StockV2Bar(basePulseSeq + i + 1L, open, high, low, close)", "open = close")
    assert "if (MdtStorage.relistDueStockV2Symbols() > 0)" in MARKET
    assert "const val STOCK_V2_DELIST_BELOW_MILLI = 1_000L" in STORAGE
    boundary = function("private fun stockV2BoundaryReason(", "private fun riskSettingsInTx(", STORAGE)
    require_in_order(boundary, "if (price == 0L)", "if (price < STOCK_V2_DELIST_BELOW_MILLI)")
    draw_db = function("fun updateStockV2DrawQueue(", "fun clearAllStockV2DrawQueues(", STORAGE)
    require_in_order(draw_db, "row[s.lastPriceMilli] < STOCK_V2_DELIST_BELOW_MILLI")


def kotlin_source():
    rule = re.search(r"^private val DELIST_BELOW_MILLI = [^\n]+\nprivate fun listingCloseMilli\([^\n]+", MARKET, re.M)
    storage_const = re.search(r"^\s*(const val STOCK_V2_DELIST_BELOW_MILLI = [^\n]+)", STORAGE, re.M)
    guard = re.search(r"^private fun newOrderQuoteError\([^\n]+\n.*?^}", MARKET, re.M | re.S)
    bar = re.search(r"^private data class StockV2Bar\(\n.*?^\)", MARKET, re.M | re.S)
    preview = re.search(r"^private fun simulatePendingBars\(\n.*?^}", MARKET, re.M | re.S)
    risk = (ROOT / "scripts/wayzer/lib/StockV2DebtRisk.kt").read_text(encoding="utf-8")
    bounds = [line for line in risk.splitlines() if line.strip().startswith((
        "const val MAX_PRICE_MILLI =", "data class Bounds(", "fun priceBounds("))]
    assert rule and storage_const and guard and bar and preview and len(bounds) == 3
    return "\n".join(("import java.math.*\nimport kotlin.math.*", bar[0],
                      "object StockV2DebtRisk {", *bounds, "}",
                      "private data class StockV2DrawToken(val isAbs: Boolean, val value: Long, val isSpike: Boolean=false)",
                      """
object MdtStorage {
    """ + storage_const[1] + """
    data class Symbol(val symbol: String, val listingGeneration: Long, val lastPriceMilli: Long)
    data class StockV2MarketSnapshot(val symbols: List<Symbol>)
}
private fun quote(milli: Long, gen: Long = 1) =
    MdtStorage.StockV2MarketSnapshot(listOf(MdtStorage.Symbol("TEST", gen, milli)))
private val initialMarketPlaceholder = quote(2000)
""", rule[0], preview[0], guard[0], """
fun main() {
    for ((raw, expected) in listOf(0L to 0L, 1L to 0L, 999L to 0L, 1000L to 1000L,
                                    1001L to 1001L, 12500L to 12500L)) {
        check(listingCloseMilli(raw) == expected)
    }
    check(newOrderQuoteError(initialMarketPlaceholder, "TEST", 1) != null)
    check(newOrderQuoteError(quote(999), "TEST", 1) != null)
    check(newOrderQuoteError(quote(0), "TEST", 1) != null)
    check(newOrderQuoteError(quote(1000), "TEST", 1) == null)
    check(newOrderQuoteError(quote(1001), "TEST", 1) == null)
    check(newOrderQuoteError(quote(2000, 2), "TEST", 1) != null)
    check(newOrderQuoteError(quote(2000, 2), "TEST", 2) == null)
    fun absPrice(milli: Long) = StockV2DrawToken(true, milli)
    fun bars(open: Long, vararg queue: StockV2DrawToken) =
        simulatePendingBars(open, 40L, queue.toList(), 2000L)
    check(bars(999L, absPrice(2000L)).isEmpty())
    val retired = bars(2000L, absPrice(999L), absPrice(3000L)).single()
    check(retired.closeMilli == 0L && retired.lowMilli == 0L && retired.pulseSeq == 41L)
    val flat = bars(2000L, absPrice(1000L), absPrice(1001L))
    check(flat.map { it.closeMilli } == listOf(1000L, 1001L))
    check(flat.first().lowMilli < 1000L && flat.first().closeMilli == 1000L)
    check(bars(1000L, StockV2DrawToken(false, -10L), absPrice(2000L)).single().closeMilli == 0L)
    println("Stock delist close/quote/preview: 18 checks PASS")
}
"""))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--wiring-only", action="store_true")
    group.add_argument("--emit-kotlin", action="store_true")
    args = parser.parse_args()
    wiring()
    generated = kotlin_source()
    if args.emit_kotlin:
        print(generated)
    elif args.wiring_only:
        print("Stock delist wiring: PASS (Kotlin not executed)")
    else:
        with tempfile.TemporaryDirectory(prefix="stock-delist-") as tmp:
            source, jar = Path(tmp)/"StockDelistBoundary.kt", Path(tmp)/"boundary.jar"
            source.write_text(generated, encoding="utf-8")
            subprocess.run(["kotlinc", str(source), "-include-runtime", "-d", str(jar)], check=True)
            subprocess.run(["java", "-jar", str(jar)], check=True)
