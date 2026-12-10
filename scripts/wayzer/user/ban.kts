@file:Depends("coreLibrary/extApi/rpcService", "远程调用")
@file:Depends("wayzer/user/accountIpGuard", "风险IP标记")
@file:Depends("wayzer/security/securityGuard", "IP封禁列表")
@file:Depends("coreMindustry/menu", "封禁管理菜单")
@file:Depends("wayzer/user/trustLevel", "3++协管分层权限")

package wayzer.user

import arc.util.Scaling
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mindustry.gen.Player
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.security.SecurityGuard
import java.io.Serializable
import java.rmi.Remote
import java.rmi.RemoteException
import java.text.DateFormat
import java.time.Duration
import java.time.Instant
import java.util.*

data class PlayerBan(
    val recordId: Int,
    val ids: Set<String>,
    val reason: String,
    val operator: String?,
    val createTime: Instant,
    val endTime: Instant
) : Serializable

interface PlayerBanStore : Remote {
    @Throws(RemoteException::class)
    fun findNotEnd(id: String): PlayerBan?
    @Throws(RemoteException::class)
    fun findNotEndByShortId(shortId: String): PlayerBan?
    @Throws(RemoteException::class)
    fun listActive(): List<PlayerBan>
    @Throws(RemoteException::class)
    fun create(
        ids: Set<String>,
        duration: Duration,
        reason: String,
        operator: String?
    ): PlayerBan
    @Throws(RemoteException::class)
    fun delete(record: Int): PlayerBan?
}

val rpcService = contextScript<coreLibrary.extApi.RpcService>()
val store get() = rpcService.get<PlayerBanStore>()
val ipGuard = contextScript<AccountIpGuard>()
val securityGuard = contextScript<SecurityGuard>()
val trustLevel = contextScript<TrustLevel>()

private enum class BanMenuKind { PLAYER, IP }

private data class BanMenuEntry(
    val kind: BanMenuKind,
    val key: String,
    val title: String,
    val subtitle: String,
    val reason: String,
    val operator: String,
    val operatorUid: String?,
    val untilMillis: Long,
    val subjectName: String,
    val subjectIdText: String,
    val idsList: List<String> = emptyList(),
    val recordId: Int? = null,
    val createTimeText: String? = null,
    val endTimeText: String? = null,
    val targetUuid: String? = null,
    val targetIp: String? = null,
)

private fun formatBanRemaining(untilMillis: Long): String {
    var seconds = ((untilMillis - System.currentTimeMillis() + 999L) / 1000L).coerceAtLeast(0L)
    if (seconds <= 0L) return "已到期"
    val days = seconds / 86_400L
    seconds %= 86_400L
    val hours = seconds / 3_600L
    seconds %= 3_600L
    val minutes = seconds / 60L
    seconds %= 60L
    return buildList {
        if (days > 0) add("${days}天")
        if (hours > 0 || days > 0) add("${hours}时")
        if (minutes > 0 || hours > 0 || days > 0) add("${minutes}分")
        add("${seconds}秒")
    }.joinToString("")
}

private fun resolveKnownPlayerData(ban: PlayerBan): PlayerData? =
    ban.ids.asSequence().mapNotNull { PlayerData.findByShortId(it) }.firstOrNull()

private fun PlayerBan.toMenuEntry(subjectNames: Map<String, String?>): BanMenuEntry {
    val data = resolveKnownPlayerData(this)
    val name = data?.name
        ?: ids.asSequence().mapNotNull { subjectNames[it] }.firstOrNull { it.isNotBlank() }
        ?: "未知玩家"
    val displayId = data?.shortId ?: "封禁#$recordId"
    val cleanIds = ids.filter { it.isNotBlank() }.take(8)
    return BanMenuEntry(
        kind = BanMenuKind.PLAYER,
        key = recordId.toString(),
        title = "[red]玩家：[white]$name [lightgray]($displayId)",
        subtitle = "[lightgray]剩余 ${formatBanRemaining(endTime.toEpochMilli())} | 原因：${reason.replace('\n', ' ').take(42)}",
        reason = reason,
        operator = operator ?: "未知/系统",
        operatorUid = operator,
        untilMillis = endTime.toEpochMilli(),
        subjectName = name,
        subjectIdText = displayId,
        idsList = cleanIds,
        recordId = recordId,
        createTimeText = createTime.toString(),
        endTimeText = endTime.toString(),
    )
}

private suspend fun loadBanMenuEntries(): List<BanMenuEntry> {
    val playerBans = withContext(Dispatchers.IO) {
        val bans = store.listActive()
        val names = MdtStorage.getSubjectNames(bans.flatMap { it.ids })
        bans.map { it.toMenuEntry(names) }
    }
    val ipBans = with(securityGuard) {
        activeIpBanInfos().map { info ->
            val playerText = info.targetName?.takeIf { it.isNotBlank() } ?: "未知玩家"
            BanMenuEntry(
                kind = BanMenuKind.IP,
                key = info.ip,
                title = "[orange]IP：[white]${info.ip} [lightgray]($playerText)",
                subtitle = "[lightgray]剩余 ${formatBanRemaining(info.until)} | 原因：${info.reason.replace('\n', ' ').take(42)}",
                reason = info.reason,
                operator = info.operatorUid ?: "未知/系统",
                operatorUid = info.operatorUid,
                untilMillis = info.until,
                subjectName = playerText,
                subjectIdText = info.ip,
                targetUuid = info.targetUuid,
                targetIp = info.ip,
            )
        }
    }
    return (playerBans + ipBans).sortedBy { it.untilMillis }
}

private fun canUnbanEntry(player: Player, entry: BanMenuEntry): Boolean = with(trustLevel) {
    // 3++协管拥有全部解/ban权限：可解除任意操作人的封禁（目标分层边界仍由封禁规则控制）。
    isTrustAdmin(player) || isPluginAdmin(player)
}

private suspend fun openBanDetailModal(
    player: Player,
    entry: BanMenuEntry,
    onChanged: suspend () -> Unit,
) {
    val isPlayerBan = entry.kind == BanMenuKind.PLAYER
    val accent = if (isPlayerBan) MenuV4Theme.DANGER else MenuV4Theme.WARNING
    val kindLabel = if (isPlayerBan) "玩家/账号封禁" else "IP封禁"
    val canUnban = canUnbanEntry(player, entry)

    MenuV4.openModal(
        player = player,
        title = if (isPlayerBan) "玩家封禁详情" else "IP封禁详情",
        timeout = 90.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        ui {
            val backAct = action("ban_detail_back") { selfModal.close() }
            val unbanAct = if (canUnban) {
                action("ban_detail_unban") {
                    val confirmed = MenuV4.confirm(
                        player = player,
                        title = "确认解除封禁",
                        message = "确定要解除 [#f2f4f8]${entry.subjectName}[] (${MenuV4Theme.stripColorMarkup(entry.subjectIdText)}) 的$kindLabel 吗？\n[lightgray]原因：${entry.reason.ifBlank { "无" }}",
                        confirmText = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认解封"),
                        cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        confirmIcon = "ok",
                    )
                    if (!confirmed) return@action
                    val success = when (entry.kind) {
                        BanMenuKind.PLAYER -> withContext(Dispatchers.IO) { store.delete(entry.key.toInt()) != null }
                        BanMenuKind.IP -> with(securityGuard) { unbanIpForOperator(entry.key, player) }
                    }
                    if (success) {
                        player.sendMessage("[green]已解除封禁：[white]${entry.title}")
                        MenuV4Toast.info(player, "[green]已解除封禁", 2.5f)
                    } else {
                        player.sendMessage("[yellow]该封禁记录已不存在、已到期或你无权解除。")
                        MenuV4Toast.warn(player, '!', "封禁记录不存在或无权解除")
                    }
                    selfModal.close()
                    onChanged()
                }
            } else {
                null
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                background = null,
                margin = 0f,
            ) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                    accentGroupHeading(
                        text = "[#f2f4f8]${entry.subjectName}[]",
                        accentColor = accent,
                        textColor = MenuV4Theme.TEXT_PRIMARY,
                        rightHint = kindLabel,
                        padTop = 0f,
                        padBottom = 4f,
                    )
                    row()
                    divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX(); padBottom(8f) }) {
                        table(align = "left", cell = { growX(); padBottom(4f) }) {
                            label(MenuV4Theme.tint(MenuV4Theme.INFO, "剩余时长："), align = "left", cell = { padRight(6f) })
                            label(
                                MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, formatBanRemaining(entry.untilMillis)),
                                align = "left",
                                cell = { growX() },
                            )
                        }
                        row()
                        table(align = "left", cell = { growX(); padBottom(4f) }) {
                            label(MenuV4Theme.tint(MenuV4Theme.INFO, "操作人："), align = "left", cell = { padRight(6f) })
                            monoLabel(
                                text = MenuV4Theme.stripColorMarkup(entry.operator),
                                color = MenuV4Theme.TEXT_PRIMARY,
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                        if (isPlayerBan) {
                            row()
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "封禁记录："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = "#${entry.recordId ?: entry.key}",
                                    color = MenuV4Theme.TEXT_PRIMARY,
                                    align = "left",
                                    cell = { growX() },
                                )
                            }
                            row()
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "关联 ID："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = MenuV4Theme.stripColorMarkup(
                                        entry.idsList.joinToString(", ").ifBlank { "未知" }
                                    ),
                                    color = MenuV4Theme.TEXT_SECONDARY,
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                            row()
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "开始时间："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = entry.createTimeText ?: "未知",
                                    color = MenuV4Theme.TEXT_SECONDARY,
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                            row()
                            table(align = "left", cell = { growX() }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "结束时间："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = entry.endTimeText ?: "未知",
                                    color = MenuV4Theme.TEXT_SECONDARY,
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                        } else {
                            row()
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "封禁 IP："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = MenuV4Theme.stripColorMarkup(entry.targetIp ?: entry.key),
                                    color = MenuV4Theme.WARNING,
                                    align = "left",
                                    cell = { growX() },
                                )
                            }
                            row()
                            table(align = "left", cell = { growX() }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "目标 UUID："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = MenuV4Theme.stripColorMarkup(entry.targetUuid ?: "未知"),
                                    color = MenuV4Theme.TEXT_SECONDARY,
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                        }
                    }
                    row()
                    accentGroupHeading(
                        text = "封禁原因",
                        accentColor = MenuV4Theme.TEXT_MUTED,
                        textColor = MenuV4Theme.TEXT_SECONDARY,
                        padTop = 2f,
                        padBottom = 4f,
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX(); padBottom(10f) }) {
                        label(
                            text = "[#f2f4f8]${entry.reason.ifBlank { "未填写原因" }}[]",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    table(cell = { growX() }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                        if (unbanAct != null) {
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "立即解除封禁"),
                                icon = "ok",
                                iconSize = 18f,
                                iconGap = 8f,
                                iconColor = MenuV4Theme.SUCCESS,
                                style = "flatBordert",
                                action = unbanAct,
                            )
                        }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "返回列表"),
                            icon = "left",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            action = backAct,
                        )
                    }
                }
            }
        }
    }
}

private suspend fun openBanListMenu(player: Player) {
    val initialEntries = runCatching { loadBanMenuEntries() }.getOrElse {
        logger.warning("读取封禁列表失败: ${it.stackTraceToString()}")
        player.sendMessage("[red]读取封禁列表失败：[white]${it.message ?: it.javaClass.simpleName}")
        return
    }
    val pageSize = 8
    MenuV4.open(
        player = player,
        title = "封禁玩家与IP",
        fillScreen = true,
        timeout = 120.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var entries by state(initialEntries)
        var curPage by state(1)
        val selfMenu = this

        suspend fun reloadEntries(notify: Boolean = false) {
            val reloaded = runCatching { loadBanMenuEntries() }.getOrElse {
                logger.warning("刷新封禁列表失败: ${it.stackTraceToString()}")
                player.sendMessage("[red]刷新封禁列表失败：[white]${it.message ?: it.javaClass.simpleName}")
                return
            }
            entries = reloaded
            if (!selfMenu.isClosed) {
                selfMenu.updateRegion("ban_list_body")
                if (notify) MenuV4Toast.info(player, "[green]封禁列表已刷新", 2f)
            }
        }

        ui {
            val refreshAct = action("ban_list_refresh") { reloadEntries(notify = true) }

            table(align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); pad(6f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("封禁管理")
                    row()
                }
                region("ban_list_body", align = "top", cell = { grow() }) {
                    val totalCount = entries.size
                    val playerCount = entries.count { it.kind == BanMenuKind.PLAYER }
                    val ipCount = totalCount - playerCount

                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                        table(align = "left", cell = { growX() }) {
                            accentGroupHeading(
                                text = "当前有效封禁",
                                accentColor = MenuV4Theme.DANGER,
                                textColor = MenuV4Theme.TEXT_PRIMARY,
                                rightHint = "共 $totalCount 条（玩家 $playerCount / IP $ipCount）",
                                padTop = 0f,
                                padBottom = 2f,
                                cell = { growX() },
                            )
                            row()
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "按剩余时长升序排列 · 点击条目查看详情或解除封禁"),
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(2f) },
                            )
                        }
                        iconTextButton(
                            text = "刷新",
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 12f,
                            action = refreshAct,
                            cell = { height(38f); padLeft(8f); align("right") },
                        )
                    }
                    row()

                    if (entries.isEmpty()) {
                        emptyState(
                            message = "[green]当前没有未到期的玩家或IP封禁。",
                            icon = "ok",
                            actionText = "刷新列表",
                            onAction = refreshAct,
                            cell = { growX(); padTop(8f) },
                        )
                    } else {
                        val totalPages = ((totalCount + pageSize - 1) / pageSize).coerceAtLeast(1)
                        val safePage = curPage.coerceIn(1, totalPages)
                        curPage = safePage
                        val slice = entries.drop((safePage - 1) * pageSize).take(pageSize)

                        val prevAct = action("ban_prev_page") {
                            if (curPage > 1) {
                                curPage -= 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("ban_list_body")
                            }
                        }
                        val nextAct = action("ban_next_page") {
                            if (curPage < totalPages) {
                                curPage += 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("ban_list_body")
                            }
                        }
                        val itemActions = slice.mapIndexed { idx, entry ->
                            action("ban_item_p${safePage}_$idx") {
                                openBanDetailModal(player, entry) {
                                    reloadEntries(notify = false)
                                }
                            }
                        }

                        pane(style = "smallPane", align = "top", cell = { grow() }) {
                            responsiveListColumn(
                                desktopWidth = 780f,
                                mediumWidth = null,
                                compactWidth = 420f,
                                desktopBp = 820,
                            ) { colWidth ->
                                val isCompact = colWidth < 600f
                                slice.forEachIndexed { idx, entry ->
                                    if (idx > 0) row()
                                    val isPlayerBan = entry.kind == BanMenuKind.PLAYER
                                    val accent = if (isPlayerBan) MenuV4Theme.DANGER else MenuV4Theme.WARNING
                                    val kindLabel = if (isPlayerBan) "玩家" else "IP"
                                    val remainText = formatBanRemaining(entry.untilMillis)
                                    val shortReason = entry.reason.replace('\n', ' ').ifBlank { "未填写原因" }
                                    val cleanId = MenuV4Theme.stripColorMarkup(entry.subjectIdText)

                                    buttonTable(
                                        style = "flatBordert",
                                        margin = 0f,
                                        action = itemActions[idx],
                                        cell = { growX(); minHeight(56f); padBottom(MenuV4Theme.ROW_GAP) },
                                    ) {
                                        image(
                                            region = "whiteui",
                                            width = 4f,
                                            scaling = Scaling.stretch,
                                            color = accent,
                                            cell = { fillY() },
                                        )
                                        table(align = "left", cell = { growX(); pad(8f, 10f) }) {
                                            table(align = "left", cell = { growX() }) {
                                                pillTag(
                                                    text = MenuV4Theme.tint(accent, kindLabel),
                                                    bgColor = if (isPlayerBan) MenuV4Theme.SURFACE_ALERT_BG else MenuV4Theme.PILL_ACCENT_BG,
                                                    cell = { padRight(6f) },
                                                )
                                                label(
                                                    text = "[#f2f4f8]${entry.subjectName}[]",
                                                    align = "left",
                                                    wrap = isCompact,
                                                    cell = { padRight(6f); if (isCompact) growX() },
                                                )
                                                if (!isCompact) {
                                                    monoLabel(
                                                        text = cleanId,
                                                        color = MenuV4Theme.TEXT_MUTED,
                                                        align = "left",
                                                        cell = { growX() },
                                                    )
                                                    label(
                                                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "剩余 $remainText"),
                                                        align = "right",
                                                        cell = { padLeft(8f); align("right") },
                                                    )
                                                }
                                            }
                                            if (isCompact) {
                                                row()
                                                table(align = "left", cell = { growX(); padTop(2f) }) {
                                                    monoLabel(
                                                        text = cleanId,
                                                        color = MenuV4Theme.TEXT_MUTED,
                                                        align = "left",
                                                        cell = { growX() },
                                                    )
                                                    label(
                                                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "剩余 $remainText"),
                                                        align = "right",
                                                        cell = { padLeft(6f); align("right") },
                                                    )
                                                }
                                            }
                                            row()
                                            label(
                                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "原因：$shortReason"),
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); padTop(4f) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        row()
                        pagerBar(
                            page = safePage,
                            totalPages = totalPages,
                            onPrev = prevAct,
                            onNext = nextAct,
                            extraText = "共 $totalCount 条",
                        )
                    }
                }
            }
        }
    }
}

private suspend fun banListText(): String {
    val entries = loadBanMenuEntries()
    if (entries.isEmpty()) return "[green]当前没有未到期的玩家或IP封禁。"
    return entries.joinToString("\n", prefix = "[cyan]封禁玩家与IP：\n") { entry ->
        "${entry.title} [lightgray]剩余 ${formatBanRemaining(entry.untilMillis)}，原因：${entry.reason}"
    }
}

fun Player.kick(ban: PlayerBan) {
    fun format(instant: Instant) = DateFormat.getDateTimeInstance().format(Date.from(instant))
    kick(
        """
        [red]你已在该服被禁封[]
        [yellow]名字: ${name()}
        [green]原因: ${ban.reason} (封禁ID#${ban.recordId})
        [green]禁封时间: ${format(ban.createTime)}
        [green]解禁时间: ${format(ban.endTime)}
        [yellow]如有问题,请截图此页咨询管理员
    """.trimIndent(), 0
    )
}

suspend fun enforceActiveBanOnPlayer(player: Player, extraIds: Collection<String> = emptyList()): Boolean {
    val data = PlayerData[player]
    val candidateIds = linkedSetOf<String>().apply {
        if (data.authed) {
            // 已通过可信 USID 或密码完成认证的账号会话：仅校验账号主体与显式附加 ID，
            // 忽略未登录游客态产生的纯 UUID 封禁，防止他人冒充 UUID 被封反噬原主人。
            add(data.id)
            addAll(extraIds)
        } else {
            add(data.id)
            addAll(data.ids)
            add(player.uuid())
            addAll(extraIds)
        }
    }.filter { it.isNotBlank() }
    val ban = withContext(Dispatchers.IO) {
        candidateIds.asSequence().mapNotNull { store.findNotEnd(it) }.firstOrNull()
    } ?: return false
    withContext(Dispatchers.IO) {
        with(ipGuard) { markRiskIpForPlayer(player, "禁封账号尝试进入: ${ban.reason}") }
    }
    withContext(Dispatchers.game) {
        player.kick(ban)
    }
    return true
}

listen<EventType.PlayerConnect> {
    launch(Dispatchers.IO) {
        enforceActiveBanOnPlayer(it.player)
    }
}

onEnable {
    MdtStorage.activeBanEnforcer = { p, extraIds -> enforceActiveBanOnPlayer(p, extraIds) }
}

onDisable {
    MdtStorage.activeBanEnforcer = null
}

suspend fun ban(player: PlayerData, time: Int, reason: String, operate: Player?) {
    val (ban, resolvedOfflineIp) = withContext(Dispatchers.IO) {
        val created = store.create(
            player.ids,
            Duration.ofMinutes(time.toLong()), reason,
            operate?.let { PlayerData[it].id }
        )
        val offlineIp = if (player.player == null && player.authed) {
            runCatching { MdtStorage.getSubjectLastIp(player.id) }.getOrNull()
        } else null
        created to offlineIp
    }
    val riskReason = if (reason.startsWith("投票踢出")) reason else "账号被禁封: $reason"
    if (reason.startsWith("投票踢出")) {
        // 投票踢出先计入同IP 24小时窗口；达到 accountIpGuard 的阈值后再标记风险IP。
        with(ipGuard) { recordKickForPlayerData(player, riskReason, operate, resolvedOfflineIp) }
    } else {
        // 管理禁封或其它非投票封禁仍立即触发风险IP，避免被封账号换游客继续进入。
        with(ipGuard) { markRiskIpForPlayerData(player, riskReason, operate, resolvedOfflineIp) }
    }
    Groups.player.filter { p ->
        val d = PlayerData[p]
        if (player.authed) {
            d.id == player.id || d.id in player.ids || d.ids.any { it in player.ids }
        } else {
            // 对未登录游客执行封禁时，绝不踢出已通过可信认证的在线账号原主人。
            !d.authed && (d.id in player.ids || d.ids.any { it in player.ids })
        }
    }.forEach {
        it.kick(ban)
        broadcast("[red] 管理员禁封了{target.name},原因: [yellow]{reason}".with("target" to it, "reason" to reason))
    }
}

command("banX", "管理指令: 禁封") {
    usage = "<3位id> <时间|分钟> <原因>"
    requirePermission("wayzer.admin.ban")
    body {
        if (arg.size < 3) replyUsage()
        if (SelectorSyntax.isSelectorToken(arg[0])) {
            returnReply("[red]封禁指令禁止使用群体/目标选择器（{token}），请指定单个玩家（三位ID/UUID）。".with("token" to arg[0]))
        }
        val target = PlayerData.findByShortId(arg[0])
            ?: returnReply("[red]未找到目标, 请输入目标UUID/3位ID.".with())
        val time = arg[1].toIntOrNull()?.takeIf { it > 0 } ?: replyUsage()
        val reason = arg.slice(2 until arg.size).joinToString(" ")
        player?.let { operator ->
            if (!with(trustLevel) { canModerateTrustTarget(operator, target.id, target.player) }) {
                returnReply("[red]你不能封禁同级或更高等级的玩家。".with())
            }
        }

        ban(target, time, reason, player)
        reply("[green]已禁封{qq}".with("qq" to (target)))
    }
}
command("unbanX", "管理指令: 解禁") {
    usage = "<玩家3位ID/UUID/账号UID|封禁ID>"
    requirePermission("wayzer.admin.unban")
    body {
        if (arg.isEmpty()) replyUsage()
        val input = arg[0].trim()
        if (input.isEmpty()) replyUsage()
        val target = PlayerData.findByShortId(input)
        val candidateIds = linkedSetOf<String>().apply {
            if (target != null) {
                addAll(target.ids)
                add(target.id)
                add(target.uuid)
            }
            add(input)
        }
        val activeBan = withContext(Dispatchers.IO) {
            candidateIds.asSequence().mapNotNull { store.findNotEnd(it) }.firstOrNull()
                ?: input.takeIf { target == null && it.length == 3 }?.let { store.findNotEndByShortId(it) }
        }
        val selectedBan = activeBan ?: input.toIntOrNull()?.let { recordId ->
            withContext(Dispatchers.IO) { store.listActive().firstOrNull { it.recordId == recordId } }
        } ?: returnReply("[red]找不到目标账号的未过期封禁记录，检查玩家3位ID/UUID/账号UID是否正确".with())
        val ban = withContext(Dispatchers.IO) { store.delete(selectedBan.recordId) }
            ?: returnReply("[yellow]该封禁记录已不存在或已过期。".with())
        logger.info("unban ${ban.ids} ${ban.endTime} ${ban.reason}")
        val targetText = target?.let { "${it.name}(${it.shortId})" } ?: input
        reply("[green]解禁成功: [white]{target}[]，封禁ID#{id}，禁封原因: {reason}".with(
            "target" to targetText,
            "id" to ban.recordId,
            "reason" to ban.reason
        ))
    }
}
command("banlist", "管理指令：查看玩家/IP封禁并快速解封") {
    aliases = listOf("bans", "封禁列表", "封禁管理")
    requirePermission("wayzer.admin.banList")
    body {
        val p = player
        if (p != null) openBanListMenu(p)
        else reply(runCatching { banListText() }.getOrElse { "[red]读取封禁列表失败：[white]${it.message ?: it.javaClass.simpleName}" }.with())
    }
}
PermissionApi.registerDefault("wayzer.admin.ban", "wayzer.admin.unban", "wayzer.admin.banList", group = "@admin")
