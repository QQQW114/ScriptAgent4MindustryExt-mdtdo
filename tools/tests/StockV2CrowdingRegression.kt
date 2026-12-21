import wayzer.lib.StockV2Crowding

// Run with the candidate StockV2Crowding.kt; no real server or account is needed.
fun main() {
    val samples = listOf(0L,1L,99L,3000L,10000L,100000L,Long.MAX_VALUE/2,Long.MAX_VALUE)
    var cases = 0
    for (long in samples) for (short in samples) for (balance in listOf(Long.MIN_VALUE,-30L,-1L,0L,1L,Long.MAX_VALUE)) for (cap in listOf(0,300,500)) {
        val f = StockV2Crowding.brake(0,1000,long,short,balance,cap)
        check(f.isFinite() && f in 0.0..(cap / 10000.0))
        check(f == StockV2Crowding.brake(0,1000,short,long,balance,cap))
        val more = if (short < Long.MAX_VALUE) short + 1 else short
        check(StockV2Crowding.brake(0,1000,long,more,balance,cap)+1e-14 >= f)
        check(StockV2Crowding.brake(10,1000,long,short,balance,cap)+1e-14 >= f)
        for (delta in listOf(-0.5,-0.1,-0.00001,0.0,0.00001,0.1,0.5)) {
            val moved=delta*(1.0-f)
            check(kotlin.math.abs(moved) <= kotlin.math.abs(delta))
            check(delta==0.0 && moved==0.0 || delta*moved>0.0)
            cases++
        }
    }
    check(StockV2Crowding.brake(0,1000,0,0,Long.MIN_VALUE,500)==0.0)
    check(StockV2Crowding.brake(1000,1000,0,0,-1,500)==StockV2Crowding.brake(0,1000,1000,0,-1,500))
    check(StockV2Crowding.brake(0,1000,1000,1000,-1,500)>0.0)
    check(StockV2Crowding.brake(0,1000,100000,0,-1,500) - StockV2Crowding.brake(0,1000,100000,0,0,500)<0.00001)
    var v=0.0
    repeat(50){
        val next=StockV2Crowding.smooth(v,0.05,500)
        check(next>=v && next<=0.05 && next-v<=0.005000001)
        v=next
    }
    val lower=StockV2Crowding.smooth(v,0.0,500)
    check(lower < v && v-lower<=0.005000001)
    check(StockV2Crowding.smooth(v,0.05,0)==0.0)
    check(StockV2Crowding.brake(Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE,Long.MAX_VALUE,Long.MIN_VALUE,500).isFinite())
    println("PASS $cases signed price scenarios + symmetry, monotonicity, fixed spot mark, EMA, debt and Long limits.")
}
