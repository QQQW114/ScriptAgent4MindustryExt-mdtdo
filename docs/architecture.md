# MDT DO 系统架构与模块路由

> 本文是新会话了解项目全貌与定位文件的**唯一总览入口**。  
> 先查[设计原则与系统例外](#5-设计原则系统例外与实现参考)，再按[面向需求的能力索引](#面向需求的能力索引按想法速查)与[模块路由表](#4-模块与领域文档路由表)查阅领域文档与目标分支源码。

---

## 1. 项目概览与仓库结构

MDT DO 是一套完整的 Mindustry 专服产品，统一维护游戏服务端插件脚本、独立门户 Web、主服本地发信服务、生产更新器与开发调试工具链：

| 路径（开源仓） | 本地主工作区对应路径 | 职责 |
|---|---|---|
| `scripts/` | `mdtserver/config/scripts/` | ScriptAgent 3.4.0 服务端插件树（`bootStrap` / `coreLibrary` / `coreMindustry` / `wayzer` / `mapScript` / `lemon`）与脚本同目录贴图资源 |
| `assets/` | `mdtserver/config/assets/` | 服务器级静态资源（`sounds/` 预置小音效、贴图等，经 `sync-repo.ps1` 与 `updater/` 同步到 `config/assets/`） |
| `stats-web/` | `stats-web/` | 独立门户 Web（三页静态前端 + Windows PowerShell HttpListener 后端，默认 `127.0.0.1:8090`） |
| `email-service/` | `email-service/` | 仅主服本地发信服务（`127.0.0.1:40150`，阿里云 DirectMail，只发 QQ 邮箱验证码） |
| `updater/` | `updater/` | 生产自动更新器（主服 `main` / 分服 `mdc-do`、运行中热更新、自动备份与回滚） |
| `tools/` | `tools/` | 跨平台开发与验收主入口（`mdt-dev.py`）、并行任务与整合验收（`mdt-integrate.py`）、Windows 后端与专属任务（`mdt-dev.ps1`）、跨平台启动器模板（`server-launchers/`）、分服差异与同步工具（`subserver-diff.py`）、菜单可视化预览（`menu-preview/`）、数据库离线迁移与核验（`db-migration/`） |
| `docs/` | `docs/` | 现行架构、工作流、调试运维手册与各系统规范文档 |
| `.scratch/` | `.scratch/` | 本地临时草稿箱（`.gitignore` 忽略，存放测试计划与排查笔记，永不入库） |

---

## 2. 运行环境与当前基线

- **游戏服务端**：Mindustry **v160.8** / MindustryX `prerelease-2026.11.28.B513`（`server-2026.11.28.B513.jar`）。
- **脚本引擎**：ScriptAgent4MindustryExt 3.4.0 维护者竞态修复构建（运行时标识 `ScriptAgent c2823c1`，位于 `mdtserver/config/mods/ScriptAgent4MindustryExt-3.4.0-allInOne.jar`）。
- **操作系统约束**：**仅支持 Windows**（`wayzer/reGrief/trafficMonitor.kts` 通过 Windows `netstat -e` 采集网卡累计出口字节；Web 门户与更新器均基于 Windows PowerShell 5.1 / 7+）。
- **数据库**：游戏服支持 PostgreSQL 17 + HikariCP 和 H2 文件库。门户通过独立的 PostgreSQL 只读角色读取公开排行榜视图。
- **服务端兼容性事实**：当前脚本树**不再硬依赖 MindustryX 专有包事件**（`trafficMonitor.kts` 已改用 `netstat -e`）；全仓仅 `wayzer/reGrief/limitLogicPacket.kts` 一处以可选反射读取 `mindustryX.events.SendPacketEvent`（缺失时安全降级）。生产与开发仍统一采用 MindustryX 构建作为当前运行基线。
- **脚本加载基线**（2026-12-11 `main` + `B513` 实测）：共 179 脚本、加载 174、启用 168、出错 0；根指令 178。

---

## 3. 主服与分服分支架构

| 维度 | 主服 MDT DO（`main` 分支） | 分服 MDC DO（`mdc-do` 分支） |
|---|---|---|
| **产品定位** | 功能完整的主线正式服 | 客制化经济自由分服（高货币收入倍率、运营侧关闭部分帖子系统、账号宽松） |
| **账号验证** | 注册与老号补绑要求 QQ 邮箱验证码（已移除 `/captcha`），配备 `email-service` | 不部署邮箱绑定脚本与 `email-service`，直接 QQ 号 + 密码注册（无 `/captcha`） |
| **通用功能** | 所有玩法、安全、性能、Web、文档与修复均先合入 `main` | 随 `main` 同步通用功能与修复，排除邮箱专属路径（见 [docs/mdc-do-sync.md](mdc-do-sync.md)） |
| **生产更新** | `updater/update-mainserver.bat`（或仅插件 `update-mainserver-scripts.bat`） | `updater/update-subserver.bat`（默认指向 `mdc-do`） |

---

## 4. 模块与领域文档路由表

> 按想法先查下方「面向需求的能力索引」快速定位入口与边界，再从详细模块路由表进入领域文档。新增系统文档时必须同步登记到本节。

### 面向需求的能力索引（按想法速查）

| 常见开发意图 | 入口脚本与核心位置 | 关键约束与避坑 | 权威文档 |
|---|---|---|---|
| **1. 发放奖励、扣除货币** | `scripts/wayzer/user/trustPoint.kts`（MDC 账户读写/转账）；`scripts/wayzer/user/mailSystem.kts` + `scripts/wayzer/lib/MdtStorage.kt`（游戏内邮件奖励与计数型资产交换）；`scripts/wayzer/user/signIn.kts`（签到扣至零特例） | MDC 余额可归零、不可负债；转账只改双方余额不增累计；商店购买必须全额扣款，绝不可套用签到扣至零特例 | [trust-system.md](trust-system.md) · [mail-system.md](mail-system.md) |
| **2. 增加商品、技能** | `scripts/wayzer/user/shopList.kts`（`/shop` 页签 `registerShop`/`registerShopTab`）；`scripts/wayzer/user/shopCore.kts`（`completeShopPurchase`）；`scripts/wayzer/user/titleShop.kts`；`scripts/wayzer/user/skillShop.kts`；`scripts/wayzer/user/ext/skills.kts`；`scripts/wayzer/user/ext/skillsLottery.kts` | `titleShop.kts` 的 `presetItems` 仅空表预设不覆盖已有库表（线上改用 `/titleshopadmin set`）；协议技能须在 `skillShop.kts`（`protocolTier`）与 `skills.kts`（`proto_` 前缀）双处匹配；直购与 `/lottery` 共享 `MdtPlayerSkills` | [shop-system.md](shop-system.md) · [skill-system.md](skill-system.md) · [lottery-system.md](lottery-system.md) |
| **3. 新增玩家身份限制** | `scripts/wayzer/user/accountAuth.kts`（登录态 `PlayerData[player].authed`、正式主体 `account:<id>`）；`scripts/wayzer/user/trustLevel.kts`（信任等级、`resolveMailActorIdentity`）；`scripts/wayzer/user/seniorityLevel.kts`（资历等级） | 常规经济/商店要求正式账号 `account:<id>`；双因子临时身份 `staff:<uuid>` 仅限游戏内邮件与 `/lottery`，严禁外推至商店等其他业务 | [account-system.md](account-system.md) · [trust-system.md](trust-system.md) |
| **4. 新增玩家交互页面** | `scripts/coreMindustry/lib/menuV4.kt`（固定 `MAIN` / `MODAL` / `CONFIRM` 三层叠窗）；`scripts/coreMindustry/lib/menuNav.kt`（`MenuNav` 返回导航）；`scripts/wayzer/ext/playerInfoTripleTap.kts`（个人中心）；`scripts/coreMindustry/menu.kts`（`/help` `HelpEntryDef`） | 新页面统一使用 MenuV4，不新增旧管线菜单；凡改动文案、色标、布局、分页或跳转，交付前必跑 `tools/mdt-dev.ps1 menu-preview` 读图自检 | [custom-menu.md](custom-menu.md) · [help-menu.md](help-menu.md) |
| **5. 增加可关闭的功能** | `scripts/wayzer/user/serverFeatureSettings.kts`（运行时运营开关）；`scripts/wayzer/user/databaseFeatureSettings.kts` + `scripts/wayzer/lib/DatabaseFeatureSettings.kt`（数据库总开关与 `DatabaseFeature` 分项开关） | 运行时开关与数据库业务开关按职责分层；`MdtSettings` 仅存系统标量开关，禁止塞入结构化集合 | [account-system.md](account-system.md) · [database-system.md](database-system.md) |
| **6. 保存玩家状态** | `scripts/wayzer/lib/MdtStorage.kt`（独立业务表与索引，如 `MdtAccounts`、`MdtPlayerSkills`、`MdtPlayerTitles` 等） | 事务切 `Dispatchers.IO` + 主线程有界缓存；严禁在 `HeadlessApplication` 同步查写库，严禁把玩家状态集合塞进 `MdtSettings` | [database-system.md](database-system.md) |
| **7. 新增全服玩法与地图事件** | SA 自定义事件用 `listenTo<T>`、原生事件用 `listen<T>`；地图标签见 `scripts/wayzer/map/mapDpTags.kts`（`@dp`/`@nodp`）与 `scripts/mapScript/tags/pure.kts`（`@pure`） | 在 `WorldLoadEvent` / `ResetEvent` / `onDisable` 回收对局状态、协程与 World Markers；自定义事件错用 `listen<T>` 会静默失效 | [map-scripts.md](map-scripts.md) · [map-dp-tags.md](map-dp-tags.md) |
| **8. 增加管理功能** | `scripts/coreLibrary/lib/PermissionApi.kt`；`scripts/wayzer/user/trustLevel.kts`（权限组分配）；`scripts/wayzer/cmds/quickOps.kts`（`/quickops`）；`scripts/wayzer/security/securityGuard.kts`；`scripts/wayzer/ext/playerMute.kts`；`scripts/wayzer/ext/playerBuildBan.kts`；`scripts/wayzer/user/punishmentReport.kts`；`scripts/wayzer/ext/liveEventFeed.kts` | 严格区分 4 级 `@admin`、3++ 协管白名单与原生 `player.admin`（未登录原生 admin 会被剥离 `@admin`）；管理/惩罚操作按既有检举与实时事件流契约接入 | [punishment-system-design.md](punishment-system-design.md) · [live-events-feed.md](live-events-feed.md) |

### 核心流程与运维手册

| 主题 | 文档 | 说明 |
|---|---|---|
| 开发与协作规则 | [workflow.md](workflow.md) | 任务分级、决定权、交付与授权、文档维护 |
| 本地调试与排障 | [dev-and-debug.md](dev-and-debug.md) | 跨平台 `mdt-dev.ps1` / `mdt-dev.py`、启动器模板、依赖与平台能力清单、SA 3.4.0 编译陷阱、H2 查库与日志定位 |
| 生产部署与同步 | [deployment.md](deployment.md) | 自动更新器、运行中热更新 vs 停服、运行数据保护清单、回滚路径 |
| 分服同步规范 | [mdc-do-sync.md](mdc-do-sync.md) | `mdc-do` 客制化定位、同步清单与排除清单 |
| 当前未决事项 | [backlog.md](backlog.md) | 仅保留尚未完成或待真实客户端验证的事项 |

### 账号、权限、社区与经济

| 模块 | 主要脚本路径 | 权威领域文档 |
|---|---|---|
| 账号与认证 | `scripts/wayzer/user/accountAuth.kts`、`scripts/wayzer/user/accountPassword.kts`、`scripts/wayzer/user/accountGuestControl.kts`、`scripts/wayzer/user/accountIpGuard.kts`、`scripts/wayzer/user/serverFeatureSettings.kts` | [account-system.md](account-system.md) |
| QQ 邮箱绑定（仅主服 `main`） | `scripts/wayzer/user/emailBind.kts`、`scripts/wayzer/user/emailOnboarding.kts`、`scripts/wayzer/user/accountMigrate.kts`（分服不部署） | [main: account-email-binding.md](https://github.com/QQQW114/ScriptAgent4MindustryExt-mdtdo/blob/main/docs/account-email-binding.md) |
| 邮箱发信服务（仅主服 `main`） | `email-service/`（分服不部署） | [main: email-service.md](https://github.com/QQQW114/ScriptAgent4MindustryExt-mdtdo/blob/main/docs/email-service.md) / [main: email-service/README.md](https://github.com/QQQW114/ScriptAgent4MindustryExt-mdtdo/blob/main/email-service/README.md) |
| 信任、资历与 MDC 经济 | `scripts/wayzer/user/trust*.kts`、`scripts/wayzer/user/seniorityLevel.kts`、`scripts/wayzer/user/playerTitle.kts`、`scripts/wayzer/user/signIn.kts` | [trust-system.md](trust-system.md) |
| 社区合规与权限收拢 | `scripts/wayzer/user/riskAgreement.kts`、`scripts/wayzer/user/trustPoint.kts`、`scripts/wayzer/user/trustLevel.kts`、`scripts/wayzer/user/signIn.kts`、`scripts/wayzer/user/skillShop.kts`、`scripts/wayzer/user/wiki.kts`、`scripts/wayzer/cmds/jsCmd.kts` | [compliance-rules.md](compliance-rules.md) |
| 游戏内邮件与计数型资产交换 | `scripts/wayzer/user/mailSystem.kts`、`scripts/wayzer/lib/MdtStorage.kt` | [mail-system.md](mail-system.md) |
| 社区生态模拟盘（现货/IPO/K线/18+协议） | `scripts/wayzer/user/stockMarket.kts`、`scripts/wayzer/lib/MdtStorage.kt`、`DatabaseFeatureSettings.kt` | [stock-market.md](stock-market.md) |
| 惩罚与检举体系 | `scripts/wayzer/ext/playerMute.kts`、`scripts/wayzer/ext/playerBuildBan.kts`、`scripts/wayzer/cmds/voteOb.kts`、`scripts/wayzer/cmds/voteMute.kts`、`scripts/wayzer/user/punishmentReport.kts` | [punishment-system-design.md](punishment-system-design.md) |
| 数据库与持久化 | `scripts/coreLibrary/db/`、`scripts/coreLibrary/DBConnector.kts`、`scripts/wayzer/lib/MdtStorage.kt`、`tools/db-migration/` | [database-system.md](database-system.md) |
| 技能系统（`/skill`、`/skill lottery` 为商店技能，非抽奖大厅） | `scripts/wayzer/user/ext/skills.kts`、`scripts/wayzer/user/ext/skills.lib.kt`、`scripts/wayzer/user/ext/skillsCommon.kts`、`scripts/wayzer/user/ext/skillsLevel2.kts`、`scripts/wayzer/user/ext/skillsLevel3.kts`、`scripts/wayzer/user/ext/skillsHybrid.kts`、`scripts/wayzer/user/ext/skillsGodAdmin.kts`、`scripts/wayzer/user/skillShop.kts`（协议菜单按 `proto_` 前缀分类） | [skill-system.md](skill-system.md) |
| 抽奖系统（`/lottery`、`/抽奖`、`/skill` 顶层 `lottery_hall`） | `scripts/wayzer/user/ext/skillsLottery.kts`、`scripts/wayzer/user/ext/skillsLotteryUnits.kts`、`scripts/wayzer/user/skillShop.kts`（共享 `MdtPlayerSkills` 协议解锁；允许双因子 `staff:<uuid>` 例外，不可外推至商店） | [lottery-system.md](lottery-system.md) |
| 商店系统（`/shop`、`/titleshop`、`/skillshop`） | `scripts/wayzer/user/shopList.kts`、`scripts/wayzer/user/shopCore.kts`、`scripts/wayzer/user/titleShop.kts`（空表预设不覆盖已有库表）、`scripts/wayzer/user/skillShop.kts`（按 `protocolTier` 分区；直购与抽奖共享 `MdtPlayerSkills`）、`scripts/wayzer/lib/MdtStorage.kt` | [shop-system.md](shop-system.md) |
| 成就系统 | `scripts/wayzer/user/achievement.kts` | [achievement-system.md](achievement-system.md) |
| 帖子系统 | `scripts/wayzer/user/forumPosts.kts` | [forum-posts.md](forum-posts.md) |
| Wiki 系统 | `scripts/wayzer/user/wiki.kts` | [wiki-system.md](wiki-system.md) |
| 排行榜 / 私聊 / Tips / 介绍 / 地区语言 / 进服长名折叠 | `scripts/wayzer/user/leaderboard.kts`、`scripts/wayzer/user/privateMessage.kts`、`scripts/wayzer/user/tips.kts`、`scripts/wayzer/ext/serverDescription.kts`、`scripts/wayzer/ext/regionAutoLang.kts`、`scripts/wayzer/ext/joinNameDisplay.kts` | [leaderboard-system.md](leaderboard-system.md) · [private-message.md](private-message.md) · [tips-system.md](tips-system.md) · [server-description.md](server-description.md) · [region-welcome-language.md](region-welcome-language.md) · [join-name-display.md](join-name-display.md) |

### 安全风控、性能、网络与地图玩法

| 模块 | 主要脚本路径 | 权威领域文档 |
|---|---|---|
| 安全风控、一键游客锁定与反刷 | `scripts/wayzer/security/securityGuard.kts`、`scripts/wayzer/security/guestLockdown.kts`、`scripts/wayzer/security/banIpCommands.kts`、`scripts/wayzer/security/forceObAutoCleaner.kts` | [security-guard.md](security-guard.md) |
| IP 准入风控（机房/VPN/Tor） | `scripts/wayzer/security/ipAccessGuard.kts` | [ip-access-guard.md](ip-access-guard.md) |
| DOS 黑名单 IP 白名单 | `scripts/wayzer/security/dosWhitelist.kts` | [dos-ip-whitelist.md](dos-ip-whitelist.md) |
| 批量框选拆除监控 | `scripts/wayzer/ext/idleBreakGuard.kts` | [idleBreakGuard.md](idleBreakGuard.md) |
| 逻辑绘图/显示器管控 | `scripts/wayzer/map/logicDrawGuard.kts` | [logic-draw-guard.md](logic-draw-guard.md) |
| 统一性能与压力保护 | `scripts/wayzer/map/performanceGuard.kts`、`scripts/wayzer/map/serverPressure.kts`、`scripts/wayzer/map/serverPressureActions.kts`、`scripts/wayzer/reGrief/trafficMonitor.kts` | [performance-guard.md](performance-guard.md) |
| 网络同步与完整重同步 | `scripts/wayzer/reGrief/worldResyncCoordinator.kts`、`scripts/wayzer/reGrief/syncThrottle.kts`、`scripts/wayzer/reGrief/coreUnitRespawnCompat.kts` | [v159-network-sync.md](v159-network-sync.md) |
| 外部 CP / Data Assets 热重载 | `scripts/wayzer/map/externalCpHotReload.kts`、`scripts/coreMindustry/contentsTweaker.kts` | [v159-data-assets-hot-reload.md](v159-data-assets-hot-reload.md) |
| 地图 DP 标签（`@dp`/`@nodp`） | `scripts/wayzer/map/mapDpTags.kts` | [map-dp-tags.md](map-dp-tags.md) |
| 地图脚本与投票存档 | `scripts/mapScript/**`、`scripts/wayzer/cmds/voteSave.kts` | [map-scripts.md](map-scripts.md) · [vote-save.md](vote-save.md) |
| 杂交单位玩法 | `scripts/mapScript/tags/hybrid.kts`、`scripts/wayzer/user/ext/skillsHybrid.kts` | [hybrid-system-design.md](hybrid-system-design.md) · [hybrid-unit-catalog.md](hybrid-unit-catalog.md) · [advanced-hybrid-turrets.md](advanced-hybrid-turrets.md) |
| 服务端版本兼容记录 | 跨脚本兼容桥 | [official-v159-compat.md](official-v159-compat.md) |

### 菜单、门户 Web 与更新器

| 模块 | 主要代码路径 | 权威领域文档 |
|---|---|---|
| `/help` 分区帮助菜单 | `scripts/coreMindustry/menu.kts` | [help-menu.md](help-menu.md) |
| MenuV4 服务端菜单与跨菜单导航 | `scripts/coreMindustry/lib/menuV4.kt`、`scripts/coreMindustry/lib/menuNav.kt` | [custom-menu.md](custom-menu.md) |
| Agent 菜单可视化预览与布局体检 | `tools/menu-preview/**`、`scripts/wayzer/cmds/menuPreviewCapture.kts` | [../tools/menu-preview/README.md](../tools/menu-preview/README.md) |
| 门户 Web（实时状态/股市K线/公开榜单/上传/审核/日志） | `stats-web/**` | [web-portal.md](web-portal.md) / [../stats-web/README.md](../stats-web/README.md) |
| 服务器状态与股市行情 JSON 契约 | `scripts/wayzer/ext/serverStats.kts`、`scripts/wayzer/user/stockMarket.kts` | [server-status-stats.md](server-status-stats.md) · [stock-market.md](stock-market.md) |
| 游戏内实时事件流 JSONL 契约 | `scripts/wayzer/ext/liveEventFeed.kts` | [live-events-feed.md](live-events-feed.md) |
| 生产自动更新器 | `updater/**` | [../updater/README.md](../updater/README.md) |

---

## 5. 设计原则、系统例外与实现参考

**设计原则**适用于两服。MDC 余额可归零、不可负债。消费看当前余额，[资历](trust-system.md#资历等级)考核看累计 MDC。转账只改变双方余额，不增加累计，避免靠互转提升资历。改变全服货币体系须按[决定权分工](workflow.md#2-任务范围与决定权)交由项目负责人决定。

**系统例外**只适用于指定流程。单个玩法的目标（如回收 MDC）也只约束该玩法。

- [每日签到](trust-system.md#当前mdc来源与流转)达到参与门槛后，若亏损超过余额，只扣到零，累计 MDC 不变。[商店购买](shop-system.md#玩家指令)必须付足全价，余额不足就拒绝交易，保留原余额。
- [游戏内邮件](mail-system.md#2-身份主体与双因子准入规则)和 [`/lottery`](lottery-system.md)允许符合条件的未注册管理人员使用临时身份 `staff:<uuid>`。该身份不能用于商店购买，购物须登录正式账号 `account:<id>`。游戏内邮件两服共用，注册邮箱验证与独立发信服务仅用于主服。

**实现参考**用来定位可复用的入口和接口。普通商品按[商店文档](shop-system.md)自行接入，称号查 `/titleshopadmin set`，技能查 `skillShop.kts` 的 `skillDefinitions`。同类菜单查实际注册位置和权限，例如 `/signin` 可从个人中心和 `/help` 进入。

### 长期架构不变量

1. **稳定性与状态正确性优先**：不破坏原生连接/重生/可靠包语义；关键状态（建筑血量、死亡、生成）绝不降级为不可靠 UDP，实体快照绝不改成可靠 TCP。
2. **网络压力与游戏性能分层**：世界流、资产、音乐、CP 传输尖峰不得触发清单位、暂停玩法或阻塞入服；极端换图仅在当前与平均 TPS 同时低于 5 且持续 120 秒时触发。
3. **失败可恢复，优先放行**：门控、队列、反射与异步任务必须有界、有超时、异常时回退或放行，绝不永久锁死主循环或新玩家入服。
4. **游戏主线程零阻塞 IO**。禁止在 `HeadlessApplication` 同步读写数据库。数据库事务在 `Dispatchers.IO` 执行，主线程直接读取有界缓存，缓存未命中时异步回填。热路径禁止 `Groups.all` 全实体遍历。
5. **数据与执行职责独立**。`MdtSettings` 只存系统标量配置，结构化业务数据使用独立表与索引。脚本与门户不接入外部遥测。性能清理、菜单导航、惩罚规则各自只保留一个权威执行者。
6. **核心模块库与运行数据隔离**：`coreLibrary/db` 严禁暴露 H2 驱动（防与 `KVStore` 产生 `LinkageError`）；`data/`、`external-cp/`、`cache/`、`web-data/`、`config.json` 与源码严格分离。

> 涉及服务器整体方向、经济宏观定位或跨系统新原则时，以维护者确认后补录为准，不得凭历史代码自行推断。

---

## 6. 已明确否决的需求（勿再提议）

以下方向已由维护者评估否决，除非维护者主动重新提出，否则不要在 Issue、PR 或文档中再次建议或实现：

- **禁言拦截扩展到 `/r` 或私聊命令**：禁言仅拦截普通聊天与 `/t`、`/a`、`/vote`（豁免 `quitOb`/`quitMute` 自救）、`/votekick`。
- **`/vote text`、`/vote sc` 增加冷却或敏感词过滤**：维持现状。
- **玩家名规范化、同名冒充检测、投票文案追加 UUID 或等级后缀**：维持现状。
- **IP 风控增加行为语义规则**（互骂/刷屏/票滥用判定等）：复杂度过高，维持现有规则。
- **自定义小音效切换至 Sound 通道或实现客户端重叠播放**：Mindustry v160 `TypeIO` 按 `short` 传输声音 ID，自定义 SoundAsset（ID ≥ 100001）会被截断为 `Sounds.none` 静默无声，而音乐通道受客户端单槽限制不可重叠；维持 `Call.playMusic(String)`，不做客户端改造。
- **将 6859 控制台端口暴露到公网**：生产如需热更新仅允许绑定 `127.0.0.1` / `localhost`。
