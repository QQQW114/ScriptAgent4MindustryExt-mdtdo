# MDT 数据库/持久化说明

## 数据库连接

游戏服通过 `coreLibrary/DBConnector.kts` 建立 HikariCP 5.1.0 连接池。`coreLib.db.DBApi` 位于 `coreLibrary/db/lib/DBApi.kt`，负责按 Exposed 表定义初始化和升级表结构，并通过 ScriptAgent 3.4 的全局 `Services` 提供连接。停服或禁用连接器时关闭连接池。驱动与连接池由连接器自己的类加载器加载，公共 `coreLibrary/db` 模块只提供 Exposed 和数据库服务接口。

在服务端的 `config/scripts/data/config.conf` 中配置 `coreLibrary/DBConnector`。PostgreSQL 使用 `jdbc:postgresql://127.0.0.1:5432/<库名>`、该游戏服专用 `user` 与 `password`。`driverMaven` 为 `org.postgresql:postgresql:42.7.5`，`driver` 为 `org.postgresql.Driver`。连接器按 JDBC URL 识别默认驱动，可按需显式指定。`preserveKeywordCasing` 默认开启。切换库、更新驱动或调整池参数时完整重启服务端。

| 连接池设置 | 默认值 |
|---|---:|
| `poolMaximumPoolSize` | 10 个连接 |
| `poolMinimumIdle` | 2 个连接 |
| `poolConnectionTimeoutMs` | 5,000 毫秒 |
| `poolIdleTimeoutMs` | 600,000 毫秒 |
| `poolMaxLifetimeMs` | 1,800,000 毫秒 |
| `poolLeakDetectionThresholdMs` | 10,000 毫秒，设为 0 关闭 |

H2 文件模式使用 `com.h2database:h2:2.0.206` 与 `org.h2.Driver`，默认 `jdbc:h2:H2DB_PATH` 指向 `config/scripts/data/h2DB.db`，磁盘文件为 `h2DB.db.mv.db`。缺失的 H2 参数会补上 `MODE=MySQL`、`DB_CLOSE_DELAY=-1`、`DB_CLOSE_ON_EXIT=FALSE`。MySQL 兼容模式供 Exposed 的 `insertIgnore` 使用。报表日期分组、批量更新和封禁索引需同时支持 PostgreSQL 与 H2。

仅 H2 文件模式默认在启动时及之后每 5 分钟通过 `Dispatchers.IO` 执行 `SELECT 1` 预热。管理员可用 `/diskwarmup [status|on|off|now|interval <1~1440>]` 调整，权限为 `coreLibrary.admin.diskWarmup`，默认 `@admin`。对应设置是 `h2DiskWarmupEnabled` 与 `h2KeepAliveMinutes`。

## 线程与缓存

- 业务脚本通过 `Dispatchers.IO` 或异步写入队列访问数据库。`HeadlessApplication` 上的事件、占位符和渲染只读内存缓存。缓存未命中时异步预加载，玩家消息、界面、组和地图操作回游戏线程执行。
- 共享缓存使用有界、线程安全的 Guava 缓存，按场景设置过期时间、预加载和失效。玩家离服时清理会话状态。菜单切换时可以批量读取快照。
- `MdtStorage` 与封禁存储记录 `[数据库][主线程违规]` 和调用栈。业务事务耗时达到 200 毫秒时记录调用函数、线程与耗时，达到 1,000 毫秒标记为严重慢事务。
- `DBApi.registerTable(*MdtStorage.tables())` 由 `wayzer/mdtDatabase.kts` 调用。核心存储 `.kt` 变更使用 `pwsh -NoProfile -File tools/mdt-dev.ps1 verify -Mode cold -ClearCache` 清缓存冷启动。

## 数据库业务功能总开关

数据库业务总开关控制可选游戏功能。数据库连接、账号登录、信任权限、封禁、禁言、IP 风控和性能保护始终启用。

当前可管理的十二项业务：

- 在线时长自动记录；
- 成就系统与自动检测；
- 数据库 Wiki；
- 玩家 MDC 转账与红包；
- 最近玩家加入/离开记录及离线管理面板；
- 信任等级自动晋升/降级检测；
- 资历等级自动晋升/调整检测；
- 排行榜；
- 玩家信息面板中的称号、在线时长、赞踩、认可、MDC 等数据库资料显示；
- 每日/每周签到系统；
- 游戏内邮件系统与后端计数型资产交换接口；
- 社区模拟盘（关闭时按 [模拟盘规则](stock-market.md) 进入退场态）。

持久化与切换规则

- 总开关 `databaseBusinessFeaturesEnabled` 默认开启，使用 ScriptAgent `config.key` 落盘；它作为覆盖层，不改写十二个子开关的原值，重新开启后恢复原先配置。
- 子开关使用现有 `MdtSettings`，键名为 `serverFeatures.database.<feature>.enabled`，缺失时全部按 `true` 补齐。
- 成就、Wiki、排行榜来源数据、红包、邮件和最近玩家记录独立于业务开关保留；邮件系统 6 张新表均禁用级联外键删除。
- 红包过期退款维护即使在“转账/红包”关闭时仍继续，避免已发红包的资金永久冻结。
- 在线时长关闭时会先精确结算到切换时刻；停用期间不记录，也不会在重新开启后补记。管理员手动设置/增加在线时长不受影响。
- 信任/资历开关只停止自动脏标记、批处理与周期复查；管理员手动检查、设置和锁定仍可使用。
- 玩家资料显示关闭后，玩家交互、处罚、观战、禁建等按钮继续存在；底层仍读取必要信任等级，防止通过关闭资料显示绕过权限边界。
- Wiki、成就、排行榜、最近玩家和资料缓存均在关闭时清理；异步读取使用状态/代次复核，不能在关闭后以“晚到任务”重新回填缓存或继续写库。

4级管理根指令（控制台也可使用）：

- `/databasefeatures [status|menu|on|off]`
- `/playtimerecording [on|off]`
- `/achievementtoggle [on|off]`
- `/wikitoggle [on|off]`
- `/mdctransfertoggle [on|off]`
- `/recentplayerrecording [on|off]`
- `/trustpromotiontoggle [on|off]`
- `/senioritypromotiontoggle [on|off]`
- `/leaderboardtoggle [on|off]`
- `/playerprofilestats [on|off]`
- `/signintoggle [on|off]`
- `/mailtoggle [on|off]`
- `/stocktoggle [on|off]`

`/serverfeatures` 菜单已增加数据库业务子菜单；上述根指令会被 `/help` 的权限过滤搜索自动索引。总开关与十二个子开关默认均为开启。

两服共用数据库访问源码和业务开关定义，但本地数据库连接、业务数据与各服开关实际值分别管理；迁移不得将主服数据或开关值写入分服数据库。

## 现有表分组

### 账号/绑定

- `MdtAccounts`
  - QQ 账号名、密码哈希、账号状态、创建时间、最近登录时间。
- `MdtAccountBindings`
  - 保存 QQ 绑定记录，按账号 ID 索引。
- `MdtPlayerSubjects`
  - 保存游戏 UUID 与账号主体 `account:<id>` 的映射，按账号 ID 索引。
  - 记录最近名字、IP、USID、登录时间。
- `MdtIpAccountBindings`
  - 旧版 `1IP=1账号` 绑定表；当前不再作为硬限制，只用于兼容清理与排查。
  - 记录最近名字、UUID、USID、首次绑定时间、最近出现时间。
- `MdtIpLastIdentities`
  - 保存每个 IP 对应的最近一次身份及时间，用于同 IP 进服提示。`expires_at` 带索引，记录保留 30 天，在账号 IP 风控脚本启动时及之后每 6 小时清理。
- `MdtPlayerLangs`
  - 保存账号语言偏好。游客语言只保留在当前会话内存。
- `MdtSettings`
  - 保存功能开关、邮箱绑定及奖励、小型全局状态和有界快照。风险 IP 仍使用 `account.ipRisk.index`、`account.ipRisk.<ip>` 与 `account.ipKick.<ip>`。`playerInfo.recentPlayers.v1` 至多保留 1,000 条最近玩家记录。
  - 服务器功能键包括 `serverFeatures.mdcSettlementMultiplier`、`serverFeatures.forumEnabled`、`serverFeatures.registrationOnlineRequirementHours`、`serverFeatures.socialActionsEnabled`、`serverFeatures.defaultBoundTrustLevel`。默认值分别为 `1`、`true`、`1`、`true` 和 `1`。默认绑定等级同时作为信任与资历下限。
  - 数据库业务子开关统一使用 `serverFeatures.database.<feature>.enabled`（涵盖 `playTimeRecording`、`achievement`、`wiki`、`mdcTransferAndRedPacket`、`recentPlayerRecording`、`trustPromotion`、`seniorityPromotion`、`leaderboard`、`playerProfileStats`、`mail`、`signIn`、`stockMarket`），缺失时默认开启。多键读取使用批量查询，多键写入在单一事务中批量更新。
- `MdtKvExpirable`
  - 保存验证码发送限流、邮箱引导关闭记录、Wiki 和帖子删除频控，以及检举冷却。读取仅返回未过期记录，`expires_at` 带索引。存储层提供按到期时间删除的接口，目前没有定时调用。

账号登录后，持久化主体为 `account:<正整数 ID>`。信任和 MDC、资历、成就、随机形态、赞踩与认可汇总、称号、购买记录、技能、界面偏好与语言按账号持久化。游客玩法状态留在会话内存，封禁、禁言和 IP 风控保留必要的设备标识。历史设备 UUID 残留 MDC 只在确认该设备原先就绑定同一账号时并回该账号。

默认绑定等级批量调整复用 `MdtAccounts`、`MdtTrustProfiles` 与 `MdtSeniorityProfiles`：

- 不执行 DDL，不要求旧数据库预先迁移表结构；
- 以 `account:<id>` 为账号主体，按每批 400 个 UID 查询/更新，避免数据库参数数量上限；
- 整次设置写入、信任/资历缺失资料插入和低等级提升位于同一个事务，失败整体回滚；
- 只提升缺失或低于新默认值的账号资料，不降级现有玩家，也不会授予信任 `3+`、`3++`、`4` 或资历 `4`；已锁定的资历若低于全局默认下限，仍会被抬高，但锁定状态不变；未锁定资历的自动检测也会以该默认值作为已绑定账号下限；
- 存储层分别返回信任/资历的扫描、插入、提升计数，不把大规模 UID 列表搬回游戏线程；业务层清空两套等级缓存并只刷新当前在线玩家。
- 旧数据库首次运行新脚本时会执行一次兼容扫描；完成后写入标记，下次启动不重复全库扫描。若中途失败，不写标记，下次启动安全重试。

自动登录只检查游戏 UUID + USID，不检查 IP。`last_ip` 仍保留为最近登录记录字段，但不作为登录条件。

密码哈希已实现于 `wayzer/user/accountPassword.kts`：使用 JDK 自带 `PBKDF2WithHmacSHA256`、随机盐、`120000` 次迭代，格式类似 `pbkdf2$iterations$salt$hash`。管理员重置密码时输入明文新密码，脚本内部哈希保存；游戏内重置通过输入框收集新密码，避免把明文密码写进聊天/服务器日志。

账号删除/注销会删除 `MdtAccounts`、对应 `MdtAccountBindings`、对应 `MdtIpAccountBindings`，并清空该账号主体 `account:<id>` 及已绑定游戏 UUID 主体下的业务数据，包括MDC、资历/在线时长、赞踩、认可、称号、成就、技能、随机形态、禁言、帖子/评论、红包记录等。

### 信任/MDC

- `MdtTrustProfiles`
  - `manual_level_code`
  - `level_locked`
  - `current_points`
  - `total_points`

- `MdtSeniorityProfiles`
  - `level_code`：资历等级 `0-4`，自然晋升最高写入 `3`。
  - `level_locked`：是否锁定资历自动调整。
  - `play_millis`：累计在线时长；指令以小时为单位显示/设置。

### 抽奖保底与全服共享池

由 `wayzer/user/ext/skillsLottery.kts` 通过 `DBApi.registerTable` 注册以下三张表，全部读写在 `Dispatchers.IO` 执行：

- `MdtLotteryPity`
  - `uid`（主键，`varchar(64)`）：账号主体 ID。
  - `pity`（`int`）：当前传说 80 抽保底累计抽数，命中传说/超越或触发 80 抽保底时归零。
  - `updatedAt`（`long`）：最近更新时间戳（毫秒）。
- `MdtLotteryExtraState`
  - `uid`（主键，`varchar(64)`）：账号主体 ID。
  - `pity300`（`int`）：个人 300 抽超越大保底累计抽数，命中超越或触发 300 抽大保底时归零。
  - `lastFreeDrawDate`（`varchar(16)`）：最近一次每日免费抽的服务器本地日期键（`yyyy-MM-dd`）。
  - `updatedAt`（`long`）：最近更新时间戳（毫秒）。
- `MdtLotteryGlobalState`
  - `key`（主键，`varchar(32)`）：固定为 `"global"`。
  - `resonanceCount`（`int`）：全服 300 抽共享池当前充能抽数（仅付费抽计数，命中超越额外 +50，满 300 溢出结转）。
  - `totalRounds`（`int`）：全服共享保底历史累计触发轮次。
  - `roundMvpJson`（`text`）：本轮各玩家付费充能贡献统计，用于满 300 抽时公示本轮 MVP。
  - `updatedAt`（`long`）：最近更新时间戳（毫秒）。

### 赞/踩

- `MdtReputationStats`
  - 被赞、被踩、送出赞、送出踩总数。
- `MdtReputationDaily`
  - 每日每个发起者对每个目标的赞/踩计数。
  - 用于每日额度限制，按目标与日期建立索引。

### 认可

- `MdtRecognitionStats`
- `MdtRecognitionPairs`
- `MdtRecognitionDaily`

用于保存被认可/认可他人总数、每对玩家是否已认可过，以及每日认可限制。

### 称号

- `MdtTitleDefinitions`
- `MdtPlayerTitles`
- `MdtEquippedTitles`

系统内置 `guest` 游客称号仍在脚本内定义；成就、商店等后续发放的动态称号会写入数据库。

### 商店

- `MdtTitleShopItems`
  - 称号商店商品配置：商品 ID、称号实际内容或 `custom:<长度>`、售价、等级要求、认可数要求、启用状态。
- `MdtShopPurchaseStats`
  - 玩家在各商店购买某商品的次数统计，用于后续成就、排行、消费统计或限购规则。
- `MdtPlayerSkills`
  - 玩家已购买/解锁的技能 code 与来源。

称号商店商品不硬编码在菜单里，管理员可通过 `/titleshopadmin` 修改；首次启用且商品表为空时会写入预设商品。
技能商店当前商品为脚本内预设，玩家购买结果写入 `MdtPlayerSkills`。

### 成就

- `MdtPlayerAchievements`
  - 保存玩家已完成成就 code、来源与完成时间。
- `MdtCustomAchievements`
  - 保存管理员自定义成就定义：名称、启用/隐藏状态、条件类型/条件值、MDC奖励、称号奖励。

### 随机形态与处罚

- `MdtRandomForms` 保存账号当前形态（`daily_reward_date` 为历史兼容保留字段，已不再写入）。
- `MdtSignInDaily` 与 `MdtSignInWeekly` 分别按 `(sign_date, subject_uid)` 与 `(week_key, subject_uid)` 唯一约束保存每日签到记录及 `3++`/`4` 级每周固定工资领取记录，并在账号注销时清理。
- `MdtMutedPlayers` 保存禁言对象、理由及处理人。
- `PlayerBanV2` 保存封禁记录，按结束时间索引。`PlayerBanIds` 关联封禁记录与目标 ID、短 ID，两种目标均按等值索引查询。
- `MdtPunishmentReports` 保存被检举对象的累计次数、限制到期与投票发起限制到期。检举冷却存入 `MdtKvExpirable`。

### Wiki 与帖子

- `MdtWikiPages` 保存词条 ID、标题、正文、预览、历史、更新人、保护状态、删除元数据和排序。删除状态带索引。更新或删除词条时按词条失效缓存。

- `MdtForumSections`
  - 保存帖子分区 code、显示名、介绍、排序和启用状态。
- `MdtForumPosts`
  - 保存帖子所属分区、作者、标题、正文、置顶状态、评论数、从帖子入口产生的作者赞踩成功点击数、创建/更新时间。
  - 按状态、置顶与 ID 以及作者与创建时间建立索引。
- `MdtForumComments`
  - 保存帖子评论，按帖子与状态建立索引。
- `MdtForumAuthorStats`
  - 保存玩家历史累计发帖数，用于“首次发贴”等成就和后续排行/统计扩展。

帖子系统的“为作者点赞/点踩”实际写入玩家赞踩表 `MdtReputationStats` / `MdtReputationDaily`，帖子表内的作者赞踩成功点击数只用于旧帖清理排序，不作为独立赞踩系统。

帖子系统还会在 `MdtSettings` 中保存：

- `forum.stats.totalPosts`：历史累计总发帖数。
- `forum.stats.initialized.v1`：发帖统计初始化标记。
- `forum.lockedPostIds`：被锁定、不会被自动清理的帖子 ID 列表。
- `forum.postChangeHistory`：最近 10 条玩家修改/删除帖子记录。

### 游戏内邮件

详见 [mail-system.md](mail-system.md)。全部邮件表均禁用级联外键删除，保留操作快照与审计记录：

- `MdtMail`：邮件主表（标题、正文、模板槽位、发信人快照、目标模式、单人 MDC、补发策略、截止时间、`status`、`deleted`）。
- `MdtMailRecipient`：收件人与领取/阅读状态，以 `(mail_id, recipient_uid)` 唯一索引保证幂等领取与补发去重。
- `MdtMailReward`：每封邮件的附加奖励明细（`MDC`、`LOTTERY_TICKET` 等）。
- `MdtMailTicketLot`：邮件发放抽奖券批次表，继承原邮件截止时间并支持抽奖与资产划转时按 FEFO 顺序拆分核销。
- `MdtMailAudit`：发送、撤回、领奖、登录补发、抽奖券消耗/回滚、双因子转正归档与计数型资产交换的完整审计表。
- `MdtMailStaffCredentials`：未注册 `3++`/`4` 级管理员的 UUID+USID 双因子邮件凭据白名单。

### MDC红包

- `MdtRedPackets`
  - 红包主体：发包者、总额、剩余额度、总份数、剩余份数、留言、状态、创建/过期时间。
  - 按状态与过期时间以及发送者建立索引。
- `MdtRedPacketClaims`
  - 抢红包记录：红包 ID、领取者主体、领取者名字、领取MDC、领取时间。
  - 红包与领取者设联合唯一约束，领取者另有索引。

玩家红包在账号之间划拨当前 MDC，过期未领部分退回发包者。系统红包由系统发放，领取计入当前与累计 MDC。余额扣减、红包余量和领取记录由数据库条件更新与事务保护。

红包抢完结算时会广播领取者列表与手气王排行；未登录游客不能抢红包，需要先登录或注册。

### 服务器状态统计

- `MdtStatsPlayers`
  - 以账号主体为主键记录首次、最近进入日期和当前等级，用于累计人数和等级分布。按 `last_join_date` 索引裁剪超出活跃保留窗口的历史游客记录。
- `MdtStatsActivePlayers`
  - 按日期与账号主体记录每日活跃明细。游客当日去重留在内存，进服、聊天和在线时长可以计入匿名汇总。默认保留 90 天，由 `activeKeepDays` 配置。
- `MdtStatsDaily` 默认保留 400 天，由 `dailyKeepDays` 配置。`MdtStatsHourly` 保留 14 天。

统计脚本在启动和跨天时裁剪明细。社区报表在数据库按日期聚合帖子与评论。实时快照及跨重启累积值的详细口径见 [服务器状态统计](server-status-stats.md)。

### 性能优化

常驻/实验性性能优化系统使用 `MdtSettings` 保存小型全局状态：

- `performanceGuard.mode`：当前性能优化模式，`normal` / `off` / `experimental`。
- `performanceGuard.experimental.previousMode`：开启实验性优化前的模式，用于关闭或兜底换图后恢复。
- `performanceGuard.experimental.disabledLogicPositions`：实验性优化关闭过的逻辑处理器位置列表。
- `performanceGuard.experimental.forceChangingMap`：实验性兜底换图期间临时绕过地图筛选拦截。
- `serverPressure.tpsThresholds`：管理员在游戏内设置的 TPS 压力阈值，格式为 `L1,L2,L3,L4,恢复`。
- `trafficMonitor.budgetMbps`：实验性上行预算，默认 18 Mbps。

## H2 与 MVStore 离线迁移

使用 `tools/db-migration/Invoke-MdtPgMigration.ps1`。需要 JDK 21 和 H2 `2.0.206`、PostgreSQL JDBC `42.7.5`、MVStore `2.3.232` 三个 JAR。默认从 `mdtserver/libs` 读取，可用 `-LibDir` 指定依赖目录。使用停服冷备的 `h2DB.db.mv.db` 与 `kvStore.mv` 副本作为只读输入。

1. 让新版游戏服使用目标 PostgreSQL 空库冷启动，按 Exposed 定义建表，再停服。迁移保留 `TableVersion` 与初始化锁表，替换目标库的初始化业务记录。目标库已有账号等业务记录时，工具拒绝重复导入。
2. 运行迁移命令。JDBC URL 填主机、端口和库名，用户名用 `-Username`。密码从当前进程的 `PGPASSWORD` 读取，或由命令交互输入。
3. 保持目标库停服，使用同一参数加 `-VerifyOnly` 复核。`-AsOf` 是迁移清洗基准，格式为 ISO 8601 时间戳。第一次运行可省略，复核时传入迁移输出中的同一个基准时间。
4. 核验通过后用目标库冷启动。继续保留原 H2、MVStore 和连接配置的停服备份。已成功提交的导入如需回退，停服后恢复原数据库连接配置及对应备份，再重启。

```powershell
$cutoff = [DateTime]::UtcNow.ToString('o')
pwsh -NoProfile -File tools/db-migration/Invoke-MdtPgMigration.ps1 `
    -H2File backup/h2DB.db.mv.db -KvFile backup/kvStore.mv `
    -JdbcUrl 'jdbc:postgresql://127.0.0.1:5432/mdtdo' -Username mdtdo_app -AsOf $cutoff
```

- 离线清洗保留截止时间前 30 天的同 IP 身份、90 天的活跃明细、400 天的每日汇总及 14 天的小时汇总。超出 90 天的历史游客登记和无有效账号归属的成长资料会剔除。
- Wiki 和检举记录分别转换成结构化表，未过期的限流键进入 `MdtKvExpirable`。有效账号的 `langSettings` 进入 `MdtPlayerLangs`，封禁目标与短 ID 重建到 `PlayerBanIds`。未匹配外键的处理计数列入清洗输出。
- 写入、逐行核验和自增序列重置由一次事务完成，失败时回滚。工具核对表行数与内容、账号积分合计及每张自增表的序列，并验证账号与帖子可取得下一个 ID。验证临时行会回滚。报告只输出数量、汇总及失败位置。

## 维护边界

- 功能脚本负责晋升、成就、赞踩限制等业务规则，存储层负责表和事务。`MdtSettings` 用于小型全局设置，结构化业务数据使用独立表。排行榜以联表和 SQL 聚合读取批量结果。
- 新增游戏内邮件、背包或扩展经济玩法时，各业务使用独立表（例如社区模拟盘使用 `MdtStockV2State`、`MdtStockV2Symbols`、`MdtStockV2Accounts`、`MdtStockV2Holdings`、`MdtStockV2Positions`、`MdtStockV2PoolDailyGrants`、`MdtStockV2PoolRatioAudit`、`MdtStockV2PoolBalanceAudit`、`MdtStockV2Restitution` 九张轻量表，详见 [模拟盘文档](stock-market.md)）。按账号、对象 ID、状态和时间等实际查询条件建立索引，同一个业务单号用唯一约束做幂等控制。
- 模拟盘仍只有一套行情、个人资金账户和报价脉冲。水池状态以 `global`（普通）、`staff`（3++ 及以上管理层）分别计账；现货和杠杆仓位在入场时固化所属池，旧仓及旧审计记录默认 `global`。历史每日补给主键保留上海日期，管理池使用 `staff:YYYY-MM-DD`；重启或并发刷新不得向同一池同日发放两次。手调与日补的审计分开，不改个人钱包或旧流水。
- 涉及 MDC、物品或持仓的业务应将流水与当前余额分开存储。扣款使用数据库条件更新，例如 `UPDATE ... SET balance = balance - :cost WHERE ... AND balance >= :cost`，以受影响行数判断成功。在同一个事务中扣减余额并写入唯一单号流水，重复单号不得再次扣款。
- 门户使用专用 `web_readonly` 角色查询公开排行榜视图，见 [门户 Web](web-portal.md)。
