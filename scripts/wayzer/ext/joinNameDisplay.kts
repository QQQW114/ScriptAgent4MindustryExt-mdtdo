@file:Depends("wayzer/user/shortID", "游客 3 位短 ID（既有 UID 展示口径）")

package wayzer.ext

import arc.util.Strings
import mindustry.Vars
import wayzer.lib.PlayerData

name = "进服提示名字折叠"

/**
 * 进服提示里的名字折叠口径：
 * - 已登录玩家（authed = true）始终保持原名字，不做折叠；
 * - 未登录游客仅当其原始名字超过 Mindustry 原版名字上限（Vars.maxNameLength = 40 UTF-8 字节）的 75%
 *   （即 > 30 UTF-8 字节，如超过 10 个中文字符或 30 个英文字符；含绕过客户端上限的原始长名）时，
 *   折叠为游客短 ID，防止利用超长名字在进退服公告里刷屏或辱骂；短名游客正常展示原名字。
 *
 * 只提供 `{player.joinName}` 占位符，由 `wayzer/ext/welcomeMsg.kts` 的进服/退服模板引用；
 * 不修改 `Player.name`，因此不影响聊天、TAB、排行榜等其它位置的名字显示。
 */
typealias GuestTag = String

private val enabled by config.key(true, "是否启用进服提示长名游客折叠（关闭后进服提示一律显示原名字）")
private val foldLengthRatio by config.key(0.75, "游客名字折叠阈值比例（相对原版 Vars.maxNameLength=40 字节，默认 0.75 即 >30 字节折叠）")
private val showFullUid by config.key(false, "折叠时是否显示完整 UUID（默认只显示 3 位短 ID，避免暴露完整 UUID）")
private val guestTag by config.key("[green][游客][]", "折叠后游客 UID 前的颜色标签；留空则只显示 UID")

private fun isOverlongGuestName(rawName: String): Boolean {
    val maxBytes = Vars.maxNameLength.coerceAtLeast(1)
    val ratio = foldLengthRatio.coerceIn(0.0, 1.0)
    val plainThreshold = (maxBytes * ratio).toInt()
    val trimmedRaw = rawName.trim()
    val plainBytes = Strings.stripColors(trimmedRaw).trim().toByteArray(Charsets.UTF_8).size
    if (plainBytes > plainThreshold) return true
    val rawBytes = trimmedRaw.toByteArray(Charsets.UTF_8).size
    return rawBytes > maxBytes
}

/** 进服提示使用的展示名：超长名字游客折叠为 UID，其余玩家原样返回。 */
fun Player.joinDisplayName(): String {
    if (!enabled) return name
    val data = PlayerData[this]
    if (data.authed) return name
    val baseName = data.name.takeIf { it.isNotBlank() && it != "NotInit" } ?: plainName()
    if (!isOverlongGuestName(baseName)) return name
    val uid = if (showFullUid) uuid() else data.shortId
    return if (guestTag.isBlank()) uid else "$guestTag $uid"
}

registerVarForType<Player>().apply {
    registerChild("joinName", "进服提示展示名：超长名字游客折叠为 UID，其余玩家保持原名字") { it.joinDisplayName() }
}
