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
    color: String = MenuV4Theme.ACCENT,
    height: Float = 2f,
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
    val compactMobile = menu.isMobileLayoutActiveNow
    val boxMargin = if (compactMobile) 4f else 6f
    val zoomSize = if (compactMobile) 22f else 28f
    val ctrlHeight = if (compactMobile) MenuV4Theme.FIELD_HEIGHT_LANDSCAPE else MenuV4Theme.FIELD_HEIGHT
    val btnIconSize = if (compactMobile) 19f else 22f
    val resolvedHint = if (compactMobile && hint == "输入关键词搜索（回车提交）...") "输入关键词搜索..." else hint
    table(background = "pane-solid", margin = boxMargin, cell = cell) {
        image("zoom", size = zoomSize, color = "#ffd37f", cell = { padLeft(4f); padRight(6f) })
        field(
            id = fieldId,
            text = value,
            hint = resolvedHint,
            maxLength = maxLength,
            style = "defaultField",
            onEnter = onSubmit,
            cell = { growX(); height(ctrlHeight); padRight(4f) },
        )
        imageButton(
            icon = "zoom",
            style = "clearNonei",
            iconSize = btnIconSize,
            iconColor = MenuV4Theme.TEXT_PRIMARY,
            action = onSubmit,
            cell = { size(ctrlHeight); padLeft(2f) },
        )
        if (onClear != null && value.isNotEmpty()) {
            imageButton(
                icon = "cancel",
                style = "clearNonei",
                iconSize = if (compactMobile) 18f else 20f,
                iconColor = MenuV4Theme.TEXT_SECONDARY,
                action = onClear,
                cell = { size(ctrlHeight); padLeft(2f) },
            )
        }
        if (onFilter != null) {
            imageButton(
                icon = "filter",
                style = if (filterActive) "squareTogglei" else "clearNonei",
                iconSize = if (compactMobile) 19f else 21f,
                iconColor = if (filterActive) MenuV4Theme.ACCENT else MenuV4Theme.TEXT_PRIMARY,
                checked = filterActive,
                action = onFilter,
                cell = { size(ctrlHeight); padLeft(2f) },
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

private val CHIP_COLOR_TAG_REGEX = Regex("\\[[^\\]]*]")

private fun estimatePlainTextWidth(text: String): Float {
    val plain = CHIP_COLOR_TAG_REGEX.replace(text, "")
    var w = 0f
    for (ch in plain) {
        w += when {
            ch.code > 0x7F -> 20f
            ch.isUpperCase() -> 12f
            ch == ' ' -> 6f
            else -> 10f
        }
    }
    return w
}

private fun estimateChipWidth(
    chip: MenuV4Chip,
    effMinW: Float,
    effPadH: Float,
    effPad: Float,
): Float {
    val iconW = if (chip.icon != null) 24f else 0f
    val raw = estimatePlainTextWidth(chip.label) + iconW + effPadH * 2f + effPad * 2f + 10f
    return maxOf(effMinW, raw)
}

/**
 * 原版风单选/多选筛选芯片条（支持自动折行 WrapTable，兼容手机与宽屏；横屏整体滚动模式下自动降级为显式响应式分行避免 Arc ScrollPane 单行拉宽）。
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
    val compactMobile = menu.isMobileLayoutActiveNow
    val effHeight = if (compactMobile) minOf(chipHeight, MenuV4Theme.CHIP_HEIGHT_LANDSCAPE) else chipHeight
    val effPad = if (compactMobile) 2f else 3f
    val effPadV = if (compactMobile) 3f else 4f
    val effPadH = if (compactMobile) 9f else 11f
    val effMinW = if (compactMobile) 64f else 76f
    val actions = chips.map { chip ->
        if (onSelect != null) {
            action("${idPrefix}click_${chip.key}") { res -> onSelect(chip.key, res) }
        } else {
            null
        }
    }

    fun UiContainerScope.emitChipButton(chip: MenuV4Chip, act: MenuV4Action?) {
        val isSelected = chip.key in selectedKeys
        iconTextButton(
            id = "$idPrefix${chip.key}",
            text = chip.label,
            icon = chip.icon,
            iconSize = 18f,
            iconGap = 6f,
            iconColor = if (isSelected) MenuV4Theme.ACCENT else MenuV4Theme.TEXT_SECONDARY,
            style = style,
            padV = effPadV,
            padH = effPadH,
            checked = isSelected,
            group = group,
            action = act,
            cell = { minWidth(effMinW) },
        )
    }

    fun UiContainerScope.emitChunkedChipRows(maxRowWidth: Float) {
        val rows = mutableListOf<MutableList<Pair<MenuV4Chip, MenuV4Action?>>>()
        var currentRow = mutableListOf<Pair<MenuV4Chip, MenuV4Action?>>()
        var currentWidth = 0f
        chips.forEachIndexed { idx, chip ->
            val chipW = estimateChipWidth(chip, effMinW, effPadH, effPad)
            if (currentRow.isNotEmpty() && currentWidth + chipW > maxRowWidth) {
                rows.add(currentRow)
                currentRow = mutableListOf()
                currentWidth = 0f
            }
            currentRow.add(chip to actions[idx])
            currentWidth += chipW
        }
        if (currentRow.isNotEmpty()) rows.add(currentRow)

        table(align = "left", cell = { growX() }) {
            rows.forEachIndexed { rIdx, rowChips ->
                if (rIdx > 0) row()
                table(align = "left", cell = { align("left") }) {
                    defaults { height(effHeight); pad(effPad) }
                    rowChips.forEach { (chip, act) ->
                        emitChipButton(chip, act)
                    }
                }
            }
        }
    }

    table(cell = cell) {
        if (!prefixLabel.isNullOrEmpty()) {
            label(prefixLabel, align = "left", color = "#b0b0b0", cell = { padRight(6f) })
        }
        if (menu.flattenInnerPanes) {
            val prefixW = if (!prefixLabel.isNullOrEmpty()) estimatePlainTextWidth(prefixLabel) + 16f else 0f
            val wideBudget = ((if (menu.fillScreen) 740f else 480f) - prefixW).coerceAtLeast(320f)
            val tabletBudget = (580f - prefixW).coerceAtLeast(300f)
            val narrowBudget = (420f - prefixW).coerceAtLeast(240f)
            table(align = "left", cell = { growX() }) {
                condition("width >= 860", align = "left", cell = { growX() }) {
                    emitChunkedChipRows(wideBudget)
                }
                condition("width < 860", align = "left", cell = { growX() }) {
                    condition("width >= 600", align = "left", cell = { growX() }) {
                        emitChunkedChipRows(tabletBudget)
                    }
                    condition("width < 600", align = "left", cell = { growX() }) {
                        emitChunkedChipRows(narrowBudget)
                    }
                }
            }
        } else {
            wrapGrid(align = "left", cell = { growX() }) {
                defaults { height(effHeight); pad(effPad) }
                chips.forEachIndexed { idx, chip ->
                    emitChipButton(chip, actions[idx])
                }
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

/** 带可选左侧色条的胶囊徽章（供称号、活跃状态、随机形态、稀有度标签复用）。 */
fun UiContainerScope.pillTag(
    text: String,
    bgColor: String = MenuV4Theme.PILL_ACCENT_BG,
    accentBarColor: String? = null,
    padH: Float = 7f,
    padV: Float = 2f,
    cell: UiCellConfig.() -> Unit = { padRight(5f) },
) {
    stack(cell = cell) {
        image("whiteui", scaling = Scaling.stretch, color = bgColor, cell = { fill() })
        table(align = "left") {
            if (accentBarColor != null) {
                image("whiteui", width = 2f, scaling = Scaling.stretch, color = accentBarColor, cell = { fillY() })
            }
            label(text, align = "center", cell = { pad(padV, padH) })
        }
    }
}

/** 顶部带语义色帽的指标展示块（供 B/C 风格资料卡、钱包余额、保底计数、成就进度概览复用）。 */
fun UiContainerScope.kpiTile(
    caption: String,
    valueMarkup: String,
    accentColor: String = MenuV4Theme.ACCENT,
    icon: String? = null,
    iconPlaceholder: String? = null,
    iconColor: String? = null,
    margin: Float = 5f,
    cell: UiCellConfig.() -> Unit = {},
) {
    val effMargin = if (menu.isMobileLayoutActiveNow) minOf(margin, 3f) else margin
    table(cell = cell) {
        image("whiteui", height = 2f, scaling = Scaling.stretch, color = accentColor, cell = { growX(); height(2f) })
        row()
        table(background = MenuV4Theme.SURFACE_INSET, margin = effMargin, cell = { growX() }) {
            table(align = "center") {
                if (icon != null) {
                    val resolved = if (MenuV4Theme.isScaledAtlasSprite(icon)) icon else MenuV4Theme.preferSmallIcon(icon)
                    image(
                        region = resolved,
                        size = if (MenuV4Theme.isScaledAtlasSprite(resolved)) 16f else 18f,
                        placeholder = iconPlaceholder ?: icon,
                        color = iconColor,
                        cell = { padRight(5f); align("center") },
                    )
                }
                label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, caption), align = "center")
            }
            row()
            label(valueMarkup, align = "center", cell = { growX(); padTop(2f) })
        }
    }
}

/**
 * 带左侧强调色条与暗槽图标座的特色入口卡片（面向 B→C / C 玩法消费主入口）。
 *
 * 使用原版 `grayt` 抬升底板 + 左侧 4dp 语义竖条拉开与工具按钮的层级差，避免全块霓虹着色。
 */
fun UiContainerScope.featuredTile(
    title: String,
    subtitle: String? = null,
    accentColor: String = MenuV4Theme.ACCENT,
    icon: String,
    iconPlaceholder: String? = null,
    iconSize: Float = 24f,
    iconColor: String? = null,
    style: String = MenuV4Theme.SURFACE_CARD,
    height: Float = 54f,
    disabled: Boolean = false,
    id: String? = null,
    action: MenuV4Action? = null,
    cell: UiCellConfig.() -> Unit = {},
) {
    val barColor = if (disabled) MenuV4Theme.DIVIDER_SUBTLE else accentColor
    val isAtlas = MenuV4Theme.isScaledAtlasSprite(icon)
    val resolvedIcon = if (isAtlas || iconSize > 22f) icon else MenuV4Theme.preferSmallIcon(icon)
    val drawSize = if (isAtlas) iconSize else if (resolvedIcon.endsWith("Small")) 18f else 28f
    buttonTable(
        style = style,
        margin = 0f,
        disabled = disabled,
        id = id,
        action = action,
        cell = { height(height); cell() },
    ) {
        image(
            region = "whiteui",
            width = 4f,
            height = height,
            scaling = Scaling.stretch,
            color = barColor,
            cell = { fillY() },
        )
        stack(cell = { size(34f); padLeft(9f); padRight(9f); align("center") }) {
            image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
            image(
                region = resolvedIcon,
                size = drawSize,
                placeholder = iconPlaceholder ?: icon,
                scaling = Scaling.fit,
                color = if (disabled) MenuV4Theme.TEXT_MUTED else iconColor,
                cell = { align("center") },
            )
        }
        table(align = "left", cell = { growX(); padRight(8f); align("left") }) {
            label(
                text = if (disabled) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, title) else title,
                align = "left",
                cell = { growX() },
            )
            if (!subtitle.isNullOrBlank()) {
                row()
                label(
                    text = MenuV4Theme.tint(if (disabled) MenuV4Theme.TEXT_MUTED else "#9aa5b6", subtitle),
                    align = "left",
                    cell = { growX(); padTop(1f) },
                )
            }
        }
    }
}

/** 轻量二级导航瓷砖（左 18sp 图标 + 主标题 + 可选右侧短标签），承接主推卡片之下的次级入口。 */
fun UiContainerScope.compactNavTile(
    title: String,
    icon: String? = null,
    iconColor: String? = null,
    trailing: String? = null,
    style: String = "flatBordert",
    height: Float = 40f,
    disabled: Boolean = false,
    id: String? = null,
    action: MenuV4Action? = null,
    cell: UiCellConfig.() -> Unit = {},
) {
    buttonTable(
        style = style,
        margin = 0f,
        disabled = disabled,
        id = id,
        action = action,
        cell = { height(height); cell() },
    ) {
        table(align = "left", cell = { growX(); pad(3f, 12f) }) {
            if (icon != null) {
                image(
                    region = MenuV4Theme.preferSmallIcon(icon),
                    size = 18f,
                    placeholder = icon,
                    scaling = Scaling.fit,
                    color = if (disabled) MenuV4Theme.TEXT_MUTED else (iconColor ?: MenuV4Theme.TEXT_SECONDARY),
                    cell = { padRight(9f); align("center") },
                )
            }
            label(
                text = if (disabled) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, title) else title,
                align = "left",
                cell = { growX() },
            )
            if (!trailing.isNullOrBlank()) {
                label(
                    text = if (disabled) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, MenuV4Theme.stripColorMarkup(trailing)) else trailing,
                    align = "right",
                    cell = { padLeft(6f); align("right") },
                )
            }
        }
    }
}

/** 带左侧 3dp 色标的分组小标题（供 B/C 界面形成轻量节奏锚点）。 */
fun UiContainerScope.accentGroupHeading(
    text: String,
    accentColor: String = MenuV4Theme.ACCENT,
    textColor: String = MenuV4Theme.TEXT_SECONDARY,
    rightHint: String? = null,
    padTop: Float = 7f,
    padBottom: Float = 2f,
    cell: UiCellConfig.() -> Unit = {},
) {
    table(align = "left", cell = { growX(); padTop(padTop); padBottom(padBottom); padLeft(2f); padRight(2f); cell() }) {
        image("whiteui", width = 3f, height = 14f, scaling = Scaling.stretch, color = accentColor, cell = { width(3f); height(14f); padRight(7f); align("center") })
        label(text = text, align = "left", color = textColor, cell = { growX() })
        if (!rightHint.isNullOrBlank()) {
            label(text = rightHint, align = "right", color = MenuV4Theme.TEXT_MUTED, cell = { padLeft(8f) })
        }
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
    val compactMobile = menu.isMobileLayoutActiveNow
    val barH = if (compactMobile) MenuV4Theme.PAGER_HEIGHT_LANDSCAPE else 42f
    val btnPad = if (compactMobile) 2f else 3f
    val btnPadH = if (compactMobile) 10f else 14f
    val btnMinW = if (compactMobile) 102f else 116f
    val centerMinW = if (compactMobile) 110f else 130f
    table(cell = cell) {
        defaults { height(barH); pad(btnPad) }
        iconTextButton(
            text = "上一页",
            icon = "left",
            iconRight = false,
            iconSize = 18f,
            iconGap = 7f,
            style = "flatBordert",
            padV = 4f,
            padH = btnPadH,
            disabled = safePage <= 1,
            action = onPrev,
            cell = { minWidth(btnMinW) },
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
                cell = { growX(); minWidth(centerMinW) },
            )
        } else {
            label(centerLabel, align = "center", cell = { growX(); minWidth(centerMinW) })
        }
        iconTextButton(
            text = "下一页",
            icon = "right",
            iconRight = true,
            iconSize = 18f,
            iconGap = 7f,
            style = "flatBordert",
            padV = 4f,
            padH = btnPadH,
            disabled = safePage >= safeTotal,
            action = onNext,
            cell = { minWidth(btnMinW) },
        )
    }
}

/** 与现有 MenuNav 跨菜单导航栈衔接的“返回上一页”按钮（底部兼容用法，优先推荐顶部 [breadcrumbBar]）。 */
fun UiContainerScope.navBackButton(
    style: String = "flatBordert",
    cell: UiCellConfig.() -> Unit = { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); minWidth(140f) },
) {
    val peek = MenuNav.peek(player) ?: return
    val label = peek.label.ifBlank { "返回上一页" }
    button(label, icon = "leftSmall", style = style, cell = cell) {
        val target = MenuNav.take(player)
        menu.close()
        if (target != null) {
            MenuV4.launchGame {
                runCatching { target.action() }
            }
        }
    }
}

/**
 * 顶部紧凑面包屑返回条（替代底部与原版 "@back" 重叠的双返回栏）。
 *
 * 仅当玩家是从上游菜单跳转进入（MenuNav 非空）时才渲染；直接敲指令打开时不占用任何纵向高度。
 */
fun UiContainerScope.breadcrumbBar(
    currentTitle: String,
    rightContent: (UiContainerScope.() -> Unit)? = null,
    cell: UiCellConfig.() -> Unit = { growX(); padBottom(4f) },
) {
    val trail = MenuNav.trail(player)
    if (trail.isEmpty() && rightContent == null) return
    val backTarget = MenuNav.peek(player)
    table(cell = cell) {
        if (backTarget != null) {
            val backLabel = backTarget.label.ifBlank { "上一页" }
            val backAct = action("nav_breadcrumb_back") {
                val target = MenuNav.take(player)
                menu.close()
                if (target != null) {
                    MenuV4.launchGame {
                        runCatching { target.action() }
                    }
                }
            }
            val compactMobile = menu.isMobileLayoutActiveNow
            iconTextButton(
                text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, backLabel),
                icon = "leftSmall",
                iconSize = 18f,
                iconGap = 6f,
                iconColor = MenuV4Theme.ACCENT_SOFT,
                style = "flatBordert",
                padV = if (compactMobile) 3f else 4f,
                padH = 10f,
                action = backAct,
                cell = { height(if (compactMobile) 32f else 36f); padRight(8f); minWidth(96f) },
            )
            val pathText = buildString {
                val cleanTrail = trail.map { MenuV4Theme.stripColorMarkup(it).removePrefix("返回").trim().ifEmpty { "上级" } }
                val visible = if (cleanTrail.size > 2) listOf("…") + cleanTrail.takeLast(2) else cleanTrail
                visible.forEach { seg ->
                    append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, seg))
                    append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, " / "))
                }
                append(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, MenuV4Theme.stripColorMarkup(currentTitle)))
            }
            label(pathText, align = "left", wrap = false, cell = { growX() })
        } else {
            space(growX = true)
        }
        if (rightContent != null) {
            table(align = "right", cell = { padLeft(8f) }) {
                rightContent()
            }
        }
    }
}

/**
 * 适用于 ScrollPane 内部的真多行响应式网格（规避 Arc WrapTable 在未禁用横向滚动的 ScrollPane 中退化为单行横滑带的缺陷）。
 *
 * 按客户端逻辑宽（sceneWidth / Scl.scl(1f)）切换固定列数并用显式 row() 折行，末行不足自动补 space 保持左对齐列宽一致。
 * 调用方应在外部预先为条目注册具名 action(...) 句柄，供多断点分支安全复用。
 */
data class GridTier(
    val minWidth: Int,
    val columns: Int,
    val itemWidth: Float,
    val pad: Float = 4f,
)

fun <T> UiContainerScope.responsiveGrid(
    items: List<T>,
    tiers: List<GridTier>,
    renderItem: UiContainerScope.(item: T, tier: GridTier) -> Unit,
) {
    val ordered = tiers.sortedByDescending { it.minWidth }
    if (ordered.isEmpty() || items.isEmpty()) return

    fun UiContainerScope.emitRows(tier: GridTier) {
        val cols = tier.columns.coerceAtLeast(1)
        table(align = "top", cell = { align("top"); padTop(2f) }) {
            items.forEachIndexed { idx, item ->
                if (idx > 0 && idx % cols == 0) row()
                table(cell = { width(tier.itemWidth); pad(tier.pad); align("top") }) {
                    defaults { minWidth(0f); maxWidth(tier.itemWidth) }
                    renderItem(item, tier)
                }
            }
            val rem = items.size % cols
            if (rem != 0 && items.size > cols) {
                repeat(cols - rem) {
                    space(width = tier.itemWidth, cell = { pad(tier.pad) })
                }
            }
        }
    }

    fun UiContainerScope.emitBranch(index: Int) {
        val tier = ordered[index]
        if (index == ordered.lastIndex) {
            emitRows(tier)
            return
        }
        condition("width >= ${tier.minWidth}", align = "top", cell = { align("top") }) {
            emitRows(tier)
        }
        condition("width < ${tier.minWidth}", align = "top", cell = { align("top") }) {
            emitBranch(index + 1)
        }
    }

    emitBranch(0)
}

/**
 * 适用于 ScrollPane 内部的单列响应式定宽容器。
 *
 * 规避 Arc ScrollPane 未禁用横向滚动时，内部仅写 growX() 的长文案/按钮按单行 prefWidth 无限撑宽，
 * 在高 DPI 窄屏手机（如逻辑宽 480dp）上发生意外左右滚动与裁切的问题。
 * 调用方应为内部按钮使用具名 action("stable_id") 句柄，供多断点分支安全共享。
 */
fun UiContainerScope.responsiveListColumn(
    desktopWidth: Float = 780f,
    mediumWidth: Float? = 590f,
    compactWidth: Float = 420f,
    desktopBp: Int = 840,
    mediumBp: Int = 640,
    padTop: Float = 2f,
    content: UiContainerScope.(colWidth: Float) -> Unit,
) {
    val safeCompact = compactWidth.coerceAtMost(desktopWidth)
    val safeMedium = mediumWidth?.coerceIn(safeCompact, desktopWidth)
    condition("width >= $desktopBp", align = "top", cell = { align("top") }) {
        table(align = "top", cell = { width(desktopWidth); align("top"); padTop(padTop) }) {
            defaults { minWidth(0f); maxWidth(desktopWidth) }
            content(desktopWidth)
        }
    }
    if (safeMedium != null && desktopBp > mediumBp) {
        condition("width < $desktopBp", align = "top", cell = { align("top") }) {
            condition("width >= $mediumBp", align = "top", cell = { align("top") }) {
                table(align = "top", cell = { width(safeMedium); align("top"); padTop(padTop) }) {
                    defaults { minWidth(0f); maxWidth(safeMedium) }
                    content(safeMedium)
                }
            }
            condition("width < $mediumBp", align = "top", cell = { align("top") }) {
                table(align = "top", cell = { width(safeCompact); align("top"); padTop(padTop) }) {
                    defaults { minWidth(0f); maxWidth(safeCompact) }
                    content(safeCompact)
                }
            }
        }
    } else {
        condition("width < $desktopBp", align = "top", cell = { align("top") }) {
            table(align = "top", cell = { width(safeCompact); align("top"); padTop(padTop) }) {
                defaults { minWidth(0f); maxWidth(safeCompact) }
                content(safeCompact)
            }
        }
    }
}

/** 响应式居中弹窗容器（供 MenuV4.openModal / CONFIRM 层使用）。
 *
 * 利用客户端本地求值的 condition 在桌面宽与高 DPI 窄屏手机宽之间切换，
 * 避免 fillScreen = false 时因写死宽度在逻辑宽 < 540dp 的设备上横向越界。
 * 注意：内部回调请优先使用提前声明的具名 action(...) 句柄，供两个条件分支安全共享。
 */
fun UiContainerScope.responsiveModal(
    desktopWidth: Float = MenuV4Theme.WIDTH_MODAL,
    compactWidth: Float = MenuV4Theme.WIDTH_MODAL_COMPACT,
    breakpoint: Int = MenuV4Theme.BP_COMPACT_MODAL,
    background: String? = MenuV4Theme.SURFACE_TOOLBAR,
    margin: Float = 12f,
    content: UiContainerScope.() -> Unit,
) {
    val safeCompact = compactWidth.coerceAtMost(desktopWidth)
    val compactMargin = if (margin <= 0f) null else (margin - 2f).coerceAtLeast(8f)
    val wideMargin = if (margin <= 0f) null else margin
    val wideInner = (desktopWidth - (wideMargin ?: 0f) * 2f).coerceAtLeast(120f)
    val compactInner = (safeCompact - (compactMargin ?: 0f) * 2f).coerceAtLeast(120f)
    condition("width >= $breakpoint", align = "center", cell = { align("center") }) {
        table(background = background, margin = wideMargin, cell = { width(desktopWidth); pad(4f) }) {
            defaults { minWidth(0f); maxWidth(wideInner) }
            content()
        }
    }
    condition("width < $breakpoint", align = "center", cell = { align("center") }) {
        table(background = background, margin = compactMargin, cell = { width(safeCompact); pad(4f) }) {
            defaults { minWidth(0f); maxWidth(compactInner) }
            content()
        }
    }
}

/**
 * 独立成行的舒展操作项（面向玩家信息面板、账号、设置、列表等中轻量界面）。
 *
 * 刻意保持充足行高与左右留白、清晰单行主标签与可选弱化说明/右侧状态，避免窄格硬塞多列。
 */
fun UiContainerScope.actionRow(
    title: String,
    subtitle: String? = null,
    icon: String? = null,
    iconColor: String? = null,
    trailing: String? = null,
    style: String = "flatBordert",
    minHeight: Float = MenuV4Theme.ROW_HEIGHT,
    disabled: Boolean = false,
    action: MenuV4Action? = null,
    onClick: (suspend (MenuV4Result) -> Unit)? = null,
    cell: UiCellConfig.() -> Unit = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
) {
    val compactMobile = menu.isMobileLayoutActiveNow
    val effMargin = if (compactMobile) 8f else 10f
    val effMinHeight = if (compactMobile) minOf(minHeight, MenuV4Theme.ROW_HEIGHT_LANDSCAPE) else minHeight
    buttonTable(
        style = style,
        margin = effMargin,
        disabled = disabled,
        action = action,
        onClick = onClick,
        cell = { growX(); minHeight(effMinHeight); cell() },
    ) {
        if (icon != null) {
            val smallIcon = MenuV4Theme.preferSmallIcon(icon)
            image(
                region = smallIcon,
                size = 20f,
                placeholder = icon,
                color = iconColor,
                cell = { padLeft(2f); padRight(10f); align("center") },
            )
        }
        table(align = "left", cell = { growX(); align("left") }) {
            label(title, align = "left", wrap = true, cell = { growX() })
            if (!subtitle.isNullOrBlank()) {
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, subtitle),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padTop(2f) },
                )
            }
        }
        if (!trailing.isNullOrBlank()) {
            label(trailing, align = "right", cell = { padLeft(10f); align("right") })
        }
    }
}

/** 安静的分组小标题：依靠上方留白与克制文字层级分隔区块，不堆砌过多分割线。 */
fun UiContainerScope.groupHeading(
    text: String,
    color: String = MenuV4Theme.TEXT_SECONDARY,
    padTop: Float = MenuV4Theme.SECTION_GAP,
    padBottom: Float = 4f,
    cell: UiCellConfig.() -> Unit = {},
) {
    label(
        text = text,
        align = "left",
        color = color,
        cell = { growX(); padTop(padTop); padBottom(padBottom); padLeft(2f); cell() },
    )
}

/** 克制的居中空状态视图，可选附带一键重置或恢复操作按钮。 */
fun UiContainerScope.emptyState(
    message: String,
    icon: String = "infoCircle",
    actionText: String? = null,
    onAction: MenuV4Action? = null,
    cell: UiCellConfig.() -> Unit = { growX(); pad(12f) },
) {
    val compactMobile = menu.isMobileLayoutActiveNow
    val effMargin = if (compactMobile) 12f else 18f
    val effIconSize = if (compactMobile) 28f else 34f
    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = effMargin, cell = cell) {
        image(icon, size = effIconSize, color = MenuV4Theme.TEXT_MUTED, cell = { padBottom(if (compactMobile) 6f else 8f) })
        row()
        label(message, align = "center", wrap = true, cell = { growX() })
        if (!actionText.isNullOrBlank() && onAction != null) {
            row()
            button(
                text = actionText,
                icon = "refreshSmall",
                style = "flatBordert",
                action = onAction,
                cell = { height(MenuV4Theme.ROW_HEIGHT_COMPACT); minWidth(136f); padTop(10f) },
            )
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
