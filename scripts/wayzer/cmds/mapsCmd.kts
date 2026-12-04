@file:Depends("wayzer/maps")
@file:Depends("coreMindustry/menu", "maps菜单")
@file:Depends("wayzer/cmds/voteMap", "发起投票换图")

package wayzer.cmds

import coreMindustry.MenuV3
import coreMindustry.lib.MenuNav
import coreLibrary.lib.CommandContext
import coreLibrary.lib.CommandInfo
import coreLibrary.lib.Commands
import kotlin.time.Duration.Companion.seconds
import wayzer.MapRegistry

val mapsPrePage by config.key(9, "/maps每页显示数")
val voteMap = contextScript<VoteMap>()

private fun CommandInfo.isEnabledMapScriptCommand(): Boolean =
    script?.enabled == true && script?.id?.startsWith("mapScript/") == true

private fun currentMapScriptCommands(): List<CommandInfo> =
    Commands.Root.registeredSubCommands()
        .filter { it.isEnabledMapScriptCommand() }
        .distinct()

private fun findMapScriptCommand(name: String): CommandInfo? {
    val lower = name.lowercase()
    val commands = currentMapScriptCommands()
    return commands.lastOrNull { it.name.equals(lower, ignoreCase = true) }
        ?: commands.lastOrNull { info -> info.aliases.any { it.equals(lower, ignoreCase = true) } }
}

private fun mapScriptCommandHelp(): String {
    val names = currentMapScriptCommands()
        .flatMap { listOf(it.name) + it.aliases }
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
    if (names.isEmpty()) return "[yellow]当前地图没有可通过 /mapcmd 打开的地图特定指令。"
    return names.take(20).joinToString(
        separator = "\n",
        prefix = "[cyan]当前地图特定指令：\n",
    ) { "[white]/mapcmd $it" } + if (names.size > 20) "\n[gray]等 ${names.size} 个" else ""
}

suspend fun CommandContext.handleMapScriptCommandProxy() {
    val name = arg.firstOrNull() ?: returnReply(mapScriptCommandHelp().with())
    val command = findMapScriptCommand(name)
        ?: returnReply(("[red]未找到当前地图特定指令：[yellow]$name\n" + mapScriptCommandHelp()).with())
    subContext().run { command.handle() }
}

command("mapcmd", "打开当前地图脚本提供的特定指令") {
    usage = "<地图脚本指令> [参数]"
    aliases = listOf("mcmd", "mapcommand", "地图指令")
    body {
        handleMapScriptCommandProxy()
    }
}

command("maps", "列出服务器地图") {
    usage = "[page/filter] [page]"
    aliases = listOf("地图")
    body {
        val page = arg.lastOrNull()?.toIntOrNull() ?: 1
        val filter = arg.getOrNull(0).takeUnless { it == page.toString() }
        val maps = MapRegistry.searchMaps(filter)/*.sortedBy { it.id }*/
        val template = "[red]{info.id}  [green]{info.name}[blue] | {info.mode}"
        val player = player ?: returnReply(menu("服务器地图 By WayZer", maps, page, mapsPrePage) { info ->
            template.with("info" to info)
        })
        MenuV3(player) {
            fillScreen = false
            wrapInPane = false
            rootWidth = 620f
            optionHeight = 50f
            cellPad = 4f

            var curFilter by stateKey(filter.orEmpty(), keyPrefix = "mapsFilter")
            var curPage by stateKey(page.coerceAtLeast(1), keyPrefix = "mapsPage")

            val activeMaps = if (curFilter.isBlank()) maps else MapRegistry.searchMaps(curFilter)
            val perPage = mapsPrePage.coerceIn(4, 5)
            val totalPages = ((activeMaps.size + perPage - 1) / perPage).coerceAtLeast(1)
            val safePage = curPage.coerceIn(1, totalPages)
            curPage = safePage
            val pageItems = activeMaps.drop((safePage - 1) * perPage).take(perPage)

            title = if (curFilter.isBlank()) "服务器地图列表" else "服务器地图：$curFilter"

            field("mapSearch", hint = "输入地图名 / 模式 / 标签筛选...", maxLength = 32)
            column(2) {
                option("[cyan]筛选地图", icon = "zoom") { res ->
                    curFilter = res.stringOrNull("mapSearch")?.trim().orEmpty()
                    curPage = 1
                    refresh()
                }
                option("[gold]打开 Mindustry 资源站", icon = "map") {
                    Call.openURI(player.con, "https://www.mindustry.top")
                }
            }
            accentBar("#84f491", 3f)

            panel("mapsTip", background = "pane-solid", margin = 6f) {
                val filterTip = if (curFilter.isBlank()) "全部地图" else "筛选“$curFilter”"
                label("[green]$filterTip（共 ${activeMaps.size} 张）  [gray]|  [lightgray]点击地图发起投票换图", align = "center", wrap = true)
            }

            if (pageItems.isEmpty()) {
                panel("mapsEmpty", background = "pane-solid", margin = 10f) {
                    label("[yellow]未找到匹配的地图，请更换关键字或清空后筛选。", align = "center", wrap = true)
                }
                repeat((perPage - 2).coerceAtLeast(0)) { space() }
            } else {
                pageItems.forEach { info ->
                    option(template.with("info" to info).toPlayer(player)) {
                        if (!player.hasPermission("wayzer.vote.map")) {
                            player.sendMessage("[red]你没有投票换图的权限".with())
                            return@option
                        }
                        close()
                        launch(Dispatchers.game) { voteMap.voteMap(player, info) }
                    }
                }
                repeat((perPage - pageItems.size).coerceAtLeast(0)) { space() }
            }

            column(3) {
                option(if (safePage > 1) "[cyan]◀ 上一页" else "[gray]上一页") {
                    if (safePage > 1) {
                        curPage = safePage - 1
                        refresh()
                    }
                }
                option("[white]第 $safePage / $totalPages 页") { refresh() }
                option(if (safePage < totalPages) "[cyan]下一页 ▶" else "[gray]下一页") {
                    if (safePage < totalPages) {
                        curPage = safePage + 1
                        refresh()
                    }
                }
            }

            if (MenuNav.peek(player) != null) {
                option("返回上一页", icon = "left") {
                    val navTarget = MenuNav.take(player)
                    close()
                    if (navTarget != null) {
                        launch(Dispatchers.game) { runCatching { navTarget.action() } }
                    }
                }
            }
        }.send().awaitWithTimeout(180.seconds)
    }
}
