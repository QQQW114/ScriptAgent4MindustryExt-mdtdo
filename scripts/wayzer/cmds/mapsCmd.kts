@file:Depends("wayzer/maps")
@file:Depends("coreMindustry/menu", "maps菜单")
@file:Depends("wayzer/cmds/voteMap", "发起投票换图")

package wayzer.cmds

import arc.util.Scaling
import coreLibrary.lib.CommandContext
import coreLibrary.lib.CommandInfo
import coreLibrary.lib.Commands
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Textures
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.divider
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.navBackButton
import coreMindustry.lib.pagerBar
import coreMindustry.lib.searchBar
import mindustry.game.Gamemode
import wayzer.MapInfo
import wayzer.MapRegistry
import kotlin.time.Duration.Companion.seconds

val mapsPrePage by config.key(12, "/maps每页显示地图卡片数")
val enableMapPreviewStream by config.key(true, "/maps是否启用地图缩略图实时流(sendTexture)")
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

private val stripColorRegex = Regex("\\[(?:#[0-9a-fA-F]{3,8}|[a-zA-Z0-9_]*)]")

private fun plainText(raw: String): String =
    stripColorRegex.replace(raw.replace("[[", "["), "").trim()

private fun compactLabel(raw: String, maxUnits: Int): String {
    val plain = plainText(raw).replace('\n', ' ').trim()
    val sb = StringBuilder()
    var units = 0
    for (ch in plain) {
        val w = if (ch.code > 0x7F) 2 else 1
        if (units + w > maxUnits) {
            if (sb.isNotEmpty()) sb.setLength((sb.length - 1).coerceAtLeast(1))
            sb.append('…')
            return sb.toString()
        }
        sb.append(ch)
        units += w
    }
    return sb.toString()
}

private fun modeDisplayName(mode: Gamemode): String = when (mode) {
    Gamemode.survival -> "[green]生存[]"
    Gamemode.pvp -> "[scarlet]PVP[]"
    Gamemode.attack -> "[orange]攻击[]"
    Gamemode.sandbox -> "[cyan]沙盒[]"
    Gamemode.editor -> "[lightgray]编辑[]"
}

private fun modeKeyOf(mode: Gamemode): String = when (mode) {
    Gamemode.survival -> "survival"
    Gamemode.pvp -> "pvp"
    Gamemode.attack -> "attack"
    Gamemode.sandbox -> "sandbox"
    Gamemode.editor -> "editor"
}

private fun mapTextureName(info: MapInfo): String {
    val fileKey = runCatching { info.map?.file?.nameWithoutExtension() }.getOrNull()
        ?.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        ?.take(24)
        ?.ifBlank { null }
    return "map_${info.id}_${fileKey ?: "x"}"
}

private fun mapSizeLabel(info: MapInfo): String {
    val m = info.map ?: return "在线图"
    return "${m.width}×${m.height}"
}

private fun mapMaxSide(info: MapInfo): Int {
    val m = info.map ?: return 0
    return maxOf(m.width, m.height)
}

private val MAP_MODE_CHIPS = listOf(
    MenuV4Chip("all", "全部", "map"),
    MenuV4Chip("survival", "生存", "modeSurvival"),
    MenuV4Chip("pvp", "PVP", "modePvp"),
    MenuV4Chip("attack", "攻击", "modeAttack"),
    MenuV4Chip("sandbox", "沙盒", "editor"),
    MenuV4Chip("builtin", "内置图", "book"),
)

private val SORT_LABELS = mapOf(
    "default" to "默认",
    "id" to "编号",
    "name" to "名称",
    "size" to "尺寸",
)

private suspend fun openMapDetailModal(
    player: Player,
    info: MapInfo,
    parentMenu: MenuV4,
) {
    val m = info.map
    val texName = mapTextureName(info)
    val canStream = enableMapPreviewStream && m != null
    if (canStream && m != null) {
        MenuV4Textures.streamMapPreviewAsync(player, m, texName, 200)
    }

    MenuV4.openModal(player, title = "地图详情 #${info.id.toString().padStart(3, '0')}", timeout = 120.seconds) {
        ui {
            table(background = "pane-solid", margin = 12f, cell = { width(540f); pad(4f) }) {
                table(cell = { growX() }) {
                    // 左侧地图预览图
                    table(background = "flat-down-base", margin = 6f, cell = { padRight(12f); align("top") }) {
                        if (canStream) {
                            image(
                                region = MenuV4Textures.netRegion(texName),
                                size = 190f,
                                placeholder = "nomap",
                                scaling = Scaling.fit,
                            )
                        } else {
                            image("nomap", size = 190f, scaling = Scaling.fit)
                        }
                    }

                    // 右侧元数据
                    table(align = "topLeft", cell = { growX(); align("topLeft") }) {
                        label(
                            "[accent]${info.name}[]",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(4f) },
                        )
                        row()
                        label(
                            "[lightgray]模式: ${modeDisplayName(info.mode)}   [lightgray]尺寸: [white]${mapSizeLabel(info)}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(3f) },
                        )
                        row()
                        label(
                            "[lightgray]编号: [white]#${info.id.toString().padStart(3, '0')}   [lightgray]作者: [white]${compactLabel(info.author, 20)}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(6f) },
                        )
                        row()
                        divider(color = "#555560", height = 2f, padV = 3f)
                        row()
                        val desc = info.description.takeIf { it.isNotBlank() && it != "[NULL]" }
                            ?: "[gray]该地图暂无简介。"
                        pane(style = "smallPane", cell = { growX(); height(96f) }) {
                            label(desc, align = "topLeft", wrap = true, cell = { growX(); pad(2f) })
                        }
                    }
                }

                row()
                divider(color = "#ffd37f", height = 2f, padV = 6f)
                row()

                table(cell = { growX() }) {
                    defaults { height(46f); pad(3f); uniformX(); growX() }
                    button("[green]发起投票换图", icon = "play", style = "defaultt") {
                        if (!player.hasPermission("wayzer.vote.map")) {
                            MenuV4Toast.info(player, "[red]你没有投票换图的权限", 3f)
                            return@button
                        }
                        menu.close()
                        parentMenu.close()
                        launch(Dispatchers.game) { voteMap.voteMap(player, info) }
                    }
                    button("[cyan]复制地图ID", icon = "copy", style = "flatBordert") {
                        MenuV4Toast.copy(player, info.id.toString())
                    }
                }
            }
        }
    }
}

private suspend fun openMapFilterModal(
    player: Player,
    curSort: String,
    curMinSize: Int,
    curIncludeBuiltin: Boolean,
    onApply: suspend (sort: String, minSize: Int, includeBuiltin: Boolean) -> Unit,
    onReset: suspend () -> Unit,
) {
    MenuV4.openModal(player, title = "地图高级筛选与排序", timeout = 90.seconds) {
        ui {
            table(background = "pane-solid", margin = 12f, cell = { width(480f); pad(4f) }) {
                label("[accent]排序方式", align = "left", cell = { growX(); padBottom(4f) })
                row()
                table(cell = { growX(); padBottom(8f) }) {
                    defaults { pad(4f); align("left"); growX() }
                    check("sort_default", "默认顺序", checked = curSort == "default", group = "mapSort")
                    check("sort_id", "按编号", checked = curSort == "id", group = "mapSort")
                    row()
                    check("sort_name", "按名称", checked = curSort == "name", group = "mapSort")
                    check("sort_size", "按尺寸大→小", checked = curSort == "size", group = "mapSort")
                }

                row()
                divider(color = "#555560", height = 2f, padV = 4f)
                row()

                label("[accent]最小地图边长过滤（0 表示不限）", align = "left", cell = { growX(); padBottom(4f) })
                row()
                slider(
                    id = "minSize",
                    min = 0f,
                    max = 600f,
                    step = 50f,
                    value = curMinSize.toFloat().coerceIn(0f, 600f),
                    label = "最小边长",
                    height = 42f,
                    cell = { growX(); padBottom(8f) },
                )

                row()
                check(
                    id = "includeBuiltin",
                    text = "在“全部”中包含原版内置地图",
                    checked = curIncludeBuiltin,
                    cell = { growX(); align("left"); padBottom(8f) },
                )

                row()
                divider(color = "#ffd37f", height = 2f, padV = 6f)
                row()

                table(cell = { growX() }) {
                    defaults { height(46f); pad(3f); uniformX(); growX() }
                    button("[green]应用筛选", icon = "ok", style = "defaultt") { res ->
                        val nextSort = when {
                            res.bool("sort_id", false) -> "id"
                            res.bool("sort_name", false) -> "name"
                            res.bool("sort_size", false) -> "size"
                            else -> "default"
                        }
                        val nextMinSize = res.int("minSize", curMinSize).coerceIn(0, 600)
                        val nextBuiltin = res.bool("includeBuiltin", curIncludeBuiltin)
                        menu.close()
                        onApply(nextSort, nextMinSize, nextBuiltin)
                    }
                    button("[yellow]重置条件", icon = "refresh", style = "flatBordert") {
                        menu.close()
                        onReset()
                    }
                }
            }
        }
    }
}

command("maps", "列出服务器地图") {
    usage = "[page/filter] [page]"
    aliases = listOf("地图")
    body {
        val initPage = arg.lastOrNull()?.toIntOrNull() ?: 1
        val rawFilter = arg.getOrNull(0).takeUnless { it == initPage.toString() }?.trim().orEmpty()
        val isInitBuiltin = rawFilter.equals("@internal", ignoreCase = true)
        val initialMaps = MapRegistry.searchMaps(if (isInitBuiltin) "@internal" else null)
        val template = "[red]{info.id}  [green]{info.name}[blue] | {info.mode}"
        val player = player ?: returnReply(
            menu(
                "服务器地图 By WayZer",
                if (rawFilter.isEmpty() || isInitBuiltin) initialMaps else MapRegistry.searchMaps(rawFilter),
                initPage,
                mapsPrePage,
            ) { info -> template.with("info" to info) }
        )

        val builtinCache = mutableListOf<MapInfo>()
        if (isInitBuiltin) builtinCache.addAll(initialMaps)
        val customCache = if (isInitBuiltin) MapRegistry.searchMaps(null) else initialMaps

        suspend fun ensureBuiltinLoaded(): List<MapInfo> {
            if (builtinCache.isEmpty()) {
                builtinCache.addAll(MapRegistry.searchMaps("@internal"))
            }
            return builtinCache
        }

        val initMode = when (rawFilter.lowercase()) {
            "@internal" -> "builtin"
            "survive", "survival" -> "survival"
            "pvp" -> "pvp"
            "attack" -> "attack"
            "sandbox" -> "sandbox"
            else -> "all"
        }
        val initQuery = if (initMode == "all") rawFilter else ""

        MenuV4.open(
            player = player,
            title = "服务器地图浏览器",
            fillScreen = true,
            timeout = 240.seconds,
            layer = MenuV4Layer.MAIN,
        ) {
            var curQuery by state(initQuery)
            var curMode by state(initMode)
            var curSort by state("default")
            var curMinSize by state(0)
            var includeBuiltin by state(false)
            var curPage by state(initPage.coerceAtLeast(1))

            val perPage = mapsPrePage.coerceIn(4, 16)

            fun computeFilteredMaps(): List<MapInfo> {
                val base: List<MapInfo> = when {
                    curMode == "builtin" -> builtinCache
                    includeBuiltin -> customCache + builtinCache
                    else -> customCache
                }
                val q = curQuery.trim()
                val filtered = base.filter { info ->
                    val modeOk = when (curMode) {
                        "all", "builtin" -> true
                        else -> modeKeyOf(info.mode) == curMode
                    }
                    if (!modeOk) return@filter false
                    if (curMinSize > 0 && mapMaxSide(info) < curMinSize) return@filter false
                    if (q.isEmpty()) return@filter true
                    info.id.toString() == q ||
                        plainText(info.name).contains(q, ignoreCase = true) ||
                        plainText(info.author).contains(q, ignoreCase = true) ||
                        plainText(info.description).contains(q, ignoreCase = true) ||
                        info.mode.name.contains(q, ignoreCase = true)
                }
                return when (curSort) {
                    "id" -> filtered.sortedBy { it.id }
                    "name" -> filtered.sortedBy { plainText(it.name).lowercase() }
                    "size" -> filtered.sortedByDescending { mapMaxSide(it) }
                    else -> filtered
                }
            }

            ui {
                val selfMenu = this@open
                val submitSearch = action("map_search") { res ->
                    curQuery = res.string("mapSearch", curQuery).trim()
                    curPage = 1
                    if (curMode == "builtin" || includeBuiltin) ensureBuiltinLoaded()
                    selfMenu.updateRegion("mapsBody")
                }
                val clearSearch = action("map_clear") {
                    curQuery = ""
                    curPage = 1
                    selfMenu.refresh()
                }
                val openFilter = action("map_filter") {
                    openMapFilterModal(
                        player = player,
                        curSort = curSort,
                        curMinSize = curMinSize,
                        curIncludeBuiltin = includeBuiltin,
                        onApply = { nextSort, nextMinSize, nextBuiltin ->
                            curSort = nextSort
                            curMinSize = nextMinSize
                            includeBuiltin = nextBuiltin
                            curPage = 1
                            if (includeBuiltin) ensureBuiltinLoaded()
                            selfMenu.updateRegion("mapsBody")
                            MenuV4Toast.info(player, "[green]已应用筛选条件", 2f)
                        },
                        onReset = {
                            curSort = "default"
                            curMinSize = 0
                            includeBuiltin = false
                            curMode = "all"
                            curQuery = ""
                            curPage = 1
                            selfMenu.refresh()
                        },
                    )
                }

                // 顶部限宽容器（900dp：桌面 4×3=12 卡片，手机 3×4=12 卡片，零孤儿行）
                table(cell = { growX(); maxWidth(900f); padLeft(8f); padRight(8f) }) {
                    searchBar(
                        fieldId = "mapSearch",
                        value = curQuery,
                        hint = "搜索地图名 / 作者 / 编号 / 简介（回车即搜）...",
                        maxLength = 40,
                        onSubmit = submitSearch,
                        onClear = clearSearch,
                        onFilter = openFilter,
                        filterActive = curSort != "default" || curMinSize > 0 || includeBuiltin,
                        extraRight = {
                            imageButton(
                                icon = "link",
                                style = "clearNonei",
                                cell = { size(42f); padLeft(2f) },
                            ) {
                                MenuV4Toast.openUri(player, "https://www.mindustry.top")
                            }
                        },
                    )
                    row()
                    filterChipBar(
                        chips = MAP_MODE_CHIPS,
                        selectedKeys = setOf(curMode),
                        group = "mapModeGroup",
                        idPrefix = "mode_",
                        style = "flatTogglet",
                        chipHeight = 36f,
                        onSelect = { key, _ ->
                            curMode = key
                            curPage = 1
                            if (key == "builtin") ensureBuiltinLoaded()
                            selfMenu.updateRegion("mapsBody")
                        },
                    )
                    row()
                    divider(color = "#ffd37f", height = 2f, padV = 2f)
                }

                row()

                // 主结果区域：局部热更新目标，搜索/切模式/翻页均零闪烁；
                // 状态栏固定顶部、仅卡片墙可滚动、分页栏固定底部不随滚动消失。
                region("mapsBody", align = "top", cell = { grow(); maxWidth(900f); padLeft(8f); padRight(8f) }) {
                    val activeMaps = computeFilteredMaps()
                    val totalPages = ((activeMaps.size + perPage - 1) / perPage).coerceAtLeast(1)
                    val safePage = curPage.coerceIn(1, totalPages)
                    curPage = safePage
                    val pageItems = activeMaps.drop((safePage - 1) * perPage).take(perPage)

                    // 状态摘要行（固定在滚动区上方）
                    val statusSummary = buildString {
                        append("[green]共 ").append(activeMaps.size).append(" 张地图[]")
                        if (curQuery.isNotBlank()) append("  [gray]|[]  [cyan]关键词: “").append(curQuery).append("”[]")
                        if (curSort != "default") append("  [gray]|[]  [gold]排序: ").append(SORT_LABELS[curSort] ?: curSort).append("[]")
                        if (curMinSize > 0) append("  [gray]|[]  [gold]边长≥").append(curMinSize).append("[]")
                        append("  [gray]|[]  [lightgray]点击卡片查看详情与投票换图")
                    }
                    label(statusSummary, align = "left", wrap = true, cell = { growX(); padTop(2f); padBottom(4f) })
                    row()

                    pane(style = "smallPane", cell = { grow() }) {
                        if (pageItems.isEmpty()) {
                            table(background = "pane-solid", margin = 16f, cell = { growX(); pad(12f) }) {
                                label(
                                    "[yellow]未找到符合条件的地图。\n[lightgray]可清空关键词、切换模式标签，或点击顶部“内置图”浏览原版地图。",
                                    align = "center",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                        } else {
                            // 自适应 WrapTable 卡片墙（桌面 4 列 / 手机 3 列，12 项整除零孤儿）
                            wrapGrid(align = "center", cell = { growX() }) {
                                defaults { pad(5f) }
                                pageItems.forEach { info ->
                                    val m = info.map
                                    val texName = mapTextureName(info)
                                    val streamImg = enableMapPreviewStream && m != null
                                    if (streamImg && m != null) {
                                        MenuV4Textures.streamMapPreviewAsync(player, m, texName, 160)
                                    }
                                    buttonTable(
                                        style = "grayt",
                                        margin = 8f,
                                        action = action("map_card_${info.id}") {
                                            openMapDetailModal(player, info, selfMenu)
                                        },
                                        cell = { width(204f) },
                                    ) {
                                        // 卡片顶栏：模式 + 编号
                                        table(cell = { growX(); padBottom(3f) }) {
                                            label(modeDisplayName(info.mode), align = "left", cell = { growX() })
                                            label(
                                                "[lightgray]#${info.id.toString().padStart(3, '0')}",
                                                style = "monoLabel",
                                                align = "right",
                                            )
                                        }
                                        row()
                                        // 地图标题（按显示宽度截断，中英文均不顶边）
                                        label(
                                            "[white]${compactLabel(info.name, 16)}",
                                            align = "center",
                                            cell = { growX(); height(26f) },
                                        )
                                        row()
                                        divider(color = "#4b4b54", height = 2f, padV = 3f)
                                        row()
                                        // 地图实时缩略图（先占位 nomap，流到达后自动无闪烁换图）
                                        if (streamImg) {
                                            image(
                                                region = MenuV4Textures.netRegion(texName),
                                                size = 148f,
                                                placeholder = "nomap",
                                                scaling = Scaling.fit,
                                                cell = { padTop(2f); padBottom(4f) },
                                            )
                                        } else {
                                            image(
                                                region = "nomap",
                                                size = 148f,
                                                scaling = Scaling.fit,
                                                cell = { padTop(2f); padBottom(4f) },
                                            )
                                        }
                                        row()
                                        // 底部信息：尺寸与作者
                                        label(
                                            "[lightgray]${mapSizeLabel(info)} · ${compactLabel(info.author, 8)}",
                                            align = "center",
                                            cell = { growX(); padTop(2f) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    row()
                    val prevAct = action("page_prev") {
                        if (safePage > 1) {
                            curPage = safePage - 1
                            selfMenu.updateRegion("mapsBody")
                        }
                    }
                    val nextAct = action("page_next") {
                        if (safePage < totalPages) {
                            curPage = safePage + 1
                            selfMenu.updateRegion("mapsBody")
                        }
                    }
                    pagerBar(
                        page = safePage,
                        totalPages = totalPages,
                        onPrev = prevAct,
                        onNext = nextAct,
                        extraText = "每页 $perPage 张",
                    )
                }

                // 若由其他菜单跳转进入，底部附带跨菜单“返回上一页”
                if (MenuNav.peek(player) != null) {
                    row()
                    table(cell = { growX(); maxWidth(900f); padTop(4f) }) {
                        navBackButton()
                    }
                }
            }
        }
    }
}
