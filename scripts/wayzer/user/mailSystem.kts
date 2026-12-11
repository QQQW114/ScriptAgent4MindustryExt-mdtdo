@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/menu", "邮件菜单")
@file:Depends("coreMindustry/utilTextInput", "邮件文本输入")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级与双因子鉴权")
@file:Depends("wayzer/user/trustPoint", "MDC账本")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务开关")

package wayzer.user

import arc.struct.ObjectMap
import coreLibrary.lib.provided
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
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
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import coreMindustry.lib.sectionHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.io.JsonIO
import wayzer.lib.AccountSessionAuthedEvent
import wayzer.lib.DatabaseFeature
import wayzer.lib.MdtStorage
import wayzer.lib.MdtTextFormat
import wayzer.lib.PlayerData
import wayzer.lib.isDatabaseFeatureEnabled
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

name = "游戏内邮件系统"

private val trustLevel = contextScript<TrustLevel>()
private val trustPoint = contextScript<TrustPoint>()
private val textInput = contextScript<coreMindustry.UtilTextInput>()

private val MAIL_MENU_TIMEOUT_MILLIS = 30 * 60_000
private val MAIL_INPUT_TIMEOUT_MILLIS = 15 * 60_000
private val MAIL_MAX_TITLE_LENGTH = 48
private val MAIL_MAX_BODY_LENGTH = 2400
private val MAIL_MAX_TICKET_AMOUNT = 99
private val MAIL_ADMIN_PAGE_SIZE = 5
private val MAIL_INBOX_PAGE_SIZE = 5
private val MAIL_COL_DESKTOP = 780f
private val MAIL_COL_COMPACT = 420f
private val MAIL_COL_BP = 820
private val MAIL_BODY_PAGE_BYTES = 1800

private val MAIL_TIME_FORMATTER = java.time.format.DateTimeFormatter
    .ofPattern("yyyy年MM月dd日 HH:mm")
    .withZone(MdtStorage.SHANGHAI_ZONE)

private val MAIL_SHORT_TIME_FORMATTER = java.time.format.DateTimeFormatter
    .ofPattern("MM-dd HH:mm")
    .withZone(MdtStorage.SHANGHAI_ZONE)

private suspend fun <T> db(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private fun resolveMailIdentity(player: Player): TrustLevel.MailActorIdentity? =
    with(trustLevel) { resolveMailActorIdentity(player) }

private fun canManageMail(identity: TrustLevel.MailActorIdentity?): Boolean =
    identity != null && identity.trustLevelCode in setOf("3++", "4")

private fun isMailFeatureEnabledOrNotify(player: Player): Boolean {
    if (isDatabaseFeatureEnabled(DatabaseFeature.Mail)) return true
    player.sendMessage("[yellow]游戏内邮件功能已被管理员暂停。")
    return false
}

private fun plainPlayerDisplayName(player: Player): String =
    MenuV4Theme.stripColorMarkup(player.name).trim().ifBlank { "管理员" }.take(32)

private fun encodeSlotsJson(slots: Map<String, String>): String {
    if (slots.isEmpty()) return ""
    val map = ObjectMap<String, String>()
    slots.forEach { (k, v) ->
        if (k.isNotBlank() && v.isNotEmpty()) map.put(k, v)
    }
    return if (map.size == 0) "" else JsonIO.write(map)
}

@Suppress("UNCHECKED_CAST")
private fun decodeSlotsJson(raw: String): Map<String, String> {
    if (raw.isBlank()) return emptyMap()
    val parsed = runCatching { JsonIO.read(ObjectMap::class.java, raw) as? ObjectMap<Any?, Any?> }.getOrNull()
        ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (entry in parsed.entries()) {
        val key = entry.key?.toString()?.trim().orEmpty()
        val value = entry.value?.toString().orEmpty()
        if (key.isNotEmpty()) result[key] = value
    }
    return result
}

private enum class MailExpiryPreset(val code: String, val label: String, val hours: Long?) {
    PERMANENT("PERMANENT", "永久有效", null),
    HOURS_24("HOURS_24", "24小时", 24L),
    DAYS_3("DAYS_3", "3天", 72L),
    DAYS_7("DAYS_7", "7天", 7 * 24L),
    DAYS_30("DAYS_30", "30天", 30 * 24L),
    CUSTOM_DAYS("CUSTOM_DAYS", "自定义天数", null),
}

private data class MailTemplateSlotDef(
    val key: String,
    val label: String,
    val placeholder: String,
    val maxLength: Int = 800,
)

private data class MailTemplateDef(
    val key: String,
    val name: String,
    val summary: String,
    val defaultTitle: String,
    val mainSlot: MailTemplateSlotDef,
)

private val MAIL_TEMPLATES: List<MailTemplateDef> = listOf(
    MailTemplateDef(
        key = "server_cold_update_comp",
        name = "服务器冷启动更新补偿",
        summary = "适用于更新维护、重启或故障补偿通知",
        defaultTitle = "服务器冷启动更新补偿通知",
        mainSlot = MailTemplateSlotDef(
            key = "updateContent",
            label = "更新内容",
            placeholder = "请填写本次更新或维护的主要内容...",
            maxLength = 1200,
        ),
    ),
    MailTemplateDef(
        key = "maintenance_notice_comp",
        name = "活动与运营公告通知",
        summary = "适用于活动预告、阶段奖励或常规全服通知",
        defaultTitle = "服务器活动与奖励通知",
        mainSlot = MailTemplateSlotDef(
            key = "noticeContent",
            label = "通知内容",
            placeholder = "请填写公告正文或活动说明...",
            maxLength = 1200,
        ),
    ),
)

private val MAIL_TEMPLATE_MAP: Map<String, MailTemplateDef> = MAIL_TEMPLATES.associateBy { it.key }

private data class MailDraft(
    var templateKey: String?,
    var title: String,
    var freeBodySegments: MutableList<String> = mutableListOf(),
    var slots: MutableMap<String, String> = linkedMapOf(),
    var senderMode: String = "SERVER",
    var targetMode: String = "ALL",
    var selectedTargets: LinkedHashMap<String, String> = linkedMapOf(),
    var mdcAmount: Int = 0,
    var lotteryTickets: Int = 0,
    var expiryPreset: MailExpiryPreset = MailExpiryPreset.DAYS_7,
    var customExpiryDays: Int = 14,
    var backfillPolicy: String = "NONE",
) {
    fun buildRewards(): List<MdtStorage.MailRewardSpec> {
        val list = mutableListOf<MdtStorage.MailRewardSpec>()
        if (mdcAmount > 0) list += MdtStorage.MailRewardSpec("MDC", mdcAmount)
        if (lotteryTickets > 0) list += MdtStorage.MailRewardSpec("LOTTERY_TICKET", lotteryTickets)
        return list
    }

    fun resolveDeadline(baseTime: Instant = Instant.now()): Instant? = when (expiryPreset) {
        MailExpiryPreset.PERMANENT -> null
        MailExpiryPreset.CUSTOM_DAYS -> baseTime.plus(customExpiryDays.coerceIn(1, 365).toLong(), ChronoUnit.DAYS)
        else -> expiryPreset.hours?.let { baseTime.plus(it, ChronoUnit.HOURS) }
    }

    fun expirySummaryText(): String = when (expiryPreset) {
        MailExpiryPreset.PERMANENT -> "永久有效"
        MailExpiryPreset.CUSTOM_DAYS -> "发送后 ${customExpiryDays.coerceIn(1, 365)} 天内"
        else -> "发送后 ${expiryPreset.label}内"
    }

    fun freeBodyJoined(): String = freeBodySegments.joinToString("\n\n").trim()
}

private val mailDraftStore = ConcurrentHashMap<String, MailDraft>()

private fun defaultDraftFor(identity: TrustLevel.MailActorIdentity): MailDraft {
    val is4 = identity.trustLevelCode == "4"
    val tpl = MAIL_TEMPLATES.first()
    return MailDraft(
        templateKey = if (is4) null else tpl.key,
        title = if (is4) "" else tpl.defaultTitle,
        slots = linkedMapOf("compensationMode" to "AUTO"),
        senderMode = "SERVER",
        targetMode = "ALL",
        expiryPreset = MailExpiryPreset.DAYS_7,
        backfillPolicy = "NONE",
    )
}

private fun getOrCreateDraft(identity: TrustLevel.MailActorIdentity): MailDraft {
    val draft = mailDraftStore.computeIfAbsent(identity.subjectUid) { defaultDraftFor(identity) }
    if (identity.trustLevelCode != "4") {
        // 3++ 强制只能走模板模式和服务器署名，防止权限变化后草稿越权。
        if (draft.templateKey == null || draft.templateKey !in MAIL_TEMPLATE_MAP) {
            val tpl = MAIL_TEMPLATES.first()
            draft.templateKey = tpl.key
            if (draft.title.isBlank()) draft.title = tpl.defaultTitle
        }
        draft.senderMode = "SERVER"
    }
    return draft
}

private data class MailRewardValidationContext(
    val actor: TrustLevel.MailActorIdentity,
    val isAdmin4: Boolean,
    val remainingDailyMdc: Int,
    val remainingDailyTickets: Int,
)

private data class MailRewardClaimSummary(
    val grantedMdc: Int,
    val newMdcBalance: Int,
    val grantedTickets: Int,
)

private data class MailRewardHandler(
    val rewardType: String,
    val displayName: String,
    val formatLabel: (amount: Int, metaJson: String) -> String,
    val formatDeadlineNote: (amount: Int, claimDeadline: Instant?) -> String? = { _, _ -> null },
    val validate: (amount: Int, metaJson: String, ctx: MailRewardValidationContext) -> String?,
    val postClaimSync: (actor: TrustLevel.MailActorIdentity, mailId: Int, summary: MailRewardClaimSummary) -> Unit = { _, _, _ -> },
)

private val MAIL_REWARD_HANDLERS: List<MailRewardHandler> = listOf(
    MailRewardHandler(
        rewardType = "MDC",
        displayName = "MDC",
        formatLabel = { amount, _ -> "$amount MDC" },
        validate = { amount, _, ctx ->
            when {
                amount < 0 || amount > MdtStorage.DAILY_MAIL_MDC_LIMIT ->
                    "每人单人可领 MDC 必须在 0~${MdtStorage.DAILY_MAIL_MDC_LIMIT} 之间（按单人面额计，不乘人数）。"
                amount > ctx.remainingDailyMdc ->
                    "每人今日剩余 MDC 面额不足（剩余 ${ctx.remainingDailyMdc} / ${MdtStorage.DAILY_MAIL_MDC_LIMIT}，全服派发按单人面额扣减）。"
                else -> null
            }
        },
        postClaimSync = { actor, mailId, summary ->
            if (summary.grantedMdc > 0) {
                with(trustPoint) {
                    onMailMdcClaimed(actor.subjectUid, summary.grantedMdc, summary.newMdcBalance, mailId)
                }
            }
        },
    ),
    MailRewardHandler(
        rewardType = "LOTTERY_TICKET",
        displayName = "单抽免费券",
        formatLabel = { amount, _ -> "单抽免费券 x$amount" },
        formatDeadlineNote = { _, claimDeadline ->
            if (claimDeadline != null) "有效期同截止时间 (${MAIL_SHORT_TIME_FORMATTER.format(claimDeadline)})"
            else "永久有效"
        },
        validate = { amount, _, ctx ->
            if (!ctx.isAdmin4) {
                when {
                    amount < 0 || amount > MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT ->
                        "3++ 协管每人每天单人可领抽奖券上限为 ${MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT} 张。"
                    amount > ctx.remainingDailyTickets ->
                        "今日 3++ 抽奖券单人面额余量不足（剩余 ${ctx.remainingDailyTickets} / ${MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT} 张）。"
                    else -> null
                }
            } else if (amount < 0 || amount > MAIL_MAX_TICKET_AMOUNT) {
                "单抽免费券数量必须在 0~$MAIL_MAX_TICKET_AMOUNT 之间。"
            } else {
                null
            }
        },
    ),
)

private val MAIL_REWARD_HANDLER_MAP: Map<String, MailRewardHandler> =
    MAIL_REWARD_HANDLERS.associateBy { it.rewardType }

private val SUPPORTED_MAIL_REWARD_TYPES: Set<String> = MAIL_REWARD_HANDLER_MAP.keys

private data class MailExchangeAssetHandler(
    val assetType: String,
    val displayName: String,
    val maxPerExchange: Int,
    val postTransferSync: (
        fromUid: String,
        toUid: String,
        deltaFrom: Int,
        deltaTo: Int,
        fromAfter: Int,
        toAfter: Int,
        reasonTag: String,
    ) -> Unit = { _, _, _, _, _, _, _ -> },
)

private val MAIL_EXCHANGE_ASSET_HANDLERS: List<MailExchangeAssetHandler> = listOf(
    MailExchangeAssetHandler(
        assetType = "MDC",
        displayName = "MDC",
        maxPerExchange = 100_000,
        postTransferSync = { fromUid, toUid, deltaFrom, deltaTo, fromAfter, toAfter, reasonTag ->
            with(trustPoint) {
                if (deltaFrom != 0) onMailCurrentMdcSync(fromUid, deltaFrom, fromAfter, reasonTag)
                if (deltaTo != 0) onMailCurrentMdcSync(toUid, deltaTo, toAfter, reasonTag)
            }
        },
    ),
    MailExchangeAssetHandler(
        assetType = "LOTTERY_TICKET",
        displayName = "单抽免费券",
        maxPerExchange = 999,
    ),
)

private val MAIL_EXCHANGE_ASSET_HANDLER_MAP: Map<String, MailExchangeAssetHandler> =
    MAIL_EXCHANGE_ASSET_HANDLERS.associateBy { it.assetType }

private fun formatSingleReward(type: String, amount: Int, metaJson: String = ""): String =
    MAIL_REWARD_HANDLER_MAP[type.uppercase()]?.formatLabel?.invoke(amount, metaJson) ?: "$type x$amount"

private fun formatRewardsInline(rewards: List<MdtStorage.MailRewardSpec>): String {
    if (rewards.isEmpty()) return "无附加奖励"
    return rewards.joinToString("、") { formatSingleReward(it.rewardType, it.amount, it.metaJson) }
}

private fun formatRewardsBlock(rewards: List<MdtStorage.MailRewardSpec>, claimDeadline: Instant? = null): String {
    if (rewards.isEmpty()) return "[gray]• 无附加奖励[]"
    return rewards.joinToString("\n") { spec ->
        val handler = MAIL_REWARD_HANDLER_MAP[spec.rewardType.uppercase()]
        val label = handler?.formatLabel?.invoke(spec.amount, spec.metaJson) ?: "${spec.rewardType} x${spec.amount}"
        val deadlineNote = handler?.formatDeadlineNote?.invoke(spec.amount, claimDeadline)
        if (deadlineNote != null) "[gold]•[] [white]$label[] [gray]（$deadlineNote）[]"
        else "[gold]•[] [white]$label[]"
    }
}

private fun signatureText(senderName: String, senderMode: String): String {
    val cleanName = MenuV4Theme.stripColorMarkup(senderName).trim().ifBlank { "未知管理" }
    return if (senderMode.equals("ADMIN", ignoreCase = true)) {
        "管理员：$cleanName"
    } else {
        "服务器（管理：$cleanName）"
    }
}

private fun renderMailBody(
    rawBody: String,
    templateKey: String?,
    slots: Map<String, String>,
    rewards: List<MdtStorage.MailRewardSpec>,
    sentAt: Instant,
    senderName: String,
    senderMode: String,
    claimDeadline: Instant?,
    deadlineHint: String? = null,
): String {
    val tpl = templateKey?.let { MAIL_TEMPLATE_MAP[it] }
    val coreText = if (tpl != null) {
        val mainText = slots[tpl.mainSlot.key]?.trim().orEmpty().ifBlank { "（尚未填写${tpl.mainSlot.label}）" }
        val compMode = slots["compensationMode"] ?: "AUTO"
        val customComp = slots["customCompensation"]?.trim().orEmpty()
        buildString {
            append("[gold]【").append(tpl.name).append("】[]\n\n")
            append("[cyan]").append(tpl.mainSlot.label).append("：[]\n")
            append(MdtTextFormat.render(mainText)).append("\n\n")
            append("[cyan]补偿内容：[]\n")
            if (compMode == "CUSTOM" && customComp.isNotBlank()) {
                append(MdtTextFormat.render(customComp)).append("\n")
                append("[yellow]【系统核验真实附件清单】[]\n")
                append(formatRewardsBlock(rewards, claimDeadline))
            } else {
                append(formatRewardsBlock(rewards, claimDeadline))
            }
        }
    } else {
        val bodyRendered = MdtTextFormat.render(rawBody.ifBlank { "（尚未编写正文）" })
        buildString {
            append(bodyRendered)
            append("\n\n[cyan]附件清单：[]\n")
            append(formatRewardsBlock(rewards, claimDeadline))
        }
    }
    val deadlineText = deadlineHint
        ?: claimDeadline?.let { "截止至 ${MAIL_TIME_FORMATTER.format(it)} (Asia/Shanghai)" }
        ?: "永久有效"
    return buildString {
        append(coreText.trimEnd())
        append("\n\n[gray]────────────────────[]\n")
        append("[gray]领取期限：[]").append(deadlineText).append('\n')
        append("[gray]发送时间：[]").append(MAIL_TIME_FORMATTER.format(sentAt)).append(" (Asia/Shanghai)\n")
        append("[accent]署名：").append(signatureText(senderName, senderMode)).append("[]")
    }
}

private fun buildStorageBodySnapshot(draft: MailDraft): String {
    val tpl = draft.templateKey?.let { MAIL_TEMPLATE_MAP[it] }
    return if (tpl != null) {
        val mainText = draft.slots[tpl.mainSlot.key]?.trim().orEmpty()
        val compMode = draft.slots["compensationMode"] ?: "AUTO"
        val customComp = draft.slots["customCompensation"]?.trim().orEmpty()
        buildString {
            append("【").append(tpl.name).append("】\n")
            append(tpl.mainSlot.label).append("：\n").append(mainText).append('\n')
            append("补偿内容：\n")
            if (compMode == "CUSTOM" && customComp.isNotBlank()) {
                append(customComp).append('\n')
            }
            append("真实附件：").append(formatRewardsInline(draft.buildRewards()))
        }.take(4000)
    } else {
        draft.freeBodyJoined().take(4000)
    }
}

private fun splitRenderedPages(rendered: String, maxBytes: Int = MAIL_BODY_PAGE_BYTES): List<String> {
    val lines = rendered.split('\n')
    val pages = mutableListOf<String>()
    val current = StringBuilder()
    fun flush() {
        if (current.isNotEmpty()) {
            pages += current.toString().trimEnd()
            current.setLength(0)
        }
    }
    for (line in lines) {
        val lineBytes = line.toByteArray(Charsets.UTF_8).size
        val curBytes = current.toString().toByteArray(Charsets.UTF_8).size
        if (current.isNotEmpty() && curBytes + 1 + lineBytes > maxBytes) {
            flush()
        }
        if (current.isNotEmpty()) current.append('\n')
        current.append(line)
    }
    flush()
    return pages.ifEmpty { listOf("[gray]暂无内容") }
}

private fun compactText(raw: String, limit: Int): String {
    val clean = MenuV4Theme.stripColorMarkup(raw).replace('\n', ' ').replace('\r', ' ').trim()
    return if (clean.length <= limit) clean else clean.take(limit) + "..."
}

private suspend fun askMailText(
    player: Player,
    promptTitle: String,
    message: String,
    default: String = "",
    limit: Int = 800,
    isNumeric: Boolean = false,
): String? = with(textInput) {
    textInput(
        player = player,
        title = promptTitle,
        message = message,
        default = default,
        lengthLimit = limit,
        isNumeric = isNumeric,
        timeoutMillis = MAIL_INPUT_TIMEOUT_MILLIS,
    )
}?.trim()

private fun onlineEligibleStaffUids(): List<String> =
    Groups.player.mapNotNull { online ->
        val id = resolveMailIdentity(online)
        if (id != null && id.isStaffTemp) id.subjectUid else null
    }.distinct()

private fun mailStatusBadge(mail: MdtStorage.MailMessageRecord, now: Instant = Instant.now()): Pair<String, String> {
    val deadline = mail.claimDeadline
    return when {
        mail.status == "RECALLED" -> "已撤回" to MenuV4Theme.WARNING
        mail.status == "DISPATCHING" -> "派发中" to MenuV4Theme.INFO
        mail.status == "FAILED" -> "已作废" to MenuV4Theme.TEXT_MUTED
        deadline != null && !deadline.isAfter(now) -> "已过期" to MenuV4Theme.TEXT_MUTED
        mail.status == "ACTIVE" -> "生效中" to MenuV4Theme.SUCCESS
        else -> mail.status to MenuV4Theme.TEXT_SECONDARY
    }
}

private fun UiContainerScope.responsiveDetailPane(
    tallHeight: Float = 260f,
    shortHeight: Float = 140f,
    content: UiContainerScope.() -> Unit,
) {
    condition("height >= 640", cell = { growX() }) {
        pane(style = "smallPane", align = "top", cell = { growX(); height(tallHeight) }) {
            content()
        }
    }
    condition("height < 640", cell = { growX() }) {
        pane(style = "smallPane", align = "top", cell = { growX(); height(shortHeight) }) {
            content()
        }
    }
}

private fun validateDraftForSend(
    draft: MailDraft,
    identity: TrustLevel.MailActorIdentity,
    remainingDailyMdc: Int,
    remainingDailyTickets: Int,
): String? {
    val tpl = draft.templateKey?.let { MAIL_TEMPLATE_MAP[it] }
    if (identity.trustLevelCode != "4" && tpl == null) {
        return "3++ 管理员只能使用预设模板发送邮件。"
    }
    if (draft.title.trim().isBlank()) {
        return "请先填写邮件标题。"
    }
    if (tpl != null) {
        if (draft.slots[tpl.mainSlot.key]?.trim().isNullOrBlank()) {
            return "请先填写模板槽位「${tpl.mainSlot.label}」。"
        }
    } else if (draft.freeBodyJoined().isBlank()) {
        return "请先编写邮件正文。"
    }
    if (draft.targetMode == "SELECTED" && draft.selectedTargets.isEmpty()) {
        return "当前为指定发送模式，请至少添加 1 位有效收件人。"
    }
    if (draft.backfillPolicy == "ALLOWED" && draft.expiryPreset == MailExpiryPreset.PERMANENT) {
        return "允许登录补发与永久有效硬性互斥，请先关闭补发或设定截止期限。"
    }
    if (draft.mdcAmount < 0 || draft.lotteryTickets < 0) {
        return "奖励数量不能为负数。"
    }
    val validationCtx = MailRewardValidationContext(
        actor = identity,
        isAdmin4 = identity.trustLevelCode == "4",
        remainingDailyMdc = remainingDailyMdc,
        remainingDailyTickets = remainingDailyTickets,
    )
    for (spec in draft.buildRewards()) {
        val handler = MAIL_REWARD_HANDLER_MAP[spec.rewardType.uppercase()]
            ?: return "包含未注册的奖励类型：${spec.rewardType}"
        handler.validate(spec.amount, spec.metaJson, validationCtx)?.let { return it }
    }
    return null
}

private suspend fun openMailRootMenu(player: Player, preferAdmin: Boolean = false) {
    if (!isMailFeatureEnabledOrNotify(player)) return
    val identity = resolveMailIdentity(player)
    if (identity == null) {
        player.sendMessage("[yellow]请先注册并登录账号后再使用游戏内邮件功能（输入 /register 或 /login）。")
        return
    }
    if (preferAdmin) {
        if (!canManageMail(identity)) {
            player.sendMessage("[red]权限不足：仅 3++ 协管、4 级或通过双因子核验的管理员可访问邮件管理。")
            return
        }
        openMailAdminHome(player)
        return
    }
    openPlayerInbox(player)
}

private fun playerInboxBadge(
    item: MdtStorage.MailInboxItemRecord,
    now: Instant = Instant.now(),
): Triple<String, String, Boolean> {
    val m = item.mail
    val deadline = m.claimDeadline
    val expired = deadline != null && !deadline.isAfter(now)
    return when {
        item.status == "CLAIMED" -> Triple("已领取", MenuV4Theme.TEXT_MUTED, false)
        m.status == "RECALLED" -> Triple("已撤回", MenuV4Theme.WARNING, false)
        expired || item.status == "EXPIRED" -> Triple("已过期", MenuV4Theme.TEXT_MUTED, false)
        m.status == "ACTIVE" && item.status == "UNCLAIMED" -> {
            if (item.readAt == null) Triple("未读可领", MenuV4Theme.SUCCESS, true)
            else Triple("待领取", MenuV4Theme.ACCENT, true)
        }
        else -> Triple(item.status, MenuV4Theme.TEXT_SECONDARY, false)
    }
}

private suspend fun openPlayerInbox(player: Player, initialFilter: String = "ALL", initialPage: Int = 1) {
    if (!isMailFeatureEnabledOrNotify(player)) return
    val identity = resolveMailIdentity(player)
    if (identity == null) {
        player.sendMessage("[yellow]请先注册并登录账号后再使用游戏内邮件功能（输入 /register 或 /login）。")
        return
    }
    val actor = identity
    val isManager = canManageMail(actor)

    MenuV4(player, layer = MenuV4Layer.MAIN) {
        val selfMenu = this
        var filter by state(initialFilter)
        var page by state(initialPage.coerceAtLeast(1))
        val stats = db { MdtStorage.getPlayerInboxStats(actor.subjectUid) }
        val ticketSummary = db { MdtStorage.getMailTicketSummary(actor.subjectUid) }
        var listData = db { MdtStorage.listPlayerInboxPaged(actor.subjectUid, filter, (page - 1) * MAIL_INBOX_PAGE_SIZE, MAIL_INBOX_PAGE_SIZE) }
        val total = listData.second
        val totalPages = ((total + MAIL_INBOX_PAGE_SIZE - 1) / MAIL_INBOX_PAGE_SIZE).coerceAtLeast(1)
        if (page > totalPages) {
            page = totalPages
            listData = db { MdtStorage.listPlayerInboxPaged(actor.subjectUid, filter, (page - 1) * MAIL_INBOX_PAGE_SIZE, MAIL_INBOX_PAGE_SIZE) }
        }
        val items = listData.first
        val mdcBalance = with(trustPoint) { getCachedMailMdcPoints(actor.subjectUid) }

        title = "我的游戏收件箱"

        ui {
            val openAdminAct = if (isManager) action("mail_open_admin") {
                MenuNav.push(player, "我的收件箱") { openPlayerInbox(player, filter, page) }
                selfMenu.close()
                openMailAdminHome(player)
            } else null
            val refreshAct = action("inbox_refresh") { selfMenu.refresh() }
            val prevAct = action("inbox_prev") {
                page = (page - 1).coerceAtLeast(1)
                selfMenu.refresh()
            }
            val nextAct = action("inbox_next") {
                page = (page + 1).coerceAtMost(totalPages)
                selfMenu.refresh()
            }
            val openMailActs = items.associate { item ->
                item.mail.id to action("inbox_open_${item.mail.id}") {
                    openPlayerMailDetailModal(player, actor, item.mail.id)
                    selfMenu.refresh()
                }
            }

            val chips = listOf(
                MenuV4Chip("ALL", "全部 (${stats.totalCount})", "list"),
                MenuV4Chip("CLAIMABLE", "可领取 (${stats.claimableCount})", "star"),
                MenuV4Chip("CLAIMED", "已领取", "ok"),
            )

            pane(style = "smallPane", align = "top", cell = { grow() }) {
                responsiveListColumn(
                    desktopWidth = MAIL_COL_DESKTOP,
                    mediumWidth = null,
                    compactWidth = MAIL_COL_COMPACT,
                    desktopBp = MAIL_COL_BP,
                ) { _ ->
                    breadcrumbBar(
                        currentTitle = "我的收件箱",
                        rightContent = {
                            if (openAdminAct != null) {
                                iconTextButton(
                                    text = "管理中心",
                                    icon = "admin",
                                    iconSize = 18f,
                                    iconColor = MenuV4Theme.ACCENT,
                                    style = "flatBordert",
                                    action = openAdminAct,
                                    cell = { height(36f); padRight(4f) },
                                )
                            }
                            iconTextButton(
                                text = "刷新",
                                icon = "refresh",
                                iconSize = 18f,
                                style = "flatBordert",
                                action = refreshAct,
                                cell = { height(36f) },
                            )
                        },
                    )
                    row()
                    sectionHeader(
                        title = "[gold]我的游戏内邮件[]",
                        subtitle = if (actor.isStaffTemp) "双因子临时主体收件箱，注册绑定正式账号后将自动迁入"
                        else "查收系统更新通知、维护补偿与活动奖励",
                        rightContent = {
                            pillTag(
                                text = if (actor.isStaffTemp) "双因子(${actor.trustLevelCode})" else "正式账号",
                                accentBarColor = MenuV4Theme.trustTierColor(actor.trustLevelCode),
                            )
                        },
                    )
                    row()
                    table(cell = { growX(); padTop(4f); padBottom(6f) }) {
                        defaults { growX(); uniformX(); pad(3f) }
                        kpiTile(
                            caption = "待领取/查收",
                            valueMarkup = if (stats.claimableCount > 0) "[green]${stats.claimableCount}[] 封" else "[gray]0[] 封",
                            accentColor = if (stats.claimableCount > 0) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_MUTED,
                            icon = "star",
                        )
                        kpiTile(
                            caption = "邮件总数",
                            valueMarkup = "[cyan]${stats.totalCount}[] 封",
                            accentColor = MenuV4Theme.INFO,
                            icon = "box",
                        )
                        kpiTile(
                            caption = "当前 MDC 余额",
                            valueMarkup = "[gold]$mdcBalance[]",
                            accentColor = MenuV4Theme.ACCENT,
                            icon = "ok",
                        )
                    }
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 6f, cell = { growX(); padBottom(6f) }) {
                        val ticketHintText = if (ticketSummary.availableCount > 0) {
                            val expiryPart = ticketSummary.earliestExpiresAt?.let {
                                " · 最早 ${MAIL_SHORT_TIME_FORMATTER.format(it)} 失效"
                            } ?: " · 永久有效"
                            "[cyan]可用邮件抽奖券：[][green]${ticketSummary.availableCount} 张[] [gray](共 ${ticketSummary.lotCount} 批$expiryPart，/lottery 自动优先核销)[]"
                        } else {
                            "[cyan]可用邮件抽奖券：[][gray]0 张（领券后在 /lottery 自动按最早到期顺序优先核销）[]"
                        }
                        label(text = ticketHintText, align = "left", wrap = true, cell = { growX() })
                    }
                    row()
                    filterChipBar(
                        chips = chips,
                        selectedKeys = setOf(filter),
                        idPrefix = "inbox_filter_",
                        onSelect = { key, _ ->
                            filter = key
                            page = 1
                            selfMenu.refresh()
                        },
                    )
                    row()
                    if (items.isEmpty()) {
                        emptyState(
                            message = when (filter) {
                                "CLAIMABLE" -> MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前没有待领取的邮件")
                                "CLAIMED" -> MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "暂无已领取的历史邮件")
                                else -> MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "收件箱空空如也")
                            },
                            icon = "box",
                        )
                    } else {
                        items.forEachIndexed { idx, item ->
                            if (idx > 0) row()
                            val m = item.mail
                            val (badgeText, badgeColor, _) = playerInboxBadge(item)
                            val rewardDesc = formatRewardsInline(
                                m.rewards.map { MdtStorage.MailRewardSpec(it.rewardType, it.amount, it.metaJson) }
                            )
                            buttonTable(
                                style = MenuV4Theme.SURFACE_CARD,
                                margin = 10f,
                                action = openMailActs[m.id],
                                cell = { growX(); padBottom(4f) },
                            ) {
                                table(align = "left", cell = { growX() }) {
                                    table(align = "left", cell = { growX(); padBottom(2f) }) {
                                        monoLabel("#${m.id}", color = MenuV4Theme.ACCENT, cell = { padRight(6f) })
                                        label("[white]${compactText(m.title, 26)}[]", align = "left", wrap = true, cell = { growX() })
                                        pillTag(badgeText, accentBarColor = badgeColor, cell = { padLeft(6f) })
                                    }
                                    row()
                                    label(
                                        text = MenuV4Theme.tint(
                                            MenuV4Theme.TEXT_SECONDARY,
                                            "${signatureText(m.senderName, m.senderMode)} · ${MAIL_SHORT_TIME_FORMATTER.format(m.sentAt)} · $rewardDesc"
                                        ),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                }
                            }
                        }
                        row()
                        pagerBar(page = page, totalPages = totalPages, onPrev = prevAct, onNext = nextAct, extraText = "共 $total 封")
                    }
                }
            }
        }
    }.send().awaitWithTimeout(MAIL_MENU_TIMEOUT_MILLIS.milliseconds)
}

private suspend fun openPlayerMailDetailModal(
    player: Player,
    actor: TrustLevel.MailActorIdentity,
    mailId: Int,
) {
    db { MdtStorage.markMailRead(mailId, actor.subjectUid) }

    MenuV4.openModal(player, title = "邮件详情 #$mailId") {
        val selfModal = this
        var page by state(1)
        val item = db { MdtStorage.getPlayerInboxItem(mailId, actor.subjectUid) }

        ui {
            val prevAct = action("pmail_prev") {
                page = (page - 1).coerceAtLeast(1)
                selfModal.refresh()
            }
            val nextAct = action("pmail_next") {
                page += 1
                selfModal.refresh()
            }
            val claimAct = action("pmail_claim") {
                if (!isMailFeatureEnabledOrNotify(player)) return@action
                val res = db {
                    MdtStorage.claimMail(
                        mailId = mailId,
                        recipientUid = actor.subjectUid,
                        actorName = plainPlayerDisplayName(player),
                        supportedRewardTypes = SUPPORTED_MAIL_REWARD_TYPES,
                    )
                }
                if (res.success) {
                    val claimSummary = MailRewardClaimSummary(
                        grantedMdc = res.grantedMdc,
                        newMdcBalance = res.newMdcBalance,
                        grantedTickets = res.grantedTickets,
                    )
                    val claimedTypes = item?.mail?.rewards
                        ?.map { it.rewardType.uppercase() }
                        ?.distinct()
                        .orEmpty()
                    claimedTypes.forEach { rewardType ->
                        MAIL_REWARD_HANDLER_MAP[rewardType]?.postClaimSync?.invoke(actor, mailId, claimSummary)
                    }
                    MenuV4Toast.info(player, res.message, 4f)
                } else {
                    MenuV4Toast.warn(player, '!', res.message)
                }
                selfModal.refresh()
            }
            val hideAct = action("pmail_hide") {
                val ok = MenuV4.confirm(
                    player = player,
                    title = "移出收件箱",
                    message = "确认从你的收件箱列表中移除此邮件？（仅隐藏你的收件视图）",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.WARNING, "确认移除"),
                )
                if (!ok) return@action
                val removed = db { MdtStorage.hideExpiredOrClaimedRecipientMail(mailId, actor.subjectUid) }
                if (removed) {
                    MenuV4Toast.info(player, "已从收件箱移除", 2.5f)
                    selfModal.close()
                } else {
                    MenuV4Toast.warn(player, '!', "当前状态不可移除（请先领取有效奖励）")
                }
            }
            val closeAct = action("pmail_close") { selfModal.close() }

            if (item == null) {
                responsiveModal(desktopWidth = 480f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, margin = 14f) {
                    emptyState("邮件不存在或已被移除")
                }
                return@ui
            }

            val m = item.mail
            val (badgeText, badgeColor, claimable) = playerInboxBadge(item)
            val rewards = m.rewards.map { MdtStorage.MailRewardSpec(it.rewardType, it.amount, it.metaJson) }
            val rendered = renderMailBody(
                rawBody = m.body,
                templateKey = m.templateKey,
                slots = decodeSlotsJson(m.slotsJson),
                rewards = rewards,
                sentAt = m.sentAt,
                senderName = m.senderName,
                senderMode = m.senderMode,
                claimDeadline = m.claimDeadline,
            )
            val pages = splitRenderedPages(rendered)
            val safePage = page.coerceIn(1, pages.size)

            responsiveModal(desktopWidth = 640f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, margin = 14f) {
                table(cell = { growX(); padBottom(4f) }) {
                    label("[gold]${m.title}[]", align = "left", wrap = true, cell = { growX() })
                    pillTag(badgeText, accentBarColor = badgeColor, cell = { padLeft(6f) })
                }
                if (m.status == "RECALLED" && item.status == "UNCLAIMED") {
                    row()
                    label("[yellow]该邮件已被管理员撤回，未领取奖励已阻断。[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                } else if (badgeText == "已过期") {
                    row()
                    label("[gray]该邮件已超过领取截止时间，奖励已失效。[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                } else if (item.status == "CLAIMED") {
                    row()
                    val claimedTime = item.claimedAt?.let { MAIL_TIME_FORMATTER.format(it) } ?: ""
                    label("[green]已于 $claimedTime 领取到账[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                }
                row()
                responsiveDetailPane {
                    table(align = "top", cell = { growX(); pad(6f) }) {
                        label(pages[safePage - 1], align = "left", wrap = true, cell = { growX() })
                    }
                }
                if (pages.size > 1) {
                    row()
                    pagerBar(page = safePage, totalPages = pages.size, onPrev = prevAct, onNext = nextAct, cell = { growX(); padTop(4f) })
                }
                row()
                table(cell = { growX(); padTop(6f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); growX(); uniformX() }
                    if (claimable) {
                        val claimBtnLabel = if (rewards.isNotEmpty()) "[green]领取奖励[]" else "[cyan]确认已阅[]"
                        iconTextButton(claimBtnLabel, icon = "ok", iconSize = 18f, iconColor = MenuV4Theme.SUCCESS, style = "flatBordert", action = claimAct)
                    } else {
                        iconTextButton("移出收件箱", icon = "trash", iconSize = 18f, iconColor = MenuV4Theme.WARNING, style = "flatBordert", action = hideAct)
                    }
                    iconTextButton("收起", icon = "left", iconSize = 18f, style = "flatBordert", action = closeAct)
                }
            }
        }
    }
}

private suspend fun openMailAdminHome(player: Player) {
    if (!isMailFeatureEnabledOrNotify(player)) return
    val identity = resolveMailIdentity(player)
    if (!canManageMail(identity)) {
        player.sendMessage("[red]权限不足：仅 3++ 协管、4 级或通过双因子核验的管理员可访问邮件管理。")
        return
    }
    val actor = identity!!

    MenuV4(player, layer = MenuV4Layer.MAIN) {
        val selfMenu = this
        val usedToday = db { MdtStorage.getDailyMailMdcUsed(actor.subjectUid) }
        val remainingToday = (MdtStorage.DAILY_MAIL_MDC_LIMIT - usedToday).coerceAtLeast(0)
        val usedTicketsToday = if (actor.trustLevelCode == "4") 0 else db { MdtStorage.getDailyMailTicketsUsed(actor.subjectUid) }
        val remainingTicketsToday = (MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT - usedTicketsToday).coerceAtLeast(0)
        val sentPreview = db { MdtStorage.listAdminMailsPaged(if (actor.trustLevelCode == "4") null else actor.subjectUid, 0, 1) }
        val draft = getOrCreateDraft(actor)

        title = "游戏内邮件管理"

        ui {
            val composeAct = action("mail_admin_compose") {
                MenuNav.push(player, "邮件管理") { openMailAdminHome(player) }
                selfMenu.close()
                openMailComposer(player)
            }
            val sentListAct = action("mail_admin_history") {
                MenuNav.push(player, "邮件管理") { openMailAdminHome(player) }
                selfMenu.close()
                openAdminSentList(player)
            }
            val inboxAct = action("mail_open_inbox") {
                MenuNav.push(player, "邮件管理") { openMailAdminHome(player) }
                selfMenu.close()
                openPlayerInbox(player)
            }

            pane(style = "smallPane", align = "top", cell = { grow() }) {
                responsiveListColumn(
                    desktopWidth = MAIL_COL_DESKTOP,
                    mediumWidth = null,
                    compactWidth = MAIL_COL_COMPACT,
                    desktopBp = MAIL_COL_BP,
                ) { _ ->
                    breadcrumbBar("邮件管理")
                    row()
                    sectionHeader(
                        title = "[gold]游戏内邮件管理中心[]",
                        subtitle = if (actor.trustLevelCode == "4") {
                            "4 级全局权限：自由/模板发信与全服撤回 · 单人面额上限 ${MdtStorage.DAILY_MAIL_MDC_LIMIT} MDC/日"
                        } else {
                            "3++ 模板发信与本人撤回 · 每人今日上限 500 MDC + 券余 $remainingTicketsToday/${MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT} 张"
                        },
                        rightContent = {
                            pillTag(
                                text = if (actor.isStaffTemp) "双因子(${actor.trustLevelCode})" else "等级 ${actor.trustLevelCode}",
                                accentBarColor = MenuV4Theme.trustTierColor(actor.trustLevelCode),
                            )
                        },
                    )
                    row()
                    table(cell = { growX(); padTop(4f); padBottom(6f) }) {
                        defaults { growX(); uniformX(); pad(3f) }
                        kpiTile(
                            caption = "每人今日已发 MDC",
                            valueMarkup = "[gold]$usedToday[] / ${MdtStorage.DAILY_MAIL_MDC_LIMIT}",
                            accentColor = MenuV4Theme.ACCENT,
                            icon = "star",
                        )
                        kpiTile(
                            caption = "每人今日剩余 MDC",
                            valueMarkup = if (remainingToday > 0) "[green]$remainingToday[]" else "[red]0[]",
                            accentColor = if (remainingToday > 0) MenuV4Theme.SUCCESS else MenuV4Theme.DANGER,
                            icon = "ok",
                        )
                        kpiTile(
                            caption = if (actor.trustLevelCode == "4") "全服已发邮件" else "本人已发邮件",
                            valueMarkup = "[cyan]${sentPreview.second}[] 封",
                            accentColor = MenuV4Theme.INFO,
                            icon = "list",
                        )
                    }
                    row()
                    accentGroupHeading("核心操作", accentColor = MenuV4Theme.ACCENT)
                    row()
                    actionRow(
                        title = "[gold]新建并发送邮件[]",
                        subtitle = if (draft.title.isNotBlank()) "当前草稿：${compactText(draft.title, 22)}（${draft.expirySummaryText()}）"
                        else "支持全服/指定发送、模板/自由编辑、MDC 与单抽券奖励配置",
                        icon = "edit",
                        iconColor = MenuV4Theme.ACCENT,
                        trailing = if (actor.trustLevelCode == "4") "[cyan]自由/模板[]" else "[gold]模板模式[]",
                        action = composeAct,
                    )
                    row()
                    actionRow(
                        title = "已发邮件管理与撤回",
                        subtitle = if (actor.trustLevelCode == "4") "查看全部管理员发信明细、领取进度及管理撤回"
                        else "查看本人已发邮件的领取人数统计及撤回操作",
                        icon = "list",
                        iconColor = MenuV4Theme.INFO,
                        trailing = "[white]${sentPreview.second} 封[]",
                        action = sentListAct,
                    )
                    row()
                    actionRow(
                        title = "我的个人收件箱",
                        subtitle = "查看个人收到的全服通知、补偿邮件并领取奖励",
                        icon = "box",
                        iconColor = MenuV4Theme.SUCCESS,
                        trailing = "[green]进入[]",
                        action = inboxAct,
                    )
                }
            }
        }
    }.send().awaitWithTimeout(MAIL_MENU_TIMEOUT_MILLIS.milliseconds)
}

private suspend fun openMailComposer(player: Player) {
    if (!isMailFeatureEnabledOrNotify(player)) return
    val identity = resolveMailIdentity(player)
    if (!canManageMail(identity)) {
        player.sendMessage("[red]权限不足：无权新建邮件。")
        return
    }
    val actor = identity!!
    val isAdmin4 = actor.trustLevelCode == "4"
    val draft = getOrCreateDraft(actor)

    MenuV4(player, layer = MenuV4Layer.MAIN) {
        val selfMenu = this
        val remainingDailyMdc = db { MdtStorage.getDailyMailMdcRemaining(actor.subjectUid) }
        val remainingDailyTickets = if (isAdmin4) {
            MAIL_MAX_TICKET_AMOUNT
        } else {
            db { MdtStorage.getDailyMailTicketsRemaining(actor.subjectUid) }
        }
        val activeTpl = draft.templateKey?.let { MAIL_TEMPLATE_MAP[it] }
        val senderDisplay = plainPlayerDisplayName(player)
        val rewards = draft.buildRewards()

        title = "编辑邮件草稿"

        ui {
            val pickModeAct = action("draft_pick_mode") {
                openTemplateAndModeModal(player, actor, draft)
                selfMenu.refresh()
            }
            val editTitleAct = action("draft_edit_title") {
                val input = askMailText(
                    player,
                    promptTitle = "设置邮件标题",
                    message = "请输入邮件标题（最多 $MAIL_MAX_TITLE_LENGTH 字）",
                    default = draft.title,
                    limit = MAIL_MAX_TITLE_LENGTH,
                )
                if (input != null) {
                    draft.title = input.replace('\n', ' ').trim().take(MAIL_MAX_TITLE_LENGTH)
                }
                selfMenu.refresh()
            }
            val editSlotAct = action("draft_edit_slot") {
                val tpl = activeTpl ?: return@action
                val cur = draft.slots[tpl.mainSlot.key].orEmpty()
                val input = askMailText(
                    player,
                    promptTitle = "填写${tpl.mainSlot.label}",
                    message = "${tpl.mainSlot.placeholder}\n可用 \\n 或 | 换行；留空取消。",
                    default = cur,
                    limit = tpl.mainSlot.maxLength,
                )
                if (!input.isNullOrBlank()) {
                    draft.slots[tpl.mainSlot.key] = MdtTextFormat.normalizeMultilineInput(input)
                }
                selfMenu.refresh()
            }
            val toggleCompModeAct = action("draft_toggle_comp_mode") {
                val cur = draft.slots["compensationMode"] ?: "AUTO"
                if (cur == "AUTO") {
                    draft.slots["compensationMode"] = "CUSTOM"
                    MenuV4Toast.info(player, "已切换为手写补偿说明（界面仍强制附带真实附件清单）", 3.5f)
                } else {
                    draft.slots["compensationMode"] = "AUTO"
                    MenuV4Toast.info(player, "已切换为按真实附件自动生成补偿清单", 3f)
                }
                selfMenu.refresh()
            }
            val editCustomCompAct = action("draft_edit_custom_comp") {
                val cur = draft.slots["customCompensation"].orEmpty()
                val input = askMailText(
                    player,
                    promptTitle = "手写补偿内容说明",
                    message = "说明文字将展示在真实附件清单上方，请务必与实际奖励一致。",
                    default = cur,
                    limit = 400,
                )
                if (input != null) {
                    draft.slots["customCompensation"] = MdtTextFormat.normalizeMultilineInput(input)
                }
                selfMenu.refresh()
            }
            val setFreeBodyAct = action("draft_set_free_body") {
                if (!isAdmin4) return@action
                val input = askMailText(
                    player,
                    promptTitle = "编写邮件正文（覆盖）",
                    message = "支持轻量格式（# 标题、**重点**、\\n 或 | 换行）。\n如文本较长，保存后可继续使用「分段追加正文」。",
                    default = draft.freeBodyJoined(),
                    limit = 1200,
                )
                if (!input.isNullOrBlank()) {
                    draft.freeBodySegments.clear()
                    draft.freeBodySegments += MdtTextFormat.normalizeMultilineInput(input)
                }
                selfMenu.refresh()
            }
            val appendFreeBodyAct = action("draft_append_free_body") {
                if (!isAdmin4) return@action
                val input = askMailText(
                    player,
                    promptTitle = "分段追加邮件正文",
                    message = "当前共 ${draft.freeBodySegments.size} 段（${draft.freeBodyJoined().length}/$MAIL_MAX_BODY_LENGTH 字）。\n输入将自动追加到正文末尾：",
                    default = "",
                    limit = 1000,
                )
                if (!input.isNullOrBlank()) {
                    val normalized = MdtTextFormat.normalizeMultilineInput(input)
                    val projected = (draft.freeBodyJoined() + "\n\n" + normalized).length
                    if (projected > MAIL_MAX_BODY_LENGTH) {
                        MenuV4Toast.warn(player, '!', "追加后超出正文上限 $MAIL_MAX_BODY_LENGTH 字")
                    } else {
                        draft.freeBodySegments += normalized
                    }
                }
                selfMenu.refresh()
            }
            val undoFreeSegmentAct = action("draft_undo_segment") {
                if (draft.freeBodySegments.isNotEmpty()) {
                    draft.freeBodySegments.removeAt(draft.freeBodySegments.lastIndex)
                    MenuV4Toast.info(player, "已撤销最后一段正文", 2.5f)
                }
                selfMenu.refresh()
            }
            val setMdcAct = action("draft_set_mdc") {
                val input = askMailText(
                    player,
                    promptTitle = "设置每人单人 MDC 面额",
                    message = "输入每人可领 MDC（0~$remainingDailyMdc；按单人面额计扣，全服不乘人数，每日上限 ${MdtStorage.DAILY_MAIL_MDC_LIMIT}）",
                    default = draft.mdcAmount.toString(),
                    limit = 6,
                    isNumeric = true,
                )
                val parsed = input?.toIntOrNull()
                if (parsed != null) {
                    when {
                        parsed < 0 -> MenuV4Toast.warn(player, '!', "MDC 不能为负数")
                        parsed > remainingDailyMdc -> MenuV4Toast.warn(player, '!', "超出每人今日剩余 MDC 面额 $remainingDailyMdc")
                        else -> draft.mdcAmount = parsed
                    }
                }
                selfMenu.refresh()
            }
            val setTicketAct = action("draft_set_tickets") {
                val maxAllowedTickets = if (isAdmin4) MAIL_MAX_TICKET_AMOUNT else remainingDailyTickets
                val input = askMailText(
                    player,
                    promptTitle = "设置单抽免费券数量",
                    message = if (isAdmin4) {
                        "输入每人可领单抽免费券数量（0~$MAIL_MAX_TICKET_AMOUNT 张，4 级不限每日张数）"
                    } else {
                        "输入每人可领单抽免费券数量（0~$maxAllowedTickets 张；3++ 每人今日单人面额上限 ${MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT} 张）"
                    },
                    default = draft.lotteryTickets.toString(),
                    limit = 4,
                    isNumeric = true,
                )
                val parsed = input?.toIntOrNull()
                if (parsed != null) {
                    if (parsed !in 0..maxAllowedTickets) {
                        MenuV4Toast.warn(player, '!', "当前单人抽奖券数量需在 0~$maxAllowedTickets 之间")
                    } else {
                        draft.lotteryTickets = parsed
                    }
                }
                selfMenu.refresh()
            }
            val toggleTargetModeAct = action("draft_toggle_target") {
                if (draft.targetMode == "ALL") {
                    draft.targetMode = "SELECTED"
                    openTargetPickerModal(player, draft)
                } else {
                    draft.targetMode = "ALL"
                }
                selfMenu.refresh()
            }
            val manageTargetsAct = action("draft_manage_targets") {
                openTargetPickerModal(player, draft)
                selfMenu.refresh()
            }
            val pickExpiryAct = action("draft_pick_expiry") {
                openExpiryPickerModal(player, draft)
                selfMenu.refresh()
            }
            val toggleBackfillAct = action("draft_toggle_backfill") {
                if (draft.backfillPolicy == "NONE") {
                    if (draft.expiryPreset == MailExpiryPreset.PERMANENT) {
                        MenuV4Toast.warn(player, '!', "硬性互斥：永久有效邮件不可开启登录补发，请先设置有效期！")
                    } else {
                        draft.backfillPolicy = "ALLOWED"
                        MenuV4Toast.info(player, "已开启：截止前新注册账号登录将自动补发", 3f)
                    }
                } else {
                    draft.backfillPolicy = "NONE"
                    MenuV4Toast.info(player, "已设为不补发（仅发信时已存在账号可收件）", 3f)
                }
                selfMenu.refresh()
            }
            val toggleSenderModeAct = action("draft_toggle_sender_mode") {
                if (!isAdmin4) return@action
                draft.senderMode = if (draft.senderMode == "SERVER") "ADMIN" else "SERVER"
                selfMenu.refresh()
            }
            val resetDraftAct = action("draft_reset") {
                val ok = MenuV4.confirm(
                    player = player,
                    title = "重置草稿",
                    message = "确认清空当前正在编辑的邮件草稿并恢复默认设置？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.WARNING, "确认重置"),
                )
                if (ok) {
                    mailDraftStore[actor.subjectUid] = defaultDraftFor(actor)
                }
                selfMenu.refresh()
            }
            val previewSendAct = action("draft_preview_send") {
                val error = validateDraftForSend(draft, actor, remainingDailyMdc, remainingDailyTickets)
                if (error != null) {
                    MenuV4Toast.warn(player, '!', error)
                    return@action
                }
                val sentMailId = openComposePreviewModal(
                    player = player,
                    actor = actor,
                    draft = draft,
                    senderDisplay = senderDisplay,
                    remainingDailyMdc = remainingDailyMdc,
                    remainingDailyTickets = remainingDailyTickets,
                )
                if (sentMailId != null) {
                    mailDraftStore.remove(actor.subjectUid)
                    selfMenu.close()
                    openAdminMailDetailById(player, sentMailId)
                    return@action
                }
                selfMenu.refresh()
            }

            pane(style = "smallPane", align = "top", cell = { grow() }) {
                responsiveListColumn(
                    desktopWidth = MAIL_COL_DESKTOP,
                    mediumWidth = null,
                    compactWidth = MAIL_COL_COMPACT,
                    desktopBp = MAIL_COL_BP,
                ) { _ ->
                    breadcrumbBar(
                        currentTitle = "编辑邮件",
                        rightContent = {
                            pillTag(
                                text = if (isAdmin4) {
                                    "每人今日余: $remainingDailyMdc/${MdtStorage.DAILY_MAIL_MDC_LIMIT} MDC"
                                } else {
                                    "每人今日余: $remainingDailyMdc/500 MDC · ${remainingDailyTickets}/${MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT}券"
                                },
                                accentBarColor = MenuV4Theme.ACCENT,
                            )
                        },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                        label(
                            text = "[gold]草稿概览[]  [gray](${if (activeTpl != null) "模板: ${activeTpl.name}" else "4级自由模式"})[]",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                        row()
                        label(
                            text = "[white]标题：[]${draft.title.ifBlank { "[gray]未填写[]" }}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                        row()
                        label(
                            text = "[white]奖励：[]${formatRewardsInline(rewards)}  [gray]|[]  [white]目标：[]${
                                if (draft.targetMode == "ALL") "[cyan]全服有效账号[]" else "[yellow]指定 ${draft.selectedTargets.size} 人[]"
                            }",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                        row()
                        label(
                            text = "[white]期限：[]${draft.expirySummaryText()}  [gray]|[]  [white]补发：[]${
                                if (draft.backfillPolicy == "ALLOWED") "[green]截止前登录补发[]" else "[gray]不补发[]"
                            }  [gray]|[]  [white]署名：[]${signatureText(senderDisplay, draft.senderMode)}",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                        row()
                        label(
                            text = "[gray]扣减口径：按每人单人可领面额扣减今日额度（全服派发不乘收件人数）[]",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                    row()
                    accentGroupHeading("1. 模板与正文内容", accentColor = MenuV4Theme.ACCENT)
                    row()
                    actionRow(
                        title = if (isAdmin4) "切换编写模式 / 模板" else "切换预设模板",
                        subtitle = activeTpl?.let { "当前模板：${it.name}" } ?: "当前模式：4 级自由正文（支持分段追加）",
                        icon = "book",
                        iconColor = MenuV4Theme.INFO,
                        action = pickModeAct,
                    )
                    row()
                    actionRow(
                        title = "设置邮件标题",
                        subtitle = draft.title.ifBlank { "点击输入标题（必填）" },
                        icon = "edit",
                        iconColor = MenuV4Theme.ACCENT,
                        action = editTitleAct,
                    )
                    if (activeTpl != null) {
                        val slotVal = draft.slots[activeTpl.mainSlot.key].orEmpty()
                        val compMode = draft.slots["compensationMode"] ?: "AUTO"
                        row()
                        actionRow(
                            title = "编辑模板槽位：${activeTpl.mainSlot.label}",
                            subtitle = if (slotVal.isBlank()) "[yellow]必填，点击输入内容[]" else compactText(slotVal, 38),
                            icon = "paste",
                            iconColor = MenuV4Theme.ACCENT_SOFT,
                            action = editSlotAct,
                        )
                        row()
                        actionRow(
                            title = "补偿说明模式：${if (compMode == "CUSTOM") "手写说明 + 真实清单" else "自动生成真实清单"}",
                            subtitle = "手写补偿时系统仍会在界面强制附带真实数据库附件清单以防纠纷",
                            icon = "info",
                            iconColor = MenuV4Theme.WARNING,
                            trailing = if (compMode == "CUSTOM") "[yellow]手写[]" else "[green]自动[]",
                            action = toggleCompModeAct,
                        )
                        if (compMode == "CUSTOM") {
                            row()
                            actionRow(
                                title = "编辑手写补偿说明",
                                subtitle = draft.slots["customCompensation"]?.let { compactText(it, 36) } ?: "点击输入自定义补偿说明",
                                icon = "edit",
                                iconColor = MenuV4Theme.WARNING,
                                action = editCustomCompAct,
                            )
                        }
                    } else {
                        val bodyPreview = draft.freeBodyJoined()
                        row()
                        actionRow(
                            title = "编写邮件正文（覆盖）",
                            subtitle = if (bodyPreview.isBlank()) "[yellow]必填，点击输入正文[]" else compactText(bodyPreview, 40),
                            icon = "edit",
                            iconColor = MenuV4Theme.ACCENT_SOFT,
                            trailing = "[gray]${bodyPreview.length}/$MAIL_MAX_BODY_LENGTH[]",
                            action = setFreeBodyAct,
                        )
                        row()
                        table(cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) }) {
                            defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(2f); growX(); uniformX() }
                            iconTextButton("分段追加正文", icon = "add", iconSize = 18f, iconColor = MenuV4Theme.SUCCESS, style = "flatBordert", action = appendFreeBodyAct)
                            iconTextButton(
                                text = "撤销最后一段",
                                icon = "undo",
                                iconSize = 18f,
                                iconColor = MenuV4Theme.WARNING,
                                style = "flatBordert",
                                disabled = draft.freeBodySegments.isEmpty(),
                                action = undoFreeSegmentAct,
                            )
                        }
                    }
                    row()
                    accentGroupHeading("2. 挂载奖励附件", accentColor = MenuV4Theme.SUCCESS)
                    row()
                    table(cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(2f); growX(); uniformX() }
                        iconTextButton(
                            text = "MDC：[gold]${draft.mdcAmount}[] (每人余$remainingDailyMdc)",
                            icon = "star",
                            iconSize = 18f,
                            iconColor = MenuV4Theme.ACCENT,
                            style = "flatBordert",
                            action = setMdcAct,
                        )
                        iconTextButton(
                            text = if (isAdmin4) {
                                "单抽券：[cyan]${draft.lotteryTickets} 张[]"
                            } else {
                                "单抽券：[cyan]${draft.lotteryTickets}[] (每人余$remainingDailyTickets/${MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT})"
                            },
                            icon = "play",
                            iconSize = 18f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = setTicketAct,
                        )
                    }
                    row()
                    accentGroupHeading("3. 收件对象、有效期与补发策略", accentColor = MenuV4Theme.INFO)
                    row()
                    table(cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(2f); growX(); uniformX() }
                        iconTextButton(
                            text = if (draft.targetMode == "ALL") "目标：[cyan]全服账号[]" else "目标：[yellow]指定(${draft.selectedTargets.size})[]",
                            icon = "players",
                            iconSize = 18f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = toggleTargetModeAct,
                        )
                        if (draft.targetMode == "SELECTED") {
                            iconTextButton("管理指定名单", icon = "edit", iconSize = 18f, style = "flatBordert", action = manageTargetsAct)
                        } else {
                            iconTextButton("选择指定玩家", icon = "list", iconSize = 18f, style = "flatBordert", action = manageTargetsAct)
                        }
                    }
                    row()
                    table(cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(2f); growX(); uniformX() }
                        iconTextButton("期限：${draft.expirySummaryText()}", icon = "info", iconSize = 18f, style = "flatBordert", action = pickExpiryAct)
                        iconTextButton(
                            text = if (draft.backfillPolicy == "ALLOWED") "补发：[green]允许补发[]" else "补发：[gray]不补发[]",
                            icon = "refresh",
                            iconSize = 18f,
                            iconColor = if (draft.backfillPolicy == "ALLOWED") MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_MUTED,
                            style = "flatBordert",
                            action = toggleBackfillAct,
                        )
                    }
                    if (isAdmin4) {
                        row()
                        actionRow(
                            title = "署名样式：${signatureText(senderDisplay, draft.senderMode)}",
                            subtitle = "点击在「服务器（管理：xxx）」与「管理员：xxx」之间切换",
                            icon = "admin",
                            iconColor = MenuV4Theme.ACCENT,
                            action = toggleSenderModeAct,
                        )
                    }
                    row()
                    divider()
                    row()
                    table(cell = { growX(); padTop(4f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); growX(); uniformX() }
                        iconTextButton("重置草稿", icon = "trash", iconSize = 18f, iconColor = MenuV4Theme.WARNING, style = "flatBordert", action = resetDraftAct)
                        iconTextButton(
                            text = "[gold]预览并发送[]",
                            icon = "ok",
                            iconSize = 18f,
                            iconColor = MenuV4Theme.SUCCESS,
                            style = "flatBordert",
                            action = previewSendAct,
                        )
                    }
                }
            }
        }
    }.send().awaitWithTimeout(MAIL_MENU_TIMEOUT_MILLIS.milliseconds)
}

private suspend fun openTemplateAndModeModal(
    player: Player,
    actor: TrustLevel.MailActorIdentity,
    draft: MailDraft,
) {
    val isAdmin4 = actor.trustLevelCode == "4"
    MenuV4.openModal(player, title = "选择编写模式与模板") {
        val selfModal = this

        ui {
            val freeAct = action("pick_free") {
                if (!isAdmin4) return@action
                draft.templateKey = null
                selfModal.close()
            }
            val tplActs = MAIL_TEMPLATES.associate { tpl ->
                tpl.key to action("pick_tpl_${tpl.key}") {
                    val switchingNew = draft.templateKey != tpl.key
                    draft.templateKey = tpl.key
                    if (switchingNew && draft.title.isBlank()) {
                        draft.title = tpl.defaultTitle
                    }
                    selfModal.close()
                }
            }

            responsiveModal(
                desktopWidth = 560f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 14f,
            ) {
                if (isAdmin4) {
                    actionRow(
                        title = "[cyan]4 级自由正文模式[]",
                        subtitle = "自定义标题与多段正文，自动附带附件与署名",
                        icon = "edit",
                        iconColor = MenuV4Theme.INFO,
                        trailing = if (draft.templateKey == null) "[green]✓ 已选[]" else null,
                        action = freeAct,
                    )
                    row()
                }
                accentGroupHeading(
                    text = if (isAdmin4) "或选用预设结构化模板" else "请选择预设邮件模板（3++ 协管）",
                    accentColor = MenuV4Theme.ACCENT,
                    padTop = 2f,
                )
                MAIL_TEMPLATES.forEach { tpl ->
                    row()
                    actionRow(
                        title = tpl.name,
                        subtitle = tpl.summary,
                        icon = "book",
                        iconColor = MenuV4Theme.ACCENT,
                        trailing = if (draft.templateKey == tpl.key) "[green]✓ 已选[]" else null,
                        action = tplActs[tpl.key],
                    )
                }
            }
        }
    }
}

private suspend fun openTargetPickerModal(player: Player, draft: MailDraft) {
    MenuV4.openModal(player, title = "指定收件人管理") {
        val selfModal = this
        // 统一在游戏主线程抓取在线玩家列表快照，避免后台协程直接遍历 Groups.player。
        val onlineCandidates = withContext(Dispatchers.game) {
            Groups.player.mapNotNull { online ->
                val id = resolveMailIdentity(online) ?: return@mapNotNull null
                id.subjectUid to "${plainPlayerDisplayName(online)} [${id.trustLevelCode}]"
            }.distinctBy { it.first }
        }

        ui {
            val addByQueryAct = action("target_add_query") {
                val query = askMailText(
                    player,
                    promptTitle = "添加指定收件人",
                    message = "支持输入：QQ账号名、#账号ID、account:<id>、游戏UUID 或在线 3位短ID",
                    default = "",
                    limit = 80,
                )
                if (!query.isNullOrBlank()) {
                    val shortResolved = PlayerData.IGetUidByShortId.getOrNull()?.getUidByShortId(query)
                    val info = db {
                        MdtStorage.resolveMailTargetByQuery(query)
                            ?: shortResolved?.let { MdtStorage.resolveMailTargetByQuery(it) }
                    }
                    val onlineMatch = withContext(Dispatchers.game) {
                        Groups.player.find {
                            it.uuid() == query || PlayerData[it].shortId == query
                        }?.let { online ->
                            resolveMailIdentity(online)?.let { id ->
                                id.subjectUid to "${plainPlayerDisplayName(online)} (${id.trustLevelCode})"
                            }
                        }
                    }
                    val resolved = info?.let { it.uid to it.label } ?: onlineMatch
                    if (resolved == null) {
                        MenuV4Toast.warn(player, '!', "未找到有效已注册账号或双因子管理员：$query")
                    } else {
                        draft.targetMode = "SELECTED"
                        draft.selectedTargets[resolved.first] = resolved.second
                        MenuV4Toast.info(player, "已添加收件人：${resolved.second}", 2.5f)
                    }
                }
                selfModal.refresh()
            }
            val clearAct = action("target_clear") {
                draft.selectedTargets.clear()
                selfModal.refresh()
            }
            val doneAct = action("target_done") { selfModal.close() }
            val onlineActs = onlineCandidates.associate { (uid, label) ->
                uid to action("toggle_online_${uid.hashCode()}") {
                    draft.targetMode = "SELECTED"
                    if (uid in draft.selectedTargets) {
                        draft.selectedTargets.remove(uid)
                    } else {
                        draft.selectedTargets[uid] = label
                    }
                    selfModal.refresh()
                }
            }
            val removeActs = draft.selectedTargets.keys.toList().associateWith { uid ->
                action("remove_target_${uid.hashCode()}") {
                    draft.selectedTargets.remove(uid)
                    selfModal.refresh()
                }
            }

            responsiveModal(
                desktopWidth = 580f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 14f,
            ) {
                iconTextButton("通过 QQ / 账号ID / 短ID / UUID 搜索添加", icon = "zoom", iconSize = 18f, style = "flatBordert", action = addByQueryAct, cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION) })
                row()
                accentGroupHeading("快捷勾选在线玩家（共 ${onlineCandidates.size} 人可用）", padTop = 6f)
                row()
                if (onlineCandidates.isEmpty()) {
                    label("[gray]当前无在线可发信玩家[]", align = "left", cell = { growX(); padBottom(4f) })
                } else {
                    pane(style = "smallPane", align = "top", cell = { growX(); height(150f) }) {
                        table(align = "top", cell = { growX() }) {
                            onlineCandidates.forEachIndexed { idx, (uid, label) ->
                                if (idx > 0) row()
                                val picked = uid in draft.selectedTargets
                                button(
                                    text = if (picked) "[green]✓[] $label" else label,
                                    style = "flatBordert",
                                    checked = picked,
                                    action = onlineActs[uid],
                                    cell = { growX(); height(38f); padBottom(2f) },
                                )
                            }
                        }
                    }
                }
                row()
                accentGroupHeading("已选收件人（${draft.selectedTargets.size}）", accentColor = MenuV4Theme.SUCCESS, padTop = 6f)
                row()
                if (draft.selectedTargets.isEmpty()) {
                    label("[gray]尚未添加指定收件人[]", align = "left", cell = { growX(); padBottom(4f) })
                } else {
                    pane(style = "smallPane", align = "top", cell = { growX(); height(140f) }) {
                        table(align = "top", cell = { growX() }) {
                            draft.selectedTargets.entries.forEachIndexed { idx, (uid, label) ->
                                if (idx > 0) row()
                                button(
                                    text = "$label  [red](点击移除)[]",
                                    style = "flatBordert",
                                    action = removeActs[uid],
                                    cell = { growX(); height(36f); padBottom(2f) },
                                )
                            }
                        }
                    }
                }
                row()
                table(cell = { growX(); padTop(6f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(2f); growX(); uniformX() }
                    button("清空已选", style = "flatBordert", disabled = draft.selectedTargets.isEmpty(), action = clearAct)
                    button("[green]完成并返回[]", style = "flatBordert", action = doneAct)
                }
            }
        }
    }
}

private suspend fun openExpiryPickerModal(player: Player, draft: MailDraft) {
    MenuV4.openModal(player, title = "设置邮件领取有效期") {
        val selfModal = this

        ui {
            val presetActs = MailExpiryPreset.entries.associateWith { preset ->
                action("exp_${preset.code}") {
                    if (preset == MailExpiryPreset.PERMANENT && draft.backfillPolicy == "ALLOWED") {
                        MenuV4Toast.warn(player, '!', "硬性互斥：已开启登录补发，不可设为永久有效！")
                        return@action
                    }
                    if (preset == MailExpiryPreset.CUSTOM_DAYS) {
                        val input = askMailText(
                            player,
                            promptTitle = "自定义有效天数",
                            message = "请输入邮件有效天数（1~365 天）",
                            default = draft.customExpiryDays.toString(),
                            limit = 4,
                            isNumeric = true,
                        )
                        val days = input?.toIntOrNull()
                        if (days == null || days !in 1..365) {
                            MenuV4Toast.warn(player, '!', "请输入 1~365 之间的整数天数")
                            return@action
                        }
                        draft.customExpiryDays = days
                    }
                    draft.expiryPreset = preset
                    selfModal.close()
                }
            }

            responsiveModal(desktopWidth = 460f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, margin = 14f) {
                label(
                    text = if (draft.backfillPolicy == "ALLOWED") {
                        "[yellow]提示：当前已开启登录补发，永久有效已被硬性禁用。[]"
                    } else {
                        "[lightgray]到期后未领取邮件将自动失效，随信发放的单抽券同样继承此截止时间。[]"
                    },
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                MailExpiryPreset.entries.forEach { preset ->
                    row()
                    val blockedByBackfill = preset == MailExpiryPreset.PERMANENT && draft.backfillPolicy == "ALLOWED"
                    val label = when {
                        preset == MailExpiryPreset.CUSTOM_DAYS && draft.expiryPreset == preset -> "自定义天数（当前 ${draft.customExpiryDays} 天）"
                        else -> preset.label
                    }
                    button(
                        text = if (blockedByBackfill) "[gray]$label（与补发互斥）[]" else label,
                        style = "flatBordert",
                        checked = draft.expiryPreset == preset,
                        action = presetActs[preset],
                        cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_COMPACT); padBottom(3f) },
                    )
                }
            }
        }
    }
}

private suspend fun openComposePreviewModal(
    player: Player,
    actor: TrustLevel.MailActorIdentity,
    draft: MailDraft,
    senderDisplay: String,
    remainingDailyMdc: Int,
    remainingDailyTickets: Int,
): Int? {
    val isAdmin4 = actor.trustLevelCode == "4"
    var createdMailId: Int? = null
    val previewNow = Instant.now()
    val deadline = draft.resolveDeadline(previewNow)
    val rewards = draft.buildRewards()
    val rendered = renderMailBody(
        rawBody = draft.freeBodyJoined(),
        templateKey = draft.templateKey,
        slots = draft.slots,
        rewards = rewards,
        sentAt = previewNow,
        senderName = senderDisplay,
        senderMode = draft.senderMode,
        claimDeadline = deadline,
        deadlineHint = draft.expirySummaryText(),
    )
    val pages = splitRenderedPages(rendered)
    val previewStaffSnapshot = withContext(Dispatchers.game) { onlineEligibleStaffUids() }
    val estTargetCount = if (draft.targetMode == "ALL") {
        db { MdtStorage.listAllMailTargetUids(previewStaffSnapshot).size }
    } else {
        draft.selectedTargets.size
    }

    MenuV4.openModal(player, title = "发信效果预览") {
        val selfModal = this
        var page by state(1)

        ui {
            val prevAct = action("prev_preview_page") {
                page = (page - 1).coerceAtLeast(1)
                selfModal.refresh()
            }
            val nextAct = action("next_preview_page") {
                page = (page + 1).coerceAtMost(pages.size)
                selfModal.refresh()
            }
            val sendAct = action("confirm_send_mail") {
                val sendStaffSnapshot = withContext(Dispatchers.game) { onlineEligibleStaffUids() }
                val actualTargetsEst = if (draft.targetMode == "ALL") {
                    db { MdtStorage.listAllMailTargetUids(sendStaffSnapshot).size }
                } else {
                    draft.selectedTargets.size
                }
                val afterMdc = (remainingDailyMdc - draft.mdcAmount).coerceAtLeast(0)
                val afterTickets = (remainingDailyTickets - draft.lotteryTickets).coerceAtLeast(0)
                val totalEstMdc = draft.mdcAmount.toLong() * actualTargetsEst
                val totalEstTickets = draft.lotteryTickets.toLong() * actualTargetsEst
                val targetDesc = if (draft.targetMode == "ALL") {
                    "全服所有有效账号（当前约 $actualTargetsEst 人）"
                } else {
                    "指定 $actualTargetsEst 名玩家"
                }
                val ticketQuotaLine = if (!isAdmin4) {
                    "\n3++ 每人今日券扣减：${draft.lotteryTickets} 张（发后每人今日剩余 $afterTickets / ${MdtStorage.DAILY_3PP_MAIL_TICKET_LIMIT}）"
                } else {
                    ""
                }
                val totalPayoutParts = mutableListOf<String>()
                if (totalEstMdc > 0) totalPayoutParts += "约 $totalEstMdc MDC"
                if (totalEstTickets > 0) totalPayoutParts += "约 $totalEstTickets 张抽奖券"
                val totalPayoutLine = if (totalPayoutParts.isNotEmpty()) {
                    "\n全服/总计预计可领：${totalPayoutParts.joinToString("、")}（额度按单人面额计扣，不乘人数）"
                } else {
                    ""
                }
                val confirmed = MenuV4.confirm(
                    player = player,
                    title = "确认发送邮件",
                    message = "标题：${draft.title}\n目标：$targetDesc\n附件：${formatRewardsInline(rewards)}\n" +
                        "每人今日 MDC 扣减：${draft.mdcAmount} MDC（发后每人今日剩余 $afterMdc / ${MdtStorage.DAILY_MAIL_MDC_LIMIT}）" +
                        ticketQuotaLine +
                        totalPayoutLine +
                        "\n\n确认立即派发？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "立即发送"),
                )
                if (!confirmed) return@action
                val deadlineActual = draft.resolveDeadline(Instant.now())
                val res = db {
                    MdtStorage.createMailAndDispatch(
                        title = draft.title,
                        body = buildStorageBodySnapshot(draft),
                        templateKey = draft.templateKey,
                        slotsJson = if (draft.templateKey != null) encodeSlotsJson(draft.slots) else "",
                        senderUid = actor.subjectUid,
                        senderName = senderDisplay,
                        senderLevel = actor.trustLevelCode,
                        senderMode = draft.senderMode,
                        targetMode = draft.targetMode,
                        explicitTargetUids = draft.selectedTargets.keys.toList(),
                        extraOnlineStaffUids = sendStaffSnapshot,
                        perPersonMdc = draft.mdcAmount,
                        rewards = rewards,
                        backfillPolicy = draft.backfillPolicy,
                        claimDeadline = deadlineActual,
                    )
                }
                val targetSnapshot = draft.selectedTargets.keys.toSet()
                val isTargetAll = draft.targetMode == "ALL"
                val sentMail = res.mail
                if (res.success && sentMail != null) {
                    MenuV4Toast.info(player, res.message, 4f)
                    createdMailId = sentMail.id
                    launch(Dispatchers.game) {
                        Groups.player.forEach { online ->
                            if (online === player) return@forEach
                            val recIdentity = resolveMailIdentity(online) ?: return@forEach
                            if (isTargetAll || recIdentity.subjectUid in targetSnapshot) {
                                online.sendMessage("[gold][邮件] [white]收到新邮件《[gold]${sentMail.title}[]》，输入 [cyan]/mail[] 或点击个人中心「游戏邮件」查收！")
                            }
                        }
                    }
                    selfModal.close()
                } else {
                    MenuV4Toast.warn(player, '!', res.message)
                }
            }
            val backAct = action("back_to_edit") { selfModal.close() }

            val safePage = page.coerceIn(1, pages.size)
            val estTotalMdc = draft.mdcAmount.toLong() * estTargetCount
            responsiveModal(desktopWidth = 640f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, margin = 14f) {
                label("[gold]${draft.title}[]", align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                row()
                label(
                    text = "[gray]目标:[] ${if (draft.targetMode == "ALL") "全服(约$estTargetCount)" else "指定 ${draft.selectedTargets.size} 人"}  " +
                        "[gray]| 补发:[] ${if (draft.backfillPolicy == "ALLOWED") "允许" else "不补发"}  " +
                        "[gray]| 单人面额:[] -${draft.mdcAmount} MDC" +
                        (if (!isAdmin4 && draft.lotteryTickets > 0) " / -${draft.lotteryTickets}券" else "") +
                        (if (estTotalMdc > 0) " [gray](预计总派发 $estTotalMdc MDC)[]" else ""),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                responsiveDetailPane(tallHeight = 280f, shortHeight = 140f) {
                    table(align = "top", cell = { growX(); pad(6f) }) {
                        label(pages[safePage - 1], align = "left", wrap = true, cell = { growX() })
                    }
                }
                if (pages.size > 1) {
                    row()
                    pagerBar(page = safePage, totalPages = pages.size, onPrev = prevAct, onNext = nextAct, cell = { growX(); padTop(4f) })
                }
                row()
                table(cell = { growX(); padTop(6f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); growX(); uniformX() }
                    iconTextButton("返回修改", icon = "left", iconSize = 18f, style = "flatBordert", action = backAct)
                    iconTextButton("[green]确认发送[]", icon = "ok", iconSize = 18f, iconColor = MenuV4Theme.SUCCESS, style = "flatBordert", action = sendAct)
                }
            }
        }
    }
    return createdMailId
}

private suspend fun openAdminSentList(player: Player, initialPage: Int = 1) {
    if (!isMailFeatureEnabledOrNotify(player)) return
    val identity = resolveMailIdentity(player)
    if (!canManageMail(identity)) {
        player.sendMessage("[red]权限不足。")
        return
    }
    val actor = identity!!
    val isAdmin4 = actor.trustLevelCode == "4"
    val filterSender = if (isAdmin4) null else actor.subjectUid

    MenuV4(player, layer = MenuV4Layer.MAIN) {
        val selfMenu = this
        var page by state(initialPage.coerceAtLeast(1))
        var listData = db { MdtStorage.listAdminMailsPaged(filterSender, (page - 1) * MAIL_ADMIN_PAGE_SIZE, MAIL_ADMIN_PAGE_SIZE) }
        val total = listData.second
        val totalPages = ((total + MAIL_ADMIN_PAGE_SIZE - 1) / MAIL_ADMIN_PAGE_SIZE).coerceAtLeast(1)
        if (page > totalPages) {
            page = totalPages
            listData = db { MdtStorage.listAdminMailsPaged(filterSender, (page - 1) * MAIL_ADMIN_PAGE_SIZE, MAIL_ADMIN_PAGE_SIZE) }
        }
        val items = listData.first

        title = "已发邮件管理"

        ui {
            val prevAct = action("admin_list_prev") {
                page = (page - 1).coerceAtLeast(1)
                selfMenu.refresh()
            }
            val nextAct = action("admin_list_next") {
                page = (page + 1).coerceAtMost(totalPages)
                selfMenu.refresh()
            }
            val refreshAct = action("admin_list_refresh") { selfMenu.refresh() }
            val openDetailActs = items.associate { summary ->
                summary.mail.id to action("admin_open_mail_${summary.mail.id}") {
                    openAdminMailDetailModal(player, actor, summary.mail.id)
                    selfMenu.refresh()
                }
            }

            pane(style = "smallPane", align = "top", cell = { grow() }) {
                responsiveListColumn(
                    desktopWidth = MAIL_COL_DESKTOP,
                    mediumWidth = null,
                    compactWidth = MAIL_COL_COMPACT,
                    desktopBp = MAIL_COL_BP,
                ) { _ ->
                    breadcrumbBar(
                        currentTitle = "已发邮件",
                        rightContent = {
                            iconTextButton("刷新", icon = "refresh", iconSize = 18f, style = "flatBordert", action = refreshAct, cell = { height(36f) })
                        },
                    )
                    row()
                    sectionHeader(
                        title = if (isAdmin4) "[gold]全服已发邮件总览[]" else "[gold]本人已发邮件列表[]",
                        subtitle = "点击任意邮件可查看完整渲染内容、领取进度与执行撤回",
                        rightContent = {
                            pillTag("共 $total 封", accentBarColor = MenuV4Theme.INFO)
                        },
                    )
                    row()
                    if (items.isEmpty()) {
                        emptyState(
                            message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "暂无已发送的邮件记录"),
                            icon = "list",
                        )
                    } else {
                        items.forEachIndexed { idx, summary ->
                            if (idx > 0) row()
                            val m = summary.mail
                            val (stLabel, stColor) = mailStatusBadge(m)
                            val rewardDesc = formatRewardsInline(
                                m.rewards.map { MdtStorage.MailRewardSpec(it.rewardType, it.amount, it.metaJson) }
                            )
                            buttonTable(
                                style = MenuV4Theme.SURFACE_CARD,
                                margin = 10f,
                                action = openDetailActs[m.id],
                                cell = { growX(); padBottom(4f) },
                            ) {
                                table(align = "left", cell = { growX() }) {
                                    table(align = "left", cell = { growX(); padBottom(2f) }) {
                                        monoLabel("#${m.id}", color = MenuV4Theme.ACCENT, cell = { padRight(6f) })
                                        label("[white]${compactText(m.title, 26)}[]", align = "left", wrap = true, cell = { growX() })
                                        pillTag(stLabel, accentBarColor = stColor, cell = { padLeft(6f) })
                                    }
                                    row()
                                    label(
                                        text = MenuV4Theme.tint(
                                            MenuV4Theme.TEXT_SECONDARY,
                                            "${signatureText(m.senderName, m.senderMode)} · ${MAIL_SHORT_TIME_FORMATTER.format(m.sentAt)} · " +
                                                "已领 ${summary.claimedCount}/${summary.totalRecipients} · $rewardDesc"
                                        ),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                }
                            }
                        }
                        row()
                        pagerBar(page = page, totalPages = totalPages, onPrev = prevAct, onNext = nextAct, extraText = "共 $total 封")
                    }
                }
            }
        }
    }.send().awaitWithTimeout(MAIL_MENU_TIMEOUT_MILLIS.milliseconds)
}

private suspend fun openAdminMailDetailById(player: Player, mailId: Int) {
    val identity = resolveMailIdentity(player) ?: return
    if (!canManageMail(identity)) return
    openAdminMailDetailModal(player, identity, mailId)
    openAdminSentList(player)
}

private suspend fun openAdminMailDetailModal(
    player: Player,
    actor: TrustLevel.MailActorIdentity,
    mailId: Int,
) {
    val isAdmin4 = actor.trustLevelCode == "4"
    MenuV4.openModal(player, title = "邮件管理详情 #$mailId") {
        val selfModal = this
        val summary = db { MdtStorage.getMailAdminSummary(mailId) }
        var page by state(1)

        ui {
            val prevAct = action("detail_prev") {
                page = (page - 1).coerceAtLeast(1)
                selfModal.refresh()
            }
            val nextAct = action("detail_next") {
                page += 1
                selfModal.refresh()
            }
            val recallAct = action("detail_recall") {
                val cur = summary ?: return@action
                val ok = MenuV4.confirm(
                    player = player,
                    title = "确认撤回邮件 #${cur.mail.id}",
                    message = "撤回后将立即阻断所有未领取玩家的领取入口。\n[yellow]注意：已领取到账的奖励不会追回。[]\n\n确认撤回？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.WARNING, "确认撤回"),
                )
                if (!ok) return@action
                val res = db {
                    MdtStorage.recallMail(
                        mailId = cur.mail.id,
                        operatorUid = actor.subjectUid,
                        operatorName = plainPlayerDisplayName(player),
                        canRecallAny = isAdmin4,
                    )
                }
                if (res.success) {
                    MenuV4Toast.info(player, res.message, 4f)
                } else {
                    MenuV4Toast.warn(player, '!', res.message)
                }
                selfModal.refresh()
            }
            val discardAct = action("detail_discard") {
                val cur = summary ?: return@action
                val ok = MenuV4.confirm(
                    player = player,
                    title = "作废异常派发邮件 #${cur.mail.id}",
                    message = "仅在服务端意外中断导致邮件长期卡在「派发中」时使用。\n" +
                        "[yellow]作废后该邮件将被隐藏，且当日未生效的发信额度会立即释放。[]\n" +
                        "[gray]（发起不足 ${MdtStorage.STALE_DISPATCHING_MAIL_MINUTES} 分钟时系统会拦截防误删）[]\n\n确认作废清理？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.WARNING, "确认作废"),
                )
                if (!ok) return@action
                val res = db {
                    MdtStorage.discardStuckDispatchingMail(
                        mailId = cur.mail.id,
                        operatorUid = actor.subjectUid,
                        operatorName = plainPlayerDisplayName(player),
                        canDiscardAny = isAdmin4,
                    )
                }
                if (res.success) {
                    MenuV4Toast.info(player, res.message, 4f)
                    selfModal.close()
                } else {
                    MenuV4Toast.warn(player, '!', res.message)
                    selfModal.refresh()
                }
            }
            val closeAct = action("detail_close") { selfModal.close() }

            val cur = summary
            if (cur == null) {
                responsiveModal(desktopWidth = 480f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, margin = 14f) {
                    emptyState("未找到邮件 #$mailId")
                }
                return@ui
            }
            val m = cur.mail
            val (stLabel, stColor) = mailStatusBadge(m)
            val rewards = m.rewards.map { MdtStorage.MailRewardSpec(it.rewardType, it.amount, it.metaJson) }
            val rendered = renderMailBody(
                rawBody = m.body,
                templateKey = m.templateKey,
                slots = decodeSlotsJson(m.slotsJson),
                rewards = rewards,
                sentAt = m.sentAt,
                senderName = m.senderName,
                senderMode = m.senderMode,
                claimDeadline = m.claimDeadline,
            )
            val pages = splitRenderedPages(rendered)
            val safePage = page.coerceIn(1, pages.size)
            val canRecall = m.status == "ACTIVE" && (isAdmin4 || m.senderUid == actor.subjectUid)
            val canDiscard = m.status == "DISPATCHING" && (isAdmin4 || m.senderUid == actor.subjectUid)

            responsiveModal(desktopWidth = 640f, compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT, margin = 14f) {
                table(cell = { growX(); padBottom(4f) }) {
                    label("[gold]${m.title}[]", align = "left", wrap = true, cell = { growX() })
                    pillTag(stLabel, accentBarColor = stColor, cell = { padLeft(6f) })
                }
                row()
                label(
                    text = "[gray]模式:[] ${if (m.targetMode == "ALL") "全服" else "指定"} · " +
                        "[gray]已领/总计:[] [green]${cur.claimedCount}[]/${cur.totalRecipients} · " +
                        "[gray]补发:[] ${if (m.backfillPolicy == "ALLOWED") "允许" else "不补发"}",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                if (m.status == "RECALLED" && m.recalledByName != null) {
                    row()
                    label(
                        text = "[yellow]已由 ${m.recalledByName} 于 ${m.recalledAt?.let { MAIL_TIME_FORMATTER.format(it) } ?: "未知时间"} 撤回[]",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(4f) },
                    )
                }
                if (m.status == "DISPATCHING") {
                    row()
                    label(
                        text = "[cyan]该邮件处于「派发中」：若超过 ${MdtStorage.STALE_DISPATCHING_MAIL_MINUTES} 分钟仍未转为生效，可点下方「作废清理」（服务启动时也会自动清理超时滞留记录）。[]",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(4f) },
                    )
                }
                row()
                responsiveDetailPane {
                    table(align = "top", cell = { growX(); pad(6f) }) {
                        label(pages[safePage - 1], align = "left", wrap = true, cell = { growX() })
                    }
                }
                if (pages.size > 1) {
                    row()
                    pagerBar(page = safePage, totalPages = pages.size, onPrev = prevAct, onNext = nextAct, cell = { growX(); padTop(4f) })
                }
                if (canRecall || canDiscard) {
                    row()
                    table(cell = { growX(); padTop(6f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); growX(); uniformX() }
                        if (canRecall) {
                            iconTextButton("[yellow]撤回此邮件[]", icon = "cancel", iconSize = 18f, iconColor = MenuV4Theme.WARNING, style = "flatBordert", action = recallAct)
                        } else if (canDiscard) {
                            iconTextButton("[yellow]作废清理[]", icon = "trash", iconSize = 18f, iconColor = MenuV4Theme.WARNING, style = "flatBordert", action = discardAct)
                        }
                        iconTextButton("收起详情", icon = "left", iconSize = 18f, style = "flatBordert", action = closeAct)
                    }
                }
            }
        }
    }
}

private fun checkMailOnLoginAsync(player: Player, subjectUid: String) {
    if (!isDatabaseFeatureEnabled(DatabaseFeature.Mail)) return
    val nameSnapshot = plainPlayerDisplayName(player)
    launch(Dispatchers.IO) {
        val result = runCatching { MdtStorage.backfillAndCountInboxOnLogin(subjectUid, nameSnapshot) }
            .onFailure { logger.warning("[Mail] 登录异步补发检查失败 uid=$subjectUid: ${it.message}") }
            .getOrNull() ?: return@launch
        if (result.backfilledCount <= 0 && result.claimableCount <= 0) return@launch
        launch(Dispatchers.game) {
            if (!Groups.player.contains(player) || player.con == null) return@launch
            val currentId = resolveMailIdentity(player)?.subjectUid ?: return@launch
            if (currentId != subjectUid) return@launch
            if (result.backfilledCount > 0) {
                player.sendMessage(
                    "[gold][邮件] [green]已为你补发 [white]${result.backfilledCount}[green] 封活动奖励邮件，" +
                        "当前共 [yellow]${result.claimableCount}[green] 封待查收，输入 [cyan]/mail[] 或在个人中心「游戏邮件」领取！"
                )
            } else {
                player.sendMessage(
                    "[gold][邮件] [white]你有 [yellow]${result.claimableCount}[] 封待查收邮件，" +
                        "输入 [cyan]/mail[] 或点击个人中心「游戏邮件」查看。"
                )
            }
        }
    }
}

listenTo<AccountSessionAuthedEvent> {
    checkMailOnLoginAsync(player, subjectUid)
}

listen<EventType.PlayerJoin> {
    val p = it.player
    if (PlayerData[p].authed) return@listen
    val identity = resolveMailIdentity(p) ?: return@listen
    checkMailOnLoginAsync(p, identity.subjectUid)
}

onEnable {
    launch(Dispatchers.IO) {
        var waited = 0
        while (!coreLib.db.DBApi.db.provided && waited < 60) {
            delay(500)
            waited++
        }
        if (!coreLib.db.DBApi.db.provided) return@launch
        val cleanedIds = runCatching { MdtStorage.cleanupStaleDispatchingMails() }
            .onFailure { logger.warning("[Mail] 启动清理超时派发中邮件失败: ${it.message}") }
            .getOrDefault(emptyList())
        if (cleanedIds.isNotEmpty()) {
            logger.warning("[Mail] 已自动清理 ${cleanedIds.size} 封超时滞留 DISPATCHING 邮件: ${cleanedIds.joinToString(",")}")
        }
    }
}

// ---------------------------------------------------------------------------
// P4: 计数型资产交换后端原子接口（仅限 3++ 及以上权限调用，首版无 UI）
// ---------------------------------------------------------------------------

private fun isSystemOrPersistentAdmin3PlusPlus(operatorUid: String): Boolean {
    if (operatorUid == "console" || operatorUid == "system") return true
    if (!MdtStorage.isPersistentAccountUid(operatorUid)) return false
    return with(trustLevel) {
        getTrustLevelOrder(operatorUid) >= trustLevelOrder("3++")
    }
}

private suspend fun executeExchangeInternal(
    actorUid: String,
    actorName: String,
    fromUid: String,
    toUid: String,
    assetType: String,
    amount: Int,
    reason: String,
): MdtStorage.MailAssetExchangeResult {
    if (!isDatabaseFeatureEnabled(DatabaseFeature.Mail)) {
        return MdtStorage.MailAssetExchangeResult(false, "feature_disabled", "游戏内邮件及资产交换功能已被管理员暂停。")
    }
    val normType = assetType.trim().uppercase()
    val handler = MAIL_EXCHANGE_ASSET_HANDLER_MAP[normType]
        ?: return MdtStorage.MailAssetExchangeResult(false, "unsupported_asset", "未注册的计数型资产类型：$assetType")
    if (amount <= 0 || amount > handler.maxPerExchange) {
        return MdtStorage.MailAssetExchangeResult(
            false,
            "invalid_amount",
            "${handler.displayName} 单次划转数量须在 1~${handler.maxPerExchange} 之间。",
            normType,
            amount,
            fromUid,
            toUid,
        )
    }
    val result = db {
        MdtStorage.exchangeCountableAsset(
            actorUid = actorUid,
            actorName = actorName,
            fromUid = fromUid,
            toUid = toUid,
            assetType = normType,
            amount = amount,
            reason = reason,
        )
    }
    if (result.success) {
        handler.postTransferSync(
            fromUid,
            toUid,
            -amount,
            amount,
            result.fromBalanceAfter,
            result.toBalanceAfter,
            "Mail:exchange",
        )
    }
    return result
}

private suspend fun executeSwapInternal(
    actorUid: String,
    actorName: String,
    sideAUid: String,
    assetTypeA: String,
    amountA: Int,
    sideBUid: String,
    assetTypeB: String,
    amountB: Int,
    reason: String,
): MdtStorage.MailAssetSwapResult {
    if (!isDatabaseFeatureEnabled(DatabaseFeature.Mail)) {
        return MdtStorage.MailAssetSwapResult(false, "feature_disabled", "游戏内邮件及资产交换功能已被管理员暂停。")
    }
    val normA = assetTypeA.trim().uppercase()
    val normB = assetTypeB.trim().uppercase()
    val handlerA = MAIL_EXCHANGE_ASSET_HANDLER_MAP[normA]
        ?: return MdtStorage.MailAssetSwapResult(false, "unsupported_asset", "未注册的计数型资产类型：$assetTypeA")
    val handlerB = MAIL_EXCHANGE_ASSET_HANDLER_MAP[normB]
        ?: return MdtStorage.MailAssetSwapResult(false, "unsupported_asset", "未注册的计数型资产类型：$assetTypeB")
    if (amountA <= 0 || amountA > handlerA.maxPerExchange || amountB <= 0 || amountB > handlerB.maxPerExchange) {
        return MdtStorage.MailAssetSwapResult(false, "invalid_amount", "交换数量超出单次允许范围。")
    }
    val result = db {
        MdtStorage.swapCountableAssets(
            actorUid = actorUid,
            actorName = actorName,
            sideAUid = sideAUid,
            assetTypeA = normA,
            amountA = amountA,
            sideBUid = sideBUid,
            assetTypeB = normB,
            amountB = amountB,
            reason = reason,
        )
    }
    if (result.success) {
        if (normA == normB) {
            handlerA.postTransferSync(
                sideAUid,
                sideBUid,
                amountB - amountA,
                amountA - amountB,
                result.sideAFromAfter,
                result.sideAToAfter,
                "Mail:exchange",
            )
        } else {
            handlerA.postTransferSync(
                sideAUid,
                sideBUid,
                -amountA,
                amountA,
                result.sideAFromAfter,
                result.sideAToAfter,
                "Mail:exchange",
            )
            handlerB.postTransferSync(
                sideBUid,
                sideAUid,
                -amountB,
                amountB,
                result.sideBFromAfter,
                result.sideBToAfter,
                "Mail:exchange",
            )
        }
    }
    return result
}

fun supportedCountableExchangeAssets(): Set<String> = MAIL_EXCHANGE_ASSET_HANDLER_MAP.keys

fun canAccessCountableAssetExchange(player: Player): Boolean =
    canManageMail(resolveMailIdentity(player))

suspend fun getCountableAssetBalance(uid: String, assetType: String): Int = db {
    MdtStorage.getCountableAssetBalance(uid, assetType)
}

suspend fun exchangeCountableAsset(
    operator: Player,
    fromUid: String,
    toUid: String,
    assetType: String,
    amount: Int,
    reason: String = "",
): MdtStorage.MailAssetExchangeResult {
    val identity = resolveMailIdentity(operator)
    if (!canManageMail(identity)) {
        return MdtStorage.MailAssetExchangeResult(
            false,
            "forbidden",
            "权限不足：仅 3++ 及以上权限管理员可调用计数型资产交换接口。",
        )
    }
    return executeExchangeInternal(
        actorUid = identity!!.subjectUid,
        actorName = plainPlayerDisplayName(operator),
        fromUid = fromUid,
        toUid = toUid,
        assetType = assetType,
        amount = amount,
        reason = reason,
    )
}

suspend fun exchangeCountableAssetByOperatorUid(
    operatorUid: String,
    operatorName: String,
    fromUid: String,
    toUid: String,
    assetType: String,
    amount: Int,
    reason: String = "",
): MdtStorage.MailAssetExchangeResult {
    if (!isSystemOrPersistentAdmin3PlusPlus(operatorUid)) {
        return MdtStorage.MailAssetExchangeResult(
            false,
            "forbidden",
            "权限不足：仅 console/system 或 3++ 及以上正式账号主体可调用计数型资产交换接口。",
        )
    }
    return executeExchangeInternal(
        actorUid = operatorUid,
        actorName = operatorName.ifBlank { operatorUid },
        fromUid = fromUid,
        toUid = toUid,
        assetType = assetType,
        amount = amount,
        reason = reason,
    )
}

suspend fun swapCountableAssets(
    operator: Player,
    sideAUid: String,
    assetTypeA: String,
    amountA: Int,
    sideBUid: String,
    assetTypeB: String,
    amountB: Int,
    reason: String = "",
): MdtStorage.MailAssetSwapResult {
    val identity = resolveMailIdentity(operator)
    if (!canManageMail(identity)) {
        return MdtStorage.MailAssetSwapResult(
            false,
            "forbidden",
            "权限不足：仅 3++ 及以上权限管理员可调用计数型资产交换接口。",
        )
    }
    return executeSwapInternal(
        actorUid = identity!!.subjectUid,
        actorName = plainPlayerDisplayName(operator),
        sideAUid = sideAUid,
        assetTypeA = assetTypeA,
        amountA = amountA,
        sideBUid = sideBUid,
        assetTypeB = assetTypeB,
        amountB = amountB,
        reason = reason,
    )
}

suspend fun swapCountableAssetsByOperatorUid(
    operatorUid: String,
    operatorName: String,
    sideAUid: String,
    assetTypeA: String,
    amountA: Int,
    sideBUid: String,
    assetTypeB: String,
    amountB: Int,
    reason: String = "",
): MdtStorage.MailAssetSwapResult {
    if (!isSystemOrPersistentAdmin3PlusPlus(operatorUid)) {
        return MdtStorage.MailAssetSwapResult(
            false,
            "forbidden",
            "权限不足：仅 console/system 或 3++ 及以上正式账号主体可调用计数型资产交换接口。",
        )
    }
    return executeSwapInternal(
        actorUid = operatorUid,
        actorName = operatorName.ifBlank { operatorUid },
        sideAUid = sideAUid,
        assetTypeA = assetTypeA,
        amountA = amountA,
        sideBUid = sideBUid,
        assetTypeB = assetTypeB,
        amountB = amountB,
        reason = reason,
    )
}

command("mail", "打开游戏内邮件系统") {
    aliases = listOf("邮箱", "邮件", "mailadmin")
    usage = "[admin]"
    body {
        val p = player ?: returnReply("[red]该指令仅支持游戏内玩家使用。".with())
        val preferAdmin = arg.firstOrNull()?.equals("admin", ignoreCase = true) == true
        openMailRootMenu(p, preferAdmin)
    }
}
