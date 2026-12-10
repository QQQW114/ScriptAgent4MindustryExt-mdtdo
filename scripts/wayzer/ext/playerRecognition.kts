@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能设置")

package wayzer.ext

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.PlayerRecognizedEvent
import wayzer.lib.RecognitionChangedEvent
import wayzer.lib.ServerFeatureSettings
import java.time.LocalDate

private val trustLevel = contextScript<wayzer.user.TrustLevel>()

fun playerReceivedRecognitions(uid: String): Int = MdtStorage.getRecognition(uid).received
fun playerGivenRecognitions(uid: String): Int = MdtStorage.getRecognition(uid).given

private fun emitRecognitionChanged(fromUid: String, targetUid: String) {
    launch {
        PlayerRecognizedEvent(fromUid, targetUid).emitAsync()
        RecognitionChangedEvent(setOf(fromUid, targetUid)).emitAsync()
    }
}

private fun todayKey(): String = LocalDate.now().toString()

private fun onlinePlayerByUid(uid: String): Player? =
    Groups.player.find { PlayerData[it].id == uid }

private val ipv4Regex = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")

private fun normalizeIp(raw: String?): String =
    raw?.let { ipv4Regex.find(it)?.value ?: it.trim().substringBefore('%') }
        ?.takeIf { it.isNotBlank() }
        ?: "unknown"

private fun playerIp(player: Player): String =
    normalizeIp(player.con?.address ?: player.ip())

private fun subjectIp(uid: String, onlineIp: String?): String? =
    onlineIp?.takeIf { it != "unknown" }
        ?: MdtStorage.getSubjectLastIp(uid)?.let { normalizeIp(it) }?.takeIf { it != "unknown" }

private fun resolveRecognitionTarget(text: String): Pair<String, String> {
    val data = PlayerData.findByShortId(text)
    val uid = data?.id ?: text
    val name = data?.player?.name ?: data?.name ?: text
    return uid to name
}

suspend fun recognizePlayer(viewer: Player, targetUid: String, targetName: String): Boolean =
    withContext(Dispatchers.game) {
        if (ServerFeatureSettings.getOrNull()?.socialActionsEnabled() == false) {
            viewer.sendMessage("[yellow]点赞/点踩/认可功能已被关闭，请联系管理员。")
            return@withContext false
        }
        val data = PlayerData[viewer]
        val fromUid = data.id
        if (fromUid == targetUid) {
            viewer.sendMessage("[yellow]不能认可自己哦！")
            return@withContext false
        }
        val levelError = "[yellow]等级不足，2级玩家才能认可他人哦！"
        if (!data.authed) {
            viewer.sendMessage(levelError)
            return@withContext false
        }

        val admin = viewer.admin
        val viewerIp = playerIp(viewer)
        val onlineTargetIp = onlinePlayerByUid(targetUid)?.let(::playerIp)
        val today = todayKey()
        val error = withContext(Dispatchers.IO) check@{
            val level = if (admin) 4 else with(trustLevel) { getTrustLevel(fromUid) }
            if (level < 2) return@check levelError
            val fromIp = subjectIp(fromUid, viewerIp)
            if (fromIp != null && fromIp == subjectIp(targetUid, onlineTargetIp)) {
                return@check "[yellow]同IP账号之间不能认可，避免刷认可/MDC哦！"
            }
            MdtStorage.pruneRecognitionDaily(today)
            when {
                MdtStorage.hasRecognitionPair(fromUid, targetUid) ->
                    "[yellow]你已经认可过 [white]$targetName[] 了，每个玩家只能认可同一个人一次"
                MdtStorage.hasDailyRecognition(today, fromUid) ->
                    "[yellow]你今天已经认可过别人了，明天再来吧！"
                !MdtStorage.recordRecognition(today, fromUid, targetUid) ->
                    "[yellow]认可失败：你今天已认可过别人，或已认可过该玩家"
                else -> null
            }
        }
        if (error != null) {
            viewer.sendMessage(error)
            return@withContext false
        }

        viewer.sendMessage("[green]你认可了 [white]$targetName[green]！")
        onlinePlayerByUid(targetUid)?.sendMessage("[green]你被 [white]${viewer.name}[green] 认可了！")
        emitRecognitionChanged(fromUid, targetUid)
        true
    }


command("recognize", "认可一名玩家") {
    usage = "<玩家id/3位id>"
    aliases = listOf("认可")
    attr(ClientOnly)
    body {
        if (arg.isEmpty()) replyUsage()
        val (targetUid, targetName) = resolveRecognitionTarget(arg[0])
        recognizePlayer(player!!, targetUid, targetName)
    }
}

