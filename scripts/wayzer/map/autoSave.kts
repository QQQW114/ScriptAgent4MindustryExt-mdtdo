package wayzer.map

import arc.files.Fi
import arc.struct.StringMap
import arc.util.io.FastDeflaterOutputStream
import cf.wayzer.placehold.VarString
import coreLibrary.lib.util.loop
import coreMindustry.lib.game
import coreMindustry.lib.gamePost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.core.GameState
import mindustry.io.SaveIO
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.lang.reflect.Method
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.logging.Level

name = "自动存档"
val autoSaveRange = 100 until 106
val voteSaveRange = 106 until 111

private fun saveSlotLine(id: Int, label: String): VarString? {
    val file = SaveIO.fileFor(id)
    if (!file.exists()) return null
    return if (SaveIO.isSaveValid(file)) {
        "[red]{id}[]: [yellow]{label}[] / [white]Save on {t | date \"HH:mm\"}".with(
            "id" to id,
            "label" to label,
            "t" to Date(file.lastModified())
        )
    } else {
        "[red]{id}[]: [scarlet]{label}[] / 存档损坏".with("id" to id, "label" to label)
    }
}

command("slots", "列出自动保存的存档") {
    body {
        val autoList = autoSaveRange.mapNotNull { saveSlotLine(it, "自动存档") }
        val voteList = voteSaveRange.mapNotNull { saveSlotLine(it, "投票存档") }
        reply(
            """
            |[green]===[white] 自动存档 [green]===
            |{autoList|joinLines}
            |[green]===[white] 投票存档 [green]===
            |{voteList|joinLines}
            |[gray]回档：/vote rollback <存档ID>
            |[gray]创建投票存档：/vote save [存档ID] [备注]
            |[green]===[white] 自动{autoRange} / 投票{voteRange} [green]===
        """.trimMargin().with(
            "autoRange" to autoSaveRange,
            "voteRange" to voteSaveRange,
            "autoList" to autoList,
            "voteList" to voteList
        )
        )
    }
}

val nextSaveTime: Date
    get() {//Every 10 minutes
        val t = Calendar.getInstance()
        t.set(Calendar.SECOND, 0)
        val mNow = t.get(Calendar.MINUTE)
        t.add(Calendar.MINUTE, (mNow + 10) / 10 * 10 - mNow)
        return t.time
    }

private val saveWriter by lazy {
    val methods = SaveIO::class.java.methods
    fun writeMethod(destination: Class<*>, options: Class<*>) = methods.firstOrNull {
        it.name == "write" && it.parameterTypes.contentEquals(arrayOf(destination, options))
    }

    // 旧版写 StringMap，新版写 SaveOptions；流重载不存在时保留原生文件写法。
    val legacy = writeMethod(Fi::class.java, StringMap::class.java)
    if (legacy != null) {
        TaggedSaveWriter(legacy, writeMethod(OutputStream::class.java, StringMap::class.java)) { it }
    } else {
        val optionsClass = Class.forName("mindustry.io.SaveOptions")
        val constructor = optionsClass.getDeclaredConstructor()
        val tagsField = optionsClass.getField("extraTags")
        val file = writeMethod(Fi::class.java, optionsClass)
            ?: error("当前 Mindustry 版本找不到可用的 SaveIO.write(Fi, tags/options) 方法")
        TaggedSaveWriter(file, writeMethod(OutputStream::class.java, optionsClass)) { tags ->
            constructor.newInstance().also { tagsField.set(it, tags) }
        }
    }
}

private class TaggedSaveWriter(
    val file: Method,
    val stream: Method?,
    val options: (StringMap) -> Any,
)

private val saveSlotMutex = Mutex()
private data class StoredSnapshot(val file: Path, val bytes: ByteArrayOutputStream?)

private fun publishSave(file: Path, writer: (Path) -> Unit) {
    Files.createDirectories(file.parent)
    // 和槽位放在同一目录，完整写毕后才替换旧槽位，不让 /slots 或 /vote rollback 看到半个文件。
    val temp = Files.createTempFile(file.parent, ".mdt-save-", ".tmp")
    try {
        writer(temp)
        try {
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }
}

suspend fun writeGameSaveSlot(id: Int, extraTags: () -> StringMap): Boolean = saveSlotMutex.withLock {
    val writer = saveWriter
    // 地图、单位和 SaveWriteEvent 仍由游戏线程读取和执行；后台只接触已完成的字节快照。
    val snapshot = withContext(Dispatchers.gamePost) {
        if (!state.`is`(GameState.State.playing)) return@withContext null
        val file = SaveIO.fileFor(id).file().toPath().toAbsolutePath()
        val options = writer.options(extraTags())
        val streamWriter = writer.stream
        if (streamWriter == null) {
            publishSave(file) { writer.file.invoke(null, Fi(it.toFile()), options) }
            return@withContext StoredSnapshot(file, null)
        }
        val bytes = ByteArrayOutputStream(256 * 1024)
        streamWriter.invoke(null, bytes, options)
        StoredSnapshot(file, bytes)
    } ?: return@withLock false
    snapshot.bytes?.let { bytes ->
        withContext(Dispatchers.IO) {
            publishSave(snapshot.file) { temporary ->
                Files.newOutputStream(temporary).buffered(8192).use { output ->
                    FastDeflaterOutputStream(output).use { bytes.writeTo(it) }
                }
            }
        }
    }
    true
}

onEnable {
    loop {
        val nextTime = nextSaveTime.time
        delay(nextTime - System.currentTimeMillis())
        val minute = ((nextTime / TimeUnit.MINUTES.toMillis(1)) % 60).toInt()
        val id = autoSaveRange.first + minute / 10
        try {
            val saved = writeGameSaveSlot(id) {
                StringMap.of(
                    "name", "[回档$id]" + state.map.name(),
                    "description", state.map.description(),
                    "author", state.map.author(),
                )
            }
            if (saved) withContext(Dispatchers.game) {
                broadcast("[green]自动存档完成(整10分钟一次),存档号 [red]{id}".with("id" to id))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.log(Level.SEVERE, "自动存档出错", e)
        }
    }
}
