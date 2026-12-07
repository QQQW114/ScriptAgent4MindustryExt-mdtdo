@file:Suppress("unused")

package coreMindustry.lib

import arc.util.Scaling
import mindustry.gen.Call
import mindustry.gen.Player
import kotlin.math.roundToInt

/**
 * MenuV4 原版风高频复合组件库与辅助原版 UI 通道封装。
 *
 * 所有组件均基于原版 UiBuilder 节点与 Styles 构建，零 Mod 依赖，兼容原版与 MindustryX 双端。
 */

/** 原版风格水平分割线 / 强调色条（默认使用 Mindustry 官方金黄强调色 #ffd37f）。 */
fun UiContainerScope.divider(
    color: String = "#ffd37f",
    height: Float = 3f,
    padV: Float = 4f,
    cell: UiCellConfig.() -> Unit = {},
) {
    image(
        region = "whiteui",
        height = height,
        scaling = Scaling.stretch,
        color = color,
        cell = {
            growX()
            padTop(padV)
            padBottom(padV)
            cell()
        },
    )
}

/**
 * 原版 MapListDialog / DatabaseDialog 风格单行搜索栏。
 *
 * 结构：[放大镜图标] [回填 TextField (growX + 回车即搜)] [搜索图标键] [可选清空键] [可选筛选键]
 */
fun UiContainerScope.searchBar(
    fieldId: String,
    value: String = "",
    hint: String = "输入关键词搜索（回车提交）...",
    maxLength: Int = 48,
    onSubmit: MenuV4Action,
    onClear: MenuV4Action? = null,
    onFilter: MenuV4Action? = null,
    filterActive: Boolean = false,
    extraRight: (UiContainerScope.() -> Unit)? = null,
    cell: UiCellConfig.() -> Unit = { growX(); padBottom(4f) },
) {
    table(background = "pane-solid", margin = 6f, cell = cell) {
        image("zoom", size = 28f, color = "#ffd37f", cell = { padLeft(4f); padRight(6f) })
        field(
            id = fieldId,
            text = value,
            hint = hint,
            maxLength = maxLength,
            style = "defaultField",
            onEnter = onSubmit,
            cell = { growX(); height(42f); padRight(4f) },
        )
        imageButton(
            icon = "zoom",
            style = "clearNonei",
            action = onSubmit,
            cell = { size(42f); padLeft(2f) },
        )
        if (onClear != null && value.isNotEmpty()) {
            imageButton(
                icon = "cancel",
                style = "clearNonei",
                action = onClear,
                cell = { size(42f); padLeft(2f) },
            )
        }
        if (onFilter != null) {
            imageButton(
                icon = "filter",
                style = if (filterActive) "squareTogglei" else "clearNonei",
                checked = filterActive,
                action = onFilter,
                cell = { size(42f); padLeft(2f) },
            )
        }
        if (extraRight != null) {
            extraRight()
        }
    }
}

/**
 * 原版风筛选芯片条目定义。
 *
 * @param key 唯一键值（同时用于生成控件 ID：`prefix + key`）
 * @param label 显示文案
 * @param icon 可选原版图标名
 */
data class MenuV4Chip(
    val key: String,
    val label: String,
    val icon: String? = null,
)

/**
 * 原版风单选/多选筛选芯片条（支持自动折行 WrapTable，兼容手机与宽屏）。
 *
 * - 当 onSelect != null 时：点击芯片立即触发服务端回调（推荐配合 menu.updateRegion 做零闪烁筛选）。
 * - 当 onSelect == null 时：纯客户端零延迟 Toggle 芯片（点击仅改选中态，随表单/搜索提交通过 MenuV4Result.bool("${idPrefix}${key}") 读取）。
 */
fun UiContainerScope.filterChipBar(
    chips: List<MenuV4Chip>,
    selectedKeys: Set<String>,
    group: String? = null,
    idPrefix: String = "chip_",
    style: String = "flatTogglet",
    chipHeight: Float = 38f,
    prefixLabel: String? = null,
    onSelect: (suspend (String, MenuV4Result) -> Unit)? = null,
    cell: UiCellConfig.() -> Unit = { growX(); padBottom(4f) },
) {
    table(cell = cell) {
        if (!prefixLabel.isNullOrEmpty()) {
            label(prefixLabel, align = "left", color = "#b0b0b0", cell = { padRight(6f) })
        }
        wrapGrid(align = "left", cell = { growX() }) {
            defaults { height(chipHeight); pad(3f) }
            chips.forEach { chip ->
                val isSelected = chip.key in selectedKeys
                val act = if (onSelect != null) {
                    action("${idPrefix}click_${chip.key}") { res -> onSelect(chip.key, res) }
                } else {
                    null
                }
                toggleButton(
                    id = "$idPrefix${chip.key}",
                    text = chip.label,
                    checked = isSelected,
                    icon = chip.icon,
                    style = style,
                    group = group,
                    action = act,
                    cell = { padLeft(10f); padRight(10f); minWidth(78f) },
                )
            }
        }
    }
}

/**
 * 原版风叠层进度条（基于 Stack + whiteui 染色条 + outlineLabel）。
 *
 * 注意：barWidth 为总逻辑宽，填充条宽按 ratio * barWidth 精确计算，客户端与预览器表现一致。
 */
fun UiContainerScope.progressBar(
    ratio: Float,
    text: String,
    barWidth: Float = 260f,
    height: Float = 26f,
    barColor: String = "#ffd37f",
    bgColor: String = "#18181eee",
    cell: UiCellConfig.() -> Unit = {},
) {
    val clamped = ratio.coerceIn(0f, 1f)
    val fillW = (barWidth * clamped).roundToInt().toFloat()
    stack(cell = { width(barWidth); height(height); cell() }) {
        image("whiteui", width = barWidth, height = height, scaling = Scaling.stretch, color = bgColor)
        table(align = "left") {
            if (fillW >= 1f) {
                image("whiteui", width = fillW, height = height, scaling = Scaling.stretch, color = barColor)
            }
            if (barWidth - fillW >= 1f) {
                space(width = (barWidth - fillW).coerceAtLeast(0f), height = height)
            }
        }
        label(text, style = "outlineLabel", align = "center")
    }
}

/** 紧凑信息徽章标签（Stack + 半透底板 + 文本）。 */
fun UiContainerScope.badge(
    text: String,
    bgColor: String = "#252530dd",
    cell: UiCellConfig.() -> Unit = { pad(2f) },
) {
    stack(cell = cell) {
        image("whiteui", scaling = Scaling.stretch, color = bgColor, cell = { fill() })
        label(text, align = "center", cell = { pad(3f, 8f) })
    }
}

/** 顶栏区块头（左侧标题 + 中间弹性弹簧 + 可选右侧信息/操作）。 */
fun UiContainerScope.sectionHeader(
    title: String,
    subtitle: String? = null,
    style: String = "defaultLabel",
    rightContent: (UiContainerScope.() -> Unit)? = null,
    cell: UiCellConfig.() -> Unit = { growX(); padTop(2f); padBottom(2f) },
) {
    table(cell = cell) {
        table(align = "left", cell = { growX() }) {
            label(title, style = style, align = "left", wrap = true, cell = { growX() })
            if (!subtitle.isNullOrBlank()) {
                row()
                label(subtitle, align = "left", wrap = true, color = "#b8b8c0", cell = { growX(); padTop(2f) })
            }
        }
        if (rightContent != null) {
            table(align = "right", cell = { padLeft(8f) }) {
                rightContent()
            }
        }
    }
}

/**
 * 原版风分页栏：边界自动 disabled 置灰，避免出现点不动却像可点的假按钮。
 */
fun UiContainerScope.pagerBar(
    page: Int,
    totalPages: Int,
    onPrev: MenuV4Action,
    onNext: MenuV4Action,
    onJump: MenuV4Action? = null,
    extraText: String? = null,
    cell: UiCellConfig.() -> Unit = { growX(); padTop(6f) },
) {
    val safeTotal = totalPages.coerceAtLeast(1)
    val safePage = page.coerceIn(1, safeTotal)
    table(cell = cell) {
        defaults { height(42f); pad(3f) }
        button(
            text = "上一页",
            icon = "left",
            style = "flatBordert",
            disabled = safePage <= 1,
            action = onPrev,
            cell = { minWidth(116f) },
        )
        val centerLabel = buildString {
            append("[white]第 [accent]").append(safePage).append("[] / ").append(safeTotal).append(" 页")
            if (!extraText.isNullOrBlank()) append("  [lightgray]").append(extraText)
        }
        if (onJump != null && safeTotal > 1) {
            button(
                text = centerLabel,
                style = "cleart",
                action = onJump,
                cell = { growX(); minWidth(130f) },
            )
        } else {
            label(centerLabel, align = "center", cell = { growX(); minWidth(130f) })
        }
        button(
            text = "下一页",
            icon = "right",
            style = "flatBordert",
            disabled = safePage >= safeTotal,
            action = onNext,
            cell = { minWidth(116f) },
        )
    }
}

/** 与现有 MenuNav 跨菜单导航体系无缝衔接的“返回上一页”按钮。 */
fun UiContainerScope.navBackButton(
    style: String = "flatBordert",
    cell: UiCellConfig.() -> Unit = { height(42f); pad(3f); minWidth(140f) },
) {
    val peek = MenuNav.peek(player) ?: return
    val label = peek.label.ifBlank { "返回上一页" }
    button(label, icon = "left", style = style, cell = cell) {
        val target = MenuNav.take(player)
        menu.close()
        if (target != null) {
            MenuV4.launchGame {
                runCatching { target.action() }
            }
        }
    }
}

/** 轻量原版辅助 UI 通道：Toast、剪贴板、外链跳转。 */
object MenuV4Toast {
    fun info(player: Player, message: String, duration: Float = 3f) {
        val con = player.con ?: return
        Call.infoToast(con, message, duration)
    }

    fun warn(player: Player, iconChar: Char, text: String) {
        val con = player.con ?: return
        Call.warningToast(con, iconChar.code, text)
    }

    fun copy(player: Player, text: String) {
        val con = player.con ?: return
        Call.copyToClipboard(con, text)
    }

    fun openUri(player: Player, url: String) {
        val con = player.con ?: return
        Call.openURI(con, url)
    }
}

/** 轻量原版 HUD 悬浮卡片通道（支持按 ID 原地刷新不堆叠）。 */
object MenuV4Hud {
    fun popup(
        player: Player,
        id: String,
        message: String,
        duration: Float = 4f,
        align: Int = arc.util.Align.top,
        top: Int = 60,
        left: Int = 0,
        bottom: Int = 0,
        right: Int = 0,
        reliable: Boolean = true,
    ) {
        val con = player.con ?: return
        if (reliable) {
            Call.infoPopupReliable(con, message, id, duration, align, top, left, bottom, right)
        } else {
            Call.infoPopup(con, message, id, duration, align, top, left, bottom, right)
        }
    }
}
