@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/user/seniorityLevel", "资历等级")
@file:Depends("wayzer/user/trustPoint", "MDC经济")
@file:Depends("wayzer/user/riskAgreement", "扩展玩法18+授权协议")
@file:Depends("coreMindustry/menu", "签到 MenuV4 界面")

package wayzer.user

import arc.util.Scaling
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.with
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.broadcast
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureChangedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.isDatabaseFeatureEnabled
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

name = "每日/每周签到系统"

private val trustLevel = contextScript<TrustLevel>()
private val seniorityLevel = contextScript<SeniorityLevel>()
private val trustPoint = contextScript<TrustPoint>()
private val riskAgreement = contextScript<RiskAgreement>()
private val broadcastHighVolatilityResult by config.key(
    true,
    "高波动/久留美签到是否全服广播开奖过程与结果（默认开启；关闭后仅向本人提示）"
)

private val SIGN_IN_DRAMATIC_DELAY_MS = 3_000L
private val KURUMI_COLOR = "#ff7eb6"
private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
private val qqDigitsRegex = Regex("\\d{5,12}")

private enum class SignInMode(
    val code: String,
    val plainTitle: String,
    val richName: String,
    val rangeTag: String,
    val minBalanceFactor: Int,
    val requiredSeniority: Int,
    val dramaticPause: Boolean,
    val broadcastResult: Boolean,
    val accentColor: String,
    val icon: String,
) {
    SAFE(
        code = "safe",
        plainTitle = "稳妥签到",
        richName = "[green]稳妥签到[]",
        rangeTag = "固定 ×1",
        minBalanceFactor = 0,
        requiredSeniority = 0,
        dramaticPause = false,
        broadcastResult = false,
        accentColor = MenuV4Theme.SUCCESS,
        icon = "ok",
    ),
    GAMBLE(
        code = "gamble",
        plainTitle = "运气波动",
        richName = "[gold]运气波动[]",
        rangeTag = "-2.5x ~ +2.5x",
        minBalanceFactor = 1,
        requiredSeniority = 0,
        dramaticPause = true,
        broadcastResult = true,
        accentColor = MenuV4Theme.WARNING,
        icon = "refresh",
    ),
    KURUMI(
        code = "kurumi",
        plainTitle = "久留美",
        richName = "[pink]久留美[]",
        rangeTag = "-100x ~ +80x",
        minBalanceFactor = 25,
        requiredSeniority = 2,
        dramaticPause = true,
        broadcastResult = true,
        accentColor = "#ff7eb6",
        icon = "star",
    );

    companion object {
        fun fromCode(code: String): SignInMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SAFE
    }
}

private data class PendingSignInState(
    val uid: String,
    val mode: SignInMode,
    val startedAtMs: Long,
)

private data class ActiveSignInSession(
    val menu: MenuV4,
    val refresh: suspend () -> Unit,
)

private data class SignInPageView(
    val todayDate: String,
    val weekKey: String,
    val isAuthedAccount: Boolean,
    val uid: String,
    val trustCode: String,
    val trustDisplay: String,
    val seniority: Int,
    val baseDailyMdc: Int,
    val weeklySalaryMdc: Int?,
    val snapshot: MdtStorage.SignInStatusSnapshot,
)

private val pendingSignIns = ConcurrentHashMap<String, PendingSignInState>()
private val activeSignInSessions = ConcurrentHashMap<String, ActiveSignInSession>()

private fun signInEnabled(): Boolean = isDatabaseFeatureEnabled(DatabaseFeature.SignIn)

private fun signInDisabledMessage(): String =
    "[yellow]每日/每周签到功能已被管理员关闭，请联系管理员。"

private fun todayDateStr(): String = LocalDate.now().toString()

private fun currentWeekKeyStr(): String =
    LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString()

private fun escapeMarkup(text: String): String = text.replace("[", "[[")

private fun dailyBaseMdcForTrustLevel(levelCode: String): Int = when (levelCode) {
    "1" -> 5
    "2" -> 10
    "3" -> 15
    "3+" -> 30
    "3++" -> 300
    "4-", "4" -> 1
    else -> 0
}

private fun weeklySalaryMdcForTrustLevel(levelCode: String): Int? = when (levelCode) {
    "3++" -> 750
    "4-", "4" -> 2
    else -> null
}

private fun rollMultiplierTenths(mode: SignInMode): Int = when (mode) {
    SignInMode.SAFE -> 10
    SignInMode.GAMBLE -> Random.nextInt(-25, 26)
    SignInMode.KURUMI -> Random.nextInt(-100, 81) * 10
}

private fun computeRoundedMdc(baseMdc: Int, multiplierTenths: Int): Int {
    val prod = baseMdc.toLong() * multiplierTenths.toLong()
    if (prod == 0L) return 0
    val sign = if (prod < 0L) -1 else 1
    val rounded = ((abs(prod) + 5L) / 10L).toInt()
    return sign * rounded
}

private fun formatMultiplier(modeCode: String, multiplierTenths: Int): String = when (modeCode) {
    "safe" -> "×1"
    "kurumi" -> {
        val whole = multiplierTenths / 10
        val sign = if (whole > 0) "+" else ""
        "${sign}${whole}x"
    }
    else -> {
        val sign = if (multiplierTenths > 0) "+" else if (multiplierTenths < 0) "-" else ""
        val absVal = abs(multiplierTenths)
        "$sign${absVal / 10}.${absVal % 10}x"
    }
}

private fun formatMdcResultText(
    theoreticalDelta: Int,
    actualDelta: Int,
    wasClamped: Boolean,
    includeClampedNote: Boolean = true,
): String = when {
    theoreticalDelta == 0 -> "[yellow]0 MDC[]"
    actualDelta > 0 -> "[green]+$actualDelta MDC[]"
    wasClamped && includeClampedNote -> "[red]$actualDelta MDC [gray](理论 $theoreticalDelta，已清零)[]"
    else -> "[red]$actualDelta MDC[]"
}

private fun formatClockTime(instant: Instant): String = timeFormatter.format(instant)

private val zeroMdcQuotes = listOf(
    "利润去哪里了……？！不赚不亏也算保住本金了！",
    "横盘震荡一整天，完美躲过暴跌也完美错过暴涨。",
    "奇迹般的零波动！市场先生今天对你毫无兴趣。",
)

private val highJackpotQuotes = listOf(
    "欧气爆棚！今天这波手气直接拉满！",
    "今日幸运儿驾到，虚拟积分开心落袋！",
    "状态在线！偶尔走一次好运真是神清气爽！",
    "运气站在你这边，纯属娱乐图一乐！",
)

private val mildProfitQuotes = listOf(
    "稳稳落袋为安，见好就收开心玩游戏！",
    "今天手气不错，小赚一笔刚刚好！",
    "小有收获也是乐子，继续安心打图吧~",
)

private val mildLossQuotes = listOf(
    "小小波动不必在意，虚拟积分图一乐，明天再试试！",
    "轻微回调而已，开心玩游戏最重要~",
    "今日运气稍逊一筹，下次再来碰碰运气！",
)

private val severeCrashQuotes = listOf(
    "大起大落太刺激，虚拟积分图一乐，切勿当真！",
    "今日遭遇大幅波动，体验了一把过山车！",
    "娱乐数值偶尔归零也不心疼，稳妥签到随时欢迎你~",
    "高波动模式起伏较大，建议量力而行、开心第一！",
)

private fun pickResultQuote(mode: SignInMode, multiplierTenths: Int, theoreticalDelta: Int, wasClamped: Boolean): Pair<String, String> {
    if (theoreticalDelta == 0) {
        return "[yellow]【零波动奇迹】" to zeroMdcQuotes.random()
    }
    val isHighJackpot = when (mode) {
        SignInMode.GAMBLE -> multiplierTenths >= 20
        SignInMode.KURUMI -> multiplierTenths >= 500
        SignInMode.SAFE -> false
    }
    val isSevereCrash = wasClamped || when (mode) {
        SignInMode.GAMBLE -> multiplierTenths <= -16
        SignInMode.KURUMI -> multiplierTenths <= -400
        SignInMode.SAFE -> false
    }
    return when {
        isHighJackpot -> {
            val tag = if (mode == SignInMode.KURUMI) "[pink]【欧皇时刻 · 久留美大捷】" else "[gold]【欧皇时刻！】"
            tag to highJackpotQuotes.random()
        }
        theoreticalDelta > 0 -> "[green]【好运落袋】" to mildProfitQuotes.random()
        isSevereCrash -> "[red]【大幅波动提醒】" to severeCrashQuotes.random()
        else -> "[scarlet]【小幅回调】" to mildLossQuotes.random()
    }
}

private suspend fun loadSignInPageView(player: Player): SignInPageView {
    val data = PlayerData[player]
    val uid = data.id
    val isAuthedAccount = data.authed && with(trustPoint) { isMdcAccountUid(uid) }
    val today = todayDateStr()
    val week = currentWeekKeyStr()
    return withContext(Dispatchers.IO) {
        val trustCode = if (isAuthedAccount) with(trustLevel) { getTrustLevelCode(uid, player) } else "0"
        val trustDisplay = if (isAuthedAccount) with(trustLevel) { getTrustLevelDisplayCode(uid, player) } else "0"
        val seniority = if (isAuthedAccount) with(seniorityLevel) { getSeniorityLevel(uid, player) } else 0
        val baseMdc = if (isAuthedAccount) dailyBaseMdcForTrustLevel(trustCode) else 0
        val previewTrustCode = if (isAuthedAccount) trustCode else if (player.admin) "4" else "0"
        val weeklyMdc = weeklySalaryMdcForTrustLevel(previewTrustCode)
        val snapshot = MdtStorage.getSignInStatusSnapshot(
            uid = if (isAuthedAccount) uid else "",
            signDate = today,
            weekKey = week,
        )
        SignInPageView(
            todayDate = today,
            weekKey = week,
            isAuthedAccount = isAuthedAccount,
            uid = uid,
            trustCode = trustCode,
            trustDisplay = trustDisplay,
            seniority = seniority,
            baseDailyMdc = baseMdc,
            weeklySalaryMdc = weeklyMdc,
            snapshot = snapshot,
        )
    }
}

private fun validateDailyEligibility(
    view: SignInPageView,
    mode: SignInMode,
): String? {
    if (!signInEnabled()) return signInDisabledMessage()
    if (!view.isAuthedAccount) {
        return "[yellow]未登录游客无法参与签到，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。"
    }
    if (view.baseDailyMdc <= 0) {
        return "[yellow]当前信任等级（${view.trustDisplay}）暂不可进行每日签到。"
    }
    if (view.snapshot.todayRecord != null) {
        return "[yellow]你今天已经完成过每日签到了，请明天 00:00 后再来。"
    }
    if (pendingSignIns.containsKey(view.uid)) {
        return "[yellow]你当前有一笔签到正在开奖中，请稍候片刻。"
    }
    if (mode.requiredSeniority > 0 && view.seniority < mode.requiredSeniority) {
        return "[yellow]${mode.richName}[yellow] 需要资历 [gold]${mode.requiredSeniority} 级[yellow] 解锁（当前资历 ${view.seniority} 级）。"
    }
    val minBalance = mode.minBalanceFactor * view.baseDailyMdc
    if (minBalance > 0 && view.snapshot.points.current < minBalance) {
        return "[yellow]参与 ${mode.richName}[yellow] 需要持有至少 [gold]$minBalance MDC[yellow]（当前 ${view.snapshot.points.current} MDC）。"
    }
    return null
}

private suspend fun settleDailySignInNow(
    player: Player?,
    uid: String,
    playerName: String,
    mode: SignInMode,
    trustCode: String,
    baseMdc: Int,
    today: String,
): MdtStorage.SignInDailyAttemptResult {
    val multTenths = rollMultiplierTenths(mode)
    val theoreticalDelta = computeRoundedMdc(baseMdc, multTenths)
    val minBalance = mode.minBalanceFactor * baseMdc
    val res = withContext(Dispatchers.IO) {
        MdtStorage.performDailySignIn(
            signDate = today,
            uid = uid,
            playerName = playerName,
            mode = mode.code,
            trustLevelCode = trustCode,
            baseMdc = baseMdc,
            multiplierTenths = multTenths,
            theoreticalDelta = theoreticalDelta,
            minBalanceRequired = minBalance,
        )
    }
    val rec = res.record
    if (res.status == "ok" && rec != null) {
        with(trustPoint) {
            onSignInMdcSettled(
                uid = uid,
                delta = rec.actualDelta,
                countTowardTotal = rec.actualDelta > 0,
                newCurrentPoints = res.balanceAfter,
                desc = "SignIn:${mode.code}",
            )
        }
        if (rec.theoreticalDelta == 0) {
            player?.takeIf { Groups.player.contains(it) }?.sendMessage("[yellow]呀，你运气真好，抽到了0MDC!")
        }
    }
    return res
}

private fun broadcastStage1(player: Player, playerName: String, mode: SignInMode) {
    val safeName = escapeMarkup(playerName)
    val msg = when (mode) {
        SignInMode.GAMBLE ->
            "[gold]★ [white]$safeName [yellow]发起了 [gold]运气波动签到[yellow]（-2.5x ~ +2.5x），3 秒后揭晓今日倍率……"
        SignInMode.KURUMI ->
            "[pink]★ [white]$safeName [pink]开启了 [pink]久留美[gray]（-100x ~ +80x）[pink]高波动娱乐签到，3 秒后揭晓倍率……"
        SignInMode.SAFE -> return
    }
    if (broadcastHighVolatilityResult) {
        broadcast("{msg}".with("msg" to msg))
    } else if (Groups.player.contains(player)) {
        player.sendMessage(msg)
    }
}

private fun broadcastStage2(player: Player, playerName: String, mode: SignInMode, rec: MdtStorage.SignInDailyRecord) {
    val safeName = escapeMarkup(playerName)
    val multStr = formatMultiplier(mode.code, rec.multiplierTenths)
    val multColor = when {
        rec.theoreticalDelta > 0 -> "[green]"
        rec.theoreticalDelta < 0 -> "[red]"
        else -> "[yellow]"
    }
    val (tag, quote) = pickResultQuote(mode, rec.multiplierTenths, rec.theoreticalDelta, rec.wasClamped)
    val mdcText = if (rec.theoreticalDelta == 0) {
        "[yellow]0 MDC[white]（呀，你运气真好，抽到了0MDC!）"
    } else {
        formatMdcResultText(rec.theoreticalDelta, rec.actualDelta, rec.wasClamped)
    }
    val msg = """
        |$tag [white]$safeName [gray]在 ${mode.richName}[gray] 中抽到了 $multColor$multStr [gray]倍率，结算：$mdcText
        |[lightgray]「$quote」
    """.trimMargin()
    if (broadcastHighVolatilityResult) {
        broadcast("{msg}".with("msg" to msg))
    } else if (Groups.player.contains(player)) {
        player.sendMessage(msg)
    }
}

private suspend fun startDailySignInFlow(
    player: Player,
    mode: SignInMode,
    menu: MenuV4?,
    onSettledRefresh: (suspend () -> Unit)?,
): Pair<Boolean, String> {
    val view = loadSignInPageView(player)
    validateDailyEligibility(view, mode)?.let { err ->
        return false to err
    }
    if (mode != SignInMode.SAFE) {
        val agreed = with(riskAgreement) {
            ensureRiskAgreementAccepted(player, "每日签到 · ${mode.plainTitle}")
        }
        if (!agreed) {
            return false to "[yellow]未确认 18+ 扩展玩法协议，已取消 ${mode.richName}[yellow]；你仍可使用 [green]稳妥签到[]。"
        }
    }

    val uid = view.uid
    val playerName = player.plainName().ifBlank { uid }

    if (!mode.dramaticPause) {
        val pendingMarker = PendingSignInState(uid, mode, System.currentTimeMillis())
        if (pendingSignIns.putIfAbsent(uid, pendingMarker) != null) {
            return false to "[yellow]你当前有一笔签到正在处理中，请稍候。"
        }
        try {
            val res = settleDailySignInNow(
                player = player,
                uid = uid,
                playerName = playerName,
                mode = mode,
                trustCode = view.trustCode,
                baseMdc = view.baseDailyMdc,
                today = view.todayDate,
            )
            return when (res.status) {
                "ok" -> {
                    val rec = res.record!!
                    onSettledRefresh?.invoke()
                    true to "[green]稳妥签到完成！倍率 ×1，获得 [gold]+${rec.actualDelta} MDC[green]。"
                }
                "already_signed" -> {
                    onSettledRefresh?.invoke()
                    false to "[yellow]你今天已经完成过每日签到了。"
                }
                else -> false to "[red]签到失败，请稍后重试。"
            }
        } finally {
            pendingSignIns.remove(uid, pendingMarker)
        }
    }

    val pendingState = PendingSignInState(uid, mode, System.currentTimeMillis())
    if (pendingSignIns.putIfAbsent(uid, pendingState) != null) {
        return false to "[yellow]你当前有一笔签到正在开奖中，请稍候片刻。"
    }

    broadcastStage1(player, playerName, mode)
    onSettledRefresh?.invoke()

    launch(Dispatchers.game) {
        try {
            delay(SIGN_IN_DRAMATIC_DELAY_MS)
            if (!signInEnabled()) {
                broadcast("[gray]${escapeMarkup(playerName)} 的签到因管理员关闭签到功能已取消。".with())
                return@launch
            }
            val res = settleDailySignInNow(
                player = player,
                uid = uid,
                playerName = playerName,
                mode = mode,
                trustCode = view.trustCode,
                baseMdc = view.baseDailyMdc,
                today = view.todayDate,
            )
            when (res.status) {
                "ok" -> {
                    val rec = res.record!!
                    broadcastStage2(player, playerName, mode, rec)
                    if (Groups.player.contains(player)) {
                        val toastMsg = if (rec.theoreticalDelta == 0) {
                            "[yellow]呀，你运气真好，抽到了0MDC!"
                        } else {
                            val multStr = formatMultiplier(mode.code, rec.multiplierTenths)
                            val deltaStr = formatMdcResultText(rec.theoreticalDelta, rec.actualDelta, rec.wasClamped, includeClampedNote = false)
                            "${mode.richName}[white] 倍率 [cyan]$multStr[white] · $deltaStr"
                        }
                        val activeMenu = activeSignInSessions[uid]?.menu ?: menu
                        if (activeMenu != null && !activeMenu.isClosed) {
                            MenuV4Toast.info(player, "[cyan]签到结果：$toastMsg", 3f)
                        } else {
                            player.sendMessage("[cyan]签到结果：$toastMsg")
                        }
                    }
                }
                "insufficient_balance" -> {
                    val minNeed = mode.minBalanceFactor * view.baseDailyMdc
                    broadcast("[gray]${escapeMarkup(playerName)} 在开奖前 MDC 余额变动，已不足门槛（需 $minNeed MDC），本次签到已取消。".with())
                    if (Groups.player.contains(player)) {
                        player.sendMessage("[red]余额在开奖前已低于门槛（需 $minNeed MDC），本次签到已取消。")
                    }
                }
                "stock_vault_blocked" -> {
                    val fullNeed = 100 * view.baseDailyMdc
                    if (Groups.player.contains(player)) {
                        player.sendMessage("[red]检测到你在社区模拟盘持有资金或持仓，且主钱包余额不足久留美最大可能扣额（需 $fullNeed MDC）。请先将模拟盘资金转回主钱包，或改选稳妥/波动签到。")
                    }
                }
                "already_signed" -> {
                    if (Groups.player.contains(player)) {
                        player.sendMessage("[yellow]你今天已经完成过每日签到了。")
                    }
                }
            }
        } finally {
            pendingSignIns.remove(uid, pendingState)
            if (Groups.player.contains(player)) {
                val active = activeSignInSessions[uid]
                if (active != null && !active.menu.isClosed) {
                    active.refresh()
                } else if (menu != null && !menu.isClosed) {
                    onSettledRefresh?.invoke()
                }
            }
        }
    }
    return true to ""
}

private suspend fun claimWeeklySalaryFlow(player: Player): Pair<Boolean, String> {
    if (!signInEnabled()) return false to signInDisabledMessage()
    val view = loadSignInPageView(player)
    if (!view.isAuthedAccount) {
        return false to "[yellow]未登录游客无法领取每周工资，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。"
    }
    val weeklyAmount = view.weeklySalaryMdc
        ?: return false to "[yellow]仅 [gold]3++[yellow] 协管与 [gold]4[yellow] 级管理员可领取每周固定工资签到。"
    if (view.snapshot.weeklyRecord != null) {
        return false to "[yellow]你本周（${view.weekKey} 起）已经领取过每周工资了，下周一 00:00 后刷新。"
    }
    val res = withContext(Dispatchers.IO) {
        MdtStorage.claimWeeklySalary(
            weekKey = view.weekKey,
            uid = view.uid,
            playerName = player.plainName().ifBlank { view.uid },
            trustLevelCode = view.trustCode,
            amount = weeklyAmount,
        )
    }
    return when (res.status) {
        "ok" -> {
            with(trustPoint) {
                onSignInMdcSettled(
                    uid = view.uid,
                    delta = weeklyAmount,
                    countTowardTotal = true,
                    newCurrentPoints = res.balanceAfter,
                    desc = "SignIn:weekly",
                )
            }
            true to "[green]本周工资签到成功！固定到账 [gold]+$weeklyAmount MDC[green]。"
        }
        "already_claimed" -> false to "[yellow]你本周已经领取过每周工资了，下周一 00:00 后刷新。"
        else -> false to "[red]每周工资领取失败，请稍后重试。"
    }
}

private fun UiContainerScope.renderSignInModeCard(
    mode: SignInMode,
    subtitle: String,
    badgeText: String,
    badgeColor: String,
    badgeBg: String,
    disabled: Boolean,
    action: coreMindustry.lib.MenuV4Action,
) {
    val barColor = if (disabled) MenuV4Theme.DIVIDER_SUBTLE else mode.accentColor
    val titleColor = if (disabled) MenuV4Theme.TEXT_MUTED else MenuV4Theme.TEXT_PRIMARY
    val subColor = if (disabled) MenuV4Theme.TEXT_MUTED else MenuV4Theme.TEXT_SECONDARY
    buttonTable(
        style = MenuV4Theme.SURFACE_CARD,
        margin = 0f,
        disabled = disabled,
        id = "signin_mode_${mode.code}",
        action = action,
        cell = { growX(); minHeight(60f); padBottom(5f) },
    ) {
        image(
            region = "whiteui",
            width = 4f,
            scaling = Scaling.stretch,
            color = barColor,
            cell = { fillY() },
        )
        stack(cell = { size(34f); padLeft(9f); padRight(9f); align("center") }) {
            image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
            image(
                region = MenuV4Theme.preferSmallIcon(mode.icon),
                size = 18f,
                placeholder = mode.icon,
                scaling = Scaling.fit,
                color = if (disabled) MenuV4Theme.TEXT_MUTED else mode.accentColor,
                cell = { align("center") },
            )
        }
        table(align = "left", cell = { growX(); padTop(6f); padBottom(6f); padRight(8f); align("left") }) {
            table(cell = { growX() }) {
                val titleText = if (disabled) {
                    MenuV4Theme.tint(titleColor, "${mode.plainTitle}  (${mode.rangeTag})")
                } else {
                    "${mode.richName}  [lightgray](${mode.rangeTag})[]"
                }
                label(text = titleText, align = "left", wrap = true, cell = { growX() })
                pillTag(
                    text = if (disabled) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, MenuV4Theme.stripColorMarkup(badgeText)) else MenuV4Theme.tint(badgeColor, badgeText),
                    bgColor = if (disabled) MenuV4Theme.PILL_MUTED_BG else badgeBg,
                    padH = 6f,
                    padV = 2f,
                    cell = { align("right"); padLeft(6f) },
                )
            }
            row()
            label(
                text = MenuV4Theme.tint(subColor, subtitle),
                align = "left",
                wrap = true,
                cell = { growX(); padTop(3f) },
            )
        }
    }
}

private fun UiContainerScope.renderSignInWeeklyCard(
    weeklyAmount: Int,
    weekKey: String,
    claimed: MdtStorage.SignInWeeklyRecord?,
    isAuthedAccount: Boolean,
    isPending: Boolean,
    action: coreMindustry.lib.MenuV4Action,
) {
    val disabled = claimed != null || !isAuthedAccount || isPending
    val accent = if (disabled) MenuV4Theme.DIVIDER_SUBTLE else MenuV4Theme.ACCENT
    val titleText = when {
        claimed != null -> "[#7e8796]每周工资已领取 (+${claimed.amount} MDC)[]"
        !isAuthedAccount -> "[#7e8796]每周固定工资 (+$weeklyAmount MDC)[]"
        else -> "[#ffd37f]每周固定工资签到[]  [green]+$weeklyAmount MDC[]"
    }
    val subText = when {
        claimed != null -> "本周（$weekKey 起）已完成正常工资签到 · 下周一 00:00 刷新"
        !isAuthedAccount -> "需登录正式账号后方可领取每周固定工资"
        else -> "仅限正常签到（固定 ×1，不触发随机倍率与广播），点击立即领取 +$weeklyAmount MDC"
    }
    buttonTable(
        style = MenuV4Theme.SURFACE_CARD,
        margin = 0f,
        disabled = disabled,
        id = "signin_weekly_claim",
        action = action,
        cell = { growX(); minHeight(56f); padBottom(4f) },
    ) {
        image("whiteui", width = 4f, scaling = Scaling.stretch, color = accent, cell = { fillY() })
        stack(cell = { size(34f); padLeft(9f); padRight(9f); align("center") }) {
            image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
            image(
                region = MenuV4Theme.itemSprite("surge-alloy"),
                size = 22f,
                placeholder = "box",
                scaling = Scaling.fit,
                color = if (disabled) MenuV4Theme.TEXT_MUTED else null,
                cell = { align("center") },
            )
        }
        table(align = "left", cell = { growX(); padTop(6f); padBottom(6f); padRight(8f); align("left") }) {
            label(text = titleText, align = "left", wrap = true, cell = { growX() })
            row()
            label(
                text = MenuV4Theme.tint(if (disabled) MenuV4Theme.TEXT_MUTED else MenuV4Theme.TEXT_SECONDARY, subText),
                align = "left",
                wrap = true,
                cell = { growX(); padTop(2f) },
            )
        }
    }
}

private suspend fun openSignInMenu(player: Player) {
    if (!signInEnabled()) {
        player.sendMessage(signInDisabledMessage())
        return
    }
    var view = loadSignInPageView(player)
    var sessionRef: ActiveSignInSession? = null

    try {
        MenuV4.open(
            player = player,
            title = "每日签到中心",
            fillScreen = true,
            timeout = 180.seconds,
        ) {
            val selfMenu = this

            suspend fun reloadAndRefreshBody() {
                if (!Groups.player.contains(player)) return
                view = loadSignInPageView(player)
                if (!selfMenu.isClosed) {
                    selfMenu.updateRegion("signInBody")
                }
            }

            if (view.isAuthedAccount) {
                val session = ActiveSignInSession(selfMenu, ::reloadAndRefreshBody)
                sessionRef = session
                activeSignInSessions[view.uid] = session
            }

            ui {
                val rankAct = action("signin_open_rank") {
                    MenuNav.push(player, "返回签到") {
                        launch(Dispatchers.game) { openSignInMenu(player) }
                    }
                    sessionRef?.let { activeSignInSessions.remove(view.uid, it) }
                    selfMenu.close()
                    launch(Dispatchers.game) { openSignInLeaderboardMenu(player) }
                }
            val refreshAct = action("signin_refresh") {
                reloadAndRefreshBody()
                MenuV4Toast.info(player, "[cyan]已刷新签到状态与今日人数统计。", 1.8f)
            }
            val safeAct = action("signin_click_safe") {
                val (ok, msg) = startDailySignInFlow(player, SignInMode.SAFE, selfMenu) { reloadAndRefreshBody() }
                if (msg.isNotBlank()) MenuV4Toast.info(player, msg, if (ok) 2.5f else 3f)
            }
            val gambleAct = action("signin_click_gamble") {
                val (ok, msg) = startDailySignInFlow(player, SignInMode.GAMBLE, selfMenu) { reloadAndRefreshBody() }
                if (msg.isNotBlank()) MenuV4Toast.info(player, msg, if (ok) 2.5f else 3f)
            }
            val kurumiAct = action("signin_click_kurumi") {
                val (ok, msg) = startDailySignInFlow(player, SignInMode.KURUMI, selfMenu) { reloadAndRefreshBody() }
                if (msg.isNotBlank()) MenuV4Toast.info(player, msg, if (ok) 2.5f else 3f)
            }
            val weeklyAct = action("signin_click_weekly") {
                val (_, msg) = claimWeeklySalaryFlow(player)
                reloadAndRefreshBody()
                if (msg.isNotBlank()) MenuV4Toast.info(player, msg, 3f)
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("每日签到中心")
                    row()
                }
                table(cell = { growX(); padBottom(4f) }) {
                    table(align = "left", cell = { growX() }) {
                        label("[gold]每日签到中心[]", align = "left", wrap = true, cell = { growX() })
                        row()
                        label(
                            "[lightgray]每日 00:00 刷新 · 运气波动与 [pink]久留美[] 需首次确认 18+ 扩展协议",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                    table(align = "right", cell = { padLeft(8f) }) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "今日排行榜"),
                            icon = "list",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = rankAct,
                            cell = { height(36f); padRight(6f) },
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "刷新"),
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = refreshAct,
                            cell = { height(36f) },
                        )
                    }
                }
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 2f)
            }
            row()

            region(
                id = "signInBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
            ) {
                val cur = view
                val stats = cur.snapshot.todayStats
                val pending = if (cur.isAuthedAccount) pendingSignIns[cur.uid] else null
                val todayRec = cur.snapshot.todayRecord
                val tierColor = MenuV4Theme.trustTierColor(cur.trustCode)
                val currentMdc = cur.snapshot.points.current

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { _ ->
                        // 1. 个人核心指标栏
                        table(cell = { growX(); padBottom(6f) }) {
                            defaults { uniformX(); growX(); pad(2f) }
                            kpiTile(
                                caption = "信任 / 资历",
                                valueMarkup = if (cur.isAuthedAccount) {
                                    "[$tierColor]${cur.trustDisplay}级[] [gray]/ [#5ce1e6]资历${cur.seniority}级[]"
                                } else {
                                    "[#8c96a6]未登录游客[]"
                                },
                                accentColor = tierColor,
                                icon = "players",
                                iconColor = tierColor,
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "当前 MDC",
                                valueMarkup = if (cur.isAuthedAccount) "[gold]$currentMdc MDC[]" else "[#8c96a6]--[]",
                                accentColor = MenuV4Theme.ACCENT,
                                icon = MenuV4Theme.itemSprite("surge-alloy"),
                                iconPlaceholder = "star",
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "今日基础收益",
                                valueMarkup = if (cur.baseDailyMdc > 0) "[green]${cur.baseDailyMdc} MDC[]" else "[#8c96a6]需登录[]",
                                accentColor = MenuV4Theme.SUCCESS,
                                icon = "ok",
                                iconColor = MenuV4Theme.SUCCESS,
                                margin = 4f,
                            )
                        }
                        row()

                        // 2. 今日签到人数统计卡（主页不展示玩家名）
                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX(); padBottom(8f) }) {
                            image("whiteui", width = 4f, scaling = Scaling.stretch, color = MenuV4Theme.INFO, cell = { fillY() })
                            table(align = "left", margin = 8f, cell = { growX(); align("left") }) {
                                table(cell = { growX(); padBottom(5f) }) {
                                    label("[cyan]今日全服签到人数统计 [gray](${cur.todayDate})", align = "left", wrap = true, cell = { growX() })
                                    pillTag(
                                        text = "[white]总计 ${stats.totalCount} 人[]",
                                        bgColor = MenuV4Theme.PILL_INFO_BG,
                                        accentBarColor = MenuV4Theme.INFO,
                                        cell = { align("right"); padLeft(6f) },
                                    )
                                }
                                row()
                                table(cell = { growX() }) {
                                    defaults { uniformX(); growX(); pad(2f) }
                                    kpiTile(
                                        caption = "今日签到玩家",
                                        valueMarkup = "[white]${stats.totalCount} 人[]",
                                        accentColor = MenuV4Theme.INFO,
                                        margin = 3f,
                                    )
                                    kpiTile(
                                        caption = "稳妥签到",
                                        valueMarkup = "[green]${stats.safeCount} 人[]",
                                        accentColor = MenuV4Theme.SUCCESS,
                                        margin = 3f,
                                    )
                                    kpiTile(
                                        caption = "运气波动",
                                        valueMarkup = "[gold]${stats.gambleCount} 人[]",
                                        accentColor = MenuV4Theme.WARNING,
                                        margin = 3f,
                                    )
                                    kpiTile(
                                        caption = "[pink]久留美[]",
                                        valueMarkup = "[pink]${stats.kurumiCount} 人[]",
                                        accentColor = KURUMI_COLOR,
                                        margin = 3f,
                                    )
                                }
                            }
                        }
                        row()

                        // 3. 当前状态提示横幅（游客 / 开奖中 / 今日已签）
                        if (!cur.isAuthedAccount) {
                            table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX(); padBottom(8f) }) {
                                image("whiteui", width = 4f, scaling = Scaling.stretch, color = MenuV4Theme.WARNING, cell = { fillY() })
                                label(
                                    "[yellow]未登录游客无法持有或领取 MDC；请先使用 [gold]/login[] 登录或 [gold]/register[] 注册后再参与签到。",
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); pad(8f) },
                                )
                            }
                            row()
                        } else if (pending != null) {
                            table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX(); padBottom(8f) }) {
                                image("whiteui", width = 4f, scaling = Scaling.stretch, color = pending.mode.accentColor, cell = { fillY() })
                                table(align = "left", margin = 8f, cell = { growX() }) {
                                    label(
                                        "[gold]★ 正在开启 ${pending.mode.richName}[gold]……",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                    row()
                                    label(
                                        "[lightgray]3 秒后揭晓随机倍率并全服广播，请勿重复点击！",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padTop(2f) },
                                    )
                                }
                            }
                            row()
                        } else if (todayRec != null) {
                            val mode = SignInMode.fromCode(todayRec.mode)
                            val multStr = formatMultiplier(todayRec.mode, todayRec.multiplierTenths)
                            val mdcResult = if (todayRec.theoreticalDelta == 0) {
                                "[yellow]0 MDC（呀，你运气真好，抽到了0MDC!）[]"
                            } else {
                                formatMdcResultText(todayRec.theoreticalDelta, todayRec.actualDelta, todayRec.wasClamped)
                            }
                            table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX(); padBottom(8f) }) {
                                image("whiteui", width = 4f, scaling = Scaling.stretch, color = mode.accentColor, cell = { fillY() })
                                table(align = "left", margin = 8f, cell = { growX() }) {
                                    label(
                                        "[green]✓ 今日已完成签到[]  ·  ${mode.richName}  [cyan]倍率 $multStr[]  ·  $mdcResult",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                    row()
                                    label(
                                        "[gray]结算时间 ${formatClockTime(todayRec.settledAt)} · 明日 00:00 后可再次签到（点击右上角「今日排行榜」查看排名）",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padTop(2f) },
                                    )
                                }
                            }
                            row()
                        }

                        // 4. 三种每日签到模式
                        accentGroupHeading(
                            text = "每日签到模式",
                            accentColor = MenuV4Theme.ACCENT,
                            rightHint = "每日限签 1 次 · 00:00 刷新",
                            padTop = 2f,
                            padBottom = 4f,
                        )
                        row()

                        val canSignToday = cur.isAuthedAccount && cur.baseDailyMdc > 0 && todayRec == null && pending == null
                        val safeSub = when {
                            !cur.isAuthedAccount -> "需登录账号后使用；固定 ×1 稳妥保底，无资金门槛"
                            todayRec != null -> "今日已签到 · 固定倍率 ×1，保底获得 +${cur.baseDailyMdc} MDC"
                            else -> "固定倍率 ×1，无任何风险与门槛，立即获得 +${cur.baseDailyMdc} MDC"
                        }
                        renderSignInModeCard(
                            mode = SignInMode.SAFE,
                            subtitle = safeSub,
                            badgeText = if (todayRec?.mode == "safe") "今日已签" else "无门槛",
                            badgeColor = MenuV4Theme.SUCCESS,
                            badgeBg = "#163022e0",
                            disabled = !canSignToday,
                            action = safeAct,
                        )
                        row()

                        val gambleMin = SignInMode.GAMBLE.minBalanceFactor * cur.baseDailyMdc
                        val gambleEnough = cur.isAuthedAccount && currentMdc >= gambleMin
                        val gambleSub = when {
                            !cur.isAuthedAccount -> "需登录账号且持有 ≥1倍基础 MDC；0.1 步长随机 -2.5x ~ +2.5x（首次需确认 18+ 协议）"
                            todayRec != null -> "今日已签到 · 0.1 步长随机 -2.5x ~ +2.5x（纯娱乐虚构积分）"
                            !gambleEnough -> "需持有 ≥ $gambleMin MDC（1倍基础）才可参加（当前 $currentMdc MDC）"
                            else -> "0.1 步长随机波动，预计 -${computeRoundedMdc(cur.baseDailyMdc, 25)} ~ +${computeRoundedMdc(cur.baseDailyMdc, 25)} MDC（首次需确认 18+ 协议）"
                        }
                        renderSignInModeCard(
                            mode = SignInMode.GAMBLE,
                            subtitle = gambleSub,
                            badgeText = when {
                                todayRec?.mode == "gamble" -> "今日已签"
                                cur.isAuthedAccount && !gambleEnough -> "需≥${gambleMin} MDC"
                                else -> "≥1倍余额"
                            },
                            badgeColor = MenuV4Theme.WARNING,
                            badgeBg = MenuV4Theme.PILL_ACCENT_BG,
                            disabled = !canSignToday || !gambleEnough,
                            action = gambleAct,
                        )
                        row()

                        val kurumiMin = SignInMode.KURUMI.minBalanceFactor * cur.baseDailyMdc
                        val kurumiUnlocked = cur.isAuthedAccount && cur.seniority >= SignInMode.KURUMI.requiredSeniority
                        val kurumiEnough = cur.isAuthedAccount && currentMdc >= kurumiMin
                        val kurumiSub = when {
                            !cur.isAuthedAccount -> "资历 2 级解锁 · 整数倍率 -100x ~ +80x，需 ≥25倍基础 MDC（首次需确认 18+ 协议）"
                            !kurumiUnlocked -> "需资历 2 级解锁（当前资历 ${cur.seniority} 级）· 整数倍率 -100x ~ +80x，需 ≥ $kurumiMin MDC"
                            todayRec != null -> "今日已签到 · 整数倍率 -100x ~ +80x（高波动娱乐模式）"
                            !kurumiEnough -> "已满足资历 2 级；需持有 ≥ $kurumiMin MDC（25倍基础）才可参加（当前 $currentMdc MDC）"
                            else -> "高波动趣味签到！预计 -${cur.baseDailyMdc * 100} ~ +${cur.baseDailyMdc * 80} MDC（首次需确认 18+ 协议）"
                        }
                        renderSignInModeCard(
                            mode = SignInMode.KURUMI,
                            subtitle = kurumiSub,
                            badgeText = when {
                                !cur.isAuthedAccount || !kurumiUnlocked -> "资历2级解锁"
                                todayRec?.mode == "kurumi" -> "今日已签"
                                !kurumiEnough -> "需≥${kurumiMin} MDC"
                                else -> "≥25倍余额"
                            },
                            badgeColor = KURUMI_COLOR,
                            badgeBg = MenuV4Theme.PILL_EPIC_BG,
                            disabled = !canSignToday || !kurumiUnlocked || !kurumiEnough,
                            action = kurumiAct,
                        )

                        // 5. 每周工资签到（仅 3++ 与 4 级显示，其他等级直接隐藏）
                        val weeklyAmount = cur.weeklySalaryMdc
                        if (weeklyAmount != null) {
                            row()
                            accentGroupHeading(
                                text = "每周固定工资签到",
                                accentColor = MenuV4Theme.ACCENT,
                                rightHint = "自然周周一 00:00 刷新",
                                padTop = 6f,
                                padBottom = 4f,
                            )
                            row()
                            renderSignInWeeklyCard(
                                weeklyAmount = weeklyAmount,
                                weekKey = cur.weekKey,
                                claimed = cur.snapshot.weeklyRecord,
                                isAuthedAccount = cur.isAuthedAccount,
                                isPending = pending != null,
                                action = weeklyAct,
                            )
                        }

                        // 6. 信任等级基础收益说明
                        row()
                        label(
                            "[gray]每日基础 MDC：1级=5 · 2级=10 · 3级=15 · 3+=30 · 3++=300（周薪750） · 4-/4级=1（周薪2）；负倍率只扣当前 MDC（最低至 0）",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(6f) },
                        )
                    }
                }
            }
        }
    }
    } finally {
        sessionRef?.let { activeSignInSessions.remove(view.uid, it) }
    }
}

private suspend fun openSignInLeaderboardMenu(player: Player) {
    if (!signInEnabled()) {
        player.sendMessage(signInDisabledMessage())
        return
    }
    var currentSort = "luck"
    var today = todayDateStr()
    var stats = withContext(Dispatchers.IO) { MdtStorage.getSignInTodayStats(today) }
    var rows = withContext(Dispatchers.IO) { MdtStorage.getSignInDailyLeaderboard(today, currentSort, 10) }

    val sortChips = listOf(
        MenuV4Chip("luck", "手气榜 Top 10", "up"),
        MenuV4Chip("recent", "最近签到 10 人", "refresh"),
        MenuV4Chip("unlucky", "最非榜 Top 10", "down"),
    )

    suspend fun reload(menu: MenuV4) {
        today = todayDateStr()
        withContext(Dispatchers.IO) {
            stats = MdtStorage.getSignInTodayStats(today)
            rows = MdtStorage.getSignInDailyLeaderboard(today, currentSort, 10)
        }
        if (!menu.isClosed) {
            menu.updateRegion("rankBody")
        }
    }

    MenuV4.open(
        player = player,
        title = "今日签到排行榜",
        fillScreen = true,
        timeout = 180.seconds,
    ) {
        val selfMenu = this
        ui {
            val refreshAct = action("signin_rank_refresh") {
                reload(selfMenu)
                MenuV4Toast.info(player, "[cyan]已刷新今日签到排行榜。", 1.8f)
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("今日签到排行榜")
                    row()
                }
                table(cell = { growX(); padBottom(4f) }) {
                    table(align = "left", cell = { growX() }) {
                        label("[gold]今日签到排行榜[]", align = "left", wrap = true, cell = { growX() })
                        row()
                        label(
                            "[lightgray]展示今日前 10 位玩家的签到模式、随机倍率与实际获取 MDC",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "刷新"),
                        icon = "refresh",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = refreshAct,
                        cell = { height(36f); padLeft(8f); align("right") },
                    )
                }
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 2f)
            }
            row()

            region(
                id = "rankBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
            ) {
                filterChipBar(
                    chips = sortChips,
                    selectedKeys = setOf(currentSort),
                    onSelect = { key, _ ->
                        currentSort = key
                        reload(selfMenu)
                    },
                    cell = { growX(); padBottom(4f) },
                )
                row()
                label(
                    "[cyan]今日统计 ($today)：[white]共 ${stats.totalCount} 人  [gray]·  [green]稳妥 ${stats.safeCount}  [gray]·  [gold]波动 ${stats.gambleCount}  [gray]·  [pink]久留美 ${stats.kurumiCount}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f); padLeft(2f) },
                )
                row()

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { _ ->
                        if (rows.isEmpty()) {
                            emptyState(
                                message = "[gold]今日还没有人签到\n[lightgray]回到签到中心完成今日首签，马上占领榜首吧！",
                            )
                        } else {
                            rows.forEachIndexed { idx, rec ->
                                if (idx > 0) row()
                                val rank = idx + 1
                                val mode = SignInMode.fromCode(rec.mode)
                                val rankColor = when (rank) {
                                    1 -> MenuV4Theme.ACCENT
                                    2 -> "#d7dfe8"
                                    3 -> "#e39b6d"
                                    else -> MenuV4Theme.TEXT_MUTED
                                }
                                val multStr = formatMultiplier(rec.mode, rec.multiplierTenths)
                                val deltaMarkup = formatMdcResultText(rec.theoreticalDelta, rec.actualDelta, rec.wasClamped)
                                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 0f, cell = { growX(); padBottom(5f) }) {
                                    image("whiteui", width = 3f, scaling = Scaling.stretch, color = mode.accentColor, cell = { fillY() })
                                    table(align = "left", margin = 7f, cell = { growX(); align("left") }) {
                                        table(cell = { growX() }) {
                                            label(
                                                "[$rankColor]#$rank[]  [white]${escapeMarkup(rec.playerName)}[]",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX() },
                                            )
                                            pillTag(
                                                text = mode.richName,
                                                bgColor = MenuV4Theme.PILL_MUTED_BG,
                                                accentBarColor = mode.accentColor,
                                                padH = 6f,
                                                padV = 1f,
                                                cell = { align("right"); padLeft(6f) },
                                            )
                                        }
                                        row()
                                        table(cell = { growX(); padTop(3f) }) {
                                            label(
                                                "[lightgray]倍率 [cyan]$multStr[]  [gray]·[]  获取 $deltaMarkup",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX() },
                                            )
                                            label(
                                                "[gray]${formatClockTime(rec.settledAt)}[]",
                                                align = "right",
                                                cell = { align("right"); padLeft(8f) },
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
    }
}

private data class SignInAdminTarget(
    val uid: String,
    val displayName: String,
    val missingAccount: Boolean = false,
)

private fun resolveSignInAdminTarget(raw: String): SignInAdminTarget {
    val fixed = raw.trim()
    val data = PlayerData.findByShortId(fixed)
    if (data != null) {
        val name = data.player?.plainName() ?: data.name
        if (with(trustPoint) { isMdcAccountUid(data.id) }) {
            return SignInAdminTarget(data.id, name)
        }
        val bound = MdtStorage.getAccountForGameUuid(data.uuid)
        if (bound != null) {
            return SignInAdminTarget(MdtStorage.accountSubjectUid(bound.id), name)
        }
        return SignInAdminTarget(data.id, name)
    }
    if (with(trustPoint) { isMdcAccountUid(fixed) }) {
        val accountId = fixed.substringAfter("account:").toIntOrNull()
        val exists = accountId != null && MdtStorage.findAccountById(accountId) != null
        return if (!exists) {
            SignInAdminTarget(fixed, fixed, missingAccount = true)
        } else {
            SignInAdminTarget(fixed, MdtStorage.getSubjectName(fixed) ?: fixed)
        }
    }
    MdtStorage.getAccountForGameUuid(fixed)?.let { acc ->
        val uid = MdtStorage.accountSubjectUid(acc.id)
        return SignInAdminTarget(uid, MdtStorage.getSubjectName(uid) ?: MdtStorage.getSubjectName(fixed) ?: fixed)
    }
    if (qqDigitsRegex.matches(fixed)) {
        MdtStorage.findAccountByQq(fixed)?.let { acc ->
            val uid = MdtStorage.accountSubjectUid(acc.id)
            return SignInAdminTarget(uid, MdtStorage.getSubjectName(uid) ?: "QQ:${acc.qq}")
        }
    }
    return SignInAdminTarget(fixed, MdtStorage.getSubjectName(fixed) ?: fixed)
}

command("signin", "打开每日/每周签到中心") {
    aliases = listOf("checkin", "qd", "qiandao", "签到", "每日签到")
    usage = "[rank|weekly|status]"
    body {
        if (!signInEnabled()) returnReply(signInDisabledMessage().with())
        val sub = arg.firstOrNull()?.lowercase()
        val p = player
        if (p == null) {
            val today = todayDateStr()
            val week = currentWeekKeyStr()
            val (stats, weekClaims) = withContext(Dispatchers.IO) {
                MdtStorage.getSignInTodayStats(today) to MdtStorage.getSignInWeekClaimCount(week)
            }
            returnReply(
                "[cyan]今日签到 ($today)：[white]${stats.totalCount}人 [gray](稳妥 ${stats.safeCount} / 波动 ${stats.gambleCount} / 久留美 ${stats.kurumiCount})  [cyan]本周工资已领：[white]${weekClaims}人".with()
            )
        }
        when (sub) {
            null -> openSignInMenu(p)
            "rank", "top", "排行榜", "今日排行", "榜单" -> openSignInLeaderboardMenu(p)
            "weekly", "salary", "工资", "周薪", "周签到" -> {
                val (_, msg) = claimWeeklySalaryFlow(p)
                if (msg.isNotBlank()) p.sendMessage(msg)
            }
            "status", "状态" -> {
                val view = loadSignInPageView(p)
                val stats = view.snapshot.todayStats
                val dailyText = view.snapshot.todayRecord?.let {
                    val m = SignInMode.fromCode(it.mode)
                    "${m.richName} [cyan]${formatMultiplier(it.mode, it.multiplierTenths)}[] ${formatMdcResultText(it.theoreticalDelta, it.actualDelta, it.wasClamped)}"
                } ?: "[yellow]今日未签到"
                val weeklyText = view.weeklySalaryMdc?.let { amt ->
                    val w = if (view.snapshot.weeklyRecord != null) "[green]本周已领 (+${amt} MDC)" else "[gold]本周可领 (+${amt} MDC)"
                    "\n[cyan]每周工资：[white]$w"
                } ?: ""
                reply(
                    """
                        |[cyan]今日全服签到 (${view.todayDate})：[white]${stats.totalCount}人 [gray](稳妥 ${stats.safeCount} / 波动 ${stats.gambleCount} / [pink]久留美[] ${stats.kurumiCount})
                        |[cyan]你的今日状态：[white]$dailyText$weeklyText
                    """.trimMargin().with()
                )
            }
            else -> returnReply("[red]用法：/signin [rank|weekly|status]".with())
        }
    }
}

command("signinadmin", "管理指令：签到统计查看与玩家签到重置") {
    aliases = listOf("qdadmin", "签到管理")
    usage = "<status|reset <玩家3位id/UUID/QQ/account:id> [daily|weekly|all]>"
    requirePermission("wayzer.admin.signIn")
    body {
        if (player != null && !with(trustLevel) { isSeniorAdminOrHigher(player!!) }) {
            returnReply("[red]权限不足：仅已登录的 4- 常务管理、4 级管理员或控制台可使用。".with())
        }
        when (arg.firstOrNull()?.lowercase()) {
            null, "status", "状态" -> {
                val today = todayDateStr()
                val week = currentWeekKeyStr()
                val (stats, weekClaims) = withContext(Dispatchers.IO) {
                    MdtStorage.getSignInTodayStats(today) to MdtStorage.getSignInWeekClaimCount(week)
                }
                val featureState = if (signInEnabled()) "[green]开启" else "[red]关闭"
                reply(
                    """
                        |[cyan]签到系统状态：[white]$featureState
                        |[cyan]今日签到 ($today)：[white]${stats.totalCount} 人 [gray](稳妥 ${stats.safeCount} / 波动 ${stats.gambleCount} / [pink]久留美[] ${stats.kurumiCount})
                        |[cyan]本周工资 ($week 起)：[white]$weekClaims 人已领取
                        |[cyan]正在开奖中人数：[white]${pendingSignIns.size}
                    """.trimMargin().with()
                )
            }
            "reset", "重置" -> {
                if (arg.size < 2) returnReply("[red]用法：/signinadmin reset <玩家3位id/UUID/QQ/account:id> [daily|weekly|all]".with())
                val scope = when (arg.getOrNull(2)?.lowercase()) {
                    null, "all", "全部" -> "all"
                    "daily", "day", "今日", "每日" -> "daily"
                    "weekly", "week", "本周", "每周" -> "weekly"
                    else -> returnReply("[red]范围只支持 daily / weekly / all".with())
                }
                val target = withContext(Dispatchers.IO) { resolveSignInAdminTarget(arg[1]) }
                if (target.missingAccount) {
                    returnReply("[red]账号不存在：${target.uid}".with())
                }
                if (!with(trustPoint) { isMdcAccountUid(target.uid) }) {
                    returnReply("[red]目标未绑定正式账号（${target.uid}），无法重置签到记录。".with())
                }
                if (pendingSignIns.containsKey(target.uid)) {
                    returnReply("[yellow]目标玩家当前正在开奖中，请等待 3 秒结算完成后再重置。".with())
                }
                val today = todayDateStr()
                val week = currentWeekKeyStr()
                val (delDaily, delWeekly) = withContext(Dispatchers.IO) {
                    MdtStorage.resetSignInRecords(target.uid, today, week, scope)
                }
                reply(
                    "[green]已重置 [white]${escapeMarkup(target.displayName)}[gray](${target.uid})[green] 的签到记录（范围：$scope）：删除今日 $delDaily 条、本周工资 $delWeekly 条。"
                        .with()
                )
            }
            else -> returnReply("[red]用法：/signinadmin <status|reset <玩家3位id/UUID/QQ/account:id> [daily|weekly|all]>".with())
        }
    }
}

PermissionApi.registerDefault("wayzer.admin.signIn", group = "@admin")

listenTo<DatabaseFeatureChangedEvent> {
    if (feature != DatabaseFeature.SignIn) return@listenTo
    if (!newEnabled) {
        activeSignInSessions.values.forEach { session ->
            if (!session.menu.isClosed) {
                launch(Dispatchers.game) { session.menu.close() }
            }
        }
        activeSignInSessions.clear()
    }
}

onDisable {
    pendingSignIns.clear()
    activeSignInSessions.clear()
}
