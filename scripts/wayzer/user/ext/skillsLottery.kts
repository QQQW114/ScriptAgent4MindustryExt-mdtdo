@file:Depends("coreMindustry/menu", "MenuV4 抽奖大厅与跨菜单导航")
@file:Depends("wayzer/mdtDatabase", "跳过动画偏好持久化")
@file:Depends("coreLibrary/db", "保底与全服共振进度持久化")
@file:Depends("wayzer/user/trustLevel", "双因子身份鉴权（支持核验通过的 staff:<uuid> 使用邮件券与 MDC 抽奖）")
@file:Depends("wayzer/user/trustPoint", "MDC 扣除、奖励发放与全服共振系统红包")
@file:Depends("wayzer/user/riskAgreement", "扩展玩法18+授权协议")
@file:Depends("wayzer/user/ext/skills", "资历等级校验与技能主菜单入口")
@file:Depends("wayzer/user/skillShop", "11 项传说/超越协议技能互通解锁")
@file:Depends("wayzer/user/ext/skillsLotteryUnits", "分级模块化特殊单位、World Markers 引擎与即时特效")

package wayzer.user.ext

import arc.graphics.Color
import arc.math.Mathf
import arc.util.Scaling
import cf.wayzer.placehold.PlaceHoldApi.with
import coreLib.db.DBApi
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.get
import coreLibrary.lib.onComplete
import coreLibrary.lib.requirePermission
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Textures
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.compactNavTile
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.featuredTile
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.progressBar
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import coreMindustry.lib.broadcast
import coreMindustry.lib.game
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.content.Fx
import mindustry.game.EventType
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Sounds
import mindustry.graphics.Layer
import mindustry.net.NetConnection
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction as exposedTransaction
import org.jetbrains.exposed.sql.update
import wayzer.lib.LotteryDrawnEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

name = "抽奖系统"

private val skillsCore = contextScript<Skills>()
private val trustLevel = contextScript<wayzer.user.TrustLevel>()
private val trustPoint = contextScript<wayzer.user.TrustPoint>()
private val riskAgreement = contextScript<wayzer.user.RiskAgreement>()
private val skillShop = contextScript<SkillShop>()
private val unitEngine = contextScript<SkillsLotteryUnits>()

private val MAIL_TICKET_EXP_FMT: DateTimeFormatter = DateTimeFormatter
    .ofPattern("MM-dd HH:mm")
    .withZone(MdtStorage.SHANGHAI_ZONE)

private val singleCost by config.key(50, "单抽消耗 MDC 数量")
private val tenCost by config.key(450, "十连抽消耗 MDC 数量")
private val pityLimit by config.key(80, "个人传说保底抽数上限")
private val transcendentPityLimit by config.key(300, "个人超越大保底抽数上限")
private val globalResonanceLimit by config.key(300, "全服共享保底触发抽数")
private val globalTranscendentBonus by config.key(50, "抽中超越时为全服共享保底额外充能抽数")
private var lotteryEnabled by config.key(true, "是否启用抽奖系统")
private val externalJokesFile by config.key(
    "config/lottery/jokes.txt",
    "可选外部冷笑话文件（每行一条，# 开头为注释；留空或不存在时使用内置笑话库）"
)

private val BANNER_TEXTURE_NAME = "lottery_banner"
private val BANNER_MAX_BYTES = 64 * 1024
private val MENU_TIMEOUT_SECONDS = 180L
private val CHOICE_TIMEOUT_SECONDS = 20L

private val FALLBACK_MDC_T3 = 15
private val FALLBACK_MDC_CHAOS = 15
private val FALLBACK_TICKETS_T5 = 2
private val LEGENDARY_REWARD_TICKETS = 8
private val TRANSCENDENT_REWARD_TICKETS = 18

private val GLOBAL_RESONANCE_KEY = "global_resonance_v3"
private val globalResonanceLock = Any()

private val BUILTIN_JOKES = listOf(
    "路由器塞了五个出口，结果最忙的还是那个反向分拣器。",
    "前线没硅的时候，大家突然都成了物流规划大师。",
    "钍反应堆说它今天情绪很稳定——只要没人拆掉最后一台冷冻液混合机。",
    "问：怎么让队友瞬间回头？答：在核心旁放一个无冷却钍堆。",
    "传送带从不堵车，除非你急着用那一批硅。",
    "双管炮的梦想很大，只是子弹暂时还没铺过去。",
    "超速穹顶一开，发电厂先比前线进入紧急状态。",
    "有人修了半小时电网，最后发现是少接了一根能量节点。",
    "逻辑处理器写了一百行，结果只是让一台采矿机原地转圈。",
    "每当你拆掉一条看似没用的管道，整个基地都会陷入安静。",
    "前线火势凶猛，后方正在认真调整地砖对称度。",
    "铜墙虽然很薄，但胜在大家都很舍得修。",
    "今天也在和装卸器讨论为什么它只搬沙子。",
    "空军还没起飞，防空阵地已经先把自己电网拉闸了。",
    "说好只借核心一点硅，一转眼核心仓库清得像刚开局。",
    "最快的建筑速度，永远出现在敌方 Boss 走进射程的那十秒。",
    "抽卡不歪叫欧气，歪了叫替下一发出金垫概率。",
    "冷冻液管道接错成石油的那一刻，炮台陷入了沉思。",
    "冲击反应堆启动失败时，总有人悄悄往后退了两格。",
    "质量驱动器对准了半天，发射前发现忘了给对面留空位。",
    "建筑无人机飞得再快，也赶不上队友拆图的速度。",
    "有人问基地缺什么，标准答案永远是：缺硅、缺电、缺人手。",
    "每一座宏伟的工业奇迹，最初都只是一个孤独的钻头。",
    "防线守不住不要慌，先把核心周围围三层塑料墙压压惊。",
    "如果一条桥连不通，那就再架一条桥，直到谁也看不懂。",
    "这一抽虽是蓝天白云，但你的保底进度条悄悄往前迈了一步。",
    "相位织布机表示：别催了，沙子和钍还在半路上堵着呢。",
    "炮塔没子弹并不可怕，可怕的是子弹装进了旁边的焚化炉。",
    "据说在核心旁边跳两圈再抽，出金率……依然严格按公示概率走。",
    "胜败乃兵家常事，大侠不妨清清传送带再抽一发。"
)

// 保留原 80 抽保底表不动，另增轻量伴生状态表与全局单行共振表，零迁移风险
private object MdtLotteryPity : Table("MdtLotteryPity") {
    val uid = varchar("uid", 64)
    val pity = integer("pity").default(0)
    val updatedAt = long("updatedAt").default(0L)
    override val primaryKey = PrimaryKey(uid)
}

private object MdtLotteryExtraState : Table("MdtLotteryExtraState"), DBApi.WithUpgrade {
    override val version: Int = 2
    val uid = varchar("uid", 64)
    val pity300 = integer("pity300").default(0)
    val lastFreeDrawDate = varchar("lastFreeDrawDate", 16).default("")
    val roundDraws = integer("roundDraws").default(0)
    val lastPlayerName = varchar("lastPlayerName", 64).default("")
    val freeTickets = integer("freeTickets").default(0)
    val updatedAt = long("updatedAt").default(0L)
    override val primaryKey = PrimaryKey(uid)
}

private object MdtLotteryGlobalState : Table("MdtLotteryGlobalState") {
    val key = varchar("key", 32)
    val resonanceCount = integer("resonanceCount").default(0)
    val resonanceRound = integer("resonanceRound").default(0)
    val lastTriggerInfo = varchar("lastTriggerInfo", 180).default("")
    val updatedAt = long("updatedAt").default(0L)
    override val primaryKey = PrimaryKey(key)
}

DBApi.registerTable(MdtLotteryPity)
DBApi.registerTable(MdtLotteryExtraState)
DBApi.registerTable(MdtLotteryGlobalState)

private enum class LotteryQuality(
    val rank: Int,
    val label: String,
    val badge: String,
    val colorTag: String,
    val accentHex: String,
    val fxColor: Color,
) {
    COMMON(0, "普通", "○", "[white]", "#d8e2ec", Color.valueOf("d8e2ec")),
    RARE(1, "稀有", "●", "[cyan]", "#5ce1e6", Color.valueOf("5ce1e6")),
    EPIC(2, "史诗", "◆", "[purple]", "#c084fc", Color.valueOf("c084fc")),
    LEGENDARY(3, "传说", "★", "[gold]", "#ffd37f", Color.valueOf("ffd37f")),
    TRANSCENDENT(4, "超越", "✦", "[red]", "#ff4d5a", Color.valueOf("ff4d5a")),
}

private enum class RewardKind(val quality: LotteryQuality, val displayLabel: String) {
    COMMON_JOKE(LotteryQuality.COMMON, "幸运冷笑话"),
    COMMON_SHIELD(LotteryQuality.COMMON, "瞬态超频护盾(25s)"),
    COMMON_HEAL(LotteryQuality.COMMON, "战地群体修复"),
    RARE_UNIT_T3(LotteryQuality.RARE, "3 模块特色 T3 单位"),
    RARE_CHAOS_GUN(LotteryQuality.RARE, "混沌枪膛(12s)"),
    RARE_MDC_50(LotteryQuality.RARE, "+50 MDC"),
    EPIC_UNIT_T4(LotteryQuality.EPIC, "3 模块招牌/随机 T4 单位"),
    LEGENDARY_UNIT_T5(LotteryQuality.LEGENDARY, "5 模块限时 180s T5 单位"),
    LEGENDARY_PROTOCOL(LotteryQuality.LEGENDARY, "传说协议技能（优先未拥有）"),
    LEGENDARY_TICKETS(LotteryQuality.LEGENDARY, "+8 次免费抽奖"),
    TRANSCENDENT_PROTOCOL(LotteryQuality.TRANSCENDENT, "超越协议技能三选一"),
}

private data class PlayerLotteryState(
    val pity80: Int,
    val pity300: Int,
    val lastFreeDrawDate: String,
    val roundDraws: Int,
    val freeTickets: Int,
)

private data class GlobalResonanceSnapshot(
    val count: Int,
    val round: Int,
    val lastTriggerInfo: String,
)

private data class ResonanceAdvanceResult(
    val prevCount: Int,
    val newCount: Int,
    val triggeredCount: Int,
    val newRound: Int,
    val mvpName: String,
    val mvpDraws: Int,
)

private data class PlannedRoll(
    val index: Int,
    val reward: RewardKind,
    val isHardPity80: Boolean,
    val isHardPity300: Boolean,
    val isTenGuarantee: Boolean,
    val triggerChoiceBox: Boolean,
)

private enum class ChoiceEntryType {
    UNIT_PREVIEW,
    PROTOCOL_SKILL,
    CHAOS_GUN,
    OVERCLOCK_SHIELD,
    MDC_DIRECT,
    FREE_TICKETS,
}

private data class ChoiceOption(
    val title: String,
    val subtitle: String,
    val type: ChoiceEntryType,
    val quality: LotteryQuality,
    val unitPreview: SkillsLotteryUnits.UnitPlanPreview? = null,
    val protocol: SkillShop.ProtocolSkillInfo? = null,
    val mdcAmount: Int = 0,
    val ticketAmount: Int = 0,
    val chaosSeconds: Int = 15,
)

private data class ResolvedDraw(
    val roll: PlannedRoll,
    val quality: LotteryQuality,
    val title: String,
    val floatingTitle: String,
    val detail: String,
    val joke: String?,
    val mdcGained: Int,
    val ticketsGained: Int = 0,
    val isFallback: Boolean,
    val broadcastPrizeName: String,
    val chosenFromBox: Boolean = false,
    val unitId: String? = null,
)

private data class DrawBatchSummary(
    val actorUid: String,
    val count: Int,
    val cost: Int,
    val ticketsUsed: Int,
    val mailTicketsUsed: Int = 0,
    val permTicketsUsed: Int = 0,
    val isFreeDraw: Boolean,
    val totalMdcGained: Int,
    val totalTicketsGained: Int,
    val newPity80: Int,
    val newPity300: Int,
    val balanceAfter: Int,
    val freeTicketsAfter: Int,
    val globalSnapshot: GlobalResonanceSnapshot,
    val results: List<ResolvedDraw>,
)

private val drawingPlayers = ConcurrentHashMap.newKeySet<String>()
private val skipAnimPrefs = ConcurrentHashMap<String, Boolean>()
private val activeLotteryMenus = ConcurrentHashMap.newKeySet<MenuV4>()
private val lotteryRoundEpoch = AtomicLong(0L)
private val bannerPinnedConns = ConcurrentHashMap.newKeySet<NetConnection>()
private val bannerConnEpoch = ConcurrentHashMap<NetConnection, Int>()
private val bannerWorldEpoch = AtomicInteger(0)

private fun skipAnimSettingKey(uid: String): String = "lottery.skipAnim.$uid"

private suspend fun loadSkipAnimPref(uid: String): Boolean {
    skipAnimPrefs[uid]?.let { return it }
    val persisted = withContext(Dispatchers.IO) {
        runCatching { MdtStorage.getSetting(skipAnimSettingKey(uid)) == "true" }.getOrDefault(false)
    }
    skipAnimPrefs[uid] = persisted
    return persisted
}

private suspend fun saveSkipAnimPref(uid: String, value: Boolean) {
    skipAnimPrefs[uid] = value
    withContext(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(skipAnimSettingKey(uid), if (value) "true" else "false") }
    }
}

private fun closeAllActiveLotteryMenus(notice: String? = null) {
    val open = activeLotteryMenus.toList()
    activeLotteryMenus.clear()
    open.forEach { menuRef ->
        runCatching {
            if (!menuRef.isClosed) {
                notice?.let { msg -> menuRef.player.sendMessage(msg) }
                menuRef.close()
            }
        }
    }
}

private fun requiredPaidCost(freeTickets: Int, drawCount: Int): Int {
    val actualCount = drawCount.coerceAtLeast(1)
    val usedTickets = freeTickets.coerceAtMost(actualCount).coerceAtLeast(0)
    val paidDrawsNeeded = (actualCount - usedTickets).coerceAtLeast(0)
    return when {
        paidDrawsNeeded <= 0 -> 0
        actualCount >= 10 -> {
            val unitCost = (effectiveTenCost() / 10).coerceAtLeast(1)
            if (usedTickets == 0) effectiveTenCost() else paidDrawsNeeded * unitCost
        }
        else -> paidDrawsNeeded * effectiveSingleCost()
    }
}
private val bannerGenCounter = AtomicInteger(0)

@Volatile
private var bannerBytes: ByteArray? = null

@Volatile
private var bannerSourcePath: String = "未加载"

@Volatile
private var activeJokes: List<String> = BUILTIN_JOKES

@Volatile
private var jokesSourceLabel: String = "内置 ${BUILTIN_JOKES.size} 条"

private fun effectiveSingleCost(): Int = singleCost.coerceAtLeast(1)
private fun effectiveTenCost(): Int = tenCost.coerceAtLeast(1)
private fun effectivePityLimit80(): Int = pityLimit.coerceAtLeast(1)
private fun effectivePityLimit300(): Int = transcendentPityLimit.coerceAtLeast(1)
private fun effectiveGlobalResonanceLimit(): Int = globalResonanceLimit.coerceAtLeast(10)
private fun effectiveGlobalTranscendentBonus(): Int = globalTranscendentBonus.coerceAtLeast(0)
private fun todayDateKey(): String = LocalDate.now().toString()

private fun isAccountAuthed(player: Player): Boolean {
    val data = PlayerData[player]
    return data.authed && data.id.startsWith("account:") &&
        data.id.substringAfter("account:").toIntOrNull() != null
}

private fun resolveLotteryIdentity(player: Player): wayzer.user.TrustLevel.MailActorIdentity? =
    with(trustLevel) { resolveMailActorIdentity(player) }

private fun isPlayerOnline(player: Player): Boolean {
    val con = player.con ?: return false
    return con.isConnected && Groups.player.contains(player)
}

private fun mapRuleDisableReason(): String? {
    if (!lotteryEnabled) return "[yellow]抽奖系统当前已被管理员关闭。"
    if (!Vars.state.isGame) return "[yellow]当前没有进行中的对局，暂时无法抽奖。"
    if (Vars.state.rules.pvp) return "[red]当前处于 PVP 模式，抽奖功能已禁用。"
    if (Vars.state.rules.tags.getBool("@noSkills")) return "[red]当前地图已禁用技能（@noSkills），无法使用抽奖。"
    if (Vars.state.rules.tags.getBool("@pure")) return "[red]当前地图处于纯净模式（@pure），无法使用抽奖。"
    if (Vars.state.rules.tags.getBool("@pureNoLevel3Skills")) return "[red]当前处于投票纯净模式（@pureNoLevel3Skills），无法使用抽奖。"
    return null
}

private fun checkLotteryAccess(player: Player): String? {
    mapRuleDisableReason()?.let { return it }
    val identity = resolveLotteryIdentity(player)
        ?: return "[yellow]未登录游客无法参与抽奖，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册账号。"
    if (!identity.isStaffTemp && skillsCore.levelOrder(player) < skillsCore.requiredOrder("2")) {
        return "[yellow]抽奖大厅需要资历 2 级及以上才可解锁。"
    }
    return null
}

// ---------------------------------------------------------------------------
// 数据库 IO 封装（严格在 Dispatchers.IO 执行）
// ---------------------------------------------------------------------------

private suspend fun <T> lotteryDb(block: () -> T): T = withContext(Dispatchers.IO) {
    val database = DBApi.db.get()
    exposedTransaction(database) { block() }
}

private fun loadPlayerStateInTx(uid: String): PlayerLotteryState {
    val pity80 = MdtLotteryPity.selectAll()
        .where { MdtLotteryPity.uid eq uid }
        .firstOrNull()
        ?.get(MdtLotteryPity.pity)
        ?.coerceAtLeast(0)
        ?: 0
    val extraRow = MdtLotteryExtraState.selectAll()
        .where { MdtLotteryExtraState.uid eq uid }
        .firstOrNull()
    return PlayerLotteryState(
        pity80 = pity80,
        pity300 = extraRow?.get(MdtLotteryExtraState.pity300)?.coerceAtLeast(0) ?: 0,
        lastFreeDrawDate = extraRow?.get(MdtLotteryExtraState.lastFreeDrawDate).orEmpty(),
        roundDraws = extraRow?.get(MdtLotteryExtraState.roundDraws)?.coerceAtLeast(0) ?: 0,
        freeTickets = extraRow?.get(MdtLotteryExtraState.freeTickets)?.coerceAtLeast(0) ?: 0,
    )
}

private fun savePlayerStateInTx(
    uid: String,
    playerName: String,
    newPity80: Int,
    newPity300: Int,
    markFreeDrawDate: String? = null,
    newFreeTickets: Int? = null,
) {
    val safe80 = newPity80.coerceAtLeast(0)
    val safe300 = newPity300.coerceAtLeast(0)
    val safeTickets = newFreeTickets?.coerceAtLeast(0)
    val now = System.currentTimeMillis()
    val safeName = playerName.take(64)
    val updatedPity = MdtLotteryPity.update({ MdtLotteryPity.uid eq uid }) {
        it[pity] = safe80
        it[updatedAt] = now
    }
    if (updatedPity == 0) {
        MdtLotteryPity.insert {
            it[MdtLotteryPity.uid] = uid
            it[pity] = safe80
            it[updatedAt] = now
        }
    }
    val existingExtra = MdtLotteryExtraState.selectAll()
        .where { MdtLotteryExtraState.uid eq uid }
        .firstOrNull()
    if (existingExtra == null) {
        MdtLotteryExtraState.insert {
            it[MdtLotteryExtraState.uid] = uid
            it[pity300] = safe300
            it[lastFreeDrawDate] = markFreeDrawDate.orEmpty()
            it[roundDraws] = 0
            it[lastPlayerName] = safeName
            it[freeTickets] = safeTickets ?: 0
            it[updatedAt] = now
        }
    } else {
        MdtLotteryExtraState.update({ MdtLotteryExtraState.uid eq uid }) {
            it[pity300] = safe300
            if (markFreeDrawDate != null) {
                it[lastFreeDrawDate] = markFreeDrawDate
            }
            if (safeTickets != null) {
                it[freeTickets] = safeTickets
            }
            it[lastPlayerName] = safeName
            it[updatedAt] = now
        }
    }
}

private suspend fun loadPlayerState(uid: String): PlayerLotteryState = runCatching {
    lotteryDb { loadPlayerStateInTx(uid) }
}.onFailure {
    logger.warning("[Lottery] 读取玩家保底状态失败 uid=$uid: ${it.message}")
}.getOrDefault(PlayerLotteryState(0, 0, "", 0, 0))

private suspend fun savePlayerState(
    uid: String,
    playerName: String,
    newPity80: Int,
    newPity300: Int,
    markFreeDrawDate: String? = null,
    newFreeTickets: Int? = null,
) {
    runCatching {
        lotteryDb {
            savePlayerStateInTx(uid, playerName, newPity80, newPity300, markFreeDrawDate, newFreeTickets)
        }
    }.onFailure {
        logger.warning("[Lottery] 保存玩家状态失败 uid=$uid: ${it.message}")
    }
}

private sealed class DrawDebitOutcome {
    data class AlreadyFreeDrawn(val date: String) : DrawDebitOutcome()
    data class InsufficientMdc(
        val needed: Int,
        val currentBalance: Int,
        val ticketsUsedIfEnough: Int,
    ) : DrawDebitOutcome()
    data class Committed(
        val prevState: PlayerLotteryState,
        val planned: List<PlannedRoll>,
        val newPity80: Int,
        val newPity300: Int,
        val mailTicketDeductions: List<MdtStorage.MailTicketLotDeduction>,
        val mailTicketsUsed: Int,
        val permTicketsUsed: Int,
        val mdcCost: Int,
        val balanceAfterDebit: Int,
    ) : DrawDebitOutcome()
}

private suspend fun prepareAndDebitDrawAtomically(
    uid: String,
    playerName: String,
    actualCount: Int,
    isFreeDraw: Boolean,
    today: String,
): DrawDebitOutcome = withContext(Dispatchers.IO) {
    val limit80 = effectivePityLimit80()
    val limit300 = effectivePityLimit300()
    MdtStorage.inTransaction {
        val ts = Instant.now()
        MdtStorage.lockMailSubjectInTx(uid, ts)
        val prevState = loadPlayerStateInTx(uid)
        if (isFreeDraw) {
            if (prevState.lastFreeDrawDate == today) {
                return@inTransaction DrawDebitOutcome.AlreadyFreeDrawn(today)
            }
            val (planned, newPity80, newPity300) = planDrawBatch(
                count = 1,
                startPity80 = prevState.pity80,
                startPity300 = prevState.pity300,
                limit80 = limit80,
                limit300 = limit300,
                isFreeDraw = true,
            )
            savePlayerStateInTx(
                uid = uid,
                playerName = playerName,
                newPity80 = newPity80,
                newPity300 = newPity300,
                markFreeDrawDate = today,
                newFreeTickets = null,
            )
            val curBal = MdtStorage.getMailMdcCountInTx(uid)
            return@inTransaction DrawDebitOutcome.Committed(
                prevState = prevState,
                planned = planned,
                newPity80 = newPity80,
                newPity300 = newPity300,
                mailTicketDeductions = emptyList(),
                mailTicketsUsed = 0,
                permTicketsUsed = 0,
                mdcCost = 0,
                balanceAfterDebit = curBal,
            )
        }

        // ① 统计可用邮件单抽券（FEFO）与永久免费券，按 requiredPaidCost 校验 MDC 是否充足后再统一原子扣款
        val mailSummary = MdtStorage.getMailTicketSummaryInTx(uid, ts)
        val mailWillUse = mailSummary.availableCount.coerceAtMost(actualCount).coerceAtLeast(0)
        val needAfterMail = (actualCount - mailWillUse).coerceAtLeast(0)
        val permWillUse = prevState.freeTickets.coerceAtMost(needAfterMail).coerceAtLeast(0)
        val totalTicketsUsed = mailWillUse + permWillUse
        val cost = requiredPaidCost(totalTicketsUsed, actualCount)
        val currentBal = MdtStorage.getMailMdcCountInTx(uid)
        if (cost > 0 && currentBal < cost) {
            return@inTransaction DrawDebitOutcome.InsufficientMdc(
                needed = cost,
                currentBalance = currentBal,
                ticketsUsedIfEnough = totalTicketsUsed,
            )
        }

        val deductions = if (mailWillUse > 0) {
            MdtStorage.consumeMailTicketLotsFefoInTx(
                ownerUid = uid,
                maxCount = mailWillUse,
                actorName = playerName,
                reference = ts,
                recordAudit = true,
                auditDetailNote = if (actualCount >= 10) "lottery_ten" else "lottery_single",
            )
        } else {
            emptyList()
        }
        val actualMailUsed = deductions.sumOf { it.usedCount }
        if (actualMailUsed != mailWillUse) {
            error("FEFO mail ticket mismatch uid=$uid expected=$mailWillUse actual=$actualMailUsed")
        }
        if (cost > 0 && !MdtStorage.debitMailMdcInTx(uid, cost)) {
            error("Concurrent MDC debit failed uid=$uid cost=$cost")
        }

        val (planned, newPity80, newPity300) = planDrawBatch(
            count = actualCount,
            startPity80 = prevState.pity80,
            startPity300 = prevState.pity300,
            limit80 = limit80,
            limit300 = limit300,
            isFreeDraw = false,
        )
        val remainingPermTickets = (prevState.freeTickets - permWillUse).coerceAtLeast(0)
        savePlayerStateInTx(
            uid = uid,
            playerName = playerName,
            newPity80 = newPity80,
            newPity300 = newPity300,
            markFreeDrawDate = null,
            newFreeTickets = if (permWillUse > 0) remainingPermTickets else null,
        )
        val balanceAfterDebit = MdtStorage.getMailMdcCountInTx(uid)
        DrawDebitOutcome.Committed(
            prevState = prevState,
            planned = planned,
            newPity80 = newPity80,
            newPity300 = newPity300,
            mailTicketDeductions = deductions,
            mailTicketsUsed = actualMailUsed,
            permTicketsUsed = permWillUse,
            mdcCost = cost,
            balanceAfterDebit = balanceAfterDebit,
        )
    }
}

private suspend fun rollbackCommittedDrawDebit(
    uid: String,
    playerName: String,
    committed: DrawDebitOutcome.Committed,
    reason: String = "lottery_abort_rollback",
) {
    withContext(NonCancellable + Dispatchers.IO) {
        val restoredBalance = runCatching {
            MdtStorage.inTransaction {
                MdtStorage.lockMailSubjectInTx(uid)
                if (committed.mailTicketDeductions.isNotEmpty()) {
                    MdtStorage.restoreMailTicketLotsInTx(uid, committed.mailTicketDeductions, playerName, reason)
                }
                if (committed.mdcCost > 0) {
                    MdtStorage.addCurrentMailMdcInTx(uid, committed.mdcCost)
                }
                savePlayerStateInTx(
                    uid = uid,
                    playerName = playerName,
                    newPity80 = committed.prevState.pity80,
                    newPity300 = committed.prevState.pity300,
                    markFreeDrawDate = committed.prevState.lastFreeDrawDate,
                    newFreeTickets = committed.prevState.freeTickets,
                )
                MdtStorage.getMailMdcCountInTx(uid)
            }
        }.onFailure {
            logger.severe("[Lottery] 回滚抽卡扣费失败 uid=$uid: ${it.message}")
        }.getOrNull()
        if (restoredBalance != null && committed.mdcCost > 0) {
            with(trustPoint) {
                onMailCurrentMdcSync(uid, committed.mdcCost, restoredBalance, "Lottery:rollback")
            }
        }
    }
}

private suspend fun addFreeTickets(uid: String, playerName: String, delta: Int): Int {
    if (delta <= 0) return loadPlayerState(uid).freeTickets
    val now = System.currentTimeMillis()
    val safeName = playerName.take(64)
    return runCatching {
        lotteryDb {
            val existing = MdtLotteryExtraState.selectAll()
                .where { MdtLotteryExtraState.uid eq uid }
                .firstOrNull()
            if (existing == null) {
                MdtLotteryExtraState.insert {
                    it[MdtLotteryExtraState.uid] = uid
                    it[pity300] = 0
                    it[lastFreeDrawDate] = ""
                    it[roundDraws] = 0
                    it[lastPlayerName] = safeName
                    it[freeTickets] = delta
                    it[updatedAt] = now
                }
                delta
            } else {
                val next = (existing[MdtLotteryExtraState.freeTickets].coerceAtLeast(0) + delta).coerceAtLeast(0)
                MdtLotteryExtraState.update({ MdtLotteryExtraState.uid eq uid }) {
                    it[freeTickets] = next
                    it[lastPlayerName] = safeName
                    it[updatedAt] = now
                }
                next
            }
        }
    }.onFailure {
        logger.warning("[Lottery] 发放免费抽奖次数失败 uid=$uid delta=$delta: ${it.message}")
    }.getOrDefault(0)
}

private suspend fun loadGlobalResonance(): GlobalResonanceSnapshot = runCatching {
    lotteryDb {
        val row = MdtLotteryGlobalState.selectAll()
            .where { MdtLotteryGlobalState.key eq GLOBAL_RESONANCE_KEY }
            .firstOrNull()
        GlobalResonanceSnapshot(
            count = row?.get(MdtLotteryGlobalState.resonanceCount)?.coerceAtLeast(0) ?: 0,
            round = row?.get(MdtLotteryGlobalState.resonanceRound)?.coerceAtLeast(0) ?: 0,
            lastTriggerInfo = row?.get(MdtLotteryGlobalState.lastTriggerInfo).orEmpty(),
        )
    }
}.onFailure {
    logger.warning("[Lottery] 读取全服共振状态失败: ${it.message}")
}.getOrDefault(GlobalResonanceSnapshot(0, 0, ""))

private suspend fun advanceGlobalResonance(
    uid: String,
    playerName: String,
    deltaDraws: Int,
): ResonanceAdvanceResult = withContext(Dispatchers.IO) {
    if (deltaDraws <= 0) {
        val snap = loadGlobalResonance()
        return@withContext ResonanceAdvanceResult(snap.count, snap.count, 0, snap.round, playerName, 0)
    }
    synchronized(globalResonanceLock) {
        val database = DBApi.db.get()
        exposedTransaction(database) {
            val now = System.currentTimeMillis()
            val safeName = playerName.take(64)
            val limit = effectiveGlobalResonanceLimit()

            // 累加玩家本轮贡献抽数
            val curExtra = MdtLotteryExtraState.selectAll()
                .where { MdtLotteryExtraState.uid eq uid }
                .firstOrNull()
            if (curExtra == null) {
                MdtLotteryExtraState.insert {
                    it[MdtLotteryExtraState.uid] = uid
                    it[pity300] = 0
                    it[lastFreeDrawDate] = ""
                    it[roundDraws] = deltaDraws
                    it[lastPlayerName] = safeName
                    it[updatedAt] = now
                }
            } else {
                val curContrib = curExtra[MdtLotteryExtraState.roundDraws].coerceAtLeast(0)
                MdtLotteryExtraState.update({ MdtLotteryExtraState.uid eq uid }) {
                    it[roundDraws] = curContrib + deltaDraws
                    it[lastPlayerName] = safeName
                    it[updatedAt] = now
                }
            }

            val row = MdtLotteryGlobalState.selectAll()
                .where { MdtLotteryGlobalState.key eq GLOBAL_RESONANCE_KEY }
                .firstOrNull()
            val prevCount = row?.get(MdtLotteryGlobalState.resonanceCount)?.coerceAtLeast(0) ?: 0
            val prevRound = row?.get(MdtLotteryGlobalState.resonanceRound)?.coerceAtLeast(0) ?: 0
            val sumCount = prevCount + deltaDraws
            val triggers = sumCount / limit
            val nextCount = sumCount % limit
            val nextRound = prevRound + triggers

            var mvpName = safeName
            var mvpDraws = deltaDraws
            var triggerInfo = row?.get(MdtLotteryGlobalState.lastTriggerInfo).orEmpty()

            if (triggers > 0) {
                val topRow = MdtLotteryExtraState.selectAll()
                    .orderBy(MdtLotteryExtraState.roundDraws to SortOrder.DESC)
                    .limit(1)
                    .firstOrNull()
                if (topRow != null) {
                    val topDraws = topRow[MdtLotteryExtraState.roundDraws].coerceAtLeast(0)
                    val topName = topRow[MdtLotteryExtraState.lastPlayerName].ifBlank { safeName }
                    if (topDraws > 0) {
                        mvpName = topName
                        mvpDraws = topDraws
                    }
                }
                triggerInfo = "第${nextRound}轮：引爆者 $safeName / 贡献王 $mvpName(${mvpDraws}抽)"
                MdtLotteryExtraState.update({ MdtLotteryExtraState.roundDraws greater 0 }) {
                    it[roundDraws] = 0
                }
            }

            if (row == null) {
                MdtLotteryGlobalState.insert {
                    it[key] = GLOBAL_RESONANCE_KEY
                    it[resonanceCount] = nextCount
                    it[resonanceRound] = nextRound
                    it[lastTriggerInfo] = triggerInfo.take(180)
                    it[updatedAt] = now
                }
            } else {
                MdtLotteryGlobalState.update({ MdtLotteryGlobalState.key eq GLOBAL_RESONANCE_KEY }) {
                    it[resonanceCount] = nextCount
                    it[resonanceRound] = nextRound
                    it[lastTriggerInfo] = triggerInfo.take(180)
                    it[updatedAt] = now
                }
            }

            ResonanceAdvanceResult(
                prevCount = prevCount,
                newCount = nextCount,
                triggeredCount = triggers,
                newRound = nextRound,
                mvpName = mvpName,
                mvpDraws = mvpDraws,
            )
        }
    }
}

private suspend fun readMdcBalance(uid: String): Int = withContext(Dispatchers.IO) {
    runCatching { trustPoint.getMailMdcPoints(uid) }.getOrDefault(0)
}

private suspend fun readMailTicketSummary(uid: String): MdtStorage.MailTicketSummary = withContext(Dispatchers.IO) {
    runCatching { MdtStorage.getMailTicketSummary(uid) }
        .onFailure { logger.warning("[Lottery] 读取邮件抽奖券余量失败 uid=$uid: ${it.message}") }
        .getOrDefault(MdtStorage.MailTicketSummary())
}

private suspend fun rewardMdc(uid: String, amount: Int, reason: String): Int = withContext(Dispatchers.IO) {
    if (amount <= 0) return@withContext runCatching { trustPoint.getMailMdcPoints(uid) }.getOrDefault(0)
    // 抽奖获得的 MDC 仅计入当前余额，不增加累计 MDC（同时支持 account:<id> 与核验通过的 staff:<uuid>）
    runCatching { trustPoint.addCurrentMailMdcPoints(uid, amount, reason) }.getOrDefault(0)
}

// ---------------------------------------------------------------------------
// 横幅贴图与冷笑话加载
// ---------------------------------------------------------------------------

private fun locateBannerFile(): File? {
    val candidates = buildList {
        runCatching { Vars.dataDirectory?.file() }.getOrNull()?.let { dataDir ->
            add(File(dataDir, "scripts/wayzer/user/ext/lottery-banner.png"))
        }
        add(File("config/scripts/wayzer/user/ext/lottery-banner.png"))
        add(File("scripts/wayzer/user/ext/lottery-banner.png"))
        add(File("mdtserver/config/scripts/wayzer/user/ext/lottery-banner.png"))
    }
    return candidates.firstOrNull { it.isFile && it.canRead() }
}

private fun reloadBannerResource(): String {
    val file = locateBannerFile()
    if (file == null) {
        bannerBytes = null
        bannerSourcePath = "未找到 lottery-banner.png"
        return bannerSourcePath
    }
    val size = file.length()
    if (size <= 0L || size > BANNER_MAX_BYTES) {
        bannerBytes = null
        bannerSourcePath = "横幅体积超限或为空(${size}B，上限${BANNER_MAX_BYTES}B)"
        logger.warning("[Lottery] $bannerSourcePath: ${file.path}")
        return bannerSourcePath
    }
    return runCatching {
        val bytes = file.readBytes()
        bannerBytes = bytes
        bannerSourcePath = file.path
        bannerGenCounter.incrementAndGet()
        bannerPinnedConns.clear()
        "已加载 ${bytes.size}B (${file.name})"
    }.onFailure {
        bannerBytes = null
        bannerSourcePath = "读取失败: ${it.message}"
        logger.warning("[Lottery] 加载横幅贴图失败: ${it.message}")
    }.getOrElse { "读取失败" }
}

private fun ensureBannerStreamed(player: Player): Boolean {
    val bytes = bannerBytes ?: return false
    val con = player.con ?: return false
    if (!con.isConnected) return false
    val version = "g${bannerGenCounter.get()}_w${bannerWorldEpoch.get()}_c${bannerConnEpoch.getOrDefault(con, 0)}"
    val ok = MenuV4Textures.ensurePinnedSent(player, BANNER_TEXTURE_NAME, bytes, version)
    if (ok) bannerPinnedConns += con
    return ok
}

private fun locateJokesFile(): File? {
    val rawPath = externalJokesFile.trim()
    if (rawPath.isEmpty()) return null
    val candidates = buildList {
        val direct = File(rawPath)
        add(direct)
        if (!direct.isAbsolute) {
            runCatching { Vars.dataDirectory?.file() }.getOrNull()?.let { dataDir ->
                val rel = rawPath.removePrefix("config/").removePrefix("config\\")
                add(File(dataDir, rel))
            }
        }
    }
    return candidates.firstOrNull { it.isFile && it.canRead() }
}

private fun reloadJokesResource(): String {
    val file = locateJokesFile()
    if (file == null) {
        activeJokes = BUILTIN_JOKES
        jokesSourceLabel = "内置 ${BUILTIN_JOKES.size} 条"
        return jokesSourceLabel
    }
    return runCatching {
        val lines = file.readLines(StandardCharsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        if (lines.isEmpty()) {
            activeJokes = BUILTIN_JOKES
            jokesSourceLabel = "外部文件为空，改用内置 ${BUILTIN_JOKES.size} 条"
        } else {
            activeJokes = lines
            jokesSourceLabel = "外部 ${lines.size} 条 (${file.name})"
        }
        jokesSourceLabel
    }.onFailure {
        activeJokes = BUILTIN_JOKES
        jokesSourceLabel = "外部读取失败，改用内置 ${BUILTIN_JOKES.size} 条"
        logger.warning("[Lottery] 读取外部笑话文件失败: ${it.message}")
    }.getOrElse { jokesSourceLabel }
}

// ---------------------------------------------------------------------------
// 五档万分比奖池概率、80/300 双保底、每日免费削弱池与 3 选 1 触发器
// ---------------------------------------------------------------------------

private fun rollLegendaryReward(): RewardKind {
    val r = Random.nextInt(100)
    return when {
        r < 50 -> RewardKind.LEGENDARY_UNIT_T5
        r < 85 -> RewardKind.LEGENDARY_PROTOCOL
        else -> RewardKind.LEGENDARY_TICKETS
    }
}

private fun rollEpicReward(): RewardKind = RewardKind.EPIC_UNIT_T4

private fun rollNormalReward(): RewardKind {
    // 总权重 10000：普通 5500 (55.0%) / 稀有 3200 (32.0%) / 史诗 920 (9.2%) / 传说 300 (3.0%) / 超越 80 (0.8%)
    // 仅稀有档产出 MDC；传说/超越非单位与协议集齐折算均发放免费抽奖次数
    val r = Random.nextInt(10_000)
    return when {
        r < 3500 -> RewardKind.COMMON_JOKE          // 35.00%
        r < 4600 -> RewardKind.COMMON_SHIELD        // 11.00%
        r < 5500 -> RewardKind.COMMON_HEAL          //  9.00%
        r < 7200 -> RewardKind.RARE_UNIT_T3         // 17.00%
        r < 7900 -> RewardKind.RARE_CHAOS_GUN       //  7.00%
        r < 8700 -> RewardKind.RARE_MDC_50          //  8.00%
        r < 9620 -> RewardKind.EPIC_UNIT_T4         //  9.20%
        r < 9770 -> RewardKind.LEGENDARY_UNIT_T5    //  1.50%
        r < 9875 -> RewardKind.LEGENDARY_PROTOCOL   //  1.05%
        r < 9920 -> RewardKind.LEGENDARY_TICKETS    //  0.45%
        else -> RewardKind.TRANSCENDENT_PROTOCOL    //  0.80%
    }
}

private fun rollFreeDrawReward(): RewardKind {
    // 每日免费削弱池总权重 10000：史诗/传说/超越概率 ÷ 3
    // 普通 6066 (60.66%) / 稀有 3500 (35.00%) / 史诗 307 (3.07%) / 传说 100 (1.00%) / 超越 27 (0.27%)
    val r = Random.nextInt(10_000)
    return when {
        r < 3860 -> RewardKind.COMMON_JOKE
        r < 5073 -> RewardKind.COMMON_SHIELD
        r < 6066 -> RewardKind.COMMON_HEAL
        r < 7926 -> RewardKind.RARE_UNIT_T3
        r < 8692 -> RewardKind.RARE_CHAOS_GUN
        r < 9566 -> RewardKind.RARE_MDC_50
        r < 9873 -> RewardKind.EPIC_UNIT_T4
        r < 9923 -> RewardKind.LEGENDARY_UNIT_T5
        r < 9958 -> RewardKind.LEGENDARY_PROTOCOL
        r < 9973 -> RewardKind.LEGENDARY_TICKETS
        else -> RewardKind.TRANSCENDENT_PROTOCOL
    }
}

private fun rollChoiceBoxTrigger(quality: LotteryQuality): Boolean = when (quality) {
    LotteryQuality.TRANSCENDENT -> true
    LotteryQuality.LEGENDARY -> Random.nextInt(100) < 25
    LotteryQuality.EPIC -> Random.nextInt(100) < 20
    LotteryQuality.RARE -> Random.nextInt(100) < 15
    LotteryQuality.COMMON -> false
}

private fun planDrawBatch(
    count: Int,
    startPity80: Int,
    startPity300: Int,
    limit80: Int,
    limit300: Int,
    isFreeDraw: Boolean,
): Triple<List<PlannedRoll>, Int, Int> {
    var cur80 = startPity80.coerceAtLeast(0)
    var cur300 = startPity300.coerceAtLeast(0)
    val planned = ArrayList<PlannedRoll>(count)

    for (i in 0 until count) {
        val hit300 = cur300 + 1 >= limit300
        val hit80 = !hit300 && (cur80 + 1 >= limit80)
        val reward = when {
            hit300 -> RewardKind.TRANSCENDENT_PROTOCOL
            hit80 -> rollLegendaryReward()
            isFreeDraw -> rollFreeDrawReward()
            else -> rollNormalReward()
        }
        when (reward.quality) {
            LotteryQuality.TRANSCENDENT -> {
                cur300 = 0
                cur80 = 0
            }
            LotteryQuality.LEGENDARY -> {
                cur80 = 0
                cur300++
            }
            else -> {
                cur80++
                cur300++
            }
        }
        planned.add(
            PlannedRoll(
                index = i,
                reward = reward,
                isHardPity80 = hit80,
                isHardPity300 = hit300,
                isTenGuarantee = false,
                triggerChoiceBox = rollChoiceBoxTrigger(reward.quality),
            )
        )
    }

    if (count >= 10 && planned.none { it.reward.quality.rank >= LotteryQuality.EPIC.rank }) {
        val last = planned.last()
        val upgraded = rollEpicReward()
        planned[planned.lastIndex] = last.copy(
            reward = upgraded,
            isTenGuarantee = true,
            triggerChoiceBox = rollChoiceBoxTrigger(upgraded.quality),
        )
    }
    return Triple(planned, cur80, cur300)
}

private fun pickBatchJoke(usedIndices: MutableSet<Int>): String {
    val pool = activeJokes
    if (pool.isEmpty()) return "抽卡不歪叫欧气，歪了叫替下一发垫概率。"
    if (usedIndices.size >= pool.size) usedIndices.clear()
    var idx = Random.nextInt(pool.size)
    var tries = 0
    while (idx in usedIndices && tries < 12) {
        idx = Random.nextInt(pool.size)
        tries++
    }
    usedIndices.add(idx)
    return pool[idx]
}

// ---------------------------------------------------------------------------
// 奖励落地（含协议技能互通、单位上限补偿、即时增益补偿）
// ---------------------------------------------------------------------------

private fun buildUnitResolvedDraw(
    roll: PlannedRoll,
    tier: Int,
    fallbackMdc: Int,
    fallbackTickets: Int,
    online: Boolean,
    outcome: SkillsLotteryUnits.UnitSpawnOutcome?,
    chosenFromBox: Boolean = false,
): ResolvedDraw {
    if (outcome != null && outcome.spawned) {
        val timedSuffix = if (outcome.timedSeconds > 0) "（限时${outcome.timedSeconds}秒）" else ""
        val fullTitle = "${outcome.displayName}$timedSuffix"
        val floatTitle = if (outcome.isSignature) {
            outcome.displayName.take(22)
        } else {
            "T${outcome.tier} 特化·${outcome.unitCnName}"
        }
        val abilList = outcome.abilityNames
        val wpnList = outcome.weaponNames
        val broadcastModules = (abilList + wpnList).ifEmpty { outcome.moduleNames }
        val broadcastName = when {
            outcome.isSignature -> fullTitle
            broadcastModules.isNotEmpty() ->
                "搭载了【${broadcastModules.joinToString(" · ")}】的 ${outcome.unitCnName}$timedSuffix"
            else -> fullTitle
        }
        val detail = outcome.detailText.ifBlank {
            buildString {
                if (abilList.isNotEmpty()) append("能力：${abilList.joinToString(" · ")}")
                if (wpnList.isNotEmpty()) {
                    if (isNotEmpty()) append(" | ")
                    append("武器：${wpnList.joinToString(" · ")}")
                }
                if (isEmpty() && outcome.moduleNames.isNotEmpty()) {
                    append("模块：${outcome.moduleNames.joinToString(" · ")}")
                }
                if (isEmpty()) append("${outcome.unitCnName} 已空投至战场")
            }
        }
        return ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = fullTitle,
            floatingTitle = floatTitle,
            detail = detail,
            joke = null,
            mdcGained = 0,
            ticketsGained = 0,
            isFallback = outcome.capFallback,
            broadcastPrizeName = broadcastName,
            chosenFromBox = chosenFromBox,
            unitId = outcome.unitId,
        )
    }

    val reasonNote = when {
        !online -> "玩家离线，无法投放单位"
        outcome != null && outcome.detailText.isNotBlank() -> outcome.detailText
        else -> "本局或个人特化单位已达上限"
    }
    if (fallbackTickets > 0) {
        return ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = "T${tier} 单位折算 +${fallbackTickets} 次免费抽",
            floatingTitle = "+${fallbackTickets} 次免费抽(上限补偿)",
            detail = "$reasonNote，已自动折算 +${fallbackTickets} 次免费抽奖",
            joke = null,
            mdcGained = 0,
            ticketsGained = fallbackTickets,
            isFallback = true,
            broadcastPrizeName = "${roll.reward.quality.label} T${tier} 单位折算 ${fallbackTickets} 次免费抽",
            chosenFromBox = chosenFromBox,
        )
    }
    if (fallbackMdc > 0) {
        return ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = "T${tier} 单位折算 +${fallbackMdc} MDC",
            floatingTitle = "+${fallbackMdc} MDC(折算)",
            detail = "$reasonNote，已自动补偿 +$fallbackMdc MDC（仅计入当前，不计入累计）",
            joke = null,
            mdcGained = fallbackMdc,
            ticketsGained = 0,
            isFallback = true,
            broadcastPrizeName = "${roll.reward.quality.label} T${tier} 单位折算 ${fallbackMdc} MDC",
            chosenFromBox = chosenFromBox,
        )
    }
    return ResolvedDraw(
        roll = roll,
        quality = roll.reward.quality,
        title = "T${tier} 单位未能投放",
        floatingTitle = "T${tier} 未能投放",
        detail = "$reasonNote（当前档位不折算 MDC，请确保附身存活单位后再抽）",
        joke = null,
        mdcGained = 0,
        ticketsGained = 0,
        isFallback = true,
        broadcastPrizeName = "T${tier} 单位（未投放）",
        chosenFromBox = chosenFromBox,
    )
}

private fun resolveUnitRewardOnGameThread(
    player: Player,
    uid: String,
    roll: PlannedRoll,
    tier: Int,
    fallbackMdc: Int,
    fallbackTickets: Int,
    online: Boolean,
): ResolvedDraw {
    val outcome = if (online) {
        runCatching { unitEngine.rollAndSpawnTierUnit(player, uid, tier) }
            .onFailure { logger.warning("[Lottery] 生成 T$tier 单位异常 uid=$uid: ${it.message}") }
            .getOrNull()
    } else {
        null
    }
    return buildUnitResolvedDraw(roll, tier, fallbackMdc, fallbackTickets, online, outcome)
}

private fun resolveInstantBuffOnGameThread(
    player: Player,
    roll: PlannedRoll,
    fallbackMdc: Int,
    online: Boolean,
    chosenFromBox: Boolean = false,
    applier: () -> SkillsLotteryUnits.InstantEffectOutcome,
): ResolvedDraw {
    val outcome = if (online) {
        runCatching { applier() }
            .onFailure { logger.warning("[Lottery] 施加即时特效失败 kind=${roll.reward}: ${it.message}") }
            .getOrNull()
    } else {
        null
    }

    if (outcome != null && outcome.applied) {
        return ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = outcome.displayName,
            floatingTitle = outcome.displayName.take(20),
            detail = outcome.detailText.ifBlank { "即时战地增益已生效" },
            joke = null,
            mdcGained = 0,
            isFallback = false,
            broadcastPrizeName = outcome.displayName,
            chosenFromBox = chosenFromBox,
        )
    }

    if (fallbackMdc > 0) {
        return ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = "${roll.reward.displayLabel} -> +${fallbackMdc} MDC",
            floatingTitle = "+${fallbackMdc} MDC(补偿)",
            detail = "当前无存活受术单位，已自动折算补偿 +$fallbackMdc MDC（仅计入当前，不计入累计）",
            joke = null,
            mdcGained = fallbackMdc,
            isFallback = true,
            broadcastPrizeName = "+${fallbackMdc} MDC",
            chosenFromBox = chosenFromBox,
        )
    }
    return ResolvedDraw(
        roll = roll,
        quality = roll.reward.quality,
        title = "${roll.reward.displayLabel}（未生效）",
        floatingTitle = "${roll.reward.displayLabel}(未生效)",
        detail = "当前无存活受术单位，该即时增益未能生效",
        joke = null,
        mdcGained = 0,
        isFallback = true,
        broadcastPrizeName = roll.reward.displayLabel,
        chosenFromBox = chosenFromBox,
    )
}

private suspend fun resolveProtocolSkillReward(
    uid: String,
    roll: PlannedRoll,
    tierCode: String,
    fullOwnedTickets: Int,
    specificProtocol: SkillShop.ProtocolSkillInfo? = null,
    chosenFromBox: Boolean = false,
): ResolvedDraw {
    val quality = roll.reward.quality
    if (!MdtStorage.isPersistentAccountUid(uid)) {
        return ResolvedDraw(
            roll = roll,
            quality = quality,
            title = "临时管理主体折算 +$fullOwnedTickets 次免费抽",
            floatingTitle = "+$fullOwnedTickets 次免费抽(未绑账号)",
            detail = "未绑定正式账号前暂不解锁永久协议技能，自动折算为 +$fullOwnedTickets 次免费抽奖",
            joke = null,
            mdcGained = 0,
            ticketsGained = fullOwnedTickets,
            isFallback = true,
            broadcastPrizeName = "${quality.label}协议折算 $fullOwnedTickets 次免费抽",
            chosenFromBox = chosenFromBox,
        )
    }
    val chosen = specificProtocol ?: withContext(Dispatchers.IO) {
        skillShop.unownedProtocolSkills(uid, tierCode).randomOrNull()
    }
    if (chosen == null) {
        return ResolvedDraw(
            roll = roll,
            quality = quality,
            title = "${quality.label}协议集齐折算 +$fullOwnedTickets 次免费抽",
            floatingTitle = "+$fullOwnedTickets 次免费抽(协议集齐)",
            detail = "你已解锁全部${quality.label}协议技能，自动折算为 +$fullOwnedTickets 次免费抽奖",
            joke = null,
            mdcGained = 0,
            ticketsGained = fullOwnedTickets,
            isFallback = true,
            broadcastPrizeName = "${quality.label}协议集齐折算 $fullOwnedTickets 次免费抽",
            chosenFromBox = chosenFromBox,
        )
    }
    val granted = withContext(Dispatchers.IO) {
        skillShop.grantProtocolSkillFromLottery(uid, chosen.code)
    }
    if (!granted) {
        return ResolvedDraw(
            roll = roll,
            quality = quality,
            title = "${chosen.plainName}（已拥有折算 +$fullOwnedTickets 次免费抽）",
            floatingTitle = "+$fullOwnedTickets 次免费抽(重复折算)",
            detail = "你已拥有 ${chosen.plainName}，自动折算为 +$fullOwnedTickets 次免费抽奖",
            joke = null,
            mdcGained = 0,
            ticketsGained = fullOwnedTickets,
            isFallback = true,
            broadcastPrizeName = "${chosen.plainName}重复折算 $fullOwnedTickets 次免费抽",
            chosenFromBox = chosenFromBox,
        )
    }
    return ResolvedDraw(
        roll = roll,
        quality = quality,
        title = "解锁协议：${chosen.plainName}",
        floatingTitle = "${quality.badge} ${chosen.plainName}",
        detail = "${chosen.description}（已永久解锁，可在 /skill shop 协议分区使用）",
        joke = null,
        mdcGained = 0,
        ticketsGained = 0,
        isFallback = false,
        broadcastPrizeName = "${quality.label}协议【${chosen.plainName}】",
        chosenFromBox = chosenFromBox,
    )
}

private suspend fun executeSingleRoll(
    player: Player,
    uid: String,
    roll: PlannedRoll,
    usedJokes: MutableSet<Int>,
    online: Boolean,
): ResolvedDraw = when (roll.reward) {
    RewardKind.COMMON_JOKE -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.COMMON,
        title = "幸运冷笑话",
        floatingTitle = "幸运冷笑话",
        detail = "保底进度 +1，祝你下一发欧气爆发！",
        joke = pickBatchJoke(usedJokes),
        mdcGained = 0,
        isFallback = false,
        broadcastPrizeName = "幸运冷笑话",
    )
    RewardKind.COMMON_SHIELD -> resolveInstantBuffOnGameThread(
        player, roll, fallbackMdc = 0, online = online
    ) { unitEngine.applyInstantOverclockShield(player) }
    RewardKind.COMMON_HEAL -> resolveInstantBuffOnGameThread(
        player, roll, fallbackMdc = 0, online = online
    ) { unitEngine.applyInstantFieldHeal(player) }
    RewardKind.RARE_UNIT_T3 -> resolveUnitRewardOnGameThread(
        player, uid, roll, tier = 3, fallbackMdc = FALLBACK_MDC_T3, fallbackTickets = 0, online = online
    )
    RewardKind.RARE_CHAOS_GUN -> resolveInstantBuffOnGameThread(
        player, roll, fallbackMdc = FALLBACK_MDC_CHAOS, online = online
    ) { unitEngine.applyChaosGun(player, 12) }
    RewardKind.RARE_MDC_50 -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.RARE,
        title = "+50 MDC",
        floatingTitle = "+50 MDC",
        detail = "稀有资金补给 +50 MDC（仅计入当前，不计入累计）",
        joke = null,
        mdcGained = 50,
        isFallback = false,
        broadcastPrizeName = "50 MDC",
    )
    RewardKind.EPIC_UNIT_T4 -> resolveUnitRewardOnGameThread(
        player, uid, roll, tier = 4, fallbackMdc = 0, fallbackTickets = 0, online = online
    )
    RewardKind.LEGENDARY_UNIT_T5 -> resolveUnitRewardOnGameThread(
        player, uid, roll, tier = 5, fallbackMdc = 0, fallbackTickets = FALLBACK_TICKETS_T5, online = online
    )
    RewardKind.LEGENDARY_PROTOCOL -> resolveProtocolSkillReward(
        uid, roll, tierCode = "legendary", fullOwnedTickets = LEGENDARY_REWARD_TICKETS
    )
    RewardKind.LEGENDARY_TICKETS -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.LEGENDARY,
        title = "+$LEGENDARY_REWARD_TICKETS 次免费抽奖",
        floatingTitle = "★ +$LEGENDARY_REWARD_TICKETS 次免费抽",
        detail = "传说幸运补给 +$LEGENDARY_REWARD_TICKETS 次免费抽奖（下次抽奖优先抵扣）",
        joke = null,
        mdcGained = 0,
        ticketsGained = LEGENDARY_REWARD_TICKETS,
        isFallback = false,
        broadcastPrizeName = "$LEGENDARY_REWARD_TICKETS 次免费抽奖",
    )
    RewardKind.TRANSCENDENT_PROTOCOL -> resolveProtocolSkillReward(
        uid, roll, tierCode = "transcendent", fullOwnedTickets = TRANSCENDENT_REWARD_TICKETS
    )
}

// ---------------------------------------------------------------------------
// 3 选 1 战术弹窗（稀有 15% / 史诗 20% / 传说 25% / 超越 100%，20s 超时自动随机）
// ---------------------------------------------------------------------------

private suspend fun buildChoiceOptionsForRoll(
    player: Player,
    uid: String,
    roll: PlannedRoll,
    allowWorld: Boolean,
): List<ChoiceOption> {
    val q = roll.reward.quality
    val list = mutableListOf<ChoiceOption>()

    fun unitPreviewOption(tier: Int, exclude: Set<String>): ChoiceOption? {
        if (!allowWorld) return null
        val preview = runCatching { unitEngine.previewTierUnit(player, uid, tier, exclude) }.getOrNull() ?: return null
        val shortMod = preview.moduleNames.take(3).joinToString("·")
        val titleText = if (preview.isSignature) {
            "${q.colorTag}★ ${preview.displayName}[]"
        } else {
            "${q.colorTag}T$tier ${preview.unitCnName}[]"
        }
        val subText = buildString {
            append(shortMod.ifBlank { preview.detailText.take(28) })
            if (preview.timedSeconds > 0) append(" (${preview.timedSeconds}s)")
        }
        return ChoiceOption(
            title = titleText,
            subtitle = subText,
            type = ChoiceEntryType.UNIT_PREVIEW,
            quality = q,
            unitPreview = preview,
        )
    }

    when (q) {
        LotteryQuality.RARE -> {
            val u1 = unitPreviewOption(3, emptySet())
            if (u1 != null) list += u1
            list += ChoiceOption(
                title = "[cyan]✦ 混沌枪膛 (强化 15s)[]",
                subtitle = "开火倾泻随机原版强力炮台弹幕，时长可叠加",
                type = ChoiceEntryType.CHAOS_GUN,
                quality = q,
                chaosSeconds = 15,
            )
            list += ChoiceOption(
                title = "[cyan]+60 MDC 补给[]",
                subtitle = "直接入账 60 MDC（仅计入当前，不计入累计）",
                type = ChoiceEntryType.MDC_DIRECT,
                quality = q,
                mdcAmount = 60,
            )
            if (list.size < 3) {
                list += ChoiceOption(
                    title = "[cyan]✦ 瞬态超频护盾 (即时增益)[]",
                    subtitle = "立即获得超频加速与最大生命护盾（无单位则折算补偿 MDC）",
                    type = ChoiceEntryType.OVERCLOCK_SHIELD,
                    quality = q,
                )
            }
        }
        LotteryQuality.EPIC -> {
            val usedIds = mutableSetOf<String>()
            repeat(3) {
                val u = unitPreviewOption(4, usedIds) ?: unitPreviewOption(4, emptySet())
                if (u != null) {
                    list += u
                    u.unitPreview?.unitId?.let { usedIds += it }
                }
            }
        }
        LotteryQuality.LEGENDARY -> {
            val u1 = unitPreviewOption(5, emptySet())
            if (u1 != null) list += u1
            val unownedLeg = if (MdtStorage.isPersistentAccountUid(uid)) {
                withContext(Dispatchers.IO) {
                    skillShop.unownedProtocolSkills(uid, "legendary").shuffled()
                }
            } else {
                emptyList()
            }
            var addedFreeTickets = false
            unownedLeg.take(2).forEach { p ->
                if (list.size < 3) {
                    list += ChoiceOption(
                        title = "[gold]★ 传说协议：${p.plainName}[]",
                        subtitle = "${p.description.take(26)} (永久解锁)",
                        type = ChoiceEntryType.PROTOCOL_SKILL,
                        quality = q,
                        protocol = p,
                    )
                }
            }
            if (list.size < 3 && !addedFreeTickets) {
                addedFreeTickets = true
                list += ChoiceOption(
                    title = "[gold]★ +$LEGENDARY_REWARD_TICKETS 次免费抽奖[]",
                    subtitle = "直接获赠 $LEGENDARY_REWARD_TICKETS 次免费抽奖（下次抽奖优先抵扣）",
                    type = ChoiceEntryType.FREE_TICKETS,
                    quality = q,
                    ticketAmount = LEGENDARY_REWARD_TICKETS,
                )
            }
            if (list.size < 3) {
                val excludeIds = u1?.unitPreview?.unitId?.let(::setOf) ?: emptySet()
                val u2 = unitPreviewOption(5, excludeIds)
                if (u2 != null) list += u2
            }
            if (list.size < 3) {
                list += ChoiceOption(
                    title = "[gold]★ +120 MDC 传说补给[]",
                    subtitle = "直接入账 120 MDC（仅计入当前，不计入累计）",
                    type = ChoiceEntryType.MDC_DIRECT,
                    quality = q,
                    mdcAmount = 120,
                )
            }
            if (list.size < 3) {
                list += ChoiceOption(
                    title = "[cyan]✦ 混沌枪膛 · 超载强化 (45s)[]",
                    subtitle = "开火倾泻 45 秒强力炮台弹幕，时长可叠加",
                    type = ChoiceEntryType.CHAOS_GUN,
                    quality = q,
                    chaosSeconds = 45,
                )
            }
        }
        LotteryQuality.TRANSCENDENT -> {
            val unownedTrans = if (MdtStorage.isPersistentAccountUid(uid)) {
                withContext(Dispatchers.IO) {
                    skillShop.unownedProtocolSkills(uid, "transcendent").shuffled()
                }
            } else {
                emptyList()
            }
            if (unownedTrans.isEmpty()) {
                // 全部 6 项超越协议均已拥有或为临时管理主体：跳过冗余三选一，直接折算免费抽奖次数
                return emptyList()
            }
            unownedTrans.take(3).forEach { p ->
                list += ChoiceOption(
                    title = "[red]✦ 超越协议：${p.plainName}[]",
                    subtitle = "${p.description.take(26)} (永久解锁)",
                    type = ChoiceEntryType.PROTOCOL_SKILL,
                    quality = q,
                    protocol = p,
                )
            }
            if (list.size < 3) {
                list += ChoiceOption(
                    title = "[red]✦ 超越赠礼 +$TRANSCENDENT_REWARD_TICKETS 次免费抽奖[]",
                    subtitle = "放弃本槽位，直接领取 $TRANSCENDENT_REWARD_TICKETS 次免费抽奖",
                    type = ChoiceEntryType.FREE_TICKETS,
                    quality = q,
                    ticketAmount = TRANSCENDENT_REWARD_TICKETS,
                )
            }
            if (list.size < 3) {
                val t5Bonus = unitPreviewOption(5, emptySet())
                if (t5Bonus != null) {
                    list += t5Bonus
                } else {
                    list += ChoiceOption(
                        title = "[red]✦ +260 MDC 超越资金补给[]",
                        subtitle = "直接入账 260 MDC（仅计入当前，不计入累计）",
                        type = ChoiceEntryType.MDC_DIRECT,
                        quality = q,
                        mdcAmount = 260,
                    )
                }
            }
        }
        LotteryQuality.COMMON -> Unit
    }
    return list.take(3)
}

private suspend fun resolveChoiceBox(
    player: Player,
    uid: String,
    roll: PlannedRoll,
    allowWorld: Boolean,
    roundEpoch: Long,
): ResolvedDraw {
    val options = buildChoiceOptionsForRoll(player, uid, roll, allowWorld)
    if (options.isEmpty()) {
        if (roll.reward.quality == LotteryQuality.EPIC) {
            return resolveUnitRewardOnGameThread(
                player, uid, roll, tier = 4, fallbackMdc = 0, fallbackTickets = 0, online = allowWorld
            )
        }
        return resolveProtocolSkillReward(
            uid = uid,
            roll = roll,
            tierCode = if (roll.reward.quality == LotteryQuality.TRANSCENDENT) "transcendent" else "legendary",
            fullOwnedTickets = if (roll.reward.quality == LotteryQuality.TRANSCENDENT) TRANSCENDENT_REWARD_TICKETS else LEGENDARY_REWARD_TICKETS,
        )
    }

    var selectedIdx: Int? = null
    if (isPlayerOnline(player) && lotteryRoundEpoch.get() == roundEpoch && mapRuleDisableReason() == null) {
        val q = roll.reward.quality
        var choiceMenuRef: MenuV4? = null
        try {
            MenuV4.openModal(
                player = player,
                title = "${q.label} · 战术三选一",
                timeout = CHOICE_TIMEOUT_SECONDS.seconds,
                layer = MenuV4Layer.MODAL,
            ) {
                choiceMenuRef = this
                activeLotteryMenus += this
                ui {
                    val choiceActions = options.indices.map { idx ->
                        action("lottery_choice_$idx") {
                            selectedIdx = idx
                            menu.close()
                        }
                    }
                    val pityTagText = when {
                        roll.isHardPity300 -> "[red]★ 300 抽超越大保底"
                        roll.isHardPity80 -> "[gold]★ 80 抽传说保底"
                        roll.isTenGuarantee -> "[#c084fc]◆ 十连保底"
                        else -> null
                    }

                    responsiveModal(
                        desktopWidth = MenuV4Theme.WIDTH_MODAL,
                        compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                        margin = 12f,
                    ) {
                        image("whiteui", height = 3f, scaling = Scaling.stretch, color = q.accentHex, cell = { growX(); height(3f) })
                        row()
                        table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padTop(4f); padBottom(8f) }) {
                            if (pityTagText != null) {
                                pillTag(
                                    text = pityTagText,
                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                    accentBarColor = q.accentHex,
                                    cell = { padBottom(4f) },
                                )
                                row()
                            }
                            label(
                                "${q.colorTag}${q.badge} 恭喜触发【${q.label}】三选一！[]",
                                align = "center",
                                wrap = true,
                                cell = { growX(); padBottom(3f) },
                            )
                            row()
                            label(
                                "[lightgray]请在 [gold]${CHOICE_TIMEOUT_SECONDS} 秒[lightgray] 内任选 1 项领取；超时或关闭将自动随机发放 1 项。",
                                align = "center",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                        row()
                        options.forEachIndexed { idx, opt ->
                            val (iconRegion, iconPlaceholder, iconColor) = when (opt.type) {
                                ChoiceEntryType.UNIT_PREVIEW -> Triple(
                                    MenuV4Theme.unitSprite(opt.unitPreview?.unitId ?: "dagger"),
                                    "star",
                                    null,
                                )
                                ChoiceEntryType.PROTOCOL_SKILL -> Triple("star", "star", opt.quality.accentHex)
                                ChoiceEntryType.CHAOS_GUN -> Triple("turret", "effect", MenuV4Theme.INFO)
                                ChoiceEntryType.OVERCLOCK_SHIELD -> Triple(MenuV4Theme.statusSprite("shielded"), "okSmall", null)
                                ChoiceEntryType.MDC_DIRECT -> Triple(MenuV4Theme.itemSprite("surge-alloy"), "starSmall", null)
                                ChoiceEntryType.FREE_TICKETS -> Triple("effect", "star", MenuV4Theme.ACCENT)
                            }
                            buttonTable(
                                style = MenuV4Theme.SURFACE_CARD,
                                margin = 0f,
                                action = choiceActions[idx],
                                cell = { growX(); padBottom(5f) },
                            ) {
                                image("whiteui", width = 4f, scaling = Scaling.stretch, color = opt.quality.accentHex, cell = { fillY() })
                                stack(cell = { size(36f); padLeft(8f); padRight(8f); align("center") }) {
                                    image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
                                    image(
                                        region = iconRegion,
                                        size = 24f,
                                        placeholder = iconPlaceholder,
                                        scaling = Scaling.fit,
                                        color = iconColor,
                                        cell = { align("center") },
                                    )
                                }
                                table(align = "left", cell = { growX(); pad(6f, 4f); padRight(8f); align("left") }) {
                                    label(opt.title, align = "left", wrap = true, cell = { growX() })
                                    row()
                                    label("[lightgray]${opt.subtitle}", align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                }
                            }
                            row()
                        }
                    }
                }
            }
        } finally {
            choiceMenuRef?.let { activeLotteryMenus.remove(it) }
        }
    }

    val timedOut = selectedIdx == null
    val chosenIdx = selectedIdx ?: Random.nextInt(options.size)
    val chosen = options[chosenIdx]

    // 清理未选中项的单位预览缓存
    options.forEachIndexed { idx, opt ->
        if (idx != chosenIdx) {
            opt.unitPreview?.token?.let { unitEngine.discardPreview(it) }
        }
    }

    val sameRound = lotteryRoundEpoch.get() == roundEpoch
    if (timedOut && isPlayerOnline(player)) {
        val reasonTag = if (sameRound) "三选一超时" else "换局自动结算"
        player.sendMessage("[yellow][$reasonTag] 已自动为你随机抽取：[white]${arc.util.Strings.stripColors(chosen.title)}[yellow]！")
    }

    val liveOnline = isPlayerOnline(player) && sameRound && mapRuleDisableReason() == null
    return when (chosen.type) {
        ChoiceEntryType.UNIT_PREVIEW -> {
            val preview = chosen.unitPreview!!
            val fallbackMdc = if (preview.tier <= 3) FALLBACK_MDC_T3 else 0
            val fallbackTickets = if (preview.tier >= 5) FALLBACK_TICKETS_T5 else 0
            val outcome = if (liveOnline) {
                runCatching { unitEngine.spawnPreviewedUnit(player, uid, preview.token) }
                    .onFailure { logger.warning("[Lottery] 投放三选一单位异常: ${it.message}") }
                    .getOrNull()
            } else {
                unitEngine.discardPreview(preview.token)
                null
            }
            buildUnitResolvedDraw(roll, preview.tier, fallbackMdc, fallbackTickets, liveOnline, outcome, chosenFromBox = true)
        }
        ChoiceEntryType.PROTOCOL_SKILL -> {
            val p = chosen.protocol!!
            val isTrans = roll.reward.quality == LotteryQuality.TRANSCENDENT
            resolveProtocolSkillReward(
                uid = uid,
                roll = roll,
                tierCode = if (isTrans) "transcendent" else "legendary",
                fullOwnedTickets = if (isTrans) TRANSCENDENT_REWARD_TICKETS else LEGENDARY_REWARD_TICKETS,
                specificProtocol = p,
                chosenFromBox = true,
            )
        }
        ChoiceEntryType.CHAOS_GUN -> resolveInstantBuffOnGameThread(
            player, roll, FALLBACK_MDC_CHAOS, liveOnline, chosenFromBox = true
        ) { unitEngine.applyChaosGun(player, chosen.chaosSeconds) }
        ChoiceEntryType.OVERCLOCK_SHIELD -> resolveInstantBuffOnGameThread(
            player, roll, FALLBACK_MDC_CHAOS, liveOnline, chosenFromBox = true
        ) { unitEngine.applyInstantOverclockShield(player) }
        ChoiceEntryType.MDC_DIRECT -> ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = "+${chosen.mdcAmount} MDC（三选一）",
            floatingTitle = "${roll.reward.quality.badge} +${chosen.mdcAmount} MDC",
            detail = "三选一自选资金补给 +${chosen.mdcAmount} MDC（仅计入当前，不计入累计）",
            joke = null,
            mdcGained = chosen.mdcAmount,
            ticketsGained = 0,
            isFallback = false,
            broadcastPrizeName = "${chosen.mdcAmount} MDC",
            chosenFromBox = true,
        )
        ChoiceEntryType.FREE_TICKETS -> ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = "+${chosen.ticketAmount} 次免费抽奖（三选一）",
            floatingTitle = "${roll.reward.quality.badge} +${chosen.ticketAmount} 次免费抽",
            detail = "三选一自选 +${chosen.ticketAmount} 次免费抽奖（下次抽奖优先抵扣）",
            joke = null,
            mdcGained = 0,
            ticketsGained = chosen.ticketAmount,
            isFallback = false,
            broadcastPrizeName = "${chosen.ticketAmount} 次免费抽奖",
            chosenFromBox = true,
        )
    }
}

// ---------------------------------------------------------------------------
// 五档电影级开奖演出（旋转召唤阵 + 变速十连 + 紫碎变金 + 金裂转红）
// ---------------------------------------------------------------------------

private fun playerAnchor(player: Player): Pair<Float, Float> {
    val unit = player.unit()
    if (unit != null && !unit.dead && unit.isValid) {
        return unit.x to unit.y
    }
    if (player.x != 0f || player.y != 0f) {
        return player.x to player.y
    }
    val core = player.team()?.core()
    if (core != null) {
        return core.x to core.y
    }
    return (Vars.world.unitWidth() / 2f) to (Vars.world.unitHeight() / 2f)
}

private fun staggeredLabelPos(cx: Float, cy: Float, index: Int, total: Int): Pair<Float, Float> {
    val maxX = (Vars.world.unitWidth() - 16f).coerceAtLeast(16f)
    val maxY = (Vars.world.unitHeight() - 16f).coerceAtLeast(16f)
    if (total <= 1) {
        return cx.coerceIn(16f, maxX) to (cy + 36f).coerceIn(16f, maxY)
    }
    val angle = (Math.PI * 2.0 * index.toDouble() / total.toDouble()) - (Math.PI / 2.0)
    val radius = if (index % 2 == 0) 50f else 82f
    val lx = (cx + cos(angle).toFloat() * radius).coerceIn(16f, maxX)
    val ly = (cy + sin(angle).toFloat() * radius).coerceIn(16f, maxY)
    return lx to ly
}

private fun flashVerticalPillar(x: Float, y: Float, color: Color, stroke: Float, durationMs: Long) {
    val lineId = unitEngine.allocMarkerId()
    val lightId = unitEngine.allocMarkerId()
    val topY = (y + 420f).coerceAtMost(Vars.world.unitHeight().toFloat() + 140f)
    unitEngine.createWorldLineMarker(lineId, x, topY, x, y, stroke, Color.white, color, Layer.effect, true)
    unitEngine.createWorldLightMarker(lightId, x, y, 18f, color.cpy().a(0.9f))
    launch(Dispatchers.game) {
        try {
            val steps = 6
            val stepMs = (durationMs / steps).coerceAtLeast(50L)
            for (i in 1..steps) {
                delay(stepMs)
                val fade = (1f - i.toFloat() / steps.toFloat()).coerceAtLeast(0.06f)
                Call.updateMarker(lineId, mindustry.logic.LMarkerControl.stroke, (stroke * fade).toDouble(), Double.NaN, Double.NaN)
            }
        } finally {
            unitEngine.removeWorldMarker(lineId)
            unitEngine.removeWorldMarker(lightId)
        }
    }
}

private fun playRevealFx(cx: Float, cy: Float, lx: Float, ly: Float, quality: LotteryQuality, floatingTag: String) {
    when (quality) {
        LotteryQuality.TRANSCENDENT -> {
            flashVerticalPillar(lx, ly, quality.fxColor, stroke = 12f, durationMs = 1_100L)
            Call.effect(Fx.impactReactorExplosion, lx, ly, 0f, quality.fxColor)
            Call.effect(Fx.scatheExplosion, lx, ly, 0f, quality.fxColor)
            Call.effect(Fx.scatheSlash, lx, ly, 45f, LotteryQuality.LEGENDARY.fxColor)
            Call.effect(Fx.dynamicSpikes, lx, ly, 98f, quality.fxColor)
            Call.effect(Fx.pointShockwave, cx, cy, 130f, quality.fxColor)
            Call.soundAt(Sounds.explosionArtilleryShockBig, lx, ly, 1.0f, 0.9f)
            Call.soundAt(Sounds.waveSpawn, cx, cy, 1.0f, 1.1f)
        }
        LotteryQuality.LEGENDARY -> {
            flashVerticalPillar(lx, ly, quality.fxColor, stroke = 9f, durationMs = 820L)
            Call.effect(Fx.scatheExplosion, lx, ly, 0f, quality.fxColor)
            Call.effect(Fx.scatheLight, lx, ly, 0f, quality.fxColor)
            Call.effect(Fx.dynamicSpikes, lx, ly, 78f, quality.fxColor)
            Call.effect(Fx.pointShockwave, cx, cy, 112f, quality.fxColor)
            Call.soundAt(Sounds.unitCreateBig, lx, ly, 1.0f, 1.0f)
            Call.soundAt(Sounds.waveSpawn, cx, cy, 0.9f, 1.25f)
        }
        LotteryQuality.EPIC -> {
            Call.effect(Fx.scatheLight, lx, ly, 0f, quality.fxColor)
            Call.effect(Fx.dynamicSpikes, lx, ly, 56f, quality.fxColor)
            Call.effect(Fx.forceShrink, lx, ly, 36f, quality.fxColor)
            Call.soundAt(Sounds.unitCreateBig, lx, ly, 0.8f, 1.15f)
        }
        LotteryQuality.RARE -> {
            val rayId = unitEngine.allocMarkerId()
            unitEngine.createWorldLineMarker(rayId, cx, cy, lx, ly, 2.4f, Color.white, quality.fxColor, Layer.effect, false)
            launch(Dispatchers.game) {
                delay(320L)
                unitEngine.removeWorldMarker(rayId)
            }
            Call.effect(Fx.dynamicSpikes, lx, ly, 34f, quality.fxColor)
            Call.effect(Fx.teleportActivate, lx, ly, 0f, quality.fxColor)
            Call.soundAt(Sounds.shootLancer, lx, ly, 0.7f, 1.25f)
        }
        LotteryQuality.COMMON -> {
            Call.effect(Fx.circleColorSpark, lx, ly, 0f, quality.fxColor)
            Call.soundAt(Sounds.uiButton, lx, ly, 0.65f, 1.15f)
        }
    }
    Call.label(floatingTag, 5.2f, lx, ly)
}

private fun broadcastHighTierPrize(playerName: String, draw: ResolvedDraw) {
    val pityTag = when {
        draw.roll.isHardPity300 -> "[red]（300抽大保底）"
        draw.roll.isHardPity80 -> "[yellow]（80抽保底）"
        else -> ""
    }
    if (draw.quality == LotteryQuality.TRANSCENDENT) {
        broadcast(
            "[red]✦✦ [超越降临] [white]{name}[red] 抽中了超越大奖$pityTag：[gold]{prize}[red]！！"
                .with("name" to playerName, "prize" to draw.broadcastPrizeName),
            quite = true
        )
    } else if (draw.quality == LotteryQuality.LEGENDARY) {
        broadcast(
            "[gold]★ [抽奖出金] [white]{name}[gold] 抽中了传说大奖$pityTag：[white]{prize}[gold]！"
                .with("name" to playerName, "prize" to draw.broadcastPrizeName),
            quite = true
        )
    }
}

// ---------------------------------------------------------------------------
// 全服共享 300 抽共振保底：3 波次 300~500 MDC 系统红包雨 + 全服烟花
// ---------------------------------------------------------------------------

private fun emitServerCelebrationFireworks(color: Color) {
    val online = Groups.player.toList().take(16)
    for (p in online) {
        val u = p.unit()?.takeIf { it.isValid && !it.dead }
        val fx = u?.x ?: p.x
        val fy = u?.y ?: p.y
        if (fx == 0f && fy == 0f) continue
        Call.effect(Fx.scatheExplosion, fx, fy + 24f, 0f, color)
        Call.effect(Fx.dynamicSpikes, fx, fy + 24f, 64f, LotteryQuality.LEGENDARY.fxColor)
        Call.soundAt(Sounds.waveSpawn, fx, fy, 0.65f, 1.25f)
    }
}

private fun launchGlobalRedPacketRain(round: Int, triggerName: String, mvpName: String, mvpDraws: Int) {
    launch(Dispatchers.game) {
        broadcast(
            """
                |[gold]========================================
                |[red]✦ [全服共享共振保底触发 · 第 $round 轮] ✦
                |[gold]感谢 [white]$triggerName[gold] 点燃最后一抽！本轮贡献王：[white]$mvpName[gold] ($mvpDraws 抽)
                |[cyan]系统将在接下来 40 秒内分 [white]3 波[cyan] 发放 [gold]300~500 MDC[cyan] 均匀手气红包，所有已登录玩家输入 [white]/grab <编号>[cyan] 即可领取！
                |[gold]========================================
            """.trimMargin().with(),
            quite = true
        )
        emitServerCelebrationFireworks(LotteryQuality.TRANSCENDENT.fxColor)

        val waves = listOf(
            Triple("第 1/3 波 · 共振启幕", LotteryQuality.RARE.fxColor, "全服第${round}轮共振第1波：感谢 $triggerName 引爆！"),
            Triple("第 2/3 波 · 欧气共振", LotteryQuality.LEGENDARY.fxColor, "全服第${round}轮共振第2波：致敬贡献王 $mvpName！"),
            Triple("第 3/3 波 · 终极狂欢", LotteryQuality.TRANSCENDENT.fxColor, "全服第${round}轮压轴大红包，手气更平均人人有份！"),
        )
        delay(2_000L)
        for ((idx, wave) in waves.withIndex()) {
            val (label, fxColor, msg) = wave
            val amount = Random.nextInt(300, 501)
            val authedOnline = Groups.player.count { isAccountAuthed(it) }
            val shares = authedOnline.coerceIn(5, 30)
            withContext(Dispatchers.IO) {
                runCatching {
                    trustPoint.createLotterySystemRedPacket(
                        totalAmount = amount,
                        totalShares = shares,
                        message = msg,
                        waveLabel = label,
                    )
                }.onFailure {
                    logger.warning("[Lottery] 发放全服共振红包波次 ${idx + 1} 失败: ${it.message}")
                }
            }
            emitServerCelebrationFireworks(fxColor)
            if (idx < waves.lastIndex) {
                delay(20_000L)
            }
        }
    }
}

private suspend fun handleGlobalResonanceUpdate(
    uid: String,
    playerName: String,
    baseDraws: Int,
    transcendentHits: Int,
) {
    val bonus = transcendentHits * effectiveGlobalTranscendentBonus()
    val totalDelta = baseDraws + bonus
    if (totalDelta <= 0) return

    if (bonus > 0) {
        broadcast(
            "[red]✦ [全服共振暴击] [white]{name}[red] 抽中超越大奖，为全服共享保底池额外充能 [gold]+{bonus} 抽[red]！"
                .with("name" to playerName, "bonus" to bonus),
            quite = true
        )
    }

    val res = runCatching { advanceGlobalResonance(uid, playerName, totalDelta) }
        .onFailure { logger.warning("[Lottery] 更新全服共享保底失败: ${it.message}") }
        .getOrNull() ?: return

    val limit = effectiveGlobalResonanceLimit()
    if (res.triggeredCount > 0) {
        repeat(res.triggeredCount.coerceAtMost(3)) { idx ->
            val roundNum = res.newRound - res.triggeredCount + 1 + idx
            launchGlobalRedPacketRain(roundNum, playerName, res.mvpName, res.mvpDraws)
        }
    } else {
        val mark80 = (limit * 0.80).toInt()
        val mark95 = (limit * 0.95).toInt()
        if (res.prevCount < mark95 && res.newCount >= mark95) {
            broadcast(
                "[gold]★ [全服共振] 共享保底池已达 [white]${res.newCount}/$limit[gold]！再抽 [red]${limit - res.newCount} 发[gold] 即触发 3 波 300~500 MDC 全服红包雨！".with(),
                quite = true
            )
        } else if (res.prevCount < mark80 && res.newCount >= mark80) {
            broadcast(
                "[gold]★ [全服共振] 共享保底池已充能至 [white]${res.newCount}/$limit[gold]（满 $limit 抽全服发 3 波 MDC 红包）！".with(),
                quite = true
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 核心抽奖主流程（付费单抽 / 十连 / 每日免费削弱抽）
// ---------------------------------------------------------------------------

private suspend fun performDraw(player: Player, count: Int, isFreeDraw: Boolean = false) {
    checkLotteryAccess(player)?.let { err ->
        player.sendMessage(err)
        return
    }
    val identity = resolveLotteryIdentity(player)
    if (identity == null) {
        player.sendMessage("[yellow]未登录游客无法参与抽奖，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册账号。")
        return
    }
    if (!identity.isStaffTemp && !with(riskAgreement) { ensureRiskAgreementAccepted(player, "抽奖大厅") }) {
        return
    }
    val drawEpoch = lotteryRoundEpoch.get()
    val uid = identity.subjectUid
    val actualCount = if (isFreeDraw) 1 else count
    if (!drawingPlayers.add(uid)) {
        player.sendMessage("[yellow]你当前正在抽奖中，请稍候本轮开奖完成。")
        return
    }

    var committedDebit: DrawDebitOutcome.Committed? = null
    var anyRewardCommitted = false
    val playerName = player.plainName()
    try {
        val today = todayDateKey()
        val outcome = prepareAndDebitDrawAtomically(
            uid = uid,
            playerName = playerName,
            actualCount = actualCount,
            isFreeDraw = isFreeDraw,
            today = today,
        )
        when (outcome) {
            is DrawDebitOutcome.AlreadyFreeDrawn -> {
                player.sendMessage("[yellow]你今天的每日免费抽已经使用过了，请明天 00:00 后再来！")
                return
            }
            is DrawDebitOutcome.InsufficientMdc -> {
                val ticketNote = if (outcome.ticketsUsedIfEnough > 0) "（已抵扣 ${outcome.ticketsUsedIfEnough} 次免费抽）" else ""
                player.sendMessage(
                    "[red]MDC 余额不足：本次仍需 [white]${outcome.needed} MDC[red]$ticketNote，当前余额 [white]${outcome.currentBalance} MDC[red]。"
                )
                return
            }
            is DrawDebitOutcome.Committed -> {
                committedDebit = outcome
            }
        }
        val debited = committedDebit!!
        if (debited.mdcCost > 0) {
            with(trustPoint) {
                onMailMdcSpent(uid, debited.mdcCost, debited.balanceAfterDebit, "Lottery:draw")
            }
        }
        val planned = debited.planned
        val newPity80 = debited.newPity80
        val newPity300 = debited.newPity300
        val mailTicketsUsed = debited.mailTicketsUsed
        val permTicketsUsed = debited.permTicketsUsed
        val ticketsUsed = mailTicketsUsed + permTicketsUsed
        val cost = debited.mdcCost

        if (isFreeDraw) {
            broadcast(
                "[green][每日免费抽] [white]{name}[green] 开启了今日免费幸运一抽！"
                    .with("name" to playerName),
                quite = true
            )
        } else {
            val modeLabel = if (actualCount >= 10) "十连抽" else "单抽"
            val ticketPart = when {
                mailTicketsUsed > 0 && permTicketsUsed > 0 -> "${mailTicketsUsed}邮件券+${permTicketsUsed}永久券"
                mailTicketsUsed > 0 -> "${mailTicketsUsed}张邮件券"
                permTicketsUsed > 0 -> "${permTicketsUsed}次永久免费抽"
                else -> ""
            }
            val spendLabel = when {
                ticketPart.isNotEmpty() && cost > 0 -> "$ticketPart + $cost MDC"
                ticketPart.isNotEmpty() -> ticketPart
                else -> "$cost MDC"
            }
            broadcast(
                "[gold][抽奖] [white]{name}[gold] 消耗 [white]{spend}[gold] 开启了{mode}！"
                    .with("name" to playerName, "spend" to spendLabel, "mode" to modeLabel),
                quite = true
            )
        }

        val bestPlannedQuality = planned.maxOf { it.reward.quality }
        val skipAnim = loadSkipAnimPref(uid)
        val usedJokes = mutableSetOf<Int>()
        val resolvedList = ArrayList<ResolvedDraw>(planned.size)
        val pendingChoiceRolls = ArrayList<PlannedRoll>()
        var totalMdc = 0
        var totalTicketsGained = 0

        if (skipAnim) {
            val online = isPlayerOnline(player)
            val allowWorld = online && lotteryRoundEpoch.get() == drawEpoch && mapRuleDisableReason() == null
            val (ax, ay) = playerAnchor(player)
            for (roll in planned) {
                if (roll.triggerChoiceBox) {
                    pendingChoiceRolls += roll
                } else {
                    anyRewardCommitted = true
                    val res = executeSingleRoll(player, uid, roll, usedJokes, allowWorld)
                    resolvedList += res
                    totalMdc += res.mdcGained
                    totalTicketsGained += res.ticketsGained
                    if (res.quality.rank >= LotteryQuality.LEGENDARY.rank) {
                        broadcastHighTierPrize(playerName, res)
                    }
                }
            }
            if (totalMdc > 0) {
                rewardMdc(uid, totalMdc, "Lottery:reward")
            }
            if (totalTicketsGained > 0) {
                addFreeTickets(uid, playerName, totalTicketsGained)
            }
            if (allowWorld) {
                Call.effect(Fx.dynamicSpikes, ax, ay, if (bestPlannedQuality.rank >= LotteryQuality.LEGENDARY.rank) 90f else 56f, bestPlannedQuality.fxColor)
                if (bestPlannedQuality == LotteryQuality.TRANSCENDENT) {
                    flashVerticalPillar(ax, ay, bestPlannedQuality.fxColor, 11f, 900L)
                    Call.soundAt(Sounds.explosionArtilleryShockBig, ax, ay, 1.0f, 0.9f)
                } else if (bestPlannedQuality == LotteryQuality.LEGENDARY) {
                    flashVerticalPillar(ax, ay, bestPlannedQuality.fxColor, 8.5f, 750L)
                    Call.soundAt(Sounds.waveSpawn, ax, ay, 1.0f, 1.15f)
                } else {
                    Call.soundAt(Sounds.unitCreateBig, ax, ay, 0.8f, 1.1f)
                }
            }
        } else {
            // 完整五档变速开奖演出：旋转召唤阵 + 轨道星点 + 紫碎变金 / 金裂转红
            val onlineStart = isPlayerOnline(player) && lotteryRoundEpoch.get() == drawEpoch && mapRuleDisableReason() == null
            val ritualMarkers = mutableListOf<Int>()
            val starMarkers = mutableListOf<Int>()
            var summonRingId = -1
            var summonTexId = -1
            var summonLightId = -1

            try {
                if (onlineStart) {
                    unitEngine.ensureAuraTexturesStreamed(player)
                    val (ax, ay) = playerAnchor(player)
                    val initColor = if (bestPlannedQuality.rank >= LotteryQuality.LEGENDARY.rank) {
                        LotteryQuality.EPIC.fxColor
                    } else {
                        bestPlannedQuality.fxColor
                    }
                    summonRingId = unitEngine.allocMarkerId()
                    unitEngine.createWorldShapeMarker(summonRingId, ax, ay, 66f, 8, 2.4f, initColor, Layer.effect - 0.8f)
                    ritualMarkers += summonRingId

                    if (unitEngine.hasAuraTexture("summon")) {
                        summonTexId = unitEngine.allocMarkerId()
                        unitEngine.createWorldTextureMarker(
                            summonTexId,
                            unitEngine.auraTextureRegionName("summon"),
                            ax, ay, 148f, initColor.cpy().a(0.85f), Layer.bullet + 1f
                        )
                        ritualMarkers += summonTexId
                    }

                    summonLightId = unitEngine.allocMarkerId()
                    unitEngine.createWorldLightMarker(summonLightId, ax, ay, 18f, initColor.cpy().a(0.8f))
                    ritualMarkers += summonLightId

                    if (planned.size > 1) {
                        for (i in planned.indices) {
                            val (sx, sy) = staggeredLabelPos(ax, ay, i, planned.size)
                            val sid = unitEngine.allocMarkerId()
                            unitEngine.createWorldShapeMarker(sid, sx, sy, 6f, 4, 1.8f, Color.valueOf("667080"), Layer.effect - 0.5f, fill = true)
                            starMarkers += sid
                            ritualMarkers += sid
                        }
                    }

                    Call.effect(Fx.teleport, ax, ay, 0f, initColor)
                    Call.soundAt(Sounds.chargeLancer, ax, ay, 0.9f, 1.0f)

                    when (bestPlannedQuality) {
                        LotteryQuality.TRANSCENDENT -> {
                            delay(360L)
                            // 第一段反转：紫碎变金
                            Call.effect(Fx.forceShrink, ax, ay, 72f, LotteryQuality.EPIC.fxColor)
                            unitEngine.updateWorldMarkerColor(summonRingId, LotteryQuality.LEGENDARY.fxColor)
                            unitEngine.updateWorldMarkerColor(summonTexId, LotteryQuality.LEGENDARY.fxColor.cpy().a(0.9f))
                            unitEngine.updateWorldMarkerColor(summonLightId, LotteryQuality.LEGENDARY.fxColor.cpy().a(0.85f))
                            unitEngine.rotateWorldMarker(summonRingId, 45f)
                            unitEngine.rotateWorldMarker(summonTexId, -30f)
                            Call.effect(Fx.dynamicSpikes, ax, ay, 74f, LotteryQuality.LEGENDARY.fxColor)
                            Call.soundAt(Sounds.chargeCorvus, ax, ay, 1.0f, 1.05f)
                            delay(480L)
                            // 第二段反转：金裂转红（超越天启！）
                            Call.effect(Fx.forceShrink, ax, ay, 92f, LotteryQuality.LEGENDARY.fxColor)
                            delay(240L)
                            unitEngine.updateWorldMarkerColor(summonRingId, LotteryQuality.TRANSCENDENT.fxColor)
                            unitEngine.updateWorldMarkerColor(summonTexId, LotteryQuality.TRANSCENDENT.fxColor.cpy().a(0.95f))
                            unitEngine.updateWorldMarkerColor(summonLightId, LotteryQuality.TRANSCENDENT.fxColor.cpy().a(0.95f))
                            unitEngine.rotateWorldMarker(summonRingId, 90f)
                            unitEngine.rotateWorldMarker(summonTexId, 60f)
                            flashVerticalPillar(ax, ay, LotteryQuality.TRANSCENDENT.fxColor, 13f, 950L)
                            Call.effect(Fx.impactReactorExplosion, ax, ay, 0f, LotteryQuality.TRANSCENDENT.fxColor)
                            Call.effect(Fx.scatheExplosion, ax, ay, 0f, LotteryQuality.TRANSCENDENT.fxColor)
                            Call.soundAt(Sounds.explosionArtilleryShockBig, ax, ay, 1.0f, 0.9f)
                            Call.soundAt(Sounds.waveSpawn, ax, ay, 1.0f, 1.15f)
                            delay(620L)
                        }
                        LotteryQuality.LEGENDARY -> {
                            delay(360L)
                            // 紫碎变金
                            Call.effect(Fx.forceShrink, ax, ay, 72f, LotteryQuality.EPIC.fxColor)
                            delay(240L)
                            unitEngine.updateWorldMarkerColor(summonRingId, LotteryQuality.LEGENDARY.fxColor)
                            unitEngine.updateWorldMarkerColor(summonTexId, LotteryQuality.LEGENDARY.fxColor.cpy().a(0.9f))
                            unitEngine.updateWorldMarkerColor(summonLightId, LotteryQuality.LEGENDARY.fxColor.cpy().a(0.9f))
                            unitEngine.rotateWorldMarker(summonRingId, 45f)
                            unitEngine.rotateWorldMarker(summonTexId, -45f)
                            flashVerticalPillar(ax, ay, LotteryQuality.LEGENDARY.fxColor, 10f, 820L)
                            Call.effect(Fx.scatheExplosion, ax, ay, 0f, LotteryQuality.LEGENDARY.fxColor)
                            Call.effect(Fx.dynamicSpikes, ax, ay, 82f, LotteryQuality.LEGENDARY.fxColor)
                            Call.soundAt(Sounds.waveSpawn, ax, ay, 1.0f, 1.15f)
                            delay(540L)
                        }
                        else -> {
                            Call.effect(Fx.pointShockwave, ax, ay, 66f, initColor)
                            delay(300L)
                        }
                    }
                }

                for (roll in planned) {
                    val online = isPlayerOnline(player)
                    val sameRound = lotteryRoundEpoch.get() == drawEpoch
                    val allowWorld = online && sameRound && mapRuleDisableReason() == null
                    val q = roll.reward.quality
                    val floatLabel: String
                    if (roll.triggerChoiceBox) {
                        pendingChoiceRolls += roll
                        val pityNote = when {
                            roll.isHardPity300 -> " [red](300抽保底)"
                            roll.isHardPity80 -> " [yellow](保底)"
                            roll.isTenGuarantee -> " [purple](十连)"
                            else -> ""
                        }
                        floatLabel = "${q.colorTag}${q.badge} 触发${q.label}三选一!$pityNote[]"
                    } else {
                        anyRewardCommitted = true
                        val res = executeSingleRoll(player, uid, roll, usedJokes, allowWorld)
                        resolvedList += res
                        if (res.mdcGained > 0) {
                            totalMdc += res.mdcGained
                            rewardMdc(uid, res.mdcGained, "Lottery:reward")
                        }
                        if (res.ticketsGained > 0) {
                            totalTicketsGained += res.ticketsGained
                            addFreeTickets(uid, playerName, res.ticketsGained)
                        }
                        if (res.quality.rank >= LotteryQuality.LEGENDARY.rank) {
                            broadcastHighTierPrize(playerName, res)
                        }
                        floatLabel = buildString {
                            append(q.colorTag)
                            append(q.badge)
                            append(' ')
                            append(res.floatingTitle)
                            if (roll.isHardPity300) append(" [red](300保底)")
                            else if (roll.isHardPity80) append(" [yellow](保底)")
                            else if (roll.isTenGuarantee) append(" [purple](十连)")
                            append("[]")
                        }
                    }

                    if (allowWorld) {
                        val (cx, cy) = playerAnchor(player)
                        val (lx, ly) = staggeredLabelPos(cx, cy, roll.index, planned.size)
                        if (summonRingId >= 0) {
                            unitEngine.rotateWorldMarker(summonRingId, ((roll.index + 1) * 32f) % 360f)
                            unitEngine.rotateWorldMarker(summonTexId, (-(roll.index + 1) * 24f + 360f) % 360f)
                        }
                        if (roll.index < starMarkers.size) {
                            val sid = starMarkers[roll.index]
                            unitEngine.updateWorldMarkerColor(sid, q.fxColor)
                            unitEngine.updateWorldMarkerRadius(sid, if (q.rank >= LotteryQuality.EPIC.rank) 10f else 7.5f)
                        }
                        playRevealFx(cx, cy, lx, ly, q, floatLabel)

                        val stepDelay = when (q) {
                            LotteryQuality.TRANSCENDENT -> 3_600L
                            LotteryQuality.LEGENDARY -> 2_600L
                            LotteryQuality.EPIC -> 1_550L
                            LotteryQuality.RARE -> 880L
                            LotteryQuality.COMMON -> 450L
                        }
                        if (planned.size > 1) {
                            if (roll.index < planned.lastIndex || q.rank >= LotteryQuality.LEGENDARY.rank) {
                                delay(stepDelay)
                            }
                        } else {
                            delay((stepDelay * 0.55).toLong().coerceIn(380L, 1_400L))
                        }
                    }
                }
            } finally {
                ritualMarkers.forEach { unitEngine.removeWorldMarker(it) }
            }
        }

        // 统一按品质降序弹出所有待抉择的 3 选 1 弹窗（不打断十连演出）
        if (pendingChoiceRolls.isNotEmpty()) {
            val orderedChoices = pendingChoiceRolls.sortedWith(
                compareByDescending<PlannedRoll> { it.reward.quality.rank }.thenBy { it.index }
            )
            for (choiceRoll in orderedChoices) {
                anyRewardCommitted = true
                val allowWorld = isPlayerOnline(player) && lotteryRoundEpoch.get() == drawEpoch && mapRuleDisableReason() == null
                val chosenRes = resolveChoiceBox(player, uid, choiceRoll, allowWorld, drawEpoch)
                resolvedList += chosenRes
                if (chosenRes.mdcGained > 0) {
                    totalMdc += chosenRes.mdcGained
                    rewardMdc(uid, chosenRes.mdcGained, "Lottery:reward")
                }
                if (chosenRes.ticketsGained > 0) {
                    totalTicketsGained += chosenRes.ticketsGained
                    addFreeTickets(uid, playerName, chosenRes.ticketsGained)
                }
                if (chosenRes.quality.rank >= LotteryQuality.LEGENDARY.rank) {
                    broadcastHighTierPrize(playerName, chosenRes)
                }
            }
        }

        // 仅实际花费 MDC 的付费抽计入全服 300 抽共享保底池（每日免费抽与免费抽奖次数均不计入）
        val paidDrawsCount = if (isFreeDraw) 0 else (actualCount - ticketsUsed).coerceAtLeast(0)
        if (paidDrawsCount > 0) {
            val transcendentHits = resolvedList.count { it.quality == LotteryQuality.TRANSCENDENT }
            handleGlobalResonanceUpdate(uid, playerName, paidDrawsCount, transcendentHits)
        }

        val bestResolvedRank = resolvedList.maxOfOrNull { it.quality.rank } ?: 0
        launch { LotteryDrawnEvent(uid, actualCount, bestResolvedRank).emitAsync() }

        val (balanceAfter, freeTicketsAfter, mailTicketsAfter) = withContext(Dispatchers.IO) {
            MdtStorage.inTransaction {
                Triple(
                    MdtStorage.getMailMdcCountInTx(uid),
                    loadPlayerStateInTx(uid).freeTickets,
                    MdtStorage.getMailTicketSummaryInTx(uid).availableCount,
                )
            }
        }
        val combinedTicketsAfter = mailTicketsAfter + freeTicketsAfter
        val globalSnap = loadGlobalResonance()
        val canShowResultModal = isPlayerOnline(player) && lotteryRoundEpoch.get() == drawEpoch && mapRuleDisableReason() == null
        if (canShowResultModal) {
            delay(260L)
        }
        if (isPlayerOnline(player) && lotteryRoundEpoch.get() == drawEpoch && mapRuleDisableReason() == null) {
            openResultMenu(
                player,
                DrawBatchSummary(
                    actorUid = uid,
                    count = actualCount,
                    cost = cost,
                    ticketsUsed = ticketsUsed,
                    mailTicketsUsed = mailTicketsUsed,
                    permTicketsUsed = permTicketsUsed,
                    isFreeDraw = isFreeDraw,
                    totalMdcGained = totalMdc,
                    totalTicketsGained = totalTicketsGained,
                    newPity80 = newPity80,
                    newPity300 = newPity300,
                    balanceAfter = balanceAfter,
                    freeTicketsAfter = combinedTicketsAfter,
                    globalSnapshot = globalSnap,
                    results = resolvedList,
                ),
                drawEpoch,
            )
        } else if (isPlayerOnline(player)) {
            player.sendMessage(
                "[yellow][抽奖已结算] 因地图切换或规则变化未弹出结果窗；本次共 $actualCount 抽" +
                    (if (totalMdc > 0) "，+$totalMdc MDC" else "") +
                    (if (totalTicketsGained > 0) "，+$totalTicketsGained 免费抽" else "") +
                    "（新解锁的协议技能与保底均已自动保存）。"
            )
        }
    } catch (t: Throwable) {
        val toRollback = committedDebit
        if (toRollback != null && !anyRewardCommitted) {
            rollbackCommittedDrawDebit(uid, playerName, toRollback, reason = "draw_exception_rollback")
            if (isPlayerOnline(player)) {
                player.sendMessage("[yellow][抽奖异常] 本轮开奖未结算，已消耗的抽奖券与 MDC 已自动原路退回。")
            }
        }
        if (t is CancellationException) throw t
        logger.warning("[Lottery] 抽奖执行异常 uid=$uid rolledBack=${toRollback != null && !anyRewardCommitted}: ${t.message}")
    } finally {
        drawingPlayers.remove(uid)
    }
}

// ---------------------------------------------------------------------------
// MenuV4 界面（大厅 / 5 页签图鉴 / 结算页）
// ---------------------------------------------------------------------------

private fun qualityPillBg(q: LotteryQuality): String = when (q) {
    LotteryQuality.TRANSCENDENT -> MenuV4Theme.SURFACE_ALERT_BG
    LotteryQuality.LEGENDARY -> MenuV4Theme.PILL_ACCENT_BG
    LotteryQuality.EPIC -> MenuV4Theme.PILL_EPIC_BG
    LotteryQuality.RARE -> MenuV4Theme.PILL_INFO_BG
    LotteryQuality.COMMON -> MenuV4Theme.PILL_MUTED_BG
}

private suspend fun openLotteryLobby(player: Player) {
    checkLotteryAccess(player)?.let { err ->
        player.sendMessage(err)
        return
    }
    val identity = resolveLotteryIdentity(player) ?: run {
        player.sendMessage("[yellow]未登录游客无法参与抽奖，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册账号。")
        return
    }
    if (!identity.isStaffTemp && !with(riskAgreement) { ensureRiskAgreementAccepted(player, "抽奖大厅") }) {
        return
    }
    val uid = identity.subjectUid
    val lobbyEpoch = lotteryRoundEpoch.get()
    var lobbyMenuRef: MenuV4? = null
    try {
        MenuV4.open(
            player = player,
            title = "抽奖大厅",
            fillScreen = true,
            timeout = MENU_TIMEOUT_SECONDS.seconds,
            layer = MenuV4Layer.MAIN,
        ) {
            lobbyMenuRef = this
            activeLotteryMenus += this
            val balance = readMdcBalance(uid)
            val pState = loadPlayerState(uid)
            val mailTicketSummary = readMailTicketSummary(uid)
            val globalSnap = loadGlobalResonance()
            val bannerReady = ensureBannerStreamed(player)
            unitEngine.ensureAuraTexturesStreamed(player)

            val limit80 = effectivePityLimit80()
            val limit300 = effectivePityLimit300()
            val globalLimit = effectiveGlobalResonanceLimit()
            val sCost = effectiveSingleCost()
            val tCost = effectiveTenCost()
            val skipAnim = loadSkipAnimPref(uid)
            val globalUnits = unitEngine.activeScriptUnitCount()
            val globalUnitLimit = unitEngine.activeScriptUnitLimit()
            val myUnits = unitEngine.playerScriptUnitCount(uid)
            val myUnitLimit = unitEngine.playerScriptUnitLimit()
            val freeAvailable = pState.lastFreeDrawDate != todayDateKey()
            val mailTickets = mailTicketSummary.availableCount
            val permTickets = pState.freeTickets
            val freeTickets = mailTickets + permTickets
            val earliestMailExp = mailTicketSummary.earliestExpiresAt

            ui {
                suspend fun triggerPaidDraw(drawCount: Int) {
                    val accessErr = if (lotteryRoundEpoch.get() != lobbyEpoch) {
                        "[yellow]对局已切换，请重新打开抽奖大厅。"
                    } else {
                        checkLotteryAccess(player)
                    }
                    if (accessErr != null) {
                        menu.close()
                        player.sendMessage(accessErr)
                        return
                    }
                    val (curBalance, curPermTickets, curMailTickets) = withContext(Dispatchers.IO) {
                        MdtStorage.inTransaction {
                            Triple(
                                MdtStorage.getMailMdcCountInTx(uid),
                                loadPlayerStateInTx(uid).freeTickets,
                                MdtStorage.getMailTicketSummaryInTx(uid).availableCount,
                            )
                        }
                    }
                    val curTotalTickets = curMailTickets + curPermTickets
                    val needCost = requiredPaidCost(curTotalTickets, drawCount)
                    if (curBalance < needCost) {
                        val used = curTotalTickets.coerceAtMost(drawCount).coerceAtLeast(0)
                        val note = if (used > 0) "（已抵扣 $used 张免费券）" else ""
                        MenuV4Toast.info(
                            player,
                            "[red]MDC 余额不足：还需 $needCost MDC$note，当前余额 $curBalance MDC。",
                            3f,
                        )
                        return
                    }
                    menu.close()
                    launch(Dispatchers.game) { performDraw(player, drawCount, isFreeDraw = false) }
                }

                val singleDrawAct = action("lottery_single") { triggerPaidDraw(1) }
                val tenDrawAct = action("lottery_ten") { triggerPaidDraw(10) }
                val freeDrawAct = action("lottery_daily_free") {
                    val accessErr = if (lotteryRoundEpoch.get() != lobbyEpoch) {
                        "[yellow]对局已切换，请重新打开抽奖大厅。"
                    } else {
                        checkLotteryAccess(player)
                    }
                    if (accessErr != null) {
                        menu.close()
                        player.sendMessage(accessErr)
                        return@action
                    }
                    if (freeAvailable) {
                        menu.close()
                        launch(Dispatchers.game) { performDraw(player, 1, isFreeDraw = true) }
                    } else {
                        MenuV4Toast.info(player, "[yellow]今日免费抽已使用，明天 00:00 自动刷新。", 3f)
                    }
                }
                val toggleSkipAct = action("lottery_toggle_skip") {
                    saveSkipAnimPref(uid, !skipAnim)
                    menu.refresh()
                }
                val guideAct = action("lottery_guide") {
                    menu.close()
                    launch(Dispatchers.game) { openLotteryGuide(player) }
                }
                val shopAct = action("lottery_shop") {
                    MenuNav.push(player, "返回抽奖大厅") {
                        launch(Dispatchers.game) { openLotteryLobby(player) }
                    }
                    menu.close()
                    launch(Dispatchers.game) { RootCommands.handleInput("/skillshop protocol", player, "/") }
                }
                val refreshAct = action("lottery_refresh") {
                    if (lotteryRoundEpoch.get() != lobbyEpoch) {
                        menu.close()
                        player.sendMessage("[yellow]对局已切换，请重新打开抽奖大厅。")
                    } else {
                        menu.refresh()
                    }
                }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                breadcrumbBar(
                    currentTitle = "抽奖大厅",
                    rightContent = {
                        iconTextButton(
                            text = "图鉴",
                            icon = "book",
                            iconSize = 18f,
                            iconGap = 5f,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = guideAct,
                            cell = { height(36f); padRight(4f) },
                        )
                        imageButton(
                            icon = "refresh",
                            style = "clearNonei",
                            iconSize = 20f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            action = refreshAct,
                            cell = { size(36f) },
                        )
                    },
                    cell = { growX(); padBottom(4f) },
                )
            }
            row()

            pane(
                style = "smallPane",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
            ) {
                responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                    val isDesktop = colWidth >= 600f
                    val barW = if (isDesktop) 340f else 260f

                    // Hero 展示区：顶部 3f 金条 + 置顶横幅 + 3 KPI + 双保底与全服共振进度条
                    image("whiteui", height = 3f, scaling = Scaling.stretch, color = MenuV4Theme.ACCENT, cell = { growX(); height(3f) })
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 8f, cell = { growX() }) {
                        if (bannerReady) {
                            val bannerW = if (isDesktop) 560f else 396f
                            val bannerH = if (isDesktop) 112f else 79f
                            image(
                                region = MenuV4Textures.netRegion(BANNER_TEXTURE_NAME),
                                width = bannerW,
                                height = bannerH,
                                placeholder = "nomap",
                                scaling = Scaling.fit,
                                cell = { align("center"); padBottom(6f) },
                            )
                            row()
                        }

                        table(cell = { growX(); padBottom(6f) }) {
                            defaults { uniformX(); growX(); pad(2f) }
                            kpiTile(
                                caption = "当前 MDC",
                                valueMarkup = if (freeTickets > 0) {
                                    "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "$balance")} [green]+${freeTickets}券[]"
                                } else {
                                    MenuV4Theme.tint(MenuV4Theme.ACCENT, "$balance")
                                },
                                accentColor = MenuV4Theme.ACCENT,
                                icon = MenuV4Theme.itemSprite("surge-alloy"),
                                iconPlaceholder = "starSmall",
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "本轮贡献",
                                valueMarkup = "${MenuV4Theme.tint(MenuV4Theme.INFO, "${pState.roundDraws}")}[gray] 抽[]",
                                accentColor = MenuV4Theme.INFO,
                                icon = "star",
                                iconColor = MenuV4Theme.INFO,
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "全服共振",
                                valueMarkup = "${MenuV4Theme.tint(MenuV4Theme.DANGER, "${globalSnap.count}")}[gray]/$globalLimit[]",
                                accentColor = MenuV4Theme.DANGER,
                                icon = "effect",
                                iconColor = MenuV4Theme.DANGER,
                                margin = 4f,
                            )
                        }
                        row()

                        val labelW = if (isDesktop) 128f else 104f
                        table(cell = { growX() }) {
                            table(cell = { growX(); padBottom(4f) }) {
                                label("[gold]传说保底[]", align = "left", cell = { width(labelW); align("left"); padRight(6f) })
                                progressBar(
                                    ratio = pState.pity80.toFloat() / limit80.toFloat(),
                                    text = "${pState.pity80} / $limit80",
                                    barWidth = barW,
                                    height = 24f,
                                    barColor = MenuV4Theme.ACCENT,
                                )
                            }
                            row()
                            table(cell = { growX(); padBottom(4f) }) {
                                label("[#ff4d5a]超越大保底[]", align = "left", cell = { width(labelW); align("left"); padRight(6f) })
                                progressBar(
                                    ratio = pState.pity300.toFloat() / limit300.toFloat(),
                                    text = "${pState.pity300} / $limit300",
                                    barWidth = barW,
                                    height = 24f,
                                    barColor = "#ff4d5a",
                                )
                            }
                            row()
                            table(cell = { growX() }) {
                                label("[#e55454]全服共享池[]", align = "left", cell = { width(labelW); align("left"); padRight(6f) })
                                progressBar(
                                    ratio = globalSnap.count.toFloat() / globalLimit.toFloat(),
                                    text = if (isDesktop) {
                                        "${globalSnap.count} / $globalLimit (满发3波红包)"
                                    } else {
                                        "${globalSnap.count} / $globalLimit"
                                    },
                                    barWidth = barW,
                                    height = 24f,
                                    barColor = MenuV4Theme.DANGER,
                                )
                            }
                        }
                        row()

                        label(
                            text = if (isDesktop) {
                                "[#ff4d5a]✦超越0.8%(必3选1)[]  [gold]★传说3%[]  [#c084fc]◆史诗9.2%[]  [cyan]●稀有32%[]  [lightgray]·  特化单位 $globalUnits/$globalUnitLimit (我 $myUnits/$myUnitLimit)"
                            } else {
                                "[#ff4d5a]✦0.8%[] [gold]★3%[] [#c084fc]◆9.2%[] [cyan]●32%[] [lightgray]· 单位 $globalUnits/$globalUnitLimit (我 $myUnits/$myUnitLimit)"
                            },
                            align = "center",
                            wrap = true,
                            cell = { growX(); padTop(6f) },
                        )
                        if (globalSnap.lastTriggerInfo.isNotBlank()) {
                            row()
                            label(
                                text = "[lightgray]上轮全服共振：${globalSnap.lastTriggerInfo}",
                                align = "center",
                                wrap = true,
                                cell = { growX(); padTop(3f) },
                            )
                        }
                    }
                    row()

                    // 主推抽奖入口（均匀 2 列）
                    val supplyHint = when {
                        mailTickets > 0 && earliestMailExp != null -> {
                            val expStr = MAIL_TICKET_EXP_FMT.format(earliestMailExp)
                            if (isDesktop) "优先核销 邮件${mailTickets}张(最早${expStr}) + 永久${permTickets}张"
                            else "优先用券 共${freeTickets}张(${expStr}前失效)"
                        }
                        mailTickets > 0 -> {
                            if (permTickets > 0) "优先核销 邮件${mailTickets}张 + 永久${permTickets}张"
                            else "优先核销邮件免费券 ($mailTickets 张)"
                        }
                        freeTickets > 0 -> "优先抵扣免费抽奖券 ($freeTickets 张)"
                        else -> "十连享 9 折优惠"
                    }
                    accentGroupHeading(
                        text = "开启补给",
                        accentColor = MenuV4Theme.ACCENT,
                        rightHint = supplyHint,
                        padTop = 8f,
                        padBottom = 3f,
                    )
                    row()
                    table(cell = { growX(); padBottom(4f) }) {
                        defaults { uniformX(); growX(); pad(3f) }
                        featuredTile(
                            title = if (freeTickets >= 1) "[green]单抽 · 免费抵扣" else "[cyan]单抽",
                            subtitle = if (freeTickets >= 1) "消耗 1 券 (余 $freeTickets)" else "$sCost MDC",
                            accentColor = if (freeTickets >= 1) MenuV4Theme.SUCCESS else MenuV4Theme.INFO,
                            icon = "play",
                            iconColor = if (freeTickets >= 1) MenuV4Theme.SUCCESS else MenuV4Theme.INFO,
                            height = 56f,
                            action = singleDrawAct,
                        )
                        featuredTile(
                            title = if (freeTickets >= 10) "[green]十连 · 免费抵扣" else "[gold]十连抽",
                            subtitle = when {
                                freeTickets >= 10 -> "消耗 10 券 (余 $freeTickets)"
                                freeTickets > 0 -> "${freeTickets}券 + ${(10 - freeTickets) * (tCost / 10).coerceAtLeast(1)} MDC"
                                else -> "$tCost MDC"
                            },
                            accentColor = MenuV4Theme.ACCENT,
                            icon = "effect",
                            iconColor = MenuV4Theme.ACCENT,
                            height = 56f,
                            action = tenDrawAct,
                        )
                    }
                    row()

                    // 次级功能（均匀 2x2 网格）
                    accentGroupHeading(
                        text = "快捷功能",
                        accentColor = MenuV4Theme.INFO,
                        padTop = 6f,
                        padBottom = 3f,
                    )
                    row()
                    table(cell = { growX() }) {
                        defaults { uniformX(); growX(); pad(3f) }
                        if (freeAvailable) {
                            buttonTable(
                                style = MenuV4Theme.SURFACE_CARD,
                                margin = 0f,
                                action = freeDrawAct,
                                cell = { height(40f) },
                            ) {
                                image(
                                    region = "whiteui",
                                    width = 3f,
                                    scaling = Scaling.stretch,
                                    color = MenuV4Theme.ACCENT,
                                    cell = { fillY() },
                                )
                                table(align = "left", cell = { growX(); pad(3f, 9f) }) {
                                    image(
                                        region = MenuV4Theme.preferSmallIcon("star"),
                                        size = 18f,
                                        placeholder = "star",
                                        scaling = Scaling.fit,
                                        color = MenuV4Theme.ACCENT,
                                        cell = { padRight(7f); align("center") },
                                    )
                                    label(
                                        text = "[#f2f4f8]每日免费抽[]",
                                        align = "left",
                                        cell = { growX() },
                                    )
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "免费 1/1"),
                                        bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                        padH = 5f,
                                        padV = 1f,
                                        cell = { padLeft(4f); align("right") },
                                    )
                                }
                            }
                        } else {
                            compactNavTile(
                                title = "[gray]每日免费抽",
                                trailing = "[gray]已领",
                                icon = "star",
                                iconColor = MenuV4Theme.TEXT_MUTED,
                                action = freeDrawAct,
                            )
                        }
                        compactNavTile(
                            title = "跳过演出",
                            trailing = if (skipAnim) "[green]开" else "[gray]关",
                            icon = "refresh",
                            iconColor = if (skipAnim) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_SECONDARY,
                            action = toggleSkipAct,
                        )
                        row()
                        compactNavTile(
                            title = "概率与图鉴",
                            trailing = "[cyan]5页签",
                            icon = "book",
                            iconColor = MenuV4Theme.INFO,
                            action = guideAct,
                        )
                        compactNavTile(
                            title = "[gold]协议技能商店",
                            trailing = if (isDesktop) "[gold]/skillshop" else "[gold]直购",
                            icon = "box",
                            iconColor = MenuV4Theme.ACCENT,
                            action = shopAct,
                        )
                    }
                }
            }
        }
        }
    } finally {
        lobbyMenuRef?.let { activeLotteryMenus.remove(it) }
    }
}

private data class GuideRuleCard(
    val title: String,
    val badge: String,
    val accentHex: String,
    val lines: List<String>,
)

private fun buildGuideRuleCards(): List<GuideRuleCard> {
    val sCost = effectiveSingleCost()
    val tCost = effectiveTenCost()
    val limit80 = effectivePityLimit80()
    val limit300 = effectivePityLimit300()
    val globalLimit = effectiveGlobalResonanceLimit()
    val transBonus = effectiveGlobalTranscendentBonus()
    val globalUnitLimit = unitEngine.activeScriptUnitLimit()
    val perPlayerLimit = unitEngine.playerScriptUnitLimit()
    return listOf(
        GuideRuleCard(
            title = "基础规则与每日免费抽",
            badge = "规则",
            accentHex = MenuV4Theme.ACCENT,
            lines = listOf(
                "[white]• 消耗：[cyan]单抽 $sCost MDC[white] / [gold]十连 $tCost MDC[white]（十连 9 折；持有[green]抽奖券[white]时按「最早过期邮件券 → 永久免费券 → 比例 MDC」自动抵扣）",
                "[white]• [green]每日免费抽[white]：已登录且资历 ≥ 2 级每日免费 1 抽，史诗/传说/超越概率降至正常池 1/3（史诗 3.07% / 传说 1.00% / 超越 0.27%）；计入个人 80/300 保底，[orange]不计入全服 300 抽共享池[white]。",
                "[white]• [cyan]MDC 产出规则[white]：仅[cyan]稀有[white]档位产出 MDC，且抽奖获得的 MDC [orange]仅计入当前余额，不增加累计 MDC[white]。",
                "[white]• 地图限制：PVP、@noSkills、@pure、@pureNoLevel3Skills 禁用；沙盒/编辑正常开放。",
            ),
        ),
        GuideRuleCard(
            title = "五档公示概率（严格独立随机）",
            badge = "概率",
            accentHex = "#ff4d5a",
            lines = listOf(
                "[red]✦ 超越（0.8%）：[white]100% 必触发超越协议技能 3 选 1（6 项超越协议优先未拥有，集齐折算 +$TRANSCENDENT_REWARD_TICKETS 次免费抽）",
                "[gold]★ 传说（3.0%）：[lightgray]5 模块限时 180s T5 单位（1.50%） · 传说协议技能（1.05%，集齐折算 +$LEGENDARY_REWARD_TICKETS 次免费抽） · +$LEGENDARY_REWARD_TICKETS 次免费抽（0.45%）",
                "[#c084fc]◆ 史诗（9.2%）：[lightgray]3 模块招牌/随机 T4 单位（9.20%）",
                "[cyan]● 稀有（32.0%）：[lightgray]3 模块特色 T3 单位（17.0%） · 混沌枪膛 12s（7.0%） · +50 MDC（8.0%）",
                "[white]○ 普通（55.0%）：[lightgray]幸运冷笑话（35%） · 超频护盾 25s（11%） · 战地急救（9%）",
            ),
        ),
        GuideRuleCard(
            title = "3 选 1 弹窗与三层保底",
            badge = "保底",
            accentHex = MenuV4Theme.INFO,
            lines = listOf(
                "[white]• [cyan]战术 3 选 1[white]：稀有 15% / 史诗 20% / 传说 25% / 超越 100% 触发；20 秒内自选 1 项，超时自动随机发 1 项。",
                "[white]• [gold]80 抽个人传说保底[white]：第 [gold]$limit80[white] 抽必出传说及以上（出金重置 80，不重置 300）。",
                "[white]• [red]300 抽个人超越大保底[white]：第 [red]$limit300[white] 抽必出超越协议 3 选 1（提前出红同时重置 300 与 80）。",
                "[white]• [red]全服共享 $globalLimit 抽保底[white]：仅实际消耗 MDC 的付费抽共同累积（付费出超越额外 [gold]+$transBonus 抽[white]），满 $globalLimit 抽分 3 波发放 [gold]300~500 MDC[white] 系统红包，所有已登录玩家 [cyan]/grab <ID>[white] 即可领！",
            ),
        ),
        GuideRuleCard(
            title = "场内单位容量与折算",
            badge = "上限",
            accentHex = MenuV4Theme.WARNING,
            lines = listOf(
                "[white]• [orange]容量与折算[white]：全场特化上限 [white]$globalUnitLimit[white]（单人 [white]$perPlayerLimit[white]）；T3/混沌无法生效折算 +$FALLBACK_MDC_T3 MDC，T4 满员降级常规强化，T5 满员/无法投放折算 +$FALLBACK_TICKETS_T5 次免费抽。",
            ),
        ),
    )
}

private fun UiContainerScope.codexPillStrip(
    pills: List<Triple<String, String, String?>>,
    perRow: Int = 3,
    align: String = "left",
) {
    if (pills.isEmpty()) return
    table(align = align, cell = { growX(); padBottom(3f) }) {
        pills.chunked(perRow.coerceAtLeast(1)).forEachIndexed { rowIdx, rowPills ->
            if (rowIdx > 0) row()
            table(align = align, cell = { growX() }) {
                rowPills.forEach { (text, bg, barColor) ->
                    pillTag(text = text, bgColor = bg, accentBarColor = barColor, cell = { padRight(5f); padBottom(2f) })
                }
                if (align == "left") {
                    space(cell = { growX() })
                }
            }
        }
    }
}

private fun UiContainerScope.codexCard(
    accentHex: String,
    title: String,
    unitId: String? = null,
    pills: List<Triple<String, String, String?>> = emptyList(),
    bodyLines: List<String> = emptyList(),
    compact: Boolean = false,
    onClick: MenuV4Action? = null,
) {
    val content: UiContainerScope.() -> Unit = {
        image("whiteui", width = 4f, scaling = Scaling.stretch, color = accentHex, cell = { fillY() })
        if (unitId != null) {
            stack(cell = { size(44f); padLeft(8f); padRight(4f); align("center") }) {
                image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
                image(
                    region = MenuV4Theme.unitSprite(unitId),
                    size = 34f,
                    placeholder = "star",
                    scaling = Scaling.fit,
                    cell = { align("center") },
                )
            }
        }
        table(align = "left", margin = 8f, cell = { growX(); align("left") }) {
            if (pills.isNotEmpty()) {
                codexPillStrip(pills, perRow = if (compact) 2 else 3)
                row()
            }
            label(title, align = "left", wrap = true, cell = { growX() })
            bodyLines.forEach { line ->
                if (line.isNotBlank()) {
                    row()
                    label(line, align = "left", wrap = true, cell = { growX(); padTop(3f) })
                }
            }
        }
    }
    if (onClick != null) {
        buttonTable(
            style = MenuV4Theme.SURFACE_CARD,
            margin = 0f,
            action = onClick,
            cell = { growX(); padBottom(6f) },
            content = content,
        )
    } else {
        table(
            background = MenuV4Theme.SURFACE_TOOLBAR,
            margin = 0f,
            cell = { growX(); padBottom(6f) },
            content = content,
        )
    }
    row()
}

private suspend fun openLotteryGuide(player: Player) {
    val uid = resolveLotteryIdentity(player)?.subjectUid ?: PlayerData[player].id
    val ownedProtocols = if (MdtStorage.isPersistentAccountUid(uid)) {
        withContext(Dispatchers.IO) {
            runCatching {
                skillShop.allProtocolSkills().filter { skillShop.isProtocolSkillOwned(uid, it.code) }.map { it.code }.toSet()
            }.getOrDefault(emptySet())
        }
    } else {
        emptySet()
    }
    val allProtocols = runCatching { skillShop.allProtocolSkills() }.getOrDefault(emptyList())
    val abilityModules = runCatching { unitEngine.abilityModuleInfos() }.getOrDefault(emptyList())
    val weaponModules = runCatching { unitEngine.weaponModuleInfos() }.getOrDefault(emptyList())
    val signaturePresets = runCatching { unitEngine.allSignaturePresets() }.getOrDefault(emptyList())
        .sortedByDescending { it.tier }

    var guideMenuRef: MenuV4? = null
    try {
        MenuV4.open(
            player = player,
            title = "概率、协议与模块图鉴",
            fillScreen = true,
            timeout = MENU_TIMEOUT_SECONDS.seconds,
            layer = MenuV4Layer.MAIN,
        ) {
            guideMenuRef = this
            activeLotteryMenus += this
            var activeTab by state("rules", keyPrefix = "lotteryGuideTab")
            var protoFilter by state("all", keyPrefix = "lotteryProtoFilter")
            var page by state(1, keyPrefix = "lotteryGuidePage")

            ui {
                val backHallAct = action("lottery_guide_back") {
                    menu.close()
                    if (checkLotteryAccess(player) == null) {
                        launch(Dispatchers.game) { openLotteryLobby(player) }
                    }
                }
                val refreshAct = action("lottery_guide_refresh") {
                    menu.updateRegion("lotteryCodexBody")
                }

                table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                    table(cell = { growX(); padBottom(4f) }) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回抽奖大厅"),
                            icon = "leftSmall",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.ACCENT_SOFT,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = backHallAct,
                            cell = { height(36f); padRight(8f) },
                        )
                        label(
                            MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "概率与图鉴"),
                            align = "left",
                            cell = { growX() },
                        )
                        imageButton(
                            icon = "refresh",
                            style = "clearNonei",
                            iconSize = 20f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            action = refreshAct,
                            cell = { size(36f) },
                        )
                    }
                    row()
                    filterChipBar(
                        chips = listOf(
                            MenuV4Chip("rules", "概率规则", "infoCircle"),
                            MenuV4Chip("protocols", "协议技能", "star"),
                            MenuV4Chip("abilities", "能力模块", "players"),
                            MenuV4Chip("weapons", "武器模块", "turret"),
                            MenuV4Chip("signatures", "招牌单位", "units"),
                        ),
                        selectedKeys = setOf(activeTab),
                        group = "lotteryGuideTabs",
                        idPrefix = "lottery_guide_tab_",
                        style = "flatTogglet",
                        chipHeight = 36f,
                        onSelect = { key, _ ->
                            if (key != activeTab) {
                                activeTab = key
                                page = 1
                                menu.updateRegion("lotteryCodexBody")
                            }
                        },
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                    divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
                }
                row()

                region(
                    id = "lotteryCodexBody",
                    align = "top",
                    cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
                ) {
                    val filteredProtocols = when (protoFilter) {
                        "unowned" -> allProtocols.filter { it.code !in ownedProtocols }
                        "legendary" -> allProtocols.filter { it.tier == "legendary" }
                        "transcendent" -> allProtocols.filter { it.tier == "transcendent" }
                        else -> allProtocols
                    }
                    val pageSize = when (activeTab) {
                        "protocols" -> 5
                        "abilities", "weapons" -> 6
                        "signatures" -> 5
                        else -> 10
                    }
                    val totalItems = when (activeTab) {
                        "protocols" -> filteredProtocols.size
                        "abilities" -> abilityModules.size
                        "weapons" -> weaponModules.size
                        "signatures" -> signaturePresets.size
                        else -> 4
                    }
                    val totalPages = ((totalItems + pageSize - 1) / pageSize).coerceAtLeast(1)
                    val safePage = page.coerceIn(1, totalPages)
                    if (safePage != page) page = safePage
                    val fromIdx = ((safePage - 1) * pageSize).coerceAtMost(totalItems)
                    val toIdx = (fromIdx + pageSize).coerceAtMost(totalItems)

                    val prevPageAct = action("lottery_codex_prev") {
                        if (page > 1) {
                            page -= 1
                            menu.updateRegion("lotteryCodexBody")
                        }
                    }
                    val nextPageAct = action("lottery_codex_next") {
                        if (page < totalPages) {
                            page += 1
                            menu.updateRegion("lotteryCodexBody")
                        }
                    }

                    if (activeTab == "protocols") {
                        filterChipBar(
                            chips = listOf(
                                MenuV4Chip("all", "全部 (${allProtocols.size})"),
                                MenuV4Chip("unowned", "未解锁 (${allProtocols.count { it.code !in ownedProtocols }})"),
                                MenuV4Chip("legendary", "传说 (${allProtocols.count { it.tier == "legendary" }})"),
                                MenuV4Chip("transcendent", "超越 (${allProtocols.count { it.tier == "transcendent" }})"),
                            ),
                            selectedKeys = setOf(protoFilter),
                            group = "lotteryProtoFilterGroup",
                            idPrefix = "lottery_proto_f_",
                            style = "flatTogglet",
                            chipHeight = 32f,
                            onSelect = { key, _ ->
                                if (key != protoFilter) {
                                    protoFilter = key
                                    page = 1
                                    menu.updateRegion("lotteryCodexBody")
                                }
                            },
                            cell = { growX(); padBottom(4f) },
                        )
                        row()
                    }

                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                            val isCompact = colWidth <= 460f
                            when (activeTab) {
                                "protocols" -> {
                                    if (filteredProtocols.isEmpty()) {
                                        emptyState("当前筛选条件下没有协议技能。", icon = "star")
                                    } else {
                                        filteredProtocols.subList(fromIdx, toIdx).forEach { p ->
                                            val isTrans = p.tier == "transcendent"
                                            val accentHex = if (isTrans) LotteryQuality.TRANSCENDENT.accentHex else LotteryQuality.LEGENDARY.accentHex
                                            val owned = p.code in ownedProtocols
                                            val jumpAct = action("lottery_proto_jump_${p.code}") {
                                                MenuNav.push(player, "返回概率与图鉴") {
                                                    launch(Dispatchers.game) { openLotteryGuide(player) }
                                                }
                                                menu.close()
                                                val cmd = if (owned) "/skill protocol" else "/skillshop protocol"
                                                launch(Dispatchers.game) { RootCommands.handleInput(cmd, player, "/") }
                                            }
                                            val pills = listOf(
                                                Triple(
                                                    if (isTrans) "[red]✦ 超越 (0.8%)" else "[gold]★ 传说 (3.0%)",
                                                    if (isTrans) MenuV4Theme.SURFACE_ALERT_BG else MenuV4Theme.PILL_ACCENT_BG,
                                                    accentHex,
                                                ),
                                                Triple(
                                                    if (owned) "[green]已解锁·点击去使用" else "[lightgray]未解锁·点击去直购",
                                                    if (owned) "#163322e0" else MenuV4Theme.PILL_MUTED_BG,
                                                    if (owned) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_MUTED,
                                                ),
                                                Triple(
                                                    "[gold]直购 ${p.buyPrice} MDC",
                                                    MenuV4Theme.PILL_ACCENT_BG,
                                                    null,
                                                ),
                                            )
                                            codexCard(
                                                accentHex = accentHex,
                                                title = "${if (isTrans) "[red]✦" else "[gold]★"} ${p.plainName}[]",
                                                pills = pills,
                                                bodyLines = listOf(
                                                    "[white]效果：${p.description}",
                                                    "[lightgray]规则：${p.ruleText}",
                                                ),
                                                compact = isCompact,
                                                onClick = jumpAct,
                                            )
                                        }
                                    }
                                }
                            "abilities", "weapons" -> {
                                val list = if (activeTab == "abilities") abilityModules else weaponModules
                                if (list.isEmpty()) {
                                    emptyState("暂无已注册模块信息。", icon = "box")
                                } else {
                                    list.subList(fromIdx, toIdx).forEach { m ->
                                        val (tierLabel, accentHex, pillBg) = when (m.tier) {
                                            SkillsLotteryUnits.ModuleTier.LEGENDARY -> Triple("[gold]★ 传说模块", LotteryQuality.LEGENDARY.accentHex, MenuV4Theme.PILL_ACCENT_BG)
                                            SkillsLotteryUnits.ModuleTier.EPIC -> Triple("[#c084fc]◆ 史诗模块", LotteryQuality.EPIC.accentHex, MenuV4Theme.PILL_EPIC_BG)
                                            SkillsLotteryUnits.ModuleTier.COMMON -> Triple("[white]○ 普通模块", LotteryQuality.COMMON.accentHex, MenuV4Theme.PILL_MUTED_BG)
                                        }
                                        val pills = listOf(
                                            Triple(tierLabel, pillBg, accentHex),
                                            Triple(
                                                if (m.needsScript) "[cyan]主动" else "[lightgray]强化",
                                                if (m.needsScript) MenuV4Theme.PILL_INFO_BG else MenuV4Theme.PILL_MUTED_BG,
                                                null,
                                            ),
                                            Triple("[lightgray]${m.roleDesc}", MenuV4Theme.PILL_MUTED_BG, null),
                                        )
                                        codexCard(
                                            accentHex = accentHex,
                                            title = "[white]${m.name}",
                                            pills = pills,
                                            bodyLines = listOf("[lightgray]${m.desc}"),
                                            compact = isCompact,
                                        )
                                    }
                                }
                            }
                            "signatures" -> {
                                if (signaturePresets.isEmpty()) {
                                    emptyState("暂无招牌单位预设。", icon = "units")
                                } else {
                                    signaturePresets.subList(fromIdx, toIdx).forEach { p ->
                                        val q = when (p.tier) {
                                            5 -> LotteryQuality.LEGENDARY
                                            4 -> LotteryQuality.EPIC
                                            else -> LotteryQuality.RARE
                                        }
                                        val pills = buildList {
                                            add(Triple("${q.colorTag}${q.badge} T${p.tier} 招牌 (35%)", qualityPillBg(q), q.accentHex))
                                            if (p.timedSeconds > 0) {
                                                add(Triple("[yellow]限时 ${p.timedSeconds}s", MenuV4Theme.PILL_ACCENT_BG, null))
                                            }
                                            add(Triple("[lightgray]${p.unitCnName}", MenuV4Theme.PILL_MUTED_BG, null))
                                        }
                                        val abilText = if (p.abilityNames.isNotEmpty()) p.abilityNames.joinToString(" · ") else "无"
                                        val wpnText = if (p.weaponNames.isNotEmpty()) p.weaponNames.joinToString(" · ") else "无"
                                        codexCard(
                                            accentHex = q.accentHex,
                                            title = "${q.colorTag}★ ${p.name}[] [white](${p.unitCnName})",
                                            unitId = p.unitId,
                                            pills = pills,
                                            bodyLines = listOf(
                                                "[cyan]搭载能力：[white]$abilText  [orange]|  [cyan]搭载武器：[white]$wpnText",
                                                "[lightgray]${p.summary}",
                                            ),
                                            compact = isCompact,
                                        )
                                    }
                                }
                            }
                            else -> {
                                buildGuideRuleCards().forEach { card ->
                                    codexCard(
                                        accentHex = card.accentHex,
                                        title = "[gold]${card.title}",
                                        pills = listOf(Triple("[gold]${card.badge}", MenuV4Theme.PILL_ACCENT_BG, card.accentHex)),
                                        bodyLines = card.lines,
                                        compact = isCompact,
                                    )
                                }
                            }
                        }
                    }
                }
                if (totalPages > 1) {
                    row()
                    pagerBar(
                        page = safePage,
                        totalPages = totalPages,
                        onPrev = prevPageAct,
                        onNext = nextPageAct,
                        extraText = "共 $totalItems 项",
                        cell = { growX(); padTop(4f) },
                    )
                }
            }
        }
        }
    } finally {
        guideMenuRef?.let { activeLotteryMenus.remove(it) }
    }
}

private fun resultHeadline(best: LotteryQuality): String = when (best) {
    LotteryQuality.TRANSCENDENT -> "[red]✦✦ 超越天启！红光降世！✦✦"
    LotteryQuality.LEGENDARY -> "[gold]★ 金光降临！天选欧皇！"
    LotteryQuality.EPIC -> "[#c084fc]◆ 紫气东来！高阶出货！"
    LotteryQuality.RARE -> "[cyan]● 稀有入列！战力升级！"
    LotteryQuality.COMMON -> "[lightgray]○ 小试牛刀，下次必出金！"
}

private suspend fun openResultMenu(player: Player, summary: DrawBatchSummary, drawEpoch: Long = lotteryRoundEpoch.get()) {
    val uid = summary.actorUid
    val best = summary.results.maxOfOrNull { it.quality } ?: LotteryQuality.COMMON
    val limit80 = effectivePityLimit80()
    val limit300 = effectivePityLimit300()
    val globalLimit = effectiveGlobalResonanceLimit()
    val sCost = effectiveSingleCost()
    val tCost = effectiveTenCost()
    val sorted = summary.results.sortedWith(
        compareByDescending<ResolvedDraw> { it.quality.rank }.thenBy { it.roll.index }
    )
    val isTenMode = summary.count >= 10
    val hasNewProtocol = summary.results.any { !it.isFallback && it.title.startsWith("解锁协议：") }
    val rarityCounts = LotteryQuality.entries.reversed().mapNotNull { q ->
        val cnt = summary.results.count { it.quality == q }
        if (cnt > 0) q to cnt else null
    }
    val freeTicketsNow = summary.freeTicketsAfter
    val againText = if (isTenMode) {
        when {
            freeTicketsNow >= 10 -> "[green]再来十连 · 免费(${freeTicketsNow})"
            freeTicketsNow > 0 -> {
                val remCost = (10 - freeTicketsNow) * (tCost / 10).coerceAtLeast(1)
                "[gold]再来十连 · ${freeTicketsNow}免+${remCost}"
            }
            else -> "[gold]再来十连 · $tCost MDC"
        }
    } else {
        if (freeTicketsNow >= 1) "[green]再抽一次 · 免费(${freeTicketsNow})" else "[cyan]再抽一次 · $sCost MDC"
    }

    var resultMenuRef: MenuV4? = null
    try {
        MenuV4.openModal(
            player = player,
            title = if (summary.isFreeDraw) "每日免费抽结果" else "抽奖结果",
            timeout = MENU_TIMEOUT_SECONDS.seconds,
            layer = MenuV4Layer.MODAL,
        ) {
            resultMenuRef = this
            activeLotteryMenus += this
            fillScreen = true
            rootAlign = "top"

            ui {
                val againAct = action("lottery_result_again") {
                    val accessErr = if (lotteryRoundEpoch.get() != drawEpoch) {
                        "[yellow]对局已切换，本次抽奖结果页已失效。"
                    } else {
                        checkLotteryAccess(player)
                    }
                    if (accessErr != null) {
                        menu.close()
                        player.sendMessage(accessErr)
                        return@action
                    }
                    val targetCount = if (isTenMode) 10 else 1
                    val curIdentity = resolveLotteryIdentity(player)
                    if (curIdentity == null || curIdentity.subjectUid != uid) {
                        menu.close()
                        player.sendMessage("[yellow]账号状态已变更，请重新打开抽奖大厅。")
                        return@action
                    }
                    val (curBal, curPermTickets, curMailTickets) = withContext(Dispatchers.IO) {
                        MdtStorage.inTransaction {
                            Triple(
                                MdtStorage.getMailMdcCountInTx(uid),
                                loadPlayerStateInTx(uid).freeTickets,
                                MdtStorage.getMailTicketSummaryInTx(uid).availableCount,
                            )
                        }
                    }
                    val needCost = requiredPaidCost(curMailTickets + curPermTickets, targetCount)
                    if (curBal < needCost) {
                        MenuV4Toast.info(
                            player,
                            "[red]MDC 余额不足：还需 $needCost MDC，当前余额 $curBal MDC。",
                            3f,
                        )
                        return@action
                    }
                    menu.close()
                    launch(Dispatchers.game) {
                        performDraw(player, targetCount, isFreeDraw = false)
                    }
                }
                val guideShortcutAct = action("lottery_result_guide") {
                    menu.close()
                    launch(Dispatchers.game) { openLotteryGuide(player) }
                }
                val skillProtoAct = action("lottery_result_skill_proto") {
                    menu.close()
                    launch(Dispatchers.game) { RootCommands.handleInput("/skill protocol", player, "/") }
                }
                val backLobbyAct = action("lottery_result_lobby") {
                    menu.close()
                    if (checkLotteryAccess(player) == null) {
                        launch(Dispatchers.game) { openLotteryLobby(player) }
                    } else {
                        player.sendMessage("[yellow]当前地图已不可抽奖，未返回抽奖大厅。")
                    }
                }

                val ticketUsedLabel = when {
                    summary.mailTicketsUsed > 0 && summary.permTicketsUsed > 0 ->
                        "${summary.mailTicketsUsed}邮件券+${summary.permTicketsUsed}永久券"
                    summary.mailTicketsUsed > 0 -> "${summary.mailTicketsUsed}邮件券"
                    else -> "${summary.permTicketsUsed}免"
                }
                val costText = when {
                    summary.isFreeDraw -> "[green]每日免费"
                    summary.ticketsUsed > 0 && summary.cost > 0 -> "[green]${ticketUsedLabel}[white]+${summary.cost}MDC"
                    summary.ticketsUsed > 0 -> "[green]${ticketUsedLabel}"
                    else -> "[white]${summary.cost} MDC"
                }
                val gainParts = buildList {
                    if (summary.totalMdcGained > 0) add("[green]+${summary.totalMdcGained} MDC")
                    if (summary.totalTicketsGained > 0) add("[cyan]+${summary.totalTicketsGained} 免费抽")
                }
                val gainText = if (gainParts.isNotEmpty()) gainParts.joinToString(" ") else "[lightgray]无额外返还"

                // 顶栏汇总
                table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                    image("whiteui", height = 3f, scaling = Scaling.stretch, color = best.accentHex, cell = { growX(); height(3f) })
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 8f, cell = { growX(); padBottom(4f) }) {
                        label(resultHeadline(best), align = "center", wrap = true, cell = { growX(); padBottom(3f) })
                        if (rarityCounts.isNotEmpty()) {
                            row()
                            codexPillStrip(
                                pills = rarityCounts.map { (q, cnt) ->
                                    Triple("${q.colorTag}${q.badge}${q.label}×$cnt[]", qualityPillBg(q), q.accentHex)
                                },
                                perRow = 3,
                                align = "center",
                            )
                        }
                        row()
                        label(
                            "[lightgray]消耗 $costText [lightgray]| $gainText [lightgray]| [gold]余 [white]${summary.balanceAfter} [green](${summary.freeTicketsAfter}免)",
                            align = "center",
                            wrap = true,
                            cell = { growX(); padBottom(2f) },
                        )
                        row()
                        label(
                            "[gold]传说保底 [white]${summary.newPity80}/$limit80  [lightgray]|  [red]超越保底 [white]${summary.newPity300}/$limit300  [lightgray]|  [red]全服池 [white]${summary.globalSnapshot.count}/$globalLimit",
                            align = "center",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                }
                row()

            // 结果列表（支持 10 连在 720p 与窄屏手机上自由滚动，不溢出）
            pane(
                style = "smallPane",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) },
            ) {
                responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                    val isCompactResult = colWidth <= 460f
                    sorted.forEach { item ->
                        val q = item.quality
                        val isNewProtocol = !item.isFallback && item.title.startsWith("解锁协议：")
                        val pills = buildList {
                            add(Triple("${q.colorTag}${q.badge} ${q.label}[]", qualityPillBg(q), q.accentHex))
                            if (isNewProtocol) {
                                add(Triple("[green]NEW", MenuV4Theme.PILL_ACCENT_BG, MenuV4Theme.SUCCESS))
                            }
                            if (item.isFallback) {
                                val convertText = if (item.title.contains("已拥有") || item.title.contains("集齐")) "重复转化" else "折算补偿"
                                add(Triple("[orange]$convertText", MenuV4Theme.PILL_ACCENT_BG, MenuV4Theme.WARNING))
                            }
                            when {
                                item.roll.isHardPity300 -> add(Triple("[red]300抽保底", MenuV4Theme.SURFACE_ALERT_BG, null))
                                item.roll.isHardPity80 -> add(Triple("[gold]80抽保底", MenuV4Theme.PILL_ACCENT_BG, null))
                                item.roll.isTenGuarantee -> add(Triple("[#c084fc]十连保底", MenuV4Theme.PILL_EPIC_BG, null))
                            }
                            if (item.chosenFromBox) {
                                add(Triple("[cyan]三选一", MenuV4Theme.PILL_INFO_BG, null))
                            }
                        }

                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX(); padBottom(5f) }) {
                            image("whiteui", width = 4f, scaling = Scaling.stretch, color = q.accentHex, cell = { fillY() })
                            if (item.unitId != null) {
                                stack(cell = { size(40f); padLeft(8f); padRight(4f); align("center") }) {
                                    image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
                                    image(
                                        region = MenuV4Theme.unitSprite(item.unitId),
                                        size = 30f,
                                        placeholder = "star",
                                        scaling = Scaling.fit,
                                        cell = { align("center") },
                                    )
                                }
                            }
                            table(align = "left", margin = 8f, cell = { growX(); align("left") }) {
                                codexPillStrip(pills, perRow = if (isCompactResult) 2 else 3)
                                row()
                                label("${q.colorTag}${item.title}[]", align = "left", wrap = true, cell = { growX() })
                                if (item.detail.isNotBlank()) {
                                    row()
                                    label("[lightgray]${item.detail}", align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                }
                                if (!item.joke.isNullOrBlank()) {
                                    row()
                                    label("[#ffe2a8]「${item.joke}」", align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                }
                            }
                        }
                        row()
                    }
                }
            }
            row()

            // 底部统一操作行
            table(align = "bottom", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); pad(6f, 8f) }) {
                defaults { uniformX(); growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f) }
                iconTextButton(
                    text = againText,
                    icon = if (isTenMode) "effect" else "play",
                    iconSize = 18f,
                    iconGap = 7f,
                    iconColor = if (isTenMode) MenuV4Theme.ACCENT else MenuV4Theme.INFO,
                    style = "flatBordert",
                    action = againAct,
                )
                if (hasNewProtocol) {
                    iconTextButton(
                        text = "[gold]使用新协议",
                        icon = "star",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT,
                        style = "flatBordert",
                        action = skillProtoAct,
                    )
                } else {
                    iconTextButton(
                        text = "图鉴",
                        icon = "book",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        action = guideShortcutAct,
                    )
                }
                iconTextButton(
                    text = "返回大厅",
                    icon = "left",
                    iconSize = 18f,
                    iconGap = 7f,
                    iconColor = MenuV4Theme.TEXT_SECONDARY,
                    style = "flatBordert",
                    action = backLobbyAct,
                )
            }
        }
        }
    } finally {
        resultMenuRef?.let { activeLotteryMenus.remove(it) }
    }
}

// ---------------------------------------------------------------------------
// 生命周期与事件监听
// ---------------------------------------------------------------------------

listen<EventType.ResetEvent> {
    lotteryRoundEpoch.incrementAndGet()
    closeAllActiveLotteryMenus("[yellow]地图已切换或重置，已自动关闭上一局的抽奖窗口。")
    bannerWorldEpoch.incrementAndGet()
    bannerPinnedConns.clear()
}

listen<EventType.WorldLoadEvent> {
    // 客户端换图时 DataImagePacker.unload() 会清空 net-lottery_banner，延迟 1.5s 主动补推
    bannerWorldEpoch.incrementAndGet()
    bannerPinnedConns.clear()
    launch(Dispatchers.game) {
        delay(1_500L)
        if (!Vars.state.isGame) return@launch
        Groups.player.each { p ->
            if (p.con?.isConnected == true) {
                ensureBannerStreamed(p)
            }
        }
    }
}

listen<EventType.PlayerConnectionConfirmed> { event ->
    // /sync 或世界重同步后客户端会清空 net-lottery_banner，推进连接同步代次以便下次打开抽奖大厅自动重推
    event.player.con?.let { con ->
        bannerConnEpoch.merge(con, 1, Int::plus)
        bannerPinnedConns.remove(con)
    }
}

listen<EventType.PlayerLeave> { event ->
    event.player.con?.let { con ->
        bannerConnEpoch.remove(con)
        bannerPinnedConns.remove(con)
    }
}

onEnable {
    launch(Dispatchers.IO) {
        reloadBannerResource()
        reloadJokesResource()
    }
    SkillMainMenuRegistry.register(
        SkillMainMenuEntry(
            "lottery_hall",
            "[gold]抽奖[]\n[gray]资历2级解锁：五档抽奖、协议技能与全服300抽红包池",
            visible = {
                skillsCore.levelOrder(it) >= skillsCore.requiredOrder("2") ||
                    resolveLotteryIdentity(it)?.isStaffTemp == true
            },
            action = { player ->
                MenuNav.push(player, "返回技能菜单") {
                    launch(Dispatchers.game) { skillsCore.openSkillMainMenu(player) }
                }
                launch(Dispatchers.game) { openLotteryLobby(player) }
            },
        )
    )
}

onDisable {
    SkillMainMenuRegistry.unregister("lottery_hall")
    closeAllActiveLotteryMenus()
    drawingPlayers.clear()
    bannerPinnedConns.clear()
    bannerConnEpoch.clear()
    skipAnimPrefs.clear()
}

// ---------------------------------------------------------------------------
// 玩家指令与管理员指令
// ---------------------------------------------------------------------------

command("lottery", "打开抽奖大厅") {
    aliases = listOf("抽奖")
    attr(ClientOnly)
    body {
        openLotteryLobby(player!!)
    }
}

command("lotteryadmin", "抽奖管理：status/toggle/reload") {
    usage = "<status|toggle|reload>"
    aliases = listOf("抽奖管理")
    requirePermission("wayzer.admin.lottery")
    onComplete {
        onComplete(0) { listOf("status", "toggle", "reload") }
    }
    body {
        val op = arg.firstOrNull()?.lowercase() ?: "status"
        when (op) {
            "status", "info", "状态" -> {
                val mapState = mapRuleDisableReason() ?: "[green]当前地图可用"
                val bannerInfo = bannerBytes?.let { "[green]已加载 (${it.size}B, $bannerSourcePath)" }
                    ?: "[yellow]未加载 ($bannerSourcePath)"
                val engineLine = runCatching { unitEngine.runtimeStatusLine() }
                    .getOrElse { "[red]引擎状态读取失败: ${it.message}" }
                val globalSnap = loadGlobalResonance()
                val protoCount = runCatching { skillShop.allProtocolSkills().size }.getOrDefault(0)
                reply(
                    """
                        |[gold]=== 抽奖系统 v3 运行状态 ===
                        |[cyan]全局开关：[white]${if (lotteryEnabled) "[green]开启" else "[red]关闭"}  [cyan]当前地图：[white]$mapState
                        |[cyan]经济参数：[white]单抽 ${effectiveSingleCost()} / 十连 ${effectiveTenCost()} / 个人保底 ${effectivePityLimit80()}·${effectivePityLimit300()}
                        |[cyan]全服共享池：[white]${globalSnap.count}/${effectiveGlobalResonanceLimit()} [gray](已完成 ${globalSnap.round} 轮，超越+${effectiveGlobalTranscendentBonus()}抽)
                        |[cyan]协议技能库：[white]$protoCount 项  [cyan]横幅贴图：[white]$bannerInfo [gray](pinned 已下发 ${bannerPinnedConns.size})
                        |[cyan]笑话词库：[white]$jokesSourceLabel  [cyan]正在开奖：[white]${drawingPlayers.size} 人
                        |[cyan]单位引擎：[white]$engineLine
                    """.trimMargin().with()
                )
            }
            "toggle", "开关" -> {
                val next = !lotteryEnabled
                withContext(Dispatchers.IO) {
                    lotteryEnabled = next
                }
                reply(
                    if (next) "[green]抽奖系统已开启。".with()
                    else "[yellow]抽奖系统已关闭（所有入口立即拦截）。".with()
                )
            }
            "reload", "重载" -> {
                val (bannerMsg, jokesMsg, auraMsg) = withContext(Dispatchers.IO) {
                    Triple(reloadBannerResource(), reloadJokesResource(), unitEngine.reloadAuraTextures())
                }
                reply(
                    """
                        |[green]抽奖资源已重载：
                        |[cyan]• 横幅：[white]$bannerMsg
                        |[cyan]• 法阵：[white]$auraMsg
                        |[cyan]• 笑话：[white]$jokesMsg
                    """.trimMargin().with()
                )
            }
            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("wayzer.admin.lottery", group = "@admin")
