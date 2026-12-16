@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("coreMindustry/menu", "排行榜菜单")

package wayzer.user

import arc.util.Scaling
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import wayzer.lib.AchievementCompletedEvent
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.ForumPostCreatedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.PlayerTitleChangedEvent
import wayzer.lib.RecognitionChangedEvent
import wayzer.lib.RedPacketSentEvent
import wayzer.lib.ReputationChangedEvent
import wayzer.lib.TrustPointChangedEvent
import wayzer.lib.isDatabaseFeatureEnabled

name = "MDT DO排行榜"

private val RANK_LIMIT = 10
private val RANK_CACHE_TTL_MILLIS = 30_000L

private data class RankCategory(
    val code: String,
    val title: String,
    val description: String,
    val unit: String,
    val metricColor: String,
    val load: () -> List<MdtStorage.LeaderboardEntry>,
)

private data class RankCacheEntry(
    val entries: List<MdtStorage.LeaderboardEntry>,
    val loadedAt: Long,
    val stockRanks: Map<String, MdtStorage.LeaderboardSelfRank> = emptyMap(),
)

private data class SelfRankCacheEntry(
    val result: MdtStorage.LeaderboardSelfRank,
    val loadedAt: Long,
)

private data class MedalStyle(
    val accent: String,
    val badgeBg: String,
    val textColor: String,
)

private data class PreparedRankRow(
    val rank: Int,
    val displayName: String,
    val value: Int,
    val isOnline: Boolean,
    val isSelf: Boolean,
)

private val medalStyles = listOf(
    MedalStyle(accent = "#ffd37f", badgeBg = "#382c14e6", textColor = "#ffd37f"),
    MedalStyle(accent = "#cfd8e3", badgeBg = "#28303be6", textColor = "#e4ebf2"),
    MedalStyle(accent = "#d99252", badgeBg = "#362314e6", textColor = "#e6a86c"),
)

private val rankCache: Cache<String, RankCacheEntry> = CacheBuilder.newBuilder()
    .maximumSize(32)
    .expireAfterWrite(RANK_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
private val selfRankCache: Cache<String, SelfRankCacheEntry> = CacheBuilder.newBuilder()
    .maximumSize(2048)
    .expireAfterWrite(RANK_CACHE_TTL_MILLIS, TimeUnit.MILLISECONDS)
    .build()
private val rankGeneration = AtomicLong(0L)

private fun leaderboardEnabled(): Boolean =
    isDatabaseFeatureEnabled(DatabaseFeature.Leaderboard)

private fun ensureLeaderboardEnabled(player: Player): Boolean {
    if (leaderboardEnabled()) return true
    player.sendMessage("[yellow]排行榜系统已被管理员关闭，请联系管理员。")
    return false
}

private suspend fun <T> db(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private val rankCategories = listOf(
    RankCategory("points_current", "MDC排行", "当前持有 MDC 数量排行。", "MDC", MenuV4Theme.ACCENT) {
        MdtStorage.topCurrentTrustPoints(RANK_LIMIT)
    },
    RankCategory("points_total", "累计MDC排行", "历史累计获得 MDC 数量排行。", "MDC", MenuV4Theme.ACCENT_SOFT) {
        MdtStorage.topTotalTrustPoints(RANK_LIMIT)
    },
    RankCategory("forum_posts", "发帖数排行", "历史累计发帖数排行。", "帖", MenuV4Theme.INFO) {
        MdtStorage.topForumPosts(RANK_LIMIT)
    },
    RankCategory("received_likes", "被赞排行", "玩家收到的赞总数排行。", "赞", MenuV4Theme.SUCCESS) {
        MdtStorage.topReceivedLikes(RANK_LIMIT)
    },
    RankCategory("received_dislikes", "被踩排行", "玩家收到的踩总数排行。", "踩", MenuV4Theme.DANGER) {
        MdtStorage.topReceivedDislikes(RANK_LIMIT)
    },
    RankCategory("given_likes", "送出赞排行", "玩家给别人点赞总数排行。", "赞", MenuV4Theme.SUCCESS) {
        MdtStorage.topGivenLikes(RANK_LIMIT)
    },
    RankCategory("given_dislikes", "送出踩排行", "玩家给别人点踩总数排行。", "踩", MenuV4Theme.WARNING) {
        MdtStorage.topGivenDislikes(RANK_LIMIT)
    },
    RankCategory("received_recognitions", "被认可排行", "玩家收到的认可总数排行。", "次", MenuV4Theme.EPIC) {
        MdtStorage.topReceivedRecognitions(RANK_LIMIT)
    },
    RankCategory("given_recognitions", "认可他人排行", "玩家认可他人的总数排行。", "次", MenuV4Theme.INFO) {
        MdtStorage.topGivenRecognitions(RANK_LIMIT)
    },
    RankCategory("play_time", "在线时长排行", "已登录账号累计在线游戏时长排行。", "小时", MenuV4Theme.INFO) {
        MdtStorage.topPlayMinutes(RANK_LIMIT)
    },
    RankCategory("achievements", "成就数排行", "历史累计解锁成就数量排行。", "个", MenuV4Theme.ACCENT) {
        MdtStorage.topAchievements(RANK_LIMIT)
    },
    RankCategory("titles", "称号数排行", "历史已解锁称号数量排行。", "个", MenuV4Theme.EPIC) {
        MdtStorage.topTitles(RANK_LIMIT)
    },
    RankCategory("redpacket_sent", "发红包排行", "历史累计发出个人 MDC 红包总额排行。", "MDC", MenuV4Theme.DANGER) {
        MdtStorage.topRedPacketSentAmount(RANK_LIMIT)
    },
    RankCategory("stock_loss", "今日模拟盘回撤排行", "社区生态模拟盘今日净回撤（纯虚构娱乐积分，含持仓变动和费用，无现实价值）。", "MDC", MenuV4Theme.DANGER) {
        MdtStorage.stockDayRanks(true, RANK_LIMIT)
    },
    RankCategory("stock_gain", "今日模拟盘浮盈排行", "社区生态模拟盘当前持仓今日净浮盈（纯虚构娱乐积分，已平仓部分不计，无现实价值）。", "MDC", MenuV4Theme.SUCCESS) {
        MdtStorage.stockDayRanks(false, RANK_LIMIT)
    },
)

private fun RankCategory.isStock() = code.startsWith("stock_")

private fun RankCategory.isCurrent(loadedAt: Long): Boolean =
    !isStock() || (isDatabaseFeatureEnabled(DatabaseFeature.StockMarket) &&
        loadedAt >= MdtStorage.shanghaiTodayStartInstant().toEpochMilli())

private val rankChips = rankCategories.map { cat ->
    MenuV4Chip(
        key = cat.code,
        label = cat.title.removeSuffix("排行"),
    )
}

private fun clearRankCache(vararg codes: String) {
    if (codes.isEmpty()) {
        rankCache.invalidateAll()
        selfRankCache.invalidateAll()
    } else {
        codes.forEach { code ->
            rankCache.invalidate(code)
            val staleKeys = selfRankCache.asMap().keys.filter { it.endsWith("|$code") }
            staleKeys.forEach { selfRankCache.invalidate(it) }
        }
    }
}

private fun loadRankSnapshotCached(category: RankCategory, force: Boolean = false): RankCacheEntry {
    val now = System.currentTimeMillis()
    if (!leaderboardEnabled() || !category.isCurrent(now)) return RankCacheEntry(emptyList(), now)
    val generation = rankGeneration.get()
    val cached = rankCache.getIfPresent(category.code)
    if (!force && cached != null && category.isCurrent(cached.loadedAt) && now - cached.loadedAt <= RANK_CACHE_TTL_MILLIS) {
        return cached
    }
    val entries = category.load().filter { it.value > 0 }
    val ranks = if (category.isStock()) entries.mapIndexed { index, entry ->
        entry.uid to MdtStorage.LeaderboardSelfRank(index + 1, entry.value)
    }.toMap() else emptyMap()
    val snapshot = RankCacheEntry(entries.take(RANK_LIMIT), now, ranks)
    if (leaderboardEnabled() && rankGeneration.get() == generation) {
        rankCache.put(category.code, snapshot)
    }
    return snapshot
}

private fun loadBoard(category: RankCategory, viewerUid: String, force: Boolean): Pair<RankCacheEntry, MdtStorage.LeaderboardSelfRank?> {
    val snapshot = loadRankSnapshotCached(category, force)
    val own = if (category.isStock()) snapshot.stockRanks[viewerUid] else loadSelfRankCached(category, viewerUid, force)
    return snapshot to own
}

private fun loadSelfRankCached(
    category: RankCategory,
    viewerUid: String,
    force: Boolean = false,
): MdtStorage.LeaderboardSelfRank {
    val now = System.currentTimeMillis()
    if (!leaderboardEnabled() || !viewerUid.startsWith("account:") || viewerUid == "account:0") {
        return MdtStorage.LeaderboardSelfRank(null, 0)
    }
    val cacheKey = "$viewerUid|${category.code}"
    val generation = rankGeneration.get()
    val cached = selfRankCache.getIfPresent(cacheKey)
    if (!force && cached != null && now - cached.loadedAt <= RANK_CACHE_TTL_MILLIS) {
        return cached.result
    }
    val result = MdtStorage.getLeaderboardSelfRank(category.code, viewerUid)
    if (leaderboardEnabled() && rankGeneration.get() == generation) {
        selfRankCache.put(cacheKey, SelfRankCacheEntry(result, now))
    }
    return result
}

private fun onlineName(uid: String): String? =
    Groups.player.find { PlayerData[it].id == uid }?.plainName()

private val leadingStoredTitleRegex = Regex("""^\s*(?:\[[^\]\n]{1,24}\])+\s*""")

private fun cleanRankName(name: String): String {
    var result = name.trim()
    repeat(3) {
        val next = result.replace(leadingStoredTitleRegex, "").trim()
        if (next == result) return@repeat
        result = next
    }
    return result.ifBlank { name.trim() }
}

private fun resolveDisplayName(entry: MdtStorage.LeaderboardEntry, online: String?): String =
    online?.let { cleanRankName(it) }
        ?: entry.name?.takeIf { it.isNotBlank() }?.let { cleanRankName(it) }
        ?: entry.uid.take(18)

private fun formatNumber(value: Int): String = String.format(Locale.ROOT, "%,d", value)

private fun formatUpdatedAgo(loadedAt: Long): String {
    val elapsedSec = ((System.currentTimeMillis() - loadedAt) / 1000L).coerceAtLeast(0L)
    return if (elapsedSec < 3L) "刚刚更新" else "${elapsedSec}秒前更新"
}

private fun formatPlayMinutesValue(minutes: Int): Pair<String, String> = when {
    minutes >= 60 -> String.format(Locale.ROOT, "%.1f", minutes / 60.0) to "小时"
    else -> minutes.toString() to "分钟"
}

private fun formatMetricParts(category: RankCategory, value: Int): Pair<String, String> = when (category.code) {
    "play_time" -> formatPlayMinutesValue(value)
    else -> formatNumber(value) to category.unit
}

private fun formatMetricPlain(category: RankCategory, value: Int): String {
    val (numText, unitText) = formatMetricParts(category, value)
    return "$numText $unitText"
}

private fun formatMetricMarkup(category: RankCategory, value: Int): String {
    val (numText, unitText) = formatMetricParts(category, value)
    return "[${category.metricColor}]$numText[] [${MenuV4Theme.TEXT_MUTED}]$unitText[]"
}

private fun buildPlayerNameMarkup(name: String, isTop3: Boolean, isOnline: Boolean): String = buildString {
    val baseColor = if (isTop3) "#ffffff" else MenuV4Theme.TEXT_PRIMARY
    append('[').append(baseColor).append(']').append(name).append("[]")
    if (isOnline) {
        append("  ").append(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "在线"))
    }
}

private fun buildStatusMeta(
    category: RankCategory,
    entries: List<MdtStorage.LeaderboardEntry>,
    viewerUid: String,
    viewerIndex: Int,
    selfRank: MdtStorage.LeaderboardSelfRank?,
    loadedAt: Long,
): String = buildString {
    val muted = MenuV4Theme.TEXT_MUTED
    append(MenuV4Theme.tint(muted, "前 $RANK_LIMIT 名 · 仅统计已登录账号 · ${formatUpdatedAgo(loadedAt)}"))
    append(MenuV4Theme.tint(muted, "  ·  "))
    when {
        !viewerUid.startsWith("account:") || viewerUid == "account:0" -> {
            append(MenuV4Theme.tint(MenuV4Theme.WARNING, "登录后可参与并查看我的排名"))
        }
        viewerIndex in entries.indices -> {
            val viewerValue = entries[viewerIndex].value
            append(MenuV4Theme.tint(MenuV4Theme.INFO, "我的排名 #${viewerIndex + 1} (${formatMetricPlain(category, viewerValue)})"))
        }
        selfRank?.rank != null -> {
            append(MenuV4Theme.tint(MenuV4Theme.INFO, "我的排名 #${selfRank.rank} (${formatMetricPlain(category, selfRank.value)})"))
        }
        else -> {
            append(MenuV4Theme.tint(muted, "暂未上榜 (${formatMetricPlain(category, selfRank?.value ?: 0)})"))
        }
    }
}

private fun UiContainerScope.renderRankRow(
    category: RankCategory,
    rowData: PreparedRankRow,
    colWidth: Float,
) {
    val isTop3 = rowData.rank in 1..medalStyles.size
    val isCompact = colWidth <= 440f
    val rowHeight = if (isTop3) 54f else 46f
    val badgeWidth = if (isCompact) 42f else 50f
    val hPad = if (isCompact) 8f else 12f
    val cardStyle = if (isTop3) MenuV4Theme.SURFACE_CARD else "flatBordert"

    buttonTable(
        style = cardStyle,
        margin = 0f,
        cell = { growX(); minHeight(rowHeight); padBottom(MenuV4Theme.ROW_GAP) },
    ) {
        if (isTop3) {
            val medal = medalStyles[rowData.rank - 1]
            image(
                region = "whiteui",
                width = 4f,
                scaling = Scaling.stretch,
                color = medal.accent,
                cell = { width(4f); minHeight(rowHeight); fillY() },
            )
            stack(cell = { width(badgeWidth); height(28f); padLeft(hPad); padRight(hPad); align("center") }) {
                image("whiteui", scaling = Scaling.stretch, color = medal.badgeBg, cell = { fill() })
                monoLabel(
                    text = "#${rowData.rank}",
                    color = medal.textColor,
                    align = "center",
                )
            }
        } else {
            if (rowData.isSelf) {
                image(
                    region = "whiteui",
                    width = 3f,
                    scaling = Scaling.stretch,
                    color = MenuV4Theme.INFO,
                    cell = { width(3f); minHeight(rowHeight); fillY() },
                )
            } else {
                space(width = 3f, cell = { width(3f); minHeight(rowHeight) })
            }
            monoLabel(
                text = "#${rowData.rank}",
                color = if (rowData.isSelf) MenuV4Theme.INFO else MenuV4Theme.TEXT_MUTED,
                align = "center",
                cell = { width(badgeWidth); padLeft(hPad + 1f); padRight(hPad); align("center") },
            )
        }

        table(align = "left", cell = { growX(); padTop(6f); padBottom(6f); padRight(8f); align("left") }) {
            label(
                text = buildPlayerNameMarkup(rowData.displayName, isTop3 = isTop3, isOnline = rowData.isOnline),
                align = "left",
                wrap = true,
                cell = { growX() },
            )
        }

        if (rowData.isSelf) {
            pillTag(
                text = MenuV4Theme.tint(MenuV4Theme.INFO, "我"),
                bgColor = MenuV4Theme.PILL_INFO_BG,
                accentBarColor = MenuV4Theme.INFO,
                padH = 6f,
                padV = 2f,
                cell = { padRight(8f); align("center") },
            )
        }

        label(
            text = formatMetricMarkup(category, rowData.value),
            align = "right",
            cell = { padRight(hPad + 2f); align("right") },
        )
    }
}

private suspend fun openLeaderboard(player: Player, initialCategoryIndex: Int = 0) {
    if (!ensureLeaderboardEnabled(player)) return
    val viewerUid = PlayerData[player].id
    val safeInitialIdx = initialCategoryIndex.coerceIn(0, rankCategories.lastIndex)
    val initialCategory = rankCategories[safeInitialIdx]
    val (initialSnapshot, initialSelfRank) = db {
        loadBoard(initialCategory, viewerUid, false)
    }
    if (!ensureLeaderboardEnabled(player)) return

    var currentLoadedCode = initialCategory.code
    var currentEntries = initialSnapshot.entries
    var currentSelfRank: MdtStorage.LeaderboardSelfRank? = initialSelfRank
    var currentLoadedAt = initialSnapshot.loadedAt
    var loadSeq = 0L

    MenuV4.open(
        player = player,
        title = "MDT 排行榜",
        fillScreen = true,
        timeout = 180.seconds,
    ) {
        var selectedIdx by state(safeInitialIdx, keyPrefix = "rankCatIdx")
        val safeSelectedIdx = selectedIdx.coerceIn(0, rankCategories.lastIndex)
        selectedIdx = safeSelectedIdx
        val activeCategory = rankCategories[safeSelectedIdx]
        if (currentLoadedCode != activeCategory.code || !activeCategory.isCurrent(currentLoadedAt)) {
            val (reloaded, reloadedSelf) = db {
                loadBoard(activeCategory, viewerUid, false)
            }
            currentLoadedCode = activeCategory.code
            currentEntries = reloaded.entries
            currentSelfRank = reloadedSelf
            currentLoadedAt = reloaded.loadedAt
        }

        suspend fun switchOrReload(targetMenu: MenuV4, targetIdx: Int, force: Boolean): Boolean {
            if (!ensureLeaderboardEnabled(player)) {
                targetMenu.close()
                return false
            }
            val nextIdx = targetIdx.coerceIn(0, rankCategories.lastIndex)
            val targetCategory = rankCategories[nextIdx]
            selectedIdx = nextIdx
            val reqSeq = ++loadSeq
            val (snapshot, selfRank) = db {
                loadBoard(targetCategory, viewerUid, force)
            }
            if (targetMenu.isClosed || reqSeq != loadSeq) return false
            if (!ensureLeaderboardEnabled(player)) {
                targetMenu.close()
                return false
            }
            currentLoadedCode = targetCategory.code
            currentEntries = snapshot.entries
            currentSelfRank = selfRank
            currentLoadedAt = snapshot.loadedAt
            targetMenu.updateRegion("rankBody")
            return true
        }

        ui {
            val selfMenu = this@open

            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("排行榜")
                    row()
                }
                filterChipBar(
                    chips = if (isDatabaseFeatureEnabled(DatabaseFeature.StockMarket)) rankChips else rankChips.filterNot { it.key.startsWith("stock_") },
                    selectedKeys = setOf(rankCategories[selectedIdx].code),
                    group = "rankCategoryGroup",
                    idPrefix = "rank_chip_",
                    style = "flatTogglet",
                    chipHeight = MenuV4Theme.CHIP_HEIGHT,
                    onSelect = { key, _ ->
                        val targetIdx = rankCategories.indexOfFirst { it.code == key }
                        if (targetIdx >= 0) {
                            val cached = rankCache.getIfPresent(key)
                            val isFreshSameBoard = targetIdx == selectedIdx &&
                                currentLoadedCode == key &&
                                cached != null &&
                                cached.loadedAt == currentLoadedAt &&
                                rankCategories[targetIdx].isCurrent(currentLoadedAt) &&
                                System.currentTimeMillis() - cached.loadedAt <= RANK_CACHE_TTL_MILLIS
                            if (!isFreshSameBoard) {
                                switchOrReload(selfMenu, targetIdx, force = false)
                            }
                        }
                    },
                    cell = { growX(); padBottom(4f) },
                )
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 2f)
            }

            row()

            region("rankBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) }) {
                val category = rankCategories[selectedIdx.coerceIn(0, rankCategories.lastIndex)]
                val entries = currentEntries
                val viewerUid = PlayerData[player].id
                val viewerIndex = entries.indexOfFirst { it.uid == viewerUid }
                val refreshAct = action("rank_refresh") {
                    val activeIdx = selectedIdx.coerceIn(0, rankCategories.lastIndex)
                    if (switchOrReload(selfMenu, activeIdx, force = true)) {
                        MenuV4Toast.info(
                            player,
                            MenuV4Theme.tint(MenuV4Theme.INFO, "已刷新${rankCategories[activeIdx].title}"),
                            1.8f,
                        )
                    }
                }

                table(cell = { growX(); padTop(4f); padBottom(6f); padLeft(2f); padRight(2f) }) {
                    table(align = "left", cell = { growX(); align("left") }) {
                        label(
                            text = buildString {
                                append(MenuV4Theme.tint(MenuV4Theme.ACCENT, category.title))
                                append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "  ·  "))
                                append(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, category.description))
                            },
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                        row()
                        label(
                            text = buildStatusMeta(category, entries, viewerUid, viewerIndex, currentSelfRank, currentLoadedAt),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                    iconTextButton(
                        id = "rank_refresh_btn",
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "刷新"),
                        icon = "refresh",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = refreshAct,
                        cell = { height(36f); minWidth(80f); padLeft(8f); align("right") },
                    )
                }

                row()

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    val preparedRows = entries.mapIndexed { index, entry ->
                        val online = onlineName(entry.uid)?.takeIf { it.isNotBlank() }
                        PreparedRankRow(
                            rank = index + 1,
                            displayName = resolveDisplayName(entry, online),
                            value = entry.value,
                            isOnline = online != null,
                            isSelf = entry.uid == viewerUid,
                        )
                    }
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = 590f, compactWidth = 420f) { colWidth ->
                        if (preparedRows.isEmpty()) {
                            emptyState(
                                message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "暂无排行数据"),
                                icon = "players",
                                actionText = "刷新榜单",
                                onAction = refreshAct,
                            )
                        } else {
                            preparedRows.forEachIndexed { idx, rowData ->
                                if (idx > 0) row()
                                renderRankRow(category, rowData, colWidth)
                            }
                        }
                    }
                }
            }
        }
    }
}

listenTo<TrustPointChangedEvent> {
    clearRankCache("points_current", "points_total")
}

listenTo<ReputationChangedEvent> {
    clearRankCache("received_likes", "received_dislikes", "given_likes", "given_dislikes")
}

listenTo<RecognitionChangedEvent> {
    clearRankCache("received_recognitions", "given_recognitions")
}

listenTo<ForumPostCreatedEvent> {
    clearRankCache("forum_posts")
}

listenTo<AchievementCompletedEvent> {
    clearRankCache("achievements")
}

listenTo<PlayerTitleChangedEvent> {
    clearRankCache("titles")
}

listenTo<RedPacketSentEvent> {
    clearRankCache("redpacket_sent")
}

listenTo<DatabaseFeatureChangedEvent> {
    if (feature == DatabaseFeature.Leaderboard || feature == DatabaseFeature.StockMarket) {
        rankGeneration.incrementAndGet()
        clearRankCache()
    }
}

command("rank", "打开MDT排行榜") {
    aliases = listOf("leaderboard", "排行榜", "排行")
    attr(ClientOnly)
    body {
        if (!leaderboardEnabled()) returnReply("[yellow]排行榜系统已被管理员关闭，请联系管理员。".with())
        openLeaderboard(player!!)
    }
}
