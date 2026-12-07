@file:Depends("coreMindustry/menu", "调用标准菜单弹窗")
@file:Depends("wayzer/vote", "投票实现")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")

package wayzer.cmds

import coreMindustry.MenuV3
import coreMindustry.renderPaged
import coreMindustry.lib.MsgType
import coreMindustry.lib.PlayerCommandReceiver
import coreMindustry.lib.RootCommands
import coreMindustry.lib.hasPermission
import coreLibrary.lib.CommandContext
import coreLibrary.lib.CommandInfo
import coreLibrary.lib.Commands
import coreLibrary.lib.Commands.Hidden
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.with
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import mindustry.gen.Player
import wayzer.VoteEvent
import wayzer.lib.PlayerData
import wayzer.user.TrustLevel

/**
 * 3++ 协管快捷操作菜单。
 *
 * 作用：把当前已注册的**全部投票项**列成一个菜单，3++ 与 4 级玩家点一下就能直接执行，
 * 不再需要"发起投票 + 等别人同意"——等价于免投票直接通过某项投票里的功能。
 *
 * 实现口径（重要）：
 * - 列出的是 `VoteEvent.VoteCommands` 当前已注册的子指令，因此**任何脚本新增的投票项都会自动出现**，
 *   不需要在这里逐个维护；被停用脚本的投票项自动消失。
 * - 执行统一走 `RootCommands.handleInput("/vote <子指令>", player, "/")`，与玩家手打同一路径；
 *   命令启动后 quickOps 立刻把本次 `VoteEvent` 置为成功并取消投票协程，
 *   命令体继续走“投票通过”后的既有生效逻辑，达到 3++/4 免投票直接执行。
 *   权限（`wayzer.vote.*` 的 Permission attr）仍由命令本身照常校验，不存在越权。
 * - 菜单只列出当前玩家**可见**的项：可见性判定与 `/help` 完整列表同款——只看 `Hidden` 类 attr
 *   （`Commands.Permission` 走 `hasPermission`，其余走 `attr.visible()`），不执行命令自己的逻辑 attr。
 * - 需要参数的投票项（usage 里带 `<...>` / `[...]`）不在菜单里空参数执行，而是提示改用指令补参数，
 *   避免误操作（例如跳波、设置波次）。
 */
name = "协管快捷操作菜单"

private val trustLevel = contextScript<TrustLevel>()

/** 能打开本菜单的下限：3++（与既有"3++ 开放风控菜单"口径一致）。 */
private fun canUseQuickOps(player: Player): Boolean =
    with(trustLevel) { hasTrustLevel(player, "3++") }

private fun needsArgument(command: CommandInfo): Boolean {
    val usage = command.usage
    return usage.contains('<') || usage.contains('[')
}

/**
 * 该投票项对当前玩家是否可见（与 `/help` 的分区/搜索判定同口径）。
 * 只检查 `Hidden` 类 attr，避免误执行命令自身的业务前置条件。
 */
private suspend fun isVisibleTo(player: Player, command: CommandInfo): Boolean {
    if (command.script?.enabled == false) return false
    val context = CommandContext.Command().apply {
        receiver = PlayerCommandReceiver(player)
        reply = { player.sendMessage(it, MsgType.Message) }
        arg = emptyList()
    }
    return command.attrs.all { attr ->
        attr !is Hidden || context.run {
            when (attr) {
                is Commands.Permission -> hasPermission(attr.permission)
                else -> attr.visible()
            }
        }
    }
}

/**
 * 3++/4 的快捷操作需要“免投票直接通过”：
 * `/vote <子指令>` 的命令体仍会创建 VoteEvent 并 awaitResult，
 * 这里启动命令后立刻找到本次 VoteEvent，把结果置为成功并取消投票协程，
 * 命令体就会继续走“投票通过”后的既有生效逻辑。
 */
private suspend fun executeQuickCommand(player: Player, command: CommandInfo) {
    val job = launch(Dispatchers.game) {
        RootCommands.handleInput("/vote ${command.name}", player, "/")
    }
    for (i in 0 until 20) {
        if (job.isCompleted) break
        delay(50L)
        val event = VoteEvent.current()
        if (event != null && event.starter == player && !event.cancelled) {
            event.succeed = true
            event.mainJob.cancel()
            break
        }
    }
    job.join()
}

suspend fun openQuickOpsMenu(player: Player) {
    val viewerUid = PlayerData[player].id
    val candidates = VoteEvent.VoteCommands.registeredSubCommands()
        .filter { it.script?.enabled != false }
        .sortedBy { it.name.lowercase() }
    // 先把可见项算出来（挂起调用），再进菜单构建，避免在 builder 内做挂起操作。
    val visible = candidates.filter { isVisibleTo(player, it) }

    MenuV3(player) {
        title = "协管快捷操作"
        fillScreen = false
        wrapInPane = false
        rootWidth = 600f
        optionHeight = 46f
        cellPad = 3f

        var selectedPage by stateKey(1, keyPrefix = "quickOpsPage")
        val perPage = 6
        val totalPages = ((visible.size + perPage - 1) / perPage).coerceAtLeast(1)
        val curPage = selectedPage.coerceIn(1, totalPages)
        selectedPage = curPage
        val pageItems = visible.drop((curPage - 1) * perPage).take(perPage)

        panel("quickOpsHeader", background = "pane-solid", margin = 8f) {
            label(
                """
                    |[red]协管快捷执行[]  [gray]|  [cyan]身份：[white]${with(trustLevel) { getTrustLevelDisplayCode(viewerUid, player) }}  [gray]|  [lightgray]共 ${visible.size} 项
                    |[lightgray]点击投票项免投票直接执行；标有 [orange][参数][lightgray] 的条目需在聊天补参数。
                """.trimMargin(),
                align = "center",
                wrap = true,
            )
        }
        accentBar("#ff6b6b", 3f)

        if (visible.isEmpty()) {
            panel("quickOpsEmpty", background = "pane-solid", margin = 10f) {
                label("[yellow]当前没有可用的投票项。", align = "center", wrap = true)
            }
        } else {
            pageItems.forEach { command ->
                option(buildString {
                    append("[white]${command.name}[]")
                    val desc = command.description.toString()
                    if (desc.isNotBlank()) {
                        val shortDesc = if (desc.length > 26) desc.take(26) + "…" else desc
                        append(" [lightgray]· $shortDesc")
                    }
                    if (needsArgument(command)) append(" [orange][参数]")
                }) {
                    if (needsArgument(command)) {
                        player.sendMessage(
                            "[yellow]该投票项需要参数，请使用指令：/vote ${command.name} ${command.usage}".with()
                        )
                        return@option
                    }
                    close()
                    executeQuickCommand(player, command)
                }
            }
            repeat((perPage - pageItems.size).coerceAtLeast(0)) { space() }

            column(3) {
                option(if (curPage > 1) "[cyan]◀ 上一页" else "[gray]上一页") {
                    if (curPage > 1) {
                        selectedPage = curPage - 1
                        refresh()
                    }
                }
                option("[white]第 $curPage / $totalPages 页") { refresh() }
                option(if (curPage < totalPages) "[cyan]下一页 ▶" else "[gray]下一页") {
                    if (curPage < totalPages) {
                        selectedPage = curPage + 1
                        refresh()
                    }
                }
            }
        }
        option("[cyan]查看 /vote 完整列表", icon = "list") {
            close()
            launch(Dispatchers.game) { RootCommands.handleInput("/vote", player, "/") }
        }
    }.send().awaitWithTimeout(90.seconds)
}

command("quickops", "协管快捷操作：列出所有投票项并可直接执行") {
    aliases = listOf("快捷操作", "协管菜单", "qops", "opmenu")
    body {
        val operator = player
            ?: returnReply("[red]该菜单需要在游戏内由玩家打开。".with())
        if (!canUseQuickOps(operator)) {
            returnReply("[red]权限不足：需要 3++ 级及以上协管。".with())
        }
        openQuickOpsMenu(operator)
    }
}

PermissionApi.registerDefault("wayzer.admin.quickOps", group = "@admin")

