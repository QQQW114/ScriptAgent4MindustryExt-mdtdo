@file:Depends("wayzer/vote", "投票服务（参与拒绝与发起拦截）")

package wayzer.security

import mindustry.gen.Player
import wayzer.VoteEvent
import wayzer.lib.PlayerData

name = "游客投票准入（独立插件）"

/*
 * 游客投票准入：当前会话未登录账号（PlayerData.authed == false）的玩家不得发起或参与
 * `/vote` 投票服务中的任何投票。
 *
 * 只使用投票服务公开的注册点，不修改 vote.lib.kt：
 * - registerDenyVotePredicate：把游客从 allCanVote() 与计票中排除，游客收不到投票弹窗，
 *   聊天输入的 1/0/. 也会被投票服务判定为“不能对此投票”；同 IP 去重口径不变。
 * - registerStartBlocker：游客执行 /vote 或从菜单发起投票时直接给出登录提示，
 *   不创建 VoteEvent，也不占用发起冷却；自救类 quitOb/quitMute 在命令入口同样先走 startBlockReason。
 *
 * 登录状态每次判定都从 PlayerData 内存读取：游客在会话中 /login 或 /register 成功后，
 * 下一次判定立即恢复投票权，无需重进或重载脚本。
 *
 * 维护注意：ignoreStartBan = true 的投票会跳过 startBlockReason；新增此类自救入口时，
 * 必须在命令体内先调用 startBlockReason，避免游客借 bypassDenyVote 绕过本插件。
 *
 * 热路径只读内存，O(1)，无数据库、无 IO、无日志；启用/停用由脚本生命周期管理。
 */

private val enabled by config.key(true, "是否拒绝游客发起或参与投票")

private val DENY_ID = "wayzer.security.guestVoteGuard"
private val START_BLOCK_ID = "wayzer.security.guestVoteGuard.start"

// PlayerData 只在玩家已离线等异常状态下取不到；投票准入按失败关闭处理，避免异常时误放行。
private fun isGuest(player: Player): Boolean =
    runCatching { !PlayerData[player].authed }.getOrDefault(true)

private fun guestVoteMessage(): String =
    "[red]游客不能发起或参与服务器投票，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。"

onEnable {
    if (!enabled) return@onEnable
    VoteEvent.registerDenyVotePredicate(DENY_ID) { player -> isGuest(player) }
    VoteEvent.registerStartBlocker(START_BLOCK_ID) { player ->
        if (isGuest(player)) guestVoteMessage() else null
    }
    onDisable {
        VoteEvent.unregisterDenyVotePredicate(DENY_ID)
        VoteEvent.unregisterStartBlocker(START_BLOCK_ID)
        logger.info("[游客投票] 准入已停用：本插件不再拦截游客投票")
    }
    logger.info("[游客投票] 准入已启用：未登录玩家不能发起或参与投票")
}
