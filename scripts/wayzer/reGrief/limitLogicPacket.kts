package wayzer.reGrief

import arc.struct.IntSet
import arc.util.Interval
import arc.util.Time
import mindustry.core.NetServer
import mindustry.world.blocks.logic.LogicBlock
import java.lang.reflect.Field

private val logicRunningField: Field? = runCatching {
    LogicBlock::class.java.getDeclaredField("running").apply { isAccessible = true }
}.getOrNull()

if (logicRunningField == null) {
    logger.warning("当前版本没有 LogicBlock.running；官方端将禁用世界处理器发包速率统计，仅保留BuildHealthChanged保护。")
}

// 带滑动平均的速率统计（单位：每秒次数）
class RateKeeper(val timeWindow: Double = 5.0) {
    private var lastTime = Time.time
    var avgCount = 0.0
    fun count(count: Int = 1) {
        val delta = (Time.time - lastTime).coerceAtLeast(0f)
        if (delta >= Time.toSeconds) {
            val seconds = delta / Time.toSeconds
            avgCount *= (1.0 - seconds / timeWindow).coerceAtLeast(0.0)
            lastTime = Time.time
        }
        if (count > 0) {
            avgCount += count / timeWindow
        }
    }
}

private val packetCounts = mutableMapOf<Class<*>, Int>()
private val interval = Interval()
val packetRate = RateKeeper()
private val sendPacketEventClass: Class<*>? = runCatching { Class.forName("mindustryX.events.SendPacketEvent") }.getOrNull()
private val eventConField: Field? = sendPacketEventClass?.let { cls ->
    runCatching { cls.getField("con") }.getOrNull()
}
private val eventPacketField: Field? = sendPacketEventClass?.let { cls ->
    runCatching { cls.getField("packet") }.getOrNull()
}

private fun logicBlockRunning(): Boolean {
    val field = logicRunningField ?: return false
    return runCatching { field.getBoolean(null) }.getOrDefault(false)
}

private fun handleSendPacketEvent(event: Any) {
    val conField = eventConField ?: return
    val con = runCatching { conField.get(event) }.getOrNull()
    if (con == null && logicBlockRunning() && state.isGame) {
        packetRate.count()
        val packet = eventPacketField?.let { runCatching { it.get(event) }.getOrNull() }
        if (packet != null) {
            val cls = packet::class.java
            packetCounts[cls] = (packetCounts[cls] ?: 0) + 1
        }
        if (packetRate.avgCount > 2000) {
            if (state.rules.disableWorldProcessors) return
            state.rules.disableWorldProcessors = true
            broadcast("[red]世界处理器发包严重，禁用世界处理器。请联系地图作者优化.".with())
        } else if (interval.get(30 * 60f)) {
            if (packetRate.avgCount > 1000) {
                val top = packetCounts.entries
                    .sortedByDescending { it.value }
                    .take(10)
                    .map { it.key.simpleName to it.value }
                broadcast(
                    "[red]世界处理器发包超限, 未来将被禁用，请联系地图作者优化。当前值: {avg}/s\n{list|joinLines}".with(
                        "avg" to "%.2f".format(packetRate.avgCount),
                        "list" to top,
                    )
                )
            }
            packetCounts.clear()
        }
    }
}

if (sendPacketEventClass != null && eventConField != null) {
    listen<Any>(sendPacketEventClass) { event ->
        handleSendPacketEvent(event)
    }
} else {
    logger.warning("未检测到 MindustryX SendPacketEvent；官方端禁用世界处理器发包速率统计，仅保留BuildHealthChanged保护。")
}

val healthChanged = RateKeeper(3.0)
val NetServer.buildHealthChanged: IntSet by reflectDelegate()
listen(EventType.Trigger.update) {
    if (!state.isPlaying) return@listen
    healthChanged.count(netServer.buildHealthChanged.size)
    if (healthChanged.avgCount > 100_000) {
        if (state.rules.disableWorldProcessors) return@listen
        state.rules.disableWorldProcessors = true
        broadcast("[red]世界处理器发包严重，禁用世界处理器。请联系地图作者优化.".with())
        broadcast("BuildHealthChanged ${healthChanged.avgCount.toInt()}/s".asPlaceHoldString())
    }
}

listen<EventType.ResetEvent> {
    packetCounts.clear()
    packetRate.avgCount = 0.0
    healthChanged.avgCount = 0.0
}

command("debugLogicPacket", "查看逻辑发包速率") {
    permission = dotId
    body {
        val top = packetCounts.entries
            .sortedByDescending { it.value }
            .take(15)
            .map { it.key.simpleName to it.value }
        reply(
            """
            血量变化: ${healthChanged.avgCount.toInt()}/s
            当前发包速率: ${packetRate.avgCount.toInt()}/s
            $top
        """.trimIndent().asPlaceHoldString()
        )
    }
}
