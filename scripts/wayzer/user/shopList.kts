@file:Depends("coreMindustry/menu", "商店列表菜单")

package wayzer.user

import coreMindustry.MenuV3
import coreMindustry.lib.MenuNav
import coreMindustry.lib.RootCommands
import kotlin.time.Duration.Companion.seconds

private data class ShopEntry(
    val code: String,
    val name: String,
    val description: String,
    val command: String,
)

private val shopEntries = linkedMapOf<String, ShopEntry>()
private var shopEntrySnapshot: List<ShopEntry>? = null

fun registerShop(code: String, name: String, description: String = "", command: String): Boolean {
    val normalized = code.trim()
    if (normalized.isEmpty()) return false
    shopEntries[normalized] = ShopEntry(normalized, name.trim(), description.trim(), command.trim())
    shopEntrySnapshot = null
    return true
}

fun unregisterShop(code: String): Boolean {
    val removed = shopEntries.remove(code.trim()) != null
    if (removed) shopEntrySnapshot = null
    return removed
}

fun listShops(): List<String> = shopEntries.keys.toList()

private fun shopEntriesCached(): List<ShopEntry> =
    shopEntrySnapshot ?: shopEntries.values.toList().also { shopEntrySnapshot = it }

private fun shopEntryIcon(code: String): String = when (code.lowercase()) {
    "title" -> "star"
    "skill" -> "play"
    else -> "box"
}

private suspend fun openShopList(player: Player) {
    val entries = shopEntriesCached()
    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 560f
        optionHeight = 56f
        cellPad = 4f

        title = "MDT 商店大厅"
        panel("shopListHeader", background = "pane-solid", margin = 8f) {
            val text = if (entries.isEmpty()) {
                "[yellow]当前暂无开放商店。\n[lightgray]后续会在这里添加称号商店、技能商店等入口。"
            } else {
                "[cyan]请选择要进入的商店  [gray]|  [lightgray]共 ${entries.size} 个商店开放"
            }
            label(text, align = "center", wrap = true)
        }
        accentBar("#ffd37f", 3f)

        entries.forEach { entry ->
            val optionName = if (entry.description.isBlank()) {
                "[gold]${entry.name}[]"
            } else {
                "[gold]${entry.name}[]\n[lightgray]${entry.description}"
            }
            option(optionName, icon = shopEntryIcon(entry.code)) {
                if (entry.command.isBlank()) {
                    player.sendMessage("[yellow]该商店暂未开放")
                } else {
                    MenuNav.push(player, "返回商店大厅") {
                        launch(Dispatchers.game) { openShopList(player) }
                    }
                    close()
                    launch(Dispatchers.game) { RootCommands.handleInput(entry.command, player, "/") }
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

command("shop", "打开商店列表") {
    aliases = listOf("商店", "shops")
    attr(ClientOnly)
    body {
        openShopList(player!!)
    }
}
