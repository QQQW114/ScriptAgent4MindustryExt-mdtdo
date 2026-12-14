@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/menu", "帖子菜单")
@file:Depends("coreMindustry/utilTextInput", "帖子文本输入")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("wayzer/ext/playerReputation", "玩家赞踩")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能设置")

package wayzer.user

import arc.util.Scaling
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import coreMindustry.lib.searchBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wayzer.lib.ForumPostCreatedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.MdtTextFormat
import wayzer.lib.PlayerData
import wayzer.lib.ServerFeatureSettings
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

name = "MDT帖子系统"

private val trustLevel = contextScript<TrustLevel>()
private val textInput = contextScript<coreMindustry.UtilTextInput>()
private val reputation = contextScript<wayzer.ext.PlayerReputation>()

private data class ForumSectionSeed(
    val code: String,
    val name: String,
    val description: String,
    val sortOrder: Int,
)

private data class ForumLevelRequirement(
    val code: String,
    val levelCode: String,
)

private val defaultForumSections = listOf(
    ForumSectionSeed("all", "全部分区", "显示全部的帖子", 0),
    ForumSectionSeed("mdt", "MDT分区", "mindustry游戏有关的分区", 10),
    ForumSectionSeed("other", "其他分区", "其他未分类内容", 20),
    ForumSectionSeed("chat", "搞七捻三", "闲聊吹水的板块。不得讨论政治、色情等违规内容。", 30),
    ForumSectionSeed("feedback", "运营反馈", "此处可为服务器提供建议，指出bug等", 40),
    ForumSectionSeed("level1", "1级分区", "1级及以上玩家可查看/发帖", 50),
    ForumSectionSeed("level2", "2级分区", "2级及以上玩家可查看/发帖", 60),
    ForumSectionSeed("level3", "3级分区", "3级及以上玩家可查看/发帖", 70),
    ForumSectionSeed("level3plus", "3+级分区", "3+级及以上玩家可查看/发帖", 80),
)

private val forumLevelRequirements = listOf(
    ForumLevelRequirement("level1", "1"),
    ForumLevelRequirement("level2", "2"),
    ForumLevelRequirement("level3", "3"),
    ForumLevelRequirement("level3plus", "3+"),
).associateBy { it.code }

private val FORUM_SECTION_LIST_PAGE_SIZE = 6
private val FORUM_LIST_PAGE_SIZE = 6
private val FORUM_TRASH_PAGE_SIZE = 5
private val FORUM_COMMENT_PAGE_SIZE = 5
// 双断点 responsiveListColumn 会复制两份节点文本，按 UTF-8 字节上限切分正文与评论，确保远低于 32,768B 客户端解压上限
private val FORUM_BODY_PAGE_CHARS = 800
private val FORUM_BODY_PAGE_BYTES = 2_200
private val FORUM_COMMENT_PAGE_BYTES = 4_000
private val FORUM_COMMENT_CARD_OVERHEAD_BYTES = 380
private val FORUM_SINGLE_COMMENT_MAX_BYTES = 3_200
private val FORUM_MAX_SECTION_CODE_LENGTH = 32
private val FORUM_MAX_SECTION_NAME_LENGTH = 32
private val FORUM_MAX_SECTION_DESCRIPTION_LENGTH = 160
private val FORUM_MAX_TITLE_LENGTH = 48
private val FORUM_MAX_BODY_LENGTH = 2000
private val FORUM_MAX_COMMENT_LENGTH = 500
private val FORUM_DAILY_POST_LIMIT = 3
private val FORUM_MAX_NORMAL_POSTS = 500
private val FORUM_CLEANUP_MIN_AGE_DAYS = 30L
private val FORUM_MENU_TIMEOUT_MILLIS = 30 * 60_000
private val FORUM_INPUT_TIMEOUT_MILLIS = 30 * 60_000
private val FORUM_CLEANUP_DATE_KEY = "forum.cleanup.lastDate"
private val FORUM_POST_HISTORY_KEY = "forum.postChangeHistory"
private val FORUM_POST_HISTORY_LIMIT = 10
private val FORUM_DELETE_META_PREFIX = "forum.deleted."
private val FORUM_DELETE_DAILY_LIMIT = 5
private val FORUM_DELETE_SHORT_LIMIT = 2
private val FORUM_DELETE_SHORT_WINDOW_MILLIS = 10 * 60_000L
private val FORUM_CACHE_TTL_MILLIS = 30_000L
private val FORUM_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())
private val FORUM_SECTION_CODE_REGEX = Regex("[a-z0-9_-]+")
private val FORUM_COL_DESKTOP = 780f
private val FORUM_COL_COMPACT = 420f
private val FORUM_COL_BP = 820

private val FORUM_DISABLED_MESSAGE = "帖子系统已被关闭，请联系管理员"

private fun forumEnabled(): Boolean = ServerFeatureSettings.getOrNull()?.forumEnabled() ?: true
private fun socialActionsEnabled(): Boolean = ServerFeatureSettings.getOrNull()?.socialActionsEnabled() ?: true
private fun ensureForumEnabled(player: Player): Boolean {
    if (forumEnabled()) return true
    player.sendMessage(FORUM_DISABLED_MESSAGE)
    return false
}

private suspend fun <T> db(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private data class ForumPostCardItem(
    val post: MdtStorage.ForumPostRecord,
    val sectionName: String,
    val locked: Boolean,
    val protected: Boolean,
)

private data class ForumBoardSnapshot(
    val section: MdtStorage.ForumSectionRecord,
    val items: List<ForumPostCardItem>,
    val total: Int,
    val page: Int,
    val totalPages: Int,
)

private data class RenderedForumComment(
    val comment: MdtStorage.ForumCommentRecord,
    val preview: String,
    val fullRendered: String,
    val truncated: Boolean,
)

private data class ForumCommentViewSnapshot(
    val items: List<RenderedForumComment>,
    val total: Int,
    val page: Int,
    val totalPages: Int,
)

private data class ForumTimedCache<T>(
    val value: T,
    val loadedAt: Long,
)

private data class ForumPostListCacheValue(
    val items: List<ForumPostCardItem>,
    val total: Int,
)

private data class ForumPostCacheValue(
    val post: MdtStorage.ForumPostRecord?,
)

private data class ForumPostChangeRecord(
    val timeMillis: Long,
    val actorName: String,
    val action: String,
    val postId: Int,
    val title: String,
)

private data class ForumDeletedMeta(
    val by: String,
    val reason: String,
    val at: String,
)

private data class TrashModalOutcome(
    val changed: Boolean = false,
    val openPostId: Int? = null,
    val openSectionCode: String = "all",
    val openBoard: Boolean = false,
)

private data class SectionManageOutcome(
    val changed: Boolean = false,
    val openSectionCode: String? = null,
    val openBoard: Boolean = false,
)

private data class PostManageOutcome(
    val mutated: Boolean = false,
    val editRequested: Boolean = false,
    val deleted: Boolean = false,
)

private val forumSectionsCache: Cache<Boolean, List<MdtStorage.ForumSectionRecord>> = CacheBuilder.newBuilder()
    .maximumSize(8)
    .expireAfterWrite(FORUM_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
@Volatile private var forumStatsCache: ForumTimedCache<MdtStorage.ForumStats>? = null
private val forumPostListCache: Cache<String, ForumPostListCacheValue> = CacheBuilder.newBuilder()
    .maximumSize(256)
    .expireAfterWrite(FORUM_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
private val forumAllPostsCache: Cache<String, List<MdtStorage.ForumPostRecord>> = CacheBuilder.newBuilder()
    .maximumSize(32)
    .expireAfterWrite(FORUM_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
private val forumPostCache: Cache<Int, ForumPostCacheValue> = CacheBuilder.newBuilder()
    .maximumSize(256)
    .expireAfterWrite(FORUM_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
private val forumCommentPageCache: Cache<String, MdtStorage.ForumCommentPage> = CacheBuilder.newBuilder()
    .maximumSize(256)
    .expireAfterWrite(FORUM_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
@Volatile private var lockedForumPostIdsCache: ForumTimedCache<Set<Int>>? = null
@Volatile private var protectedForumPostIdsCache: ForumTimedCache<Set<Int>>? = null
@Volatile private var forumPostHistoryCache: ForumTimedCache<List<ForumPostChangeRecord>>? = null

private fun <T> forumCacheValue(entry: ForumTimedCache<T>?): T? {
    if (entry == null) return null
    return if (System.currentTimeMillis() - entry.loadedAt <= FORUM_CACHE_TTL_MILLIS) entry.value else null
}

private fun clearForumCache() {
    forumSectionsCache.invalidateAll()
    forumStatsCache = null
    forumPostListCache.invalidateAll()
    forumAllPostsCache.invalidateAll()
    forumPostCache.invalidateAll()
    forumCommentPageCache.invalidateAll()
    lockedForumPostIdsCache = null
    protectedForumPostIdsCache = null
    forumPostHistoryCache = null
}

private fun playerUid(player: Player): String = PlayerData[player].id

private fun requiredLevelForSection(sectionCode: String): String? =
    forumLevelRequirements[sectionCode.lowercase()]?.levelCode

private fun canViewForumSection(player: Player, sectionCode: String): Boolean {
    val required = requiredLevelForSection(sectionCode) ?: return true
    return with(trustLevel) { hasTrustLevel(player, required) }
}

private fun deniedSectionMessage(sectionCode: String): String {
    val required = requiredLevelForSection(sectionCode) ?: return "[red]等级不足，无法查看该分区。"
    return "[red]等级不足，无法查看该分区：需要 [yellow]$required 级[red] 或更高等级。"
}

private fun hiddenForumSectionCodes(player: Player): Set<String> =
    forumLevelRequirements.keys.filterNot { canViewForumSection(player, it) }.toSet()

private fun canUseForum(player: Player): Boolean =
    with(trustLevel) { hasTrustLevel(player, "1") }

private fun canManageForum(player: Player): Boolean =
    with(trustLevel) { hasTrustLevel(player, "3+") }

private fun canAdminForum(player: Player): Boolean =
    with(trustLevel) { isSeniorAdminOrHigher(player) }

private fun canEditForumPost(player: Player, post: MdtStorage.ForumPostRecord, isProtected: Boolean = false): Boolean =
    (!isProtected || canAdminForum(player)) && (canManageForum(player) || playerUid(player) == post.authorUid)

private fun safeSettingSuffix(text: String): String =
    java.lang.Integer.toUnsignedString(text.hashCode(), 36)

private fun forumDeleteLimitKey(player: Player, scope: String): String =
    "forum.delete.$scope.${safeSettingSuffix(playerUid(player))}"

private fun canDeleteForumNow(player: Player): String? {
    if (canAdminForum(player)) return null
    val dailyKey = forumDeleteLimitKey(player, "daily.${LocalDate.now()}")
    val bucket = System.currentTimeMillis() / FORUM_DELETE_SHORT_WINDOW_MILLIS
    val shortKey = forumDeleteLimitKey(player, "short.$bucket")
    val daily = MdtStorage.getExpirableKv(dailyKey)?.toIntOrNull() ?: 0
    val short = MdtStorage.getExpirableKv(shortKey)?.toIntOrNull() ?: 0
    return when {
        daily >= FORUM_DELETE_DAILY_LIMIT -> "[red]今日删除帖子次数已达上限：$FORUM_DELETE_DAILY_LIMIT。请联系4级/admin处理。"
        short >= FORUM_DELETE_SHORT_LIMIT -> "[red]短时间删除帖子过多，请稍后再试或联系4级/admin处理。"
        else -> null
    }
}

private fun recordForumDelete(player: Player) {
    if (canAdminForum(player)) return
    val dailyKey = forumDeleteLimitKey(player, "daily.${LocalDate.now()}")
    val bucket = System.currentTimeMillis() / FORUM_DELETE_SHORT_WINDOW_MILLIS
    val shortKey = forumDeleteLimitKey(player, "short.$bucket")
    val now = Instant.now()
    MdtStorage.incrementExpirableIntCounter(dailyKey, now.plus(2, ChronoUnit.DAYS))
    MdtStorage.incrementExpirableIntCounter(shortKey, now.plus(2, ChronoUnit.HOURS))
}

private fun compactLine(text: String, limit: Int = 24): String =
    MdtTextFormat.plainPreview(text, limit)

private fun codePointUtf8Bytes(cp: Int): Int = when {
    cp <= 0x7F -> 1
    cp <= 0x7FF -> 2
    cp <= 0xFFFF -> 3
    else -> 4
}

private fun utf8ByteLength(text: String): Int {
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        bytes += codePointUtf8Bytes(cp)
        i += Character.charCount(cp)
    }
    return bytes
}

private fun findSafeSplitIndex(text: String, endIndex: Int): Int {
    val openIdx = text.lastIndexOf('[', (endIndex - 1).coerceAtLeast(0))
    if (openIdx > 0 && endIndex - openIdx <= 16) {
        val closeIdx = text.indexOf(']', openIdx + 1)
        if (closeIdx == -1 || closeIdx >= endIndex) {
            return openIdx
        }
    }
    return endIndex
}

private fun chunkStringSafely(line: String, maxChars: Int, maxBytes: Int): List<String> {
    if (line.isEmpty()) return listOf("")
    val chunks = mutableListOf<String>()
    var start = 0
    while (start < line.length) {
        var i = start
        var chars = 0
        var bytes = 0
        while (i < line.length) {
            val cp = Character.codePointAt(line, i)
            val charLen = Character.charCount(cp)
            val byteLen = codePointUtf8Bytes(cp)
            if (chars > 0 && (chars + charLen > maxChars || bytes + byteLen > maxBytes)) break
            i += charLen
            chars += charLen
            bytes += byteLen
        }
        val splitAt = if (i < line.length) {
            val adjusted = findSafeSplitIndex(line.substring(start, i), i - start)
            if (adjusted > 0) start + adjusted else i
        } else {
            i
        }
        chunks += line.substring(start, splitAt)
        start = splitAt
    }
    return chunks
}

private fun truncateUtf8Safely(text: String, maxBytes: Int): String {
    if (utf8ByteLength(text) <= maxBytes) return text
    var i = 0
    var bytes = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        val charLen = Character.charCount(cp)
        val byteLen = codePointUtf8Bytes(cp)
        if (bytes + byteLen > maxBytes) break
        i += charLen
        bytes += byteLen
    }
    val safeEnd = findSafeSplitIndex(text, i).coerceAtLeast(1.coerceAtMost(text.length))
    return text.substring(0, safeEnd).trimEnd()
}

private fun sanitizeForumHistoryField(text: String, limit: Int = 80): String =
    text.replace('\n', ' ')
        .replace('\r', ' ')
        .replace('|', ' ')
        .trim()
        .take(limit)
        .ifBlank { "未知" }

private fun readForumPostHistory(): List<ForumPostChangeRecord> =
    MdtStorage.getSetting(FORUM_POST_HISTORY_KEY)
        .orEmpty()
        .lineSequence()
        .mapNotNull { line ->
            val parts = line.split('|', limit = 5)
            if (parts.size != 5) return@mapNotNull null
            val timeMillis = parts[0].toLongOrNull() ?: return@mapNotNull null
            val postId = parts[3].toIntOrNull() ?: return@mapNotNull null
            ForumPostChangeRecord(
                timeMillis = timeMillis,
                actorName = parts[1],
                action = parts[2],
                postId = postId,
                title = parts[4],
            )
        }
        .take(FORUM_POST_HISTORY_LIMIT)
        .toList()

private fun readForumPostHistoryCached(): List<ForumPostChangeRecord> {
    forumCacheValue(forumPostHistoryCache)?.let { return it }
    val records = readForumPostHistory()
    forumPostHistoryCache = ForumTimedCache(records, System.currentTimeMillis())
    return records
}

private fun saveForumPostHistory(records: List<ForumPostChangeRecord>) {
    val text = records.take(FORUM_POST_HISTORY_LIMIT).joinToString("\n") {
        "${it.timeMillis}|${sanitizeForumHistoryField(it.actorName)}|${sanitizeForumHistoryField(it.action, 16)}|${it.postId}|${sanitizeForumHistoryField(it.title, 48)}"
    }
    MdtStorage.setSetting(FORUM_POST_HISTORY_KEY, text)
    forumPostHistoryCache = null
}

private fun appendForumPostHistory(actorName: String, actionName: String, postId: Int, postTitle: String) {
    val record = ForumPostChangeRecord(
        timeMillis = System.currentTimeMillis(),
        actorName = sanitizeForumHistoryField(actorName, 32),
        action = sanitizeForumHistoryField(actionName, 16),
        postId = postId,
        title = sanitizeForumHistoryField(postTitle, 48),
    )
    saveForumPostHistory(listOf(record) + readForumPostHistory())
}

private fun forumDeletedMetaKey(postId: Int, field: String): String = "$FORUM_DELETE_META_PREFIX$postId.$field"

private fun saveForumDeletedMeta(postId: Int, actorName: String, reason: String) {
    MdtStorage.setSetting(forumDeletedMetaKey(postId, "by"), sanitizeForumHistoryField(actorName, 48))
    MdtStorage.setSetting(forumDeletedMetaKey(postId, "reason"), sanitizeForumHistoryField(reason, 160))
    MdtStorage.setSetting(forumDeletedMetaKey(postId, "at"), System.currentTimeMillis().toString())
}

private fun clearForumDeletedMeta(postId: Int) {
    MdtStorage.setSetting(forumDeletedMetaKey(postId, "by"), null)
    MdtStorage.setSetting(forumDeletedMetaKey(postId, "reason"), null)
    MdtStorage.setSetting(forumDeletedMetaKey(postId, "at"), null)
}

private fun loadForumDeletedMetaBatch(postIds: List<Int>): Map<Int, ForumDeletedMeta> {
    if (postIds.isEmpty()) return emptyMap()
    val keys = postIds.flatMap { id ->
        listOf(
            forumDeletedMetaKey(id, "by"),
            forumDeletedMetaKey(id, "reason"),
            forumDeletedMetaKey(id, "at"),
        )
    }
    val settings = MdtStorage.getSettings(keys)
    return postIds.associateWith { id ->
        val by = settings[forumDeletedMetaKey(id, "by")] ?: "未知"
        val reason = settings[forumDeletedMetaKey(id, "reason")] ?: "未填写"
        val at = settings[forumDeletedMetaKey(id, "at")]?.toLongOrNull()
            ?.let { FORUM_TIME_FORMATTER.format(Instant.ofEpochMilli(it)) }
            ?: "未知时间"
        ForumDeletedMeta(by = by, reason = reason, at = at)
    }
}

private fun forumDeletedMeta(postId: Int): ForumDeletedMeta =
    loadForumDeletedMetaBatch(listOf(postId))[postId] ?: ForumDeletedMeta("未知", "未填写", "未知时间")

private fun normalizeSectionCode(input: String): String? {
    val code = input.trim().lowercase()
    if (code.isEmpty() || code.length > FORUM_MAX_SECTION_CODE_LENGTH) return null
    if (!FORUM_SECTION_CODE_REGEX.matches(code)) return null
    return code
}

private fun ensureDefaultForumSections(): Boolean {
    return runCatching {
        var changed = false
        defaultForumSections.forEach { section ->
            if (MdtStorage.getForumSection(section.code) == null) {
                MdtStorage.upsertForumSection(section.code, section.name, section.description, section.sortOrder, true)
                changed = true
            }
        }
        if (changed) clearForumCache()
        true
    }.getOrElse {
        logger.warning("[MDT帖子系统] 初始化默认分区失败，可能是数据库表尚未完成创建：${it.message}")
        false
    }
}

private fun forumSections(): List<MdtStorage.ForumSectionRecord> {
    if (!ensureDefaultForumSections()) {
        return defaultForumSections.map {
            MdtStorage.ForumSectionRecord(it.code, it.name, it.description, it.sortOrder, true)
        }
    }
    return MdtStorage.listForumSections()
}

private fun forumSectionsCached(includeDisabled: Boolean = false): List<MdtStorage.ForumSectionRecord> {
    forumSectionsCache.getIfPresent(includeDisabled)?.let { return it }
    val sections = if (includeDisabled) {
        if (!ensureDefaultForumSections()) {
            defaultForumSections.map {
                MdtStorage.ForumSectionRecord(it.code, it.name, it.description, it.sortOrder, true)
            }
        } else {
            MdtStorage.listForumSections(includeDisabled = true)
        }
    } else {
        forumSections()
    }
    forumSectionsCache.put(includeDisabled, sections)
    return sections
}

private fun forumSectionOrDefault(code: String): MdtStorage.ForumSectionRecord =
    MdtStorage.getForumSection(code) ?: MdtStorage.ForumSectionRecord(
        code = code,
        name = code,
        description = "",
        sortOrder = 999,
        enabled = true,
    )

private fun forumSectionOrDefaultCached(code: String): MdtStorage.ForumSectionRecord =
    forumSectionsCached(includeDisabled = true).firstOrNull { it.code == code } ?: forumSectionOrDefault(code)

private fun forumSectionCachedOrNull(code: String): MdtStorage.ForumSectionRecord? =
    forumSectionsCached(includeDisabled = true).firstOrNull { it.code == code }
        ?: runCatching { MdtStorage.getForumSection(code) }.getOrNull()

private fun forumStatsCached(): MdtStorage.ForumStats {
    forumCacheValue(forumStatsCache)?.let { return it }
    val stats = MdtStorage.getForumStats()
    forumStatsCache = ForumTimedCache(stats, System.currentTimeMillis())
    return stats
}

private fun lockedForumPostIdsCached(): Set<Int> {
    forumCacheValue(lockedForumPostIdsCache)?.let { return it }
    val ids = MdtStorage.lockedForumPostIds()
    lockedForumPostIdsCache = ForumTimedCache(ids, System.currentTimeMillis())
    return ids
}

private fun protectedForumPostIdsCached(): Set<Int> {
    forumCacheValue(protectedForumPostIdsCache)?.let { return it }
    val ids = MdtStorage.protectedForumPostIds()
    protectedForumPostIdsCache = ForumTimedCache(ids, System.currentTimeMillis())
    return ids
}

private fun splitBody(
    body: String,
    maxChars: Int = FORUM_BODY_PAGE_CHARS,
    maxBytes: Int = FORUM_BODY_PAGE_BYTES,
): List<String> {
    val pages = mutableListOf<String>()
    val current = StringBuilder()
    var currentBytes = 0
    fun flush() {
        val text = current.toString().trimEnd()
        if (text.isNotBlank()) pages += text
        current.clear()
        currentBytes = 0
    }
    body.lines().forEach { line ->
        val lineBytes = utf8ByteLength(line)
        if (line.length > maxChars || lineBytes > maxBytes) {
            if (current.isNotEmpty()) flush()
            chunkStringSafely(line, maxChars, maxBytes).forEach { chunk ->
                if (chunk.isNotBlank()) pages += chunk
            }
            return@forEach
        }
        val extra = if (current.isEmpty()) 0 else 1
        if (current.isNotEmpty() && (current.length + extra + line.length > maxChars || currentBytes + extra + lineBytes > maxBytes)) {
            flush()
        }
        if (current.isNotEmpty()) {
            current.append('\n')
            currentBytes += 1
        }
        current.append(line)
        currentBytes += lineBytes
    }
    flush()
    return pages.ifEmpty { listOf("[gray]暂无内容") }
}

private suspend fun askForumText(
    player: Player,
    promptTitle: String,
    message: String,
    default: String = "",
    limit: Int,
): String? {
    val timeoutMillis = FORUM_INPUT_TIMEOUT_MILLIS
    return with(textInput) {
        textInput(player, promptTitle, message, default = default, lengthLimit = limit, timeoutMillis = timeoutMillis)
    }?.trim()?.takeIf { it.isNotEmpty() }
}

private fun cleanupForumPostsIfNeeded(force: Boolean = false) {
    val today = LocalDate.now().toString()
    runCatching {
        if (!force && MdtStorage.getExpirableKv(FORUM_CLEANUP_DATE_KEY) == today) return
        val cutoff = Instant.now().minus(Duration.ofDays(FORUM_CLEANUP_MIN_AGE_DAYS))
        val removed = MdtStorage.pruneForumPosts(FORUM_MAX_NORMAL_POSTS, cutoff)
        MdtStorage.setExpirableKv(FORUM_CLEANUP_DATE_KEY, today, Instant.now().plus(2, ChronoUnit.DAYS))
        if (removed > 0) {
            clearForumCache()
            logger.info("[MDT帖子系统] 自动清理旧帖 $removed 条")
        }
    }.onFailure {
        logger.warning("[MDT帖子系统] 自动清理旧帖失败，可能是数据库表尚未完成创建：${it.message}")
    }
}

private fun toCardItems(posts: List<MdtStorage.ForumPostRecord>): List<ForumPostCardItem> {
    if (posts.isEmpty()) return emptyList()
    val sectionMap = forumSectionsCached(includeDisabled = true).associateBy { it.code }
    val lockedIds = lockedForumPostIdsCached()
    val protectedIds = protectedForumPostIdsCached()
    return posts.map { post ->
        val secName = sectionMap[post.sectionCode]?.name ?: post.sectionCode
        ForumPostCardItem(
            post = post,
            sectionName = secName,
            locked = post.id in lockedIds,
            protected = post.id in protectedIds,
        )
    }
}

private fun forumPostListPageCached(
    sectionCode: String,
    offset: Int,
    limit: Int,
    hiddenSections: Set<String>,
): ForumPostListCacheValue {
    val hiddenKey = hiddenSections.toList().sorted().joinToString(",")
    val key = "${sectionCode.lowercase()}:${offset.coerceAtLeast(0)}:${limit.coerceAtLeast(0)}:$hiddenKey"
    forumPostListCache.getIfPresent(key)?.let { return it }
    val postPage = MdtStorage.listForumPostsPaged(sectionCode, offset, limit, hiddenSections)
    val value = ForumPostListCacheValue(toCardItems(postPage.items), postPage.total)
    forumPostListCache.put(key, value)
    return value
}

private fun forumAllPostsCached(sectionCode: String): List<MdtStorage.ForumPostRecord> {
    val key = sectionCode.lowercase()
    forumAllPostsCache.getIfPresent(key)?.let { return it }
    val list = MdtStorage.listForumPosts(sectionCode)
    forumAllPostsCache.put(key, list)
    return list
}

private fun forumPostSearchPage(
    sectionCode: String,
    query: String,
    offset: Int,
    limit: Int,
    hiddenSections: Set<String>,
): ForumPostListCacheValue {
    val needle = query.trim().lowercase()
    val idNeedle = needle.removePrefix("#").toIntOrNull()
    val sectionMap = forumSectionsCached(includeDisabled = true).associateBy { it.code }
    val isAll = sectionCode.equals("all", ignoreCase = true)
    val matched = forumAllPostsCached(sectionCode).filter { post ->
        if (isAll && post.sectionCode in hiddenSections) return@filter false
        if (idNeedle != null && post.id == idNeedle) return@filter true
        val plainTitle = MenuV4Theme.stripColorMarkup(post.title).lowercase()
        val plainAuthor = MenuV4Theme.stripColorMarkup(post.authorName).lowercase()
        val secName = sectionMap[post.sectionCode]?.name?.lowercase().orEmpty()
        needle in plainTitle ||
            needle in post.title.lowercase() ||
            needle in plainAuthor ||
            needle in post.authorName.lowercase() ||
            needle in post.body.lowercase() ||
            (isAll && needle in secName)
    }
    val slice = matched.drop(offset.coerceAtLeast(0)).take(limit.coerceAtLeast(0))
    return ForumPostListCacheValue(toCardItems(slice), matched.size)
}

private fun loadForumBoardSnapshotSync(
    sectionCode: String,
    requestedPage: Int,
    query: String,
    hiddenSections: Set<String>,
): ForumBoardSnapshot {
    val section = forumSectionOrDefaultCached(sectionCode)
    val trimmedQuery = query.trim()
    fun fetchAt(pageNum: Int): ForumPostListCacheValue {
        val offset = (pageNum - 1).coerceAtLeast(0) * FORUM_LIST_PAGE_SIZE
        return if (trimmedQuery.isEmpty()) {
            forumPostListPageCached(section.code, offset, FORUM_LIST_PAGE_SIZE, hiddenSections)
        } else {
            forumPostSearchPage(section.code, trimmedQuery, offset, FORUM_LIST_PAGE_SIZE, hiddenSections)
        }
    }
    val initialPage = requestedPage.coerceAtLeast(1)
    var pageData = fetchAt(initialPage)
    val totalPages = maxOf(1, (pageData.total + FORUM_LIST_PAGE_SIZE - 1) / FORUM_LIST_PAGE_SIZE)
    val safePage = initialPage.coerceIn(1, totalPages)
    if (safePage != initialPage) {
        pageData = fetchAt(safePage)
    }
    return ForumBoardSnapshot(
        section = section,
        items = pageData.items,
        total = pageData.total,
        page = safePage,
        totalPages = totalPages,
    )
}

private fun forumPostCached(postId: Int): MdtStorage.ForumPostRecord? {
    forumPostCache.getIfPresent(postId)?.let { return it.post }
    val post = MdtStorage.getForumPost(postId)
    forumPostCache.put(postId, ForumPostCacheValue(post))
    return post
}

private fun forumCommentPageCached(postId: Int, offset: Int, limit: Int): MdtStorage.ForumCommentPage {
    val key = "$postId:${offset.coerceAtLeast(0)}:${limit.coerceAtLeast(0)}"
    forumCommentPageCache.getIfPresent(key)?.let { return it }
    val page = MdtStorage.listForumCommentsPaged(postId, offset, limit)
    forumCommentPageCache.put(key, page)
    return page
}

private fun loadCommentPageSnapshotSync(
    postId: Int,
    requestedPage: Int,
    offsets: MutableList<Int>,
): ForumCommentViewSnapshot {
    if (offsets.isEmpty()) offsets += 0
    var safePage = requestedPage.coerceIn(1, offsets.size)
    var offset = offsets[safePage - 1].coerceAtLeast(0)
    var rawPage = forumCommentPageCached(postId, offset, FORUM_COMMENT_PAGE_SIZE)
    if (rawPage.items.isEmpty() && offset > 0 && rawPage.total > 0) {
        offsets.clear()
        offsets += 0
        safePage = 1
        offset = 0
        rawPage = forumCommentPageCached(postId, 0, FORUM_COMMENT_PAGE_SIZE)
    }
    val visible = mutableListOf<RenderedForumComment>()
    var usedBytes = 0
    for (comment in rawPage.items) {
        val full = MdtTextFormat.render(comment.body)
        val truncated = utf8ByteLength(full) > FORUM_SINGLE_COMMENT_MAX_BYTES
        val preview = if (truncated) {
            truncateUtf8Safely(full, FORUM_SINGLE_COMMENT_MAX_BYTES) + "\n[lightgray]…（内容较长，点击下方按钮查看全文）"
        } else {
            full
        }
        val cost = utf8ByteLength(preview) + utf8ByteLength(comment.authorName) + FORUM_COMMENT_CARD_OVERHEAD_BYTES
        if (visible.isNotEmpty() && usedBytes + cost > FORUM_COMMENT_PAGE_BYTES) break
        visible += RenderedForumComment(comment = comment, preview = preview, fullRendered = full, truncated = truncated)
        usedBytes += cost
    }
    while (offsets.size > safePage) {
        offsets.removeAt(offsets.lastIndex)
    }
    val nextOffset = offset + visible.size
    val hasNext = visible.isNotEmpty() && nextOffset < rawPage.total
    if (hasNext) {
        offsets += nextOffset
    }
    val totalPages = if (!hasNext) {
        safePage
    } else {
        val remaining = (rawPage.total - nextOffset).coerceAtLeast(1)
        val step = visible.size.coerceAtLeast(1)
        safePage + ((remaining + step - 1) / step)
    }
    return ForumCommentViewSnapshot(
        items = visible,
        total = rawPage.total,
        page = safePage,
        totalPages = totalPages.coerceAtLeast(1),
    )
}

private fun loadLastCommentPageSnapshotSync(
    postId: Int,
    offsets: MutableList<Int>,
): ForumCommentViewSnapshot {
    offsets.clear()
    offsets += 0
    val head = forumCommentPageCached(postId, 0, 1)
    if (head.total <= 0) {
        return ForumCommentViewSnapshot(emptyList(), 0, 1, 1)
    }
    var seed = FORUM_COMMENT_PAGE_SIZE
    while (seed < head.total) {
        offsets += seed
        seed += FORUM_COMMENT_PAGE_SIZE
    }
    var snapshot = loadCommentPageSnapshotSync(postId, offsets.size, offsets)
    var guard = 0
    while (snapshot.page < offsets.size && guard < FORUM_COMMENT_PAGE_SIZE + 2) {
        snapshot = loadCommentPageSnapshotSync(postId, snapshot.page + 1, offsets)
        guard += 1
    }
    return snapshot
}

private fun UiContainerScope.responsivePaneModal(
    desktopWidth: Float,
    compactWidth: Float = MenuV4Theme.WIDTH_MODAL_COMPACT,
    breakpoint: Int,
    margin: Float = 12f,
    body: UiContainerScope.(innerWidth: Float) -> Unit,
) {
    val safeCompact = compactWidth.coerceAtMost(desktopWidth)
    val compactMargin = (margin - 2f).coerceAtLeast(8f)
    val desktopInner = (desktopWidth - margin * 2f - 18f).coerceAtLeast(240f)
    val compactInner = (safeCompact - compactMargin * 2f - 18f).coerceAtLeast(220f)
    condition("width >= $breakpoint", align = "center", cell = { align("center") }) {
        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = margin, cell = { width(desktopWidth); pad(4f) }) {
            body(desktopInner)
        }
    }
    condition("width < $breakpoint", align = "center", cell = { align("center") }) {
        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = compactMargin, cell = { width(safeCompact); pad(4f) }) {
            body(compactInner)
        }
    }
}

private fun sectionPillBg(sectionCode: String): String =
    if (requiredLevelForSection(sectionCode) != null) MenuV4Theme.PILL_EPIC_BG else MenuV4Theme.PILL_MUTED_BG

private fun historyActionBadgeStyle(actionName: String): Pair<String, String> = when (actionName) {
    "删除", "彻底删除" -> MenuV4Theme.DANGER to MenuV4Theme.SURFACE_ALERT_BG
    "恢复" -> MenuV4Theme.SUCCESS to MenuV4Theme.PILL_MUTED_BG
    "修改" -> MenuV4Theme.INFO to MenuV4Theme.PILL_INFO_BG
    else -> MenuV4Theme.ACCENT to MenuV4Theme.PILL_ACCENT_BG
}

private suspend fun openForumBoard(
    player: Player,
    initialSectionCode: String = "all",
    initialPage: Int = 1,
    initialQuery: String = "",
) {
    if (!ensureForumEnabled(player)) return
    db { cleanupForumPostsIfNeeded() }

    val requestedSection = initialSectionCode.trim().lowercase().ifEmpty { "all" }
    val startSection = if (!canViewForumSection(player, requestedSection)) {
        player.sendMessage(deniedSectionMessage(requestedSection))
        "all"
    } else {
        requestedSection
    }

    var curSection = startSection
    var curPage = initialPage.coerceAtLeast(1)
    var curQuery = initialQuery.trim()
    var sections: List<MdtStorage.ForumSectionRecord> = emptyList()
    var stats = MdtStorage.ForumStats(0, 0)
    var snapshot = ForumBoardSnapshot(
        section = MdtStorage.ForumSectionRecord("all", "全部分区", "显示全部的帖子", 0, true),
        items = emptyList(),
        total = 0,
        page = 1,
        totalPages = 1,
    )

    suspend fun reloadBoard(reloadMeta: Boolean) {
        val hidden = hiddenForumSectionCodes(player)
        if (reloadMeta) {
            val loaded = db { forumSectionsCached() to forumStatsCached() }
            sections = loaded.first
            stats = loaded.second
            if (!canViewForumSection(player, curSection)) {
                curSection = "all"
                curPage = 1
            }
        }
        snapshot = db { loadForumBoardSnapshotSync(curSection, curPage, curQuery, hidden) }
        curPage = snapshot.page
    }

    MenuV4(player, layer = MenuV4Layer.MAIN) {
        val selfMenu = this
        title = "帖子社区"
        fillScreen = true
        rootAlign = "top"

        val canPost = canUseForum(player)
        val manager = canManageForum(player)
        val canTrash = canAdminForum(player)
        reloadBoard(reloadMeta = true)

        val chips = sections.map { sec ->
            MenuV4Chip(
                key = sec.code,
                label = compactLine(sec.name, 10),
                icon = if (canViewForumSection(player, sec.code)) null else "lock",
            )
        }

        ui {
            val submitSearch = action("forum_search_submit") { res ->
                curQuery = res.string("forumSearch")?.trim().orEmpty()
                curPage = 1
                selfMenu.refresh()
            }
            val clearSearch = action("forum_search_clear") {
                curQuery = ""
                curPage = 1
                selfMenu.refresh()
            }
            val createPostAct = action("forum_board_new") {
                selfMenu.close()
                createForumPostFlow(player, curSection, listPage = curPage, fromQuery = curQuery)
            }
            val manageSectionsAct = action("forum_tool_sections") {
                val outcome = openForumSectionManageModal(player, standalone = false)
                when {
                    outcome.openSectionCode != null -> {
                        val target = outcome.openSectionCode
                        if (canViewForumSection(player, target)) {
                            curSection = target
                            curPage = 1
                        } else {
                            player.sendMessage(deniedSectionMessage(target))
                        }
                        if (!selfMenu.isClosed) selfMenu.send()
                    }
                    outcome.changed -> {
                        if (!selfMenu.isClosed) selfMenu.send()
                    }
                }
            }
            val trashAct = action("forum_tool_trash") {
                val outcome = openForumTrashModal(player, standalone = false)
                if (outcome.openPostId != null) {
                    openForumPost(player, outcome.openPostId, outcome.openSectionCode, listPage = curPage, fromQuery = curQuery)
                } else if (outcome.changed && !selfMenu.isClosed) {
                    selfMenu.send()
                }
            }
            val historyAct = action("forum_tool_history") {
                openForumPostHistoryModal(player, standalone = false)
            }
            val helpAct = action("forum_tool_help") {
                openForumFormatHelpModal(player)
            }

            // 顶部固定区（阅读版心 WIDTH_READ = 820dp，搜索框留在根区避免 updateRegion 重置 BuildContext）
            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(6f); padRight(6f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("帖子社区")
                    row()
                }
                searchBar(
                    fieldId = "forumSearch",
                    value = curQuery,
                    hint = "搜索标题 / 作者 / 正文 / #编号...",
                    maxLength = FORUM_MAX_TITLE_LENGTH,
                    onSubmit = submitSearch,
                    onClear = clearSearch,
                    extraRight = if (canPost) {
                        {
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "发帖"),
                                icon = "add",
                                iconSize = 18f,
                                iconGap = 5f,
                                iconColor = MenuV4Theme.SUCCESS,
                                style = "flatBordert",
                                padV = 4f,
                                padH = 10f,
                                action = createPostAct,
                                cell = { height(42f); padLeft(4f); minWidth(82f) },
                            )
                        }
                    } else {
                        null
                    },
                    cell = { growX(); padBottom(4f) },
                )
                row()
                filterChipBar(
                    chips = chips,
                    selectedKeys = setOf(curSection),
                    group = "forumSectionGroup",
                    idPrefix = "sec_",
                    style = "flatTogglet",
                    chipHeight = MenuV4Theme.CHIP_HEIGHT,
                    onSelect = { key, _ ->
                        if (!canViewForumSection(player, key)) {
                            val denied = deniedSectionMessage(key)
                            player.sendMessage(denied)
                            MenuV4Toast.info(player, denied, 2.5f)
                            selfMenu.refresh()
                        } else if (key != curSection) {
                            curSection = key
                            curPage = 1
                            reloadBoard(reloadMeta = false)
                            selfMenu.updateRegion("postsBody")
                        }
                    },
                    cell = { growX(); padBottom(3f) },
                )
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            // 主列表与吸底分页（分区切换与翻页局部热更新，零整窗闪烁）
            region("postsBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(6f); padRight(6f) }) {
                val sep = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "  ·  ")
                val summaryText = buildString {
                    append(MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, compactLine(snapshot.section.name, 14)))
                    if (snapshot.section.description.isNotBlank() && curQuery.isBlank()) {
                        append(sep).append(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, compactLine(snapshot.section.description, 42)))
                    }
                    if (curQuery.isNotBlank()) {
                        append(sep).append(MenuV4Theme.tint(MenuV4Theme.INFO, "搜索“${compactLine(curQuery, 18)}”"))
                        append(sep).append(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "命中 ${snapshot.total} 帖"))
                    } else {
                        append(sep).append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "当前 ${stats.currentPosts} 帖"))
                        append(sep).append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "累计 ${stats.totalPosts} 帖"))
                    }
                }
                label(summaryText, align = "left", wrap = true, cell = { growX(); padTop(4f); padBottom(4f); padLeft(2f); padRight(2f) })
                row()

                val openPostActs = snapshot.items.associate { item ->
                    item.post.id to action("forum_open_${item.post.id}") {
                        openForumPost(
                            player = player,
                            postId = item.post.id,
                            sectionCode = curSection,
                            listPage = snapshot.page,
                            fromQuery = curQuery,
                        )
                    }
                }
                val emptyResetAct = action("forum_empty_clear") {
                    curQuery = ""
                    curPage = 1
                    selfMenu.refresh()
                }
                val emptyCreateAct = action("forum_empty_new") {
                    selfMenu.close()
                    createForumPostFlow(player, curSection, listPage = 1, fromQuery = "")
                }
                val prevPageAct = action("forum_list_prev") {
                    if (curPage > 1) {
                        curPage -= 1
                        reloadBoard(reloadMeta = false)
                        selfMenu.updateRegion("postsBody")
                    }
                }
                val nextPageAct = action("forum_list_next") {
                    if (curPage < snapshot.totalPages) {
                        curPage += 1
                        reloadBoard(reloadMeta = false)
                        selfMenu.updateRegion("postsBody")
                    }
                }

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(
                        desktopWidth = FORUM_COL_DESKTOP,
                        mediumWidth = null,
                        compactWidth = FORUM_COL_COMPACT,
                        desktopBp = FORUM_COL_BP,
                    ) { colWidth ->
                        val isCompact = colWidth < 600f
                        if (snapshot.items.isEmpty()) {
                            if (curQuery.isNotBlank()) {
                                emptyState(
                                    message = "[yellow]未找到匹配的帖子[]\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "可更换关键词，或清空搜索继续浏览。")}",
                                    icon = "zoom",
                                    actionText = "清空搜索",
                                    onAction = emptyResetAct,
                                    cell = { growX(); padTop(14f) },
                                )
                            } else {
                                val desc = snapshot.section.description.ifBlank { "欢迎发布本分区的第一篇帖子。" }
                                emptyState(
                                    message = "[yellow]当前分区暂无帖子[]\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, desc)}",
                                    icon = "chat",
                                    actionText = if (canPost) "发布帖子" else null,
                                    onAction = if (canPost) emptyCreateAct else null,
                                    cell = { growX(); padTop(14f) },
                                )
                            }
                        } else {
                            val titleLimit = if (isCompact) 26 else 44
                            val authorLimit = if (isCompact) 12 else 18
                            snapshot.items.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                val post = item.post
                                val barColor = when {
                                    post.pinned -> MenuV4Theme.ACCENT
                                    item.protected -> MenuV4Theme.DANGER
                                    item.locked -> MenuV4Theme.INFO
                                    else -> MenuV4Theme.DIVIDER_SUBTLE
                                }
                                val cardStyle = if (post.pinned) MenuV4Theme.SURFACE_CARD else "flatBordert"
                                val titleColor = if (post.pinned) MenuV4Theme.ACCENT_SOFT else MenuV4Theme.TEXT_PRIMARY
                                val timeText = FORUM_TIME_FORMATTER.format(post.updatedAt)
                                val metaLine = buildString {
                                    append(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, compactLine(post.authorName, authorLimit)))
                                    append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "  ·  评论 ${post.commentCount}  ·  $timeText"))
                                }
                                buttonTable(
                                    style = cardStyle,
                                    margin = 0f,
                                    action = openPostActs[post.id],
                                    cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
                                ) {
                                    image(
                                        region = "whiteui",
                                        width = if (post.pinned) 4f else 2f,
                                        scaling = Scaling.stretch,
                                        color = barColor,
                                        cell = { fillY() },
                                    )
                                    table(align = "left", cell = { growX(); pad(8f, 11f) }) {
                                        table(align = "left", cell = { growX(); padBottom(3f) }) {
                                            if (post.pinned) {
                                                pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "置顶"),
                                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                                    accentBarColor = MenuV4Theme.ACCENT,
                                                    padH = 6f,
                                                    padV = 1f,
                                                )
                                            }
                                            if (item.locked) {
                                                pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "锁定"),
                                                    bgColor = MenuV4Theme.PILL_INFO_BG,
                                                    padH = 6f,
                                                    padV = 1f,
                                                )
                                            }
                                            if (item.protected) {
                                                pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.DANGER, "保护"),
                                                    bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                                                    padH = 6f,
                                                    padV = 1f,
                                                )
                                            }
                                            pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, compactLine(item.sectionName, 8)),
                                                bgColor = sectionPillBg(post.sectionCode),
                                                padH = 6f,
                                                padV = 1f,
                                            )
                                            space(growX = true)
                                            monoLabel("#${post.id}", color = MenuV4Theme.TEXT_MUTED, align = "right")
                                        }
                                        row()
                                        label(
                                            text = "[$titleColor]${compactLine(post.title, titleLimit)}[]",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padBottom(3f) },
                                        )
                                        row()
                                        label(
                                            text = metaLine,
                                            align = "left",
                                            wrap = true,
                                            cell = { growX() },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                row()

                pagerBar(
                    page = snapshot.page,
                    totalPages = snapshot.totalPages,
                    onPrev = prevPageAct,
                    onNext = nextPageAct,
                    extraText = "共 ${snapshot.total} 帖",
                    cell = { growX(); padTop(4f); padBottom(2f) },
                )
            }

            row()

            // 底部等宽工具栏（不添加重复关闭键，原版 BaseDialog 自带 @back）
            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(6f); padRight(6f); padBottom(4f) }) {
                fun UiContainerScope.toolBtn(labelText: String, iconName: String, colorHex: String, act: MenuV4Action) {
                    iconTextButton(
                        text = labelText,
                        icon = iconName,
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = colorHex,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = act,
                    )
                }
                if (canTrash) {
                    condition("width >= $FORUM_COL_BP", cell = { growX() }) {
                        defaults { height(38f); pad(3f); uniformX(); growX() }
                        toolBtn(MenuV4Theme.tint(MenuV4Theme.ACCENT, "管理分区"), "edit", MenuV4Theme.ACCENT, manageSectionsAct)
                        toolBtn(MenuV4Theme.tint(MenuV4Theme.WARNING, "回收站"), "trash", MenuV4Theme.WARNING, trashAct)
                        toolBtn("最近变更", "list", MenuV4Theme.TEXT_SECONDARY, historyAct)
                        toolBtn(MenuV4Theme.tint(MenuV4Theme.INFO, "格式帮助"), "info", MenuV4Theme.INFO, helpAct)
                    }
                    condition("width < $FORUM_COL_BP", cell = { growX() }) {
                        defaults { height(38f); pad(3f); uniformX(); growX() }
                        toolBtn(MenuV4Theme.tint(MenuV4Theme.ACCENT, "管理分区"), "edit", MenuV4Theme.ACCENT, manageSectionsAct)
                        toolBtn(MenuV4Theme.tint(MenuV4Theme.WARNING, "回收站"), "trash", MenuV4Theme.WARNING, trashAct)
                        row()
                        toolBtn("最近变更", "list", MenuV4Theme.TEXT_SECONDARY, historyAct)
                        toolBtn(MenuV4Theme.tint(MenuV4Theme.INFO, "格式帮助"), "info", MenuV4Theme.INFO, helpAct)
                    }
                } else if (manager) {
                    defaults { height(38f); pad(3f); uniformX(); growX() }
                    toolBtn(MenuV4Theme.tint(MenuV4Theme.ACCENT, "管理分区"), "edit", MenuV4Theme.ACCENT, manageSectionsAct)
                    toolBtn("最近变更", "list", MenuV4Theme.TEXT_SECONDARY, historyAct)
                    toolBtn(MenuV4Theme.tint(MenuV4Theme.INFO, "格式帮助"), "info", MenuV4Theme.INFO, helpAct)
                } else {
                    defaults { height(38f); pad(3f); uniformX(); growX() }
                    toolBtn("最近变更", "list", MenuV4Theme.TEXT_SECONDARY, historyAct)
                    toolBtn(MenuV4Theme.tint(MenuV4Theme.INFO, "格式帮助"), "info", MenuV4Theme.INFO, helpAct)
                }
            }
        }
    }.send().awaitWithTimeout(FORUM_MENU_TIMEOUT_MILLIS.milliseconds)
}

private suspend fun openForumPost(
    player: Player,
    postId: Int,
    sectionCode: String = "all",
    initialPage: Int = 1,
    listPage: Int = 1,
    initialCommentPage: Int = 1,
    jumpToLastComment: Boolean = false,
    fromQuery: String = "",
) {
    if (!ensureForumEnabled(player)) return
    val initialPost = db { forumPostCached(postId) } ?: run {
        player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
        openForumBoard(player, sectionCode, listPage, fromQuery)
        return
    }
    if (!canViewForumSection(player, initialPost.sectionCode)) {
        player.sendMessage(deniedSectionMessage(initialPost.sectionCode))
        openForumBoard(player, "all")
        return
    }

    val commentOffsets = mutableListOf(0)
    var curPost = initialPost
    var postSection = db { forumSectionOrDefaultCached(initialPost.sectionCode) }
    var bodyPages = splitBody(MdtTextFormat.render(initialPost.body))
    var bodyPage = initialPage.coerceIn(1, bodyPages.size)
    var locked = db { initialPost.id in lockedForumPostIdsCached() }
    var isProtected = db { initialPost.id in protectedForumPostIdsCached() }
    var commentSnapshot = db {
        if (jumpToLastComment) {
            loadLastCommentPageSnapshotSync(initialPost.id, commentOffsets)
        } else {
            loadCommentPageSnapshotSync(initialPost.id, initialCommentPage, commentOffsets)
        }
    }
    var commentPage = commentSnapshot.page
    var firstPrepare = true

    suspend fun reloadComments(targetPage: Int) {
        commentSnapshot = db { loadCommentPageSnapshotSync(curPost.id, targetPage, commentOffsets) }
        commentPage = commentSnapshot.page
    }

    MenuV4(player, layer = MenuV4Layer.MAIN) {
        val selfMenu = this
        if (!firstPrepare) {
            val reloaded = db { forumPostCached(postId) }
            if (reloaded == null) {
                player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
                ui {
                    label("[yellow]帖子已不存在，正在返回列表…", align = "center", cell = { pad(16f) })
                }
                launch(Dispatchers.game) {
                    selfMenu.close()
                    openForumBoard(player, sectionCode, listPage, fromQuery)
                }
                return@MenuV4
            }
            if (!canViewForumSection(player, reloaded.sectionCode)) {
                player.sendMessage(deniedSectionMessage(reloaded.sectionCode))
                ui {
                    label("[red]等级不足，正在返回列表…", align = "center", cell = { pad(16f) })
                }
                launch(Dispatchers.game) {
                    selfMenu.close()
                    openForumBoard(player, "all")
                }
                return@MenuV4
            }
            curPost = reloaded
            postSection = db { forumSectionOrDefaultCached(reloaded.sectionCode) }
            bodyPages = splitBody(MdtTextFormat.render(reloaded.body))
            bodyPage = bodyPage.coerceIn(1, bodyPages.size)
            locked = db { reloaded.id in lockedForumPostIdsCached() }
            isProtected = db { reloaded.id in protectedForumPostIdsCached() }
            reloadComments(commentPage)
        }
        firstPrepare = false

        val canEdit = canEditForumPost(player, curPost, isProtected)
        val canManage = canManageForum(player)
        val canAdmin = canAdminForum(player)
        val social = socialActionsEnabled()
        val createdTime = FORUM_TIME_FORMATTER.format(curPost.createdAt)
        val headerAccent = if (isProtected) MenuV4Theme.DANGER else MenuV4Theme.ACCENT

        title = "帖子 #${curPost.id}"
        fillScreen = true
        rootAlign = "top"

        ui {
            val backToListAct = action("post_back_list") {
                openForumBoard(player, sectionCode, listPage, fromQuery)
            }
            val shareAct = action("post_share") {
                shareForumPostToChat(player, curPost.id, sectionCode, reopenPost = false)
            }
            val helpAct = action("post_help") {
                openForumFormatHelpModal(player)
            }
            val managePostAct = action("post_manage") {
                val outcome = openForumPostManageModal(player, curPost.id)
                when {
                    outcome.deleted -> {
                        openForumBoard(player, sectionCode, listPage, fromQuery)
                    }
                    outcome.editRequested -> {
                        selfMenu.close()
                        editForumPostFlow(player, curPost.id, sectionCode, listPage = listPage, fromQuery = fromQuery)
                    }
                    outcome.mutated -> {
                        if (!selfMenu.isClosed) selfMenu.send()
                    }
                }
            }

            // 顶栏 + 头部信息卡（固定在阅读版心内，不随双断点滚动区重复序列化）
            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(6f); padRight(6f) }) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回列表"),
                        icon = "left",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 11f,
                        action = backToListAct,
                        cell = { height(38f); minWidth(106f) },
                    )
                    space(growX = true)
                    iconTextButton(
                        text = "分享",
                        icon = "chat",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = shareAct,
                        cell = { height(38f) },
                    )
                    iconTextButton(
                        text = "帮助",
                        icon = "info",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = helpAct,
                        cell = { height(38f); padLeft(4f) },
                    )
                    if (canEdit || canManage || canAdmin) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "管理"),
                            icon = "edit",
                            iconSize = 18f,
                            iconGap = 5f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = managePostAct,
                            cell = { height(38f); padLeft(4f) },
                        )
                    }
                }
                row()
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX() }) {
                    table(align = "left", cell = { growX(); pad(9f, 12f) }) {
                        table(align = "left", cell = { growX(); padBottom(4f) }) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, compactLine(postSection.name, 10)),
                                bgColor = sectionPillBg(curPost.sectionCode),
                                padH = 7f,
                                padV = 1f,
                            )
                            if (curPost.pinned) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "置顶"),
                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                    accentBarColor = MenuV4Theme.ACCENT,
                                    padH = 6f,
                                    padV = 1f,
                                )
                            }
                            if (locked) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "防清理"),
                                    bgColor = MenuV4Theme.PILL_INFO_BG,
                                    accentBarColor = MenuV4Theme.INFO,
                                    padH = 6f,
                                    padV = 1f,
                                )
                            }
                            if (isProtected) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.DANGER, "已保护"),
                                    bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                                    accentBarColor = MenuV4Theme.DANGER,
                                    padH = 6f,
                                    padV = 1f,
                                )
                            } else {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "正常"),
                                    bgColor = MenuV4Theme.PILL_MUTED_BG,
                                    padH = 6f,
                                    padV = 1f,
                                )
                            }
                            space(growX = true)
                            monoLabel("#${curPost.id}", color = MenuV4Theme.TEXT_MUTED, align = "right")
                        }
                        row()
                        label(
                            text = "[white]${curPost.title}[]",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(4f) },
                        )
                        row()
                        val metaLine = buildString {
                            append(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "作者 "))
                            append("[white]${curPost.authorName}[]")
                            append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "  ·  $createdTime  ·  评论 ${commentSnapshot.total}"))
                            if (social) {
                                append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "  ·  赞 ${curPost.authorLikeClicks}  ·  踩 ${curPost.authorDislikeClicks}"))
                            }
                        }
                        label(metaLine, align = "left", wrap = true, cell = { growX() })
                    }
                    row()
                    image(
                        region = "whiteui",
                        height = 2f,
                        scaling = Scaling.stretch,
                        color = headerAccent,
                        cell = { growX(); height(2f) },
                    )
                }
            }

            row()

            // 正文与分页评论滚动区（双断点 780dp / 420dp，已按 UTF-8 字节上限切分）
            region("postDetailBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(6f); padLeft(6f); padRight(6f); padBottom(4f) }) {
                val bodyPrevAct = action("post_body_prev") {
                    if (bodyPage > 1) {
                        bodyPage -= 1
                        selfMenu.updateRegion("postDetailBody")
                    }
                }
                val bodyNextAct = action("post_body_next") {
                    if (bodyPage < bodyPages.size) {
                        bodyPage += 1
                        selfMenu.updateRegion("postDetailBody")
                    }
                }
                val likeAct = action("post_author_like") {
                    val ok = with(reputation) { likePlayer(player, curPost.authorUid, curPost.authorName) }
                    if (ok && db { MdtStorage.incrementForumPostAuthorReaction(curPost.id, "like") }) {
                        clearForumCache()
                    }
                    selfMenu.refresh()
                }
                val dislikeAct = action("post_author_dislike") {
                    val ok = with(reputation) { dislikePlayer(player, curPost.authorUid, curPost.authorName) }
                    if (ok && db { MdtStorage.incrementForumPostAuthorReaction(curPost.id, "dislike") }) {
                        clearForumCache()
                    }
                    selfMenu.refresh()
                }
                val commentNewAct = action("post_comment_new") {
                    if (!ensureForumEnabled(player)) return@action
                    if (!canUseForum(player)) {
                        val msg = "[yellow]等级不足：1级及以上玩家才能评论。"
                        player.sendMessage(msg)
                        MenuV4Toast.info(player, msg, 2.5f)
                        return@action
                    }
                    selfMenu.close()
                    createForumCommentFlow(
                        player = player,
                        postId = curPost.id,
                        sectionCode = sectionCode,
                        bodyPage = bodyPage,
                        listPage = listPage,
                        fromQuery = fromQuery,
                    )
                }
                val commentPrevAct = action("post_cmt_prev") {
                    if (commentPage > 1) {
                        reloadComments(commentPage - 1)
                        selfMenu.updateRegion("postDetailBody")
                    }
                }
                val commentNextAct = action("post_cmt_next") {
                    if (commentPage < commentSnapshot.totalPages) {
                        reloadComments(commentPage + 1)
                        selfMenu.updateRegion("postDetailBody")
                    }
                }
                val fullCommentActs = commentSnapshot.items
                    .filter { it.truncated }
                    .associate { item ->
                        item.comment.id to action("post_cmt_full_${item.comment.id}") {
                            openFullCommentModal(player, item.comment, item.fullRendered)
                        }
                    }

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(
                        desktopWidth = FORUM_COL_DESKTOP,
                        mediumWidth = null,
                        compactWidth = FORUM_COL_COMPACT,
                        desktopBp = FORUM_COL_BP,
                    ) { _ ->
                        // 正文纸面卡
                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX(); padBottom(6f) }) {
                            label(
                                text = bodyPages[bodyPage - 1],
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                        if (bodyPages.size > 1) {
                            row()
                            pagerBar(
                                page = bodyPage,
                                totalPages = bodyPages.size,
                                onPrev = bodyPrevAct,
                                onNext = bodyNextAct,
                                extraText = "正文",
                                cell = { growX(); padTop(2f); padBottom(6f) },
                            )
                        }
                        if (social) {
                            row()
                            table(cell = { growX(); padTop(2f); padBottom(4f) }) {
                                defaults { height(40f); pad(3f); uniformX(); growX() }
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "为作者点赞"),
                                    icon = "up",
                                    iconSize = 18f,
                                    iconGap = 6f,
                                    iconColor = MenuV4Theme.SUCCESS,
                                    style = "flatBordert",
                                    action = likeAct,
                                )
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.DANGER, "为作者点踩"),
                                    icon = "down",
                                    iconSize = 18f,
                                    iconGap = 6f,
                                    iconColor = MenuV4Theme.DANGER,
                                    style = "flatBordert",
                                    action = dislikeAct,
                                )
                            }
                        }

                        row()
                        accentGroupHeading(
                            text = "评论区",
                            accentColor = MenuV4Theme.ACCENT,
                            textColor = MenuV4Theme.TEXT_PRIMARY,
                            rightHint = if (commentSnapshot.total == 0) "暂无评论" else "共 ${commentSnapshot.total} 条 · 第 ${commentSnapshot.page}/${commentSnapshot.totalPages} 页",
                            padTop = 8f,
                            padBottom = 4f,
                        )
                        row()
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "发布评论"),
                            icon = "add",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.SUCCESS,
                            style = "flatBordert",
                            action = commentNewAct,
                            cell = { growX(); height(40f); padBottom(6f) },
                        )
                        row()
                        if (commentSnapshot.items.isEmpty()) {
                            emptyState(
                                message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前暂无评论，欢迎抢占沙发。"),
                                icon = "chat",
                                cell = { growX(); padTop(4f); padBottom(8f) },
                            )
                        } else {
                            commentSnapshot.items.forEachIndexed { idx, rendered ->
                                if (idx > 0) row()
                                val comment = rendered.comment
                                val isAuthor = comment.authorUid == curPost.authorUid
                                val cmtTime = FORUM_TIME_FORMATTER.format(comment.createdAt)
                                table(background = MenuV4Theme.SURFACE_INSET, margin = 0f, cell = { growX(); padBottom(5f) }) {
                                    image(
                                        region = "whiteui",
                                        width = 2f,
                                        scaling = Scaling.stretch,
                                        color = if (isAuthor) MenuV4Theme.ACCENT else MenuV4Theme.DIVIDER_SUBTLE,
                                        cell = { fillY() },
                                    )
                                    table(align = "left", cell = { growX(); pad(8f, 10f) }) {
                                        table(align = "left", cell = { growX(); padBottom(3f) }) {
                                            monoLabel("#${comment.id}", color = MenuV4Theme.INFO, cell = { padRight(6f) })
                                            label("[white]${comment.authorName}[]", align = "left", cell = { padRight(6f) })
                                            if (isAuthor) {
                                                pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "楼主"),
                                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                                    padH = 5f,
                                                    padV = 1f,
                                                )
                                            }
                                            space(growX = true)
                                            monoLabel(cmtTime, color = MenuV4Theme.TEXT_MUTED, align = "right")
                                        }
                                        row()
                                        label(rendered.preview, align = "left", wrap = true, cell = { growX() })
                                        if (rendered.truncated) {
                                            row()
                                            iconTextButton(
                                                text = MenuV4Theme.tint(MenuV4Theme.INFO, "查看完整评论"),
                                                icon = "info",
                                                iconSize = 18f,
                                                iconGap = 5f,
                                                iconColor = MenuV4Theme.INFO,
                                                style = "flatBordert",
                                                action = fullCommentActs[comment.id],
                                                cell = { growX(); height(36f); padTop(6f) },
                                            )
                                        }
                                    }
                                }
                            }
                            if (commentSnapshot.totalPages > 1) {
                                row()
                                pagerBar(
                                    page = commentSnapshot.page,
                                    totalPages = commentSnapshot.totalPages,
                                    onPrev = commentPrevAct,
                                    onNext = commentNextAct,
                                    extraText = "共 ${commentSnapshot.total} 条",
                                    cell = { growX(); padTop(2f); padBottom(4f) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }.send().awaitWithTimeout(FORUM_MENU_TIMEOUT_MILLIS.milliseconds)
}

private suspend fun openFullCommentModal(
    player: Player,
    comment: MdtStorage.ForumCommentRecord,
    fullRendered: String,
) {
    val pages = splitBody(fullRendered, maxChars = 700, maxBytes = 2_000)
    var curPage = 1
    MenuV4.openModal(
        player = player,
        title = "评论 #${comment.id}",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        curPage = curPage.coerceIn(1, pages.size)
        val cmtTime = FORUM_TIME_FORMATTER.format(comment.createdAt)
        ui {
            val prevAct = action("cmt_full_prev") {
                if (curPage > 1) {
                    curPage -= 1
                    selfModal.refresh()
                }
            }
            val nextAct = action("cmt_full_next") {
                if (curPage < pages.size) {
                    curPage += 1
                    selfModal.refresh()
                }
            }
            responsivePaneModal(desktopWidth = 600f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, breakpoint = 640, margin = 14f) { innerW ->
                table(align = "left", cell = { growX(); padBottom(6f) }) {
                    label("[white]${comment.authorName}[]", align = "left")
                    space(growX = true)
                    monoLabel(cmtTime, color = MenuV4Theme.TEXT_MUTED, align = "right")
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 2f)
                row()
                pane(style = "smallPane", align = "top", cell = { growX(); height(320f); padTop(4f) }) {
                    table(align = "topLeft", cell = { width(innerW); align("topLeft"); pad(4f) }) {
                        label(pages[curPage - 1], align = "left", wrap = true, cell = { growX() })
                    }
                }
                if (pages.size > 1) {
                    row()
                    pagerBar(page = curPage, totalPages = pages.size, onPrev = prevAct, onNext = nextAct, cell = { growX(); padTop(6f) })
                }
            }
        }
    }
}

private suspend fun openForumPostManageModal(player: Player, postId: Int): PostManageOutcome {
    if (!ensureForumEnabled(player)) return PostManageOutcome()
    if (db { forumPostCached(postId) } == null) {
        player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
        return PostManageOutcome(deleted = true)
    }
    var mutated = false
    var editRequested = false
    var deleted = false

    MenuV4.openModal(
        player = player,
        title = "帖子管理 #$postId",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        val post = db { forumPostCached(postId) }
        if (post == null) {
            player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
            deleted = true
            ui {
                label("[yellow]帖子不存在或已被删除", align = "center", cell = { pad(14f) })
            }
            launch(Dispatchers.game) { selfModal.close() }
            return@openModal
        }
        val locked = db { post.id in lockedForumPostIdsCached() }
        val isProtected = db { post.id in protectedForumPostIdsCached() }
        val canEdit = canEditForumPost(player, post, isProtected)
        val canManage = canManageForum(player)
        val canAdmin = canAdminForum(player)

        ui {
            val editAct = action("pm_edit") {
                editRequested = true
                selfModal.close()
            }
            val pinAct = action("pm_pin") {
                if (db { MdtStorage.setForumPostPinned(post.id, !post.pinned) }) {
                    clearForumCache()
                    mutated = true
                }
                player.sendMessage(if (post.pinned) "[green]已取消置顶" else "[green]已置顶此帖")
                selfModal.refresh()
            }
            val lockAct = action("pm_lock") {
                if (db { MdtStorage.setForumPostLocked(post.id, !locked) }) {
                    clearForumCache()
                    mutated = true
                }
                player.sendMessage(if (locked) "[green]已解除帖子自动清理锁定" else "[green]已锁定此帖，自动清理不会删除它")
                selfModal.refresh()
            }
            val protectAct = action("pm_protect") {
                if (db { MdtStorage.setForumPostProtected(post.id, !isProtected) }) {
                    clearForumCache()
                    mutated = true
                }
                player.sendMessage(if (isProtected) "[green]已解除帖子保护锁" else "[green]已设置保护锁，4级以下不可编辑/删除")
                selfModal.refresh()
            }
            val deleteAct = action("pm_delete") {
                if (openDeleteForumPostModal(player, post.id)) {
                    deleted = true
                    if (!selfModal.isClosed) selfModal.close()
                }
            }

            responsiveModal(
                desktopWidth = 480f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 520,
                margin = 14f,
            ) {
                label(
                    text = "[white]${compactLine(post.title, 34)}[]",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                table(align = "left", cell = { growX(); padBottom(6f) }) {
                    if (post.pinned) {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.ACCENT, "已置顶"), MenuV4Theme.PILL_ACCENT_BG, MenuV4Theme.ACCENT)
                    }
                    if (locked) {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.INFO, "防清理"), MenuV4Theme.PILL_INFO_BG, MenuV4Theme.INFO)
                    }
                    if (isProtected) {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.DANGER, "已保护"), MenuV4Theme.SURFACE_ALERT_BG, MenuV4Theme.DANGER)
                    }
                    if (!post.pinned && !locked && !isProtected) {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "正常状态"), MenuV4Theme.PILL_MUTED_BG)
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()
                // 全单列等宽操作行，不同权限组合下始终规整
                table(cell = { growX() }) {
                    defaults { growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION); padTop(3f); padBottom(3f) }
                    if (canEdit) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "修改帖子标题 / 正文"),
                            icon = "edit",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            action = editAct,
                        )
                        row()
                    }
                    if (canManage) {
                        iconTextButton(
                            text = if (post.pinned) MenuV4Theme.tint(MenuV4Theme.WARNING, "取消置顶") else MenuV4Theme.tint(MenuV4Theme.ACCENT, "置顶此帖"),
                            icon = "star",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = if (post.pinned) MenuV4Theme.WARNING else MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            action = pinAct,
                        )
                        row()
                        iconTextButton(
                            text = if (locked) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "解除防清理锁定") else MenuV4Theme.tint(MenuV4Theme.INFO, "锁定防清理"),
                            icon = if (locked) "lockOpen" else "lock",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = if (locked) MenuV4Theme.SUCCESS else MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = lockAct,
                        )
                        row()
                    }
                    if (canAdmin) {
                        iconTextButton(
                            text = if (isProtected) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "解除保护锁") else MenuV4Theme.tint(MenuV4Theme.WARNING, "设置保护锁（仅4级可改）"),
                            icon = if (isProtected) "lockOpen" else "lock",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = if (isProtected) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING,
                            style = "flatBordert",
                            action = protectAct,
                        )
                        row()
                    }
                    if (canManage && (!isProtected || canAdmin)) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "删除此帖（移入回收站）"),
                            icon = "trash",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = deleteAct,
                        )
                    }
                }
            }
        }
    }

    return PostManageOutcome(mutated = mutated, editRequested = editRequested, deleted = deleted)
}

private suspend fun openForumFormatHelpModal(player: Player) {
    if (!ensureForumEnabled(player)) return
    MenuV4.openModal(
        player = player,
        title = "帖子格式帮助",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                margin = 14f,
            ) {
                accentGroupHeading(
                    text = "轻量排版与换行说明",
                    accentColor = MenuV4Theme.INFO,
                    textColor = MenuV4Theme.TEXT_PRIMARY,
                    padTop = 0f,
                    padBottom = 6f,
                )
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 12f, cell = { growX() }) {
                    label(MdtTextFormat.helpText, align = "left", wrap = true, cell = { growX() })
                }
            }
        }
    }
}

private suspend fun openForumPostHistoryModal(player: Player, standalone: Boolean = false) {
    if (!ensureForumEnabled(player)) return
    val records = db { readForumPostHistoryCached() }
    var openBoardAfter = false

    MenuV4.openModal(
        player = player,
        title = "帖子最近变更",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        ui {
            val openBoardAct = action("history_open_board") {
                openBoardAfter = true
                selfModal.close()
            }
            responsivePaneModal(
                desktopWidth = 580f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 620,
                margin = 14f,
            ) { innerW ->
                accentGroupHeading(
                    text = "最近 $FORUM_POST_HISTORY_LIMIT 条修改 / 删除记录",
                    accentColor = MenuV4Theme.INFO,
                    textColor = MenuV4Theme.TEXT_SECONDARY,
                    padTop = 0f,
                    padBottom = 6f,
                )
                row()
                if (records.isEmpty()) {
                    emptyState(
                        message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "暂无帖子修改/删除记录"),
                        icon = "list",
                        cell = { growX(); padTop(4f); padBottom(4f) },
                    )
                } else {
                    pane(style = "smallPane", align = "top", cell = { growX(); height(340f) }) {
                        table(align = "top", cell = { width(innerW); align("top") }) {
                            records.forEachIndexed { idx, record ->
                                if (idx > 0) row()
                                val timeText = FORUM_TIME_FORMATTER.format(Instant.ofEpochMilli(record.timeMillis))
                                val (tagColor, tagBg) = historyActionBadgeStyle(record.action)
                                table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padBottom(5f) }) {
                                    table(align = "left", cell = { growX(); padBottom(2f) }) {
                                        pillTag(MenuV4Theme.tint(tagColor, record.action), bgColor = tagBg, padH = 6f, padV = 1f)
                                        monoLabel("#${record.postId}", color = MenuV4Theme.TEXT_SECONDARY, cell = { padRight(6f) })
                                        label("[white]${record.actorName}[]", align = "left", cell = { growX() })
                                        monoLabel(timeText, color = MenuV4Theme.TEXT_MUTED, align = "right", cell = { padLeft(6f) })
                                    }
                                    row()
                                    label(
                                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, record.title),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                }
                            }
                        }
                    }
                }
                if (standalone) {
                    row()
                    iconTextButton(
                        text = "进入帖子社区",
                        icon = "left",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        action = openBoardAct,
                        cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_COMPACT); padTop(8f) },
                    )
                }
            }
        }
    }

    if (openBoardAfter) {
        openForumBoard(player)
    }
}

private suspend fun openForumTrashModal(
    player: Player,
    initialPage: Int = 1,
    standalone: Boolean = false,
): TrashModalOutcome {
    if (!ensureForumEnabled(player)) return TrashModalOutcome()
    if (!canAdminForum(player)) {
        player.sendMessage("[red]权限不足：只有4级/admin可以查看帖子回收站。")
        return TrashModalOutcome()
    }

    var selectedPage = initialPage.coerceAtLeast(1)
    var selectedPostId: Int? = null
    var outcome = TrashModalOutcome()

    MenuV4.openModal(
        player = player,
        title = "帖子回收站",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        val activePostId = selectedPostId
        val activeTrashPost = if (activePostId != null) {
            val loaded = db { MdtStorage.getForumPostAnyStatus(activePostId) }
            if (loaded == null) {
                player.sendMessage("[yellow]帖子不存在：#$activePostId")
                selectedPostId = null
            }
            loaded
        } else {
            null
        }
        if (activeTrashPost != null) {
            val post = activeTrashPost
            if (post.status != "deleted") {
                player.sendMessage("[yellow]该帖子不在回收站：#${post.id}")
                outcome = outcome.copy(changed = true, openPostId = post.id, openSectionCode = post.sectionCode)
                ui {
                    label("[yellow]该帖子已恢复，正在跳转…", align = "center", cell = { pad(14f) })
                }
                launch(Dispatchers.game) { selfModal.close() }
                return@openModal
            }
            val meta = db { forumDeletedMeta(post.id) }
            title = "回收站帖子 #${post.id}"
            ui {
                val restoreAct = action("trash_restore") {
                    if (db { MdtStorage.restoreForumPost(post.id) }) {
                        val actorName = player.plainName()
                        db {
                            clearForumDeletedMeta(post.id)
                            appendForumPostHistory(actorName, "恢复", post.id, post.title)
                        }
                        clearForumCache()
                        player.sendMessage("[green]已恢复帖子 #[white]${post.id}")
                        outcome = outcome.copy(changed = true, openPostId = post.id, openSectionCode = post.sectionCode)
                        selfModal.close()
                    } else {
                        player.sendMessage("[yellow]恢复失败")
                        selectedPostId = null
                        selfModal.refresh()
                    }
                }
                val purgeAct = action("trash_purge") {
                    if (confirmPurgeForumPost(player, post.id)) {
                        outcome = outcome.copy(changed = true)
                        selectedPostId = null
                        if (!selfModal.isClosed) selfModal.refresh()
                    }
                }
                val backListAct = action("trash_back_list") {
                    selectedPostId = null
                    selfModal.refresh()
                }
                responsiveModal(
                    desktopWidth = 560f,
                    compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                    breakpoint = 600,
                    margin = 14f,
                ) {
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX(); padBottom(8f) }) {
                        label("[white]${post.title}[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                        row()
                        label(
                            text = "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "作者")} [white]${post.authorName}[]  " +
                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "·")}  " +
                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "分区")} [white]${post.sectionCode}[]",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(3f) },
                        )
                        row()
                        label(
                            text = "[lightgray]删除者：[white]${meta.by}[]  ·  ${meta.at}\n原因：${meta.reason}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(6f) },
                        )
                        row()
                        divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 3f)
                        row()
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "正文预览：${compactLine(post.body, 120)}"),
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    table(cell = { growX(); padBottom(5f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "恢复帖子"),
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.SUCCESS,
                            style = "flatBordert",
                            action = restoreAct,
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "彻底删除"),
                            icon = "trash",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = purgeAct,
                        )
                    }
                    row()
                    iconTextButton(
                        text = "返回回收站列表",
                        icon = "left",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = backListAct,
                        cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_COMPACT) },
                    )
                }
            }
            return@openModal
        }

        val (page, metaMap) = db {
            val initialOffset = (selectedPage - 1).coerceAtLeast(0) * FORUM_TRASH_PAGE_SIZE
            var fetched = MdtStorage.listDeletedForumPostsPaged(initialOffset, FORUM_TRASH_PAGE_SIZE)
            val totalPagesCalc = maxOf(1, (fetched.total + FORUM_TRASH_PAGE_SIZE - 1) / FORUM_TRASH_PAGE_SIZE)
            selectedPage = selectedPage.coerceIn(1, totalPagesCalc)
            val fixedOffset = (selectedPage - 1) * FORUM_TRASH_PAGE_SIZE
            if (fixedOffset != initialOffset) {
                fetched = MdtStorage.listDeletedForumPostsPaged(fixedOffset, FORUM_TRASH_PAGE_SIZE)
            }
            fetched to loadForumDeletedMetaBatch(fetched.items.map { it.id })
        }
        val totalPages = maxOf(1, (page.total + FORUM_TRASH_PAGE_SIZE - 1) / FORUM_TRASH_PAGE_SIZE)
        title = "帖子回收站"

        ui {
            val openActs = page.items.associate { post ->
                post.id to action("trash_open_${post.id}") {
                    selectedPostId = post.id
                    selfModal.refresh()
                }
            }
            val prevAct = action("trash_prev") {
                if (selectedPage > 1) {
                    selectedPage -= 1
                    selfModal.refresh()
                }
            }
            val nextAct = action("trash_next") {
                if (selectedPage < totalPages) {
                    selectedPage += 1
                    selfModal.refresh()
                }
            }
            val openBoardAct = action("trash_open_board") {
                outcome = outcome.copy(openBoard = true)
                selfModal.close()
            }

            responsivePaneModal(
                desktopWidth = 600f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 640,
                margin = 14f,
            ) { innerW ->
                accentGroupHeading(
                    text = "仅 4级/admin 可恢复或彻底删除",
                    accentColor = MenuV4Theme.WARNING,
                    textColor = MenuV4Theme.TEXT_SECONDARY,
                    rightHint = "共 ${page.total} 条",
                    padTop = 0f,
                    padBottom = 6f,
                )
                row()
                if (page.items.isEmpty()) {
                    emptyState(
                        message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "回收站为空"),
                        icon = "trash",
                        cell = { growX(); padTop(4f); padBottom(4f) },
                    )
                } else {
                    pane(style = "smallPane", align = "top", cell = { growX(); height(330f) }) {
                        table(align = "top", cell = { width(innerW); align("top") }) {
                            page.items.forEachIndexed { idx, post ->
                                if (idx > 0) row()
                                val meta = metaMap[post.id] ?: ForumDeletedMeta("未知", "未填写", "未知时间")
                                buttonTable(
                                    style = "flatBordert",
                                    margin = 8f,
                                    action = openActs[post.id],
                                    cell = { growX(); padBottom(5f) },
                                ) {
                                    table(align = "left", cell = { growX() }) {
                                        table(align = "left", cell = { growX(); padBottom(2f) }) {
                                            monoLabel("#${post.id}", color = MenuV4Theme.WARNING, cell = { padRight(6f) })
                                            label("[white]${compactLine(post.title, 26)}[]", align = "left", wrap = true, cell = { growX() })
                                        }
                                        row()
                                        label(
                                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "删除者:${meta.by} · ${meta.at} · ${compactLine(meta.reason, 22)}"),
                                            align = "left",
                                            wrap = true,
                                            cell = { growX() },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    row()
                    pagerBar(page = selectedPage, totalPages = totalPages, onPrev = prevAct, onNext = nextAct, cell = { growX(); padTop(4f) })
                }
                if (standalone) {
                    row()
                    iconTextButton(
                        text = "进入帖子社区",
                        icon = "left",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        action = openBoardAct,
                        cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_COMPACT); padTop(6f) },
                    )
                }
            }
        }
    }

    if (standalone) {
        if (outcome.openPostId != null) {
            openForumPost(player, outcome.openPostId!!, outcome.openSectionCode)
        } else if (outcome.openBoard) {
            openForumBoard(player)
        }
    }
    return outcome
}

private suspend fun openDeleteForumPostModal(player: Player, postId: Int): Boolean {
    if (!ensureForumEnabled(player)) return false
    if (!canManageForum(player)) {
        player.sendMessage("[red]权限不足：只有3+级玩家与管理员可以删除帖子。")
        return false
    }
    val post = db { forumPostCached(postId) } ?: run {
        player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
        return false
    }
    val isProtected = db { post.id in protectedForumPostIdsCached() }
    if (isProtected && !canAdminForum(player)) {
        player.sendMessage("[red]此帖子已被4级/admin设置保护锁，只有4级/admin可以删除。")
        return false
    }
    db { canDeleteForumNow(player) }?.let {
        player.sendMessage(it)
        return false
    }

    var draftReason = ""
    var errorMsg: String? = null
    var deleted = false

    MenuV4.openModal(
        player = player,
        title = "确认删除帖子",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.CONFIRM,
    ) {
        val selfModal = this
        ui {
            val confirmAct = action("forum_del_confirm") { res ->
                val reason = res.string("forum_del_reason")?.trim().orEmpty().take(80)
                if (reason.isEmpty()) {
                    draftReason = ""
                    errorMsg = "请输入删除理由（必填，最多 80 字）。"
                    selfModal.refresh()
                }
                val limitErr = db { canDeleteForumNow(player) }
                if (limitErr != null) {
                    player.sendMessage(limitErr)
                    selfModal.close()
                    return@action
                }
                val actorName = player.plainName()
                if (db { MdtStorage.softDeleteForumPost(post.id) }) {
                    db {
                        recordForumDelete(player)
                        saveForumDeletedMeta(post.id, actorName, reason)
                        appendForumPostHistory(actorName, "删除", post.id, post.title)
                    }
                    clearForumCache()
                    player.sendMessage("[green]已将帖子移入回收站")
                    deleted = true
                } else {
                    player.sendMessage("[yellow]删除失败或帖子不存在")
                }
                selfModal.close()
            }
            val cancelAct = action("forum_del_cancel") {
                player.sendMessage("[yellow]已取消删除")
                selfModal.close()
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                margin = 14f,
            ) {
                label(
                    text = "[scarlet]确认删除帖子：[white]#${post.id} ${compactLine(post.title, 32)}[]？\n[lightgray]帖子会进入回收站，4级/admin可恢复或彻底删除。",
                    align = "center",
                    wrap = true,
                    cell = { growX(); padBottom(10f) },
                )
                row()
                accentGroupHeading(
                    text = "删除理由（必填，最多 80 字）",
                    accentColor = MenuV4Theme.DANGER,
                    textColor = MenuV4Theme.TEXT_SECONDARY,
                    padTop = 2f,
                    padBottom = 3f,
                )
                row()
                field(
                    id = "forum_del_reason",
                    text = draftReason,
                    hint = "请输入删除理由...",
                    maxLength = 80,
                    style = "defaultField",
                    onEnter = confirmAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(4f) },
                )
                if (errorMsg != null) {
                    row()
                    label("[yellow]$errorMsg[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                }
                row()
                table(cell = { growX(); padTop(8f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认删除"),
                        icon = "trash",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.DANGER,
                        style = "flatBordert",
                        action = confirmAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }

    return deleted
}

private suspend fun confirmPurgeForumPost(player: Player, postId: Int): Boolean {
    if (!ensureForumEnabled(player)) return false
    if (!canAdminForum(player)) {
        player.sendMessage("[red]权限不足：只有4级/admin可以彻底删除帖子。")
        return false
    }
    val post = db { MdtStorage.getForumPostAnyStatus(postId) } ?: run {
        player.sendMessage("[yellow]帖子不存在：#$postId")
        return false
    }
    val confirmed = MenuV4.confirm(
        player = player,
        title = "彻底删除帖子",
        message = "[scarlet]确认彻底删除帖子：[white]#${post.id} ${post.title}[]？\n[lightgray]此操作会删除帖子和评论，无法从回收站恢复。",
        confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认彻底删除"),
        cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
        confirmIcon = "trash",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
    )
    if (!confirmed) return false
    return if (db { MdtStorage.purgeForumPost(post.id) }) {
        val actorName = player.plainName()
        db {
            clearForumDeletedMeta(post.id)
            appendForumPostHistory(actorName, "彻底删除", post.id, post.title)
        }
        clearForumCache()
        player.sendMessage("[green]已彻底删除帖子")
        true
    } else {
        player.sendMessage("[yellow]彻底删除失败")
        false
    }
}

private suspend fun openForumSectionManageModal(
    player: Player,
    initialPage: Int = 1,
    standalone: Boolean = false,
): SectionManageOutcome {
    if (!ensureForumEnabled(player)) return SectionManageOutcome()
    if (!canManageForum(player)) {
        player.sendMessage("[red]权限不足：只有3+级玩家与管理员可以管理帖子分区。")
        return SectionManageOutcome()
    }

    var mode = "list"
    var selectedPage = initialPage.coerceAtLeast(1)
    var selectedCode: String? = null
    var formFixedCode: String? = null
    var formCode = ""
    var formName = ""
    var formDesc = ""
    var formError: String? = null
    var outcome = SectionManageOutcome()

    MenuV4.openModal(
        player = player,
        title = "帖子分区管理",
        timeout = FORUM_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        val detailSection = if (mode == "detail") {
            val targetCode = selectedCode
            val loaded = targetCode?.let { db { forumSectionCachedOrNull(it) } }
            if (loaded == null) {
                if (targetCode != null) player.sendMessage("[yellow]分区不存在：$targetCode")
                mode = "list"
            }
            loaded
        } else {
            null
        }
        when {
            mode == "detail" && detailSection != null -> {
                val section = detailSection
                title = "分区管理：${section.name}"
                ui {
                    val editAct = action("sec_detail_edit") {
                        formFixedCode = section.code
                        formCode = section.code
                        formName = section.name
                        formDesc = section.description
                        formError = null
                        mode = "form"
                        selfModal.refresh()
                    }
                    val openAct = action("sec_detail_open") {
                        outcome = outcome.copy(openSectionCode = section.code)
                        selfModal.close()
                    }
                    val backAct = action("sec_detail_back") {
                        mode = "list"
                        selfModal.refresh()
                    }
                    responsiveModal(
                        desktopWidth = 520f,
                        compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                        breakpoint = 560,
                        margin = 14f,
                    ) {
                        table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX(); padBottom(10f) }) {
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label("[white]${section.name}[]", align = "left", cell = { growX() })
                                monoLabel(MenuV4Theme.stripColorMarkup(section.code), color = MenuV4Theme.INFO, align = "right")
                            }
                            row()
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "排序权重：${section.sortOrder}  ·  状态：${if (section.enabled) "启用" else "停用"}"),
                                align = "left",
                                cell = { growX(); padBottom(6f) },
                            )
                            row()
                            divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 2f)
                            row()
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, section.description.ifBlank { "暂无介绍" }),
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(4f) },
                            )
                        }
                        row()
                        table(cell = { growX(); padBottom(5f) }) {
                            defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "修改名称/介绍"),
                                icon = "edit",
                                iconSize = 18f,
                                iconGap = 6f,
                                iconColor = MenuV4Theme.ACCENT,
                                style = "flatBordert",
                                action = editAct,
                            )
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.INFO, "打开分区"),
                                icon = "chat",
                                iconSize = 18f,
                                iconGap = 6f,
                                iconColor = MenuV4Theme.INFO,
                                style = "flatBordert",
                                action = openAct,
                            )
                        }
                        row()
                        iconTextButton(
                            text = "返回分区列表",
                            icon = "left",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            action = backAct,
                            cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_COMPACT) },
                        )
                    }
                }
            }

            mode == "form" -> {
                val fixedCode = formFixedCode
                title = if (fixedCode == null) "新增帖子分区" else "编辑分区：$fixedCode"
                ui {
                    val saveAct = action("sec_form_save") { res ->
                        val rawCode = if (fixedCode != null) fixedCode else res.string("sec_code")?.trim().orEmpty()
                        val rawName = res.string("sec_name")?.trim().orEmpty()
                        val rawDesc = res.string("sec_desc")?.trim().orEmpty()
                        formCode = rawCode
                        formName = rawName
                        formDesc = rawDesc
                        val normalized = fixedCode ?: normalizeSectionCode(rawCode)
                        if (normalized == null) {
                            formError = "分区 code 格式错误：仅允许英文小写、数字、_、-，最长 $FORUM_MAX_SECTION_CODE_LENGTH 字符。"
                            selfModal.refresh()
                        }
                        if (rawName.isEmpty()) {
                            formError = "请输入分区显示名称（最多 $FORUM_MAX_SECTION_NAME_LENGTH 字）。"
                            selfModal.refresh()
                        }
                        if (rawDesc.isEmpty()) {
                            formError = "请输入分区介绍（最多 $FORUM_MAX_SECTION_DESCRIPTION_LENGTH 字）。"
                            selfModal.refresh()
                        }
                        val existing = fixedCode?.let { db { forumSectionCachedOrNull(it) } }
                        val sortOrder = existing?.sortOrder
                            ?: ((db { forumSectionsCached(includeDisabled = true).map { it.sortOrder }.maxOrNull() } ?: 90) + 10)
                        val fixedName = rawName.take(FORUM_MAX_SECTION_NAME_LENGTH)
                        val fixedDescription = rawDesc.take(FORUM_MAX_SECTION_DESCRIPTION_LENGTH)
                        val ok = db {
                            MdtStorage.upsertForumSection(
                                normalized,
                                fixedName,
                                fixedDescription,
                                sortOrder,
                                true,
                            )
                        }
                        if (ok) {
                            clearForumCache()
                            outcome = outcome.copy(changed = true)
                            player.sendMessage("[green]已保存分区：[white]$rawName")
                            selectedCode = normalized
                            formError = null
                            mode = "detail"
                        } else {
                            player.sendMessage("[red]保存分区失败")
                            formError = "保存分区失败，请稍后重试。"
                        }
                        selfModal.refresh()
                    }
                    val cancelAct = action("sec_form_cancel") {
                        formError = null
                        mode = if (fixedCode != null) "detail" else "list"
                        selfModal.refresh()
                    }

                    responsiveModal(
                        desktopWidth = 540f,
                        compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                        breakpoint = 580,
                        margin = 14f,
                    ) {
                        accentGroupHeading(
                            text = "分区 Code（英文小写 / 数字 / _ / -）",
                            accentColor = MenuV4Theme.INFO,
                            textColor = MenuV4Theme.TEXT_SECONDARY,
                            padTop = 0f,
                            padBottom = 3f,
                        )
                        row()
                        if (fixedCode != null) {
                            table(background = MenuV4Theme.SURFACE_INSET, margin = 9f, align = "left", cell = { growX(); padBottom(6f) }) {
                                monoLabel(MenuV4Theme.stripColorMarkup(fixedCode), color = MenuV4Theme.TEXT_PRIMARY, align = "left")
                            }
                        } else {
                            field(
                                id = "sec_code",
                                text = formCode,
                                hint = "例如：guide 或 maps",
                                maxLength = FORUM_MAX_SECTION_CODE_LENGTH,
                                style = "defaultField",
                                cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                            )
                        }
                        row()
                        accentGroupHeading(
                            text = "显示名称（最多 $FORUM_MAX_SECTION_NAME_LENGTH 字）",
                            accentColor = MenuV4Theme.ACCENT,
                            textColor = MenuV4Theme.TEXT_SECONDARY,
                            padTop = 2f,
                            padBottom = 3f,
                        )
                        row()
                        field(
                            id = "sec_name",
                            text = formName,
                            hint = "请输入分区名称...",
                            maxLength = FORUM_MAX_SECTION_NAME_LENGTH,
                            style = "defaultField",
                            cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                        )
                        row()
                        accentGroupHeading(
                            text = "分区介绍（最多 $FORUM_MAX_SECTION_DESCRIPTION_LENGTH 字）",
                            accentColor = MenuV4Theme.ACCENT,
                            textColor = MenuV4Theme.TEXT_SECONDARY,
                            padTop = 2f,
                            padBottom = 3f,
                        )
                        row()
                        field(
                            id = "sec_desc",
                            text = formDesc,
                            hint = "请输入分区简要说明...",
                            maxLength = FORUM_MAX_SECTION_DESCRIPTION_LENGTH,
                            style = "defaultField",
                            onEnter = saveAct,
                            cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(4f) },
                        )
                        if (formError != null) {
                            row()
                            label("[yellow]$formError[]", align = "left", wrap = true, cell = { growX(); padTop(2f); padBottom(4f) })
                        }
                        row()
                        table(cell = { growX(); padTop(8f) }) {
                            defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "保存分区"),
                                icon = "ok",
                                iconSize = 18f,
                                iconGap = 6f,
                                iconColor = MenuV4Theme.SUCCESS,
                                style = "flatBordert",
                                action = saveAct,
                            )
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                                icon = "cancel",
                                iconSize = 18f,
                                iconGap = 6f,
                                iconColor = MenuV4Theme.TEXT_SECONDARY,
                                style = "flatBordert",
                                action = cancelAct,
                            )
                        }
                    }
                }
            }

            else -> {
                val sections = db { forumSectionsCached(includeDisabled = true) }
                val totalPages = maxOf(1, (sections.size + FORUM_SECTION_LIST_PAGE_SIZE - 1) / FORUM_SECTION_LIST_PAGE_SIZE)
                selectedPage = selectedPage.coerceIn(1, totalPages)
                val pageItems = sections.drop((selectedPage - 1) * FORUM_SECTION_LIST_PAGE_SIZE).take(FORUM_SECTION_LIST_PAGE_SIZE)
                title = "帖子分区管理"

                ui {
                    val openActs = pageItems.associate { sec ->
                        sec.code to action("sec_mgr_open_${sec.code}") {
                            selectedCode = sec.code
                            mode = "detail"
                            selfModal.refresh()
                        }
                    }
                    val prevAct = action("sec_mgr_prev") {
                        if (selectedPage > 1) {
                            selectedPage -= 1
                            selfModal.refresh()
                        }
                    }
                    val nextAct = action("sec_mgr_next") {
                        if (selectedPage < totalPages) {
                            selectedPage += 1
                            selfModal.refresh()
                        }
                    }
                    val addAct = action("sec_mgr_add") {
                        formFixedCode = null
                        formCode = ""
                        formName = ""
                        formDesc = ""
                        formError = null
                        mode = "form"
                        selfModal.refresh()
                    }
                    val openBoardAct = action("sec_mgr_board") {
                        outcome = outcome.copy(openBoard = true)
                        selfModal.close()
                    }

                    responsivePaneModal(
                        desktopWidth = 580f,
                        compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                        breakpoint = 620,
                        margin = 14f,
                    ) { innerW ->
                        accentGroupHeading(
                            text = "3+级与管理员可新增或编辑分区",
                            accentColor = MenuV4Theme.ACCENT,
                            textColor = MenuV4Theme.TEXT_SECONDARY,
                            rightHint = "共 ${sections.size} 个",
                            padTop = 0f,
                            padBottom = 6f,
                        )
                        row()
                        pane(style = "smallPane", align = "top", cell = { growX(); height(330f) }) {
                            table(align = "top", cell = { width(innerW); align("top") }) {
                                pageItems.forEachIndexed { idx, sec ->
                                    if (idx > 0) row()
                                    buttonTable(
                                        style = "flatBordert",
                                        margin = 8f,
                                        action = openActs[sec.code],
                                        cell = { growX(); padBottom(5f) },
                                    ) {
                                        table(align = "left", cell = { growX() }) {
                                            table(align = "left", cell = { growX(); padBottom(2f) }) {
                                                label(MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, sec.name), align = "left", cell = { padRight(6f) })
                                                if (!sec.enabled) {
                                                    pillTag(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "停用"), MenuV4Theme.PILL_MUTED_BG, padH = 5f, padV = 1f)
                                                }
                                                space(growX = true)
                                                monoLabel(MenuV4Theme.stripColorMarkup(sec.code), color = MenuV4Theme.TEXT_MUTED, align = "right")
                                            }
                                            row()
                                            label(
                                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, compactLine(sec.description, 32)),
                                                align = "left",
                                                wrap = true,
                                                cell = { growX() },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (totalPages > 1) {
                            row()
                            pagerBar(page = selectedPage, totalPages = totalPages, onPrev = prevAct, onNext = nextAct, cell = { growX(); padTop(4f) })
                        }
                        row()
                        if (standalone) {
                            table(cell = { growX(); padTop(6f) }) {
                                defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "新增分区"),
                                    icon = "add",
                                    iconSize = 18f,
                                    iconGap = 6f,
                                    iconColor = MenuV4Theme.SUCCESS,
                                    style = "flatBordert",
                                    action = addAct,
                                )
                                iconTextButton(
                                    text = "进入帖子社区",
                                    icon = "left",
                                    iconSize = 18f,
                                    iconGap = 6f,
                                    iconColor = MenuV4Theme.ACCENT_SOFT,
                                    style = "flatBordert",
                                    action = openBoardAct,
                                )
                            }
                        } else {
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "新增分区"),
                                icon = "add",
                                iconSize = 18f,
                                iconGap = 6f,
                                iconColor = MenuV4Theme.SUCCESS,
                                style = "flatBordert",
                                action = addAct,
                                cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_COMPACT); padTop(6f) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (standalone) {
        when {
            outcome.openSectionCode != null -> openForumBoard(player, outcome.openSectionCode!!)
            outcome.openBoard -> openForumBoard(player)
        }
    }
    return outcome
}

private suspend fun shareForumPostToChat(
    player: Player,
    postId: Int,
    sectionCode: String = "all",
    reopenPost: Boolean = true,
) {
    if (!ensureForumEnabled(player)) return
    val post = db { forumPostCached(postId) } ?: run {
        player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
        if (reopenPost) openForumBoard(player, sectionCode)
        return
    }
    if (!canViewForumSection(player, post.sectionCode)) {
        player.sendMessage(deniedSectionMessage(post.sectionCode))
        if (reopenPost) openForumBoard(player, "all")
        return
    }
    val section = db { forumSectionOrDefaultCached(post.sectionCode) }
    val message = "[cyan][帖子分享] [white]{player.name}[cyan] 分享了帖子 [gold]#{id} {title}[cyan]（{section}）。[gray]输入 [gold]/posts {id}[] 快速打开。".with(
        "player" to player,
        "id" to post.id,
        "title" to compactLine(post.title, 36),
        "section" to section.name,
    )
    val receivers = Groups.player.filter { canViewForumSection(it, post.sectionCode) }
    receivers.forEach { it.sendMessage(message) }
    val feedback = "[green]已分享到聊天栏：/posts ${post.id} [gray](${receivers.size}名可查看玩家可见)"
    player.sendMessage(feedback)
    if (!reopenPost) {
        MenuV4Toast.info(player, "[green]已分享帖子 #${post.id} (${receivers.size}人可见)", 2.5f)
    } else {
        openForumPost(player, post.id, sectionCode)
    }
}

private suspend fun createForumPostFlow(
    player: Player,
    sectionCode: String = "all",
    listPage: Int = 1,
    fromQuery: String = "",
) {
    if (!ensureForumEnabled(player)) return
    if (!canUseForum(player)) {
        player.sendMessage("[yellow]等级不足：1级及以上玩家才能发布帖子。")
        return
    }
    val section = db { forumSectionOrDefaultCached(sectionCode) }
    if (!canViewForumSection(player, section.code)) {
        player.sendMessage(deniedSectionMessage(section.code))
        openForumBoard(player, "all")
        return
    }
    val todayStart = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant()
    val uid = playerUid(player)
    val authorName = player.plainName()
    val manager = canManageForum(player)
    val todayPosts = db { MdtStorage.countForumPostsByAuthorSince(uid, todayStart) }
    if (todayPosts >= FORUM_DAILY_POST_LIMIT && !manager) {
        player.sendMessage("[yellow]你今天发布的帖子已达上限：$FORUM_DAILY_POST_LIMIT")
        openForumBoard(player, section.code, listPage, fromQuery)
        return
    }
    val postTitle = askForumText(player, "发布帖子 - ${section.name}", "请输入帖子标题，最多${FORUM_MAX_TITLE_LENGTH}字。", limit = FORUM_MAX_TITLE_LENGTH)
    if (postTitle == null) {
        player.sendMessage("[yellow]已取消发帖")
        openForumBoard(player, section.code, listPage, fromQuery)
        return
    }
    val body = askForumText(
        player,
        "发布帖子 - 正文",
        "请输入帖子正文，最多${FORUM_MAX_BODY_LENGTH}字。\n支持 #/## 标题、- 列表、> 引用、**重点**、--- 分割线；可用 \\n 或 | 快速换行。",
        limit = FORUM_MAX_BODY_LENGTH,
    )
    if (body == null) {
        player.sendMessage("[yellow]已取消发帖")
        openForumBoard(player, section.code, listPage, fromQuery)
        return
    }
    val normalizedBody = MdtTextFormat.normalizeMultilineInput(body).take(FORUM_MAX_BODY_LENGTH)
    val post = db { MdtStorage.createForumPost(section.code, uid, authorName, postTitle.take(FORUM_MAX_TITLE_LENGTH), normalizedBody) }
    if (post == null) {
        player.sendMessage("[red]发帖失败：标题或正文为空")
        openForumBoard(player, section.code, listPage, fromQuery)
        return
    }
    clearForumCache()
    launch { ForumPostCreatedEvent(uid, post.id).emitAsync() }
    player.sendMessage("[green]已发布帖子：[white]#${post.id} ${post.title}")
    openForumPost(player, post.id, section.code)
}

private suspend fun createForumCommentFlow(
    player: Player,
    postId: Int,
    sectionCode: String = "all",
    bodyPage: Int = 1,
    listPage: Int = 1,
    fromQuery: String = "",
) {
    if (!ensureForumEnabled(player)) return
    if (!canUseForum(player)) {
        player.sendMessage("[yellow]等级不足：1级及以上玩家才能评论。")
        return
    }
    val post = db { forumPostCached(postId) } ?: run {
        player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
        openForumBoard(player, sectionCode, listPage, fromQuery)
        return
    }
    if (!canViewForumSection(player, post.sectionCode)) {
        player.sendMessage(deniedSectionMessage(post.sectionCode))
        openForumBoard(player, "all")
        return
    }
    val body = askForumText(
        player,
        "发布评论",
        "评论帖子：${post.title}\n最多${FORUM_MAX_COMMENT_LENGTH}字。支持 **重点**、`代码`、\\n 或 | 换行。",
        limit = FORUM_MAX_COMMENT_LENGTH,
    )
    if (body == null) {
        player.sendMessage("[yellow]已取消评论")
        openForumPost(player, post.id, sectionCode, initialPage = bodyPage, listPage = listPage, fromQuery = fromQuery)
        return
    }
    val uid = playerUid(player)
    val authorName = player.plainName()
    val normalizedBody = MdtTextFormat.normalizeMultilineInput(body).take(FORUM_MAX_COMMENT_LENGTH)
    val comment = db { MdtStorage.createForumComment(post.id, uid, authorName, normalizedBody) }
    if (comment == null) {
        player.sendMessage("[red]评论失败：帖子不存在或内容为空")
        openForumPost(player, post.id, sectionCode, initialPage = bodyPage, listPage = listPage, fromQuery = fromQuery)
        return
    }
    clearForumCache()
    player.sendMessage("[green]已发布评论")
    openForumPost(player, post.id, sectionCode, initialPage = bodyPage, listPage = listPage, jumpToLastComment = true, fromQuery = fromQuery)
}

private suspend fun editForumPostFlow(
    player: Player,
    postId: Int,
    sectionCode: String = "all",
    listPage: Int = 1,
    fromQuery: String = "",
) {
    if (!ensureForumEnabled(player)) return
    val post = db { forumPostCached(postId) } ?: run {
        player.sendMessage("[yellow]帖子不存在或已被删除：#$postId")
        openForumBoard(player, sectionCode, listPage, fromQuery)
        return
    }
    if (!canViewForumSection(player, post.sectionCode)) {
        player.sendMessage(deniedSectionMessage(post.sectionCode))
        openForumBoard(player, "all")
        return
    }
    val isProtected = db { post.id in protectedForumPostIdsCached() }
    if (!canEditForumPost(player, post, isProtected)) {
        player.sendMessage(
            if (isProtected) "[red]此帖子已被4级/admin设置保护锁，只有4级/admin可以修改。"
            else "[red]权限不足：只有帖子作者、3+级玩家与管理员可以修改帖子。"
        )
        openForumPost(player, post.id, sectionCode, listPage = listPage, fromQuery = fromQuery)
        return
    }
    val postTitle = askForumText(player, "修改帖子标题", "当前标题：${post.title}", default = post.title, limit = FORUM_MAX_TITLE_LENGTH)
    if (postTitle == null) {
        player.sendMessage("[yellow]已取消修改")
        openForumPost(player, post.id, sectionCode, listPage = listPage, fromQuery = fromQuery)
        return
    }
    val body = askForumText(
        player,
        "修改帖子正文",
        "请输入新的帖子正文。\n支持 #/## 标题、- 列表、> 引用、**重点**、--- 分割线；可用 \\n 或 | 快速换行。",
        default = post.body,
        limit = FORUM_MAX_BODY_LENGTH,
    )
    if (body == null) {
        player.sendMessage("[yellow]已取消修改")
        openForumPost(player, post.id, sectionCode, listPage = listPage, fromQuery = fromQuery)
        return
    }
    val normalizedBody = MdtTextFormat.normalizeMultilineInput(body).take(FORUM_MAX_BODY_LENGTH)
    val fixedTitle = postTitle.take(FORUM_MAX_TITLE_LENGTH)
    if (db { MdtStorage.updateForumPost(post.id, fixedTitle, normalizedBody) }) {
        val actorName = player.plainName()
        db { appendForumPostHistory(actorName, "修改", post.id, fixedTitle) }
        clearForumCache()
        player.sendMessage("[green]已修改帖子")
    } else {
        player.sendMessage("[red]修改失败")
    }
    openForumPost(player, post.id, sectionCode, listPage = listPage, fromQuery = fromQuery)
}

onEnable {
    // DBApi 的建表可能晚于业务脚本 onEnable。这里延迟执行，避免启动阶段查询尚未创建的表导致脚本卸载。
    launch(Dispatchers.IO) {
        delay(5_000)
        ensureDefaultForumSections()
        runCatching { MdtStorage.ensureForumStatsInitialized() }.onFailure {
            logger.warning("[MDT帖子系统] 初始化帖子统计失败，可能是数据库表尚未完成创建：${it.message}")
        }
        cleanupForumPostsIfNeeded(force = true)
    }
}

command("posts", "打开帖子列表") {
    aliases = listOf("post", "forum", "帖子", "帖子列表")
    usage = "[帖子ID|分区code|new|share <帖子ID>|history|trash|admin|lock <帖子ID>|unlock <帖子ID>|protect <帖子ID>|unprotect <帖子ID>|restore <帖子ID>|purge <帖子ID>]"
    attr(ClientOnly)
    body {
        val player = player!!
        if (!ensureForumEnabled(player)) return@body
        when (val sub = arg.firstOrNull()) {
            null -> openForumBoard(player)
            "new", "add", "发布", "发帖" -> createForumPostFlow(player)
            "share", "分享" -> {
                val id = arg.getOrNull(1)?.toIntOrNull() ?: replyUsage()
                shareForumPostToChat(player, id)
            }
            "history", "log", "变更", "最近变更", "记录" -> openForumPostHistoryModal(player, standalone = true)
            "trash", "回收站" -> openForumTrashModal(player, standalone = true)
            "admin", "manage", "管理", "分区管理" -> openForumSectionManageModal(player, standalone = true)
            "lock", "锁定" -> {
                if (!canManageForum(player)) returnReply("[red]权限不足：只有3+级玩家与管理员可以锁定帖子。".with())
                val id = arg.getOrNull(1)?.toIntOrNull() ?: replyUsage()
                if (db { MdtStorage.setForumPostLocked(id, true) }) {
                    clearForumCache()
                    reply("[green]已锁定帖子 #[white]$id[green]，自动清理不会删除它。".with())
                } else {
                    reply("[yellow]未找到可锁定的帖子 #[white]$id".with())
                }
            }
            "unlock", "解锁", "解除锁定" -> {
                if (!canManageForum(player)) returnReply("[red]权限不足：只有3+级玩家与管理员可以解锁帖子。".with())
                val id = arg.getOrNull(1)?.toIntOrNull() ?: replyUsage()
                if (db { MdtStorage.setForumPostLocked(id, false) }) {
                    clearForumCache()
                    reply("[green]已解除帖子 #[white]$id[green] 的自动清理锁定。".with())
                } else {
                    reply("[yellow]未找到可解锁的帖子 #[white]$id".with())
                }
            }
            "protect", "保护", "保护锁" -> {
                if (!canAdminForum(player)) returnReply("[red]权限不足：只有4级/admin可以设置帖子保护锁。".with())
                val id = arg.getOrNull(1)?.toIntOrNull() ?: replyUsage()
                if (db { MdtStorage.setForumPostProtected(id, true) }) {
                    clearForumCache()
                    reply("[green]已保护帖子 #[white]$id[green]，4级以下不可编辑/删除。".with())
                } else {
                    reply("[yellow]未找到可保护的帖子 #[white]$id".with())
                }
            }
            "unprotect", "解除保护", "取消保护" -> {
                if (!canAdminForum(player)) returnReply("[red]权限不足：只有4级/admin可以解除帖子保护锁。".with())
                val id = arg.getOrNull(1)?.toIntOrNull() ?: replyUsage()
                if (db { MdtStorage.setForumPostProtected(id, false) }) {
                    clearForumCache()
                    reply("[green]已解除帖子 #[white]$id[green] 的保护锁。".with())
                } else {
                    reply("[yellow]未找到可解除保护的帖子 #[white]$id".with())
                }
            }
            "restore", "恢复" -> {
                if (!canAdminForum(player)) returnReply("[red]权限不足：只有4级/admin可以恢复帖子。".with())
                val id = arg.getOrNull(1)?.toIntOrNull() ?: replyUsage()
                if (db { MdtStorage.restoreForumPost(id) }) {
                    db { clearForumDeletedMeta(id); appendForumPostHistory(player.plainName(), "恢复", id, "命令恢复") }
                    clearForumCache()
                    reply("[green]已恢复帖子 #[white]$id".with())
                } else {
                    reply("[yellow]恢复失败，帖子不存在或不在回收站。".with())
                }
            }
            "purge", "彻底删除" -> {
                if (!canAdminForum(player)) returnReply("[red]权限不足：只有4级/admin可以彻底删除帖子。".with())
                val id = arg.getOrNull(1)?.toIntOrNull() ?: replyUsage()
                val post = db { MdtStorage.getForumPostAnyStatus(id) }
                    ?: returnReply("[yellow]帖子不存在 #[white]$id".with())
                if (post.status != "deleted") returnReply("[yellow]只能彻底删除回收站中的帖子，请先普通删除到回收站。".with())
                confirmPurgeForumPost(player, id)
            }
            else -> {
                val id = sub.toIntOrNull()
                if (id != null) {
                    openForumPost(player, id)
                    return@body
                }
                val sectionCode = normalizeSectionCode(sub) ?: replyUsage()
                if (db { forumSectionCachedOrNull(sectionCode) } == null) {
                    returnReply("[yellow]未找到帖子或分区：$sub".with())
                }
                openForumBoard(player, sectionCode)
            }
        }
    }
}
