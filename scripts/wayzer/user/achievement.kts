@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("coreMindustry/menu", "成就菜单")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/user/seniorityLevel", "资历等级")
@file:Depends("wayzer/user/trustPoint", "MDC")
@file:Depends("wayzer/ext/playerReputation", "赞踩数据")
@file:Depends("wayzer/ext/playerRecognition", "认可数据")
@file:Depends("wayzer/user/playerTitle", "称号奖励")

package wayzer.user

import arc.util.Scaling
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.actionRow
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.hasPermission
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.progressBar
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.AchievementCompletedEvent
import wayzer.lib.ForumPostCreatedEvent
import wayzer.lib.LotteryDrawnEvent
import wayzer.lib.PlayerData
import wayzer.lib.PlayerTitleChangedEvent
import wayzer.lib.RandomFormChangedEvent
import wayzer.lib.RecognitionChangedEvent
import wayzer.lib.RedPacketClaimedEvent
import wayzer.lib.RedPacketSentEvent
import wayzer.lib.ReputationChangedEvent
import wayzer.lib.SeniorityLevelChangedEvent
import wayzer.lib.ShopPurchaseEvent
import wayzer.lib.TrustLevelChangedEvent
import wayzer.lib.TrustPointChangedEvent
import wayzer.lib.isDatabaseFeatureEnabled
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

private data class AchievementTitleReward(
    val code: String,
    val displayName: String,
)

private data class AchievementDefinition(
    val code: String,
    val name: String,
    val requirement: String = "暂无公开要求",
    val rewardPoints: Int = 0,
    val titleRewards: List<AchievementTitleReward> = emptyList(),
    val hidden: Boolean = false,
    val special: Boolean = false,
    val custom: Boolean = false,
    val conditionType: String? = null,
    val conditionValue: String? = null,
    val condition: (AchievementCheckState) -> Boolean = { false },
)

private data class AchievementTarget(
    val uid: String,
    val name: String,
    val player: Player?,
)

private data class AchievementCheckState(
    val stats: MdtStorage.AchievementStatsSnapshot,
    val trustOrder: Int,
    val seniorityOrder: Int,
)

private data class ConditionPreset(
    val code: String,
    val name: String,
    val description: String,
    val valueHint: String,
    val defaultValue: String,
    val check: (AchievementCheckState, String) -> Boolean,
)

private data class CustomAchievementCacheEntry(
    val items: List<MdtStorage.CustomAchievementRecord>,
    val loadedAt: Long,
)

private val shanghaiZone = ZoneId.of("Asia/Shanghai")
private val trustLevel = contextScript<TrustLevel>()
private val seniorityLevel = contextScript<SeniorityLevel>()
private val trustPoint = contextScript<TrustPoint>()
private val playerTitle = contextScript<PlayerTitle>()

private val CUSTOM_ACHIEVEMENT_CACHE_TTL_MILLIS = 60_000L
private val CUSTOM_ACHIEVEMENT_CODE_REGEX = Regex("[a-zA-Z0-9_\\-]{2,64}")
private val ACHIEVEMENT_CHECK_DEBOUNCE_MILLIS by config.key(1_200L, "成就自动检测防抖时间(ms)，用于合并连续点赞/点踩/认可/MDC等事件")

private val completedAchievementCache: Cache<String, Set<String>> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterWrite(Duration.ofMinutes(1))
    .build()
@Volatile
private var customAchievementCache: CustomAchievementCacheEntry? = null
private val pendingAchievementChecks = ConcurrentHashMap<String, Job>()

private suspend fun <T> db(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private fun achievementEnabled(): Boolean =
    isDatabaseFeatureEnabled(DatabaseFeature.Achievement)

private fun achievementDisabledMessage(): String =
    "[yellow]成就系统已被管理员关闭，请联系管理员。"

private fun ensureAchievementEnabled(player: Player): Boolean {
    if (achievementEnabled()) return true
    player.sendMessage(achievementDisabledMessage())
    return false
}

private fun titleReward(code: String, displayName: String): AchievementTitleReward {
    val normalized = if (displayName.endsWith("[]")) displayName else "$displayName[]"
    return AchievementTitleReward(code, normalized)
}

private fun today(): LocalDate = LocalDate.now(shanghaiZone)

private fun intValue(value: String): Int = value.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
private fun longValue(value: String): Long = value.trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L

private fun currentMonthDay(): String {
    val now = today()
    return "%02d-%02d".format(now.monthValue, now.dayOfMonth)
}

private val conditionPresets = listOf(
    ConditionPreset("received_likes", "获赞数", "累计收到的点赞数达到指定值。", "输入需要的获赞数，例如 10", "10") { state, value ->
        state.stats.reputation.receivedLikes >= intValue(value)
    },
    ConditionPreset("given_likes", "点赞数", "累计给其他人的点赞数达到指定值。", "输入需要的点赞数，例如 10", "10") { state, value ->
        state.stats.reputation.givenLikes >= intValue(value)
    },
    ConditionPreset("received_dislikes", "被踩数", "累计收到的点踩数达到指定值，一般建议用于趣味/隐藏成就。", "输入需要的被踩数，例如 5", "5") { state, value ->
        state.stats.reputation.receivedDislikes >= intValue(value)
    },
    ConditionPreset("given_dislikes", "点踩数", "累计给其他人的点踩数达到指定值。", "输入需要的点踩数，例如 5", "5") { state, value ->
        state.stats.reputation.givenDislikes >= intValue(value)
    },
    ConditionPreset("received_recognitions", "获认可数", "累计收到的认可数达到指定值。", "输入需要的获认可数，例如 1", "1") { state, value ->
        state.stats.recognition.received >= intValue(value)
    },
    ConditionPreset("given_recognitions", "认可他人数", "累计认可其他人的次数达到指定值。", "输入需要的认可次数，例如 1", "1") { state, value ->
        state.stats.recognition.given >= intValue(value)
    },
    ConditionPreset("forum_posts", "发帖数", "累计发帖数达到指定值。", "输入需要的发帖数，例如 1", "1") { state, value ->
        state.stats.forumPosts >= intValue(value)
    },
    ConditionPreset("play_hours", "在线小时", "累计在线小时数达到指定值。", "输入需要的在线小时，例如 16", "1") { state, value ->
        state.stats.playMillis >= longValue(value) * 60L * 60L * 1000L
    },
    ConditionPreset("current_mdc", "当前MDC", "当前持有 MDC 达到指定值。", "输入需要的当前MDC，例如 100", "100") { state, value ->
        state.stats.points.current >= intValue(value)
    },
    ConditionPreset("total_mdc", "累计MDC", "历史累计获得 MDC 达到指定值。", "输入需要的累计MDC，例如 600", "600") { state, value ->
        state.stats.points.total >= intValue(value)
    },
    ConditionPreset("trust_level", "信任等级", "信任等级至少达到指定等级。", "输入 0/1/2/3/3+/3++/4", "1") { state, value ->
        state.trustOrder >= with(trustLevel) { trustLevelOrder(value) }
    },
    ConditionPreset("seniority_level", "资历等级", "资历等级至少达到指定等级。", "输入 0/1/2/3/4", "1") { state, value ->
        state.seniorityOrder >= with(seniorityLevel) { seniorityLevelOrder(value) }
    },
    ConditionPreset("login_date", "特定日期在线/登录", "在指定日期触发检测即可完成；玩家加入时会自动检测。", "输入 MM-dd 或 yyyy-MM-dd，例如 06-01", currentMonthDay()) { _, value ->
        val now = today()
        val fixed = value.trim()
        fixed == currentMonthDay() || fixed == now.toString() || fixed == "${now.monthValue}-${now.dayOfMonth}"
    },
    ConditionPreset("login_hour", "特定小时在线/登录", "在指定小时触发检测即可完成。", "输入 0-23，例如 0 表示凌晨0点这一小时", "0") { _, value ->
        LocalTime.now(shanghaiZone).hour == (value.trim().toIntOrNull() ?: -1).coerceIn(-1, 23)
    },
)
private val conditionPresetByCode = conditionPresets.associateBy { it.code }

private val achievements = listOf(
    AchievementDefinition(
        code = "level_1_verified",
        name = "已认证",
        requirement = "完成账号认证/达到信任1级。",
        rewardPoints = 5,
        condition = { state -> state.trustOrder >= with(trustLevel) { trustLevelOrder("1") } },
    ),
    AchievementDefinition(
        code = "level_2",
        name = "升到2级",
        requirement = "信任等级至少达到2级。",
        rewardPoints = 10,
        titleRewards = listOf(titleReward("member", "[green][成员]")),
        condition = { state -> state.trustOrder >= with(trustLevel) { trustLevelOrder("2") } },
    ),
    AchievementDefinition(
        code = "level_3",
        name = "升到3级",
        requirement = "信任等级至少达到3级。",
        rewardPoints = 50,
        titleRewards = listOf(titleReward("active_player", "[pink][活跃玩家]")),
        condition = { state -> state.trustOrder >= with(trustLevel) { trustLevelOrder("3") } },
    ),
    AchievementDefinition(
        code = "level_3_plus",
        name = "升到3+级",
        requirement = "信任等级至少达到3+级。",
        rewardPoints = 100,
        condition = { state -> state.trustOrder >= with(trustLevel) { trustLevelOrder("3+") } },
    ),
    AchievementDefinition(
        code = "first_like_given",
        name = "首次回应",
        requirement = "累计给其他玩家点赞至少1次。",
        rewardPoints = 5,
        condition = { it.stats.reputation.givenLikes >= 1 },
    ),
    AchievementDefinition(
        code = "first_forum_post",
        name = "首次发贴",
        requirement = "累计发帖至少1次。",
        rewardPoints = 5,
        condition = { it.stats.forumPosts >= 1 },
    ),
    AchievementDefinition(
        code = "first_recognition_received",
        name = "第一次认可",
        requirement = "累计收到认可至少1次。",
        rewardPoints = 20,
        condition = { it.stats.recognition.received >= 1 },
    ),
    AchievementDefinition(
        code = "received_10_likes",
        name = "受到赞赏",
        requirement = "累计收到点赞至少10次。",
        rewardPoints = 20,
        condition = { it.stats.reputation.receivedLikes >= 10 },
    ),
    AchievementDefinition(
        code = "given_10_likes",
        name = "出于爱",
        requirement = "累计给其他玩家点赞至少10次。",
        rewardPoints = 10,
        condition = { it.stats.reputation.givenLikes >= 10 },
    ),
    AchievementDefinition(
        code = "thanks",
        name = "谢谢",
        requirement = "累计收到点赞至少10次，且累计给其他玩家点赞至少20次。",
        rewardPoints = 30,
        condition = {
            it.stats.let { it.reputation.receivedLikes >= 10 && it.reputation.givenLikes >= 20 }
        },
    ),
    AchievementDefinition(
        code = "solution_agency",
        name = "解决方案机构",
        requirement = "累计收到点赞至少100次，且累计收到认可至少20次。",
        rewardPoints = 200,
        titleRewards = listOf(titleReward("solution_agency", "[gold][解决方案机构]")),
        hidden = true,
        condition = {
            it.stats.let { it.reputation.receivedLikes >= 100 && it.recognition.received >= 20 }
        },
    ),
    AchievementDefinition(
        code = "children_day",
        name = "儿童节！",
        requirement = "在6月1日登录/在线并触发成就检测。",
        rewardPoints = 20,
        condition = {
            val now = today()
            now.monthValue == 6 && now.dayOfMonth == 1
        },
    ),
    AchievementDefinition(
        code = "new_year",
        name = "元旦快乐",
        requirement = "在1月1日登录/在线并触发成就检测。",
        titleRewards = listOf(titleReward("new_year_new_start", "[red][新年新气象]")),
        condition = {
            val now = today()
            now.monthValue == 1 && now.dayOfMonth == 1
        },
    ),
    AchievementDefinition(
        code = "playtime_10h",
        name = "日积月累",
        requirement = "累计在线游戏时长达到 10 小时。",
        rewardPoints = 20,
        condition = { it.stats.playMillis >= 10L * 3_600_000L },
    ),
    AchievementDefinition(
        code = "playtime_50h",
        name = "常驻基建狂",
        requirement = "累计在线游戏时长达到 50 小时。",
        rewardPoints = 60,
        titleRewards = listOf(titleReward("veteran_builder", "[cyan][老矿工]")),
        condition = { it.stats.playMillis >= 50L * 3_600_000L },
    ),
    AchievementDefinition(
        code = "first_redpacket_sent",
        name = "慷慨散财",
        requirement = "累计发出至少 1 个个人 MDC 红包。",
        rewardPoints = 5,
        condition = { it.stats.sentRedPacketsCount >= 1 },
    ),
    AchievementDefinition(
        code = "redpacket_generous",
        name = "大红大紫",
        requirement = "累计发出个人 MDC 红包总额达到 500 MDC。",
        rewardPoints = 30,
        titleRewards = listOf(titleReward("redpacket_god", "[crimson][财神到]")),
        condition = { it.stats.sentRedPacketsAmount >= 500 },
    ),
    AchievementDefinition(
        code = "redpacket_claimer_10",
        name = "抢包达人",
        requirement = "累计抢到至少 10 个红包（含全服共振红包）。",
        rewardPoints = 15,
        condition = { it.stats.claimedRedPacketsCount >= 10 },
    ),
    AchievementDefinition(
        code = "random_form_first",
        name = "百变星君",
        requirement = "使用 /randomform 变换至少一次随机形态。",
        rewardPoints = 5,
        condition = { it.stats.hasUsedRandomForm },
    ),
    AchievementDefinition(
        code = "protocol_collector",
        name = "协议觉醒",
        requirement = "通过 /lottery 抽奖或 /skillshop 商店解锁至少 1 项协议技能。",
        rewardPoints = 30,
        condition = { it.stats.ownedProtocolsCount >= 1 },
    ),
    AchievementDefinition(
        code = "title_collector_5",
        name = "名号响亮",
        requirement = "累计拥有至少 5 个不同称号。",
        rewardPoints = 25,
        condition = { it.stats.ownedTitlesCount >= 5 },
    ),
    AchievementDefinition(
        code = "seed_user",
        name = "种子用户",
        requirement = "特殊成就：由管理员授予。",
        rewardPoints = 10,
        titleRewards = listOf(titleReward("seed_user", "[green][ [gold]种子[pink]用户[green] ]")),
        special = true,
    ),
    AchievementDefinition(
        code = "contributor",
        name = "贡献者",
        requirement = "特殊成就：由管理员授予。",
        titleRewards = listOf(titleReward("contributor", "[gold][贡献者]")),
        special = true,
    ),
)

private fun loadCustomAchievementRecords(includeDisabled: Boolean = false, forceRefresh: Boolean = false): List<MdtStorage.CustomAchievementRecord> {
    val now = System.currentTimeMillis()
    val cached = customAchievementCache
    val records = if (!forceRefresh && cached != null && now - cached.loadedAt <= CUSTOM_ACHIEVEMENT_CACHE_TTL_MILLIS) {
        cached.items
    } else {
        MdtStorage.listCustomAchievements(includeDisabled = true).also {
            customAchievementCache = CustomAchievementCacheEntry(it, now)
        }
    }
    return if (includeDisabled) records else records.filter { it.enabled }
}

private fun invalidateCustomAchievementCache() {
    customAchievementCache = null
}

private fun customAchievementToDefinition(record: MdtStorage.CustomAchievementRecord): AchievementDefinition {
    val titleCode = record.titleCode
    val titleDisplay = record.titleDisplay
    val titleRewards = if (!titleCode.isNullOrBlank() && !titleDisplay.isNullOrBlank()) {
        listOf(titleReward(titleCode, titleDisplay))
    } else emptyList()
    return AchievementDefinition(
        code = record.code,
        name = record.name,
        requirement = conditionText(record),
        rewardPoints = record.rewardPoints,
        titleRewards = titleRewards,
        hidden = record.hidden,
        custom = true,
        conditionType = record.conditionType,
        conditionValue = record.conditionValue,
    )
}

private fun allAchievementDefinitions(includeDisabledCustom: Boolean = false): List<AchievementDefinition> =
    achievements + loadCustomAchievementRecords(includeDisabledCustom).map { customAchievementToDefinition(it) }

private fun achievementByCode(includeDisabledCustom: Boolean = true): Map<String, AchievementDefinition> =
    allAchievementDefinitions(includeDisabledCustom).associateBy { it.code }

private fun evaluateCustomAchievement(
    state: AchievementCheckState,
    record: MdtStorage.CustomAchievementRecord,
): Boolean {
    if (!record.enabled) return false
    val preset = conditionPresetByCode[record.conditionType] ?: return false
    return runCatching { preset.check(state, record.conditionValue) }.getOrDefault(false)
}

private fun conditionText(record: MdtStorage.CustomAchievementRecord): String {
    val preset = conditionPresetByCode[record.conditionType]
    return if (preset == null) "[red]未知条件:${record.conditionType}"
    else "${preset.name}：${record.conditionValue}"
}

private fun completedAchievements(uid: String): Set<String> =
    completedAchievementCache.get(uid) { MdtStorage.completedAchievements(uid) }

private fun isAchievementCompleted(completed: Set<String>, code: String): Boolean = code in completed

private fun onlinePlayerByUid(uid: String, player: Player?): Player? =
    player?.takeIf { Groups.player.contains(it) && PlayerData[it].id == uid }
        ?: Groups.player.find { PlayerData[it].id == uid }

private fun displayName(uid: String, player: Player? = null): String =
    player?.name ?: PlayerData.findByShortId(uid)?.name ?: uid

private fun rewardText(achievement: AchievementDefinition): String {
    val parts = mutableListOf<String>()
    if (achievement.rewardPoints > 0) parts += "${achievement.rewardPoints} MDC"
    if (achievement.titleRewards.isNotEmpty()) parts += "称号奖励*${achievement.titleRewards.size}"
    return parts.joinToString("+").ifBlank { "无" }
}

private fun requirementText(achievement: AchievementDefinition): String =
    achievement.requirement.ifBlank { "暂无公开要求" }

private fun emitAchievementCompleted(uid: String, achievement: AchievementDefinition) {
    launch { AchievementCompletedEvent(uid, achievement.code).emitAsync() }
}

private fun giveRewards(uid: String, achievement: AchievementDefinition) {
    if (achievement.rewardPoints > 0 && uid.startsWith("account:")) {
        with(trustPoint) { addTrustPoints(uid, achievement.rewardPoints, "Achievement:${achievement.code}") }
    }
    achievement.titleRewards.forEach { reward ->
        with(playerTitle) { grantTitle(uid, "ach_${reward.code}", reward.displayName, "成就奖励：${achievement.name}") }
    }
}

private suspend fun completeAchievement(uid: String, achievement: AchievementDefinition, player: Player?): Boolean {
    if (!achievementEnabled()) return false
    val completed = db {
        // 先落盘“已完成”，再发奖励，避免奖励触发的MDC/等级事件导致重复领奖。
        if (!MdtStorage.completeAchievement(uid, achievement.code, if (achievement.special) "admin" else "auto")) return@db false
        completedAchievementCache.asMap().computeIfPresent(uid) { _, codes -> codes + achievement.code }
        giveRewards(uid, achievement)
        emitAchievementCompleted(uid, achievement)
        true
    }
    if (!completed) return false

    val grantedRewardText = if (achievement.rewardPoints > 0 && !uid.startsWith("account:")) {
        "${rewardText(achievement)} [gray](未登录不发放MDC)"
    } else {
        rewardText(achievement)
    }
    withContext(Dispatchers.game) {
        val online = onlinePlayerByUid(uid, player)
        online?.sendMessage("[green]你完成了[gold]${achievement.name}[green]！奖励:$grantedRewardText")
        if (achievement.hidden) {
            broadcast("[gold]${displayName(uid, online)}[yellow]完成了隐藏成就：[gold]${achievement.name}[yellow]！".with())
        }
    }
    return true
}

private suspend fun checkAchievements(uid: String, player: Player?): Int = withContext(Dispatchers.IO) {
    if (!achievementEnabled()) return@withContext 0
    val levelOverride = withContext(Dispatchers.game) {
        val online = onlinePlayerByUid(uid, player)
        when {
            online == null -> null
            !PlayerData[online].authed -> "0"
            online.admin -> "4"
            else -> null
        }
    }
    val completed = completedAchievements(uid)
    val state = AchievementCheckState(
        stats = MdtStorage.getAchievementStatsSnapshot(uid),
        trustOrder = with(trustLevel) { levelOverride?.let { trustLevelOrder(it) } ?: getTrustLevelOrder(uid) },
        seniorityOrder = with(seniorityLevel) { levelOverride?.let { seniorityLevelOrder(it) } ?: getSeniorityLevelOrder(uid) },
    )

    var completedCount = 0
    achievements.asSequence()
        .filter { !it.special && !isAchievementCompleted(completed, it.code) && it.condition(state) }
        .forEach { if (completeAchievement(uid, it, player)) completedCount++ }
    val enabledCustom = loadCustomAchievementRecords(includeDisabled = false)
    if (enabledCustom.isNotEmpty()) {
        val refreshedCompleted = if (completedCount > 0) completedAchievements(uid) else completed
        enabledCustom.asSequence()
            .filter { !isAchievementCompleted(refreshedCompleted, it.code) }
            .filter { evaluateCustomAchievement(state, it) }
            .map { customAchievementToDefinition(it) }
            .forEach { if (completeAchievement(uid, it, player)) completedCount++ }
    }
    completedCount
}

private suspend fun checkOnlineAchievements(): Int {
    val targets = withContext(Dispatchers.game) { Groups.player.map { PlayerData[it].id to it } }
    return targets.sumOf { (uid, player) -> checkAchievements(uid, player) }
}

private fun scheduleAchievementCheck(uid: String, player: Player? = null, reason: String = "event") {
    if (!achievementEnabled()) {
        pendingAchievementChecks.remove(uid)?.cancel()
        return
    }
    val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        delay(ACHIEVEMENT_CHECK_DEBOUNCE_MILLIS.coerceAtLeast(0L))
        if (!pendingAchievementChecks.remove(uid, currentCoroutineContext().job)) return@launch
        runCatching {
            checkAchievements(uid, player)
        }.onFailure {
            if (it is CancellationException) throw it
            logger.warning("成就自动检测失败(reason=$reason, uid=$uid): ${it.message}")
        }
    }
    pendingAchievementChecks.put(uid, job)?.cancel()
    job.start()
}

private fun scheduleAchievementCheck(uids: Iterable<String>, reason: String = "event") {
    uids.distinct().forEach { scheduleAchievementCheck(it, reason = reason) }
}

private data class AchievementProgress(
    val text: String,
    val ratio: Float?,
)

private data class AchievementPageSnapshot(
    val defs: List<AchievementDefinition>,
    val completed: Set<String>,
    val stats: MdtStorage.AchievementStatsSnapshot,
    val completedCount: Int,
    val earnedMdc: Int,
)

private val ACHIEVEMENT_PAGE_SIZE = 8
private val ACHIEVEMENT_ADMIN_PAGE_SIZE = 6
private val ACHIEVEMENT_HELP_PAGE_SIZE = 5
private val ACHIEVEMENT_PAGE_TIMEOUT_SECONDS = 300
private val ACHIEVEMENT_ADMIN_TIMEOUT_SECONDS = 180
private val PILL_SUCCESS_BG = "#163022e0"

private suspend fun showAchievement(uid: String, player: Player, achievement: AchievementDefinition) {
    if (!ensureAchievementEnabled(player)) return
    if (!db { isAchievementCompleted(completedAchievements(uid), achievement.code) }) {
        val requirement = requirementText(achievement)
        player.sendMessage(
            if (achievement.hidden) {
                "[yellow]这是隐藏成就，尚未完成前不会显示名字和奖励\n[cyan]达成要求：[white]$requirement"
            } else {
                "[yellow]你还没有完成成就：[white]${achievement.name}[]\n[cyan]达成要求：[white]$requirement\n[gray]奖励：${rewardText(achievement)}"
            }
        )
        return
    }
    broadcast("[gold]${player.name}[white]正在展示ta的[accent]${achievement.name}[gold]成就！[white] 奖励：${rewardText(achievement)}".with())
}

private fun ratioProgress(label: String, current: Long, target: Long, unit: String = ""): AchievementProgress? {
    if (target <= 0L) return null
    val clamped = current.coerceIn(0L, target)
    return AchievementProgress(
        text = "$label $clamped/$target$unit",
        ratio = (clamped.toFloat() / target.toFloat()).coerceIn(0f, 1f),
    )
}

private fun computeAchievementProgress(
    achievement: AchievementDefinition,
    stats: MdtStorage.AchievementStatsSnapshot,
): AchievementProgress? {
    val cType = achievement.conditionType
    val cValue = achievement.conditionValue
    if (cType != null && cValue != null) {
        return when (cType) {
            "received_likes" -> ratioProgress("获赞", stats.reputation.receivedLikes.toLong(), intValue(cValue).toLong())
            "given_likes" -> ratioProgress("点赞", stats.reputation.givenLikes.toLong(), intValue(cValue).toLong())
            "received_dislikes" -> ratioProgress("被踩", stats.reputation.receivedDislikes.toLong(), intValue(cValue).toLong())
            "given_dislikes" -> ratioProgress("点踩", stats.reputation.givenDislikes.toLong(), intValue(cValue).toLong())
            "received_recognitions" -> ratioProgress("获认可", stats.recognition.received.toLong(), intValue(cValue).toLong())
            "given_recognitions" -> ratioProgress("认可他人", stats.recognition.given.toLong(), intValue(cValue).toLong())
            "forum_posts" -> ratioProgress("发帖", stats.forumPosts.toLong(), intValue(cValue).toLong())
            "play_hours" -> ratioProgress("在线", stats.playMillis / 3_600_000L, longValue(cValue), "h")
            "current_mdc" -> ratioProgress("当前 MDC", stats.points.current.toLong(), intValue(cValue).toLong())
            "total_mdc" -> ratioProgress("累计 MDC", stats.points.total.toLong(), intValue(cValue).toLong())
            else -> null
        }
    }
    return when (achievement.code) {
        "first_like_given" -> ratioProgress("点赞", stats.reputation.givenLikes.toLong(), 1L)
        "first_forum_post" -> ratioProgress("发帖", stats.forumPosts.toLong(), 1L)
        "first_recognition_received" -> ratioProgress("获认可", stats.recognition.received.toLong(), 1L)
        "received_10_likes" -> ratioProgress("获赞", stats.reputation.receivedLikes.toLong(), 10L)
        "given_10_likes" -> ratioProgress("点赞", stats.reputation.givenLikes.toLong(), 10L)
        "thanks" -> {
            val r = stats.reputation.receivedLikes.coerceIn(0, 10)
            val g = stats.reputation.givenLikes.coerceIn(0, 20)
            AchievementProgress("获赞 $r/10 · 点赞 $g/20", ((r / 10f) + (g / 20f)) / 2f)
        }
        "solution_agency" -> {
            val r = stats.reputation.receivedLikes.coerceIn(0, 100)
            val rec = stats.recognition.received.coerceIn(0, 20)
            AchievementProgress("获赞 $r/100 · 获认可 $rec/20", ((r / 100f) + (rec / 20f)) / 2f)
        }
        "playtime_10h" -> ratioProgress("在线", stats.playMillis / 3_600_000L, 10L, "h")
        "playtime_50h" -> ratioProgress("在线", stats.playMillis / 3_600_000L, 50L, "h")
        "first_redpacket_sent" -> ratioProgress("发红包", stats.sentRedPacketsCount.toLong(), 1L, "个")
        "redpacket_generous" -> ratioProgress("发包总额", stats.sentRedPacketsAmount.toLong(), 500L, " MDC")
        "redpacket_claimer_10" -> ratioProgress("抢红包", stats.claimedRedPacketsCount.toLong(), 10L, "次")
        "random_form_first" -> ratioProgress("变身", if (stats.hasUsedRandomForm) 1L else 0L, 1L)
        "protocol_collector" -> ratioProgress("协议", stats.ownedProtocolsCount.toLong(), 1L, "个")
        "title_collector_5" -> ratioProgress("称号", stats.ownedTitlesCount.toLong(), 5L, "个")
        else -> null
    }
}

private suspend fun loadAchievementPageSnapshot(uid: String, player: Player, runCheck: Boolean): AchievementPageSnapshot {
    if (runCheck) checkAchievements(uid, player)
    return db {
        val completed = completedAchievements(uid)
        val defs = allAchievementDefinitions(includeDisabledCustom = false)
        val knownCodes = defs.mapTo(hashSetOf()) { it.code }
        val completedCount = completed.count { it in knownCodes }
        val earnedMdc = defs.asSequence()
            .filter { isAchievementCompleted(completed, it.code) }
            .sumOf { it.rewardPoints }
        val stats = MdtStorage.getAchievementStatsSnapshot(uid)
        AchievementPageSnapshot(defs, completed, stats, completedCount, earnedMdc)
    }
}

private fun compactRewardBadgeText(achievement: AchievementDefinition): String? {
    val hasPts = achievement.rewardPoints > 0
    val titleCount = achievement.titleRewards.size
    return when {
        hasPts && titleCount > 0 -> "+${achievement.rewardPoints} MDC · 称号"
        hasPts -> "+${achievement.rewardPoints} MDC"
        titleCount > 1 -> "称号*$titleCount"
        titleCount == 1 -> "称号奖励"
        else -> null
    }
}

private fun achievementAccentColor(achievement: AchievementDefinition, unlocked: Boolean): String = when {
    unlocked && (achievement.special || achievement.hidden) -> MenuV4Theme.ACCENT
    unlocked -> MenuV4Theme.SUCCESS
    else -> MenuV4Theme.DIVIDER_SUBTLE
}

private fun buildFilterChips(snapshot: AchievementPageSnapshot): List<MenuV4Chip> {
    val total = snapshot.defs.size
    val unlocked = snapshot.completedCount
    val locked = (total - unlocked).coerceAtLeast(0)
    val special = snapshot.defs.count { it.special }
    val hidden = snapshot.defs.count { it.hidden }
    val custom = snapshot.defs.count { it.custom }
    return buildList {
        add(MenuV4Chip("all", "全部 $total", "list"))
        add(MenuV4Chip("unlocked", "已解锁 $unlocked", "ok"))
        add(MenuV4Chip("locked", "未解锁 $locked", "lock"))
        if (special > 0) add(MenuV4Chip("special", "特殊 $special", "star"))
        if (hidden > 0) add(MenuV4Chip("hidden", "隐藏 $hidden", "effect"))
        if (custom > 0) add(MenuV4Chip("custom", "自定义 $custom", "edit"))
    }
}

private fun filterAchievements(snapshot: AchievementPageSnapshot, filterKey: String): List<AchievementDefinition> =
    when (filterKey) {
        "unlocked" -> snapshot.defs.filter { isAchievementCompleted(snapshot.completed, it.code) }
        "locked" -> snapshot.defs.filter { !isAchievementCompleted(snapshot.completed, it.code) }
        "special" -> snapshot.defs.filter { it.special }
        "hidden" -> snapshot.defs.filter { it.hidden }
        "custom" -> snapshot.defs.filter { it.custom }
        else -> snapshot.defs
    }

private fun filterHeadingTitle(filterKey: String): String = when (filterKey) {
    "unlocked" -> "已解锁成就"
    "locked" -> "待解锁成就"
    "special" -> "特殊荣誉成就"
    "hidden" -> "隐藏成就"
    "custom" -> "自定义成就"
    else -> "成就荣誉墙"
}

private fun filterHeadingColor(filterKey: String): String = when (filterKey) {
    "unlocked" -> MenuV4Theme.SUCCESS
    "locked" -> MenuV4Theme.TEXT_MUTED
    "special" -> MenuV4Theme.EPIC
    "hidden" -> MenuV4Theme.ACCENT
    "custom" -> MenuV4Theme.INFO
    else -> MenuV4Theme.ACCENT
}

private fun UiContainerScope.ribbonModal(
    desktopWidth: Float = MenuV4Theme.WIDTH_MODAL,
    compactWidth: Float = MenuV4Theme.WIDTH_MODAL_COMPACT,
    breakpoint: Int = MenuV4Theme.BP_COMPACT_MODAL,
    ribbonColor: String = MenuV4Theme.ACCENT,
    innerMargin: Float = 14f,
    content: UiContainerScope.() -> Unit,
) {
    responsiveModal(
        desktopWidth = desktopWidth,
        compactWidth = compactWidth,
        breakpoint = breakpoint,
        background = null,
        margin = 0f,
    ) {
        image(
            region = "whiteui",
            height = 3f,
            scaling = Scaling.stretch,
            color = ribbonColor,
            cell = { growX(); height(3f) },
        )
        row()
        table(
            background = MenuV4Theme.SURFACE_TOOLBAR,
            margin = innerMargin,
            align = "top",
            cell = { growX() },
            content = content,
        )
    }
}

private fun UiContainerScope.renderAchievementHero(uid: String, snapshot: AchievementPageSnapshot) {
    val total = snapshot.defs.size
    val unlocked = snapshot.completedCount
    val ratio = if (total > 0) (unlocked.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val percent = if (total > 0) ((unlocked * 100.0) / total).roundToInt() else 0
    val barColor = if (total > 0 && unlocked >= total) MenuV4Theme.SUCCESS else MenuV4Theme.ACCENT

    table(cell = { growX() }) {
        image(
            region = "whiteui",
            height = 3f,
            scaling = Scaling.stretch,
            color = MenuV4Theme.ACCENT,
            cell = { growX(); height(3f) },
        )
        row()
        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX() }) {
            table(cell = { growX() }) {
                defaults { uniformX(); growX(); pad(3f) }
                kpiTile(
                    caption = "已解锁",
                    valueMarkup = "[#f2f4f8]$unlocked[] [#7e8796]/ $total[]",
                    accentColor = MenuV4Theme.ACCENT,
                    icon = "starSmall",
                    iconPlaceholder = "star",
                    iconColor = MenuV4Theme.ACCENT,
                )
                kpiTile(
                    caption = "完成度",
                    valueMarkup = "[#38d667]$percent%[]",
                    accentColor = MenuV4Theme.SUCCESS,
                    icon = "okSmall",
                    iconPlaceholder = "ok",
                    iconColor = MenuV4Theme.SUCCESS,
                )
                kpiTile(
                    caption = "已获成就 MDC",
                    valueMarkup = "[#ffd37f]${snapshot.earnedMdc}[] [#7e8796]MDC[]",
                    accentColor = MenuV4Theme.ACCENT,
                    icon = MenuV4Theme.itemSprite("surge-alloy"),
                    iconPlaceholder = "starSmall",
                )
            }
            row()
            condition("width >= 600", align = "center", cell = { growX(); padTop(7f) }) {
                progressBar(
                    ratio = ratio,
                    text = "总解锁进度  $unlocked / $total  ($percent%)",
                    barWidth = 360f,
                    height = 22f,
                    barColor = barColor,
                    bgColor = MenuV4Theme.BAR_BG,
                )
            }
            condition("width < 600", align = "center", cell = { growX(); padTop(7f) }) {
                progressBar(
                    ratio = ratio,
                    text = "$unlocked / $total ($percent%)",
                    barWidth = 280f,
                    height = 22f,
                    barColor = barColor,
                    bgColor = MenuV4Theme.BAR_BG,
                )
            }
            row()
            val tip = if (!uid.startsWith("account:")) {
                "点击卡片查看详情或向全服展示；当前未登录账号，MDC 奖励仅向已登录账号发放。"
            } else {
                "点击已完成成就可向全服展示；隐藏成就未完成前不显示名称与奖励。"
            }
            label(
                text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, tip),
                align = "center",
                wrap = true,
                cell = { growX(); padTop(5f) },
            )
        }
    }
}

private fun UiContainerScope.renderAchievementCard(
    item: AchievementDefinition,
    unlocked: Boolean,
    progress: AchievementProgress?,
    compact: Boolean,
    cardAction: MenuV4Action,
) {
    val maskedHidden = item.hidden && !unlocked
    val accentColor = achievementAccentColor(item, unlocked)
    val iconRegion = when {
        unlocked && (item.special || item.hidden) -> "starSmall"
        unlocked -> "okSmall"
        item.special -> "starSmall"
        else -> "lockSmall"
    }
    val iconPlaceholder = when {
        unlocked && (item.special || item.hidden) -> "star"
        unlocked -> "ok"
        item.special -> "star"
        else -> "lock"
    }
    val iconColor = when {
        unlocked && (item.special || item.hidden) -> MenuV4Theme.ACCENT
        unlocked -> MenuV4Theme.SUCCESS
        maskedHidden -> MenuV4Theme.ACCENT
        else -> MenuV4Theme.TEXT_MUTED
    }
    val titleMarkup = when {
        maskedHidden -> "[#ffd37f]****（隐藏成就）[]"
        unlocked -> "[#f2f4f8]${item.name}[]"
        else -> "[#b6beca]${item.name}[]"
    }
    val rewardBadge = if (maskedHidden) null else compactRewardBadgeText(item)

    buttonTable(
        style = if (unlocked) MenuV4Theme.SURFACE_CARD else "flatBordert",
        margin = 0f,
        action = cardAction,
        cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
    ) {
        image(
            region = "whiteui",
            width = 4f,
            scaling = Scaling.stretch,
            color = accentColor,
            cell = { width(4f); fillY() },
        )
        stack(cell = { size(36f); padLeft(10f); padRight(10f); padTop(8f); padBottom(8f); align("center") }) {
            image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
            image(
                region = iconRegion,
                size = 18f,
                placeholder = iconPlaceholder,
                scaling = Scaling.fit,
                color = iconColor,
                cell = { align("center") },
            )
        }
        table(align = "left", cell = { growX(); padTop(9f); padBottom(9f); padRight(10f); align("left") }) {
            table(align = "left", cell = { growX() }) {
                label(titleMarkup, align = "left", wrap = true, cell = { growX() })
                if (compact) {
                    if (unlocked) {
                        pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已达成"),
                            bgColor = PILL_SUCCESS_BG,
                            accentBarColor = MenuV4Theme.SUCCESS,
                            cell = { padLeft(6f); align("right") },
                        )
                    } else {
                        pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未解锁"),
                            bgColor = MenuV4Theme.PILL_MUTED_BG,
                            cell = { padLeft(6f); align("right") },
                        )
                    }
                } else {
                    table(align = "right", cell = { padLeft(8f); align("right") }) {
                        if (item.special) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.EPIC, "特殊"),
                                bgColor = MenuV4Theme.PILL_EPIC_BG,
                                accentBarColor = MenuV4Theme.EPIC,
                            )
                        }
                        if (item.hidden) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "隐藏"),
                                bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                accentBarColor = MenuV4Theme.ACCENT,
                            )
                        }
                        if (rewardBadge != null) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, rewardBadge),
                                bgColor = MenuV4Theme.PILL_ACCENT_BG,
                            )
                        }
                        if (unlocked) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已达成"),
                                bgColor = PILL_SUCCESS_BG,
                                accentBarColor = MenuV4Theme.SUCCESS,
                                cell = { padRight(0f) },
                            )
                        } else {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未解锁"),
                                bgColor = MenuV4Theme.PILL_MUTED_BG,
                                cell = { padRight(0f) },
                            )
                        }
                    }
                }
            }
            if (compact) {
                val metaParts = buildList {
                    if (item.special) add(MenuV4Theme.tint(MenuV4Theme.EPIC, "特殊"))
                    if (item.hidden) add(MenuV4Theme.tint(MenuV4Theme.ACCENT, "隐藏"))
                    if (rewardBadge != null) add(MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, rewardBadge))
                }
                if (metaParts.isNotEmpty()) {
                    row()
                    label(
                        text = metaParts.joinToString(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, " · ")),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padTop(2f) },
                    )
                }
            }
            row()
            val descText = if (maskedHidden) {
                MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未完成前不公开名称与奖励，点击查看达成要求。")
            } else {
                MenuV4Theme.tint(
                    if (unlocked) MenuV4Theme.TEXT_SECONDARY else MenuV4Theme.TEXT_MUTED,
                    requirementText(item),
                )
            }
            label(descText, align = "left", wrap = true, cell = { growX(); padTop(3f) })
            if (!unlocked && !item.hidden && progress != null) {
                row()
                val pctSuffix = progress.ratio?.let { " (${(it.coerceIn(0f, 1f) * 100f).roundToInt()}%)" }.orEmpty()
                label(
                    text = "${MenuV4Theme.tint(MenuV4Theme.INFO, "进度：")}${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "${progress.text}$pctSuffix")}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padTop(2f) },
                )
            }
        }
    }
}

private suspend fun showAchievementDetailModal(
    player: Player,
    uid: String,
    achievement: AchievementDefinition,
    initialUnlocked: Boolean,
    initialProgress: AchievementProgress?,
    onMutated: suspend () -> Unit,
) {
    var unlocked = initialUnlocked
    var progress = initialProgress
    MenuV4.openModal(player, title = "成就详情", timeout = 120.seconds, layer = MenuV4Layer.MODAL) {
        val detailMenu = this
        val maskedHidden = achievement.hidden && !unlocked
        title = if (maskedHidden) "隐藏成就" else MenuV4Theme.stripColorMarkup(achievement.name).ifBlank { "成就详情" }
        val accentColor = achievementAccentColor(achievement, unlocked)
        val iconRegion = when {
            unlocked && (achievement.special || achievement.hidden) -> "starSmall"
            unlocked -> "okSmall"
            achievement.special -> "starSmall"
            else -> "lockSmall"
        }
        val iconPlaceholder = when {
            unlocked && (achievement.special || achievement.hidden) -> "star"
            unlocked -> "ok"
            achievement.special -> "star"
            else -> "lock"
        }
        val iconColor = when {
            unlocked && (achievement.special || achievement.hidden) -> MenuV4Theme.ACCENT
            unlocked -> MenuV4Theme.SUCCESS
            maskedHidden -> MenuV4Theme.ACCENT
            else -> MenuV4Theme.TEXT_MUTED
        }

        ui {
            val showcaseAct = action("ach_det_showcase") {
                if (!ensureAchievementEnabled(player)) {
                    detailMenu.close()
                    return@action
                }
                showAchievement(uid, player, achievement)
                MenuV4Toast.info(player, "[green]已向全服展示成就：${achievement.name}[]")
                detailMenu.close()
            }
            val recheckAct = action("ach_det_recheck") {
                if (!ensureAchievementEnabled(player)) {
                    detailMenu.close()
                    return@action
                }
                val newlyCompleted = checkAchievements(uid, player)
                val nowUnlocked = db { isAchievementCompleted(completedAchievements(uid), achievement.code) }
                if (newlyCompleted > 0 || nowUnlocked != unlocked) {
                    unlocked = nowUnlocked
                    progress = if (nowUnlocked) null else db {
                        computeAchievementProgress(achievement, MdtStorage.getAchievementStatsSnapshot(uid))
                    }
                    onMutated()
                    if (nowUnlocked) {
                        MenuV4Toast.info(player, "[green]恭喜解锁成就：${achievement.name}[]")
                    } else {
                        showAchievement(uid, player, achievement)
                        MenuV4Toast.info(player, "[yellow]已新达成 $newlyCompleted 项成就，当前项尚未满足")
                    }
                    detailMenu.refresh()
                } else {
                    showAchievement(uid, player, achievement)
                    MenuV4Toast.info(player, "[yellow]尚未满足条件，达成要求已发送至聊天栏")
                }
            }

            ribbonModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                ribbonColor = accentColor,
                innerMargin = 14f,
            ) {
                table(align = "left", cell = { growX() }) {
                    stack(cell = { size(42f); padRight(10f); align("center") }) {
                        image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
                        image(
                            region = iconRegion,
                            size = 20f,
                            placeholder = iconPlaceholder,
                            scaling = Scaling.fit,
                            color = iconColor,
                            cell = { align("center") },
                        )
                    }
                    table(align = "left", cell = { growX(); align("left") }) {
                        val heading = if (maskedHidden) "[#ffd37f]****（隐藏成就）[]" else "[#f2f4f8]${achievement.name}[]"
                        label(heading, align = "left", wrap = true, cell = { growX() })
                        row()
                        table(align = "left", cell = { growX(); padTop(3f) }) {
                            if (unlocked) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已达成"),
                                    bgColor = PILL_SUCCESS_BG,
                                    accentBarColor = MenuV4Theme.SUCCESS,
                                )
                            } else {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未解锁"),
                                    bgColor = MenuV4Theme.PILL_MUTED_BG,
                                )
                            }
                            if (achievement.special) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.EPIC, "特殊成就"),
                                    bgColor = MenuV4Theme.PILL_EPIC_BG,
                                    accentBarColor = MenuV4Theme.EPIC,
                                )
                            }
                            if (achievement.hidden) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "隐藏成就"),
                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                    accentBarColor = MenuV4Theme.ACCENT,
                                )
                            }
                            if (achievement.custom) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "自定义"),
                                    bgColor = MenuV4Theme.PILL_INFO_BG,
                                    accentBarColor = MenuV4Theme.INFO,
                                )
                            }
                        }
                        if (!maskedHidden) {
                            row()
                            monoLabel(
                                text = achievement.code,
                                color = MenuV4Theme.TEXT_MUTED,
                                align = "left",
                                cell = { growX(); padTop(3f) },
                            )
                        }
                    }
                }
                row()
                divider(color = accentColor, height = 2f, padV = 8f)
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, align = "left", cell = { growX(); padBottom(8f) }) {
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "达成要求"), align = "left", cell = { growX(); padBottom(3f) })
                    row()
                    label(
                        text = "[#f2f4f8]${requirementText(achievement)}[]",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                    if (maskedHidden) {
                        row()
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "这是隐藏成就，尚未完成前不会显示名称和奖励。"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(5f) },
                        )
                    }
                    val curProgress = progress
                    if (!unlocked && curProgress != null) {
                        row()
                        if (curProgress.ratio != null) {
                            progressBar(
                                ratio = curProgress.ratio,
                                text = curProgress.text,
                                barWidth = 280f,
                                height = 22f,
                                barColor = MenuV4Theme.INFO,
                                bgColor = MenuV4Theme.BAR_BG,
                                cell = { align("center"); padTop(8f) },
                            )
                        } else {
                            label(
                                text = "${MenuV4Theme.tint(MenuV4Theme.INFO, "当前进度：")}[#f2f4f8]${curProgress.text}[]",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(6f) },
                            )
                        }
                    }
                }
                if (!maskedHidden) {
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, align = "left", cell = { growX(); padBottom(10f) }) {
                        label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "成就奖励"), align = "left", cell = { growX(); padBottom(4f) })
                        if (achievement.rewardPoints <= 0 && achievement.titleRewards.isEmpty()) {
                            row()
                            label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "无额外奖励"), align = "left", cell = { growX() })
                        } else {
                            if (achievement.rewardPoints > 0) {
                                row()
                                table(align = "left", cell = { growX(); padBottom(if (achievement.titleRewards.isNotEmpty()) 4f else 0f) }) {
                                    image(
                                        region = MenuV4Theme.itemSprite("surge-alloy"),
                                        size = 18f,
                                        placeholder = "starSmall",
                                        cell = { padRight(7f); align("center") },
                                    )
                                    val guestHint = if (!uid.startsWith("account:")) " [#7e8796]（未登录不发放 MDC）[]" else ""
                                    label("[#ffd37f]+${achievement.rewardPoints} MDC[]$guestHint", align = "left", wrap = true, cell = { growX() })
                                }
                            }
                            achievement.titleRewards.forEachIndexed { idx, reward ->
                                row()
                                table(align = "left", cell = { growX(); if (idx < achievement.titleRewards.lastIndex) padBottom(3f) }) {
                                    image(
                                        region = "starSmall",
                                        size = 18f,
                                        placeholder = "star",
                                        color = MenuV4Theme.ACCENT,
                                        cell = { padRight(7f); align("center") },
                                    )
                                    label("[#b6beca]称号奖励：[]${reward.displayName}", align = "left", wrap = true, cell = { growX() })
                                }
                            }
                        }
                    }
                }
                row()
                if (unlocked) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "向全服展示此成就"),
                        icon = "chat",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.ACCENT,
                        style = "defaultt",
                        action = showcaseAct,
                        cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION) },
                    )
                } else {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "立即检测并发送到聊天栏"),
                        icon = "refresh",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        action = recheckAct,
                        cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION) },
                    )
                }
            }
        }
    }
}

private suspend fun showAchievementPage(player: Player) {
    if (!ensureAchievementEnabled(player)) return
    val uid = PlayerData[player].id
    var snapshot = loadAchievementPageSnapshot(uid, player, runCheck = true)

    MenuV4.open(
        player = player,
        title = "成就系统",
        fillScreen = true,
        timeout = ACHIEVEMENT_PAGE_TIMEOUT_SECONDS.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        val selfMenu = this
        var selectedFilter by state("all")
        var selectedPage by state(1)
        val canAdmin = player.hasPermission("wayzer.admin.achievement")
        // 成就管理入口放宽为"权限 或 常务管理/信任管理员"，让 4-/4 级/运维可直接在菜单中打开管理弹窗。
        val canAdminEntry = canAdmin || with(trustLevel) { isSeniorAdminOrHigher(player) }

        val reloadAndPatch: suspend (Boolean) -> Unit = { runCheck ->
            if (!selfMenu.isClosed && Groups.player.contains(player)) {
                if (!achievementEnabled()) {
                    player.sendMessage(achievementDisabledMessage())
                    selfMenu.close()
                } else {
                    snapshot = loadAchievementPageSnapshot(uid, player, runCheck = runCheck)
                    selfMenu.updateRegion("achHero")
                    selfMenu.updateRegion("achBody")
                }
            }
        }

        ui {
            val refreshAct = action("ach_top_refresh") {
                reloadAndPatch(true)
                if (!selfMenu.isClosed) MenuV4Toast.info(player, "[green]成就进度已刷新")
            }
            val openAdminAct = if (canAdminEntry) {
                action("ach_top_admin") {
                    if (!ensureAchievementEnabled(player)) {
                        selfMenu.close()
                        return@action
                    }
                    showAchievementAdminMenu(player) { reloadAndPatch(false) }
                }
            } else null

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(6f); padRight(6f); padTop(4f) }) {
                breadcrumbBar(
                    currentTitle = "成就系统",
                    rightContent = {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "刷新"),
                            icon = "refreshSmall",
                            iconSize = 18f,
                            iconGap = 5f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = refreshAct,
                            cell = { height(36f); if (openAdminAct != null) padRight(6f) },
                        )
                        if (openAdminAct != null) {
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "成就管理"),
                                icon = "editSmall",
                                iconSize = 18f,
                                iconGap = 5f,
                                iconColor = MenuV4Theme.ACCENT,
                                style = "flatBordert",
                                padV = 4f,
                                padH = 10f,
                                action = openAdminAct,
                                cell = { height(36f) },
                            )
                        }
                    },
                )
            }
            row()

            region(
                id = "achHero",
                align = "top",
                cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(6f); padRight(6f); padBottom(4f) },
            ) {
                renderAchievementHero(uid, snapshot)
            }
            row()

            region(
                id = "achBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(6f); padRight(6f) },
            ) {
                val cur = snapshot
                val chips = buildFilterChips(cur)
                if (chips.none { it.key == selectedFilter }) selectedFilter = "all"

                filterChipBar(
                    chips = chips,
                    selectedKeys = setOf(selectedFilter),
                    idPrefix = "ach_flt_",
                    chipHeight = MenuV4Theme.CHIP_HEIGHT,
                    onSelect = { key, _ ->
                        if (selectedFilter != key) {
                            selectedFilter = key
                            selectedPage = 1
                            selfMenu.updateRegion("achBody")
                        }
                    },
                    cell = { growX(); padTop(2f); padBottom(2f) },
                )
                row()

                val filtered = filterAchievements(cur, selectedFilter)
                val totalPages = ((filtered.size + ACHIEVEMENT_PAGE_SIZE - 1) / ACHIEVEMENT_PAGE_SIZE).coerceAtLeast(1)
                val curPage = selectedPage.coerceIn(1, totalPages)
                selectedPage = curPage
                val startIdx = (curPage - 1) * ACHIEVEMENT_PAGE_SIZE
                val endIdx = minOf(startIdx + ACHIEVEMENT_PAGE_SIZE, filtered.size)
                val pageItems = if (filtered.isEmpty()) emptyList() else filtered.subList(startIdx, endIdx)

                val rightHint = if (filtered.isEmpty()) "0 项" else "显示 ${startIdx + 1}-$endIdx / 共 ${filtered.size} 项"
                accentGroupHeading(
                    text = filterHeadingTitle(selectedFilter),
                    accentColor = filterHeadingColor(selectedFilter),
                    rightHint = rightHint,
                    padTop = 3f,
                    padBottom = 3f,
                )
                row()

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    val resetFilterAct = action("ach_reset_filter") {
                        selectedFilter = "all"
                        selectedPage = 1
                        selfMenu.updateRegion("achBody")
                    }
                    val cardActions = pageItems.mapIndexed { idx, item ->
                        val unlocked = isAchievementCompleted(cur.completed, item.code)
                        val progress = if (unlocked) null else computeAchievementProgress(item, cur.stats)
                        action("ach_item_$idx") {
                            if (!ensureAchievementEnabled(player)) {
                                selfMenu.close()
                                return@action
                            }
                            showAchievementDetailModal(player, uid, item, unlocked, progress) {
                                reloadAndPatch(false)
                            }
                        }
                    }
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        val compact = colWidth < 600f
                        if (pageItems.isEmpty()) {
                            emptyState(
                                message = if (selectedFilter == "all") {
                                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "暂无可展示的成就。")
                                } else {
                                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前筛选分类下暂无成就。")
                                },
                                icon = "star",
                                actionText = if (selectedFilter != "all") "查看全部成就" else null,
                                onAction = if (selectedFilter != "all") resetFilterAct else null,
                            )
                        } else {
                            pageItems.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                val unlocked = isAchievementCompleted(cur.completed, item.code)
                                val progress = if (unlocked) null else computeAchievementProgress(item, cur.stats)
                                renderAchievementCard(
                                    item = item,
                                    unlocked = unlocked,
                                    progress = progress,
                                    compact = compact,
                                    cardAction = cardActions[idx],
                                )
                            }
                        }
                    }
                }

                if (totalPages > 1) {
                    row()
                    val prevAct = action("ach_page_prev") {
                        if (curPage > 1) {
                            selectedPage = curPage - 1
                            selfMenu.updateRegion("achBody")
                        }
                    }
                    val nextAct = action("ach_page_next") {
                        if (curPage < totalPages) {
                            selectedPage = curPage + 1
                            selfMenu.updateRegion("achBody")
                        }
                    }
                    pagerBar(
                        page = curPage,
                        totalPages = totalPages,
                        onPrev = prevAct,
                        onNext = nextAct,
                        extraText = "共 ${filtered.size} 项",
                    )
                }
            }
        }
    }
}

private fun resolveTarget(text: String): AchievementTarget {
    val data = PlayerData.findByShortId(text)
    val uid = data?.id ?: text
    val name = data?.player?.name ?: data?.name ?: text
    return AchievementTarget(uid, name, data?.player)
}

private fun normalizeCustomCode(raw: String): String? {
    val fixed = raw.trim().replace(' ', '_')
    if (!CUSTOM_ACHIEVEMENT_CODE_REGEX.matches(fixed)) return null
    return if (fixed.startsWith("custom_")) fixed else "custom_$fixed"
}

private suspend fun saveCustomAchievement(player: Player, record: MdtStorage.CustomAchievementRecord): MdtStorage.CustomAchievementRecord? {
    if (!ensureAchievementEnabled(player)) return null
    return db {
        MdtStorage.upsertCustomAchievement(record).also { invalidateCustomAchievementCache() }
    }
}

private fun newCustomAchievement(code: String, name: String): MdtStorage.CustomAchievementRecord =
    MdtStorage.CustomAchievementRecord(
        code = code,
        name = name,
        enabled = true,
        hidden = false,
        conditionType = "received_likes",
        conditionValue = "10",
        rewardPoints = 0,
        titleCode = null,
        titleDisplay = null,
        updatedAt = Instant.now(),
    )

private suspend fun openSingleFieldModal(
    player: Player,
    title: String,
    fieldId: String,
    fieldLabel: String,
    initialValue: String = "",
    hint: String = "",
    description: String? = null,
    maxLength: Int = 120,
    confirmLabel: String = "保存",
): String? {
    var submitted: String? = null
    MenuV4.openModal(player, title = title, timeout = 90.seconds, layer = MenuV4Layer.CONFIRM) {
        val confirmModal = this
        ui {
            val submitAct = action("ach_sf_ok") {
                submitted = it.string(fieldId)?.trim().orEmpty()
                confirmModal.close()
            }
            val cancelAct = action("ach_sf_cancel") {
                confirmModal.close()
            }
            ribbonModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                ribbonColor = MenuV4Theme.INFO,
            ) {
                if (!description.isNullOrBlank()) {
                    label(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, description),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(8f) },
                    )
                    row()
                }
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, fieldLabel),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                field(
                    id = fieldId,
                    text = initialValue,
                    hint = hint,
                    maxLength = maxLength,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, confirmLabel),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 7f,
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

private suspend fun openIntFieldModal(
    player: Player,
    title: String,
    fieldId: String,
    fieldLabel: String,
    initialValue: Int,
    min: Int = 0,
): Int? {
    var submitted: Int? = null
    MenuV4.openModal(player, title = title, timeout = 90.seconds, layer = MenuV4Layer.CONFIRM) {
        val confirmModal = this
        ui {
            val submitAct = action("ach_if_ok") { res ->
                val parsed = res.string(fieldId)?.trim()?.toIntOrNull()
                if (parsed == null) {
                    MenuV4Toast.info(player, "[red]请输入有效的整数")
                    return@action
                }
                submitted = parsed.coerceAtLeast(min)
                confirmModal.close()
            }
            val cancelAct = action("ach_if_cancel") {
                confirmModal.close()
            }
            ribbonModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                ribbonColor = MenuV4Theme.ACCENT,
            ) {
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, fieldLabel),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                field(
                    id = fieldId,
                    text = initialValue.toString(),
                    hint = "输入不小于 $min 的整数（回车保存）",
                    maxLength = 10,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "保存"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 7f,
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

private suspend fun openTitleRewardModal(
    player: Player,
    record: MdtStorage.CustomAchievementRecord,
): Pair<String?, String?>? {
    var submitted: Pair<String?, String?>? = null
    MenuV4.openModal(player, title = "修改称号奖励", timeout = 90.seconds, layer = MenuV4Layer.CONFIRM) {
        val confirmModal = this
        ui {
            val submitAct = action("ach_tf_ok") { res ->
                val titleCode = res.string("ach_f_title_code")?.trim().orEmpty()
                if (titleCode.isBlank()) {
                    submitted = null to null
                } else {
                    val display = res.string("ach_f_title_display")?.trim().orEmpty()
                        .ifBlank { "[gold][${record.name}]" }
                    submitted = titleCode to display
                }
                confirmModal.close()
            }
            val cancelAct = action("ach_tf_cancel") {
                confirmModal.close()
            }
            ribbonModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                ribbonColor = MenuV4Theme.EPIC,
            ) {
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "称号代号（留空保存将清除称号奖励）"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                field(
                    id = "ach_f_title_code",
                    text = record.titleCode.orEmpty(),
                    hint = "例如 veteran；留空=无称号奖励",
                    maxLength = 64,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "称号显示名（支持颜色标签，留空默认使用成就名）"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                field(
                    id = "ach_f_title_display",
                    text = record.titleDisplay.orEmpty(),
                    hint = "例如 [gold][${record.name}]",
                    maxLength = 120,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "保存"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 7f,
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

private suspend fun createCustomAchievement(player: Player, onMutated: (suspend () -> Unit)? = null) {
    if (!ensureAchievementEnabled(player)) return
    var createdCode: String? = null
    MenuV4.openModal(player, title = "新建自定义成就", timeout = 90.seconds, layer = MenuV4Layer.CONFIRM) {
        val confirmModal = this
        ui {
            val submitAct = action("ach_new_ok") { res ->
                if (!ensureAchievementEnabled(player)) {
                    confirmModal.close()
                    return@action
                }
                val rawCode = res.string("ach_new_code")?.trim().orEmpty()
                val code = normalizeCustomCode(rawCode) ?: run {
                    player.sendMessage("[red]成就代号不合法：仅允许 2-64 位英文/数字/_/-")
                    MenuV4Toast.info(player, "[red]代号不合法：仅允许 2-64 位英文/数字/_/-")
                    return@action
                }
                val alreadyExists = db {
                    MdtStorage.getCustomAchievement(code) != null || code in achievementByCode(includeDisabledCustom = true)
                }
                if (alreadyExists) {
                    player.sendMessage("[red]成就代号已存在：$code")
                    MenuV4Toast.info(player, "[red]成就代号已存在：$code")
                    return@action
                }
                val name = res.string("ach_new_name")?.trim().orEmpty()
                    .ifBlank { code.removePrefix("custom_").ifBlank { code } }
                val saved = saveCustomAchievement(player, newCustomAchievement(code, name)) ?: run {
                    confirmModal.close()
                    return@action
                }
                player.sendMessage("[green]已创建自定义成就：[yellow]${saved.name}[gray]（$code）")
                MenuV4Toast.info(player, "[green]已创建：${saved.name}[]")
                createdCode = saved.code
                confirmModal.close()
            }
            val cancelAct = action("ach_new_cancel") {
                confirmModal.close()
            }
            ribbonModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                ribbonColor = MenuV4Theme.ACCENT,
            ) {
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "成就代号（自动加 custom_ 前缀）"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                field(
                    id = "ach_new_code",
                    text = "",
                    hint = "2-64 位英文 / 数字 / _ / -",
                    maxLength = 64,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "成就名称（留空默认使用代号）"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                field(
                    id = "ach_new_name",
                    text = "",
                    hint = "输入展示名称（回车创建）",
                    maxLength = 48,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "创建并编辑"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
    val code = createdCode ?: return
    onMutated?.invoke()
    showCustomAchievementDetailMenu(player, code, onMutated)
}

private suspend fun selectConditionType(
    player: Player,
    record: MdtStorage.CustomAchievementRecord,
    onMutated: (suspend () -> Unit)? = null,
) {
    if (!ensureAchievementEnabled(player)) return
    MenuV4.openModal(player, title = "选择成就条件", timeout = ACHIEVEMENT_ADMIN_TIMEOUT_SECONDS.seconds, layer = MenuV4Layer.MODAL) {
        val selfModal = this
        var curPage by state(1)
        val totalPages = ((conditionPresets.size + ACHIEVEMENT_ADMIN_PAGE_SIZE - 1) / ACHIEVEMENT_ADMIN_PAGE_SIZE).coerceAtLeast(1)
        val safePage = curPage.coerceIn(1, totalPages)
        curPage = safePage
        val startIdx = (safePage - 1) * ACHIEVEMENT_ADMIN_PAGE_SIZE
        val slice = conditionPresets.subList(startIdx, minOf(startIdx + ACHIEVEMENT_ADMIN_PAGE_SIZE, conditionPresets.size))

        ui {
            val backAct = action("ach_cond_back") {
                showCustomAchievementDetailMenu(player, record.code, onMutated)
            }
            val presetActions = slice.mapIndexed { idx, preset ->
                action("ach_cond_item_$idx") {
                    if (!ensureAchievementEnabled(player)) {
                        selfModal.close()
                        return@action
                    }
                    val initVal = if (preset.code == record.conditionType) record.conditionValue else preset.defaultValue
                    val value = openSingleFieldModal(
                        player = player,
                        title = "设置条件值：${preset.name}",
                        fieldId = "ach_f_cond_val",
                        fieldLabel = preset.valueHint,
                        initialValue = initVal,
                        hint = "默认值：${preset.defaultValue}",
                        description = preset.description,
                        maxLength = 128,
                    ) ?: return@action
                    val saved = saveCustomAchievement(player, record.copy(conditionType = preset.code, conditionValue = value)) ?: run {
                        selfModal.close()
                        return@action
                    }
                    player.sendMessage("[green]已设置条件：[yellow]${preset.name} [white]$value")
                    MenuV4Toast.info(player, "[green]条件已更新：${preset.name} $value")
                    onMutated?.invoke()
                    showCustomAchievementDetailMenu(player, saved.code, onMutated)
                }
            }
            val prevAct = action("ach_cond_prev") {
                if (safePage > 1) {
                    curPage = safePage - 1
                    selfModal.refresh()
                }
            }
            val nextAct = action("ach_cond_next") {
                if (safePage < totalPages) {
                    curPage = safePage + 1
                    selfModal.refresh()
                }
            }

            ribbonModal(
                desktopWidth = 600f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 620,
                ribbonColor = MenuV4Theme.INFO,
                innerMargin = 12f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回详情"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backAct,
                        cell = { height(34f) },
                    )
                    space(growX = true)
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "共 ${conditionPresets.size} 种单条件"), align = "right")
                }
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "自定义成就使用单条件预设，避免复杂表达式拖慢检测。"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                slice.forEachIndexed { idx, preset ->
                    row()
                    val isCurrent = preset.code == record.conditionType
                    actionRow(
                        title = "${if (isCurrent) "[#38d667][当前][] " else ""}[#ffd37f]${preset.name}[]",
                        subtitle = preset.description,
                        icon = if (isCurrent) "ok" else "filter",
                        iconColor = if (isCurrent) MenuV4Theme.SUCCESS else MenuV4Theme.INFO,
                        trailing = if (isCurrent) MenuV4Theme.tint(MenuV4Theme.SUCCESS, record.conditionValue) else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "选择"),
                        style = if (isCurrent) MenuV4Theme.SURFACE_CARD else "flatBordert",
                        minHeight = 48f,
                        action = presetActions[idx],
                        cell = { growX(); padBottom(4f) },
                    )
                }
                row()
                pagerBar(
                    page = safePage,
                    totalPages = totalPages,
                    onPrev = prevAct,
                    onNext = nextAct,
                )
            }
        }
    }
}

private suspend fun showCustomAchievementDetailMenu(
    player: Player,
    code: String,
    onMutated: (suspend () -> Unit)? = null,
) {
    if (!ensureAchievementEnabled(player)) return
    if (db { MdtStorage.getCustomAchievement(code) } == null) {
        player.sendMessage("[red]自定义成就不存在或已删除：$code")
        showCustomAchievementListMenu(player, onMutated)
        return
    }
    MenuV4.openModal(player, title = "编辑自定义成就", timeout = ACHIEVEMENT_ADMIN_TIMEOUT_SECONDS.seconds, layer = MenuV4Layer.MODAL) {
        val selfModal = this
        val record = db { MdtStorage.getCustomAchievement(code) }
        title = if (record != null) "成就管理：${MenuV4Theme.stripColorMarkup(record.name)}" else "成就管理"

        ui {
            val backAct = action("ach_cdet_back") {
                showCustomAchievementListMenu(player, onMutated)
            }
            if (record == null) {
                ribbonModal(
                    desktopWidth = MenuV4Theme.WIDTH_MODAL,
                    compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                    ribbonColor = MenuV4Theme.DIVIDER_SUBTLE,
                ) {
                    emptyState(
                        message = "[red]自定义成就不存在或已删除：$code",
                        icon = "warning",
                        actionText = "返回列表",
                        onAction = backAct,
                    )
                }
                return@ui
            }

            val toggleEnabledAct = action("ach_cdet_toggle_en") {
                saveCustomAchievement(player, record.copy(enabled = !record.enabled)) ?: run {
                    selfModal.close()
                    return@action
                }
                onMutated?.invoke()
                selfModal.refresh()
            }
            val toggleHiddenAct = action("ach_cdet_toggle_hid") {
                saveCustomAchievement(player, record.copy(hidden = !record.hidden)) ?: run {
                    selfModal.close()
                    return@action
                }
                onMutated?.invoke()
                selfModal.refresh()
            }
            val editNameAct = action("ach_cdet_edit_name") {
                val name = openSingleFieldModal(
                    player = player,
                    title = "修改成就名称",
                    fieldId = "ach_f_name",
                    fieldLabel = "输入新的成就名称（留空保持原值）",
                    initialValue = record.name,
                    maxLength = 64,
                ) ?: return@action
                saveCustomAchievement(player, record.copy(name = name.ifBlank { record.name })) ?: run {
                    selfModal.close()
                    return@action
                }
                MenuV4Toast.info(player, "[green]成就名称已更新")
                onMutated?.invoke()
                selfModal.refresh()
            }
            val editCondAct = action("ach_cdet_edit_cond") {
                selectConditionType(player, record, onMutated)
            }
            val editPointsAct = action("ach_cdet_edit_pts") {
                val points = openIntFieldModal(
                    player = player,
                    title = "修改 MDC 奖励",
                    fieldId = "ach_f_pts",
                    fieldLabel = "输入完成时奖励的 MDC，0 表示无 MDC 奖励",
                    initialValue = record.rewardPoints,
                    min = 0,
                ) ?: return@action
                saveCustomAchievement(player, record.copy(rewardPoints = points)) ?: run {
                    selfModal.close()
                    return@action
                }
                MenuV4Toast.info(player, "[green]MDC 奖励已更新为 $points")
                onMutated?.invoke()
                selfModal.refresh()
            }
            val editTitleAct = action("ach_cdet_edit_title") {
                val pair = openTitleRewardModal(player, record) ?: return@action
                saveCustomAchievement(player, record.copy(titleCode = pair.first, titleDisplay = pair.second)) ?: run {
                    selfModal.close()
                    return@action
                }
                MenuV4Toast.info(player, if (pair.first == null) "[yellow]已清除称号奖励" else "[green]称号奖励已更新")
                onMutated?.invoke()
                selfModal.refresh()
            }
            val checkOnlineAct = action("ach_cdet_check_online") {
                if (!ensureAchievementEnabled(player)) {
                    selfModal.close()
                    return@action
                }
                val count = checkOnlineAchievements()
                player.sendMessage("[green]已检测在线玩家，本次新完成：[yellow]$count")
                MenuV4Toast.info(player, "[green]已检测在线玩家，新完成 [yellow]$count[] 项")
                if (count > 0) onMutated?.invoke()
                selfModal.refresh()
            }
            val deleteAct = action("ach_cdet_delete") {
                val confirmed = MenuV4.confirm(
                    player = player,
                    title = "确认删除成就",
                    message = "确认删除自定义成就 [#ffd37f]${record.name}[]？\n[#7e8796]代号：${record.code}\n仅删除定义，不会回滚玩家已经获得的奖励/完成记录。[]",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认删除"),
                    confirmIcon = "trash",
                )
                if (confirmed) {
                    if (!ensureAchievementEnabled(player)) {
                        selfModal.close()
                        return@action
                    }
                    db {
                        MdtStorage.deleteCustomAchievement(record.code)
                        invalidateCustomAchievementCache()
                    }
                    player.sendMessage("[green]已删除自定义成就：[yellow]${record.name}")
                    MenuV4Toast.info(player, "[green]已删除：${record.name}[]")
                    onMutated?.invoke()
                    showCustomAchievementListMenu(player, onMutated)
                } else {
                    player.sendMessage("[yellow]已取消删除")
                }
            }

            ribbonModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                ribbonColor = if (record.enabled) MenuV4Theme.ACCENT else MenuV4Theme.DIVIDER_SUBTLE,
                innerMargin = 12f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回列表"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backAct,
                        cell = { height(34f) },
                    )
                    space(growX = true)
                    if (record.enabled) {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "启用"), bgColor = PILL_SUCCESS_BG, accentBarColor = MenuV4Theme.SUCCESS)
                    } else {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "禁用"), bgColor = MenuV4Theme.PILL_MUTED_BG)
                    }
                    if (record.hidden) {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.ACCENT, "隐藏"), bgColor = MenuV4Theme.PILL_ACCENT_BG, accentBarColor = MenuV4Theme.ACCENT, cell = { padRight(0f) })
                    } else {
                        pillTag(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "公开"), bgColor = MenuV4Theme.PILL_MUTED_BG, cell = { padRight(0f) })
                    }
                }
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 9f, align = "left", cell = { growX(); padBottom(8f) }) {
                    table(align = "left", cell = { growX(); padBottom(2f) }) {
                        label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "代号："), align = "left")
                        monoLabel(record.code, color = MenuV4Theme.TEXT_SECONDARY, align = "left", cell = { growX() })
                    }
                    row()
                    label(
                        text = "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "条件：")}[#f2f4f8]${conditionText(record)}[]",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(2f) },
                    )
                    row()
                    val titlePart = if (!record.titleDisplay.isNullOrBlank()) " [#7e8796]+ 称号[] ${record.titleDisplay}" else ""
                    label(
                        text = "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "奖励：")}[#ffd37f]${record.rewardPoints} MDC[]$titlePart",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                    label(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "删除成就不会回滚玩家已经获得的奖励/完成记录。"),
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                table(cell = { growX(); padBottom(6f) }) {
                    defaults { height(42f); pad(3f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(if (record.enabled) MenuV4Theme.WARNING else MenuV4Theme.SUCCESS, if (record.enabled) "禁用成就" else "启用成就"),
                        icon = if (record.enabled) "lock" else "ok",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = if (record.enabled) MenuV4Theme.WARNING else MenuV4Theme.SUCCESS,
                        style = "flatBordert",
                        action = toggleEnabledAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(if (record.hidden) MenuV4Theme.INFO else MenuV4Theme.ACCENT, if (record.hidden) "改为公开" else "改为隐藏"),
                        icon = "effect",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = if (record.hidden) MenuV4Theme.INFO else MenuV4Theme.ACCENT,
                        style = "flatBordert",
                        action = toggleHiddenAct,
                    )
                }
                row()
                actionRow(
                    title = "[#f2f4f8]修改名称[]",
                    subtitle = "当前：${record.name}",
                    icon = "edit",
                    iconColor = MenuV4Theme.INFO,
                    minHeight = 46f,
                    action = editNameAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                actionRow(
                    title = "[#f2f4f8]修改条件[]",
                    subtitle = conditionText(record),
                    icon = "filter",
                    iconColor = MenuV4Theme.INFO,
                    minHeight = 46f,
                    action = editCondAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                actionRow(
                    title = "[#f2f4f8]修改 MDC 奖励[]",
                    subtitle = "当前：${record.rewardPoints} MDC",
                    icon = "star",
                    iconColor = MenuV4Theme.ACCENT,
                    minHeight = 46f,
                    action = editPointsAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                actionRow(
                    title = "[#f2f4f8]修改称号奖励[]",
                    subtitle = record.titleDisplay ?: "无",
                    icon = "effect",
                    iconColor = MenuV4Theme.EPIC,
                    minHeight = 46f,
                    action = editTitleAct,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(42f); pad(3f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "检测在线玩家"),
                        icon = "players",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "flatBordert",
                        action = checkOnlineAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "删除成就"),
                        icon = "trash",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.DANGER,
                        style = "flatBordert",
                        action = deleteAct,
                    )
                }
            }
        }
    }
}

private suspend fun showCustomAchievementListMenu(
    player: Player,
    onMutated: (suspend () -> Unit)? = null,
) {
    if (!ensureAchievementEnabled(player)) return
    MenuV4.openModal(player, title = "自定义成就列表", timeout = ACHIEVEMENT_ADMIN_TIMEOUT_SECONDS.seconds, layer = MenuV4Layer.MODAL) {
        val selfModal = this
        var curPage by state(1)
        val records = db { loadCustomAchievementRecords(includeDisabled = true, forceRefresh = true) }
        val totalPages = ((records.size + ACHIEVEMENT_ADMIN_PAGE_SIZE - 1) / ACHIEVEMENT_ADMIN_PAGE_SIZE).coerceAtLeast(1)
        val safePage = curPage.coerceIn(1, totalPages)
        curPage = safePage
        val startIdx = (safePage - 1) * ACHIEVEMENT_ADMIN_PAGE_SIZE
        val slice = if (records.isEmpty()) emptyList() else records.subList(startIdx, minOf(startIdx + ACHIEVEMENT_ADMIN_PAGE_SIZE, records.size))

        ui {
            val backAct = action("ach_clist_back") {
                showAchievementAdminMenu(player, onMutated)
            }
            val createAct = action("ach_clist_create") {
                createCustomAchievement(player, onMutated)
            }
            val itemActions = slice.mapIndexed { idx, rec ->
                action("ach_clist_item_$idx") {
                    showCustomAchievementDetailMenu(player, rec.code, onMutated)
                }
            }
            val prevAct = action("ach_clist_prev") {
                if (safePage > 1) {
                    curPage = safePage - 1
                    selfModal.refresh()
                }
            }
            val nextAct = action("ach_clist_next") {
                if (safePage < totalPages) {
                    curPage = safePage + 1
                    selfModal.refresh()
                }
            }

            ribbonModal(
                desktopWidth = 600f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 620,
                ribbonColor = MenuV4Theme.ACCENT,
                innerMargin = 12f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回管理"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backAct,
                        cell = { height(34f) },
                    )
                    space(growX = true)
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "新建成就"),
                        icon = "addSmall",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.ACCENT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = createAct,
                        cell = { height(34f) },
                    )
                }
                if (slice.isEmpty()) {
                    row()
                    emptyState(
                        message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "还没有自定义成就。"),
                        icon = "info",
                        actionText = "新建自定义成就",
                        onAction = createAct,
                    )
                } else {
                    row()
                    label(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "共 ${records.size} 项自定义成就 · 点击条目进入编辑"),
                        align = "left",
                        cell = { growX(); padBottom(6f) },
                    )
                    slice.forEachIndexed { idx, rec ->
                        row()
                        val stateTag = if (rec.enabled) "[#38d667][启用][]" else "[#7e8796][禁用][]"
                        val hiddenTag = if (rec.hidden) "[#ffd37f][隐藏][]" else "[lightgray][公开][]"
                        val titleSuffix = if (!rec.titleDisplay.isNullOrBlank()) " + 称号" else ""
                        actionRow(
                            title = "$stateTag $hiddenTag [#f2f4f8]${rec.name}[]",
                            subtitle = "${rec.code} · ${conditionText(rec)} · 奖励：${rec.rewardPoints} MDC$titleSuffix",
                            icon = if (rec.enabled) "ok" else "lock",
                            iconColor = if (rec.enabled) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_MUTED,
                            trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "编辑"),
                            style = if (rec.enabled) MenuV4Theme.SURFACE_CARD else "flatBordert",
                            minHeight = 48f,
                            action = itemActions[idx],
                            cell = { growX(); padBottom(4f) },
                        )
                    }
                    if (totalPages > 1) {
                        row()
                        pagerBar(
                            page = safePage,
                            totalPages = totalPages,
                            onPrev = prevAct,
                            onNext = nextAct,
                            extraText = "共 ${records.size} 项",
                        )
                    }
                }
            }
        }
    }
}

private suspend fun showConditionHelpMenu(
    player: Player,
    onMutated: (suspend () -> Unit)? = null,
) {
    if (!ensureAchievementEnabled(player)) return
    MenuV4.openModal(player, title = "可用成就条件", timeout = ACHIEVEMENT_ADMIN_TIMEOUT_SECONDS.seconds, layer = MenuV4Layer.MODAL) {
        val selfModal = this
        var curPage by state(1)
        val totalPages = ((conditionPresets.size + ACHIEVEMENT_HELP_PAGE_SIZE - 1) / ACHIEVEMENT_HELP_PAGE_SIZE).coerceAtLeast(1)
        val safePage = curPage.coerceIn(1, totalPages)
        curPage = safePage
        val startIdx = (safePage - 1) * ACHIEVEMENT_HELP_PAGE_SIZE
        val slice = conditionPresets.subList(startIdx, minOf(startIdx + ACHIEVEMENT_HELP_PAGE_SIZE, conditionPresets.size))

        ui {
            val backAct = action("ach_chelp_back") {
                showAchievementAdminMenu(player, onMutated)
            }
            val prevAct = action("ach_chelp_prev") {
                if (safePage > 1) {
                    curPage = safePage - 1
                    selfModal.refresh()
                }
            }
            val nextAct = action("ach_chelp_next") {
                if (safePage < totalPages) {
                    curPage = safePage + 1
                    selfModal.refresh()
                }
            }

            ribbonModal(
                desktopWidth = 600f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = 620,
                ribbonColor = MenuV4Theme.INFO,
                innerMargin = 12f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回管理"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backAct,
                        cell = { height(34f) },
                    )
                    space(growX = true)
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "共 ${conditionPresets.size} 项条件"), align = "right")
                }
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "条件会在相关事件、玩家加入与管理员手动检测时检查，并合并统计查询以减少数据库读取。"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                slice.forEach { preset ->
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, align = "left", cell = { growX(); padBottom(4f) }) {
                        table(align = "left", cell = { growX() }) {
                            label("[#ffd37f]${preset.name}[]", align = "left", cell = { growX() })
                            monoLabel(preset.code, color = MenuV4Theme.TEXT_MUTED, align = "right", cell = { padLeft(8f) })
                        }
                        row()
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, preset.description),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                        row()
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "值：${preset.valueHint}"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                }
                row()
                pagerBar(
                    page = safePage,
                    totalPages = totalPages,
                    onPrev = prevAct,
                    onNext = nextAct,
                )
            }
        }
    }
}

private suspend fun showAchievementAdminMenu(
    player: Player,
    onMutated: (suspend () -> Unit)? = null,
) {
    if (!ensureAchievementEnabled(player)) return
    MenuV4.openModal(player, title = "成就管理", timeout = ACHIEVEMENT_ADMIN_TIMEOUT_SECONDS.seconds, layer = MenuV4Layer.MODAL) {
        val selfModal = this
        val allCustom = db { loadCustomAchievementRecords(includeDisabled = true) }
        val enabledCustom = allCustom.count { it.enabled }

        ui {
            val listAct = action("ach_adm_list") {
                showCustomAchievementListMenu(player, onMutated)
            }
            val createAct = action("ach_adm_create") {
                createCustomAchievement(player, onMutated)
            }
            val helpAct = action("ach_adm_help") {
                showConditionHelpMenu(player, onMutated)
            }
            val refreshCacheAct = action("ach_adm_refresh_cache") {
                if (!ensureAchievementEnabled(player)) {
                    selfModal.close()
                    return@action
                }
                db { loadCustomAchievementRecords(includeDisabled = true, forceRefresh = true) }
                player.sendMessage("[green]成就定义缓存已刷新")
                MenuV4Toast.info(player, "[green]成就定义缓存已刷新")
                onMutated?.invoke()
                selfModal.refresh()
            }
            val checkOnlineAct = action("ach_adm_check_online") {
                if (!ensureAchievementEnabled(player)) {
                    selfModal.close()
                    return@action
                }
                val count = checkOnlineAchievements()
                player.sendMessage("[green]已检测在线玩家，本次新完成：[yellow]$count")
                MenuV4Toast.info(player, "[green]已检测在线玩家，新完成 [yellow]$count[] 项")
                if (count > 0) onMutated?.invoke()
                selfModal.refresh()
            }

            ribbonModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                ribbonColor = MenuV4Theme.ACCENT,
                innerMargin = 12f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    defaults { uniformX(); growX(); pad(3f) }
                    kpiTile(
                        caption = "内置成就",
                        valueMarkup = "[#f2f4f8]${achievements.size}[]",
                        accentColor = MenuV4Theme.INFO,
                        margin = 6f,
                    )
                    kpiTile(
                        caption = "自定义成就（启用）",
                        valueMarkup = "[#38d667]$enabledCustom[] [#7e8796]/ ${allCustom.size}[]",
                        accentColor = MenuV4Theme.ACCENT,
                        margin = 6f,
                    )
                }
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "事件驱动检测，支持可配置单条件与 MDC / 称号奖励；玩家授予或撤销请使用 /achadmin 指令。"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                accentGroupHeading("管理操作", padTop = 4f, padBottom = 4f)
                row()
                actionRow(
                    title = "[#f2f4f8]自定义成就列表[]",
                    subtitle = "编辑、启停或删除已有自定义成就",
                    icon = "list",
                    iconColor = MenuV4Theme.SUCCESS,
                    trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${allCustom.size} 项"),
                    minHeight = 48f,
                    action = listAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                actionRow(
                    title = "[#f2f4f8]新建自定义成就[]",
                    subtitle = "单条件预设 + MDC / 称号奖励",
                    icon = "add",
                    iconColor = MenuV4Theme.ACCENT,
                    minHeight = 48f,
                    action = createAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                actionRow(
                    title = "[#f2f4f8]可用条件参数[]",
                    subtitle = "点赞 / 获赞 / 发帖 / 在线时间 / 登录日期等",
                    icon = "book",
                    iconColor = MenuV4Theme.INFO,
                    trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${conditionPresets.size} 种"),
                    minHeight = 48f,
                    action = helpAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                actionRow(
                    title = "[#f2f4f8]刷新定义缓存[]",
                    subtitle = "重新读取数据库中的自定义成就定义",
                    icon = "refresh",
                    iconColor = MenuV4Theme.SUCCESS,
                    minHeight = 48f,
                    action = refreshCacheAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                actionRow(
                    title = "[#f2f4f8]检测在线玩家[]",
                    subtitle = "为当前在线玩家批量触发一次成就检查",
                    icon = "players",
                    iconColor = MenuV4Theme.WARNING,
                    minHeight = 48f,
                    action = checkOnlineAct,
                    cell = { growX() },
                )
            }
        }
    }
}

listenTo<TrustLevelChangedEvent> {
    scheduleAchievementCheck(uid, reason = "trust-level")
}

listenTo<ReputationChangedEvent> {
    scheduleAchievementCheck(uids, reason = "reputation")
}

listenTo<RecognitionChangedEvent> {
    scheduleAchievementCheck(uids, reason = "recognition")
}

listenTo<TrustPointChangedEvent> {
    scheduleAchievementCheck(uids, reason = "trust-point")
}

listenTo<SeniorityLevelChangedEvent> {
    scheduleAchievementCheck(uid, reason = "seniority")
}

listenTo<PlayerTitleChangedEvent> {
    scheduleAchievementCheck(uids, reason = "title")
}

listenTo<ShopPurchaseEvent> {
    scheduleAchievementCheck(uid, reason = "shop")
}

listenTo<ForumPostCreatedEvent> {
    scheduleAchievementCheck(uid, reason = "forum")
}

listenTo<RedPacketSentEvent> {
    scheduleAchievementCheck(uid, reason = "redpacket-sent")
}

listenTo<RedPacketClaimedEvent> {
    scheduleAchievementCheck(uid, reason = "redpacket-claimed")
}

listenTo<RandomFormChangedEvent> {
    scheduleAchievementCheck(uid, reason = "random-form")
}

listenTo<LotteryDrawnEvent> {
    scheduleAchievementCheck(uid, reason = "lottery")
}

listenTo<DatabaseFeatureChangedEvent> {
    if (feature != DatabaseFeature.Achievement) return@listenTo
    pendingAchievementChecks.values.forEach { it.cancel() }
    pendingAchievementChecks.clear()
    completedAchievementCache.invalidateAll()
    invalidateCustomAchievementCache()
    if (newEnabled) launch(Dispatchers.game) {
        Groups.player.forEach { scheduleAchievementCheck(PlayerData[it].id, it, "feature-on") }
    }
}

listen<EventType.PlayerJoin> {
    scheduleAchievementCheck(PlayerData[it.player].id, it.player, "join")
}

onEnable {
    launch(Dispatchers.game) {
        Groups.player.forEach { scheduleAchievementCheck(PlayerData[it].id, it, "enable") }
    }
}

onDisable {
    pendingAchievementChecks.values.forEach { it.cancel() }
    pendingAchievementChecks.clear()
}

command("achievements", "打开成就系统") {
    aliases = listOf("achievement", "成就", "成就系统")
    attr(ClientOnly)
    body {
        if (!achievementEnabled()) returnReply(achievementDisabledMessage().with())
        showAchievementPage(player!!)
    }
}

command("achadmin", "管理指令：查看/授予/撤销玩家成就") {
    usage = "[menu] 或 <玩家id/3位id> [list|check|grant|revoke] [成就code]"
    permission = "wayzer.admin.achievement"
    aliases = listOf("achievementadmin", "成就管理")
    body {
        if (!achievementEnabled()) returnReply(achievementDisabledMessage().with())
        if (arg.isEmpty() || arg[0].equals("menu", ignoreCase = true) || arg[0] == "菜单") {
            val p = player ?: returnReply("[yellow]控制台请使用参数形式：/achadmin <玩家> list|check|grant|revoke".with())
            showAchievementAdminMenu(p)
            return@body
        }
        val target = withContext(Dispatchers.game) { resolveTarget(arg[0]) }
        val op = arg.getOrNull(1)?.lowercase() ?: "list"

        when (op) {
            "list", "查看" -> {
                val completed = db {
                    val byCode = achievementByCode(includeDisabledCustom = true)
                    completedAchievements(target.uid)
                        .map { byCode[it]?.name ?: it }
                        .joinToString(", ")
                        .ifBlank { "无" }
                }
                returnReply(
                    """
                        |[cyan]玩家：[white]${target.name}
                        |[cyan]UID：[white]${target.uid}
                        |[cyan]已完成成就：[white]$completed
                    """.trimMargin().with()
                )
            }
            "check", "检测" -> {
                val count = checkAchievements(target.uid, target.player)
                reply("[green]已检查 [white]{name}[green] 的成就，本次新完成：[yellow]{count}".with(
                    "name" to target.name,
                    "count" to count
                ))
            }
            "grant", "give", "授予", "完成" -> {
                if (arg.size < 3) replyUsage()
                val achievement = db { achievementByCode(includeDisabledCustom = true)[arg[2]] }
                    ?: returnReply("[red]未知成就 code，可用 /achadmin 打开菜单查看自定义成就".with())
                val changed = completeAchievement(target.uid, achievement, target.player)
                val message = if (changed)
                    "[green]已授予 [white]{name}[green] 成就：[gold]{achievement}"
                else
                    "[yellow]目标已经完成该成就：[gold]{achievement}"
                reply(message.with("name" to target.name, "achievement" to achievement.name))
            }
            "revoke", "remove", "撤销", "移除" -> {
                if (arg.size < 3) replyUsage()
                val code = arg[2]
                val changed = db {
                    MdtStorage.revokeAchievement(target.uid, code).also {
                        if (it) completedAchievementCache.invalidate(target.uid)
                    }
                }
                val message = if (changed)
                    "[green]已撤销 [white]{name}[green] 的成就记录：[yellow]{code}[gray]（不会回滚已发奖励）"
                else
                    "[yellow]目标没有该成就记录：[white]{code}"
                reply(message.with("name" to target.name, "code" to code))
            }
            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("wayzer.admin.achievement", group = "@admin")

