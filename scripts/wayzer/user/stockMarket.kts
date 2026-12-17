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
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveModal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.game.Gamemode
import wayzer.MapManager
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.ForumPostCreatedEvent
import wayzer.lib.LotteryDrawnEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.PlayerLikedEvent
import wayzer.lib.PlayerRecognizedEvent
import wayzer.lib.RedPacketSentEvent
import wayzer.lib.ShopPurchaseEvent
import wayzer.lib.isDatabaseFeatureEnabled
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds

private val trustLevel = contextScript<TrustLevel>()
private val seniorityLevel = contextScript<SeniorityLevel>()
private val trustPoint = contextScript<TrustPoint>()
private val riskAgreement = contextScript<RiskAgreement>()

// ---- 配置项（适配 main 主服与 mdc-do 分服差异化经济参数） ----
private val dailyTransferInCapMdc by config.key(5_000L, "单日银证转入上限(MDC)")
private val dailyTransferOutCapMdc by config.key(10_000L, "单日银证转出上限(MDC，0为不限)")
private val transferOutCooldownSeconds by config.key(300, "银证转出冷却时间(秒，0为不限)")
private val allowPlayerOrderBookMatching by config.key(false, "是否允许玩家间限价挂单撮合（默认关闭，仅走系统做市商报价以防跨IP对敲）")
private val maxLimitDeviationBps by config.key(200, "限价委托相对系统基准价最大允许偏离(万分比，默认200=±2%)")
private val enableGlobalBroadcast by config.key(false, "是否允许向全服公屏广播模拟盘快讯（默认关闭以防刷屏诱导）")
private val spotFeeBps by config.key(20, "现货交易手续费(万分比，默认20=0.2%)")
private val minOrderFeeMdc by config.key(1L, "单笔成交保底手续费(MDC)")
private val minOrderNotionalMdc by config.key(100L, "单笔最小成交金额(MDC)")
private val dailyLimitBps by config.key(1000, "单交易日涨跌停幅度(万分比，默认1000=10%)")
private val ipoDay1LimitBps by config.key(2000, "IPO上市首日涨跌停幅度(万分比，默认2000=20%)")
private val maxHoldingPctBps by config.key(1500, "单人单股最大持仓占比(万分比，默认1500=15%)")
private val makerDailyCapMdc by config.key(50_000L, "系统做市商单日净买出资金上限(MDC)")
private val makerBaseSpreadBps by config.key(50, "系统做市商基础半价差(万分比，默认50=0.5%)")
private val marginFeeBps by config.key(2, "杠杆交易开平仓手续费(万分比，默认2=0.02%)")
private val minMarginHoldSeconds by config.key(120, "杠杆开仓最短手动平仓冷却(秒，0为不限制)")
private val maxDailyMarginProfitMdc by config.key(1_500L, "单账号每日杠杆风险池净盈利上限(MDC，0为不限)")
private val maxMarginNotionalMdc by config.key(50_000L, "单人单股最大杠杆名义持仓上限(MDC)")
private val minMarginMdc by config.key(10L, "单笔杠杆开仓最低保证金(MDC)")
private val maxOpenOrdersPerSymbol by config.key(10, "单人单股最多同时活跃限价挂单数")
private val cancelCooldownMs by config.key(3_000L, "撤单操作冷却时间(毫秒)")
private val newsCooldownMs by config.key(180_000L, "自动模拟盘快讯触发冷却时间(毫秒)")
private val minEffectiveRoundMinutes by config.key(15, "推进1个交易日所需的最低累计有效对局时长(分钟)")
private val autoRolloverRoundMinutes by config.key(90, "单局持续开市自动强制切日时长(分钟)")
private val bigTradeAlertMdc by config.key(5_000L, "全服大单成交快讯播报门槛(MDC)")
private val requiredSeniorityLevel by config.key(2, "模拟盘开户与交易最低资历等级")
private val pvpMarketHalted by config.key(true, "地图为PvP模式时是否休市停盘禁止交易")
private val stockStatsOutputPath by config.key("stats/stock-market.json", "模拟盘行情K线只读JSON输出路径(相对config目录)")

private val STOCK_DATE_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(MdtStorage.SHANGHAI_ZONE)
private val BROADCAST_COOLDOWN_MS = 60_000L
private val MARGIN_TIER_CAP_NOTE =
    "档位本金上限：1–10x 最多 5000 MDC ｜ 11–100x 最多 500 MDC\n101–500x 最多 100 MDC ｜ 501–1000x 最多 50 MDC（严禁穿仓）"

private val DEFAULT_STOCK_SEEDS = listOf(
    MdtStorage.StockSymbolSeed(
        symbol = "MDTIDX",
        name = "MDT 综合指数",
        sector = "综合大盘",
        isIndex = true,
        totalShares = 0L,
        makerShares = 0L,
        basePriceMilli = 100_000L,
    ),
    MdtStorage.StockSymbolSeed(
        symbol = "LOTT",
        name = "幸运补给工坊",
        sector = "社区抽奖",
        isIndex = false,
        totalShares = 100_000L,
        makerShares = 60_000L,
        basePriceMilli = 120_000L,
    ),
    MdtStorage.StockSymbolSeed(
        symbol = "KRMI",
        name = "久留美签到驿站",
        sector = "社区签到",
        isIndex = false,
        totalShares = 100_000L,
        makerShares = 60_000L,
        basePriceMilli = 150_000L,
    ),
    MdtStorage.StockSymbolSeed(
        symbol = "MILT",
        name = "星际军工重工",
        sector = "技能战备",
        isIndex = false,
        totalShares = 100_000L,
        makerShares = 60_000L,
        basePriceMilli = 200_000L,
    ),
    MdtStorage.StockSymbolSeed(
        symbol = "MEDI",
        name = "社区文娱传媒",
        sector = "论坛口碑",
        isIndex = false,
        totalShares = 100_000L,
        makerShares = 60_000L,
        basePriceMilli = 100_000L,
    ),
    MdtStorage.StockSymbolSeed(
        symbol = "INFRA",
        name = "基建能源资源",
        sector = "对局建设",
        isIndex = false,
        totalShares = 100_000L,
        makerShares = 60_000L,
        basePriceMilli = 180_000L,
    ),
)

private enum class MarketStatus(val code: String, val label: String, val colorHex: String) {
    OPEN("OPEN", "开市交易", MenuV4Theme.SUCCESS),
    HALTED_PVP("HALTED_PVP", "PvP休市停盘", MenuV4Theme.DANGER),
    HALTED_SANDBOX("HALTED_SANDBOX", "沙盒/编辑休市", MenuV4Theme.WARNING),
    CLOSED_ADMIN("CLOSED_ADMIN", "管理停用(仅退场)", MenuV4Theme.TEXT_MUTED),
}

private enum class StockTab(val code: String, val label: String) {
    MARKET("market", "大盘"),
    POSITIONS("positions", "现货"),
    MARGIN("margin", "杠杆"),
    ORDERS("orders", "挂单"),
    IPO("ipo", "IPO"),
    NEWS("news", "快讯"),
    TRANSFER("transfer", "转账"),
    AUDITS("audits", "流水"),
}

private val marketMutex = Mutex()
@Volatile private var cachedMarketSnapshot = MdtStorage.StockMarketSnapshot()
@Volatile private var gameRoundGeneration = 0L
@Volatile private var settledThisRound = false
@Volatile private var inRoundActiveMillis = 0L
@Volatile private var lastExportedStatusCode = ""

private val activeMenus = ConcurrentHashMap.newKeySet<MenuV4>()

private fun trackStockMenu(menu: MenuV4) {
    activeMenus.add(menu)
}

private fun untrackStockMenu(menu: MenuV4?) {
    if (menu != null) activeMenus.remove(menu)
}
private val alertSubscribedUids = ConcurrentHashMap.newKeySet<String>()
private val symbolBroadcastAt = ConcurrentHashMap<String, Long>()
private val cancelCooldownAt = ConcurrentHashMap<String, Long>()
private val autoNewsAtBySymbol = ConcurrentHashMap<String, Long>()
@Volatile private var lastMacroNewsAtMs = 0L

// 基本面事件周期计数器（仅在 OPEN 状态下采集，内存原子累加、零主线程 IO）
private val fundLottDraws = AtomicInteger(0)
private val fundLottHighHits = AtomicInteger(0)
private val fundMiltShopBuys = AtomicInteger(0)
private val fundMediPosts = AtomicInteger(0)
private val fundMediSocials = AtomicInteger(0)
private val fundMediRedPackets = AtomicInteger(0)
private val fundInfraBuilds = AtomicInteger(0)
private val fundActivePlayerTicks = AtomicLong(0L)

private fun stockEnabled(): Boolean = isDatabaseFeatureEnabled(DatabaseFeature.StockMarket)

private fun isCurrentPvpMap(): Boolean {
    if (state.rules.pvp) return true
    return runCatching { MapManager.current.mode == Gamemode.pvp }.getOrDefault(false)
}

private fun isCurrentSandboxMap(): Boolean {
    return state.rules.infiniteResources ||
        state.rules.editor ||
        state.rules.tags.getBool("@unlimited")
}

private fun currentMarketStatus(): MarketStatus = when {
    !stockEnabled() -> MarketStatus.CLOSED_ADMIN
    pvpMarketHalted && isCurrentPvpMap() -> MarketStatus.HALTED_PVP
    isCurrentSandboxMap() -> MarketStatus.HALTED_SANDBOX
    else -> MarketStatus.OPEN
}

private fun marketStatusDeniedMessage(status: MarketStatus): String = when (status) {
    MarketStatus.HALTED_PVP -> "[red]当前为 PvP 对战模式，社区生态模拟盘休市停盘，暂停一切买入、卖出、挂单与撮合交易！"
    MarketStatus.HALTED_SANDBOX -> "[yellow]当前为沙盒/编辑器/无限资源模式，社区生态模拟盘休市停盘，禁止交易与基本面采集。"
    MarketStatus.CLOSED_ADMIN -> "[red]社区生态模拟盘当前处于管理员停用（控制退场）状态：禁止转入、现货买卖、新开杠杆与打新；仍可查看行情、撤单、杠杆平仓与资金转出。"
    MarketStatus.OPEN -> ""
}

private fun formatPrice(milli: Long): String =
    BigDecimal.valueOf(milli, 3).stripTrailingZeros().let {
        if (it.scale() < 2) it.setScale(2, RoundingMode.UNNECESSARY) else it
    }.toPlainString()

private fun parsePriceMilli(raw: String): Long? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null
    val bd = clean.toBigDecimalOrNull() ?: return null
    if (bd <= BigDecimal.ZERO) return null
    return runCatching {
        bd.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact()
    }.getOrNull()
}

private fun formatPct(currentMilli: Long, baseMilli: Long): String {
    if (baseMilli <= 0L) return "0.00%"
    val pct = (currentMilli - baseMilli) * 100.0 / baseMilli.toDouble()
    val sign = if (pct > 0.0001) "+" else ""
    return String.format(Locale.ROOT, "%s%.2f%%", sign, pct)
}

private fun changeColor(currentMilli: Long, baseMilli: Long): String = when {
    currentMilli > baseMilli -> MenuV4Theme.SUCCESS
    currentMilli < baseMilli -> MenuV4Theme.DANGER
    else -> MenuV4Theme.TEXT_SECONDARY
}

private fun priceChangePct(current: Long, base: Long): Double? =
    if (base > 0L && current > 0L) (current.toDouble() / base.toDouble() - 1.0) * 100.0 else null

private fun quoteDeltaText(current: Long, base: Long): String = when {
    priceChangePct(current, base) == null -> "暂无昨收"
    current == base -> "较昨收 0.00% 持平"
    current > base -> "较昨收 ${formatPct(current, base)} 上涨"
    else -> "较昨收 ${formatPct(current, base)} 下跌"
}

private data class MarketTrendPoint(val day: Int, val pct: Double)

private fun marketTrendPoints(bars: List<MdtStorage.StockBarRecord>, tradingDay: Int): List<MarketTrendPoint> =
    bars.asSequence()
        .filter { it.tradingDay <= tradingDay }
        .mapNotNull { bar -> priceChangePct(bar.closeMilli, bar.openMilli)?.let { MarketTrendPoint(bar.tradingDay, it) } }
        .sortedBy { it.day }
        .toList()
        .takeLast(12)

private fun UiContainerScope.marketTrendPanel(
    title: String,
    bars: List<MdtStorage.StockBarRecord>,
    tradingDay: Int,
    latestPrice: Long?,
    previousClose: Long?,
    compact: Boolean = false,
) {
    val points = marketTrendPoints(bars, tradingDay)
    val halfHeight = if (compact) 21f else 30f
    val barWidth = if (compact) 12f else 17f
    val absLimit = kotlin.math.ceil(points.maxOfOrNull { abs(it.pct) } ?: 0.0).coerceAtLeast(1.0)
    val accent = if (latestPrice != null && previousClose != null) changeColor(latestPrice, previousClose) else MenuV4Theme.TEXT_SECONDARY
    val price = latestPrice?.let(::formatPrice) ?: "—"
    val change = if (latestPrice != null && previousClose != null) quoteDeltaText(latestPrice, previousClose) else "等待行情"
    table(background = MenuV4Theme.SURFACE_CARD_BG, margin = if (compact) 8f else 12f,
        cell = { growX(); minWidth(0f); padBottom(8f) }) {
        table(cell = { growX(); minWidth(0f) }) {
            table(align = "left", cell = { growX(); minWidth(0f) }) {
                label("[#9eafc4]$title[]", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                row()
                label("[white]$price[]", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
            }
            label("[$accent]$change[]", align = "right", wrap = true, cell = { minWidth(0f); padLeft(6f) })
        }
        row()
        if (points.size < 2) {
            label("[#9eafc4]交易日数据不足，累计两个有记录的交易日后显示涨跌图。[]",
                align = "left", wrap = true, cell = { growX(); minWidth(0f); padTop(7f) })
        } else {
            label("[#9eafc4]最近 ${points.size} 个有记录的交易日 · 相对当日开盘价 · 纵轴 ±${absLimit.roundToLong()}%[]",
                align = "left", wrap = true, cell = { growX(); minWidth(0f); padTop(6f); padBottom(4f) })
            row()
            table(cell = { growX(); minWidth(0f) }) {
                points.forEach { point ->
                    table(align = "bottom", cell = { growX(); uniformX(); height(halfHeight); minWidth(0f); padLeft(2f); padRight(2f) }) {
                        if (abs(point.pct) < 0.0001) {
                            image("whiteui", width = barWidth, height = 2f, scaling = Scaling.stretch,
                                color = MenuV4Theme.TEXT_MUTED, cell = { width(barWidth); height(2f) })
                        } else if (point.pct > 0.0) {
                            val h = ((point.pct / absLimit) * halfHeight).toFloat().coerceIn(2f, halfHeight)
                            image("whiteui", width = barWidth, height = h, scaling = Scaling.stretch,
                                color = MenuV4Theme.SUCCESS, cell = { width(barWidth); height(h) })
                        }
                    }
                }
            }
            row()
            divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 0f)
            row()
            table(cell = { growX(); minWidth(0f) }) {
                points.forEach { point ->
                    table(align = "top", cell = { growX(); uniformX(); height(halfHeight); minWidth(0f); padLeft(2f); padRight(2f) }) {
                        if (point.pct < -0.0001) {
                            val h = ((abs(point.pct) / absLimit) * halfHeight).toFloat().coerceIn(2f, halfHeight)
                            image("whiteui", width = barWidth, height = h, scaling = Scaling.stretch,
                                color = MenuV4Theme.DANGER, cell = { width(barWidth); height(h) })
                        }
                    }
                }
            }
            row()
            table(cell = { growX(); minWidth(0f); padTop(4f) }) {
                label("[#9eafc4]第 ${points.first().day} 日[]", align = "left", cell = { growX(); minWidth(0f) })
                label("[#9eafc4]第 ${points.last().day} 日[]", align = "right", cell = { minWidth(0f) })
            }
        }
    }
}

private fun checkAccountEligibility(player: Player): Pair<Boolean, String> {
    val uid = PlayerData[player].id
    if (!PlayerData[player].authed || !MdtStorage.isPersistentAccountUid(uid)) {
        return false to "[yellow]未登录游客无法参与社区生态模拟盘，请先使用 [gold]/login[] 或 [gold]/register[]。"
    }
    val seniority = with(seniorityLevel) { getSeniorityLevel(player) }
    val trust4 = with(trustLevel) { isTrustAdmin(player) } || player.admin
    if (!trust4 && seniority < requiredSeniorityLevel) {
        return false to "[yellow]模拟盘开户需要 [cyan]资历 $requiredSeniorityLevel 级[yellow]（当前资历 $seniority 级），请先通过在线时长与累计 MDC 提升资历。"
    }
    return true to ""
}

// dead resetFundamentalCounters removed

private data class FundamentalSnapshot(
    val lottDraws: Int,
    val lottHits: Int,
    val miltBuys: Int,
    val mediPosts: Int,
    val mediSocials: Int,
    val mediPackets: Int,
    val infraBuilds: Int,
    val activeTicks: Long,
)

private fun snapshotFundamentalCounters(): FundamentalSnapshot = FundamentalSnapshot(
    lottDraws = fundLottDraws.get(),
    lottHits = fundLottHighHits.get(),
    miltBuys = fundMiltShopBuys.get(),
    mediPosts = fundMediPosts.get(),
    mediSocials = fundMediSocials.get(),
    mediPackets = fundMediRedPackets.get(),
    infraBuilds = fundInfraBuilds.get(),
    activeTicks = fundActivePlayerTicks.get(),
)

private fun consumeFundamentalCounters(used: FundamentalSnapshot) {
    if (used.lottDraws != 0) fundLottDraws.addAndGet(-used.lottDraws)
    if (used.lottHits != 0) fundLottHighHits.addAndGet(-used.lottHits)
    if (used.miltBuys != 0) fundMiltShopBuys.addAndGet(-used.miltBuys)
    if (used.mediPosts != 0) fundMediPosts.addAndGet(-used.mediPosts)
    if (used.mediSocials != 0) fundMediSocials.addAndGet(-used.mediSocials)
    if (used.mediPackets != 0) fundMediRedPackets.addAndGet(-used.mediPackets)
    if (used.infraBuilds != 0) fundInfraBuilds.addAndGet(-used.infraBuilds)
    if (used.activeTicks != 0L) fundActivePlayerTicks.addAndGet(-used.activeTicks)
}

private fun computeAnchorTargetsLocked(
    snapshot: MdtStorage.StockMarketSnapshot,
    todaySignIn: MdtStorage.SignInTodayStats,
    f: FundamentalSnapshot,
): Map<String, Long> {
    val lottDraws = f.lottDraws
    val lottHits = f.lottHits
    val miltBuys = f.miltBuys
    val mediPosts = f.mediPosts
    val mediSocials = f.mediSocials
    val mediPackets = f.mediPackets
    val infraBuilds = f.infraBuilds
    val activeTicks = f.activeTicks

    // 有界基本面偏离模型：结合系统生态活跃与均值回归，单日锚定变动严格控制在 ±4% 内
    fun nextAnchor(sym: MdtStorage.StockSymbolRecord, activityScore: Double): Long {
        val base = sym.basePriceMilli.toDouble()
        val curAnchor = sym.anchorPriceMilli.toDouble()
        val meanReversion = ((base - curAnchor) / base) * 0.12
        val impulse = activityScore.coerceIn(-0.03, 0.035)
        val deltaRatio = (meanReversion + impulse).coerceIn(-0.04, 0.04)
        return (curAnchor * (1.0 + deltaRatio)).roundToLong().coerceAtLeast(10_000L)
    }

    val targets = linkedMapOf<String, Long>()
    snapshot.symbols.filter { !it.isIndex }.forEach { sym ->
        val score = when (sym.symbol) {
            "LOTT" -> (lottDraws.coerceAtMost(120) * 0.00025) + (lottHits.coerceAtMost(20) * 0.001) - 0.006
            "KRMI" -> ((todaySignIn.gambleCount + todaySignIn.kurumiCount * 2).coerceAtMost(80) * 0.0004) - 0.006
            "MILT" -> (miltBuys.coerceAtMost(40) * 0.0008) + (activeTicks.coerceAtMost(300L) * 0.00004) - 0.006
            "MEDI" -> (mediPosts.coerceAtMost(15) * 0.0012) + ((mediSocials + mediPackets).coerceAtMost(80) * 0.00025) - 0.005
            "INFRA" -> (infraBuilds.coerceAtMost(800) * 0.00003) + (activeTicks.coerceAtMost(400L) * 0.00005) - 0.007
            else -> 0.0
        }
        targets[sym.symbol] = nextAnchor(sym, score)
    }
    return targets
}

private fun clientIpOf(player: Player): String =
    runCatching { player.con?.address ?: "" }.getOrDefault("")

private fun stockStatsOutputFile(): File = File(Vars.dataDirectory.file(), stockStatsOutputPath)

private fun jsonEsc(raw: String?): String {
    if (raw == null) return "null"
    val sb = StringBuilder(raw.length + 8)
    sb.append('"')
    for (ch in raw) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}

private fun buildStockMarketJson(snap: MdtStorage.StockMarketSnapshot, status: MarketStatus, roundMs: Long): String {
    val nowMs = System.currentTimeMillis()
    val sb = StringBuilder(8192)
    sb.append("{\n")
    sb.append("  \"schema\": 1,\n")
    sb.append("  \"generatedAt\": ").append(jsonEsc(Instant.ofEpochMilli(nowMs).toString())).append(",\n")
    sb.append("  \"generatedAtMs\": ").append(nowMs).append(",\n")
    sb.append("  \"marketStatus\": ").append(jsonEsc(status.code)).append(",\n")
    sb.append("  \"marketLabel\": ").append(jsonEsc(status.label)).append(",\n")
    sb.append("  \"tradingDay\": ").append(snap.tradingDay).append(",\n")
    sb.append("  \"activeRoundMillis\": ").append(snap.activeRoundMillis + roundMs).append(",\n")
    sb.append("  \"minEffectiveRoundMinutes\": ").append(minEffectiveRoundMinutes).append(",\n")
    sb.append("  \"autoRolloverRoundMinutes\": ").append(autoRolloverRoundMinutes).append(",\n")
    sb.append("  \"insurancePoolMdc\": ").append(snap.insurancePoolMdc).append(",\n")
    sb.append("  \"burnedFeeMdc\": ").append(snap.burnedFeeMdc).append(",\n")
    sb.append("  \"makerDailyNetSpentMdc\": ").append(snap.makerDailyNetSpentMdc).append(",\n")

    sb.append("  \"symbols\": [\n")
    snap.symbols.forEachIndexed { idx, sym ->
        if (idx > 0) sb.append(",\n")
        val markMilli = if (sym.isIndex) sym.lastPriceMilli else MdtStorage.computeStockMarkPriceMilli(sym.anchorPriceMilli)
        sb.append("    {\n")
        sb.append("      \"symbol\": ").append(jsonEsc(sym.symbol)).append(",\n")
        sb.append("      \"name\": ").append(jsonEsc(sym.name)).append(",\n")
        sb.append("      \"sector\": ").append(jsonEsc(sym.sector)).append(",\n")
        sb.append("      \"isIndex\": ").append(sym.isIndex).append(",\n")
        sb.append("      \"ipoListedDay\": ").append(sym.ipoListedDay).append(",\n")
        sb.append("      \"totalShares\": ").append(sym.totalShares).append(",\n")
        sb.append("      \"makerShares\": ").append(sym.makerShares).append(",\n")
        sb.append("      \"basePriceMilli\": ").append(sym.basePriceMilli).append(",\n")
        sb.append("      \"lastPriceMilli\": ").append(sym.lastPriceMilli).append(",\n")
        sb.append("      \"anchorPriceMilli\": ").append(sym.anchorPriceMilli).append(",\n")
        sb.append("      \"prevCloseMilli\": ").append(sym.prevCloseMilli).append(",\n")
        sb.append("      \"dayOpenMilli\": ").append(sym.dayOpenMilli).append(",\n")
        sb.append("      \"dayHighMilli\": ").append(sym.dayHighMilli).append(",\n")
        sb.append("      \"dayLowMilli\": ").append(sym.dayLowMilli).append(",\n")
        sb.append("      \"dayVolume\": ").append(sym.dayVolume).append(",\n")
        sb.append("      \"dayTurnoverMdc\": ").append(sym.dayTurnoverMdc).append(",\n")
        sb.append("      \"limitDownMilli\": ").append(sym.limitDownMilli).append(",\n")
        sb.append("      \"limitUpMilli\": ").append(sym.limitUpMilli).append(",\n")
        sb.append("      \"makerBidMilli\": ").append(sym.makerBidMilli).append(",\n")
        sb.append("      \"makerAskMilli\": ").append(sym.makerAskMilli).append(",\n")
        sb.append("      \"markPriceMilli\": ").append(markMilli).append(",\n")

        val bars = snap.barsBySymbol[sym.symbol].orEmpty()
        sb.append("      \"bars\": [")
        bars.forEachIndexed { bi, b ->
            if (bi > 0) sb.append(',')
            sb.append("{\"day\":").append(b.tradingDay)
                .append(",\"openMilli\":").append(b.openMilli)
                .append(",\"highMilli\":").append(b.highMilli)
                .append(",\"lowMilli\":").append(b.lowMilli)
                .append(",\"closeMilli\":").append(b.closeMilli)
                .append(",\"volume\":").append(b.volume)
                .append(",\"turnoverMdc\":").append(b.turnoverMdc).append('}')
        }
        sb.append("],\n")

        val bids = snap.bidsBySymbol[sym.symbol].orEmpty()
        sb.append("      \"bids\": [")
        bids.forEachIndexed { bi, lv ->
            if (bi > 0) sb.append(',')
            sb.append("{\"priceMilli\":").append(lv.priceMilli)
                .append(",\"qty\":").append(lv.totalRemainingQty)
                .append(",\"orders\":").append(lv.orderCount)
                .append(",\"isMaker\":").append(lv.isMaker).append('}')
        }
        sb.append("],\n")

        val asks = snap.asksBySymbol[sym.symbol].orEmpty()
        sb.append("      \"asks\": [")
        asks.forEachIndexed { ai, lv ->
            if (ai > 0) sb.append(',')
            sb.append("{\"priceMilli\":").append(lv.priceMilli)
                .append(",\"qty\":").append(lv.totalRemainingQty)
                .append(",\"orders\":").append(lv.orderCount)
                .append(",\"isMaker\":").append(lv.isMaker).append('}')
        }
        sb.append("]\n    }")
    }
    sb.append("\n  ],\n")

    sb.append("  \"openIpos\": [")
    snap.openIpos.forEachIndexed { idx, ipo ->
        if (idx > 0) sb.append(',')
        sb.append("{\"id\":").append(ipo.id)
            .append(",\"symbol\":").append(jsonEsc(ipo.symbol))
            .append(",\"name\":").append(jsonEsc(ipo.name))
            .append(",\"sector\":").append(jsonEsc(ipo.sector))
            .append(",\"issuePriceMilli\":").append(ipo.issuePriceMilli)
            .append(",\"offerShares\":").append(ipo.offerShares)
            .append(",\"totalShares\":").append(ipo.totalShares)
            .append(",\"startDay\":").append(ipo.startDay)
            .append(",\"endDay\":").append(ipo.endDay)
            .append(",\"status\":").append(jsonEsc(ipo.status))
            .append(",\"listedDay\":").append(ipo.listedDay)
            .append(",\"totalSubscribedMdc\":").append(ipo.totalSubscribedMdc).append('}')
    }
    sb.append("],\n")

    sb.append("  \"recentNews\": [")
    snap.recentNews.forEachIndexed { idx, n ->
        if (idx > 0) sb.append(',')
        sb.append("{\"id\":").append(n.id)
            .append(",\"tradingDay\":").append(n.tradingDay)
            .append(",\"symbol\":").append(jsonEsc(n.symbol))
            .append(",\"headline\":").append(jsonEsc(n.headline))
            .append(",\"impactBps\":").append(n.impactBps)
            .append(",\"oldAnchorMilli\":").append(n.oldAnchorMilli)
            .append(",\"newAnchorMilli\":").append(n.newAnchorMilli)
            .append(",\"source\":").append(jsonEsc(n.source))
            .append(",\"createdAtMs\":").append(n.createdAt.toEpochMilli()).append('}')
    }
    sb.append("]\n}\n")
    return sb.toString()
}

private fun writeStockMarketJsonFile(snap: MdtStorage.StockMarketSnapshot, status: MarketStatus = currentMarketStatus()) {
    lastExportedStatusCode = status.code
    val text = buildStockMarketJson(snap, status, inRoundActiveMillis)
    runCatching {
        val target = stockStatsOutputFile()
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }.onFailure { logger.warning("[StockMarket] 导出 stock-market.json 失败: ${it.message}") }
}

private suspend fun refreshMarketSnapshotLocked() {
    val snap = MdtStorage.getStockMarketSnapshot(dailyLimitBps, makerBaseSpreadBps, makerDailyCapMdc)
    cachedMarketSnapshot = snap
    writeStockMarketJsonFile(snap)
}

private fun broadcastStockAlert(msg: String) {
    val subscribed = alertSubscribedUids.toSet()
    val global = enableGlobalBroadcast
    if (!global && subscribed.isEmpty()) return
    launch(Dispatchers.game) {
        Groups.player.forEach { p ->
            val uid = PlayerData[p].id
            if (subscribed.contains(uid) || global) {
                p.sendMessage(msg)
            }
        }
    }
}

private fun maybeBroadcastLiquidations(notices: List<MdtStorage.StockLiquidationNotice>) {
    if (notices.isEmpty()) return
    val shownAll = notices.take(3).joinToString("；") { it.summary }
    val moreAll = if (notices.size > 3) " 等 ${notices.size} 笔" else ""
    logger.warning("[StockMarket] 强平触发记录: $shownAll$moreAll")
    // 严禁公屏广播给其他玩家；按 uid 分组，仅私发给在线被强平本人
    val byUid = notices.filter { it.uid.isNotBlank() }.groupBy { it.uid }
    if (byUid.isEmpty()) return
    launch(Dispatchers.game) {
        byUid.forEach { (uid, items) ->
            val player = Groups.player.firstOrNull { PlayerData[it].id == uid } ?: return@forEach
            val shown = items.take(3).joinToString("；") { it.summary }
            val more = if (items.size > 3) " 等 ${items.size} 笔" else ""
            val msg = "[red]【触发强平保护(零穿仓)】[] [lightgray]$shown$more 已按零穿仓规则触发强平，保证金归入风险保险池。"
            player.sendMessage(msg)
        }
    }
}

private fun maybeBroadcastTradeNotice(result: MdtStorage.StockOrderResult) {
    if (result.liquidatedNotices.isNotEmpty()) {
        maybeBroadcastLiquidations(result.liquidatedNotices)
    }
    val nowMs = System.currentTimeMillis()
    val sym = result.bigTradeSymbol ?: return
    val prev = symbolBroadcastAt[sym] ?: 0L
    if (nowMs - prev < BROADCAST_COOLDOWN_MS && result.hitLimitState == null) return
    symbolBroadcastAt[sym] = nowMs
    val limitTag = when (result.hitLimitState) {
        "UP" -> "[red]【触及涨停】[]"
        "DOWN" -> "[green]【触及跌停】[]"
        else -> "[gold]【大单成交】[]"
    }
    broadcastStockAlert("$limitTag [white]$sym [lightgray]大额成交 [gold]${result.totalNotionalMdc} MDC[lightgray]（输入 /stock 看盘）")
}

private fun maybeTriggerAutoStockNews(symbol: String, headline: String, impactBps: Int) {
    if (currentMarketStatus() != MarketStatus.OPEN) return
    val nowMs = System.currentTimeMillis()
    val prev = autoNewsAtBySymbol[symbol] ?: 0L
    if (nowMs - prev < newsCooldownMs) return
    autoNewsAtBySymbol[symbol] = nowMs
    launch(Dispatchers.IO) {
        val pair = marketMutex.withLock {
            if (currentMarketStatus() != MarketStatus.OPEN) return@withLock null
            val rec = MdtStorage.recordStockNews(
                symbol = symbol,
                headline = headline,
                impactBps = impactBps.coerceIn(-350, 350),
                source = "AUTO",
            )
            val liqs = if (rec != null) {
                MdtStorage.runStockMarginLiquidationSweep(setOf(rec.symbol), marginFeeBps, minOrderFeeMdc, maxDailyMarginProfitMdc)
            } else {
                emptyList()
            }
            refreshMarketSnapshotLocked()
            rec?.let { it to liqs }
        } ?: return@launch
        val (newsRec, liqList) = pair
        val pctStr = String.format(Locale.ROOT, "%+.2f%%", newsRec.impactBps / 100.0)
        val col = if (newsRec.impactBps >= 0) MenuV4Theme.SUCCESS else MenuV4Theme.DANGER
        broadcastStockAlert("[gold]【模拟盘快讯】[] [white]${newsRec.symbol}[] [$col]($pctStr)[] [lightgray]${newsRec.headline}")
        maybeBroadcastLiquidations(liqList)
    }
}

private fun maybeEmitRandomMacroNews(snap: MdtStorage.StockMarketSnapshot) {
    if (currentMarketStatus() != MarketStatus.OPEN) return
    val nowMs = System.currentTimeMillis()
    val cooldown = newsCooldownMs.coerceAtLeast(30_000L)
    if (nowMs - lastMacroNewsAtMs < cooldown) return
    val candidates = snap.symbols.filter { !it.isIndex && it.status == "ACTIVE" }
    if (candidates.isEmpty()) return
    lastMacroNewsAtMs = nowMs
    val rng = ThreadLocalRandom.current()
    val sym = candidates[rng.nextInt(candidates.size)]
    val base = sym.basePriceMilli.coerceAtLeast(10_000L).toDouble()
    val curAnchor = sym.anchorPriceMilli.coerceAtLeast(10_000L).toDouble()
    val bias = (((base - curAnchor) / base) * 300.0).roundToLong().toInt().coerceIn(-80, 80)
    var rawBps = rng.nextInt(-200, 201) + bias
    if (abs(rawBps) < 35) rawBps = if (rng.nextBoolean()) 65 else -65
    val impact = rawBps.coerceIn(-250, 250)
    val headline = when {
        impact >= 120 -> "${sym.name} 板块基本面热度走强，机构大幅上修预期"
        impact > 0 -> "${sym.name} 生态交投稳步向好，估值重心小幅上移"
        impact <= -120 -> "${sym.name} 行业成本与估值承压，市场下修基本面预期"
        else -> "${sym.name} 盘中宏观情绪趋于谨慎，估值预期微幅下修"
    }
    maybeTriggerAutoStockNews(sym.symbol, headline, impact)
}

private suspend fun flushAndTryRolloverTradingDay(forceAdvance: Boolean, reason: String) {
    val addMs = inRoundActiveMillis
    inRoundActiveMillis = 0L
    val rollover = withContext(Dispatchers.IO) {
        marketMutex.withLock {
            if (addMs > 0L) {
                MdtStorage.accumulateStockRoundMillis(addMs)
            }
            val todayKey = MdtStorage.shanghaiDateString()
            val signInStats = MdtStorage.getSignInTodayStats(todayKey)
            val snap = MdtStorage.getStockMarketSnapshot(dailyLimitBps, makerBaseSpreadBps, makerDailyCapMdc)
            val fSnap = snapshotFundamentalCounters()
            val targets = computeAnchorTargetsLocked(snap, signInStats, fSnap)
            val minMs = minEffectiveRoundMinutes.coerceAtLeast(1) * 60_000L
            val res = MdtStorage.advanceStockTradingDay(
                anchorTargetMilliBySymbol = targets,
                minEffectiveRoundMillis = minMs,
                forceAdvance = forceAdvance,
                limitBps = dailyLimitBps,
                ipoLimitBps = ipoDay1LimitBps,
                marginFeeBps = marginFeeBps,
                minMarginFeeMdc = minOrderFeeMdc,
                maxDailyMarginProfitMdc = maxDailyMarginProfitMdc,
            )
            if (res.advanced) {
                consumeFundamentalCounters(fSnap)
            }
            refreshMarketSnapshotLocked()
            res
        }
    }
    if (rollover.advanced) {
        val idxStr = formatPrice(rollover.indexMilli)
        val pctStr = String.format(Locale.ROOT, "%+.2f%%", rollover.indexChangePct)
        val extras = buildList {
            if (rollover.autoClosedMarginCount > 0) add("高倍杠杆自动日结 ${rollover.autoClosedMarginCount} 笔")
            if (rollover.liquidatedMarginCount > 0) add("强平 ${rollover.liquidatedMarginCount} 笔")
            if (rollover.settledIpoSymbols.isNotEmpty()) add("新股上市 ${rollover.settledIpoSymbols.joinToString(",")}")
        }
        val extraSuffix = if (extras.isNotEmpty()) "｜${extras.joinToString("·")}" else ""
        broadcastStockAlert("[gold]【模拟盘日结 · 第${rollover.newTradingDay}交易日】[] [lightgray]($reason) MDT指数 [white]$idxStr[] ($pctStr)，T+1已解锁$extraSuffix！")
        if (rollover.liquidatedNotices.isNotEmpty()) {
            maybeBroadcastLiquidations(rollover.liquidatedNotices)
        }
    }
}

private suspend fun loadPlayerSnapshotForUi(player: Player): MdtStorage.PlayerStockSnapshot {
    val uid = PlayerData[player].id
    if (!PlayerData[player].authed || !MdtStorage.isPersistentAccountUid(uid)) {
        return MdtStorage.PlayerStockSnapshot(uid = uid)
    }
    val effectiveLevel = with(trustLevel) { getTrustLevelCode(uid, player) }
    val dayKey = MdtStorage.shanghaiDateString()
    return withContext(Dispatchers.IO) {
        MdtStorage.getPlayerStockSnapshot(
            uid = uid,
            dailyCapMdc = dailyTransferInCapMdc,
            dayKey = dayKey,
            isNativeAdmin = player.admin,
            effectiveLevelCode = effectiveLevel,
            dailyTransferOutCapMdc = dailyTransferOutCapMdc,
            transferOutCooldownSeconds = transferOutCooldownSeconds,
        )
    }
}

private fun computePortfolioMarketValueMdc(
    positions: List<MdtStorage.StockPositionRecord>,
    market: MdtStorage.StockMarketSnapshot,
): Long {
    val bySym = market.symbols.associateBy { it.symbol }
    var totalMilli = 0L
    positions.forEach { pos ->
        val price = bySym[pos.symbol]?.lastPriceMilli ?: pos.avgCostMilli
        totalMilli += pos.totalShares * price
    }
    return MdtStorage.roundMilliToIntMdc(totalMilli)
}

private fun closeAllStockMenus() {
    val snapshot = activeMenus.toList()
    activeMenus.clear()
    snapshot.forEach { menu ->
        runCatching { menu.close() }
    }
}

private suspend fun openConfirmActionModal(
    player: Player,
    title: String,
    summaryLines: List<String>,
    confirmLabel: String = "确认执行",
    confirmStyle: String = "flatBordert",
): Boolean {
    var confirmed = false
    var openedConfirm: MenuV4? = null
    try {
        MenuV4.open(
            player = player,
            title = title,
            fillScreen = false,
            timeout = 60.seconds,
            layer = MenuV4Layer.CONFIRM,
        ) {
            val confirmMenu = this
            openedConfirm = confirmMenu
            trackStockMenu(confirmMenu)
            ui {
                val yesAct = action("stk_confirm_yes") {
                    confirmed = true
                    confirmMenu.close()
                }
                val noAct = action("stk_confirm_no") {
                    confirmed = false
                    confirmMenu.close()
                }
                responsiveModal(
                    desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                    compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                    breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                ) {
                    label("[gold]$title[]", align = "left", wrap = true, cell = { growX(); padBottom(6f) })
                    row()
                    summaryLines.forEach { line ->
                        label(line, align = "left", wrap = true, cell = { growX(); padBottom(3f) })
                        row()
                    }
                    divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 6f)
                    row()
                    table(cell = { growX() }) {
                        defaults { uniformX(); growX(); height(40f); pad(3f) }
                        button(
                            text = "[gray]取消",
                            style = "flatBordert",
                            action = noAct,
                        )
                        button(
                            text = "[green]$confirmLabel",
                            style = confirmStyle,
                            action = yesAct,
                        )
                    }
                }
            }
        }
    } finally {
        untrackStockMenu(openedConfirm)
    }
    return confirmed
}

private suspend fun openStockDetailModal(
    player: Player,
    expectedUid: String,
    symbolCode: String,
    initialGen: Long,
    onMutated: suspend () -> Unit,
) {
    if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return
    var tradeMode = "SPOT" // SPOT | MARGIN
    var orderSide = "BUY"
    var orderType = if (allowPlayerOrderBookMatching) "LIMIT" else "MARKET"
    var qtyText = "10"
    var priceText = ""
    var marginSide = "LONG" // LONG | SHORT
    var leverageText = "10"
    var marginAmtText = "50"
    var lastStatusMsg: String? = null
    var pSnap = loadPlayerSnapshotForUi(player)

    var openedModal: MenuV4? = null
    try {
        MenuV4.open(
            player = player,
            title = "社区生态模拟盘标的详情 - $symbolCode",
            fillScreen = false,
            timeout = 180.seconds,
            layer = MenuV4Layer.MODAL,
        ) {
            val modal = this
            openedModal = modal
            trackStockMenu(modal)
        ui {
            val market = cachedMarketSnapshot
            val sym = market.symbols.firstOrNull { it.symbol == symbolCode }
            if (sym == null) {
                responsiveModal {
                    label("[red]未找到标的信息：$symbolCode", align = "center")
                }
                return@ui
            }
            if (priceText.isBlank()) {
                priceText = formatPrice(sym.lastPriceMilli)
            }
            if (!allowPlayerOrderBookMatching && orderType == "LIMIT") {
                orderType = "MARKET"
            }
            val pos = pSnap.positions.firstOrNull { it.symbol == symbolCode }
            val sellable = pos?.sellableShares(market.tradingDay) ?: 0L
            val openMarginCountForSym = pSnap.marginPositions.count { it.symbol == symbolCode && it.status == "OPEN" }
            val isIpoDay1 = !sym.isIndex && sym.ipoListedDay > 0 && sym.ipoListedDay == market.tradingDay
            if (isIpoDay1 && tradeMode == "MARGIN") tradeMode = "SPOT"

            val (eligible, eligibilityMsg) = checkAccountEligibility(player)
            val statusNow = currentMarketStatus()
            val canTradeNow = statusNow == MarketStatus.OPEN && eligible
            val bids = market.bidsBySymbol[symbolCode].orEmpty()
            val asks = market.asksBySymbol[symbolCode].orEmpty()
            val bars = market.barsBySymbol[symbolCode].orEmpty()
            val chgPct = formatPct(sym.lastPriceMilli, sym.prevCloseMilli)
            val chgCol = changeColor(sym.lastPriceMilli, sym.prevCloseMilli)
            val markMilli = MdtStorage.computeStockMarkPriceMilli(sym.anchorPriceMilli)

            fun saveInputs(res: coreMindustry.lib.MenuV4Result) {
                qtyText = res.string("stk_qty") ?: qtyText
                priceText = res.string("stk_price") ?: priceText
                leverageText = res.string("stk_m_lev") ?: leverageText
                marginAmtText = res.string("stk_m_amt") ?: marginAmtText
            }

            val switchModeSpot = action("stk_mode_spot") { saveInputs(it); tradeMode = "SPOT"; lastStatusMsg = null; modal.refresh() }
            val switchModeMargin = action("stk_mode_margin") {
                saveInputs(it)
                if (isIpoDay1) {
                    lastStatusMsg = "[yellow]IPO 上市首日禁止开立杠杆与做空仓位。"
                } else {
                    tradeMode = "MARGIN"
                    lastStatusMsg = null
                }
                modal.refresh()
            }
            val switchSideBuy = action("stk_side_buy") { saveInputs(it); orderSide = "BUY"; modal.refresh() }
            val switchSideSell = action("stk_side_sell") { saveInputs(it); orderSide = "SELL"; modal.refresh() }
            val switchTypeLimit = action("stk_type_limit") {
                saveInputs(it)
                if (!allowPlayerOrderBookMatching) {
                    orderType = "MARKET"
                    lastStatusMsg = "[yellow]当前为系统基准价即时成交模式（已关闭玩家间限价对敲）。"
                } else {
                    orderType = "LIMIT"
                }
                modal.refresh()
            }
            val switchTypeMarket = action("stk_type_market") { saveInputs(it); orderType = "MARKET"; modal.refresh() }
            val preset1 = action("stk_q_1") { qtyText = "1"; modal.refresh() }
            val preset5 = action("stk_q_5") { qtyText = "5"; modal.refresh() }
            val preset10 = action("stk_q_10") { qtyText = "10"; modal.refresh() }
            val preset50 = action("stk_q_50") { qtyText = "50"; modal.refresh() }
            val presetSellAll = action("stk_q_all") {
                qtyText = sellable.coerceAtLeast(1L).toString()
                orderSide = "SELL"
                modal.refresh()
            }
            val switchMarginLong = action("stk_m_long") { saveInputs(it); marginSide = "LONG"; modal.refresh() }
            val switchMarginShort = action("stk_m_short") { saveInputs(it); marginSide = "SHORT"; modal.refresh() }
            val levPreset10 = action("stk_lev_10") { leverageText = "10"; modal.refresh() }
            val levPreset50 = action("stk_lev_50") { leverageText = "50"; modal.refresh() }
            val levPreset200 = action("stk_lev_200") { leverageText = "200"; modal.refresh() }
            val levPreset1000 = action("stk_lev_1000") { leverageText = "1000"; modal.refresh() }

            val submitSpotAct = action("stk_order_submit") { res ->
                saveInputs(res)
                if (PlayerData[player].id != expectedUid || !PlayerData[player].authed) {
                    MenuV4Toast.info(player, "[yellow]检测到账号登录状态已变更，请重新打开 /stock。", 2.5f)
                    modal.close()
                    return@action
                }
                val rawQty = qtyText.trim().toLongOrNull()
                if (gameRoundGeneration != initialGen) {
                    MenuV4Toast.info(player, "[yellow]地图已切换，请重新打开市场界面确认最新行情。", 2.5f)
                    modal.close()
                    return@action
                }
                val liveStatus = currentMarketStatus()
                if (liveStatus != MarketStatus.OPEN) {
                    lastStatusMsg = marketStatusDeniedMessage(liveStatus)
                    modal.refresh()
                    return@action
                }
                val (okElig, errElig) = checkAccountEligibility(player)
                if (!okElig) {
                    lastStatusMsg = errElig
                    modal.refresh()
                    return@action
                }
                if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return@action
                if (orderType == "LIMIT" && !allowPlayerOrderBookMatching) {
                    orderType = "MARKET"
                    lastStatusMsg = "[yellow]当前为系统基准价即时成交模式（已关闭玩家间限价对敲），已切换为市价委托，请核对后重新提交。"
                    modal.refresh()
                    return@action
                }
                if (rawQty == null || rawQty <= 0L) {
                    lastStatusMsg = "[red]请输入有效的正整数股数。"
                    modal.refresh()
                    return@action
                }
                val limitMilli = if (orderType == "LIMIT") {
                    parsePriceMilli(priceText) ?: run {
                        lastStatusMsg = "[red]请输入有效的委托价格（最多3位小数）。"
                        modal.refresh()
                        return@action
                    }
                } else {
                    if (orderSide == "BUY") sym.makerAskMilli else sym.makerBidMilli
                }
                val estNotional = MdtStorage.safeRoundHalfUpMdcOrNull(rawQty, limitMilli)
            if (rawQty !in 1L..10_000_000L || limitMilli !in 1L..10_000_000_000L || estNotional == null) {
                player.sendMessage("[red]委托数量或价格超出最大允许安全范围。".with())
                return@action
            }
                val estFee = MdtStorage.roundHalfUpFeeMdc(estNotional, spotFeeBps, minOrderFeeMdc)
                if (estNotional < minOrderNotionalMdc) {
                    lastStatusMsg = "[red]单笔预估成交额须 >= $minOrderNotionalMdc MDC（当前 $estNotional MDC）。"
                    modal.refresh()
                    return@action
                }
                val actionText = "${if (orderType == "MARKET") "市价" else "限价"}${if (orderSide == "BUY") "买入" else "卖出"}"
                val confirmLines = buildList {
                    add("标的：[white]${sym.symbol} (${sym.name})[]")
                    add("方向与方式：[gold]$actionText[] · 数量 [white]$rawQty 股[]")
                    add("参考价格：[white]${if (orderType == "MARKET") "按系统基准价即时成交（做市报价 ${formatPrice(limitMilli)} MDC）" else "${formatPrice(limitMilli)} MDC"}[]")
                    add("预估成交额：[gold]$estNotional MDC[]（四舍五入整数）")
                    add("预估手续费：[yellow]$estFee MDC[]（保底 $minOrderFeeMdc MDC）")
                    if (orderSide == "BUY") {
                        add("[cyan]提示：今日买入股份将实行 T+1 锁仓，下一有效交易日自动解锁。")
                    }
                }
                if (!openConfirmActionModal(player, "确认现货委托下单", confirmLines, "确认下单")) return@action
                if (PlayerData[player].id != expectedUid || !PlayerData[player].authed) {
                    MenuV4Toast.info(player, "[yellow]账号状态已切换，本次下单确认已失效。", 2.5f)
                    modal.close()
                    return@action
                }
                if (gameRoundGeneration != initialGen) {
                    player.sendMessage("[yellow]对局已切换，本次下单确认已失效，请重新打开菜单核对盘口后再试。".with())
                    return@action
                }

                val reqId = UUID.randomUUID().toString()
                val ip = clientIpOf(player)
                val orderRes = withContext(Dispatchers.IO) {
                    marketMutex.withLock {
                        val latestStatus = currentMarketStatus()
                        if (latestStatus != MarketStatus.OPEN) {
                            MdtStorage.StockOrderResult(false, "halted", marketStatusDeniedMessage(latestStatus))
                        } else {
                            val r = MdtStorage.placeSpotStockOrder(
                                uid = PlayerData[player].id,
                                playerName = player.plainName(),
                                symbol = sym.symbol,
                                side = orderSide,
                                orderType = orderType,
                                limitPriceMilli = limitMilli,
                                qty = rawQty,
                                feeBps = spotFeeBps,
                                minFeeMdc = minOrderFeeMdc,
                                minNotionalMdc = minOrderNotionalMdc,
                                maxHoldingPctBps = maxHoldingPctBps,
                                makerDailyCapMdc = makerDailyCapMdc,
                                makerBaseSpreadBps = makerBaseSpreadBps,
                                limitBps = dailyLimitBps,
                                bigTradeMdcThreshold = bigTradeAlertMdc,
                                clientReqId = reqId,
                                ipoLimitBps = ipoDay1LimitBps,
                                maxOpenOrdersPerSymbol = maxOpenOrdersPerSymbol,
                                clientIp = ip,
                                allowPlayerOrderBookMatching = allowPlayerOrderBookMatching,
                                maxLimitDeviationBps = maxLimitDeviationBps,
                            )
                            refreshMarketSnapshotLocked()
                            r
                        }
                    }
                }
                pSnap = loadPlayerSnapshotForUi(player)
                if (orderRes.success) {
                    maybeBroadcastTradeNotice(orderRes)
                    lastStatusMsg = "[green]${orderRes.message}"
                    MenuV4Toast.info(player, "[green]委托执行成功！", 2.5f)
                    onMutated()
                } else {
                    lastStatusMsg = "[red]${orderRes.message}"
                }
                modal.refresh()
            }

            val submitMarginAct = action("stk_m_submit") { res ->
                saveInputs(res)
                if (PlayerData[player].id != expectedUid || !PlayerData[player].authed) {
                    MenuV4Toast.info(player, "[yellow]检测到账号登录状态已变更，请重新打开 /stock。", 2.5f)
                    modal.close()
                    return@action
                }
                if (gameRoundGeneration != initialGen) {
                    MenuV4Toast.info(player, "[yellow]地图已切换，请重新打开市场界面确认最新行情。", 2.5f)
                    modal.close()
                    return@action
                }
                val liveStatus = currentMarketStatus()
                if (liveStatus != MarketStatus.OPEN) {
                    lastStatusMsg = marketStatusDeniedMessage(liveStatus)
                    modal.refresh()
                    return@action
                }
                val (okElig, errElig) = checkAccountEligibility(player)
                if (!okElig) {
                    lastStatusMsg = errElig
                    modal.refresh()
                    return@action
                }
                if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return@action
                val lev = leverageText.trim().toIntOrNull()
                val marginMdc = marginAmtText.trim().toLongOrNull()
                val tier = lev?.let { MdtStorage.resolveStockMarginTier(it) }
                if (lev == null || tier == null) {
                    lastStatusMsg = "[red]杠杆倍率须为 1 ~ 1000 之间的整数。"
                    modal.refresh()
                    return@action
                }
                if (marginMdc == null || marginMdc < minMarginMdc) {
                    lastStatusMsg = "[red]开仓保证金须为 >= $minMarginMdc MDC 的整数。"
                    modal.refresh()
                    return@action
                }
                if (marginMdc > tier.maxMarginMdc) {
                    lastStatusMsg = "[red]当前档位(${tier.minLeverage}-${tier.maxLeverage}x)本金上限：最多 ${tier.maxMarginMdc} MDC。"
                    modal.refresh()
                    return@action
                }
                val liveMark = MdtStorage.computeStockMarkPriceMilli(
                    cachedMarketSnapshot.symbols.firstOrNull { it.symbol == sym.symbol }?.anchorPriceMilli ?: sym.anchorPriceMilli,
                )
                val notional = runCatching { Math.multiplyExact(marginMdc, lev.toLong()) }.getOrNull()
                if (notional == null) {
                    player.sendMessage("[red]开仓名义价值超出安全计算上限。".with())
                    return@action
                }
                val maxFeeCap = maxOf(minOrderFeeMdc, (marginMdc * 20L) / 100L)
                val estFee = MdtStorage.roundHalfUpFeeMdc(notional, marginFeeBps, minOrderFeeMdc).coerceAtMost(maxFeeCap)
                val estLiq = MdtStorage.computeStockMarginEstLiqPriceMilli(marginSide, liveMark, lev, tier.maintPct)
                val dirLabel = if (marginSide == "LONG") "[green]做多 (LONG)" else "[red]做空 (SHORT)"
                val confirmLines = buildList {
                    add("标的与方向：[white]${sym.symbol}[] · $dirLabel[] · [gold]${lev}x 逐仓[]")
                    add("开仓基本面标记价：[white]${formatPrice(liveMark)} MDC[]  · 预估强平价：[red]${formatPrice(estLiq)} MDC[]")
                    add("保证金/名义价值：[gold]$marginMdc MDC[] / [white]$notional MDC[] (维持 ${tier.maintPct}%)")
                    add("当前档位(${tier.minLeverage}-${tier.maxLeverage}x)本金上限：最多 ${tier.maxMarginMdc} MDC")
                    add("开仓手续费：[yellow]$estFee MDC[]（合计扣款 ${marginMdc + estFee} MDC）")
                    add("[cyan]风控：标记价脱离现货单笔撮合（防插针）；开仓满 ${minMarginHoldSeconds}s 可手动平仓；严禁穿仓，>10x 日结自动平仓。")
                }
                if (!openConfirmActionModal(player, "确认开立逐仓杠杆仓位", confirmLines, "确认开仓")) return@action
                if (PlayerData[player].id != expectedUid || !PlayerData[player].authed) {
                    MenuV4Toast.info(player, "[yellow]账号状态已切换，本次开仓确认已失效。", 2.5f)
                    modal.close()
                    return@action
                }
                if (gameRoundGeneration != initialGen) {
                    player.sendMessage("[yellow]对局已切换，本次开仓确认已失效，请重新打开菜单核对盘口后再试。".with())
                    return@action
                }

                val ip = clientIpOf(player)
                val mRes = withContext(Dispatchers.IO) {
                    marketMutex.withLock {
                        val latestStatus = currentMarketStatus()
                        if (latestStatus != MarketStatus.OPEN) {
                            MdtStorage.StockMarginResult(false, "halted", marketStatusDeniedMessage(latestStatus))
                        } else {
                            val r = MdtStorage.openStockMarginPosition(
                                uid = PlayerData[player].id,
                                symbol = sym.symbol,
                                side = marginSide,
                                leverage = lev,
                                marginMdc = marginMdc,
                                marginFeeBps = marginFeeBps,
                                minFeeMdc = minOrderFeeMdc,
                                maxSymbolNotionalMdc = maxMarginNotionalMdc,
                                minMarginMdc = minMarginMdc,
                                clientIp = ip,
                            )
                            refreshMarketSnapshotLocked()
                            r
                        }
                    }
                }
                pSnap = loadPlayerSnapshotForUi(player)
                if (mRes.success) {
                    lastStatusMsg = "[green]${mRes.message}"
                    MenuV4Toast.info(player, "[green]杠杆开仓成功！", 2.5f)
                    onMutated()
                } else {
                    lastStatusMsg = "[red]${mRes.message}"
                }
                modal.refresh()
            }

            val previewLev = (leverageText.trim().toIntOrNull() ?: 10).coerceIn(1, 1000)
            val previewTier = MdtStorage.resolveStockMarginTier(previewLev) ?: MdtStorage.resolveStockMarginTier(10)!!
            val previewMargin = (marginAmtText.trim().toLongOrNull() ?: 50L).coerceIn(1L, 1_000_000_000L)
            val previewNotionalText = runCatching { "${Math.multiplyExact(previewMargin, previewLev.toLong())}" }.getOrElse { "超限" }
            val previewEstLiq = MdtStorage.computeStockMarginEstLiqPriceMilli(marginSide, markMilli, previewLev, previewTier.maintPct)
            val ipoNote = if (isIpoDay1) " · [gold]IPO首日±20%[]" else ""

            responsiveModal(desktopWidth = 560f, compactWidth = 420f) {
                label("[gold]${sym.symbol}[] [white]${sym.name}[]  [$chgCol]${formatPrice(sym.lastPriceMilli)} ($chgPct)[]$ipoNote", align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(3f) })
                row()
                val modalInnerWidth = if (player.con?.mobile == true) 392f else 528f
                pane(style = "smallPane", align = "top", cell = { growX(); minWidth(0f); maxHeight(430f); padBottom(4f) }) {
                    table(align = "top", cell = { width(modalInnerWidth); minWidth(0f) }) {
                        defaults { minWidth(0f) }
                        label(
                            "[lightgray]锚 ${formatPrice(sym.anchorPriceMilli)} · 标 ${formatPrice(markMilli)} · 涨停 ${formatPrice(sym.limitUpMilli)} / 跌停 ${formatPrice(sym.limitDownMilli)} · 量 ${sym.dayVolume}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); minWidth(0f); padBottom(2f) },
                        )
                        row()
                        marketTrendPanel("标的走势", bars, market.tradingDay, sym.lastPriceMilli, sym.prevCloseMilli, compact = true)
                        row()
                        label("[lightgray]做市报价 · 买 [green]${formatPrice(sym.makerBidMilli)}[] / 卖 [red]${formatPrice(sym.makerAskMilli)}[]",
                            align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) })
                        row()
                        table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 5f, cell = { growX(); minWidth(0f); padBottom(4f) }) {
                            defaults { uniformX(); growX(); minWidth(0f); align("top") }
                            table(align = "left") {
                                defaults { minWidth(0f) }
                                label("[green]买盘 (Bids)", align = "left", cell = { growX(); minWidth(0f); padBottom(2f) })
                                row()
                                if (bids.isEmpty()) {
                                    label("[gray]暂无买盘", align = "left", cell = { growX(); minWidth(0f) })
                                } else {
                                    bids.take(3).forEachIndexed { idx, lv ->
                                        val tag = if (lv.isMaker) "[做市]" else "[玩家]"
                                        label("[green]买${idx + 1} ${formatPrice(lv.priceMilli)}×${lv.totalRemainingQty} $tag", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                        row()
                                    }
                                }
                            }
                            table(align = "left") {
                                defaults { minWidth(0f) }
                                label("[red]卖盘 (Asks)", align = "left", cell = { growX(); minWidth(0f); padBottom(2f) })
                                row()
                                if (asks.isEmpty()) {
                                    label("[gray]暂无卖盘", align = "left", cell = { growX(); minWidth(0f) })
                                } else {
                                    asks.take(3).forEachIndexed { idx, lv ->
                                        val tag = if (lv.isMaker) "[做市]" else "[玩家]"
                                        label("[red]卖${idx + 1} ${formatPrice(lv.priceMilli)}×${lv.totalRemainingQty} $tag", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                        row()
                                    }
                                }
                            }
                        }
                        row()
                        if (statusNow != MarketStatus.OPEN) {
                            label(marketStatusDeniedMessage(statusNow), align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(3f) })
                            row()
                        } else if (!eligible) {
                            label(eligibilityMsg, align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(3f) })
                            row()
                        }
                        label("[cyan]可用: [gold]${pSnap.stockAvailableMdc} MDC[] · 持仓: [white]${pos?.totalShares ?: 0L}股(可卖$sellable)[] · 杠杆: [white]${openMarginCountForSym}笔[]", align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(3f) })
                        row()
                        table(cell = { growX(); minWidth(0f); padBottom(3f) }) {
                            defaults { uniformX(); growX(); height(32f); pad(2f) }
                            button(text = if (tradeMode == "SPOT") "[gold]● 现货交易" else "[lightgray]现货交易", style = if (tradeMode == "SPOT") "flatTogglet" else "flatBordert", action = switchModeSpot)
                            button(text = if (tradeMode == "MARGIN") "[gold]● 杠杆多空(1000x)" else if (isIpoDay1) "[gray]IPO首日禁杠杆" else "[lightgray]杠杆多空(1000x)", style = if (tradeMode == "MARGIN") "flatTogglet" else "flatBordert", disabled = isIpoDay1, action = switchModeMargin)
                        }
                        row()

                        if (tradeMode == "SPOT") {
                            table(cell = { growX(); minWidth(0f); padBottom(3f) }) {
                                defaults { uniformX(); growX(); height(32f); pad(2f) }
                                button(text = if (orderSide == "BUY") "[green]● 买入" else "[lightgray]买入", style = if (orderSide == "BUY") "flatTogglet" else "flatBordert", action = switchSideBuy)
                                button(text = if (orderSide == "SELL") "[red]● 卖出" else "[lightgray]卖出", style = if (orderSide == "SELL") "flatTogglet" else "flatBordert", action = switchSideSell)
                                button(text = if (orderType == "LIMIT") "[gold]● 限价" else if (!allowPlayerOrderBookMatching) "[gray]限价(已关闭)" else "[lightgray]限价", style = if (orderType == "LIMIT") "flatTogglet" else "flatBordert", disabled = !allowPlayerOrderBookMatching, action = switchTypeLimit)
                                button(text = if (orderType == "MARKET") "[gold]● 市价" else "[lightgray]市价", style = if (orderType == "MARKET") "flatTogglet" else "flatBordert", action = switchTypeMarket)
                            }
                            row()
                            if (!allowPlayerOrderBookMatching) {
                                label("[yellow]当前为系统基准价即时成交模式（已关闭玩家间限价对敲）", align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(3f) })
                                row()
                            }
                            table(cell = { growX(); minWidth(0f); padBottom(3f) }) {
                                label("股数:", align = "left", cell = { padRight(6f) })
                                field(id = "stk_qty", text = qtyText, hint = "正整数股数", maxLength = 12, cell = { growX(); minWidth(0f); height(34f); padRight(8f) })
                                if (orderType == "LIMIT") {
                                    label("限价:", align = "left", cell = { padRight(6f) })
                                    field(id = "stk_price", text = priceText, hint = "MDC价", maxLength = 14, cell = { width(112f); height(34f) })
                                } else {
                                    label("[gray]系统基准价成交", align = "left", cell = { padLeft(4f) })
                                }
                            }
                            row()
                            table(cell = { growX(); minWidth(0f); padBottom(4f) }) {
                                defaults { uniformX(); growX(); height(30f); pad(2f) }
                                button(text = "1股", style = "flatBordert", action = preset1)
                                button(text = "5股", style = "flatBordert", action = preset5)
                                button(text = "10股", style = "flatBordert", action = preset10)
                                button(text = "50股", style = "flatBordert", action = preset50)
                                button(text = "卖全仓", style = "flatBordert", disabled = sellable <= 0L, action = presetSellAll)
                            }
                            row()
                        } else {
                            label("[yellow]$MARGIN_TIER_CAP_NOTE", align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(3f) })
                            row()
                            table(cell = { growX(); minWidth(0f); padBottom(3f) }) {
                                defaults { uniformX(); growX(); height(32f); pad(2f) }
                                button(text = if (marginSide == "LONG") "[green]● 做多 (LONG)" else "[lightgray]做多 (LONG)", style = if (marginSide == "LONG") "flatTogglet" else "flatBordert", action = switchMarginLong)
                                button(text = if (marginSide == "SHORT") "[red]● 做空 (SHORT)" else "[lightgray]做空 (SHORT)", style = if (marginSide == "SHORT") "flatTogglet" else "flatBordert", action = switchMarginShort)
                            }
                            row()
                            table(cell = { growX(); minWidth(0f); padBottom(3f) }) {
                                label("倍数:", align = "left", cell = { padRight(6f) })
                                field(id = "stk_m_lev", text = leverageText, hint = "1~1000", maxLength = 4, cell = { width(80f); height(34f); padRight(10f) })
                                label("保证金:", align = "left", cell = { padRight(6f) })
                                field(id = "stk_m_amt", text = marginAmtText, hint = "整数MDC", maxLength = 8, cell = { growX(); minWidth(0f); height(34f) })
                            }
                            row()
                            table(cell = { growX(); minWidth(0f); padBottom(3f) }) {
                                defaults { uniformX(); growX(); height(30f); pad(2f) }
                                button(text = "10x(限5000)", style = "flatBordert", action = levPreset10)
                                button(text = "50x(限500)", style = "flatBordert", action = levPreset50)
                            }
                            row()
                            table(cell = { growX(); minWidth(0f); padBottom(3f) }) {
                                defaults { uniformX(); growX(); height(30f); pad(2f) }
                                button(text = "200x(限100)", style = "flatBordert", action = levPreset200)
                                button(text = "1000x(限50)", style = "flatBordert", action = levPreset1000)
                            }
                            row()
                            label(
                                "[lightgray]当前档位(${previewTier.minLeverage}-${previewTier.maxLeverage}x)本金上限：最多 ${previewTier.maxMarginMdc} MDC[] · 维持 ${previewTier.maintPct}% · 标记价=基本面锚 · 强平 [red]${formatPrice(previewEstLiq)}[] · 严禁穿仓(${previewNotionalText}名义，满${minMarginHoldSeconds}s可平)",
                                align = "left",
                                wrap = true,
                                cell = { growX(); minWidth(0f); padBottom(3f) },
                            )
                            row()
                        }

                        lastStatusMsg?.takeIf { it.isNotBlank() }?.let { statusText ->
                            label(statusText, align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(3f) })
                            row()
                        }
                    }
                }
                row()
                val finalAct = if (tradeMode == "SPOT") submitSpotAct else submitMarginAct
                button(
                    text = when {
                        statusNow != MarketStatus.OPEN -> "[gray]休市停盘中"
                        !eligible -> "[gray]需登录且资历${requiredSeniorityLevel}级"
                        tradeMode == "MARGIN" -> "[gold]开立逐仓杠杆仓位"
                        else -> "[gold]提交${if (orderSide == "BUY") "买入" else "卖出"}委托"
                    },
                    style = "flatBordert",
                    disabled = !canTradeNow,
                    action = finalAct,
                    cell = { growX(); height(40f) },
                )
            }
        }
        }
    } finally {
        untrackStockMenu(openedModal)
    }
}

suspend fun openStockMarketMenu(player: Player) {
    if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return
    val uid = PlayerData[player].id
    var currentTab = StockTab.MARKET
    var page = 0
    var rankMarketByChange = false
    var transferAmtText = "500"
    var ipoAmtText = "500"
    var pSnap = loadPlayerSnapshotForUi(player)
    val openGen = gameRoundGeneration
    var openedMenu: MenuV4? = null

    try {
        MenuV4.open(
            player = player,
            title = "MDT DO 社区生态模拟盘",
            fillScreen = true,
            timeout = 240.seconds,
            layer = MenuV4Layer.MAIN,
        ) {
            val selfMenu = this
            openedMenu = selfMenu
            activeMenus.add(selfMenu)

            fun checkSessionUid(notify: Boolean = true): Boolean {
                if (PlayerData[player].id == uid) return true
                if (notify) MenuV4Toast.info(player, "[yellow]检测到账号切换或退出登录，请重新打开 /stock。", 2.5f)
                runCatching { selfMenu.close() }
                return false
            }

            suspend fun reloadBody(fullRefresh: Boolean = false) {
                if (!Groups.player.contains(player)) return
                if (!checkSessionUid()) return
                pSnap = loadPlayerSnapshotForUi(player)
                if (!selfMenu.isClosed) {
                    if (fullRefresh) selfMenu.refresh() else selfMenu.updateRegion("stockBody")
                }
            }

            ui {
                val refreshAct = action("stk_main_refresh") {
                    if (!checkSessionUid()) return@action
                    withContext(Dispatchers.IO) {
                        marketMutex.withLock { refreshMarketSnapshotLocked() }
                    }
                    reloadBody()
                    MenuV4Toast.info(player, "[cyan]已刷新最新行情与账户快照。", 1.6f)
                }
                val tabActions = StockTab.entries.associateWith { tab ->
                    action("stk_tab_${tab.code}") {
                        if (!checkSessionUid()) return@action
                        currentTab = tab
                        page = 0
                        reloadBody(fullRefresh = true)
                    }
                }

                table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                    if (MenuNav.peek(player) != null) {
                        breadcrumbBar("社区生态模拟盘")
                        row()
                    }
                    table(cell = { growX(); minWidth(0f); padBottom(4f) }) {
                        label("[gold]MDT DO 社区生态模拟盘[]", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "刷新行情"),
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = refreshAct,
                            cell = { align("right"); height(36f) },
                        )
                    }
                    row()
                    label("[yellow]非盈利社区生态模拟盘 · 纯虚构娱乐积分 · 无现实价值",
                        align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(2f) })
                    row()
                    label("[lightgray]系统基准价撮合 · 整数MDC四舍五入 · 保级底仓护航 · PvP模式休市",
                        align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) })
                    row()
                    StockTab.entries.chunked(4).forEach { chunk ->
                        table(cell = { growX(); padBottom(3f) }) {
                            defaults { uniformX(); growX(); height(32f); pad(2f) }
                            chunk.forEach { tab ->
                                val active = currentTab == tab
                                button(
                                    text = if (active) "[gold]● ${tab.label}" else "[lightgray]${tab.label}",
                                    style = if (active) "flatTogglet" else "flatBordert",
                                    action = tabActions[tab],
                                )
                            }
                        }
                        row()
                    }
                    divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 2f)
                }
                row()

                region(
                    id = "stockBody",
                    align = "top",
                    cell = { grow(); minWidth(0f); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
                ) {
                    val mSnap = cachedMarketSnapshot
                    val curStatus = currentMarketStatus()
                    val (eligible, eligibilityMsg) = checkAccountEligibility(player)
                    val idxSym = mSnap.symbols.firstOrNull { it.isIndex }
                    val marketVal = computePortfolioMarketValueMdc(pSnap.positions, mSnap)
                    val marginEquityVal = pSnap.marginPositions
                        .filter { it.status == "OPEN" }
                        .sumOf { mp ->
                            val sym = mSnap.symbols.firstOrNull { it.symbol == mp.symbol }
                            val mark = sym?.let { MdtStorage.computeStockMarkPriceMilli(it.anchorPriceMilli) } ?: mp.entryPriceMilli
                            val pnl = MdtStorage.computeStockMarginPnlPreviewMdc(mp.side, mp.notionalMdc, mp.entryPriceMilli, mark)
                            (mp.marginMdc + pnl).coerceAtLeast(0L)
                        }
                    val totalStockNetWorth = pSnap.stockAvailableMdc + pSnap.stockFrozenMdc + marketVal + marginEquityVal
                    val idxValStr = idxSym?.let { formatPrice(it.lastPriceMilli) } ?: "100.00"
                    val idxPctStr = idxSym?.let { formatPct(it.lastPriceMilli, it.prevCloseMilli) } ?: "0.00%"
                    val idxColor = idxSym?.let { changeColor(it.lastPriceMilli, it.prevCloseMilli) } ?: MenuV4Theme.TEXT_PRIMARY

                    // 提前在 responsiveListColumn 之外声明共享 action，避免宽/窄屏双条件分支重复注册同 ID 回调
                    val listedSymbols = mSnap.symbols.filter { !it.isIndex }
                    val tradables = if (rankMarketByChange) listedSymbols.sortedWith(
                        compareByDescending<MdtStorage.StockSymbolRecord> {
                            priceChangePct(it.lastPriceMilli, it.prevCloseMilli) ?: Double.NEGATIVE_INFINITY
                        }.thenBy { it.symbol }
                    ) else listedSymbols.sortedBy { it.symbol }
                    val marketSortAct = action("stk_mkt_sort") {
                        if (!checkSessionUid()) return@action
                        rankMarketByChange = !rankMarketByChange
                        page = 0
                        if (!selfMenu.isClosed) selfMenu.updateRegion("stockBody")
                    }
                    val mktPageSize = 5
                    val mktMaxPage = ((tradables.size - 1).coerceAtLeast(0)) / mktPageSize
                    val mktSafePage = page.coerceIn(0, mktMaxPage)
                    val mktSlice = tradables.drop(mktSafePage * mktPageSize).take(mktPageSize)
                    val openMarketActions = mktSlice.associate { sym ->
                        sym.symbol to action("stk_open_${sym.symbol}") {
                            if (!checkSessionUid()) return@action
                            openStockDetailModal(player, uid, sym.symbol, openGen) { reloadBody() }
                        }
                    }
                    val mktPrevAct = action("stk_mkt_prev") { page = (mktSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val mktNextAct = action("stk_mkt_next") { page = (mktSafePage + 1).coerceAtMost(mktMaxPage); reloadBody() }

                    val posPageSize = 4
                    val posMaxPage = ((pSnap.positions.size - 1).coerceAtLeast(0)) / posPageSize
                    val posSafePage = page.coerceIn(0, posMaxPage)
                    val posSlice = pSnap.positions.drop(posSafePage * posPageSize).take(posPageSize)
                    val openPosActions = posSlice.associate { pos ->
                        pos.symbol to action("stk_pos_trade_${pos.symbol}") {
                            if (!checkSessionUid()) return@action
                            openStockDetailModal(player, uid, pos.symbol, openGen) { reloadBody() }
                        }
                    }
                    val posPrevAct = action("stk_pos_prev") { page = (posSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val posNextAct = action("stk_pos_next") { page = (posSafePage + 1).coerceAtMost(posMaxPage); reloadBody() }

                    val mgnPageSize = 4
                    val mgnMaxPage = ((pSnap.marginPositions.size - 1).coerceAtLeast(0)) / mgnPageSize
                    val mgnSafePage = page.coerceIn(0, mgnMaxPage)
                    val mgnSlice = pSnap.marginPositions.drop(mgnSafePage * mgnPageSize).take(mgnPageSize)
                    val closeMarginActions = mgnSlice.filter { it.status == "OPEN" }.associate { mp ->
                        mp.id to action("stk_mgn_close_${mp.id}") {
                            if (!checkSessionUid()) return@action
                            if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return@action
                            if (curStatus != MarketStatus.OPEN && curStatus != MarketStatus.CLOSED_ADMIN) {
                                MenuV4Toast.info(player, marketStatusDeniedMessage(curStatus), 2.5f)
                                return@action
                            }
                            val minHoldMs = minMarginHoldSeconds.coerceAtLeast(0).toLong() * 1000L
                            val heldMs = (System.currentTimeMillis() - mp.createdAt.toEpochMilli()).coerceAtLeast(0L)
                            if (minHoldMs > 0L && heldMs < minHoldMs) {
                                val remSec = ((minHoldMs - heldMs) + 999L) / 1000L
                                MenuV4Toast.info(player, "[yellow]杠杆开仓需至少持仓 ${minHoldMs / 1000L}s 才可手动平仓（剩余 ${remSec}s）。", 2.5f)
                                return@action
                            }
                            val sym = mSnap.symbols.firstOrNull { it.symbol == mp.symbol }
                            val mark = sym?.let { MdtStorage.computeStockMarkPriceMilli(it.anchorPriceMilli) } ?: mp.entryPriceMilli
                            val estPnl = MdtStorage.computeStockMarginPnlPreviewMdc(mp.side, mp.notionalMdc, mp.entryPriceMilli, mark)
                            val ok = openConfirmActionModal(
                                player,
                                "确认平仓 #${mp.id}",
                                listOf(
                                    "标的：[white]${mp.symbol}[] (${if (mp.side == "LONG") "做多" else "做空"} ${mp.leverage}x)",
                                    "开仓/当前基本面标记价：[white]${formatPrice(mp.entryPriceMilli)}[] -> [white]${formatPrice(mark)} MDC[]",
                                    "预估净盈亏：[gold]${if (estPnl >= 0) "+$estPnl" else "$estPnl"} MDC[]（扣除平仓费，若触及保险池ADL或日上限 ${maxDailyMarginProfitMdc} MDC 将封顶）",
                                ),
                                "确认平仓",
                            )
                            if (!ok) return@action
                            if (!checkSessionUid()) return@action
                            if (gameRoundGeneration != openGen) {
                                MenuV4Toast.info(player, "[yellow]对局已切换，本次平仓确认已失效。", 2.5f)
                                return@action
                            }
                            val res = withContext(Dispatchers.IO) {
                                marketMutex.withLock {
                                    val liveSt = currentMarketStatus()
                                    if (liveSt != MarketStatus.OPEN && liveSt != MarketStatus.CLOSED_ADMIN) {
                                        MdtStorage.StockMarginResult(false, "halted", marketStatusDeniedMessage(liveSt))
                                    } else {
                                        val r = MdtStorage.closeStockMarginPosition(
                                            uid = uid,
                                            positionId = mp.id,
                                            marginFeeBps = marginFeeBps,
                                            minFeeMdc = minOrderFeeMdc,
                                            minHoldMillis = minHoldMs,
                                            maxDailyMarginProfitMdc = maxDailyMarginProfitMdc,
                                        )
                                        refreshMarketSnapshotLocked()
                                        r
                                    }
                                }
                            }
                            MenuV4Toast.info(player, if (res.success) "[green]${res.message}" else "[red]${res.message}", 3f)
                            reloadBody()
                        }
                    }
                    val mgnPrevAct = action("stk_mgn_prev") { page = (mgnSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val mgnNextAct = action("stk_mgn_next") { page = (mgnSafePage + 1).coerceAtMost(mgnMaxPage); reloadBody() }

                    val ordPageSize = 4
                    val ordMaxPage = ((pSnap.openOrders.size - 1).coerceAtLeast(0)) / ordPageSize
                    val ordSafePage = page.coerceIn(0, ordMaxPage)
                    val ordSlice = pSnap.openOrders.drop(ordSafePage * ordPageSize).take(ordPageSize)
                    val cancelOrdActions = ordSlice.associate { ord ->
                        ord.id to action("stk_ord_cancel_${ord.id}") {
                            if (!checkSessionUid()) return@action
                            if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return@action
                            if (curStatus == MarketStatus.HALTED_PVP || curStatus == MarketStatus.HALTED_SANDBOX) {
                                MenuV4Toast.info(player, marketStatusDeniedMessage(curStatus), 2.5f)
                                return@action
                            }
                            val cdKey = "$uid:${ord.symbol}"
                            val nowMs = System.currentTimeMillis()
                            val prevCancel = cancelCooldownAt[cdKey] ?: 0L
                            if (nowMs - prevCancel < cancelCooldownMs) {
                                val waitSec = ((cancelCooldownMs - (nowMs - prevCancel)) + 999L) / 1000L
                                MenuV4Toast.info(player, "[yellow]撤单过于频繁，请 ${waitSec}s 后再操作 ${ord.symbol}。", 2f)
                                return@action
                            }
                            val ok = openConfirmActionModal(
                                player,
                                "确认撤销挂单 #${ord.id}",
                                listOf(
                                    "标的：[white]${ord.symbol}[] (${ord.side})",
                                    "剩余未成交：[white]${ord.remainingQty} 股[] @ ${formatPrice(ord.limitPriceMilli)} MDC",
                                    if (ord.side == "BUY") "退还冻结资金：[gold]${ord.frozenRemainingMdc} MDC[]" else "解冻股份：[white]${ord.remainingQty} 股[]",
                                ),
                                "确认撤单",
                            )
                            if (!ok) return@action
                            if (!checkSessionUid()) return@action
                            if (gameRoundGeneration != openGen) {
                                MenuV4Toast.info(player, "[yellow]对局已切换，本次撤单确认已失效。", 2.5f)
                                return@action
                            }
                            val res = withContext(Dispatchers.IO) {
                                marketMutex.withLock {
                                    val liveSt = currentMarketStatus()
                                    if (liveSt == MarketStatus.HALTED_PVP || liveSt == MarketStatus.HALTED_SANDBOX) {
                                        MdtStorage.StockTransferResult(false, "halted", marketStatusDeniedMessage(liveSt))
                                    } else {
                                        val r = MdtStorage.cancelStockOrder(uid, ord.id)
                                        if (r.success) refreshMarketSnapshotLocked()
                                        r
                                    }
                                }
                            }
                            if (res.success) {
                                cancelCooldownAt[cdKey] = System.currentTimeMillis()
                            }
                            MenuV4Toast.info(player, if (res.success) "[green]${res.message}" else "[red]${res.message}", 2.5f)
                            reloadBody()
                        }
                    }
                    val ordPrevAct = action("stk_ord_prev") { page = (ordSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val ordNextAct = action("stk_ord_next") { page = (ordSafePage + 1).coerceAtMost(ordMaxPage); reloadBody() }

                    val ipoOfferSlice = mSnap.openIpos.take(4)
                    val ipoSubActions = ipoOfferSlice.filter { it.status == "OPEN" }.associate { offer ->
                        offer.id to action("stk_ipo_sub_${offer.id}") { res ->
                            if (!checkSessionUid()) return@action
                            if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return@action
                            val rawAmt = (res.string("stk_ipo_amt") ?: ipoAmtText).trim().toLongOrNull() ?: 0L
                            ipoAmtText = res.string("stk_ipo_amt") ?: ipoAmtText
                            if (!eligible) {
                                MenuV4Toast.info(player, eligibilityMsg, 3f)
                                return@action
                            }
                            if (curStatus != MarketStatus.OPEN) {
                                MenuV4Toast.info(player, marketStatusDeniedMessage(curStatus), 2.5f)
                                return@action
                            }
                            if (rawAmt !in 100L..100_000_000_000L) {
                                MenuV4Toast.info(player, "[red]单笔 IPO 申购认缴需在 100 ~ 100,000,000,000 MDC 之间。", 2.5f)
                                return@action
                            }
                            val ok = openConfirmActionModal(
                                player,
                                "确认申购新股 ${offer.symbol}",
                                listOf(
                                    "新股：[white]${offer.symbol} (${offer.name})[]",
                                    "发行价：[white]${formatPrice(offer.issuePriceMilli)} MDC[] · 上市日：第 [gold]${offer.endDay}[] 交易日",
                                    "冻结认缴资金：[gold]$rawAmt MDC[]（中签按比例配售，未中签整数退回证券账户）",
                                ),
                                "确认申购",
                            )
                            if (!ok) return@action
                            if (!checkSessionUid()) return@action
                            if (gameRoundGeneration != openGen) {
                                MenuV4Toast.info(player, "[yellow]对局已切换，本次 IPO 申购确认已失效。", 2.5f)
                                return@action
                            }
                            val ip = clientIpOf(player)
                            val ipoRes = withContext(Dispatchers.IO) {
                                marketMutex.withLock {
                                    if (currentMarketStatus() != MarketStatus.OPEN) {
                                        MdtStorage.StockIpoResult(false, "halted", marketStatusDeniedMessage(currentMarketStatus()))
                                    } else {
                                        val r = MdtStorage.subscribeStockIpo(
                                            uid = uid,
                                            playerName = player.plainName(),
                                            offerId = offer.id,
                                            amountMdc = rawAmt,
                                            clientIp = ip,
                                        )
                                        refreshMarketSnapshotLocked()
                                        r
                                    }
                                }
                            }
                            MenuV4Toast.info(player, if (ipoRes.success) "[green]${ipoRes.message}" else "[red]${ipoRes.message}", 3f)
                            reloadBody()
                        }
                    }

                    val newsPageSize = 5
                    val newsMaxPage = ((mSnap.recentNews.size - 1).coerceAtLeast(0)) / newsPageSize
                    val newsSafePage = page.coerceIn(0, newsMaxPage)
                    val newsSlice = mSnap.recentNews.drop(newsSafePage * newsPageSize).take(newsPageSize)
                    val newsPrevAct = action("stk_news_prev") { page = (newsSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val newsNextAct = action("stk_news_next") { page = (newsSafePage + 1).coerceAtMost(newsMaxPage); reloadBody() }

                    val audPageSize = 5
                    val audMaxPage = ((pSnap.recentAudits.size - 1).coerceAtLeast(0)) / audPageSize
                    val audSafePage = page.coerceIn(0, audMaxPage)
                    val audSlice = pSnap.recentAudits.drop(audSafePage * audPageSize).take(audPageSize)
                    val audPrevAct = action("stk_aud_prev") { page = (audSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val audNextAct = action("stk_aud_next") { page = (audSafePage + 1).coerceAtMost(audMaxPage); reloadBody() }

                    suspend fun executeTransfer(isIn: Boolean, amount: Int) {
                        if (!checkSessionUid()) return
                        if (!with(riskAgreement) { ensureRiskAgreementAccepted(player, "股票模拟盘") }) return
                        if (!eligible) {
                            MenuV4Toast.info(player, eligibilityMsg, 3f)
                            return
                        }
                        if (amount <= 0) {
                            MenuV4Toast.info(player, "[red]请输入正整数 MDC 金额。", 2f)
                            return
                        }
                        if (isIn && curStatus != MarketStatus.OPEN) {
                            MenuV4Toast.info(player, marketStatusDeniedMessage(curStatus), 2.5f)
                            return
                        }
                        if (!isIn && curStatus != MarketStatus.CLOSED_ADMIN) {
                            if (pSnap.transferOutCooldownRemainingSec > 0L) {
                                MenuV4Toast.info(player, "[yellow]银证转出冷却中，请 ${pSnap.transferOutCooldownRemainingSec}s 后再试。", 2.5f)
                                return
                            }
                            if (dailyTransferOutCapMdc > 0L && amount.toLong() > pSnap.dailyTransferOutRemainingMdc) {
                                MenuV4Toast.info(player, "[red]超出今日银证转出上限（今日剩余可转出 ${pSnap.dailyTransferOutRemainingMdc}/$dailyTransferOutCapMdc MDC）。", 3f)
                                return
                            }
                        }
                        val title = if (isIn) "确认转入社区生态模拟盘" else "确认转出回主钱包"
                        val transferOutCapText = if (dailyTransferOutCapMdc > 0L) dailyTransferOutCapMdc.toString() else "不限"
                        val lines = if (isIn) {
                            listOf(
                                "转入金额：[gold]$amount MDC[]",
                                "保级保留底仓：[cyan]${pSnap.walletFloorMdc} MDC[]（转入后主钱包至少保留该额，触发强平保护也不掉级）",
                                "今日已转入：[white]${pSnap.dailyTransferInMdc}/$dailyTransferInCapMdc MDC[]",
                                "转入后预估主钱包：[white]${pSnap.walletMdc - amount} MDC[]",
                            )
                        } else {
                            buildList {
                                add("转出金额：[gold]$amount MDC[]")
                                add("今日已转出：[white]${pSnap.dailyTransferOutMdc}/$transferOutCapText MDC[]")
                                if (curStatus == MarketStatus.CLOSED_ADMIN) {
                                    add("退场状态：本次转出不受每日上限与冷却限制。")
                                } else if (dailyTransferOutCapMdc > 0L) {
                                    add("转出后今日剩余可转出：[white]${(pSnap.dailyTransferOutRemainingMdc - amount.toLong()).coerceAtLeast(0L)}/$dailyTransferOutCapMdc MDC[]")
                                }
                                add("提示：转出回主钱包仅增加当前 MDC，不增加累计 MDC。")
                            }
                        }
                        if (!openConfirmActionModal(player, title, lines, "确认划转")) return
                        if (!checkSessionUid()) return
                        if (gameRoundGeneration != openGen) {
                            MenuV4Toast.info(player, "[yellow]对局已切换，本次划转确认已失效。", 2.5f)
                            return
                        }

                        val dayKey = MdtStorage.shanghaiDateString()
                        val effLevel = with(trustLevel) { getTrustLevelCode(uid, player) }
                        val ip = clientIpOf(player)
                        val (res, latestWallet) = withContext(Dispatchers.IO) {
                            marketMutex.withLock {
                                val stNow = currentMarketStatus()
                                val r = if (isIn && stNow != MarketStatus.OPEN) {
                                    MdtStorage.StockTransferResult(false, "halted", marketStatusDeniedMessage(stNow))
                                } else if (isIn) {
                                    MdtStorage.transferStockCashIn(
                                        uid = uid,
                                        amountMdc = amount,
                                        dailyCapMdc = dailyTransferInCapMdc,
                                        dayKey = dayKey,
                                        isNativeAdmin = player.admin,
                                        effectiveLevelCode = effLevel,
                                        clientIp = ip,
                                    )
                                } else {
                                    MdtStorage.transferStockCashOut(
                                        uid = uid,
                                        amountMdc = amount,
                                        clientIp = ip,
                                        dailyOutCapMdc = dailyTransferOutCapMdc,
                                        cooldownSeconds = transferOutCooldownSeconds,
                                        bypassLimits = stNow == MarketStatus.CLOSED_ADMIN,
                                    )
                                }
                                val freshWallet = if (r.success) {
                                    refreshMarketSnapshotLocked()
                                    MdtStorage.getTrustPoints(uid)
                                } else {
                                    r.walletAfter
                                }
                                r to freshWallet
                            }
                        }
                        if (res.success) {
                            val delta = res.walletAfter - res.walletBefore
                            with(trustPoint) {
                                onStockMdcSettled(
                                    uid = uid,
                                    delta = delta,
                                    newCurrentPoints = latestWallet,
                                    desc = if (isIn) "Stock:transferIn" else "Stock:transferOut",
                                )
                            }
                            MenuV4Toast.info(player, "[green]${res.message}", 2.5f)
                        } else {
                            MenuV4Toast.info(player, "[red]${res.message}", 3f)
                        }
                        reloadBody()
                    }

                    val xferInAct = action("stk_xfer_in") { res ->
                        val raw = res.string("stk_xfer_amt") ?: transferAmtText
                        transferAmtText = raw
                        executeTransfer(true, raw.trim().toIntOrNull() ?: 0)
                    }
                    val xferOutAct = action("stk_xfer_out") { res ->
                        val raw = res.string("stk_xfer_amt") ?: transferAmtText
                        transferAmtText = raw
                        executeTransfer(false, raw.trim().toIntOrNull() ?: 0)
                    }
                    val xferIn100Act = action("stk_in_100") { executeTransfer(true, 100) }
                    val xferInMaxAct = action("stk_in_max") { executeTransfer(true, pSnap.maxTransferInMdc.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
                    val xferOutAllAct = action("stk_out_all") { executeTransfer(false, pSnap.stockAvailableMdc.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }

                    pane(style = "smallPane", align = "top", cell = { grow(); minWidth(0f) }) {
                        table(align = "top", cell = { growX(); minWidth(0f) }) {
                            defaults { minWidth(0f) }
                            // 顶部市场状态与账户摘要
                            table(align = "left", cell = { growX(); padBottom(6f) }) {
                                pillTag(
                                    text = "[white]${curStatus.label} · 第 ${mSnap.tradingDay} 交易日[]",
                                    bgColor = if (curStatus == MarketStatus.OPEN) MenuV4Theme.PILL_INFO_BG else MenuV4Theme.SURFACE_ALERT_BG,
                                    accentBarColor = curStatus.colorHex,
                                    cell = { align("left") },
                                )
                                if (currentTab != StockTab.MARKET) {
                                    label(
                                        "[gray]保险池:[gold]${mSnap.insurancePoolMdc}[] [gray]累计:[white]${(mSnap.activeRoundMillis + inRoundActiveMillis) / 60_000L}m[]",
                                        align = "right", wrap = true, cell = { growX(); minWidth(0f); align("right") },
                                    )
                                }
                            }
                            row()
                            if (curStatus != MarketStatus.OPEN) {
                                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); minWidth(0f); padBottom(6f) }) {
                                    label(marketStatusDeniedMessage(curStatus), align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                                row()
                            } else if (!eligible) {
                                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); minWidth(0f); padBottom(6f) }) {
                                    label(eligibilityMsg, align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                }
                                row()
                            }
                            table(cell = { growX(); padBottom(8f) }) {
                                defaults { uniformX(); growX(); pad(2f) }
                                if (currentTab != StockTab.MARKET) {
                                    kpiTile(
                                        caption = "MDT 综合指数",
                                        valueMarkup = "[$idxColor]$idxValStr ($idxPctStr)[]",
                                        accentColor = idxColor,
                                        icon = "up",
                                        margin = 4f,
                                    )
                                }
                                kpiTile(
                                    caption = "证券资金 (可用/冻结)",
                                    valueMarkup = "[gold]${pSnap.stockAvailableMdc}[] / [gray]${pSnap.stockFrozenMdc} MDC[]",
                                    accentColor = MenuV4Theme.ACCENT,
                                    icon = "box",
                                    margin = 4f,
                                )
                                kpiTile(
                                    caption = "证券总资产",
                                    valueMarkup = "[cyan]$totalStockNetWorth MDC[]",
                                    accentColor = MenuV4Theme.INFO,
                                    icon = "star",
                                    margin = 4f,
                                )
                            }
                            row()

                            when (currentTab) {
                                StockTab.MARKET -> {
                                    marketTrendPanel(
                                        "MDT 综合指数", idxSym?.let { mSnap.barsBySymbol[it.symbol] }.orEmpty(),
                                        mSnap.tradingDay, idxSym?.lastPriceMilli, idxSym?.prevCloseMilli,
                                    )
                                    row()
                                    table(cell = { growX(); minWidth(0f); padBottom(6f) }) {
                                        table(align = "left", cell = { growX(); minWidth(0f) }) {
                                            label("[white]标的一览[]", align = "left", cell = { growX(); minWidth(0f) })
                                            row()
                                            label("[#9eafc4]点开查看走势与交易详情[]", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                        }
                                        button(
                                            text = if (rankMarketByChange) "[gold]排序：涨跌[]" else "[lightgray]排序：代码[]",
                                            style = "flatBordert",
                                            action = marketSortAct,
                                            cell = { height(32f); padLeft(4f); align("right") },
                                        )
                                    }
                                    row()
                                    if (mktSlice.isEmpty()) {
                                        emptyState("暂时没有可查看的标的。")
                                        row()
                                    }
                                    mktSlice.forEach { sym ->
                                        val col = changeColor(sym.lastPriceMilli, sym.prevCloseMilli)
                                        val pct = quoteDeltaText(sym.lastPriceMilli, sym.prevCloseMilli)
                                        buttonTable(
                                            style = MenuV4Theme.SURFACE_CARD,
                                            margin = 0f,
                                            action = openMarketActions[sym.symbol],
                                            cell = { growX(); minWidth(0f); minHeight(54f); padBottom(5f) },
                                        ) {
                                            image("whiteui", width = 3f, scaling = Scaling.stretch, color = col, cell = { fillY() })
                                            table(align = "left", margin = 8f, cell = { growX(); minWidth(0f) }) {
                                                label("[white]${sym.name}[]", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                                row()
                                                label("[#9eafc4]${sym.symbol} · ${sym.sector}[]", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                            }
                                            table(align = "right", margin = 8f, cell = { minWidth(0f); align("right") }) {
                                                label("[white]${formatPrice(sym.lastPriceMilli)} MDC[]", align = "right", cell = { growX(); minWidth(0f) })
                                                row()
                                                label("[$col]$pct[]", align = "right", wrap = true, cell = { growX(); minWidth(0f) })
                                            }
                                        }
                                        row()
                                    }
                                    if (mktMaxPage > 0) {
                                        pagerBar(
                                            page = mktSafePage + 1,
                                            totalPages = mktMaxPage + 1,
                                            onPrev = mktPrevAct,
                                            onNext = mktNextAct,
                                        )
                                    }
                                }

                                StockTab.POSITIONS -> {
                                    if (pSnap.positions.isEmpty()) {
                                        emptyState("暂无现货持仓，请在「大盘」挑选标的买入。")
                                    } else {
                                        val bySym = mSnap.symbols.associateBy { it.symbol }
                                        posSlice.forEach { pos ->
                                            val sym = bySym[pos.symbol]
                                            val curPriceMilli = sym?.lastPriceMilli ?: pos.avgCostMilli
                                            val mvMdc = MdtStorage.roundHalfUpMdc(pos.totalShares, curPriceMilli)
                                            val costMdc = MdtStorage.roundHalfUpMdc(pos.totalShares, pos.avgCostMilli)
                                            val pnlMdc = mvMdc - costMdc
                                            val pnlCol = if (pnlMdc > 0L) MenuV4Theme.SUCCESS else if (pnlMdc < 0L) MenuV4Theme.DANGER else MenuV4Theme.TEXT_SECONDARY
                                            val sellable = pos.sellableShares(mSnap.tradingDay)
                                            val t1 = pos.effectiveT1Locked(mSnap.tradingDay)
                                            buttonTable(
                                                style = MenuV4Theme.SURFACE_CARD,
                                                margin = 0f,
                                                action = openPosActions[pos.symbol],
                                                cell = { growX(); minHeight(56f); padBottom(5f) },
                                            ) {
                                                image("whiteui", width = 4f, scaling = Scaling.stretch, color = pnlCol, cell = { fillY() })
                                                table(align = "left", margin = 8f, cell = { growX() }) {
                                                    table(cell = { growX() }) {
                                                        label("[gold]${pos.symbol}[] [white]${sym?.name ?: ""} · ${pos.totalShares} 股[]", align = "left", wrap = true, cell = { growX() })
                                                        label("[$pnlCol]市值 $mvMdc (${if (pnlMdc >= 0) "+$pnlMdc" else "$pnlMdc"} MDC)[]", align = "right", cell = { align("right") })
                                                    }
                                                    row()
                                                    label(
                                                        "[lightgray]可卖 $sellable · T+1锁 $t1 (第${pos.unlockDay}日解) · 挂冻 ${pos.frozenShares} · 均价 ${formatPrice(pos.avgCostMilli)}",
                                                        align = "left",
                                                        wrap = true,
                                                        cell = { growX(); padTop(2f) },
                                                    )
                                                }
                                            }
                                            row()
                                        }
                                        if (posMaxPage > 0) {
                                            pagerBar(
                                                page = posSafePage + 1,
                                                totalPages = posMaxPage + 1,
                                                onPrev = posPrevAct,
                                                onNext = posNextAct,
                                            )
                                        }
                                    }
                                }

                                StockTab.MARGIN -> {
                                    label("[yellow]$MARGIN_TIER_CAP_NOTE", align = "left", wrap = true, cell = { growX(); minWidth(0f); padBottom(4f) })
                                    row()
                                    if (pSnap.marginPositions.isEmpty()) {
                                        table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 12f, cell = { growX(); minWidth(0f); padBottom(5f) }) {
                                            defaults { minWidth(0f) }
                                            label("[gray]暂无杠杆多空仓位，可在「大盘」点击标的进入杠杆模式（最高 1000x，严禁穿仓）。", align = "center", wrap = true, cell = { growX(); minWidth(0f) })
                                        }
                                        row()
                                    } else {
                                        val bySym = mSnap.symbols.associateBy { it.symbol }
                                        mgnSlice.forEach { mp ->
                                            val sym = bySym[mp.symbol]
                                            val isOpen = mp.status == "OPEN"
                                            val mark = sym?.let { MdtStorage.computeStockMarkPriceMilli(it.anchorPriceMilli) } ?: mp.entryPriceMilli
                                            val pnlShow = if (isOpen) {
                                                MdtStorage.computeStockMarginPnlPreviewMdc(mp.side, mp.notionalMdc, mp.entryPriceMilli, mark)
                                            } else {
                                                mp.realizedPnlMdc
                                            }
                                            val pnlCol = if (pnlShow > 0L) MenuV4Theme.SUCCESS else if (pnlShow < 0L) MenuV4Theme.DANGER else MenuV4Theme.TEXT_SECONDARY
                                            val dirTag = if (mp.side == "LONG") "[green]多" else "[red]空"
                                            val stTag = when (mp.status) {
                                                "OPEN" -> "[cyan]持仓中"
                                                "LIQUIDATED" -> "[red]触发强平保护(零穿仓)"
                                                "DAY_SETTLED" -> "[gold]日结平仓"
                                                else -> "[gray]已平仓"
                                            }
                                            table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); minWidth(0f); padBottom(5f) }) {
                                                defaults { minWidth(0f) }
                                                table(align = "left", cell = { growX(); minWidth(0f) }) {
                                                    defaults { minWidth(0f) }
                                                    label("#${mp.id} $dirTag${mp.leverage}x[] [gold]${mp.symbol}[] $stTag[]  [$pnlCol]${if (pnlShow >= 0) "+$pnlShow" else "$pnlShow"} MDC[]", align = "left", wrap = true, cell = { growX(); minWidth(0f) })
                                                    row()
                                                    val infoStr = if (isOpen) {
                                                        "[lightgray]保证金 ${mp.marginMdc} · 开仓 ${formatPrice(mp.entryPriceMilli)} · 标记 ${formatPrice(mark)} · 强平 [red]${formatPrice(mp.estLiqPriceMilli)}[]"
                                                    } else {
                                                        "[lightgray]保证金 ${mp.marginMdc} -> 结算返还 [gold]${mp.settlePayoutMdc} MDC[] (${mp.closedReason})"
                                                    }
                                                    label(infoStr, align = "left", wrap = true, cell = { growX(); minWidth(0f); padTop(2f) })
                                                }
                                                if (isOpen) {
                                                    val minHoldMs = minMarginHoldSeconds.coerceAtLeast(0).toLong() * 1000L
                                                    val heldMs = (System.currentTimeMillis() - mp.createdAt.toEpochMilli()).coerceAtLeast(0L)
                                                    val inHoldCooldown = minHoldMs > 0L && heldMs < minHoldMs
                                                    val remHoldSec = if (inHoldCooldown) ((minHoldMs - heldMs) + 999L) / 1000L else 0L
                                                    val canCloseMargin = (curStatus == MarketStatus.OPEN || curStatus == MarketStatus.CLOSED_ADMIN) && !inHoldCooldown
                                                    val btnText = if (inHoldCooldown) "[gray]冷静${remHoldSec}s" else "[gold]平仓"
                                                    button(text = btnText, style = "flatBordert", disabled = !canCloseMargin, action = closeMarginActions[mp.id], cell = { width(74f); height(36f); padLeft(6f) })
                                                }
                                            }
                                            row()
                                        }
                                        if (mgnMaxPage > 0) {
                                            pagerBar(
                                                page = mgnSafePage + 1,
                                                totalPages = mgnMaxPage + 1,
                                                onPrev = mgnPrevAct,
                                                onNext = mgnNextAct,
                                            )
                                        }
                                    }
                                }

                                StockTab.ORDERS -> {
                                    if (pSnap.openOrders.isEmpty()) {
                                        emptyState("当前没有挂单中的限价委托。")
                                    } else {
                                        ordSlice.forEach { ord ->
                                            table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); padBottom(5f) }) {
                                                table(align = "left", cell = { growX() }) {
                                                    val sideTxt = if (ord.side == "BUY") "[green]买入" else "[red]卖出"
                                                    label("#${ord.id} $sideTxt [gold]${ord.symbol}[] [white]@ ${formatPrice(ord.limitPriceMilli)} MDC", align = "left", wrap = true, cell = { growX() })
                                                    row()
                                                    label("[lightgray]已成 ${ord.filledQty}/${ord.qty} 股 · 冻结资金 ${ord.frozenRemainingMdc} MDC · ${ord.status}", align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                                }
                                                val canCancelOrd = curStatus == MarketStatus.OPEN || curStatus == MarketStatus.CLOSED_ADMIN
                                                button(text = "[red]撤单", style = "flatBordert", disabled = !canCancelOrd, action = cancelOrdActions[ord.id], cell = { width(74f); height(36f); padLeft(6f) })
                                            }
                                            row()
                                        }
                                        if (ordMaxPage > 0) {
                                            pagerBar(
                                                page = ordSafePage + 1,
                                                totalPages = ordMaxPage + 1,
                                                onPrev = ordPrevAct,
                                                onNext = ordNextAct,
                                            )
                                        }
                                    }
                                }

                                StockTab.IPO -> {
                                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 8f, cell = { growX(); padBottom(6f) }) {
                                        label("[gold]新股 IPO 打新认购 · 首日涨跌幅 ±20%（禁用杠杆）", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                                        row()
                                        table(cell = { growX() }) {
                                            label("认缴额:", align = "left", cell = { width(64f) })
                                            field(id = "stk_ipo_amt", text = ipoAmtText, hint = "至少100 MDC", maxLength = 10, cell = { growX(); height(36f) })
                                        }
                                    }
                                    row()
                                    if (ipoOfferSlice.isEmpty()) {
                                        emptyState("当前暂无正在招股或近期发行的 IPO 新股。")
                                    } else {
                                        ipoOfferSlice.forEach { offer ->
                                            val isOpen = offer.status == "OPEN"
                                            table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); padBottom(5f) }) {
                                                table(align = "left", cell = { growX() }) {
                                                    val stLabel = if (isOpen) "[green]招股中" else "[gold]第${offer.listedDay}日已上市"
                                                    label("#${offer.id} [gold]${offer.symbol}[] [white]${offer.name}[] $stLabel[]", align = "left", wrap = true, cell = { growX() })
                                                    row()
                                                    label(
                                                        "[lightgray]发行价 ${formatPrice(offer.issuePriceMilli)} · 发行 ${offer.offerShares} 股 · 第${offer.endDay}日配售 · 已认购 [gold]${offer.totalSubscribedMdc} MDC[]",
                                                        align = "left",
                                                        wrap = true,
                                                        cell = { growX(); padTop(2f) },
                                                    )
                                                }
                                                if (isOpen) {
                                                    button(text = "[green]申购", style = "flatBordert", disabled = !eligible || curStatus != MarketStatus.OPEN, action = ipoSubActions[offer.id], cell = { width(74f); height(36f); padLeft(6f) })
                                                }
                                            }
                                            row()
                                        }
                                    }
                                    if (pSnap.ipoSubs.isNotEmpty()) {
                                        label("[cyan]我的申购记录:", align = "left", cell = { growX(); padTop(4f); padBottom(2f) })
                                        row()
                                        pSnap.ipoSubs.take(4).forEach { sub ->
                                            table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 6f, cell = { growX(); padBottom(3f) }) {
                                                label("[gold]${sub.symbol}[] [white]认缴 ${sub.committedMdc} MDC[] · 配售 [green]${sub.allocatedShares} 股[] · 退款 [cyan]${sub.refundedMdc} MDC[] [gray](${sub.status})", align = "left", wrap = true, cell = { growX() })
                                            }
                                            row()
                                        }
                                    }
                                }

                                StockTab.NEWS -> {
                                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 8f, cell = { growX(); padBottom(4f) }) {
                                        label(
                                            "[lightgray]模拟盘快讯与公告集中在此查看；默认不向全服公屏广播，可输入 [gold]/stock alert on[] 订阅私发快讯。",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX() },
                                        )
                                    }
                                    row()
                                    if (newsSlice.isEmpty()) {
                                        table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 12f, cell = { growX(); minWidth(0f) }) {
                                            defaults { minWidth(0f) }
                                            label("[gray]暂无突发模拟盘快讯事件。", align = "center", wrap = true, cell = { growX(); minWidth(0f) })
                                        }
                                        row()
                                    } else {
                                        newsSlice.forEach { news ->
                                            val timeStr = STOCK_DATE_FMT.format(news.createdAt)
                                            val impactCol = if (news.impactBps > 0) MenuV4Theme.SUCCESS else if (news.impactBps < 0) MenuV4Theme.DANGER else MenuV4Theme.ACCENT
                                            val impactStr = if (news.impactBps == 0) "公告" else String.format(Locale.ROOT, "%+.2f%%", news.impactBps / 100.0)
                                            table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); minWidth(0f); padBottom(4f) }) {
                                                defaults { minWidth(0f) }
                                                table(cell = { growX(); minWidth(0f) }) {
                                                    label("[gold]${news.symbol}[]  [$impactCol]$impactStr[]", align = "left", cell = { align("left") })
                                                    label("[gray]$timeStr · 第${news.tradingDay}日[]", align = "right", cell = { growX(); align("right") })
                                                }
                                                row()
                                                label("[white]${news.headline}", align = "left", wrap = true, cell = { growX(); minWidth(0f); maxWidth(640f); padTop(2f) })
                                            }
                                            row()
                                        }
                                        if (newsMaxPage > 0) {
                                            pagerBar(
                                                page = newsSafePage + 1,
                                                totalPages = newsMaxPage + 1,
                                                onPrev = newsPrevAct,
                                                onNext = newsNextAct,
                                            )
                                        }
                                    }
                                }

                                StockTab.TRANSFER -> {
                                    val transferOutCooldownText = if (pSnap.transferOutCooldownRemainingSec > 0L) {
                                        "[yellow]冷却中（剩余 ${pSnap.transferOutCooldownRemainingSec}s）"
                                    } else if (transferOutCooldownSeconds > 0) {
                                        "[green]可转出（冷却 ${transferOutCooldownSeconds}s）"
                                    } else {
                                        "[green]可转出（未启用冷却）"
                                    }
                                    val transferOutBlocked = curStatus != MarketStatus.CLOSED_ADMIN && (
                                        pSnap.transferOutCooldownRemainingSec > 0L ||
                                            (dailyTransferOutCapMdc > 0L && pSnap.dailyTransferOutRemainingMdc <= 0L)
                                    )
                                    val canTransferOut = pSnap.stockAvailableMdc > 0L && !transferOutBlocked
                                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(8f) }) {
                                        label("[gold]模拟盘资金划转（1:1 整数 MDC · 保级底仓锁定）", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                                        row()
                                        label(
                                            "[lightgray]主钱包当前: [white]${pSnap.walletMdc} MDC[]  ·  保级留底(禁转): [cyan]${pSnap.walletFloorMdc} MDC[]",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padBottom(3f) },
                                        )
                                        row()
                                        label(
                                            "[lightgray]今日已转入: [white]${pSnap.dailyTransferInMdc}/$dailyTransferInCapMdc MDC[]  ·  今日已转出: [white]${pSnap.dailyTransferOutMdc}/${if (dailyTransferOutCapMdc > 0L) dailyTransferOutCapMdc.toString() else "不限"} MDC[]",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padBottom(3f) },
                                        )
                                        row()
                                        label(
                                            "[lightgray]转出冷却: $transferOutCooldownText[] [lightgray]·  今日剩余可转出: [gold]${if (dailyTransferOutCapMdc > 0L) "${pSnap.dailyTransferOutRemainingMdc} MDC" else "不限"}[]",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padBottom(3f) },
                                        )
                                        row()
                                        label(
                                            "[green]当前最大可转入: [gold]${pSnap.maxTransferInMdc} MDC[]  ·  [cyan]证券可转出余额: [gold]${pSnap.stockAvailableMdc} MDC[]",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padBottom(6f) },
                                        )
                                        row()
                                        if (curStatus == MarketStatus.CLOSED_ADMIN) {
                                            label("[yellow]管理员停用退场状态：资金转出不受每日上限与冷却限制，请尽快转出至主钱包。", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                                            row()
                                        }
                                        table(cell = { growX(); padBottom(6f) }) {
                                            label("划转金额:", align = "left", cell = { width(84f) })
                                            field(id = "stk_xfer_amt", text = transferAmtText, hint = "输入整数MDC", maxLength = 10, cell = { growX(); height(38f); padRight(6f) })
                                        }
                                        row()
                                        table(cell = { growX(); padBottom(6f) }) {
                                            defaults { uniformX(); growX(); height(36f); pad(2f) }
                                            button(text = "[green]转入模拟盘", style = "flatBordert", disabled = curStatus != MarketStatus.OPEN || pSnap.maxTransferInMdc <= 0L, action = xferInAct)
                                            button(text = "[cyan]转出回钱包", style = "flatBordert", disabled = !canTransferOut, action = xferOutAct)
                                        }
                                        row()
                                        table(cell = { growX() }) {
                                            defaults { uniformX(); growX(); height(34f); pad(2f) }
                                            button(text = "转入100", style = "flatBordert", disabled = curStatus != MarketStatus.OPEN || pSnap.maxTransferInMdc < 100L, action = xferIn100Act)
                                            button(text = "最大转入", style = "flatBordert", disabled = curStatus != MarketStatus.OPEN || pSnap.maxTransferInMdc <= 0L, action = xferInMaxAct)
                                            button(text = "全部转出", style = "flatBordert", disabled = !canTransferOut, action = xferOutAllAct)
                                        }
                                    }
                                }

                                StockTab.AUDITS -> {
                                    if (pSnap.recentAudits.isEmpty()) {
                                        emptyState("暂无证券资金或成交流水记录。")
                                    } else {
                                        audSlice.forEach { aud ->
                                            val timeStr = STOCK_DATE_FMT.format(aud.createdAt)
                                            val deltaStr = if (aud.mdcDelta > 0) "[green]+${aud.mdcDelta} MDC[]" else if (aud.mdcDelta < 0) "[red]${aud.mdcDelta} MDC[]" else "[gray]0 MDC[]"
                                            table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); minWidth(0f); padBottom(4f) }) {
                                                defaults { minWidth(0f) }
                                                table(cell = { growX(); minWidth(0f) }) {
                                                    label("[gold]${aud.action}[] ${aud.symbol ?: ""}  $deltaStr", align = "left", cell = { align("left") })
                                                    label("[gray]$timeStr[]", align = "right", cell = { growX(); align("right") })
                                                }
                                                row()
                                                label("[lightgray]手续费 ${aud.feeMdc} MDC · ${aud.detail}", align = "left", wrap = true, cell = { growX(); minWidth(0f); maxWidth(640f); padTop(2f) })
                                            }
                                            row()
                                        }
                                        if (audMaxPage > 0) {
                                            pagerBar(
                                                page = audSafePage + 1,
                                                totalPages = audMaxPage + 1,
                                                onPrev = audPrevAct,
                                                onNext = audNextAct,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    } finally {
        openedMenu?.let { untrackStockMenu(it) }
    }
}

// ---- 指令注册 ----
command("stock", "打开社区生态模拟盘或开关快讯订阅") {
    aliases = listOf("股市", "股票", "stockmarket")
    attr(ClientOnly)
    usage = "[alert <on|off>]"
    body {
        val p = player!!
        if (arg.isNotEmpty() && arg[0].equals("alert", ignoreCase = true)) {
            val uid = PlayerData[p].id
            val mode = arg.getOrNull(1)?.lowercase()
            when (mode) {
                "off" -> {
                    alertSubscribedUids.remove(uid)
                    reply("[yellow]已取消订阅模拟盘快讯私发。".with())
                }
                "on" -> {
                    alertSubscribedUids.add(uid)
                    reply("[green]已订阅模拟盘快讯私发（大单成交、自动快讯、日结、新股上市等，仅私发给你，不刷公屏）。".with())
                }
                else -> {
                    val nowSubscribed = if (alertSubscribedUids.contains(uid)) {
                        alertSubscribedUids.remove(uid)
                        false
                    } else {
                        alertSubscribedUids.add(uid)
                        true
                    }
                    reply((if (nowSubscribed) "[green]已订阅模拟盘快讯私发（仅私发给你，不刷公屏）。" else "[yellow]已取消订阅模拟盘快讯私发。").with())
                }
            }
            return@body
        }
        launch(Dispatchers.game) { openStockMarketMenu(p) }
    }
}

command("stockadmin", "管理指令：模拟盘状态/切日/IPO/新闻/强平") {
    aliases = listOf("股市管理", "股票管理")
    usage = "<status|nextday|ipo|news|sweep>"
    requirePermission("wayzer.admin.stockMarket")
    body {
        val sub = arg.getOrNull(0)?.lowercase() ?: "status"
        if (sub != "status") {
            player?.let { if (!with(trustLevel) { isTrustAdmin(it) }) returnReply("[red]权限受限：模拟盘管理写操作仅限核心 4 级管理员或控制台执行（4- 常务管理不可控盘）。".with()) }
        }
        when (sub) {
            "status" -> {
                val snap = cachedMarketSnapshot
                val st = currentMarketStatus()
                val idx = snap.symbols.firstOrNull { it.isIndex }
                reply(
                    "[cyan]模拟盘状态=[white]${st.code} [cyan]交易日=[white]${snap.tradingDay} [cyan]累计=[white]${(snap.activeRoundMillis + inRoundActiveMillis) / 60_000L}m [cyan]MDTIDX=[white]${idx?.let { formatPrice(it.lastPriceMilli) } ?: "--"} [cyan]保险池=[white]${snap.insurancePoolMdc} MDC [cyan]销毁=[white]${snap.burnedFeeMdc} MDC [cyan]IPO=[white]${snap.openIpos.count { it.status == "OPEN" }}".with()
                )
            }
            "nextday" -> {
                launch(Dispatchers.game) {
                    flushAndTryRolloverTradingDay(forceAdvance = true, reason = "管理员手动日结")
                    reply("[green]已手动推进模拟盘交易日。".with())
                }
            }
            "sweep" -> {
                launch(Dispatchers.game) {
                    val liqs = withContext(Dispatchers.IO) {
                        marketMutex.withLock {
                            val list = MdtStorage.runStockMarginLiquidationSweep(null, marginFeeBps, minOrderFeeMdc, maxDailyMarginProfitMdc)
                            refreshMarketSnapshotLocked()
                            list
                        }
                    }
                    maybeBroadcastLiquidations(liqs)
                    reply("[green]已完成强平扫描，触发强平 ${liqs.size} 笔。".with())
                }
            }
            "news" -> {
                val sym = arg.getOrNull(1)?.uppercase()
                    ?: returnReply("[red]用法：/stockadmin news <代码> <标题...> [bps(-500..500)]".with())
                if (arg.size < 3) {
                    returnReply("[red]用法：/stockadmin news <代码> <标题...> [bps(-500..500)]".with())
                }
                val lastBps = if (arg.size >= 4) arg.lastOrNull()?.toIntOrNull() else null
                val impact = lastBps ?: 250
                val titleTokens = if (lastBps != null) arg.subList(2, arg.size - 1) else arg.drop(2)
                val headline = titleTokens.joinToString(" ").trim().takeIf { it.isNotBlank() } ?: "$sym 突发重大基本面异动"
                launch(Dispatchers.game) {
                    val recPair = withContext(Dispatchers.IO) {
                        marketMutex.withLock {
                            val rec = MdtStorage.recordStockNews(sym, headline, impact, source = "ADMIN")
                            val liqs = if (rec != null) MdtStorage.runStockMarginLiquidationSweep(setOf(rec.symbol), marginFeeBps, minOrderFeeMdc, maxDailyMarginProfitMdc) else emptyList()
                            refreshMarketSnapshotLocked()
                            rec?.let { it to liqs }
                        }
                    }
                    if (recPair == null) {
                        reply("[red]未知可交易标的代码：$sym".with())
                    } else {
                        val (newsRec, liqList) = recPair
                        val pctStr = String.format(Locale.ROOT, "%+.2f%%", newsRec.impactBps / 100.0)
                        broadcastStockAlert("[gold]【模拟盘快讯】[] [white]${newsRec.symbol}[] [gold]($pctStr)[] [lightgray]${newsRec.headline}")
                        maybeBroadcastLiquidations(liqList)
                        reply("[green]已发布模拟盘快讯并调整 ${newsRec.symbol} 锚定价 ($pctStr)。".with())
                    }
                }
            }
            "ipo" -> {
                val op = arg.getOrNull(1)?.lowercase()
                when (op) {
                    "demo" -> {
                        val suffix = (System.currentTimeMillis() % 1000).toInt()
                        val code = "IPO$suffix"
                        launch(Dispatchers.game) {
                            val res = withContext(Dispatchers.IO) {
                                marketMutex.withLock {
                                    val r = MdtStorage.createStockIpoOffer(code, "$code 新星科技", "新股科创", 100_000L, 1_000L, 1)
                                    refreshMarketSnapshotLocked()
                                    r
                                }
                            }
                            reply((if (res.success) "[green]${res.message}" else "[red]${res.message}").with())
                        }
                    }
                    "create" -> {
                        val sym = arg.getOrNull(2)?.uppercase()
                        val trailingDays = if (arg.size >= 8) arg.lastOrNull()?.toIntOrNull() else null
                        val numTailStart = if (trailingDays != null) arg.size - 4 else arg.size - 3
                        val canParseMultiWord = sym != null && numTailStart >= 4 &&
                            parsePriceMilli(arg.getOrNull(numTailStart + 1) ?: "") != null &&
                            arg.getOrNull(numTailStart + 2)?.toLongOrNull() != null
                        val name: String?
                        val sector: String
                        val priceMilli: Long?
                        val shares: Long?
                        val days: Int
                        if (canParseMultiWord) {
                            name = arg.subList(3, numTailStart).joinToString(" ").trim().takeIf { it.isNotBlank() }
                            sector = arg[numTailStart]
                            priceMilli = parsePriceMilli(arg[numTailStart + 1])
                            shares = arg[numTailStart + 2].toLongOrNull()
                            days = trailingDays ?: 1
                        } else {
                            name = arg.getOrNull(3)
                            sector = arg.getOrNull(4) ?: "新股IPO"
                            priceMilli = arg.getOrNull(5)?.let { parsePriceMilli(it) }
                            shares = arg.getOrNull(6)?.toLongOrNull()
                            days = arg.getOrNull(7)?.toIntOrNull() ?: 1
                        }
                        if (sym == null || name == null || priceMilli == null || shares == null) {
                            returnReply("[red]用法：/stockadmin ipo create <代码> <名称...> <行业> <发行价> <发行股数> [天数]".with())
                        }
                        launch(Dispatchers.game) {
                            val res = withContext(Dispatchers.IO) {
                                marketMutex.withLock {
                                    val r = MdtStorage.createStockIpoOffer(sym, name, sector, priceMilli, shares, days)
                                    refreshMarketSnapshotLocked()
                                    r
                                }
                            }
                            reply((if (res.success) "[green]${res.message}" else "[red]${res.message}").with())
                        }
                    }
                    "settle" -> {
                        val oid = arg.getOrNull(2)?.toIntOrNull()
                            ?: returnReply("[red]用法：/stockadmin ipo settle <offerId>".with())
                        launch(Dispatchers.game) {
                            val res = withContext(Dispatchers.IO) {
                                marketMutex.withLock {
                                    val r = MdtStorage.settleStockIpoOffer(oid)
                                    refreshMarketSnapshotLocked()
                                    r
                                }
                            }
                            if (res.success) {
                                broadcastStockAlert("[gold]【模拟盘新股上市】[] [lightgray]${res.message}")
                            }
                            reply((if (res.success) "[green]${res.message}" else "[red]${res.message}").with())
                        }
                    }
                    else -> reply("[red]用法：/stockadmin ipo <demo|create|settle>".with())
                }
            }
            else -> reply("[red]用法：/stockadmin <status|nextday|ipo|news|sweep>".with())
        }
    }
}
PermissionApi.registerDefault("wayzer.admin.stockMarket", group = "@admin")

// ---- 记分板单行插件扩展（scoreboard.ext.stock） ----
registerVar("scoreboard.ext.stock", "社区生态模拟盘大盘状态显示", DynamicVar {
    if (!stockEnabled()) return@DynamicVar null
    val status = currentMarketStatus()
    if (status == MarketStatus.HALTED_PVP) {
        return@DynamicVar "{cK}模拟盘行情: [red]PvP休市停盘[]".with()
    }
    if (status == MarketStatus.HALTED_SANDBOX) {
        return@DynamicVar "{cK}模拟盘行情: [yellow]沙盒休市[]".with()
    }
    val idx = cachedMarketSnapshot.symbols.firstOrNull { it.isIndex } ?: return@DynamicVar null
    val col = changeColor(idx.lastPriceMilli, idx.prevCloseMilli)
    val pct = formatPct(idx.lastPriceMilli, idx.prevCloseMilli)
    "{cK}MDT指数(D${cachedMarketSnapshot.tradingDay}): {cV}${formatPrice(idx.lastPriceMilli)} [$col]$pct[]".with()
})

// ---- SA 自定义事件与对局生命周期采集（仅采集生态基本面，杜绝单人固定模数触发正向快讯套利） ----
listenTo<LotteryDrawnEvent> {
    if (currentMarketStatus() != MarketStatus.OPEN) return@listenTo
    fundLottDraws.addAndGet(drawCount.coerceAtLeast(1))
    if (bestQualityRank >= 2) fundLottHighHits.incrementAndGet()
}

listenTo<ShopPurchaseEvent> {
    if (currentMarketStatus() != MarketStatus.OPEN) return@listenTo
    fundMiltShopBuys.incrementAndGet()
}

listenTo<ForumPostCreatedEvent> {
    if (currentMarketStatus() != MarketStatus.OPEN) return@listenTo
    fundMediPosts.incrementAndGet()
}

listenTo<PlayerLikedEvent> {
    if (currentMarketStatus() != MarketStatus.OPEN) return@listenTo
    fundMediSocials.incrementAndGet()
}

listenTo<PlayerRecognizedEvent> {
    if (currentMarketStatus() != MarketStatus.OPEN) return@listenTo
    fundMediSocials.incrementAndGet()
}

listenTo<RedPacketSentEvent> {
    if (currentMarketStatus() != MarketStatus.OPEN) return@listenTo
    fundMediRedPackets.incrementAndGet()
}

listen<EventType.BlockBuildEndEvent> {
    if (it.breaking || currentMarketStatus() != MarketStatus.OPEN) return@listen
    fundInfraBuilds.incrementAndGet()
}

listenTo<DatabaseFeatureChangedEvent> {
    if (feature != DatabaseFeature.StockMarket) return@listenTo
    launch(Dispatchers.game) { closeAllStockMenus() }
    launch(Dispatchers.IO) {
        marketMutex.withLock { refreshMarketSnapshotLocked() }
    }
}

listenTo<wayzer.Maps.GameOverEvent>(Event.Priority.After) {
    if (cancelled || settledThisRound) return@listenTo
    settledThisRound = true
    launch(Dispatchers.game) {
        flushAndTryRolloverTradingDay(forceAdvance = false, reason = "对局结束")
    }
}

listenTo<wayzer.MapChangeEvent>(Event.Priority.Before) {
    if (!settledThisRound && inRoundActiveMillis > 0L) {
        settledThisRound = true
        launch(Dispatchers.game) {
            flushAndTryRolloverTradingDay(forceAdvance = false, reason = "切换地图")
        }
    }
}

listen<EventType.ResetEvent> {
    gameRoundGeneration++
    settledThisRound = false
    inRoundActiveMillis = 0L
    closeAllStockMenus()
    launch(Dispatchers.IO) {
        marketMutex.withLock { writeStockMarketJsonFile(cachedMarketSnapshot) }
    }
}

onEnable {
    launch(Dispatchers.IO) {
        marketMutex.withLock {
            val snap = MdtStorage.ensureStockMarketInitialized(
                seeds = DEFAULT_STOCK_SEEDS,
                limitBps = dailyLimitBps,
                baseSpreadBps = makerBaseSpreadBps,
                makerDailyCapMdc = makerDailyCapMdc,
            )
            cachedMarketSnapshot = snap
            writeStockMarketJsonFile(snap)
        }
    }
    var loopTickCount = 0L
    loop(Dispatchers.game) {
        delay(10_000L)
        loopTickCount++
        val stNow = currentMarketStatus()
        if (stNow.code != lastExportedStatusCode) {
            launch(Dispatchers.IO) {
                marketMutex.withLock { writeStockMarketJsonFile(cachedMarketSnapshot, stNow) }
            }
        }
        if (!state.gameOver && stNow == MarketStatus.OPEN && Groups.player.size() > 0) {
            inRoundActiveMillis += 10_000L
            fundActivePlayerTicks.addAndGet(Groups.player.size().toLong())
            maybeEmitRandomMacroNews(cachedMarketSnapshot)
            val autoMs = autoRolloverRoundMinutes.coerceAtLeast(30) * 60_000L
            if (inRoundActiveMillis >= autoMs) {
                flushAndTryRolloverTradingDay(forceAdvance = true, reason = "长局自动切日")
            } else if ((inRoundActiveMillis / 10_000L) % 3L == 0L) {
                launch(Dispatchers.IO) {
                    val liqs = marketMutex.withLock {
                        if (currentMarketStatus() != MarketStatus.OPEN) return@withLock emptyList()
                        val list = MdtStorage.runStockMarginLiquidationSweep(null, marginFeeBps, minOrderFeeMdc, maxDailyMarginProfitMdc)
                        if (list.isNotEmpty()) refreshMarketSnapshotLocked()
                        else writeStockMarketJsonFile(cachedMarketSnapshot)
                        list
                    }
                    maybeBroadcastLiquidations(liqs)
                }
            }
        } else if (loopTickCount % 6L == 0L) {
            launch(Dispatchers.IO) {
                marketMutex.withLock { writeStockMarketJsonFile(cachedMarketSnapshot, stNow) }
            }
        }
    }
}

onDisable {
    closeAllStockMenus()
    val addMs = inRoundActiveMillis
    inRoundActiveMillis = 0L
    if (addMs > 0L) {
        runBlocking(Dispatchers.IO) {
            runCatching { MdtStorage.accumulateStockRoundMillis(addMs) }
        }
    }
}
