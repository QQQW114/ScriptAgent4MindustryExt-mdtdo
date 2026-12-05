@file:Depends("wayzer/user/shortID", "游客 3 位短 ID（既有 UID 展示口径）")

package wayzer.ext

import wayzer.lib.PlayerData

name = "进服提示名字折叠"

/**
 * 进服提示里的名字折叠口径：
 * - 游客（未登录、没有账号名）不展示自由填写的名字，只展示其 UID（默认取 [shortID] 的 3 位短 ID）；
 * - 非游客（已登录、有账号名）保持原名字，不做任何截断或替换。
 *
 * 只提供 `{player.joinName}` 占位符，由 `wayzer/ext/welcomeMsg.kts` 的进服模板引用；
 * 不修改 `Player.name`，因此不影响聊天、TAB、排行榜等其它位置的名字显示。
 */
typealias GuestTag = String

private val enabled by config.key(true, "是否启用进服提示名字折叠（关闭后进服提示一律显示原名字）")
private val showFullUid by config.key(false, "游客是否显示完整 UUID（默认只显示 3 位短 ID，避免暴露完整 UUID）")
private val guestTag by config.key("[green][游客][]", "游客 UID 前的颜色标签；留空则只显示 UID")

/** 进服提示使用的展示名：游客折叠为 UID，其余玩家原样返回。 */
fun Player.joinDisplayName(): String {
    if (!enabled) return name
    val data = PlayerData[this]
    if (data.authed) return name
    val uid = if (showFullUid) uuid() else data.shortId
    return if (guestTag.isBlank()) uid else "$guestTag $uid"
}

registerVarForType<Player>().apply {
    registerChild("joinName", "进服提示展示名：游客折叠为 UID，已登录玩家保持原名字") { it.joinDisplayName() }
}
