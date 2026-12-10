@file:Depends("wayzer/maps")
@file:Depends("coreMindustry/menu", "maps菜单")
@file:Depends("wayzer/cmds/voteMap", "发起投票换图")

package wayzer.cmds

import arc.util.Scaling
import coreLibrary.lib.CommandContext
import coreLibrary.lib.CommandInfo
import coreLibrary.lib.Commands
import coreMindustry.lib.GridTier
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Textures
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.pagerBar
import coreMindustry.lib.responsiveGrid
import coreMindustry.lib.responsiveModal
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
    val prefix = if (info.provider.isTrustedLocal) "map" else "rmap"
    return "${prefix}_${info.id}_${fileKey ?: "x"}"
}

private fun remotePreviewUrl(info: MapInfo): String? =
    info.meta["preview"]?.trim()?.takeIf { MenuV4Textures.isAllowedRemotePreviewUrl(it) }

private fun hasLocalMapFile(info: MapInfo): Boolean =
    runCatching { info.map?.file?.exists() == true }.getOrDefault(false)

private fun triggerMapPreviewStream(player: Player, info: MapInfo, targetSize: Int): String? {
    if (!enableMapPreviewStream) return null
    val texName = mapTextureName(info)
    val localMap = info.map
    if (localMap != null && hasLocalMapFile(info)) {
        MenuV4Textures.streamMapPreviewAsync(player, localMap, texName, targetSize)
        return texName
    }
    val url = remotePreviewUrl(info) ?: return null
    MenuV4Textures.streamRemotePreviewAsync(player, url, texName, targetSize)
    return texName
}

private fun mapDimensions(info: MapInfo): Pair<Int, Int>? {
    info.map?.let { m ->
        if (m.width > 0 && m.height > 0) return m.width to m.height
    }
    val w = info.meta["width"]?.toIntOrNull() ?: 0
    val h = info.meta["height"]?.toIntOrNull() ?: 0
    return if (w > 0 && h > 0) w to h else null
}

private fun mapSizeLabel(info: MapInfo): String {
    val dims = mapDimensions(info) ?: return "在线图"
    return "${dims.first}×${dims.second}"
}

private fun mapMaxSide(info: MapInfo): Int {
    val dims = mapDimensions(info) ?: return 0
    return maxOf(dims.first, dims.second)
}

private fun mapAuthorLabel(info: MapInfo, maxUnits: Int): String {
    val raw = plainText(info.author)
    if (raw.isBlank() || raw.equals("unknown", ignoreCase = true) || raw == "[NULL]") {
        return if (info.provider.isTrustedLocal) "" else "资源站"
    }
    return compactLabel(raw, maxUnits)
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
    val streamedTex = triggerMapPreviewStream(player, info, 200)
    val idText = "#${info.id.toString().padStart(3, '0')}"
    val authorText = mapAuthorLabel(info, 22).ifEmpty { "未知" }
    val desc = info.description.takeIf { it.isNotBlank() && it != "[NULL]" }
        ?: MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "该地图暂无简介。")

    MenuV4.openModal(player, title = "地图详情 $idText", timeout = 120.seconds) {
        ui {
            val selfModal = this@openModal
            val voteAct = action("map_detail_vote") {
                if (!player.hasPermission("wayzer.vote.map")) {
                    MenuV4Toast.info(player, "[red]你没有投票换图的权限", 3f)
                    return@action
                }
                selfModal.close()
                parentMenu.close()
                launch(Dispatchers.game) { voteMap.voteMap(player, info) }
            }
            val copyAct = action("map_detail_copy") {
                MenuV4Toast.copy(player, info.id.toString())
            }

            fun coreMindustry.lib.UiContainerScope.previewFrame(imgSize: Float) {
                table(background = MenuV4Theme.SURFACE_INSET, margin = 6f, cell = { align("center") }) {
                    if (streamedTex != null) {
                        image(
                            region = MenuV4Textures.netRegion(streamedTex),
                            size = imgSize,
                            placeholder = "nomap",
                            scaling = Scaling.fit,
                        )
                    } else {
                        image("nomap", size = imgSize, scaling = Scaling.fit)
                    }
                }
            }

            fun coreMindustry.lib.UiContainerScope.metaBlock(descHeight: Float) {
                label(
                    "[accent]${info.name}[]",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                label(
                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "模式")} ${modeDisplayName(info.mode)}   " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "尺寸")} [white]${mapSizeLabel(info)}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(3f) },
                )
                row()
                label(
                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "编号")} [white]$idText   " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "来源/作者")} [white]$authorText",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 3f)
                row()
                pane(style = "smallPane", cell = { growX(); height(descHeight) }) {
                    label(desc, align = "topLeft", wrap = true, cell = { growX(); pad(2f) })
                }
            }

            fun coreMindustry.lib.UiContainerScope.footerActions() {
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 6f)
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    button("[green]发起投票换图", icon = "play", style = "defaultt", action = voteAct)
                    button(MenuV4Theme.tint(MenuV4Theme.INFO, "复制地图ID"), icon = "copy", style = "flatBordert", action = copyAct)
                }
            }

            // 宽屏左右排布，高 DPI 窄屏自动切换上下堆叠避免简介挤窄
            condition("width >= ${MenuV4Theme.BP_COMPACT_MODAL}", align = "center", cell = { align("center") }) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 14f, cell = { width(MenuV4Theme.WIDTH_MODAL); pad(4f) }) {
                    table(cell = { growX() }) {
                        table(cell = { padRight(12f); align("top") }) { previewFrame(184f) }
                        table(align = "topLeft", cell = { growX(); align("topLeft") }) { metaBlock(96f) }
                    }
                    row()
                    footerActions()
                }
            }
            condition("width < ${MenuV4Theme.BP_COMPACT_MODAL}", align = "center", cell = { align("center") }) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { width(MenuV4Theme.WIDTH_MODAL_COMPACT); pad(4f) }) {
                    previewFrame(148f)
                    row()
                    table(align = "topLeft", cell = { growX(); padTop(8f) }) { metaBlock(86f) }
                    row()
                    footerActions()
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
    MenuV4.openModal(player, title = "地图筛选与排序", timeout = 90.seconds) {
        ui {
            val selfModal = this@openModal
            val applyAct = action("map_filter_apply") { res ->
                val nextSort = when {
                    res.bool("sort_id", false) -> "id"
                    res.bool("sort_name", false) -> "name"
                    res.bool("sort_size", false) -> "size"
                    else -> "default"
                }
                val nextMinSize = res.int("minSize", curMinSize).coerceIn(0, 600)
                val nextBuiltin = res.bool("includeBuiltin", curIncludeBuiltin)
                selfModal.close()
                onApply(nextSort, nextMinSize, nextBuiltin)
            }
            val resetAct = action("map_filter_reset") {
                selfModal.close()
                onReset()
            }
            responsiveModal(
                desktopWidth = 480f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 520,
                margin = 14f,
            ) {
                label("[accent]排序方式", align = "left", cell = { growX(); padBottom(4f) })
                row()
                table(cell = { growX(); padBottom(8f) }) {
                    defaults { pad(5f); align("left"); growX() }
                    check("sort_default", "默认顺序", checked = curSort == "default", group = "mapSort")
                    check("sort_id", "按编号", checked = curSort == "id", group = "mapSort")
                    row()
                    check("sort_name", "按名称", checked = curSort == "name", group = "mapSort")
                    check("sort_size", "按尺寸大→小", checked = curSort == "size", group = "mapSort")
                }

                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()

                label("[accent]最小地图边长（0 表示不限）", align = "left", cell = { growX(); padBottom(4f) })
                row()
                slider(
                    id = "minSize",
                    min = 0f,
                    max = 600f,
                    step = 50f,
                    value = curMinSize.toFloat().coerceIn(0f, 600f),
                    label = "最小边长",
                    height = 42f,
                    cell = { growX(); padBottom(10f) },
                )

                row()
                check(
                    id = "includeBuiltin",
                    text = "在“全部”中包含原版内置地图",
                    checked = curIncludeBuiltin,
                    cell = { growX(); align("left"); padBottom(8f) },
                )

                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 6f)
                row()

                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    button("[green]应用筛选", icon = "ok", style = "defaultt", action = applyAct)
                    button("[yellow]重置条件", icon = "refresh", style = "flatBordert", action = resetAct)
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
            onCancel = { MenuV4Textures.clearActiveTextures(player) }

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

                // 顶部限宽容器（980dp：宽屏/桌面 4×3，中等屏 720dp 3×4，高密窄屏 480dp 2×6，纯竖向滚动零横滑）
                table(cell = { growX(); maxWidth(980f); padTop(4f); padLeft(6f); padRight(6f) }) {
                    if (MenuNav.peek(player) != null) {
                        breadcrumbBar("服务器地图")
                        row()
                    }
                    searchBar(
                        fieldId = "mapSearch",
                        value = curQuery,
                        hint = "搜索地图名 / 作者 / 编号...",
                        maxLength = 40,
                        onSubmit = submitSearch,
                        onClear = clearSearch,
                        onFilter = openFilter,
                        filterActive = curSort != "default" || curMinSize > 0 || includeBuiltin,
                        extraRight = {
                            imageButton(
                                icon = "link",
                                style = "clearNonei",
                                iconSize = 21f,
                                iconColor = MenuV4Theme.INFO,
                                cell = { size(42f); padLeft(2f) },
                            ) {
                                MenuV4Toast.openUri(player, "https://www.mindustry.top")
                            }
                        },
                        cell = { growX(); padBottom(4f) },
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
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                    divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
                }

                row()

                // 主结果区域：局部热更新目标；显式多行 responsiveGrid 彻底避免 ScrollPane 退化为单行横滑与上下大空洞
                region("mapsBody", align = "top", cell = { grow(); maxWidth(980f); padLeft(6f); padRight(6f) }) {
                    val activeMaps = computeFilteredMaps()
                    val totalPages = ((activeMaps.size + perPage - 1) / perPage).coerceAtLeast(1)
                    val safePage = curPage.coerceIn(1, totalPages)
                    curPage = safePage
                    val pageItems = activeMaps.drop((safePage - 1) * perPage).take(perPage)
                    val activeTexNames = if (enableMapPreviewStream) {
                        pageItems.mapNotNull { info ->
                            if (hasLocalMapFile(info) || remotePreviewUrl(info) != null) mapTextureName(info) else null
                        }
                    } else emptyList()
                    MenuV4Textures.setActiveTextures(player, activeTexNames)

                    val sep = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "  |  ")
                    val statusSummary = buildString {
                        append("[green]共 ").append(activeMaps.size).append(" 张地图[]")
                        if (curQuery.isNotBlank()) append(sep).append(MenuV4Theme.tint(MenuV4Theme.INFO, "“$curQuery”"))
                        if (curSort != "default") append(sep).append("[gold]排序: ").append(SORT_LABELS[curSort] ?: curSort).append("[]")
                        if (curMinSize > 0) append(sep).append("[gold]边长≥").append(curMinSize).append("[]")
                        append(sep).append(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "点卡片看详情与投票换图"))
                    }
                    label(statusSummary, align = "left", wrap = true, cell = { growX(); padTop(3f); padBottom(4f) })
                    row()

                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        if (pageItems.isEmpty()) {
                            val resetAllAct = action("map_empty_reset") {
                                curQuery = ""
                                curMode = "all"
                                curSort = "default"
                                curMinSize = 0
                                includeBuiltin = false
                                curPage = 1
                                selfMenu.refresh()
                            }
                            emptyState(
                                message = "[yellow]未找到符合条件的地图\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "可调整关键词、切换模式标签，或浏览“内置图”。")}",
                                icon = "map",
                                actionText = if (curQuery.isNotBlank() || curMode != "all" || curMinSize > 0) "重置筛选" else null,
                                onAction = resetAllAct,
                            )
                        } else {
                            // 每张图只触发一次流并注册一个具名动作，供 4/3/2 列断点分支安全共享
                            val cardActions = pageItems.associate { info ->
                                info.id to action("map_card_${info.id}") {
                                    openMapDetailModal(player, info, selfMenu)
                                }
                            }
                            val cardTextures = pageItems.associate { info ->
                                info.id to triggerMapPreviewStream(player, info, 160)
                            }
                            val gridTiers = listOf(
                                GridTier(minWidth = 960, columns = 4, itemWidth = 220f, pad = 5f),
                                GridTier(minWidth = 700, columns = 3, itemWidth = 212f, pad = 4f),
                                GridTier(minWidth = 0, columns = 2, itemWidth = 208f, pad = 4f),
                            )
                            responsiveGrid(pageItems, gridTiers) { info, tier ->
                                val streamedTex = cardTextures[info.id]
                                val thumbSize = when (tier.columns) {
                                    4 -> 148f
                                    3 -> 142f
                                    else -> 136f
                                }
                                val authorShort = mapAuthorLabel(info, 8)
                                val footerMeta = if (authorShort.isNotEmpty()) {
                                    "${mapSizeLabel(info)} · $authorShort"
                                } else {
                                    mapSizeLabel(info)
                                }
                                buttonTable(
                                    style = MenuV4Theme.SURFACE_CARD,
                                    margin = 7f,
                                    action = cardActions[info.id],
                                    cell = { width(tier.itemWidth) },
                                ) {
                                    table(cell = { growX(); padBottom(2f) }) {
                                        label(modeDisplayName(info.mode), align = "left", cell = { growX() })
                                        monoLabel(
                                            text = "#${info.id.toString().padStart(3, '0')}",
                                            color = MenuV4Theme.TEXT_SECONDARY,
                                            align = "right",
                                        )
                                    }
                                    row()
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, compactLabel(info.name, 17)),
                                        align = "center",
                                        cell = { growX(); height(24f); padBottom(4f) },
                                    )
                                    row()
                                    table(background = MenuV4Theme.SURFACE_INSET, margin = 4f, cell = { padBottom(4f) }) {
                                        if (streamedTex != null) {
                                            image(
                                                region = MenuV4Textures.netRegion(streamedTex),
                                                size = thumbSize,
                                                placeholder = "nomap",
                                                scaling = Scaling.fit,
                                            )
                                        } else {
                                            image(
                                                region = "nomap",
                                                size = thumbSize,
                                                scaling = Scaling.fit,
                                            )
                                        }
                                    }
                                    row()
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, footerMeta),
                                        align = "center",
                                        cell = { growX() },
                                    )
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
                        cell = { growX(); padTop(4f) },
                    )
                }
            }
        }
    }
}
