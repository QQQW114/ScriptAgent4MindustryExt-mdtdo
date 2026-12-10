@file:Depends("coreMindustry/menu", "菜单系统与跨菜单导航")

package wayzer.cmds

import coreLibrary.lib.PermissionApi
import coreLibrary.lib.event.RequestPermissionEvent
import coreLibrary.lib.with
import coreMindustry.lib.MenuNav
import coreMindustry.lib.RootCommands
import coreMindustry.lib.command
import coreMindustry.lib.game
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.game.Team
import mindustry.gen.FollowUpMenuCallPacket
import mindustry.gen.HideFollowUpMenuCallPacket
import mindustry.gen.HideMenuBuilderCallPacket
import mindustry.gen.InfoMessageCallPacket
import mindustry.gen.MenuBuilderCallPacket
import mindustry.gen.MenuBuilderUpdateCallPacket
import mindustry.gen.MenuCallPacket
import mindustry.gen.Player
import mindustry.gen.SendMessageCallPacket
import mindustry.gen.SendMessageCallPacket2
import mindustry.gen.SetHudTextCallPacket
import mindustry.gen.SetHudTextReliableCallPacket
import mindustry.gen.TextInputCallPacket
import mindustry.gen.TextInputCallPacket2
import mindustry.net.NetConnection
import mindustry.net.Packets
import mindustry.net.Streamable
import mindustry.ui.Menus
import mindustry.ui.builder.MenuResult
import mindustry.ui.builder.UiDslWriter
import wayzer.lib.PlayerData
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 本地开发服菜单实机抓包工具（仅限服务器控制台调用）。
 *
 * 原理：构造虚拟 NetConnection 与虚拟 Player，执行真实指令并拦截发往该连接的
 * Menu / FollowUpMenu / MenuBuilder / MenuBuilderUpdate / Hide / TextInput / InfoMessage / Chat 包，
 * 可选执行多步模拟点击，导出标准化 MenuSnapshot JSON 供外部渲染器生成 PNG 与布局体检报告。
 */
name = "菜单可视化抓包"

private val previewAdminPlayers = ConcurrentHashMap.newKeySet<Player>()
private val colorTagStripRegex = Regex("\\[(?:#[0-9a-fA-F]{3,8}|[a-zA-Z0-9_]*)]")

private fun stripColorTags(raw: String): String =
    colorTagStripRegex.replace(raw.replace("[[", "["), "").trim()

private fun jsonEscape(value: String?): String {
    if (value == null) return "null"
    val sb = StringBuilder(value.length + 16)
    sb.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch.code < 0x20) {
                sb.append("\\u%04x".format(ch.code))
            } else {
                sb.append(ch)
            }
        }
    }
    sb.append('"')
    return sb.toString()
}

private data class V3ButtonRef(
    val id: String,
    val label: String,
)

private fun parseQuotedString(src: String, startQuote: Int): Pair<String, Int> {
    val sb = StringBuilder()
    var i = startQuote + 1
    while (i < src.length && src[i] != '"') {
        val c = src[i]
        if (c == '\\' && i + 1 < src.length) {
            val next = src[i + 1]
            sb.append(if (next == 'n') '\n' else next)
            i += 2
            continue
        }
        sb.append(c)
        i++
    }
    val nextIdx = if (i < src.length && src[i] == '"') i + 1 else i
    return sb.toString() to nextIdx
}

private fun extractV3Buttons(msui: String): List<V3ButtonRef> {
    val out = mutableListOf<V3ButtonRef>()
    var i = 0
    val n = msui.length

    fun skipWs() {
        while (i < n) {
            val c = msui[i]
            if (c.isWhitespace()) {
                i++
                continue
            }
            if (c == '/' && i + 1 < n && msui[i + 1] == '/') {
                while (i < n && msui[i] != '\n') i++
                continue
            }
            break
        }
    }

    fun readBare(): String {
        val s = i
        while (i < n) {
            val c = msui[i]
            if (c.isWhitespace() || c == '{' || c == '}' || c == ':' || c == '"') break
            i++
        }
        return msui.substring(s, i)
    }

    fun readVal(): String {
        skipWs()
        if (i < n && msui[i] == '"') {
            val (str, nextIdx) = parseQuotedString(msui, i)
            i = nextIdx
            return str
        }
        return readBare()
    }

    fun scanBlock(nodeType: String?) {
        var textVal = ""
        var clickedVal: String? = null
        while (i < n) {
            skipWs()
            if (i >= n || msui[i] == '}') {
                if (i < n && msui[i] == '}') i++
                break
            }
            val ident = readBare()
            if (ident.isEmpty()) {
                i++
                continue
            }
            if (ident == "row") continue
            skipWs()
            var shorthand: String? = null
            if (i < n && msui[i] == ':') {
                i++
                shorthand = readVal()
                skipWs()
            }
            if (i < n && msui[i] == '{') {
                i++
                val isBtn = ident == "button" || ident == "imageButton" || ident == "buttonTable"
                if (isBtn) {
                    val subStart = out.size
                    var btnText = shorthand ?: ""
                    var btnClicked: String? = null
                    // Scan button body while preserving nested widgets if buttonTable
                    var depth = 1
                    while (i < n && depth > 0) {
                        skipWs()
                        if (i >= n) break
                        if (msui[i] == '}') {
                            depth--
                            i++
                            break
                        }
                        val k = readBare()
                        if (k.isEmpty()) {
                            i++
                            continue
                        }
                        skipWs()
                        var v: String? = null
                        if (i < n && msui[i] == ':') {
                            i++
                            v = readVal()
                            skipWs()
                        }
                        if (i < n && msui[i] == '{') {
                            i++
                            if (ident == "buttonTable" && k == "label" && v != null && btnText.isEmpty()) {
                                btnText = v
                            }
                            scanBlock(k)
                        } else if (v != null) {
                            when (k) {
                                "text" -> if (btnText.isEmpty()) btnText = v
                                "clicked" -> btnClicked = v
                                "icon" -> if (btnText.isEmpty()) btnText = "[$v]"
                            }
                        }
                    }
                    if (btnClicked != null) {
                        out.add(subStart, V3ButtonRef(btnClicked, btnText))
                    }
                } else {
                    scanBlock(ident)
                }
            } else if (shorthand != null) {
                when (ident) {
                    "text" -> if (nodeType != null && textVal.isEmpty()) textVal = shorthand
                    "clicked" -> if (nodeType != null) clickedVal = shorthand
                }
            }
        }
        if (clickedVal != null && (nodeType == "button" || nodeType == "imageButton" || nodeType == "buttonTable")) {
            out.add(V3ButtonRef(clickedVal!!, textVal))
        }
    }

    scanBlock(null)
    return out
}

private data class ActiveLegacyMenu(
    val menuId: Int,
    val followup: Boolean,
    val title: String,
    val options: List<String>,
)

private data class ActiveV3Menu(
    val id: Int,
    val token: Long,
    val title: String,
    val hideOnClick: Boolean,
    val msui: String,
    val buttons: List<V3ButtonRef>,
)

private class CaptureFrame(
    val seq: Int,
    val tMs: Long,
    val kind: String,
    val jsonFields: String,
)

private class CaptureNetConnection(
    mobileFlag: Boolean,
    uuidStr: String,
    private val onTextureStream: (name: String, pngBytes: ByteArray) -> Unit,
    private val onPacket: (Any, Boolean) -> Unit,
) : NetConnection("127.0.0.1") {
    init {
        mobile = mobileFlag
        uuid = uuidStr
        usid = uuidStr
        hasConnected = true
        hasBegunConnecting = true
        hasDisconnected = false
    }

    private fun handleStream(stream: Streamable, data: ByteArrayOutputStream) {
        if (stream !is Packets.TextureStream) return
        runCatching {
            DataInputStream(ByteArrayInputStream(data.toByteArray())).use { input ->
                val name = input.readUTF()
                val len = input.readInt()
                if (len < 0 || len > 2 * 1024 * 1024) return
                val bytes = ByteArray(len)
                if (len > 0) input.readFully(bytes)
                onTextureStream(name, bytes)
            }
        }
    }

    override fun sendStream(stream: Streamable, data: ByteArrayOutputStream) {
        handleStream(stream, data)
    }

    override fun sendStreamAsync(stream: Streamable, data: ByteArrayOutputStream) {
        handleStream(stream, data)
    }

    override fun send(obj: Any, reliable: Boolean) {
        onPacket(obj, reliable)
    }

    override fun close() {}
}

private fun formatOptionsJson(options: Array<Array<String?>?>?): String {
    if (options == null) return "[]"
    return options.joinToString(",", "[", "]") { row ->
        if (row == null) "[]" else row.joinToString(",", "[", "]") { cell -> jsonEscape(cell) }
    }
}

private fun flattenOptions(options: Array<Array<String?>?>?): List<String> {
    if (options == null) return emptyList()
    val list = mutableListOf<String>()
    for (row in options) {
        if (row == null || row.isEmpty()) continue
        for (cell in row) {
            if (cell != null) list.add(cell)
        }
    }
    return list
}

private fun resolveLegacyChoice(step: String, options: List<String>): Int? {
    val trimmed = step.trim()
    val lower = trimmed.lowercase()
    if (lower == "cancel" || lower == "back" || lower == "close" || trimmed == "-1") return -1
    trimmed.toIntOrNull()?.let { idx ->
        return if (idx in options.indices) idx else null
    }
    if (lower == "next") {
        val idx = options.indexOfFirst { stripColorTags(it) == "->" || stripColorTags(it).contains("下一页") }
        return if (idx >= 0) idx else null
    }
    if (lower == "prev") {
        val idx = options.indexOfFirst { stripColorTags(it) == "<-" || stripColorTags(it).contains("上一页") }
        return if (idx >= 0) idx else null
    }
    val needle = if (lower.startsWith("text:")) trimmed.substring(5) else trimmed
    val idx = options.indexOfFirst { stripColorTags(it).contains(needle, ignoreCase = true) }
    return if (idx >= 0) idx else null
}

private fun resolveV3Choice(step: String, buttons: List<V3ButtonRef>): Pair<Boolean, String?> {
    // Returns Pair(found, resultIdOrNullForCancel)
    val trimmed = step.trim()
    val lower = trimmed.lowercase()
    if (lower == "cancel" || lower == "back" || lower == "native-back") return true to null
    if (lower.startsWith("id:")) {
        val targetId = trimmed.substring(3)
        val hit = buttons.firstOrNull { it.id == targetId }
        return if (hit != null) true to hit.id else false to null
    }
    trimmed.toIntOrNull()?.let { idx ->
        return if (idx in buttons.indices) true to buttons[idx].id else false to null
    }
    if (lower == "next") {
        val hit = buttons.firstOrNull { stripColorTags(it.label) == "->" || stripColorTags(it.label).contains("下一页") }
        return if (hit != null) true to hit.id else false to null
    }
    if (lower == "prev") {
        val hit = buttons.firstOrNull { stripColorTags(it.label) == "<-" || stripColorTags(it.label).contains("上一页") }
        return if (hit != null) true to hit.id else false to null
    }
    val needle = if (lower.startsWith("text:")) trimmed.substring(5) else trimmed
    val hit = buttons.firstOrNull { stripColorTags(it.label).contains(needle, ignoreCase = true) }
    return if (hit != null) true to hit.id else false to null
}

listenTo<RequestPermissionEvent> {
    val p = subject as? Player ?: return@listenTo
    if (previewAdminPlayers.contains(p)) {
        directReturn(PermissionApi.Result.Has)
    }
}

command("menupreview", "控制台调试：虚拟玩家抓取真实菜单数据包导出 JSON") {
    aliases = listOf("mpv")
    permission = "wayzer.admin.menuPreview"
    usage = "status | out=<路径> [role=guest|level1|admin4] [mobile=true|false] [clicks=a,b] [wait=1800] -- <指令>"
    body {
        if (player != null) {
            returnReply("[red]该调试命令仅允许在服务器控制台使用。".with())
        }
        val first = arg.firstOrNull()?.lowercase()
        if (first == null || first == "help") {
            reply("[cyan]menupreview 用法：menupreview out=<json路径> [role=guest|level1|admin4] [mobile=false] [clicks=0,next] [wait=1800] -- /help".with())
            return@body
        }
        if (first == "status") {
            reply("MENUPREVIEW_STATUS ready=true netServer=${Vars.net.server()} players=${mindustry.gen.Groups.player.size()}".with())
            return@body
        }
        if (!Vars.net.server()) {
            returnReply("MENUPREVIEW_ERR reason=net_server_inactive".with())
        }

        val sepIdx = arg.indexOf("--")
        if (sepIdx < 0 || sepIdx + 1 >= arg.size) {
            returnReply("MENUPREVIEW_ERR reason=missing_command_separator".with())
        }

        val kvArgs = arg.subList(0, sepIdx)
        val cmdTokens = arg.subList(sepIdx + 1, arg.size)
        val rawCmd = cmdTokens.joinToString(" ").trim()
        val fullCmd = if (rawCmd.startsWith("/")) rawCmd else "/$rawCmd"

        var outPath = ""
        var role = "admin4"
        var isMobile = false
        var clicksRaw = ""
        var waitMs = 1800L

        for (token in kvArgs) {
            val eq = token.indexOf('=')
            if (eq <= 0) continue
            val k = token.substring(0, eq).trimStart('-').lowercase()
            val v = token.substring(eq + 1)
            when (k) {
                "out" -> outPath = v
                "role" -> role = v.lowercase()
                "mobile" -> isMobile = v.equals("true", ignoreCase = true) || v == "1"
                "clicks" -> clicksRaw = v
                "wait" -> waitMs = v.toLongOrNull()?.coerceIn(300L, 15_000L) ?: 1800L
            }
        }
        if (outPath.isBlank()) {
            returnReply("MENUPREVIEW_ERR reason=missing_out_path".with())
        }
        val outCanonical = runCatching { java.io.File(outPath).canonicalFile.toPath().normalize() }.getOrNull()
        val allowedRoots = listOf(
            java.io.File(".scratch").canonicalFile.toPath().normalize(),
            java.io.File("..", ".scratch").canonicalFile.toPath().normalize(),
            java.io.File("config", "menu-preview").canonicalFile.toPath().normalize(),
        )
        if (outCanonical == null ||
            !outCanonical.toString().endsWith(".json", ignoreCase = true) ||
            allowedRoots.none { outCanonical.startsWith(it) }
        ) {
            returnReply("MENUPREVIEW_ERR reason=out_path_not_allowed".with())
        }
        if (role !in setOf("guest", "level1", "admin4")) {
            returnReply("MENUPREVIEW_ERR reason=invalid_role_$role".with())
        }
        val clickSteps = if (clicksRaw.isBlank()) emptyList() else clicksRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

        val startedAt = System.currentTimeMillis()
        val seqGen = AtomicInteger(0)
        val frames = CopyOnWriteArrayList<CaptureFrame>()
        val warnings = CopyOnWriteArrayList<String>()
        val openLegacy = LinkedHashMap<Int, ActiveLegacyMenu>()
        val openV3 = LinkedHashMap<Int, ActiveV3Menu>()
        var lastTopKind: String? = null
        var lastTopId: Int? = null
        var lastMenuSeq = 0
        var lastV3OpenMs = -1L
        var lastV3OpenId = Int.MIN_VALUE
        val capturing = AtomicBoolean(true)
        val capturedTextures = ConcurrentHashMap<String, ByteArray>()
        val expectedNetTextures = ConcurrentHashMap.newKeySet<String>()
        val netTexRegex = Regex("\\bnet-[a-zA-Z0-9_-]+")
        val lastTextureAtMs = AtomicLong(0L)
        val pendingNetTextureWait = AtomicBoolean(false)

        fun recordExpectedNetTextures(msui: String) {
            var found = false
            netTexRegex.findAll(msui).forEach { m ->
                expectedNetTextures.add(m.value)
                found = true
            }
            if (found) pendingNetTextureWait.set(true)
        }

        val uuidStr = "preview-$role-${Random.nextInt(100_000, 999_999)}"
        lateinit var fakePlayer: Player

        val captureCon = CaptureNetConnection(
            mobileFlag = isMobile,
            uuidStr = uuidStr,
            onTextureStream = { rawName, pngBytes ->
                if (!capturing.get()) return@CaptureNetConnection
                val regionKey = if (rawName.startsWith("net-")) rawName else "net-$rawName"
                if (pngBytes.isEmpty()) {
                    capturedTextures.remove(regionKey)
                } else {
                    capturedTextures[regionKey] = pngBytes
                }
                lastTextureAtMs.set(System.currentTimeMillis())
            },
        ) { packet, _ ->
            if (!capturing.get()) return@CaptureNetConnection
            val now = System.currentTimeMillis()
            val tMs = now - startedAt
            when (packet) {
                is MenuCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    val titleStr = packet.title ?: ""
                    val msgStr = packet.message ?: ""
                    if (openV3.isNotEmpty()) {
                        warnings.add("v3_overlay_under_legacy: MenuV3(${openV3.values.joinToString { it.title }}) 未关闭即弹出旧式菜单($titleStr)")
                    }
                    openLegacy[packet.menuId] = ActiveLegacyMenu(packet.menuId, false, titleStr, flattenOptions(packet.options))
                    lastTopKind = "legacy"
                    lastTopId = packet.menuId
                    lastMenuSeq = seq
                    frames.add(
                        CaptureFrame(
                            seq, tMs, "menu",
                            """"menuId":${packet.menuId},"followup":false,"title":${jsonEscape(titleStr)},"message":${jsonEscape(msgStr)},"options":${formatOptionsJson(packet.options)}"""
                        )
                    )
                }

                is FollowUpMenuCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    val titleStr = packet.title ?: ""
                    val msgStr = packet.message ?: ""
                    if (openV3.isNotEmpty()) {
                        warnings.add("v3_overlay_under_legacy: MenuV3(${openV3.values.joinToString { it.title }}) 未关闭即弹出 followUpMenu($titleStr)")
                    }
                    openLegacy[packet.menuId] = ActiveLegacyMenu(packet.menuId, true, titleStr, flattenOptions(packet.options))
                    lastTopKind = "legacy"
                    lastTopId = packet.menuId
                    lastMenuSeq = seq
                    frames.add(
                        CaptureFrame(
                            seq, tMs, "followUpMenu",
                            """"menuId":${packet.menuId},"followup":true,"title":${jsonEscape(titleStr)},"message":${jsonEscape(msgStr)},"options":${formatOptionsJson(packet.options)}"""
                        )
                    )
                }

                is HideFollowUpMenuCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    openLegacy.remove(packet.menuId)
                    frames.add(CaptureFrame(seq, tMs, "hideFollowUpMenu", """"menuId":${packet.menuId}"""))
                }

                is MenuBuilderCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    val titleStr = packet.title
                    val msui = packet.builder?.let { UiDslWriter.write(it) } ?: ""
                    if (openLegacy.isNotEmpty()) {
                        warnings.add("legacy_overlay_under_v3: 旧式菜单(${openLegacy.values.joinToString { it.title }}) 未关闭即弹出 MenuV3(${titleStr ?: ""})")
                    }
                    val oldDialog = openV3[packet.id]
                    val newDialog = ActiveV3Menu(
                        id = packet.id,
                        token = packet.token,
                        title = titleStr ?: "",
                        hideOnClick = packet.hideOnClick,
                        msui = msui,
                        buttons = extractV3Buttons(msui),
                    )
                    openV3[packet.id] = newDialog
                    lastTopKind = "v3"
                    lastTopId = packet.id
                    lastMenuSeq = seq
                    lastV3OpenMs = now
                    lastV3OpenId = packet.id
                    recordExpectedNetTextures(msui)
                    frames.add(
                        CaptureFrame(
                            seq, tMs, "menuBuilder",
                            """"id":${packet.id},"token":${packet.token},"title":${jsonEscape(titleStr)},"hideOnClick":${packet.hideOnClick},"hidePrevious":${packet.hidePrevious},"fillScreen":${packet.fillScreen},"msui":${jsonEscape(msui)}"""
                        )
                    )
                    // 模拟 Mindustry v160 客户端替换同 id 对话框时旧对话框 hidden 回调回传取消事件
                    if (packet.hidePrevious && oldDialog != null && oldDialog.token != packet.token) {
                        val staleToken = oldDialog.token
                        val dialogId = packet.id
                        launch(Dispatchers.game) {
                            val cancelRes = MenuResult()
                            cancelRes.token = staleToken
                            cancelRes.result = null
                            Menus.menuBuilderChoose(fakePlayer, dialogId, cancelRes)
                        }
                    }
                }

                is MenuBuilderUpdateCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    val msui = packet.builder?.let { UiDslWriter.write(it) } ?: ""
                    val updatedButtons = extractV3Buttons(msui)
                    val cur = openV3[packet.id]
                    if (cur != null && updatedButtons.isNotEmpty()) {
                        val merged = LinkedHashMap<String, V3ButtonRef>()
                        cur.buttons.forEach { merged[it.id] = it }
                        updatedButtons.forEach { merged[it.id] = it }
                        openV3[packet.id] = cur.copy(buttons = merged.values.toList())
                    }
                    lastMenuSeq = seq
                    recordExpectedNetTextures(msui)
                    frames.add(
                        CaptureFrame(
                            seq, tMs, "menuBuilderUpdate",
                            """"id":${packet.id},"tableId":${jsonEscape(packet.tableId)},"msui":${jsonEscape(msui)}"""
                        )
                    )
                }

                is HideMenuBuilderCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    openV3.remove(packet.menuId)
                    if (packet.menuId == lastV3OpenId && lastV3OpenMs > 0L && (now - lastV3OpenMs) < 500L) {
                        warnings.add("unexpected_hide_after_open: MenuV3(${packet.menuId}) 打开后 ${now - lastV3OpenMs}ms 即被服务端关闭（疑似翻页旧 token 误路由）")
                    }
                    frames.add(CaptureFrame(seq, tMs, "hideMenuBuilder", """"menuId":${packet.menuId}"""))
                }

                is TextInputCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    lastMenuSeq = seq
                    frames.add(
                        CaptureFrame(
                            seq, tMs, "textInput",
                            """"textInputId":${packet.textInputId},"title":${jsonEscape(packet.title ?: "")},"message":${jsonEscape(packet.message ?: "")},"textLength":${packet.textLength},"def":${jsonEscape(packet.def ?: "")},"numeric":${packet.numeric},"allowEmpty":false"""
                        )
                    )
                }

                is TextInputCallPacket2 -> {
                    val seq = seqGen.incrementAndGet()
                    lastMenuSeq = seq
                    frames.add(
                        CaptureFrame(
                            seq, tMs, "textInput",
                            """"textInputId":${packet.textInputId},"title":${jsonEscape(packet.title ?: "")},"message":${jsonEscape(packet.message ?: "")},"textLength":${packet.textLength},"def":${jsonEscape(packet.def ?: "")},"numeric":${packet.numeric},"allowEmpty":${packet.allowEmpty}"""
                        )
                    )
                }

                is InfoMessageCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    lastMenuSeq = seq
                    frames.add(CaptureFrame(seq, tMs, "infoMessage", """"message":${jsonEscape(packet.message ?: "")}"""))
                }

                is SetHudTextCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    frames.add(CaptureFrame(seq, tMs, "hudText", """"message":${jsonEscape(packet.message ?: "")}"""))
                }

                is SetHudTextReliableCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    frames.add(CaptureFrame(seq, tMs, "hudText", """"message":${jsonEscape(packet.message ?: "")}"""))
                }

                is SendMessageCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    frames.add(CaptureFrame(seq, tMs, "chatMessage", """"message":${jsonEscape(packet.message ?: "")}"""))
                }

                is SendMessageCallPacket2 -> {
                    val seq = seqGen.incrementAndGet()
                    frames.add(CaptureFrame(seq, tMs, "chatMessage", """"message":${jsonEscape(packet.message ?: "")}"""))
                }
            }
        }

        fakePlayer = Player.create().apply {
            con = captureCon
            name = when (role) {
                "guest" -> "PreviewGuest"
                "level1" -> "PreviewUser"
                else -> "PreviewAdmin"
            }
            admin = (role == "admin4")
            team(Team.sharded)
        }
        captureCon.player = fakePlayer

        if (role == "admin4") {
            previewAdminPlayers.add(fakePlayer)
        }

        fakePlayer.add()
        if (role == "level1" || role == "admin4") {
            PlayerData[fakePlayer].addId("account:0", asPrimary = true)
        } else {
            PlayerData[fakePlayer]
        }

        val cmdJob = launch(Dispatchers.game) {
            try {
                RootCommands.handleInput(fullCmd, fakePlayer, "/")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                warnings.add("command_exception: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        try {

            suspend fun settleTexturesIfNeeded() {
                if (!pendingNetTextureWait.getAndSet(false)) return
                val start = System.currentTimeMillis()
                val maxSettleMs = 6000L
                val idleAfterProgressMs = 1500L
                while (System.currentTimeMillis() - start < maxSettleMs) {
                    if (expectedNetTextures.isNotEmpty() && capturedTextures.keys.containsAll(expectedNetTextures)) {
                        return
                    }
                    val lastTex = lastTextureAtMs.get()
                    val now = System.currentTimeMillis()
                    if (lastTex > 0L && capturedTextures.size >= expectedNetTextures.size && now - lastTex >= idleAfterProgressMs) {
                        return
                    }
                    delay(100L)
                }
            }

            suspend fun waitForNextMenu(prevSeq: Int, maxWait: Long) {
                val deadline = System.currentTimeMillis() + maxWait
                while (System.currentTimeMillis() < deadline) {
                    if (lastMenuSeq > prevSeq) {
                        delay(260L)
                        settleTexturesIfNeeded()
                        return
                    }
                    delay(40L)
                }
                delay(120L)
                settleTexturesIfNeeded()
            }

            waitForNextMenu(0, waitMs)

            for ((stepIdx, step) in clickSteps.withIndex()) {
                val beforeSeq = lastMenuSeq
                val topIsV3 = when {
                    lastTopKind == "v3" && lastTopId != null && openV3.containsKey(lastTopId) -> true
                    lastTopKind == "legacy" && lastTopId != null && openLegacy.containsKey(lastTopId) -> false
                    openV3.isNotEmpty() -> true
                    openLegacy.isNotEmpty() -> false
                    else -> null
                }

                if (topIsV3 == null) {
                    warnings.add("click_step_${stepIdx}_no_active_menu: step='$step' 时无打开菜单")
                    break
                }

                if (topIsV3) {
                    val active = (lastTopId?.let { openV3[it] } ?: openV3.values.last())
                    val (found, resId) = resolveV3Choice(step, active.buttons)
                    if (!found) {
                        warnings.add("click_step_${stepIdx}_not_found: V3(${active.title}) 中未找到目标 '$step'")
                        break
                    }
                    val seq = seqGen.incrementAndGet()
                    frames.add(
                        CaptureFrame(
                            seq, System.currentTimeMillis() - startedAt, "click",
                            """"targetKind":"v3","step":${jsonEscape(step)},"menuId":${active.id},"resultId":${jsonEscape(resId)}"""
                        )
                    )
                    if (active.hideOnClick || resId == null) {
                        openV3.remove(active.id)
                    }
                    lastV3OpenMs = -1L
                    val res = MenuResult()
                    res.token = active.token
                    res.result = resId
                    Menus.menuBuilderChoose(fakePlayer, active.id, res)
                } else {
                    val active = (lastTopId?.let { openLegacy[it] } ?: openLegacy.values.last())
                    val optIdx = resolveLegacyChoice(step, active.options)
                    if (optIdx == null) {
                        warnings.add("click_step_${stepIdx}_not_found: Legacy(${active.title}) 中未找到目标 '$step'")
                        break
                    }
                    val seq = seqGen.incrementAndGet()
                    val label = if (optIdx >= 0) active.options.getOrNull(optIdx) else null
                    frames.add(
                        CaptureFrame(
                            seq, System.currentTimeMillis() - startedAt, "click",
                            """"targetKind":"legacy","step":${jsonEscape(step)},"menuId":${active.menuId},"optionIndex":$optIdx,"optionLabel":${jsonEscape(label)}"""
                        )
                    )
                    if (!active.followup || optIdx == -1) {
                        openLegacy.remove(active.menuId)
                    }
                    Menus.menuChoose(fakePlayer, active.menuId, optIdx)
                }

                waitForNextMenu(beforeSeq, waitMs)
            }
        } finally {
            // 停止录包后再清理残留菜单与挂起协程，避免清理期发出的 Hide 包被误判为运行期异常关闭
            capturing.set(false)
            runCatching { MenuV4.closeAll(fakePlayer) }
            runCatching { MenuV4Textures.onPlayerLeave(fakePlayer) }
            openLegacy.keys.toList().forEach { mid ->
                runCatching { Menus.menuChoose(fakePlayer, mid, -1) }
            }
            delay(50L)
            cmdJob.cancel()
            previewAdminPlayers.remove(fakePlayer)
            runCatching { MenuNav.clear(fakePlayer) }
            runCatching { PlayerData.onLeave(fakePlayer) }
            runCatching { fakePlayer.remove() }
        }

        val outFile = File(outPath).absoluteFile
        val savedTextures = LinkedHashMap<String, Pair<String, Int>>()
        if (capturedTextures.isNotEmpty()) {
            val texDir = File(outFile.parentFile, "textures")
            withContext(Dispatchers.IO) {
                texDir.mkdirs()
                var idx = 0
                capturedTextures.entries.sortedBy { it.key }.forEach { (regionKey, bytes) ->
                    val safe = regionKey.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { "tex_${idx++}" }
                    val fileName = "$safe.png"
                    File(texDir, fileName).writeBytes(bytes)
                    savedTextures[regionKey] = "textures/$fileName" to bytes.size
                }
            }
        }

        val snapshotJson = buildString {
            append("{\n")
            append("  \"schema\": \"mdtdo.menu-snapshot.v1\",\n")
            append("  \"capturedAt\": ").append(jsonEscape(Instant.now().toString())).append(",\n")
            append("  \"command\": ").append(jsonEscape(fullCmd)).append(",\n")
            append("  \"role\": ").append(jsonEscape(role)).append(",\n")
            append("  \"mobile\": ").append(isMobile).append(",\n")
            append("  \"clicks\": [").append(clickSteps.joinToString(",") { jsonEscape(it) }).append("],\n")
            append("  \"warnings\": [").append(warnings.joinToString(",") { jsonEscape(it) }).append("],\n")
            append("  \"textures\": {")
            savedTextures.entries.forEachIndexed { idx, (regionKey, meta) ->
                if (idx > 0) append(',')
                append("\n    ").append(jsonEscape(regionKey))
                    .append(": {\"file\":").append(jsonEscape(meta.first))
                    .append(",\"bytes\":").append(meta.second).append('}')
            }
            if (savedTextures.isNotEmpty()) append("\n  ")
            append("},\n")
            append("  \"frames\": [\n")
            frames.forEachIndexed { idx, f ->
                append("    {\"seq\":").append(f.seq)
                append(",\"tMs\":").append(f.tMs)
                append(",\"kind\":").append(jsonEscape(f.kind))
                if (f.jsonFields.isNotEmpty()) {
                    append(',').append(f.jsonFields)
                }
                append('}')
                if (idx + 1 < frames.size) append(',')
                append('\n')
            }
            append("  ]\n")
            append("}\n")
        }

        withContext(Dispatchers.IO) {
            outFile.parentFile?.mkdirs()
            outFile.writeText(snapshotJson, StandardCharsets.UTF_8)
        }

        val menuFrameCount = frames.count { it.kind in setOf("menu", "followUpMenu", "menuBuilder", "menuBuilderUpdate", "textInput", "infoMessage") }
        reply("MENUPREVIEW_OK frames=${frames.size} menus=$menuFrameCount textures=${savedTextures.size} warnings=${warnings.size} out=${outFile.path}".with())
    }
}

PermissionApi.registerDefault("wayzer.admin.menuPreview", group = "@admin")
