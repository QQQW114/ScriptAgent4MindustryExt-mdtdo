@file:Depends("wayzer/vote", "投票实现")
@file:Depends("wayzer/user/ban", "禁封实现")
@file:Depends("coreMindustry/utilTextInput", "输入理由")
@file:Depends("coreMindustry/menu", "菜单选人")

package wayzer.cmds

import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.actionRow
import coreMindustry.lib.divider
import coreMindustry.lib.pagerBar
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import wayzer.VoteEvent
import kotlin.time.Duration.Companion.seconds

fun CommandContext.readArg(): String? = arg.firstOrNull().also { arg = arg.drop(1) }

private suspend fun pickKickTarget(viewer: Player): Player? {
    val allPlayers = Groups.player.toList()
    if (allPlayers.isEmpty()) return null
    val useFullScreen = allPlayers.size > 8
    val pageSize = 8
    var chosen: Player? = null
    MenuV4.open(
        player = viewer,
        title = "选择目标玩家",
        fillScreen = useFullScreen,
        timeout = 60.seconds,
    ) {
        if (!useFullScreen) rootAlign = "center"
        var page by state(1)
        ui {
            val selfMenu = this@open
            if (!useFullScreen) {
                val rowActions = allPlayers.mapIndexed { idx, target ->
                    target to action("votekick_pick_${target.id}_$idx") {
                        chosen = target
                        selfMenu.close()
                    }
                }
                responsiveModal(
                    desktopWidth = 540f,
                    compactWidth = 420f,
                    breakpoint = 580,
                    background = MenuV4Theme.SURFACE_TOOLBAR,
                    margin = 14f,
                ) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前在线 ${allPlayers.size} 人 · 点击选择目标玩家"),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(8f) },
                    )
                    row()
                    divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                    row()
                    table(cell = { growX() }) {
                        rowActions.forEachIndexed { idx, (target, act) ->
                            if (idx > 0) row()
                            val shortId = PlayerData[target].shortId
                            actionRow(
                                title = "[#f2f4f8]${target.name}[]",
                                icon = "players",
                                iconColor = MenuV4Theme.TEXT_SECONDARY,
                                trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#$shortId"),
                                minHeight = MenuV4Theme.ROW_HEIGHT_ACTION,
                                action = act,
                                cell = { growX(); padBottom(if (idx == rowActions.lastIndex) 0f else 4f) },
                            )
                        }
                    }
                }
            } else {
                val totalPages = ((allPlayers.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                table(align = "top", cell = { grow(); maxWidth(640f); pad(6f) }) {
                    region("votekick_list_body", align = "top", cell = { grow() }) {
                        val curPage = page.coerceIn(1, totalPages)
                        page = curPage
                        val slice = allPlayers.drop((curPage - 1) * pageSize).take(pageSize)
                        val rowActions = slice.mapIndexed { idx, target ->
                            action("votekick_pick_p${curPage}_${target.id}_$idx") {
                                chosen = target
                                selfMenu.close()
                            }
                        }
                        val prevAct = action("votekick_prev_page") {
                            if (page > 1) {
                                page -= 1
                                selfMenu.updateRegion("votekick_list_body")
                            }
                        }
                        val nextAct = action("votekick_next_page") {
                            if (page < totalPages) {
                                page += 1
                                selfMenu.updateRegion("votekick_list_body")
                            }
                        }
                        label(
                            MenuV4Theme.tint(
                                MenuV4Theme.TEXT_SECONDARY,
                                "共 ${allPlayers.size} 名在线玩家 · 第 $curPage / $totalPages 页 · 点击选择目标玩家",
                            ),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f); padBottom(6f); padLeft(2f) },
                        )
                        row()
                        pane(style = "smallPane", align = "top", cell = { grow() }) {
                            responsiveListColumn(desktopWidth = 600f, mediumWidth = 540f, compactWidth = 420f) {
                                slice.forEachIndexed { idx, target ->
                                    if (idx > 0) row()
                                    val shortId = PlayerData[target].shortId
                                    actionRow(
                                        title = "[#f2f4f8]${target.name}[]",
                                        icon = "players",
                                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                                        trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#$shortId"),
                                        minHeight = MenuV4Theme.ROW_HEIGHT_ACTION,
                                        action = rowActions[idx],
                                        cell = { growX(); padBottom(4f) },
                                    )
                                }
                            }
                        }
                        row()
                        pagerBar(
                            page = curPage,
                            totalPages = totalPages,
                            onPrev = prevAct,
                            onNext = nextAct,
                            extraText = "共 ${allPlayers.size} 人",
                        )
                    }
                }
            }
        }
    }
    return chosen
}

suspend fun CommandContext.getTarget(): Player {
    val id = readArg() ?: player?.let { player ->
        pickKickTarget(player)?.let { return it }
        null
    } ?: returnReply("[red]请输入玩家名/三位id".with())
    if (id.startsWith("#"))
        Groups.player.getByID(id.substring(1).toIntOrNull() ?: 0)?.let { return it }
    //Try find by name
    val allPlayers = Groups.player.associateBy { it.name.replace(" ", "") }
    for (addLen in 0..arg.size) {
        val argAsName = id + arg.take(addLen).joinToString("")
        val found = allPlayers[argAsName] ?: continue
        arg = arg.drop(addLen)
        return found
    }
    //find by uuid
    return PlayerData.findByShortId(id)?.player
        ?: Groups.player.find { it.uuid() == id || PlayerData[it].id == id || PlayerData[it].shortId.equals(id, ignoreCase = true) }
        ?: returnReply("[red]请输入正确的玩家名".with())
}

val textInput = contextScript<coreMindustry.UtilTextInput>()
suspend fun CommandContext.getInput(name: String, whenEmpty: VarString): String {
    return arg.takeIf { it.isNotEmpty() }?.joinToString(" ")
        ?: player?.let { p ->
            (textInput.textInput(p, "请在60s内输入$name") ?: returnReply("[yellow]已取消输入".with()))
                .takeIf { it.isNotBlank() }
        } ?: returnReply(whenEmpty)
}

val banImpl = contextScript<wayzer.user.Ban>()

suspend fun startKickVote(starter: Player, target: Player, reason: String): Boolean {
    val event = VoteEvent(
        thisScript, starter,
        voteDesc = "踢人(踢出[red]{target}[yellow])".with("target" to target),
        extDesc = "[red]理由: [yellow]${reason}",
        // 作用于他人：禁止游客发起（2026-09-27 用户要求）
        guestForbidden = true,
    )
    val snapshot = PlayerData[target]
    if (!event.awaitResult()) return false
    if (target.hasPermission("wayzer.admin.skipKick")) {
        broadcast("[red]错误：[white]${target.name}[red]为管理员，如有问题请与服主联系".with())
        return false
    }
    banImpl.ban(snapshot, 60, "投票踢出: $reason", starter)
    return true
}

command("kick", "[red]踢出玩家[gray]（需50%同意）".with(), commands = VoteEvent.VoteCommands) {
    aliases = listOf("踢出")
    usage = "<玩家名/id> <理由>"
    requirePermission("wayzer.vote.kick")
    body {
        // 作用于他人的投票禁止游客发起：先拦一次，免得游客先选人/填理由再被拒（2026-09-27 用户要求）。
        VoteEvent.guestVoteBlockReason(player!!)?.let { returnReply(it.with()) }
        val target = getTarget()
        val reason = getInput("踢人理由", "[red]投票踢人需要理由".with())
        val player = player!!
        startKickVote(player, target, reason)
    }
}

PermissionApi.registerDefault("wayzer.admin.skipKick", group = "@admin")
