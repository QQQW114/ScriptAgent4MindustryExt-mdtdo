@file:Depends("coreMindustry/utilNextChat", "聊天/指令输入拦截")
@file:Depends("wayzer/security/securityGuard", "IP封禁记录与入服拦截")
@file:Depends("wayzer/vote", "投票开关")
@file:Depends("wayzer/mdtDatabase", "持久化开关状态")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import cf.wayzer.scriptAgent.events.ScriptDisableEvent
import coreLibrary.lib.PermissionApi
import coreMindustry.UtilNextChat.OnChat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import wayzer.VoteEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.util.concurrent.ConcurrentHashMap

name = "游客进服速发言IP封禁"

/**
 * 针对“进服即刷屏”的机器人：未登录游客在进服窗口内发出聊天时，
 * 立即封禁其来源 IP 并踢出，本条发言不广播；
 * 另外在观察窗口内对所有非管理员玩家做刷屏/连发/短文本检测，命中同样封禁 IP。
 *
 * 判定口径：
 * - “游客”= PlayerData.authed 为 false（账号体系里与其它脚本一致：未登录/未自动登录）。
 * - “发言”= 普通公屏聊天，以及 /t、/a 两个聊天通道指令；
 *   /login、/register、/help 等正常指令不参与判定，避免误封正在登录的新玩家。
 * - 计时起点为 PlayerJoin（玩家真正进入服务器）：
 *   · 规则一：游客在 joinWindowMillis（默认 90 秒）内任一条发言即命中；
 *   · 规则二：所有非管理员玩家在 observationMillis（默认 210 秒）内，
 *     单位时间条数超限（刷屏）、相同文本重复（连发）、短文本连发（字数过少）任一命中即封禁。
 *
 * 封禁复用 securityGuard 的 IP 封禁体系（落盘 security.ipBan.*，
 * 可在 /banips 查看、/unbanip 解除），因此本脚本不维护自己的封禁表。
 */
private val securityGuard = contextScript<SecurityGuard>()

private val enabled by config.key(true, "是否启用游客进服速发言IP封禁（数据库无持久化开关时作为默认值）")
private val joinWindowMillis by config.key(90_000L, "游客进服后多少毫秒内发言即判定为刷屏机器人(ms)")
private val banMinutes by config.key(1440L, "命中后IP封禁时长(分钟)，不足1分钟按1分钟处理")
private val observationMillis by config.key(210_000L, "进服后观察窗口(ms)：窗口内检测刷屏/连发/短文本，命中即封禁IP")
private val spamWindowMillis by config.key(10_000L, "刷屏判定：统计时间窗(ms)")
private val spamCount by config.key(10, "刷屏判定：时间窗内消息条数达到该值即封禁")
private val repeatCount by config.key(5, "连发判定：同一文本在观察窗口内重复达到该次数即封禁")
private val shortTextMaxLength by config.key(2, "短文本判定：去除空白后字数不超过该值算作短文本")
private val shortTextWindowMillis by config.key(30_000L, "短文本判定：统计时间窗(ms)")
private val shortTextCount by config.key(6, "短文本判定：时间窗内短文本条数达到该值即封禁")

/** 持久化开关：与 config 的 enabled 分离，供投票/管理指令在运行期切换。 */
private val ENABLED_SETTING_KEY = "security.guestEarlyChatBan.enabled"

private val toggleLock = Any()

@Volatile
private var runtimeEnabled: Boolean = enabled

/** 是否已完成一次持久化开关读取；读取完成前不介入聊天，避免“已关闭但启动瞬间仍封禁”。 */
@Volatile
private var persistedStateLoaded: Boolean = false

fun isGuestChatBanEnabled(): Boolean = runtimeEnabled

/**
 * 切换开关并异步持久化；投票与管理员技能按钮共用这一入口，保证状态一致。
 * 关闭后聊天监听直接返回，不拦截、不记 IP、不封禁、不踢人。
 */
fun setGuestChatBanEnabled(value: Boolean, operator: String? = null): Boolean {
    // 与启动时的持久化读取互斥：人工/投票切换优先于迟到的读库结果。
    synchronized(toggleLock) {
        runtimeEnabled = value
        persistedStateLoaded = true
    }
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(ENABLED_SETTING_KEY, value.toString()) }
            .onFailure { logger.warning("[游客速发言] 持久化开关失败：${it.message}") }
    }
    val who = operator?.takeIf { it.isNotBlank() } ?: "系统"
    logger.info("[游客速发言] 开关已由 $who 设为${if (value) "开启" else "关闭"}（异步持久化中）")
    return value
}

onEnable {
    val script = this
    // /vote 子命令：投票通过后开启开关；重复注册前先按脚本清理，避免重载后出现重复项。
    VoteEvent.VoteCommands.removeAll(script)
    VoteEvent.VoteCommands += CommandInfo(script, "guestchatban", "[cyan]开启游客进服速发言IP封禁[gray]（需50%同意）") {
        aliases = listOf("游客速发言封禁", "速发言封禁投票")
        permission = "wayzer.vote.guestChatBan"
        body {
            startGuestChatBanVote(player!!)
        }
    }
    launch(Dispatchers.IO) {
        val persisted = runCatching {
            MdtStorage.getSetting(ENABLED_SETTING_KEY)?.trim()?.toBooleanStrictOrNull()
        }.onFailure {
            logger.warning("[游客速发言] 读取持久化开关失败，沿用配置默认值：${it.message}")
        }.getOrNull()
        synchronized(toggleLock) {
            if (!persistedStateLoaded) {
                if (persisted != null) runtimeEnabled = persisted
            }
            persistedStateLoaded = true
        }
    }
}

/** 聊天通道指令：与普通公屏消息一样计入“发言”。 */
private val chatCommandNames = setOf("t", "a")

private val joinedAt = ConcurrentHashMap<String, Long>()
private val handledUuids = ConcurrentHashMap.newKeySet<String>()

/** 观察窗口内的聊天样本：只保留归一化文本与时间，离开/换图/命中封禁后清理。 */
private data class ChatSample(val at: Long, val text: String)

private val sampleLock = Any()
private val chatSamples = HashMap<String, ArrayDeque<ChatSample>>()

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

private fun windowSeconds(): Long = (joinWindowMillis / 1000).coerceAtLeast(1)

private fun observationSeconds(): Long = (observationMillis / 1000).coerceAtLeast(1)

private fun normalizeForRepeat(text: String): String =
    text.trim().replace(Regex("\\s+"), " ").lowercase()

private fun shortLength(text: String): Int =
    text.trim().replace(Regex("\\s+"), "").length

private fun forgetSamples(uuid: String) {
    synchronized(sampleLock) { chatSamples.remove(uuid) }
}

/**
 * 观察窗口内的刷屏规则：刷屏（单位时间条数）、连发（相同文本重复）、短文本（字数过少连发）。
 * 命中返回规则描述，未命中返回 null；只读取观察窗口内的样本。
 */
private fun detectSpam(uuid: String, text: String, now: Long): String? {
    val normalized = normalizeForRepeat(text)
    val chars = shortLength(normalized)
    synchronized(sampleLock) {
        val queue = chatSamples.getOrPut(uuid) { ArrayDeque() }
        queue.addLast(ChatSample(now, normalized))
        while (queue.isNotEmpty() && now - queue.first().at > observationMillis) queue.removeFirst()

        val recent = queue.count { now - it.at <= spamWindowMillis }
        if (recent >= spamCount.coerceAtLeast(1))
            return "刷屏（${spamWindowMillis / 1000}秒内 $recent 条消息）"

        val repeated = queue.count { it.text == normalized }
        if (repeated >= repeatCount.coerceAtLeast(1))
            return "连发相同文本（${repeated} 次）"

        if (chars <= shortTextMaxLength) {
            val shortRecent = queue.count {
                now - it.at <= shortTextWindowMillis && shortLength(it.text) <= shortTextMaxLength
            }
            if (shortRecent >= shortTextCount.coerceAtLeast(1))
                return "短文本连发（${shortTextWindowMillis / 1000}秒内 $shortRecent 条不超过 ${shortTextMaxLength} 字）"
        }
    }
    return null
}

/** 复用安全风控的 IP 封禁体系；封禁失败只记日志，不影响聊天链路。 */
private fun banAndLog(player: Player, uuid: String, reason: String) {
    val data = PlayerData[player]
    val ip = with(securityGuard) { playerIpForAdmin(player) }
    val minutes = banMinutes.coerceAtLeast(1)
    val bannedIp = runCatching {
        with(securityGuard) { manualBanIp(ip, minutes, reason, null, uuid, data.name) }
    }.onFailure {
        logger.warning("[游客速发言] 封禁IP时出现异常（玩家=${data.name} UUID=$uuid IP=$ip）：${it.message}")
    }.getOrNull()

    if (bannedIp == null) {
        logger.warning(
            "[游客速发言] 未执行IP封禁（玩家=${data.name} UUID=$uuid IP=$ip）：安全风控总开关关闭，或该IP属于本地/内网被忽略"
        )
    } else {
        logger.warning("[游客速发言] 已封禁IP $bannedIp ${minutes}分钟（玩家=${data.name} UUID=$uuid）：$reason")
    }
}

listen<EventType.PlayerJoin> {
    val uuid = it.player.uuid()
    joinedAt[uuid] = System.currentTimeMillis()
    forgetSamples(uuid)
}

listen<EventType.PlayerLeave> {
    val uuid = it.player.uuid()
    joinedAt.remove(uuid)
    handledUuids.remove(uuid)
    forgetSamples(uuid)
}

listen<EventType.ResetEvent> {
    joinedAt.clear()
    handledUuids.clear()
    synchronized(sampleLock) { chatSamples.clear() }
}

listenTo<OnChat>(Event.Priority.Intercept) {
    // 关闭时等价于未启用：不进入任何判定分支，也不产生 received/封禁副作用。
    if (!runtimeEnabled || !persistedStateLoaded) return@listenTo
    if (!isChatInput(text)) return@listenTo
    // 原生 admin 不受本规则限制，避免管理员未登录调试时把自己 IP 封掉。
    if (player.admin) return@listenTo

    val uuid = player.uuid()
    val data = PlayerData[player]
    val joined = joinedAt[uuid] ?: return@listenTo
    val now = System.currentTimeMillis()
    val elapsed = now - joined
    if (elapsed < 0 || elapsed > observationMillis) {
        forgetSamples(uuid)
        return@listenTo
    }

    // 规则一：游客在进服窗口内的任意发言 → 直接封禁（窗口默认 90 秒）。
    if (!data.authed && elapsed <= joinWindowMillis) {
        // 先置 received，保证窗口内的发言不会广播出去；封禁每次进服只尝试一次。
        received = true
        if (uuid in handledUuids) return@listenTo
        handledUuids += uuid
        banAndLog(player, uuid, "游客进服${windowSeconds()}秒内发言，判定为刷屏机器人：${describe(text)}")
        return@listenTo
    }

    // 规则二：观察窗口内刷屏/连发/短文本 → 直接封禁（游客与已登录玩家一视同仁）。
    if (uuid in handledUuids) return@listenTo
    val rule = detectSpam(uuid, text, now) ?: return@listenTo
    received = true
    handledUuids += uuid
    forgetSamples(uuid)
    banAndLog(
        player, uuid,
        "进服${observationSeconds()}秒内${rule}，判定为刷屏机器人：${describe(text)}"
    )
}

command("guestchatban", "管理指令：查看或开关游客进服速发言IP封禁") {
    usage = "[status|on|off|toggle]"
    aliases = listOf("游客速发言", "速发言封禁")
    requirePermission("wayzer.admin.security")
    body {
        fun statusText() = ("[cyan]游客进服速发言IP封禁\n" +
                "[white]状态：${if (runtimeEnabled) "[green]开启[]" else "[red]关闭[]"}\n" +
                "[white]游客判定窗口：[yellow]${windowSeconds()}秒[]；观察窗口：[yellow]${observationSeconds()}秒[]；命中封禁时长：[yellow]${banMinutes.coerceAtLeast(1)}分钟[]\n" +
                "[white]刷屏规则：[yellow]${spamWindowMillis / 1000}秒内 ${spamCount.coerceAtLeast(1)} 条[]；" +
                "连发规则：[yellow]相同文本 ${repeatCount.coerceAtLeast(1)} 次[]；" +
                "短文本规则：[yellow]${shortTextWindowMillis / 1000}秒内 ${shortTextCount.coerceAtLeast(1)} 条 ≤${shortTextMaxLength} 字[]\n" +
                "[white]计时中的在线玩家：[yellow]${joinedAt.size}[]；已命中：[yellow]${handledUuids.size}[]\n" +
                "[gray]判定所有非管理员玩家的普通聊天与 /t、/a 聊天指令；登录/注册/帮助等指令不参与。\n" +
                "[gray]封禁记录沿用安全风控体系，可在 /banips 查看、/unbanip 解除。").with()

        when (arg.firstOrNull()?.trim()?.lowercase()) {
            null, "", "status", "状态" -> reply(statusText())
            "on", "true", "1", "enable", "开启", "开" -> {
                setGuestChatBanEnabled(true, player?.name ?: "控制台")
                reply("[green]游客进服速发言IP封禁已开启（已持久化）。".with())
            }
            "off", "false", "0", "disable", "关闭", "关" -> {
                setGuestChatBanEnabled(false, player?.name ?: "控制台")
                reply("[yellow]游客进服速发言IP封禁已关闭（已持久化）：不再拦截或封禁任何聊天。".with())
            }
            "toggle", "切换" -> {
                val next = setGuestChatBanEnabled(!runtimeEnabled, player?.name ?: "控制台")
                reply((if (next) "[green]游客进服速发言IP封禁已开启（已持久化）。"
                else "[yellow]游客进服速发言IP封禁已关闭（已持久化）。").with())
            }
            else -> returnReply("[red]用法：/guestchatban [status|on|off|toggle]".with())
        }
    }
}

private suspend fun startGuestChatBanVote(starter: Player): Boolean {
    if (runtimeEnabled) {
        starter.sendMessage("[yellow]游客进服速发言IP封禁已经开启，无需投票。".with())
        return false
    }
    val event = VoteEvent(
        thisScript,
        starter,
        voteDesc = "开启游客进服速发言IP封禁".with(),
        extDesc = "[yellow]通过后，游客进服 ${windowSeconds()} 秒内发言、或观察窗口（${observationSeconds()} 秒）内刷屏/连发/短文本将被封禁 IP 并踢出同 IP 在线玩家。",
        canVote = { PlayerData[it].authed },
        // 该投票的封禁落在其他玩家身上：与仓库既有规则一致，禁止游客发起。
        guestForbidden = true,
    )
    if (!event.awaitResult()) return false
    setGuestChatBanEnabled(true, "投票")
    broadcast("[yellow]投票通过：游客进服速发言IP封禁已开启（已持久化）。".with())
    return true
}

listenTo<ScriptDisableEvent> {
    // 注销脚本时移除挂在全局 /vote 上的子命令，避免禁用后仍能触发投票。
    VoteEvent.VoteCommands.removeAll(script)
}

PermissionApi.registerDefault("wayzer.vote.guestChatBan")
