@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")

package wayzer.reGrief

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.net.NetConnection
import wayzer.lib.MdtStorage
import wayzer.user.TrustLevel
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.time.Duration

name = "上行流量统计"

private val trustLevel = contextScript<TrustLevel>()

private val TRAFFIC_BUDGET_MBPS_KEY = "trafficMonitor.budgetMbps"
private val defaultBudgetMbps by config.key(18.0, "实验性上行预算(Mbps)")
private val sampleMillis by config.key(2_000L, "上行统计采样间隔(ms)")
private val historySamples by config.key(30, "上行统计保留采样数")
private val averageSamples by config.key(3, "上行显示滑动平均采样数")
private val worldLoadTransferWindowMillis by config.key(20_000L, "换图后世界流保护窗口时长(ms)")
private val transferWindowTailMillis by config.key(8_000L, "入服或重同步结束后的传输尾波缓冲时长(ms)")
private val maxActiveJoinAgeMillis by config.key(25_000L, "单个入服或资产连接计入传输保护窗口的最长时长(ms)，防止半开僵尸连接长期锁死压力判定")

// 上行统计来源：Windows 网卡累计 Sent 字节（netstat -e）。
// 本系统仅支持 Windows（生产与开发均为 Windows，不支持 Linux）。
private val NIC_COUNTER_COMMAND = listOf("netstat", "-e")
private val NIC_BYTES_LINE_REGEX = Regex("""^(\S+)\s+(\d+)\s+(\d+)\s*$""")
private val UINT32_MODULO = 1L shl 32
private val MAX_WRAP_DELTA_BYTES = 512L * 1024L * 1024L

data class NetworkTransferSnapshot(
    val activeStreams: Int = 0,
    val joiningConnections: Int = 0,
    val oldestJoiningMillis: Long = 0L,
    val tcpQueuedBytes: Long = 0L,
    val maxTcpQueuedBytes: Int = 0,
    val congestedConnections: Int = 0,
    val inTransferWindow: Boolean = false,
    val transferWindowReason: String = "",
)

data class ResyncCoordinatorSnapshot(
    val activeReason: String? = null,
    val queuedTasks: Int = 0,
    val recoveryUntilMillis: Long = 0L,
    val enabled: Boolean = false,
)

private data class TrafficSample(
    val bytes: Long,
    val durationMillis: Long,
    val network: NetworkTransferSnapshot,
) {
    val mbps: Double get() = if (durationMillis <= 0) 0.0 else bytes * 8.0 / durationMillis / 1000.0
}

private data class TcpQueueAccessor(
    val conClass: Class<*>,
    val connectionField: Field,
    val bufferSizeMethod: Method,
)

private val lock = Any()
private val samples = ArrayDeque<TrafficSample>()
private var lastNicSentBytes: Long = -1L
private var lastSampleMillis = System.currentTimeMillis()
private var lastTransferActivityMillis = 0L
private var worldLoadTransferUntilMillis = 0L
// 由 serverPressure 使用；放在较长期存活的流量监控脚本中，避免单独热重载
// serverPressure/syncThrottle 在同一回合重复播报同步限制介入提示。
private var throttleRestrictionAnnouncementSentState = false
private var lastThrottleAnnouncementMillisState = 0L
@Volatile private var resyncCoordinator = ResyncCoordinatorSnapshot()
@Volatile private var cachedTcpQueueAccessor: TcpQueueAccessor? = null

fun throttleRestrictionAnnouncementSent(): Boolean = synchronized(lock) {
    throttleRestrictionAnnouncementSentState
}

fun lastThrottleRestrictionAnnouncementMillis(): Long = synchronized(lock) {
    lastThrottleAnnouncementMillisState
}

fun markThrottleRestrictionAnnouncementSent() = synchronized(lock) {
    throttleRestrictionAnnouncementSentState = true
    lastThrottleAnnouncementMillisState = System.currentTimeMillis()
}

fun resetThrottleRestrictionAnnouncement() = synchronized(lock) {
    throttleRestrictionAnnouncementSentState = false
}

listen<EventType.WorldLoadEvent> {
    resetThrottleRestrictionAnnouncement()
    val now = System.currentTimeMillis()
    synchronized(lock) {
        worldLoadTransferUntilMillis = now + worldLoadTransferWindowMillis.coerceAtLeast(0L)
        lastTransferActivityMillis = maxOf(lastTransferActivityMillis, now)
    }
}

listen<EventType.ResetEvent> {
    resetThrottleRestrictionAnnouncement()
}

fun updateResyncCoordinatorStatus(
    activeReason: String?,
    queuedTasks: Int,
    recoveryUntilMillis: Long,
    enabled: Boolean,
) {
    resyncCoordinator = ResyncCoordinatorSnapshot(activeReason, queuedTasks, recoveryUntilMillis, enabled)
    if (enabled && (activeReason != null || recoveryUntilMillis > System.currentTimeMillis())) {
        synchronized(lock) {
            lastTransferActivityMillis = maxOf(lastTransferActivityMillis, System.currentTimeMillis())
        }
    }
}

@Volatile private var trafficBudgetMbpsCache: Double? = null

fun trafficBudgetMbps(): Double = trafficBudgetMbpsCache ?: defaultBudgetMbps

fun trafficRecoverMbps(): Double = trafficBudgetMbps() * 0.9

fun setTrafficBudgetMbps(value: Double) {
    val fixed = value.coerceAtLeast(0.1)
    trafficBudgetMbpsCache = fixed
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(TRAFFIC_BUDGET_MBPS_KEY, fixed.toString()) }
    }
}

fun currentTrafficMbps(): Double = synchronized(lock) { samples.lastOrNull()?.mbps ?: 0.0 }
fun currentSyncTrafficMbps(): Double = synchronized(lock) { samples.lastOrNull()?.mbps ?: 0.0 }
fun currentTransferTrafficMbps(): Double = synchronized(lock) { samples.lastOrNull()?.mbps ?: 0.0 }

fun averageTrafficMbps(count: Int = averageSamples): Double = synchronized(lock) {
    samples.takeLast(count.coerceAtLeast(1)).map { it.mbps }.averageOrZero()
}

fun averageSyncTrafficMbps(count: Int = averageSamples): Double = synchronized(lock) {
    samples.takeLast(count.coerceAtLeast(1)).map { it.mbps }.averageOrZero()
}

fun averageTransferTrafficMbps(count: Int = averageSamples): Double = synchronized(lock) {
    samples.takeLast(count.coerceAtLeast(1)).map { it.mbps }.averageOrZero()
}

private fun List<Double>.averageOrZero(): Double = if (isEmpty()) 0.0 else average()

// 网卡聚合统计无法区分包类型/包数，以下两项仅为兼容旧调用方保留。
fun lastTrafficPackets(): Long = 0L

fun topTrafficPackets(limit: Int = 5): List<Pair<String, Long>> = emptyList()

fun networkTransferSnapshot(): NetworkTransferSnapshot = synchronized(lock) {
    samples.lastOrNull()?.network ?: liveNetworkSnapshot()
}

fun activeWorldTransferCount(): Int = networkTransferSnapshot().activeStreams
fun pendingJoinCount(): Int = networkTransferSnapshot().joiningConnections
fun oldestPendingJoinMillis(): Long = networkTransferSnapshot().oldestJoiningMillis
fun tcpQueuedBytes(): Long = networkTransferSnapshot().tcpQueuedBytes
fun congestedConnectionCount(): Int = networkTransferSnapshot().congestedConnections
fun isInTransferWindow(): Boolean = networkTransferSnapshot().inTransferWindow

fun perPlayerTrafficMbps(): Double {
    val players = Groups.player.size()
    if (players <= 0) return 0.0
    return averageTrafficMbps() / players
}

fun trafficStatusText(): String {
    val budget = trafficBudgetMbps()
    val current = currentTrafficMbps()
    val avg = averageTrafficMbps()
    val perPlayer = perPlayerTrafficMbps()
    val network = networkTransferSnapshot()
    val coordinator = resyncCoordinator
    val recoveryLeft = (coordinator.recoveryUntilMillis - System.currentTimeMillis()).coerceAtLeast(0L)
    val coordinatorState = when {
        !coordinator.enabled -> "[gray]未启用"
        coordinator.activeReason != null -> "[yellow]执行中：[white]${coordinator.activeReason}"
        recoveryLeft > 0L -> "[cyan]恢复间隔 [white]${(recoveryLeft + 999L) / 1000L}s"
        else -> "[green]空闲"
    }
    val transferState = if (network.inTransferWindow) {
        "[yellow]保护中(${network.transferWindowReason.ifBlank { "传输尖峰" }})"
    } else {
        "[green]正常"
    }
    return """
        |[cyan]网卡上行：[white]${formatMbps(current)} Mbps[]（${formatMbps(avg)} Mbps 平均，人均 [white]${formatMbps(perPlayer)} Mbps[]）
        |[cyan]上行预算：[white]${formatMbps(budget)} Mbps[] / 恢复线 [white]${formatMbps(trafficRecoverMbps())} Mbps
        |[cyan]传输窗口：$transferState[]，活动流 [white]${network.activeStreams}[]，待加入 [white]${network.joiningConnections}[]（最老 [white]${network.oldestJoiningMillis / 1000}s[]）
        |[cyan]TCP待发：[white]${formatBytes(network.tcpQueuedBytes)}[]，最大单连接 [white]${formatBytes(network.maxTcpQueuedBytes.toLong())}[]，拥塞连接 [white]${network.congestedConnections}
        |[cyan]内部完整同步：$coordinatorState[]，队列 [white]${coordinator.queuedTasks}
    """.trimMargin()
}

/**
 * 读取 Windows 网卡累计 Sent 字节。netstat -e 输出按系统语言本地化，行标签不可靠；
 * 这里按结构取第一个「一个标签 + 两个整数」的行（即 Bytes 行），第二列整数为累计 Sent 字节。
 */
private fun readNicSentBytes(): Long = runCatching {
    val process = ProcessBuilder(NIC_COUNTER_COMMAND).redirectErrorStream(true).start()
    val text = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    process.waitFor()
    text.lineSequence()
        .map { it.trim() }
        .mapNotNull { NIC_BYTES_LINE_REGEX.find(it) }
        .firstOrNull()
        ?.let { it.groupValues[3].toLongOrNull() }
        ?: -1L
}.getOrDefault(-1L)

private fun computeDeltaBytes(previous: Long, current: Long): Long {
    if (previous < 0L || current < 0L) return 0L
    if (current >= previous) return current - previous
    // Windows netstat -e 的字节计数器为 32 位无符号整型，约每 4GB 回绕一次。
    if (previous < UINT32_MODULO && current < UINT32_MODULO) {
        val wrapped = (UINT32_MODULO - previous) + current
        if (wrapped in 0L..MAX_WRAP_DELTA_BYTES) return wrapped
    }
    return 0L
}

private fun resolveTcpQueueAccessor(con: NetConnection): TcpQueueAccessor? {
    val cls = con.javaClass
    cachedTcpQueueAccessor?.let { cached ->
        if (cached.conClass === cls) return cached
    }
    val resolved = runCatching {
        val field = cls.getField("connection")
        val arcCon = field.get(con) ?: return null
        val method = arcCon.javaClass.getMethod("getTcpWriteBufferSize")
        TcpQueueAccessor(cls, field, method)
    }.getOrNull() ?: return null
    cachedTcpQueueAccessor = resolved
    return resolved
}

private fun tcpQueueBytes(con: NetConnection): Int = runCatching {
    val accessor = resolveTcpQueueAccessor(con) ?: return 0
    val arcConnection = accessor.connectionField.get(con) ?: return 0
    (accessor.bufferSizeMethod.invoke(arcConnection) as Number).toInt()
}.getOrDefault(0)

private fun liveNetworkSnapshot(): NetworkTransferSnapshot {
    val now = System.currentTimeMillis()
    val connections = net.connections.toList()
    var tcpTotal = 0L
    var tcpMax = 0
    var congested = 0
    var joiningCount = 0
    var freshJoiningCount = 0
    var oldestJoining = 0L
    var assetStreams = 0
    var freshAssetStreams = 0
    val maxJoinAge = maxActiveJoinAgeMillis.coerceAtLeast(5_000L)

    for (con in connections) {
        val q = tcpQueueBytes(con)
        tcpTotal += q.toLong()
        if (q > tcpMax) tcpMax = q
        // B477+ 服务端 TCP write buffer 默认 32768B，超过 24KB 视为明显积压。
        if (q >= 24 * 1024) congested++
        if (!con.hasDisconnected) {
            val waitMs = (now - con.connectTime).coerceAtLeast(0L)
            if (con.hasBegunConnecting && !con.hasConnected) {
                joiningCount++
                if (waitMs > oldestJoining) oldestJoining = waitMs
                // 超时半开/卡握手连接（如弱网丢包）仍计入观测，但不应无限期延长传输保护窗口。
                if (waitMs <= maxJoinAge) freshJoiningCount++
            }
            if (con.determiningAssets || con.receivingAssets) {
                assetStreams++
                if (con.hasConnected || waitMs <= maxJoinAge) freshAssetStreams++
            }
        }
    }

    val coordinator = resyncCoordinator
    val resyncActive = coordinator.enabled &&
        (coordinator.activeReason != null || now < coordinator.recoveryUntilMillis)
    val activeStreams = assetStreams + if (resyncActive) 1 else 0
    val freshTransferActive = freshJoiningCount > 0 || freshAssetStreams > 0 || resyncActive

    val worldLoadActive: Boolean
    val tailActive: Boolean
    synchronized(lock) {
        if (freshTransferActive) {
            lastTransferActivityMillis = maxOf(lastTransferActivityMillis, now)
        }
        worldLoadActive = now < worldLoadTransferUntilMillis
        val tailWindow = transferWindowTailMillis.coerceAtLeast(0L)
        tailActive = tailWindow > 0L &&
            lastTransferActivityMillis > 0L &&
            now - lastTransferActivityMillis < tailWindow
    }

    val reason = when {
        worldLoadActive -> "换图世界流"
        resyncActive -> coordinator.activeReason?.let { "内部重同步:$it" } ?: "内部重同步恢复"
        freshAssetStreams > 0 -> "资产传输"
        freshJoiningCount > 0 -> "玩家入服世界流"
        tailActive -> "传输尾波"
        else -> ""
    }

    return NetworkTransferSnapshot(
        activeStreams = activeStreams,
        joiningConnections = joiningCount,
        oldestJoiningMillis = oldestJoining,
        tcpQueuedBytes = tcpTotal,
        maxTcpQueuedBytes = tcpMax,
        congestedConnections = congested,
        inTransferWindow = reason.isNotEmpty(),
        transferWindowReason = reason,
    )
}

private suspend fun rotateSample() {
    val now = System.currentTimeMillis()
    val duration = (now - lastSampleMillis).coerceAtLeast(1L)
    val network = liveNetworkSnapshot()
    val sent = withContext(Dispatchers.IO) { readNicSentBytes() }
    val bytes = computeDeltaBytes(lastNicSentBytes, sent)
    if (sent >= 0L) lastNicSentBytes = sent
    synchronized(lock) {
        samples.addLast(TrafficSample(bytes, duration, network))
        while (samples.size > historySamples.coerceAtLeast(1)) samples.removeFirst()
        lastSampleMillis = now
    }
}

private fun canChangeBudget(operator: Player?): Boolean =
    operator == null || with(trustLevel) { isSeniorAdminOrHigher(operator) }

private fun formatMbps(value: Double): String = "%.2f".format(value)

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.2f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

registerVar("scoreboard.ext.traffic", "MDT总上行", DynamicVar {
    val total = averageTrafficMbps()
    if (total <= 0.01 && Groups.player.size() == 0) return@DynamicVar null
    "{cK}总上行: {cV}${formatMbps(total)} Mbps".with()
})

onEnable {
    lastSampleMillis = System.currentTimeMillis()
    lastNicSentBytes = -1L
    lastTransferActivityMillis = 0L
    worldLoadTransferUntilMillis = 0L
    launch(Dispatchers.IO) {
        val loaded = runCatching {
            MdtStorage.getSetting(TRAFFIC_BUDGET_MBPS_KEY)?.toDoubleOrNull()?.takeIf { it > 0.0 }
        }.getOrNull()
        trafficBudgetMbpsCache = loaded ?: defaultBudgetMbps
    }
    logger.info("上行流量统计已启用：Windows 网卡累计字节（netstat -e，采样间隔 ${sampleMillis.coerceAtLeast(500L)}ms），仅支持 Windows。")
    launch(Dispatchers.game) {
        while (true) {
            delay(Duration.ofMillis(sampleMillis.coerceAtLeast(500L)).toMillis())
            rotateSample()
        }
    }
}

command("traffic", "查看/设置上行") {
    usage = "[status|budget <Mbps>|reset]"
    aliases = listOf("上行", "流量")
    body {
        when (arg.getOrNull(0)?.lowercase() ?: "status") {
            "status", "状态" -> reply(trafficStatusText().with())
            "budget", "预算" -> {
                if (!canChangeBudget(player)) returnReply("[red]权限不足：只有 4级/admin 或控制台可以修改上行预算。".with())
                val value = arg.getOrNull(1)?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: replyUsage()
                setTrafficBudgetMbps(value)
                reply("[green]已设置上行预算为 [white]${formatMbps(value)} Mbps".with())
            }
            "reset", "重置" -> {
                synchronized(lock) {
                    samples.clear()
                    lastSampleMillis = System.currentTimeMillis()
                }
                lastNicSentBytes = -1L
                reply("[green]已重置上行统计窗口。".with())
            }
            else -> replyUsage()
        }
    }
}
