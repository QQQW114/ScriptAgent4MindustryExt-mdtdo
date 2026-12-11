@file:Depends("coreLibrary/extApi/rpcService", "远程调用")
@file:Depends("wayzer/user/accountIpGuard", "风险IP标记")
@file:Depends("wayzer/security/securityGuard", "IP封禁列表")
@file:Depends("coreMindustry/menu", "封禁管理菜单")
@file:Depends("wayzer/user/trustLevel", "3++协管分层权限")
@file:Depends("wayzer/user/shortID", "3位短ID解析")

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
import coreMindustry.lib.listenPacket2Server
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mindustry.gen.AdminRequestCallPacket
import mindustry.gen.Player
import mindustry.net.Packets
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
val shortID = contextScript<ShortID>()

private enum class BanMenuKind { PLAYER, IP, NATIVE_ID, NATIVE_IP, NATIVE_SUBNET }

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
    val alsoNative: Boolean = false,
) {
    val isPermanent: Boolean get() = untilMillis == Long.MAX_VALUE
    val isPlayerLike: Boolean get() = kind == BanMenuKind.PLAYER || kind == BanMenuKind.NATIVE_ID
    val isIpLike: Boolean get() = kind == BanMenuKind.IP || kind == BanMenuKind.NATIVE_IP || kind == BanMenuKind.NATIVE_SUBNET
}

private data class NativePlayerBanSnapshot(
    val uuid: String,
    val shortId: String,
    val lastName: String,
    val lastIp: String,
    val ips: List<String>,
    val names: List<String>,
)

private data class NativeUnbannedUuid(
    val uuid: String,
    val shortId: String,
    val lastName: String,
    val relatedIps: List<String>,
)

private fun formatBanRemaining(untilMillis: Long): String {
    if (untilMillis == Long.MAX_VALUE) return "永久(原版)"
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

private fun formatEntryDurationLabel(entry: BanMenuEntry): String =
    if (entry.isPermanent) "原版永久" else "剩余 ${formatBanRemaining(entry.untilMillis)}"

private suspend fun snapshotNativePlayerBans(): List<NativePlayerBanSnapshot> = withContext(Dispatchers.game) {
    val admins = netServer?.admins ?: return@withContext emptyList()
    synchronized(admins) {
        buildList {
            for (info in admins.banned) {
                add(
                    NativePlayerBanSnapshot(
                        uuid = info.id,
                        shortId = shortID.shortStr(info.id),
                        lastName = info.plainLastName().ifBlank { info.lastName }.ifBlank { "未知玩家" },
                        lastIp = info.lastIP.orEmpty(),
                        ips = buildList { for (ip in info.ips) if (!ip.isNullOrBlank()) add(ip) }.distinct(),
                        names = buildList { for (n in info.names) if (!n.isNullOrBlank()) add(n) }.distinct(),
                    )
                )
            }
        }
    }
}

private suspend fun unbanNativePlayerIds(uuids: Collection<String>): List<NativeUnbannedUuid> {
    val targets = uuids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (targets.isEmpty()) return emptyList()
    return withContext(Dispatchers.game) {
        val admins = netServer?.admins ?: return@withContext emptyList()
        val lifted = mutableListOf<NativeUnbannedUuid>()
        synchronized(admins) {
            for (uuid in targets) {
                val info = admins.getInfoOptional(uuid) ?: continue
                if (!info.banned) continue
                val lastName = info.plainLastName().ifBlank { info.lastName }.ifBlank { "未知玩家" }
                val ips = linkedSetOf<String>().apply {
                    if (!info.lastIP.isNullOrBlank()) add(info.lastIP)
                    for (ip in info.ips) {
                        if (!ip.isNullOrBlank()) add(ip)
                    }
                }.toList()
                if (admins.unbanPlayerID(uuid)) {
                    for (ip in ips) {
                        admins.kickedIPs.remove(ip)
                    }
                    lifted += NativeUnbannedUuid(
                        uuid = uuid,
                        shortId = shortID.shortStr(uuid),
                        lastName = lastName,
                        relatedIps = ips,
                    )
                }
            }
            if (lifted.isNotEmpty()) {
                admins.forceSave()
            }
        }
        lifted
    }
}

private suspend fun findMatchingNativeSnapshotsForSubjects(subjectIds: Collection<String>): List<NativePlayerBanSnapshot> {
    val normalized = subjectIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    if (normalized.isEmpty()) return emptyList()
    val nativeList = snapshotNativePlayerBans()
    if (nativeList.isEmpty()) return emptyList()
    val accountIds = normalized.filter { it.startsWith("account:") }.toSet()
    val directMatches = nativeList.filter { snap -> snap.uuid in normalized }.toMutableList()
    if (accountIds.isNotEmpty()) {
        val already = directMatches.map { it.uuid }.toSet()
        val extra = withContext(Dispatchers.IO) {
            nativeList.filter { snap ->
                if (snap.uuid in already) return@filter false
                val acc = MdtStorage.getAccountForGameUuid(snap.uuid) ?: return@filter false
                MdtStorage.accountSubjectUid(acc.id) in accountIds
            }
        }
        directMatches += extra
    }
    return directMatches
}

private suspend fun buildCollateralIpWarning(ips: Collection<String>): String {
    val cleanIps = ips.map { it.trim() }.filter { it.isNotEmpty() && it != "unknown" }.distinct()
    if (cleanIps.isEmpty()) return ""
    val guardBanSet = with(securityGuard) { activeIpBanInfos().map { it.ip }.toSet() }
    val warnings = mutableListOf<String>()
    for (ip in cleanIps) {
        val status = with(securityGuard) { queryNativeIpStatus(ip) }
        val reasons = buildList {
            if (ip in guardBanSet) add("风控IP封禁")
            if (status.ipBanned || status.linkedBannedUuids.isNotEmpty()) {
                val uuidNote = if (status.linkedBannedUuids.isNotEmpty()) "(含关联UUID ${status.linkedBannedUuids.size}个)" else ""
                add("原版IP连坐封禁$uuidNote")
            }
            if (status.matchedSubnets.isNotEmpty()) add("原版网段(${status.matchedSubnets.joinToString(",")})")
            if (status.dosBlacklisted) add("原版DOS黑名单")
        }
        if (reasons.isNotEmpty()) {
            warnings += "$ip [${reasons.joinToString("+")}] -> 可用 /unbanip $ip"
        }
    }
    return if (warnings.isEmpty()) ""
    else "\n[yellow]提示：目标历史IP仍存在拦截（${warnings.joinToString("；")}）"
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
    val guardInfos = with(securityGuard) { activeIpBanInfos() }
    val nativeIpSnapshots = with(securityGuard) { snapshotNativeIpBans() }
    val nativeExactIpSet = nativeIpSnapshots.filter { !it.isSubnet }.map { it.ipOrSubnet }.toSet()
    val guardIpSet = guardInfos.map { it.ip }.toSet()

    val ipBans = guardInfos.map { info ->
        val playerText = info.targetName?.takeIf { it.isNotBlank() } ?: "未知玩家"
        val alsoNative = info.ip in nativeExactIpSet
        val nativeSuffix = if (alsoNative) " | 含原版" else ""
        BanMenuEntry(
            kind = BanMenuKind.IP,
            key = info.ip,
            title = "[orange]IP：[white]${info.ip} [lightgray]($playerText)",
            subtitle = "[lightgray]剩余 ${formatBanRemaining(info.until)} | 原因：${info.reason.replace('\n', ' ').take(42)}$nativeSuffix",
            reason = if (alsoNative) "${info.reason}（同时命中原版 settings.bin）" else info.reason,
            operator = info.operatorUid ?: "未知/系统",
            operatorUid = info.operatorUid,
            untilMillis = info.until,
            subjectName = playerText,
            subjectIdText = info.ip,
            targetUuid = info.targetUuid,
            targetIp = info.ip,
            alsoNative = alsoNative,
        )
    }

    val nativeIdBans = snapshotNativePlayerBans().map { snap ->
        val idsSummary = buildList {
            add("#${snap.shortId}")
            if (snap.lastIp.isNotBlank()) add("最近IP:${snap.lastIp}")
            snap.ips.filter { it != snap.lastIp }.take(2).forEach { add("历史IP:$it") }
        }
        BanMenuEntry(
            kind = BanMenuKind.NATIVE_ID,
            key = snap.uuid,
            title = "[scarlet]原版UUID：[white]${snap.lastName} [lightgray](#${snap.shortId})",
            subtitle = "[lightgray]永久(原版settings.bin) | UUID: ${snap.uuid.take(12)}...",
            reason = "原版 settings.bin 永久账号封禁（如来自玩家列表原版封禁或控制台 ban）",
            operator = "原版内核 / 控制台",
            operatorUid = null,
            untilMillis = Long.MAX_VALUE,
            subjectName = snap.lastName,
            subjectIdText = "#${snap.shortId}",
            idsList = idsSummary,
            targetUuid = snap.uuid,
            targetIp = snap.lastIp.takeIf { it.isNotBlank() },
            alsoNative = true,
        )
    }

    val nativeIpOnlyBans = nativeIpSnapshots
        .filter { it.isSubnet || it.ipOrSubnet !in guardIpSet }
        .map { snap ->
            val kind = if (snap.isSubnet) BanMenuKind.NATIVE_SUBNET else BanMenuKind.NATIVE_IP
            val nameText = snap.targetName?.takeIf { it.isNotBlank() }
                ?: if (snap.isSubnet) "原版网段前缀" else "原版IP封禁"
            val tagTitle = if (snap.isSubnet) "[scarlet]原版网段：" else "[scarlet]原版IP："
            BanMenuEntry(
                kind = kind,
                key = snap.ipOrSubnet,
                title = "$tagTitle[white]${snap.ipOrSubnet} [lightgray]($nameText)",
                subtitle = "[lightgray]永久(原版settings.bin) | ${snap.reason}",
                reason = snap.reason,
                operator = "原版内核 / 控制台",
                operatorUid = null,
                untilMillis = Long.MAX_VALUE,
                subjectName = nameText,
                subjectIdText = snap.ipOrSubnet,
                targetUuid = snap.targetUuid,
                targetIp = snap.ipOrSubnet,
                alsoNative = true,
            )
        }

    return (playerBans + ipBans + nativeIdBans + nativeIpOnlyBans)
        .sortedWith(compareBy<BanMenuEntry> { it.untilMillis }.thenBy { it.kind.ordinal })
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
    val accent = if (entry.isPlayerLike) MenuV4Theme.DANGER else MenuV4Theme.WARNING
    val kindLabel = when (entry.kind) {
        BanMenuKind.PLAYER -> "玩家/账号封禁"
        BanMenuKind.IP -> "风控IP封禁"
        BanMenuKind.NATIVE_ID -> "原版UUID封禁"
        BanMenuKind.NATIVE_IP -> "原版IP封禁"
        BanMenuKind.NATIVE_SUBNET -> "原版网段封禁"
    }
    val canUnban = canUnbanEntry(player, entry)

    MenuV4.openModal(
        player = player,
        title = "${kindLabel}详情",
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
                    val (success, extraNote) = when (entry.kind) {
                        BanMenuKind.PLAYER -> {
                            val deleted = withContext(Dispatchers.IO) { store.delete(entry.key.toInt()) }
                            if (deleted != null) {
                                val extraNativeIds = findMatchingNativeSnapshotsForSubjects(deleted.ids).map { it.uuid }
                                val liftedNative = unbanNativePlayerIds(extraNativeIds)
                                val warn = buildCollateralIpWarning(liftedNative.flatMap { it.relatedIps })
                                val note = buildString {
                                    if (liftedNative.isNotEmpty()) append("（同步解除 ${liftedNative.size} 条原版UUID）")
                                    append(warn)
                                }
                                true to note
                            } else false to ""
                        }
                        BanMenuKind.IP, BanMenuKind.NATIVE_IP, BanMenuKind.NATIVE_SUBNET -> {
                            with(securityGuard) { unbanIpForOperator(entry.key, player) } to ""
                        }
                        BanMenuKind.NATIVE_ID -> {
                            val lifted = unbanNativePlayerIds(listOf(entry.key))
                            if (lifted.isNotEmpty()) {
                                true to buildCollateralIpWarning(lifted.flatMap { it.relatedIps })
                            } else false to ""
                        }
                    }
                    if (success) {
                        player.sendMessage("[green]已解除封禁：[white]${entry.title}$extraNote")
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
                        if (entry.kind == BanMenuKind.PLAYER) {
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
                        } else if (entry.kind == BanMenuKind.NATIVE_ID) {
                            row()
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "目标 UUID："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = MenuV4Theme.stripColorMarkup(entry.targetUuid ?: entry.key),
                                    color = MenuV4Theme.TEXT_PRIMARY,
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                            row()
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "最近 IP："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = MenuV4Theme.stripColorMarkup(entry.targetIp ?: "未知"),
                                    color = MenuV4Theme.WARNING,
                                    align = "left",
                                    cell = { growX() },
                                )
                            }
                            row()
                            table(align = "left", cell = { growX() }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, "关联信息："), align = "left", cell = { padRight(6f) })
                                monoLabel(
                                    text = MenuV4Theme.stripColorMarkup(entry.idsList.joinToString(", ").ifBlank { "无" }),
                                    color = MenuV4Theme.TEXT_SECONDARY,
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                        } else {
                            row()
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(MenuV4Theme.tint(MenuV4Theme.INFO, if (entry.kind == BanMenuKind.NATIVE_SUBNET) "网段前缀：" else "封禁 IP："), align = "left", cell = { padRight(6f) })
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
                    val ipCount = entries.count { it.kind == BanMenuKind.IP }
                    val nativeCount = totalCount - playerCount - ipCount
                    val summaryHint = if (nativeCount > 0) {
                        "共 $totalCount 条（玩家 $playerCount / IP $ipCount / 原版 $nativeCount）"
                    } else {
                        "共 $totalCount 条（玩家 $playerCount / IP $ipCount）"
                    }

                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                        table(align = "left", cell = { growX() }) {
                            accentGroupHeading(
                                text = "当前有效封禁",
                                accentColor = MenuV4Theme.DANGER,
                                textColor = MenuV4Theme.TEXT_PRIMARY,
                                rightHint = summaryHint,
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
                                    val accent = if (entry.isPlayerLike) MenuV4Theme.DANGER else MenuV4Theme.WARNING
                                    val kindLabel = when (entry.kind) {
                                        BanMenuKind.PLAYER -> "玩家"
                                        BanMenuKind.IP -> "IP"
                                        BanMenuKind.NATIVE_ID -> "原版"
                                        BanMenuKind.NATIVE_IP -> "原版IP"
                                        BanMenuKind.NATIVE_SUBNET -> "网段"
                                    }
                                    val remainLabel = formatEntryDurationLabel(entry)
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
                                                    bgColor = if (entry.isPlayerLike) MenuV4Theme.SURFACE_ALERT_BG else MenuV4Theme.PILL_ACCENT_BG,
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
                                                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, remainLabel),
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
                                                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, remainLabel),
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
    if (entries.isEmpty()) return "[green]当前没有未到期的玩家、IP或原版封禁。"
    return entries.joinToString("\n", prefix = "[cyan]封禁列表（玩家/IP/原版settings.bin）：\n") { entry ->
        "${entry.title} [lightgray]${formatEntryDurationLabel(entry)}，原因：${entry.reason}"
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

// 拦截原版玩家列表中的「封禁」按钮（AdminRequestCallPacket / AdminAction.ban），
// 防止 4 级原生管理员误触发原版永久封号 + 同 IP 连坐封禁（写入 settings.bin 绕过插件体系）。
listenPacket2Server<AdminRequestCallPacket> { con, packet ->
    if (packet.action != Packets.AdminAction.ban) return@listenPacket2Server true
    val operator = con.player ?: return@listenPacket2Server false
    val target = packet.other
    val targetText = if (target != null) {
        "${target.plainName().ifBlank { target.name }}(#${shortID.shortStr(target.uuid())})"
    } else {
        "未知目标"
    }
    if (!operator.admin && !operator.isLocal) {
        logger.warning(
            "[封禁拦截] 非原版管理员 ${operator.plainName()}(${operator.uuid()}) 尝试触发原版 AdminAction.ban，目标=$targetText"
        )
        return@listenPacket2Server false
    }
    val tipCmd = if (target != null) "/banX ${shortID.shortStr(target.uuid())} 60 原因" else "/banX <3位ID> <分钟> <原因>"
    logger.warning(
        "[封禁拦截] 已阻止 ${operator.plainName()}(${operator.uuid()}) 使用原版玩家列表「封禁」按钮，目标=$targetText"
    )
    operator.sendMessage(
        "[yellow][防误封拦截] 已禁用原版玩家列表「封禁」按钮（原版会永久封禁账号并连坐同IP玩家）。\n" +
            "[green]请改用：[white]双击目标玩家打开信息面板封禁，或输入指令 [cyan]$tipCmd[]"
    )
    false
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
command("unbanX", "管理指令: 解禁（同步解除原版 settings.bin 封禁）") {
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
        }
        if (selectedBan != null) {
            val ban = withContext(Dispatchers.IO) { store.delete(selectedBan.recordId) }
                ?: returnReply("[yellow]该封禁记录已不存在或已过期。".with())
            val allSubjectIds = linkedSetOf<String>().apply {
                addAll(candidateIds)
                addAll(ban.ids)
            }
            val nativeMatches = findMatchingNativeSnapshotsForSubjects(allSubjectIds)
            val liftedNative = unbanNativePlayerIds(nativeMatches.map { it.uuid })
            val collateralWarn = buildCollateralIpWarning(liftedNative.flatMap { it.relatedIps })
            logger.info("unban ${ban.ids} ${ban.endTime} ${ban.reason} native=${liftedNative.map { it.uuid }}")
            val targetText = target?.let { "${it.name}(${it.shortId})" } ?: input
            val nativeSuffix = if (liftedNative.isNotEmpty()) {
                "；同时解除 ${liftedNative.size} 条原版封禁(${liftedNative.joinToString(", ") { "${it.lastName}#${it.shortId}" }})"
            } else ""
            returnReply(
                "[green]解禁成功: [white]{target}[]，封禁ID#{id}，禁封原因: {reason}{nativeSuffix}{warn}".with(
                    "target" to targetText,
                    "id" to ban.recordId,
                    "reason" to ban.reason,
                    "nativeSuffix" to nativeSuffix,
                    "warn" to collateralWarn,
                )
            )
        }

        // 未找到插件封禁台账时，继续检查原版 settings.bin 账号/UUID 封禁
        val matchedNative = findMatchingNativeSnapshotsForSubjects(candidateIds).toMutableList()
        if (matchedNative.isEmpty() && input.length == 3) {
            val shortMatches = snapshotNativePlayerBans().filter { it.shortId == input }
            if (shortMatches.size > 1) {
                val listText = shortMatches.joinToString("\n") {
                    "[white]${it.lastName} [gray](#${it.shortId}) UUID: [yellow]${it.uuid} [gray]IP: ${it.lastIp.ifBlank { "未知" }}"
                }
                returnReply(
                    "[yellow]3位ID #[white]{short} [yellow]匹配到多条原版封禁记录，请改用完整UUID或在 /banlist 中解封：\n{list}".with(
                        "short" to input,
                        "list" to listText,
                    )
                )
            }
            matchedNative += shortMatches
        }
        if (matchedNative.isEmpty()) {
            val ipStatus = with(securityGuard) { queryNativeIpStatus(input) }
            val hasGuardIp = with(securityGuard) { activeIpBanInfos().any { it.ip == input } }
            if (hasGuardIp || ipStatus.ipBanned || ipStatus.matchedSubnets.isNotEmpty() || ipStatus.dosBlacklisted || ipStatus.kickedUntilMillis != null) {
                returnReply("[red]未找到玩家封禁记录，但检测到该IP存在限制；如需解除IP封禁请执行 [cyan]/unbanip $input[red] 或查看 [cyan]/banlist[]".with())
            }
            returnReply("[red]找不到目标账号的未过期封禁记录（已同时检查插件库与原版 settings.bin），请检查 3位ID/UUID/账号UID 或执行 /banlist 查看。".with())
        }

        val lifted = unbanNativePlayerIds(matchedNative.map { it.uuid })
        if (lifted.isEmpty()) {
            returnReply("[yellow]匹配到的原版封禁记录已失效或已解除。".with())
        }
        val collateralWarn = buildCollateralIpWarning(lifted.flatMap { it.relatedIps })
        logger.info("unban native ${lifted.map { "${it.uuid}(#${it.shortId})" }}")
        val targetDisplay = lifted.joinToString(", ") { "${it.lastName}(#${it.shortId} / ${it.uuid})" }
        reply("[green]已解除原版 settings.bin 封禁: [white]{target}[]{warn}".with("target" to targetDisplay, "warn" to collateralWarn))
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
