@file:Depends("wayzer/ext/ipRegion", "IP地区识别")
@file:Depends("wayzer/ext/joinNameDisplay", "进服提示游客名字折叠为 UID")

package wayzer.ext

import cf.wayzer.placehold.PlaceHoldApi.with
import mindustry.net.Administration

private val ipRegion = contextScript<IpRegion>()

val customWelcome by config.key("customWelcome", true, "是否开启自定义进服信息(中文)") {
    if (dataDirectory != null)
        Administration.Config.showConnectMessages.set(!it)
}
val type by config.key(MsgType.InfoMessage, "发送方式")
val template by config.key(
    """
    [gold]Welcome to MDT DO · Mindustry 开源社区服[]
    [green]欢迎来自[acid]{region}[green]的{player.joinName}[green]来到本服务器[]
    [lightgray]• 本服为个人兴趣自费维护的免费非盈利社区，不收费、无充值。[]
    [lightgray]• MDC 仅为局内虚拟娱乐积分，严禁私下以现金/红包/实物买卖；禁止违规聊天、像素画及帖子。[]
    [lightgray]• 高波动签到/抽奖/模拟盘等扩展玩法需满 18 岁确认，详见 [gold]/agreement[] 与 [gold]/wiki[]。[]
""".trimIndent(), "欢迎信息模板"
)
val welcomeTemplate by config.key(
    "[cyan][+] 欢迎来自 [acid]{region} [white]的 {player.joinName} [goldenrod]加入了服务器", "玩家加入提示消息模板，仅在customWelcome开启时生效"
)

listen<EventType.PlayerJoin> {
    val region = with(ipRegion) { getRegionByIP(it.player.con?.address ?: it.player.ip()) }
    it.player.sendMessage(template.with("player" to it.player, "region" to region), type)
    if (customWelcome)
        broadcast(welcomeTemplate.with("player" to it.player, "region" to region))
}

listen<EventType.PlayerLeave> {
    if (customWelcome && it.player.lastText != "[Silent_Leave]")
        broadcast("[coral][-]{player.joinName} [brick]离开了服务器".with("player" to it.player))
}
