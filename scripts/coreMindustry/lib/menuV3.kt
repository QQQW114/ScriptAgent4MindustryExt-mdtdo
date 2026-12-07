@file:Suppress("DSL_MARKER_APPLIED_TO_WRONG_TARGET")

package coreMindustry

import arc.util.Scaling
import cf.wayzer.scriptAgent.thisContextScript
import cf.wayzer.scriptAgent.util.DSLBuilder
import coreLibrary.lib.CommandInfo
import coreLibrary.lib.util.calPage
import coreMindustry.lib.game
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mindustry.gen.Call
import mindustry.gen.Player
import mindustry.ui.Menus
import mindustry.ui.builder.MenuResult
import mindustry.ui.builder.UiBuilder
import mindustry.ui.builder.UiBuilder.NodeBuilder
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import mindustry.ui.builder.MenuBuilder as MTMenuBuilder

/** 布局项：一个节点，或一个换行标记 */
private sealed interface MenuItem {
    object Row : MenuItem

    /** 单元格,[columns] 为加入时的列数，[autoSize] 表示参与等宽分配 */
    class Cell(val node: NodeBuilder<*>, val columns: Int, val autoSize: Boolean = false) : MenuItem
}

@Suppress("unused", "MemberVisibilityCanBePrivate")
@MenuV3.MenuBuilderDsl
open class MenuV3(
    val player: Player,
    private val block: suspend MenuV3.() -> Unit = { }
) {
    @DslMarker
    annotation class MenuBuilderDsl

    class RefreshReturn : Throwable("This method should only call in callback", null, false, false) {
        private fun readResolve(): Any = RefreshReturn()
    }

    open class FlagOptionBuilder {
        var name: String? = null
        var action: suspend () -> Unit = { }

        @MenuBuilderDsl
        @Throws(CommandInfo.Return::class)
        open fun option(name: String, action: suspend () -> Unit = { }) {
            this.name = name
            this.action = action
            CommandInfo.Return()
        }

        @MenuBuilderDsl
        fun refreshOption(name: String): Nothing {
            option(name)
            throw RefreshReturn()
        }

        object Dummy : FlagOptionBuilder() {
            override fun option(name: String, action: suspend () -> Unit) = Unit
        }
    }

    private var items = mutableListOf<MenuItem>()
    private val callbacks = mutableMapOf<String, suspend (MenuResult) -> Unit>()
    private var optionSeq = 0
    private var colCount = 0
    private var radioGroup: String? = null

    @MenuBuilderDsl
    var title = ""
    @MenuBuilderDsl
    var msg = ""
    /** 游客一键锁定时是否允许未登录玩家打开此菜单（仅限账号登录入口）。 */
    @MenuBuilderDsl
    var allowDuringGuestLock = false
    @MenuBuilderDsl
    var columnPreRow = 1

    /**
     * 把整页内容包进一层滚动区。
     * 注意：**只在 `fillScreen=true` 时有意义**——`fillScreen=false` 时对话框按内容 `pack()`，
     * `growY` 没有可分配空间，滚动区高度会退化成内容高度（读起来像"没限制"）。
     * 当前三个接入页面都是 `wrapInPane=false` + 自己用 `pane(id, height)` 控制阅读区。
     */
    @MenuBuilderDsl
    var wrapInPane: Boolean = true

    /**
     * 是否让对话框铺满整个屏幕（v160 `MenuBuilder.fillScreen`）。
     *
     * `false`（默认）：`Dialog.show()` 会 `pack()` 到内容尺寸并由 `centerWindow()` 居中，
     * 得到的是一块**尺寸跟着内容走、居中、不随窗口大小变化**的面板，内容不会贴到窗口边上。
     * `true`：`setFillParent(true)`，对话框=整个窗口，内容仍按 [rootWidth] 限宽居中，
     * 但对话框背景会铺满窗口。
     *
     * 无论哪种取值，都要保证"标题 + 正文 + 按钮"的总高度不超过常见窗口高度
     * （`pane()` 的高度不会自动收缩），否则底部按钮会被挤出屏幕。参考预算见 docs/custom-menu.md。
     */
    @MenuBuilderDsl
    var fillScreen: Boolean = false

    /** 内容宽度 */
    @MenuBuilderDsl
    var rootWidth: Float = 520f

    /** 单元格内边距 */
    @MenuBuilderDsl
    var cellPad: Float = 4f

    /** 按钮高度 */
    @MenuBuilderDsl
    var optionHeight: Float = 50f

    /**
     * 界面缩放：所有尺寸（[rootWidth] / [optionHeight] / [cellPad] / `pane` 高度 / `image` 尺寸）都乘上它。
     *
     * 为什么需要它：菜单尺寸是**服务端下发的原始像素**，`UiTreeBuilder.applyCellProp` 直接
     * `cell.width/pad(...)`，**不像原版 UI 那样经过客户端的 `Scl.scl()`**。
     * 于是同一份 `rootWidth` 在不同 UI 缩放的设备上比例完全不同：安卓手机 scl 常见 0.45~1.2、
     * 桌面约 1.0~1.6；窄屏上 860px 甚至可能超过物理宽度（手机竖屏只剩 720px 的情况）。
     * 默认值来自 [defaultScale]：移动端（`player.con.mobile`，X37 的 `NetConnection.mobile`）用
     * [MOBILE_SCALE]，其余 1.0；页面 DSL 里可显式覆盖（`uiScale = 0.9f`）。
     */
    @MenuBuilderDsl
    var uiScale: Float = defaultScale(player).coerceIn(MIN_SCALE, MAX_SCALE)

    /** 本页生效的内容宽度（已应用 [uiScale]） */
    private val effRootWidth: Float get() = rootWidth * uiScale

    /** 本页生效的单元格内边距（已应用 [uiScale]） */
    private val pad: Float get() = cellPad * uiScale

    /** 本页生效的按钮高度（已应用 [uiScale]） */
    private val btnHeight: Float get() = optionHeight * uiScale

    val sessionState = mutableMapOf<String, Any?>()
    var onCancel: suspend () -> Unit = { }
    private var closed = false

    @MenuBuilderDsl
    inline fun <reified T> stateKey(
        default: T,
        keyPrefix: String = ""
    ): DSLBuilder.NameGet<ReadWriteProperty<Any?, T>> =
        DSLBuilder.NameGet { name ->
            val key = keyPrefix + name
            object : ReadWriteProperty<Any?, T> {
                @Suppress("UNCHECKED_CAST")
                override fun getValue(thisRef: Any?, property: KProperty<*>): T =
                    (sessionState.getOrPut(key) { default }) as T

                override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
                    sessionState[key] = value
                }
            }
        }

    private fun addCell(node: NodeBuilder<*>, autoSize: Boolean = false) {
        items.add(MenuItem.Cell(node, columnPreRow, autoSize))
        colCount++
    }

    @MenuBuilderDsl
    fun newRow() {
        if (colCount > 0) {
            items.add(MenuItem.Row)
            colCount = 0
        }
    }

    private fun ensureSpace() {
        if (colCount >= columnPreRow) {
            items.add(MenuItem.Row)
            colCount = 0
        }
    }

    /** 把 [body] 内产生的布局项单独收集起来 交给容器使用 */
    private fun capture(body: () -> Unit): List<MenuItem> {
        val outerItems = items
        val outerCount = colCount
        val captured = mutableListOf<MenuItem>()
        items = captured
        colCount = 0
        try {
            body()
        } finally {
            items = outerItems
            colCount = outerCount
        }
        return captured
    }

    /**
     * 一行文本。[wrap] 为 true 时按容器宽度自动换行——**长文章必须开**，
     * 否则 Label 会按整行宽度撑开布局（阅读类页面务必用 `label(..., align = "left", wrap = true)`）。
     */
    @MenuBuilderDsl
    fun label(text: String, align: String = "center", wrap: Boolean = false) {
        newRow()
        val node = UiBuilder.label(text).growX().labelAlign(align).align(align).pad(pad)
        if (wrap) node.wrap()
        items.add(MenuItem.Cell(node, columnPreRow))
        items.add(MenuItem.Row)
        colCount = 0
    }

    @MenuBuilderDsl
    fun option(
        label: String,
        icon: String? = null,
        style: String? = null,
        growX: Boolean = true,
        body: suspend (MenuResult) -> Unit
    ) {
        ensureSpace()
        val id = "opt_${optionSeq++}"
        callbacks[id] = body
        val node = UiBuilder.button(label).clicked(id).height(btnHeight).pad(pad)
        if (icon != null) node.icon(icon)
        if (style != null) node.style(style)
        radioGroup?.let { node.group(it) }
        addCell(node, autoSize = growX)
    }

    @MenuBuilderDsl
    fun image(region: String, size: Float = 64f) {
        ensureSpace()
        addCell(UiBuilder.image(region).size(size * uiScale).pad(pad))
    }

    @MenuBuilderDsl
    fun image(
        region: String,
        width: Float,
        height: Float,
        placeholder: String? = null,
        scaling: Scaling = Scaling.fit,
    ) {
        ensureSpace()
        val node = UiBuilder.image(region)
            .width(width * uiScale)
            .height(height * uiScale)
            .scaling(scaling)
            .pad(pad)
        if (placeholder != null) node.placeholder(placeholder)
        addCell(node)
    }

    @MenuBuilderDsl
    fun rawNode(node: NodeBuilder<*>, autoSize: Boolean = false) {
        ensureSpace()
        addCell(node, autoSize = autoSize)
    }

    @MenuBuilderDsl
    fun accentBar(colorHex: String = "#ffd37f", height: Float = 3f) {
        newRow()
        addCell(
            UiBuilder.image("whiteui")
                .width(effRootWidth)
                .height(height * uiScale)
                .scaling(Scaling.stretch)
                .color(colorHex)
                .pad(pad)
        )
        newRow()
    }

    @MenuBuilderDsl
    fun check(id: String, text: String, checked: Boolean = false) {
        ensureSpace()
        addCell(UiBuilder.check(text).id(id).checked(checked).pad(pad))
    }

    /** 输入框独占一行 任意按钮点击时都能通过 [MenuResult] 读到它的内容 */
    @MenuBuilderDsl
    fun field(id: String, hint: String = "", maxLength: Int = 0) {
        newRow()
        val node = UiBuilder.field("").id(id).growX().pad(pad)
        if (hint.isNotEmpty()) node.hint(hint)
        if (maxLength > 0) node.maxLength(maxLength)
        addCell(node)
        newRow()
    }

    /** 占位空格：高度与一行按钮一致，用于"本页条目不足时补齐行数"，避免翻页时下面的按钮上下跳动。 */
    @MenuBuilderDsl
    fun space() {
        ensureSpace()
        addCell(UiBuilder.space().height(btnHeight).pad(pad), autoSize = true)
    }

    @MenuBuilderDsl
    fun column(num: Int, body: () -> Unit) {
        newRow()
        val bakColumn = columnPreRow
        columnPreRow = num
        body()
        columnPreRow = bakColumn
        newRow()
    }

    /** 单选按钮组：同组按钮互斥 位于同一行且等宽 */
    @MenuBuilderDsl
    fun group(name: String, body: () -> Unit) {
        newRow()
        val bakGroup = radioGroup
        val bakColumn = columnPreRow
        radioGroup = name
        columnPreRow = Int.MAX_VALUE
        body()
        radioGroup = bakGroup
        columnPreRow = bakColumn
        newRow()
    }

    @MenuBuilderDsl
    fun pane(id: String = "", height: Float = 200f, body: () -> Unit) {
        newRow()
        val content = capture(body)
        val node = UiBuilder.pane().height(height * uiScale).growX().pad(pad)
        if (id.isNotEmpty()) node.id(id)
        // 2026-09-13 修复：滚动区里的内容必须**显式限宽**。
        // ScrollPane 是按内容的"首选宽度"排布的，不设宽度时 `wrap` 的 Label 会按整行铺开，
        // 文字会横跨整屏且不换行（实测单行 2246px）。这里限到内容宽度，并给滚动条留 24px，
        // 避免文字被滚动条压住。
        node.add(buildTable(content, contentWidth()))
        addCell(node)
        newRow()
    }

    @MenuBuilderDsl
    fun panel(id: String = "", background: String = "pane-solid", margin: Float = 8f, body: () -> Unit) {
        newRow()
        val content = capture(body)
        val innerWidth = (effRootWidth - margin * 2f * uiScale - pad * 2f).coerceAtLeast(120f)
        val box = UiBuilder.table()
            .background(background)
            .margin(margin * uiScale)
            .width(effRootWidth)
            .align("center")
            .pad(pad)
        if (id.isNotEmpty()) box.id(id)
        box.add(buildTable(content, innerWidth))
        addCell(box)
        newRow()
    }

    /** 内容列可用宽度（已扣除内边距与滚动条位置） */
    private fun contentWidth(): Float = (effRootWidth - pad * 2f - 24f).coerceAtLeast(120f)

    @MenuBuilderDsl
    fun condition(expr: String, body: () -> Unit) {
        newRow()
        val content = capture(body)
        addCell(buildTable(content, effRootWidth).condition(expr))
        newRow()
    }

    /**
     * 构建一张内容表：每行单独包一层 table，行内按钮按 `tableWidth / 列数` 均分，行与行互不影响。
     *
     * **宽度必须写在"行"上（2026-09-13 第二次修正，源码级结论）**：
     * `Menus.menuBuilder` 执行的是 `UiTreeBuilder.build(dialog.cont, 根节点)`，
     * 它把根节点的**子项直接加进 `dialog.cont`**；根节点自己的属性只会走
     * `applyTableProp`，而该方法只认 `background` / `margin` / `align` 三个键。
     * 也就是说，写在根节点上的 `width()` / `fillX()` / `growX()` **全部被静默丢弃**。
     * 旧实现把 `width(rootWidth)` 写在根表上 → 无效 → 每行仍是 `growX()`，
     * 于是 `fillScreen=true`（对话框铺满窗口）时行被撑到整个窗口宽，
     * 单列按钮就变成"整屏宽按钮"（实测：关闭按钮 x18→2542，屏幕才 2560）。
     * 现在把宽度写到**每一行**的 cell 上；横向位置由 `dialog.cont` 的
     * `align("center")`（根节点的 `align` 是唯一生效的根属性）居中。
     */
    private fun buildTable(source: List<MenuItem>, tableWidth: Float): UiBuilder.TableBuilder {
        val table = UiBuilder.table().align("center").width(tableWidth)

        var cells = mutableListOf<MenuItem.Cell>()

        fun flushRow() {
            if (cells.isEmpty()) return
            val declared = cells.filter { it.autoSize }.maxOfOrNull { it.columns } ?: 1
            val columns = if (declared in 2..16) maxOf(declared, cells.size) else cells.size
            val columnWidth = tableWidth / columns - pad * 2 - 1f

            // 行宽 = 内容宽（而不是 growX 撑满对话框）；行内子元素默认居中
            val row = UiBuilder.table().width(tableWidth).align("center")
            cells.forEach { cell ->
                if (cell.autoSize) {
                    if (columns > 1) cell.node.width(columnWidth).fillX() else cell.node.growX()
                }
                row.add(cell.node)
            }
            if (columns in 2..16 && cells.size < columns && cells.any { it.autoSize }) {
                repeat(columns - cells.size) {
                    row.add(UiBuilder.space().width(columnWidth).pad(pad))
                }
            }
            table.add(row)
            table.row()
            cells = mutableListOf()
        }

        source.forEach { item ->
            when (item) {
                is MenuItem.Row -> flushRow()
                is MenuItem.Cell -> cells.add(item)
            }
        }
        flushRow()
        return table
    }

    private fun buildRoot(): NodeBuilder<*> {
        val source = if (msg.isEmpty()) items else buildList {
            add(MenuItem.Cell(UiBuilder.label(msg).growX().wrap().labelAlign("center").align("center").pad(pad), 1))
            add(MenuItem.Row)
            addAll(items)
        }
        val content = buildTable(source, if (wrapInPane) contentWidth() else effRootWidth)
        if (!wrapInPane) return content
        // 根节点属性会被丢弃，所以"整页包一层滚动区"时，宽度必须写在 pane 自己的 cell 上。
        return UiBuilder.table()
            .align("center")
            .add(UiBuilder.pane().width(effRootWidth).growY().add(content))
    }

    protected open suspend fun build() = block()

    private var closedSignal: CompletableDeferred<Unit>? = null
    /** 本次下发的会话令牌：客户端会在 [MenuResult.token] 里原样回传，用于把点击路由回本会话。 */
    private var sessionToken: Long = 0L

    suspend fun send(rebuild: Boolean = true): MenuV3 {
        closed = false
        if (rebuild) {
            items.clear()
            callbacks.clear()
            optionSeq = 0
            colCount = 0
            radioGroup = null
            build()
        }

        IMenuOpenGuard.checkBlocked(player, title, msg, false, allowDuringGuestLock)?.let { reason ->
            if (reason.isNotBlank()) player.sendMessage(reason)
            closed = true
            return this
        }

        // 路由说明（2026-09-13 改动）：
        // v160 的 `Menus.registerMenuBuilder` 只往 `menuBuilderListeners` 数组尾部追加、**从不移除**，
        // 返回的下标就是回调 id。参考实现是"每个 MenuV3 实例注册一次"，会话结束后监听器仍被数组强引用，
        // 长期运行（每次开菜单都新建实例）会无界增长。而 `MenuBuilder` 的字段注释明确写着
        // "id 可以复用，只要按钮结果键唯一"，并且 `token` 就是给回调识别会话用的，
        // 因此这里改为**全局只注册一次** + 每会话唯一 token 路由。
        //
        // 2026-10-24 修复「翻页/刷新后菜单自动退出」：
        // 重发（refresh/send）时会先回收本实例上一轮的 token，再注册新 token。
        // 原因：客户端 Menus.menuBuilder 在 hideExisting=true（默认）替换同 id 对话框时，会
        // `oldDialog.hide(null)`，而旧对话框的 hidden 监听会用**旧 token** 回传一个
        // "取消"事件（MenuResult.result=null）。如果旧 token 还留在路由表里，这个取消事件会被
        // 当成玩家点了"返回"→ onCancel + 唤醒 awaitWithTimeout → finally 里 close() 把刚刷新的
        // 新对话框关掉（表现为 Wiki/帖子/成就等页面一翻页就退出）。
        // 回收后旧 token 不再命中 activeSessions，该替换事件被忽略；真实点击/返回始终带新 token。
        val staleTokens = mutableListOf<Long>()
        activeSessions.forEach { (token, old) ->
            if (old === this || old.player === player) staleTokens += token
        }
        staleTokens.forEach { token ->
            val old = activeSessions.remove(token) ?: return@forEach
            if (old !== this) {
                old.closed = true
                old.closedSignal?.complete(Unit)
            }
        }
        sessionToken = nextSessionToken()
        activeSessions[sessionToken] = this

        MTMenuBuilder.of(buildRoot())
            .id(sharedMenuId)
            .token(sessionToken)
            .title(title.ifEmpty { null })
            .hideOnClick(false)
            .fillScreen(fillScreen)
            .show(player)

        return this
    }

    private fun releaseSession() {
        if (sessionToken != 0L) activeSessions.remove(sessionToken, this)
        sessionToken = 0L
    }

    private fun dispatch(result: MenuResult) {
        for ((id, cb) in callbacks) {
            if (result.`is`(id)) {
                script.launch(Dispatchers.game) {
                    try {
                        cb(result)
                    } catch (_: RefreshReturn) {
                        send()
                    } catch (_: CommandInfo.Return) {
                    }
                }
                return
            }
        }
        script.launch(Dispatchers.game) {
            onCancel()
            closedSignal?.complete(Unit)
        }
    }

    /** 局部替换某个 id 的节点 */
    fun update(id: String, node: NodeBuilder<*>) {
        val menuId = sharedMenuId
        if (menuId == -1) return
        MTMenuBuilder.of(node).id(menuId).update(player, id)
    }

    fun update(id: String, nodeDsl: String) = update(id, UiBuilder.parse(nodeDsl))

    fun MenuResult.stringOrNull(id: String): String? =
        try {
            getString(id)
        } catch (_: Exception) {
            null
        }

    fun MenuResult.floatOrNull(id: String): Float? =
        try {
            getFloat(id)
        } catch (_: Exception) {
            null
        }

    fun MenuResult.booleanOrNull(id: String): Boolean? =
        try {
            getBool(id)
        } catch (_: Exception) {
            null
        }

    suspend fun await() {
        if (closed) return
        closedSignal = CompletableDeferred()
        try {
            closedSignal!!.await()
        } finally {
            closedSignal = null
        }
    }

    suspend fun awaitWithTimeout(chooseTimeout: Duration = 60.seconds) {
        if (closed) return
        closedSignal = CompletableDeferred()
        try {
            withTimeoutOrNull(chooseTimeout) { closedSignal!!.await() }
        } finally {
            closedSignal = null
            if (!closed) {
                script.launch(Dispatchers.game) { onCancel() }
                close()
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        closedSignal?.complete(Unit)
        releaseSession()
        if (sharedMenuId != -1) {
            Call.hideMenuBuilder(player.con, sharedMenuId)
        }
    }

    /** 只隐藏界面、保留会话（下次 [send] 会重新下发同一会话）。 */
    fun hide() = Call.hideMenuBuilder(player.con, sharedMenuId)

    fun refresh(): Nothing = throw RefreshReturn()

    companion object {
        private val script = thisContextScript()

        /**
         * 移动端默认缩放。安卓/平板客户端的 `Scl.scl()` 普遍小于桌面，而定宽菜单不吃 scl，
         * 所以按 ~0.85 收一档；窄屏竖屏手机（720px 宽）也能塞下 860*0.85≈731。
         * 需要整体再调时改这里即可。
         */
        const val MOBILE_SCALE = 0.85f

        /** [uiScale] 的允许区间（防止页面写出极端值把版面搞坏）。 */
        const val MIN_SCALE = 0.6f
        const val MAX_SCALE = 1.4f

        /** 按客户端平台给默认缩放：移动端（`NetConnection.mobile`）用 [MOBILE_SCALE]，其余 1.0。 */
        fun defaultScale(player: Player): Float = if (player.con.mobile) MOBILE_SCALE else 1f

        private val tokenSeq = java.util.concurrent.atomic.AtomicLong(System.nanoTime())

        /** token -> 会话。回调按 token 路由，因此全局只需要一个监听器。 */
        private val activeSessions = java.util.concurrent.ConcurrentHashMap<Long, MenuV3>()

        /** 该玩家当前是否有未关闭的 MenuV3 菜单（用于入服弹窗等避免覆盖已有弹窗）。 */
        fun isAnyMenuOpen(player: Player): Boolean =
            activeSessions.values.any { it.player === player && !it.closed }

        /** 玩家离线/切服时关闭其全部会话，避免 activeSessions 泄漏。 */
        fun closeAll(player: Player) {
            activeSessions.values.toList()
                .filter { it.player === player && !it.closed }
                .forEach { it.close() }
        }

        private fun nextSessionToken(): Long = tokenSeq.incrementAndGet()

        /**
         * 全局唯一的回调 id。v160 的监听器数组只增不删，所以这里**绝不能**按会话注册。
         * [sharedMenuId] 为 -1 表示当前环境没有该 API（例如更旧的游戏版本）。
         */
        private val sharedMenuId: Int by lazy {
            runCatching {
                Menus.registerMenuBuilder { p, result ->
                    val session = activeSessions[result.token] ?: return@registerMenuBuilder
                    if (session.player !== p) return@registerMenuBuilder
                    session.dispatch(result)
                }
            }.getOrDefault(-1)
        }
    }
}

@Suppress("DuplicatedCode")
@MenuV3.MenuBuilderDsl
inline fun <T> MenuV3.renderPaged(
    list: List<T>,
    initialPage: Int = 1,
    prePage: Int = 9,
    columns: Int = 1,
    key: String = "",
    crossinline itemRender: (T) -> Unit
) {
    var selectedPage by stateKey(initialPage, keyPrefix = "renderPaged@$key-")
    val (page, totalPage) = calPage(selectedPage, prePage, list.size)
    val renderItems: () -> Unit = {
        repeat(prePage) {
            val i = (page - 1) * prePage + it
            if (i >= list.size) space() else itemRender(list[i])
        }
    }
    if (columns > 1) column(columns) { renderItems() } else renderItems()
    column(3) {
        option("<-") { selectedPage = page - 1; refresh() }
        option("$page/$totalPage") { refresh() }
        option("->") { selectedPage = page + 1; refresh() }
    }
}
// 尺寸口径速查：rootWidth 是桌面基准宽度，实际宽度 = rootWidth * uiScale（见 docs/custom-menu.md「客户端缩放与移动端」）。