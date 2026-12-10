package wayzer

import arc.util.Scaling
import cf.wayzer.scriptAgent.Event
import cf.wayzer.scriptAgent.define.Script
import cf.wayzer.scriptAgent.define.ScriptDsl
import cf.wayzer.scriptAgent.emitAsync
import cf.wayzer.scriptAgent.thisContextScript
import coreLibrary.lib.*
import coreMindustry.lib.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.lib.PlayerData
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds

@Suppress("MemberVisibilityCanBePrivate")
class VoteEvent(
    scope: CoroutineScope,
    val starter: Player,
    val voteDesc: PlaceHoldContext,
    val extDesc: String = "",
    val supportSingle: Boolean = false,
    val canVote: (Player) -> Boolean = { true },
    val requireNum: (all: Int) -> Int = { ceil(it * 0.5).toInt() },
    val fastSuccess: Boolean = true,
    val bypassDenyVote: (Player) -> Boolean = { false },
    /**
     * 该投票的效果落在**其他玩家**身上（踢出 / 强制观战 / 禁言等）。
     *
     * 用户口径（2026-09-27）：这类投票禁止游客（未登录）发起 —— 游客是一次性身份，
     * 不该能对别人的游戏状态施加限制。守卫在 [mainJob] 里执行（此时才真正决定要不要发起）。
     */
    val guestForbidden: Boolean = false,
    /**
     * 只作用于发起者自己的投票（如 `quitOb` 解除自己的观战限制）。
     *
     * 用户口径（2026-09-27）：这类投票不受"禁止发起投票"（[startBanReason]）拦截，
     * 否则被禁者连自救入口都被堵死。
     */
    val ignoreStartBan: Boolean = false,
) : Event, Event.Cancellable {
    enum class Action { Agree, Disagree, Ignore, Quit, Join }

    val voted = mutableMapOf<Player, Boolean?>()
    private val openMenus = ConcurrentHashMap<String, MenuV4>()
    var succeed = false
    val endTime: Instant = Instant.now() + voteTime
    private val starterGuest = !PlayerData[starter].authed
    private val starterCoolDownKeys = coolDownKeys(starter)
    private var starterUnlimitedVote = false
    private var failureCoolDownMarked = false
    override var cancelled
        get() = !mainJob.isActive
        set(value) {
            if (value) mainJob.cancel()
        }

    private fun closeAllMenus() {
        openMenus.values.toList().forEach { runCatching { it.close() } }
        openMenus.clear()
    }

    private fun markFailureCoolDownOnce() {
        if (starterUnlimitedVote) return
        if (failureCoolDownMarked) return
        failureCoolDownMarked = true
        markStartCoolDown(starterCoolDownKeys, starterGuest)
    }

    suspend fun awaitResult(): Boolean {
        mainJob.join()
        return succeed
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val mainJob = scope.launch(Dispatchers.game + CoroutineName("Vote Service"), CoroutineStart.LAZY) main@{
        // 只作用于自己的投票（quitOb）豁免"禁止发起投票"，让被禁者仍有自救入口。
        if (!ignoreStartBan) {
            startBlockReason(starter)?.let { reason ->
                starter.sendMessage(reason)
                return@main
            }
        }
        // 作用于他人的投票不允许游客发起（2026-09-27 用户要求）。
        if (guestForbidden) {
            guestVoteBlockReason(starter)?.let { reason ->
                starter.sendMessage(reason)
                return@main
            }
        }
        starterUnlimitedVote = starter.hasPermission(unlimitedVotePermission)
        if (!starterUnlimitedVote) {
            startCoolDown(starter)?.let { (reason, until) ->
                starter.sendMessage(
                    "[yellow]{reason}发起的投票失败，投票发起冷却中，剩余 [gold]{left}[]".with(
                        "reason" to reason,
                        "left" to formatLeft(until - System.currentTimeMillis())
                    )
                )
                return@main
            }
        }
        emitAsync {
            if (!canVoteNow(starter)) {
                starter.sendMessage("[red]你当前不能参与此投票，无法发起。".with())
                return@emitAsync
            }
            if (supportSingle && allCanVote().run { isEmpty() || singleOrNull() == starter }) {
                if (System.currentTimeMillis() - lastAction > 60_000) {
                    broadcast("[yellow]单人快速投票{type}成功".with("type" to voteDesc))
                    lastAction = System.currentTimeMillis()
                    succeed = true
                    return@emitAsync
                } else broadcast("[red]距离上一玩家离开或上一投票成功不足1分钟,快速投票失败".with())
            }
            if (!active.compareAndSet(null, this@VoteEvent)) {
                return@emitAsync cancel()
            }
            launch {
                try {
                    awaitCancellation()
                } finally {
                    closeAllMenus()
                    active.compareAndSet(this@VoteEvent, null)
                }
            }
            //文字投票
            val delayTip = if (menuDelay <= 0) "".asPlaceHoldString()
            else "\n[green] (若未投票,{delay}秒后将弹窗提示)".with("delay" to menuDelay)
            val tip = """
                [gold]【投票】[white]{starter.name}[yellow] 发起了 {type}[yellow] 投票
                {ext}
                {requirement}
                [gray]文字投票：[green]赞成(y/1)[] [gray]中立(.)[] [red]反对(n/0)[] {delayTip}
                """.trimIndent()
                .with("starter" to starter, "type" to voteDesc, "ext" to extDesc, "requirement" to requirementInfo(), "delayTip" to delayTip)
            broadcast(tip)

            broadcast(tip, type = MsgType.Announce, players = allCanVote(), quite = true)
            vote(starter, Action.Agree)
            //弹窗投票
            if (menuDelay >= 0) allCanVote().forEach {
                launch(Dispatchers.game) {
                    delay(menuDelay * 1000L)
                    if (it in voted) return@launch
                    openMenu(it)
                }
            }
            //投票超时处理
            val actionHandler = launch { actionHandler() }
            select {
                actionHandler.onJoin {}
                onTimeout(voteTime.toMillis()) {
                    actionHandler.cancel()
                    withCheckVoted {
                        val minVoteNum = allCanVoteIpCount() / 2
                        if (effectiveVotes().size < minVoteNum && agree() < requireNum(minVoteNum)) {
                            broadcast("[yellow]投票参与人数过少".with())
                        } else {
                            succeed = agree() >= requireNum(agree() + disagree()).coerceAtLeast(1)
                        }
                    }
                }
            }

            if (!succeed) markFailureCoolDownOnce()
            val t = if (succeed) "[yellow]{starter.name}[yellow]发起{type}[yellow]投票成功. {status}"
            else "[yellow]{starter.name}[yellow]发起{type}[yellow]投票失败. {status}"
            broadcast(t.with("starter" to starter, "type" to voteDesc, "status" to status()))
        }
        coroutineContext.cancelChildren()
    }

    private fun canVoteNow(player: Player): Boolean =
        runCatching { canVote(player) }.getOrDefault(false) &&
                (runCatching { bypassDenyVote(player) }.getOrDefault(false) ||
                        runCatching { !denyVotePredicates.values.any { it(player) } }.getOrDefault(false))

    fun allCanVote() = Groups.player.filter(::canVoteNow)

    private fun voteIp(player: Player): String = normalizeVoteIp(player)

    private fun allCanVoteIpCount() = allCanVote().map { voteIp(it) }.distinct().size

    private fun effectiveVotes(): Map<String, Boolean?> {
        val result = linkedMapOf<String, Boolean?>()
        voted.forEach { (player, value) ->
            if (canVoteNow(player)) result[voteIp(player)] = value
        }
        return result
    }

    fun agree() = effectiveVotes().count { it.value == true }
    fun middle() = effectiveVotes().count { it.value == null }
    fun disagree() = effectiveVotes().count { it.value == false }
    fun notVote() = (allCanVoteIpCount() - effectiveVotes().size).coerceAtLeast(0)
    fun status() = withCheckVoted {
        "[green]\uE804${agree()} [yellow]\uE853${middle()} [red]\uE805${disagree()} [grey]\uE88F${notVote()}"
    }

    fun requirementInfo() = withCheckVoted {
        val nonNeutral = (agree() + disagree()).coerceAtLeast(1)
        val requiredNow = requireNum(nonNeutral).coerceAtLeast(1)
        val all = allCanVoteIpCount().coerceAtLeast(1)
        val requiredAll = requireNum(all).coerceAtLeast(1)
        "[cyan]通过要求：[white]当前赞/反票需 [green]$requiredNow[white]/$nonNeutral 赞成[gray]（全员参与约 $requiredAll/$all；中立票不计入赞反）"
    }

    inline fun <T> withCheckVoted(body: () -> T): T {
        return body()
    }

    fun vote(p: Player, action: Action) {
        handleAction.trySend(p to action)
    }

    suspend fun openMenu(p: Player) {
        if (active.get() != this@VoteEvent || p.con == null) return
        val remainingMs = Duration.between(Instant.now(), endTime).toMillis()
        if (remainingMs <= 500L) return

        var handle: MenuV4? = null
        try {
            MenuV4.openModal(
                player = p,
                title = "投票确认",
                timeout = remainingMs.coerceIn(1_000L, 60_000L).milliseconds,
                layer = MenuV4Layer.MODAL,
            ) {
                handle = this
                openMenus.put(p.uuid(), this)?.takeIf { it !== this }?.close()

                ui {
                    val selfModal = this@openModal
                    val leftSec = Duration.between(Instant.now(), endTime).seconds.coerceAtLeast(0)
                    val agreeCount = agree()
                    val midCount = middle()
                    val disagreeCount = disagree()
                    val pendingCount = notVote()
                    val nonNeutral = (agreeCount + disagreeCount).coerceAtLeast(1)
                    val requiredNow = requireNum(nonNeutral).coerceAtLeast(1)
                    val allCount = allCanVoteIpCount().coerceAtLeast(1)
                    val requiredAll = requireNum(allCount).coerceAtLeast(1)
                    val ratio = (agreeCount.toFloat() / requiredNow.toFloat()).coerceIn(0f, 1f)
                    val starterName = "{starter.name}".with("starter" to starter).toPlayer(p)
                    val typeText = "{type}".with("type" to voteDesc).toPlayer(p)
                    val extraText = extDesc.takeIf { it.isNotBlank() }?.let { it.with().toPlayer(p) }.orEmpty()
                    val currentChoice = if (p in voted) {
                        when (voted[p]) {
                            true -> "已投赞成" to MenuV4Theme.SUCCESS
                            false -> "已投反对" to MenuV4Theme.DANGER
                            else -> "已投中立" to MenuV4Theme.TEXT_SECONDARY
                        }
                    } else null

                    fun submitChoice(choice: Action) {
                        selfModal.close()
                        if (active.get() == this@VoteEvent) {
                            vote(p, choice)
                        } else {
                            p.sendMessage("[yellow]当前投票已结束".with())
                        }
                    }

                    val refreshAct = action("vote_refresh") {
                        if (active.get() != this@VoteEvent) selfModal.close()
                        else selfModal.refresh()
                    }
                    val agreeAct = action("vote_agree") { submitChoice(Action.Agree) }
                    val ignoreAct = action("vote_ignore") { submitChoice(Action.Ignore) }
                    val disagreeAct = action("vote_disagree") { submitChoice(Action.Disagree) }
                    val snoozeAct = action("vote_snooze") {
                        selfModal.close()
                        if (active.get() != this@VoteEvent) {
                            p.sendMessage("[yellow]当前投票已结束".with())
                            return@action
                        }
                        p.sendMessage("[yellow]将在20秒后再次提示投票菜单".with())
                        script.launch(Dispatchers.game) {
                            delay(20_000)
                            if (active.get() == this@VoteEvent && p !in voted) openMenu(p)
                        }
                    }

                    fun UiContainerScope.tallyCell(labelText: String, count: Int, color: String) {
                        table(align = "center", cell = { pad(2f, 2f) }) {
                            label(MenuV4Theme.tint(color, count.toString()), align = "center")
                            row()
                            label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, labelText), align = "center", cell = { padTop(1f) })
                        }
                    }

                    fun UiContainerScope.voteChoiceTile(
                        labelText: String,
                        hintText: String,
                        icon: String,
                        color: String,
                        stripeColor: String,
                        tileAction: MenuV4Action,
                    ) {
                        buttonTable(
                            style = MenuV4Theme.SURFACE_CARD,
                            margin = 0f,
                            action = tileAction,
                            cell = { height(60f) },
                        ) {
                            image(
                                region = "whiteui",
                                height = 3f,
                                scaling = Scaling.stretch,
                                color = stripeColor,
                                cell = { growX(); height(3f) },
                            )
                            row()
                            table(align = "center", cell = { grow(); pad(7f, 4f) }) {
                                table(align = "center") {
                                    image(
                                        region = MenuV4Theme.preferSmallIcon(icon),
                                        size = 18f,
                                        placeholder = icon,
                                        scaling = Scaling.fit,
                                        color = color,
                                        cell = { padRight(5f); align("center") },
                                    )
                                    label(MenuV4Theme.tint(color, labelText), align = "center")
                                }
                                row()
                                label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, hintText), align = "center", cell = { padTop(3f) })
                            }
                        }
                    }

                    responsiveModal(
                        desktopWidth = 480f,
                        compactWidth = 400f,
                        breakpoint = 520,
                        background = null,
                        margin = 0f,
                    ) {
                        image(
                            region = "whiteui",
                            height = 3f,
                            scaling = Scaling.stretch,
                            color = MenuV4Theme.ACCENT,
                            cell = { growX(); height(3f) },
                        )
                        row()
                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                            table(cell = { growX(); padBottom(6f) }) {
                                pillTag(
                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "进行中"),
                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                    accentBarColor = MenuV4Theme.ACCENT,
                                    padH = 7f,
                                    padV = 2f,
                                    cell = { padRight(6f) },
                                )
                                if (currentChoice != null) {
                                    pillTag(
                                        text = MenuV4Theme.tint(currentChoice.second, currentChoice.first),
                                        bgColor = MenuV4Theme.PILL_MUTED_BG,
                                        padH = 7f,
                                        padV = 2f,
                                    )
                                }
                                space(growX = true)
                                pillTag(
                                    text = MenuV4Theme.tint(
                                        if (leftSec <= 15) MenuV4Theme.WARNING else MenuV4Theme.TEXT_SECONDARY,
                                        "剩余 ${leftSec}s",
                                    ),
                                    bgColor = MenuV4Theme.PILL_MUTED_BG,
                                    padH = 7f,
                                    padV = 2f,
                                    cell = { padRight(4f) },
                                )
                                imageButton(
                                    icon = "refresh",
                                    style = "clearNonei",
                                    iconSize = 18f,
                                    iconColor = MenuV4Theme.TEXT_SECONDARY,
                                    action = refreshAct,
                                    cell = { size(28f) },
                                )
                            }
                            row()
                            label(
                                text = "[gold]$typeText[]",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(3f) },
                            )
                            row()
                            label(
                                text = "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "发起者：")}[white]$starterName[]",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(if (extraText.isNotEmpty()) 6f else 8f) },
                            )
                            if (extraText.isNotEmpty()) {
                                row()
                                table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, align = "left", cell = { growX(); padBottom(8f) }) {
                                    label(
                                        text = extraText,
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                }
                            }
                            row()
                            table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padBottom(10f) }) {
                                table(cell = { growX() }) {
                                    defaults { uniformX(); growX() }
                                    tallyCell("赞成", agreeCount, MenuV4Theme.SUCCESS)
                                    tallyCell("中立", midCount, MenuV4Theme.TEXT_SECONDARY)
                                    tallyCell("反对", disagreeCount, MenuV4Theme.DANGER)
                                    tallyCell("未投", pendingCount, MenuV4Theme.TEXT_MUTED)
                                }
                                row()
                                val barLabel = "赞成 $agreeCount / $requiredNow"
                                condition("width >= 520", align = "center", cell = { growX(); padTop(6f) }) {
                                    progressBar(
                                        ratio = ratio,
                                        text = barLabel,
                                        barWidth = 432f,
                                        height = 18f,
                                        barColor = MenuV4Theme.SUCCESS,
                                        bgColor = MenuV4Theme.BAR_BG,
                                    )
                                }
                                condition("width < 520", align = "center", cell = { growX(); padTop(6f) }) {
                                    progressBar(
                                        ratio = ratio,
                                        text = barLabel,
                                        barWidth = 352f,
                                        height = 18f,
                                        barColor = MenuV4Theme.SUCCESS,
                                        bgColor = MenuV4Theme.BAR_BG,
                                    )
                                }
                                row()
                                label(
                                    text = MenuV4Theme.tint(
                                        MenuV4Theme.TEXT_SECONDARY,
                                        "需赞成 $requiredNow / $nonNeutral（全员约 $requiredAll / $allCount · 中立不计入）",
                                    ),
                                    align = "center",
                                    wrap = true,
                                    cell = { growX(); padTop(5f) },
                                )
                            }
                            row()
                            table(cell = { growX(); padBottom(6f) }) {
                                defaults { uniformX(); growX(); pad(3f) }
                                voteChoiceTile("赞成", "支持 · 1", "ok", MenuV4Theme.SUCCESS, MenuV4Theme.SUCCESS, agreeAct)
                                voteChoiceTile("中立", "弃权 · .", "right", MenuV4Theme.TEXT_SECONDARY, MenuV4Theme.DIVIDER_SUBTLE, ignoreAct)
                                voteChoiceTile("反对", "反对 · 0", "cancel", MenuV4Theme.DANGER, MenuV4Theme.DANGER, disagreeAct)
                            }
                            row()
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "待定（20 秒后再次提示）"),
                                icon = "refresh",
                                iconSize = 18f,
                                iconGap = 7f,
                                iconColor = MenuV4Theme.TEXT_SECONDARY,
                                style = "flatBordert",
                                padV = 4f,
                                padH = 12f,
                                action = snoozeAct,
                                cell = { growX(); height(40f); padLeft(3f); padRight(3f) },
                            )
                            row()
                            label(
                                text = MenuV4Theme.tint(
                                    MenuV4Theme.TEXT_MUTED,
                                    "同 IP 只计最后一次有效投票 · 聊天发送 1 / . / 0 可快捷表态",
                                ),
                                align = "center",
                                wrap = true,
                                cell = { growX(); padTop(7f) },
                            )
                        }
                    }
                }
            }
        } finally {
            handle?.let { openMenus.remove(p.uuid(), it) }
        }
    }

    private val handleAction = Channel<Pair<Player, Action>>(Channel.UNLIMITED)
    private suspend fun actionHandler() = coroutineScope {
        for ((player, event) in handleAction) {
            when (event) {
                Action.Join -> if (canVoteNow(player)) {
                    launch(Dispatchers.gamePost) { openMenu(player) }
                }

                Action.Quit -> voted.remove(player)
                Action.Agree, Action.Disagree, Action.Ignore -> {
                    if (!canVoteNow(player)) {
                        player.sendMessage("[red]你不能对此投票".with())
                        continue
                    }
                    // mutableMapOf 在 JVM 下保持插入顺序；同一玩家改票时先移除再写入，
                    // 让 effectiveVotes 按“同IP最后一次投票”为准。
                    voted.remove(player)
                    voted[player] = when (event) {
                        Action.Agree -> true
                        Action.Disagree -> false
                        else -> null
                    }
                    openMenus.remove(player.uuid())?.close()
                    val sameIpOthers = voted.keys.count { it != player && voteIp(it) == voteIp(player) }
                    player.sendMessage(
                        if (sameIpOthers > 0)
                            "[green]投票成功[gray]（同IP只计一票，以该IP最后一次投票为准）".with()
                        else "[green]投票成功".with()
                    )
                }
            }

            //fast path
            withCheckVoted {
                val all = allCanVoteIpCount() - middle()
                val required = this@VoteEvent.requireNum(all).coerceAtLeast(1)
                when {
                    fastSuccess && agree() >= required -> {
                        succeed = true;return@coroutineScope
                    }

                    all - disagree() < required -> {
                        succeed = false;return@coroutineScope
                    }

                    else -> {}
                }
            }
        }
        handleAction.close()
    }

    init {
        mainJob.start()
    }

    /**
     * 一票否决当前投票。
     *
     * 该能力只负责让当前 VoteEvent 以失败结果结束；权限/等级判断由调用脚本处理。
     */
    fun vetoBy(operator: Player, reason: String = ""): Boolean {
        if (cancelled) return false
        succeed = false
        markFailureCoolDownOnce()
        val reasonText = reason.takeIf { it.isNotBlank() }?.let { "[yellow] 原因: [white]$it" } ?: ""
        broadcast(
            "[red]{operator.name}[red] 使用一票否决权，否决了当前{type}[red]投票。{reason}"
                .with("operator" to operator, "type" to voteDesc, "reason" to reasonText)
        )
        mainJob.cancel()
        return true
    }

    object VoteCommands : Commands()

    companion object : Event.Handler() {
        internal val script = thisContextScript()
        private val voteTime by script.config.key(Duration.ofSeconds(60)!!, "投票时间")
        private val voteCoolDown by script.config.key(Duration.ofMinutes(5)!!, "投票失败冷却时间")
        private val guestVoteCoolDown by script.config.key(Duration.ofMinutes(30)!!, "游客投票失败冷却时间")
        private val menuDelay by script.config.key(20, "弹窗投票显示时间,单位秒", "0为立即显示，-1纯文字投票")
        private val ipv4Regex = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")
        internal const val unlimitedVotePermission = "wayzer.admin.voteUnlimited"

        internal val active = AtomicReference<VoteEvent?>(null)
        internal var lastAction = 0L //最后一次玩家退出或投票成功时间,用于处理单人投票
        internal val coolDowns = mutableMapOf<String, Long>()
        private val denyVotePredicates = linkedMapOf<String, (Player) -> Boolean>()
        private val startBlockers = linkedMapOf<String, (Player) -> String?>()

        fun current(): VoteEvent? = active.get()

        fun vetoCurrent(operator: Player, reason: String = ""): Boolean =
            active.get()?.vetoBy(operator, reason) ?: false

        fun registerDenyVotePredicate(id: String, predicate: (Player) -> Boolean) {
            denyVotePredicates[id] = predicate
        }

        fun unregisterDenyVotePredicate(id: String) {
            denyVotePredicates.remove(id)
        }

        fun registerStartBlocker(id: String, blocker: (Player) -> String?) {
            startBlockers[id] = blocker
        }

        fun unregisterStartBlocker(id: String) {
            startBlockers.remove(id)
        }

        fun startBlockReason(player: Player): String? =
            startBlockers.values.firstNotNullOfOrNull { blocker ->
                runCatching { blocker(player) }.getOrNull()
            }

        // ---------- 游客限制与"禁止发起投票"豁免（2026-09-27 用户要求） ----------

        /**
         * 游客（未登录）不得发起会限制其他玩家的投票；返回拒绝理由，null 表示允许。
         *
         * 口径：登录 = `PlayerData[player].authed`（与 VoteEvent 的游客冷却判定同一个字段）。
         */
        fun guestVoteBlockReason(player: Player): String? =
            if (PlayerData[player].authed) null
            else "[red]游客不能发起会限制其他玩家的投票，请先用 [gold]/login[] 登录账号。".with().toString()

        /**
         * "只作用于发起者自己"的投票名（`/vote` 的子命令名或别名，大小写不敏感）。
         *
         * 这些投票不受[禁止发起投票][startBanReason]拦截；由对应脚本在 onEnable 时注册
         * （例：`quitOb` 解除自己的观战限制）。
         */
        private val startBanExemptVotes = linkedSetOf<String>()

        fun registerStartBanExemptVote(vararg names: String) {
            names.filter { it.isNotBlank() }.forEach { startBanExemptVotes += it.lowercase() }
        }

        fun isStartBanExemptVote(name: String): Boolean = name.lowercase() in startBanExemptVotes

        // ---------- 禁止发起投票（3++/4级可对他人施加） ----------
        // 说明：这里的"禁止"只拦截**发起投票**，不影响目标参与别人发起的投票。
        // 状态用脚本 config 键持久化（ScriptAgent 自动落盘，不需要新建数据库表）。

        private var startBanPairs by script.config.key(
            emptyList<String>(),
            "禁止发起投票的主体列表(uid|原因)",
            "由 /votestartban 或玩家信息菜单写入；每项格式 uid|原因"
        )

        /** uid -> 原因；通过 config 键持久化，跨重启保留。 */
        private val startBans: MutableMap<String, String> = run {
            val map = linkedMapOf<String, String>()
            startBanPairs.forEach { item ->
                val idx = item.indexOf('|')
                if (idx <= 0) {
                    if (item.isNotBlank()) map[item] = ""
                } else {
                    map[item.substring(0, idx)] = item.substring(idx + 1)
                }
            }
            map
        }

        private fun persistStartBans() {
            startBanPairs = startBans.map { (uid, reason) -> "$uid|$reason" }
        }

        /** 该主体是否被禁止发起投票；返回原因（可能为空串）。 */
        fun startBanReason(uid: String): String? = startBans[uid]

        fun isStartBanned(uid: String): Boolean = startBans.containsKey(uid)

        /** 施加/更新"禁止发起投票"。 */
        fun banVoteStarter(uid: String, reason: String) {
            if (uid.isBlank()) return
            startBans[uid] = reason.trim()
            persistStartBans()
        }

        /** 解除"禁止发起投票"；返回是否确实解除了一项。 */
        fun unbanVoteStarter(uid: String): Boolean {
            val removed = startBans.remove(uid) != null
            if (removed) persistStartBans()
            return removed
        }

        fun allStartBans(): Map<String, String> = startBans.toMap()

        init {
            // 统一走已有的 startBlocker 机制，`/vote` 与任何 VoteEvent 子类都会自动生效。
            registerStartBlocker("wayzer/vote.startBan") { player ->
                startBanReason(PlayerData[player].id)?.let { reason ->
                    if (reason.isBlank()) "[red]你已被管理员禁止发起投票。"
                    else "[red]你已被管理员禁止发起投票：[white]$reason".with().toString()
                }
            }
        }

        private fun normalizeVoteIp(player: Player): String =
            player.con?.address
                ?.let { ipv4Regex.find(it)?.value ?: it.trim().substringBefore('%') }
                ?.takeIf { it.isNotBlank() }
                ?: "unknown:${player.uuid()}"

        internal fun coolDownKeys(player: Player): List<Pair<String, String>> =
            listOf(
                "你" to "uuid:${player.uuid()}",
                "同IP玩家" to "ip:${normalizeVoteIp(player)}"
            )

        private fun cleanExpiredCoolDowns(now: Long = System.currentTimeMillis()) {
            coolDowns.entries.removeIf { it.value <= now }
        }

        internal fun startCoolDown(player: Player): Pair<String, Long>? {
            val now = System.currentTimeMillis()
            cleanExpiredCoolDowns(now)
            return coolDownKeys(player)
                .mapNotNull { (reason, key) -> coolDowns[key]?.takeIf { it > now }?.let { reason to it } }
                .maxByOrNull { it.second }
        }

        internal fun markStartCoolDown(keys: List<Pair<String, String>>, isGuest: Boolean) {
            val duration = if (isGuest) guestVoteCoolDown else voteCoolDown
            val until = System.currentTimeMillis() + duration.toMillis()
            keys.forEach { (_, key) -> coolDowns[key] = until }
        }

        internal fun markStartCoolDown(player: Player, isGuest: Boolean = !PlayerData[player].authed) {
            markStartCoolDown(coolDownKeys(player), isGuest)
        }

        private fun formatLeft(millis: Long): String {
            val totalSeconds = (millis / 1000).coerceAtLeast(1)
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            return when {
                minutes > 0 && seconds > 0 -> "${minutes}分${seconds}秒"
                minutes > 0 -> "${minutes}分钟"
                else -> "${seconds}秒"
            }
        }
    }
}

@Deprecated("use VoteEvent")
object VoteService {
    private fun requirementHint(primaryAlias: String): String = when (primaryAlias.lowercase()) {
        "cp", "externalcp", "ecp" -> "[gray]（需70%同意）"
        "map", "nextmap" -> "[gray]（默认51%，带参数65%）"
        "gameover" -> "[gray]（默认50%；PVP同队80%）"
        "clear" -> "[gray]（同队40%）"
        "sc" -> "[gray]（直接发送）"
        "infinitefire", "infinitefirepromax" -> "[gray]（需80%同意）"
        "pausewave" -> "[gray]（需70%同意）"
        else -> "[gray]（需50%同意）"
    }

    private fun coloredVoteUsage(usage: String): String = if (usage.isBlank()) usage else "[yellow]$usage[]"

    private fun coloredVoteDesc(primaryAlias: String, desc: String): String {
        val color = when (primaryAlias.lowercase()) {
            "gameover" -> "[red]"
            "map", "nextmap", "rollback", "save" -> "[green]"
            "kick" -> "[red]"
            "ob", "quitob" -> "[cyan]"
            "skipwave" -> "[yellow]"
            "pausewave", "setwave", "resumewave", "unpausewave" -> "[yellow]"
            "clear" -> "[cyan]"
            "text" -> "[lightgray]"
            "sc" -> "[pink]"
            "killunits" -> "[red]"
            "infinitefire" -> "[orange]"
            "infinitefirepromax" -> "[scarlet]"
            "reactor" -> "[orange]"
            "pure" -> "[cyan]"
            "pureoff" -> "[yellow]"
            "cp" -> "[purple]"
            else -> "[white]"
        }
        return "$color$desc${requirementHint(primaryAlias)}"
    }

    @ScriptDsl
    fun Script.addSubVote(
        desc: String, usage: String, vararg aliases: String, body: suspend CommandContext.() -> Unit
    ) {
        VoteEvent.VoteCommands += CommandInfo(this, aliases.first(), coloredVoteDesc(aliases.first(), desc).with()) {
            this.usage = coloredVoteUsage(usage)
            this.aliases = aliases.toList()
            body(body)
            if (permission.isEmpty()) permission = "wayzer.vote." + aliases.first().lowercase()
        }
    }

    fun start(
        starter: Player,
        voteDesc: PlaceHoldContext,
        extDesc: String = "",
        supportSingle: Boolean = false,
        canVote: (Player) -> Boolean = { true },
        requireNum: (all: Int) -> Int = { ceil(it * .5).toInt() },
        fastSuccess: Boolean = true,
        onSuccess: suspend (Map<Player, Boolean?>) -> Unit
    ) {
        VoteEvent.script.launch(Dispatchers.game) {
            val event = VoteEvent(this, starter, voteDesc, extDesc, supportSingle, canVote, requireNum, fastSuccess)
            if (event.awaitResult()) onSuccess(event.voted)
        }
    }
}
