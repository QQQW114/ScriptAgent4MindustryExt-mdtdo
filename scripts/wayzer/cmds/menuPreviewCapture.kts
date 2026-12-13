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
import mindustry.gen.AnnounceCallPacket
import mindustry.gen.FollowUpMenuCallPacket
import mindustry.gen.HideFollowUpMenuCallPacket
import mindustry.gen.HideMenuBuilderCallPacket
import mindustry.gen.InfoMessageCallPacket
import mindustry.gen.InfoToastCallPacket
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
import mindustry.gen.WarningToastCallPacket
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
private val iconPuaStripRegex = Regex("[\\uE000-\\uF8FF]")
private val multiWhitespaceRegex = Regex("\\s+")

private fun stripColorTags(raw: String): String {
    val escaped = raw.replace("[[", "\u0001")
    val noColor = colorTagStripRegex.replace(escaped, "").replace("\u0001", "[")
    return multiWhitespaceRegex.replace(noColor, " ").trim()
}

private fun normalizeMatchText(raw: String): String {
    val noColor = stripColorTags(raw)
    val noIcons = iconPuaStripRegex.replace(noColor, " ")
    return multiWhitespaceRegex.replace(noIcons, " ").trim()
}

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
    val elementId: String?,
    val label: String,
    val disabled: Boolean = false,
)

private data class V3DisabledButtonRef(
    val elementId: String?,
    val label: String,
)

private data class V3ExtractedButtons(
    val clickable: List<V3ButtonRef>,
    val disabled: List<V3DisabledButtonRef>,
)

private data class MsuiAstNode(
    val type: String,
    val props: MutableMap<String, String> = LinkedHashMap(),
    val children: MutableList<MsuiAstNode> = mutableListOf(),
)

private val MSUI_NODE_TYPES = setOf(
    "table", "pane", "stack", "label", "image", "button", "imageButton",
    "field", "check", "slider", "space", "defaults", "buttonTable",
)

private fun parseQuotedString(src: String, startQuote: Int): Pair<String, Int> {
    val sb = StringBuilder()
    var i = startQuote + 1
    while (i < src.length && src[i] != '"') {
        val c = src[i]
        if (c == '\\' && i + 1 < src.length) {
            val next = src[i + 1]
            sb.append(
                when (next) {
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    else -> next
                }
            )
            i += 2
            continue
        }
        sb.append(c)
        i++
    }
    val nextIdx = if (i < src.length && src[i] == '"') i + 1 else i
    return sb.toString() to nextIdx
}

private fun parseMsuiAst(msui: String): MsuiAstNode {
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

    fun parseInto(parent: MsuiAstNode) {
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
            val isNode = ident in MSUI_NODE_TYPES
            skipWs()
            if (i < n && msui[i] == ':') {
                i++
                val v = readVal()
                if (isNode) {
                    val child = MsuiAstNode(ident)
                    val shorthandKey = if (ident == "image") "region" else "text"
                    child.props[shorthandKey] = v
                    skipWs()
                    if (i < n && msui[i] == '{') {
                        i++
                        parseInto(child)
                    }
                    parent.children.add(child)
                } else {
                    parent.props[ident] = v
                }
            } else if (i < n && msui[i] == '{') {
                i++
                val child = MsuiAstNode(ident)
                parseInto(child)
                parent.children.add(child)
            } else if (isNode) {
                parent.children.add(MsuiAstNode(ident))
            }
        }
    }

    val root = MsuiAstNode("root")
    parseInto(root)
    return root
}

private fun collectNestedLabels(node: MsuiAstNode, out: MutableList<String>) {
    if (node.type == "label") {
        val t = node.props["text"]?.trim().orEmpty()
        if (t.isNotEmpty()) out.add(t)
        return
    }
    if (node.type == "button" || node.type == "imageButton") {
        val t = node.props["text"]?.trim().orEmpty()
        if (t.isNotEmpty()) out.add(t)
        return
    }
    for (child in node.children) {
        if (child.type == "buttonTable" && child.props.containsKey("clicked")) continue
        collectNestedLabels(child, out)
    }
}

private fun extractV3Buttons(msui: String): V3ExtractedButtons {
    val root = parseMsuiAst(msui)
    val clickableMap = LinkedHashMap<String, V3ButtonRef>()
    val disabledList = mutableListOf<V3DisabledButtonRef>()
    val seenDisabled = LinkedHashSet<String>()

    fun walk(node: MsuiAstNode) {
        val isBtn = node.type == "button" || node.type == "imageButton" || node.type == "buttonTable"
        if (isBtn) {
            val clickedId = node.props["clicked"]?.takeIf { it.isNotBlank() }
            val elemId = node.props["id"]?.takeIf { it.isNotBlank() }
            val isDisabled = node.props["disabled"]?.equals("true", ignoreCase = true) == true
            val labelParts = mutableListOf<String>()
            node.props["text"]?.trim()?.takeIf { it.isNotEmpty() }?.let { labelParts.add(it) }
            if (node.type == "buttonTable") {
                for (child in node.children) {
                    collectNestedLabels(child, labelParts)
                }
            }
            val joinedLabel = if (labelParts.isNotEmpty()) {
                labelParts.joinToString(" ")
            } else {
                node.props["icon"]?.takeIf { it.isNotBlank() }?.let { "[$it]" } ?: ""
            }
            if (clickedId != null && !isDisabled) {
                val existing = clickableMap[clickedId]
                if (existing == null) {
                    clickableMap[clickedId] = V3ButtonRef(clickedId, elemId, joinedLabel, false)
                } else if (existing.label.isBlank() && joinedLabel.isNotBlank()) {
                    clickableMap[clickedId] = existing.copy(
                        elementId = existing.elementId ?: elemId,
                        label = joinedLabel,
                    )
                }
            } else if (isDisabled || (node.type == "buttonTable" && clickedId == null && (joinedLabel.isNotBlank() || elemId != null))) {
                val dedupKey = "${elemId.orEmpty()}|${normalizeMatchText(joinedLabel)}"
                if (seenDisabled.add(dedupKey)) {
                    disabledList.add(V3DisabledButtonRef(elemId, joinedLabel))
                }
            }
        }
        for (child in node.children) {
            walk(child)
        }
    }

    walk(root)
    return V3ExtractedButtons(clickableMap.values.toList(), disabledList)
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
    val disabledButtons: List<V3DisabledButtonRef>,
)

private data class ClickStepOutcome(
    val stepIndex: Int,
    val step: String,
    val status: String,
    val reason: String,
    val targetKind: String?,
    val menuTitle: String?,
    val matchedId: String?,
    val matchedLabel: String?,
    val packetsAfterClick: Int,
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

private data class LegacyChoiceResolution(
    val found: Boolean,
    val optionIndex: Int? = null,
    val reason: String = "ok",
)

private fun resolveLegacyChoice(step: String, options: List<String>): LegacyChoiceResolution {
    val trimmed = step.trim()
    val lower = trimmed.lowercase()
    if (lower == "cancel" || lower == "back" || lower == "close" || trimmed == "-1") {
        return LegacyChoiceResolution(true, -1, "ok")
    }
    trimmed.toIntOrNull()?.let { idx ->
        return if (idx in options.indices) {
            LegacyChoiceResolution(true, idx, "ok")
        } else {
            LegacyChoiceResolution(false, null, "out_of_range")
        }
    }
    if (lower == "next") {
        val idx = options.indexOfFirst {
            val t = normalizeMatchText(it)
            t == "->" || t.contains("下一页")
        }
        return if (idx >= 0) LegacyChoiceResolution(true, idx, "ok") else LegacyChoiceResolution(false, null, "not_found")
    }
    if (lower == "prev") {
        val idx = options.indexOfFirst {
            val t = normalizeMatchText(it)
            t == "<-" || t.contains("上一页")
        }
        return if (idx >= 0) LegacyChoiceResolution(true, idx, "ok") else LegacyChoiceResolution(false, null, "not_found")
    }
    val needle = normalizeMatchText(if (lower.startsWith("text:")) trimmed.substring(5) else trimmed)
    if (needle.isEmpty()) return LegacyChoiceResolution(false, null, "empty_target")
    val idx = options.indexOfFirst {
        normalizeMatchText(it).contains(needle, ignoreCase = true) ||
            stripColorTags(it).contains(needle, ignoreCase = true)
    }
    return if (idx >= 0) LegacyChoiceResolution(true, idx, "ok") else LegacyChoiceResolution(false, null, "not_found")
}

private data class V3ChoiceResolution(
    val found: Boolean,
    val resultId: String? = null,
    val matchedLabel: String? = null,
    val reason: String = "ok",
)

private fun resolveV3Choice(
    step: String,
    buttons: List<V3ButtonRef>,
    disabledButtons: List<V3DisabledButtonRef>,
): V3ChoiceResolution {
    val trimmed = step.trim()
    val lower = trimmed.lowercase()
    if (lower == "cancel" || lower == "back" || lower == "native-back") {
        return V3ChoiceResolution(true, null, "native-back", "ok")
    }
    if (lower.startsWith("id:")) {
        val targetId = trimmed.substring(3).trim()
        val hit = buttons.firstOrNull { it.id == targetId || it.elementId == targetId }
        if (hit != null) return V3ChoiceResolution(true, hit.id, hit.label, "ok")
        val disabledHit = disabledButtons.firstOrNull { it.elementId == targetId }
        if (disabledHit != null) return V3ChoiceResolution(false, null, disabledHit.label, "disabled")
        return V3ChoiceResolution(false, null, null, "not_found")
    }
    trimmed.toIntOrNull()?.let { idx ->
        return if (idx in buttons.indices) {
            V3ChoiceResolution(true, buttons[idx].id, buttons[idx].label, "ok")
        } else {
            V3ChoiceResolution(false, null, null, "out_of_range")
        }
    }
    if (lower == "next") {
        val hit = buttons.firstOrNull {
            val t = normalizeMatchText(it.label)
            t == "->" || t.contains("下一页") || it.id.contains("next", ignoreCase = true)
        }
        if (hit != null) return V3ChoiceResolution(true, hit.id, hit.label, "ok")
        val disabledHit = disabledButtons.firstOrNull {
            val t = normalizeMatchText(it.label)
            t == "->" || t.contains("下一页") || (it.elementId?.contains("next", ignoreCase = true) == true)
        }
        if (disabledHit != null) return V3ChoiceResolution(false, null, disabledHit.label, "disabled")
        return V3ChoiceResolution(false, null, null, "not_found")
    }
    if (lower == "prev") {
        val hit = buttons.firstOrNull {
            val t = normalizeMatchText(it.label)
            t == "<-" || t.contains("上一页") || it.id.contains("prev", ignoreCase = true)
        }
        if (hit != null) return V3ChoiceResolution(true, hit.id, hit.label, "ok")
        val disabledHit = disabledButtons.firstOrNull {
            val t = normalizeMatchText(it.label)
            t == "<-" || t.contains("上一页") || (it.elementId?.contains("prev", ignoreCase = true) == true)
        }
        if (disabledHit != null) return V3ChoiceResolution(false, null, disabledHit.label, "disabled")
        return V3ChoiceResolution(false, null, null, "not_found")
    }
    val needle = normalizeMatchText(if (lower.startsWith("text:")) trimmed.substring(5) else trimmed)
    if (needle.isEmpty()) return V3ChoiceResolution(false, null, null, "empty_target")
    val hit = buttons.firstOrNull {
        normalizeMatchText(it.label).contains(needle, ignoreCase = true) ||
            stripColorTags(it.label).contains(needle, ignoreCase = true)
    }
    if (hit != null) return V3ChoiceResolution(true, hit.id, hit.label, "ok")
    val disabledHit = disabledButtons.firstOrNull {
        normalizeMatchText(it.label).contains(needle, ignoreCase = true) ||
            stripColorTags(it.label).contains(needle, ignoreCase = true)
    }
    if (disabledHit != null) return V3ChoiceResolution(false, null, disabledHit.label, "disabled")
    return V3ChoiceResolution(false, null, null, "not_found")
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
                    val extracted = extractV3Buttons(msui)
                    val newDialog = ActiveV3Menu(
                        id = packet.id,
                        token = packet.token,
                        title = titleStr ?: "",
                        hideOnClick = packet.hideOnClick,
                        msui = msui,
                        buttons = extracted.clickable,
                        disabledButtons = extracted.disabled,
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
                    val extracted = extractV3Buttons(msui)
                    val cur = openV3[packet.id]
                    if (cur != null && (extracted.clickable.isNotEmpty() || extracted.disabled.isNotEmpty())) {
                        val merged = LinkedHashMap<String, V3ButtonRef>()
                        cur.buttons.forEach { merged[it.id] = it }
                        extracted.clickable.forEach { merged[it.id] = it }
                        val mergedDisabled = LinkedHashMap<String, V3DisabledButtonRef>()
                        cur.disabledButtons.forEach { mergedDisabled["${it.elementId.orEmpty()}|${normalizeMatchText(it.label)}"] = it }
                        extracted.disabled.forEach { mergedDisabled["${it.elementId.orEmpty()}|${normalizeMatchText(it.label)}"] = it }
                        openV3[packet.id] = cur.copy(
                            buttons = merged.values.toList(),
                            disabledButtons = mergedDisabled.values.toList(),
                        )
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

                is InfoToastCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    frames.add(CaptureFrame(seq, tMs, "infoToast", """"message":${jsonEscape(packet.message ?: "")},"duration":${packet.duration}"""))
                }

                is WarningToastCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    frames.add(CaptureFrame(seq, tMs, "warningToast", """"unicode":${packet.unicode},"message":${jsonEscape(packet.text ?: "")}"""))
                }

                is AnnounceCallPacket -> {
                    val seq = seqGen.incrementAndGet()
                    frames.add(CaptureFrame(seq, tMs, "announce", """"message":${jsonEscape(packet.message ?: "")}"""))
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

        val clickOutcomes = mutableListOf<ClickStepOutcome>()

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
                    clickOutcomes.add(ClickStepOutcome(stepIdx, step, "failed", "no_active_menu", null, null, null, null, 0))
                    break
                }

                if (topIsV3) {
                    val active = (lastTopId?.let { openV3[it] } ?: openV3.values.last())
                    val resolved = resolveV3Choice(step, active.buttons, active.disabledButtons)
                    if (!resolved.found) {
                        val availSample = active.buttons.take(8).joinToString(", ") { b ->
                            val lbl = normalizeMatchText(b.label).ifBlank { "(无文字)" }
                            if (b.elementId != null && b.elementId != b.id) "${b.id}/${b.elementId}:$lbl" else "${b.id}:$lbl"
                        }
                        val detail = when (resolved.reason) {
                            "disabled" -> "click_step_${stepIdx}_disabled: V3(${active.title}) 中目标 '$step' 命中禁用按钮(${normalizeMatchText(resolved.matchedLabel.orEmpty())})，不可点击"
                            "out_of_range" -> "click_step_${stepIdx}_out_of_range: V3(${active.title}) 下标 '$step' 越界（共 ${active.buttons.size} 个可点按钮）"
                            else -> "click_step_${stepIdx}_not_found: V3(${active.title}) 中未找到目标 '$step'（可点示例: ${availSample.ifBlank { "无" }}）"
                        }
                        warnings.add(detail)
                        clickOutcomes.add(
                            ClickStepOutcome(stepIdx, step, "failed", resolved.reason, "v3", active.title, null, resolved.matchedLabel, 0)
                        )
                        break
                    }
                    val resId = resolved.resultId
                    val seq = seqGen.incrementAndGet()
                    frames.add(
                        CaptureFrame(
                            seq, System.currentTimeMillis() - startedAt, "click",
                            """"targetKind":"v3","step":${jsonEscape(step)},"menuId":${active.id},"resultId":${jsonEscape(resId)},"matchedLabel":${jsonEscape(resolved.matchedLabel)}"""
                        )
                    )
                    val afterClickSeq = seqGen.get()
                    if (active.hideOnClick || resId == null) {
                        openV3.remove(active.id)
                    }
                    lastV3OpenMs = -1L
                    val res = MenuResult()
                    res.token = active.token
                    res.result = resId
                    Menus.menuBuilderChoose(fakePlayer, active.id, res)
                    waitForNextMenu(beforeSeq, waitMs)
                    val packetsAfter = seqGen.get() - afterClickSeq
                    if (resId != null && packetsAfter <= 0) {
                        warnings.add("click_step_${stepIdx}_no_effect: V3(${active.title}) 点击 '$step' (id=$resId) 后 ${waitMs}ms 内未收到任何界面更新或提示回包")
                        clickOutcomes.add(
                            ClickStepOutcome(stepIdx, step, "failed", "no_effect", "v3", active.title, resId, resolved.matchedLabel, 0)
                        )
                        break
                    }
                    clickOutcomes.add(
                        ClickStepOutcome(stepIdx, step, "ok", "ok", "v3", active.title, resId, resolved.matchedLabel, packetsAfter)
                    )
                } else {
                    val active = (lastTopId?.let { openLegacy[it] } ?: openLegacy.values.last())
                    val resolved = resolveLegacyChoice(step, active.options)
                    val optIdx = resolved.optionIndex
                    if (!resolved.found || optIdx == null) {
                        val availSample = active.options.take(8).mapIndexed { i, s -> "$i:${normalizeMatchText(s)}" }.joinToString(", ")
                        val detail = when (resolved.reason) {
                            "out_of_range" -> "click_step_${stepIdx}_out_of_range: Legacy(${active.title}) 下标 '$step' 越界（共 ${active.options.size} 个选项）"
                            else -> "click_step_${stepIdx}_not_found: Legacy(${active.title}) 中未找到目标 '$step'（选项示例: ${availSample.ifBlank { "无" }}）"
                        }
                        warnings.add(detail)
                        clickOutcomes.add(
                            ClickStepOutcome(stepIdx, step, "failed", resolved.reason, "legacy", active.title, null, null, 0)
                        )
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
                    val afterClickSeq = seqGen.get()
                    if (!active.followup || optIdx == -1) {
                        openLegacy.remove(active.menuId)
                    }
                    Menus.menuChoose(fakePlayer, active.menuId, optIdx)
                    waitForNextMenu(beforeSeq, waitMs)
                    val packetsAfter = seqGen.get() - afterClickSeq
                    if (optIdx != -1 && packetsAfter <= 0) {
                        warnings.add("click_step_${stepIdx}_no_effect: Legacy(${active.title}) 点击 '$step' (index=$optIdx) 后 ${waitMs}ms 内未收到任何界面更新或提示回包")
                        clickOutcomes.add(
                            ClickStepOutcome(stepIdx, step, "failed", "no_effect", "legacy", active.title, optIdx.toString(), label, 0)
                        )
                        break
                    }
                    clickOutcomes.add(
                        ClickStepOutcome(stepIdx, step, "ok", "ok", "legacy", active.title, optIdx.toString(), label, packetsAfter)
                    )
                }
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

        val previewUid = if (role == "level1" || role == "admin4") "account:0" else uuidStr
        val previewPlayerDataAuthed = (role == "level1" || role == "admin4")
        val previewIdentityNote =
            "虚拟预览身份（guest=随机UUID，level1/admin4=account:0）无真实数据库账号记录，不满足 isMdcAccountUid(account:<id>0)；仅用于验证菜单渲染、布局、入口跳转与权限视图，绝不可替代正式账号签到领奖或写库业务验证。"

        val snapshotJson = buildString {
            append("{\n")
            append("  \"schema\": \"mdtdo.menu-snapshot.v1\",\n")
            append("  \"capturedAt\": ").append(jsonEscape(Instant.now().toString())).append(",\n")
            append("  \"command\": ").append(jsonEscape(fullCmd)).append(",\n")
            append("  \"role\": ").append(jsonEscape(role)).append(",\n")
            append("  \"mobile\": ").append(isMobile).append(",\n")
            append("  \"previewIdentity\": {\n")
            append("    \"role\": ").append(jsonEscape(role)).append(",\n")
            append("    \"synthetic\": true,\n")
            append("    \"uid\": ").append(jsonEscape(previewUid)).append(",\n")
            append("    \"admin\": ").append(role == "admin4").append(",\n")
            append("    \"playerDataAuthed\": ").append(previewPlayerDataAuthed).append(",\n")
            append("    \"mdcAccountEligible\": false,\n")
            append("    \"scope\": \"ui_layout_and_navigation_only\",\n")
            append("    \"note\": ").append(jsonEscape(previewIdentityNote)).append("\n")
            append("  },\n")
            append("  \"clicks\": [").append(clickSteps.joinToString(",") { jsonEscape(it) }).append("],\n")
            append("  \"clickResults\": [")
            clickOutcomes.forEachIndexed { idx, co ->
                if (idx > 0) append(',')
                append("\n    {\"stepIndex\":").append(co.stepIndex)
                append(",\"step\":").append(jsonEscape(co.step))
                append(",\"status\":").append(jsonEscape(co.status))
                append(",\"reason\":").append(jsonEscape(co.reason))
                append(",\"targetKind\":").append(jsonEscape(co.targetKind))
                append(",\"menuTitle\":").append(jsonEscape(co.menuTitle))
                append(",\"matchedId\":").append(jsonEscape(co.matchedId))
                append(",\"matchedLabel\":").append(jsonEscape(co.matchedLabel))
                append(",\"packetsAfterClick\":").append(co.packetsAfterClick)
                append('}')
            }
            if (clickOutcomes.isNotEmpty()) append("\n  ")
            append("],\n")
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
        val failedClickCount = clickOutcomes.count { it.status == "failed" }
        reply("MENUPREVIEW_OK frames=${frames.size} menus=$menuFrameCount clickFailed=$failedClickCount textures=${savedTextures.size} warnings=${warnings.size} out=${outFile.path}".with())
    }
}

PermissionApi.registerDefault("wayzer.admin.menuPreview", group = "@admin")
