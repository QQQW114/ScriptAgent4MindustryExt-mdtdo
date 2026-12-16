@file:Depends("wayzer/map/serverPressure", "服务器压力判断")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")

package wayzer.reGrief

import arc.Core
import arc.util.Timekeeper
import mindustry.core.NetServer
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.map.ServerPressure
import wayzer.user.TrustLevel
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.abs
import kotlin.math.roundToInt

name = "v159全局快照与无损上行节流保护"

private val pressure = contextScript<ServerPressure>()
private val trustLevel = contextScript<TrustLevel>()

private var enabled by config.key(true, "启用v159全局快照与无损上行节流保护")
private var baseIntervalMillis by config.key(200L, "原生基础实体快照间隔(ms)，重启自愈防止settings.bin残留锁死")
private var softMaxIntervalMillis by config.key(440L, "轻中压期实体快照间隔目标上限(ms)，约省55%实体快照上行")
private var maxIntervalMillis by config.key(800L, "高负载极限实体快照间隔上限(ms，默认800ms约省75%实体快照上行，硬上限1000ms)")
private val stalePressureSnapshotMillis by config.key(30_000L, "压力快照过期后恢复原生同步间隔(ms)")
private val snapshotStepMillis by config.key(20, "实体快照间隔量化步长(ms)")
private val snapshotUpgradeMinIntervalMillis by config.key(5_000L, "实体快照间隔升档最短间隔(ms)")
private val snapshotDowngradeMinIntervalMillis by config.key(12_000L, "实体快照间隔降档最短间隔(ms)")
private val snapshotDowngradeDeadbandMillis by config.key(40, "非完全恢复时下调实体快照间隔的最小差值死区(ms)")
private val snapshotLogMinDeltaMillis by config.key(40, "记录快照间隔调整INFO日志的最小变化幅度(ms)")
private val baseBlockSyncEnabled by config.key(true, "正常状态下是否启用原版6秒blocksync")
private val blockSyncThrottleEnabled by config.key(true, "压力期是否动态降低blocksync全图建筑快照频率")
private val blockSyncIntervalL1Seconds by config.key(30, "轻中压期blocksync同步周期(秒)")
private val blockSyncIntervalL3Seconds by config.key(45, "高压期blocksync同步周期(秒)")
private val planPreviewThrottleEnabled by config.key(true, "压力期是否动态降低同队蓝图预览广播频率")
private val maxPreviewPlansUnderPressure by config.key(64, "压力期单玩家蓝图预览队列截断上限(0为不截断)")
private val healthSyncThrottleEnabled by config.key(true, "压力期是否动态合并TCP建筑血量更新包")

private val CONTROL_LOOP_MILLIS = 200L
private val HARD_MAX_INTERVAL_MS = 1000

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
private var lastLoggedInterval = -1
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
private fun hardMaxInterval(): Int = maxIntervalMillis.coerceIn(baseInterval().toLong(), HARD_MAX_INTERVAL_MS.toLong()).toInt()
private fun softMaxInterval(): Int = softMaxIntervalMillis.coerceIn(baseInterval().toLong(), hardMaxInterval().toLong()).toInt()

private fun currentNativeInterval(): Int {
    val holder = nativeInterval ?: return baseInterval()
    return runCatching { (holder.num.invoke(holder.config) as Number).toInt() }
        .getOrDefault(baseInterval())
}

private fun setNativeInterval(value: Int): Boolean {
    val target = value.coerceIn(50, HARD_MAX_INTERVAL_MS)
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

private fun quantizeInterval(raw: Int, base: Int, maxVal: Int): Int {
    val step = snapshotStepMillis.coerceIn(10, 50)
    if (raw <= base) return base
    val offset = ((raw - base + step / 2) / step) * step
    return (base + offset).coerceIn(base, maxVal)
}

/**
 * 两段式连续比例调频：
 * - 第一段（85%~125% 预算 / L1-L2）：平滑拉升至 softMax（默认 400ms，实体快照省约 50%）；
 * - 第二段（>125% 预算 / L3）：强力压升至 maxInterval（默认 600ms，可配至 800ms，实体快照省 67%~75%）。
 */
private fun desiredSnapshotInterval(
    throttleLevel: Int,
    requestedInterval: Long,
    avgTraffic: Double,
    budget: Double,
): Int {
    val base = baseInterval()
    val softMax = softMaxInterval()
    val maxInterval = hardMaxInterval()
    val ratio = if (budget > 0.0) avgTraffic / budget else 0.0
    if (throttleLevel <= 0 && ratio < 0.85) return base

    val levelFloor = when {
        throttleLevel >= 3 -> maxOf(softMax, (softMax + maxInterval) / 2)
        throttleLevel == 2 -> maxOf(requestedInterval.toInt(), base + (softMax - base) * 2 / 3)
        throttleLevel == 1 -> maxOf(requestedInterval.toInt(), base + (softMax - base) / 3)
        else -> base
    }
    val proportionalTarget = when {
        ratio >= 1.25 -> {
            val norm = ((ratio - 1.25) / 0.40).coerceIn(0.0, 1.0)
            softMax + ((maxInterval - softMax) * norm).roundToInt()
        }
        ratio >= 0.85 -> {
            val norm = ((ratio - 0.85) / 0.40).coerceIn(0.0, 1.0)
            base + ((softMax - base) * norm).roundToInt()
        }
        else -> base
    }
    val raw = maxOf(base, levelFloor, proportionalTarget).coerceAtMost(maxInterval)
    return quantizeInterval(raw, base, maxInterval)
}

private fun shouldApplyIntervalChange(target: Int, current: Int, base: Int, now: Long): Boolean {
    if (target == current) return false
    val elapsed = (now - lastSnapshotAdjustAt).coerceAtLeast(0L)
    // 升档快响应（避免带宽打满）；降档带冷却与死区（避免 settings.bin 高频落盘与 320<->350 抖动）。
    if (target > current) {
        return current <= base || elapsed >= snapshotUpgradeMinIntervalMillis.coerceAtLeast(1_000L)
    }
    if (target == base) {
        return elapsed >= snapshotDowngradeMinIntervalMillis.coerceAtLeast(3_000L)
    }
    val drop = current - target
    return drop >= snapshotDowngradeDeadbandMillis.coerceAtLeast(20) &&
        elapsed >= snapshotDowngradeMinIntervalMillis.coerceAtLeast(3_000L)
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
            lastLoggedInterval = base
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

    val targetInterval = if (nativeInterval == null) {
        if (!warnedUnsupported) {
            warnedUnsupported = true
            logger.warning("v159原生 snapshotInterval 不可反射，快照频率保护已降级为仅监控。")
        }
        base
    } else {
        val current = if (lastAppliedInterval > 0) lastAppliedInterval else base
        val target = desiredSnapshotInterval(s.throttleLevel, s.throttleIntervalMillis, s.averageTrafficMbps, s.trafficBudgetMbps)
        if (shouldApplyIntervalChange(target, current, base, now) && setNativeInterval(target)) {
            val minLogDelta = snapshotLogMinDeltaMillis.coerceAtLeast(20)
            val shouldLog = target == base ||
                current == base ||
                lastLoggedInterval <= 0 ||
                abs(target - lastLoggedInterval) >= minLogDelta
            if (shouldLog) {
                lastLoggedInterval = target
                if (target != base) {
                    logger.info("v159全局快照间隔已调整为 ${target}ms（基准 ${base}ms，上限 ${hardMaxInterval()}ms，上行 ${"%.2f".format(s.averageTrafficMbps)}/${"%.2f".format(s.trafficBudgetMbps)}Mbps）")
                } else {
                    logger.info("v159全局快照间隔已恢复为基准 ${base}ms")
                }
            }
        }
        if (lastAppliedInterval > 0) lastAppliedInterval else base
    }

    val blockSyncActive = s.throttleLevel >= 1 || (ratio >= 0.80 && s.players >= 10)
    val planPreviewActive = s.throttleLevel >= 1 || (s.players >= 14 && ratio >= 0.70)
    val healthSyncActive = s.throttleLevel >= 1 || s.level >= 1

    updateBlockSyncThrottle(now, blockSyncActive, s.throttleLevel)
    updatePlanPreviewThrottle(now, planPreviewActive, s.throttleLevel)
    updateHealthSyncThrottle(now, healthSyncActive, s.throttleLevel, s.level)
    publishAppliedState()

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

private fun canManageThrottle(operator: Player?): Boolean =
    operator == null || with(trustLevel) { hasTrustLevel(operator, "3+") }

private fun throttleStatusText(): String {
    val cur = if (lastAppliedInterval > 0) lastAppliedInterval else baseInterval()
    val bs = if (blockSyncThrottledActive) "${currentBlockSyncIntervalSeconds}s" else "6s(原生)"
    return """
        |[cyan]无损节流与快照保护：${if (enabled) "[green]启用" else "[yellow]关闭"}
        |[cyan]实体快照间隔：[white]当前 ${cur}ms[]（基准 ${baseInterval()}ms / 轻中压目标 ${softMaxInterval()}ms / 极限上限 ${hardMaxInterval()}ms）
        |[cyan]防抖参数：[white]步长 ${snapshotStepMillis}ms / 升档冷却 ${snapshotUpgradeMinIntervalMillis / 1000}s / 降档冷却 ${snapshotDowngradeMinIntervalMillis / 1000}s（死区 ${snapshotDowngradeDeadbandMillis}ms）
        |[cyan]无损三件套：[white]方块同步 $bs / 蓝图预览 ${currentPlanPreviewIntervalMillis}ms / 建筑血量 ${currentHealthSyncIntervalMillis}ms
        |[gray]说明：200ms->400ms 实体快照省约 50%；600ms 省约 67%；800ms 省约 75%（极限档，移动插值会变粗）。
    """.trimMargin()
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
    lastLoggedInterval = base
    setBlockSyncSetting(baseBlockSyncEnabled)
    blockSyncThrottledActive = false
    currentBlockSyncIntervalSeconds = 6
    blockSyncWindowUntil = 0L
    currentPlanPreviewIntervalMillis = 500L
    currentHealthSyncIntervalMillis = 500L
    lastPublishedStateKey = ""
    publishAppliedState()

    logger.info(
        "v159快照与无损节流保护已启用：基准=${base}ms，轻中压=${softMaxInterval()}ms，上限=${hardMaxInterval()}ms，" +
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

command("syncthrottle", "查看/调整无损上行节流与实体快照间隔上限") {
    usage = "[status|soft <ms>|max <ms>|reset]"
    aliases = listOf("快照节流", "同步节流")
    body {
        when (arg.getOrNull(0)?.lowercase() ?: "status") {
            "status", "状态" -> reply(throttleStatusText().with())
            "soft", "中压", "轻压" -> {
                if (!canManageThrottle(player)) returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以调整同步节流参数。".with())
                val v = arg.getOrNull(1)?.toLongOrNull()?.takeIf { it in baseInterval().toLong()..hardMaxInterval().toLong() }
                    ?: returnReply("[red]请输入 ${baseInterval()}~${hardMaxInterval()} 之间的毫秒数，例如：/syncthrottle soft 400".with())
                softMaxIntervalMillis = v
                reply(("[green]已设置轻中压目标快照间隔上限为 [white]${v}ms\n" + throttleStatusText()).with())
            }
            "max", "上限", "极限" -> {
                if (!canManageThrottle(player)) returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以调整同步节流参数。".with())
                val v = arg.getOrNull(1)?.toLongOrNull()?.takeIf { it in baseInterval().toLong()..HARD_MAX_INTERVAL_MS.toLong() }
                    ?: returnReply("[red]请输入 ${baseInterval()}~${HARD_MAX_INTERVAL_MS} 之间的毫秒数，例如：/syncthrottle max 650".with())
                maxIntervalMillis = v
                if (softMaxIntervalMillis > v) softMaxIntervalMillis = v
                reply(("[green]已设置高负载极限快照间隔上限为 [white]${v}ms\n" + throttleStatusText()).with())
            }
            "reset", "重置", "默认" -> {
                if (!canManageThrottle(player)) returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以重置同步节流参数。".with())
                baseIntervalMillis = 200L
                softMaxIntervalMillis = 440L
                maxIntervalMillis = 800L
                reply(("[green]已恢复默认同步节流档位（基准 200ms / 轻中压 440ms / 极限 800ms）。\n" + throttleStatusText()).with())
            }
            else -> replyUsage()
        }
    }
}
