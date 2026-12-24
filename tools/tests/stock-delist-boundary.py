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


def function(signature, following):
    return MARKET.split(signature, 1)[1].split(following, 1)[0]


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
    assert "if (MdtStorage.relistDueStockV2Symbols() > 0)" in MARKET


def kotlin_source():
    rule = re.search(r"^private val DELIST_BELOW_MILLI = [^\n]+\nprivate fun listingCloseMilli\([^\n]+", MARKET, re.M)
    guard = re.search(r"^private fun newOrderQuoteError\([^\n]+\n.*?^}", MARKET, re.M | re.S)
    assert rule and guard
    return "\n".join((rule[0], """
object MdtStorage {
    data class Symbol(val symbol: String, val listingGeneration: Long, val lastPriceMilli: Long)
    data class StockV2MarketSnapshot(val symbols: List<Symbol>)
}
private fun quote(milli: Long, gen: Long = 1) =
    MdtStorage.StockV2MarketSnapshot(listOf(MdtStorage.Symbol("TEST", gen, milli)))
private val initialMarketPlaceholder = quote(2000)
""", guard[0], """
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
    println("Stock delist close/quote: 13 checks PASS")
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
