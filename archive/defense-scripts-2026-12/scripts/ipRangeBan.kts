@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化（MdtSettings 键值存储）")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级（限制为 4 级可用）")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreLibrary.lib.ConfigBuilder
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.asPlaceHoldString
import coreMindustry.lib.game
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.gen.Groups
import wayzer.lib.ConnectAsyncEvent
import wayzer.lib.MdtStorage
import wayzer.user.TrustLevel

/*
 * IP 段封禁（独立插件，不依赖 securityGuard、不写它的 /banips 记录）
 *
 * 与内置实现的分工：
 *   - securityGuard：单 IP 精确封禁（/security banip、自动风控）
 *   - subnet-ban  ：服务端原生命令，前缀字符串匹配，无到期、无原因、无记录界面
 *   - 本脚本      ：真正的 CIDR 网段封禁（/8~/32），带到期、原因、列表，连接阶段直接拒绝
 *
 * 数据：MdtSettings 键 security.ipRangeBan.list，每行 `cidr|untilMillis|reason`
 * 内置默认：配置 presetCidrs 默认封禁 175.167.129/131/139/145/155 五个 /24，开箱即生效；
 *           玩家侧只显示统一短文案 playerMessage（默认“此IP已被封禁”），不暴露网段/CIDR/剩余时间；
 *           管理侧原因由 presetReason 控制（默认 14400000）；内置项只读，不能用 /iprange remove 删除（改配置后 /iprange reload）。
 * 热路径：连接握手只查内存里的前缀表，不读库、不联网。
 * 边界：只处理 IPv4；IPv6 / steam:* 地址直接放行。
 *
 * 一致性：启动加载 / reload / add / remove 由脚本级 Mutex 串行；数据库写入成功后才发布新的内存快照，
 *         失败不发布、不踢人、不回报成功；连接热路径只读最后一次成功发布的不可变快照。
 * 动态文本：玩家原因、非法输入等一律拼成纯文本后走 asPlaceHoldString，不会被再次当作占位符模板解析。
 */

name = "IP段封禁（独立插件）"

// ---------- 配置（SA 配置键 wayzer.security.ipRangeBan.*）----------

private val enabled by config.key(true, "是否启用 IP 段封禁")
private val ignoreLocalIp by config.key(true, "忽略本地/内网/steam 地址（方便测试；连接期与在线重判使用同一判断）")
private val defaultMinutes by config.key(0L, "省略时长时的默认封禁分钟数；0=永久（显式写 0 也是永久，超过 10 年直接拒绝）")
private val logHits by config.key(true, "拒绝连接 / 踢出在线玩家时是否写日志")
private val playerMessage by config.key(
    "此IP已被封禁",
    "玩家侧看到的拒绝/踢出文本（不显示网段/CIDR/剩余时间；可改成“拒绝入服”“拒绝理由”等）",
)

private val PERMISSION = "wayzer.admin.ipRangeBan"
private val LIST_KEY = "security.ipRangeBan.list"
private val MAX_REASON = 120
private val MAX_BAN_MINUTES = 10L * 365 * 24 * 60
private val LIST_PAGE_SIZE = 8
private val LIST_PAGE_CHARS = 1400
private val PRESET_DEFAULT_REASON = "14400000"
private val PRESET_DEFAULT_CIDRS =
    "175.167.129.0/24,175.167.131.0/24,175.167.139.0/24,175.167.145.0/24,175.167.155.0/24"
private val MANUAL_DEFAULT_REASON = "管理员手动封禁网段"
private val PRESET_DEFAULT_PLAYER_MESSAGE = "此IP已被封禁"
private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")

// 连续加载失败达到该次数后不再显示“加载中”，改为“未加载（数据库不可用）”
private val LOAD_ATTEMPT_LOADING_LIMIT = 3

// 前缀长度小于该值的网段视为“宽网段”，add 回执高亮覆盖地址数
private val WIDE_BAN_MASK_THRESHOLD = 16

// /iprange remove <cidr> temp 的临时放行标记词
private val TEMP_ALLOW_FLAGS = setOf("temp", "临时")

// ---------- 数据 ----------

private data class PrefixBan(
    val cidr: String,
    val base: Long,
    val maskBits: Int,
    val until: Long,
    val reason: String,
    val preset: Boolean = false,
) {
    fun matches(ip: Long): Boolean = (ip and maskOf(maskBits)) == (base and maskOf(maskBits))
}

private data class ParsedCidr(val cidr: String, val base: Long, val maskBits: Int) {
    fun matches(ip: Long): Boolean = (ip and maskOf(maskBits)) == (base and maskOf(maskBits))
}

// 规则变更结果：数据库写成功才发布内存快照，失败保持上一次成功快照
private sealed interface RuleChange {
    // changed=false：候选与当前快照一致（remove 未命中），不写库、不踢人
    data class Applied(val snapshot: List<PrefixBan>, val changed: Boolean) : RuleChange
    object LoadGateClosed : RuleChange
    data class PersistFailed(val message: String) : RuleChange
}

private sealed interface DurationParse {
    data class Ok(val minutes: Long, val permanent: Boolean) : DurationParse
    data class Error(val message: String) : DurationParse
}

private data class DecodeResult(val rules: List<PrefixBan>, val expired: Int, val invalid: Int, val duplicate: Int)

private data class LoadResult(val count: Int, val expired: Int, val invalid: Int, val duplicate: Int)

private val trustLevel = contextScript<TrustLevel>()

// ---------- 运行状态 ----------

// 串行化 启动加载 / reload / add / remove；连接握手热路径绝不取这把锁
private val stateMutex = Mutex()

// 最后一次成功发布的手动规则不可变快照（按前缀长度降序、base 升序排序）
@Volatile
private var manualRules: List<PrefixBan> = emptyList()

@Volatile
private var loadedOnce = false

@Volatile
private var loading = true

@Volatile
private var loadAttempt = 0

@Volatile
private var lastLoadError: String? = null

// 上次加载时被跳过的无法解析行数（写入时会一并清理，需在写入前告警）
@Volatile
private var invalidLineCount = 0

// /iprange remove <cidr> temp 的进程内临时放行：不落库，重启或 /iprange reload 后失效
@Volatile
private var tempAllowRules: List<ParsedCidr> = emptyList()

// 内置段配置异常（写了配置但全部/部分无法解析）
@Volatile
private var presetConfigError: String? = null

// 配置 defaultMinutes 越界只告警一次
@Volatile
private var warnedInvalidDefault = false

private var loadJob: Job? = null

// /iprange on|off 的运行期覆盖（null=跟随配置）；/iprange reload 不会丢弃它
@Volatile
private var runtimeEnabled = true

@Volatile
private var runtimeOverride: Boolean? = null

// 内置默认封禁：配置 presetCidrs / presetReason 派生，只读快照；握手热路径只读它，不读库、不解析配置
@Volatile
private var presetRules: List<PrefixBan> = emptyList()

// 原始配置缓存：reason / cidrs 任一变化时按两者最新值重算快照
@Volatile
private var presetCidrRaw: String = PRESET_DEFAULT_CIDRS

@Volatile
private var presetReasonRaw: String = PRESET_DEFAULT_REASON

// ---------- IPv4 工具 ----------

// 连接地址提取：从 con.address 里取第一段 IPv4（用于 steam:* / 带端口 / 带后缀的宽松地址）
private val ipv4ExtractRegex = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")

// 管理输入解析：整串必须是 a.b.c.d，不接受多余字符（1.2.3.4.5 / 9991.2.3.4 都判非法）
private val ipv4StrictRegex = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

// 时长参数只接受整数字面量；非整数的第三参数按“原因”处理
private val integerArgRegex = Regex("""[+-]?\d+""")

private fun maskOf(maskBits: Int): Long =
    if (maskBits >= 32) 0xFFFFFFFFL else (0xFFFFFFFFL shl (32 - maskBits)) and 0xFFFFFFFFL

private fun parseIpv4(text: String): Long? {
    val match = ipv4StrictRegex.matchEntire(text.trim()) ?: return null
    var value = 0L
    for (index in 1..4) {
        val part = match.groupValues[index].toIntOrNull() ?: return null
        if (part !in 0..255) return null
        value = (value shl 8) or part.toLong()
    }
    return value
}

private fun extractIpv4(raw: String?): Long? =
    raw?.let { ipv4ExtractRegex.find(it)?.value }?.let { parseIpv4(it) }

private fun longToIpv4(value: Long): String =
    "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"

private fun isLocalOrPrivate(ip: Long): Boolean {
    val a = (ip ushr 24) and 0xFF
    val b = (ip ushr 16) and 0xFF
    return a == 10L || a == 127L || (a == 172L && b in 16..31) || (a == 192L && b == 168L) || (a == 169L && b == 254L)
}

// 连接期与在线重判共用同一豁免判断，避免“在线被踢、重连又放行”
private fun shouldIgnore(ip: Long): Boolean = ignoreLocalIp && isLocalOrPrivate(ip)

// 玩家侧文案兜底：去换行/制表符/多余空白，空值回默认（配置误编辑不影响“统一短文案”承诺）
private fun playerKickText(): String =
    playerMessage.replace('\r', ' ')
        .replace('\n', ' ')
        .replace('\t', ' ')
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
        .ifBlank { PRESET_DEFAULT_PLAYER_MESSAGE }

private fun coverageText(maskBits: Int): String {
    val count = 1L shl (32 - maskBits)
    return if (count >= 10_000L) "约 ${count / 10_000} 万个地址" else "$count 个地址"
}

/** 严格解析 `a.b.c.d` 或 `a.b.c.d/前缀`；不带前缀按 /32。允许 /8~/32（再宽等于封全服，直接拒绝）。 */
private fun parseCidr(raw: String): ParsedCidr? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    val slash = text.indexOf('/')
    if (slash < 0) {
        val ip = parseIpv4(text) ?: return null
        return ParsedCidr(longToIpv4(ip), ip, 32)
    }
    if (text.indexOf('/', slash + 1) >= 0) return null
    val ip = parseIpv4(text.substring(0, slash)) ?: return null
    val bitsText = text.substring(slash + 1)
    if (bitsText.isEmpty() || bitsText.length > 2 || bitsText.any { it !in '0'..'9' }) return null
    val maskBits = bitsText.toInt()
    if (maskBits !in 8..32) return null
    val base = ip and maskOf(maskBits)
    return ParsedCidr("${longToIpv4(base)}/$maskBits", base, maskBits)
}

// 原因统一规范化：手动输入、配置 presetReason、数据库历史数据都走这里
private fun normalizeReason(raw: String?, fallback: String): String =
    raw.orEmpty()
        .replace('\r', ' ')
        .replace('\n', ' ')
        .replace('\t', ' ')
        .replace('|', '/')
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()
        .take(MAX_REASON)
        .ifBlank { fallback }

private fun formatLeft(until: Long): String {
    if (until == Long.MAX_VALUE) return "永久"
    val left = until - System.currentTimeMillis()
    if (left <= 0) return "已过期"
    val seconds = left / 1000
    val minutes = seconds / 60
    val hours = minutes / 60
    val days = hours / 24
    return when {
        days > 0 -> "${days}天${hours % 24}时"
        hours > 0 -> "${hours}时${minutes % 60}分"
        minutes > 0 -> "${minutes}分${seconds % 60}秒"
        else -> "${seconds}秒"
    }
}

// 规则统一排序：内置优先判定；手动/展示按前缀长度降序、base 升序，list 与 check 顺序一致
private fun sortRules(list: List<PrefixBan>): List<PrefixBan> =
    list.sortedWith(compareByDescending<PrefixBan> { it.maskBits }.thenBy { it.base })

// ---------- 内置默认段 ----------

private fun parsePresetRules(raw: String, reason: String): List<PrefixBan> =
    sortRules(
        raw.split(',', ';', '\n', '\r', '\t', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { token ->
                val parsed = parseCidr(token) ?: return@mapNotNull null
                PrefixBan(
                    cidr = parsed.cidr,
                    base = parsed.base,
                    maskBits = parsed.maskBits,
                    until = Long.MAX_VALUE,
                    reason = reason,
                    preset = true,
                )
            }
            .distinctBy { it.cidr }
    )

private fun applyPresetRules(raw: String, reasonRaw: String) {
    val reason = normalizeReason(reasonRaw, PRESET_DEFAULT_REASON)
    val parsed = parsePresetRules(raw, reason)
    val tokens = raw.split(',', ';', '\n', '\r', '\t', ' ')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val invalid = tokens.filter { parseCidr(it) == null }
    // 配置非空但一条都解析不出来：保留上一次内置段，避免误配置把内置拦截静默清空
    if (tokens.isNotEmpty() && parsed.isEmpty()) {
        presetConfigError = "内置默认段配置无法解析任何条目（已保留上一次 ${presetRules.size} 条）"
        logger.warning("[IP段封禁] 内置默认封禁配置无法解析任何条目，保留上一次内置默认段 ${presetRules.size} 条：$raw")
        return
    }
    presetRules = parsed
    if (tokens.isEmpty()) {
        presetConfigError = null
        logger.warning("[IP段封禁] 内置默认封禁列表为空，内置段不生效")
        return
    }
    presetConfigError = if (invalid.isNotEmpty()) "内置默认段配置有 ${invalid.size} 条无法解析（已跳过）" else null
    runCatching {
        if (invalid.isNotEmpty())
            logger.warning("[IP段封禁] 内置默认封禁配置中有无法解析的条目，已跳过：${invalid.joinToString(",")}")
        logger.info("[IP段封禁] 内置默认封禁已刷新：${parsed.size} 条 ${parsed.joinToString(",") { it.cidr }}（原因：$reason）")
    }
}

// 声明顺序：presetReason 先于 presetCidrs；两者 onChange 在声明处立即触发，靠 raw 缓存避免引用未初始化字段
private val presetReason by config.key(
    "presetReason",
    PRESET_DEFAULT_REASON,
    "内置默认封禁在 /iprange list、check 与服务端日志里显示的原因（默认 14400000）；玩家侧不会看到此内容",
) {
    presetReasonRaw = it
    applyPresetRules(presetCidrRaw, it)
}

private val presetCidrs by config.key(
    "presetCidrs",
    PRESET_DEFAULT_CIDRS,
    "内置默认封禁的 IP 段（逗号/空白分隔，支持 a.b.c.d 或 CIDR）；开箱即生效，不能用 /iprange remove 删除，改完执行 /iprange reload",
) {
    presetCidrRaw = it
    applyPresetRules(it, presetReasonRaw)
}

// ---------- 持久化 ----------

private fun encodeRules(snapshot: List<PrefixBan>, now: Long): String =
    snapshot.filter { it.until > now }.joinToString("\n") { "${it.cidr}|${it.until}|${it.reason}" }

private fun decodeRules(raw: String?, now: Long): DecodeResult {
    if (raw.isNullOrBlank()) return DecodeResult(emptyList(), 0, 0, 0)
    var expired = 0
    var invalid = 0
    val rules = raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { line ->
            val parts = line.split('|')
            val parsed = parts.getOrNull(0)?.let { parseCidr(it) }
            val until = parts.getOrNull(1)?.trim()?.toLongOrNull()
            when {
                parsed == null || until == null -> {
                    invalid++
                    null
                }

                until <= now -> {
                    expired++
                    null
                }

                else -> PrefixBan(
                    cidr = parsed.cidr,
                    base = parsed.base,
                    maskBits = parsed.maskBits,
                    until = until,
                    reason = normalizeReason(parts.getOrNull(2), MANUAL_DEFAULT_REASON),
                )
            }
        }
        .toList()
    val sorted = sortRules(rules)
    val deduped = sorted.distinctBy { it.cidr }
    return DecodeResult(deduped, expired, invalid, sorted.size - deduped.size)
}

/**
 * 在 stateMutex 内调用：IO 线程读库 → 解析 → 一次性发布不可变快照。
 * 读库与发布都在 NonCancellable 段内，避免“数据库已读、协程被取消、内存快照未发布”的半状态。
 * 解析出的坏行只告警跳过、不自动回写清洗（避免永久丢弃历史行）。
 */
private suspend fun loadManualRules(): LoadResult = withContext(NonCancellable + Dispatchers.IO) {
    val raw = MdtStorage.getSetting(LIST_KEY)
    val decoded = decodeRules(raw, System.currentTimeMillis())
    manualRules = decoded.rules
    loadedOnce = true
    lastLoadError = null
    invalidLineCount = decoded.invalid
    LoadResult(decoded.rules.size, decoded.expired, decoded.invalid, decoded.duplicate)
}

/** 在 stateMutex 内调用：写库成功后才发布快照；异常向上抛给调用方决定回执。 */
private suspend fun persistManualRules(snapshot: List<PrefixBan>) {
    val text = encodeRules(snapshot, System.currentTimeMillis())
    if (invalidLineCount > 0)
        logger.warning("[IP段封禁] 本次写入会一并清理 $invalidLineCount 条无法解析的历史规则行")
    withContext(NonCancellable + Dispatchers.IO) {
        MdtStorage.setSetting(LIST_KEY, text.ifEmpty { null })
        manualRules = snapshot
        invalidLineCount = 0
    }
}

/**
 * 所有写操作的唯一入口：持 stateMutex → 基于最后一次成功快照生成候选 → IO 写库 → 成功后发布。
 * 写失败时内存保持上一次成功快照，并把失败原因交给命令侧回执（不静默当成功）。
 */
private suspend fun applyRuleChange(transform: (List<PrefixBan>) -> List<PrefixBan>): RuleChange =
    stateMutex.withLock {
        if (!loadedOnce) return@withLock RuleChange.LoadGateClosed
        val now = System.currentTimeMillis()
        val current = manualRules.filter { it.until > now }
        val candidate = sortRules(transform(current))
        // 候选与当前一致（例如 remove 一个不存在的 cidr）：不写库、不踢人，避免无意义写入和误导回执
        if (candidate == current) return@withLock RuleChange.Applied(current, false)
        try {
            persistManualRules(candidate)
            RuleChange.Applied(candidate, true)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.warning("[IP段封禁] 写入数据库失败，规则未变更（内存保持上一次成功快照）：${t.message}")
            RuleChange.PersistFailed(t.message ?: t.javaClass.simpleName)
        }
    }

// ---------- 匹配与在线重判 ----------

private fun presetHit(ip: Long): PrefixBan? = presetRules.firstOrNull { it.matches(ip) }

// 内置段是否完整覆盖该范围（请求范围等于内置段或被内置段包含；请求范围更宽时不算覆盖）
private fun presetCovering(base: Long, maskBits: Int): PrefixBan? =
    presetRules.firstOrNull { it.maskBits <= maskBits && it.matches(base) }

private fun presetCovering(parsed: ParsedCidr): PrefixBan? = presetCovering(parsed.base, parsed.maskBits)

// 两个 CIDR 范围是否相交：一方 base 落在另一方网段内即相交
private fun rangesOverlap(aBase: Long, aBits: Int, bBase: Long, bBits: Int): Boolean =
    (aBase and maskOf(aBits)) == (bBase and maskOf(aBits)) ||
            (aBase and maskOf(bBits)) == (bBase and maskOf(bBits))

// 内置段与请求范围是否“部分相交”（完全覆盖由 presetCovering 处理）——用于提示部分地址仍被内置拦截
private fun presetIntersecting(base: Long, maskBits: Int): PrefixBan? =
    presetRules.firstOrNull { rangesOverlap(it.base, it.maskBits, base, maskBits) }

private fun presetIntersecting(parsed: ParsedCidr): PrefixBan? = presetIntersecting(parsed.base, parsed.maskBits)

// /iprange remove <cidr> temp 的临时放行命中（优先于所有规则）
private fun tempAllowHit(ip: Long): ParsedCidr? = tempAllowRules.firstOrNull { it.matches(ip) }

// 在 stateMutex 内调用：只改内存，不写库（DB 不可写时的解封逃生口）
private suspend fun addTempAllow(parsed: ParsedCidr): Boolean = stateMutex.withLock {
    if (tempAllowRules.any { it.cidr == parsed.cidr }) return@withLock false
    tempAllowRules = tempAllowRules + parsed
    true
}

private fun activeRule(ip: Long, now: Long = System.currentTimeMillis()): PrefixBan? {
    presetHit(ip)?.let { return it }
    return manualRules.firstOrNull { it.until > now && it.matches(ip) }
}

// 连接期与在线重判共用：地址提取 → 豁免判断 → 临时放行 → 当前有效规则判定（避免两处判定链分叉）
private data class RangeHit(val ip: Long, val rule: PrefixBan)

private fun findHit(address: String?, now: Long = System.currentTimeMillis()): RangeHit? {
    val ip = extractIpv4(address) ?: return null
    if (shouldIgnore(ip)) return null
    if (tempAllowHit(ip) != null) return null
    val rule = activeRule(ip, now) ?: return null
    return RangeHit(ip, rule)
}

// 仅在游戏线程调用（命令体已在 Dispatchers.game；此处再收敛一次，避免未来从异步上下文误调）
private suspend fun rejudgeOnlinePlayers() {
    if (!runtimeEnabled) return
    withContext(Dispatchers.game) {
        val now = System.currentTimeMillis()
        Groups.player.toList().forEach { player ->
            val hit = findHit(player.con?.address, now) ?: return@forEach
            if (logHits) logger.info("[IP段封禁] 踢出在线玩家 ${player.name}（命中 ${hit.rule.cidr}，原因：${hit.rule.reason}）")
            // 玩家侧只给统一短文案，不暴露网段/CIDR/剩余时间
            player.kick(playerKickText(), 0)
        }
    }
}

// ---------- 列表与状态 ----------

private enum class LoadPhase { Loading, NotLoaded, Degraded, Ready }

private fun loadPhase(): LoadPhase = when {
    !loadedOnce && loading -> LoadPhase.Loading
    !loadedOnce -> LoadPhase.NotLoaded
    lastLoadError != null -> LoadPhase.Degraded
    else -> LoadPhase.Ready
}

// 供 list/check 展示的加载状态；失败原因只保留一段可读文本，并去掉会干扰颜色标记的方括号
private fun loadErrorText(): String =
    lastLoadError.orEmpty().replace('[', '(').replace(']', ')').take(80)

private fun loadStatusPlain(): String = when (loadPhase()) {
    LoadPhase.Loading -> "手动规则加载中（第 ${loadAttempt + 1} 次尝试，数据库可能未就绪；此期间仅内置段生效）"
    LoadPhase.NotLoaded -> "手动规则未加载（数据库不可用，后台重试中：${loadErrorText()}；此期间仅内置段生效）"
    LoadPhase.Degraded -> "手动规则沿用上一次成功快照（最近刷新失败：${loadErrorText()}，后台重试中）"
    LoadPhase.Ready -> if (presetConfigError != null) "规则库正常（${presetConfigError}）" else "规则库正常"
}

private fun loadStatusText(): String = when (loadPhase()) {
    LoadPhase.Loading -> "[yellow]${loadStatusPlain()}"
    LoadPhase.NotLoaded -> "[red]${loadStatusPlain()}"
    LoadPhase.Degraded -> "[yellow]${loadStatusPlain()}"
    LoadPhase.Ready -> if (presetConfigError != null) "[yellow]${loadStatusPlain()}" else "[green]${loadStatusPlain()}"
}

private fun ruleLines(now: Long): List<String> {
    val presets = presetRules
    val manual = manualRules.filter { it.until > now }
    val tempAllow = tempAllowRules
    val lines = ArrayList<String>(presets.size + manual.size + tempAllow.size)
    presets.forEach { rule ->
        lines += "[white]${rule.cidr} [cyan]内置默认[gray] 原因：${rule.reason}[gray]（永久，不可用指令解除）"
    }
    manual.forEach { rule ->
        val covering = presetCovering(rule.base, rule.maskBits)
        val intersecting = if (covering == null) presetIntersecting(rule.base, rule.maskBits) else null
        val suffix = when {
            covering != null -> "[gray]（被内置默认 ${covering.cidr} 覆盖，不生效）"
            intersecting != null -> "[yellow]（部分地址被内置默认 ${intersecting.cidr} 优先拦截）"
            else -> ""
        }
        lines += "[white]${rule.cidr} [gray]剩余 ${formatLeft(rule.until)}[]，原因：${rule.reason}$suffix"
    }
    tempAllow.forEach { cidr ->
        lines += "[yellow]${cidr.cidr} [red]临时放行[gray]（未持久化，重启或 /iprange reload 后失效）"
    }
    return lines
}

// 按条数与字符预算双上限分页，避免单条消息过长被客户端截断
private fun paginateLines(lines: List<String>): List<List<String>> {
    val pages = ArrayList<List<String>>()
    var current = ArrayList<String>()
    var chars = 0
    lines.forEach { line ->
        val cost = line.length + 1
        if (current.isNotEmpty() && (current.size >= LIST_PAGE_SIZE || chars + cost > LIST_PAGE_CHARS)) {
            pages += current
            current = ArrayList()
            chars = 0
        }
        current += line
        chars += cost
    }
    if (current.isNotEmpty() || pages.isEmpty()) pages += current
    return pages
}

private fun rulesText(page: Int): String {
    val now = System.currentTimeMillis()
    val status = loadStatusText()
    val runState = if (runtimeEnabled) "[green]已启用" else "[yellow]已停用"
    val lines = ruleLines(now)
    if (lines.isEmpty())
        return "[cyan]网段封禁规则：[white]当前没有生效中的规则。[gray]运行：$runState [gray]加载：$status"
    val pages = paginateLines(lines)
    if (page < 1 || page > pages.size)
        return "[yellow]页码超出范围：当前共 ${pages.size} 页，请用 /iprange list 1~${pages.size} 查看。[gray]运行：$runState [gray]加载：$status"
    val presets = presetRules.size
    val manual = manualRules.count { it.until > now }
    val tempCount = tempAllowRules.size
    val tempPart = if (tempCount > 0) " + 临时放行 $tempCount 条" else ""
    val header =
        "[cyan]网段封禁规则（共 ${lines.size} 条：内置默认 $presets 条 + 手动 $manual 条$tempPart）[white]运行：$runState [gray]加载：$status"
    val footer = if (pages.size > 1) "\n[gray]第 $page/${pages.size} 页，用 /iprange list <页码> 翻页" else ""
    return header + "\n" + pages[page - 1].joinToString("\n") + footer
}

// ---------- 时长解析 ----------

private fun defaultDuration(): DurationParse.Ok {
    val configured = defaultMinutes
    val minutes = configured.coerceIn(0L, MAX_BAN_MINUTES)
    if (configured != minutes && !warnedInvalidDefault) {
        warnedInvalidDefault = true
        logger.warning(
            "[IP段封禁] 配置 defaultMinutes=$configured 超出 0~$MAX_BAN_MINUTES 分钟，按 $minutes 处理（负数=永久，超上限=10 年）"
        )
    }
    return if (minutes <= 0L) DurationParse.Ok(0L, true) else DurationParse.Ok(minutes, false)
}

// 第三参数以数字或正负号开头即按时长解析；不是整数分钟就报错，避免错误数字退化成“原因 + 默认时长”
private fun looksLikeDurationArg(text: String): Boolean =
    text.isNotEmpty() && (text[0].isDigit() || text[0] == '+' || text[0] == '-')

// 显式时长：省略=默认，0=永久，正数=限时（上限 10 年）；负数与溢出直接报错，不当作原因
private fun parseExplicitDuration(raw: String): DurationParse {
    if (!integerArgRegex.matches(raw))
        return DurationParse.Error(
            "时长必须是整数分钟：$raw（0=永久；如果这是原因开头，请把时长写在前面，例如 /iprange add <cidr> 0 $raw）"
        )
    val minutes = raw.toLongOrNull()
        ?: return DurationParse.Error("分钟数超出范围（上限 $MAX_BAN_MINUTES 分钟，即 10 年；0=永久）")
    if (minutes < 0L) return DurationParse.Error("分钟数不能为负数（0=永久，省略则用配置默认值）")
    if (minutes > MAX_BAN_MINUTES)
        return DurationParse.Error("分钟数超出上限（最多 $MAX_BAN_MINUTES 分钟，即 10 年；0=永久）")
    return DurationParse.Ok(minutes, minutes == 0L)
}

private fun untilMillis(duration: DurationParse.Ok, now: Long): Long =
    if (duration.permanent) Long.MAX_VALUE else now + duration.minutes * 60_000L

// ---------- 加载任务 ----------

private fun backoffMs(attempt: Int): Long =
    (2000L shl (attempt - 1).coerceIn(0, 5)).coerceAtMost(60_000L)

// 单一后台加载任务：成功即退出；失败按退避重试，不整表覆盖未知数据库
private suspend fun loadSeries(initialDelayMs: Long) {
    var attempt = 0
    var waitMs = initialDelayMs
    while (true) {
        if (waitMs > 0L) delay(waitMs)
        attempt++
        try {
            val result = stateMutex.withLock { loadManualRules() }
            loading = false
            loadAttempt = 0
            lastLoadError = null
            logger.info(
                "[IP段封禁] 数据库规则已加载：${result.count} 条（跳过过期 ${result.expired}、非法 ${result.invalid}、重复 ${result.duplicate}）"
            )
            return
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            loadAttempt = attempt
            lastLoadError = t.message ?: t.javaClass.simpleName
            // 连续失败达到阈值后不再显示“加载中”，改为“未加载（数据库不可用）”，避免把 DB 故障误判成只是慢
            loading = attempt < LOAD_ATTEMPT_LOADING_LIMIT
            if (attempt == 1 || attempt % 10 == 0)
                logger.warning("[IP段封禁] 数据库规则加载失败（第 $attempt 次，将退避重试）：$lastLoadError")
            waitMs = backoffMs(attempt)
        }
    }
}

// ---------- 生命周期 ----------

onEnable {
    runtimeOverride = null
    runtimeEnabled = enabled
    loadedOnce = false
    loading = true
    loadAttempt = 0
    lastLoadError = null
    manualRules = emptyList()
    tempAllowRules = emptyList()
    loadJob?.cancel()
    loadJob = launch(Dispatchers.IO) { loadSeries(0L) }
}

onDisable {
    loadJob?.cancel()
    loadJob = null
}

// ---------- 连接期拦截 ----------

listenTo<ConnectAsyncEvent>(Event.Priority.Intercept) {
    if (!runtimeEnabled) return@listenTo
    val hit = findHit(con.address) ?: return@listenTo
    if (logHits) logger.info("[IP段封禁] 拒绝连接 ${longToIpv4(hit.ip)}（命中 ${hit.rule.cidr}，原因：${hit.rule.reason}）")
    // 玩家侧只显示统一短文案（默认“此IP已被封禁”），不显示网段/CIDR/剩余时间；
    // 最终 kick 文案由 module.kts 统一加“拒绝入服: ”前缀
    reject(playerKickText())
}

// ---------- 指令 ----------

PermissionApi.registerDefault(PERMISSION, group = "@admin")

command("iprange", "管理指令：IP 网段封禁（CIDR，连接阶段拒绝）") {
    usage = "[list [页码]] | add <ip或CIDR> [分钟] [原因] | remove <ip或CIDR> [temp] | check <ip> | reload | on|off"
    aliases = listOf("封段", "段封", "ip段封禁")
    requirePermission(PERMISSION)
    body {
        val operator = player
        if (operator != null && !with(trustLevel) { isTrustAdmin(operator) }) {
            returnReply("[red]权限不足：只有 4 级（信任等级 4）或控制台可以使用 /iprange。".asPlaceHoldString())
        }
        when (arg.getOrNull(0)?.trim()?.lowercase()) {
            null, "", "list", "列表" -> {
                val pageArg = arg.getOrNull(1)?.trim().orEmpty()
                val page = if (pageArg.isEmpty()) 1 else pageArg.toIntOrNull() ?: 0
                if (page < 1)
                    returnReply("[red]页码必须是正整数：$pageArg".asPlaceHoldString())
                reply(rulesText(page).asPlaceHoldString())
            }

            "add", "添加", "封" -> {
                val raw = arg.getOrNull(1)
                    ?: returnReply("[red]用法：/iprange add <ip或CIDR> [分钟] [原因]".asPlaceHoldString())
                val parsed = parseCidr(raw)
                    ?: returnReply(
                        "[red]不是合法的 IPv4 或 CIDR：$raw（支持 a.b.c.d 或 a.b.c.d/8..32，不接受多余字符）"
                            .asPlaceHoldString()
                    )
                if (!loadedOnce) returnReply(
                    "[yellow]手动规则库尚未加载完成（数据库可能未就绪，后台重试中），本次未写入；可用 /iprange list 查看加载状态。"
                        .asPlaceHoldString()
                )
                val covered = presetCovering(parsed)
                if (covered != null) returnReply(
                    ("[yellow]${parsed.cidr} 已被内置默认封禁 ${covered.cidr} 覆盖（已开箱生效），无需重复添加；" +
                            "调整内置段请改配置 wayzer.security.ipRangeBan.presetCidrs 后 /iprange reload。").asPlaceHoldString()
                )

                val durationArg = arg.getOrNull(2)?.trim()
                val (duration, reasonStart) = if (durationArg != null && looksLikeDurationArg(durationArg)) {
                    when (val parsedDuration = parseExplicitDuration(durationArg)) {
                        is DurationParse.Ok -> parsedDuration to 3
                        is DurationParse.Error -> returnReply("[red]${parsedDuration.message}".asPlaceHoldString())
                    }
                } else {
                    defaultDuration() to 2
                }
                val reason = normalizeReason(arg.drop(reasonStart).joinToString(" "), MANUAL_DEFAULT_REASON)
                val until = untilMillis(duration, System.currentTimeMillis())
                val rule = PrefixBan(parsed.cidr, parsed.base, parsed.maskBits, until, reason)

                var replaced = false
                val change = applyRuleChange { list ->
                    replaced = list.any { it.cidr == parsed.cidr }
                    list.filterNot { it.cidr == parsed.cidr } + rule
                }
                when (change) {
                    RuleChange.LoadGateClosed -> returnReply(
                        "[yellow]手动规则库尚未加载完成（数据库可能未就绪，后台重试中），本次未写入。".asPlaceHoldString()
                    )

                    is RuleChange.PersistFailed -> returnReply(
                        "[red]保存失败，网段未生效：${change.message}（内存已保持上一次成功快照，请稍后重试或用 /iprange list 核对）"
                            .asPlaceHoldString()
                    )

                    is RuleChange.Applied -> {
                        rejudgeOnlinePlayers()
                        val action = if (replaced) "已更新" else "已封禁"
                        val wide = parsed.maskBits < WIDE_BAN_MASK_THRESHOLD
                        if (wide)
                            logger.warning("[IP段封禁] 添加宽网段 ${parsed.cidr}（覆盖 ${coverageText(parsed.maskBits)}），误封请用 /iprange remove ${parsed.cidr} 或改配置修正")
                        val wideNote = if (wide)
                            "\n[yellow]⚠ 宽网段：本次覆盖 ${coverageText(parsed.maskBits)}，误封请立即 /iprange remove ${parsed.cidr}（含在线踢出）"
                        else ""
                        val disabledNote = if (runtimeEnabled) ""
                        else "\n[yellow]（当前已停用：规则已保存但暂不拦截，/iprange on 启用）"
                        reply(
                            ("[green]${action}网段：[white]${parsed.cidr}[green]（${formatLeft(until)}，" +
                                    "${coverageText(parsed.maskBits)}）[gray]原因：$reason" + wideNote + disabledNote).asPlaceHoldString()
                        )
                    }
                }
            }

            "remove", "删除", "解封" -> {
                val raw = arg.getOrNull(1)
                    ?: returnReply("[red]用法：/iprange remove <ip或CIDR> [temp]".asPlaceHoldString())
                val parsed = parseCidr(raw)
                    ?: returnReply("[red]不是合法的 IPv4 或 CIDR：$raw".asPlaceHoldString())
                val tempOnly = arg.drop(2).any { it.trim().lowercase() in TEMP_ALLOW_FLAGS }
                if (tempOnly) {
                    // 临时放行：数据库不可写时的解封逃生口，只改内存、不落库
                    val added = addTempAllow(parsed)
                    val covering = presetCovering(parsed)
                    val tempHint =
                        if (added) "[yellow]已临时放行 ${parsed.cidr}（未持久化：不写数据库，重启或 /iprange reload 后失效）；数据库恢复后请用 /iprange remove ${parsed.cidr} 落库解除。"
                        else "[yellow]${parsed.cidr} 已在临时放行列表中（未持久化，重启或 /iprange reload 后失效）。"
                    val coveringHint = if (covering != null)
                        "\n[gray]该范围同时命中内置默认段 ${covering.cidr}，临时放行会一并覆盖内置判定（仅内存生效）。"
                    else ""
                    reply((tempHint + coveringHint).asPlaceHoldString())
                } else {
                    if (!loadedOnce) returnReply(
                        "[yellow]手动规则库尚未加载完成（数据库可能未就绪，后台重试中），本次未删除；数据库不可用时可用 /iprange remove ${parsed.cidr} temp 临时放行。"
                            .asPlaceHoldString()
                    )
                    val change = applyRuleChange { list -> list.filterNot { it.cidr == parsed.cidr } }
                    when (change) {
                        RuleChange.LoadGateClosed -> returnReply(
                            "[yellow]手动规则库尚未加载完成（数据库可能未就绪，后台重试中），本次未删除。".asPlaceHoldString()
                        )

                        is RuleChange.PersistFailed -> returnReply(
                            ("[red]删除失败，规则仍然生效：${change.message}（内存已保持上一次成功快照）；" +
                                    "数据库不可写时可先用 /iprange remove ${parsed.cidr} temp 临时放行。").asPlaceHoldString()
                        )

                        is RuleChange.Applied -> {
                            val tempHint = "\n[gray]如需临时放行，可用 /iprange remove ${parsed.cidr} temp（不落库）。"
                            if (!change.changed) {
                                // 不存在的 cidr 不写库、不踢人，回执区分“未找到”与内置段拦截
                                val covering = presetCovering(parsed)
                                if (covering != null) returnReply(
                                    ("[yellow]没有存储的手动规则 ${parsed.cidr}；该范围由内置默认段 ${covering.cidr} 拦截，" +
                                            "不能用指令删除，放行请改配置 wayzer.security.ipRangeBan.presetCidrs 后 /iprange reload。" +
                                            tempHint).asPlaceHoldString()
                                )
                                returnReply(
                                    ("[yellow]没有找到该网段的手动规则：${parsed.cidr}（过期规则会在下一次写入时自动清理）" +
                                            tempHint).asPlaceHoldString()
                                )
                            }
                            val covering = presetCovering(parsed)
                            val intersecting = if (covering == null) presetIntersecting(parsed) else null
                            val note = when {
                                covering != null ->
                                    "\n[yellow]注意：该范围仍被内置默认段 ${covering.cidr} 拦截（本次只删除了手动规则），放行请改配置 presetCidrs 后 /iprange reload。"

                                intersecting != null ->
                                    "\n[yellow]注意：该范围有部分地址仍被内置默认段 ${intersecting.cidr} 优先拦截（本次只删除了手动规则）。"

                                else -> ""
                            }
                            reply(("[green]已解除网段封禁：[white]${parsed.cidr}" + note).asPlaceHoldString())
                        }
                    }
                }
            }

            "check", "查询" -> {
                val raw = arg.getOrNull(1)
                    ?: returnReply("[red]用法：/iprange check <ip>".asPlaceHoldString())
                val ip = parseIpv4(raw)
                    ?: returnReply(
                        "[red]不是合法的 IPv4 地址：$raw（本命令只接受 a.b.c.d，不接受 CIDR 或多余字符）"
                            .asPlaceHoldString()
                    )
                val ipText = longToIpv4(ip)
                val hit = activeRule(ip)
                val tempAllowed = tempAllowHit(ip)
                val gate = if (loadPhase() == LoadPhase.Ready && presetConfigError == null) ""
                else "\n[gray]${loadStatusPlain()}"
                val tempNote = if (tempAllowed != null)
                    "[yellow]该范围已临时放行（未持久化，重启或 /iprange reload 后失效）"
                else ""
                val text = when {
                    hit == null && tempAllowed == null ->
                        "[white]IP [yellow]$ipText[]：[green]未命中任何网段封禁$gate"

                    hit == null ->
                        "[white]IP [yellow]$ipText[]：[green]未命中规则；$tempNote$gate"

                    else -> {
                        val kind = if (hit.preset) "内置默认" else "手动规则"
                        val allowedNote = if (tempAllowed != null)
                            "[yellow]；但已临时放行（未持久化，重启或 /iprange reload 后失效）"
                        else ""
                        "[white]IP [yellow]$ipText[]：[red]命中 ${hit.cidr}[gray]（$kind，剩余 ${formatLeft(hit.until)}，原因：${hit.reason}）$allowedNote$gate"
                    }
                }
                reply(text.asPlaceHoldString())
            }

            "reload", "重载" -> {
                val configError = runCatching { ConfigBuilder.reloadFile() }.exceptionOrNull()
                if (configError != null) returnReply(
                    ("[red]配置文件解析失败，已保留原配置、本次未重载：${configError.message}").asPlaceHoldString()
                )
                runtimeEnabled = runtimeOverride ?: enabled
                val clearedTemp = tempAllowRules.size
                if (clearedTemp > 0) logger.info("[IP段封禁] reload 清理临时放行 $clearedTemp 条（重启/reload 后失效是临时放行的既定语义）")
                tempAllowRules = emptyList()
                loadJob?.cancel()
                loadJob = null
                loading = true
                loadAttempt = 0
                var loaded: LoadResult? = null
                var failure: String? = null
                for (attempt in 1..3) {
                    try {
                        loaded = stateMutex.withLock { loadManualRules() }
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        failure = t.message ?: t.javaClass.simpleName
                        if (attempt < 3) delay(500)
                    }
                }
                if (loaded == null) {
                    lastLoadError = failure
                    loading = false
                    loadAttempt = LOAD_ATTEMPT_LOADING_LIMIT
                    // 失败时保留上一次成功快照（不清空手动规则），并启动单一退避重试任务
                    loadJob = launch(Dispatchers.IO) { loadSeries(2000L) }
                } else {
                    lastLoadError = null
                    loading = false
                    loadAttempt = 0
                }
                // 重载后统一按当前有效状态重判在线玩家（内置段 + 手动段、开关与内网豁免一致）
                rejudgeOnlinePlayers()
                val tempNote = if (clearedTemp > 0) "已清理 $clearedTemp 条临时放行；" else ""
                if (loaded == null) {
                    reply(
                        ("[yellow]配置已重载：内置默认 ${presetRules.size} 条，启用=$runtimeEnabled；$tempNote" +
                                "手动规则加载失败（${failure ?: "未知错误"}），仍沿用上一次成功快照，后台重试中。").asPlaceHoldString()
                    )
                } else {
                    reply(
                        ("[green]配置已重载：内置默认 ${presetRules.size} 条，手动 ${loaded.count} 条，启用=$runtimeEnabled；$tempNote")
                            .asPlaceHoldString()
                    )
                }
            }

            "on", "开" -> {
                runtimeOverride = true
                runtimeEnabled = true
                reply(
                    ("[green]IP 段封禁已启用（运行期，重启后回到配置值 $enabled）；只影响后续连接，" +
                            "不会立即踢出当前在线玩家（如需立即重判请 /iprange reload）。").asPlaceHoldString()
                )
            }

            "off", "关" -> {
                runtimeOverride = false
                runtimeEnabled = false
                reply(
                    ("[yellow]IP 段封禁已停用（运行期，重启后回到配置值 $enabled）；" +
                            "内置默认段与手动段会一起停止拦截（已在线玩家不受影响）；" +
                            "只想放行单个网段时优先用 /iprange remove <cidr> temp，避免连内置反刷段一起停。").asPlaceHoldString()
                )
            }

            else -> replyUsage()
        }
    }
}
