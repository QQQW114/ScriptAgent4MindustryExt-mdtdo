# 游戏内邮件系统（Mail System）

> 本文记录 MDT DO 游戏内邮件系统的现行架构、身份核验、发信与补发规则、奖励核销、计数型资产交换后端接口、MenuV4 界面结构及数据库表定义。数据库底层基线见 [database-system.md](database-system.md)，账号与权限体系见 [trust-system.md](trust-system.md)，抽奖券核销规则见 [lottery-system.md](lottery-system.md)。

---

## 1. 模块组成与核心约定

| 路径 | 职责 |
|---|---|
| `scripts/wayzer/user/mailSystem.kts` | `/mail [admin]` 入口与全部 MenuV4 界面、模板系统、通用奖励注册表（`MAIL_REWARD_HANDLERS`）、登录自动补发与提示、计数型资产交换后端服务（`MAIL_EXCHANGE_ASSET_HANDLERS`） |
| `scripts/wayzer/lib/MdtStorage.kt` | 6 张邮件系统数据表定义、批发送（每批 300 条）、超时 `DISPATCHING` 清理/手工作废、领奖/撤回/补发/转正迁移/FEFO 券核销与回滚、统一按序加锁的原子资产划转与互换事务 |
| `scripts/wayzer/lib/TrustSystemEvents.kt` | 定义 `AccountSessionAuthedEvent`，在账号登录或注册成功后异步触发邮箱补发与待领提醒 |
| `scripts/wayzer/lib/DatabaseFeatureSettings.kt` | 提供 `DatabaseFeature.Mail` 业务开关枚举（对应设置键 `serverFeatures.database.mail.enabled`） |
| `scripts/wayzer/user/serverFeatureSettings.kts` | 提供 `/mailtoggle [on|off]` 根指令，支持 4 级管理员或控制台运行期启停邮件系统 |
| `scripts/wayzer/user/trustLevel.kts` | 提供 `resolveMailActorIdentity` 双因子主体解析与 `/mailstaffbind`、`/mailstaffunbind` 凭据管理指令 |
| `scripts/wayzer/user/trustPoint.kts` | 提供邮件 MDC 入账（`onMailMdcClaimed`）及资产交换余额同步（`onMailCurrentMdcSync`）提示与缓存刷新 |
| `scripts/wayzer/user/accountAuth.kts` | 登录/注册认证成功后广播 `AccountSessionAuthedEvent`，并在核验通过时自动调用 `MdtStorage.migrateStaffSubjectToAccount` |
| `scripts/wayzer/ext/playerInfoTripleTap.kts` | 个人中心（`/playerinfo` 选中自己）提供「游戏邮件」入口按钮（`self_mail`） |
| `scripts/wayzer/user/ext/skillsLottery.kts` | 抽奖鉴权接入 `resolveMailActorIdentity`；单抽/十连在同一事务内按 FEFO 顺序优先核销邮件券 |

- **时区口径**：所有邮件有效期、历史时间显示与管理员每日 MDC 额度重置均以 `Asia/Shanghai` 为准。
- **反连环删约束**：全部邮件主表、收件人表、奖励表、券批次表与审计表禁用级联删除外键，删除与撤回均走状态位与 `deleted` 逻辑标记，保留完整历史快照。

---

## 2. 身份主体与双因子准入规则

邮件、领奖与联动抽奖采用独立主体解析 `TrustLevel.resolveMailActorIdentity(player)`，严格拦截未认证普通游客：

| 玩家形态 | 解析主体 ID | 允许能力 | 约束说明 |
|---|---|---|---|
| 已注册并登录账号 | `account:<id>` | 收件、领奖、登录自动补发；仅 `4` 级开放 `/mail admin` 管理发信与资产交换接口 | 登录即用，账号注销时不级联抹除公共邮件记录；`3++` 及以下仅开放个人收件箱 |
| 原生在线管理员（`player.admin`）或已绑定双因子未注册 `3++` / `4` 管理 | `staff:<uuid>` | `4` 级与原生 `admin`：发信/管理与收件/领奖/抽奖；`3++`：仅收件、领奖与使用邮件券/MDC 抽奖（不可进 `/mail admin` 发信或管理） | 必须同时匹配启用的 `MdtMailStaffCredentials` 中 `uuid + usid`（原生在线 `admin` 直通 `4` 级） |
| 未登录普通游客 | 返回 `null` | 不可打开邮箱、不可收件或领奖 | 输入 `/mail` 或 `/lottery` 时提示先注册或登录账号 |

- **`staff:<uuid>` 作用域约束（系统局部例外）**：`staff:<uuid>` 仅用于邮件收件/领奖/管理（仅 `4` 级）以及联动的 `/lottery` FEFO 抽奖券核销；**不能直接推广到 `/shop` 商店、`/signin` 签到、`/pay` 转账或 `/stock` 股票交易（这些入口统一要求正式账号 `account:<id>`）**。

- **未注册管理员双因子管理**：4 级管理员或控制台可通过 `/mailstaffbind <在线玩家/3位id/#id> [3++|4]` 绑定当前在线对象的 UUID+USID 凭据（其中 `3++` 仅获授个人收件/领奖与 `/lottery` 资格，不可发信或进入邮件管理），通过 `/mailstaffunbind <玩家/3位id/#id/uuid>` 吊销凭据。
- **转正自动归档**：当持有 `staff:<uuid>` 资产的管理员后续注册或登录正式账号（经 `canMigrateStaffSubject` 双因子校验）时，`MdtStorage.migrateStaffSubjectToAccount` 在单事务内自动并回历史收件记录、活跃抽奖券批次（去重保护）及 `MDC` 资产，并在 `MdtMailAudit` 记录 `STAFF_MIGRATE`。

---

## 3. 指令、权限与发信边界

### 指令总览

| 指令 / 别名 | 权限 / 身份要求 | 说明 |
|---|---|---|
| `/mail [admin]`（`/邮箱`、`/邮件`、`/mailadmin`） | 有效邮件主体（`account:<id>` 或双因子 `staff:<uuid>`） | 默认打开个人收件箱；仅 `4` 级附带 `admin` 时进入邮件管理中心 |
| `/mailtoggle [on\|off]`（`/邮件开关`） | `wayzer.admin.serverFeatures`（4 级 / 控制台） | 运行期开关 `DatabaseFeature.Mail`（关闭后停用邮箱读写与后端资产交换） |
| `/mailstaffbind <玩家/3位id/#id> [3++\|4]`（`/邮件协管绑定`） | `wayzer.admin.trustLevel`（4 级 / 控制台） | 为未注册 `3++` / `4` 级管理员绑定 UUID+USID 双因子凭据（`3++` 仅收件/领奖/抽奖，`4` 级完整可用） |
| `/mailstaffunbind <玩家/3位id/#id/uuid>`（`/邮件协管解绑`） | `wayzer.admin.trustLevel`（4 级 / 控制台） | 解除指定未注册管理员的双因子凭据 |

### 管理权限边界（仅 4 级管理员可发信与管理）

- **准入门槛**：仅信任 `4` 级管理员（`account:<id>`、`player.admin` 或双因子 `4` 级 `staff:<uuid>`）可进入 `/mail admin` 新建发送、查看全服已发进度、撤回 `ACTIVE` 邮件及作废超时 `DISPATCHING` 邮件；`3++` 协管与普通已登录玩家一致，仅可使用个人收件箱。
- **正文模式**：`4` 级管理员可在「自由分段正文模式（标题最长 `48` 字符、正文最多 `2400` 字符、支持追加与撤销最后一段）」与「预设结构化模板（`server_cold_update_comp`、`maintenance_notice_comp`）」间切换。
- **署名样式**：发送者可在撰写台随时在 **以服务器名义（`服务器（管理：xxx）`，`SERVER`）** 与 **以个人名义（`管理员：xxx`，`ADMIN`）** 之间切换，渲染层与确认弹窗均强制展示最终署名。
- **单人每日限额与附件范围**：
  - `MDC`：每人每自然日上限 `500` MDC（`MdtStorage.DAILY_MAIL_MDC_LIMIT`），按发送者当日发出邮件的「单人可领面额（`perPersonMdc`）」之和累加统计，不乘收件人数。
  - `LOTTERY_TICKET`：每封可附带 `0~99` 张单抽免费券，无每日累计上限。

### 每日发信额度口径说明（按单人面额计扣，不乘人数）

- **计数口径**：`4` 级管理员每日 `500 MDC` 限额按**「该管理员当天发出的每封邮件中，单个收件人可领取的 MDC 面额（`perPersonMdc`）」累加统计**，不乘以邮件派发的目标人数。统计窗口按 `Asia/Shanghai` 自然日 `00:00` 重置，并在 `MdtStorage.createMailAndDispatch` 事务内通过发送者行锁串行校验，防止毫秒级连发越限。
- **典型数值示例**：
  - 若 `4` 级管理员向全服 `750` 名有效玩家发送一封每人可领 `500 MDC` 的邮件，该封邮件全服合计最高可被领取 `500 × 750 = 375,000 MDC`；发送后管理面板「每人今日已发 MDC」显示 `500 / 500`、「每人今日剩余 MDC」归 `0`，当日不可再发送任何带 MDC 的全服或指定邮件（仅发文本或单抽免费券不受 MDC 限额阻断）。
- **界面防误导提示**：管理中心 KPI、编辑台胶囊与确认发信弹窗统一以「每人今日已发 / 每人今日剩余」明确标注单人面额口径，并在预览与二次确认弹窗同步展示预计目标人数、最终署名及总派发面额（`单人面额 × 预计人数`），供运维发送前核对总发放规模。

---

## 4. 发信、补发、撤回与奖励机制

### 发信与补发规则

- **发送范围**：支持「全服有效账号（`ALL`）」与「指定玩家（`SELECTED`，支持在线点选与 QQ/账号 ID/短 ID/UUID 查询添加）」。全服发信按每批 `300` 条收件记录分块写入 `MdtMailRecipient`。
- **有效期与补发互斥**：有效期可选永久有效、`24` 小时、`3` 天、`7` 天、`30` 天或自定义天数（`1~365` 天）。**「允许截止前登录补发（`ALLOWED`）」与「永久有效（`claimDeadline = null`）」硬性互斥**，仅限设定期限的全服邮件允许补发。
- **登录自动补发**：玩家通过 `AccountSessionAuthedEvent` 完成登录/注册或携有效管理凭证进服时，后台异步扫描活跃 `ALL + ALLOWED` 且未过期的邮件并幂等写入收件记录；若玩家此前主动隐藏/删除过该邮件，不再重复补发。

### 撤回与通用奖励注册表

- **撤回与僵尸邮件兜底**：
  - **撤回语义（`RECALLED`）**：撤回仅阻止尚未领取的玩家继续领取，并在管理详情与玩家信箱中展示「已撤回」状态；已领取入账的 `MDC` 与抽奖券**不追回**。撤回操作强制记入 `MdtMailAudit(action="RECALL")`。
  - **异常派发兜底（`DISPATCHING` 清理）**：若服务端在跨批写入 `MdtMailRecipient` 中途意外崩溃导致主表滞留于 `DISPATCHING`，服务启动时自动扫表并将发起超过 `5` 分钟的滞留记录标为 `FAILED` + `deleted = true`（记入 `SEND_STALE_FAILED` 审计，同时释放发送者当日额度，且阈值保护避免误伤多服并行的正常派发）；管理详情页亦为滞留超过 `5` 分钟的 `DISPATCHING` 邮件提供「作废清理」按钮（`SEND_DISCARD`）。
- **奖励注册表（`MAIL_REWARD_HANDLERS`）**：发信校验、标签展示、截止说明与领后缓存同步统一表驱动。当前已注册：
  - `MDC`：领取时在单事务内同时累加当前 `MDC` 与累计 `MDC`，并刷新 `TrustPoint` 在线缓存与变动提示。
  - `LOTTERY_TICKET`：领取时在同一事务内向 `MdtMailTicketLot` 插入独立批次记录，严格继承邮件本身的 `claimDeadline`（邮件永久有效则批次也永久有效）。

---

## 5. 与抽奖系统联动（FEFO 核销与异常回滚）

- **准入扩展**：`/lottery` 在保留「已登录账号且资历 ≥ 2 级」基础上，额外向通过 `resolveMailActorIdentity` 双因子核验的未注册 `3++` / `4` 级管理员（`staff:<uuid>`）开放（未注册普通游客仍拒绝）；`staff:<uuid>` 抽中协议技能时按规则自动折算为永久免费抽奖次数，避免协议表产生临时 UUID 脏数据。
- **单事务核销优先级**：每次单抽/十连通过 `MdtStorage.inTransaction` 加主体行锁后按以下顺序扣费（任一环节余额不足则整笔拦截、零落盘）：
  1. 优先核销 `MdtMailTicketLot` 中未过期活跃批次，严格遵循 **FEFO（最早到期优先）** 顺序：`expiresAt IS NOT NULL` 优先于永不过期批次，非空 `expiresAt` 按升序消耗，同截止时间按 `id` 升序消耗；
  2. 不足部分消耗 `MdtLotteryExtraState.freeTickets`（永久抽奖券）；
  3. 仍不足部分按十连 9 折比例扣减 `MDC`（例如 10 抽先用 4 张券，剩余 6 抽扣除 `6 × 45 = 270 MDC`）。
- **异常自动回滚**：若扣费提交后、奖励发放落盘前发生异常中断，立即在 `NonCancellable` 事务中调用 `MdtStorage.restoreMailTicketLotsInTx` 按原消耗批次回补余量（受 `totalCount` 上限钳位）并写入 `LOTTERY_TICKET_ROLLBACK` 审计，同时返还扣除的 `MDC` 与保底状态。

---

## 6. 计数型资产交换后端接口（仅 4 级 / 系统权限，无 UI）

`MailSystem` 通过 `MAIL_EXCHANGE_ASSET_HANDLERS` 暴露可复用、表驱动的计数型资产单向划转与双边原子互换接口（面向后续交易、工坊、活动扩展，当前版本不提供菜单入口）：

- **公开函数**（均受 `DatabaseFeature.Mail` 开关约束）：
  - `supportedCountableExchangeAssets()`、`canAccessCountableAssetExchange(player)`、`getCountableAssetBalance(uid, assetType)`
  - `exchangeCountableAsset(operator, fromUid, toUid, assetType, amount, reason)` / `exchangeCountableAssetByOperatorUid(...)`
  - `swapCountableAssets(operator, sideAUid, assetTypeA, amountA, sideBUid, assetTypeB, amountB, reason)` / `swapCountableAssetsByOperatorUid(...)`
- **权限边界**：仅限 `4` 级管理员操作（已撤除 `3++` 调用权限）；其中 `*ByOperatorUid` 离线调用仅接受 `console`、`system` 或 `trustLevelOrder >= 4` 的持久化正式账号 `account:<id>`，拒绝离线 `staff:` 凭证与低权限主体。
- **并发安全与账务规则**：
  - 双边主体通过 `MdtStorage.lockMailSubjectsSortedInTx` 按 `uid` 字典序固定顺序执行 `MdtStorage.lockMailSubjectInTx`（并与 `migrateStaffSubjectToAccount` 转正迁移保持一致，附 `40P01`/`40001` 死锁冲突短退避重试），消除交叉死锁并保证高并发余额与券批次扣减不超支；
  - `MDC`：单次上限 `100,000`，仅划转 `current_points`，**不增加 `total_points`**（防止刷累计 MDC / 资历等级），同步刷新双方 `TrustPoint` 缓存与 `Mail:exchange` 短提示；
  - `LOTTERY_TICKET`：单次上限 `999`，按 FEFO 顺序从转出方扣减并向接收方拆分写入新 `MdtMailTicketLot`，**严格继承原批次 `mailId` 与 `expiresAt`**（绝不洗白有效期）；
  - 全程写入 `MdtMailAudit(action="EXCHANGE")`，记录精确方向、批次拆分明细与原因说明。

---

## 7. 数据表与 MenuV4 界面结构

### 数据库表结构

| 表名 | 用途 | 关键字段与约束 |
|---|---|---|
| `MdtMail` | 邮件主表 | 标题、正文、模板 key、槽位 JSON、发信人快照（`sender_uid`/`sender_name`/`sender_level`/`sender_mode`）、`target_mode`、`per_person_mdc`、`backfill_policy`、`claim_deadline`、`status`（`DISPATCHING`/`ACTIVE`/`RECALLED`/`FAILED`）、`deleted` |
| `MdtMailRecipient` | 收件人与状态 | `mail_id`、`recipient_uid`、`status`（`UNCLAIMED`/`CLAIMED`/`EXPIRED`）、`is_backfilled`、`read_at`、`claimed_at`、`deleted`；唯一索引 `(mail_id, recipient_uid)` |
| `MdtMailReward` | 奖励明细表 | `mail_id`、`reward_type`、`amount`、`meta_json`、`sort_order` |
| `MdtMailTicketLot` | 抽奖券批次 | `owner_uid`、`mail_id`、`total_count`、`remaining_count`、`expires_at`、`created_at`；索引 `(owner_uid, remaining_count, expires_at)` |
| `MdtMailAudit` | 审计日志表 | `action`（`SEND`/`SEND_FAILED`/`SEND_STALE_FAILED`/`SEND_DISCARD`/`RECALL`/`CLAIM`/`BACKFILL`/`LOTTERY_TICKET_USE`/`LOTTERY_TICKET_ROLLBACK`/`STAFF_MIGRATE`/`EXCHANGE`）、`actor_uid`/`actor_name`、`mail_id`、`target_uid`、`detail`、`created_at` |
| `MdtMailStaffCredentials` | 未注册管理双因子凭证 | 主键 `uuid`、`usid`、`level_code`（`3++`/`4`）、`bound_by_uid`/`bound_by_name`、`enabled`、`created_at`/`updated_at` |

### MenuV4 界面结构

1. **我的游戏收件箱**：顶部提供管理中心直达入口（仅 `4` 级显示）与刷新，展示主体标识、3 格 KPI（待领取/邮件总数/MDC 余额）、活跃邮件抽奖券与最早过期提示条、状态筛选（全部/可领取/已领取）、分页列表与邮件详情叠窗（含逐段分页阅读、一键领奖、隐藏归档）。
2. **邮件管理中心（4 级专属）**：展示每日已用/剩余 MDC 额度与全服已发邮件总览，提供「新建并发送邮件」「已发邮件管理与撤回」「我的个人收件箱」三个主入口。
3. **写信编辑台与模态选择器**：支持 `4` 级自由正文模式与预设模板切换、服务器/个人署名样式切换，提供「模板模式弹窗」「指定收件人管理弹窗（在线快速勾选 + 精确搜索）」「有效期选择弹窗」及「发送预览二次确认弹窗」。
4. **已发邮件列表与管理详情**：按发送时间倒序分页查看全服邮件领取进度（`claimed / total`）与状态，支持在管理详情弹窗中预览正文、附件清单及执行撤回确认。
