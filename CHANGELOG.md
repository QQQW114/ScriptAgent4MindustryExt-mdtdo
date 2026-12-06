# 变更日志（CHANGELOG）

> 维护规则：**只记录影响玩家体验、运维部署、接口契约或开发工作流的显性变化**，每条限 1–2 行，按时间倒序追加在顶部。  
> 详细实现过程与验证记录留在对应 Git Commit / Pull Request，不在此展开。

## Unreleased

- **已绑定未登录进服踢出**：新增 `wayzer/user/accountLoginGate.kts`，设备 UUID 已绑定账号但本次未登录（含无法自动登录）的玩家进服 60 秒内未登录即被踢出；从未绑定账号的新游客不提示、不计时、不受影响，已登录/自动登录玩家与原生 admin 豁免。新增 `/boundlogin [status|on|off|seconds <秒>]`（权限 `wayzer.admin.account`），开关与窗口时长跨重启保留，详见 `docs/account-login-gate.md`。
- **游客进服锁定投票**：新增 `/vote guestLock`（90% 赞成，默认锁定 60 分钟），通过后拒绝未登录游客连接并立即踢出在线游客，到期自动解除；锁定期间可发起 `/vote guestLockOff`（70% 赞成）提前解除；新增 `/guestlock [status|on [分钟]|off]` 供管理员查看与提前解除，限制跨重启保留。
- **游客投票准入**：新增 `wayzer/security/guestVoteGuard.kts`，未登录游客不能发起或参与 `/vote` 服务器投票（不收弹窗、不计票、`/vote` 直接提示登录）；登录账号后立即恢复，新手投票教程改为规则科普与登录引导。
- **游客监控时间可调**：新增 `/guestchatban window <秒>`（1~180 秒，瞬时生效，超限/非法值报错且不改原值）与管理技能菜单「游客监控时间(1~180秒)」按钮；游客总监控时长固定 300 秒（5 分钟），不提供修改入口。
- **游客真人验证弹窗**：游客进服 30 秒后弹窗要求点击确认真人，20 秒内未确认即判定为人机并踢出（不写 IP 封禁）；已登录/自动登录/admin 不弹窗；延迟、超时、开关、标题与文案均可用 `wayzer.security.guestEarlyChatBan.humanCheck*` 配置，`/guestchatban status` 同步展示；规则一（90 秒内发言即封）优先级高于弹窗。
- **进服提示名字折叠**：新增 `wayzer/ext/joinNameDisplay.kts`，进服欢迎与离开提示里的游客（未登录、无账号名）名字折叠为 3 位短 UID，已登录玩家保持原名字；不影响聊天/TAB/排行榜，可用 `wayzer.ext.joinNameDisplay.*` 调整（关闭、展示完整 UUID、自定义游客标签）。
- **游客进服速发言 IP 封禁强化**：游客判定窗口 5 秒 → 90 秒；监控期后（90~210 秒）对游客检测连发（2 秒内超过 2 条）与长文本（单条超过 10 字），命中直接封禁来源 IP；阈值均可用 `wayzer.security.guestEarlyChatBan.*` 调整。
- **免费代理 IP 封禁**：新增 `wayzer/security/freeProxyGuard.kts` 与 `/proxyguard`，每日从 Proxifly、ProxyScrape、monosans、TheSpeedX、ShiftyTR、clarketm、hookzof、proxy-list.download、Geonode、ProxyDB、free-proxy-list.net 拉取免费代理 IP，连接握手期拒绝；名单整体轮换并落盘 `scripts/data/freeproxy/active.txt`，刷新失败保留旧名单，支持 `log` 观察、手动刷新与分页查看。
- **游客进服速发言 IP 封禁**：新增 `wayzer/security/guestEarlyChatBan.kts`，未登录游客进服 5 秒内发言即封禁来源 IP 并踢出（发言不广播），封禁复用安全风控记录（`/banips` 可查、`/unbanip` 解除），附 `/guestchatban` 状态指令；新增可投票运行期开关（`/guestchatban [status|on|off|toggle]`、`/vote guestchatban`、管理员技能 Admin 页「开启/关闭」按钮，状态持久化到 `MdtStorage`，关闭后不拦截不封禁）。
- **IP 段封禁**：新增 `wayzer/security/ipRangeBan.kts` 与 `/iprange`，连接握手期按 CIDR 网段拒绝入服，默认内置 `175.167.129/131/139/145/155.0/24` 五段；玩家侧只显示“此IP已被封禁”，管理侧支持增删/到期/原因/分页列表、严格 IPv4/CIDR 与时长校验、加载状态与配置热更新（写库成功才生效，失败回执并保留上一次快照；加载/reload 读取失败按退避在后台重试）；新增 `remove <cidr> temp` 仅内存临时放行（数据库不可写的解封逃生口，重启/reload 失效），宽网段 add 回执高亮覆盖地址数。
- **安全/经济/门户综合加固**：修复账号/游客封禁绕过与 `/unbanX` 通配符误删、删号与 `/emailbind reset` 邮箱/QQ 索引残留、全仓 `.with()` 占位符注入、MDC/红包并发原子锁与 `/rank` SQL 过滤、`@e[guest=false]`/`/tp NaN`/方括号解析、登录与改密 PBKDF2 异步化，以及 `stats-web` 防慢包/静态白名单/去 URL token 与 `email-service` POST 发信/降权。
- **全服菜单 MenuV3 升级与资源同步更新器**：整合 `/help`、`/maps`、`/vote tutorial`、玩家信息、账号、技能、排行榜、称号与商店菜单至 MenuV3，新增 `updater/update-assets.ps1` / `.bat` 支持同步 `assets/` 贴图与音效资源。
- **IP 准入风控**：新增 `wayzer/security/ipAccessGuard.kts` 与 `/ipaccess`，连接握手期按机房/数据中心、VPN、Tor、Cloudflare 四类 CIDR 名单拒绝入服；名单异步加载为内存区间表（握手零 IO），支持白名单、`log` 观察模式与运行时下载更新。
- **IP 封禁支持离线+按 IP 直达**：原 `/banip <玩家>` 改名为 `/banipuid`，在线优先、离线用最近玩家记录（≤1000 条）/账号最近登录 IP 解析后封其最近一次 IP；新 `/banip <IP>` 直接按 IP 封禁，能关联到玩家时沿用目标等级边界并记录关联玩家名/UUID。
- **最近玩家查询升级 MenuV3**：记录上限 80→1000，`/recentplayers` 每页 25 条分页，新增按玩家名/短ID/UUID/IP 搜索（结果按 uid/uuid 去重、命中片段高亮、完成后弹结果页），搜索为内存扫描并限制 8 秒预算，不查库。
- **抽奖系统 v3 全面升级（#24）**：升级 World Markers 视觉引擎与 6 套自制透明 PNG 法阵贴图，新增超越档（0.8%）与 11 项传说/超越协议技能（`/skillshop` 与 `/skill shop` 升级 MenuV3 双页签与抽奖互通），落地 3 选 1 弹窗、个人 80/300 双重保底、每日免费削弱抽与全服 300 抽共享三波 `300~500 MDC` 系统均值红包雨。
- **MDC 经济账户化重构**：MDC 的读写、获取、展示、转账/红包、商店、面对面读博与排行榜统一收口为仅已登录账号（`account:<id>`）可用，彻底阻断冒用他人 UUID 继承、转出或借注册/登录窃取 MDC；移除 `ConnectAsyncEvent` 写库与主线程同步查库，仅对原先已绑定同一账号的旧设备在认证成功后并回历史残留，并修复 `/trustpoint` 自动定位账号与防误改。
- **标准 Minecraft 风格目标选择器升级**：基于 `SelectorSyntax` 升级 `wayzer/cmds/unitSelector.lib.kt`，支持玩家与单位双模型（含无单位观察者）、`@e/@a/@p/@r/@s`、否定条件 `!`、`distance/r/rm`、`limit/c`、`sort=nearest|furthest|random|arbitrary`、`player/ob/guest`、精准中文报错与单目标护栏（惩罚/封禁/账户命令禁群选），并全面接入 `/kill`、`/tp`、`/effect`、`/team` 与 `/spawn`（兼容旧 `@t[...]`/`@u[...]`）。
- **通用抽奖系统**：新增 `/lottery`（`/抽奖`，`/skill` 主菜单并列入口，已登录且资历 ≥ 2 级开放）与 `/lotteryadmin`，内置能力/武器双槽模块化架构（32 主力单位、23 能力 + 22 武器共 45 模块、14 款招牌预设含 T5 180 秒限时）、混沌枪膛与 MenuV3 工业横幅四页签大厅及大世界演出，`MdtLotteryPity` 持久化 80 抽保底，详见 `docs/lottery-system.md`。
- **通用命令词法底座与换图启动参数/标签体系**：新增 Minecraft 风格 `@target[k=v,...]` 词法解析底座（`coreMindustry/lib/selectorSyntax.kt`）与中立地图标签注册表（`coreMindustry/lib/mapTags.kt`），支持 `/vote map`、`/vote nextmap`（无参 51% / 带参 80%）与 `/host` 附加 `@map[dp=...,unlimited=true,pure=false]`（别名 `@opt[...]`），新增 `@Unlimited` 标签脚本与 `/loadmapscript @标签` 支持，并修复换图规则加载与标签移除时序。
- **密码重置与改密设备吊销**：管理员 `/setpassword` 重置密码时在同一事务内吊销名下所有设备的自动登录绑定并安全退出在线会话（不踢人）；玩家自助 `/changepassword` 保留本机绑定并吊销其他设备的自动登录。
- **文档与工程规范重构**：精简重组 `docs/` 为四层现行文档（`architecture.md` / `workflow.md` / `dev-and-debug.md` / `deployment.md` / `backlog.md`），建立 Issue 驱动大改动、`.scratch/` 临时草稿箱与 `CHANGELOG.md` 分层体系，移除历史流水账与会话黑话文档。
- **入库开发调试工具链**：新增统一脚本 `tools/mdt-dev.ps1`（静态体检含 KDoc/`listenTo`/`@file:Depends`/文档防退化 Linter、无头冷启动、Socket 控制、热重载验收、Web/Email 隔离冒烟），并在本地主工作区新增双仓同步脚本 `tools/sync-repo.ps1`。
- **启动器 Socket 竞态修复**：`mdtserver/start-server.ps1` 先关闭 `socketInput` 再配置端口与地址后启用，消除 `Trigger.socketConfigChanged` 连续重启监听线程导致的 6859 绑定竞态；新增 `-Once` / `-Headless` / `-PidFile` 参数。
- **脚本卫生修复**：修复 `stats-web/start-web.bat` 换行符为 CRLF。

## 2026-11

- **2026-11-23** `fix(account)`：同 IP 小号公开广播隐藏完整游戏 UUID，仅保留名字与短 ID（日志仍留完整记录供管理排查）。
- **2026-11-22** `fix(mdc)`：封存已绑定账号 UUID 的游客态 MDC，连接/登录时自动并回账号，补齐 `accountAuth` 对 `trustPoint` 的 `@file:Depends`。
- **2026-11-19** `fix(idleBreakGuard)`：自然墙体/矿石等环境方块（`!block.hasBuilding()`）豁免批量拆除统计（V0.1.7）。
- **2026-11-16** `feat(web)`：门户 DP 上传单文件上限提高到 30 MB，地图保持 10 MB。
- **2026-11-16** `fix(idleBreakGuard)`：沙盒与编辑器模式豁免检测，忽略空 plan（V0.1.6）。
- **2026-11-07** `feat(idleBreakGuard)`：新增 21 种基础建筑豁免、接收台黑名单（只罚不还原）、多格建筑锚点修复与重连保留 OB 记录（V0.1.5）。
- **2026-11-06** `fix(web)`：门户安全加固（慢 body 限时、先验密码登录退避、`/api/health` 分级脱敏、公开事件流去 UUID 与指令过滤）。
- **2026-11-06** `feat(idleBreakGuard)`：非游客改为每日 04:00 后首次进服触发监控，游客每次进服监控。
- **2026-11-02** `feat(map)`：新增地图简介标签 `@dp` / `@nodp` 控制外部 DP 自动加载（`wayzer/map/mapDpTags.kts`）。
- **2026-11-02** `feat(account/email)`：主服上线 QQ 邮箱注册/补绑（移除旧 `/captcha`）、入服 10s 引导弹窗、本地 `email-service` 计划任务部署与限流（每日 100 封 / 全服注册 30 封每小时）；新增主服/分服一键更新脚本。
- **2026-11-01** `feat(updater)`：生产更新器支持运行中热更新（console socket 逐个 `sa unload/load` + `script-load/current.log` 判定 + 全服 `say` 广播）。
- **2026-11-01** `feat(quickOps)`：`/quickops` 协管快捷操作菜单迁移至 MenuV3 分页，支持 3++/4 免投票直达。

## 2026-10

- **2026-10-31** `feat(guard)`：新增新玩家批量框选拆除监控插件 `idleBreakGuard.kts`。
- **2026-10-28** `feat(punishment)`：检举投票收拢为仅已绑定玩家可发起与投票，赞成率阈值调整为 75%。
- **2026-10-26** `fix(menuV3)`：修复 `MenuV3.send()` 重发未回收旧 token 导致翻页自动关闭菜单的问题。
- **2026-10-24** `feat(security/punishment)`：新增 DOS 黑名单受信任 IP 白名单 `/doswhitelist`；投票观战取消 24h 自动到期（社区决议长期有效，非管理员直接观战仍保留 24h 上限）。
- **2026-10-18** `feat(web/punishment)`：门户 Web 新增服务器日志下载/尾部预览、历史事件抽屉与宿主机上行带宽卡；检举体系升级两段式投票检举、1 天/3 次永久直接限制、6 次永久限制类投票。
- **2026-10-17** `feat(core/web/punishment)`：升级 `stats-web` 为三页服务器门户与实时事件流；落地惩罚检举体系、`/votednd`、`/votetutorial`、`/vote quitMute`；新增 `scriptdiag` 诊断指令与 KDoc 嵌套块注释扫描器；完成全仓 `listen` → `listenTo` 修复与 DP 宽容加载改造。
- **2026-10-16** `chore(baseline)`：服务端基线跟进至 Mindustry v160.7 / MindustryX B509。
