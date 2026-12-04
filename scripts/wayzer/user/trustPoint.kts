@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")

package wayzer.user

import wayzer.lib.DatabaseFeature
import wayzer.lib.MdcGrantedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.TrustPointChangedEvent
import wayzer.lib.isDatabaseFeatureEnabled
import java.time.Duration
import java.time.Instant

private val CREDIT_SHORT_NAME = "MDC"
private val CREDIT_FULL_NAME = "MDT DO Credit"
private val RED_PACKET_EXPIRE_MILLIS = 10 * 60_000L
private val MAX_RED_PACKET_SHARES = 50
private val MAX_RED_PACKET_TOTAL = 500
private val GUEST_MDC_REQUIRED_MSG =
    "[yellow]未登录游客无法使用 MDC 经济，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。"
private val notifyMdcChange by config.key(true, "MDC变化时是否给在线玩家发送简短提示")

private fun credit(amount: Int): String = "$amount $CREDIT_SHORT_NAME"
private fun creditName(): String = "$CREDIT_SHORT_NAME（$CREDIT_FULL_NAME）"

private val currentPointCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

private fun mdcTransferEnabled(): Boolean =
    isDatabaseFeatureEnabled(DatabaseFeature.MdcTransferAndRedPacket)

private fun mdcTransferDisabledMessage(): String =
    "[yellow]MDC转账与红包功能已被管理员关闭，请联系管理员。"

/**
 * 仅已认证账号主体（account:<id>）可持有、获取、展示与流转 MDC。
 * 未登录游客的游戏 UUID 不可读/写/消费/收款，阻断冒用他人 UUID 继承或转走 MDC。
 */
fun isMdcAccountUid(uid: String): Boolean =
    uid.startsWith("account:") && (uid.substringAfter("account:").toIntOrNull()?.let { it > 0 } == true)

fun isMdcAuthed(player: Player): Boolean {
    val data = PlayerData[player]
    return data.authed && isMdcAccountUid(data.id)
}

fun getTrustPoints(uid: String): Int =
    if (isMdcAccountUid(uid)) MdtStorage.getTrustPoints(uid) else 0

fun getTotalTrustPoints(uid: String): Int =
    if (isMdcAccountUid(uid)) MdtStorage.getTotalTrustPoints(uid) else 0

fun getCachedTrustPoints(uid: String): Int =
    if (isMdcAccountUid(uid)) currentPointCache.getOrPut(uid) { MdtStorage.getTrustPoints(uid) } else 0

/**
 * 仅当调用方已确认 gameUuid 原先就绑定在 targetAccountUid 下（如自动登录匹配 UUID+USID，
 * 或手动登录前该 UUID 已绑定到同一账号）时调用：将该 UUID 历史上残留的当前/累计 MDC
 * 一次性并回账号并清理缓存。
 * 禁止对未绑定或刚新绑定的 UUID 调用，防止他人冒用历史游客 UUID 登录/注册自己账号后窃取残留 MDC。
 */
fun migrateBoundUuidMdcToAccount(gameUuid: String, targetAccountUid: String): MdtStorage.TrustPointMigrationResult? {
    if (gameUuid.isBlank() || gameUuid == "[LOCAL]" || !isMdcAccountUid(targetAccountUid)) return null
    if (gameUuid == targetAccountUid) return null
    val result = runCatching { MdtStorage.migrateTrustPoints(gameUuid, targetAccountUid) }
        .onFailure { logger.warning("[MDC] 并回历史残留失败 uuid=$gameUuid account=$targetAccountUid: ${it.message}") }
        .getOrNull() ?: return null
    currentPointCache.remove(gameUuid)
    currentPointCache.remove(targetAccountUid)
    if (result.changed) emitTrustPointChanged(setOf(gameUuid, targetAccountUid))
    return result
}

private fun emitTrustPointChanged(uid: String) {
    launch { TrustPointChangedEvent(setOf(uid)).emitAsync() }
}

private fun emitTrustPointChanged(uids: Set<String>) {
    if (uids.isNotEmpty()) launch { TrustPointChangedEvent(uids).emitAsync() }
}

/**
 * MDC“发放”统计事件：只统计新发放给已登录账号主体的正向金额。
 * 转账（transferTrustPoints）、红包领取/退回（MdtStorage 内流转）、面对面读博结算
 * （addCurrentTrustPoints，本金回流）都不经过这里，避免把存量流转算成新发放。
 */
private fun emitMdcGranted(uid: String, amount: Int, desc: String) {
    if (amount <= 0 || !uid.startsWith("account:")) return
    launch { MdcGrantedEvent(uid, amount, desc).emitAsync() }
}

private fun onlinePlayerByUid(uid: String): Player? =
    Groups.player.find { PlayerData[it].id == uid }

private fun mdcChangeReason(desc: String, amount: Int): String {
    val fixed = desc.trim()
    return when {
        fixed.isBlank() -> if (amount >= 0) "MDC获得" else "MDC消耗"
        fixed == "admin" -> "管理员调整"
        fixed == "transfer" -> "转账"
        fixed == "GameContribution" -> "本局贡献"
        fixed.startsWith("RewardBatch") -> "奖励"
        fixed.startsWith("Achievement:") -> "成就奖励"
        fixed.startsWith("Skill:") -> if (amount >= 0) "技能奖励" else "技能消耗"
        fixed == "Lottery:redpacket" -> "全服共振红包"
        fixed.startsWith("Lottery:") -> if (amount >= 0) "抽奖奖励" else "抽奖消耗"
        fixed.startsWith("Shop:") -> "商店购买"
        fixed.startsWith("RedPacket:send") -> "红包发送"
        fixed.startsWith("RedPacket:grab") -> "红包领取"
        fixed.startsWith("RedPacket:return") -> "红包退回"
        else -> fixed.take(24)
    }
}

private fun notifyMdcChanged(uid: String, amount: Int, desc: String, newPoints: Int? = null) {
    if (!notifyMdcChange || amount == 0) return
    // 本局贡献结算已有更完整的个人结算提示与全服排行，避免重复刷屏。
    if (desc == "GameContribution") return
    val sign = if (amount > 0) "+" else ""
    val color = if (amount > 0) "[green]" else "[red]"
    val balance = newPoints?.let { "[gray] 当前：[white]$it" } ?: ""
    val message = "[gold]MDC$color$sign$amount[gray]（${mdcChangeReason(desc, amount)}）$balance"
    launch(Dispatchers.game) {
        onlinePlayerByUid(uid)?.sendMessage(message)
    }
}

private fun setCachedTrustPoints(uid: String, value: Int) {
    currentPointCache[uid] = value
}

fun addTrustPoints(uid: String, amount: Int, desc: String = ""): Int {
    if (amount == 0 || !isMdcAccountUid(uid)) return getTrustPoints(uid)
    val oldPoints = getCachedTrustPoints(uid)
    val newPoints = MdtStorage.addTrustPoints(uid, amount)
    setCachedTrustPoints(uid, newPoints)
    notifyMdcChanged(uid, newPoints - oldPoints, desc, newPoints)
    emitMdcGranted(uid, amount, desc)
    emitTrustPointChanged(uid)
    return newPoints
}

fun addTrustPointsBatch(rewards: Map<String, Int>, desc: String = ""): Map<String, Int> {
    val fixed = rewards.filter { (uid, amount) -> isMdcAccountUid(uid) && amount > 0 }
    if (fixed.isEmpty()) return emptyMap()
    val newPoints = MdtStorage.addTrustPointsBatch(fixed)
    newPoints.forEach { (uid, newValue) ->
        setCachedTrustPoints(uid, newValue)
        notifyMdcChanged(uid, fixed[uid] ?: 0, desc, newValue)
        emitMdcGranted(uid, fixed[uid] ?: 0, desc)
    }
    emitTrustPointChanged(newPoints.keys)
    return newPoints
}

fun addCurrentTrustPoints(uid: String, amount: Int, desc: String = ""): Int {
    if (amount == 0 || !isMdcAccountUid(uid)) return getTrustPoints(uid)
    val oldPoints = getCachedTrustPoints(uid)
    val newPoints = MdtStorage.addCurrentTrustPoints(uid, amount)
    setCachedTrustPoints(uid, newPoints)
    notifyMdcChanged(uid, newPoints - oldPoints, desc, newPoints)
    emitTrustPointChanged(uid)
    return newPoints
}

fun spendTrustPoints(uid: String, amount: Int, desc: String = ""): Boolean {
    if (amount <= 0) return true
    if (!isMdcAccountUid(uid)) return false
    val oldPoints = getCachedTrustPoints(uid)
    val success = MdtStorage.spendTrustPoints(uid, amount)
    if (success) {
        val newPoints = (oldPoints - amount).coerceAtLeast(0)
        setCachedTrustPoints(uid, newPoints)
        notifyMdcChanged(uid, -amount, desc, newPoints)
        emitTrustPointChanged(uid)
    }
    return success
}

fun transferTrustPoints(fromUid: String, toUid: String, amount: Int, desc: String = ""): Boolean {
    if (!mdcTransferEnabled()) return false
    if (!isMdcAccountUid(fromUid) || !isMdcAccountUid(toUid)) return false
    if (amount <= 0 || fromUid == toUid) return false
    val oldFrom = getCachedTrustPoints(fromUid)
    val oldTo = getCachedTrustPoints(toUid)
    val success = MdtStorage.transferTrustPoints(fromUid, toUid, amount)
    if (success) {
        val newFrom = (oldFrom - amount).coerceAtLeast(0)
        val newTo = oldTo + amount
        setCachedTrustPoints(fromUid, newFrom)
        setCachedTrustPoints(toUid, newTo)
        notifyMdcChanged(fromUid, -amount, desc, newFrom)
        notifyMdcChanged(toUid, amount, desc, newTo)
        emitTrustPointChanged(fromUid)
        emitTrustPointChanged(toUid)
    }
    return success
}

fun setTrustPoints(uid: String, value: Int): Int {
    if (!isMdcAccountUid(uid)) return 0
    val oldPoints = getCachedTrustPoints(uid)
    val newValue = MdtStorage.setTrustPoints(uid, value)
    setCachedTrustPoints(uid, newValue)
    val delta = newValue - oldPoints
    if (delta > 0) emitMdcGranted(uid, delta, "admin")
    notifyMdcChanged(uid, delta, "admin", newValue)
    emitTrustPointChanged(uid)
    return newValue
}

fun setTotalTrustPoints(uid: String, value: Int): Int {
    if (!isMdcAccountUid(uid)) return 0
    val newValue = MdtStorage.setTotalTrustPoints(uid, value)
    emitTrustPointChanged(uid)
    return newValue
}

private data class AdminPointTarget(
    val uid: String,
    val name: String,
    val rawInputUid: String,
    val mappedFromGameUuid: Boolean = false,
)

private val qqDigitsRegex = Regex("\\d{5,12}")

private fun resolveAdminPointTarget(text: String): AdminPointTarget {
    val fixed = text.trim()
    val data = PlayerData.findByShortId(fixed)
    if (data != null) {
        val name = displayName(data)
        if (isMdcAccountUid(data.id)) {
            return AdminPointTarget(data.id, name, data.id)
        }
        val boundAccount = MdtStorage.getAccountForGameUuid(data.uuid)
        if (boundAccount != null) {
            return AdminPointTarget(
                uid = MdtStorage.accountSubjectUid(boundAccount.id),
                name = name,
                rawInputUid = data.uuid,
                mappedFromGameUuid = true,
            )
        }
        return AdminPointTarget(data.id, name, data.uuid)
    }
    if (isMdcAccountUid(fixed)) {
        val accountId = fixed.substringAfter("account:").toIntOrNull()
        val exists = accountId != null && MdtStorage.findAccountById(accountId) != null
        if (!exists) {
            return AdminPointTarget("missing:$fixed", fixed, fixed)
        }
        return AdminPointTarget(fixed, MdtStorage.getSubjectName(fixed) ?: fixed, fixed)
    }
    MdtStorage.getAccountForGameUuid(fixed)?.let { account ->
        val accountUid = MdtStorage.accountSubjectUid(account.id)
        val name = MdtStorage.getSubjectName(accountUid) ?: MdtStorage.getSubjectName(fixed) ?: fixed
        return AdminPointTarget(accountUid, name, fixed, mappedFromGameUuid = true)
    }
    if (qqDigitsRegex.matches(fixed)) {
        MdtStorage.findAccountByQq(fixed)?.let { account ->
            val accountUid = MdtStorage.accountSubjectUid(account.id)
            val name = MdtStorage.getSubjectName(accountUid) ?: "QQ:${account.qq}"
            return AdminPointTarget(accountUid, name, fixed)
        }
    }
    return AdminPointTarget(fixed, MdtStorage.getSubjectName(fixed) ?: fixed, fixed)
}

private fun resolveKnownPlayerData(text: String): PlayerData? = PlayerData.findByShortId(text.trim())

private fun displayName(data: PlayerData): String = data.player?.name ?: data.name

private fun positiveIntOrNull(text: String): Int? = text.toIntOrNull()?.takeIf { it > 0 }

private fun expireRedPacketsAndNotify() {
    val expired = MdtStorage.expireRedPackets()
    expired.forEach { packet ->
        if (packet.remainingAmount > 0 && isMdcAccountUid(packet.senderUid)) {
            val newPoints = getTrustPoints(packet.senderUid)
            setCachedTrustPoints(packet.senderUid, newPoints)
            notifyMdcChanged(packet.senderUid, packet.remainingAmount, "RedPacket:return", newPoints)
            emitTrustPointChanged(packet.senderUid)
            launch(Dispatchers.game) {
                onlinePlayerByUid(packet.senderUid)?.sendMessage(
                    "[yellow]红包 #[white]${packet.id}[yellow] 已过期，退回 [white]${credit(packet.remainingAmount)}"
                )
            }
        }
    }
}

private fun redPacketBrief(packet: MdtStorage.RedPacketRecord): String =
    "#${packet.id} ${packet.senderName} ${packet.remainingShares}/${packet.totalShares}份 ${credit(packet.remainingAmount)}/${credit(packet.totalAmount)} ${packet.status}"

private fun redPacketSettlementMessage(packetId: Int, claims: List<MdtStorage.RedPacketClaimRecord>): String {
    if (claims.isEmpty()) return "[gold]红包 #[white]$packetId[gold] 已结算，但没有领取记录。"
    val claimList = claims.sortedBy { it.claimedAt }
        .joinToString("，") { "[white]${it.claimerName}[gray](${credit(it.amount)})" }
        .take(240)
    val ranking = claims.sortedWith(
        compareByDescending<MdtStorage.RedPacketClaimRecord> { it.amount }
            .thenBy { it.claimedAt }
    )
    val king = ranking.first()
    val rankText = ranking.take(5).mapIndexed { index, claim ->
        "[white]${index + 1}.[gold]${claim.claimerName}[gray](${credit(claim.amount)})"
    }.joinToString("  ")
    return """
        |[gold]红包 #[white]$packetId[gold] 已被抢完！
        |[cyan]领奖者：[gray]$claimList
        |[orange]手气王：[white]${king.claimerName}[orange] 抢到 [gold]${credit(king.amount)}
        |[gray]手气榜：$rankText
    """.trimMargin()
}

onEnable {
    launch(Dispatchers.IO) {
        while (true) {
            delay(60_000)
            runCatching { expireRedPacketsAndNotify() }
                .onFailure { logger.warning("[MDC] 定时结算过期红包失败: ${it.message}") }
        }
    }
}

command("points", "查看自己的MDC余额") {
    aliases = listOf("积分", "mdc", "credit")
    attr(ClientOnly)
    body {
        val p = player!!
        if (!isMdcAuthed(p)) {
            returnReply(GUEST_MDC_REQUIRED_MSG.with())
        }
        val uid = PlayerData[p].id
        val transactionText = if (mdcTransferEnabled()) {
            "[gray]转账：/pay <玩家3位ID> <数量> [留言]\n[gray]红包：/redpacket <总MDC> <份数> [留言]；/grab <红包ID>"
        } else {
            "[yellow]当前MDC转账与红包功能已关闭。"
        }
        reply(
            """
                |[cyan]货币：[white]${creditName()}
                |[cyan]当前MDC：[white]${getTrustPoints(uid)}
                |[cyan]累计MDC：[white]${getTotalTrustPoints(uid)}
                |$transactionText
            """.trimMargin().with()
        )
    }
}

command("pay", "向其他玩家转账MDC") {
    usage = "<玩家id/3位id> <数量> [留言]"
    aliases = listOf("transfer", "转账", "付款", "mdcpay")
    attr(ClientOnly)
    body {
        if (!mdcTransferEnabled()) returnReply(mdcTransferDisabledMessage().with())
        if (arg.size < 2) replyUsage()
        val sender = player!!
        val senderData = PlayerData[sender]
        if (!isMdcAuthed(sender)) {
            returnReply("[yellow]未登录游客无法转账 MDC，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。".with())
        }
        val targetData = resolveKnownPlayerData(arg[0])
            ?: returnReply("[red]未找到目标玩家，请使用在线/最近玩家的3位ID或UUID".with())
        if (!targetData.authed || !isMdcAccountUid(targetData.id)) {
            returnReply("[yellow]目标玩家尚未登录账号，无法向未登录游客转账；请对方先使用 [gold]/login[] 或 [gold]/register[]。".with())
        }
        val amount = positiveIntOrNull(arg[1]) ?: returnReply("[red]数量必须是正整数".with())
        if (senderData.id == targetData.id) returnReply("[red]不能给自己转账".with())
        if (getTrustPoints(senderData.id) < amount) {
            returnReply("[red]MDC不足：需要 ${credit(amount)}，当前 ${credit(getTrustPoints(senderData.id))}".with())
        }
        if (!transferTrustPoints(senderData.id, targetData.id, amount, "transfer")) {
            returnReply("[red]转账失败，请确认余额和目标玩家".with())
        }
        val note = arg.drop(2).joinToString(" ").trim()
        sender.sendMessage("[green]已向 [white]${displayName(targetData)}[green] 转账 [yellow]${credit(amount)}")
        targetData.player?.sendMessage(
            "[green]你收到了 [white]${sender.name}[green] 的转账：[yellow]${credit(amount)}" +
                    if (note.isBlank()) "" else "\n[gray]留言：$note"
        )
    }
}

command("redpacket", "发MDC红包") {
    usage = "<总MDC> <份数> [留言]"
    aliases = listOf("hongbao", "hb", "红包", "发红包")
    attr(ClientOnly)
    body {
        if (!mdcTransferEnabled()) returnReply(mdcTransferDisabledMessage().with())
        if (arg.size < 2) replyUsage()
        val sender = player!!
        val senderData = PlayerData[sender]
        if (!isMdcAuthed(sender)) {
            returnReply("[yellow]未登录游客无法发红包，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。".with())
        }
        val senderUid = senderData.id
        val total = positiveIntOrNull(arg[0]) ?: returnReply("[red]总MDC必须是正整数".with())
        val shares = positiveIntOrNull(arg[1]) ?: returnReply("[red]份数必须是正整数".with())
        if (total > MAX_RED_PACKET_TOTAL) returnReply("[red]单个红包最多 ${credit(MAX_RED_PACKET_TOTAL)}".with())
        if (shares > MAX_RED_PACKET_SHARES) returnReply("[red]单个红包最多 ${MAX_RED_PACKET_SHARES} 份".with())
        if (total < shares) returnReply("[red]总MDC不能小于份数，否则无法保证每份至少 1 MDC".with())
        if (getTrustPoints(senderUid) < total) {
            returnReply("[red]MDC不足：需要 ${credit(total)}，当前 ${credit(getTrustPoints(senderUid))}".with())
        }
        val message = arg.drop(2).joinToString(" ").trim().ifBlank { "恭喜发财，大吉大利" }
        val expireAt = Instant.now().plusMillis(RED_PACKET_EXPIRE_MILLIS)
        val packet = MdtStorage.createRedPacket(senderUid, sender.plainName(), total, shares, message, expireAt)
            ?: returnReply("[red]红包创建失败，请确认MDC余额、数量和份数".with())
        val newPoints = getTrustPoints(senderUid)
        setCachedTrustPoints(senderUid, newPoints)
        notifyMdcChanged(senderUid, -total, "RedPacket:send", newPoints)
        emitTrustPointChanged(senderUid)
        broadcast(
            """
                |[gold]{sender}[yellow] 发了一个 MDC 红包！
                |[cyan]编号：[white]#{id}  [cyan]总额：[white]{total}  [cyan]份数：[white]{shares}
                |[gray]留言：{msg}
                |[green]输入 [white]/grab {id}[green] 抢红包，10分钟后未抢完自动退回。
            """.trimMargin().with(
                "sender" to sender.name,
                "id" to packet.id,
                "total" to credit(total),
                "shares" to shares,
                "msg" to packet.message,
            )
        )
    }
}

fun isLotterySystemRedPacket(packet: MdtStorage.RedPacketRecord): Boolean =
    packet.senderUid.startsWith("system:lottery")

/** 供抽奖全服共享保底触发：发放系统出资、手气更平均的 MDC 红包，所有已登录账号可通过 /grab 领取。 */
fun createLotterySystemRedPacket(
    totalAmount: Int,
    totalShares: Int,
    message: String,
    waveLabel: String = "",
    expireMillis: Long = RED_PACKET_EXPIRE_MILLIS,
): MdtStorage.RedPacketRecord? {
    val safeTotal = totalAmount.coerceIn(1, MAX_RED_PACKET_TOTAL)
    val safeShares = totalShares.coerceIn(1, safeTotal.coerceAtMost(MAX_RED_PACKET_SHARES))
    val expireAt = Instant.now().plusMillis(expireMillis.coerceAtLeast(60_000L))
    val packet = MdtStorage.createSystemRedPacket(
        senderTag = "system:lottery",
        senderName = "全服共振红包",
        totalAmount = safeTotal,
        totalShares = safeShares,
        message = message.ifBlank { "全服抽奖共振保底回馈，手气更平均！" },
        expireAt = expireAt,
    ) ?: return null
    val wavePrefix = if (waveLabel.isNotBlank()) "[gold][$waveLabel] " else ""
    broadcast(
        """
            |$wavePrefix[gold]★ 系统发放了全服共振 MDC 红包！（手气更平均）
            |[cyan]编号：[white]#${packet.id}  [cyan]总额：[white]${credit(safeTotal)}  [cyan]份数：[white]$safeShares
            |[gray]寄语：${packet.message}
            |[green]所有已登录玩家输入 [white]/grab ${packet.id}[green] 即可领取！
        """.trimMargin().with()
    )
    return packet
}

command("grab", "抢MDC红包") {
    usage = "<红包ID>"
    aliases = listOf("抢红包", "开红包", "抢", "grabredpacket")
    attr(ClientOnly)
    body {
        expireRedPacketsAndNotify()
        val transferOn = mdcTransferEnabled()
        if (arg.isEmpty()) {
            val allPackets = MdtStorage.listRedPackets(8, includeClosed = false)
            val visible = if (transferOn) allPackets else allPackets.filter(::isLotterySystemRedPacket)
            if (visible.isEmpty()) {
                returnReply((if (transferOn) "[yellow]当前没有可抢的红包" else mdcTransferDisabledMessage()).with())
            }
            returnReply(
                "{text}".with(
                    "text" to visible.joinToString("\n", prefix = "[cyan]当前可抢红包：\n") {
                        "[white]${redPacketBrief(it)} [gray]/grab ${it.id}"
                    }
                )
            )
        }
        val id = arg[0].removePrefix("#").toIntOrNull() ?: returnReply("[red]红包ID必须是数字".with())
        val targetPacket = MdtStorage.getRedPacket(id)
        if (!transferOn && (targetPacket == null || !isLotterySystemRedPacket(targetPacket))) {
            returnReply(mdcTransferDisabledMessage().with())
        }
        val p = player!!
        val data = PlayerData[p]
        if (!isMdcAuthed(p)) {
            returnReply("[yellow]游客不能抢红包，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。".with())
        }
        val result = MdtStorage.claimRedPacket(id, data.id, p.plainName())
        val claim = result.claim
        val packet = result.packet
        when {
            result.success && claim != null && packet != null -> {
                val newPoints = getTrustPoints(data.id)
                setCachedTrustPoints(data.id, newPoints)
                val reason = if (isLotterySystemRedPacket(packet)) "Lottery:redpacket" else "RedPacket:grab"
                notifyMdcChanged(data.id, claim.amount, reason, newPoints)
                emitTrustPointChanged(data.id)
                p.sendMessage("[green]你抢到了红包 #[white]$id[green]：[yellow]${credit(claim.amount)}")
                if (packet.status == "finished") {
                    val claims = MdtStorage.listRedPacketClaims(id)
                    broadcast("{text}".with("text" to redPacketSettlementMessage(id, claims)))
                }
            }
            result.reason == "self" -> p.sendMessage("[yellow]不能抢自己发的红包哦")
            result.reason == "claimed" -> p.sendMessage("[yellow]你已经抢过这个红包了")
            result.reason == "not_found" -> p.sendMessage("[red]红包不存在：#$id")
            result.reason == "expired" -> p.sendMessage("[yellow]红包已过期")
            result.reason == "finished" || result.reason == "empty" -> p.sendMessage("[yellow]红包已经被抢完了")
            else -> p.sendMessage("[red]抢红包失败：${result.reason}")
        }
    }
}

command("redpackets", "查看MDC红包列表") {
    aliases = listOf("红包列表", "hblist")
    body {
        expireRedPacketsAndNotify()
        val transferOn = mdcTransferEnabled()
        val includeClosed = arg.firstOrNull()?.lowercase() in setOf("all", "全部")
        val allPackets = MdtStorage.listRedPackets(12, includeClosed = includeClosed)
        val packets = if (transferOn) allPackets else allPackets.filter(::isLotterySystemRedPacket)
        if (!transferOn && packets.isEmpty()) returnReply(mdcTransferDisabledMessage().with())
        if (packets.isEmpty()) returnReply("[yellow]当前没有红包记录".with())
        reply(
            "{text}".with(
                "text" to packets.joinToString("\n", prefix = "[cyan]红包列表：\n") {
                    "[white]${redPacketBrief(it)}"
                }
            )
        )
    }
}

command("trustpoint", "管理指令：查看/修改玩家MDC") {
    usage = "<玩家3位id/UUID/QQ/account:id> [set|add|spend|totalSet|totalAdd] [数量]"
    permission = "wayzer.admin.trustPoint"
    aliases = listOf("tpoint", "改积分", "改mdc")
    body {
        if (player != null && !player!!.hasPermission("wayzer.admin.trustPoint")) {
            returnReply("[red]权限不足：需要MDC管理权限".with())
        }
        if (arg.isEmpty()) replyUsage()
        val target = resolveAdminPointTarget(arg[0])
        val targetUid = target.uid
        val targetName = target.name
        val mappedNote = if (target.mappedFromGameUuid) " [gray](已由游戏UUID自动定位到账号)" else ""
        if (arg.size == 1) {
            if (!isMdcAccountUid(targetUid)) {
                val legacy = MdtStorage.getTrustPointCounts(target.rawInputUid)
                returnReply(
                    """
                        |[cyan]玩家：[white]$targetName
                        |[cyan]UID：[white]$targetUid [yellow](未绑定账号)
                        |[yellow]游客不可持有/使用 MDC；历史库残留：当前 ${legacy.current} / 累计 ${legacy.total}
                    """.trimMargin().with()
                )
            }
            returnReply(
                """
                    |[cyan]玩家：[white]$targetName
                    |[cyan]UID：[white]$targetUid$mappedNote
                    |[cyan]当前MDC：[white]${getTrustPoints(targetUid)}
                    |[cyan]累计MDC：[white]${getTotalTrustPoints(targetUid)}
                """.trimMargin().with()
            )
        }
        if (targetUid.startsWith("missing:")) {
            returnReply("[red]账号不存在：{uid}，请确认账号 ID 是否正确。".with("uid" to target.rawInputUid))
        }
        if (!isMdcAccountUid(targetUid)) {
            returnReply(
                "[red]目标未绑定账号（主体 {uid} 非 account:<id>），游客无法持有或修改 MDC。请使用已绑定账号的 3位ID、QQ号 或 account:<id>。"
                    .with("uid" to targetUid)
            )
        }
        if (arg.size < 3) replyUsage()
        val op = arg[1].lowercase()
        val value = arg[2].toIntOrNull() ?: replyUsage()
        if (op in setOf("spend", "消费", "扣") && value <= 0) {
            returnReply("[red]spend 扣减数量必须是正整数".with())
        }
        val oldCurrent = getTrustPoints(targetUid)
        val oldTotal = getTotalTrustPoints(targetUid)
        when (op) {
            "set", "设置" -> setTrustPoints(targetUid, value)
            "add", "增加", "加" -> addTrustPoints(targetUid, value, "admin")
            "spend", "消费", "扣" -> addTrustPoints(targetUid, -value, "admin")
            "totalset", "settotal", "累计设置" -> setTotalTrustPoints(targetUid, value)
            "totaladd", "addtotal", "累计增加" -> setTotalTrustPoints(targetUid, oldTotal + value)
            else -> returnReply("[red]操作错误，请使用 set/add/spend/totalSet/totalAdd".with())
        }
        reply(
            """
                |[green]已修改 [white]$targetName[green] 的MDC [gray]($targetUid)$mappedNote
                |[cyan]当前MDC：[yellow]$oldCurrent[green] -> [yellow]${getTrustPoints(targetUid)}
                |[cyan]累计MDC：[yellow]$oldTotal[green] -> [yellow]${getTotalTrustPoints(targetUid)}
            """.trimMargin().with()
        )
    }
}

PermissionApi.registerDefault("wayzer.admin.trustPoint", group = "@admin")

registerVarForType<Player>().apply {
    registerChild("mdc", "当前MDC") { getCachedTrustPoints(PlayerData[it].id) }
    registerChild("mdcTotal", "累计MDC") { getTotalTrustPoints(PlayerData[it].id) }
}

listen<EventType.PlayerLeave> {
    currentPointCache.remove(it.player.uuid())
    currentPointCache.remove(PlayerData[it.player].id)
}
