@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("coreMindustry/menu", "Wiki菜单")
@file:Depends("coreMindustry/utilTextInput", "Wiki文本输入")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")

package wayzer.user

import arc.util.Scaling
import cf.wayzer.placehold.PlaceHoldApi.with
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
import coreMindustry.lib.searchBar
import mindustry.gen.Groups
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.MdtTextFormat
import wayzer.lib.PlayerData
import wayzer.lib.isDatabaseFeatureEnabled
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

name = "MDT Wiki系统"

private val trustLevel = contextScript<TrustLevel>()
private val textInput = contextScript<coreMindustry.UtilTextInput>()

private val WIKI_SEEDED_KEY = "wiki.seeded.v1"
private val WIKI_COMPLIANCE_SEEDED_KEY = "wiki.compliance.seeded.v1"
private val WIKI_LIST_PAGE_SIZE = 8
private val WIKI_MANAGE_PAGE_SIZE = 6
// 双断点 responsiveListColumn 会序列化正文 2 份；单页同时限制字符与 UTF-8 字节数（5500B * 2 = 11000B），远离 32768B 解压上限。
private val WIKI_TEXT_PAGE_CHARS = 2000
private val WIKI_TEXT_PAGE_MAX_UTF8_BYTES = 5500
private val WIKI_PREVIEW_STORE_LENGTH = 60
private val WIKI_MAX_ID_LENGTH = 32
private val WIKI_MAX_TITLE_LENGTH = 60
private val WIKI_MAX_BODY_LENGTH = 6000
private val WIKI_MENU_TIMEOUT_MILLIS = 30 * 60_000
private val WIKI_EDIT_INPUT_TIMEOUT_MILLIS = 30 * 60_000
private val WIKI_HISTORY_LIMIT = 10
private val WIKI_DELETE_DAILY_LIMIT = 2
private val WIKI_DELETE_SHORT_LIMIT = 1
private val WIKI_DELETE_SHORT_WINDOW_MILLIS = 30 * 60_000L
private val WIKI_CACHE_TTL_MILLIS = 60_000L
private val WIKI_FILTER_ALL = "all"
private val WIKI_FILTER_PROTECTED = "protected"
private val WIKI_FILTER_OPEN = "open"
private val WIKI_HISTORY_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())
private val WIKI_ID_REGEX = Regex("[a-z0-9_-]+")

private data class WikiPage(
    val id: String,
    val title: String,
    val body: String,
    val updatedBy: String = "",
    val protected: Boolean = false,
    val deleted: Boolean = false,
    val deletedMeta: String? = null,
)

private data class WikiPageDetail(
    val page: WikiPage,
    val protected: Boolean,
    val lastEditMillis: Long?,
)

private data class WikiPageSummary(
    val id: String,
    val title: String,
    val preview: String,
    val bodyLength: Int,
    val updatedBy: String = "",
    val protected: Boolean = false,
)

private data class WikiSummaryPage(
    val items: List<WikiPageSummary>,
    val page: Int,
    val totalPage: Int,
    val total: Int,
    val allTotal: Int = total,
    val protectedTotal: Int = 0,
)

private data class WikiTrashEntry(
    val summary: WikiPageSummary,
    val deletedMeta: String,
)

private data class WikiTrashPage(
    val items: List<WikiTrashEntry>,
    val page: Int,
    val totalPage: Int,
    val total: Int,
)

private data class WikiEditRecord(
    val timeMillis: Long,
    val editorName: String,
    val action: String,
)

private data class WikiActionButton(
    val text: String,
    val icon: String,
    val iconColor: String,
    val action: MenuV4Action,
    val style: String = "flatBordert",
)

private enum class WikiModalKind {
    MANAGE,
    EDIT,
    HISTORY,
    FORMAT_HELP,
    TRASH,
    TRASH_DETAIL,
}

private data class WikiModalRoute(
    val kind: WikiModalKind,
    val id: String = "",
    val page: Int = 1,
    val fromManage: Boolean = false,
    val backRoute: WikiModalRoute? = null,
)

private data class WikiModalOutcome(
    var dataChanged: Boolean = false,
    var openMainPageId: String? = null,
    var openMainIndex: Boolean = false,
)

private val wikiSummaryPageCache: Cache<String, WikiSummaryPage> = CacheBuilder.newBuilder()
    .maximumSize(128)
    .expireAfterWrite(WIKI_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
private val wikiPageCache: Cache<String, WikiPage> = CacheBuilder.newBuilder()
    .maximumSize(256)
    .expireAfterWrite(WIKI_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
private val wikiHistoryCache: Cache<String, List<WikiEditRecord>> = CacheBuilder.newBuilder()
    .maximumSize(256)
    .expireAfterWrite(WIKI_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()

private fun wikiEnabled(): Boolean = isDatabaseFeatureEnabled(DatabaseFeature.Wiki)

private fun ensureWikiEnabled(player: Player): Boolean {
    if (wikiEnabled()) return true
    player.sendMessage("[yellow]Wiki系统已被关闭，请联系管理员。")
    return false
}

private suspend fun <T> db(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private fun clearWikiCache(id: String? = null) {
    if (id == null) {
        wikiSummaryPageCache.invalidateAll()
        wikiPageCache.invalidateAll()
        wikiHistoryCache.invalidateAll()
        return
    }
    val normalized = normalizeWikiId(id) ?: return
    wikiSummaryPageCache.invalidateAll()
    wikiPageCache.invalidate(normalized)
    wikiHistoryCache.invalidate(normalized)
}

private val initialWikiId = "linuxdo-guidelines"
private val initialWikiTitle = "linux do社区准则节选"
private val initialWikiBody = """
以真诚待人为荣，以虚伪欺人为耻；
以友善热心为荣，以傲慢冷漠为耻；
以团结协作为荣，以孤立对抗为耻；
以专业敬业为荣，以敷衍了事为耻。
总体原则
不可以傲慢。这是本论坛的氛围基调，哪怕你技术再牛，我们也不欢迎傲慢。
不可以搞破坏。这毫无疑问，任何可能导致论坛故障或死亡的行为，都不受欢迎。
不可以直接使用AI生成、润色内容。为维护中文互联网环境，此内容只接受截图发出！
具体细则
禁止内容
政治相关。我们不讨论、评价国家政策及国家领导人。若你在其他平台有此类负面发言，这里也不欢迎你。
血腥、暴力、赌博、毒品、涉黑相关。若你在其他平台有此类负面发言，这里也不欢迎你。
色情相关，包括擦边内容。
恶意引战内容。包括易对立话题。
诋毁、侮辱他人的内容。包括挂人带节奏。
谣言、欺诈、黑产类内容。
未明确标注的病毒、恶意软件及网页等。
恶意刷帖、垃圾信息攻击。包括自动发帖、内容无文字意义、滥用彩色文字、隐藏字符等。
为躲避机器审核进行链接特殊处理，包括但不限于：编码、转换/短链、加密、添/替字符、提供脚本/工具。
使用AI生成、润色的文字内容。如果要发，请截图发出。
违规的推广、引流内容。具体见下方细则。
主动私聊发送骚扰、广告相关内容。
社区聊天频道发送打卡类内容。
发布以上内容，发布者自行承担法律责任、道德风险，且最高可永久封禁社区账号。
总的来说，本着我为人人、人人为我的原则，真诚、友善地对待他人，不以一己私利为重，就不会有问题。希望你在这里玩得愉快！
——节选自L站社区准则，未修改内容
https://linux.do/guidelines
""".trimIndent()

private fun normalizeWikiId(input: String): String? {
    val id = input.trim().lowercase()
    if (id.isEmpty() || id.length > WIKI_MAX_ID_LENGTH) return null
    if (!WIKI_ID_REGEX.matches(id)) return null
    return id
}

private fun compactLine(text: String, limit: Int = 16): String =
    MdtTextFormat.plainPreview(text, limit)

private fun sanitizeHistoryField(text: String, limit: Int = 80): String =
    text.replace('\n', ' ')
        .replace('\r', ' ')
        .replace('|', ' ')
        .trim()
        .take(limit)
        .ifBlank { "未知" }

private fun makeHistoryLine(editorName: String?, action: String, atMillis: Long = System.currentTimeMillis()): String =
    "${atMillis}|${sanitizeHistoryField(editorName ?: "控制台")}|${sanitizeHistoryField(action, 24)}"

private fun parseWikiHistoryText(historyText: String): List<WikiEditRecord> =
    historyText.lineSequence()
        .mapNotNull { line ->
            val parts = line.split('|', limit = 3)
            if (parts.size != 3) return@mapNotNull null
            val timeMillis = parts[0].toLongOrNull() ?: return@mapNotNull null
            WikiEditRecord(timeMillis, parts[1], parts[2])
        }
        .take(WIKI_HISTORY_LIMIT)
        .toList()

private fun MdtStorage.WikiPageRecord.toWikiPage() = WikiPage(
    id = id,
    title = title,
    body = body,
    updatedBy = updatedBy,
    protected = protected,
    deleted = deleted,
    deletedMeta = deletedMeta,
)

private fun MdtStorage.WikiPageRecord.toWikiSummary(): WikiPageSummary =
    WikiPageSummary(
        id = id,
        title = title,
        preview = preview.ifBlank { compactLine(body, WIKI_PREVIEW_STORE_LENGTH) },
        bodyLength = if (bodyLength > 0) bodyLength else body.length,
        updatedBy = updatedBy,
        protected = protected,
    )

private fun readWikiHistoryCached(id: String): List<WikiEditRecord> {
    val normalized = normalizeWikiId(id) ?: return emptyList()
    wikiHistoryCache.getIfPresent(normalized)?.let { return it }
    val records = MdtStorage.getWikiPageRecord(normalized)?.let { parseWikiHistoryText(it.history) }.orEmpty()
    wikiHistoryCache.put(normalized, records)
    return records
}

private fun formatWikiHistory(records: List<WikiEditRecord>): String {
    if (records.isEmpty()) return MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无修改记录")
    return records.mapIndexed { index, record ->
        val time = WIKI_HISTORY_TIME_FORMATTER.format(Instant.ofEpochMilli(record.timeMillis))
        val prefix = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${index + 1}. $time")
        val editor = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, record.editorName)
        val act = MenuV4Theme.tint(MenuV4Theme.INFO, record.action)
        "$prefix  $editor  ·  $act"
    }.joinToString("\n")
}

private fun countWikiTrash(): Int =
    MdtStorage.listWikiPages(deleted = true, offset = 0, limit = 1).second

private fun setWikiProtected(id: String, protected: Boolean): Boolean {
    val normalized = normalizeWikiId(id) ?: return false
    val ok = MdtStorage.setWikiPageProtected(normalized, protected)
    if (ok) clearWikiCache(normalized)
    return ok
}

private fun isWikiProtected(id: String): Boolean =
    normalizeWikiId(id)?.let { getWikiPageCached(it)?.protected } == true

private fun formatWikiDeletedMeta(deletedMeta: String?): String {
    val parts = deletedMeta.orEmpty().split('|', limit = 3)
    val by = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "未知"
    val reason = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "未填写"
    val at = parts.getOrNull(2)?.toLongOrNull()
        ?.let { WIKI_HISTORY_TIME_FORMATTER.format(Instant.ofEpochMilli(it)) }
        ?: "未知时间"
    return MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "删除者：$by  ·  $at  ·  原因：$reason")
}

private fun safeSettingSuffix(text: String): String =
    java.lang.Integer.toUnsignedString(text.hashCode(), 36)

private fun wikiDeleteLimitKey(player: Player, scope: String): String =
    "wiki.delete.$scope.${safeSettingSuffix(PlayerData[player].id)}"

private fun canDeleteWikiNow(player: Player): String? {
    if (canAdminWiki(player)) return null
    val dailyKey = wikiDeleteLimitKey(player, "daily.${java.time.LocalDate.now()}")
    val bucket = System.currentTimeMillis() / WIKI_DELETE_SHORT_WINDOW_MILLIS
    val shortKey = wikiDeleteLimitKey(player, "short.$bucket")
    val daily = MdtStorage.getExpirableKv(dailyKey)?.toIntOrNull() ?: 0
    val short = MdtStorage.getExpirableKv(shortKey)?.toIntOrNull() ?: 0
    return when {
        daily >= WIKI_DELETE_DAILY_LIMIT -> "[red]今日删除Wiki次数已达上限：$WIKI_DELETE_DAILY_LIMIT。请联系4级/admin处理。"
        short >= WIKI_DELETE_SHORT_LIMIT -> "[red]短时间删除Wiki过多，请稍后再试或联系4级/admin处理。"
        else -> null
    }
}

private fun recordWikiDelete(player: Player) {
    if (canAdminWiki(player)) return
    val dailyKey = wikiDeleteLimitKey(player, "daily.${java.time.LocalDate.now()}")
    val bucket = System.currentTimeMillis() / WIKI_DELETE_SHORT_WINDOW_MILLIS
    val shortKey = wikiDeleteLimitKey(player, "short.$bucket")
    val now = Instant.now()
    MdtStorage.incrementExpirableIntCounter(dailyKey, now.plus(2, ChronoUnit.DAYS))
    MdtStorage.incrementExpirableIntCounter(shortKey, now.plus(2, ChronoUnit.HOURS))
}

private fun getWikiPage(id: String, allowDeleted: Boolean = false): WikiPage? {
    val normalized = normalizeWikiId(id) ?: return null
    val record = MdtStorage.getWikiPageRecord(normalized) ?: return null
    if (!allowDeleted && record.deleted) return null
    wikiHistoryCache.put(normalized, parseWikiHistoryText(record.history))
    return record.toWikiPage()
}

private fun getWikiPageCached(id: String, forceRefresh: Boolean = false): WikiPage? {
    val normalized = normalizeWikiId(id) ?: return null
    if (!forceRefresh) wikiPageCache.getIfPresent(normalized)?.let { return it }
    val page = getWikiPage(normalized, allowDeleted = false) ?: return null
    wikiPageCache.put(normalized, page)
    return page
}

private fun loadWikiPageDetail(id: String): WikiPageDetail? {
    val page = getWikiPageCached(id) ?: return null
    val lastEditMillis = readWikiHistoryCached(page.id).firstOrNull()?.timeMillis
    return WikiPageDetail(page, page.protected, lastEditMillis)
}

private fun filterProtectedArg(filterMode: String): Boolean? = when (filterMode) {
    WIKI_FILTER_PROTECTED -> true
    WIKI_FILTER_OPEN -> false
    else -> null
}

private fun listWikiSummariesPaged(
    requestPage: Int,
    pageSize: Int = WIKI_LIST_PAGE_SIZE,
    filterMode: String = WIKI_FILTER_ALL,
): WikiSummaryPage {
    val (allTotal, protectedTotal) = MdtStorage.countActiveWikiStats()
    val filterProtected = filterProtectedArg(filterMode)
    val initialTotal = when (filterProtected) {
        true -> protectedTotal
        false -> (allTotal - protectedTotal).coerceAtLeast(0)
        null -> allTotal
    }
    val totalPage = maxOf(1, (initialTotal + pageSize - 1) / pageSize)
    val page = requestPage.coerceIn(1, totalPage)
    val start = (page - 1) * pageSize
    val (records, total) = MdtStorage.listWikiPages(
        deleted = false,
        filterProtected = filterProtected,
        offset = start,
        limit = pageSize,
    )
    return WikiSummaryPage(records.map { it.toWikiSummary() }, page, maxOf(1, (total + pageSize - 1) / pageSize), total, allTotal, protectedTotal)
}

private fun listWikiSummariesPagedCached(
    requestPage: Int,
    pageSize: Int = WIKI_LIST_PAGE_SIZE,
    filterMode: String = WIKI_FILTER_ALL,
): WikiSummaryPage {
    val key = "$filterMode:$requestPage:$pageSize"
    wikiSummaryPageCache.getIfPresent(key)?.let { return it }
    val page = listWikiSummariesPaged(requestPage, pageSize, filterMode)
    wikiSummaryPageCache.put(key, page)
    wikiSummaryPageCache.put("$filterMode:${page.page}:$pageSize", page)
    return page
}

private fun queryWikiSummaries(
    requestPage: Int,
    pageSize: Int = WIKI_LIST_PAGE_SIZE,
    query: String = "",
    filterMode: String = WIKI_FILTER_ALL,
): WikiSummaryPage {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return listWikiSummariesPagedCached(requestPage, pageSize, filterMode)
    val (allTotal, protectedTotal) = MdtStorage.countActiveWikiStats()
    val matched = MdtStorage.listActiveWikiPageMetas(filterProtectedArg(filterMode)).mapNotNull { record ->
        val summary = record.toWikiSummary()
        val plainTitle = MenuV4Theme.stripColorMarkup(summary.title).lowercase()
        val hit = summary.id.contains(needle) ||
            plainTitle.contains(needle) ||
            summary.preview.lowercase().contains(needle) ||
            summary.updatedBy.lowercase().contains(needle)
        if (hit) summary else null
    }
    val total = matched.size
    val totalPage = maxOf(1, (total + pageSize - 1) / pageSize)
    val page = requestPage.coerceIn(1, totalPage)
    val start = (page - 1) * pageSize
    return WikiSummaryPage(matched.drop(start).take(pageSize), page, totalPage, total, allTotal, protectedTotal)
}

private fun listWikiTrashPaged(requestPage: Int, pageSize: Int = WIKI_MANAGE_PAGE_SIZE): WikiTrashPage {
    val (_, initialTotal) = MdtStorage.listWikiPages(deleted = true, offset = 0, limit = 1)
    val totalPage = maxOf(1, (initialTotal + pageSize - 1) / pageSize)
    val page = requestPage.coerceIn(1, totalPage)
    val start = (page - 1) * pageSize
    val (records, total) = MdtStorage.listWikiPages(deleted = true, offset = start, limit = pageSize)
    val items = records.map { record ->
        WikiTrashEntry(record.toWikiSummary(), formatWikiDeletedMeta(record.deletedMeta))
    }
    return WikiTrashPage(items, page, maxOf(1, (total + pageSize - 1) / pageSize), total)
}

private fun saveWikiPage(id: String, title: String, body: String, editorName: String?, action: String = "修改"): WikiPage? {
    val normalized = normalizeWikiId(id) ?: return null
    val normalizedTitle = title.replace('\n', ' ').replace('\r', ' ').trim().take(WIKI_MAX_TITLE_LENGTH)
    val normalizedBody = MdtTextFormat.normalizeMultilineInput(body).take(WIKI_MAX_BODY_LENGTH)
    val normalizedEditor = editorName?.takeIf { it.isNotBlank() } ?: "控制台"
    if (normalizedTitle.isBlank() || normalizedBody.isBlank()) return null

    val isNew = MdtStorage.getWikiPageRecord(normalized) == null
    val saved = MdtStorage.saveWikiPageRecord(
        id = normalized,
        title = normalizedTitle,
        body = normalizedBody,
        preview = MdtTextFormat.plainPreview(normalizedBody, WIKI_PREVIEW_STORE_LENGTH),
        updatedBy = normalizedEditor,
        historyEntryLine = makeHistoryLine(normalizedEditor, if (isNew) "新增" else action),
        historyLimit = WIKI_HISTORY_LIMIT,
    ) ?: return null
    clearWikiCache(normalized)
    return saved.toWikiPage()
}

private fun deleteWikiPage(id: String, actorName: String = "控制台", reason: String = "未填写"): Boolean {
    val normalized = normalizeWikiId(id) ?: return false
    val deletedMeta = "${sanitizeHistoryField(actorName, 48)}|${sanitizeHistoryField(reason, 160)}|${System.currentTimeMillis()}"
    val ok = MdtStorage.softDeleteWikiPage(
        id = normalized,
        deletedMeta = deletedMeta,
        historyEntryLine = makeHistoryLine(actorName, "删除"),
        historyLimit = WIKI_HISTORY_LIMIT,
    )
    if (ok) clearWikiCache(normalized)
    return ok
}

private fun restoreWikiPage(id: String): Boolean {
    val normalized = normalizeWikiId(id) ?: return false
    val ok = MdtStorage.restoreWikiPage(normalized, makeHistoryLine("系统", "恢复"), WIKI_HISTORY_LIMIT)
    if (ok) clearWikiCache(normalized)
    return ok
}

private fun purgeWikiPage(id: String): Boolean {
    val normalized = normalizeWikiId(id) ?: return false
    val ok = MdtStorage.purgeWikiPage(normalized)
    if (ok) clearWikiCache(normalized)
    return ok
}

private fun utf8ByteLength(text: String): Int = text.toByteArray(Charsets.UTF_8).size

private fun splitOverlongWikiLine(line: String): List<String> {
    val chunks = mutableListOf<String>()
    val buf = StringBuilder()
    var bytes = 0
    var i = 0
    while (i < line.length) {
        val tokenEnd = if (line[i] == '[') {
            val close = line.indexOf(']', i + 1)
            if (close in (i + 1)..(i + 20)) close + 1 else i + Character.charCount(line.codePointAt(i))
        } else {
            i + Character.charCount(line.codePointAt(i))
        }
        val token = line.substring(i, tokenEnd)
        val tokenBytes = utf8ByteLength(token)
        if (buf.isNotEmpty() && (buf.length + token.length > WIKI_TEXT_PAGE_CHARS || bytes + tokenBytes > WIKI_TEXT_PAGE_MAX_UTF8_BYTES)) {
            chunks += buf.toString()
            buf.clear()
            bytes = 0
        }
        buf.append(token)
        bytes += tokenBytes
        i = tokenEnd
    }
    if (buf.isNotEmpty()) chunks += buf.toString()
    return chunks
}

private fun splitWikiBody(body: String): List<String> {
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
        if (line.length > WIKI_TEXT_PAGE_CHARS || lineBytes > WIKI_TEXT_PAGE_MAX_UTF8_BYTES) {
            if (current.isNotEmpty()) flush()
            pages += splitOverlongWikiLine(line)
            return@forEach
        }
        if (line.isBlank() && current.isEmpty()) return@forEach
        val extraChars = if (current.isEmpty()) line.length else line.length + 1
        val extraBytes = if (current.isEmpty()) lineBytes else lineBytes + 1
        if (current.isNotEmpty() && (current.length + extraChars > WIKI_TEXT_PAGE_CHARS || currentBytes + extraBytes > WIKI_TEXT_PAGE_MAX_UTF8_BYTES)) {
            flush()
            if (line.isBlank()) return@forEach
        }
        if (current.isNotEmpty()) {
            current.append('\n')
            currentBytes += 1
        }
        current.append(line)
        currentBytes += lineBytes
    }
    flush()
    return pages.ifEmpty { listOf(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无内容")) }
}

private fun canManageWiki(player: Player): Boolean =
    with(trustLevel) { hasTrustLevel(player, "3+") }

private fun canAdminWiki(player: Player): Boolean =
    with(trustLevel) { isSeniorAdminOrHigher(player) }

private suspend fun askWikiText(
    player: Player,
    title: String,
    message: String,
    default: String = "",
    limit: Int = WIKI_MAX_BODY_LENGTH,
): String? {
    // 避免在 with(textInput) 的隐式接收者里直接读取脚本级变量。
    val timeoutMillis = WIKI_EDIT_INPUT_TIMEOUT_MILLIS
    return with(textInput) {
        textInput(player, title, message, default = default, lengthLimit = limit, timeoutMillis = timeoutMillis)
    }?.trim()?.takeIf { it.isNotEmpty() }
}

private fun UiContainerScope.wikiModalShell(
    desktopWidth: Float = 600f,
    compactWidth: Float = MenuV4Theme.WIDTH_MODAL_COMPACT,
    breakpoint: Int = 640,
    accentColor: String = MenuV4Theme.ACCENT,
    content: UiContainerScope.(innerWidth: Float) -> Unit,
) {
    val safeCompact = compactWidth.coerceAtMost(desktopWidth)
    fun UiContainerScope.emitBox(boxWidth: Float, padMargin: Float) {
        table(align = "top", cell = { width(boxWidth); pad(4f); align("center") }) {
            image("whiteui", height = 2f, scaling = Scaling.stretch, color = accentColor, cell = { growX(); height(2f) })
            row()
            table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = padMargin, align = "top", cell = { growX() }) {
                content((boxWidth - padMargin * 2f).coerceAtLeast(240f))
            }
        }
    }
    condition("width >= $breakpoint", align = "center", cell = { align("center") }) {
        emitBox(desktopWidth, 12f)
    }
    condition("width < $breakpoint", align = "center", cell = { align("center") }) {
        emitBox(safeCompact, 10f)
    }
}

private fun UiContainerScope.wikiTopBackRow(
    labelText: String,
    backAction: MenuV4Action,
    rightMonoText: String? = null,
) {
    table(cell = { growX(); padBottom(6f) }) {
        iconTextButton(
            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, labelText),
            icon = "left",
            iconSize = 18f,
            iconGap = 6f,
            iconColor = MenuV4Theme.ACCENT_SOFT,
            style = "flatBordert",
            padV = 4f,
            padH = 11f,
            action = backAction,
            cell = { height(36f); minWidth(104f) },
        )
        space(growX = true)
        if (!rightMonoText.isNullOrBlank()) {
            monoLabel(
                text = rightMonoText,
                color = MenuV4Theme.TEXT_MUTED,
                align = "right",
                cell = { padLeft(8f); align("right") },
            )
        }
    }
}

private fun UiContainerScope.wikiUniformButtonGrid(
    buttons: List<WikiActionButton>,
    padTop: Float = 6f,
) {
    if (buttons.isEmpty()) return
    table(cell = { growX(); padTop(padTop) }) {
        defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
        if (buttons.size == 1) {
            val item = buttons[0]
            iconTextButton(
                text = item.text,
                icon = item.icon,
                iconSize = 18f,
                iconGap = 7f,
                iconColor = item.iconColor,
                style = item.style,
                action = item.action,
            )
        } else {
            buttons.forEachIndexed { idx, item ->
                if (idx > 0 && idx % 2 == 0) row()
                iconTextButton(
                    text = item.text,
                    icon = item.icon,
                    iconSize = 18f,
                    iconGap = 7f,
                    iconColor = item.iconColor,
                    style = item.style,
                    action = item.action,
                )
            }
            if (buttons.size % 2 == 1) {
                space(growX = true)
            }
        }
    }
}

private fun UiContainerScope.wikiIndexCard(
    item: WikiPageSummary,
    previewLimit: Int,
    openAction: MenuV4Action,
) {
    val stripeColor = if (item.protected) MenuV4Theme.ACCENT else MenuV4Theme.DIVIDER_SUBTLE
    val titleColor = if (item.protected) MenuV4Theme.ACCENT_SOFT else MenuV4Theme.TEXT_PRIMARY
    buttonTable(
        style = "flatBordert",
        margin = 0f,
        action = openAction,
        cell = { growX(); minHeight(62f); padBottom(MenuV4Theme.ROW_GAP) },
    ) {
        image(
            region = "whiteui",
            width = 3f,
            scaling = Scaling.stretch,
            color = stripeColor,
            cell = { fillY() },
        )
        table(align = "left", cell = { growX(); pad(9f, 12f); align("left") }) {
            table(align = "left", cell = { growX() }) {
                if (item.protected) {
                    pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "锁定"),
                        bgColor = MenuV4Theme.PILL_ACCENT_BG,
                        accentBarColor = MenuV4Theme.ACCENT,
                        padH = 6f,
                        padV = 1f,
                        cell = { padRight(7f) },
                    )
                }
                label(
                    text = MenuV4Theme.tint(titleColor, item.title),
                    align = "left",
                    wrap = true,
                    cell = { growX() },
                )
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${item.bodyLength} 字"),
                    align = "right",
                    cell = { padLeft(10f); align("right") },
                )
            }
            row()
            label(
                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, compactLine(item.preview, previewLimit)),
                align = "left",
                wrap = true,
                cell = { growX(); padTop(3f) },
            )
            row()
            val metaText = buildString {
                append(item.id)
                if (item.updatedBy.isNotBlank()) append("  ·  更新：").append(item.updatedBy)
            }
            label(
                text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, metaText),
                align = "left",
                wrap = true,
                cell = { growX(); padTop(2f) },
            )
        }
    }
}

private fun UiContainerScope.wikiClosedBanner() {
    table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); pad(18f) }) {
        emptyState(
            message = "[yellow]Wiki 系统已被关闭，请联系管理员。",
            icon = "lock",
        )
    }
}

private fun applyWikiModalOutcome(
    player: Player,
    mainMenu: MenuV4?,
    outcome: WikiModalOutcome,
    returnIndexPage: Int = 1,
    returnQuery: String = "",
    returnFilter: String = WIKI_FILTER_ALL,
) {
    if (player.con == null) return
    val targetPage = outcome.openMainPageId
    when {
        targetPage != null -> launch(Dispatchers.game) {
            openWikiPage(player, targetPage, initialPage = 1, returnIndexPage = returnIndexPage, returnQuery = returnQuery, returnFilter = returnFilter)
        }
        outcome.openMainIndex -> launch(Dispatchers.game) {
            openWikiIndex(player, initialPage = returnIndexPage, initialQuery = returnQuery, initialFilter = returnFilter)
        }
        outcome.dataChanged && mainMenu != null && !mainMenu.isClosed -> launch(Dispatchers.game) {
            if (!mainMenu.isClosed && player.con != null) {
                mainMenu.send()
            }
        }
    }
}

private suspend fun openWikiIndex(
    player: Player,
    initialPage: Int = 1,
    initialQuery: String = "",
    initialFilter: String = WIKI_FILTER_ALL,
) {
    if (!ensureWikiEnabled(player)) return
    val manager = canManageWiki(player)
    var curPage = initialPage.coerceAtLeast(1)
    var curQuery = initialQuery.trim()
    var curFilter = initialFilter
    var modalBusy = false

    MenuV4.open(
        player = player,
        title = "Wiki 百科",
        fillScreen = true,
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MAIN,
    ) {
        val selfMenu = this
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiClosedBanner() }
            return@open
        }
        var currentPageData = db { queryWikiSummaries(curPage, WIKI_LIST_PAGE_SIZE, curQuery, curFilter) }
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiClosedBanner() }
            return@open
        }
        if (curFilter != WIKI_FILTER_ALL && currentPageData.protectedTotal == 0) {
            curFilter = WIKI_FILTER_ALL
            curPage = 1
            currentPageData = db { queryWikiSummaries(1, WIKI_LIST_PAGE_SIZE, curQuery, WIKI_FILTER_ALL) }
        }
        curPage = currentPageData.page
        title = "Wiki 百科"

        ui {
            val submitSearch = action("wiki_idx_search") { res ->
                curQuery = res.string("wikiSearch", curQuery).trim()
                curPage = 1
                selfMenu.refresh()
            }
            val clearSearch = action("wiki_idx_clear") {
                curQuery = ""
                curPage = 1
                selfMenu.refresh()
            }
            val openManageAct = if (manager) {
                action("wiki_idx_manage") {
                    if (modalBusy || !ensureWikiEnabled(player)) return@action
                    modalBusy = true
                    val outcome = try {
                        openWikiModalFlow(player, WikiModalRoute(WikiModalKind.MANAGE, page = 1), standalone = false)
                    } finally {
                        modalBusy = false
                    }
                    applyWikiModalOutcome(player, selfMenu, outcome, curPage, curQuery, curFilter)
                }
            } else {
                null
            }

            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                breadcrumbBar(
                    currentTitle = "Wiki 百科",
                    rightContent = openManageAct?.let { act ->
                        {
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "管理 Wiki"),
                                icon = "edit",
                                iconSize = 18f,
                                iconGap = 6f,
                                iconColor = MenuV4Theme.ACCENT_SOFT,
                                style = "flatBordert",
                                padV = 4f,
                                padH = 12f,
                                action = act,
                                cell = { height(36f); minWidth(108f) },
                            )
                        }
                    },
                )
                if (MenuNav.trail(player).isNotEmpty() || openManageAct != null) row()
                searchBar(
                    fieldId = "wikiSearch",
                    value = curQuery,
                    hint = "搜索标题、ID 或摘要（回车提交）...",
                    maxLength = 32,
                    onSubmit = submitSearch,
                    onClear = clearSearch,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            region("wikiIndexBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) }) {
                val pageData = currentPageData
                curPage = pageData.page

                if (pageData.protectedTotal > 0) {
                    val openCount = (pageData.allTotal - pageData.protectedTotal).coerceAtLeast(0)
                    val chips = listOf(
                        MenuV4Chip(WIKI_FILTER_ALL, "全部 (${pageData.allTotal})"),
                        MenuV4Chip(WIKI_FILTER_PROTECTED, "已锁定 (${pageData.protectedTotal})", icon = "lock"),
                        MenuV4Chip(WIKI_FILTER_OPEN, "开放 ($openCount)"),
                    )
                    filterChipBar(
                        chips = chips,
                        selectedKeys = setOf(curFilter),
                        idPrefix = "wiki_flt_",
                        chipHeight = MenuV4Theme.CHIP_HEIGHT,
                        onSelect = { key, _ ->
                            if (key != curFilter) {
                                curFilter = key
                                curPage = 1
                                if (!wikiEnabled()) selfMenu.refresh()
                                currentPageData = db { queryWikiSummaries(1, WIKI_LIST_PAGE_SIZE, curQuery, curFilter) }
                                if (!wikiEnabled()) selfMenu.refresh()
                                selfMenu.updateRegion("wikiIndexBody")
                            }
                        },
                        cell = { growX(); padTop(4f); padBottom(2f) },
                    )
                    row()
                }

                val summaryLine = if (curQuery.isNotBlank()) {
                    "${MenuV4Theme.tint(MenuV4Theme.INFO, "“${compactLine(curQuery, 20)}”")}  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "|")}  " +
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "共匹配 ${pageData.total} 篇")
                } else {
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "服务器公告与百科指南") +
                        "  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "|")}  " +
                        MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "共 ${pageData.total} 篇 · 点击条目阅读")
                }
                label(summaryLine, align = "left", wrap = true, cell = { growX(); padTop(4f); padBottom(6f); padLeft(2f) })
                row()

                val hasFilter = curQuery.isNotBlank() || curFilter != WIKI_FILTER_ALL
                val resetFilterAct = action("wiki_idx_reset") {
                    curQuery = ""
                    curFilter = WIKI_FILTER_ALL
                    curPage = 1
                    selfMenu.refresh()
                }
                val itemActions = pageData.items.mapIndexed { idx, item ->
                    val snapId = item.id
                    val snapPage = pageData.page
                    action("wiki_idx_item_$idx") {
                        val snapQuery = curQuery
                        val snapFilter = curFilter
                        launch(Dispatchers.game) {
                            openWikiPage(player, snapId, initialPage = 1, returnIndexPage = snapPage, returnQuery = snapQuery, returnFilter = snapFilter)
                        }
                    }
                }

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        if (pageData.items.isEmpty()) {
                            emptyState(
                                message = if (hasFilter) {
                                    "[yellow]未找到符合筛选条件的 Wiki 条目。"
                                } else {
                                    "[yellow]当前暂无 Wiki 页面。"
                                },
                                icon = "book",
                                actionText = if (hasFilter) "显示全部" else null,
                                onAction = if (hasFilter) resetFilterAct else null,
                            )
                        } else {
                            val previewLimit = if (colWidth >= 700f) 56 else 28
                            pageData.items.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                wikiIndexCard(item, previewLimit, itemActions[idx])
                            }
                        }
                    }
                }

                if (pageData.total > 0) {
                    row()
                    pagerBar(
                        page = pageData.page,
                        totalPages = pageData.totalPage,
                        extraText = "共 ${pageData.total} 篇",
                        onPrev = action("wiki_idx_prev") {
                            if (pageData.page > 1) {
                                curPage = pageData.page - 1
                                currentPageData = db { queryWikiSummaries(curPage, WIKI_LIST_PAGE_SIZE, curQuery, curFilter) }
                                if (!wikiEnabled()) selfMenu.refresh()
                                selfMenu.updateRegion("wikiIndexBody")
                            }
                        },
                        onNext = action("wiki_idx_next") {
                            if (pageData.page < pageData.totalPage) {
                                curPage = pageData.page + 1
                                currentPageData = db { queryWikiSummaries(curPage, WIKI_LIST_PAGE_SIZE, curQuery, curFilter) }
                                if (!wikiEnabled()) selfMenu.refresh()
                                selfMenu.updateRegion("wikiIndexBody")
                            }
                        },
                    )
                }
            }
        }
    }
}

private suspend fun openWikiPage(
    player: Player,
    id: String,
    initialPage: Int = 1,
    returnIndexPage: Int = 1,
    returnQuery: String = "",
    returnFilter: String = WIKI_FILTER_ALL,
) {
    if (!ensureWikiEnabled(player)) return
    val initialDetail = db { loadWikiPageDetail(id) } ?: run {
        player.sendMessage("[yellow]未找到Wiki页面：$id")
        openWikiIndex(player, returnIndexPage, returnQuery, returnFilter)
        return
    }
    if (!ensureWikiEnabled(player)) return
    var loadedOnce = false
    var curTextPage = initialPage.coerceAtLeast(1)
    var modalBusy = false

    MenuV4.open(
        player = player,
        title = initialDetail.page.title,
        fillScreen = true,
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MAIN,
    ) {
        val selfMenu = this
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiClosedBanner() }
            return@open
        }
        val detail = if (!loadedOnce) {
            loadedOnce = true
            initialDetail
        } else {
            db { loadWikiPageDetail(id) }
        }
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiClosedBanner() }
            return@open
        }
        if (detail == null) {
            title = "Wiki 页面不存在"
            ui {
                val backAct = action("wiki_missing_back") {
                    launch(Dispatchers.game) {
                        openWikiIndex(player, returnIndexPage, returnQuery, returnFilter)
                    }
                }
                table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); pad(18f) }) {
                    emptyState(
                        message = "[yellow]该 Wiki 页面已不存在或已被移除。",
                        icon = "infoCircle",
                        actionText = "返回列表",
                        onAction = backAct,
                    )
                }
            }
            return@open
        }

        val page = detail.page
        val isProtected = detail.protected
        val lastEditMillis = detail.lastEditMillis
        val manager = canManageWiki(player)
        val adminWiki = canAdminWiki(player)
        val canEdit = manager && (!isProtected || adminWiki)
        val bodyPages = splitWikiBody(MdtTextFormat.render(page.body))
        curTextPage = curTextPage.coerceIn(1, bodyPages.size)
        title = page.title

        ui {
            val backToIndexAct = action("wiki_read_back") {
                launch(Dispatchers.game) {
                    openWikiIndex(player, returnIndexPage, returnQuery, returnFilter)
                }
            }
            val historyAct = action("wiki_read_history") {
                if (modalBusy || !ensureWikiEnabled(player)) return@action
                modalBusy = true
                val outcome = try {
                    openWikiModalFlow(player, WikiModalRoute(WikiModalKind.HISTORY, id = page.id), standalone = false)
                } finally {
                    modalBusy = false
                }
                applyWikiModalOutcome(player, selfMenu, outcome, returnIndexPage, returnQuery, returnFilter)
            }
            val shareAct = action("wiki_read_share") {
                shareWikiPageToChat(player, page.id, reopenPage = false)
            }
            val editAct = if (canEdit) {
                action("wiki_read_edit") {
                    if (modalBusy || !ensureWikiEnabled(player)) return@action
                    modalBusy = true
                    val outcome = try {
                        openWikiModalFlow(player, WikiModalRoute(WikiModalKind.EDIT, id = page.id, fromManage = false), standalone = false)
                    } finally {
                        modalBusy = false
                    }
                    applyWikiModalOutcome(player, selfMenu, outcome, returnIndexPage, returnQuery, returnFilter)
                }
            } else {
                null
            }
            val lockAct = if (adminWiki) {
                action("wiki_read_lock") {
                    if (!ensureWikiEnabled(player)) return@action
                    val nextLocked = !isProtected
                    val ok = db { setWikiProtected(page.id, nextLocked) }
                    val msg = when {
                        ok && nextLocked -> "[green]已设置Wiki保护锁，4级以下不可编辑/删除"
                        ok -> "[green]已解除Wiki保护锁"
                        else -> "[yellow]保护锁操作失败，页面可能不存在"
                    }
                    player.sendMessage(msg)
                    MenuV4Toast.info(player, msg)
                    selfMenu.refresh()
                }
            } else {
                null
            }

            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                wikiTopBackRow("返回列表", backToIndexAct, rightMonoText = page.id)
                row()
                table(cell = { growX(); padBottom(6f) }) {
                    image(
                        region = "whiteui",
                        height = 2f,
                        scaling = Scaling.stretch,
                        color = MenuV4Theme.ACCENT,
                        cell = { growX(); height(2f) },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 11f, align = "left", cell = { growX() }) {
                        table(align = "left", cell = { growX() }) {
                            if (isProtected) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "已锁定"),
                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                    accentBarColor = MenuV4Theme.ACCENT,
                                    padH = 7f,
                                    padV = 2f,
                                    cell = { padRight(8f) },
                                )
                            } else {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "开放百科"),
                                    bgColor = MenuV4Theme.PILL_INFO_BG,
                                    accentBarColor = MenuV4Theme.INFO,
                                    padH = 7f,
                                    padV = 2f,
                                    cell = { padRight(8f) },
                                )
                            }
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, page.title),
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                        row()
                        region("wikiReadMeta", align = "left", cell = { growX(); padTop(5f) }) {
                            val metaParts = buildList {
                                add("更新：${page.updatedBy.ifBlank { "系统" }}")
                                if (lastEditMillis != null) {
                                    add(WIKI_HISTORY_TIME_FORMATTER.format(Instant.ofEpochMilli(lastEditMillis)))
                                }
                                add("${page.body.length} 字")
                                if (bodyPages.size > 1) add("第 $curTextPage / ${bodyPages.size} 页")
                                if (isProtected) add("仅 4 级/admin 可改")
                            }
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, metaParts.joinToString("  ·  ")),
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                    }
                }
            }

            row()

            region("wikiReadBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) }) {
                val safeIndex = (curTextPage - 1).coerceIn(0, bodyPages.lastIndex)
                val pageText = bodyPages[safeIndex]
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        val paperMargin = if (colWidth >= 700f) 16f else 11f
                        table(
                            background = MenuV4Theme.SURFACE_TOOLBAR,
                            margin = paperMargin,
                            align = "top",
                            cell = { growX(); align("top") },
                        ) {
                            label(
                                text = pageText,
                                align = "left",
                                wrap = true,
                                cell = { growX(); align("topLeft") },
                            )
                        }
                    }
                }
                if (bodyPages.size > 1) {
                    row()
                    pagerBar(
                        page = curTextPage,
                        totalPages = bodyPages.size,
                        onPrev = action("wiki_read_prev") {
                            if (curTextPage > 1) {
                                curTextPage -= 1
                                selfMenu.updateRegion("wikiReadMeta")
                                selfMenu.updateRegion("wikiReadBody")
                            }
                        },
                        onNext = action("wiki_read_next") {
                            if (curTextPage < bodyPages.size) {
                                curTextPage += 1
                                selfMenu.updateRegion("wikiReadMeta")
                                selfMenu.updateRegion("wikiReadBody")
                            }
                        },
                        cell = { growX(); padTop(5f) },
                    )
                }
            }

            row()

            val footerButtons = buildList {
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "最近修改"), "list", MenuV4Theme.TEXT_SECONDARY, historyAct))
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.INFO, "分享到聊天"), "chat", MenuV4Theme.INFO, shareAct))
                if (editAct != null) {
                    add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "编辑此页"), "edit", MenuV4Theme.ACCENT_SOFT, editAct))
                }
                if (lockAct != null) {
                    add(
                        WikiActionButton(
                            text = MenuV4Theme.tint(if (isProtected) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING, if (isProtected) "解除保护锁" else "设置保护锁"),
                            icon = if (isProtected) "lockOpen" else "lock",
                            iconColor = if (isProtected) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING,
                            action = lockAct,
                        )
                    )
                }
            }
            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(4f) }) {
                wikiUniformButtonGrid(footerButtons, padTop = 6f)
            }
        }
    }
}

private suspend fun shareWikiPageToChat(player: Player, id: String, reopenPage: Boolean = true) {
    if (!ensureWikiEnabled(player)) return
    val page = db { getWikiPageCached(id) } ?: run {
        player.sendMessage("[yellow]未找到Wiki页面：$id")
        openWikiIndex(player)
        return
    }
    if (!ensureWikiEnabled(player)) return
    val message = "[cyan][Wiki分享] [white]{player.name}[cyan] 分享了 Wiki [gold]{title}[cyan]（ID: [white]{id}[cyan]）。[gray]输入 [gold]/wiki {id}[] 快速打开。".with(
        "player" to player,
        "title" to compactLine(page.title, 36),
        "id" to page.id,
    )
    Groups.player.forEach { it.sendMessage(message) }
    val tip = "[green]已分享到聊天栏：/wiki ${page.id}"
    player.sendMessage(tip)
    MenuV4Toast.info(player, tip)
    if (reopenPage) {
        openWikiPage(player, page.id)
    }
}

private suspend fun createWikiFlow(player: Player, reopenManageOnCancel: Boolean = true): WikiPage? {
    if (!ensureWikiEnabled(player)) return null
    if (!canManageWiki(player)) {
        player.sendMessage("[red]权限不足：只有3+级与管理员可以编辑Wiki")
        return null
    }
    suspend fun cancel(msg: String): WikiPage? {
        player.sendMessage(msg)
        if (reopenManageOnCancel) openWikiManageMenu(player)
        return null
    }
    val id = askWikiText(player, "新增Wiki - ID", "请输入Wiki ID，仅允许英文小写、数字、_、-，最长${WIKI_MAX_ID_LENGTH}字符。", limit = WIKI_MAX_ID_LENGTH)
        ?.let { normalizeWikiId(it) }
        ?: return cancel("[yellow]已取消或ID格式错误")
    if (!ensureWikiEnabled(player)) return null
    db { getWikiPage(id, allowDeleted = true) }?.let { existing ->
        return cancel(if (existing.deleted) "[yellow]该ID已在回收站中，请先恢复或彻底删除：$id" else "[yellow]该ID已存在：$id")
    }
    val title = askWikiText(player, "新增Wiki - 标题", "请输入Wiki标题。", limit = WIKI_MAX_TITLE_LENGTH)
        ?: return cancel("[yellow]已取消输入标题")
    val body = askWikiText(
        player,
        "新增Wiki - 内容",
        "请输入Wiki正文，可粘贴多行文本。\n支持 #/## 标题、- 列表、> 引用、**重点**、--- 分割线；可用 \\n 或 | 快速换行。",
        limit = WIKI_MAX_BODY_LENGTH,
    ) ?: return cancel("[yellow]已取消输入内容")
    if (!ensureWikiEnabled(player)) return null
    val editorName = player.plainName()
    val saved = db { saveWikiPage(id, title, body, editorName, "新增") }
        ?: return cancel("[red]保存失败：标题或正文为空，或ID不合法")
    player.sendMessage("[green]已新增Wiki：[white]${saved.title}")
    if (reopenManageOnCancel) {
        openWikiPage(player, saved.id)
    }
    return saved
}

private suspend fun confirmDeleteWiki(player: Player, page: WikiPage): Boolean {
    if (!ensureWikiEnabled(player)) return false
    if (!canManageWiki(player)) {
        val msg = "[red]权限不足：只有3+级与管理员可以删除Wiki"
        player.sendMessage(msg)
        MenuV4Toast.info(player, msg)
        return false
    }
    val protected = db { isWikiProtected(page.id) }
    if (protected && !canAdminWiki(player)) {
        val msg = "[red]此Wiki已被4级/admin设置保护锁，只有4级/admin可以删除。"
        player.sendMessage(msg)
        MenuV4Toast.info(player, msg)
        return false
    }
    db { canDeleteWikiNow(player) }?.let { limitMsg ->
        player.sendMessage(limitMsg)
        MenuV4Toast.info(player, limitMsg)
        return false
    }
    return MenuV4.confirm(
        player = player,
        title = "确认删除 Wiki",
        message = "[red]确认删除 Wiki：[white]${page.title}[]？\n[lightgray]页面会进入回收站，4 级/admin 可恢复或彻底删除。",
        confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "移入回收站"),
        cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
        confirmIcon = "trash",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
    )
}

private suspend fun confirmPurgeWikiPage(
    player: Player,
    id: String,
    trashPage: Int = 1,
    standalone: Boolean = true,
): Boolean {
    if (!ensureWikiEnabled(player)) return false
    if (!canAdminWiki(player)) {
        player.sendMessage("[red]权限不足：只有4级/admin可以彻底删除Wiki。")
        return false
    }
    val page = db { getWikiPage(id, allowDeleted = true) } ?: run {
        player.sendMessage("[yellow]未找到Wiki页面：$id")
        if (standalone) openWikiTrashMenu(player, trashPage)
        return false
    }
    if (!page.deleted) {
        player.sendMessage("[yellow]只能彻底删除回收站中的Wiki，请先普通删除到回收站。")
        if (standalone) openWikiPage(player, page.id)
        return false
    }
    val confirmed = MenuV4.confirm(
        player = player,
        title = "彻底删除 Wiki",
        message = "[red]确认彻底删除 Wiki：[white]${page.title}[]？\n[lightgray]此操作会删除正文、摘要、历史和删除记录，无法从回收站恢复。",
        confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认彻底删除"),
        cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
        confirmIcon = "trash",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
    )
    if (!confirmed) {
        if (standalone) openWikiTrashPageMenu(player, page.id, trashPage)
        return false
    }
    if (!ensureWikiEnabled(player)) return false
    val purged = db { purgeWikiPage(page.id) }
    if (purged) {
        clearWikiCache(page.id)
        val msg = "[green]已彻底删除Wiki：[white]${page.title}"
        player.sendMessage(msg)
        MenuV4Toast.info(player, msg)
    } else {
        player.sendMessage("[yellow]彻底删除失败")
    }
    if (standalone) {
        openWikiTrashMenu(player, trashPage)
    }
    return purged
}

private suspend fun openWikiModalFlow(
    player: Player,
    initialRoute: WikiModalRoute,
    standalone: Boolean,
): WikiModalOutcome {
    val outcome = WikiModalOutcome()
    var route: WikiModalRoute? = initialRoute
    while (route != null && player.con != null) {
        if (!ensureWikiEnabled(player)) break
        val current = route
        route = when (current.kind) {
            WikiModalKind.MANAGE -> showWikiManageModal(player, current, standalone, outcome)
            WikiModalKind.EDIT -> showWikiEditModal(player, current, standalone, outcome)
            WikiModalKind.HISTORY -> showWikiHistoryModal(player, current)
            WikiModalKind.FORMAT_HELP -> showWikiFormatHelpModal(player, current, standalone, outcome)
            WikiModalKind.TRASH -> showWikiTrashModal(player, current)
            WikiModalKind.TRASH_DETAIL -> showWikiTrashDetailModal(player, current, outcome)
        }
    }
    return outcome
}

private suspend fun showWikiManageModal(
    player: Player,
    route: WikiModalRoute,
    standalone: Boolean,
    outcome: WikiModalOutcome,
): WikiModalRoute? {
    if (!canManageWiki(player)) {
        player.sendMessage("[red]权限不足：只有3+级与管理员可以编辑Wiki")
        return null
    }
    val adminWiki = canAdminWiki(player)
    var curPage = route.page.coerceAtLeast(1)
    var nextRoute: WikiModalRoute? = null
    var afterClose: (suspend () -> WikiModalRoute?)? = null

    MenuV4.openModal(
        player = player,
        title = "Wiki 管理",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfMenu = this
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiModalShell { emptyState("[yellow]Wiki 系统已被关闭，请联系管理员。", icon = "lock") } }
            return@openModal
        }
        val (pageData, trashCount) = db {
            listWikiSummariesPagedCached(curPage, WIKI_MANAGE_PAGE_SIZE) to (if (adminWiki) countWikiTrash() else 0)
        }
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiModalShell { emptyState("[yellow]Wiki 系统已被关闭，请联系管理员。", icon = "lock") } }
            return@openModal
        }
        curPage = pageData.page

        ui {
            val itemActions = pageData.items.mapIndexed { idx, item ->
                val snapId = item.id
                action("wm_item_$idx") {
                    nextRoute = WikiModalRoute(WikiModalKind.EDIT, id = snapId, page = curPage, fromManage = true)
                    selfMenu.close()
                }
            }
            val prevAct = action("wm_prev") {
                if (curPage > 1) {
                    curPage -= 1
                    selfMenu.refresh()
                }
            }
            val nextAct = action("wm_next") {
                if (curPage < pageData.totalPage) {
                    curPage += 1
                    selfMenu.refresh()
                }
            }
            val addAct = action("wm_add") {
                afterClose = {
                    val created = createWikiFlow(player, reopenManageOnCancel = false)
                    if (created != null) {
                        outcome.dataChanged = true
                        outcome.openMainPageId = created.id
                        null
                    } else if (wikiEnabled()) {
                        WikiModalRoute(WikiModalKind.MANAGE, page = curPage)
                    } else {
                        null
                    }
                }
                selfMenu.close()
            }
            val trashAct = if (adminWiki) {
                action("wm_trash") {
                    nextRoute = WikiModalRoute(WikiModalKind.TRASH, page = 1)
                    selfMenu.close()
                }
            } else {
                null
            }
            val helpAct = action("wm_help") {
                nextRoute = WikiModalRoute(WikiModalKind.FORMAT_HELP, backRoute = WikiModalRoute(WikiModalKind.MANAGE, page = curPage))
                selfMenu.close()
            }
            val indexAct = if (standalone) {
                action("wm_index") {
                    outcome.openMainIndex = true
                    selfMenu.close()
                }
            } else {
                null
            }

            val buttons = buildList {
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "新增 Wiki"), "add", MenuV4Theme.SUCCESS, addAct))
                if (trashAct != null) {
                    val label = if (trashCount > 0) "回收站 ($trashCount)" else "回收站"
                    add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.WARNING, label), "trash", MenuV4Theme.WARNING, trashAct))
                }
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.INFO, "格式帮助"), "infoCircle", MenuV4Theme.INFO, helpAct))
                if (indexAct != null) {
                    add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "打开列表"), "book", MenuV4Theme.TEXT_SECONDARY, indexAct))
                }
            }

            wikiModalShell(desktopWidth = 600f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, breakpoint = 640) { innerWidth ->
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "3+ 级与管理员可新增、编辑条目  ·  共 ${pageData.total} 篇"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(300f) }) {
                    val listWidth = (innerWidth - 14f).coerceAtLeast(220f)
                    table(align = "top", cell = { width(listWidth); align("top") }) {
                        if (pageData.items.isEmpty()) {
                            emptyState("[yellow]当前暂无 Wiki 页面。", icon = "book")
                        } else {
                            pageData.items.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                buttonTable(
                                    style = "flatBordert",
                                    margin = 0f,
                                    action = itemActions[idx],
                                    cell = { growX(); minHeight(50f); padBottom(5f) },
                                ) {
                                    image(
                                        region = "whiteui",
                                        width = 3f,
                                        scaling = Scaling.stretch,
                                        color = if (item.protected) MenuV4Theme.ACCENT else MenuV4Theme.DIVIDER_SUBTLE,
                                        cell = { fillY() },
                                    )
                                    table(align = "left", cell = { growX(); pad(7f, 10f); align("left") }) {
                                        table(align = "left", cell = { growX() }) {
                                            if (item.protected) {
                                                pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "锁定"),
                                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                                    accentBarColor = MenuV4Theme.ACCENT,
                                                    padH = 5f,
                                                    padV = 1f,
                                                    cell = { padRight(6f) },
                                                )
                                            }
                                            label(
                                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, item.title),
                                                align = "left",
                                                wrap = true,
                                                cell = { growX() },
                                            )
                                        }
                                        row()
                                        label(
                                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "ID: ${item.id}  ·  ${item.bodyLength} 字"),
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padTop(2f) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (pageData.totalPage > 1) {
                    row()
                    pagerBar(page = pageData.page, totalPages = pageData.totalPage, onPrev = prevAct, onNext = nextAct)
                }
                row()
                wikiUniformButtonGrid(buttons, padTop = 8f)
            }
        }
    }
    return afterClose?.invoke() ?: nextRoute
}

private suspend fun showWikiEditModal(
    player: Player,
    route: WikiModalRoute,
    standalone: Boolean,
    outcome: WikiModalOutcome,
): WikiModalRoute? {
    if (!canManageWiki(player)) {
        player.sendMessage("[red]权限不足：只有3+级与管理员可以编辑Wiki")
        return null
    }
    val adminWiki = canAdminWiki(player)
    val initialCheck = db {
        val page = getWikiPageCached(route.id) ?: return@db null
        Triple(page, isWikiProtected(page.id), formatWikiHistory(readWikiHistoryCached(page.id)))
    } ?: run {
        player.sendMessage("[yellow]未找到Wiki页面：${route.id}")
        return if (route.fromManage || standalone) WikiModalRoute(WikiModalKind.MANAGE, page = route.page) else null
    }
    if (initialCheck.second && !adminWiki) {
        player.sendMessage("[red]此Wiki已被4级/admin设置保护锁，只有4级/admin可以修改或删除。")
        if (standalone) outcome.openMainPageId = initialCheck.first.id
        return null
    }

    var loadedOnce = false
    var nextRoute: WikiModalRoute? = null
    var afterClose: (suspend () -> WikiModalRoute?)? = null
    var confirmBusy = false

    MenuV4.openModal(
        player = player,
        title = "编辑 Wiki",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfMenu = this
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiModalShell { emptyState("[yellow]Wiki 系统已被关闭，请联系管理员。", icon = "lock") } }
            return@openModal
        }
        val triple = if (!loadedOnce) {
            loadedOnce = true
            initialCheck
        } else {
            db {
                val page = getWikiPageCached(route.id) ?: return@db null
                Triple(page, isWikiProtected(page.id), formatWikiHistory(readWikiHistoryCached(page.id)))
            }
        }
        if (triple == null) {
            player.sendMessage("[yellow]未找到Wiki页面：${route.id}")
            nextRoute = if (route.fromManage) WikiModalRoute(WikiModalKind.MANAGE, page = route.page) else null
            ui { wikiModalShell { emptyState("[yellow]该 Wiki 页面已不存在。", icon = "infoCircle") } }
            return@openModal
        }
        val (page, isProtected, historyText) = triple
        title = "Wiki 管理：${compactLine(page.title, 22)}"

        ui {
            val backManageAct = if (route.fromManage) {
                action("we_back") {
                    nextRoute = WikiModalRoute(WikiModalKind.MANAGE, page = route.page)
                    selfMenu.close()
                }
            } else {
                null
            }
            val editTitleAct = action("we_title") {
                afterClose = {
                    val newTitle = askWikiText(player, "修改Wiki标题", "当前标题：${page.title}", default = page.title, limit = WIKI_MAX_TITLE_LENGTH)
                    if (!ensureWikiEnabled(player)) {
                        null
                    } else {
                        val editorName = player.plainName()
                        if (newTitle != null && db { saveWikiPage(page.id, newTitle, page.body, editorName, "修改标题") } != null) {
                            outcome.dataChanged = true
                            player.sendMessage("[green]已修改标题")
                        }
                        route
                    }
                }
                selfMenu.close()
            }
            val editBodyAct = action("we_body") {
                afterClose = {
                    val newBody = askWikiText(
                        player,
                        "修改Wiki正文",
                        "可粘贴多行文本。\n支持 #/## 标题、- 列表、> 引用、**重点**、--- 分割线；可用 \\n 或 | 快速换行。",
                        default = page.body,
                        limit = WIKI_MAX_BODY_LENGTH,
                    )
                    if (!ensureWikiEnabled(player)) {
                        null
                    } else {
                        val editorName = player.plainName()
                        if (newBody != null && db { saveWikiPage(page.id, page.title, newBody, editorName, "修改正文") } != null) {
                            outcome.dataChanged = true
                            player.sendMessage("[green]已修改正文")
                        }
                        route
                    }
                }
                selfMenu.close()
            }
            val helpAct = action("we_help") {
                nextRoute = WikiModalRoute(WikiModalKind.FORMAT_HELP, backRoute = route)
                selfMenu.close()
            }
            val viewAct = action("we_view") {
                outcome.openMainPageId = page.id
                selfMenu.close()
            }
            val lockAct = if (adminWiki) {
                action("we_lock") {
                    if (!ensureWikiEnabled(player)) return@action
                    val nextLocked = !isProtected
                    val ok = db { setWikiProtected(page.id, nextLocked) }
                    val msg = when {
                        ok && nextLocked -> "[green]已设置Wiki保护锁，4级以下不可编辑/删除"
                        ok -> "[green]已解除Wiki保护锁"
                        else -> "[yellow]保护锁操作失败，页面可能不存在"
                    }
                    if (ok) outcome.dataChanged = true
                    player.sendMessage(msg)
                    MenuV4Toast.info(player, msg)
                    selfMenu.refresh()
                }
            } else {
                null
            }
            val deleteAct = action("we_delete") {
                if (confirmBusy) return@action
                confirmBusy = true
                val confirmed = try {
                    confirmDeleteWiki(player, page)
                } finally {
                    confirmBusy = false
                }
                if (!confirmed) return@action
                afterClose = {
                    val reason = askWikiText(player, "删除Wiki理由", "请输入删除理由，最多80字。", limit = 80)
                    when {
                        reason == null -> {
                            player.sendMessage("[yellow]已取消删除")
                            route
                        }
                        !ensureWikiEnabled(player) -> null
                        db { isWikiProtected(page.id) } && !canAdminWiki(player) -> {
                            player.sendMessage("[red]此Wiki已被4级/admin设置保护锁，只有4级/admin可以删除。")
                            null
                        }
                        else -> {
                            val limitMsg = db { canDeleteWikiNow(player) }
                            if (limitMsg != null) {
                                player.sendMessage(limitMsg)
                                route
                            } else {
                                val actorName = player.plainName()
                                val deleted = db { deleteWikiPage(page.id, actorName, reason) }
                                if (deleted) {
                                    db { recordWikiDelete(player) }
                                    clearWikiCache(page.id)
                                    outcome.dataChanged = true
                                    player.sendMessage("[green]已将Wiki移入回收站：[white]${page.title}")
                                    if (route.fromManage || standalone) {
                                        WikiModalRoute(WikiModalKind.MANAGE, page = route.page)
                                    } else {
                                        outcome.openMainIndex = true
                                        null
                                    }
                                } else {
                                    player.sendMessage("[yellow]删除失败或页面不存在")
                                    if (route.fromManage || standalone) WikiModalRoute(WikiModalKind.MANAGE, page = route.page) else null
                                }
                            }
                        }
                    }
                }
                selfMenu.close()
            }

            val buttons = buildList {
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "修改标题"), "edit", MenuV4Theme.ACCENT_SOFT, editTitleAct))
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "修改正文"), "list", MenuV4Theme.ACCENT_SOFT, editBodyAct))
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.INFO, "格式帮助"), "infoCircle", MenuV4Theme.INFO, helpAct))
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "查看此页"), "book", MenuV4Theme.TEXT_SECONDARY, viewAct))
                if (lockAct != null) {
                    add(
                        WikiActionButton(
                            text = MenuV4Theme.tint(if (isProtected) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING, if (isProtected) "解除保护锁" else "设置保护锁"),
                            icon = if (isProtected) "lockOpen" else "lock",
                            iconColor = if (isProtected) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING,
                            action = lockAct,
                        )
                    )
                }
                add(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.DANGER, "删除此页"), "trash", MenuV4Theme.DANGER, deleteAct))
            }

            wikiModalShell(desktopWidth = 560f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, breakpoint = 600) { innerWidth ->
                if (backManageAct != null) {
                    wikiTopBackRow("返回管理", backManageAct, rightMonoText = page.id)
                    row()
                }
                table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, align = "left", cell = { growX() }) {
                    table(align = "left", cell = { growX() }) {
                        pillTag(
                            text = MenuV4Theme.tint(
                                if (isProtected) MenuV4Theme.ACCENT_SOFT else MenuV4Theme.INFO,
                                if (isProtected) "已锁定" else "开放编辑",
                            ),
                            bgColor = if (isProtected) MenuV4Theme.PILL_ACCENT_BG else MenuV4Theme.PILL_INFO_BG,
                            accentBarColor = if (isProtected) MenuV4Theme.ACCENT else MenuV4Theme.INFO,
                            padH = 6f,
                            padV = 1f,
                            cell = { padRight(7f) },
                        )
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, page.title),
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    label(
                        text = MenuV4Theme.tint(
                            MenuV4Theme.TEXT_MUTED,
                            "ID：${page.id}  ·  ${page.body.length}/${WIKI_MAX_BODY_LENGTH} 字  ·  最后编辑：${page.updatedBy.ifBlank { "未知" }}",
                        ),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padTop(4f) },
                    )
                    if (isProtected) {
                        row()
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.WARNING, "保护锁已开启，仅 4 级/admin 可编辑或删除"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(3f) },
                        )
                    }
                }
                row()
                accentGroupHeading("最近修改", rightHint = "最多 $WIKI_HISTORY_LIMIT 条", padTop = 8f, padBottom = 3f)
                row()
                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(140f) }) {
                    val textWidth = (innerWidth - 14f).coerceAtLeast(220f)
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 9f, align = "top", cell = { width(textWidth); align("top") }) {
                        label(text = historyText, align = "left", wrap = true, cell = { growX() })
                    }
                }
                row()
                wikiUniformButtonGrid(buttons, padTop = 8f)
            }
        }
    }
    return afterClose?.invoke() ?: nextRoute
}

private suspend fun showWikiHistoryModal(player: Player, route: WikiModalRoute): WikiModalRoute? {
    val data = db {
        val page = getWikiPageCached(route.id) ?: return@db null
        val history = formatWikiHistory(readWikiHistoryCached(page.id))
        val protected = isWikiProtected(page.id)
        Triple(page, history, protected)
    } ?: run {
        player.sendMessage("[yellow]未找到Wiki页面：${route.id}")
        return null
    }
    val (page, historyText, isProtected) = data
    val canEdit = canManageWiki(player) && (!isProtected || canAdminWiki(player))
    var nextRoute: WikiModalRoute? = null

    MenuV4.openModal(
        player = player,
        title = "最近修改：${compactLine(page.title, 22)}",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfMenu = this
        ui {
            val editAct = if (canEdit) {
                action("wh_edit") {
                    nextRoute = WikiModalRoute(WikiModalKind.EDIT, id = page.id, fromManage = false)
                    selfMenu.close()
                }
            } else {
                null
            }
            wikiModalShell(desktopWidth = 560f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, breakpoint = 600) { innerWidth ->
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "仅记录最近 $WIKI_HISTORY_LIMIT 次新增与编辑"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(280f) }) {
                    val textWidth = (innerWidth - 14f).coerceAtLeast(220f)
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, align = "top", cell = { width(textWidth); align("top") }) {
                        label(text = historyText, align = "left", wrap = true, cell = { growX() })
                    }
                }
                if (editAct != null) {
                    row()
                    wikiUniformButtonGrid(
                        listOf(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "编辑此页"), "edit", MenuV4Theme.ACCENT_SOFT, editAct)),
                        padTop = 8f,
                    )
                }
            }
        }
    }
    return nextRoute
}

private suspend fun showWikiFormatHelpModal(
    player: Player,
    route: WikiModalRoute,
    standalone: Boolean,
    outcome: WikiModalOutcome,
): WikiModalRoute? {
    var nextRoute: WikiModalRoute? = null
    val backTarget = route.backRoute
    val backLabel = if (backTarget?.kind == WikiModalKind.EDIT) "返回编辑" else "返回管理"

    MenuV4.openModal(
        player = player,
        title = "Wiki 排版格式帮助",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfMenu = this
        ui {
            val backAct = backTarget?.let { target ->
                action("wf_back") {
                    nextRoute = target
                    selfMenu.close()
                }
            }
            val indexAct = if (standalone && backTarget == null) {
                action("wf_index") {
                    outcome.openMainIndex = true
                    selfMenu.close()
                }
            } else {
                null
            }
            wikiModalShell(
                desktopWidth = 560f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 600,
                accentColor = MenuV4Theme.INFO,
            ) { innerWidth ->
                if (backAct != null) {
                    wikiTopBackRow(backLabel, backAct)
                    row()
                }
                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(320f) }) {
                    val textWidth = (innerWidth - 14f).coerceAtLeast(220f)
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 11f, align = "top", cell = { width(textWidth); align("top") }) {
                        label(text = MdtTextFormat.helpText, align = "left", wrap = true, cell = { growX() })
                    }
                }
                if (indexAct != null) {
                    row()
                    wikiUniformButtonGrid(
                        listOf(WikiActionButton(MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "打开 Wiki 列表"), "book", MenuV4Theme.TEXT_SECONDARY, indexAct)),
                        padTop = 8f,
                    )
                }
            }
        }
    }
    return nextRoute
}

private suspend fun showWikiTrashModal(player: Player, route: WikiModalRoute): WikiModalRoute? {
    if (!canAdminWiki(player)) {
        player.sendMessage("[red]权限不足：只有4级/admin可以查看Wiki回收站。")
        return null
    }
    var curPage = route.page.coerceAtLeast(1)
    var nextRoute: WikiModalRoute? = null

    MenuV4.openModal(
        player = player,
        title = "Wiki 回收站",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfMenu = this
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiModalShell(accentColor = MenuV4Theme.WARNING) { emptyState("[yellow]Wiki 系统已被关闭，请联系管理员。", icon = "lock") } }
            return@openModal
        }
        val pageData = db { listWikiTrashPaged(curPage, WIKI_MANAGE_PAGE_SIZE) }
        if (!wikiEnabled()) {
            title = "Wiki 已关闭"
            ui { wikiModalShell(accentColor = MenuV4Theme.WARNING) { emptyState("[yellow]Wiki 系统已被关闭，请联系管理员。", icon = "lock") } }
            return@openModal
        }
        curPage = pageData.page

        ui {
            val backManageAct = action("wt_back") {
                nextRoute = WikiModalRoute(WikiModalKind.MANAGE, page = 1)
                selfMenu.close()
            }
            val itemActions = pageData.items.mapIndexed { idx, entry ->
                val snapId = entry.summary.id
                action("wt_item_$idx") {
                    nextRoute = WikiModalRoute(WikiModalKind.TRASH_DETAIL, id = snapId, page = curPage)
                    selfMenu.close()
                }
            }
            val prevAct = action("wt_prev") {
                if (curPage > 1) {
                    curPage -= 1
                    selfMenu.refresh()
                }
            }
            val nextAct = action("wt_next") {
                if (curPage < pageData.totalPage) {
                    curPage += 1
                    selfMenu.refresh()
                }
            }

            wikiModalShell(
                desktopWidth = 600f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 640,
                accentColor = MenuV4Theme.WARNING,
            ) { innerWidth ->
                wikiTopBackRow("返回管理", backManageAct)
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "仅 4 级/admin 可恢复或彻底删除  ·  共 ${pageData.total} 条"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(300f) }) {
                    val listWidth = (innerWidth - 14f).coerceAtLeast(220f)
                    table(align = "top", cell = { width(listWidth); align("top") }) {
                        if (pageData.items.isEmpty()) {
                            emptyState("[lightgray]回收站为空。", icon = "trash")
                        } else {
                            pageData.items.forEachIndexed { idx, entry ->
                                if (idx > 0) row()
                                val item = entry.summary
                                buttonTable(
                                    style = "flatBordert",
                                    margin = 0f,
                                    action = itemActions[idx],
                                    cell = { growX(); minHeight(56f); padBottom(5f) },
                                ) {
                                    image(
                                        region = "whiteui",
                                        width = 3f,
                                        scaling = Scaling.stretch,
                                        color = MenuV4Theme.WARNING,
                                        cell = { fillY() },
                                    )
                                    table(align = "left", cell = { growX(); pad(7f, 10f); align("left") }) {
                                        label(
                                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, item.title),
                                            align = "left",
                                            wrap = true,
                                            cell = { growX() },
                                        )
                                        row()
                                        label(
                                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "ID: ${item.id}  ·  ${item.bodyLength} 字"),
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padTop(2f) },
                                        )
                                        row()
                                        label(
                                            text = entry.deletedMeta,
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padTop(2f) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (pageData.totalPage > 1) {
                    row()
                    pagerBar(page = pageData.page, totalPages = pageData.totalPage, onPrev = prevAct, onNext = nextAct)
                }
            }
        }
    }
    return nextRoute
}

private suspend fun showWikiTrashDetailModal(
    player: Player,
    route: WikiModalRoute,
    outcome: WikiModalOutcome,
): WikiModalRoute? {
    if (!canAdminWiki(player)) {
        player.sendMessage("[red]权限不足：只有4级/admin可以管理Wiki回收站。")
        return null
    }
    val data = db {
        val page = getWikiPage(route.id, allowDeleted = true) ?: return@db null
        Triple(page, page.deleted, formatWikiDeletedMeta(page.deletedMeta))
    } ?: run {
        player.sendMessage("[yellow]未找到Wiki页面：${route.id}")
        return WikiModalRoute(WikiModalKind.TRASH, page = route.page)
    }
    val (page, inTrash, meta) = data
    if (!inTrash) {
        player.sendMessage("[yellow]该Wiki不在回收站：${page.id}")
        outcome.openMainPageId = page.id
        return null
    }
    var nextRoute: WikiModalRoute? = null
    var confirmBusy = false

    MenuV4.openModal(
        player = player,
        title = "回收站：${compactLine(page.title, 22)}",
        timeout = WIKI_MENU_TIMEOUT_MILLIS.milliseconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfMenu = this
        ui {
            val backTrashAct = action("wtd_back") {
                nextRoute = WikiModalRoute(WikiModalKind.TRASH, page = route.page)
                selfMenu.close()
            }
            val restoreAct = action("wtd_restore") {
                if (!ensureWikiEnabled(player)) {
                    selfMenu.close()
                    return@action
                }
                if (db { restoreWikiPage(page.id) }) {
                    clearWikiCache(page.id)
                    outcome.dataChanged = true
                    outcome.openMainPageId = page.id
                    player.sendMessage("[green]已恢复Wiki：[white]${page.title}")
                } else {
                    player.sendMessage("[yellow]恢复失败")
                    nextRoute = WikiModalRoute(WikiModalKind.TRASH, page = route.page)
                }
                selfMenu.close()
            }
            val purgeAct = action("wtd_purge") {
                if (confirmBusy) return@action
                confirmBusy = true
                val purged = try {
                    confirmPurgeWikiPage(player, page.id, route.page, standalone = false)
                } finally {
                    confirmBusy = false
                }
                if (purged) {
                    outcome.dataChanged = true
                    nextRoute = WikiModalRoute(WikiModalKind.TRASH, page = route.page)
                    selfMenu.close()
                }
            }

            wikiModalShell(
                desktopWidth = 540f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 580,
                accentColor = MenuV4Theme.WARNING,
            ) {
                wikiTopBackRow("返回回收站", backTrashAct, rightMonoText = page.id)
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, align = "left", cell = { growX() }) {
                    table(align = "left", cell = { growX() }) {
                        pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.WARNING, "已删除"),
                            bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                            accentBarColor = MenuV4Theme.WARNING,
                            padH = 6f,
                            padV = 1f,
                            cell = { padRight(7f) },
                        )
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, page.title),
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    label(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "正文长度：${page.body.length}/${WIKI_MAX_BODY_LENGTH} 字"),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padTop(4f) },
                    )
                    row()
                    label(text = meta, align = "left", wrap = true, cell = { growX(); padTop(3f) })
                    row()
                    divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 6f)
                    row()
                    label(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "预览：${compactLine(page.body, 80)}"),
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                wikiUniformButtonGrid(
                    listOf(
                        WikiActionButton(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "恢复 Wiki"), "refresh", MenuV4Theme.SUCCESS, restoreAct),
                        WikiActionButton(MenuV4Theme.tint(MenuV4Theme.DANGER, "彻底删除"), "trash", MenuV4Theme.DANGER, purgeAct),
                    ),
                    padTop = 10f,
                )
            }
        }
    }
    return nextRoute
}

private suspend fun openWikiManageMenu(player: Player, initialPage: Int = 1) {
    val outcome = openWikiModalFlow(player, WikiModalRoute(WikiModalKind.MANAGE, page = initialPage), standalone = true)
    applyWikiModalOutcome(player, null, outcome)
}

private suspend fun openWikiEditMenu(player: Player, id: String) {
    val outcome = openWikiModalFlow(player, WikiModalRoute(WikiModalKind.EDIT, id = id, fromManage = false), standalone = true)
    applyWikiModalOutcome(player, null, outcome)
}

private suspend fun openWikiTrashMenu(player: Player, initialPage: Int = 1) {
    val outcome = openWikiModalFlow(player, WikiModalRoute(WikiModalKind.TRASH, page = initialPage), standalone = true)
    applyWikiModalOutcome(player, null, outcome)
}

private suspend fun openWikiTrashPageMenu(player: Player, id: String, trashPage: Int = 1) {
    val outcome = openWikiModalFlow(player, WikiModalRoute(WikiModalKind.TRASH_DETAIL, id = id, page = trashPage), standalone = true)
    applyWikiModalOutcome(player, null, outcome)
}

private data class ComplianceWikiSeed(
    val id: String,
    val title: String,
    val body: String,
)

private val complianceWikiSeeds: List<ComplianceWikiSeed> = listOf(
    ComplianceWikiSeed(
        id = "compliance-disclaimer",
        title = "[gold]非盈利社区声明与行为规则",
        body = """
            |# 非盈利社区声明与行为规则
            |1. 本服务器为个人兴趣自费维护的 Mindustry 开源联机社区服，不以营利为目的，不提供任何形式的充值、赞助换特权、提现或现实交易担保。
            |2. 如你当前所在的是沙盒/测试分服，上线即赠大量虚拟体验分，仅用于自由体验玩法，数据随时可能清档重置，更无任何现实价值。
            |3. 本服与任何第三方社区无隶属关系；规则中引用的外部友善社区准则仅作氛围参考。
            |4. 玩家在公屏聊天、论坛帖子、Wiki、逻辑屏与像素画板中的内容由发布者自行负责，严禁发布违法违规、色情低俗、涉政、涉赌引流、恶意开盒挂人及侵权内容。
            |5. 权限治理分层：日常管理由 3++（插件协管）与 4-（常务管理）负责；4- 不能使用 /js、不能修改他人 MDC、不能修改等级或 4 级账号密码；核心 4 级仅限服主与极少数核心协作者。
            |6. 注册收集的 QQ 号与邮箱（主服）仅用于账号唯一标识、登录验证与防多号风控，你可随时通过 `/deleteownaccount` 自助注销账号与关联数据。
        """.trimMargin(),
    ),
    ComplianceWikiSeed(
        id = "mdc-policy",
        title = "[gold]MDC 虚拟积分与扩展玩法规则",
        body = """
            |# MDC 虚拟积分与扩展玩法规则
            |1. MDC（MDT DO Credit）仅为本服局内成长与娱乐积分，不具备任何法定货币或现实财产价值。
            |2. 防止变相交易：默认关闭玩家间 /pay 转账、个人 /redpacket 红包与邮件计次互换；面对面读博已改为纯荣誉预言对决（不扣除、不转移任何 MDC）。
            |3. 获赞防刷上限：单名玩家每日通过获赞最多获得 500 MDC（以服内配置为准），超出后口碑点赞仍正常累计但不再加币。
            |4. 扩展随机玩法授权：高波动签到、抽奖大厅（/lottery）、商店随机技能、高考随机技能与模拟盘等玩法需先通过 `/agreement` 确认知晓虚拟娱乐属性及已满 18 周岁；未满 18 岁请勿使用，仍可正常体验主对局与稳妥签到。
            |5. 严禁在服内或群内以现金、红包、礼品卡、游戏皮肤或任何现实对价买卖、代刷或担保交易 MDC 与账号；违者一经核实直接封禁。
        """.trimMargin(),
    ),
    ComplianceWikiSeed(
        id = "minor-protection",
        title = "[gold]未成年人保护与监护人反馈指引",
        body = """
            |# 未成年人保护与监护人反馈指引
            |1. 本服务器为免费开源兴趣社区，不向任何玩家收取费用，不存在任何充值或消费项目。
            |2. 未成年人应在法定监护人知情与监督下合理安排游玩时间；请勿使用需要 18 周岁确认的扩展随机/模拟类玩法（详见 `/agreement`）。
            |3. 如监护人希望协助限制某账号继续访问本服、或遇到账号被冒用/不友善言行，请通过官方 QQ 群管理或门户规则页公示的联系方式与服主联系。
            |4. 核实基本监护关系后，管理组将尽快协助采取限制访问、封禁账号或配合注销账号等措施。
        """.trimMargin(),
    ),
)

private fun seedInitialWikiIfNeeded() {
    if (!wikiEnabled()) return
    if (MdtStorage.getSetting(WIKI_SEEDED_KEY) != "true") {
        if (!wikiEnabled()) return
        if (MdtStorage.getWikiPageRecord(initialWikiId) == null && MdtStorage.isWikiEmpty()) {
            if (!wikiEnabled()) return
            saveWikiPage(initialWikiId, initialWikiTitle, initialWikiBody, null)
        }
        if (!wikiEnabled()) return
        MdtStorage.setSetting(WIKI_SEEDED_KEY, "true")
    }
    if (MdtStorage.getSetting(WIKI_COMPLIANCE_SEEDED_KEY) != "true") {
        if (!wikiEnabled()) return
        complianceWikiSeeds.forEach { seed ->
            if (!wikiEnabled()) return
            if (MdtStorage.getWikiPageRecord(seed.id) == null) {
                saveWikiPage(seed.id, seed.title, seed.body, null, action = "初始化")
                setWikiProtected(seed.id, true)
            }
        }
        if (!wikiEnabled()) return
        MdtStorage.setSetting(WIKI_COMPLIANCE_SEEDED_KEY, "true")
    }
}

onEnable {
    if (wikiEnabled()) launch(Dispatchers.IO) { seedInitialWikiIfNeeded() }
}

listenTo<DatabaseFeatureChangedEvent> {
    if (feature != DatabaseFeature.Wiki) return@listenTo
    clearWikiCache()
    if (newEnabled) launch(Dispatchers.IO) { seedInitialWikiIfNeeded() }
}

command("wiki", "打开Wiki列表") {
    aliases = listOf("百科", "规则", "wiki列表")
    usage = "[Wiki ID|share <Wiki ID>|admin]"
    attr(ClientOnly)
    body {
        val player = player!!
        if (!ensureWikiEnabled(player)) return@body
        when (val sub = arg.firstOrNull()) {
            null -> openWikiIndex(player)
            "share", "分享" -> {
                val id = arg.getOrNull(1) ?: replyUsage()
                shareWikiPageToChat(player, id)
            }
            "admin", "管理" -> openWikiManageMenu(player)
            else -> openWikiPage(player, sub)
        }
    }
}

command("wikiadmin", "Wiki管理：新增/编辑/保护/回收Wiki页面") {
    aliases = listOf("wikimgr", "wiki管理")
    usage = "[add|edit <id>|trash|protect <id>|unprotect <id>|restore <id>|purge <id>]"
    attr(ClientOnly)
    body {
        val player = player!!
        if (!ensureWikiEnabled(player)) return@body
        if (!canManageWiki(player)) {
            returnReply("[red]权限不足：只有3+级与管理员可以编辑Wiki".with())
        }
        when (arg.getOrNull(0)?.lowercase()) {
            null -> openWikiManageMenu(player)
            "add", "新增", "添加" -> createWikiFlow(player)
            "trash", "回收站" -> openWikiTrashMenu(player)
            "edit", "编辑" -> {
                val id = arg.getOrNull(1) ?: replyUsage()
                openWikiEditMenu(player, id)
            }
            "protect", "保护", "保护锁" -> {
                if (!canAdminWiki(player)) returnReply("[red]权限不足：只有4级/admin可以设置Wiki保护锁。".with())
                val id = arg.getOrNull(1) ?: replyUsage()
                if (db { setWikiProtected(id, true) }) {
                    reply("[green]已保护Wiki [white]$id[green]，4级以下不可编辑/删除。".with())
                } else {
                    reply("[yellow]未找到可保护的Wiki：[white]$id".with())
                }
            }
            "unprotect", "解除保护", "取消保护" -> {
                if (!canAdminWiki(player)) returnReply("[red]权限不足：只有4级/admin可以解除Wiki保护锁。".with())
                val id = arg.getOrNull(1) ?: replyUsage()
                if (db { setWikiProtected(id, false) }) {
                    reply("[green]已解除Wiki [white]$id[green] 的保护锁。".with())
                } else {
                    reply("[yellow]未找到可解除保护的Wiki：[white]$id".with())
                }
            }
            "restore", "恢复" -> {
                if (!canAdminWiki(player)) returnReply("[red]权限不足：只有4级/admin可以恢复Wiki。".with())
                val id = arg.getOrNull(1) ?: replyUsage()
                if (db { restoreWikiPage(id) }) {
                    reply("[green]已恢复Wiki：[white]$id".with())
                } else {
                    reply("[yellow]恢复失败，Wiki不存在或不在回收站。".with())
                }
            }
            "purge", "彻底删除" -> {
                if (!canAdminWiki(player)) returnReply("[red]权限不足：只有4级/admin可以彻底删除Wiki。".with())
                val id = arg.getOrNull(1) ?: replyUsage()
                confirmPurgeWikiPage(player, id)
            }
            else -> replyUsage()
        }
    }
}
