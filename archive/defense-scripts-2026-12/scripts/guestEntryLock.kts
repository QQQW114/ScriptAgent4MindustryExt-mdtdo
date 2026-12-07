@file:Depends("wayzer/vote", "投票服务")
@file:Depends("wayzer/mdtDatabase", "账号自动登录判定（游客口径）")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import cf.wayzer.scriptAgent.events.ScriptDisableEvent
import coreLibrary.lib.PermissionApi
import mindustry.gen.Groups
import mindustry.net.Packets.ConnectPacket
import wayzer.VoteEvent
import wayzer.lib.ConnectAsyncEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

name = "游客进服锁定（投票暂停游客进入）"

// 投票通过后在限定时间内拒绝未登录游客进入服务器，并立即踢出在线游客。
//
// 游客口径（与账号体系/安全风控一致）：
// - 在线：PlayerData[player].authed == false；
// - 连接握手：PlayerData.forAuth(packet).authed 为 false，且 MdtStorage.autoLoginByDevice
//   拿不到状态正常的账号，即“未登录且无法自动登录”，按游客拒绝。
//   已登录玩家、以及同一设备可自动登录的账号不受影响。
//
// 限制状态用脚本配置键持久化（lockUntilMillis，epoch 毫秒），不新建数据库表；
// 重启后未到期会继续生效，到期后握手判定自然放行，不需要定时清理任务。

private val LOCK_PERMISSION = "wayzer.admin.security"
private val MIN_LOCK_MINUTES = 1L
private val MAX_LOCK_MINUTES = 1440L
private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

// 握手热路径只读这个内存镜像，不读配置、不写日志以外的 IO。
@Volatile
private var runtimeLockUntil = 0L

// 持久化截止时间；onChange 在读取配置与每次 set 时同步内存镜像。
private val lockUntilKey = config.key(
    "lockUntilMillis",
    0L,
    "游客进服锁定截止时间(epoch毫秒)，0=未启用；由投票/管理指令写入，跨重启保留"
) { runtimeLockUntil = it }

private val lockMinutes by config.key(60L, "投票通过后锁定游客进服的时长(分钟)，范围 1~1440")

private fun now(): Long = System.currentTimeMillis()

private fun remainingMillis(): Long = (runtimeLockUntil - now()).coerceAtLeast(0L)

private fun remainingMinutes(): Long =
    ((remainingMillis() + 59_999L) / 60_000L).coerceAtLeast(1L)

private fun isLockActive(): Boolean = runtimeLockUntil > now()

private fun formatMillis(millis: Long): String =
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).format(TIME_FORMAT)

private fun lockKickText(): String =
    "[red]服务器已投票暂停游客进入。\n[yellow]本次限制剩余约 ${remainingMinutes()} 分钟。\n[gray]已绑定账号的玩家可在原设备自动登录后进入服务器。"

// 连接握手阶段判定“是不是游客”。
//
// 先看账号系统是否已经完成自动登录（accountAuth 也在同一个事件里写 PlayerData），
// 再兜底查一次设备自动登录记录，避免监听器顺序影响判定。
// 数据库异常时按放行处理：门控失败不能把正常玩家挡在门外。
private fun isGuestConnection(packet: ConnectPacket): Boolean {
    if (runCatching { PlayerData.forAuth(packet).authed }.getOrDefault(false)) return false
    return try {
        MdtStorage.autoLoginByDevice(packet.uuid, packet.usid)?.account?.status != "normal"
    } catch (e: Exception) {
        logger.warning("[游客进服锁] 自动登录判定失败，按放行处理：${e.message}")
        false
    }
}

// 原生管理员（server.properties/admin 列表）不参与游客锁定，避免锁定期内没有管理员能进服处置。
// 握手阶段用 uuid + usid 共同校验，避免仅伪造管理员 UUID 就绕过锁定。
private fun isNativeAdmin(packet: ConnectPacket): Boolean =
    runCatching { netServer.admins.isAdmin(packet.uuid, packet.usid) }.getOrDefault(false)

private fun kickOnlineGuests(): Int {
    val text = lockKickText()
    var kicked = 0
    // 先快照再踢，避免边遍历边修改实体组。
    Groups.player.toList().forEach { player ->
        if (player.admin) return@forEach
        if (runCatching { PlayerData[player].authed }.getOrDefault(true)) return@forEach
        kicked++
        runCatching { player.kick(text, 0) }
            .onFailure { logger.warning("[游客进服锁] 踢出游客失败（${player.plainName()}）：${it.message}") }
    }
    return kicked
}

private fun applyGuestEntryLock(minutes: Long, source: String) {
    val fixedMinutes = minutes.coerceIn(MIN_LOCK_MINUTES, MAX_LOCK_MINUTES)
    val until = now() + fixedMinutes * 60_000L
    runtimeLockUntil = until
    runCatching { lockUntilKey.set(until) }
        .onFailure { logger.warning("[游客进服锁] 截止时间持久化失败（内存限制仍生效）：${it.message}") }
    val kicked = kickOnlineGuests()
    logger.warning(
        "[游客进服锁] 已由 $source 启用 ${fixedMinutes} 分钟，截止 ${formatMillis(until)}，踢出在线游客 $kicked 人"
    )
    broadcast(
        ("[red]游客进服锁定已生效[gray]（${fixedMinutes}分钟，来源：${source}）：" +
                "期间未登录游客无法进入，在线游客已踢出（[yellow]${kicked}[gray] 人）。" +
                "已登录/可自动登录的玩家不受影响。").with()
    )
}

private fun clearGuestEntryLock(source: String) {
    if (!isLockActive()) return
    runtimeLockUntil = 0L
    runCatching { lockUntilKey.set(0L) }
        .onFailure { logger.warning("[游客进服锁] 清除持久化截止时间失败：${it.message}") }
    logger.info("[游客进服锁] 已由 $source 提前解除")
    broadcast("[green]游客进服锁定已解除（${source}）：未登录游客可以正常进入服务器。".with())
}

private fun statusText(): String {
    val active = isLockActive()
    val state = if (active) "[red]生效中[]" else "[green]未启用[]"
    val untilText = if (active) formatMillis(runtimeLockUntil) else "-"
    val leftText = if (active) "${remainingMinutes()} 分钟" else "-"
    return """
        |[cyan]游客进服锁定
        |[white]状态：$state
        |[white]截止时间：[yellow]$untilText[white]  剩余：[yellow]$leftText
        |[white]投票默认时长：[yellow]${lockMinutes.coerceIn(MIN_LOCK_MINUTES, MAX_LOCK_MINUTES)}分钟[white]  通过阈值：[yellow]90%
        |[gray]判定口径：连接握手时未登录且无法自动登录正常账号的连接会被拒绝；已登录或可自动登录的玩家不受影响。
        |[gray]投票通过会立即踢出当前在线游客；限制写入脚本配置、跨重启保留，到期自动失效。
        |[gray]管理员可用 /guestlock off 提前解除；本限制不是 IP 封禁，不写数据库。
    """.trimMargin()
}

private suspend fun startGuestEntryLockVote(starter: Player): Boolean {
    if (isLockActive()) {
        starter.sendMessage("[yellow]游客进服锁定已生效，剩余约 ${remainingMinutes()} 分钟，无需重复投票。".with())
        return false
    }
    val minutes = lockMinutes.coerceIn(MIN_LOCK_MINUTES, MAX_LOCK_MINUTES)
    val event = VoteEvent(
        thisScript,
        starter,
        voteDesc = "暂停游客进服(${minutes}分钟)".with(),
        extDesc = """
            |[cyan]玩法分类：[white]服务器秩序
            |[yellow]通过后 [white]${minutes} 分钟内[yellow]拒绝所有未登录游客进入服务器，并立即踢出在线游客。
            |[gray]已登录账号、可自动登录的玩家不受影响；限制到期自动解除，管理员可用 /guestlock off 提前解除。
            |[gray]本投票需要 90% 赞成（中立票不计入赞反）。
        """.trimMargin(),
        canVote = { PlayerData[it].authed },
        // 90% 用整数运算取上限，避免浮点误差把 9/10 算成 10/10。
        requireNum = { ((it * 9 + 9) / 10).coerceAtLeast(1) },
        guestForbidden = true,
    )
    if (!event.awaitResult()) return false
    applyGuestEntryLock(minutes, "投票")
    return true
}

private suspend fun startGuestEntryLockReleaseVote(starter: Player): Boolean {
    if (!isLockActive()) {
        starter.sendMessage("[yellow]当前没有生效中的游客进服锁定，无需投票解除。".with())
        return false
    }
    val event = VoteEvent(
        thisScript,
        starter,
        voteDesc = "解除游客进服锁定".with(),
        extDesc = """
            |[cyan]玩法分类：[white]服务器秩序
            |[yellow]通过后立即解除当前游客进服锁定，未登录游客可以重新进入服务器。
            |[gray]已登录玩家不受影响；本投票需要 70% 赞成（中立票不计入赞反）。
        """.trimMargin(),
        canVote = { PlayerData[it].authed },
        // 70% 用整数运算取上限：(7n + 9) / 10 = ceil(0.7n)。
        requireNum = { ((it * 7 + 9) / 10).coerceAtLeast(1) },
    )
    if (!event.awaitResult()) return false
    if (!isLockActive()) {
        broadcast("[yellow]游客进服锁定已自然到期，无需解除。".with())
        return true
    }
    clearGuestEntryLock("投票")
    return true
}

command("guestlock", "管理指令：查看/设置游客进服锁定") {
    usage = "[status|on [分钟]|off]"
    aliases = listOf("游客进服锁", "guestentrylock")
    requirePermission(LOCK_PERMISSION)
    body {
        when (arg.firstOrNull()?.trim()?.lowercase()) {
            null, "", "status", "状态" -> reply(statusText().with())

            "on", "enable", "开启", "启用" -> {
                val raw = arg.getOrNull(1)?.trim()
                if (raw != null && raw.toLongOrNull() == null) {
                    returnReply("[red]分钟数必须是整数（范围 1~1440），例如：/guestlock on 60".with())
                }
                val minutes = (raw?.toLongOrNull() ?: lockMinutes).coerceIn(MIN_LOCK_MINUTES, MAX_LOCK_MINUTES)
                applyGuestEntryLock(minutes, player?.plainName() ?: "控制台")
                reply("[green]已启用游客进服锁定 [yellow]${minutes}[green] 分钟。".with())
            }

            "off", "disable", "关闭", "解除" -> {
                if (!isLockActive()) returnReply("[yellow]当前没有生效中的游客进服锁定。".with())
                clearGuestEntryLock(player?.plainName() ?: "控制台")
            }

            else -> replyUsage()
        }
    }
}

onEnable {
    val script = this
    // 重载后先清理旧注册项，避免 /vote 列表出现重复子命令。
    VoteEvent.VoteCommands.removeAll(script)
    VoteEvent.VoteCommands += CommandInfo(script, "guestLock", "[red]暂停游客进服[gray]（90%同意）") {
        aliases = listOf("拒绝游客", "游客锁服", "锁游客")
        permission = "wayzer.vote.guestLock"
        body {
            // 该投票会限制其他玩家（所有未登录玩家）的进入：禁止游客发起。
            VoteEvent.guestVoteBlockReason(player!!)?.let { returnReply(it.with()) }
            startGuestEntryLockVote(player!!)
        }
    }
    // 只有原始锁定投票仍由本脚本注册时才注册解除投票，避免原功能被移除后留下孤立入口。
    if (VoteEvent.VoteCommands.getSub("guestLock")?.script === script) {
        VoteEvent.VoteCommands += CommandInfo(script, "guestLockOff", "[green]解除游客进服锁定[gray]（70%同意）") {
            aliases = listOf("解除游客锁服", "取消游客锁服", "解锁游客")
            permission = "wayzer.vote.guestLockOff"
            body {
                startGuestEntryLockReleaseVote(player!!)
            }
        }
    } else {
        logger.warning("[游客进服锁] 未找到原始 guestLock 投票，跳过 guestLockOff 注册")
    }
    val stateText = if (isLockActive())
        "生效中，剩余约 ${remainingMinutes()} 分钟（截止 ${formatMillis(runtimeLockUntil)}）"
    else "未启用"
    logger.info("[游客进服锁] 已加载：$stateText")
}

listenTo<ConnectAsyncEvent>(Event.Priority.Intercept) {
    if (!isLockActive()) return@listenTo
    if (isNativeAdmin(packet)) return@listenTo
    if (!isGuestConnection(packet)) return@listenTo
    logger.info("[游客进服锁] 拒绝游客连接：uuid=${packet.uuid}")
    reject("服务器已投票暂停游客进入，剩余约 ${remainingMinutes()} 分钟。已绑定账号的玩家请在同一设备自动登录后进入。")
}

// 投票通过瞬间正在连接、尚未进入 Groups 的游客，在这里兜底踢出。
listen<EventType.PlayerJoin> {
    if (!isLockActive()) return@listen
    val player = it.player
    if (player.admin) return@listen
    if (runCatching { PlayerData[player].authed }.getOrDefault(true)) return@listen
    runCatching { player.kick(lockKickText(), 0) }
        .onFailure { logger.warning("[游客进服锁] 进服兜底踢出失败（${player.plainName()}）：${it.message}") }
}

listenTo<ScriptDisableEvent> {
    VoteEvent.VoteCommands.removeAll(script)
}

PermissionApi.registerDefault("wayzer.vote.guestLock", "wayzer.vote.guestLockOff")
