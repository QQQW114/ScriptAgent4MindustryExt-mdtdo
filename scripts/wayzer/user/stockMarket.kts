@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("wayzer/user/trustLevel", "信任等级与账号主体")
@file:Depends("wayzer/user/seniorityLevel", "资历等级准入门槛")
@file:Depends("wayzer/user/trustPoint", "MDC钱包与缓存同步")
@file:Depends("wayzer/user/riskAgreement", "扩展玩法18+授权协议")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能状态")
@file:Depends("wayzer/maps", "对局结束与换图生命周期")
@file:Depends("coreMindustry/menu", "MenuV4交易界面")
@file:Depends("coreMindustry/utilTextInput", "操盘台新股录入文本输入")

package wayzer.user

import arc.util.Scaling
import cf.wayzer.scriptAgent.Event
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.with
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Result
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pillTag
import coreMindustry.lib.progressBar
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.game.EventType
import mindustry.game.Gamemode
import mindustry.game.Team
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.MapManager
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.ForumPostCreatedEvent
import wayzer.lib.LotteryDrawnEvent
import wayzer.lib.MdtStorage
import wayzer.lib.StockV2Crowding
import wayzer.lib.StockV2DebtRisk
import wayzer.lib.StockV2PoolMath
import wayzer.lib.StockV2Restitution
import wayzer.lib.PlayerData
import wayzer.lib.PlayerLikedEvent
import wayzer.lib.PlayerRecognizedEvent
import wayzer.lib.RandomFormChangedEvent
import wayzer.lib.ShopPurchaseEvent
import wayzer.lib.isDatabaseFeatureEnabled
import java.io.File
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
private val textInput = contextScript<coreMindustry.UtilTextInput>()

// ==================== 配色常量（全服统一红涨绿跌 · 高对比调校） ====================
private val COLOR_UP = "#ff6b72"       // 清爽珊瑚红（暗底高对比）
private val COLOR_DOWN = "#3ee382"     // 清爽翡翠绿（暗底高对比）
private val COLOR_FLAT = "#8896ad"     // 清晰灰蓝（持平）

private val QUOTA_WINDOW_SECONDS = 18_000L // 5 小时滑动窗口
private val DAY_SECONDS = 86_400L
private val WEEK_SECONDS = 7L * 86_400L
private val MONTH_SECONDS = 30L * 86_400L
private val MAX_BARS_RETAINED = 24
private val MAX_DRAW_QUEUE = 24
private val MIN_LEVERAGE_MARGIN_MDC = 10L
private val MIN_PRICE_MILLI = 0L

private val TIME_FMT_SHORT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(MdtStorage.SHANGHAI_ZONE)

// ==================== 可调配置项（适配 main / mdc-do 差异化调参） ====================
private val pulseIntervalSeconds by config.key(180, "行情脉冲推进间隔(秒，默认180=3分钟)")
private val effectiveRoundMinutes by config.key(15, "触发一次战局大事件所需的累计有效对局时长(分钟)")
private val dailyPoolFloorMdc by config.key(1000L, "水池历史兼容配置项(MDC；每日补给已改为按 dailyPoolTopUpLimitMdc 固定注入)")
private val dailyPoolTopUpLimitMdc by config.key(1000L, "每个上海自然日固定分别补入普通池、管理池的金额(MDC，0为停补)；不补发错过的天数")
private val poolRefillRatioPct by config.key(60, "正常水位回水比例(%；4级覆盖优先；负池先按100%还债)")
private val poolLowThresholdMdc by config.key(1000L, "各水池状态提示阈值(MDC)，不影响影线")
private val crowdBrakeBps by config.key(300, "普通标的自然波幅最大缩减，基点(0..500；0=关闭)")
private val crowdBrakeHighBps by config.key(500, "Pro/Ultra 标的自然波幅最大缩减，基点(0..500；0=关闭)")
private val newLeverageProfitSurchargeBps by config.key(50, "新开杠杆正毛利附加税率，基点(0..100；0=关闭，开仓锁定)")
private val debtMaxLeverage by config.key(10, "所属池负数时新开仓最高倍率(5..100)")
private val debtOrdinaryMaxLeverage by config.key(5, "负池不受高倍敞口附加限制的最大倍率")
private val debtAccountFloorMdc by config.key(2_500L, "负池高倍新仓账户名义额度的最低值")
private val debtAccountMarginFactor by config.key(5, "负池高倍新仓账户名义额度的套餐保证金倍数")
private val debtSymbolGrossCapMdc by config.key(100_000L, "负池高倍新仓同标的全服多空毛名义上限")
private val debtTurnoverFactor by config.key(2, "负池高倍新仓5小时累计额度/账户额度")
private val personalRiskLimitMdc by config.key(10_000L, "独立个人风险额度上限（非现金）")
private val personalRiskDailyRestoreMdc by config.key(1_000L, "个人风险账本每日恢复上限（非现金）")
private val personalRiskFloorMdc by config.key(-30_000L, "个人风险账本允许扣减的最低负余额下限（非现金；主服默认 -30000，分服可配 -100000）")
private val normalPoolDebtAllowanceMdc by config.key(30_000L, "普通池新增风险的负债容忍额(MDC)，不截断旧仓兑付")
private val staffPoolDebtAllowanceMdc by config.key(30_000L, "管理池新增风险的负债容忍额(MDC)，与普通池独立")
private fun poolDebtAllowance(pool: MdtStorage.StockPool): Long =
    (if (pool == MdtStorage.StockPool.STAFF) staffPoolDebtAllowanceMdc else normalPoolDebtAllowanceMdc)
        .coerceIn(0L, StockV2DebtRisk.MAX_POOL_ALLOWANCE)
private fun currentDebtPolicy(): StockV2DebtRisk.Policy {
    val maximum = debtMaxLeverage.coerceIn(5, 100)
    return StockV2DebtRisk.Policy(maxLeverage = maximum, ordinaryMax = debtOrdinaryMaxLeverage.coerceIn(2, maximum),
        accountFloorMdc = debtAccountFloorMdc.coerceIn(1L, 1_000_000_000_000L), accountMarginFactor = debtAccountMarginFactor.coerceIn(1,100),
        symbolGrossCapMdc = debtSymbolGrossCapMdc.coerceIn(1L, 1_000_000_000_000L), turnoverFactor = debtTurnoverFactor.coerceIn(1,100))
}
private fun activeSurchargeBps() = newLeverageProfitSurchargeBps.coerceIn(0,100)
private fun crowdCeiling(symbol: String): Int =
    (if ((resolveSymbolSpec(symbol)?.tierRequired?.order ?: 0) >= StockPlanTier.PRO.order) crowdBrakeHighBps else crowdBrakeBps).coerceIn(0,500)
private val requiredSeniorityLevel by config.key(0, "模拟盘交易最低资历等级(默认0即已登录即可)")
private val pvpMarketHalted by config.key(true, "PvP模式是否自动休市停盘")
private val enableGlobalBroadcast by config.key(false, "是否允许向全服公屏广播模拟盘大事件(默认关闭)")
private val enableBigLossBroadcast by config.key(true, "是否全服公屏广播单笔大亏/爆仓玩家（仅播报亏损，永不播报盈利，用于反赌警醒）")
private val bigLossBroadcastMinMdc by config.key(300L, "触发全服大亏警醒广播的单笔最小亏损额(MDC)")
private val goMonthlyMdc by config.key(500L, "AI套餐 Go 月卡价格(MDC)")
private val plusMonthlyMdc by config.key(1000L, "AI套餐 Plus 月卡价格(MDC)")
private val proMinAssetMdc by config.key(4000L, "AI套餐 Pro 最低全口径总资产门槛(MDC)")
private val proMinMonthlyMdc by config.key(1500L, "AI套餐 Pro 月卡保底价格(MDC)")
private val ultraMinAssetMdc by config.key(6000L, "AI套餐 Ultra 最低全口径总资产门槛(MDC)")
private val ultraMinMonthlyMdc by config.key(2250L, "AI套餐 Ultra 月卡保底价格(MDC)")
private val ultraRegretMaxRefundMdc by config.key(15000L, "AI套餐 Ultra 后悔卡单次返还封顶(MDC)")
private val regretWindowSeconds by config.key(600L, "后悔卡有效窗口期(秒，默认600=10分钟)")
private val ultraMaxPaidRegretPerCycle by config.key(2, "AI套餐 Ultra 每周期临时加购后悔卡上限(默认2张，0为禁止加购)")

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
        paidRegretLimit = 2,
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

private fun StockPlanTier.effectivePaidRegretLimit(cycleCode: String = "MONTH"): Int {
    val normCycle = cycleCode.trim().uppercase(Locale.ROOT)
    val baseLimit = when (this) {
        StockPlanTier.PLUS, StockPlanTier.PRO -> paidRegretLimit
        StockPlanTier.ULTRA -> ultraMaxPaidRegretPerCycle.coerceAtLeast(0)
        else -> 0
    }
    if (baseLimit <= 0) return 0
    return when (normCycle) {
        "MONTH" -> baseLimit
        "WEEK" -> min(1, baseLimit)
        else -> 0
    }
}

private fun tierPolicyOf(tierCode: String?): MdtStorage.StockV2TierPolicy {
    val tier = StockPlanTier.fromCode(tierCode)
    return MdtStorage.StockV2TierPolicy(
        transferCap5h = tier.transferCap5h,
        tradeCap5h = tier.tradeCap5h,
        maxLeverage = tier.maxLeverage,
        maxMarginMdc = tier.maxMarginMdc,
        maxConcurrentOpen = tier.maxConcurrentOpen,
        supportsRegret = tier.regretRates != null,
        paidRegretLimit = tier.effectivePaidRegretLimit(),
    )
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
    val sprite: String,
    val tagline: String,
    val fallbackSprite: String = "star",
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
    val pool: MdtStorage.StockPool? = null,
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
    val canUpgradeCycleToMonth: Boolean,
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
    val quoteRejection: String?,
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
        driverDesc = "随在线人气与战局推进温和波动",
        sprite = MenuV4Theme.itemSprite("titanium"),
        tagline = "全服人气晴雨表 · 稳健入门",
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
        driverDesc = "受社区抽奖、发帖与猫娘形态热度牵动",
        sprite = MenuV4Theme.itemSprite("silicon"),
        tagline = "社区萌系信仰股 · 活泼波动",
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
        driverDesc = "随每日全服签到人气稳步运行",
        sprite = MenuV4Theme.itemSprite("phase-fabric"),
        tagline = "签到驿站概念 · 稳健中盘",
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
        driverDesc = "商店军备与前线战损放大双向振幅",
        sprite = MenuV4Theme.itemSprite("plastanium"),
        tagline = "战备军工热门 · 双向波段",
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
        themeTag = "双向震荡",
        driverDesc = "社区综合热度放大双向波动",
        sprite = "block-hyper-processor-ui",
        tagline = "算力概念龙头 · 双向震荡",
        fallbackSprite = "hyper-processor",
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
        driverDesc = "高阶科技建筑活跃触发宽幅博弈",
        sprite = MenuV4Theme.itemSprite("surge-alloy"),
        tagline = "核心基建蓝筹 · 硬核博弈",
    ),
    StockV2SymbolSpec(
        symbol = "SING",
        name = "奇点算力控股",
        tierRequired = StockPlanTier.ULTRA,
        basePriceMilli = 680_000L,
        maxHoldingShares = 60L,
        sigmaMin = 0.060,
        sigmaMax = 0.140,
        wickFactor = 1.6,
        style = SymbolStyle.ULTRA_FOMO,
        themeTag = "高爆妖股",
        driverDesc = "可能突然大涨或大跌，注意高倍风险",
        sprite = "block-impact-reactor-ui",
        tagline = "奇点爆发概念 · 极速过山车",
        fallbackSprite = "impact-reactor",
    ),
    StockV2SymbolSpec(
        symbol = "THOR",
        name = "钍核超算光电",
        tierRequired = StockPlanTier.ULTRA,
        basePriceMilli = 999_000L,
        maxHoldingShares = 60L,
        sigmaMin = 0.070,
        sigmaMax = 0.160,
        wickFactor = 1.6,
        style = SymbolStyle.ULTRA_ROLLER,
        themeTag = "双面插针",
        driverDesc = "极端双面插针行情，高倍请严控仓位",
        sprite = "block-thorium-reactor-ui",
        tagline = "高能钍反应堆超算 · 极端插针",
        fallbackSprite = "thorium-reactor",
    ),
)

private val SYMBOL_SPEC_MAP: Map<String, StockV2SymbolSpec> = SYMBOL_SPECS.associateBy { it.symbol }

private fun dynamicSpecForRecord(rec: MdtStorage.StockV2SymbolRecord): StockV2SymbolSpec {
    val tier = StockPlanTier.fromCode(rec.tierRequired)
    return when (tier) {
        StockPlanTier.FREE -> StockV2SymbolSpec(
            symbol = rec.symbol,
            name = rec.name,
            tierRequired = tier,
            basePriceMilli = rec.basePriceMilli,
            maxHoldingShares = 400L,
            sigmaMin = 0.015,
            sigmaMax = 0.040,
            wickFactor = 0.55,
            style = SymbolStyle.ENTRY_GENTLE,
            themeTag = "扩展新股",
            driverDesc = "随在线人数与社区活动温和波动",
            sprite = "star",
            tagline = "管理员发行新股 · 入门稳健",
        )
        StockPlanTier.GO -> StockV2SymbolSpec(
            symbol = rec.symbol,
            name = rec.name,
            tierRequired = tier,
            basePriceMilli = rec.basePriceMilli,
            maxHoldingShares = 250L,
            sigmaMin = 0.025,
            sigmaMax = 0.060,
            wickFactor = 0.70,
            style = SymbolStyle.MID_STEADY,
            themeTag = "扩展新股",
            driverDesc = "随签到与社区互动中幅波动",
            sprite = "star",
            tagline = "管理员发行新股 · Go 档活跃",
        )
        StockPlanTier.PLUS -> StockV2SymbolSpec(
            symbol = rec.symbol,
            name = rec.name,
            tierRequired = tier,
            basePriceMilli = rec.basePriceMilli,
            maxHoldingShares = 160L,
            sigmaMin = 0.035,
            sigmaMax = 0.085,
            wickFactor = 0.85,
            style = SymbolStyle.HIGH_SLOW_UP,
            themeTag = "扩展新股",
            driverDesc = "随社区综合活跃度宽幅波动",
            sprite = "star",
            tagline = "管理员发行新股 · Plus 档趋势",
        )
        StockPlanTier.PRO -> StockV2SymbolSpec(
            symbol = rec.symbol,
            name = rec.name,
            tierRequired = tier,
            basePriceMilli = rec.basePriceMilli,
            maxHoldingShares = 100L,
            sigmaMin = 0.050,
            sigmaMax = 0.115,
            wickFactor = 1.00,
            style = SymbolStyle.PRO_HARDCORE,
            themeTag = "扩展新股",
            driverDesc = "随高阶科技活跃度剧烈博弈",
            sprite = "star",
            tagline = "管理员发行新股 · Pro 档硬核",
        )
        StockPlanTier.ULTRA -> StockV2SymbolSpec(
            symbol = rec.symbol,
            name = rec.name,
            tierRequired = tier,
            basePriceMilli = rec.basePriceMilli,
            maxHoldingShares = 60L,
            sigmaMin = 0.070,
            sigmaMax = 0.155,
            wickFactor = 1.25,
            style = SymbolStyle.ULTRA_ROLLER,
            themeTag = "扩展新股",
            driverDesc = "高波动妖股 · 高频上下插针",
            sprite = "star",
            tagline = "管理员发行新股 · Ultra 档极险",
        )
    }
}

private fun resolveSymbolSpec(
    symbol: String,
    snap: MdtStorage.StockV2MarketSnapshot = cachedMarketSnapshot,
): StockV2SymbolSpec? {
    val key = symbol.trim().uppercase(Locale.ROOT)
    SYMBOL_SPEC_MAP[key]?.let { return it }
    val rec = snap.symbols.firstOrNull { it.symbol.equals(key, ignoreCase = true) } ?: return null
    return dynamicSpecForRecord(rec)
}

private fun orderedMarketSymbols(
    snap: MdtStorage.StockV2MarketSnapshot,
): List<MdtStorage.StockV2SymbolRecord> {
    val byCode = snap.symbols.associateBy { it.symbol }
    val builtIn = SYMBOL_SPECS.mapNotNull { byCode[it.symbol] }
    val builtInCodes = SYMBOL_SPEC_MAP.keys
    val custom = snap.symbols
        .filter { it.symbol !in builtInCodes }
        .sortedWith(
            compareBy<MdtStorage.StockV2SymbolRecord>(
                { StockPlanTier.fromCode(it.tierRequired).order },
                { it.basePriceMilli },
                { it.symbol },
            )
        )
    return builtIn + custom
}

private fun parseBasePriceMilli(raw: String): Long? {
    val text = raw.trim()
    if (text.isEmpty() || text.startsWith("+") || text.startsWith("-")) return null
    val bd = text.toBigDecimalOrNull() ?: return null
    if (bd.signum() <= 0) return null
    val milli = runCatching {
        bd.multiply(BigDecimal(1_000L)).setScale(0, RoundingMode.HALF_UP).longValueExact()
    }.getOrNull() ?: return null
    return milli.takeIf { it in MdtStorage.STOCK_V2_MIN_BASE_PRICE_MILLI..MdtStorage.STOCK_V2_MAX_BASE_PRICE_MILLI }
}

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

private val eventsBySymbol = EVENT_SCRIPTS.groupBy { it.symbol }

// ==================== 运行时状态与 O(1) 计数器 ====================
private val marketMutex = Mutex()
// Only a successful pulse may stage discounts for the following pulse. UI refresh/individual orders never write this.
private var crowdForSeq = -1L
private var stagedCrowd = emptyMap<String, Double>()
private var crowdListingGeneration = emptyMap<String, Long>()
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

private data class StockMainSession(
    val player: Player,
    val menu: MenuV4,
    val autoRefreshEnabled: () -> Boolean,
)

private val activeMenus = ConcurrentHashMap.newKeySet<MenuV4>()
private val activeMainSessions = ConcurrentHashMap<String, StockMainSession>()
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

private fun syncStockPoolPolicy() {
    MdtStorage.stockPoolPolicy(dailyPoolTopUpLimitMdc.coerceAtLeast(0L))
    val limit = personalRiskLimitMdc.coerceIn(0L, 1_000_000_000L)
    val restore = personalRiskDailyRestoreMdc.coerceIn(0L, limit)
    val floor = personalRiskFloorMdc.coerceIn(-1_000_000_000L, 0L)
    MdtStorage.configureStockV2PersonalRisk(limit, restore, floor)
}

private fun buildEmptyMarketSnapshot(): MdtStorage.StockV2MarketSnapshot {
    val now = Instant.now()
    val today = MdtStorage.shanghaiDateString(now)
    return MdtStorage.StockV2MarketSnapshot(
        state = MdtStorage.StockV2StateRecord(
            pulseSeq = 0L,
            activeRoundMillis = 0L,
            payoutPoolMdc = 0L, // 数据库快照加载前不虚报可用保险池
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

private fun trackMainSession(player: Player, menu: MenuV4, autoRefreshEnabled: () -> Boolean) {
    activeMenus.add(menu)
    activeMainSessions[player.uuid()] = StockMainSession(player, menu, autoRefreshEnabled)
}

private fun untrackMainSession(player: Player, menu: MenuV4) {
    activeMenus.remove(menu)
    val cur = activeMainSessions[player.uuid()]
    if (cur?.menu === menu) activeMainSessions.remove(player.uuid())
}

private fun closePlayerStockMenus(playerUuid: String) {
    activeMainSessions.remove(playerUuid)?.let { runCatching { it.menu.close() } }
}

private fun closeAllStockMenus() {
    val snapshot = activeMenus.toList()
    activeMenus.clear()
    activeMainSessions.clear()
    snapshot.forEach { runCatching { it.close() } }
}

// ==================== 状态、权限与准入 ====================
private fun stockEnabled(): Boolean = isDatabaseFeatureEnabled(DatabaseFeature.StockMarket)

private fun isCurrentPvpMap(): Boolean {
    if (Vars.state.rules.pvp) return true
    return runCatching { MapManager.current.mode == Gamemode.pvp }.getOrDefault(false)
}

private fun isCurrentSandboxMap(): Boolean {
    if (Vars.state.rules.infiniteResources || Vars.state.rules.editor) return true
    if (Vars.state.rules.tags.entries().any { it.key.equals("@unlimited", ignoreCase = true) && !it.value.equals("false", true) && it.value != "0" }) {
        return true
    }
    // 仅检查玩家默认队伍，避免普通攻防/生存图中敌方 AI 队伍(Team.crux)默认 cheat=true 误触发「沙盒休市」
    return runCatching {
        val playerTeam = Vars.state.rules.defaultTeam ?: Team.sharded
        val tr = Vars.state.rules.teams[playerTeam]
        tr.infiniteResources || tr.cheat
    }.getOrDefault(false)
}

private fun currentMarketStatus(): MarketStatus = when {
    !stockEnabled() -> MarketStatus.CLOSED_ADMIN
    pvpMarketHalted && isCurrentPvpMap() -> MarketStatus.HALTED_PVP
    isCurrentSandboxMap() -> MarketStatus.HALTED_SANDBOX
    else -> MarketStatus.OPEN
}

private fun marketStatusDeniedMessage(status: MarketStatus, isExitOp: Boolean = false): String = when (status) {
    MarketStatus.HALTED_PVP -> if (isExitOp) "" else "当前为 PvP 对战模式，社区模拟盘已休市停盘（仅允许卖出、平仓与转出）。"
    MarketStatus.HALTED_SANDBOX -> if (isExitOp) "" else "当前为沙盒/编辑器/无限资源模式，社区模拟盘已休市停盘（仅允许卖出、平仓与转出）。"
    MarketStatus.CLOSED_ADMIN -> if (isExitOp) "" else "社区模拟盘当前处于管理员停用（退场）状态，仅允许卖出、平仓与转出。"
    MarketStatus.OPEN -> ""
}

// 复用全服核心 4 级 isTrustAdmin（未登录原生 admin、4- 常务管理与 3++ 协管均被拦截；已登录原生 admin 按全服 trustLevel 口径视同 4 级）
private fun isCoreStockAdmin(player: Player?): Boolean =
    player == null || with(trustLevel) { isTrustAdmin(player) }

private val poolLookupFailure = "无法核实当前账号的结算水池，请重开菜单后重试；已有持仓仍可按原池退出。"

/** Never use the optimistic trust cache or a client-supplied pool for new financial operations. */
private data class StockMembership(val pool: MdtStorage.StockPool, val nativeAdmin: Boolean)

private fun stockPoolForLevel(code: String): MdtStorage.StockPool = with(trustLevel) {
    if (isPluginAdminOrHigher(code)) MdtStorage.StockPool.STAFF else MdtStorage.StockPool.NORMAL
}

private suspend fun resolveStockMembership(player: Player, uid: String): StockMembership? {
    fun sameAuthenticatedSession() = player.con.isConnected && PlayerData[player].authed &&
        PlayerData[player].id == uid && MdtStorage.isPersistentAccountUid(uid)
    val native = withContext(Dispatchers.game) { if (sameAuthenticatedSession()) player.admin else null } ?: return null
    val role = withContext(Dispatchers.IO) {
        try {
            with(trustLevel) { readAuthenticatedTrustLevelCode(uid, native) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warning("[StockMarket] stock pool identity lookup failed: ${e.javaClass.simpleName}")
            null
        }
    } ?: return null
    return withContext(Dispatchers.game) {
        if (sameAuthenticatedSession() && player.admin == native) StockMembership(stockPoolForLevel(role), native) else null
    }
}

private suspend fun resolveStockPool(player: Player, uid: String): MdtStorage.StockPool? = resolveStockMembership(player, uid)?.pool

private fun StockMembership.matchesStoredRole(raw: String?): Boolean =
    with(trustLevel) { authenticatedTrustLevelFromStored(raw, nativeAdmin) }?.let(::stockPoolForLevel) == pool

private fun describeStockPool(market: MdtStorage.StockV2MarketSnapshot, pool: MdtStorage.StockPool): String {
    val state = market.poolState(pool)
    val pct = state.refillRatioOverridePct ?: poolRefillRatioPct.coerceIn(0, 100)
    val rule = if (state.payoutPoolMdc < 0L) "还债 100%，转正后 $pct%；新杠杆上限 ${currentDebtPolicy().maxLeverage}x" else "正常回水 $pct%"
    return "${pool.label} ${formatMdc(state.payoutPoolMdc)} MDC（${poolWaterLevelLabel(state.payoutPoolMdc).first}；$rule）"
}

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
        poolMdc < 0L -> "欠款" to MenuV4Theme.DANGER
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
    val data = PlayerData[player]
    if (data.authed && MdtStorage.isPersistentAccountUid(data.id)) {
        val accepted = withContext(Dispatchers.IO) { with(riskAgreement) { hasAcceptedRiskAgreement(data.id) } }
        if (accepted) return true
    }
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

private fun roundCeilMilliToMdc(shares: Long, priceMilli: Long): Long {
    if (shares <= 0L || priceMilli <= 0L) return 0L
    return BigDecimal.valueOf(shares)
        .multiply(BigDecimal.valueOf(priceMilli))
        .divide(BigDecimal.valueOf(1_000L), 0, RoundingMode.CEILING)
        .longValueExact()
}

private fun roundFloorMilliToMdc(shares: Long, priceMilli: Long): Long {
    if (shares <= 0L || priceMilli <= 0L) return 0L
    return BigDecimal.valueOf(shares)
        .multiply(BigDecimal.valueOf(priceMilli))
        .divide(BigDecimal.valueOf(1_000L), 0, RoundingMode.FLOOR)
        .longValueExact()
}

private fun formatPrice(milli: Long): String =
    BigDecimal.valueOf(milli, 3).stripTrailingZeros().let {
        if (it.scale() < 2) it.setScale(2, RoundingMode.UNNECESSARY) else it
    }.toPlainString()

private fun formatMdc(value: Long): String = String.format(Locale.US, "%,d", value)

private fun formatPct(currentMilli: Long, baseMilli: Long): String {
    if (baseMilli <= 0L) return "—"
    val pct = (currentMilli - baseMilli) * 100.0 / baseMilli.toDouble()
    val sign = if (pct > 0.0001) "+" else ""
    return String.format(Locale.ROOT, "%s%.2f%%", sign, pct)
}

private fun changeColor(currentMilli: Long, baseMilli: Long): String = when {
    currentMilli > baseMilli -> COLOR_UP
    currentMilli < baseMilli -> COLOR_DOWN
    else -> COLOR_FLAT
}

private fun formatRelistCooldown(delistedAt: Instant?, now: Instant = Instant.now()): String {
    if (delistedAt == null) return "退市冷却中 · 等待确认退市时间"
    val wait = java.time.Duration.between(now, delistedAt.plusSeconds(MdtStorage.STOCK_V2_RELIST_SECONDS))
    if (wait.isNegative || wait.isZero) return "冷却已满 · 待重新上市"
    val seconds = (wait.seconds + if (wait.nano > 0) 1L else 0L).coerceAtMost(MdtStorage.STOCK_V2_RELIST_SECONDS)
    return "退市冷却中 · 剩余 " + formatDurationShort(seconds)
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
            if (milli < 0L) return null
            StockV2DrawToken("abs:$milli", isAbs = true, value = milli, isSpike = false)
        }
        t.startsWith("@") -> {
            val bd = t.removePrefix("@").trim().toBigDecimalOrNull() ?: return null
            if (bd.signum() < 0) return null
            val milli = runCatching {
                bd.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact()
            }.getOrNull() ?: return null
            if (milli == 0L && bd.signum() > 0) return null // Only explicit zero may delist.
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

private fun calcSpotSellFee(grossMdc: Long, bracketBasisMdc: Long = grossMdc): Long {
    if (grossMdc <= 0L) return 0L
    val basis = max(grossMdc, bracketBasisMdc)
    val rate = when {
        basis <= 300L -> BigDecimal("0.01")
        basis <= 2_000L -> BigDecimal("0.02")
        basis <= 10_000L -> BigDecimal("0.035")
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

private fun computeEstLeverageRawPnl(
    marginMdc: Long, leverage: Int, side: String, entryPriceMilli: Long, curPriceMilli: Long,
): Long = StockV2PoolMath.leverageRaw(marginMdc, leverage, side, entryPriceMilli, curPriceMilli)

private fun estimateLeverageNetPnl(marginMdc: Long, leverage: Int, side: String, entryPriceMilli: Long,
                                    curPriceMilli: Long, surchargeBps: Int): Long =
    StockV2PoolMath.leverageNet(computeEstLeverageRawPnl(marginMdc, leverage, side, entryPriceMilli, curPriceMilli), marginMdc) {
        StockV2DebtRisk.profitTax(it, surchargeBps)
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
    StockPlanTier.PLUS -> maxOf(350L, ceilPercent(orderLossMdc.coerceAtLeast(0L), BigDecimal("0.20")))
    StockPlanTier.PRO -> maxOf(1_200L, ceilPercent(orderLossMdc.coerceAtLeast(0L), BigDecimal("0.45")))
    StockPlanTier.ULTRA -> maxOf(
        ceilPercent((netWorthMdc + orderLossMdc).coerceAtLeast(0L), BigDecimal("0.15")),
        ceilPercent(orderLossMdc.coerceAtLeast(0L), BigDecimal("0.75")),
        800L,
    )
    else -> 0L
}

private fun computeNetWorthBreakdown(
    snap: MdtStorage.StockV2PlayerSnapshot,
    symbolPriceMap: Map<String, Long>,
): Triple<Long, Long, Long> {
    var holdingsVal = 0L
    snap.holdings.forEach { h ->
        val price = if (symbolPriceMap.isEmpty()) h.avgCostMilli else (symbolPriceMap[h.symbol] ?: 0L)
        holdingsVal += roundFloorMilliToMdc(h.shares, price)
    }
    var openMargin = 0L
    var openGrossGain = 0L
    snap.openPositions.forEach { pos ->
        if (pos.kind == "LEVERAGE" && pos.status == "OPEN") {
            val margin = pos.marginMdc.coerceAtLeast(0L)
            openMargin += margin
            val price = symbolPriceMap[pos.symbol] ?: pos.entryPriceMilli
            openGrossGain += StockV2PoolMath.leverageRaw(margin, pos.leverage, pos.side, pos.entryPriceMilli, price)
                .coerceAtLeast(0L)
        }
    }
    // Subscription/regret-card pricing uses gross positive exposure, not the withdrawable after-tax P&L.
    val total = snap.walletCurrentMdc.toLong().coerceAtLeast(0L) +
        snap.account.cashMdc.coerceAtLeast(0L) + holdingsVal + openMargin + openGrossGain +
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
    val name = resolveSymbolSpec(symbol)?.name ?: symbol
    val pnlText = if (realizedPnlMdc >= 0L) "盈利 +${realizedPnlMdc}" else "亏损 ${realizedPnlMdc}"
    return "卖出 $name ${shares}股，成交 ${grossMdc} MDC，$pnlText MDC".take(128)
}

private fun buildManualCloseNote(symbol: String, closePriceMilli: Long, realizedPnlMdc: Long, payoutMdc: Long): String {
    val name = resolveSymbolSpec(symbol)?.name ?: symbol
    val pnlText = if (realizedPnlMdc >= 0L) "盈利 +${realizedPnlMdc}" else "亏损 ${realizedPnlMdc}"
    return "手动平仓 $name，平仓价 ${formatPrice(closePriceMilli)}，$pnlText MDC，回款 ${payoutMdc} MDC".take(128)
}

private fun buildPulseSettlementNote(notice: MdtStorage.StockV2SettlementNotice): String {
    val name = resolveSymbolSpec(notice.symbol)?.name ?: notice.symbol
    val dir = if (notice.side == "SHORT") "买跌" else "买涨"
    val reason = when (notice.status) {
        "LIQUIDATED" -> "触发强平爆仓"
        "AUTO_TP" -> "触发自动止盈"
        "AUTO_SL" -> "触发自动止损"
        "EXPIRED" -> "达到最长持仓自动平仓"
        "DELISTED" -> "归零退市结算"
        else -> "自动结算"
    }
    val pnlText = if (notice.realizedPnlMdc >= 0L) "+${notice.realizedPnlMdc}" else "${notice.realizedPnlMdc}"
    val capHint = if (notice.poolCapped) "（受水池封顶）" else ""
    if (notice.status == "LIQUIDATED" && (notice.candleOpenMilli > 0L || notice.candleHighMilli > 0L)) {
        val isShort = notice.side == "SHORT"
        val extremeTxt = if (isShort) "冲高${formatPrice(notice.candleHighMilli)}" else "下探${formatPrice(notice.candleLowMilli)}"
        val washoutTag = if ((!isShort && notice.candleCloseMilli > notice.candleOpenMilli) ||
            (isShort && notice.candleCloseMilli < notice.candleOpenMilli)
        ) "插针" else ""
        return "$name ${notice.leverage}x $dir·${washoutTag}强平(开${formatPrice(notice.candleOpenMilli)}收${formatPrice(notice.candleCloseMilli)}/$extremeTxt/线${formatPrice(notice.closePriceMilli)}) $pnlText MDC".take(128)
    }
    return "$name ${notice.leverage}x $dir · $reason · 价 ${formatPrice(notice.closePriceMilli)} · $pnlText MDC$capHint".take(128)
}

// 上一根脉冲结算快照（展示已结束脉冲的氛围，杜绝窥探当前未结算计数器抢跑）
@Volatile private var prevPulseOnlineAvg: Int = 0
@Volatile private var prevPulseWaves: Int = 0
@Volatile private var prevPulseLottery: Int = 0
@Volatile private var prevPulseSocial: Int = 0
@Volatile private var prevPulseCatgirl: Int = 0
@Volatile private var prevPulseShop: Int = 0
@Volatile private var prevPulseUnits: Int = 0
@Volatile private var prevPulseHighBlocks: Int = 0
@Volatile private var prevPulseSignInDelta: Int = 0
@Volatile private var nextPulseJitterFactor: Double = 1.0

private fun snapshotPrevPulseDrivers(avgOnline: Int, signInDelta: Int) {
    prevPulseOnlineAvg = avgOnline
    prevPulseWaves = ctrWaves.get()
    prevPulseLottery = ctrLotteryDraws.get()
    prevPulseSocial = ctrLikes.get() + ctrForumPosts.get()
    prevPulseCatgirl = ctrCatgirlForms.get()
    prevPulseShop = ctrShopBuys.get()
    prevPulseUnits = ctrUnitDestroys.get()
    prevPulseHighBlocks = ctrHighBlockAbs.get()
    prevPulseSignInDelta = signInDelta
}

private fun buildSymbolDriverSummary(symbol: String): String {
    return when (symbol.uppercase(Locale.ROOT)) {
        "TI00" -> "上轮均在线 ${prevPulseOnlineAvg} 人 · 波次 ${prevPulseWaves} · 波动节奏温和"
        "NEKO" -> "上轮社区互动 ${prevPulseSocial} · 抽奖 ${prevPulseLottery} · 猫娘形态 ${prevPulseCatgirl}（仅影响振幅）"
        "KRMI" -> "今日全服签到 ${lastSignInTotalCount} 人（上轮新增 ${prevPulseSignInDelta}，仅影响振幅）"
        "HYBD" -> "上轮商店成交 ${prevPulseShop} · 战损 ${prevPulseUnits} · 双向波段活跃"
        "GPTX" -> {
            val act = prevPulseLottery + prevPulseSocial + prevPulseShop + prevPulseWaves
            "上轮社区综合热度 ${act} · 双向震荡"
        }
        "ANUK" -> "上轮高阶科技建造/摧毁 ${prevPulseHighBlocks} · 双向宽幅博弈"
        "SING" -> "高爆发概念妖股 · 可能突然大涨或大跌"
        "THOR" -> "极端双面过山车 · 高频上下插针，高倍极易归零"
        else -> resolveSymbolSpec(symbol)?.driverDesc ?: "随市场随机震荡"
    }
}

private fun previewLeverageOrder(
    rec: MdtStorage.StockV2SymbolRecord,
    side: String,
    leverage: Int,
    marginMdc: Long,
    takeProfitPct: Int,
    stopLossPct: Int,
): StockV2LeveragePreview? {
    val entry = rec.lastPriceMilli.takeIf { it > 0L } ?: return null
    val lev = leverage.coerceIn(2, 100)
    val normSide = if (side.equals("SHORT", ignoreCase = true)) "SHORT" else "LONG"
    val cushion = leverageCushion(lev)
    val liq = StockV2DebtRisk.liquidationPriceMilli(entry, normSide, lev, cushion)
    val bounds = StockV2DebtRisk.priceBounds(rec.basePriceMilli)
    val quoteRejection = when {
        !bounds.admits(normSide, rec.prevPriceMilli, entry) -> "当前报价不允许新开该方向仓位。"
        normSide == "SHORT" && !bounds.admitsShortLiquidation(liq) -> "当前倍率的预估强平价不符合报价风控，暂不能开空。"
        else -> null
    }
    return StockV2LeveragePreview(
        symbol = rec.symbol,
        side = normSide,
        leverage = lev,
        marginMdc = marginMdc.coerceAtLeast(0L),
        entryPriceMilli = entry,
        liqPriceMilli = liq,
        liqDistancePct = abs(liq - entry) * 100.0 / entry,
        maxPulses = leverageMaxPulses(lev),
        takeProfitPct = takeProfitPct.coerceAtLeast(0),
        stopLossPct = stopLossPct.coerceAtLeast(0),
        quoteRejection = quoteRejection,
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
    val priceMap = cachedMarketSnapshot.symbols.associate { it.symbol to it.lastPriceMilli }
    var openGain = 0L
    snap.openPositions.forEach { op ->
        if (op.status == "OPEN" && op.kind == "LEVERAGE") {
            val curP = priceMap[op.symbol] ?: op.entryPriceMilli
            val u = computeEstLeverageRawPnl(op.marginMdc, op.leverage, op.side, op.entryPriceMilli, curP)
            if (u > 0L) openGain += u
        }
    }
    val totalOffset = gain5h + openGain
    val eligLoss = (orderLoss - totalOffset).coerceAtLeast(0L)
    if (eligLoss <= 0L) return deny("近 5 小时正盈利与当前浮盈已覆盖本笔亏损", gain5h = totalOffset, remSec = remSec)

    val curPool = cachedMarketSnapshot.poolState(pos.pool).payoutPoolMdc.coerceAtLeast(0L)
    val rawRefund = calcRegretRefund(ctx.effectiveTier, eligLoss, orderLoss)
    val refund = rawRefund.coerceAtMost(curPool)
    if (refund <= 0L) {
        val msg = if (rawRefund > 0L && curPool <= 0L) "原订单的${pos.pool.label}余额不足，暂无法返还" else "可返还金额为 0 MDC"
        return deny(msg, gain5h = totalOffset, elig = eligLoss, remSec = remSec)
    }

    val usePaid = snap.account.freeRegretLeft <= 0
    if (!usePaid) {
        val capNote = if (refund < rawRefund) "（受水池封顶）" else ""
        return StockV2RegretPreview(true, "免费卡预估返还额$capNote；原池可用的未承诺余额不足时，返还可能减少或为零", orderLoss, totalOffset, eligLoss, refund, false, 0L, remSec, false)
    }
    val limit = ctx.effectiveTier.effectivePaidRegretLimit(snap.account.planCycle)
    if (limit <= 0) {
        return deny("当前为日卡周期，暂不支持临时加购后悔卡（周卡限 1 张 / 月卡限 2 张）", gain5h = totalOffset, elig = eligLoss, refund = refund, paid = true, remSec = remSec)
    }
    if (snap.account.paidRegretUsed >= limit) {
        return deny("本周期临时加购后悔卡已达上限（${snap.account.paidRegretUsed}/${limit} 张）", gain5h = totalOffset, elig = eligLoss, refund = refund, paid = true, remSec = remSec)
    }
    val cardPrice = calcPaidRegretCardPrice(ctx.effectiveTier, ctx.netWorthMdc, orderLoss)
    if (cardPrice >= refund) {
        return deny(
            "加购成本（$cardPrice MDC）不低于可返还额（$refund MDC），已拦截防亏双倍",
            gain5h = totalOffset, elig = eligLoss, refund = refund, paid = true, price = cardPrice, remSec = remSec, inv = true
        )
    }
    return StockV2RegretPreview(true, "卡价 ${cardPrice} MDC，预计返还 ${refund} MDC；原池未承诺余额不足时不扣费，待水池恢复再试", orderLoss, totalOffset, eligLoss, refund, true, cardPrice, remSec, false)
}

// ==================== 定价与脉冲引擎（§C3） ====================
// Each signed group gets the opposite group's total absolute midpoint as its weight.
// Multiplying by two keeps half-basis-point midpoints exact. Neutral stories contribute zero.
private fun eventWeights(events: List<StockV2EventScript>): List<Int> {
    val mids = events.map { it.minBps + it.maxBps }
    val up = mids.sumOf { it.coerceAtLeast(0) }
    val down = mids.sumOf { (-it).coerceAtLeast(0) }
    require(up > 0 && down > 0) { "事件剧本必须同时包含正负冲击" }
    return mids.map { when {
        it > 0 -> down
        it < 0 -> up
        else -> (up + down) / 2
    } }
}

private fun chooseEvent(events: List<StockV2EventScript>, rng: ThreadLocalRandom): StockV2EventScript {
    val weights = eventWeights(events)
    var draw = rng.nextInt(weights.sum())
    for (i in events.indices) {
        draw -= weights[i]
        if (draw < 0) return events[i]
    }
    error("事件抽样权重异常")
}

// At the ceiling a non-constant martingale is impossible. Allow a retreat only there.
private fun naturalLogCap(open: Long, upper: Long): Double {
    return if (open == upper) 0.03 else kotlin.math.ln1p((upper - open).toDouble() / open)
}

private fun eventLogImpulse(open: Long, upper: Long, delta: Double, bps: Int, maxAbsBps: Int): Double {
    // Use the same scale for both signs, before a single stochastic rounding of the final price.
    val room = (upper / (open * kotlin.math.exp(delta)) - 1.0).coerceAtLeast(0.0)
    return kotlin.math.ln1p(bps * minOf(0.0001, room / maxAbsBps))
}

private fun exactUniformCosh(halfWidth: Double, cap: Double): Double {
    if (halfWidth <= 1e-12) return 1.0
    return if (halfWidth <= cap) {
        kotlin.math.sinh(halfWidth) / halfWidth
    } else {
        (kotlin.math.sinh(cap) + (halfWidth - cap) * kotlin.math.cosh(cap)) / halfWidth
    }
}

private fun sampleMartingaleMixture(
    rng: ThreadLocalRandom,
    components: List<Pair<Double, Double>>,
    scale: Double,
    symCap: Double,
): Double {
    var expectedMult = 0.0
    for ((w, hw) in components) {
        expectedMult += w * exactUniformCosh(hw * scale, symCap)
    }
    val jensenOffset = kotlin.math.ln(expectedMult.coerceAtLeast(1.0))
    val u = rng.nextDouble()
    var acc = 0.0
    var chosenHalf = components.last().second
    for ((w, hw) in components) {
        acc += w
        if (u < acc) {
            chosenHalf = hw
            break
        }
    }
    val scaledHalf = (chosenHalf * scale).coerceAtLeast(0.0)
    val raw = if (scaledHalf <= 0.0) 0.0 else rng.nextDouble(-scaledHalf, scaledHalf)
    return raw.coerceIn(-symCap, symCap) - jensenOffset
}

private fun computeNextSymbolUpdate(
    rec: MdtStorage.StockV2SymbolRecord,
    nextPulseSeq: Long,
    todayKey: String,
    crowdBrake: Double,
    eventScript: StockV2EventScript?,
    eventBps: Int,
): MdtStorage.StockV2PulseSymbolUpdate {
    val spec = SYMBOL_SPEC_MAP[rec.symbol] ?: dynamicSpecForRecord(rec)
    val base = rec.basePriceMilli.coerceAtLeast(MIN_PRICE_MILLI)
    val (minP, maxP) = StockV2DebtRisk.priceBounds(base)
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

    if (open == 0L) {
        close = 0L; high = 0L; low = 0L
        drawQueue.clear()
        newEventText = "已归零退市"
    } else if (drawQueue.isNotEmpty()) {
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
        if (head.isSpike) {
            val spikeMult = 2.1
            val wUp = (open * rng.nextDouble(0.15 * sigma, max(0.25 * sigma, wickFactor * sigma * spikeMult))).roundToLong()
            val wDown = (open * rng.nextDouble(0.15 * sigma, max(0.25 * sigma, wickFactor * sigma * spikeMult))).roundToLong()
            high = (max(open, close) + wUp).coerceIn(minP, maxP)
            low = (min(open, close) - wDown).coerceIn(minP, maxP)
        } else {
            val dirWick = (open * rng.nextDouble(0.0, max(0.15 * sigma, wickFactor * 0.65 * sigma))).roundToLong()
            high = (max(open, close) + if (close >= open) dirWick else 0L).coerceIn(minP, maxP)
            low = (min(open, close) - if (close <= open) dirWick else 0L).coerceIn(minP, maxP)
        }
    } else {
        val avgOnline = if (ctrOnlineSamples.get() > 0L) {
            (ctrOnlineSum.get() / ctrOnlineSamples.get()).toInt().coerceAtLeast(0)
        } else {
            Groups.player.size()
        }
        val communityAct = ctrLotteryDraws.get() + ctrLikes.get() + ctrForumPosts.get() + ctrShopBuys.get() + ctrWaves.get()

        // 所有外部人流/互动/建造/签到信号仅对称微调波动幅度(volBoost)；
        // 未触顶时按实际剩余空间对称截断，再按当根参数修正价格期望。
        val symCap = naturalLogCap(open, maxP)
        val naturalScale = if (eventScript == null) (1.0 - crowdBrake).coerceIn(0.0, 1.0) else 1.0
        val mixture: List<Pair<Double, Double>> = when (spec?.style) {
            SymbolStyle.ENTRY_GENTLE -> {
                val volBoost = (1.0 + (avgOnline.coerceAtMost(25) * 0.005 + ctrWaves.get().coerceAtMost(15) * 0.008)).coerceIn(1.0, 1.22)
                listOf(0.90 to sigma * volBoost, 0.10 to 1.60 * sigma * volBoost)
            }
            SymbolStyle.ENTRY_LIVELY -> {
                val score = ctrLotteryDraws.get() + ctrLikes.get() + ctrForumPosts.get() + ctrFormChanges.get() + ctrCatgirlForms.get()
                val volBoost = (1.0 + score.coerceAtMost(25) * 0.008).coerceIn(1.0, 1.22)
                listOf(0.88 to sigma * volBoost, 0.12 to 1.60 * sigma * volBoost)
            }
            SymbolStyle.MID_STEADY -> {
                val volBoost = (1.0 + lastSignInDelta.coerceAtMost(20) * 0.01).coerceIn(1.0, 1.22)
                listOf(0.25 to 0.25 * sigma * volBoost, 0.65 to sigma * volBoost, 0.10 to 1.60 * sigma * volBoost)
            }
            SymbolStyle.MID_VOLATILE -> {
                val volBoost = (1.0 + (ctrShopBuys.get() + ctrUnitDestroys.get() / 25.0).coerceAtMost(25.0) * 0.01).coerceIn(1.0, 1.25)
                listOf(0.25 to 0.25 * sigma * volBoost, 0.65 to sigma * volBoost, 0.10 to 1.65 * sigma * volBoost)
            }
            SymbolStyle.HIGH_SLOW_UP -> {
                val volBoost = (1.0 + communityAct.coerceAtMost(25) * 0.01).coerceIn(1.0, 1.25)
                listOf(0.25 to 0.25 * sigma * volBoost, 0.65 to sigma * volBoost, 0.10 to 1.55 * sigma * volBoost)
            }
            SymbolStyle.PRO_HARDCORE -> {
                val volBoost = (1.0 + ctrHighBlockAbs.get().coerceAtMost(25) * 0.01).coerceIn(1.0, 1.25)
                listOf(0.30 to 0.25 * sigma * volBoost, 0.60 to sigma * volBoost, 0.10 to 1.50 * sigma * volBoost)
            }
            SymbolStyle.ULTRA_FOMO -> {
                // 四态零中心重尾对称分布（30% 窄幅蓄力 / 58% 宽幅震荡 / 9% 爆拉或闪崩 / 3% 黑天鹅），严格鞅修正
                listOf(0.30 to 0.25 * sigma, 0.58 to 1.05 * sigma, 0.09 to 0.20, 0.03 to 0.28)
            }
            SymbolStyle.ULTRA_ROLLER -> {
                // 四态零中心极端过山车重尾对称分布（32% 潜伏 / 56% 过山车 / 9% 超载或熔毁 / 3% 黑天鹅），严格鞅修正
                listOf(0.32 to 0.25 * sigma, 0.56 to 1.05 * sigma, 0.09 to 0.22, 0.03 to 0.30)
            }
            null -> listOf(1.0 to sigma)
        }

        var delta = sampleMartingaleMixture(rng, mixture, naturalScale, symCap)

        if (eventScript != null) {
            val maxShock = eventsBySymbol.getValue(rec.symbol).maxOf { max(abs(it.minBps), abs(it.maxBps)) }
            delta += eventLogImpulse(open, maxP, delta, eventBps, maxShock)
            newEventText = eventScript.headline.take(128)
        }

        // An outward or sub-tick move may produce an unchanged close. Never manufacture a reverse move.
        close = StockV2DebtRisk.naturalClose(open,delta,rng.nextDouble(),maxP)
        // 常规 K 线仅在收涨/收跌同侧生成自然影线，反向影线默认归零（彻底杜绝猜对方向仍被随机巨针误杀）；
        // 仅按档位以低概率触发显式「盘中双向插针洗盘」。
        val sameSideWick = (open * rng.nextDouble(0.0, max(0.15 * sigma, wickFactor * 0.65 * sigma))).roundToLong()
        val baseWashoutProb = when (spec?.tierRequired) {
            StockPlanTier.ULTRA -> 0.12
            StockPlanTier.PRO -> 0.08
            StockPlanTier.PLUS -> 0.05
            else -> 0.03
        }
        val hasWashout = rng.nextDouble() < baseWashoutProb
        val oppositeWick = if (hasWashout) {
            if (eventScript == null) {
                newEventText = "${spec?.name ?: rec.symbol} 突发盘中双向插针洗盘".take(128)
            }
            (open * rng.nextDouble(0.25 * sigma, max(0.35 * sigma, 0.80 * sigma))).roundToLong()
        } else {
            0L
        }
        val wUp = if (close >= open) sameSideWick else oppositeWick
        val wDown = if (close <= open) sameSideWick else oppositeWick
        high = (max(open, close) + wUp).coerceIn(minP, maxP)
        low = (min(open, close) - wDown).coerceIn(minP, maxP)
    }

    val bars = parseBarsCompact(rec.barsCompact).toMutableList()
    val effectiveLow = if (close > 0L) low.coerceAtLeast(1L) else 0L
    if (close == 0L) { drawQueue.clear(); newEventText = "收盘归零，标的已退市" }
    bars += StockV2Bar(nextPulseSeq, open, high, effectiveLow, close)
    val dayOpen = if (rec.dayKey != todayKey) open else rec.dayOpenMilli.coerceIn(minP, maxP)

    return MdtStorage.StockV2PulseSymbolUpdate(
        symbol = rec.symbol,
        openMilli = open,
        highMilli = high,
        lowMilli = effectiveLow,
        closeMilli = close,
        lastPriceMilli = close,
        prevPriceMilli = open,
        dayOpenMilli = dayOpen,
        dayKey = todayKey,
        barsCompact = encodeBarsCompact(bars),
        drawQueueCompact = encodeDrawQueueCompact(drawQueue),
        lastEventText = newEventText,
        listingGeneration = rec.listingGeneration,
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

private class ManualStockEventUnavailable : IllegalStateException()

private suspend fun executeSinglePulseLocked(
    roundMillisDelta: Long,
    forceEventSymbol: String? = null,
    expectedEventGeneration: Long? = null,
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
    if (forceEventSymbol != null && expectedEventGeneration != null &&
        snap.symbols.none { it.symbol == forceEventSymbol && it.listingGeneration == expectedEventGeneration && it.lastPriceMilli > 0L })
        throw ManualStockEventUnavailable()
    val nextSeq = snap.state.pulseSeq + 1L
    val thresholdMs = effectiveRoundMinutes.coerceAtLeast(1) * 60_000L
    val totalRoundMs = snap.state.activeRoundMillis + roundMillisDelta
    val shouldTriggerEvent = forceEventSymbol != null || totalRoundMs >= thresholdMs

    var chosenScript: StockV2EventScript? = null
    var chosenBps = 0
    if (shouldTriggerEvent) {
        val rng = ThreadLocalRandom.current()
        val available = snap.symbols.filter {
            it.symbol in eventsBySymbol && it.lastPriceMilli > 0L && parseDrawQueueCompact(it.drawQueueCompact).isEmpty()
        }.map { it.symbol }
        // Keep the original odds for every automatic event. Never transfer a delisted symbol's draw.
        val target = when (forceEventSymbol) {
            null -> eventsBySymbol.keys.elementAt(rng.nextInt(eventsBySymbol.size)).takeIf { it in available }
            "*" -> if (available.isEmpty()) null else available[rng.nextInt(available.size)]
            else -> available.firstOrNull { it.equals(forceEventSymbol, true) }
        }
        if (forceEventSymbol != null && target == null) throw ManualStockEventUnavailable()
        if (target != null) {
            val event = chooseEvent(eventsBySymbol.getValue(target), rng)
            chosenScript = event
            val lo = min(event.minBps,event.maxBps)
            val hi = max(event.minBps,event.maxBps)
            chosenBps = if (lo == hi) lo else rng.nextInt(lo,hi + 1)
        }
    }

    val generations = snap.symbols.associate { it.symbol to it.listingGeneration }
    val priorCrowd = if (crowdForSeq == nextSeq) stagedCrowd.filterKeys { crowdListingGeneration[it] == generations[it] } else emptyMap()
    val nextCrowd = snap.symbols.associate { rec ->
        val cap = crowdCeiling(rec.symbol)
        val target = StockV2Crowding.brake(
            snap.spotSharesBySymbol[rec.symbol] ?: 0L, rec.basePriceMilli,
            snap.grossLongBySymbol[rec.symbol] ?: 0L, snap.grossShortBySymbol[rec.symbol] ?: 0L,
            0L, cap, // 共用行情只按持仓拥挤；任一组的欠款都不改变另一组的股价。
        )
        rec.symbol to StockV2Crowding.smooth(priorCrowd[rec.symbol] ?: 0.0, target, cap)
    }
    val updates = snap.symbols.map { rec ->
        val isTarget = chosenScript != null && rec.symbol == chosenScript.symbol
        computeNextSymbolUpdate(
            rec = rec,
            nextPulseSeq = nextSeq,
            todayKey = todayKey,
            crowdBrake = (priorCrowd[rec.symbol] ?: 0.0).coerceIn(0.0, crowdCeiling(rec.symbol) / 10_000.0),
            eventScript = if (isTarget) chosenScript else null,
            eventBps = if (isTarget) chosenBps else 0,
        )
    }

    val appendedJson = chosenScript?.let { ev ->
        """[{"type":"EVENT","pulse":$nextSeq,"symbol":"${escapeJson(ev.symbol)}","text":"${escapeJson(ev.headline)}"}]"""
    }

    syncStockPoolPolicy()
    val commitRes = MdtStorage.commitStockV2Pulse(
        expectedPreviousPulse = snap.state.pulseSeq,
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

    val avgOnline = if (ctrOnlineSamples.get() > 0L) (ctrOnlineSum.get() / ctrOnlineSamples.get()).toInt().coerceAtLeast(0) else 0
    crowdListingGeneration = generations
    stagedCrowd = nextCrowd
    crowdForSeq = commitRes.pulseSeq + 1L
    snapshotPrevPulseDrivers(avgOnline, lastSignInDelta)
    resetCycleCounters()
    nextPulseJitterFactor = ThreadLocalRandom.current().nextDouble(0.82, 1.18)
    refreshMarketSnapshotLocked()
    openAccumulatedPulseMillis = 0L
    return PulseRunOutcome(
        pulseSeq = commitRes.pulseSeq,
        triggeredEvent = chosenScript,
        settlements = commitRes.settlements,
        payoutPoolMdc = commitRes.payoutPoolMdc,
    )
}

// ==================== 全服「仅播报大亏、永不播报盈利」反赌警醒播报 ====================
private val lastLossBroadcastAtMs = ConcurrentHashMap<String, Long>()

private fun maybeBroadcastBigLossOnGameThread(
    uid: String,
    playerName: String,
    symbol: String,
    kind: String,
    side: String,
    leverage: Int,
    status: String,
    realizedPnlMdc: Long,
) {
    if (!enableBigLossBroadcast) return
    if (realizedPnlMdc >= 0L) return // 绝对只播报亏损，永不播报盈利
    val loss = abs(realizedPnlMdc)
    val minMdc = bigLossBroadcastMinMdc.coerceAtLeast(50L)
    val isLiq = status.equals("LIQUIDATED", ignoreCase = true)
    val effectiveMin = if (isLiq) min(100L, minMdc) else minMdc
    if (loss < effectiveMin) return
    val nowMs = System.currentTimeMillis()
    val prev = lastLossBroadcastAtMs[uid] ?: 0L
    if (nowMs - prev < 45_000L) return
    lastLossBroadcastAtMs[uid] = nowMs

    val cleanName = MenuV4Theme.stripColorMarkup(playerName).ifBlank { "某玩家" }.take(24)
    val symName = resolveSymbolSpec(symbol)?.name ?: symbol
    val dirText = if (side.equals("SHORT", ignoreCase = true)) "做空" else "做多"
    val msg = if (isLiq) {
        "[#ff6b72]【赛普罗防上头警报】[] 玩家 [accent]$cleanName[] 在 [white]「$symName」[] 开 [#ffd37f]${leverage}x $dirText[] 遭遇插针强平爆仓，单笔亏损 [#ff6b72]-${formatMdc(loss)} MDC[]！[lightgray]（本服仅播报亏损以警醒众人，高倍杠杆易爆仓，切勿现实模仿）"
    } else if (kind == "LEVERAGE") {
        "[#ff6b72]【赛普罗风控播报】[] 玩家 [accent]$cleanName[] 在 [white]「$symName」[] ${leverage}x $dirText 单笔亏损 [#ff6b72]-${formatMdc(loss)} MDC[] 离场。[lightgray]（模拟盘风险极高且长期赔本概率高于盈利，请理性娱乐、切勿赌博）"
    } else {
        "[#ff6b72]【赛普罗风控播报】[] 玩家 [accent]$cleanName[] 在 [white]「$symName」[] 现货割肉单笔亏损 [#ff6b72]-${formatMdc(loss)} MDC[]。[lightgray]（本玩法仅供娱乐与风险警醒，切勿上头追损）"
    }
    Call.sendMessage(msg)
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
                val name = resolveSymbolSpec(notice.symbol)?.name ?: notice.symbol
                val dir = if (notice.side == "SHORT") "买跌" else "买涨"
                when (notice.status) {
                    "LIQUIDATED" -> {
                        pendingLiquidationAlerts[uid] = notice
                        val candleDetail = if (notice.candleOpenMilli > 0L || notice.candleHighMilli > 0L) {
                            val isShort = notice.side == "SHORT"
                            val extremePart = if (isShort) {
                                "盘中冲高至 ${formatPrice(notice.candleHighMilli)}"
                            } else {
                                "盘中下探至 ${formatPrice(notice.candleLowMilli)}"
                            }
                            val washoutHint = if ((!isShort && notice.candleCloseMilli > notice.candleOpenMilli) ||
                                (isShort && notice.candleCloseMilli < notice.candleOpenMilli)
                            ) "（双向插针洗盘）" else ""
                            "（本轮开 ${formatPrice(notice.candleOpenMilli)} / 收 ${formatPrice(notice.candleCloseMilli)}，$extremePart$washoutHint）"
                        } else ""
                        p.sendMessage(
                            "[scarlet]【模拟盘爆仓警示】[] 你的 [white]$name ${notice.leverage}x $dir[] 击穿强平线 [white]${formatPrice(notice.closePriceMilli)}[]$candleDetail，损失 [scarlet]${notice.marginMdc} MDC[]。打开 [gold]/stock[] 查看详情或使用后悔卡。"
                        )
                    }
                    "AUTO_TP" -> p.sendMessage(
                        "[green]【模拟盘自动止盈】[] $name ${notice.leverage}x $dir 已在 ${formatPrice(notice.closePriceMilli)} 平仓，净盈亏 +${notice.realizedPnlMdc} MDC，回款 ${notice.payoutMdc} MDC。"
                    )
                    "AUTO_SL" -> p.sendMessage(
                        "[yellow]【模拟盘自动止损】[] $name ${notice.leverage}x $dir 已在 ${formatPrice(notice.closePriceMilli)} 平仓，净盈亏 ${notice.realizedPnlMdc} MDC，回款 ${notice.payoutMdc} MDC。"
                    )
                    "DELISTED" -> p.sendMessage(
                        "[gray]【模拟盘退市结算】[] $name 已归零，${notice.leverage}x $dir 已结清，回款 ${notice.payoutMdc} MDC。"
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
        if (outcome.settlements.isNotEmpty()) {
            val onlineByUid = Groups.player.associateBy { PlayerData[it].id }
            outcome.settlements.forEach { notice ->
                if (notice.realizedPnlMdc < 0L) {
                    val pName = onlineByUid[notice.uid]?.plainName() ?: notice.uid
                    maybeBroadcastBigLossOnGameThread(
                        uid = notice.uid,
                        playerName = pName,
                        symbol = notice.symbol,
                        kind = "LEVERAGE",
                        side = notice.side,
                        leverage = notice.leverage,
                        status = notice.status,
                        realizedPnlMdc = notice.realizedPnlMdc,
                    )
                }
            }
            cachedBoards = null
        }
        if (outcome.settlements.any { it.status == "LIQUIDATED" }) {
            val liqCount = outcome.settlements.count { it.status == "LIQUIDATED" }
            logger.info("[StockMarket] 脉冲 #${outcome.pulseSeq} 触发强平 $liqCount 笔，普通池余额 ${outcome.payoutPoolMdc} MDC")
        }
        // 自动实时刷新正在看盘的在线主终端（不打断确认弹窗/二级模态框）
        activeMainSessions.values.toList().forEach { sess ->
            val p = sess.player
            if (!p.con.isConnected || sess.menu.isClosed) {
                activeMainSessions.remove(p.uuid())
                return@forEach
            }
            val hasUpperModal = MenuV4.activeSession(p, MenuV4Layer.MODAL)?.let { !it.isClosed } == true
            if (hasUpperModal) return@forEach
            val uid = PlayerData[p].id
            val liqNow = consumePendingLiquidationAlert(uid)
            if (liqNow != null) {
                launch(Dispatchers.game) {
                    val freshCtx = loadPlayerUiContext(p)
                    openLiquidationAlertModal(p, liqNow, freshCtx)
                    if (!sess.menu.isClosed) sess.menu.send()
                }
            } else if (sess.autoRefreshEnabled()) {
                launch(Dispatchers.game) {
                    if (!sess.menu.isClosed) runCatching { sess.menu.send() }
                }
            }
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
            canUpgradeCycleToMonth = false,
        )
    }
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowEpochSec = now.epochSecond

    val snap = withContext(Dispatchers.IO) {
        syncStockPoolPolicy()
        MdtStorage.observeStockV2PersonalRiskDay(uid, now)
        MdtStorage.loadPlayerStockV2Snapshot(uid, isNativeAdmin, levelCode, todayKey, nowEpochSec)
    }
    val priceMap = cachedMarketSnapshot.symbols.associate { it.symbol to it.lastPriceMilli }
    val (netWorth, holdingsVal, openMargin) = computeNetWorthBreakdown(snap, priceMap)
    val tier = resolveEffectiveTier(snap.account, nowEpochSec)
    val quotes = StockPlanTier.values().associateWith { computePlanPriceQuote(it, netWorth) }
    val remPlanSec = if (tier == StockPlanTier.FREE) 0L else ((snap.account.planExpiresAt?.epochSecond ?: 0L) - nowEpochSec).coerceAtLeast(0L)
    val canRenew = tier != StockPlanTier.FREE && snap.account.planCycle == "MONTH" && remPlanSec <= WEEK_SECONDS
    val canUpgradeToMonth = tier != StockPlanTier.FREE && snap.account.planCycle != "MONTH"
    val walletAvail = (snap.walletCurrentMdc - snap.walletFloorMdc).coerceAtLeast(0).toLong()

    return StockV2PlayerUiContext(
        authed = true,
        uid = uid,
        pool = resolveStockPool(player, uid),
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
        canUpgradeCycleToMonth = canUpgradeToMonth,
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
private suspend fun doTransferIn(
    player: Player, amount: Int,
    quoteGuard: ((MdtStorage.StockV2MarketSnapshot) -> String?)? = null,
): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(st))
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    val uid = PlayerData[player].id
    cooldownDenyMessage(uid)?.let { return StockV2ActionResult(false, it) }
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")
    val stAfter = withContext(Dispatchers.game) { currentMarketStatus() }
    if (stAfter != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(stAfter))
    if (amount <= 0) return StockV2ActionResult(false, "转入金额必须大于 0 MDC。")
    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        fun transfer() = MdtStorage.transferStockV2CashIn(
            uid = uid,
            amountMdc = amount,
            isNativeAdmin = isNativeAdmin,
            effectiveLevelCode = levelCode,
            transferQuotaCapForTier = { tierCode -> tierPolicyOf(tierCode).transferCap5h },
            nowEpochSec = nowSec,
            ip = ip,
        )
        if (quoteGuard == null) transfer() else marketMutex.withLock {
            // Recheck after any agreement dialog, immediately before the separate wallet action.
            val reason = quoteGuard(refreshMarketSnapshotLocked())
            if (reason == null) transfer() else MdtStorage.StockV2CashOpResult(false, reason)
        }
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
        MdtStorage.transferStockV2CashOut(
            uid = uid,
            amountMdc = amount,
            transferQuotaCapForTier = { tierCode -> tierPolicyOf(tierCode).transferCap5h },
            nowEpochSec = nowSec,
            ip = ip,
            bypassQuota = isExitOnly,
        )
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
    val uid = PlayerData[player].id
    cooldownDenyMessage(uid)?.let { return StockV2ActionResult(false, it) }
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")
    val stAfter = withContext(Dispatchers.game) { currentMarketStatus() }
    if (stAfter != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(stAfter))

    val targetTier = StockPlanTier.fromCode(tierCode)
    val targetCycle = StockPlanCycle.fromCode(cycleCode)
    if (targetTier == StockPlanTier.FREE || targetCycle == null) {
        return StockV2ActionResult(false, "无效的套餐档位或周期。")
    }

    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val membership = resolveStockMembership(player, uid) ?: return StockV2ActionResult(false, poolLookupFailure)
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
        val grantFreeRegret = targetCycle == StockPlanCycle.MONTH && targetTier.regretRates != null
        syncStockPoolPolicy()
        MdtStorage.purchaseStockV2Subscription(
            uid = uid,
            pool = membership.pool,
            poolMatchesRole = { membership.matchesStoredRole(it) },
            targetTier = targetTier.code,
            targetCycle = targetCycle.code,
            durationSeconds = targetCycle.durationSeconds,
            priceCalc = { nw -> computePlanPriceQuote(targetTier, nw).priceFor(targetCycle) },
            minNetWorthMdc = quote.minNetWorthMdc,
            isNativeAdmin = isNativeAdmin,
            effectiveLevelCode = levelCode,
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

private suspend fun doSpotBuy(player: Player, symbol: String, shares: Long, expectedGeneration: Long): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(st))
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    val uid = PlayerData[player].id
    cooldownDenyMessage(uid)?.let { return StockV2ActionResult(false, it) }
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")
    val stAfter = withContext(Dispatchers.game) { currentMarketStatus() }
    if (stAfter != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(stAfter))

    val spec = resolveSymbolSpec(symbol)
        ?: return StockV2ActionResult(false, "未找到标的 $symbol。")
    if (shares <= 0L) return StockV2ActionResult(false, "买入股数必须大于 0。")

    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val membership = resolveStockMembership(player, uid) ?: return StockV2ActionResult(false, poolLookupFailure)
    val res = withContext(Dispatchers.IO) {
        MdtStorage.executeStockV2SpotBuy(
            expectedGeneration = expectedGeneration,
            poolDebtAllowanceMdc = poolDebtAllowance(membership.pool),
            todayKey = todayKey,
            uid = uid,
            pool = membership.pool,
            poolMatchesRole = { membership.matchesStoredRole(it) },
            symbol = spec.symbol,
            shares = shares,
            maxHoldingShares = spec.maxHoldingShares,
            requiredTierOrder = spec.tierRequired.order,
            policyForTier = ::tierPolicyOf,
            nowEpochSec = nowSec,
            ip = ip,
        )
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doSpotSell(player: Player, symbol: String, shares: Long, expectedGeneration: Long): StockV2ActionResult {
    val st = currentMarketStatus()
    // 休市与管理停用态均允许按当前冻结价卖出已有 unlocked 持仓，绝不困住玩家退场
    val isExitOnly = st == MarketStatus.CLOSED_ADMIN
    val (okElig, msgElig) = checkAccountEligibility(player, allowExitBypassSeniority = isExitOnly)
    if (!okElig) return StockV2ActionResult(false, msgElig)

    val spec = resolveSymbolSpec(symbol)
        ?: return StockV2ActionResult(false, "未找到标的 $symbol。")
    if (shares <= 0L) return StockV2ActionResult(false, "卖出股数必须大于 0。")

    val uid = PlayerData[player].id
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        syncStockPoolPolicy()
        MdtStorage.executeStockV2SpotSell(
            expectedGeneration = expectedGeneration,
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
    if (res.ok) {
        cachedBoards = null
        refreshMarketSnapshot()
        if (res.realizedPnlMdc < 0L) {
            withContext(Dispatchers.game) {
                maybeBroadcastBigLossOnGameThread(
                    uid = uid,
                    playerName = player.plainName(),
                    symbol = spec.symbol,
                    kind = "SPOT_LOG",
                    side = "SELL",
                    leverage = 1,
                    status = "CLOSED",
                    realizedPnlMdc = res.realizedPnlMdc,
                )
            }
        }
    }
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
    quotedSurchargeBps: Int,
    expectedGeneration: Long,
): StockV2ActionResult {
    val st = currentMarketStatus()
    if (st != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(st))
    val (okElig, msgElig) = checkAccountEligibility(player)
    if (!okElig) return StockV2ActionResult(false, msgElig)
    if (activeSurchargeBps() != quotedSurchargeBps) return StockV2ActionResult(false, "新仓税率已调整，请重新确认开仓。")
    val uid = PlayerData[player].id
    cooldownDenyMessage(uid)?.let { return StockV2ActionResult(false, it) }
    if (!ensureStockRiskAgreement(player)) return StockV2ActionResult(false, "需先同意 18+ 扩展玩法授权协议（/agreement）。")
    val stAfter = withContext(Dispatchers.game) { currentMarketStatus() }
    if (stAfter != MarketStatus.OPEN) return StockV2ActionResult(false, marketStatusDeniedMessage(stAfter))

    val spec = resolveSymbolSpec(symbol)
        ?: return StockV2ActionResult(false, "未找到标的 $symbol。")
    val normSide = when (side.trim().uppercase(Locale.ROOT)) {
        "LONG", "BUY", "UP" -> "LONG"
        "SHORT", "SELL", "DOWN" -> "SHORT"
        else -> return StockV2ActionResult(false, "无效的方向（仅支持买涨/买跌）。")
    }
    if (leverage < 2) return StockV2ActionResult(false, "倍率至少为 2x。")
    if (marginMdc < MIN_LEVERAGE_MARGIN_MDC) return StockV2ActionResult(false, "单笔保证金至少为 $MIN_LEVERAGE_MARGIN_MDC MDC。")

    val isNativeAdmin = player.admin
    val levelCode = playerEffectiveLevelCode(player)
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val membership = resolveStockMembership(player, uid) ?: return StockV2ActionResult(false, poolLookupFailure)
    val res = withContext(Dispatchers.IO) {
        MdtStorage.openStockV2LeveragePosition(
            expectedGeneration = expectedGeneration,
            poolDebtAllowanceMdc = poolDebtAllowance(membership.pool),
            uid = uid,
            pool = membership.pool,
            poolMatchesRole = { membership.matchesStoredRole(it) },
            symbol = spec.symbol,
            side = normSide,
            leverage = leverage,
            marginMdc = marginMdc,
            todayKey = todayKey,
            profitSurchargeBps = quotedSurchargeBps,
            debtPolicy = currentDebtPolicy(),
            cushion = leverageCushion(leverage),
            takeProfitPct = tpPct.coerceIn(0, 500),
            stopLossPct = slPct.coerceIn(0, 95),
            maxPulses = leverageMaxPulses(leverage),
            requiredTierOrder = spec.tierRequired.order,
            singlePerSymbol = true,
            policyForTier = ::tierPolicyOf,
            nowEpochSec = nowSec,
            ip = ip,
        )
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doCloseLeverage(player: Player, positionId: Int): StockV2ActionResult {
    val st = currentMarketStatus()
    // 休市与管理停用态均允许按当前冻结价手动平仓（休市仍遵守 1 脉冲防秒平，管理停用退场态可跳过）
    val isExitOnly = st == MarketStatus.CLOSED_ADMIN
    val (okElig, msgElig) = checkAccountEligibility(player, allowExitBypassSeniority = isExitOnly)
    if (!okElig) return StockV2ActionResult(false, msgElig)

    val uid = PlayerData[player].id
    val ip = playerIp(player)
    val now = Instant.now()
    val todayKey = MdtStorage.shanghaiDateString(now)
    val nowSec = now.epochSecond

    val res = withContext(Dispatchers.IO) {
        syncStockPoolPolicy()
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
        if (res.realizedPnlMdc < 0L) {
            withContext(Dispatchers.game) {
                maybeBroadcastBigLossOnGameThread(
                    uid = uid,
                    playerName = player.plainName(),
                    symbol = res.symbol,
                    kind = "LEVERAGE",
                    side = res.side.ifBlank { "LONG" },
                    leverage = res.leverage.coerceAtLeast(1),
                    status = "CLOSED",
                    realizedPnlMdc = res.realizedPnlMdc,
                )
            }
        }
    }
    return StockV2ActionResult(res.ok, res.message)
}

private suspend fun doApplyRegretCard(
    player: Player,
    positionId: Int,
    expectedCardPriceMdc: Long? = null,
): StockV2ActionResult {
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
        syncStockPoolPolicy()
        MdtStorage.applyStockV2RegretCard(
            uid = uid,
            positionId = positionId,
            usePaidCard = usePaid,
            policyForTier = ::tierPolicyOf,
            windowSeconds = regretWindowSeconds.coerceAtLeast(60L),
            refundCalc = { tierCode, eligLoss, orderLoss -> calcRegretRefund(StockPlanTier.fromCode(tierCode), eligLoss, orderLoss) },
            paidPriceCalc = { tierCode, nw, orderLoss -> calcPaidRegretCardPrice(StockPlanTier.fromCode(tierCode), nw, orderLoss) },
            isNativeAdmin = isNativeAdmin,
            effectiveLevelCode = levelCode,
            refillRatioPct = poolRefillRatioPct.coerceIn(0, 100),
            poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
            todayKey = todayKey,
            nowEpochSec = nowSec,
            ip = ip,
            allowanceForPool = ::poolDebtAllowance,
            expectedCardPriceMdc = if (usePaid) expectedCardPriceMdc else null,
            paidLimitForCycle = { tierCode, cycleCode -> StockPlanTier.fromCode(tierCode).effectivePaidRegretLimit(cycleCode) },
        )
    }
    if (res.ok) {
        if (res.walletDelta != 0) {
            with(trustPoint) { onStockMdcSettled(uid, res.walletDelta, res.walletAfter, "Stock:regretBuy") }
        }
        refreshMarketSnapshot()
    }
    return StockV2ActionResult(res.ok, res.message, highlightRefund = if (res.ok) res.refundMdc else 0L)
}

// ==================== 核心 4 级手绘调试动作 ====================
private suspend fun doAdminDrawAppend(player: Player?, symbol: String, tokenRaw: String, expectedGeneration: Long? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    val parsed = parseSingleDrawToken(tokenRaw) ?: return StockV2ActionResult(false, "无效手绘项：$tokenRaw")

    val sizeAfter = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val snap = MdtStorage.loadStockV2MarketSnapshot()
            val cur = snap.symbols.firstOrNull { it.symbol == sym } ?: return@withLock -1
            val list = parseDrawQueueCompact(cur.drawQueueCompact).toMutableList()
            if (expectedGeneration != null && cur.listingGeneration != expectedGeneration) return@withLock -5
            if (cur.lastPriceMilli == 0L) return@withLock -3
            if (list.any { it.isAbs && it.value == 0L }) return@withLock -4
            if (list.size >= MAX_DRAW_QUEUE) return@withLock -2
            list += parsed
            if (!MdtStorage.updateStockV2DrawQueue(sym, encodeDrawQueueCompact(list), expectedGeneration ?: cur.listingGeneration)) return@withLock -3
            refreshMarketSnapshotLocked()
            list.size
        }
    }
    return when (sizeAfter) {
        -1 -> StockV2ActionResult(false, "未找到标的：$sym")
        -5 -> StockV2ActionResult(false, "$sym 已重新上市，旧操盘页面失效；请刷新后重试。")
        -3 -> StockV2ActionResult(false, "$sym 正处于退市冷却或代际已变，未预设行情。")
        -4 -> StockV2ActionResult(false, "$sym 队列已包含归零退市，不能在其后追加行情。")
        -2 -> StockV2ActionResult(false, "$sym 手绘队列已满（最多 $MAX_DRAW_QUEUE 根）。")
        else -> {
            logger.info("[StockMarket] 手绘追加 by=${player?.name ?: "CONSOLE"} sym=$sym token=${parsed.raw} len=$sizeAfter")
            StockV2ActionResult(true, "已为 $sym 追加 ${parsed.displayLabel()}（当前待走 $sizeAfter 根）。")
        }
    }
}

private suspend fun doAdminDrawSet(player: Player?, symbol: String, sequenceRaw: String, expectedGeneration: Long? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    if (resolveSymbolSpec(sym) == null) return StockV2ActionResult(false, "未知标的：$sym")
    val tokens = sequenceRaw.split(',', ';', ' ').filter { it.isNotBlank() }.map { raw ->
        parseSingleDrawToken(raw.trim()) ?: return StockV2ActionResult(false, "无效手绘项：$raw（未更改队列）。")
    }
    if (tokens.dropLast(1).any { it.isAbs && it.value == 0L }) return StockV2ActionResult(false, "归零退市必须是最后一根行情。")
    if (tokens.isEmpty()) return StockV2ActionResult(false, "未解析到有效序列，示例：+5,+12,-15 或 @700,@820")
    if (tokens.size > MAX_DRAW_QUEUE) return StockV2ActionResult(false, "最多 $MAX_DRAW_QUEUE 根，未更改队列。")
    val kept = tokens
    val saved = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val ok = MdtStorage.updateStockV2DrawQueue(sym, encodeDrawQueueCompact(kept), expectedGeneration)
            refreshMarketSnapshotLocked()
            ok
        }
    }
    if (!saved) return StockV2ActionResult(false, "$sym 正处于退市冷却或代际已变，未预设行情。")
    logger.info("[StockMarket] 手绘覆盖 by=${player?.name ?: "CONSOLE"} sym=$sym len=${kept.size} raw=${encodeDrawQueueCompact(kept)}")
    return StockV2ActionResult(true, "已设置 $sym 手绘队列（${kept.size} 根）：${kept.joinToString(" ") { it.displayLabel() }}")
}

private suspend fun doAdminDrawPopLast(player: Player?, symbol: String, expectedGeneration: Long? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    if (resolveSymbolSpec(sym) == null) return StockV2ActionResult(false, "未知标的：$sym")
    val removed = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val snap = MdtStorage.loadStockV2MarketSnapshot()
            val cur = snap.symbols.firstOrNull { it.symbol == sym } ?: return@withLock null
            val list = parseDrawQueueCompact(cur.drawQueueCompact).toMutableList()
            if (list.isEmpty()) return@withLock null
            val last = list.removeAt(list.lastIndex)
            if (!MdtStorage.updateStockV2DrawQueue(sym, encodeDrawQueueCompact(list), expectedGeneration ?: cur.listingGeneration)) return@withLock null
            refreshMarketSnapshotLocked()
            last
        }
    } ?: return StockV2ActionResult(false, "$sym 队列为空或上市代际已变；请刷新后重试。")
    return StockV2ActionResult(true, "已撤销 $sym 末根 ${removed.displayLabel()}。")
}

private suspend fun doAdminDrawClear(player: Player?, symbol: String? = null, expectedGeneration: Long? = null, expectedAllGenerations: Map<String, Long>? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    return if (symbol.isNullOrBlank()) {
        val saved = withContext(Dispatchers.IO) {
            marketMutex.withLock {
                val ok = MdtStorage.clearAllStockV2DrawQueues(expectedAllGenerations)
                refreshMarketSnapshotLocked()
                ok
            }
        }
        if (!saved) return StockV2ActionResult(false, "有标的已换代，未清除任何队列；请刷新后重试。")
        logger.info("[StockMarket] 清空全部手绘队列 by=${player?.name ?: "CONSOLE"}")
        StockV2ActionResult(true, "已清空全部标的的手绘队列。")
    } else {
        val sym = symbol.trim().uppercase(Locale.ROOT)
        if (resolveSymbolSpec(sym) == null) return StockV2ActionResult(false, "未知标的：$sym")
        val saved = withContext(Dispatchers.IO) {
            marketMutex.withLock {
                val ok = MdtStorage.updateStockV2DrawQueue(sym, "", expectedGeneration)
                refreshMarketSnapshotLocked()
                ok
            }
        }
        if (!saved) return StockV2ActionResult(false, "$sym 上市代际已变，未清除队列；请刷新后重试。")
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

private suspend fun doAdminTriggerEvent(player: Player?, symbol: String? = null, expectedGeneration: Long? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    if (sym != null && resolveSymbolSpec(sym) == null) return StockV2ActionResult(false, "未知标的：$sym")
    val outcome = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            try {
                executeSinglePulseLocked(roundMillisDelta = 0L, forceEventSymbol = sym ?: "*", expectedEventGeneration = expectedGeneration)
            } catch (_: ManualStockEventUnavailable) { null }
        }
    } ?: return StockV2ActionResult(false,"标的已退市、有待执行的手绘或无可用事件，未推进行情")
    dispatchPulseNotifications(outcome)
    val headline = outcome.triggeredEvent?.headline ?: return StockV2ActionResult(false, "没有可用的在市标的事件；未触发事件")
    logger.info("[StockMarket] 手动触发事件 by=${player?.name ?: "CONSOLE"} pulse=${outcome.pulseSeq} text=$headline")
    return StockV2ActionResult(true, "已推进脉冲 #${outcome.pulseSeq} 并触发事件：$headline")
}

private suspend fun doAdminDelist(player: Player?, symbol: String, expectedGeneration: Long? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    var errorMsg: String? = null
    var symName = sym
    val outcome = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val now = Instant.now()
            val todayKey = MdtStorage.shanghaiDateString(now)
            val nowEpochSec = now.epochSecond
            val snap = MdtStorage.loadStockV2MarketSnapshot()
            val rec = snap.symbols.firstOrNull { it.symbol == sym }
            if (rec == null) {
                errorMsg = "未知标的：$sym"
                return@withLock null
            }
            symName = rec.name
            if (expectedGeneration != null && rec.listingGeneration != expectedGeneration) {
                errorMsg = "$sym 上市代际已变，旧页面失效；请刷新后重试。"
                return@withLock null
            }
            if (rec.lastPriceMilli == 0L) {
                errorMsg = "$sym 当前已处于退市状态。"
                return@withLock null
            }
            val nextSeq = snap.state.pulseSeq + 1L
            val base = rec.basePriceMilli.coerceAtLeast(MIN_PRICE_MILLI)
            val (_, maxP) = StockV2DebtRisk.priceBounds(base)
            val upper = maxOf(rec.lastPriceMilli, maxP)
            val open = rec.lastPriceMilli.coerceIn(1L, upper)
            val dayOpen = if (rec.dayKey != todayKey) open else rec.dayOpenMilli.coerceIn(0L, upper)
            val bars = parseBarsCompact(rec.barsCompact).toMutableList()
            bars += StockV2Bar(nextSeq, open, open, 0L, 0L)
            val update = MdtStorage.StockV2PulseSymbolUpdate(
                symbol = sym,
                openMilli = open,
                highMilli = open,
                lowMilli = 0L,
                closeMilli = 0L,
                lastPriceMilli = 0L,
                prevPriceMilli = open,
                dayOpenMilli = dayOpen,
                dayKey = todayKey,
                barsCompact = encodeBarsCompact(bars),
                drawQueueCompact = "",
                lastEventText = "收盘归零，标的已退市",
                listingGeneration = rec.listingGeneration,
            )
            val eventText = "管理员已将 $symName ($sym) 直接归零退市"
            val appendedJson = """[{"type":"EVENT","pulse":$nextSeq,"symbol":"${escapeJson(sym)}","text":"${escapeJson(eventText)}"}]"""
            syncStockPoolPolicy()
            val commitRes = MdtStorage.commitStockV2Pulse(
                expectedPreviousPulse = snap.state.pulseSeq,
                symbolUpdates = listOf(update),
                activeRoundMillisDelta = 0L,
                resetRoundMillis = false,
                appendedEventsJson = appendedJson,
                taxCalc = ::calcLeverageProfitTax,
                refillRatioPct = poolRefillRatioPct.coerceIn(0, 100),
                poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
                todayKey = todayKey,
                nowEpochSec = nowEpochSec,
                noteBuilder = ::buildPulseSettlementNote,
            )
            refreshMarketSnapshotLocked()
            PulseRunOutcome(
                pulseSeq = commitRes.pulseSeq,
                triggeredEvent = null,
                settlements = commitRes.settlements,
                payoutPoolMdc = commitRes.payoutPoolMdc,
            )
        }
    }
    if (outcome == null) return StockV2ActionResult(false, errorMsg ?: "退市操作失败。")
    dispatchPulseNotifications(outcome)
    logger.info("[StockMarket] 手动退市 by=${player?.name ?: "CONSOLE"} sym=$sym pulse=${outcome.pulseSeq} settlements=${outcome.settlements.size}")
    return StockV2ActionResult(true, "已将 $symName ($sym) 立即归零退市（脉冲 #${outcome.pulseSeq}，杠杆结算 ${outcome.settlements.size} 笔，现货已作废）。")
}

private suspend fun doAdminRelist(player: Player?, symbol: String, expectedGeneration: Long? = null): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val sym = symbol.trim().uppercase(Locale.ROOT)
    val (res, symName) = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val snap = MdtStorage.loadStockV2MarketSnapshot()
            val existing = snap.symbols.firstOrNull { it.symbol == sym }
            val r = MdtStorage.forceRelistStockV2Symbol(sym, expectedGeneration)
            if (r.ok) refreshMarketSnapshotLocked()
            r to (existing?.name ?: sym)
        }
    }
    if (!res.ok) return StockV2ActionResult(false, res.message)
    logger.info("[StockMarket] 手动上市 by=${player?.name ?: "CONSOLE"} sym=$sym gen=${res.listingGeneration} base=${res.newBaseMilli}")
    return StockV2ActionResult(true, "已将 $symName ($sym) 立即重新上市（第 ${res.listingGeneration} 期，发行价 ${formatPrice(res.newBaseMilli)}）。")
}

private suspend fun doAdminAddSymbol(
    player: Player?,
    symbolRaw: String,
    nameRaw: String,
    basePriceRaw: String,
    tierRaw: String = "FREE",
): StockV2ActionResult {
    if (!isCoreStockAdmin(player)) return StockV2ActionResult(false, "权限受限：仅限核心 4 级管理员或控制台。")
    val basePriceMilli = parseBasePriceMilli(basePriceRaw)
        ?: return StockV2ActionResult(false, "发行价无效：$basePriceRaw（需为 1.00 ~ 10000.00 之间的正数 MDC，如 50 或 88.5）。")
    val res = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            val r = MdtStorage.createStockV2Symbol(
                symbol = symbolRaw,
                name = nameRaw,
                basePriceMilli = basePriceMilli,
                tierRequired = tierRaw,
            )
            if (r.ok) refreshMarketSnapshotLocked()
            r
        }
    }
    if (!res.ok) return StockV2ActionResult(false, res.message)
    val tier = StockPlanTier.fromCode(res.tierRequired)
    logger.info("[StockMarket] 新增标的 by=${player?.name ?: "CONSOLE"} sym=${res.symbol} name=${res.name} base=${res.basePriceMilli} tier=${tier.code}")
    return StockV2ActionResult(
        true,
        "已新增并上市 ${res.name} (${res.symbol})，发行价 ${formatPrice(res.basePriceMilli)}，准入档位 ${tier.label}。",
    )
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
            val wantOn = when (mode) {
                "off" -> false
                "on" -> true
                else -> !alertSubscribedUids.contains(uid)
            }
            if (wantOn) {
                if (!PlayerData[p].authed || !MdtStorage.isPersistentAccountUid(uid)) {
                    returnReply("[yellow]游客模式不可订阅快讯私发，请先使用 /login 登录正式账号。".with())
                }
                launch(Dispatchers.IO) {
                    val accepted = with(riskAgreement) { hasAcceptedRiskAgreement(uid) }
                    withContext(Dispatchers.game) {
                        if (!accepted) {
                            p.sendMessage("[yellow]订阅模拟盘快讯私发需先同意 18+ 扩展玩法授权协议（/agreement）。")
                        } else {
                            alertSubscribedUids.add(uid)
                            p.sendMessage("[green]已开启模拟盘快讯私发（仅私发给你，不刷公屏）。")
                        }
                    }
                }
                return@body
            } else {
                alertSubscribedUids.remove(uid)
                reply("[yellow]已关闭模拟盘快讯私发。".with())
                return@body
            }
        }
        launch(Dispatchers.game) { openStockMarketMenu(p) }
    }
}

command("stockadmin", "社区模拟盘管理：状态/步进/手绘/事件/新增股票/上市退市/设置水位/回水比例/历史补差") {
    aliases = listOf("股市管理", "股票管理")
    usage = "<status|risk|pauseopen|resumeopen|poolset <普通|管理> <余额>|poolratio [普通|管理] <0..100>|comp <scan|preview|apply|show|undo-preview|undo> ...|step [1..5]|draw <代码> <序列|clear>|draw clearall|event [代码]|add <代码> <名称> <发行价> [档位]|delist <代码>|relist <代码>>"
    requirePermission("wayzer.admin.stockMarket")
    body {
        val sub = arg.getOrNull(0)?.lowercase(Locale.ROOT) ?: "status"
        if (sub != "status" && !isCoreStockAdmin(player)) {
            returnReply("[red]权限受限：模拟盘写操作仅限核心 4 级管理员或控制台（4- 常务管理与 3++ 协管不可控盘）。".with())
        }
        when (sub) {
            "status" -> {
                launch(Dispatchers.game) {
                    val personalStatus = runCatching {
                        withContext(Dispatchers.IO) {
                            syncStockPoolPolicy()
                            MdtStorage.stockV2PersonalRiskStatus()
                        }
                    }.getOrElse { "个人风险生效值与暂停状态暂时无法核对，请稍后刷新" }
                    val snap = cachedMarketSnapshot
                    val st = currentMarketStatus()
                    val nextSec = secondsUntilNextPulse()
                    val nextText = if (nextSec < 0L) "暂停" else formatDurationShort(nextSec)
                    val pools = MdtStorage.StockPool.values().joinToString("\n") { pool ->
                        val state = snap.poolState(pool)
                        "[cyan]${describeStockPool(snap, pool)} [white]新增准入线 -${poolDebtAllowance(pool)} MDC · 累计日补 ${state.totalDailyInjectedMdc} · 回收 ${state.totalRecycledMdc} · 销毁 ${state.totalBurnedMdc}"
                    }
                    val activeQueues = snap.symbols.mapNotNull { rec ->
                        val q = parseDrawQueueCompact(rec.drawQueueCompact)
                        if (q.isEmpty()) null else "${rec.symbol}(${q.size}):${q.take(3).joinToString(",") { it.displayLabel() }}"
                    }
                    val queueSummary = if (activeQueues.isEmpty()) "无" else activeQueues.joinToString(" | ")
                    reply(
                        ("[cyan]状态=[white]${st.code} [cyan]脉冲=[white]#${snap.state.pulseSeq} [cyan]下次=[white]$nextText " +
                            "\n[cyan]$personalStatus" +
                            "\n$pools\n[cyan]活跃倍率单=[white]${snap.openLeverageCount} " +
                            "[cyan]本局=[white]${effectiveRoundProgressMillis() / 60_000L}/${effectiveRoundMinutes}m " +
                            "[cyan]手绘队列=[yellow]$queueSummary").with()
                    )
                }
            }
            "risk" -> {
                launch(Dispatchers.game) {
                    val lines = withContext(Dispatchers.IO) {
                        syncStockPoolPolicy()
                        MdtStorage.StockPool.values().map { pool ->
                            pool.label + "：" + MdtStorage.stockV2RiskStatus(pool, poolDebtAllowance(pool))
                        } + MdtStorage.stockV2PersonalRiskStatus()
                    }
                    reply(lines.joinToString("\n").with())
                }
            }
            "pauseopen", "resumeopen" -> {
                if (arg.size != 1) returnReply("[red]用法：/stockadmin <pauseopen|resumeopen>".with())
                launch(Dispatchers.game) {
                    if (!isCoreStockAdmin(player)) {
                        reply("[red]权限已变化，未修改暂停状态。".with())
                        return@launch
                    }
                    val actor = player?.let { PlayerData[it].id } ?: "console"
                    val paused = sub == "pauseopen"
                    val saved = runCatching { withContext(Dispatchers.IO) { MdtStorage.setStockV2OpeningPaused(actor, paused) } }
                    if (saved.isFailure) {
                        reply("[red]暂停状态修改失败，请核对后再试。".with())
                        return@launch
                    }
                    val refreshed = runCatching { refreshMarketSnapshot() }.isSuccess
                    val savedMessage = if (paused) "[yellow]已暂停全服新增仓位，正常退出不受影响。" else "[green]已恢复新增仓位；其他风险守卫仍有效。"
                    reply((savedMessage + if (refreshed) "" else "[yellow] 状态已保存，显示待刷新；无需重复操作。").with())
                }
            }
            "poolset" -> {
                val pool = arg.getOrNull(1)?.let { MdtStorage.StockPool.fromCommand(it) }
                val target = arg.getOrNull(2)?.toLongOrNull()
                val limit = MdtStorage.STOCK_POOL_MANUAL_LIMIT
                if (arg.size != 3 || pool == null || target == null || target !in -limit..limit)
                    returnReply("[red]用法：/stockadmin poolset <普通|管理> <目标余额>（-1000000000..1000000000 MDC；直接设置，不是增减量）。".with())
                launch(Dispatchers.game) {
                    if (!isCoreStockAdmin(player)) {
                        reply("[red]权限已变化，未修改水池。".with())
                        return@launch
                    }
                    val actor = player?.let { PlayerData[it].id } ?: "console"
                    val result = runCatching {
                        withContext(Dispatchers.IO) {
                            syncStockPoolPolicy()
                            MdtStorage.setStockPoolBalance(actor, target, dailyPoolFloorMdc.coerceAtLeast(0L), pool = pool)
                        }
                    }
                    result.onSuccess { prev ->
                        reply("[green]${pool.label}余额：$prev → $target MDC；另一池未改动。".with())
                        refreshMarketSnapshot()
                    }.onFailure {
                        logger.warning("[StockMarket] poolset failed for ${pool.key}: ${it.javaClass.simpleName}")
                        reply("[red]设置水位失败；请通过 status 和审计记录核对后再试。".with())
                    }
                }
            }
            "poolratio" -> {
                val pool = when (arg.size) {
                    2 -> MdtStorage.StockPool.NORMAL
                    3 -> MdtStorage.StockPool.fromCommand(arg[1])
                    else -> null
                }
                val pct = arg.lastOrNull()?.toIntOrNull()
                if (pool == null || pct == null || pct !in 0..100) {
                    returnReply("[red]用法：/stockadmin poolratio [普通|管理] <0..100>；省略分组仅改普通池，负池先按 100% 还债。".with())
                }
                launch(Dispatchers.game) {
                    if (!isCoreStockAdmin(player)) {
                        reply("[red]权限已变化，未修改水池。".with())
                        return@launch
                    }
                    val actor = player?.let { PlayerData[it].id } ?: "console"
                    val outcome = runCatching {
                        withContext(Dispatchers.IO) {
                            syncStockPoolPolicy()
                            MdtStorage.setStockPoolRefillOverride(actor, pct, pool = pool)
                        }
                    }
                    if (outcome.isSuccess) {
                        val old = outcome.getOrNull() ?: poolRefillRatioPct.coerceIn(0, 100)
                        reply("[green]${pool.label}正常回水 $old% → $pct%，负池部分仍为 100%。".with())
                        refreshMarketSnapshot()
                    } else {
                        reply("[red]回水比例更新失败；请检查服务器日志与数据库状态。".with())
                        logger.warning("[StockMarket] poolratio update failed: ${outcome.exceptionOrNull()?.javaClass?.simpleName}")
                    }
                }
            }
            "comp" -> {
                val params = arg.drop(1)
                launch(Dispatchers.game) {
                    if (!isCoreStockAdmin(player)) return@launch
                    val actor = player?.let { PlayerData[it].id } ?: "console"
                    val result = runCatching {
                        withContext(Dispatchers.IO) {
                            syncStockPoolPolicy()
                            StockV2Restitution.command(
                                args = params,
                                actor = actor,
                                poolFloorMdc = dailyPoolFloorMdc.coerceAtLeast(0L),
                                todayKey = MdtStorage.shanghaiDateString(Instant.now()),
                            )
                        }
                    }
                    result.onFailure { logger.warning("[StockMarket] compensation request failed: ${it.javaClass.simpleName}") }
                    reply((result.getOrNull() ?: "[red]补差请求失败；请按原订单编号核对后再操作。").with())
                    if (result.isSuccess && params.firstOrNull() in setOf("apply", "undo")) refreshMarketSnapshot()
                }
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
            "add", "new", "create" -> {
                val sym = arg.getOrNull(1)?.trim()
                val name = arg.getOrNull(2)?.trim()
                val priceRaw = arg.getOrNull(3)?.trim()
                val tierRaw = arg.getOrNull(4)?.trim() ?: "FREE"
                if (sym.isNullOrEmpty() || name.isNullOrEmpty() || priceRaw.isNullOrEmpty()) {
                    returnReply("[red]用法：/stockadmin add <代码> <名称> <发行价MDC> [FREE|GO|PLUS|PRO|ULTRA]（示例：/stockadmin add SILC 硅晶科技 85 PLUS）".with())
                }
                launch(Dispatchers.game) {
                    val res = doAdminAddSymbol(player, sym, name, priceRaw, tierRaw)
                    reply((if (res.ok) "[green]${res.message}" else "[red]${res.message}").with())
                }
            }
            "delist" -> {
                val sym = arg.getOrNull(1)?.trim()
                if (sym.isNullOrEmpty()) {
                    returnReply("[red]用法：/stockadmin delist <股票代码>".with())
                }
                launch(Dispatchers.game) {
                    val res = doAdminDelist(player, sym)
                    reply((if (res.ok) "[green]${res.message}" else "[red]${res.message}").with())
                }
            }
            "relist", "list" -> {
                val sym = arg.getOrNull(1)?.trim()
                if (sym.isNullOrEmpty()) {
                    returnReply("[red]用法：/stockadmin relist <股票代码>".with())
                }
                launch(Dispatchers.game) {
                    val res = doAdminRelist(player, sym)
                    reply((if (res.ok) "[green]${res.message}" else "[red]${res.message}").with())
                }
            }
            else -> reply("[red]用法：/stockadmin <status|risk|pauseopen|resumeopen|poolset|poolratio|comp|step|draw|event|add|delist|relist>".with())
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

listen<EventType.PlayerLeave> {
    closePlayerStockMenus(it.player.uuid())
}

listen<EventType.ResetEvent> {
    roundGeneration++
    inRoundActiveMillis = 0L
    lastPulseCheckMillis = System.currentTimeMillis()
    closeAllStockMenus()
}

// ==================== 首次进入双向杠杆教程持久化 ====================
private val leverageTutorialSeen: MutableSet<String> = ConcurrentHashMap.newKeySet()
private val leverageTutorialFileLock = Any()

private fun leverageTutorialFile(): File = File("config/scripts/data/stock-v2-tutorial-seen.txt")

private fun loadLeverageTutorialSeen() {
    runCatching {
        val f = leverageTutorialFile()
        if (!f.isFile) return
        f.readLines(Charsets.UTF_8).forEach { line ->
            val k = line.trim()
            if (k.isNotEmpty()) leverageTutorialSeen.add(k)
        }
    }
}

private fun tutorialKeyFor(player: Player, ctx: StockV2PlayerUiContext): String =
    if (ctx.authed && ctx.uid.isNotBlank()) "uid:${ctx.uid}" else "uuid:${player.uuid()}"

private fun hasSeenLeverageTutorial(player: Player, ctx: StockV2PlayerUiContext): Boolean =
    leverageTutorialSeen.contains(tutorialKeyFor(player, ctx))

private fun markLeverageTutorialSeen(player: Player, ctx: StockV2PlayerUiContext) {
    val key = tutorialKeyFor(player, ctx)
    if (!leverageTutorialSeen.add(key)) return
    launch(Dispatchers.IO) {
        runCatching {
            synchronized(leverageTutorialFileLock) {
                val f = leverageTutorialFile()
                f.parentFile?.mkdirs()
                f.appendText("$key\n", Charsets.UTF_8)
            }
        }
    }
}

// ==================== 玩家自愿「2 小时防上头冷静锁」持久化 ====================
private val cooldownUntilByUid = ConcurrentHashMap<String, Long>()
private val cooldownFileLock = Any()

private fun cooldownFile(): File = File("config/scripts/data/stock-v2-cooldown.txt")

private fun loadCooldownLocks() {
    runCatching {
        val f = cooldownFile()
        if (!f.isFile) return
        val nowSec = Instant.now().epochSecond
        f.readLines(Charsets.UTF_8).forEach { line ->
            val parts = line.trim().split('=')
            if (parts.size == 2) {
                val u = parts[0].trim()
                val exp = parts[1].trim().toLongOrNull() ?: 0L
                if (u.isNotEmpty() && exp > nowSec) cooldownUntilByUid[u] = exp
            }
        }
    }
}

private fun saveCooldownLocksAsync() {
    val snapshot = cooldownUntilByUid.entries.toList()
    launch(Dispatchers.IO) {
        runCatching {
            val nowSec = Instant.now().epochSecond
            synchronized(cooldownFileLock) {
                val f = cooldownFile()
                f.parentFile?.mkdirs()
                val body = snapshot.filter { it.value > nowSec }.joinToString("\n") { "${it.key}=${it.value}" }
                f.writeText(if (body.isEmpty()) "" else "$body\n", Charsets.UTF_8)
            }
        }
    }
}

private fun cooldownRemainingSeconds(uid: String, nowSec: Long = Instant.now().epochSecond): Long {
    if (uid.isBlank()) return 0L
    val exp = cooldownUntilByUid[uid] ?: return 0L
    val rem = exp - nowSec
    if (rem <= 0L) {
        cooldownUntilByUid.remove(uid)
        return 0L
    }
    return rem
}

private fun activateCalmCooldownLock(uid: String, durationSeconds: Long = 7_200L): Long {
    if (uid.isBlank()) return 0L
    val exp = Instant.now().epochSecond + durationSeconds.coerceAtLeast(300L)
    cooldownUntilByUid[uid] = exp
    saveCooldownLocksAsync()
    return durationSeconds
}

private fun cooldownDenyMessage(uid: String): String? {
    val rem = cooldownRemainingSeconds(uid)
    if (rem <= 0L) return null
    return "你已开启「防上头冷静锁」（剩余 ${formatDurationShort(rem)}），期间禁止转入、买入、开新仓与订阅，但可随时卖出、平仓与转出现金回主钱包。先回对局放松一下吧！"
}

// ==================== 生命周期与定时脉冲循环 ====================
onEnable {
    stagedCrowd = emptyMap()
    crowdListingGeneration = emptyMap()
    crowdForSeq = -1L
    syncStockPoolPolicy()
    loadLeverageTutorialSeen()
    loadCooldownLocks()
    nextPulseJitterFactor = ThreadLocalRandom.current().nextDouble(0.85, 1.15)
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
    // Real-time listing clock, independent of game activity, market pulses, and normal trading hours.
    loop(Dispatchers.IO) {
        delay(5_000L)
        runCatching { marketMutex.withLock {
            if (MdtStorage.relistDueStockV2Symbols() > 0) refreshMarketSnapshotLocked()
        } }.onFailure { logger.warning("[StockMarket] 重新上市检查失败：${it.javaClass.simpleName}") }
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
            val baseIntervalMs = pulseIntervalSeconds.coerceAtLeast(15) * 1_000L
            val intervalMs = (baseIntervalMs * nextPulseJitterFactor).roundToLong().coerceAtLeast(15_000L)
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

// ==================== MenuV4 前端界面（赛普罗交易所终端） ====================

private val STOCK_BG_SURFACE = "#171e2bf2"
private val STOCK_BG_SURFACE_ALT = "#1f293bf5"
private val STOCK_BG_HOLDING = "#112433f5"
private val STOCK_BG_SELECTED = "#263349f7"
private val STOCK_BG_CHART_WELL = "#0b0f17f7"
private val STOCK_BG_SOCKET = "#101622f0"
private val STOCK_BG_ALERT_RED = "#331920eb"
private val STOCK_BG_ALERT_GOLD = "#2c2416eb"
private val STOCK_BORDER_HAIRLINE = "#2d3a50"
private val STOCK_TEXT_STRONG = "#f4f7fc"
private val STOCK_TEXT_BODY = "#c2cde0"
private val STOCK_TEXT_HINT = "#8896ad"

private fun stockErrorHintFor(reason: String): String? = when {
    "冷静锁" in reason -> "提示：冷静锁期间仍可随时卖出、平仓或转出回主钱包，等冷静期结束自动恢复。"
    "同网络" in reason || "反向杠杆" in reason -> "提示：为防多号对敲刷赔付，同 IP 不可同时持有同股反向杠杆仓位。"
    "现金不足" in reason || "余额不足" in reason -> "提示：可点击交易区「一键补划」，或在「套餐与资金」从主钱包转入 MDC。"
    "额度" in reason || "5小时" in reason -> "提示：5 小时滑动额度会随最早一笔交易过期自动释放，升级套餐也可提高上限。"
    "锁" in reason && ("脉冲" in reason || "跳价" in reason) -> "提示：新买入或新开仓需等待 1 次行情跳价（约 3 分钟）后解锁。"
    "休市" in reason || "停用" in reason -> "提示：PvP、沙盒及无限火力期间自动休市，切回普通生存/进攻图后恢复交易（休市期间可随时转出现金）。"
    "套餐" in reason || "解锁" in reason || "总资产" in reason -> "提示：可前往「套餐与资金」查看各档解锁标的与动态门槛。"
    "登录" in reason -> "提示：在聊天栏输入 /login 登录正式账号即可开启交易。"
    else -> null
}

private suspend fun openStockActionAlertModal(
    player: Player,
    title: String,
    message: String,
    isError: Boolean = true,
) {
    val accent = if (isError) COLOR_UP else MenuV4Theme.SUCCESS
    val bg = if (isError) STOCK_BG_ALERT_RED else STOCK_BG_HOLDING
    val hint = if (isError) stockErrorHintFor(message) else null
    val modal = MenuV4(player, layer = MenuV4Layer.CONFIRM) {
        this.title = title
        this.fillScreen = false
        this.rootAlign = "center"
        ui {
            val ackAct = action("stock_err_ack") { menu.close() }
            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 460f, compactWidth = 388f, margin = 10f) { _, _, _ ->
                tintedPlate(bgColor = bg, accentBarColor = accent, padV = 10f, padH = 12f, cell = { growX(); padBottom(8f) }) {
                    label(
                        MenuV4Theme.tint(accent, title),
                        style = "outlineLabel",
                        align = "left",
                        cell = { growX(); padBottom(4f) },
                    )
                    row()
                    label(
                        MenuV4Theme.tint(STOCK_TEXT_STRONG, message),
                        align = "left",
                        wrap = true,
                        cell = { growX(); minWidth(0f) },
                    )
                    if (!hint.isNullOrBlank()) {
                        row()
                        label(
                            MenuV4Theme.tint(STOCK_TEXT_BODY, hint),
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f); padTop(6f) },
                        )
                    }
                }
                row()
                iconTextButton(
                    id = "stock_err_ack_btn",
                    text = MenuV4Theme.tint(STOCK_TEXT_STRONG, "我知道了"),
                    icon = "ok",
                    style = "defaultt",
                    action = ackAct,
                    cell = { growX(); height(40f) },
                )
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout(5.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

private suspend fun showStockActionToast(
    player: Player,
    res: StockV2ActionResult,
    actionTitle: String = "交易操作",
) {
    if (res.ok) {
        MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.SUCCESS, res.message), 3.2f)
        return
    }
    openStockActionAlertModal(
        player = player,
        title = "${actionTitle}失败",
        message = res.message,
        isError = true,
    )
}

private fun positionStatusLabel(status: String): Pair<String, String> = when (status.uppercase()) {
    "OPEN" -> "持仓中" to MenuV4Theme.INFO
    "CLOSED" -> "已平仓" to MenuV4Theme.TEXT_SECONDARY
    "LIQUIDATED" -> "已爆仓" to MenuV4Theme.DANGER
    "AUTO_TP" -> "自动止盈" to COLOR_UP
    "AUTO_SL" -> "自动止损" to MenuV4Theme.WARNING
    "EXPIRED" -> "到期结算" to MenuV4Theme.TEXT_MUTED
    "DELISTED" -> "退市结算" to MenuV4Theme.WARNING
    else -> status to MenuV4Theme.TEXT_MUTED
}

private fun tierBadgeBg(tier: StockPlanTier): String = when (tier) {
    StockPlanTier.FREE -> MenuV4Theme.PILL_MUTED_BG
    StockPlanTier.GO -> MenuV4Theme.PILL_INFO_BG
    StockPlanTier.PLUS -> MenuV4Theme.PILL_ACCENT_BG
    StockPlanTier.PRO -> MenuV4Theme.PILL_EPIC_BG
    StockPlanTier.ULTRA -> "#3a1b24e6"
}

private fun planTierRoleTitle(tier: StockPlanTier): String = when (tier) {
    StockPlanTier.FREE -> "见习散户"
    StockPlanTier.GO -> "进阶玩家"
    StockPlanTier.PLUS -> "专业交易员"
    StockPlanTier.PRO -> "机构操盘手"
    StockPlanTier.ULTRA -> "赛普罗巨鲸"
}

private fun planTierPerksLine1(tier: StockPlanTier): String = when (tier) {
    StockPlanTier.FREE -> "解锁 2 只入门现货标的 · 5小时交易限额 600 MDC · 划转限额 300 MDC"
    StockPlanTier.GO -> "解锁中盘人气股 · 开启最高 5 倍双向杠杆（单笔 500 MDC）· 5小时交易额 3,000 MDC"
    StockPlanTier.PLUS -> "解锁热门算力股 · 最高 20 倍杠杆（单笔 2,000 MDC · 同时 2 笔）· 5小时交易额 8,000 MDC"
    StockPlanTier.PRO -> "解锁硬核蓝筹股 · 最高 50 倍杠杆（单笔 5,000 MDC · 同时 2 笔）· 5小时交易额 25,000 MDC"
    StockPlanTier.ULTRA -> "独享奇点/钍核双妖股 · 最高 100 倍杠杆（单笔 20,000 MDC · 同时 3 笔）· 5小时交易额 100,000 MDC"
}

private fun planTierPerksLine2(tier: StockPlanTier): String = when (tier) {
    StockPlanTier.FREE -> "纯现货零爆仓风险，适合新手熟悉盘面节奏（无后悔卡）"
    StockPlanTier.GO -> "支持做多与做空及自动止盈止损 · 不含后悔卡"
    StockPlanTier.PLUS -> "残血后悔卡（5,000 内挽回 30%，顶 5,000）· 周卡限加购 1 张 / 月卡赠 1 次且限加购 2 张"
    StockPlanTier.PRO -> "进阶后悔卡（5,000 内挽回 60.6%，顶 10,000）· 周卡限加购 1 张 / 月卡赠 1 次且限加购 2 张 · 按身家计价"
    StockPlanTier.ULTRA -> "满血后悔卡（5,000 内挽回 91%，顶 15,000）· 专属双妖股赔本概率高，请谨防上头 · 按身家计价"
}

private fun marketStatusCompactLabel(status: MarketStatus): String = when (status) {
    MarketStatus.OPEN -> "交易中"
    MarketStatus.HALTED_PVP -> "PvP休市"
    MarketStatus.HALTED_SANDBOX -> "沙盒休市"
    MarketStatus.CLOSED_ADMIN -> "仅退场"
}

private fun signedMdcMarkup(value: Long): String = when {
    value > 0L -> MenuV4Theme.tint(COLOR_UP, "+${formatMdc(value)}")
    value < 0L -> MenuV4Theme.tint(COLOR_DOWN, "-${formatMdc(abs(value))}")
    else -> MenuV4Theme.tint(COLOR_FLAT, "0")
}

private fun UiContainerScope.tintedPlate(
    bgColor: String,
    accentBarColor: String? = null,
    padV: Float = 7f,
    padH: Float = 10f,
    align: String = "left",
    cell: UiCellConfig.() -> Unit = { growX(); padBottom(5f) },
    content: UiContainerScope.() -> Unit,
) {
    stack(cell = cell) {
        image("whiteui", scaling = Scaling.stretch, color = bgColor, cell = { fill() })
        table(align = align, cell = { grow(); fill() }) {
            if (accentBarColor != null) {
                image("whiteui", width = 4f, scaling = Scaling.stretch, color = accentBarColor, cell = { fillY() })
            }
            table(align = align, cell = { growX(); minWidth(0f); pad(padV, padH) }) {
                defaults { minWidth(0f) }
                content()
            }
        }
    }
}

private fun UiContainerScope.stockSpriteSocket(
    sprite: String,
    placeholder: String = "star",
    boxSize: Float = 34f,
    iconSize: Float = 24f,
    cell: UiCellConfig.() -> Unit = { size(boxSize); padRight(8f); align("center") },
) {
    stack(cell = cell) {
        image("whiteui", scaling = Scaling.stretch, color = STOCK_BG_SOCKET, cell = { fill() })
        image(
            region = sprite,
            size = iconSize,
            placeholder = placeholder,
            scaling = Scaling.fit,
            cell = { align("center") },
        )
    }
}

private fun UiContainerScope.stockResponsiveModal(
    isMobile: Boolean,
    desktopWidth: Float = 620f,
    compactWidth: Float = 408f,
    background: String = MenuV4Theme.SURFACE_TOOLBAR,
    margin: Float = 10f,
    content: UiContainerScope.(isCompact: Boolean, innerWidth: Float, pfx: String) -> Unit,
) {
    val safeCompact = compactWidth.coerceAtMost(desktopWidth)
    val modalW = if (isMobile) safeCompact else desktopWidth
    val modalMargin = if (isMobile) (margin - 2f).coerceAtLeast(6f) else margin
    val innerW = (modalW - modalMargin * 2f - 4f).coerceAtLeast(160f)
    table(background = background, margin = modalMargin, cell = { width(modalW); pad(2f); align("center") }) {
        defaults { minWidth(0f); maxWidth(innerW) }
        content(isMobile, innerW, if (isMobile) "c_" else "d_")
    }
}

private fun UiContainerScope.stockSingleColumn(
    isMobile: Boolean,
    desktopWidth: Float = 1108f,
    compactWidth: Float = 404f,
    padTop: Float = 4f,
    content: UiContainerScope.(colWidth: Float) -> Unit,
) {
    val colW = if (isMobile) compactWidth else desktopWidth
    table(align = "top", cell = { width(colW); padTop(padTop) }) {
        defaults { minWidth(0f); maxWidth(colW) }
        content(colW)
    }
}

private fun UiContainerScope.renderOhlcChart(
    bars: List<StockV2Bar>,
    pendingCount: Int = 0,
    fallbackPriceMilli: Long,
    currentPriceMilli: Long,
    dayOpenMilli: Long? = null,
    liqPriceMilli: Long? = null,
    liqLabel: String = "爆仓预警线",
    maxBars: Int = 20,
    chartHeight: Float = 156f,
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
    val innerH = (chartHeight - 14f).roundToInt().coerceAtLeast(48)

    table(cell = { growX(); minWidth(0f) }) {
        table(align = "left", cell = { growX(); padBottom(3f) }) {
            val intervalMin = (pulseIntervalSeconds / 60).coerceAtLeast(1)
            val chartCaption = if (pendingCount > 0) {
                "历史 + 手绘预演 K 线（共 ${visible.size} 根）"
            } else {
                "脉冲 K 线（约每 ${intervalMin} 分钟随机跳价 · 最近 ${visible.size} 根）"
            }
            label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, chartCaption), align = "left", cell = { growX(); minWidth(0f) })
            label(
                "${MenuV4Theme.tint(COLOR_UP, "■ 涨")}  ${MenuV4Theme.tint(COLOR_DOWN, "■ 跌")}",
                align = "right",
                cell = { padLeft(8f) },
            )
        }
        row()
        image("whiteui", height = 1f, scaling = Scaling.stretch, color = STOCK_BORDER_HAIRLINE, cell = { growX(); height(1f) })
        row()
        stack(cell = { growX(); height(chartHeight); minWidth(0f) }) {
            image("whiteui", scaling = Scaling.stretch, color = STOCK_BG_CHART_WELL, cell = { fill() })
            table(align = "bottom", cell = { grow(); pad(7f, 8f) }) {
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

                    val upperWick = (highPx - bodyTopPx).coerceAtLeast(0)
                    val bodyH = (bodyTopPx - bodyBotPx).coerceAtLeast(3)
                    val lowerWick = (bodyBotPx - lowPx).coerceAtLeast(0)
                    val botGap = lowPx.coerceAtLeast(0)

                    table(align = "bottom", cell = { growX(); uniformX(); minWidth(0f); height(innerH.toFloat()); padLeft(2f); padRight(2f) }) {
                        if (upperWick > 0) {
                            image("whiteui", width = 2f, height = upperWick.toFloat(), scaling = Scaling.stretch, color = wickColor, cell = { width(2f); height(upperWick.toFloat()); align("center") })
                            row()
                        }
                        image(
                            "whiteui",
                            height = bodyH.toFloat(),
                            scaling = Scaling.stretch,
                            color = bodyColor,
                            cell = {
                                growX()
                                minWidth(0f)
                                height(bodyH.toFloat())
                                if (lowerWick <= 0 && botGap > 0) padBottom(botGap.toFloat())
                            },
                        )
                        if (lowerWick > 0) {
                            row()
                            image(
                                "whiteui",
                                width = 2f,
                                height = lowerWick.toFloat(),
                                scaling = Scaling.stretch,
                                color = wickColor,
                                cell = {
                                    width(2f)
                                    height(lowerWick.toFloat())
                                    align("center")
                                    if (botGap > 0) padBottom(botGap.toFloat())
                                },
                            )
                        }
                    }
                }
            }
        }
        row()
        image("whiteui", height = 1f, scaling = Scaling.stretch, color = STOCK_BORDER_HAIRLINE, cell = { growX(); height(1f) })
    }
    row()
    // 指标条：最高 / 现价(或预估) / 最低 / 可选日开价
    table(align = "left", cell = { growX(); padTop(4f); padBottom(2f) }) {
        label(
            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "最高")} ${MenuV4Theme.tint(COLOR_UP, formatPrice(maxHigh))}",
            align = "left",
            cell = { growX(); minWidth(0f) },
        )
        val midCaption = if (pendingCount > 0) "预估" else "现价"
        label(
            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, midCaption)} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, formatPrice(currentPriceMilli))}",
            align = "center",
            cell = { growX(); minWidth(0f) },
        )
        label(
            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "最低")} ${MenuV4Theme.tint(COLOR_DOWN, formatPrice(minLow))}",
            align = if (dayOpenMilli != null) "center" else "right",
            cell = { growX(); minWidth(0f) },
        )
        if (dayOpenMilli != null) {
            label(
                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "日开")} ${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, formatPrice(dayOpenMilli))}",
                align = "right",
                cell = { growX(); minWidth(0f) },
            )
        }
    }
    if (liqPriceMilli != null && liqPriceMilli > 0L) {
        row()
        tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.DANGER, padV = 4f, padH = 8f, cell = { growX(); padTop(3f); padBottom(2f) }) {
            label(
                "${MenuV4Theme.tint(MenuV4Theme.DANGER, liqLabel)}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "${formatPrice(liqPriceMilli)} MDC")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "（插针触及即强制平仓）")}",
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
    basePriceMilli: Long,
): List<StockV2Bar> {
    val out = mutableListOf<StockV2Bar>()
    val highLimit = StockV2DebtRisk.priceBounds(basePriceMilli).high
    var open = lastPriceMilli.coerceIn(0L, highLimit)
    for ((i, tok) in queue.withIndex()) {
        if (open == 0L) break
        val close = if (tok.isAbs) {
            tok.value.coerceIn(0L, highLimit)
        } else {
            BigDecimal.valueOf(open).multiply(BigDecimal.valueOf(10_000L + tok.value))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
                .coerceIn(BigDecimal.ZERO, BigDecimal.valueOf(highLimit)).longValueExact()
        }
        val spread = abs(close - open).coerceAtLeast((open * 0.015).roundToLong())
        val wick = if (tok.isSpike) (spread * 1.4).roundToLong() else (spread * 0.35).roundToLong()
        val maxBody = max(open, close)
        val high = maxBody + minOf(wick, highLimit - maxBody)
        val low = if (close == 0L) 0L else (min(open, close) - wick).coerceAtLeast(1L)
        out += StockV2Bar(basePulseSeq + i + 1L, open, high, low, close)
        open = close
    }
    return out
}

// ==================== 共享交易舱状态模型 ====================

private class StockTradeDockState(
    var mode: String = "SPOT",     // SPOT / LEV
    var spotSide: String = "BUY",  // BUY / SELL
    var spotShares: Int = 1,
    var levSide: String = "LONG",  // LONG / SHORT
    var levMultiplier: Int = 5,
    var levMargin: Int = 100,
    var useTp: Boolean = true,
    var useSl: Boolean = true,
)

/**
 * 共享标的看盘 + 一体化交易面板（桌面右侧常驻大屏 与 移动端交易弹窗 共用同一实现）。
 */
private fun UiContainerScope.renderSymbolTradePanel(
    player: Player,
    menu: MenuV4,
    rec: MdtStorage.StockV2SymbolRecord,
    spec: StockV2SymbolSpec?,
    market: MdtStorage.StockV2MarketSnapshot,
    ctx: StockV2PlayerUiContext,
    dock: StockTradeDockState,
    isCompact: Boolean,
    onJumpToPlan: suspend () -> Unit,
    onJumpToHoldings: suspend () -> Unit = {},
    onCloseModalIfAny: (suspend () -> Unit)? = null,
) {
    val status = currentMarketStatus()
    val isExitOnly = status == MarketStatus.CLOSED_ADMIN
    val isHalted = status == MarketStatus.HALTED_PVP || status == MarketStatus.HALTED_SANDBOX
    val openingPaused = ctx.snapshot?.openingPaused ?: market.state.openingPaused
    val reqTier = StockPlanTier.fromCode(rec.tierRequired)
    val unlocked = ctx.authed && ctx.effectiveTier.order >= reqTier.order
    val holding = ctx.snapshot?.holdings?.firstOrNull { it.symbol == rec.symbol && rec.lastPriceMilli > 0L }
    val heldShares = holding?.shares ?: 0L
    val unlockPulse = holding?.unlockPulse ?: 0L
    val pulseSeq = market.state.pulseSeq
    val spotLockedPulses = if (isExitOnly) 0L else (unlockPulse - pulseSeq).coerceAtLeast(0L)
    val openLevForSym = ctx.snapshot?.openPositions?.firstOrNull { it.symbol == rec.symbol && it.status == "OPEN" && rec.lastPriceMilli > 0L }
    val cashMdc = ctx.snapshot?.account?.cashMdc ?: 0L
    val maxHolding = spec?.maxHoldingShares ?: 30L
    val bars = parseBarsCompact(rec.barsCompact)
    val maxLevAllowed = ctx.effectiveTier.maxLeverage
    val maxMarginAllowed = ctx.effectiveTier.maxMarginMdc
    val planMaxLev = if (ctx.authed) maxLevAllowed.coerceAtLeast(2) else 5
    val memberState = ctx.pool?.let { market.poolState(it) }
    val effMaxLev = if (memberState != null && memberState.payoutPoolMdc < 0L) minOf(planMaxLev, currentDebtPolicy().maxLeverage) else planMaxLev

    dock.levMultiplier = dock.levMultiplier.coerceIn(2, effMaxLev)
    if (maxMarginAllowed >= MIN_LEVERAGE_MARGIN_MDC) {
        dock.levMargin = dock.levMargin.coerceIn(MIN_LEVERAGE_MARGIN_MDC.toInt(), maxMarginAllowed.toInt())
    }

    val chgColor = changeColor(rec.lastPriceMilli, rec.dayOpenMilli)
    val pctDay = formatPct(rec.lastPriceMilli, rec.dayOpenMilli)
    val pctPrev = formatPct(rec.lastPriceMilli, rec.prevPriceMilli)
    val sprite = spec?.sprite ?: MenuV4Theme.itemSprite("titanium")
    val fallbackSprite = spec?.fallbackSprite ?: "star"
    val delisted = rec.lastPriceMilli == 0L
    val tagline = if (delisted) formatRelistCooldown(rec.delistedAt) else spec?.tagline ?: "赛普罗模拟标的"
    val cooldownRemSec = if (ctx.authed) cooldownRemainingSeconds(ctx.uid) else 0L
    val isCalmLocked = cooldownRemSec > 0L
    val dayNetProfit = ctx.snapshot?.account?.dayNetProfitMdc ?: 0L
    val isLowPool = memberState != null && memberState.payoutPoolMdc < poolLowThresholdMdc.coerceAtLeast(100L)
    val bounds = StockV2DebtRisk.priceBounds(rec.basePriceMilli)
    val canAddLong = bounds.admits("LONG", rec.prevPriceMilli, rec.lastPriceMilli)
    val canAddShort = bounds.admits("SHORT", rec.prevPriceMilli, rec.lastPriceMilli)
    val levSide = dock.levSide
    val levPreviewForChart = if (dock.mode == "LEV") {
        previewLeverageOrder(
            rec,
            levSide,
            dock.levMultiplier,
            dock.levMargin.toLong(),
            if (dock.useTp) 30 else 0,
            if (dock.useSl) 20 else 0,
        )
    } else {
        null
    }
    val canAddLeverage = levPreviewForChart != null && levPreviewForChart.quoteRejection == null
    fun currentPreview(snapshot: MdtStorage.StockV2MarketSnapshot, lev: Int, margin: Int, tp: Boolean, sl: Boolean): StockV2LeveragePreview? {
        if (snapshot.state.openingPaused) return null
        val current = snapshot.symbols.firstOrNull { it.symbol == rec.symbol && it.listingGeneration == rec.listingGeneration } ?: return null
        return previewLeverageOrder(current, levSide, lev, margin.toLong(), if (tp) 30 else 0, if (sl) 20 else 0)
    }
    val staleOrder = "新仓暂停或标的行情已更新，请刷新后重新预估。"
    val crossPoolHolding = holding != null && heldShares > 0L && ctx.pool != null && holding.pool != ctx.pool

    suspend fun executeQuickTopup(neededMdc: Long, quoteGuard: ((MdtStorage.StockV2MarketSnapshot) -> String?)? = null) {
        if (!ctx.authed) {
            openStockActionAlertModal(player, "补划失败", "游客模式无法划转资金，请先输入 /login 登录正式账号。")
            return
        }
        val maxCanIn = min(ctx.walletAvailableMdc, ctx.transferQuota.remaining).coerceAtMost(Int.MAX_VALUE.toLong())
        val amt = min(neededMdc.coerceAtLeast(1L), maxCanIn).toInt()
        if (amt <= 0) {
            openStockActionAlertModal(player, "补划失败", "主钱包可用余额或 5 小时划转额度不足，无法一键补划。")
            return
        }
        val res = doTransferIn(player, amt, quoteGuard)
        showStockActionToast(player, res, "快捷补划")
        menu.send()
    }

    val jumpPlanAct = action("stock_dtl_jump_plan_${rec.symbol}") {
        onJumpToPlan()
        onCloseModalIfAny?.invoke()
    }
    val jumpHoldingsAct = action("stock_dtl_jump_holdings_${rec.symbol}") {
        onJumpToHoldings()
        onCloseModalIfAny?.invoke()
    }
    val modeSpotBuyAct = action("stock_mode_spot") {
        dock.mode = "SPOT"
        dock.spotSide = "BUY"
        dock.spotShares = 1
        menu.send()
    }
    val modeSpotSellAct = action("stock_spot_sell_tab") {
        dock.mode = "SPOT"
        dock.spotSide = "SELL"
        dock.spotShares = 1
        menu.send()
    }
    val modeLevAct = action("stock_mode_lev") {
        dock.mode = "LEV"
        if (!hasSeenLeverageTutorial(player, ctx)) {
            markLeverageTutorialSeen(player, ctx)
            openLeverageTutorialModal(player, isFirstTime = true)
        }
        if (!menu.isClosed) menu.send()
    }
    val openLevTutAct = action("stock_open_lev_tutorial") {
        markLeverageTutorialSeen(player, ctx)
        openLeverageTutorialModal(player, isFirstTime = false)
    }
    val levLongAct = action("stock_side_LONG") {
        dock.levSide = "LONG"
        menu.send()
    }
    val levShortAct = action("stock_side_SHORT") {
        dock.levSide = "SHORT"
        menu.send()
    }

    // 1. 目标股行情 Hero 头部卡（纯行情信息，不与个人持仓混淆）
    tintedPlate(
        bgColor = STOCK_BG_SURFACE_ALT,
        accentBarColor = chgColor,
        padV = 8f,
        padH = 10f,
        cell = { growX(); padBottom(6f) },
    ) {
        if (isCompact) {
            table(align = "left", cell = { growX(); minWidth(0f) }) {
                stockSpriteSocket(
                    sprite = sprite,
                    placeholder = fallbackSprite,
                    boxSize = 36f,
                    iconSize = 24f,
                    cell = { size(36f); padRight(8f); align("center") },
                )
                table(align = "left", cell = { growX(); minWidth(0f); padRight(6f) }) {
                    table(align = "left", cell = { growX(); minWidth(0f) }) {
                        label(
                            MenuV4Theme.tint(STOCK_TEXT_STRONG, rec.name),
                            style = "outlineLabel",
                            align = "left",
                            cell = { padRight(5f) },
                        )
                        pillTag(
                            text = MenuV4Theme.tint(reqTier.colorHex, reqTier.label),
                            bgColor = tierBadgeBg(reqTier),
                            accentBarColor = reqTier.colorHex,
                            padH = 5f,
                            padV = 1f,
                        )
                        space(growX = true)
                    }
                    row()
                    label(
                        "${MenuV4Theme.tint(STOCK_TEXT_HINT, rec.symbol)}  ·  ${MenuV4Theme.tint(STOCK_TEXT_HINT, "限持 $maxHolding 股")}",
                        align = "left",
                        cell = { growX(); minWidth(0f); padTop(2f) },
                    )
                }
                table(align = "right", cell = { width(116f); align("right") }) {
                    label(
                        MenuV4Theme.tint(STOCK_TEXT_STRONG, formatPrice(rec.lastPriceMilli)),
                        style = "outlineLabel",
                        align = "right",
                        cell = { growX() },
                    )
                    row()
                    label(
                        MenuV4Theme.tint(chgColor, "日 $pctDay"),
                        align = "right",
                        cell = { growX(); padTop(2f) },
                    )
                }
            }
            row()
            label(
                "${MenuV4Theme.tint(STOCK_TEXT_BODY, tagline)}  ·  ${MenuV4Theme.tint(changeColor(rec.lastPriceMilli, rec.prevPriceMilli), "跳 $pctPrev")}",
                align = "left",
                wrap = true,
                cell = { growX(); minWidth(0f); padTop(4f) },
            )
        } else {
            stockSpriteSocket(
                sprite = sprite,
                placeholder = fallbackSprite,
                boxSize = 42f,
                iconSize = 30f,
                cell = { size(42f); padRight(10f); align("center") },
            )
            table(align = "left", cell = { growX(); minWidth(0f); padRight(8f) }) {
                table(align = "left", cell = { growX(); minWidth(0f) }) {
                    label(
                        "${MenuV4Theme.tint(STOCK_TEXT_STRONG, rec.name)} ${MenuV4Theme.tint(STOCK_TEXT_HINT, rec.symbol)}",
                        style = "outlineLabel",
                        align = "left",
                        cell = { padRight(6f) },
                    )
                    pillTag(
                        text = MenuV4Theme.tint(reqTier.colorHex, reqTier.label),
                        bgColor = tierBadgeBg(reqTier),
                        accentBarColor = reqTier.colorHex,
                        padH = 6f,
                        padV = 1f,
                    )
                    space(growX = true)
                }
                row()
                label(
                    "${MenuV4Theme.tint(STOCK_TEXT_BODY, tagline)}  ·  ${MenuV4Theme.tint(STOCK_TEXT_HINT, "单股上限 $maxHolding 股")}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padTop(3f) },
                )
            }
            table(align = "right", cell = { width(176f); align("right") }) {
                label(
                    MenuV4Theme.tint(STOCK_TEXT_STRONG, "${formatPrice(rec.lastPriceMilli)} MDC"),
                    style = "outlineLabel",
                    align = "right",
                    cell = { growX() },
                )
                row()
                label(
                    "${MenuV4Theme.tint(chgColor, "日 $pctDay")}  ${MenuV4Theme.tint(STOCK_TEXT_HINT, "·")}  ${MenuV4Theme.tint(changeColor(rec.lastPriceMilli, rec.prevPriceMilli), "跳 $pctPrev")}",
                    align = "right",
                    cell = { growX(); padTop(3f) },
                )
            }
        }
    }
    row()

    // 2. 大号原生 K 线主图 + 轻量生态动态注脚（不堆叠多余底框）
    renderOhlcChart(
        bars = bars,
        fallbackPriceMilli = rec.lastPriceMilli,
        currentPriceMilli = rec.lastPriceMilli,
        dayOpenMilli = if (isCompact) null else rec.dayOpenMilli,
        liqPriceMilli = null,
        maxBars = if (isCompact) 12 else 20,
        chartHeight = if (isCompact) 90f else 144f,
    )
    row()
    label(
        "${MenuV4Theme.tint(MenuV4Theme.INFO, "行情驱动")}  ${MenuV4Theme.tint(STOCK_TEXT_HINT, buildSymbolDriverSummary(rec.symbol))}",
        align = "left",
        wrap = true,
        cell = { growX(); minWidth(0f); padTop(2f); padBottom(if (rec.lastEventText.isNotBlank()) 3f else 6f) },
    )
    if (rec.lastEventText.isNotBlank()) {
        row()
        tintedPlate(
            bgColor = STOCK_BG_ALERT_GOLD,
            accentBarColor = MenuV4Theme.ACCENT,
            padV = 4f,
            padH = 8f,
            cell = { growX(); padBottom(6f) },
        ) {
            label(
                "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "突发快讯")}  ${MenuV4Theme.tint(STOCK_TEXT_STRONG, rec.lastEventText)}",
                align = "left",
                wrap = true,
                cell = { growX(); minWidth(0f) },
            )
        }
    }
    row()

    // 3. 独立「我的本股持仓」专属状态区（冷青色系底板 + 清晰徽标，与下方委托下单区彻底区分）
    if (heldShares > 0L || openLevForSym != null) {
        tintedPlate(
            bgColor = STOCK_BG_HOLDING,
            accentBarColor = MenuV4Theme.INFO,
            padV = 7f,
            padH = 10f,
            cell = { growX(); padBottom(6f) },
        ) {
            table(align = "left", cell = { growX(); padBottom(4f) }) {
                pillTag(
                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "我的持仓"),
                    bgColor = MenuV4Theme.PILL_INFO_BG,
                    accentBarColor = MenuV4Theme.INFO,
                    padH = 6f,
                    padV = 1f,
                    cell = { padRight(6f) },
                )
                label(
                    MenuV4Theme.tint(STOCK_TEXT_BODY, "当前持有本股（与下方新下单独立区分）"),
                    align = "left",
                    cell = { growX(); minWidth(0f) },
                )
                button(
                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "全部持仓 →"),
                    style = "cleart",
                    action = jumpHoldingsAct,
                    cell = { height(26f); padLeft(6f) },
                )
            }
            if (heldShares > 0L && holding != null) {
                row()
                val spotMv = roundHalfUpMilliToMdc(heldShares, rec.lastPriceMilli)
                val spotCost = roundHalfUpMilliToMdc(heldShares, holding.avgCostMilli)
                val spotPnl = spotMv - spotCost
                val lockTxt = if (spotLockedPulses > 0L) {
                    MenuV4Theme.tint(MenuV4Theme.WARNING, "锁 ${spotLockedPulses} 轮")
                } else {
                    MenuV4Theme.tint(MenuV4Theme.SUCCESS, "可卖出")
                }
                label(
                    "${MenuV4Theme.tint(STOCK_TEXT_STRONG, "现货 $heldShares/$maxHolding 股 · ${holding.pool.label}")}  ·  " +
                        "${MenuV4Theme.tint(STOCK_TEXT_HINT, "均价")} ${formatPrice(holding.avgCostMilli)}  ·  " +
                        "${MenuV4Theme.tint(STOCK_TEXT_HINT, "浮盈")} ${signedMdcMarkup(spotPnl)} MDC  ·  $lockTxt",
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padBottom(if (openLevForSym != null) 4f else 0f) },
                )
            }
            if (openLevForSym != null) {
                row()
                val isLong = openLevForSym.side.equals("LONG", ignoreCase = true)
                val sideText = if (isLong) "做多" else "做空"
                val sideColor = if (isLong) COLOR_UP else COLOR_DOWN
                val estPnl = estimateLeverageNetPnl(
                    marginMdc = openLevForSym.marginMdc,
                    leverage = openLevForSym.leverage,
                    side = openLevForSym.side,
                    entryPriceMilli = openLevForSym.entryPriceMilli,
                    curPriceMilli = rec.lastPriceMilli,
                    surchargeBps = openLevForSym.profitSurchargeBps,
                )
                val canClose = isExitOnly || pulseSeq >= openLevForSym.openedPulse + 1L
                val closeInlineAct = action("stock_inline_close_${openLevForSym.id}") {
                    val ok = MenuV4.confirm(
                        player,
                        "确认平仓结算",
                        "按最新价平仓 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name} ${openLevForSym.leverage}x $sideText")}？\n" +
                            "保证金 ${formatMdc(openLevForSym.marginMdc)} MDC · 预计税费后盈亏 ${signedMdcMarkup(estPnl)} MDC。",
                    )
                    if (ok) {
                        val res = doCloseLeverage(player, openLevForSym.id)
                        showStockActionToast(player, res, "平仓结算")
                        menu.send()
                    }
                }
                table(align = "left", cell = { growX() }) {
                    label(
                        "${MenuV4Theme.tint(sideColor, "杠杆 ${openLevForSym.leverage}x $sideText · ${openLevForSym.pool.label}")}  ·  " +
                            "${MenuV4Theme.tint(STOCK_TEXT_HINT, "保证金")} ${formatMdc(openLevForSym.marginMdc)}  ·  " +
                            "${MenuV4Theme.tint(STOCK_TEXT_HINT, "税费后浮盈亏")} ${signedMdcMarkup(estPnl)} MDC  ·  " +
                            "${MenuV4Theme.tint(COLOR_UP, "爆仓 ${formatPrice(openLevForSym.liqPriceMilli)}")}",
                        align = "left",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padRight(8f) },
                    )
                    button(
                        text = if (canClose) MenuV4Theme.tint(MenuV4Theme.ACCENT, "平仓结算") else "锁1轮",
                        style = "flatBordert",
                        disabled = !canClose,
                        action = closeInlineAct,
                        cell = { height(30f); width(84f) },
                    )
                }
            }
        }
        row()
    }

    // 4. 清爽精简「委托下单」区（单层三选一、低噪高对比、上下文概念解释）
    tintedPlate(
        bgColor = STOCK_BG_SURFACE,
        accentBarColor = STOCK_BORDER_HAIRLINE,
        padV = 9f,
        padH = 11f,
        cell = { growX(); padBottom(4f) },
    ) {
        // 顶行：操作标题 + 可用现金 + 轻量教程入口
        table(align = "left", cell = { growX(); padBottom(6f) }) {
            label(
                MenuV4Theme.tint(STOCK_TEXT_STRONG, "委托下单"),
                style = "outlineLabel",
                align = "left",
                cell = { padRight(8f) },
            )
            label(
                "${MenuV4Theme.tint(STOCK_TEXT_HINT, "可用现金")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(cashMdc)} MDC")}",
                align = "left",
                cell = { growX(); minWidth(0f) },
            )
            if (dock.mode == "LEV") {
                iconTextButton(
                    id = "stock_open_lev_tutorial",
                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "杠杆教程"),
                    icon = "info",
                    iconSize = 16f,
                    iconColor = MenuV4Theme.INFO,
                    style = "cleart",
                    padV = 2f,
                    padH = 6f,
                    action = openLevTutAct,
                    cell = { height(28f) },
                )
            }
        }
        row()

        if (ctx.authed) {
            label(ctx.pool?.let { describeStockPool(market, it) } ?: poolLookupFailure,
                align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) })
            row()
            ctx.snapshot?.let { personal ->
                val reserved = personal.personalRiskReservedMdc
                val available = reserved?.let { java.math.BigInteger.valueOf(personal.personalRiskBalanceMdc).subtract(it).max(java.math.BigInteger.ZERO) }
                val riskTone = if (personal.personalRiskBalanceMdc < 0L) MenuV4Theme.WARNING else MenuV4Theme.TEXT_MUTED
                label(
                    MenuV4Theme.tint(
                        riskTone,
                        "个人风险账本（非现金）：余额 ${personal.personalRiskBalanceMdc} · 占用 ${reserved ?: "待核对"} · 可用 ${available ?: "待核对"} MDC",
                    ),
                    align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) },
                )
                row()
                if (openingPaused) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.WARNING, "全服已紧急暂停新增仓位：新买现货与新开杠杆已暂停，已有持仓仍可正常卖出或平仓。"),
                        align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) },
                    )
                    row()
                }
            }
            if (crossPoolHolding) {
                label(MenuV4Theme.tint(MenuV4Theme.WARNING, "该股旧持仓属于${holding?.pool?.label}，卖清后才能在当前池重新买入。"),
                    align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) })
                row()
            }
        }

        // 单层三选一模式切换（去掉旧版双层嵌套按钮堆砌）
        val isBuySpot = dock.mode == "SPOT" && dock.spotSide == "BUY"
        val isSellSpot = dock.mode == "SPOT" && dock.spotSide == "SELL"
        val isLev = dock.mode == "LEV"
        table(cell = { growX(); padBottom(7f) }) {
            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
            val buyLabel = if (isCompact) "买入" else "买入现货"
            val sellLabel = if (isCompact) "卖出($heldShares)" else "卖出现货 ($heldShares)"
            button(
                text = if (isBuySpot) MenuV4Theme.tint(COLOR_UP, buyLabel) else MenuV4Theme.tint(STOCK_TEXT_BODY, buyLabel),
                style = if (isBuySpot) "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                checked = isBuySpot,
                id = "stock_mode_spot",
                disabled = delisted,
                action = modeSpotBuyAct,
            )
            button(
                text = if (isSellSpot) MenuV4Theme.tint(COLOR_DOWN, sellLabel) else MenuV4Theme.tint(STOCK_TEXT_BODY, sellLabel),
                style = if (isSellSpot) "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                checked = isSellSpot,
                id = "stock_spot_sell_tab",
                disabled = delisted,
                action = modeSpotSellAct,
            )
            button(
                text = if (isLev) MenuV4Theme.tint(MenuV4Theme.ACCENT, "双向杠杆") else MenuV4Theme.tint(STOCK_TEXT_BODY, "双向杠杆"),
                style = if (isLev) "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                checked = isLev,
                id = "stock_mode_lev",
                disabled = delisted,
                action = modeLevAct,
            )
        }
        row()

        if (!delisted && (!canAddLong || !canAddShort)) {
            val restricted = when {
                !canAddLong && !canAddShort -> "现货买入和两个方向的新杠杆仓"
                !canAddLong -> "现货买入和新多仓"
                else -> "新空仓"
            }
            label(MenuV4Theme.tint(MenuV4Theme.WARNING, "报价风控：暂停$restricted；连续两根收盘回到该方向可交易区后恢复。卖出、平仓不受影响。"),
                align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(5f) })
            row()
        }
        // 状态提醒（精简单行）
        if (!ctx.authed) {
            label(
                MenuV4Theme.tint(MenuV4Theme.WARNING, "游客只读：聊天栏输入 /login 登录正式账号即可划转资金并下单。"),
                align = "left",
                wrap = true,
                cell = { growX(); minWidth(0f); padBottom(6f) },
            )
            row()
        } else if (!ctx.eligible) {
            label(
                MenuV4Theme.tint(COLOR_UP, ctx.ineligibleReason.ifBlank { "当前账号暂不满足交易准入门槛" }),
                align = "left",
                wrap = true,
                cell = { growX(); minWidth(0f); padBottom(6f) },
            )
            row()
        } else if (isHalted) {
            label(
                MenuV4Theme.tint(MenuV4Theme.WARNING, marketStatusDeniedMessage(status, false)),
                align = "left",
                wrap = true,
                cell = { growX(); minWidth(0f); padBottom(6f) },
            )
            row()
        } else if (isExitOnly) {
            label(
                MenuV4Theme.tint(MenuV4Theme.WARNING, "当前处于维护退场态：仅支持卖出已有现货与平仓。"),
                align = "left",
                wrap = true,
                cell = { growX(); minWidth(0f); padBottom(6f) },
            )
            row()
        } else if (isCalmLocked) {
            tintedPlate(
                bgColor = STOCK_BG_HOLDING,
                accentBarColor = MenuV4Theme.INFO,
                padV = 5f,
                padH = 9f,
                cell = { growX(); padBottom(6f) },
            ) {
                label(
                    MenuV4Theme.tint(
                        MenuV4Theme.INFO,
                        "已开启「防上头冷静锁」（剩余 ${formatDurationShort(cooldownRemSec)}）：暂停买入与开新仓，随时可卖出、平仓或转出回主钱包。",
                    ),
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f) },
                )
            }
            row()
        } else if (dayNetProfit <= -500L) {
            val quickCalmAct = action("stock_dock_quick_calm") {
                val ok = MenuV4.confirm(
                    player = player,
                    title = "开启 2 小时防上头冷静锁",
                    message = "开启后 2 小时内将锁定转入、买入、开新仓与订阅，帮你避免追损上头；期间可随时卖出、平仓和转出现金回主钱包。\n确认开启？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.INFO, "开启 2 小时冷静锁"),
                    confirmIcon = "lock",
                )
                if (ok) {
                    activateCalmCooldownLock(ctx.uid, 7_200L)
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.INFO, "已开启 2 小时防上头冷静锁，先回对局放松一下吧！"), 3.2f)
                    menu.send()
                }
            }
            tintedPlate(
                bgColor = STOCK_BG_ALERT_GOLD,
                accentBarColor = MenuV4Theme.WARNING,
                padV = 5f,
                padH = 9f,
                cell = { growX(); padBottom(6f) },
            ) {
                label(
                    MenuV4Theme.tint(
                        MenuV4Theme.WARNING,
                        "今日已亏 ${formatMdc(abs(dayNetProfit))} MDC · 本玩法长期赔本概率高于盈利，切勿上头追损。",
                    ),
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padRight(6f) },
                )
                button(
                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "冷静 2 小时"),
                    style = "flatBordert",
                    action = quickCalmAct,
                    cell = { height(28f); width(88f) },
                )
            }
            row()
        }

        if (delisted) {
            label(MenuV4Theme.tint(MenuV4Theme.WARNING, "${formatRelistCooldown(rec.delistedAt)}。退市满 30 分钟后按默认发行价重新上市。全服旧现货已作废，本金不退；旧合约已结算，重新上市不恢复旧持仓。已有现金仍可转出，其他标的不受影响。"),
                align = "left", wrap = true, cell = { growX(); minWidth(0f) })
        } else if (dock.mode == "SPOT") {
            if (dock.spotSide == "BUY" && ctx.authed && !unlocked) {
                label(
                    MenuV4Theme.tint(STOCK_TEXT_BODY, "${rec.name} 属于 ${reqTier.label} 会员专属标的，升级套餐即可买入。"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padBottom(6f) },
                )
                row()
                iconTextButton(
                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "前往升级 ${reqTier.label} 套餐"),
                    icon = "star",
                    iconColor = MenuV4Theme.ACCENT,
                    style = "flatBordert",
                    action = jumpPlanAct,
                    cell = { height(36f); align("left") },
                )
            } else {
                val remainCap = (maxHolding - heldShares).coerceAtLeast(0L)
                val maxQty = if (dock.spotSide == "BUY") remainCap.coerceAtMost(200L).toInt() else heldShares.coerceAtMost(200L).toInt()
                if (maxQty >= 1) dock.spotShares = dock.spotShares.coerceIn(1, maxQty)
                val estCost = if (dock.spotSide == "BUY") {
                    roundCeilMilliToMdc(dock.spotShares.toLong(), rec.lastPriceMilli).coerceAtLeast(if (maxQty >= 1) 1L else 0L)
                } else {
                    roundFloorMilliToMdc(dock.spotShares.toLong(), rec.lastPriceMilli)
                }
                val fullHeldGross = roundFloorMilliToMdc(heldShares, rec.lastPriceMilli)
                val estFee = if (dock.spotSide == "SELL") calcSpotSellFee(estCost, fullHeldGross) else 0L
                val estNet = (estCost - estFee).coerceAtLeast(0L)
                val sliderId = "stock_spot_qty"
                val q1 = 1
                val q2 = (maxQty / 2).coerceAtLeast(1)
                val q3 = maxQty.coerceAtLeast(1)

                // 数量标签 + 轻量无框快捷项（不加厚框争抢视线）
                table(align = "left", cell = { growX(); padBottom(3f) }) {
                    val qtyCaption = if (dock.spotSide == "BUY") "买入数量（现货无爆仓风险）" else "卖出数量（可卖 $heldShares 股）"
                    label(MenuV4Theme.tint(STOCK_TEXT_BODY, qtyCaption), align = "left", cell = { growX(); minWidth(0f) })
                    if (maxQty >= 2) {
                        button(MenuV4Theme.tint(STOCK_TEXT_HINT, "1股"), style = "cleart", action = action("sq1") { dock.spotShares = q1; menu.send() }, cell = { height(26f); padLeft(4f) })
                        button(MenuV4Theme.tint(STOCK_TEXT_HINT, "半仓"), style = "cleart", action = action("sq2") { dock.spotShares = q2; menu.send() }, cell = { height(26f); padLeft(4f) })
                        button(MenuV4Theme.tint(MenuV4Theme.ACCENT, "最大"), style = "cleart", action = action("sq3") { dock.spotShares = q3; menu.send() }, cell = { height(26f); padLeft(4f) })
                    }
                }
                row()

                if (maxQty >= 2) {
                    slider(
                        id = sliderId,
                        min = 1f,
                        max = maxQty.toFloat(),
                        step = 1f,
                        value = dock.spotShares.toFloat(),
                        label = "股数",
                        height = 36f,
                        cell = { growX(); padBottom(6f) },
                    )
                    row()
                } else {
                    label(
                        MenuV4Theme.tint(
                            STOCK_TEXT_HINT,
                            when {
                                maxQty == 1 -> "当前可操作数量：1 股"
                                dock.spotSide == "BUY" -> "已达单股持仓上限（$maxHolding 股）"
                                else -> "当前无现货可卖，请先切换「买入现货」。"
                            },
                        ),
                        align = "left",
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                    row()
                }

                // 清晰成交预估摘要条
                tintedPlate(
                    bgColor = STOCK_BG_SURFACE_ALT,
                    accentBarColor = if (dock.spotSide == "BUY") COLOR_UP else COLOR_DOWN,
                    padV = 6f,
                    padH = 9f,
                    cell = { growX(); padBottom(6f) },
                ) {
                    val summaryLine = if (dock.spotSide == "BUY") {
                        "${MenuV4Theme.tint(STOCK_TEXT_STRONG, "预计花费 ${formatMdc(estCost)} MDC")}  ${MenuV4Theme.tint(STOCK_TEXT_HINT, "· 买入免税，等 1 次跳价后可随时卖出")}"
                    } else {
                        "${MenuV4Theme.tint(STOCK_TEXT_STRONG, "预计到账 ${formatMdc(estNet)} MDC")}  ${MenuV4Theme.tint(STOCK_TEXT_HINT, "· 已扣印花税 ${formatMdc(estFee)} MDC")}"
                    }
                    label(summaryLine, align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                    if (dock.spotSide == "SELL" && spotLockedPulses > 0L) {
                        row()
                        label(
                            MenuV4Theme.tint(MenuV4Theme.WARNING, "现货锁定期：再等 $spotLockedPulses 次跳价后即可卖出。"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f); padTop(3f) },
                        )
                    } else if (dock.spotSide == "SELL" && holding != null && market.poolState(holding.pool).payoutPoolMdc < poolLowThresholdMdc.coerceAtLeast(100L)) {
                        row()
                        label(
                            MenuV4Theme.tint(MenuV4Theme.WARNING, "提示：该持仓的${holding.pool.label}余额偏低，卖出所得仍按成交价扣税结算，不受余额影响。"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f); padTop(3f) },
                        )
                    }
                }
                val needTopup = canAddLong && ctx.authed && dock.spotSide == "BUY" && ctx.pool != null && !crossPoolHolding && maxQty >= 1 && cashMdc < estCost && !isExitOnly && !isHalted && !isCalmLocked
                if (needTopup) {
                    row()
                    val spotTopupAct = action("stock_spot_topup") { res ->
                        val chosen = if (maxQty >= 2) (res.int(sliderId) ?: dock.spotShares).coerceIn(1, maxQty) else 1
                        dock.spotShares = chosen
                        val costNow = roundCeilMilliToMdc(chosen.toLong(), rec.lastPriceMilli).coerceAtLeast(1L)
                        executeQuickTopup((costNow - cashMdc).coerceAtLeast(100L))
                    }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "现金不足，一键补划 ${formatMdc(estCost - cashMdc)} MDC"),
                        icon = "add",
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        action = spotTopupAct,
                        cell = { growX(); height(34f); padBottom(6f) },
                    )
                }
                row()
                val submitDisabled = !ctx.authed || (!ctx.eligible && !(dock.spotSide == "SELL" && isExitOnly)) || maxQty < 1 ||
                    (dock.spotSide == "BUY" && (openingPaused || !canAddLong || ctx.pool == null || crossPoolHolding || isExitOnly || isHalted || isCalmLocked)) ||
                    (dock.spotSide == "SELL" && spotLockedPulses > 0L)
                val submitAct = action("stock_spot_submit") { res ->
                    val chosen = if (maxQty >= 2) (res.int(sliderId) ?: dock.spotShares).coerceIn(1, maxQty) else 1
                    dock.spotShares = chosen
                    val cost = if (dock.spotSide == "BUY") {
                        roundCeilMilliToMdc(chosen.toLong(), rec.lastPriceMilli).coerceAtLeast(1L)
                    } else {
                        roundFloorMilliToMdc(chosen.toLong(), rec.lastPriceMilli)
                    }
                    val titleStr = if (dock.spotSide == "BUY") "买入现货" else "卖出现货"
                    val msg = if (dock.spotSide == "BUY") {
                        "买入 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name}(${rec.symbol})")} × $chosen 股\n" +
                            "按现价约需 ${formatMdc(cost)} MDC，买入后下一次跳价即可卖出。\n" +
                            MenuV4Theme.tint(STOCK_TEXT_HINT, "风险提示：模拟盘赔本概率高于盈利，请理性娱乐、切勿现实模仿。")
                    } else {
                        val fee = calcSpotSellFee(cost, fullHeldGross)
                        "卖出 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name}(${rec.symbol})")} × $chosen 股\n" +
                            "预计到账约 ${formatMdc((cost - fee).coerceAtLeast(0L))} MDC（按整仓阶梯扣印花税 ${formatMdc(fee)} MDC）。"
                    }
                    val ok = MenuV4.confirm(player, "确认$titleStr", msg, confirmText = MenuV4Theme.tint(if (dock.spotSide == "BUY") COLOR_UP else COLOR_DOWN, "确认$titleStr"))
                    if (ok) {
                        val actRes = if (dock.spotSide == "BUY") doSpotBuy(player, rec.symbol, chosen.toLong(), rec.listingGeneration) else doSpotSell(player, rec.symbol, chosen.toLong(), rec.listingGeneration)
                        showStockActionToast(player, actRes, titleStr)
                        menu.send()
                    }
                }
                val ctaLabel = if (dock.spotSide == "BUY") {
                    "确认买入 · ${formatMdc(estCost)} MDC"
                } else {
                    "确认卖出 · 预计到账 ${formatMdc(estNet)} MDC"
                }
                iconTextButton(
                    text = MenuV4Theme.tint(if (dock.spotSide == "BUY") COLOR_UP else COLOR_DOWN, ctaLabel),
                    icon = "ok",
                    iconColor = if (dock.spotSide == "BUY") COLOR_UP else COLOR_DOWN,
                    style = "defaultt",
                    disabled = submitDisabled,
                    action = submitAct,
                    cell = { growX(); height(42f) },
                )
            }
        } else {
            // 双向杠杆（精简控件数量 + 内联白话概念解释 + 教程入口）
            if (ctx.authed && (maxLevAllowed < 2 || !unlocked)) {
                val reason = if (maxLevAllowed < 2) {
                    "当前 Free 档仅支持现货，升级至 Go 及以上套餐即可体验双向杠杆（最高 100 倍）。"
                } else {
                    "${rec.name} 需 ${reqTier.label} 及以上套餐解锁，当前为 ${ctx.effectiveTier.label}。"
                }
                label(MenuV4Theme.tint(STOCK_TEXT_BODY, reason), align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(6f) })
                row()
                iconTextButton(
                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "前往升级套餐"),
                    icon = "star",
                    iconColor = MenuV4Theme.ACCENT,
                    style = "flatBordert",
                    action = jumpPlanAct,
                    cell = { height(36f); align("left") },
                )
            } else {
                // 方向选择（2 选 1）+ 动态白话解释
                val isLongSide = dock.levSide == "LONG"
                table(cell = { growX(); padBottom(3f) }) {
                    defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                    button(
                        text = if (isLongSide) MenuV4Theme.tint(COLOR_UP, "做多 · 看涨 ↑") else MenuV4Theme.tint(STOCK_TEXT_BODY, "做多 · 看涨 ↑"),
                        style = if (isLongSide) "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                        checked = isLongSide,
                        action = levLongAct,
                    )
                    button(
                        text = if (!isLongSide) MenuV4Theme.tint(COLOR_DOWN, "做空 · 看跌 ↓") else MenuV4Theme.tint(STOCK_TEXT_BODY, "做空 · 看跌 ↓"),
                        style = if (!isLongSide) "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                        checked = !isLongSide,
                        action = levShortAct,
                    )
                }
                row()
                val dirHint = if (isLongSide) {
                    "做多 = 买涨：股价上涨按倍率放大盈利，跌破爆仓价则保证金归零。"
                } else {
                    "做空 = 买跌：股价下跌反而按倍率盈利，涨破爆仓价则保证金归零。"
                }
                label(MenuV4Theme.tint(STOCK_TEXT_HINT, dirHint), align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(6f) })
                row()

                // 杠杆倍率滑块（去掉多余预设按钮行）
                val levSliderId = "stock_lev_mult"
                table(align = "left", cell = { growX(); padBottom(2f) }) {
                    label(MenuV4Theme.tint(STOCK_TEXT_BODY, "杠杆倍率"), align = "left", cell = { padRight(6f) })
                    label(
                        MenuV4Theme.tint(STOCK_TEXT_HINT, "新仓盈利附加 ${activeSurchargeBps() / 100.0}% · 当前上限 ${effMaxLev}x"),
                        align = "right",
                        cell = { growX(); minWidth(0f) },
                    )
                }
                row()
                if (effMaxLev > 2) {
                    slider(
                        id = levSliderId,
                        min = 2f,
                        max = effMaxLev.toFloat(),
                        step = 1f,
                        value = dock.levMultiplier.coerceIn(2, effMaxLev).toFloat(),
                        label = "倍率(x)",
                        height = 36f,
                        cell = { growX(); padBottom(6f) },
                    )
                    row()
                } else {
                    label(MenuV4Theme.tint(STOCK_TEXT_STRONG, "当前倍率：2x"), align = "left", cell = { growX(); padBottom(6f) })
                    row()
                }

                // 保证金滑块（去掉 3 按钮堆砌，只保留白话说明 + 可选静默全投链接）
                val minM = MIN_LEVERAGE_MARGIN_MDC.toInt()
                val capM = maxMarginAllowed.coerceAtLeast(100L).coerceAtMost(20_000L).toInt()
                val availMargin = min(cashMdc, capM.toLong()).coerceAtLeast(0L).toInt()
                val sliderId = "stock_lev_margin"
                val tpId = "stock_lev_tp"
                val slId = "stock_lev_sl"
                table(align = "left", cell = { growX(); padBottom(2f) }) {
                    label(MenuV4Theme.tint(STOCK_TEXT_BODY, "投入保证金"), align = "left", cell = { padRight(6f) })
                    label(
                        MenuV4Theme.tint(STOCK_TEXT_HINT, "最多亏完这笔 · 绝不倒扣主钱包"),
                        align = "left",
                        cell = { growX(); minWidth(0f) },
                    )
                    if (ctx.authed && availMargin >= minM && availMargin != dock.levMargin) {
                        button(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "全投($availMargin)"),
                            style = "cleart",
                            action = action("sm3") { dock.levMargin = availMargin; menu.send() },
                            cell = { height(26f); padLeft(4f) },
                        )
                    }
                }
                row()
                if (capM > minM) {
                    slider(
                        id = sliderId,
                        min = minM.toFloat(),
                        max = capM.toFloat(),
                        step = 10f,
                        value = dock.levMargin.coerceIn(minM, capM).toFloat(),
                        label = "保证金(MDC)",
                        height = 36f,
                        cell = { growX(); padBottom(6f) },
                    )
                    row()
                }

                // 自动风控勾选项（舒展单行，不与指标文字撞车）
                table(align = "left", cell = { growX(); padBottom(6f) }) {
                    check(id = tpId, text = "自动止盈 +30%", checked = dock.useTp, cell = { padRight(16f); align("left") })
                    check(id = slId, text = "自动止损 -20%", checked = dock.useSl, cell = { align("left") })
                    if (!isCompact) {
                        space(growX = true)
                        label(MenuV4Theme.tint(STOCK_TEXT_HINT, "跳价时自动落袋/止损"), align = "right", cell = { padLeft(8f) })
                    }
                }
                row()

                if (effMaxLev > 2) {
                    button(
                        text = "按当前设置刷新预估",
                        style = "flatBordert",
                        action = action("stock_lev_requote") { res ->
                            dock.levMultiplier = (res.int(levSliderId) ?: dock.levMultiplier).coerceIn(2, effMaxLev)
                            dock.levMargin = (res.int(sliderId) ?: dock.levMargin).coerceIn(minM, capM)
                            dock.useTp = res.bool(tpId, dock.useTp)
                            dock.useSl = res.bool(slId, dock.useSl)
                            menu.send()
                        },
                        cell = { growX(); height(32f); padBottom(5f) },
                    )
                    row()
                }

                // 统一风险与爆仓预估卡（不再与图下重复出现两条红框）
                if (levPreviewForChart != null) {
                    val notional = dock.levMargin.toLong() * dock.levMultiplier.toLong()
                    tintedPlate(
                        bgColor = STOCK_BG_ALERT_RED,
                        accentBarColor = COLOR_UP,
                        padV = 6f,
                        padH = 9f,
                        cell = { growX(); padBottom(6f) },
                    ) {
                        label(
                            "${MenuV4Theme.tint(STOCK_TEXT_STRONG, "撬动仓位 ${formatMdc(notional)} MDC")}  ·  " +
                                "${MenuV4Theme.tint(COLOR_UP, "预估爆仓价 ${formatPrice(levPreviewForChart.liqPriceMilli)} MDC")}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f) },
                        )
                        row()
                        val maxGainCapPct = if (dock.levMultiplier > 20) 100 else 150
                        label(
                            MenuV4Theme.tint(
                                STOCK_TEXT_BODY,
                                "反向波动约 ${String.format(Locale.US, "%.2f", levPreviewForChart.liqDistancePct)}% 触发强平归零 · 单笔毛利封顶 +$maxGainCapPct%（不负债 · 最长 ${levPreviewForChart.maxPulses} 轮）",
                            ),
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f); padTop(2f) },
                        )
                        levPreviewForChart.quoteRejection?.let { reason ->
                            row()
                            label(MenuV4Theme.tint(MenuV4Theme.WARNING, reason), align = "left", wrap = true,
                                cell = { growX(); minWidth(0f); padTop(2f) })
                        }
                        if (levPreviewForChart.liqDistancePct < (spec?.sigmaMin ?: 0.02) * 100.0) {
                            row()
                            label(
                                MenuV4Theme.tint(
                                    COLOR_UP,
                                    "高危警告：爆仓距小于该股常见单轮振幅，极易单轮插针归零！",
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f); padTop(2f) },
                            )
                        }
                        if (isLowPool) {
                            row()
                            label(
                                MenuV4Theme.tint(
                                    MenuV4Theme.WARNING,
                                    "当前${ctx.pool?.label}水位偏低；交易盈利足额结算。负池只限制新开杠杆的倍率与敞口，不妨碍平仓或提现。",
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f); padTop(2f) },
                            )
                        }
                    }
                    row()
                }

                val openDisabled = openingPaused || !canAddLeverage || !ctx.authed || !ctx.eligible || isExitOnly || isHalted || isCalmLocked || openLevForSym != null
                val needTopup = !openDisabled && cashMdc < dock.levMargin.toLong()
                if (needTopup) {
                    val levTopupAct = action("stock_lev_topup") { res ->
                        val chosenLev = (res.int(levSliderId) ?: dock.levMultiplier).coerceIn(2, effMaxLev)
                        val chosenMargin = (res.int(sliderId) ?: dock.levMargin).coerceIn(minM, capM)
                        dock.levMultiplier = chosenLev
                        dock.levMargin = chosenMargin
                        if (chosenMargin.toLong() <= cashMdc) {
                            menu.send()
                            return@action
                        }
                        executeQuickTopup((chosenMargin.toLong() - cashMdc).coerceAtLeast(100L)) { snapshot ->
                            val preview = currentPreview(snapshot, chosenLev, chosenMargin, false, false)
                            if (preview == null) staleOrder else preview.quoteRejection
                        }
                    }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "现金不足，一键补划 ${formatMdc(dock.levMargin.toLong() - cashMdc)} MDC"),
                        icon = "add",
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        action = levTopupAct,
                        cell = { growX(); height(34f); padBottom(6f) },
                    )
                    row()
                }

                if (openLevForSym != null) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.WARNING, "本股已持有 1 笔杠杆仓位（见上方蓝色持仓卡），平仓后方可新开。"),
                        align = "left",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                    row()
                }
                val openAct = action("stock_lev_submit") { res ->
                    val chosenLev = if (effMaxLev > 2) (res.int(levSliderId) ?: dock.levMultiplier).coerceIn(2, effMaxLev) else 2
                    val chosenMargin = (res.int(sliderId) ?: dock.levMargin).coerceIn(minM, capM)
                    val tpOn = res.bool(tpId, dock.useTp)
                    val slOn = res.bool(slId, dock.useSl)
                    dock.levMultiplier = chosenLev
                    dock.levMargin = chosenMargin
                    dock.useTp = tpOn
                    dock.useSl = slOn
                    val latest = withContext(Dispatchers.IO) { marketMutex.withLock { refreshMarketSnapshotLocked() } }
                    val p = currentPreview(latest, chosenLev, chosenMargin, tpOn, slOn)
                    if (p == null || p.quoteRejection != null) {
                        openStockActionAlertModal(player, "暂时无法开仓", p?.quoteRejection ?: staleOrder)
                        menu.send()
                        return@action
                    }
                    val sideStr = if (levSide == "LONG") "做多" else "做空"
                    val quotedSurcharge = activeSurchargeBps()
                    val confirmMsg = buildString {
                        append("开仓 ").append(MenuV4Theme.tint(MenuV4Theme.ACCENT, "${rec.name}(${rec.symbol})")).append(" ")
                        append(MenuV4Theme.tint(if (levSide == "LONG") COLOR_UP else COLOR_DOWN, "${chosenLev}x $sideStr")).append('\n')
                        append("保证金：${formatMdc(chosenMargin.toLong())} MDC（撬动 ${formatMdc(chosenMargin.toLong() * chosenLev)} MDC）\n")
                        append("预估爆仓价：").append(MenuV4Theme.tint(COLOR_UP, formatPrice(p.liqPriceMilli))).append('\n')
                        append("税费：原阶梯盈利税＋本仓正毛利 ${quotedSurcharge / 100.0}%（锁定税率，合并后向上取整）。\n")
                        append("自动止盈：${if (tpOn) "+30%" else "关闭"}  |  自动止损：${if (slOn) "-20%" else "关闭"}\n")
                        append(MenuV4Theme.tint(MenuV4Theme.WARNING, "风险警醒：行情插针击穿爆仓价将强制归零（逐仓保护不扣主钱包），且系统赔本概率高于盈利，大额亏损/爆仓将全服播报警醒众人，切勿现实模仿！"))
                    }
                    val ok = MenuV4.confirm(
                        player = player,
                        title = "高风险开仓确认",
                        message = confirmMsg,
                        confirmText = MenuV4Theme.tint(COLOR_UP, "确认开仓"),
                        confirmIcon = "warning",
                    )
                    if (ok) {
                        val actRes = doOpenLeverage(
                            player = player,
                            symbol = rec.symbol,
                            side = levSide,
                            leverage = chosenLev,
                            marginMdc = chosenMargin.toLong(),
                            tpPct = if (tpOn) 30 else 0,
                            slPct = if (slOn) 20 else 0,
                            quotedSurchargeBps = quotedSurcharge,
                            expectedGeneration = rec.listingGeneration,
                        )
                        showStockActionToast(player, actRes, "杠杆开仓")
                        menu.send()
                    }
                }
                iconTextButton(
                    text = MenuV4Theme.tint(
                        if (isLongSide) COLOR_UP else COLOR_DOWN,
                        "确认${if (isLongSide) "做多" else "做空"} · ${dock.levMultiplier}x (${formatMdc(dock.levMargin.toLong())} MDC)",
                    ),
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
}

// ==================== 双向杠杆 1 分钟入门教程弹窗 ====================

private suspend fun openLeverageTutorialModal(player: Player, isFirstTime: Boolean = false) {
    val modal = MenuV4(player, layer = MenuV4Layer.CONFIRM) {
        this.title = "双向杠杆 · 1 分钟快速入门"
        this.fillScreen = false
        this.rootAlign = "center"
        ui {
            val ackAct = action("stock_lev_tut_ack") { menu.close() }
            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 600f, compactWidth = 404f, margin = 8f) { _, innerW, _ ->
                if (isFirstTime) {
                    tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.ACCENT, padV = 5f, padH = 9f, cell = { growX(); padBottom(4f) }) {
                        label(
                            MenuV4Theme.tint(MenuV4Theme.ACCENT, "首次开启「双向杠杆」：花 20 秒看懂 4 个核心概念，少交学费！"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f) },
                        )
                    }
                    row()
                }
                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(460f) }) {
                    table(align = "top", cell = { width((innerW - 24f).coerceAtLeast(180f)) }) {
                        defaults { minWidth(0f) }
                        tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = COLOR_UP, padV = 5f, padH = 9f, cell = { growX(); padBottom(4f) }) {
                            label(MenuV4Theme.tint(COLOR_UP, "1. 做多与做空"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(2f) })
                            row()
                            label(
                                "${MenuV4Theme.tint(COLOR_UP, "· 做多（看涨 ↑）")}：${MenuV4Theme.tint(STOCK_TEXT_BODY, "判断会涨——涨了赚，跌了亏。")}\n" +
                                    "${MenuV4Theme.tint(COLOR_DOWN, "· 做空（看跌 ↓）")}：${MenuV4Theme.tint(STOCK_TEXT_BODY, "判断会跌——跌了反而赚，涨了才亏。")}",
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                        tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.INFO, padV = 5f, padH = 9f, cell = { growX(); padBottom(4f) }) {
                            label(MenuV4Theme.tint(MenuV4Theme.INFO, "2. 保证金是什么？"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(2f) })
                            row()
                            label(
                                MenuV4Theme.tint(
                                    STOCK_TEXT_BODY,
                                    "本笔交易押上的本金封顶：投 100 MDC 最多只亏这 100 MDC，逐仓保护，绝不负债、绝不倒扣主钱包。",
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                        tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.WARNING, padV = 5f, padH = 9f, cell = { growX(); padBottom(4f) }) {
                            label(MenuV4Theme.tint(MenuV4Theme.WARNING, "3. 杠杆倍率与爆仓"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(2f) })
                            row()
                            label(
                                MenuV4Theme.tint(
                                    STOCK_TEXT_BODY,
                                    "例：投 100 MDC 开 10 倍做多 = 撬动 1,000 仓位。涨 5% 毛赚 50（税前 +50%）；反向跌约 8.4% 即爆仓归零！倍率越高爆仓价越近，且单笔毛利封顶（2x–20x 封顶 +150%，21x–100x 封顶 +100%，税后足额兑付）。",
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                        tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.SUCCESS, padV = 5f, padH = 9f, cell = { growX(); padBottom(2f) }) {
                            label(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "4. 自动止盈止损、后悔卡与风险警醒"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(2f) })
                            row()
                            label(
                                MenuV4Theme.tint(
                                    STOCK_TEXT_BODY,
                                    "· 建议保持勾选「自动止盈 +30% / 自动止损 -20%」；Plus 及以上套餐爆仓/亏损后 10 分钟内可在「后悔卡中心」查看额度并挽回部分真实净亏。\n" +
                                        "· 提醒：本玩法赔本概率高于盈利，大额亏损与爆仓将全服播报警醒众人；若感觉上头，可随时在「后悔卡中心」开启 2 小时防上头冷静锁。切勿在现实中模仿！",
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                    }
                }
                row()
                iconTextButton(
                    id = "stock_lev_tut_ack",
                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, if (isFirstTime) "我看懂了，进入双向杠杆" else "我知道了，返回下单"),
                    icon = "ok",
                    iconColor = MenuV4Theme.ACCENT,
                    style = "defaultt",
                    action = ackAct,
                    cell = { growX(); height(40f); padTop(5f) },
                )
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout(15.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 玩法与规则说明弹窗 ====================

private suspend fun openStockGuideModal(player: Player, focusSection: String = "guide") {
    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.title = if (focusSection == "pricing") "计价与后悔卡规则" else "赛普罗交易所 · 玩法说明"
        this.fillScreen = false
        this.rootAlign = "center"
        ui {
            val closeAct = action("stock_guide_close") { menu.close() }
            val openLevFromGuideAct = action("stock_guide_open_lev") {
                openLeverageTutorialModal(player, isFirstTime = false)
            }
            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 600f, compactWidth = 404f) { _, innerW, _ ->
                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(460f) }) {
                    table(align = "top", cell = { width((innerW - 24f).coerceAtLeast(180f)) }) {
                        defaults { minWidth(0f) }
                        if (focusSection == "pricing") {
                            tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.EPIC) {
                                label(MenuV4Theme.tint(MenuV4Theme.EPIC, "一、Pro / Ultra 动态身家计价"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(4f) })
                                row()
                                label(
                                    MenuV4Theme.tint(
                                        STOCK_TEXT_BODY,
                                        "· 为平衡大小玩家体验，Pro（门槛 4,000 MDC）按总资产 20% 起（月底 1,500），Ultra（门槛 6,000 MDC）按总资产 1/3 起（月底 2,250）。\n" +
                                            "· 总资产统计包含：主钱包余额 + 模拟盘现金 + 现货持仓市值 + 未平倍率保证金 + 自己发出未领完的活跃红包。\n" +
                                            "· 同档有效期内不可重复买日/周卡；日/周卡可直接升级同档月卡；月卡剩余 ≤ 7 天可顺延续费并刷新后悔次数。",
                                    ),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                            row()
                            tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.ACCENT) {
                                label(MenuV4Theme.tint(MenuV4Theme.ACCENT, "二、三档后悔卡与防套利规则"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(4f) })
                                row()
                                label(
                                    MenuV4Theme.tint(
                                        STOCK_TEXT_BODY,
                                        "· 仅限已结算亏损的双向倍率单，在结算后 10 分钟内于「后悔卡中心」申请；按「本笔亏损 − 近 5 小时正盈利 − 当前未平浮盈」计算真实净亏，且实际返还受原订单所属水池余量封顶。\n" +
                                            "· 周期次数：仅月卡附赠 1 次免费后悔；临时加购为 日卡不支持 / 周卡限 1 张 / 月卡限 2 张（若加购费 ≥ 返还额会自动拦截防亏双倍）。\n" +
                                            "· 分段挽回比例（0~5,000 / 5,001~10,000 / 10,000+）：\n" +
                                            "  Plus：30% / 10% / 1%（顶 5,000） · 加购 max(350, 本笔亏损 20%)\n" +
                                            "  Pro：60.6% / 18% / 2%（顶 10,000） · 加购 max(1,200, 本笔亏损 45%)\n" +
                                            "  Ultra：91% / 25% / 3%（顶 15,000） · 加购 max(总资产含损 15%, 本笔亏损 75%, 800)\n" +
                                            "· 现货防拆单税：卖出按整仓市值阶梯计税（1% / 2% / 3.5% / 5%），买入向上取整、卖出向下取整，现货按实收印花税及价差结算，不受水池余额限制。",
                                    ),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                        } else {
                            tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.ACCENT) {
                                label(MenuV4Theme.tint(MenuV4Theme.ACCENT, "一、30 秒上手流程"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(4f) })
                                row()
                                label(
                                    MenuV4Theme.tint(
                                        STOCK_TEXT_BODY,
                                        "1. 先在「套餐与资金」把主钱包里的 MDC 转入模拟盘账户（主钱包会自动保留信任等级保级底仓，不怕掉级）。\n" +
                                            "2. 在「行情交易」挑一只标的查看 K 线。全服现货和多空名义敞口只会对下一轮自然涨跌对称缩幅（最多 5%）；不增添反向影线。\n" +
                                            "3. 现货买入免税，等 1 次跳价后即可随时卖出；升级 Go 以上套餐可体验做多/做空双向杠杆。",
                                    ),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                            row()
                            tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.WARNING) {
                                label(MenuV4Theme.tint(MenuV4Theme.WARNING, "二、风险设计、反赌警醒与防上头保护"), style = "outlineLabel", align = "left", cell = { growX(); padBottom(4f) })
                                row()
                                label(
                                    MenuV4Theme.tint(
                                        STOCK_TEXT_BODY,
                                        "· 赔率透明告知：本玩法设计初衷是娱乐与风险警醒——机制上赔本概率高于盈利，行情充满大量不确定性与随机插针，长期参与大概率亏损。\n" +
                                            "· 逐仓保护 & 永不限制离场：杠杆爆仓仅亏光本笔保证金，绝不负债、绝不倒扣主钱包；卖出、平仓与转出回主钱包永不受限。\n" +
                                            "· 反幸存者偏差：全服公屏仅播报单笔大亏与爆仓、永不播报盈利；排行榜默认展示单笔惨案榜。\n" +
                                            "· 防上头冷静锁：在「后悔卡中心」或爆仓弹窗中，可随时自愿开启 2 小时冷静锁（禁止新投入，仍可随时卖出离场）。\n" +
                                            "· 公平休市：PvP、沙盒及无限火力地图期间自动休市（休市期间暂停行情跳动与新买入，仍可随时卖出、平仓与转出现金回主钱包）。",
                                    ),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                            row()
                            tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = COLOR_UP) {
                                label(
                                    MenuV4Theme.tint(
                                        STOCK_TEXT_STRONG,
                                        "郑重警醒：本功能仅供社区娱乐与风险警示，MDC 无任何现实价值且严禁私下交易。请勿在现实生活中模仿高倍杠杆投机或参与任何形式的赌博行为！",
                                    ),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                        }
                    }
                }
                row()
                if (focusSection != "pricing") {
                    table(cell = { growX(); padTop(6f) }) {
                        defaults { height(38f); pad(2f); growX(); uniformX(); minWidth(0f) }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "双向杠杆入门教程"),
                            icon = "book",
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = openLevFromGuideAct,
                        )
                        iconTextButton(
                            text = "知道了",
                            icon = "ok",
                            style = "defaultt",
                            action = closeAct,
                        )
                    }
                } else {
                    iconTextButton(
                        text = "知道了",
                        icon = "ok",
                        style = "defaultt",
                        action = closeAct,
                        cell = { growX(); height(38f); padTop(6f) },
                    )
                }
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout(15.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 常驻「后悔卡中心」与防上头保护 ====================

private fun cycleDisplayLabel(cycleCode: String?): String = when (cycleCode?.trim()?.uppercase(Locale.ROOT)) {
    "DAY" -> "日卡"
    "WEEK" -> "周卡"
    "MONTH" -> "月卡"
    else -> "未开通"
}

private fun regretTierSpecSummary(tier: StockPlanTier): Pair<String, String> = when (tier) {
    StockPlanTier.PLUS -> "0~5,000 挽回 30% · 5,001~10,000 挽回 10% · 10,000+ 挽回 1%（单次封顶 5,000 MDC）" to
        "加购价：max(350 MDC, 本笔亏损 20%)"
    StockPlanTier.PRO -> "0~5,000 挽回 60.6% · 5,001~10,000 挽回 18% · 10,000+ 挽回 2%（单次封顶 10,000 MDC）" to
        "加购价：max(1,200 MDC, 本笔亏损 45%)"
    StockPlanTier.ULTRA -> "0~5,000 挽回 91% · 5,001~10,000 挽回 25% · 10,000+ 挽回 3%（单次封顶 ${formatMdc(tier.regretCapMdc())} MDC）" to
        "加购价：max(总资产含损 15%, 本笔亏损 75%, 800 MDC)"
    else -> "当前档位暂不含后悔卡（升级至 Plus / Pro / Ultra 套餐解锁）" to
        "月卡附赠 1 次免费后悔 · 周卡限加购 1 张 / 月卡限加购 2 张"
}

private suspend fun openRegretCenterModal(
    player: Player,
    onJumpToPlan: suspend () -> Unit,
) {
    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.title = "后悔卡中心 · 防上头保护"
        this.fillScreen = false
        this.rootAlign = "center"
        val ctx = loadPlayerUiContext(player)
        val market = getCachedMarketSnapshot()
        val snap = ctx.snapshot
        val tier = ctx.effectiveTier
        val planCycle = snap?.account?.planCycle ?: "NONE"
        val freeLeft = snap?.account?.freeRegretLeft ?: 0
        val paidUsed = snap?.account?.paidRegretUsed ?: 0
        val paidLimit = if (tier.regretRates != null) tier.effectivePaidRegretLimit(planCycle) else 0
        val water = ctx.pool?.let { poolWaterLevelLabel(market.poolState(it).payoutPoolMdc) }
        val waterLbl = water?.first ?: "未确认"
        val waterCol = water?.second ?: STOCK_TEXT_HINT
        val calmRemSec = if (ctx.authed) cooldownRemainingSeconds(ctx.uid) else 0L
        val lossOrders = snap?.recentSettled.orEmpty()
            .filter { it.kind == "LEVERAGE" && it.realizedPnlMdc < 0L }
            .take(8)

        ui {
            val closeAct = action("stock_reg_hub_close") { menu.close() }
            val jumpPlanAct = action("stock_reg_hub_plan") {
                onJumpToPlan()
                menu.close()
            }
            val calmLockAct = action("stock_reg_hub_calm") {
                if (!ctx.authed) return@action
                val ok = MenuV4.confirm(
                    player = player,
                    title = "开启 2 小时防上头冷静锁",
                    message = "开启后 2 小时内将锁定转入、买入、新开杠杆与订阅套餐，防止冲动追损；期间可随时卖出、平仓和转出现金回主钱包。\n确认立即开启？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.INFO, "开启 2 小时冷静锁"),
                    confirmIcon = "lock",
                )
                if (ok) {
                    activateCalmCooldownLock(ctx.uid, 7_200L)
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.INFO, "已开启 2 小时防上头冷静锁，先回战局放松一下吧！"), 3.2f)
                    menu.send()
                }
            }

            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 640f, compactWidth = 408f, margin = 8f) { _, innerW, _ ->
                pane(id = "stock_reg_hub_pane", style = "smallPane", align = "top", cell = { growX(); maxHeight(490f) }) {
                    table(align = "top", cell = { width((innerW - 24f).coerceAtLeast(180f)) }) {
                        defaults { minWidth(0f) }

                        // 1. 常驻额度与规则概览卡（无论是否刚用过/是否超时，永远清晰可见）
                        tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = tier.colorHex, padV = 8f, padH = 10f, cell = { growX(); padBottom(6f) }) {
                            table(align = "left", cell = { growX(); padBottom(4f) }) {
                                pillTag(
                                    text = MenuV4Theme.tint(tier.colorHex, if (!ctx.authed) "游客" else tier.label),
                                    bgColor = tierBadgeBg(tier),
                                    accentBarColor = tier.colorHex,
                                    padH = 6f,
                                    padV = 1f,
                                    cell = { padRight(6f) },
                                )
                                val cycleHint = if (!ctx.authed) {
                                    "登录后可查看并申请后悔卡"
                                } else if (tier == StockPlanTier.FREE) {
                                    "当前免费体验档 · 暂不含后悔卡"
                                } else {
                                    "当前 ${cycleDisplayLabel(planCycle)} · 剩 ${formatDurationShort(ctx.remainingPlanSeconds)}"
                                }
                                label(MenuV4Theme.tint(STOCK_TEXT_STRONG, cycleHint), align = "left", cell = { growX(); minWidth(0f) })
                                label(
                                    "${MenuV4Theme.tint(STOCK_TEXT_HINT, ctx.pool?.label ?: "结算水池")} ${MenuV4Theme.tint(waterCol, waterLbl)}",
                                    align = "right",
                                    cell = { padLeft(6f) },
                                )
                            }
                            row()
                            if (ctx.authed && tier.regretRates != null) {
                                val paidTxt = if (paidLimit <= 0) {
                                    MenuV4Theme.tint(MenuV4Theme.WARNING, "日卡不支持加购（周卡 1 张 / 月卡 2 张）")
                                } else {
                                    val leftPaid = (paidLimit - paidUsed).coerceAtLeast(0)
                                    val c = if (leftPaid > 0) MenuV4Theme.ACCENT else MenuV4Theme.WARNING
                                    MenuV4Theme.tint(c, "本周期加购剩余 $leftPaid / $paidLimit 张")
                                }
                                label(
                                    "${MenuV4Theme.tint(STOCK_TEXT_HINT, "月卡免费次数")} ${MenuV4Theme.tint(if (freeLeft > 0) MenuV4Theme.SUCCESS else STOCK_TEXT_BODY, "$freeLeft 次")}  ·  $paidTxt",
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f); padBottom(3f) },
                                )
                                row()
                            }
                            val (curveDesc, priceDesc) = regretTierSpecSummary(tier)
                            label(
                                "${MenuV4Theme.tint(STOCK_TEXT_BODY, curveDesc)}\n" +
                                    "${MenuV4Theme.tint(STOCK_TEXT_HINT, "$priceDesc · 结算后 ${regretWindowSeconds / 60} 分钟内有效 · 需扣除近 5h 正盈利与当前浮盈，并受原订单水池封顶。")}",
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                            if (ctx.authed && (tier.regretRates == null || paidLimit <= 0)) {
                                row()
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, if (tier.regretRates == null) "前往升级 Plus / Pro / Ultra 套餐" else "升级周卡 / 月卡解锁加购额度"),
                                    icon = "star",
                                    iconColor = MenuV4Theme.ACCENT,
                                    style = "flatBordert",
                                    action = jumpPlanAct,
                                    cell = { height(32f); padTop(5f); align("left") },
                                )
                            }
                        }
                        row()

                        // 2. 近期杠杆亏损单挽回台（始终列出最近 8 笔杠杆亏损单，明确展示可申请按钮或不可用原因）
                        accentGroupHeading("近期杠杆亏损单挽回台 (近 ${lossOrders.size} 笔)", accentColor = MenuV4Theme.ACCENT)
                        row()
                        if (!ctx.authed) {
                            tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                label(MenuV4Theme.tint(STOCK_TEXT_HINT, "游客模式不可申请后悔卡，请先使用 /login 登录正式账号。"), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                            }
                            row()
                        } else if (lossOrders.isEmpty()) {
                            tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                label(
                                    MenuV4Theme.tint(STOCK_TEXT_HINT, "近期暂无杠杆亏损记录。触发爆仓、止损或亏损平仓后 10 分钟内可在此一键免费挽回或加购后悔卡。"),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                            row()
                        } else {
                            for (pos in lossOrders) {
                                val spec = resolveSymbolSpec(pos.symbol)
                                val (stLabel, stColor) = positionStatusLabel(pos.status)
                                val regret = previewRegretCard(ctx, pos)
                                val sideStr = if (pos.side.equals("SHORT", ignoreCase = true)) "做空" else "做多"
                                val timeStr = formatRelativeTime(pos.settledAt ?: pos.createdAt)
                                val plateBg = when {
                                    regret.eligible -> STOCK_BG_ALERT_GOLD
                                    pos.regretUsed -> STOCK_BG_HOLDING
                                    else -> STOCK_BG_SURFACE
                                }
                                val barCol = when {
                                    regret.eligible -> MenuV4Theme.ACCENT
                                    pos.regretUsed -> MenuV4Theme.SUCCESS
                                    else -> STOCK_BORDER_HAIRLINE
                                }
                                tintedPlate(bgColor = plateBg, accentBarColor = barCol, padV = 6f, padH = 9f, cell = { growX(); padBottom(4f) }) {
                                    stockSpriteSocket(
                                        sprite = spec?.sprite ?: MenuV4Theme.itemSprite("titanium"),
                                        placeholder = spec?.fallbackSprite ?: "star",
                                        boxSize = 30f,
                                        iconSize = 20f,
                                        cell = { size(30f); padRight(8f); align("center") },
                                    )
                                    table(align = "left", cell = { growX(); minWidth(0f) }) {
                                        label(
                                            "${MenuV4Theme.tint(STOCK_TEXT_STRONG, spec?.name ?: pos.symbol)} " +
                                                "${MenuV4Theme.tint(stColor, "${pos.leverage}x $sideStr · $stLabel · ${pos.pool.label}")}  ·  " +
                                                "${MenuV4Theme.tint(COLOR_DOWN, "-${formatMdc(abs(pos.realizedPnlMdc))} MDC")}  " +
                                                "${MenuV4Theme.tint(STOCK_TEXT_HINT, timeStr)}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        row()
                                        if (pos.regretUsed) {
                                            label(
                                                MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已挽回 +${formatMdc(pos.regretRefundMdc)} MDC（每笔订单限用 1 次）"),
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f); padTop(2f) },
                                            )
                                        } else if (regret.eligible) {
                                            val applyAct = action("reg_hub_apply_${pos.id}") {
                                                val msg = buildString {
                                                    append("确认对 ").append(MenuV4Theme.tint(MenuV4Theme.ACCENT, "${spec?.name ?: pos.symbol} ${pos.leverage}x $sideStr")).append(" 使用后悔卡？\n")
                                                    append("可挽回：").append(MenuV4Theme.tint(MenuV4Theme.ACCENT, "+${formatMdc(regret.refundMdc)} MDC")).append('\n')
                                                    append(regret.reason)
                                                }
                                                val ok = MenuV4.confirm(
                                                    player = player,
                                                    title = "确认使用后悔卡",
                                                    message = msg,
                                                    confirmText = MenuV4Theme.tint(MenuV4Theme.ACCENT, "立即挽回"),
                                                    confirmIcon = "undo",
                                                )
                                                if (ok) {
                                                    val res = doApplyRegretCard(
                                                        player = player,
                                                        positionId = pos.id,
                                                        expectedCardPriceMdc = if (regret.usePaidCard) regret.cardPriceMdc else null,
                                                    )
                                                    showStockActionToast(player, res, "申请后悔卡")
                                                    menu.send()
                                                }
                                            }
                                            val btnText = if (regret.usePaidCard) {
                                                "加购后悔卡（扣 ${formatMdc(regret.cardPriceMdc)} → 挽回 +${formatMdc(regret.refundMdc)} MDC · 剩 ${formatDurationShort(regret.remainingWindowSec)}）"
                                            } else {
                                                "免费挽回 +${formatMdc(regret.refundMdc)} MDC（剩余窗口 ${formatDurationShort(regret.remainingWindowSec)}）"
                                            }
                                            iconTextButton(
                                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, btnText),
                                                icon = "undo",
                                                iconColor = MenuV4Theme.ACCENT,
                                                style = "flatBordert",
                                                action = applyAct,
                                                cell = { height(32f); padTop(4f); align("left") },
                                            )
                                        } else {
                                            val winSuffix = if (regret.remainingWindowSec > 0L) " · 窗口剩 ${formatDurationShort(regret.remainingWindowSec)}" else ""
                                            label(
                                                MenuV4Theme.tint(STOCK_TEXT_HINT, "不可申请：${regret.reason}$winSuffix"),
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f); padTop(2f) },
                                            )
                                        }
                                    }
                                }
                                row()
                            }
                        }

                        // 3. 自愿「2 小时防上头冷静锁」保护卡
                        tintedPlate(bgColor = STOCK_BG_HOLDING, accentBarColor = MenuV4Theme.INFO, padV = 7f, padH = 10f, cell = { growX(); padTop(2f) }) {
                            table(align = "left", cell = { growX() }) {
                                table(align = "left", cell = { growX(); minWidth(0f); padRight(8f) }) {
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.INFO, "防上头冷静锁（自愿保护）"),
                                        style = "outlineLabel",
                                        align = "left",
                                        cell = { growX(); padBottom(2f) },
                                    )
                                    row()
                                    val calmDesc = if (calmRemSec > 0L) {
                                        "冷静锁生效中（剩余 ${formatDurationShort(calmRemSec)}）：暂停买入/开新仓/转入/订阅，随时可卖出、平仓或转出。"
                                    } else {
                                        "觉得心态受影响或想强制收手？开启后 2 小时内锁定所有新投入，仍可随时卖出离场。"
                                    }
                                    label(MenuV4Theme.tint(STOCK_TEXT_BODY, calmDesc), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                                if (ctx.authed && calmRemSec <= 0L) {
                                    iconTextButton(
                                        id = "stock_reg_hub_calm_btn",
                                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "开启 2h 锁"),
                                        icon = "lock",
                                        iconColor = MenuV4Theme.INFO,
                                        style = "flatBordert",
                                        action = calmLockAct,
                                        cell = { height(34f); width(112f) },
                                    )
                                }
                            }
                        }
                    }
                }
                row()
                iconTextButton(
                    id = "stock_reg_hub_close",
                    text = "返回交易所",
                    icon = "ok",
                    style = "defaultt",
                    action = closeAct,
                    cell = { growX(); height(38f); padTop(6f) },
                )
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout(15.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 爆仓震撼结算弹窗 ====================

private suspend fun openLiquidationAlertModal(
    player: Player,
    notice: MdtStorage.StockV2SettlementNotice,
    ctx: StockV2PlayerUiContext,
) {
    val spec = resolveSymbolSpec(notice.symbol)
    val displayName = spec?.name ?: notice.symbol
    val sideText = if (notice.side.equals("SHORT", ignoreCase = true)) "做空" else "做多"
    val posRecord = ctx.snapshot?.recentSettled?.firstOrNull { it.id == notice.positionId }
    val regret = if (posRecord != null) previewRegretCard(ctx, posRecord) else null

    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.title = "强制平仓警示"
        this.fillScreen = false
        this.rootAlign = "center"
        ui {
            val closeAct = action("stock_liq_ack") { menu.close() }
            val calmLockAct = action("stock_liq_calm") {
                if (ctx.authed) {
                    activateCalmCooldownLock(ctx.uid, 7_200L)
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.INFO, "已开启 2 小时防上头冷静锁，先回对局放松一下吧！"), 3.2f)
                }
                menu.close()
            }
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
                    val res = doApplyRegretCard(player, notice.positionId, expectedCardPriceMdc = if (p.usePaidCard) p.cardPriceMdc else null)
                    showStockActionToast(player, res)
                    if (res.ok) menu.close()
                }
            }
            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 480f, compactWidth = 396f, margin = 10f) { _, _, _ ->
                tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.DANGER, padV = 10f, padH = 12f, align = "center", cell = { growX(); padBottom(8f) }) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.DANGER, "你的 ${notice.leverage}x $sideText 仓位已触发强制平仓"),
                        style = "outlineLabel",
                        align = "center",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                    row()
                    val candleLine = if (notice.candleOpenMilli > 0L || notice.candleHighMilli > 0L) {
                        val isShort = notice.side.equals("SHORT", ignoreCase = true)
                        val extremeLbl = if (isShort) "盘中冲高 ${formatPrice(notice.candleHighMilli)}" else "盘中下探 ${formatPrice(notice.candleLowMilli)}"
                        val washoutTag = if ((!isShort && notice.candleCloseMilli > notice.candleOpenMilli) ||
                            (isShort && notice.candleCloseMilli < notice.candleOpenMilli)
                        ) "（触发盘中双向插针洗盘）" else ""
                        "\n${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "本轮 K 线")} 开 ${formatPrice(notice.candleOpenMilli)} / 收 ${formatPrice(notice.candleCloseMilli)} · " +
                            "${MenuV4Theme.tint(MenuV4Theme.WARNING, "$extremeLbl$washoutTag")}"
                    } else ""
                    label(
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "$displayName (${notice.symbol})")}\n" +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "开仓价")} ${formatPrice(notice.entryPriceMilli)}  →  " +
                            "${MenuV4Theme.tint(MenuV4Theme.DANGER, "强平线 ${formatPrice(notice.closePriceMilli)}")}" +
                            candleLine + "\n" +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "本笔损失")} ${MenuV4Theme.tint(MenuV4Theme.DANGER, "-${formatMdc(abs(notice.realizedPnlMdc))} MDC")}  " +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "(逐仓零穿仓保护)")}",
                        align = "center",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                    row()
                    label(
                        MenuV4Theme.tint(
                            MenuV4Theme.TEXT_SECONDARY,
                            "高倍仓位在随机插针面前极易归零，本系统机制赔本概率本就高于盈利，旨在以虚拟亏损替你提前排雷。请切勿上头追损，现实中更切勿碰高倍合约或赌博！",
                        ),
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
                        cell = { growX(); height(44f); padBottom(4f) },
                    )
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${regret.reason} · 剩余窗口 ${formatDurationShort(regret.remainingWindowSec)}"),
                        align = "center",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(6f) },
                    )
                }
                if (ctx.authed && cooldownRemainingSeconds(ctx.uid) <= 0L) {
                    row()
                    iconTextButton(
                        id = "stock_liq_calm_btn",
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "开启 2 小时防上头冷静锁（暂停买入/开新仓）"),
                        icon = "lock",
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        action = calmLockAct,
                        cell = { growX(); height(38f); padBottom(5f) },
                    )
                }
                row()
                iconTextButton(
                    id = "stock_liq_ack_btn",
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "先缓一缓，返回界面"),
                    icon = "ok",
                    style = "flatBordert",
                    action = closeAct,
                    cell = { growX(); height(40f) },
                )
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout(15.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 移动端个股详情与下单弹窗 ====================

private suspend fun openSymbolDetailModal(
    player: Player,
    symbol: String,
    dock: StockTradeDockState = StockTradeDockState(),
    onJumpToPlan: suspend () -> Unit,
    onJumpToHoldings: suspend () -> Unit = {},
) {
    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.fillScreen = false
        this.rootAlign = "center"
        val market = getCachedMarketSnapshot()
        val rec = market.symbols.firstOrNull { it.symbol.equals(symbol, ignoreCase = true) }
        val spec = resolveSymbolSpec(symbol, market)
        if (rec == null) {
            this.title = "标的详情"
            ui {
                stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 440f, compactWidth = 380f) { _, _, _ ->
                    emptyState("未找到标的 $symbol")
                }
            }
            return@MenuV4
        }
        val ctx = loadPlayerUiContext(player)
        this.title = "${rec.name} (${rec.symbol})"
        ui {
            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 600f, compactWidth = 408f, margin = 8f) { isCompact, innerWidth, _ ->
                val paneContentW = (innerWidth - 24f).coerceAtLeast(180f)
                val body: UiContainerScope.() -> Unit = {
                    renderSymbolTradePanel(
                        player = player,
                        menu = menu,
                        rec = rec,
                        spec = spec,
                        market = market,
                        ctx = ctx,
                        dock = dock,
                        isCompact = isCompact,
                        onJumpToPlan = onJumpToPlan,
                        onJumpToHoldings = onJumpToHoldings,
                        onCloseModalIfAny = { menu.close() },
                    )
                }
                if (menu.isMobileLayoutActiveNow) {
                    table(align = "top", cell = { width(paneContentW) }) {
                        defaults { minWidth(0f) }
                        body()
                    }
                } else {
                    pane(id = "stock_dtl_pane", style = "smallPane", align = "top", cell = { growX(); maxHeight(520f) }) {
                        table(align = "top", cell = { width(paneContentW) }) {
                            defaults { minWidth(0f) }
                            body()
                        }
                    }
                }
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout(15.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 核心 4 级操盘台（运维指标 + 手绘行情调试 + 上市退市 + 新增股票） ====================

private suspend fun askAdminText(
    player: Player,
    title: String,
    message: String,
    default: String = "",
    limit: Int = 24,
): String? = with(textInput) {
    textInput(player, title, message, default = default, lengthLimit = limit, timeoutMillis = 90_000)
}?.trim()?.takeIf { it.isNotEmpty() }

private suspend fun openAdminAddSymbolModal(
    player: Player,
    onCreated: (String) -> Unit,
) {
    if (!isCoreStockAdmin(player)) {
        MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.DANGER, "仅核心 4 级管理员可新增股票"), 3.5f)
        return
    }
    var draftCode = ""
    var draftName = ""
    var draftPriceRaw = "50"
    var draftTier = StockPlanTier.FREE

    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.title = "核心 4 级 · 发行新股票"
        this.fillScreen = false
        this.rootAlign = "center"
        val market = getCachedMarketSnapshot()
        val currentCount = market.symbols.size
        val parsedPriceMilli = parseBasePriceMilli(draftPriceRaw)
        val previewUpperMilli = parsedPriceMilli?.let { StockV2DebtRisk.priceBounds(it).high }

        ui {
            val editCodeAct = action("stock_add_code") {
                val input = askAdminText(
                    player,
                    title = "输入股票代码",
                    message = "2–8 位大写字母或数字，且以字母开头（如 SILC、COAL、NEW1）：",
                    default = draftCode,
                    limit = 8,
                )
                if (input != null) draftCode = input.uppercase(Locale.ROOT)
                menu.send()
            }
            val editNameAct = action("stock_add_name") {
                val input = askAdminText(
                    player,
                    title = "输入股票名称",
                    message = "1–16 字中文或英文名称（不能含 [ ] 色标符号，如 硅晶科技）：",
                    default = draftName,
                    limit = 16,
                )
                if (input != null) draftName = input
                menu.send()
            }
            val editPriceAct = action("stock_add_price") {
                val input = askAdminText(
                    player,
                    title = "输入发行价 (MDC)",
                    message = "范围 1.00 ~ 10000.00 MDC（支持小数，如 50 或 88.5）：",
                    default = draftPriceRaw,
                    limit = 12,
                )
                if (input != null) draftPriceRaw = input
                menu.send()
            }
            val submitAct = action("stock_add_submit") {
                val code = draftCode.trim().uppercase(Locale.ROOT)
                val name = draftName.trim()
                val priceMilli = parseBasePriceMilli(draftPriceRaw)
                if (code.isEmpty() || name.isEmpty() || priceMilli == null) {
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.WARNING, "请先填妥代码、名称与合法发行价"), 3.0f)
                    menu.send()
                    return@action
                }
                val ok = MenuV4.confirm(
                    player = player,
                    title = "确认发行新股上市",
                    message = "代码：$code\n名称：$name\n发行价：${formatPrice(priceMilli)} MDC\n准入档位：${draftTier.label}\n确认后该股票将立即入库并开放全服交易。",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认发行上市"),
                    confirmIcon = "ok",
                )
                if (ok) {
                    val res = doAdminAddSymbol(player, code, name, draftPriceRaw, draftTier.code)
                    showStockActionToast(player, res)
                    if (res.ok) {
                        onCreated(code)
                        menu.close()
                    } else {
                        menu.send()
                    }
                }
            }

            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 540f, compactWidth = 396f, margin = 10f) { _, _, _ ->
                tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.INFO, padV = 6f, padH = 9f, cell = { growX(); padBottom(6f) }) {
                    val priceDesc = if (parsedPriceMilli != null && previewUpperMilli != null) {
                        "${formatPrice(parsedPriceMilli)} MDC（波幅上限 ${formatPrice(previewUpperMilli)}）"
                    } else {
                        MenuV4Theme.tint(MenuV4Theme.DANGER, "无效价格：$draftPriceRaw")
                    }
                    label(
                        "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "新股预览")}  ·  当前标的数 $currentCount/${MdtStorage.STOCK_V2_MAX_SYMBOLS}\n" +
                            "代码：${if (draftCode.isBlank()) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未填写") else MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, draftCode)}  ·  " +
                            "名称：${if (draftName.isBlank()) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未填写") else MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, draftName)}\n" +
                            "发行价：$priceDesc  ·  档位：${MenuV4Theme.tint(draftTier.colorHex, draftTier.label)}",
                        align = "left",
                        wrap = true,
                        cell = { growX(); minWidth(0f) },
                    )
                }
                row()
                table(cell = { growX(); padBottom(5f) }) {
                    defaults { height(36f); pad(2f); growX(); uniformX(); minWidth(0f) }
                    button(
                        text = if (draftCode.isBlank()) "设置代码" else "代码: $draftCode",
                        style = "flatBordert",
                        id = "stock_add_code",
                        action = editCodeAct,
                    )
                    button(
                        text = if (draftName.isBlank()) "设置名称" else "名称: ${draftName.take(8)}",
                        style = "flatBordert",
                        id = "stock_add_name",
                        action = editNameAct,
                    )
                    button(
                        text = "发行价: $draftPriceRaw",
                        style = "flatBordert",
                        id = "stock_add_price",
                        action = editPriceAct,
                    )
                }
                row()
                label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "快捷发行价 (MDC)"), align = "left", cell = { growX(); padBottom(2f) })
                row()
                table(cell = { growX(); padBottom(5f) }) {
                    defaults { height(30f); pad(2f); growX(); uniformX(); minWidth(0f) }
                    for (preset in listOf("10", "50", "100", "250", "500")) {
                        val sel = draftPriceRaw.trim() == preset
                        button(
                            text = if (sel) MenuV4Theme.tint(MenuV4Theme.ACCENT, preset) else preset,
                            style = "flatTogglet",
                            checked = sel,
                            id = "stock_add_p_$preset",
                            action = action("stock_add_p_$preset") {
                                draftPriceRaw = preset
                                menu.send()
                            },
                        )
                    }
                }
                row()
                label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "准入会员档位（同时决定波动风格与持仓上限）"), align = "left", cell = { growX(); padBottom(2f) })
                row()
                table(cell = { growX(); padBottom(8f) }) {
                    defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                    for (t in StockPlanTier.values()) {
                        val sel = draftTier == t
                        button(
                            text = if (sel) MenuV4Theme.tint(t.colorHex, t.code) else t.code,
                            style = "flatTogglet",
                            checked = sel,
                            id = "stock_add_tier_${t.code}",
                            action = action("stock_add_tier_${t.code}") {
                                draftTier = t
                                menu.send()
                            },
                        )
                    }
                }
                row()
                table(cell = { growX() }) {
                    defaults { height(38f); pad(2f); growX(); uniformX(); minWidth(0f) }
                    iconTextButton(
                        MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认发行上市"),
                        icon = "ok",
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        disabled = draftCode.isBlank() || draftName.isBlank() || parsedPriceMilli == null || currentCount >= MdtStorage.STOCK_V2_MAX_SYMBOLS,
                        id = "stock_add_submit",
                        action = submitAct,
                    )
                }
            }
        }
    }
    trackStockMenu(modal)
    try {
        modal.send().awaitWithTimeout(10.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

private suspend fun openAdminDebugModal(player: Player) {
    if (!isCoreStockAdmin(player)) {
        MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.DANGER, "仅核心 4 级管理员可打开操盘台"), 3.5f)
        return
    }
    var selectedSymbol = orderedMarketSymbols(getCachedMarketSnapshot()).firstOrNull()?.symbol ?: "TI00"
    val modal = MenuV4(player, layer = MenuV4Layer.MODAL) {
        this.title = "核心 4 级 · 交易所操盘台"
        this.fillScreen = false
        this.rootAlign = "center"
        val market = getCachedMarketSnapshot()
        val orderedSymbols = orderedMarketSymbols(market)
        val rec = orderedSymbols.firstOrNull { it.symbol == selectedSymbol } ?: orderedSymbols.firstOrNull()
        val status = currentMarketStatus()
        val poolSummary = MdtStorage.StockPool.values().joinToString("\n") { describeStockPool(market, it) }
        val roundMin = (effectiveRoundProgressMillis() / 60_000L).toInt().coerceAtLeast(0)
        val targetRoundMin = effectiveRoundMinutes.coerceAtLeast(1)

        ui {
            val appendAct: (String, String) -> MenuV4Action = { id, tok ->
                action(id) {
                    val sym = rec?.symbol ?: return@action
                    val res = doAdminDrawAppend(player, sym, tok, rec.listingGeneration)
                    showStockActionToast(player, res)
                    menu.send()
                }
            }
            val stepAct = action("stock_dbg_step") {
                val res = doAdminStep(player, 1)
                showStockActionToast(player, res)
                menu.send()
            }
            val eventAct = action("stock_dbg_event") {
                val sym = rec?.symbol ?: return@action
                val res = doAdminTriggerEvent(player, sym, rec.listingGeneration)
                showStockActionToast(player, res)
                menu.send()
            }
            val popAct = action("stock_dbg_pop") {
                val sym = rec?.symbol ?: return@action
                val res = doAdminDrawPopLast(player, sym, rec.listingGeneration)
                showStockActionToast(player, res)
                menu.send()
            }
            val clearSymAct = action("stock_dbg_clear") {
                val sym = rec?.symbol ?: return@action
                val res = doAdminDrawClear(player, sym, rec.listingGeneration)
                showStockActionToast(player, res)
                menu.send()
            }
            val clearAllAct = action("stock_dbg_clearall") {
                val quoted = market.symbols.associate { it.symbol to it.listingGeneration }
                val ok = MenuV4.confirm(player, "清空全部队列", "确认清空当前各标的的手绘待走队列？如有重新上市，本操作取消。")
                if (ok) {
                    val res = doAdminDrawClear(player, null, expectedAllGenerations = quoted)
                    showStockActionToast(player, res)
                    menu.send()
                }
            }
            val delistAct = action("stock_dbg_delist") {
                val cur = rec ?: return@action
                val ok = MenuV4.confirm(
                    player = player,
                    title = "确认立即退市",
                    message = "确认将 ${cur.name} (${cur.symbol}) 立即归零退市？\n此操作会立刻作废该股全服现货（本金不退），并按归零结算全部未平杠杆单，其他标的不受影响。",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "立即归零退市"),
                    confirmIcon = "warning",
                )
                if (ok) {
                    val res = doAdminDelist(player, cur.symbol, cur.listingGeneration)
                    showStockActionToast(player, res)
                    menu.send()
                }
            }
            val relistAct = action("stock_dbg_relist") {
                val cur = rec ?: return@action
                val ok = MenuV4.confirm(
                    player = player,
                    title = "确认立即上市",
                    message = "确认跳过 30 分钟冷却，立即让 ${cur.name} (${cur.symbol}) 按发行价 ${formatPrice(cur.basePriceMilli)} 重新上市？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "立即重新上市"),
                    confirmIcon = "ok",
                )
                if (ok) {
                    val res = doAdminRelist(player, cur.symbol, cur.listingGeneration)
                    showStockActionToast(player, res)
                    menu.send()
                }
            }
            val addSymbolAct = action("stock_dbg_add_symbol") {
                openAdminAddSymbolModal(player) { createdCode ->
                    selectedSymbol = createdCode
                }
                if (!menu.isClosed) menu.send()
            }

            stockResponsiveModal(isMobile = menu.isMobileLayoutActiveNow, desktopWidth = 660f, compactWidth = 408f, margin = 10f) { isCompact, innerWidth, _ ->
                val paneContentW = (innerWidth - 26f).coerceAtLeast(180f)
                // 管理员专属后端运维仪表条（不再暴露给普通玩家顶栏）
                tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.INFO, padV = 5f, padH = 9f, cell = { growX(); padBottom(5f) }) {
                    label(
                        "$poolSummary\n设置余额：/stockadmin poolset；调整回水：/stockadmin poolratio  ·  " +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "活跃倍率单")} ${market.openLeverageCount}  ·  " +
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "有效局")} $roundMin/${targetRoundMin}m",
                        align = "left",
                        wrap = true,
                        cell = { growX(); minWidth(0f) },
                    )
                }
                row()
                val curSym = rec?.symbol ?: selectedSymbol
                for (chunk in orderedSymbols.chunked(4)) {
                    table(cell = { growX(); padBottom(3f) }) {
                        defaults { height(30f); pad(2f); growX(); uniformX(); minWidth(0f) }
                        for (sp in chunk) {
                            val sel = sp.symbol == curSym
                            val labelText = when {
                                sel -> MenuV4Theme.tint(MenuV4Theme.ACCENT, sp.symbol)
                                sp.lastPriceMilli == 0L -> MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${sp.symbol}·退")
                                else -> sp.symbol
                            }
                            button(
                                id = "stock_dbg_sym_${sp.symbol}",
                                text = labelText,
                                style = "flatTogglet",
                                checked = sel,
                                action = action("stock_dbg_pick_${sp.symbol}") {
                                    selectedSymbol = sp.symbol
                                    menu.send()
                                },
                            )
                        }
                    }
                    row()
                }
                if (rec == null) {
                    emptyState("暂无标的快照")
                } else {
                    val history = parseBarsCompact(rec.barsCompact)
                    val queue = parseDrawQueueCompact(rec.drawQueueCompact)
                    val pendingBars = simulatePendingBars(rec.lastPriceMilli, market.state.pulseSeq, queue, rec.basePriceMilli)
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
                            fallbackPriceMilli = rec.lastPriceMilli,
                            currentPriceMilli = pendingBars.lastOrNull()?.closeMilli ?: rec.lastPriceMilli,
                            maxBars = if (isCompact) 12 else 18,
                            chartHeight = if (isCompact) 94f else 124f,
                        )
                        row()
                        tintedPlate(bgColor = STOCK_BG_SURFACE, accentBarColor = MenuV4Theme.ACCENT, padV = 5f, padH = 8f, cell = { growX(); padTop(4f); padBottom(6f) }) {
                            val queueText = if (rec.lastPriceMilli == 0L) "${formatRelistCooldown(rec.delistedAt)}；冷却期间不能预设行情，可直接点击下方「立即上市」" else if (queue.isEmpty()) "空（按自然随机引擎推进）" else queue.joinToString(" → ") { it.displayLabel() }
                            label(
                                "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "待走队列 (${queue.size}/$MAX_DRAW_QUEUE)")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, queueText)}",
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f) },
                            )
                        }
                        row()
                        table(cell = { growX(); padBottom(4f) }) {
                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            button(MenuV4Theme.tint(COLOR_UP, "小涨+2%"), style = "flatBordert", id = "stock_dbg_up2", disabled = rec.lastPriceMilli == 0L, action = appendAct("stock_dbg_up2", "pct:+200"))
                            button(MenuV4Theme.tint(COLOR_UP, "大涨+6%"), style = "flatBordert", id = "stock_dbg_up6", disabled = rec.lastPriceMilli == 0L, action = appendAct("stock_dbg_up6", "pct:+600"))
                            button(MenuV4Theme.tint(COLOR_UP, "暴拉+12%"), style = "flatBordert", id = "stock_dbg_up12", disabled = rec.lastPriceMilli == 0L, action = appendAct("stock_dbg_up12", "pct:+1200"))
                        }
                        row()
                        table(cell = { growX(); padBottom(6f) }) {
                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            button(MenuV4Theme.tint(COLOR_DOWN, "小跌-2%"), style = "flatBordert", id = "stock_dbg_dn2", disabled = rec.lastPriceMilli == 0L, action = appendAct("stock_dbg_dn2", "pct:-200"))
                            button(MenuV4Theme.tint(COLOR_DOWN, "跳水-6%"), style = "flatBordert", id = "stock_dbg_dn6", disabled = rec.lastPriceMilli == 0L, action = appendAct("stock_dbg_dn6", "pct:-600"))
                            button(MenuV4Theme.tint(COLOR_DOWN, "插针-12%"), style = "flatBordert", id = "stock_dbg_spike12", disabled = rec.lastPriceMilli == 0L, action = appendAct("stock_dbg_spike12", "pct:-1200s"))
                        }
                        row()
                        table(cell = { growX(); padBottom(3f) }) {
                            defaults { height(36f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "立即步进"), icon = "play", iconColor = MenuV4Theme.SUCCESS, style = "defaultt", id = "stock_dbg_step", action = stepAct)
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.INFO, "触发本股事件"), icon = "star", iconColor = MenuV4Theme.INFO, style = "flatBordert", id = "stock_dbg_event", disabled = rec.lastPriceMilli == 0L, action = eventAct)
                            iconTextButton("撤销末根", icon = "undo", style = "flatBordert", disabled = rec.lastPriceMilli == 0L || queue.isEmpty(), id = "stock_dbg_pop", action = popAct)
                        }
                        row()
                        table(cell = { growX(); padBottom(3f) }) {
                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            iconTextButton("清空本股", icon = "trash", style = "flatBordert", disabled = queue.isEmpty(), id = "stock_dbg_clear", action = clearSymAct)
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.DANGER, "清空全部"), icon = "trash", iconColor = MenuV4Theme.DANGER, style = "flatBordert", id = "stock_dbg_clearall", action = clearAllAct)
                        }
                        row()
                        table(cell = { growX() }) {
                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.DANGER, "立即退市"), icon = "warning", iconColor = MenuV4Theme.DANGER, style = "flatBordert", disabled = rec.lastPriceMilli == 0L, id = "stock_dbg_delist", action = delistAct)
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "立即上市"), icon = "ok", iconColor = MenuV4Theme.SUCCESS, style = "flatBordert", disabled = rec.lastPriceMilli > 0L, id = "stock_dbg_relist", action = relistAct)
                            iconTextButton(MenuV4Theme.tint(MenuV4Theme.ACCENT, "新增股票"), icon = "add", iconColor = MenuV4Theme.ACCENT, style = "flatBordert", disabled = orderedSymbols.size >= MdtStorage.STOCK_V2_MAX_SYMBOLS, id = "stock_dbg_add_symbol", action = addSymbolAct)
                        }
                    }

                    if (menu.isMobileLayoutActiveNow) {
                        table(align = "top", cell = { width(paneContentW) }) {
                            defaults { minWidth(0f) }
                            bodyBuilder()
                        }
                    } else {
                        pane(id = "stock_dbg_pane", style = "smallPane", align = "top", cell = { growX(); maxHeight(360f) }) {
                            table(align = "top", cell = { width(paneContentW) }) {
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
        modal.send().awaitWithTimeout(15.minutes)
    } finally {
        untrackStockMenu(modal)
    }
}

// ==================== 主界面 4 页签宽屏终端 ====================

suspend fun openStockMarketMenu(player: Player) {
    val initCtx = loadPlayerUiContext(player)
    if (initCtx.authed) {
        val pendingLiq = consumePendingLiquidationAlert(initCtx.uid)
        if (pendingLiq != null) {
            openLiquidationAlertModal(player, pendingLiq, initCtx)
        }
    }

    var activeTab = "market" // market / holdings / plan / board
    var boardSubTab = "loss" // loss / trades / profit（默认展示单笔惨案榜）
    var sortMode = "tier"    // tier / change
    var selectedSymbol = SYMBOL_SPECS.firstOrNull()?.symbol ?: "TI00"
    var autoRefresh = true
    var transferPresetMdc = 100
    var transferDir = "IN"   // IN / OUT
    val tradeDock = StockTradeDockState()

    val menu = MenuV4(player, layer = MenuV4Layer.MAIN) {
        this.title = "赛普罗交易所"
        this.fillScreen = true
        this.rootAlign = "top"

        val market = getCachedMarketSnapshot()
        val ctx = loadPlayerUiContext(player)
        val boards = if (activeTab == "board") loadInternalBoards(12) else null
        val status = currentMarketStatus()
        val isExitOnly = status == MarketStatus.CLOSED_ADMIN
        val isHalted = status == MarketStatus.HALTED_PVP || status == MarketStatus.HALTED_SANDBOX
        val calmRemSec = if (ctx.authed) cooldownRemainingSeconds(ctx.uid) else 0L
        val isCalmLocked = calmRemSec > 0L
        val pulseSeq = market.state.pulseSeq
        val cashMdc = ctx.snapshot?.account?.cashMdc ?: 0L
        val nextPulseSec = secondsUntilNextPulse()
        val pulseMinApprox = (pulseIntervalSeconds / 60).coerceAtLeast(1)
        val pulsePaceDesktop = if (nextPulseSec < 0L) "休市暂停" else "约每 ${pulseMinApprox} 分钟随机跳价"
        val pulsePaceMobile = if (nextPulseSec < 0L) "休市" else "随机跳价"
        val activeHoldCount = (ctx.snapshot?.holdings?.size ?: 0) + (ctx.snapshot?.openPositions?.size ?: 0)

        ui {
            val isMobile = menu.isMobileLayoutActiveNow
            val refreshAct = action("stock_refresh") {
                refreshMarketSnapshot()
                menu.send()
            }
            val toggleAutoAct = action("stock_toggle_auto") {
                autoRefresh = !autoRefresh
                MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.INFO, if (autoRefresh) "已开启实时脉冲自动刷新" else "已暂停自动刷新"), 2.2f)
                menu.send()
            }
            val guideAct = action("stock_open_guide") {
                openStockGuideModal(player, focusSection = "guide")
                if (!menu.isClosed) menu.send()
            }
            val pricingGuideAct = action("stock_open_pricing_guide") {
                openStockGuideModal(player, focusSection = "pricing")
                if (!menu.isClosed) menu.send()
            }
            val openRegretCenterAct = action("stock_open_regret_center") {
                openRegretCenterModal(player, onJumpToPlan = { activeTab = "plan" })
                if (!menu.isClosed) menu.send()
            }
            val activateCalmLockAct = action("stock_activate_calm_lock") {
                if (!ctx.authed) {
                    openStockActionAlertModal(player, "操作失败", "请先使用 /login 登录正式账号。")
                    return@action
                }
                val ok = MenuV4.confirm(
                    player = player,
                    title = "开启 2 小时防上头冷静锁",
                    message = "开启后 2 小时内将禁止转入、买入、开新仓与订阅，帮你避免追损上头；期间随时可卖出、平仓与转出回主钱包。\n确认开启？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.INFO, "开启 2 小时冷静锁"),
                    confirmIcon = "lock",
                )
                if (ok) {
                    activateCalmCooldownLock(ctx.uid, 7_200L)
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.INFO, "已开启 2 小时防上头冷静锁，先回战局放松一下！"), 3.2f)
                    menu.send()
                }
            }
            val adminDebugAct = action("stock_admin_debug") {
                openAdminDebugModal(player)
                if (!menu.isClosed) menu.send()
            }
            val quickIn100Act = action("stock_quick_in_100") {
                val res = doTransferIn(player, 100)
                showStockActionToast(player, res, "资金转入")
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
            val toggleAlertAct = action("stock_toggle_alert") {
                val uid = PlayerData[player].id
                if (alertSubscribedUids.contains(uid)) {
                    alertSubscribedUids.remove(uid)
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "已关闭快讯私发提醒"), 2.5f)
                } else {
                    if (!PlayerData[player].authed || !MdtStorage.isPersistentAccountUid(uid)) {
                        openStockActionAlertModal(player, "订阅失败", "游客模式不可订阅快讯私发，请先使用 /login 登录正式账号。")
                        return@action
                    }
                    if (!ensureStockRiskAgreement(player)) {
                        openStockActionAlertModal(player, "订阅失败", "订阅快讯私发需先同意 18+ 扩展玩法授权协议（/agreement）。")
                        return@action
                    }
                    alertSubscribedUids.add(uid)
                    MenuV4Toast.info(player, MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已开启快讯私发提醒"), 2.5f)
                }
                menu.send()
            }

            // ==================== 清爽精简顶栏（零黑话、零法律墙） ====================
            val headerW = if (isMobile) 404f else 1108f
            val headerInnerW = headerW - (if (isMobile) 12f else 20f)
            table(
                background = MenuV4Theme.SURFACE_TOOLBAR,
                margin = if (isMobile) 6f else 10f,
                cell = { width(headerW); padBottom(6f) },
            ) {
                defaults { minWidth(0f); maxWidth(headerInnerW) }
                // Row 1：品牌名 + 开市状态 + 账户现金 + 轻量操作键
                table(align = "left", cell = { growX(); padBottom(4f) }) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.ACCENT, "赛普罗交易所"),
                        style = "outlineLabel",
                        align = "left",
                        cell = { padRight(8f) },
                    )
                    pillTag(
                        text = MenuV4Theme.tint(status.colorHex, "● ${marketStatusCompactLabel(status)}"),
                        bgColor = STOCK_BG_SURFACE,
                        accentBarColor = status.colorHex,
                        padH = 7f,
                        padV = 2f,
                        cell = { padRight(6f) },
                    )
                    if (!isMobile) {
                        label(
                            MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "第 #$pulseSeq 轮 · $pulsePaceDesktop"),
                            align = "left",
                            cell = { padRight(10f) },
                        )
                    }
                    space(growX = true)
                    if (!isMobile) {
                        val tierTag = if (!ctx.authed) "游客" else ctx.effectiveTier.label
                        label(
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现金")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(cashMdc)} MDC")}  ·  ${MenuV4Theme.tint(ctx.effectiveTier.colorHex, tierTag)}",
                            align = "right",
                            cell = { padRight(10f) },
                        )
                        button(
                            text = if (autoRefresh) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "实时: 开") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "实时: 关"),
                            style = "flatBordert",
                            action = toggleAutoAct,
                            cell = { height(30f); padRight(4f); minWidth(74f) },
                        )
                    }
                    if (isMobile) {
                        imageButton(
                            id = "stock_refresh",
                            icon = "refresh",
                            iconSize = 17f,
                            style = "flatBorderi",
                            action = refreshAct,
                            cell = { size(30f); padRight(4f) },
                        )
                        imageButton(
                            id = "stock_top_regret_btn",
                            icon = "undo",
                            iconSize = 17f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBorderi",
                            action = openRegretCenterAct,
                            cell = { size(30f); padRight(4f) },
                        )
                    } else {
                        iconTextButton(
                            id = "stock_refresh",
                            text = "刷新",
                            icon = "refresh",
                            iconSize = 17f,
                            style = "flatBordert",
                            padV = 3f,
                            padH = 7f,
                            action = refreshAct,
                            cell = { height(30f); padRight(4f) },
                        )
                        iconTextButton(
                            id = "stock_top_regret_btn",
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "后悔卡"),
                            icon = "undo",
                            iconSize = 17f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            padV = 3f,
                            padH = 7f,
                            action = openRegretCenterAct,
                            cell = { height(30f); padRight(4f) },
                        )
                    }
                    iconTextButton(
                        id = "stock_guide_btn",
                        text = if (isMobile) "说明" else "玩法说明",
                        icon = "info",
                        iconSize = 17f,
                        style = "flatBordert",
                        padV = 3f,
                        padH = 7f,
                        action = guideAct,
                        cell = { height(30f); padRight(if (ctx.isCoreAdmin) 4f else 0f) },
                    )
                    if (ctx.isCoreAdmin) {
                        iconTextButton(
                            id = "stock_admin_debug",
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, if (isMobile) "操盘" else "4级操盘台"),
                            icon = "settings",
                            iconSize = 17f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            padV = 3f,
                            padH = 7f,
                            action = adminDebugAct,
                            cell = { height(30f) },
                        )
                    }
                }
                if (isMobile) {
                    row()
                    val tierTag = if (!ctx.authed) "游客只读" else if (ctx.effectiveTier == StockPlanTier.FREE) "Free" else "${ctx.effectiveTier.label} · 剩 ${formatDurationShort(ctx.remainingPlanSeconds)}"
                    label(
                        "${MenuV4Theme.tint(ctx.effectiveTier.colorHex, tierTag)}  ·  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现金")} ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(cashMdc)} MDC")}  ·  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, pulsePaceMobile)}",
                        align = "left",
                        wrap = true,
                        cell = { growX(); minWidth(0f); padBottom(3f) },
                    )
                }
                row()
                // Row 2：4 主页签（手机单行等宽 / 桌面带图标标签） + 右侧简洁今日盈亏
                table(align = "left", cell = { growX() }) {
                    val holdingsTabTitle = if (activeHoldCount > 0) "我的持仓 ($activeHoldCount)" else "我的持仓"
                    val holdingsShortTitle = if (activeHoldCount > 0) "持仓($activeHoldCount)" else "持仓"
                    val tabItems = listOf(
                        Triple("market", if (isMobile) "行情" else "行情交易", "list"),
                        Triple("holdings", if (isMobile) holdingsShortTitle else holdingsTabTitle, "layers"),
                        Triple("plan", if (isMobile) "套餐" else "套餐与资金", "star"),
                        Triple("board", if (isMobile) "榜单" else "榜单与快讯", "players"),
                    )
                    if (isMobile) {
                        table(cell = { growX() }) {
                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                            for ((key, title, _) in tabItems) {
                                val sel = activeTab == key
                                button(
                                    id = "stock_tab_$key",
                                    text = if (sel) MenuV4Theme.tint(MenuV4Theme.ACCENT, title) else title,
                                    style = "flatTogglet",
                                    checked = sel,
                                    action = action("stock_tab_click_$key") {
                                        activeTab = key
                                        menu.send()
                                    },
                                )
                            }
                        }
                    } else {
                        table(align = "left", cell = { growX() }) {
                            for ((key, title, icon) in tabItems) {
                                val sel = activeTab == key
                                iconTextButton(
                                    id = "stock_tab_$key",
                                    text = if (sel) MenuV4Theme.tint(MenuV4Theme.ACCENT, title) else title,
                                    icon = icon,
                                    iconSize = 17f,
                                    iconColor = if (sel) MenuV4Theme.ACCENT else MenuV4Theme.TEXT_SECONDARY,
                                    style = "flatTogglet",
                                    checked = sel,
                                    padV = 4f,
                                    padH = 10f,
                                    action = action("stock_tab_click_$key") {
                                        activeTab = key
                                        menu.send()
                                    },
                                    cell = { height(36f); padRight(6f) },
                                )
                            }
                            space(growX = true)
                            val rightText = if (!ctx.authed) {
                                MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未登录 · /login 开启交易")
                            } else {
                                val dayPnl = ctx.snapshot?.account?.dayNetProfitMdc ?: 0L
                                val planRem = if (ctx.effectiveTier == StockPlanTier.FREE) "" else " · ${ctx.effectiveTier.label} 剩 ${formatDurationShort(ctx.remainingPlanSeconds)}"
                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "今日盈亏")} ${signedMdcMarkup(dayPnl)} MDC${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, planRem)}"
                            }
                            label(rightText, align = "right", cell = { padLeft(10f) })
                        }
                    }
                }
            }
            row()

            // ==================== 主内容区 ====================
            pane(id = "stock_main_pane", style = "smallPane", align = "top", cell = { grow(); minWidth(0f) }) {
                when (activeTab) {
                    "market" -> {
                        val symbolByCode = market.symbols.associateBy { it.symbol }
                        val ordered = orderedMarketSymbols(market).let { list ->
                            if (sortMode == "change") {
                                list.sortedByDescending { rec ->
                                    if (rec.dayOpenMilli > 0L) (rec.lastPriceMilli - rec.dayOpenMilli).toDouble() / rec.dayOpenMilli else Double.NEGATIVE_INFINITY
                                }
                            } else {
                                list
                            }
                        }
                        val focusedRec = symbolByCode[selectedSymbol] ?: ordered.firstOrNull()
                        if (focusedRec != null) selectedSymbol = focusedRec.symbol
                        val focusedSpec = focusedRec?.let { resolveSymbolSpec(it.symbol, market) }

                        val openActions = ordered.associate { rec ->
                            rec.symbol to action("stock_card_${rec.symbol}") {
                                selectedSymbol = rec.symbol
                                if (isMobile) {
                                    openSymbolDetailModal(
                                        player = player,
                                        symbol = rec.symbol,
                                        dock = tradeDock,
                                        onJumpToPlan = { activeTab = "plan" },
                                        onJumpToHoldings = { activeTab = "holdings" },
                                    )
                                }
                                if (!menu.isClosed) menu.send()
                            }
                        }

                        if (!isMobile) {
                            // 桌面端 1108dp 双屏交易驾驶舱：左 388dp 严密等宽观察表 + 右 708dp 大屏 K 线与交易舱
                            table(align = "top", cell = { width(1108f); padTop(4f) }) {
                                defaults { align("top") }
                                // 左栏：8 股严密等宽列表
                                table(align = "top", cell = { width(388f); growY(); align("top") }) {
                                    if (ctx.authed && ctx.eligible && cashMdc <= 0L && ctx.walletAvailableMdc >= 100L && !isExitOnly &&
                                        ctx.snapshot?.holdings.isNullOrEmpty() && ctx.snapshot?.openPositions.isNullOrEmpty()
                                    ) {
                                        tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.ACCENT, padV = 6f, padH = 8f, cell = { width(388f); padBottom(6f) }) {
                                            label(
                                                MenuV4Theme.tint(MenuV4Theme.ACCENT, "新手首笔：转入 100 MDC 开启交易"),
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f); padRight(6f) },
                                            )
                                            button(
                                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "+100"),
                                                style = "flatBordert",
                                                action = quickIn100Act,
                                                cell = { height(30f); width(60f) },
                                            )
                                        }
                                        row()
                                    }
                                    table(align = "left", cell = { width(388f); padBottom(5f) }) {
                                        label(
                                            MenuV4Theme.tint(STOCK_TEXT_BODY, "自选行情 (${ordered.size})"),
                                            align = "left",
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        button(
                                            text = if (sortMode == "tier") MenuV4Theme.tint(MenuV4Theme.ACCENT, "按档位") else MenuV4Theme.tint(STOCK_TEXT_HINT, "按档位"),
                                            style = "cleart",
                                            action = sortTierAct,
                                            cell = { height(28f); padRight(4f); width(74f) },
                                        )
                                        button(
                                            text = if (sortMode == "change") MenuV4Theme.tint(MenuV4Theme.ACCENT, "按涨跌") else MenuV4Theme.tint(STOCK_TEXT_HINT, "按涨跌"),
                                            style = "cleart",
                                            action = sortChgAct,
                                            cell = { height(28f); width(74f) },
                                        )
                                    }
                                    row()
                                    for (rec in ordered) {
                                        val spec = resolveSymbolSpec(rec.symbol, market)
                                        val reqTier = StockPlanTier.fromCode(rec.tierRequired)
                                        val isSelected = rec.symbol == selectedSymbol
                                        val locked = ctx.authed && ctx.effectiveTier.order < reqTier.order
                                        val chgColor = changeColor(rec.lastPriceMilli, rec.dayOpenMilli)
                                        val pctText = if (rec.lastPriceMilli == 0L) "退市冷却" else formatPct(rec.lastPriceMilli, rec.dayOpenMilli)
                                        val holdingShares = ctx.snapshot?.holdings?.firstOrNull { it.symbol == rec.symbol }?.shares ?: 0L
                                        val hasOpenLev = ctx.snapshot?.openPositions?.any { it.symbol == rec.symbol && it.status == "OPEN" } == true
                                        val hasAnyHold = holdingShares > 0L || hasOpenLev

                                        buttonTable(
                                            style = if (isSelected) "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                                            checked = isSelected,
                                            margin = 0f,
                                            id = "stock_card_${rec.symbol}",
                                            action = openActions[rec.symbol],
                                            cell = { width(388f); height(56f); padBottom(4f) },
                                        ) {
                                            val barCol = when {
                                                isSelected -> MenuV4Theme.ACCENT
                                                hasAnyHold -> MenuV4Theme.INFO
                                                else -> STOCK_BORDER_HAIRLINE
                                            }
                                            image("whiteui", width = 4f, height = 56f, scaling = Scaling.stretch, color = barCol, cell = { fillY() })
                                            stockSpriteSocket(
                                                sprite = spec?.sprite ?: MenuV4Theme.itemSprite("titanium"),
                                                placeholder = spec?.fallbackSprite ?: "star",
                                                boxSize = 34f,
                                                iconSize = 22f,
                                                cell = { size(34f); padLeft(7f); padRight(8f); align("center") },
                                            )
                                            table(align = "left", cell = { growX(); minWidth(0f); padRight(6f) }) {
                                                table(align = "left", cell = { growX(); minWidth(0f) }) {
                                                    label(
                                                        MenuV4Theme.tint(if (isSelected) MenuV4Theme.ACCENT_SOFT else STOCK_TEXT_STRONG, rec.name),
                                                        align = "left",
                                                        cell = { padRight(5f) },
                                                    )
                                                    pillTag(
                                                        text = MenuV4Theme.tint(reqTier.colorHex, if (locked) "${reqTier.label}·锁" else reqTier.label),
                                                        bgColor = tierBadgeBg(reqTier),
                                                        padH = 4f,
                                                        padV = 1f,
                                                    )
                                                    space(growX = true)
                                                }
                                                row()
                                                table(align = "left", cell = { growX(); minWidth(0f); padTop(2f) }) {
                                                    label(MenuV4Theme.tint(STOCK_TEXT_HINT, rec.symbol), align = "left", cell = { padRight(6f) })
                                                    if (hasOpenLev) {
                                                        pillTag(
                                                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "杠杆持仓"),
                                                            bgColor = MenuV4Theme.PILL_INFO_BG,
                                                            padH = 5f,
                                                            padV = 0f,
                                                        )
                                                    } else if (holdingShares > 0L) {
                                                        pillTag(
                                                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "持 ${holdingShares}股"),
                                                            bgColor = MenuV4Theme.PILL_INFO_BG,
                                                            padH = 5f,
                                                            padV = 0f,
                                                        )
                                                    } else {
                                                        label(MenuV4Theme.tint(STOCK_TEXT_HINT, spec?.themeTag ?: ""), align = "left")
                                                    }
                                                    space(growX = true)
                                                }
                                            }
                                            table(align = "right", cell = { width(106f); padRight(10f) }) {
                                                label(
                                                    MenuV4Theme.tint(STOCK_TEXT_STRONG, formatPrice(rec.lastPriceMilli)),
                                                    style = "outlineLabel",
                                                    align = "right",
                                                    cell = { growX() },
                                                )
                                                row()
                                                label(
                                                    MenuV4Theme.tint(chgColor, pctText),
                                                    align = "right",
                                                    cell = { growX(); padTop(2f) },
                                                )
                                            }
                                        }
                                        row()
                                    }
                                }

                                // 右栏：常驻 708dp 大屏 K 线 + 一体化交易舱
                                table(align = "top", cell = { width(708f); padLeft(12f); align("top") }) {
                                    defaults { minWidth(0f); maxWidth(708f) }
                                    if (focusedRec != null) {
                                        renderSymbolTradePanel(
                                            player = player,
                                            menu = menu,
                                            rec = focusedRec,
                                            spec = focusedSpec,
                                            market = market,
                                            ctx = ctx,
                                            dock = tradeDock,
                                            isCompact = false,
                                            onJumpToPlan = { activeTab = "plan"; menu.send() },
                                            onJumpToHoldings = { activeTab = "holdings"; menu.send() },
                                        )
                                    } else {
                                        emptyState("暂无标的快照")
                                    }
                                }
                            }
                        } else {
                            // 移动端：404dp 严格等宽单列列表（点击开交易弹窗）
                            stockSingleColumn(isMobile = true, compactWidth = 404f, padTop = 4f) { _ ->
                                if (ctx.authed && ctx.eligible && cashMdc <= 0L && ctx.walletAvailableMdc >= 100L && !isExitOnly &&
                                    ctx.snapshot?.holdings.isNullOrEmpty() && ctx.snapshot?.openPositions.isNullOrEmpty()
                                ) {
                                    tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.ACCENT, padV = 6f, padH = 8f, cell = { width(404f); padBottom(6f) }) {
                                        label(MenuV4Theme.tint(MenuV4Theme.ACCENT, "新手首笔：转入 100 MDC 开始体验"), align = "left", wrap = true, cell = { growX(); minWidth(0f); padRight(6f) })
                                        button(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "+100"), style = "flatBordert", action = quickIn100Act, cell = { height(30f); width(60f) })
                                    }
                                    row()
                                }
                                table(align = "left", cell = { width(404f); padBottom(4f) }) {
                                    label(MenuV4Theme.tint(STOCK_TEXT_BODY, "点击标的查看 K 线与下单"), align = "left", cell = { growX(); minWidth(0f) })
                                    button(if (sortMode == "tier") MenuV4Theme.tint(MenuV4Theme.ACCENT, "按档位") else MenuV4Theme.tint(STOCK_TEXT_HINT, "按档位"), style = "cleart", action = sortTierAct, cell = { height(28f); padRight(4f); width(74f) })
                                    button(if (sortMode == "change") MenuV4Theme.tint(MenuV4Theme.ACCENT, "按涨跌") else MenuV4Theme.tint(STOCK_TEXT_HINT, "按涨跌"), style = "cleart", action = sortChgAct, cell = { height(28f); width(74f) })
                                }
                                row()
                                for (rec in ordered) {
                                    val spec = resolveSymbolSpec(rec.symbol, market)
                                    val reqTier = StockPlanTier.fromCode(rec.tierRequired)
                                    val locked = ctx.authed && ctx.effectiveTier.order < reqTier.order
                                    val chgColor = changeColor(rec.lastPriceMilli, rec.dayOpenMilli)
                                    val pctText = if (rec.lastPriceMilli == 0L) "退市冷却" else formatPct(rec.lastPriceMilli, rec.dayOpenMilli)
                                    val holdingShares = ctx.snapshot?.holdings?.firstOrNull { it.symbol == rec.symbol }?.shares ?: 0L
                                    val hasOpenLev = ctx.snapshot?.openPositions?.any { it.symbol == rec.symbol && it.status == "OPEN" } == true

                                    buttonTable(
                                        style = MenuV4Theme.SURFACE_CARD,
                                        margin = 0f,
                                        id = "stock_card_${rec.symbol}",
                                        action = openActions[rec.symbol],
                                        cell = { width(404f); height(56f); padBottom(4f) },
                                    ) {
                                        val barCol = if (holdingShares > 0L || hasOpenLev) MenuV4Theme.INFO else STOCK_BORDER_HAIRLINE
                                        image("whiteui", width = 4f, height = 56f, scaling = Scaling.stretch, color = barCol, cell = { fillY() })
                                        stockSpriteSocket(spec?.sprite ?: MenuV4Theme.itemSprite("titanium"), placeholder = spec?.fallbackSprite ?: "star", boxSize = 34f, iconSize = 22f, cell = { size(34f); padLeft(7f); padRight(8f); align("center") })
                                        table(align = "left", cell = { growX(); minWidth(0f); padRight(6f) }) {
                                            table(align = "left", cell = { growX(); minWidth(0f) }) {
                                                label(MenuV4Theme.tint(STOCK_TEXT_STRONG, rec.name), align = "left", cell = { padRight(5f) })
                                                pillTag(MenuV4Theme.tint(reqTier.colorHex, if (locked) "${reqTier.label}·锁" else reqTier.label), bgColor = tierBadgeBg(reqTier), padH = 4f, padV = 1f)
                                                space(growX = true)
                                            }
                                            row()
                                            table(align = "left", cell = { growX(); minWidth(0f); padTop(2f) }) {
                                                label(MenuV4Theme.tint(STOCK_TEXT_HINT, rec.symbol), align = "left", cell = { padRight(6f) })
                                                if (hasOpenLev) {
                                                    pillTag(MenuV4Theme.tint(MenuV4Theme.INFO, "杠杆持仓"), bgColor = MenuV4Theme.PILL_INFO_BG, padH = 5f, padV = 0f)
                                                } else if (holdingShares > 0L) {
                                                    pillTag(MenuV4Theme.tint(MenuV4Theme.INFO, "持 ${holdingShares}股"), bgColor = MenuV4Theme.PILL_INFO_BG, padH = 5f, padV = 0f)
                                                } else {
                                                    label(MenuV4Theme.tint(STOCK_TEXT_HINT, spec?.themeTag ?: ""), align = "left")
                                                }
                                                space(growX = true)
                                            }
                                        }
                                        table(align = "right", cell = { width(106f); padRight(10f) }) {
                                            label(MenuV4Theme.tint(STOCK_TEXT_STRONG, formatPrice(rec.lastPriceMilli)), style = "outlineLabel", align = "right", cell = { growX() })
                                            row()
                                            label(MenuV4Theme.tint(chgColor, pctText), align = "right", cell = { growX(); padTop(2f) })
                                        }
                                    }
                                    row()
                                }
                            }
                        }
                    }

                    "holdings" -> {
                        stockSingleColumn(isMobile = isMobile, desktopWidth = 1108f, compactWidth = 404f, padTop = 4f) { colW ->
                            val compact = colW < 500f || isMobile
                            if (!ctx.authed) {
                                emptyState("游客模式暂无持仓记录，请使用 /login 登录正式账号。", icon = "lock")
                                return@stockSingleColumn
                            }
                            val snap = ctx.snapshot!!
                            val symbolMap = market.symbols.associateBy { it.symbol }

                            // 4 宫格资产 KPI 卡片
                            if (!compact) {
                                table(cell = { growX(); padBottom(8f) }) {
                                    defaults { growX(); uniformX(); pad(3f) }
                                    kpiTile("模拟盘现金", MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(cashMdc)} MDC"), accentColor = MenuV4Theme.ACCENT, icon = "box")
                                    kpiTile("现货持仓市值", "${formatMdc(ctx.holdingsValueMdc)} MDC", accentColor = MenuV4Theme.INFO, icon = "layers")
                                    kpiTile("占用保证金", "${formatMdc(ctx.openMarginMdc)} MDC", accentColor = MenuV4Theme.WARNING, icon = "warning")
                                    kpiTile("今日净盈亏", "${signedMdcMarkup(snap.account.dayNetProfitMdc)} MDC", accentColor = if (snap.account.dayNetProfitMdc >= 0L) COLOR_UP else COLOR_DOWN, icon = "star")
                                }
                            } else {
                                tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.ACCENT, cell = { growX(); padBottom(6f) }) {
                                    label(
                                        "现金 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, formatMdc(cashMdc))} · 现货 ${formatMdc(ctx.holdingsValueMdc)} · 保证金 ${formatMdc(ctx.openMarginMdc)} · 今日 ${signedMdcMarkup(snap.account.dayNetProfitMdc)}",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); minWidth(0f) },
                                    )
                                }
                            }
                            row()

                            // 常驻「后悔卡中心 & 防上头保护」工具栏（用完或超时后依然随时可找、可查额度与规则）
                            val regretPaidLim = if (ctx.effectiveTier.regretRates != null) {
                                ctx.effectiveTier.effectivePaidRegretLimit(snap.account.planCycle)
                            } else {
                                0
                            }
                            val regretSummary = when {
                                ctx.effectiveTier.regretRates == null -> "当前 ${ctx.effectiveTier.label} 档暂不含后悔卡（升级 Plus/Pro/Ultra 解锁）"
                                regretPaidLim <= 0 -> "免费剩余 ${snap.account.freeRegretLeft} 次 · 日卡不支持加购（周卡 1 张 / 月卡 2 张）"
                                else -> "免费剩余 ${snap.account.freeRegretLeft} 次 · 本周期加购已用 ${snap.account.paidRegretUsed}/$regretPaidLim 张"
                            }
                            tintedPlate(
                                bgColor = STOCK_BG_HOLDING,
                                accentBarColor = MenuV4Theme.ACCENT,
                                padV = 6f,
                                padH = 10f,
                                cell = { growX(); padBottom(8f) },
                            ) {
                                table(align = "left", cell = { growX() }) {
                                    table(align = "left", cell = { growX(); minWidth(0f); padRight(8f) }) {
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "后悔卡中心")}  ${MenuV4Theme.tint(STOCK_TEXT_BODY, regretSummary)}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        if (isCalmLocked) {
                                            row()
                                            label(
                                                MenuV4Theme.tint(MenuV4Theme.INFO, "防上头冷静锁生效中（剩余 ${formatDurationShort(calmRemSec)}）"),
                                                align = "left",
                                                cell = { growX(); minWidth(0f); padTop(2f) },
                                            )
                                        }
                                    }
                                    if (!compact) {
                                        iconTextButton(
                                            id = "stock_open_regret_center",
                                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "后悔卡中心"),
                                            icon = "undo",
                                            iconSize = 16f,
                                            iconColor = MenuV4Theme.ACCENT,
                                            style = "flatBordert",
                                            padV = 3f,
                                            padH = 8f,
                                            action = openRegretCenterAct,
                                            cell = { height(32f); padRight(6f) },
                                        )
                                        iconTextButton(
                                            id = "stock_activate_calm_lock",
                                            text = if (isCalmLocked) MenuV4Theme.tint(MenuV4Theme.INFO, "冷静锁中") else MenuV4Theme.tint(MenuV4Theme.INFO, "2小时冷静锁"),
                                            icon = "lock",
                                            iconSize = 16f,
                                            iconColor = MenuV4Theme.INFO,
                                            style = "flatBordert",
                                            disabled = isCalmLocked,
                                            padV = 3f,
                                            padH = 8f,
                                            action = activateCalmLockAct,
                                            cell = { height(32f) },
                                        )
                                    }
                                }
                                if (compact) {
                                    row()
                                    table(cell = { growX(); padTop(5f) }) {
                                        defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                        iconTextButton(
                                            id = "stock_open_regret_center",
                                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "后悔卡中心"),
                                            icon = "undo",
                                            iconSize = 15f,
                                            iconColor = MenuV4Theme.ACCENT,
                                            style = "flatBordert",
                                            action = openRegretCenterAct,
                                        )
                                        iconTextButton(
                                            id = "stock_activate_calm_lock",
                                            text = if (isCalmLocked) MenuV4Theme.tint(MenuV4Theme.INFO, "冷静锁中") else MenuV4Theme.tint(MenuV4Theme.INFO, "2h冷静锁"),
                                            icon = "lock",
                                            iconSize = 15f,
                                            iconColor = MenuV4Theme.INFO,
                                            style = "flatBordert",
                                            disabled = isCalmLocked,
                                            action = activateCalmLockAct,
                                        )
                                    }
                                }
                            }
                            row()

                            // 1. 活跃倍率单（最优先监控）
                            accentGroupHeading("活跃双向倍率单 (${snap.openPositions.size})", accentColor = MenuV4Theme.WARNING)
                            row()
                            if (snap.openPositions.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "当前无活跃倍率单。在「行情交易」右侧选择标的即可开启做多或做空。"), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                            } else {
                                for (pos in snap.openPositions) {
                                    val rec = symbolMap[pos.symbol]
                                    val spec = resolveSymbolSpec(pos.symbol, market)
                                    val curPrice = rec?.lastPriceMilli ?: pos.entryPriceMilli
                                    val isLong = pos.side.equals("LONG", ignoreCase = true)
                                    val sideText = if (isLong) "做多" else "做空"
                                    val sideColor = if (isLong) COLOR_UP else COLOR_DOWN
                                    val entryD = pos.entryPriceMilli.coerceAtLeast(1L).toDouble()
                                    val estPnl = estimateLeverageNetPnl(pos.marginMdc, pos.leverage, pos.side, pos.entryPriceMilli, curPrice, pos.profitSurchargeBps)
                                    val distToLiqPct = if (curPrice <= 0L) 0.0 else {
                                        val diff = if (isLong) curPrice - pos.liqPriceMilli else pos.liqPriceMilli - curPrice
                                        (100.0 * diff / curPrice).coerceAtLeast(0.0)
                                    }
                                    val initDistPct = (abs(pos.entryPriceMilli - pos.liqPriceMilli) / entryD * 100.0).coerceAtLeast(0.1)
                                    val safetyRatio = (distToLiqPct / initDistPct).toFloat().coerceIn(0f, 1f)
                                    val safetyColor = if (distToLiqPct < 1.5) MenuV4Theme.DANGER else if (safetyRatio < 0.45f) MenuV4Theme.WARNING else MenuV4Theme.SUCCESS
                                    val canClose = curPrice > 0L && (isExitOnly || pulseSeq >= pos.openedPulse + 1L)
                                    val expireLeft = (pos.expirePulse - pulseSeq).coerceAtLeast(0L)

                                    val viewChartAct = action("p_view_${pos.id}") {
                                        selectedSymbol = pos.symbol
                                        activeTab = "market"
                                        menu.send()
                                    }
                                    val closeAct = action("p_close_${pos.id}") {
                                        val ok = MenuV4.confirm(
                                            player,
                                            "确认平仓",
                                            "按最新价平仓 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${spec?.name ?: pos.symbol} ${pos.leverage}x $sideText")}？\n" +
                                                "保证金 ${formatMdc(pos.marginMdc)} MDC · 预计税费后盈亏 ${signedMdcMarkup(estPnl)} MDC。",
                                        )
                                        if (ok) {
                                            val res = doCloseLeverage(player, pos.id)
                                            showStockActionToast(player, res, "平仓结算")
                                            menu.send()
                                        }
                                    }
                                    tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = sideColor, padV = 8f, padH = 10f, cell = { growX(); padBottom(5f) }) {
                                        stockSpriteSocket(spec?.sprite ?: MenuV4Theme.itemSprite("thorium"), placeholder = spec?.fallbackSprite ?: "star", boxSize = 36f, iconSize = 24f)
                                        table(align = "left", cell = { growX(); minWidth(0f) }) {
                                            label(
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "${spec?.name ?: pos.symbol} (${pos.symbol})")}  " +
                                                    "${MenuV4Theme.tint(sideColor, "${pos.leverage}x $sideText")}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "保证金")} ${formatMdc(pos.marginMdc)}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "税费后浮盈亏")} ${signedMdcMarkup(estPnl)} MDC",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f) },
                                            )
                                            row()
                                            label(
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "开仓")} ${formatPrice(pos.entryPriceMilli)}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现价")} ${formatPrice(curPrice)}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.DANGER, "爆仓 ${formatPrice(pos.liqPriceMilli)}")}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "剩 $expireLeft 轮")}",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f); padTop(2f); padBottom(4f) },
                                            )
                                            row()
                                            table(align = "left", cell = { growX() }) {
                                                progressBar(
                                                    ratio = safetyRatio,
                                                    text = if (curPrice == 0L) "退市冷却中 · 刷新结算状态" else "距爆仓 ${String.format(Locale.US, "%.2f", distToLiqPct)}%",
                                                    barWidth = if (compact) 160f else 260f,
                                                    height = 22f,
                                                    barColor = safetyColor,
                                                    bgColor = STOCK_BG_CHART_WELL,
                                                    cell = { padRight(8f) },
                                                )
                                                space(growX = true)
                                                button("看K线", style = "flatBordert", action = viewChartAct, cell = { height(32f); padRight(4f); width(66f) })
                                                button(
                                                    text = if (canClose) MenuV4Theme.tint(MenuV4Theme.ACCENT, "平仓") else "锁1轮",
                                                    style = "flatBordert",
                                                    disabled = !canClose,
                                                    action = closeAct,
                                                    cell = { height(32f); width(68f) },
                                                )
                                            }
                                        }
                                    }
                                    row()
                                }
                            }
                            row()

                            // 2. 现货持仓
                            accentGroupHeading("现货持仓 (${snap.holdings.size})", accentColor = MenuV4Theme.INFO)
                            row()
                            if (snap.holdings.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无现货持仓，前往「行情交易」挑选标的买入。"), align = "left")
                                }
                            } else {
                                for (h in snap.holdings) {
                                    val rec = symbolMap[h.symbol]
                                    val spec = resolveSymbolSpec(h.symbol, market)
                                    val curPrice = rec?.lastPriceMilli ?: h.avgCostMilli
                                    val mv = roundHalfUpMilliToMdc(h.shares, curPrice)
                                    val cost = roundHalfUpMilliToMdc(h.shares, h.avgCostMilli)
                                    val pnl = mv - cost
                                    val lockLeft = if (isExitOnly) 0L else (h.unlockPulse - pulseSeq).coerceAtLeast(0L)
                                    val specName = rec?.name ?: h.symbol
                                    val goTradeAct = action("h_dtl_${h.symbol}") {
                                        selectedSymbol = h.symbol
                                        if (isMobile) {
                                            openSymbolDetailModal(player, h.symbol, dock = tradeDock, onJumpToPlan = { activeTab = "plan" })
                                        } else {
                                            activeTab = "market"
                                        }
                                        if (!menu.isClosed) menu.send()
                                    }
                                    val sellAllAct = action("h_sell_${h.symbol}") {
                                        val generation = rec?.listingGeneration ?: return@action
                                        val grossFloor = roundFloorMilliToMdc(h.shares, curPrice)
                                        val fee = calcSpotSellFee(grossFloor, grossFloor)
                                        val ok = MenuV4.confirm(
                                            player,
                                            "确认全部卖出",
                                            "卖出全部 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "$specName(${h.symbol})")} × ${h.shares} 股？\n预计到账 ${formatMdc((grossFloor - fee).coerceAtLeast(0L))} MDC（按整仓阶梯扣印花税 ${formatMdc(fee)} MDC）。",
                                        )
                                        if (ok) {
                                            val res = doSpotSell(player, h.symbol, h.shares, generation)
                                            showStockActionToast(player, res, "卖出现货")
                                            menu.send()
                                        }
                                    }
                                    tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = if (pnl >= 0L) COLOR_UP else COLOR_DOWN, padV = 7f, padH = 10f, cell = { growX(); padBottom(4f) }) {
                                        stockSpriteSocket(spec?.sprite ?: MenuV4Theme.itemSprite("titanium"), placeholder = spec?.fallbackSprite ?: "star", boxSize = 34f, iconSize = 22f)
                                        table(align = "left", cell = { growX(); minWidth(0f); padRight(8f) }) {
                                            label(
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "$specName (${h.symbol})")}  × ${h.shares} 股 · ${h.pool.label}  ·  市值 ${formatMdc(mv)} MDC",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f) },
                                            )
                                            row()
                                            label(
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "成本")} ${formatPrice(h.avgCostMilli)}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "现价")} ${formatPrice(curPrice)}  ·  " +
                                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "浮盈")} ${signedMdcMarkup(pnl)} MDC" +
                                                    if (lockLeft > 0L) "  ·  ${MenuV4Theme.tint(MenuV4Theme.WARNING, "锁 $lockLeft 轮")}" else "",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f); padTop(2f) },
                                            )
                                        }
                                        if (!compact) {
                                            button("去交易", style = "flatBordert", action = goTradeAct, cell = { height(34f); padRight(4f); width(68f) })
                                            button(MenuV4Theme.tint(COLOR_DOWN, "全卖"), style = "flatBordert", disabled = rec == null || curPrice <= 0L || lockLeft > 0L, action = sellAllAct, cell = { height(34f); width(60f) })
                                        } else {
                                            row()
                                            table(cell = { growX(); padTop(4f) }) {
                                                defaults { height(30f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                                button("去交易", style = "flatBordert", action = goTradeAct)
                                                button(MenuV4Theme.tint(COLOR_DOWN, if (lockLeft > 0L) "锁${lockLeft}轮" else "全卖"), style = "flatBordert", disabled = rec == null || curPrice <= 0L || lockLeft > 0L, action = sellAllAct)
                                            }
                                        }
                                    }
                                    row()
                                }
                            }
                            row()

                            // 3. 近期结算战绩 & 后悔卡抢救台
                            val recent = snap.recentSettled.take(10)
                            accentGroupHeading("近期结算与后悔卡 (近 ${recent.size} 条)", accentColor = MenuV4Theme.TEXT_SECONDARY)
                            row()
                            if (recent.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无已结算记录。"), align = "left")
                                }
                            } else {
                                for (pos in recent) {
                                    val (stLabel, stColor) = positionStatusLabel(pos.status)
                                    val regret = previewRegretCard(ctx, pos)
                                    val noteText = pos.note.ifBlank { "${pos.symbol} ${pos.side} 结算" }
                                    val timeStr = formatRelativeTime(pos.settledAt ?: pos.createdAt)
                                    tintedPlate(
                                        bgColor = if (regret.eligible) STOCK_BG_ALERT_GOLD else STOCK_BG_SURFACE,
                                        accentBarColor = if (regret.eligible) MenuV4Theme.ACCENT else stColor,
                                        padV = 6f,
                                        padH = 9f,
                                        cell = { growX(); padBottom(3f) },
                                    ) {
                                        label(
                                            "${MenuV4Theme.tint(stColor, "【$stLabel · ${pos.pool.label}】")} ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, noteText)}  " +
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
                                            val regAct = action("reg_${pos.id}") {
                                                val msg = "使用后悔卡挽回 ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "+${formatMdc(regret.refundMdc)} MDC")}？\n${regret.reason}"
                                                val ok = MenuV4.confirm(player, "使用后悔卡", msg, confirmText = MenuV4Theme.tint(MenuV4Theme.ACCENT, "确认挽回"), confirmIcon = "undo")
                                                if (ok) {
                                                    val res = doApplyRegretCard(player, pos.id, expectedCardPriceMdc = if (regret.usePaidCard) regret.cardPriceMdc else null)
                                                    showStockActionToast(player, res, "申请后悔卡")
                                                    menu.send()
                                                }
                                            }
                                            iconTextButton(
                                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "使用后悔卡挽回 +${formatMdc(regret.refundMdc)} MDC（剩 ${formatDurationShort(regret.remainingWindowSec)}）"),
                                                icon = "undo",
                                                iconColor = MenuV4Theme.ACCENT,
                                                style = "flatBordert",
                                                action = regAct,
                                                cell = { height(32f); padTop(4f); align("left") },
                                            )
                                        } else if (pos.kind == "LEVERAGE" && pos.realizedPnlMdc < 0L) {
                                            row()
                                            label(
                                                MenuV4Theme.tint(STOCK_TEXT_HINT, "后悔卡状态：${regret.reason}"),
                                                align = "left",
                                                wrap = true,
                                                cell = { growX(); minWidth(0f); padTop(2f) },
                                            )
                                        }
                                    }
                                    row()
                                }
                            }
                        }
                    }

                    "plan" -> {
                        stockSingleColumn(isMobile = isMobile, desktopWidth = 1108f, compactWidth = 404f, padTop = 4f) { colW ->
                            val compact = colW < 500f || isMobile
                            if (!ctx.authed) {
                                tintedPlate(bgColor = STOCK_BG_ALERT_GOLD, accentBarColor = MenuV4Theme.WARNING, cell = { growX(); padBottom(8f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.WARNING, "游客只读模式：登录正式账号后可划转资金与开通会员套餐。"), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                                row()
                            } else {
                                val snap = ctx.snapshot!!
                                accentGroupHeading("资金账户与 5 小时额度", accentColor = MenuV4Theme.ACCENT)
                                row()
                                val maxIn = min(ctx.walletAvailableMdc, ctx.transferQuota.remaining).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                val maxOut = (if (isExitOnly) cashMdc else min(cashMdc, ctx.transferQuota.remaining)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                val activeMax = if (transferDir == "IN") maxIn else maxOut
                                val sliderId = "stock_transfer_amt"

                                val walletInfoBlock: UiContainerScope.() -> Unit = {
                                    tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.ACCENT, padV = 8f, padH = 10f, cell = { growX() }) {
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "主钱包总额")}  ${formatMdc(snap.walletCurrentMdc.toLong())} MDC  " +
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "(保级底仓 ${formatMdc(snap.walletFloorMdc.toLong())})")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f); padBottom(3f) },
                                        )
                                        row()
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "模拟盘现金")}  ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(cashMdc)} MDC")}  ·  " +
                                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "可转入")} ${MenuV4Theme.tint(MenuV4Theme.SUCCESS, "${formatMdc(ctx.walletAvailableMdc)} MDC")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f); padBottom(6f) },
                                        )
                                        row()
                                        val trRel = if (ctx.transferQuota.nextReleaseSec > 0L) " · ${formatDurationShort(ctx.transferQuota.nextReleaseSec)}后回充" else ""
                                        val tdRel = if (ctx.tradeQuota.nextReleaseSec > 0L) " · ${formatDurationShort(ctx.tradeQuota.nextReleaseSec)}后回充" else ""
                                        progressBar(
                                            ratio = ctx.transferQuota.ratio,
                                            text = "5h划转已用 ${formatMdc(ctx.transferQuota.used)}/${formatMdc(ctx.transferQuota.cap)}$trRel",
                                            barWidth = if (compact) 360f else 390f,
                                            height = 22f,
                                            barColor = if (ctx.transferQuota.ratio >= 0.8f) MenuV4Theme.DANGER else MenuV4Theme.INFO,
                                            bgColor = STOCK_BG_CHART_WELL,
                                            cell = { padBottom(4f); align("left") },
                                        )
                                        row()
                                        progressBar(
                                            ratio = ctx.tradeQuota.ratio,
                                            text = "5h交易已用 ${formatMdc(ctx.tradeQuota.used)}/${formatMdc(ctx.tradeQuota.cap)}$tdRel",
                                            barWidth = if (compact) 360f else 390f,
                                            height = 22f,
                                            barColor = if (ctx.tradeQuota.ratio >= 0.8f) MenuV4Theme.DANGER else MenuV4Theme.ACCENT,
                                            bgColor = STOCK_BG_CHART_WELL,
                                            cell = { align("left") },
                                        )
                                    }
                                }
                                val transferInBlocked = isExitOnly || isHalted || isCalmLocked
                                val transferCtrlBlock: UiContainerScope.() -> Unit = {
                                    tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = if (transferDir == "IN") MenuV4Theme.SUCCESS else MenuV4Theme.INFO, padV = 8f, padH = 10f, cell = { growX() }) {
                                        table(cell = { growX(); padBottom(4f) }) {
                                            defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                            button(if (transferDir == "IN") MenuV4Theme.tint(MenuV4Theme.SUCCESS, "转入模拟盘") else "转入模拟盘", style = "flatTogglet", checked = transferDir == "IN", disabled = transferInBlocked, action = action("t_dir_in") { transferDir = "IN"; menu.send() })
                                            button(if (transferDir == "OUT") MenuV4Theme.tint(MenuV4Theme.INFO, "转出回主钱包") else "转出回主钱包", style = "flatTogglet", checked = transferDir == "OUT", action = action("t_dir_out") { transferDir = "OUT"; menu.send() })
                                        }
                                        row()
                                        if (activeMax >= 20) {
                                            slider(
                                                id = sliderId,
                                                min = 10f,
                                                max = activeMax.toFloat(),
                                                step = if (activeMax >= 1000) 50f else 10f,
                                                value = transferPresetMdc.coerceIn(10, activeMax).toFloat(),
                                                label = "划转金额(MDC)",
                                                height = 36f,
                                                cell = { growX(); padBottom(4f) },
                                            )
                                            row()
                                        } else {
                                            label(
                                                MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, if (activeMax > 0) "当前可操作金额：$activeMax MDC" else "当前方向暂无可用余额或额度"),
                                                align = "left",
                                                cell = { growX(); minWidth(0f); padBottom(4f) },
                                            )
                                            row()
                                        }
                                        table(cell = { growX(); padBottom(4f) }) {
                                            defaults { height(30f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                            button("转入100", style = "flatBordert", disabled = transferInBlocked || maxIn < 100, action = action("tin100") { showStockActionToast(player, doTransferIn(player, 100), "资金转入"); menu.send() })
                                            button("转入500", style = "flatBordert", disabled = transferInBlocked || maxIn < 500, action = action("tin500") { showStockActionToast(player, doTransferIn(player, 500), "资金转入"); menu.send() })
                                            button("转入最大", style = "flatBordert", disabled = transferInBlocked || maxIn <= 0, action = action("tinmax") { showStockActionToast(player, doTransferIn(player, maxIn), "资金转入"); menu.send() })
                                            button("转出最大", style = "flatBordert", disabled = maxOut <= 0, action = action("toutmax") { showStockActionToast(player, doTransferOut(player, maxOut), "资金转出"); menu.send() })
                                        }
                                        row()
                                        iconTextButton(
                                            text = if (transferDir == "IN") MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认转入模拟盘") else MenuV4Theme.tint(MenuV4Theme.INFO, "确认转出回钱包"),
                                            icon = "ok",
                                            style = "defaultt",
                                            disabled = activeMax <= 0 || (transferDir == "IN" && transferInBlocked),
                                            action = action("t_submit") { res ->
                                                val amt = if (activeMax >= 20) (res.int(sliderId) ?: transferPresetMdc).coerceIn(1, activeMax) else activeMax
                                                transferPresetMdc = amt
                                                val actRes = if (transferDir == "IN") doTransferIn(player, amt) else doTransferOut(player, amt)
                                                showStockActionToast(player, actRes, if (transferDir == "IN") "资金转入" else "资金转出")
                                                menu.send()
                                            },
                                            cell = { growX(); height(36f) },
                                        )
                                    }
                                }

                                if (!compact) {
                                    table(align = "top", cell = { width(1108f); padBottom(8f) }) {
                                        table(align = "top", cell = { width(430f); align("top") }) { walletInfoBlock() }
                                        table(align = "top", cell = { width(666f); padLeft(12f); align("top") }) { transferCtrlBlock() }
                                    }
                                } else {
                                    walletInfoBlock()
                                    row()
                                    transferCtrlBlock()
                                }
                                row()
                            }

                            // 会员套餐展示墙（暗色玻璃卡 + 专属色条 + 人话权益）
                            table(align = "left", cell = { growX(); padTop(4f); padBottom(6f) }) {
                                image("whiteui", width = 3f, height = 16f, scaling = Scaling.stretch, color = MenuV4Theme.EPIC, cell = { width(3f); height(16f); padRight(7f) })
                                label(MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "交易会员套餐"), style = "outlineLabel", align = "left", cell = { padRight(10f) })
                                if (ctx.authed) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "身家评估：${formatMdc(ctx.netWorthMdc)} MDC"), align = "left", cell = { growX(); minWidth(0f) })
                                } else {
                                    space(growX = true)
                                }
                                iconTextButton(
                                    id = "stock_plan_regret_btn",
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, if (compact) "后悔卡" else "后悔卡中心"),
                                    icon = "undo",
                                    iconSize = 16f,
                                    iconColor = MenuV4Theme.ACCENT,
                                    style = "flatBordert",
                                    padV = 3f,
                                    padH = 8f,
                                    action = openRegretCenterAct,
                                    cell = { height(30f); padRight(5f) },
                                )
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, if (compact) "规则" else "计价与后悔卡规则"),
                                    icon = "info",
                                    iconSize = 16f,
                                    iconColor = MenuV4Theme.INFO,
                                    style = "flatBordert",
                                    padV = 3f,
                                    padH = 8f,
                                    action = pricingGuideAct,
                                    cell = { height(30f) },
                                )
                            }
                            row()

                            for (tier in StockPlanTier.values()) {
                                val quote = ctx.planPrices[tier]
                                val isCurrent = ctx.authed && ctx.effectiveTier == tier
                                val isUpgrade = ctx.authed && tier.order > ctx.effectiveTier.order
                                val cardBg = if (isCurrent) STOCK_BG_SELECTED else STOCK_BG_SURFACE_ALT

                                tintedPlate(
                                    bgColor = cardBg,
                                    accentBarColor = tier.colorHex,
                                    padV = 9f,
                                    padH = 12f,
                                    cell = { growX(); padBottom(6f) },
                                ) {
                                    // 顶行：档位徽标 + 角色头衔 + 当前生效标识 + 右侧门槛
                                    table(align = "left", cell = { growX(); padBottom(4f) }) {
                                        pillTag(
                                            text = MenuV4Theme.tint(tier.colorHex, tier.label),
                                            bgColor = tierBadgeBg(tier),
                                            accentBarColor = tier.colorHex,
                                            cell = { align("left"); padRight(7f) },
                                        )
                                        label(
                                            MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, planTierRoleTitle(tier)),
                                            style = "outlineLabel",
                                            align = "left",
                                            cell = { padRight(8f) },
                                        )
                                        if (isCurrent) {
                                            val curText = if (tier == StockPlanTier.FREE) "当前方案" else "当前生效 · 剩 ${formatDurationShort(ctx.remainingPlanSeconds)}"
                                            pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, curText),
                                                bgColor = MenuV4Theme.PILL_INFO_BG,
                                                cell = { align("left") },
                                            )
                                        }
                                        space(growX = true)
                                        if (quote != null && quote.minNetWorthMdc > 0L) {
                                            val reqLabel = if (quote.eligible) "资产达标 (≥ ${formatMdc(quote.minNetWorthMdc)} MDC)" else "需总资产 ≥ ${formatMdc(quote.minNetWorthMdc)} MDC"
                                            label(
                                                MenuV4Theme.tint(if (quote.eligible) MenuV4Theme.TEXT_MUTED else MenuV4Theme.DANGER, reqLabel),
                                                align = "right",
                                            )
                                        }
                                    }
                                    row()
                                    // 人话两行权益说明
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, planTierPerksLine1(tier)),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); minWidth(0f); padBottom(2f) },
                                    )
                                    row()
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, planTierPerksLine2(tier)),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); minWidth(0f); padBottom(if (tier != StockPlanTier.FREE) 6f else 0f) },
                                    )
                                    if (tier != StockPlanTier.FREE && quote != null) {
                                        row()
                                        table(cell = { growX() }) {
                                            defaults { height(34f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                            for (cycle in StockPlanCycle.values()) {
                                                val price = quote.priceFor(cycle)
                                                val isSameTierCycleBlocked = isCurrent && (
                                                    cycle != StockPlanCycle.MONTH ||
                                                        (!ctx.canRenewMonth && !ctx.canUpgradeCycleToMonth)
                                                    )
                                                val disabledSub = !ctx.authed || !ctx.eligible || isExitOnly || isHalted || isCalmLocked || !quote.eligible ||
                                                    tier.order < ctx.effectiveTier.order ||
                                                    isSameTierCycleBlocked
                                                val cycleTitle = when {
                                                    isCurrent && cycle == StockPlanCycle.MONTH && ctx.canRenewMonth -> "续费月卡"
                                                    isCurrent && cycle == StockPlanCycle.MONTH && ctx.canUpgradeCycleToMonth -> "转月卡"
                                                    compact -> cycle.label.substringBefore('(')
                                                    else -> cycle.label
                                                }
                                                val btnLabel = if (compact) {
                                                    "$cycleTitle ${formatMdc(price)}"
                                                } else {
                                                    "$cycleTitle  ${formatMdc(price)} MDC"
                                                }
                                                button(
                                                    text = if (disabledSub) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, btnLabel) else MenuV4Theme.tint(tier.colorHex, btnLabel),
                                                    style = "flatBordert",
                                                    disabled = disabledSub,
                                                    action = action("sub_${tier.code}_${cycle.code}") {
                                                        val warnUpgrade = if (isUpgrade && ctx.effectiveTier != StockPlanTier.FREE) {
                                                            "\n" + MenuV4Theme.tint(MenuV4Theme.DANGER, "注意：升档立即生效，不折算旧套餐剩余时长，并重置后悔次数。")
                                                        } else {
                                                            ""
                                                        }
                                                        val ok = MenuV4.confirm(
                                                            player,
                                                            "确认开通 ${tier.label}",
                                                            "开通 ${MenuV4Theme.tint(tier.colorHex, "${tier.label} · ${cycle.label}")}\n" +
                                                                "费用：${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${formatMdc(price)} MDC")}（优先从模拟盘现金扣除，差额自动从主钱包补齐）$warnUpgrade",
                                                            confirmText = MenuV4Theme.tint(if (isUpgrade) MenuV4Theme.WARNING else MenuV4Theme.SUCCESS, "确认开通"),
                                                            confirmIcon = "star",
                                                        )
                                                        if (ok) {
                                                            val res = doSubscribe(player, tier.code, cycle.code, expectedPriceMdc = price)
                                                            showStockActionToast(player, res, "开通套餐")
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
                        // board：榜单与快讯（桌面左右分栏 · 强化「仅播报亏损 + 单笔惨案榜」反幸存者偏差设计）
                        val events = parseRecentEventsJson(market.state.recentEventsJson)
                        val liqAlerts = events.filter { it.type == "LIQ" }.take(4)
                        val newsFeed = events.filter { it.type != "LIQ" }.take(10)
                        val singleLossTop = boards?.singleLossTop.orEmpty()
                        val singleTradeTop = boards?.singleTradeTop.orEmpty()
                        val profitTop = boards?.todayProfitTop.orEmpty()
                        val subTop = boards?.topSubscribers.orEmpty()

                        val leftNewsColumn: UiContainerScope.() -> Unit = {
                            tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = COLOR_UP, padV = 6f, padH = 9f, cell = { growX(); padBottom(6f) }) {
                                label(
                                    "${MenuV4Theme.tint(COLOR_UP, "反赌警醒机制")}  ${MenuV4Theme.tint(STOCK_TEXT_BODY, "本服全服公屏仅播报单笔大额亏损与爆仓，永不播报盈利；排行榜默认展示单笔惨案榜，提醒大家看见高风险博弈的真实代价。")}",
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); minWidth(0f) },
                                )
                            }
                            row()
                            accentGroupHeading("匿名爆仓警示墙", accentColor = MenuV4Theme.DANGER)
                            row()
                            if (liqAlerts.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "风平浪静，近期暂无高倍爆仓记录。"), align = "left")
                                }
                            } else {
                                for (ev in liqAlerts) {
                                    tintedPlate(bgColor = STOCK_BG_ALERT_RED, accentBarColor = MenuV4Theme.DANGER, padV = 6f, padH = 9f, cell = { growX(); padBottom(4f) }) {
                                        label(
                                            "${MenuV4Theme.tint(MenuV4Theme.DANGER, "【爆仓警示】")} ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, ev.text)}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#${ev.pulse}")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                    }
                                    row()
                                }
                            }
                            row()

                            table(align = "left", cell = { growX(); padTop(4f); padBottom(4f) }) {
                                image("whiteui", width = 3f, height = 14f, scaling = Scaling.stretch, color = MenuV4Theme.INFO, cell = { width(3f); height(14f); padRight(7f) })
                                label(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "赛普罗实时快讯 (近 ${newsFeed.size} 条)"), align = "left", cell = { growX(); minWidth(0f) })
                                button(
                                    text = if (ctx.alertSubscribed) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "快讯私发: 开") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "快讯私发: 关"),
                                    style = "flatBordert",
                                    action = toggleAlertAct,
                                    cell = { height(28f); minWidth(96f) },
                                )
                            }
                            row()
                            if (newsFeed.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无市场快讯，随战局推进将陆续触发社区大事件。"), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                            } else {
                                for (ev in newsFeed) {
                                    val evSpec = resolveSymbolSpec(ev.symbol, market)
                                    tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = MenuV4Theme.INFO, padV = 6f, padH = 9f, cell = { growX(); padBottom(4f) }) {
                                        if (evSpec != null) {
                                            stockSpriteSocket(evSpec.sprite, placeholder = evSpec.fallbackSprite, boxSize = 28f, iconSize = 18f, cell = { size(28f); padRight(8f); align("center") })
                                        }
                                        val symTag = if (ev.symbol.isNotBlank()) "${MenuV4Theme.tint(MenuV4Theme.ACCENT, "【${evSpec?.name ?: ev.symbol}】")} " else ""
                                        label(
                                            "$symTag${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, ev.text)}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#${ev.pulse}")}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                    }
                                    row()
                                }
                            }
                        }

                        val rightBoardColumn: UiContainerScope.() -> Unit = {
                            // 签到风格单笔交易排行榜（默认「单笔惨案榜」）
                            table(cell = { growX(); padBottom(6f) }) {
                                defaults { height(32f); pad(2f); growX(); uniformX(); minWidth(0f) }
                                button(
                                    id = "stock_board_loss",
                                    text = if (boardSubTab == "loss") MenuV4Theme.tint(COLOR_UP, "单笔惨案榜") else MenuV4Theme.tint(STOCK_TEXT_BODY, "单笔惨案榜"),
                                    style = if (boardSubTab == "loss") "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                                    checked = boardSubTab == "loss",
                                    action = action("stock_board_pick_loss") { boardSubTab = "loss"; menu.send() },
                                )
                                button(
                                    id = "stock_board_trades",
                                    text = if (boardSubTab == "trades") MenuV4Theme.tint(MenuV4Theme.INFO, "单笔成交榜") else MenuV4Theme.tint(STOCK_TEXT_BODY, "单笔成交榜"),
                                    style = if (boardSubTab == "trades") "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                                    checked = boardSubTab == "trades",
                                    action = action("stock_board_pick_trades") { boardSubTab = "trades"; menu.send() },
                                )
                                button(
                                    id = "stock_board_profit",
                                    text = if (boardSubTab == "profit") MenuV4Theme.tint(MenuV4Theme.ACCENT, "今日收益榜") else MenuV4Theme.tint(STOCK_TEXT_BODY, "今日收益榜"),
                                    style = if (boardSubTab == "profit") "flatTogglet" else MenuV4Theme.SURFACE_CARD,
                                    checked = boardSubTab == "profit",
                                    action = action("stock_board_pick_profit") { boardSubTab = "profit"; menu.send() },
                                )
                            }
                            row()

                            when (boardSubTab) {
                                "loss" -> {
                                    accentGroupHeading("单笔大亏惨案榜 Top ${singleLossTop.size.coerceAtLeast(1).coerceAtMost(12)}", accentColor = MenuV4Theme.DANGER)
                                    row()
                                    if (singleLossTop.isEmpty()) {
                                        tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                            label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无单笔亏损上榜记录，保持理性、远离高倍杠杆！"), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                        }
                                    } else {
                                        singleLossTop.take(10).forEachIndexed { idx, entry ->
                                            val sp = resolveSymbolSpec(entry.symbol, market)
                                            val rankColor = when (idx) {
                                                0 -> "#ffd37f"
                                                1 -> "#d6dde8"
                                                2 -> "#e09f67"
                                                else -> MenuV4Theme.DANGER
                                            }
                                            val (stLabel, stColor) = positionStatusLabel(entry.status)
                                            val modeTag = if (entry.kind == "LEVERAGE") {
                                                val d = if (entry.side.equals("SHORT", ignoreCase = true)) "做空" else "做多"
                                                "${entry.leverage}x $d · $stLabel"
                                            } else {
                                                "现货割肉"
                                            }
                                            tintedPlate(bgColor = if (idx < 3) STOCK_BG_ALERT_RED else STOCK_BG_SURFACE_ALT, accentBarColor = rankColor, padV = 6f, padH = 9f, cell = { growX(); padBottom(3f) }) {
                                                label(
                                                    MenuV4Theme.tint(rankColor, "#${idx + 1}"),
                                                    style = "outlineLabel",
                                                    align = "center",
                                                    cell = { width(28f); padRight(5f) },
                                                )
                                                stockSpriteSocket(
                                                    sprite = sp?.sprite ?: MenuV4Theme.itemSprite("titanium"),
                                                    placeholder = sp?.fallbackSprite ?: "star",
                                                    boxSize = 26f,
                                                    iconSize = 18f,
                                                    cell = { size(26f); padRight(7f); align("center") },
                                                )
                                                table(align = "left", cell = { growX(); minWidth(0f); padRight(6f) }) {
                                                    label(
                                                        "${MenuV4Theme.tint(STOCK_TEXT_STRONG, entry.name)}  ${MenuV4Theme.tint(STOCK_TEXT_HINT, sp?.name ?: entry.symbol)}",
                                                        align = "left",
                                                        wrap = true,
                                                        cell = { growX(); minWidth(0f) },
                                                    )
                                                    row()
                                                    label(
                                                        "${MenuV4Theme.tint(stColor, modeTag)}  ·  ${MenuV4Theme.tint(STOCK_TEXT_HINT, formatRelativeTime(entry.settledAt))}",
                                                        align = "left",
                                                        cell = { growX(); minWidth(0f); padTop(1f) },
                                                    )
                                                }
                                                label(
                                                    MenuV4Theme.tint(COLOR_DOWN, "-${formatMdc(abs(entry.realizedPnlMdc))} MDC"),
                                                    style = "outlineLabel",
                                                    align = "right",
                                                    cell = { padLeft(4f) },
                                                )
                                            }
                                            row()
                                        }
                                    }
                                }
                                "trades" -> {
                                    accentGroupHeading("最新单笔结算成交 (${singleTradeTop.size.coerceAtMost(10)} 条)", accentColor = MenuV4Theme.INFO)
                                    row()
                                    if (singleTradeTop.isEmpty()) {
                                        tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                            label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无已结算单笔成交记录。"), align = "left")
                                        }
                                    } else {
                                        singleTradeTop.take(10).forEachIndexed { idx, entry ->
                                            val sp = resolveSymbolSpec(entry.symbol, market)
                                            val (stLabel, stColor) = positionStatusLabel(entry.status)
                                            val modeTag = if (entry.kind == "LEVERAGE") {
                                                val d = if (entry.side.equals("SHORT", ignoreCase = true)) "做空" else "做多"
                                                "${entry.leverage}x $d · $stLabel"
                                            } else {
                                                "现货卖出"
                                            }
                                            val barCol = if (entry.realizedPnlMdc >= 0L) COLOR_UP else COLOR_DOWN
                                            tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = barCol, padV = 6f, padH = 9f, cell = { growX(); padBottom(3f) }) {
                                                label(
                                                    MenuV4Theme.tint(STOCK_TEXT_HINT, "#${idx + 1}"),
                                                    align = "center",
                                                    cell = { width(26f); padRight(5f) },
                                                )
                                                stockSpriteSocket(
                                                    sprite = sp?.sprite ?: MenuV4Theme.itemSprite("titanium"),
                                                    placeholder = sp?.fallbackSprite ?: "star",
                                                    boxSize = 26f,
                                                    iconSize = 18f,
                                                    cell = { size(26f); padRight(7f); align("center") },
                                                )
                                                table(align = "left", cell = { growX(); minWidth(0f); padRight(6f) }) {
                                                    label(
                                                        "${MenuV4Theme.tint(STOCK_TEXT_STRONG, entry.name)}  ${MenuV4Theme.tint(STOCK_TEXT_HINT, sp?.name ?: entry.symbol)}",
                                                        align = "left",
                                                        wrap = true,
                                                        cell = { growX(); minWidth(0f) },
                                                    )
                                                    row()
                                                    label(
                                                        "${MenuV4Theme.tint(stColor, modeTag)}  ·  ${MenuV4Theme.tint(STOCK_TEXT_HINT, formatRelativeTime(entry.settledAt))}",
                                                        align = "left",
                                                        cell = { growX(); minWidth(0f); padTop(1f) },
                                                    )
                                                }
                                                label(
                                                    "${signedMdcMarkup(entry.realizedPnlMdc)} MDC",
                                                    align = "right",
                                                    cell = { padLeft(4f) },
                                                )
                                            }
                                            row()
                                        }
                                    }
                                }
                                else -> {
                                    val topLabel = if (profitTop.isEmpty()) "今日收益榜 Top 10" else "今日收益榜 Top ${profitTop.size.coerceAtMost(10)}"
                                    accentGroupHeading(topLabel, accentColor = COLOR_UP)
                                    row()
                                    if (profitTop.isEmpty()) {
                                        tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                            label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "今日暂无已实现收益上榜玩家。"), align = "left")
                                        }
                                    } else {
                                        profitTop.forEachIndexed { idx, entry ->
                                            val t = StockPlanTier.fromCode(entry.planTier)
                                            val rankColor = when (idx) {
                                                0 -> "#ffd37f"
                                                1 -> "#d6dde8"
                                                2 -> "#e09f67"
                                                else -> MenuV4Theme.TEXT_MUTED
                                            }
                                            tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = rankColor, padV = 6f, padH = 9f, cell = { growX(); padBottom(3f) }) {
                                                label(
                                                    "${MenuV4Theme.tint(rankColor, "#${idx + 1}")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, entry.name)}  ${MenuV4Theme.tint(t.colorHex, "【${t.label}】")}",
                                                    align = "left",
                                                    wrap = true,
                                                    cell = { growX(); minWidth(0f) },
                                                )
                                                label("${signedMdcMarkup(entry.valueMdc)} MDC", align = "right", cell = { padLeft(8f) })
                                            }
                                            row()
                                        }
                                    }
                                }
                            }
                            row()

                            accentGroupHeading("高档会员排面", accentColor = MenuV4Theme.EPIC)
                            row()
                            if (subTop.isEmpty()) {
                                tintedPlate(bgColor = STOCK_BG_SURFACE, cell = { growX(); padBottom(6f) }) {
                                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "暂无 Plus / Pro / Ultra 会员记录。"), align = "left")
                                }
                            } else {
                                subTop.forEachIndexed { idx, entry ->
                                    val t = StockPlanTier.fromCode(entry.planTier)
                                    tintedPlate(bgColor = STOCK_BG_SURFACE_ALT, accentBarColor = t.colorHex, padV = 6f, padH = 9f, cell = { growX(); padBottom(3f) }) {
                                        label(
                                            "${MenuV4Theme.tint(t.colorHex, "#${idx + 1} 【${t.label}】")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, entry.name)}",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); minWidth(0f) },
                                        )
                                        label(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "累计 ${formatMdc(entry.valueMdc)} MDC"), align = "right", cell = { padLeft(8f) })
                                    }
                                    row()
                                }
                            }
                        }

                        if (!isMobile) {
                            table(align = "top", cell = { width(1108f); padTop(4f) }) {
                                defaults { align("top") }
                                table(align = "top", cell = { width(580f); growY(); align("top") }) {
                                    defaults { minWidth(0f); maxWidth(580f) }
                                    leftNewsColumn()
                                }
                                table(align = "top", cell = { width(516f); padLeft(12f); growY(); align("top") }) {
                                    defaults { minWidth(0f); maxWidth(516f) }
                                    rightBoardColumn()
                                }
                            }
                        } else {
                            stockSingleColumn(isMobile = true, compactWidth = 404f, padTop = 4f) { _ ->
                                leftNewsColumn()
                                row()
                                rightBoardColumn()
                            }
                        }
                    }
                }
                row()
                label(
                    MenuV4Theme.tint(
                        STOCK_TEXT_HINT,
                        "本玩法仅供娱乐与风险警醒：系统机制赔本概率高于盈利，行情充满不确定性，请勿在现实中模仿高倍交易或参与任何赌博行为！",
                    ),
                    align = "center",
                    wrap = true,
                    cell = { growX(); minWidth(0f); padTop(8f); padBottom(6f) },
                )
            }
        }
    }

    trackMainSession(player, menu) { autoRefresh }
    try {
        menu.send().awaitWithTimeout(60.minutes)
    } finally {
        untrackMainSession(player, menu)
    }
}
