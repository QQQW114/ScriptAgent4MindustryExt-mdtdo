@file:Depends("wayzer/maps", "地图管理")
@file:Depends("wayzer/vote", "投票实现")
@file:Depends("wayzer/map/mapFilter", "地图筛选系统")

package wayzer.cmds

import arc.util.Strings.stripColors
import arc.util.Strings.truncate
import wayzer.*
import wayzer.map.MapFilter

private val mapFilter = contextScript<MapFilter>()

private fun mapVoteRequireNum(all: Int, withOptions: Boolean = false): Int {
    val percent = if (withOptions) 65 else 51
    return ((all.coerceAtLeast(1) * percent) + 99) / 100
}

private fun ensureMapAllowedForVote(player: Player, map: MapInfo): Boolean {
    val reason = with(mapFilter) { blockReason(map) }
    if (reason != null) {
        player.sendMessage("[red]无法发起换图投票：该地图被地图筛选系统阻止，原因：$reason".with())
        return false
    }
    return true
}

fun voteMap(player: Player, map: MapInfo) = voteMap(player, map, MapLaunchOptions.EMPTY)

fun voteMap(player: Player, map: MapInfo, options: MapLaunchOptions) {
    launch(Dispatchers.game) {
        if (!ensureMapAllowedForVote(player, map)) return@launch
        val allowSingle = options.isEmpty || map.provider.isTrustedLocal
        val event = VoteEvent(
            this, player,
            "换图([green]{nextMap.id}[]: [green]{nextMap.name}[yellow]|[green]{nextMap.mode}[])".with("nextMap" to map),
            extDesc = "[white]地图作者: [lightgrey]${stripColors(map.author)}[][]\n" +
                    "[white]地图简介: [lightgrey]${truncate(stripColors(map.description), 100, "...")}[][]" +
                    options.describeLines(),
            supportSingle = allowSingle,
            requireNum = { all -> mapVoteRequireNum(all, !options.isEmpty) },
        )
        if (!event.awaitResult()) return@launch
        broadcast("[yellow]异步加载地图中，请耐心等待".with())
        if (MapManager.loadMapSync(map, options)) {
            val optSuffix = if (options.isEmpty) "" else "[gray]（${options.compactSummary()}）"
            broadcast("[green]换图成功,当前地图[yellow]{map.name}[green](id: {map.id}){opt}".with("opt" to optSuffix))
        }
    }
}

fun voteNextAutoMap(player: Player, map: MapInfo) = voteNextAutoMap(player, map, MapLaunchOptions.EMPTY)

fun voteNextAutoMap(player: Player, map: MapInfo, options: MapLaunchOptions) {
    launch(Dispatchers.game) {
        if (!ensureMapAllowedForVote(player, map)) return@launch
        if (map == MapManager.current && options.isEmpty) {
            player.sendMessage("[yellow]目标地图已经是当前地图，不建议设置为下次自动轮换地图。".with())
            return@launch
        }
        val pending = MapManager.getPendingAutoRotateMap()
        val allowSingle = options.isEmpty || map.provider.isTrustedLocal
        val event = VoteEvent(
            this, player,
            "下次自动轮换地图([green]{nextMap.id}[]: [green]{nextMap.name}[yellow]|[green]{nextMap.mode}[])".with("nextMap" to map),
            extDesc = buildString {
                append("[white]注：投票通过后不会立刻换图，而是在下一次自动轮换地图时切换到该地图。[][]\n")
                append("[gray]如果期间被管理员或其他机制手动换图，本计划仍会保留，直到下一次自动轮换时生效。[][]\n")
                append("[white]地图作者: [lightgrey]${stripColors(map.author)}[][]\n")
                append("[white]地图简介: [lightgrey]${truncate(stripColors(map.description), 100, "...")}[][]")
                append(options.describeLines())
                if (pending != null) {
                    append("\n[yellow]当前已有计划：${pending.target.id} ${stripColors(pending.target.name)}，通过后会被本次投票覆盖。")
                }
            },
            supportSingle = allowSingle,
            requireNum = { all -> mapVoteRequireNum(all, !options.isEmpty) },
        )
        if (!event.awaitResult()) return@launch
        MapManager.setPendingAutoRotateMap(map, player.plainName(), options)
        val optSuffix = if (options.isEmpty) "" else "[gray]（${options.compactSummary()}）"
        broadcast(
            "[green]投票通过：下次自动轮换地图将换到 [yellow]{nextMap.name}[green](id: {nextMap.id}){opt}[green]，发起人：[white]{player.name}".with(
                "nextMap" to map,
                "opt" to optSuffix,
                "player" to player,
            )
        )
    }
}

fun VoteService.register() {
    addSubVote("立即投票换图", "<地图ID> [@map[dp=...,unlimited=true,pure=false]]", "map", "换图") {
        if (arg.isEmpty())
            returnReply("[red]请输入地图序号".with())
        val map = arg[0].toIntOrNull()?.let { MapRegistry.findById(it, reply) }
            ?: returnReply("[red]地图序号错误,可以通过/maps查询".with())
        val options = try {
            MapLaunchOptions.parse(arg.drop(1).joinToString(" "), requireVotable = true)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "参数格式错误")))
        }
        if (options.dpTargets.isNotEmpty() && MapManager.mapForbidsDp(map)) {
            returnReply("[red]该地图自带 @nodp，不能通过投票附加 DP。".with())
        }
        voteMap(player!!, map, options)
    }
    addSubVote("指定下次轮换地图", "<地图ID> [@map[dp=...,unlimited=true,pure=false]]", "nextmap", "endmap", "aftermap", "下局换图", "结束后换图") {
        if (arg.isEmpty())
            returnReply("[red]请输入地图序号".with())
        val map = arg[0].toIntOrNull()?.let { MapRegistry.findById(it, reply) }
            ?: returnReply("[red]地图序号错误,可以通过/maps查询".with())
        val options = try {
            MapLaunchOptions.parse(arg.drop(1).joinToString(" "), requireVotable = true)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "参数格式错误")))
        }
        if (options.dpTargets.isNotEmpty() && MapManager.mapForbidsDp(map)) {
            returnReply("[red]该地图自带 @nodp，不能通过投票附加 DP。".with())
        }
        voteNextAutoMap(player!!, map, options)
    }
    addSubVote("回滚存档（/slots查看）", "<存档ID>", "rollback", "load", "回档") {
        val save = arg.firstOrNull()?.toIntOrNull()
            ?: returnReply("[red]请输入正确的存档编号".with())
        val map = MapManager.getSlot(save)
            ?: returnReply("[red]存档不存在或存档损坏".with())
        start(player!!, "回档({save})".with("save" to save), supportSingle = true) {
            MapManager.loadSave(map)
            broadcast("[green]回档成功".with(), quite = true)
        }
    }
}

onEnable {
    VoteService.register()
}
