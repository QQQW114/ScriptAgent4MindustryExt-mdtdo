@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/menu", "称号菜单")
@file:Depends("wayzer/user/nameExt", "玩家名字前后缀")

package wayzer.user

import arc.util.Scaling
import cf.wayzer.placehold.PlaceHoldApi
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.RootCommands
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.emptyState
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.searchBar
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.PlayerTitleChangedEvent

private val GUEST_TITLE_CODE = "guest"
private val TITLES_PER_PAGE = 10
private val MAX_TITLE_CODE_LENGTH = 64
private val MAX_TITLE_DISPLAY_LENGTH = 80

private data class TitleDefinition(
    val code: String,
    val displayName: String,
    val description: String = "",
)

private data class TitleTarget(
    val uid: String,
    val name: String,
    val player: Player?,
)

private data class EquippedTitleCacheValue(
    val code: String?,
)

private val nameExt = contextScript<NameExt>()
private val titleDefinitions = ConcurrentHashMap<String, TitleDefinition>(
    mapOf(
        GUEST_TITLE_CODE to TitleDefinition(
            GUEST_TITLE_CODE,
            "[green][游客][]",
            "未绑定/游客默认称号"
        )
    )
)
private val missingTitleDefinitions = ConcurrentHashMap.newKeySet<String>()
private val ownedTitlesCache: Cache<String, Set<String>> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .build()
private val equippedTitleCache: Cache<String, EquippedTitleCacheValue> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .build()

private fun normalizeTitleCode(code: String): String? {
    val normalized = code.trim()
    if (normalized.isEmpty() || normalized.length > MAX_TITLE_CODE_LENGTH) return null
    if (normalized.any { it == '\n' || it == '\r' || it == '|' }) return null
    return normalized
}

private fun normalizeTitleDisplay(displayName: String): String {
    val trimmed = displayName.replace('\n', ' ').replace('\r', ' ').trim().take(MAX_TITLE_DISPLAY_LENGTH)
    if (trimmed.isEmpty()) return ""
    // 不含颜色/格式标记时自动补成标准“[称号]”样式，减少后续称号来源重复处理格式。
    return if ('[' !in trimmed && ']' !in trimmed) "[white][$trimmed][]" else trimmed
}

private fun playerUid(player: Player): String = PlayerData[player].id

private fun isGuest(player: Player?): Boolean =
    player != null && !PlayerData[player].authed

private fun isMainThread(): Boolean =
    Thread.currentThread().name == "HeadlessApplication"

private fun preloadTitleDefinitionAsync(code: String) {
    launch(Dispatchers.IO) {
        runCatching {
            val definition = MdtStorage.getTitleDefinition(code)?.let {
                TitleDefinition(it.code, it.displayName, it.description)
            }
            if (definition == null) {
                missingTitleDefinitions += code
            } else {
                titleDefinitions[code] = definition
                missingTitleDefinitions -= code
            }
        }
    }
}

private fun titleDefinition(code: String): TitleDefinition? {
    titleDefinitions[code]?.let { return it }
    if (code in missingTitleDefinitions) return null
    if (isMainThread()) {
        preloadTitleDefinitionAsync(code)
        return null
    }
    val definition = MdtStorage.getTitleDefinition(code)?.let {
        TitleDefinition(it.code, it.displayName, it.description)
    } ?: run {
        missingTitleDefinitions += code
        return null
    }
    titleDefinitions[code] = definition
    return definition
}

private fun titleDisplay(code: String): String =
    titleDefinition(code)?.displayName ?: normalizeTitleDisplay(code)

private fun titleDescription(code: String): String =
    titleDefinition(code)?.description.orEmpty()

private fun titleDisplayCached(code: String): String =
    titleDefinitions[code]?.displayName ?: normalizeTitleDisplay(code)

private fun emitTitleChanged(uids: Set<String>) {
    launch { PlayerTitleChangedEvent(uids).emitAsync() }
}

private fun runOnGameThread(block: () -> Unit) {
    if (isMainThread()) block() else launch(Dispatchers.game) { block() }
}

private fun refreshOnlineNames(uid: String) {
    runOnGameThread {
        Groups.player.forEach { player ->
            val data = PlayerData[player]
            if (data.id == uid || uid in data.ids) {
                with(nameExt) { player.updateName() }
            }
        }
    }
}

private fun upsertCustomTitleDefinition(code: String, displayName: String, description: String = ""): Boolean {
    val normalizedDisplay = normalizeTitleDisplay(displayName)
    val normalizedDescription = description.trim()
    val changed = MdtStorage.upsertTitleDefinition(code, normalizedDisplay, normalizedDescription)
    titleDefinitions[code] = TitleDefinition(code, normalizedDisplay, normalizedDescription)
    missingTitleDefinitions -= code
    return changed
}

private fun refreshOnlineNamesByEquippedTitle(code: String) {
    runOnGameThread {
        Groups.player.forEach { player ->
            val uid = playerUid(player)
            val selected = equippedTitleCache.getIfPresent(uid)?.code
            if (selected == code) {
                with(nameExt) { player.updateName() }
            }
        }
    }
}

fun registerTitleDefinition(code: String, displayName: String, description: String = ""): Boolean {
    val normalized = normalizeTitleCode(code) ?: return false
    titleDefinitions[normalized] = TitleDefinition(
        normalized,
        normalizeTitleDisplay(displayName),
        description.trim()
    )
    missingTitleDefinitions -= normalized
    return true
}

private fun invalidateTitleCache(uid: String) {
    ownedTitlesCache.invalidate(uid)
    equippedTitleCache.invalidate(uid)
}

private fun playerTitlePrefixCached(uid: String, player: Player? = null): String? {
    if (isGuest(player)) return titleDisplayCached(GUEST_TITLE_CODE)
    val selected = equippedTitleCache.getIfPresent(uid)?.code ?: return null
    if (ownedTitlesCache.getIfPresent(uid)?.contains(selected) == true) return titleDisplayCached(selected)
    return null
}

private fun prewarmTitleCache(player: Player) {
    val uid = playerUid(player)
    if (isGuest(player)) return
    launch(Dispatchers.IO) {
        val owned = MdtStorage.playerOwnedTitles(uid)
        val equipped = MdtStorage.getEquippedTitle(uid)?.let { normalizeTitleCode(it) }
        val definitions = buildList {
            equipped?.let { add(it) }
            owned.forEach { add(it) }
        }.distinct()
            .filter { !titleDefinitions.containsKey(it) && it !in missingTitleDefinitions }
            .map { code -> code to MdtStorage.getTitleDefinition(code) }
        ownedTitlesCache.put(uid, owned)
        equippedTitleCache.put(uid, EquippedTitleCacheValue(equipped))
        definitions.forEach { (code, definition) ->
            if (definition == null) missingTitleDefinitions += code
            else {
                titleDefinitions[code] = TitleDefinition(definition.code, definition.displayName, definition.description)
                missingTitleDefinitions -= code
            }
        }
        withContext(Dispatchers.game) {
            if (Groups.player.find { it === player } != null) with(nameExt) { player.updateName() }
        }
    }
}

fun playerOwnedTitleCodes(uid: String): Set<String> {
    ownedTitlesCache.getIfPresent(uid)?.let { return it }
    if (isMainThread()) {
        launch(Dispatchers.IO) {
            runCatching { ownedTitlesCache.put(uid, MdtStorage.playerOwnedTitles(uid)) }
        }
        return emptySet()
    }
    return MdtStorage.playerOwnedTitles(uid).also { ownedTitlesCache.put(uid, it) }
}

fun playerAvailableTitleCodes(uid: String, player: Player? = null): List<String> {
    if (isGuest(player)) return listOf(GUEST_TITLE_CODE)
    val result = linkedSetOf<String>()
    result += playerOwnedTitleCodes(uid)
    return result.toList()
}

fun playerEquippedTitleCode(uid: String, player: Player? = null): String? {
    if (isGuest(player)) return GUEST_TITLE_CODE
    val cached = equippedTitleCache.getIfPresent(uid)
    val selected = if (cached != null) {
        cached.code
    } else if (isMainThread()) {
        player?.let { prewarmTitleCache(it) }
        return null
    } else {
        MdtStorage.getEquippedTitle(uid)?.let { normalizeTitleCode(it) }.also {
            equippedTitleCache.put(uid, EquippedTitleCacheValue(it))
        }
    }
    val available = playerAvailableTitleCodes(uid, player)
    if (selected != null && selected in available) return selected
    if (selected != null && !isMainThread()) {
        MdtStorage.clearEquippedTitle(uid)
        equippedTitleCache.put(uid, EquippedTitleCacheValue(null))
    }
    return null
}

fun playerTitlePrefix(uid: String, player: Player? = null): String? =
    playerEquippedTitleCode(uid, player)?.let { titleDisplay(it) }

fun playerTitleName(uid: String, player: Player? = null): String? =
    playerEquippedTitleCode(uid, player)?.let { titleDisplay(it) }

fun grantTitle(uid: String, code: String, displayName: String = code, description: String = ""): Boolean {
    val normalized = normalizeTitleCode(code) ?: return false
    if (normalized == GUEST_TITLE_CODE) return false

    val dbDefinition = MdtStorage.getTitleDefinition(normalized)
    val shouldUpdateMetadata = !titleDefinitions.containsKey(normalized) &&
            (dbDefinition == null || displayName.trim() != code || description.isNotBlank())
    val metadataChanged = if (shouldUpdateMetadata) upsertCustomTitleDefinition(normalized, displayName, description) else false

    val changed = MdtStorage.grantTitle(uid, normalized, description.ifBlank { "script" })
    if (changed || metadataChanged) {
        invalidateTitleCache(uid)
        emitTitleChanged(setOf(uid))
        refreshOnlineNames(uid)
    }
    if (metadataChanged) refreshOnlineNamesByEquippedTitle(normalized)
    return changed
}

// For shop purchases: persist the entitlement and metadata in the caller's transaction.
fun storePurchasedTitleInTransaction(
    uid: String,
    code: String,
    displayName: String,
    description: String,
    replaceExisting: Boolean,
): Boolean {
    val normalized = normalizeTitleCode(code) ?: return false
    if (normalized == GUEST_TITLE_CODE) return false
    val added = MdtStorage.grantTitle(uid, normalized, description)
    if (!added && !replaceExisting) return false
    val updated = MdtStorage.upsertTitleDefinition(normalized, normalizeTitleDisplay(displayName), description.trim())
    return added || updated
}

fun onTitlePurchaseCommitted(uid: String, code: String, displayName: String, description: String) {
    registerTitleDefinition(code, displayName, description)
    invalidateTitleCache(uid)
    emitTitleChanged(setOf(uid))
    refreshOnlineNames(uid)
    refreshOnlineNamesByEquippedTitle(code)
}

fun revokeTitle(uid: String, code: String): Boolean {
    val normalized = normalizeTitleCode(code) ?: return false
    if (normalized == GUEST_TITLE_CODE) return false

    val changed = MdtStorage.revokeTitle(uid, normalized)
    if (changed) {
        invalidateTitleCache(uid)
        emitTitleChanged(setOf(uid))
        refreshOnlineNames(uid)
    }
    return changed
}

fun clearEquippedTitle(uid: String, player: Player? = null) {
    MdtStorage.clearEquippedTitle(uid)
    equippedTitleCache.put(uid, EquippedTitleCacheValue(null))
    if (player != null) runOnGameThread { with(nameExt) { player.updateName() } }
    else refreshOnlineNames(uid)
    emitTitleChanged(setOf(uid))
}

fun clearEquippedTitle(player: Player) {
    clearEquippedTitle(playerUid(player), player)
}

fun equipTitle(uid: String, code: String, player: Player? = null): Boolean {
    val normalized = normalizeTitleCode(code) ?: return false
    val available = if (player != null) playerAvailableTitleCodes(uid, player) else playerOwnedTitleCodes(uid).toList()
    if (normalized !in available) return false

    MdtStorage.setEquippedTitle(uid, normalized)
    equippedTitleCache.put(uid, EquippedTitleCacheValue(normalized))
    if (player != null) runOnGameThread { with(nameExt) { player.updateName() } }
    else refreshOnlineNames(uid)
    emitTitleChanged(setOf(uid))
    return true
}

fun equipTitle(player: Player, code: String): Boolean {
    return equipTitle(playerUid(player), code, player)
}

fun defineCustomTitle(code: String, displayName: String, description: String = ""): Boolean {
    val normalized = normalizeTitleCode(code) ?: return false
    if (normalized == GUEST_TITLE_CODE) return false
    val changed = upsertCustomTitleDefinition(normalized, displayName, description)
    if (changed) refreshOnlineNamesByEquippedTitle(normalized)
    return true
}

private fun resolveTitleTarget(text: String): TitleTarget {
    val data = PlayerData.findByShortId(text)
    val uid = data?.id ?: text
    val name = data?.player?.name ?: data?.name ?: text
    return TitleTarget(uid, name, data?.player)
}

private suspend fun showTitleMenu(player: Player) {
    val uid = playerUid(player)

    MenuV4.open(
        player = player,
        title = "称号面板",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var selectedPage by state(1, keyPrefix = "titleMenuPage")
        var searchQuery by state("", keyPrefix = "titleMenuSearch")

        val (currentCode, items, displayAndDesc) = withContext(Dispatchers.IO) {
            val cur = playerEquippedTitleCode(uid, player)
            val list = playerAvailableTitleCodes(uid, player)
            val meta = list.associateWith { code -> titleDisplay(code) to titleDescription(code) }
            Triple(cur, list, meta)
        }
        val guest = isGuest(player)
        val forcedTitle = runCatching {
            PlaceHoldApi.GlobalContext.resolveVarChild(player, "prefix.2randomFormTitle")
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it != "null" }
        }.getOrNull()

        if (items.size <= 8 && searchQuery.isNotEmpty()) {
            searchQuery = ""
        }

        val filteredItems = if (items.size > 8 && searchQuery.isNotBlank()) {
            val q = searchQuery.trim().lowercase()
            items.filter { code ->
                val (display, desc) = displayAndDesc[code] ?: (normalizeTitleDisplay(code) to "")
                val plainDisplay = MenuV4Theme.stripColorMarkup(display).lowercase()
                val plainDesc = MenuV4Theme.stripColorMarkup(desc).lowercase()
                q in code.lowercase() || q in plainDisplay || q in plainDesc
            }
        } else {
            items
        }

        ui {
            val openShopAct = action("title_open_shop") {
                MenuNav.push(player, "返回称号面板") {
                    launch(Dispatchers.game) { showTitleMenu(player) }
                }
                menu.close()
                launch(Dispatchers.game) { RootCommands.handleInput("/titleshop", player, "/") }
            }
            val unequipAct = action("title_unequip") {
                withContext(Dispatchers.IO) { clearEquippedTitle(player) }
                MenuV4Toast.info(
                    player,
                    if (guest) "[green]已取消手动佩戴称号；未绑定/游客默认仍会显示 [green][游客][]"
                    else "[green]已取消佩戴称号"
                )
                menu.refresh()
            }
            val searchSubmitAct = action("title_search_submit") { res ->
                searchQuery = res.string("title_search_field", "").trim()
                selectedPage = 1
                menu.refresh()
            }
            val searchClearAct = action("title_search_clear") {
                searchQuery = ""
                selectedPage = 1
                menu.refresh()
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                breadcrumbBar(
                    currentTitle = "称号面板",
                    rightContent = {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "称号商店"),
                            icon = "boxSmall",
                            placeholder = "box",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = openShopAct,
                            cell = { height(36f); minWidth(96f) },
                        )
                    },
                    cell = { growX(); padBottom(4f) },
                )
                row()
                table(cell = { growX(); padBottom(6f) }) {
                    image(
                        region = "whiteui",
                        height = 3f,
                        scaling = Scaling.stretch,
                        color = MenuV4Theme.ACCENT,
                        cell = { growX(); height(3f) },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX() }) {
                        table(align = "left", cell = { growX(); align("left") }) {
                            table(align = "left", cell = { growX(); align("left") }) {
                                if (currentCode != null) {
                                    pillTag(
                                        text = "${titleDisplay(currentCode)}[]",
                                        bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                        accentBarColor = MenuV4Theme.ACCENT,
                                        padH = 8f,
                                        padV = 3f,
                                    )
                                } else {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未佩戴称号"),
                                        bgColor = MenuV4Theme.PILL_MUTED_BG,
                                        padH = 8f,
                                        padV = 3f,
                                    )
                                }
                                label(
                                    text = "[#b6beca]拥有 [white]${items.size}[#b6beca] 个称号[]",
                                    align = "left",
                                    cell = { padLeft(4f); growX() },
                                )
                            }
                            row()
                            label(
                                text = "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "预览：")}[white]${player.name}[]",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(5f) },
                            )
                            if (forcedTitle != null) {
                                row()
                                pillTag(
                                    text = "[#d7bcff]随机形态头衔：${forcedTitle}[] [lightgray]（与正式称号独立）[]",
                                    bgColor = MenuV4Theme.PILL_EPIC_BG,
                                    accentBarColor = MenuV4Theme.EPIC,
                                    padH = 8f,
                                    padV = 3f,
                                    cell = { padTop(5f); align("left") },
                                )
                            }
                            if (guest) {
                                row()
                                label(
                                    text = "[#7e8796]未绑定/游客默认仍显示 [green][游客][#7e8796]，绑定后可完全隐藏头衔[]",
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); padTop(4f) },
                                )
                            }
                        }
                        iconTextButton(
                            text = if (currentCode == null) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "卸下称号") else "卸下称号",
                            icon = "cancelSmall",
                            placeholder = "cancel",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = if (currentCode == null) MenuV4Theme.TEXT_MUTED else MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            disabled = (currentCode == null),
                            action = unequipAct,
                            cell = { height(38f); minWidth(104f); padLeft(10f); align("right") },
                        )
                    }
                }
                if (items.size > 8) {
                    row()
                    searchBar(
                        fieldId = "title_search_field",
                        value = searchQuery,
                        hint = "搜索称号名称或说明（回车提交）...",
                        onSubmit = searchSubmitAct,
                        onClear = searchClearAct,
                        cell = { growX(); padBottom(4f) },
                    )
                }
            }

            row()

            region(
                id = "titleBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) },
            ) {
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    val totalPage = maxOf(1, (filteredItems.size + TITLES_PER_PAGE - 1) / TITLES_PER_PAGE)
                    val curPage = selectedPage.coerceIn(1, totalPage)
                    selectedPage = curPage
                    val start = (curPage - 1) * TITLES_PER_PAGE
                    val pageItems = filteredItems.drop(start).take(TITLES_PER_PAGE)

                    val itemActions = pageItems.mapIndexed { idx, code ->
                        action("title_item_$idx") {
                            val ok = withContext(Dispatchers.IO) { equipTitle(player, code) }
                            if (ok) {
                                val display = displayAndDesc[code]?.first ?: withContext(Dispatchers.IO) { titleDisplay(code) }
                                MenuV4Toast.info(player, "[green]已佩戴称号：${display}[]")
                            } else {
                                MenuV4Toast.info(player, "[red]你暂未拥有该称号或该称号不可用[]")
                            }
                            menu.refresh()
                        }
                    }
                    val prevAct = action("title_page_prev") {
                        if (curPage > 1) {
                            selectedPage = curPage - 1
                            menu.updateRegion("titleBody")
                        }
                    }
                    val nextAct = action("title_page_next") {
                        if (curPage < totalPage) {
                            selectedPage = curPage + 1
                            menu.updateRegion("titleBody")
                        }
                    }

                    responsiveListColumn(
                        desktopWidth = 780f,
                        mediumWidth = null,
                        compactWidth = 420f,
                        desktopBp = 820,
                    ) {
                        if (items.isEmpty()) {
                            emptyState(
                                message = "[yellow]你暂未拥有任何正式称号\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "前往称号商店挑选或自定义你的专属称号。")}",
                                icon = "star",
                                actionText = "前往称号商店",
                                onAction = openShopAct,
                            )
                        } else if (filteredItems.isEmpty()) {
                            emptyState(
                                message = "[yellow]未找到匹配的称号\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "尝试更换关键词，或清空搜索查看全部称号。")}",
                                icon = "zoom",
                                actionText = "清空搜索",
                                onAction = searchClearAct,
                            )
                        } else {
                            pageItems.forEachIndexed { idx, code ->
                                val isEquipped = code == currentCode
                                val display = titleDisplay(code)
                                val description = titleDescription(code)
                                val itemAct = itemActions[idx]
                                buttonTable(
                                    style = if (isEquipped) MenuV4Theme.SURFACE_CARD else "flatBordert",
                                    margin = 0f,
                                    action = itemAct,
                                    cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT); padBottom(MenuV4Theme.ROW_GAP) },
                                ) {
                                    image(
                                        region = "whiteui",
                                        width = if (isEquipped) 4f else 3f,
                                        scaling = Scaling.stretch,
                                        color = if (isEquipped) MenuV4Theme.ACCENT else MenuV4Theme.DIVIDER_SUBTLE,
                                        cell = { fillY() },
                                    )
                                    table(align = "left", cell = { growX(); pad(8f, 10f); align("left") }) {
                                        table(align = "left", cell = { growX(); align("left") }) {
                                            table(align = "left", cell = { growX() }) {
                                                pillTag(
                                                    text = "${display}[]",
                                                    bgColor = if (isEquipped) MenuV4Theme.PILL_ACCENT_BG else MenuV4Theme.PILL_MUTED_BG,
                                                    accentBarColor = if (isEquipped) MenuV4Theme.ACCENT else null,
                                                    padH = 8f,
                                                    padV = 2f,
                                                    cell = { align("left") },
                                                )
                                                space(growX = true)
                                            }
                                            if (description.isNotBlank()) {
                                                row()
                                                label(
                                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, description),
                                                    align = "left",
                                                    wrap = true,
                                                    cell = { growX(); padTop(4f) },
                                                )
                                            }
                                        }
                                        if (isEquipped) {
                                            pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "佩戴中"),
                                                bgColor = "#163320e0",
                                                accentBarColor = MenuV4Theme.SUCCESS,
                                                padH = 8f,
                                                padV = 3f,
                                                cell = { padLeft(8f); align("right") },
                                            )
                                        } else {
                                            label(
                                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "点击佩戴"),
                                                align = "right",
                                                cell = { padLeft(8f); align("right") },
                                            )
                                        }
                                    }
                                }
                                row()
                            }

                            if (totalPage > 1) {
                                pagerBar(
                                    page = curPage,
                                    totalPages = totalPage,
                                    onPrev = prevAct,
                                    onNext = nextAct,
                                    extraText = "共 ${filteredItems.size} 个",
                                    cell = { growX(); padTop(4f) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

registerVarForType<Player>().apply {
    registerChild("prefix.1title", "玩家正式称号") {
        playerTitlePrefixCached(playerUid(it), it)
    }
}

listen<EventType.PlayerJoin> {
    prewarmTitleCache(it.player)
}

listen<EventType.PlayerLeave> {
    invalidateTitleCache(playerUid(it.player))
    invalidateTitleCache(it.player.uuid())
}

command("title", "打开称号面板") {
    aliases = listOf("称号", "titles")
    attr(ClientOnly)
    body {
        showTitleMenu(player!!)
    }
}

command("playertitle", "管理指令：查看/授予/撤销玩家称号") {
    usage = "<玩家id/3位id> [list|grant|revoke|equip|clear] [code] [显示名]"
    permission = "wayzer.admin.playerTitle"
    aliases = listOf("titleadmin", "givetitle", "称号管理")
    body {
        if (arg.isEmpty()) replyUsage()

        val target = resolveTitleTarget(arg[0])
        val op = arg.getOrNull(1)?.lowercase() ?: "list"

        when (op) {
            "list", "查看" -> {
                val (ownedText, currentTitleText) = withContext(Dispatchers.IO) {
                    val ownedList = playerOwnedTitleCodes(target.uid)
                        .joinToString(", ") { "${it}:${titleDisplay(it)}" }
                        .ifBlank { "无" }
                    val current = playerTitleName(target.uid, target.player) ?: "暂无"
                    ownedList to current
                }
                returnReply(
                    """
                        |[cyan]玩家：[white]${target.name}
                        |[cyan]UID：[white]${target.uid}
                        |[cyan]当前称号：[white]$currentTitleText
                        |[cyan]拥有称号：[white]$ownedText
                    """.trimMargin().with()
                )
            }
            "grant", "give", "add", "给予", "授予" -> {
                if (arg.size < 3) replyUsage()
                val code = arg[2]
                val display = arg.drop(3).joinToString(" ").ifBlank { code }
                val (changed, titleText) = withContext(Dispatchers.IO) {
                    val ok = grantTitle(target.uid, code, display)
                    ok to titleDisplay(normalizeTitleCode(code) ?: code)
                }
                val status = if (changed) "[green]已授予" else "[yellow]目标已拥有或称号代码无效："
                reply("$status [white]${target.name}[] -> $titleText".with())
                if (changed) {
                    target.player?.sendMessage("[green]你获得了称号：$titleText")
                }
            }
            "revoke", "remove", "del", "撤销", "移除" -> {
                if (arg.size < 3) replyUsage()
                val code = arg[2]
                val changed = withContext(Dispatchers.IO) { revokeTitle(target.uid, code) }
                val status = if (changed) "[green]已撤销" else "[yellow]目标没有该称号或称号代码无效："
                reply("$status [white]${target.name}[] -> [white]$code".with())
            }
            "equip", "wear", "佩戴" -> {
                if (arg.size < 3) replyUsage()
                val rawCode = arg[2]
                val (ok, titleText) = withContext(Dispatchers.IO) {
                    val equipped = equipTitle(target.uid, rawCode, target.player)
                    equipped to (if (equipped) titleDisplay(normalizeTitleCode(rawCode) ?: rawCode) else "")
                }
                if (!ok) {
                    returnReply("[red]目标暂未拥有该称号或称号不可用".with())
                }
                reply("[green]已让 [white]{name}[green] 佩戴称号：{title}".with(
                    "name" to target.name,
                    "title" to titleText
                ))
            }
            "clear", "none", "off", "取消", "清除" -> {
                withContext(Dispatchers.IO) { clearEquippedTitle(target.uid, target.player) }
                reply("[green]已清除 [white]{name}[green] 的佩戴称号".with("name" to target.name))
            }
            else -> replyUsage()
        }
    }
}

command("titledef", "管理指令：定义/更新一个称号显示名") {
    usage = "<code> <显示名>"
    permission = "wayzer.admin.playerTitle"
    aliases = listOf("deftitle", "定义称号")
    body {
        if (arg.size < 2) replyUsage()
        val code = arg[0]
        val display = arg.drop(1).joinToString(" ")
        val (ok, displayText) = withContext(Dispatchers.IO) {
            val saved = defineCustomTitle(code, display)
            saved to (if (saved) titleDisplay(normalizeTitleCode(code) ?: code) else "")
        }
        if (!ok) {
            returnReply("[red]称号代码无效或为系统保留代码".with())
        }
        reply("[green]已定义/更新称号：[white]{code}[] -> {display}".with(
            "code" to code,
            "display" to displayText
        ))
    }
}

PermissionApi.registerDefault("wayzer.admin.playerTitle", group = "@admin")

