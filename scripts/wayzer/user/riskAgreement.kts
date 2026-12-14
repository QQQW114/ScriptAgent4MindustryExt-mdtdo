@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreLibrary/db", "扩展玩法协议签署记录独立数据表")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("coreMindustry/menu", "授权协议 MenuV4 界面")

package wayzer.user

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import coreLib.db.DBApi
import coreLibrary.lib.with
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.divider
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.seconds

name = "扩展娱乐玩法风险与成年确认协议"

private val trustLevel = contextScript<TrustLevel>()

private val agreementEnabled by config.key(
    true,
    "是否启用扩展/高随机娱乐玩法进入前的 18+ 授权协议确认（默认开启）"
)
private val agreementVersion by config.key(
    "v1",
    "当前协议版本号（修改版本号可要求玩家重新确认一次）"
)
private val guardianContact by config.key(
    "服主 QQ：3571850781（或官方 QQ 群管理员）",
    "监护人协助限制账号与合规反馈渠道（展示在协议页与弹窗中）"
)

private val AGREEMENT_TIME_FMT = DateTimeFormatter
    .ofPattern("yyyy-MM-dd HH:mm")
    .withZone(MdtStorage.SHANGHAI_ZONE)

private object MdtRiskAgreements : Table("MdtRiskAgreements") {
    val uid = varchar("uid", 64)
    val version = varchar("version", 32).default("v1")
    val agreedAtMs = long("agreedAtMs").default(0L)
    val playerName = varchar("playerName", 64).default("")
    val featureName = varchar("featureName", 64).default("")
    override val primaryKey = PrimaryKey(uid)
}

DBApi.registerTable(MdtRiskAgreements)

data class RiskAgreementRecord(
    val uid: String,
    val version: String,
    val agreedAtMs: Long,
    val playerName: String,
    val featureName: String,
)

private val recordCache: Cache<String, RiskAgreementRecord> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterAccess(Duration.ofHours(12))
    .build()
private val missingMarker = RiskAgreementRecord("", "", 0L, "", "")

private fun currentVersion(): String = agreementVersion.trim().ifBlank { "v1" }

private fun sanitizeField(raw: String, maxLen: Int): String =
    MenuV4Theme.stripColorMarkup(raw)
        .replace('\n', ' ')
        .replace('\r', ' ')
        .trim()
        .take(maxLen)

fun currentAgreementVersion(): String = currentVersion()

fun guardianContactText(): String = guardianContact.trim().ifBlank { "服主 QQ：3571850781" }

private fun loadAgreementRecordFromDb(uid: String): RiskAgreementRecord? = MdtStorage.inTransaction {
    val row = MdtRiskAgreements.selectAll()
        .where { MdtRiskAgreements.uid eq uid }
        .firstOrNull() ?: return@inTransaction null
    val ver = row[MdtRiskAgreements.version].trim()
    val ts = row[MdtRiskAgreements.agreedAtMs]
    if (ver.isEmpty() || ts <= 0L) return@inTransaction null
    RiskAgreementRecord(
        uid = uid,
        version = ver,
        agreedAtMs = ts,
        playerName = row[MdtRiskAgreements.playerName],
        featureName = row[MdtRiskAgreements.featureName],
    )
}

fun getAgreementRecord(uid: String): RiskAgreementRecord? {
    if (!MdtStorage.isPersistentAccountUid(uid)) return null
    recordCache.getIfPresent(uid)?.let { cached ->
        return cached.takeIf { it.uid.isNotEmpty() }
    }
    val loaded = loadAgreementRecordFromDb(uid)
    recordCache.put(uid, loaded ?: missingMarker)
    return loaded
}

fun hasAcceptedRiskAgreement(uid: String): Boolean {
    if (!agreementEnabled) return true
    val record = getAgreementRecord(uid) ?: return false
    return record.version == currentVersion()
}

fun hasAcceptedRiskAgreement(player: Player): Boolean {
    if (!agreementEnabled) return true
    val data = PlayerData[player]
    if (!data.authed || !MdtStorage.isPersistentAccountUid(data.id)) return false
    return hasAcceptedRiskAgreement(data.id)
}

private suspend fun saveAgreement(player: Player, featureName: String): RiskAgreementRecord {
    val uid = PlayerData[player].id
    val record = RiskAgreementRecord(
        uid = uid,
        version = sanitizeField(currentVersion(), 32).ifEmpty { "v1" },
        agreedAtMs = System.currentTimeMillis(),
        playerName = sanitizeField(player.plainName(), 64),
        featureName = sanitizeField(featureName, 64),
    )
    withContext(Dispatchers.IO) {
        MdtStorage.inTransaction {
            val updated = MdtRiskAgreements.update({ MdtRiskAgreements.uid eq uid }) {
                it[MdtRiskAgreements.version] = record.version
                it[MdtRiskAgreements.agreedAtMs] = record.agreedAtMs
                it[MdtRiskAgreements.playerName] = record.playerName
                it[MdtRiskAgreements.featureName] = record.featureName
            }
            if (updated == 0) {
                MdtRiskAgreements.insert {
                    it[MdtRiskAgreements.uid] = record.uid
                    it[MdtRiskAgreements.version] = record.version
                    it[MdtRiskAgreements.agreedAtMs] = record.agreedAtMs
                    it[MdtRiskAgreements.playerName] = record.playerName
                    it[MdtRiskAgreements.featureName] = record.featureName
                }
            }
        }
    }
    recordCache.put(uid, record)
    return record
}

private suspend fun revokeAgreement(uid: String) {
    withContext(Dispatchers.IO) {
        MdtStorage.inTransaction {
            MdtRiskAgreements.deleteWhere { MdtRiskAgreements.uid eq uid }
        }
    }
    recordCache.put(uid, missingMarker)
}

private fun formatAgreedTime(tsMs: Long): String =
    runCatching { AGREEMENT_TIME_FMT.format(Instant.ofEpochMilli(tsMs)) }.getOrDefault(tsMs.toString())

/**
 * 统一的扩展玩法进入前授权确认入口。
 *
 * 适用于所有带有较强随机性 MDC 增减、抽奖或虚拟模拟盘性质的系统（如高波动签到、抽奖大厅、
 * 商店随机技能、股票模拟盘等）：
 * - 已同意当前版本协议时直接返回 true，不重复弹窗；
 * - 未登录游客提示登录/注册并返回 false；
 * - 首次进入时弹出简洁清晰的非盈利与 18+ 确认页，同意后落库留痕并返回 true。
 */
suspend fun ensureRiskAgreementAccepted(player: Player, featureName: String): Boolean {
    if (!agreementEnabled) return true
    val data = PlayerData[player]
    if (!data.authed || !MdtStorage.isPersistentAccountUid(data.id)) {
        player.sendMessage("[yellow]未登录游客无法使用 [white]$featureName[]，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。")
        return false
    }
    val alreadyAccepted = withContext(Dispatchers.IO) { hasAcceptedRiskAgreement(data.id) }
    if (alreadyAccepted) return true

    var accepted = false
    val ver = currentVersion()
    val contact = guardianContactText()

    MenuV4.openModal(
        player = player,
        title = "扩展娱乐玩法须知与成年确认",
        timeout = 90.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        ui {
            val agreeAct = action("risk_agree_accept") {
                accepted = true
                selfModal.close()
            }
            val declineAct = action("risk_agree_decline") {
                accepted = false
                selfModal.close()
            }

            responsiveModal(
                desktopWidth = 640f,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 14f,
            ) {
                table(align = "left", cell = { growX(); padBottom(4f) }) {
                    label(
                        text = "[gold]进入 [white]$featureName[gold] 前，请先阅读并确认[]",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                    pillTag(
                        text = "协议 $ver",
                        accentBarColor = MenuV4Theme.ACCENT,
                        cell = { padLeft(8f) },
                    )
                }
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 4f)
                row()
                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 10f, cell = { growX(); padBottom(8f) }) {
                    label(
                        text = buildString {
                            appendLine("[gold]1. 免费开源社区服：[]本服为个人兴趣自费维护，不设充值、赞助或任何现实资金往来。")
                            appendLine("[gold]2. 纯虚构娱乐积分：[]MDC、抽卡道具与模拟仓位均无现实价值，不可兑换现金；严禁玩家私下交易。")
                            appendLine("[gold]3. 随机波动提醒：[]高波动签到、抽奖、随机 MDC 技能与模拟盘存在随机增减，纯属娱乐切勿上头。")
                            appendLine("[gold]4. 18 周岁自愿确认：[]请确认你已年满 [yellow]18 周岁[]；未满 18 岁请勿使用该类扩展功能（仍可正常游玩主对局与稳妥签到）。")
                            append("[lightgray]监护人如需协助限制账号游玩，请联系：[white]$contact[]")
                        },
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                label(
                    text = "[lightgray]本次同意仅需确认一次（记录版本号与时间），之后可随时输入 [gold]/agreement[] 查看或撤销。[]",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(8f) },
                )
                row()
                table(cell = { growX() }) {
                    button(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认已满 18 周岁并同意进入"),
                        icon = "ok",
                        placeholder = "ok",
                        style = "flatBordert",
                        action = agreeAct,
                        cell = { growX(); height(42f); padRight(8f) },
                    )
                    button(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "未满 18 岁 / 暂不进入"),
                        icon = "cancel",
                        placeholder = "cancel",
                        style = "flatBordert",
                        action = declineAct,
                        cell = { growX(); height(42f) },
                    )
                }
            }
        }
    }

    if (!accepted) {
        player.sendMessage("[yellow]未同意扩展玩法确认协议，已取消进入 [white]$featureName[]；你仍可正常游玩主游戏及基础功能。")
        return false
    }
    saveAgreement(player, featureName)
    MenuV4Toast.info(player, "[green]已记录扩展玩法确认协议（$ver）", 3f)
    return true
}

/**
 * 独立的“授权协议与社区规则”查看页（/agreement）。
 */
suspend fun openAgreementPage(player: Player) {
    val data = PlayerData[player]
    val authed = data.authed && MdtStorage.isPersistentAccountUid(data.id)
    val ver = currentVersion()
    val contact = guardianContactText()

    MenuV4.open(
        player = player,
        title = "社区规则与扩展玩法授权协议",
        timeout = 120.seconds,
        fillScreen = true,
    ) {
        val selfMenu = this
        var record by state(if (authed) withContext(Dispatchers.IO) { getAgreementRecord(data.id) } else null)
        val isCurrentAccepted = record != null && record!!.version == ver

        ui {
            val agreeAct = action("agreement_page_accept") {
                if (!authed) {
                    MenuV4Toast.info(player, "[yellow]请先 /login 或 /register 登录账号后再签署协议。", 3f)
                    return@action
                }
                record = saveAgreement(player, "协议页主动确认")
                MenuV4Toast.info(player, "[green]已签署扩展玩法确认协议（$ver）", 3f)
                selfMenu.refresh()
            }
            val revokeAct = action("agreement_page_revoke") {
                if (!authed) return@action
                val ok = MenuV4.confirm(
                    player = player,
                    title = "撤销扩展玩法确认",
                    message = "撤销后，下次进入高波动签到、抽奖、随机 MDC 技能或模拟盘前需重新确认本协议。确认撤销吗？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.WARNING, "确认撤销"),
                    cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                ) == true
                if (!ok) return@action
                revokeAgreement(data.id)
                record = null
                MenuV4Toast.info(player, "[yellow]已撤销扩展玩法授权协议。", 3f)
                selfMenu.refresh()
            }

            pane(style = "smallPane", align = "top", cell = { grow() }) {
            responsiveListColumn {
                table(align = "left", cell = { growX(); padBottom(6f) }) {
                    label(
                        text = "[gold]MDT DO 社区规则与扩展玩法授权协议[]",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                    pillTag(
                        text = when {
                            !authed -> "未登录"
                            isCurrentAccepted -> "已确认 ($ver)"
                            else -> "未确认"
                        },
                        accentBarColor = when {
                            !authed -> MenuV4Theme.TEXT_MUTED
                            isCurrentAccepted -> MenuV4Theme.SUCCESS
                            else -> MenuV4Theme.WARNING
                        },
                        cell = { padLeft(8f) },
                    )
                }
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 4f)
                row()

                accentGroupHeading("一、非盈利开源定位与虚拟积分说明", MenuV4Theme.INFO)
                row()
                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 10f, cell = { growX(); padBottom(8f) }) {
                    label(
                        text = buildString {
                            appendLine("• 本服为个人兴趣自费运营的 Mindustry 开源联机社区服，不向任何玩家收费、不接受赞助换特权。")
                            appendLine("• 服内 MDC、抽奖道具、称号与模拟盘仓位均为纯娱乐虚拟数值，无任何现实财产价值，不可反向提现。")
                            append("• 严禁玩家在服内或群内以现金、红包、游戏皮肤等任何现实对价买卖或变相倒卖 MDC。")
                        },
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()

                accentGroupHeading("二、适用本协议的扩展娱乐玩法与 18 周岁提示", MenuV4Theme.ACCENT)
                row()
                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 10f, cell = { growX(); padBottom(8f) }) {
                    label(
                        text = buildString {
                            appendLine("• 适用范围：高波动签到（运气波动 / 久留美模式）、抽奖大厅（/lottery）、商店随机 MDC 玩法以及股票模拟盘等具有随机 MDC 波动的系统。")
                            appendLine("• 成年确认：点击同意即表示你已知晓上述玩法的随机娱乐性质，并确认自己已年满 [yellow]18 周岁[]。")
                            append("• 未满 18 周岁提示：未满 18 周岁的玩家请勿使用上述扩展随机功能，但仍可自由体验常规联机对局、稳妥签到与基础技能。监护人如需协助限制账号，请联系 [white]$contact[]。")
                        },
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()

                accentGroupHeading("三、社区行为底线与当前签署状态", MenuV4Theme.SUCCESS)
                row()
                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 10f, cell = { growX(); padBottom(8f) }) {
                    val statusLine = when {
                        !authed -> "[yellow]当前状态：未登录游客（请先使用 /login 或 /register）。[]"
                        isCurrentAccepted -> "[green]当前状态：已签署版本 ${record!!.version}（签署时间：${formatAgreedTime(record!!.agreedAtMs)}，触发入口：${record!!.featureName.ifBlank { "协议页" }}）。[]"
                        record != null -> "[yellow]当前状态：曾签署旧版本 ${record!!.version}，当前协议已更新至 $ver，需重新确认。[]"
                        else -> "[yellow]当前状态：尚未签署本协议（不影响主对局与稳妥签到）。[]"
                    }
                    label(
                        text = buildString {
                            appendLine("• 禁止在聊天、论坛、Wiki、逻辑屏或像素画板中发布违法、低俗色情、涉政或恶意开盒挂人内容。")
                            append(statusLine)
                        },
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()

                if (authed) {
                    table(cell = { growX(); padTop(4f) }) {
                        if (!isCurrentAccepted) {
                            button(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认已满 18 周岁并同意协议"),
                                icon = "ok",
                                placeholder = "ok",
                                style = "flatBordert",
                                action = agreeAct,
                                cell = { growX(); height(42f) },
                            )
                        } else {
                            button(
                                text = MenuV4Theme.tint(MenuV4Theme.WARNING, "撤销同意（停用扩展随机玩法）"),
                                icon = "cancel",
                                placeholder = "cancel",
                                style = "flatBordert",
                                action = revokeAct,
                                cell = { growX(); height(42f) },
                            )
                        }
                    }
                }
            }
            }
        }
    }
}

private fun resolveQueryUid(raw: String): String? {
    val fixed = raw.trim()
    if (fixed.isEmpty()) return null
    if (MdtStorage.isPersistentAccountUid(fixed)) return fixed
    PlayerData.findByShortId(fixed)?.takeIf { MdtStorage.isPersistentAccountUid(it.id) }?.let { return it.id }
    if (Regex("\\d{5,12}").matches(fixed)) {
        MdtStorage.findAccountByQq(fixed)?.let { return MdtStorage.accountSubjectUid(it.id) }
    }
    return null
}

command("agreement", "查看扩展娱乐玩法风险与 18+ 授权协议页面") {
    aliases = listOf("协议", "授权协议", "合规协议", "riskagreement")
    usage = "[check <玩家3位ID/QQ/account:id>]"
    body {
        val sub = arg.firstOrNull()?.lowercase()
        if (sub in setOf("check", "query", "查", "查询")) {
            val op = player
            if (op != null && !with(trustLevel) { isSeniorAdminOrHigher(op) }) {
                returnReply("[red]权限不足：仅 4- 常务管理、4 级管理员或控制台可查询他人协议状态。".with())
            }
            val targetArg = arg.getOrNull(1) ?: returnReply("[yellow]用法：/agreement check <玩家3位ID/QQ/account:id>".with())
            val (uid, rec) = withContext(Dispatchers.IO) {
                val resolved = resolveQueryUid(targetArg)
                resolved to (resolved?.let(::getAgreementRecord))
            }
            if (uid == null) {
                returnReply("[red]未找到对应已注册账号：{target}".with("target" to targetArg))
            }
            if (rec == null) {
                returnReply("[yellow]账号 {uid} 尚未签署扩展玩法授权协议（当前要求版本：{ver}）。".with("uid" to uid, "ver" to currentVersion()))
            }
            val validText = if (rec.version == currentVersion()) "[green]有效" else "[yellow]旧版本(需重签)"
            returnReply(
                "[cyan]账号 {uid} 协议记录：[]版本 [white]{ver}[]（{valid}），签署时间 [white]{time}[]，触发入口 [white]{feat}[]。"
                    .with(
                        "uid" to uid,
                        "ver" to rec.version,
                        "valid" to validText,
                        "time" to formatAgreedTime(rec.agreedAtMs),
                        "feat" to rec.featureName.ifBlank { "协议页" },
                    )
            )
        }
        val p = player ?: returnReply("[cyan]扩展玩法授权协议状态：enabled={en}, version={ver}, contact={ct}".with(
            "en" to agreementEnabled,
            "ver" to currentVersion(),
            "ct" to guardianContactText(),
        ))
        openAgreementPage(p)
    }
}
