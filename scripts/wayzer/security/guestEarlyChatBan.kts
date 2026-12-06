@file:Depends("coreMindustry/utilNextChat", "聊天/指令输入拦截")
@file:Depends("wayzer/security/securityGuard", "IP封禁记录与入服拦截")
@file:Depends("wayzer/vote", "投票开关")
@file:Depends("wayzer/mdtDatabase", "持久化开关状态")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import cf.wayzer.scriptAgent.events.ScriptDisableEvent
import coreLibrary.lib.PermissionApi
import coreMindustry.MenuBuilder
import coreMindustry.UtilNextChat.OnChat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import wayzer.VoteEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import mindustry.gen.Groups
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
 *   · 规则一：游客在 joinWindowMillis（默认 90 秒，可用 /guestchatban window 在 1~180 秒内调整）内任一条发言即命中；
 *   · 规则二：游客在监控期之后、总监控时长（固定 300 秒 = 5 分钟）之内，
 *     短时间连发（默认 2 秒内超过 2 条）或单条发言过长（默认超过 10 字）即封禁。
 *
 * 封禁复用 securityGuard 的 IP 封禁体系（落盘 security.ipBan.*，
 * 可在 /banips 查看、/unbanip 解除），因此本脚本不维护自己的封禁表。
 */
private val securityGuard = contextScript<SecurityGuard>()

private val enabled by config.key(true, "是否启用游客进服速发言IP封禁（数据库无持久化开关时作为默认值）")
private val joinWindowKey = config.key(
    "joinWindowMillis", 90_000L,
    "游客进服后多少毫秒内发言即判定为刷屏机器人(ms)；可用 /guestchatban window 在 1~180 秒内调整"
) {}
private val joinWindowMillis get() = joinWindowKey.get().coerceIn(1_000L, 180_000L)
private val banMinutes by config.key(1440L, "命中后IP封禁时长(分钟)，不足1分钟按1分钟处理")

/** 游客发言总监控时长：固定 5 分钟，不提供配置项，也没有任何指令入口可以修改。 */
private val OBSERVATION_MILLIS = 300_000L
private val spamWindowMillis by config.key(2_000L, "游客连发判定：统计时间窗(ms)")
private val spamCount by config.key(3, "游客连发判定：时间窗内消息条数达到该值即封禁（默认超过2条）")
private val maxChars by config.key(10, "游客发言长度判定：单条超过该字数即封禁（观察窗口内、监控期之后生效）")
private val humanCheckEnabled by config.key(true, "游客进服后是否弹窗真人验证（关闭后不弹窗）")
private val humanCheckDelayMillis by config.key(30_000L, "游客进服多少毫秒后弹窗真人验证(ms)")
private val humanCheckTimeoutMillis by config.key(20_000L, "弹窗后等待点击确认的时长(ms)，超时按人机踢出")
private val humanCheckTitle by config.key("[gold]真人验证", "真人验证弹窗标题")
private val humanCheckMessage by config.key(
    "[cyan]检测到你是未登录游客。\n[white]如果你是真人，请点击下方按钮完成验证；\n[yellow]{seconds} 秒内未确认将判定为人机/脚本并断开连接。",
    "真人验证弹窗正文（支持 {seconds} 超时秒数占位符）"
)
private val humanCheckKickText by config.key(
    "[red]未在规定时间内完成真人验证，判定为人机/脚本，已断开连接。",
    "真人验证超时踢出提示"
)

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

/** 真人验证的待办任务；按 uuid 跟踪，离开/换图/关闭脚本时取消。 */
private val humanCheckJobs = ConcurrentHashMap<String, Job>()
private val humanCheckKicked = AtomicInteger()

private fun cancelAllHumanChecks() {
    humanCheckJobs.values.forEach { it.cancel() }
    humanCheckJobs.clear()
}

/** 游客进服弹窗：延迟后弹出“我是真人”，超时未确认即踢出。 */
private fun scheduleHumanCheck(player: Player) {
    val uuid = player.uuid()
    humanCheckJobs.remove(uuid)?.cancel()
    val job = launch(Dispatchers.game) {
        delay(humanCheckDelayMillis.coerceAtLeast(0))
        if (!Groups.player.contains(player)) return@launch
        if (!runtimeEnabled || !humanCheckEnabled) return@launch
        if (PlayerData[player].authed || player.admin) return@launch
        val confirmed = runCatching {
            MenuBuilder<Boolean>(humanCheckTitle) {
                msg = humanCheckMessage.with(
                    "seconds" to (humanCheckTimeoutMillis / 1000).coerceAtLeast(1),
                    "player" to player,
                ).toPlayer(player)
                option("[green]我是真人") { true }
                option("[red]关闭") { false }
            }.sendTo(player, humanCheckTimeoutMillis.coerceAtLeast(1000).toInt())
        }.onFailure {
            logger.warning("[游客速发言] 真人验证弹窗异常（玩家=${PlayerData[player].name} UUID=$uuid）：${it.message}")
        }.getOrNull()
        if (confirmed != true && Groups.player.contains(player)) {
            humanCheckKicked.incrementAndGet()
            logger.warning("[游客速发言] 真人验证未通过，踢出玩家=${PlayerData[player].name} UUID=$uuid")
            player.kick(humanCheckKickText.with("player" to player).toPlayer(player), 0)
        }
    }
    humanCheckJobs[uuid] = job
    job.invokeOnCompletion { humanCheckJobs.remove(uuid, job) }
}

/** 观察窗口内的聊天样本：只保留归一化文本与时间，离开/换图/命中封禁后清理。 */
private data class ChatSample(val at: Long)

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

private fun observationSeconds(): Long = (OBSERVATION_MILLIS / 1000).coerceAtLeast(1)

private fun shortLength(text: String): Int =
    text.trim().replace(Regex("\\s+"), "").length

private fun forgetSamples(uuid: String) {
    synchronized(sampleLock) { chatSamples.remove(uuid) }
}

/**
 * 观察窗口内（游客监控期之后）的判定：短时间连续发言、单条发言过长。
 * 命中返回规则描述，未命中返回 null；样本只保留最近 [spamWindowMillis] 条。
 */
private fun detectGuestAbuse(uuid: String, text: String, now: Long): String? {
    val chars = shortLength(text)
    synchronized(sampleLock) {
        val queue = chatSamples.getOrPut(uuid) { ArrayDeque() }
        queue.addLast(ChatSample(now))
        while (queue.isNotEmpty() && now - queue.first().at > spamWindowMillis) queue.removeFirst()
        if (queue.size >= spamCount.coerceAtLeast(2))
            return "连续发送（${spamWindowMillis / 1000}秒内 ${queue.size} 条消息）"
    }
    if (chars > maxChars.coerceAtLeast(1))
        return "发言过长（${chars} 字，超过 ${maxChars} 字）"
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
    val player = it.player
    val uuid = player.uuid()
    joinedAt[uuid] = System.currentTimeMillis()
    forgetSamples(uuid)
    if (runtimeEnabled && humanCheckEnabled && !PlayerData[player].authed && !player.admin)
        scheduleHumanCheck(player)
}

listen<EventType.PlayerLeave> {
    val uuid = it.player.uuid()
    joinedAt.remove(uuid)
    handledUuids.remove(uuid)
    forgetSamples(uuid)
    humanCheckJobs.remove(uuid)?.cancel()
}

listen<EventType.ResetEvent> {
    joinedAt.clear()
    handledUuids.clear()
    cancelAllHumanChecks()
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
    if (elapsed < 0 || elapsed > OBSERVATION_MILLIS) {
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

    // 规则二：仅游客。监控期（默认 90 秒，可调）之后、总监控时长（固定 300 秒）之内，
    // 短时间连发或单条发言过长 → 直接封禁。
    if (data.authed) return@listenTo
    if (uuid in handledUuids) return@listenTo
    val rule = detectGuestAbuse(uuid, text, now) ?: return@listenTo
    received = true
    handledUuids += uuid
    forgetSamples(uuid)
    banAndLog(
        player, uuid,
        "进服${observationSeconds()}秒内${rule}，判定为刷屏机器人：${describe(text)}"
    )
}

/** 指令/菜单共用的成功回显：新值 + 当前生效范围。 */
private fun windowAppliedText(seconds: Long): String =
    "[green]游客监控时间已设为 [yellow]${seconds}秒[]（立即生效）。\n" +
            "[gray]生效范围：游客进服后 [yellow]1~${seconds}秒[] 内发言即封禁；" +
            "总监控时长固定 [yellow]${observationSeconds()}秒[]（5 分钟），不受该设置影响。"

/** 不带参数时弹出的预设选择菜单：预设值直接生效，其余秒数仍走指令。 */
private suspend fun pickJoinWindow(player: Player) {
    val current = windowSeconds()
    val picked = MenuBuilder<String>("游客发言监控时间") {
        msg = ("[white]当前监控时间：[yellow]${current}秒[]\n" +
                "[gray]选择预设值立即生效；其他任意整数秒（1~180）请聊天输入 [white]/guestchatban window <秒>[]。").with().toPlayer(player)
        listOf(30L, 60L, 90L, 120L, 150L, 180L).forEach { s ->
            option(if (s == current) "[green]${s}秒（当前）[]" else "${s}秒") { s.toString() }
        }
    }.sendTo(player, 60_000)?.toLongOrNull() ?: return
    joinWindowKey.set(picked * 1000L)
    logger.info("[游客速发言] 监控时间已由 ${player.name} 通过菜单调整为 ${picked} 秒")
    player.sendMessage(windowAppliedText(picked).with().toPlayer(player))
}

command("guestchatban", "管理指令：查看或开关游客进服速发言IP封禁") {
    usage = "[status|on|off|toggle|window <秒>]"
    aliases = listOf("游客速发言", "速发言封禁")
    requirePermission("wayzer.admin.security")
    body {
        fun statusText() = ("[cyan]游客进服速发言IP封禁\n" +
                "[white]状态：${if (runtimeEnabled) "[green]开启[]" else "[red]关闭[]"}\n" +
                "[white]游客监控时间：[yellow]${windowSeconds()}秒[]（/guestchatban window <1~180> 调整，改完立即生效）\n" +
                "[white]总监控时长：[yellow]${observationSeconds()}秒[]（固定，不可修改）；命中封禁时长：[yellow]${banMinutes.coerceAtLeast(1)}分钟[]\n" +
                "[white]连发规则：[yellow]${spamWindowMillis / 1000}秒内超过 ${spamCount.coerceAtLeast(2) - 1} 条[]；" +
                "长文本规则：[yellow]单条超过 ${maxChars} 字[]\n" +
                "真人验证：[yellow]${if (humanCheckEnabled) "开启（进服 ${humanCheckDelayMillis / 1000} 秒后弹窗，${humanCheckTimeoutMillis / 1000} 秒未确认踢出，本次已踢 ${humanCheckKicked.get()} 人）" else "关闭"}[]\n" +
                "[white]计时中的在线玩家：[yellow]${joinedAt.size}[]；已命中：[yellow]${handledUuids.size}[]\n" +
                "[gray]只判定游客（未登录/未自动登录）的普通聊天与 /t、/a 聊天指令；登录/注册/帮助等指令不参与。\n" +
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
            "window", "time", "监控时间", "窗口" -> {
                val raw = arg.getOrNull(1)?.trim()
                if (raw.isNullOrEmpty()) {
                    if (player == null) returnReply("[red]用法：/guestchatban window <秒>（整数秒，范围 1~180）".with())
                    pickJoinWindow(player!!)
                    return@body
                }
                val seconds = raw.toLongOrNull()
                    ?: returnReply("[red]监控时间必须是整数秒（范围 1~180，上限 180s），例如：/guestchatban window 60".with())
                if (seconds < 1L || seconds > 180L)
                    returnReply("[red]监控时间需在 1~180 秒之间（上限 180s，填 180 允许），当前值未改动。".with())
                joinWindowKey.set(seconds * 1000L)
                logger.info("[游客速发言] 监控时间已由 ${player?.name ?: "控制台"} 调整为 ${seconds} 秒")
                reply(windowAppliedText(seconds).with())
            }
            else -> returnReply("[red]用法：/guestchatban [status|on|off|toggle|window <秒>]".with())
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
        extDesc = "[yellow]通过后，游客进服 ${windowSeconds()} 秒内发言即封禁；${windowSeconds()}~${observationSeconds()} 秒内连续发送（${spamWindowMillis / 1000} 秒内超过 ${spamCount.coerceAtLeast(2) - 1} 条）或单条超过 ${maxChars} 字也将封禁 IP 并踢出同 IP 在线玩家。",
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
    cancelAllHumanChecks()
}

PermissionApi.registerDefault("wayzer.vote.guestChatBan")
