@file:Depends("wayzer/maps", "地图管理")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/cmds/unitSelector", "目标选择器")

package wayzer.map

import arc.Events
import coreLibrary.lib.CommandContext
import coreLibrary.lib.Commands
import coreMindustry.lib.SelectorSyntax
import coreMindustry.lib.SelectorSyntaxException
import mindustry.core.NetServer
import mindustry.game.Gamemode
import mindustry.game.Team
import mindustry.world.blocks.storage.CoreBlock
import mindustry.world.blocks.storage.CoreBlock.CoreBuild
import wayzer.MapLoadFinishedEvent
import wayzer.MapManager
import wayzer.cmds.findTeamBySelector
import wayzer.cmds.playerSelectorHelpText
import wayzer.cmds.resolvePlayerSelection
import wayzer.user.TrustLevel

name = "更好的队伍"

data class AssignTeamEvent(val player: Player, val group: Iterable<Player>, val oldTeam: Team?) : Event,
    Event.Cancellable {
    var team: Team? = oldTeam
        set(value) {
            field = value
            cancelled = true
        }
    override var cancelled: Boolean = false
    override val handler: Event.Handler get() = Companion

    companion object : Event.Handler()
}

val spectateTeam = Team.all[255]!!
private fun isPvpLike(): Boolean = state.rules.pvp || MapManager.current.mode == Gamemode.pvp

private fun inlineTagValue(name: String, description: String?): String? {
    val withAt = Regex.escape(name)
    val withoutAt = Regex.escape(name.removePrefix("@"))
    val regex = Regex("""\[(?:$withAt|$withoutAt)(?:=([^\]]*))?]""", RegexOption.IGNORE_CASE)
    val match = regex.find(description.orEmpty()) ?: return null
    return match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "true"
}

private fun mapTagValue(name: String): String? {
    inlineTagValue(name, runCatching { state.map.description() }.getOrNull())?.let { return it }
    inlineTagValue(name, MapManager.current.description)?.let { return it }
    val aliases = listOf(name, name.removePrefix("@")).distinct()
    aliases.forEach { key ->
        state.rules.tags.get(key)?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return null
}

private fun parseTeamToken(token: String): Team? = findTeamBySelector(token)

private fun parseBannedTeams(): Set<Team> =
    mapTagValue("@banTeam")
        ?.split(Regex("""[,\s;，、]+"""))
        .orEmpty()
        .mapNotNull(::parseTeamToken)
        .toSet()

val allTeam: Set<Team>
    get() {
        if (!isPvpLike()) return setOf(state.rules.defaultTeam)
        return state.teams.getActive().mapTo(mutableSetOf()) { it.team }.apply {
            remove(Team.derelict)
            removeIf { !it.data().hasCore() }
            removeAll(bannedTeam)
        }
    }

var bannedTeam = emptySet<Team>()

private fun manualTeamOptions(): Set<Team> =
    state.teams.getActive().mapTo(mutableSetOf()) { it.team }.apply {
        remove(Team.derelict)
    }.takeIf { it.isNotEmpty() } ?: setOf(state.rules.defaultTeam)

onEnable {
    val backup = netServer.assigner
    netServer.assigner = NetServer.TeamAssigner { p, g ->
        randomTeam(p, g)
    }
    onDisable { netServer.assigner = backup }
    updateBannedTeam(true)
}
listen<EventType.WorldLoadEvent> { updateBannedTeam(true) }
// MapLoadFinishedEvent 是 SA 自定义事件（wayzer/maps.manager.kt），必须用 listenTo；listen 只挂 arc 原生事件总线。
listenTo<MapLoadFinishedEvent> { updateBannedTeam(true) }

val savedTeams = mutableMapOf<String, Team>()
private val trustLevel = contextScript<TrustLevel>()

private fun hasTeamCommandTrust(player: Player?): Boolean {
    if (player == null) return true
    return with(trustLevel) { hasTrustLevel(player, "3++") }
}

private fun hasPvpTeamCommandTrust(player: Player?): Boolean {
    if (player == null) return true
    return with(trustLevel) { hasTrustLevel(player, "3+") }
}

private val teamCommandAccess = object : Commands.Hidden {
    override suspend fun CommandContext.visible(): Boolean {
        val p = player ?: return true
        return hasPermission("wayzer.ext.team.change") || hasTeamCommandTrust(p)
    }
}

private val pvpTeamCommandAccess = object : Commands.Hidden {
    override suspend fun CommandContext.visible(): Boolean {
        val p = player ?: return true
        return hasPermission("wayzer.ext.team.change") || hasPvpTeamCommandTrust(p)
    }
}

listen<EventType.ResetEvent> {
    bannedTeam = emptySet()
    savedTeams.clear()
}
listen<EventType.PlayerLeave> { savedTeams[it.player.uuid()] = it.player.team() }

//custom gameover
listen<EventType.BlockDestroyEvent> { e ->
    if (state.gameOver || !state.rules.pvp) return@listen
    if (e.tile.block() is CoreBlock)
        launch(Dispatchers.gamePost) {
            if (state.gameOver) return@launch
            allTeam.singleOrNull()?.let {
                state.gameOver = true
                Events.fire(EventType.GameOverEvent(it))
            }
        }
}
//fix 诈尸问题
listen<EventType.CoreChangeEvent> { e ->
    val team = e.core.team
    launch(Dispatchers.gamePost) {
        if (!team.active())
            Groups.build.filterIsInstance<CoreBuild>().forEach {
                if (it.lastDamage == team) it.lastDamage = Team.derelict
            }
    }
}

fun updateBannedTeam(force: Boolean = false) {
    if (force || bannedTeam.isEmpty())
        bannedTeam = parseBannedTeams()
    Groups.player.filter { it.team() in bannedTeam }.forEach {
        changeTeam(it)
        it.sendMessage("[yellow]因为原队伍被禁用,你已自动切换队伍".with(), MsgType.InfoMessage)
    }
}

/**
 * 主线程可以直接阻塞执行（`safeBlocking`）；其它线程调 `safeBlocking` 会立刻抛
 * `IllegalStateException: safeBlocking only for mainThread` —— 生产日志里 4 次
 * `randomTeam` 异常就是这么来的（玩家进服是在后台协程里分队的）。
 * 这里在非主线程时改用 runBlocking + 一次 game 线程派发；检测在 safeBlocking 的最前面（不会重复派发事件），
 * 所以只有"线程不对"这一种错误会被兜住，其它异常照旧抛出。
 */
private fun <T> onGameThreadBlocking(block: suspend () -> T): T {
    try {
        return Dispatchers.game.safeBlocking(block)
    } catch (error: IllegalStateException) {
        if (!error.message.orEmpty().contains("safeBlocking only for mainThread")) throw error
    }
    // 非主线程：阻塞等一次 game 线程派发（此时不会和主线程互相等待）
    return runBlocking<T> { withContext(Dispatchers.game) { block() } }
}

fun randomTeam(player: Player, group: Iterable<Player> = Groups.player): Team {
    val allTeam = allTeam
    // 只在“玩家离线后重连”时尝试恢复原队伍。
    // 旧实现还会沿用 player.team()，这在PVP图加载/玩家新加入时很容易把所有人都留在默认队伍
    // （例如上一局全在 sharded，新PVP图也有 sharded 核心），导致看起来没有正常分队。
    val bak = savedTeams.remove(player.uuid())?.takeIf { it in allTeam }
    val fromEvent = onGameThreadBlocking { AssignTeamEvent(player, group, bak).emitAsync() }.team
    if (fromEvent != null) return fromEvent
    if (!isPvpLike()) return state.rules.defaultTeam
    return allTeam.shuffled()
        .minByOrNull { group.count { p -> p.team() == it && player != p } }
        ?: state.rules.defaultTeam
}

fun changeTeam(p: Player, team: Team = randomTeam(p)) {
    p.clearUnit()
    p.team(team)
}

export(::changeTeam)
command("team", "队伍管理：切换队伍") {
    usage = "[队伍ID/名字,不填列出] [目标玩家/选择器,默认自己；指定他人需管理员权限]"
    attr(teamCommandAccess)
    body {
        val rawInput = arg.joinToString(" ").trim()
        val tokens = try {
            if (rawInput.isEmpty()) emptyList() else SelectorSyntax.tokenize(rawInput)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "语法错误")))
        }
        val teamToken = tokens.getOrNull(0)
        val team = teamToken?.let(::parseTeamToken) ?: run {
            val teams = manualTeamOptions().map { t -> "{id}({team.colorizeName}[])".with("id" to t.id, "team" to t) }
            if (teamToken != null) {
                returnReply("[red]未知队伍：[white]{token}[red]。[yellow]可用队伍: []{list}".with("token" to teamToken, "list" to teams))
            }
            returnReply("[yellow]可用队伍: []{list}".with("list" to teams))
        }
        val targetTokens = tokens.drop(1)
        if (targetTokens.isEmpty()) {
            val target = player ?: returnReply("[red]控制台请指定目标玩家或选择器，例如 /team 2 @a[team=1]".with())
            val oldTeam = target.team()
            changeTeam(target, team)
            broadcast(
                "[yellow]{player.name}[green] 将自己的队伍从 {oldTeam.colorizeName}[green] 调整为 {team.colorizeName}[green]。".with(
                    "player" to target,
                    "oldTeam" to oldTeam,
                    "team" to team,
                )
            )
            return@body
        }

        if (!hasPermission("wayzer.ext.team.change")) {
            returnReply("[red]只有管理员可以修改他人队伍。3++级玩家可直接使用 /team <队伍ID> 切换自己；3+级玩家可使用 /pvpteam 在PVP地图切换自己。".with())
        }
        val targetInput = when {
            targetTokens.size == 1 -> targetTokens[0]
            !SelectorSyntax.isSelectorToken(targetTokens[0]) && targetTokens.none { SelectorSyntax.isSelectorToken(it) } ->
                targetTokens.joinToString(" ")
            else -> returnReply("[red]参数过多：多余参数 [white]{extra}[red]（含空格的条件请放在 [...] 或引号内）".with("extra" to targetTokens.drop(1).joinToString(" ")))
        }
        val selection = try {
            resolvePlayerSelection(targetInput, player, allowMultiple = true, allowFuzzyPlayer = true)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "选择器错误")))
        } ?: returnReply("[red]找不到玩家：[white]{target}[red]。可用三位ID/#游戏ID/UUID/名字或选择器。\n[gray]选择器：{help}".with("target" to targetInput, "help" to playerSelectorHelpText()))

        if (selection.players.isEmpty()) {
            returnReply("[yellow]目标 [white]{label}[yellow] 当前没有匹配的在线玩家。".with("label" to selection.label))
        }
        val changes = selection.players.map { target ->
            val oldTeam = target.team()
            changeTeam(target, team)
            target to oldTeam
        }
        if (changes.size == 1) {
            val (target, oldTeam) = changes[0]
            broadcast(
                "[green]管理员更改了{player.name}[green]的队伍：{oldTeam.colorizeName}[green] -> {team.colorizeName}".with(
                    "player" to target,
                    "oldTeam" to oldTeam,
                    "team" to team,
                )
            )
            if (player == null) {
                reply("[green]已更改 {name} 的队伍：{old} -> {new}".with("name" to target.plainName(), "old" to oldTeam.name, "new" to team.name))
            }
        } else {
            broadcast(
                "[green]管理员将 [white]{label}[green]（共 [gold]{count}[green] 名玩家）的队伍调整为 {team.colorizeName}".with(
                    "label" to selection.label,
                    "count" to changes.size,
                    "team" to team,
                )
            )
            if (player == null) {
                reply("[green]已将 {label}（共 {count} 名玩家）的队伍调整为 {new}".with("label" to selection.label, "count" to changes.size, "new" to team.name))
            }
        }
        logger.info("${player?.plainName() ?: "Console"} changed team of ${changes.size} player(s) to ${team.id}(${team.name}) by '$targetInput'")
    }
}

/**
 * 3+级玩家的 PVP 专用换队指令（参考原版 SA betterTeam 的 /team）：
 * 仅 PVP 模式、只能切换自己、队伍取 allTeam（活跃且有核心、未被 @banTeam 禁用）。
 */
command("pvpteam", "PVP换队指令：3+级玩家仅PVP模式切换自己队伍") {
    aliases = listOf("换队", "pvp换队")
    usage = "[队伍ID,不填列出]"
    attr(pvpTeamCommandAccess)
    body {
        if (!isPvpLike()) {
            returnReply("[red]仅PVP模式可用。".with())
        }
        val teams = allTeam
        if (teams.isEmpty()) returnReply("[yellow]当前没有可用队伍。".with())
        val team = arg.getOrNull(0)?.toIntOrNull()?.let { Team.get(it) }
            ?: returnReply(
                "[yellow]可用队伍: []{list}".with(
                    "list" to teams.map { t -> "{id}({team.colorizeName}[])".with("id" to t.id, "team" to t) }
                )
            )
        if (team !in teams) {
            returnReply("[red]该队伍不可用（不在活跃/有核心/未被@banTeam禁用的队伍列表中）。".with())
        }
        val target = player ?: returnReply("[red]请输入玩家ID".with())
        val oldTeam = target.team()
        changeTeam(target, team)
        broadcast(
            "[yellow]{player.name}[green] 将自己的队伍从 {oldTeam.colorizeName}[green] 调整为 {team.colorizeName}[green]。".with(
                "player" to target,
                "oldTeam" to oldTeam,
                "team" to team,
            )
        )
    }
}

PermissionApi.registerDefault("wayzer.ext.team.change", group = "@admin")
