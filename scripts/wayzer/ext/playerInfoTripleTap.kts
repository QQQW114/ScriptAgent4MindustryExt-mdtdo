@file:Depends("coreMindustry/menu", "调用标准菜单弹窗")
@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("wayzer/ext/playerReputation", "玩家口碑/赞踩数据与额度控制")
@file:Depends("wayzer/ext/playerRecognition", "玩家认可")
@file:Depends("wayzer/ext/playerRandomForm", "随机形态")
@file:Depends("wayzer/ext/playerMute", "玩家禁言")
@file:Depends("wayzer/user/punishmentReport", "检举封禁状态查询/显示")
@file:Depends("wayzer/ext/playerBuildBan", "玩家禁建")
@file:Depends("wayzer/user/trustPoint", "MDC")
@file:Depends("wayzer/user/trustPromotion", "信任等级晋升检测")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("wayzer/user/seniorityLevel", "MDT资历等级")
@file:Depends("wayzer/user/achievement", "成就系统")
@file:Depends("wayzer/user/shopList", "商店列表")
@file:Depends("wayzer/user/ban", "禁封实现")
@file:Depends("wayzer/cmds/voteKick", "投票踢出接口")
@file:Depends("wayzer/cmds/voteOb", "投票/强制观战接口")
@file:Depends("wayzer/security/securityGuard", "IP封禁接口")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能设置")

package wayzer.ext

import arc.util.Scaling
import mindustry.game.Team
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.actionRow
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.compactNavTile
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.featuredTile
import coreMindustry.lib.groupHeading
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import coreMindustry.lib.searchBar
import coreLibrary.lib.PermissionApi
import kotlin.time.Duration.Companion.seconds
import wayzer.VoteEvent
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.PlayerTitleChangedEvent
import wayzer.lib.RecognitionChangedEvent
import wayzer.lib.ReputationChangedEvent
import wayzer.lib.SeniorityLevelChangedEvent
import wayzer.lib.SeniorityLevelLockChangedEvent
import wayzer.lib.ServerFeatureSettings
import wayzer.lib.TrustLevelChangedEvent
import wayzer.lib.TrustLevelLockChangedEvent
import wayzer.lib.TrustPointChangedEvent
import wayzer.lib.isDatabaseFeatureEnabled
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

private data class TapState(
    var x: Int,
    var y: Int,
    var count: Int,
    var lastTapAt: Long,
)

private data class PlayerProfileView(
    val name: String,
    val title: String,
    val level: String,
    val levelOrder: Int,
    val seniorityLevel: String,
    val playHours: String,
    val liked: Int,
    val disliked: Int,
    val givenLikes: Int,
    val givenDislikes: Int,
    val effectiveDisliked: Int,
    val receivedRecognitions: Int,
    val givenRecognitions: Int,
    val points: Int,
    val totalPoints: Int,
)

private data class CachedProfileView(
    val value: PlayerProfileView,
    val loadedAt: Long,
    var lastAccessAt: Long,
)

private data class RecentPlayerRecord(
    val uid: String,
    val uuid: String,
    val shortId: String,
    val name: String,
    val ip: String,
    val lastSeen: Long,
)

/**
 * 离线玩家「最近一次 IP」解析结果，供 /banipuid、/banip 使用。
 * - uid：已尽量规范化为账号主体（account:<id>）；游客为游戏 UUID。
 * - uuid：游戏 UUID；账号主体查不到 UUID 时为空串。
 * - name：最近一次玩家名；ip：最近一次 IP（由调用方再规范化）。
 * - source："recent"（最近玩家记录）/ "online"（在线玩家）/ "account"（账号表最近登录 IP）。
 */
data class OfflinePlayerIpTarget(
    val uid: String,
    val uuid: String,
    val name: String,
    val ip: String,
    val lastSeen: Long,
    val source: String,
)

private data class RecentSearchHit(val record: RecentPlayerRecord, val matchedFields: Set<String>)

private data class ModerationDuration(val minutes: Int?)

private val playerReputation = contextScript<PlayerReputation>()
private val playerRecognition = contextScript<PlayerRecognition>()
private val playerRandomForm = contextScript<PlayerRandomForm>()
private val playerMute = contextScript<PlayerMute>()
private val punishmentReport = contextScript<wayzer.user.PunishmentReport>()
private val playerBuildBan = contextScript<PlayerBuildBan>()
private val trustPoint = contextScript<wayzer.user.TrustPoint>()
private val trustPromotion = contextScript<wayzer.user.TrustPromotion>()
private val trustLevel = contextScript<wayzer.user.TrustLevel>()
private val seniorityLevel = contextScript<wayzer.user.SeniorityLevel>()
private val voteKick = contextScript<wayzer.cmds.VoteKick>()
private val voteOb = contextScript<wayzer.cmds.VoteOb>()
private val banImpl = contextScript<wayzer.user.Ban>()
private val securityGuard = contextScript<wayzer.security.SecurityGuard>()
private val tapStates = mutableMapOf<Player, TapState>()
private val profileCache = ConcurrentHashMap<String, CachedProfileView>()
private val lastInfoOpenAt = mutableMapOf<String, Long>()
private val RECENT_PLAYERS_KEY = "playerInfo.recentPlayers.v1"
// 最近玩家记录上限 / 分页 / 搜索预算。.kts 脚本顶层会被编译到脚本类中，不能使用 const val，
// 因此这里统一用 private val（与仓库其它脚本一致）。
private val RECENT_PLAYERS_LIMIT = 1000
private val RECENT_PLAYERS_PAGE_SIZE = 25
private val RECENT_SEARCH_RESULT_LIMIT = 30
private val RECENT_SEARCH_BUDGET_MILLIS = 8_000L
private val RECENT_SEARCH_YIELD_EVERY = 64
private val recentSearchRunning = ConcurrentHashMap<String, Boolean>()
// 与 securityGuard 的 IP 规范化口径一致：优先取 IPv4 片段，否则 trim 并去掉 % 后缀。
private val RECENT_IPV4_REGEX = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")
private val EFFECTIVE_DISLIKE_RECENT_DAYS = 7L
private val TAP_CHAIN_TIMEOUT_MILLIS = 1_200L
private val PROFILE_CACHE_TTL_MILLIS by config.key(60_000L, "玩家信息面板资料缓存兜底刷新时间(ms)")
private val PROFILE_PANEL_OPEN_COOLDOWN_MILLIS by config.key(500L, "玩家信息面板重复打开限频(ms)")

private fun socialActionsEnabled(): Boolean =
    ServerFeatureSettings.getOrNull()?.socialActionsEnabled() ?: true

private fun profileStatsEnabled(): Boolean =
    isDatabaseFeatureEnabled(DatabaseFeature.PlayerProfileStats)

private fun recentPlayerRecordingEnabled(): Boolean =
    isDatabaseFeatureEnabled(DatabaseFeature.RecentPlayerRecording)

private data class PlayerSnapshot(
    val uid: String,
    val uuid: String,
    val shortId: String,
    val name: String,
    val plainName: String,
    val ip: String,
    val authed: Boolean,
    val admin: Boolean,
)

private val recentPlayersLock = Any()
private var recentPlayersCache: MutableList<RecentPlayerRecord>? = null
private var recentSaveJob: kotlinx.coroutines.Job? = null
private val recentPlayersGeneration = AtomicLong(0L)

private fun nearestPlayerIn3x3(x: Int, y: Int): Player? {
    return Groups.player
        .filter { !it.dead() && kotlin.math.abs(it.tileX() - x) <= 1 && kotlin.math.abs(it.tileY() - y) <= 1 }
        .minByOrNull {
            val dx = it.tileX() - x
            val dy = it.tileY() - y
            dx * dx + dy * dy
        }
}

private fun onlinePlayerByUid(uid: String): Player? =
    Groups.player.find { PlayerData[it].id == uid }

private fun snapshotPlayer(player: Player): PlayerSnapshot {
    val data = PlayerData[player]
    val plainName = player.plainName().ifBlank { player.name }
    return PlayerSnapshot(
        uid = data.id,
        uuid = data.uuid,
        shortId = data.shortId,
        name = player.name,
        plainName = plainName,
        ip = with(securityGuard) { playerIpForAdmin(player) },
        authed = data.authed,
        admin = player.admin,
    )
}

private fun allowOpenInfoPanel(viewer: Player): Boolean {
    val now = System.currentTimeMillis()
    val key = viewer.uuid()
    val last = lastInfoOpenAt[key] ?: 0L
    if (now - last < PROFILE_PANEL_OPEN_COOLDOWN_MILLIS) return false
    lastInfoOpenAt[key] = now
    return true
}

private fun normalizeTrustCodeForProfile(level: String?): String? = when (level?.trim()?.lowercase()) {
    "0" -> "0"
    "1" -> "1"
    "2" -> "2"
    "3" -> "3"
    "3+", "3p", "3plus" -> "3+"
    "3++", "3pp", "3plusplus" -> "3++"
    "4-", "4m", "4minus", "3+++" -> "4-"
    "4", "admin", "4+admin", "4admin" -> "4"
    else -> null
}

private fun normalizeSeniorityCodeForProfile(level: String?): String? = when (level?.trim()?.lowercase()) {
    "0" -> "0"
    "1" -> "1"
    "2" -> "2"
    "3" -> "3"
    "4", "admin", "4+admin", "4admin" -> "4"
    else -> null
}

private fun normalizeTitleDisplayForProfile(displayName: String): String {
    val trimmed = displayName.replace('\n', ' ').replace('\r', ' ').trim().take(80)
    if (trimmed.isEmpty()) return ""
    return if ('[' !in trimmed && ']' !in trimmed) "[white][$trimmed][]" else trimmed
}

private fun loadTitleNameForProfile(uid: String, guest: Boolean): String {
    if (guest) return "[green][游客][]"
    val code = MdtStorage.getEquippedTitle(uid)?.trim()?.takeIf { it.isNotEmpty() } ?: return "暂无"
    val definition = MdtStorage.getTitleDefinition(code)
    return definition?.displayName ?: normalizeTitleDisplayForProfile(code)
}

private fun recentReputationSinceDate(): String =
    LocalDate.now().minusDays(EFFECTIVE_DISLIKE_RECENT_DAYS - 1).toString()

private fun calculateEffectiveDisliked(
    reputation: MdtStorage.ReputationCounts,
    recognition: MdtStorage.RecognitionCounts,
    recent: MdtStorage.ReputationCounts,
): Int = max(
    0,
    reputation.receivedDislikes +
            recent.receivedDislikes * 2 -
            recognition.received * 2 -
            reputation.receivedLikes / 20 -
            recent.receivedLikes / 3
)

private fun trustLevelTextForProfile(uid: String, authed: Boolean?, admin: Boolean): String {
    if (authed == false) return "0"
    if (admin) return if (authed == true) "4+admin" else "4"
    MdtStorage.getManualLevelCode(uid)?.let { normalizeTrustCodeForProfile(it) }?.let { return it }
    return if (authed == true) "1" else "0"
}

private fun seniorityLevelTextForProfile(uid: String, authed: Boolean?, trustCode: String): String {
    if (authed == false) return "0"
    if (trustOrder(trustCode) >= trustOrder("4")) return "4"
    return normalizeSeniorityCodeForProfile(MdtStorage.getSeniorityLevelCode(uid)) ?: "0"
}

private fun loadPlayerProfileViewFromStorage(uid: String, name: String, authed: Boolean?, admin: Boolean): PlayerProfileView {
    val levelText = trustLevelTextForProfile(uid, authed, admin)
    val reputation = MdtStorage.getReputation(uid)
    val recognition = MdtStorage.getRecognition(uid)
    val recentReputation = MdtStorage.getRecentReceivedReputation(uid, recentReputationSinceDate())
    val points = if (authed == false || !uid.startsWith("account:")) {
        MdtStorage.TrustPointCounts()
    } else {
        MdtStorage.getTrustPointCounts(uid)
    }
    val effectiveDisliked = calculateEffectiveDisliked(reputation, recognition, recentReputation)
    return PlayerProfileView(
        name = name,
        title = loadTitleNameForProfile(uid, authed == false),
        level = levelText,
        levelOrder = trustOrder(levelText),
        seniorityLevel = seniorityLevelTextForProfile(uid, authed, levelText),
        playHours = with(seniorityLevel) { formatPlayHours(MdtStorage.getPlayMillis(uid)) },
        liked = reputation.receivedLikes,
        disliked = reputation.receivedDislikes,
        givenLikes = reputation.givenLikes,
        givenDislikes = reputation.givenDislikes,
        effectiveDisliked = effectiveDisliked,
        receivedRecognitions = recognition.received,
        givenRecognitions = recognition.given,
        points = points.current,
        totalPoints = points.total,
    )
}

private fun loadPlayerProfileView(snapshot: PlayerSnapshot): PlayerProfileView =
    loadPlayerProfileViewFromStorage(snapshot.uid, snapshot.name, snapshot.authed, snapshot.admin)

private suspend fun refreshProfileCache(snapshot: PlayerSnapshot): PlayerProfileView {
    val now = System.currentTimeMillis()
    val loaded = withContext(Dispatchers.IO) { loadPlayerProfileView(snapshot) }
    if (profileStatsEnabled()) profileCache[snapshot.uid] = CachedProfileView(loaded, now, now)
    return loaded
}

private fun refreshProfileCacheAsync(snapshot: PlayerSnapshot) {
    if (!profileStatsEnabled()) return
    launch(Dispatchers.IO) {
        if (!profileStatsEnabled()) return@launch
        val loaded = loadPlayerProfileView(snapshot)
        val now = System.currentTimeMillis()
        withContext(Dispatchers.game) {
            val online = onlinePlayerByUid(snapshot.uid)
            if (profileStatsEnabled() && online != null && playerUid(online) == snapshot.uid) {
                profileCache[snapshot.uid] = CachedProfileView(loaded, now, now)
            }
        }
    }
}

private fun invalidateProfileCache(uid: String) {
    profileCache.remove(uid)
}

private fun invalidateProfileCache(uids: Iterable<String>) {
    uids.forEach(::invalidateProfileCache)
}

private suspend fun playerProfileView(player: Player): PlayerProfileView {
    val snapshot = snapshotPlayer(player)
    val uid = snapshot.uid
    val now = System.currentTimeMillis()
    profileCache[uid]?.takeIf { now - it.loadedAt <= PROFILE_CACHE_TTL_MILLIS }?.let {
        it.lastAccessAt = now
        // 名字是在线态字段，允许使用最新名字；统计字段仍走缓存。
        return it.value.copy(name = player.name)
    }
    return refreshProfileCache(snapshot)
}

private fun playerUid(player: Player): String = with(playerReputation) { playerReputationUid(player) }

private fun trustOrder(levelCode: String): Int = with(trustLevel) { trustLevelOrder(levelCode) }

private fun encodeRecentField(text: String): String =
    Base64.getUrlEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

private fun decodeRecentField(text: String): String =
    String(Base64.getUrlDecoder().decode(text), Charsets.UTF_8)

private fun loadRecentPlayers(): MutableList<RecentPlayerRecord> =
    MdtStorage.getSetting(RECENT_PLAYERS_KEY)
        .orEmpty()
        .lineSequence()
        .mapNotNull { line ->
            val parts = line.split('\t')
            runCatching {
                RecentPlayerRecord(
                    uid = decodeRecentField(parts[0]),
                    uuid = decodeRecentField(parts[1]),
                    shortId = decodeRecentField(parts[2]),
                    name = decodeRecentField(parts[3]),
                    ip = decodeRecentField(parts[4]),
                    lastSeen = parts[5].toLongOrNull() ?: 0L,
                )
            }.getOrNull()
        }
        .sortedByDescending { it.lastSeen }
        .distinctBy { it.uid.ifBlank { it.uuid } }
        .take(RECENT_PLAYERS_LIMIT)
        .toMutableList()

private fun recentPlayersSnapshot(): List<RecentPlayerRecord>? =
    synchronized(recentPlayersLock) { recentPlayersCache?.toList() }

private suspend fun loadRecentPlayersCached(): List<RecentPlayerRecord> {
    if (!recentPlayerRecordingEnabled()) return emptyList()
    val generation = recentPlayersGeneration.get()
    recentPlayersSnapshot()?.let { return it }
    val loaded = withContext(Dispatchers.IO) { loadRecentPlayers() }
    if (!recentPlayerRecordingEnabled() || recentPlayersGeneration.get() != generation) return emptyList()
    synchronized(recentPlayersLock) {
        if (recentPlayersCache == null) recentPlayersCache = loaded.toMutableList()
        return recentPlayersCache!!.toList()
    }
}

private fun saveRecentPlayers(records: List<RecentPlayerRecord>) {
    if (!recentPlayerRecordingEnabled()) return
    val text = records
        .sortedByDescending { it.lastSeen }
        .take(RECENT_PLAYERS_LIMIT)
        .joinToString("\n") { record ->
            listOf(
                encodeRecentField(record.uid),
                encodeRecentField(record.uuid),
                encodeRecentField(record.shortId),
                encodeRecentField(record.name),
                encodeRecentField(record.ip),
                record.lastSeen.toString(),
            ).joinToString("\t")
        }
    MdtStorage.setSetting(RECENT_PLAYERS_KEY, text.takeIf { it.isNotBlank() })
}

private fun scheduleRecentPlayersSave() {
    if (!recentPlayerRecordingEnabled()) return
    val generation = recentPlayersGeneration.get()
    synchronized(recentPlayersLock) {
        recentSaveJob?.cancel()
        recentSaveJob = launch(Dispatchers.IO) {
            delay(2_000L)
            if (!recentPlayerRecordingEnabled() || recentPlayersGeneration.get() != generation) return@launch
            val snapshot = synchronized(recentPlayersLock) { recentPlayersCache?.toList().orEmpty() }
            saveRecentPlayers(snapshot)
        }
    }
}

private fun recordRecentPlayerAsync(snapshot: PlayerSnapshot) {
    if (!recentPlayerRecordingEnabled()) return
    val generation = recentPlayersGeneration.get()
    val record = RecentPlayerRecord(
        uid = snapshot.uid,
        uuid = snapshot.uuid,
        shortId = snapshot.shortId,
        name = snapshot.plainName.ifBlank { snapshot.name },
        ip = snapshot.ip,
        lastSeen = System.currentTimeMillis(),
    )
    launch(Dispatchers.IO) {
        if (!recentPlayerRecordingEnabled() || recentPlayersGeneration.get() != generation) return@launch
        val records = synchronized(recentPlayersLock) {
            recentPlayersCache?.toMutableList()
        } ?: run {
            val loaded = loadRecentPlayers()
            if (!recentPlayerRecordingEnabled() || recentPlayersGeneration.get() != generation) return@launch
            synchronized(recentPlayersLock) {
                if (recentPlayersCache == null) recentPlayersCache = loaded.toMutableList()
                recentPlayersCache!!.toMutableList()
            }
        }
        if (!recentPlayerRecordingEnabled() || recentPlayersGeneration.get() != generation) return@launch
        synchronized(recentPlayersLock) {
            val base = recentPlayersCache ?: records
            val updated = base
                .filterNot { it.uid == record.uid || it.uuid == record.uuid }
                .toMutableList()
            updated.add(0, record)
            recentPlayersCache = updated.sortedByDescending { it.lastSeen }.take(RECENT_PLAYERS_LIMIT).toMutableList()
        }
        if (recentPlayerRecordingEnabled() && recentPlayersGeneration.get() == generation) scheduleRecentPlayersSave()
    }
}

private fun RecentPlayerRecord.toPlayerData(): PlayerData {
    val ids = mutableSetOf(uuid)
    if (uid.isNotBlank()) ids += uid
    return PlayerData(name, uuid, ids).also {
        if (uid.isNotBlank() && uid != uuid) it.addId(uid, asPrimary = true)
    }
}

private fun RecentPlayerRecord.onlinePlayer(): Player? =
    Groups.player.find { it.uuid() == uuid || PlayerData[it].id == uid }

private fun formatAgo(millis: Long): String {
    val diff = (System.currentTimeMillis() - millis).coerceAtLeast(0L) / 1000
    val minutes = diff / 60
    val hours = minutes / 60
    val days = hours / 24
    return when {
        days > 0 -> "${days}天前"
        hours > 0 -> "${hours}小时前"
        minutes > 0 -> "${minutes}分钟前"
        else -> "刚刚"
    }
}

private fun resolveOnlineTarget(text: String): Player? {
    val fixed = text.trim()
    if (fixed.isBlank()) return null
    if (fixed.startsWith("#")) {
        fixed.substring(1).toIntOrNull()?.let { id -> Groups.player.getByID(id)?.let { return it } }
    }
    PlayerData.findByShortId(fixed)?.player?.let { return it }
    val plain = fixed.replace(" ", "")
    return Groups.player.find {
        it.uuid() == fixed ||
                PlayerData[it].id == fixed ||
                PlayerData[it].shortId.equals(fixed, ignoreCase = true) ||
                it.name.replace(" ", "") == plain ||
                it.plainName().replace(" ", "") == plain
    }
}

private data class PlayerPanelAction(
    val id: String,
    val title: String,
    val icon: String? = null,
    val iconColor: String? = null,
    val subtitle: String? = null,
    val disabled: Boolean = false,
    val action: MenuV4Action? = null,
    val iconPlaceholder: String? = null,
    val iconSize: Float = 20f,
    val accentColor: String? = null,
    val trailing: String? = null,
)

private data class PlayerAvatarInfo(
    val region: String,
    val placeholder: String = "players",
    val size: Float = 38f,
    val color: String? = null,
    val teamHex: String = "#8c96a6",
    val presenceMarkup: String? = null,
)

private data class ReportStatusView(
    val markup: String,
    val isAlert: Boolean,
)

private fun teamDisplayLabel(team: Team): String = when (team) {
    Team.sharded -> "黄队"
    Team.crux -> "红队"
    Team.malis -> "紫队"
    Team.green -> "绿队"
    Team.blue -> "蓝队"
    Team.neoplastic -> "瘤体队"
    Team.derelict -> "观战/中立"
    else -> team.name.replaceFirstChar { it.uppercase() }
}

private fun resolveOnlineAvatarInfo(target: Player, tierColor: String, isForceOb: Boolean): PlayerAvatarInfo {
    val team = target.team()
    val teamHex = String.format("#%06x", team.color.rgb888())
    val unitType = target.unit()?.type?.takeIf { !target.dead() && !it.internal && it.name.isNotBlank() }
    val teamText = "[$teamHex]■[] [#b6beca]${teamDisplayLabel(team)}[]"
    return when {
        isForceOb || team == Team.derelict -> PlayerAvatarInfo(
            region = "players",
            size = 30f,
            color = MenuV4Theme.TEXT_MUTED,
            teamHex = teamHex,
            presenceMarkup = "$teamText  [#5c6575]·[]  [#9aa5b6]观战席[]",
        )
        unitType != null -> {
            val unitLabel = unitType.localizedName.takeIf { it.isNotBlank() } ?: unitType.name
            PlayerAvatarInfo(
                region = MenuV4Theme.unitSprite(unitType.name),
                placeholder = "players",
                size = 38f,
                color = null,
                teamHex = teamHex,
                presenceMarkup = "$teamText  [#5c6575]·[]  [#9aa5b6]驾驶 [#e4e9f2]${escapeMarkup(unitLabel)}[]",
            )
        }
        else -> PlayerAvatarInfo(
            region = "players",
            size = 30f,
            color = tierColor,
            teamHex = teamHex,
            presenceMarkup = "$teamText  [#5c6575]·[]  [#9aa5b6]待命中[]",
        )
    }
}

private fun UiContainerScope.renderUniformTwoColActions(
    items: List<PlayerPanelAction>,
    rowHeight: Float = 44f,
    cellPad: Float = 3f,
) {
    if (items.isEmpty()) return
    table(cell = { growX() }) {
        defaults { height(rowHeight); pad(cellPad); uniformX(); growX() }
        items.forEachIndexed { idx, item ->
            if (idx > 0 && idx % 2 == 0) row()
            iconTextButton(
                id = item.id,
                text = if (item.disabled) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, item.title) else item.title,
                icon = item.icon,
                iconSize = 18f,
                iconGap = 10f,
                iconColor = if (item.disabled) MenuV4Theme.TEXT_MUTED else (item.iconColor ?: MenuV4Theme.TEXT_SECONDARY),
                style = "flatBordert",
                padV = 4f,
                padH = 14f,
                contentAlign = "left",
                disabled = item.disabled,
                action = item.action,
            )
        }
        if (items.size % 2 != 0) {
            space(growX = true)
        }
    }
}

private fun UiContainerScope.renderFeaturedTwoColTiles(
    items: List<PlayerPanelAction>,
    rowHeight: Float = 52f,
    cellPad: Float = 2.5f,
) {
    if (items.isEmpty()) return
    table(cell = { growX() }) {
        defaults { height(rowHeight); pad(cellPad); uniformX(); growX() }
        items.forEachIndexed { idx, item ->
            if (idx > 0 && idx % 2 == 0) row()
            featuredTile(
                id = item.id,
                title = item.title,
                subtitle = item.subtitle,
                accentColor = item.accentColor ?: MenuV4Theme.ACCENT,
                icon = item.icon ?: "info",
                iconPlaceholder = item.iconPlaceholder,
                iconSize = item.iconSize,
                iconColor = item.iconColor,
                height = rowHeight,
                disabled = item.disabled,
                action = item.action,
            )
        }
        if (items.size % 2 != 0) {
            space(growX = true)
        }
    }
}

private fun UiContainerScope.renderCompactTwoColTiles(
    items: List<PlayerPanelAction>,
    rowHeight: Float = 39f,
    cellPad: Float = 2f,
    spanLastOdd: Boolean = false,
) {
    if (items.isEmpty()) return
    table(cell = { growX() }) {
        defaults { height(rowHeight); pad(cellPad); uniformX(); growX() }
        items.forEachIndexed { idx, item ->
            if (idx > 0 && idx % 2 == 0) row()
            val isOddLast = spanLastOdd && idx == items.lastIndex && items.size % 2 != 0
            compactNavTile(
                id = item.id,
                title = item.title,
                icon = item.icon,
                iconColor = item.iconColor,
                trailing = item.trailing,
                height = rowHeight,
                disabled = item.disabled,
                action = item.action,
                cell = { if (isOddLast) colspan(2) },
            )
        }
        if (!spanLastOdd && items.size % 2 != 0) {
            space(growX = true)
        }
    }
}

private fun UiContainerScope.renderSocialStatButton(
    labelText: String,
    count: Int?,
    icon: String,
    accentColor: String,
    action: MenuV4Action?,
) {
    buttonTable(
        style = MenuV4Theme.SURFACE_CARD,
        margin = 0f,
        action = action,
        cell = { height(48f); uniformX(); growX(); pad(2.5f) },
    ) {
        image("whiteui", height = 2f, scaling = Scaling.stretch, color = accentColor, cell = { growX(); height(2f) })
        row()
        table(align = "center", cell = { grow(); pad(3f, 8f) }) {
            image(
                region = MenuV4Theme.preferSmallIcon(icon),
                size = 18f,
                placeholder = icon,
                color = accentColor,
                cell = { padRight(6f); align("center") },
            )
            label(MenuV4Theme.tint(accentColor, labelText), align = "center")
            if (count != null) {
                label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, " $count"), align = "center")
            }
        }
    }
}

private fun UiContainerScope.renderProfileSummaryCard(
    displayName: String,
    shortId: String,
    tierColor: String = MenuV4Theme.ACCENT,
    avatar: PlayerAvatarInfo = PlayerAvatarInfo(region = "players", size = 30f, color = MenuV4Theme.TEXT_MUTED),
    titleMarkup: String? = null,
    randomFormName: String? = null,
    statusPill: Pair<String, String>? = null,
    monoMetaRows: List<Pair<String, String>> = emptyList(),
    profile: PlayerProfileView?,
    reportStatus: ReportStatusView? = null,
    statsDisabledHint: String = "玩家资料统计显示已被管理员关闭；交互与管理按钮仍可正常使用。",
) {
    table(cell = { growX() }) {
        // 顶部 3dp 信任等级阶梯色带，建立身份辨识感与 B→C 活力锚点
        image("whiteui", height = 3f, scaling = Scaling.stretch, color = tierColor, cell = { growX(); height(3f) })
        row()
        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 7f, cell = { growX() }) {
            // 指挥官名片头部：左实时机体/头像槽，右昵称 + 称号/形态徽章 + 局内状态 + 短 ID
            table(cell = { growX(); padBottom(4f) }) {
                stack(cell = { size(48f); padRight(10f); align("center") }) {
                    image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
                    table(align = "bottom", cell = { fill() }) {
                        image("whiteui", height = 3f, scaling = Scaling.stretch, color = avatar.teamHex, cell = { growX(); height(3f) })
                    }
                    image(
                        region = avatar.region,
                        size = avatar.size,
                        placeholder = avatar.placeholder,
                        scaling = Scaling.fit,
                        color = avatar.color,
                        cell = { align("center"); padBottom(2f) },
                    )
                }
                table(align = "left", cell = { growX(); align("left") }) {
                    table(cell = { growX() }) {
                        label("[#f2f4f8]$displayName[]", align = "left", wrap = true, cell = { growX() })
                        if (shortId.isNotBlank()) {
                            stack(cell = { padLeft(6f); align("right") }) {
                                image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.BAR_BG, cell = { fill() })
                                monoLabel("#$shortId", color = MenuV4Theme.TEXT_MUTED, align = "center", cell = { pad(1f, 6f) })
                            }
                        }
                    }
                    row()
                    table(align = "left", cell = { growX(); padTop(3f); align("left") }) {
                        val cleanTitle = titleMarkup?.let { MenuV4Theme.stripColorMarkup(it).trim() }.orEmpty()
                        if (cleanTitle.isNotEmpty() && cleanTitle != "暂无" && cleanTitle != "无") {
                            pillTag(
                                text = "${titleMarkup}[]",
                                bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                accentBarColor = MenuV4Theme.ACCENT,
                                padH = 6f,
                                padV = 1f,
                            )
                        } else if (profile != null) {
                            pillTag(
                                text = "[#8c96a6]未佩戴称号[]",
                                bgColor = MenuV4Theme.PILL_MUTED_BG,
                                padH = 6f,
                                padV = 1f,
                            )
                        }
                        if (!randomFormName.isNullOrBlank()) {
                            pillTag(
                                text = "[#d7bcff]${escapeMarkup(randomFormName)}[]",
                                bgColor = MenuV4Theme.PILL_EPIC_BG,
                                accentBarColor = MenuV4Theme.EPIC,
                                padH = 6f,
                                padV = 1f,
                            )
                        }
                        if (statusPill != null) {
                            pillTag(
                                text = MenuV4Theme.tint(statusPill.second, statusPill.first),
                                bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                                accentBarColor = statusPill.second,
                                padH = 6f,
                                padV = 1f,
                            )
                        }
                        if (!avatar.presenceMarkup.isNullOrBlank()) {
                            label(avatar.presenceMarkup, align = "left", cell = { padLeft(3f); growX() })
                        } else {
                            space(growX = true)
                        }
                    }
                }
            }
            monoMetaRows.forEach { (k, v) ->
                row()
                table(cell = { growX(); padTop(1f); padBottom(1f) }) {
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, k), align = "left", cell = { width(54f) })
                    monoLabel(v, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX() })
                }
            }
            if (profile != null) {
                row()
                table(cell = { growX(); padTop(1f); padBottom(4f) }) {
                    defaults { uniformX(); growX(); pad(2f) }
                    kpiTile(
                        caption = "信任 / 资历",
                        valueMarkup = "[$tierColor]${profile.level}[] [#6e7787]/[] [#f2f4f8]${profile.seniorityLevel}[]",
                        accentColor = tierColor,
                        margin = 4f,
                    )
                    kpiTile(
                        caption = "当前 MDC",
                        valueMarkup = MenuV4Theme.tint(MenuV4Theme.ACCENT, profile.points.toString()),
                        accentColor = MenuV4Theme.ACCENT,
                        icon = MenuV4Theme.itemSprite("surge-alloy"),
                        iconPlaceholder = "starSmall",
                        margin = 4f,
                    )
                    kpiTile(
                        caption = "在线时长",
                        valueMarkup = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, profile.playHours),
                        accentColor = MenuV4Theme.INFO,
                        margin = 4f,
                    )
                }
                row()
                val repSummary = buildString {
                    append("[#8c96a6]累计 MDC [#e4e9f2]").append(profile.totalPoints)
                    append(" [#4d5666]| [#38d667]赞 ").append(profile.liked)
                    append("[#7e8796](送").append(profile.givenLikes).append(")")
                    append(" · [#e55454]踩 ").append(profile.disliked)
                    append("[#7e8796](有效").append(profile.effectiveDisliked).append("/送").append(profile.givenDislikes).append(")")
                    append(" · [#ffd37f]认可 ").append(profile.receivedRecognitions)
                    append("[#7e8796](送").append(profile.givenRecognitions).append(")[]")
                }
                table(background = MenuV4Theme.SURFACE_INSET, margin = 3f, cell = { growX(); padLeft(2f); padRight(2f) }) {
                    label(repSummary, align = "center", wrap = true, cell = { growX() })
                }
            } else {
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 3f)
                row()
                label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, statsDisabledHint), align = "left", wrap = true, cell = { growX(); padTop(1f); padBottom(1f) })
            }
            if (reportStatus != null) {
                row()
                if (reportStatus.isAlert) {
                    table(background = MenuV4Theme.SURFACE_ALERT_BG, margin = 4f, cell = { growX(); padTop(4f) }) {
                        label(reportStatus.markup, align = "center", wrap = true, cell = { growX() })
                    }
                } else {
                    label(reportStatus.markup, align = "center", wrap = true, cell = { growX(); padTop(2f) })
                }
            }
        }
    }
}

private suspend fun chooseOnlineTarget(viewer: Player): Player? {
    val allPlayers = Groups.player.toList().sortedWith(
        compareByDescending<Player> { it === viewer }.thenBy { it.plainName().lowercase() }
    )
    if (allPlayers.isEmpty()) return null
    val useFullScreen = allPlayers.size > 8
    var chosen: Player? = null
    MenuV4.open(
        player = viewer,
        title = "选择在线玩家",
        fillScreen = useFullScreen,
        timeout = 120.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        if (!useFullScreen) rootAlign = "center"
        var query by state("")
        ui {
            val selfMenu = this@open
            val trimmed = query.trim()
            val filtered = if (trimmed.isEmpty()) allPlayers else allPlayers.filter { p ->
                val shortId = PlayerData[p].shortId
                p.plainName().contains(trimmed, ignoreCase = true) ||
                        shortId.contains(trimmed, ignoreCase = true) ||
                        p.name.contains(trimmed, ignoreCase = true)
            }
            val rowActions = filtered.associate { target ->
                target.uuid() to action("pick_player_${target.id}") {
                    chosen = target
                    selfMenu.close()
                }
            }

            fun UiContainerScope.renderPlayerRows() {
                if (filtered.isEmpty()) {
                    val resetAct = action("pick_player_reset") {
                        query = ""
                        selfMenu.refresh()
                    }
                    emptyState(
                        message = "[yellow]未找到匹配的在线玩家",
                        icon = "players",
                        actionText = "显示全部",
                        onAction = resetAct,
                    )
                    return
                }
                filtered.forEachIndexed { idx, target ->
                    if (idx > 0) row()
                    val shortId = PlayerData[target].shortId
                    val selfTag = if (target === viewer) "  ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "自己")}" else ""
                    actionRow(
                        title = "[#f2f4f8]${target.name}[]$selfTag",
                        icon = "players",
                        iconColor = if (target === viewer) MenuV4Theme.ACCENT else MenuV4Theme.TEXT_SECONDARY,
                        trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#$shortId"),
                        minHeight = MenuV4Theme.ROW_HEIGHT_ACTION,
                        action = rowActions[target.uuid()],
                        cell = { growX(); padBottom(4f) },
                    )
                }
            }

            if (useFullScreen) {
                table(align = "top", cell = { grow(); maxWidth(640f); pad(6f) }) {
                    val submitAct = action("pick_search_submit") { res ->
                        query = res.string("pick_player_query")?.trim().orEmpty()
                        selfMenu.refresh()
                    }
                    val clearAct = action("pick_search_clear") {
                        query = ""
                        selfMenu.refresh()
                    }
                    searchBar(
                        fieldId = "pick_player_query",
                        value = query,
                        hint = "搜索在线玩家名或短 ID（回车过滤）...",
                        maxLength = 32,
                        onSubmit = submitAct,
                        onClear = clearAct,
                    )
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "共 ${filtered.size} / ${allPlayers.size} 名在线玩家 · 点击打开信息面板"),
                        align = "left",
                        cell = { growX(); padTop(2f); padBottom(6f); padLeft(2f) },
                    )
                    row()
                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        renderPlayerRows()
                    }
                }
            } else {
                responsiveModal(
                    desktopWidth = 540f,
                    compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                    breakpoint = 580,
                    background = null,
                    margin = 0f,
                ) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前在线 ${allPlayers.size} 人 · 点击玩家打开信息面板"),
                        align = "left",
                        cell = { growX(); padBottom(8f); padLeft(2f) },
                    )
                    row()
                    renderPlayerRows()
                }
            }
        }
    }
    return chosen
}

private suspend fun openReasonModal(
    viewer: Player,
    title: String,
    targetName: String,
    confirmLabel: String = "确认提交",
    confirmColor: String = MenuV4Theme.WARNING,
): String? {
    var submitted: String? = null
    MenuV4.openModal(viewer, title = title, timeout = 60.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("modal_reason_submit") { res ->
                val text = res.string("modal_reason_input")?.trim().orEmpty()
                if (text.isEmpty()) {
                    MenuV4Toast.info(viewer, "[yellow]请输入理由后再提交")
                    return@action
                }
                submitted = text
                selfModal.close()
            }
            val cancelAct = action("modal_reason_cancel") {
                selfModal.close()
            }
            responsiveModal(
                desktopWidth = 480f,
                compactWidth = 408f,
                breakpoint = 520,
                margin = 14f,
            ) {
                label(
                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "目标：")}[#f2f4f8]${escapeMarkup(targetName)}[]",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "请输入操作理由（留空无法提交，取消将返回上级面板）。"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(10f) },
                )
                row()
                field(
                    id = "modal_reason_input",
                    hint = "输入理由（最多 80 字，回车提交）...",
                    maxLength = 80,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(confirmColor, confirmLabel),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = confirmColor,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
    return submitted
}

private suspend fun openDurationReasonModal(
    viewer: Player,
    title: String,
    targetName: String,
    allowPermanent: Boolean,
    maxMinutes: Int? = null,
    confirmLabel: String = "确认执行",
    confirmColor: String = MenuV4Theme.DANGER,
): Pair<ModerationDuration, String>? {
    var submitted: Pair<ModerationDuration, String>? = null
    MenuV4.openModal(viewer, title = title, timeout = 60.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("modal_dur_reason_submit") { res ->
                val rawDuration = res.string("modal_duration_input")?.trim().orEmpty()
                val duration = if (rawDuration.isEmpty()) {
                    if (allowPermanent) {
                        ModerationDuration(null)
                    } else {
                        MenuV4Toast.info(viewer, "[yellow]请输入大于 0 的封禁分钟数")
                        return@action
                    }
                } else {
                    val minutes = rawDuration.toIntOrNull()?.takeIf { it > 0 }
                    if (minutes == null) {
                        MenuV4Toast.info(viewer, "[red]时长格式不正确，请输入大于 0 的整数分钟")
                        return@action
                    }
                    if (maxMinutes != null && minutes > maxMinutes) {
                        MenuV4Toast.info(viewer, "[red]时长超过上限：最多 $maxMinutes 分钟")
                        return@action
                    }
                    ModerationDuration(minutes)
                }
                val reason = res.string("modal_reason_input")?.trim().orEmpty()
                if (reason.isEmpty()) {
                    MenuV4Toast.info(viewer, "[yellow]请输入理由后再提交")
                    return@action
                }
                submitted = duration to reason
                selfModal.close()
            }
            val cancelAct = action("modal_dur_reason_cancel") {
                selfModal.close()
            }
            responsiveModal(
                desktopWidth = 480f,
                compactWidth = 408f,
                breakpoint = 520,
                margin = 14f,
            ) {
                label(
                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "目标：")}[#f2f4f8]${escapeMarkup(targetName)}[]",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(8f) },
                )
                row()
                val durLabel = when {
                    allowPermanent -> "时长（分钟，留空表示永久）"
                    maxMinutes != null -> "时长（分钟，上限 $maxMinutes）"
                    else -> "时长（分钟，必填）"
                }
                label(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, durLabel), align = "left", cell = { growX(); padBottom(4f) })
                row()
                field(
                    id = "modal_duration_input",
                    hint = if (allowPermanent) "例如 10、60、1440；留空=永久" else "例如 60、1440",
                    maxLength = 8,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                label(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "操作理由（必填）"), align = "left", cell = { growX(); padBottom(4f) })
                row()
                field(
                    id = "modal_reason_input",
                    hint = "输入理由（最多 80 字，回车提交）...",
                    maxLength = 80,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(confirmColor, confirmLabel),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = confirmColor,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
    return submitted
}

private suspend fun quickCommand(viewer: Player, command: String) {
    RootCommands.handleInput(command, viewer, "/")
}

private fun canStaffBanTarget(viewer: Player, data: PlayerData): Boolean =
    with(trustLevel) { canModerateTrustTarget(viewer, data.id, data.player) }

// 3++协管已开放“全部ban权限”：封禁时长不设上限（目标分层边界仍由 canModerateTrustTarget 控制）。
private fun staffBanMaxMinutes(viewer: Player): Int? = null

private suspend fun banAccountFlow(viewer: Player, targetName: String, data: PlayerData): Boolean {
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]你不能封禁同级或更高等级的玩家。")
        return false
    }
    val (duration, reason) = openDurationReasonModal(
        viewer = viewer,
        title = "封禁账号",
        targetName = targetName,
        allowPermanent = false,
        maxMinutes = staffBanMaxMinutes(viewer),
        confirmLabel = "确认封禁",
        confirmColor = MenuV4Theme.DANGER,
    ) ?: return false
    val minutes = duration.minutes ?: return false
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]目标等级已变化，本次封禁已取消。")
        return false
    }
    with(banImpl) { ban(data, minutes, reason, viewer) }
    viewer.sendMessage("[green]已封禁 [white]$targetName[green] 的账号/主体 [yellow]${minutes}分钟[green]。")
    return true
}

private suspend fun banIpFlow(viewer: Player, targetName: String, ip: String, data: PlayerData, targetUuid: String? = null): Boolean {
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]你不能封禁同级或更高等级玩家的IP。")
        return false
    }
    val (duration, reason) = openDurationReasonModal(
        viewer = viewer,
        title = "封禁 IP",
        targetName = targetName,
        allowPermanent = false,
        maxMinutes = staffBanMaxMinutes(viewer),
        confirmLabel = "确认封禁 IP",
        confirmColor = MenuV4Theme.DANGER,
    ) ?: return false
    val minutes = duration.minutes ?: return false
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]目标等级已变化，本次IP封禁已取消。")
        return false
    }
    val bannedIp = with(securityGuard) { manualBanIp(ip, minutes.toLong(), reason, viewer, targetUuid, targetName) }
    if (bannedIp == null) {
        viewer.sendMessage("[red]无法封禁目标IP（可能是本地/内网IP，或安全风控已关闭）。")
        return false
    }
    viewer.sendMessage("[green]已封禁 [white]$targetName[green] 的IP：[white]$bannedIp [yellow]${minutes}分钟[green]。")
    return true
}

/**
 * 目标玩家“被成功检举”状态（2026-10-18 检举系统改造，玩家信息面板显示用）。
 *
 * 走 punishmentReport.reportPermissionStatus -> playerMute 内存缓存：O(1)、无 DB/IO；
 * 无异常时静默单行展示，存在生效封禁时高亮警示。
 */
private fun targetReportStatusView(target: Player): ReportStatusView = runCatching {
    val status = with(punishmentReport) { reportPermissionStatus(target) }
    if (status.canDirectRestrict && status.canStartRestrictVote) {
        if (status.strikeCount == 0) {
            ReportStatusView("[#7e8796]检举记录：0 次  ·  权限状态正常[]", isAlert = false)
        } else {
            ReportStatusView(
                "[#b6beca]被成功检举 [#f6b73c]${status.strikeCount}[] 次  ·  直接限制与限制投票 [#38d667]正常[]",
                isAlert = false,
            )
        }
    } else {
        val directText = if (status.canDirectRestrict) "[#38d667]正常[]" else "[#e55454]封禁（${status.directBanText}）[]"
        val voteText = if (status.canStartRestrictVote) "[#38d667]正常[]" else "[#e55454]封禁（${status.voteStartBanText}）[]"
        ReportStatusView(
            "[#f6b73c]被成功检举 ${status.strikeCount} 次[]  ·  直接限制：$directText  ·  限制投票：$voteText",
            isAlert = true,
        )
    }
}.getOrElse { ReportStatusView("[#7e8796]检举状态查询失败[]", isAlert = false) }

private suspend fun showPlayerInfo(viewer: Player, target: Player) {
    if (!allowOpenInfoPanel(viewer)) return
    MenuV4.open(
        player = viewer,
        title = if (viewer === target || playerUid(viewer) == playerUid(target)) "个人中心" else "玩家信息",
        fillScreen = false,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        rootAlign = "center"
        val selfMenu = this
        if (!Groups.player.contains(target)) {
            close()
            viewer.sendMessage("[yellow]目标玩家已离线。")
            return@open
        }
        val targetUid = playerUid(target)
        val viewerUid = playerUid(viewer)
        val isSelf = viewer === target || viewerUid == targetUid
        title = if (isSelf) "个人中心" else "玩家信息"
        val targetShortId = PlayerData[target].shortId
        val showProfileStats = profileStatsEnabled()
        val loadedProfile = if (showProfileStats) playerProfileView(target) else null
        val profile = loadedProfile?.takeIf { profileStatsEnabled() }
        val targetLevelCode = with(trustLevel) { getTrustLevelCode(targetUid, target) }
        val targetDisplayName = profile?.name ?: target.name
        val viewerLevelCode = with(trustLevel) { getTrustLevelCode(viewerUid, viewer) }
        val viewerOrder = trustOrder(viewerLevelCode)
        val order1 = trustOrder("1")
        val order2 = trustOrder("2")
        val order3 = trustOrder("3")
        val order3PlusPlus = trustOrder("3++")
        val order4 = trustOrder("4")
        val canVotePunishZero = !isSelf && targetLevelCode == "0" && viewerOrder >= order1
        val canDirectRestrictTarget = !isSelf && with(trustLevel) { canDirectRestrictTrustTarget(viewer, target) }
        val canDirectForceOb = !isSelf && (
                (!PlayerData[target].authed && viewerOrder >= order3) ||
                        canDirectRestrictTarget
                )
        val canModerateTarget = !isSelf && with(trustLevel) { canModerateTrustTarget(viewer, target) }
        val canAdminBan = !isSelf && viewerOrder >= order3PlusPlus && canModerateTarget
        // 禁止发起投票：3++ 与 4 级可对他人施加，沿用既有的目标分层边界。
        val canManageVoteStartBan = !isSelf && viewerOrder >= order3PlusPlus && canModerateTarget
        val targetVoteStartBanned = canManageVoteStartBan && VoteEvent.isStartBanned(targetUid)
        val targetForceOb = with(voteOb) { isForceOb(target) }
        val canReleaseForceOb = !isSelf && targetForceOb && (
                viewerOrder >= order4 ||
                        (viewerOrder >= order3PlusPlus && canModerateTarget) ||
                        with(voteOb) { isForceObOwnedBy(target, viewerUid) }
                )
        // 禁言/强制观战属于即时状态，不放入资料缓存，避免管理按钮显示滞后。
        val targetMuted = canDirectRestrictTarget && with(playerMute) { isMuted(target) }
        val canBuildBanTarget = !isSelf && with(playerBuildBan) { canManageBuildBan(viewer, target) }
        val targetBuildBanned = canBuildBanTarget && with(playerBuildBan) { isBuildBanned(target) }

        // 检举封禁对“查看者”的限制（3++/4 豁免；解救类操作不受限；全内存 O(1) 查询）。
        val viewerPunishExempt = viewerOrder >= order3PlusPlus
        val viewerDirectRestrictBlockReason =
            if (viewerPunishExempt) null else with(playerMute) { restrictionBlockReason(viewer) }
        val viewerRestrictVoteBlockReason =
            if (viewerPunishExempt) null else with(playerMute) { restrictVoteStartBlockReason(viewer) }
        val viewerCanDirectRestrict = viewerDirectRestrictBlockReason == null
        val viewerCanStartRestrictVote = viewerRestrictVoteBlockReason == null
        val targetReportStatus = targetReportStatusView(target)
        val tierColor = MenuV4Theme.trustTierColor(profile?.level ?: targetLevelCode)
        val avatarInfo = resolveOnlineAvatarInfo(target, tierColor, targetForceOb)
        val activeFormName = runCatching { with(playerRandomForm) { playerRandomFormName(targetUid, target) } }.getOrNull()

        ui {
            // 在响应式条件分支外预先注册具名动作句柄，保证桌面/窄屏双分支安全共享。
            fun subAction(id: String, command: String): MenuV4Action = action(id) {
                MenuNav.push(viewer, "返回个人中心") {
                    launch(Dispatchers.game) { showPlayerInfo(viewer, target) }
                }
                selfMenu.close()
                launch(Dispatchers.game) { quickCommand(viewer, command) }
            }

            val achievementEnabled = isDatabaseFeatureEnabled(DatabaseFeature.Achievement)
            val signInEnabled = isDatabaseFeatureEnabled(DatabaseFeature.SignIn)
            val stockEnabled = isDatabaseFeatureEnabled(DatabaseFeature.StockMarket)
            val mailEnabled = isDatabaseFeatureEnabled(DatabaseFeature.Mail)
            val shopSubtitle = profile?.let { "余额 ${it.points} MDC" } ?: "技能与限定称号"
            val hasEquippedTitle = profile?.title?.let {
                val c = MenuV4Theme.stripColorMarkup(it).trim()
                c.isNotEmpty() && c != "暂无" && c != "无"
            } ?: false
            val playGroup = if (isSelf) listOf(
                PlayerPanelAction(
                    id = "self_skills",
                    title = "[#f2f4f8]技能中心",
                    subtitle = "释放局内技能",
                    icon = MenuV4Theme.statusSprite("overclock"),
                    iconPlaceholder = "play",
                    iconSize = 25f,
                    accentColor = MenuV4Theme.INFO,
                    action = subAction("act_self_skills", "/skills"),
                ),
                PlayerPanelAction(
                    id = "self_shop",
                    title = "[#f2f4f8]商店中心",
                    subtitle = shopSubtitle,
                    icon = MenuV4Theme.itemSprite("surge-alloy"),
                    iconPlaceholder = "box",
                    iconSize = 25f,
                    accentColor = MenuV4Theme.ACCENT,
                    action = subAction("act_self_shop", "/shop"),
                ),
                PlayerPanelAction(
                    id = "self_maps",
                    title = "[#f2f4f8]地图浏览",
                    subtitle = "缩略图选图换图",
                    icon = "map",
                    iconSize = 24f,
                    iconColor = MenuV4Theme.SUCCESS,
                    accentColor = MenuV4Theme.SUCCESS,
                    action = subAction("act_self_maps", "/maps"),
                ),
                PlayerPanelAction(
                    id = "self_vote",
                    title = "[#f2f4f8]投票菜单",
                    subtitle = "发起全服投票",
                    icon = "ok",
                    iconSize = 24f,
                    iconColor = MenuV4Theme.WARNING,
                    accentColor = MenuV4Theme.WARNING,
                    action = subAction("act_self_vote", "/vote"),
                ),
            ) else emptyList()
            val communityGroup = if (isSelf) listOf(
                PlayerPanelAction("self_posts", "[#f2f4f8]帖子社区", "chat", iconColor = MenuV4Theme.INFO, trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "广场"), action = subAction("act_self_posts", "/posts")),
                PlayerPanelAction("self_wiki", "[#f2f4f8]Wiki 公告", "book", iconColor = MenuV4Theme.ACCENT, trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "公告"), action = subAction("act_self_wiki", "/wiki")),
                if (achievementEnabled) {
                    PlayerPanelAction("self_ach", "[#f2f4f8]成就系统", "star", iconColor = MenuV4Theme.ACCENT, trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "荣誉"), action = subAction("act_self_ach", "/achievements"))
                } else {
                    PlayerPanelAction("self_ach", "成就系统", "star", trailing = "已关闭", disabled = true)
                },
                PlayerPanelAction("self_rank", "[#f2f4f8]排行榜", "list", iconColor = MenuV4Theme.SUCCESS, trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "榜单"), action = subAction("act_self_rank", "/rank")),
            ) else emptyList()
            val formTrailing = if (!activeFormName.isNullOrBlank()) {
                MenuV4Theme.tint("#d7bcff", escapeMarkup(activeFormName))
            } else {
                MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "选择")
            }
            val accountGroup = if (isSelf) listOf(
                if (signInEnabled) {
                    PlayerPanelAction("self_signin", "[#e4e9f2]每日签到", "ok", iconColor = MenuV4Theme.ACCENT, trailing = MenuV4Theme.tint(MenuV4Theme.ACCENT, "领MDC"), action = subAction("act_self_signin", "/signin"))
                } else {
                    PlayerPanelAction("self_signin", "每日签到", "ok", trailing = "已关闭", disabled = true)
                },
                if (stockEnabled) {
                    PlayerPanelAction("self_stock", "[#e4e9f2]股票市场", "up", iconColor = MenuV4Theme.SUCCESS, trailing = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "交易"), action = subAction("act_self_stock", "/stock"))
                } else {
                    PlayerPanelAction("self_stock", "股票市场", "up", trailing = "已关闭", disabled = true)
                },
                PlayerPanelAction("self_seniority", "[#e4e9f2]资历与信任", "info", iconColor = MenuV4Theme.INFO, trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "进度"), action = subAction("act_self_seniority", "/seniority")),
                PlayerPanelAction("self_title", "[#e4e9f2]称号面板", "players", iconColor = MenuV4Theme.ACCENT, trailing = if (hasEquippedTitle) null else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "换装"), action = subAction("act_self_title", "/title")),
                PlayerPanelAction("self_form", "[#e4e9f2]随机形态", "refresh", iconColor = MenuV4Theme.EPIC, trailing = formTrailing, action = subAction("act_self_form", "/randomform")),
                PlayerPanelAction("self_account", "[#e4e9f2]账号管理", "settings", iconColor = "#9aa5b6", action = subAction("act_self_account", "/account")),
                if (mailEnabled) {
                    PlayerPanelAction("self_mail", "[#e4e9f2]游戏邮件", "box", iconColor = MenuV4Theme.ACCENT, trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "邮箱"), action = subAction("act_self_mail", "/mail"))
                } else {
                    PlayerPanelAction("self_mail", "游戏邮件", "box", trailing = "已关闭", disabled = true)
                },
                PlayerPanelAction("self_help", "[#e4e9f2]帮助中心", "info", iconColor = "#9aa5b6", action = subAction("act_self_help", "/help")),
            ) else emptyList()

            val showSocial = !isSelf && socialActionsEnabled()
            val likeAct = if (showSocial) action("act_social_like") {
                if (with(playerReputation) { likePlayer(viewer, targetUid, targetDisplayName) }) {
                    invalidateProfileCache(targetUid)
                }
                if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
            } else null
            val dislikeAct = if (showSocial) action("act_social_dislike") {
                if (with(playerReputation) { dislikePlayer(viewer, targetUid, targetDisplayName) }) {
                    invalidateProfileCache(targetUid)
                }
                if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
            } else null
            val recognizeAct = if (showSocial && viewerOrder >= order2) action("act_social_recognize") {
                if (with(playerRecognition) { recognizePlayer(viewer, targetUid, targetDisplayName) }) {
                    invalidateProfileCache(targetUid)
                }
                if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
            } else null

            val voteKickAct = if (canVotePunishZero) action("act_vote_kick") {
                val reason = openReasonModal(viewer, "发起投票踢出", target.plainName(), "发起投票", MenuV4Theme.WARNING) ?: return@action
                selfMenu.close()
                launch(Dispatchers.game) { with(voteKick) { startKickVote(viewer, target, reason) } }
            } else null
            val voteObAct = if (canVotePunishZero) action("act_vote_ob") {
                if (!viewerCanStartRestrictVote) {
                    MenuV4Toast.info(viewer, viewerRestrictVoteBlockReason ?: "[red]你当前被禁止发起限制类投票。")
                    return@action
                }
                val reason = openReasonModal(viewer, "发起投票强制观战", target.plainName(), "发起投票", MenuV4Theme.WARNING) ?: return@action
                selfMenu.close()
                launch(Dispatchers.game) { with(voteOb) { startObVote(viewer, target, reason) } }
            } else null

            val staffActions = if (!isSelf) buildList {
                if ((!targetForceOb && canDirectForceOb) || canReleaseForceOb) {
                    if (targetForceOb) {
                        add(PlayerPanelAction("staff_unob", "[#38d667]解除强制观战", "ok", MenuV4Theme.SUCCESS, action = action("act_staff_unob") {
                            val currentViewerUid = playerUid(viewer)
                            val currentViewerOrder = with(trustLevel) { getTrustLevelOrder(currentViewerUid, viewer) }
                            val released = with(voteOb) {
                                if (currentViewerOrder >= order4 ||
                                    (currentViewerOrder >= order3PlusPlus && with(trustLevel) { canModerateTrustTarget(viewer, target) })
                                ) releaseForceObPlayer(target)
                                else releaseOwnForceObPlayer(target, currentViewerUid)
                            }
                            if (released) viewer.sendMessage("[green]已解除 [white]${target.name}[green] 的强制观战")
                            else viewer.sendMessage("[yellow]目标当前不在你可解除的强制观战状态")
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    } else if (viewerCanDirectRestrict) {
                        add(PlayerPanelAction("staff_ob", "[#e55454]强制观战", "lock", MenuV4Theme.DANGER, action = action("act_staff_ob") {
                            var currentViewerUid = playerUid(viewer)
                            var currentViewerOrder = with(trustLevel) { getTrustLevelOrder(currentViewerUid, viewer) }
                            var currentAllowed = viewer !== target && currentViewerUid != playerUid(target) && (
                                    (!PlayerData[target].authed && currentViewerOrder >= order3) ||
                                            with(trustLevel) { canDirectRestrictTrustTarget(viewer, target) }
                                    )
                            if (!currentAllowed) {
                                viewer.sendMessage("[yellow]操作者权限或目标状态已变化，无法直接强制观战。")
                                selfMenu.refresh()
                            }
                            if (currentViewerOrder < order4) {
                                val left = with(voteOb) { directForceObCooldownLeft(currentViewerUid) }
                                if (left > 0L) {
                                    MenuV4Toast.info(viewer, "[yellow]直接强制观战冷却中，还需 ${(left + 999L) / 1000L} 秒。")
                                    return@action
                                }
                            }
                            val reason = openReasonModal(viewer, "强制观战", target.plainName(), "确认执行", MenuV4Theme.DANGER) ?: return@action

                            // 理由输入期间玩家可能完成登录、等级变化或已被其他人处理，执行前必须再次校验。
                            currentViewerUid = playerUid(viewer)
                            currentViewerOrder = with(trustLevel) { getTrustLevelOrder(currentViewerUid, viewer) }
                            currentAllowed = Groups.player.contains(target) && viewer !== target && currentViewerUid != playerUid(target) && (
                                    (!PlayerData[target].authed && currentViewerOrder >= order3) ||
                                            with(trustLevel) { canDirectRestrictTrustTarget(viewer, target) }
                                    )
                            if (!currentAllowed) {
                                viewer.sendMessage("[yellow]操作者权限或目标状态已变化，本次强制观战已取消。")
                                if (Groups.player.contains(target)) selfMenu.refresh() else selfMenu.close()
                                return@action
                            }
                            if (with(voteOb) { isForceOb(target) }) {
                                viewer.sendMessage("[yellow]目标已处于强制观战状态。")
                                selfMenu.refresh()
                            }
                            if (currentViewerOrder < order4) {
                                val left = with(voteOb) { directForceObCooldownLeft(currentViewerUid) }
                                if (left > 0L) {
                                    viewer.sendMessage("[yellow]直接强制观战冷却中，还需 [white]${(left + 999L) / 1000L}[yellow] 秒。")
                                    return@action
                                }
                            }
                            val directOwnerUid = currentViewerUid.takeIf { currentViewerOrder < order4 }
                            with(voteOb) { forceObPlayer(target, reason, viewer, directOwnerUid) }
                            if (directOwnerUid != null) with(voteOb) { markDirectForceObCooldown(directOwnerUid) }
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    } else {
                        add(PlayerPanelAction("staff_ob_blk", "强制观战（检举封禁）", "lock", disabled = false, action = action("act_staff_ob_blk") {
                            viewer.sendMessage(viewerDirectRestrictBlockReason ?: "[red]你当前被禁止直接限制他人。")
                        }))
                    }
                }

                if (canDirectRestrictTarget) {
                    if (targetMuted) {
                        add(PlayerPanelAction("staff_unmute", "[#38d667]解除禁言", "ok", MenuV4Theme.SUCCESS, action = action("act_staff_unmute") {
                            if (!with(playerMute) { canManagePlayerMute(viewer, target) }) {
                                viewer.sendMessage("[yellow]操作者权限或目标等级已变化，无法解除禁言。")
                            } else if (!with(playerMute) { unmutePlayer(target, viewer) }) {
                                viewer.sendMessage("[yellow]目标当前未被禁言")
                            }
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    } else if (viewerCanDirectRestrict) {
                        add(PlayerPanelAction("staff_mute", "[#e55454]禁言此玩家", "cancel", MenuV4Theme.DANGER, action = action("act_staff_mute") {
                            val (duration, reason) = openDurationReasonModal(
                                viewer = viewer,
                                title = "禁言玩家",
                                targetName = target.plainName(),
                                allowPermanent = true,
                                confirmLabel = "确认禁言",
                                confirmColor = MenuV4Theme.DANGER,
                            ) ?: return@action
                            val success = if (duration.minutes == null) {
                                with(playerMute) { mutePlayer(target, reason, viewer) }
                            } else {
                                with(playerMute) { mutePlayerTemporary(target, duration.minutes, reason, viewer) }
                            }
                            if (!success) viewer.sendMessage("[yellow]操作者权限或目标等级已变化，本次禁言已取消。")
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    } else {
                        add(PlayerPanelAction("staff_mute_blk", "禁言（检举封禁）", "cancel", disabled = false, action = action("act_staff_mute_blk") {
                            viewer.sendMessage(viewerDirectRestrictBlockReason ?: "[red]你当前被禁止直接限制他人。")
                        }))
                    }
                }

                if (canBuildBanTarget) {
                    if (targetBuildBanned) {
                        add(PlayerPanelAction("staff_unbuildban", "[#38d667]解除禁建", "ok", MenuV4Theme.SUCCESS, action = action("act_staff_unbuildban") {
                            if (!with(playerBuildBan) { canManageBuildBan(viewer, target) }) {
                                viewer.sendMessage("[yellow]操作者权限或目标等级已变化，无法解除禁建。")
                            } else if (!with(playerBuildBan) { enableBuild(target, viewer) }) {
                                viewer.sendMessage("[yellow]目标当前未被禁止建造/拆除")
                            }
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    } else if (viewerCanDirectRestrict) {
                        add(PlayerPanelAction("staff_buildban", "[#e55454]禁止建造", "lock", MenuV4Theme.DANGER, action = action("act_staff_buildban") {
                            val (duration, reason) = openDurationReasonModal(
                                viewer = viewer,
                                title = "禁止建造",
                                targetName = target.plainName(),
                                allowPermanent = true,
                                confirmLabel = "确认禁建",
                                confirmColor = MenuV4Theme.DANGER,
                            ) ?: return@action
                            val success = if (duration.minutes == null) {
                                with(playerBuildBan) { disableBuild(target, reason, viewer) }
                            } else {
                                with(playerBuildBan) { disableBuildTemporary(target, duration.minutes, reason, viewer) }
                            }
                            if (!success) viewer.sendMessage("[yellow]操作者权限或目标等级已变化，本次禁建已取消。")
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    } else {
                        add(PlayerPanelAction("staff_buildban_blk", "禁止建造（检举封禁）", "lock", disabled = false, action = action("act_staff_buildban_blk") {
                            viewer.sendMessage(viewerDirectRestrictBlockReason ?: "[red]你当前被禁止直接限制他人。")
                        }))
                    }
                }

                if (canManageVoteStartBan) {
                    if (targetVoteStartBanned) {
                        add(PlayerPanelAction("staff_unvoteban", "[#38d667]解除禁止投票", "ok", MenuV4Theme.SUCCESS, action = action("act_staff_unvoteban") {
                            val done = VoteEvent.unbanVoteStarter(targetUid)
                            if (done) {
                                viewer.sendMessage("[green]已解除 [white]${target.plainName()}[green] 的禁止发起投票")
                                target.sendMessage("[green]管理员已解除你的禁止发起投票状态。")
                            } else {
                                viewer.sendMessage("[yellow]目标当前没有禁止发起投票记录")
                            }
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    } else {
                        add(PlayerPanelAction("staff_voteban", "[#f6b73c]禁止发起投票", "cancel", MenuV4Theme.WARNING, action = action("act_staff_voteban") {
                            val reason = openReasonModal(viewer, "禁止发起投票", target.plainName(), "确认禁止", MenuV4Theme.WARNING) ?: return@action
                            VoteEvent.banVoteStarter(targetUid, reason)
                            viewer.sendMessage("[green]已禁止 [white]${target.plainName()}[green] 发起投票：[white]$reason")
                            target.sendMessage("[yellow]你已被管理员禁止发起投票：[white]$reason")
                            if (Groups.player.contains(viewer) && Groups.player.contains(target)) selfMenu.refresh()
                        }))
                    }
                }

                if (canAdminBan) {
                    add(PlayerPanelAction("staff_ban_acc", "[#e55454]封禁账号", "trash", MenuV4Theme.DANGER, action = action("act_staff_ban_acc") {
                        if (banAccountFlow(viewer, target.plainName(), PlayerData[target])) selfMenu.close()
                    }))
                    add(PlayerPanelAction("staff_ban_ip", "[#e55454]封禁 IP", "trash", MenuV4Theme.DANGER, action = action("act_staff_ban_ip") {
                        val ip = with(securityGuard) { playerIpForAdmin(target) }
                        if (banIpFlow(viewer, target.plainName(), ip, PlayerData[target], target.uuid())) selfMenu.close()
                    }))
                }
            } else emptyList()

            val hasBreadcrumb = MenuNav.peek(viewer) != null
            responsiveModal(
                desktopWidth = 608f,
                compactWidth = 434f,
                breakpoint = 640,
                background = null,
                margin = 0f,
            ) {
                if (hasBreadcrumb) {
                    breadcrumbBar(currentTitle = if (isSelf) "个人中心" else target.plainName(), cell = { growX(); padBottom(5f) })
                    row()
                }
                renderProfileSummaryCard(
                    displayName = targetDisplayName,
                    shortId = targetShortId,
                    tierColor = tierColor,
                    avatar = avatarInfo,
                    titleMarkup = profile?.title,
                    randomFormName = activeFormName,
                    statusPill = when {
                        targetForceOb -> "观战限制" to MenuV4Theme.WARNING
                        targetMuted -> "禁言中" to MenuV4Theme.DANGER
                        else -> null
                    },
                    profile = profile,
                    reportStatus = targetReportStatus,
                )

                if (isSelf) {
                    row()
                    accentGroupHeading("游玩与常用", accentColor = MenuV4Theme.ACCENT, textColor = "#e4e9f2", padTop = 3f, padBottom = 1f)
                    row()
                    renderFeaturedTwoColTiles(playGroup, rowHeight = 44f, cellPad = 1.5f)
                    row()
                    accentGroupHeading("社区与荣誉", accentColor = MenuV4Theme.INFO, textColor = MenuV4Theme.TEXT_SECONDARY, padTop = 3f, padBottom = 1f)
                    row()
                    renderCompactTwoColTiles(communityGroup, rowHeight = 32f, cellPad = 1.5f)
                    row()
                    accentGroupHeading("个人与帮助", accentColor = "#6e7787", textColor = "#9aa5b6", padTop = 2f, padBottom = 1f)
                    row()
                    renderCompactTwoColTiles(accountGroup, rowHeight = 30f, cellPad = 1.5f, spanLastOdd = true)
                } else {
                    if (showSocial) {
                        row()
                        accentGroupHeading("互动评价", accentColor = MenuV4Theme.SUCCESS, textColor = "#e4e9f2", padTop = 8f, padBottom = 2f)
                        row()
                        table(cell = { growX() }) {
                            renderSocialStatButton("赞 ta", profile?.liked, "up", MenuV4Theme.SUCCESS, likeAct)
                            renderSocialStatButton("踩 ta", profile?.disliked, "down", MenuV4Theme.DANGER, dislikeAct)
                            if (recognizeAct != null) {
                                renderSocialStatButton("认可 ta", profile?.receivedRecognitions, "star", MenuV4Theme.ACCENT, recognizeAct)
                            }
                        }
                    }

                    if (canVotePunishZero) {
                        row()
                        groupHeading("投票处理", color = MenuV4Theme.WARNING, padTop = 9f, padBottom = 3f)
                        row()
                        actionRow(
                            title = "[#f6b73c]投票踢出",
                            subtitle = "发起全服投票移除该玩家（需填写理由）",
                            icon = "warning",
                            iconColor = MenuV4Theme.WARNING,
                            minHeight = 48f,
                            action = voteKickAct,
                            cell = { growX(); padBottom(4f) },
                        )
                        row()
                        actionRow(
                            title = if (viewerCanStartRestrictVote) "[#f6b73c]投票强制观战" else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "投票强制观战（检举封禁）"),
                            subtitle = if (viewerCanStartRestrictVote) "发起全服投票移入观战席（需填写理由）" else "当前因检举记录暂不可发起限制类投票",
                            icon = "warning",
                            iconColor = if (viewerCanStartRestrictVote) MenuV4Theme.WARNING else MenuV4Theme.TEXT_MUTED,
                            minHeight = 48f,
                            action = voteObAct,
                            cell = { growX(); padBottom(2f) },
                        )
                    }

                    if (staffActions.isNotEmpty()) {
                        row()
                        groupHeading("管理操作", color = MenuV4Theme.DANGER, padTop = 9f, padBottom = 3f)
                        row()
                        if (staffActions.size <= 3) {
                            staffActions.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                actionRow(
                                    title = item.title,
                                    icon = item.icon,
                                    iconColor = item.iconColor ?: MenuV4Theme.TEXT_MUTED,
                                    minHeight = 46f,
                                    disabled = item.disabled,
                                    action = item.action,
                                    cell = { growX(); padBottom(4f) },
                                )
                            }
                        } else {
                            renderUniformTwoColActions(staffActions, rowHeight = 46f)
                        }
                    }
                }
            }
        }
    }
}

private fun canUseRecentPlayerPanel(viewer: Player): Boolean {
    val uid = playerUid(viewer)
    return trustOrder(with(trustLevel) { getTrustLevelCode(uid, viewer) }) >= trustOrder("3++")
}

private suspend fun showRecentPlayerPanel(
    viewer: Player,
    record: RecentPlayerRecord,
    returnPage: Int = 1,
    returnQuery: String = "",
) {
    if (!recentPlayerRecordingEnabled()) {
        viewer.sendMessage("[yellow]最近玩家记录功能已被管理员关闭。")
        return
    }
    record.onlinePlayer()?.let {
        showPlayerInfo(viewer, it)
        return
    }

    val profile = if (profileStatsEnabled()) withContext(Dispatchers.IO) {
        loadPlayerProfileViewFromStorage(record.uid, record.name, authed = null, admin = false)
    } else null
    val targetData = record.toPlayerData()
    val canBan = canStaffBanTarget(viewer, targetData)

    MenuV4.open(
        player = viewer,
        title = "最近玩家信息",
        fillScreen = false,
        timeout = 120.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        rootAlign = "center"
        val selfMenu = this
        ui {
            val backAct = action("recent_detail_back") {
                selfMenu.close()
                launch(Dispatchers.game) { openRecentPlayersMenu(viewer, returnPage, returnQuery) }
            }
            val banAccAct = if (canBan) action("recent_ban_acc") {
                if (banAccountFlow(viewer, record.name, targetData)) {
                    selfMenu.close()
                    launch(Dispatchers.game) { openRecentPlayersMenu(viewer, returnPage, returnQuery) }
                }
            } else null
            val banIpAct = if (canBan) action("recent_ban_ip") {
                if (banIpFlow(viewer, record.name, record.ip, targetData, record.uuid)) {
                    selfMenu.close()
                    launch(Dispatchers.game) { openRecentPlayersMenu(viewer, returnPage, returnQuery) }
                }
            } else null

            responsiveModal(
                desktopWidth = 580f,
                compactWidth = 428f,
                breakpoint = 600,
                background = null,
                margin = 0f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回最近玩家"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backAct,
                        cell = { height(36f); minWidth(116f) },
                    )
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "离线 · 最后在线 ${formatAgo(record.lastSeen)}"),
                        align = "right",
                        cell = { growX(); padLeft(8f) },
                    )
                }
                row()
                renderProfileSummaryCard(
                    displayName = escapeMarkup(record.name),
                    shortId = record.shortId,
                    tierColor = "#6e7787",
                    avatar = PlayerAvatarInfo(
                        region = "players",
                        size = 30f,
                        color = MenuV4Theme.TEXT_MUTED,
                        teamHex = "#5c6575",
                        presenceMarkup = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "离线档案 · 最后在线 ${formatAgo(record.lastSeen)}"),
                    ),
                    titleMarkup = profile?.title,
                    monoMetaRows = listOf(
                        "UID" to record.uid,
                        "UUID" to record.uuid,
                        "IP" to record.ip,
                    ),
                    profile = profile,
                    statsDisabledHint = "玩家资料统计显示已关闭。",
                )
                if (canBan) {
                    row()
                    groupHeading("管理操作", color = MenuV4Theme.DANGER, padTop = 9f, padBottom = 3f)
                    row()
                    renderUniformTwoColActions(
                        listOf(
                            PlayerPanelAction("recent_btn_ban_acc", "[#e55454]封禁账号", "trash", MenuV4Theme.DANGER, action = banAccAct),
                            PlayerPanelAction("recent_btn_ban_ip", "[#e55454]封禁 IP", "trash", MenuV4Theme.DANGER, action = banIpAct),
                        ),
                        rowHeight = 46f,
                    )
                }
            }
        }
    }
}

private fun escapeMarkup(text: String): String = text.replace("[", "[[")

private suspend fun openRecentPlayersMenu(viewer: Player, page: Int = 1, initialQuery: String = "") {
    if (!recentPlayerRecordingEnabled()) {
        viewer.sendMessage("[yellow]最近玩家记录功能已被管理员关闭；已有记录仍保留在数据库中。")
        return
    }
    if (!canUseRecentPlayerPanel(viewer)) {
        viewer.sendMessage("[red]权限不足：只有3++协管、4级/admin可以查看最近玩家管理面板。")
        return
    }
    // 只读内存缓存（最多 1000 条）：分页与搜索都在内存里做，不再碰数据库。
    var records = loadRecentPlayersCached()
    if (!recentPlayerRecordingEnabled()) {
        viewer.sendMessage("[yellow]最近玩家记录功能状态已变化，请重新打开菜单。")
        return
    }

    var activeQuery = initialQuery.trim()
    var searchHits: List<RecentSearchHit> = emptyList()
    var searchElapsedMs = 0L
    var searchTimedOut = false
    if (activeQuery.isNotEmpty() && records.isNotEmpty()) {
        val started = System.currentTimeMillis()
        val (hits, timedOut) = withContext(Dispatchers.IO) {
            searchRecentPlayerRecords(records, activeQuery)
        }
        if (!Groups.player.contains(viewer)) return
        searchHits = hits
        searchElapsedMs = System.currentTimeMillis() - started
        searchTimedOut = timedOut
    }

    MenuV4.open(
        player = viewer,
        title = "最近玩家",
        fillScreen = true,
        timeout = 300.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var curPage by state(page.coerceAtLeast(1))
        val selfMenu = this
        ui {
            val submitSearchAct = action("recent_search_submit") { res ->
                val keyword = res.string("recent_player_search")?.trim().orEmpty()
                if (keyword.isEmpty()) {
                    if (activeQuery.isNotEmpty()) {
                        activeQuery = ""
                        searchHits = emptyList()
                        searchTimedOut = false
                        curPage = 1
                        selfMenu.refresh()
                    } else {
                        MenuV4Toast.info(viewer, "[yellow]请输入搜索关键字")
                    }
                    return@action
                }
                val key = viewer.uuid()
                if (recentSearchRunning.putIfAbsent(key, true) != null) {
                    MenuV4Toast.info(viewer, "[yellow]已有搜索正在进行，请等待完成")
                    return@action
                }
                try {
                    val started = System.currentTimeMillis()
                    val (hits, timedOut) = withContext(Dispatchers.IO) {
                        searchRecentPlayerRecords(records, keyword)
                    }
                    searchElapsedMs = System.currentTimeMillis() - started
                    searchHits = hits
                    searchTimedOut = timedOut
                    activeQuery = keyword
                    curPage = 1
                } finally {
                    recentSearchRunning.remove(key)
                }
                if (!Groups.player.contains(viewer)) return@action
                selfMenu.refresh()
            }
            val clearSearchAct = action("recent_search_clear") {
                activeQuery = ""
                searchHits = emptyList()
                searchTimedOut = false
                curPage = 1
                selfMenu.refresh()
            }
            val refreshAct = action("recent_list_refresh") {
                if (!recentPlayerRecordingEnabled()) {
                    selfMenu.close()
                    viewer.sendMessage("[yellow]最近玩家记录功能已被管理员关闭。")
                    return@action
                }
                records = loadRecentPlayersCached()
                if (activeQuery.isNotEmpty() && records.isNotEmpty()) {
                    val key = viewer.uuid()
                    if (recentSearchRunning.putIfAbsent(key, true) != null) {
                        MenuV4Toast.info(viewer, "[yellow]已有搜索正在进行，请等待完成")
                        return@action
                    }
                    try {
                        val started = System.currentTimeMillis()
                        val (hits, timedOut) = withContext(Dispatchers.IO) {
                            searchRecentPlayerRecords(records, activeQuery)
                        }
                        searchElapsedMs = System.currentTimeMillis() - started
                        searchHits = hits
                        searchTimedOut = timedOut
                    } finally {
                        recentSearchRunning.remove(key)
                    }
                } else {
                    searchHits = emptyList()
                    searchTimedOut = false
                }
                if (!Groups.player.contains(viewer)) return@action
                selfMenu.refresh()
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(6f); padRight(6f); padTop(4f) }) {
                breadcrumbBar(currentTitle = "最近玩家")
                row()
                searchBar(
                    fieldId = "recent_player_search",
                    value = activeQuery,
                    hint = "搜索名 / 短 ID / UUID / IP...",
                    maxLength = 64,
                    onSubmit = submitSearchAct,
                    onClear = clearSearchAct,
                    extraRight = {
                        imageButton(
                            icon = "refresh",
                            style = "clearNonei",
                            iconSize = 21f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            action = refreshAct,
                            cell = { size(42f); padLeft(2f) },
                        )
                    },
                )
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            region("recentBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(6f); padRight(6f) }) {
                val isSearching = activeQuery.isNotEmpty()
                val displayRecords = if (isSearching) searchHits.map { it.record } else records
                val pageCount = maxOf(1, (displayRecords.size + RECENT_PLAYERS_PAGE_SIZE - 1) / RECENT_PLAYERS_PAGE_SIZE)
                val safePage = curPage.coerceIn(1, pageCount)
                curPage = safePage
                val startIndex = (safePage - 1) * RECENT_PLAYERS_PAGE_SIZE
                val endIndex = minOf(startIndex + RECENT_PLAYERS_PAGE_SIZE, displayRecords.size)
                val slice = if (displayRecords.isEmpty()) emptyList() else displayRecords.subList(startIndex, endIndex)

                val summary = if (isSearching) {
                    buildString {
                        append("[#5ec8f2]“").append(escapeMarkup(activeQuery)).append("”[]  命中 [#f2f4f8]").append(displayRecords.size)
                        append("[] 条  [#7e8796](").append(searchElapsedMs).append("ms · 已去重)[]")
                        if (searchTimedOut) append("  [#f6b73c]已达 ${RECENT_SEARCH_BUDGET_MILLIS / 1000}s 搜索预算[]")
                        if (displayRecords.size >= RECENT_SEARCH_RESULT_LIMIT) {
                            append("  [#f6b73c]仅展示前 $RECENT_SEARCH_RESULT_LIMIT 条[]")
                        }
                    }
                } else if (displayRecords.isEmpty()) {
                    MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "共 0 条记录 · 支持按玩家名 / 短 ID / UUID / IP 搜索")
                } else {
                    "[#b6beca]共 [#f2f4f8]${displayRecords.size}[] 条记录  [#7e8796]·  当前显示 ${startIndex + 1}-$endIndex  ·  点击查看详情与封禁[]"
                }
                label(summary, align = "left", wrap = true, cell = { growX(); padTop(3f); padBottom(5f); padLeft(2f) })
                row()

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    val rowActions = slice.mapIndexed { idx, record ->
                        action("recent_row_$idx") {
                            selfMenu.close()
                            showRecentPlayerPanel(viewer, record, safePage, activeQuery)
                        }
                    }
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) {
                        if (slice.isEmpty()) {
                            emptyState(
                                message = if (isSearching) {
                                    "[yellow]未找到匹配“${escapeMarkup(activeQuery)}”的最近玩家"
                                } else {
                                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "暂无最近玩家记录")
                                },
                                icon = "players",
                                actionText = if (isSearching) "清空搜索" else "刷新记录",
                                onAction = if (isSearching) clearSearchAct else refreshAct,
                            )
                        } else {
                            slice.forEachIndexed { idx, record ->
                                if (idx > 0) row()
                                val online = record.onlinePlayer() != null
                                val namePart = if (isSearching) highlightKeyword(record.name, activeQuery) else escapeMarkup(record.name)
                                val idPart = if (isSearching) highlightKeyword(record.shortId, activeQuery) else escapeMarkup(record.shortId)
                                val ipPart = if (isSearching) highlightKeyword(record.ip, activeQuery) else escapeMarkup(record.ip)
                                val subtitle = if (isSearching) {
                                    val shortUuid = if (record.uuid.length > 12) "${record.uuid.take(12)}.." else record.uuid
                                    "$ipPart · ${highlightKeyword(shortUuid, activeQuery)} · ${formatAgo(record.lastSeen)}"
                                } else {
                                    "$ipPart · 最后在线 ${formatAgo(record.lastSeen)}"
                                }
                                actionRow(
                                    title = "[#f2f4f8]$namePart[] [#7e8796](#$idPart)[]",
                                    subtitle = subtitle,
                                    icon = "players",
                                    iconColor = if (online) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_MUTED,
                                    trailing = if (online) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "在线") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "离线"),
                                    minHeight = 52f,
                                    action = rowActions[idx],
                                    cell = { growX(); padBottom(4f) },
                                )
                            }
                        }
                    }
                }

                if (pageCount > 1) {
                    row()
                    pagerBar(
                        page = safePage,
                        totalPages = pageCount,
                        extraText = "每页 $RECENT_PLAYERS_PAGE_SIZE 条",
                        onPrev = action("recent_prev_page") {
                            if (curPage > 1) {
                                curPage -= 1
                                selfMenu.updateRegion("recentBody")
                            }
                        },
                        onNext = action("recent_next_page") {
                            if (curPage < pageCount) {
                                curPage += 1
                                selfMenu.updateRegion("recentBody")
                            }
                        },
                    )
                }
            }
        }
    }
}

// ---- 最近玩家内存搜索（2026-12）：只在 IO 线程遍历 ≤1000 条缓存，分批 yield，8 秒预算 ----

private fun matchedFieldsOf(record: RecentPlayerRecord, keyword: String): Set<String> {
    val fields = linkedSetOf<String>()
    if (record.name.contains(keyword, ignoreCase = true)) fields += "name"
    if (record.shortId.equals(keyword, ignoreCase = true) || record.shortId.contains(keyword, ignoreCase = true)) fields += "shortId"
    if (record.uuid.contains(keyword, ignoreCase = true)) fields += "uuid"
    if (record.ip.contains(keyword, ignoreCase = true)) fields += "ip"
    return fields
}

private suspend fun searchRecentPlayerRecords(
    records: List<RecentPlayerRecord>,
    keyword: String,
): Pair<List<RecentSearchHit>, Boolean> {
    val hits = LinkedHashMap<String, RecentSearchHit>()
    val searchStartedAt = System.currentTimeMillis()
    var timedOut = false
    for ((index, record) in records.withIndex()) {
        if ((index + 1) % RECENT_SEARCH_YIELD_EVERY == 0) {
            yield()
            if (System.currentTimeMillis() - searchStartedAt >= RECENT_SEARCH_BUDGET_MILLIS) {
                timedOut = true
                break
            }
        }
        val fields = matchedFieldsOf(record, keyword)
        if (fields.isEmpty()) continue
        val identity = record.uid.ifBlank { record.uuid }.ifBlank { "${record.name}|${record.ip}" }
        hits.putIfAbsent(identity, RecentSearchHit(record, fields))
        if (hits.size >= RECENT_SEARCH_RESULT_LIMIT) break
    }
    return hits.values.toList() to timedOut
}

private fun highlightKeyword(text: String, keyword: String): String {
    if (keyword.isEmpty()) return escapeMarkup(text)
    val builder = StringBuilder()
    var index = 0
    while (true) {
        val found = text.indexOf(keyword, index, ignoreCase = true)
        if (found < 0) {
            builder.append(escapeMarkup(text.substring(index)))
            break
        }
        builder.append(escapeMarkup(text.substring(index, found)))
        builder.append("[yellow]")
        builder.append(escapeMarkup(text.substring(found, found + keyword.length)))
        builder.append("[]")
        index = found + keyword.length
    }
    return builder.toString()
}

// ---- 最近玩家 IP 解析（2026-12）：供 /banipuid、/banip 做离线 IP 封禁 ----

private fun looksLikeRecentSubjectUid(input: String): Boolean =
    input.startsWith("account:", ignoreCase = true) || input.length >= 16

private fun hasUsableRecentIp(ip: String): Boolean =
    ip.isNotBlank() && !ip.equals("unknown", ignoreCase = true)

private fun normalizeRecentIp(raw: String?): String =
    raw?.let { RECENT_IPV4_REGEX.find(it)?.value ?: it.trim().substringBefore('%') }
        ?.takeIf { it.isNotBlank() }
        ?: "unknown"

private fun RecentPlayerRecord.matchesOfflineKeyword(keyword: String, plainKeyword: String): Boolean =
    uid.equals(keyword, ignoreCase = true) ||
            uuid.equals(keyword, ignoreCase = true) ||
            shortId.equals(keyword, ignoreCase = true) ||
            name.equals(keyword, ignoreCase = true) ||
            name.replace(" ", "").equals(plainKeyword, ignoreCase = true)

private fun normalizeRecentPlayerUid(uid: String): String {
    if (uid.isBlank() || uid.startsWith("account:")) return uid
    val account = MdtStorage.getAccountForSubjectUid(uid) ?: return uid
    return MdtStorage.accountSubjectUid(account.id)
}

private fun resolveRecentIpTargetFromAccount(keyword: String): OfflinePlayerIpTarget? {
    if (!looksLikeRecentSubjectUid(keyword)) return null
    val subjectUid = if (keyword.startsWith("account:", ignoreCase = true)) {
        "account:" + keyword.substringAfter(':').trim()
    } else keyword
    if (subjectUid == "account:") return null
    val account = MdtStorage.getAccountForSubjectUid(subjectUid)
    val normalizedUid = account?.let { MdtStorage.accountSubjectUid(it.id) } ?: subjectUid
    // 账号主体与游戏主体都查一次：账号主体行通常存在，查不到时退回输入主体。
    val sameSubject = normalizedUid == subjectUid
    val fallbackName = if (sameSubject) null else MdtStorage.getSubjectName(subjectUid)
    val name = MdtStorage.getSubjectName(normalizedUid) ?: fallbackName
    val fallbackIp = if (sameSubject) null else MdtStorage.getSubjectLastIp(subjectUid)
    val ip = MdtStorage.getSubjectLastIp(normalizedUid) ?: fallbackIp
    if (ip == null || !hasUsableRecentIp(ip)) return null
    return OfflinePlayerIpTarget(
        uid = normalizedUid,
        uuid = if (subjectUid.startsWith("account:")) "" else subjectUid,
        name = name?.takeIf { it.isNotBlank() } ?: normalizedUid,
        ip = ip,
        lastSeen = 0L,
        source = "account",
    )
}

/**
 * 按 3位ID/UUID/账号UID（account:<id>）/玩家名 解析玩家最近一次 IP。
 * 只读最近玩家缓存（最多 1000 条）+ 必要时单次账号表查询，不做全库扫描，找不到返回 null。
 */
suspend fun resolveOfflinePlayerIpTarget(input: String): OfflinePlayerIpTarget? {
    val keyword = input.trim()
    if (keyword.isEmpty()) return null
    val plainKeyword = keyword.replace(" ", "")
    val records = loadRecentPlayersCached()
    val hit = records
        .filter { hasUsableRecentIp(it.ip) && it.matchesOfflineKeyword(keyword, plainKeyword) }
        .maxByOrNull { it.lastSeen }
    if (hit == null && !looksLikeRecentSubjectUid(keyword)) return null
    return withContext(Dispatchers.IO) {
        if (hit != null) {
            // 保留本次最近记录的实际主体 uid：未登录游客不按 UUID 反查绑定账号，防止冒充者借原主人等级逃避管理或串号。
            OfflinePlayerIpTarget(
                uid = hit.uid,
                uuid = hit.uuid,
                name = hit.name,
                ip = hit.ip,
                lastSeen = hit.lastSeen,
                source = "recent",
            )
        } else {
            runCatching { resolveRecentIpTargetFromAccount(keyword) }.getOrNull()
        }
    }
}

/**
 * 按 IP 解析最近使用它的玩家（在线玩家优先，其次最近玩家记录）。找不到返回 null。
 * 仅供 /banip 做目标等级边界检查与封禁记录元数据。
 */
suspend fun resolvePlayerTargetByIp(ip: String): OfflinePlayerIpTarget? {
    val targetIp = normalizeRecentIp(ip)
    if (targetIp == "unknown") return null
    val online = Groups.player.firstOrNull { player ->
        with(securityGuard) { playerIpForAdmin(player) } == targetIp
    }
    if (online != null) {
        val data = PlayerData[online]
        return OfflinePlayerIpTarget(
            uid = data.id,
            uuid = data.uuid,
            name = online.plainName().ifBlank { online.name },
            ip = targetIp,
            lastSeen = System.currentTimeMillis(),
            source = "online",
        )
    }
    val records = loadRecentPlayersCached()
    val hit = records
        .filter { hasUsableRecentIp(it.ip) && normalizeRecentIp(it.ip) == targetIp }
        .maxByOrNull { it.lastSeen }
        ?: return null
    val normalizedUid = withContext(Dispatchers.IO) {
        runCatching { normalizeRecentPlayerUid(hit.uid) }.getOrDefault(hit.uid)
    }
    return OfflinePlayerIpTarget(
        uid = normalizedUid,
        uuid = hit.uuid,
        name = hit.name,
        ip = targetIp,
        lastSeen = hit.lastSeen,
        source = "recent",
    )
}

listen<EventType.PlayerLeave> {
    val uid = PlayerData[it.player].id
    if (recentPlayerRecordingEnabled()) recordRecentPlayerAsync(snapshotPlayer(it.player))
    tapStates.remove(it.player)
    profileCache.remove(uid)
    lastInfoOpenAt.remove(it.player.uuid())
}

listen<EventType.PlayerJoin> {
    if (recentPlayerRecordingEnabled() || profileStatsEnabled()) {
        val snapshot = snapshotPlayer(it.player)
        if (recentPlayerRecordingEnabled()) recordRecentPlayerAsync(snapshot)
        if (profileStatsEnabled()) refreshProfileCacheAsync(snapshot)
    }
}

listen<EventType.ResetEvent> {
    tapStates.clear()
    lastInfoOpenAt.clear()
}

onDisable {
    tapStates.clear()
    profileCache.clear()
    lastInfoOpenAt.clear()
    recentSearchRunning.clear()
    synchronized(recentPlayersLock) {
        recentSaveJob?.cancel()
        recentSaveJob = null
        recentPlayersCache = null
    }
}

listenTo<ReputationChangedEvent> { invalidateProfileCache(uids) }
listenTo<RecognitionChangedEvent> { invalidateProfileCache(uids) }
listenTo<TrustPointChangedEvent> { invalidateProfileCache(uids) }
listenTo<TrustLevelChangedEvent> { invalidateProfileCache(uid) }
listenTo<TrustLevelLockChangedEvent> { invalidateProfileCache(uids) }
listenTo<SeniorityLevelChangedEvent> { invalidateProfileCache(uid) }
listenTo<SeniorityLevelLockChangedEvent> { invalidateProfileCache(uids) }
listenTo<PlayerTitleChangedEvent> { invalidateProfileCache(uids) }

listenTo<DatabaseFeatureChangedEvent> {
    when (feature) {
        DatabaseFeature.PlayerProfileStats -> profileCache.clear()
        DatabaseFeature.RecentPlayerRecording -> synchronized(recentPlayersLock) {
            recentPlayersGeneration.incrementAndGet()
            recentSaveJob?.cancel()
            recentSaveJob = null
            recentPlayersCache = null
        }
        else -> Unit
    }
}

onEnable {
    if (recentPlayerRecordingEnabled()) {
        val generation = recentPlayersGeneration.get()
        launch(Dispatchers.IO) {
            val loaded = loadRecentPlayers()
            if (!recentPlayerRecordingEnabled() || recentPlayersGeneration.get() != generation) return@launch
            synchronized(recentPlayersLock) {
                val current = recentPlayersCache.orEmpty()
                recentPlayersCache = (current + loaded)
                    .distinctBy { it.uid.ifBlank { it.uuid } }
                    .sortedByDescending { it.lastSeen }
                    .take(RECENT_PLAYERS_LIMIT)
                    .toMutableList()
            }
        }
    }
    if (profileStatsEnabled()) Groups.player.forEach { refreshProfileCacheAsync(snapshotPlayer(it)) }
}

listen<EventType.TapEvent> { event ->
    val player = event.player ?: return@listen
    val tile = event.tile ?: return@listen
    val x = tile.x.toInt()
    val y = tile.y.toInt()
    val now = System.currentTimeMillis()

    val state = tapStates[player]
    if (state != null && state.x == x && state.y == y && now - state.lastTapAt <= TAP_CHAIN_TIMEOUT_MILLIS) {
        state.count += 1
        state.lastTapAt = now
    } else {
        tapStates[player] = TapState(x, y, 1, now)
        return@listen
    }

    if (state.count < 2) return@listen
    tapStates.remove(player)

    val target = nearestPlayerIn3x3(x, y) ?: return@listen
    launch(Dispatchers.game) {
        showPlayerInfo(player, target)
    }
}

command("playerinfo", "打开玩家信息/交互面板") {
    usage = "[玩家id/3位id/#游戏id]"
    aliases = listOf("pinfo", "玩家信息")
    attr(ClientOnly)
    body {
        val viewer = player!!
        val target = if (arg.isEmpty()) {
            chooseOnlineTarget(viewer) ?: returnReply("[yellow]已取消选择".with())
        } else {
            resolveOnlineTarget(arg.joinToString("")) ?: returnReply("[red]未找到在线玩家".with())
        }
        showPlayerInfo(viewer, target)
    }
}

command("recentplayers", "管理指令：最近游玩玩家面板（最多1000条，支持搜索）") {
    aliases = listOf("recent", "最近玩家", "最近游玩")
    attr(ClientOnly)
    requirePermission("wayzer.admin.recentPlayers")
    body {
        openRecentPlayersMenu(player!!)
    }
}

PermissionApi.registerDefault("wayzer.admin.recentPlayers", group = "@admin")
