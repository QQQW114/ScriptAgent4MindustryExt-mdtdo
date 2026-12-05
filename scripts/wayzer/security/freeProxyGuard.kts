package wayzer.security

import cf.wayzer.scriptAgent.Event
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.asPlaceHoldString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import wayzer.lib.ConnectAsyncEvent
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// 免费代理 IP 封禁：按固定周期从公开免费代理列表拉取 IP，连接握手阶段直接拒绝。
//
// 设计要点：
// - 只做“当前名单”语义：每次刷新成功即整体替换名单，旧 IP 自然放行、新 IP 生效，
//   不写入服务器永久封禁表（bannedIPs），不与 securityGuard 的 IP 封禁记录混用。
// - 握手热路径只做一次内存 HashSet 命中判断，不读库、不联网，不阻塞连接线程。
// - 名单落盘在 scripts/data 下（不入库、不入仓），重启后先恢复上一份名单再按到期时间刷新。
// - 刷新失败或有效 IP 过少时保留上一份名单并告警；全部来源失败不会把名单清空。
// - 只处理 IPv4；IPv6 / steam:* 不参与判定。玩家侧只显示统一短文案。
// - 数据源按“纯文本 / JSON 分页 / HTML 分页”三类解析，默认启用全部内置来源。

name = "免费代理IP封禁（握手拒绝）"

// ---------- 数据源定义 ----------

private enum class SourceKind { PLAIN, GEONODE, PROXYDB, FREEPROXYLIST }

private class SourceDef(
    val id: String,
    val label: String,
    val kind: SourceKind = SourceKind.PLAIN,
    val urls: List<String> = emptyList(),
    val protocols: List<String> = emptyList(),
    val maxPages: Int = 0,
)

private val SOURCE_DEFS = listOf(
    SourceDef(
        "proxifly",
        "Proxifly",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.txt",
            "https://raw.githubusercontent.com/proxifly/free-proxy-list/main/proxies/all/data.txt",
        ),
    ),
    SourceDef(
        "proxyscrape",
        "ProxyScrape",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/proxyscrape/free-proxy-list@main/proxies/all/data.txt",
            "https://raw.githubusercontent.com/proxyscrape/free-proxy-list/main/proxies/all/data.txt",
            "https://api.proxyscrape.com/v4/free-proxy-list/get?request=display_proxies&proxy_format=protocolipport&format=text",
        ),
    ),
    SourceDef(
        "monosans-http",
        "monosans HTTP",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/monosans/proxy-list@main/proxies/http.txt",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/http.txt",
        ),
    ),
    SourceDef(
        "monosans-socks4",
        "monosans SOCKS4",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/monosans/proxy-list@main/proxies/socks4.txt",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks4.txt",
        ),
    ),
    SourceDef(
        "monosans-socks5",
        "monosans SOCKS5",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/monosans/proxy-list@main/proxies/socks5.txt",
            "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
        ),
    ),
    SourceDef(
        "thespeedx-http",
        "TheSpeedX HTTP",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/http.txt",
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/http.txt",
        ),
    ),
    SourceDef(
        "thespeedx-socks4",
        "TheSpeedX SOCKS4",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/socks4.txt",
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks4.txt",
        ),
    ),
    SourceDef(
        "thespeedx-socks5",
        "TheSpeedX SOCKS5",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/socks5.txt",
            "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
        ),
    ),
    SourceDef(
        "shiftytr-http",
        "ShiftyTR HTTP",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/ShiftyTR/Proxy-List@master/http.txt",
            "https://raw.githubusercontent.com/ShiftyTR/Proxy-List/master/http.txt",
        ),
    ),
    SourceDef(
        "shiftytr-socks4",
        "ShiftyTR SOCKS4",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/ShiftyTR/Proxy-List@master/socks4.txt",
            "https://raw.githubusercontent.com/ShiftyTR/Proxy-List/master/socks4.txt",
        ),
    ),
    SourceDef(
        "shiftytr-socks5",
        "ShiftyTR SOCKS5",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/ShiftyTR/Proxy-List@master/socks5.txt",
            "https://raw.githubusercontent.com/ShiftyTR/Proxy-List/master/socks5.txt",
        ),
    ),
    SourceDef(
        "clarketm",
        "clarketm",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/clarketm/proxy-list@master/proxy-list-raw.txt",
            "https://raw.githubusercontent.com/clarketm/proxy-list/master/proxy-list-raw.txt",
        ),
    ),
    SourceDef(
        "hookzof-socks5",
        "hookzof SOCKS5",
        urls = listOf(
            "https://cdn.jsdelivr.net/gh/hookzof/socks5_list@master/proxy.txt",
            "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt",
        ),
    ),
    SourceDef(
        "proxylistdownload-http",
        "proxy-list.download HTTP",
        urls = listOf("https://www.proxy-list.download/api/v1/get?type=http"),
    ),
    SourceDef(
        "proxylistdownload-socks4",
        "proxy-list.download SOCKS4",
        urls = listOf("https://www.proxy-list.download/api/v1/get?type=socks4"),
    ),
    SourceDef(
        "proxylistdownload-socks5",
        "proxy-list.download SOCKS5",
        urls = listOf("https://www.proxy-list.download/api/v1/get?type=socks5"),
    ),
    SourceDef(
        "geonode",
        "Geonode",
        kind = SourceKind.GEONODE,
        maxPages = 15,
    ),
    SourceDef(
        "proxydb",
        "ProxyDB",
        kind = SourceKind.PROXYDB,
        protocols = listOf("http", "https", "socks5"),
        maxPages = 20,
    ),
    SourceDef(
        "freeproxylist",
        "free-proxy-list.net",
        kind = SourceKind.FREEPROXYLIST,
        urls = listOf("https://free-proxy-list.net/"),
    ),
)

private val DEFAULT_SOURCES = SOURCE_DEFS.joinToString(",") { it.id }

// ---------- 配置（SA 配置键 wayzer.security.freeProxyGuard.*）----------

private val enabled by config.key(true, "是否启用免费代理 IP 封禁（连接握手期拒绝）")
private val mode by config.key("reject", "策略：reject=拒绝入服；log=只记录不拦截（用于观察误伤）")
private val refreshHours by config.key(24L, "刷新间隔(小时)，范围 1~720")
private val sources by config.key(
    DEFAULT_SOURCES,
    "启用的数据源 id，逗号分隔；默认全部内置来源，可删减：proxifly、proxyscrape、monosans-http、monosans-socks4、monosans-socks5、thespeedx-http、thespeedx-socks4、thespeedx-socks5、shiftytr-http、shiftytr-socks4、shiftytr-socks5、clarketm、hookzof-socks5、proxylistdownload-http、proxylistdownload-socks4、proxylistdownload-socks5、geonode、proxydb、freeproxylist",
)
private val maxIps by config.key(60000, "合并后的 IP 上限；超出时随机截断并告警")
private val minTotalIps by config.key(200, "本次有效 IP 少于该值时放弃更新，保留上一份名单")
private val minSourceIps by config.key(20, "单个来源有效 IP 少于该值时视为该源异常并跳过")
private val ignoreLocalIp by config.key(true, "忽略本地/内网/steam 地址")
private val logHits by config.key(true, "拒绝连接时写服务端日志（同一 IP 60 秒内只记一次）")
private val playerMessage by config.key(
    "检测到代理网络，无法进入服务器。如为误判请联系管理员。",
    "玩家侧看到的拒绝文本（不显示名单来源与数量）",
)
private val proxyEnabled by config.key(false, "下载名单时是否走本机代理")
private val proxyHost by config.key("127.0.0.1", "下载名单用的代理地址")
private val proxyPort by config.key(7890, "下载名单用的代理端口")
private val proxyType by config.key("HTTP", "下载名单用的代理类型：HTTP 或 SOCKS")

private fun minSourceThreshold(): Int = minSourceIps.coerceAtLeast(1)

private fun minTotalThreshold(): Int = minTotalIps.coerceAtLeast(1)

private fun maxAllowedIps(): Int = maxIps.coerceAtLeast(1)

// ---------- 常量 ----------

private val PERMISSION = "wayzer.admin.freeProxyGuard"
private val DATA_DIR = "freeproxy"
private val DATA_FILE = "active.txt"
private val FILE_HEADER = "# freeproxy-v1"
private val MAX_DOWNLOAD_BYTES = 16 * 1024 * 1024
private val LIST_PAGE_SIZE = 20
private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private val IPV4_REGEX = Regex("""(?<!\d)(\d{1,3}(?:\.\d{1,3}){3})(?!\d)""")
private val JSON_IP_REGEX = Regex("ip\"\\s*:\\s*\"(\\d{1,3}(?:\\.\\d{1,3}){3})\"")
private val PROXYDB_IP_REGEX = Regex("""/(\d{1,3}(?:\.\d{1,3}){3})/\d+#(?:http|https|socks4|socks5)""")
private val FREEPROXYLIST_IP_REGEX = Regex("""<td>\s*(\d{1,3}(?:\.\d{1,3}){3})\s*</td>""", RegexOption.IGNORE_CASE)
private val DEFAULT_PLAYER_MESSAGE = "检测到代理网络，无法进入服务器。如为误判请联系管理员。"
private val USAGE =
    "[red]用法：/proxyguard <status|refresh|list [页码]|check <ip>|on|off|mode log|reject|reload>"

// ---------- 运行状态 ----------

@Volatile
private var runtimeEnabled = true

@Volatile
private var runtimeMode = "reject"

// 握手热路径只读这份快照；刷新成功后整体替换，旧 IP 随之放行
@Volatile
private var activeIps: Set<String> = emptySet()

@Volatile
private var lastUpdatedAt = 0L

@Volatile
private var lastAttemptAt = 0L

@Volatile
private var nextDueAt = 0L

@Volatile
private var refreshing = false

@Volatile
private var lastResultText = "尚未刷新"

@Volatile
private var lastSourceCounts: Map<String, Int> = emptyMap()

private val sessionRejected = AtomicInteger(0)
private val sessionLogged = AtomicInteger(0)
private val hitLogAt = ConcurrentHashMap<String, Long>()
private val refreshMutex = Mutex()

// 手动刷新闸门：在指令线程上原子占用，避免“刚点完 refresh 再点一次”时因
// refreshing 尚未在协程内置位而重复排队执行两次完整下载。
private val manualRefreshGate = AtomicBoolean(false)
private var refreshJob: Job? = null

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

private fun longToIpv4(value: Long): String =
    "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"

private fun canonicalIp(raw: String): String? = ipv4ToLong(raw)?.let { longToIpv4(it) }

// 从连接地址或任意文本里取第一段 IPv4，并规范化为 a.b.c.d
private fun ipv4Of(raw: String?): String? =
    raw?.let { IPV4_REGEX.find(it)?.value }?.let { canonicalIp(it) }

private fun isPrivateIp(ip: String): Boolean {
    val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4) return true
    val a = parts[0]
    val b = parts[1]
    return a == 0 || a == 10 || a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254)
}

// 名单里混入的保留地址直接丢弃，避免把本机/内网/组播地址写进封禁集合
private fun isBlockable(ip: String): Boolean {
    val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
    if (parts.size != 4) return false
    if (isPrivateIp(ip)) return false
    if (parts[0] >= 224) return false
    return true
}

// ---------- 数据目录与文件 ----------

private fun dataDir(): File =
    dataDirectory.child("scripts").child("data").child(DATA_DIR).file()

private fun dataFile(): File = File(dataDir(), DATA_FILE)

private fun formatTime(epochMillis: Long): String =
    if (epochMillis <= 0L) "从未"
    else Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(TIME_FORMAT)

private fun intervalMillis(): Long =
    refreshHours.coerceIn(1L, 720L) * 3_600_000L

private fun retryMillis(): Long =
    minOf(intervalMillis(), 30L * 60_000L).coerceAtLeast(5L * 60_000L)

private fun saveAtomically(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeText(text, Charsets.UTF_8)
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
}

private fun buildFileText(ips: Set<String>, updatedAt: Long, counts: Map<String, Int>): String {
    val sb = StringBuilder()
    sb.append(FILE_HEADER).append('\n')
    sb.append("# updated=").append(updatedAt).append('\n')
    sb.append("# sources=")
        .append(counts.entries.joinToString(",") { "${it.key}:${it.value}" })
        .append('\n')
    ips.sorted().forEach { sb.append(it).append('\n') }
    return sb.toString()
}

// ---------- 下载 ----------

private fun normalizedProxyType(): Proxy.Type =
    when (proxyType.trim().uppercase()) {
        "SOCKS", "SOCKS5" -> Proxy.Type.SOCKS
        else -> Proxy.Type.HTTP
    }

private fun readLimited(input: InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        val take = minOf(n, limit - total)
        if (take <= 0) break
        out.write(buf, 0, take)
        total += take
        if (total >= limit) break
    }
    return out.toByteArray()
}

private fun openConnection(url: String): HttpURLConnection {
    val conn = (if (proxyEnabled) {
        URL(url).openConnection(Proxy(normalizedProxyType(), InetSocketAddress(proxyHost, proxyPort)))
    } else {
        URL(url).openConnection()
    }) as HttpURLConnection
    conn.connectTimeout = 15_000
    conn.readTimeout = 45_000
    conn.setRequestProperty("User-Agent", "MdtFreeProxyGuard/1.0")
    conn.setRequestProperty("Accept", "text/plain,text/html,application/json,*/*")
    return conn
}

// 阻塞 IO 放进可取消的挂起点：取消时从外部断开连接，让 read 立刻抛异常，
// 这样停用/卸载脚本时刷新协程能在毫秒级中止，不会挂住 ScriptAgent 的停止事务。
private suspend fun downloadText(url: String): String {
    val conn = openConnection(url)
    val body = suspendCancellableCoroutine<ByteArray> { cont ->
        cont.invokeOnCancellation { runCatching { conn.disconnect() } }
        try {
            cont.resume(conn.getInputStream().use { readLimited(it, MAX_DOWNLOAD_BYTES) })
        } catch (e: Throwable) {
            cont.resumeWithException(e)
        }
    }
    return body.toString(Charsets.UTF_8)
}

// ---------- 解析 ----------

private fun collectMatches(text: String, regex: Regex): LinkedHashSet<String> {
    val set = LinkedHashSet<String>()
    for (match in regex.findAll(text)) {
        val raw = match.groupValues.find { it.isNotEmpty() && it[0].isDigit() } ?: match.value
        val ip = canonicalIp(raw) ?: continue
        if (isBlockable(ip)) set.add(ip)
    }
    return set
}

private fun parsePlain(text: String): LinkedHashSet<String> = collectMatches(text, IPV4_REGEX)

private fun parseGeonode(text: String): LinkedHashSet<String> = collectMatches(text, JSON_IP_REGEX)

private fun parseProxydb(text: String): LinkedHashSet<String> = collectMatches(text, PROXYDB_IP_REGEX)

private fun parseFreeProxyList(text: String): LinkedHashSet<String> =
    collectMatches(text, FREEPROXYLIST_IP_REGEX)

// ---------- 各来源抓取 ----------

private class FetchResult(
    val ips: LinkedHashSet<String>,
    val error: String?,
)

private suspend fun fetchPlain(spec: SourceDef): FetchResult {
    var lastError: String? = null
    for (url in spec.urls) {
        try {
            val ips = parsePlain(downloadText(url))
            if (ips.size < minSourceThreshold()) {
                lastError = "有效 IP 仅 ${ips.size} 条（低于阈值 ${minSourceThreshold()}）"
                continue
            }
            return FetchResult(ips, null)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            lastError = e.message ?: e.javaClass.simpleName
        }
    }
    return FetchResult(LinkedHashSet(), lastError ?: "下载失败")
}

private suspend fun fetchGeonode(spec: SourceDef): FetchResult {
    val union = LinkedHashSet<String>()
    var lastError: String? = null
    for (page in 1..spec.maxPages) {
        val url = "https://proxylist.geonode.com/api/proxy-list?limit=500&page=$page" +
                "&sort_by=lastChecked&sort_type=desc"
        try {
            val pageIps = parseGeonode(downloadText(url))
            if (pageIps.isEmpty()) break
            union.addAll(pageIps)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            lastError = e.message ?: e.javaClass.simpleName
            break
        }
    }
    if (union.size < minSourceThreshold()) {
        return FetchResult(LinkedHashSet(), lastError ?: "有效 IP 仅 ${union.size} 条（低于阈值 ${minSourceThreshold()}）")
    }
    return FetchResult(union, null)
}

private suspend fun fetchProxydb(spec: SourceDef): FetchResult {
    val union = LinkedHashSet<String>()
    var lastError: String? = null
    for (protocol in spec.protocols) {
        for (page in 0 until spec.maxPages) {
            val offset = page * 30
            val url = "https://proxydb.net/?protocol=$protocol&offset=$offset"
            try {
                val pageIps = parseProxydb(downloadText(url))
                if (pageIps.isEmpty()) break
                union.addAll(pageIps)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e.message ?: e.javaClass.simpleName
                break
            }
        }
    }
    if (union.size < minSourceThreshold()) {
        return FetchResult(LinkedHashSet(), lastError ?: "有效 IP 仅 ${union.size} 条（低于阈值 ${minSourceThreshold()}）")
    }
    return FetchResult(union, null)
}

private suspend fun fetchFreeProxyList(spec: SourceDef): FetchResult {
    val url = spec.urls.firstOrNull() ?: return FetchResult(LinkedHashSet(), "未配置地址")
    return try {
        val ips = parseFreeProxyList(downloadText(url))
        if (ips.size < minSourceThreshold()) {
            FetchResult(LinkedHashSet(), "有效 IP 仅 ${ips.size} 条（低于阈值 ${minSourceThreshold()}）")
        } else {
            FetchResult(ips, null)
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        FetchResult(LinkedHashSet(), e.message ?: e.javaClass.simpleName)
    }
}

private suspend fun fetchSource(spec: SourceDef): FetchResult = when (spec.kind) {
    SourceKind.PLAIN -> fetchPlain(spec)
    SourceKind.GEONODE -> fetchGeonode(spec)
    SourceKind.PROXYDB -> fetchProxydb(spec)
    SourceKind.FREEPROXYLIST -> fetchFreeProxyList(spec)
}

private fun selectedSources(): List<SourceDef> {
    val wanted = sources.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    if (wanted.isEmpty()) return SOURCE_DEFS
    val chosen = SOURCE_DEFS.filter { it.id in wanted }
    if (chosen.isEmpty()) {
        logger.warning("[免费代理封禁] 配置 sources 未匹配任何数据源（$sources），回退为全部默认源")
        return SOURCE_DEFS
    }
    return chosen
}

// ---------- 刷新 ----------

private class RefreshOutcome(
    val ok: Boolean,
    val total: Int,
    val sourcesOk: Int,
    val sourcesFail: Int,
    val message: String,
)

private suspend fun refreshNow(reason: String): RefreshOutcome = refreshMutex.withLock {
    withContext(Dispatchers.IO) {
        refreshing = true
        lastAttemptAt = System.currentTimeMillis()
        try {
            val specs = selectedSources()
            val union = LinkedHashSet<String>()
            val counts = LinkedHashMap<String, Int>()
            var okCount = 0
            var failCount = 0
            val errors = ArrayList<String>()

            for (spec in specs) {
                coroutineContext.ensureActive()
                val result = fetchSource(spec)
                if (result.error != null) {
                    failCount++
                    counts[spec.id] = 0
                    errors += "${spec.label}: ${result.error}"
                    logger.warning("[免费代理封禁] 数据源 ${spec.label} 获取失败：${result.error}")
                } else {
                    okCount++
                    counts[spec.id] = result.ips.size
                    union.addAll(result.ips)
                    logger.info("[免费代理封禁] 数据源 ${spec.label}：${result.ips.size} 条")
                }
            }

            val now = System.currentTimeMillis()
            if (union.size < minTotalThreshold()) {
                val message = "本次仅获取 ${union.size} 个有效 IP（低于 ${minTotalThreshold()}），保留上一份名单"
                logger.warning("[免费代理封禁] $message")
                lastResultText = "$message（${formatTime(now)}）"
                nextDueAt = now + retryMillis()
                return@withContext RefreshOutcome(false, activeIps.size, okCount, failCount, message)
            }

            val finalSet: LinkedHashSet<String> = if (union.size > maxAllowedIps()) {
                logger.warning("[免费代理封禁] 合并后 ${union.size} 条超过上限 ${maxAllowedIps()}，已随机截断")
                LinkedHashSet(union.shuffled().take(maxAllowedIps()))
            } else {
                union
            }

            coroutineContext.ensureActive()
            saveAtomically(dataFile(), buildFileText(finalSet, now, counts))
            activeIps = HashSet(finalSet)
            lastUpdatedAt = now
            lastSourceCounts = counts
            lastResultText = "成功：${finalSet.size} 个 IP（来源 $okCount/${specs.size}）"
            nextDueAt = now + intervalMillis()

            val errorNote = if (errors.isEmpty()) "" else "；失败：${errors.joinToString("；")}"
            logger.info(
                "[免费代理封禁] 刷新完成（$reason）：${finalSet.size} 个 IP，成功 $okCount 个源，失败 $failCount 个源" +
                        "$errorNote；下次 ${formatTime(nextDueAt)}"
            )
            RefreshOutcome(true, finalSet.size, okCount, failCount, lastResultText)
        } finally {
            refreshing = false
        }
    }
}

// ---------- 本地名单恢复 ----------

private fun loadFromDisk() {
    val file = dataFile()
    if (!file.isFile) {
        activeIps = emptySet()
        lastUpdatedAt = 0L
        lastResultText = "本地无名单，等待首次刷新"
        nextDueAt = System.currentTimeMillis()
        return
    }
    try {
        val set = HashSet<String>()
        var updated = file.lastModified()
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                if (line.startsWith("# updated=")) {
                    updated = line.substringAfter('=').trim().toLongOrNull() ?: updated
                    continue
                }
                if (line.startsWith("#")) continue
                val ip = canonicalIp(line) ?: continue
                if (isBlockable(ip)) set.add(ip)
            }
        }
        activeIps = set
        lastUpdatedAt = updated
        lastResultText = "已从本地恢复 ${set.size} 个 IP"
        nextDueAt = if (updated > 0L) updated + intervalMillis() else System.currentTimeMillis()
        logger.info("[免费代理封禁] 本地名单已加载：${set.size} 个 IP，上次更新 ${formatTime(updated)}")
    } catch (e: Exception) {
        activeIps = emptySet()
        lastUpdatedAt = 0L
        lastResultText = "本地名单读取失败：${e.message}"
        nextDueAt = System.currentTimeMillis()
        logger.warning("[免费代理封禁] 本地名单读取失败：${e.message}")
    }
}

// ---------- 命中统计 ----------

private fun recordHit(ip: String, rejected: Boolean) {
    if (rejected) sessionRejected.incrementAndGet() else sessionLogged.incrementAndGet()
    if (!logHits) return
    val now = System.currentTimeMillis()
    val last = hitLogAt[ip]
    if (last != null && now - last < 60_000L) return
    hitLogAt[ip] = now
    if (hitLogAt.size > 4096) {
        hitLogAt.entries.removeIf { now - it.value > 120_000L }
    }
    logger.warning("[免费代理封禁] ${if (rejected) "拒绝" else "命中(log)"} $ip")
}

// ---------- 展示 ----------

private fun normalizeMode(value: String): String =
    if (value.trim().lowercase() == "log") "log" else "reject"

private fun currentMode(): String = normalizeMode(runtimeMode)

private fun kickText(): String =
    playerMessage.replace('\r', ' ').replace('\n', ' ').trim().ifBlank { DEFAULT_PLAYER_MESSAGE }

private fun statusText(): String {
    val set = activeIps
    val enabledText = if (runtimeEnabled) "[green]是" else "[yellow]否"
    val modeText = if (currentMode() == "log") "[yellow]log（只记录）" else "[green]reject（拒绝入服）"
    val dataText = if (set.isEmpty()) "[red]空（未生效）" else "[green]${set.size} 个 IP"
    val sourceText = if (lastSourceCounts.isEmpty()) "尚未刷新"
    else lastSourceCounts.entries.joinToString("、") { "${it.key}=${it.value}" }
    val result = lastResultText.replace('[', '(').replace(']', ')')
    val sizeText = runCatching { dataFile().length() }.getOrDefault(0L)
    return listOf(
        "[cyan]免费代理 IP 封禁（连接握手期拒绝）",
        "[white]启用：$enabledText[white]  模式：$modeText",
        "[white]当前名单：$dataText[white]  刷新间隔：[yellow]${refreshHours.coerceIn(1L, 720L)} 小时",
        "[white]下次刷新：[yellow]${formatTime(nextDueAt)}[white]  状态：[yellow]${if (refreshing) "刷新中" else "空闲"}",
        "[white]上次刷新：[yellow]${formatTime(lastUpdatedAt)}[white]  尝试：[yellow]${formatTime(lastAttemptAt)}",
        "[white]上次结果：[yellow]$result",
        "[white]来源统计：$sourceText",
        "[white]本次启用以来：拒绝 [yellow]${sessionRejected.get()}[white] 次，log 命中 [yellow]${sessionLogged.get()}[white] 次",
        "[white]数据文件：[yellow]${dataFile().path}[gray]（$sizeText 字节）",
        "[gray]名单来自公开免费代理列表，每天整体轮换；只拦 IPv4，不写入服务器永久封禁表。",
    ).joinToString("\n")
}

// ---------- 生命周期 ----------

onEnable {
    runtimeEnabled = enabled
    runtimeMode = normalizeMode(mode)
    refreshJob?.cancel()
    refreshJob = launch(Dispatchers.IO) {
        loadFromDisk()
        while (true) {
            while (true) {
                val wait = nextDueAt - System.currentTimeMillis()
                if (wait <= 0L) break
                delay(minOf(wait, intervalMillis()))
            }
            try {
                refreshNow("定时刷新")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warning("[免费代理封禁] 定时刷新异常：${e.message}")
                lastResultText = "刷新异常：${e.message}"
                nextDueAt = System.currentTimeMillis() + retryMillis()
            }
        }
    }
}

onDisable {
    runtimeEnabled = false
    refreshJob?.cancel()
    refreshJob = null
    refreshing = false
    manualRefreshGate.set(false)
    activeIps = emptySet()
    logger.info("[免费代理封禁] 已停用：中止进行中的刷新，内存名单已清空（磁盘文件保留）")
}

// ---------- 握手拦截 ----------

listenTo<ConnectAsyncEvent>(Event.Priority.Intercept) {
    if (!runtimeEnabled) return@listenTo
    val ip = ipv4Of(con.address) ?: return@listenTo
    if (ignoreLocalIp && isPrivateIp(ip)) return@listenTo
    if (!activeIps.contains(ip)) return@listenTo
    if (currentMode() == "log") {
        recordHit(ip, rejected = false)
        return@listenTo
    }
    recordHit(ip, rejected = true)
    reject(kickText())
}

// ---------- 指令 ----------

PermissionApi.registerDefault(PERMISSION, group = "@admin")

command("proxyguard", "管理指令：免费代理 IP 封禁（每日拉取名单，连接握手期拒绝）") {
    usage = "[status|refresh|list [页码]|check <ip>|on|off|mode log|reject|reload]"
    aliases = listOf("代理封禁", "免费代理", "fpguard", "freeproxy")
    permission = PERMISSION
    body {
        when (arg.getOrNull(0)?.trim()?.lowercase()) {
            null, "", "status", "状态" -> reply(statusText().asPlaceHoldString())

            "refresh", "刷新", "update", "更新" -> {
                if (!manualRefreshGate.compareAndSet(false, true)) {
                    returnReply("[yellow]正在刷新中，请稍后再试。".asPlaceHoldString())
                }
                val notify = player
                reply("[yellow]开始刷新免费代理名单（后台进行，完成后通知）……".asPlaceHoldString())
                launch(Dispatchers.IO) {
                    try {
                        val outcome = try {
                            refreshNow("手动刷新")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.warning("[免费代理封禁] 手动刷新异常：${e.message}")
                            lastResultText = "刷新异常：${e.message}"
                            RefreshOutcome(false, activeIps.size, 0, 0, "刷新异常：${e.message}")
                        }
                        val text = if (outcome.ok) {
                            "[green]免费代理名单已更新：[white]${outcome.total}[green] 个 IP（成功 ${outcome.sourcesOk} 源，失败 ${outcome.sourcesFail} 源）"
                        } else {
                            "[yellow]刷新未更新名单：${outcome.message}"
                        }
                        notify?.sendMessage(text.asPlaceHoldString())
                        logger.info("[免费代理封禁] 手动刷新结果：${outcome.message}")
                    } finally {
                        manualRefreshGate.set(false)
                    }
                }
            }

            "list", "列表" -> {
                val pageArg = arg.getOrNull(1)?.trim().orEmpty()
                val page = if (pageArg.isEmpty()) 1 else pageArg.toIntOrNull() ?: 0
                if (page < 1) returnReply("[red]页码必须是正整数：$pageArg".asPlaceHoldString())
                val sorted = activeIps.sorted()
                if (sorted.isEmpty()) {
                    returnReply("[yellow]当前名单为空：可执行 /proxyguard refresh 拉取。".asPlaceHoldString())
                }
                val pages = (sorted.size + LIST_PAGE_SIZE - 1) / LIST_PAGE_SIZE
                if (page > pages) {
                    returnReply("[yellow]页码超出范围：当前共 $pages 页。".asPlaceHoldString())
                }
                val from = (page - 1) * LIST_PAGE_SIZE
                val to = minOf(from + LIST_PAGE_SIZE, sorted.size)
                val lines = sorted.subList(from, to).mapIndexed { index, ip ->
                    "[white]${(from + index + 1).toString().padStart(3)}. [green]$ip"
                }
                reply(
                    ("[cyan]免费代理名单：共 ${sorted.size} 个 IP，第 $page/$pages 页\n" + lines.joinToString("\n"))
                        .asPlaceHoldString()
                )
            }

            "check", "查询" -> {
                val raw = arg.getOrNull(1)?.trim().orEmpty()
                if (raw.isEmpty()) returnReply("[red]用法：/proxyguard check <ip>".asPlaceHoldString())
                val ip = ipv4Of(raw) ?: canonicalIp(raw)
                if (ip == null) returnReply("[red]不是合法 IPv4：$raw".asPlaceHoldString())
                val hit = activeIps.contains(ip)
                val privateNote = if (isPrivateIp(ip)) "[gray]（本地/内网地址，连接期会被忽略）" else ""
                reply(
                    ("[white]IP [yellow]$ip[]：[${if (hit) "[red]在名单中" else "[green]不在名单中"}[white]]" +
                            "[gray]当前模式：${currentMode()}$privateNote").asPlaceHoldString()
                )
            }

            "reload", "重载" -> {
                if (refreshing) {
                    returnReply("[yellow]正在刷新名单，暂不能从磁盘重载；请等刷新结束后再试。".asPlaceHoldString())
                }
                loadFromDisk()
                reply(
                    ("[green]已从磁盘重新加载名单：[white]${activeIps.size}[green] 个 IP；" +
                            "上次更新 ${formatTime(lastUpdatedAt)}。").asPlaceHoldString()
                )
            }

            "mode", "策略" -> {
                val value = arg.getOrNull(1)?.trim()?.lowercase()
                if (value != "log" && value != "reject") {
                    returnReply("[yellow]当前模式：${currentMode()}。用法：/proxyguard mode log|reject".asPlaceHoldString())
                }
                runtimeMode = value
                reply(
                    (if (value == "log") "[yellow]已切换为 log：只记录命中，不拦截（重启后回到配置值）。"
                    else "[green]已切换为 reject：命中即拒绝入服（重启后回到配置值）。").asPlaceHoldString()
                )
            }

            "on", "enable", "开启" -> {
                if (activeIps.isEmpty()) loadFromDisk()
                runtimeEnabled = true
                reply("[green]免费代理封禁已启用（运行期，重启后回到配置值）。".asPlaceHoldString())
            }

            "off", "disable", "关闭" -> {
                runtimeEnabled = false
                reply("[yellow]免费代理封禁已停用（运行期，重启后回到配置值）。".asPlaceHoldString())
            }

            else -> reply(USAGE.asPlaceHoldString())
        }
    }
}
