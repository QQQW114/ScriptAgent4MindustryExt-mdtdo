@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("wayzer/user/trustLevel", "信任等级与账号主体")
@file:Depends("wayzer/user/seniorityLevel", "资历等级准入门槛")
@file:Depends("wayzer/user/trustPoint", "MDC钱包与缓存同步")
@file:Depends("wayzer/user/riskAgreement", "扩展玩法18+授权协议")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能状态")
@file:Depends("wayzer/maps", "对局结束与换图生命周期")
@file:Depends("coreMindustry/menu", "MenuV4交易界面")

package wayzer.user

import arc.util.Scaling
import cf.wayzer.scriptAgent.Event
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.with
import coreMindustry.lib.GridTier
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Result
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.progressBar
import coreMindustry.lib.responsiveGrid
import coreMindustry.lib.responsiveListColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.game.EventType
import mindustry.game.Gamemode
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.MapManager
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.ForumPostCreatedEvent
import wayzer.lib.LotteryDrawnEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.PlayerLikedEvent
import wayzer.lib.PlayerRecognizedEvent
import wayzer.lib.RandomFormChangedEvent
import wayzer.lib.ShopPurchaseEvent
import wayzer.lib.isDatabaseFeatureEnabled
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val trustLevel = contextScript<TrustLevel>()
private val seniorityLevel = contextScript<SeniorityLevel>()
private val trustPoint = contextScript<TrustPoint>()
private val riskAgreement = contextScript<RiskAgreement>()

// ==================== 配色常量（全服统一红涨绿跌） ====================
private val COLOR_UP = MenuV4Theme.DANGER       // #e55454 红涨
private val COLOR_DOWN = MenuV4Theme.SUCCESS    // #38d667 绿跌
private val COLOR_FLAT = MenuV4Theme.TEXT_MUTED // #7e8796 持平

private val QUOTA_WINDOW_SECONDS = 18_000L // 5 小时滑动窗口
private val DAY_SECONDS = 86_400L
private val WEEK_SECONDS = 7L * 86_400L
private val MONTH_SECONDS = 30L * 86_400L
private val MAX_BARS_RETAINED = 24
private val MAX_DRAW_QUEUE = 24
private val MIN_LEVERAGE_MARGIN_MDC = 10L
private val MIN_PRICE_MILLI = 1_000L

private val TIME_FMT_SHORT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(MdtStorage.SHANGHAI_ZONE)

// ==================== 可调配置项（适配 main / mdc-do 差异化调参） ====================
private val pulseIntervalSeconds by config.key(180, "行情脉冲推进间隔(秒，默认180=3分钟)")
private val effectiveRoundMinutes by config.key(15, "触发一次战局大事件所需的累计有效对局时长(分钟)")
private val dailyPoolFloorMdc by config.key(300L, "全服共享水池每日00:00保底余额(MDC)")
private val poolRefillRatioPct by config.key(40, "股市回收资金注入全服水池比例(百分比，其余永久销毁)")
private val poolLowThresholdMdc by config.key(1000L, "全服水池低水位控水阈值(MDC)")
private val requiredSeniorityLevel by config.key(0, "模拟盘交易最低资历等级(默认0即已登录即可)")
private val pvpMarketHalted by config.key(true, "PvP模式是否自动休市停盘")
private val enableGlobalBroadcast by config.key(false, "是否允许向全服公屏广播模拟盘大事件(默认关闭)")
private val goMonthlyMdc by config.key(500L, "AI套餐 Go 月卡价格(MDC)")
private val plusMonthlyMdc by config.key(1000L, "AI套餐 Plus 月卡价格(MDC)")
private val proMinAssetMdc by config.key(4000L, "AI套餐 Pro 最低全口径总资产门槛(MDC)")
private val proMinMonthlyMdc by config.key(1500L, "AI套餐 Pro 月卡保底价格(MDC)")
private val ultraMinAssetMdc by config.key(6000L, "AI套餐 Ultra 最低全口径总资产门槛(MDC)")
private val ultraMinMonthlyMdc by config.key(2250L, "AI套餐 Ultra 月卡保底价格(MDC)")
private val ultraRegretMaxRefundMdc by config.key(15000L, "AI套餐 Ultra 后悔卡单次返还封顶(MDC)")
private val regretWindowSeconds by config.key(600L, "后悔卡有效窗口期(秒，默认600=10分钟)")
private val ultraMaxPaidRegretPerCycle by config.key(0, "AI套餐 Ultra 每周期临时加购后悔卡上限(0为不限)")

// ==================== 枚举与数据模型 ====================
private enum class MarketStatus(val code: String, val label: String, val colorHex: String) {
    OPEN("OPEN", "开市交易", MenuV4Theme.SUCCESS),
    HALTED_PVP("HALTED_PVP", "PvP休市", MenuV4Theme.DANGER),
    HALTED_SANDBOX("HALTED_SANDBOX", "沙盒休市", MenuV4Theme.WARNING),
    CLOSED_ADMIN("CLOSED_ADMIN", "管理停用(仅退场)", MenuV4Theme.TEXT_MUTED),
}

private enum class StockPlanTier(
    val code: String,
    val label: String,
    val order: Int,
    val transferCap5h: Long,
    val tradeCap5h: Long,
    val maxLeverage: Int,
    val maxMarginMdc: Long,
    val maxConcurrentOpen: Int,
    val colorHex: String,
    val regretRates: Triple<BigDecimal, BigDecimal, BigDecimal>?,
    val regretCapBaseMdc: Long,
    val paidRegretLimit: Int, // <=0 不限或不可用
) {
    FREE(
        code = "FREE",
        label = "Free",
        order = 0,
        transferCap5h = 300L,
        tradeCap5h = 600L,
        maxLeverage = 0,
        maxMarginMdc = 0L,
        maxConcurrentOpen = 0,
        colorHex = MenuV4Theme.TEXT_MUTED,
        regretRates = null,
        regretCapBaseMdc = 0L,
        paidRegretLimit = 0,
    ),
    GO(
        code = "GO",
        label = "Go",
        order = 1,
        transferCap5h = 1_500L,
        tradeCap5h = 3_000L,
        maxLeverage = 5,
        maxMarginMdc = 500L,
        maxConcurrentOpen = 1,
        colorHex = MenuV4Theme.INFO,
        regretRates = null,
        regretCapBaseMdc = 0L,
        paidRegretLimit = 0,
    ),
    PLUS(
        code = "PLUS",
        label = "Plus",
        order = 2,
        transferCap5h = 4_000L,
        tradeCap5h = 8_000L,
        maxLeverage = 20,
        maxMarginMdc = 2_000L,
        maxConcurrentOpen = 2,
        colorHex = MenuV4Theme.ACCENT,
        regretRates = Triple(BigDecimal("0.30"), BigDecimal("0.10"), BigDecimal("0.01")),
        regretCapBaseMdc = 5_000L,
        paidRegretLimit = 2,
    ),
    PRO(
        code = "PRO",
        label = "Pro",
        order = 3,
        transferCap5h = 12_000L,
        tradeCap5h = 25_000L,
        maxLeverage = 50,
        maxMarginMdc = 5_000L,
        maxConcurrentOpen = 2,
        colorHex = MenuV4Theme.EPIC,
        regretRates = Triple(BigDecimal("0.606"), BigDecimal("0.18"), BigDecimal("0.02")),
        regretCapBaseMdc = 10_000L,
        paidRegretLimit = 2,
    ),
    ULTRA(
        code = "ULTRA",
        label = "Ultra",
        order = 4,
        transferCap5h = 40_000L,
        tradeCap5h = 100_000L,
        maxLeverage = 100,
        maxMarginMdc = 20_000L,
        maxConcurrentOpen = 3,
        colorHex = MenuV4Theme.WARNING,
        regretRates = Triple(BigDecimal("0.91"), BigDecimal("0.25"), BigDecimal("0.03")),
        regretCapBaseMdc = 15_000L,
        paidRegretLimit = 0,
    );

    companion object {
        fun fromCode(raw: String?): StockPlanTier {
            val norm = raw?.trim()?.uppercase().orEmpty()
            return values().firstOrNull { it.code == norm } ?: FREE
        }
    }
}

private fun StockPlanTier.regretCapMdc(): Long =
    if (this == StockPlanTier.ULTRA) ultraRegretMaxRefundMdc.coerceAtLeast(1_000L) else regretCapBaseMdc

private fun StockPlanTier.effectivePaidRegretLimit(): Int = when (this) {
    StockPlanTier.PLUS, StockPlanTier.PRO -> paidRegretLimit
    StockPlanTier.ULTRA -> ultraMaxPaidRegretPerCycle.coerceAtLeast(0)
    else -> 0
}

private enum class StockPlanCycle(val code: String, val label: String, val durationSeconds: Long) {
    DAY("DAY", "日卡(1天)", 86_400L),
    WEEK("WEEK", "周卡(7天)", 7L * 86_400L),
    MONTH("MONTH", "月卡(30天)", 30L * 86_400L);

    companion object {
        fun fromCode(raw: String?): StockPlanCycle? {
            val norm = raw?.trim()?.uppercase().orEmpty()
            return values().firstOrNull { it.code == norm }
        }
    }
}

private enum class SymbolStyle {
    ENTRY_GENTLE,
    ENTRY_LIVELY,
    MID_STEADY,
    MID_VOLATILE,
    HIGH_SLOW_UP,
    PRO_HARDCORE,
    ULTRA_FOMO,
    ULTRA_ROLLER,
}

private data class StockV2SymbolSpec(
    val symbol: String,
    val name: String,
    val tierRequired: StockPlanTier,
    val basePriceMilli: Long,
    val maxHoldingShares: Long,
    val sigmaMin: Double,
    val sigmaMax: Double,
    val wickFactor: Double,
    val style: SymbolStyle,
    val themeTag: String,
    val driverDesc: String,
)

private data class StockV2EventScript(
    val symbol: String,
    val minBps: Int,
    val maxBps: Int,
    val headline: String,
)

private data class StockV2Bar(
    val pulseSeq: Long,
    val openMilli: Long,
    val highMilli: Long,
    val lowMilli: Long,
    val closeMilli: Long,
)

private data class StockV2DrawToken(
    val raw: String,
    val isAbs: Boolean,
    val value: Long, // pct: bps, abs: milli
    val isSpike: Boolean = false,
) {
    fun displayLabel(): String = if (isAbs) {
        "@${formatPrice(value)}"
    } else {
        val pct = value / 100.0
        val sign = if (value >= 0L) "+" else ""
        String.format(Locale.ROOT, "%s%.1f%%%s", sign, pct, if (isSpike) "针" else "")
    }
}

private data class StockV2PlanPriceQuote(
    val tier: StockPlanTier,
    val minNetWorthMdc: Long,
    val eligible: Boolean,
    val dayPriceMdc: Long,
    val weekPriceMdc: Long,
    val monthPriceMdc: Long,
) {
    fun priceFor(cycle: StockPlanCycle): Long = when (cycle) {
        StockPlanCycle.DAY -> dayPriceMdc
        StockPlanCycle.WEEK -> weekPriceMdc
        StockPlanCycle.MONTH -> monthPriceMdc
    }
}

private data class StockV2QuotaUsage(
    val used: Long,
    val cap: Long,
    val remaining: Long,
    val nextReleaseSec: Long,
) {
    val ratio: Float get() = if (cap <= 0L) 1f else (used.toDouble() / cap.toDouble()).toFloat().coerceIn(0f, 1f)
}

private data class StockV2PlayerUiContext(
    val authed: Boolean,
    val uid: String,
    val eligible: Boolean,
    val ineligibleReason: String,
    val isCoreAdmin: Boolean,
    val alertSubscribed: Boolean,
    val snapshot: MdtStorage.StockV2PlayerSnapshot?,
    val effectiveTier: StockPlanTier,
    val netWorthMdc: Long,
    val holdingsValueMdc: Long,
    val openMarginMdc: Long,
    val walletAvailableMdc: Long,
    val transferQuota: StockV2QuotaUsage,
    val tradeQuota: StockV2QuotaUsage,
    val planPrices: Map<StockPlanTier, StockV2PlanPriceQuote>,
    val remainingPlanSeconds: Long,
    val canRenewMonth: Boolean,
)

private data class StockV2RegretPreview(
    val eligible: Boolean,
    val reason: String,
    val orderLossMdc: Long,
    val recentPositiveGain5h: Long,
    val eligibleLossMdc: Long,
    val refundMdc: Long,
    val usePaidCard: Boolean,
    val cardPriceMdc: Long,
    val remainingWindowSec: Long,
    val invertedBlocked: Boolean,
)

private data class StockV2LeveragePreview(
    val symbol: String,
    val side: String,
    val leverage: Int,
    val marginMdc: Long,
    val entryPriceMilli: Long,
    val liqPriceMilli: Long,
    val liqDistancePct: Double,
    val maxPulses: Long,
    val takeProfitPct: Int,
    val stopLossPct: Int,
)

private data class StockV2FeedEvent(
    val type: String, // EVENT / LIQ
    val pulse: Long,
    val symbol: String,
    val text: String,
    val leverage: Int = 0,
    val margin: Long = 0L,
)

private data class StockV2ActionResult(
    val ok: Boolean,
    val message: String,
    val highlightRefund: Long = 0L,
)

// ==================== 8 只分层标的种子配置（§C2） ====================
private val SYMBOL_SPECS: List<StockV2SymbolSpec> = listOf(
    StockV2SymbolSpec(
        symbol = "TI00",
        name = "缺钛新材",
        tierRequired = StockPlanTier.FREE,
        basePriceMilli = 12_000L,
        maxHoldingShares = 30L,
        sigmaMin = 0.015,
        sigmaMax = 0.040,
        wickFactor = 0.5,
        style = SymbolStyle.ENTRY_GENTLE,
        themeTag = "入门温和",
        driverDesc = "受在线人数与波次推进极低微扰(±1.0%)",
    ),
    StockV2SymbolSpec(
        symbol = "NEKO",
        name = "猫娘智算",
        tierRequired = StockPlanTier.FREE,
        basePriceMilli = 25_000L,
        maxHoldingShares = 20L,
        sigmaMin = 0.020,
        sigmaMax = 0.050,
        wickFactor = 0.5,
        style = SymbolStyle.ENTRY_LIVELY,
        themeTag = "入门活泼",
        driverDesc = "受抽奖/点赞/发帖/形态切换微扰(猫娘×2，±1.2%)",
    ),
    StockV2SymbolSpec(
        symbol = "KRMI",
        name = "久留美数科",
        tierRequired = StockPlanTier.GO,
        basePriceMilli = 80_000L,
        maxHoldingShares = 25L,
        sigmaMin = 0.025,
        sigmaMax = 0.065,
        wickFactor = 0.8,
        style = SymbolStyle.MID_STEADY,
        themeTag = "中盘稳健",
        driverDesc = "受今日签到统计极低微扰(±1.2%)",
    ),
    StockV2SymbolSpec(
        symbol = "HYBD",
        name = "杂交微电",
        tierRequired = StockPlanTier.GO,
        basePriceMilli = 140_000L,
        maxHoldingShares = 20L,
        sigmaMin = 0.030,
        sigmaMax = 0.070,
        wickFactor = 0.8,
        style = SymbolStyle.MID_VOLATILE,
        themeTag = "中盘高波",
        driverDesc = "商店购买与单位战损放大随机方向振幅",
    ),
    StockV2SymbolSpec(
        symbol = "GPTX",
        name = "嘉豪云算",
        tierRequired = StockPlanTier.PLUS,
        basePriceMilli = 280_000L,
        maxHoldingShares = 30L,
        sigmaMin = 0.040,
        sigmaMax = 0.090,
        wickFactor = 1.1,
        style = SymbolStyle.HIGH_SLOW_UP,
        themeTag = "缓涨急跌",
        driverDesc = "社区活跃增量触发随机方向剧烈震荡",
    ),
    StockV2SymbolSpec(
        symbol = "ANUK",
        name = "Anuke 半导体",
        tierRequired = StockPlanTier.PRO,
        basePriceMilli = 450_000L,
        maxHoldingShares = 40L,
        sigmaMin = 0.040,
        sigmaMax = 0.100,
        wickFactor = 1.1,
        style = SymbolStyle.PRO_HARDCORE,
        themeTag = "硬核高波",
        driverDesc = "高阶建筑净增减触发随机方向波动",
    ),
    StockV2SymbolSpec(
        symbol = "SING",
        name = "奇点算力控股",
        tierRequired = StockPlanTier.ULTRA,
        basePriceMilli = 680_000L,
        maxHoldingShares = 60L,
        sigmaMin = 0.060,
        sigmaMax = 0.150,
        wickFactor = 1.6,
        style = SymbolStyle.ULTRA_FOMO,
        themeTag = "Ultra妖股",
        driverDesc = "25%概率暴拉诱多 + 高频回撤 + 水池控水",
    ),
    StockV2SymbolSpec(
        symbol = "THOR",
        name = "钍核超算光电",
        tierRequired = StockPlanTier.ULTRA,
        basePriceMilli = 999_000L,
        maxHoldingShares = 60L,
        sigmaMin = 0.080,
        sigmaMax = 0.220,
        wickFactor = 1.6,
        style = SymbolStyle.ULTRA_ROLLER,
        themeTag = "Ultra过山车",
        driverDesc = "极端双面宽插针过山车 + 水池控水",
    ),
)

private val SYMBOL_SPEC_MAP: Map<String, StockV2SymbolSpec> = SYMBOL_SPECS.associateBy { it.symbol }

private val DEFAULT_SYMBOL_SEEDS: List<MdtStorage.StockV2SymbolSeed> = SYMBOL_SPECS.map {
    MdtStorage.StockV2SymbolSeed(
        symbol = it.symbol,
        name = it.name,
        tierRequired = it.tierRequired.code,
        basePriceMilli = it.basePriceMilli,
    )
}

private val HIGH_TIER_BLOCKS: Set<String> = setOf(
    "impact-reactor",
    "thorium-reactor",
    "overdrive-dome",
    "surge-smelter",
    "phase-weaver",
    "foreshadow",
    "meltdown",
    "spectre",
    "launch-pad",
)

// ==================== 内置 24 条 MDT 梗大事件剧本库 ====================
private val EVENT_SCRIPTS: List<StockV2EventScript> = listOf(
    // TI00 缺钛新材
    StockV2EventScript("TI00", 350, 750, "前线刚发现一整片露天钛矿，缺钛新材盘中喜提小阳线"),
    StockV2EventScript("TI00", -700, -320, "新人把全图唯一钛钻头拆去改硅厂，缺钛新材应声回落"),
    StockV2EventScript("TI00", 300, 620, "全服齐刷刷把灰传送带换成钛带，缺钛新材订单排到下局"),
    // NEKO 猫娘智算
    StockV2EventScript("NEKO", 400, 880, "今晚抽中猫娘形态的指挥官扎堆，猫娘智算算力情绪爆棚"),
    StockV2EventScript("NEKO", -780, -350, "猫娘智算服务器被一记喵呜声震断供电，股价短线跳水"),
    StockV2EventScript("NEKO", 320, 700, "社区论坛一夜涌现十篇晒图热帖，猫娘智算热度再创新高"),
    // KRMI 久留美数科
    StockV2EventScript("KRMI", 350, 780, "今日久留美签到打卡人气爆满，久留美数科稳步走强"),
    StockV2EventScript("KRMI", -800, -380, "久留美数科宣布“下次一定发暴击”，失望情绪引发抛压"),
    StockV2EventScript("KRMI", 300, 650, "刻刻帝回溯了早盘低点数据，久留美数科顺势翻红"),
    // HYBD 杂交微电
    StockV2EventScript("HYBD", 420, 950, "实验室意外拼出超高性价比杂交蓝图，杂交微电放量拉升"),
    StockV2EventScript("HYBD", -920, -400, "前线杂交大队撞进灭绝射程全军覆没，杂交微电剧烈下挫"),
    StockV2EventScript("HYBD", -650, 650, "技能商店突发抢购潮，杂交微电多空激战大幅震荡"),
    // GPTX 嘉豪云算
    StockV2EventScript("GPTX", 450, 1020, "嘉豪云算宣称模型已学会自动修漏硅，资金蜂拥追捧"),
    StockV2EventScript("GPTX", -1050, -480, "嘉豪云算在关键波次触发限流提示，股价遭遇急跌砸盘"),
    StockV2EventScript("GPTX", -820, 820, "嘉豪云算发布深夜神秘预告，盘面多空互搏波动陡增"),
    // ANUK 半导体
    StockV2EventScript("ANUK", 480, 1050, "核心旁顺利拍下两座超速穹顶，Anuke 半导体强势走高"),
    StockV2EventScript("ANUK", -1080, -460, "传闻新版本又要削弱最爱炮塔，Anuke 半导体应声跳水"),
    StockV2EventScript("ANUK", 360, 840, "前线连夜补齐预示者与合金熔炉，Anuke 半导体产能拉满"),
    // SING 奇点算力控股
    StockV2EventScript("SING", 650, 1200, "奇点算力控股疑似提前迎来奇点时刻，盘面暴力拉升诱多"),
    StockV2EventScript("SING", -1200, -600, "奇点算力控股获利盘集中砸盘，高位追涨资金瞬间被埋"),
    StockV2EventScript("SING", -950, 980, "奇点算力控股突然出现巨幅多空插针，全场神经紧绷"),
    // THOR 钍核超算光电
    StockV2EventScript("THOR", 680, 1200, "双冷冻液满载运行零告警，钍核超算光电飙出冲天大阳"),
    StockV2EventScript("THOR", -1200, -680, "警报！有人把冷冻液管误接成了钛矿带，钍核超算光电熔毁跳水"),
    StockV2EventScript("THOR", -1100, 1100, "冲击反应堆与钍堆同时过载，钍核超算光电上演极限过山车"),
)

// ==================== 运行时状态与 O(1) 计数器 ====================
private val marketMutex = Mutex()
@Volatile private var cachedMarketSnapshot: MdtStorage.StockV2MarketSnapshot = buildEmptyMarketSnapshot()
@Volatile private var lastPulseCheckMillis: Long = System.currentTimeMillis()
@Volatile private var openAccumulatedPulseMillis: Long = 0L
@Volatile private var inRoundActiveMillis: Long = 0L
@Volatile private var settledRoundGeneration: Long = -1L
@Volatile private var roundGeneration: Long = 0L
@Volatile private var lastSignInTotalCount: Int = 0
@Volatile private var lastSignInDelta: Int = 0
@Volatile private var lastSignInDayKey: String = ""
@Volatile private var cachedBoards: MdtStorage.StockV2InternalBoards? = null
@Volatile private var cachedBoardsAtMillis: Long = 0L

private val activeMenus = ConcurrentHashMap.newKeySet<MenuV4>()
private val alertSubscribedUids = ConcurrentHashMap.newKeySet<String>()
private val pendingLiquidationAlerts = ConcurrentHashMap<String, MdtStorage.StockV2SettlementNotice>()

// O(1) 轻量战局与社区驱动因子（仅在 OPEN 且有人在线时累加，严禁扫图）
private val ctrWaves = AtomicInteger(0)
private val ctrLotteryDraws = AtomicInteger(0)
private val ctrLikes = AtomicInteger(0)
private val ctrForumPosts = AtomicInteger(0)
private val ctrFormChanges = AtomicInteger(0)
private val ctrCatgirlForms = AtomicInteger(0)
private val ctrShopBuys = AtomicInteger(0)
private val ctrUnitDestroys = AtomicInteger(0)
private val ctrHighBlockNet = AtomicInteger(0)
private val ctrHighBlockAbs = AtomicInteger(0)
private val ctrOnlineSamples = AtomicLong(0L)
private val ctrOnlineSum = AtomicLong(0L)

private fun resetCycleCounters() {
    ctrWaves.set(0)
    ctrLotteryDraws.set(0)
    ctrLikes.set(0)
    ctrForumPosts.set(0)
    ctrFormChanges.set(0)
    ctrCatgirlForms.set(0)
    ctrShopBuys.set(0)
    ctrUnitDestroys.set(0)
    ctrHighBlockNet.set(0)
    ctrHighBlockAbs.set(0)
    ctrOnlineSamples.set(0L)
    ctrOnlineSum.set(0L)
}

private fun buildEmptyMarketSnapshot(): MdtStorage.StockV2MarketSnapshot {
    val now = Instant.now()
    val today = MdtStorage.shanghaiDateString(now)
    return MdtStorage.StockV2MarketSnapshot(
        state = MdtStorage.StockV2StateRecord(
            pulseSeq = 0L,
            activeRoundMillis = 0L,
            payoutPoolMdc = 300L,
            poolFloorDayKey = today,
            totalBurnedMdc = 0L,
            totalRecycledMdc = 0L,
            recentEventsJson = "[]",
            updatedAt = now,
        ),
        symbols = SYMBOL_SPECS.map {
            MdtStorage.StockV2SymbolRecord(
                symbol = it.symbol,
                name = it.name,
                tierRequired = it.tierRequired.code,
                basePriceMilli = it.basePriceMilli,
                lastPriceMilli = it.basePriceMilli,
                prevPriceMilli = it.basePriceMilli,
                dayOpenMilli = it.basePriceMilli,
                dayKey = today,
                barsCompact = "",
                drawQueueCompact = "",
                lastEventText = "",
                updatedAt = now,
            )
        },
        netLongBySymbol = emptyMap(),
        openLeverageCount = 0,
    )
}

// ==================== 菜单生命周期追踪 ====================
private fun trackStockMenu(menu: MenuV4) {
    activeMenus.add(menu)
}

private fun untrackStockMenu(menu: MenuV4?) {
    if (menu != null) activeMenus.remove(menu)
}

private fun closeAllStockMenus() {
    val snapshot = activeMenus.toList()
    activeMenus.clear()
    snapshot.forEach { runCatching { it.close() } }
}

// ==================== 状态、权限与准入 ====================
private fun stockEnabled(): Boolean = isDatabaseFeatureEnabled(DatabaseFeature.StockMarket)

private fun isCurrentPvpMap(): Boolean {
    if (Vars.state.rules.pvp) return true
    return runCatching { MapManager.current.mode == Gamemode.pvp }.getOrDefault(false)
}

private fun isCurrentSandboxMap(): Boolean =
    Vars.state.rules.infiniteResources ||
        Vars.state.rules.editor ||
        Vars.state.rules.tags.getBool("@unlimited")

private fun currentMarketStatus(): MarketStatus = when {
    !stockEnabled() -> MarketStatus.CLOSED_ADMIN
    pvpMarketHalted && isCurrentPvpMap() -> MarketStatus.HALTED_PVP
    isCurrentSandboxMap() -> MarketStatus.HALTED_SANDBOX
    else -> MarketStatus.OPEN
}

private fun marketStatusDeniedMessage(status: MarketStatus, isExitOp: Boolean = false): String = when (status) {
    MarketStatus.HALTED_PVP -> "当前为 PvP 对战模式，社区模拟盘已休市停盘。"
    MarketStatus.HALTED_SANDBOX -> "当前为沙盒/编辑器/无限资源模式，社区模拟盘已休市停盘。"
    MarketStatus.CLOSED_ADMIN -> if (isExitOp) "" else "社区模拟盘当前处于管理员停用（退场）状态，仅允许卖出、平仓与转出。"
    MarketStatus.OPEN -> ""
}

// 复用全服核心 4 级 isTrustAdmin（未登录原生 admin、4- 常务管理与 3++ 协管均被拦截；已登录原生 admin 按全服 trustLevel 口径视同 4 级）
private fun isCoreStockAdmin(player: Player?): Boolean =
    player == null || with(trustLevel) { isTrustAdmin(player) }

private fun getCachedMarketSnapshot(): MdtStorage.StockV2MarketSnapshot = cachedMarketSnapshot

private fun secondsUntilNextPulse(): Long {
    val status = currentMarketStatus()
    if (status != MarketStatus.OPEN || Groups.player.size() <= 0 || Vars.state.gameOver) return -1L
    val intervalMs = pulseIntervalSeconds.coerceAtLeast(15) * 1_000L
    val remaining = (intervalMs - openAccumulatedPulseMillis).coerceAtLeast(0L)
    return (remaining + 999L) / 1_000L
}

private fun effectiveRoundProgressMillis(): Long =
    (cachedMarketSnapshot.state.activeRoundMillis + inRoundActiveMillis).coerceAtLeast(0L)

private fun poolWaterLevelLabel(poolMdc: Long): Pair<String, String> {
    val low = poolLowThresholdMdc.coerceAtLeast(100L)
    return when {
        poolMdc < low / 2L -> "紧缺" to MenuV4Theme.DANGER
        poolMdc < low -> "偏低" to MenuV4Theme.WARNING
        poolMdc < low * 3L -> "平稳" to MenuV4Theme.INFO
        else -> "充沛" to MenuV4Theme.SUCCESS
    }
}

private fun checkAccountEligibility(player: Player, allowExitBypassSeniority: Boolean = false): Pair<Boolean, String> {
    val uid = PlayerData[player].id
    if (!PlayerData[player].authed || !MdtStorage.isPersistentAccountUid(uid)) {
        return false to "未登录游客仅可只读浏览，请先使用 /login 或 /register。"
    }
    val req = requiredSeniorityLevel.coerceAtLeast(0)
    if (!allowExitBypassSeniority && req > 0 && !isCoreStockAdmin(player)) {
        val seniority = with(seniorityLevel) { getSeniorityLevel(player) }
        if (seniority < req) {
            return false to "模拟盘交易需要资历 $req 级（当前资历 $seniority 级）。"
        }
    }
    return true to ""
}

private suspend fun ensureStockRiskAgreement(player: Player): Boolean {
    if (with(riskAgreement) { hasAcceptedRiskAgreement(player) }) return true
    return with(riskAgreement) { ensureRiskAgreementAccepted(player, "社区模拟盘") }
}

private fun playerIp(player: Player): String = runCatching { player.con?.address.orEmpty() }.getOrDefault("")

private fun playerEffectiveLevelCode(player: Player): String =
    runCatching { with(trustLevel) { getTrustLevelCode(player) } }.getOrDefault("0")

// ==================== 数值与格式化工具 ====================
private fun ceilDivMul(base: Long, num: Long, den: Long): Long {
    if (base <= 0L || num <= 0L || den <= 0L) return 0L
    return (base * num + den - 1L) / den
}

private fun ceilPercent(value: Long, rate: BigDecimal): Long {
    if (value <= 0L) return 0L
    return BigDecimal.valueOf(value).multiply(rate).setScale(0, RoundingMode.CEILING).longValueExact()
}

private fun roundHalfUpMilliToMdc(shares: Long, priceMilli: Long): Long {
    if (shares <= 0L || priceMilli <= 0L) return 0L
    return BigDecimal.valueOf(shares)
        .multiply(BigDecimal.valueOf(priceMilli))
        .divide(BigDecimal.valueOf(1_000L), 0, RoundingMode.HALF_UP)
        .longValueExact()
}

private fun formatPrice(milli: Long): String =
    BigDecimal.valueOf(milli, 3).stripTrailingZeros().let {
        if (it.scale() < 2) it.setScale(2, RoundingMode.UNNECESSARY) else it
    }.toPlainString()

private fun formatMdc(value: Long): String = String.format(Locale.US, "%,d", value)

private fun formatPct(currentMilli: Long, baseMilli: Long): String {
    if (baseMilli <= 0L) return "0.00%"
    val pct = (currentMilli - baseMilli) * 100.0 / baseMilli.toDouble()
    val sign = if (pct > 0.0001) "+" else ""
    return String.format(Locale.ROOT, "%s%.2f%%", sign, pct)
}

private fun changeColor(currentMilli: Long, baseMilli: Long): String = when {
    currentMilli > baseMilli -> COLOR_UP
    currentMilli < baseMilli -> COLOR_DOWN
    else -> COLOR_FLAT
}

private fun formatDurationShort(totalSec: Long): String {
    val sec = totalSec.coerceAtLeast(0L)
    val d = sec / 86_400L
    val h = (sec % 86_400L) / 3_600L
    val m = (sec % 3_600L) / 60L
    val s = sec % 60L
    return when {
        d > 0L -> "${d}天${h}时"
        h > 0L -> "${h}时${m}分"
        m > 0L -> String.format(Locale.ROOT, "%02d:%02d", m, s)
        else -> "${s}秒"
    }
}

private fun formatTimeShort(instant: Instant?): String =
    if (instant == null) "--" else TIME_FMT_SHORT.format(instant)

private fun formatRelativeTime(instant: Instant?, nowEpochSec: Long = Instant.now().epochSecond): String {
    if (instant == null) return "--"
    val diff = (nowEpochSec - instant.epochSecond).coerceAtLeast(0L)
    return when {
        diff < 60L -> "${diff}秒前"
        diff < 3_600L -> "${diff / 60L}分钟前"
        diff < 86_400L -> "${diff / 3_600L}小时前"
        else -> "${diff / 86_400L}天前"
    }
}

private fun escapeJson(raw: String): String = buildString(raw.length + 8) {
    for (ch in raw) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append(String.format(Locale.ROOT, "\\u%04x", ch.code)) else append(ch)
        }
    }
}

private fun parseBarsCompact(raw: String): List<StockV2Bar> {
    if (raw.isBlank()) return emptyList()
    val out = ArrayList<StockV2Bar>(MAX_BARS_RETAINED)
    raw.split(';').forEach { part ->
        val p = part.trim()
        if (p.isEmpty()) return@forEach
        val cols = p.split(':')
        if (cols.size != 5) return@forEach
        val seq = cols[0].toLongOrNull() ?: return@forEach
        val o = cols[1].toLongOrNull() ?: return@forEach
        val h = cols[2].toLongOrNull() ?: return@forEach
        val l = cols[3].toLongOrNull() ?: return@forEach
        val c = cols[4].toLongOrNull() ?: return@forEach
        out += StockV2Bar(seq, o, h, l, c)
    }
    return out
}

private fun encodeBarsCompact(bars: List<StockV2Bar>): String {
    if (bars.isEmpty()) return ""
    val kept = if (bars.size > MAX_BARS_RETAINED) bars.takeLast(MAX_BARS_RETAINED) else bars
    return kept.joinToString(";") { "${it.pulseSeq}:${it.openMilli}:${it.highMilli}:${it.lowMilli}:${it.closeMilli}" }
}

private fun parseSingleDrawToken(rawToken: String): StockV2DrawToken? {
    val t = rawToken.trim()
    if (t.isEmpty()) return null
    val lower = t.lowercase(Locale.ROOT)
    return when {
        lower.startsWith("pct:") -> {
            val body = lower.removePrefix("pct:")
            val isSpike = body.endsWith(":s") || body.endsWith("s")
            val numStr = body.removeSuffix(":s").removeSuffix("s").removePrefix("+")
            val bps = numStr.toLongOrNull() ?: return null
            val clamped = bps.coerceIn(-5000L, 5000L)
            val norm = "pct:${if (clamped >= 0L) "+$clamped" else "$clamped"}${if (isSpike) "s" else ""}"
            StockV2DrawToken(norm, isAbs = false, value = clamped, isSpike = isSpike)
        }
        lower.startsWith("abs:") -> {
            val milli = lower.removePrefix("abs:").toLongOrNull() ?: return null
            if (milli < MIN_PRICE_MILLI) return null
            StockV2DrawToken("abs:$milli", isAbs = true, value = milli, isSpike = false)
        }
        t.startsWith("@") -> {
            val bd = t.removePrefix("@").trim().toBigDecimalOrNull() ?: return null
            if (bd <= BigDecimal.ZERO) return null
            val milli = runCatching {
                bd.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact()
            }.getOrNull() ?: return null
            if (milli < MIN_PRICE_MILLI) return null
            StockV2DrawToken("abs:$milli", isAbs = true, value = milli, isSpike = false)
        }
        else -> {
            val isSpike = lower.endsWith("!") || lower.endsWith("s")
            val clean = t.trimEnd('%', '!', 's', 'S').removePrefix("+")
            val bd = clean.toBigDecimalOrNull() ?: return null
            val bps = runCatching {
                bd.multiply(BigDecimal.valueOf(100L)).setScale(0, RoundingMode.HALF_UP).longValueExact()
            }.getOrNull()?.coerceIn(-5000L, 5000L) ?: return null
            val norm = "pct:${if (bps >= 0L) "+$bps" else "$bps"}${if (isSpike) "s" else ""}"
            StockV2DrawToken(norm, isAbs = false, value = bps, isSpike = isSpike)
        }
    }
}

private fun parseDrawQueueCompact(raw: String): List<StockV2DrawToken> {
    if (raw.isBlank()) return emptyList()
    return raw.split(';', ',').mapNotNull { parseSingleDrawToken(it) }.take(MAX_DRAW_QUEUE)
}

private fun encodeDrawQueueCompact(tokens: List<StockV2DrawToken>): String =
    tokens.take(MAX_DRAW_QUEUE).joinToString(";") { it.raw }

private fun parseWindowEvents(raw: String, nowEpochSec: Long): List<Pair<Long, Long>> {
    if (raw.isBlank()) return emptyList()
    val cutoff = nowEpochSec - QUOTA_WINDOW_SECONDS
    val out = mutableListOf<Pair<Long, Long>>()
    raw.split(',').forEach { token ->
        val t = token.trim()
        val idx = t.indexOf(':')
        if (idx <= 0 || idx >= t.lastIndex) return@forEach
        val ts = t.substring(0, idx).toLongOrNull() ?: return@forEach
        val v = t.substring(idx + 1).toLongOrNull() ?: return@forEach
        if (ts > cutoff) out += ts to v
    }
    return out
}

private fun computeQuotaUsage(raw: String, cap: Long, nowEpochSec: Long): StockV2QuotaUsage {
    val events = parseWindowEvents(raw, nowEpochSec)
    var used = 0L
    var earliest = Long.MAX_VALUE
    events.forEach { (ts, v) ->
        used += v
        if (ts < earliest) earliest = ts
    }
    val nextRelease = if (earliest == Long.MAX_VALUE) 0L else (earliest + QUOTA_WINDOW_SECONDS - nowEpochSec).coerceAtLeast(0L)
    return StockV2QuotaUsage(
        used = used,
        cap = cap,
        remaining = (cap - used).coerceAtLeast(0L),
        nextReleaseSec = nextRelease,
    )
}

private fun parseRecentEventsJson(raw: String?): List<StockV2FeedEvent> {
    val text = raw?.trim().orEmpty()
    if (text.length < 2 || text.first() != '[' || text.last() != ']') return emptyList()
    val inner = text.substring(1, text.length - 1).trim()
    if (inner.isEmpty()) return emptyList()
    val objs = mutableListOf<String>()
    var depth = 0
    var inStr = false
    var esc = false
    var start = 0
    for (i in inner.indices) {
        val ch = inner[i]
        if (inStr) {
            if (esc) esc = false
            else if (ch == '\\') esc = true
            else if (ch == '"') inStr = false
            continue
        }
        when (ch) {
            '"' -> inStr = true
            '{' -> {
                if (depth == 0) start = i
                depth++
            }
            '}' -> {
                depth--
                if (depth == 0) objs += inner.substring(start, i + 1)
            }
        }
    }
    return objs.mapNotNull { obj ->
        val type = extractJsonString(obj, "type").ifBlank { "EVENT" }
        val evText = extractJsonString(obj, "text")
        if (evText.isBlank()) return@mapNotNull null
        StockV2FeedEvent(
            type = type,
            pulse = extractJsonLong(obj, "pulse"),
            symbol = extractJsonString(obj, "symbol"),
            text = evText,
            leverage = extractJsonLong(obj, "leverage").toInt(),
            margin = extractJsonLong(obj, "margin"),
        )
    }.reversed()
}

private fun extractJsonString(obj: String, key: String): String {
    val marker = "\"$key\""
    val kIdx = obj.indexOf(marker)
    if (kIdx < 0) return ""
    val colon = obj.indexOf(':', kIdx + marker.length)
    if (colon < 0) return ""
    val qStart = obj.indexOf('"', colon + 1)
    if (qStart < 0) return ""
    val sb = StringBuilder()
    var esc = false
    for (i in (qStart + 1) until obj.length) {
        val ch = obj[i]
        if (esc) {
            when (ch) {
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                '"' -> sb.append('"')
                '\\' -> sb.append('\\')
                else -> sb.append(ch)
            }
            esc = false
        } else if (ch == '\\') {
            esc = true
        } else if (ch == '"') {
            break
        } else {
            sb.append(ch)
        }
    }
    return sb.toString()
}

private fun extractJsonLong(obj: String, key: String): Long {
    val marker = "\"$key\""
    val kIdx = obj.indexOf(marker)
    if (kIdx < 0) return 0L
    val colon = obj.indexOf(':', kIdx + marker.length)
    if (colon < 0) return 0L
    var i = colon + 1
    while (i < obj.length && obj[i].isWhitespace()) i++
    val start = i
    if (i < obj.length && (obj[i] == '-' || obj[i] == '+')) i++
    while (i < obj.length && obj[i].isDigit()) i++
    return if (i > start) obj.substring(start, i).toLongOrNull() ?: 0L else 0L
}

// ==================== 核心业务公式（§C4 & §C5） ====================
private fun computePlanPriceQuote(tier: StockPlanTier, netWorthMdc: Long): StockV2PlanPriceQuote {
    val nw = netWorthMdc.coerceAtLeast(0L)
    return when (tier) {
        StockPlanTier.FREE -> StockV2PlanPriceQuote(tier, 0L, true, 0L, 0L, 0L)
        StockPlanTier.GO -> {
            val m = goMonthlyMdc.coerceAtLeast(10L)
            val w = if (m == 500L) 240L else ceilDivMul(m, 14L, 30L)
            val d = if (m == 500L) 70L else ceilDivMul(m, 4L, 30L)
            StockV2PlanPriceQuote(tier, 0L, true, d, w, m)
        }
        StockPlanTier.PLUS -> {
            val m = plusMonthlyMdc.coerceAtLeast(20L)
            val w = if (m == 1_000L) 470L else ceilDivMul(m, 14L, 30L)
            val d = if (m == 1_000L) 135L else ceilDivMul(m, 4L, 30L)
            StockV2PlanPriceQuote(tier, 0L, true, d, w, m)
        }
        StockPlanTier.PRO -> {
            val minAsset = proMinAssetMdc.coerceAtLeast(0L)
            val minMonth = proMinMonthlyMdc.coerceAtLeast(100L)
            val m = max(ceilPercent(nw, BigDecimal("0.20")), minMonth)
            val w = max(ceilDivMul(m, 14L, 30L), ceilDivMul(minMonth, 14L, 30L))
            val d = max(ceilDivMul(m, 4L, 30L), ceilDivMul(minMonth, 4L, 30L))
            StockV2PlanPriceQuote(tier, minAsset, nw >= minAsset, d, w, m)
        }
        StockPlanTier.ULTRA -> {
            val minAsset = ultraMinAssetMdc.coerceAtLeast(0L)
            val minMonth = ultraMinMonthlyMdc.coerceAtLeast(100L)
            val m = max(ceilDivMul(nw, 1L, 3L), minMonth)
            val w = max(ceilDivMul(m, 14L, 30L), ceilDivMul(minMonth, 14L, 30L))
            val d = max(ceilDivMul(m, 4L, 30L), ceilDivMul(minMonth, 4L, 30L))
            StockV2PlanPriceQuote(tier, minAsset, nw >= minAsset, d, w, m)
        }
    }
}

private fun calcSpotSellFee(grossMdc: Long): Long {
    if (grossMdc <= 0L) return 0L
    val rate = when {
        grossMdc <= 300L -> BigDecimal("0.005")
        grossMdc <= 2_000L -> BigDecimal("0.015")
        grossMdc <= 10_000L -> BigDecimal("0.03")
        else -> BigDecimal("0.05")
    }
    return ceilPercent(grossMdc, rate).coerceIn(1L, grossMdc)
}

private fun leverageCushion(leverage: Int): Double = when {
    leverage <= 5 -> 0.90
    leverage <= 20 -> 0.84
    leverage <= 50 -> 0.80
    else -> 0.75
}

private fun leverageMaxPulses(leverage: Int): Long = when {
    leverage <= 5 -> 480L
    leverage <= 20 -> 80L
    else -> 40L
}

private fun calcLeverageProfitTax(rawPnlMdc: Long): Long {
    if (rawPnlMdc <= 0L) return 0L
    val p1 = min(rawPnlMdc, 500L)
    val p2 = min((rawPnlMdc - 500L).coerceAtLeast(0L), 1_500L)
    val p3 = min((rawPnlMdc - 2_000L).coerceAtLeast(0L), 8_000L)
    val p4 = (rawPnlMdc - 10_000L).coerceAtLeast(0L)
    val total = BigDecimal.valueOf(p1).multiply(BigDecimal("0.01"))
        .add(BigDecimal.valueOf(p2).multiply(BigDecimal("0.10")))
        .add(BigDecimal.valueOf(p3).multiply(BigDecimal("0.25")))
        .add(BigDecimal.valueOf(p4).multiply(BigDecimal("0.45")))
    return total.setScale(0, RoundingMode.CEILING).longValueExact().coerceIn(1L, rawPnlMdc)
}

private fun calcRegretRefund(tier: StockPlanTier, eligibleLossMdc: Long, orderLossMdc: Long): Long {
    val rates = tier.regretRates ?: return 0L
    if (eligibleLossMdc <= 0L || orderLossMdc <= 0L) return 0L
    val p1 = min(eligibleLossMdc, 5_000L)
    val p2 = min((eligibleLossMdc - 5_000L).coerceAtLeast(0L), 5_000L)
    val p3 = (eligibleLossMdc - 10_000L).coerceAtLeast(0L)
    val raw = BigDecimal.valueOf(p1).multiply(rates.first)
        .add(BigDecimal.valueOf(p2).multiply(rates.second))
        .add(BigDecimal.valueOf(p3).multiply(rates.third))
        .setScale(0, RoundingMode.CEILING)
        .longValueExact()
    return raw.coerceAtMost(tier.regretCapMdc()).coerceAtMost(orderLossMdc).coerceAtLeast(0L)
}

private fun calcPaidRegretCardPrice(tier: StockPlanTier, netWorthMdc: Long, orderLossMdc: Long): Long = when (tier) {
    StockPlanTier.PLUS -> 350L
    StockPlanTier.PRO -> 1_200L
    StockPlanTier.ULTRA -> max(ceilPercent((netWorthMdc + orderLossMdc).coerceAtLeast(0L), BigDecimal("0.15")), 800L)
    else -> 0L
}

private fun computeNetWorthBreakdown(
    snap: MdtStorage.StockV2PlayerSnapshot,
    symbolPriceMap: Map<String, Long>,
): Triple<Long, Long, Long> {
    var holdingsVal = 0L
    snap.holdings.forEach { h ->
        val p = symbolPriceMap[h.symbol] ?: h.avgCostMilli
        holdingsVal += roundHalfUpMilliToMdc(h.shares, p)
    }
    var openMargin = 0L
    snap.openPositions.forEach { pos -> openMargin += pos.marginMdc.coerceAtLeast(0L) }
    val total = snap.walletCurrentMdc.toLong().coerceAtLeast(0L) +
        snap.account.cashMdc.coerceAtLeast(0L) +
        holdingsVal +
        openMargin +
        snap.activeSentRedPacketMdc.coerceAtLeast(0L)
    return Triple(total, holdingsVal, openMargin)
}

private fun resolveEffectiveTier(account: MdtStorage.StockV2AccountRecord, nowEpochSec: Long): StockPlanTier {
    val tier = StockPlanTier.fromCode(account.planTier)
    if (tier == StockPlanTier.FREE) return StockPlanTier.FREE
    val exp = account.planExpiresAt?.epochSecond ?: return StockPlanTier.FREE
    return if (exp > nowEpochSec) tier else StockPlanTier.FREE
}

private fun buildSpotSellNote(symbol: String, shares: Long, grossMdc: Long, realizedPnlMdc: Long): String {
    val name = SYMBOL_SPEC_MAP[symbol]?.name ?: symbol
    val pnlText = if (realizedPnlMdc >= 0L) "盈利 +${realizedPnlMdc}" else "亏损 ${realizedPnlMdc}"
    return "卖出 $name ${shares}股，成交 ${grossMdc} MDC，$pnlText MDC".take(128)
}

private fun buildManualCloseNote(symbol: String, closePriceMilli: Long, realizedPnlMdc: Long, payoutMdc: Long): String {
    val name = SYMBOL_SPEC_MAP[symbol]?.name ?: symbol
    val pnlText = if (realizedPnlMdc >= 0L) "盈利 +${realizedPnlMdc}" else "亏损 ${realizedPnlMdc}"
    return "手动平仓 $name，平仓价 ${formatPrice(closePriceMilli)}，$pnlText MDC，回款 ${payoutMdc} MDC".take(128)
}

private fun buildPulseSettlementNote(notice: MdtStorage.StockV2SettlementNotice): String {
    val name = SYMBOL_SPEC_MAP[notice.symbol]?.name ?: notice.symbol
    val dir = if (notice.side == "SHORT") "买跌" else "买涨"
    val reason = when (notice.status) {
        "LIQUIDATED" -> "触发强平爆仓"
        "AUTO_TP" -> "触发自动止盈"
        "AUTO_SL" -> "触发自动止损"
        "EXPIRED" -> "达到最长持仓自动平仓"
        else -> "自动结算"
    }
    val pnlText = if (notice.realizedPnlMdc >= 0L) "+${notice.realizedPnlMdc}" else "${notice.realizedPnlMdc}"
    val capHint = if (notice.poolCapped) "（受水池封顶）" else ""
    return "$name ${notice.leverage}x $dir · $reason · 价 ${formatPrice(notice.closePriceMilli)} · $pnlText MDC$capHint".take(128)
}

private fun buildSymbolDriverSummary(symbol: String): String {
    val online = Groups.player.size()
    val progressMin = effectiveRoundProgressMillis() / 60_000L
    val targetMin = effectiveRoundMinutes.coerceAtLeast(1)
    return when (symbol.uppercase(Locale.ROOT)) {
        "TI00" -> "当前在线 ${online} 人 · 本周期推进 ${ctrWaves.get()} 波 · 本局 ${progressMin}/${targetMin} 分钟"
        "NEKO" -> "抽奖 ${ctrLotteryDraws.get()} · 点赞 ${ctrLikes.get()} · 发帖 ${ctrForumPosts.get()} · 形态 ${ctrFormChanges.get()}（猫娘 ${ctrCatgirlForms.get()}）"
        "KRMI" -> "今日全服签到 ${lastSignInTotalCount} 人（本周期新增 ${lastSignInDelta}）"
        "HYBD" -> "商店购买 ${ctrShopBuys.get()} · 单位战损 ${ctrUnitDestroys.get()}（仅放大随机振幅）"
        "GPTX" -> {
            val act = ctrLotteryDraws.get() + ctrLikes.get() + ctrForumPosts.get() + ctrShopBuys.get() + ctrWaves.get()
            "社区综合活跃增量 ${act}（仅放大随机震荡）"
        }
        "ANUK" -> "高阶建筑净变动 ${ctrHighBlockNet.get()}（累计操作 ${ctrHighBlockAbs.get()}，仅随机波动）"
        "SING" -> {
            val (lbl, _) = poolWaterLevelLabel(cachedMarketSnapshot.state.payoutPoolMdc)
            "高诱多高回撤妖股 · 25%暴拉脉冲 · 当前水池水位：$lbl"
        }
        "THOR" -> {
            val (lbl, _) = poolWaterLevelLabel(cachedMarketSnapshot.state.payoutPoolMdc)
            "极端双面插针过山车 · 当前水池水位：$lbl"
        }
        else -> SYMBOL_SPEC_MAP[symbol]?.driverDesc ?: "随市场随机震荡"
    }
}

private fun previewLeverageOrder(
    symbol: String,
    side: String,
    leverage: Int,
    marginMdc: Long,
    takeProfitPct: Int,
    stopLossPct: Int,
): StockV2LeveragePreview? {
    val rec = cachedMarketSnapshot.symbols.firstOrNull { it.symbol.equals(symbol, ignoreCase = true) } ?: return null
    val entry = rec.lastPriceMilli.coerceAtLeast(MIN_PRICE_MILLI)
    val lev = leverage.coerceIn(2, 100)
    val normSide = if (side.equals("SHORT", ignoreCase = true)) "SHORT" else "LONG"
    val cushion = leverageCushion(lev)
    val moveRatio = cushion / lev.toDouble()
    val liq = if (normSide == "LONG") {
        (entry * (1.0 - moveRatio)).roundToLong().coerceAtLeast(1L)
    } else {
        (entry * (1.0 + moveRatio)).roundToLong().coerceAtLeast(entry + 1L)
    }
    return StockV2LeveragePreview(
        symbol = rec.symbol,
        side = normSide,
        leverage = lev,
        marginMdc = marginMdc.coerceAtLeast(0L),
        entryPriceMilli = entry,
        liqPriceMilli = liq,
        liqDistancePct = moveRatio * 100.0,
        maxPulses = leverageMaxPulses(lev),
        takeProfitPct = takeProfitPct.coerceAtLeast(0),
        stopLossPct = stopLossPct.coerceAtLeast(0),
    )
}

private fun previewRegretCard(
    ctx: StockV2PlayerUiContext,
    pos: MdtStorage.StockV2PositionRecord,
    nowEpochSec: Long = Instant.now().epochSecond,
): StockV2RegretPreview {
    val snap = ctx.snapshot
    val orderLoss = abs(pos.realizedPnlMdc.coerceAtMost(0L))
    fun deny(msg: String, gain5h: Long = 0L, elig: Long = 0L, refund: Long = 0L, paid: Boolean = false, price: Long = 0L, remSec: Long = 0L, inv: Boolean = false) =
        StockV2RegretPreview(false, msg, orderLoss, gain5h, elig, refund, paid, price, remSec, inv)

    if (snap == null || !ctx.authed) return deny("请先登录正式账号")
    if (ctx.effectiveTier.regretRates == null) return deny("仅 Plus / Pro / Ultra 套餐支持后悔卡")
    if (pos.kind != "LEVERAGE" || pos.status == "OPEN") return deny("仅支持已结算双向倍率单")
    if (pos.realizedPnlMdc >= 0L) return deny("该笔订单未亏损")
    if (pos.regretUsed) return deny("该笔订单已使用过后悔卡")
    val settledSec = pos.settledAt?.epochSecond ?: return deny("缺少结算时间")
    val win = regretWindowSeconds.coerceAtLeast(60L)
    val remSec = (settledSec + win - nowEpochSec)
    if (remSec <= 0L) return deny("已超过后悔卡有效窗口期")

    val gain5h = parseWindowEvents(snap.account.pnlEvents5h, nowEpochSec).sumOf { if (it.second > 0L) it.second else 0L }
    val eligLoss = (orderLoss - gain5h).coerceAtLeast(0L)
    if (eligLoss <= 0L) return deny("近 5 小时正盈利已覆盖本笔亏损", gain5h = gain5h, remSec = remSec)

    val refund = calcRegretRefund(ctx.effectiveTier, eligLoss, orderLoss)
    if (refund <= 0L) return deny("可返还金额为 0 MDC", gain5h = gain5h, elig = eligLoss, remSec = remSec)

    val usePaid = snap.account.freeRegretLeft <= 0
    if (!usePaid) {
        return StockV2RegretPreview(true, "消耗 1 次月卡免费后悔", orderLoss, gain5h, eligLoss, refund, false, 0L, remSec, false)
    }
    val limit = ctx.effectiveTier.effectivePaidRegretLimit()
    if (limit > 0 && snap.account.paidRegretUsed >= limit) {
        return deny("本周期临时加购后悔卡已达上限（${limit} 张）", gain5h = gain5h, elig = eligLoss, refund = refund, paid = true, remSec = remSec)
    }
    val cardPrice = calcPaidRegretCardPrice(ctx.effectiveTier, ctx.netWorthMdc, orderLoss)
    if (cardPrice >= refund) {
        return deny(
            "加购成本（$cardPrice MDC）不低于可返还额（$refund MDC），已拦截防亏双倍",
            gain5h = gain5h, elig = eligLoss, refund = refund, paid = true, price = cardPrice, remSec = remSec, inv = true
        )
    }
    return StockV2RegretPreview(true, "临时加购 ${cardPrice} MDC 挽回 ${refund} MDC", orderLoss, gain5h, eligLoss, refund, true, cardPrice, remSec, false)
}

// ==================== 定价与脉冲引擎（§C3） ====================
private fun computeNextSymbolUpdate(
    rec: MdtStorage.StockV2SymbolRecord,
    nextPulseSeq: Long,
    todayKey: String,
    poolMdc: Long,
    netLongMdc: Long,
    eventScript: StockV2EventScript?,
    eventBps: Int,
): MdtStorage.StockV2PulseSymbolUpdate {
    val spec = SYMBOL_SPEC_MAP[rec.symbol]
    val base = (spec?.basePriceMilli ?: rec.basePriceMilli).coerceAtLeast(MIN_PRICE_MILLI)
    val minP = max(MIN_PRICE_MILLI, (base * 0.45).roundToLong())
    val maxP = max(minP + 1_000L, (base * 2.20).roundToLong())
    val open = rec.lastPriceMilli.coerceIn(minP, maxP)
    val sigmaMin = spec?.sigmaMin ?: 0.02
    val sigmaMax = spec?.sigmaMax ?: 0.06
    val wickFactor = spec?.wickFactor ?: 0.8
    val rng = ThreadLocalRandom.current()
    val sigma = rng.nextDouble(sigmaMin, sigmaMax.coerceAtLeast(sigmaMin + 0.001))

    val drawQueue = parseDrawQueueCompact(rec.drawQueueCompact).toMutableList()
    val close: Long
    val high: Long
    val low: Long
    var newEventText = rec.lastEventText

    if (drawQueue.isNotEmpty()) {
        val head = drawQueue.removeAt(0)
        close = if (head.isAbs) {
            head.value.coerceIn(minP, maxP)
        } else {
            BigDecimal.valueOf(open)
                .multiply(BigDecimal.valueOf(10_000L + head.value))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
                .longValueExact()
                .coerceIn(minP, maxP)
        }
        val spikeMult = if (head.isSpike || abs(head.value) >= 1000L) 2.1 else 0.7
        val wUp = (open * rng.nextDouble(0.15 * sigma, max(0.25 * sigma, wickFactor * sigma * spikeMult))).roundToLong()
        val wDown = (open * rng.nextDouble(0.15 * sigma, max(0.25 * sigma, wickFactor * sigma * spikeMult))).roundToLong()
        high = (max(open, close) + wUp).coerceIn(minP, maxP)
        low = (min(open, close) - wDown).coerceIn(minP, maxP)
    } else {
        val ratio = (open - base).toDouble() / base.toDouble()
        var reversion = -ratio * 0.08
        if (open < (base * 0.60).roundToLong()) reversion += rng.nextDouble(0.015, 0.045)
        if (open > (base * 1.75).roundToLong()) reversion -= rng.nextDouble(0.020, 0.055)

        val lowPool = poolMdc < poolLowThresholdMdc.coerceAtLeast(100L)
        var effectiveWickFactor = wickFactor
        val communityAct = ctrLotteryDraws.get() + ctrLikes.get() + ctrForumPosts.get() + ctrShopBuys.get() + ctrWaves.get()

        var delta = when (spec?.style) {
            SymbolStyle.ENTRY_GENTLE -> {
                val online = Groups.player.size()
                val bias = ((online.coerceAtMost(30) - 5) * 0.00025 + ctrWaves.get().coerceAtMost(20) * 0.0003).coerceIn(-0.010, 0.010)
                rng.nextDouble(-sigma, sigma) + bias
            }
            SymbolStyle.ENTRY_LIVELY -> {
                val score = ctrLotteryDraws.get() + ctrLikes.get() + ctrForumPosts.get() + ctrFormChanges.get() + ctrCatgirlForms.get()
                val bias = (score.coerceAtMost(40) * 0.0003).coerceIn(-0.012, 0.012)
                rng.nextDouble(-sigma, sigma) + bias
            }
            SymbolStyle.MID_STEADY -> {
                val bias = (lastSignInDelta.coerceAtMost(30) * 0.0004).coerceIn(-0.012, 0.012)
                val volBoost = 1.0 + (lastSignInDelta.coerceAtMost(20) * 0.01)
                val sign = if (rng.nextBoolean()) 1.0 else -1.0
                sign * rng.nextDouble(0.25 * sigma, sigma) * volBoost + bias
            }
            SymbolStyle.MID_VOLATILE -> {
                val volBoost = (1.0 + (ctrShopBuys.get() + ctrUnitDestroys.get() / 25.0).coerceAtMost(35.0) * 0.01).coerceIn(1.0, 1.35)
                val sign = if (rng.nextBoolean()) 1.0 else -1.0
                sign * rng.nextDouble(0.2 * sigma, sigma) * volBoost
            }
            SymbolStyle.HIGH_SLOW_UP -> {
                val volBoost = (1.0 + communityAct.coerceAtMost(35) * 0.01).coerceIn(1.0, 1.35)
                val dropProb = if (open > base) 0.54 else 0.46
                if (rng.nextDouble() < dropProb) {
                    -rng.nextDouble(0.35 * sigma, sigma) * volBoost
                } else {
                    rng.nextDouble(0.20 * sigma, 0.85 * sigma) * volBoost
                }
            }
            SymbolStyle.PRO_HARDCORE -> {
                val volBoost = (1.0 + ctrHighBlockAbs.get().coerceAtMost(35) * 0.01).coerceIn(1.0, 1.35)
                val dropProb = if (open > base) 0.53 else 0.47
                val sign = if (rng.nextDouble() < dropProb) -1.0 else 1.0
                sign * rng.nextDouble(0.25 * sigma, sigma) * volBoost
            }
            SymbolStyle.ULTRA_FOMO -> {
                if (rng.nextDouble() < 0.25) {
                    rng.nextDouble(0.07, 0.15) // 诱人暴拉大阳柱
                } else {
                    val sign = if (rng.nextDouble() < 0.56) -1.0 else 1.0
                    sign * rng.nextDouble(0.30 * sigma, sigma)
                }
            }
            SymbolStyle.ULTRA_ROLLER -> {
                val sign = if (rng.nextDouble() < 0.53) -1.0 else 1.0
                sign * rng.nextDouble(0.35 * sigma, sigma)
            }
            null -> rng.nextDouble(-sigma, sigma)
        }

        // 水池控水：偏低时对高价/妖股收紧正幅并放大双向影线（不做成单边下跌）
        val isHighOrUltra = spec?.tierRequired?.order?.let { it >= StockPlanTier.PLUS.order } == true
        if (lowPool && isHighOrUltra) {
            if (delta > 0.0 && (netLongMdc > 0L || spec.tierRequired == StockPlanTier.ULTRA)) {
                delta *= 0.68
            }
            effectiveWickFactor *= 1.35
        }

        delta += reversion

        if (eventScript != null) {
            delta += eventBps / 10_000.0
            newEventText = eventScript.headline.take(128)
        }

        var candidate = (open * (1.0 + delta)).roundToLong().coerceIn(minP, maxP)
        // 确保非死线：若恰好无变动则微调 ±100..±300 mMDC（至少 0.1 MDC）
        if (candidate == open) {
            val step = rng.nextLong(100L, 400L)
            candidate = if (rng.nextBoolean()) (open + step).coerceAtMost(maxP) else (open - step).coerceAtLeast(minP)
            if (candidate == open) candidate = (open + 100L).coerceAtMost(maxP)
        }
        close = candidate
        val wUp = (open * rng.nextDouble(0.2 * sigma, max(0.25 * sigma, effectiveWickFactor * sigma))).roundToLong()
        val wDown = (open * rng.nextDouble(0.2 * sigma, max(0.25 * sigma, effectiveWickFactor * sigma))).roundToLong()
        high = (max(open, close) + wUp).coerceIn(minP, maxP)
        low = (min(open, close) - wDown).coerceIn(minP, maxP)
    }

    val bars = parseBarsCompact(rec.barsCompact).toMutableList()
    bars += StockV2Bar(nextPulseSeq, open, high, low, close)
    val dayOpen = if (rec.dayKey != todayKey) open else rec.dayOpenMilli.coerceIn(minP, maxP)

    return MdtStorage.StockV2PulseSymbolUpdate(
        symbol = rec.symbol,
        openMilli = open,
        highMilli = high,
        lowMilli = low,
        closeMilli = close,
        lastPriceMilli = close,
        prevPriceMilli = open,
        dayOpenMilli = dayOpen,
        dayKey = todayKey,
        barsCompact = encodeBarsCompact(bars),
        drawQueueCompact = encodeDrawQueueCompact(drawQueue),
        lastEventText = newEventText,
    )
}

private suspend fun refreshMarketSnapshotLocked(): MdtStorage.StockV2MarketSnapshot {
    val snap = MdtStorage.loadStockV2MarketSnapshot()
    cachedMarketSnapshot = snap
    return snap
}

private suspend fun refreshMarketSnapshot() {
    withContext(Dispatchers.IO) {
        marketMutex.withLock { refreshMarketSnapshotLocked() }
    }
}

private data class PulseRunOutcome(
    val pulseSeq: Long,
    val triggeredEvent: StockV2EventScript?,
    val settlements: List<MdtStorage.StockV2SettlementNotice>,
    val payoutPoolMdc: Long,
)

private suspend fun executeSinglePulseLocked(
    roundMillisDelta: Long,
    forceEventSymbol: String? = null,
): PulseRunOutcome {
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowEpochSec = now.epochSecond

    // IO 线程刷新今日签到统计（供 KRMI 微扰）
    runCatching {
        val stats = MdtStorage.getSignInTodayStats(todayKey)
        if (lastSignInDayKey != todayKey) {
            lastSignInDayKey = todayKey
            lastSignInDelta = stats.totalCount
            lastSignInTotalCount = stats.totalCount
        } else {
            lastSignInDelta = (stats.totalCount - lastSignInTotalCount).coerceAtLeast(0)
            lastSignInTotalCount = stats.totalCount
        }
    }

    val snap = MdtStorage.loadStockV2MarketSnapshot()
    val nextSeq = snap.state.pulseSeq + 1L
    val thresholdMs = effectiveRoundMinutes.coerceAtLeast(1) * 60_000L
    val totalRoundMs = snap.state.activeRoundMillis + roundMillisDelta
    val shouldTriggerEvent = forceEventSymbol != null || totalRoundMs >= thresholdMs

    var chosenScript: StockV2EventScript? = null
    var chosenBps = 0
    if (shouldTriggerEvent) {
        val pool = if (!forceEventSymbol.isNullOrBlank()) {
            EVENT_SCRIPTS.filter { it.symbol.equals(forceEventSymbol, ignoreCase = true) }.ifEmpty { EVENT_SCRIPTS }
        } else {
            EVENT_SCRIPTS
        }
        chosenScript = pool[ThreadLocalRandom.current().nextInt(pool.size)]
        val lo = min(chosenScript.minBps, chosenScript.maxBps)
        val hi = max(chosenScript.minBps, chosenScript.maxBps)
        chosenBps = if (lo == hi) lo else ThreadLocalRandom.current().nextInt(lo, hi + 1)
    }

    val updates = snap.symbols.map { rec ->
        val isTarget = chosenScript != null && rec.symbol == chosenScript.symbol
        computeNextSymbolUpdate(
            rec = rec,
            nextPulseSeq = nextSeq,
            todayKey = todayKey,
            poolMdc = snap.state.payoutPoolMdc,
            netLongMdc = snap.netLongBySymbol[rec.symbol] ?: 0L,
            eventScript = if (isTarget) chosenScript else null,
            eventBps = if (isTarget) chosenBps else 0,
        )
    }

    val appendedJson = chosenScript?.let { ev ->
        """[{"type":"EVENT","pulse":$nextSeq,"symbol":"${escapeJson(ev.symbol)}","text":"${escapeJson(ev.headline)}"}]"""
    }

    val commitRes = MdtStorage.commitStockV2Pulse(
        symbolUpdates = updates,
        activeRoundMillisDelta = roundMillisDelta,
        resetRoundMillis = totalRoundMs >= thresholdMs,
        appendedEventsJson = appendedJson,
        taxCalc = ::calcLeverageProfitTax,
        refillRatioPct = poolRefillRatioPct.coerceIn(0, 100),
        poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
        todayKey = todayKey,
        nowEpochSec = nowEpochSec,
        noteBuilder = ::buildPulseSettlementNote,
    )

    if (totalRoundMs >= thresholdMs) {
        resetCycleCounters()
    }
    refreshMarketSnapshotLocked()
    openAccumulatedPulseMillis = 0L
    return PulseRunOutcome(
        pulseSeq = commitRes.pulseSeq,
        triggeredEvent = chosenScript,
        settlements = commitRes.settlements,
        payoutPoolMdc = commitRes.payoutPoolMdc,
    )
}

private suspend fun dispatchPulseNotifications(outcome: PulseRunOutcome) {
    val settlementsByUid = outcome.settlements.groupBy { it.uid }
    val event = outcome.triggeredEvent
    if (settlementsByUid.isEmpty() && event == null && alertSubscribedUids.isEmpty()) return

    withContext(Dispatchers.game) {
        if (event != null && enableGlobalBroadcast) {
            Call.sendMessage("[gold]【模拟盘快讯 #${outcome.pulseSeq}】[] [lightgray]${event.headline}")
        }
        Groups.player.forEach { p ->
            val uid = PlayerData[p].id
            val mine = settlementsByUid[uid].orEmpty()
            mine.forEach { notice ->
                val name = SYMBOL_SPEC_MAP[notice.symbol]?.name ?: notice.symbol
                val dir = if (notice.side == "SHORT") "买跌" else "买涨"
                when (notice.status) {
                    "LIQUIDATED" -> {
                        pendingLiquidationAlerts[uid] = notice
                        p.sendMessage(
                            "[scarlet]【模拟盘爆仓警示】[] 你的 [white]$name ${notice.leverage}x $dir[] 在 [white]${formatPrice(notice.closePriceMilli)}[] 触发强平，损失 [scarlet]${notice.marginMdc} MDC[]。打开 [gold]/stock[] 查看详情或使用后悔卡。"
                        )
                    }
                    "AUTO_TP" -> p.sendMessage(
                        "[green]【模拟盘自动止盈】[] $name ${notice.leverage}x $dir 已在 ${formatPrice(notice.closePriceMilli)} 平仓，净盈亏 +${notice.realizedPnlMdc} MDC，回款 ${notice.payoutMdc} MDC。"
                    )
                    "AUTO_SL" -> p.sendMessage(
                        "[yellow]【模拟盘自动止损】[] $name ${notice.leverage}x $dir 已在 ${formatPrice(notice.closePriceMilli)} 平仓，净盈亏 ${notice.realizedPnlMdc} MDC，回款 ${notice.payoutMdc} MDC。"
                    )
                    "EXPIRED" -> p.sendMessage(
                        "[cyan]【模拟盘到期平仓】[] $name ${notice.leverage}x $dir 达到最长持仓脉冲，净盈亏 ${if (notice.realizedPnlMdc >= 0L) "+${notice.realizedPnlMdc}" else "${notice.realizedPnlMdc}"} MDC，回款 ${notice.payoutMdc} MDC。"
                    )
                }
            }
            if (event != null && alertSubscribedUids.contains(uid)) {
                p.sendMessage("[gold]【模拟盘私发 #${outcome.pulseSeq}】[] [lightgray]${event.headline}")
            }
        }
        if (outcome.settlements.any { it.status == "LIQUIDATED" }) {
            val liqCount = outcome.settlements.count { it.status == "LIQUIDATED" }
            logger.info("[StockMarket] 脉冲 #${outcome.pulseSeq} 触发强平 $liqCount 笔，当前水池 ${outcome.payoutPoolMdc} MDC")
        }
    }
}

private fun consumePendingLiquidationAlert(uid: String): MdtStorage.StockV2SettlementNotice? =
    if (uid.isBlank()) null else pendingLiquidationAlerts.remove(uid)

// ==================== UI 上下文与内部榜 ====================
private suspend fun loadPlayerUiContext(player: Player): StockV2PlayerUiContext {
    val uid = PlayerData[player].id
    val authed = PlayerData[player].authed && MdtStorage.isPersistentAccountUid(uid)
    val (eligible, reason) = checkAccountEligibility(player)
    val coreAdmin = isCoreStockAdmin(player)
    val subscribed = alertSubscribedUids.contains(uid)
    if (!authed) {
        val emptyQuotes = StockPlanTier.values().associateWith { computePlanPriceQuote(it, 0L) }
        return StockV2PlayerUiContext(
            authed = false,
            uid = uid,
            eligible = false,
            ineligibleReason = reason,
            isCoreAdmin = coreAdmin,
            alertSubscribed = subscribed,
            snapshot = null,
            effectiveTier = StockPlanTier.FREE,
            netWorthMdc = 0L,
            holdingsValueMdc = 0L,
            openMarginMdc = 0L,
            walletAvailableMdc = 0L,
            transferQuota = StockV2QuotaUsage(0L, StockPlanTier.FREE.transferCap5h, StockPlanTier.FREE.transferCap5h, 0L),
            tradeQuota = StockV2QuotaUsage(0L, StockPlanTier.FREE.tradeCap5h, StockPlanTier.FREE.tradeCap5h, 0L),
            planPrices = emptyQuotes,
            remainingPlanSeconds = 0L,
            canRenewMonth = false,
        )
    }
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowEpochSec = now.epochSecond

    val snap = withContext(Dispatchers.IO) {
        MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowEpochSec)
    }
    val priceMap = cachedMarketSnapshot.symbols.associate { it.symbol to it.lastPriceMilli }
    val (netWorth, holdingsVal, openMargin) = computeNetWorthBreakdown(snap, priceMap)
    val tier = resolveEffectiveTier(snap.account, nowEpochSec)
    val quotes = StockPlanTier.values().associateWith { computePlanPriceQuote(it, netWorth) }
    val remPlanSec = if (tier == StockPlanTier.FREE) 0L else ((snap.account.planExpiresAt?.epochSecond ?: 0L) - nowEpochSec).coerceAtLeast(0L)
    val canRenew = tier != StockPlanTier.FREE && snap.account.planCycle == "MONTH" && remPlanSec <= WEEK_SECONDS
    val walletAvail = (snap.walletCurrentMdc - snap.walletFloorMdc).coerceAtLeast(0).toLong()

    return StockV2PlayerUiContext(
        authed = true,
        uid = uid,
        eligible = eligible,
        ineligibleReason = reason,
        isCoreAdmin = coreAdmin,
        alertSubscribed = subscribed,
        snapshot = snap,
        effectiveTier = tier,
        netWorthMdc = netWorth,
        holdingsValueMdc = holdingsVal,
        openMarginMdc = openMargin,
        walletAvailableMdc = walletAvail,
        transferQuota = computeQuotaUsage(snap.account.quotaTransferEvents, tier.transferCap5h, nowEpochSec),
        tradeQuota = computeQuotaUsage(snap.account.quotaTradeEvents, tier.tradeCap5h, nowEpochSec),
        planPrices = quotes,
        remainingPlanSeconds = remPlanSec,
        canRenewMonth = canRenew,
    )
}

private suspend fun loadInternalBoards(limit: Int = 10): MdtStorage.StockV2InternalBoards {
    val nowMs = System.currentTimeMillis()
    val existing = cachedBoards
    if (existing != null && nowMs - cachedBoardsAtMillis < 10_000L) return existing
    val todayKey = MdtStorage.shanghaiDateString(Instant.now())
    val loaded = withContext(Dispatchers.IO) { MdtStorage.loadStockV2InternalBoards(todayKey, limit) }
    cachedBoards = loaded
    cachedBoardsAtMillis = nowMs
    return loaded
}

// ==================== 全部业务动作（§C7） ====================
private suspend fun doTransferIn(player: Player, amount: Int): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(st))
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")
    if (amount <= 0) return StockV2ActionResult(false, "转入金额必须大于 0 MDC。")

    val uid = PlayerData[player].id
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        val snap = MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowSec)
        val tier = resolveEffectiveTier(snap.account, nowSec)
        MdtStorage.transferStockV2CashIn(uid, amount, isNativeAdmin, levelCode, tier.transferCap5h, nowSec, ip)
    }
    if (res.ok && res.amountMdc > 0) {
        with(trustPoint) { onStockMdcSettled(uid, -res.amountMdc, res.walletAfter, "Stock:transferIn") }
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doTransferOut(player: Player, amount: Int): StockV2ActionResult {
    val st = currentMarketStatus()
    // 文档约定：PvP/沙盒自动休市期间禁止交易、转入与订阅，仍允许转出现金；管理停用退场态额外跳过 5h 配额与资历门槛
    val isExitOnly = st == MarketStatus.CLOSED_ADMIN
    val (okElig, msgElig) = checkAccountEligibility(player, allowExitBypassSeniority = isExitOnly)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    if (amount <= 0) return StockV2ActionResult(false, "转出金额必须大于 0 MDC。")

    val uid = PlayerData[player].id
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        val snap = MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowSec)
        val tier = resolveEffectiveTier(snap.account, nowSec)
        MdtStorage.transferStockV2CashOut(uid, amount, tier.transferCap5h, nowSec, ip, bypassQuota = isExitOnly)
    }
    if (res.ok && res.amountMdc > 0) {
        with(trustPoint) { onStockMdcSettled(uid, res.amountMdc, res.walletAfter, "Stock:transferOut") }
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doSubscribe(
    player: Player,
    tierCode: String,
    cycleCode: String,
    expectedPriceMdc: Long? = null,
): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(st))
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")

    val targetTier = StockPlanTier.fromCode(tierCode)
    val targetCycle = StockPlanCycle.fromCode(cycleCode)
    if (targetTier == StockPlanTier.FREE || targetCycle == null) {
        return StockV2ActionResult(false, "无效的套餐档位或周期。")
    }

    val uid = PlayerData[player].id
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        val snap = MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowSec)
        val curTier = resolveEffectiveTier(snap.account, nowSec)
        val market = MdtStorage.loadStockV2MarketSnapshot()
        cachedMarketSnapshot = market
        val priceMap = market.symbols.associate { it.symbol to it.lastPriceMilli }
        val (netWorth, _, _) = computeNetWorthBreakdown(snap, priceMap)
        val quote = computePlanPriceQuote(targetTier, netWorth)
        if (!quote.eligible) {
            return@withContext MdtStorage.StockV2SubResult(
                ok = false,
                message = "全口径总资产不足（当前 ${formatMdc(netWorth)} / 需达 ${formatMdc(quote.minNetWorthMdc)} MDC）。",
            )
        }
        if (curTier.order > targetTier.order) {
            return@withContext MdtStorage.StockV2SubResult(
                ok = false,
                message = "当前套餐 ${curTier.label} 高于 ${targetTier.label}，到期后方可降档。",
            )
        }
        val isUpgrade = curTier.order < targetTier.order
        val isMonthRenewal = !isUpgrade &&
            curTier == targetTier &&
            targetCycle == StockPlanCycle.MONTH &&
            snap.account.planCycle == "MONTH"
        val grantFreeRegret = targetCycle == StockPlanCycle.MONTH && targetTier.regretRates != null
        MdtStorage.purchaseStockV2Subscription(
            uid = uid,
            targetTier = targetTier.code,
            targetCycle = targetCycle.code,
            durationSeconds = targetCycle.durationSeconds,
            priceCalc = { nw -> computePlanPriceQuote(targetTier, nw).priceFor(targetCycle) },
            minNetWorthMdc = quote.minNetWorthMdc,
            isNativeAdmin = isNativeAdmin,
            effectiveLevelCode = levelCode,
            isUpgrade = isUpgrade,
            isMonthRenewal = isMonthRenewal,
            grantFreeRegret = grantFreeRegret,
            refillRatioPct = poolRefillRatioPct.coerceIn(0, 100),
            poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
            todayKey = todayKey,
            nowEpochSec = nowSec,
            ip = ip,
            expectedPriceMdc = expectedPriceMdc,
        )
    }
    if (res.ok && res.walletDelta != 0) {
        with(trustPoint) { onStockMdcSettled(uid, res.walletDelta, res.walletAfter, "Stock:subscribe") }
    }
    if (res.ok) cachedBoards = null
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doSpotBuy(player: Player, symbol: String, shares: Long): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(st))
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")

    val spec = SYMBOL_SPEC_MAP[symbol.trim().uppercase(Locale.ROOT)]
        ?: return StockV2ActionResult(false, "未找到标的 $symbol。")
    if (shares <= 0L) return StockV2ActionResult(false, "买入股数必须大于 0。")

    val uid = PlayerData[player].id
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        val snap = MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowSec)
        val tier = resolveEffectiveTier(snap.account, nowSec)
        if (tier.order < spec.tierRequired.order) {
            return@withContext MdtStorage.StockV2TradeResult(
                ok = false,
                message = "${spec.name}（${spec.symbol}）需要 ${spec.tierRequired.label} 及以上套餐方可买入。",
            )
        }
        MdtStorage.executeStockV2SpotBuy(
            uid = uid,
            symbol = spec.symbol,
            shares = shares,
            maxHoldingShares = spec.maxHoldingShares,
            requiredTierOrder = spec.tierRequired.order,
            tradeQuotaCap = tier.tradeCap5h,
            nowEpochSec = nowSec,
            ip = ip,
        )
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doSpotSell(player: Player, symbol: String, shares: Long): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st == MarketStatus.HALTED_PVP || st == MarketStatus.HALTED_SANDBOX) {
        return StockV2ActionResult(false, marketStatusDeniedMessage(st, isExitOp = true))
    }
    val isExitOnly = st == MarketStatus.CLOSED_ADMIN
    val (okElig, msgElig) = checkAccountEligibility(player, allowExitBypassSeniority = isExitOnly)
    if (!okElig) return StockV2ActionResult(false, msgElig)

    val spec = SYMBOL_SPEC_MAP[symbol.trim().uppercase(Locale.ROOT)]
        ?: return StockV2ActionResult(false, "未找到标的 $symbol。")
    if (shares <= 0L) return StockV2ActionResult(false, "卖出股数必须大于 0。")

    val uid = PlayerData[player].id
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        MdtStorage.executeStockV2SpotSell(
            uid = uid,
            symbol = spec.symbol,
            shares = shares,
            feeCalc = ::calcSpotSellFee,
            refillRatioPct = poolRefillRatioPct.coerceIn(0, 100),
            poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
            todayKey = todayKey,
            nowEpochSec = nowSec,
            ip = ip,
            noteBuilder = { qty, gross, pnl -> buildSpotSellNote(spec.symbol, qty, gross, pnl) },
            bypassUnlockPulse = isExitOnly,
        )
    }
    if (res.ok) cachedBoards = null
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doOpenLeverage(
    player: Player,
    symbol: String,
    side: String,
    leverage: Int,
    marginMdc: Long,
    tpPct: Int,
    slPct: Int,
): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(st))
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")

    val spec = SYMBOL_SPEC_MAP[symbol.trim().uppercase(Locale.ROOT)]
        ?: return StockV2ActionResult(false, "未找到标的 $symbol。")
    val normSide = when (side.trim().uppercase(Locale.ROOT)) {
        "LONG", "BUY", "UP" -> "LONG"
        "SHORT", "SELL", "DOWN" -> "SHORT"
        else -> return StockV2ActionResult(false, "无效的方向（仅支持买涨/买跌）。")
    }
    if (leverage < 2) return StockV2ActionResult(false, "倍率至少为 2x。")
    if (marginMdc < MIN_LEVERAGE_MARGIN_MDC) return StockV2ActionResult(false, "单笔保证金至少为 $MIN_LEVERAGE_MARGIN_MDC MDC。")

    val uid = PlayerData[player].id
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        val snap = MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowSec)
        val tier = resolveEffectiveTier(snap.account, nowSec)
        if (tier.maxLeverage < 2) {
            return@withContext MdtStorage.StockV2TradeResult(false, "当前 Free 档不开放双向倍率单，请先升级至 Go 及以上套餐。")
        }
        if (tier.order < spec.tierRequired.order) {
            return@withContext MdtStorage.StockV2TradeResult(false, "${spec.name} 需要 ${spec.tierRequired.label} 及以上套餐。")
        }
        if (leverage > tier.maxLeverage) {
            return@withContext MdtStorage.StockV2TradeResult(false, "${tier.label} 套餐最高支持 ${tier.maxLeverage}x 倍率。")
        }
        if (marginMdc > tier.maxMarginMdc) {
            return@withContext MdtStorage.StockV2TradeResult(false, "${tier.label} 套餐单笔保证金上限为 ${formatMdc(tier.maxMarginMdc)} MDC。")
        }
        MdtStorage.openStockV2LeveragePosition(
            uid = uid,
            symbol = spec.symbol,
            side = normSide,
            leverage = leverage,
            marginMdc = marginMdc,
            cushion = leverageCushion(leverage),
            takeProfitPct = tpPct.coerceIn(0, 500),
            stopLossPct = slPct.coerceIn(0, 95),
            maxPulses = leverageMaxPulses(leverage),
            maxConcurrentOpen = tier.maxConcurrentOpen,
            singlePerSymbol = true,
            tradeQuotaCap = tier.tradeCap5h,
            nowEpochSec = nowSec,
            ip = ip,
        )
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doCloseLeverage(player: Player, positionId: Int): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st == MarketStatus.HALTED_PVP || st == MarketStatus.HALTED_SANDBOX) {
        return StockV2ActionResult(false, marketStatusDeniedMessage(st, isExitOp = true))
    }
    val isExitOnly = st == MarketStatus.CLOSED_ADMIN
    val (okElig, msgElig) = checkAccountEligibility(player, allowExitBypassSeniority = isExitOnly)
    if (!okElig) return StockV2ActionResult(false, msgElig)

    val uid = PlayerData[player].id
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        MdtStorage.closeStockV2LeveragePosition(
            uid = uid,
            positionId = positionId,
            taxCalc = ::calcLeverageProfitTax,
            refillRatioPct = poolRefillRatioPct.coerceIn(0, 100),
            poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
            todayKey = todayKey,
            nowEpochSec = nowSec,
            ip = ip,
            noteBuilder = ::buildManualCloseNote,
            bypassMinHoldPulse = isExitOnly,
        )
    }
    if (res.ok) {
        cachedBoards = null
        refreshMarketSnapshot()
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doApplyRegretCard(player: Player, positionId: Int): StockV2ActionResult {
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)

    val uid = PlayerData[player].id
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val prep = withContext(Dispatchers.IO) {
        val snap = MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowSec)
        val tier = resolveEffectiveTier(snap.account, nowSec)
        val pos = snap.recentSettled.firstOrNull { it.id == positionId }
        Triple(snap, tier, pos)
    }
    val (snap, tier, pos) = prep
    if (tier.regretRates == null) {
        return StockV2ActionResult(false, "仅 Plus / Pro / Ultra 套餐支持后悔卡。")
    }
    if (pos == null) {
        return StockV2ActionResult(false, "未找到该笔近期已结算记录。")
    }
    val usePaid = snap.account.freeRegretLeft <= 0
    if (usePaid) {
        val st = withContext(Dispatchers.game) { currentMarketStatus() }
        if (st != MarketStatus.OPEN) {
            return StockV2ActionResult(false, "当前休市或停用期间不可付费加购后悔卡。")
        }
        if (!ensureStockRiskAgreement(player)) {
            return StockV2ActionResult(false, "付费加购后悔卡需先同意 18+ 扩展玩法授权协议（/agreement）。")
        }
        val stAfterAgreement = withContext(Dispatchers.game) { currentMarketStatus() }
        if (stAfterAgreement != MarketStatus.OPEN) {
            return StockV2ActionResult(false, "当前休市或停用期间不可付费加购后悔卡。")
        }
    }

    val res = withContext(Dispatchers.IO) {
        val orderLoss = abs(pos.realizedPnlMdc.coerceAtMost(0L))
        val priceMap = cachedMarketSnapshot.symbols.associate { it.symbol to it.lastPriceMilli }
        val (netWorth, _, _) = computeNetWorthBreakdown(snap, priceMap)
        val cardPrice = if (usePaid) calcPaidRegretCardPrice(tier, netWorth, orderLoss) else 0L

        MdtStorage.applyStockV2RegretCard(
            uid = uid,
            positionId = positionId,
            usePaidCard = usePaid,
            paidCardPriceMdc = cardPrice,
            maxPaidPerCycle = tier.effectivePaidRegretLimit(),
            windowSeconds = regretWindowSeconds.coerceAtLeast(60L),
            refundCalc = { eligLoss -> calcRegretRefund(tier, eligLoss, orderLoss) },
            isNativeAdmin = isNativeAdmin,
            effectiveLevelCode = levelCode,
            refillRatioPct = poolRefillRatioPct.coerceIn(0, 100),
            poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
            todayKey = todayKey,
            nowEpochSec = nowSec,
            ip = ip,
        )
    }
    if (res.ok && res.walletDelta != 0) {
        with(trustPoint) { onStockMdcSettled(uid, res.walletDelta, res.walletAfter, "Stock:regretBuy") }
    }
    return StockV2ActionResult(res.ok, res.message, highlightRefund = if (res.ok) res.refundMdc else 0L)
}

// ==================== 核心 4 级手绘调试动作 ====================
private suspend fun doAdminDrawAppend(player: Player?, symbol: String, tokenRaw: String): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    if (!SYMBOL_SPEC_MAP.containsKey(sym)) return StockV2ActionResult(false, "未知标的：$sym")
    val parsed = parseSingleDrawToken(tokenRaw) ?: return StockV2ActionResult(false, "无效手绘项：$tokenRaw")

    val sizeAfter = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val snap = MdtStorage.loadStockV2MarketSnapshot()
            val cur = snap.symbols.firstOrNull { it.symbol == sym } ?: return@withLock -1
            val list = parseDrawQueueCompact(cur.drawQueueCompact).toMutableList()
            if (list.size >= MAX_DRAW_QUEUE) return@withLock -2
            list += parsed
            MdtStorage.updateStockV2DrawQueue(sym, encodeDrawQueueCompact(list))
            refreshMarketSnapshotLocked()
            list.size
        }
    }
    return when (sizeAfter) {
        -1 -> StockV2ActionResult(false, "未找到标的：$sym")
        -2 -> StockV2ActionResult(false, "$sym 手绘队列已满（最多 $MAX_DRAW_QUEUE 根）。")
        else -> {
            logger.info("[StockMarket] 手绘追加 by=${player?.name ?: "CONSOLE"} sym=$sym token=${parsed.raw} len=$sizeAfter")
            StockV2ActionResult(true, "已为 $sym 追加 ${parsed.displayLabel()}（当前待走 $sizeAfter 根）。")
        }
    }
}

private suspend fun doAdminDrawSet(player: Player?, symbol: String, sequenceRaw: String): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    if (!SYMBOL_SPEC_MAP.containsKey(sym)) return StockV2ActionResult(false, "未知标的：$sym")
    val tokens = sequenceRaw.split(',', ';', ' ').mapNotNull { it.trim().takeIf(String::isNotEmpty)?.let(::parseSingleDrawToken) }
    if (tokens.isEmpty()) return StockV2ActionResult(false, "未解析到有效序列，示例：+5,+12,-15 或 @700,@820")
    val kept = tokens.take(MAX_DRAW_QUEUE)
    withContext(Dispatchers.IO) {
        marketMutex.withLock {
            MdtStorage.updateStockV2DrawQueue(sym, encodeDrawQueueCompact(kept))
            refreshMarketSnapshotLocked()
        }
    }
    logger.info("[StockMarket] 手绘覆盖 by=${player?.name ?: "CONSOLE"} sym=$sym len=${kept.size} raw=${encodeDrawQueueCompact(kept)}")
    return StockV2ActionResult(true, "已设置 $sym 手绘队列（${kept.size} 根）：${kept.joinToString(" ") { it.displayLabel() }}")
}

private suspend fun doAdminDrawPopLast(player: Player?, symbol: String): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    if (!SYMBOL_SPEC_MAP.containsKey(sym)) return StockV2ActionResult(false, "未知标的：$sym")
    val removed = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val snap = MdtStorage.loadStockV2MarketSnapshot()
            val cur = snap.symbols.firstOrNull { it.symbol == sym } ?: return@withLock null
            val list = parseDrawQueueCompact(cur.drawQueueCompact).toMutableList()
            if (list.isEmpty()) return@withLock null
            val last = list.removeAt(list.lastIndex)
            MdtStorage.updateStockV2DrawQueue(sym, encodeDrawQueueCompact(list))
            refreshMarketSnapshotLocked()
            last
        }
    } ?: return StockV2ActionResult(false, "$sym 手绘队列为空。")
    return StockV2ActionResult(true, "已撤销 $sym 末根 ${removed.displayLabel()}。")
}

private suspend fun doAdminDrawClear(player: Player?, symbol: String? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    return if (symbol.isNullOrBlank()) {
        withContext(Dispatchers.IO) {
            marketMutex.withLock {
                MdtStorage.clearAllStockV2DrawQueues()
                refreshMarketSnapshotLocked()
            }
        }
        logger.info("[StockMarket] 清空全部手绘队列 by=${player?.name ?: "CONSOLE"}")
        StockV2ActionResult(true, "已清空全部 8 只标的的手绘队列。")
    } else {
        val sym = symbol.trim().uppercase(Locale.ROOT)
        if (!SYMBOL_SPEC_MAP.containsKey(sym)) return StockV2ActionResult(false, "未知标的：$sym")
        withContext(Dispatchers.IO) {
            marketMutex.withLock {
                MdtStorage.updateStockV2DrawQueue(sym, "")
                refreshMarketSnapshotLocked()
            }
        }
        logger.info("[StockMarket] 清空手绘队列 by=${player?.name ?: "CONSOLE"} sym=$sym")
        StockV2ActionResult(true, "已清空 $sym 的手绘队列。")
    }
}

private suspend fun doAdminStep(player: Player?, count: Int = 1): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val n = count.coerceIn(1, 5)
    val outcomes = mutableListOf<PulseRunOutcome>()
    withContext(Dispatchers.IO) {
        marketMutex.withLock {
            repeat(n) {
                outcomes += executeSinglePulseLocked(roundMillisDelta = 0L)
            }
        }
    }
    outcomes.forEach { dispatchPulseNotifications(it) }
    val last = outcomes.last()
    val liqTotal = outcomes.sumOf { o -> o.settlements.count { it.status == "LIQUIDATED" } }
    logger.info("[StockMarket] 手动步进 by=${player?.name ?: "CONSOLE"} count=$n pulse=${last.pulseSeq} liq=$liqTotal")
    return StockV2ActionResult(true, "已手动推进 $n 根脉冲，当前 #${last.pulseSeq}，强平 $liqTotal 笔。")
}

private suspend fun doAdminTriggerEvent(player: Player?, symbol: String? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    if (sym != null && !SYMBOL_SPEC_MAP.containsKey(sym)) return StockV2ActionResult(false, "未知标的：$sym")
    val outcome = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            executeSinglePulseLocked(roundMillisDelta = 0L, forceEventSymbol = sym ?: "*")
        }
    }
    dispatchPulseNotifications(outcome)
    val headline = outcome.triggeredEvent?.headline ?: "已触发"
    logger.info("[StockMarket] 手动触发事件 by=${player?.name ?: "CONSOLE"} pulse=${outcome.pulseSeq} text=$headline")
    return StockV2ActionResult(true, "已推进脉冲 #${outcome.pulseSeq} 并触发事件：$headline")
}

// ==================== 指令注册（§C6） ====================
command("stock", "打开社区模拟盘或开关个人快讯私发") {
    aliases = listOf("股市", "股票", "stockmarket")
    attr(ClientOnly)
    usage = "[alert <on|off>]"
    body {
        val p = player!!
        if (arg.isNotEmpty() && arg[0].equals("alert", ignoreCase = true)) {
            val uid = PlayerData[p].id
            val mode = arg.getOrNull(1)?.lowercase(Locale.ROOT)
            val nowSub = when (mode) {
                "off" -> {
                    alertSubscribedUids.remove(uid)
                    false
                }
                "on" -> {
                    alertSubscribedUids.add(uid)
                    true
                }
                else -> if (alertSubscribedUids.contains(uid)) {
                    alertSubscribedUids.remove(uid)
                    false
                } else {
                    alertSubscribedUids.add(uid)
                    true
                }
            }
            reply(
                (if (nowSub) "[green]已开启模拟盘快讯私发（仅私发给你，不刷公屏）。" else "[yellow]已关闭模拟盘快讯私发。").with()
            )
            return@body
        }
        launch(Dispatchers.game) { openStockMarketMenu(p) }
    }
}

command("stockadmin", "社区模拟盘管理：状态/步进/手绘K线/触发事件") {
    aliases = listOf("股市管理", "股票管理")
    usage = "<status|step [1..5]|draw <代码> <序列|clear>|draw clearall|event [代码]>"
    requirePermission("wayzer.admin.stockMarket")
    body {
        val sub = arg.getOrNull(0)?.lowercase(Locale.ROOT) ?: "status"
        if (sub != "status" && !isCoreStockAdmin(player)) {
            returnReply("[red]权限受限：模拟盘写操作仅限核心 4 级管理员或控制台（4- 常务管理与 3++ 协管不可控盘）。".with())
        }
        when (sub) {
            "status" -> {
                val snap = cachedMarketSnapshot
                val st = currentMarketStatus()
                val nextSec = secondsUntilNextPulse()
                val nextText = if (nextSec < 0L) "暂停" else formatDurationShort(nextSec)
                val (waterLbl, _) = poolWaterLevelLabel(snap.state.payoutPoolMdc)
                val activeQueues = snap.symbols.mapNotNull { rec ->
                    val q = parseDrawQueueCompact(rec.drawQueueCompact)
                    if (q.isEmpty()) null else "${rec.symbol}(${q.size}):${q.take(3).joinToString(",") { it.displayLabel() }}"
                }
                val queueSummary = if (activeQueues.isEmpty()) "无" else activeQueues.joinToString(" | ")
                reply(
                    ("[cyan]状态=[white]${st.code} [cyan]脉冲=[white]#${snap.state.pulseSeq} [cyan]下次=[white]$nextText " +
                        "[cyan]水池=[white]${snap.state.payoutPoolMdc}($waterLbl) [cyan]销毁=[white]${snap.state.totalBurnedMdc} " +
                        "[cyan]回收=[white]${snap.state.totalRecycledMdc} [cyan]活跃倍率单=[white]${snap.openLeverageCount} " +
                        "[cyan]本局=[white]${effectiveRoundProgressMillis() / 60_000L}/${effectiveRoundMinutes}m " +
                        "[cyan]手绘队列=[yellow]$queueSummary").with()
                )
            }
            "step" -> {
                val cnt = arg.getOrNull(1)?.toIntOrNull() ?: 1
                if (cnt !in 1..5) returnReply("[red]步进次数需在 1..5 之间。".with())
                launch(Dispatchers.game) {
                    val res = doAdminStep(player, cnt)
                    reply((if (res.ok) "[green]${res.message}" else "[red]${res.message}").with())
                }
            }
            "draw" -> {
                val target = arg.getOrNull(1)?.trim()
                if (target.isNullOrEmpty()) {
                    returnReply("[red]用法：/stockadmin draw <代码> <序列|clear> 或 /stockadmin draw clearall".with())
                }
                if (target.equals("clearall", ignoreCase = true)) {
                    launch(Dispatchers.game) {
                        val res = doAdminDrawClear(player, null)
                        reply((if (res.ok) "[green]${res.message}" else "[red]${res.message}").with())
                    }
                    return@body
                }
                val seq = arg.drop(2).joinToString(",").trim()
                if (seq.isEmpty()) {
                    returnReply("[red]用法：/stockadmin draw $target <+5,+12,-15|@700,@820|clear>".with())
                }
                launch(Dispatchers.game) {
                    val res = if (seq.equals("clear", ignoreCase = true)) {
                        doAdminDrawClear(player, target)
                    } else {
                        doAdminDrawSet(player, target, seq)
                    }
                    reply((if (res.ok) "[green]${res.message}" else "[red]${res.message}").with())
                }
            }
            "event" -> {
                val sym = arg.getOrNull(1)?.trim()
                launch(Dispatchers.game) {
                    val res = doAdminTriggerEvent(player, sym)
                    reply((if (res.ok) "[green]${res.message}" else "[red]${res.message}").with())
                }
            }
            else -> reply("[red]用法：/stockadmin <status|step|draw|event>".with())
        }
    }
}
PermissionApi.registerDefault("wayzer.admin.stockMarket", group = "@admin")

// ==================== O(1) 事件监听（SA 事件用 listenTo，原生事件用 listen） ====================
private fun shouldRecordDriver(): Boolean =
    currentMarketStatus() == MarketStatus.OPEN && Groups.player.size() > 0 && !Vars.state.gameOver

listen<EventType.WaveEvent> {
    if (!shouldRecordDriver()) return@listen
    ctrWaves.incrementAndGet()
}

listen<EventType.UnitDestroyEvent> {
    if (!shouldRecordDriver()) return@listen
    ctrUnitDestroys.incrementAndGet()
}

listen<EventType.BlockBuildEndEvent> {
    if (!shouldRecordDriver() || it.breaking) return@listen
    val blockName = it.tile?.block()?.name ?: return@listen
    if (blockName in HIGH_TIER_BLOCKS) {
        ctrHighBlockNet.incrementAndGet()
        ctrHighBlockAbs.incrementAndGet()
    }
}

listen<EventType.BlockDestroyEvent> {
    if (!shouldRecordDriver()) return@listen
    val blockName = it.tile?.block()?.name ?: return@listen
    if (blockName in HIGH_TIER_BLOCKS) {
        ctrHighBlockNet.decrementAndGet()
        ctrHighBlockAbs.incrementAndGet()
    }
}

listenTo<LotteryDrawnEvent> {
    if (!shouldRecordDriver()) return@listenTo
    ctrLotteryDraws.addAndGet(drawCount.coerceAtLeast(1))
}

listenTo<PlayerLikedEvent> {
    if (!shouldRecordDriver()) return@listenTo
    ctrLikes.incrementAndGet()
}

listenTo<PlayerRecognizedEvent> {
    if (!shouldRecordDriver()) return@listenTo
    ctrLikes.incrementAndGet()
}

listenTo<ForumPostCreatedEvent> {
    if (!shouldRecordDriver()) return@listenTo
    ctrForumPosts.incrementAndGet()
}

listenTo<RandomFormChangedEvent> {
    if (!shouldRecordDriver()) return@listenTo
    ctrFormChanges.incrementAndGet()
    if (formCode.equals("catgirl", ignoreCase = true)) {
        ctrCatgirlForms.incrementAndGet()
    }
}

listenTo<ShopPurchaseEvent> {
    if (!shouldRecordDriver()) return@listenTo
    ctrShopBuys.incrementAndGet()
}

listenTo<DatabaseFeatureChangedEvent> {
    if (feature != DatabaseFeature.StockMarket) return@listenTo
    launch(Dispatchers.game) { closeAllStockMenus() }
    launch(Dispatchers.IO) {
        marketMutex.withLock { refreshMarketSnapshotLocked() }
    }
}

private fun maybeTriggerRoundEndEvent() {
    val gen = roundGeneration
    if (settledRoundGeneration == gen) return
    val addMs = inRoundActiveMillis
    val thresholdMs = effectiveRoundMinutes.coerceAtLeast(1) * 60_000L
    if (cachedMarketSnapshot.state.activeRoundMillis + addMs < thresholdMs) return
    settledRoundGeneration = gen
    inRoundActiveMillis = 0L
    launch(Dispatchers.IO) {
        val outcome = marketMutex.withLock {
            val stillOpen = withContext(Dispatchers.game) {
                currentMarketStatus() == MarketStatus.OPEN && roundGeneration == gen
            }
            if (!stillOpen) return@withLock null
            executeSinglePulseLocked(roundMillisDelta = addMs)
        }
        if (outcome != null) dispatchPulseNotifications(outcome)
    }
}

listenTo<wayzer.Maps.GameOverEvent>(Event.Priority.After) {
    if (cancelled) return@listenTo
    if (currentMarketStatus() == MarketStatus.OPEN) {
        maybeTriggerRoundEndEvent()
    }
}

listenTo<wayzer.MapChangeEvent>(Event.Priority.Before) {
    if (currentMarketStatus() == MarketStatus.OPEN && inRoundActiveMillis > 0L) {
        maybeTriggerRoundEndEvent()
    }
}

listen<EventType.ResetEvent> {
    roundGeneration++
    inRoundActiveMillis = 0L
    lastPulseCheckMillis = System.currentTimeMillis()
    closeAllStockMenus()
}

// ==================== 生命周期与定时脉冲循环 ====================
onEnable {
    lastPulseCheckMillis = System.currentTimeMillis()
    openAccumulatedPulseMillis = 0L
    launch(Dispatchers.IO) {
        marketMutex.withLock {
            val todayKey = MdtStorage.shanghaiDateString(Instant.now())
            val snap = MdtStorage.ensureStockV2Initialized(
                seeds = DEFAULT_SYMBOL_SEEDS,
                defaultPoolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
                todayKey = todayKey,
            )
            cachedMarketSnapshot = snap
            runCatching {
                val stats = MdtStorage.getSignInTodayStats(todayKey)
                lastSignInDayKey = todayKey
                lastSignInTotalCount = stats.totalCount
                lastSignInDelta = 0
            }
        }
    }
    loop(Dispatchers.game) {
        delay(5_000L)
        val nowMs = System.currentTimeMillis()
        val dt = (nowMs - lastPulseCheckMillis).coerceIn(0L, 60_000L)
        lastPulseCheckMillis = nowMs
        if (currentMarketStatus() == MarketStatus.OPEN && Groups.player.size() > 0 && !Vars.state.gameOver) {
            inRoundActiveMillis += dt
            openAccumulatedPulseMillis += dt
            ctrOnlineSamples.incrementAndGet()
            ctrOnlineSum.addAndGet(Groups.player.size().toLong())
            val intervalMs = pulseIntervalSeconds.coerceAtLeast(15) * 1_000L
            if (openAccumulatedPulseMillis >= intervalMs) {
                val addMs = inRoundActiveMillis
                inRoundActiveMillis = 0L
                openAccumulatedPulseMillis = 0L
                launch(Dispatchers.IO) {
                    runCatching {
                        val outcome = marketMutex.withLock {
                            val stillOpen = withContext(Dispatchers.game) {
                                currentMarketStatus() == MarketStatus.OPEN && Groups.player.size() > 0 && !Vars.state.gameOver
                            }
                            if (!stillOpen) return@withLock null
                            executeSinglePulseLocked(roundMillisDelta = addMs)
                        }
                        if (outcome != null) dispatchPulseNotifications(outcome)
                    }.onFailure { err ->
                        logger.warning("[StockMarket] 自动脉冲推进失败: ${err.message}")
                    }
                }
            }
        }
    }
}

onDisable {
    closeAllStockMenus()
}

// ==================== MenuV4 前端界面 ====================

private val STOCK_BG_DARK_PLATE = "#161b24ee"
private val STOCK_BG_CHART_WELL = "#10141cd8"
private val STOCK_BG_ALERT_RED = "#381c1ccc"
private val STOCK_BG_ALERT_GOLD = "#332916e0"
private val STOCK_BG_ROW_TINT = "#1a202cee"

private val STOCK_LEVERAGE_CHOICES = listOf(2, 5, 10, 20, 50, 100)

private fun showStockActionToast(player: Player, res: StockV2ActionResult) {
    val color = if (res.ok) MenuV4Theme.SUCCESS else MenuV4Theme.DANGER
    MenuV4Toast.info(player, MenuV4Theme.tint(color, res.message), if (res.ok) 3.0f else 4.2f)
}

private fun positionStatusLabel(status: String): Pair<String, String> = when (status.uppercase()) {
    "OPEN" -> "持仓中" to MenuV4Theme.INFO
    "CLOSED" -> "已平仓" to MenuV4Theme.TEXT_SECONDARY
    "LIQUIDATED" -> "已爆仓" to MenuV4Theme.DANGER
    "AUTO_TP" -> "自动止盈" to COLOR_UP
    "AUTO_SL" -> "自动止损" to MenuV4Theme.WARNING
    "EXPIRED" -> "到期结算" to MenuV4Theme.TEXT_MUTED
    else -> status to MenuV4Theme.TEXT_MUTED
}

private fun tierBadgeBg(tier: StockPlanTier): String = when (tier) {
    StockPlanTier.FREE -> MenuV4Theme.PILL_MUTED_BG
    StockPlanTier.GO -> MenuV4Theme.PILL_INFO_BG
    StockPlanTier.PLUS -> MenuV4Theme.PILL_ACCENT_BG
    StockPlanTier.PRO -> MenuV4Theme.PILL_EPIC_BG
    StockPlanTier.ULTRA -> "#3a1b24e6"
}

private fun planTierSummary(tier: StockPlanTier): String = when (tier) {
    StockPlanTier.FREE -> "5h 划转 ${formatMdc(tier.transferCap5h)} / 成交 ${formatMdc(tier.tradeCap5h)} · 仅现货 · 无后悔卡"
    StockPlanTier.GO -> "5h 划转 ${formatMdc(tier.transferCap5h)} / 成交 ${formatMdc(tier.tradeCap5h)} · 最高 ${tier.maxLeverage}x(单笔≤${formatMdc(tier.maxMarginMdc)}) · 同开 ${tier.maxConcurrentOpen}"
    StockPlanTier.PLUS -> "5h ${formatMdc(tier.transferCap5h)}/${formatMdc(tier.tradeCap5h)} · ${tier.maxLeverage}x(≤${formatMdc(tier.maxMarginMdc)}) · 同开 ${tier.maxConcurrentOpen} · 后悔卡 30/10/1%(顶${formatMdc(tier.regretCapMdc())})"
    StockPlanTier.PRO -> "5h ${formatMdc(tier.transferCap5h)}/${formatMdc(tier.tradeCap5h)} · ${tier.maxLeverage}x(≤${formatMdc(tier.maxMarginMdc)}) · 同开 ${tier.maxConcurrentOpen} · 后悔卡 60.6/18/2%(顶${formatMdc(tier.regretCapMdc())})"
    StockPlanTier.ULTRA -> "5h ${formatMdc(tier.transferCap5h)}/${formatMdc(tier.tradeCap5h)} · ${tier.maxLeverage}x(≤${formatMdc(tier.maxMarginMdc)}) · 同开 ${tier.maxConcurrentOpen} · 后悔卡 91/25/3%(顶${formatMdc(tier.regretCapMdc())})"
}

private fun signedMdcMarkup(value: Long): String = when {
    value > 0L -> MenuV4Theme.tint(COLOR_UP, "+${formatMdc(value)}")
    value < 0L -> MenuV4Theme.tint(COLOR_DOWN, "-${formatMdc(abs(value))}")
    else -> MenuV4Theme.tint(COLOR_FLAT, "0")
}

private fun UiContainerScope.tintedPlate(
    bgColor: String,
    accentBarColor: String? = null,
    padV: Float = 6f,
    padH: Float = 8f,
    align: String = "left",
    cell: UiCellConfig.() -> Unit = { growX(); padBottom(4f) },
    content: UiContainerScope.() -> Unit,
) {
    stack(cell = cell) {
        image("whiteui", scaling = Scaling.stretch, color = bgColor, cell = { fill() })
        table(align = align) {
            if (accentBarColor != null) {
                image("whiteui", width = 3f, scaling = Scaling.stretch, color = accentBarColor, cell = { fillY(); padRight(0f) })
            }
            table(align = align, cell = { growX(); minWidth(0f); pad(padV, padH) }) {
                defaults { minWidth(0f) }
                content()
            }
        }
    }
}

private fun UiContainerScope.stockResponsiveModal(
    desktopWidth: Float = 560f,
    compactWidth: Float = 412f,
    breakpoint: Int = 600,
    background: String = MenuV4Theme.SURFACE_TOOLBAR,
    margin: Float = 10f,
    content: UiContainerScope.(isCompact: Boolean, innerWidth: Float, pfx: String) -> Unit,
) {
    val safeCompact = compactWidth.coerceAtMost(desktopWidth)
    val wideInner = (desktopWidth - margin * 2f - 4f).coerceAtLeast(180f)
    val compactMargin = (margin - 2f).coerceAtLeast(6f)
    val compactInner = (safeCompact - compactMargin * 2f - 4f).coerceAtLeast(160f)
    condition("width >= $breakpoint", align = "center", cell = { align("center") }) {
        table(background = background, margin = margin, cell = { width(desktopWidth); pad(2f) }) {
            defaults { minWidth(0f); maxWidth(wideInner) }
            content(false, wideInner, "d_")
        }
    }
    condition("width < $breakpoint", align = "center", cell = { align("center") }) {
        table(background = background, margin = compactMargin, cell = { width(safeCompact); pad(2f) }) {
            defaults { minWidth(0f); maxWidth(compactInner) }
            content(true, compactInner, "c_")
        }
    }
}

private fun UiContainerScope.renderMiniSparkBars(
    bars: List<StockV2Bar>,
    fallbackPriceMilli: Long,
    heightPx: Float = 30f,
    count: Int = 6,
) {
    val recent = if (bars.isEmpty()) {
        listOf(StockV2Bar(0L, fallbackPriceMilli, fallbackPriceMilli, fallbackPriceMilli, fallbackPriceMilli))
    } else {
        bars.takeLast(count)
    }
    val minLow = recent.minOf { min(it.lowMilli, min(it.openMilli, it.closeMilli)) }
    val maxHigh = recent.maxOf { max(it.highMilli, max(it.openMilli, it.closeMilli)) }
    val span = (maxHigh - minLow).coerceAtLeast(1L).toDouble()
    val hInt = heightPx.roundToInt().coerceAtLeast(12)

    stack(cell = { width(56f); height(heightPx) }) {
        image("whiteui", scaling = Scaling.stretch, color = STOCK_BG_CHART_WELL, cell = { fill() })
        table(align = "bottom", cell = { grow(); pad(2f) }) {
            val innerH = (hInt - 4).coerceAtLeast(8)
            val missing = (count - recent.size).coerceAtLeast(0)
            repeat(missing) {
                space(width = 6f, height = innerH.toFloat(), cell = { growX(); uniformX(); minWidth(0f); pad(0f, 1f) })
            }
            for (bar in recent) {
                val color = changeColor(bar.closeMilli, bar.openMilli)
                val lo = min(bar.openMilli, bar.closeMilli)
                val hi = max(bar.openMilli, bar.closeMilli)
                val botPx = (((lo - minLow) / span) * innerH).roundToInt().coerceIn(0, innerH - 3)
                val topPx = (((hi - minLow) / span) * innerH).roundToInt().coerceIn(botPx + 3, innerH)
                val bodyPx = (topPx - botPx).coerceAtLeast(3)
                val emptyTop = (innerH - topPx).coerceAtLeast(0)
                table(align = "bottom", cell = { growX(); uniformX(); minWidth(0f); height(innerH.toFloat()); pad(0f, 1f) }) {
                    if (emptyTop > 0) {
                        space(height = emptyTop.toFloat(), cell = { growX(); height(emptyTop.toFloat()) })
                        row()
                    }
                    image("whiteui", height = bodyPx.toFloat(), scaling = Scaling.stretch, color = color, cell = { growX(); height(bodyPx.toFloat()) })
                    if (botPx > 0) {
                        row()
                        space(height = botPx.toFloat(), cell = { growX(); height(botPx.toFloat()) })
                    }
                }
            }
        }
    }
}

private fun UiContainerScope.renderOhlcChart(
    bars: List<StockV2Bar>,
    pendingCount: Int = 0,
    fallbackPriceMilli: Long,
    currentPriceMilli: Long,
    liqPriceMilli: Long? = null,
    maxBars: Int = 16,
    chartHeight: Float = 112f,
) {
    val visible = if (bars.isEmpty()) {
        listOf(StockV2Bar(0L, fallbackPriceMilli, fallbackPriceMilli, fallbackPriceMilli, fallbackPriceMilli))
    } else {
        bars.takeLast(maxBars)
    }
    val realStartPending = (visible.size - pendingCount).coerceIn(0, visible.size)
    val minLow = visible.minOf { min(it.lowMilli, min(it.openMilli, it.closeMilli)) }
    val maxHigh = visible.maxOf { max(it.highMilli, max(it.openMilli, it.closeMilli)) }
    val span = (maxHigh - minLow).coerceAtLeast(1L).toDouble()
    val innerH = (chartHeight - 10f).roundToInt().coerceAtLeast(40)

    stack(cell = { growX(); height(chartHeight); minWidth(0f) }) {
        image("whiteui", scaling = Scaling.stretch, color = STOCK_BG_CHART_WELL, cell = { fill() })
        table(align = "bottom", cell = { grow(); pad(5f, 6f) }) {
            visible.forEachIndexed { idx, bar ->
                val isPending = idx >= realStartPending
                val baseColor = changeColor(bar.closeMilli, bar.openMilli)
                val bodyColor = if (isPending) {
                    when (baseColor) {
                        COLOR_UP -> "#ff9e9e"
                        COLOR_DOWN -> "#8cf0a8"
                        else -> "#a8b2c4"
                    }
                } else {
                    baseColor
                }
                val wickColor = if (isPending) "#ffd37f" else bodyColor
                val lowPx = (((bar.lowMilli - minLow) / span) * innerH).roundToInt().coerceIn(0, innerH - 3)
                val highPx = (((bar.highMilli - minLow) / span) * innerH).roundToInt().coerceIn(lowPx + 3, innerH)
                val bodyLoMilli = min(bar.openMilli, bar.closeMilli)
                val bodyHiMilli = max(bar.openMilli, bar.closeMilli)
                val bodyBotPx = (((bodyLoMilli - minLow) / span) * innerH).roundToInt().coerceIn(lowPx, highPx - 3)
                val bodyTopPx = (((bodyHiMilli - minLow) / span) * innerH).roundToInt().coerceIn(bodyBotPx + 3, highPx)

                val topGap = (innerH - highPx).coerceAtLeast(0)
                val upperWick = (highPx - bodyTopPx).coerceAtLeast(0)
                val bodyH = (bodyTopPx - bodyBotPx).coerceAtLeast(3)
                val lowerWick = (bodyBotPx - lowPx).coerceAtLeast(0)
                val botGap = lowPx.coerceAtLeast(0)

                table(align = "bottom", cell = { growX(); uniformX(); minWidth(0f); height(innerH.toFloat()); pad(0f, 1.5f) }) {
                    if (topGap > 0) {
                        space(height = topGap.toFloat(), cell = { height(topGap.toFloat()) })
                        row()
                    }
                    if (upperWick > 0) {
                        image("whiteui", width = 2f, height = upperWick.toFloat(), scaling = Scaling.stretch, color = wickColor, cell = { width(2f); height(upperWick.toFloat()); align("center") })
                        row()
                    }
                    image("whiteui", height = bodyH.toFloat(), scaling = Scaling.stretch, color = bodyColor, cell = { growX(); minWidth(0f); height(bodyH.toFloat()) })
                    if (lowerWick > 0) {
                        row()
                        image("whiteui", width = 2f, height = lowerWick.toFloat(), scaling = Scaling.stretch, color = wickColor, cell = { width(2f); height(lowerWick.toFloat()); align("center") })
                    }
                    if (botGap > 0) {
                        row()
                        space(height = botGap.toFloat(), cell = { height(botGap.toFloat()) })
                    }
                }
            }
        }
    }
    row()
    table(align = "left", cell = { growX(); padTop(3f); padBottom(2f) }) {
        label(
            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "高")} ${MenuV4Theme.tint(COLOR_UP, formatPrice(maxHigh))}",
            align = "left",
            cell = { growX(); minWidth(0f) },
        )
        label(
            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, formatPrice(currentPriceMilli))}",
            align = "center",
            cell = { growX(); minWidth(0f) },
        )
        label(
            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "低")} ${MenuV4Theme.tint(COLOR_DOWN, formatPrice(minLow))}",
            align = "right",
            cell = { growX(); minWidth(0f) },
        )
    }
    if (liqPriceMilli != null && liqPriceMilli > 0L) {
        row()
        tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.DANGER, padV = 3f, padH = 6f, cell = { growX(); padTop(2f) }) {
            label(
                "${MenuV4Theme.tint(MenuV4Theme.DANGER, "爆仓红线价")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, formatPrice(liqPriceMilli))} MDC  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "（脉冲插针触及即强制结算）")}",
                align = "left",
                wrap = true,
                cell = { growX(); minWidth(0f) },
            )
        }
    }
}

private fun simulatePendingBars(
    lastPriceMilli: Long,
    basePulseSeq: Long,
    queue: List<StockV2DrawToken>,
): List<StockV2Bar> {
    val out = mutableListOf<StockV2Bar>()
    var open = lastPriceMilli.coerceAtLeast(MIN_PRICE_MILLI)
    queue.forEachIndexed { i, tok ->
        val close = if (tok.isAbs) {
            tok.value.coerceAtLeast(MIN_PRICE_MILLI)
        } else {
            ((open * (10_000L + tok.value)) / 10_000.0).roundToLong().coerceAtLeast(MIN_PRICE_MILLI)
        }
        val spread = abs(close - open).coerceAtLeast((open * 0.015).roundToLong())
        val wick = if (tok.isSpike) (spread * 1.4).roundToLong() else (spread * 0.35).roundToLong()
        val high = max(open, close) + wick
        val low = (min(open, close) - wick).coerceAtLeast(MIN_PRICE_MILLI)
        out += StockV2Bar(basePulseSeq + i + 1L, open, high, low, close)
        open = close
    }
    return out
}

// ==================== 爆仓震撼结算弹窗 ====================

private suspend fun openLiquidationAlertModal(
    player: Player,
    notice: MdtStorage.StockV2SettlementNotice,
    ctx: StockV2PlayerUiContext,
) {
    val spec = SYMBOL_SPEC_MAP[notice.symbol]
    val displayName = spec?.name ?: notice.symbol
    val sideText = if (notice.side.equals("SHORT", ignoreCase = true)) "做空" else "做多"
    val posRecord = ctx.snapshot?.recentSettled?.firstOrNull { it.id == notice.positionId }
    val regret = if (posRecord != null) previewRegretCard(ctx, posRecord) else null

    MenuV4.openModal(player, title = "强制平仓警示", layer = MenuV4Layer.MODAL) {
        ui {
            val closeAct = action("stock_liq_ack") { menu.close() }
            val regretAct = action("stock_liq_regret") {
                val p = regret ?: return@action
                val confirmMsg = buildString {
                    append("确认对 ").append(MenuV4Theme.tint(MenuV4Theme.ACCENT, "${displayName}(${notice.symbol})")).append(" 爆仓单使用后悔卡？\n")
                    append("预计挽回：").append(MenuV4Theme.tint(MenuV4Theme.ACCENT, "+${formatMdc(p.refundMdc)} MDC")).append('\n')
                    if (p.usePaidCard) {
                        append("将消耗加购费：").append(MenuV4Theme.tint(MenuV4Theme.WARNING, "${formatMdc(p.cardPriceMdc)} MDC"))
                    } else {
                        append(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "消耗 1 次月卡免费后悔机会"))
                    }
                }
                val ok = MenuV4.confirm(
                    player = player,
                    title = "确认使用后悔卡",
                    message = confirmMsg,
                    confirmText = MenuV4Theme.tint(MenuV4Theme.ACCENT, "立即挽回"),
                    confirmIcon = "undo",
                )
                if (ok) {
                    val res = doApplyRegretCard(player, notice.positionId)
                    showStockActionToast(player, res)
                    if (res.ok) menu.close()
                }
            }
            stockResponsiveModal(desktopWidth = 480f, compactWidth = 396f, breakpoint = 520, margin = 10f) { _, _, _ ->
                tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.DANGER, padV = 10f, padH = 12f, align = "center", cell = { growX(); padBottom(8f) }) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.DANGER, "你的 ${notice.leverage}x $sideText 仓位已触发强制平仓"),
                        style = "outlineLabel",
                        align = "center",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                    row()
                    label(
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "$displayName (${notice.symbol})")}\n" +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "开仓价")} ${formatPrice(notice.entryPriceMilli)}  →  " +
                            "${MenuV4Theme.tint(MenuV4Theme.DANGER, "击穿价 ${formatPrice(notice.closePriceMilli)}")}\n" +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "本笔损失")} ${MenuV4Theme.tint(MenuV4Theme.DANGER, "-${formatMdc(abs(notice.realizedPnlMdc))} MDC")}  " +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "(已保护不穿仓)")}",
                        align = "center",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "风险提示：高倍率合约极易在单次脉冲插针中归零，40% 进全服水池，60% 永久销毁。模拟盘仅供娱乐，请理性控制仓位。"),
                        align = "center",
                        wrap = true,
                        cell = { growX(); minWidth(0f) },
                    )
                }
                if (regret != null && regret.eligible) {
                    row()
                    iconTextButton(
                        id = "stock_liq_regret_btn",
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "使用后悔卡挽回 +${formatMdc(regret.refundMdc)} MDC"),
                        icon = "undo",
                        iconColor = MenuV4Theme.ACCENT,
                        style = "defaultt",
                        action = regretAct,
                        cell = { growX(); height(46f); padBottom(4f) },
                    )
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${regret.reason} · 剩余窗口 ${formatDurationShort(regret.remainingWindowSec)}"),
                        align = "center",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                }
                row()
                iconTextButton(
                    id = "stock_liq_ack_btn",
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "我知道了，进入模拟盘"),
                    icon = "ok",
                    style = "flatBordert",
                    action = closeAct,
                    cell = { growX(); height(42f) },
                )
            }
        }
    }
}

// ==================== 个股详情与下单弹窗 ====================

private suspend fun openSymbolDetailModal(
    player: Player,
    symbol: String,
    onJumpToPlan: () -> Unit,
) {
    var mode = "SPOT" // SPOT / LEV
    var spotSide = "BUY" // BUY / SELL
    var spotShares = 1
    var levSide = "LONG" // LONG / SHORT
    var levMultiplier = 5
    var levMargin = 50
    var useTp = true
    var useSl = true

    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.fillScreen = false
        this.rootAlign = "center"
        val market = getCachedMarketSnapshot()
        val rec = market.symbols.firstOrNull { it.symbol.equals(symbol, ignoreCase = true) }
        val spec = SYMBOL_SPEC_MAP[symbol.uppercase()]
        if (rec == null) {
            this.title = "标的详情"
            ui {
                stockResponsiveModal(desktopWidth = 440f, compactWidth = 380f) { _, _, _ ->
                    emptyState("未找到标的 $symbol")
                }
            }
            return@MenuV4
        }
        val ctx = loadPlayerUiContext(player)
        val status = currentMarketStatus()
        val isExitOnly = status == MarketStatus.CLOSED_ADMIN
        val isHalted = status == MarketStatus.HALTED_PVP || status == MarketStatus.HALTED_SANDBOX
        val reqTier = StockPlanTier.fromCode(rec.tierRequired)
        val unlocked = ctx.authed && ctx.effectiveTier.order >= reqTier.order
        val holding = ctx.snapshot?.holdings?.firstOrNull { it.symbol == rec.symbol }
        val heldShares = holding?.shares ?: 0L
        val unlockPulse = holding?.unlockPulse ?: 0L
        val pulseSeq = market.state.pulseSeq
        val spotLockedPulses = if (isExitOnly) 0L else (unlockPulse - pulseSeq).coerceAtLeast(0L)
        val openLevForSym = ctx.snapshot?.openPositions?.firstOrNull { it.symbol == rec.symbol && it.status == "OPEN" }
        val cashMdc = ctx.snapshot?.account?.cashMdc ?: 0L
        val maxHolding = spec?.maxHoldingShares ?: 30L
        val bars = parseBarsCompact(rec.barsCompact)
        val maxLevAllowed = ctx.effectiveTier.maxLeverage
        val maxMarginAllowed = ctx.effectiveTier.maxMarginMdc

        if (maxLevAllowed >= 2) {
            levMultiplier = STOCK_LEVERAGE_CHOICES.filter { it <= maxLevAllowed }
                .minByOrNull { abs(it - levMultiplier) } ?: 2
        }
        if (maxMarginAllowed >= MIN_LEVERAGE_MARGIN_MDC) {
            levMargin = levMargin.coerceIn(MIN_LEVERAGE_MARGIN_MDC.toInt(), maxMarginAllowed.toInt())
        }

        val chgColor = changeColor(rec.lastPriceMilli, rec.dayOpenMilli)
        val pctDay = formatPct(rec.lastPriceMilli, rec.dayOpenMilli)
        val pctPrev = formatPct(rec.lastPriceMilli, rec.prevPriceMilli)

        this.title = "${rec.name} (${rec.symbol})"
        ui {
            val refreshAct = action("stock_dtl_refresh") { menu.send() }
            val jumpPlanAct = action("stock_dtl_jump_plan") {
                onJumpToPlan()
                menu.close()
            }
            val modeSpotAct = action("stock_mode_spot") {
                mode = "SPOT"
                menu.send()
            }
            val modeLevAct = action("stock_mode_lev") {
                mode = "LEV"
                menu.send()
            }
            val spotBuyTabAct = action("stock_spot_buy_tab") {
                spotSide = "BUY"
                spotShares = 1
                menu.send()
            }
            val spotSellTabAct = action("stock_spot_sell_tab") {
                spotSide = "SELL"
                spotShares = 1
                menu.send()
            }
            val levLongAct = action("stock_side_LONG") {
                levSide = "LONG"
                menu.send()
            }
            val levShortAct = action("stock_side_SHORT") {
                levSide = "SHORT"
                menu.send()
            }
            val quickTopupAct = action("stock_dtl_topup") {
                if (!ctx.authed) {
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.WARNING, "请先登录正式账号"), 3f)
                    return@action
                }
                val needed = if (mode == "SPOT") {
                    val cost = roundHalfUpMilliToMdc(spotShares.toLong(), rec.lastPriceMilli)
                    (cost - cashMdc).coerceAtLeast(100L)
                } else {
                    (levMargin.toLong() - cashMdc).coerceAtLeast(100L)
                }
                val maxCanIn = min(ctx.walletAvailableMdc, ctx.transferQuota.remaining).coerceAtMost(Int.MAX_VALUE.toLong())
                val amt = min(needed, maxCanIn).toInt()
                if (amt <= 0) {
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.DANGER, "主钱包可用余额或 5h 划转额度不足"), 3.5f)
                    return@action
                }
                val res = doTransferIn(player, amt)
                showStockActionToast(player, res)
                menu.send()
            }

            stockResponsiveModal(desktopWidth = 560f, compactWidth = 412f, breakpoint = 600, margin = 10f) { isCompact, innerWidth, pfx ->
                val paneContentW = (innerWidth - 18f).coerceAtLeast(180f)
                // 弹窗顶部摘要
                table(align = "left", cell = { growX(); padBottom(4f) }) {
                    table(align = "left", cell = { growX(); minWidth(0f) }) {
                        label(
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, rec.name)} ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, rec.symbol)}",
                            style = "outlineLabel",
                            align = "left",
                            cell = { padRight(6f) },
                        )
                        pillTag(
                            text = MenuV4Theme.tint(reqTier.colorHex, reqTier.label),
                            bgColor = tierBadgeBg(reqTier),
                            accentBarColor = reqTier.colorHex,
                        )
                    }
                    label(
                        "${MenuV4Theme.tint(chgColor, "${formatPrice(rec.lastPriceMilli)} MDC")}  ${MenuV4Theme.tint(chgColor, pctDay)}",
                        style = "outlineLabel",
                        align = "right",
                        cell = { padLeft(6f) },
                    )
                    imageButton(
                        icon = "refresh",
                        style = "clearNonei",
                        iconSize = 18f,
                        action = refreshAct,
                        cell = { size(32f); padLeft(4f) },
                    )
                }
                row()
                label(
                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "上脉冲")} ${MenuV4Theme.tint(changeColor(rec.lastPriceMilli, rec.prevPriceMilli), pctPrev)}  ·  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "基准")} ${formatPrice(rec.basePriceMilli)}  ·  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "持仓")} ${heldShares}/${maxHolding} 股  ·  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现金")} ${formatMdc(cashMdc)}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padBottom(4f) },
                )
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 2f)
                row()

                val bodyBuilder: UiContainerScope.() -> Unit = {
                    // 原生 OHLC 条形图
                    renderOhlcChart(
                        bars = bars,
                        fallbackPriceMilli = rec.basePriceMilli,
                        currentPriceMilli = rec.lastPriceMilli,
                        liqPriceMilli = openLevForSym?.liqPriceMilli,
                        maxBars = if (isCompact) 10 else 16,
                        chartHeight = if (isCompact) 96f else 112f,
                    )
                    row()
                    // 驱动因子卡片
                    tintedPlate(bgColor = STOCK_BG_ROW_TINT, accentBarColor = MenuV4Theme.INFO, padV = 5f, padH = 8f, cell = { growX(); padTop(4f); padBottom(6f) }) {
                        label(
                            "${MenuV4Theme.tint(MenuV4Theme.INFO, "驱动因子")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, buildSymbolDriverSummary(rec.symbol))}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f) },
                        )
                        if (rec.lastEventText.isNotBlank()) {
                            row()
                            label(
                                "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "最近快讯")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, rec.lastEventText)}",
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f); padTop(2f) },
                            )
                        }
                    }
                    row()

                    // 模式切换：买/卖现货 vs 双向倍率单
                    table(cell = { growX(); padBottom(6f) }) {
                        defaults { height(36f); pad(2f); growX(); uniformX(); minWidth(0f) }
                        button(
                            text = if (mode == "SPOT") MenuV4Theme.tint(MenuV4Theme.ACCENT, "买/卖现货") else "买/卖现货",
                            style = "flatTogglet",
                            checked = mode == "SPOT",
                            id = "${pfx}stock_mode_spot",
                            action = modeSpotAct,
                        )
                        button(
                            text = if (mode == "LEV") MenuV4Theme.tint(MenuV4Theme.ACCENT, "双向倍率单") else "双向倍率单",
                            style = "flatTogglet",
                            checked = mode == "LEV",
                            id = "${pfx}stock_mode_lev",
                            action = modeLevAct,
                        )
                    }
                    row()

                    // 状态/权限提示
                    if (!ctx.authed) {
                        tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.WARNING, cell = { growX(); padBottom(6f) }) {
                            label(
                                MenuV4Theme.tint(MenuV4Theme.WARNING, "游客只读模式：登录后即可转入 MDC 参与现货与倍率交易。"),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                    } else if (!ctx.eligible) {
                        tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.DANGER, cell = { growX(); padBottom(6f) }) {
                            label(
                                MenuV4Theme.tint(MenuV4Theme.DANGER, ctx.ineligibleReason.ifBlank { "当前账号暂不满足交易准入门槛" }),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                    } else if (isHalted) {
                        tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.WARNING, cell = { growX(); padBottom(6f) }) {
                            label(
                                MenuV4Theme.tint(MenuV4Theme.WARNING, marketStatusDeniedMessage(status, false)),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                    } else if (isExitOnly) {
                        tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.TEXT_MUTED, cell = { growX(); padBottom(6f) }) {
                            label(
                                MenuV4Theme.tint(MenuV4Theme.WARNING, "当前处于管理停用退场态：仅允许卖出已有现货与平仓，禁止买入/开仓。"),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                    }

                    if (mode == "SPOT") {
                        // 买/卖方向
                        table(cell = { growX(); padBottom(6f) }) {
                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            button(
                                text = if (spotSide == "BUY") MenuV4Theme.tint(COLOR_UP, "买入现货") else "买入现货",
                                style = "flatTogglet",
                                checked = spotSide == "BUY",
                                action = spotBuyTabAct,
                            )
                            button(
                                text = if (spotSide == "SELL") MenuV4Theme.tint(COLOR_DOWN, "卖出现货 ($heldShares)") else "卖出现货 ($heldShares)",
                                style = "flatTogglet",
                                checked = spotSide == "SELL",
                                action = spotSellTabAct,
                            )
                        }
                        row()

                        if (spotSide == "BUY" && ctx.authed && !unlocked) {
                            tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = reqTier.colorHex, cell = { growX(); padBottom(6f) }) {
                                label(
                                    MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "该标的为 ${reqTier.label} 专属，当前套餐 ${ctx.effectiveTier.label} 仅可看盘。"),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f); padBottom(4f) },
                                )
                                row()
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "前往升级套餐"),
                                    icon = "star",
                                    iconColor = MenuV4Theme.ACCENT,
                                    style = "flatBordert",
                                    action = jumpPlanAct,
                                    cell = { height(36f); align("left") },
                                )
                            }
                        } else {
                            val remainCap = (maxHolding - heldShares).coerceAtLeast(0L)
                            val maxQty = if (spotSide == "BUY") {
                                remainCap.coerceAtMost(200L).toInt()
                            } else {
                                heldShares.coerceAtMost(200L).toInt()
                            }
                            if (maxQty >= 1) {
                                spotShares = spotShares.coerceIn(1, maxQty)
                            }
                            val estCost = roundHalfUpMilliToMdc(spotShares.toLong(), rec.lastPriceMilli)
                            val estFee = if (spotSide == "SELL") calcSpotSellFee(estCost) else 0L
                            val estNet = (estCost - estFee).coerceAtLeast(0L)

                            val sliderId = "${pfx}stock_spot_qty"
                            if (maxQty >= 2) {
                                slider(
                                    id = sliderId,
                                    min = 1f,
                                    max = maxQty.toFloat(),
                                    step = 1f,
                                    value = spotShares.toFloat(),
                                    label = "股数",
                                    height = 38f,
                                    cell = { growX(); padBottom(4f) },
                                )
                                row()
                            } else {
                                label(
                                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, if (maxQty == 1) "可操作股数：1 股" else if (spotSide == "BUY") "已达单股持仓上限（$maxHolding 股）" else "当前无现货可卖"),
                                    align = "left",
                                    cell = { growX(); minWidth(0f); padBottom(4f) },
                                )
                                row()
                            }

                            // 3 快捷按钮
                            val q1 = 1
                            val q2 = (maxQty / 2).coerceAtLeast(1)
                            val q3 = maxQty.coerceAtLeast(1)
                            table(cell = { growX(); padBottom(6f) }) {
                                defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                button("1 股", style = "flatBordert", disabled = maxQty < 1, action = action("${pfx}sq1") { spotShares = q1; menu.send() })
                                button("半仓 ($q2)", style = "flatBordert", disabled = maxQty < 2, action = action("${pfx}sq2") { spotShares = q2; menu.send() })
                                button("最大 ($q3)", style = "flatBordert", disabled = maxQty < 1, action = action("${pfx}sq3") { spotShares = q3; menu.send() })
                            }
                            row()

                            label(
                                if (spotSide == "BUY") {
                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "预计成交")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(estCost)} MDC")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "（买入无税，1 脉冲后解锁）")}"
                                } else {
                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "预计到账")} ${MenuV4Theme.tint(MenuV4Theme.SUCCESS, "${formatMdc(estNet)} MDC")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "（印花税 ${formatMdc(estFee)} MDC）")}"
                                },
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f); padBottom(4f) },
                            )
                            if (spotSide == "SELL" && spotLockedPulses > 0L) {
                                row()
                                label(
                                    MenuV4Theme.tint(MenuV4Theme.WARNING, "持仓锁定期：还需 $spotLockedPulses 根脉冲解锁后可卖出。"),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f); padBottom(4f) },
                                )
                            }
                            val needTopup = ctx.authed && spotSide == "BUY" && maxQty >= 1 && cashMdc < estCost && !isExitOnly && !isHalted
                            if (needTopup) {
                                row()
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "现金不足，一键从主钱包补划 ${formatMdc(estCost - cashMdc)} MDC"),
                                    icon = "add",
                                    iconColor = MenuV4Theme.INFO,
                                    style = "flatBordert",
                                    action = quickTopupAct,
                                    cell = { growX(); height(36f); padBottom(4f) },
                                )
                            }
                            row()
                            val submitDisabled = !ctx.authed || (!ctx.eligible && !(spotSide == "SELL" && isExitOnly)) || maxQty < 1 || isHalted ||
                                (spotSide == "BUY" && isExitOnly) ||
                                (spotSide == "SELL" && spotLockedPulses > 0L)
                            val submitAct = action("${pfx}stock_spot_submit") { res ->
                                val chosen = if (maxQty >= 2) (res.int(sliderId) ?: spotShares).coerceIn(1, maxQty) else 1
                                spotShares = chosen
                                val cost = roundHalfUpMilliToMdc(chosen.toLong(), rec.lastPriceMilli)
                                val titleStr = if (spotSide == "BUY") "确认买入现货" else "确认卖出现货"
                                val msg = if (spotSide == "BUY") {
                                    "买入 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name}(${rec.symbol})")} × $chosen 股\n" +
                                        "按最新价约 ${formatMdc(cost)} MDC，买入后需等待 1 根脉冲解锁。"
                                } else {
                                    val fee = calcSpotSellFee(cost)
                                    "卖出 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name}(${rec.symbol})")} × $chosen 股\n" +
                                        "预计到账约 ${formatMdc((cost - fee).coerceAtLeast(0L))} MDC（含印花税 ${formatMdc(fee)} MDC）。"
                                }
                                val ok = MenuV4.confirm(player, titleStr, msg, confirmText = MenuV4Theme.tint(if (spotSide == "BUY") COLOR_UP else COLOR_DOWN, titleStr))
                                if (ok) {
                                    val actRes = if (spotSide == "BUY") doSpotBuy(player, rec.symbol, chosen.toLong()) else doSpotSell(player, rec.symbol, chosen.toLong())
                                    showStockActionToast(player, actRes)
                                    menu.send()
                                }
                            }
                            iconTextButton(
                                text = MenuV4Theme.tint(if (spotSide == "BUY") COLOR_UP else COLOR_DOWN, if (spotSide == "BUY") "确认买入" else "确认卖出"),
                                icon = "ok",
                                iconColor = if (spotSide == "BUY") COLOR_UP else COLOR_DOWN,
                                style = "defaultt",
                                disabled = submitDisabled,
                                action = submitAct,
                                cell = { growX(); height(42f) },
                            )
                        }
                    } else {
                        // 双向倍率单
                        if (ctx.authed && (maxLevAllowed < 2 || !unlocked)) {
                            tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.WARNING, cell = { growX(); padBottom(6f) }) {
                                val reason = if (maxLevAllowed < 2) {
                                    "当前 Free 套餐不支持双向倍率单，请升级至 Go 及以上套餐解锁最高 100x。"
                                } else {
                                    "该标的需 ${reqTier.label} 套餐解锁，当前为 ${ctx.effectiveTier.label}。"
                                }
                                label(reason, align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) })
                                row()
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "前往升级套餐"),
                                    icon = "star",
                                    iconColor = MenuV4Theme.ACCENT,
                                    style = "flatBordert",
                                    action = jumpPlanAct,
                                    cell = { height(36f); align("left") },
                                )
                            }
                        } else {
                            // 做多 / 做空
                            table(cell = { growX(); padBottom(4f) }) {
                                defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                button(
                                    text = if (levSide == "LONG") MenuV4Theme.tint(COLOR_UP, "做多 LONG") else "做多 LONG",
                                    style = "flatTogglet",
                                    checked = levSide == "LONG",
                                    action = levLongAct,
                                )
                                button(
                                    text = if (levSide == "SHORT") MenuV4Theme.tint(COLOR_DOWN, "做空 SHORT") else "做空 SHORT",
                                    style = "flatTogglet",
                                    checked = levSide == "SHORT",
                                    action = levShortAct,
                                )
                            }
                            row()
                            // 倍率选择
                            val effChoices = STOCK_LEVERAGE_CHOICES.filter { it <= max(maxLevAllowed, 5) }
                            table(cell = { growX(); padBottom(4f) }) {
                                defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                for (lv in effChoices) {
                                    val lockedLv = ctx.authed && lv > maxLevAllowed
                                    button(
                                        text = if (levMultiplier == lv) MenuV4Theme.tint(MenuV4Theme.ACCENT, "${lv}x") else "${lv}x",
                                        style = "flatTogglet",
                                        checked = levMultiplier == lv,
                                        disabled = lockedLv,
                                        action = action("${pfx}slv_$lv") { levMultiplier = lv; menu.send() },
                                    )
                                }
                            }
                            row()
                            // 保证金滑条
                            val minM = MIN_LEVERAGE_MARGIN_MDC.toInt()
                            val capM = maxMarginAllowed.coerceAtLeast(100L).coerceAtMost(20_000L).toInt()
                            val sliderId = "${pfx}stock_lev_margin"
                            val tpId = "${pfx}stock_lev_tp"
                            val slId = "${pfx}stock_lev_sl"
                            if (capM > minM) {
                                slider(
                                    id = sliderId,
                                    min = minM.toFloat(),
                                    max = capM.toFloat(),
                                    step = 10f,
                                    value = levMargin.coerceIn(minM, capM).toFloat(),
                                    label = "保证金",
                                    height = 38f,
                                    cell = { growX(); padBottom(4f) },
                                )
                                row()
                            }
                            // 3 快捷保证金（按 capM 梯度并去重）
                            val rawPresets = when {
                                capM >= 500 -> listOf(100, 500)
                                capM >= 100 -> listOf(
                                    ((capM / 5) / 10 * 10).coerceAtLeast(minM),
                                    ((capM / 2) / 10 * 10).coerceAtLeast(minM + 10),
                                )
                                else -> listOf(minM, ((minM + capM) / 2 / 10 * 10).coerceAtLeast(minM))
                            }
                            val mPresets = rawPresets.map { it.coerceIn(minM, capM) }.distinct()
                            val m3 = min(cashMdc.coerceAtLeast(minM.toLong()).toInt(), capM).coerceAtLeast(minM)
                            table(cell = { growX(); padBottom(4f) }) {
                                defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                mPresets.forEachIndexed { idx, amt ->
                                    button("$amt MDC", style = "flatBordert", action = action("${pfx}sm${idx + 1}") { levMargin = amt; menu.send() })
                                }
                                button("可用 ($m3)", style = "flatBordert", action = action("${pfx}sm3") { levMargin = m3; menu.send() })
                            }
                            row()
                            // 止盈 / 止损 复选框
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                check(id = tpId, text = "自动止盈 +30%", checked = useTp, cell = { padRight(14f); align("left") })
                                check(id = slId, text = "自动止损 -20%", checked = useSl, cell = { align("left") })
                            }
                            row()
                            val prev = previewLeverageOrder(
                                rec.symbol,
                                levSide,
                                levMultiplier,
                                levMargin.toLong(),
                                if (useTp) 30 else 0,
                                if (useSl) 20 else 0,
                            )
                            if (prev != null) {
                                label(
                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "预估爆仓价")} ${MenuV4Theme.tint(MenuV4Theme.DANGER, formatPrice(prev.liqPriceMilli))} " +
                                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "(距 ${String.format(Locale.US, "%.2f", prev.liqDistancePct)}%)")}  ·  " +
                                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "最长 ${prev.maxPulses} 脉冲")}",
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f); padBottom(4f) },
                                )
                                row()
                            }
                            val needTopup = ctx.authed && cashMdc < levMargin.toLong() && !isExitOnly && !isHalted
                            if (needTopup) {
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "现金不足，一键补划 ${formatMdc(levMargin.toLong() - cashMdc)} MDC"),
                                    icon = "add",
                                    iconColor = MenuV4Theme.INFO,
                                    style = "flatBordert",
                                    action = quickTopupAct,
                                    cell = { growX(); height(36f); padBottom(4f) },
                                )
                                row()
                            }
                            val openDisabled = !ctx.authed || !ctx.eligible || isExitOnly || isHalted || openLevForSym != null
                            if (openLevForSym != null) {
                                label(
                                    MenuV4Theme.tint(MenuV4Theme.WARNING, "本股已有 1 笔活跃倍率单（同股禁止双开），请先在持仓页平仓。"),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f); padBottom(4f) },
                                )
                                row()
                            }
                            val openAct = action("${pfx}stock_lev_submit") { res ->
                                val chosenMargin = (res.int(sliderId) ?: levMargin).coerceIn(minM, capM)
                                val tpOn = res.bool(tpId, useTp)
                                val slOn = res.bool(slId, useSl)
                                levMargin = chosenMargin
                                useTp = tpOn
                                useSl = slOn
                                val p = previewLeverageOrder(rec.symbol, levSide, levMultiplier, chosenMargin.toLong(), if (tpOn) 30 else 0, if (slOn) 20 else 0)
                                val sideStr = if (levSide == "LONG") "做多" else "做空"
                                val confirmMsg = buildString {
                                    append("开仓 ").append(MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name}(${rec.symbol})")).append(" ")
                                    append(MenuV4Theme.tint(if (levSide == "LONG") COLOR_UP else COLOR_DOWN, "${levMultiplier}x $sideStr")).append('\n')
                                    append("保证金：${formatMdc(chosenMargin.toLong())} MDC  |  ")
                                    append("预估爆仓：").append(MenuV4Theme.tint(MenuV4Theme.DANGER, formatPrice(p?.liqPriceMilli ?: 0L))).append('\n')
                                    append("止盈：${if (tpOn) "+30%" else "关闭"}  |  止损：${if (slOn) "-20%" else "关闭"}\n")
                                    append(MenuV4Theme.tint(MenuV4Theme.WARNING, "风险提示：脉冲插针击穿爆仓线将强制归零（不穿仓）。"))
                                }
                                val ok = MenuV4.confirm(
                                    player = player,
                                    title = "高风险开仓确认",
                                    message = confirmMsg,
                                    confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认开仓"),
                                    confirmIcon = "warning",
                                )
                                if (ok) {
                                    val actRes = doOpenLeverage(
                                        player = player,
                                        symbol = rec.symbol,
                                        side = levSide,
                                        leverage = levMultiplier,
                                        marginMdc = chosenMargin.toLong(),
                                        tpPct = if (tpOn) 30 else 0,
                                        slPct = if (slOn) 20 else 0,
                                    )
                                    showStockActionToast(player, actRes)
                                    menu.send()
                                }
                            }
                            iconTextButton(
                                text = MenuV4Theme.tint(if (levSide == "LONG") COLOR_UP else COLOR_DOWN, "确认${if (levSide == "LONG") "做多" else "做空"} (${levMultiplier}x)"),
                                icon = "warning",
                                iconColor = MenuV4Theme.WARNING,
                                style = "defaultt",
                                disabled = openDisabled,
                                action = openAct,
                                cell = { growX(); height(42f) },
                            )
                        }
                    }
                }

                if (menu.isMobileLayoutActiveNow) {
                    table(align = "top", cell = { width(paneContentW); minWidth(0f) }) {
                        defaults { minWidth(0f) }
                        bodyBuilder()
                    }
                } else {
                    pane(id = "${pfx}stock_dtl_pane", style = "smallPane", align = "top", cell = { growX(); maxHeight(430f) }) {
                        table(align = "top", cell = { width(paneContentW); minWidth(0f) }) {
                            defaults { minWidth(0f) }
                            bodyBuilder()
                        }
                    }
                }
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout()
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 核心 4 级手绘调试面板 ====================

private suspend fun openAdminDebugModal(player: Player) {
    if (!isCoreStockAdmin(player)) {
        MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.DANGER, "仅核心 4 级管理员可打开手绘调试面板"), 3.5f)
        return
    }
    var selectedSymbol = SYMBOL_SPECS.firstOrNull()?.symbol ?: "TI00"
    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.title = "核心 4 级 · 手绘行情调试"
        this.fillScreen = false
        this.rootAlign = "center"
        val market = getCachedMarketSnapshot()
        val rec = market.symbols.firstOrNull { it.symbol == selectedSymbol } ?: market.symbols.firstOrNull()
        val status = currentMarketStatus()
        ui {
            val appendAct: (String, String) -> MenuV4Action = { id, tok ->
                action(id) {
                    val sym = rec?.symbol ?: return@action
                    val res = doAdminDrawAppend(player, sym, tok)
                    showStockActionToast(player, res)
                    menu.send()
                }
            }
            val stepAct = action("stock_dbg_step") {
                val res = doAdminStep(player, 1)
                showStockActionToast(player, res)
                menu.send()
            }
            val popAct = action("stock_dbg_pop") {
                val sym = rec?.symbol ?: return@action
                val res = doAdminDrawPopLast(player, sym)
                showStockActionToast(player, res)
                menu.send()
            }
            val clearSymAct = action("stock_dbg_clear") {
                val sym = rec?.symbol ?: return@action
                val res = doAdminDrawClear(player, sym)
                showStockActionToast(player, res)
                menu.send()
            }
            val clearAllAct = action("stock_dbg_clearall") {
                val ok = MenuV4.confirm(player, "清空全部队列", "确认清空全部 8 只标的的手绘待走队列？")
                if (ok) {
                    val res = doAdminDrawClear(player, null)
                    showStockActionToast(player, res)
                    menu.send()
                }
            }

            stockResponsiveModal(desktopWidth = 560f, compactWidth = 412f, breakpoint = 600, margin = 10f) { isCompact, innerWidth, pfx ->
                val paneContentW = (innerWidth - 18f).coerceAtLeast(180f)
                val symChips = SYMBOL_SPECS.map { MenuV4Chip(it.symbol, it.symbol) }
                filterChipBar(
                    chips = symChips,
                    selectedKeys = setOf(rec?.symbol ?: selectedSymbol),
                    idPrefix = "${pfx}stock_dbg_sym_",
                    chipHeight = 32f,
                    onSelect = { key, _ ->
                        selectedSymbol = key
                        menu.send()
                    },
                    cell = { growX(); padBottom(4f) },
                )
                row()
                if (rec == null) {
                    emptyState("暂无标的快照")
                } else {
                    val history = parseBarsCompact(rec.barsCompact)
                    val queue = parseDrawQueueCompact(rec.drawQueueCompact)
                    val pendingBars = simulatePendingBars(rec.lastPriceMilli, market.state.pulseSeq, queue)
                    val combined = history + pendingBars
                    val bodyBuilder: UiContainerScope.() -> Unit = {
                        label(
                            "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name} (${rec.symbol})")}  ·  " +
                                "现价 ${formatPrice(rec.lastPriceMilli)}  ·  " +
                                "脉冲 #${market.state.pulseSeq}  ·  ${MenuV4Theme.tint(status.colorHex, status.label)}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f); padBottom(4f) },
                        )
                        row()
                        renderOhlcChart(
                            bars = combined,
                            pendingCount = pendingBars.size,
                            fallbackPriceMilli = rec.basePriceMilli,
                            currentPriceMilli = pendingBars.lastOrNull()?.closeMilli ?: rec.lastPriceMilli,
                            maxBars = if (isCompact) 10 else 16,
                            chartHeight = if (isCompact) 96f else 110f,
                        )
                        row()
                        tintedPlate(bgColor = STOCK_BG_ROW_TINT, accentBarColor = MenuV4Theme.ACCENT, padV = 5f, padH = 8f, cell = { growX(); padTop(4f); padBottom(6f) }) {
                            val queueText = if (queue.isEmpty()) {
                                "空（按自然随机引擎推进）"
                            } else {
                                queue.joinToString(" → ") { it.displayLabel() }
                            }
                            label(
                                "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "待走队列 (${queue.size}/$MAX_DRAW_QUEUE)")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, queueText)}",
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                        // 上涨快捷
                        table(cell = { growX(); padBottom(4f) }) {
                            defaults { height(36f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            button(MenuV4Theme.tint(COLOR_UP, "小涨+2%"), style = "flatBordert", id = "${pfx}stock_dbg_up2", action = appendAct("stock_dbg_up2", "pct:+200"))
                            button(MenuV4Theme.tint(COLOR_UP, "大涨+6%"), style = "flatBordert", id = "${pfx}stock_dbg_up6", action = appendAct("stock_dbg_up6", "pct:+600"))
                            button(MenuV4Theme.tint(COLOR_UP, "暴拉+12%"), style = "flatBordert", id = "${pfx}stock_dbg_up12", action = appendAct("stock_dbg_up12", "pct:+1200"))
                        }
                        row()
                        // 下跌快捷
                        table(cell = { growX(); padBottom(6f) }) {
                            defaults { height(36f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            button(MenuV4Theme.tint(COLOR_DOWN, "小跌-2%"), style = "flatBordert", id = "${pfx}stock_dbg_dn2", action = appendAct("stock_dbg_dn2", "pct:-200"))
                            button(MenuV4Theme.tint(COLOR_DOWN, "跳水-6%"), style = "flatBordert", id = "${pfx}stock_dbg_dn6", action = appendAct("stock_dbg_dn6", "pct:-600"))
                            button(MenuV4Theme.tint(COLOR_DOWN, "插针-12%"), style = "flatBordert", id = "${pfx}stock_dbg_spike12", action = appendAct("stock_dbg_spike12", "pct:-1200s"))
                        }
                        row()
                        // 控制按钮
                        table(cell = { growX() }) {
                            defaults { height(38f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "立即步进"), icon = "play", iconColor = MenuV4Theme.SUCCESS, style = "defaultt", id = "${pfx}stock_dbg_step", action = stepAct)
                            iconTextButton("撤销末根", icon = "undo", style = "flatBordert", disabled = queue.isEmpty(), id = "${pfx}stock_dbg_pop", action = popAct)
                        }
                        row()
                        table(cell = { growX(); padTop(2f) }) {
                            defaults { height(36f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            iconTextButton("清空本股", icon = "trash", style = "flatBordert", disabled = queue.isEmpty(), id = "${pfx}stock_dbg_clear", action = clearSymAct)
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.DANGER, "清空全部"), icon = "trash", iconColor = MenuV4Theme.DANGER, style = "flatBordert", id = "${pfx}stock_dbg_clearall", action = clearAllAct)
                        }
                    }

                    if (menu.isMobileLayoutActiveNow) {
                        table(align = "top", cell = { width(paneContentW); minWidth(0f) }) {
                            defaults { minWidth(0f) }
                            bodyBuilder()
                        }
                    } else {
                        pane(id = "${pfx}stock_dbg_pane", style = "smallPane", align = "top", cell = { growX(); maxHeight(420f) }) {
                            table(align = "top", cell = { width(paneContentW); minWidth(0f) }) {
                                defaults { minWidth(0f) }
                                bodyBuilder()
                            }
                        }
                    }
                }
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout()
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 主界面 4 页签入口 ====================

suspend fun openStockMarketMenu(player: Player) {
    val initCtx = loadPlayerUiContext(player)
    if (initCtx.authed) {
        val pendingLiq = consumePendingLiquidationAlert(initCtx.uid)
        if (pendingLiq != null) {
            openLiquidationAlertModal(player, pendingLiq, initCtx)
        }
    }

    var activeTab = "market" // market / holdings / plan / board
    var sortMode = "tier"    // tier / change
    var transferPresetMdc = 100
    var transferDir = "IN"   // IN / OUT

    val menu = MenuV4(player, layer = MenuV4Layer.MAIN) {
        this.title = "社区模拟盘"
        this.fillScreen = true
        this.rootAlign = "top"

        val market = getCachedMarketSnapshot()
        val ctx = loadPlayerUiContext(player)
        val boards = if (activeTab == "board") loadInternalBoards(10) else null
        val status = currentMarketStatus()
        val isExitOnly = status == MarketStatus.CLOSED_ADMIN
        val pulseSeq = market.state.pulseSeq
        val cashMdc = ctx.snapshot?.account?.cashMdc ?: 0L
        val onlineCount = Groups.player.size()
        val roundMin = (effectiveRoundProgressMillis() / 60_000L).toInt().coerceAtLeast(0)
        val targetRoundMin = effectiveRoundMinutes.coerceAtLeast(1)
        val (waterLabel, waterColor) = poolWaterLevelLabel(market.state.payoutPoolMdc)
        val nextPulseSec = secondsUntilNextPulse()
        val nextPulseText = if (nextPulseSec < 0L) "暂停" else formatDurationShort(nextPulseSec)

        ui {
            val isMobile = menu.isMobileLayoutActiveNow
            val refreshAct = action("stock_refresh") {
                refreshMarketSnapshot()
                menu.send()
            }
            val adminDebugAct = action("stock_admin_debug") {
                openAdminDebugModal(player)
                if (!menu.isClosed) menu.send()
            }
            val quickIn100Act = action("stock_quick_in_100") {
                val res = doTransferIn(player, 100)
                showStockActionToast(player, res)
                menu.send()
            }
            val sortTierAct = action("stock_sort_tier") {
                sortMode = "tier"
                menu.send()
            }
            val sortChgAct = action("stock_sort_chg") {
                sortMode = "change"
                menu.send()
            }

            // 固定顶栏（绝不放进 pane；移动端严格限制 maxWidth 避免 __mv4_mobile_scroll 横向溢出）
            val headerMaxW = if (isMobile) 640f else 860f
            val headerInnerMaxW = if (isMobile) 620f else 840f
            table(
                background = MenuV4Theme.SURFACE_TOOLBAR,
                margin = if (isMobile) 6f else 8f,
                cell = { growX(); minWidth(0f); maxWidth(headerMaxW); padBottom(4f); padLeft(4f); padRight(4f) },
            ) {
                defaults { minWidth(0f); maxWidth(headerInnerMaxW) }
                breadcrumbBar(
                    currentTitle = "社区模拟盘",
                    rightContent = {
                        iconTextButton(
                            id = "stock_refresh",
                            text = "刷新",
                            icon = "refresh",
                            iconSize = 18f,
                            style = "flatBordert",
                            padV = 3f,
                            padH = 8f,
                            action = refreshAct,
                            cell = { height(32f); padRight(if (ctx.isCoreAdmin) 4f else 0f) },
                        )
                        if (ctx.isCoreAdmin) {
                            iconTextButton(
                                id = "stock_admin_debug",
                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "4级调试"),
                                icon = "settings",
                                iconSize = 18f,
                                iconColor = MenuV4Theme.ACCENT,
                                style = "flatBordert",
                                padV = 3f,
                                padH = 8f,
                                action = adminDebugAct,
                                cell = { height(32f) },
                            )
                        }
                    },
                    cell = { growX(); padBottom(2f) },
                )
                row()
                // 标题 + 18+ 非盈利声明（移动端折行避免 ScrollPane 内按单行 prefWidth 撑宽）
                val disclaimerText = if (isMobile) {
                    "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "社区模拟盘 v2")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "18+ 非盈利娱乐模拟")}\n${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "MDC 仅限本服内部流转 · 严禁现金交易")}"
                } else {
                    "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "社区模拟盘 v2")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "18+ 非盈利娱乐模拟 · MDC 仅限本服内部流转 · 严禁任何形式现金交易")}"
                }
                label(
                    disclaimerText,
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padBottom(3f) },
                )
                row()
                // 状态条：开市/脉冲 / 套餐+剩余天数 / 模拟盘现金
                val planText = if (!ctx.authed) {
                    "游客只读"
                } else if (ctx.effectiveTier == StockPlanTier.FREE) {
                    "Free"
                } else {
                    "${ctx.effectiveTier.label} · 剩 ${formatDurationShort(ctx.remainingPlanSeconds)}"
                }
                label(
                    "${MenuV4Theme.tint(status.colorHex, "● ${status.label}")} ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#$pulseSeq")}  |  " +
                        "${MenuV4Theme.tint(ctx.effectiveTier.colorHex, planText)}  |  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现金")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(cashMdc)} MDC")}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padBottom(3f) },
                )
                row()
                // 5h 额度进度条 + 赛普罗晴雨表
                val quotaRatio = ctx.tradeQuota.ratio.coerceIn(0f, 1f)
                val quotaColor = if (quotaRatio >= 0.8f) MenuV4Theme.DANGER else MenuV4Theme.INFO
                val quotaPct = (quotaRatio * 100f).roundToInt()
                val quotaLabel = if (quotaRatio >= 0.8f) {
                    "5h额度 $quotaPct% (Rate Limit!)"
                } else {
                    "5h额度 ${formatMdc(ctx.tradeQuota.used)}/${formatMdc(ctx.tradeQuota.cap)}"
                }
                val barometerMarkup =
                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "在线")} $onlineCount · " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "本局")} $roundMin/${targetRoundMin}m · " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "水位")} ${MenuV4Theme.tint(waterColor, waterLabel)} · " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "下跳")} $nextPulseText"

                val barW = if (isMobile) 180f else 220f
                condition("width >= 760", align = "left", cell = { growX(); padBottom(3f) }) {
                    progressBar(
                        ratio = quotaRatio,
                        text = quotaLabel,
                        barWidth = barW,
                        height = 22f,
                        barColor = quotaColor,
                        bgColor = STOCK_BG_CHART_WELL,
                        cell = { padRight(10f) },
                    )
                    label(barometerMarkup, align = "right", wrap = true, cell = { growX(); minWidth(0f) })
                }
                condition("width < 760", align = "left", cell = { growX(); padBottom(3f) }) {
                    progressBar(
                        ratio = quotaRatio,
                        text = quotaLabel,
                        barWidth = if (isMobile) 176f else 200f,
                        height = 20f,
                        barColor = quotaColor,
                        bgColor = STOCK_BG_CHART_WELL,
                        cell = { padBottom(2f); align("left") },
                    )
                    row()
                    label(barometerMarkup, align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                }
                row()
                // 4 页签 filterChipBar
                filterChipBar(
                    chips = listOf(
                        MenuV4Chip("market", "行情", "list"),
                        MenuV4Chip("holdings", "持仓", "layers"),
                        MenuV4Chip("plan", "套餐与资金", "star"),
                        MenuV4Chip("board", "榜单与快讯", "players"),
                    ),
                    selectedKeys = setOf(activeTab),
                    idPrefix = "stock_tab_",
                    chipHeight = if (isMobile) 34f else 36f,
                    onSelect = { key, _ ->
                        activeTab = key
                        menu.send()
                    },
                    cell = { growX(); padTop(1f) },
                )
            }
            row()

            // 主滚动内容区
            pane(id = "stock_main_pane", style = "smallPane", align = "top", cell = { grow(); minWidth(0f) }) {
                when (activeTab) {
                    "market" -> {
                        val symbolByCode = market.symbols.associateBy { it.symbol }
                        val ordered = SYMBOL_SPECS.mapNotNull { symbolByCode[it.symbol] }.let { list ->
                            if (sortMode == "change") {
                                list.sortedByDescending { rec ->
                                    val base = rec.dayOpenMilli.coerceAtLeast(1L).toDouble()
                                    (rec.lastPriceMilli - rec.dayOpenMilli) / base
                                }
                            } else {
                                list
                            }
                        }
                        val openActions = ordered.associate { rec ->
                            rec.symbol to action("stock_card_${rec.symbol}") {
                                openSymbolDetailModal(player, rec.symbol, onJumpToPlan = {
                                    activeTab = "plan"
                                })
                                if (!menu.isClosed) menu.send()
                            }
                        }

                        // 顶栏引导与排序
                        responsiveListColumn(desktopWidth = 820f, mediumWidth = null, compactWidth = 400f, desktopBp = 860, padTop = 4f) { _ ->
                            if (ctx.authed && ctx.eligible && cashMdc <= 0L && ctx.walletAvailableMdc >= 100L && !isExitOnly) {
                                tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.ACCENT, padV = 6f, padH = 8f, cell = { growX(); padBottom(6f) }) {
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.ACCENT, "新手提示：模拟盘现金为 0，可从主钱包快捷转入 100 MDC 开始体验。"),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); minWidth(0f); padRight(8f) },
                                    )
                                    iconTextButton(
                                        id = "stock_quick_in_100_btn",
                                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "转入 100"),
                                        icon = "add",
                                        iconColor = MenuV4Theme.SUCCESS,
                                        style = "flatBordert",
                                        action = quickIn100Act,
                                        cell = { height(34f) },
                                    )
                                }
                                row()
                            }
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                label(
                                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "8 只分层标的（点击查看柱图与下单）"),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                                button(
                                    text = if (sortMode == "tier") MenuV4Theme.tint(MenuV4Theme.ACCENT, "按档位") else "按档位",
                                    style = "flatTogglet",
                                    checked = sortMode == "tier",
                                    action = sortTierAct,
                                    cell = { height(30f); padRight(4f); minWidth(68f) },
                                )
                                button(
                                    text = if (sortMode == "change") MenuV4Theme.tint(MenuV4Theme.ACCENT, "按涨跌") else "按涨跌",
                                    style = "flatTogglet",
                                    checked = sortMode == "change",
                                    action = sortChgAct,
                                    cell = { height(30f); minWidth(68f) },
                                )
                            }
                        }
                        row()

                        responsiveGrid(
                            items = ordered,
                            tiers = listOf(
                                GridTier(minWidth = 860, columns = 2, itemWidth = 404f, pad = 4f),
                                GridTier(minWidth = 0, columns = 1, itemWidth = 400f, pad = 3f),
                            ),
                        ) { rec, tier ->
                            val reqTier = StockPlanTier.fromCode(rec.tierRequired)
                            val locked = ctx.authed && ctx.effectiveTier.order < reqTier.order
                            val chgColor = changeColor(rec.lastPriceMilli, rec.dayOpenMilli)
                            val pctText = formatPct(rec.lastPriceMilli, rec.dayOpenMilli)
                            val bars = parseBarsCompact(rec.barsCompact)
                            val holdingShares = ctx.snapshot?.holdings?.firstOrNull { it.symbol == rec.symbol }?.shares ?: 0L
                            val act = openActions[rec.symbol]

                            buttonTable(
                                style = MenuV4Theme.SURFACE_CARD,
                                margin = 0f,
                                id = if (tier.columns == 2) "stock_card_${rec.symbol}" else "stock_card_m_${rec.symbol}",
                                action = act,
                                cell = { width(tier.itemWidth); minWidth(0f); height(64f) },
                            ) {
                                image("whiteui", width = 4f, height = 64f, scaling = Scaling.stretch, color = chgColor, cell = { fillY() })
                                table(align = "left", cell = { growX(); minWidth(0f); pad(6f, 8f) }) {
                                    table(align = "left", cell = { growX(); minWidth(0f) }) {
                                        label(
                                            MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, rec.name),
                                            align = "left",
                                            cell = { padRight(5f) },
                                        )
                                        label(
                                            MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, rec.symbol),
                                            align = "left",
                                            cell = { padRight(5f) },
                                        )
                                        pillTag(
                                            text = MenuV4Theme.tint(reqTier.colorHex, if (locked) "${reqTier.label}·锁" else reqTier.label),
                                            bgColor = tierBadgeBg(reqTier),
                                            padH = 5f,
                                            padV = 1f,
                                        )
                                    }
                                    row()
                                    val sub = buildString {
                                        append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "上跳 "))
                                        append(MenuV4Theme.tint(changeColor(rec.lastPriceMilli, rec.prevPriceMilli), formatPct(rec.lastPriceMilli, rec.prevPriceMilli)))
                                        if (holdingShares > 0L) {
                                            append("  ·  ").append(MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "持 $holdingShares 股"))
                                        } else if (locked) {
                                            append("  ·  ").append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "橱窗只读"))
                                        }
                                    }
                                    label(sub, align = "left", cell = { growX(); minWidth(0f); padTop(2f) })
                                }
                                table(align = "right", cell = { padRight(8f) }) {
                                    label(
                                        MenuV4Theme.tint(chgColor, formatPrice(rec.lastPriceMilli)),
                                        style = "outlineLabel",
                                        align = "right",
                                    )
                                    row()
                                    label(
                                        MenuV4Theme.tint(chgColor, pctText),
                                        align = "right",
                                        cell = { padTop(2f) },
                                    )
                                }
                                table(align = "center", cell = { padRight(8f) }) {
                                    renderMiniSparkBars(bars, rec.basePriceMilli, heightPx = 30f, count = 6)
                                }
                            }
                        }
                    }

                    "holdings" -> {
                        responsiveListColumn(desktopWidth = 820f, mediumWidth = null, compactWidth = 400f, desktopBp = 860, padTop = 4f) { colW ->
                            val compact = colW < 500f || isMobile
                            val pfx = if (colW < 500f) "hc_" else "hd_"
                            if (!ctx.authed) {
                                emptyState("游客模式无持仓记录，请先登录正式账号参与模拟盘。", icon = "lock")
                                return@responsiveListColumn
                            }
                            val snap = ctx.snapshot!!
                            val symbolMap = market.symbols.associateBy { it.symbol }

                            // 资产概览
                            tintedPlate(bgColor = STOCK_BG_DARK_PLATE, accentBarColor = MenuV4Theme.ACCENT, cell = { growX(); padBottom(6f) }) {
                                label(
                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现金")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, formatMdc(cashMdc))}  ·  " +
                                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现货市值")} ${formatMdc(ctx.holdingsValueMdc)}  ·  " +
                                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "占用保证金")} ${formatMdc(ctx.openMarginMdc)}  ·  " +
                                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "今日净盈亏")} ${signedMdcMarkup(snap.account.dayNetProfitMdc)}",
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                            row()

                            // 现货持仓
                            accentGroupHeading("现货持仓 (${snap.holdings.size})", accentColor = MenuV4Theme.INFO)
                            row()
                            if (snap.holdings.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_ROW_TINT, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无现货持仓，前往「行情」挑选标的买入。"), align = "left")
                                }
                            } else {
                                for (h in snap.holdings) {
                                    val rec = symbolMap[h.symbol]
                                    val curPrice = rec?.lastPriceMilli ?: h.avgCostMilli
                                    val mv = roundHalfUpMilliToMdc(h.shares, curPrice)
                                    val cost = roundHalfUpMilliToMdc(h.shares, h.avgCostMilli)
                                    val pnl = mv - cost
                                    val lockLeft = if (isExitOnly) 0L else (h.unlockPulse - pulseSeq).coerceAtLeast(0L)
                                    val specName = rec?.name ?: h.symbol
                                    val detailAct = action("${pfx}h_dtl_${h.symbol}") {
                                        openSymbolDetailModal(player, h.symbol, onJumpToPlan = { activeTab = "plan" })
                                        if (!menu.isClosed) menu.send()
                                    }
                                    val sellAllAct = action("${pfx}h_sell_${h.symbol}") {
                                        val fee = calcSpotSellFee(mv)
                                        val ok = MenuV4.confirm(
                                            player,
                                            "确认全部卖出",
                                            "卖出全部 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "$specName(${h.symbol})")} × ${h.shares} 股？\n预计到账 ${formatMdc((mv - fee).coerceAtLeast(0L))} MDC（印花税 ${formatMdc(fee)} MDC）。",
                                        )
                                        if (ok) {
                                            val res = doSpotSell(player, h.symbol, h.shares)
                                            showStockActionToast(player, res)
                                            menu.send()
                                        }
                                    }
                                    table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); padBottom(4f) }) {
                                        table(align = "left", cell = { growX(); minWidth(0f) }) {
                                            label(
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "$specName (${h.symbol})")}  × ${h.shares} 股",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f) },
                                            )
                                            row()
                                            label(
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "均价")} ${formatPrice(h.avgCostMilli)}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现价")} ${formatPrice(curPrice)}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "浮盈")} ${signedMdcMarkup(pnl)}" +
                                                    if (lockLeft > 0L) "  ·  ${MenuV4Theme.tint(MenuV4Theme.WARNING, "锁 ${lockLeft} 脉冲")}" else "",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f); padTop(2f) },
                                            )
                                        }
                                        if (!compact) {
                                            button("详情", style = "flatBordert", action = detailAct, cell = { height(34f); padRight(4f); minWidth(60f) })
                                            button(MenuV4Theme.tint(COLOR_DOWN, "全卖"), style = "flatBordert", disabled = lockLeft > 0L, action = sellAllAct, cell = { height(34f); minWidth(60f) })
                                        }
                                        if (compact) {
                                            row()
                                            table(cell = { growX(); padTop(4f) }) {
                                                defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                                button("详情", style = "flatBordert", action = detailAct)
                                                button(MenuV4Theme.tint(COLOR_DOWN, if (lockLeft > 0L) "锁${lockLeft}脉冲" else "全卖"), style = "flatBordert", disabled = lockLeft > 0L, action = sellAllAct)
                                            }
                                        }
                                    }
                                    row()
                                }
                            }
                            row()

                            // 活跃倍率单
                            accentGroupHeading("活跃倍率单 (${snap.openPositions.size})", accentColor = MenuV4Theme.WARNING)
                            row()
                            if (snap.openPositions.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_ROW_TINT, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无活跃双向倍率单。"), align = "left")
                                }
                            } else {
                                for (pos in snap.openPositions) {
                                    val rec = symbolMap[pos.symbol]
                                    val curPrice = rec?.lastPriceMilli ?: pos.entryPriceMilli
                                    val isLong = pos.side.equals("LONG", ignoreCase = true)
                                    val sideText = if (isLong) "做多" else "做空"
                                    val sideColor = if (isLong) COLOR_UP else COLOR_DOWN
                                    val entryD = pos.entryPriceMilli.coerceAtLeast(1L).toDouble()
                                    val moveRatio = if (isLong) (curPrice - pos.entryPriceMilli) / entryD else (pos.entryPriceMilli - curPrice) / entryD
                                    val estPnl = (pos.marginMdc * pos.leverage * moveRatio).roundToLong()
                                    val distToLiqPct = if (isLong) {
                                        ((curPrice - pos.liqPriceMilli) / curPrice.coerceAtLeast(1L).toDouble()) * 100.0
                                    } else {
                                        ((pos.liqPriceMilli - curPrice) / curPrice.coerceAtLeast(1L).toDouble()) * 100.0
                                    }.coerceAtLeast(0.0)
                                    val initDistPct = (abs(pos.entryPriceMilli - pos.liqPriceMilli) / entryD * 100.0).coerceAtLeast(0.1)
                                    val safetyRatio = (distToLiqPct / initDistPct).toFloat().coerceIn(0f, 1f)
                                    val safetyColor = if (distToLiqPct < 1.5) MenuV4Theme.DANGER else if (safetyRatio < 0.45f) MenuV4Theme.WARNING else MenuV4Theme.SUCCESS
                                    val canClose = isExitOnly || pulseSeq >= pos.openedPulse + 1L
                                    val expireLeft = (pos.expirePulse - pulseSeq).coerceAtLeast(0L)

                                    val closeAct = action("${pfx}p_close_${pos.id}") {
                                        val ok = MenuV4.confirm(
                                            player,
                                            "确认平仓",
                                            "按最新价平仓 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${pos.symbol} ${pos.leverage}x $sideText")}？\n" +
                                                "保证金 ${formatMdc(pos.marginMdc)} MDC · 预估盈亏 ${signedMdcMarkup(estPnl)} MDC。",
                                        )
                                        if (ok) {
                                            val res = doCloseLeverage(player, pos.id)
                                            showStockActionToast(player, res)
                                            menu.send()
                                        }
                                    }
                                    table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); padBottom(4f) }) {
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, pos.symbol)}  " +
                                                "${MenuV4Theme.tint(sideColor, "${pos.leverage}x $sideText")}  ·  " +
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "保证金")} ${formatMdc(pos.marginMdc)}  ·  " +
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "浮盈")} ${signedMdcMarkup(estPnl)}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        row()
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "开仓")} ${formatPrice(pos.entryPriceMilli)}  ·  " +
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现价")} ${formatPrice(curPrice)}  ·  " +
                                                "${MenuV4Theme.tint(MenuV4Theme.DANGER, "爆仓 ${formatPrice(pos.liqPriceMilli)}")}  ·  " +
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "剩 $expireLeft 脉冲")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f); padTop(2f); padBottom(4f) },
                                        )
                                        row()
                                        table(align = "left", cell = { growX() }) {
                                            progressBar(
                                                ratio = safetyRatio,
                                                text = "安全度 距爆仓 ${String.format(Locale.US, "%.2f", distToLiqPct)}%",
                                                barWidth = if (compact) 176f else 240f,
                                                height = 22f,
                                                barColor = safetyColor,
                                                bgColor = STOCK_BG_CHART_WELL,
                                                cell = { padRight(8f) },
                                            )
                                            space(growX = true)
                                            button(
                                                text = if (canClose) MenuV4Theme.tint(MenuV4Theme.ACCENT, "平仓") else "锁1脉冲",
                                                style = "flatBordert",
                                                disabled = !canClose,
                                                action = closeAct,
                                                cell = { height(32f); minWidth(72f) },
                                            )
                                        }
                                    }
                                    row()
                                }
                            }
                            row()

                            // 近期白话记录（近 10 条）
                            val recent = snap.recentSettled.take(10)
                            accentGroupHeading("近期交易与结算记录 (近 ${recent.size} 条)", accentColor = MenuV4Theme.TEXT_SECONDARY)
                            row()
                            if (recent.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_ROW_TINT, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无已结算记录。"), align = "left")
                                }
                            } else {
                                for (pos in recent) {
                                    val (stLabel, stColor) = positionStatusLabel(pos.status)
                                    val regret = previewRegretCard(ctx, pos)
                                    val noteText = pos.note.ifBlank { "${pos.symbol} ${pos.side} 结算" }
                                    val timeStr = formatRelativeTime(pos.settledAt ?: pos.createdAt)
                                    table(background = MenuV4Theme.SURFACE_INSET, margin = 6f, cell = { growX(); padBottom(3f) }) {
                                        label(
                                            "${MenuV4Theme.tint(stColor, "[$stLabel]")} ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, noteText)}  " +
                                                "${signedMdcMarkup(pos.realizedPnlMdc)} MDC  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, timeStr)}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        if (pos.regretUsed) {
                                            row()
                                            label(
                                                MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "已使用后悔卡挽回 +${formatMdc(pos.regretRefundMdc)} MDC"),
                                                align = "left",
                                                cell = { growX(); minWidth(0f); padTop(2f) },
                                            )
                                        } else if (regret.eligible) {
                                            row()
                                            val regAct = action("${pfx}reg_${pos.id}") {
                                                val msg = "使用后悔卡挽回 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "+${formatMdc(regret.refundMdc)} MDC")}？\n${regret.reason}"
                                                val ok = MenuV4.confirm(player, "使用后悔卡", msg, confirmText = MenuV4Theme.tint(MenuV4Theme.ACCENT, "确认挽回"), confirmIcon = "undo")
                                                if (ok) {
                                                    val res = doApplyRegretCard(player, pos.id)
                                                    showStockActionToast(player, res)
                                                    menu.send()
                                                }
                                            }
                                            iconTextButton(
                                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "使用后悔卡 +${formatMdc(regret.refundMdc)} (${formatDurationShort(regret.remainingWindowSec)})"),
                                                icon = "undo",
                                                iconColor = MenuV4Theme.ACCENT,
                                                style = "flatBordert",
                                                action = regAct,
                                                cell = { height(32f); padTop(3f); align("left") },
                                            )
                                        }
                                    }
                                    row()
                                }
                            }
                        }
                    }

                    "plan" -> {
                        responsiveListColumn(desktopWidth = 820f, mediumWidth = null, compactWidth = 400f, desktopBp = 860, padTop = 4f) { colW ->
                            val compact = colW < 500f || isMobile
                            val pfx = if (colW < 500f) "pc_" else "pd_"
                            if (!ctx.authed) {
                                tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.WARNING, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.WARNING, "游客只读模式：登录后可划转 MDC 与订阅 AI 五档套餐。"), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                                row()
                            } else {
                                val snap = ctx.snapshot!!
                                accentGroupHeading("快捷资金划转", accentColor = MenuV4Theme.ACCENT)
                                row()
                                table(background = MenuV4Theme.SURFACE_PANEL, margin = 8f, cell = { growX(); padBottom(8f) }) {
                                    label(
                                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "主钱包")} ${formatMdc(snap.walletCurrentMdc.toLong())}  ·  " +
                                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "保级留底")} ${formatMdc(snap.walletFloorMdc.toLong())}  ·  " +
                                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "模拟盘可用")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, formatMdc(cashMdc))}  ·  " +
                                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "5h剩余划转")} ${formatMdc(ctx.transferQuota.remaining)}",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); minWidth(0f); padBottom(6f) },
                                    )
                                    row()
                                    val maxIn = min(ctx.walletAvailableMdc, ctx.transferQuota.remaining).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                    val maxOut = (if (isExitOnly) cashMdc else min(cashMdc, ctx.transferQuota.remaining)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                    val activeMax = if (transferDir == "IN") maxIn else maxOut
                                    val sliderId = "${pfx}stock_transfer_amt"

                                    table(cell = { growX(); padBottom(4f) }) {
                                        defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                        button(
                                            text = if (transferDir == "IN") MenuV4Theme.tint(MenuV4Theme.SUCCESS, "方向：转入模拟盘") else "转入模拟盘",
                                            style = "flatTogglet",
                                            checked = transferDir == "IN",
                                            disabled = isExitOnly,
                                            action = action("${pfx}t_dir_in") { transferDir = "IN"; menu.send() },
                                        )
                                        button(
                                            text = if (transferDir == "OUT") MenuV4Theme.tint(MenuV4Theme.INFO, "方向：转出回钱包") else "转出回钱包",
                                            style = "flatTogglet",
                                            checked = transferDir == "OUT",
                                            action = action("${pfx}t_dir_out") { transferDir = "OUT"; menu.send() },
                                        )
                                    }
                                    row()
                                    if (activeMax >= 20) {
                                        slider(
                                            id = sliderId,
                                            min = 10f,
                                            max = activeMax.toFloat(),
                                            step = if (activeMax >= 1000) 50f else 10f,
                                            value = transferPresetMdc.coerceIn(10, activeMax).toFloat(),
                                            label = "金额",
                                            height = 38f,
                                            cell = { growX(); padBottom(4f) },
                                        )
                                        row()
                                    } else {
                                        label(
                                            MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, if (activeMax > 0) "可操作余额：$activeMax MDC" else "当前方向暂无可用额度或余额"),
                                            align = "left",
                                            cell = { growX(); minWidth(0f); padBottom(4f) },
                                        )
                                        row()
                                    }
                                    // 4 快捷按钮
                                    table(cell = { growX(); padBottom(4f) }) {
                                        defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                        button("转入100", style = "flatBordert", disabled = isExitOnly || maxIn < 100, action = action("${pfx}tin100") {
                                            showStockActionToast(player, doTransferIn(player, 100)); menu.send()
                                        })
                                        button("转入500", style = "flatBordert", disabled = isExitOnly || maxIn < 500, action = action("${pfx}tin500") {
                                            showStockActionToast(player, doTransferIn(player, 500)); menu.send()
                                        })
                                        button("转入最大", style = "flatBordert", disabled = isExitOnly || maxIn <= 0, action = action("${pfx}tinmax") {
                                            showStockActionToast(player, doTransferIn(player, maxIn)); menu.send()
                                        })
                                        button("转出最大", style = "flatBordert", disabled = maxOut <= 0, action = action("${pfx}toutmax") {
                                            showStockActionToast(player, doTransferOut(player, maxOut)); menu.send()
                                        })
                                    }
                                    row()
                                    iconTextButton(
                                        text = if (transferDir == "IN") MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认转入") else MenuV4Theme.tint(MenuV4Theme.INFO, "确认转出"),
                                        icon = "ok",
                                        style = "defaultt",
                                        disabled = activeMax <= 0 || (transferDir == "IN" && isExitOnly),
                                        action = action("${pfx}t_submit") { res ->
                                            val amt = if (activeMax >= 20) (res.int(sliderId) ?: transferPresetMdc).coerceIn(1, activeMax) else activeMax
                                            transferPresetMdc = amt
                                            val actRes = if (transferDir == "IN") doTransferIn(player, amt) else doTransferOut(player, amt)
                                            showStockActionToast(player, actRes)
                                            menu.send()
                                        },
                                        cell = { growX(); height(38f) },
                                    )
                                }
                                row()
                            }

                            // AI 五档套餐
                            accentGroupHeading(
                                "AI 五档订阅套餐",
                                accentColor = MenuV4Theme.EPIC,
                                rightHint = if (ctx.authed) "全口径总身家 ${formatMdc(ctx.netWorthMdc)} MDC" else null,
                            )
                            row()
                            label(
                                MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "Pro / Ultra 按全口径总身家（主钱包+现金+持仓+保证金+活跃发出红包）向上取整计价，月卡赠 1 次免费后悔卡（不囤积）。"),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f); padBottom(6f) },
                            )
                            row()
                            for (tier in StockPlanTier.values()) {
                                val quote = ctx.planPrices[tier]
                                val isCurrent = ctx.authed && ctx.effectiveTier == tier
                                val isUpgrade = ctx.authed && tier.order > ctx.effectiveTier.order
                                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); padBottom(5f) }) {
                                    table(align = "left", cell = { growX(); padBottom(2f) }) {
                                        pillTag(
                                            text = MenuV4Theme.tint(tier.colorHex, tier.label),
                                            bgColor = tierBadgeBg(tier),
                                            accentBarColor = tier.colorHex,
                                        )
                                        if (isCurrent) {
                                            pillTag(text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "当前生效"), bgColor = MenuV4Theme.PILL_INFO_BG)
                                        }
                                        if (quote != null && quote.minNetWorthMdc > 0L) {
                                            label(
                                                MenuV4Theme.tint(if (quote.eligible) MenuV4Theme.TEXT_MUTED else MenuV4Theme.DANGER, "门槛 ${formatMdc(quote.minNetWorthMdc)} MDC"),
                                                align = "right",
                                                cell = { growX(); minWidth(0f) },
                                            )
                                        }
                                    }
                                    row()
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, planTierSummary(tier)),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); minWidth(0f); padBottom(4f) },
                                    )
                                    if (tier != StockPlanTier.FREE && quote != null) {
                                        row()
                                        table(cell = { growX() }) {
                                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                            for (cycle in StockPlanCycle.values()) {
                                                val price = quote.priceFor(cycle)
                                                val disabledSub = !ctx.authed || !ctx.eligible || isExitOnly || !quote.eligible ||
                                                    tier.order < ctx.effectiveTier.order ||
                                                    (isCurrent && cycle == StockPlanCycle.MONTH && !ctx.canRenewMonth)
                                                val btnLabel = if (compact) {
                                                    "${cycle.label.substringBefore('(')} ${formatMdc(price)}"
                                                } else {
                                                    "${cycle.label} ${formatMdc(price)} MDC"
                                                }
                                                button(
                                                    text = if (disabledSub) btnLabel else MenuV4Theme.tint(tier.colorHex, btnLabel),
                                                    style = "flatBordert",
                                                    disabled = disabledSub,
                                                    action = action("${pfx}sub_${tier.code}_${cycle.code}") {
                                                        val warnUpgrade = if (isUpgrade && ctx.effectiveTier != StockPlanTier.FREE) {
                                                            "\n" + MenuV4Theme.tint(MenuV4Theme.DANGER, "警告：升档立即生效，不退还旧套餐剩余天数，且清零旧档后悔次数！")
                                                        } else {
                                                            ""
                                                        }
                                                        val ok = MenuV4.confirm(
                                                            player,
                                                            "确认订阅 ${tier.label}",
                                                            "订阅 ${MenuV4Theme.tint(tier.colorHex, "${tier.label} · ${cycle.label}")}\n" +
                                                                "费用：${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(price)} MDC")}（优先扣模拟盘现金，差额从主钱包扣除）$warnUpgrade",
                                                            confirmText = MenuV4Theme.tint(if (isUpgrade) MenuV4Theme.DANGER else MenuV4Theme.SUCCESS, "确认订阅"),
                                                            confirmIcon = "star",
                                                        )
                                                        if (ok) {
                                                            val res = doSubscribe(player, tier.code, cycle.code, expectedPriceMdc = price)
                                                            showStockActionToast(player, res)
                                                            menu.send()
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                                row()
                            }
                        }
                    }

                    else -> {
                        // board：榜单与快讯
                        responsiveListColumn(desktopWidth = 820f, mediumWidth = null, compactWidth = 400f, desktopBp = 860, padTop = 4f) { _ ->
                            val events = parseRecentEventsJson(market.state.recentEventsJson)
                            val liqAlerts = events.filter { it.type == "LIQ" }.take(3)
                            val newsFeed = events.filter { it.type != "LIQ" }.take(10)

                            // 匿名风控警示墙
                            accentGroupHeading("匿名风控警示墙", accentColor = MenuV4Theme.DANGER)
                            row()
                            if (liqAlerts.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_ROW_TINT, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "风平浪静，近期暂无匿名爆仓警示。"), align = "left")
                                }
                            } else {
                                for (ev in liqAlerts) {
                                    tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.DANGER, padV = 5f, padH = 8f, cell = { growX(); padBottom(3f) }) {
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.DANGER, "[警示]")} ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, ev.text)}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#${ev.pulse}")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                    }
                                    row()
                                }
                            }
                            row()

                            // MDT 梗快讯流
                            accentGroupHeading("赛普罗快讯流 (近 ${newsFeed.size} 条)", accentColor = MenuV4Theme.INFO)
                            row()
                            if (newsFeed.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_ROW_TINT, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无大事件快讯，开市累计有效对局满 $targetRoundMin 分钟将触发。"), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                            } else {
                                for (ev in newsFeed) {
                                    table(background = MenuV4Theme.SURFACE_INSET, margin = 6f, cell = { growX(); padBottom(3f) }) {
                                        val symTag = if (ev.symbol.isNotBlank()) "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "[${ev.symbol}]")} " else ""
                                        label(
                                            "$symTag${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, ev.text)}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "脉冲 #${ev.pulse}")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                    }
                                    row()
                                }
                            }
                            row()

                            // 内部趣味榜
                            val profitTop = boards?.todayProfitTop.orEmpty()
                            accentGroupHeading("今日收益榜 Top ${profitTop.size.coerceAtMost(10)}", accentColor = COLOR_UP)
                            row()
                            if (profitTop.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_ROW_TINT, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "今日暂无已实现收益记录。"), align = "left")
                                }
                            } else {
                                profitTop.forEachIndexed { idx, entry ->
                                    val t = StockPlanTier.fromCode(entry.planTier)
                                    table(background = MenuV4Theme.SURFACE_INSET, margin = 5f, cell = { growX(); padBottom(2f) }) {
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "#${idx + 1}")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, entry.name)}  ${MenuV4Theme.tint(t.colorHex, "[${t.label}]")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        label(
                                            "${signedMdcMarkup(entry.valueMdc)} MDC",
                                            align = "right",
                                            cell = { padLeft(8f) },
                                        )
                                    }
                                    row()
                                }
                            }
                            row()

                            val subTop = boards?.topSubscribers.orEmpty()
                            accentGroupHeading("高档订阅排面", accentColor = MenuV4Theme.EPIC)
                            row()
                            if (subTop.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_ROW_TINT, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无高档订阅记录。"), align = "left")
                                }
                            } else {
                                subTop.forEachIndexed { idx, entry ->
                                    val t = StockPlanTier.fromCode(entry.planTier)
                                    table(background = MenuV4Theme.SURFACE_INSET, margin = 5f, cell = { growX(); padBottom(2f) }) {
                                        label(
                                            "${MenuV4Theme.tint(t.colorHex, "#${idx + 1} [${t.label}]")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, entry.name)}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        label(
                                            MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "累计 ${formatMdc(entry.valueMdc)} MDC"),
                                            align = "right",
                                            cell = { padLeft(8f) },
                                        )
                                    }
                                    row()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    trackStockMenu(menu)
    try {
        menu.send().awaitWithTimeout()
    } finally {
        untrackStockMenu(menu)
    }
}
