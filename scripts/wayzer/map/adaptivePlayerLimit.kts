@file:Depends("wayzer/map/serverPressure", "服务器压力判断")

package wayzer.map

import mindustry.Vars
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.gen.Player

name = "自适应人数上限"

private val pressure = contextScript<ServerPressure>()

// ScriptAgent 会先加载脚本，再解析启动参数中的原版 `playerlimit`。
// 因此不能在顶层立刻读取 playerLimit；需要延迟接管，避免覆盖启动参数。
private var startupPlayerLimit = 0
private var limitControlInitialized = false
private val fallbackBaseLimit = 18

var adaptiveLimitEnabled by config.key(true, "是否启用自适应人数上限")
var baseLimitOverride by config.key(0, "基础人数上限；0表示使用服务端启动时playerLimit")
var maxDynamicLimit by config.key(32, "自适应人数最高上限")
var adjustStep by config.key(2, "每轮人数上限增减步长")
var adjustIntervalMillis by config.key(60_000L, "人数上限调整周期(ms)")
var expandHeadroom by config.key(2, "距离当前动态上限多少人以内即可尝试扩容")
var pressurePollMillis by config.key(5_000L, "压力采样检查周期(ms)")
var startupInitDelayMillis by config.key(10_000L, "启动后延迟接管原生playerLimit(ms)")
var trafficQuietMillis by config.key(5 * 60_000L, "允许扩容前需要连续无压力的时间(ms)")
var expandTrafficMbps by config.key(0.0, "允许扩容的平均上行阈值(Mbps)；0表示自动跟随上行预算的85%")
var pressureShrinkMillis by config.key(3 * 60_000L, "持续高压(L2+或同步限制>=2)超过该时长后主动回缩动态上限(ms)")
var kickFullMessage by config.key("服务器已满，请稍后再试。", "玩家超过动态上限时的踢出提示")

private var dynamicPlayerLimit = 0
private var lastPressureAt = System.currentTimeMillis()
private var highPressureSinceAt = 0L
private var lastAdjustAt = System.currentTimeMillis()
private val pendingPlayers = mutableSetOf<String>()

private fun currentNativePlayerLimit(): Int =
    Vars.netServer.admins.playerLimit.takeIf { it > 0 } ?: fallbackBaseLimit

private fun startupBaseLimit(): Int {
    if (startupPlayerLimit <= 0) startupPlayerLimit = currentNativePlayerLimit()
    return startupPlayerLimit
}

private fun configuredBaseLimit(): Int {
    val configured = if (baseLimitOverride > 0) baseLimitOverride else startupBaseLimit()
    return configured.takeIf { it > 0 } ?: fallbackBaseLimit
}

/**
 * 返回本脚本接管时使用的初始人数上限（基础值），而不是当前动态扩容后的上限。
 */
fun initialPlayerLimit(): Int? =
    if (limitControlInitialized) configuredBaseLimit().coerceAtLeast(1) else null

private fun effectiveMaxLimit(): Int =
    maxDynamicLimit.coerceAtLeast(configuredBaseLimit()).coerceAtLeast(1)

private fun effectiveStep(): Int =
    adjustStep.coerceAtLeast(1)

private fun effectiveExpandTrafficThreshold(budgetMbps: Double): Double {
    if (expandTrafficMbps > 0.0) return expandTrafficMbps
    return (budgetMbps * 0.85).coerceAtLeast(1.0)
}

private fun ensureDynamicLimit(): Int {
    val base = configuredBaseLimit().coerceAtLeast(1)
    val maxLimit = effectiveMaxLimit()
    if (dynamicPlayerLimit <= 0) dynamicPlayerLimit = base
    dynamicPlayerLimit = dynamicPlayerLimit.coerceIn(base, maxLimit)
    return dynamicPlayerLimit
}

private fun pendingCount(): Int = pendingPlayers.size

private fun nativeTargetLimit(): Int = ensureDynamicLimit()

private fun refreshNativePlayerLimit(): Int {
    if (!limitControlInitialized) return Vars.netServer.admins.playerLimit
    val target = if (adaptiveLimitEnabled) nativeTargetLimit() else startupBaseLimit()
    if (Vars.netServer.admins.playerLimit != target) {
        Vars.netServer.admins.playerLimit = target
    }
    return target
}

private fun restoreNativePlayerLimit() {
    val restore = startupPlayerLimit
    if (restore <= 0) return
    if (Vars.netServer.admins.playerLimit != restore) {
        Vars.netServer.admins.playerLimit = restore
    }
}

private fun initializeLimitControl(now: Long = System.currentTimeMillis()) {
    if (limitControlInitialized) return
    startupBaseLimit()
    dynamicPlayerLimit = configuredBaseLimit().coerceIn(1, effectiveMaxLimit())
    lastPressureAt = now
    highPressureSinceAt = 0L
    lastAdjustAt = now
    limitControlInitialized = true
    refreshNativePlayerLimit()
    logger.info("[自适应人数] 已接管原生 playerLimit=$startupPlayerLimit，动态上限=$dynamicPlayerLimit")
}

private fun isAnyPressure(s: ServerPressure.PressureSnapshot): Boolean =
    s.tpsLevel > 0 || s.trafficLevel > 0 || s.throttleLevel > 0 || s.level > 0

private fun isHighPressure(s: ServerPressure.PressureSnapshot): Boolean =
    s.level >= 2 || s.throttleLevel >= 2

private fun observePressure(s: ServerPressure.PressureSnapshot, now: Long = System.currentTimeMillis()) {
    if (isAnyPressure(s)) {
        lastPressureAt = now
    }
    if (isHighPressure(s)) {
        if (highPressureSinceAt <= 0L) highPressureSinceAt = now
    } else {
        highPressureSinceAt = 0L
    }
}

private fun quietFor(now: Long = System.currentTimeMillis()): Long =
    (now - lastPressureAt).coerceAtLeast(0L)

private fun quietEnough(now: Long = System.currentTimeMillis()): Boolean =
    quietFor(now) >= trafficQuietMillis.coerceAtLeast(0L)

private fun canExpand(s: ServerPressure.PressureSnapshot, now: Long = System.currentTimeMillis()): Boolean {
    if (!quietEnough(now)) return false
    if (s.inTransferWindow) return false
    return s.averageTrafficMbps < effectiveExpandTrafficThreshold(s.trafficBudgetMbps)
}

private fun shouldShrinkByPressure(before: Int, base: Int, now: Long): Boolean {
    if (before <= base) return false
    val shrinkDelay = pressureShrinkMillis.coerceAtLeast(30_000L)
    return highPressureSinceAt > 0L && now - highPressureSinceAt >= shrinkDelay
}

private fun adjustDynamicLimit(now: Long = System.currentTimeMillis()) {
    if (!adaptiveLimitEnabled) {
        restoreNativePlayerLimit()
        return
    }

    val s = with(pressure) { currentPressure() }
    observePressure(s, now)

    val before = ensureDynamicLimit()
    val current = Groups.player.size() + pendingCount()
    val base = configuredBaseLimit().coerceAtLeast(1)
    val maxLimit = effectiveMaxLimit()
    val step = effectiveStep()

    var reasonTag = ""
    dynamicPlayerLimit = when {
        shouldShrinkByPressure(before, base, now) -> {
            reasonTag = "持续高压回缩"
            highPressureSinceAt = now
            (before - step).coerceAtLeast(base)
        }

        current >= before - expandHeadroom.coerceAtLeast(0) && before < maxLimit && canExpand(s, now) -> {
            reasonTag = "扩容"
            (before + step).coerceAtMost(maxLimit)
        }

        current < before - expandHeadroom.coerceAtLeast(0) - step -> {
            reasonTag = "空闲回收"
            (before - step).coerceAtLeast(base)
        }

        else -> before
    }.coerceIn(base, maxLimit)

    val native = refreshNativePlayerLimit()
    lastAdjustAt = now

    if (dynamicPlayerLimit != before) {
        logger.info(
            "[自适应人数] $reasonTag: $before -> $dynamicPlayerLimit, " +
                "online=$current, native=$native, tps=${s.currentTps}, " +
                "avgTraffic=${formatMbps(s.averageTrafficMbps)}/${formatMbps(s.trafficBudgetMbps)}Mbps"
        )
    }
}

private fun tickLimitControl() {
    if (!limitControlInitialized) return
    val now = System.currentTimeMillis()
    if (!adaptiveLimitEnabled) {
        restoreNativePlayerLimit()
        return
    }
    val s = with(pressure) { currentPressure() }
    observePressure(s, now)
    if (now - lastAdjustAt >= adjustIntervalMillis.coerceAtLeast(5_000L)) {
        adjustDynamicLimit(now)
    } else {
        refreshNativePlayerLimit()
    }
}

private fun playerPendingKey(player: Player): String = "${player.uuid()}:${player.usid()}"

private fun removePendingLater(key: String) {
    launch(Dispatchers.game) {
        delay(20_000L)
        if (pendingPlayers.remove(key)) refreshNativePlayerLimit()
    }
}

private fun formatMillis(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    val minutes = seconds / 60
    val rest = seconds % 60
    return if (minutes > 0) "${minutes}分${rest}秒" else "${rest}秒"
}

private fun formatMbps(value: Double): String = "%.2f".format(value)

private fun statusText(): String {
    if (!limitControlInitialized) {
        return """
            |[cyan]自适应人数上限：[yellow]等待接管
            |[cyan]当前原生上限：[white]${Vars.netServer.admins.playerLimit}
            |[gray]脚本会在启动后延迟 ${formatMillis(startupInitDelayMillis.coerceAtLeast(0L))} 接管，避免覆盖启动参数中的原版 playerlimit。
        """.trimMargin()
    }
    val now = System.currentTimeMillis()
    val s = with(pressure) { currentPressure() }
    val base = configuredBaseLimit()
    val dynamic = ensureDynamicLimit()
    val native = Vars.netServer.admins.playerLimit
    val current = Groups.player.size()
    val pending = pendingCount()
    val quiet = quietFor(now)
    val quietNeed = trafficQuietMillis.coerceAtLeast(0L)
    val quietLeft = (quietNeed - quiet).coerceAtLeast(0L)
    val nextAdjust = (adjustIntervalMillis.coerceAtLeast(5_000L) - (now - lastAdjustAt)).coerceAtLeast(0L)
    val expandThreshold = effectiveExpandTrafficThreshold(s.trafficBudgetMbps)
    val thresholdSource = if (expandTrafficMbps > 0.0) "手动覆盖" else "预算×85%"
    return """
        |[cyan]自适应人数上限：${if (adaptiveLimitEnabled) "[green]启用" else "[yellow]关闭"}
        |[cyan]当前人数：[white]$current[]（待确认 $pending） / 动态上限 [white]$dynamic[] / 原生上限 [white]$native
        |[cyan]基础/最高/步长/快满提前量：[white]$base / ${effectiveMaxLimit()} / ${effectiveStep()} / ${expandHeadroom.coerceAtLeast(0)}
        |[cyan]平均上行：[white]${formatMbps(s.averageTrafficMbps)} Mbps[]，扩容阈值 [white]${formatMbps(expandThreshold)} Mbps[]（$thresholdSource）
        |[cyan]当前压力：[white]TPS等级 ${s.tpsLevel} / 上行等级 ${s.trafficLevel} / 同步限制 ${s.throttleLevel}[]，连续安静 [white]${formatMillis(quiet)}[]（还需 [white]${formatMillis(quietLeft)}[]）
        |[cyan]下次调整：[white]${formatMillis(nextAdjust)}
        |[gray]说明：扩容需同时满足无 TPS 与上行压力；持续高压将平滑回缩上限至基础值（不踢已在线玩家）。
    """.trimMargin()
}

listen<EventType.PlayerConnect> { event ->
    if (!limitControlInitialized) return@listen
    if (!adaptiveLimitEnabled) return@listen
    val target = event.player
    val key = playerPendingKey(target)
    val projected = Groups.player.size() + pendingCount() + 1
    val limit = ensureDynamicLimit()
    if (projected > limit && !target.admin) {
        refreshNativePlayerLimit()
        target.kick("$kickFullMessage 当前动态上限：${limit}人。", 0L)
        return@listen
    }
    if (projected > limit && target.admin) {
        logger.info("[自适应人数] 放行原生管理员 ${target.plainName()} 满员进服 (projected=$projected, limit=$limit)")
    }

    pendingPlayers += key
    refreshNativePlayerLimit()
    removePendingLater(key)
}

listen<EventType.PlayerJoin> {
    pendingPlayers.remove(playerPendingKey(it.player))
    refreshNativePlayerLimit()
}

listen<EventType.PlayerLeave> {
    pendingPlayers.remove(playerPendingKey(it.player))
    refreshNativePlayerLimit()
}

onEnable {
    launch(Dispatchers.game) {
        delay(startupInitDelayMillis.coerceAtLeast(0L))
        initializeLimitControl()
        while (true) {
            delay(pressurePollMillis.coerceAtLeast(1_000L))
            tickLimitControl()
        }
    }
}

onDisable {
    pendingPlayers.clear()
    restoreNativePlayerLimit()
}

command("adaptiveplayerlimit", "管理指令：自适应人数上限") {
    usage = "[status|on|off|reset|base <人数|reset>|max <人数>|threshold <Mbps|auto>|step <人数>|headroom <人数>|quiet <分钟>]"
    aliases = listOf("人数上限", "自适应人数", "apl")
    permission = "wayzer.map.adaptivePlayerLimit"
    body {
        when (arg.getOrNull(0)?.lowercase() ?: "status") {
            "status", "状态" -> reply(statusText().with())

            "on", "enable", "开启", "启用" -> {
                adaptiveLimitEnabled = true
                initializeLimitControl()
                dynamicPlayerLimit = configuredBaseLimit().coerceIn(1, effectiveMaxLimit())
                val now = System.currentTimeMillis()
                lastPressureAt = now
                highPressureSinceAt = 0L
                lastAdjustAt = now
                refreshNativePlayerLimit()
                reply(("[green]已启用自适应人数上限。\n" + statusText()).with())
            }

            "off", "disable", "关闭", "禁用" -> {
                adaptiveLimitEnabled = false
                pendingPlayers.clear()
                restoreNativePlayerLimit()
                val restore = startupPlayerLimit.takeIf { it > 0 } ?: Vars.netServer.admins.playerLimit
                reply("[green]已关闭自适应人数上限，并恢复服务端启动时 playerLimit=$restore。".with())
            }

            "reset", "重置" -> {
                initializeLimitControl()
                dynamicPlayerLimit = configuredBaseLimit().coerceIn(1, effectiveMaxLimit())
                lastAdjustAt = System.currentTimeMillis()
                highPressureSinceAt = 0L
                refreshNativePlayerLimit()
                reply(("[green]已将动态上限重置为基础上限。\n" + statusText()).with())
            }

            "base", "基础" -> {
                val value = arg.getOrNull(1)
                    ?: returnReply("[red]请输入基础人数，例如：/adaptiveplayerlimit base 18；或 /adaptiveplayerlimit base reset 使用启动配置。".with())
                if (value.equals("reset", ignoreCase = true) || value == "默认") {
                    baseLimitOverride = 0
                } else {
                    baseLimitOverride = value.toIntOrNull()?.takeIf { it > 0 }
                        ?: returnReply("[red]基础人数必须是正整数。".with())
                }
                initializeLimitControl()
                dynamicPlayerLimit = ensureDynamicLimit()
                refreshNativePlayerLimit()
                reply(("[green]已设置基础人数上限。\n" + statusText()).with())
            }

            "max", "最高", "最大" -> {
                val value = arg.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
                    ?: returnReply("[red]请输入最高人数，例如：/adaptiveplayerlimit max 32".with())
                maxDynamicLimit = value
                initializeLimitControl()
                dynamicPlayerLimit = ensureDynamicLimit()
                refreshNativePlayerLimit()
                reply(("[green]已设置自适应最高人数。\n" + statusText()).with())
            }

            "threshold", "traffic", "上行", "阈值" -> {
                val raw = arg.getOrNull(1)
                    ?: returnReply("[red]请输入上行阈值Mbps，或输入 auto 自动跟随预算×85%。".with())
                if (raw.equals("auto", ignoreCase = true) || raw.equals("reset", ignoreCase = true) || raw == "自动") {
                    expandTrafficMbps = 0.0
                    reply(("[green]已切换扩容上行阈值为自动联动（预算×85%）。\n" + statusText()).with())
                } else {
                    val value = raw.toDoubleOrNull()?.takeIf { it > 0.0 }
                        ?: returnReply("[red]请输入上行阈值Mbps，例如：/adaptiveplayerlimit threshold 16".with())
                    expandTrafficMbps = value
                    reply(("[green]已设置扩容平均上行阈值为 ${formatMbps(value)} Mbps。\n" + statusText()).with())
                }
            }

            "step", "步长" -> {
                val value = arg.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
                    ?: returnReply("[red]请输入每轮增减人数，例如：/adaptiveplayerlimit step 2".with())
                adjustStep = value
                initializeLimitControl()
                dynamicPlayerLimit = ensureDynamicLimit()
                refreshNativePlayerLimit()
                reply(("[green]已设置人数上限调整步长。\n" + statusText()).with())
            }

            "headroom", "nearfull", "快满", "提前量" -> {
                val value = arg.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 }
                    ?: returnReply("[red]请输入快满提前量，例如：/adaptiveplayerlimit headroom 2 表示上限18时16人即可尝试扩容。".with())
                expandHeadroom = value
                initializeLimitControl()
                dynamicPlayerLimit = ensureDynamicLimit()
                refreshNativePlayerLimit()
                reply(("[green]已设置快满扩容提前量。\n" + statusText()).with())
            }

            "quiet", "安静", "冷静" -> {
                val minutes = arg.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L }
                    ?: returnReply("[red]请输入分钟数，例如：/adaptiveplayerlimit quiet 5".with())
                trafficQuietMillis = minutes * 60_000L
                reply(("[green]已设置扩容前连续无压力时间为 ${minutes} 分钟。\n" + statusText()).with())
            }

            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("wayzer.map.adaptivePlayerLimit", group = "@admin")
