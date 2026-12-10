@file:Depends("coreMindustry/menu", "商店中心菜单")
@file:Depends("wayzer/user/trustPoint", "商店余额展示")
@file:Depends("wayzer/user/trustLevel", "商店信任等级展示")
@file:Depends("wayzer/ext/playerRecognition", "商店认可数展示")

package wayzer.user

import arc.util.Scaling
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.featuredTile
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.kpiTile
import coreMindustry.lib.responsiveListColumn
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wayzer.lib.PlayerData
import java.util.Locale

private val trustPoint = contextScript<TrustPoint>()
private val trustLevel = contextScript<TrustLevel>()
private val playerRecognition = contextScript<wayzer.ext.PlayerRecognition>()

/**
 * 传入各内嵌商店页签的渲染与状态刷新上下文。
 *
 * - `tabState` 按页签 code 持久化于本次 `/shop` 会话生命周期内，切页签后自动保留筛选与分页；
 * - `refreshTab()` 重新执行当前页签 `prepare` 并局部热更新 `shopBody`；
 * - `refreshAll()` 同步重载顶部钱包指标并局部热更新 `shopWallet` + `shopBody`。
 */
class ShopTabContext(
    val menu: MenuV4,
    val player: Player,
    val tabCode: String,
    val tabState: MutableMap<String, Any?>,
    val walletPoints: Int,
    val walletAuthed: Boolean,
    val walletLevelCode: String,
    val walletRecognitions: Int,
    val refreshTab: suspend () -> Unit,
    val refreshAll: suspend () -> Unit,
    val switchTab: suspend (String, Map<String, Any?>) -> Unit,
)

private data class ShopEntry(
    val code: String,
    val name: String,
    val description: String,
    val command: String,
    val icon: String = defaultShopIcon(code),
    val accentColor: String = defaultShopAccent(code),
    val order: Int = defaultShopOrder(code),
    val prepare: (suspend (ShopTabContext) -> Unit)? = null,
    val render: (UiContainerScope.(ShopTabContext) -> Unit)? = null,
)

private data class ShopWalletSnapshot(
    val authed: Boolean,
    val points: Int,
    val levelCode: String,
    val recognitions: Int,
)

private val shopEntries = linkedMapOf<String, ShopEntry>()
private var shopEntrySnapshot: List<ShopEntry>? = null

private fun defaultShopIcon(code: String): String = when (code.lowercase()) {
    "skill" -> "play"
    "title" -> "star"
    else -> "box"
}

private fun defaultShopAccent(code: String): String = when (code.lowercase()) {
    "skill" -> MenuV4Theme.INFO
    "title" -> MenuV4Theme.ACCENT
    else -> MenuV4Theme.SUCCESS
}

private fun defaultShopOrder(code: String): Int = when (code.lowercase()) {
    "skill" -> 10
    "title" -> 20
    else -> 100
}

/** 兼容入口：仅注册外部指令跳转型商店。 */
fun registerShop(code: String, name: String, description: String = "", command: String): Boolean {
    val normalized = code.trim()
    if (normalized.isEmpty()) return false
    shopEntries[normalized] = ShopEntry(
        code = normalized,
        name = name.trim(),
        description = description.trim(),
        command = command.trim(),
    )
    shopEntrySnapshot = null
    return true
}

/** 注册内嵌到统一 `/shop` 标签页窗口中的 MenuV4 商店页签。 */
fun registerShopTab(
    code: String,
    name: String,
    description: String = "",
    command: String = "",
    icon: String = defaultShopIcon(code),
    accentColor: String = defaultShopAccent(code),
    order: Int = defaultShopOrder(code),
    prepare: suspend (ShopTabContext) -> Unit = {},
    render: UiContainerScope.(ShopTabContext) -> Unit,
): Boolean {
    val normalized = code.trim()
    if (normalized.isEmpty()) return false
    shopEntries[normalized] = ShopEntry(
        code = normalized,
        name = name.trim(),
        description = description.trim(),
        command = command.trim(),
        icon = icon,
        accentColor = accentColor,
        order = order,
        prepare = prepare,
        render = render,
    )
    shopEntrySnapshot = null
    return true
}

fun unregisterShop(code: String): Boolean {
    val removed = shopEntries.remove(code.trim()) != null
    if (removed) shopEntrySnapshot = null
    return removed
}

fun listShops(): List<String> = shopEntriesCached().map { it.code }

private fun shopEntriesCached(): List<ShopEntry> =
    shopEntrySnapshot ?: shopEntries.values
        .sortedWith(compareBy<ShopEntry> { it.order }.thenBy { it.code })
        .also { shopEntrySnapshot = it }

private suspend fun loadWalletSnapshot(player: Player): ShopWalletSnapshot {
    val data = PlayerData[player]
    val uid = data.id
    val authed = data.authed && uid.startsWith("account:")
    return withContext(Dispatchers.IO) {
        val points = if (authed) runCatching { with(trustPoint) { getTrustPoints(uid) } }.getOrDefault(0) else 0
        val levelCode = runCatching { with(trustLevel) { getTrustLevelCode(uid, player) } }.getOrDefault("0")
        val recs = if (authed) runCatching { with(playerRecognition) { playerReceivedRecognitions(uid) } }.getOrDefault(0) else 0
        ShopWalletSnapshot(authed = authed, points = points, levelCode = levelCode, recognitions = recs)
    }
}

private fun formatMdc(value: Int): String = String.format(Locale.US, "%,d", value)

/** 打开统一标签页商店中心；可指定默认激活页签及初始页签状态（供 `/skillshop`、`/titleshop` 直达）。 */
suspend fun openShopHub(
    player: Player,
    initialTab: String? = null,
    initialState: Map<String, Any?> = emptyMap(),
) {
    val initialWallet = loadWalletSnapshot(player)
    val tabStates = mutableMapOf<String, MutableMap<String, Any?>>()
    var loadSeq = 0L
    MenuV4.open(
        player = player,
        title = "MDT 商店中心",
        fillScreen = true,
        timeout = 240.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        val selfMenu = this
        var wallet by state(initialWallet)
        val entriesNow = shopEntriesCached()
        val resolvedInit = initialTab?.trim()?.takeIf { code -> entriesNow.any { it.code.equals(code, ignoreCase = true) } }
            ?.let { code -> entriesNow.first { it.code.equals(code, ignoreCase = true) }.code }
            ?: entriesNow.firstOrNull()?.code.orEmpty()
        var activeCode by state(resolvedInit)
        var seeded by state(false)
        if (!seeded && activeCode.isNotEmpty() && initialState.isNotEmpty()) {
            tabStates.getOrPut(activeCode) { mutableMapOf() }.putAll(initialState)
            seeded = true
        }

        fun buildCtx(code: String): ShopTabContext {
            val map = tabStates.getOrPut(code) { mutableMapOf() }
            return ShopTabContext(
                menu = selfMenu,
                player = player,
                tabCode = code,
                tabState = map,
                walletPoints = wallet.points,
                walletAuthed = wallet.authed,
                walletLevelCode = wallet.levelCode,
                walletRecognitions = wallet.recognitions,
                refreshTab = {
                    val seq = ++loadSeq
                    val entry = shopEntriesCached().firstOrNull { it.code == activeCode }
                    entry?.prepare?.invoke(buildCtx(entry.code))
                    if (seq == loadSeq && !selfMenu.isClosed) {
                        selfMenu.updateRegion("shopBody")
                    }
                },
                refreshAll = {
                    val seq = ++loadSeq
                    wallet = loadWalletSnapshot(player)
                    val entry = shopEntriesCached().firstOrNull { it.code == activeCode }
                    entry?.prepare?.invoke(buildCtx(entry.code))
                    if (seq == loadSeq && !selfMenu.isClosed) {
                        selfMenu.updateRegion("shopWallet")
                        selfMenu.updateRegion("shopBody")
                    }
                },
                switchTab = { targetCode, extra ->
                    val matched = shopEntriesCached().firstOrNull { it.code.equals(targetCode, ignoreCase = true) }
                    if (matched != null) {
                        activeCode = matched.code
                        if (extra.isNotEmpty()) {
                            tabStates.getOrPut(matched.code) { mutableMapOf() }.putAll(extra)
                        }
                        val seq = ++loadSeq
                        matched.prepare?.invoke(buildCtx(matched.code))
                        if (seq == loadSeq && !selfMenu.isClosed) {
                            selfMenu.refresh()
                        }
                    }
                },
            )
        }

        // 首次打开或整页 refresh 时准备当前激活页签数据
        val activeEntryInit = entriesNow.firstOrNull { it.code == activeCode } ?: entriesNow.firstOrNull()
        if (activeEntryInit != null) {
            activeCode = activeEntryInit.code
            activeEntryInit.prepare?.invoke(buildCtx(activeEntryInit.code))
        }

        ui {
            val entries = shopEntriesCached()
            val refreshBtnAct = action("shop_hub_refresh") {
                val seq = ++loadSeq
                wallet = loadWalletSnapshot(player)
                val entry = shopEntriesCached().firstOrNull { it.code == activeCode }
                entry?.prepare?.invoke(buildCtx(entry.code))
                if (seq == loadSeq && !selfMenu.isClosed) {
                    selfMenu.updateRegion("shopWallet")
                    selfMenu.updateRegion("shopBody")
                }
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                breadcrumbBar(
                    currentTitle = "商店中心",
                    rightContent = {
                        imageButton(
                            icon = "refresh",
                            style = "clearNonei",
                            iconSize = 20f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            action = refreshBtnAct,
                            cell = { size(36f) },
                        )
                    },
                    cell = { growX(); padBottom(4f) },
                )
                row()
                region("shopWallet", align = "top", cell = { growX(); padBottom(5f) }) {
                    val w = wallet
                    val tierColor = MenuV4Theme.trustTierColor(w.levelCode)
                    image("whiteui", height = 3f, scaling = Scaling.stretch, color = MenuV4Theme.ACCENT, cell = { growX(); height(3f) })
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 6f, cell = { growX() }) {
                        table(cell = { growX() }) {
                            defaults { uniformX(); growX(); pad(2f) }
                            kpiTile(
                                caption = "当前 MDC",
                                valueMarkup = if (w.authed) MenuV4Theme.tint(MenuV4Theme.ACCENT, formatMdc(w.points)) else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未登录"),
                                accentColor = MenuV4Theme.ACCENT,
                                icon = MenuV4Theme.itemSprite("surge-alloy"),
                                iconPlaceholder = "starSmall",
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "信任等级",
                                valueMarkup = MenuV4Theme.tint(tierColor, "${w.levelCode} 级"),
                                accentColor = tierColor,
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "被认可数",
                                valueMarkup = if (w.authed) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "${w.recognitions}") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "-"),
                                accentColor = MenuV4Theme.SUCCESS,
                                icon = "star",
                                iconColor = MenuV4Theme.ACCENT,
                                margin = 4f,
                            )
                        }
                        if (!w.authed) {
                            row()
                            label(
                                MenuV4Theme.tint(MenuV4Theme.WARNING, "游客仅可浏览商品；使用 /login 登录或 /register 注册后即可消费 MDC。"),
                                align = "center",
                                wrap = true,
                                cell = { growX(); padTop(3f) },
                            )
                        }
                    }
                }
                if (entries.isNotEmpty()) {
                    row()
                    filterChipBar(
                        chips = entries.map { MenuV4Chip(it.code, it.name, it.icon) },
                        selectedKeys = setOf(activeCode),
                        group = "shopHubTabs",
                        idPrefix = "shop_tab_",
                        style = "flatTogglet",
                        chipHeight = 38f,
                        onSelect = { key, _ ->
                            if (key != activeCode) {
                                activeCode = key
                                val seq = ++loadSeq
                                val entry = shopEntriesCached().firstOrNull { it.code == key }
                                entry?.prepare?.invoke(buildCtx(key))
                                if (seq == loadSeq && !selfMenu.isClosed) {
                                    selfMenu.updateRegion("shopBody")
                                }
                            }
                        },
                        cell = { growX(); padBottom(3f) },
                    )
                }
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            region("shopBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) }) {
                val active = shopEntriesCached().firstOrNull { it.code == activeCode }
                if (active == null) {
                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) {
                            emptyState(
                                message = "[yellow]当前暂无开放商店\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "称号商店、技能商店加载后会自动出现在上方页签。")}",
                                icon = "box",
                                actionText = "刷新",
                                onAction = refreshBtnAct,
                            )
                        }
                    }
                } else if (active.render != null) {
                    active.render.invoke(this, buildCtx(active.code))
                } else {
                    val openExtAct = action("shop_ext_${active.code}") {
                        if (active.command.isBlank()) {
                            player.sendMessage("[yellow]该商店暂未开放")
                        } else {
                            val snapCode = active.code
                            MenuNav.push(player, "返回商店中心") {
                                launch(Dispatchers.game) { openShopHub(player, snapCode) }
                            }
                            selfMenu.close()
                            launch(Dispatchers.game) { RootCommands.handleInput(active.command, player, "/") }
                        }
                    }
                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) {
                            featuredTile(
                                title = "[#f2f4f8]${active.name}[]",
                                subtitle = active.description.ifBlank { "点击进入该商店" },
                                accentColor = active.accentColor,
                                icon = active.icon,
                                height = 58f,
                                action = openExtAct,
                                cell = { growX(); padTop(8f) },
                            )
                        }
                    }
                }
            }
        }
    }
}

command("shop", "打开统一商店中心") {
    aliases = listOf("商店", "shops")
    attr(ClientOnly)
    body {
        val target = arg.firstOrNull()?.trim()
        openShopHub(player!!, initialTab = target)
    }
}
