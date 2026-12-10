@file:Depends("coreMindustry/menu", "调用标准菜单弹窗")
@file:Depends("wayzer/vote", "投票实现")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")

package wayzer.cmds

import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.MsgType
import coreMindustry.lib.PlayerCommandReceiver
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.actionRow
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.compactNavTile
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.hasPermission
import coreMindustry.lib.pagerBar
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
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
    val trustCode = with(trustLevel) { getTrustLevelDisplayCode(viewerUid, player) }
    val directItems = visible.filter { !needsArgument(it) }
    val argItems = visible.filter { needsArgument(it) }
    val orderedItems = directItems + argItems
    val useFullScreen = orderedItems.size > 6
    val pageSize = 8

    fun UiContainerScope.renderStatusCard() {
        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
            accentGroupHeading(
                text = "协管快捷运维",
                accentColor = MenuV4Theme.DANGER,
                textColor = MenuV4Theme.TEXT_PRIMARY,
                rightHint = "共 ${visible.size} 项",
                padTop = 0f,
                padBottom = 4f,
            )
            row()
            divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
            row()
            label(
                text = "${MenuV4Theme.tint(MenuV4Theme.INFO, "身份：")}[#f2f4f8]$trustCode[]  [lightgray]|  [lightgray]点击投票项免投票直接执行；${MenuV4Theme.tint(MenuV4Theme.WARNING, "[参数]")} [lightgray]项需在聊天补参数。",
                align = "left",
                wrap = true,
                cell = { growX(); padTop(2f) },
            )
        }
    }

    fun UiContainerScope.renderCommandItem(
        command: CommandInfo,
        act: MenuV4Action,
        isLast: Boolean,
    ) {
        val requireArg = needsArgument(command)
        val desc = command.description.toString().trim()
        val subtitle = when {
            requireArg && desc.isNotBlank() -> "$desc  |  用法：/vote ${command.name} ${command.usage}"
            requireArg -> "用法：/vote ${command.name} ${command.usage}"
            desc.isNotBlank() -> desc
            else -> null
        }
        actionRow(
            title = "[#f2f4f8]${command.name}[]",
            subtitle = subtitle,
            icon = if (requireArg) "edit" else "play",
            iconColor = if (requireArg) MenuV4Theme.WARNING else MenuV4Theme.SUCCESS,
            trailing = if (requireArg) {
                MenuV4Theme.tint(MenuV4Theme.WARNING, "参数")
            } else {
                MenuV4Theme.tint(MenuV4Theme.SUCCESS, "执行")
            },
            minHeight = MenuV4Theme.ROW_HEIGHT_ACTION,
            action = act,
            cell = { growX(); padBottom(if (isLast) 0f else MenuV4Theme.ROW_GAP) },
        )
    }

    MenuV4.open(
        player = player,
        title = "协管快捷操作",
        fillScreen = useFullScreen,
        timeout = 90.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        if (!useFullScreen) rootAlign = "center"
        var selectedPage by state(1, keyPrefix = "quickOpsPage")
        val selfMenu = this

        ui {
            val hasBreadcrumb = MenuNav.peek(player) != null
            val voteListAct = action("qops_vote_list") {
                selfMenu.close()
                launch(Dispatchers.game) { RootCommands.handleInput("/vote", player, "/") }
            }

            if (!useFullScreen) {
                val directActions = directItems.mapIndexed { idx, cmd ->
                    cmd to action("qops_direct_${cmd.name}_$idx") {
                        selfMenu.close()
                        executeQuickCommand(player, cmd)
                    }
                }
                val argActions = argItems.mapIndexed { idx, cmd ->
                    cmd to action("qops_arg_${cmd.name}_$idx") {
                        player.sendMessage(
                            "[yellow]该投票项需要参数，请使用指令：/vote ${cmd.name} ${cmd.usage}".with()
                        )
                        MenuV4Toast.info(player, "[yellow]请使用指令：/vote ${cmd.name} ${cmd.usage}", 4f)
                    }
                }

                responsiveModal(560f, 424f, background = null, margin = 0f) {
                    if (hasBreadcrumb) {
                        breadcrumbBar("快捷运维", cell = { growX(); padBottom(4f) })
                        row()
                    }
                    renderStatusCard()
                    row()
                    if (visible.isEmpty()) {
                        emptyState(
                            message = "[yellow]当前没有可用的投票项。",
                            icon = "infoCircle",
                            cell = { growX(); padTop(6f) },
                        )
                    } else {
                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padTop(6f) }) {
                            if (directActions.isNotEmpty()) {
                                accentGroupHeading(
                                    text = "免投票直接执行",
                                    accentColor = MenuV4Theme.SUCCESS,
                                    rightHint = "${directActions.size} 项",
                                    padTop = 0f,
                                    padBottom = 4f,
                                )
                                row()
                                directActions.forEachIndexed { idx, (cmd, act) ->
                                    if (idx > 0) row()
                                    renderCommandItem(cmd, act, idx == directActions.lastIndex)
                                }
                            }
                            if (argActions.isNotEmpty()) {
                                if (directActions.isNotEmpty()) row()
                                accentGroupHeading(
                                    text = "需补参数（点击看用法）",
                                    accentColor = MenuV4Theme.WARNING,
                                    rightHint = "${argActions.size} 项",
                                    padTop = if (directActions.isNotEmpty()) 8f else 0f,
                                    padBottom = 4f,
                                )
                                row()
                                argActions.forEachIndexed { idx, (cmd, act) ->
                                    if (idx > 0) row()
                                    renderCommandItem(cmd, act, idx == argActions.lastIndex)
                                }
                            }
                        }
                    }
                    row()
                    table(cell = { growX(); padTop(6f) }) {
                        compactNavTile(
                            title = MenuV4Theme.tint(MenuV4Theme.INFO, "查看 /vote 完整列表"),
                            icon = "list",
                            iconColor = MenuV4Theme.INFO,
                            trailing = "[lightgray]/vote",
                            action = voteListAct,
                            cell = { growX() },
                        )
                    }
                }
            } else {
                table(align = "top", cell = { grow(); maxWidth(720f); pad(6f) }) {
                    if (hasBreadcrumb) {
                        breadcrumbBar("快捷运维", cell = { growX(); padBottom(4f) })
                        row()
                    }
                    renderStatusCard()
                    row()
                    region("quickops_list_body", align = "top", cell = { grow(); padTop(6f) }) {
                        val totalPages = ((orderedItems.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                        val curPage = selectedPage.coerceIn(1, totalPages)
                        selectedPage = curPage
                        val pageItems = orderedItems.drop((curPage - 1) * pageSize).take(pageSize)
                        val pageActions = pageItems.mapIndexed { idx, cmd ->
                            val requireArg = needsArgument(cmd)
                            cmd to action("qops_p${curPage}_${cmd.name}_$idx") {
                                if (requireArg) {
                                    player.sendMessage(
                                        "[yellow]该投票项需要参数，请使用指令：/vote ${cmd.name} ${cmd.usage}".with()
                                    )
                                    MenuV4Toast.info(player, "[yellow]请使用指令：/vote ${cmd.name} ${cmd.usage}", 4f)
                                    return@action
                                }
                                selfMenu.close()
                                executeQuickCommand(player, cmd)
                            }
                        }
                        val prevAct = action("qops_prev_page") {
                            if (selectedPage > 1) {
                                selectedPage -= 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("quickops_list_body")
                            }
                        }
                        val nextAct = action("qops_next_page") {
                            if (selectedPage < totalPages) {
                                selectedPage += 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("quickops_list_body")
                            }
                        }
                        val pageDirect = pageActions.filter { !needsArgument(it.first) }
                        val pageArg = pageActions.filter { needsArgument(it.first) }

                        pane(style = "smallPane", align = "top", cell = { grow() }) {
                            responsiveListColumn(
                                desktopWidth = 680f,
                                mediumWidth = null,
                                compactWidth = 420f,
                                desktopBp = 740,
                            ) {
                                if (pageDirect.isNotEmpty()) {
                                    accentGroupHeading(
                                        text = "免投票直接执行",
                                        accentColor = MenuV4Theme.SUCCESS,
                                        rightHint = "${pageDirect.size} 项",
                                        padTop = 2f,
                                        padBottom = 4f,
                                    )
                                    row()
                                    pageDirect.forEachIndexed { idx, (cmd, act) ->
                                        if (idx > 0) row()
                                        renderCommandItem(cmd, act, idx == pageDirect.lastIndex && pageArg.isEmpty())
                                    }
                                }
                                if (pageArg.isNotEmpty()) {
                                    if (pageDirect.isNotEmpty()) row()
                                    accentGroupHeading(
                                        text = "需补参数（点击看用法）",
                                        accentColor = MenuV4Theme.WARNING,
                                        rightHint = "${pageArg.size} 项",
                                        padTop = if (pageDirect.isNotEmpty()) 8f else 2f,
                                        padBottom = 4f,
                                    )
                                    row()
                                    pageArg.forEachIndexed { idx, (cmd, act) ->
                                        if (idx > 0) row()
                                        renderCommandItem(cmd, act, idx == pageArg.lastIndex)
                                    }
                                }
                            }
                        }
                        if (totalPages > 1) {
                            row()
                            pagerBar(
                                page = curPage,
                                totalPages = totalPages,
                                onPrev = prevAct,
                                onNext = nextAct,
                                extraText = "共 ${orderedItems.size} 项",
                            )
                        }
                    }
                    row()
                    table(cell = { growX(); padTop(6f) }) {
                        compactNavTile(
                            title = MenuV4Theme.tint(MenuV4Theme.INFO, "查看 /vote 完整列表"),
                            icon = "list",
                            iconColor = MenuV4Theme.INFO,
                            trailing = "[lightgray]/vote",
                            action = voteListAct,
                            cell = { growX() },
                        )
                    }
                }
            }
        }
    }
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

