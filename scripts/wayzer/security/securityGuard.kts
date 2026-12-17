@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/utilNextChat", "聊天拦截")
@file:Depends("coreMindustry/menu", "菜单风控接口")
@file:Depends("wayzer/map/betterTeam", "风险模式未登录观战")
@file:Depends("wayzer/user/accountAuth", "账号登录态")
@file:Depends("wayzer/user/accountGuestControl", "今日游客观战控制")
@file:Depends("wayzer/user/trustLevel", "信任等级权限")
@file:Depends("wayzer/reGrief/trafficMonitor", "上行流量估算")
@file:Depends("wayzer/cmds/unitSelector", "统一单玩家查找与选择器护栏")
@file:Depends("wayzer/security/ipAccessGuard", "IP准入风控开关")
@file:Depends("wayzer/security/guestLockdown", "游客一键全封闭锁定")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreMindustry.IMenuOpenGuard
import coreMindustry.UtilNextChat.OnChat
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.actionRow
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.pagerBar
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.cmds.resolveSingleOnlinePlayer
import wayzer.lib.ConnectAsyncEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.TrustLevelChangedEvent
import wayzer.map.BetterTeam
import wayzer.reGrief.TrafficMonitor
import wayzer.user.AccountGuestControl
import wayzer.user.TrustLevel
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

name = "MDT安全风控"

private enum class SecurityMode { NORMAL, GUARD, ENHANCED }
private enum class PenaltyAction { NONE, WARN, KICK, BAN }

private data class ModeState(
    val mode: SecurityMode,
    val until: Long,
    val reason: String,
)

private data class IpBanRecord(
    val ip: String,
    val until: Long,
    val reason: String,
    val operatorUid: String?,
    val targetUuid: String? = null,
    val targetName: String? = null,
)

data class IpBanInfo(
    val ip: String,
    val until: Long,
    val reason: String,
    val operatorUid: String?,
    val targetUuid: String?,
    val targetName: String?,
)

private data class RecentIdentity(
    val identity: String,
    val uuid: String,
    val usid: String,
    val at: Long,
)

private data class WindowCounter(
    val times: ArrayDeque<Long> = ArrayDeque(),
    var lastPenaltyAt: Long = 0L,
    var softPenaltyCount: Int = 0,
)

private data class StrikeState(
    var strikes: Int = 0,
    var firstAt: Long = 0L,
    var lastAt: Long = 0L,
)

private val teams = contextScript<BetterTeam>()
private val guestControl = contextScript<AccountGuestControl>()
private val trustLevel = contextScript<TrustLevel>()
private val trafficMonitor = contextScript<TrafficMonitor>()

private val guardEnabled by config.key(true, "是否启用MDT安全风控")
private val ignoreLocalIp by config.key(true, "是否忽略本地/内网IP，方便测试")
private val connectWindowMillis by config.key(60_000L, "连接频率统计窗口(ms)")
private val connectLimit by config.key(8, "单IP连接窗口内允许连接次数")
private val multiIdentityLimit by config.key(4, "单IP短时间允许出现的不同UUID/USID数量")
private val chatWindowMillis by config.key(5_000L, "聊天/指令限速窗口(ms)")
private val chatLimit by config.key(5, "单IP窗口内允许聊天/指令次数")
private val authedChatWindowMillis by config.key(5_000L, "已登录玩家聊天/指令限速窗口(ms)")
private val authedChatLimit by config.key(20, "已登录玩家窗口内允许聊天/指令次数")
private val commandLimitMultiplier by config.key(2, "指令输入限速相对聊天消息的倍率")
private val menuWindowMillis by config.key(5_000L, "菜单打开限速窗口(ms)")
private val menuLimit by config.key(8, "单IP窗口内允许打开菜单次数")
private val authedMenuWindowMillis by config.key(10_000L, "已绑定玩家菜单打开限速窗口(ms)")
private val authedMenuLimit by config.key(40, "已绑定玩家窗口内允许打开菜单次数")
private val helpMenuLimitMultiplier by config.key(3, "已绑定玩家Help/指令菜单翻页额外倍率")
private val repeatPenaltyCooldownMillis by config.key(2_000L, "同类限速连续处罚最小间隔(ms)")
private val strikeWindowMillis by config.key(60 * 60_000L, "异常处罚累计窗口(ms)")
private val ipBanMillis by config.key(24 * 60 * 60_000L, "自动IP封禁时长(ms)")
private val guardScoreThreshold by config.key(15, "进入风控模式异常分阈值")
private val enhancedScoreThreshold by config.key(30, "进入增强风控模式异常分阈值")
private val anomalyDecayMillis by config.key(10 * 60_000L, "异常分衰减间隔(ms)")
private val guardMinMillis by config.key(20 * 60_000L, "自动风控模式最短持续(ms)")
private val guardMaxMillis by config.key(60 * 60_000L, "自动风控模式最长持续(ms)")
private val enhancedMinMillis by config.key(20 * 60_000L, "自动增强风控最短持续(ms)")
private val enhancedMaxMillis by config.key(60 * 60_000L, "自动增强风控最长持续(ms)")
private val trafficCheckIntervalMillis by config.key(15_000L, "上行触发风控检查间隔(ms)")
private val trafficAutoSecurityEnabled by config.key(false, "是否允许上行超预算自动进入安全风控；默认关闭，避免与性能优化系统重复触发")
private val trafficGuardRatio by config.key(1.10, "上行超过预算多少倍进入风控")
private val trafficEnhancedRatio by config.key(1.35, "上行超过预算多少倍进入增强风控")
private val guestTipIntervalMillis by config.key(30_000L, "未登录玩家风控提示间隔(ms)")
private val guardRestrictNewGuests by config.key(true, "普通风控模式是否限制风控期间新进入的未登录玩家")
private val guardForceGuestSpectate by config.key(false, "普通风控模式是否强制所有游客观战；默认关闭，仅限制新进入游客")
private val notifyAdminsOnModeChange by config.key(true, "风控模式变化时是否私聊通知在线管理")

private val MODE_KEY = "security.mode"
private val MODE_UNTIL_KEY = "security.modeUntil"
private val MODE_REASON_KEY = "security.modeReason"
private val IP_BAN_INDEX_KEY = "security.ipBan.index"
private val ACCOUNT_RISK_INDEX_KEY = "account.ipRisk.index"
private val GUEST_FORCE_OB_DATE_KEY = "account.guestForceObDate"

private val ipv4Regex = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")
private val lock = Any()
private var modeState = ModeState(SecurityMode.NORMAL, 0L, "")
private val bannedIps = mutableMapOf<String, IpBanRecord>()
private val accountRiskIpsCache = ConcurrentHashMap<String, Long>()
private val recentByIp = mutableMapOf<String, MutableList<RecentIdentity>>()
private val connectCounters = mutableMapOf<String, WindowCounter>()
private val chatCounters = mutableMapOf<String, WindowCounter>()
private val menuCounters = mutableMapOf<String, WindowCounter>()
private val strikeStates = mutableMapOf<String, StrikeState>()
private val lastGuestTips = ConcurrentHashMap<String, Long>()
private val securitySpectatedGuests = mutableSetOf<String>()
private val guardedGuestUuids = mutableSetOf<String>()
private val pendingGuardGuestUuids = mutableSetOf<String>()
private var anomalyScore = 0
private var lastAnomalyAt = 0L
private var trafficOverSamples = 0

private fun normalizeIp(raw: String?): String =
    raw?.let { ipv4Regex.find(it)?.value ?: it.trim().substringBefore('%') }
        ?.takeIf { it.isNotBlank() }
        ?: "unknown"

private fun isLocalOrPrivateIp(ip: String): Boolean {
    if (ip == "unknown" || ip == "localhost" || ip == "0:0:0:0:0:0:0:1" || ip == "::1") return true
    val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
    if (parts.size != 4) return ip.startsWith("steam:")
    val a = parts[0]
    val b = parts[1]
    return a == 10 ||
            a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
}

private fun shouldIgnoreIp(ip: String): Boolean =
    !guardEnabled || (ignoreLocalIp && isLocalOrPrivateIp(ip))

private fun isGuestForceObTodayRaw(): Boolean =
    with(guestControl) { isGuestForceObToday() }

private fun sanitizeOneLine(text: String, max: Int = 180): String =
    text.replace('\n', ' ').replace('\r', ' ').trim().take(max).ifBlank { "未填写原因" }

private fun formatLeftMillis(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(1)
    val minutes = seconds / 60
    val hours = minutes / 60
    return when {
        hours > 0 -> "${hours}小时${minutes % 60}分"
        minutes > 0 -> "${minutes}分${seconds % 60}秒"
        else -> "${seconds}秒"
    }
}

private fun modeName(mode: SecurityMode): String = when (mode) {
    SecurityMode.NORMAL -> "normal"
    SecurityMode.GUARD -> "guard"
    SecurityMode.ENHANCED -> "enhanced"
}

private fun modeDisplay(mode: SecurityMode): String = when (mode) {
    SecurityMode.NORMAL -> "正常"
    SecurityMode.GUARD -> "风控"
    SecurityMode.ENHANCED -> "增强风控"
}

private fun parseMode(raw: String?): SecurityMode = when (raw?.trim()?.lowercase()) {
    "guard", "风控" -> SecurityMode.GUARD
    "enhanced", "strong", "增强", "增强风控" -> SecurityMode.ENHANCED
    else -> SecurityMode.NORMAL
}

private fun modeRank(mode: SecurityMode): Int = when (mode) {
    SecurityMode.NORMAL -> 0
    SecurityMode.GUARD -> 1
    SecurityMode.ENHANCED -> 2
}

private fun randomDuration(minMillis: Long, maxMillis: Long): Long {
    val min = minMillis.coerceAtLeast(60_000L)
    val max = maxMillis.coerceAtLeast(min)
    return if (max == min) min else Random.nextLong(min, max + 1)
}

private fun ipBanSettingKey(ip: String): String {
    val safe = ip.replace(Regex("""[^0-9A-Za-z_.:-]"""), "_")
    val direct = "security.ipBan.$safe"
    return if (direct.length <= 96) direct else "security.ipBan.${java.lang.Integer.toUnsignedString(ip.hashCode(), 36)}"
}

private fun accountRiskSettingKey(ip: String): String {
    val safe = ip.replace(Regex("""[^0-9A-Za-z_.:-]"""), "_")
    val direct = "account.ipRisk.$safe"
    return if (direct.length <= 96) direct else "account.ipRisk.${java.lang.Integer.toUnsignedString(ip.hashCode(), 36)}"
}

private fun loadAccountRiskIpsFromDb() {
    val now = System.currentTimeMillis()
    val ips = MdtStorage.getSetting(ACCOUNT_RISK_INDEX_KEY)
        .orEmpty()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()
    if (ips.isEmpty()) {
        accountRiskIpsCache.clear()
        return
    }
    val rawMap = MdtStorage.getSettings(ips.map(::accountRiskSettingKey))
    val next = hashMapOf<String, Long>()
    ips.forEach { ip ->
        val until = rawMap[accountRiskSettingKey(ip)]
            ?.split('\t')
            ?.firstOrNull()
            ?.toLongOrNull()
        if (until != null && until > now) {
            next[ip] = until
        }
    }
    accountRiskIpsCache.clear()
    accountRiskIpsCache.putAll(next)
}

private fun isAccountRiskIpActive(ip: String): Boolean {
    val until = accountRiskIpsCache[ip] ?: return false
    if (until > System.currentTimeMillis()) return true
    accountRiskIpsCache.remove(ip, until)
    launch(Dispatchers.IO) { runCatching { MdtStorage.setSetting(accountRiskSettingKey(ip), null) } }
    return false
}

private fun activeAccountRiskIps(): List<Pair<String, Long>> {
    if (Thread.currentThread().name == "HeadlessApplication") {
        val now = System.currentTimeMillis()
        return accountRiskIpsCache.entries
            .filter { it.value > now }
            .map { it.key to it.value }
            .sortedBy { it.second }
    }
    loadAccountRiskIpsFromDb()
    val now = System.currentTimeMillis()
    return accountRiskIpsCache.entries
        .filter { it.value > now }
        .map { it.key to it.value }
        .sortedBy { it.second }
}

private fun encodeBan(record: IpBanRecord): String =
    listOf(
        record.until.toString(),
        sanitizeOneLine(record.reason),
        record.operatorUid?.replace('\n', ' ')?.replace('\r', ' ')?.trim()?.take(128).orEmpty(),
        record.targetUuid?.replace('\n', ' ')?.replace('\r', ' ')?.trim()?.take(128).orEmpty(),
        record.targetName?.let { sanitizeOneLine(it, max = 80) }.orEmpty(),
    ).joinToString("\t")

private fun decodeBan(ip: String, raw: String?): IpBanRecord? {
    val text = raw?.takeIf { it.isNotBlank() } ?: return null
    val parts = text.split('\t')
    val until = parts.getOrNull(0)?.toLongOrNull() ?: return null
    return IpBanRecord(
        ip = ip,
        until = until,
        reason = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "安全风控IP封禁",
        operatorUid = parts.getOrNull(2)?.takeIf { it.isNotBlank() },
        targetUuid = parts.getOrNull(3)?.takeIf { it.isNotBlank() },
        targetName = parts.getOrNull(4)?.takeIf { it.isNotBlank() },
    )
}

private fun loadIpBanIndex(): Set<String> =
    MdtStorage.getSetting(IP_BAN_INDEX_KEY)
        .orEmpty()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

private fun persistModeStateAsync(state: ModeState) {
    launch(Dispatchers.IO) {
        runCatching {
            MdtStorage.setSettings(
                mapOf(
                    MODE_KEY to modeName(state.mode),
                    MODE_UNTIL_KEY to state.until.takeIf { it > 0 }?.toString(),
                    MODE_REASON_KEY to state.reason.takeIf { it.isNotBlank() },
                )
            )
        }.onFailure { logger.warning("[安全风控] 持久化模式失败: ${it.message}") }
    }
}

private fun loadModeState() {
    val settings = MdtStorage.getSettings(listOf(MODE_KEY, MODE_UNTIL_KEY, MODE_REASON_KEY))
    val mode = parseMode(settings[MODE_KEY])
    val until = settings[MODE_UNTIL_KEY]?.toLongOrNull() ?: 0L
    val reason = settings[MODE_REASON_KEY].orEmpty()
    val clearDisabledTrafficMode = !trafficAutoSecurityEnabled && reason.contains("上行")
    val resolved = if (mode == SecurityMode.NORMAL || (until > 0 && until <= System.currentTimeMillis()) || clearDisabledTrafficMode) {
        ModeState(SecurityMode.NORMAL, 0L, "")
    } else {
        ModeState(mode, until, reason)
    }
    modeState = resolved
    if (clearDisabledTrafficMode) {
        saveModeState(resolved)
        logger.info("[安全风控] 已清理旧的上行自动风控状态；当前 trafficAutoSecurityEnabled=false")
    }
}

private fun saveModeState(state: ModeState) {
    if (Thread.currentThread().name == "HeadlessApplication") {
        persistModeStateAsync(state)
    } else {
        MdtStorage.setSettings(
            mapOf(
                MODE_KEY to modeName(state.mode),
                MODE_UNTIL_KEY to state.until.takeIf { it > 0 }?.toString(),
                MODE_REASON_KEY to state.reason.takeIf { it.isNotBlank() },
            )
        )
    }
}

private fun setMode(mode: SecurityMode, durationMillis: Long, reason: String, manual: Boolean = false) {
    val now = System.currentTimeMillis()
    val until = if (mode == SecurityMode.NORMAL) 0L else now + durationMillis.coerceAtLeast(60_000L)
    val sanitized = sanitizeOneLine(reason)
    val old = modeState
    if (!manual && modeRank(mode) < modeRank(old.mode) && (old.until == 0L || old.until > now)) return
    if (!manual && mode == old.mode && until <= old.until) return
    modeState = ModeState(mode, until, if (mode == SecurityMode.NORMAL) "" else sanitized)
    saveModeState(modeState)
    logger.warning("[安全风控] 模式切换 ${modeName(old.mode)} -> ${modeName(mode)}，原因=$sanitized，持续=${if (until > 0) formatLeftMillis(until - now) else "永久/已关闭"}")
    if (mode == SecurityMode.NORMAL) {
        if (manual) {
            anomalyScore = 0
            trafficOverSamples = 0
        }
        releaseSecuritySpectatedGuests("风控模式已解除", includeAllGuests = manual)
    }
    notifySecurityManagers(
        "[yellow][安全风控] 模式切换：[white]${modeDisplay(old.mode)}[yellow] -> [white]${modeDisplay(mode)}[yellow]；原因：[gray]$sanitized" +
                if (until > 0) "；剩余：[white]${formatLeftMillis(until - now)}" else ""
    )
}

fun securityMode(): String = modeName(activeMode())

private fun activeMode(): SecurityMode {
    val now = System.currentTimeMillis()
    val current = modeState
    if (current.mode != SecurityMode.NORMAL && current.until > 0 && current.until <= now) {
        modeState = ModeState(SecurityMode.NORMAL, 0L, "")
        saveModeState(modeState)
        logger.info("[安全风控] 自动退出风控模式")
        releaseSecuritySpectatedGuests("风控模式已自动解除")
        notifySecurityManagers("[green][安全风控] 已自动退出风控模式。")
        return SecurityMode.NORMAL
    }
    return current.mode
}

private fun persistIpBanChangeAsync(ip: String, encoded: String?, activeIpsSnapshot: Set<String>) {
    launch(Dispatchers.IO) {
        runCatching {
            MdtStorage.setSettings(
                mapOf(
                    ipBanSettingKey(ip) to encoded,
                    IP_BAN_INDEX_KEY to activeIpsSnapshot.sorted().joinToString("\n"),
                )
            )
        }.onFailure { logger.warning("[安全风控] 持久化IP封禁状态失败 ip=$ip: ${it.message}") }
    }
}

private fun loadIpBans() {
    val now = System.currentTimeMillis()
    val index = loadIpBanIndex()
    val rawBans = MdtStorage.getSettings(index.map(::ipBanSettingKey))
    val active = mutableMapOf<String, IpBanRecord>()
    val expired = mutableSetOf<String>()
    index.forEach { ip ->
        val record = decodeBan(ip, rawBans[ipBanSettingKey(ip)])
        if (record != null && record.until > now) active[ip] = record else expired += ip
    }
    synchronized(lock) {
        bannedIps.clear()
        bannedIps.putAll(active)
    }
    if (expired.isNotEmpty()) {
        val cleanup = buildMap<String, String?> {
            expired.forEach { put(ipBanSettingKey(it), null) }
            put(IP_BAN_INDEX_KEY, active.keys.sorted().joinToString("\n"))
        }
        MdtStorage.setSettings(cleanup)
    }
}

private fun activeBan(ip: String): IpBanRecord? {
    if (shouldIgnoreIp(ip)) return null
    val now = System.currentTimeMillis()
    var snapshot: Set<String>? = null
    synchronized(lock) {
        val record = bannedIps[ip] ?: return null
        if (record.until > now) return record
        bannedIps.remove(ip)
        snapshot = bannedIps.keys.toSet()
    }
    snapshot?.let { persistIpBanChangeAsync(ip, null, it) }
    return null
}

fun manualBanIp(
    ipRaw: String?,
    minutes: Long?,
    reason: String,
    operator: Player? = null,
    targetUuid: String? = null,
    targetName: String? = null,
): String? {
    val ip = normalizeIp(ipRaw)
    if (shouldIgnoreIp(ip)) return null
    val onlineAtIp = Groups.player.filter { playerIp(it) == ip }
    // IP 封禁会影响共享该出口的所有在线玩家；提交前统一校验，不仅检查显示的单个目标。
    if (operator != null && onlineAtIp.any { target ->
        with(trustLevel) { !canModerateTrustTarget(operator, target) }
    }) return null
    val durationMillis = minutes?.let { Duration.ofMinutes(it.coerceAtLeast(1)).toMillis() } ?: ipBanMillis
    val record = IpBanRecord(
        ip = ip,
        until = System.currentTimeMillis() + durationMillis,
        reason = sanitizeOneLine(reason),
        operatorUid = operator?.let { PlayerData[it].id },
        targetUuid = targetUuid?.takeIf { it.isNotBlank() },
        targetName = targetName?.takeIf { it.isNotBlank() }?.let { sanitizeOneLine(it, max = 80) },
    )
    val snapshot = synchronized(lock) {
        bannedIps[ip] = record
        bannedIps.keys.toSet()
    }
    persistIpBanChangeAsync(ip, encodeBan(record), snapshot)
    logger.warning("[安全风控] 封禁IP $ip，原因=${record.reason}，时长=${formatLeftMillis(durationMillis)}")
    onlineAtIp.forEach { p ->
        p.kick("[red]此IP已被安全风控临时封禁。\n[yellow]原因：${record.reason}\n[gray]剩余：${formatLeftMillis(record.until - System.currentTimeMillis())}", 0)
    }
    return ip
}

private fun banIp(ipRaw: String?, reason: String, operator: Player? = null): Boolean =
    manualBanIp(ipRaw, null, reason, operator) != null

fun playerIpForAdmin(player: Player): String = playerIp(player)

data class NativeIpBanSnapshot(
    val ipOrSubnet: String,
    val isSubnet: Boolean,
    val targetName: String?,
    val targetUuid: String?,
    val reason: String,
)

data class NativeIpStatus(
    val ipBanned: Boolean,
    val matchedSubnets: List<String>,
    val kickedUntilMillis: Long?,
    val dosBlacklisted: Boolean,
    val linkedBannedUuids: List<String>,
)

data class NativeIpUnbanResult(
    val ipUnbanned: Boolean,
    val subnetUnbanned: Boolean,
    val kickCleared: Boolean,
    val dosCleared: Boolean,
    val stillMatchedSubnets: List<String>,
) {
    val anyCleared: Boolean
        get() = ipUnbanned || subnetUnbanned || kickCleared || dosCleared
}

data class IpUnbanResult(
    val target: String,
    val guardUnbanned: Boolean,
    val nativeResult: NativeIpUnbanResult,
) {
    val anyUnbanned: Boolean
        get() = guardUnbanned || nativeResult.anyCleared
}

private data class IpBanDisplayEntry(
    val ip: String,
    val isSubnet: Boolean,
    val isNativeOnly: Boolean,
    val alsoNative: Boolean,
    val reason: String,
    val targetUuid: String?,
    val targetName: String?,
    val operatorUid: String?,
    val until: Long?,
)

private fun unbanIp(ipRaw: String?): Boolean {
    val ip = normalizeIp(ipRaw)
    val (existed, snapshot) = synchronized(lock) {
        val removed = bannedIps.remove(ip) != null
        removed to bannedIps.keys.toSet()
    }
    persistIpBanChangeAsync(ip, null, snapshot)
    return existed
}

private fun activeBans(): List<IpBanRecord> {
    val now = System.currentTimeMillis()
    val expired = mutableListOf<String>()
    val list = synchronized(lock) {
        bannedIps.values.filter {
            if (it.until <= now) {
                expired += it.ip
                false
            } else true
        }.sortedBy { it.until }
    }
    expired.forEach { unbanIp(it) }
    return list
}

fun activeIpBanInfos(): List<IpBanInfo> = activeBans().map { record ->
    IpBanInfo(
        ip = record.ip,
        until = record.until,
        reason = record.reason,
        operatorUid = record.operatorUid,
        targetUuid = ipBanTargetUuid(record),
        targetName = ipBanTargetName(record),
    )
}

suspend fun snapshotNativeIpBans(): List<NativeIpBanSnapshot> = withContext(Dispatchers.game) {
    val admins = netServer?.admins ?: return@withContext emptyList()
    synchronized(admins) {
        val result = linkedMapOf<String, NativeIpBanSnapshot>()
        val linkedByIp = linkedMapOf<String, MutableList<Pair<String, String?>>>()
        for (info in admins.banned) {
            val cleanName = info.plainLastName().ifBlank { info.lastName }.takeIf { it.isNotBlank() }
            if (!info.lastIP.isNullOrBlank()) {
                linkedByIp.getOrPut(info.lastIP) { mutableListOf() }.add(info.id to cleanName)
            }
            for (histIp in info.ips) {
                if (!histIp.isNullOrBlank()) {
                    linkedByIp.getOrPut(histIp) { mutableListOf() }.add(info.id to cleanName)
                }
            }
        }
        for (rawIp in admins.bannedIPs) {
            val ip = normalizeIp(rawIp)
            if (ip == "unknown") continue
            val linked = linkedByIp[ip].orEmpty().distinctBy { it.first }
            result[ip] = NativeIpBanSnapshot(
                ipOrSubnet = ip,
                isSubnet = false,
                targetName = linked.mapNotNull { it.second }.distinct().takeIf { it.isNotEmpty() }?.joinToString(", ")?.take(80),
                targetUuid = linked.map { it.first }.distinct().takeIf { it.isNotEmpty() }?.joinToString(", ")?.take(120),
                reason = "原版 settings.bin 永久IP封禁",
            )
        }
        for ((ipRaw, linked) in linkedByIp) {
            val ip = normalizeIp(ipRaw)
            if (ip == "unknown" || ip in result) continue
            if (admins.isIPBanned(ip)) {
                val distinctLinked = linked.distinctBy { it.first }
                result[ip] = NativeIpBanSnapshot(
                    ipOrSubnet = ip,
                    isSubnet = false,
                    targetName = distinctLinked.mapNotNull { it.second }.distinct().takeIf { it.isNotEmpty() }?.joinToString(", ")?.take(80),
                    targetUuid = distinctLinked.map { it.first }.distinct().takeIf { it.isNotEmpty() }?.joinToString(", ")?.take(120),
                    reason = "原版UUID封禁关联IP（settings.bin）",
                )
            }
        }
        for (subnetRaw in admins.subnetBans) {
            val subnet = subnetRaw.trim()
            if (subnet.isEmpty()) continue
            result["subnet:$subnet"] = NativeIpBanSnapshot(
                ipOrSubnet = subnet,
                isSubnet = true,
                targetName = null,
                targetUuid = null,
                reason = "原版 settings.bin 永久网段封禁",
            )
        }
        result.values.toList()
    }
}

suspend fun queryNativeIpStatus(ipRaw: String): NativeIpStatus {
    val ip = normalizeIp(ipRaw)
    if (ip == "unknown") {
        return NativeIpStatus(false, emptyList(), null, false, emptyList())
    }
    return withContext(Dispatchers.game) {
        val admins = netServer?.admins ?: return@withContext NativeIpStatus(false, emptyList(), null, false, emptyList())
        synchronized(admins) {
            val now = System.currentTimeMillis()
            val linkedUuids = buildList {
                for (info in admins.banned) {
                    if (info.lastIP == ip || info.ips.contains(ip, false)) {
                        add(info.id)
                    }
                }
            }.distinct()
            val subnets = buildList {
                for (prefix in admins.subnetBans) {
                    if (ip == prefix || ip.startsWith(prefix)) add(prefix)
                }
            }.distinct()
            val kickedUntil = if (admins.kickedIPs.containsKey(ip)) {
                (admins.kickedIPs.get(ip) as Long?)?.takeIf { it > now }
            } else null
            NativeIpStatus(
                ipBanned = admins.bannedIPs.contains(ip, false) || admins.isIPBanned(ip) || linkedUuids.isNotEmpty(),
                matchedSubnets = subnets,
                kickedUntilMillis = kickedUntil,
                dosBlacklisted = admins.isDosBlacklisted(ip),
                linkedBannedUuids = linkedUuids,
            )
        }
    }
}

suspend fun unbanNativeIpIfBanned(ipRaw: String): NativeIpUnbanResult {
    val target = normalizeIp(ipRaw)
    if (target.isBlank() || target == "unknown") {
        return NativeIpUnbanResult(false, false, false, false, emptyList())
    }
    return withContext(Dispatchers.game) {
        val admins = netServer?.admins
            ?: return@withContext NativeIpUnbanResult(false, false, false, false, emptyList())
        synchronized(admins) {
            val now = System.currentTimeMillis()
            val matchedLastIpInfoIds = buildList {
                for (info in admins.banned) {
                    if (info.lastIP == target && !info.ips.contains(target, false)) {
                        add(info.id)
                    }
                }
            }
            val hasDirectIpBan = admins.bannedIPs.contains(target, false) ||
                admins.isIPBanned(target) ||
                admins.banned.any { info -> info.lastIP == target || info.ips.contains(target, false) }
            var ipUnbanned = false
            if (hasDirectIpBan) {
                if (admins.unbanPlayerIP(target)) ipUnbanned = true
                for (uuid in matchedLastIpInfoIds) {
                    if (admins.unbanPlayerID(uuid)) ipUnbanned = true
                }
            }

            var subnetUnbanned = false
            if (admins.subnetBans.contains(target, false)) {
                admins.removeSubnetBan(target)
                subnetUnbanned = true
            }

            val prevKick = if (admins.kickedIPs.containsKey(target)) admins.kickedIPs.remove(target) else null
            val kickCleared = prevKick != null && prevKick > now

            val dosCleared = if (admins.isDosBlacklisted(target)) {
                admins.unBlacklistDos(target)
                true
            } else {
                false
            }

            if (ipUnbanned || subnetUnbanned) {
                admins.forceSave()
            }

            val stillSubnets = buildList {
                for (prefix in admins.subnetBans) {
                    if (target.startsWith(prefix)) add(prefix)
                }
            }.distinct()

            NativeIpUnbanResult(
                ipUnbanned = ipUnbanned,
                subnetUnbanned = subnetUnbanned,
                kickCleared = kickCleared,
                dosCleared = dosCleared,
                stillMatchedSubnets = stillSubnets,
            )
        }
    }
}

private suspend fun unbanIpEverywhere(ipRaw: String): IpUnbanResult {
    val target = normalizeIp(ipRaw)
    val guardUnbanned = unbanIp(target)
    val nativeResult = unbanNativeIpIfBanned(target)
    if (nativeResult.anyCleared) {
        logger.info(
            "[安全风控] 已解除原版IP限制 target=$target ipBan=${nativeResult.ipUnbanned} " +
                "subnetBan=${nativeResult.subnetUnbanned} kickCleared=${nativeResult.kickCleared} dosCleared=${nativeResult.dosCleared}"
        )
    }
    return IpUnbanResult(target = target, guardUnbanned = guardUnbanned, nativeResult = nativeResult)
}

private fun formatUnbanLayerSummary(result: IpUnbanResult): String {
    val layers = buildList {
        if (result.guardUnbanned) add("安全风控台账")
        if (result.nativeResult.ipUnbanned) add("原版IP封禁")
        if (result.nativeResult.subnetUnbanned) add("原版网段封禁")
        if (result.nativeResult.kickCleared) add("原版踢出冷却")
        if (result.nativeResult.dosCleared) add("原版DOS黑名单")
    }
    return layers.joinToString(" + ").ifEmpty { "无" }
}

private fun formatStillMatchedSubnetsNote(subnets: List<String>): String =
    if (subnets.isEmpty()) ""
    else "\n[yellow]注意：该IP仍命中原版网段封禁(${subnets.joinToString(", ")})，如需解除整个网段请执行 [cyan]/unbanip ${subnets.first()}[]"

private fun formatUnbanIpReply(ip: String, result: IpUnbanResult) = when {
    result.anyUnbanned -> "[green]已解除IP封禁：[white]{ip} [gray]（来源：{layers}）{note}".with(
        "ip" to ip,
        "layers" to formatUnbanLayerSummary(result),
        "note" to formatStillMatchedSubnetsNote(result.nativeResult.stillMatchedSubnets),
    )
    result.nativeResult.stillMatchedSubnets.isNotEmpty() ->
        "[yellow]未找到针对 [white]{ip} [yellow]的独立IP封禁，但命中原版网段封禁：[white]{subnets} [gray]（如需解除整个网段请执行 [cyan]/unbanip {firstSubnet}[gray]）".with(
            "ip" to ip,
            "subnets" to result.nativeResult.stillMatchedSubnets.joinToString(", "),
            "firstSubnet" to result.nativeResult.stillMatchedSubnets.first(),
        )
    else -> "[yellow]未找到该IP封禁：[white]{ip}".with("ip" to ip)
}

suspend fun unbanIpForAdmin(ip: String): Boolean = unbanIpEverywhere(ip).anyUnbanned

private fun canOperatorManageIpBans(operator: Player): Boolean = with(trustLevel) {
    // 3++协管、4-常务管理与4级/admin均拥有全部解/ban权限（含原版 settings.bin 中的IP/网段封禁）。
    isPluginAdminOrHigher(operator)
}

private fun canUnbanIpRecord(operator: Player, record: IpBanRecord): Boolean =
    canOperatorManageIpBans(operator)

private suspend fun unbanIpDetailedForOperator(ip: String, operator: Player): IpUnbanResult? {
    if (!canOperatorManageIpBans(operator)) return null
    val target = normalizeIp(ip)
    // 先清理可能过期的风控记录，避免影响返回结果准确性
    activeBan(target)
    return unbanIpEverywhere(target)
}

suspend fun unbanIpForOperator(ip: String, operator: Player): Boolean =
    unbanIpDetailedForOperator(ip, operator)?.anyUnbanned == true

private fun ipBanTargetUuid(record: IpBanRecord): String? =
    record.targetUuid
        ?: Groups.player.find { playerIp(it) == record.ip }?.uuid()
        ?: synchronized(lock) { recentByIp[record.ip]?.lastOrNull()?.uuid }

private fun ipBanTargetName(record: IpBanRecord): String? {
    record.targetName?.let { return it }
    Groups.player.find { playerIp(it) == record.ip }?.plainName()?.let { return it }
    ipBanTargetUuid(record)?.let { uuid ->
        PlayerData.history.getIfPresent(uuid)?.name?.let { return it }
    }
    return null
}

private suspend fun openPageJumpModal(
    player: Player,
    currentPage: Int,
    totalPages: Int,
    onJump: (Int) -> Unit,
) {
    MenuV4.openModal(player, title = "跳转到指定页", timeout = 60.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("sec_jump_submit") { res ->
                val target = res.string("page")?.trim()?.toIntOrNull()
                if (target == null || target !in 1..totalPages) {
                    MenuV4Toast.info(player, "[yellow]请输入 1 ~ $totalPages 之间的页码", 2.5f)
                    return@action
                }
                selfModal.close()
                onJump(target)
            }
            val cancelAct = action("sec_jump_cancel") { selfModal.close() }
            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                margin = 14f,
            ) {
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "请输入目标页码（1 ~ $totalPages）"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                field(
                    id = "page",
                    text = currentPage.toString(),
                    hint = "页码",
                    maxLength = 6,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "跳转"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "flatBordert",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
}

private suspend fun openManualBanIpModal(player: Player, onBanned: suspend () -> Unit = {}) {
    val defaultMinutes = (ipBanMillis / 60_000L).coerceAtLeast(1L)
    MenuV4.openModal(player, title = "手动封禁 IP", timeout = 120.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("sec_ban_submit") { res ->
                val ipInput = res.string("ip")?.trim().orEmpty()
                if (ipInput.isBlank()) {
                    MenuV4Toast.info(player, "[yellow]请输入目标 IP 地址", 2.5f)
                    return@action
                }
                val minRaw = res.string("minutes")?.trim().orEmpty()
                val minutes = if (minRaw.isEmpty()) null else minRaw.toLongOrNull()?.takeIf { it > 0L }
                if (minRaw.isNotEmpty() && minutes == null) {
                    MenuV4Toast.info(player, "[yellow]封禁分钟数必须为正整数（或留空使用默认时长）", 3f)
                    return@action
                }
                val reason = res.string("reason")?.trim().orEmpty().ifBlank { "管理员手动封禁IP" }
                val bannedIp = manualBanIp(ipInput, minutes, reason, player)
                if (bannedIp == null) {
                    MenuV4Toast.info(player, "[red]无法封禁该IP：该地址可能不可封禁，或仍有你无权处理的在线玩家。", 3f)
                    return@action
                }
                player.sendMessage("[green]已封禁IP：[white]$bannedIp [gray]原因：$reason")
                MenuV4Toast.info(player, "已封禁 IP：$bannedIp", 2.5f)
                selfModal.close()
                onBanned()
            }
            val cancelAct = action("sec_ban_cancel") { selfModal.close() }

            responsiveModal(desktopWidth = 560f, compactWidth = 424f, margin = 14f) {
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "目标 IPv4 地址"),
                    align = "left",
                    cell = { growX(); padBottom(3f) },
                )
                row()
                field(
                    id = "ip",
                    text = "",
                    hint = "例如 1.2.3.4",
                    maxLength = 64,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(8f) },
                )
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "封禁分钟数（留空默认 ${defaultMinutes} 分钟）"),
                    align = "left",
                    cell = { growX(); padBottom(3f) },
                )
                row()
                field(
                    id = "minutes",
                    text = defaultMinutes.toString(),
                    hint = "正整数分钟数",
                    maxLength = 8,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(8f) },
                )
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "封禁原因"),
                    align = "left",
                    cell = { growX(); padBottom(3f) },
                )
                row()
                field(
                    id = "reason",
                    text = "管理员手动封禁IP",
                    hint = "输入封禁原因",
                    maxLength = 120,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认封禁"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.DANGER,
                        style = "flatBordert",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
}

private suspend fun loadIpBanDisplayEntries(): List<IpBanDisplayEntry> {
    val guardRecords = activeBans()
    val nativeSnapshots = snapshotNativeIpBans()
    val nativeExactMap = nativeSnapshots.filter { !it.isSubnet }.associateBy { it.ipOrSubnet }
    val guardIpSet = guardRecords.map { it.ip }.toSet()

    val guardEntries = guardRecords.map { record ->
        val nativeMatch = nativeExactMap[record.ip]
        IpBanDisplayEntry(
            ip = record.ip,
            isSubnet = false,
            isNativeOnly = false,
            alsoNative = nativeMatch != null,
            reason = record.reason,
            targetUuid = ipBanTargetUuid(record) ?: nativeMatch?.targetUuid,
            targetName = ipBanTargetName(record) ?: nativeMatch?.targetName,
            operatorUid = record.operatorUid,
            until = record.until,
        )
    }
    val nativeOnlyEntries = nativeSnapshots
        .filter { it.isSubnet || it.ipOrSubnet !in guardIpSet }
        .map { snap ->
            IpBanDisplayEntry(
                ip = snap.ipOrSubnet,
                isSubnet = snap.isSubnet,
                isNativeOnly = true,
                alsoNative = true,
                reason = snap.reason,
                targetUuid = snap.targetUuid,
                targetName = snap.targetName,
                operatorUid = null,
                until = null,
            )
        }
    return guardEntries + nativeOnlyEntries
}

private suspend fun openIpBanDetailMenu(
    player: Player,
    entry: IpBanDisplayEntry,
    onChanged: suspend () -> Unit = {},
) {
    val uuid = MenuV4Theme.stripColorMarkup(entry.targetUuid ?: "未知")
    val name = MenuV4Theme.stripColorMarkup(entry.targetName ?: if (entry.isSubnet) "原版网段封禁" else "未知")
    val operatorUid = MenuV4Theme.stripColorMarkup(
        entry.operatorUid ?: if (entry.isNativeOnly) "原版内核 / 控制台" else "未知/系统"
    )
    val leftText = when {
        entry.until != null && entry.alsoNative -> "${formatLeftMillis(entry.until - System.currentTimeMillis())}（同时命中原版 settings.bin）"
        entry.until != null -> formatLeftMillis(entry.until - System.currentTimeMillis())
        entry.isSubnet -> "永久（原版网段 settings.bin）"
        else -> "永久（原版IP settings.bin）"
    }
    val canUnban = canOperatorManageIpBans(player)
    val unbanCmd = "/unbanip ${entry.ip}"
    val titleText = if (entry.isSubnet) "原版网段封禁详情" else "IP封禁详情"

    MenuV4.openModal(player, title = titleText, timeout = 90.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val copyIpAct = action("sec_ban_detail_copy_ip") {
                MenuV4Toast.copy(player, entry.ip)
                MenuV4Toast.info(player, "已复制 IP：${entry.ip}", 2f)
            }
            val copyCmdAct = action("sec_ban_detail_copy_cmd") {
                MenuV4Toast.copy(player, unbanCmd)
                MenuV4Toast.info(player, "已复制指令：$unbanCmd", 2f)
            }
            val unbanAct = action("sec_ban_detail_unban") {
                val targetDesc = if (entry.isSubnet) "网段 [white]${entry.ip}[]" else "IP [white]${entry.ip}[]（玩家：$name）"
                val ok = MenuV4.confirm(
                    player = player,
                    title = "确认解除 IP 封禁",
                    message = "确定解除 $targetDesc 的封禁吗？",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认解除"),
                    confirmIcon = "ok",
                )
                if (!ok) return@action
                val result = unbanIpDetailedForOperator(entry.ip, player)
                if (result != null && result.anyUnbanned) {
                    val summary = formatUnbanLayerSummary(result)
                    val subnetNote = formatStillMatchedSubnetsNote(result.nativeResult.stillMatchedSubnets)
                    player.sendMessage("[green]已解除IP封禁：[white]${entry.ip} [gray]（来源：$summary）$subnetNote")
                    MenuV4Toast.info(player, "已解除封禁：${entry.ip}", 2.5f)
                } else if (result == null) {
                    player.sendMessage("[red]你无权解除该IP封禁：[white]${entry.ip}")
                    MenuV4Toast.info(player, "[red]你无权解除该IP封禁", 2.5f)
                } else {
                    val subnetNote = formatStillMatchedSubnetsNote(result.nativeResult.stillMatchedSubnets)
                    player.sendMessage("[yellow]该IP封禁已不存在：[white]${entry.ip}$subnetNote")
                    MenuV4Toast.info(player, "[yellow]该封禁已不存在", 2.5f)
                }
                selfModal.close()
                onChanged()
            }

            responsiveModal(desktopWidth = 560f, compactWidth = 424f, margin = 14f) {
                table(background = MenuV4Theme.SURFACE_INSET, margin = 12f, cell = { growX(); padBottom(8f) }) {
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, if (entry.isSubnet) "网段前缀" else "IP 地址"), align = "left", cell = { padRight(10f); padBottom(4f) })
                    monoLabel(MenuV4Theme.stripColorMarkup(entry.ip), color = MenuV4Theme.TEXT_PRIMARY, align = "left", cell = { growX(); padBottom(4f) })
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "玩家名"), align = "left", cell = { padRight(10f); padBottom(4f) })
                    label(name, align = "left", wrap = true, color = MenuV4Theme.TEXT_PRIMARY, cell = { growX(); padBottom(4f) })
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "UUID"), align = "left", cell = { padRight(10f); padBottom(4f) })
                    monoLabel(uuid, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "操作人UID"), align = "left", cell = { padRight(10f); padBottom(4f) })
                    monoLabel(operatorUid, color = MenuV4Theme.TEXT_SECONDARY, align = "left", cell = { growX(); padBottom(4f) })
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "剩余时长"), align = "left", cell = { padRight(10f); padBottom(4f) })
                    monoLabel(leftText, color = MenuV4Theme.WARNING, align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "封禁原因"), align = "left", cell = { padRight(10f); padBottom(4f) })
                    label(entry.reason, align = "left", wrap = true, color = MenuV4Theme.TEXT_PRIMARY, cell = { growX(); padBottom(4f) })
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "解除指令"), align = "left", cell = { padRight(10f) })
                    monoLabel(unbanCmd, color = MenuV4Theme.TEXT_MUTED, align = "left", wrap = true, cell = { growX() })
                }
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    if (canUnban) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "解除此IP封禁"),
                            icon = "trash",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = unbanAct,
                        )
                    } else {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "复制解封指令"),
                            icon = "copy",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = copyCmdAct,
                        )
                    }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, if (entry.isSubnet) "复制网段" else "复制 IP"),
                        icon = "copy",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = copyIpAct,
                    )
                }
            }
        }
    }
}

private suspend fun openIpBanListMenu(player: Player) {
    val pageSize = 8
    val initialBans = loadIpBanDisplayEntries()
    MenuV4.open(player, title = "已封禁IP列表", fillScreen = true, timeout = 120.seconds) {
        var page by state(1)
        var bans by state(initialBans)
        val selfMenu = this@open

        suspend fun reloadBans() {
            bans = loadIpBanDisplayEntries()
            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_banlist_body")
        }

        ui {
            val hasBreadcrumb = MenuNav.peek(player) != null
            table(align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); pad(8f) }) {
                if (hasBreadcrumb) {
                    breadcrumbBar("已封禁IP列表", cell = { growX(); padBottom(4f) })
                    row()
                }
                region("sec_banlist_body", align = "top", cell = { grow() }) {
                    val totalPages = ((bans.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                    val curPage = page.coerceIn(1, totalPages)
                    page = curPage
                    val slice = bans.drop((curPage - 1) * pageSize).take(pageSize)

                    val refreshAct = action("sec_banlist_refresh") { reloadBans() }
                    val addBanAct = action("sec_banlist_add") {
                        openManualBanIpModal(player) { reloadBans() }
                    }
                    val itemActions = slice.mapIndexed { idx, entry ->
                        action("sec_banlist_item_${curPage}_$idx") {
                            openIpBanDetailMenu(player, entry) { reloadBans() }
                        }
                    }
                    val prevAct = action("sec_banlist_prev") {
                        if (page > 1) {
                            page -= 1
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_banlist_body")
                        }
                    }
                    val nextAct = action("sec_banlist_next") {
                        if (page < totalPages) {
                            page += 1
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_banlist_body")
                        }
                    }
                    val jumpAct = action("sec_banlist_jump") {
                        openPageJumpModal(player, curPage, totalPages) { targetPage ->
                            page = targetPage
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_banlist_body")
                        }
                    }

                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                        table(align = "left", cell = { growX() }) {
                            label(
                                MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, "IP 封禁台账"),
                                align = "left",
                                cell = { growX() },
                            )
                            row()
                            monoLabel(
                                text = "生效记录: ${bans.size}  ·  当前页: $curPage / $totalPages",
                                color = MenuV4Theme.TEXT_SECONDARY,
                                align = "left",
                                cell = { growX(); padTop(2f) },
                            )
                        }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "手动封禁"),
                            icon = "add",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = addBanAct,
                            cell = { height(36f); padLeft(8f) },
                        )
                        iconTextButton(
                            text = "刷新",
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = refreshAct,
                            cell = { height(36f); padLeft(6f) },
                        )
                    }
                    row()
                    if (bans.isEmpty()) {
                        emptyState(
                            message = "当前没有安全风控或原版 IP 封禁记录。",
                            icon = "infoCircle",
                            actionText = "刷新列表",
                            onAction = refreshAct,
                        )
                    } else {
                        pane(style = "smallPane", align = "top", cell = { grow() }) {
                            responsiveListColumn(
                                desktopWidth = 780f,
                                mediumWidth = null,
                                compactWidth = 420f,
                                desktopBp = 820,
                            ) {
                                slice.forEachIndexed { idx, entry ->
                                    if (idx > 0) row()
                                    val uuid = entry.targetUuid ?: "未知"
                                    val name = entry.targetName ?: if (entry.isSubnet) "原版网段前缀" else "未知"
                                    val trailingText = when {
                                        entry.isNativeOnly && entry.isSubnet -> MenuV4Theme.tint(MenuV4Theme.DANGER, "原版网段(永久)")
                                        entry.isNativeOnly -> MenuV4Theme.tint(MenuV4Theme.DANGER, "原版IP(永久)")
                                        entry.alsoNative -> MenuV4Theme.tint(
                                            MenuV4Theme.WARNING,
                                            "剩余 ${formatLeftMillis((entry.until ?: 0L) - System.currentTimeMillis())} · 含原版"
                                        )
                                        else -> MenuV4Theme.tint(
                                            MenuV4Theme.WARNING,
                                            "剩余 ${formatLeftMillis((entry.until ?: 0L) - System.currentTimeMillis())}"
                                        )
                                    }
                                    actionRow(
                                        title = "${entry.ip}  ·  $name",
                                        subtitle = "UUID: $uuid  ·  原因: ${entry.reason}",
                                        icon = "lock",
                                        iconColor = MenuV4Theme.DANGER,
                                        trailing = trailingText,
                                        minHeight = MenuV4Theme.ROW_HEIGHT,
                                        action = itemActions[idx],
                                        cell = { growX(); padBottom(4f) },
                                    )
                                }
                            }
                        }
                        row()
                        pagerBar(
                            page = curPage,
                            totalPages = totalPages,
                            onPrev = prevAct,
                            onNext = nextAct,
                            onJump = jumpAct,
                            extraText = "共 ${bans.size} 条",
                        )
                    }
                }
            }
        }
    }
}

private suspend fun ipBanListText(): String {
    val bans = loadIpBanDisplayEntries()
    if (bans.isEmpty()) return "[green]当前没有安全风控或原版IP封禁。"
    return bans.joinToString("\n", prefix = "[cyan]安全风控与原版IP封禁：\n") { entry ->
        val uuid = entry.targetUuid ?: "未知"
        val name = entry.targetName ?: if (entry.isSubnet) "网段前缀" else "未知"
        val remainText = when {
            entry.until == null && entry.isSubnet -> "原版网段(永久)"
            entry.until == null -> "原版IP(永久)"
            entry.alsoNative -> "剩余 ${formatLeftMillis(entry.until - System.currentTimeMillis())}（含原版）"
            else -> "剩余 ${formatLeftMillis(entry.until - System.currentTimeMillis())}"
        }
        "[white]${entry.ip} [gray]$remainText，玩家：$name，UUID：$uuid，原因：${entry.reason}"
    }
}

private fun playerIp(player: Player): String = normalizeIp(player.con?.address)

private fun isGuest(player: Player): Boolean = !PlayerData[player].authed

private fun isAuthedNativeAdmin(player: Player): Boolean = player.admin && PlayerData[player].authed

private fun isSecurityRestrictedGuest(player: Player): Boolean {
    if (!isGuest(player)) return false
    return when (activeMode()) {
        SecurityMode.NORMAL -> false
        SecurityMode.ENHANCED -> true
        SecurityMode.GUARD -> guardForceGuestSpectate || synchronized(lock) {
            player.uuid() in guardedGuestUuids || player.uuid() in pendingGuardGuestUuids
        }
    }
}

private fun isHelpLikeMenu(title: String): Boolean {
    val text = title.trim().lowercase()
    return text == "mdt帮助" ||
            "help" in text ||
            "帮助" in text ||
            "指令" in text ||
            text.startsWith("完整指令列表") ||
            text.startsWith("指令列表")
}

private fun shouldForceGuestSpectate(mode: SecurityMode = activeMode()): Boolean =
    mode == SecurityMode.ENHANCED || (mode == SecurityMode.GUARD && guardForceGuestSpectate)

private fun forceGuestToSpectate(player: Player) {
    if (!isGuest(player)) return
    if (player.team() != teams.spectateTeam) {
        teams.changeTeam(player, teams.spectateTeam)
        synchronized(lock) { securitySpectatedGuests += player.uuid() }
    }
    tipGuest(player)
}

private fun restrictNewGuardGuest(player: Player) {
    if (!isGuest(player)) return
    synchronized(lock) {
        guardedGuestUuids += player.uuid()
        pendingGuardGuestUuids.remove(player.uuid())
    }
    if (player.team() != teams.spectateTeam) {
        teams.changeTeam(player, teams.spectateTeam)
        synchronized(lock) { securitySpectatedGuests += player.uuid() }
    }
    tipGuest(player, force = true)
}

private fun releaseSecuritySpectatedGuests(reason: String, includeAllGuests: Boolean = false) {
    if (isGuestForceObTodayRaw()) return
    val ids = synchronized(lock) {
        val copy = securitySpectatedGuests.toSet()
        securitySpectatedGuests.clear()
        guardedGuestUuids.clear()
        pendingGuardGuestUuids.clear()
        copy
    }
    if (ids.isEmpty() && !includeAllGuests) return
    Groups.player.forEach { player ->
        if (!includeAllGuests && player.uuid() !in ids) return@forEach
        if (!isGuest(player)) return@forEach
        if (player.team() == teams.spectateTeam) {
            teams.changeTeam(player)
            player.sendMessage("[green]$reason，已解除安全风控造成的临时观战。")
        }
    }
}

private fun releaseSecuritySpectatedPlayerIfAuthed(player: Player, reason: String) {
    if (!PlayerData[player].authed) return
    val removed = synchronized(lock) {
        val uuid = player.uuid()
        val changed = securitySpectatedGuests.remove(uuid) || guardedGuestUuids.remove(uuid) || pendingGuardGuestUuids.remove(uuid)
        changed
    }
    if (removed && player.team() == teams.spectateTeam) {
        teams.changeTeam(player)
        player.sendMessage("[green]$reason，已解除安全风控造成的临时观战。")
    }
}

private fun tipGuest(player: Player, force: Boolean = false) {
    val now = System.currentTimeMillis()
    val key = player.uuid()
    if (!force && (lastGuestTips[key] ?: 0L) + guestTipIntervalMillis > now) return
    lastGuestTips[key] = now
    val state = modeState
    player.sendMessage(
        "[yellow]服务器当前处于${modeDisplay(activeMode())}模式，未登录玩家的聊天/部分操作已被限制。" +
                "请使用 [gold]/login[] 登录已有账号。" +
                state.reason.takeIf { it.isNotBlank() }?.let { "[gray]原因：$it" }.orEmpty()
    )
}

private fun pruneDeque(times: ArrayDeque<Long>, now: Long, windowMillis: Long) {
    while (times.isNotEmpty() && now - times.first() > windowMillis) times.removeFirst()
}

private fun registerStrike(ip: String, reason: String, player: Player? = null, addScore: Boolean = true): PenaltyAction {
    if (shouldIgnoreIp(ip)) return PenaltyAction.NONE
    val now = System.currentTimeMillis()
    val strike = synchronized(lock) {
        val s = strikeStates.getOrPut(ip) { StrikeState(firstAt = now) }
        if (now - s.firstAt > strikeWindowMillis) {
            s.strikes = 0
            s.firstAt = now
        }
        s.strikes += 1
        s.lastAt = now
        s.strikes
    }
    if (addScore) addAnomaly(2, "IP $ip $reason")
    return when (strike) {
        1 -> {
            player?.sendMessage("[yellow]操作过快/行为异常，已记录一次安全提示；继续触发将被踢出。")
            logger.warning("[安全风控] IP $ip 第1次异常：$reason")
            PenaltyAction.WARN
        }
        2 -> {
            logger.warning("[安全风控] IP $ip 第2次异常，踢出触发者：$reason")
            player?.kick("[yellow]操作过快/行为异常，已被安全风控踢出。\n[gray]原因：$reason", 0)
            PenaltyAction.KICK
        }
        else -> {
            banIp(ip, "多次触发安全风控：$reason", player)
            PenaltyAction.BAN
        }
    }
}

/**
 * 聊天/指令限速器（仅用于 OnChat 输入路径）：
 * 超限只做“警告→踢出→IP封禁”的本地降级（registerStrike addScore=false），
 * 不再增加风控异常分——聊天过快不再推动服务器进入自动风控模式。
 */
private fun hitLimiter(
    ip: String,
    counters: MutableMap<String, WindowCounter>,
    windowMillis: Long,
    limit: Int,
    reason: String,
    player: Player? = null,
    counterKey: String = ip,
): PenaltyAction {
    if (shouldIgnoreIp(ip)) return PenaltyAction.NONE
    val now = System.currentTimeMillis()
    var exceeded = false
    var cooling = false
    synchronized(lock) {
        val counter = counters.getOrPut(counterKey) { WindowCounter() }
        pruneDeque(counter.times, now, windowMillis)
        counter.times.addLast(now)
        if (counter.times.size > limit.coerceAtLeast(1)) {
            if (now - counter.lastPenaltyAt < repeatPenaltyCooldownMillis) {
                cooling = true
            } else {
                counter.lastPenaltyAt = now
                exceeded = true
            }
        }
    }
    return when {
        exceeded -> registerStrike(ip, reason, player, addScore = false)
        cooling -> PenaltyAction.WARN
        else -> PenaltyAction.NONE
    }
}

// 菜单打开过快只用于保护主线程：提示后最多踢出，不计入异常分，也不触发账号/IP封禁。
private fun hitMenuLimiter(
    ip: String,
    counters: MutableMap<String, WindowCounter>,
    windowMillis: Long,
    limit: Int,
    reason: String,
    player: Player,
    counterKey: String = ip,
): PenaltyAction {
    if (shouldIgnoreIp(ip)) return PenaltyAction.NONE
    val now = System.currentTimeMillis()
    var action = PenaltyAction.NONE
    var penaltyCount = 0
    synchronized(lock) {
        val counter = counters.getOrPut(counterKey) { WindowCounter() }
        pruneDeque(counter.times, now, windowMillis)
        if (counter.lastPenaltyAt > 0L && now - counter.lastPenaltyAt > (windowMillis * 2).coerceAtLeast(repeatPenaltyCooldownMillis)) {
            counter.softPenaltyCount = 0
        }
        if (counter.times.isEmpty() && now - counter.lastPenaltyAt > windowMillis) {
            counter.lastPenaltyAt = 0L
            counter.softPenaltyCount = 0
        }
        counter.times.addLast(now)
        if (counter.times.size > limit.coerceAtLeast(1)) {
            if (now - counter.lastPenaltyAt < repeatPenaltyCooldownMillis) {
                action = PenaltyAction.WARN
            } else {
                counter.lastPenaltyAt = now
                counter.softPenaltyCount += 1
                penaltyCount = counter.softPenaltyCount
                action = if (penaltyCount <= 1) PenaltyAction.WARN else PenaltyAction.KICK
            }
        }
    }
    return when (action) {
        PenaltyAction.WARN -> {
            if (penaltyCount == 1) {
                logger.warning("[安全风控] IP $ip 菜单打开过快：$reason（仅提示，不计入异常分）")
            }
            PenaltyAction.WARN
        }
        PenaltyAction.KICK -> {
            logger.warning("[安全风控] IP $ip 菜单打开过快，踢出触发者：$reason（不封禁、不计入异常分）")
            player.kick("[yellow]菜单打开过快，已被安全风控踢出。\n[gray]原因：$reason", 0)
            PenaltyAction.KICK
        }
        else -> PenaltyAction.NONE
    }
}

private fun addAnomaly(points: Int, reason: String) {
    if (!guardEnabled) return
    val now = System.currentTimeMillis()
    if (now - lastAnomalyAt > anomalyDecayMillis) {
        anomalyScore = (anomalyScore - 1).coerceAtLeast(0)
    }
    lastAnomalyAt = now
    anomalyScore += points.coerceAtLeast(0)
    when {
        anomalyScore >= enhancedScoreThreshold -> setMode(
            SecurityMode.ENHANCED,
            randomDuration(enhancedMinMillis, enhancedMaxMillis),
            "异常分过高：$reason",
        )
        anomalyScore >= guardScoreThreshold -> setMode(
            SecurityMode.GUARD,
            randomDuration(guardMinMillis, guardMaxMillis),
            "异常分升高：$reason",
        )
    }
}

private fun commandNameOf(text: String): String? {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("/")) return null
    return trimmed.removePrefix("/")
        .substringBefore(" ")
        .substringBefore("\t")
        .lowercase()
}

private val allowedGuestCommands = setOf(
    "login", "登录", "register", "注册", "account", "账号",
    "help", "helps", "规则", "wiki", "status", "security", "风控", "安全风控",
)

private fun shouldDropGuestInput(text: String): Boolean {
    val cmd = commandNameOf(text) ?: return true
    return cmd !in allowedGuestCommands
}

private fun recordConnect(ip: String, uuid: String, usid: String): Boolean {
    if (shouldIgnoreIp(ip)) return false
    val now = System.currentTimeMillis()
    var abnormal = false
    synchronized(lock) {
        val list = recentByIp.getOrPut(ip) { mutableListOf() }
        list.removeIf { now - it.at > connectWindowMillis }
        list += RecentIdentity("$uuid|$usid", uuid, usid, now)
        val identities = list.map { it.identity }.distinct().size
        if (identities > multiIdentityLimit.coerceAtLeast(1) ||
            (list.size > connectLimit.coerceAtLeast(1) && identities > 1)
        ) abnormal = true
    }
    return abnormal
}

private fun canAutoLogin(uuid: String, usid: String): Boolean =
    MdtStorage.autoLoginByDevice(uuid, usid)?.account?.status == "normal"

private fun checkTrafficPressure() {
    if (!guardEnabled) return
    if (!trafficAutoSecurityEnabled) return
    val budget = with(trafficMonitor) { trafficBudgetMbps() }
    if (budget <= 0.0) return
    val avg = with(trafficMonitor) { averageTrafficMbps() }
    if (avg <= 0.01) return

    when {
        avg >= budget * trafficEnhancedRatio -> {
            trafficOverSamples++
            if (trafficOverSamples >= 2) {
                addAnomaly(3, "上行持续超预算：${"%.2f".format(avg)}/${"%.2f".format(budget)}Mbps")
                setMode(
                    SecurityMode.ENHANCED,
                    randomDuration(enhancedMinMillis, enhancedMaxMillis),
                    "上行持续超预算：${"%.2f".format(avg)} Mbps",
                )
            }
        }
        avg >= budget * trafficGuardRatio -> {
            trafficOverSamples++
            if (trafficOverSamples >= 3) {
                addAnomaly(1, "上行接近/超过预算：${"%.2f".format(avg)}/${"%.2f".format(budget)}Mbps")
                setMode(
                    SecurityMode.GUARD,
                    randomDuration(guardMinMillis, guardMaxMillis),
                    "上行接近/超过预算：${"%.2f".format(avg)} Mbps",
                )
            }
        }
        avg <= with(trafficMonitor) { trafficRecoverMbps() } -> trafficOverSamples = 0
    }
}

/**
 * 安全风控能力：控制台/4级/admin/3++协管均可完全管理（用户明确：菜单完全开放、不做隐藏/分层）。
 */
private fun canManageSecurity(operator: Player?): Boolean {
    if (operator == null) return true
    return with(trustLevel) { isPluginAdminOrHigher(operator) }
}

private fun notifySecurityManagers(message: String) {
    if (!notifyAdminsOnModeChange) return
    Groups.player.forEach { player ->
        if (canManageSecurity(player)) player.sendMessage(message)
    }
}

private fun resetTemporarySecurityState(resetMode: Boolean, reason: String) {
    synchronized(lock) {
        recentByIp.clear()
        connectCounters.clear()
        chatCounters.clear()
        menuCounters.clear()
        strikeStates.clear()
        lastGuestTips.clear()
        anomalyScore = 0
        trafficOverSamples = 0
    }
    if (resetMode) {
        setMode(SecurityMode.NORMAL, 0L, reason, manual = true)
    }
}

private fun securityStatusText(): String {
    val mode = activeMode()
    val now = System.currentTimeMillis()
    val bans = activeBans()
    val riskIps = activeAccountRiskIps()
    val trafficAvg = with(trafficMonitor) { averageTrafficMbps() }
    val trafficBudget = with(trafficMonitor) { trafficBudgetMbps() }
    val modeLeft = if (mode == SecurityMode.NORMAL || modeState.until <= 0) "-" else formatLeftMillis(modeState.until - now)
    return """
        |[cyan]MDT安全风控:
        |[white]启用: [yellow]$guardEnabled[] / 忽略本地IP: [yellow]$ignoreLocalIp
        |[white]当前模式: [yellow]${modeDisplay(mode)}[] / 剩余: [yellow]$modeLeft
        |[white]原因: [gray]${modeState.reason.ifBlank { "无" }}
        |[white]异常分: [yellow]$anomalyScore[] / 普通阈值: [yellow]$guardScoreThreshold[] / 增强阈值: [yellow]$enhancedScoreThreshold
        |[white]IP封禁数: [yellow]${bans.size}[] / 风险IP数: [yellow]${riskIps.size}[] / 风控观战游客: [yellow]${synchronized(lock) { securitySpectatedGuests.size }}
        |[white]上行自动风控: [yellow]$trafficAutoSecurityEnabled[] / 普通风控限制新游客: [yellow]$guardRestrictNewGuests
        |[white]普通风控强制所有游客观战: [yellow]$guardForceGuestSpectate
        |[white]今日游客观战投票: [yellow]${isGuestForceObTodayRaw()}[] / 游客一键锁定: ${if (MdtStorage.guestLockdownEnabled) "[red]已开启" else "[green]已关闭"}
        |[white]游客聊天限速: [yellow]${chatLimit}/${chatWindowMillis / 1000}s[]，指令x$commandLimitMultiplier / 已登录聊天限速: [yellow]${authedChatLimit}/${authedChatWindowMillis / 1000}s[]，指令x$commandLimitMultiplier
        |[white]游客菜单限速: [yellow]${menuLimit}/${menuWindowMillis / 1000}s
        |[white]已绑定菜单限速: [yellow]${authedMenuLimit}/${authedMenuWindowMillis / 1000}s[] / Help额外倍率: [yellow]x$helpMenuLimitMultiplier
        |[white]连接限制: [yellow]${connectLimit}/${connectWindowMillis / 1000}s[]，不同身份上限 [yellow]$multiIdentityLimit
        |[white]自动持续时间: [yellow]${guardMinMillis / 60_000}-${guardMaxMillis / 60_000}分钟[] / 增强 [yellow]${enhancedMinMillis / 60_000}-${enhancedMaxMillis / 60_000}分钟
        |[white]估算上行: [yellow]${"%.2f".format(trafficAvg)} Mbps[] / 预算 [yellow]${"%.2f".format(trafficBudget)} Mbps
    """.trimMargin()
}

private fun spectatorDiagnosticsText(): String {
    val guestOb = isGuestForceObTodayRaw()
    val players = Groups.player
        .filter { it.team() == teams.spectateTeam }
        .take(20)
    if (players.isEmpty()) {
        return "[green]当前没有玩家处于观察者队伍。"
    }
    val lines = players.map { p ->
        val uuid = p.uuid()
        val sources = mutableListOf<String>()
        synchronized(lock) {
            if (uuid in securitySpectatedGuests || uuid in guardedGuestUuids || uuid in pendingGuardGuestUuids) {
                sources += "安全风控"
            }
        }
        if (isGuest(p) && MdtStorage.guestLockdownEnabled) sources += "游客一键锁定"
        if (isGuest(p) && guestOb) sources += "今日游客观战"
        if (!PlayerData[p].authed && isAccountRiskIpActive(playerIp(p))) sources += "风险IP"
        if (sources.isEmpty()) {
            sources += if (PlayerData[p].authed) "可能为主动观战/强制观战/管理换队" else "可能为主动观战/投票强制观战/其他脚本"
        }
        "[white]${p.name}[gray](${PlayerData[p].id.take(18)})[]：${sources.joinToString("、")}"
    }
    return """
        |[cyan]观察者来源速查：
        |${lines.joinToString("\n")}
        |[gray]说明：这里只能准确识别安全风控、今日游客观战、风险IP；投票/管理强制观战请用玩家信息面板或 /forceOB，主动观战请让玩家 /ob 退出。
    """.trimMargin()
}

private fun defaultManualModeMinutes(mode: SecurityMode): Long = when (mode) {
    SecurityMode.NORMAL -> 0L
    SecurityMode.GUARD -> Duration.ofMillis(guardMinMillis).toMinutes().coerceAtLeast(1)
    SecurityMode.ENHANCED -> Duration.ofMillis(enhancedMinMillis).toMinutes().coerceAtLeast(1)
}

private val ipAccessGuard = contextScript<IpAccessGuard>()
private val guestLockdown = contextScript<GuestLockdown>()

private suspend fun openCustomModeModal(player: Player, onApplied: () -> Unit = {}) {
    val initialEnhanced = activeMode() == SecurityMode.ENHANCED
    MenuV4.openModal(player, title = "自定义风控模式", timeout = 90.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("sec_custom_mode_submit") { res ->
                val minutes = res.string("minutes")?.trim()?.toLongOrNull()?.takeIf { it in 1L..10080L }
                if (minutes == null) {
                    MenuV4Toast.info(player, "[yellow]请输入有效分钟数（1 ~ 10080）", 3f)
                    return@action
                }
                val isEnhanced = res.bool("mode_enhanced", false)
                val target = if (isEnhanced) SecurityMode.ENHANCED else SecurityMode.GUARD
                val reason = res.string("reason")?.trim().orEmpty()
                    .ifBlank { "管理菜单手动开启${modeDisplay(target)}" }
                setMode(target, Duration.ofMinutes(minutes).toMillis(), reason, manual = true)
                MenuV4Toast.info(player, "已进入${modeDisplay(target)}（${minutes} 分钟）", 2.5f)
                selfModal.close()
                onApplied()
            }
            val cancelAct = action("sec_custom_mode_cancel") { selfModal.close() }

            responsiveModal(desktopWidth = 560f, compactWidth = 424f, margin = 14f) {
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "选择目标风控级别"),
                    align = "left",
                    cell = { growX(); padBottom(4f) },
                )
                row()
                table(cell = { growX(); padBottom(8f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                    toggleButton(
                        id = "mode_guard",
                        text = "普通风控 (GUARD)",
                        checked = !initialEnhanced,
                        group = "sec_mode_grp",
                    )
                    toggleButton(
                        id = "mode_enhanced",
                        text = "增强风控 (ENHANCED)",
                        checked = initialEnhanced,
                        group = "sec_mode_grp",
                    )
                }
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "持续分钟数（1 ~ 10080）"),
                    align = "left",
                    cell = { growX(); padBottom(3f) },
                )
                row()
                field(
                    id = "minutes",
                    text = "30",
                    hint = "持续分钟数",
                    maxLength = 6,
                    style = "defaultField",
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(8f) },
                )
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "变更原因"),
                    align = "left",
                    cell = { growX(); padBottom(3f) },
                )
                row()
                field(
                    id = "reason",
                    text = "管理菜单手动设置",
                    hint = "输入风控原因",
                    maxLength = 80,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "应用设置"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "flatBordert",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
}

private suspend fun openRiskIpModal(player: Player) {
    val pageSize = 8
    val initialCount = activeAccountRiskIps().size
    val useFullScreen = initialCount > 7
    MenuV4.open(
        player = player,
        title = "账号IP防熊风险列表",
        fillScreen = useFullScreen,
        timeout = 90.seconds,
        layer = if (useFullScreen) MenuV4Layer.MAIN else MenuV4Layer.MODAL,
    ) {
        if (!useFullScreen) rootAlign = "center"
        var page by state(1)
        val selfMenu = this@open
        ui {
            val hasBreadcrumb = useFullScreen && MenuNav.peek(player) != null
            if (!useFullScreen) {
                val risks = activeAccountRiskIps()
                val sendChatAct = action("sec_risk_send_chat") {
                    val current = activeAccountRiskIps()
                    player.sendMessage(
                        if (current.isEmpty()) "[green]当前没有账号IP防熊风险IP。"
                        else current.take(20).joinToString("\n", prefix = "[cyan]账号IP防熊风险IP：\n") {
                            "[white]${it.first} [gray]剩余 ${formatLeftMillis(it.second - System.currentTimeMillis())}"
                        } + "\n[gray]解除请用 /ipguard unrisk <ip>；释放残留请用 /ipguard release <ip>。"
                    )
                    MenuV4Toast.info(player, "已发送风险 IP 列表到聊天框", 2.5f)
                }
                val copyActions = risks.mapIndexed { idx, pair ->
                    action("sec_risk_copy_small_$idx") {
                        MenuV4Toast.copy(player, pair.first)
                        MenuV4Toast.info(player, "已复制 IP：${pair.first}", 2f)
                    }
                }
                responsiveModal(desktopWidth = 560f, compactWidth = 424f, margin = 14f) {
                    if (risks.isEmpty()) {
                        emptyState(
                            message = "当前没有账号 IP 防熊风险 IP。",
                            icon = "infoCircle",
                        )
                    } else {
                        label(
                            MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "点击条目可复制 IP · 解除请用 /ipguard unrisk <ip>"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(6f) },
                        )
                        row()
                        risks.forEachIndexed { idx, (ip, until) ->
                            if (idx > 0) row()
                            val left = formatLeftMillis(until - System.currentTimeMillis())
                            actionRow(
                                title = ip,
                                subtitle = "点击复制 IP · /ipguard unrisk $ip",
                                icon = "warning",
                                iconColor = MenuV4Theme.WARNING,
                                trailing = MenuV4Theme.tint(MenuV4Theme.WARNING, "剩余 $left"),
                                minHeight = MenuV4Theme.ROW_HEIGHT_COMPACT,
                                action = copyActions[idx],
                                cell = { growX(); padBottom(4f) },
                            )
                        }
                        row()
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "发送到聊天框"),
                            icon = "chat",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = sendChatAct,
                            cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION); padTop(4f) },
                        )
                    }
                }
            } else {
                table(align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); pad(8f) }) {
                    if (hasBreadcrumb) {
                        breadcrumbBar("风险IP列表", cell = { growX(); padBottom(4f) })
                        row()
                    }
                    region("sec_risk_body", align = "top", cell = { grow() }) {
                        val risks = activeAccountRiskIps()
                        val totalPages = ((risks.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                        val curPage = page.coerceIn(1, totalPages)
                        page = curPage
                        val slice = risks.drop((curPage - 1) * pageSize).take(pageSize)

                        val refreshAct = action("sec_risk_refresh") {
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_risk_body")
                        }
                        val copyActions = slice.mapIndexed { idx, pair ->
                            action("sec_risk_copy_${curPage}_$idx") {
                                MenuV4Toast.copy(player, pair.first)
                                MenuV4Toast.info(player, "已复制 IP：${pair.first}", 2f)
                            }
                        }
                        val prevAct = action("sec_risk_prev") {
                            if (page > 1) {
                                page -= 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("sec_risk_body")
                            }
                        }
                        val nextAct = action("sec_risk_next") {
                            if (page < totalPages) {
                                page += 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("sec_risk_body")
                            }
                        }

                        if (risks.isEmpty()) {
                            emptyState(
                                message = "当前没有账号 IP 防熊风险 IP。",
                                icon = "infoCircle",
                                actionText = "刷新列表",
                                onAction = refreshAct,
                            )
                        } else {
                            pane(style = "smallPane", align = "top", cell = { grow() }) {
                                responsiveListColumn(
                                    desktopWidth = 780f,
                                    mediumWidth = null,
                                    compactWidth = 420f,
                                    desktopBp = 820,
                                ) {
                                    slice.forEachIndexed { idx, (ip, until) ->
                                        if (idx > 0) row()
                                        val left = formatLeftMillis(until - System.currentTimeMillis())
                                        actionRow(
                                            title = ip,
                                            subtitle = "点击复制 IP · 解除: /ipguard unrisk $ip",
                                            icon = "warning",
                                            iconColor = MenuV4Theme.WARNING,
                                            trailing = MenuV4Theme.tint(MenuV4Theme.WARNING, "剩余 $left"),
                                            minHeight = MenuV4Theme.ROW_HEIGHT,
                                            action = copyActions[idx],
                                            cell = { growX(); padBottom(4f) },
                                        )
                                    }
                                }
                            }
                            row()
                            pagerBar(
                                page = curPage,
                                totalPages = totalPages,
                                onPrev = prevAct,
                                onNext = nextAct,
                                extraText = "共 ${risks.size} 个",
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class SpectatorDiagEntry(
    val name: String,
    val uid: String,
    val sources: String,
)

private fun collectSpectatorDiagEntries(): List<SpectatorDiagEntry> {
    val guestOb = isGuestForceObTodayRaw()
    return Groups.player
        .filter { it.team() == teams.spectateTeam }
        .map { p ->
            val uuid = p.uuid()
            val sources = mutableListOf<String>()
            synchronized(lock) {
                if (uuid in securitySpectatedGuests || uuid in guardedGuestUuids || uuid in pendingGuardGuestUuids) {
                    sources += "安全风控"
                }
            }
            if (isGuest(p) && MdtStorage.guestLockdownEnabled) sources += "游客一键锁定"
            if (isGuest(p) && guestOb) sources += "今日游客观战"
            if (!PlayerData[p].authed && isAccountRiskIpActive(playerIp(p))) sources += "风险IP"
            if (sources.isEmpty()) {
                sources += if (PlayerData[p].authed) "可能为主动观战/强制观战/管理换队" else "可能为主动观战/投票强制观战/其他脚本"
            }
            SpectatorDiagEntry(
                name = MenuV4Theme.stripColorMarkup(p.plainName().ifBlank { p.name }),
                uid = PlayerData[p].id.take(18),
                sources = sources.joinToString("、"),
            )
        }
}

private suspend fun openSpectatorDiagnosticsModal(player: Player) {
    val pageSize = 8
    val initialCount = collectSpectatorDiagEntries().size
    val useFullScreen = initialCount > 7
    MenuV4.open(
        player = player,
        title = "观察者来源速查",
        fillScreen = useFullScreen,
        timeout = 90.seconds,
        layer = if (useFullScreen) MenuV4Layer.MAIN else MenuV4Layer.MODAL,
    ) {
        if (!useFullScreen) rootAlign = "center"
        var page by state(1)
        val selfMenu = this@open
        ui {
            val hasBreadcrumb = useFullScreen && MenuNav.peek(player) != null
            if (!useFullScreen) {
                val entries = collectSpectatorDiagEntries()
                val sendChatAct = action("sec_spec_send_chat") {
                    player.sendMessage(spectatorDiagnosticsText())
                    MenuV4Toast.info(player, "已发送观战来源速查到聊天框", 2.5f)
                }
                responsiveModal(desktopWidth = 560f, compactWidth = 424f, margin = 14f) {
                    if (entries.isEmpty()) {
                        emptyState(
                            message = "当前没有玩家处于观察者队伍。",
                            icon = "infoCircle",
                        )
                    } else {
                        label(
                            MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "共 ${entries.size} 名观察者 · 仅展示安全风控/今日OB/风险IP等来源"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(6f) },
                        )
                        row()
                        entries.forEachIndexed { idx, entry ->
                            if (idx > 0) row()
                            table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padBottom(4f) }) {
                                monoLabel(
                                    text = "${entry.name} (${entry.uid})",
                                    color = MenuV4Theme.TEXT_PRIMARY,
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                                row()
                                label(
                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "来源：${entry.sources}"),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX(); padTop(2f) },
                                )
                            }
                        }
                        row()
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.INFO, "发送到聊天框"),
                            icon = "chat",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = sendChatAct,
                            cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION); padTop(4f) },
                        )
                    }
                }
            } else {
                table(align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); pad(8f) }) {
                    if (hasBreadcrumb) {
                        breadcrumbBar("观察者来源速查", cell = { growX(); padBottom(4f) })
                        row()
                    }
                    region("sec_spec_body", align = "top", cell = { grow() }) {
                        val entries = collectSpectatorDiagEntries()
                        val totalPages = ((entries.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                        val curPage = page.coerceIn(1, totalPages)
                        page = curPage
                        val slice = entries.drop((curPage - 1) * pageSize).take(pageSize)

                        val refreshAct = action("sec_spec_refresh") {
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_spec_body")
                        }
                        val copyActions = slice.mapIndexed { idx, entry ->
                            action("sec_spec_copy_${curPage}_$idx") {
                                MenuV4Toast.copy(player, entry.uid)
                                MenuV4Toast.info(player, "已复制 UID：${entry.uid}", 2f)
                            }
                        }
                        val prevAct = action("sec_spec_prev") {
                            if (page > 1) {
                                page -= 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("sec_spec_body")
                            }
                        }
                        val nextAct = action("sec_spec_next") {
                            if (page < totalPages) {
                                page += 1
                                if (!selfMenu.isClosed) selfMenu.updateRegion("sec_spec_body")
                            }
                        }

                        if (entries.isEmpty()) {
                            emptyState(
                                message = "当前没有玩家处于观察者队伍。",
                                icon = "infoCircle",
                                actionText = "刷新列表",
                                onAction = refreshAct,
                            )
                        } else {
                            pane(style = "smallPane", align = "top", cell = { grow() }) {
                                responsiveListColumn(
                                    desktopWidth = 780f,
                                    mediumWidth = null,
                                    compactWidth = 420f,
                                    desktopBp = 820,
                                ) {
                                    slice.forEachIndexed { idx, entry ->
                                        if (idx > 0) row()
                                        actionRow(
                                            title = "${entry.name} (${entry.uid})",
                                            subtitle = "来源：${entry.sources}",
                                            icon = "players",
                                            iconColor = MenuV4Theme.INFO,
                                            trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "复制UID"),
                                            minHeight = MenuV4Theme.ROW_HEIGHT,
                                            action = copyActions[idx],
                                            cell = { growX(); padBottom(4f) },
                                        )
                                    }
                                }
                            }
                            row()
                            pagerBar(
                                page = curPage,
                                totalPages = totalPages,
                                onPrev = prevAct,
                                onNext = nextAct,
                                extraText = "共 ${entries.size} 人",
                            )
                        }
                    }
                }
            }
        }
    }
}

private suspend fun openSecurityMenu(player: Player) {
    MenuV4.open(player, title = "MDT安全风控", fillScreen = true, timeout = 180.seconds) {
        val selfMenu = this@open
        ui {
            val hasBreadcrumb = MenuNav.peek(player) != null
            table(align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); pad(8f) }) {
                if (hasBreadcrumb) {
                    breadcrumbBar("安全风控", cell = { growX(); padBottom(4f) })
                    row()
                }
                region("sec_main_body", align = "top", cell = { grow() }) {
                    val mode = activeMode()
                    val now = System.currentTimeMillis()
                    val bans = activeBans()
                    val riskIps = activeAccountRiskIps()
                    val spectatedCount = synchronized(lock) { securitySpectatedGuests.size }
                    val guestLocked = with(guestLockdown) { isGuestLockdownEnabled() }
                    val guestObToday = isGuestForceObTodayRaw()
                    val ipAccessEnabled = with(ipAccessGuard) { isIpAccessGuardEnabled() }
                    val ipAccessMode = with(ipAccessGuard) { currentIpAccessGuardMode() }
                    val trafficAvg = with(trafficMonitor) { averageTrafficMbps() }
                    val trafficBudget = with(trafficMonitor) { trafficBudgetMbps() }
                    val modeLeft = if (mode == SecurityMode.NORMAL || modeState.until <= 0L) "常驻" else formatLeftMillis(modeState.until - now)
                    val modeColor = when (mode) {
                        SecurityMode.NORMAL -> MenuV4Theme.SUCCESS
                        SecurityMode.GUARD -> MenuV4Theme.WARNING
                        SecurityMode.ENHANCED -> MenuV4Theme.DANGER
                    }

                    val refreshAct = action("sec_refresh") {
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val sendStatusAct = action("sec_send_status") {
                        player.sendMessage(securityStatusText())
                        MenuV4Toast.info(player, "已发送文字状态到聊天框", 2.5f)
                    }
                    val toggleGuestLockAct = action("sec_toggle_guest_lock") {
                        val currentLocked = with(guestLockdown) { isGuestLockdownEnabled() }
                        val next = with(guestLockdown) { setGuestLockdownEnabled(!currentLocked, player.plainName()) }
                        player.sendMessage(
                            if (next) "[red]已开启游客一键全封闭锁定：未登录游客现仅允许 /login 登录。"
                            else "[green]已关闭游客一键全封闭锁定。"
                        )
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val toggleGuestObAct = action("sec_toggle_guest_ob") {
                        if (isGuestForceObTodayRaw()) {
                            with(guestControl) { disableGuestForceObToday() }
                            with(guestControl) { releaseOnlineGuestsFromOb() }
                            releaseSecuritySpectatedGuests("今日游客观战已关闭，同时刷新安全风控观战限制", includeAllGuests = true)
                            player.sendMessage("[green]已关闭今日游客观战。")
                        } else {
                            with(guestControl) { enableGuestForceObToday() }
                            with(guestControl) { forceOnlineGuestsToOb() }
                            player.sendMessage("[green]已开启今日游客观战。")
                        }
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val toggleIpAccessAct = action("sec_toggle_ip_access") {
                        val current = with(ipAccessGuard) { isIpAccessGuardEnabled() }
                        val currentMode = with(ipAccessGuard) { currentIpAccessGuardMode() }
                        val next = with(ipAccessGuard) { setIpAccessGuardEnabled(!current, player.name) }
                        player.sendMessage(
                            if (next) "[green]已开启 IP 准入风控（当前策略：$currentMode）。"
                            else "[yellow]已关闭 IP 准入风控。"
                        )
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val guard20Act = action("sec_mode_guard_20") {
                        setMode(SecurityMode.GUARD, Duration.ofMinutes(20).toMillis(), "管理菜单手动开启普通风控", manual = true)
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val guard60Act = action("sec_mode_guard_60") {
                        setMode(SecurityMode.GUARD, Duration.ofMinutes(60).toMillis(), "管理菜单手动开启普通风控", manual = true)
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val enhanced20Act = action("sec_mode_enhanced_20") {
                        setMode(SecurityMode.ENHANCED, Duration.ofMinutes(20).toMillis(), "管理菜单手动开启增强风控", manual = true)
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val customModeAct = action("sec_mode_custom") {
                        openCustomModeModal(player) {
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                        }
                    }
                    val normalModeAct = action("sec_mode_normal") {
                        setMode(SecurityMode.NORMAL, 0L, "管理菜单解除风控", manual = true)
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val openBanListAct = action("sec_open_ban_list") {
                        MenuNav.push(player, "安全风控") { openSecurityMenu(player) }
                        selfMenu.close()
                        openIpBanListMenu(player)
                    }
                    val manualBanAct = action("sec_manual_ban_ip") {
                        openManualBanIpModal(player) {
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                        }
                    }
                    val viewRiskIpsAct = action("sec_view_risk_ips") {
                        openRiskIpModal(player)
                    }
                    val viewSpectatorsAct = action("sec_view_spectators") {
                        openSpectatorDiagnosticsModal(player)
                    }
                    val releaseSpectatorsAct = action("sec_release_spectators") {
                        releaseSecuritySpectatedGuests("管理员手动释放安全风控观战限制", includeAllGuests = true)
                        MenuV4Toast.info(player, "已尝试释放安全风控观战限制", 2.5f)
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }
                    val resetStateAct = action("sec_reset_state") {
                        val confirmed = MenuV4.confirm(
                            player = player,
                            title = "确认重置临时状态",
                            message = "将清空所有临时连接/聊天/菜单计数、异常分与打击记录，并恢复正常模式。确认继续？",
                            confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认重置"),
                            confirmIcon = "trash",
                        )
                        if (!confirmed) return@action
                        resetTemporarySecurityState(resetMode = true, reason = "管理菜单重置")
                        MenuV4Toast.info(player, "已重置安全风控临时状态", 2.5f)
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sec_main_body")
                    }

                    pane(style = "smallPane", align = "top", cell = { grow() }) {
                        responsiveListColumn(
                            desktopWidth = 780f,
                            mediumWidth = null,
                            compactWidth = 420f,
                            desktopBp = 820,
                        ) { colWidth ->
                            val isWide = colWidth >= 600f
                            table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX(); padBottom(8f) }) {
                                table(cell = { growX() }) {
                                    label(
                                        MenuV4Theme.tint(modeColor, "运行模式：${modeDisplay(mode)}"),
                                        align = "left",
                                        cell = { growX() },
                                    )
                                    monoLabel(
                                        text = "剩余: $modeLeft",
                                        color = if (mode == SecurityMode.NORMAL) MenuV4Theme.TEXT_MUTED else MenuV4Theme.WARNING,
                                        align = "right",
                                    )
                                }
                                if (modeState.reason.isNotBlank()) {
                                    row()
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "原因：${modeState.reason}"),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padTop(2f) },
                                    )
                                }
                                row()
                                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 5f)
                                row()
                                val line1Left = "风控引擎: ${if (guardEnabled) "ON" else "OFF"}  忽略内网: ${if (ignoreLocalIp) "ON" else "OFF"}"
                                val line1Right = "异常分: $anomalyScore (普通 $guardScoreThreshold / 增强 $enhancedScoreThreshold)"
                                val line2Left = "IP封禁: ${bans.size}  风险IP: ${riskIps.size}  风控OB: $spectatedCount"
                                val line2Right = "上行: ${"%.2f".format(trafficAvg)} / ${"%.2f".format(trafficBudget)} Mbps"
                                val line3Left = "游客锁定: ${if (guestLocked) "ON" else "OFF"}  今日游客OB: ${if (guestObToday) "ON" else "OFF"}"
                                val line3Right = "IP准入: ${if (ipAccessEnabled) "ON ($ipAccessMode)" else "OFF"}"
                                if (isWide) {
                                    table(cell = { growX() }) {
                                        defaults { align("left"); growX() }
                                        monoLabel(line1Left, color = MenuV4Theme.TEXT_SECONDARY, align = "left")
                                        monoLabel(line1Right, color = MenuV4Theme.TEXT_SECONDARY, align = "right")
                                        row()
                                        monoLabel(line2Left, color = MenuV4Theme.TEXT_PRIMARY, align = "left", cell = { padTop(3f) })
                                        monoLabel(line2Right, color = MenuV4Theme.TEXT_SECONDARY, align = "right", cell = { padTop(3f) })
                                        row()
                                        monoLabel(line3Left, color = MenuV4Theme.TEXT_SECONDARY, align = "left", cell = { padTop(3f) })
                                        monoLabel(line3Right, color = MenuV4Theme.TEXT_SECONDARY, align = "right", cell = { padTop(3f) })
                                    }
                                } else {
                                    monoLabel(line1Left, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX() })
                                    row()
                                    monoLabel(line1Right, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                    row()
                                    monoLabel(line2Left, color = MenuV4Theme.TEXT_PRIMARY, align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                    row()
                                    monoLabel(line2Right, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                    row()
                                    monoLabel(line3Left, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                    row()
                                    monoLabel(line3Right, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX(); padTop(2f) })
                                }
                            }
                            row()

                            accentGroupHeading(
                                text = "快速开关与状态",
                                accentColor = MenuV4Theme.ACCENT,
                                padTop = 4f,
                                padBottom = 4f,
                            )
                            row()
                            actionRow(
                                title = "游客一键全封闭锁定",
                                subtitle = "开启后未登录游客仅允许 /login，普通风控仅限新游客",
                                icon = "lock",
                                iconColor = if (guestLocked) MenuV4Theme.DANGER else MenuV4Theme.SUCCESS,
                                trailing = if (guestLocked) MenuV4Theme.tint(MenuV4Theme.DANGER, "[已开启]") else MenuV4Theme.tint(MenuV4Theme.SUCCESS, "[已关闭]"),
                                action = toggleGuestLockAct,
                            )
                            row()
                            actionRow(
                                title = "今日游客观战",
                                subtitle = "强制今日未登录游客进入观战队伍",
                                icon = "players",
                                iconColor = if (guestObToday) MenuV4Theme.WARNING else MenuV4Theme.TEXT_SECONDARY,
                                trailing = if (guestObToday) MenuV4Theme.tint(MenuV4Theme.WARNING, "[已开启]") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "[已关闭]"),
                                action = toggleGuestObAct,
                            )
                            row()
                            actionRow(
                                title = "IP 准入风控",
                                subtitle = "在握手阶段拦截机房 / VPN / Tor 出口 IP",
                                icon = "settings",
                                iconColor = if (ipAccessEnabled) MenuV4Theme.SUCCESS else MenuV4Theme.DANGER,
                                trailing = if (ipAccessEnabled) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "[开启 · $ipAccessMode]") else MenuV4Theme.tint(MenuV4Theme.DANGER, "[已关闭]"),
                                action = toggleIpAccessAct,
                            )
                            row()
                            actionRow(
                                title = "刷新当前状态",
                                subtitle = "原地更新各项计数、剩余时长与开关状态",
                                icon = "refresh",
                                iconColor = MenuV4Theme.INFO,
                                trailing = MenuV4Theme.tint(MenuV4Theme.INFO, "原地刷新"),
                                action = refreshAct,
                            )
                            row()
                            actionRow(
                                title = "发送文字状态到聊天框",
                                subtitle = "输出完整限速参数、阈值与估算上行信息",
                                icon = "chat",
                                iconColor = MenuV4Theme.TEXT_SECONDARY,
                                trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "/security status"),
                                action = sendStatusAct,
                            )
                            row()

                            accentGroupHeading(
                                text = "风控模式控制",
                                accentColor = MenuV4Theme.WARNING,
                                padTop = 8f,
                                padBottom = 4f,
                            )
                            row()
                            actionRow(
                                title = "进入普通风控 (20 分钟)",
                                subtitle = "限制新进游客发言与建队，拦截异常连接",
                                icon = "warning",
                                iconColor = MenuV4Theme.WARNING,
                                trailing = if (mode == SecurityMode.GUARD) MenuV4Theme.tint(MenuV4Theme.WARNING, "[当前模式]") else MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "GUARD · 20m"),
                                action = guard20Act,
                            )
                            row()
                            actionRow(
                                title = "进入普通风控 (60 分钟)",
                                subtitle = "长时普通风控，适用于持续刷屏/小号骚扰",
                                icon = "warning",
                                iconColor = MenuV4Theme.WARNING,
                                trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "GUARD · 60m"),
                                action = guard60Act,
                            )
                            row()
                            actionRow(
                                title = "进入增强风控 (20 分钟)",
                                subtitle = "仅允许已登录且可自动登录玩家进入并开启全游客观战",
                                icon = "warning",
                                iconColor = MenuV4Theme.DANGER,
                                trailing = if (mode == SecurityMode.ENHANCED) MenuV4Theme.tint(MenuV4Theme.DANGER, "[当前模式]") else MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "ENHANCED · 20m"),
                                action = enhanced20Act,
                            )
                            row()
                            actionRow(
                                title = "自定义风控模式与时长",
                                subtitle = "手动指定普通/增强模式、持续分钟数与原因",
                                icon = "edit",
                                iconColor = MenuV4Theme.INFO,
                                trailing = MenuV4Theme.tint(MenuV4Theme.INFO, "输入参数"),
                                action = customModeAct,
                            )
                            row()
                            actionRow(
                                title = "解除风控（恢复正常）",
                                subtitle = "退出 GUARD / ENHANCED 并释放安全风控观战游客",
                                icon = "ok",
                                iconColor = MenuV4Theme.SUCCESS,
                                disabled = (mode == SecurityMode.NORMAL),
                                trailing = if (mode == SecurityMode.NORMAL) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "[已正常]") else MenuV4Theme.tint(MenuV4Theme.SUCCESS, "恢复 NORMAL"),
                                action = normalModeAct,
                            )
                            row()

                            accentGroupHeading(
                                text = "封禁与排查工具",
                                accentColor = MenuV4Theme.INFO,
                                padTop = 8f,
                                padBottom = 4f,
                            )
                            row()
                            actionRow(
                                title = "查看已封禁 IP 列表",
                                subtitle = "分页浏览当前生效的 IP 封禁详情并支持解除封禁",
                                icon = "list",
                                iconColor = MenuV4Theme.DANGER,
                                trailing = MenuV4Theme.tint(if (bans.isNotEmpty()) MenuV4Theme.DANGER else MenuV4Theme.TEXT_MUTED, "${bans.size} 条记录"),
                                action = openBanListAct,
                            )
                            row()
                            actionRow(
                                title = "手动封禁 IP",
                                subtitle = "输入 IPv4、封禁分钟数与原因立即执行封禁",
                                icon = "cancel",
                                iconColor = MenuV4Theme.DANGER,
                                trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "输入IP"),
                                action = manualBanAct,
                            )
                            row()
                            actionRow(
                                title = "查看风险 IP",
                                subtitle = "查看账号 IP 防熊触发的风控风险 IP 与剩余时间",
                                icon = "infoCircle",
                                iconColor = MenuV4Theme.WARNING,
                                trailing = MenuV4Theme.tint(if (riskIps.isNotEmpty()) MenuV4Theme.WARNING else MenuV4Theme.TEXT_MUTED, "${riskIps.size} 个风险IP"),
                                action = viewRiskIpsAct,
                            )
                            row()
                            actionRow(
                                title = "查看观战来源速查",
                                subtitle = "排查当前观察者队伍玩家的风控/观战来源",
                                icon = "players",
                                iconColor = MenuV4Theme.INFO,
                                trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "在线排查"),
                                action = viewSpectatorsAct,
                            )
                            row()
                            actionRow(
                                title = "释放安全风控观战游客",
                                subtitle = "立即解除因安全风控进入观战的在线游客（不影响今日OB）",
                                icon = "play",
                                iconColor = MenuV4Theme.SUCCESS,
                                trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前 $spectatedCount 人"),
                                action = releaseSpectatorsAct,
                            )
                            row()
                            actionRow(
                                title = "重置临时计数 / 异常分",
                                subtitle = "清空限速计数器、异常分与打击记录并恢复正常模式",
                                icon = "trash",
                                iconColor = MenuV4Theme.DANGER,
                                trailing = MenuV4Theme.tint(MenuV4Theme.DANGER, "需二次确认"),
                                action = resetStateAct,
                                cell = { growX(); padBottom(0f) },
                            )
                        }
                    }
                }
            }
        }
    }
}

listenTo<ConnectAsyncEvent>(Event.Priority.Intercept) {
    val ip = normalizeIp(con.address)
    if (shouldIgnoreIp(ip)) return@listenTo

    activeBan(ip)?.let { ban ->
        reject("此IP已被安全风控临时封禁。原因：${ban.reason}，剩余：${formatLeftMillis(ban.until - System.currentTimeMillis())}")
        return@listenTo
    }

    val abnormalConnect = recordConnect(ip, packet.uuid, packet.usid)
    if (abnormalConnect) {
        val action = registerStrike(ip, "短时间多连接/多身份进入")
        if (action == PenaltyAction.BAN) {
            reject("此IP短时间连接/身份异常，已被安全风控临时封禁。")
            return@listenTo
        }
        if (action == PenaltyAction.KICK) {
            reject("此IP短时间连接/身份异常，请稍后再试。")
            return@listenTo
        }
    }

    val currentMode = activeMode()
    if (currentMode == SecurityMode.ENHANCED) {
        val autoLoginOk = withContext(Dispatchers.IO) { canAutoLogin(packet.uuid, packet.usid) }
        if (!autoLoginOk) {
            val action = registerStrike(ip, "增强风控期间未登录/未自动登录连接")
            if (action == PenaltyAction.BAN) {
                reject("增强风控期间未登录连接过多，IP已临时封禁。")
            } else {
                reject("服务器处于增强风控模式：暂只允许已登录且可自动登录的玩家进入。")
            }
        }
    } else if (currentMode == SecurityMode.GUARD && guardRestrictNewGuests) {
        val autoLoginOk = withContext(Dispatchers.IO) { canAutoLogin(packet.uuid, packet.usid) }
        if (!autoLoginOk) {
            synchronized(lock) { pendingGuardGuestUuids += packet.uuid }
        }
    }
}

listenTo<BetterTeam.AssignTeamEvent>(Event.Priority.Intercept) {
    val mode = activeMode()
    if (!isGuest(player)) return@listenTo
    if (mode == SecurityMode.NORMAL) return@listenTo
    if (mode == SecurityMode.GUARD && !guardForceGuestSpectate && player.uuid() !in synchronized(lock) { guardedGuestUuids + pendingGuardGuestUuids }) {
        return@listenTo
    }
    team = teams.spectateTeam
    synchronized(lock) { securitySpectatedGuests += player.uuid() }
    tipGuest(player)
}

listen<EventType.PlayerJoin> {
    val player = it.player
    val ip = playerIp(player)
    activeBan(ip)?.let { ban ->
        player.kick("[red]此IP已被安全风控临时封禁。\n[yellow]原因：${ban.reason}\n[gray]剩余：${formatLeftMillis(ban.until - System.currentTimeMillis())}", 0)
        return@listen
    }
    val mode = activeMode()
    if (mode == SecurityMode.ENHANCED && isGuest(player)) {
        launch(Dispatchers.game) { forceGuestToSpectate(player) }
    } else if (mode == SecurityMode.GUARD && isGuest(player)) {
        if (guardForceGuestSpectate) {
            launch(Dispatchers.game) { forceGuestToSpectate(player) }
        } else if (guardRestrictNewGuests && synchronized(lock) { player.uuid() in pendingGuardGuestUuids }) {
            launch(Dispatchers.game) { restrictNewGuardGuest(player) }
        }
    }
}

listenTo<OnChat>(Event.Priority.Intercept) {
    if (!isGuest(player)) releaseSecuritySpectatedPlayerIfAuthed(player, "已登录账号")
    val ip = playerIp(player)
    if (activeBan(ip) != null) {
        received = true
        launch(Dispatchers.game) { player.kick("[red]此IP已被安全风控临时封禁。", 0) }
        return@listenTo
    }

    val guest = isGuest(player)
    val isCommandInput = commandNameOf(text) != null
    val commandMultiplier = commandLimitMultiplier.coerceAtLeast(1)
    val action = if (isAuthedNativeAdmin(player)) {
        PenaltyAction.NONE
    } else if (guest) {
        hitLimiter(
            ip,
            chatCounters,
            chatWindowMillis,
            if (isCommandInput) chatLimit * commandMultiplier else chatLimit,
            if (isCommandInput) "未登录玩家指令过快" else "未登录玩家聊天过快",
            player
        )
    } else {
        hitLimiter(
            ip,
            chatCounters,
            authedChatWindowMillis,
            if (isCommandInput) authedChatLimit * commandMultiplier else authedChatLimit,
            if (isCommandInput) "已登录玩家指令过快" else "已登录玩家聊天过快",
            player,
            counterKey = "authedChat:${player.uuid()}",
        )
    }
    if (action != PenaltyAction.NONE) {
        received = true
        return@listenTo
    }

    // 风控模式（GUARD/ENHANCED）下，被安全限制的游客丢弃聊天与未授权指令输入（保留少量允许指令）。
    if (isSecurityRestrictedGuest(player) && shouldDropGuestInput(text)) {
        received = true
        launch(Dispatchers.game) {
            if (shouldForceGuestSpectate(activeMode())) forceGuestToSpectate(player)
            else tipGuest(player, force = true)
        }
    }
}

listen<EventType.PlayerLeave> {
    val uuid = it.player.uuid()
    lastGuestTips.remove(uuid)
    synchronized(lock) { pendingGuardGuestUuids.remove(uuid) }
}

listenTo<TrustLevelChangedEvent> {
    val p = Groups.player.find { PlayerData[it].id == uid } ?: return@listenTo
    releaseSecuritySpectatedPlayerIfAuthed(p, "已登录账号")
}

listen<EventType.PlayerJoin> {
    val player = it.player
    val mode = activeMode()
    if (mode != SecurityMode.NORMAL && canManageSecurity(player)) {
        player.sendMessage(
            "[yellow][安全风控] 当前服务器处于 [white]${modeDisplay(mode)}[yellow] 模式；原因：[gray]${modeState.reason.ifBlank { "无" }}[yellow]。可用 [gold]/security status[] 查看，或 [gold]/security mode normal[] 解除。"
        )
    }
}

listen<EventType.ResetEvent> {
    synchronized(lock) {
        recentByIp.clear()
        connectCounters.clear()
        chatCounters.clear()
        menuCounters.clear()
        lastGuestTips.clear()
        securitySpectatedGuests.clear()
        guardedGuestUuids.clear()
        pendingGuardGuestUuids.clear()
    }
}

onEnable {
    launch(Dispatchers.IO) {
        runCatching {
            loadModeState()
            loadIpBans()
            loadAccountRiskIpsFromDb()
        }.onFailure {
            logger.warning("[安全风控] 初始化持久化状态失败: ${it.message}")
        }
        withContext(Dispatchers.game) {
            if (activeMode() == SecurityMode.NORMAL || (activeMode() == SecurityMode.GUARD && !guardForceGuestSpectate)) {
                releaseSecuritySpectatedGuests("安全风控观战限制已刷新", includeAllGuests = true)
            }
        }
    }
    IMenuOpenGuard.provide(this, object : IMenuOpenGuard {
        override fun menuBlockReason(player: Player, title: String, msg: String, followup: Boolean): String? {
            if (!isGuest(player)) releaseSecuritySpectatedPlayerIfAuthed(player, "已登录账号")
            val ip = playerIp(player)
            activeBan(ip)?.let { ban ->
                player.kick("[red]此IP已被安全风控临时封禁。\n[yellow]原因：${ban.reason}", 0)
                return "[red]此IP已被安全风控临时封禁。"
            }

            val guest = isGuest(player)
            val action = if (isAuthedNativeAdmin(player)) {
                PenaltyAction.NONE
            } else if (guest) {
                // 未绑定玩家仍使用较低的 IP 维度限制，防止机器人刷菜单拖慢主线程。
                hitMenuLimiter(ip, menuCounters, menuWindowMillis, menuLimit, "未绑定玩家菜单打开过快", player)
            } else {
                // 已绑定玩家切换到“玩家 UUID 维度 + 更高上限”，避免同 IP 正常玩家互相误伤；
                // Help/指令菜单翻页属于正常高频操作，使用额外倍率，只拦截持续反复刷菜单的异常行为。
                val limit = if (isHelpLikeMenu(title)) authedMenuLimit * helpMenuLimitMultiplier.coerceAtLeast(1) else authedMenuLimit
                hitMenuLimiter(
                    ip,
                    menuCounters,
                    authedMenuWindowMillis,
                    limit,
                    if (isHelpLikeMenu(title)) "已绑定玩家Help菜单持续刷屏" else "已绑定玩家菜单持续打开过快",
                    player,
                    counterKey = "authed:${player.uuid()}:${if (isHelpLikeMenu(title)) "help" else "menu"}",
                )
            }
            if (action != PenaltyAction.NONE) {
                return if (action == PenaltyAction.KICK) {
                    "[yellow]菜单打开过快，已被安全风控踢出。"
                } else {
                    "[yellow]菜单打开过快，请稍后再试；继续触发将被踢出。"
                }
            }
            if (activeMode() == SecurityMode.ENHANCED && isGuest(player)) {
                forceGuestToSpectate(player)
                return "[yellow]服务器处于增强风控模式，未登录玩家暂不能打开菜单。请先 /login。"
            }
            return null
        }
    })
    launch(Dispatchers.game) {
        while (true) {
            delay(Duration.ofMillis(trafficCheckIntervalMillis.coerceAtLeast(5_000L)).toMillis())
            activeMode()
            checkTrafficPressure()
            val now = System.currentTimeMillis()
            val staleCutoff = now - 30 * 60_000L
            synchronized(lock) {
                strikeStates.entries.removeIf { it.value.lastAt < staleCutoff }
                recentByIp.entries.removeIf { entry ->
                    entry.value.removeIf { now - it.at > connectWindowMillis }
                    entry.value.isEmpty()
                }
                connectCounters.entries.removeIf { it.value.times.isEmpty() && it.value.lastPenaltyAt < staleCutoff }
                chatCounters.entries.removeIf { it.value.times.isEmpty() && it.value.lastPenaltyAt < staleCutoff }
                menuCounters.entries.removeIf { it.value.times.isEmpty() && it.value.lastPenaltyAt < staleCutoff }
            }
            lastGuestTips.entries.removeIf { it.value < staleCutoff }
        }
    }
}

command("security", "管理指令：MDT安全风控") {
    usage = "menu|status|spectators|banips|mode <normal|guard|enhanced> [分钟] [原因]|banip <ip> [分钟] [原因]|unbanip <ip>|check <ip/3位ID>|release|reset"
    aliases = listOf("风控", "安全风控")
    requirePermission("wayzer.admin.security")
    body {
        if (!canManageSecurity(player)) {
            returnReply("[red]权限不足：需要3++协管/4级/admin或控制台。".with())
        }
        when (arg.getOrNull(0)?.lowercase() ?: if (player != null) "menu" else "status") {
            "menu", "菜单", "panel", "面板" -> {
                val p = player ?: returnReply(securityStatusText().with())
                openSecurityMenu(p)
            }
            "status", "状态" -> reply(securityStatusText().with())
            "spectators", "观战", "观战来源", "ob" -> reply(spectatorDiagnosticsText().with())
            "banips", "ipbans", "封禁ip列表", "封ip列表", "列表" -> {
                val p = player
                if (p != null) openIpBanListMenu(p) else reply(ipBanListText().with())
            }
            "mode", "模式" -> {
                val target = parseMode(arg.getOrNull(1) ?: returnReply("[red]请输入模式 normal|guard|enhanced".with()))
                val minutes = arg.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0 } ?: defaultManualModeMinutes(target)
                val reason = arg.drop(3).joinToString(" ").ifBlank { "管理员手动设置" }
                setMode(target, Duration.ofMinutes(minutes).toMillis(), reason, manual = true)
                reply("[green]已设置安全风控模式为 [yellow]${modeDisplay(target)}[green]。".with())
            }
            "banip", "封ip", "封禁ip" -> {
                val ip = arg.getOrNull(1) ?: returnReply("[red]请输入IP".with())
                val minutes = arg.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0 }
                val reasonStart = if (minutes == null) 2 else 3
                val reason = arg.drop(reasonStart).joinToString(" ").ifBlank { "管理员手动封禁IP" }
                val bannedIp = manualBanIp(ip, minutes, reason, player)
                    ?: returnReply("[red]无法封禁该IP：该地址可能不可封禁，或仍有你无权处理的在线玩家。".with())
                reply("[green]已封禁IP：[white]{ip} [gray]原因：{reason}".with("ip" to bannedIp, "reason" to reason))
            }
            "unbanip", "解ip", "解除ip" -> {
                val ip = normalizeIp(arg.getOrNull(1) ?: returnReply("[red]请输入IP或原版网段前缀".with()))
                reply(formatUnbanIpReply(ip, unbanIpEverywhere(ip)))
            }
            "check", "查询" -> {
                val input = arg.getOrNull(1) ?: returnReply("[red]请输入IP或玩家3位ID".with())
                val targetData = PlayerData.findByShortId(input)
                val targetPlayer = targetData?.player
                val ip = targetPlayer?.let { playerIp(it) }
                    ?: targetData?.let { withContext(Dispatchers.IO) { MdtStorage.getSubjectLastIp(it.id) } }
                        ?.let(::normalizeIp)
                        ?.takeIf { it != "unknown" }
                    ?: normalizeIp(input)
                val ban = activeBan(ip)
                val nativeStatus = queryNativeIpStatus(ip)
                val recent = synchronized(lock) { recentByIp[ip]?.filter { System.currentTimeMillis() - it.at <= connectWindowMillis }.orEmpty() }
                val strike = synchronized(lock) { strikeStates[ip] }
                val nativeParts = buildList {
                    if (nativeStatus.ipBanned) add("原版IP封禁")
                    if (nativeStatus.matchedSubnets.isNotEmpty()) add("原版网段(${nativeStatus.matchedSubnets.joinToString(",")})")
                    if (nativeStatus.linkedBannedUuids.isNotEmpty()) add("关联原版封禁UUID(${nativeStatus.linkedBannedUuids.size}个)")
                    nativeStatus.kickedUntilMillis?.let { add("原版踢出冷却(${formatLeftMillis(it - System.currentTimeMillis())})") }
                    if (nativeStatus.dosBlacklisted) add("原版DOS黑名单")
                }
                val nativeStatusText = if (nativeParts.isEmpty()) "[green]无" else "[red]${nativeParts.joinToString(" / ")}"
                val targetNameText = targetPlayer?.name ?: targetData?.name?.let { "$it (离线)" } ?: "无/按IP查询"
                val linkedUuidLine = if (nativeStatus.linkedBannedUuids.isNotEmpty()) {
                    "\n[white]原版关联封禁UUID：[yellow]${nativeStatus.linkedBannedUuids.joinToString(", ").take(120)}"
                } else ""
                reply(
                    """
                    |[cyan]安全风控查询：[white]{ip}
                    |[white]在线玩家：[yellow]{name}
                    |[white]风控IP封禁：{banStatus}
                    |[white]原版IP/网段限制：{nativeStatus}{linkedUuidLine}
                    |[white]近期连接数：[yellow]{recentSize}[] / 不同身份：[yellow]{identities}
                    |[white]异常次数：[yellow]{strikes}
                    """.trimMargin().with(
                        "ip" to ip,
                        "name" to targetNameText,
                        "banStatus" to if (ban == null) "[green]无" else "[red]剩余 ${formatLeftMillis(ban.until - System.currentTimeMillis())}，原因：${ban.reason}",
                        "nativeStatus" to nativeStatusText,
                        "linkedUuidLine" to linkedUuidLine,
                        "recentSize" to recent.size,
                        "identities" to recent.map { it.identity }.distinct().size,
                        "strikes" to (strike?.strikes ?: 0),
                    )
                )
            }
            "reset", "重置" -> {
                resetTemporarySecurityState(resetMode = true, reason = "管理员重置")
                reply("[green]已重置安全风控临时状态，并退出风控模式。".with())
            }
            "release", "释放", "解除观战残留" -> {
                releaseSecuritySpectatedGuests("管理员手动释放安全风控观战限制", includeAllGuests = true)
                reply("[green]已尝试释放安全风控造成的游客观战限制；若今日游客观战/IP风险/强制观战仍生效，会继续保持观战。".with())
            }
            else -> replyUsage()
        }
    }
}

fun resolveOnlineBanIpTarget(text: String): Player? =
    resolveSingleOnlinePlayer(text, fuzzy = false, allowSelector = false)

command("unbanip", "管理指令：解除IP/原版网段封禁") {
    usage = "<ip或原版网段前缀>"
    aliases = listOf("解ip", "解除ip", "解除封ip")
    requirePermission("wayzer.admin.banIp")
    body {
        if (arg.isEmpty()) replyUsage()
        val ip = normalizeIp(arg[0])
        val operator = player
        val result = if (operator == null) {
            unbanIpEverywhere(ip)
        } else {
            unbanIpDetailedForOperator(ip, operator)
                ?: returnReply("[red]权限不足：需要3++协管或4级/admin才能解除IP封禁。".with())
        }
        reply(formatUnbanIpReply(ip, result))
    }
}

command("banips", "管理指令：查看当前IP封禁列表") {
    aliases = listOf("ipbans", "封禁ip列表", "封ip列表")
    requirePermission("wayzer.admin.banIp")
    body {
        val p = player
        if (p != null) openIpBanListMenu(p) else reply(ipBanListText().with())
    }
}

PermissionApi.registerDefault("wayzer.admin.security", "wayzer.admin.banIp", group = "@admin")
