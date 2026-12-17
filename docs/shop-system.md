# 商店系统说明

> 本文面向开发与运维，记录统一商店中心、称号商店、技能商店的源码入口、经济底线、跨系统数据契约与扩展方式。具体商品清单与售价以源码和数据库为准，不在文档中重复抄录全量价格表。
> 关联文档：技能分类与释放规则见 [skill-system.md](skill-system.md)，抽奖与协议互通见 [lottery-system.md](lottery-system.md)，信任/资历与 MDC 经济口径见 [trust-system.md](trust-system.md)，邮件/抽奖临时主体例外见 [mail-system.md](mail-system.md)，表结构见 [database-system.md](database-system.md)。

---

## 源码入口与定义锚点

| 脚本路径 | 职责与关键定义锚点 |
|---|---|
| `scripts/wayzer/user/shopList.kts` | 统一 MenuV4 标签页商店中心 `/shop`（`openShopHub`、`registerShopTab`、兼容外部跳转的 `registerShop`、`ShopTabContext`） |
| `scripts/wayzer/user/shopCore.kts` | 通用消费校验、扣款与购买统计（`checkShopRequirements`、`completeShopPurchase`、`shopPurchaseCount`、`normalizeShopLevelCode`） |
| `scripts/wayzer/user/titleShop.kts` | 称号商店页签与管理指令（`presetItems`、`seedPresetItemsIfEmpty`、`loadSortedItems`、`validateCustomTitle`、`executeTitlePurchase`、`TITLE_SHOP_CACHE_TTL_MILLIS`） |
| `scripts/wayzer/user/skillShop.kts` | 技能商店双子页签、常规/协议技能清单与实现（`skillDefinitions`、`ProtocolTier`、`allProtocolSkills`、`unownedProtocolSkills`、`grantProtocolSkillFromLottery`、`buySkill`、`ShopSkillPrecheck`） |
| `scripts/wayzer/lib/MdtStorage.kt` | 持久化表定义与事务接口（`TitleShopItems`、`ShopPurchaseStats`、`PlayerSkills`、`recordShopPurchase`、`grantPlayerSkill`、`titleShopIsEmpty`、`isPersistentAccountUid`） |

---

## 玩家指令

游客可以浏览商品。购买称号和技能时，`shopCore.kts` 的 `completeShopPurchase` 核对正式账号后在 IO 线程处理。扣款、发放与购买统计在同一事务内完成；余额不足或重复发放时不扣款。身份和余额限制见[项目共识](architecture.md#5-设计原则系统例外与实现参考)。

- `/shop [页签code]`、`/商店`、`/shops`：打开 MenuV4 统一商店中心（内嵌「技能商店」`skill` 与「称号商店」`title` 页签，并共享顶部钱包/信任等级/被认可数面板）。
- `/titleshop`、`/称号商店`：直达商店中心的「称号商店」页签。
- `/skillshop [protocol|proto|协议]`、`/技能商店 [协议]`：直达商店中心的「技能商店」页签（常规商店技能 / 协议技能双子页签；传 `protocol`、`proto` 或 `协议` 直接切到协议技能分区）。

> 区分易混淆入口：技能商店内有一项常规技能名为「抽奖」（商品 ID `13`，指令 `/skill lottery`），它是一局一次的独立小技能；完整的五档概率与协议抽卡大厅位于 `/lottery`（`scripts/wayzer/user/ext/skillsLottery.kts`），详见 [lottery-system.md](lottery-system.md)。

---

## 设计原则、边界与系统例外

1. **严格正式账号与全价底线（不可套用其他系统例外）**：
   - 商店消费硬性要求已登录正式账号（`PlayerData[player].authed && id.startsWith("account:")`），未登录游客仅可浏览，无法消费 MDC（见 `shopCore.kts` `checkShopRequirements` / `completeShopPurchase`、`skillShop.kts` `buySkill`）。
   - 购买必须**付足全价**，余额不足直接拒绝，严禁负债，也**不可套用**每日签到的“负收益扣至 0”规则（经济总口径见 [trust-system.md](trust-system.md)）。
   - 邮件与抽奖允许双因子核验的未注册管理员临时主体 `staff:<uuid>` 是局部例外（见 [mail-system.md](mail-system.md) 与 [lottery-system.md](lottery-system.md)），**不得外推至商店**。
2. **两类商店使用不同的等级维度**：
   - **称号商店**校验**信任等级**（调用 `shopCore.checkShopRequirements` → `trustLevel.hasTrustLevel`）与被认可数。
   - **技能商店**校验**资历等级**（`seniorityLevel.hasSeniorityLevel`）与被认可数，通过 `shopCore.completeShopPurchase` 统一结算扣款、技能发放与统计；另请注意，管理员技能「全场技能买单」（`SkillCostManager`）**只免除技能释放消耗**，不影响技能商店直购价格。
3. **固定称号 vs 自定义称号规则（`titleShop.kts`）**：
   - 商品按商品 ID 数字序优先排序展示；固定称号按 `fixedTitleCode(item.id)` 判定是否已拥有，已拥有直接拦截不重复扣费。
   - 自定义称号商品以 `custom:<长度>`（`1..20`）配置；校验规则见 `validateCustomTitle`（非空、不含 `|`、原始长度不超过 `TitleShopConfig.MAX_CUSTOM_TITLE_RAW_LENGTH`、去色后可见字符数不超过配置上限），玩家输入并通过二次确认后才扣 MDC 并发放。

---

## 称号商店预设与已有库表行为

- `titleShop.kts` 在 `onEnable` 时异步调用 `seedPresetItemsIfEmpty()`，**仅当 `MdtStorage.titleShopIsEmpty()` 为 `true`（即 `MdtTitleShopItems` 表为空）时**才会把代码中的 `presetItems` 写入数据库。
- **运维与开发注意**：一旦数据库已有 `MdtTitleShopItems` 记录，**修改代码里的 `presetItems` 不会自动更新线上或已有本地库的称号商品**。
- 维护已有环境的称号商品必须使用管理指令：`/titleshopadmin set` 新增/更新单条、`/titleshopadmin del` 删除单条；仅当确认要按代码 `presetItems` 覆盖预设 ID 时，才手动执行 `/titleshopadmin seed`（执行 `upsert`，不会删除非预设 ID 的自定义商品）。
- `titleShop.kts` 带有 `60` 秒内存缓存（`TITLE_SHOP_CACHE_TTL_MILLIS`），`/titleshopadmin` 写操作会自动调用 `clearTitleShopCache()`。

## 管理指令

权限：`wayzer.admin.titleShop`（默认注册给 `@admin`）；别名：`/tshopadmin`、`/称号商店管理`。

- `/titleshopadmin list`：实时查库列出全部称号商品（含禁用项）。
- `/titleshopadmin set <商品id> <称号内容|custom:长度> <售价> <等级要求> [认可要求]`：新增或更新商品（等级支持 `0/1/2/3/3+/3++/4`）。
- `/titleshopadmin del <商品id>`：删除指定商品。
- `/titleshopadmin seed`：按代码 `presetItems` 写入/覆盖预设商品 ID。

---

## 技能商店、协议分区与抽奖互通契约

技能商店全部商品与售价定义在 `scripts/wayzer/user/skillShop.kts` 的 `skillDefinitions`（当前包含常规商店技能与协议技能两大分区，按商品 ID 数字序展示）。

### 1. 直购与抽奖共享永久解锁（商品 ID 与技能 code 归属）

| 持久化表（`MdtStorage.kt`） | 归属键 | 写入方 | 语义说明 |
|---|---|---|---|
| `MdtShopPurchaseStats`（`ShopPurchaseStats`） | `(uid, shopCode, itemId)` | `shopCore.completeShopPurchase` → `recordShopPurchase` | **按商品 ID 统计购买次数**（技能商店 `shopCode="skill"`，称号商店 `shopCode="title"`）；抽奖抽中协议**不写**此表 |
| `MdtPlayerSkills`（`PlayerSkills`） | `(uid, skillCode)` | 商店直购 `buySkill`（`sourceTag="skillShop:<id>"`）与抽奖 `grantProtocolSkillFromLottery`（`sourceTag="lottery:<code>"`） | **按技能 `code` 记录永久解锁**；`MdtStorage.grantPlayerSkill` 强制校验 `isPersistentAccountUid(uid)`，仅持久化 `account:<id>` |

- **重复获得处理**：
  - **商店侧**：`buySkill` 扣费前通过 `loadOwnedSkillCodesCached(playerUid)`（配合 `skillPurchasesInProgress` 并发防重）校验是否已解锁 `def.code`；不论技能来自直购还是 `/lottery`，已拥有即拒绝购买且不扣费。
  - **抽奖侧**：`skillsLottery.kts` 调用 `skillShop.unownedProtocolSkills(uid, tier)`（强制刷新缓存）优先从未拥有协议抽取；该档协议全部拥有或并发命中已拥有协议时，自动折算为永久免费抽奖次数（详见 [lottery-system.md](lottery-system.md)）。
  - **缓存失效**：直购与抽奖发放成功后均调用 `invalidateOwnedSkillCache(playerUid)`，确保技能商店与 `/skill` 立即反映最新解锁状态。
- **商品 ID 演进纪律**：因 `MdtShopPurchaseStats` 绑定 `itemId` 且 `MdtPlayerSkills.sourceTag` 记录 `skillShop:<id>`，新增商品只应顺序追加新 ID，禁止覆盖或重排既有商品 ID。

### 2. `protocolTier` 与 `proto_` 前缀的跨脚本分工

- **商店与抽奖侧（`skillShop.kts`）按 `SkillShopDefinition.protocolTier` 分类**：
  - `ProtocolTier.NONE` 归入技能商店「常规商店技能」子页签；`LEGENDARY` / `TRANSCENDENT` 归入「协议技能」子页签（按 `protocolTier.ordinal` 降序再按 ID 排序），并由 `allProtocolSkills` / `unownedProtocolSkills` / `grantProtocolSkillFromLottery` 暴露给 `/lottery`。
  - `ShopSkillPrecheck` 中，`protocolTier != ProtocolTier.NONE` 的技能会额外受地图 `@pure` 标签禁用（除非 `ignoreNoSkills = true`，例如烟花协议 `proto_fireworks`）。
- **技能菜单侧（`skills.kts`）按 `code.startsWith("proto_")` 分类**：
  - `openSkillCenterMenu` 将 `SkillMenuCategory.Shop` 拆分为「商店」与「协议」页签的唯一判据是 `entry.code.startsWith("proto_")`（并按 `displayName.startsWith("[red]")` 优先排超越协议，`renderSkillCard` 也据此保留协议技能名颜色标记）。
- **新增协议技能硬约束**：必须**同时满足** `protocolTier != ProtocolTier.NONE`（且显示名颜色 `[gold]`/`[red]` 与档位一致）**以及** `code` 以 `proto_` 开头，否则会出现“商店/抽奖视为协议，而 `/skill` 菜单归入常规商店”的分类错位。

---

## 持久化表

均定义于 `scripts/wayzer/lib/MdtStorage.kt`（详细字段见 [database-system.md](database-system.md)）：

- `MdtTitleShopItems`（`TitleShopItems`）：称号商店商品配置（主键 `item_id`）。
- `MdtShopPurchaseStats`（`ShopPurchaseStats`）：玩家各商店按商品 ID 的购买次数统计（唯一键 `subject_uid + shop_code + item_id`）。
- `MdtPlayerSkills`（`PlayerSkills`）：正式账号永久解锁的商店技能与协议技能（唯一键 `subject_uid + skill_code`，商店直购与 `/lottery` 共用）。

---

## 维护接入与验证要点

1. **新增普通商品**：
   - **称号商品**：线上/已有库直接用 `/titleshopadmin set` 维护；若同时作为新服默认项，再同步补充 `titleShop.kts` `presetItems`。
   - **常规商店技能**：在 `skillShop.kts` 的 `skillDefinitions` 末尾追加新 ID（保持 `protocolTier = ProtocolTier.NONE`，`code` 不以 `proto_` 开头且不与既有技能重名），并实现对应 `command(<code>, ..., commands = SkillCommands)`（使用 `ShopSkillPrecheck`、`SkillCooldown`、`prepareUseError`）。
   - **新商店页签**：新建独立脚本依赖 `shopList.kts` 与 `shopCore.kts`，通过 `registerShopTab` 嵌入 `/shop`（不要把业务塞进 `shopList.kts`），遵循正式账号 + 全价扣款原则，动态商品优先建独立业务表。
2. **新增协议技能**：按上文同步配置 `protocolTier`（`LEGENDARY` 或 `TRANSCENDENT`）、`proto_` 前缀 `code`、对应显示色与 `SkillCommands` 实现，并在 `skillShop.kts` 的运行时清理钩子（`WorldLoadEvent` / `ResetEvent` / `onDisable`）做好状态与 Marker 回收。
3. **验证要点**：
   - 修改任意 `.kts` 后须执行 `pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold`（确认 `出错0`、`scriptdiag` 失败 0、`listFailed` 空）。
   - 若改动了 `/shop`、`/titleshop` 或 `/skillshop` 的 MenuV4 布局/文案，另须执行 `tools/mdt-dev.ps1 menu-preview` 读图并核查 `lint.json`；协议技能变动须同时核对 `/skillshop protocol`、`/skill protocol` 与 `/lottery` 图鉴三处一致。
