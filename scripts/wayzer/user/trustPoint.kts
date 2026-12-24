@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("coreMindustry/menu", "红包 MenuV4 界面")

package wayzer.user

import arc.util.Scaling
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
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import com.google.common.util.concurrent.Striped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import wayzer.lib.DatabaseFeature
import wayzer.lib.MdcGrantedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.RedPacketClaimedEvent
import wayzer.lib.RedPacketSentEvent
import wayzer.lib.TrustPointChangedEvent
import wayzer.lib.isDatabaseFeatureEnabled
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds

private val trustLevel = contextScript<TrustLevel>()

private val CREDIT_SHORT_NAME = "MDC"
private val CREDIT_FULL_NAME = "MDT DO Credit"
private val RED_PACKET_EXPIRE_MILLIS = 10 * 60_000L
private val MAX_RED_PACKET_SHARES = 50
private val MAX_RED_PACKET_TOTAL = 500
private val GUEST_MDC_REQUIRED_MSG =
    "[yellow]未登录游客无法使用 MDC 经济，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。"
private val notifyMdcChange by config.key(true, "MDC变化时是否给在线玩家发送简短提示")
private val allowPlayerTransferAndRedPacket by config.key(
    false,
    "是否允许玩家间 /pay 转账与个人 /redpacket 红包（默认关闭以防变相交易 MDC；系统抽奖红包不受影响）"
)

private fun credit(amount: Int): String = "$amount $CREDIT_SHORT_NAME"
private fun creditName(): String = "$CREDIT_SHORT_NAME（$CREDIT_FULL_NAME）"

private val currentPointCache: Cache<String, Int> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .build()
private val totalPointCache: Cache<String, Int> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .build()
private val uidCacheEpoch = ConcurrentHashMap<String, AtomicLong>()
private val pointCacheLocks = Striped.lock(64)

private fun currentCacheEpoch(uid: String): Long =
    uidCacheEpoch.computeIfAbsent(uid) { AtomicLong(0L) }.get()

private fun bumpCacheEpoch(uid: String) {
    uidCacheEpoch.computeIfAbsent(uid) { AtomicLong(0L) }.incrementAndGet()
}

private fun mdcTransferEnabled(): Boolean =
    allowPlayerTransferAndRedPacket && isDatabaseFeatureEnabled(DatabaseFeature.MdcTransferAndRedPacket)

private fun mdcTransferDisabledMessage(): String =
    if (!allowPlayerTransferAndRedPacket) {
        "[yellow]玩家间 MDC 转账与个人红包功能已关闭（防止私下倒卖/变相交易，系统活动红包不受影响）。"
    } else {
        "[yellow]MDC转账与红包功能已被管理员关闭，请联系管理员。"
    }

/**
 * 仅已认证账号主体（account:<id>）可持有、获取、展示与流转 MDC。
 * 未登录游客的游戏 UUID 不可读/写/消费/收款，阻断冒用他人 UUID 继承或转走 MDC。
 */
fun isMdcAccountUid(uid: String): Boolean =
    uid.startsWith("account:") && (uid.substringAfter("account:").toIntOrNull()?.let { it > 0 } == true)

/**
 * 邮件/领奖/抽奖白名单主体校验：
 * 保留 isMdcAccountUid 对普通游客裸 UUID 的绝对拦截，仅额外向经双因子核验的 staff:<uuid> 放行。
 */
fun isMailMdcEligibleUid(uid: String): Boolean =
    isMdcAccountUid(uid) || MdtStorage.isStaffSubjectUid(uid)

fun isMdcAuthed(player: Player): Boolean {
    val data = PlayerData[player]
    return data.authed && isMdcAccountUid(data.id)
}

fun getTrustPoints(uid: String): Int =
    if (isMdcAccountUid(uid)) MdtStorage.getTrustPoints(uid) else 0

fun getTotalTrustPoints(uid: String): Int =
    if (isMdcAccountUid(uid)) MdtStorage.getTotalTrustPoints(uid) else 0

private fun isEligibleUid(uid: String, allowMailStaff: Boolean): Boolean =
    if (allowMailStaff) isMailMdcEligibleUid(uid) else isMdcAccountUid(uid)

fun getCachedTrustPoints(uid: String): Int = getCachedPointsInternal(uid, allowMailStaff = false)

fun getCachedTotalTrustPoints(uid: String): Int {
    if (!isMdcAccountUid(uid)) return 0
    totalPointCache.getIfPresent(uid)?.let { return it }
    if (Thread.currentThread().name == "HeadlessApplication") {
        preloadTrustPointCacheAsync(uid, allowMailStaff = false)
        return 0
    }
    return loadTrustPointCacheSync(uid, allowMailStaff = false).total
}

private fun getCachedPointsInternal(uid: String, allowMailStaff: Boolean): Int {
    if (!isEligibleUid(uid, allowMailStaff)) return 0
    currentPointCache.getIfPresent(uid)?.let { return it }
    if (Thread.currentThread().name == "HeadlessApplication") {
        preloadTrustPointCacheAsync(uid, allowMailStaff)
        return 0
    }
    return loadTrustPointCacheSync(uid, allowMailStaff).current
}

private fun loadTrustPointCacheSync(uid: String, allowMailStaff: Boolean = false): MdtStorage.TrustPointCounts {
    val epochBefore = currentCacheEpoch(uid)
    val counts = if (allowMailStaff) MdtStorage.getMailMdcPointCounts(uid) else MdtStorage.getTrustPointCounts(uid)
    pointCacheLocks.get(uid).withLock {
        val epochRef = uidCacheEpoch.computeIfAbsent(uid) { AtomicLong(0L) }
        if (epochRef.compareAndSet(epochBefore, epochBefore + 1L)) {
            currentPointCache.put(uid, counts.current)
            totalPointCache.put(uid, counts.total)
        }
    }
    return counts
}

private fun preloadTrustPointCacheAsync(uid: String, allowMailStaff: Boolean = false) {
    if (!isEligibleUid(uid, allowMailStaff)) return
    launch(Dispatchers.IO) {
        runCatching { loadTrustPointCacheSync(uid, allowMailStaff) }
            .onFailure { logger.warning("[MDC] 异步预加载MDC缓存失败 uid=$uid: ${it.message}") }
    }
}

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
    currentPointCache.invalidate(gameUuid)
    currentPointCache.invalidate(targetAccountUid)
    totalPointCache.invalidate(gameUuid)
    totalPointCache.invalidate(targetAccountUid)
    if (result.changed) emitTrustPointChanged(setOf(gameUuid, targetAccountUid))
    return result
}

private fun emitTrustPointChanged(uid: String) {
    launch { TrustPointChangedEvent(setOf(uid)).emitAsync() }
}

private fun emitTrustPointChanged(uids: Set<String>) {
    if (uids.isNotEmpty()) launch { TrustPointChangedEvent(uids).emitAsync() }
}

private fun emitRedPacketSent(uid: String, packetId: Int, totalAmount: Int) {
    if (uid.startsWith("account:")) launch { RedPacketSentEvent(uid, packetId, totalAmount).emitAsync() }
}

private fun emitRedPacketClaimed(uid: String, packetId: Int, amount: Int, isSystem: Boolean) {
    if (uid.startsWith("account:")) launch { RedPacketClaimedEvent(uid, packetId, amount, isSystem).emitAsync() }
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
    Groups.player.find {
        PlayerData[it].id == uid ||
            (MdtStorage.isStaffSubjectUid(uid) && MdtStorage.staffSubjectUid(it.uuid()) == uid)
    }

private fun mdcChangeReason(desc: String, amount: Int): String {
    val fixed = desc.trim()
    return when {
        fixed.isBlank() -> if (amount >= 0) "MDC获得" else "MDC消耗"
        fixed == "admin" -> "管理员调整"
        fixed == "transfer" -> "转账"
        fixed == "GameContribution" -> "本局贡献"
        fixed.startsWith("RewardBatch") -> "奖励"
        fixed.startsWith("Achievement:") -> "成就奖励"
        fixed.startsWith("Skill:") && (fixed.endsWith(".refund") || fixed.endsWith("Refund")) -> "技能退款"
        fixed.startsWith("Skill:") -> if (amount >= 0) "技能奖励" else "技能消耗"
        fixed == "Lottery:redpacket" -> "全服共振红包"
        fixed.startsWith("Lottery:") -> if (amount >= 0) "抽奖奖励" else "抽奖消耗"
        fixed.startsWith("Shop:") -> "商店购买"
        fixed.startsWith("RedPacket:send") -> "红包发送"
        fixed.startsWith("RedPacket:grab") -> "红包领取"
        fixed.startsWith("RedPacket:return") -> "红包退回"
        fixed == "SignIn:weekly" -> "每周工资签到"
        fixed.startsWith("SignIn:safe") -> "稳妥签到"
        fixed.startsWith("SignIn:gamble") -> if (amount >= 0) "赌狗签到收获" else "赌狗签到亏损"
        fixed.startsWith("SignIn:kurumi") -> if (amount >= 0) "久留美签到收获" else "久留美签到亏损"
        fixed.startsWith("Mail:exchange") -> if (amount >= 0) "资产交换转入" else "资产交换转出"
        fixed.startsWith("Mail:") -> if (amount >= 0) "邮件奖励" else "邮件系统消耗"
        fixed == "Stock:transferIn" -> "模拟盘转入"
        fixed == "Stock:transferOut" -> "模拟盘转出"
        fixed == "Stock:subscribe" -> "模拟盘套餐订阅"
        fixed == "Stock:regretBuy" -> "模拟盘后悔卡"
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
    pointCacheLocks.get(uid).withLock {
        bumpCacheEpoch(uid)
        currentPointCache.put(uid, value)
    }
}

private fun bumpCachedTotalTrustPoints(uid: String, delta: Int) {
    if (delta <= 0) return
    totalPointCache.getIfPresent(uid)?.let { totalPointCache.put(uid, it + delta) }
}

private fun addTrustPointsInternal(uid: String, amount: Int, desc: String, allowMailStaff: Boolean): Int {
    if (amount == 0 || !isEligibleUid(uid, allowMailStaff)) {
        return if (allowMailStaff) getMailMdcPoints(uid) else getTrustPoints(uid)
    }
    val oldPoints = getCachedPointsInternal(uid, allowMailStaff)
    val newPoints = if (allowMailStaff) MdtStorage.addMailMdcPoints(uid, amount) else MdtStorage.addTrustPoints(uid, amount)
    setCachedTrustPoints(uid, newPoints)
    bumpCachedTotalTrustPoints(uid, amount)
    notifyMdcChanged(uid, newPoints - oldPoints, desc, newPoints)
    emitMdcGranted(uid, amount, desc)
    emitTrustPointChanged(uid)
    return newPoints
}

// The callback returns a balance only after its database transaction commits.
suspend fun settleMdcSpend(
    uid: String,
    amount: Int,
    desc: String,
    allowMailStaff: Boolean = false,
    settle: () -> Int?,
): Int? = withContext(Dispatchers.IO) {
    val epochBefore = currentCacheEpoch(uid)
    val balance = settle() ?: return@withContext null
    if (amount > 0) {
        val refresh = pointCacheLocks.get(uid).withLock {
            val unchanged = currentCacheEpoch(uid) == epochBefore
            bumpCacheEpoch(uid)
            if (unchanged) currentPointCache.put(uid, balance) else currentPointCache.invalidate(uid)
            !unchanged
        }
        if (refresh) preloadTrustPointCacheAsync(uid, allowMailStaff)
        notifyMdcChanged(uid, -amount, desc, balance)
        emitTrustPointChanged(uid)
    }
    balance
}

private suspend fun spendTrustPointsInternal(uid: String, amount: Int, desc: String, allowMailStaff: Boolean): Boolean {
    if (amount <= 0) return true
    if (!isEligibleUid(uid, allowMailStaff)) return false
    return settleMdcSpend(uid, amount, desc, allowMailStaff) {
        MdtStorage.spendTrustPointsWithBalance(uid, amount, allowMailStaff)
    } != null
}

fun addTrustPoints(uid: String, amount: Int, desc: String = ""): Int =
    addTrustPointsInternal(uid, amount, desc, allowMailStaff = false)

fun addTrustPointsBatch(rewards: Map<String, Int>, desc: String = ""): Map<String, Int> {
    val fixed = rewards.filter { (uid, amount) -> isMdcAccountUid(uid) && amount > 0 }
    if (fixed.isEmpty()) return emptyMap()
    val newPoints = MdtStorage.addTrustPointsBatch(fixed)
    newPoints.forEach { (uid, newValue) ->
        setCachedTrustPoints(uid, newValue)
        bumpCachedTotalTrustPoints(uid, fixed[uid] ?: 0)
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

suspend fun spendTrustPoints(uid: String, amount: Int, desc: String = ""): Boolean =
    spendTrustPointsInternal(uid, amount, desc, allowMailStaff = false)

/**
 * 供股票模块在单事务完成银证划转后同步刷新内存 MDC 缓存并广播变更事件（绝不计入累计 MDC）。
 * 跳过直接写入可能过期的快照余额，统一通过带 epoch 保护的异步重读或最新 DB 提交值更新缓存，避免乱序覆盖。
 */
fun onStockMdcSettled(
    uid: String,
    delta: Int,
    newCurrentPoints: Int,
    desc: String,
) {
    if (!isMdcAccountUid(uid)) return
    bumpCacheEpoch(uid)
    preloadTrustPointCacheAsync(uid)
    if (delta != 0) {
        notifyMdcChanged(uid, delta, desc, newCurrentPoints)
        emitTrustPointChanged(uid)
    }
}

/** 供签到模块在单事务完成扣加后同步刷新内存 MDC 缓存并广播变更事件。 */
fun onSignInMdcSettled(
    uid: String,
    delta: Int,
    countTowardTotal: Boolean,
    newCurrentPoints: Int,
    desc: String,
) {
    if (!isMdcAccountUid(uid)) return
    setCachedTrustPoints(uid, newCurrentPoints)
    if (countTowardTotal && delta > 0) {
        bumpCachedTotalTrustPoints(uid, delta)
        emitMdcGranted(uid, delta, desc)
    }
    if (delta != 0) {
        notifyMdcChanged(uid, delta, desc, newCurrentPoints)
        emitTrustPointChanged(uid)
    }
}

fun getMailMdcPoints(uid: String): Int =
    if (isMailMdcEligibleUid(uid)) MdtStorage.getMailMdcPointCounts(uid).current else 0

fun getCachedMailMdcPoints(uid: String): Int = getCachedPointsInternal(uid, allowMailStaff = true)

fun addMailMdcPoints(uid: String, amount: Int, desc: String = "Mail:reward"): Int =
    addTrustPointsInternal(uid, amount, desc, allowMailStaff = true)

suspend fun spendMailMdcPoints(uid: String, amount: Int, desc: String = "Mail:spend"): Boolean =
    spendTrustPointsInternal(uid, amount, desc, allowMailStaff = true)

fun addCurrentMailMdcPoints(uid: String, amount: Int, desc: String = "Mail:reward"): Int {
    if (amount == 0 || !isMailMdcEligibleUid(uid)) return getMailMdcPoints(uid)
    val oldPoints = getCachedMailMdcPoints(uid)
    val newPoints = MdtStorage.addCurrentMailMdcPoints(uid, amount)
    setCachedTrustPoints(uid, newPoints)
    notifyMdcChanged(uid, newPoints - oldPoints, desc, newPoints)
    emitTrustPointChanged(uid)
    return newPoints
}

fun onMailMdcSpent(uid: String, spentAmount: Int, newCurrentPoints: Int, desc: String = "Lottery:draw") {
    if (!isMailMdcEligibleUid(uid) || spentAmount <= 0) return
    setCachedTrustPoints(uid, newCurrentPoints)
    notifyMdcChanged(uid, -spentAmount, desc, newCurrentPoints)
    emitTrustPointChanged(uid)
}

fun onMailCurrentMdcSync(uid: String, deltaAmount: Int, newCurrentPoints: Int, desc: String = "Lottery:reward") {
    if (!isMailMdcEligibleUid(uid) || deltaAmount == 0) return
    setCachedTrustPoints(uid, newCurrentPoints)
    notifyMdcChanged(uid, deltaAmount, desc, newCurrentPoints)
    emitTrustPointChanged(uid)
}

/**
 * 供邮件领奖单事务落库后同步刷新内存 MDC 缓存并触发晋升/变更事件。
 */
fun onMailMdcClaimed(uid: String, grantedAmount: Int, newCurrentPoints: Int, mailId: Int) {
    if (!isMailMdcEligibleUid(uid) || grantedAmount <= 0) return
    setCachedTrustPoints(uid, newCurrentPoints)
    bumpCachedTotalTrustPoints(uid, grantedAmount)
    notifyMdcChanged(uid, grantedAmount, "Mail:#$mailId", newCurrentPoints)
    emitMdcGranted(uid, grantedAmount, "Mail:#$mailId")
    emitTrustPointChanged(uid)
}

/**
 * 将经过 UUID+USID 核验的未注册管理员临时主体 (staff:<uuid>) 下的 MDC、邮件与抽奖券批次
 * 一次性迁回正式账号 (account:<id>)。
 */
fun migrateStaffMdcAndMailToAccount(
    gameUuid: String,
    targetAccountUid: String,
    actorName: String,
): MdtStorage.StaffMigrationResult? {
    if (gameUuid.isBlank() || !isMdcAccountUid(targetAccountUid)) return null
    val staffUid = MdtStorage.staffSubjectUid(gameUuid)
    val result = runCatching { MdtStorage.migrateStaffSubjectToAccount(gameUuid, targetAccountUid, actorName) }
        .onFailure { logger.warning("[MailStaff] 迁回正式账号失败 uuid=$gameUuid account=$targetAccountUid: ${it.message}") }
        .getOrNull() ?: return null
    currentPointCache.invalidate(staffUid)
    currentPointCache.invalidate(targetAccountUid)
    totalPointCache.invalidate(staffUid)
    totalPointCache.invalidate(targetAccountUid)
    if (result.mdcMigration.changed) {
        emitTrustPointChanged(setOf(staffUid, targetAccountUid))
    }
    return result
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
    totalPointCache.put(uid, newValue)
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
        val (currentMdc, totalMdc) = withContext(Dispatchers.IO) {
            val counts = loadTrustPointCacheSync(uid)
            counts.current to counts.total
        }
        val transactionText = if (mdcTransferEnabled()) {
            "[gray]转账：/pay <玩家3位ID> <数量> [留言]\n[gray]红包：/redpacket <总MDC> <份数> [留言]；/grab <红包ID>"
        } else {
            "[yellow]当前MDC转账与红包功能已关闭。"
        }
        reply(
            """
                |[cyan]货币：[white]${creditName()}
                |[cyan]当前MDC：[white]$currentMdc
                |[cyan]累计MDC：[white]$totalMdc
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
        val (currentBalance, transferred) = withContext(Dispatchers.IO) {
            val bal = getTrustPoints(senderData.id)
            if (bal < amount) bal to false
            else bal to transferTrustPoints(senderData.id, targetData.id, amount, "transfer")
        }
        if (currentBalance < amount) {
            returnReply("[red]MDC不足：需要 ${credit(amount)}，当前 ${credit(currentBalance)}".with())
        }
        if (!transferred) {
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

private fun createAndBroadcastRedPacket(
    sender: Player,
    total: Int,
    shares: Int,
    rawMessage: String,
): Pair<Boolean, String> {
    if (!mdcTransferEnabled()) return false to mdcTransferDisabledMessage()
    if (!isMdcAuthed(sender)) {
        return false to "[yellow]未登录游客无法发红包，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。"
    }
    if (total <= 0 || shares <= 0) return false to "[red]总MDC与份数必须是正整数"
    if (total > MAX_RED_PACKET_TOTAL) return false to "[red]单个红包最多 ${credit(MAX_RED_PACKET_TOTAL)}"
    if (shares > MAX_RED_PACKET_SHARES) return false to "[red]单个红包最多 $MAX_RED_PACKET_SHARES 份"
    if (total < shares) return false to "[red]总MDC不能小于份数，否则无法保证每份至少 1 MDC"
    val senderUid = PlayerData[sender].id
    val current = getTrustPoints(senderUid)
    if (current < total) return false to "[red]MDC不足：需要 ${credit(total)}，当前 ${credit(current)}"

    val message = rawMessage.trim().ifBlank { "恭喜发财，大吉大利" }
    val expireAt = Instant.now().plusMillis(RED_PACKET_EXPIRE_MILLIS)
    val packet = MdtStorage.createRedPacket(senderUid, sender.plainName(), total, shares, message, expireAt)
        ?: return false to "[red]红包创建失败，请确认MDC余额、数量和份数"
    val newPoints = getTrustPoints(senderUid)
    setCachedTrustPoints(senderUid, newPoints)
    notifyMdcChanged(senderUid, -total, "RedPacket:send", newPoints)
    emitTrustPointChanged(senderUid)
    emitRedPacketSent(senderUid, packet.id, total)
    broadcast(
        """
            |[gold]{sender}[yellow] 发了一个 MDC 红包！
            |[cyan]编号：[white]#{id}  [cyan]总额：[white]{total}  [cyan]份数：[white]{shares}
            |[gray]留言：{msg}
            |[green]输入 [white]/grab {id}[green] 或打开 [white]/redpackets[green] 抢红包，10分钟后未抢完自动退回。
        """.trimMargin().with(
            "sender" to sender.name,
            "id" to packet.id,
            "total" to credit(total),
            "shares" to shares,
            "msg" to packet.message,
        )
    )
    return true to "[green]已发出红包 #${packet.id}（${credit(total)} / ${shares}份）"
}

private fun claimRedPacketForPlayer(player: Player, id: Int): Pair<Boolean, String> {
    val transferOn = mdcTransferEnabled()
    val targetPacket = MdtStorage.getRedPacket(id)
    if (!transferOn && (targetPacket == null || !isLotterySystemRedPacket(targetPacket))) {
        return false to mdcTransferDisabledMessage()
    }
    if (!isMdcAuthed(player)) {
        return false to "[yellow]游客不能抢红包，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。"
    }
    val data = PlayerData[player]
    val result = MdtStorage.claimRedPacket(id, data.id, player.plainName())
    val claim = result.claim
    val packet = result.packet
    return when {
        result.success && claim != null && packet != null -> {
            val newPoints = getTrustPoints(data.id)
            setCachedTrustPoints(data.id, newPoints)
            val isSystem = isLotterySystemRedPacket(packet)
            val reason = if (isSystem) "Lottery:redpacket" else "RedPacket:grab"
            notifyMdcChanged(data.id, claim.amount, reason, newPoints)
            emitTrustPointChanged(data.id)
            emitRedPacketClaimed(data.id, id, claim.amount, isSystem)
            if (packet.status == "finished") {
                val claims = MdtStorage.listRedPacketClaims(id)
                broadcast("{text}".with("text" to redPacketSettlementMessage(id, claims)))
            }
            true to "[green]你抢到了红包 #[white]$id[green]：[yellow]${credit(claim.amount)}"
        }
        result.reason == "self" -> false to "[yellow]不能抢自己发的红包哦"
        result.reason == "claimed" -> false to "[yellow]你已经抢过这个红包了"
        result.reason == "not_found" -> false to "[red]红包不存在：#$id"
        result.reason == "expired" -> false to "[yellow]红包已过期"
        result.reason == "finished" || result.reason == "empty" -> false to "[yellow]红包已经被抢完了"
        else -> false to "[red]抢红包失败：${result.reason}"
    }
}

private val redPacketTimeFmt = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

private suspend fun openRedPacketDetailModal(player: Player, packetId: Int) {
    val (packet, claims) = withContext(Dispatchers.IO) {
        MdtStorage.getRedPacket(packetId) to MdtStorage.listRedPacketClaims(packetId)
    }
    if (packet == null) {
        player.sendMessage("[red]未找到红包 #$packetId。")
        return
    }
    val ranking = claims.sortedWith(
        compareByDescending<MdtStorage.RedPacketClaimRecord> { it.amount }.thenBy { it.claimedAt }
    )
    val luckyId = if (packet.status == "finished") ranking.firstOrNull()?.id else null
    val statusText = when (packet.status) {
        "active" -> MenuV4Theme.tint(MenuV4Theme.SUCCESS, "可领取")
        "finished" -> MenuV4Theme.tint(MenuV4Theme.ACCENT, "已抢完")
        "expired" -> MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "已过期")
        else -> MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, packet.status)
    }

    MenuV4.openModal(
        player = player,
        title = "红包 #${packet.id} 详情",
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            val isSystem = isLotterySystemRedPacket(packet)
            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 12f,
            ) {
                image(
                    "whiteui",
                    height = 3f,
                    scaling = Scaling.stretch,
                    color = if (isSystem) MenuV4Theme.ACCENT else MenuV4Theme.DANGER,
                    cell = { growX(); height(3f); padBottom(8f) },
                )
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX(); padBottom(8f) }) {
                    label(
                        "[white]${packet.senderName} 的红包  $statusText",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(4f) },
                    )
                    row()
                    label(
                        "[cyan]剩余份数：[white]${packet.remainingShares}/${packet.totalShares}  [cyan]剩余金额：[gold]${packet.remainingAmount}/${packet.totalAmount} MDC",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                    label(
                        "[lightgray]留言：${packet.message.ifBlank { "恭喜发财，大吉大利" }}",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                if (ranking.isEmpty()) {
                    emptyState("暂无领取记录", icon = "chat")
                } else {
                    pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(320f) }) {
                        responsiveListColumn(
                            desktopWidth = 480f,
                            mediumWidth = null,
                            compactWidth = 368f,
                            desktopBp = MenuV4Theme.BP_COMPACT_MODAL,
                            padTop = 0f,
                        ) { _ ->
                            ranking.forEachIndexed { idx, claim ->
                                if (idx > 0) row()
                                val isKing = luckyId != null && claim.id == luckyId
                                table(background = MenuV4Theme.SURFACE_CARD_BG, margin = 8f, cell = { growX(); padBottom(4f) }) {
                                    label(
                                        (if (isKing) "[gold]★手气王[] " else "[gray]#${idx + 1}[] ") +
                                            "[white]${claim.claimerName} [lightgray](${redPacketTimeFmt.format(claim.claimedAt)})",
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); minWidth(0f) },
                                    )
                                    label(
                                        "[gold]+${claim.amount} MDC",
                                        align = "right",
                                        cell = { padLeft(8f); align("right") },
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

private suspend fun openSendRedPacketModal(player: Player, onSent: suspend () -> Unit) {
    val uid = PlayerData[player].id
    val currentMdc = withContext(Dispatchers.IO) { getTrustPoints(uid) }
    MenuV4.openModal(
        player = player,
        title = "发 MDC 红包",
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            val selfMenu = this@openModal
            val submitAct = action("rp_send_submit") { res ->
                val total = res.string("rpTotal", "").trim().toIntOrNull()?.takeIf { it > 0 }
                val shares = res.string("rpShares", "").trim().toIntOrNull()?.takeIf { it > 0 }
                val note = res.string("rpNote", "").trim()
                if (total == null || shares == null) {
                    MenuV4Toast.info(player, "[red]总 MDC 与份数都必须填写正整数。", 2.5f)
                    return@action
                }
                val (ok, msg) = withContext(Dispatchers.IO) {
                    createAndBroadcastRedPacket(player, total, shares, note)
                }
                if (!ok) {
                    MenuV4Toast.info(player, msg, 2.8f)
                    return@action
                }
                selfMenu.close()
                player.sendMessage(msg)
                onSent()
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 12f,
            ) {
                image("whiteui", height = 3f, scaling = Scaling.stretch, color = MenuV4Theme.DANGER, cell = { growX(); height(3f); padBottom(8f) })
                row()
                label(
                    "[cyan]当前可用余额：[gold]$currentMdc MDC  [gray](单个上限 $MAX_RED_PACKET_TOTAL MDC / $MAX_RED_PACKET_SHARES 份，10分钟未抢完自动退回)",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(8f) },
                )
                row()
                field(
                    id = "rpTotal",
                    text = "",
                    hint = "总 MDC 数量（例如：50）",
                    maxLength = 12,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                )
                row()
                field(
                    id = "rpShares",
                    text = "",
                    hint = "红包份数（例如：5）",
                    maxLength = 6,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                )
                row()
                field(
                    id = "rpNote",
                    text = "",
                    hint = "祝福留言（可选，默认：恭喜发财，大吉大利）",
                    maxLength = 60,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                iconTextButton(
                    text = "[gold]立即塞钱发红包",
                    icon = "ok",
                    iconSize = 18f,
                    iconGap = 8f,
                    iconColor = MenuV4Theme.ACCENT,
                    style = "flatBordert",
                    padV = 8f,
                    padH = 12f,
                    action = submitAct,
                    cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_COMPACT) },
                )
            }
        }
    }
}

private suspend fun openRedPacketMenu(player: Player, initialIncludeClosed: Boolean = false) {
    val authed = isMdcAuthed(player)
    val viewerUid = PlayerData[player].id

    data class RedPacketUiSnapshot(
        val transferOn: Boolean,
        val balance: Int,
        val packets: List<MdtStorage.RedPacketRecord>,
        val claimedAmounts: Map<Int, Int>,
    )

    suspend fun loadSnapshot(includeClosed: Boolean): RedPacketUiSnapshot = withContext(Dispatchers.IO) {
        expireRedPacketsAndNotify()
        val transferOn = mdcTransferEnabled()
        val allPackets = MdtStorage.listRedPackets(20, includeClosed = includeClosed)
        val visible = if (transferOn) allPackets else allPackets.filter(::isLotterySystemRedPacket)
        val claimed = if (authed) {
            MdtStorage.getClaimedRedPacketAmounts(viewerUid, visible.map { it.id })
        } else emptyMap()
        val bal = if (authed) getTrustPoints(viewerUid) else 0
        RedPacketUiSnapshot(transferOn, bal, visible, claimed)
    }

    var currentSnap = loadSnapshot(initialIncludeClosed)

    MenuV4.open(
        player = player,
        title = "MDC 红包大厅",
        fillScreen = true,
        timeout = 180.seconds,
    ) {
        val selfMenu = this
        var tabKey by state(if (initialIncludeClosed) "history" else "active", keyPrefix = "rpTab")

        suspend fun reloadAndRefresh(includeClosed: Boolean) {
            currentSnap = loadSnapshot(includeClosed)
            selfMenu.updateRegion("rpBody")
        }

        ui {
            val sendAct = action("rp_open_send") {
                if (!currentSnap.transferOn) {
                    MenuV4Toast.info(player, "[yellow]当前个人 MDC 转账与红包功能已关闭。", 2.5f)
                    return@action
                }
                if (!isMdcAuthed(player)) {
                    MenuV4Toast.info(player, "[yellow]未登录游客无法发红包，请先 /login 或 /register。", 2.5f)
                    return@action
                }
                openSendRedPacketModal(player) {
                    reloadAndRefresh(tabKey == "history")
                }
            }
            val refreshAct = action("rp_refresh") {
                reloadAndRefresh(tabKey == "history")
                MenuV4Toast.info(player, "[cyan]已刷新红包列表。", 1.5f)
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("红包大厅")
                    row()
                }
                table(cell = { growX(); padBottom(4f) }) {
                    filterChipBar(
                        chips = listOf(
                            MenuV4Chip("active", "可抢红包", "star"),
                            MenuV4Chip("history", "全部记录", "list"),
                        ),
                        selectedKeys = setOf(tabKey),
                        group = "rpFilterGroup",
                        idPrefix = "rp_tab_",
                        style = "flatTogglet",
                        chipHeight = 36f,
                        onSelect = { key, _ ->
                            if (key != tabKey) {
                                tabKey = key
                                reloadAndRefresh(tabKey == "history")
                            }
                        },
                        cell = { growX() },
                    )
                    iconTextButton(
                        text = "[gold]发红包",
                        icon = "add",
                        iconSize = 18f,
                        iconGap = 5f,
                        iconColor = MenuV4Theme.ACCENT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = sendAct,
                        cell = { height(36f); padLeft(6f) },
                    )
                    imageButton(
                        icon = "refresh",
                        style = "clearNonei",
                        iconSize = 20f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        action = refreshAct,
                        cell = { size(36f); padLeft(4f) },
                    )
                }
                row()
                divider(color = MenuV4Theme.DANGER, height = 2f, padV = 2f)
            }
            row()

            region("rpBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) }) {
                val snap = currentSnap
                val activeCount = snap.packets.count { it.status == "active" }
                table(cell = { growX(); padTop(2f); padBottom(6f) }) {
                    defaults { uniformX(); growX(); pad(2f) }
                    kpiTile(
                        caption = "当前 MDC",
                        valueMarkup = if (authed) MenuV4Theme.tint(MenuV4Theme.ACCENT, "${snap.balance}") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "未登录"),
                        accentColor = MenuV4Theme.ACCENT,
                        icon = MenuV4Theme.itemSprite("surge-alloy"),
                        iconPlaceholder = "starSmall",
                        margin = 4f,
                    )
                    kpiTile(
                        caption = if (tabKey == "history") "记录总数" else "可抢红包",
                        valueMarkup = MenuV4Theme.tint(MenuV4Theme.DANGER, "${if (tabKey == "history") snap.packets.size else activeCount}"),
                        accentColor = MenuV4Theme.DANGER,
                        icon = "star",
                        iconColor = MenuV4Theme.DANGER,
                        margin = 4f,
                    )
                }
                row()

                if (!snap.transferOn && snap.packets.isEmpty()) {
                    emptyState(
                        message = "[yellow]当前个人红包已关闭，且暂无全服共振红包。",
                        icon = "info",
                    )
                } else if (snap.packets.isEmpty()) {
                    emptyState(
                        message = if (tabKey == "history") "[lightgray]暂无红包记录" else "[lightgray]当前暂无可抢红包，点击右上角「发红包」试试看！",
                        icon = "star",
                        actionText = "刷新",
                        onAction = refreshAct,
                    )
                } else {
                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { _ ->
                            snap.packets.forEachIndexed { idx, pkt ->
                                if (idx > 0) row()
                                val isSystem = isLotterySystemRedPacket(pkt)
                                val claimedAmount = snap.claimedAmounts[pkt.id]
                                val isSelf = pkt.senderUid == viewerUid
                                val canClaimNow = pkt.status == "active" && !isSelf && claimedAmount == null
                                val stripeColor = when {
                                    isSystem && pkt.status == "active" -> MenuV4Theme.ACCENT
                                    pkt.status == "active" -> MenuV4Theme.DANGER
                                    else -> MenuV4Theme.DIVIDER_SUBTLE
                                }
                                val rowAction = action("rp_row_${pkt.id}") {
                                    if (canClaimNow) {
                                        val (_, msg) = withContext(Dispatchers.IO) {
                                            claimRedPacketForPlayer(player, pkt.id)
                                        }
                                        MenuV4Toast.info(player, msg, 2.5f)
                                        reloadAndRefresh(tabKey == "history")
                                    } else {
                                        openRedPacketDetailModal(player, pkt.id)
                                    }
                                }

                                buttonTable(
                                    style = if (canClaimNow) MenuV4Theme.SURFACE_CARD else "flatBordert",
                                    margin = 0f,
                                    action = rowAction,
                                    cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
                                ) {
                                    image(
                                        region = "whiteui",
                                        width = 4f,
                                        scaling = Scaling.stretch,
                                        color = stripeColor,
                                        cell = { width(4f); fillY() },
                                    )
                                    table(align = "left", margin = 8f, cell = { growX(); align("left") }) {
                                        table(cell = { growX() }) {
                                            label(
                                                (if (isSystem) "[gold]★ " else "[crimson]● ") +
                                                    "[white]#${pkt.id} ${pkt.senderName}[]",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX() },
                                            )
                                            when {
                                                claimedAmount != null -> pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已领 +$claimedAmount"),
                                                    bgColor = "#163322e0",
                                                    accentBarColor = MenuV4Theme.SUCCESS,
                                                    cell = { align("right"); padLeft(6f) },
                                                )
                                                isSelf && pkt.status == "active" -> pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "我发的·看手气"),
                                                    bgColor = MenuV4Theme.PILL_INFO_BG,
                                                    cell = { align("right"); padLeft(6f) },
                                                )
                                                canClaimNow -> pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "点击开抢"),
                                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                                    accentBarColor = MenuV4Theme.ACCENT,
                                                    cell = { align("right"); padLeft(6f) },
                                                )
                                                pkt.status == "finished" -> pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "已抢完·看详情"),
                                                    bgColor = MenuV4Theme.PILL_MUTED_BG,
                                                    cell = { align("right"); padLeft(6f) },
                                                )
                                                else -> pillTag(
                                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "已过期"),
                                                    bgColor = MenuV4Theme.PILL_MUTED_BG,
                                                    cell = { align("right"); padLeft(6f) },
                                                )
                                            }
                                        }
                                        row()
                                        label(
                                            "[lightgray]${pkt.message.ifBlank { "恭喜发财，大吉大利" }}  [cyan]· 份数 ${pkt.remainingShares}/${pkt.totalShares}  [gold]· ${pkt.remainingAmount}/${pkt.totalAmount} MDC",
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padTop(3f) },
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

command("redpacket", "发MDC红包") {
    usage = "<总MDC> <份数> [留言]"
    aliases = listOf("hongbao", "hb", "红包", "发红包")
    attr(ClientOnly)
    body {
        if (!mdcTransferEnabled()) returnReply(mdcTransferDisabledMessage().with())
        val sender = player!!
        if (arg.isEmpty()) {
            openRedPacketMenu(sender, initialIncludeClosed = false)
            return@body
        }
        if (arg.size < 2) replyUsage()
        val total = positiveIntOrNull(arg[0]) ?: returnReply("[red]总MDC必须是正整数".with())
        val shares = positiveIntOrNull(arg[1]) ?: returnReply("[red]份数必须是正整数".with())
        val message = arg.drop(2).joinToString(" ")
        val (ok, replyMsg) = withContext(Dispatchers.IO) { createAndBroadcastRedPacket(sender, total, shares, message) }
        if (!ok) returnReply(replyMsg.with())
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
            |[green]所有已登录玩家输入 [white]/grab ${packet.id}[green] 或打开 [white]/redpackets[green] 即可领取！
        """.trimMargin().with()
    )
    return packet
}

command("grab", "抢MDC红包") {
    usage = "[红包ID]"
    aliases = listOf("抢红包", "开红包", "抢", "grabredpacket")
    attr(ClientOnly)
    body {
        withContext(Dispatchers.IO) { expireRedPacketsAndNotify() }
        val p = player!!
        if (arg.isEmpty()) {
            openRedPacketMenu(p, initialIncludeClosed = false)
            return@body
        }
        val id = arg[0].removePrefix("#").toIntOrNull() ?: returnReply("[red]红包ID必须是数字".with())
        val (_, msg) = withContext(Dispatchers.IO) { claimRedPacketForPlayer(p, id) }
        p.sendMessage(msg)
    }
}

command("redpackets", "查看MDC红包列表") {
    aliases = listOf("红包列表", "hblist")
    body {
        withContext(Dispatchers.IO) { expireRedPacketsAndNotify() }
        val transferOn = mdcTransferEnabled()
        val includeClosed = arg.firstOrNull()?.lowercase() in setOf("all", "全部")
        val p = player
        if (p != null) {
            openRedPacketMenu(p, initialIncludeClosed = includeClosed)
            return@body
        }
        val allPackets = withContext(Dispatchers.IO) { MdtStorage.listRedPackets(12, includeClosed = includeClosed) }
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
        val target = withContext(Dispatchers.IO) { resolveAdminPointTarget(arg[0]) }
        val targetUid = target.uid
        val targetName = target.name
        val mappedNote = if (target.mappedFromGameUuid) " [gray](已由游戏UUID自动定位到账号)" else ""
        if (arg.size == 1) {
            if (!isMdcAccountUid(targetUid)) {
                val legacy = withContext(Dispatchers.IO) { MdtStorage.getTrustPointCounts(target.rawInputUid) }
                returnReply(
                    """
                        |[cyan]玩家：[white]$targetName
                        |[cyan]UID：[white]$targetUid [yellow](未绑定账号)
                        |[yellow]游客不可持有/使用 MDC；历史库残留：当前 ${legacy.current} / 累计 ${legacy.total}
                    """.trimMargin().with()
                )
            }
            val counts = withContext(Dispatchers.IO) { MdtStorage.getTrustPointCounts(targetUid) }
            returnReply(
                """
                    |[cyan]玩家：[white]$targetName
                    |[cyan]UID：[white]$targetUid$mappedNote
                    |[cyan]当前MDC：[white]${counts.current}
                    |[cyan]累计MDC：[white]${counts.total}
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
        player?.let { opPlayer ->
            val isCoreAdmin4 = with(trustLevel) { isTrustAdmin(opPlayer) }
            if (!isCoreAdmin4) {
                val isSenior = with(trustLevel) { isSeniorAdmin(opPlayer) }
                val selfUid = PlayerData[opPlayer].id
                if (!isSenior || targetUid != selfUid) {
                    returnReply("[red]权限受限：常务管理（4-）仅可调整自己的 MDC，不能修改他人 MDC。".with())
                }
            }
        }
        val op = arg[1].lowercase()
        val value = arg[2].toIntOrNull() ?: replyUsage()
        if (op in setOf("spend", "消费", "扣") && value <= 0) {
            returnReply("[red]spend 扣减数量必须是正整数".with())
        }
        if (op !in setOf("set", "设置", "add", "增加", "加", "spend", "消费", "扣", "totalset", "settotal", "累计设置", "totaladd", "addtotal", "累计增加")) {
            returnReply("[red]操作错误，请使用 set/add/spend/totalSet/totalAdd".with())
        }
        val (oldCounts, newCounts) = withContext(Dispatchers.IO) {
            val oldSnapshot = MdtStorage.getTrustPointCounts(targetUid)
            when (op) {
                "set", "设置" -> setTrustPoints(targetUid, value)
                "add", "增加", "加" -> addTrustPoints(targetUid, value, "admin")
                "spend", "消费", "扣" -> addTrustPoints(targetUid, -value, "admin")
                "totalset", "settotal", "累计设置" -> setTotalTrustPoints(targetUid, value)
                "totaladd", "addtotal", "累计增加" -> setTotalTrustPoints(targetUid, oldSnapshot.total + value)
            }
            oldSnapshot to MdtStorage.getTrustPointCounts(targetUid)
        }
        reply(
            """
                |[green]已修改 [white]$targetName[green] 的MDC [gray]($targetUid)$mappedNote
                |[cyan]当前MDC：[yellow]${oldCounts.current}[green] -> [yellow]${newCounts.current}
                |[cyan]累计MDC：[yellow]${oldCounts.total}[green] -> [yellow]${newCounts.total}
            """.trimMargin().with()
        )
    }
}

PermissionApi.registerDefault("wayzer.admin.trustPoint", group = "@admin")
PermissionApi.registerDefault("wayzer.admin.trustPoint", group = "@seniorAdmin")

registerVarForType<Player>().apply {
    registerChild("mdc", "当前MDC") { getCachedTrustPoints(PlayerData[it].id) }
    registerChild("mdcTotal", "累计MDC") { getCachedTotalTrustPoints(PlayerData[it].id) }
}

listen<EventType.PlayerJoin> {
    preloadTrustPointCacheAsync(PlayerData[it.player].id)
}

listen<EventType.PlayerLeave> {
    currentPointCache.invalidate(it.player.uuid())
    currentPointCache.invalidate(PlayerData[it.player].id)
    totalPointCache.invalidate(it.player.uuid())
    totalPointCache.invalidate(PlayerData[it.player].id)
}
