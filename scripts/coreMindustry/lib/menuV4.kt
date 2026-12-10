@file:Suppress("DSL_MARKER_APPLIED_TO_WRONG_TARGET", "unused", "MemberVisibilityCanBePrivate")

package coreMindustry.lib

import arc.util.Scaling
import arc.util.io.Writes
import cf.wayzer.scriptAgent.thisContextScript
import cf.wayzer.scriptAgent.util.DSLBuilder
import coreLibrary.lib.CommandInfo
import coreMindustry.IMenuOpenGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mindustry.gen.Call
import mindustry.gen.Player
import mindustry.ui.Menus
import mindustry.ui.builder.MenuResult
import mindustry.ui.builder.UiBuilder
import mindustry.ui.builder.UiBuilder.ButtonTableBuilder
import mindustry.ui.builder.UiBuilder.ContainerBuilder
import mindustry.ui.builder.UiBuilder.NodeBuilder
import mindustry.ui.builder.UiBuilder.PaneBuilder
import mindustry.ui.builder.UiBuilder.StackBuilder
import mindustry.ui.builder.UiBuilder.TableBuilder
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import mindustry.ui.builder.MenuBuilder as MTMenuBuilder

/** MenuV4 手机横屏/短屏适配模式。 */
enum class MenuV4MobileLayoutMode {
    /** 自动：手机玩家（player.con.mobile == true）自动启用横屏适配，桌面保持标准排版 */
    AUTO,
    /** 强制开启手机横屏适配（桌面端也可一键切换预览与对照效果） */
    LANDSCAPE,
    /** 强制使用原版标准排版（手机端也可切回原版作对照） */
    STANDARD,
}

/**
 * MenuV4 对话框分层槽位。
 *
 * 原理：官方客户端 Menus.menuDialogs 按 menuId 分槽保存，因此固定注册 3 个永久槽位
 * 即可在不泄漏监听器的前提下支持“全屏主界面 + 居中二级弹窗 + 轻量确认框”原版叠窗。
 */
enum class MenuV4Layer {
    /** 主界面层（推荐大页面使用 fillScreen = true 自适应） */
    MAIN,
    /** 二级子弹窗层（详情、高级筛选、表单，叠在 MAIN 之上不关主界面） */
    MODAL,
    /** 三级轻量确认层（删除/购买/惩罚二次确认） */
    CONFIRM,
}

/** 语义化动作句柄，允许多个 condition 响应式分支安全共享同一回调 ID。 */
class MenuV4Action(val id: String)

/** 对官方 MenuResult 的空安全包装。 */
class MenuV4Result(val raw: MenuResult) {
    val clickedId: String? get() = raw.result
    val wasCancelled: Boolean get() = raw.wasCancelled()

    fun isAction(action: MenuV4Action): Boolean = raw.`is`(action.id)
    fun isId(id: String): Boolean = raw.`is`(id)

    fun string(id: String): String? = runCatching { raw.getString(id) }.getOrNull()
    fun string(id: String, default: String): String = string(id) ?: default

    fun float(id: String): Float? = if (raw.values.get(id) is Float) raw.getFloat(id) else null
    fun float(id: String, default: Float): Float = float(id) ?: default

    fun int(id: String): Int? = float(id)?.toInt() ?: string(id)?.trim()?.toIntOrNull()
    fun int(id: String, default: Int): Int = int(id) ?: default

    fun bool(id: String): Boolean? = if (raw.values.get(id) is Boolean) raw.getBool(id) else null
    fun bool(id: String, default: Boolean): Boolean = bool(id) ?: default
}

private val BUTTON_STYLE_NAMES_NOT_DRAWABLE = setOf(
    "grayt", "cleart", "defaultt", "nonet", "togglet", "transt",
    "flatBordert", "flatTogglet", "flatBorderi", "clearNonei", "defaulti", "graySquarei", "grayTogglei",
)

/**
 * 防呆兜底：防止误将 ButtonStyle 名称传给 Table.background(Drawable)，
 * 否则客户端图集查找失败会渲染成白底红条缺失贴图（error）。
 */
private fun normalizeDrawableBackground(background: String): String =
    if (background in BUTTON_STYLE_NAMES_NOT_DRAWABLE) MenuV4Theme.SURFACE_CARD_BG else background

@DslMarker
annotation class MenuV4Dsl

/** 对应 Arc Cell 全部 20 项布局与视觉属性的配置器。 */
@MenuV4Dsl
class UiCellConfig internal constructor(
    private val target: NodeBuilder<*>,
    private val flattenPaneMode: Boolean = false,
) {
    fun id(value: String) { target.id(value) }
    fun condition(expr: String) { target.condition(expr) }
    fun grow() {
        if (flattenPaneMode) target.growX() else target.grow()
    }
    fun growX() { target.growX() }
    fun growY() {
        if (!flattenPaneMode) target.growY()
    }
    fun fill() {
        if (flattenPaneMode) target.fillX() else target.fill()
    }
    fun fillX() { target.fillX() }
    fun fillY() {
        if (!flattenPaneMode) target.fillY()
    }
    fun expand() {
        if (flattenPaneMode) target.expandX() else target.expand()
    }
    fun expandX() { target.expandX() }
    fun expandY() {
        if (!flattenPaneMode) target.expandY()
    }
    fun width(w: Float) { target.width(w) }
    fun height(h: Float) {
        if (!flattenPaneMode) target.height(h)
    }
    fun size(s: Float) {
        if (flattenPaneMode) target.width(s) else target.size(s)
    }
    fun size(w: Float, h: Float) {
        target.width(w)
        if (!flattenPaneMode) target.height(h)
    }
    fun minWidth(w: Float) { target.minWidth(w) }
    fun maxWidth(w: Float) { target.maxWidth(w) }
    fun minHeight(h: Float) {
        if (!flattenPaneMode) target.minHeight(h)
    }
    fun maxHeight(h: Float) {
        if (!flattenPaneMode) target.maxHeight(h)
    }
    fun pad(p: Float) { target.pad(p) }
    fun pad(v: Float, h: Float) {
        target.padTop(v)
        target.padBottom(v)
        target.padLeft(h)
        target.padRight(h)
    }
    fun padTop(p: Float) { target.padTop(p) }
    fun padLeft(p: Float) { target.padLeft(p) }
    fun padBottom(p: Float) { target.padBottom(p) }
    fun padRight(p: Float) { target.padRight(p) }
    fun align(value: String) { target.align(value) }
    fun left() { target.align("left") }
    fun right() { target.align("right") }
    fun center() { target.align("center") }
    fun top() { target.align("top") }
    fun bottom() { target.align("bottom") }
    fun topLeft() { target.align("topLeft") }
    fun topRight() { target.align("topRight") }
    fun bottomLeft() { target.align("bottomLeft") }
    fun bottomRight() { target.align("bottomRight") }
    fun colspan(c: Int) { target.colspan(c) }
    fun uniform() { target.uniform() }
    fun uniformX() { target.uniformX() }
    fun uniformY() { target.uniformY() }
    fun color(hex: String) { target.color(hex) }
}

/**
 * 原版 UiBuilder 全量树形容器作用域。
 *
 * 直接映射官方 v160+ 的全部 13 种节点类型（table / WrapTable / pane / stack / buttonTable /
 * button / imageButton / label / image / field / check / slider / space / defaults），
 * 并集成语义动作注册与 menuBuilderUpdate 局部热更新区域管理。
 */
@MenuV4Dsl
class UiContainerScope internal constructor(
    val menu: MenuV4,
    internal val container: ContainerBuilder<*>,
    internal val scopeKey: String,
) {
    val player: Player get() = menu.player

    /** 注册或更新一个具名语义动作（多个响应式 condition 分支可复用同一动作句柄）。 */
    fun action(id: String, handler: suspend (MenuV4Result) -> Unit): MenuV4Action =
        menu.registerAction(scopeKey, id, handler)

    /** 注册一个匿名动作（自动生成作用域内唯一 ID）。 */
    fun action(handler: suspend (MenuV4Result) -> Unit): MenuV4Action =
        menu.registerAnonymousAction(scopeKey, handler)

    fun row() {
        container.row()
    }

    /** 向当前表注入默认 Cell 属性（对应原版 defaults 块，可大幅压缩下发包体积）。 */
    fun defaults(config: UiCellConfig.() -> Unit) {
        val def = UiBuilder.defaults()
        UiCellConfig(def).config()
        container.add(def)
    }

    /** 任意嵌套表格；wrap = true 时客户端会实例化 Arc WrapTable 实现自动折行流式布局。 */
    fun table(
        id: String? = null,
        background: String? = null,
        margin: Float? = null,
        align: String? = null,
        wrap: Boolean = false,
        cell: UiCellConfig.() -> Unit = {},
        content: UiContainerScope.() -> Unit,
    ) {
        val node = UiBuilder.table()
        if (id != null) node.id(id)
        if (background != null) node.background(normalizeDrawableBackground(background))
        if (margin != null) node.margin(margin)
        if (align != null) node.align(align)
        if (wrap) node.wrap(true)
        UiCellConfig(node).cell()
        UiContainerScope(menu, node, scopeKey).content()
        container.add(node)
    }

    /** 自适应折行流式网格（WrapTable 语法糖，卡片/标签按客户端实际宽度自动换行）。 */
    fun wrapGrid(
        id: String? = null,
        background: String? = null,
        margin: Float? = null,
        align: String = "center",
        cell: UiCellConfig.() -> Unit = { growX() },
        content: UiContainerScope.() -> Unit,
    ) {
        table(
            id = id,
            background = background,
            margin = margin,
            align = align,
            wrap = true,
            cell = cell,
            content = content,
        )
    }

    /** 原版 ScrollPane 滚动容器，默认内表顶部对齐（避免内容不足一屏时悬停在黑边正中央）。 */
    fun pane(
        id: String? = null,
        style: String? = null,
        align: String? = "top",
        cell: UiCellConfig.() -> Unit = { grow() },
        content: UiContainerScope.() -> Unit,
    ) {
        if (menu.flattenInnerPanes) {
            val node = UiBuilder.table()
            if (id != null) node.id(id)
            if (align != null) node.align(align)
            UiCellConfig(node, flattenPaneMode = true).cell()
            UiContainerScope(menu, node, scopeKey).content()
            container.add(node)
            return
        }
        val node = UiBuilder.pane()
        if (id != null) node.id(id)
        if (style != null) node.style(style)
        if (align != null) node.align(align)
        UiCellConfig(node).cell()
        UiContainerScope(menu, node, scopeKey).content()
        container.add(node)
    }

    /** 原版 Stack 叠层容器（可用于进度条、角标、RGBA 半透底板）。 */
    fun stack(
        id: String? = null,
        cell: UiCellConfig.() -> Unit = {},
        content: UiContainerScope.() -> Unit,
    ) {
        val node = UiBuilder.stack()
        if (id != null) node.id(id)
        UiCellConfig(node).cell()
        UiContainerScope(menu, node, scopeKey).content()
        container.add(node)
    }

    /**
     * 声明一个可通过 menu.updateRegion(id) 原地热更新的 Table 区域。
     *
     * 注意官方 BuildContext 特性：局部更新后，该区域内的按钮只会回传该区域内的输入控件值，
     * 不会包含外部根区域的 TextField/CheckBox/Slider；推荐将搜索输入放根区、结果展示放 region。
     */
    fun region(
        id: String,
        background: String? = null,
        margin: Float? = null,
        align: String? = null,
        wrap: Boolean = false,
        cell: UiCellConfig.() -> Unit = { growX() },
        content: UiContainerScope.() -> Unit,
    ) {
        val regionScope = MenuV4.regionScopeKey(id)
        menu.registerRegion(id, scopeKey, content)
        val node = UiBuilder.table().id(id)
        if (background != null) node.background(normalizeDrawableBackground(background))
        if (margin != null) node.margin(margin)
        if (align != null) node.align(align)
        if (wrap) node.wrap(true)
        UiCellConfig(node).cell()
        UiContainerScope(menu, node, regionScope).content()
        container.add(node)
    }

    /** 声明一个可通过 menu.updateRegion(id) 原地热更新的 ScrollPane 滚动区域（默认顶部对齐）。 */
    fun scrollRegion(
        id: String,
        style: String? = "smallPane",
        align: String? = "top",
        cell: UiCellConfig.() -> Unit = { grow() },
        content: UiContainerScope.() -> Unit,
    ) {
        val regionScope = MenuV4.regionScopeKey(id)
        menu.registerRegion(id, scopeKey, content)
        if (menu.flattenInnerPanes) {
            val node = UiBuilder.table().id(id)
            if (align != null) node.align(align)
            UiCellConfig(node, flattenPaneMode = true).cell()
            UiContainerScope(menu, node, regionScope).content()
            container.add(node)
            return
        }
        val node = UiBuilder.pane().id(id)
        if (style != null) node.style(style)
        if (align != null) node.align(align)
        UiCellConfig(node).cell()
        UiContainerScope(menu, node, regionScope).content()
        container.add(node)
    }

    /** 客户端本地求值的响应式条件容器（如 "width >= 820" / "width < 820" / "portrait" / "landscape"）。 */
    fun condition(
        expr: String,
        align: String? = null,
        cell: UiCellConfig.() -> Unit = { growX() },
        content: UiContainerScope.() -> Unit,
    ) {
        val node = UiBuilder.table().condition(expr)
        if (align != null) node.align(align)
        UiCellConfig(node).cell()
        UiContainerScope(menu, node, scopeKey).content()
        container.add(node)
    }

    /**
     * 原版文本标签，支持 defaultLabel / outlineLabel / techLabel / monoLabel。
     *
     * 防呆：monoLabel / techLabel 在客户端关闭了 markupEnabled，若误传内联色标会自动剥离并记录一次告警，
     * 避免真机屏幕裸露 "[lightgray]" 这类字面量；这两种字体请通过 [color] 参数着色。
     */
    fun label(
        text: String,
        style: String? = null,
        align: String? = null,
        wrap: Boolean = false,
        color: String? = null,
        cell: UiCellConfig.() -> Unit = {},
    ) {
        val safeText = if (MenuV4Theme.isPlainFontStyle(style) && MenuV4Theme.containsColorMarkup(text)) {
            MenuV4.warnPlainFontMarkupOnce(style ?: "", text)
            MenuV4Theme.stripColorMarkup(text)
        } else {
            text
        }
        val node = UiBuilder.label(safeText)
        if (wrap) node.wrap()
        if (style != null) node.style(style)
        if (align != null) {
            node.labelAlign(align)
            node.align(align)
        }
        if (color != null) node.color(color)
        UiCellConfig(node).cell()
        container.add(node)
    }

    /** 等宽信息标签（编号、指令、坐标、UUID 等），通过 Cell.color 安全着色，不解析内联色标。 */
    fun monoLabel(
        text: String,
        color: String = MenuV4Theme.TEXT_SECONDARY,
        align: String? = null,
        wrap: Boolean = false,
        cell: UiCellConfig.() -> Unit = {},
    ) {
        label(
            text = text,
            style = "monoLabel",
            align = align,
            wrap = wrap,
            color = color,
            cell = cell,
        )
    }

    /** 原版图片（支持图集名、原版内容名、Icon 名与 net- 流式贴图）。 */
    fun image(
        region: String,
        size: Float? = null,
        width: Float? = null,
        height: Float? = null,
        placeholder: String? = null,
        scaling: Scaling = Scaling.fit,
        color: String? = null,
        cell: UiCellConfig.() -> Unit = {},
    ) {
        val node = UiBuilder.image(region).scaling(scaling)
        if (size != null) node.size(size)
        if (width != null) node.width(width)
        if (height != null) node.height(height)
        if (placeholder != null) node.placeholder(placeholder)
        if (color != null) node.color(color)
        UiCellConfig(node).cell()
        container.add(node)
    }

    /** 原版 TextButton（完整支持 style / icon / placeholder / disabled / checked / group / id / action / onClick）。 */
    fun button(
        text: String,
        icon: String? = null,
        placeholder: String? = null,
        style: String? = null,
        disabled: Boolean = false,
        checked: Boolean = false,
        group: String? = null,
        id: String? = null,
        action: MenuV4Action? = null,
        cell: UiCellConfig.() -> Unit = {},
        onClick: (suspend (MenuV4Result) -> Unit)? = null,
    ) {
        val resolvedAction = action ?: if (!disabled && onClick != null) action(onClick) else null
        val node = UiBuilder.button(text)
        if (icon != null) node.icon(icon)
        if (placeholder != null) node.placeholder(placeholder)
        if (style != null) node.style(style)
        if (disabled) node.disabled(true)
        if (checked) node.checked(true)
        if (group != null) node.group(group)
        if (id != null) node.id(id)
        if (resolvedAction != null && !disabled) node.clicked(resolvedAction.id)
        UiCellConfig(node).cell()
        container.add(node)
    }

    /**
     * 原版切换芯片按钮。
     *
     * onClick 为 null 时为纯客户端零延迟 Toggle（点击只改变本地选中态，提交时随 MenuResult.bool(id) 一次回传）；
     * 指定 onClick 或 action 时点击立即触发服务端回调。
     */
    fun toggleButton(
        id: String,
        text: String,
        checked: Boolean = false,
        icon: String? = null,
        style: String = "flatTogglet",
        group: String? = null,
        disabled: Boolean = false,
        action: MenuV4Action? = null,
        cell: UiCellConfig.() -> Unit = {},
    ) {
        button(
            text = text,
            icon = icon,
            style = style,
            disabled = disabled,
            checked = checked,
            group = group,
            id = id,
            action = action,
            cell = cell,
        )
    }

    /**
     * 纯图标按钮（兼容全部 TextButtonStyle 与 ImageButtonStyle）。
     *
     * 避坑：Mindustry v160 原版 UiTreeBuilder.addNode(imageButton) 会先 new ImageButton(icon) 再调 setStyle(style)，
     * 直接用静态样式里的 imageUp = null 覆盖掉传入图标导致按钮完全隐身；因此底层改用 buttonTable + image 实现，
     * 既完整保留样式与 checked/disabled 态，也支持 net- 动态贴图到达后自动刷新。
     */
    fun imageButton(
        icon: String,
        placeholder: String? = null,
        style: String = "defaulti",
        iconSize: Float = 22f,
        iconColor: String? = null,
        disabled: Boolean = false,
        checked: Boolean = false,
        group: String? = null,
        id: String? = null,
        action: MenuV4Action? = null,
        cell: UiCellConfig.() -> Unit = {},
        onClick: (suspend (MenuV4Result) -> Unit)? = null,
    ) {
        buttonTable(
            style = style,
            margin = 0f,
            disabled = disabled,
            checked = checked,
            group = group,
            id = id,
            action = action,
            onClick = onClick,
            cell = cell,
        ) {
            image(
                region = icon,
                size = iconSize,
                placeholder = placeholder,
                scaling = Scaling.fit,
                color = iconColor,
            )
        }
    }

    /**
     * 图标比例与图文间距可控的按钮（规避原版 UiBuilder.button 硬编码 32f 图标且 0 间距的问题）。
     * 当 iconSize <= 22f 时默认映射到原版 *Small 图标（18sp，搭配 placeholder 回退原名），
     * 避免原版 Icon.icons 按固有 30sp 绘制导致压字。
     */
    fun iconTextButton(
        text: String,
        icon: String? = null,
        iconRight: Boolean = false,
        iconSize: Float = 20f,
        iconGap: Float = 8f,
        iconColor: String? = null,
        placeholder: String? = null,
        style: String = "flatBordert",
        padV: Float = 5f,
        padH: Float = 12f,
        contentAlign: String = "center",
        disabled: Boolean = false,
        checked: Boolean = false,
        group: String? = null,
        id: String? = null,
        action: MenuV4Action? = null,
        cell: UiCellConfig.() -> Unit = {},
        onClick: (suspend (MenuV4Result) -> Unit)? = null,
    ) {
        val resolvedIcon = icon?.let { if (iconSize <= 22f) MenuV4Theme.preferSmallIcon(it) else it }
        val resolvedPlaceholder = placeholder ?: icon
        val layoutIconSize = if (resolvedIcon != null && resolvedIcon.endsWith("Small")) {
            iconSize.coerceAtLeast(18f)
        } else {
            iconSize.coerceAtLeast(28f)
        }
        buttonTable(
            style = style,
            margin = 0f,
            disabled = disabled,
            checked = checked,
            group = group,
            id = id,
            action = action,
            onClick = onClick,
            cell = cell,
        ) {
            table(align = contentAlign, cell = { pad(padV, padH); if (contentAlign == "left") growX() }) {
                if (resolvedIcon != null && !iconRight) {
                    image(
                        region = resolvedIcon,
                        size = layoutIconSize,
                        placeholder = resolvedPlaceholder,
                        scaling = Scaling.fit,
                        color = iconColor,
                        cell = { padRight(iconGap) },
                    )
                }
                label(text, align = contentAlign, cell = { if (contentAlign == "left") growX() })
                if (resolvedIcon != null && iconRight) {
                    image(
                        region = resolvedIcon,
                        size = layoutIconSize,
                        placeholder = resolvedPlaceholder,
                        scaling = Scaling.fit,
                        color = iconColor,
                        cell = { padLeft(iconGap) },
                    )
                }
            }
        }
    }

    /** 原版富卡片可点击按钮（ButtonTable），内部可自由嵌套图片、多行文本、分隔线与进度条。 */
    fun buttonTable(
        style: String = "grayt",
        margin: Float = 8f,
        disabled: Boolean = false,
        checked: Boolean = false,
        group: String? = null,
        id: String? = null,
        action: MenuV4Action? = null,
        onClick: (suspend (MenuV4Result) -> Unit)? = null,
        cell: UiCellConfig.() -> Unit = {},
        content: UiContainerScope.() -> Unit,
    ) {
        val resolvedAction = action ?: if (!disabled && onClick != null) action(onClick) else null
        // 避坑：Arc Button.getMinWidth() 覆写为 getPrefWidth()，而 v160 Label.setWrap(true) 默认 wrapFit=false
        // （getPrefWidth() 仍返回未折行整行宽）。先显式写入 minWidth(0f) 防止单条长文案卡片撑破容器居中溢出；
        // 紧随其后的 cell() 若显式指定 minWidth / width / size 会正常覆盖此默认值。
        val node = UiBuilder.buttonTable().style(style).margin(margin).minWidth(0f)
        if (disabled) node.disabled(true)
        if (checked) node.checked(true)
        if (group != null) node.group(group)
        if (id != null) node.id(id)
        if (resolvedAction != null && !disabled) node.clicked(resolvedAction.id)
        UiCellConfig(node).cell()
        UiContainerScope(menu, node, scopeKey).content()
        container.add(node)
    }

    /** 原版文本输入框（支持初始回填 text、回车直接触发 onEnter、4 种原生样式）。 */
    fun field(
        id: String,
        text: String = "",
        hint: String = "",
        maxLength: Int = 64,
        style: String? = null,
        disabled: Boolean = false,
        onEnter: MenuV4Action? = null,
        cell: UiCellConfig.() -> Unit = { growX() },
    ) {
        val node = UiBuilder.field(text).id(id)
        if (hint.isNotEmpty()) node.hint(hint)
        if (maxLength > 0) node.maxLength(maxLength.coerceAtMost(1000))
        if (style != null) node.style(style)
        if (disabled) node.disabled(true)
        if (onEnter != null && !disabled) node.enter(onEnter.id)
        UiCellConfig(node).cell()
        container.add(node)
    }

    /** 原版复选框（支持单选组 group 与 disabled）。 */
    fun check(
        id: String,
        text: String,
        checked: Boolean = false,
        style: String? = null,
        disabled: Boolean = false,
        group: String? = null,
        cell: UiCellConfig.() -> Unit = {},
    ) {
        val node = UiBuilder.check(text).id(id).checked(checked)
        if (style != null) node.style(style)
        if (disabled) node.disabled(true)
        if (group != null) node.group(group)
        UiCellConfig(node).cell()
        container.add(node)
    }

    /**
     * 原版滑条组件。
     *
     * 当 label 非空时，通过官方公共 API UiBuilder.parse 写入 UiKey.text，
     * 激活客户端 UiTreeBuilder 内置的实时数值叠层标签（拖动时本地实时显示 "label: 数值"）。
     */
    fun slider(
        id: String,
        min: Float,
        max: Float,
        step: Float = 1f,
        value: Float = min,
        label: String? = null,
        style: String? = null,
        disabled: Boolean = false,
        height: Float = 40f,
        cell: UiCellConfig.() -> Unit = { growX() },
    ) {
        val clamped = value.coerceIn(min, max)
        if (label != null) {
            val dsl = buildString {
                append("slider: ").append(quoteDslString(label)).append(" {\n")
                append("  id: ").append(quoteDslString(id)).append('\n')
                append("  min: ").append(min).append('\n')
                append("  max: ").append(max).append('\n')
                append("  step: ").append(step).append('\n')
                append("  defaultValue: ").append(clamped).append('\n')
                if (style != null) append("  style: ").append(quoteDslString(style)).append('\n')
                if (disabled) append("  disabled: true\n")
                append("  growX: true\n")
                append("  height: ").append(height).append('\n')
                append("}\n")
            }
            val wrapper = UiBuilder.parse(dsl)
            UiCellConfig(wrapper).cell()
            container.add(wrapper)
            return
        }
        val node = UiBuilder.slider(min, max, step).id(id).defaultValue(clamped).height(height)
        if (style != null) node.style(style)
        if (disabled) node.disabled(true)
        UiCellConfig(node).cell()
        container.add(node)
    }

    /** 空白占位或弹性弹簧（growX = true 可实现左右两端对齐）。 */
    fun space(
        width: Float? = null,
        height: Float? = null,
        growX: Boolean = false,
        growY: Boolean = false,
        cell: UiCellConfig.() -> Unit = {},
    ) {
        val node = UiBuilder.space()
        if (width != null) node.width(width)
        if (height != null) node.height(height)
        if (growX) node.growX()
        if (growY) node.growY()
        UiCellConfig(node).cell()
        container.add(node)
    }

    /** 嵌入原生 .msui DSL 文本片段。 */
    fun msui(dsl: String, cell: UiCellConfig.() -> Unit = { growX() }) {
        val parsed = UiBuilder.parse(dsl)
        UiCellConfig(parsed).cell()
        container.add(parsed)
    }

    /** 直接挂载原版 NodeBuilder 节点。 */
    fun rawNode(node: NodeBuilder<*>, cell: UiCellConfig.() -> Unit = {}) {
        UiCellConfig(node).cell()
        container.add(node)
    }
}

private class CountingOutputStream : OutputStream() {
    var count: Int = 0
        private set

    override fun write(b: Int) { count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { count += len }
}

private fun quoteDslString(raw: String): String {
    val sb = StringBuilder(raw.length + 2)
    sb.append('"')
    for (ch in raw) {
        when (ch) {
            '"', '\\' -> sb.append('\\').append(ch)
            '\n' -> sb.append("\\n")
            '\r' -> {}
            else -> sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}

private fun UiContainerScope.emitMobileLayoutToggleBar(
    mobileActive: Boolean,
    maxBarWidth: Float,
) {
    val toggleAct = action("mv4_mobile_layout_toggle") {
        MenuV4.toggleMobileLayoutMode(menu.player)
        val activeNow = MenuV4.isMobileLayoutActive(menu.player)
        MenuV4Toast.info(
            menu.player,
            if (activeNow) {
                "[green]已开启手机横屏模式（弹窗可滚 + 整页一体滚动）"
            } else {
                "[yellow]已切回原版标准模式（可点击切换按钮或输入 /uimode 恢复）"
            },
            2.5f,
        )
        menu.refresh()
    }
    val btnText = if (mobileActive) {
        "${MenuV4Theme.tint(MenuV4Theme.SUCCESS, "横屏模式: 开")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "切原版")}"
    } else {
        "${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "横屏模式: 关")}  ${MenuV4Theme.tint(MenuV4Theme.ACCENT, "切横屏")}"
    }
    table(align = "right", cell = { growX(); maxWidth(maxBarWidth); padTop(2f); padLeft(8f); padRight(8f); padBottom(2f) }) {
        space(growX = true)
        iconTextButton(
            id = "mv4_mobile_layout_toggle",
            text = btnText,
            icon = "resizeSmall",
            iconSize = 18f,
            iconGap = 5f,
            iconColor = if (mobileActive) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_SECONDARY,
            style = "flatBordert",
            padV = 2f,
            padH = 10f,
            action = toggleAct,
            cell = { height(28f); minWidth(164f); align("right") },
        )
    }
}

/**
 * MenuV4：面向 Mindustry v160+ 的原版能力最大化服务端菜单框架。
 *
 * 特性：
 * - 完整映射官方 UiBuilder / UiTreeBuilder 全部 13 类节点、全部 Cell 属性与 46 种原版 Styles；
 * - 固定 3 层叠窗（MAIN / MODAL / CONFIRM），零监听器泄漏；
 * - 原生 menuBuilderUpdate 局部热更新（region / scrollRegion / updateRegion），零整窗闪烁；
 * - 语义化 Action ID，原生支持多分支 condition 客户端响应式布局；
 * - 与 MenuNav、IMenuOpenGuard 零冲突并存。
 */
@MenuV4Dsl
open class MenuV4(
    val player: Player,
    val layer: MenuV4Layer = MenuV4Layer.MAIN,
    private val renderBlock: suspend MenuV4.() -> Unit = {},
) {
    class RefreshSignal : Throwable("MenuV4 refresh signal", null, false, false) {
        private fun readResolve(): Any = RefreshSignal()
    }

    private data class CallbackEntry(
        val scopeKey: String,
        val handler: suspend (MenuV4Result) -> Unit,
    )

    var title: String = ""
    var fillScreen: Boolean = (layer == MenuV4Layer.MAIN)
    var hideOnClick: Boolean = false
    var rootAlign: String = if (layer == MenuV4Layer.MAIN) "top" else "center"
    var rootMargin: Float? = null
    var rootBackground: String? = null
    var allowDuringGuestLock: Boolean = false
    var showMobileLayoutToggle: Boolean = true

    val sessionState = mutableMapOf<String, Any?>()
    var onCancel: suspend () -> Unit = {}

    internal var flattenInnerPanes: Boolean = false
    val isMobileLayoutActiveNow: Boolean get() = isMobileLayoutActive(player)

    private val callbacks = LinkedHashMap<String, CallbackEntry>()
    private val regions = LinkedHashMap<String, UiContainerScope.() -> Unit>()
    private val regionParentScopes = LinkedHashMap<String, String>()
    private var rootContentBlock: (UiContainerScope.() -> Unit)? = null
    private var actionSeq = 0
    private var sessionToken: Long = 0L
    private var closed = false
    private var closedSignal: CompletableDeferred<Unit>? = null

    val isClosed: Boolean get() = closed

    /** 会话持久化状态委托（refresh / updateRegion 期间自动保留）。 */
    fun <T> state(
        default: T,
        keyPrefix: String = "",
    ): DSLBuilder.NameGet<ReadWriteProperty<Any?, T>> =
        DSLBuilder.NameGet { name ->
            val key = keyPrefix + name
            object : ReadWriteProperty<Any?, T> {
                @Suppress("UNCHECKED_CAST")
                override fun getValue(thisRef: Any?, property: KProperty<*>): T =
                    sessionState.getOrPut(key) { default } as T

                override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
                    sessionState[key] = value
                }
            }
        }

    /** 声明当前页面的根 UI 树。 */
    fun ui(content: UiContainerScope.() -> Unit) {
        rootContentBlock = content
    }

    internal fun registerAction(
        scopeKey: String,
        id: String,
        handler: suspend (MenuV4Result) -> Unit,
    ): MenuV4Action {
        callbacks[id] = CallbackEntry(scopeKey, handler)
        return MenuV4Action(id)
    }

    internal fun registerAnonymousAction(
        scopeKey: String,
        handler: suspend (MenuV4Result) -> Unit,
    ): MenuV4Action {
        val id = "${scopeKey}_a${actionSeq++}"
        return registerAction(scopeKey, id, handler)
    }

    internal fun registerRegion(id: String, parentScope: String, content: UiContainerScope.() -> Unit) {
        regions[id] = content
        regionParentScopes[id] = parentScope
    }

    private fun collectDescendantScopes(rootScope: String): Set<String> {
        val scopes = LinkedHashSet<String>()
        scopes += rootScope
        var expanded = true
        while (expanded) {
            expanded = false
            regionParentScopes.forEach { (childId, parent) ->
                val childScope = regionScopeKey(childId)
                if (parent in scopes && scopes.add(childScope)) {
                    expanded = true
                }
            }
        }
        return scopes
    }

    private fun clearCallbacksForScopeTree(scopeKey: String) {
        val scopes = collectDescendantScopes(scopeKey)
        val it = callbacks.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.scopeKey in scopes) it.remove()
        }
        if (scopes.size > 1) {
            regionParentScopes.entries.removeIf { (childId, _) ->
                val cs = regionScopeKey(childId)
                cs != scopeKey && cs in scopes
            }
        }
    }

    protected open suspend fun prepare() = renderBlock()

    private fun buildRootNode(mobileActive: Boolean): TableBuilder {
        val declaredFillScreen = fillScreen
        val effectiveRootAlign = if (mobileActive) "top" else rootAlign
        val root = UiBuilder.table().align(effectiveRootAlign)
        rootMargin?.let { root.margin(it) }
        rootBackground?.let { root.background(normalizeDrawableBackground(it)) }
        val block = rootContentBlock ?: return root
        val showToggle = showMobileLayoutToggle && layer == MenuV4Layer.MAIN

        if (mobileActive) {
            val outerPane = UiBuilder.pane()
                .id(OUTER_PANE_ID)
                .style("smallPane")
                .align("top")
                .grow()
            val minWidthDefaults = UiBuilder.defaults().minWidth(0f)
            outerPane.add(minWidthDefaults)
            val paneScope = UiContainerScope(this, outerPane, ROOT_SCOPE)
            if (showToggle) {
                val toggleMaxW = if (declaredFillScreen) MenuV4Theme.WIDTH_READ else MenuV4Theme.WIDTH_MODAL
                paneScope.emitMobileLayoutToggleBar(mobileActive = true, maxBarWidth = toggleMaxW)
                paneScope.row()
            }
            paneScope.block()
            root.add(outerPane)
            return root
        }

        val rootScope = UiContainerScope(this, root, ROOT_SCOPE)
        if (showToggle) {
            if (declaredFillScreen) {
                rootScope.emitMobileLayoutToggleBar(mobileActive = false, maxBarWidth = MenuV4Theme.WIDTH_READ)
                rootScope.row()
            } else {
                // 非全屏居中页在标准模式下若高度接近 720p 上限则隐去顶行，避免桌面小窗溢出
                rootScope.condition("height >= 750", align = "right", cell = { growX() }) {
                    emitMobileLayoutToggleBar(mobileActive = false, maxBarWidth = MenuV4Theme.WIDTH_MODAL)
                }
                rootScope.row()
            }
        }
        rootScope.block()
        return root
    }

    /** 下发或整页重建当前分层菜单。 */
    suspend fun send(rebuild: Boolean = true): MenuV4 {
        closed = false
        if (rebuild) {
            callbacks.clear()
            regions.clear()
            regionParentScopes.clear()
            rootContentBlock = null
            actionSeq = 0
            prepare()
        }

        IMenuOpenGuard.checkBlocked(player, title, "", false, allowDuringGuestLock)?.let { reason ->
            if (reason.isNotBlank()) player.sendMessage(reason)
            closed = true
            return this
        }

        val layerId = menuIdFor(layer)
        if (layerId == -1) {
            closed = true
            return this
        }

        val mobileActive = isMobileLayoutActive(player)
        flattenInnerPanes = mobileActive
        val packetFillScreen = fillScreen || mobileActive
        val rootNode = buildRootNode(mobileActive)
        warnIfPacketLarge("send($title)", rootNode)


        // 仅回收本实例及同一玩家同一分层的旧会话，不干扰其他分层叠窗
        val staleTokens = mutableListOf<Long>()
        activeSessions.forEach { (tok, old) ->
            if (old === this || (old.player === player && old.layer == layer)) {
                staleTokens += tok
            }
        }
        staleTokens.forEach { tok ->
            val old = activeSessions.remove(tok) ?: return@forEach
            if (old !== this) {
                old.closed = true
                old.closedSignal?.complete(Unit)
            }
        }

        sessionToken = nextSessionToken()
        activeSessions[sessionToken] = this

        MTMenuBuilder.of(rootNode)
            .id(layerId)
            .token(sessionToken)
            .title(title.ifEmpty { null })
            .hideOnClick(hideOnClick)
            .hideExisting(true)
            .fillScreen(packetFillScreen)
            .show(player)

        return this
    }

    /**
     * 局部热更新指定 region / scrollRegion（调用官方 Call.menuBuilderUpdate，零整窗闪烁）。
     *
     * 可直接复用声明 region 时注册的渲染块，也可传入自定义新渲染块覆盖本次内容。
     */
    fun updateRegion(
        regionId: String,
        overrideContent: (UiContainerScope.() -> Unit)? = null,
    ): Boolean {
        if (closed) return false
        val layerId = menuIdFor(layer)
        if (layerId == -1) return false
        val renderer = overrideContent ?: regions[regionId] ?: return false
        if (overrideContent != null) regions[regionId] = overrideContent

        val scopeKey = regionScopeKey(regionId)
        clearCallbacksForScopeTree(scopeKey)

        val fragment = UiBuilder.table()
        UiContainerScope(this, fragment, scopeKey).renderer()
        warnIfPacketLarge("updateRegion($regionId)", fragment)

        MTMenuBuilder.of(fragment).id(layerId).update(player, regionId)
        return true
    }

    private fun releaseSession() {
        if (sessionToken != 0L) activeSessions.remove(sessionToken, this)
        sessionToken = 0L
    }

    private fun dispatch(result: MenuResult) {
        val actionId = result.result
        if (actionId != null) {
            val entry = callbacks[actionId]
            if (entry != null) {
                if (hideOnClick) {
                    closed = true
                    releaseSession()
                    closedSignal?.complete(Unit)
                }
                val wrapped = MenuV4Result(result)
                script.launch(Dispatchers.game) {
                    try {
                        entry.handler(wrapped)
                    } catch (_: RefreshSignal) {
                        if (!closed) send()
                    } catch (_: CommandInfo.Return) {
                    }
                }
                return
            }
        }

        // 未命中任何按钮或用户点击原版底部返回键 -> 按取消收尾
        if (closed) return
        closed = true
        releaseSession()
        if (layer == MenuV4Layer.MAIN) {
            closeUpperLayers(player)
        }
        script.launch(Dispatchers.game) {
            onCancel()
            closedSignal?.complete(Unit)
        }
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

    suspend fun awaitWithTimeout(timeout: Duration = 180.seconds) {
        if (closed) return
        closedSignal = CompletableDeferred()
        try {
            withTimeoutOrNull(timeout) { closedSignal!!.await() }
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
        if (layer == MenuV4Layer.MAIN) {
            closeUpperLayers(player)
        }
        val layerId = menuIdFor(layer)
        if (layerId != -1) {
            Call.hideMenuBuilder(player.con, layerId)
        }
    }

    /** 抛出刷新信号，由框架重新执行 prepare() 并整页重发。 */
    fun refresh(): Nothing = throw RefreshSignal()

    companion object {
        private const val ROOT_SCOPE = "r"
        private const val OUTER_PANE_ID = "__mv4_mobile_scroll"
        private const val WIRE_WARN_BYTES = 28_000
        private const val MAX_LAYOUT_OVERRIDES = 2048
        private val script = thisContextScript()
        private val tokenSeq = AtomicLong(System.nanoTime() xor 0x4D563400L)
        private val activeSessions = ConcurrentHashMap<Long, MenuV4>()
        private val mobileLayoutOverrides = ConcurrentHashMap<String, MenuV4MobileLayoutMode>()
        private val warnedPlainFontKeys = ConcurrentHashMap.newKeySet<String>()

        fun getMobileLayoutMode(player: Player): MenuV4MobileLayoutMode =
            mobileLayoutOverrides[player.uuid()] ?: MenuV4MobileLayoutMode.AUTO

        fun setMobileLayoutMode(player: Player, mode: MenuV4MobileLayoutMode) {
            val uuid = player.uuid()
            if (mode == MenuV4MobileLayoutMode.AUTO) {
                mobileLayoutOverrides.remove(uuid)
            } else {
                if (mobileLayoutOverrides.size >= MAX_LAYOUT_OVERRIDES) {
                    mobileLayoutOverrides.clear()
                }
                mobileLayoutOverrides[uuid] = mode
            }
        }

        fun isMobileLayoutActive(player: Player): Boolean = when (getMobileLayoutMode(player)) {
            MenuV4MobileLayoutMode.LANDSCAPE -> true
            MenuV4MobileLayoutMode.STANDARD -> false
            MenuV4MobileLayoutMode.AUTO -> player.con?.mobile == true
        }

        fun toggleMobileLayoutMode(player: Player): MenuV4MobileLayoutMode {
            val next = if (isMobileLayoutActive(player)) {
                MenuV4MobileLayoutMode.STANDARD
            } else if (player.con?.mobile == true) {
                MenuV4MobileLayoutMode.AUTO
            } else {
                MenuV4MobileLayoutMode.LANDSCAPE
            }
            setMobileLayoutMode(player, next)
            return next
        }

        internal fun warnPlainFontMarkupOnce(style: String, text: String) {
            val key = "$style:${text.take(40)}"
            if (warnedPlainFontKeys.size < 128 && warnedPlainFontKeys.add(key)) {
                script.logger.warning(
                    "[MenuV4] 样式 '$style' 在客户端关闭了 markupEnabled，已自动剥离内联色标（请改用 color 参数）：${text.take(60)}"
                )
            }
        }

        internal fun regionScopeKey(regionId: String): String = "rg_$regionId"

        private fun nextSessionToken(): Long = tokenSeq.incrementAndGet()

        private fun registerLayerListener(): Int =
            runCatching {
                Menus.registerMenuBuilder { p, result ->
                    val session = activeSessions[result.token] ?: return@registerMenuBuilder
                    if (session.player !== p) return@registerMenuBuilder
                    session.dispatch(result)
                }
            }.getOrDefault(-1)

        private val mainMenuId: Int by lazy { registerLayerListener() }
        private val modalMenuId: Int by lazy { registerLayerListener() }
        private val confirmMenuId: Int by lazy { registerLayerListener() }

        fun menuIdFor(layer: MenuV4Layer): Int = when (layer) {
            MenuV4Layer.MAIN -> mainMenuId
            MenuV4Layer.MODAL -> modalMenuId
            MenuV4Layer.CONFIRM -> confirmMenuId
        }

        /** 估算 NodeBuilder 序列化后的未压缩字节数（客户端解压上限为 32,768B）。 */
        fun estimateWireBytes(node: NodeBuilder<*>): Int {
            val counter = CountingOutputStream()
            return runCatching {
                node.write(Writes(DataOutputStream(counter)))
                counter.count
            }.getOrDefault(-1)
        }

        private fun warnIfPacketLarge(tag: String, node: NodeBuilder<*>) {
            val bytes = estimateWireBytes(node)
            if (bytes > WIRE_WARN_BYTES) {
                script.logger.warning("[MenuV4] $tag 序列化体积 ${bytes}B 接近客户端 32768B 解压上限，请拆分分页或使用 defaults/updateRegion。")
            }
        }

        /** 该玩家当前是否有任意层级的 MenuV4 会话打开。 */
        fun isAnyMenuOpen(player: Player): Boolean =
            activeSessions.values.any { it.player === player && !it.closed }

        /** 获取玩家指定层的当前活动 MenuV4 会话。 */
        fun activeSession(player: Player, layer: MenuV4Layer = MenuV4Layer.MAIN): MenuV4? =
            activeSessions.values.firstOrNull { it.player === player && it.layer == layer && !it.closed }

        private fun closeUpperLayers(player: Player) {
            activeSessions.values.toList()
                .filter { it.player === player && !it.closed && it.layer != MenuV4Layer.MAIN }
                .forEach { it.close() }
        }

        internal fun launchGame(block: suspend () -> Unit) {
            script.launch(Dispatchers.game) { block() }
        }

        /** 关闭玩家全部层级的 MenuV4 会话（玩家离线/抓包收尾必调）。 */
        fun closeAll(player: Player) {
            activeSessions.values.toList()
                .filter { it.player === player && !it.closed }
                .forEach { it.close() }
        }

        /** 便捷入口：创建并打开主界面并等待关闭/超时。 */
        suspend fun open(
            player: Player,
            title: String = "",
            fillScreen: Boolean = true,
            timeout: Duration = 180.seconds,
            layer: MenuV4Layer = MenuV4Layer.MAIN,
            content: suspend MenuV4.() -> Unit,
        ) {
            val m = MenuV4(player, layer = layer) {
                this.title = title
                this.fillScreen = fillScreen
                content()
            }
            m.send().awaitWithTimeout(timeout)
        }

        /** 便捷入口：在当前主界面上方叠加一个居中二级子弹窗（不关闭主界面）。 */
        suspend fun openModal(
            player: Player,
            title: String = "",
            timeout: Duration = 120.seconds,
            layer: MenuV4Layer = MenuV4Layer.MODAL,
            content: suspend MenuV4.() -> Unit,
        ) {
            val m = MenuV4(player, layer = layer) {
                this.title = title
                this.fillScreen = false
                this.rootAlign = "center"
                content()
            }
            m.send().awaitWithTimeout(timeout)
        }

        /** 便捷入口：在顶层弹出轻量二次确认框（自适应窄屏），返回玩家是否确认。 */
        suspend fun confirm(
            player: Player,
            title: String,
            message: String,
            confirmText: String = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认"),
            cancelText: String = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
            confirmIcon: String = "ok",
            width: Float = MenuV4Theme.WIDTH_CONFIRM,
            compactWidth: Float = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
            timeout: Duration = 60.seconds,
        ): Boolean {
            var confirmed = false
            openModal(player, title = title, timeout = timeout, layer = MenuV4Layer.CONFIRM) {
                ui {
                    val confirmAct = action("confirm_ok") {
                        confirmed = true
                        menu.close()
                    }
                    val cancelAct = action("confirm_cancel") {
                        confirmed = false
                        menu.close()
                    }
                    responsiveModal(
                        desktopWidth = width,
                        compactWidth = compactWidth,
                        breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                        margin = 14f,
                    ) {
                        label(message, align = "center", wrap = true, cell = { growX(); padTop(4f); padBottom(14f) })
                        row()
                        table(cell = { growX() }) {
                            defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                            iconTextButton(
                                text = confirmText,
                                icon = confirmIcon,
                                iconSize = 18f,
                                iconGap = 8f,
                                iconColor = MenuV4Theme.SUCCESS,
                                style = "flatBordert",
                                action = confirmAct,
                            )
                            iconTextButton(
                                text = cancelText,
                                icon = "cancel",
                                iconSize = 18f,
                                iconGap = 8f,
                                iconColor = MenuV4Theme.TEXT_SECONDARY,
                                style = "flatBordert",
                                action = cancelAct,
                            )
                        }
                    }
                }
            }
            return confirmed
        }
    }
}
