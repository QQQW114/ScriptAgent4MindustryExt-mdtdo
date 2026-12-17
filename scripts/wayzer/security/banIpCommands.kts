@file:Depends("wayzer/security/securityGuard", "IP封禁记录与安全风控接口")
@file:Depends("wayzer/ext/playerInfoTripleTap", "最近玩家记录：离线玩家最近IP解析")
@file:Depends("wayzer/user/trustLevel", "目标信任等级边界")

package wayzer.security

import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.ext.PlayerInfoTripleTap
import wayzer.ext.PlayerInfoTripleTap.OfflinePlayerIpTarget
import wayzer.lib.PlayerData
import wayzer.user.TrustLevel

name = "IP封禁指令"

private val securityGuard = contextScript<SecurityGuard>()
private val playerInfo = contextScript<PlayerInfoTripleTap>()
private val trustLevel = contextScript<TrustLevel>()

/**
 * 目标等级边界：目标仍在线时用 Player 重载（保留原生 admin=4 级保护），
 * 离线时退化为按 uid 查询（账号主体按默认等级/手动等级，游客 UUID 按手动等级）。
 */
private fun canModerateBanTarget(operator: Player, target: OfflinePlayerIpTarget): Boolean {
    val online = Groups.player.find { PlayerData[it].id == target.uid || it.uuid() == target.uuid }
    return with(trustLevel) {
        if (online != null) canModerateTrustTarget(operator, online)
        else canModerateTrustTarget(operator, target.uid, null)
    }
}

// /banipuid：按玩家 UID（在线优先，离线用最近玩家记录/账号最近IP）封其最近一次 IP
command("banipuid", "管理指令：按玩家UID封禁其最近IP（支持离线玩家）") {
    usage = "<玩家3位ID/UUID/账号UID/名字> [分钟] [原因]"
    aliases = listOf("封ipuid", "封禁ipuid", "封uid", "封禁uid", "封禁玩家ip")
    requirePermission("wayzer.admin.banIp")
    body {
        if (arg.isEmpty()) replyUsage()
        val input = arg[0].trim()
        if (input.isEmpty()) replyUsage()

        // 在线玩家优先：沿用旧的在线解析，避免在线时还要读最近玩家缓存；
        // 选择器（@a/@e 等）在单目标解析里会报错，这里转成玩家可读提示。
        val online = try {
            with(securityGuard) { resolveOnlineBanIpTarget(input) }
        } catch (e: Exception) {
            returnReply("[red]目标格式不正确：{msg}".with("msg" to (e.message ?: "无法解析")))
        }
        val target: OfflinePlayerIpTarget = if (online != null) {
            OfflinePlayerIpTarget(
                uid = PlayerData[online].id,
                uuid = online.uuid(),
                name = online.plainName().ifBlank { online.name },
                ip = with(securityGuard) { playerIpForAdmin(online) },
                lastSeen = System.currentTimeMillis(),
                source = "online",
            )
        } else {
            with(playerInfo) { resolveOfflinePlayerIpTarget(input) }
                ?: returnReply(
                    "[red]未找到该玩家的最近IP记录：请使用 3位ID/UUID/账号UID/精确名字，或从 /recentplayers 面板封禁。".with()
                )
        }

        // 控制台（player == null）跳过等级边界检查
        val operator: Player? = player
        if (operator != null && !canModerateBanTarget(operator, target)) {
            returnReply("[red]你不能封禁同级或更高等级玩家的IP。".with())
        }

        // 第二参数能转成 >0 的分钟数才当时长，否则视为原因开头
        val minutes = arg.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0 }
        val reason = arg.drop(if (minutes == null) 1 else 2).joinToString(" ")
            .ifBlank { "管理员根据玩家封禁IP: ${target.name}" }
        // 分钟留空时由 manualBanIp 使用默认时长，这里不传默认值
        val bannedIp = with(securityGuard) {
            manualBanIp(target.ip, minutes, reason, operator, target.uuid.takeIf { it.isNotBlank() }, target.name)
        } ?: returnReply("[red]无法封禁目标IP：该地址可能不可封禁，或仍有你无权处理的在线玩家。".with())

        val sourceText = when (target.source) {
            "online" -> "在线玩家"
            "recent" -> "最近玩家记录"
            "account" -> "账号最近登录IP"
            else -> target.source
        }
        reply(
            "[green]已封禁 [white]{name}[green] 的IP：[white]{ip} [gray]（目标来源：{source}）原因：{reason}"
                .with("name" to target.name, "ip" to bannedIp, "source" to sourceText, "reason" to reason)
        )
    }
}

// /banip：直接按 IP 封禁；能解析到最近玩家时沿用同样的等级边界检查并写入目标元数据
command("banip", "管理指令：按IP封禁（也支持封禁最近玩家记录里的IP）") {
    usage = "<IP> [分钟] [原因]"
    aliases = listOf("封ip", "封禁ip")
    requirePermission("wayzer.admin.banIp")
    body {
        if (arg.isEmpty()) replyUsage()
        val ipInput = arg[0].trim()
        if (ipInput.isEmpty()) replyUsage()

        // 解析不到最近玩家就按纯 IP 封禁（与 /security banip 等价）
        val target = with(playerInfo) { resolvePlayerTargetByIp(ipInput) }
        val operator: Player? = player
        if (target != null && operator != null && !canModerateBanTarget(operator, target)) {
            returnReply("[red]该IP关联到同级或更高等级玩家，你不能封禁。".with())
        }

        val minutes = arg.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0 }
        val reason = arg.drop(if (minutes == null) 1 else 2).joinToString(" ").ifBlank { "管理员手动封禁IP" }
        val bannedIp = with(securityGuard) {
            manualBanIp(ipInput, minutes, reason, operator, target?.uuid?.takeIf { it.isNotBlank() }, target?.name)
        } ?: returnReply("[red]无法封禁该IP：该地址可能不可封禁，或仍有你无权处理的在线玩家。".with())

        if (target != null) {
            reply(
                "[green]已封禁IP：[white]{ip} [gray]（关联玩家：{name}） 原因：{reason}"
                    .with("ip" to bannedIp, "name" to target.name, "reason" to reason)
            )
        } else {
            reply(
                "[green]已封禁IP：[white]{ip} [gray]原因：{reason}"
                    .with("ip" to bannedIp, "reason" to reason)
            )
        }
    }
}
