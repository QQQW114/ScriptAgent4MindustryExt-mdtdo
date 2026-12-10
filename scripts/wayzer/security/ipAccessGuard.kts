@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化（MdtSettings 键值存储）")

package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreLibrary.lib.PermissionApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import wayzer.lib.ConnectAsyncEvent
import wayzer.lib.MdtStorage
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// IP 准入风控：把“机房 / 数据中心 / 云厂商 / VPN 服务商 / Tor 出口”的 IP 段挡在连接握手阶段。
//
// 实现要点：
// - 判定数据是纯 CIDR 清单（datacenter / vpn / tor 三份），启动时异步加载成排序区间表；
//   握手热路径只做内存二分，不读库、不联网，避免拖慢 ConnectPacket 处理。
// - 命中后通过 ConnectAsyncEvent.reject() 让 module.kts 调用 con.kick()，玩家不会进服。
// - 数据文件默认从公开镜像下载（X4BNet 机房/VPN 段、Tor 出口列表），下载失败沿用旧文件；
//   文件缺失时功能 fail-open（不拦截）并在状态里明确提示，避免误以为已生效。
// - 白名单（单 IP / CIDR）保存在 MdtSettings，用于误判兜底；白名单优先于判定。
// - 只处理 IPv4；IPv6 与 steam:* 地址不参与判定。

name = "IP准入风控（拒绝机房/VPN/Tor）"

// ---------- 配置（SA 脚本配置键 wayzer.security.ipAccessGuard.*） ----------

private val enabled by config.key(true, "是否启用 IP 准入（命中机房/VPN/Tor 时拒绝入服）")
private val mode by config.key("reject", "策略：reject=拒绝入服；log=只记录不拦截（用于灰度观察）")
private val blockDatacenter by config.key(true, "是否拦截机房/数据中心/云厂商 IP")
private val blockVpn by config.key(true, "是否拦截已知 VPN/代理服务商 IP 段")
private val blockTor by config.key(true, "是否拦截 Tor 出口")
private val blockCloudflare by config.key(true, "是否拦截 Cloudflare 官方网段（WARP/Workers 等代理常见出口，属云厂商）")
private val ignoreLocalIp by config.key(true, "忽略本地/内网/steam 地址")

private val autoUpdate by config.key(true, "启动时数据缺失或过期是否自动下载")
private val updateIntervalHours by config.key(24L, "数据自动更新间隔(小时)")
private val proxyEnabled by config.key(false, "下载数据时是否走本机代理")
private val proxyHost by config.key("127.0.0.1", "下载数据用的代理地址")
private val proxyPort by config.key(7890, "下载数据用的代理端口")
private val proxyType by config.key("HTTP", "下载数据用的代理类型：HTTP 或 SOCKS")

// ---------- 常量 ----------

private val IPACCESS_PERMISSION = "wayzer.admin.ipAccessGuard"
private val WHITELIST_KEY = "security.ipAccess.whitelist"
private val ENABLED_KEY = "security.ipAccess.enabled"
private val MODE_KEY = "security.ipAccess.mode"
private val DATA_DIR_NAME = "ipaccess"
private val FILE_DATACENTER = "datacenter-v4.txt"
private val FILE_VPN = "vpn-v4.txt"
private val FILE_TOR = "tor-v4.txt"
private val FILE_CLOUDFLARE = "cloudflare-v4.txt"

// 数据源优先级：先 jsDelivr（国内通常可达），再 GitHub raw 兜底。
private val DATACENTER_URLS = listOf(
    "https://cdn.jsdelivr.net/gh/X4BNet/lists_vpn@main/output/datacenter/ipv4.txt",
    "https://raw.githubusercontent.com/X4BNet/lists_vpn/main/output/datacenter/ipv4.txt",
)
private val VPN_URLS = listOf(
    "https://cdn.jsdelivr.net/gh/X4BNet/lists_vpn@main/output/vpn/ipv4.txt",
    "https://raw.githubusercontent.com/X4BNet/lists_vpn/main/output/vpn/ipv4.txt",
)
private val TOR_URLS = listOf(
    "https://raw.githubusercontent.com/SecOps-Institute/Tor-IP-Addresses/master/tor-exit-nodes.lst",
    "https://www.dan.me.uk/torlist/?exit",
)
private val CLOUDFLARE_URLS = listOf(
    "https://www.cloudflare.com/ips-v4",
)

private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private val IPV4_REGEX = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")
private val LOCK = Any()

// ---------- 运行态 ----------

@Volatile
private var runtimeEnabled = true

@Volatile
private var runtimeMode = "reject"

@Volatile
private var currentDb: AccessDb? = null

@Volatile
private var loadState: String = "未加载"

private val whitelist = ArrayList<WhitelistEntry>()
private var whitelistLoaded = false
private var lastLoadAt = 0L
private var lastUpdateAt = 0L

private var sessionRejected = 0
private var sessionLogged = 0
private val sessionHits = linkedMapOf<String, Int>()
private val lastHitLogAt = HashMap<String, Long>()

// ---------- IPv4 工具 ----------

private fun ipv4ToLong(raw: String): Long? {
    val parts = raw.trim().split('.')
    if (parts.size != 4) return null
    var value = 0L
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return null
        if (part.any { it !in '0'..'9' }) return null
        val octet = part.toIntOrNull() ?: return null
        if (octet !in 0..255) return null
        value = (value shl 8) or octet.toLong()
    }
    return value
}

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

// 从连接地址里取第一个 IPv4；纯 IPv6 / steam:* 返回 null（不参与判定）。
private fun ipv4Of(raw: String?): String? =
    raw?.let { IPV4_REGEX.find(it)?.value }?.takeIf { ipv4ToLong(it) != null }

// ---------- CIDR 解析与区间表 ----------

private fun parseCidrToken(raw: String): LongArray? {
    val text = raw.substringBefore('#').substringBefore('|').trim()
    if (text.isEmpty()) return null
    val slash = text.indexOf('/')
    val ipPart = if (slash >= 0) text.substring(0, slash).trim() else text
    val prefix = if (slash >= 0) text.substring(slash + 1).trim().toIntOrNull() ?: return null else 32
    if (prefix !in 0..32) return null
    val base = ipv4ToLong(ipPart) ?: return null
    val mask = if (prefix == 0) 0L else (0xFFFF_FFFFL shl (32 - prefix)) and 0xFFFF_FFFFL
    val start = base and mask
    val end = start or (mask.inv() and 0xFFFF_FFFFL)
    return longArrayOf(start, end)
}

// 只读内存结构：按起点排序、去重叠后的闭区间表。
private class RangeTable(private val starts: LongArray, private val ends: LongArray) {
    val size: Int get() = starts.size

    fun contains(value: Long): Boolean {
        var lo = 0
        var hi = starts.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                value < starts[mid] -> hi = mid - 1
                value > ends[mid] -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    companion object {
        fun from(ranges: List<LongArray>): RangeTable? {
            if (ranges.isEmpty()) return null
            val sorted = ranges.sortedWith(compareBy({ it[0] }, { it[1] }))
            val starts = ArrayList<Long>(sorted.size)
            val ends = ArrayList<Long>(sorted.size)
            var curStart = sorted[0][0]
            var curEnd = sorted[0][1]
            for (i in 1 until sorted.size) {
                val s = sorted[i][0]
                val e = sorted[i][1]
                if (s <= curEnd + 1) {
                    if (e > curEnd) curEnd = e
                } else {
                    starts.add(curStart)
                    ends.add(curEnd)
                    curStart = s
                    curEnd = e
                }
            }
            starts.add(curStart)
            ends.add(curEnd)
            return RangeTable(starts.toLongArray(), ends.toLongArray())
        }
    }
}

private class AccessDb(
    private val datacenter: RangeTable?,
    private val vpn: RangeTable?,
    private val tor: RangeTable?,
    private val cloudflare: RangeTable?,
) {
    val datacenterCount: Int get() = datacenter?.size ?: 0
    val vpnCount: Int get() = vpn?.size ?: 0
    val torCount: Int get() = tor?.size ?: 0
    val cloudflareCount: Int get() = cloudflare?.size ?: 0

    fun classify(ip: Long): String? {
        if (blockDatacenter && datacenter?.contains(ip) == true) return "机房/数据中心"
        if (blockCloudflare && cloudflare?.contains(ip) == true) return "Cloudflare 云网络"
        if (blockVpn && vpn?.contains(ip) == true) return "VPN/代理"
        if (blockTor && tor?.contains(ip) == true) return "Tor 出口"
        return null
    }
}

private class WhitelistEntry(
    val display: String,
    val start: Long,
    val end: Long,
    val comment: String,
) {
    fun match(ip: Long): Boolean = ip in start..end
}

// ---------- 数据目录与读取 ----------

private fun dataDir(): File =
    dataDirectory.child("scripts").child("data").child(DATA_DIR_NAME).file()

private fun dataFile(name: String): File = File(dataDir(), name)

private fun readTable(file: File, minEntries: Int): RangeTable? {
    if (!file.isFile || file.length() < 64L) return null
    val ranges = ArrayList<LongArray>()
    runCatching {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                parseCidrToken(line)?.let { ranges.add(it) }
            }
        }
    }.onFailure { logger.warning("[IP准入] 读取 ${file.name} 失败：${it.message}") }
    if (ranges.size < minEntries) return null
    return RangeTable.from(ranges)
}

private fun loadDb() {
    val dc = readTable(dataFile(FILE_DATACENTER), 1000)
    val vp = readTable(dataFile(FILE_VPN), 1000)
    val to = readTable(dataFile(FILE_TOR), 10)
    val cf = readTable(dataFile(FILE_CLOUDFLARE), 5)
    if (dc == null && vp == null && to == null && cf == null) {
        currentDb = null
        loadState = "数据缺失（未生效）"
        logger.warning("[IP准入] 四份数据均未加载，拦截不会生效。请执行 /ipaccess update 或放入 ${dataDir().path}")
        return
    }
    currentDb = AccessDb(dc, vp, to, cf)
    lastLoadAt = System.currentTimeMillis()
    loadState = "已加载"
    logger.info(
        "[IP准入] 数据已加载：机房=${dc?.size ?: 0} 段，VPN=${vp?.size ?: 0} 段，Tor=${to?.size ?: 0} 段，Cloudflare=${cf?.size ?: 0} 段"
    )
}

// ---------- 白名单 ----------

private fun parseWhitelistEntry(raw: String, comment: String): WhitelistEntry? {
    val range = parseCidrToken(raw) ?: return null
    val display = raw.trim().substringBefore('#').substringBefore('|').trim()
    return WhitelistEntry(display, range[0], range[1], comment)
}

private fun loadWhitelist(): Boolean {
    val raw = try {
        MdtStorage.getSetting(WHITELIST_KEY)
    } catch (e: Exception) {
        // 冷启动早期数据库 Provider 可能还没注册，返回 false 让调用方重试。
        logger.warning("[IP准入] 白名单读取失败（数据库可能未就绪）：${e.message}")
        return false
    }
    val parsed = ArrayList<WhitelistEntry>()
    raw?.lineSequence()?.forEach { line ->
        val text = line.trim()
        if (text.isEmpty()) return@forEach
        val display = text.substringBefore('|').trim()
        val comment = text.substringAfter('|', "").trim()
        parseWhitelistEntry(display, comment)?.let { parsed.add(it) }
    }
    synchronized(LOCK) {
        whitelist.clear()
        whitelist.addAll(parsed)
        whitelistLoaded = true
    }
    logger.info("[IP准入] 白名单已加载：${parsed.size} 条")
    return true
}

private fun saveWhitelist() {
    val text = synchronized(LOCK) {
        whitelist.joinToString("\n") { entry ->
            if (entry.comment.isEmpty()) entry.display else "${entry.display}|${entry.comment}"
        }
    }
    runCatching { MdtStorage.setSetting(WHITELIST_KEY, text.ifEmpty { null }) }
        .onFailure { logger.warning("[IP准入] 白名单落库失败：${it.message}") }
}

private fun isWhitelisted(ip: Long): Boolean = synchronized(LOCK) {
    whitelist.any { it.match(ip) }
}

// ---------- 数据下载 ----------

private fun normalizedProxyType(): Proxy.Type =
    when (proxyType.trim().uppercase()) {
        "SOCKS", "SOCKS5" -> Proxy.Type.SOCKS
        else -> Proxy.Type.HTTP
    }

private fun downloadText(url: String): String {
    val conn = if (proxyEnabled) {
        URL(url).openConnection(Proxy(normalizedProxyType(), InetSocketAddress(proxyHost, proxyPort)))
    } else {
        URL(url).openConnection()
    }
    conn.connectTimeout = 10_000
    conn.readTimeout = 60_000
    conn.setRequestProperty("User-Agent", "MdtIpAccessGuard/1.0")
    return conn.getInputStream().use { input -> input.readBytes().toString(Charsets.UTF_8) }
}

private fun countCidrLines(text: String): Int {
    var count = 0
    text.lineSequence().forEach { line ->
        if (parseCidrToken(line) != null) count++
    }
    return count
}

private fun saveAtomically(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeText(text, Charsets.UTF_8)
    Files.move(
        tmp.toPath(),
        file.toPath(),
        StandardCopyOption.REPLACE_EXISTING,
    )
}

private class UpdateSpec(
    val label: String,
    val file: File,
    val urls: List<String>,
    val minEntries: Int,
)

private fun updateSpecs(): List<UpdateSpec> = listOf(
    UpdateSpec("机房/数据中心", dataFile(FILE_DATACENTER), DATACENTER_URLS, 1000),
    UpdateSpec("VPN/代理", dataFile(FILE_VPN), VPN_URLS, 1000),
    UpdateSpec("Tor 出口", dataFile(FILE_TOR), TOR_URLS, 10),
    UpdateSpec("Cloudflare", dataFile(FILE_CLOUDFLARE), CLOUDFLARE_URLS, 5),
)

private fun updateOne(spec: UpdateSpec): Boolean {
    for (url in spec.urls) {
        try {
            val text = downloadText(url)
            val count = countCidrLines(text)
            if (count < spec.minEntries) {
                logger.warning("[IP准入] ${spec.label} 数据量异常（$count 条），放弃 $url")
                continue
            }
            saveAtomically(spec.file, text)
            logger.info("[IP准入] 已更新 ${spec.label}：$count 条（$url）")
            return true
        } catch (e: Exception) {
            logger.warning("[IP准入] 下载 ${spec.label} 失败 $url：${e.message}")
        }
    }
    return false
}

private fun updateAll(): Pair<Int, Int> {
    var ok = 0
    var fail = 0
    for (spec in updateSpecs()) {
        if (updateOne(spec)) ok++ else fail++
    }
    if (ok > 0) {
        lastUpdateAt = System.currentTimeMillis()
        loadDb()
    }
    return ok to fail
}

private fun shouldUpdate(file: File): Boolean {
    if (!file.isFile || file.length() < 64L) return true
    val age = System.currentTimeMillis() - file.lastModified()
    return age > updateIntervalHours * 3_600_000L
}

// ---------- 展示辅助 ----------

private fun formatTime(epochMillis: Long): String =
    if (epochMillis <= 0L) "从未"
    else Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(TIME_FORMAT)

private fun currentMode(): String = runtimeMode.trim().lowercase().let { if (it == "log") "log" else "reject" }

fun isIpAccessGuardEnabled(): Boolean = runtimeEnabled

fun currentIpAccessGuardMode(): String = currentMode()

fun setIpAccessGuardEnabled(value: Boolean, operator: String? = null): Boolean {
    runtimeEnabled = value
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(ENABLED_KEY, value.toString()) }
            .onFailure { logger.warning("[IP准入] 持久化开关失败：${it.message}") }
    }
    val who = operator?.takeIf { it.isNotBlank() } ?: "系统"
    logger.info("[IP准入] 开关已由 $who 设为 ${if (value) "开启" else "关闭"}（已持久化）")
    return value
}

fun setIpAccessGuardMode(value: String, operator: String? = null): String {
    val fixed = if (value.trim().lowercase() == "log") "log" else "reject"
    runtimeMode = fixed
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setSetting(MODE_KEY, fixed) }
            .onFailure { logger.warning("[IP准入] 持久化策略失败：${it.message}") }
    }
    val who = operator?.takeIf { it.isNotBlank() } ?: "系统"
    logger.info("[IP准入] 策略已由 $who 切换为 $fixed（已持久化）")
    return fixed
}

private fun loadPersistedFlags() {
    runCatching {
        MdtStorage.getSetting(ENABLED_KEY)?.trim()?.toBooleanStrictOrNull()?.let { runtimeEnabled = it }
        MdtStorage.getSetting(MODE_KEY)?.trim()?.lowercase()?.let {
            if (it == "log" || it == "reject") runtimeMode = it
        }
    }.onFailure {
        logger.warning("[IP准入] 读取持久化开关失败：${it.message}")
    }
}

private fun parseIpAccessToggle(text: String?): Boolean? = when (text?.trim()?.lowercase()) {
    "on", "true", "1", "open", "enable", "开启", "开" -> true
    "off", "false", "0", "close", "disable", "关闭", "关" -> false
    else -> null
}

private fun recordHit(label: String, ip: String, rejected: Boolean) {
    synchronized(LOCK) {
        sessionHits[label] = (sessionHits[label] ?: 0) + 1
        if (rejected) sessionRejected++ else sessionLogged++
        val now = System.currentTimeMillis()
        val last = lastHitLogAt[ip]
        val shouldLog = last == null || now - last >= 60_000L
        if (shouldLog) {
            lastHitLogAt[ip] = now
            if (lastHitLogAt.size > 2048) {
                lastHitLogAt.entries.removeAll { now - it.value > 120_000L }
            }
        }
        if (shouldLog) {
            logger.warning(
                "[IP准入] ${if (rejected) "拒绝" else "命中(log)"} $ip（$label）"
            )
        }
    }
}

private fun statusText(): String {
    val db = currentDb
    val wl = synchronized(LOCK) { whitelist.size }
    val hits = synchronized(LOCK) { sessionHits.entries.joinToString("、") { "${it.key}=${it.value}" } }
    val dataDirPath = dataDir().path
    val fileInfo = listOf(FILE_DATACENTER, FILE_VPN, FILE_TOR, FILE_CLOUDFLARE).joinToString("\n") { name ->
        val f = dataFile(name)
        val state = if (f.isFile) "${f.length()} B，修改于 ${formatTime(f.lastModified())}" else "缺失"
        "|  [white]$name：[yellow]$state"
    }
    return """
        |[cyan]IP 准入风控（机房/VPN/Tor）
        |[white]启用：[yellow]${if (runtimeEnabled) "是" else "否"}[white]  策略：[yellow]${currentMode()}[white]  数据：[yellow]${loadState}
        |[white]机房/数据中心：[yellow]${db?.datacenterCount ?: 0}[white] 段  VPN/代理：[yellow]${db?.vpnCount ?: 0}[white] 段  Tor：[yellow]${db?.torCount ?: 0}[white] 段  Cloudflare：[yellow]${db?.cloudflareCount ?: 0}[white] 段
        |[white]开关：数据中心=[yellow]$blockDatacenter[white] VPN=[yellow]$blockVpn[white] Tor=[yellow]$blockTor[white] Cloudflare=[yellow]$blockCloudflare
        |[white]白名单：[yellow]$wl[white] 条  上次加载：[yellow]${formatTime(lastLoadAt)}[white]  上次更新：[yellow]${formatTime(lastUpdateAt)}
        |[white]本次启用以来：拒绝 [yellow]$sessionRejected[white] 次，log 命中 [yellow]$sessionLogged[white] 次（$hits）
        |[white]数据目录：[yellow]$dataDirPath
        $fileInfo
        |[gray]边界：只拦 IPv4；IPv6 与 steam:* 不参与。命中判定为“机房/VPN/Tor 的 IP 段”，
        |[gray]不是逐个连接的行为分析；住宅代理、家宽 VPN 不在覆盖范围内。
    """.trimMargin()
}

private fun usageText(): String =
    "[red]用法：/ipaccess <status|check <ip>|reload|update [类别]|mode log|reject|on|off|toggle|allow <ip/cidr> [备注]|deny <ip/cidr>|whitelist>"

// ---------- 握手拦截 ----------

listenTo<ConnectAsyncEvent>(Event.Priority.Intercept) {
    if (!runtimeEnabled) return@listenTo
    val ipText = ipv4Of(con.address) ?: return@listenTo
    if (ignoreLocalIp && isLocalOrPrivateIp(ipText)) return@listenTo
    val ip = ipv4ToLong(ipText) ?: return@listenTo
    if (isWhitelisted(ip)) return@listenTo
    val db = currentDb ?: return@listenTo
    val label = db.classify(ip) ?: return@listenTo

    if (currentMode() == "log") {
        recordHit(label, ipText, rejected = false)
        return@listenTo
    }
    recordHit(label, ipText, rejected = true)
    reject("检测到$label 网络，无法进入服务器。如为误判请联系管理员。")
}

// ---------- 指令 ----------

command("ipaccess", "管理指令：IP 准入风控（拒绝机房/数据中心/VPN/Tor 出口）") {
    usage = "[status|check <ip>|reload|update [类别]|mode log|reject|on|off|toggle|allow <ip/cidr> [备注]|deny <ip/cidr>|whitelist]"
    aliases = listOf("ip准入", "机房拦截", "ipaccessguard")
    permission = IPACCESS_PERMISSION
    body {
        when (arg.getOrNull(0)?.trim()?.lowercase()) {
            null, "", "status", "状态" -> reply(statusText().with())

            "check", "检查" -> {
                val raw = arg.getOrNull(1)?.trim()
                if (raw.isNullOrEmpty()) returnReply("[red]用法：/ipaccess check <ip>".with())
                val ip = ipv4ToLong(ipv4Of(raw) ?: raw)
                if (ip == null) returnReply("[red]不是合法 IPv4：$raw（本功能只判定 IPv4）".with())
                val ipText = ipv4Of(raw) ?: raw
                val db = currentDb
                val label = db?.classify(ip)
                val whitelisted = isWhitelisted(ip)
                reply(
                    ("[white]IP [yellow]$ipText[]：白名单=[${if (whitelisted) "[green]是" else "[gray]否"}[white]]，" +
                            "判定=[${if (label != null) "[red]$label" else "[green]不拦截"}[white]]" +
                            "[gray]（数据：${loadState}）").with()
                )
                if (whitelisted) reply("[gray]白名单优先于判定，该 IP 不会被拦截。".with())
            }

            "reload", "重载", "加载" -> {
                withContext(Dispatchers.IO) {
                    loadDb()
                    loadWhitelist()
                }
                reply("[green]已重新加载：$loadState；白名单 ${synchronized(LOCK) { whitelist.size }} 条。".with())
            }

            "update", "更新" -> {
                val target = arg.getOrNull(1)?.trim()?.lowercase()
                val notify = player
                reply("[yellow]开始更新 IP 准入数据（后台进行，完成后会通知/记日志）……".with())
                launch(Dispatchers.IO) {
                    val result = runCatching {
                        val specs = updateSpecs()
                        if (target.isNullOrEmpty() || target == "all" || target == "全部") updateAll()
                        else {
                            val spec = specs.firstOrNull {
                                it.label.contains(target) || it.file.name.contains(target, ignoreCase = true) ||
                                        (target.startsWith("dc") && it.file.name == FILE_DATACENTER) ||
                                        (target.startsWith("vpn") && it.file.name == FILE_VPN) ||
                                        (target.startsWith("tor") && it.file.name == FILE_TOR) ||
                                        ((target.startsWith("cf") || target.startsWith("cloud")) && it.file.name == FILE_CLOUDFLARE)
                            }
                            if (spec == null) 0 to 0
                            else {
                                val ok = if (updateOne(spec)) 1 else 0
                                if (ok > 0) {
                                    lastUpdateAt = System.currentTimeMillis()
                                    loadDb()
                                }
                                ok to (1 - ok)
                            }
                        }
                    }.getOrElse {
                        logger.warning("[IP准入] 更新异常：${it.message}")
                        -1 to -1
                    }
                    val text = when {
                        result.first < 0 -> "[red]更新异常，详见控制台日志。"
                        result.first == 0 && result.second == 0 -> "[red]未找到要更新的类别。"
                        else -> "[green]更新完成：成功 ${result.first} 份，失败 ${result.second} 份；$loadState"
                    }
                    notify?.sendMessage(text.with())
                    logger.info("[IP准入] $text")
                }
            }

            "mode", "策略" -> {
                val value = arg.getOrNull(1)?.trim()?.lowercase()
                if (value != "log" && value != "reject") {
                    returnReply("[yellow]当前策略：${currentMode()}。用法：/ipaccess mode log|reject".with())
                }
                setIpAccessGuardMode(value, player?.name ?: "控制台")
                reply(
                    (if (value == "log") "[yellow]已切换为 log：只记录命中，不拦截（已持久化）。"
                    else "[green]已切换为 reject：命中即拒绝入服（已持久化）。").with()
                )
            }

            "on", "enable", "开启" -> {
                setIpAccessGuardEnabled(true, player?.name ?: "控制台")
                reply("[green]IP 准入风控已开启（已持久化，当前策略：${currentMode()}）。".with())
            }

            "off", "disable", "关闭" -> {
                setIpAccessGuardEnabled(false, player?.name ?: "控制台")
                reply("[yellow]IP 准入风控已关闭（已持久化）。".with())
            }

            "toggle", "切换" -> {
                val next = setIpAccessGuardEnabled(!runtimeEnabled, player?.name ?: "控制台")
                reply(
                    (if (next) "[green]IP 准入风控已开启（已持久化，当前策略：${currentMode()}）。"
                    else "[yellow]IP 准入风控已关闭（已持久化）。").with()
                )
            }

            "allow", "add", "白名单添加" -> {
                val raw = arg.getOrNull(1)?.trim()
                if (raw.isNullOrEmpty()) returnReply(usageText().with())
                val comment = arg.drop(2).joinToString(" ").trim().take(120)
                val entry = parseWhitelistEntry(raw, comment)
                    ?: returnReply("[red]不是合法 IP/CIDR：$raw".with())
                var added = false
                var size = 0
                synchronized(LOCK) {
                    if (whitelist.none { it.display == entry.display }) {
                        whitelist.add(entry)
                        added = true
                    }
                    size = whitelist.size
                }
                if (!added) returnReply("[yellow]白名单已存在：${entry.display}".with())
                launch(Dispatchers.IO) { saveWhitelist() }
                reply("[green]已加入白名单：${entry.display}${if (comment.isEmpty()) "" else "（$comment）"}[gray]（共 $size 条）".with())
            }

            "deny", "remove", "白名单移除" -> {
                val raw = arg.getOrNull(1)?.trim()
                if (raw.isNullOrEmpty()) returnReply("[red]用法：/ipaccess deny <ip/cidr>".with())
                val target = parseWhitelistEntry(raw, "")
                var removed: WhitelistEntry? = null
                var size = 0
                synchronized(LOCK) {
                    if (target != null) {
                        removed = whitelist.firstOrNull { it.display == target.display }?.also { whitelist.remove(it) }
                    }
                    size = whitelist.size
                }
                if (removed == null) returnReply("[yellow]白名单中没有：$raw".with())
                launch(Dispatchers.IO) { saveWhitelist() }
                reply("[green]已移除白名单：${removed!!.display}[gray]（共 $size 条）".with())
            }

            "whitelist", "白名单", "list" -> {
                val snapshot = synchronized(LOCK) { whitelist.toList() }
                reply("[cyan]IP 准入白名单：共 ${snapshot.size} 条（${if (whitelistLoaded) "已加载" else "加载中"}）".with())
                snapshot.forEachIndexed { index, entry ->
                    val comment = if (entry.comment.isEmpty()) "" else "（${entry.comment}）"
                    reply("[white]${(index + 1).toString().padStart(2)}. [green]${entry.display}[gray]$comment".with())
                }
                if (snapshot.isEmpty()) reply("[gray]暂无条目。用 /ipaccess allow <ip/cidr> [备注] 添加。".with())
            }

            else -> reply(usageText().with())
        }
    }
}

command("ipaccesstoggle", "管理指令：一键开关 IP 准入风控（机房/VPN/Tor 拦截）") {
    usage = "[on|off|toggle|status]"
    aliases = listOf("iptoggle", "ip准入开关", "机房拦截开关")
    permission = IPACCESS_PERMISSION
    body {
        val raw = arg.firstOrNull()?.trim()?.lowercase()
        when (raw) {
            null, "", "toggle", "切换" -> {
                val next = setIpAccessGuardEnabled(!runtimeEnabled, player?.name ?: "控制台")
                reply(
                    (if (next) "[green]IP 准入风控已开启（已持久化，当前策略：${currentMode()}）。"
                    else "[yellow]IP 准入风控已关闭（已持久化）。").with()
                )
            }
            "status", "状态" -> {
                reply(
                    "[cyan]IP 准入风控：${if (runtimeEnabled) "[green]开启" else "[red]关闭"}[white]  策略：[yellow]${currentMode()}[white]  数据：[yellow]$loadState".with()
                )
            }
            else -> {
                val parsed = parseIpAccessToggle(raw)
                    ?: returnReply("[red]用法：/ipaccesstoggle [on|off|toggle|status]".with())
                setIpAccessGuardEnabled(parsed, player?.name ?: "控制台")
                reply(
                    (if (parsed) "[green]IP 准入风控已开启（已持久化，当前策略：${currentMode()}）。"
                    else "[yellow]IP 准入风控已关闭（已持久化）。").with()
                )
            }
        }
    }
}

PermissionApi.registerDefault(IPACCESS_PERMISSION, group = "@admin")

// ---------- 生命周期 ----------

onEnable {
    runtimeEnabled = enabled
    runtimeMode = mode
    loadState = "加载中"
    launch(Dispatchers.IO) {
        runCatching {
            var whitelistReady = false
            for (attempt in 1..30) {
                if (loadWhitelist()) {
                    loadPersistedFlags()
                    whitelistReady = true
                    break
                }
                delay(2_000L)
            }
            if (!whitelistReady) {
                logger.warning("[IP准入] 白名单 60 秒内未能加载（数据库未就绪），可稍后 /ipaccess reload")
            }
            loadDb()
            if (autoUpdate) {
                val need = updateSpecs().filter { shouldUpdate(it.file) }
                if (need.isNotEmpty()) {
                    var ok = 0
                    var fail = 0
                    for (spec in need) {
                        if (updateOne(spec)) ok++ else fail++
                    }
                    if (ok > 0) {
                        lastUpdateAt = System.currentTimeMillis()
                        loadDb()
                    }
                    logger.info("[IP准入] 启动自动更新：成功 $ok 份，失败 $fail 份")
                }
            }
        }.onFailure {
            loadState = "加载失败：${it.message}"
            logger.warning("[IP准入] 初始化失败：${it.message}")
        }
    }
}

onDisable {
    currentDb = null
    loadState = "已卸载"
}
