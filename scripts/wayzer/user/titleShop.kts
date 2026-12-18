@file:Depends("wayzer/user/shopList", "商店列表入口")
@file:Depends("wayzer/user/shopCore", "通用商店核心")
@file:Depends("wayzer/user/playerTitle", "称号系统")
@file:Depends("coreMindustry/menu", "称号商店菜单")

package wayzer.user

import arc.util.Scaling
import arc.util.Strings
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.emptyState
import coreMindustry.lib.game
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import wayzer.user.ShopList.ShopTabContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.lang.Integer.toUnsignedString

private object TitleShopConfig {
    const val TITLE_SHOP_CODE = "title"
    const val CUSTOM_TITLE_PREFIX = "custom:"
    const val MAX_SHOP_ITEM_ID_LENGTH = 32
    const val MAX_CUSTOM_TITLE_RAW_LENGTH = 80
}

private val shopList = contextScript<ShopList>()
private val shopCore = contextScript<ShopCore>()
private val playerTitle = contextScript<PlayerTitle>()

private data class TitleShopItemView(
    val record: MdtStorage.TitleShopItemRecord,
    val isCustom: Boolean,
    val isOwned: Boolean,
    val meetsRequirements: Boolean,
)

private data class TitleShopSnapshot(
    val items: List<TitleShopItemView>,
)

private data class PresetTitleShopItem(
    val id: String,
    val titleContent: String,
    val price: Int,
    val requiredLevelCode: String,
    val requiredRecognitions: Int = 0,
)

private suspend fun <T> db(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private val TITLE_SHOP_CACHE_TTL_MILLIS = 60_000L

private data class TitleShopItemsCacheEntry(
    val items: List<MdtStorage.TitleShopItemRecord>,
    val loadedAt: Long,
)

private val titleShopItemsCache = mutableMapOf<Boolean, TitleShopItemsCacheEntry>()

private val presetItems = listOf(
    PresetTitleShopItem("1", "custom:7", 50, "3+"),
    PresetTitleShopItem("2", "custom:20", 500, "3+"),
    PresetTitleShopItem("3", "[gold]富可敌国", 1000, "2"),
    PresetTitleShopItem("4", "百尺竿头", 100, "1"),
    PresetTitleShopItem("5", "[pink]指导顾问", 10, "2", 10),
    PresetTitleShopItem("6", "[green]受人敬仰", 10, "2", 20),
    PresetTitleShopItem("7", "[gold]无所不知", 1, "3", 30),
    PresetTitleShopItem("8", "[gold]元气满满", 1, "3", 20),
)

private fun normalizeItemId(id: String): String? {
    val fixed = id.trim()
    if (fixed.isEmpty() || fixed.length > TitleShopConfig.MAX_SHOP_ITEM_ID_LENGTH) return null
    if (fixed.any { it.isWhitespace() || it == '|' }) return null
    return fixed
}

private fun customLimit(titleContent: String): Int? {
    if (!titleContent.lowercase().startsWith(TitleShopConfig.CUSTOM_TITLE_PREFIX)) return null
    return titleContent.substringAfter(':').toIntOrNull()?.takeIf { it in 1..20 }
}

private fun isCustomItem(item: MdtStorage.TitleShopItemRecord): Boolean = customLimit(item.titleContent) != null

private fun titleShopDisplayName(item: MdtStorage.TitleShopItemRecord): String {
    val limit = customLimit(item.titleContent)
    return if (limit != null) "自定义称号（限制${limit}字符）" else item.titleContent
}

private fun itemRequirementText(item: MdtStorage.TitleShopItemRecord): String = with(shopCore) {
    shopRequirementText(item.price, item.requiredLevelCode, item.requiredRecognitions)
}

private fun clearTitleShopCache() {
    titleShopItemsCache.clear()
}

private fun loadSortedItems(includeDisabled: Boolean = false, forceRefresh: Boolean = false): List<MdtStorage.TitleShopItemRecord> {
    val now = System.currentTimeMillis()
    val cached = titleShopItemsCache[includeDisabled]
    if (!forceRefresh && cached != null && now - cached.loadedAt <= TITLE_SHOP_CACHE_TTL_MILLIS) {
        return cached.items
    }
    val items = MdtStorage.titleShopItems(includeDisabled).sortedWith(
        compareBy<MdtStorage.TitleShopItemRecord> { it.id.toIntOrNull() ?: Int.MAX_VALUE }
            .thenBy { it.id }
    )
    titleShopItemsCache[includeDisabled] = TitleShopItemsCacheEntry(items, now)
    return items
}

private fun sortedItems(includeDisabled: Boolean = false): List<MdtStorage.TitleShopItemRecord> =
    loadSortedItems(includeDisabled)

private fun fixedTitleCode(itemId: String): String = "shop_${itemId.replace(Regex("[^A-Za-z0-9_\\-]"), "_")}".take(64)

private fun customTitleCode(uid: String): String {
    val uidPart = toUnsignedString(uid.hashCode(), 36)
    val timePart = java.lang.Long.toString(System.currentTimeMillis(), 36)
    return "shop_custom_${uidPart}_${timePart}".take(64)
}

private fun validateCustomTitle(input: String, limit: Int): String? {
    val fixed = input.replace('\n', ' ').replace('\r', ' ').trim()
    if (fixed.isEmpty()) return null
    if ('|' in fixed) return null
    if (fixed.length > TitleShopConfig.MAX_CUSTOM_TITLE_RAW_LENGTH) return null
    val visible = Strings.stripColors(fixed).trim()
    if (visible.isEmpty()) return null
    if (visible.length > limit) return null
    return fixed
}

private fun seedPresetItemsIfEmpty() {
    if (!MdtStorage.titleShopIsEmpty()) return
    presetItems.forEach {
        MdtStorage.upsertTitleShopItem(
            it.id,
            it.titleContent,
            it.price,
            it.requiredLevelCode,
            it.requiredRecognitions,
            enabled = true,
        )
    }
    clearTitleShopCache()
}

private suspend fun openCustomTitleModal(
    player: Player,
    item: MdtStorage.TitleShopItemRecord,
    limit: Int,
): String? {
    var submitted: String? = null
    MenuV4.openModal(
        player = player,
        title = "自定义称号",
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("tshop_custom_submit") { res ->
                val raw = res.string("custom_title_input").orEmpty()
                val fixed = validateCustomTitle(raw, limit)
                if (fixed == null) {
                    MenuV4Toast.info(
                        player,
                        "[red]自定义称号格式不正确：不能为空，不能包含 |，可见字符不能超过 ${limit} 个",
                    )
                    return@action
                }
                submitted = fixed
                selfModal.close()
            }
            val cancelAct = action("tshop_custom_cancel") {
                selfModal.close()
            }
            responsiveModal(
                desktopWidth = 480f,
                compactWidth = 408f,
                breakpoint = 520,
                margin = 14f,
            ) {
                label(
                    text = MenuV4Theme.tint(
                        MenuV4Theme.TEXT_SECONDARY,
                        "请输入自定义称号（支持颜色标签，例如 [gold]大佬[]）。\n可见字符限制：${limit} 字，禁止包含 |。\n费用：${itemRequirementText(item)}（确认购买后才会扣除 MDC）。",
                    ),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(10f) },
                )
                row()
                field(
                    id = "custom_title_input",
                    hint = "输入自定义称号（最多 ${limit} 个可见字符，回车确认）...",
                    maxLength = TitleShopConfig.MAX_CUSTOM_TITLE_RAW_LENGTH,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "下一步"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.ACCENT,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
    return submitted
}

private suspend fun executeTitlePurchase(
    player: Player,
    item: MdtStorage.TitleShopItemRecord,
    customTitleContent: String? = null,
): Boolean {
    val uid = PlayerData[player].id
    val requirementError = db {
        with(shopCore) {
            checkShopRequirements(player, item.price, item.requiredLevelCode, item.requiredRecognitions)
        }
    }
    if (requirementError != null) {
        MenuV4Toast.info(player, "[red]无法购买：$requirementError")
        player.sendMessage("[red]无法购买：$requirementError")
        return false
    }
    val itemName = titleShopDisplayName(item)
    val limit = customLimit(item.titleContent)
    val titleCode: String
    val titleContent: String
    if (limit != null) {
        val resolved = customTitleContent ?: return false
        titleContent = resolved
        titleCode = customTitleCode(uid)
    } else {
        titleContent = item.titleContent
        titleCode = fixedTitleCode(item.id)
        val alreadyOwned = db { titleCode in with(playerTitle) { playerOwnedTitleCodes(uid) } }
        if (alreadyOwned) {
            MenuV4Toast.info(player, "[yellow]你已经拥有该称号，无需重复购买")
            player.sendMessage("[yellow]你已经拥有该称号，无需重复购买")
            return false
        }
    }

    val source = "称号商店：${item.id}"
    val purchased = with(shopCore) {
        completeShopPurchase(player, uid, TitleShopConfig.TITLE_SHOP_CODE, item.id, itemName, item.price) { accountUid ->
            with(playerTitle) {
                storePurchasedTitleInTransaction(accountUid, titleCode, titleContent, source, replaceExisting = limit != null)
            }
        }
    }
    if (!purchased) return false
    with(playerTitle) { onTitlePurchaseCommitted(uid, titleCode, titleContent, source) }
    MenuV4Toast.info(player, "[green]已获得称号：${titleContent}[]")
    player.sendMessage("[green]已获得称号：[white]${titleContent}[]，可在 [gold]/title[] 中佩戴")
    return true
}

private suspend fun handleTitleItemClick(ctx: ShopTabContext, view: TitleShopItemView) {
    val player = ctx.player
    val item = view.record
    if (view.isOwned) {
        MenuV4Toast.info(player, "[yellow]你已拥有该称号，可前往 /title 佩戴")
        return
    }

    val requirementError = db {
        with(shopCore) {
            checkShopRequirements(player, item.price, item.requiredLevelCode, item.requiredRecognitions)
        }
    }
    if (requirementError != null) {
        MenuV4Toast.info(player, "[red]无法购买：$requirementError")
        player.sendMessage("[red]无法购买：$requirementError")
        return
    }

    val limit = customLimit(item.titleContent)
    if (limit != null) {
        val customContent = openCustomTitleModal(player, item, limit) ?: return
        val confirmed = MenuV4.confirm(
            player = player,
            title = "确认购买自定义称号",
            message = "[#f2f4f8]称号预览：${customContent}[]\n\n[lightgray]确认花费 [gold]${item.price} MDC[] 购买并生成该自定义称号？",
        )
        if (!confirmed) return
        executeTitlePurchase(player, item, customContent)
        ctx.refreshAll()
        return
    }

    val confirmed = MenuV4.confirm(
        player = player,
        title = "确认购买称号",
        message = "[#f2f4f8]称号：${item.titleContent}[]\n\n[lightgray]需求：${itemRequirementText(item)}\n确认购买该称号？",
    )
    if (!confirmed) return
    executeTitlePurchase(player, item)
    ctx.refreshAll()
}

private suspend fun prepareTitleShopTab(ctx: ShopTabContext) {
    val forceRefresh = (ctx.tabState.remove("forceRefresh") as? Boolean) == true
    val data = PlayerData[ctx.player]
    val uid = data.id
    val authed = data.authed && uid.startsWith("account:")
    val snapshot = db {
        val items = loadSortedItems(includeDisabled = false, forceRefresh = forceRefresh).filter { it.enabled }
        val ownedCodes = if (authed) with(playerTitle) { playerOwnedTitleCodes(uid) } else emptySet()
        val views = items.map { item ->
            val custom = isCustomItem(item)
            val owned = !custom && (fixedTitleCode(item.id) in ownedCodes)
            val meets = if (owned) {
                true
            } else {
                with(shopCore) {
                    checkShopRequirements(ctx.player, item.price, item.requiredLevelCode, item.requiredRecognitions) == null
                }
            }
            TitleShopItemView(
                record = item,
                isCustom = custom,
                isOwned = owned,
                meetsRequirements = meets,
            )
        }
        TitleShopSnapshot(items = views)
    }
    ctx.tabState["snapshot"] = snapshot
}

private fun UiContainerScope.renderTitleShopTab(ctx: ShopTabContext) {
    val snapshot = ctx.tabState["snapshot"] as? TitleShopSnapshot ?: TitleShopSnapshot(emptyList())
    val items = snapshot.items

    val openTitlePanelAct = action("tshop_open_title_panel") {
        MenuNav.push(ctx.player, "返回称号商店") {
            launch(Dispatchers.game) { openTitleShop(ctx.player) }
        }
        ctx.menu.close()
        launch(Dispatchers.game) { RootCommands.handleInput("/title", ctx.player, "/") }
    }
    val refreshTabAct = action("tshop_refresh") {
        ctx.tabState["forceRefresh"] = true
        ctx.refreshAll()
    }
    val itemActions = LinkedHashMap<String, MenuV4Action>(items.size)
    items.forEach { view ->
        itemActions[view.record.id] = action("tshop_item_${view.record.id}") {
            handleTitleItemClick(ctx, view)
        }
    }

    table(cell = { growX(); padTop(2f); padBottom(4f) }) {
        accentGroupHeading(
            text = "限定与自定义称号",
            accentColor = MenuV4Theme.ACCENT,
            rightHint = "点击预览与购买",
            padTop = 0f,
            padBottom = 0f,
            cell = { growX(); align("left") },
        )
        iconTextButton(
            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "前往称号面板"),
            icon = "star",
            iconSize = 18f,
            iconGap = 6f,
            iconColor = MenuV4Theme.ACCENT,
            style = "flatBordert",
            padV = 4f,
            padH = 10f,
            action = openTitlePanelAct,
            cell = { height(34f); padLeft(8f); align("right") },
        )
    }
    row()

    pane(style = "smallPane", align = "top", cell = { grow() }) {
        responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) {
            if (items.isEmpty()) {
                emptyState(
                    message = "[yellow]当前暂无称号商品。",
                    icon = "star",
                    actionText = "刷新",
                    onAction = refreshTabAct,
                )
            } else {
                val spotlightCustomId = items.firstOrNull { it.isCustom && it.meetsRequirements }?.record?.id
                    ?: items.firstOrNull { it.isCustom }?.record?.id
                items.forEachIndexed { idx, view ->
                    if (idx > 0) row()
                    val item = view.record
                    val isSpotlightCustom = item.id == spotlightCustomId
                    val itemAct = itemActions[item.id]
                    val cardStyle = if (isSpotlightCustom || (!view.isOwned && view.meetsRequirements)) MenuV4Theme.SURFACE_CARD else "flatBordert"
                    val stripeColor = when {
                        view.isOwned -> MenuV4Theme.SUCCESS
                        isSpotlightCustom -> MenuV4Theme.ACCENT
                        !view.meetsRequirements -> MenuV4Theme.DIVIDER_SUBTLE
                        view.isCustom -> MenuV4Theme.ACCENT
                        else -> MenuV4Theme.INFO
                    }
                    val statusLabel = when {
                        view.isOwned -> "已拥有"
                        !view.meetsRequirements -> "未满足"
                        view.isCustom -> "自定义"
                        else -> "可购买"
                    }
                    val statusColor = when {
                        view.isOwned -> MenuV4Theme.SUCCESS
                        !view.meetsRequirements -> MenuV4Theme.TEXT_MUTED
                        view.isCustom -> MenuV4Theme.ACCENT
                        else -> MenuV4Theme.INFO
                    }
                    val statusBg = when {
                        view.isOwned -> "#162e20e0"
                        !view.meetsRequirements -> MenuV4Theme.PILL_MUTED_BG
                        view.isCustom -> MenuV4Theme.PILL_ACCENT_BG
                        else -> MenuV4Theme.PILL_INFO_BG
                    }
                    val statusBar = when {
                        view.isOwned -> MenuV4Theme.SUCCESS
                        !view.meetsRequirements -> null
                        view.isCustom -> MenuV4Theme.ACCENT
                        else -> MenuV4Theme.INFO
                    }
                    val titlePillText = if (view.isCustom) {
                        MenuV4Theme.tint(
                            if (view.meetsRequirements) MenuV4Theme.ACCENT else MenuV4Theme.TEXT_SECONDARY,
                            titleShopDisplayName(item),
                        )
                    } else {
                        "[#f2f4f8]${item.titleContent}[]"
                    }
                    val titlePillBg = if (view.isCustom) MenuV4Theme.PILL_ACCENT_BG else MenuV4Theme.BADGE_BG
                    val titlePillBar = if (view.isCustom) MenuV4Theme.ACCENT else null

                    buttonTable(
                        style = cardStyle,
                        margin = 0f,
                        action = itemAct,
                        cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
                    ) {
                        image(
                            region = "whiteui",
                            width = 4f,
                            scaling = Scaling.stretch,
                            color = stripeColor,
                            cell = { width(4f); fillY() },
                        )
                        table(align = "left", cell = { growX(); pad(9f, 10f); align("left") }) {
                            table(align = "left", cell = { growX() }) {
                                if (isSpotlightCustom) {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "推荐"),
                                        bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                        padH = 6f,
                                        padV = 1f,
                                        cell = { padRight(6f) },
                                    )
                                }
                                pillTag(
                                    text = titlePillText,
                                    bgColor = titlePillBg,
                                    accentBarColor = titlePillBar,
                                    padH = 8f,
                                    padV = 2f,
                                )
                                label(
                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#${item.id}"),
                                    align = "left",
                                    cell = { padLeft(6f); growX() },
                                )
                                pillTag(
                                    text = MenuV4Theme.tint(statusColor, statusLabel),
                                    bgColor = statusBg,
                                    accentBarColor = statusBar,
                                    padH = 7f,
                                    padV = 2f,
                                    cell = { padLeft(6f); align("right") },
                                )
                            }
                            row()
                            label(
                                text = MenuV4Theme.tint(
                                    if (view.isOwned || !view.meetsRequirements) MenuV4Theme.TEXT_MUTED else MenuV4Theme.TEXT_SECONDARY,
                                    itemRequirementText(item),
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(4f) },
                            )
                        }
                    }
                }
            }
        }
    }
}

private suspend fun openTitleShop(player: Player, forceRefresh: Boolean = false) {
    with(shopList) {
        openShopHub(
            player = player,
            initialTab = TitleShopConfig.TITLE_SHOP_CODE,
            initialState = mapOf("forceRefresh" to forceRefresh),
        )
    }
}

private fun listItemsText(includeDisabled: Boolean = true, forceRefresh: Boolean = false): String {
    return loadSortedItems(includeDisabled, forceRefresh).joinToString("\n") { item ->
        val status = if (item.enabled) "启用" else "禁用"
        "${item.id}. ${titleShopDisplayName(item)} / ${itemRequirementText(item)} / $status"
    }.ifBlank { "无" }
}

onEnable {
    launch(Dispatchers.IO) { seedPresetItemsIfEmpty() }
    with(shopList) {
        registerShopTab(
            code = TitleShopConfig.TITLE_SHOP_CODE,
            name = "称号商店",
            description = "使用MDC购买限定与自定义称号",
            command = "/titleshop",
            icon = "star",
            accentColor = MenuV4Theme.ACCENT,
            order = 20,
            prepare = { ctx -> prepareTitleShopTab(ctx) },
            render = { ctx -> renderTitleShopTab(ctx) },
        )
    }
}

onDisable {
    with(shopList) { unregisterShop(TitleShopConfig.TITLE_SHOP_CODE) }
}

command("titleshop", "打开称号商店") {
    aliases = listOf("称号商店")
    attr(ClientOnly)
    body { openTitleShop(player!!) }
}

command("titleshopadmin", "管理指令：管理称号商店商品") {
    usage = "list | set <商品id> <称号内容|custom:长度> <售价> <等级要求> [认可要求] | del <商品id> | seed"
    aliases = listOf("tshopadmin", "称号商店管理")
    permission = "wayzer.admin.titleShop"
    body {
        val op = arg.getOrNull(0)?.lowercase() ?: "list"
        when (op) {
            "list", "查看" -> reply("[cyan]称号商店商品：\n[white]${db { listItemsText(forceRefresh = true) }}".with())
            "set", "add", "设置", "添加" -> {
                if (arg.size < 5) replyUsage()
                val itemId = normalizeItemId(arg[1]) ?: returnReply("[red]商品id非法：不能为空，不能含空格或 |，最长 ${TitleShopConfig.MAX_SHOP_ITEM_ID_LENGTH} 字符".with())
                val titleContent = arg[2].trim()
                if (titleContent.isEmpty()) returnReply("[red]称号内容不能为空；自定义称号商品请使用 custom:7 这类格式".with())
                customLimit(titleContent)?.let { } ?: run {
                    if (titleContent.lowercase().startsWith(TitleShopConfig.CUSTOM_TITLE_PREFIX)) {
                        returnReply("[red]自定义称号商品格式错误，请使用 custom:7 或 custom:20，范围 1..20".with())
                    }
                }
                val price = arg[3].toIntOrNull()?.takeIf { it >= 0 } ?: returnReply("[red]售价必须是非负整数".with())
                val level = with(shopCore) { normalizeShopLevelCode(arg[4]) }
                    ?: returnReply("[red]等级要求错误，请使用 0/1/2/3/3+/3++/4".with())
                val recognitions = if (arg.size >= 6) arg[5].toIntOrNull()?.takeIf { it >= 0 } ?: returnReply("[red]认可数要求必须是非负整数".with()) else 0
                val changed = db {
                    MdtStorage.upsertTitleShopItem(itemId, titleContent, price, level, recognitions, enabled = true)
                }
                clearTitleShopCache()
                val message = (if (changed) "[green]已保存称号商品" else "[yellow]商品无变化") +
                        "\n[cyan]${itemId}. ${titleContent} / ${with(shopCore) { shopRequirementText(price, level, recognitions) }}"
                reply(message.with())
            }
            "del", "delete", "remove", "删除" -> {
                if (arg.size < 2) replyUsage()
                val itemId = normalizeItemId(arg[1]) ?: returnReply("[red]商品id非法".with())
                val removed = db { MdtStorage.deleteTitleShopItem(itemId) }
                if (removed) clearTitleShopCache()
                reply(if (removed) "[green]已删除称号商品：$itemId".with() else "[yellow]未找到称号商品：$itemId".with())
            }
            "seed", "preset", "预设" -> {
                db {
                    presetItems.forEach {
                        MdtStorage.upsertTitleShopItem(it.id, it.titleContent, it.price, it.requiredLevelCode, it.requiredRecognitions, enabled = true)
                    }
                }
                clearTitleShopCache()
                reply("[green]已写入/覆盖称号商店预设商品".with())
            }
            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("wayzer.admin.titleShop", group = "@admin")
