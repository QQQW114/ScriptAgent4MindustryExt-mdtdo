@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/utilNextChat", "聊天包拦截")
@file:Depends("wayzer/user/trustLevel", "统一即时限制目标边界")
@file:Depends("wayzer/cmds/unitSelector", "统一单玩家查找与选择器护栏")

package wayzer.ext

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import cf.wayzer.scriptAgent.Event
import coreMindustry.UtilNextChat.OnChat
import coreMindustry.lib.SelectorSyntaxException
import mindustry.gen.Groups
import wayzer.cmds.resolveSingleOnlinePlayer
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.PlayerMuteChangedEvent
import wayzer.user.TrustLevel
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private val trustLevel = contextScript<TrustLevel>()

private val NO_MUTE = "\u0000"
private val muteReasonCache: Cache<String, String> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .build()
private data class TemporaryMute(val reason: String, val untilMillis: Long)
private val temporaryMutes: Cache<String, TemporaryMute> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterWrite(4, TimeUnit.DAYS)
    .build()

private fun emitMuteChanged(uids: Set<String>) {
    launch { PlayerMuteChangedEvent(uids).emitAsync() }
}

// =====================================================================================
// 惩罚体系规则层（2026-10-17 用户需求：非管理员惩罚时限/冷却 + 检举系统基础）
//
// 说明：本可以新建 wayzer/lib/PunishmentEvents.kt 放事件、punishmentReport.kts 放规则，
// 但新增 wayzer/lib 下的 .kt 会强制 SA 重编整个 wayzer 模块；运行中重载模块会让
// wayzer.lib.PlayerData / MdtStorage 等单例按 classloader 分裂成两份，且本会话不允许重启，
// 风险过高。故把“事件 + 规则 + 持久化状态”统一放在本脚本（playerMute），其它脚本
// （voteMute/voteOb/playerBuildBan/punishmentReport）单向依赖本脚本，不会循环依赖。
//
// 口径（Lead 2026-10-17 确认）：
// - 管理员层级 = 3++ 与 4 级；3+ 及以下都受钳制/冷却/检举约束；
// - 非管理员带时间惩罚单次 ≤ 1440 分钟；非管理员不允许永久（无时长）惩罚；
// - (施罚者, 目标) 24h 内不能重复施加，跨惩罚类型共用，跨重启持久化；
// - 检举成功：解罚 + 禁止施罚者使用限制权限 1 天；累计成功检举超过阈值 → 永久禁止。
// =====================================================================================

/**
 * 限制性惩罚已生效事件：禁言 / 强制观战 / 禁建等惩罚真正生效后，由各应用入口发射。
 *
 * 字段均为稳定值（不带 Player 对象），供检举系统在任意时刻处理。source：
 * - "direct"：玩家直接操作（面板/命令），施罚者 = operatorUid；
 * - "vote"：投票通过后施加，施罚者归因为投票发起者；
 * - "system"：系统/脚本自动施加，operatorUid 为空 → 不触发检举。
 */
data class PunishmentAppliedEvent(
    /** 惩罚类型："mute" / "ob" / "buildban"（与 punishmentReport 的展示/解罚逻辑对应）。 */
    val kind: String,
    /** 本次应用记录的递增 id（同一进程内唯一，用于防重复检举/日志）。 */
    val recordId: Long,
    val source: String,
    val operatorUid: String?,
    val operatorName: String?,
    /** 施罚者信任等级序（3++=38、4=40 为管理员层级，不触发检举）。 */
    val operatorLevelOrder: Int,
    /** 施罚者的全部主体标识（uuid/账号 uid），用于封禁记录跨主体生效。 */
    val operatorUids: Set<String>,
    /** 目标会话 UUID（定位在线玩家）。 */
    val targetUuid: String,
    /** 目标的全部主体标识（解除惩罚时按 uid 清理）。 */
    val targetUids: Set<String>,
    val targetName: String,
    /** 目标当前会话是否已登录账号（游客=false，游客不受检举保护）。 */
    val targetAuthed: Boolean,
    /** 带时间惩罚的时长（分钟）；null = 无期限/永久。 */
    val durationMinutes: Int?,
    val reason: String,
) : Event {
    /** 是否由限制类投票通过后施加（检举入口 b：投票限制成功也可检举，需先选检举理由）。 */
    val fromVote: Boolean get() = source == "vote"

    override val handler: Event.Handler get() = Companion

    companion object : Event.Handler()
}

/**
 * 惩罚解除事件：检举投票通过后由 punishmentReport 发射，各惩罚实现脚本监听后
 * 只清理自己负责的那一类状态（按 uid 清理，目标离线也能处理）。
 */
data class PunishmentLiftedEvent(
    val kind: String,
    val recordId: Long,
    val targetUuid: String,
    val targetUids: Set<String>,
    val targetName: String,
    /** 解除原因（例如“检举投票通过”）。 */
    val reason: String,
) : Event {
    override val handler: Event.Handler get() = Companion

    companion object : Event.Handler()
}

// ---------- 配置 ----------

private val nonAdminMaxPunishMinutes by config.key(1440, "非管理员层级(低于3++)单次带时间限制性惩罚的最大时长(分钟)")
private val punishRepeatCooldownHours by config.key(24, "非管理员层级对同一玩家重复施加限制性惩罚的冷却(小时)，跨禁言/观战/禁建共用")
private val reportBanHours by config.key(24, "被检举成功后禁止施罚者使用限制权限的时长(小时)")
private val reportVoteStartBanHours by config.key(24, "投票类惩罚被检举成功后，额外禁止施罚者发起限制类投票(ob/mute等)的时长(小时)")
private val permanentDirectBanStrikes by config.key(3, "累计成功检举达到该次数后永久禁止施罚者的直接限制权限")
private val permanentVoteStartBanStrikes by config.key(6, "累计成功检举达到该次数后永久禁止施罚者发起限制类投票")

/** 管理员层级的等级序（3++ = 38）。 */
private val adminTierOrder = with(trustLevel) { trustLevelOrder("3++") }

// 供其它脚本/弹窗读取的规则参数（本次改动的配置都从这里取，不在调用方重复定义）。
fun nonAdminMaxPunishMinutesValue(): Int = nonAdminMaxPunishMinutes.coerceAtLeast(1)
fun reportBanHoursValue(): Int = reportBanHours.coerceAtLeast(1)
fun reportVoteStartBanHoursValue(): Int = reportVoteStartBanHours.coerceAtLeast(1)
fun permanentDirectBanStrikesValue(): Int = permanentDirectBanStrikes.coerceAtLeast(1)
fun permanentVoteStartBanStrikesValue(): Int = permanentVoteStartBanStrikes.coerceAtLeast(1)
/** 兼容旧调用（原“永久封禁阈值”）：现对应“永久禁止直接限制”的阈值。 */
fun permanentReportStrikeThresholdValue(): Int = permanentDirectBanStrikesValue()
fun punishRepeatCooldownMillisValue(): Long = punishRepeatCooldownHours.coerceAtLeast(0).toLong() * 3_600_000L

// ---------- 持久化状态：检举封禁 + 24h 冷却 ----------
// 用 MdtPunishmentReports + MdtKvExpirable 增量异步读写，跨重启保留。

private val PERMANENT_UNTIL = Long.MAX_VALUE
private val PUNISH_LOCK = Any()

/**
 * 检举封禁记录（限制性权限封禁）。
 * - untilMillis：直接限制权封禁到期，Long.MAX_VALUE 表示永久；
 * - voteStartUntilMillis：额外封禁“发起限制类投票”的到期时间，0=未封，Long.MAX_VALUE=永久；
 * - strikeCount：累计被成功检举次数（跨重启保留；记录过期后也保留，用于阈值判断）。
 */
data class RestrictionBanInfo(
    val uid: String,
    val name: String,
    val untilMillis: Long,
    val strikeCount: Int,
    val voteStartUntilMillis: Long = 0L,
) {
    val permanent: Boolean get() = untilMillis == PERMANENT_UNTIL

    val voteStartPermanent: Boolean get() = voteStartUntilMillis == PERMANENT_UNTIL

    fun active(now: Long = System.currentTimeMillis()): Boolean = permanent || untilMillis > now

    fun voteStartActive(now: Long = System.currentTimeMillis()): Boolean =
        voteStartPermanent || voteStartUntilMillis > now
}

private val restrictionBans = linkedMapOf<String, RestrictionBanInfo>()
private val punishCooldowns = linkedMapOf<String, Long>()
private var punishStateLoaded = false
private var punishStateLoadInFlight = false
private var lastPunishLoadWarnAt = 0L
private var lastPunishPersistWarnAt = 0L
private var punishPersistSuccessLogged = false
// 异步落库：锁内仅记录待提交的增量键，由单个 IO 协程串行 upsert/delete，避免全量覆盖或乱序。
private val pendingUpsertBans = linkedMapOf<String, RestrictionBanInfo>()
private val pendingDeleteBans = linkedSetOf<String>()
private val pendingUpsertCooldowns = linkedMapOf<String, Long>()
private var punishPersistInFlight = false

private fun sanitizePersistText(text: String): String =
    text.replace('|', '/').replace('\n', ' ').replace('\r', ' ').trim()

/** 是否已完成 DB 状态加载；未完成时规则查询返回“无封禁/无冷却”的安全默认值（放行），不阻塞游戏线程。 */
fun isPunishStateLoaded(): Boolean = punishStateLoaded

/**
 * 读取 DB 中的检举封禁/冷却记录（只在 Dispatchers.IO 调用）。
 * 与游戏线程可能已写入的早期状态合并：内存里已有的键优先，避免加载覆盖刚发生的记录。
 */
private fun loadPunishStateFromDb(): Pair<Int, Int> {
    val dbBans = MdtStorage.loadAllPunishmentReports()
    val dbCooldowns = MdtStorage.loadActivePunishmentCooldowns(System.currentTimeMillis())
    synchronized(PUNISH_LOCK) {
        dbBans.forEach { row ->
            val uid = row.uid.trim()
            if (uid.isEmpty() || restrictionBans.containsKey(uid)) return@forEach
            restrictionBans[uid] = RestrictionBanInfo(
                uid = uid,
                name = row.name,
                untilMillis = row.untilMillis,
                strikeCount = row.strikeCount,
                voteStartUntilMillis = row.voteStartUntilMillis,
            )
        }
        dbCooldowns.forEach { (key, until) ->
            if (!punishCooldowns.containsKey(key)) {
                punishCooldowns[key] = until
            }
        }
        return restrictionBans.size to punishCooldowns.size
    }
}

/** 请求异步加载持久化状态（幂等、不阻塞游戏线程）；DB 未就绪时 60s 内最多告警一次，下次查询自动重试。 */
private fun requestPunishStateLoad() {
    synchronized(PUNISH_LOCK) {
        if (punishStateLoaded || punishStateLoadInFlight) return
        punishStateLoadInFlight = true
    }
    launch(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val result = runCatching { loadPunishStateFromDb() }
        synchronized(PUNISH_LOCK) {
            punishStateLoadInFlight = false
            if (result.isSuccess) punishStateLoaded = true
        }
        result.onSuccess { counts ->
            logger.info(
                "[惩罚体系] 已异步加载持久化状态：检举封禁 ${counts.first} 条、冷却 ${counts.second} 条，耗时 ${System.currentTimeMillis() - startedAt}ms，线程=${Thread.currentThread().name}"
            )
        }.onFailure { error ->
            val now = System.currentTimeMillis()
            val shouldWarn = synchronized(PUNISH_LOCK) {
                if (now - lastPunishLoadWarnAt < 60_000L) false
                else {
                    lastPunishLoadWarnAt = now
                    true
                }
            }
            if (shouldWarn) logger.warning("加载惩罚体系持久化状态失败（60s 内最多告警一次，将自动重试）: ${error.message}")
        }
    }
}

/**
 * 在锁内排入增量变更并调度异步落库（调用方需已持有 PUNISH_LOCK）。
 * 用“单 IO 协程串行执行增量 upsert/delete”保证不乱序、不阻塞游戏线程。
 */
private fun startPunishPersistLocked() {
    if (punishPersistInFlight) return
    punishPersistInFlight = true
    launch(Dispatchers.IO) {
        while (true) {
            val batch = synchronized(PUNISH_LOCK) {
                if (pendingUpsertBans.isEmpty() && pendingDeleteBans.isEmpty() && pendingUpsertCooldowns.isEmpty()) {
                    null
                } else {
                    val upserts = pendingUpsertBans.values.toList()
                    val deletes = pendingDeleteBans.toList()
                    val cooldowns = pendingUpsertCooldowns.entries.map { it.key to it.value }
                    pendingUpsertBans.clear()
                    pendingDeleteBans.clear()
                    pendingUpsertCooldowns.clear()
                    Triple(upserts, deletes, cooldowns)
                }
            } ?: break
            runCatching {
                batch.second.forEach { uid -> MdtStorage.deletePunishmentReport(uid) }
                batch.first.forEach { info ->
                    MdtStorage.upsertPunishmentReport(
                        MdtStorage.PunishmentReportRecord(
                            uid = info.uid,
                            name = sanitizePersistText(info.name),
                            untilMillis = info.untilMillis,
                            strikeCount = info.strikeCount,
                            voteStartUntilMillis = info.voteStartUntilMillis,
                        )
                    )
                }
                batch.third.forEach { (pairKey, untilMillis) ->
                    MdtStorage.upsertPunishmentCooldown(pairKey, untilMillis)
                }
            }.onSuccess {
                if (!punishPersistSuccessLogged) {
                    punishPersistSuccessLogged = true
                    logger.info("[惩罚体系] 异步落库已生效（写线程=${Thread.currentThread().name}），后续变更均在 IO 线程异步写")
                }
            }.onFailure { error ->
                val now = System.currentTimeMillis()
                val shouldWarn = synchronized(PUNISH_LOCK) {
                    if (now - lastPunishPersistWarnAt < 60_000L) false
                    else {
                        lastPunishPersistWarnAt = now
                        true
                    }
                }
                if (shouldWarn) logger.warning("异步保存惩罚体系状态失败（60s 内最多告警一次，下次变更会重试）: ${error.message}")
            }
        }
        synchronized(PUNISH_LOCK) { punishPersistInFlight = false }
    }
}

private fun queueBanUpsertLocked(key: String, info: RestrictionBanInfo) {
    pendingDeleteBans.remove(key)
    pendingUpsertBans[key] = info
    startPunishPersistLocked()
}

private fun queueBanDeleteLocked(key: String) {
    pendingUpsertBans.remove(key)
    pendingDeleteBans += key
    startPunishPersistLocked()
}

private fun queueCooldownUpsertLocked(pairKey: String, until: Long) {
    pendingUpsertCooldowns[pairKey] = until
    startPunishPersistLocked()
}

// ---------- 等级/时长/冷却/封禁 规则函数 ----------

/** 返回值：剩余毫秒；0 = 未被封禁；Long.MAX_VALUE = 永久封禁。 */
fun formatPunishLeft(millis: Long): String {
    if (millis >= PERMANENT_UNTIL) return "永久"
    val totalSeconds = (millis / 1000).coerceAtLeast(1)
    val days = totalSeconds / 86400
    val hours = totalSeconds % 86400 / 3600
    val minutes = totalSeconds % 3600 / 60
    val seconds = totalSeconds % 60
    return buildString {
        if (days > 0) append("${days}天")
        if (hours > 0) append("${hours}小时")
        if (minutes > 0) append("${minutes}分钟")
        if (days == 0L && hours == 0L && minutes == 0L) append("${seconds}秒")
    }
}

fun isAdminTierLevel(levelOrder: Int): Boolean = levelOrder >= adminTierOrder

fun applierLevelOrder(player: Player?): Int =
    player?.let { p -> with(trustLevel) { getTrustLevelOrder(p) } } ?: -1

fun applierLevelOrderByUid(uid: String): Int =
    if (uid.isBlank()) -1 else with(trustLevel) { getTrustLevelOrder(uid) }

/** 该组 uid 是否处于“被检举封禁限制权限”状态；0 = 未封禁，Long.MAX_VALUE = 永久。 */
fun restrictionBanLeftMillis(uids: Iterable<String>): Long {
    val keys = uids.filter { it.isNotBlank() }.toSet()
    if (keys.isEmpty()) return 0L
    if (!punishStateLoaded) {
        requestPunishStateLoad()
        return 0L // 状态未加载完成：按“无封禁”放行，不在游戏线程阻塞等 DB
    }
    val now = System.currentTimeMillis()
    var best = 0L
    synchronized(PUNISH_LOCK) {
        keys.forEach { uid ->
            val record = restrictionBans[uid] ?: return@forEach
            if (!record.active(now)) return@forEach
            val left = if (record.permanent) PERMANENT_UNTIL else (record.untilMillis - now).coerceAtLeast(0L)
            if (left > best) best = left
        }
    }
    return best
}

/** 该组 uid 命中的最佳封禁记录（优先永久/有效/次数多）。 */
fun restrictionBanInfo(uids: Iterable<String>): RestrictionBanInfo? {
    val keys = uids.filter { it.isNotBlank() }.toSet()
    if (keys.isEmpty()) return null
    if (!punishStateLoaded) {
        requestPunishStateLoad()
        return null
    }
    synchronized(PUNISH_LOCK) {
        return keys.mapNotNull { restrictionBans[it] }
            .maxWithOrNull(
                compareBy<RestrictionBanInfo> { if (it.permanent) 2 else if (it.active()) 1 else 0 }
                    .thenBy { it.strikeCount }
                    .thenBy { it.untilMillis }
            )
    }
}

fun restrictionBanBlockMessage(leftMillis: Long, action: String = "使用限制性权限"): String =
    if (leftMillis >= PERMANENT_UNTIL) "[red]你已被永久禁止${action}（多次被检举成功）。"
    else "[red]你当前被禁止${action}（剩余 [white]${formatPunishLeft(leftMillis)}[red]）。"

// ---------- 检举封禁公开查询 API（供 UI / 入口脚本使用；全部内存查询，无 DB） ----------

/** 玩家全部主体 uid（会话 uuid + 账号主体），供 UI/入口统一口径。 */
fun punishSubjectUids(player: Player): Set<String> =
    runCatching { (PlayerData[player].ids + PlayerData[player].id).filter { it.isNotBlank() }.toSet() }
        .getOrDefault(setOf(player.uuid()))

/** 累计被成功检举次数（含已过期封禁记录；旧数据兼容）。 */
fun strikeCount(uid: String): Int =
    if (uid.isBlank()) 0 else (restrictionBanInfo(listOf(uid))?.strikeCount ?: 0)

fun strikeCount(uids: Iterable<String>): Int = restrictionBanInfo(uids)?.strikeCount ?: 0
fun strikeCount(player: Player): Int = strikeCount(punishSubjectUids(player))

/** 直接限制权封禁剩余毫秒；0=未封，Long.MAX_VALUE=永久。 */
fun directRestrictBanLeftMillis(uids: Iterable<String>): Long = restrictionBanLeftMillis(uids)
fun directRestrictBanLeftMillis(player: Player): Long = directRestrictBanLeftMillis(punishSubjectUids(player))

fun isDirectRestrictPermanentlyBanned(uids: Iterable<String>): Boolean =
    restrictionBanInfo(uids)?.permanent == true
fun isDirectRestrictPermanentlyBanned(player: Player): Boolean =
    isDirectRestrictPermanentlyBanned(punishSubjectUids(player))

/** 发起限制类投票权封禁剩余毫秒；0=未封，Long.MAX_VALUE=永久。 */
fun restrictVoteStartBanLeftMillis(uids: Iterable<String>): Long {
    val keys = uids.filter { it.isNotBlank() }.toSet()
    if (keys.isEmpty()) return 0L
    if (!punishStateLoaded) {
        requestPunishStateLoad()
        return 0L // 状态未加载完成：按“未封禁”放行，不在游戏线程阻塞等 DB
    }
    val now = System.currentTimeMillis()
    var best = 0L
    synchronized(PUNISH_LOCK) {
        keys.forEach { uid ->
            val record = restrictionBans[uid] ?: return@forEach
            if (!record.voteStartActive(now)) return@forEach
            val left = if (record.voteStartPermanent) PERMANENT_UNTIL else (record.voteStartUntilMillis - now).coerceAtLeast(0L)
            if (left > best) best = left
        }
    }
    return best
}

fun restrictVoteStartBanLeftMillis(player: Player): Long = restrictVoteStartBanLeftMillis(punishSubjectUids(player))

fun isRestrictVoteStartPermanentlyBanned(uids: Iterable<String>): Boolean =
    restrictionBanInfo(uids)?.voteStartPermanent == true
fun isRestrictVoteStartPermanentlyBanned(player: Player): Boolean =
    isRestrictVoteStartPermanentlyBanned(punishSubjectUids(player))

/** 是否可以“直接限制他人”（禁言/观战/禁建；UI 按钮显隐/入口检查用）。 */
fun canDirectRestrict(uid: String): Boolean = canDirectRestrict(listOf(uid))
fun canDirectRestrict(uids: Iterable<String>): Boolean = directRestrictBanLeftMillis(uids) <= 0L
fun canDirectRestrict(player: Player): Boolean = canDirectRestrict(punishSubjectUids(player))

/** 是否可以“发起限制类投票（ob/mute 等）”（UI 按钮显隐/入口检查用；自救类 quitOb/quitMute 不受此限）。 */
fun canStartRestrictVote(uid: String): Boolean = canStartRestrictVote(listOf(uid))
fun canStartRestrictVote(uids: Iterable<String>): Boolean = restrictVoteStartBanLeftMillis(uids) <= 0L
fun canStartRestrictVote(player: Player): Boolean = canStartRestrictVote(punishSubjectUids(player))

/** 直接限制被禁时的提示文案（null=可施加）。 */
fun restrictionBlockReason(uids: Iterable<String>): String? {
    val left = restrictionBanLeftMillis(uids)
    return if (left > 0L) restrictionBanBlockMessage(left) else null
}
fun restrictionBlockReason(player: Player): String? = restrictionBlockReason(punishSubjectUids(player))

/** 发起限制类投票被禁时的提示文案（null=可发起）。 */
fun restrictVoteStartBlockReason(uids: Iterable<String>): String? {
    val left = restrictVoteStartBanLeftMillis(uids)
    if (left <= 0L) return null
    if (left >= PERMANENT_UNTIL) return "[red]你已被永久禁止发起限制他人（观战/禁言等）的投票。"
    return "[red]你因被检举成功，当前被禁止发起限制类投票（剩余 [white]${formatPunishLeft(left)}[red]）。"
}
fun restrictVoteStartBlockReason(player: Player): String? = restrictVoteStartBlockReason(punishSubjectUids(player))

/** (施罚者, 目标) 24h 冷却剩余毫秒；0 = 可施加。 */
fun punishCooldownLeftMillis(operatorUids: Iterable<String>, targetUids: Iterable<String>): Long {
    val opKeys = operatorUids.filter { it.isNotBlank() }.toSet()
    val targetKeys = targetUids.filter { it.isNotBlank() }.toSet()
    if (opKeys.isEmpty() || targetKeys.isEmpty()) return 0L
    if (!punishStateLoaded) {
        requestPunishStateLoad()
        return 0L // 状态未加载完成：按“无冷却”放行，不在游戏线程阻塞等 DB
    }
    val now = System.currentTimeMillis()
    var best = 0L
    synchronized(PUNISH_LOCK) {
        punishCooldowns.entries.removeIf { it.value <= now }
        opKeys.forEach { op ->
            targetKeys.forEach { target ->
                val until = punishCooldowns["$op|$target"] ?: 0L
                if (until - now > best) best = until - now
            }
        }
    }
    return best.coerceAtLeast(0L)
}

/** 记录一次真实生效的限制性惩罚的 24h 冷却（仅非管理员层级施罚者调用）。 */
private fun markPunishmentApplied(operatorUids: Iterable<String>, targetUids: Iterable<String>) {
    val opKeys = operatorUids.filter { it.isNotBlank() }.toSet()
    val targetKeys = targetUids.filter { it.isNotBlank() }.toSet()
    val cooldown = punishRepeatCooldownMillisValue()
    if (opKeys.isEmpty() || targetKeys.isEmpty() || cooldown <= 0L) return
    if (!punishStateLoaded) requestPunishStateLoad()
    val now = System.currentTimeMillis()
    synchronized(PUNISH_LOCK) {
        punishCooldowns.entries.removeIf { it.value <= now }
        val until = now + cooldown
        opKeys.forEach { op ->
            targetKeys.forEach { target ->
                val pairKey = "$op|$target"
                punishCooldowns[pairKey] = until
                queueCooldownUpsertLocked(pairKey, until)
            }
        }
    }
}

/** 应用成功后记录冷却；管理员层级/系统施加不记录（用户口径：管理员不受限）。 */
fun markPunishmentAppliedIfNeeded(
    operatorUids: Iterable<String>,
    operatorLevelOrder: Int,
    targetUids: Iterable<String>,
) {
    if (operatorLevelOrder < 0 || isAdminTierLevel(operatorLevelOrder)) return
    markPunishmentApplied(operatorUids, targetUids)
}

/**
 * 应用前统一检查结果：
 * - blockReason 非空 = 拒绝施加（已含给操作者的中文提示）；
 * - allowedMinutes = 钳制后的实际时长（null = 无时长/未指定）；
 * - note 非空 = 需要提示操作者的说明（例如“已按 1 天上限钳制”）。
 */
data class PunishDecision(
    val blockReason: String?,
    val allowedMinutes: Int?,
    val note: String?,
)

/**
 * 限制性惩罚应用前检查（顺序固定：检举封禁 → 24h 冷却 → 时长钳制/永久拒绝）。
 *
 * @param operatorUids 施罚者全部主体 uid（投票类传发起者）；空集/系统归因不做限制
 * @param operatorLevelOrder 施罚者实时等级序（-1 = 无归因/系统）
 * @param permanentRequest true = 本次请求的是“永久/无期限”类惩罚（禁言留空、禁建留空）
 */
fun preparePunishment(
    operatorUids: Iterable<String>,
    operatorLevelOrder: Int,
    targetUids: Iterable<String>,
    requestedMinutes: Int?,
    permanentRequest: Boolean,
): PunishDecision {
    val operatorKeys = operatorUids.filter { it.isNotBlank() }.toSet()
    // 系统/无归因：保持旧行为，不做新限制。
    if (operatorKeys.isEmpty() || operatorLevelOrder < 0) return PunishDecision(null, requestedMinutes, null)
    // 管理员层级（3++/4）不受钳制/冷却/检举封禁约束；被检举者事后升到 3++ 也按实时等级豁免。
    if (isAdminTierLevel(operatorLevelOrder)) return PunishDecision(null, requestedMinutes, null)

    val banLeft = restrictionBanLeftMillis(operatorKeys)
    if (banLeft > 0L) return PunishDecision(restrictionBanBlockMessage(banLeft), null, null)

    val targetKeys = targetUids.filter { it.isNotBlank() }.toSet()
    val cooldownLeft = punishCooldownLeftMillis(operatorKeys, targetKeys)
    if (cooldownLeft > 0L) {
        return PunishDecision(
            "[yellow]24 小时内你已对该玩家施加过限制性惩罚（禁言/观战/禁建共用冷却），需等待 [white]${formatPunishLeft(cooldownLeft)}[yellow] 后才能再次施加。",
            null,
            null,
        )
    }

    if (permanentRequest) {
        return PunishDecision(
            "[red]非管理员层级不能施加永久/无期限的限制性惩罚；带时间的惩罚最长 ${nonAdminMaxPunishMinutesValue()} 分钟（1 天）。",
            null,
            null,
        )
    }

    if (requestedMinutes == null) return PunishDecision(null, null, null)
    val cap = nonAdminMaxPunishMinutesValue()
    if (requestedMinutes > cap) {
        return PunishDecision(
            null,
            cap,
            "[yellow]你是非管理员层级，单次带时间惩罚最多 ${cap} 分钟（1 天），时长已自动调整为 ${cap} 分钟。",
        )
    }
    return PunishDecision(null, requestedMinutes, null)
}

/**
 * 检举投票成功：给施罚者累计一次“成功检举”，并按阈值封禁其权限。
 *
 * 用户口径（2026-10-18，替换原“>3 次”规则）：
 * - 每次检举成功：禁止其**直接限制他人** 1 天；累计 ≥3 次 → 永久禁止直接限制；
 * - 若被检举行为来自**投票限制**（fromVote）：额外禁止其**发起限制类投票**（ob/mute 等）1 天；
 *   累计 ≥6 次 → 永久禁止发起限制类投票（任何来源的检举达到阈值都生效）。
 *
 * 返回 null 表示施罚者 uid 无效。
 */
data class ReportStrikeResult(
    val uid: String,
    val name: String,
    val strikeCount: Int,
    /** 直接限制权是否已永久封禁。 */
    val permanent: Boolean,
    /** 本次直接限制权封禁时长（毫秒，永久为 Long.MAX_VALUE）。 */
    val banLeftMillis: Long,
    /** 本次是否额外封禁“发起限制类投票”。 */
    val voteStartBanned: Boolean = false,
    /** 发起限制类投票权是否已永久封禁。 */
    val voteStartPermanent: Boolean = false,
    /** 本次发起限制类投票权封禁时长（毫秒，永久为 Long.MAX_VALUE）；0=本次未新封。 */
    val voteStartBanLeftMillis: Long = 0L,
)

/** 直接限制（菜单/命令）被检举成功时调用。 */
fun applyReportStrike(
    operatorUid: String,
    operatorName: String,
    operatorUids: Iterable<String>,
): ReportStrikeResult? = applyReportStrikeInternal(operatorUid, operatorName, operatorUids, fromVote = false)

/** 投票类限制（/vote ob、/vote mute 生效）被检举成功时调用：除直接限制权外，额外封“发起限制类投票”。 */
fun applyReportStrikeForVote(
    operatorUid: String,
    operatorName: String,
    operatorUids: Iterable<String>,
): ReportStrikeResult? = applyReportStrikeInternal(operatorUid, operatorName, operatorUids, fromVote = true)

private fun applyReportStrikeInternal(
    operatorUid: String,
    operatorName: String,
    operatorUids: Iterable<String>,
    fromVote: Boolean,
): ReportStrikeResult? {
    val primary = operatorUid.trim()
    if (primary.isEmpty()) return null
    val keys = (operatorUids.filter { it.isNotBlank() } + primary).distinct()
    if (!punishStateLoaded) requestPunishStateLoad()
    val now = System.currentTimeMillis()
    val directThreshold = permanentDirectBanStrikesValue()
    val voteThreshold = permanentVoteStartBanStrikesValue()
    synchronized(PUNISH_LOCK) {
        val existing = keys.mapNotNull { restrictionBans[it] }
            .maxWithOrNull(compareBy<RestrictionBanInfo> { it.strikeCount }.thenBy { if (it.permanent) 1 else 0 })
        val strikeCount = (existing?.strikeCount ?: 0) + 1

        // 直接限制权：每次成功封 1 天；累计 ≥3 次永久。
        val directPermanent = existing?.permanent == true || strikeCount >= directThreshold
        val directBanLeft = if (directPermanent) PERMANENT_UNTIL else reportBanHoursValue().toLong() * 3_600_000L
        val directUntil = if (directPermanent) PERMANENT_UNTIL else now + directBanLeft

        // 发起限制类投票权：仅投票来源的检举额外封 1 天；累计 ≥6 次永久（任何来源都生效）。
        val votePermanent = existing?.voteStartPermanent == true || strikeCount >= voteThreshold
        val existingVoteUntil = existing?.voteStartUntilMillis ?: 0L
        val voteBanLeft: Long
        val voteUntil: Long
        val voteBanned: Boolean
        when {
            votePermanent -> {
                voteBanLeft = PERMANENT_UNTIL
                voteUntil = PERMANENT_UNTIL
                voteBanned = true
            }

            fromVote -> {
                voteBanLeft = reportVoteStartBanHoursValue().toLong() * 3_600_000L
                voteUntil = maxOf(existingVoteUntil, now + voteBanLeft)
                voteBanned = true
            }

            else -> {
                voteBanLeft = 0L
                voteUntil = existingVoteUntil
                voteBanned = false
            }
        }

        val record = RestrictionBanInfo(
            uid = primary,
            name = sanitizePersistText(operatorName.ifBlank { primary }),
            untilMillis = directUntil,
            strikeCount = strikeCount,
            voteStartUntilMillis = voteUntil,
        )
        keys.forEach { restrictionBans[it] = record }
        queueBanUpsertLocked(primary, record)
        return ReportStrikeResult(
            uid = record.uid,
            name = record.name,
            strikeCount = strikeCount,
            permanent = directPermanent,
            banLeftMillis = directBanLeft,
            voteStartBanned = voteBanned,
            voteStartPermanent = votePermanent,
            voteStartBanLeftMillis = voteBanLeft,
        )
    }
}

/** 清空一组 uid 的检举封禁记录与成功检举次数（4 级管理用）；返回是否确实清除。 */
fun clearRestrictionBan(uids: Iterable<String>): Boolean {
    val keys = uids.filter { it.isNotBlank() }.toSet()
    if (keys.isEmpty()) return false
    if (!punishStateLoaded) requestPunishStateLoad()
    synchronized(PUNISH_LOCK) {
        val matchedKeys = restrictionBans.entries
            .filter { (k, info) -> k in keys || info.uid in keys }
            .map { it.key }
        val deleteIds = (keys + matchedKeys + matchedKeys.mapNotNull { restrictionBans[it]?.uid }).toSet()
        var removed = false
        matchedKeys.forEach { k ->
            if (restrictionBans.remove(k) != null) removed = true
        }
        deleteIds.forEach { queueBanDeleteLocked(it) }
        return removed || deleteIds.isNotEmpty()
    }
}

/** 当前生效的检举封禁列表（直接限制/发起限制类投票任一生效即展示；管理命令/菜单用）。 */
fun activeRestrictionBans(): List<RestrictionBanInfo> {
    if (!punishStateLoaded) {
        requestPunishStateLoad()
        return emptyList()
    }
    val now = System.currentTimeMillis()
    return synchronized(PUNISH_LOCK) {
        restrictionBans.values
            .filter { it.active(now) || it.voteStartActive(now) }
            .distinctBy { "${it.uid}|${it.untilMillis}|${it.strikeCount}|${it.voteStartUntilMillis}" }
            .sortedWith(
                compareByDescending<RestrictionBanInfo> { it.permanent || it.voteStartPermanent }
                    .thenByDescending { maxOf(it.untilMillis, it.voteStartUntilMillis) }
            )
    }
}

/** 按全部主体 uid 查在线玩家（投票类归因对象可能已离线 → 返回 null）。 */
fun findOnlinePlayerByUids(uids: Iterable<String>): Player? {
    val keys = uids.filter { it.isNotBlank() }.toSet()
    if (keys.isEmpty()) return null
    return Groups.player.find { p ->
        runCatching { PlayerData[p].ids.any { it in keys } || PlayerData[p].id in keys }.getOrDefault(false)
    }
}

private val punishmentRecordSeq = AtomicLong(0L)

/**
 * 发射“惩罚已生效”事件；返回本次记录 id。发射失败不影响惩罚本身。
 *
 * 公开给 voteOb / playerBuildBan 等惩罚实现脚本调用（统一事件构造，避免各处重复）。
 */
fun emitPunishmentApplied(
    kind: String,
    target: Player,
    durationMinutes: Int?,
    operatorUid: String?,
    operatorName: String?,
    operatorLevelOrder: Int,
    operatorUids: Iterable<String>,
    source: String,
    reason: String,
): Long {
    val recordId = punishmentRecordSeq.incrementAndGet()
    runCatching {
        val data = PlayerData[target]
        val event = PunishmentAppliedEvent(
            kind = kind,
            recordId = recordId,
            source = source,
            operatorUid = operatorUid,
            operatorName = operatorName,
            operatorLevelOrder = operatorLevelOrder,
            operatorUids = operatorUids.filter { it.isNotBlank() }.toSet(),
            targetUuid = target.uuid(),
            targetUids = affectedKeys(data),
            targetName = target.plainName(),
            targetAuthed = data.authed,
            durationMinutes = durationMinutes,
            reason = reason.trim().ifEmpty { "未填写理由" },
        )
        launch { event.emitAsync() }
    }.onFailure { logger.warning("发射惩罚已生效事件失败: ${it.message}") }
    return recordId
}

/** 检举通过后按 uid 解除禁言（目标可能已离线）；返回是否确实清除了禁言状态。 */
fun liftMuteByUids(uids: Set<String>, targetUuid: String): Boolean {
    val cleanUids = uids.filter { it.isNotBlank() }.toSet()
    var removed = false
    cleanUids.forEach { uid ->
        if (temporaryMutes.getIfPresent(uid) != null) {
            temporaryMutes.invalidate(uid)
            removed = true
        }
    }
    if (targetUuid.isNotBlank()) muteReasonCache.invalidate(targetUuid)
    if (Thread.currentThread().name == "HeadlessApplication") {
        launch(Dispatchers.IO) {
            runCatching { cleanUids.forEach { MdtStorage.clearMute(it) } }
                .onFailure { logger.warning("异步解除检举禁言失败: ${it.message}") }
        }
    } else {
        cleanUids.forEach { uid ->
            if (MdtStorage.clearMute(uid)) removed = true
        }
    }
    launch(Dispatchers.game) {
        val player = Groups.player.find { it.uuid() == targetUuid }
            ?: Groups.player.find { p -> runCatching { PlayerData[p].ids.any { it in cleanUids } }.getOrDefault(false) }
        if (player != null) {
            muteReasonCache.put(player.uuid(), NO_MUTE)
            if (removed) player.sendMessage("[green]你受到的禁言惩罚已被检举投票解除。")
        }
    }
    if (removed) emitMuteChanged(cleanUids)
    return removed
}

listenTo<PunishmentLiftedEvent> {
    if (kind != "mute") return@listenTo
    val lifted = this
    launch(Dispatchers.IO) {
        runCatching { liftMuteByUids(lifted.targetUids, lifted.targetUuid) }
            .onFailure { logger.warning("检举解除禁言失败: ${it.message}") }
    }
}

// =====================================================================================
// 禁言实现
// =====================================================================================

private fun resolveOnlineTarget(text: String): Player? =
    resolveSingleOnlinePlayer(text, fuzzy = false, allowSelector = false)

private fun affectedKeys(data: PlayerData): Set<String> =
    (data.ids + data.id + data.uuid).filter { it.isNotBlank() }.toSet()

private fun loadMuteReason(data: PlayerData): String? {
    for (id in affectedKeys(data)) {
        MdtStorage.getMuteReason(id)?.let { return it }
    }
    return null
}

private fun temporaryMuteReason(data: PlayerData): String? {
    val now = System.currentTimeMillis()
    val keys = affectedKeys(data)
    var result: String? = null
    keys.forEach { key ->
        val mute = temporaryMutes.getIfPresent(key) ?: return@forEach
        if (mute.untilMillis <= now) {
            temporaryMutes.invalidate(key)
        } else if (result == null) {
            result = mute.reason
        }
    }
    return result
}

private fun cacheMuteReason(uuid: String, reason: String?) {
    muteReasonCache.put(uuid, reason ?: NO_MUTE)
}

private fun preloadMuteReasonAsync(uuid: String, data: PlayerData) {
    launch(Dispatchers.IO) {
        runCatching { cacheMuteReason(uuid, loadMuteReason(data)) }
            .onFailure { logger.warning("异步加载玩家禁言状态失败: ${data.name} ${it.message}") }
    }
}

fun muteReason(player: Player): String? {
    temporaryMuteReason(PlayerData[player])?.let { return it }
    muteReasonCache.getIfPresent(player.uuid())?.let { return it.takeIf { reason -> reason != NO_MUTE } }
    val data = PlayerData[player]
    if (Thread.currentThread().name == "HeadlessApplication") {
        preloadMuteReasonAsync(player.uuid(), data)
        return null
    }
    val reason = loadMuteReason(data)
    cacheMuteReason(player.uuid(), reason)
    return reason
}

fun isMuted(target: Player): Boolean = muteReason(target) != null

/**
 * 该玩家是否处于"永久/无期限禁言"（MdtSettings 落库记录，无到期时间）。
 *
 * 只读数据库记录：临时禁言仅存在于内存 temporaryMutes，不会命中这里。
 * 供 /vote quitMute 自救投票判断口径 —— 永久禁言不允许自救解除，需管理员处理。
 */
fun isPermanentMuted(target: Player): Boolean {
    muteReasonCache.getIfPresent(target.uuid())?.let { cached ->
        return cached != NO_MUTE && cached.isNotBlank()
    }
    val data = runCatching { PlayerData[target] }.getOrNull() ?: return false
    if (Thread.currentThread().name == "HeadlessApplication") {
        preloadMuteReasonAsync(target.uuid(), data)
        return false
    }
    val reason = runCatching { loadMuteReason(data) }.getOrNull()
    cacheMuteReason(target.uuid(), reason)
    return !reason.isNullOrBlank()
}

fun canManagePlayerMute(operator: Player, target: Player): Boolean =
    with(trustLevel) { canDirectRestrictTrustTarget(operator, target) }

fun mutePlayer(target: Player, reason: String, operator: Player? = null): Boolean {
    if (operator != null && !canManagePlayerMute(operator, target)) return false
    val operatorData = operator?.let { PlayerData[it] }
    val operatorUids = operatorData?.ids ?: emptySet()
    val operatorUid = operatorData?.id
    val operatorLevel = applierLevelOrder(operator)
    val targetData = PlayerData[target]
    val affectedUids = affectedKeys(targetData)

    // 永久禁言属于“无时长”惩罚：非管理员层级直接拒绝（用户口径 Q3）。
    val decision = preparePunishment(
        operatorUids = operatorUids,
        operatorLevelOrder = operatorLevel,
        targetUids = affectedUids,
        requestedMinutes = null,
        permanentRequest = true,
    )
    decision.blockReason?.let { reasonText ->
        operator?.sendMessage(reasonText)
        return false
    }

    val finalReason = reason.trim().ifEmpty { "未填写理由" }
    launch(Dispatchers.IO) {
        runCatching { affectedUids.forEach { MdtStorage.setMute(it, finalReason, operatorUid) } }
            .onFailure { logger.warning("异步保存禁言状态失败: ${it.message}") }
    }

    val operatorName = operator?.name ?: "系统"
    target.sendMessage(
        """
            |[red]你已被禁言
            |[yellow]原因：[white]$finalReason
            |[yellow]可联系有权限的协管/管理进行解除
        """.trimMargin()
    )
    operator?.sendMessage("[green]已禁言 [white]${target.name}[green]，原因：[yellow]$finalReason")
    logger.info("$operatorName 禁言了 ${target.plainName()}，原因：$finalReason")
    cacheMuteReason(target.uuid(), finalReason)
    emitMuteChanged(affectedUids)
    markPunishmentAppliedIfNeeded(operatorUids, operatorLevel, affectedUids)
    emitPunishmentApplied(
        kind = "mute",
        target = target,
        durationMinutes = null,
        operatorUid = operatorUid,
        operatorName = operator?.name,
        operatorLevelOrder = operatorLevel,
        operatorUids = operatorUids,
        source = if (operator == null) "system" else "direct",
        reason = finalReason,
    )
    return true
}

private fun applyTemporaryMute(
    target: Player,
    minutes: Int,
    finalReason: String,
    operatorName: String,
): Set<String> {
    val until = System.currentTimeMillis() + minutes * 60_000L
    val targetData = PlayerData[target]
    val affectedUids = affectedKeys(targetData)
    val record = TemporaryMute(finalReason, until)
    affectedUids.forEach { temporaryMutes.put(it, record) }
    // 保留 muteReasonCache 中的永久禁言快照，避免临时禁言触发主线程查库或误判永久状态。

    target.sendMessage(
        """
            |[red]你已被临时禁言 [yellow]${minutes}分钟
            |[yellow]原因：[white]$finalReason
            |[yellow]可联系有权限的协管/管理进行解除
        """.trimMargin()
    )
    logger.info("$operatorName 临时禁言了 ${target.plainName()} ${minutes}分钟，原因：$finalReason")
    emitMuteChanged(affectedUids)
    return affectedUids
}

fun mutePlayerTemporary(target: Player, minutes: Int, reason: String, operator: Player? = null): Boolean {
    if (operator != null && !canManagePlayerMute(operator, target)) return false
    val operatorData = operator?.let { PlayerData[it] }
    val operatorUids = operatorData?.ids ?: emptySet()
    val operatorUid = operatorData?.id
    val operatorLevel = applierLevelOrder(operator)
    val targetKeys = affectedKeys(PlayerData[target])
    val decision = preparePunishment(
        operatorUids = operatorUids,
        operatorLevelOrder = operatorLevel,
        targetUids = targetKeys,
        requestedMinutes = minutes,
        permanentRequest = false,
    )
    decision.blockReason?.let { reasonText ->
        operator?.sendMessage(reasonText)
        return false
    }
    decision.note?.let { operator?.sendMessage(it) }
    val fixedMinutes = (decision.allowedMinutes ?: minutes).coerceAtLeast(1)
    val finalReason = reason.trim().ifEmpty { "未填写理由" }
    val operatorName = operator?.name ?: "系统"
    applyTemporaryMute(target, fixedMinutes, finalReason, operatorName)
    operator?.sendMessage("[green]已临时禁言 [white]${target.name}[green] [yellow]${fixedMinutes}分钟[green]，原因：[yellow]$finalReason")
    markPunishmentAppliedIfNeeded(operatorUids, operatorLevel, targetKeys)
    emitPunishmentApplied(
        kind = "mute",
        target = target,
        durationMinutes = fixedMinutes,
        operatorUid = operatorUid,
        operatorName = operator?.name,
        operatorLevelOrder = operatorLevel,
        operatorUids = operatorUids,
        source = if (operator == null) "system" else "direct",
        reason = finalReason,
    )
    return true
}

/**
 * 投票禁言的应用入口（voteMute 调用）：施罚者归因为投票发起者。
 *
 * 非管理员发起的投票同样受 1 天上限、24h 冷却、检举封禁约束（用户口径 Q4）。
 * 这里是**新增函数**而不是给 mutePlayerTemporary 加参数：加参数会改变编译签名，
 * 导致热重载后旧调用点（playerInfoTripleTap 的已编译代码）找不到方法。
 */
fun mutePlayerTemporaryByVote(
    target: Player,
    minutes: Int,
    reason: String,
    starterUid: String,
    starterName: String,
    starterUids: Set<String> = emptySet(),
): Boolean {
    val operatorKeys = (starterUids.filter { it.isNotBlank() } + starterUid).filter { it.isNotBlank() }.toSet()
    val operatorLevel = applierLevelOrderByUid(starterUid)
    val targetKeys = affectedKeys(PlayerData[target])
    val decision = preparePunishment(
        operatorUids = operatorKeys,
        operatorLevelOrder = operatorLevel,
        targetUids = targetKeys,
        requestedMinutes = minutes,
        permanentRequest = false,
    )
    decision.blockReason?.let { reasonText ->
        findOnlinePlayerByUids(operatorKeys)?.sendMessage(reasonText)
        return false
    }
    decision.note?.let { note -> findOnlinePlayerByUids(operatorKeys)?.sendMessage(note) }
    val fixedMinutes = (decision.allowedMinutes ?: minutes).coerceAtLeast(1)
    val finalReason = reason.trim().ifEmpty { "未填写理由" }
    applyTemporaryMute(target, fixedMinutes, finalReason, starterName)
    findOnlinePlayerByUids(operatorKeys)
        ?.sendMessage("[green]投票已通过：已临时禁言 [white]${target.name}[green] [yellow]${fixedMinutes}分钟[green]。")
    markPunishmentAppliedIfNeeded(operatorKeys, operatorLevel, targetKeys)
    emitPunishmentApplied(
        kind = "mute",
        target = target,
        durationMinutes = fixedMinutes,
        operatorUid = starterUid.ifBlank { null },
        operatorName = starterName.ifBlank { null },
        operatorLevelOrder = operatorLevel,
        operatorUids = operatorKeys,
        source = "vote",
        reason = finalReason,
    )
    return true
}

fun unmutePlayer(target: Player, operator: Player? = null): Boolean {
    if (operator != null && !canManagePlayerMute(operator, target)) return false
    val data = PlayerData[target]
    val affected = affectedKeys(data)
    var removed = false
    affected.forEach {
        if (temporaryMutes.getIfPresent(it) != null) {
            temporaryMutes.invalidate(it)
            removed = true
        }
    }
    val cached = muteReasonCache.getIfPresent(target.uuid())
    val hadPersistentMute = cached != null && cached != NO_MUTE
    if (hadPersistentMute || cached == null) {
        if (hadPersistentMute) removed = true
        launch(Dispatchers.IO) {
            runCatching { affected.forEach { MdtStorage.clearMute(it) } }
                .onFailure { logger.warning("异步解除禁言失败: ${it.message}") }
        }
    }
    if (!removed) return false

    val operatorName = operator?.name ?: "系统"
    target.sendMessage("[green]你已被解除禁言")
    operator?.sendMessage("[green]已解除 [white]${target.name}[green] 的禁言")
    logger.info("$operatorName 解除了 ${target.plainName()} 的禁言")
    cacheMuteReason(target.uuid(), null)
    emitMuteChanged((data.ids + data.id).toSet())
    return true
}

// 被禁言者自救投票豁免（用户 2026-10-17 批准/扩展）：放行"解除自己限制"的自救投票。
// 允许的写法 = quitOb / quitMute 的真实命令名/别名（见 voteOb.kts、voteMute.kts 的注册），大小写不敏感。
private val SELF_RESCUE_VOTE_SUBCOMMANDS =
    setOf("quitob", "quob", "解除观战", "退出观战", "quitmute", "解除禁言", "解禁")

private fun shouldBlockMutedInput(text: String): Boolean {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("/")) return true

    val commandText = trimmed.removePrefix("/")
    val commandName = commandText.substringBefore(" ").substringBefore("\t").lowercase()

    // 被禁言者可能同时被强制观战：必须能用 /vote quitOb 自救，否则自救入口被禁言拦死。
    // 只豁免这一个自救子命令，其它 vote 子命令（ob/kick/mute 等）仍照常拦截。
    if (commandName == "vote" || commandName == "投票") {
        val rest = commandText.substringAfter(" ", "").trim()
        val subCommand = rest.substringBefore(" ").substringBefore("\t").lowercase()
        if (subCommand in SELF_RESCUE_VOTE_SUBCOMMANDS) return false
    }

    // 禁言玩家不允许继续通过聊天类指令或投票聊天入口绕过限制。
    return commandName in setOf("t", "a", "vote", "投票", "votekick")
}

listenTo<OnChat> {
    if (!shouldBlockMutedInput(text)) return@listenTo
    muteReason(player) ?: return@listenTo
    received = true
    launch(Dispatchers.game) {
        player.sendMessage("[yellow]你已被禁言，可联系有权限的协管/管理进行解除")
    }
}

listen<EventType.PlayerJoin> {
    val uuid = it.player.uuid()
    val data = PlayerData[it.player]
    launch(Dispatchers.IO) {
        runCatching { cacheMuteReason(uuid, loadMuteReason(data)) }
            .onFailure { logger.warning("预加载玩家禁言状态失败: ${data.name} ${it.message}") }
    }
}

listen<EventType.PlayerLeave> {
    muteReasonCache.invalidate(it.player.uuid())
}

command("playermute", "管理指令：禁言玩家") {
    usage = "<玩家id/3位id/#游戏id> [理由]"
    aliases = listOf("pmute", "mute", "禁言")
    permission = "wayzer.admin.playerMute"
    body {
        if (arg.isEmpty()) replyUsage()
        val target = try {
            resolveOnlineTarget(arg[0])
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "目标格式错误")))
        } ?: returnReply("[red]未找到在线玩家".with())
        if (player != null && !canManagePlayerMute(player!!, target)) {
            returnReply("[red]权限不足：3+只能处理0/1/2级玩家，3++可处理低于3++的玩家，4级保留全局管理。".with())
        }
        val reason = arg.drop(1).joinToString(" ").ifBlank { "未填写理由" }
        if (!mutePlayer(target, reason, player)) returnReply("[yellow]操作者权限或目标等级已变化（或触发了时限/冷却/检举封禁规则），禁言已取消。".with())
        reply("[green]已禁言 [white]{target.name}".with("target" to target))
    }
}

command("playerunmute", "管理指令：解除玩家禁言") {
    usage = "<玩家id/3位id/#游戏id>"
    aliases = listOf("punmute", "unmute", "解除禁言")
    permission = "wayzer.admin.playerMute"
    body {
        if (arg.isEmpty()) replyUsage()
        val target = try {
            resolveOnlineTarget(arg[0])
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "目标格式错误")))
        } ?: returnReply("[red]未找到在线玩家".with())
        if (player != null && !canManagePlayerMute(player!!, target)) {
            returnReply("[red]权限不足：3+只能处理0/1/2级玩家，3++可处理低于3++的玩家，4级保留全局管理。".with())
        }
        if (unmutePlayer(target, player)) {
            reply("[green]已解除 [white]{target.name}[green] 的禁言".with("target" to target))
        } else {
            reply("[yellow]目标当前未被禁言".with())
        }
    }
}

PermissionApi.registerDefault("wayzer.admin.playerMute", group = "@admin")

onEnable {
    // 性能：持久化状态（检举封禁/24h 冷却）在启用时异步预加载，避免第一次惩罚施加时在游戏线程做同步 DB 事务。
    // 预加载完成前规则查询返回安全默认值（无封禁/无冷却，放行），不会阻塞游戏线程。
    requestPunishStateLoad()
}
