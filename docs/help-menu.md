# `/help` 分区帮助菜单

## 入口

- `/help`：打开新版分区帮助菜单。
- `/helps`：`/help` 的兼容别名。
- `/help <页码>`：打开传统完整指令列表的指定页。
- `/help -v`：在有 `command.detail` 权限时打开带详细信息的完整指令列表。
- `/vote`：打开投票子指令列表；每项只显示一行带颜色的简短说明和一行完整指令，普通视图不再堆叠别名/脚本等低频信息。

## 当前分区

- **玩家指令**：账号注册/登录/改密/注销、玩家信息、私聊、成就、排行榜、帖子列表、Wiki、Tips提示、服务器点歌、称号、随机变换形态、认可、MDC查询/转账/红包、资历等级/在线时长、地图列表/详情、集合、PVP全体聊天、观察者、跨服传送、积分板、语言、历史查询、自动存档槽、颜色/粒子/像素画工具、服务器状态、估算上行、服务器压力、3+队伍管理等常用玩家功能。
- **投票指令**：`/vote` 入口及投降/结束、立即换图（51%同意）、下次自动轮换地图（51%同意）、回档、踢出、旧 `/votekick` 兼容、强制观战、创建存档、跳波、暂停/调整/取消暂停波次、清理建筑记录、自定义文本投票、外部 CP 加载/卸载、banmap、今日 PVP、性能优化、暂停/继续游戏、投票击杀单位、标准无限火力/无限火力promax、反应堆爆炸开关、当前局纯净模式开关、一票否决等相关入口。
- **帖子列表**：快捷打开 `/posts`，作为根菜单直接入口。
- **商店列表**：快捷打开 `/shop`。
- **技能指令**：快捷打开 `/skill`。
- **管理指令**：仅显示当前玩家有权限看到的管理项，例如安全风控、服务器功能设置、数据库业务总开关与九个子开关、管理员频道、服务器介绍轮播、服务器小音效、服务器点歌、管理员技能入口、设置脚下方块/地板、区域填充、单位效果、名字后缀标记、击杀/传送选择器单位、封禁账号/IP、最近玩家面板、CP列表/外部CP、世界处理器/静默世界处理器、换图、资源站代理、加载/关闭/查看地图脚本、结束游戏、强制观战、强制观战高人数清理、禁言/禁建、信任等级/资历等级/在线时长/MDC/账号/IP防熊/地区查询/地图筛选/性能优化管理、暂停/继续游戏、上行预算、服务器压力、人数上限、Wiki/帖子保护与回收站、ScriptAgent 脚本控制等。
- **其他指令**：点击后动态加载当前可见但尚未纳入固定分区的指令。
- **Wiki列表**：快捷打开 `/wiki`；如果脚本未加载才会提示暂未开放。
- **搜索指令**：输入指令名、别名、中文说明、usage 或脚本 ID 关键字，列出当前玩家实际有权查看/使用的匹配项。
- **完整指令列表**：点击后动态加载传统完整列表兜底入口。

## 性能注意

- 顶层 `/help` 只构建固定分区，不再立即扫描全部命令权限，避免菜单打开时造成全服卡顿。
- “其他指令”和“完整指令列表”仍需要扫描当前可见命令，因此只在玩家点击对应入口时懒加载。
- “其他指令”和“完整指令列表”只构建当前页按钮/文本，不再提前把全部指令转成菜单选项。
- “搜索指令”只在玩家主动输入关键字后扫描，并复用指令自身的 `Hidden` / Permission 可见性判断；普通玩家不会因搜索看到仅4级/admin可用的管理指令，有限协管也只会看到自身实际权限项。
- 搜索会动态扫描根指令的名称、别名、描述、usage 与脚本 ID；因此新增普通根指令只要正确填写描述/别名/权限，就会自动进入搜索，不需要每次修改搜索脚本或新建专项文档。只有未来引入非根指令/特殊容器时，才需单独设计索引适配。
- 固定分区条目会在标题前显示对应快捷指令，例如 `/account,账号系统`；完整指令列表只显示“指令（别名）/ 用法”，不再把长描述塞进按钮，避免菜单过宽。
- `/vote` 子指令列表额外按投票类型着色：例如踢出/结束类偏 `[red]`，地图/存档类偏 `[green]`，CP 类偏 `[purple]`，SuperChat 为 `[pink]`；用法行保留 `[status]`、`[波数]` 等可选参数，仅清理真正的颜色标记。
- 玩家指令/管理指令固定分区的标题已加入颜色辅助阅读：`[cyan]` 偏核心/安全入口，`[pink]` 偏内容/社区展示，`[green]` 偏地图/服务器运维与状态，`[yellow]` 偏等级/资料/经济，`[red]` 偏处罚或危险操作，`[light_gray]` 偏底层低频工具。
- 权限判断在单次页面构建中按权限节点缓存，减少同一页刷新时的重复权限检查开销。
- 如果后续添加新的长文本/大列表菜单，应优先分页、懒加载，不要在游戏主线程一次性生成所有内容。
- 新增指令一律要进对应分区并分类：`/quickops` 放在**管理指令**分区首位；
  `/votestartban`（禁止发起投票）、`/voteunban`（解除禁止投票）、`/votelist`（禁止投票名单）放在管理分区
  禁封相关条目附近；`/vote sc` 的条目在**投票指令**分区，用法行已更新为 `[文字] [秒数]`。

## 维护方式

> **AI Agent 视觉自检**：修改 `/help` 分区文案、颜色标记或旧式 `MenuBuilder` / `MenuV2` 菜单后，请运行
> `pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/help" -Clicks "text:玩家指令,next" -DebugOverlay -AutoStart`（或 `-Suite v2`），
> 直接查看 `.scratch/menu-preview/` 生成的多视口 PNG 拼图与 `lint.json`，核对 400×50 按钮是否折行裁切、颜色标记是否生效（如 `[lightgray]` 而非 `[light_gray]`）。详见 [../tools/menu-preview/README.md](../tools/menu-preview/README.md)。

分区表在：

```text
mdtserver/config/scripts/coreMindustry/menu.kts
```

新增常用指令后，建议把它加入对应的 `playerHelpEntries`、`voteHelpEntries` 或 `adminHelpEntries`。

注意：`MenuBuilder` 的按钮回调不会保留 `/help` 命令处理时的 `CommandContext` 隐式上下文；需要在命令处理阶段把权限/可见指令加载逻辑显式封装后传给菜单，避免帮助菜单脚本编译失败并引发依赖脚本反复加载。

本次已接入：

- `/points`、`/pay`、`/redpacket`、`/grab`：MDC查询、转账与红包；单个红包最多 500 MDC；MDC变动时会私聊提示本人。
- `/seniority`、`/资历`、`/playtime`：查看资历等级、累计在线时长与下一资历等级条件。
- `/register`、`/login`、`/bindemail`、`/logout`、`/changepassword`、`/deleteownaccount`：主服注册与老号补绑使用 QQ 邮箱验证码（已移除 `/captcha`，登录无需验证码）；分服 `mdc-do` 不部署邮箱绑定，保留 `/captcha`。
- `/msg`、`/r`：私聊与回复最近私聊对象。
- `/rank`：排行榜入口，查看MDC、帖子、赞踩、认可排行。
- `/tips`：玩家随机 Tips。
- `/playerinfo`、`/pinfo`：打开玩家信息/交互面板。直接强制未登录游客观战由信任2级提高到3级；非管理员成功操作后默认120秒冷却，且只能解除自己通过面板施加的记录。
- `/music`、`/点歌`、`/bgm`：服务器点歌菜单；`/music vote <网易云歌曲/DJ ID或分享链接>` 或直接输入ID/链接会发起60秒点歌投票，点歌投票期间会阻止其他普通投票发起；玩家像标准投票一样直接在聊天发送单个 `1` / `.` / `0` 表示同意/中立/拒绝（也兼容 `/music yes|neutral|no`）。只有同意者进入排队同步队列，同步完成后才播放。点歌冷却的同意率只按已经明确表态的玩家计算，未表态玩家单独显示但不进入分母。`/music stop` 停止自己的当前音乐；3++可使用 `/music stopall|cancel` 停止全服音乐/取消投票，仅4级/admin可 `/music limit size|duration|cache <值>` 修改限制。
- `/tipadmin`：管理 Tips 内容。
- `/vote nextmap <地图ID> [@map[...]]`：无参需51%同意，带 DP/标签参数需80%同意；投票通过后在下一次自动轮换地图时换到指定地图并应用所选启动参数；期间手动换图不会清空该计划。
- `/vote perf`、`/vote xperf`：投票开启/关闭保守/实验性性能优化。
- `/vote pause`、`/vote resume`：投票暂停/继续当前游戏。
- `/vote gameOver`、`/vote rollback`、`/vote skipWave`、`/vote clear`、`/vote text`：常用基础投票入口。
- `/vote map <地图ID> [@map[dp=...,unlimited=true,pure=false]]`：无参/空块需51%同意（5赞/5反不通过，需超过半数），带 DP 或标签参数需80%同意；采用 Minecraft 风格 `@map[...]`（别名 `@opt[...]`）指定本局外部 DP（编号/文件名，含空格可加引号）与地图标签开关（`pure`/`unlimited`/`flood`/`hybrid`/`noSkills` 等，支持 `!标签` 取反，详见 `docs/map-dp-tags.md`）。
- `/vote pauseWave [秒数]`、`/vote setWave <波次>`、`/vote resumeWave`：投票暂停波次（70%同意）、调整当前波次或取消暂停波次；PVP 模式禁用波次控制。
- `/vote cp load <文件名|编号>`、`/vote cp unload <文件名|编号|all>`：投票加载/热重载或卸载 `scripts/external-cp/` 下的外部 JSON/HJSON/JSON5 CP 或 v159 Data Assets ZIP，加载/卸载均需 70% 同意；超过慢同步阈值的大文件会拉长分批同步间隔而非直接拒绝。
- `/vote reactor <on|off|status>`：投票开启/关闭反应堆爆炸或查看当前状态。
- `/vote pure`、`/vote pureoff`：投票立即开启/关闭当前这局纯净模式，不再排队未来局数；关闭会恢复开启前的技能限制标签。
- `/votekick <玩家>`：兼容旧原版入口，已归入投票指令分区；内部仍重定向到强制观战投票。
- `/vote sc [文字] [秒数]`：SuperChat 中屏醒目留言（不发起实际投票）；1级信任以上、冷却2分钟。
  秒数为**屏幕中央停留时间**，缺省 3 秒、**最多 5 秒**（超出按 5 秒处理）；为保证到点收起，
  服务端用 `setHudText` 定时刷新并在到时 `hideHudText`（原版 `announce` 的时长由客户端决定、服务端无法指定）。
- `/votestartban <玩家id|三位id> [理由]`（别名 `禁投票`/`禁止投票`/`voteban`）：**3++/4级**禁止指定玩家发起投票；
  也可在**玩家信息菜单**（双击玩家）里一键"禁止ta发起投票"/"解除禁止发起投票"。
  只拦截"发起投票"，不影响该玩家参与别人发起的投票；状态经脚本 config 持久化，跨重启保留。
- `/voteunban <玩家id|三位id>`（别名 `解禁投票`/`解除禁止投票`）：解除上述限制。
- `/votelist`（别名 `禁投票名单`/`votebanlist`）：查看当前被禁止发起投票的玩家与理由。
- `/votednd [on|off|status]`（别名 `投票免打扰`/`免打扰`/`dnd`）：投票免打扰开关，无参切换；**开启后收到投票时自动投中立、跳过弹窗**
  （可随时用 `/votednd status` 查看当前状态；本人发起的投票与已投过的票不受影响）。
- `/votetutorial`（别名 `投票教程`/`votehelp`）：重新打开 **8 页**新手投票教程（含「检举 — 对方滥用权力时怎么办」页：
  两种检举入口、投票类需选理由、1天+额外1天、3次/6次规则、**仅已绑定玩家可发起/参与、需 75% 赞成**）；
  **已登录且未完成教程的玩家进服会自动弹窗，完成前不能参与或发起投票，完成后立即放行**，已完成过教程的玩家不受影响；
  **游客不弹窗、也没有投票权**（收不到投票弹窗、票数不计、发起投票被拦；会话中登录后若未完成教程会被补弹，完成即可投票）。
- `/punishreport`（别名 `/检举`）：**被权限直接限制（禁言/强制观战/禁建）或被投票限制成功后**发起检举投票自救——
  直接限制在弹窗中可直接发起；投票限制（`/vote ob`、`/vote mute`）需先选理由（对方恶意投票/对方投错了/对方判断错了/自定义）。
  **仅已绑定（已登录账号）玩家可发起/参与投票、需 75% 赞成；被检举者本人不能投票**（2026-10-26 检举收拢）。
  规则：每次检举成功禁施罚者**直接限制 1 天**；来源为投票限制则**额外禁发起限制类投票 1 天**；累计被成功检举 **≥3 次永久禁直接限制**、
  **≥6 次永久禁发起限制类投票**（3++/4 管理员豁免，自救 quitOb/quitMute 不受限）。弹窗关闭后可用本命令重开；
  `/punishreport bans` 查看检举封禁名单与双封禁剩余（3++ 可查，4 级可清除记录与成功次数）。
- `/vote quitMute`（子指令，别名 `解除禁言`/`解禁`）：**被禁言者本人**发起解除禁言投票（默认 50% 同意通过）；
  **只解除临时禁言**，永久禁言会被拒绝并提示联系管理员（管理员层级以下施加的惩罚可用 `/punishreport` 检举）；
  被禁止发起投票/被强制观战（已登录账号）时也可用此自救入口；游客需先登录。
- `/quickops`（别名 `快捷操作`/`协管菜单`/`qops`/`opmenu`）：**3++/4级快捷操作菜单**。
  列出当前**全部投票项**（含各脚本新增的项，自动同步；按名称排序，每页 8 项分页），点击即**直接执行**，无需发起投票与他人同意；
  执行走 `RootCommands.handleInput`，与玩家手打 `/vote <子项>` 完全同路径，权限照常校验；
  需要参数的项（usage 带 `<>`/`[]`）不在菜单内空参数执行，而是提示改用指令补参数。
- `/perf`、`/xperf`：3+级/管理员管理性能优化。
- `/traffic`、`/pressure`、`/tickwatchdog`、`/gamepause`：查看上行/压力、主线程卡顿诊断、设置 TPS 压力阈值与管理暂停状态。
- `/ipguard`、`/ipregion`：IP防熊管理与玩家地区查询。
- `/security`：安全风控管理，查看/设置风控模式、IP封禁、聊天/菜单/连接限速状态；3++协管与4级/admin完全相同（完全开放：普通/增强风控、重置、手动封禁/解封IP、今日游客观战开关等全部可用）。
- `/doswhitelist`（别名 `dos白名单`/`ip白名单`/`doswl`）：**4级/admin**维护「DOS 反DOS误拉黑」受信任 IP 白名单——大NAT出口被内核标记为潜在DOS攻击时自动解除；
  子命令 `list`｜`add <ip或CIDR> [备注]`｜`remove <序号或ip>`｜`clear confirm`｜`status`｜`check <ip>`；支持单 IPv4 与 `/8`~/32 CIDR（IPv6 精确匹配）；
  **只解除 DOS 黑名单**，不解 ban/不影响其它风控；白名单 IP 会绕过内核反 DOS，请只对可信大NAT/机房出口配置（详见 `dos-ip-whitelist.md`）。
- `/ipaccess`（别名 `ip准入`/`机房拦截`/`ipaccessguard`）：**4级/admin**的 IP 准入风控——连接来源 IP 命中机房/数据中心/云厂商/VPN 服务商/Tor 出口段时**直接拒绝入服**；
  子命令 `status`｜`check <ip>`｜`reload`｜`update [类别]`｜`mode log|reject`｜`on|off`｜`allow <ip或CIDR> [备注]`｜`deny`｜`whitelist`；
  数据四类（机房/VPN/Tor/Cloudflare）默认自动下载并缓存到 `config/scripts/data/ipaccess/`；白名单优先于判定（详见 `ip-access-guard.md`）。
- `/serverfeatures`、`/features`、`/serverconfig`：仅4级/admin或控制台可查看服务器功能总览/打开菜单；菜单内已加入数据库业务功能子菜单，旧子指令仍兼容。
- `/mdcmultiplier`、`/forumtoggle`、`/registerrequirement`、`/socialactions`、`/defaultboundlevel`：拆分后的五个服务器功能管理根指令；分别管理结算MDC倍率、帖子、注册一小时要求、赞踩认可和已绑定玩家默认信任/资历下限。它们会自动被“搜索指令”索引。
- `/databasefeatures`：查看、打开菜单或统一暂停数据库业务功能；只覆盖可选玩家业务，不关闭数据库连接，也不影响账号、权限、封禁、禁言、IP风控与性能保护。
- `/playtimerecording`、`/achievementtoggle`、`/wikitoggle`、`/mdctransfertoggle`、`/recentplayerrecording`、`/trustpromotiontoggle`、`/senioritypromotiontoggle`、`/leaderboardtoggle`、`/playerprofilestats`：九个4级数据库业务子开关。全部是根指令，会自动进入权限过滤的“搜索指令”；普通玩家不会看到这些管理项。
- `/forceobclean`：在线人数过高时清理已登录且被强制观战的普通玩家；3++协管可查看状态/执行单次清理，4级/admin可修改长期开关。
- `/logicdraw`：管理画布/逻辑显示器/逻辑绘图方块，可用于处理不适当显示内容风险；`roundoff/roundon/roundclear` 为仅本局覆盖。
- `/blockban ban <方块ID>`、`/blockban unban <方块ID>`、`/blockunban <方块ID>`：管理员本局单独禁用/解禁某个建筑方块。
- `/vote save`：投票创建当前游戏存档；投票存档槽为 `106-110`，可在 `/slots` 查看。
- `/vote killunits`：投票击杀所有单位。
- `/vote infinitefire`：投票开启120秒标准无限火力（80%同意）。
- `/vote infinitefirepromax`：信任2级及以上可投票开启120秒无限火力promax（80%同意）。
- `/achat`、`/ac`：4级/admin 管理员频道，仅4级/admin可见。
- `/descadmin`：管理服务器列表介绍轮播，可新增/修改/启停文案并立即切换。
- `/skill godmenu`：信任4级/已登录原生admin的神权菜单；在 `/skill` 主菜单中与各技能分类并列，用于调整当前地图倍率、太阳能/拆除返还倍率、当前星球/全部科技限制、编辑器模式与无限火力promax；`/skill infinitefire off` 可手动关闭脚本开启的无限火力promax。
- `/setBlock <方块ID> [队伍ID/队伍名]`：管理员设置脚下方块并可指定队伍；队伍留空默认当前队伍，例如 `/setBlock power-node`、`/setBlock duo crux`。
- `/setFloor <地板ID>`：管理员设置脚下地板，例如 `/setFloor sand`。
- `/fill <block|floor> <x1> <y1> <x2> <y2> <目标方块/地形> [-cover|-keep]`：管理员批量填充建筑层或地板层；坐标可用 `~` 表示自己当前单位所在格；`/fill block ... air` 可清理建筑层；多格建筑会按 Mindustry 锚点映射分格铺设，`-keep` 会保留已有建筑。
- `/suffixmark hide|clear|set <标记>`：仅4级/admin可隐藏/恢复/自定义名字后缀；3++会显示相同管理图标，但不能使用该指令。
- `/kill <玩家UUID/三位UID/#游戏ID/名字|选择器>`：管理员击杀指定玩家当前单位或目标选择器匹配单位；支持标准 Minecraft 风格选择器 `@e`（全部有效单位）、`@a`（所有玩家）、`@p`（最近玩家）、`@r`（随机玩家/单位）、`@s`（自己）及方括号条件 `team=`、`type=`/`unit=`、`name=`、`distance=`（格，支持 `..20`/`5..20`/`10..`/`15`，别名 `r=`/`rm=`）、`limit=`/`c=`、`sort=nearest|furthest|random|arbitrary`、`player=true|false`、`ob=true|false`、`guest=true|false`（均支持 `!` 取反、逗号后空格与引号含空格名字，如 `/kill @e[type=!mono,type=!poly,team=!1,distance=..20,limit=5,sort=nearest]`）；兼容旧写法 `@t[2]`、`@u[mono]`、`@t[2,mono]`。
- `/tp`：管理员传送指令（与 `/kill` 共用同一套引号/空格感知选择器解析）。无参数传送自己到鼠标；`/tp <x> <y>`、`/tp <x,y>` 或 `/tp ~ ~` 传送自己到地图格坐标；`/tp <玩家UUID/三位ID/名字>` 传送自己到该玩家；`/tp <来源玩家|选择器> <目标玩家|选择器|x y>` 批量传送匹配单位到目标位置（目标选择器取第一个有效单位）。
- `/effect [选择器|玩家UUID] <效果ID> [叠加数] [秒数]`：管理员为选择器或指定玩家当前单位添加可叠加状态效果；无选择器时默认自己，默认持续120秒，支持引号与逗号后空格（例如 `/effect @e[team=!1, unit=mono, distance=..30] fast 3`）；`/effect [目标] clear [效果ID]` 清除指定或全部状态效果。
- `/mapcmd <地图脚本指令>`：打开当前地图脚本提供的特定指令，例如地图脚本 `/shop` 与服务器商店冲突时可用 `/mapcmd shop`。
- `/team [队伍ID|队伍名] [玩家|选择器]`：3++级/4级可调整自己的队伍，指定他人或选择器（如 `/team 2 @a[team=1]`、`/team crux @a[ob=false]`）需管理员权限；支持选中无单位玩家（如观察者 `@a[ob=true]`），列队伍/切队伍不再受地图 `@banTeam` 标签限制。
- `/pvpteam [队伍ID]`（别名 `换队`/`pvp换队`）：3+级及以上仅PVP模式切换自己的队伍；队伍取活跃且有核心、且未被 `@banTeam` 禁用的队伍（参考原版 SA betterTeam 换队指令）。
- `/host [地图ID] [@map[...]]`、`/gameover [队伍]`：3++/4级/admin强制换图（可选附加 `@map[...]` 启动参数）或结束对局；3++需在15秒内重复输入确认，成功后共享5分钟冷却。
- `/banX <3位ID> <分钟> <原因>`、`/unbanX <玩家3位ID/UUID/账号UID|封禁ID>`：3++/4级封禁/解封玩家账号主体；3++只能处理低于3++的玩家（目标分层边界），可解除任意操作人的封禁，封禁时长不受限（惩罚/封禁/账户指令禁止使用 `@a`/`@e` 等群体选择器）。
- `/banipuid <玩家3位ID/UUID/账号UID/名字> [分钟] [原因]`：3++/4级按玩家封禁其**最近一次 IP**，**离线玩家也支持**（在线优先，离线用最近玩家记录或账号最近登录 IP 解析）；3++目标边界与 `/banX` 相同（只能处理低于3++的目标），时长不受限。
- `/banip <IP> [分钟] [原因]`：3++/4级直接按 IP 封禁；IP 能关联到在线/最近玩家时沿用同样的目标等级边界检查，并把关联玩家名/UUID 写入封禁记录；解析不到按纯 IP 封禁。
- `/banips`、`/unbanip <ip>`：查看当前 IP 封禁列表（含 UUID/玩家名，能解析到关联玩家时显示玩家名/UUID）并解除 IP 封禁；3++可解除任意操作人的IP封禁。
- `/iprange`（别名 `封段`/`段封`/`ip段封禁`）：**4级/已登录的原生 admin**的 CIDR 网段封禁——连接握手阶段命中即**拒绝入服**（不进服、不占在线位；玩家侧只提示“此IP已被封禁”，不显示网段/CIDR）；
  内置默认封禁 `175.167.129.0/24`、`175.167.131.0/24`、`175.167.139.0/24`、`175.167.145.0/24`、`175.167.155.0/24` 五个 /24（开箱生效、不可被 `/iprange remove` 删除；管理侧原因默认显示 `14400000`，放行需改配置 `presetCidrs`（自动刷新；需要立即重判在线玩家再 `/iprange reload`））；
  子命令 `list [页码]`（每页 8 条、显示总条数/运行与加载状态）｜`add <ip或CIDR> [分钟] [原因]`（省略=配置默认，`0`=永久，正数限时且上限 10 年；第三参数以数字或 `+`/`-` 开头必须是整数分钟，否则报错；输入严格校验并回显规范化 CIDR，宽网段高亮覆盖地址数）｜`remove <ip或CIDR> [temp]`（`temp`=仅内存临时放行，数据库不可写时解除误封，重启/reload 失效）｜`check <ip>`（只接受单个 IPv4，只判规则、不看开关与内网豁免）｜`reload`（配置解析失败保留原配置；手动规则读取失败保留上次快照并后台重试）｜`on|off`（`on` 只影响后续连接；`off` 会连内置默认段一起停，放行单个网段优先用 `remove <cidr> temp`）；手动规则存 `MdtSettings.security.ipRangeBan.list`（详见 `ip-range-ban.md`）。
- `/banlist`、`/bans`、`/封禁列表`：统一分页查看未到期的玩家/账号封禁与 IP 封禁，显示原因、剩余时长、关联ID/UUID与操作人；点开条目可立即解封。
- `/recentplayers`：3++/4级/admin 查看最近 **1000** 名玩家（每页 25 条、支持按玩家名/短ID/UUID/IP 搜索），离线玩家也可打开面板并在自身层级边界内封禁账号或最近 IP。
- `/buildban <玩家id/3位id/#游戏id> [理由]`、`/buildunban <玩家id/3位id/#游戏id>`：禁止/解除在线玩家建造与拆除；玩家信息面板执行时可输入分钟数作为临时禁建，留空为永久。
- `/setseniority`、`/lockseniority`、`/setplaytime`、`/addplaytime`：管理玩家资历等级（手动设置会锁定）、资历锁与累计在线时长。
- `/cp`、`/externalcp`、`/worldprocessor <status|on|off|edit on|edit off|cp>`、`/wpq <status|on|off|edit on|edit off>`：`/cp dp` 查看v159完整Data Assets，`/cp files` 查看服务器CP，`/cp load <文件名|编号>` 可不经投票快速加载；属性Patch卸载仍用独立Patch编号。`/externalcp` 管理同一外部CP运行态；`/wpq` 为静默世界处理器控制。
- `/resourceproxy`：开关/设置地图资源站请求的本机代理，例如 `/resourceproxy set 7890 http`、`/resourceproxy set 10808 socks`。
- `/adaptiveplayerlimit`：查看/管理自适应人数上限；默认从服务端启动时人数上限开始，接近满员且上行压力低时每轮扩容，回收带缓冲防止抖动，原生管理员也不再超员插队。
- `/diskwarmup [status|on|off|now|interval <分钟>]`：管理H2云服磁盘预热/保活，减少磁盘或块存储休眠后首次数据库读写卡顿；不是TPS优化器。
- `/ScriptAgent` 及 `/ScriptAgent scan|list|load|hotReload|enable|disable|unload|config|permission|vars`：已归入管理指令高级区；此前这些控制项不是根指令，菜单快捷入口已改为正确的 `/ScriptAgent ...` 子指令形式。
- `/loadmapscript <ID|路径|@标签>`：管理员手动尝试加载 `scripts/mapScript/<id>.kts` 或标签脚本（例如 `/loadmapscript 14668`、`/loadmapscript @Unlimited`）。
- `/unloadmapscript <ID|路径|@标签>`、`/mapscripts`：管理员手动关闭指定地图脚本/模式（同样支持 `@标签`），或列出当前启用的地图脚本。关闭时会显式创建 ScriptAgent 事务、检查最终状态，且不额外扫描磁盘；已实测 `tags/flood` 与 `14668` 可加载后再正常停用。
- `/posts`、`/posts trash`：帖子管理/回收站快捷入口；保护锁在帖子详情页内设置或解除。
- `/wikiadmin`、`/wikiadmin trash`：Wiki 管理/回收站快捷入口；保护锁在 Wiki 页面或管理页内设置或解除。
- `/clearUnit`、`/spawn [类型ID|名称] [队伍ID|名称] [数量] [armor] [@s|选择器坐标]`：清理全部单位，或按单位名/队伍名及 `@s`/选择器坐标召唤单位（单次最多 200 只）。
- `/serverstats [status|on|off]`：服务器状态统计；`status` 所有人可查看；`on`/`off`（别名 `统计`/`状态统计`）仅4级/admin或控制台。统计 Web 见 `docs/server-status-stats.md`。

没有加入固定分区但当前玩家可见的指令，会在玩家点击“其他指令”后动态出现在该列表中。
