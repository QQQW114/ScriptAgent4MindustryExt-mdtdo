@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("wayzer/user/trustLevel", "信任等级与账号主体")
@file:Depends("wayzer/user/seniorityLevel", "资历等级准入门槛")
@file:Depends("wayzer/user/trustPoint", "MDC钱包与缓存同步")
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
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.seconds

private val trustLevel = contextScript<TrustLevel>()
private val seniorityLevel = contextScript<SeniorityLevel>()
private val trustPoint = contextScript<TrustPoint>()

// ---- 配置项（适配 main 主服与 mdc-do 分服差异化经济参数） ----
private val dailyTransferInCapMdc by config.key(10_000L, "单日银证转入上限(MDC)")
private val spotFeeBps by config.key(20, "现货交易手续费(万分比，默认20=0.2%)")
private val minOrderFeeMdc by config.key(1L, "单笔成交保底手续费(MDC)")
private val minOrderNotionalMdc by config.key(100L, "单笔最小成交金额(MDC)")
private val dailyLimitBps by config.key(1000, "单交易日涨跌停幅度(万分比，默认1000=10%)")
private val maxHoldingPctBps by config.key(1500, "单人单股最大持仓占比(万分比，默认1500=15%)")
private val makerDailyCapMdc by config.key(50_000L, "系统做市商单日净买出资金上限(MDC)")
private val makerBaseSpreadBps by config.key(50, "系统做市商基础半价差(万分比，默认50=0.5%)")
private val minEffectiveRoundMinutes by config.key(15, "推进1个交易日所需的最低累计有效对局时长(分钟)")
private val autoRolloverRoundMinutes by config.key(90, "单局持续开市自动强制切日时长(分钟)")
private val bigTradeAlertMdc by config.key(5_000L, "全服大单成交快讯播报门槛(MDC)")
private val requiredSeniorityLevel by config.key(2, "股票开户与交易最低资历等级")
private val pvpMarketHalted by config.key(true, "地图为PvP模式时是否休市停盘禁止交易")

private val STOCK_DATE_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(MdtStorage.SHANGHAI_ZONE)
private val BROADCAST_COOLDOWN_MS = 60_000L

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
        name = "欧皇彩票集团",
        sector = "抽奖生态",
        isIndex = false,
        totalShares = 100_000L,
        makerShares = 60_000L,
        basePriceMilli = 120_000L,
    ),
    MdtStorage.StockSymbolSeed(
        symbol = "KRMI",
        name = "久留美博弈银行",
        sector = "签到金融",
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
    CLOSED_ADMIN("CLOSED_ADMIN", "管理停用", MenuV4Theme.TEXT_MUTED),
}

private enum class StockTab(val code: String, val label: String, val icon: String) {
    MARKET("market", "行情大盘", "up"),
    POSITIONS("positions", "我的持仓", "box"),
    ORDERS("orders", "当前挂单", "list"),
    TRANSFER("transfer", "银证转账", "refresh"),
    AUDITS("audits", "流水记录", "info"),
}

private val marketMutex = Mutex()
@Volatile private var cachedMarketSnapshot = MdtStorage.StockMarketSnapshot()
@Volatile private var gameRoundGeneration = 0L
@Volatile private var settledThisRound = false
@Volatile private var inRoundActiveMillis = 0L

private val activeMenus = ConcurrentHashMap<String, MenuV4>()
private val alertMutedUids = ConcurrentHashMap.newKeySet<String>()
private val symbolBroadcastAt = ConcurrentHashMap<String, Long>()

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
    MarketStatus.HALTED_PVP -> "[red]当前为 PvP 对战模式，股票市场休市停盘，暂停一切买入、卖出、挂单与撮合交易！"
    MarketStatus.HALTED_SANDBOX -> "[yellow]当前为沙盒/编辑器/无限资源模式，股票市场休市停盘，禁止交易与基本面采集。"
    MarketStatus.CLOSED_ADMIN -> "[red]股票交易市场当前已被管理员关闭。"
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

private fun buildAsciiSparkline(bars: List<MdtStorage.StockBarRecord>): String {
    if (bars.size < 2) return "------"
    val recent = bars.takeLast(12)
    val minP = recent.minOf { it.closeMilli }
    val maxP = recent.maxOf { it.closeMilli }
    if (maxP <= minP) return "=".repeat(recent.size)
    val glyphs = charArrayOf('_', '.', '-', '~', '^', '*')
    return buildString {
        recent.forEach { bar ->
            val ratio = (bar.closeMilli - minP).toDouble() / (maxP - minP).toDouble()
            val idx = (ratio * (glyphs.size - 1)).roundToLong().toInt().coerceIn(0, glyphs.lastIndex)
            append(glyphs[idx])
        }
    }
}

private fun checkAccountEligibility(player: Player): Pair<Boolean, String> {
    val uid = PlayerData[player].id
    if (!PlayerData[player].authed || !MdtStorage.isPersistentAccountUid(uid)) {
        return false to "[yellow]未登录游客无法参与股票交易，请先使用 [gold]/login[] 或 [gold]/register[]。"
    }
    val seniority = with(seniorityLevel) { getSeniorityLevel(player) }
    val trust4 = with(trustLevel) { isTrustAdmin(player) } || player.admin
    if (!trust4 && seniority < requiredSeniorityLevel) {
        return false to "[yellow]股票开户需要 [cyan]资历 $requiredSeniorityLevel 级[yellow]（当前资历 $seniority 级），请先通过在线时长与累计 MDC 提升资历。"
    }
    return true to ""
}

private fun resetFundamentalCounters() {
    fundLottDraws.set(0)
    fundLottHighHits.set(0)
    fundMiltShopBuys.set(0)
    fundMediPosts.set(0)
    fundMediSocials.set(0)
    fundMediRedPackets.set(0)
    fundInfraBuilds.set(0)
    fundActivePlayerTicks.set(0L)
}

private fun computeAnchorTargetsLocked(
    snapshot: MdtStorage.StockMarketSnapshot,
    todaySignIn: MdtStorage.SignInTodayStats,
): Map<String, Long> {
    val lottDraws = fundLottDraws.getAndSet(0)
    val lottHits = fundLottHighHits.getAndSet(0)
    val miltBuys = fundMiltShopBuys.getAndSet(0)
    val mediPosts = fundMediPosts.getAndSet(0)
    val mediSocials = fundMediSocials.getAndSet(0)
    val mediPackets = fundMediRedPackets.getAndSet(0)
    val infraBuilds = fundInfraBuilds.getAndSet(0)
    val activeTicks = fundActivePlayerTicks.getAndSet(0L)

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

private suspend fun refreshMarketSnapshotLocked() {
    cachedMarketSnapshot = MdtStorage.getStockMarketSnapshot(dailyLimitBps, makerBaseSpreadBps)
}

private fun maybeBroadcastTradeNotice(result: MdtStorage.StockOrderResult) {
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
    val msg = "$limitTag [white]$sym [lightgray]大额成交 [gold]${result.totalNotionalMdc} MDC[lightgray]（输入 /stock 看盘）"
    launch(Dispatchers.game) {
        Groups.player.forEach { p ->
            val uid = PlayerData[p].id
            if (!alertMutedUids.contains(uid)) {
                p.sendMessage(msg)
            }
        }
    }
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
            val snap = MdtStorage.getStockMarketSnapshot(dailyLimitBps, makerBaseSpreadBps)
            val targets = computeAnchorTargetsLocked(snap, signInStats)
            val minMs = minEffectiveRoundMinutes.coerceAtLeast(1) * 60_000L
            val res = MdtStorage.advanceStockTradingDay(
                anchorTargetMilliBySymbol = targets,
                minEffectiveRoundMillis = minMs,
                forceAdvance = forceAdvance,
            )
            refreshMarketSnapshotLocked()
            res
        }
    }
    if (rollover.advanced) {
        val idxStr = formatPrice(rollover.indexMilli)
        val pctStr = String.format(Locale.ROOT, "%+.2f%%", rollover.indexChangePct)
        val msg = "[gold]【股市日结 · 第${rollover.newTradingDay}交易日】[] [lightgray]($reason) MDT综合指数 [white]$idxStr[] ($pctStr)，T+1持仓已解锁！"
        launch(Dispatchers.game) {
            Groups.player.forEach { p ->
                if (!alertMutedUids.contains(PlayerData[p].id)) {
                    p.sendMessage(msg)
                }
            }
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
    activeMenus.values.toList().forEach { menu ->
        runCatching { menu.close() }
    }
    activeMenus.clear()
}

private suspend fun openConfirmActionModal(
    player: Player,
    title: String,
    summaryLines: List<String>,
    confirmLabel: String = "确认执行",
    confirmStyle: String = "flatBordert",
): Boolean {
    var confirmed = false
    MenuV4.open(
        player = player,
        title = title,
        fillScreen = false,
        timeout = 60.seconds,
        layer = MenuV4Layer.CONFIRM,
    ) {
        val confirmMenu = this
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
    return confirmed
}

private suspend fun openStockDetailModal(
    player: Player,
    symbolCode: String,
    initialGen: Long,
    onMutated: suspend () -> Unit,
) {
    var orderSide = "BUY"
    var orderType = "LIMIT"
    var qtyText = "10"
    var priceText = ""
    var lastStatusMsg: String? = null
    var pSnap = loadPlayerSnapshotForUi(player)

    MenuV4.open(
        player = player,
        title = "个股详情与下单 - $symbolCode",
        fillScreen = false,
        timeout = 180.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val modal = this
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
            val pos = pSnap.positions.firstOrNull { it.symbol == symbolCode }
            val sellable = pos?.sellableShares(market.tradingDay) ?: 0L
            val (eligible, eligibilityMsg) = checkAccountEligibility(player)
            val statusNow = currentMarketStatus()
            val canTradeNow = statusNow == MarketStatus.OPEN && eligible
            val bids = market.bidsBySymbol[symbolCode].orEmpty()
            val asks = market.asksBySymbol[symbolCode].orEmpty()
            val bars = market.barsBySymbol[symbolCode].orEmpty()
            val chgPct = formatPct(sym.lastPriceMilli, sym.prevCloseMilli)
            val chgCol = changeColor(sym.lastPriceMilli, sym.prevCloseMilli)

            val switchSideBuy = action("stk_side_buy") { res ->
                qtyText = res.string("stk_qty") ?: qtyText
                priceText = res.string("stk_price") ?: priceText
                orderSide = "BUY"
                modal.refresh()
            }
            val switchSideSell = action("stk_side_sell") { res ->
                qtyText = res.string("stk_qty") ?: qtyText
                priceText = res.string("stk_price") ?: priceText
                orderSide = "SELL"
                modal.refresh()
            }
            val switchTypeLimit = action("stk_type_limit") { res ->
                qtyText = res.string("stk_qty") ?: qtyText
                priceText = res.string("stk_price") ?: priceText
                orderType = "LIMIT"
                modal.refresh()
            }
            val switchTypeMarket = action("stk_type_market") { res ->
                qtyText = res.string("stk_qty") ?: qtyText
                priceText = res.string("stk_price") ?: priceText
                orderType = "MARKET"
                modal.refresh()
            }
            val preset1 = action("stk_q_1") { qtyText = "1"; modal.refresh() }
            val preset5 = action("stk_q_5") { qtyText = "5"; modal.refresh() }
            val preset10 = action("stk_q_10") { qtyText = "10"; modal.refresh() }
            val preset50 = action("stk_q_50") { qtyText = "50"; modal.refresh() }
            val presetSellAll = action("stk_q_all") {
                qtyText = sellable.coerceAtLeast(1L).toString()
                orderSide = "SELL"
                modal.refresh()
            }
            val submitAct = action("stk_order_submit") { res ->
                val rawQty = (res.string("stk_qty") ?: qtyText).trim().toLongOrNull()
                val rawPrice = res.string("stk_price") ?: priceText
                qtyText = res.string("stk_qty") ?: qtyText
                priceText = rawPrice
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
                val (eligible, err) = checkAccountEligibility(player)
                if (!eligible) {
                    lastStatusMsg = err
                    modal.refresh()
                    return@action
                }
                if (rawQty == null || rawQty <= 0L) {
                    lastStatusMsg = "[red]请输入有效的正整数股数。"
                    modal.refresh()
                    return@action
                }
                val limitMilli = if (orderType == "LIMIT") {
                    parsePriceMilli(rawPrice) ?: run {
                        lastStatusMsg = "[red]请输入有效的委托价格（最多3位小数）。"
                        modal.refresh()
                        return@action
                    }
                } else {
                    if (orderSide == "BUY") sym.makerAskMilli else sym.makerBidMilli
                }
                val estNotional = MdtStorage.roundHalfUpMdc(rawQty, limitMilli)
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
                    add("参考价格：[white]${if (orderType == "MARKET") "按盘口即时成交" else "${formatPrice(limitMilli)} MDC"}[]")
                    add("预估成交额：[gold]$estNotional MDC[]（四舍五入整数）")
                    add("预估手续费：[yellow]$estFee MDC[]（保底 $minOrderFeeMdc MDC）")
                    if (orderSide == "BUY") {
                        add("[cyan]提示：今日买入股份将实行 T+1 锁仓，下一有效交易日自动解锁。")
                    }
                }
                val okConfirm = openConfirmActionModal(player, "确认委托下单", confirmLines, "确认下单")
                if (!okConfirm) return@action

                val reqId = UUID.randomUUID().toString()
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
                            )
                            refreshMarketSnapshotLocked()
                            r
                        }
                    }
                }
                if (orderRes.success) {
                    maybeBroadcastTradeNotice(orderRes)
                    pSnap = loadPlayerSnapshotForUi(player)
                    lastStatusMsg = "[green]${orderRes.message}"
                    MenuV4Toast.info(player, "[green]委托执行成功！", 2.5f)
                    onMutated()
                } else {
                    pSnap = loadPlayerSnapshotForUi(player)
                    lastStatusMsg = "[red]${orderRes.message}"
                }
                modal.refresh()
            }

            responsiveModal(desktopWidth = 560f, compactWidth = 420f) {
                label("[gold]${sym.symbol}[] [white]${sym.name}[]  [$chgCol]${formatPrice(sym.lastPriceMilli)} ($chgPct)[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                row()
                label(
                    "[lightgray]锚定 ${formatPrice(sym.anchorPriceMilli)} · 昨收 ${formatPrice(sym.prevCloseMilli)} · 涨停 ${formatPrice(sym.limitUpMilli)} / 跌停 ${formatPrice(sym.limitDownMilli)} · 量 ${sym.dayVolume}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(3f) },
                )
                row()
                label("[gray]近12日走势: [white]${buildAsciiSparkline(bars)}[]  [lightgray]做市买卖: [green]${formatPrice(sym.makerBidMilli)}[] / [red]${formatPrice(sym.makerAskMilli)}[]", align = "left", wrap = true, cell = { growX(); padBottom(5f) })
                row()
                // 买卖五档摘要（左买右卖，精简节点防爆包）
                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 6f, cell = { growX(); padBottom(6f) }) {
                    defaults { uniformX(); growX(); align("top") }
                    table(align = "left") {
                        label("[green]买盘 (Bids)", align = "left", cell = { growX(); padBottom(2f) })
                        row()
                        if (bids.isEmpty()) {
                            label("[gray]暂无买盘", align = "left", cell = { growX() })
                        } else {
                            bids.take(3).forEachIndexed { idx, lv ->
                                val tag = if (lv.isMaker) "[做市]" else "[玩家]"
                                label("[green]买${idx + 1} ${formatPrice(lv.priceMilli)} × ${lv.totalRemainingQty} $tag", align = "left", wrap = true, cell = { growX() })
                                row()
                            }
                        }
                    }
                    table(align = "left") {
                        label("[red]卖盘 (Asks)", align = "left", cell = { growX(); padBottom(2f) })
                        row()
                        if (asks.isEmpty()) {
                            label("[gray]暂无卖盘", align = "left", cell = { growX() })
                        } else {
                            asks.take(3).forEachIndexed { idx, lv ->
                                val tag = if (lv.isMaker) "[做市]" else "[玩家]"
                                label("[red]卖${idx + 1} ${formatPrice(lv.priceMilli)} × ${lv.totalRemainingQty} $tag", align = "left", wrap = true, cell = { growX() })
                                row()
                            }
                        }
                    }
                }
                row()
                if (statusNow != MarketStatus.OPEN) {
                    label(marketStatusDeniedMessage(statusNow), align = "left", wrap = true, cell = { growX(); padBottom(6f) })
                    row()
                } else if (!eligible) {
                    label(eligibilityMsg, align = "left", wrap = true, cell = { growX(); padBottom(6f) })
                    row()
                }
                label("[cyan]可用资金: [gold]${pSnap.stockAvailableMdc} MDC[]  [lightgray]持仓: [white]${pos?.totalShares ?: 0L}股 (可卖 $sellable)[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                row()
                table(cell = { growX(); padBottom(4f) }) {
                    defaults { uniformX(); growX(); height(34f); pad(2f) }
                    button(text = if (orderSide == "BUY") "[green]● 买入" else "[lightgray]买入", style = if (orderSide == "BUY") "flatTogglet" else "flatBordert", action = switchSideBuy)
                    button(text = if (orderSide == "SELL") "[red]● 卖出" else "[lightgray]卖出", style = if (orderSide == "SELL") "flatTogglet" else "flatBordert", action = switchSideSell)
                    button(text = if (orderType == "LIMIT") "[gold]● 限价" else "[lightgray]限价", style = if (orderType == "LIMIT") "flatTogglet" else "flatBordert", action = switchTypeLimit)
                    button(text = if (orderType == "MARKET") "[gold]● 市价" else "[lightgray]市价", style = if (orderType == "MARKET") "flatTogglet" else "flatBordert", action = switchTypeMarket)
                }
                row()
                table(cell = { growX(); padBottom(4f) }) {
                    label("数量(股):", align = "left", cell = { width(86f) })
                    field(id = "stk_qty", text = qtyText, hint = "正整数股数", maxLength = 12, cell = { growX(); height(36f); padRight(6f) })
                    if (orderType == "LIMIT") {
                        label("限价:", align = "left", cell = { width(50f) })
                        field(id = "stk_price", text = priceText, hint = "MDC价", maxLength = 14, cell = { width(120f); height(36f) })
                    } else {
                        label("[gray]按盘口最优价成交", align = "left", cell = { width(170f) })
                    }
                }
                row()
                table(cell = { growX(); padBottom(6f) }) {
                    defaults { uniformX(); growX(); height(32f); pad(2f) }
                    button(text = "1股", style = "flatBordert", action = preset1)
                    button(text = "5股", style = "flatBordert", action = preset5)
                    button(text = "10股", style = "flatBordert", action = preset10)
                    button(text = "50股", style = "flatBordert", action = preset50)
                    button(text = "卖全仓", style = "flatBordert", disabled = sellable <= 0L, action = presetSellAll)
                }
                row()
                lastStatusMsg?.takeIf { it.isNotBlank() }?.let { statusText ->
                    label(statusText, align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                    row()
                }
                button(
                    text = when {
                        statusNow != MarketStatus.OPEN -> "[gray]休市停盘中"
                        !eligible -> "[gray]需登录且资历${requiredSeniorityLevel}级"
                        else -> "[gold]提交${if (orderSide == "BUY") "买入" else "卖出"}委托"
                    },
                    style = "flatBordert",
                    disabled = !canTradeNow,
                    action = submitAct,
                    cell = { growX(); height(42f) },
                )
            }
        }
    }
}

suspend fun openStockMarketMenu(player: Player) {
    val uid = PlayerData[player].id
    var currentTab = StockTab.MARKET
    var page = 0
    var transferAmtText = "500"
    var pSnap = loadPlayerSnapshotForUi(player)
    val openGen = gameRoundGeneration
    var openedMenu: MenuV4? = null

    try {
        MenuV4.open(
            player = player,
            title = "MDT DO 股票交易市场",
            fillScreen = true,
            timeout = 240.seconds,
            layer = MenuV4Layer.MAIN,
        ) {
            val selfMenu = this
            openedMenu = selfMenu
            activeMenus[uid] = selfMenu

            suspend fun reloadBody() {
                if (!Groups.player.contains(player)) return
                pSnap = loadPlayerSnapshotForUi(player)
                if (!selfMenu.isClosed) {
                    selfMenu.updateRegion("stockBody")
                }
            }

            ui {
                val refreshAct = action("stk_main_refresh") {
                    withContext(Dispatchers.IO) {
                        marketMutex.withLock { refreshMarketSnapshotLocked() }
                    }
                    reloadBody()
                    MenuV4Toast.info(player, "[cyan]已刷新最新行情与账户快照。", 1.6f)
                }
                val tabChips = StockTab.entries.map { MenuV4Chip(it.code, it.label, it.icon) }

                table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                    if (MenuNav.peek(player) != null) {
                        breadcrumbBar("股票交易市场")
                        row()
                    }
                    table(cell = { growX(); padBottom(4f) }) {
                        table(align = "left", cell = { growX() }) {
                            label("[gold]MDT DO 股票交易市场[]", align = "left", wrap = true, cell = { growX() })
                            row()
                            label("[lightgray]混合撮合 · 整数MDC四舍五入 · 保级底仓护航 · PvP模式休市", align = "left", wrap = true, cell = { growX(); padTop(2f) })
                        }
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
                    filterChipBar(
                        chips = tabChips,
                        selectedKeys = setOf(currentTab.code),
                        group = "stk_tabs",
                        onSelect = { key, _ ->
                            currentTab = StockTab.entries.firstOrNull { it.code == key } ?: StockTab.MARKET
                            page = 0
                            reloadBody()
                        },
                        cell = { growX(); padBottom(4f) },
                    )
                    row()
                    divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 2f)
                }
                row()

                region(
                    id = "stockBody",
                    align = "top",
                    cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
                ) {
                    val mSnap = cachedMarketSnapshot
                    val curStatus = currentMarketStatus()
                    val (eligible, eligibilityMsg) = checkAccountEligibility(player)
                    val idxSym = mSnap.symbols.firstOrNull { it.isIndex }
                    val marketVal = computePortfolioMarketValueMdc(pSnap.positions, mSnap)
                    val totalStockNetWorth = pSnap.stockAvailableMdc + pSnap.stockFrozenMdc + marketVal
                    val idxValStr = idxSym?.let { formatPrice(it.lastPriceMilli) } ?: "100.00"
                    val idxPctStr = idxSym?.let { formatPct(it.lastPriceMilli, it.prevCloseMilli) } ?: "0.00%"
                    val idxColor = idxSym?.let { changeColor(it.lastPriceMilli, it.prevCloseMilli) } ?: MenuV4Theme.TEXT_PRIMARY

                    // 提前在 responsiveListColumn 之外声明共享 action，避免宽/窄屏双条件分支重复注册同 ID 回调
                    val tradables = mSnap.symbols.filter { !it.isIndex }
                    val mktPageSize = 5
                    val mktMaxPage = ((tradables.size - 1).coerceAtLeast(0)) / mktPageSize
                    val mktSafePage = page.coerceIn(0, mktMaxPage)
                    val mktSlice = tradables.drop(mktSafePage * mktPageSize).take(mktPageSize)
                    val openMarketActions = mktSlice.associate { sym ->
                        sym.symbol to action("stk_open_${sym.symbol}") {
                            openStockDetailModal(player, sym.symbol, openGen) { reloadBody() }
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
                            openStockDetailModal(player, pos.symbol, openGen) { reloadBody() }
                        }
                    }
                    val posPrevAct = action("stk_pos_prev") { page = (posSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val posNextAct = action("stk_pos_next") { page = (posSafePage + 1).coerceAtMost(posMaxPage); reloadBody() }

                    val ordPageSize = 4
                    val ordMaxPage = ((pSnap.openOrders.size - 1).coerceAtLeast(0)) / ordPageSize
                    val ordSafePage = page.coerceIn(0, ordMaxPage)
                    val ordSlice = pSnap.openOrders.drop(ordSafePage * ordPageSize).take(ordPageSize)
                    val cancelOrdActions = ordSlice.associate { ord ->
                        ord.id to action("stk_ord_cancel_${ord.id}") {
                            if (curStatus == MarketStatus.HALTED_PVP || curStatus == MarketStatus.HALTED_SANDBOX) {
                                MenuV4Toast.info(player, marketStatusDeniedMessage(curStatus), 2.5f)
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
                            val res = withContext(Dispatchers.IO) {
                                marketMutex.withLock {
                                    val r = MdtStorage.cancelStockOrder(uid, ord.id)
                                    refreshMarketSnapshotLocked()
                                    r
                                }
                            }
                            MenuV4Toast.info(player, if (res.success) "[green]${res.message}" else "[red]${res.message}", 2.5f)
                            reloadBody()
                        }
                    }
                    val ordPrevAct = action("stk_ord_prev") { page = (ordSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val ordNextAct = action("stk_ord_next") { page = (ordSafePage + 1).coerceAtMost(ordMaxPage); reloadBody() }

                    val audPageSize = 5
                    val audMaxPage = ((pSnap.recentAudits.size - 1).coerceAtLeast(0)) / audPageSize
                    val audSafePage = page.coerceIn(0, audMaxPage)
                    val audSlice = pSnap.recentAudits.drop(audSafePage * audPageSize).take(audPageSize)
                    val audPrevAct = action("stk_aud_prev") { page = (audSafePage - 1).coerceAtLeast(0); reloadBody() }
                    val audNextAct = action("stk_aud_next") { page = (audSafePage + 1).coerceAtMost(audMaxPage); reloadBody() }

                    suspend fun executeTransfer(isIn: Boolean, amount: Int) {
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
                        val title = if (isIn) "确认银证转入股市" else "确认证券资金转出"
                        val lines = if (isIn) {
                            listOf(
                                "转入金额：[gold]$amount MDC[]",
                                "保级保留底仓：[cyan]${pSnap.walletFloorMdc} MDC[]（转入后主钱包至少保留该额，爆仓也不掉级）",
                                "转入后预估主钱包：[white]${pSnap.walletMdc - amount} MDC[]",
                            )
                        } else {
                            listOf(
                                "转出金额：[gold]$amount MDC[]",
                                "提示：转出回主钱包仅增加当前 MDC，不增加累计 MDC。",
                            )
                        }
                        if (!openConfirmActionModal(player, title, lines, "确认划转")) return

                        val dayKey = MdtStorage.shanghaiDateString()
                        val effLevel = with(trustLevel) { getTrustLevelCode(uid, player) }
                        val res = withContext(Dispatchers.IO) {
                            if (isIn) {
                                MdtStorage.transferStockCashIn(
                                    uid = uid,
                                    amountMdc = amount,
                                    dailyCapMdc = dailyTransferInCapMdc,
                                    dayKey = dayKey,
                                    isNativeAdmin = player.admin,
                                    effectiveLevelCode = effLevel,
                                )
                            } else {
                                MdtStorage.transferStockCashOut(uid = uid, amountMdc = amount)
                            }
                        }
                        if (res.success) {
                            val delta = res.walletAfter - res.walletBefore
                            with(trustPoint) {
                                onStockMdcSettled(
                                    uid = uid,
                                    delta = delta,
                                    newCurrentPoints = res.walletAfter,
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

                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { _ ->
                            // 顶部状态条 + 3 格 KPI
                            table(cell = { growX(); padBottom(6f) }) {
                                pillTag(
                                    text = "[white]${curStatus.label} · 第 ${mSnap.tradingDay} 交易日[]",
                                    bgColor = if (curStatus == MarketStatus.OPEN) MenuV4Theme.PILL_INFO_BG else MenuV4Theme.SURFACE_ALERT_BG,
                                    accentBarColor = curStatus.colorHex,
                                    cell = { align("left") },
                                )
                                label(
                                    "[gray]保险池:[gold]${mSnap.insurancePoolMdc}[] [gray]累计:[white]${inRoundActiveMillis / 60_000L}m[]",
                                    align = "right",
                                    wrap = true,
                                    cell = { growX(); align("right") },
                                )
                            }
                            row()
                            if (curStatus != MarketStatus.OPEN) {
                                table(background = MenuV4Theme.SURFACE_ALERT_BG, margin = 8f, cell = { growX(); padBottom(6f) }) {
                                    label(marketStatusDeniedMessage(curStatus), align = "left", wrap = true, cell = { growX() })
                                }
                                row()
                            } else if (!eligible) {
                                table(background = MenuV4Theme.SURFACE_ALERT_BG, margin = 8f, cell = { growX(); padBottom(6f) }) {
                                    label(eligibilityMsg, align = "left", wrap = true, cell = { growX() })
                                }
                                row()
                            }
                            table(cell = { growX(); padBottom(8f) }) {
                                defaults { uniformX(); growX(); pad(2f) }
                                kpiTile(
                                    caption = "MDT 综合指数",
                                    valueMarkup = "[$idxColor]$idxValStr ($idxPctStr)[]",
                                    accentColor = idxColor,
                                    icon = "up",
                                    margin = 4f,
                                )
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
                                    mktSlice.forEach { sym ->
                                        val col = changeColor(sym.lastPriceMilli, sym.prevCloseMilli)
                                        val pct = formatPct(sym.lastPriceMilli, sym.prevCloseMilli)
                                        buttonTable(
                                            style = MenuV4Theme.SURFACE_CARD,
                                            margin = 0f,
                                            action = openMarketActions[sym.symbol],
                                            cell = { growX(); minHeight(56f); padBottom(5f) },
                                        ) {
                                            image("whiteui", width = 4f, scaling = Scaling.stretch, color = col, cell = { fillY() })
                                            table(align = "left", margin = 8f, cell = { growX(); align("left") }) {
                                                table(cell = { growX() }) {
                                                    label("[gold]${sym.symbol}[] [white]${sym.name}[] [gray](${sym.sector})[]", align = "left", wrap = true, cell = { growX() })
                                                    label("[$col]${formatPrice(sym.lastPriceMilli)} MDC ($pct)[]", align = "right", cell = { align("right"); padLeft(6f) })
                                                }
                                                row()
                                                label(
                                                    "[lightgray]锚${formatPrice(sym.anchorPriceMilli)} · 买/卖 ${formatPrice(sym.makerBidMilli)}/${formatPrice(sym.makerAskMilli)} · 量${sym.dayVolume}",
                                                    align = "left",
                                                    wrap = true,
                                                    cell = { growX(); padTop(2f) },
                                                )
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
                                        emptyState("暂无持仓股份，请在「行情大盘」挑选股票买入。")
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
                                                        label("[$pnlCol]市值 $mvMdc (盈亏 ${if (pnlMdc >= 0) "+$pnlMdc" else "$pnlMdc"} MDC)[]", align = "right", cell = { align("right") })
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
                                                button(text = "[red]撤单", style = "flatBordert", action = cancelOrdActions[ord.id], cell = { width(74f); height(36f); padLeft(6f) })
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

                                StockTab.TRANSFER -> {
                                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(8f) }) {
                                        label("[gold]银证资金划转（1:1 整数 MDC · 保级底仓锁定）", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                                        row()
                                        label(
                                            "[lightgray]主钱包当前: [white]${pSnap.walletMdc} MDC[]  ·  保级留底(禁转): [cyan]${pSnap.walletFloorMdc} MDC[]  ·  今日已转入: [white]${pSnap.dailyTransferInMdc}/$dailyTransferInCapMdc MDC[]",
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
                                        table(cell = { growX(); padBottom(6f) }) {
                                            label("划转金额:", align = "left", cell = { width(84f) })
                                            field(id = "stk_xfer_amt", text = transferAmtText, hint = "输入整数MDC", maxLength = 10, cell = { growX(); height(38f); padRight(6f) })
                                        }
                                        row()
                                        table(cell = { growX(); padBottom(6f) }) {
                                            defaults { uniformX(); growX(); height(36f); pad(2f) }
                                            button(text = "[green]转入股市", style = "flatBordert", disabled = curStatus != MarketStatus.OPEN || pSnap.maxTransferInMdc <= 0L, action = xferInAct)
                                            button(text = "[cyan]转出回钱包", style = "flatBordert", disabled = pSnap.stockAvailableMdc <= 0L, action = xferOutAct)
                                        }
                                        row()
                                        table(cell = { growX() }) {
                                            defaults { uniformX(); growX(); height(34f); pad(2f) }
                                            button(text = "转入100", style = "flatBordert", disabled = curStatus != MarketStatus.OPEN || pSnap.maxTransferInMdc < 100L, action = xferIn100Act)
                                            button(text = "最大转入", style = "flatBordert", disabled = curStatus != MarketStatus.OPEN || pSnap.maxTransferInMdc <= 0L, action = xferInMaxAct)
                                            button(text = "全部转出", style = "flatBordert", disabled = pSnap.stockAvailableMdc <= 0L, action = xferOutAllAct)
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
                                            table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 6f, cell = { growX(); padBottom(4f) }) {
                                                label("[gray]$timeStr[] [gold]${aud.action}[] ${aud.symbol ?: ""} $deltaStr [lightgray](费 ${aud.feeMdc}) ${aud.detail}", align = "left", wrap = true, cell = { growX() })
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
        openedMenu?.let { activeMenus.remove(uid, it) }
    }
}

// ---- 指令注册 ----
command("stock", "打开股票交易市场或开关快讯") {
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
                    alertMutedUids.add(uid)
                    reply("[yellow]已关闭股市大单与日结聊天快讯。".with())
                }
                "on" -> {
                    alertMutedUids.remove(uid)
                    reply("[green]已开启股市大单与日结聊天快讯。".with())
                }
                else -> {
                    val nowMuted = if (alertMutedUids.contains(uid)) {
                        alertMutedUids.remove(uid)
                        false
                    } else {
                        alertMutedUids.add(uid)
                        true
                    }
                    reply((if (nowMuted) "[yellow]已关闭股市快讯" else "[green]已开启股市快讯").with())
                }
            }
            return@body
        }
        launch(Dispatchers.game) { openStockMarketMenu(p) }
    }
}

command("stockadmin", "管理指令：查看股市状态或推进交易日") {
    aliases = listOf("股市管理", "股票管理")
    usage = "<status|nextday>"
    requirePermission("wayzer.admin.stockMarket")
    body {
        val sub = arg.getOrNull(0)?.lowercase() ?: "status"
        when (sub) {
            "status" -> {
                val snap = cachedMarketSnapshot
                val st = currentMarketStatus()
                val idx = snap.symbols.firstOrNull { it.isIndex }
                reply(
                    "[cyan]股市状态=[white]${st.code} [cyan]交易日=[white]${snap.tradingDay} [cyan]累计=[white]${inRoundActiveMillis / 60_000L}m [cyan]MDTIDX=[white]${idx?.let { formatPrice(it.lastPriceMilli) } ?: "--"} [cyan]保险池=[white]${snap.insurancePoolMdc} MDC [cyan]销毁=[white]${snap.burnedFeeMdc} MDC".with()
                )
            }
            "nextday" -> {
                launch(Dispatchers.game) {
                    flushAndTryRolloverTradingDay(forceAdvance = true, reason = "管理员手动日结")
                    reply("[green]已手动推进股票交易日。".with())
                }
            }
            else -> reply("[red]用法：/stockadmin <status|nextday>".with())
        }
    }
}
PermissionApi.registerDefault("wayzer.admin.stockMarket", group = "@admin")

// ---- 记分板单行插件扩展（scoreboard.ext.stock） ----
registerVar("scoreboard.ext.stock", "股票市场大盘状态显示", DynamicVar {
    if (!stockEnabled()) return@DynamicVar null
    val status = currentMarketStatus()
    if (status == MarketStatus.HALTED_PVP) {
        return@DynamicVar "{cK}股市行情: [red]PvP休市停盘[]".with()
    }
    if (status == MarketStatus.HALTED_SANDBOX) {
        return@DynamicVar "{cK}股市行情: [yellow]沙盒休市[]".with()
    }
    val idx = cachedMarketSnapshot.symbols.firstOrNull { it.isIndex } ?: return@DynamicVar null
    val col = changeColor(idx.lastPriceMilli, idx.prevCloseMilli)
    val pct = formatPct(idx.lastPriceMilli, idx.prevCloseMilli)
    "{cK}MDT指数: {cV}${formatPrice(idx.lastPriceMilli)} [$col]$pct[]".with()
})

// ---- SA 自定义事件与对局生命周期采集 ----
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
    if (!newEnabled) {
        closeAllStockMenus()
    } else {
        launch(Dispatchers.IO) {
            marketMutex.withLock { refreshMarketSnapshotLocked() }
        }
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
}

onEnable {
    launch(Dispatchers.IO) {
        marketMutex.withLock {
            cachedMarketSnapshot = MdtStorage.ensureStockMarketInitialized(
                seeds = DEFAULT_STOCK_SEEDS,
                limitBps = dailyLimitBps,
                baseSpreadBps = makerBaseSpreadBps,
            )
        }
    }
    loop(Dispatchers.game) {
        delay(10_000L)
        if (!state.gameOver && currentMarketStatus() == MarketStatus.OPEN && Groups.player.size() > 0) {
            inRoundActiveMillis += 10_000L
            fundActivePlayerTicks.addAndGet(Groups.player.size().toLong())
            val autoMs = autoRolloverRoundMinutes.coerceAtLeast(30) * 60_000L
            if (inRoundActiveMillis >= autoMs) {
                flushAndTryRolloverTradingDay(forceAdvance = true, reason = "长局自动切日")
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
