# MDT DO / MDC DO 系统架构与模块路由

> 本文是了解项目全貌、定位源码与区分设计原则/系统例外的**唯一总览入口**。  
> **规则**：只记录当前生效的架构、运行基线、模块路由与权威边界；细节以对应领域文档和源码为准。

---

## 1. 项目概览与仓库结构

MDT DO / MDC DO 是一套 Mindustry 专服产品，统一维护游戏服务端插件脚本、独立门户 Web、主服本地发信服务、生产更新器与开发调试工具链：

| 路径（开源仓） | 本地测试服对应路径 | 职责 |
|---|---|---|
| `scripts/` | `config/scripts/` | ScriptAgent 3.4.0 服务端插件树（`bootStrap` / `coreLibrary` / `coreMindustry` / `wayzer` / `mapScript` / `lemon`）与脚本同目录贴图资源 |
| `assets/` | `config/assets/` | 服务器级静态资源（`sounds/` 预置小音效、贴图等，经 `updater/` 同步到 `config/assets/`） |
| `stats-web/` | — | 独立门户 Web（静态前端含 `markets.html` K 线看板 + Windows PowerShell HttpListener 后端，默认 `127.0.0.1:8090`） |
| `email-service/` | — | 仅主服本地发信服务（`127.0.0.1:40150`，阿里云 DirectMail，只发 QQ 邮箱验证码） |
| `updater/` | — | 生产自动更新器（主服 `main` / 分服 `mdc-do`、运行中热更新、自动备份与回滚） |
| `tools/` | — | 本地检查与调试（`mdt-dev.ps1`）、双服对比/路径检查（`subserver-diff.py`）、菜单可视化预览（`menu-preview/`）、数据库迁移工具（`db-migration/`） |
| `docs/` | — | 现行架构、工作流、设计约束、调试运维手册与各系统规范文档 |
| `.scratch/` | — | 本机临时草稿箱（`.gitignore` 忽略，永不入库） |

---

## 2. 运行环境与跨平台边界

- **游戏服务端**：Mindustry **v160.8** / MindustryX `prerelease-2026.11.28.B513`（`server-2026.11.28.B513.jar`）。
- **脚本引擎**：ScriptAgent4MindustryExt 3.4.0 维护者竞态修复构建（运行时标识 `ScriptAgent c2823c1`）。
- **跨平台边界**：
  - **Windows / macOS / Linux 通用**：JVM 服务端脚本编译冷启动、PostgreSQL / H2 数据存取、Node.js `tools/menu-preview/` 菜单渲染与 Python `tools/subserver-diff.py` 双服对比及路径检查；
  - **Windows / PowerShell 专属**：`tools/mdt-dev.ps1`、`stats-web/server/*.ps1`、`email-service/`、`updater/` 与 `scripts/wayzer/reGrief/trafficMonitor.kts`（通过 Windows `netstat -e` 采集出口流量）。非 Windows 环境开发时需标明未覆盖的 Windows 专属项。
- **数据库**：游戏服支持 PostgreSQL 17 + HikariCP 和 H2 文件库；门户通过只读角色读取公开排行榜视图及服务端导出的脱敏 JSON。
- **服务端兼容性事实**：当前脚本树不硬依赖 MindustryX 专有包事件；全仓仅 `scripts/wayzer/reGrief/limitLogicPacket.kts` 可选反射读取 `mindustryX.events.SendPacketEvent`（缺失时安全降级）。

---

## 3. 主服与分服分支架构

| 维度 | 主服 MDT DO（`main` 分支） | 分服 MDC DO（`mdc-do` 分支） |
|---|---|---|
| **产品定位** | 功能完整的主线正式服 | 客制化经济自由分服（高货币收入倍率、运营侧关闭部分帖子系统） |
| **账号验证** | 注册与老号补绑要求 QQ 邮箱验证码（无 `/captcha`），配备 `email-service/` | 不部署邮箱绑定脚本与 `email-service/`，直接 QQ 号 + 密码注册（无 `/captcha`） |
| **通用功能** | 所有玩法、安全、性能、Web、文档与修复优先进入 `main` | 随 `main` 跟进通用功能与修复（如 `mailSystem.kts`、`signIn.kts`、`stockMarket.kts`），排除邮箱专属路径，并对 `accountAuth.kts` / `coreMindustry/menu.kts` 逐处合并（见 [docs/mdc-do-sync.md](mdc-do-sync.md)） |
| **生产更新** | `updater/update-mainserver.bat`（或 `updater/update-mainserver-scripts.bat`） | `updater/update-subserver.bat`（默认指向 `mdc-do`） |

---

## 4. 模块与领域文档路由表

> 任何新需求动工前，请按受影响范围定位对应领域文档与源码，不限制只读 1 篇；新增系统文档须同步登记到本表。

### 核心流程与运维手册

| 主题 | 文档 | 说明 |
|---|---|---|
| 开发与协作工作流 | [workflow.md](workflow.md) | 信息分层、权责与决定权、跨平台验收矩阵、文档防退化纪律 |
| 本地调试与排障 | [dev-and-debug.md](dev-and-debug.md) | `mdt-dev.ps1` 用法、SA 3.4.0 编译陷阱、H2 查库、日志定位 |
| 生产部署与同步 | [deployment.md](deployment.md) | 自动更新器、运行中热更新 vs 停服、运行数据保护清单、回滚路径 |
| 分服同步规范 | [mdc-do-sync.md](mdc-do-sync.md) | `mdc-do` 客制化定位、主服独有/两服定制清单、R3a/R3b 跟进流程 |
| 当前未决事项 | [backlog.md](backlog.md) | 仅保留尚未完成或待真实客户端验证的事项 |

### 账号、权限、社区与经济

| 模块 | 主要脚本路径 | 权威领域文档 |
|---|---|---|
| 账号与认证 | `scripts/wayzer/user/accountAuth.kts`、`accountPassword.kts`、`accountGuestControl.kts`、`accountIpGuard.kts`、`serverFeatureSettings.kts` | [account-system.md](account-system.md) |
| QQ 邮箱绑定（主服） | `scripts/wayzer/user/emailBind.kts`、`emailOnboarding.kts`、`accountMigrate.kts` | [account-email-binding.md](account-email-binding.md) |
| 邮箱发信服务（主服） | `email-service/` | [email-service.md](email-service.md) / [../email-service/README.md](../email-service/README.md) |
| 信任、资历与 MDC 经济 | `scripts/wayzer/user/trustLevel.kts`、`trustPoint.kts`、`trustPromotion.kts`、`seniorityLevel.kts`、`playerTitle.kts`、`signIn.kts` | [trust-system.md](trust-system.md) |
| 游戏内邮件与计数型资产交换 | `scripts/wayzer/user/mailSystem.kts`、`scripts/wayzer/lib/MdtStorage.kt` | [mail-system.md](mail-system.md) |
| 股票交易市场（现货/1000x杠杆/IPO/K线） | `scripts/wayzer/user/stockMarket.kts`、`scripts/wayzer/lib/MdtStorage.kt`、`scripts/wayzer/lib/DatabaseFeatureSettings.kt` | [stock-market.md](stock-market.md) |
| 惩罚与检举体系 | `scripts/wayzer/ext/playerMute.kts`、`playerBuildBan.kts`、`cmds/voteOb.kts`、`voteMute.kts`、`user/punishmentReport.kts` | [punishment-system-design.md](punishment-system-design.md) |
| 数据库与持久化 | `scripts/coreLibrary/db/`、`wayzer/lib/MdtStorage.kt`、`tools/db-migration/` | [database-system.md](database-system.md) |
| 技能系统 | `scripts/wayzer/user/ext/skills.kts`、`skillsCommon.kts`、`skillsLevel2.kts`、`skillsLevel3.kts`、`skillsHybrid.kts`、`skillsGodAdmin.kts`、`wayzer/user/skillShop.kts` | [skill-system.md](skill-system.md) |
| 抽奖系统 | `scripts/wayzer/user/ext/skillsLottery.kts`、`skillsLotteryUnits.kts` | [lottery-system.md](lottery-system.md) |
| 商店系统 | `scripts/wayzer/user/shopCore.kts`、`shopList.kts`、`titleShop.kts`、`skillShop.kts` | [shop-system.md](shop-system.md) |
| 成就系统 | `scripts/wayzer/user/achievement.kts` | [achievement-system.md](achievement-system.md) |
| 帖子系统 | `scripts/wayzer/user/forumPosts.kts` | [forum-posts.md](forum-posts.md) |
| Wiki 系统 | `scripts/wayzer/user/wiki.kts` | [wiki-system.md](wiki-system.md) |
| 排行榜 / 私聊 / Tips / 介绍 / 地区语言 / 进服长名折叠 | `scripts/wayzer/user/leaderboard.kts`、`privateMessage.kts`、`tips.kts`、`scripts/wayzer/ext/serverDescription.kts`、`regionAutoLang.kts`、`ipRegion.kts`、`welcomeMsg.kts`、`joinNameDisplay.kts` | [leaderboard-system.md](leaderboard-system.md) · [private-message.md](private-message.md) · [tips-system.md](tips-system.md) · [server-description.md](server-description.md) · [region-welcome-language.md](region-welcome-language.md) · [join-name-display.md](join-name-display.md) |

### 安全风控、性能、网络与地图玩法

| 模块 | 主要脚本路径 | 权威领域文档 |
|---|---|---|
| 安全风控、一键游客锁定与反刷 | `scripts/wayzer/security/securityGuard.kts`、`guestLockdown.kts`、`banIpCommands.kts`、`forceObAutoCleaner.kts` | [security-guard.md](security-guard.md) |
| IP 准入风控（机房/VPN/Tor） | `scripts/wayzer/security/ipAccessGuard.kts` | [ip-access-guard.md](ip-access-guard.md) |
| DOS 黑名单 IP 白名单 | `scripts/wayzer/security/dosWhitelist.kts` | [dos-ip-whitelist.md](dos-ip-whitelist.md) |
| 批量框选拆除监控 | `scripts/wayzer/ext/idleBreakGuard.kts` | [idleBreakGuard.md](idleBreakGuard.md) |
| 逻辑绘图/显示器管控 | `scripts/wayzer/map/logicDrawGuard.kts` | [logic-draw-guard.md](logic-draw-guard.md) |
| 统一性能与压力保护 | `scripts/wayzer/map/performanceGuard.kts`、`performanceGuardExperimental.kts`、`serverPressure.kts`、`serverPressureActions.kts`、`scripts/wayzer/reGrief/trafficMonitor.kts` | [performance-guard.md](performance-guard.md) |
| 网络同步与完整重同步 | `scripts/wayzer/reGrief/worldResyncCoordinator.kts`、`syncThrottle.kts`、`coreUnitRespawnCompat.kts` | [v159-network-sync.md](v159-network-sync.md) |
| 外部 CP / Data Assets 热重载 | `scripts/wayzer/map/externalCpHotReload.kts`、`scripts/coreMindustry/contentsTweaker.kts` | [v159-data-assets-hot-reload.md](v159-data-assets-hot-reload.md) |
| 地图 DP 标签（`@dp`/`@nodp`） | `scripts/wayzer/map/mapDpTags.kts` | [map-dp-tags.md](map-dp-tags.md) |
| 地图脚本与投票存档 | `scripts/mapScript/`、`scripts/wayzer/cmds/voteSave.kts` | [map-scripts.md](map-scripts.md) · [vote-save.md](vote-save.md) |
| 杂交单位玩法 | `scripts/mapScript/tags/hybrid.kts`、`scripts/wayzer/user/ext/skillsHybrid.kts` | [hybrid-system-design.md](hybrid-system-design.md) · [hybrid-unit-catalog.md](hybrid-unit-catalog.md) · [advanced-hybrid-turrets.md](advanced-hybrid-turrets.md) |
| 服务端版本兼容记录 | 跨脚本兼容桥 | [official-v159-compat.md](official-v159-compat.md) |

### 菜单、门户 Web 与更新器

| 模块 | 主要代码路径 | 权威领域文档 |
|---|---|---|
| `/help` 分区帮助菜单 | `scripts/coreMindustry/menu.kts` | [help-menu.md](help-menu.md) |
| MenuV4 服务端菜单与跨菜单导航 | `scripts/coreMindustry/lib/menuV4.kt`、`menuV4Theme.kt`、`menuV4Components.kt`、`menuV4Textures.kt`、`menuNav.kt` | [custom-menu.md](custom-menu.md) |
| Agent 菜单可视化预览与布局体检 | `tools/menu-preview/`、`scripts/wayzer/cmds/menuPreviewCapture.kts` | [../tools/menu-preview/README.md](../tools/menu-preview/README.md) |
| 门户 Web（实时状态/股市K线/公开榜单/上传/审核/日志） | `stats-web/` | [web-portal.md](web-portal.md) / [../stats-web/README.md](../stats-web/README.md) |
| 服务器状态与股市行情 JSON 契约 | `scripts/wayzer/ext/serverStats.kts`、`scripts/wayzer/user/stockMarket.kts` | [server-status-stats.md](server-status-stats.md) · [stock-market.md](stock-market.md) |
| 游戏内实时事件流 JSONL 契约 | `scripts/wayzer/ext/liveEventFeed.kts` | [live-events-feed.md](live-events-feed.md) |
| 生产自动更新器 | `updater/` | [../updater/README.md](../updater/README.md) |

---

## 5. 设计原则、系统例外与实现参考（防越界与权责对照）

> **核心防错原则**：开发任何功能时必须严格区分「全服设计原则」、「系统局部例外」与「实现参考」；**绝对禁止把某系统的局部例外私自外推成全服规则或套用到其他业务入口**。

| 分类 | 核心定义 | 现行案例与禁止外推边界 |
|---|---|---|
| **设计原则**（全服刚性不变量） | 跨模块共同遵守的资金、身份、稳定性与数据隔离底线 | 1. **MDC 货币约束**：MDC 一律为非负整数，**可归零不可负债**；正常消费扣费（`/shop`、`/titleshop`、`/skillshop`、红包、股票下单保证金）**余额不足必须拒绝**，绝不允许负数透支；<br>2. **正式账号主体**：MDC 经济（获取/消费/转账/红包/股票）只对已登录 `account:<id>` 开放；<br>3. **主线程与库保护**：主线程零阻塞查库/写库，核心 `.kt` 修改必须清缓存冷启，全部业务表禁用级联删除外键。 |
| **系统例外**（仅限已登记局部场景） | 为特定业务场景保留的特例规则，作用域仅限当前模块 | 1. **签到负倍率亏损**（`signIn.kts`）：赌狗/久留美抽中负倍率时只扣当前 MDC、**最低扣至 `0`**（不扣累计 MDC、不负债）；**不可将此“扣到 0 放行”外推到商店购买或股票扣费（商店余额不足必须拒绝）**；<br>2. **邮件/抽奖临时双因子主体 `staff:<uuid>`**（`mailSystem.kts` / `trustLevel.kts`）：仅为未注册正式账号的 `3++`/`4` 级管理员领奖、邮管（仅 4 级）与 FEFO 券抽奖而设；**不可把 `staff:<uuid>` 直接推广到 `/shop` 商店、`/signin`、`/pay` 或 `/stock` 股票市场**；<br>3. **股票保级底仓**（`stockMarket.kts`）：银证转入预留主钱包降级线底仓，证券余额亏损/强平最多归零、零穿仓，盈利转出仅加 `current_points`。 |
| **实现参考**（可复用技术模式） | 工程组件、API 与代码结构模板，不是不可突破的语义约束 | 例如 `registerShopTab`、`/titleshopadmin` 表驱动商品、`MenuV4` 组件与主题、`MdtStorage` 行锁重试、`SkillMainMenuRegistry`、`config.key` 调参。同类扩展应直接参考现行代码落地，不需当作跨系统特例。 |

### 决策权分级

| 变更性质 | 决策主体 | 典型示例 |
|---|---|---|
| 全服方向、跨系统经济口径、改变全服货币体系、权限模型变更 | **负责人决定** | 允许全服 MDC 负债、修改 `total_points` 统计算法、修改 `3++` / `4` 级权限模型、新增高杠杆衍生资金机制 |
| 局部玩法数值、UI 或功能行为出现实质性取舍 | **当前需求方确认** | 新功能方案取舍、风控阈值偏向、特定系统开启范围 |
| 已有体系内的常规新增、同类菜单入口与技术实现细节 | **Agent / 协作者自查现行代码直接解决** | 使用现有接口在商店新增普通称号/技能商品、接入已有 `MenuV4` / `MenuNav` 组件、同步修复常规 Bug |

---

## 6. 长期架构不变量与已否决需求

1. **稳定性与网络语义优先**：不破坏原生连接/重生/可靠包语义；关键状态（建筑血量、死亡、生成）不降级为不可靠 UDP，实体快照不改成可靠 TCP；队列、反射与异步任务须有界超时并在异常时回退或放行。
2. **数据与性能隔离**：`MdtSettings` 只存系统标量；主线程热路径禁止 `Groups.all` 全实体遍历；极端换图仅在当前与平均 TPS 同时低于 5 且持续 120 秒时触发。
3. **已明确否决的需求（勿再提议）**：
   - 禁言拦截扩展到 `/r` 或私聊命令；`/vote text` / `/vote sc` 增加冷却或敏感词过滤；
   - 玩家名规范化、同名冒充检测、投票文案追加 UUID 或等级后缀；IP 风控增加互骂/刷屏等行为语义规则；
   - 自定义小音效切换至 Sound 通道或修改客户端；将 `6859` 控制台端口暴露公网。
