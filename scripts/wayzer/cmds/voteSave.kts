@file:Depends("wayzer/vote", "投票实现")
@file:Depends("wayzer/map/autoSave", "存档槽列表")

package wayzer.cmds

import arc.struct.StringMap
import coreLibrary.lib.with
import coreMindustry.lib.broadcast
import kotlinx.coroutines.CancellationException
import mindustry.Vars
import mindustry.core.GameState
import mindustry.io.SaveIO
import wayzer.VoteService
import wayzer.map.AutoSave
import java.util.Date
import java.util.logging.Level

name = "投票创建存档"

private val voteSaveSlots = 106..110
private val minVoteSaveIntervalMillis by config.key(5 * 60_000L, "投票创建存档成功后的最小间隔(ms)")
private var lastVoteSaveAt = 0L

private fun sanitizeNote(text: String): String =
    text.replace('\n', ' ').replace('\r', ' ').trim().take(80)

private fun cooldownLeftMillis(): Long =
    (lastVoteSaveAt + minVoteSaveIntervalMillis - System.currentTimeMillis()).coerceAtLeast(0L)

private fun formatLeft(ms: Long): String =
    "${(ms + 999L) / 1000L}秒"

private fun chooseVoteSaveSlot(): Int {
    voteSaveSlots.firstOrNull {
        val file = SaveIO.fileFor(it)
        !file.exists() || !SaveIO.isSaveValid(file)
    }?.let { return it }
    return voteSaveSlots.minByOrNull { SaveIO.fileFor(it).lastModified() } ?: voteSaveSlots.first
}

private fun slotStateText(slot: Int): String {
    val file = SaveIO.fileFor(slot)
    if (!file.exists()) return "[green]空槽"
    if (!SaveIO.isSaveValid(file)) return "[scarlet]原槽位存档损坏，将覆盖"
    return "[yellow]将覆盖原存档，原保存时间：${Date(file.lastModified())}"
}

private var voteSaveInProgress = false
private val autoSave = contextScript<AutoSave>()

private suspend fun writeVoteSave(slot: Int, note: String, starterName: String): Boolean {
    // 投票回调在游戏线程执行；等待后台提交期间同样只允许一个投票存档。
    if (voteSaveInProgress) return false
    voteSaveInProgress = true
    try {
        val saved = with(autoSave) {
            writeGameSaveSlot(slot) {
                val description = buildString {
                    append(Vars.state.map.description())
                    append("\n\n[gray]MDT投票存档：由 ")
                    append(starterName)
                    append(" 发起")
                    if (note.isNotBlank()) {
                        append("；备注：")
                        append(note)
                    }
                }
                StringMap.of(
                    "name", "[投票存档$slot]" + Vars.state.map.name(),
                    "description", description,
                    "author", Vars.state.map.author(),
                )
            }
        }
        if (saved) lastVoteSaveAt = System.currentTimeMillis()
        return saved
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.log(Level.SEVERE, "投票创建存档失败", e)
        return false
    } finally {
        voteSaveInProgress = false
    }
}


fun VoteService.registerVoteSave() {
    addSubVote("保存当前游戏", "[存档ID] [备注]", "save", "存档") {
        if (!Vars.state.`is`(GameState.State.playing))
            returnReply("[red]当前不在游戏中，不能创建存档。".with())

        if (voteSaveInProgress)
            returnReply("[yellow]已有投票存档正在写入，请稍等。".with())

        val left = cooldownLeftMillis()
        if (left > 0)
            returnReply("[yellow]距离上次投票存档成功还需要等待 [white]${formatLeft(left)}[yellow]。".with())

        val first = arg.firstOrNull()
        val explicitSlot = first?.toIntOrNull()
        if (explicitSlot == null && first != null && first.all { it.isDigit() })
            returnReply("[red]存档编号不合法。可用槽位：${voteSaveSlots.first}-${voteSaveSlots.last}".with())

        val slot = explicitSlot ?: chooseVoteSaveSlot()
        if (slot !in voteSaveSlots)
            returnReply("[red]投票存档只能使用槽位 ${voteSaveSlots.first}-${voteSaveSlots.last}，避免覆盖自动存档/系统临时槽。".with())

        val note = sanitizeNote((if (explicitSlot == null) arg else arg.drop(1)).joinToString(" "))
        val starter = player!!
        val starterName = starter.plainName()
        val eventDesc = "创建存档([green]{slot}[])".with("slot" to slot)
        val extDesc = """
            |[white]目标槽位：[yellow]$slot [gray]（投票存档槽：${voteSaveSlots.first}-${voteSaveSlots.last}）
            |[white]当前地图：[accent]${Vars.state.map.name()}[]
            |[white]备注：[lightgray]${note.ifBlank { "无" }}[]
            |[white]槽位状态：${slotStateText(slot)}
        """.trimMargin()

        VoteService.start(starter, eventDesc, extDesc = extDesc, supportSingle = true) {
            val currentLeft = cooldownLeftMillis()
            if (currentLeft > 0) {
                broadcast("[yellow]投票已通过，但投票存档冷却中，剩余 [white]${formatLeft(currentLeft)}[yellow]。".with())
                return@start
            }
            if (voteSaveInProgress) {
                broadcast("[yellow]投票已通过，但已有投票存档正在写入，请稍等。".with())
                return@start
            }
            if (writeVoteSave(slot, note, starterName)) {
                broadcast("[green]投票存档创建成功，存档号：[red]{slot}[green]。可用 [gold]/slots[] 查看，或 [gold]/vote rollback {slot}[] 回档。".with("slot" to slot))
            } else {
                broadcast("[red]投票存档创建失败：当前不在游戏中或写入存档时发生错误，请查看服务端日志。".with())
            }
        }
    }
}

onEnable {
    VoteService.registerVoteSave()
}
