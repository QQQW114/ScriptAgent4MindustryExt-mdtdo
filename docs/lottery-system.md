# 抽奖系统（Lottery）

> 本文面向开发与运维，记录 MDT DO 独立抽奖大厅（`/lottery`）的源码入口、准入与局部例外边界、核心经济/保底/核销契约、与商店协议技能的共享机制及维护验证点。具体万分比权重、14 台招牌单位明细与 45 个模块清单以源码定义为准，不在文档中维护重复抄录表。
> 关联文档：技能总入口与 `/skill lottery` 区分见 [skill-system.md](skill-system.md)，商店与协议商品见 [shop-system.md](shop-system.md)，邮件券发信与临时主体规则见 [mail-system.md](mail-system.md)，资历与 MDC/红包口径见 [trust-system.md](trust-system.md)，表结构见 [database-system.md](database-system.md)。

---

## 1. 源码入口与定义锚点

| 路径 | 职责与关键定义锚点 |
|---|---|
| `scripts/wayzer/user/ext/skillsLottery.kts` | `/lottery`、`/抽奖`、`/lotteryadmin` 指令；`/skill` 顶层入口 `lottery_hall`（`SkillMainMenuRegistry.register`）；配置项（`singleCost`、`tenCost`、`pityLimit`、`transcendentPityLimit`、`globalResonanceLimit`、`globalTranscendentBonus`、`lotteryEnabled`）；奖池与规划（`rollNormalReward`、`rollFreeDrawReward`、`rollChoiceBoxTrigger`、`planDrawBatch`）；原子扣费与回滚（`prepareAndDebitDrawAtomically`、`rollbackCommittedDrawDebit`）；协议发放与折算（`resolveProtocolSkillReward`、`buildChoiceOptionsForRoll`）；全服红包雨（`advanceGlobalResonance`、`launchGlobalRedPacketRain`）；MenuV4 界面（`openLotteryLobby`、图鉴与 3 选 1 弹窗）；本地持久化表 `MdtLotteryPity`、`MdtLotteryExtraState`、`MdtLotteryGlobalState` |
| `scripts/wayzer/user/ext/skillsLotteryUnits.kts` | 模块化单位引擎与 World Markers 视觉系统：单位池 `unitPool`（T3/T4/T5 主力单位）、双槽模块表 `moduleDefs`（`ModuleKind.ABILITY` / `WEAPON`）、招牌预设 `signaturePresetDefs`、并发上限配置（`maxActiveScriptUnits`、`maxPlayerScriptUnits`）、即时增益与生成接口（`previewTierUnit`、`spawnPreviewedUnit`、`rollAndSpawnTierUnit`、`applyInstantOverclockShield`、`applyInstantFieldHeal`、`applyChaosGun`）、法阵贴图流式下发与诊断（`reloadAuraTextures`、`runtimeStatusLine`、`verifyBulletAndUnitBindings`） |
| `scripts/wayzer/user/skillShop.kts` | 协议技能权威定义与解锁接口（`skillDefinitions`、`ProtocolTier`、`allProtocolSkills`、`unownedProtocolSkills`、`isProtocolSkillOwned`、`grantProtocolSkillFromLottery`） |
| `scripts/wayzer/user/trustPoint.kts` + `scripts/wayzer/lib/MdtStorage.kt` | 邮件券 FEFO 核销/回补（`consumeMailTicketLotsFefoInTx`、`restoreMailTicketLotsInTx`）、抽奖 MDC 扣减与当前 MDC 返还（`debitMailMdcInTx`、`addCurrentMailMdcPoints`）、全服共享保底系统红包（`createLotterySystemRedPacket`）、共享协议持久化表 `MdtPlayerSkills` |
| `scripts/wayzer/user/ext/lottery-banner.png`、`scripts/wayzer/user/ext/lottery-aura-{royal,nuke,storm,naval,bio,summon}.png` | 抽奖大厅横幅与 6 套单位/法阵透明光环贴图（按连接世代流式下发缓存，支持 `/lotteryadmin reload` 热重载） |
| `config/lottery/jokes.txt`（运行期可选配置，不入库） | 外部轻幽默文案池（每行一条，`#` 开头为注释；缺失或为空时回退至 `BUILTIN_JOKES`） |

---

## 2. 入口、指令与准入例外

### 玩家与管理入口

| 入口 / 指令 | 权限 / 准入 | 说明 |
|---|---|---|
| `/lottery`、`/抽奖` | 正式登录账号且资历 ≥ 2 级，或经双因子核验的 `staff:<uuid>`（`3++` / `4` 级） | 打开抽奖大厅 MenuV4 界面（支持消费邮件单抽券、永久免费券与 MDC，及每日免费抽） |
| `/skill` 顶栏 `lottery_hall` | 同 `/lottery` 准入 | 通过 `SkillMainMenuRegistry` 注册为 `/skill` 主菜单顶层入口 |
| `/lotteryadmin status` | `wayzer.admin.lottery`（默认 `@admin`） | 查看启停状态、地图限制、经济与双保底参数、全服共振进度、协议数量、贴图缓存与单位引擎并发计数 |
| `/lotteryadmin toggle` | `wayzer.admin.lottery` | 运行时切换全局开关（关闭后所有入口即时拦截） |
| `/lotteryadmin reload` | `wayzer.admin.lottery` | 重载外部笑话文案、横幅贴图与 6 套法阵贴图并刷新连接贴图世代 |

> **与 `/skill lottery` 的区别**：`/skill lottery`（别名 `/skill 抽奖`）是 `scripts/wayzer/user/skillShop.kts` 中 ID `13` 的常规商店技能（一局一次抽取 MDC），**不是**本抽奖大厅；只有 `/lottery` 会进入五档奖池并发放商店中的传说/超越协议技能。

### 准入、局部例外与地图限制

- **正式账号准入**：默认面向已登录正式账号（`account:<id>`）且资历 ≥ 2 级（信任 4 级或已登录原生 admin 自动视为资历 4 级）的玩家。
- **`staff:<uuid>` 局部例外（不可外推）**：`resolveLotteryIdentity` 复用 `trustLevel.resolveMailActorIdentity(player)`，允许经双因子核验的未注册 `3++`/`4` 级管理员（`staff:<uuid>`）绕过资历检查使用邮件券与 MDC 参与抽奖（未注册普通游客仍一律拒绝）。由于 `MdtStorage.isPersistentAccountUid` 仅持久化 `account:<id>`，**`staff:<uuid>` 抽中协议技能时不会写入 `MdtPlayerSkills`，而是由 `resolveProtocolSkillReward` 自动折算为对应档位的永久免费抽奖次数**。此例外仅限邮件与抽奖流程，**禁止外推至商店**（详见 [mail-system.md](mail-system.md) 与 [shop-system.md](shop-system.md)）。
- **地图与对局门控（`mapRuleDisableReason`）**：
  - 禁用：非对局状态、**PvP 模式**，以及地图规则带有 `@noSkills`、`@pure`、`@pureNoLevel3Skills` 任一标签时禁用；
  - 允许：非 PvP 常规局、沙盒（Sandbox）与编辑器（Editor）模式均正常启用；
  - 跨局隔离：换图或重置（`ResetEvent`）推进 `lotteryRoundEpoch` 并调用 `closeAllActiveLotteryMenus`，防止跨局沿用旧弹窗或把上局单位/增益投放到新图。

---

## 3. 经济、扣费核销、保底与协议互通契约

### 单事务扣费优先级与异常回滚

每次单抽/十连在 `prepareAndDebitDrawAtomically` 内通过 `MdtStorage.inTransaction` + `lockMailSubjectInTx` 串行加锁校验，任一环节余额不足则整笔拒绝、零落盘：

1. **邮件单抽免费券（FEFO 优先）**：先消耗 `MdtMailTicketLot` 中未过期批次，按最早过期时间优先（有截止时间优先于永不过期，同截止时间按批次 ID 升序，见 `consumeMailTicketLotsFefoInTx`）；
2. **永久免费抽奖次数**：不足部分消耗 `MdtLotteryExtraState.freeTickets`；
3. **剩余抽数扣减 MDC**：不足部分按 `requiredPaidCost` 计算应扣 MDC（默认单抽 `50`、十连 `450` 即九折，单抽/十连均支持券+MDC 混合抵扣，详见 `singleCost` / `tenCost` 配置项）。
4. **异常原子回滚**：若扣费提交后、奖励落地前发生异常，在 `NonCancellable + Dispatchers.IO` 事务内执行 `rollbackCommittedDrawDebit`，原路回补邮件券批次（记 `LOTTERY_TICKET_ROLLBACK` 审计）、MDC 与保底状态，并同步刷新在线缓存。

### 经济与保底核心口径（数值定义见 `skillsLottery.kts`）

- **MDC 产出与入账口径**：五档奖池（普通 / 稀有 / 史诗 / 传说 / 超越）中**仅稀有档产出 MDC**；抽奖直接返还及降级折算的 MDC 统一走 `trustPoint.addCurrentMailMdcPoints`，**只增加当前 MDC，不增加累计 MDC**（避免刷抽奖绕过资历门槛）。
- **每日免费抽**：按服务器本地日期（`todayDateKey()`）每日 1 次，使用独立削弱概率池（`rollFreeDrawReward`，高阶概率降至正常池 1/3）；**计入个人 80/300 保底，不计入全服共享共振池**。
- **个人双重保底与十连保底（`planDrawBatch`）**：
  - **80 抽传说保底**（`MdtLotteryPity`）：连续达 `pityLimit`（默认 80）必出传说（命中传说或超越均重置）；
  - **300 抽超越大保底**（`MdtLotteryExtraState.pity300`）：累计达 `transcendentPityLimit`（默认 300）必出超越协议 3 选 1（提前自然命中超越同样重置，且同步重置 80 抽计数）；
  - **十连小保底**：十连中若全低于史诗，最后一抽升级为史诗（`EPIC_UNIT_T4`）。
- **3 选 1 弹窗（`buildChoiceOptionsForRoll`）**：按品质概率触发（超越 100% 触发），生成 3 项互异候选，限时 `CHOICE_TIMEOUT_SECONDS`（20 秒），超时或主动关闭自动随机择一落地；十连触发多个时在演出结束后顺序弹出。
- **与商店共享协议技能解锁（`MdtPlayerSkills`）**：
  - 抽奖通过 `skillShop.allProtocolSkills` / `unownedProtocolSkills`（按 `ProtocolTier` 过滤）定位传说与超越协议池，命中后调用 `skillShop.grantProtocolSkillFromLottery(uid, code)` 写入 `MdtPlayerSkills`（`sourceTag="lottery:<code>"`）并失效技能商店缓存；
  - **重复与集齐折算**：优先抽取未拥有项；若该档协议已全部拥有（含曾通过 `/skillshop` 直购解锁）、并发命中已拥有项，或主体为 `staff:<uuid>`，均自动折算为永久免费抽奖次数（传说 `+LEGENDARY_REWARD_TICKETS`，超越 `+TRANSCENDENT_REWARD_TICKETS`）；
  - 解锁后的协议在 `/skill` 中心按 `code.startsWith("proto_")` 归入「协议」页签（见 [shop-system.md](shop-system.md) 与 [skill-system.md](skill-system.md)）。
- **全服共享共振池与系统红包雨（`MdtLotteryGlobalState`）**：
  - **充能口径**：仅全服玩家**实际扣减 MDC 的付费抽**计入（`paidDrawsCount = actualCount - ticketsUsed`；每日免费抽与各类免费券均不计入）；付费轮命中超越额外充能 `globalTranscendentBonus`（默认 `+50`），溢出结转至下一轮；进度达 80% 与 95% 全服播报。
  - **满额触发**：达 `globalResonanceLimit`（默认 300）公示触发者与本轮贡献王，随后分 3 波（间隔 20 秒）调用 `trustPoint.createLotterySystemRedPacket` 发放 `system:lottery` 系统红包（每波 `300~500 MDC`，份数按在线正式账号数钳位在 `5..30` 之间）；复用 `/grab <ID>` 与 `/redpackets`，采用有界均值随机、所有已登录账号（含触发者）可领、领取金额**同时计入当前与累计 MDC**（详见 [trust-system.md](trust-system.md)）。

---

## 4. 模块化单位引擎与视觉演出约束

具体 32 种单位、23 能力 + 22 武器双槽模块、14 台招牌预设与战斗参数统一维护在 `scripts/wayzer/user/ext/skillsLotteryUnits.kts`（`unitPool`、`moduleDefs`、`signaturePresetDefs`），以下为必须维持的设计不变量：

- **双轨生成与合法性过滤**：生成前先按当前地图环境、禁用表与阵营单位上限过滤；招牌预设（固定协同组合）与随机双槽装配（按 `RolePool`、`ChassisPool`、`BioRegenAffinity` 与互斥族抽取）共享槽位与稀有度隔离规则；T5 单位为限时存活（到期调用 `Fx.unitDespawn` + `Call.unitDespawn` 退场）。
- **硬性物理与安全防呆**：海军单位必带凌空能力；`RolePool.UNARMED_BODY` 不分配主炮倍率模块；同类导弹模块互斥；核爆模块距己方核心安全距离内强制锁定。
- **并发上限与降级补偿**：受全服上限（`maxActiveScriptUnits`，默认 `48`）与单玩家上限（`maxPlayerScriptUnits`，默认 `12`）约束（子虫独立跟踪不占名额）。无法投放或达上限时的兜底与补偿定义见 `skillsLottery.kts`（`FALLBACK_MDC_T3`、`FALLBACK_MDC_CHAOS`、`FALLBACK_TICKETS_T5`）与 `buildUnitResolvedDraw`：仅稀有 T3 / 混沌枪膛折算当前 MDC，传说 T5 满员折算永久免费抽。
- **World Markers 与贴图生命周期**：单位光环、轨道空降、五档法阵开奖演出及横幅/法阵 PNG 均受连接世代追踪；换图/重置/卸载时全量回收全部 Marker 与定时任务，避免残留句柄。

---

## 5. 维护与验证要点

1. **调整协议技能池**：只在 `scripts/wayzer/user/skillShop.kts` 的 `skillDefinitions` 维护（确保 `protocolTier` 与 `proto_` 前缀匹配），`skillsLottery.kts` 自动通过 `allProtocolSkills` / `unownedProtocolSkills` 读取，无需在抽奖脚本硬编码协议清单。
2. **调整奖池概率、保底或单位/模块池**：直接修改 `skillsLottery.kts`（配置项与 `rollNormalReward`/`rollFreeDrawReward`/`planDrawBatch`）或 `skillsLotteryUnits.kts`（`unitPool`/`moduleDefs`/`signaturePresetDefs`）；`/lottery` 图鉴的 5 个页签动态读取代码注册表，改动后自动同步。
3. **验证要点**：
   - 修改 `.kts` 必须运行 `pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold`（确认 `出错0`、`scriptdiag` 失败 0、`listFailed` 空）；
   - 改动菜单 UI 需运行 `tools/mdt-dev.ps1 menu-preview` 核对大厅、图鉴与结果页渲染；
   - 涉及协议技能互通时，须交叉核对：① `/skillshop protocol` 直购后 `/lottery` 图鉴显示已解锁且抽中不再重复发技能；② 抽中协议后 `/skillshop protocol` 禁用直购且 `/skill protocol` 立即可见；③ `staff:<uuid>` 抽中协议不写 `MdtPlayerSkills` 而折算免费抽。
