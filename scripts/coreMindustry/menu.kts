@file:Depends("coreMindustry/utilTextInput", "帮助菜单搜索输入")

package coreMindustry

import coreLibrary.lib.MdtDeploymentRole

import arc.util.Scaling
import coreLibrary.lib.CommandContext
import coreLibrary.lib.CommandInfo
import coreLibrary.lib.Commands
import coreLibrary.lib.Commands.Hidden
import coreLibrary.lib.util.calPage
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4MobileLayoutMode
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.searchBar
import kotlin.time.Duration.Companion.seconds


listen<EventType.MenuOptionChooseEvent> {
    MenuChooseEvent(it.player, it.menuId, it.option).launchEmit(coroutineContext + Dispatchers.game) { e ->
        if (!e.received && it.menuId < 0)
            Call.hideFollowUpMenu(e.player.con, e.menuId)
    }
}

listen<EventType.PlayerLeave> {
    MenuV4.closeAll(it.player)
    MenuV4Textures.onPlayerLeave(it.player)
}

suspend fun <T : Any> sendMenuBuilder(
    player: Player,
    timeoutMillis: Int,
    title: String,
    msg: String,
    builder: suspend MutableList<List<Pair<String, suspend () -> T>>>.() -> Unit
): T? {
    return MenuBuilder<T> {
        this.title = title
        this.msg = msg
        buildList { builder() }.forEachIndexed { i, l ->
            if (i != 0) newRow()
            l.forEach { option(it.first, it.second) }
        }
    }.sendTo(player, timeoutMillis)
}

// .kts 脚本顶层会被编译到脚本类中，不能使用顶层 const val。
private val HELP_PAGE_SIZE = 5
private val HELP_TAB_PLAYER = 0
private val HELP_TAB_VOTE = 1
private val HELP_TAB_ADMIN = 2
private val HELP_TAB_OTHER = 3
private val HELP_TAB_ALL = 4
private val HELP_TAB_SEARCH = 5
private val HELP_COMMAND_PAGE_CACHE_TTL_MILLIS = 10_000L
private val HELP_OPEN_THROTTLE_MILLIS = 500L
private val helpTextInput = contextScript<coreMindustry.UtilTextInput>()
// 只移除 Mindustry 颜色/样式标记，不能把 `[status]`、`[波数]` 这类指令参数也删掉。
private val helpMarkupRegex = Regex(
    "\\[(?:|#[0-9a-fA-F]{6,8}|black|white|lightgray|light_gray|gray|grey|darkgray|dark_gray|blue|navy|royal|slate|sky|cyan|teal|green|acid|lime|forest|olive|yellow|gold|goldenrod|orange|brown|tan|brick|red|scarlet|crimson|coral|salmon|pink|magenta|purple|violet|maroon|accent|stat|heal|ammo|boost|shield|health|logic|power|placing|removing|invalid|unlaunched|highlight)]",
    RegexOption.IGNORE_CASE,
)

private data class HelpEntryDef(
    val commandName: String?,
    val title: String,
    val description: String,
    val runCommand: String? = commandName?.let { "/$it" },
    val showWhenMissing: Boolean = false,
    val missingMessage: String = "[yellow]该功能暂未开放",
    val badge: String? = null,
    val badgeColor: String? = null,
    val badgeBg: String? = null,
)

private data class HelpMenuEntry(
    val title: String,
    val description: String,
    val runCommand: String? = null,
    val badge: String? = null,
    val badgeColor: String? = null,
    val badgeBg: String? = null,
    val action: (suspend () -> Unit)? = null,
)

private data class HelpEntryPage(
    val items: List<HelpMenuEntry>,
    val page: Int,
    val totalPage: Int,
    val total: Int,
)

private data class CommandInfoPage(
    val items: List<CommandInfo>,
    val page: Int,
    val totalPage: Int,
    val total: Int,
)

private data class CommandSnapshot(
    val signature: Int,
    val commands: List<CommandInfo>,
    val byName: Map<String, CommandInfo>,
)

private data class HelpCommandPageCacheKey(
    val playerId: String,
    val commandSignature: Int,
    val showAll: Boolean,
    val page: Int,
    val pageSize: Int,
    val mode: String,
)

private data class HelpCommandPageCacheEntry(
    val page: CommandInfoPage,
    val loadedAt: Long,
)

private var commandSnapshotCache: CommandSnapshot? = null
private val helpCommandPageCache = linkedMapOf<HelpCommandPageCacheKey, HelpCommandPageCacheEntry>()
private val lastHelpOpenAt = mutableMapOf<String, Long>()
/** 可选未绑定 QQ 邮箱检测回调（由 wayzer/user/emailBind 注册，避免 coreMindustry 反向依赖 wayzer）。 */
@Volatile
var unboundEmailChecker: (suspend (Player) -> Boolean)? = null

private val playerHelpEntries = listOfNotNull(
    HelpEntryDef("account", "账号系统", "注册/登录/修改密码"),
    if (MdtDeploymentRole.isMain) HelpEntryDef("register", "注册账号", "注册 MDT 账号（需 QQ 邮箱验证码；注册后解锁等级/技能/经济等完整功能）") else HelpEntryDef("register", "注册账号", "注册 MDT 账号（注册后解锁等级/技能/经济等完整功能）"),
    if (MdtDeploymentRole.isMain) HelpEntryDef("bindemail", "绑定QQ邮箱", "补绑 QQ 邮箱（验证码）；未绑定信任等级最高 2 级，绑定后恢复并奖励 1000 MDC") else null,
    HelpEntryDef("login", "登录账号", "登录 MDT 账号"),
    HelpEntryDef("changepassword", "修改密码", "修改当前登录账号密码"),
    HelpEntryDef(
        "deleteownaccount",
        MenuV4Theme.tint(MenuV4Theme.DANGER, "注销账号"),
        "注销当前登录账号",
        badge = "危险",
        badgeColor = MenuV4Theme.DANGER,
        badgeBg = MenuV4Theme.SURFACE_ALERT_BG,
    ),
    HelpEntryDef("logout", "退出登录", "退出当前登录账号并解除本机自动登录"),
    HelpEntryDef("playerinfo", "玩家信息面板", "打开玩家信息与交互菜单"),
    HelpEntryDef("msg", "私聊", "给在线玩家发送私聊，/r 可回复最近对象"),
    HelpEntryDef("r", "回复私聊", "回复最近私聊对象"),
    HelpEntryDef("achievements", "成就系统", "查看成就与奖励"),
    HelpEntryDef("rank", "排行榜", "MDC/帖子/赞踩/认可排行"),
    HelpEntryDef("posts", "帖子列表", "玩家交流帖子/评论"),
    HelpEntryDef("wiki", "Wiki列表", "查看服务器规则/wiki"),
    HelpEntryDef("tips", "Tips提示", "查看随机服务器小提示"),
    HelpEntryDef("uimode", "横屏菜单适配", "切换手机横屏/原版菜单布局模式"),
    HelpEntryDef("music", "服务器点歌", "网易云/服务器音乐库点歌；玩家同意即单独同步播放"),
    HelpEntryDef("title", "称号面板", "选择/佩戴已有称号"),
    HelpEntryDef("titleshop", "称号商店", "购买称号/自定义称号"),
    HelpEntryDef("skillshop", "技能商店", "购买特殊/商店技能"),
    HelpEntryDef("lottery", "抽奖大厅", "打开抽奖大厅（单抽/十连/每日免费抽与保底进度）"),
    HelpEntryDef("signin", "每日签到", "按信任等级领取每日MDC（稳妥/赌狗/[pink]久留美[]）与3++/4级每周工资"),
    HelpEntryDef("stock", "社区模拟盘", "4页签原生看盘、AI五档订阅、现货与双向倍率单及后悔卡（已登录即可，需 18+ 授权协议，PvP/沙盒休市）"),
    HelpEntryDef("randomform", "随机变换形态", "打开形态选择面板：自选形态、随机抽取或恢复原状"),
    HelpEntryDef("recognize", "认可玩家", "2级后认可其他玩家"),
    HelpEntryDef("points", "MDC", "查看当前/累计MDC"),
    HelpEntryDef("seniority", "资历等级", "查看资历等级与累计在线时长"),
    HelpEntryDef("pay", "MDC转账", "给其他玩家转账MDC"),
    HelpEntryDef("redpacket", "MDC红包", "个人发红包默认关闭，仅保留系统抽奖共振红包"),
    HelpEntryDef("grab", "抢红包", "按红包ID抢系统活动MDC红包"),
    HelpEntryDef("redpackets", "红包列表", "查看当前可抢的系统红包"),
    HelpEntryDef("agreement", "扩展玩法协议", "查看社区规则与扩展随机玩法 18+ 确认协议状态"),
    HelpEntryDef("maps", "地图列表", "查看服务器地图并发起换图"),
    HelpEntryDef("mapcmd", "地图特定指令", "打开当前地图脚本指令，如 /mapcmd shop"),
    HelpEntryDef("mapInfo", "地图详情", "查看当前/指定地图详情"),
    HelpEntryDef("gather", "集合请求", "向队友发出集合请求"),
    HelpEntryDef("t", "PVP全体聊天", "PVP中向全体玩家发言"),
    HelpEntryDef("ob", "观察者", "切换为观察者"),
    HelpEntryDef("go", "跨服传送", "查看/前往其他服务器"),
    HelpEntryDef("board", "积分板开关", "显示/隐藏左上角积分板"),
    HelpEntryDef("lang", "语言设置", "查看/设置玩家语言"),
    HelpEntryDef("history", "历史查询", "开关建筑历史查询模式"),
    HelpEntryDef("slots", "自动存档槽", "查看自动保存的存档槽"),
    HelpEntryDef("showColor", "颜色列表", "查看可用颜色名"),
    HelpEntryDef("showEffect", "粒子效果预览", "预览指定粒子效果"),
    HelpEntryDef("pixel", "像素画", "按图片URL绘制像素画"),
    HelpEntryDef("status", "服务器状态", "查看当前服务器信息"),
    HelpEntryDef("traffic", "估算上行", "查看服务器上行需求"),
    HelpEntryDef("pressure", "服务器压力", "查看TPS/上行压力"),
    HelpEntryDef(
        "team",
        "队伍管理",
        "3++自换队；管理可 /team <队伍> [选择器]",
        "/team",
        badge = "3++",
        badgeColor = MenuV4Theme.WARNING,
        badgeBg = MenuV4Theme.PILL_ACCENT_BG,
    ),
    HelpEntryDef(
        "pvpteam",
        "PVP换队",
        "3+级/4-/4级仅PVP模式切换自己队伍（活跃且有核心、未被@banTeam禁用）",
        "/pvpteam",
        badge = "3+",
        badgeColor = MenuV4Theme.EPIC,
        badgeBg = MenuV4Theme.PILL_EPIC_BG,
    ),
    HelpEntryDef(
        "punishreport",
        MenuV4Theme.tint(MenuV4Theme.DANGER, "检举惩罚"),
        "被限制后可发起检举投票自救（关窗可用本命令重开）；已绑定玩家投票 75% 通过",
        "/punishreport",
    ),
)

private val voteHelpEntries = listOf(
    HelpEntryDef("vote", "投票入口", "打开投票指令列表；多数投票需50%同意，特殊投票会单独标注", "/vote"),
    HelpEntryDef("votetutorial", "新手投票教程", "游客必看：投票规则、检举与免打扰快速引导，完成后解锁投票权", "/votetutorial"),
    HelpEntryDef("vote", "投降/结束", "投票投降或结束当前局", "/vote gameOver"),
    HelpEntryDef("vote", "投票换图", "换图投票（默认51%，带 @map[...] 65%）", "/vote map"),
    HelpEntryDef("vote", "下次自动轮换", "下轮换图（默认51%，带 @map[...] 65%）", "/vote nextmap"),
    HelpEntryDef("vote", "投票回档", "回滚到指定存档槽", "/vote rollback"),
    HelpEntryDef("vote", "投票踢出", "发起踢出玩家投票", "/vote kick"),
    HelpEntryDef("votekick", "原版投票踢出兼容", "兼容旧 /votekick；实际转为强制观战投票", "/votekick"),
    HelpEntryDef("vote", "投票强制观战", "发起强制观战投票", "/vote ob"),
    HelpEntryDef("vote", "投票解除观战", "为自己发起解除强制观战投票（别名 quob/退出观战；被禁言者也可用）", "/vote quitOb"),
    HelpEntryDef("vote", "取消禁言投票", "为自己发起解除禁言投票（别名 解除禁言/解禁；仅临时禁言，永久禁言需联系管理员；被禁言者也可用）", "/vote quitMute"),
    HelpEntryDef("vote", "投票创建存档", "为当前游戏创建投票存档", "/vote save"),
    HelpEntryDef("vote", "投票跳波", "投票快速出波", "/vote skipWave"),
    HelpEntryDef("vote", "暂停波次", "投票临时暂停波次计时", "/vote pauseWave"),
    HelpEntryDef("vote", "取消暂停波次", "投票立即恢复暂停前波次规则", "/vote resumeWave"),
    HelpEntryDef("vote", "调整波次", "投票将当前波次调整到目标波次", "/vote setWave <波次>"),
    HelpEntryDef("vote", "清理建筑记录", "投票清理本队建筑记录", "/vote clear"),
    HelpEntryDef("vote", "自定义投票", "发起自定义文本投票", "/vote text"),
    HelpEntryDef("vote", "SuperChat", "发送中屏醒目留言，不发起实际投票；1级信任以上且2分钟冷却。用法：/vote sc [文字] [秒数]，中屏最多5秒、缺省3秒", "/vote sc <文字> [秒数]"),
    HelpEntryDef("vote", "投票加载CP", "投票加载/热重载外部JSON/HJSON CP，需70%同意", "/vote cp load <文件名|编号>"),
    HelpEntryDef("vote", "投票卸载CP", "投票卸载已加载外部CP，需70%同意", "/vote cp unload <文件名|编号|all>"),
    HelpEntryDef("vote", "投票封禁地图", "投票 ban 掉问题地图", "/vote banmap"),
    HelpEntryDef("vote", "今日PVP开关", "投票关闭/开启今日PVP", "/vote pvp"),
    HelpEntryDef("vote", "关闭今日PVP", "投票关闭今日PVP", "/vote pvpOff"),
    HelpEntryDef("vote", "开启今日PVP", "投票开启今日PVP", "/vote pvpOn"),
    HelpEntryDef("vote", "游客观战", "投票开启今日未登录玩家观战", "/vote guestOb"),
    HelpEntryDef("vote", "解除游客观战", "投票解除今日未登录玩家观战", "/vote guestObOff"),
    HelpEntryDef("vote", "保守性能优化", "投票开启/关闭常驻性能保护", "/vote perf"),
    HelpEntryDef("vote", "实验性性能优化", "投票开启/关闭强力性能保护", "/vote xperf"),
    HelpEntryDef("vote", "暂停游戏", "投票暂停当前游戏", "/vote pause"),
    HelpEntryDef("vote", "继续游戏", "投票继续当前游戏", "/vote resume"),
    HelpEntryDef("vote", "投票击杀单位", "投票击杀当前所有单位", "/vote killunits"),
    HelpEntryDef("vote", "投票标准无限火力", "投票开启120秒标准无限火力", "/vote infinitefire"),
    HelpEntryDef("vote", "投票无限火力promax", "投票开启120秒无限火力promax", "/vote infinitefirepromax"),
    HelpEntryDef("vote", "反应堆爆炸", "投票开启/关闭反应堆爆炸", "/vote reactor"),
    HelpEntryDef("vote", "本局纯净模式", "投票立即开启当前这局纯净模式，禁用普通技能与3级技能", "/vote pure"),
    HelpEntryDef("vote", "关闭本局纯净模式", "投票关闭当前局纯净模式，不影响地图原有技能限制", "/vote pureoff"),
    HelpEntryDef("veto", "一票否决", "3++级/4级一键否决当前投票", "/veto"),
    HelpEntryDef("votednd", "投票免打扰", "开启后投票时自动投中立、跳过弹窗；用法 /votednd on|off|status（别名 dnd/免打扰）", "/votednd"),
)

private val adminHelpEntries = listOfNotNull(
    HelpEntryDef("quickops", "[cyan]协管快捷操作", "3++/4级：列出全部投票项，点击直接执行（免投票通过）"),
    HelpEntryDef("security", "[cyan]安全风控菜单", "管理聊天/菜单/连接风控与IP封禁"),
    HelpEntryDef("serverfeatures", "[cyan]服务器功能总览", "查看功能状态与打开管理菜单"),
    HelpEntryDef("databasefeatures", "[cyan]数据库业务功能", "统一暂停玩家可操作或高频数据库业务"),
    HelpEntryDef("achievementtoggle", "[yellow]成就系统开关", "开启或关闭成就系统与自动检测"),
    HelpEntryDef("leaderboardtoggle", "[yellow]排行榜开关", "开启或关闭数据库排行榜"),
    HelpEntryDef("mdctransfertoggle", "[yellow]MDC转账红包开关", "开启或关闭玩家MDC转账与红包"),
    HelpEntryDef("playerprofilestats", "[yellow]资料显示开关", "开关玩家信息菜单的数据库资料显示"),
    HelpEntryDef("signintoggle", "[yellow]签到系统开关", "开启或关闭每日/每周签到系统"),
    HelpEntryDef("signinadmin", "[yellow]签到管理", "查看今日签到统计或重置指定玩家当日/本周签到状态"),
    HelpEntryDef("stocktoggle", "[yellow]社区模拟盘开关", "开启或关闭社区模拟盘（停用后进入退场态：禁买/开仓/转入/订阅，仍可卖/平仓/转出）"),
    HelpEntryDef("stockadmin", "[yellow]社区模拟盘管理", "查看状态、分池设置水位与回水比例、历史补差、手动步进脉冲、触发事件或手绘 K 线（写操作仅限核心 4 级管理员/控制台）"),
    HelpEntryDef("lotteryadmin", "[yellow]抽奖管理", "查看抽奖状态、开关系统或重载配置与笑话库"),
    HelpEntryDef("mdcmultiplier", "[yellow]结算MDC倍率", "查看/修改玩家结算MDC倍率"),
    HelpEntryDef("forumtoggle", "[pink]帖子系统开关", "开启或关闭/post帖子功能"),
    HelpEntryDef("registerrequirement", "[yellow]注册在线时长要求", "设置注册前需本次启动累计在线的小时数（0=关闭，支持0~72小时）"),
    HelpEntryDef("socialactions", "[yellow]赞踩认可开关", "开启或关闭点赞、点踩与认可"),
    HelpEntryDef("defaultboundlevel", "[yellow]已绑定默认等级", "同时调整已绑定玩家的默认信任/资历下限"),
    HelpEntryDef("achat", "[cyan]管理员频道", "发送仅4级/admin可见的消息"),
    HelpEntryDef("descadmin", "[pink]服务器介绍轮播", "管理服务器列表介绍滚动"),
    HelpEntryDef("sfx", "[pink]服务器小音效", "播放 assets/sounds 中的预置小音效"),
    HelpEntryDef("music", "[pink]服务器点歌", "发起/管理网易云或 config/music-jukebox/library 点歌投票，管理可调整限制/停止全服音乐"),
    HelpEntryDef("skill", "[cyan]管理员技能", "打开管理员技能分类", "/skill admin"),
    HelpEntryDef("skill", "[cyan]神权菜单", "信任4级专用：规则倍率/科技限制/编辑器/无限火力", "/skill godmenu"),
    HelpEntryDef("setBlock", "[green]设置脚下方块", "按方块ID设置管理员脚下方块"),
    HelpEntryDef("setFloor", "[green]设置脚下地板", "按地板ID设置管理员脚下地板"),
    HelpEntryDef("fill", "[green]区域填充", "批量填充建筑层/地板层，支持覆盖或保留"),
    HelpEntryDef("suffixmark", "[yellow]名字后缀标记", "自定义/隐藏管理后缀标记"),
    HelpEntryDef("kill", "[red]击杀单位", "按选择器(@e/@a/@p/@r/@s)或玩家击杀单位"),
    HelpEntryDef("tp", "[red]传送单位", "按坐标/选择器(@e/@a/@p/@r/@s)传送单位"),
    HelpEntryDef("effect", "[purple]单位效果", "按选择器(@e/@a/@p/@r/@s)叠加或清除状态"),
    HelpEntryDef("host", "[green]强制换图", "管理换图，可选 @map[...] 参数"),
    HelpEntryDef("load", "[green]加载存档", "管理加载自动存档"),
    HelpEntryDef("gameover", "[red]结束游戏", "管理结束当前局"),
    HelpEntryDef("forceOB", "[cyan]强制观战", "强制/解除玩家观战"),
    HelpEntryDef("forceobclean", "[cyan]清理强制观战", "高人数时清理强制观战玩家"),
    HelpEntryDef("playermute", "[red]禁言玩家", "管理禁言玩家"),
    HelpEntryDef("playerunmute", "[red]解除禁言", "管理解除玩家禁言"),
    HelpEntryDef("buildban", "[red]禁建玩家", "禁止在线玩家建造/拆除；玩家面板支持临时时长"),
    HelpEntryDef("buildunban", "[red]解除禁建", "解除在线玩家建造/拆除限制"),
    HelpEntryDef("banX", "[red]禁封账号", "禁封玩家账号/主体"),
    HelpEntryDef("unbanX", "[red]解除禁封", "按3位ID/UUID/账号UID解除玩家账号/主体与原版settings.bin封禁"),
    HelpEntryDef("banip", "[red]按IP封禁", "直接按IP封禁；IP能关联到最近玩家时沿用目标等级边界"),
    HelpEntryDef("banipuid", "[red]封禁玩家IP", "按玩家3位ID/UUID/账号UID/名字封禁其最近IP，离线玩家也支持"),
    HelpEntryDef("unbanip", "[red]解除IP封禁", "解除安全风控与原版settings.bin IP/网段封禁"),
    HelpEntryDef("banips", "[cyan]IP封禁列表", "查看风控与原版被封禁IP/网段、UUID与玩家名"),
    HelpEntryDef("banlist", "[cyan]统一封禁管理", "分页查看玩家/账号、风控IP及原版settings.bin封禁并快速解封"),
    HelpEntryDef("doswhitelist", "[cyan]DOS白名单", "管理 DOS 反作弊误拉黑白名单：大NAT出口被内核标记为潜在DOS攻击时自动解除（支持单IP与/8-/32 CIDR）", "/doswhitelist"),
    HelpEntryDef("ipaccess", "[cyan]IP准入", "拒绝机房/数据中心/VPN/Tor 出口入服：命中即拒绝连接，支持白名单与数据更新（/ipaccess）", "/ipaccess"),
    HelpEntryDef("ipaccesstoggle", "[cyan]IP准入开关", "一键开启/关闭机房/VPN/Tor 准入风控（持久化生效）"),
    HelpEntryDef("guestlock", "[red]游客一键锁定", "3++/4级：一键剥夺未登录游客全部游玩/发言/注册/投票/非登录菜单权限（/guestlock on|off|status）", "/guestlock"),
    HelpEntryDef("recentplayers", "[cyan]最近玩家", "查看最近1000名玩家（每页25条、支持搜索）并打开离线管理面板"),
    HelpEntryDef("votestartban", "[red]禁止发起投票", "3++/4级：禁止指定玩家发起投票（玩家信息菜单也可快速操作）"),
    HelpEntryDef("voteunban", "[red]解除禁止投票", "解除指定玩家的禁止发起投票状态"),
    HelpEntryDef("votelist", "[cyan]禁止投票名单", "查看当前被禁止发起投票的玩家与理由"),
    HelpEntryDef("punishreport", "[red]检举封禁管理", "查看检举封禁名单与玩家检举状态（含累计成功次数与双封禁剩余，3++可查）；4级可清除检举封禁记录与成功次数", "/punishreport bans"),
    HelpEntryDef("cp", "[green]CP/DP管理", "查看v159完整Data Assets、属性Patch，并可 /cp load 快速加载服务器CP"),
    HelpEntryDef("externalcp", "[purple]外部CP", "管理 scripts/external-cp 下的外部JSON/HJSON CP热重载"),
    HelpEntryDef("worldprocessor", "[green]世界处理器", "查看/开启/关闭世界处理器与编辑权限"),
    HelpEntryDef("worldprocessorquiet", "[green]静默世界处理器", "静默开启/关闭世界处理器与编辑权限，不全局播报", "/wpq"),
    HelpEntryDef("banmap", "[green]封禁地图", "直接封禁地图ID"),
    HelpEntryDef("unbanmap", "[green]解除地图封禁", "解除地图ID封禁"),
    HelpEntryDef("banmaps", "[green]地图封禁列表", "查看已封禁地图ID"),
    HelpEntryDef("resourceproxy", "[green]资源站代理", "开关/设置地图站本机代理"),
    HelpEntryDef("loadmapscript", "[green]加载地图脚本", "加载 mapScript/<id> 或 @标签", "/loadmapscript"),
    HelpEntryDef("unloadmapscript", "[green]关闭地图脚本", "关闭地图脚本/模式或 @标签", "/unloadmapscript"),
    HelpEntryDef("mapscripts", "[green]地图脚本列表", "列出当前启用的地图脚本", "/mapscripts"),
    HelpEntryDef("todaypvp", "[green]今日PVP", "查看/设置今日PVP开关"),
    HelpEntryDef("logicdraw", "[green]逻辑绘图开关", "开关画布/逻辑显示器绘图方块，支持本局临时禁止"),
    HelpEntryDef("blockban", "[green]方块禁用/解禁", "本局单独禁止或解除禁止某个建筑方块"),
    HelpEntryDef("blockunban", "[green]解除方块禁用", "本局单独解除某个建筑方块的禁用"),
    HelpEntryDef("perf", "[green]性能优化", "查看/管理常驻保守性能保护"),
    HelpEntryDef("xperf", "[green]实验性性能优化", "查看/管理强力性能保护"),
    HelpEntryDef("gamepause", "[green]暂停/继续游戏", "管理当前游戏暂停状态"),
    HelpEntryDef("traffic", "[green]上行预算", "查看/设置估算上行预算"),
    HelpEntryDef("pressure", "[green]服务器压力", "查看TPS/上行压力/设置TPS阈值"),
    HelpEntryDef("diskwarmup", "[green]云服磁盘预热", "控制H2保活，减少磁盘休眠后首次数据库读写卡顿"),
    HelpEntryDef("adaptiveplayerlimit", "[green]人数上限", "查看/设置自适应人数上限"),
    HelpEntryDef("tipadmin", "[pink]Tips管理", "添加/删除/发送服务器小提示"),
    HelpEntryDef("setlevel", "[yellow]设置信任等级", "设置玩家0/1/2/3/3+/3++/4级"),
    HelpEntryDef("setadmin", "[yellow]原生管理员", "设置/取消玩家admin"),
    HelpEntryDef("locklevel", "[yellow]锁定等级", "锁定/解除自动晋升控制"),
    HelpEntryDef("trustcheck", "[yellow]信任检查", "检查玩家晋升条件"),
    HelpEntryDef("setseniority", "[yellow]设置资历等级", "设置并锁定玩家0/1/2/3/4资历等级"),
    HelpEntryDef("lockseniority", "[yellow]锁定资历", "锁定/解除资历自动晋升"),
    HelpEntryDef("setplaytime", "[yellow]设置在线时长", "按小时设置玩家累计在线时长"),
    HelpEntryDef("addplaytime", "[yellow]增加在线时长", "按小时增加玩家累计在线时长"),
    HelpEntryDef("trustpoint", "[yellow]MDC管理", "查看/修改玩家MDC"),
    HelpEntryDef("reputation", "[yellow]赞踩管理", "查看/修改玩家赞踩数"),
    HelpEntryDef("playertitle", "[pink]称号管理", "授予/撤销玩家称号"),
    HelpEntryDef("titledef", "[yellow]称号定义", "定义/更新称号显示名"),
    HelpEntryDef("titleshopadmin", "[pink]称号商店管理", "管理称号商店商品"),
    HelpEntryDef("achadmin", "[yellow]成就管理", "自定义成就/授予/撤销玩家成就"),
    HelpEntryDef("setpassword", "[yellow]重置密码", "管理重置玩家账号密码"),
    HelpEntryDef("deleteaccount", "[red]删除账号", "管理删除玩家账号"),
    HelpEntryDef("accountqq", "[yellow]查询QQ账号", "按三位UID等查询QQ"),
    if (MdtDeploymentRole.isMain) HelpEntryDef("emailbind", "[cyan]邮箱绑定管理", "查询/清除玩家 QQ 邮箱绑定") else null,
    if (MdtDeploymentRole.isMain) HelpEntryDef("migrateaccount", "[yellow]迁移账号QQ", "只改 username/QQ binding，保留 account ID/MDC/称号/资历；用于历史乱填 QQ 账号迁移") else null,
    HelpEntryDef("guestob", "[cyan]游客观战控制", "查看/设置今日未登录玩家强制观战"),
    HelpEntryDef("ipguard", "[cyan]IP防熊", "查看/解除IP临时限制与账号绑定"),
    HelpEntryDef("ipregion", "[cyan]IP地区", "查询玩家IP地区识别结果"),
    HelpEntryDef("posts", "[pink]帖子管理", "打开帖子列表/分区/回收站", "/posts"),
    HelpEntryDef("posts", "[pink]帖子回收站", "恢复/彻底删除已删帖子", "/posts trash"),
    HelpEntryDef("posts", "[pink]帖子保护锁", "进帖子详情设置/解除保护锁", "/posts"),
    HelpEntryDef("wikiadmin", "[pink]Wiki管理", "新增/编辑/保护/回收Wiki", "/wikiadmin"),
    HelpEntryDef("wikiadmin", "[pink]Wiki回收站", "恢复/彻底删除已删Wiki", "/wikiadmin trash"),
    HelpEntryDef("wikiadmin", "[pink]Wiki保护锁", "进Wiki管理页设置/解除保护锁", "/wikiadmin"),
    HelpEntryDef("logicSaveCheck", "[green]逻辑存档检查", "检查并清理异常逻辑变量"),
    HelpEntryDef("restart", "[red]计划重启", "计划服务器重启"),
    HelpEntryDef("ScriptAgent", "[lightgray]ScriptAgent入口", "高级：脚本控制总入口", "/ScriptAgent"),
    HelpEntryDef("ScriptAgent", "[lightgray]扫描脚本", "高级：重新扫描脚本", "/ScriptAgent scan"),
    HelpEntryDef("ScriptAgent", "[lightgray]脚本列表", "高级：列出模块或脚本", "/ScriptAgent list"),
    HelpEntryDef("ScriptAgent", "[lightgray]加载脚本", "高级：加载ScriptAgent脚本/模块", "/ScriptAgent load"),
    HelpEntryDef("ScriptAgent", "[lightgray]热重载脚本", "高级：热重载脚本", "/ScriptAgent hotReload"),
    HelpEntryDef("ScriptAgent", "[lightgray]启用脚本", "高级：启用ScriptAgent脚本", "/ScriptAgent enable"),
    HelpEntryDef("ScriptAgent", "[lightgray]停用脚本", "高级：停用ScriptAgent脚本", "/ScriptAgent disable"),
    HelpEntryDef("ScriptAgent", "[lightgray]卸载脚本", "高级：卸载ScriptAgent脚本", "/ScriptAgent unload"),
    HelpEntryDef("ScriptAgent", "[lightgray]配置管理", "高级：查看/修改脚本配置", "/ScriptAgent config"),
    HelpEntryDef("ScriptAgent", "[red]权限管理", "高级：查看/修改权限", "/ScriptAgent permission"),
    HelpEntryDef("ScriptAgent", "[lightgray]变量查询", "高级：查看变量/占位符", "/ScriptAgent vars"),
    HelpEntryDef("saveSnap", "[green]保存地图截图", "保存当前服务器地图截图"),
    HelpEntryDef("clearUnit", "[red]清除单位", "清除所有单位"),
    HelpEntryDef("spawn", "[green]召唤单位", "按单位名/队伍/选择器位置召唤单位"),
    HelpEntryDef("profiler", "[green]性能采样", "服务器性能采样"),
    HelpEntryDef("debugLogicPacket", "[lightgray]逻辑发包调试", "查看逻辑发包速率"),
    HelpEntryDef("livefeed", "[lightgray]实时事件流", "查看实时事件流状态或手动轮转"),
    HelpEntryDef("menupreview", "[lightgray]菜单抓包调试", "控制台调试：虚拟玩家抓取菜单快照导出 JSON"),
    HelpEntryDef("dosBanClear", "[red]清理dosBan", "清理dosBan列表"),
    HelpEntryDef("forceUpdate", "[red]强制更新", "强制更新服务器版本"),
    HelpEntryDef("js", "[red]JS执行", "危险：在服务器运行JS"),
)

private fun topLevelHelpPrefix(prefix: String): Boolean =
    prefix.isEmpty() || prefix == "/" || prefix == "* "

private fun compactText(text: String, limit: Int = 64): String {
    val oneLine = text.replace('\n', ' ').replace('\r', ' ').trim()
    return if (oneLine.length <= limit) oneLine else oneLine.take(limit) + "..."
}

private fun stripHelpMarkup(text: String): String = helpMarkupRegex.replace(text, "")

private fun containsHelpKeyword(keyword: String, vararg values: String): Boolean =
    values.any { stripHelpMarkup(it).contains(keyword, ignoreCase = true) }

private fun commandInput(prefix: String, name: String): String {
    val raw = prefix.ifBlank { "/" }.trimStart()
    val p = if (raw.startsWith("/")) raw else "/$raw"
    return if (p.endsWith(" ")) p + name else p + name
}

private fun optionText(title: String, description: String): String =
    if (description.isBlank()) title else "$title\n[gray]$description"

private fun isVoteHelpPrefix(prefix: String): Boolean {
    val normalized = prefix.trim().trimEnd().lowercase()
    return normalized == "/vote" || normalized == "vote"
}

private fun voteHelpCommandColor(commandName: String): String = when (commandName.lowercase()) {
    "gameover", "kick", "killunits" -> "[red]"
    "map", "nextmap", "rollback", "save", "banmap", "pvp", "pvpon", "pvpoff" -> "[green]"
    "skipwave", "pausewave", "setwave", "resumewave", "unpausewave", "pureoff", "resume", "guestoboff" -> "[yellow]"
    "infinitefire", "infinitefirepromax", "reactor" -> "[orange]"
    "cp" -> "[purple]"
    "pure", "ob", "quitob", "clear", "perf", "xperf", "pause", "guestob" -> "[cyan]"
    "sc" -> "[pink]"
    "text" -> "[lightgray]"
    else -> "[white]"
}

private suspend fun runHelpCommand(player: Player, command: String) {
    // 关键：**一律在独立协程里执行**（2026-09-19）。
    // 旧式 `MenuBuilder.sendTo` 要等选项回调返回后才走 `finally { close() }`；若命令（如 `/wiki`、`/posts`）
    // 在回调里 await 自己发下的服务端对话框，回调就被挂住 → 旧聊天菜单连同它自己的"返回"一直留在屏幕上。
    // 丢到独立协程后回调立刻返回，旧菜单正常收掉。
    launch(Dispatchers.game) { RootCommands.handleInput(command, player, "/") }
}

/**
 * 跳转到其它系统的菜单前，先记录"返回上一页"（2026-09-13）。
 * 目标系统（帖子/Wiki/成就…）会用 `MenuNav.peek` 渲染"返回"按钮，点它就会重开 [reopen] 这一页；
 * 若不记录，目标菜单只能"关闭"，玩家回不到帮助菜单。
 */
private suspend fun runHelpCommandWithReturn(
    player: Player,
    label: String,
    reopen: suspend () -> Unit,
    command: String,
) {
    MenuNav.push(player, label) { reopen() }
    // 关键（2026-09-19 用户实测反馈）：**不要在菜单回调里同步等待目标菜单**。
    // `MenuBuilder.sendTo` 是在回调返回后才走 `finally { close() }`，而 `/posts`、`/wiki`、`/achievements`
    // 这些命令会一直 await 自己发下的服务端对话框；回调被挂住 → 旧式菜单永不收掉 →
    // 屏幕上同时出现"旧聊天菜单的返回"和"新对话框的返回"两个按钮，旧的那个点了也没用。
    // 丢到独立协程执行后，回调立刻返回，旧菜单正常收掉，只剩目标菜单。
    launch(Dispatchers.game) { runHelpCommand(player, command) }
}

private suspend fun noopHelpBack() {}

private fun uniqueSortedCommands(cmds: Commands): List<CommandInfo> {
    val unique = LinkedHashSet<CommandInfo>()
    cmds.subCommands().values.forEach { unique += it }
    return unique.sortedBy { it.name.lowercase() }
}

private fun commandSignature(cmds: Commands): Int =
    cmds.subCommands().values
        .map { "${it.name}:${it.aliases.joinToString(",")}:${it.permission}:${it.script?.id.orEmpty()}" }
        .sorted()
        .joinToString("|")
        .hashCode()

private fun commandSnapshot(cmds: Commands): CommandSnapshot {
    val signature = commandSignature(cmds)
    commandSnapshotCache?.takeIf { it.signature == signature }?.let { return it }
    val commands = uniqueSortedCommands(cmds)
    return CommandSnapshot(signature, commands, commands.associateBy { it.name.lowercase() }).also {
        commandSnapshotCache = it
        helpCommandPageCache.clear()
    }
}

private suspend fun CommandContext.visibleCommandInfo(
    info: CommandInfo,
    permissionCache: MutableMap<String, Boolean>,
): Boolean {
    return info.attrs.all { attr ->
        attr !is Hidden || when (attr) {
            is Commands.Permission -> {
                if (!permissionCache.containsKey(attr.permission)) {
                    permissionCache[attr.permission] = hasPermission(attr.permission)
                }
                permissionCache[attr.permission] == true
            }
            else -> attr.visible()
        }
    }
}

private fun pruneHelpCommandPageCache(now: Long = System.currentTimeMillis()) {
    if (helpCommandPageCache.size <= 256) return
    val iterator = helpCommandPageCache.entries.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next()
        if (now - entry.value.loadedAt > HELP_COMMAND_PAGE_CACHE_TTL_MILLIS || helpCommandPageCache.size > 192) {
            iterator.remove()
        }
    }
}

private fun markHelpOpenTooFast(player: Player): Boolean {
    val key = player.uuid()
    val now = System.currentTimeMillis()
    val last = lastHelpOpenAt[key]
    lastHelpOpenAt[key] = now
    return last != null && now - last < HELP_OPEN_THROTTLE_MILLIS
}

private suspend fun CommandContext.visibleHelpCommandPage(
    commands: List<CommandInfo>,
    showAll: Boolean,
    requestPage: Int,
    pageSize: Int,
    extraFilter: (CommandInfo) -> Boolean = { true },
): CommandInfoPage {
    val permissionCache = mutableMapOf<String, Boolean>()

    suspend fun visible(info: CommandInfo): Boolean {
        if (showAll) return true
        return visibleCommandInfo(info, permissionCache)
    }

    var total = 0
    val firstPassItems = mutableListOf<CommandInfo>()
    val firstStart = (requestPage.coerceAtLeast(1) - 1) * pageSize
    commands.forEach { info ->
        if (visible(info) && extraFilter(info)) {
            if (total in firstStart until (firstStart + pageSize)) firstPassItems += info
            total++
        }
    }

    val totalPage = maxOf(1, (total + pageSize - 1) / pageSize)
    val page = requestPage.coerceIn(1, totalPage)
    if (page == requestPage.coerceAtLeast(1)) {
        return CommandInfoPage(firstPassItems, page, totalPage, total)
    }

    // 请求页超出范围时只重新收集最终页；仍只构建当前页按钮，避免完整指令列表一次性生成所有文本。
    val start = (page - 1) * pageSize
    var index = 0
    val items = mutableListOf<CommandInfo>()
    commands.forEach { info ->
        if (visible(info) && extraFilter(info)) {
            if (index in start until (start + pageSize)) items += info
            index++
        }
    }
    return CommandInfoPage(items, page, totalPage, total)
}

private suspend fun CommandContext.visibleHelpCommandPageCached(
    player: Player,
    commandSignature: Int,
    commands: List<CommandInfo>,
    showAll: Boolean,
    requestPage: Int,
    pageSize: Int,
    mode: String,
    extraFilter: (CommandInfo) -> Boolean = { true },
): CommandInfoPage {
    val key = HelpCommandPageCacheKey(
        player.uuid(),
        commandSignature,
        showAll,
        requestPage.coerceAtLeast(1),
        pageSize,
        mode,
    )
    val now = System.currentTimeMillis()
    helpCommandPageCache[key]?.takeIf { now - it.loadedAt <= HELP_COMMAND_PAGE_CACHE_TTL_MILLIS }?.let {
        return it.page
    }
    val page = visibleHelpCommandPage(commands, showAll, requestPage, pageSize, extraFilter)
    helpCommandPageCache[key] = HelpCommandPageCacheEntry(page, now)
    pruneHelpCommandPageCache(now)
    return page
}

private suspend fun CommandContext.buildConfiguredEntries(
    defs: List<HelpEntryDef>,
    commandByName: Map<String, CommandInfo>,
    player: Player
): List<HelpMenuEntry> {
    val permissionCache = mutableMapOf<String, Boolean>()
    val entries = mutableListOf<HelpMenuEntry>()
    defs.forEach { def ->
        val info = def.commandName?.let { commandByName[it.lowercase()] }
        val exists = def.commandName == null || info != null
        if (!exists && !def.showWhenMissing) return@forEach
        if (info != null && !visibleCommandInfo(info, permissionCache)) return@forEach
        val title = def.runCommand?.let { "${it.trim()},${def.title}" } ?: def.title
        entries += HelpMenuEntry(title, def.description, def.runCommand, def.badge, def.badgeColor, def.badgeBg) {
            val run = def.runCommand
            if (!exists) {
                player.sendMessage(def.missingMessage)
            } else if (run != null) {
                runHelpCommand(player, run)
            }
        }
    }
    return entries
}

private fun rawCommandEntry(player: Player, prefix: String, info: CommandInfo, showAll: Boolean): HelpMenuEntry {
    val input = commandInput(prefix, info.name)
    val alias = if (info.aliases.isEmpty()) "" else {
        val shown = info.aliases.take(3).joinToString(separator = " · ") { commandInput(prefix, it) }
        val suffix = if (info.aliases.size > 3) " 等${info.aliases.size}个" else ""
        "（$shown$suffix）"
    }
    val voteHelp = isVoteHelpPrefix(prefix)
    val commandColor = if (voteHelp) voteHelpCommandColor(info.name) else "[gold]"
    val usage = if (voteHelp) stripHelpMarkup(info.usage) else info.usage
    val usageLine = when {
        usage.isBlank() && voteHelp -> "$commandColor$input[]"
        usage.isBlank() -> input
        voteHelp -> "[yellow]$input $usage[]"
        else -> "$input $usage"
    }
    val detail = buildString {
        if (!showAll) return@buildString
        info.script?.let { append(" | ${it.id}") }
        if (info.permission.isNotBlank()) append(" | ${info.permission}")
    }
    if (voteHelp) {
        val rawSummary = compactText(info.description.toString(), 58)
        val summary = when {
            rawSummary.isBlank() -> "$commandColor${info.name}[]"
            rawSummary.startsWith("[") -> rawSummary
            else -> "$commandColor$rawSummary[]"
        }
        val desc = buildString {
            append("[accent]指令：[]")
            append(usageLine)
            if (showAll && alias.isNotBlank()) append("\n[gray]别名：$alias")
            if (detail.isNotBlank()) {
                append("\n[gray]")
                append(detail.trim().removePrefix("|").trim())
            }
        }
        return HelpMenuEntry(summary, desc, input)
    }

    val rawSummary = compactText(stripHelpMarkup(info.description.toString()), 56)
    val plainUsage = stripHelpMarkup(usage).trim()
    val aliasPlain = if (info.aliases.isEmpty()) "" else {
        val shown = info.aliases.take(3).joinToString(separator = " · ") { commandInput(prefix, it) }
        val suffix = if (info.aliases.size > 3) " 等${info.aliases.size}个" else ""
        "别名：$shown$suffix"
    }
    val metaParts = buildList {
        if (plainUsage.isNotEmpty()) add("用法：$plainUsage")
        if (aliasPlain.isNotEmpty()) add(aliasPlain)
        if (detail.isNotBlank()) add(detail.trim().removePrefix("|").trim())
    }
    val title = if (rawSummary.isNotBlank()) "$input,$rawSummary" else "$commandColor$input[]"
    return HelpMenuEntry(title, metaParts.joinToString("  ·  "), input)
}

private suspend fun CommandContext.searchHelpEntries(
    player: Player,
    keyword: String,
    sortedCommands: List<CommandInfo>,
    commandByName: Map<String, CommandInfo>,
    canSeeAdminHelp: Boolean,
): List<HelpMenuEntry> {
    val configured = buildList {
        addAll(buildConfiguredEntries(playerHelpEntries, commandByName, player))
        addAll(buildConfiguredEntries(voteHelpEntries, commandByName, player))
        if (canSeeAdminHelp) addAll(buildConfiguredEntries(adminHelpEntries, commandByName, player))
    }
    val result = linkedMapOf<String, HelpMenuEntry>()

    fun addEntry(entry: HelpMenuEntry) {
        val key = entry.runCommand?.trim()?.lowercase()
            ?: "${stripHelpMarkup(entry.title)}\u0000${stripHelpMarkup(entry.description)}".lowercase()
        result.putIfAbsent(key, entry)
    }

    configured.forEach { entry ->
        if (containsHelpKeyword(keyword, entry.title, entry.description, entry.runCommand.orEmpty())) {
            addEntry(entry)
        }
    }

    val permissionCache = mutableMapOf<String, Boolean>()
    val configuredPlayerNames = (playerHelpEntries + voteHelpEntries)
        .mapNotNull { it.commandName?.lowercase() }
        .toSet()
    val adminOnlyNames = adminHelpEntries
        .mapNotNull { it.commandName?.lowercase() }
        .toSet() - configuredPlayerNames - setOf("skill")

    sortedCommands.forEach { info ->
        if (!visibleCommandInfo(info, permissionCache)) return@forEach
        if (!canSeeAdminHelp && info.name.lowercase() in adminOnlyNames) return@forEach
        val matches = containsHelpKeyword(
            keyword,
            info.name,
            info.aliases.joinToString(" "),
            info.usage,
            info.description.toString(),
            info.script?.id.orEmpty(),
        )
        if (matches) addEntry(rawCommandEntry(player, "/", info, false))
    }
    return result.values.toList()
}

private fun formatHelpV3Option(title: String, description: String): String {
    if (description.isBlank()) return title
    val firstLine = compactText(description, 26)
    return "$title\n[lightgray]$firstLine"
}

private val HELP_V4_PAGE_SIZE = 10

private fun splitHelpTitleAndCmd(entry: HelpMenuEntry): Pair<String, String?> {
    val cmd = entry.runCommand?.trim()?.takeIf { it.isNotEmpty() }
    if (cmd != null && entry.title.startsWith("$cmd,")) {
        val label = entry.title.substring(cmd.length + 1).trim()
        if (label.isNotEmpty()) return label to cmd
    }
    return entry.title to null
}

private fun UiContainerScope.helpEntryRow(
    entry: HelpMenuEntry,
    actionId: String,
    highlightBindEmail: Boolean = false,
    onInvoke: suspend () -> Unit,
) {
    val (displayTitle, cmdTag) = splitHelpTitleAndCmd(entry)
    val descLine = entry.description.trim().replace('\n', ' ')
    val spotlightTag = when {
        cmdTag == "/votetutorial" -> "必看"
        highlightBindEmail && cmdTag == "/bindemail" -> "奖励"
        else -> null
    }
    val isSpotlight = spotlightTag != null
    buttonTable(
        style = if (isSpotlight) MenuV4Theme.SURFACE_CARD else "flatBordert",
        margin = if (isSpotlight) 0f else 10f,
        action = action(actionId) { onInvoke() },
        cell = { growX(); minHeight(52f); padBottom(5f) },
    ) {
        if (isSpotlight) {
            image("whiteui", width = 3f, scaling = Scaling.stretch, color = MenuV4Theme.ACCENT, cell = { fillY() })
        }
        table(align = "left", cell = { growX(); if (isSpotlight) pad(10f, 11f) }) {
            table(cell = { growX() }) {
                if (spotlightTag != null) {
                    pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, spotlightTag),
                        bgColor = MenuV4Theme.PILL_ACCENT_BG,
                        padH = 6f,
                        padV = 1f,
                        cell = { padRight(6f) },
                    )
                }
                label(
                    displayTitle,
                    align = "left",
                    wrap = true,
                    cell = { growX() },
                )
                if (!entry.badge.isNullOrBlank()) {
                    pillTag(
                        text = MenuV4Theme.tint(entry.badgeColor ?: MenuV4Theme.TEXT_SECONDARY, entry.badge),
                        bgColor = entry.badgeBg ?: MenuV4Theme.PILL_MUTED_BG,
                        padH = 6f,
                        padV = 1f,
                        cell = { padLeft(8f) },
                    )
                }
                if (cmdTag != null) {
                    monoLabel(
                        text = cmdTag,
                        color = MenuV4Theme.TEXT_SECONDARY,
                        align = "right",
                        cell = { padLeft(if (!entry.badge.isNullOrBlank()) 8f else 12f) },
                    )
                }
            }
            if (descLine.isNotEmpty()) {
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, descLine),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padTop(3f) },
                )
            }
        }
    }
}

private suspend fun openPagedHelpEntryList(
    player: Player,
    titleText: String,
    messageText: String,
    loadPage: suspend (Int, Int, String) -> HelpEntryPage,
    openRoot: (suspend () -> Unit)? = null,
    initialPage: Int = 1,
    initialQuery: String = "",
    searchable: Boolean = true,
) {
    MenuV4.open(
        player = player,
        title = titleText,
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var curPage by state(initialPage.coerceAtLeast(1))
        var curQuery by state(initialQuery.trim())
        var currentPageData = loadPage(curPage, HELP_V4_PAGE_SIZE, curQuery)
        curPage = currentPageData.page

        ui {
            val selfMenu = this@open
            val submitSearch = action("raw_help_search") { res ->
                curQuery = res.string("rawHelpSearch", curQuery).trim()
                curPage = 1
                selfMenu.refresh()
            }
            val clearSearch = action("raw_help_clear") {
                curQuery = ""
                curPage = 1
                selfMenu.refresh()
            }

            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar(titleText)
                    row()
                } else if (openRoot != null) {
                    table(cell = { growX(); padBottom(4f) }) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回帮助中心"),
                            icon = "leftSmall",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.ACCENT_SOFT,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = action("raw_help_root") {
                                selfMenu.close()
                                launch(Dispatchers.game) { openRoot() }
                            },
                            cell = { height(36f) },
                        )
                        space(growX = true)
                    }
                    row()
                }
                if (searchable) {
                    searchBar(
                        fieldId = "rawHelpSearch",
                        value = curQuery,
                        hint = "筛选指令名、别名或说明...",
                        maxLength = 32,
                        onSubmit = submitSearch,
                        onClear = clearSearch,
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                }
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            region("rawHelpBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) }) {
                val pageData = currentPageData
                curPage = pageData.page

                val summary = if (curQuery.isNotBlank()) {
                    "${MenuV4Theme.tint(MenuV4Theme.INFO, "“${compactText(curQuery, 18)}”")}  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "|")}  " +
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "共匹配 ${pageData.total} 条")
                } else {
                    "[green]共 ${pageData.total} 条[]  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "|")}  " +
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, messageText)
                }
                label(summary, align = "left", wrap = true, cell = { growX(); padTop(3f); padBottom(5f) })
                row()

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = 590f, compactWidth = 420f) {
                        if (pageData.items.isEmpty()) {
                            emptyState(
                                message = if (curQuery.isNotBlank()) {
                                    "[yellow]未找到匹配“${compactText(curQuery, 22)}”的指令"
                                } else {
                                    "[yellow]该分类当前没有可用条目"
                                },
                                icon = "list",
                                actionText = if (curQuery.isNotBlank()) "清空筛选" else null,
                                onAction = clearSearch,
                            )
                        } else {
                            pageData.items.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                val snapPage = pageData.page
                                val snapQuery = curQuery
                                helpEntryRow(item, "raw_item_$idx") {
                                    MenuNav.push(player, "返回$titleText") {
                                        launch(Dispatchers.game) {
                                            openPagedHelpEntryList(
                                                player, titleText, messageText, loadPage, openRoot,
                                                snapPage, snapQuery, searchable,
                                            )
                                        }
                                    }
                                    selfMenu.close()
                                    item.action?.invoke() ?: item.runCommand?.let { runHelpCommand(player, it) }
                                }
                            }
                        }
                    }
                }

                if (pageData.totalPage > 1) {
                    row()
                    pagerBar(
                        page = pageData.page,
                        totalPages = pageData.totalPage,
                        onPrev = action("raw_prev") {
                            if (pageData.page > 1) {
                                curPage = pageData.page - 1
                                currentPageData = loadPage(curPage, HELP_V4_PAGE_SIZE, curQuery)
                                curPage = currentPageData.page
                                selfMenu.updateRegion("rawHelpBody")
                            }
                        },
                        onNext = action("raw_next") {
                            if (pageData.page < pageData.totalPage) {
                                curPage = pageData.page + 1
                                currentPageData = loadPage(curPage, HELP_V4_PAGE_SIZE, curQuery)
                                curPage = currentPageData.page
                                selfMenu.updateRegion("rawHelpBody")
                            }
                        },
                        extraText = "共 ${pageData.total} 条",
                    )
                }
            }
        }
    }
}

private suspend fun openRawHelpMenu(
    player: Player,
    sortedCommands: List<CommandInfo>,
    commandSignature: Int,
    prefix: String,
    showAll: Boolean,
    initialPage: Int,
    openRoot: (suspend () -> Unit)? = null,
    commandContext: CommandContext,
) {
    val isVote = isVoteHelpPrefix(prefix)
    openPagedHelpEntryList(
        player = player,
        titleText = when {
            isVote -> "投票指令"
            prefix.isEmpty() || prefix == "/" -> "完整指令列表"
            else -> "指令列表：$prefix"
        },
        messageText = if (isVote) "点击条目快捷输入或发起投票" else "点击条目直接执行或补全参数",
        loadPage = { requestPage, pageSize, keyword ->
            val q = keyword.trim()
            val commandPage = if (q.isEmpty()) {
                commandContext.visibleHelpCommandPageCached(
                    player,
                    commandSignature,
                    sortedCommands,
                    showAll,
                    requestPage,
                    pageSize,
                    "raw:${prefix.ifBlank { "/" }}",
                )
            } else {
                commandContext.visibleHelpCommandPage(sortedCommands, showAll, requestPage, pageSize) { info ->
                    containsHelpKeyword(
                        q,
                        info.name,
                        info.aliases.joinToString(" "),
                        info.usage,
                        info.description.toString(),
                        info.script?.id.orEmpty(),
                    )
                }
            }
            HelpEntryPage(
                commandPage.items.map { rawCommandEntry(player, prefix, it, showAll) },
                commandPage.page,
                commandPage.totalPage,
                commandPage.total,
            )
        },
        openRoot = openRoot,
        initialPage = initialPage,
    )
}

private suspend fun openHelpRoot(
    player: Player,
    sortedCommands: List<CommandInfo>,
    commandSignature: Int,
    commandByName: Map<String, CommandInfo>,
    showAll: Boolean,
    canSeeAdminHelp: Boolean,
    commandContext: CommandContext,
    initialTab: Int = HELP_TAB_PLAYER,
    initialPage: Int = 1,
    initialKeyword: String = "",
) {
    val usedNames = (playerHelpEntries + voteHelpEntries + adminHelpEntries)
        .mapNotNull { it.commandName?.lowercase() }
        .toSet() + setOf("shop", "skill", "wiki", "help")

    val playerEntries = commandContext.buildConfiguredEntries(playerHelpEntries, commandByName, player)
    val voteEntries = commandContext.buildConfiguredEntries(voteHelpEntries, commandByName, player)
    val adminEntries = if (canSeeAdminHelp) commandContext.buildConfiguredEntries(adminHelpEntries, commandByName, player) else emptyList()
    val highlightBindEmail = runCatching { unboundEmailChecker?.invoke(player) == true }.getOrDefault(false)

    val tabKeyMap = linkedMapOf(
        "player" to HELP_TAB_PLAYER,
        "vote" to HELP_TAB_VOTE,
    ).apply {
        if (canSeeAdminHelp) put("admin", HELP_TAB_ADMIN)
        put("other", HELP_TAB_OTHER)
        put("all", HELP_TAB_ALL)
    }
    fun keyOfTab(t: Int): String = tabKeyMap.entries.firstOrNull { it.value == t }?.key ?: "player"

    val tabChips = buildList {
        add(MenuV4Chip("player", "玩家", "players"))
        add(MenuV4Chip("vote", "投票", "ok"))
        if (canSeeAdminHelp) add(MenuV4Chip("admin", "管理", "admin"))
        add(MenuV4Chip("other", "其他", "list"))
        add(MenuV4Chip("all", "全部", "bookOpen"))
    }

    MenuV4.open(
        player = player,
        title = "MDT 帮助中心",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var tab by state(if (initialTab == HELP_TAB_ADMIN && !canSeeAdminHelp) HELP_TAB_PLAYER else initialTab)
        var page by state(initialPage.coerceAtLeast(1))
        var searchKeyword by state(initialKeyword.trim())
        var cachedSearchKeyword by state("")
        var cachedSearchResults by state(emptyList<HelpMenuEntry>())
        var cachedOtherPage by state<Pair<Int, HelpEntryPage>?>(null)
        var cachedAllPage by state<Pair<Int, HelpEntryPage>?>(null)

        suspend fun loadCurrentTabData(targetTab: Int, targetPage: Int, targetKw: String): HelpEntryPage =
            if (targetKw.isNotBlank()) {
                if (targetKw != cachedSearchKeyword) {
                    cachedSearchResults = commandContext.searchHelpEntries(
                        player, targetKw, sortedCommands, commandByName, canSeeAdminHelp,
                    )
                    cachedSearchKeyword = targetKw
                }
                val (p, tp) = calPage(targetPage, HELP_V4_PAGE_SIZE, cachedSearchResults.size)
                HelpEntryPage(
                    cachedSearchResults.drop((p - 1) * HELP_V4_PAGE_SIZE).take(HELP_V4_PAGE_SIZE),
                    p, tp, cachedSearchResults.size,
                )
            } else when (targetTab) {
                HELP_TAB_VOTE -> {
                    val (p, tp) = calPage(targetPage, HELP_V4_PAGE_SIZE, voteEntries.size)
                    HelpEntryPage(voteEntries.drop((p - 1) * HELP_V4_PAGE_SIZE).take(HELP_V4_PAGE_SIZE), p, tp, voteEntries.size)
                }
                HELP_TAB_ADMIN -> {
                    val (p, tp) = calPage(targetPage, HELP_V4_PAGE_SIZE, adminEntries.size)
                    HelpEntryPage(adminEntries.drop((p - 1) * HELP_V4_PAGE_SIZE).take(HELP_V4_PAGE_SIZE), p, tp, adminEntries.size)
                }
                HELP_TAB_OTHER -> {
                    cachedOtherPage?.takeIf { it.first == targetPage }?.second ?: run {
                        val cp = commandContext.visibleHelpCommandPageCached(
                            player, commandSignature, sortedCommands, false, targetPage, HELP_V4_PAGE_SIZE,
                            "other:${usedNames.hashCode()}",
                        ) { it.name.lowercase() !in usedNames && it.name.lowercase() != "help" }
                        HelpEntryPage(cp.items.map { rawCommandEntry(player, "/", it, false) }, cp.page, cp.totalPage, cp.total)
                            .also { cachedOtherPage = it.page to it }
                    }
                }
                HELP_TAB_ALL -> {
                    cachedAllPage?.takeIf { it.first == targetPage }?.second ?: run {
                        val cp = commandContext.visibleHelpCommandPageCached(
                            player, commandSignature, sortedCommands, showAll, targetPage, HELP_V4_PAGE_SIZE, "raw:/",
                        )
                        HelpEntryPage(cp.items.map { rawCommandEntry(player, "/", it, showAll) }, cp.page, cp.totalPage, cp.total)
                            .also { cachedAllPage = it.page to it }
                    }
                }
                else -> {
                    val (p, tp) = calPage(targetPage, HELP_V4_PAGE_SIZE, playerEntries.size)
                    HelpEntryPage(playerEntries.drop((p - 1) * HELP_V4_PAGE_SIZE).take(HELP_V4_PAGE_SIZE), p, tp, playerEntries.size)
                }
            }

        var currentPageData = loadCurrentTabData(tab, page, searchKeyword)
        page = currentPageData.page

        ui {
            val selfMenu = this@open
            fun jumpToCommand(command: String) {
                val snapTab = tab
                val snapPage = page
                val snapKw = searchKeyword
                MenuNav.push(player, "返回帮助中心") {
                    launch(Dispatchers.game) {
                        openHelpRoot(
                            player, sortedCommands, commandSignature, commandByName,
                            showAll, canSeeAdminHelp, commandContext, snapTab, snapPage, snapKw,
                        )
                    }
                }
                selfMenu.close()
                launch(Dispatchers.game) { runHelpCommand(player, command) }
            }

            val submitSearch = action("help_search") { res ->
                val kw = res.string("helpSearch", searchKeyword).trim()
                searchKeyword = kw
                page = 1
                selfMenu.refresh()
            }
            val clearSearch = action("help_clear") {
                searchKeyword = ""
                page = 1
                selfMenu.refresh()
            }

            val quickDefs = listOf(
                Triple("q_skill", "技能" to ("play" to MenuV4Theme.ACCENT), "skill" to "技能系统暂未开放"),
                Triple("q_shop", "商店" to ("box" to MenuV4Theme.ACCENT), "shop" to "商店系统暂未开放"),
                Triple("q_posts", "帖子" to ("chat" to MenuV4Theme.INFO), "posts" to "帖子系统暂未开放"),
                Triple("q_wiki", "Wiki" to ("book" to MenuV4Theme.INFO), "wiki" to "Wiki列表暂未开放"),
            )
            val quickActions = quickDefs.associate { (id, _, cmdPair) ->
                id to action(id) {
                    if (cmdPair.first in commandByName) jumpToCommand("/${cmdPair.first}")
                    else MenuV4Toast.info(player, "[yellow]${cmdPair.second}", 2.5f)
                }
            }

            fun UiContainerScope.renderQuickButtons(cols: Int) {
                table(cell = { growX(); padBottom(4f) }) {
                    defaults { height(40f); pad(3f); uniformX(); growX() }
                    quickDefs.forEachIndexed { idx, (id, meta, _) ->
                        if (idx > 0 && idx % cols == 0) row()
                        iconTextButton(
                            text = meta.first,
                            icon = meta.second.first,
                            iconSize = 18f,
                            iconGap = 7f,
                            iconColor = meta.second.second,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = quickActions[id],
                        )
                    }
                }
            }

            table(cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("帮助中心")
                    row()
                }
                searchBar(
                    fieldId = "helpSearch",
                    value = searchKeyword,
                    hint = "搜索指令名、别名或中文说明...",
                    maxLength = 32,
                    onSubmit = submitSearch,
                    onClear = clearSearch,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                // 宽屏 4 列单行直达，窄屏自动切为齐整 2×2（杜绝参差折行与拥挤 5 列）
                condition("width >= 600", cell = { growX() }) { renderQuickButtons(4) }
                condition("width < 600", cell = { growX() }) { renderQuickButtons(2) }
                row()
                filterChipBar(
                    chips = tabChips,
                    selectedKeys = if (searchKeyword.isNotBlank()) emptySet() else setOf(keyOfTab(tab)),
                    group = "helpTabGroup",
                    idPrefix = "htab_",
                    style = "flatTogglet",
                    chipHeight = 36f,
                    onSelect = { key, _ ->
                        val nextTab = tabKeyMap[key] ?: HELP_TAB_PLAYER
                        val hadSearch = searchKeyword.isNotBlank()
                        tab = nextTab
                        page = 1
                        searchKeyword = ""
                        if (hadSearch) {
                            selfMenu.refresh()
                        } else {
                            currentPageData = loadCurrentTabData(tab, page, "")
                            page = currentPageData.page
                            selfMenu.updateRegion("helpBody")
                        }
                    },
                    cell = { growX(); padBottom(3f) },
                )
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            region("helpBody", align = "top", cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) }) {
                val pageData = currentPageData
                val tip = if (searchKeyword.isNotBlank()) {
                    "${MenuV4Theme.tint(MenuV4Theme.INFO, "搜索“${compactText(searchKeyword, 18)}”")}  " +
                        "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "|")}  " +
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "找到 ${pageData.total} 项可用指令")
                } else {
                    val label = when (tab) {
                        HELP_TAB_VOTE -> "投票指令 · 点击发起或查看用法"
                        HELP_TAB_ADMIN -> "管理与高信任指令 · 仅显示你有权限的项"
                        HELP_TAB_OTHER -> "未归类的可用指令"
                        HELP_TAB_ALL -> "全部可用指令"
                        else -> "玩家常用功能 · 点击直接打开或执行"
                    }
                    "[green]共 ${pageData.total} 项[]  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "|")}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, label)}"
                }
                label(tip, align = "left", wrap = true, cell = { growX(); padTop(3f); padBottom(5f) })
                row()

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = 590f, compactWidth = 420f) {
                        if (pageData.items.isEmpty()) {
                            emptyState(
                                message = if (searchKeyword.isNotBlank()) {
                                    "[yellow]未找到匹配“${compactText(searchKeyword, 24)}”且你当前可用的指令"
                                } else {
                                    "[yellow]该分类当前没有可用条目"
                                },
                                icon = "list",
                                actionText = if (searchKeyword.isNotBlank()) "清空搜索" else null,
                                onAction = clearSearch,
                            )
                        } else {
                            pageData.items.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                val snapTab = tab
                                val snapPage = pageData.page
                                val snapKw = searchKeyword
                                helpEntryRow(item, "hitem_$idx", highlightBindEmail = highlightBindEmail) {
                                    MenuNav.push(player, "返回帮助中心") {
                                        launch(Dispatchers.game) {
                                            openHelpRoot(
                                                player, sortedCommands, commandSignature, commandByName,
                                                showAll, canSeeAdminHelp, commandContext, snapTab, snapPage, snapKw,
                                            )
                                        }
                                    }
                                    selfMenu.close()
                                    item.action?.invoke() ?: item.runCommand?.let { runHelpCommand(player, it) }
                                }
                            }
                        }
                    }
                }

                if (pageData.totalPage > 1) {
                    row()
                    pagerBar(
                        page = pageData.page,
                        totalPages = pageData.totalPage,
                        onPrev = action("help_prev") {
                            if (pageData.page > 1) {
                                page = pageData.page - 1
                                currentPageData = loadCurrentTabData(tab, page, searchKeyword)
                                page = currentPageData.page
                                selfMenu.updateRegion("helpBody")
                            }
                        },
                        onNext = action("help_next") {
                            if (pageData.page < pageData.totalPage) {
                                page = pageData.page + 1
                                currentPageData = loadCurrentTabData(tab, page, searchKeyword)
                                page = currentPageData.page
                                selfMenu.updateRegion("helpBody")
                            }
                        },
                        extraText = "每页 $HELP_V4_PAGE_SIZE 项",
                    )
                }
            }
        }
    }
}

onEnable {
    val bak = Commands.helpOverwrite
    onDisable { Commands.helpOverwrite = bak }
    Commands.helpOverwrite = impl@{ cmds, showAll, page ->
        val player = player ?: return@impl

        if (markHelpOpenTooFast(player)) CommandInfo.Return()
        val commandContext = context
        val snapshot = commandSnapshot(cmds)
        if (!topLevelHelpPrefix(prefix) || showAll || page != 1) {
            openRawHelpMenu(player, snapshot.commands, snapshot.signature, prefix, showAll, page, null, commandContext)
        } else {
            val canSeeAdminHelp =
                      hasPermission("wayzer.admin.security") ||
                    hasPermission("wayzer.admin.serverFeatures") ||
                    hasPermission("wayzer.maps.host") ||
                    hasPermission("wayzer.admin.trustPoint") ||
                      hasPermission("wayzer.admin.account") ||
                      hasPermission("wayzer.admin.forceOb") ||
                      hasPermission("wayzer.admin.forceObClean") ||
        hasPermission("wayzer.admin.ipguard") ||
        hasPermission("wayzer.admin.ipAccessGuard") ||
        hasPermission("wayzer.admin.serverDescription") ||
        hasPermission("wayzer.admin.soundEffect") ||
        hasPermission("wayzer.admin.music") ||
        hasPermission("wayzer.admin.setBlock") ||
                      hasPermission("wayzer.admin.fill") ||
                      hasPermission("wayzer.admin.effect") ||
                      hasPermission("suffix.admin") ||
                      hasPermission("wayzer.admin.kill") ||
                      hasPermission("wayzer.admin.logicDraw") ||
                      hasPermission("wayzer.admin.blockBan") ||
                      hasPermission("wayzer.admin.banList") ||
                      hasPermission("wayzer.admin.security") ||
                      hasPermission("wayzer.ext.team.change") ||
                      hasPermission("wayzer.map.adaptivePlayerLimit") ||
                      hasPermission("wayzer.map.resourceProxy") ||
                      hasPermission("scriptAgent.admin")
            openHelpRoot(player, snapshot.commands, snapshot.signature, snapshot.byName, showAll, canSeeAdminHelp, commandContext)
        }
        CommandInfo.Return()
    }
}

listen<EventType.PlayerLeave> {
    lastHelpOpenAt.remove(it.player.uuid())
}

command("uimode", "切换手机横屏菜单适配模式") {
    aliases = listOf("横屏模式", "手机横屏")
    usage = "[auto|on|off]"
    attr(ClientOnly)
    body {
        val p = player!!
        val argMode = arg.firstOrNull()?.trim()?.lowercase()
        val next = when (argMode) {
            null, "", "toggle" -> MenuV4.toggleMobileLayoutMode(p)
            "auto", "自动" -> MenuV4MobileLayoutMode.AUTO.also { MenuV4.setMobileLayoutMode(p, it) }
            "on", "1", "true", "landscape", "开", "横屏" -> MenuV4MobileLayoutMode.LANDSCAPE.also { MenuV4.setMobileLayoutMode(p, it) }
            "off", "0", "false", "standard", "关", "原版" -> MenuV4MobileLayoutMode.STANDARD.also { MenuV4.setMobileLayoutMode(p, it) }
            else -> returnReply("[yellow]用法：/uimode [auto|on|off]（不填参数直接切换开/关）".with())
        }
        val active = MenuV4.isMobileLayoutActive(p)
        val modeLabel = when (next) {
            MenuV4MobileLayoutMode.AUTO -> if (active) "自动（手机端已启用横屏适配）" else "自动（桌面端使用标准布局）"
            MenuV4MobileLayoutMode.LANDSCAPE -> "已开启手机横屏适配（弹窗可滚 + 整页一体滚动）"
            MenuV4MobileLayoutMode.STANDARD -> "已切回原版标准布局"
        }
        returnReply((if (active) "[green]菜单布局：{msg}" else "[yellow]菜单布局：{msg}").with("msg" to modeLabel))
    }
}
