@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/utilNextChat", "聊天与指令拦截")
@file:Depends("coreMindustry/menu", "菜单拦截守卫")
@file:Depends("wayzer/map/betterTeam", "游客强制观战")
@file:Depends("wayzer/vote", "投票拦截")
@file:Depends("wayzer/user/trustLevel", "管理权限校验")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreMindustry.IMenuOpenGuard
import coreMindustry.UtilNextChat.OnChat
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.VoteEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.TrustLevelChangedEvent
import wayzer.map.BetterTeam
import wayzer.user.TrustLevel
import java.util.concurrent.ConcurrentHashMap

name = "游客一键全封闭锁定"

// 一刀切防御开关：开启后未登录游客（!PlayerData[player].authed）被剥夺全部攻击面：
// 1) 无法游玩：强制切入观察者队伍（spectateTeam），登录成功后自动解除；
// 2) 无法发消息与指令刷屏：拦截公屏、/t、/a、/r 与所有非白名单指令（含 /register）；
// 3) 无法打开登录以外的任何菜单/输入框（MenuBuilder / MenuV2 / MenuV4 / UtilTextInput 全覆盖）；
// 4) 无法发起或参与任何服务器投票（含自救投票）。
// 仅 3++ 协管 / 4 级管理 / 原生 admin / 控制台可一键开关，状态持久化至 MdtSettings。

private val SETTING_KEY = "security.guestLockdown.enabled"
private val MENU_GUARD_ID = "wayzer.security.guestLockdown"
private val VOTE_DENY_ID = "wayzer.security.guestLockdown.vote"
private val VOTE_START_ID = "wayzer.security.guestLockdown.start"
private val TIP_INTERVAL_MILLIS = 15_000L

private val allowedCommands = setOf("login", "登录", "account", "账号")

private val teams = contextScript<BetterTeam>()
private val trustLevel = contextScript<TrustLevel>()

private val stateLock = Any()
private var stateVersion = 0L
private val lockedSpectatorUuids = mutableSetOf<String>()
private val lastTipAt = ConcurrentHashMap<String, Long>()

private fun isGuest(player: Player): Boolean =
    runCatching { !PlayerData[player].authed }.getOrDefault(true)

private fun canManageLockdown(operator: Player?): Boolean {
    if (operator == null) return true
    return with(trustLevel) { isTrustAdmin(operator) || isPluginAdmin(operator) }
}

private fun commandNameOf(text: String): String? {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("/")) return null
    return trimmed.removePrefix("/")
        .substringBefore(" ")
        .substringBefore("\t")
        .lowercase()
}

private fun lockdownNotice(): String =
    "[yellow]服务器已开启游客锁定：未登录玩家暂无法游玩、发言、投票、注册或使用其他菜单，请先使用 [gold]/login[] 登录已有账号。"

private fun shouldSendTip(player: Player, force: Boolean = false): Boolean {
    val now = System.currentTimeMillis()
    val uuid = player.uuid()
    val prev = lastTipAt[uuid] ?: 0L
    if (!force && now - prev < TIP_INTERVAL_MILLIS) return false
    lastTipAt[uuid] = now
    return true
}

private fun tipGuest(player: Player, force: Boolean = false) {
    if (shouldSendTip(player, force)) {
        player.sendMessage(lockdownNotice())
    }
}

private fun forceGuestToSpectate(player: Player, forceTip: Boolean = false) {
    if (!MdtStorage.guestLockdownEnabled || !isGuest(player)) return
    synchronized(stateLock) { lockedSpectatorUuids += player.uuid() }
    if (player.team() != teams.spectateTeam) {
        teams.changeTeam(player, teams.spectateTeam)
    }
    tipGuest(player, force = forceTip)
}

private fun lockOnlineGuests() {
    Groups.player.forEach { p ->
        if (isGuest(p)) forceGuestToSpectate(p, forceTip = true)
    }
}

private fun releaseLockedGuests(reason: String, includeAllGuests: Boolean = false): Int {
    val tracked = synchronized(stateLock) {
        val copy = lockedSpectatorUuids.toSet()
        lockedSpectatorUuids.clear()
        copy
    }
    var released = 0
    Groups.player.forEach { p ->
        if (!isGuest(p)) return@forEach
        if (!includeAllGuests && p.uuid() !in tracked) return@forEach
        if (p.team() == teams.spectateTeam) {
            teams.changeTeam(p)
            p.sendMessage("[green]$reason，你已恢复正常游玩权限。")
            released++
        }
    }
    return released
}

private fun releaseAuthedPlayerIfTracked(player: Player) {
    if (isGuest(player)) return
    val tracked = synchronized(stateLock) { lockedSpectatorUuids.remove(player.uuid()) }
    if (tracked && player.team() == teams.spectateTeam) {
        teams.changeTeam(player)
        player.sendMessage("[green]你已登录账号，游客锁定限制已自动解除。")
    }
}

private fun persistEnabledAsync(enabled: Boolean) {
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(SETTING_KEY, if (enabled) "true" else "false") }
            .onFailure { logger.warning("[游客锁定] 持久化开关失败: ${it.message}") }
    }
}

private fun loadPersistedStateAsync() {
    val version = synchronized(stateLock) { stateVersion }
    launch(Dispatchers.IO) {
        var loaded: Boolean? = null
        repeat(15) { attempt ->
            val raw = runCatching { MdtStorage.getSetting(SETTING_KEY) }.getOrNull()
            if (raw != null || attempt >= 2) {
                loaded = raw.equals("true", ignoreCase = true)
                return@repeat
            }
            delay(1_000L)
        }
        val effective = loaded ?: return@launch
        val apply = synchronized(stateLock) {
            if (stateVersion != version) return@synchronized false
            MdtStorage.guestLockdownEnabled = effective
            true
        }
        if (apply && effective) {
            launch(Dispatchers.game) { lockOnlineGuests() }
            logger.warning("[游客锁定] 启动加载：游客锁定处于开启状态")
        }
    }
}

fun isGuestLockdownEnabled(): Boolean = MdtStorage.guestLockdownEnabled

fun setGuestLockdownEnabled(enabled: Boolean, operatorName: String? = null): Boolean {
    synchronized(stateLock) {
        stateVersion += 1
        MdtStorage.guestLockdownEnabled = enabled
    }
    persistEnabledAsync(enabled)
    val actor = operatorName?.takeIf { it.isNotBlank() } ?: "控制台"
    if (enabled) {
        logger.warning("[游客锁定] 已开启（操作者=$actor）")
        lockOnlineGuests()
    } else {
        logger.info("[游客锁定] 已关闭（操作者=$actor）")
        releaseLockedGuests("管理员已关闭游客锁定", includeAllGuests = true)
    }
    return enabled
}

onEnable {
    loadPersistedStateAsync()
    IMenuOpenGuard.registerGuard(MENU_GUARD_ID, object : IMenuOpenGuard {
        override fun menuBlockReason(player: Player, title: String, msg: String, followup: Boolean): String? {
            if (!MdtStorage.guestLockdownEnabled) return null
            if (!isGuest(player)) {
                launch(Dispatchers.game) { releaseAuthedPlayerIfTracked(player) }
                return null
            }
            return if (shouldSendTip(player)) lockdownNotice() else ""
        }
    })
    VoteEvent.registerDenyVotePredicate(VOTE_DENY_ID) { player ->
        MdtStorage.guestLockdownEnabled && isGuest(player)
    }
    VoteEvent.registerStartBlocker(VOTE_START_ID) { player ->
        if (MdtStorage.guestLockdownEnabled && isGuest(player)) {
            "[red]服务器已开启游客锁定，未登录玩家不能发起或参与投票，请先使用 [gold]/login[] 登录。"
        } else null
    }
}

onDisable {
    IMenuOpenGuard.unregisterGuard(MENU_GUARD_ID)
    VoteEvent.unregisterDenyVotePredicate(VOTE_DENY_ID)
    VoteEvent.unregisterStartBlocker(VOTE_START_ID)
    MdtStorage.guestLockdownEnabled = false
}

listenTo<BetterTeam.AssignTeamEvent>(Event.Priority.Intercept) {
    if (!MdtStorage.guestLockdownEnabled) return@listenTo
    if (!isGuest(player)) return@listenTo
    team = teams.spectateTeam
    synchronized(stateLock) { lockedSpectatorUuids += player.uuid() }
    tipGuest(player)
}

listen<EventType.PlayerJoin> { event ->
    val p = event.player
    if (!MdtStorage.guestLockdownEnabled || !isGuest(p)) return@listen
    launch(Dispatchers.game) {
        if (Groups.player.contains(p)) forceGuestToSpectate(p, forceTip = true)
    }
}

listenTo<OnChat>(Event.Priority.Intercept) {
    if (!MdtStorage.guestLockdownEnabled) return@listenTo
    if (!isGuest(player)) {
        launch(Dispatchers.game) { releaseAuthedPlayerIfTracked(player) }
        return@listenTo
    }
    val cmd = commandNameOf(text)
    if (cmd != null && cmd in allowedCommands) return@listenTo
    received = true
    launch(Dispatchers.game) {
        if (!Groups.player.contains(player)) return@launch
        if (player.team() != teams.spectateTeam) forceGuestToSpectate(player, forceTip = true)
        else tipGuest(player)
    }
}

listenTo<TrustLevelChangedEvent> {
    val p = Groups.player.find { PlayerData[it].id == uid } ?: return@listenTo
    releaseAuthedPlayerIfTracked(p)
}

listen<EventType.PlayerLeave> { event ->
    val uuid = event.player.uuid()
    lastTipAt.remove(uuid)
    synchronized(stateLock) { lockedSpectatorUuids.remove(uuid) }
}

listen<EventType.ResetEvent> {
    lastTipAt.clear()
    synchronized(stateLock) { lockedSpectatorUuids.clear() }
}

command("guestlock", "管理指令：一键开启/关闭游客全封闭锁定（禁止游玩/发言/注册/投票/非登录菜单）") {
    usage = "[on|off|status]"
    aliases = listOf("游客锁定", "游客封锁", "guestlockdown")
    permission = "wayzer.admin.security"
    body {
        if (!canManageLockdown(player)) {
            returnReply("[red]权限不足：仅 3++ 协管、4 级管理或控制台可操作游客锁定。".with())
        }
        val op = arg.getOrNull(0)?.lowercase() ?: "status"
        when (op) {
            "status", "状态" -> {
                val active = isGuestLockdownEnabled()
                val spectated = synchronized(stateLock) { lockedSpectatorUuids.size }
                reply(
                    ("""
                        |[cyan]游客一键全封闭锁定：${if (active) "[red]已开启" else "[green]已关闭"}
                        |[white]锁定中观战游客：[yellow]$spectated
                        |[gray]开启后未登录游客将被强制观战，禁止发言、注册、投票及登录外的一切菜单，仅保留 /login 与 /account 登录入口。
                    """.trimMargin()).with()
                )
            }
            "on", "true", "1", "enable", "开启", "启用" -> {
                setGuestLockdownEnabled(true, player?.plainName())
                reply("[green]已开启游客一键全封闭锁定：未登录游客现仅允许 /login 登录。".with())
            }
            "off", "false", "0", "disable", "关闭", "停用" -> {
                setGuestLockdownEnabled(false, player?.plainName())
                reply("[green]已关闭游客一键全封闭锁定，已释放受限游客。".with())
            }
            else -> replyUsage()
        }
    }
}
