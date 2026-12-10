@file:Depends("coreMindustry/menu", "外部CP菜单")
@file:Depends("coreMindustry/contentsTweaker", "v159动态内容卸载前运行态清理")
@file:Depends("wayzer/vote", "投票系统")
@file:Depends("wayzer/reGrief/worldResyncCoordinator", "世界重同步串行协调")

package wayzer.map

import arc.struct.Seq
import arc.util.serialization.Jval
import coreLibrary.lib.PermissionApi
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.broadcast
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import coreMindustry.lib.searchBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.game.EventType
import mindustry.gen.Building
import mindustry.ctype.ContentType
import mindustry.mod.data.BundleAsset
import mindustry.mod.data.ContentAsset
import mindustry.mod.data.DataAsset
import mindustry.mod.data.ImageAsset
import mindustry.mod.data.MusicAsset
import mindustry.mod.data.PatchAsset
import mindustry.mod.data.SoundAsset
import mindustry.world.blocks.defense.turrets.ContinuousTurret
import mindustry.world.blocks.defense.turrets.ItemTurret
import mindustry.world.blocks.defense.turrets.LiquidTurret
import mindustry.world.blocks.defense.turrets.PowerTurret
import mindustry.world.blocks.defense.turrets.Turret
import mindustry.world.blocks.power.BeamNode
import mindustry.world.blocks.power.PowerGraph
import mindustry.world.modules.ItemModule
import mindustry.world.modules.LiquidModule
import mindustry.world.modules.PowerModule
import wayzer.VoteService
import java.io.File
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.IdentityHashMap
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.ceil
import kotlin.time.Duration.Companion.seconds

name = "外部CP热重载"

private val worldResync = contextScript<wayzer.reGrief.WorldResyncCoordinator>()
private val contentsTweaker = contextScript<coreMindustry.ContentsTweaker>()
private val externalCpDirName by config.key("external-cp", "外部CP目录名，位于 config/scripts/ 下")
private val slowExternalCpBytes by config.key(2_000_000L, "外部CP慢同步阈值，超过后不拒绝但使用更长同步间隔")
private val hardExternalCpBytes by config.key(64_000_000L, "外部CP硬读取上限，0为不限制")
private val worldSyncDelayMillis by config.key(350L, "外部CP变更后分批同步玩家间隔(ms)")
private val largeWorldSyncDelayMillis by config.key(1500L, "大文件外部CP变更后分批同步玩家间隔(ms)")
private val contentModuleGuardMillis by config.key(30_000L, "外部DP变更后持续修复旧建筑物品/液体模块容量的时长(ms)")
private val CONTENT_MODULE_GUARD_SCAN_INTERVAL_MILLIS = 250L
private val maxZipEntries by config.key(16384, "v159 ZIP CP允许的最大文件数")
private val maxZipEntryBytes by config.key(32_000_000L, "v159 ZIP CP单文件解压上限")
private val maxZipExpandedBytes by config.key(128_000_000L, "v159 ZIP CP累计解压上限")
private val maxZipCompressionRatio by config.key(200, "v159 ZIP CP最大压缩比，防止ZIP炸弹")
private val maxExternalCpAssets by config.key(4096, "单个v159 CP最多允许的数据资产数")
private val supportedExternalCpExtensions = setOf("json", "hjson", "json5", "zip")
private val textAssetExtensions = setOf("json", "hjson", "json5")
private val zipAssetFolders = setOf("patches", "content", "bundles", "sprites", "sounds", "music")

private data class ExternalCpFile(
    val index: Int,
    val file: File,
    val name: String,
    val displayName: String,
    val bytes: Long,
    val modifiedAt: Long,
)

private data class LoadedExternalCp(
    val fileName: String,
    val displayName: String,
    val assets: List<DataAsset>,
    val preview: String,
    val parseMode: String,
    val assetSummary: String,
    val loadedAt: Instant,
    val operator: String,
    val warnings: List<String>,
)

private data class ExternalCpResult(
    val success: Boolean,
    val message: String,
)

private data class ExternalCpReadResult(
    val assets: List<DataAsset>,
    val preview: String,
    val parseMode: String,
    val assetSummary: String,
    val warnings: List<String> = emptyList(),
    val slowSync: Boolean,
    val syncDelayMillis: Long,
    val notice: String = "",
)

private val loadedExternalCps = linkedMapOf<String, LoadedExternalCp>()
private var cpMutationInProgress = false
private var contentModuleGuardUntilMillis = 0L
private var contentModuleGuardReason = ""
private var contentModuleGuardLastLogMillis = 0L
/** 短期守护的扫描间隔：原本每帧一次全量 Building 扫描，2026-09-12 起降频到该间隔。 */
private var contentModuleGuardLastScanMillis = 0L

// 地图标签 @dp / @nodp 产生的本局 DP 策略；由 wayzer/map/mapDpTags 在 MapChangeEvent 设置。
private var mapDpBlockAll = false
private var mapDpAllowedTargets: Set<String>? = null
private var mapDpPolicySource = ""

private fun externalCpDir(): File = File(Vars.dataDirectory.file(), "scripts/$externalCpDirName")

private fun ensureExternalCpDir(): File = externalCpDir().also { dir ->
    if (!dir.exists() && !dir.mkdirs()) {
        logger.warning("外部CP目录创建失败：${dir.absolutePath}")
    }
}

private fun fileKey(fileName: String): String = fileName.lowercase()

private fun isSupportedExternalCpFile(file: File): Boolean =
    file.extension.lowercase() in supportedExternalCpExtensions

private fun isSafeExternalCpFile(file: File): Boolean = runCatching {
    val root = ensureExternalCpDir().canonicalFile.toPath()
    val target = file.canonicalFile.toPath()
    target.startsWith(root) && file.isFile && isSupportedExternalCpFile(file)
}.getOrDefault(false)

private fun listExternalCpFiles(): List<ExternalCpFile> {
    val dir = ensureExternalCpDir()
    val files = dir.listFiles { file -> file.isFile && isSupportedExternalCpFile(file) }
        ?.filter(::isSafeExternalCpFile)
        ?.sortedWith(compareBy<File> { it.nameWithoutExtension.lowercase() }.thenBy { it.name.lowercase() })
        .orEmpty()
    return files.mapIndexed { index, file ->
        ExternalCpFile(
            index = index + 1,
            file = file,
            name = file.name,
            displayName = file.nameWithoutExtension,
            bytes = file.length(),
            modifiedAt = file.lastModified(),
        )
    }
}

private fun resolveExternalCpFile(input: String?): ExternalCpFile? {
    val text = input?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val files = listExternalCpFiles()
    text.toIntOrNull()?.let { index -> files.getOrNull(index - 1)?.let { return it } }
    val candidates = buildList {
        add(text)
        if (File(text).extension.isBlank()) {
            supportedExternalCpExtensions.forEach { add("$text.$it") }
        }
    }
    return files.firstOrNull { cp ->
        candidates.any { cp.name.equals(it, ignoreCase = true) } || cp.displayName.equals(text, ignoreCase = true)
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.2fMB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.1fKB".format(bytes / 1024.0)
    else -> "${bytes}B"
}

private fun cpPreview(patch: String, limit: Int = 120): String =
    patch.replace('\n', ' ')
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(limit)

private fun safeMessage(text: String, limit: Int = 900): String =
    text.replace("{", "［")
        .replace("}", "］")
        .replace("\r\n", "\n")
        .take(limit)

private fun briefError(t: Throwable): String =
    safeMessage("${t.javaClass.simpleName}: ${t.message ?: "无详细信息"}")

private fun compatibilityJsonPatch(rawPatch: String): String =
    rawPatch
        .replace("+=", "+")
        .replace("#", "arg")
        .replace(Regex("""(:)([\u4e00-\u9fa5][^,\}\]]*)""")) { m ->
            val sep = m.groupValues[1]
            val text = m.groupValues[2].trim()
            "$sep\"$text\""
        }
        .replace(Regex("(?<=\\{|,|\\s)([a-zA-Z0-9_-]+):"), "\"$1\":")
        .replace(Regex(":\\s*([a-zA-Z_-]+)(?=\\s*[},])")) { m ->
            ":\"${m.groupValues[1]}\""
        }

private fun normalizeCpPatch(rawPatch: String): Pair<String, String> {
    val raw = rawPatch.trim().removePrefix("\uFEFF")
    val errors = mutableListOf<String>()

    runCatching {
        return Jval.read(raw).toString(Jval.Jformat.plain) to "Jval原生JSON/HJSON"
    }.onFailure { errors += "原生JSON/HJSON解析失败：${briefError(it)}" }

    runCatching {
        return Jval.read(compatibilityJsonPatch(raw)).toString(Jval.Jformat.plain) to "旧CP兼容预处理"
    }.onFailure { errors += "兼容预处理解析失败：${briefError(it)}" }

    throw IllegalArgumentException("CP格式解析失败：${errors.joinToString("；")}")
}

private fun slowSyncNotice(cp: ExternalCpFile): String {
    val threshold = slowExternalCpBytes.coerceAtLeast(1L)
    return if (cp.bytes > threshold) {
        "[yellow]文件较大（${formatBytes(cp.bytes)}），将使用更长间隔缓慢同步，请耐心等待。"
    } else ""
}

private fun cpSizeStatus(cp: ExternalCpFile): String =
    formatBytes(cp.bytes) + if (cp.bytes > slowExternalCpBytes.coerceAtLeast(1L)) " / 慢同步" else ""

private fun stripSupportedExtension(name: String): String {
    var out = name
    supportedExternalCpExtensions.forEach { ext ->
        if (out.endsWith(".$ext", ignoreCase = true)) out = out.dropLast(ext.length + 1)
    }
    return out
}

private fun safePackPathSegment(name: String): String =
    stripSupportedExtension(name).replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]+"), "_").take(80).ifBlank { "cp" }

private fun createPatchAsset(path: String, rawPatch: String): Pair<PatchAsset, String> {
    val (patch, mode) = normalizeCpPatch(rawPatch)
    return PatchAsset(patch).also { it.setPath(path) } to mode
}

private fun normalizeZipEntryPath(raw: String): String {
    val path = raw.replace('\\', '/').trimStart('/')
    require(path.isNotBlank()) { "ZIP中存在空路径" }
    require(!path.contains('\u0000') && !path.contains(':')) { "ZIP路径包含非法字符：$raw" }
    val parts = path.split('/').filter { it.isNotBlank() }
    require(parts.none { it == "." || it == ".." }) { "ZIP路径越界：$raw" }
    return parts.joinToString("/")
}

private fun readZipEntryBytes(zip: ZipFile, entry: ZipEntry, totalBefore: Long): ByteArray {
    val declared = entry.size
    if (declared > maxZipEntryBytes) {
        throw IllegalArgumentException("ZIP单文件过大：${entry.name} = ${formatBytes(declared)}，上限 ${formatBytes(maxZipEntryBytes)}")
    }
    val compressed = entry.compressedSize
    if (declared > 0 && compressed >= 0) {
        val ratio = if (compressed == 0L) Long.MAX_VALUE else declared / compressed.coerceAtLeast(1L)
        if (ratio > maxZipCompressionRatio.coerceAtLeast(1)) {
            throw IllegalArgumentException("ZIP压缩比异常：${entry.name} = ${ratio}:1")
        }
    }
    val out = ByteArrayOutputStream(if (declared in 1..1_048_576) declared.toInt() else 8192)
    zip.getInputStream(entry).use { input ->
        val buffer = ByteArray(8192)
        var entryBytes = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            entryBytes += read
            if (entryBytes > maxZipEntryBytes) throw IllegalArgumentException("ZIP单文件解压后过大：${entry.name}")
            if (totalBefore + entryBytes > maxZipExpandedBytes) throw IllegalArgumentException("ZIP累计解压大小超过 ${formatBytes(maxZipExpandedBytes)}")
            out.write(buffer, 0, read)
        }
    }
    return out.toByteArray()
}

private fun validatePngDimensions(path: String, bytes: ByteArray) {
    if (!path.endsWith(".png", true) || bytes.size < 24) return
    val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    if (bytes.copyOfRange(0, 8).contentEquals(png)) {
        fun intAt(offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 24) or
                ((bytes[offset + 1].toInt() and 0xff) shl 16) or
                ((bytes[offset + 2].toInt() and 0xff) shl 8) or
                (bytes[offset + 3].toInt() and 0xff)
        val width = intAt(16)
        val height = intAt(20)
        require(width in 1..2000 && height in 1..2000) { "PNG尺寸超限：$path = ${width}x${height}，v159上限2000x2000" }
    } else {
        // 部分模组/转换产物会把 JPEG 数据命名为 .png；Arc Pixmap 按文件头识别格式，
        // 因此这里同样校验真实图片文件头与尺寸，而不是仅因扩展名不符就拒绝整个包。
        val (width, height) = jpegDimensionsOrNull(bytes)
            ?: throw IllegalArgumentException("PNG/JPEG文件头无效：$path")
        require(width in 1..2000 && height in 1..2000) { "JPEG尺寸超限：$path = ${width}x${height}，v159上限2000x2000" }
    }
}

private fun jpegDimensionsOrNull(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 4) return null
    if (bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
    if (bytes[bytes.lastIndex - 1] != 0xFF.toByte() || bytes[bytes.lastIndex] != 0xD9.toByte()) return null
    var i = 2
    while (i + 3 < bytes.size) {
        if (bytes[i].toInt() and 0xff != 0xFF) { i++; continue }
        val marker = bytes[i + 1].toInt() and 0xff
        if (marker == 0xFF) { i++; continue }
        when (marker) {
            0xD8, 0xD9, 0x01 -> { i += 2; continue }
            in 0xD0..0xD7 -> { i += 2; continue }
        }
        val len = ((bytes[i + 2].toInt() and 0xff) shl 8) or (bytes[i + 3].toInt() and 0xff)
        if (len < 2 || i + 2 + len > bytes.size) return null
        val sof = marker == 0xC0 || marker == 0xC1 || marker == 0xC2 || marker == 0xC3 ||
            marker == 0xC5 || marker == 0xC6 || marker == 0xC7 ||
            marker == 0xC9 || marker == 0xCA || marker == 0xCB ||
            marker == 0xCD || marker == 0xCE || marker == 0xCF
        if (sof) {
            if (i + 9 > bytes.size) return null
            val height = ((bytes[i + 5].toInt() and 0xff) shl 8) or (bytes[i + 6].toInt() and 0xff)
            val width = ((bytes[i + 7].toInt() and 0xff) shl 8) or (bytes[i + 8].toInt() and 0xff)
            return width to height
        }
        i += 2 + len
    }
    return null
}

private fun readStandaloneCp(cp: ExternalCpFile): ExternalCpReadResult {
    val raw = cp.file.readText(Charsets.UTF_8)
    val assetPath = "external-cp/${safePackPathSegment(cp.name)}/${cp.name}"
    val (asset, mode) = try {
        createPatchAsset(assetPath, raw)
    } catch (t: Throwable) {
        throw IllegalArgumentException("解析 ${cp.name} 失败：${t.message ?: t.javaClass.simpleName}", t)
    }
    val slow = cp.bytes > slowExternalCpBytes.coerceAtLeast(1L)
    return ExternalCpReadResult(
        assets = listOf(asset),
        preview = asset.patch,
        parseMode = mode,
        assetSummary = "patches=1",
        slowSync = slow,
        syncDelayMillis = if (slow) largeWorldSyncDelayMillis.coerceAtLeast(worldSyncDelayMillis) else worldSyncDelayMillis,
        notice = slowSyncNotice(cp),
    )
}

private fun readZipCp(cp: ExternalCpFile): ExternalCpReadResult {
    val warnings = mutableListOf<String>()
    val assets = mutableListOf<DataAsset>()
    val counts = linkedMapOf<String, Int>()
    val seenPaths = hashSetOf<String>()
    /** 重复路径的首次资产：语言包重复时要合并到它身上，其余类型跳过重复项。 */
    val seenPathAssets = linkedMapOf<String, DataAsset>()
    val packPrefix = "external-cp/${safePackPathSegment(cp.name)}"
    var expandedBytes = 0L
    var entryCount = 0
    var firstPatchPreview = ""

    ZipFile(cp.file, Charsets.UTF_8).use { zip ->
        val rawEntries = mutableListOf<Pair<ZipEntry, String>>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            entryCount++
            if (entryCount > maxZipEntries.coerceAtLeast(1)) throw IllegalArgumentException("ZIP文件数超过上限 $maxZipEntries")
            val normalized = normalizeZipEntryPath(entry.name)
            if (normalized.startsWith("__MACOSX/") || normalized.endsWith("/.DS_Store") || normalized == ".DS_Store") continue
            rawEntries += entry to normalized
        }

        val rootPrefix = rawEntries.map { it.second.substringBefore('/') }.distinct().singleOrNull()
            ?.takeIf { prefix -> rawEntries.all { pair -> pair.second.substringAfter('/', "").substringBefore('/').lowercase() in zipAssetFolders } }

        rawEntries.forEach { (entry, normalizedRaw) ->
            val normalized = if (rootPrefix != null) normalizedRaw.substringAfter('/') else normalizedRaw
            val folder = normalized.substringBefore('/').lowercase(Locale.ROOT)
            val relative = normalized.substringAfter('/', "")
            if (folder !in zipAssetFolders || relative.isBlank()) {
                warnings += "忽略未知ZIP条目：$normalized"
                return@forEach
            }
            val ext = relative.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val allowed = when (folder) {
                "patches", "content" -> ext in textAssetExtensions
                "bundles" -> ext == "properties"
                "sprites" -> ext == "png"
                "sounds", "music" -> ext == "mp3" || ext == "ogg"
                else -> false
            }
            if (!allowed) {
                warnings += "忽略不受支持的资产：$normalized"
                return@forEach
            }
            val duplicateKey = "$folder/${relative.lowercase(Locale.ROOT)}"
            val previousAsset = seenPathAssets[duplicateKey]
            if (previousAsset != null) {
                // 兼容口径（DP 作者要求）：重复的语言包要**合并**生效，其余重复路径跳过后一份，都不判死整包。
                val duplicateBytes = readZipEntryBytes(zip, entry, expandedBytes)
                expandedBytes += duplicateBytes.size
                val text = duplicateBytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                val previousText = bundleTextOf(previousAsset)
                if (previousText != null && previousAsset is BundleAsset) {
                    val merged = mergeBundleTexts(previousText, text)
                    previousAsset.updateData(merged.toByteArray(Charsets.UTF_8))
                    bundleTexts[previousAsset] = merged
                    warnings += "ZIP 内重复语言包已合并：$normalized"
                } else {
                    seenPaths.add(duplicateKey)
                    warnings += "ZIP内重复资产路径，已跳过后一份：$normalized"
                }
                return@forEach
            }
            seenPaths.add(duplicateKey)

            val bytes = readZipEntryBytes(zip, entry, expandedBytes)
            expandedBytes += bytes.size
            val asset: DataAsset = when (folder) {
                "patches" -> {
                    val raw = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                    val (patchAsset, mode) = createPatchAsset("$packPrefix/patches/$relative", raw)
                    if (firstPatchPreview.isBlank()) firstPatchPreview = patchAsset.patch
                    if (mode != "Jval原生JSON/HJSON") warnings += "$relative 使用了旧CP兼容预处理"
                    patchAsset
                }
                "content" -> {
                    val contentFolder = relative.substringBefore('/')
                    val contentPath = relative.substringAfter('/', "")
                    if (contentPath.isBlank()) {
                        // 兼容口径：内容/结构判断尽量放宽 —— 跳过该文件而不是判死整包
                        warnings += "跳过 content 资产（缺少类型子目录）：$normalized"
                        return@forEach
                    }
                    val contentType = ContentAsset.loadableContent.firstOrNull { it.folderName.equals(contentFolder, true) }
                    if (contentType == null) {
                        warnings += "跳过 content 资产（不支持的 content 类型：$contentFolder）：$normalized"
                        return@forEach
                    }
                    val raw = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
                    val parseError = runCatching { Jval.read(raw) }.exceptionOrNull()
                    if (parseError != null) {
                        warnings += "跳过 content 资产（JSON/HJSON 解析失败：${briefError(parseError)}）：$normalized"
                        return@forEach
                    }
                    ContentAsset(contentPath, contentType, raw)
                }
                "bundles" -> BundleAsset().also { it.setPath(relative); it.updateData(bytes) }
                "sprites" -> ImageAsset().also { validatePngDimensions(relative, bytes); it.setPath(relative); it.updateData(bytes) }
                "sounds" -> SoundAsset().also { it.setPath(relative); it.updateData(bytes) }
                "music" -> MusicAsset().also { it.setPath(relative); it.updateData(bytes) }
                else -> error("unreachable")
            }
            assets += asset
            seenPathAssets[duplicateKey] = asset
            if (asset is BundleAsset) bundleTexts[asset] = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            counts[folder] = (counts[folder] ?: 0) + 1
            if (assets.size > maxExternalCpAssets.coerceAtLeast(1)) throw IllegalArgumentException("CP资产数超过上限 $maxExternalCpAssets")
        }
    }
    val sameNameSprites = mutableListOf<String>()
    val sameNameOthers = mutableListOf<String>()
    assets.asSequence()
        .filterNot { it is PatchAsset }
        .groupBy { "${it.getType().name.lowercase(Locale.ROOT)}:${it.name.lowercase(Locale.ROOT)}" }
        .values
        .filter { it.size > 1 }
        .forEach { sameNameAssets ->
            val first = sameNameAssets.first()
            if (sameNameAssets.size == 2 && isV159GeneratedImagePair(sameNameAssets[0], sameNameAssets[1])) {
                sameNameSprites += first.name
            } else {
                // 不再硬失败：同一 ZIP 内三份同名、或非"生成版+源图"配对时只记录警告，优先保证能加载。
                sameNameOthers += "${first.name}（${sameNameAssets.joinToString(" 与 ") { it.getFullPath() }}）"
            }
        }
    if (sameNameSprites.isNotEmpty()) {
        // 逐个贴图刷警告会淹没日志（生产上单包几十条），合并成一条并保留规则说明与名字清单。
        warnings += "同名贴图 ${sameNameSprites.size} 个（生成版与源图同名的 v159 结构，按规则优先用 generated 版，" +
                "普通同名贴图不进入补丁图集）：" + sameNameSprites.take(20).joinToString("、") +
                if (sameNameSprites.size > 20) " 等" else ""
    }
    sameNameOthers.forEach { warnings += "同名资产（非生成版配对）：$it" }
    require(assets.isNotEmpty()) { "ZIP内没有找到v159数据资产；需要 patches/content/bundles/sprites/sounds/music 目录" }
    val slow = cp.bytes > slowExternalCpBytes.coerceAtLeast(1L) || expandedBytes > slowExternalCpBytes.coerceAtLeast(1L)
    val summary = zipAssetFolders.mapNotNull { folder -> counts[folder]?.let { "$folder=$it" } }.joinToString(", ")
    return ExternalCpReadResult(
        assets = assets,
        preview = firstPatchPreview.ifBlank { "v159 ZIP Data Assets: $summary" },
        parseMode = "Mindustry v159 ZIP Data Assets",
        assetSummary = "$summary / expanded=${formatBytes(expandedBytes)}",
        warnings = warnings,
        slowSync = slow,
        syncDelayMillis = if (slow) largeWorldSyncDelayMillis.coerceAtLeast(worldSyncDelayMillis) else worldSyncDelayMillis,
        notice = if (slow) "[yellow]ZIP资产较大（压缩 ${formatBytes(cp.bytes)}，解压 ${formatBytes(expandedBytes)}），将使用更长同步间隔。" else "",
    )
}

private fun readExternalCpPatch(cp: ExternalCpFile): ExternalCpReadResult {
    if (!isSafeExternalCpFile(cp.file)) {
        throw IllegalArgumentException("文件路径不安全或不是受支持的CP文件：${cp.name}；支持 ${supportedExternalCpExtensions.joinToString("/")}")
    }
    val hardLimit = hardExternalCpBytes
    if (hardLimit > 0 && cp.bytes > hardLimit) {
        throw IllegalArgumentException("文件过大：${formatBytes(cp.bytes)}，超过硬上限 ${formatBytes(hardLimit)}；如确需加载请调高 hardExternalCpBytes")
    }
    return if (cp.file.extension.equals("zip", true)) readZipCp(cp) else readStandaloneCp(cp)
}

private fun turretHasNoValidAmmoType(turret: Turret): Boolean = when (turret) {
    is ItemTurret -> turret.ammoTypes.entries().none { it.value != null }
    is LiquidTurret -> turret.ammoTypes.entries().none { it.value != null }
    is PowerTurret -> turret.shootType == null
    is ContinuousTurret -> turret.shootType == null
    else -> false
}

private fun sanitizeInvalidTurretAmmo(build: Turret.TurretBuild): Boolean {
    val turret = build.block as? Turret
    var changed = false
    var total = 0

    if (!build.ammo.isEmpty) {
        var i = build.ammo.size - 1
        while (i >= 0) {
            val entry = build.ammo.get(i)
            val bullet = runCatching { entry.type() }.getOrNull()
            if (entry.amount <= 0 || bullet == null) {
                build.ammo.remove(i)
                changed = true
            } else {
                total += entry.amount.coerceAtLeast(0)
            }
            i--
        }
    }

    if (changed) build.totalAmmo = total.coerceAtMost(turret?.maxAmmo ?: total)

    val unsafeNullAmmo = runCatching { build.hasAmmo() && build.peekAmmo() == null }.getOrDefault(false)
    val noValidAmmoType = turret?.let(::turretHasNoValidAmmoType) ?: false
    if (unsafeNullAmmo || noValidAmmoType) {
        runCatching { build.tile.setNet(Blocks.air) }
            .onFailure { logger.warning("外部CP炮塔弹药保护：移除异常炮塔失败 ${build.block.name}: ${it.message}") }
        return true
    }

    return changed
}

private fun sanitizeInvalidTurretAmmo(reason: String = ""): Int {
    var fixed = 0
    Groups.build.toList().forEach { build ->
        val turret = build as? Turret.TurretBuild ?: return@forEach
        if (sanitizeInvalidTurretAmmo(turret)) fixed++
    }
    if (fixed > 0) {
        logger.warning("外部CP炮塔弹药保护：清理 $fixed 个无效弹药炮塔${if (reason.isBlank()) "" else " ($reason)"}")
    }
    return fixed
}

private data class CpWorldRepairStats(
    var powerModules: Int = 0,
    var detachedPowerModules: Int = 0,
    var itemModules: Int = 0,
    var resizedItemModules: Int = 0,
    var liquidModules: Int = 0,
    var resizedLiquidModules: Int = 0,
    var resetLiquidCurrents: Int = 0,
    var buildingHealthStats: Int = 0,
    var unitStats: Int = 0,
    var fixedPowerFlags: Int = 0,
    var invalidPowerLinks: Int = 0,
    var invalidPowerConsumers: Int = 0,
    var beamNodesReset: Int = 0,
    var stalePowerGraphsCleared: Int = 0,
    var powerGraphsRebuilt: Int = 0,
) {
    fun total(): Int = powerModules + detachedPowerModules + itemModules + resizedItemModules + liquidModules +
        resizedLiquidModules + resetLiquidCurrents + buildingHealthStats + unitStats + fixedPowerFlags +
        invalidPowerLinks + invalidPowerConsumers + beamNodesReset + stalePowerGraphsCleared + powerGraphsRebuilt
}

private data class ContentModuleRepairStats(
    var itemModules: Int = 0,
    var resizedItemModules: Int = 0,
    var liquidModules: Int = 0,
    var resizedLiquidModules: Int = 0,
    var resetLiquidCurrents: Int = 0,
) {
    fun total(): Int = itemModules + resizedItemModules + liquidModules + resizedLiquidModules + resetLiquidCurrents

    fun add(other: ContentModuleRepairStats) {
        itemModules += other.itemModules
        resizedItemModules += other.resizedItemModules
        liquidModules += other.liquidModules
        resizedLiquidModules += other.resizedLiquidModules
        resetLiquidCurrents += other.resetLiquidCurrents
    }

    fun summary(): String =
        "items=$itemModules, itemArrays=$resizedItemModules, liquids=$liquidModules, " +
            "liquidArrays=$resizedLiquidModules, liquidCurrent=$resetLiquidCurrents"
}

private var contentModuleGuardPendingStats = ContentModuleRepairStats()

// v159 运行时新增 Item 后，旧建筑和 ItemModule.empty 可能仍保留旧数组长度。
// CoreBuild.onProximityUpdate 会遍历新 content.items() 并直接按 ID 读取，因此必须就地调整数组。
// 这里除数组外一并修正 total/takeRotation；既保留核心/仓库共享模块的引用，也保证缩容后的内部状态有效。
private val itemModuleItemsField by lazy {
    ItemModule::class.java.getDeclaredField("items").apply { trySetAccessible() }
}
private val itemModuleTotalField by lazy {
    ItemModule::class.java.getDeclaredField("total").apply { trySetAccessible() }
}
private val itemModuleTakeRotationField by lazy {
    ItemModule::class.java.getDeclaredField("takeRotation").apply { trySetAccessible() }
}
private val liquidModuleLiquidsField by lazy {
    LiquidModule::class.java.getDeclaredField("liquids").apply { trySetAccessible() }
}

private fun resizeItemModuleForCurrentContent(module: ItemModule): Boolean {
    val targetSize = Vars.content.items().size
    if (module.length() == targetSize) return false

    val oldItems = itemModuleItemsField.get(module) as? IntArray
        ?: error("ItemModule.items 不是 int[]")
    val resized = oldItems.copyOf(targetSize)
    itemModuleItemsField.set(module, resized)
    val total = resized.fold(0L) { sum, amount -> sum + amount.toLong() }
        .coerceIn(0L, Int.MAX_VALUE.toLong())
        .toInt()
    itemModuleTotalField.setInt(module, total)
    val oldRotation = itemModuleTakeRotationField.getInt(module)
    itemModuleTakeRotationField.setInt(module, if (targetSize <= 0) 0 else oldRotation.coerceAtLeast(0) % targetSize)
    module.stopFlow()
    return true
}

private fun repairLiquidModuleForCurrentContent(module: LiquidModule): Pair<Boolean, Boolean> {
    val targetSize = Vars.content.liquids().size
    val oldSize = (liquidModuleLiquidsField.get(module) as? FloatArray)?.size
        ?: error("LiquidModule.liquids 不是 float[]")
    module.checkArrayCapacity(targetSize)
    if (oldSize != targetSize) module.stopFlow()

    val current = module.current()
    val currentId = current.id.toInt()
    val currentValid = currentId in 0 until targetSize && Vars.content.liquid(currentId) === current
    if (!currentValid && targetSize > 0) {
        // add(0) 只更新 current，不会清空其他原版液体存量。
        module.add(Vars.content.liquid(0), 0f)
        module.stopFlow()
    }
    return (oldSize != targetSize) to !currentValid
}

private fun validateContentModuleCapacities(builds: List<Building>) {
    val itemCount = Vars.content.items().size
    val liquidCount = Vars.content.liquids().size
    val failures = mutableListOf<String>()
    if (ItemModule.empty.length() != itemCount) {
        failures += "ItemModule.empty=${ItemModule.empty.length()}/$itemCount"
    }
    builds.forEach { build ->
        build.items?.let { module ->
            if (module.length() != itemCount) failures += "items:${build.block.name}@${build.tileX()},${build.tileY()}=${module.length()}/$itemCount"
        }
        build.liquids?.let { module ->
            val length = (liquidModuleLiquidsField.get(module) as? FloatArray)?.size ?: -1
            if (length != liquidCount) failures += "liquids:${build.block.name}@${build.tileX()},${build.tileY()}=$length/$liquidCount"
            val current = module.current()
            val currentId = current.id.toInt()
            if (currentId !in 0 until liquidCount || Vars.content.liquid(currentId) !== current) {
                failures += "liquidCurrent:${build.block.name}@${build.tileX()},${build.tileY()}=${current.name}"
            }
        }
    }
    if (failures.isNotEmpty()) {
        // 兼容口径（2026-10-16 用户确认）：运行态修复不完整不再中断整次 CP/DP 加载，只记警告。
        logger.warning(
            "动态Content模块容量修复未完成（已降级为警告）：${failures.take(5).joinToString("；")}" +
                if (failures.size > 5) " 等${failures.size}处" else ""
        )
    }
}

private fun currentReachableBuildings(): List<Building> {
    val seen = IdentityHashMap<Building, Boolean>()
    val builds = mutableListOf<Building>()

    fun add(build: Building?) {
        if (build != null && seen.put(build, true) == null) builds += build
    }

    // Groups.build 只包含当前活跃实体；部分大型地图会暂时移出建筑，稍后再把同一个旧 Building 加回。
    Groups.build.toList().forEach(::add)
    Vars.world.tiles?.forEach { tile -> add(tile.build) }
    return builds
}

/**
 * 只修复物品/液体模块容量，不触碰电网、血量等较重状态。
 *
 * DataManager.load 返回后，部分地图逻辑仍可能把按旧 Content 数量反序列化的 Building 加回 Groups.build；
 * 因此这个函数既用于 DP 变更前后的一次性修复，也用于变更后的短期逐 tick 守护。
 */
private fun repairCurrentContentModuleCapacities(
    builds: List<Building> = currentReachableBuildings(),
    validate: Boolean = true,
): ContentModuleRepairStats {
    val stats = ContentModuleRepairStats()
    val repairedItemModules = IdentityHashMap<ItemModule, Boolean>()
    val repairedLiquidModules = IdentityHashMap<LiquidModule, Boolean>()

    fun repairItemModule(module: ItemModule) {
        if (repairedItemModules.put(module, true) == null && resizeItemModuleForCurrentContent(module)) {
            stats.resizedItemModules++
        }
    }

    fun repairLiquidModule(module: LiquidModule) {
        if (repairedLiquidModules.put(module, true) != null) return
        val (resized, resetCurrent) = repairLiquidModuleForCurrentContent(module)
        if (resized) stats.resizedLiquidModules++
        if (resetCurrent) stats.resetLiquidCurrents++
    }

    // 无核心队伍会返回这个全局空模块，它同样是在服务端启动时按当时的物品数创建的。
    repairItemModule(ItemModule.empty)
    builds.forEach { build ->
        if (build.block.hasItems && build.items == null) {
            build.items = ItemModule()
            stats.itemModules++
        }
        build.items?.let(::repairItemModule)

        if (build.block.hasLiquids && build.liquids == null) {
            build.liquids = LiquidModule()
            stats.liquidModules++
        }
        build.liquids?.let(::repairLiquidModule)
    }

    if (validate) validateContentModuleCapacities(builds)
    return stats
}

private fun logContentModuleRepair(prefix: String, reason: String, stats: ContentModuleRepairStats) {
    if (stats.total() <= 0) return
    logger.info("$prefix${if (reason.isBlank()) "" else " ($reason)"}: ${stats.summary()}")
}

private fun repairContentModulesBeforeDataReload(reason: String) {
    val stats = repairCurrentContentModuleCapacities()
    logContentModuleRepair("外部DP注销前模块容量预修复", reason, stats)
}

private fun armContentModuleCapacityGuard(reason: String) {
    val duration = contentModuleGuardMillis.coerceAtLeast(0L)
    if (duration <= 0L) return
    val now = System.currentTimeMillis()
    val deadline = if (duration >= Long.MAX_VALUE - now) Long.MAX_VALUE else now + duration
    contentModuleGuardUntilMillis = maxOf(contentModuleGuardUntilMillis, deadline)
    contentModuleGuardReason = reason
}

private fun flushContentModuleGuardRepairs(now: Long = System.currentTimeMillis()) {
    if (contentModuleGuardPendingStats.total() <= 0) return
    logContentModuleRepair("外部DP短期模块容量守护修复", contentModuleGuardReason, contentModuleGuardPendingStats)
    contentModuleGuardPendingStats = ContentModuleRepairStats()
    contentModuleGuardLastLogMillis = now
}

private data class ExistingBuildStatSnapshot(
    val blockHealth: Float,
    val maxHealth: Float,
)

private data class ExistingUnitStatSnapshot(
    val typeHealth: Float,
    val maxHealth: Float,
    val typeArmor: Float,
    val armor: Float,
    val typeHitSize: Float,
    val hitSize: Float,
    val typeDrag: Float,
    val drag: Float,
)

private fun captureExistingBuildStats(): Map<Int, ExistingBuildStatSnapshot> =
    Groups.build.toList().associate { build ->
        build.pos() to ExistingBuildStatSnapshot(
            blockHealth = build.block.health.toFloat(),
            maxHealth = build.maxHealth,
        )
    }

private fun captureExistingUnitStats(): Map<Int, ExistingUnitStatSnapshot> =
    Groups.unit.toList().associate { unit ->
        unit.id to ExistingUnitStatSnapshot(
            typeHealth = unit.type.health,
            maxHealth = unit.maxHealth,
            typeArmor = unit.type.armor,
            armor = unit.armor,
            typeHitSize = unit.type.hitSize,
            hitSize = unit.hitSize,
            typeDrag = unit.type.drag,
            drag = unit.drag,
        )
    }

private fun nearlyEqual(a: Float, b: Float, epsilon: Float = 0.01f): Boolean =
    kotlin.math.abs(a - b) <= epsilon

private fun scaledHealthAfterMaxChange(currentHealth: Float, oldMax: Float, newMax: Float): Float {
    if (oldMax <= 0f || currentHealth.isNaN() || currentHealth.isInfinite()) return newMax
    val ratio = currentHealth / oldMax
    if (ratio.isNaN() || ratio.isInfinite()) return newMax
    return (newMax * ratio).coerceAtLeast(0f)
}

private fun validPowerBuild(build: Building?): Boolean =
    build != null && build.isValid && build.tile != null && build.block.hasPower && build.power != null

private fun removeInvalidPowerGraphEntries(graph: PowerGraph, stats: CpWorldRepairStats) {
    fun removeInvalid(seq: Seq<Building>, consumerList: Boolean = false, invalid: (Building?) -> Boolean) {
        var i = seq.size - 1
        while (i >= 0) {
            val build = seq.get(i)
            if (invalid(build)) {
                seq.remove(i)
                if (consumerList) stats.invalidPowerConsumers++
            }
            i--
        }
    }

    removeInvalid(graph.all) { build -> !validPowerBuild(build) || build?.power?.graph != graph }
    removeInvalid(graph.producers) { build ->
        !validPowerBuild(build) || build?.power?.graph != graph || !build.block.outputsPower
    }
    removeInvalid(graph.consumers, consumerList = true) { build ->
        !validPowerBuild(build) || build?.power?.graph != graph || !build.block.consumesPower || build.block.consPower == null
    }
    removeInvalid(graph.batteries) { build ->
        !validPowerBuild(build) || build?.power?.graph != graph || !build.block.outputsPower || !build.block.consumesPower || build.block.consPower == null
    }
}

private fun repairExistingBuildingModulesAfterCp(
    reason: String = "",
    buildStatsBeforePatch: Map<Int, ExistingBuildStatSnapshot> = emptyMap(),
    unitStatsBeforePatch: Map<Int, ExistingUnitStatSnapshot> = emptyMap(),
): CpWorldRepairStats {
    val stats = CpWorldRepairStats()
    val builds = Groups.build.toList()
    val oldGraphs = linkedSetOf<PowerGraph>()
    builds.forEach { build -> build.power?.graph?.let { oldGraphs += it } }
    Groups.powerGraph.toList().forEach { updater -> updater.graph()?.let { oldGraphs += it } }
    val fixedPowerFlagBlocks = mutableSetOf<String>()

    // 模块容量同时覆盖 tile.build 中暂时未加入 Groups.build 的建筑；电网等重修仍只处理活跃实体。
    val moduleStats = repairCurrentContentModuleCapacities()
    stats.itemModules += moduleStats.itemModules
    stats.resizedItemModules += moduleStats.resizedItemModules
    stats.liquidModules += moduleStats.liquidModules
    stats.resizedLiquidModules += moduleStats.resizedLiquidModules
    stats.resetLiquidCurrents += moduleStats.resetLiquidCurrents

    // CP加载/卸载/回滚可能改动 Block.consPower，却没有同步 consumesPower 标记；原版 PowerGraph.distributePower
    // 会直接读取 consPower.buffered。先修正该不一致，否则旧图或重建图下一tick都可能 NPE 崩服。
    Vars.content.blocks().forEach { block ->
        val shouldConsumePower = block.consPower != null
        if (block.consumesPower != shouldConsumePower) {
            block.consumesPower = shouldConsumePower
            if (fixedPowerFlagBlocks.add(block.name)) stats.fixedPowerFlags++
        }
    }

    // CP热重载会修改Block的hasPower/hasItems/hasLiquids等字段，但已存在建筑的模块是在建筑创建时生成的。
    // 若某个建筑被CP改成有电力模块，而旧Building.power仍为null，BeamNode会在下一tick连接它时NPE崩服。
    builds.forEach { build ->
        if (!build.block.hasPower && build.power != null) {
            build.power.graph?.removeList(build)
            build.power.links?.clear()
            build.power = null
            stats.detachedPowerModules++
        }
        if (build.block.hasPower && build.power == null) {
            build.power = PowerModule()
            stats.powerModules++
        }
        // 已存在建筑的maxHealth同样是在创建时从block.health拷贝的；CP改炮台/建筑血量后，不拆重建不会同步。
        // 为避免破坏地图脚本/技能刻意改过的建筑血量，只同步“看起来仍是原版/上一个CP默认血量”的建筑，
        // 即：热重载前 build.maxHealth ~= 热重载前 block.health。血量按百分比缩放，保留受损程度。
        val before = buildStatsBeforePatch[build.pos()]
        val newMaxHealth = build.block.health.toFloat()
        if (before != null &&
            !nearlyEqual(before.blockHealth, newMaxHealth) &&
            nearlyEqual(before.maxHealth, before.blockHealth) &&
            !nearlyEqual(build.maxHealth, newMaxHealth)
        ) {
            build.health = scaledHealthAfterMaxChange(build.health, build.maxHealth, newMaxHealth)
            build.maxHealth = newMaxHealth
            stats.buildingHealthStats++
        }
    }

    Groups.unit.toList().forEach { unit ->
        val before = unitStatsBeforePatch[unit.id] ?: return@forEach
        val type = unit.type
        val typeChanged = !nearlyEqual(before.typeHealth, type.health) ||
            !nearlyEqual(before.typeArmor, type.armor) ||
            !nearlyEqual(before.typeHitSize, type.hitSize) ||
            !nearlyEqual(before.typeDrag, type.drag)
        val unitLooksDefault = nearlyEqual(before.maxHealth, before.typeHealth) &&
            nearlyEqual(before.armor, before.typeArmor) &&
            nearlyEqual(before.hitSize, before.typeHitSize) &&
            nearlyEqual(before.drag, before.typeDrag)

        if (typeChanged && unitLooksDefault) {
            val oldMaxHealth = unit.maxHealth
            if (!nearlyEqual(oldMaxHealth, type.health)) {
                unit.health = scaledHealthAfterMaxChange(unit.health, oldMaxHealth, type.health)
                unit.maxHealth = type.health
            }
            unit.armor = type.armor
            unit.hitSize = type.hitSize
            unit.drag = type.drag
            stats.unitStats++
        }
    }

    // BeamNode内部还缓存了四个方向的Building引用。CP切换后这些引用可能指向“现在不再有power模块”的旧建筑，
    // 因此先断开梁节点缓存，随后用updateDirections重新搜索，避免下一tick进入BeamNode.updateDirections时崩溃。
    builds.forEach { build ->
        val beam = build as? BeamNode.BeamNodeBuild ?: return@forEach
        val power = beam.power
        if (power != null) {
            var i = power.links.size - 1
            while (i >= 0) {
                val other = Vars.world.build(power.links.get(i))
                other?.power?.links?.removeValue(beam.pos())
                i--
            }
            if (power.links.size > 0) {
                stats.invalidPowerLinks += power.links.size
                power.links.clear()
            }
        }
        for (i in beam.links.indices) beam.links[i] = null
        for (i in beam.dests.indices) beam.dests[i] = null
        beam.lastChange = -2
        stats.beamNodesReset++
    }

    // 清理普通电力链接中指向无效/无power模块/跨队的目标，避免回滚或再次热重载后留下坏链。
    builds.forEach { build ->
        val power = build.power ?: return@forEach
        var i = power.links.size - 1
        while (i >= 0) {
            val other = Vars.world.build(power.links.get(i))
            val invalid = other == null || other.power == null || !other.block.hasPower || other.team != build.team
            if (invalid) {
                power.links.removeIndex(i)
                other?.power?.links?.removeValue(build.pos())
                stats.invalidPowerLinks++
            }
            i--
        }
    }

    // 重新分配电网。只在CP加载/卸载时执行，避免已有PowerGraph里残留旧Block分类。
    // 旧 PowerGraphUpdater 即使不再被建筑引用，也会继续被 Groups.powerGraph 更新；因此先整体清掉旧图实体，
    // 再让所有仍有电力模块的建筑从干净的新图开始 reflow。
    builds.forEach { build ->
        val power = build.power ?: return@forEach
        if (build.block.hasPower) {
            power.init = false
            power.graph = null
        }
    }
    oldGraphs.forEach { graph ->
        runCatching {
            graph.clear()
            stats.stalePowerGraphsCleared++
        }
    }
    builds.forEach { build ->
        val power = build.power ?: return@forEach
        if (build.block.hasPower && !power.init) {
            PowerGraph().reflow(build)
            stats.powerGraphsRebuilt++
        }
    }
    Groups.powerGraph.toList().forEach { updater ->
        updater.graph()?.let { removeInvalidPowerGraphEntries(it, stats) }
    }

    val beamFailures = mutableListOf<String>()
    builds.forEach { build ->
        val beam = build as? BeamNode.BeamNodeBuild ?: return@forEach
        if (beam.power == null) return@forEach
        runCatching { beam.updateDirections() }
            .onFailure { error ->
                beamFailures += "${beam.block.name}@${beam.tileX()},${beam.tileY()}: ${error.message ?: error.javaClass.simpleName}"
            }
    }
    if (beamFailures.isNotEmpty()) {
        // 兼容口径（2026-10-16 用户确认）：后梁节点校验失败只记警告，不中断加载（内容问题由作者自查）。
        logger.warning("CP后梁节点电力校验失败（已降级为警告）：${beamFailures.take(3).joinToString("；")}${if (beamFailures.size > 3) " 等${beamFailures.size}处" else ""}")
    }

    if (stats.total() > 0) {
        logger.info(
            "外部CP建筑模块兼容修复${if (reason.isBlank()) "" else " ($reason)"}: " +
                "power=${stats.powerModules}, detachedPower=${stats.detachedPowerModules}, items=${stats.itemModules}, " +
                "itemArrays=${stats.resizedItemModules}, liquids=${stats.liquidModules}, liquidArrays=${stats.resizedLiquidModules}, " +
                "liquidCurrent=${stats.resetLiquidCurrents}, " +
                "buildHealth=${stats.buildingHealthStats}, unitStats=${stats.unitStats}, flags=${stats.fixedPowerFlags}, " +
                "links=${stats.invalidPowerLinks}, consumers=${stats.invalidPowerConsumers}, beams=${stats.beamNodesReset}, " +
                "oldGraphs=${stats.stalePowerGraphsCleared}, graphs=${stats.powerGraphsRebuilt}"
        )
    }
    return stats
}

/**
 * 本次加载读到的语言包原文（IdentityHashMap：只对活着的资产有效）。
 * 跨包/包内合并语言包时要用到它；基础资产（地图/存档内嵌）拿不到原文，走"两份都加载"的降级路径。
 */
private val bundleTexts = java.util.IdentityHashMap<BundleAsset, String>()

/** 取回本次读到的语言包原文；拿不到（例如基础资产）返回 null。 */
private fun bundleTextOf(asset: DataAsset): String? = (asset as? BundleAsset)?.let { bundleTexts[it] }

/**
 * 合并两份 bundle 文本：**同名键后一份覆盖前一份**，其余键取并集。
 *
 * DP 作者要求（2026-10-16）：多个包各自带 `bundles/bundle_zh_CN.properties` 时应当合并生效，而不是互相挤掉。
 * 这里按行合并、保留原始文本 —— 不用 `java.util.Properties`，避免它把中文转义成 `\uXXXX` 让客户端显示乱码。
 */
private fun mergeBundleTexts(base: String, extra: String): String {
    val merged = LinkedHashMap<String, String>() // key -> 原始行
    fun collect(text: String) {
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) return@forEach
            val key = trimmed.substringBefore('=').substringBefore(':').trim()
            if (key.isEmpty()) return@forEach
            merged[key] = line.trimEnd()
        }
    }
    collect(base)
    collect(extra)
    return merged.values.joinToString("\n")
}

private fun dataAssetPathKey(asset: DataAsset): String =
    "${asset.getType().name.lowercase(Locale.ROOT)}:${asset.path.lowercase(Locale.ROOT)}"

private fun dataAssetNameKey(asset: DataAsset): String? =
    if (asset is PatchAsset) null else "${asset.getType().name.lowercase(Locale.ROOT)}:${asset.name.lowercase(Locale.ROOT)}"

private fun isGeneratedImageAsset(asset: DataAsset): Boolean =
    asset is ImageAsset && asset.path.startsWith("generated/")

private fun isV159GeneratedImagePair(first: DataAsset, second: DataAsset): Boolean =
    first is ImageAsset && second is ImageAsset &&
        first.name == second.name &&
        isGeneratedImageAsset(first) != isGeneratedImageAsset(second)

private fun externalAssetRecords(): List<LoadedExternalCp> = loadedExternalCps.values.toList()

private fun baseAssetsExcluding(records: Collection<LoadedExternalCp>): List<DataAsset> {
    val externalAssets = records.flatMap { it.assets }
    val ownedPaths = externalAssets.mapTo(hashSetOf(), ::dataAssetPathKey)
    val remainingPatchCounts = externalAssets.filterIsInstance<PatchAsset>()
        .groupingBy { it.patch }.eachCount().toMutableMap()
    val current = Vars.state.data.allAssets.toList().toMutableList()

    // Normally the original asset objects and paths are still present. Remove those first.
    var index = current.lastIndex
    while (index >= 0) {
        val asset = current[index]
        if (dataAssetPathKey(asset) in ownedPaths) {
            current.removeAt(index)
            if (asset is PatchAsset) {
                val left = (remainingPatchCounts[asset.patch] ?: 0) - 1
                if (left <= 0) remainingPatchCounts.remove(asset.patch) else remainingPatchCounts[asset.patch] = left
            }
        }
        index--
    }

    // contentsTweaker.reloadPatches may recreate PatchAsset objects with random paths. In that case,
    // remove only the last N matching patch strings, preserving an older identical map/server patch.
    remainingPatchCounts.forEach { (patch, count) ->
        repeat(count) {
            val patchIndex = current.indexOfLast { it is PatchAsset && it.patch == patch }
            if (patchIndex >= 0) current.removeAt(patchIndex)
        }
    }
    return current
}

/**
 * 合并"基础资产（地图/服务端）"+ 各外部CP的资产。
 *
 * 兼容口径（2026-10-16，生产日志驱动）：**任何单个资产冲突都不再让整包失败**。
 * 旧实现遇到重复路径/重名就直接抛 `IllegalArgumentException`，于是"包里带了个
 * `bundles/bundle_zh_CN.properties` 或 `sounds/explosionbig.ogg` 与别人撞名"就会让整个 DP 加载失败
 * （生产上反复出现"外部CP加载失败 … 数据资产路径冲突"）。现在：
 * - bundles 目录：可合并资产，两份都保留（后加载的同名键覆盖先加载的）；
 * - 其它同路径资产：保留先加载的那份，后加载的跳过并记录；
 * - 贴图重名但不同路径：两份都保留交给打包器（v159 规则下 generated 版优先），只记一条警告；
 * - 其它重名（content 等）：保留先加载的那份。
 * 所有冲突都以警告列表返回，由调用方汇总进"加载警告"。
 */
private fun mergedDataAssets(
    base: List<DataAsset>,
    records: Collection<LoadedExternalCp>,
): Pair<List<DataAsset>, List<String>> {
    val warnings = mutableListOf<String>()
    val out = mutableListOf<DataAsset>()
    val pathOwners = linkedMapOf<String, String>()
    val nameOwners = linkedMapOf<String, String>()
    val nameOwnerRecords = linkedMapOf<String, LoadedExternalCp?>()
    val nameAssets = linkedMapOf<String, DataAsset>()
    val acceptedGeneratedImagePairs = hashSetOf<String>()
    val acceptedNameAliases = hashSetOf<String>()

    fun add(asset: DataAsset, owner: String, ownerRecord: LoadedExternalCp?) {
        val external = ownerRecord != null
        val pathKey = dataAssetPathKey(asset)
        val pathConflict = pathOwners[pathKey]
        if (external && pathConflict != null) {
            if (asset is BundleAsset) {
                // 语言包可合并：能拿到两份原文时就**真的合并**（后加载的覆盖同名键），
                // 否则（例如基础资产来自地图/存档）退回"两份都加载"，由 DataManager 顺序合并。
                val previous = out.firstOrNull { dataAssetPathKey(it) == pathKey } as? BundleAsset
                val previousText = previous?.let { bundleTextOf(it) }
                val extraText = bundleTextOf(asset)
                if (previous != null && previousText != null && extraText != null) {
                    val merged = mergeBundleTexts(previousText, extraText)
                    previous.updateData(merged.toByteArray(Charsets.UTF_8))
                    bundleTexts[previous] = merged
                    warnings += "语言包已合并（$owner 覆盖同名键）：${asset.getFullPath()}（$pathConflict 与 $owner）"
                } else {
                    warnings += "资产路径重复，已按可合并资产处理：${asset.getFullPath()}（$pathConflict 与 $owner）"
                    out += asset
                }
                pathOwners[pathKey] = "$pathConflict+$owner"
                return
            } else {
                warnings += "资产路径重复，已跳过（保留先加载的）：${asset.getFullPath()}（$pathConflict 优先于 $owner）"
            }
            return
        }
        val nameKey = dataAssetNameKey(asset)
        val nameConflict = nameKey?.let(nameOwners::get)
        if (external && nameConflict != null && nameKey != null) {
            // Mindustry v159 intentionally keeps generated sprites beside their source sprites.
            // DataImagePacker prioritizes generated/** and omits the ordinary same-name image.
            val generatedImagePair = nameOwnerRecords[nameKey] === ownerRecord &&
                nameKey !in acceptedGeneratedImagePairs &&
                nameAssets[nameKey]?.let { isV159GeneratedImagePair(it, asset) } == true
            when {
                generatedImagePair -> {
                    acceptedGeneratedImagePairs += nameKey
                    out += asset
                }

                asset is ImageAsset && acceptedNameAliases.add(nameKey) -> {
                    // 重名贴图不再判死整包：两份都交给打包器（v159 规则 generated 优先），只记一条警告
                    warnings += "同名贴图（不同路径）：${asset.getFullPath()} 与 ${nameAssets[nameKey]?.getFullPath()}；打包器按 v159 规则取其一"
                    out += asset
                }

                else -> {
                    warnings += "资产名称重复，已跳过（保留先加载的）：${asset.name}（$nameConflict 优先于 $owner）"
                    return
                }
            }
        } else {
            out += asset
        }
        pathOwners[pathKey] = owner
        if (nameKey != null && nameConflict == null) {
            nameOwners[nameKey] = owner
            nameOwnerRecords[nameKey] = ownerRecord
            nameAssets[nameKey] = asset
        }
    }

    base.forEach { add(it, "当前地图/服务端", null) }
    records.forEach { record -> record.assets.forEach { add(it, record.fileName, record) } }
    return out to warnings
}

private fun applyDataAssetsAndSanitize(assets: List<DataAsset>, externalAssets: List<DataAsset>, reason: String): List<String> {
    val buildStatsBeforePatch = captureExistingBuildStats()
    val unitStatsBeforePatch = captureExistingUnitStats()
    val seq = Seq<DataAsset>()
    assets.forEach { seq.add(it) }
    seq.sort()
    repairContentModulesBeforeDataReload(reason)
    with(contentsTweaker) { prepareForDataAssetReload(reason) }
    Vars.state.data.load(seq)
    with(contentsTweaker) { refreshDynamicContentRuntimeCaches(reason) }
    armContentModuleCapacityGuard(reason)

    val failures = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    externalAssets.forEach { asset ->
        when (asset) {
            is PatchAsset -> {
                if (asset.error) failures += "patch失败：${asset.path}"
                asset.warnings.forEach { warnings += "${asset.path}: $it" }
            }
            is ContentAsset -> {
                if (asset.errored) failures += "content失败：${asset.getFullPath()}"
                asset.warnings.forEach { warnings += "${asset.getFullPath()}: $it" }
            }
        }
        if (!asset.isAlwaysEmbedded && !asset.isCached) failures += "资产缓存缺失：${asset.getFullPath()}"
    }
    if (failures.isNotEmpty()) {
        // 兼容口径（2026-10-16 用户确认）：内容/结构类判断尽量放宽，patch/content 失败不再让整包失败，
        // 统一转成加载警告（作者可在加载日志/管理菜单里自查），避免"一个文件写错就让整个 DP 用不了"。
        warnings += "本次有 ${failures.size} 项未能生效（已按兼容口径跳过，未中断加载）：" + failures.take(8).joinToString("；")
    }
    repairExistingBuildingModulesAfterCp(reason, buildStatsBeforePatch, unitStatsBeforePatch)
    sanitizeInvalidTurretAmmo(reason)
    // 降级可见：native 路径失败时整包用的是旧版 patcher，贴图/字段类补丁会失效（"贴图为空"的常见原因之一），
    // 只看日志很容易漏，这里并入该包的加载警告/管理菜单。
    val engineNote = with(contentsTweaker) { patchEngineInfo }
    if (engineNote != "native") {
        warnings += "本次补丁走的是$engineNote：贴图/字段类补丁可能不生效（例如 DP 贴图为空），建议查上游 DataAsset 路径为何不可用"
    }
    return warnings.distinct()
}

private fun restoreDataAssetsAfterFailure(previousAssets: List<DataAsset>, reason: String) {
    val buildStatsBeforePatch = captureExistingBuildStats()
    val unitStatsBeforePatch = captureExistingUnitStats()
    val seq = Seq<DataAsset>()
    previousAssets.forEach { seq.add(it) }
    seq.sort()
    repairContentModulesBeforeDataReload(reason)
    with(contentsTweaker) { prepareForDataAssetReload(reason) }
    Vars.state.data.load(seq)
    with(contentsTweaker) { refreshDynamicContentRuntimeCaches(reason) }
    armContentModuleCapacityGuard(reason)
    repairExistingBuildingModulesAfterCp(reason, buildStatsBeforePatch, unitStatsBeforePatch)
    sanitizeInvalidTurretAmmo(reason)
}

private fun mutateExternalCp(action: () -> ExternalCpResult): ExternalCpResult {
    if (cpMutationInProgress) return ExternalCpResult(false, "[yellow]已有CP加载/卸载操作正在执行，请稍后重试。")
    cpMutationInProgress = true
    return try {
        action()
    } finally {
        cpMutationInProgress = false
    }
}

private suspend fun sendWorldDataCompat(player: mindustry.gen.Player) {
    with(worldResync) { resyncWorldAndAssets(player, "外部CP热重载") }
}

private fun syncWorldAfterExternalCpChange(reason: String, delayMillis: Long = worldSyncDelayMillis) {
    val players = Groups.player.toList().filter { it.con != null && !it.isLocal }
    if (players.isEmpty()) return
    launch(Dispatchers.game) {
        players.forEachIndexed { index, player ->
            if (index > 0) delay(delayMillis.coerceAtLeast(0L))
            runCatching {
                if (player.con != null) {
                    sendWorldDataCompat(player)
                }
            }.onFailure {
                logger.warning("外部CP同步玩家 ${player.plainName()} 失败($reason): ${it.message}")
            }
        }
    }
}

private fun applyExternalCp(cp: ExternalCpFile, operator: String): ExternalCpResult {
    return mutateExternalCp {
        mapDpPolicyError(cp)?.let { return@mutateExternalCp ExternalCpResult(false, it) }
        val key = fileKey(cp.name)
        val readResult = try {
            readExternalCpPatch(cp)
        } catch (t: Throwable) {
            logger.warning("外部CP读取失败 ${cp.name}: ${t.stackTraceToString()}")
            return@mutateExternalCp ExternalCpResult(false, "[red]读取外部CP失败：[white]${safeMessage(t.message ?: t.javaClass.simpleName)}")
        }
        val previousAssets = Vars.state.data.allAssets.toList()
        val previousLoaded = LinkedHashMap(loadedExternalCps)
        val wasReload = loadedExternalCps.containsKey(key)
        val baseAssets = baseAssetsExcluding(previousLoaded.values)
        val provisional = LoadedExternalCp(
            fileName = cp.name,
            displayName = cp.displayName,
            assets = readResult.assets,
            preview = readResult.preview,
            parseMode = readResult.parseMode,
            assetSummary = readResult.assetSummary,
            loadedAt = Instant.now(),
            operator = operator,
            warnings = readResult.warnings,
        )
        loadedExternalCps[key] = provisional

        runCatching {
            val (merged, mergeWarnings) = mergedDataAssets(baseAssets, externalAssetRecords())
            val runtimeWarnings = applyDataAssetsAndSanitize(merged, externalAssetRecords().flatMap { it.assets }, "外部CP加载:${cp.name}")
            val warnings = (readResult.warnings + mergeWarnings + runtimeWarnings).distinct()
            loadedExternalCps[key] = provisional.copy(warnings = warnings)
            warnings.take(12).forEach { warning -> logger.warning("外部CP ${cp.name} 加载警告: $warning") }
            if (warnings.size > 12) logger.warning("外部CP ${cp.name} 另有 ${warnings.size - 12} 条加载警告，请在管理菜单查看")
            syncWorldAfterExternalCpChange("加载:${cp.name}", readResult.syncDelayMillis)
            logger.info("外部CP已${if (wasReload) "热重载" else "加载"}: ${cp.name} by $operator parse=${readResult.parseMode} assets=${readResult.assetSummary} slow=${readResult.slowSync} warnings=${warnings.size}")
            val warnText = if (warnings.isEmpty()) "" else "\n[yellow]该CP加载后有 ${warnings.size} 条警告，可在管理菜单查看。"
            val slowText = readResult.notice.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""
            ExternalCpResult(true, "[green]外部CP已${if (wasReload) "热重载" else "加载"}：[gold]${cp.displayName}[]$warnText$slowText\n[gray]格式：${readResult.parseMode}；资产：${readResult.assetSummary}；已串行同步世界数据。")
        }.getOrElse { error ->
            loadedExternalCps.clear()
            loadedExternalCps.putAll(previousLoaded)
            runCatching {
                restoreDataAssetsAfterFailure(previousAssets, "外部CP失败回滚:${cp.name}")
                syncWorldAfterExternalCpChange("加载失败回滚:${cp.name}", readResult.syncDelayMillis)
            }.onFailure { rollback -> logger.warning("外部CP回滚失败 ${cp.name}: ${rollback.stackTraceToString()}") }
            logger.warning("外部CP加载失败 ${cp.name}: ${error.stackTraceToString()}")
            ExternalCpResult(false, "[red]外部CP加载失败：[white]${safeMessage(error.message ?: error.javaClass.simpleName)}\n[gray]阶段：合并/应用/校验v159数据资产；格式：${readResult.parseMode}；已尝试恢复完整加载前资产。")
        }
    }
}

private fun unloadExternalCp(key: String, operator: String): ExternalCpResult {
    return mutateExternalCp {
        val record = loadedExternalCps[key]
            ?: return@mutateExternalCp ExternalCpResult(false, "[yellow]该外部CP当前未加载。")
        val previousAssets = Vars.state.data.allAssets.toList()
        val previousLoaded = LinkedHashMap(loadedExternalCps)
        val baseAssets = baseAssetsExcluding(previousLoaded.values)
        loadedExternalCps.remove(key)
        runCatching {
            val (merged, mergeWarnings) = mergedDataAssets(baseAssets, externalAssetRecords())
            mergeWarnings.forEach { logger.warning("外部CP卸载 ${record.fileName} 资产合并警告: $it") }
            applyDataAssetsAndSanitize(merged, externalAssetRecords().flatMap { it.assets }, "外部CP卸载:${record.fileName}")
            syncWorldAfterExternalCpChange("卸载:${record.fileName}")
            logger.info("外部CP已卸载: ${record.fileName} by $operator assets=${record.assetSummary}")
            ExternalCpResult(true, "[green]已卸载外部CP：[gold]${record.displayName}\n[gray]已恢复其补丁、内容与资产，并串行同步世界数据。")
        }.getOrElse { error ->
            loadedExternalCps.clear()
            loadedExternalCps.putAll(previousLoaded)
            runCatching { restoreDataAssetsAfterFailure(previousAssets, "外部CP卸载失败回滚:${record.fileName}") }
                .onFailure { rollback -> logger.warning("外部CP卸载回滚失败: ${rollback.stackTraceToString()}") }
            ExternalCpResult(false, "[red]卸载失败：[white]${safeMessage(error.message ?: error.javaClass.simpleName)}")
        }
    }
}

private fun unloadAllExternalCps(operator: String): ExternalCpResult {
    return mutateExternalCp {
        val records = externalAssetRecords()
        if (records.isEmpty()) return@mutateExternalCp ExternalCpResult(false, "[yellow]当前没有已加载的外部CP。")
        val previousAssets = Vars.state.data.allAssets.toList()
        val previousLoaded = LinkedHashMap(loadedExternalCps)
        val baseAssets = baseAssetsExcluding(records)
        loadedExternalCps.clear()
        runCatching {
            applyDataAssetsAndSanitize(baseAssets, emptyList(), "外部CP全部卸载")
            syncWorldAfterExternalCpChange("全部卸载")
            logger.info("外部CP已全部卸载 by $operator count=${records.size}")
            ExternalCpResult(true, "[green]已卸载全部外部CP：[gold]${records.size}[green] 个。")
        }.getOrElse { error ->
            loadedExternalCps.putAll(previousLoaded)
            runCatching { restoreDataAssetsAfterFailure(previousAssets, "外部CP全部卸载失败回滚") }
                .onFailure { rollback -> logger.warning("外部CP全部卸载回滚失败: ${rollback.stackTraceToString()}") }
            ExternalCpResult(false, "[red]全部卸载失败：[white]${safeMessage(error.message ?: error.javaClass.simpleName)}")
        }
    }
}

private fun externalCpListText(): String {
    val files = listExternalCpFiles()
    val dir = ensureExternalCpDir()
    if (files.isEmpty()) {
        return """
            |[yellow]当前没有可用外部CP文件。
            |[gray]请将 .json / .hjson / .json5 或 v159 .zip CP 放入：
            |[white]${dir.absolutePath}
        """.trimMargin()
    }
    return buildString {
        appendLine("[cyan]外部CP目录：[white]${dir.absolutePath}")
        appendLine("[cyan]可用CP：[white]${files.size} 个  [cyan]已加载：[white]${loadedExternalCps.size} 个")
        appendLine("[cyan]本局DP策略：[white]${mapDpPolicyText()}")
        files.forEach { cp ->
            val loaded = loadedExternalCps[fileKey(cp.name)]
            val state = if (loaded != null) "[green]已加载" else "[gray]未加载"
            appendLine("[gray]${cp.index}. [gold]${cp.displayName} [gray](${cpSizeStatus(cp)} / $state[gray])")
        }
    }.trimEnd()
}

private fun loadedExternalCpText(): String {
    if (loadedExternalCps.isEmpty()) return "[yellow]当前没有已加载的外部CP。"
    return buildString {
        appendLine("[cyan]当前已加载外部CP：[white]${loadedExternalCps.size} 个")
        loadedExternalCps.values.forEachIndexed { index, record ->
            val warn = if (record.warnings.isEmpty()) "[green]正常" else "[yellow]警告${record.warnings.size}"
            appendLine("[gray]${index + 1}. [gold]${record.displayName} [gray]($warn[gray]) by [white]${record.operator}")
        }
    }.trimEnd()
}

/** 供 /cp 快捷入口复用，避免绕过外部CP系统的校验、互斥、回滚与串行重同步。 */
fun serverCpFileListText(): String = externalCpListText()

/** 只读解析外部 CP/DP 规范文件名（支持列表编号、无后缀显示名与完整文件名）。 */
fun resolveServerCpName(input: String): String? = resolveExternalCpFile(input)?.name

/** 地图标签策略：blockAll=true 禁止本局所有DP；allowedTargets=null 表示不限制，非空集合只允许匹配的DP。 */
fun setMapDpPolicy(blockAll: Boolean, allowedTargets: Collection<String>?, source: String) {
    mapDpBlockAll = blockAll
    mapDpAllowedTargets = allowedTargets
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.toSet()
    mapDpPolicySource = source
    logger.info(
        "地图DP策略已更新: " + mapDpPolicyText().replace(Regex("\\[[^\\]]*]"), "") + " source=$source"
    )
}

fun clearMapDpPolicy() {
    mapDpBlockAll = false
    mapDpAllowedTargets = null
    mapDpPolicySource = ""
}

fun mapDpPolicyText(): String = when {
    mapDpBlockAll -> "[yellow]本局禁止所有DP（${mapDpPolicySource}）"
    mapDpAllowedTargets != null -> "[cyan]本局只允许DP：${mapDpAllowedTargets!!.joinToString(", ")}（${mapDpPolicySource}）"
    else -> "[gray]本局未限制DP"
}

/** 供地图标签脚本在 @nodp 时强制撤掉当前已加载的DP。 */
fun unloadAllServerCpsForMapTag(operator: String): String = unloadAllExternalCps(operator).message

private fun mapDpPolicyError(cp: ExternalCpFile): String? {
    if (mapDpBlockAll) {
        return "[yellow]当前地图标签禁止加载所有DP（${mapDpPolicySource}），已拒绝加载 ${cp.displayName}。"
    }
    val allowed = mapDpAllowedTargets ?: return null
    if (allowed.isEmpty()) return null
    val names = setOf(
        cp.index.toString(),
        cp.name.lowercase(),
        cp.displayName.lowercase(),
        stripSupportedExtension(cp.name).lowercase(),
    )
    if (names.any { it in allowed }) return null
    return "[yellow]当前地图只允许加载DP：${allowed.joinToString(", ")}（${mapDpPolicySource}），已拒绝 ${cp.displayName}。"
}

fun loadServerCp(target: String, operator: String): String {
    val cp = resolveExternalCpFile(target)
        ?: return "[red]未找到服务器CP：[white]$target\n${externalCpListText()}"
    return applyExternalCp(cp, operator).message
}

/**
 * 回档（SaveProvider）恢复外部 DP：
 * 若目标外部 DP 的资产已随存档的 patches 段加载进 Vars.state.data，则直接接管登记到
 * loadedExternalCps（并借由读取原包顺带补齐本地缺失的 assetCache），不触发
 * prepareForDataAssetReload 与 DataManager.load，从而保留存档内全部 DP 建筑、单位、物品与规则。
 *
 * 返回 Pair(true, message) 表示已接管或已登记；Pair(false, "") 表示当前世界未完整载入该 DP，
 * 调用方应回退到 loadServerCp 执行常规加载。
 */
fun adoptServerCpIfLoadedInWorld(target: String, operator: String): Pair<Boolean, String> {
    if (cpMutationInProgress) return false to ""
    cpMutationInProgress = true
    return try {
        val cp = resolveExternalCpFile(target) ?: return false to ""
        mapDpPolicyError(cp)?.let { return false to it }
        val key = fileKey(cp.name)
        loadedExternalCps[key]?.let { existing ->
            return true to "[green]外部CP已在当前局生效：[gold]${existing.displayName}"
        }

        val currentAssets = Vars.state.data.allAssets.toList()
        if (currentAssets.isEmpty()) return false to ""

        val readResult = runCatching { readExternalCpPatch(cp) }.getOrNull() ?: return false to ""
        if (readResult.assets.isEmpty()) return false to ""

        val byFullPath = linkedMapOf<String, MutableList<DataAsset>>()
        val patchesByContent = linkedMapOf<String, MutableList<PatchAsset>>()
        val byNameKey = linkedMapOf<String, MutableList<DataAsset>>()
        currentAssets.forEach { asset ->
            byFullPath.getOrPut(asset.getFullPath().lowercase(Locale.ROOT)) { mutableListOf() }.add(asset)
            if (asset is PatchAsset) {
                patchesByContent.getOrPut(asset.patch) { mutableListOf() }.add(asset)
            }
            dataAssetNameKey(asset)?.let { nameKey ->
                byNameKey.getOrPut(nameKey) { mutableListOf() }.add(asset)
            }
        }

        val alreadyClaimed = IdentityHashMap<DataAsset, Boolean>()
        loadedExternalCps.values.forEach { record ->
            record.assets.forEach { alreadyClaimed[it] = true }
        }
        val ownedSeen = IdentityHashMap<DataAsset, Boolean>()
        val ownedAssets = mutableListOf<DataAsset>()
        var directMatches = 0

        for (expected in readResult.assets) {
            val fullPathKey = expected.getFullPath().lowercase(Locale.ROOT)
            val fullPathCandidates = byFullPath[fullPathKey]
            val fullPathMatch = fullPathCandidates?.firstOrNull { !alreadyClaimed.containsKey(it) }
                ?: fullPathCandidates?.firstOrNull()
            val patchMatch = if (fullPathMatch == null && expected is PatchAsset) {
                val patchCandidates = patchesByContent[expected.patch]
                patchCandidates?.firstOrNull { !alreadyClaimed.containsKey(it) } ?: patchCandidates?.firstOrNull()
            } else null
            val nameMatch = if (fullPathMatch == null && patchMatch == null && expected !is PatchAsset) {
                dataAssetNameKey(expected)?.let { nameKey ->
                    val nameCandidates = byNameKey[nameKey]
                    nameCandidates?.firstOrNull { !alreadyClaimed.containsKey(it) } ?: nameCandidates?.firstOrNull()
                }
            } else null

            val matched = fullPathMatch ?: patchMatch ?: nameMatch ?: return false to ""
            if (!matched.isAlwaysEmbedded && !matched.isCached) return false to ""

            val isServerAsset = matched.path.startsWith("server-assets/", ignoreCase = true)
            if ((fullPathMatch != null || patchMatch != null) && !isServerAsset) {
                directMatches++
            }
            if (!isServerAsset && !alreadyClaimed.containsKey(matched) && ownedSeen.put(matched, true) == null) {
                ownedAssets += matched
            }
        }

        if (directMatches <= 0) return false to ""

        loadedExternalCps[key] = LoadedExternalCp(
            fileName = cp.name,
            displayName = cp.displayName,
            assets = ownedAssets,
            preview = readResult.preview,
            parseMode = readResult.parseMode,
            assetSummary = readResult.assetSummary,
            loadedAt = Instant.now(),
            operator = operator,
            warnings = readResult.warnings,
        )
        logger.info(
            "外部CP已从存档接管登记: ${cp.name} by $operator parse=${readResult.parseMode} " +
                "assets=${readResult.assetSummary} owned=${ownedAssets.size}"
        )
        true to "[green]外部CP已从存档恢复：[gold]${cp.displayName}[]\n[gray]已直接接管存档内既有数据资产，保留全部 DP 建筑、单位与物品。"
    } finally {
        cpMutationInProgress = false
    }
}

/**
 * 控制台调试入口：**异步**加载、立刻返回，不阻塞主线程。
 *
 * 为什么要单独一个函数：控制台的 `js` 在主线程上**同步**执行，而 CP/DP 加载需要在 game 线程上
 * 分帧同步（`syncWorldAfterExternalCpChange` 里的 delay/派发），主线程被 js 占住就两边互等 → 卡住。
 * 用法：`js contextScript<wayzer.map.ExternalCpHotReload>().loadServerCpAsync("包名.zip", "控制台")`
 */
fun loadServerCpAsync(target: String, operator: String): String {
    thisContextScript().launch(Dispatchers.game) {
        val result = runCatching { loadServerCp(target, operator) }
            .getOrElse { error -> "加载异常：" + error.stackTraceToString() }
        val clean = result.replace(Regex("\\[[^\\]]*\\]"), "")
        logger.info("控制台外部CP加载[" + target + "] by " + operator + ": " + clean)
    }
    return "已开始异步加载：" + target + "（结果见服务器日志或管理菜单）"
}

suspend fun openServerCpManagementMenu(player: Player) {
    openExternalCpMenu(player)
}

private val CP_MENU_PAGE_SIZE = 8

private suspend fun openExternalCpDetailMenu(
    player: Player,
    cp: ExternalCpFile,
    parentMenu: MenuV4? = null,
): Boolean {
    var mutated = false
    MenuV4.openModal(
        player = player,
        title = "外部CP：${cp.displayName}",
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val loaded = loadedExternalCps[fileKey(cp.name)]
        val warnings = loaded?.warnings.orEmpty()

        ui {
            val selfModal = this@openModal
            val applyAct = action("cp_detail_apply") {
                val currentLoaded = loadedExternalCps[fileKey(cp.name)]
                if (currentLoaded != null) {
                    val confirmed = MenuV4.confirm(
                        player = player,
                        title = "确认热重载外部CP",
                        message = "外部CP [accent]${cp.displayName}[] 当前已加载，确定要热重载吗？\n[lightgray]将重新读取文件并分批同步世界数据。",
                        confirmText = MenuV4Theme.tint(MenuV4Theme.WARNING, "确认热重载"),
                        confirmIcon = "refresh",
                    )
                    if (!confirmed) return@action
                }
                val result = applyExternalCp(cp, player.name)
                mutated = true
                player.sendMessage(result.message)
                if (!selfModal.isClosed) selfModal.refresh()
            }
            val voteLoadAct = action("cp_detail_vote_load") {
                selfModal.close()
                if (parentMenu != null && !parentMenu.isClosed) parentMenu.close()
                startExternalCpLoadVote(player, cp)
            }
            val unloadAct = action("cp_detail_unload") {
                val currentLoaded = loadedExternalCps[fileKey(cp.name)] ?: return@action
                val confirmed = MenuV4.confirm(
                    player = player,
                    title = "确认卸载外部CP",
                    message = "确定要卸载 [accent]${currentLoaded.displayName}[] 吗？\n[lightgray]将移除其补丁与数据资产，并分批同步世界数据。",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认卸载"),
                    confirmIcon = "trash",
                )
                if (!confirmed) return@action
                val result = unloadExternalCp(fileKey(cp.name), player.name)
                mutated = true
                player.sendMessage(result.message)
                if (!selfModal.isClosed) selfModal.refresh()
            }
            val voteUnloadAct = action("cp_detail_vote_unload") {
                val currentLoaded = loadedExternalCps[fileKey(cp.name)] ?: return@action
                selfModal.close()
                if (parentMenu != null && !parentMenu.isClosed) parentMenu.close()
                startExternalCpUnloadVote(player, fileKey(cp.name), currentLoaded.displayName)
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                margin = 14f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    table(align = "left", cell = { growX(); align("left") }) {
                        label("[accent]${cp.displayName}", align = "left", wrap = true, cell = { growX() })
                        row()
                        monoLabel(
                            text = "#${cp.index}  ${cp.name}",
                            color = MenuV4Theme.TEXT_SECONDARY,
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                    table(align = "right", cell = { padLeft(8f); align("right") }) {
                        if (loaded != null) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已加载"),
                                bgColor = "#162e22e0",
                                accentBarColor = MenuV4Theme.SUCCESS,
                                cell = { padRight(0f) },
                            )
                        } else {
                            pillTag(
                                text = "[lightgray]未加载",
                                bgColor = MenuV4Theme.PILL_MUTED_BG,
                                accentBarColor = MenuV4Theme.DIVIDER_SUBTLE,
                                cell = { padRight(0f) },
                            )
                        }
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()

                pane(style = "smallPane", align = "top", cell = { growX(); maxHeight(280f) }) {
                    table(align = "topLeft", cell = { growX(); pad(4f) }) {
                        label(
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "大小：")}[white]${formatBytes(cp.bytes)}" +
                                if (cp.bytes > slowExternalCpBytes.coerceAtLeast(1L)) "  ${MenuV4Theme.tint(MenuV4Theme.WARNING, "慢同步")}" else "",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(3f) },
                        )
                        row()
                        if (loaded != null) {
                            label(
                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "操作人：")}[white]${loaded.operator}",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(3f) },
                            )
                            row()
                            label(
                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "格式：")}[white]${loaded.parseMode}",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(3f) },
                            )
                            row()
                            label(
                                MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "加载时间："),
                                align = "left",
                                cell = { growX() },
                            )
                            row()
                            monoLabel(
                                text = loaded.loadedAt.toString(),
                                color = MenuV4Theme.TEXT_PRIMARY,
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(3f) },
                            )
                            row()
                            label(
                                MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "资产："),
                                align = "left",
                                cell = { growX() },
                            )
                            row()
                            monoLabel(
                                text = MenuV4Theme.stripColorMarkup(loaded.assetSummary),
                                color = MenuV4Theme.TEXT_PRIMARY,
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(4f) },
                            )
                            row()
                        }
                        label(
                            MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "路径："),
                            align = "left",
                            cell = { growX() },
                        )
                        row()
                        monoLabel(
                            text = cp.file.absolutePath,
                            color = MenuV4Theme.TEXT_MUTED,
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(4f) },
                        )
                        val slowMsg = slowSyncNotice(cp)
                        if (slowMsg.isNotBlank()) {
                            row()
                            label(slowMsg, align = "left", wrap = true, cell = { growX(); padBottom(4f) })
                        }
                        if (loaded != null) {
                            row()
                            if (warnings.isEmpty()) {
                                label(
                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "警告：")}${MenuV4Theme.tint(MenuV4Theme.SUCCESS, "无")}",
                                    align = "left",
                                    cell = { growX(); padBottom(4f) },
                                )
                            } else {
                                label(
                                    "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "警告：")}${MenuV4Theme.tint(MenuV4Theme.WARNING, "${warnings.size} 条")}",
                                    align = "left",
                                    cell = { growX(); padBottom(2f) },
                                )
                                warnings.take(6).forEach { w ->
                                    row()
                                    label("[yellow]- [white]$w", align = "left", wrap = true, cell = { growX(); padBottom(1f) })
                                }
                                if (warnings.size > 6) {
                                    row()
                                    label("[lightgray]... 还有 ${warnings.size - 6} 条", align = "left", cell = { growX(); padBottom(4f) })
                                }
                            }
                            row()
                            label(
                                MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "CP预览："),
                                align = "left",
                                cell = { growX(); padTop(2f) },
                            )
                            row()
                            monoLabel(
                                text = MenuV4Theme.stripColorMarkup(cpPreview(loaded.preview, 600)),
                                color = MenuV4Theme.TEXT_MUTED,
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(2f) },
                            )
                        }
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 6f)
                row()

                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = if (loaded == null) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "管理加载") else MenuV4Theme.tint(MenuV4Theme.WARNING, "管理热重载"),
                        icon = if (loaded == null) "play" else "refresh",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = if (loaded == null) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING,
                        style = "flatBordert",
                        action = applyAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "投票加载/重载"),
                        icon = "chat",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.INFO,
                        style = "flatBordert",
                        action = voteLoadAct,
                    )
                    if (loaded != null) {
                        row()
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "卸载"),
                            icon = "trash",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = unloadAct,
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "投票卸载"),
                            icon = "cancel",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = voteUnloadAct,
                        )
                    }
                }
            }
        }
    }
    return mutated
}

private suspend fun openExternalCpBrowserMenu(player: Player, voteMode: Boolean) {
    val windowTitle = if (voteMode) "投票加载/卸载外部CP" else "外部CP热重载"
    val searchFieldId = if (voteMode) "cpVoteSearch" else "cpSearch"
    val actPrefix = if (voteMode) "cp_vote_" else "cp_"

    MenuV4.open(
        player = player,
        title = windowTitle,
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var curPage by state(1)
        var curQuery by state("")

        val allFiles = listExternalCpFiles()
        val query = curQuery.trim()
        val filtered = if (query.isEmpty()) {
            allFiles
        } else {
            allFiles.filter { cp ->
                cp.displayName.contains(query, ignoreCase = true) ||
                    cp.name.contains(query, ignoreCase = true) ||
                    cp.index.toString() == query
            }
        }
        val totalPages = ((filtered.size + CP_MENU_PAGE_SIZE - 1) / CP_MENU_PAGE_SIZE).coerceAtLeast(1)
        curPage = curPage.coerceIn(1, totalPages)
        val startIdx = (curPage - 1) * CP_MENU_PAGE_SIZE
        val pageItems = filtered.drop(startIdx).take(CP_MENU_PAGE_SIZE)

        ui {
            val selfMenu = this@open
            val submitSearch = action("${actPrefix}search") { res ->
                curQuery = res.string(searchFieldId, curQuery).trim()
                curPage = 1
                selfMenu.refresh()
            }
            val clearSearch = action("${actPrefix}search_clear") {
                curQuery = ""
                curPage = 1
                selfMenu.refresh()
            }
            val refreshAct = action("${actPrefix}refresh") {
                selfMenu.refresh()
            }
            val unloadAllAct = action("${actPrefix}unload_all") {
                if (loadedExternalCps.isEmpty()) {
                    MenuV4Toast.info(player, "[yellow]当前没有已加载的外部CP", 3f)
                    return@action
                }
                if (voteMode) {
                    val confirmed = MenuV4.confirm(
                        player = player,
                        title = "发起投票卸载全部外部CP",
                        message = "确定要发起投票卸载当前全部 ${loadedExternalCps.size} 个外部CP吗？\n[lightgray]需 70% 玩家同意才能通过。",
                        confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "发起投票卸载"),
                        confirmIcon = "trash",
                    )
                    if (confirmed) {
                        selfMenu.close()
                        startExternalCpUnloadAllVote(player)
                    }
                } else {
                    val confirmed = MenuV4.confirm(
                        player = player,
                        title = "确认卸载全部外部CP",
                        message = "确定要卸载当前已加载的全部 ${loadedExternalCps.size} 个外部CP吗？\n[lightgray]将恢复默认数据资产并分批同步世界数据。",
                        confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认卸载全部"),
                        confirmIcon = "trash",
                    )
                    if (confirmed) {
                        val result = unloadAllExternalCps(player.name)
                        player.sendMessage(result.message)
                        if (!selfMenu.isClosed) selfMenu.refresh()
                    }
                }
            }
            val itemActions = pageItems.mapIndexed { idx, item ->
                action("${actPrefix}item_$idx") {
                    if (voteMode) {
                        val loaded = loadedExternalCps[fileKey(item.name)]
                        selfMenu.close()
                        if (loaded == null) startExternalCpLoadVote(player, item)
                        else startExternalCpUnloadVote(player, fileKey(item.name), item.displayName)
                    } else {
                        val changed = openExternalCpDetailMenu(player, item, parentMenu = selfMenu)
                        if (changed && !selfMenu.isClosed) {
                            selfMenu.refresh()
                        }
                    }
                }
            }
            val prevAct = action("${actPrefix}prev") {
                if (curPage > 1) {
                    curPage -= 1
                    selfMenu.refresh()
                }
            }
            val nextAct = action("${actPrefix}next") {
                if (curPage < totalPages) {
                    curPage += 1
                    selfMenu.refresh()
                }
            }

            table(cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); pad(4f, 8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("内容包管理")
                    row()
                }

                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                    val loadedCount = loadedExternalCps.size
                    val dirPath = ensureExternalCpDir().absolutePath
                    table(align = "left", cell = { growX(); align("left") }) {
                        label(
                            "${MenuV4Theme.tint(MenuV4Theme.INFO, if (voteMode) "投票内容包" else "内容包状态")}  " +
                                "[white]可用 ${allFiles.size} 个  " +
                                if (loadedCount > 0) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已加载 $loadedCount 个")
                                else "[lightgray]当前未加载",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                        if (loadedCount > 0) {
                            row()
                            val loadedNames = loadedExternalCps.values.joinToString("、") { it.displayName }
                            label(
                                "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "运行中：")}[accent]$loadedNames",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(2f) },
                            )
                        }
                        row()
                        label(
                            "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "DP策略：")}${mapDpPolicyText()}  " +
                                if (voteMode) "[lightgray]| 未加载项点此投票加载，已加载项投票卸载（需70%同意）"
                                else "[lightgray]| 慢同步阈值 ${formatBytes(slowExternalCpBytes)}（仅当前局有效）",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                        if (!voteMode) {
                            row()
                            monoLabel(
                                text = dirPath,
                                color = MenuV4Theme.TEXT_MUTED,
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(3f) },
                            )
                        }
                    }
                    row()
                    table(cell = { growX(); padTop(6f) }) {
                        defaults { height(38f); pad(2f); uniformX(); growX() }
                        iconTextButton(
                            text = "刷新列表",
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.INFO,
                            style = "flatBordert",
                            action = refreshAct,
                        )
                        if (loadedCount > 0) {
                            iconTextButton(
                                text = MenuV4Theme.tint(
                                    MenuV4Theme.DANGER,
                                    if (voteMode) "投票卸载全部 ($loadedCount)" else "卸载全部 ($loadedCount)",
                                ),
                                icon = "trash",
                                iconSize = 18f,
                                iconGap = 6f,
                                iconColor = MenuV4Theme.DANGER,
                                style = "flatBordert",
                                action = unloadAllAct,
                            )
                        }
                    }
                }
                row()

                if (allFiles.isNotEmpty() || query.isNotEmpty()) {
                    searchBar(
                        fieldId = searchFieldId,
                        value = curQuery,
                        hint = "搜索包名、文件名或编号...",
                        maxLength = 48,
                        onSubmit = submitSearch,
                        onClear = clearSearch,
                        cell = { growX(); padBottom(4f) },
                    )
                    row()
                }

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(
                        desktopWidth = 780f,
                        mediumWidth = null,
                        compactWidth = 420f,
                        desktopBp = 820,
                    ) {
                        if (pageItems.isEmpty()) {
                            emptyState(
                                message = if (query.isNotEmpty()) {
                                    "[yellow]未找到匹配“$query”的外部CP"
                                } else {
                                    "[yellow]当前目录没有可用的外部CP\n[lightgray]支持 .json / .hjson / .json5 或 v159 .zip"
                                },
                                icon = "folder",
                                actionText = if (query.isNotEmpty()) "清空搜索" else "刷新列表",
                                onAction = if (query.isNotEmpty()) clearSearch else refreshAct,
                            )
                        } else {
                            pageItems.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                val loaded = loadedExternalCps[fileKey(item.name)]
                                val isSlow = item.bytes > slowExternalCpBytes.coerceAtLeast(1L)
                                buttonTable(
                                    style = "flatBordert",
                                    margin = 10f,
                                    action = itemActions[idx],
                                    cell = { growX(); minHeight(56f); padBottom(MenuV4Theme.ROW_GAP) },
                                ) {
                                    table(align = "left", cell = { growX(); align("left") }) {
                                        table(align = "left", cell = { growX() }) {
                                            monoLabel(
                                                text = "#${item.index}",
                                                color = MenuV4Theme.TEXT_MUTED,
                                                cell = { padRight(8f) },
                                            )
                                            label(
                                                text = "[accent]${item.displayName}",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX() },
                                            )
                                        }
                                        row()
                                        monoLabel(
                                            text = "${item.name}  |  ${formatBytes(item.bytes)}",
                                            color = MenuV4Theme.TEXT_SECONDARY,
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padTop(2f) },
                                        )
                                    }
                                    table(align = "right", cell = { padLeft(8f); align("right") }) {
                                        if (isSlow) {
                                            pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.WARNING, "慢同步"),
                                                bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                                accentBarColor = MenuV4Theme.WARNING,
                                            )
                                        }
                                        if (loaded != null) {
                                            pillTag(
                                                text = MenuV4Theme.tint(
                                                    MenuV4Theme.SUCCESS,
                                                    if (voteMode) "已加载 · 投票卸载" else "已加载",
                                                ),
                                                bgColor = "#162e22e0",
                                                accentBarColor = MenuV4Theme.SUCCESS,
                                                cell = { padRight(0f) },
                                            )
                                        } else {
                                            pillTag(
                                                text = if (voteMode) MenuV4Theme.tint(MenuV4Theme.INFO, "未加载 · 投票加载") else "[lightgray]未加载",
                                                bgColor = MenuV4Theme.PILL_MUTED_BG,
                                                accentBarColor = if (voteMode) MenuV4Theme.INFO else MenuV4Theme.DIVIDER_SUBTLE,
                                                cell = { padRight(0f) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (filtered.isNotEmpty()) {
                    row()
                    pagerBar(
                        page = curPage,
                        totalPages = totalPages,
                        onPrev = prevAct,
                        onNext = nextAct,
                        extraText = "共 ${filtered.size} 项",
                    )
                }
            }
        }
    }
}

private suspend fun openExternalCpMenu(player: Player) {
    openExternalCpBrowserMenu(player, voteMode = false)
}

private suspend fun openVoteExternalCpMenu(player: Player) {
    openExternalCpBrowserMenu(player, voteMode = true)
}

private fun externalCpVoteRequireNum(all: Int): Int = ceil(all * 0.70).toInt()

private suspend fun startExternalCpLoadVote(starter: Player, cp: ExternalCpFile) {
    VoteService.start(
        starter,
        "加载外部CP ${cp.displayName}".with(),
        extDesc = """
            |[cyan]CP文件：[white]${cp.name}
            |[cyan]大小：[white]${cpSizeStatus(cp)}
            |[cyan]通过要求：[white]70% 同意
            |[yellow]投票通过后会热重载当前游戏内容，并分批同步世界数据。
            |${slowSyncNotice(cp).ifBlank { "[gray]文件大小正常，将使用标准同步间隔。" }}
            |[gray]若客户端显示异常，可手动 /sync 或重进。
        """.trimMargin(),
        supportSingle = true,
        requireNum = ::externalCpVoteRequireNum,
    ) {
        val result = applyExternalCp(cp, "投票:${starter.name}")
        broadcast(result.message.with())
    }
}

private suspend fun startExternalCpUnloadVote(starter: Player, key: String, displayName: String) {
    if (loadedExternalCps[key] == null) {
        starter.sendMessage("[yellow]该外部CP当前未加载，无需卸载。")
        return
    }
    VoteService.start(
        starter,
        "卸载外部CP $displayName".with(),
        extDesc = """
            |[cyan]CP文件：[white]$displayName
            |[cyan]通过要求：[white]70% 同意
            |[yellow]投票通过后会从当前局运行态卸载该外部CP，并分批同步世界数据。
            |[gray]若客户端显示异常，可手动 /sync 或重进。
        """.trimMargin(),
        supportSingle = true,
        requireNum = ::externalCpVoteRequireNum,
    ) {
        val result = unloadExternalCp(key, "投票:${starter.name}")
        broadcast(result.message.with())
    }
}

private suspend fun startExternalCpUnloadAllVote(starter: Player) {
    if (loadedExternalCps.isEmpty()) {
        starter.sendMessage("[yellow]当前没有已加载的外部CP。")
        return
    }
    VoteService.start(
        starter,
        "卸载全部外部CP(${loadedExternalCps.size}个)".with(),
        extDesc = """
            |[cyan]当前已加载：[white]${loadedExternalCps.values.joinToString("、") { it.displayName }}
            |[cyan]通过要求：[white]70% 同意
            |[yellow]投票通过后会卸载所有通过外部CP系统加载的CP，并分批同步世界数据。
        """.trimMargin(),
        supportSingle = true,
        requireNum = ::externalCpVoteRequireNum,
    ) {
        val result = unloadAllExternalCps("投票:${starter.name}")
        broadcast(result.message.with())
    }
}

fun VoteService.registerExternalCpVote() {
    addSubVote("加载或卸载外部CP/数据包", "[load|unload] [文件名|编号|all|list]", "cp", "externalcp", "ecp", "外部cp", "加载cp", "热重载cp") {
        val first = arg.firstOrNull()
        if (first == null || first.equals("menu", true) || first == "菜单" || first.equals("list", true) || first == "列表") {
            openVoteExternalCpMenu(player!!)
            return@addSubVote
        }
        if (first.equals("unload", true) || first.equals("remove", true) || first == "卸载" || first == "移除") {
            val target = arg.getOrNull(1) ?: returnReply("[red]用法：/vote cp unload <文件名|编号|all>".with())
            if (target.equals("all", true) || target == "全部") {
                startExternalCpUnloadAllVote(player!!)
                return@addSubVote
            }
            val cp = resolveExternalCpFile(target)
            val key = cp?.let { fileKey(it.name) }
                ?: loadedExternalCps.keys.firstOrNull {
                    it.equals(target, ignoreCase = true) || stripSupportedExtension(it).equals(target, ignoreCase = true)
                }
                ?: returnReply("[red]未找到已加载外部CP：[white]$target\n${loadedExternalCpText()}".with())
            val displayName = loadedExternalCps[key]?.displayName ?: cp?.displayName ?: stripSupportedExtension(key)
            startExternalCpUnloadVote(player!!, key, displayName)
            return@addSubVote
        }
        val loadTarget = if (first.equals("load", true) || first.equals("reload", true) || first == "加载" || first == "重载" || first == "热重载") {
            arg.getOrNull(1) ?: returnReply("[red]用法：/vote cp load <文件名|编号>".with())
        } else first
        val cp = resolveExternalCpFile(loadTarget)
            ?: returnReply("[red]未找到外部CP：[white]$loadTarget\n${externalCpListText()}".with())
        startExternalCpLoadVote(player!!, cp)
    }
}
command("externalcp", "管理指令：外部CP/v159数据资产包热重载") {
    aliases = listOf("ecp", "外部cp", "热重载cp")
    usage = "[list|loaded|load <文件名/编号>|unload <文件名/编号|all>|dir]"
    permission = "wayzer.admin.externalCp"
    body {
        val p = player
        when (arg.getOrNull(0)?.lowercase()) {
            null, "menu", "菜单" -> {
                if (p != null) openExternalCpMenu(p) else reply(externalCpListText().with())
            }
            "list", "列表" -> reply(externalCpListText().with())
            "loaded", "已加载", "status", "状态" -> reply(loadedExternalCpText().with())
            "dir", "目录" -> reply("[cyan]外部CP目录：[white]${ensureExternalCpDir().absolutePath}".with())
            "load", "reload", "加载", "重载", "热重载" -> {
                val target = arg.getOrNull(1) ?: returnReply("[red]请输入要加载的外部CP文件名或编号。".with())
                val cp = resolveExternalCpFile(target)
                    ?: returnReply("[red]未找到外部CP：[white]$target\n${externalCpListText()}".with())
                val result = applyExternalCp(cp, p?.name ?: "控制台")
                reply(result.message.with())
            }
            "unload", "remove", "卸载", "移除" -> {
                val target = arg.getOrNull(1) ?: returnReply("[red]请输入要卸载的外部CP文件名/编号，或 all。".with())
                val result = if (target.equals("all", true) || target == "全部") {
                    unloadAllExternalCps(p?.name ?: "控制台")
                } else {
                    val cp = resolveExternalCpFile(target)
                    val key = cp?.let { fileKey(it.name) }
                        ?: loadedExternalCps.keys.firstOrNull { it.equals(target, ignoreCase = true) || stripSupportedExtension(it).equals(target, ignoreCase = true) }
                        ?: returnReply("[red]未找到已加载外部CP：[white]$target\n${loadedExternalCpText()}".with())
                    unloadExternalCp(key, p?.name ?: "控制台")
                }
                reply(result.message.with())
            }
            else -> replyUsage()
        }
    }
}

listen(EventType.Trigger.update) {
    if (contentModuleGuardUntilMillis > 0L) {
        val now = System.currentTimeMillis()
        if (now > contentModuleGuardUntilMillis) {
            flushContentModuleGuardRepairs(now)
            contentModuleGuardUntilMillis = 0L
            contentModuleGuardReason = ""
        } else if (now - contentModuleGuardLastScanMillis >= CONTENT_MODULE_GUARD_SCAN_INTERVAL_MILLIS) {
            // 2026-09-12 性能修复：原来是**每个游戏帧**都跑一次全量 Building 扫描
            //（`Groups.build.toList()` + 逐建筑修复模块容量），默认守护 30 秒 ≈ 1800 次全扫描；
            // 建筑数千～数万时每次都是 O(buildings)，在帧预算里占比可观（属"热循环全量扫实体"）。
            // 现降频到每 250ms 一次（≈4 次/秒，总扫描量降约 15 倍），保护语义不变：
            // 修复本身幂等，250ms 的发现延迟对这种"防止后续邻接更新越界"的守护没有实质影响。
            contentModuleGuardLastScanMillis = now
            // 只扫描活跃 Building；暂时离组但仍挂在 tile.build 的对象已在 DP 变更时一次性覆盖。
            runCatching { repairCurrentContentModuleCapacities(Groups.build.toList(), validate = false) }
                .onSuccess { stats ->
                    if (stats.total() > 0) {
                        contentModuleGuardPendingStats.add(stats)
                        if (now - contentModuleGuardLastLogMillis >= 1_000L) {
                            flushContentModuleGuardRepairs(now)
                        }
                    }
                }
                .onFailure { error ->
                    if (now - contentModuleGuardLastLogMillis >= 5_000L) {
                        logger.warning(
                            "外部DP短期模块容量守护失败" +
                                (if (contentModuleGuardReason.isBlank()) "" else " ($contentModuleGuardReason)") +
                                ": ${error.message ?: error.javaClass.simpleName}"
                        )
                        contentModuleGuardLastLogMillis = now
                    }
                }
        }
    }
}

listen<EventType.ResetEvent> {
    // 新世界/存档会由 v159 DataManager 重新装载资产；外部CP仅当前局有效。
    flushContentModuleGuardRepairs()
    contentModuleGuardUntilMillis = 0L
    contentModuleGuardReason = ""
    contentModuleGuardPendingStats = ContentModuleRepairStats()
    loadedExternalCps.clear()
    cpMutationInProgress = false
}

onEnable {
    ensureExternalCpDir()
    MapDpResolverBridge.register(::resolveServerCpName)
    VoteService.registerExternalCpVote()
}

onDisable {
    MapDpResolverBridge.clear()
    flushContentModuleGuardRepairs()
    contentModuleGuardUntilMillis = 0L
    contentModuleGuardReason = ""
    contentModuleGuardPendingStats = ContentModuleRepairStats()
    val records = externalAssetRecords()
    if (records.isNotEmpty()) {
        runCatching {
            val baseAssets = baseAssetsExcluding(records)
            applyDataAssetsAndSanitize(baseAssets, emptyList(), "外部CP脚本卸载清理")
        }.onFailure {
            logger.warning("外部CP脚本卸载清理失败: ${it.message}")
        }
        loadedExternalCps.clear()
    }
    cpMutationInProgress = false
}

PermissionApi.registerDefault("wayzer.admin.externalCp", group = "@admin")
