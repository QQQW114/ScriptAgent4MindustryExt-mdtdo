@file:Depends("coreMindustry/menu", "小音效菜单")
@file:Depends("wayzer/ext/musicJukebox", "服务器点歌")
@file:Depends("wayzer/reGrief/worldResyncCoordinator", "世界重同步串行协调")

package wayzer.ext

import arc.audio.Sound
import arc.files.Fi
import arc.util.Scaling
import coreLibrary.lib.PermissionApi
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.broadcast
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import coreMindustry.lib.searchBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import mindustry.Vars
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Arrays
import kotlin.time.Duration.Companion.seconds

name = "服务器小音效菜单"

private val dataAssetSoundIdOffset = 100_000
private val musicJukebox = contextScript<wayzer.ext.MusicJukebox>()
private val worldResync = contextScript<wayzer.reGrief.WorldResyncCoordinator>()

private val defaultVolume by config.key(1.0, "播放小音效时的默认音量")
private val defaultPitch by config.key(1.0, "播放小音效时的默认音高")
private val minPlayIntervalMillis by config.key(800L, "全局播放小音效最小间隔，防止误点刷屏")
private val announceSoundPlay by config.key(false, "播放小音效时是否向全服发送文字提示")
private val assetSyncIntervalMillis by config.key(350L, "手动同步音效资产时每名玩家之间的间隔")
private val maxManualSyncPlayers by config.key(4, "允许管理员强制重发小音效资产的最大在线人数")
private val playViaMusicPacket by config.key(true, "使用playMusic字符串通道播放小音效；规避官方v159 DataAsset sound ID 超出short导致Call.sound无声的问题")
private val joinWarmupMillis by config.key(8_000L, "玩家加入后小音效首播保护窗口(ms)，窗口内改为延迟补发播放包")
private val joinWarmupReplayDelayMillis by config.key(3_500L, "玩家加入后小音效延迟补发等待(ms)，不触发世界/资产重同步")

private var lastPlayAt = 0L
private val syncedSoundAssets = mutableMapOf<String, MutableSet<String>>()
private val recentJoinAt = mutableMapOf<String, Long>()
private var lastDiskSoundWarnings: List<String> = emptyList()
private val diskSoundCache = HashMap<Path, CachedDiskSound>()

private data class DiskSoundStamp(
    val canonicalPath: Path,
    val size: Long,
    val lastModified: FileTime,
    val created: FileTime,
    val fileKey: Any?,
)

private data class CachedDiskSound(val stamp: DiskSoundStamp, val hash: ByteArray)
private data class DiskSoundFile(val file: File, val issue: String?, val hash: ByteArray?)

private data class SoundEffectEntry(
    val index: Int,
    val id: Int,
    val name: String,
    val path: String,
    val hash: String?,
    val sound: Sound,
    val musicName: String,
) {
    val displayName: String get() = name.removePrefix("dp-").removePrefix("sfx-")
    val syncKey: String get() = "$path|$name|${hash ?: ""}"
}

private data class SoundPlayResult(
    val success: Boolean,
    val message: String,
)

private fun memberValue(target: Any?, name: String): Any? {
    if (target == null) return null
    val clazz = target.javaClass
    clazz.fields.firstOrNull { it.name == name }?.let { field ->
        return runCatching { field.get(target) }.getOrNull()
    }
    clazz.methods.firstOrNull { it.parameterCount == 0 && it.name == name }?.let { method ->
        return runCatching { method.invoke(target) }.getOrNull()
    }
    return null
}

private fun callNoArg(target: Any?, name: String): Any? {
    if (target == null) return null
    return target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }
        ?.let { method -> runCatching { method.invoke(target) }.getOrNull() }
}

private fun currentDataManager(): Any? = memberValue(Vars.state, "data")

private fun loadedSoundSeq(): arc.struct.Seq<Any>? {
    @Suppress("UNCHECKED_CAST")
    return callNoArg(currentDataManager(), "getSounds") as? arc.struct.Seq<Any>
}

private fun loadedMusicSeq(): arc.struct.Seq<Any>? {
    @Suppress("UNCHECKED_CAST")
    return callNoArg(currentDataManager(), "getMusic") as? arc.struct.Seq<Any>
}

private fun reloadAudioAssets() {
    val data = currentDataManager() ?: error("当前 Mindustry 版本没有 state.data，无法注册服务器小音效")
    val reload = data.javaClass.methods.firstOrNull { it.name == "reloadAudio" && it.parameterCount == 0 }
        ?: error("当前 Mindustry 版本没有 DataManager.reloadAudio，无法注册服务器小音效")
    reload.invoke(data)
}

private fun getSoundById(id: Int): Sound? = runCatching {
    val soundsClass = Class.forName("mindustry.gen.Sounds")
    val method = soundsClass.methods.firstOrNull { method ->
        method.name == "getSound" && method.parameterTypes.size == 1 && method.parameterTypes[0] == Int::class.javaPrimitiveType
    } ?: return@runCatching null
    method.invoke(null, id) as? Sound
}.getOrNull()

private fun soundAssetDir(): File = File(Vars.dataDirectory.file(), "assets/sounds")

private fun audioFiles(root: File): List<File> {
    if (!root.exists()) root.mkdirs()
    return root.walkTopDown()
        .filter { it.isFile && it.extension.lowercase() in setOf("ogg", "mp3") }
        .sortedBy { root.toPath().relativize(it.toPath()).toString().replace('\\', '/').lowercase() }
        .toList()
}

private fun relativeSoundAssetPath(file: File): String =
    soundAssetDir().toPath().relativize(file.toPath()).toString().replace('\\', '/')

private fun soundFileIssue(file: File): String? {
    val header = file.inputStream().use { input -> input.readNBytes(16) }
    val ext = file.extension.lowercase()
    val isOgg = header.size >= 4 && header[0] == 'O'.code.toByte() && header[1] == 'g'.code.toByte() &&
        header[2] == 'g'.code.toByte() && header[3] == 'S'.code.toByte()
    val isMp3 = header.size >= 3 && header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() &&
        header[2] == '3'.code.toByte() ||
        (header.size >= 2 && header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0)
    val isMp4Family = header.size >= 8 && header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
        header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()

    return when {
        isMp4Family -> "${file.name} 实际是 M4A/MP4 容器，不是 Mindustry sound 可稳定解码的 MP3/OGG；请转码为真正的 .ogg 或 .mp3。"
        ext == "ogg" && !isOgg -> "${file.name} 扩展名为 .ogg，但文件头不是 OggS；若客户端无声，请重新转码。"
        ext == "mp3" && !isMp3 -> "${file.name} 扩展名为 .mp3，但文件头不像 MP3；若客户端无声，请重新转码。"
        else -> null
    }
}

private fun diskSoundStamp(file: File): DiskSoundStamp? = runCatching {
    val canonical = file.canonicalFile.toPath()
    val attr = Files.readAttributes(canonical, BasicFileAttributes::class.java)
    if (!attr.isRegularFile) return null
    DiskSoundStamp(canonical, attr.size(), attr.lastModifiedTime(), attr.creationTime(), attr.fileKey())
}.getOrNull()

private fun inspectDiskSounds(
    root: File,
    cache: MutableMap<Path, CachedDiskSound>,
    force: Boolean,
): List<DiskSoundFile> = synchronized(cache) {
    val seen = HashSet<Path>()
    val files = audioFiles(root).map { file ->
        // 用实际条目作键，避免不同文件名或扩展名的链接共享文件头判定。
        val key = file.absoluteFile.toPath().normalize()
        seen.add(key)
        val stamp = diskSoundStamp(file)
        val cached = if (!force && stamp != null) cache[key]?.takeIf { it.stamp == stamp } else null
        if (cached != null) {
            DiskSoundFile(file, null, cached.hash)
        } else {
            cache.remove(key)
            val check = runCatching { soundFileIssue(file) }
            val issue = check.getOrNull()
            val hash = if (issue == null) runCatching { Fi(file).sha256() }.getOrNull() else null
            // 读取失败或读取中被替换时不留下缓存，请求仍沿用原有兜底。
            if (check.isSuccess && issue == null && hash != null && stamp != null && diskSoundStamp(file) == stamp) {
                cache[key] = CachedDiskSound(stamp, hash)
            }
            DiskSoundFile(file, issue, hash)
        }
    }
    cache.keys.retainAll(seen)
    files
}

private fun sfxAssetName(name: String): String = "sfx-$name"

private fun sfxMusicName(name: String): String = "dp-${sfxAssetName(name)}"

private fun registerAudioAssetFromFile(
    seq: arc.struct.Seq<Any>,
    assetClassName: String,
    path: String,
    publicName: String,
    file: File,
    hash: ByteArray?,
): Boolean {
    val assetClass = Class.forName(assetClassName)
    val readOverride = assetClass.methods.firstOrNull { method ->
        method.name == "readOverride" &&
            method.parameterTypes.size == 2 &&
            method.parameterTypes[0] == String::class.java &&
            method.parameterTypes[1] == Fi::class.java
    } ?: error("当前 Mindustry 版本 $assetClassName 不支持 readOverride")

    val existing = seq.firstOrNull { asset ->
        (memberValue(asset, "path") as? String) == path ||
            (memberValue(asset, "name") as? String) == publicName
    }
    val existingHash = existing?.let { memberValue(it, "byteHash") as? ByteArray }
    if (existing != null && hash != null && existingHash != null && Arrays.equals(existingHash, hash)) {
        return false
    }

    for (i in seq.size - 1 downTo 0) {
        val old = seq[i]
        val oldPath = memberValue(old, "path") as? String
        val oldName = memberValue(old, "name") as? String
        if (oldPath == path || oldName == publicName) seq.remove(i)
    }

    val asset = assetClass.getDeclaredConstructor().newInstance()
    readOverride.invoke(asset, path, Fi(file))
    // DataAsset#setPath 会把 name 设为文件名。小音效复用 music 通道时加前缀，
    // 防止和地图/原版音乐同名，并让 /playMusic 可以按字符串稳定查到。
    assetClass.getField("name").set(asset, publicName)
    seq.add(asset)
    return true
}

private fun ensureSoundAssetsFromDisk(files: List<DiskSoundFile>): Int {
    val soundSeq = loadedSoundSeq() ?: return 0
    val musicSeq = loadedMusicSeq()
    if (files.isEmpty()) {
        lastDiskSoundWarnings = emptyList()
        return 0
    }

    var changed = 0
    val warnings = mutableListOf<String>()
    files.forEach { inspected ->
        val file = inspected.file
        val path = relativeSoundAssetPath(file)
        val name = file.nameWithoutExtension
        val assetName = sfxAssetName(name)
        // DataAsset 的 name 不会单独写入客户端世界数据，客户端会由 path 重新推导 name；
        // 因此 music path 必须让文件名本身带 sfx- 前缀，不能只放进 sfx/ 子目录。
        val musicPath = "$assetName.${file.extension.lowercase()}"
        val legacyMusicPath = "sfx/$path"
        val issue = inspected.issue
        if (issue != null) {
            warnings += issue
            var removed = false
            listOf(soundSeq, musicSeq).filterNotNull().forEach { seq ->
                for (i in seq.size - 1 downTo 0) {
                    val old = seq[i]
                    val oldPath = memberValue(old, "path") as? String
                    val oldName = memberValue(old, "name") as? String
                    if (oldPath == path || oldPath == musicPath || oldPath == legacyMusicPath || oldName == name || oldName == assetName) {
                        seq.remove(i)
                        removed = true
                    }
                }
            }
            if (removed) changed++
            return@forEach
        }

        val hash = inspected.hash
        if (registerAudioAssetFromFile(soundSeq, "mindustry.mod.data.SoundAsset", path, name, file, hash)) {
            changed++
        }
        // 官方 v159 的 Call.sound 仍通过 short 写入 sound id，但 DataAudioLoader 给
        // DataAsset sound 分配 100001+ 的 ID，客户端读回后会错位/无声。这里额外把同一
        // 文件注册成 MusicAsset，用 Call.playMusic(String) 的字符串通道播放，避免 ID 溢出。
        // 客户端 DataAudioLoader 会把 data music 注册到 Core.assets 的 dp-${assetName} 键下，
        // 因此实际播放名必须带 dp- 前缀；只传 sfx-* 会被 SoundControl.findMusic 判定为找不到。
        if (musicSeq != null &&
            registerAudioAssetFromFile(musicSeq, "mindustry.mod.data.MusicAsset", musicPath, assetName, file, hash)
        ) {
            changed++
        }
    }

    lastDiskSoundWarnings = warnings
    if (changed > 0) {
        reloadAudioAssets()
        syncedSoundAssets.clear()
        logger.info("已热注册/刷新 $changed 个服务器小音效资产。")
    }
    return changed
}

private fun ensureSoundAssetsForWorld(reason: String = "manual"): Int =
    runCatching {
        if (loadedSoundSeq() == null) 0 else ensureSoundAssetsFromDisk(inspectDiskSounds(soundAssetDir(), diskSoundCache, force = true))
    }.getOrElse {
        logger.warning("刷新服务器小音效资产失败($reason): ${it.stackTraceToString()}")
        0
    }

private fun normalizeSoundKey(text: String): String {
    var value = text.trim().lowercase()
    repeat(2) {
        if (value.startsWith("@sfx-")) value = value.removePrefix("@sfx-")
        if (value.startsWith("dp-")) value = value.removePrefix("dp-")
        if (value.startsWith("sfx-")) value = value.removePrefix("sfx-")
    }
    listOf(".ogg", ".mp3").forEach { ext ->
        if (value.endsWith(ext)) value = value.dropLast(ext.length)
    }
    return value
}

private fun loadedSoundEffects(): List<SoundEffectEntry> {
    if (currentDataManager() == null) return emptyList()
    val diskFiles = inspectDiskSounds(soundAssetDir(), diskSoundCache, force = false)
    runCatching { ensureSoundAssetsFromDisk(diskFiles) }.onFailure {
        logger.warning("热注册服务器小音效资产失败: ${it.stackTraceToString()}")
    }
    return soundEntriesFromLoadedAssets(diskFiles)
}

private fun soundEntriesFromLoadedAssets(diskFiles: List<DiskSoundFile>): List<SoundEffectEntry> {
    val data = currentDataManager() ?: return emptyList()
    val sounds = (callNoArg(data, "getSounds") as? Iterable<*>) ?: return emptyList()
    val entries = mutableListOf<SoundEffectEntry>()
    var nextId = dataAssetSoundIdOffset + 1
    val soundAssetByKey = mutableMapOf<String, Triple<Int, String?, Sound>>()

    for (asset in sounds) {
        val name = (memberValue(asset, "name") as? String)
            ?.takeIf { it.isNotBlank() }
            ?: continue
        val path = (memberValue(asset, "path") as? String)?.takeIf { it.isNotBlank() } ?: name
        val hash = memberValue(asset, "stringHash") as? String

        // Dedicated server/headless 模式下 DataAudioLoader 会给每个 SoundAsset 连续注册 ID；
        // 即使文件名重复，也必须继续递增，避免后续音效 ID 错位。
        val id = nextId++
        val sound = getSoundById(id) ?: continue
        soundAssetByKey[path] = Triple(id, hash, sound)
        soundAssetByKey[name] = Triple(id, hash, sound)
    }

    diskFiles.forEach { inspected ->
        if (inspected.issue != null) return@forEach
        val file = inspected.file
        val path = relativeSoundAssetPath(file)
        val name = file.nameWithoutExtension
        val resolved = soundAssetByKey[path] ?: soundAssetByKey[name] ?: return@forEach
        entries += SoundEffectEntry(
            index = entries.size + 1,
            id = resolved.first,
            name = name,
            path = path,
            hash = resolved.second,
            sound = resolved.third,
            musicName = sfxMusicName(name),
        )
    }
    return entries
}

private fun markSoundEffectsSynced(player: Player, entries: List<SoundEffectEntry> = loadedSoundEffects()) {
    if (entries.isEmpty()) return
    val set = syncedSoundAssets.getOrPut(player.uuid()) { linkedSetOf() }
    entries.forEach { set.add(it.syncKey) }
}

private fun resolveSoundEffect(input: String?): SoundEffectEntry? {
    val text = input?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val entries = loadedSoundEffects()
    text.toIntOrNull()?.let { index -> entries.getOrNull(index - 1)?.let { return it } }
    val key = normalizeSoundKey(text)
    return entries.firstOrNull { entry ->
        normalizeSoundKey(entry.name) == key ||
            normalizeSoundKey(entry.displayName) == key ||
            normalizeSoundKey(entry.path.substringAfterLast('/')) == key ||
            normalizeSoundKey(entry.path) == key
    }
}

private fun soundEffectListText(entries: List<SoundEffectEntry> = loadedSoundEffects()): String {
    return buildString {
        appendLine("[cyan]服务器小音效列表")
        appendLine("[gray]目录：[white]${soundAssetDir().absolutePath}")
        appendLine("[gray]来源：Mindustry 159 Data Asset；播放默认走 playMusic 字符串通道规避官方sound ID问题。")
        if (entries.isEmpty()) {
            appendLine("[yellow]当前没有可播放音效。请将 .ogg/.mp3 放入 assets/sounds 后重启或换图加载资产。")
        } else {
            entries.forEach { entry ->
                appendLine("[gray]${entry.index}. [gold]${entry.displayName}[gray] soundId=${entry.id} music=${entry.musicName} path=${entry.path}")
            }
        }
        if (lastDiskSoundWarnings.isNotEmpty()) {
            appendLine()
            appendLine("[red]音频文件警告：")
            lastDiskSoundWarnings.take(8).forEach { appendLine("[yellow]- $it") }
            if (lastDiskSoundWarnings.size > 8) appendLine("[gray]……另有 ${lastDiskSoundWarnings.size - 8} 条。")
        }
    }
}

private fun playSoundEffect(
    entry: SoundEffectEntry,
    operator: String,
    volume: Float = defaultVolume.toFloat(),
    pitch: Float = defaultPitch.toFloat(),
    ignoreInterval: Boolean = false,
): SoundPlayResult {
    val now = System.currentTimeMillis()
    val interval = minPlayIntervalMillis.coerceAtLeast(0L)
    if (!ignoreInterval && interval > 0 && now - lastPlayAt < interval) {
        return SoundPlayResult(false, "[yellow]播放过快，请稍后再试。")
    }
    if (!ignoreInterval) lastPlayAt = now

    return runCatching {
        val targets = Groups.player.toList().filter { it.con != null && !it.isLocal }
        val safeVolume = volume.coerceIn(0f, 8f)
        val safePitch = pitch.coerceIn(0.05f, 20f)

        fun sendTo(player: Player) {
            player.con?.let { con ->
                if (playViaMusicPacket) {
                    // 小音效借用了音乐通道；interrupt=true 会直接停止点歌。
                    // 正在听点歌的玩家跳过本次小音效，优先保证长音乐不被短音效截断。
                    if (with(musicJukebox) { isJukeboxMusicPlaying(player) }) return
                    Call.playMusic(con, entry.musicName, true)
                } else {
                    Call.sound(con, entry.sound, safeVolume, safePitch, 0f)
                }
            }
        }

        fun shouldDelayForJoin(player: Player): Boolean {
            val joinedAt = recentJoinAt[player.uuid()] ?: return false
            val age = System.currentTimeMillis() - joinedAt
            return age >= 0L && age < joinWarmupMillis.coerceAtLeast(0L)
        }

        // 官方 v159 的 sendWorldAndAssets 会让客户端重载世界；实测在玩家刚进服后
        // 自动触发容易卡在“无核心机/无单位”状态。小音效播放链路绝不自动补发资产，
        // 只在管理员显式 /sfx sync 时同步。首次进服无声通常是客户端资产已经收到，
        // 但 dp-sfx-* 音频还没完成本地注册；对刚进服玩家延迟补发播放包即可规避，
        // 不需要重新发送世界/资产。
        val delayedTargets = targets.filter(::shouldDelayForJoin)
        targets.filterNot { it in delayedTargets }.forEach { player -> sendTo(player) }
        if (delayedTargets.isNotEmpty()) {
            val delayMillis = joinWarmupReplayDelayMillis.coerceAtLeast(0L)
            launch(Dispatchers.game) {
                if (delayMillis > 0L) delay(delayMillis)
                delayedTargets.forEach { player ->
                    if (player.con != null && !player.isLocal) sendTo(player)
                }
            }
        }
        logger.info("管理员 $operator 播放服务器小音效: ${entry.name} id=${entry.id} music=${entry.musicName} viaMusic=$playViaMusicPacket")
        if (announceSoundPlay) {
            broadcast("[accent]管理员播放了小音效：[gold]${entry.displayName}".with())
        }
        val channelTip = if (playViaMusicPacket) "；使用音乐通道，玩家音乐音量为0时会无声" else ""
        val joinTip = if (delayedTargets.isNotEmpty()) "；${delayedTargets.size}名刚进服玩家将延迟补发" else ""
        val syncTip = "（不会中途重发资产，避免客户端单位/世界重载$joinTip）"
        SoundPlayResult(true, "[green]已向全服播放小音效：[gold]${entry.displayName}[gray]$syncTip$channelTip")
    }.getOrElse {
        logger.warning("播放服务器小音效失败 ${entry.name}: ${it.stackTraceToString()}")
        SoundPlayResult(false, "[red]播放失败：[white]${it.message ?: it.javaClass.simpleName}")
    }
}

fun hasFixedSoundEffect(input: String): Boolean = resolveSoundEffect(input) != null

fun playFixedSoundEffect(
    input: String,
    operator: String = "script",
    ignoreInterval: Boolean = true,
): String {
    val entry = resolveSoundEffect(input)
        ?: return "[red]未找到小音效：[white]$input"
    return playSoundEffect(entry, operator, ignoreInterval = ignoreInterval).message
}

private suspend fun sendWorldAndAssetsCompat(player: Player): Boolean {
    return with(worldResync) {
        resyncWorldAndAssets(player, "管理员手动同步小音效", 120_000L)
    }
}

private fun syncSoundAssetsToPlayers(operator: String, notify: Player? = null) {
    val players = Groups.player.toList().filter { it.con != null && !it.isLocal }
    if (players.isEmpty()) {
        notify?.sendMessage("[yellow]当前没有需要同步的在线玩家。")
        return
    }
    if (with(musicJukebox) { isMusicAssetSyncActive() }) {
        notify?.sendMessage("[yellow]当前正在进行音乐资产同步，不能叠加全服小音效重同步。")
        return
    }
    val safeMax = maxManualSyncPlayers.coerceAtLeast(1)
    if (players.size > safeMax) {
        notify?.sendMessage(
            "[yellow]当前在线 ${players.size} 人，已拒绝全服小音效世界重同步。\n" +
                "[gray]该操作会让所有玩家重新加载世界并瞬间占满上行；安全上限为 $safeMax 人。"
        )
        logger.warning("管理员 $operator 尝试全服重发小音效资产被容量保护拒绝: players=${players.size}, limit=$safeMax")
        return
    }
    launch(Dispatchers.game) {
        var assetSyncSupported = false
        var success = 0
        players.forEachIndexed { index, player ->
            if (index > 0) delay(assetSyncIntervalMillis.coerceAtLeast(0L))
            runCatching {
                if (player.con != null) {
                    if (sendWorldAndAssetsCompat(player)) {
                        assetSyncSupported = true
                        markSoundEffectsSynced(player)
                    }
                    success++
                }
            }.onFailure {
                logger.warning("同步小音效资产给 ${player.plainName()} 失败: ${it.message}")
            }
        }
        val message = if (assetSyncSupported) {
            "[green]已尝试向 $success/${players.size} 名玩家同步世界与服务器资产。"
        } else {
            "[yellow]当前 Mindustry 版本没有 sendWorldAndAssets，仅执行普通世界同步；声音资产可能仍需玩家重进。"
        }
        notify?.sendMessage(message)
        logger.info("管理员 $operator 手动同步服务器小音效资产: $success/${players.size}, assets=$assetSyncSupported")
    }
}

private val sfxMenuPageSize = 8

private fun buildSoundFilterChips(entries: List<SoundEffectEntry>): List<MenuV4Chip> {
    val chips = mutableListOf(
        MenuV4Chip(key = "all", label = "全部 (${entries.size})", icon = "list"),
    )
    val dirs = entries.asSequence()
        .mapNotNull { entry ->
            val slash = entry.path.indexOf('/')
            if (slash > 0) entry.path.substring(0, slash) else null
        }
        .distinct()
        .sorted()
        .take(5)
        .toList()
    dirs.forEach { dir ->
        chips += MenuV4Chip(key = "dir:$dir", label = dir, icon = "folder")
    }
    if (entries.any { it.path.endsWith(".ogg", ignoreCase = true) }) {
        chips += MenuV4Chip(key = "ext:ogg", label = "OGG", icon = "play")
    }
    if (entries.any { it.path.endsWith(".mp3", ignoreCase = true) }) {
        chips += MenuV4Chip(key = "ext:mp3", label = "MP3", icon = "play")
    }
    return chips
}

private fun filterSoundEntries(
    entries: List<SoundEffectEntry>,
    categoryKey: String,
    query: String,
): List<SoundEffectEntry> {
    val byCat = when {
        categoryKey.startsWith("dir:") -> {
            val prefix = "${categoryKey.removePrefix("dir:")}/"
            entries.filter { it.path.startsWith(prefix) }
        }
        categoryKey == "ext:ogg" -> entries.filter { it.path.endsWith(".ogg", ignoreCase = true) }
        categoryKey == "ext:mp3" -> entries.filter { it.path.endsWith(".mp3", ignoreCase = true) }
        else -> entries
    }
    val q = query.trim().lowercase()
    if (q.isEmpty()) return byCat
    return byCat.filter { entry ->
        q in entry.displayName.lowercase() ||
            q in entry.name.lowercase() ||
            q in entry.path.lowercase() ||
            q in entry.musicName.lowercase() ||
            q == entry.index.toString()
    }
}

private suspend fun openSoundSettingsModal(
    player: Player,
    currentVolume: Float,
    currentPitch: Float,
    onApply: (Float, Float) -> Unit,
) {
    val maxVol = maxOf(4f, defaultVolume.toFloat())
    val maxPitch = maxOf(2f, defaultPitch.toFloat())
    MenuV4.openModal(
        player = player,
        title = "播放参数与资产说明",
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        ui {
            val applyAct = action("sfx_modal_apply") { res ->
                val nextVol = res.float("sfx_slider_volume", currentVolume).coerceIn(0f, 8f)
                val nextPitch = res.float("sfx_slider_pitch", currentPitch).coerceIn(0.05f, 20f)
                selfModal.close()
                onApply(nextVol, nextPitch)
            }
            val resetAct = action("sfx_modal_reset") {
                selfModal.close()
                onApply(
                    defaultVolume.toFloat().coerceIn(0f, 8f),
                    defaultPitch.toFloat().coerceIn(0.05f, 20f),
                )
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                margin = 14f,
            ) {
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "播放通道与目录信息"),
                    align = "left",
                    cell = { growX(); padBottom(4f) },
                )
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padBottom(8f) }) {
                    val channelDesc = if (playViaMusicPacket) {
                        "playMusic 字符串通道（受客户端音乐音量控制）"
                    } else {
                        "Call.sound 通道（使用下方音量/音高参数）"
                    }
                    label(
                        text = "[lightgray]当前通道：[white]$channelDesc[]",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                    label(
                        text = "[lightgray]资产目录：[]",
                        align = "left",
                        cell = { growX() },
                    )
                    row()
                    monoLabel(
                        text = "config/assets/sounds",
                        color = MenuV4Theme.TEXT_SECONDARY,
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(4f) },
                    )
                    row()
                    label(
                        text = "[yellow]提示：官方 v159 中途重发资产会让客户端重载世界，播放时不会自动同步；新放入 .ogg/.mp3 后点击“刷新列表”或执行 /sfx reload。[]",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }

                if (lastDiskSoundWarnings.isNotEmpty()) {
                    row()
                    label(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "音频文件警告 (${lastDiskSoundWarnings.size})"),
                        align = "left",
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_ALERT_BG, margin = 8f, cell = { growX(); padBottom(8f) }) {
                        lastDiskSoundWarnings.take(4).forEachIndexed { idx, warn ->
                            if (idx > 0) row()
                            label(
                                text = "[yellow]- $warn[]",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(2f) },
                            )
                        }
                        if (lastDiskSoundWarnings.size > 4) {
                            row()
                            label(
                                text = "[lightgray]……另有 ${lastDiskSoundWarnings.size - 4} 条警告，请使用 /sfx list 查看。[]",
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                    }
                }

                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()

                label(
                    text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "Call.sound 播放参数") +
                        if (playViaMusicPacket) " [lightgray]（当前为 playMusic 通道，参数仅作备用）[]" else "",
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                slider(
                    id = "sfx_slider_volume",
                    min = 0f,
                    max = maxVol,
                    step = 0.1f,
                    value = currentVolume.coerceIn(0f, maxVol),
                    label = "播放音量",
                    height = 42f,
                    cell = { growX(); padBottom(8f) },
                )
                row()
                slider(
                    id = "sfx_slider_pitch",
                    min = 0.5f,
                    max = maxPitch,
                    step = 0.05f,
                    value = currentPitch.coerceIn(0.5f, maxPitch),
                    label = "播放音高",
                    height = 42f,
                    cell = { growX(); padBottom(10f) },
                )

                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "应用设置"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        action = applyAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.WARNING, "恢复默认"),
                        icon = "refresh",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.WARNING,
                        style = "flatBordert",
                        action = resetAct,
                    )
                }
            }
        }
    }
}

private suspend fun openSoundEffectMenu(player: Player) {
    MenuV4.open(
        player = player,
        title = "音效面板",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var selectedPage by state(1, keyPrefix = "sfxPage")
        var searchQuery by state("", keyPrefix = "sfxSearch")
        var selectedCategory by state("all", keyPrefix = "sfxCategory")
        var playVolume by state(defaultVolume.toFloat().coerceIn(0f, 8f), keyPrefix = "sfxVolume")
        var playPitch by state(defaultPitch.toFloat().coerceIn(0.05f, 20f), keyPrefix = "sfxPitch")

        val entries = loadedSoundEffects()
        val chips = buildSoundFilterChips(entries)
        if (chips.none { it.key == selectedCategory }) {
            selectedCategory = "all"
        }

        ui {
            val searchSubmitAct = action("sfx_search_submit") { res ->
                searchQuery = res.string("sfx_search_field", "").trim()
                selectedPage = 1
                menu.refresh()
            }
            val searchClearAct = action("sfx_search_clear") {
                searchQuery = ""
                selectedPage = 1
                menu.refresh()
            }
            val refreshListAct = action("sfx_refresh_list") {
                MenuV4Toast.info(player, "[green]已刷新小音效列表[]", 2f)
                menu.refresh()
            }
            val openSettingsAct = action("sfx_open_settings") {
                openSoundSettingsModal(
                    player = player,
                    currentVolume = playVolume,
                    currentPitch = playPitch,
                ) { nextVol, nextPitch ->
                    playVolume = nextVol
                    playPitch = nextPitch
                    MenuV4Toast.info(
                        player,
                        "[green]已更新播放参数：音量 %.1f · 音高 %.2f[]".format(nextVol, nextPitch),
                        2.5f,
                    )
                }
                if (!menu.isClosed) menu.refresh()
            }
            val resyncAssetsAct = action("sfx_resync_assets") {
                val confirmed = MenuV4.confirm(
                    player = player,
                    title = "强制重发小音效资产",
                    message = "[yellow]确定要向在线玩家重发世界与小音效资产吗？[]\n\n" +
                        "[lightgray]官方 v159 中途重发资产会让客户端重载世界，可能短暂丢失单位/核心机显示；仅建议排障时手动使用，且受安全人数上限(${maxManualSyncPlayers.coerceAtLeast(1)}人)限制。[]",
                    confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认重发"),
                    cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                    confirmIcon = "upload",
                )
                if (confirmed) {
                    syncSoundAssetsToPlayers(player.name, player)
                }
                if (!menu.isClosed) menu.refresh()
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                breadcrumbBar(
                    currentTitle = "音效面板",
                    cell = { growX(); padBottom(4f) },
                )
                row()
                table(cell = { growX(); padBottom(4f) }) {
                    image(
                        region = "whiteui",
                        height = 3f,
                        scaling = Scaling.stretch,
                        color = MenuV4Theme.ACCENT,
                        cell = { growX(); height(3f) },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX() }) {
                        table(align = "left", cell = { growX(); align("left") }) {
                            table(align = "left", cell = { growX(); align("left") }) {
                                pillTag(
                                    text = MenuV4Theme.tint(
                                        MenuV4Theme.INFO,
                                        if (playViaMusicPacket) "playMusic 通道" else "Call.sound 通道",
                                    ),
                                    bgColor = MenuV4Theme.PILL_INFO_BG,
                                    accentBarColor = MenuV4Theme.INFO,
                                    padH = 8f,
                                    padV = 2f,
                                )
                                if (lastDiskSoundWarnings.isNotEmpty()) {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "警告 ${lastDiskSoundWarnings.size}"),
                                        bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                                        accentBarColor = MenuV4Theme.DANGER,
                                        padH = 8f,
                                        padV = 2f,
                                    )
                                }
                                label(
                                    text = "[#b6beca]共 [white]${entries.size}[#b6beca] 个可用音效[]",
                                    align = "left",
                                    cell = { padLeft(4f); growX() },
                                )
                            }
                            row()
                            val subHint = if (playViaMusicPacket) {
                                "点击条目向全服播放 · 音乐通道受客户端音乐音量影响"
                            } else {
                                "点击条目向全服播放 · 音量 %.1f · 音高 %.2f".format(playVolume, playPitch)
                            }
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, subHint),
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(4f) },
                            )
                        }
                    }
                }

                if (entries.size > 8 || searchQuery.isNotBlank()) {
                    row()
                    searchBar(
                        fieldId = "sfx_search_field",
                        value = searchQuery,
                        hint = "搜索音效名称、编号或路径（回车提交）...",
                        onSubmit = searchSubmitAct,
                        onClear = searchClearAct,
                        cell = { growX(); padBottom(4f) },
                    )
                }

                if (chips.size > 1) {
                    row()
                    filterChipBar(
                        chips = chips,
                        selectedKeys = setOf(selectedCategory),
                        group = "sfxCategoryGroup",
                        idPrefix = "sfx_cat_",
                        style = "flatTogglet",
                        chipHeight = MenuV4Theme.CHIP_HEIGHT,
                        onSelect = { key, _ ->
                            if (key != selectedCategory) {
                                selectedCategory = key
                                selectedPage = 1
                                menu.updateRegion("sfxBody")
                            }
                        },
                        cell = { growX(); padBottom(3f) },
                    )
                }

                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            region(
                id = "sfxBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) },
            ) {
                val filteredEntries = filterSoundEntries(entries, selectedCategory, searchQuery)
                val totalPages = maxOf(1, (filteredEntries.size + sfxMenuPageSize - 1) / sfxMenuPageSize)
                val curPage = selectedPage.coerceIn(1, totalPages)
                selectedPage = curPage
                val start = (curPage - 1) * sfxMenuPageSize
                val pageItems = filteredEntries.drop(start).take(sfxMenuPageSize)

                val playActions = pageItems.mapIndexed { idx, entry ->
                    action("sfx_play_$idx") {
                        val result = playSoundEffect(
                            entry = entry,
                            operator = player.name,
                            volume = playVolume,
                            pitch = playPitch,
                        )
                        player.sendMessage(result.message)
                        MenuV4Toast.info(player, result.message, 2.5f)
                    }
                }
                val emptyRefreshAct = action("sfx_empty_refresh") { menu.refresh() }
                val emptyClearAct = action("sfx_empty_clear") {
                    searchQuery = ""
                    selectedCategory = "all"
                    selectedPage = 1
                    menu.refresh()
                }
                val prevPageAct = action("sfx_page_prev") {
                    if (curPage > 1) {
                        selectedPage = curPage - 1
                        menu.updateRegion("sfxBody")
                    }
                }
                val nextPageAct = action("sfx_page_next") {
                    if (curPage < totalPages) {
                        selectedPage = curPage + 1
                        menu.updateRegion("sfxBody")
                    }
                }

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(
                        desktopWidth = 780f,
                        mediumWidth = null,
                        compactWidth = 420f,
                        desktopBp = 820,
                    ) { colWidth ->
                        val isCompact = colWidth < 600f
                        if (entries.isEmpty()) {
                            emptyState(
                                message = "[yellow]当前没有可播放音效[]\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "请将 .ogg 或 .mp3 放入 assets/sounds 后刷新列表。")}",
                                icon = "infoCircle",
                                actionText = "刷新列表",
                                onAction = emptyRefreshAct,
                                cell = { growX(); padTop(14f) },
                            )
                        } else if (filteredEntries.isEmpty()) {
                            emptyState(
                                message = "[yellow]未找到匹配的音效[]\n${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "请尝试切换分类或清空搜索条件。")}",
                                icon = "zoom",
                                actionText = "重置筛选",
                                onAction = emptyClearAct,
                                cell = { growX(); padTop(14f) },
                            )
                        } else {
                            pageItems.forEachIndexed { idx, entry ->
                                if (idx > 0) row()
                                val metaText = "#${entry.index}  ${if (playViaMusicPacket) entry.musicName else "id=${entry.id}"}  ${entry.path}"
                                buttonTable(
                                    style = "flatBordert",
                                    margin = 0f,
                                    action = playActions[idx],
                                    cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT); padBottom(MenuV4Theme.ROW_GAP) },
                                ) {
                                    image(
                                        region = "whiteui",
                                        width = 3f,
                                        scaling = Scaling.stretch,
                                        color = MenuV4Theme.ACCENT,
                                        cell = { fillY() },
                                    )
                                    table(align = "left", cell = { growX(); pad(8f, 10f); align("left") }) {
                                        table(align = "left", cell = { growX(); align("left") }) {
                                            label(
                                                text = "[${MenuV4Theme.ACCENT}]${entry.displayName}[]",
                                                align = "left",
                                                wrap = true,
                                                cell = { growX() },
                                            )
                                            row()
                                            monoLabel(
                                                text = metaText,
                                                color = MenuV4Theme.TEXT_MUTED,
                                                align = "left",
                                                wrap = isCompact,
                                                cell = { growX(); padTop(2f) },
                                            )
                                        }
                                        image(
                                            region = "playSmall",
                                            size = 18f,
                                            placeholder = "play",
                                            color = MenuV4Theme.ACCENT,
                                            cell = { padLeft(8f); padRight(4f); align("center") },
                                        )
                                        label(
                                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "播放"),
                                            align = "right",
                                            cell = { align("right") },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (totalPages > 1) {
                    row()
                    pagerBar(
                        page = curPage,
                        totalPages = totalPages,
                        onPrev = prevPageAct,
                        onNext = nextPageAct,
                        extraText = "共 ${filteredEntries.size} 个",
                        cell = { growX(); padTop(4f); padBottom(2f) },
                    )
                }
            }

            row()

            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padTop(4f); padBottom(4f) }) {
                defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                iconTextButton(
                    text = "刷新列表",
                    icon = "refresh",
                    iconSize = 18f,
                    iconGap = 6f,
                    iconColor = MenuV4Theme.INFO,
                    style = "flatBordert",
                    action = refreshListAct,
                )
                iconTextButton(
                    text = "播放设置",
                    icon = "settings",
                    iconSize = 18f,
                    iconGap = 6f,
                    iconColor = MenuV4Theme.ACCENT,
                    style = "flatBordert",
                    action = openSettingsAct,
                )
                iconTextButton(
                    text = MenuV4Theme.tint(MenuV4Theme.DANGER, "重发资产"),
                    icon = "upload",
                    iconSize = 18f,
                    iconGap = 6f,
                    iconColor = MenuV4Theme.DANGER,
                    style = "flatBordert",
                    action = resyncAssetsAct,
                )
            }
        }
    }
}

// 在脚本加载阶段先注册一次；onEnable/WorldLoadEvent 还会再兜底注册。
// 地图加载可能替换 state.data，若只在脚本加载时注册，玩家首次进服可能拿不到 sfx-* 资产，
// 直到脚本后续 /sfx play/list 再注册，导致“首次进服无声，重进正常”。
ensureSoundAssetsForWorld("script-load")

listen<EventType.WorldLoadEvent> {
    ensureSoundAssetsForWorld("world-load")
}

listen<EventType.PlayerJoin> { event ->
    recentJoinAt[event.player.uuid()] = System.currentTimeMillis()
}

listen<EventType.PlayerLeave> { event ->
    recentJoinAt.remove(event.player.uuid())
    syncedSoundAssets.remove(event.player.uuid())
}

onEnable {
    ensureSoundAssetsForWorld("enable")
}

command("sfx", "管理指令：播放服务器预置小音效") {
    aliases = listOf("soundfx", "sounds", "音效", "小音效", "播放音效")
    usage = "[list|play <编号/名称>|dir|reload|sync]"
    permission = "wayzer.admin.soundEffect"
    body {
        val p = player
        val first = arg.getOrNull(0)
        when (first?.lowercase()) {
            null, "menu", "菜单" -> {
                if (p != null) openSoundEffectMenu(p) else reply(soundEffectListText().with())
            }
            "list", "列表" -> reply(soundEffectListText().with())
            "dir", "目录" -> reply("[cyan]小音效目录：[white]${soundAssetDir().absolutePath}".with())
            "reload", "重载", "刷新资产" -> {
                val (changed, entries) = runCatching {
                    val diskFiles = inspectDiskSounds(soundAssetDir(), diskSoundCache, force = true)
                    ensureSoundAssetsFromDisk(diskFiles) to soundEntriesFromLoadedAssets(diskFiles)
                }.getOrElse {
                    returnReply("[red]刷新小音效资产失败：[white]${it.message ?: it.javaClass.simpleName}".with())
                }
                reply("[green]已刷新小音效资产，变更 $changed 个。\n${soundEffectListText(entries)}".with())
            }
            "sync", "同步", "同步资产" -> {
                syncSoundAssetsToPlayers(p?.name ?: "控制台", p)
                reply("[yellow]已开始分批同步世界与服务器资产，请稍候。此操作会让客户端重载世界，可能短暂丢失单位/核心机显示；仅建议排障时手动使用。".with())
            }
            "play", "播放" -> {
                val target = arg.drop(1).joinToString(" ").takeIf { it.isNotBlank() }
                    ?: returnReply("[red]用法：/sfx play <编号/名称>".with())
                val entry = resolveSoundEffect(target)
                    ?: returnReply("[red]未找到小音效：[white]$target\n${soundEffectListText()}".with())
                val result = playSoundEffect(entry, p?.name ?: "控制台")
                reply(result.message.with())
            }
            else -> {
                val target = arg.joinToString(" ")
                val entry = resolveSoundEffect(target)
                    ?: returnReply("[red]未找到小音效：[white]$target\n${soundEffectListText()}".with())
                val result = playSoundEffect(entry, p?.name ?: "控制台")
                reply(result.message.with())
            }
        }
    }
}

PermissionApi.registerDefault("wayzer.admin.soundEffect", group = "@admin")
