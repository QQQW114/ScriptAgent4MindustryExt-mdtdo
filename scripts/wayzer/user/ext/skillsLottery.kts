@file:Depends("coreMindustry/menu", "MenuV3 抽奖大厅与跨菜单导航")
@file:Depends("coreLibrary/db", "保底与全服共振进度持久化")
@file:Depends("wayzer/user/trustPoint", "MDC 扣除、奖励发放与全服共振系统红包")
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
import coreMindustry.MenuV3
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuNav
import coreMindustry.lib.RootCommands
import coreMindustry.lib.broadcast
import coreMindustry.lib.game
import kotlinx.coroutines.Dispatchers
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
import wayzer.lib.PlayerData
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

name = "抽奖系统"

private val skillsCore = contextScript<Skills>()
private val trustPoint = contextScript<wayzer.user.TrustPoint>()
private val skillShop = contextScript<SkillShop>()
private val unitEngine = contextScript<SkillsLotteryUnits>()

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
private val LOBBY_WIDTH = 560f
private val GUIDE_WIDTH = 640f
private val RESULT_WIDTH = 560f
private val CHOICE_WIDTH = 580f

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
)

private data class DrawBatchSummary(
    val count: Int,
    val cost: Int,
    val ticketsUsed: Int,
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
private val bannerSentGen = ConcurrentHashMap<NetConnection, Int>()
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
    if (!isAccountAuthed(player)) {
        return "[yellow]未登录游客无法参与抽奖，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册账号。"
    }
    if (skillsCore.levelOrder(player) < skillsCore.requiredOrder("2")) {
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

private suspend fun loadPlayerState(uid: String): PlayerLotteryState = runCatching {
    lotteryDb {
        val pity80 = MdtLotteryPity.selectAll()
            .where { MdtLotteryPity.uid eq uid }
            .firstOrNull()
            ?.get(MdtLotteryPity.pity)
            ?.coerceAtLeast(0)
            ?: 0
        val extraRow = MdtLotteryExtraState.selectAll()
            .where { MdtLotteryExtraState.uid eq uid }
            .firstOrNull()
        PlayerLotteryState(
            pity80 = pity80,
            pity300 = extraRow?.get(MdtLotteryExtraState.pity300)?.coerceAtLeast(0) ?: 0,
            lastFreeDrawDate = extraRow?.get(MdtLotteryExtraState.lastFreeDrawDate).orEmpty(),
            roundDraws = extraRow?.get(MdtLotteryExtraState.roundDraws)?.coerceAtLeast(0) ?: 0,
            freeTickets = extraRow?.get(MdtLotteryExtraState.freeTickets)?.coerceAtLeast(0) ?: 0,
        )
    }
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
    val safe80 = newPity80.coerceAtLeast(0)
    val safe300 = newPity300.coerceAtLeast(0)
    val safeTickets = newFreeTickets?.coerceAtLeast(0)
    val now = System.currentTimeMillis()
    val safeName = playerName.take(64)
    runCatching {
        lotteryDb {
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
    }.onFailure {
        logger.warning("[Lottery] 保存玩家状态失败 uid=$uid: ${it.message}")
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
    runCatching { trustPoint.getTrustPoints(uid) }.getOrDefault(0)
}

private suspend fun spendMdc(uid: String, amount: Int, reason: String): Boolean = withContext(Dispatchers.IO) {
    runCatching { trustPoint.spendTrustPoints(uid, amount, reason) }.getOrDefault(false)
}

private suspend fun rewardMdc(uid: String, amount: Int, reason: String): Int = withContext(Dispatchers.IO) {
    if (amount <= 0) return@withContext runCatching { trustPoint.getTrustPoints(uid) }.getOrDefault(0)
    // 抽奖获得的 MDC 仅计入当前余额，不增加累计 MDC
    runCatching { trustPoint.addCurrentTrustPoints(uid, amount, reason) }.getOrDefault(0)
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
    val gen = bannerGenCounter.get()
    if (bannerSentGen[con] == gen) return true
    return runCatching {
        Vars.netServer.sendTexture(con, BANNER_TEXTURE_NAME, bytes)
        bannerSentGen[con] = gen
        true
    }.onFailure {
        logger.warning("[Lottery] 下发横幅贴图失败 player=${player.plainName()}: ${it.message}")
    }.getOrDefault(false)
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
                    title = "[cyan]+50 MDC 备选补给[]",
                    subtitle = "直接入账 50 MDC（仅计入当前，不计入累计）",
                    type = ChoiceEntryType.MDC_DIRECT,
                    quality = q,
                    mdcAmount = 50,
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
            val unownedLeg = withContext(Dispatchers.IO) {
                skillShop.unownedProtocolSkills(uid, "legendary").shuffled()
            }
            if (unownedLeg.isNotEmpty()) {
                val p = unownedLeg.first()
                list += ChoiceOption(
                    title = "[gold]★ 传说协议：${p.plainName}[]",
                    subtitle = "${p.description.take(26)} (永久解锁)",
                    type = ChoiceEntryType.PROTOCOL_SKILL,
                    quality = q,
                    protocol = p,
                )
            } else {
                list += ChoiceOption(
                    title = "[gold]+$LEGENDARY_REWARD_TICKETS 次免费抽（传说协议已集齐）[]",
                    subtitle = "已解锁全部传说协议，自动折算 $LEGENDARY_REWARD_TICKETS 次免费抽奖",
                    type = ChoiceEntryType.FREE_TICKETS,
                    quality = q,
                    ticketAmount = LEGENDARY_REWARD_TICKETS,
                )
            }
            if (list.size < 3 && unownedLeg.size >= 2 && u1 == null) {
                val p2 = unownedLeg[1]
                list += ChoiceOption(
                    title = "[gold]★ 传说协议：${p2.plainName}[]",
                    subtitle = "${p2.description.take(26)} (永久解锁)",
                    type = ChoiceEntryType.PROTOCOL_SKILL,
                    quality = q,
                    protocol = p2,
                )
            }
            list += ChoiceOption(
                title = "[gold]★ +$LEGENDARY_REWARD_TICKETS 次免费抽奖[]",
                subtitle = "直接获赠 $LEGENDARY_REWARD_TICKETS 次免费抽奖（下次抽奖优先抵扣）",
                type = ChoiceEntryType.FREE_TICKETS,
                quality = q,
                ticketAmount = LEGENDARY_REWARD_TICKETS,
            )
        }
        LotteryQuality.TRANSCENDENT -> {
            val unownedTrans = withContext(Dispatchers.IO) {
                skillShop.unownedProtocolSkills(uid, "transcendent").shuffled()
            }
            if (unownedTrans.isEmpty()) {
                // 全部 6 项超越协议均已拥有：跳过冗余三选一，直接折算免费抽奖次数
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
            var fillIdx = 1
            while (list.size < 3) {
                list += ChoiceOption(
                    title = "[red]✦ 超越赠礼 +$TRANSCENDENT_REWARD_TICKETS 次免费抽" + (if (fillIdx > 1) " ($fillIdx)" else "") + "[]",
                    subtitle = "放弃协议槽位，直接领取 $TRANSCENDENT_REWARD_TICKETS 次免费抽奖",
                    type = ChoiceEntryType.FREE_TICKETS,
                    quality = q,
                    ticketAmount = TRANSCENDENT_REWARD_TICKETS,
                )
                fillIdx++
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
    if (isPlayerOnline(player)) {
        val q = roll.reward.quality
        MenuV3(player) {
            fillScreen = false
            wrapInPane = false
            rootWidth = CHOICE_WIDTH
            optionHeight = 62f
            cellPad = 5f

            title = "${q.label} · 战术三选一"

            panel("choiceHeader", background = "pane-solid", margin = 8f) {
                val pityNote = when {
                    roll.isHardPity300 -> "[red]★ 300 抽个人超越大保底触发！\n"
                    roll.isHardPity80 -> "[gold]★ 80 抽传说保底触发！\n"
                    roll.isTenGuarantee -> "[purple]◆ 十连保底触发！\n"
                    else -> ""
                }
                val header = "${pityNote}${q.colorTag}${q.badge} 恭喜触发【${q.label}】三选一！[]\n[lightgray]请在 [gold]${CHOICE_TIMEOUT_SECONDS} 秒[lightgray] 内任选 1 项领取；超时或关闭将自动随机发放 1 项。"
                label(header, align = "center", wrap = true)
            }

            accentBar(q.accentHex, 3f)

            options.forEachIndexed { idx, opt ->
                option("${opt.title}\n[lightgray]${opt.subtitle}") {
                    selectedIdx = idx
                    close()
                }
            }
        }.send().awaitWithTimeout(CHOICE_TIMEOUT_SECONDS.seconds)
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

    if (timedOut && isPlayerOnline(player)) {
        player.sendMessage("[yellow][三选一超时] 已自动为你随机抽取：[white]${arc.util.Strings.stripColors(chosen.title)}[yellow]！")
    }

    val liveOnline = isPlayerOnline(player) && mapRuleDisableReason() == null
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
    val uid = PlayerData[player].id
    val actualCount = if (isFreeDraw) 1 else count
    if (!drawingPlayers.add(uid)) {
        player.sendMessage("[yellow]你当前正在抽奖中，请稍候本轮开奖完成。")
        return
    }

    try {
        val pState = loadPlayerState(uid)
        val today = todayDateKey()
        val ticketsUsed: Int
        val cost: Int
        if (isFreeDraw) {
            if (pState.lastFreeDrawDate == today) {
                player.sendMessage("[yellow]你今天的每日免费抽已经使用过了，请明天 00:00 后再来！")
                return
            }
            ticketsUsed = 0
            cost = 0
        } else {
            ticketsUsed = pState.freeTickets.coerceAtMost(actualCount).coerceAtLeast(0)
            val paidDrawsNeeded = (actualCount - ticketsUsed).coerceAtLeast(0)
            cost = when {
                paidDrawsNeeded <= 0 -> 0
                actualCount >= 10 -> {
                    val unitCost = (effectiveTenCost() / 10).coerceAtLeast(1)
                    if (ticketsUsed == 0) effectiveTenCost() else paidDrawsNeeded * unitCost
                }
                else -> paidDrawsNeeded * effectiveSingleCost()
            }
            if (cost > 0) {
                val paid = spendMdc(uid, cost, "Lottery:draw")
                if (!paid) {
                    val currentBal = readMdcBalance(uid)
                    val ticketNote = if (ticketsUsed > 0) "（已抵扣 $ticketsUsed 次免费抽）" else ""
                    player.sendMessage("[red]MDC 余额不足：本次仍需 [white]$cost MDC[red]$ticketNote，当前余额 [white]$currentBal MDC[red]。")
                    return
                }
            }
        }

        val limit80 = effectivePityLimit80()
        val limit300 = effectivePityLimit300()
        val (planned, newPity80, newPity300) = planDrawBatch(
            count = actualCount,
            startPity80 = pState.pity80,
            startPity300 = pState.pity300,
            limit80 = limit80,
            limit300 = limit300,
            isFreeDraw = isFreeDraw,
        )
        val playerName = player.plainName()
        val remainingTicketsBeforeRewards = (pState.freeTickets - ticketsUsed).coerceAtLeast(0)
        savePlayerState(
            uid = uid,
            playerName = playerName,
            newPity80 = newPity80,
            newPity300 = newPity300,
            markFreeDrawDate = if (isFreeDraw) today else null,
            newFreeTickets = if (ticketsUsed > 0) remainingTicketsBeforeRewards else null,
        )

        if (isFreeDraw) {
            broadcast(
                "[green][每日免费抽] [white]{name}[green] 开启了今日免费幸运一抽！"
                    .with("name" to playerName),
                quite = true
            )
        } else {
            val modeLabel = if (actualCount >= 10) "十连抽" else "单抽"
            val spendLabel = when {
                ticketsUsed > 0 && cost > 0 -> "$ticketsUsed 次免费抽 + $cost MDC"
                ticketsUsed > 0 -> "$ticketsUsed 次免费抽"
                else -> "$cost MDC"
            }
            broadcast(
                "[gold][抽奖] [white]{name}[gold] 消耗 [white]{spend}[gold] 开启了{mode}！"
                    .with("name" to playerName, "spend" to spendLabel, "mode" to modeLabel),
                quite = true
            )
        }

        val bestPlannedQuality = planned.maxOf { it.reward.quality }
        val skipAnim = skipAnimPrefs[uid] == true
        val usedJokes = mutableSetOf<Int>()
        val resolvedList = ArrayList<ResolvedDraw>(planned.size)
        val pendingChoiceRolls = ArrayList<PlannedRoll>()
        var totalMdc = 0
        var totalTicketsGained = 0

        if (skipAnim) {
            val online = isPlayerOnline(player)
            val allowWorld = online && mapRuleDisableReason() == null
            val (ax, ay) = playerAnchor(player)
            for (roll in planned) {
                if (roll.triggerChoiceBox) {
                    pendingChoiceRolls += roll
                } else {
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
            val onlineStart = isPlayerOnline(player) && mapRuleDisableReason() == null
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
                    val allowWorld = online && mapRuleDisableReason() == null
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
                val allowWorld = isPlayerOnline(player) && mapRuleDisableReason() == null
                val chosenRes = resolveChoiceBox(player, uid, choiceRoll, allowWorld)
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

        val balanceAfter = readMdcBalance(uid)
        val freeTicketsAfter = loadPlayerState(uid).freeTickets
        val globalSnap = loadGlobalResonance()
        if (isPlayerOnline(player)) {
            delay(260L)
        }
        if (isPlayerOnline(player)) {
            openResultMenu(
                player,
                DrawBatchSummary(
                    count = actualCount,
                    cost = cost,
                    ticketsUsed = ticketsUsed,
                    isFreeDraw = isFreeDraw,
                    totalMdcGained = totalMdc,
                    totalTicketsGained = totalTicketsGained,
                    newPity80 = newPity80,
                    newPity300 = newPity300,
                    balanceAfter = balanceAfter,
                    freeTicketsAfter = freeTicketsAfter,
                    globalSnapshot = globalSnap,
                    results = resolvedList,
                )
            )
        }
    } finally {
        drawingPlayers.remove(uid)
    }
}

// ---------------------------------------------------------------------------
// MenuV3 界面（大厅 / 5 页签图鉴 / 结算页）
// ---------------------------------------------------------------------------

private fun buildProgressBar(current: Int, limit: Int, fillTag: String = "[gold]", slots: Int = 10): String {
    val safeLimit = limit.coerceAtLeast(1)
    val filled = ((current.coerceIn(0, safeLimit).toFloat() / safeLimit.toFloat()) * slots).toInt().coerceIn(0, slots)
    val bar = buildString {
        append(fillTag)
        repeat(filled) { append('=') }
        append("[gray]")
        repeat(slots - filled) { append('-') }
        append("[]")
    }
    return "$bar [white]$current/$safeLimit"
}

private suspend fun openLotteryLobby(player: Player) {
    checkLotteryAccess(player)?.let { err ->
        player.sendMessage(err)
        return
    }
    val uid = PlayerData[player].id

    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = LOBBY_WIDTH
        optionHeight = 50f
        cellPad = 4f

        val balance = readMdcBalance(uid)
        val pState = loadPlayerState(uid)
        val globalSnap = loadGlobalResonance()
        val bannerReady = ensureBannerStreamed(player)
        unitEngine.ensureAuraTexturesStreamed(player)

        val limit80 = effectivePityLimit80()
        val limit300 = effectivePityLimit300()
        val globalLimit = effectiveGlobalResonanceLimit()
        val sCost = effectiveSingleCost()
        val tCost = effectiveTenCost()
        val skipAnim = skipAnimPrefs[uid] == true
        val globalUnits = unitEngine.activeScriptUnitCount()
        val globalUnitLimit = unitEngine.activeScriptUnitLimit()
        val myUnits = unitEngine.playerScriptUnitCount(uid)
        val myUnitLimit = unitEngine.playerScriptUnitLimit()
        val freeAvailable = pState.lastFreeDrawDate != todayDateKey()

        title = "抽奖大厅"

        if (bannerReady) {
            image("net-$BANNER_TEXTURE_NAME", 460f, 92f, placeholder = "whiteui", scaling = Scaling.fit)
        } else {
            accentBar("#ffd37f", 3f)
        }

        val freeTickets = pState.freeTickets
        val singleBtnLabel = if (freeTickets >= 1) "[green]单抽 · 免费(余${freeTickets})[]" else "[cyan]单抽 · $sCost MDC"
        val tenBtnLabel = when {
            freeTickets >= 10 -> "[green]十连 · 免费(余${freeTickets})[]"
            freeTickets > 0 -> {
                val remCost = (10 - freeTickets) * (tCost / 10).coerceAtLeast(1)
                "[gold]十连 · ${freeTickets}免+${remCost}MDC[]"
            }
            else -> "[gold]十连 · $tCost MDC"
        }

        panel("lotteryStats", background = "pane-solid", margin = 8f) {
            val isMobile = player.con?.mobile == true
            val summaryText = if (isMobile) {
                """
                |[gold]余额：[white]$balance MDC [gray]| [green]免费抽 [white]$freeTickets [gray]| [lightgray]单位 [white]$globalUnits/$globalUnitLimit
                |[gold]传说：${buildProgressBar(pState.pity80, limit80, "[gold]", 6)}  [red]超越：${buildProgressBar(pState.pity300, limit300, "[red]", 6)}
                |[red]全服池：${buildProgressBar(globalSnap.count, globalLimit, "[red]", 6)} [gold](满发3波红包)
                |[red]✦超越0.8% [gold]★传说3% [purple]◆史诗9.2% [cyan]●稀有32%
                """.trimMargin()
            } else {
                """
                |[gold]余额：[white]$balance MDC [gray]| [green]免费抽奖：[white]$freeTickets 次 [gray]| [lightgray]特化单位 [white]$globalUnits/$globalUnitLimit [gray](我 $myUnits/$myUnitLimit)
                |[gold]传说保底：${buildProgressBar(pState.pity80, limit80, "[gold]", 8)}  [red]超越大保底：${buildProgressBar(pState.pity300, limit300, "[red]", 8)}
                |[red]全服共享池：${buildProgressBar(globalSnap.count, globalLimit, "[red]", 10)} [gold](满发3波300-500红包)
                |[red]✦超越0.8%(必3选1) [gold]★传说3% [purple]◆史诗9.2% [cyan]●稀有32%
                """.trimMargin()
            }
            label(summaryText, align = "center", wrap = true)
        }

        accentBar("#ffd37f", 3f)

        column(2) {
            option(singleBtnLabel, icon = "play") {
                close()
                launch(Dispatchers.game) { performDraw(player, 1, isFreeDraw = false) }
            }
            option(tenBtnLabel, icon = "effect") {
                close()
                launch(Dispatchers.game) { performDraw(player, 10, isFreeDraw = false) }
            }
        }

        column(2) {
            option(
                if (freeAvailable) "[green]每日免费抽 · 剩余 1/1[]" else "[gray]每日免费抽 · 明日刷新[]",
                icon = "star"
            ) {
                if (freeAvailable) {
                    close()
                    launch(Dispatchers.game) { performDraw(player, 1, isFreeDraw = true) }
                } else {
                    player.sendMessage("[yellow]今日免费抽已使用，明天 00:00 自动刷新。")
                }
            }
            option("跳过演出：${if (skipAnim) "[green]开[]" else "[gray]关[]"}", icon = "refresh") {
                skipAnimPrefs[uid] = !skipAnim
                refresh()
            }
        }

        column(2) {
            option("概率与图鉴 (含协议)", icon = "book") {
                close()
                launch(Dispatchers.game) { openLotteryGuide(player) }
            }
            option("[gold]协议技能商店", icon = "box") {
                MenuNav.push(player, "返回抽奖大厅") {
                    launch(Dispatchers.game) { openLotteryLobby(player) }
                }
                close()
                launch(Dispatchers.game) { RootCommands.handleInput("/skillshop protocol", player, "/") }
            }
        }

        if (MenuNav.peek(player) != null) {
            option("返回上一页", icon = "left") {
                val navTarget = MenuNav.take(player)
                close()
                navTarget?.let { target ->
                    runCatching { target.action() }.onFailure {
                        logger.warning("[Lottery] 返回上一页失败: ${it.message}")
                    }
                }
            }
        }
    }.send().awaitWithTimeout(MENU_TIMEOUT_SECONDS.seconds)
}

private fun formatGuideRulesText(): String {
    val sCost = effectiveSingleCost()
    val tCost = effectiveTenCost()
    val limit80 = effectivePityLimit80()
    val limit300 = effectivePityLimit300()
    val globalLimit = effectiveGlobalResonanceLimit()
    val transBonus = effectiveGlobalTranscendentBonus()
    val globalUnitLimit = unitEngine.activeScriptUnitLimit()
    val perPlayerLimit = unitEngine.playerScriptUnitLimit()
    return """
        |[gold]=== 基础规则与每日免费抽 ===
        |[white]• 消耗：[cyan]单抽 $sCost MDC[white] / [gold]十连 $tCost MDC[white]（十连 9 折；持有[green]免费抽奖次数[white]时优先抵扣）
        |[white]• [green]每日免费抽[white]：已登录且资历 ≥ 2 级每日免费 1 抽，史诗/传说/超越概率降至正常池 1/3（史诗 3.07% / 传说 1.00% / 超越 0.27%）；计入个人 80/300 保底，[orange]不计入全服 300 抽共享池[white]。
        |[white]• [cyan]MDC 产出规则[white]：仅[cyan]稀有[white]档位产出 MDC，且抽奖获得的 MDC [orange]仅计入当前余额，不增加累计 MDC[white]。
        |[white]• 地图限制：PVP、@noSkills、@pure、@pureNoLevel3Skills 禁用；沙盒/编辑正常开放。
        |
        |[gold]=== 五档公示概率（严格独立随机）===
        |[red]✦ 超越（0.8%）：[white]100% 必触发超越协议技能 3 选 1（6 项超越协议优先未拥有，集齐折算 +$TRANSCENDENT_REWARD_TICKETS 次免费抽）
        |[gold]★ 传说（3.0%）：[lightgray]5 模块限时 180s T5 单位（1.50%） · 传说协议技能（1.05%，集齐折算 +$LEGENDARY_REWARD_TICKETS 次免费抽） · +$LEGENDARY_REWARD_TICKETS 次免费抽（0.45%）
        |[purple]◆ 史诗（9.2%）：[lightgray]3 模块招牌/随机 T4 单位（9.20%）
        |[cyan]● 稀有（32.0%）：[lightgray]3 模块特色 T3 单位（17.0%） · 混沌枪膛 12s（7.0%） · +50 MDC（8.0%）
        |[white]○ 普通（55.0%）：[lightgray]幸运冷笑话（35%） · 超频护盾 25s（11%） · 战地急救（9%）
        |
        |[gold]=== 3 选 1 弹窗与三层保底 ===
        |[white]• [cyan]战术 3 选 1[white]：稀有 15% / 史诗 20% / 传说 25% / 超越 100% 触发；20 秒内自选 1 项，超时自动随机发 1 项。
        |[white]• [gold]80 抽个人传说保底[white]：第 [gold]$limit80[white] 抽必出传说及以上（出金重置 80，不重置 300）。
        |[white]• [red]300 抽个人超越大保底[white]：第 [red]$limit300[white] 抽必出超越协议 3 选 1（提前出红同时重置 300 与 80）。
        |[white]• [red]全服共享 $globalLimit 抽保底[white]：仅实际消耗 MDC 的付费抽共同累积（付费出超越额外 [gold]+$transBonus 抽[white]），满 $globalLimit 抽分 3 波发放 [gold]300~500 MDC[white] 系统红包，所有已登录玩家 [cyan]/grab <ID>[white] 即可领！
        |[white]• [orange]容量与折算[white]：全场特化上限 [white]$globalUnitLimit[white]（单人 [white]$perPlayerLimit[white]）；T3/混沌无法生效折算 +$FALLBACK_MDC_T3 MDC，T4 满员降级常规强化，T5 满员/无法投放折算 +$FALLBACK_TICKETS_T5 次免费抽。
    """.trimMargin()
}

private fun formatGuideProtocolsText(ownedCodes: Set<String>): String {
    val all = runCatching { skillShop.allProtocolSkills() }.getOrDefault(emptyList())
    if (all.isEmpty()) return "[gray]暂无已注册协议技能。"
    val trans = all.filter { it.tier == "transcendent" }
    val leg = all.filter { it.tier == "legendary" }
    return buildString {
        append("[red]=== 超越级协议技能（0.8% / 300抽大保底必出 3 选 1）===")
        append("\n[gray]全部协议与 /skillshop 商店高价直购互通，解锁后在 /skill shop 协议分区使用（需资历2级）。")
        trans.forEach { p ->
            val owned = p.code in ownedCodes
            val tag = if (owned) " [green][已解锁][]" else " [gray][未解锁][]"
            append("\n\n[red]✦ ${p.plainName}[]$tag  [gold]商店直购 ${p.buyPrice} MDC")
            append("\n[white]  效果：${p.description}")
            append("\n[gray]  规则：${p.ruleText}")
        }
        append("\n\n[gold]=== 传说级协议技能（3.0% 传说池 / 80抽保底可出）===")
        leg.forEach { p ->
            val owned = p.code in ownedCodes
            val tag = if (owned) " [green][已解锁][]" else " [gray][未解锁][]"
            append("\n\n[gold]★ ${p.plainName}[]$tag  [gold]商店直购 ${p.buyPrice} MDC")
            append("\n[white]  效果：${p.description}")
            append("\n[gray]  规则：${p.ruleText}")
        }
    }
}

private fun formatModuleListByKind(modules: List<SkillsLotteryUnits.ModuleInfo>, kindTitle: String): String {
    if (modules.isEmpty()) return "[gray]暂无已注册${kindTitle}模块信息。"
    val grouped = listOf(
        Triple(SkillsLotteryUnits.ModuleTier.LEGENDARY, "[gold]=== 传说$kindTitle（T4≤1 · T5 1~2）===", "[gold]"),
        Triple(SkillsLotteryUnits.ModuleTier.EPIC, "[purple]=== 史诗$kindTitle（T3 至多1个 / T4·T5 可组合）===", "[purple]"),
        Triple(SkillsLotteryUnits.ModuleTier.COMMON, "[white]=== 普通$kindTitle（全阶通用）===", "[white]"),
    )
    return buildString {
        grouped.forEachIndexed { idx, (tier, header, color) ->
            val list = modules.filter { it.tier == tier }
            if (list.isEmpty()) return@forEachIndexed
            if (idx > 0 && isNotEmpty()) append("\n\n")
            append(header)
            list.forEach { m ->
                val engineTag = if (m.needsScript) "[cyan][主动]" else "[gray][强化]"
                append("\n$color• ${m.name}[] $engineTag [lightgray]${m.roleDesc}")
                append("\n[gray]  ${m.desc}")
            }
        }
    }
}

private fun formatGuideAbilityModulesText(): String {
    val modules = runCatching { unitEngine.abilityModuleInfos() }.getOrDefault(emptyList())
    return formatModuleListByKind(modules, "能力模块")
}

private fun formatGuideWeaponModulesText(): String {
    val modules = runCatching { unitEngine.weaponModuleInfos() }.getOrDefault(emptyList())
    return formatModuleListByKind(modules, "武器模块")
}

private fun formatGuideSignaturesText(): String {
    val presets = runCatching { unitEngine.allSignaturePresets() }.getOrDefault(emptyList())
    if (presets.isEmpty()) return "[gray]暂无招牌单位预设。"
    val sorted = presets.sortedByDescending { it.tier }
    return buildString {
        append("[gold]=== 招牌特化单位一览（共 ${presets.size} 台）===")
        append("\n[gray]抽取对应阶位单位时有 35% 概率直接召唤以下定型招牌机，自带专属发光法阵与协同模块。")
        sorted.forEach { p ->
            val tierColor = when (p.tier) {
                5 -> "[gold]"
                4 -> "[purple]"
                else -> "[cyan]"
            }
            val timed = if (p.timedSeconds > 0) " [yellow]限时${p.timedSeconds}s" else ""
            val abilText = if (p.abilityNames.isNotEmpty()) p.abilityNames.joinToString(" · ") else "无"
            val wpnText = if (p.weaponNames.isNotEmpty()) p.weaponNames.joinToString(" · ") else "无"
            append("\n\n$tierColor★ [T${p.tier}] ${p.name}[] [white](${p.unitCnName})$timed")
            append("\n[cyan]  搭载能力：[white]$abilText  [orange]|  搭载武器：[white]$wpnText")
            append("\n[gray]  ${p.summary}")
        }
    }
}

private suspend fun openLotteryGuide(player: Player) {
    val uid = PlayerData[player].id
    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = GUIDE_WIDTH
        optionHeight = 46f
        cellPad = 4f

        var tab by stateKey(0, keyPrefix = "lotteryGuideTab")
        title = "概率、协议与模块图鉴"

        column(5) {
            option(if (tab == 0) "[gold]▶ 概率[]" else "[lightgray]概率规则") {
                tab = 0
                refresh()
            }
            option(if (tab == 1) "[red]▶ 协议[]" else "[lightgray]协议技能") {
                tab = 1
                refresh()
            }
            option(if (tab == 2) "[cyan]▶ 能力[]" else "[lightgray]能力模块") {
                tab = 2
                refresh()
            }
            option(if (tab == 3) "[orange]▶ 武器[]" else "[lightgray]武器模块") {
                tab = 3
                refresh()
            }
            option(if (tab == 4) "[purple]▶ 招牌[]" else "[lightgray]招牌单位") {
                tab = 4
                refresh()
            }
        }

        val barHex = when (tab) {
            1 -> "#ff4d5a"
            2 -> "#5ce1e6"
            3 -> "#ff9f5a"
            4 -> "#c084fc"
            else -> "#ffd37f"
        }
        accentBar(barHex, 3f)

        val ownedProtocols = withContext(Dispatchers.IO) {
            runCatching {
                skillShop.allProtocolSkills().filter { skillShop.isProtocolSkillOwned(uid, it.code) }.map { it.code }.toSet()
            }.getOrDefault(emptySet())
        }
        val bodyText = when (tab) {
            1 -> formatGuideProtocolsText(ownedProtocols)
            2 -> formatGuideAbilityModulesText()
            3 -> formatGuideWeaponModulesText()
            4 -> formatGuideSignaturesText()
            else -> formatGuideRulesText()
        }
        pane("lotteryGuidePane", 350f) {
            label(bodyText, align = "left", wrap = true)
        }

        option("返回抽奖大厅", icon = "left") {
            close()
            launch(Dispatchers.game) { openLotteryLobby(player) }
        }
    }.send().awaitWithTimeout(MENU_TIMEOUT_SECONDS.seconds)
}

private fun resultHeadline(best: LotteryQuality): String = when (best) {
    LotteryQuality.TRANSCENDENT -> "[red]✦✦ 超越天启！红光降世！✦✦"
    LotteryQuality.LEGENDARY -> "[gold]★ 金光降临！天选欧皇！"
    LotteryQuality.EPIC -> "[purple]◆ 紫气东来！高阶出货！"
    LotteryQuality.RARE -> "[cyan]● 稀有入列！战力升级！"
    LotteryQuality.COMMON -> "[lightgray]○ 小试牛刀，下次必出金！"
}

private fun formatResultEntries(results: List<ResolvedDraw>): String {
    val sorted = results.sortedWith(
        compareByDescending<ResolvedDraw> { it.quality.rank }.thenBy { it.roll.index }
    )
    return buildString {
        sorted.forEachIndexed { idx, item ->
            if (idx > 0) append("\n")
            val tags = buildString {
                if (item.roll.isHardPity300) append(" [red][300抽保底]")
                else if (item.roll.isHardPity80) append(" [yellow][80抽保底]")
                if (item.roll.isTenGuarantee) append(" [purple][十连保底]")
                if (item.chosenFromBox) append(" [cyan][三选一]")
                if (item.isFallback) append(" [orange][折算补偿]")
            }
            append("${item.quality.colorTag}${item.quality.badge} [${item.quality.label}] ${item.title}[]$tags")
            if (item.detail.isNotBlank()) {
                append("\n[gray]  └ ${item.detail}")
            }
            if (!item.joke.isNullOrBlank()) {
                append("\n[lightgray]  「${item.joke}」")
            }
        }
    }
}

private suspend fun openResultMenu(player: Player, summary: DrawBatchSummary) {
    val best = summary.results.maxOfOrNull { it.quality } ?: LotteryQuality.COMMON
    val limit80 = effectivePityLimit80()
    val limit300 = effectivePityLimit300()
    val globalLimit = effectiveGlobalResonanceLimit()
    val sCost = effectiveSingleCost()
    val tCost = effectiveTenCost()

    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = RESULT_WIDTH
        optionHeight = 48f
        cellPad = 4f

        title = if (summary.isFreeDraw) "每日免费抽结果" else "抽奖结果"

        panel("lotteryResultHeader", background = "pane-solid", margin = 8f) {
            val costText = when {
                summary.isFreeDraw -> "[green]每日免费"
                summary.ticketsUsed > 0 && summary.cost > 0 -> "[green]${summary.ticketsUsed}免[white]+${summary.cost}MDC"
                summary.ticketsUsed > 0 -> "[green]${summary.ticketsUsed}次免费抽"
                else -> "[white]${summary.cost} MDC"
            }
            val gainParts = buildList {
                if (summary.totalMdcGained > 0) add("[green]+${summary.totalMdcGained} MDC")
                if (summary.totalTicketsGained > 0) add("[cyan]+${summary.totalTicketsGained} 免费抽")
            }
            val gainText = if (gainParts.isNotEmpty()) gainParts.joinToString(" ") else "[gray]无额外返还"
            val headerText = """
                |${resultHeadline(best)}
                |[gray]消耗 $costText [gray]| $gainText [gray]| [gold]余 [white]${summary.balanceAfter} [green](${summary.freeTicketsAfter}免)
                |[gold]传说保底 [white]${summary.newPity80}/$limit80  [gray]|  [red]超越保底 [white]${summary.newPity300}/$limit300  [gray]|  [red]全服池 [white]${summary.globalSnapshot.count}/$globalLimit
            """.trimMargin()
            label(headerText, align = "center", wrap = true)
        }

        accentBar(best.accentHex, 3f)

        pane("lotteryResultPane", 280f) {
            label(formatResultEntries(summary.results), align = "left", wrap = true)
        }

        val freeTicketsNow = summary.freeTicketsAfter
        val againSingleLabel = if (freeTicketsNow >= 1) "[green]再抽 · 免费(${freeTicketsNow})[]" else "[cyan]再抽一次 · $sCost"
        val againTenLabel = when {
            freeTicketsNow >= 10 -> "[green]十连 · 免费(${freeTicketsNow})[]"
            freeTicketsNow > 0 -> {
                val remCost = (10 - freeTicketsNow) * (tCost / 10).coerceAtLeast(1)
                "[gold]十连 · ${freeTicketsNow}免+${remCost}[]"
            }
            else -> "[gold]再来十连 · $tCost"
        }
        column(2) {
            option(againSingleLabel, icon = "play") {
                close()
                launch(Dispatchers.game) { performDraw(player, 1, isFreeDraw = false) }
            }
            option(againTenLabel, icon = "effect") {
                close()
                launch(Dispatchers.game) { performDraw(player, 10, isFreeDraw = false) }
            }
        }

        option("返回抽奖大厅", icon = "left") {
            close()
            launch(Dispatchers.game) { openLotteryLobby(player) }
        }
    }.send().awaitWithTimeout(MENU_TIMEOUT_SECONDS.seconds)
}

// ---------------------------------------------------------------------------
// 生命周期与事件监听
// ---------------------------------------------------------------------------

listen<EventType.ResetEvent> {
    bannerSentGen.clear()
}

listen<EventType.WorldLoadEvent> {
    // 客户端换图时 DataImagePacker.unload() 会清空 net-lottery_banner，延迟 1.5s 主动补推
    bannerSentGen.clear()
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
    // /sync 或世界重同步后客户端会清空 net-lottery_banner，清除发送缓存以便下次打开抽奖大厅自动重推
    event.player.con?.let { bannerSentGen.remove(it) }
}

listen<EventType.PlayerLeave> { event ->
    event.player.con?.let { bannerSentGen.remove(it) }
    skipAnimPrefs.remove(PlayerData[event.player].id)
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
            visible = { skillsCore.levelOrder(it) >= skillsCore.requiredOrder("2") },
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
    drawingPlayers.clear()
    bannerSentGen.clear()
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
                        |[cyan]协议技能库：[white]$protoCount 项  [cyan]横幅贴图：[white]$bannerInfo [gray](已下发 ${bannerSentGen.size})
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
