@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("coreMindustry/menu", "资历与信任等级进度菜单")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/user/trustPoint", "MDC")

package wayzer.user

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import coreLibrary.lib.PermissionApi
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.ServerFeatureSettings
import wayzer.lib.SeniorityLevelChangedEvent
import wayzer.lib.SeniorityLevelLockChangedEvent
import wayzer.lib.TrustLevelChangedEvent
import wayzer.lib.TrustPointChangedEvent
import wayzer.lib.isDatabaseFeatureEnabled
import arc.util.Scaling
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pillTag
import coreMindustry.lib.progressBar
import coreMindustry.lib.responsiveListColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.time.Duration.Companion.seconds
import java.time.Duration
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * MDT 资历等级系统。
 *
 * 信任等级继续负责帖子、管理权限、处罚/风控等信任边界；资历等级负责技能分类与技能使用资格。
 */

private val trustLevel = contextScript<TrustLevel>()
private val trustPoint = contextScript<TrustPoint>()

private val HOUR_MILLIS = 60L * 60L * 1000L
private val PLAY_TICK_MILLIS by config.key(60_000L, "资历系统在线时长写入间隔(ms)")
private val AUTO_FULL_CHECK_MILLIS by config.key(5 * 60_000L, "资历系统在线玩家兜底全量复查间隔(ms)")
private val AUTO_CHECK_BATCH_SIZE by config.key(6, "资历系统每轮自动检测最多处理玩家数，避免一次性打库卡主线程")
private val playTickAt = mutableMapOf<String, Long>()
private val playTickAuthed = mutableMapOf<String, Boolean>()
private val dirtyUids = mutableSetOf<String>()
private val dirtyLock = Any()
private val pendingPlayMillis = mutableMapOf<String, Long>()
private val pendingPlayLock = Any()
private val NO_SENIORITY_LEVEL = ""
private val seniorityLevelCache: Cache<String, String> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterAccess(Duration.ofHours(12))
    .build()
private val seniorityLockCache: Cache<String, Boolean> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterAccess(Duration.ofHours(12))
    .build()
private val playMillisCache: Cache<String, Long> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterAccess(Duration.ofHours(12))
    .build()
private val loadingSeniorityUids = ConcurrentHashMap.newKeySet<String>()

private fun preloadSeniorityState(uid: String) {
    if (!MdtStorage.isPersistentAccountUid(uid)) return
    val profile = MdtStorage.getSeniorityProfile(uid)
    val level = profile.levelCode?.let { normalizeSeniorityLevelCode(it) }
    seniorityLevelCache.put(uid, level ?: NO_SENIORITY_LEVEL)
    seniorityLockCache.put(uid, profile.levelLocked)
    playMillisCache.put(uid, profile.playMillis)
}

private fun scheduleSeniorityPreload(uid: String) {
    if (!MdtStorage.isPersistentAccountUid(uid)) return
    if (seniorityLevelCache.getIfPresent(uid) != null &&
        seniorityLockCache.getIfPresent(uid) != null &&
        playMillisCache.getIfPresent(uid) != null
    ) return
    if (!loadingSeniorityUids.add(uid)) return
    launch(Dispatchers.IO) {
        try {
            preloadSeniorityState(uid)
        } finally {
            loadingSeniorityUids.remove(uid)
        }
    }
}

private data class SeniorityRequirement(
    val level: String,
    val playHours: Long,
    val totalMdc: Int,
)

private data class SeniorityTarget(
    val uid: String,
    val name: String,
    val player: Player?,
)

private val requirements = listOf(
    SeniorityRequirement("1", 1L, 100),
    SeniorityRequirement("2", 16L, 600),
    SeniorityRequirement("3", 64L, 2000),
)

private fun playTimeRecordingEnabled(): Boolean =
    isDatabaseFeatureEnabled(DatabaseFeature.PlayTimeRecording)

private fun seniorityPromotionEnabled(): Boolean =
    isDatabaseFeatureEnabled(DatabaseFeature.SeniorityPromotion)

fun normalizeSeniorityLevelCode(level: String): String? = when (level.trim().lowercase()) {
    "0" -> "0"
    "1" -> "1"
    "2" -> "2"
    "3" -> "3"
    "4", "admin", "4+admin", "4admin" -> "4"
    else -> null
}

fun seniorityLevelOrder(levelCode: String): Int = when (normalizeSeniorityLevelCode(levelCode) ?: "0") {
    "0" -> 0
    "1" -> 10
    "2" -> 20
    "3" -> 30
    "4" -> 40
    else -> 0
}

@Volatile private var lastKnownDefaultBoundSeniorityLevelCode = "1"

private fun defaultBoundSeniorityLevelCode(): String {
    val current = ServerFeatureSettings.getOrNull()
        ?.defaultBoundTrustLevelCode()
        ?.takeIf { it in setOf("1", "2", "3") }
    if (current != null) lastKnownDefaultBoundSeniorityLevelCode = current
    // serverFeatureSettings 依赖本脚本以刷新缓存，不能反向声明脚本依赖；
    // 服务热重载的短窗口沿用最近值，避免暂时取不到服务时把资历下限误降回1。
    return current ?: lastKnownDefaultBoundSeniorityLevelCode
}

private fun maxSeniorityLevelCode(first: String, second: String): String =
    if (seniorityLevelOrder(first) >= seniorityLevelOrder(second)) first else second

fun seniorityLevelName(levelCode: String): String = when (normalizeSeniorityLevelCode(levelCode) ?: "0") {
    "0" -> "资历0级"
    "1" -> "资历1级"
    "2" -> "资历2级"
    "3" -> "资历3级"
    "4" -> "资历4级"
    else -> "未知"
}

private fun storedSeniorityLevelCode(uid: String): String {
    if (!MdtStorage.isPersistentAccountUid(uid)) return "0"
    seniorityLevelCache.getIfPresent(uid)?.let { cached ->
        return cached.takeIf { it.isNotEmpty() } ?: "0"
    }
    if (Thread.currentThread().name == "HeadlessApplication") {
        scheduleSeniorityPreload(uid)
        return "0"
    }
    val loaded = MdtStorage.getSeniorityLevelCode(uid)?.let { normalizeSeniorityLevelCode(it) }
    seniorityLevelCache.put(uid, loaded ?: NO_SENIORITY_LEVEL)
    return loaded ?: "0"
}

fun invalidateSeniorityLevelCache(uid: String) {
    seniorityLevelCache.invalidate(uid)
    seniorityLockCache.invalidate(uid)
    playMillisCache.invalidate(uid)
}

fun invalidateSeniorityLevelCache(uids: Iterable<String>) {
    uids.forEach(::invalidateSeniorityLevelCache)
}

/** 服务器级默认等级批量调整后使用，避免从生产大库携带全量变更 UID 回到游戏线程。 */
fun clearSeniorityLevelCache() {
    seniorityLevelCache.invalidateAll()
    seniorityLockCache.invalidateAll()
    playMillisCache.invalidateAll()
}

private fun isTrustLevel4(uid: String, player: Player?): Boolean =
    with(trustLevel) { getTrustLevelOrder(uid, player) >= trustLevelOrder("4-") }

fun isSessionAuthedForSeniority(player: Player): Boolean = PlayerData[player].authed

fun getSeniorityLevelCode(uid: String, player: Player? = null): String {
    if (player != null && !isSessionAuthedForSeniority(player)) return "0"
    if (isTrustLevel4(uid, player)) return "4"
    return storedSeniorityLevelCode(uid)
}

fun getSeniorityLevelCode(player: Player): String = getSeniorityLevelCode(PlayerData[player].id, player)
fun getSeniorityLevel(uid: String, player: Player? = null): Int = (getSeniorityLevelCode(uid, player).toIntOrNull() ?: 0).coerceIn(0, 4)
fun getSeniorityLevel(player: Player): Int = getSeniorityLevel(PlayerData[player].id, player)
fun getSeniorityLevelOrder(uid: String, player: Player? = null): Int = seniorityLevelOrder(getSeniorityLevelCode(uid, player))
fun getSeniorityLevelOrder(player: Player): Int = getSeniorityLevelOrder(PlayerData[player].id, player)
fun hasSeniorityLevel(player: Player, requiredLevelCode: String): Boolean =
    getSeniorityLevelOrder(player) >= seniorityLevelOrder(requiredLevelCode)
fun isSeniorityAdmin(player: Player): Boolean = hasSeniorityLevel(player, "4")

fun setSeniorityLevel(uid: String, levelCode: String): String {
    val normalized = normalizeSeniorityLevelCode(levelCode) ?: error("Invalid seniority level: $levelCode")
    if (MdtStorage.isPersistentAccountUid(uid)) {
        seniorityLevelCache.put(uid, normalized)
        if (Thread.currentThread().name == "HeadlessApplication") {
            launch(Dispatchers.IO) { runCatching { MdtStorage.setSeniorityLevelCode(uid, normalized) } }
        } else {
            MdtStorage.setSeniorityLevelCode(uid, normalized)
        }
    }
    return normalized
}

fun setManualSeniorityLevel(uid: String, levelCode: String): String {
    val normalized = setSeniorityLevel(uid, levelCode)
    // 管理员手动调整资历等级表示玩法资历的人工裁定，应默认锁定，避免下一轮自动检测立刻覆盖。
    setSeniorityLevelLocked(uid, true)
    return normalized
}

fun emitSeniorityLevelChanged(uid: String, oldLevel: String, newLevel: String) {
    if (oldLevel == newLevel) return
    launch { SeniorityLevelChangedEvent(uid, oldLevel, newLevel).emitAsync() }
}

fun isSeniorityLevelLocked(uid: String): Boolean {
    if (!MdtStorage.isPersistentAccountUid(uid)) return false
    seniorityLockCache.getIfPresent(uid)?.let { return it }
    if (Thread.currentThread().name == "HeadlessApplication") {
        scheduleSeniorityPreload(uid)
        return false
    }
    val locked = MdtStorage.isSeniorityLevelLocked(uid)
    seniorityLockCache.put(uid, locked)
    return locked
}

fun setSeniorityLevelLocked(uid: String, locked: Boolean): Boolean {
    if (MdtStorage.isPersistentAccountUid(uid)) {
        seniorityLockCache.put(uid, locked)
        if (Thread.currentThread().name == "HeadlessApplication") {
            launch(Dispatchers.IO) { runCatching { MdtStorage.setSeniorityLevelLocked(uid, locked) } }
        } else {
            MdtStorage.setSeniorityLevelLocked(uid, locked)
        }
    }
    launch { SeniorityLevelLockChangedEvent(setOf(uid)).emitAsync() }
    return locked
}

fun toggleSeniorityLevelLocked(uid: String): Boolean = setSeniorityLevelLocked(uid, !isSeniorityLevelLocked(uid))

fun playMillis(uid: String): Long {
    if (!MdtStorage.isPersistentAccountUid(uid)) return 0L
    playMillisCache.getIfPresent(uid)?.let { return it }
    if (Thread.currentThread().name == "HeadlessApplication") {
        scheduleSeniorityPreload(uid)
        return 0L
    }
    val loaded = MdtStorage.getPlayMillis(uid)
    playMillisCache.put(uid, loaded)
    return loaded
}
fun playHours(uid: String): Double = playMillis(uid).toDouble() / HOUR_MILLIS.toDouble()

fun formatPlayHours(millis: Long): String = String.format(Locale.ROOT, "%.1f小时", millis.toDouble() / HOUR_MILLIS.toDouble())
fun formatPlayHours(uid: String): String = formatPlayHours(playMillis(uid))

private fun addPlayMillis(uid: String, millis: Long): Long {
    val added = MdtStorage.addPlayMillis(uid, millis)
    markSeniorityDirty(uid)
    return added
}

private fun enqueuePlayMillis(uid: String, millis: Long) {
    if (millis <= 0L) return
    synchronized(pendingPlayLock) {
        pendingPlayMillis[uid] = (pendingPlayMillis[uid] ?: 0L) + millis
    }
    markSeniorityDirty(uid)
}

private fun drainPendingPlayMillis(): Map<String, Long> = synchronized(pendingPlayLock) {
    val batch = pendingPlayMillis.toMap()
    pendingPlayMillis.clear()
    batch
}

private fun flushPendingPlayMillis(reason: String = "auto") {
    val batch = drainPendingPlayMillis()
    if (batch.isEmpty()) return
    launch(Dispatchers.IO) {
        runCatching {
            val startedAt = System.currentTimeMillis()
            val updatedMap = MdtStorage.addPlayMillisBatch(batch)
            updatedMap.forEach { (uid, millis) -> playMillisCache.put(uid, millis) }
            val cost = System.currentTimeMillis() - startedAt
            if (cost >= 250L) logger.warning("资历系统在线时长批量写入耗时 ${cost}ms(reason=$reason, size=${batch.size})")
            markSeniorityDirty(batch.keys)
        }.onFailure {
            synchronized(pendingPlayLock) {
                batch.forEach { (uid, millis) ->
                    pendingPlayMillis[uid] = (pendingPlayMillis[uid] ?: 0L) + millis
                }
            }
            logger.warning("资历系统在线时长批量写入失败(reason=$reason, size=${batch.size}): ${it.message}")
        }
    }
}

private fun flushPendingPlayMillisBlocking(reason: String = "disable") {
    val batch = drainPendingPlayMillis()
    if (batch.isEmpty()) return
    runCatching {
        MdtStorage.addPlayMillisBatch(batch)
        markSeniorityDirty(batch.keys)
    }.onFailure {
        logger.warning("资历系统在线时长最终写入失败(reason=$reason, size=${batch.size}): ${it.message}")
    }
}

private fun setPlayHours(uid: String, hours: Double): Long {
    val fixed = (hours.coerceAtLeast(0.0) * HOUR_MILLIS).toLong()
    val value = MdtStorage.setPlayMillis(uid, fixed)
    playMillisCache.put(uid, value)
    markSeniorityDirty(uid)
    return value
}

private fun addPlayHours(uid: String, hours: Double): Long {
    val delta = (hours * HOUR_MILLIS).toLong().coerceAtLeast(0L)
    val value = MdtStorage.addPlayMillis(uid, delta)
    playMillisCache.put(uid, value)
    markSeniorityDirty(uid)
    return value
}

fun targetSeniorityLevelCode(uid: String, player: Player? = null): String {
    if (player != null && !isSessionAuthedForSeniority(player)) return "0"
    if (isTrustLevel4(uid, player)) return "4"
    val millis = playMillis(uid)
    val totalMdc = with(trustPoint) { getTotalTrustPoints(uid) }
    val naturalLevel = when {
        millis >= 64L * HOUR_MILLIS && totalMdc >= 2000 -> "3"
        millis >= 16L * HOUR_MILLIS && totalMdc >= 600 -> "2"
        millis >= 1L * HOUR_MILLIS && totalMdc >= 100 -> "1"
        else -> "0"
    }
    val bound = player?.let(::isSessionAuthedForSeniority) ?: uid.startsWith("account:")
    return if (bound) maxSeniorityLevelCode(naturalLevel, defaultBoundSeniorityLevelCode()) else naturalLevel
}

fun markSeniorityDirty(uid: String) {
    if (!seniorityPromotionEnabled()) return
    synchronized(dirtyLock) { dirtyUids += uid }
}

fun markSeniorityDirty(uids: Iterable<String>) {
    if (!seniorityPromotionEnabled()) return
    synchronized(dirtyLock) { dirtyUids.addAll(uids) }
}

private fun drainDirtyUids(): List<String> = synchronized(dirtyLock) {
    val batch = dirtyUids.toList()
    dirtyUids.clear()
    batch
}

private fun requeueDirtyUids(uids: Iterable<String>) {
    synchronized(dirtyLock) { dirtyUids.addAll(uids) }
}

private fun clearDirtyUids() {
    synchronized(dirtyLock) { dirtyUids.clear() }
}

private fun onlinePlayerByUid(uid: String): Player? = Groups.player.find { PlayerData[it].id == uid }

private fun dirtyUidForAutoCheck(player: Player): String? {
    val data = PlayerData[player]
    return data.id.takeIf { data.authed }
}

private fun isOnlineGuestUid(uid: String): Boolean =
    onlinePlayerByUid(uid)?.let { !PlayerData[it].authed } == true

private fun displayName(uid: String, player: Player?): String =
    player?.name ?: PlayerData.findByShortId(uid)?.name ?: uid

private data class SeniorityCheckOutcome(
    val uid: String,
    val oldLevel: String,
    val newLevel: String,
    val playerName: String,
)

private fun checkSeniorityLevelInDb(uid: String, player: Player?, sessionAuthed: Boolean, nativeAdmin: Boolean): SeniorityCheckOutcome? {
    val stats = MdtStorage.getSeniorityAutoCheckStats(uid)
    val stored = stats.seniority.levelCode?.let { normalizeSeniorityLevelCode(it) } ?: "0"
    seniorityLevelCache.put(uid, stored)
    seniorityLockCache.put(uid, stats.seniority.levelLocked)
    playMillisCache.put(uid, stats.seniority.playMillis)

    val trust4 = sessionAuthed && (nativeAdmin || normalizeSeniorityLevelCode(stats.trustManualLevelCode.orEmpty()) == "4")
    val oldLevel = when {
        !sessionAuthed -> "0"
        trust4 -> "4"
        else -> stored
    }
    if (!trust4 && stats.seniority.levelLocked) return null

    val naturalLevel = when {
        !sessionAuthed -> "0"
        trust4 -> "4"
        stats.seniority.playMillis >= 64L * HOUR_MILLIS && stats.trustPoints.total >= 2000 -> "3"
        stats.seniority.playMillis >= 16L * HOUR_MILLIS && stats.trustPoints.total >= 600 -> "2"
        stats.seniority.playMillis >= 1L * HOUR_MILLIS && stats.trustPoints.total >= 100 -> "1"
        else -> "0"
    }
    val bound = sessionAuthed && (player != null || uid.startsWith("account:"))
    val newLevel = if (!trust4 && bound) {
        maxSeniorityLevelCode(naturalLevel, defaultBoundSeniorityLevelCode())
    } else naturalLevel
    if (oldLevel == newLevel) return null

    if (!trust4) {
        MdtStorage.setSeniorityLevelCode(uid, newLevel)
        seniorityLevelCache.put(uid, newLevel)
    } else {
        // 信任4级只是有效资历覆盖，不写入资历表，避免以后取消4级后残留资历4。
        seniorityLevelCache.invalidate(uid)
    }
    val name = displayName(uid, player)
    return SeniorityCheckOutcome(uid, oldLevel, newLevel, name)
}

fun checkSeniorityLevel(uid: String) {
    val player = onlinePlayerByUid(uid)
    val sessionAuthed = player?.let { isSessionAuthedForSeniority(it) } ?: true
    val nativeAdmin = player?.admin == true
    val outcome = checkSeniorityLevelInDb(uid, player, sessionAuthed, nativeAdmin) ?: return
    emitSeniorityLevelChanged(outcome.uid, outcome.oldLevel, outcome.newLevel)
    if (seniorityLevelOrder(outcome.newLevel) > seniorityLevelOrder(outcome.oldLevel)) {
        broadcast("[gold]恭喜[white]${outcome.playerName}[gold]资历等级提升到了[yellow]${outcome.newLevel}级[gold]！".with())
    } else {
        broadcast("[yellow]${outcome.playerName} 的资历等级调整为了[orange]${outcome.newLevel}级[yellow]。".with())
    }
}

suspend fun checkSeniorityLevelAsync(uid: String) {
    if (!MdtStorage.isPersistentAccountUid(uid)) return
    val player = onlinePlayerByUid(uid)
    val sessionAuthed = player?.let { isSessionAuthedForSeniority(it) } ?: true
    if (player != null && !sessionAuthed) return
    val nativeAdmin = player?.admin == true
    val outcome = withContext(Dispatchers.IO) {
        checkSeniorityLevelInDb(uid, player, sessionAuthed, nativeAdmin)
    } ?: return
    emitSeniorityLevelChanged(outcome.uid, outcome.oldLevel, outcome.newLevel)
    if (seniorityLevelOrder(outcome.newLevel) > seniorityLevelOrder(outcome.oldLevel)) {
        broadcast("[gold]恭喜[white]${outcome.playerName}[gold]资历等级提升到了[yellow]${outcome.newLevel}级[gold]！".with())
    } else {
        broadcast("[yellow]${outcome.playerName} 的资历等级调整为了[orange]${outcome.newLevel}级[yellow]。".with())
    }
}

private fun tickPlayTime(
    player: Player,
    now: Long = System.currentTimeMillis(),
    record: Boolean = playTimeRecordingEnabled(),
) {
    val key = player.uuid()
    val data = PlayerData[player]
    val currentAuthed = data.authed
    val wasAuthed = playTickAuthed.put(key, currentAuthed) ?: currentAuthed
    val last = playTickAt.put(key, now) ?: now
    val delta = (now - last).coerceAtLeast(0L)
    if (record && delta > 0L && currentAuthed && wasAuthed) {
        enqueuePlayMillis(data.id, delta)
    }
}

private fun safeTickPlayTime(player: Player, reason: String = "auto") {
    runCatching { tickPlayTime(player) }
        .onFailure { logger.warning("资历系统在线时长写入失败(reason=$reason, player=${player.plainName()}, uuid=${player.uuid()}): ${it.message}") }
}

private suspend fun safeCheckSeniorityLevel(uid: String, reason: String = "auto") {
    if (isOnlineGuestUid(uid)) return
    runCatching {
        val startedAt = System.currentTimeMillis()
        checkSeniorityLevelAsync(uid)
        val cost = System.currentTimeMillis() - startedAt
        if (cost >= 200L) logger.warning("资历系统自动检测耗时 ${cost}ms(reason=$reason, uid=$uid)")
    }.onFailure { logger.warning("资历系统自动检测失败(reason=$reason, uid=$uid): ${it.message}") }
}

private fun safeMarkPlayerDirty(player: Player, reason: String = "auto") {
    runCatching { dirtyUidForAutoCheck(player)?.let(::markSeniorityDirty) }
        .onFailure { logger.warning("资历系统标记待检测失败(reason=$reason, player=${player.plainName()}, uuid=${player.uuid()}): ${it.message}") }
}

private fun resolveSeniorityTarget(text: String): SeniorityTarget {
    val data = PlayerData.findByShortId(text)
    val uid = data?.id ?: text
    val name = data?.player?.name ?: data?.name ?: text
    return SeniorityTarget(uid, name, data?.player)
}

private fun canManageSeniority(operator: Player?): Boolean {
    if (operator == null) return true
    return with(trustLevel) { isSeniorAdminOrHigher(operator) }
}

private fun nextRequirementText(uid: String, levelCode: String): String {
    val level = (levelCode.toIntOrNull() ?: 0).coerceIn(0, 4)
    if (level >= 4) return "已拥有资历4级"
    if (level >= 3) return "已达到自然资历最高级；资历4级仅由信任4级/admin或管理员手动设置获得。"
    val req = requirements.firstOrNull { it.level.toInt() == level + 1 } ?: return "无下一等级条件"
    val currentMillis = playMillis(uid)
    val currentTotalMdc = with(trustPoint) { getTotalTrustPoints(uid) }
    val leftMillis = (req.playHours * HOUR_MILLIS - currentMillis).coerceAtLeast(0L)
    val leftMdc = (req.totalMdc - currentTotalMdc).coerceAtLeast(0)
    return "下一级资历${req.level}：需要在线${req.playHours}小时/累计${req.totalMdc}MDC；还差 ${formatPlayHours(leftMillis)} / ${leftMdc}MDC"
}

private fun seniorityStatusText(uid: String, name: String, player: Player?): String {
    val trust = with(trustLevel) { getTrustLevelDisplayCode(uid, player) }
    val stored = storedSeniorityLevelCode(uid)
    val effective = getSeniorityLevelCode(uid, player)
    val millis = playMillis(uid)
    val currentMdc = with(trustPoint) { getTrustPoints(uid) }
    val totalMdc = with(trustPoint) { getTotalTrustPoints(uid) }
    val overrideText = if (effective == "4" && stored != "4" && isTrustLevel4(uid, player)) " [gray](信任4-/4级/admin覆盖)" else ""
    return """
        |[cyan]玩家：[white]$name
        |[cyan]UID：[white]$uid
        |[cyan]信任等级：[white]$trust
        |[cyan]资历等级：[white]$effective[gray]（${seniorityLevelName(effective)}）$overrideText
        |[cyan]资历锁定：[white]${if (isSeniorityLevelLocked(uid)) "是" else "否"}
        |[cyan]累计在线：[white]${formatPlayHours(millis)}
        |[cyan]当前/累计MDC：[white]$currentMdc/$totalMdc
        |[gray]${nextRequirementText(uid, effective)}
    """.trimMargin()
}

listenTo<TrustPointChangedEvent> { markSeniorityDirty(uids) }
listenTo<TrustLevelChangedEvent> { markSeniorityDirty(uid) }
listenTo<SeniorityLevelLockChangedEvent> { markSeniorityDirty(uids) }

listenTo<DatabaseFeatureChangedEvent> {
    when (feature) {
        DatabaseFeature.PlayTimeRecording -> {
            // 关闭时精确记到开关变更时刻；开启时只重置计时锚点，避免把停用期间补记进去。
            Groups.player.toList().forEach { player ->
                runCatching { tickPlayTime(player, changedAtMillis, record = oldEnabled) }
                    .onFailure { logger.warning("在线时长开关切换时刷新计时锚点失败(${player.plainName()}): ${it.message}") }
            }
            if (!newEnabled) flushPendingPlayMillis("feature-off")
        }
        DatabaseFeature.SeniorityPromotion -> {
            if (newEnabled) Groups.player.toList().forEach { safeMarkPlayerDirty(it, "feature-on") }
            else clearDirtyUids()
        }
        else -> Unit
    }
}

listen<EventType.PlayerJoin> {
    playTickAt[it.player.uuid()] = System.currentTimeMillis()
    playTickAuthed[it.player.uuid()] = PlayerData[it.player].authed
    scheduleSeniorityPreload(PlayerData[it.player].id)
    safeMarkPlayerDirty(it.player, "join")
}

listen<EventType.PlayerLeave> {
    safeTickPlayTime(it.player, "leave")
    playTickAt.remove(it.player.uuid())
    playTickAuthed.remove(it.player.uuid())
}

listen<EventType.GameOverEvent> {
    Groups.player.forEach {
        safeTickPlayTime(it, "gameover")
        safeMarkPlayerDirty(it, "gameover")
    }
    flushPendingPlayMillis("gameover")
}

listen<EventType.ResetEvent> {
    Groups.player.forEach {
        safeTickPlayTime(it, "reset")
        safeMarkPlayerDirty(it, "reset")
    }
    flushPendingPlayMillis("reset")
}

onEnable {
    val now = System.currentTimeMillis()
    Groups.player.forEach {
        playTickAt[it.uuid()] = now
        playTickAuthed[it.uuid()] = PlayerData[it].authed
        safeMarkPlayerDirty(it, "enable")
    }
    launch(Dispatchers.game) {
        while (true) {
            delay(PLAY_TICK_MILLIS.coerceAtLeast(10_000L))
            Groups.player.toList().forEach { safeTickPlayTime(it, "periodic") }
            flushPendingPlayMillis("periodic")
        }
    }
    launch(Dispatchers.game) {
        var lastFullCheckAt = 0L
        while (true) {
            delay(3000)
            if (!seniorityPromotionEnabled()) {
                clearDirtyUids()
                continue
            }
            val now = System.currentTimeMillis()
            if (now - lastFullCheckAt >= AUTO_FULL_CHECK_MILLIS.coerceAtLeast(60_000L)) {
                Groups.player.toList().forEach { safeMarkPlayerDirty(it, "full-check") }
                lastFullCheckAt = now
            }
            val dirty = drainDirtyUids()
            val limit = AUTO_CHECK_BATCH_SIZE.coerceAtLeast(1)
            dirty.take(limit).forEach { safeCheckSeniorityLevel(it, "dirty") }
            if (dirty.size > limit) requeueDirtyUids(dirty.drop(limit))
        }
    }
}

onDisable {
    Groups.player.forEach { safeTickPlayTime(it, "disable") }
    withContext(NonCancellable + Dispatchers.IO) {
        flushPendingPlayMillisBlocking("disable")
    }
    playTickAt.clear()
    playTickAuthed.clear()
    seniorityLevelCache.invalidateAll()
    seniorityLockCache.invalidateAll()
    playMillisCache.invalidateAll()
    clearDirtyUids()
}

private fun calculateTrustEffectiveDislikes(
    stats: MdtStorage.TrustPromotionStats,
): Int = max(
    0,
    stats.reputation.receivedDislikes +
        stats.recentReputation.receivedDislikes * 2 -
        stats.recognition.received * 2 -
        stats.reputation.receivedLikes / 20 -
        stats.recentReputation.receivedLikes / 3
)

private data class TrustConditionItem(
    val label: String,
    val met: Boolean,
    val detail: String,
)

private suspend fun openSeniorityAndTrustMenu(player: Player) {
    data class ProgressSnapshot(
        val authed: Boolean,
        val uid: String,
        val seniorityCode: String,
        val seniorityStored: String,
        val seniorityLocked: Boolean,
        val seniorityOverrideByTrust4: Boolean,
        val playMillis: Long,
        val trustCode: String,
        val trustDisplay: String,
        val trustLocked: Boolean,
        val stats: MdtStorage.TrustPromotionStats,
        val effectiveDislikes: Int,
    )

    suspend fun loadSnapshot(): ProgressSnapshot = withContext(Dispatchers.IO) {
        val data = PlayerData[player]
        val uid = data.id
        val authed = isSessionAuthedForSeniority(player)
        val stored = storedSeniorityLevelCode(uid)
        val effSeniority = getSeniorityLevelCode(uid, player)
        val trust4 = isTrustLevel4(uid, player)
        val playMs = playMillis(uid)
        val trustCode = with(trustLevel) { getTrustLevelCode(uid, player) }
        val trustDisplay = with(trustLevel) { getTrustLevelDisplayCode(uid, player) }
        val trustLocked = with(trustLevel) { isTrustLevelLocked(uid) }
        val stats = MdtStorage.getTrustPromotionStats(uid)
        val effDislikes = calculateTrustEffectiveDislikes(stats)
        ProgressSnapshot(
            authed = authed,
            uid = uid,
            seniorityCode = effSeniority,
            seniorityStored = stored,
            seniorityLocked = isSeniorityLevelLocked(uid),
            seniorityOverrideByTrust4 = effSeniority == "4" && stored != "4" && trust4,
            playMillis = playMs,
            trustCode = trustCode,
            trustDisplay = trustDisplay,
            trustLocked = trustLocked,
            stats = stats,
            effectiveDislikes = effDislikes,
        )
    }

    var snap = loadSnapshot()

    MenuV4.open(
        player = player,
        title = "资历与信任进度",
        fillScreen = true,
        timeout = 180.seconds,
    ) {
        val selfMenu = this
        ui {
            val refreshAct = action("progress_refresh") {
                if (PlayerData[player].authed) {
                    withContext(Dispatchers.IO) { checkSeniorityLevel(PlayerData[player].id) }
                }
                snap = loadSnapshot()
                selfMenu.updateRegion("progressBody")
                MenuV4Toast.info(player, "[cyan]已刷新资历与信任等级进度。", 1.8f)
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("资历与信任进度")
                    row()
                }
                table(cell = { growX(); padBottom(4f) }) {
                    label(
                        "[cyan]我的资历与信任进度  [gray](资历解锁技能/抽奖，信任用于社区与管理)",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "刷新"),
                        icon = "refresh",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = refreshAct,
                        cell = { height(36f); padLeft(8f); align("right") },
                    )
                }
                row()
                divider(color = MenuV4Theme.INFO, height = 2f, padV = 2f)
            }
            row()

            region(
                id = "progressBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
            ) {
                val cur = snap
                val tierColor = MenuV4Theme.trustTierColor(cur.trustCode)
                val currentHours = cur.playMillis.toDouble() / HOUR_MILLIS.toDouble()
                val currentTotalMdc = cur.stats.points.total
                val currentMdc = cur.stats.points.current

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        val isDesktop = colWidth >= 600f
                        val barW = if (isDesktop) 340f else 230f
                        val labelW = if (isDesktop) 112f else 92f

                        table(cell = { growX(); padBottom(6f) }) {
                            defaults { uniformX(); growX(); pad(2f) }
                            kpiTile(
                                caption = "资历等级",
                                valueMarkup = "[#5ce1e6]${seniorityLevelName(cur.seniorityCode)}[]",
                                accentColor = MenuV4Theme.INFO,
                                icon = "star",
                                iconColor = MenuV4Theme.INFO,
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "信任等级",
                                valueMarkup = "[$tierColor]${cur.trustDisplay}级[]",
                                accentColor = tierColor,
                                icon = "players",
                                iconColor = tierColor,
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "在线 / 累计MDC",
                                valueMarkup = "[white]${formatPlayHours(cur.playMillis)} [gray]/ [gold]$currentTotalMdc[]",
                                accentColor = MenuV4Theme.ACCENT,
                                icon = MenuV4Theme.itemSprite("surge-alloy"),
                                iconPlaceholder = "starSmall",
                                margin = 4f,
                            )
                        }
                        row()

                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX(); padBottom(8f) }) {
                            image("whiteui", width = 4f, scaling = Scaling.stretch, color = MenuV4Theme.INFO, cell = { width(4f); fillY() })
                            table(align = "left", margin = 10f, cell = { growX(); align("left") }) {
                                table(cell = { growX(); padBottom(4f) }) {
                                    label("[cyan]● 资历等级进度（技能 / 抽奖 / 杂交解锁）", align = "left", wrap = true, cell = { growX() })
                                    if (cur.seniorityLocked) {
                                        pillTag(
                                            text = MenuV4Theme.tint(MenuV4Theme.WARNING, "已锁定"),
                                            bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                            cell = { align("right"); padLeft(6f) },
                                        )
                                    } else if (cur.seniorityOverrideByTrust4) {
                                        pillTag(
                                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "信任4级覆盖"),
                                            bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                            cell = { align("right"); padLeft(6f) },
                                        )
                                    }
                                }
                                row()
                                val seniorityNum = (cur.seniorityCode.toIntOrNull() ?: 0).coerceIn(0, 4)
                                val nextReq = if (seniorityNum < 3) {
                                    requirements.firstOrNull { it.level.toInt() == seniorityNum + 1 }
                                } else null

                                if (!cur.authed) {
                                    label("[yellow]当前为游客会话，请先 /login 或 /register 登录账号累计资历。", align = "left", wrap = true, cell = { growX() })
                                } else if (nextReq != null) {
                                    val reqHours = nextReq.playHours.toDouble().coerceAtLeast(1.0)
                                    val reqMdc = nextReq.totalMdc.coerceAtLeast(1)
                                    label(
                                        "[white]下一级目标：[gold]资历 ${nextReq.level} 级 [gray]（2级解锁抽奖，3级解锁3级技能/杂交）",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padBottom(6f) },
                                    )
                                    row()
                                    table(cell = { growX(); padBottom(4f) }) {
                                        label("[cyan]在线时长[]", align = "left", cell = { width(labelW); align("left"); padRight(6f) })
                                        progressBar(
                                            ratio = (currentHours / reqHours).toFloat(),
                                            text = "${formatPlayHours(cur.playMillis)} / ${nextReq.playHours}.0小时",
                                            barWidth = barW,
                                            height = 22f,
                                            barColor = MenuV4Theme.INFO,
                                        )
                                    }
                                    row()
                                    table(cell = { growX(); padBottom(4f) }) {
                                        label("[gold]累计 MDC[]", align = "left", cell = { width(labelW); align("left"); padRight(6f) })
                                        progressBar(
                                            ratio = currentTotalMdc.toFloat() / reqMdc.toFloat(),
                                            text = "$currentTotalMdc / $reqMdc MDC",
                                            barWidth = barW,
                                            height = 22f,
                                            barColor = MenuV4Theme.ACCENT,
                                        )
                                    }
                                } else {
                                    label(
                                        if (seniorityNum >= 4) "[green]你已拥有最高资历 4 级（含全分类技能资格）。"
                                        else "[green]你已达到自然资历最高级（3 级）；资历 4 级仅由信任 4 级/admin 或管理员任命。",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                }
                            }
                        }
                        row()

                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX() }) {
                            image("whiteui", width = 4f, scaling = Scaling.stretch, color = tierColor, cell = { width(4f); fillY() })
                            table(align = "left", margin = 10f, cell = { growX(); align("left") }) {
                                table(cell = { growX(); padBottom(4f) }) {
                                    label("[$tierColor]● 信任等级进度（社区 / 赞踩 / 认可 / 权限）", align = "left", wrap = true, cell = { growX() })
                                    if (cur.trustLocked) {
                                        pillTag(
                                            text = MenuV4Theme.tint(MenuV4Theme.WARNING, "已锁定"),
                                            bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                            cell = { align("right"); padLeft(6f) },
                                        )
                                    }
                                }
                                row()

                                if (!cur.authed) {
                                    label("[yellow]游客默认 0 级；登录/注册账号后即可开启自动信任等级评定。", align = "left", wrap = true, cell = { growX() })
                                } else if (cur.trustCode == "4" || cur.trustCode == "4-" || cur.trustCode == "3++") {
                                    label(
                                        "[green]你当前为 [${tierColor}]${cur.trustDisplay} 级[]（人工任命层级，不受自动降级影响）。",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padBottom(4f) },
                                    )
                                } else {
                                    val rep = cur.stats.reputation
                                    val rec = cur.stats.recognition
                                    val effDis = cur.effectiveDislikes
                                    val (nextTrustName, conds) = when (cur.trustCode) {
                                        "0", "1" -> "2 级" to listOf(
                                            TrustConditionItem("收到赞 ≥ 10", rep.receivedLikes >= 10, "${rep.receivedLikes}/10"),
                                            TrustConditionItem("送出赞 ≥ 20", rep.givenLikes >= 20, "${rep.givenLikes}/20"),
                                            TrustConditionItem("累计 MDC ≥ 10", currentTotalMdc >= 10, "$currentTotalMdc/10"),
                                        )
                                        "2" -> "3 级" to listOf(
                                            TrustConditionItem("收到赞 ≥ 20", rep.receivedLikes >= 20, "${rep.receivedLikes}/20"),
                                            TrustConditionItem("送出赞 ≥ 30", rep.givenLikes >= 30, "${rep.givenLikes}/30"),
                                            TrustConditionItem("累计 MDC ≥ 100", currentTotalMdc >= 100, "$currentTotalMdc/100"),
                                            TrustConditionItem("当前 MDC > 50", currentMdc > 50, "$currentMdc/51"),
                                            TrustConditionItem("有效被踩 ≤ 20", effDis <= 20, "当前 $effDis"),
                                            TrustConditionItem("收到认可 ≥ 5", rec.received >= 5, "${rec.received}/5"),
                                            TrustConditionItem("认可他人 ≥ 1", rec.given >= 1, "${rec.given}/1"),
                                        )
                                        else -> "3+ 级" to listOf(
                                            TrustConditionItem("收到赞 ≥ 30", rep.receivedLikes >= 30, "${rep.receivedLikes}/30"),
                                            TrustConditionItem("送出赞 ≥ 30", rep.givenLikes >= 30, "${rep.givenLikes}/30"),
                                            TrustConditionItem("累计 MDC ≥ 200", currentTotalMdc >= 200, "$currentTotalMdc/200"),
                                            TrustConditionItem("当前 MDC > 100", currentMdc > 100, "$currentMdc/101"),
                                            TrustConditionItem("有效被踩 ≤ 15", effDis <= 15, "当前 $effDis"),
                                            TrustConditionItem("收到认可 ≥ 20", rec.received >= 20, "${rec.received}/20"),
                                            TrustConditionItem("认可他人 ≥ 1", rec.given >= 1, "${rec.given}/1"),
                                        )
                                    }

                                    if (cur.trustCode == "3+") {
                                        label(
                                            "[green]你已达到自然信任最高级 3+ 级！（需维持下方动态条件，最低保底不低于 2 级）",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padBottom(4f) },
                                        )
                                    } else {
                                        val metCount = conds.count { it.met }
                                        label(
                                            "[white]下一级目标：[gold]信任 $nextTrustName [gray]（已达成 $metCount/${conds.size} 项条件）",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padBottom(6f) },
                                        )
                                        row()
                                        table(cell = { growX(); padBottom(6f) }) {
                                            label("[$tierColor]达标进度[]", align = "left", cell = { width(labelW); align("left"); padRight(6f) })
                                            progressBar(
                                                ratio = if (conds.isEmpty()) 1f else metCount.toFloat() / conds.size.toFloat(),
                                                text = "$metCount / ${conds.size} 项",
                                                barWidth = barW,
                                                height = 22f,
                                                barColor = tierColor,
                                            )
                                        }
                                    }
                                    row()
                                    conds.forEach { cond ->
                                        val mark = if (cond.met) "[green]✓" else "[yellow]✗"
                                        val detailColor = if (cond.met) "[lightgray]" else "[gold]"
                                        label(
                                            "$mark [white]${cond.label}  $detailColor(${cond.detail})",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padTop(2f) },
                                        )
                                        row()
                                    }
                                }

                                val rep = cur.stats.reputation
                                val rec = cur.stats.recognition
                                label(
                                    "[gray]详情：当前MDC $currentMdc · 收到赞 ${rep.receivedLikes} / 送赞 ${rep.givenLikes} · 总踩 ${rep.receivedDislikes} (有效 ${cur.effectiveDislikes}) · 被认可 ${rec.received} / 送认可 ${rec.given}",
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); padTop(6f) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

command("seniority", "查看资历与信任等级进度") {
    aliases = listOf("资历", "playtime", "在线时长")
    usage = "[status|玩家id/3位id]|check [玩家]|set <玩家> <0|1|2|3|4>|lock <玩家> [on|off|toggle]|settime <玩家> <小时>|addtime <玩家> <小时>"
    body {
        val sub = arg.getOrNull(0)?.lowercase()
        when (sub) {
            null -> {
                val p = player ?: returnReply("[red]控制台请指定玩家：/seniority <uid>".with())
                openSeniorityAndTrustMenu(p)
            }
            "status", "状态" -> {
                val p = player ?: returnReply("[red]控制台请指定玩家：/seniority <uid>".with())
                val uid = PlayerData[p].id
                val text = withContext(Dispatchers.IO) { seniorityStatusText(uid, p.name, p) }
                reply(text.with())
            }
            "check", "查询" -> {
                val target = arg.getOrNull(1)?.let(::resolveSeniorityTarget) ?: run {
                    val p = player ?: return@run null
                    SeniorityTarget(PlayerData[p].id, p.name, p)
                } ?: replyUsage()
                checkSeniorityLevelAsync(target.uid)
                val text = withContext(Dispatchers.IO) { seniorityStatusText(target.uid, target.name, target.player) }
                reply(text.with())
            }
            "set", "设置" -> {
                if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以设置资历等级".with())
                val target = resolveSeniorityTarget(arg.getOrNull(1) ?: replyUsage())
                val level = normalizeSeniorityLevelCode(arg.getOrNull(2) ?: replyUsage()) ?: replyUsage()
                val (oldLevel, newLevel) = withContext(Dispatchers.IO) {
                    val old = getSeniorityLevelCode(target.uid, target.player)
                    setManualSeniorityLevel(target.uid, level)
                    old to getSeniorityLevelCode(target.uid, target.player)
                }
                emitSeniorityLevelChanged(target.uid, oldLevel, newLevel)
                reply("[green]已设置并锁定 [white]{name}[green] 的资历等级：[yellow]{old}[green] -> [yellow]{new}[gray]；如需恢复自动资历请用 /lockseniority {uid} off".with("name" to target.name, "uid" to target.uid, "old" to oldLevel, "new" to newLevel))
            }
            "lock", "锁定", "unlock", "解锁" -> {
                if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以锁定资历等级".with())
                val target = resolveSeniorityTarget(arg.getOrNull(1) ?: replyUsage())
                val lockOp = arg.getOrNull(2)?.lowercase() ?: if (sub == "unlock" || sub == "解锁") "off" else "toggle"
                val (locked, currentLevel) = withContext(Dispatchers.IO) {
                    val res = when (lockOp) {
                        "toggle", "切换" -> toggleSeniorityLevelLocked(target.uid)
                        "on", "true", "1", "lock", "locked", "开", "开启", "锁定" -> setSeniorityLevelLocked(target.uid, true)
                        "off", "false", "0", "unlock", "unlocked", "关", "关闭", "解锁" -> setSeniorityLevelLocked(target.uid, false)
                        else -> null
                    }
                    res to getSeniorityLevelCode(target.uid, target.player)
                }
                if (locked == null) replyUsage()
                reply(
                    (if (locked) "[green]已锁定 [white]{name}[green] 的资历等级：[yellow]{level}[green]，自动晋升将不再调整此玩家资历"
                    else "[green]已解除 [white]{name}[green] 的资历等级锁定，稍后会按在线时长与累计MDC重新检测")
                        .with("name" to target.name, "level" to currentLevel)
                )
            }
            "settime", "setplaytime", "设置时长" -> {
                if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以设置在线时长".with())
                val target = resolveSeniorityTarget(arg.getOrNull(1) ?: replyUsage())
                val hours = arg.getOrNull(2)?.toDoubleOrNull() ?: returnReply("[red]请输入小时数，例如 1 或 1.5".with())
                val millis = withContext(Dispatchers.IO) { setPlayHours(target.uid, hours) }
                reply("[green]已设置 [white]{name}[green] 的累计在线时长为 [yellow]{hours}".with("name" to target.name, "hours" to formatPlayHours(millis)))
            }
            "addtime", "addplaytime", "增加时长" -> {
                if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以增加在线时长".with())
                val target = resolveSeniorityTarget(arg.getOrNull(1) ?: replyUsage())
                val hours = arg.getOrNull(2)?.toDoubleOrNull() ?: returnReply("[red]请输入小时数，例如 1 或 1.5".with())
                val millis = withContext(Dispatchers.IO) { addPlayHours(target.uid, hours) }
                reply("[green]已增加 [white]{name}[green] 的累计在线时长，当前 [yellow]{hours}".with("name" to target.name, "hours" to formatPlayHours(millis)))
            }
            else -> {
                val target = resolveSeniorityTarget(arg[0])
                val text = withContext(Dispatchers.IO) { seniorityStatusText(target.uid, target.name, target.player) }
                reply(text.with())
            }
        }
    }
}

command("setseniority", "管理指令：设置并锁定玩家资历等级") {
    usage = "<uuid/3位id> <0|1|2|3|4>"
    aliases = listOf("设置资历", "调整资历", "setplaylevel")
    permission = "wayzer.admin.seniority"
    body {
        if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以设置资历等级".with())
        if (arg.size < 2) replyUsage()
        val target = resolveSeniorityTarget(arg[0])
        val level = normalizeSeniorityLevelCode(arg[1]) ?: replyUsage()
        val (oldLevel, newLevel) = withContext(Dispatchers.IO) {
            val old = getSeniorityLevelCode(target.uid, target.player)
            setManualSeniorityLevel(target.uid, level)
            old to getSeniorityLevelCode(target.uid, target.player)
        }
        emitSeniorityLevelChanged(target.uid, oldLevel, newLevel)
        reply("[green]已设置并锁定 [white]{name}[green] 的资历等级：[yellow]{old}[green] -> [yellow]{new}[gray]；如需恢复自动资历请用 /lockseniority {uid} off".with("name" to target.name, "uid" to target.uid, "old" to oldLevel, "new" to newLevel))
    }
}

command("lockseniority", "管理指令：锁定/解除玩家资历等级自动调整") {
    usage = "<uuid/3位id> [on|off|toggle]"
    aliases = listOf("senioritylock", "资历锁", "锁资历")
    permission = "wayzer.admin.seniority"
    body {
        if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以锁定资历等级".with())
        if (arg.isEmpty()) replyUsage()
        val target = resolveSeniorityTarget(arg[0])
        val (locked, currentLevel) = withContext(Dispatchers.IO) {
            val res = when (arg.getOrNull(1)?.lowercase()) {
                null, "toggle", "切换" -> toggleSeniorityLevelLocked(target.uid)
                "on", "true", "1", "lock", "locked", "开", "开启", "锁定" -> setSeniorityLevelLocked(target.uid, true)
                "off", "false", "0", "unlock", "unlocked", "关", "关闭", "解锁" -> setSeniorityLevelLocked(target.uid, false)
                else -> null
            }
            res to getSeniorityLevelCode(target.uid, target.player)
        }
        if (locked == null) replyUsage()
        reply(
            (if (locked) "[green]已锁定 [white]{name}[green] 的资历等级：[yellow]{level}[green]，自动晋升将不再调整此玩家资历"
            else "[green]已解除 [white]{name}[green] 的资历等级锁定，稍后会按在线时长与累计MDC重新检测")
                .with("name" to target.name, "level" to currentLevel)
        )
    }
}

command("setplaytime", "管理指令：设置玩家累计在线时长(小时)") {
    usage = "<uuid/3位id> <小时>"
    aliases = listOf("设置在线时长")
    permission = "wayzer.admin.seniority"
    body {
        if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以设置在线时长".with())
        if (arg.size < 2) replyUsage()
        val target = resolveSeniorityTarget(arg[0])
        val hours = arg[1].toDoubleOrNull() ?: returnReply("[red]请输入小时数，例如 1 或 1.5".with())
        val millis = withContext(Dispatchers.IO) { setPlayHours(target.uid, hours) }
        reply("[green]已设置 [white]{name}[green] 的累计在线时长为 [yellow]{hours}".with("name" to target.name, "hours" to formatPlayHours(millis)))
    }
}

command("addplaytime", "管理指令：增加玩家累计在线时长(小时)") {
    usage = "<uuid/3位id> <小时>"
    aliases = listOf("增加在线时长")
    permission = "wayzer.admin.seniority"
    body {
        if (!canManageSeniority(player)) returnReply("[red]权限不足：只有4级用户或admin可以增加在线时长".with())
        if (arg.size < 2) replyUsage()
        val target = resolveSeniorityTarget(arg[0])
        val hours = arg[1].toDoubleOrNull() ?: returnReply("[red]请输入小时数，例如 1 或 1.5".with())
        val millis = withContext(Dispatchers.IO) { addPlayHours(target.uid, hours) }
        reply("[green]已增加 [white]{name}[green] 的累计在线时长，当前 [yellow]{hours}".with("name" to target.name, "hours" to formatPlayHours(millis)))
    }
}

PermissionApi.registerDefault("wayzer.admin.seniority", group = "@admin")

registerVarForType<Player>().apply {
    registerChild("seniorityLevel", "MDT资历等级") { getSeniorityLevelCode(it) }
    registerChild("seniorityLevelName", "MDT资历等级名称") { seniorityLevelName(getSeniorityLevelCode(it)) }
    registerChild("playHours", "累计在线小时") { formatPlayHours(PlayerData[it].id) }
}
