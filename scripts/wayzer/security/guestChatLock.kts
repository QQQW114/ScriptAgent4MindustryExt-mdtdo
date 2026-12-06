@file:Depends("coreMindustry/utilNextChat", "聊天输入拦截")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreMindustry.UtilNextChat.OnChat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import mindustry.gen.Groups
import wayzer.lib.PlayerData
import java.util.concurrent.ConcurrentHashMap

name = "禁止游客发言"

/*
 * 管理员可随时开关的游客发言限制：
 * - 开启后，未登录游客不能发送公屏聊天与 /t、/a 聊天通道消息；
 * - 没有时间上限，只有 /guestchatlock off（或 toggle）才会解除；
 * - 开关写入脚本配置（wayzer.security.guestChatLock.enabled），重启/热重载后保留；
 * - 已登录玩家、原生 admin 不受影响；/login、/register、/help 等指令照常可用；
 * - 不封 IP、不踢人、不写数据库，解除后立即恢复。
 *
 * 维护注意：
 * - “游客”口径与账号体系一致：PlayerData[player].authed == false（未登录且未自动登录）。
 * - “发言”口径与 guestEarlyChatBan 一致：普通公屏消息 + /t、/a；不拦截 /r 与私聊命令。
 * - 聊天热路径只读内存开关，不读配置、不写日志；只有管理员切换开关时才写配置。
 */

private val LOCK_PERMISSION = "wayzer.admin.security"

/** 同一玩家被拦截后的提示间隔，避免刷屏时反过来打扰玩家。 */
private val TIP_INTERVAL_MILLIS = 15_000L

/** 聊天热路径只读这个内存镜像，不触达配置文件。 */
@Volatile
private var runtimeEnabled = false

// 持久化开关：管理员指令写入，onChange 同步内存镜像；重启/热重载后继续生效。
private val enabledKey = config.key(
    "enabled",
    false,
    "是否禁止未登录游客发言（true=禁止）；由 /guestchatlock 切换，跨重启保留"
) { runtimeEnabled = it }

/** 与 guestEarlyChatBan 一致的“发言”口径：普通公屏消息，以及 /t、/a 两个聊天通道指令。 */
private val chatCommandNames = setOf("t", "a")

private fun isChatInput(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    if (!trimmed.startsWith("/")) return true
    val command = trimmed.removePrefix("/")
        .substringBefore(' ')
        .substringBefore('\t')
        .lowercase()
    return command in chatCommandNames
}

/** PlayerData 取不到时按放行处理：门控失败不能误伤正常玩家。 */
private fun isGuest(player: Player): Boolean =
    runCatching { !PlayerData[player].authed }.getOrDefault(false)

private fun onlineGuestCount(): Int =
    runCatching { Groups.player.count { !PlayerData[it].authed } }.getOrDefault(0)

private val lastTipAt = ConcurrentHashMap<String, Long>()

private fun tipGuest(player: Player) {
    val uuid = player.uuid()
    val now = System.currentTimeMillis()
    val last = lastTipAt[uuid] ?: 0L
    if (now - last < TIP_INTERVAL_MILLIS) return
    lastTipAt[uuid] = now
    launch(Dispatchers.game) {
        player.sendMessage(
            ("[red]服务器已禁止游客发言。\n" +
                    "[gray]请使用 [gold]/login[] 登录或 [gold]/register[] 注册账号后再聊天。").with()
        )
    }
}

private fun operatorName(source: Player?): String = source?.plainName() ?: "控制台"

private fun applyLock(value: Boolean, source: String) {
    runCatching { enabledKey.set(value) }
        .onFailure { logger.warning("[游客发言] 持久化开关失败（本次运行期仍生效）：${it.message}") }
    runtimeEnabled = value
    if (value) {
        logger.warning("[游客发言] 已由 $source 开启：未登录游客不能发言（无时间上限）")
        broadcast(
            ("[red]「禁止游客发言」已生效[gray]：当前未登录游客不能聊天；" +
                    "登录或注册后立即恢复（来源：$source）。").with()
        )
    } else {
        logger.info("[游客发言] 已由 $source 解除：未登录游客恢复发言")
        broadcast(("[green]「禁止游客发言」已解除[gray]：未登录游客可以正常聊天（来源：$source）。").with())
    }
}

private fun statusText(): String = """
    |[cyan]游客发言限制
    |[white]状态：${if (runtimeEnabled) "[red]已开启（禁止游客发言）[]" else "[green]已关闭（游客可正常发言）[]"}
    |[white]拦截范围：未登录（含无法自动登录）游客的公屏聊天与 /t、/a 消息
    |[white]不受影响：已登录玩家与原生 admin；/login、/register 等指令照常可用
    |[white]当前在线游客：[yellow]${onlineGuestCount()}[] 人
    |[gray]没有时间上限，只有 /guestchatlock off 才会解除；开关跨重启保留，不封 IP、不踢人。
""".trimMargin()

onEnable {
    logger.info(
        "[游客发言] 已加载：${if (runtimeEnabled) "已开启（未登录游客不能发言）" else "未开启"}"
    )
}

listen<EventType.PlayerLeave> {
    lastTipAt.remove(it.player.uuid())
}

listen<EventType.ResetEvent> {
    lastTipAt.clear()
}

listenTo<OnChat>(Event.Priority.Intercept) {
    if (!runtimeEnabled) return@listenTo
    if (player.admin) return@listenTo
    if (!isGuest(player)) return@listenTo
    if (!isChatInput(text)) return@listenTo
    // 先拦下消息，保证不广播；再按节流给游客一条登录引导。
    received = true
    tipGuest(player)
}

command("guestchatlock", "管理指令：禁止或恢复未登录游客发言") {
    usage = "[status|on|off|toggle]"
    aliases = listOf("禁止游客发言", "游客禁言", "guesttalklock")
    requirePermission(LOCK_PERMISSION)
    body {
        when (arg.firstOrNull()?.trim()?.lowercase()) {
            null, "", "status", "状态" -> reply(statusText().with())

            "on", "true", "1", "enable", "开启", "开", "禁止" -> {
                if (runtimeEnabled) returnReply("[yellow]当前已经是「禁止游客发言」状态，无需重复开启。".with())
                applyLock(true, operatorName(player))
                reply("[green]已开启「禁止游客发言」（无时间上限，已持久化）。".with())
            }

            "off", "false", "0", "disable", "关闭", "关", "解除", "取消" -> {
                if (!runtimeEnabled) returnReply("[yellow]当前没有开启「禁止游客发言」，游客可以正常聊天。".with())
                applyLock(false, operatorName(player))
                reply("[green]已解除「禁止游客发言」（已持久化），游客可以正常聊天。".with())
            }

            "toggle", "切换" -> {
                val next = !runtimeEnabled
                applyLock(next, operatorName(player))
                reply(
                    (if (next) "[green]已开启「禁止游客发言」（无时间上限，已持久化）。"
                    else "[green]已解除「禁止游客发言」（已持久化），游客可以正常聊天。").with()
                )
            }

            else -> replyUsage()
        }
    }
}
