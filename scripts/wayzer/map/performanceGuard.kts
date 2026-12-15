@file:Depends("wayzer/vote", "投票服务")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")

package wayzer.map

import arc.Core
import mindustry.game.EventType
import mindustry.gen.Player
import wayzer.VoteEvent
import wayzer.lib.MdtStorage
import wayzer.user.TrustLevel

name = "统一性能优化系统"

private val trustLevel = contextScript<TrustLevel>()

private val PERFORMANCE_MODE_KEY = "performanceGuard.mode"

private var performanceModeCache: String? = null
private var roundDisabledByVote = false
private var restoreRequestVersion = 0L
@Volatile private var liveStatusProvider: (() -> String)? = null

fun registerStatusProvider(provider: (() -> String)?) {
    liveStatusProvider = provider
}

fun pressureRestoreRequestVersion(): Long = restoreRequestVersion
private fun requestPressureRestore() { restoreRequestVersion++ }

fun performanceMode(): String {
    if (roundDisabledByVote) return "off"
    return performanceModeCache ?: "normal"
}

fun isConservativeMode(): Boolean = performanceMode() == "normal"

fun setPerformanceMode(mode: String) {
    val normalized = mode.lowercase()
    performanceModeCache = normalized
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(PERFORMANCE_MODE_KEY, normalized) }
    }
}

private fun canManagePerf(operator: Player?): Boolean {
    if (operator == null) return true
    return with(trustLevel) { hasTrustLevel(operator, "3+") }
}

private fun currentTps(): Int = Core.graphics.framesPerSecond.coerceIn(0, 255)

fun restoreConservative(reason: String = "压力恢复", silent: Boolean = false) {
    requestPressureRestore()
    if (!silent) {
        broadcast("[green][性能优化] 已请求恢复性能保护规则：{reason}".with("reason" to reason))
    }
}

fun enableConservative(operatorName: String = "系统") {
    roundDisabledByVote = false
    setPerformanceMode("normal")
    broadcast("[green]{operator}[green] 已开启统一性能优化系统。".with("operator" to operatorName))
}

fun disablePerformanceGuard(operatorName: String = "系统") {
    setPerformanceMode("off")
    requestPressureRestore()
    broadcast("[yellow]{operator}[yellow] 已关闭性能优化系统。".with("operator" to operatorName))
}

fun disableForCurrentRound(operatorName: String = "投票") {
    roundDisabledByVote = true
    requestPressureRestore()
    broadcast("[yellow]{operator}[yellow] 已关闭本局性能优化；下局将恢复服务器默认设置。".with("operator" to operatorName))
}

fun switchToExperimental(operatorName: String = "系统") {
    roundDisabledByVote = false
    setPerformanceMode("normal")
    broadcast("[yellow]{operator}[yellow] 已启用统一性能优化系统（旧实验性指令已兼容）。".with("operator" to operatorName))
}

fun conservativeStatusText(): String {
    val live = runCatching { liveStatusProvider?.invoke() }.getOrNull()
    if (!live.isNullOrBlank()) {
        val roundNote = if (roundDisabledByVote) "\n[yellow]本局已通过投票关闭性能优化（下局自动恢复）。" else ""
        return live + roundNote
    }
    val mode = performanceMode()
    return """
        |[cyan]性能优化模式：[white]$mode
        |[cyan]当前TPS：[white]${currentTps()}
        |[gray]压力采样模块尚未注册实时快照；请检查 serverPressure 脚本状态。
    """.trimMargin()
}

private suspend fun startPerfVote(starter: Player, enable: Boolean): Boolean {
    val desc = if (enable) "开启统一性能优化" else "关闭本局性能优化系统"
    val event = VoteEvent(
        thisScript,
        starter,
        voteDesc = desc.with(),
        extDesc = if (enable)
            "[yellow]通过后，TPS/游戏同步上行过高时会按等级执行统一优化；世界/音乐/CP流不会触发清单位。"
        else
            "[yellow]通过后本局不再自动清理单位/关闭处理器/兜底换图，已生效的可逆规则会恢复。",
        supportSingle = true,
    )
    if (!event.awaitResult()) return false
    if (enable) enableConservative(starter.name) else disableForCurrentRound(starter.name)
    return true
}

listen<EventType.WorldLoadEvent> {
    roundDisabledByVote = false
}

listen<EventType.ResetEvent> {
    roundDisabledByVote = false
}

onDisable {
    liveStatusProvider = null
}

onEnable {
    launch(Dispatchers.IO) {
        val storedMode = runCatching { MdtStorage.getSetting(PERFORMANCE_MODE_KEY)?.lowercase() }.getOrNull()
        if (storedMode.isNullOrBlank() || storedMode == "experimental") {
            performanceModeCache = "normal"
            runCatching { MdtStorage.setSetting(PERFORMANCE_MODE_KEY, "normal") }
        } else {
            performanceModeCache = storedMode
        }
    }

    val script = this
    VoteEvent.VoteCommands += CommandInfo(script, "perf", "[cyan]常驻性能保护[gray]（需50%同意）") {
        aliases = listOf("性能优化", "性能保护")
        usage = "<on|off|status>"
        permission = "wayzer.vote.perf"
        body {
            when (arg.getOrNull(0)?.lowercase()) {
                "on", "enable", "开启" -> startPerfVote(player!!, true)
                "off", "disable", "关闭" -> startPerfVote(player!!, false)
                "status", "状态" -> player!!.sendMessage(conservativeStatusText())
                else -> replyUsage()
            }
        }
    }
}

command("perf", "性能优化系统") {
    usage = "[status|on|off|reset]"
    aliases = listOf("性能优化", "性能保护")
    body {
        val op = arg.getOrNull(0)?.lowercase() ?: "status"
        when (op) {
            "status", "状态" -> reply(conservativeStatusText().with())
            "on", "enable", "开启" -> {
                if (!canManagePerf(player)) returnReply("[red]权限不足：只有 3+级 和 4级/admin 可以直接开启性能优化。".with())
                enableConservative(player?.name ?: "控制台")
            }
            "off", "disable", "关闭" -> {
                if (!canManagePerf(player)) returnReply("[red]权限不足：只有 3+级 和 4级/admin 可以直接关闭性能优化。".with())
                disablePerformanceGuard(player?.name ?: "控制台")
            }
            "reset", "恢复" -> {
                if (!canManagePerf(player)) returnReply("[red]权限不足：只有 3+级 和 4级/admin 可以恢复性能优化状态。".with())
                restoreConservative("管理员手动恢复")
            }
            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("wayzer.vote.perf")
