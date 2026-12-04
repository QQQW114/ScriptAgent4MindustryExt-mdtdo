@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化（MdtSettings 键值存储）")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreLibrary.lib.ConfigBuilder
import coreLibrary.lib.PermissionApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.gen.Groups
import wayzer.lib.ConnectAsyncEvent
import wayzer.lib.MdtStorage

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
 */

name = "IP段封禁（独立插件）"

// ---------- 配置（SA 配置键 wayzer.security.ipRangeBan.*）----------

private val enabled by config.key(true, "是否启用 IP 段封禁")
private val ignoreLocalIp by config.key(true, "忽略本地/内网/steam 地址（方便测试）")
private val defaultMinutes by config.key(0L, "新增封禁默认时长(分钟)，0=永久")
private val logHits by config.key(true, "拒绝连接时是否写日志")
private val playerMessage by config.key("此IP已被封禁", "玩家侧看到的拒绝/踢出文本（不显示网段/CIDR/剩余时间；可改成“拒绝入服”“拒绝理由”等）")

private val PERMISSION = "wayzer.admin.ipRangeBan"
private val LIST_KEY = "security.ipRangeBan.list"
private val MAX_REASON = 120
private val PRESET_DEFAULT_REASON = "14400000"
private val PRESET_DEFAULT_CIDRS =
    "175.167.129.0/24,175.167.131.0/24,175.167.139.0/24,175.167.145.0/24,175.167.155.0/24"

// ---------- 数据 ----------

private data class PrefixBan(
    val cidr: String,
    val base: Long,
    val maskBits: Int,
    val until: Long,
    val reason: String,
    val preset: Boolean = false,
) {
    fun matches(ip: Long): Boolean {
        val mask = if (maskBits >= 32) 0xFFFFFFFFL else (0xFFFFFFFFL shl (32 - maskBits)) and 0xFFFFFFFFL
        return (ip and mask) == (base and mask)
    }
}

private data class ParsedCidr(val cidr: String, val base: Long, val maskBits: Int) {
    fun matches(ip: Long): Boolean {
        val mask = if (maskBits >= 32) 0xFFFFFFFFL else (0xFFFFFFFFL shl (32 - maskBits)) and 0xFFFFFFFFL
        return (ip and mask) == (base and mask)
    }
}

private val lock = Any()
private var rules: List<PrefixBan> = emptyList()
@Volatile
private var loaded = false
@Volatile
private var runtimeEnabled = true

// /iprange on|off 的运行期覆盖（null=跟随配置）；/iprange reload 不会丢弃它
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

private val ipv4Regex = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")

private fun ipv4Of(raw: String?): String? = raw?.let { ipv4Regex.find(it)?.value }

private fun ipv4ToLong(text: String): Long? {
    val parts = text.trim().split('.')
    if (parts.size != 4) return null
    var value = 0L
    for (part in parts) {
        val n = part.toIntOrNull() ?: return null
        if (n !in 0..255) return null
        value = (value shl 8) or n.toLong()
    }
    return value
}

private fun longToIpv4(value: Long): String =
    "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"

private fun isLocalOrPrivate(ip: Long): Boolean {
    val a = (ip ushr 24) and 0xFF
    val b = (ip ushr 16) and 0xFF
    return a == 10L || a == 127L || (a == 172L && b in 16..31) || (a == 192L && b == 168L) || (a == 169L && b == 254L)
}

/** 解析 `a.b.c.d` 或 `a.b.c.d/前缀`；不带前缀按 /32。允许 /8~/32（再宽等于封全服，直接拒绝）。 */
private fun parseCidr(raw: String): ParsedCidr? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    val slash = text.indexOf('/')
    val ipText = if (slash >= 0) text.substring(0, slash) else text
    val ip = ipv4ToLong(ipv4Of(ipText) ?: ipText) ?: return null
    val bits = if (slash >= 0) (text.substring(slash + 1).toIntOrNull() ?: return null) else 32
    if (bits !in 8..32) return null
    val mask = if (bits >= 32) 0xFFFFFFFFL else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
    val base = ip and mask
    return ParsedCidr("${longToIpv4(base)}/$bits", base, bits)
}

// 解析内置默认封禁列表（逗号/分号/空白分隔；条目非法则跳过）
private fun parsePresetRules(raw: String, reason: String): List<PrefixBan> =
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

private fun applyPresetRules(raw: String, reasonRaw: String) {
    val reason = reasonRaw.replace('|', '/').trim().ifBlank { PRESET_DEFAULT_REASON }.take(MAX_REASON)
    val parsed = parsePresetRules(raw, reason)
    presetRules = parsed
    runCatching {
        val tokens = raw.split(',', ';', '\n', '\r', '\t', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val invalid = tokens.filter { parseCidr(it) == null }
        if (invalid.isNotEmpty())
            logger.warning("[IP段封禁] 内置默认封禁配置中有无法解析的条目，已跳过：${invalid.joinToString(",")}")
        if (parsed.isEmpty()) logger.warning("[IP段封禁] 内置默认封禁列表为空或无法解析：$raw")
        else logger.info("[IP段封禁] 内置默认封禁已刷新：${parsed.size} 条 ${parsed.joinToString(",") { it.cidr }}（原因：$reason）")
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

private fun sanitizeReason(text: String): String =
    text.replace('|', '/').replace('\n', ' ').replace('\r', ' ').trim().take(MAX_REASON).ifBlank { "管理员手动封禁网段" }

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

// ---------- 持久化 ----------

private fun encodeRules(): String = synchronized(lock) {
    rules.joinToString("\n") { "${it.cidr}|${it.until}|${it.reason}" }
}

private fun decodeRules(raw: String?, now: Long): List<PrefixBan> =
    raw.orEmpty().lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { line ->
            val parts = line.split('|')
            if (parts.size < 2) return@mapNotNull null
            val cidr = parts[0].trim()
            val until = parts[1].trim().toLongOrNull() ?: return@mapNotNull null
            if (until <= now) return@mapNotNull null
            val parsed = parseCidr(cidr) ?: return@mapNotNull null
            PrefixBan(
                cidr = parsed.cidr,
                base = parsed.base,
                maskBits = parsed.maskBits,
                until = until,
                reason = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "管理员手动封禁网段",
            )
        }
        .toList()

/** 只在 IO 线程调用：读库并刷新内存表。 */
private fun loadRules() {
    val now = System.currentTimeMillis()
    val raw = MdtStorage.getSetting(LIST_KEY)
    // 与内置默认段重复/被覆盖的手动规则直接丢弃（内置优先，避免列表重复与误删歧义）
    val list = decodeRules(raw, now).filterNot { presetCovering(it.base, it.maskBits) != null }
    synchronized(lock) {
        rules = list
        loaded = true
    }
    // 过期条目 / 被内置覆盖的条目顺手清掉，避免库越积越多
    val rawCount = raw.orEmpty().lineSequence().count { it.isNotBlank() }
    if (list.size != rawCount) saveRules()
}

private fun saveRules() {
    val text = encodeRules()
    runCatching { MdtStorage.setSetting(LIST_KEY, text.ifEmpty { null }) }
        .onFailure { logger.warning("[IP段封禁] 写入数据库失败：${it.message}") }
}

// ---------- 匹配与踢人 ----------

private fun presetHit(ip: Long): PrefixBan? = presetRules.firstOrNull { it.matches(ip) }

// 内置段是否完整覆盖该范围（请求范围等于内置段或被内置段包含；请求范围更宽时不算覆盖）
private fun presetCovering(base: Long, maskBits: Int): PrefixBan? =
    presetRules.firstOrNull { it.maskBits <= maskBits && it.matches(base) }

private fun presetCovering(parsed: ParsedCidr): PrefixBan? = presetCovering(parsed.base, parsed.maskBits)

private fun activeRule(ip: Long): PrefixBan? {
    presetHit(ip)?.let { return it }
    val now = System.currentTimeMillis()
    return synchronized(lock) { rules.firstOrNull { it.until > now && it.matches(ip) } }
}

private fun kickMatching(parsed: ParsedCidr) {
    Groups.player.toList().forEach { player ->
        val ip = ipv4Of(player.con?.address)?.let { ipv4ToLong(it) } ?: return@forEach
        if (parsed.matches(ip)) {
            // 玩家侧只给统一短文案，不暴露网段/CIDR/剩余时间
            player.kick(playerMessage, 0)
        }
    }
}

// 仅用于 /iprange reload：让在线玩家立即按新内置名单重判
private fun kickPresetMatches() {
    val snapshot = presetRules
    if (snapshot.isEmpty()) return
    Groups.player.toList().forEach { player ->
        val ip = ipv4Of(player.con?.address)?.let { ipv4ToLong(it) } ?: return@forEach
        if (snapshot.any { it.matches(ip) }) {
            player.kick(playerMessage, 0)
        }
    }
}

private fun rulesText(): String {
    val now = System.currentTimeMillis()
    val presets = presetRules
    val dynamic = synchronized(lock) { rules.filter { it.until > now } }.sortedBy { it.base }
    if (presets.isEmpty() && dynamic.isEmpty()) return "[green]当前没有网段封禁规则。"
    val lines = ArrayList<String>(presets.size + dynamic.size)
    presets.forEach { rule ->
        lines += "[white]${rule.cidr} [cyan]内置默认[gray] 原因：${rule.reason}[gray]（永久，不可用指令解除）"
    }
    dynamic.forEach { rule ->
        lines += "[white]${rule.cidr} [gray]剩余 ${formatLeft(rule.until)}[]，原因：${rule.reason}"
    }
    return lines.joinToString(
        "\n",
        prefix = "[cyan]网段封禁（共 ${lines.size} 条，其中内置默认 ${presets.size} 条）：\n",
    )
}

// ---------- 生命周期 ----------

onEnable {
    runtimeOverride = null
    runtimeEnabled = enabled
    synchronized(lock) { loaded = false }
    launch(Dispatchers.IO) {
        var retry = 0
        while (true) {
            try {
                loadRules()
                logger.info("[IP段封禁] 已加载内置 ${presetRules.size} 条、数据库 ${synchronized(lock) { rules.size }} 条规则")
                return@launch
            } catch (t: Throwable) {
                retry++
                if (retry >= 30) {
                    logger.warning("[IP段封禁] 数据库不可用，规则未加载：${t.message}")
                    return@launch
                }
                delay(2000)
            }
        }
    }
}

// ---------- 连接期拦截 ----------

listenTo<ConnectAsyncEvent>(Event.Priority.Intercept) {
    if (!runtimeEnabled) return@listenTo
    val ipText = ipv4Of(con.address) ?: return@listenTo
    val ip = ipv4ToLong(ipText) ?: return@listenTo
    if (ignoreLocalIp && isLocalOrPrivate(ip)) return@listenTo

    val hit = activeRule(ip) ?: return@listenTo
    if (logHits) logger.info("[IP段封禁] 拒绝连接 $ipText（命中 ${hit.cidr}，原因：${hit.reason}）")
    // 玩家侧只显示统一短文案（默认“此IP已被封禁”），不显示网段/CIDR/剩余时间；
    // 最终 kick 文案由 module.kts 统一加“拒绝入服: ”前缀
    reject(playerMessage)
}

// ---------- 指令 ----------

PermissionApi.registerDefault(PERMISSION, group = "@admin")

command("iprange", "管理指令：IP 网段封禁（CIDR，连接阶段拒绝）") {
    usage = "[list] | add <ip或cidr> [分钟] [原因] | remove <ip或cidr> | check <ip> | reload | on|off"
    aliases = listOf("封段", "段封", "ip段封禁")
    requirePermission(PERMISSION)
    body {
        when (arg.getOrNull(0)?.trim()?.lowercase()) {
            null, "", "list", "列表" -> reply(rulesText().with())

            "add", "添加", "封" -> {
                val raw = arg.getOrNull(1) ?: returnReply("[red]用法：/iprange add <ip或cidr> [分钟] [原因]".with())
                val parsed = parseCidr(raw)
                    ?: returnReply("[red]不是合法的 IPv4 或 CIDR：$raw（支持 a.b.c.d 或 a.b.c.d/8..32）".with())
                if (!loaded) returnReply("[yellow]网段规则库尚未加载完成（数据库可能未就绪），请稍后再试或执行 /iprange reload。".with())
                val covered = presetCovering(parsed)
                if (covered != null) returnReply(
                    "[yellow]${parsed.cidr} 已被内置默认封禁 ${covered.cidr} 覆盖（已开箱生效），无需重复添加；调整内置段请改配置 wayzer.security.ipRangeBan.presetCidrs 后 /iprange reload。".with()
                )
                val minutes = arg.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0 } ?: defaultMinutes
                val reason = sanitizeReason(arg.drop(if (arg.getOrNull(2)?.toLongOrNull() != null) 3 else 2).joinToString(" "))
                val until = if (minutes <= 0) Long.MAX_VALUE else
                    System.currentTimeMillis() + minutes.coerceIn(1L, 10L * 365 * 24 * 60) * 60_000L

                synchronized(lock) {
                    rules = rules.filterNot { it.cidr == parsed.cidr } + PrefixBan(
                        cidr = parsed.cidr,
                        base = parsed.base,
                        maskBits = parsed.maskBits,
                        until = until,
                        reason = reason,
                    )
                }
                // 落库在命令返回前完成（IO 线程），避免“刚 add 就 reload”时异步写入与重载读库交错丢规则
                withContext(Dispatchers.IO) { saveRules() }

                if (runtimeEnabled) kickMatching(parsed)
                reply("[green]已封禁网段：[white]${parsed.cidr}[green]（${formatLeft(until)}）[gray]原因：$reason".with())
            }

            "remove", "删除", "解封" -> {
                val raw = arg.getOrNull(1) ?: returnReply("[red]用法：/iprange remove <ip或cidr>".with())
                val parsed = parseCidr(raw) ?: returnReply("[red]不是合法的 IPv4 或 CIDR：$raw".with())
                if (!loaded) returnReply("[yellow]网段规则库尚未加载完成（数据库可能未就绪），请稍后再试或执行 /iprange reload。".with())
                val covered = presetCovering(parsed)
                if (covered != null) returnReply(
                    "[yellow]${parsed.cidr} 被内置默认封禁 ${covered.cidr} 覆盖，不能用指令删除；如确需放行请修改配置 wayzer.security.ipRangeBan.presetCidrs 后 /iprange reload。".with()
                )
                val removed = synchronized(lock) {
                    val before = rules.size
                    rules = rules.filterNot { it.cidr == parsed.cidr }
                    rules.size != before
                }
                if (!removed) returnReply("[yellow]没有找到该网段规则：${parsed.cidr}".with())
                withContext(Dispatchers.IO) { saveRules() }
                reply("[green]已解除网段封禁：[white]${parsed.cidr}".with())
            }

            "check", "查询" -> {
                val raw = arg.getOrNull(1) ?: returnReply("[red]用法：/iprange check <ip>".with())
                val ipText = ipv4Of(raw) ?: raw
                val ip = ipv4ToLong(ipText) ?: returnReply("[red]不是合法的 IPv4：$raw".with())
                val hit = activeRule(ip)
                reply(
                    ("[white]IP [yellow]$ipText[]：" +
                            if (hit == null) "[green]未命中任何网段封禁"
                            else "[red]命中 ${hit.cidr}[gray]（${if (hit.preset) "内置默认" else "手动规则"}，剩余 ${formatLeft(hit.until)}，原因：${hit.reason}）").with()
                )
            }

            "reload", "重载" -> {
                ConfigBuilder.reloadFile()
                runtimeEnabled = runtimeOverride ?: enabled
                synchronized(lock) { loaded = false }
                if (runtimeEnabled) kickPresetMatches()
                launch(Dispatchers.IO) {
                    repeat(3) { attempt ->
                        try {
                            loadRules()
                            return@launch
                        } catch (t: Throwable) {
                            if (attempt >= 2) logger.warning("[IP段封禁] 重载数据库规则失败：${t.message}")
                            else delay(2000)
                        }
                    }
                }
                reply("[green]配置已重载：内置默认封禁 ${presetRules.size} 条，启用=$runtimeEnabled；数据库规则后台重新加载。".with())
            }

            "on", "开" -> {
                runtimeOverride = true
                runtimeEnabled = true
                reply("[green]IP 段封禁已启用（运行期，重启后回到配置值 $enabled）。".with())
            }

            "off", "关" -> {
                runtimeOverride = false
                runtimeEnabled = false
                reply("[yellow]IP 段封禁已停用（运行期，重启后回到配置值 $enabled）。".with())
            }

            else -> replyUsage()
        }
    }
}
