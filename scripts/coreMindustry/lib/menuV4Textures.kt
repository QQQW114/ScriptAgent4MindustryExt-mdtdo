@file:Suppress("unused", "MemberVisibilityCanBePrivate")

package coreMindustry.lib

import arc.graphics.Pixmap
import arc.graphics.PixmapIO
import cf.wayzer.scriptAgent.thisContextScript
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.gen.Player
import mindustry.io.MapIO
import mindustry.net.NetConnection
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import mindustry.maps.Map as MdtMap

/**
 * MenuV4 服务端动态贴图流（NetServer.sendTexture）与缩略图缓存管理器。
 *
 * 双池隔离保障：
 * 1. pinned 常驻池：极少量 UI 静态横幅/装饰图（总量硬上限默认 128KB），会话期内绝不淘汰；
 * 2. lru 动态池：地图缩略图等浏览态图片（默认上限 40 张），淘汰时自动跳过当前活跃页纹理集合，
 *    避免调用 NetServer.removeTexture 导致玩家正在观看的图像闪烁为黑块；
 * 3. 本地预览生成串行化且避让 world.isGenerating()；远程预览（如资源站 IPFS PNG）复用可插拔代理抓取器、
 *    域名白名单、并发信号量与失败负缓存，小体积合规 PNG 原字节直通转发避免重编码膨胀。
 */
object MenuV4Textures {
    private val script = thisContextScript()

    private class ConnectionState {
        val pinned = LinkedHashMap<String, Pair<String, Int>>() // name -> (version, byteSize)
        val lru = LinkedHashMap<String, String>(48, 0.75f, true) // name -> version
        var activeProtected: Set<String> = emptySet()
    }

    /** 每连接动态缩略图 LRU 上限（超出时按最久未用淘汰非活跃项）。 */
    @Volatile
    var maxTexturesPerPlayer: Int = 40

    /** 每连接常驻 UI 贴图数量上限。 */
    @Volatile
    var maxPinnedTexturesPerPlayer: Int = 12

    /** 每连接常驻 UI 贴图累计字节上限（默认 128KB）。 */
    @Volatile
    var maxPinnedTotalBytesPerPlayer: Int = 128 * 1024

    /** 内存 PNG 缩略图缓存上限。 */
    @Volatile
    var maxMemoryCacheEntries: Int = 192

    /** 远程缩略图单文件最大下载字节数（默认 512KB）。 */
    @Volatile
    var maxRemoteDownloadBytes: Int = 512 * 1024

    /** 远程合规 PNG 免重编码直通阈值（边长与体积同时满足时直接下发原图）。 */
    @Volatile
    var passthroughMaxDim: Int = 256

    @Volatile
    var passthroughMaxBytes: Int = 32 * 1024

    /** 远程缩略图抓取失败负缓存时长（毫秒），避免故障时翻页反复撞站。 */
    @Volatile
    var remoteFailureTtlMillis: Long = 5 * 60_000L

    /** 允许服务端代拉远程缩略图的 HTTPS 域名白名单（小写）。 */
    val allowedRemoteHosts: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
        add("ipfs.mindustry.top")
        add("api.mindustry.top")
    }

    /** 可选远程抓取委托（由 wayzer/map/resourceHelper 注册以透明复用代理设置）。 */
    @Volatile
    var remoteFetcher: (suspend (String) -> ByteArray?)? = null

    private val perConnection = ConcurrentHashMap<NetConnection, ConnectionState>()

    private val memCacheLock = Any()
    private val memPngCache = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
            size > maxMemoryCacheEntries.coerceAtLeast(16)
    }

    private val remoteFailures = ConcurrentHashMap<String, Long>()
    private val remoteInflight = ConcurrentHashMap<String, Deferred<Pair<String, ByteArray>?>>()
    private val remoteSemaphore = Semaphore(4)
    private val previewGenMutex = Mutex()

    /** 客户端图集中的完整 region 名（自动拼接官方 DataImagePacker.serverRegionPrefix = "net-"）。 */
    fun netRegion(name: String): String =
        if (name.startsWith("net-")) name else "net-$name"

    private fun stripNetPrefix(name: String): String =
        if (name.startsWith("net-")) name.removePrefix("net-") else name

    /** 登记该连接当前页面正在展示的动态贴图名集合，LRU 淘汰时将跳过这些贴图防止黑块。 */
    fun setActiveTextures(player: Player, textureNames: Collection<String>) {
        val con = player.con ?: return
        if (!con.isConnected) return
        val state = perConnection.computeIfAbsent(con) { ConnectionState() }
        val normalized = textureNames.mapTo(HashSet(textureNames.size * 2)) { stripNetPrefix(it) }
        synchronized(state) {
            state.activeProtected = normalized
        }
    }

    /** 清空该连接当前页淘汰保护集合（关闭带缩略图的主页面时可选调用）。 */
    fun clearActiveTextures(player: Player) {
        val con = player.con ?: return
        val state = perConnection[con] ?: return
        synchronized(state) {
            state.activeProtected = emptySet()
        }
    }

    /** 按需向玩家发送常驻 UI 贴图（进入 pinned 池，不会被缩略图翻页 LRU 淘汰）。 */
    fun ensurePinnedSent(player: Player, rawName: String, pngBytes: ByteArray, version: String): Boolean {
        val con = player.con ?: return false
        val name = stripNetPrefix(rawName)
        if (!con.isConnected || name.isBlank() || pngBytes.isEmpty()) return false

        val state = perConnection.computeIfAbsent(con) { ConnectionState() }
        synchronized(state) {
            val existing = state.pinned[name]
            if (existing != null && existing.first == version) return true
            val currentBytes = state.pinned.entries.sumOf { if (it.key == name) 0 else it.value.second }
            val nextCount = if (existing != null) state.pinned.size else state.pinned.size + 1
            if (nextCount > maxPinnedTexturesPerPlayer || currentBytes + pngBytes.size > maxPinnedTotalBytesPerPlayer) {
                script.logger.warning(
                    "[MenuV4Textures] pinned 池超出预算，跳过 $name (${pngBytes.size}B, count=$nextCount, total=${currentBytes + pngBytes.size}B)"
                )
                return false
            }
            state.lru.remove(name)
            state.pinned[name] = version to pngBytes.size
        }

        script.launch(Dispatchers.game) {
            if (!con.isConnected) return@launch
            runCatching {
                Vars.netServer.sendTexture(con, name, pngBytes)
            }.onFailure { err ->
                synchronized(state) { state.pinned.remove(name) }
                script.logger.warning("[MenuV4Textures] sendTexture(pinned:$name) 失败: ${err.message}")
            }
        }
        return true
    }

    /**
     * 确保指定动态缩略图 PNG 已流式下发到该玩家（若版本未变则跳过；自动避让 activeProtected 与 pinned 池）。
     */
    fun ensureSent(player: Player, rawName: String, pngBytes: ByteArray, version: String) {
        val con = player.con ?: return
        val name = stripNetPrefix(rawName)
        if (!con.isConnected || name.isBlank() || pngBytes.isEmpty()) return

        val state = perConnection.computeIfAbsent(con) { ConnectionState() }
        val toEvict = mutableListOf<String>()
        var alreadySent = false
        synchronized(state) {
            if (state.pinned[name]?.first == version) {
                alreadySent = true
            } else if (state.lru[name] == version) {
                alreadySent = true
            } else {
                state.lru[name] = version
                val cap = maxOf(maxTexturesPerPlayer.coerceAtLeast(12), state.activeProtected.size + 4)
                val it = state.lru.entries.iterator()
                while (state.lru.size > cap && it.hasNext()) {
                    val oldest = it.next()
                    if (oldest.key == name || oldest.key in state.activeProtected) continue
                    toEvict += oldest.key
                    it.remove()
                }
            }
        }
        if (alreadySent) return

        script.launch(Dispatchers.game) {
            if (!con.isConnected) return@launch
            toEvict.forEach { oldName ->
                runCatching { Vars.netServer.removeTexture(con, oldName) }
            }
            runCatching {
                Vars.netServer.sendTexture(con, name, pngBytes)
            }.onFailure { err ->
                synchronized(state) { state.lru.remove(name) }
                script.logger.warning("[MenuV4Textures] sendTexture($name) 失败: ${err.message}")
            }
        }
    }

    /** 玩家离线时清理其连接跟踪表（客户端断线会自动卸载 serverImages）。 */
    fun onPlayerLeave(player: Player) {
        player.con?.let { perConnection.remove(it) }
    }

    fun clearConnection(con: NetConnection) {
        perConnection.remove(con)
    }

    fun allowRemoteHostFromUrl(url: String?) {
        val host = runCatching { url?.let { URI(it.trim()).host?.lowercase(Locale.ROOT) } }.getOrNull()
        if (!host.isNullOrBlank()) allowedRemoteHosts.add(host)
    }

    fun isAllowedRemotePreviewUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host in allowedRemoteHosts
    }

    private fun previewCacheDir(): File {
        val base = runCatching { Vars.dataDirectory?.file() }.getOrNull() ?: File(".")
        return File(base, "cache/map-previews")
    }

    private fun sha1Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun mapVersionKey(map: MdtMap, targetSize: Int): String {
        val path = runCatching { map.file?.absolutePath() }.getOrNull() ?: map.plainName()
        val mtime = runCatching { map.file?.lastModified() ?: 0L }.getOrDefault(0L)
        val len = runCatching { map.file?.length() ?: 0L }.getOrDefault(0L)
        return "${sha1Hex("$path|$mtime|$len")}_${targetSize}"
    }

    private fun readPngDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 24) return null
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in sig.indices) if (bytes[i] != sig[i]) return null
        if (bytes[12] != 'I'.code.toByte() || bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() || bytes[15] != 'R'.code.toByte()
        ) return null
        fun readIntBE(off: Int): Int =
            ((bytes[off].toInt() and 0xFF) shl 24) or
                ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                ((bytes[off + 2].toInt() and 0xFF) shl 8) or
                (bytes[off + 3].toInt() and 0xFF)
        val w = readIntBE(16)
        val h = readIntBE(20)
        return if (w in 1..4096 && h in 1..4096) w to h else null
    }

    private fun isJpegHeader(bytes: ByteArray): Boolean =
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()

    private fun scalePixmap(src: Pixmap, maxDim: Int): Pixmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        if (w <= maxDim && h <= maxDim) return src
        val scale = maxDim.toFloat() / maxOf(w, h).toFloat()
        val dstW = (w * scale).toInt().coerceAtLeast(16)
        val dstH = (h * scale).toInt().coerceAtLeast(16)
        val dst = Pixmap(dstW, dstH)
        dst.draw(src, 0, 0, w, h, 0, 0, dstW, dstH, true, false)
        return dst
    }

    private fun normalizeRemoteImageToPng(rawBytes: ByteArray, targetSize: Int): ByteArray? {
        if (rawBytes.size < 24 || rawBytes.size > maxRemoteDownloadBytes) return null
        val pngDims = readPngDimensions(rawBytes)
        if (pngDims != null &&
            pngDims.first <= passthroughMaxDim &&
            pngDims.second <= passthroughMaxDim &&
            rawBytes.size <= passthroughMaxBytes
        ) {
            return rawBytes
        }
        if (pngDims == null && !isJpegHeader(rawBytes)) return null

        var decoded: Pixmap? = null
        var scaled: Pixmap? = null
        return try {
            decoded = Pixmap(rawBytes, 0, rawBytes.size)
            if (decoded.width <= 0 || decoded.height <= 0 || decoded.width > 4096 || decoded.height > 4096) {
                return null
            }
            scaled = scalePixmap(decoded, targetSize)
            PixmapIO.writePngBytes(scaled)
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== decoded) runCatching { scaled.dispose() }
            if (decoded != null) runCatching { decoded.dispose() }
        }
    }

    private fun defaultHttpFetch(url: String): ByteArray? {
        val conn = (URI(url).toURL().openConnection() as? HttpURLConnection) ?: return null
        conn.connectTimeout = 6_000
        conn.readTimeout = 10_000
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "SA4Mindustry-MDT/PreviewFetcher")
        return try {
            if (conn.responseCode !in 200..299) return null
            if (!isAllowedRemotePreviewUrl(conn.url?.toString())) return null
            val declared = conn.contentLengthLong
            if (declared > maxRemoteDownloadBytes) return null
            conn.inputStream.use { input ->
                val cap = maxRemoteDownloadBytes
                val buf = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > cap) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** 获取或生成本地地图缩略图 PNG 字节数组（内存缓存 -> 磁盘缓存 -> 串行安全生成）。 */
    suspend fun getOrGenerateMapPreview(map: MdtMap, targetSize: Int = 160): Pair<String, ByteArray>? {
        val file = map.file ?: return null
        if (!runCatching { file.exists() }.getOrDefault(false)) return null
        val cacheKey = mapVersionKey(map, targetSize)

        synchronized(memCacheLock) {
            memPngCache[cacheKey]?.let { return cacheKey to it }
        }

        val diskFile = File(previewCacheDir(), "$cacheKey.png")
        val diskBytes = withContext(Dispatchers.IO) {
            runCatching {
                if (diskFile.isFile && diskFile.length() in 64L..262_144L) diskFile.readBytes() else null
            }.getOrNull()
        }
        if (diskBytes != null) {
            synchronized(memCacheLock) { memPngCache[cacheKey] = diskBytes }
            return cacheKey to diskBytes
        }

        return previewGenMutex.withLock {
            synchronized(memCacheLock) {
                memPngCache[cacheKey]?.let { return@withLock cacheKey to it }
            }

            var waitCount = 0
            while (Vars.world.isGenerating() && waitCount < 25) {
                delay(40L)
                waitCount++
            }
            if (Vars.world.isGenerating()) return@withLock null

            val rawPixmap: Pixmap = withContext(Dispatchers.game) {
                if (Vars.world.isGenerating()) return@withContext null
                runCatching { MapIO.generatePreview(map) }.getOrNull()
            } ?: return@withLock null

            delay(16L)

            val pngBytes = withContext(Dispatchers.IO) {
                var scaled: Pixmap? = null
                try {
                    scaled = scalePixmap(rawPixmap, targetSize)
                    PixmapIO.writePngBytes(scaled)
                } catch (_: Throwable) {
                    null
                } finally {
                    if (scaled != null && scaled !== rawPixmap) runCatching { scaled.dispose() }
                    runCatching { rawPixmap.dispose() }
                }
            } ?: return@withLock null

            synchronized(memCacheLock) { memPngCache[cacheKey] = pngBytes }
            withContext(Dispatchers.IO) {
                runCatching {
                    diskFile.parentFile?.mkdirs()
                    diskFile.writeBytes(pngBytes)
                }
            }
            cacheKey to pngBytes
        }
    }

    /** 获取并缓存远程 HTTPS 地图缩略图（带域名白名单、去重合并并发、负缓存与合规 PNG 原字节直通）。 */
    suspend fun getOrFetchRemotePreview(url: String, targetSize: Int = 160): Pair<String, ByteArray>? {
        val cleanUrl = url.trim()
        if (!isAllowedRemotePreviewUrl(cleanUrl)) return null
        val cacheKey = "remote_${sha1Hex(cleanUrl)}_${targetSize}"

        synchronized(memCacheLock) {
            memPngCache[cacheKey]?.let { return cacheKey to it }
        }

        val now = System.currentTimeMillis()
        remoteFailures[cacheKey]?.let { until ->
            if (until > now) return null
            remoteFailures.remove(cacheKey, until)
        }

        val diskFile = File(previewCacheDir(), "$cacheKey.png")
        val diskBytes = withContext(Dispatchers.IO) {
            runCatching {
                if (diskFile.isFile && diskFile.length() in 64L..maxRemoteDownloadBytes.toLong()) {
                    diskFile.readBytes()
                } else null
            }.getOrNull()
        }
        if (diskBytes != null) {
            synchronized(memCacheLock) { memPngCache[cacheKey] = diskBytes }
            return cacheKey to diskBytes
        }

        val deferred = remoteInflight.computeIfAbsent(cacheKey) {
            script.async(Dispatchers.IO) {
                try {
                    remoteSemaphore.withPermit {
                        val fetcher = remoteFetcher
                        val raw = if (fetcher != null) {
                            runCatching { fetcher(cleanUrl) }.getOrNull()
                        } else {
                            defaultHttpFetch(cleanUrl)
                        }
                        val normalized = raw?.let { normalizeRemoteImageToPng(it, targetSize) }
                        if (normalized == null) {
                            if (remoteFailures.size > 512) remoteFailures.clear()
                            remoteFailures[cacheKey] = System.currentTimeMillis() + remoteFailureTtlMillis
                            return@withPermit null
                        }
                        synchronized(memCacheLock) { memPngCache[cacheKey] = normalized }
                        runCatching {
                            diskFile.parentFile?.mkdirs()
                            diskFile.writeBytes(normalized)
                        }
                        cacheKey to normalized
                    }
                } finally {
                    remoteInflight.remove(cacheKey)
                }
            }
        }
        return runCatching { deferred.await() }.getOrNull()
    }

    /** 异步向玩家流式推送单张本地地图缩略图。 */
    fun streamMapPreviewAsync(
        player: Player,
        map: MdtMap,
        textureName: String,
        targetSize: Int = 160,
    ) {
        val con = player.con ?: return
        if (!con.isConnected) return
        script.launch(Dispatchers.IO) {
            val pair = getOrGenerateMapPreview(map, targetSize) ?: return@launch
            if (!con.isConnected) return@launch
            ensureSent(player, textureName, pair.second, pair.first)
        }
    }

    /** 异步向玩家流式推送单张远程 HTTPS 缩略图（如外部地图资源站 IPFS 预览图）。 */
    fun streamRemotePreviewAsync(
        player: Player,
        url: String,
        textureName: String,
        targetSize: Int = 160,
    ) {
        val con = player.con ?: return
        if (!con.isConnected || !isAllowedRemotePreviewUrl(url)) return
        script.launch(Dispatchers.IO) {
            val pair = getOrFetchRemotePreview(url, targetSize) ?: return@launch
            if (!con.isConnected) return@launch
            ensureSent(player, textureName, pair.second, pair.first)
        }
    }
}
