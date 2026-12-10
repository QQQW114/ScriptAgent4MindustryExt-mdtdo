@file:Suppress("unused")

package coreMindustry.lib

/**
 * MenuV4 统一语义视觉与人体工学常量。
 *
 * 原则：
 * 1. 遵循 Mindustry 原生深炭灰 + 金黄强调（#ffd37f）工业语言，克制用色；
 * 2. 逻辑尺寸直接交由客户端 Arc Cell / Table 的 Scl.scl() 缩放，不做服务端倍率叠乘；
 * 3. 动作列表/详情面板优先独立成行与充足触控高（ROW_HEIGHT = 48..50），避免 V3 式过度拥挤。
 */
object MenuV4Theme {
    // 语义色板（hex 形式，兼容内联 [#rrggbb] 与 Cell.color("#rrggbb")）
    const val ACCENT = "#ffd37f"
    const val ACCENT_SOFT = "#ffe2a8"
    const val TEXT_PRIMARY = "#f2f4f8"
    const val TEXT_SECONDARY = "#b6beca"
    const val TEXT_MUTED = "#7e8796"
    const val SUCCESS = "#38d667"
    const val INFO = "#5ec8f2"
    const val WARNING = "#f6b73c"
    const val DANGER = "#e55454"
    const val EPIC = "#b388ff"

    // 表面与分割线
    const val SURFACE_TOOLBAR = "pane-solid"
    const val SURFACE_PANEL = "pane"
    /** ButtonStyle / TextButtonStyle 样式名，仅用于 button / buttonTable / featuredTile 的 style 参数，不可传给 table(background = ...)。 */
    const val SURFACE_CARD = "grayt"
    /** Table / region 卡片容器专用的 Drawable 背景，避免误将 ButtonStyle("grayt") 传给 background 导致缺失贴图。 */
    const val SURFACE_CARD_BG = "flat-down-base"
    const val SURFACE_INSET = "flat-down-base"
    const val DIVIDER_SUBTLE = "#3a414d"
    const val BADGE_BG = "#222834dd"
    const val BAR_BG = "#161b24ee"
    const val SURFACE_HERO = "#1a202cee"
    const val SURFACE_SOCKET = "#10141cd8"
    const val SURFACE_ALERT_BG = "#381c1ccc"
    const val PILL_ACCENT_BG = "#332916e0"
    const val PILL_INFO_BG = "#152936e0"
    const val PILL_EPIC_BG = "#281d38e0"
    const val PILL_MUTED_BG = "#202530dd"

    // 按页面地位分层的推荐内容版心上限（逻辑像素 dp，由客户端 Scl.scl 缩放）
    const val WIDTH_WIDE = 1120f
    const val WIDTH_GRID = 960f
    const val WIDTH_READ = 820f
    const val WIDTH_SHEET = 560f
    const val WIDTH_MODAL = 540f
    const val WIDTH_MODAL_COMPACT = 420f
    const val WIDTH_CONFIRM = 460f
    const val WIDTH_CONFIRM_COMPACT = 390f

    // 响应式断点（对应 UiTreeBuilder.evalCondition 的 width/height = sceneDim / Scl.scl(1f)）
    const val BP_WIDE = 1120
    const val BP_COMPACT_MODAL = 560
    const val BP_COMPACT_CONFIRM = 480
    const val BP_NARROW_PHONE = 640
    const val BP_SHORT_SCREEN = 640

    // 舒展触控尺寸与留白节奏
    const val ROW_HEIGHT = 50f
    const val ROW_HEIGHT_ACTION = 48f
    const val ROW_HEIGHT_COMPACT = 42f
    const val CHIP_HEIGHT = 36f
    const val FIELD_HEIGHT = 42f
    const val ROW_GAP = 6f
    const val SECTION_GAP = 10f

    // 手机横屏紧凑模式尺寸（保持舒适可点区域的同时回收纵向冗余）
    const val ROW_HEIGHT_LANDSCAPE = 44f
    const val CHIP_HEIGHT_LANDSCAPE = 34f
    const val FIELD_HEIGHT_LANDSCAPE = 38f
    const val PAGER_HEIGHT_LANDSCAPE = 36f

    private val COLOR_MARKUP_REGEX = Regex("\\[(?:#[0-9a-fA-F]{2,8}|[a-zA-Z][a-zA-Z0-9_]{0,23}|)]")

    /**
     * Mindustry 客户端仅对 Fonts.def (defaultLabel) 与 Fonts.outline (outlineLabel) 开启 markupEnabled。
     * monoLabel (Fonts.monospace) 与 techLabel (Fonts.tech) 传入内联色标会原样输出字面量。
     */
    fun isPlainFontStyle(style: String?): Boolean =
        style == "monoLabel" || style == "techLabel"

    /** 检测文本中是否包含会被当作颜色标签书写的方括号片段（忽略转义 "[["）。 */
    fun containsColorMarkup(raw: String): Boolean =
        COLOR_MARKUP_REGEX.containsMatchIn(raw.replace("[[", ""))

    /** 剥离内联颜色标签并还原转义方括号，供纯色字体与长度估算复用。 */
    fun stripColorMarkup(raw: String): String =
        COLOR_MARKUP_REGEX.replace(raw.replace("[[", "\u0000"), "").replace('\u0000', '[')

    /** 生成内联颜色前缀片段，例如 tint(MenuV4Theme.INFO, "在线") -> "[#5ec8f2]在线[]"。 */
    fun tint(hex: String, text: String): String = "[$hex]$text[]"

    /**
     * 为图文混排按钮优先选用原版 Icon.*Small（18sp，与正文字高一致），
     * 规避标准 30sp Icon 在小按钮中忽略 cell.size() 并压住右侧文字的原版绘制行为。
     * 搭配 placeholder = 原始名 使用，非 UI 精灵会自动无损回退。
     */
    fun preferSmallIcon(icon: String): String =
        if (icon.endsWith("Small") || icon.startsWith("net-") || icon.startsWith("dp-")) icon else "${icon}Small"

    /** 按 MDT 信任等级返回统一的阶梯强调色（供个人中心、排行榜、称号等 B/C 风格界面共用）。 */
    fun trustTierColor(levelCode: String): String {
        val norm = stripColorMarkup(levelCode).trim().lowercase()
        return when {
            norm.startsWith("4") || "admin" in norm -> ACCENT
            norm.startsWith("3++") -> WARNING
            norm.startsWith("3") -> EPIC
            norm.startsWith("2") -> SUCCESS
            norm.startsWith("1") -> INFO
            else -> "#8c96a6"
        }
    }

    /** 原版图集全彩精灵键辅助（客户端零额外下载，搭配 placeholder 兼容异常/模组内容）。 */
    fun unitSprite(name: String): String = "unit-$name-full"
    fun itemSprite(name: String): String = "item-$name"
    fun statusSprite(name: String): String = "status-$name-ui"
    fun blockSprite(name: String): String = "block-$name-full"

    /** 是否属于按 cell.size() 真实缩放的原版内容图集精灵（区别于固定字高绘制的 Icon.icons）。 */
    fun isScaledAtlasSprite(region: String): Boolean =
        region.startsWith("unit-") || region.startsWith("item-") ||
            region.startsWith("status-") || region.startsWith("block-") ||
            region.startsWith("liquid-") || region.startsWith("net-") || region.startsWith("dp-")
}
