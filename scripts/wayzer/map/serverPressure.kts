@file:Depends("wayzer/map/performanceGuard", "性能优化模式")
@file:Depends("wayzer/reGrief/trafficMonitor", "上行流量估算")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")

package wayzer.map

import arc.Core
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.type.UnitType
import wayzer.lib.MdtStorage
import wayzer.reGrief.TrafficMonitor
import wayzer.user.TrustLevel
import java.lang.management.ManagementFactory
import java.time.Duration
import kotlin.math.roundToInt

name = "服务器压力判断"

private val perfGuard = contextScript<PerformanceGuard>()
private val trafficMonitor = contextScript<TrafficMonitor>()
private val trustLevel = contextScript<TrustLevel>()

private val checkIntervalMillis by config.key(5_000L, "压力判断间隔(ms)")
private val sampleSize by config.key(6, "TPS滑动平均采样数")
private val defaultTpsLevel1 by config.key(45, "压力等级1 TPS阈值")
private val defaultTpsLevel2 by config.key(35, "压力等级2 TPS阈值")
private val defaultTpsLevel3 by config.key(30, "实验性压力等级3 TPS阈值")
private val defaultTpsLevel4 by config.key(25, "压力等级4 TPS阈值")
private val defaultRecoverTps by config.key(55, "TPS恢复阈值")
private val earlyLowTpsThreshold by config.key(15, "换图暖机期间提前触发TPS保护的均值阈值")
private val recoverSamplesRequired by config.key(2, "退出压力需要连续恢复采样数")
private val downgradeSamplesRequired by config.key(2, "压力降级需要连续稳定采样数")
private val trafficUpgradeSamplesRequired by config.key(2, "游戏同步上行压力升档需要连续超限采样数")
private val trafficWarnRatio by config.key(1.0, "上行压力等级1预算倍率")
private val trafficLimitRatio by config.key(1.15, "上行压力等级2预算倍率")
private val trafficCriticalRatio by config.key(1.40, "上行压力等级3预算倍率")
private val throttleBaseInterval by config.key(240L, "v159网络压力同步限制等级1间隔(ms)")
private val throttleStepInterval by config.key(40L, "v159网络压力同步限制每级增加间隔(ms)")
private val throttleMaxLevel by config.key(3, "上行超限同步限制最高等级")
private val throttleRecoverSamplesRequired by config.key(1, "同步限制退出需要连续恢复采样数")
private val throttleDowngradeSamplesRequired by config.key(1, "同步限制降级需要连续稳定采样数")
private val throttleMinActiveMillis by config.key(5_000L, "同步限制启用后最短保持时间(ms)")
private val throttleAnnounceMinIntervalMillis by config.key(180_000L, "跨地图同步限制广播最短间隔(ms)")
private val TPS_THRESHOLDS_KEY = "serverPressure.tpsThresholds"

private data class TpsThresholds(
    val level1: Int,
    val level2: Int,
    val level3: Int,
    val level4: Int,
    val recover: Int,
)

data class ThrottleAppliedSnapshot(
    val snapshotIntervalMillis: Int = 200,
    val baseIntervalMillis: Int = 200,
    val blockSyncThrottled: Boolean = false,
    val blockSyncIntervalSeconds: Int = 6,
    val planPreviewIntervalMillis: Long = 500L,
    val healthSyncIntervalMillis: Long = 500L,
    val enabled: Boolean = false,
)

data class PressureSnapshot(
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val mode: String = "normal",
    val level: Int = 0,
    val tpsLevel: Int = 0,
    val trafficLevel: Int = 0,
    val networkLevel: Int = 0,
    val throttleLevel: Int = 0,
    val throttleIntervalMillis: Long = 0L,
    val currentTps: Int = 60,
    val averageTps: Double = 60.0,
    val currentTrafficMbps: Double = 0.0,
    val averageTrafficMbps: Double = 0.0,
    val currentSyncTrafficMbps: Double = 0.0,
    val averageSyncTrafficMbps: Double = 0.0,
    val averageTransferTrafficMbps: Double = 0.0,
    val trafficBudgetMbps: Double = 18.0,
    val perPlayerTrafficMbps: Double = 0.0,
    val inTransferWindow: Boolean = false,
    val transferWindowReason: String = "",
    val pendingJoins: Int = 0,
    val activeStreams: Int = 0,
    val oldestPendingJoinMillis: Long = 0L,
    val tcpQueuedBytes: Long = 0L,
    val congestedConnections: Int = 0,
    val players: Int = 0,
    val units: Int = 0,
    val bullets: Int = 0,
    val syncEntities: Int = 0,
    val reason: String = "正常",
)

private val tpsSamples = ArrayDeque<Int>()
private var snapshot = PressureSnapshot()
@Volatile private var throttleApplied = ThrottleAppliedSnapshot()
private var throttleLevelState = 0
private var trafficOverBudgetSamples = 0
private var trafficRecoverSamples = 0
private var throttleDowngradeCandidateLevel = -1
private var throttleDowngradeSamples = 0
private var throttleActiveSinceMillis = 0L
private var recoverSamples = 0
private var downgradeCandidateLevel = -1
private var downgradeSamples = 0
private var trafficLevelState = 0
private var trafficUpgradeCandidateLevel = 0
private var trafficUpgradeSamples = 0
private var tpsThresholdCache: TpsThresholds? = null
private var lastUpdateErrorLogMillis = 0L
private var lastThrottleAnnouncementErrorMillis = 0L
private var lastPressureBroadcastErrorMillis = 0L
private var localThrottleRestrictionAnnounced = false

fun updateThrottleAppliedStatus(
    snapshotIntervalMillis: Int,
    baseIntervalMillis: Int,
    blockSyncThrottled: Boolean,
    blockSyncIntervalSeconds: Int,
    planPreviewIntervalMillis: Long,
    healthSyncIntervalMillis: Long,
    enabled: Boolean,
) {
    throttleApplied = ThrottleAppliedSnapshot(
        snapshotIntervalMillis = snapshotIntervalMillis,
        baseIntervalMillis = baseIntervalMillis,
        blockSyncThrottled = blockSyncThrottled,
        blockSyncIntervalSeconds = blockSyncIntervalSeconds,
        planPreviewIntervalMillis = planPreviewIntervalMillis,
        healthSyncIntervalMillis = healthSyncIntervalMillis,
        enabled = enabled,
    )
}

fun currentThrottleApplied(): ThrottleAppliedSnapshot = throttleApplied

private fun safePressureBroadcast(label: String, action: () -> Unit): Boolean {
    return runCatching {
        action()
        true
    }.getOrElse {
        val now = System.currentTimeMillis()
        if (now - lastPressureBroadcastErrorMillis >= 30_000L) {
            lastPressureBroadcastErrorMillis = now
            logger.warning("服务器压力广播失败($label)，下一轮仍会继续：${it.message}")
        }
        false
    }
}

private fun currentTps(): Int = Core.graphics.framesPerSecond.coerceIn(0, 255)

private fun defaultTpsThresholds(): TpsThresholds =
    normalizeTpsThresholds(defaultTpsLevel1, defaultTpsLevel2, defaultTpsLevel3, defaultTpsLevel4, defaultRecoverTps)

private fun normalizeTpsThresholds(level1: Int, level2: Int, level3: Int, level4: Int, recover: Int): TpsThresholds {
    val ordered = listOf(level1, level2, level3, level4).map { it.coerceIn(1, 255) }
        .zipWithNext()
        .all { (a, b) -> a > b }
    if (!ordered) return TpsThresholds(45, 35, 30, 25, 55)
    val l1 = level1.coerceIn(1, 255)
    return TpsThresholds(
        l1,
        level2.coerceIn(1, 255),
        level3.coerceIn(1, 255),
        level4.coerceIn(1, 255),
        recover.coerceIn(l1, 255),
    )
}

private fun parseTpsThresholds(raw: String?): TpsThresholds? {
    val parts = raw?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()
    if (parts.size < 5) return null
    return normalizeTpsThresholds(parts[0], parts[1], parts[2], parts[3], parts[4])
}

private fun tpsThresholds(): TpsThresholds = tpsThresholdCache ?: defaultTpsThresholds()

private fun saveTpsThresholds(thresholds: TpsThresholds?) {
    tpsThresholdCache = thresholds ?: defaultTpsThresholds()
    val raw = thresholds?.let { "${it.level1},${it.level2},${it.level3},${it.level4},${it.recover}" }
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(TPS_THRESHOLDS_KEY, raw) }
    }
    tpsSamples.clear()
    recoverSamples = 0
    resetDowngradeCandidate()
    resetTrafficUpgradeState()
}

private fun thresholdText(thresholds: TpsThresholds = tpsThresholds()): String =
    "L1<${thresholds.level1} / L2<${thresholds.level2} / L3<${thresholds.level3} / L4<${thresholds.level4} / 恢复≥${thresholds.recover}"

private fun canManagePressure(operator: Player?): Boolean {
    if (operator == null) return true
    return with(trustLevel) { hasTrustLevel(operator, "3+") }
}

private fun averageTps(): Double {
    val limit = sampleSize.coerceAtLeast(1)
    while (tpsSamples.size >= limit) tpsSamples.removeFirst()
    tpsSamples.addLast(currentTps())
    return tpsSamples.sum().toDouble() / tpsSamples.size
}

private fun tpsPressureLevel(mode: String, avg: Double, previousTpsLevel: Int): Int {
    val thresholds = tpsThresholds()
    if (mode == "off") return 0
    if (avg < thresholds.level4) return 4
    if (avg < thresholds.level3) return 3
    if (avg < thresholds.level2) return 2
    if (avg < thresholds.level1) return 1
    // 已进入 TPS 压力后，必须回升至 recover 恢复线以上才归零，避免在 L1 阈值附近频繁抖动。
    return if (previousTpsLevel > 0 && avg < thresholds.recover) 1 else 0
}

private fun resetTrafficUpgradeState() {
    trafficLevelState = 0
    trafficUpgradeCandidateLevel = 0
    trafficUpgradeSamples = 0
}

private fun stabilizeTrafficLevel(mode: String, rawTraffic: Int): Int {
    if (mode == "off") {
        resetTrafficUpgradeState()
        return 0
    }
    val required = trafficUpgradeSamplesRequired.coerceAtLeast(1)
    if (rawTraffic <= trafficLevelState) {
        trafficLevelState = rawTraffic
        trafficUpgradeCandidateLevel = 0
        trafficUpgradeSamples = 0
        return trafficLevelState
    }
    // 只要连续采样均高于当前等级即累计确认，并取窗口内最低目标等级，
    // 避免 L2/L3 交替波动把防抖计数器反复清零导致无法升档。
    if (trafficUpgradeSamples <= 0) {
        trafficUpgradeCandidateLevel = rawTraffic
        trafficUpgradeSamples = 1
    } else {
        trafficUpgradeCandidateLevel = minOf(trafficUpgradeCandidateLevel, rawTraffic)
        trafficUpgradeSamples++
    }
    if (trafficUpgradeSamples >= required) {
        trafficLevelState = trafficUpgradeCandidateLevel
        trafficUpgradeCandidateLevel = 0
        trafficUpgradeSamples = 0
    }
    return trafficLevelState
}

private fun resetThrottleStability(clearActiveSince: Boolean = true) {
    trafficRecoverSamples = 0
    throttleDowngradeCandidateLevel = -1
    throttleDowngradeSamples = 0
    if (clearActiveSince) throttleActiveSinceMillis = 0L
}

private fun resetThrottleState() {
    throttleLevelState = 0
    trafficOverBudgetSamples = 0
    resetThrottleStability(clearActiveSince = true)
}

private fun stableThrottleLevel(rawTarget: Int, trafficAvg: Double, recoverMbps: Double): Int {
    val maxLevel = throttleMaxLevel.coerceAtLeast(0)
    if (maxLevel <= 0) {
        resetThrottleState()
        return 0
    }

    val previous = throttleLevelState.coerceIn(0, maxLevel)
    if (previous != throttleLevelState) throttleLevelState = previous
    val target = rawTarget.coerceIn(0, maxLevel)
    val now = System.currentTimeMillis()

    if (target > previous) {
        throttleLevelState = target
        resetThrottleStability(clearActiveSince = false)
        throttleActiveSinceMillis = now
        return throttleLevelState
    }

    if (previous <= 0) {
        throttleLevelState = target
        if (target > 0 && throttleActiveSinceMillis <= 0L) throttleActiveSinceMillis = now
        if (target <= 0) resetThrottleStability(clearActiveSince = true)
        return throttleLevelState
    }

    if (target == previous) {
        resetThrottleStability(clearActiveSince = false)
        return previous
    }

    // 同步限制会反向降低估算上行；使用“最短保持时间 + 连续采样”滞回避免频繁启停。
    val minHold = throttleMinActiveMillis.coerceAtLeast(0L)
    if (throttleActiveSinceMillis > 0L && now - throttleActiveSinceMillis < minHold) {
        return previous
    }

    if (target <= 0) {
        throttleDowngradeCandidateLevel = -1
        throttleDowngradeSamples = 0
        if (trafficAvg > recoverMbps) {
            trafficRecoverSamples = 0
            return previous
        }
        trafficRecoverSamples++
        if (trafficRecoverSamples >= throttleRecoverSamplesRequired.coerceAtLeast(1)) {
            resetThrottleState()
            return 0
        }
        return previous
    }

    trafficRecoverSamples = 0
    if (throttleDowngradeCandidateLevel != target) {
        throttleDowngradeCandidateLevel = target
        throttleDowngradeSamples = 1
    } else {
        throttleDowngradeSamples++
    }
    if (throttleDowngradeSamples >= throttleDowngradeSamplesRequired.coerceAtLeast(1)) {
        throttleLevelState = target
        // 降档后同步收紧累计超限计数，避免下一轮又被历史计数立即顶回高档。
        if (target < 2) trafficOverBudgetSamples = trafficOverBudgetSamples.coerceAtMost(5)
        else if (target < 3) trafficOverBudgetSamples = trafficOverBudgetSamples.coerceAtMost(11)
        resetThrottleStability(clearActiveSince = false)
        return throttleLevelState
    }
    return previous
}

private fun updateThrottleLevel(rawTarget: Int, trafficAvg: Double, budget: Double): Int {
    if (budget <= 0.0) {
        resetThrottleState()
        return 0
    }

    val recoverMbps = with(trafficMonitor) { trafficRecoverMbps() }
    if (trafficAvg >= budget * trafficWarnRatio) {
        trafficOverBudgetSamples = (trafficOverBudgetSamples + 1).coerceAtMost(24)
    } else if (trafficAvg <= recoverMbps) {
        trafficOverBudgetSamples = 0
    } else {
        // 位于 90%~100% 预算缓冲带时按轮温和衰减，避免历史计数锁死在高档位。
        trafficOverBudgetSamples = (trafficOverBudgetSamples - 1).coerceAtLeast(0)
    }

    var target = rawTarget
    if (trafficAvg <= recoverMbps && rawTarget <= 0) target = (throttleLevelState - 1).coerceAtLeast(0)
    if (trafficOverBudgetSamples >= 12) target = maxOf(target, 3)
    else if (trafficOverBudgetSamples >= 6) target = maxOf(target, 2)
    return stableThrottleLevel(target, trafficAvg, recoverMbps)
}

private fun syncTrafficPressureLevel(mode: String, syncTrafficAvg: Double, budget: Double): Int {
    if (mode == "off" || budget <= 0.0) return 0
    return when {
        syncTrafficAvg >= budget * trafficCriticalRatio -> 3
        syncTrafficAvg >= budget * trafficLimitRatio -> 2
        syncTrafficAvg >= budget * trafficWarnRatio -> 1
        else -> 0
    }
}

private fun networkPressureLevel(totalAvg: Double, budget: Double): Int {
    if (budget <= 0.0) return 0
    val n = with(trafficMonitor) { networkTransferSnapshot() }
    // 单个半开/弱网僵尸连接在空闲低流量下不应把全服网络保护推到 L2/L3；
    // 仅当总上行已过半或同时积压多名入服连接时，才把待加入等待时长计入网络压力。
    val joinWaitRelevant = totalAvg >= budget * 0.50 || n.joiningConnections >= 3
    return when {
        totalAvg >= budget * trafficCriticalRatio || n.congestedConnections >= 2 || (joinWaitRelevant && n.oldestJoiningMillis >= 60_000L) -> 3
        totalAvg >= budget * trafficLimitRatio || n.congestedConnections >= 1 || (joinWaitRelevant && n.oldestJoiningMillis >= 30_000L) -> 2
        totalAvg >= budget * trafficWarnRatio || (joinWaitRelevant && n.activeStreams > 0 && n.oldestJoiningMillis >= 12_000L) -> 1
        else -> 0
    }
}

private fun buildReason(tpsLevel: Int, trafficLevel: Int): String = when {
    tpsLevel > 0 && trafficLevel > 0 -> "TPS与游戏同步上行同时超限"
    tpsLevel > 0 -> "TPS过低"
    trafficLevel > 0 -> "游戏同步上行超预算"
    else -> "正常"
}

private fun resetDowngradeCandidate() {
    downgradeCandidateLevel = -1
    downgradeSamples = 0
}

private fun stablePressureLevel(rawLevel: Int): Int {
    val previous = snapshot.level.coerceIn(0, 4)
    if (previous <= 0) {
        recoverSamples = 0
        resetDowngradeCandidate()
        return rawLevel
    }

    if (rawLevel > previous) {
        recoverSamples = 0
        resetDowngradeCandidate()
        return rawLevel
    }

    if (rawLevel == previous) {
        recoverSamples = 0
        resetDowngradeCandidate()
        return previous
    }

    if (rawLevel == 0) {
        resetDowngradeCandidate()
        recoverSamples++
        return if (recoverSamples >= recoverSamplesRequired.coerceAtLeast(1)) 0 else previous
    }

    // 非零降级需要连续几轮保持目标等级，避免在阈值附近 1/2/3 来回切换措施。
    recoverSamples = 0
    if (downgradeCandidateLevel != rawLevel) {
        downgradeCandidateLevel = rawLevel
        downgradeSamples = 1
    } else {
        downgradeSamples++
    }
    return if (downgradeSamples >= downgradeSamplesRequired.coerceAtLeast(1)) {
        resetDowngradeCandidate()
        rawLevel
    } else {
        previous
    }
}

private fun updatePressureSnapshot() {
    val previousLevel = snapshot.level
    val mode = with(perfGuard) { performanceMode() }
    val avgTps = averageTps()
    val trafficCurrent = with(trafficMonitor) { currentTrafficMbps() }
    val trafficAvg = with(trafficMonitor) { averageTrafficMbps() }
    val syncCurrent = with(trafficMonitor) { currentSyncTrafficMbps() }
    val syncAvg = with(trafficMonitor) { averageSyncTrafficMbps() }
    val transferAvg = with(trafficMonitor) { averageTransferTrafficMbps() }
    val budget = with(trafficMonitor) { trafficBudgetMbps() }
    val network = with(trafficMonitor) { networkTransferSnapshot() }
    val players = Groups.player.size()
    val perPlayerMbps = if (players > 0) trafficAvg / players else 0.0

    val sampled = tpsSamples.size >= sampleSize.coerceAtLeast(1)
    // 换图暖机期内如前 2 个样本已出现极端低 TPS，允许提前介入 TPS 保护。
    val earlyLowTps = !sampled && tpsSamples.size >= 2 && avgTps < earlyLowTpsThreshold.coerceAtLeast(1)
    val tpsLevel = if (sampled || earlyLowTps) tpsPressureLevel(mode, avgTps, snapshot.tpsLevel) else 0

    val rawTrafficLevel = if (sampled) syncTrafficPressureLevel(mode, syncAvg, budget) else 0
    // 世界流/资产传输/重同步窗口内冻结游戏同步上行升档，防止把传输尖峰误判成单位过多。
    val guardedTrafficLevel = if (network.inTransferWindow) minOf(rawTrafficLevel, trafficLevelState) else rawTrafficLevel
    val trafficLevel = if (sampled) stabilizeTrafficLevel(mode, guardedTrafficLevel) else 0

    val networkLevel = networkPressureLevel(trafficAvg, budget)
    val throttleLevel = updateThrottleLevel(maxOf(trafficLevel.coerceAtMost(3), networkLevel), trafficAvg, budget)
    val rawLevel = if (mode == "off") 0 else maxOf(tpsLevel, trafficLevel)

    val level = if (mode == "off") {
        recoverSamples = 0
        resetDowngradeCandidate()
        resetTrafficUpgradeState()
        0
    } else if (!sampled && !earlyLowTps) 0 else stablePressureLevel(rawLevel)

    val interval = if (throttleLevel <= 0) 0L
    else throttleBaseInterval + (throttleLevel - 1) * throttleStepInterval

    snapshot = PressureSnapshot(
        mode = mode,
        level = level.coerceIn(0, 4),
        tpsLevel = tpsLevel,
        trafficLevel = trafficLevel,
        networkLevel = networkLevel,
        throttleLevel = throttleLevel,
        throttleIntervalMillis = interval,
        currentTps = currentTps(),
        averageTps = avgTps,
        currentTrafficMbps = trafficCurrent,
        averageTrafficMbps = trafficAvg,
        currentSyncTrafficMbps = syncCurrent,
        averageSyncTrafficMbps = syncAvg,
        averageTransferTrafficMbps = transferAvg,
        trafficBudgetMbps = budget,
        perPlayerTrafficMbps = perPlayerMbps,
        inTransferWindow = network.inTransferWindow,
        transferWindowReason = network.transferWindowReason,
        pendingJoins = network.joiningConnections,
        activeStreams = network.activeStreams,
        oldestPendingJoinMillis = network.oldestJoiningMillis,
        tcpQueuedBytes = network.tcpQueuedBytes,
        congestedConnections = network.congestedConnections,
        players = players,
        units = Groups.unit.size(),
        bullets = Groups.bullet.size(),
        syncEntities = Groups.sync.size(),
        reason = when {
            mode == "off" -> "性能优化关闭"
            !sampled && !earlyLowTps -> "采样中"
            else -> buildReason(tpsLevel, trafficLevel)
        },
    )

    if (snapshot.level != previousLevel) {
        val windowTag = if (snapshot.inTransferWindow) "（传输窗口:${snapshot.transferWindowReason}）" else ""
        logger.info("[服务器压力] 性能等级 $previousLevel -> ${snapshot.level}：${snapshot.reason}$windowTag，TPS=${snapshot.averageTps.roundToInt()}，同步上行=${"%.2f".format(snapshot.averageSyncTrafficMbps)}Mbps")
    }
}

fun currentPressure(): PressureSnapshot = snapshot
fun pressureLevel(): Int = snapshot.level
fun pressureMode(): String = snapshot.mode
fun trafficOverLimit(): Boolean = snapshot.trafficLevel > 0
fun networkOverLimit(): Boolean = snapshot.networkLevel > 0
fun throttleIntervalMillis(): Long = snapshot.throttleIntervalMillis

/**
 * 在当前地图/回合首次真正需要同步限制时播报一次；同时受跨地图最短冷却保护，
 * 避免短局频繁换图或换图世界流尖峰反复刷屏。
 */
fun announceThrottleRestrictionOnce(level: Int, detail: String? = null): Boolean {
    if (localThrottleRestrictionAnnounced) return false
    val now = System.currentTimeMillis()
    val sharedAnnounced = runCatching {
        with(trafficMonitor) {
            if (throttleRestrictionAnnouncementSent()) return@with true
            val lastAt = lastThrottleRestrictionAnnouncementMillis()
            val minGap = throttleAnnounceMinIntervalMillis.coerceAtLeast(0L)
            lastAt > 0L && now - lastAt < minGap
        }
    }.getOrElse {
        logger.warning("读取同步限制播报状态失败，将使用本脚本保护状态：${it.message}")
        false
    }
    if (sharedAnnounced) {
        localThrottleRestrictionAnnounced = true
        return false
    }
    val suffix = detail?.takeIf { it.isNotBlank() }?.let { "；$it" } ?: ""
    val result = runCatching {
        broadcast(
            "[yellow]服务器上行压力较高，已启用无损节流与同步限制以保障流畅；若操作延迟明显，请稍后重试。$suffix"
                .with()
        )
    }
    if (result.isSuccess) {
        localThrottleRestrictionAnnounced = true
        runCatching { with(trafficMonitor) { markThrottleRestrictionAnnouncementSent() } }.onFailure {
            logger.warning("保存同步限制播报状态失败，本脚本仍会避免重复播报：${it.message}")
        }
        return true
    }
    if (now - lastThrottleAnnouncementErrorMillis >= 30_000L) {
        lastThrottleAnnouncementErrorMillis = now
        logger.warning("同步限制启用广播失败，下一轮将重试：${result.exceptionOrNull()?.message}")
    }
    return false
}

fun pressureStatusText(): String {
    val s = currentPressure()
    val t = currentThrottleApplied()
    val sampleAgeMillis = (System.currentTimeMillis() - s.updatedAtMillis).coerceAtLeast(0L)
    val transferTag = if (s.inTransferWindow) "[yellow]保护中(${s.transferWindowReason})" else "[green]正常"
    val throttleDetail = if (!t.enabled) {
        "[gray]未启用"
    } else {
        val bs = if (t.blockSyncThrottled) "${t.blockSyncIntervalSeconds}s" else "6s(原生)"
        val pp = if (t.planPreviewIntervalMillis > 500L) "${"%.1f".format(t.planPreviewIntervalMillis / 1000.0)}s" else "0.5s"
        val hs = if (t.healthSyncIntervalMillis > 500L) "${"%.1f".format(t.healthSyncIntervalMillis / 1000.0)}s" else "0.5s"
        "[white]快照 ${t.snapshotIntervalMillis}ms(基准${t.baseIntervalMillis}ms) / 方块 $bs / 蓝图 $pp / 血量 $hs"
    }
    return """
        |[cyan]性能模式：[white]${s.mode}
        |[cyan]性能等级：[white]${s.level}[]（TPS:${s.tpsLevel} / 游戏同步:${s.trafficLevel}）
        |[cyan]网络保护：[white]${s.networkLevel}[] / 同步限制等级 [white]${s.throttleLevel}
        |[cyan]无损节流：$throttleDetail
        |[cyan]TPS：[white]${s.currentTps}[] / 均值 [white]${s.averageTps.roundToInt()}[]（${thresholdText()}）
        |[cyan]上行：[white]${"%.2f".format(s.averageTrafficMbps)} Mbps[] / 预算 [white]${"%.2f".format(s.trafficBudgetMbps)} Mbps[]（人均 [white]${"%.2f".format(s.perPlayerTrafficMbps)} Mbps[]）
        |[cyan]传输窗口：$transferTag[]，待加入/活动流/TCP拥塞 [white]${s.pendingJoins}/${s.activeStreams}/${s.congestedConnections}[]（最老 ${s.oldestPendingJoinMillis / 1000}s）
        |[cyan]玩家/单位/子弹/同步实体：[white]${s.players}/${s.units}/${s.bullets}/${s.syncEntities}
        |[cyan]原因：[white]${s.reason}[]（最近采样 ${sampleAgeMillis / 1000}s 前）
    """.trimMargin()
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.2f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

private fun pressureDiagText(): String {
    val s = currentPressure()
    val t = currentThrottleApplied()
    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
    val heapUsedMb = heap.used / (1024.0 * 1024.0)
    val heapMaxMb = if (heap.max > 0L) heap.max / (1024.0 * 1024.0) else heap.committed / (1024.0 * 1024.0)
    val heapPct = if (heapMaxMb > 0.0) (heapUsedMb / heapMaxMb * 100.0) else 0.0

    val gcSummary = ManagementFactory.getGarbageCollectorMXBeans().joinToString(" | ") { gc ->
        "${gc.name}: ${gc.collectionCount}次/${gc.collectionTime}ms"
    }.ifBlank { "无" }

    val unitCounts = HashMap<UnitType, Int>()
    Groups.unit.each { u ->
        val type = u.type()
        unitCounts[type] = (unitCounts[type] ?: 0) + 1
    }
    val topUnits = unitCounts.entries
        .sortedByDescending { it.value }
        .take(5)
        .joinToString("、") { "${it.key.localizedName}(${it.value})" }
        .ifBlank { "无" }

    var microCount = 0
    var logicCount = 0
    var hyperCount = 0
    var worldProcCount = 0
    Vars.state.teams.present.each { teamData ->
        microCount += teamData.getBuildings(Blocks.microProcessor).size
        logicCount += teamData.getBuildings(Blocks.logicProcessor).size
        hyperCount += teamData.getBuildings(Blocks.hyperProcessor).size
        worldProcCount += teamData.getBuildings(Blocks.worldProcessor).size
    }

    return """
        |[cyan]=== 服务器性能深度诊断 ===
        |[cyan]等级与状态：[white]L${s.level}[]（TPS:${s.tpsLevel} / 同步:${s.trafficLevel} / 网络:${s.networkLevel} / 限制:${s.throttleLevel}），TPS [white]${s.currentTps}/${s.averageTps.roundToInt()}
        |[cyan]带宽与连接：[white]${"%.2f".format(s.averageTrafficMbps)} / ${"%.2f".format(s.trafficBudgetMbps)} Mbps[]（人均 [white]${"%.2f".format(s.perPlayerTrafficMbps)} Mbps[]），TCP待发 [white]${formatBytes(s.tcpQueuedBytes)}[]，拥塞 [white]${s.congestedConnections}
        |[cyan]传输窗口：[white]${if (s.inTransferWindow) s.transferWindowReason else "无"}[]，待加入 [white]${s.pendingJoins}[]，活动流 [white]${s.activeStreams}
        |[cyan]无损节流：[white]快照 ${t.snapshotIntervalMillis}ms / 方块 ${if (t.blockSyncThrottled) "${t.blockSyncIntervalSeconds}s" else "6s"} / 蓝图 ${t.planPreviewIntervalMillis}ms / 血量 ${t.healthSyncIntervalMillis}ms
        |[cyan]JVM 堆内存：[white]${"%.0f".format(heapUsedMb)} / ${"%.0f".format(heapMaxMb)} MB (${"%.1f".format(heapPct)}%)
        |[cyan]GC 累计：[white]$gcSummary
        |[cyan]Top 5 单位：[white]$topUnits
        |[cyan]逻辑处理器：[white]微 $microCount / 逻辑 $logicCount / 超 $hyperCount / 世界 $worldProcCount
    """.trimMargin()
}

registerVar("scoreboard.ext.pressure", "MDT服务器压力状态", DynamicVar {
    val s = currentPressure()
    if (s.level <= 0 && s.throttleLevel <= 0) return@DynamicVar null
    "{cK}压力等级: {cV}${s.level}[] / 同步限制 ${s.throttleLevel}".with()
})

listen<EventType.WorldLoadEvent> {
    tpsSamples.clear()
    snapshot = PressureSnapshot(mode = with(perfGuard) { performanceMode() })
    resetThrottleState()
    recoverSamples = 0
    resetDowngradeCandidate()
    resetTrafficUpgradeState()
    localThrottleRestrictionAnnounced = false
    lastThrottleAnnouncementErrorMillis = 0L
}

listen<EventType.ResetEvent> {
    tpsSamples.clear()
    snapshot = PressureSnapshot(mode = with(perfGuard) { performanceMode() })
    resetThrottleState()
    recoverSamples = 0
    resetDowngradeCandidate()
    resetTrafficUpgradeState()
    localThrottleRestrictionAnnounced = false
    lastThrottleAnnouncementErrorMillis = 0L
}

onDisable {
    with(perfGuard) { registerStatusProvider(null) }
}

onEnable {
    with(perfGuard) { registerStatusProvider { pressureStatusText() } }
    launch(Dispatchers.IO) {
        tpsThresholdCache = runCatching {
            parseTpsThresholds(MdtStorage.getSetting(TPS_THRESHOLDS_KEY))
        }.getOrNull() ?: defaultTpsThresholds()
    }
    launch(Dispatchers.game) {
        while (true) {
            delay(Duration.ofMillis(checkIntervalMillis.coerceAtLeast(1000L)).toMillis())
            try {
                updatePressureSnapshot()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 任一反射/网络统计异常都只能影响本轮，不能让TPS压力判断永久停摆。
                val now = System.currentTimeMillis()
                if (now - lastUpdateErrorLogMillis >= 30_000L) {
                    lastUpdateErrorLogMillis = now
                    logger.warning("服务器压力采样异常，下一轮将继续：${e.message}")
                }
            }
        }
    }
}

command("pressure", "查看/管理服务器压力判断") {
    usage = "[status|diag|tps|tps <L1> <L2> <L3> <L4> [恢复]|tps reset]"
    aliases = listOf("服务器压力", "压力")
    body {
        when (arg.getOrNull(0)?.lowercase() ?: "status") {
            "status", "状态" -> reply(pressureStatusText().with())
            "diag", "诊断", "top" -> {
                if (!canManagePressure(player)) {
                    returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以查看性能诊断。".with())
                }
                reply(pressureDiagText().with())
            }
            "tps", "threshold", "thresholds", "阈值", "tps阈值" -> {
                val sub = arg.getOrNull(1)?.lowercase()
                if (sub == null || sub == "status" || sub == "状态") {
                    returnReply(("[cyan]当前TPS压力阈值：[white]${thresholdText()}\n" +
                        "[gray]用法：/pressure tps <L1> <L2> <L3> <L4> [恢复]\n" +
                        "[gray]示例：/pressure tps 45 35 30 25 55").with())
                }
                if (!canManagePressure(player)) {
                    returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以修改TPS压力阈值。".with())
                }
                if (sub == "reset" || sub == "恢复默认" || sub == "默认") {
                    saveTpsThresholds(null)
                    returnReply(("[green]已恢复默认TPS压力阈值：[white]${thresholdText()}").with())
                }
                val nums = arg.drop(1).mapNotNull { it.toIntOrNull() }
                if (nums.size !in 4..5) {
                    returnReply("[red]请输入4到5个数字：/pressure tps <L1> <L2> <L3> <L4> [恢复]".with())
                }
                val recover = nums.getOrNull(4) ?: tpsThresholds().recover
                if (!(nums[0] > nums[1] && nums[1] > nums[2] && nums[2] > nums[3])) {
                    returnReply("[red]阈值必须从高到低排列，例如：45 35 30 25 55。".with())
                }
                val thresholds = normalizeTpsThresholds(nums[0], nums[1], nums[2], nums[3], recover)
                saveTpsThresholds(thresholds)
                safePressureBroadcast("设置阈值") {
                    broadcast("[yellow][服务器压力] {operator} 已设置TPS压力阈值：[white]{thresholds}".with(
                        "operator" to (player?.name ?: "控制台"),
                        "thresholds" to thresholdText(thresholds),
                    ))
                }
            }
            else -> replyUsage()
        }
    }
}
