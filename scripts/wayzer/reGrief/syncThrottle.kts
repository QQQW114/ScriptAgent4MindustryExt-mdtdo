@file:Depends("wayzer/map/serverPressure", "服务器压力判断")

package wayzer.reGrief

import arc.Core
import arc.util.Timekeeper
import mindustry.core.NetServer
import mindustry.gen.Groups
import wayzer.map.ServerPressure
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.roundToInt

name = "v159全局快照与无损上行节流保护"

private val pressure = contextScript<ServerPressure>()

private val enabled by config.key(true, "启用v159全局快照与无损上行节流保护")
private val baseIntervalMillis by config.key(200L, "原生基础实体快照间隔(ms)，重启自愈上限防止settings.bin残留锁死")
private val maxIntervalMillis by config.key(380L, "v159快照保护最大间隔(ms)")
private val stalePressureSnapshotMillis by config.key(30_000L, "压力快照过期后恢复原生同步间隔(ms)")
private val snapshotAdjustMinIntervalMillis by config.key(3_000L, "调整原生snapshotInterval的最短间隔(ms)")
private val baseBlockSyncEnabled by config.key(true, "正常状态下是否启用原版6秒blocksync")
private val blockSyncThrottleEnabled by config.key(true, "压力期是否动态降低blocksync全图建筑快照频率")
private val blockSyncIntervalL1Seconds by config.key(30, "轻中压期blocksync同步周期(秒)")
private val blockSyncIntervalL3Seconds by config.key(45, "高压期blocksync同步周期(秒)")
private val planPreviewThrottleEnabled by config.key(true, "压力期是否动态降低同队蓝图预览广播频率")
private val maxPreviewPlansUnderPressure by config.key(64, "压力期单玩家蓝图预览队列截断上限(0为不截断)")
private val healthSyncThrottleEnabled by config.key(true, "压力期是否动态合并TCP建筑血量更新包")

private val CONTROL_LOOP_MILLIS = 200L

private data class NativeSnapshotInterval(
    val field: Field,
    val config: Any,
    val num: Method,
    val set: Method,
)

private val nativeInterval: NativeSnapshotInterval? = runCatching {
    val configClass = Class.forName("mindustry.net.Administration\$Config")
    val field = configClass.getField("snapshotInterval")
    val configObj = field.get(null)
    NativeSnapshotInterval(
        field,
        configObj,
        configObj.javaClass.getMethod("num"),
        configObj.javaClass.getMethod("set", Any::class.java),
    )
}.getOrNull()

private val planPreviewTimekeeper: Timekeeper? = runCatching {
    val field = NetServer::class.java.getDeclaredField("planPreviewSyncTime")
    field.isAccessible = true
    field.get(null) as? Timekeeper
}.getOrNull()

private val healthSyncTimekeeper: Timekeeper? = runCatching {
    val field = NetServer::class.java.getDeclaredField("healthSyncTime")
    field.isAccessible = true
    field.get(null) as? Timekeeper
}.getOrNull()

private var lastAppliedInterval = -1
private var lastSnapshotAdjustAt = 0L
private var lastPublishedStateKey = ""
private var lastBlockSyncAllowedAt = 0L
private var blockSyncWindowUntil = 0L
private var blockSyncThrottledActive = false
private var currentBlockSyncIntervalSeconds = 6
private var lastPlanPreviewAllowedAt = 0L
private var currentPlanPreviewIntervalMillis = 500L
private var lastHealthSyncAllowedAt = 0L
private var currentHealthSyncIntervalMillis = 500L
private var warnedUnsupported = false

private fun baseInterval(): Int = baseIntervalMillis.coerceIn(50L, 250L).toInt()

private fun currentNativeInterval(): Int {
    val holder = nativeInterval ?: return baseInterval()
    return runCatching { (holder.num.invoke(holder.config) as Number).toInt() }
        .getOrDefault(baseInterval())
}

private fun setNativeInterval(value: Int): Boolean {
    val target = value.coerceAtLeast(50)
    val holder = nativeInterval ?: return false
    return runCatching {
        holder.set.invoke(holder.config, target)
        lastAppliedInterval = target
        lastSnapshotAdjustAt = System.currentTimeMillis()
        true
    }.getOrDefault(false)
}

private fun setBlockSyncSetting(value: Boolean) {
    if (Core.settings.getBool("blocksync", true) != value) {
        Core.settings.put("blocksync", value)
    }
}

private fun desiredSnapshotInterval(
    throttleLevel: Int,
    requestedInterval: Long,
    avgTraffic: Double,
    budget: Double,
): Int {
    val base = baseInterval()
    val maxInterval = maxIntervalMillis.coerceAtLeast(base.toLong()).toInt()
    val ratio = if (budget > 0.0) avgTraffic / budget else 0.0
    if (throttleLevel <= 0 && ratio < 0.85) return base

    val levelTarget = if (requestedInterval > 0L) requestedInterval.toInt() else base
    val proportionalTarget = if (ratio >= 0.85) {
        val norm = ((ratio - 0.85) / 0.55).coerceIn(0.0, 1.0)
        base + ((maxInterval - base) * norm).roundToInt()
    } else {
        base
    }
    val raw = maxOf(base, levelTarget, proportionalTarget).coerceAtMost(maxInterval)
    // 10ms 步进量化，避免微小流量波动导致频繁落盘修改 snapshotInterval。
    return ((raw + 5) / 10) * 10
}

private fun updateBlockSyncThrottle(now: Long, active: Boolean, throttleLevel: Int) {
    if (!active || !blockSyncThrottleEnabled) {
        if (blockSyncThrottledActive) {
            setBlockSyncSetting(baseBlockSyncEnabled)
            blockSyncThrottledActive = false
            currentBlockSyncIntervalSeconds = 6
            blockSyncWindowUntil = 0L
        }
        return
    }
    val targetSec = if (throttleLevel >= 3) {
        blockSyncIntervalL3Seconds.coerceAtLeast(12)
    } else {
        blockSyncIntervalL1Seconds.coerceAtLeast(10)
    }
    blockSyncThrottledActive = true
    currentBlockSyncIntervalSeconds = targetSec
    if (lastBlockSyncAllowedAt <= 0L) lastBlockSyncAllowedAt = now

    if (now < blockSyncWindowUntil) {
        setBlockSyncSetting(baseBlockSyncEnabled)
        return
    }
    if (now - lastBlockSyncAllowedAt >= targetSec * 1_000L) {
        // 短暂放行一个控制周期让原版 6s blockSyncTime 完整触发一次，随后切回静默。
        lastBlockSyncAllowedAt = now
        blockSyncWindowUntil = now + 350L
        setBlockSyncSetting(baseBlockSyncEnabled)
    } else {
        setBlockSyncSetting(false)
    }
}

private fun updatePlanPreviewThrottle(now: Long, active: Boolean, throttleLevel: Int) {
    val tk = planPreviewTimekeeper
    if (!active || !planPreviewThrottleEnabled || tk == null) {
        currentPlanPreviewIntervalMillis = 500L
        return
    }
    val targetMs = when {
        throttleLevel >= 3 -> 10_000L
        throttleLevel == 2 -> 4_500L
        throttleLevel == 1 -> 2_500L
        else -> 2_000L
    }
    currentPlanPreviewIntervalMillis = targetMs
    if (lastPlanPreviewAllowedAt <= 0L) lastPlanPreviewAllowedAt = now

    val cap = maxPreviewPlansUnderPressure.coerceAtLeast(0)
    if (cap > 0) {
        Groups.player.each { p ->
            val plans = p.getPreviewPlans()
            if (plans != null && plans.size > cap) {
                plans.truncate(cap)
            }
        }
    }

    if (now - lastPlanPreviewAllowedAt >= targetMs) {
        // 放行一轮原版 0.5s 预览广播。
        if (now - lastPlanPreviewAllowedAt >= targetMs + 600L) {
            lastPlanPreviewAllowedAt = now
        }
    } else {
        tk.reset()
    }
}

private fun updateHealthSyncThrottle(now: Long, active: Boolean, throttleLevel: Int, perfLevel: Int) {
    val tk = healthSyncTimekeeper
    if (!active || !healthSyncThrottleEnabled || tk == null) {
        currentHealthSyncIntervalMillis = 500L
        return
    }
    val targetMs = if (throttleLevel >= 2 || perfLevel >= 2) 1_800L else 1_200L
    currentHealthSyncIntervalMillis = targetMs
    if (lastHealthSyncAllowedAt <= 0L) lastHealthSyncAllowedAt = now

    if (now - lastHealthSyncAllowedAt >= targetMs) {
        if (now - lastHealthSyncAllowedAt >= targetMs + 600L) {
            lastHealthSyncAllowedAt = now
        }
    } else {
        tk.reset()
    }
}

private fun publishAppliedState() {
    val appliedInterval = if (lastAppliedInterval > 0) lastAppliedInterval else baseInterval()
    val key = "$appliedInterval:${baseInterval()}:$blockSyncThrottledActive:$currentBlockSyncIntervalSeconds:$currentPlanPreviewIntervalMillis:$currentHealthSyncIntervalMillis:$enabled"
    if (key == lastPublishedStateKey) return
    lastPublishedStateKey = key
    with(pressure) {
        updateThrottleAppliedStatus(
            snapshotIntervalMillis = appliedInterval,
            baseIntervalMillis = baseInterval(),
            blockSyncThrottled = blockSyncThrottledActive,
            blockSyncIntervalSeconds = currentBlockSyncIntervalSeconds,
            planPreviewIntervalMillis = currentPlanPreviewIntervalMillis,
            healthSyncIntervalMillis = currentHealthSyncIntervalMillis,
            enabled = enabled,
        )
    }
}

private fun restoreAllNativeDefaults() {
    val base = baseInterval()
    if (nativeInterval != null && lastAppliedInterval != base) {
        if (setNativeInterval(base)) {
            logger.info("v159全局快照间隔已恢复为基准 ${base}ms")
        }
    }
    setBlockSyncSetting(baseBlockSyncEnabled)
    blockSyncThrottledActive = false
    currentBlockSyncIntervalSeconds = 6
    blockSyncWindowUntil = 0L
    currentPlanPreviewIntervalMillis = 500L
    currentHealthSyncIntervalMillis = 500L
    publishAppliedState()
}

private fun tickThrottleControl() {
    val now = System.currentTimeMillis()
    if (!enabled) {
        restoreAllNativeDefaults()
        return
    }
    val s = with(pressure) { currentPressure() }
    val fresh = now - s.updatedAtMillis <= stalePressureSnapshotMillis.coerceAtLeast(5_000L)
    if (!fresh) {
        restoreAllNativeDefaults()
        return
    }

    val ratio = if (s.trafficBudgetMbps > 0.0) s.averageTrafficMbps / s.trafficBudgetMbps else 0.0
    val base = baseInterval()

    // 1. 实体快照间隔连续闭环控制
    val targetInterval = if (nativeInterval == null) {
        if (!warnedUnsupported) {
            warnedUnsupported = true
            logger.warning("v159原生 snapshotInterval 不可反射，快照频率保护已降级为仅监控。")
        }
        base
    } else {
        val target = desiredSnapshotInterval(s.throttleLevel, s.throttleIntervalMillis, s.averageTrafficMbps, s.trafficBudgetMbps)
        val shouldApply = target != lastAppliedInterval && (
            target == base ||
                now - lastSnapshotAdjustAt >= snapshotAdjustMinIntervalMillis.coerceAtLeast(500L)
            )
        if (shouldApply && setNativeInterval(target)) {
            if (target != base) {
                logger.info("v159全局快照间隔已调整为 ${target}ms（基准 ${base}ms，上行 ${"%.2f".format(s.averageTrafficMbps)}/${"%.2f".format(s.trafficBudgetMbps)}Mbps）")
            } else {
                logger.info("v159全局快照间隔已恢复为基准 ${base}ms")
            }
        }
        if (lastAppliedInterval > 0) lastAppliedInterval else base
    }

    // 2. 无损节流三件套（先于清单位介入，不破坏玩法与包可靠性）
    val blockSyncActive = s.throttleLevel >= 1 || (ratio >= 0.80 && s.players >= 10)
    val planPreviewActive = s.throttleLevel >= 1 || (s.players >= 14 && ratio >= 0.70)
    val healthSyncActive = s.throttleLevel >= 1 || s.level >= 1

    updateBlockSyncThrottle(now, blockSyncActive, s.throttleLevel)
    updatePlanPreviewThrottle(now, planPreviewActive, s.throttleLevel)
    updateHealthSyncThrottle(now, healthSyncActive, s.throttleLevel, s.level)
    publishAppliedState()

    // 换图世界流首波尖峰不刷屏广播同步限制提示；稳定负载触发同步限制时再按跨局冷却播报。
    val suppressForMapLoad = s.inTransferWindow && s.transferWindowReason == "换图世界流"
    if (s.throttleLevel > 0 && !suppressForMapLoad) {
        val detail = if (nativeInterval == null) {
            "保留原生快照间隔（当前端无可用接口）"
        } else {
            "快照间隔约 ${targetInterval}ms"
        }
        with(pressure) {
            announceThrottleRestrictionOnce(s.throttleLevel, detail)
        }
    }
}

onEnable {
    val base = baseInterval()
    if (nativeInterval != null) {
        val current = currentNativeInterval()
        if (current > base) {
            setNativeInterval(base)
            logger.warning("检测到 settings.bin 残留的高快照间隔 ${current}ms，已自动恢复为基准 ${base}ms")
        } else {
            lastAppliedInterval = current
        }
    }
    // 防止上次异常停服时 blocksync 停留在 false。
    setBlockSyncSetting(baseBlockSyncEnabled)
    blockSyncThrottledActive = false
    currentBlockSyncIntervalSeconds = 6
    currentPlanPreviewIntervalMillis = 500L
    currentHealthSyncIntervalMillis = 500L
    lastPublishedStateKey = ""
    publishAppliedState()

    logger.info(
        "v159快照与无损节流保护已启用：基准=${base}ms，上限=${maxIntervalMillis}ms，" +
            "blocksync=${blockSyncThrottleEnabled}，" +
            "planPreview=${planPreviewThrottleEnabled && planPreviewTimekeeper != null}，" +
            "healthSync=${healthSyncThrottleEnabled && healthSyncTimekeeper != null}"
    )

    launch(Dispatchers.game) {
        while (true) {
            delay(CONTROL_LOOP_MILLIS)
            try {
                tickThrottleControl()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.warning("无损节流保护轮询异常，下一轮将继续：${e.message}")
            }
        }
    }
}

onDisable {
    restoreAllNativeDefaults()
}
