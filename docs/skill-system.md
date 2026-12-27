# 技能系统说明

> 本文面向开发与运维，记录技能中心入口、权限与地图规则、各子模块源码定义锚点、与商店/抽奖的跨系统契约及扩展规范。全量技能数值与效果以对应 `.kts` 源码为准，不在文档中维护易过期的静态技能清单。
> 关联文档：商店直购与协议定义见 [shop-system.md](shop-system.md)，抽奖大厅见 [lottery-system.md](lottery-system.md)，杂交玩法与单位/炮塔池见 [hybrid-system-design.md](hybrid-system-design.md) · [hybrid-unit-catalog.md](hybrid-unit-catalog.md) · [advanced-hybrid-turrets.md](advanced-hybrid-turrets.md)，资历与信任边界见 [trust-system.md](trust-system.md)。

---

## 源码入口与定义锚点

| 脚本路径 | 职责与关键定义锚点 |
|---|---|
| `scripts/wayzer/user/ext/skills.lib.kt` | 技能框架核心：`SkillCommands`、`skillBody`、`SkillCooldown`、`SkillPrecheck`、`SkillPrecheckIgnoreNoSkills`、`SkillPrecheckLevel3`、`SkillNoPvp`、`SkillMenuCategory`、`SkillMenuRegistry`、`SkillMainMenuRegistry`、`SkillCostManager` |
| `scripts/wayzer/user/ext/skills.kts` | `/skill` 主指令、MenuV4 技能中心（`openSkillCenterMenu`、`inspectSkillCard`、`renderSkillCard`）、资历/管理员判定（`levelOrder`、`skillAdmin`、`godMenuAllowed`）、共享工具（`spendSkillCost`、`spawnOverlapError`、`clearNearbyFires`、`emitTsunamiWaterScatter`）及内置分类菜单项注册 |
| `scripts/wayzer/user/ext/skillsCommon.kts` | 通用技能（`SkillMenuCategory.Common`）子命令实现 |
| `scripts/wayzer/user/ext/skillsLevel2.kts` | 2 级技能（`SkillMenuCategory.Level2`）子命令实现 |
| `scripts/wayzer/user/ext/skillsLevel3.kts` | 3 级技能与秃鹫支援子命令实现 |
| `scripts/wayzer/user/ext/skillsHybrid.kts` | 杂交技能 `/skill hybrid` 及 `SkillMainMenuRegistry` 顶层入口 `hybrid` |
| `scripts/wayzer/user/ext/skillsGodAdmin.kts` | 管理员技能（`SkillMenuCategory.Admin`）及 `SkillMainMenuRegistry` 顶层入口 `godmenu`（神权菜单） |
| `scripts/wayzer/user/skillShop.kts` | 商店技能与协议技能定义/实现（`skillDefinitions`、`ProtocolTier`、`ShopSkillPrecheck`），向 `SkillMenuRegistry` 注册为 `SkillMenuCategory.Shop` |
| `scripts/wayzer/user/ext/skillsLottery.kts` | 独立抽奖大厅 `/lottery`，通过 `SkillMainMenuRegistry` 注册 `/skill` 顶层入口 `lottery_hall` |
| `scripts/wayzer/map/funRuleModes.kts`、`scripts/wayzer/map/loadMapScriptCmd.kts`、`scripts/wayzer/cmds/voteFunRules.kts` | 临时玩法规则工具（无限火力、纯净模式、地图脚本安全启停）、管理员 `/loadmapscript` `/unloadmapscript` `/mapscripts` 及对应投票指令 |
| `scripts/wayzer/lib/MdtStorage.kt` | `MdtPlayerSkills`（永久解锁技能）、`MdtShopPurchaseStats`、`MdtSeniorityProfiles` 持久化 |

---

## 玩家指令与入口区分

- `/skill`、`/skills`、`/技能`：打开 MenuV4 技能中心（支持分类切换、关键字搜索、就绪/冷却/禁令状态胶囊与点击释放）。
- `/skill <技能code>`：直接释放指定技能。
- 分类直达子命令（见 `skills.kts` 底部 `command(...)`）：
  - `/skill common`（通用）、`/skill level2`（2 级）、`/skill level3`（3 级）、`/skill admin`（管理员）；
  - `/skill shop [protocol|proto|协议]`（特殊/商店技能，传入 `protocol`/`proto`/`协议` 切到协议页签）、`/skill protocol`（直达协议页签）；
  - `/skill hybrid`（杂交菜单）、`/skill godmenu`（神权菜单）；
  - `/skillshop [protocol]`（直达统一商店中心的技能商店页签，见 [shop-system.md](shop-system.md)）。

### 秃鹫支援

在技能中心选择独立的「秃鹫」栏（`/skill 秃鹫`、`/skill buzzard`），并预留「飞鹰」（`/skill 飞鹰`、`/skill eagle`）与「轨道」（`/skill 轨道`、`/skill orbital`）独立栏。全员可查看，秃鹫技能使用需要资历 3 级。

每名玩家每张地图只能选择一种秃鹫。首次成功呼叫后锁定类型，换图或对局重置后可重新选择。取消、超时、扣费失败不占次数，也不会锁定选择。重连同一账号或刷新冷却不会重置选择和次数，用完后不能切换。

| 秃鹫技能 | 指令 | 每次消耗 | 冷却 | 每局上限 |
|---|---|---|---|---|
| 秃鹫凝固汽油弹 | `/skill buzzardnapalm` | 150 MDC | 60 秒 | 3 次 |
| 秃鹫空投地狱火 | `/skill buzzardhellbomb` | 150 MDC | 180 秒 | 3 次 |

两者均在 20 秒内左键点击自身 20 格内的地点确认。点击圈外、输入 `/n` 或超时取消，不扣费、不进冷却。地狱火在 10 秒后落地，经过 0.8 秒引信后引爆，友军单位也会受伤。

### 秃鹫凝固汽油弹

可从「秃鹫」栏选择，也可输入 `/skill 秃鹫凝固汽油弹` 或 `/skill napalm`。落点为首弹位置。

秃鹫从玩家身后入场，沿确认时玩家到落点的方向飞行。点击脚下的格子时沿单位朝向飞行。11 秒后投下 25 枚弹，沿预警线向前覆盖约 150 格，存在横向散布。友军单位也会受伤，己方和中立建筑受保护。

每格按 1 米计算。单弹直击 1500，爆炸在 1.6 格内为 250，按快速衰减曲线降至 8 格处的 0，冲击波半径 10 格。地面单位遭爆炸点燃时额外受到 1 秒重燃（200/秒）。每枚弹以实际爆点为圆心形成半径 18 格的火场，前 10 秒保持全幅，最后 2.8 秒收缩。相邻火场交叠覆盖航线，未落弹处不会额外生成条带。允许起火的地图还会在火场内生成原版火焰。地面和攀爬单位接触火场会刷新 3 秒普通灼烧（100/秒）。同类效果不叠加。离地后不再点燃，已有灼烧持续到期。空中仍可受到直击与爆炸伤害。

数值参考[秃鹫研究数据](https://helldiversotl.com/research/buzzard#napalm-barrage)与[爆炸伤害衰减](https://helldivers.wiki.gg/wiki/Damage_Falloff)。火场收缩、投弹节奏、散布顺序和击退采用服务器近似实现。

### BOM-30 石焚器

1. 在 `/skill level3` 中选择石焚器，或输入 `/skill 石焚器`（英文名 `stoneburner`）。装置在呼叫点投送，9.75 秒后落地。每人同时保有一台，呼叫成功时扣 500 MDC 并开始 180 秒冷却，沿用 3 级地图限制和全场买单规则。
2. 再点技能卡上的「石焚器 · 引信遥控」或重复输入 `/skill 石焚器` 即可操作，不再扣费。靠近装置 3 格内可`搬起`或`布防`。搬运时减速、缴械，`放下`后恢复。布防需要在旁停留 1.5 秒。已布防的装置仍可搬运，放下后才能引爆。
3. 通知队友撤离，再点「自由开火 · 引爆」或输入 `/skill 石焚器 引爆`。**没有自动倒计时，按下立即起爆**。40 格内所有单位（包括自己和队友）承受 10,000 点穿甲伤害，此后每 0.5 秒在原地结算 4,000 点辐射伤害，共 23 次。离开爆区后不再受辐射，后进入的单位也会受伤。护盾和地图生命倍率按游戏规则生效。首爆同时在 40~75 格触发一次按单位体型衰减的冲击波（小型单位会被推远，超重型单位几乎不动），并对 105 格内单位施加 1.5 秒短暂缴械。
4. 敌方建筑只承受首爆。技能不直接伤害己方或中立建筑，也不改写地形。搬运者阵亡或切换单位时装置掉落。输入 `/skill 石焚器 撤除` 可放弃尚未引爆的装置，费用和冷却不返还。离线、切队或切换账号会撤除未引爆的装置。换图、对局重置、进入纯净模式或卸载脚本会清除装置、辐射与标记。

### 易混淆入口对照：`/skill lottery` vs `/lottery`

| 入口 | 源码位置 | 定位与触发条件 | 与协议技能的关系 |
|---|---|---|---|
| `/skill lottery`（别名 `/skill 抽奖`） | `scripts/wayzer/user/skillShop.kts`（`skillDefinitions` ID `13`、`command("lottery", ..., commands = SkillCommands)`） | 常规商店技能：需先在 `/skillshop` 购买解锁；释放时消耗 MDC、一局一次、走 `lotteryReward()` 抽取 MDC 奖励，支持全图/PVP/死亡使用 | **无关**，不产出协议技能、不计入抽奖保底 |
| `/lottery`（别名 `/抽奖`）及 `/skill` 顶层按钮 `lottery_hall` | `scripts/wayzer/user/ext/skillsLottery.kts`（`command("lottery", ...)`、`SkillMainMenuRegistry.register("lottery_hall", ...)`） | 独立五档抽奖大厅：资历 ≥ 2 级正式账号或双因子 `staff:<uuid>` 准入；支持单抽/十连/每日免费抽、80/300 保底、3 选 1、全服红包池与模块化单位 | **互通**：传说/超越档直接调用 `skillShop.grantProtocolSkillFromLottery` 永久解锁协议技能 |

---

## 技能分类、权限与地图规则矩阵

技能门槛统一以**资历等级**为准（具体晋升门槛见 [trust-system.md](trust-system.md) 与 `scripts/wayzer/user/seniorityLevel.kts`），与**信任等级**严格分工：

| 分类 / 顶层入口 | 准入条件 | 地图与模式拦截基线 | 关键特例与源码锚点 |
|---|---|---|---|
| `Common`（通用） | 全员可见可用 | `SkillPrecheck` + `SkillNoPvp`（受 `@noSkills` 与 PVP 限制，无 MDC 消耗） | `skillsCommon.kts` |
| `Level2`（2 级） | 资历 ≥ 2 级 | 默认 `SkillPrecheck` + `SkillNoPvp` | 娱乐技能 `fortune` 全图/PVP/死亡可用（`skillsLevel2.kts`） |
| `Level3`（3 级） | 资历 ≥ 3 级 | `SkillPrecheckLevel3` + `SkillNoPvp`（默认绕过普通 `@noSkills`，但受投票纯净模式 `@pureNoLevel3Skills` 与 PVP 限制） | `gaokao`、`omg`、`a` 全图/PVP/死亡/纯净模式可用（`skillsLevel3.kts`） |
| `Buzzard`（秃鹫） | 全员可查看，资历 ≥ 3 级可使用 | `SkillPrecheckLevel3` + `SkillNoPvp`，同 3 级技能 | 每局每人限选一种，见[秃鹫支援](#秃鹫支援) |
| `Shop` — 常规商店 / 协议分区 | 分类页签全员可见；单技能需在 `MdtPlayerSkills` 已解锁且满足对应资历/认可条件（`skillShop.kts` `storeSkillVisible`） | `ShopSkillPrecheck`：常规商店受 `@noSkills` + PVP 限制；`protocolTier != NONE` 的协议技能**额外受 `@pure` 禁用** | 明确声明 `ignoreNoSkills = true, pvpDisabled = false` 的项目豁免（如 `banme`、`imcute`、`lottery`、`facephd`、`rain` 及协议 `proto_fireworks`，以 `skillDefinitions` 为准） |
| `Admin`（管理员技能） | `skills.kts` `skillAdmin(player)`：**仅资历 4 级（含信任 `4-`/`4` 级 / 已登录原生 admin）** | 跳过 `@noSkills`、`@pureNoLevel3Skills` 与 PVP，不消耗 MDC/冷却 | **硬性边界**：信任 `3++` 属于有限插件协管（`isPluginAdmin`），**即使资历被手动设为 4 也不开放管理员技能** |
| 顶层入口：`hybrid` / `lottery_hall` / `godmenu` | 经 `SkillMainMenuRegistry` 注册并显示在 `/skill` 顶栏：`hybrid` 需资历 ≥ 3 级；`lottery_hall` 需资历 ≥ 2 级或双因子 `staff:<uuid>`；`godmenu` 仅 `godMenuAllowed`（`trustLevel.isSeniorAdminOrHigher`，即信任 `4-`/`4` 级或已登录原生 admin） | 各自在对应脚本内校验 | `skillsHybrid.kts`、`skillsLottery.kts`、`skillsGodAdmin.kts` |

> **费用免除边界**：管理员技能 `freeSkillCost`（`SkillCostManager`）仅免除本局技能**释放**消耗（`ResetEvent` 自动关闭），不影响商店购买扣费；`doublemdcreward` 通过 `@doubleMdcReward` 标签与服务器结算倍率叠乘，同样在 `ResetEvent` 自动清除（见 `skills.kts` `ResetEvent` 监听）。

---

## 跨系统契约：`protocolTier` 与 `proto_` 前缀

商店技能与协议技能在 `SkillMenuRegistry` 中共用 `SkillMenuCategory.Shop`，但两处脚本采用不同的分类字段：

- **`scripts/wayzer/user/skillShop.kts`**：以 `SkillShopDefinition.protocolTier`（`NONE` / `LEGENDARY` / `TRANSCENDENT`）控制技能商店的双子页签、`/lottery` 协议奖池暴露（`allProtocolSkills` / `unownedProtocolSkills` / `grantProtocolSkillFromLottery`）以及 `ShopSkillPrecheck` 中的 `@pure` 拦截。
- **`scripts/wayzer/user/ext/skills.kts`**：`openSkillCenterMenu` 以 **`entry.code.startsWith("proto_")`** 将 `SkillMenuCategory.Shop` 拆分为「商店（`SKILL_TAB_SHOP`）」和「协议（`SKILL_TAB_PROTOCOL`）」两个页签，并按 `displayName.startsWith("[red]")` 优先排超越协议；`renderSkillCard` 也以 `code.startsWith("proto_")` 决定是否保留协议技能名自带颜色标记。
- **持久化契约**：商店直购与 `/lottery` 共享 `MdtPlayerSkills`（唯一键 `(uid, skillCode)`），仅持久化 `account:<id>`。因此**新增协议技能必须同时配置非 `NONE` 的 `protocolTier`（匹配 `[gold]`/`[red]` 颜色）且 `code` 以 `proto_` 开头**。

---

## 关键实现不变量与运维边界

1. **灭火技能纯 tile 实现（禁止全实体遍历）**：`extinguish` 与 `firetruck` 统一调用 `skills.kts` `clearNearbyFires()`，仅在玩家周围 10 格半径逐格执行 `Fires.has` → `Fires.extinguish` / `Fires.remove` + `Fx.fireRemove` 并散射原版海啸水弹（`emitTsunamiWaterScatter`），**严禁遍历 `Groups.all` 查找 `Fire`**；火焰蔓延开关归属性能保护（见 [performance-guard.md](performance-guard.md#火焰处理移除全部实体遍历)），职责不重叠。
2. **出生点保护口径（`spawnOverlapError`）**：核心区（`coreZone` / `corezone4`）、预制防线（`basicdefense` / `standarddefense`）与「臭氧罐罐！」（`ozonetank`）统一复用 `skills.kts` 的 `spawnOverlapError()`，只要放置矩形压到任意 `Blocks.spawn` 覆盖层即拒绝释放，防止抹除或占位刷怪点。跨脚本调用时须显式写 `skillsCore.spawnOverlapError(...)`（避免同名辅助函数自递归）。
3. **地图脚本与临时玩法生命周期复用**：`floodon/floodoff`、`lordon/lordoff` 及 `/loadmapscript`、`/unloadmapscript`、`/mapscripts` 共享 `scripts/wayzer/map/funRuleModes.kts` 的安全启停与事务检查逻辑（只允许 `mapScript/` 内相对路径，避免卸载时误停常驻公共脚本）；其中 `mapScript/14668.kts`（Lord）为整图专用脚本，不保证任意地图适配。
4. **对局重置与状态回收**：`skills.kts` 在 `ResetEvent` 重置所有 `SkillCooldown`、关闭 `SkillCostManager` 并移除 `@doubleMdcReward`；`skillShop.kts` 在 `WorldLoadEvent` / `ResetEvent` / `onDisable` 统一回收协议 World Markers、护盾、传送门、规则倍率还原与面对面读博纯荣誉对决挂单（历史遗留下注记录在启动时经 `refundStoredFaceDoctorBets` 自动退款）；`lottery` 与 `ultirandom` 首次释放须先确认 `/agreement` 18+ 扩展玩法协议。
5. **投票玩法指令**：`scripts/wayzer/cmds/voteFunRules.kts` 提供 `/vote killunits`、`/vote infinitefire`、`/vote infinitefirepromax`、`/vote reactor <on|off|status>`、`/vote pure [status]`、`/vote pureoff`；纯净模式添加 `@noSkills` 与 `@pureNoLevel3Skills`，关闭时精确恢复开启前原标签状态且不跨局延续。

---

## 维护接入与验证要点

新增技能时的检查清单：

1. **注册命令与菜单成对维护**：挂到 `SkillCommands`（`command(<code>, ..., commands = SkillCommands)`），并在对应模块 `onEnable` 同步注册 `SkillMenuEntry`（`onDisable` 对应 `unregister`），否则菜单不可见。
2. **选对预检与计费组件**：
   - 普通/2 级用 `SkillPrecheck`（加 `SkillNoPvp`）；3 级用 `SkillPrecheckLevel3`；管理员技能必须校验 `skillAdmin(player)` 并跳过 `@noSkills` 与 PVP；
   - MDC 使用消耗统一走 `spendSkillCost` / `spendSkillCostAmount`（或 `skillShop.kts` `prepareUseOrAbort`），扣款在 IO 线程结算并在回到主线程后复核对局/存活/队伍/目标状态（失效自动通过 `refundSkillCost` 退还实扣 MDC 且不进冷却），同一玩家的同一技能未结算完不会重复执行，并兼容 `SkillCostManager`「全场技能买单」；
   - 无参打开 MenuV4 选单的技能命令（如 `supplyitem`、`tietie`、`hybrid`、`godmenu`、`facephd`）不得在 `skillBody` 内同步挂起再回调同一技能指令，应切出 `launch(Dispatchers.game)` 弹窗后 `CommandInfo.Return()` 退出结算锁；涉及建筑遍历且需覆盖 `update = false` 方块（电池/墙体等）时必须遍历 `team.data().buildings`，禁止用 `Groups.build`。
   - 商店/协议技能放 `skillShop.kts`（禁止塞入 `shopList.kts`），协议技能同时满足 `protocolTier` 与 `proto_` 前缀约束。
3. **验证要点**：
   - 修改 `.kts` 必须跑 `pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold`（若改了 `scripts/wayzer/user/ext/skills.lib.kt` 或 `scripts/wayzer/lib/*.kt` 核心库，**严禁热重载**，必须加 `-ClearCache` 全量重编冷启验收）。
   - 改动 `/skill` 技能中心卡片/页签布局时须补跑 `tools/mdt-dev.ps1 menu-preview` 核对渲染与 `lint.json`。
