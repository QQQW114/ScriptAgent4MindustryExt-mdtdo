@file:Depends("coreMindustry/utilNextChat", "聊天/指令输入拦截")
@file:Depends("wayzer/security/securityGuard", "IP封禁记录与入服拦截")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreMindustry.UtilNextChat.OnChat
import wayzer.lib.PlayerData
import java.util.concurrent.ConcurrentHashMap

name = "游客进服速发言IP封禁"

/**
 * 针对“进服即刷屏”的机器人：未登录游客在进服窗口内发出聊天时，
 * 立即封禁其来源 IP 并踢出，本条发言不广播。
 *
 * 判定口径：
 * - “游客”= PlayerData.authed 为 false（账号体系里与其它脚本一致：未登录/未自动登录）。
 * - “发言”= 普通公屏聊天，以及 /t、/a 两个聊天通道指令；
 *   /login、/register、/help 等正常指令不参与判定，避免误封正在登录的新玩家。
 * - 计时起点为 PlayerJoin（玩家真正进入服务器），窗口内任一条发言即命中。
 *
 * 封禁复用 securityGuard 的 IP 封禁体系（落盘 security.ipBan.*，
 * 可在 /banips 查看、/unbanip 解除），因此本脚本不维护自己的封禁表。
 */
private val securityGuard = contextScript<SecurityGuard>()

private val enabled by config.key(true, "是否启用游客进服速发言IP封禁")
private val joinWindowMillis by config.key(5_000L, "进服后多少毫秒内发言判定为刷屏机器人(ms)")
private val banMinutes by config.key(1440L, "命中后IP封禁时长(分钟)，不足1分钟按1分钟处理")

/** 聊天通道指令：与普通公屏消息一样计入“发言”。 */
private val chatCommandNames = setOf("t", "a")

private val joinedAt = ConcurrentHashMap<String, Long>()
private val handledUuids = ConcurrentHashMap.newKeySet<String>()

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

private fun describe(text: String): String =
    text.trim().replace(Regex("\\s+"), " ").take(80)

private fun banReason(text: String): String =
    "游客进服${windowSeconds()}秒内发言，判定为刷屏机器人：${describe(text)}"

private fun windowSeconds(): Long = (joinWindowMillis / 1000).coerceAtLeast(1)

listen<EventType.PlayerJoin> {
    joinedAt[it.player.uuid()] = System.currentTimeMillis()
}

listen<EventType.PlayerLeave> {
    val uuid = it.player.uuid()
    joinedAt.remove(uuid)
    handledUuids.remove(uuid)
}

listen<EventType.ResetEvent> {
    joinedAt.clear()
    handledUuids.clear()
}

listenTo<OnChat>(Event.Priority.Intercept) {
    if (!enabled) return@listenTo
    if (!isChatInput(text)) return@listenTo
    // 原生 admin 不受本规则限制，避免管理员未登录调试时把自己 IP 封掉。
    if (player.admin) return@listenTo

    val uuid = player.uuid()
    val data = PlayerData[player]
    if (data.authed) return@listenTo

    val joined = joinedAt[uuid] ?: return@listenTo
    val elapsed = System.currentTimeMillis() - joined
    if (elapsed < 0 || elapsed > joinWindowMillis) return@listenTo

    // 先置 received，保证窗口内的发言不会广播出去；封禁每次进服只尝试一次。
    received = true
    if (uuid in handledUuids) return@listenTo
    handledUuids += uuid

    val ip = with(securityGuard) { playerIpForAdmin(player) }
    val minutes = banMinutes.coerceAtLeast(1)
    val bannedIp = runCatching {
        with(securityGuard) { manualBanIp(ip, minutes, banReason(text), null, uuid, data.name) }
    }.onFailure {
        logger.warning("[游客速发言] 封禁IP时出现异常（玩家=${data.name} UUID=$uuid IP=$ip）：${it.message}")
    }.getOrNull()

    if (bannedIp == null) {
        logger.warning(
            "[游客速发言] 未执行IP封禁（玩家=${data.name} UUID=$uuid IP=$ip）：安全风控总开关关闭，或该IP属于本地/内网被忽略"
        )
    } else {
        logger.warning(
            "[游客速发言] 已封禁IP $bannedIp ${minutes}分钟（玩家=${data.name} UUID=$uuid 进服${elapsed}ms）：${describe(text)}"
        )
    }
}

command("guestchatban", "管理指令：查看游客进服速发言IP封禁状态") {
    aliases = listOf("游客速发言", "速发言封禁")
    requirePermission("wayzer.admin.security")
    body {
        val state = if (enabled) "[green]启用[]" else "[red]停用[]"
        reply(
            ("[cyan]游客进服速发言IP封禁\n" +
                    "[white]状态：$state\n" +
                    "[white]判定窗口：[yellow]${windowSeconds()}秒[]；命中封禁时长：[yellow]${banMinutes.coerceAtLeast(1)}分钟[]\n" +
                    "[white]计时中的在线玩家：[yellow]${joinedAt.size}[]；已命中：[yellow]${handledUuids.size}[]\n" +
                    "[gray]只判定未登录游客的普通聊天与 /t、/a 聊天指令；登录/注册/帮助等指令不参与。\n" +
                    "[gray]封禁记录沿用安全风控体系，可在 /banips 查看、/unbanip 解除。").with()
        )
    }
}
