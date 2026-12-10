@file:Depends("coreLibrary/db", "数据库储存API")
@file:Depends("coreMindustry")
@file:Import("com.google.guava:guava:30.1-jre", mavenDepends = true)
@file:Import("wayzer.lib.*", defaultImport = true)

package wayzer

import arc.Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mindustry.net.Packets
import mindustry.net.Packets.ConnectPacket
import java.security.MessageDigest
import java.util.Base64

name = "WayZer Mindustry Plugin"
/**
 * 移植自 https://github.com/way-zer/MyMindustryPlugin
 * 功能:
 * (maps) better Maps,GameOver,ChangeMap | 更好的地图管理系统
 * (admin) independent Admin System | 独立的管理员系统
 * (playerInfo) extend variables for PlayerInfo | 扩展info相关变量
 * (permission) permission system | 权限系统
 * (voteProvider) provider for vote service | 投票服务实现
 * (user/profileBind) user token generate,check and user bind | 账号令牌生成,检测及用户绑定
 * (user/level) user exp/level system | 用户经验等级系统
 * (user/expReward) exp/time reward | 经验等级给与(若没有，用户经验和在线时间不会改变)
 * (user/achievement) user achievement system | 用户成就系统
 * (user/infoCommand) get profile info /info /mInfo(server) | /info指令(查看个人信息)
 * (user/statistics) statistics of one game and give exp after game | 游戏结束贡献榜及经验分发
 * (user/skills) skills based on command | 技能
 * (map/autoHost) autoHost after startup | 启动后自动开服
 * (map/autoSave) autoSave every 10 minutes | 自动保存(10分钟)
 * (map/mapInfo) show map info in game| 在游戏内显示地图信息
 * (map/limitAir) ext [@limitAir] for map| 提供地图[@limitAir]标签
 * (map/mapSnap) get current map snapshot| 游戏缩略图生成,保存到data/mapSnap下
 * (ext/vote) Vote System includes: changeMap gameOver skipWave kick rollBack | 投票系统(换图,投降,跳波,踢人,回滚)
 * (ext/welcomeMsg) join Welcome | 进服欢迎信息
 * (ext/alert) alert per interval | 定时轮播公告
 * (ext/betterTeam) better management for pvp team and support for observer| 更好的PVP队伍管理，管理员强制换队以及观察者支持
 * (ext/pvpProtect) pvp protect time | 开局pvp保护功能
 * (ext/serverStatus) /status | 获取服务器状态
 * (ext/autoUpdate) auto update server jar and restart after finish game | 自动升级服务端
 * (ext/lang) i18n | 国际化多语言支持,语言文件保存在scripts/data/lang
 * (ext/reGrief/history) get tile action history | 获取某个的操作记录
 * (ext/reGrief/unitLimit) catastrophic unit-count fallback | 超大单位数兜底，常规清理由性能优化压力系统接管
 * TODO: (ext/reGrief/reactor)
 * TODO: (ext/special/builderRobot)
 */

private val connectIpv4Regex = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")

private fun normalizeConnectIp(raw: String?): String =
    raw?.let { connectIpv4Regex.find(it)?.value ?: it.trim().substringBefore('%') }
        ?.takeIf { it.isNotBlank() }
        ?: "unknown"

private fun isLocalOrPrivateConnectIp(ip: String): Boolean {
    if (ip == "unknown" || ip == "localhost" || ip == "0:0:0:0:0:0:0:1" || ip == "::1") return true
    val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
    if (parts.size != 4) return ip.startsWith("steam:")
    val a = parts[0]
    val b = parts[1]
    return a == 10 ||
            a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
}

/**
 * 判定连接来源 IP 相对历史登录 IP 是否发生跳跃：
 * - 任一方为缺失/本机/内网地址时视为未跳跃（兼容本机调试与历史无 IP 记录）；
 * - IPv4 按 /24 网段比对，容忍同一运营商/同城宽带的小幅 IP 浮动；跨 /24 视为 IP 跳跃。
 */
private fun isIpJumped(lastIpRaw: String?, currentIpRaw: String): Boolean {
    val lastIp = normalizeConnectIp(lastIpRaw)
    val currentIp = normalizeConnectIp(currentIpRaw)
    if (isLocalOrPrivateConnectIp(lastIp) || isLocalOrPrivateConnectIp(currentIp)) return false
    val lastParts = lastIp.split(".").mapNotNull { it.toIntOrNull() }
    val curParts = currentIp.split(".").mapNotNull { it.toIntOrNull() }
    if (lastParts.size == 4 && curParts.size == 4) {
        return lastParts[0] != curParts[0] || lastParts[1] != curParts[1] || lastParts[2] != curParts[2]
    }
    return lastIp != currentIp
}

/**
 * 为跨 /24 跳跃且 USID 不匹配的疑似 UUID 冒充连接生成确定性隔离游客 UUID（标准 24 位 Base64 格式）。
 * 不触碰原主人 UUID，后续所有原生踢出冷却、封禁与插件风控均只落在此隔离会话标识与来源 IP 上。
 */
private fun deriveIsolatedGuestUuid(usid: String, ip: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("mdt-isolated-guest:$usid:$ip".toByteArray(Charsets.UTF_8))
    return Base64.getEncoder().encodeToString(digest.copyOf(16))
}

listenPacket2ServerAsync<ConnectPacket> { con, packet ->
    if (con.address.startsWith("steam:")) {
        packet.uuid = con.address.substring("steam:".length)
    }

    val rawIp = normalizeConnectIp(con.address)
    val binding = withContext(Dispatchers.IO) { runCatching { MdtStorage.getDeviceBindingInfo(packet.uuid) }.getOrNull() }
    val trustedUsid = binding != null && !binding.lastUsid.isNullOrBlank() && binding.lastUsid == packet.usid
    if (binding != null && !trustedUsid && isIpJumped(binding.lastIp, rawIp)) {
        val claimedUuid = packet.uuid
        val isolatedUuid = deriveIsolatedGuestUuid(packet.usid, rawIp)
        packet.uuid = isolatedUuid
        logger.warning(
            "[防UUID冒充] 已绑定UUID跨网段跳跃且USID不匹配，已忽略原UUID并隔离为独立游客会话: " +
                "claimedUuid=$claimedUuid accountId=${binding.accountId} lastIp=${binding.lastIp} " +
                "currentIp=$rawIp isolatedUuid=$isolatedUuid"
        )
    }

    val sameUuidOnline = Groups.player.find { pp -> pp.uuid() == packet.uuid }
    if (sameUuidOnline != null) {
        if (trustedUsid && !PlayerData[sameUuidOnline].authed) {
            logger.warning(
                "[防UUID冒充] 可信USID原主人连入，踢出未登录占坑会话: " +
                    "uuid=${packet.uuid} occupantIp=${sameUuidOnline.con?.address} ownerIp=$rawIp"
            )
            Core.app.post {
                if (Groups.player.contains(sameUuidOnline)) {
                    sameUuidOnline.kick("[yellow]账号原设备已登录，当前未登录会话已断开。", 0L)
                }
            }
            con.kick("[yellow]正在清理占用你UUID的未登录会话，请 2 秒后重新连接。", 0L)
            return@listenPacket2ServerAsync false
        }
        con.kick(Packets.KickReason.idInUse, 0L)
        return@listenPacket2ServerAsync false
    }
    PlayerData.clearPreOnline(packet.usid)
    val event = try {
        ConnectAsyncEvent(con, packet).emitAsync()
    } catch (e: Throwable) {
        PlayerData.clearPreOnline(packet.usid)
        throw e
    }
    if (event.cancelled) {
        PlayerData.clearPreOnline(packet.usid)
        if (!con.kicked)
            con.kick("[red]拒绝入服: ${event.reason}", 0L)
    }
    !event.cancelled
}

listenTo<RequestPermissionEvent> {
    val player = this.subject as? Player ?: return@listenTo
    PlayerData[player].ids.let {
        group = it.toList() + group
    }
}

listen<EventType.PlayerLeave> {
    PlayerData.onLeave(it.player)
}
