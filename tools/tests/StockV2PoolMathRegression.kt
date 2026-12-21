import wayzer.lib.StockV2PoolMath as P

// Compile alongside the production StockV2PoolMath.kt; no game or database starts.
fun main() {
    fun tax(g: Long): Long {
        val scaled = minOf(500L,g) + 10L*(g-500L).coerceIn(0L,1500L) +
            25L*(g-2000L).coerceIn(0L,8000L) + 45L*(g-10000L).coerceAtLeast(0L)
        return if (g > 0) (scaled+99L)/100L else 0
    }
    val m=3000L
    for ((side, close) in listOf("LONG" to 110000L, "SHORT" to 90000L)) {
        val raw=P.leverageRaw(m,2,side,100000,close)
        check(raw==600L)
        check(P.leverageQuote(raw,m,::tax)==P.Quote(15,585))
        check(P.leverageNet(minOf(291L,raw),m,::tax)==288L) // Diagnostic: old pool cap
        val afterPayout=291L-raw
        val refill=P.split(afterPayout,tax(raw),60)
        check(afterPayout + refill.toPool == -294L && refill.burned==0L)
    }
    check(P.leverageNet(P.leverageRaw(m,2,"LONG",100000,104850),m,::tax)==288L)
    check(P.leverageNet(P.leverageRaw(m,2,"LONG",100000,90000),m,::tax)==-630L)
    check(P.leverageRaw(m,20,"LONG",100,200)==4500L)
    check(P.leverageRaw(m,21,"LONG",100,200)==3000L)
    check(P.leverageRaw(Long.MAX_VALUE,20,"LONG",1,Long.MAX_VALUE)==Long.MAX_VALUE)
    check(P.leverageRaw(11L,2,"LONG",100,1000)==16L)
    check(P.leverageRaw(100,2,"LONG",400,401)==1L)
    check(P.leverageRaw(100,2,"SHORT",400,401)==-1L)
    check(P.leverageQuote(-m,m,::tax)==P.Quote(0,-m))
    check(P.leverageQuote(0,m,::tax)==P.Quote(30,-30))
    check(P.spot(3408,3000,120)==P.Spot(3288,408,120))
    check(P.spot(89,100,1)==P.Spot(88,0,12))
    check(P.spot(101,100,3)==P.Spot(98,1,3)) // gross profit despite post-tax loss
    check(P.spot(100,100,1)==P.Spot(99,0,1))
    check(P.split(-10,30,60)==P.Split(22,8))
    check(P.split(-100,80,0)==P.Split(80,0))
    check(P.split(-10,10,0)==P.Split(10,0))
    check(P.split(0,2,60)==P.Split(1,1))
    check(P.split(Long.MIN_VALUE,Long.MAX_VALUE,0)==P.Split(Long.MAX_VALUE,0))
    check(P.split(Long.MAX_VALUE,Long.MAX_VALUE,100)==P.Split(Long.MAX_VALUE,0))
    check(P.dailyGrant(-5000,1000,1000)==1000L)
    check(P.dailyGrant(800,1000,1000)==1000L)
    check(P.dailyGrant(1200,1000,1000)==1000L)
    check(P.dailyGrant(1200,1000,0)==0L)
    check(P.dailyGrant(Long.MAX_VALUE-10,1000,1000)==10L)
    check(P.dailyGrant(Long.MIN_VALUE,Long.MAX_VALUE,Long.MAX_VALUE)==Long.MAX_VALUE)
    check(runCatching { P.split(0,1,101) }.isFailure)
    var checks=0L
    for(b in -17L..19L) for(p in listOf(0,1,40,60,99,100)) {
        for(gross in 0L..30L) for(basis in 0L..30L) for(fee in 0L..minOf(5L,gross)) {
            val q=P.spot(gross,basis,fee)
            val x=P.split(b-q.grossProfit,q.recycle,p)
            check(q.netProceeds-basis - q.grossProfit+x.toPool+x.burned==0L)
            check(x.toPool+x.burned==q.recycle)
            checks++
        }
        for(raw in -30L..45L) {
            val q=P.leverageQuote(raw,30,::tax)
            val debit=maxOf(0L,raw)
            val recovered=if(raw>0) q.fee else -q.net
            val r=P.split(b-debit,recovered,p)
            check(q.net-debit+r.toPool+r.burned==0L)
            check(q.net >= -30L)
            checks++
        }
    }
    println("StockV2PoolMath OK; checked $checks conservation scenarios plus explicit edge cases")
}
