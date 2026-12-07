@file:Suppress("unused")

package coreMindustry.lib

import arc.graphics.Pixmap
import arc.graphics.PixmapIO
import cf.wayzer.scriptAgent.thisContextScript
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.gen.Player
import mindustry.io.MapIO
import mindustry.net.NetConnection
import java.io.File
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import mindustry.maps.Map as MdtMap

/**
 * MenuV4 服务端动态贴图流（NetServer.sendTexture）与地图缩略图缓存管理器。
 *
 * 核心保障：
 * 1. 每连接有界 LRU（默认上限 24 张），超额自动调用 removeTexture 释放客户端显存；
 * 2. 相同贴图名 + 版本签名自动去重，翻页/重开零重复流量；
 * 3. MapIO.generatePreview 仅在 !Vars.world.isGenerating() 且单次限流保护下于游戏线程读取，
 *    缩放、PNG 编码与磁盘缓存读写全在 Dispatchers.IO 完成，绝不与活世界状态竞争。
 */
object MenuV4Textures {
    private val script = thisContextScript()

    /** 每个玩家客户端常驻动态贴图上限（超出按最久未用淘汰并 removeTexture）。 */
    @Volatile
    var maxTexturesPerPlayer: Int = 24

    /** 内存 PNG 缩略图缓存上限（每张 ~5-12KB，128 张约 1MB 内存）。 */
    @Volatile
    var maxMemoryCacheEntries: Int = 128

    /** 玩家连接 -> (贴图名 -> 版本签名)，访问顺序即 LRU 顺序。 */
    private val sentPerConnection = ConcurrentHashMap<NetConnection, LinkedHashMap<String, String>>()

    /** 内存 PNG 字节缓存（LRU）。 */
    private val memCacheLock = Any()
    private val memPngCache = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
            size > maxMemoryCacheEntries.coerceAtLeast(16)
    }

    /** 串行化 MapIO.generatePreview，避免并发修改 Vars.content.temporaryMapper / world.generating。 */
    private val previewGenMutex = Mutex()

    /** 客户端图集中的完整 region 名（自动拼接官方 DataImagePacker.serverRegionPrefix = "net-"）。 */
    fun netRegion(name: String): String =
        if (name.startsWith("net-")) name else "net-$name"

    /**
     * 确保指定 PNG 贴图已流式下发到该玩家（若版本未变则跳过）。
     * 必须在游戏线程或安全上下文调用；内部自动在主线程发起 sendTexture / removeTexture 以保证顺序。
     */
    fun ensureSent(player: Player, name: String, pngBytes: ByteArray, version: String) {
        val con = player.con ?: return
        if (!con.isConnected || pngBytes.isEmpty()) return

        val lru = sentPerConnection.computeIfAbsent(con) {
            LinkedHashMap(32, 0.75f, true)
        }
        val toEvict = mutableListOf<String>()
        var alreadySent = false
        synchronized(lru) {
            if (lru[name] == version) {
                alreadySent = true
            } else {
                lru[name] = version
                val cap = maxTexturesPerPlayer.coerceAtLeast(8)
                val it = lru.entries.iterator()
                while (lru.size > cap && it.hasNext()) {
                    val oldest = it.next()
                    if (oldest.key == name) continue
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
                synchronized(lru) { lru.remove(name) }
                script.logger.warning("[MenuV4Textures] sendTexture($name) 失败: ${err.message}")
            }
        }
    }

    /** 玩家离线时清理其连接跟踪表（客户端断线会自动卸载 serverImages）。 */
    fun onPlayerLeave(player: Player) {
        player.con?.let { sentPerConnection.remove(it) }
    }

    fun clearConnection(con: NetConnection) {
        sentPerConnection.remove(con)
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

    private fun scalePixmap(src: Pixmap, maxDim: Int): Pixmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        if (w <= maxDim && h <= maxDim) {
            return src
        }
        val scale = maxDim.toFloat() / maxOf(w, h).toFloat()
        val dstW = (w * scale).toInt().coerceAtLeast(16)
        val dstH = (h * scale).toInt().coerceAtLeast(16)
        val dst = Pixmap(dstW, dstH)
        dst.draw(src, 0, 0, w, h, 0, 0, dstW, dstH, true, false)
        return dst
    }

    /**
     * 获取或生成地图缩略图 PNG 字节数组（优先内存缓存 -> 磁盘缓存 -> 安全限流生成）。
     */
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

        // 未命中缓存：串行进入生成区，确保不并发污染 Vars.world / Vars.content
        return previewGenMutex.withLock {
            synchronized(memCacheLock) {
                memPngCache[cacheKey]?.let { return@withLock cacheKey to it }
            }

            // 若世界正在加载中则稍作让步，绝不干扰正常换图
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

            // 让出 1 帧间隔，避免批量冷生成时连续占用主线程
            delay(16L)

            val pngBytes = withContext(Dispatchers.IO) {
                var scaled: Pixmap? = null
                try {
                    scaled = scalePixmap(rawPixmap, targetSize)
                    PixmapIO.writePngBytes(scaled)
                } catch (_: Throwable) {
                    null
                } finally {
                    if (scaled != null && scaled !== rawPixmap) {
                        runCatching { scaled.dispose() }
                    }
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

    /** 异步向玩家流式推送单张地图缩略图（到达客户端后，已打开的 MenuV4 页面会自动原地换图）。 */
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
}
