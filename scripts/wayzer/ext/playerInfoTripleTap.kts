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
@file:Depends("coreMindustry/utilTextInput", "理由输入")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能设置")

package wayzer.ext

import coreMindustry.MenuV3
import coreMindustry.lib.MenuNav
import coreMindustry.lib.RootCommands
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
private val textInput = contextScript<coreMindustry.UtilTextInput>()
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

private suspend fun chooseOnlineTarget(viewer: Player): Player? {
    val players = Groups.player.toList().sortedBy { it.plainName().lowercase() }
    if (players.isEmpty()) return null
    var result: Player? = null
    MenuV3(viewer) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 540f
        optionHeight = 48f
        cellPad = 4f

        var page by stateKey(1, keyPrefix = "pinfoChoosePage")
        val perPage = 6
        val totalPages = ((players.size + perPage - 1) / perPage).coerceAtLeast(1)
        val curPage = page.coerceIn(1, totalPages)
        page = curPage
        val pageItems = players.drop((curPage - 1) * perPage).take(perPage)

        title = "选择玩家"
        panel("pinfoChooseTip", background = "pane-solid", margin = 6f) {
            label("[cyan]选择要打开信息面板的在线玩家  [gray]|  [lightgray]共 ${players.size} 人", align = "center", wrap = true)
        }
        accentBar("#5ce1e6", 3f)

        pageItems.forEach { target ->
            val shortId = PlayerData[target].shortId
            val selfTag = if (target === viewer) " [gold](自己)[]" else ""
            option("[white]${target.name}$selfTag  [gray](#$shortId)", icon = "players") {
                result = target
                close()
            }
        }
        repeat((perPage - pageItems.size).coerceAtLeast(0)) { space() }

        column(3) {
            option(if (curPage > 1) "[cyan]◀ 上一页" else "[gray]上一页") {
                if (curPage > 1) {
                    page = curPage - 1
                    refresh()
                }
            }
            option("[white]$curPage / $totalPages") { refresh() }
            option(if (curPage < totalPages) "[cyan]下一页 ▶" else "[gray]下一页") {
                if (curPage < totalPages) {
                    page = curPage + 1
                    refresh()
                }
            }
        }
    }.send().awaitWithTimeout(120.seconds)
    return result
}

private suspend fun askReason(viewer: Player, title: String, targetName: String): String? {
    return with(textInput) {
        textInput(
            viewer,
            title,
            "目标：$targetName\n请输入理由，留空或取消则不执行。",
            lengthLimit = 80,
            timeoutMillis = 60_000
        )
    }?.trim()?.takeIf { it.isNotEmpty() } ?: run {
        viewer.sendMessage("[yellow]已取消操作")
        null
    }
}

private suspend fun askReason(viewer: Player, title: String, target: Player): String? =
    askReason(viewer, title, target.plainName())

private suspend fun askBanMinutes(viewer: Player, title: String, targetName: String, maxMinutes: Int? = null): Int? {
    val maxTip = maxMinutes?.let { "\n你的协管单次封禁上限为 $it 分钟。" }.orEmpty()
    val text = with(textInput) {
        textInput(
            viewer,
            title,
            "目标：$targetName\n请输入封禁时长（分钟），例如 60、1440。$maxTip\n留空或取消则不执行。",
            lengthLimit = 8,
            isNumeric = true,
            timeoutMillis = 60_000,
        )
    }?.trim()
    val minutes = text?.toIntOrNull()?.takeIf { it > 0 }
    if (minutes == null) {
        viewer.sendMessage("[yellow]已取消操作")
        return null
    }
    if (maxMinutes != null && minutes > maxMinutes) {
        viewer.sendMessage("[red]封禁时长超过协管上限：最多 [white]$maxMinutes[red] 分钟。")
        return null
    }
    return minutes
}

private suspend fun askModerationDuration(viewer: Player, title: String, targetName: String): ModerationDuration? {
    val text = with(textInput) {
        textInput(
            viewer,
            title,
            "目标：$targetName\n请输入限制时长（分钟），例如 10、60、1440。\n留空=永久；取消=取消操作。",
            lengthLimit = 8,
            isNumeric = false,
            timeoutMillis = 60_000,
        )
    } ?: run {
        viewer.sendMessage("[yellow]已取消操作")
        return null
    }
    val fixed = text.trim()
    if (fixed.isBlank()) return ModerationDuration(null)
    val minutes = fixed.toIntOrNull()?.takeIf { it > 0 }
    if (minutes == null) {
        viewer.sendMessage("[red]时长格式不正确，请输入大于0的分钟数，或留空表示永久。")
        return null
    }
    return ModerationDuration(minutes)
}

private suspend fun quickCommand(viewer: Player, command: String) {
    RootCommands.handleInput(command, viewer, "/")
}

private fun canStaffBanTarget(viewer: Player, data: PlayerData): Boolean =
    with(trustLevel) { canModerateTrustTarget(viewer, data.id, data.player) }

// 3++协管已开放“全部ban权限”：封禁时长不设上限（目标分层边界仍由 canModerateTrustTarget 控制）。
private fun staffBanMaxMinutes(viewer: Player): Int? = null

private suspend fun banAccountFlow(viewer: Player, targetName: String, data: PlayerData) {
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]你不能封禁同级或更高等级的玩家。")
        return
    }
    val minutes = askBanMinutes(viewer, "封禁账号时长", targetName, staffBanMaxMinutes(viewer)) ?: return
    val reason = askReason(viewer, "封禁账号理由", targetName) ?: return
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]目标等级已变化，本次封禁已取消。")
        return
    }
    with(banImpl) { ban(data, minutes, reason, viewer) }
    viewer.sendMessage("[green]已封禁 [white]$targetName[green] 的账号/主体 [yellow]${minutes}分钟[green]。")
}

private suspend fun banIpFlow(viewer: Player, targetName: String, ip: String, data: PlayerData, targetUuid: String? = null) {
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]你不能封禁同级或更高等级玩家的IP。")
        return
    }
    val minutes = askBanMinutes(viewer, "封禁IP时长", targetName, staffBanMaxMinutes(viewer)) ?: return
    val reason = askReason(viewer, "封禁IP理由", targetName) ?: return
    if (!canStaffBanTarget(viewer, data)) {
        viewer.sendMessage("[red]目标等级已变化，本次IP封禁已取消。")
        return
    }
    val bannedIp = with(securityGuard) { manualBanIp(ip, minutes.toLong(), reason, viewer, targetUuid, targetName) }
    if (bannedIp == null) {
        viewer.sendMessage("[red]无法封禁目标IP（可能是本地/内网IP，或安全风控已关闭）。")
        return
    }
    viewer.sendMessage("[green]已封禁 [white]$targetName[green] 的IP：[white]$bannedIp [yellow]${minutes}分钟[green]。")
}

/**
 * 目标玩家“被成功检举”状态（2026-10-18 检举系统改造，玩家信息面板显示用）。
 *
 * 返回两行：累计被成功检举次数 + 直接限制/发起限制类投票的封禁状态（正常 / 剩余时间 / 永久）。
 * 走 punishmentReport.reportPermissionStatus -> playerMute 内存缓存：O(1)、无 DB/IO；
 * 查询异常时降级为一行“查询失败”，不影响面板其它内容。
 */
private fun targetReportStatusText(target: Player): String = runCatching {
    val status = with(punishmentReport) { reportPermissionStatus(target) }
    val directText = if (status.canDirectRestrict) "[green]正常"
    else "[red]被封禁（${status.directBanText}）"
    val voteText = if (status.canStartRestrictVote) "[green]正常"
    else "[red]被封禁（${status.voteStartBanText}）"
    "[cyan]被成功检举：[yellow]${status.strikeCount}[white] 次\n" +
            "[cyan]直接限制：[white]$directText [cyan]｜限制类投票：[white]$voteText"
}.getOrElse { "[gray]检举状态查询失败" }

private suspend fun showPlayerInfo(viewer: Player, target: Player) {
    if (!allowOpenInfoPanel(viewer)) return
    val targetUid = playerUid(target)
    val viewerUid = playerUid(viewer)
    val isSelf = viewer === target || viewerUid == targetUid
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

    // ===== 检举封禁对“查看者”的限制（2026-10-18 检举系统改造）=====
    // 规则真源在 wayzer/ext/playerMute.kts：被成功检举 → 1 天内禁止直接限制他人（禁言/强制观战/禁建）；
    // 来自投票限制的检举成功还会额外禁止发起限制类投票（/vote ob、/vote mute）。
    // 3++/4 为管理员层级，按实时等级豁免（与核心 preparePunishment 一致）；解救类操作（解除禁言/解禁/解除观战）不受限。
    // 全部为内存查询（O(1)），状态未加载时核心按“未封禁”放行；不在菜单渲染路径做 DB/IO。
    val viewerPunishExempt = viewerOrder >= order3PlusPlus
    val viewerDirectRestrictBlockReason =
        if (viewerPunishExempt) null else with(playerMute) { restrictionBlockReason(viewer) }
    val viewerRestrictVoteBlockReason =
        if (viewerPunishExempt) null else with(playerMute) { restrictVoteStartBlockReason(viewer) }
    val viewerCanDirectRestrict = viewerDirectRestrictBlockReason == null
    val viewerCanStartRestrictVote = viewerRestrictVoteBlockReason == null
    val targetReportStatus = targetReportStatusText(target)

    MenuV3(viewer) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 600f
        optionHeight = 48f
        cellPad = 4f

        title = if (isSelf) "个人中心 · 玩家信息" else "玩家信息 · 交互面板"

        panel("playerProfileCard", background = "pane-solid", margin = 8f) {
            val cardText = if (profile != null) {
                """
                    |[white]${profile.name}[]  ${profile.title}
                    |[cyan]信任：[white]${profile.level}  [gray]|  [cyan]资历：[white]${profile.seniorityLevel}  [gray]|  [cyan]在线：[white]${profile.playHours}
                    |[gold]当前MDC：[white]${profile.points}  [gray]|  [gold]累计MDC：[white]${profile.totalPoints}
                    |[green]赞：[white]${profile.liked}[gray](送${profile.givenLikes})  [red]踩：[white]${profile.disliked}[gray](有效${profile.effectiveDisliked}/送${profile.givenDislikes})  [yellow]认可：[white]${profile.receivedRecognitions}[gray](送${profile.givenRecognitions})
                    |$targetReportStatus
                """.trimMargin()
            } else {
                """
                    |[cyan]名字：[white]$targetDisplayName
                    |[gray]玩家资料统计显示已被管理员关闭；交互与管理按钮仍可正常使用。
                    |$targetReportStatus
                """.trimMargin()
            }
            label(cardText, align = "center", wrap = true)
        }

        accentBar("#5ce1e6", 3f)

        if (isSelf) {
            fun openSub(command: String) {
                MenuNav.push(viewer, "返回个人中心") {
                    launch(Dispatchers.game) { showPlayerInfo(viewer, target) }
                }
                close()
                launch(Dispatchers.game) { quickCommand(viewer, command) }
            }

            column(3) {
                option("[cyan]技能中心", icon = "play") { openSub("/skills") }
                option("[gold]称号面板", icon = "star") { openSub("/title") }
                option("[cyan]商店列表", icon = "box") { openSub("/shop") }
            }
            column(3) {
                if (isDatabaseFeatureEnabled(DatabaseFeature.Achievement)) {
                    option("[yellow]成就系统", icon = "star") { openSub("/achievements") }
                } else {
                    option("[gray]成就已关闭") { viewer.sendMessage("[yellow]成就系统已被管理员关闭。") }
                }
                option("[yellow]排行榜", icon = "list") { openSub("/rank") }
                option("[cyan]账号管理", icon = "players") { openSub("/account") }
            }
            column(3) {
                option("[pink]帖子社区", icon = "chat") { openSub("/posts") }
                option("[cyan]Wiki百科", icon = "book") { openSub("/wiki") }
                option("[green]投票菜单", icon = "ok") { openSub("/vote") }
            }
            column(2) {
                option("[pink]随机变换形态", icon = "refresh") {
                    close()
                    launch(Dispatchers.game) { with(playerRandomForm) { toggleRandomForm(viewer) } }
                }
                option("[cyan]帮助中心 (/help)", icon = "info") { openSub("/help") }
            }
        } else {
            if (socialActionsEnabled()) {
                column(if (viewerOrder >= order2) 3 else 2) {
                    option("[green]赞ta", icon = "up") {
                        close()
                        launch(Dispatchers.game) { with(playerReputation) { likePlayer(viewer, targetUid, targetDisplayName) } }
                    }
                    option("[red]踩ta", icon = "down") {
                        close()
                        launch(Dispatchers.game) { with(playerReputation) { dislikePlayer(viewer, targetUid, targetDisplayName) } }
                    }
                    if (viewerOrder >= order2) {
                        option("[gold]认可ta", icon = "star") {
                            close()
                            launch(Dispatchers.game) { with(playerRecognition) { recognizePlayer(viewer, targetUid, targetDisplayName) } }
                        }
                    }
                }
            }

            if (canVotePunishZero) {
                column(2) {
                    option("[orange]投票踢出", icon = "warning") {
                        close()
                        launch(Dispatchers.game) {
                            val reason = askReason(viewer, "投票踢出理由", target) ?: return@launch
                            with(voteKick) { startKickVote(viewer, target, reason) }
                        }
                    }
                    if (viewerCanStartRestrictVote) {
                        option("[orange]投票强制观战", icon = "warning") {
                            close()
                            launch(Dispatchers.game) {
                                val reason = askReason(viewer, "投票强制观战理由", target) ?: return@launch
                                with(voteOb) { startObVote(viewer, target, reason) }
                            }
                        }
                    } else {
                        option("[gray]投票观战(检举封禁)") {
                            viewer.sendMessage(viewerRestrictVoteBlockReason ?: "[red]你当前被禁止发起限制类投票。")
                        }
                    }
                }
            }

            val staffActions = buildList<Triple<String, String?, suspend () -> Unit>> {
                if ((!targetForceOb && canDirectForceOb) || canReleaseForceOb) {
                    if (targetForceOb) {
                        add(Triple("[green]解除强制观战", "ok") {
                            close()
                            launch(Dispatchers.game) {
                                val currentViewerUid = playerUid(viewer)
                                val currentViewerOrder = with(trustLevel) { getTrustLevelOrder(currentViewerUid, viewer) }
                                val released = with(voteOb) {
                                    if (currentViewerOrder >= order4 ||
                                        (currentViewerOrder >= order3PlusPlus && with(trustLevel) { canModerateTrustTarget(viewer, target) })
                                    ) releaseForceObPlayer(target)
                                    else releaseOwnForceObPlayer(target, currentViewerUid)
                                }
                                if (released)
                                    viewer.sendMessage("[green]已解除 [white]${target.name}[green] 的强制观战")
                                else
                                    viewer.sendMessage("[yellow]目标当前不在你可解除的强制观战状态")
                            }
                        })
                    } else if (viewerCanDirectRestrict) {
                        add(Triple("[red]强制观战", "lock") {
                            close()
                            launch(Dispatchers.game) {
                                var currentViewerUid = playerUid(viewer)
                                var currentViewerOrder = with(trustLevel) { getTrustLevelOrder(currentViewerUid, viewer) }
                                var currentAllowed = viewer !== target && currentViewerUid != playerUid(target) && (
                                        (!PlayerData[target].authed && currentViewerOrder >= order3) ||
                                                with(trustLevel) { canDirectRestrictTrustTarget(viewer, target) }
                                        )
                                if (!currentAllowed) {
                                    viewer.sendMessage("[yellow]操作者权限或目标状态已变化，无法直接强制观战。")
                                    return@launch
                                }
                                if (currentViewerOrder < order4) {
                                    val left = with(voteOb) { directForceObCooldownLeft(currentViewerUid) }
                                    if (left > 0L) {
                                        viewer.sendMessage("[yellow]直接强制观战冷却中，还需 [white]${(left + 999L) / 1000L}[yellow] 秒。")
                                        return@launch
                                    }
                                }
                                val reason = askReason(viewer, "强制观战理由", target) ?: return@launch

                                // 理由输入期间玩家可能完成登录、等级变化或已被其他人处理，执行前必须再次校验。
                                currentViewerUid = playerUid(viewer)
                                currentViewerOrder = with(trustLevel) { getTrustLevelOrder(currentViewerUid, viewer) }
                                currentAllowed = viewer !== target && currentViewerUid != playerUid(target) && (
                                        (!PlayerData[target].authed && currentViewerOrder >= order3) ||
                                                with(trustLevel) { canDirectRestrictTrustTarget(viewer, target) }
                                        )
                                if (!currentAllowed) {
                                    viewer.sendMessage("[yellow]操作者权限或目标状态已变化，本次强制观战已取消。")
                                    return@launch
                                }
                                if (with(voteOb) { isForceOb(target) }) {
                                    viewer.sendMessage("[yellow]目标已处于强制观战状态。")
                                    return@launch
                                }
                                if (currentViewerOrder < order4) {
                                    val left = with(voteOb) { directForceObCooldownLeft(currentViewerUid) }
                                    if (left > 0L) {
                                        viewer.sendMessage("[yellow]直接强制观战冷却中，还需 [white]${(left + 999L) / 1000L}[yellow] 秒。")
                                        return@launch
                                    }
                                }

                                val directOwnerUid = currentViewerUid.takeIf { currentViewerOrder < order4 }
                                with(voteOb) { forceObPlayer(target, reason, viewer, directOwnerUid) }
                                if (directOwnerUid != null) with(voteOb) { markDirectForceObCooldown(directOwnerUid) }
                            }
                        })
                    } else {
                        add(Triple("[gray]强制观战(检举封禁)", null) {
                            viewer.sendMessage(viewerDirectRestrictBlockReason ?: "[red]你当前被禁止直接限制他人。")
                        })
                    }
                }

                if (canDirectRestrictTarget) {
                    if (targetMuted) {
                        add(Triple("[green]解除禁言", "ok") {
                            close()
                            launch(Dispatchers.game) {
                                if (!with(playerMute) { canManagePlayerMute(viewer, target) }) {
                                    viewer.sendMessage("[yellow]操作者权限或目标等级已变化，无法解除禁言。")
                                    return@launch
                                }
                                if (!with(playerMute) { unmutePlayer(target, viewer) })
                                    viewer.sendMessage("[yellow]目标当前未被禁言")
                            }
                        })
                    } else if (viewerCanDirectRestrict) {
                        add(Triple("[red]禁言此玩家", "cancel") {
                            close()
                            launch(Dispatchers.game) {
                                val duration = askModerationDuration(viewer, "禁言时长", target.plainName()) ?: return@launch
                                val reason = askReason(viewer, "禁言理由", target) ?: return@launch
                                val success = if (duration.minutes == null) {
                                    with(playerMute) { mutePlayer(target, reason, viewer) }
                                } else {
                                    with(playerMute) { mutePlayerTemporary(target, duration.minutes, reason, viewer) }
                                }
                                if (!success) viewer.sendMessage("[yellow]操作者权限或目标等级已变化，本次禁言已取消。")
                            }
                        })
                    } else {
                        add(Triple("[gray]禁言(检举封禁)", null) {
                            viewer.sendMessage(viewerDirectRestrictBlockReason ?: "[red]你当前被禁止直接限制他人。")
                        })
                    }
                }

                if (canBuildBanTarget) {
                    if (targetBuildBanned) {
                        add(Triple("[green]解除禁建", "ok") {
                            close()
                            launch(Dispatchers.game) {
                                if (!with(playerBuildBan) { canManageBuildBan(viewer, target) }) {
                                    viewer.sendMessage("[yellow]操作者权限或目标等级已变化，无法解除禁建。")
                                    return@launch
                                }
                                if (!with(playerBuildBan) { enableBuild(target, viewer) })
                                    viewer.sendMessage("[yellow]目标当前未被禁止建造/拆除")
                            }
                        })
                    } else if (viewerCanDirectRestrict) {
                        add(Triple("[red]禁止建造", "lock") {
                            close()
                            launch(Dispatchers.game) {
                                val duration = askModerationDuration(viewer, "禁止建造时长", target.plainName()) ?: return@launch
                                val reason = askReason(viewer, "禁止建造理由", target) ?: return@launch
                                val success = if (duration.minutes == null) {
                                    with(playerBuildBan) { disableBuild(target, reason, viewer) }
                                } else {
                                    with(playerBuildBan) { disableBuildTemporary(target, duration.minutes, reason, viewer) }
                                }
                                if (!success) viewer.sendMessage("[yellow]操作者权限或目标等级已变化，本次禁建已取消。")
                            }
                        })
                    } else {
                        add(Triple("[gray]禁止建造(检举封禁)", null) {
                            viewer.sendMessage(viewerDirectRestrictBlockReason ?: "[red]你当前被禁止直接限制他人。")
                        })
                    }
                }

                if (canAdminBan) {
                    add(Triple("[scarlet]封禁账号", "trash") {
                        close()
                        launch(Dispatchers.game) { banAccountFlow(viewer, target.plainName(), PlayerData[target]) }
                    })
                    add(Triple("[scarlet]封禁IP", "trash") {
                        close()
                        launch(Dispatchers.game) {
                            banIpFlow(viewer, target.plainName(), with(securityGuard) { playerIpForAdmin(target) }, PlayerData[target], target.uuid())
                        }
                    })
                }

                if (canManageVoteStartBan) {
                    if (targetVoteStartBanned) {
                        add(Triple("[green]解除禁止投票", "ok") {
                            close()
                            launch(Dispatchers.game) {
                                val done = VoteEvent.unbanVoteStarter(targetUid)
                                if (done) {
                                    viewer.sendMessage("[green]已解除 [white]${target.plainName()}[green] 的禁止发起投票")
                                    target.sendMessage("[green]管理员已解除你的禁止发起投票状态。")
                                } else {
                                    viewer.sendMessage("[yellow]目标当前没有禁止发起投票记录")
                                }
                            }
                        })
                    } else {
                        add(Triple("[orange]禁止发起投票", "cancel") {
                            close()
                            launch(Dispatchers.game) {
                                val reason = askReason(viewer, "禁止发起投票理由", target) ?: return@launch
                                VoteEvent.banVoteStarter(targetUid, reason)
                                viewer.sendMessage("[green]已禁止 [white]${target.plainName()}[green] 发起投票：[white]$reason")
                                target.sendMessage("[yellow]你已被管理员禁止发起投票：[white]$reason")
                            }
                        })
                    }
                }
            }

            if (staffActions.isNotEmpty()) {
                accentBar("#ff6b6b", 3f)
                column(2) {
                    staffActions.forEach { (btnLabel, icon, act) ->
                        option(btnLabel, icon = icon) { act() }
                    }
                }
            }
        }

        if (MenuNav.peek(viewer) != null) {
            option("返回上一页", icon = "left") {
                val navTarget = MenuNav.take(viewer)
                close()
                if (navTarget != null) {
                    launch(Dispatchers.game) { runCatching { navTarget.action() } }
                }
            }
        }
    }.send().awaitWithTimeout(180.seconds)
}

private fun canUseRecentPlayerPanel(viewer: Player): Boolean {
    val uid = playerUid(viewer)
    return trustOrder(with(trustLevel) { getTrustLevelCode(uid, viewer) }) >= trustOrder("3++")
}

private suspend fun showRecentPlayerPanel(viewer: Player, record: RecentPlayerRecord, returnPage: Int = 1) {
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
    MenuV3(viewer) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 580f
        optionHeight = 48f
        cellPad = 4f

        title = "最近玩家信息（离线）"
        panel("recentPlayerCard", background = "pane-solid", margin = 8f) {
            val identityText = """
                |[white]${record.name}  [gray](#${record.shortId})  [lightgray]最后在线：${formatAgo(record.lastSeen)}
                |[cyan]UID：[white]${record.uid}
                |[cyan]UUID：[white]${record.uuid}
                |[cyan]IP：[white]${record.ip}
            """.trimMargin()
            val profileText = profile?.let {
                """
                    |[cyan]称号：[white]${it.title}  [gray]|  [cyan]信任：[white]${it.level}  [gray]|  [cyan]资历：[white]${it.seniorityLevel}
                    |[cyan]在线：[white]${it.playHours}  [gray]|  [gold]MDC：[white]${it.points}/${it.totalPoints}
                    |[green]赞/踩：[white]${it.liked}/${it.disliked}[gray](有效${it.effectiveDisliked})  [gray]|  [yellow]认可：[white]${it.receivedRecognitions}
                """.trimMargin()
            } ?: "[gray]玩家资料统计显示已关闭。"
            label("$identityText\n$profileText", align = "center", wrap = true)
        }
        accentBar("#ff6b6b", 3f)
        val targetData = record.toPlayerData()
        if (canStaffBanTarget(viewer, targetData)) {
            column(2) {
                option("[scarlet]封禁账号", icon = "trash") {
                    close()
                    launch(Dispatchers.game) { banAccountFlow(viewer, record.name, targetData) }
                }
                option("[scarlet]封禁IP", icon = "trash") {
                    close()
                    launch(Dispatchers.game) { banIpFlow(viewer, record.name, record.ip, targetData, record.uuid) }
                }
            }
        }
        option("返回最近玩家", icon = "left") {
            close()
            launch(Dispatchers.game) { openRecentPlayersMenu(viewer, returnPage) }
        }
    }.send().awaitWithTimeout(120.seconds)
}

private fun escapeMarkup(text: String): String = text.replace("[", "[[")

private fun recentPlayerOptionText(record: RecentPlayerRecord): String {
    val online = record.onlinePlayer() != null
    return "[white]${escapeMarkup(record.name)} [gray](${record.shortId})\n" +
            "[gray]${record.ip} | ${formatAgo(record.lastSeen)} | ${if (online) "[green]在线" else "[lightgray]离线"}"
}

private suspend fun openRecentPlayersMenu(viewer: Player, page: Int = 1) {
    if (!recentPlayerRecordingEnabled()) {
        viewer.sendMessage("[yellow]最近玩家记录功能已被管理员关闭；已有记录仍保留在数据库中。")
        return
    }
    if (!canUseRecentPlayerPanel(viewer)) {
        viewer.sendMessage("[red]权限不足：只有3++协管、4级/admin可以查看最近玩家管理面板。")
        return
    }
    // 只读内存缓存（最多 1000 条）：分页与搜索都在内存里做，不再碰数据库。
    val records = loadRecentPlayersCached()
    if (!recentPlayerRecordingEnabled()) {
        viewer.sendMessage("[yellow]最近玩家记录功能状态已变化，请重新打开菜单。")
        return
    }
    if (records.isEmpty()) {
        viewer.sendMessage("[yellow]暂无最近玩家记录。")
        return
    }
    val pageCount = maxOf(1, (records.size + RECENT_PLAYERS_PAGE_SIZE - 1) / RECENT_PLAYERS_PAGE_SIZE)
    val safePage = page.coerceIn(1, pageCount)
    val startIndex = (safePage - 1) * RECENT_PLAYERS_PAGE_SIZE
    val endIndex = minOf(startIndex + RECENT_PLAYERS_PAGE_SIZE, records.size)
    val slice = records.subList(startIndex, endIndex)

    lateinit var menu: MenuV3
    menu = MenuV3(viewer) {
        // 大列表页：显式 pane 提供滚动区；fillScreen=false 时 wrapInPane 拿不到可分配高度，不能用。
        fillScreen = false
        wrapInPane = false
        rootWidth = 540f
        title = "[cyan]最近玩家"
        msg = """
            |[cyan]共 [white]${records.size}[cyan] 条记录，每页最多 [white]$RECENT_PLAYERS_PAGE_SIZE[cyan] 条；当前第 [white]$safePage/$pageCount[cyan] 页（[white]${startIndex + 1}-$endIndex/${records.size}[cyan]）。
            |[gray]点击条目可打开玩家面板；搜索支持玩家名 / 短ID / UUID / IP。
        """.trimMargin()

        field("recent-player-search", "搜索：玩家名 / 短ID / UUID / IP", 64)
        column(2) {
            option("[cyan]搜索最近玩家") { result ->
                val keyword = result.stringOrNull("recent-player-search")?.trim().orEmpty()
                if (keyword.isEmpty()) {
                    viewer.sendMessage("[yellow]请输入搜索关键字")
                    return@option
                }
                val key = viewer.uuid()
                if (recentSearchRunning.putIfAbsent(key, true) != null) {
                    viewer.sendMessage("[yellow]已有搜索正在进行，请等待上一次搜索完成。")
                    return@option
                }
                try {
                    // 先关菜单（避免重复点击/叠菜单），搜索完成后再打开结果页。
                    menu.close()
                    viewer.sendMessage("[yellow]正在搜索最近玩家……")
                    val searchStartedAt = System.currentTimeMillis()
                    val (hits, timedOut) = withContext(Dispatchers.IO) {
                        searchRecentPlayerRecords(records, keyword)
                    }
                    val elapsed = System.currentTimeMillis() - searchStartedAt
                    // 搜索阶段结束就释放并发锁：下面会打开结果页/列表页并挂起等待关闭，
                    // 若留到 finally 才移除，玩家在结果页里无法立刻发起下一次搜索。
                    recentSearchRunning.remove(key)
                    if (!Groups.player.contains(viewer)) return@option
                    if (hits.isEmpty()) {
                        viewer.sendMessage("[yellow]没有找到匹配的最近玩家：[white]$keyword")
                        openRecentPlayersMenu(viewer, safePage)
                    } else {
                        showRecentSearchResultsMenu(viewer, keyword, hits, elapsed, timedOut, safePage)
                    }
                } finally {
                    recentSearchRunning.remove(key)
                }
            }
            option("[lightgray]刷新记录") {
                menu.close()
                openRecentPlayersMenu(viewer, safePage)
            }
        }

        pane("recent-players-list", 260f) {
            slice.forEach { record ->
                option(recentPlayerOptionText(record)) {
                    menu.close()
                    showRecentPlayerPanel(viewer, record, safePage)
                }
            }
        }

        column(3) {
            option("<- 上一页") {
                if (safePage <= 1) {
                    viewer.sendMessage("[yellow]已经是第一页")
                } else {
                    menu.close()
                    openRecentPlayersMenu(viewer, safePage - 1)
                }
            }
            // 页码占位：点击不重发页面，避免无意义的整页刷新。
            option("[white]$safePage/$pageCount") {}
            option("下一页 ->") {
                if (safePage >= pageCount) {
                    viewer.sendMessage("[yellow]已经是最后一页")
                } else {
                    menu.close()
                    openRecentPlayersMenu(viewer, safePage + 1)
                }
            }
        }
    }
    menu.send().awaitWithTimeout(300.seconds)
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

private fun recentSearchResultText(hit: RecentSearchHit, keyword: String): String {
    val record = hit.record
    val online = record.onlinePlayer() != null
    val shortUuid = if (record.uuid.length > 12) "${record.uuid.take(12)}.." else record.uuid
    // 与 MenuV3 的 2 行按钮高度匹配（控制单行宽度避免 540f/移动端裁切）。
    return "[white]${highlightKeyword(record.name, keyword)} [gray](${highlightKeyword(record.shortId, keyword)}) | " +
            "${if (online) "[green]在线" else "[lightgray]离线"}\n" +
            "[gray]${highlightKeyword(record.ip, keyword)} | ${highlightKeyword(shortUuid, keyword)} | ${formatAgo(record.lastSeen)}"
}

private suspend fun showRecentSearchResultsMenu(
    viewer: Player,
    keyword: String,
    hits: List<RecentSearchHit>,
    elapsedMs: Long,
    timedOut: Boolean,
    returnPage: Int,
) {
    val safeKeyword = escapeMarkup(keyword)
    val limitTip = if (hits.size >= RECENT_SEARCH_RESULT_LIMIT) {
        "\n[yellow]结果已达 [white]$RECENT_SEARCH_RESULT_LIMIT[yellow] 条上限，仅展示前 [white]$RECENT_SEARCH_RESULT_LIMIT[yellow] 条；可加长关键字缩小范围。"
    } else ""
    val timeoutTip = if (timedOut) {
        "\n[yellow]已达到 [white]${RECENT_SEARCH_BUDGET_MILLIS / 1000}[yellow] 秒搜索预算，结果可能不完整。"
    } else ""

    lateinit var menu: MenuV3
    menu = MenuV3(viewer) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 540f
        title = "[cyan]最近玩家搜索"
        msg = "[cyan]搜索：\"$safeKeyword\"[cyan] — 命中 [white]${hits.size}[cyan] 条（已按 uid/uuid 去重），耗时 [white]${elapsedMs}[cyan]ms。" +
                timeoutTip + limitTip
        pane("recent-search-results", 260f) {
            hits.forEach { hit ->
                option(recentSearchResultText(hit, keyword)) {
                    menu.close()
                    showRecentPlayerPanel(viewer, hit.record, returnPage)
                }
            }
        }
        option("[yellow]返回最近玩家列表") {
            menu.close()
            openRecentPlayersMenu(viewer, returnPage)
        }
    }
    menu.send().awaitWithTimeout(300.seconds)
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
            // uid 规范化：游客 UUID 若已绑定账号，尽量换成账号主体；查询失败时退回原 uid。
            val normalizedUid = runCatching { normalizeRecentPlayerUid(hit.uid) }.getOrDefault(hit.uid)
            OfflinePlayerIpTarget(
                uid = normalizedUid,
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
