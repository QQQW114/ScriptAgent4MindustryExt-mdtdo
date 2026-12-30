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
| `scripts/wayzer/user/ext/skillsLevel3.kts` | 3 级技能及秃鹫、飞鹰、轨道支援子命令，飞鹰和轨道菜单由 `eagleStrikes`、`orbitalStrikes` 注册 |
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

在技能中心可选择独立的「秃鹫」栏（`/skill 秃鹫`、`/skill buzzard`）、「飞鹰」栏（`/skill 飞鹰`、`/skill eagle`）与「轨道」栏（`/skill 轨道`、`/skill orbital`）。全员可查看，实际技能使用需要资历 3 级。

每名玩家每张地图只能选择一种秃鹫。首次成功呼叫后锁定类型，换图或对局重置后可重新选择。取消、超时、扣费失败不占次数，也不会锁定选择。重连同一账号或刷新冷却不会重置选择和次数，用完后不能切换。

| 秃鹫技能 | 指令 | 每次消耗 | 冷却 | 每局上限 |
|---|---|---|---|---|
| 秃鹫凝固汽油弹 | `/skill buzzardnapalm` | 150 MDC | 60 秒 | 3 次 |
| 秃鹫空投地狱火 | `/skill buzzardhellbomb` | 150 MDC | 180 秒 | 3 次 |
| 秃鹫500KG轰炸 | `/skill buzzard500kg` | 300 MDC | 60 秒 | 3 次 |
| 秃鹫200KG轰炸 | `/skill buzzard200kg` | 300 MDC | 60 秒 | 4 次 |
| 秃鹫重火力扫射 | `/skill buzzardstrafe` | 300 MDC | 60 秒 | 5 次 |
| 秃鹫追踪导弹打击 | `/skill buzzardpursuit` | 300 MDC | 60 秒 | 4 次 |
| 秃鹫毒气轰炸 | `/skill buzzardgas` | 300 MDC | 60 秒 | 5 次 |

所有秃鹫都会误伤友军单位，可伤害敌方和中立（废弃阵营）的可破坏建筑。技能直接伤害和落火选点均跳过己方建筑（含核心）及不可破坏建筑。

在 20 秒内左键点击自身 20 格内的地点确认。点击圈外、输入 `/n` 或超时取消，不扣费、不进冷却。地狱火在 10 秒后落地，经过 0.8 秒引信后引爆。秃鹫和飞鹰可同时进入各自的瞄准态，左键点击可分别确认两种已就绪的支援，各按自身费用、冷却与次数规则结算；取消指令可取消当时仍在瞄准的支援。

### 秃鹫毒气轰炸

用 `/skill 秃鹫毒气轰炸` 或 `/skill gas` 指定首弹，点脚下按当前朝向投弹。11 秒后沿 150 格航线投下 12 枚毒气弹，间隔 0.18 秒。每片毒云半径 12 格，持续 15 秒，落地冲击波半径 15 格。

单枚弹体直击造成 1,500 点基础伤害，优先命中落点上的单位，其次是可破坏的敌方或中立建筑。范围爆伤为 0，建筑不受持续毒伤或弱化。

敌我单位进入毒云后每秒受到 25 点基础毒伤，并附加 MDT 弱化（`StatusEffects.sapped`，移速倍率 0.7、生命倍率 0.8，遵循引擎免疫规则）。离开最后一片覆盖自身的毒云或该毒云消散时，毒伤再持续 6 秒，弱化再持续 **30 秒**。重入刷新时间，重叠毒云不叠加毒伤。

投弹量依据[秃鹫载荷社区记录](https://www.reddit.com/r/HelldiversUnfiltered/comments/1yg3n9q/detailed_stats_of_buzzard_stratagems/)，单弹参数参考[飞鹰毒气空袭](https://helldivers.wiki.gg/wiki/Eagle_Gas_Strike)与[中毒状态](https://helldivers.wiki.gg/wiki/Status_Effects)。本服每格按 1 米换算，采用固定毒云和秃鹫航线，以弱化表现毒气干扰。

### 200KG轰炸、重火力扫射与追踪导弹打击

可用 `/skill` 加上表中的完整中文名呼叫。点击位置是航线起点，从自身向点击处延伸，点脚下按当前单位朝向。每格按 1 米换算，越界弹着点跳过。

| 技能 | 呼叫后演出 | 单发直击 / 爆炸 | 满伤 / 衰减终点 / 冲击波（格） |
|---|---|---|---|
| 200KG轰炸 | 11 秒后投下 25 枚高爆弹，首弹锚定信标，沿 150 格航线交错散布 | 2,000 / 1,500 | 5.3 / 16 / 20 |
| 重火力扫射 | 7 秒后双联 40 毫米炮沿 180 格航线扫射约 1 秒，每侧 75 发 | 600 / 300 | 2 / 4 / 5.5 |
| 追踪导弹打击 | 10 秒后沿 150 格航线释放 12 枚母弹，每枚空爆分出 4 枚子弹 | 子弹 200 / 600 | 2.5 / 5 / 7 |

母弹在空中分离，不对地结算母弹直击。每枚母弹独立从周围 35 格内最多 16 个敌方单位中随机分配目标，同一母弹的子弹不重复锁定。无目标的子弹向前散射，失锁时沿原航向飞行。建筑不参与锁定，仍可被命中。

载荷与伤害参数参考[秃鹫战备数据](https://helldiversotl.com/research/buzzard)。重火力扫射的弹数和伤害为本服调整值，每 40 毫秒沿航线分布三对弹着点。服务器采用基础倒计时，使用穿甲伤害和快速爆炸衰减。双炮同步射击、导弹航线与飞行时间、击退换算及特效为本服适配。

### 秃鹫500KG轰炸

在「秃鹫」栏选择或输入 `/skill 秃鹫500KG轰炸`。左键指定首弹，沿确认时自身到落点的方向向前连续投下 6 枚，点脚下按单位朝向投弹。**首弹爆炸半径超过投掷距离，确认后立即撤离航线。** 友军单位会受伤，地图外的炸弹跳过。

每格按 1 米换算。单枚直击一个目标造成 2,000 伤害，触地小爆在 1 格内造成 100 伤害，快速衰减至 3 格，冲击波达 6 格。主爆在 10 格内造成 1,500 伤害，按慢衰减曲线降至 25 格处为零，冲击波达 35 格。每枚独立结算。

弹数依据[社区整理的秃鹫数据](https://www.reddit.com/r/HelldiversUnfiltered/comments/1yg90ph/what_we_know_about_the_current_build/)，单弹参考[500KG 炸弹](https://helldivers.wiki.gg/wiki/Eagle_500kg_Bomb)和[爆炸衰减公式](https://helldivers.wiki.gg/wiki/Damage)。本服按 11 秒首弹到达、间隔 0.4 秒和 30 格、嵌地 0.8 秒引爆实现。单位按穿甲伤害处理，建筑按占地边缘测距，击退按引擎质量换算。

### 秃鹫凝固汽油弹

可从「秃鹫」栏选择，也可输入 `/skill 秃鹫凝固汽油弹` 或 `/skill napalm`。落点为首弹位置。

秃鹫从玩家身后入场，沿确认时玩家到落点的方向飞行。点击脚下的格子时沿单位朝向飞行。11 秒后投下 25 枚弹，沿预警线向前覆盖约 150 格，存在横向散布。友军单位也会受伤。

每格按 1 米计算。单弹直击 1500，爆炸在 1.6 格内为 250，按快速衰减曲线降至 8 格处的 0，冲击波半径 10 格。地面单位遭爆炸点燃时额外受到 1 秒重燃（200/秒）。每枚弹以实际爆点为圆心形成半径 18 格的火场，前 10 秒保持全幅，最后 2.8 秒收缩。相邻火场交叠覆盖航线，未落弹处不会额外生成条带。允许起火的地图还会在火场内生成原版火焰。地面和攀爬单位接触火场会刷新 3 秒普通灼烧（100/秒）。同类效果不叠加。离地后不再点燃，已有灼烧持续到期。空中仍可受到直击与爆炸伤害。

数值参考[秃鹫研究数据](https://helldiversotl.com/research/buzzard#napalm-barrage)与[爆炸伤害衰减](https://helldivers.wiki.gg/wiki/Damage_Falloff)。火场收缩、投弹节奏、散布顺序和击退采用服务器近似实现。

### 飞鹰支援

`/skill eagle` 或 `/skill 飞鹰` 打开列表。下表七种手动支援需资历 3 级，每次成功呼叫 50 MDC，每项独立冷却 60 秒，沿用全场买单和刷新技能规则。机枪扫射按游戏 UUID 每局最多 7 次，成功后提示已用和剩余次数。其余六项不单独限次。每个账号每局在手动飞鹰与轨道两类合计限选 4 种，秃鹫独立计算。首次成功呼叫才占名额，重复使用不重复占用。取消、超时、结算失败不占名额。重连和刷新冷却保留选择，换图或对局重置后可重选。20 秒内左键点自身 20 格内任意有效落点（含自身和边界），点击圈外、发送 `/n` 或超时取消，取消不扣费、不进冷却。瞄准时的待命字幕仅本人可见，进场和完成投放的无线电由同类简中台词按语义搭配。

以点击时自身到信标的方向为前方，原地使用沿单位朝向。1 格对应 1 米。真实星辉（10,000 生命）可被击落，已投放的载荷继续生效。单位有友伤，飞鹰直接伤害保护己方建筑、核心和废弃建筑，原生火焰按地图与引擎规则蔓延。

| `/skill` 子命令 | 到达 | 落点与效果 |
|---|---|---|
| `eaglestrafing` 机枪扫射 | 2.4 秒 | 从信标向前约 50 格，100 发中每第 4 发附带爆炸 |
| `eagleairstrike` 空袭 | 4.1 秒 | 以信标为中心横向依次落下 6 枚 |
| `eaglecluster` 集束炸弹 | 4.1 秒 | 横向 8 枚母弹各自空爆散出 8 枚子弹药 |
| `eaglenapalm` 凝固汽油弹空袭 | 4.1 秒 | 横向 4 枚，与秃鹫共用单弹、燃烧和半径 18 格的收缩火场，同类灼烧不叠加 |
| `eaglerockets` 110mm 火箭巢 | 3.4 秒 | 3 轮双发，每轮在信标 12 格内优先选高 T 敌军，同级先看体型，再看距离。飞行时跟踪，失锁保留最后坐标。无敌军则选敌方可破坏建筑，再回退到信标 |
| `eagle500kg` 500KG 炸弹 | 3.45 秒 | 沿呼叫方向投 1 枚，与秃鹫共用触地及主爆特效，触地小爆，0.8 秒后主爆，10 格满伤、25 格衰减至零、35 格冲击 |
| `eaglegas` 毒气空袭 | 4.1 秒 | 横向 3 枚，毒云持续 15 秒，敌我单位离开后毒伤 6 秒、弱化 30 秒，与秃鹫毒云重叠不叠加毒伤 |

参数参考[飞鹰战备](https://helldivers.wiki.gg/wiki/Eagle)各项的游戏数据与[爆炸衰减](https://helldivers.wiki.gg/wiki/Damage)。按标准伤害换算，单弹直击至多一个目标，爆炸逐点判定。本服以单位体型、建筑占地和现有穿甲伤害接口适配，弹间距、随机散布、击退、12 格火箭选敌范围及 12.8 秒火墙为本服实现参数。原作部位耐久、拆除与遮挡未单独模拟。

#### 飞鹰风暴

在飞鹰栏选择，或输入 `/skill` 加下表子命令或完整中文名。需资历 3 级，每次启动 **500 MDC**，三项各自冷却 **360 秒**。无需选点，不占飞鹰与轨道共用的 4 个名额，也不消耗手动机枪扫射次数。无无线电台词。地面红线标示攻击方向，友军单位也会受伤。

风暴跟随呼叫者移动，首架立即进场，之后每 3 秒出动一架。机枪风暴和毒气风暴各持续 **45 秒**，最多各出动 15 架。空袭风暴持续 **30 秒**，最多出动 10 架。

每架从呼叫者周围 200 格内随机锁定一个敌方单位的位置，沿随机方向切入，约 1.45 秒后开火。没有目标时在范围边缘投放，小地图取地图内远端。阵亡等待重生期间跳过出动，离线或换队停止增派。单架被击落不影响后续出动，已形成的毒云按自身时长消散。

| `/skill` 子命令 | 每架载荷与标准伤害（1 格 = 1 米） |
|---|---|
| `eaglestrafingstorm` 飞鹰机枪风暴 | [23 毫米机炮](https://helldivers.wiki.gg/wiki/Eagle_Strafing_Run)沿 50 格航线扫射 100 发，每发直击 350，每第 4 发额外爆炸 350，2.5 格内满伤，5 格衰减至零，6.5 格冲击 |
| `eaglegasstorm` 飞鹰毒气风暴 | [毒气弹](https://helldivers.wiki.gg/wiki/Eagle_Gas_Strike)3 枚，每枚直击 1500，无爆炸伤害，15 格冲击。半径 12 格的毒云持续 15 秒，每秒 25 伤害，重叠不叠伤。离开后余毒 6 秒，以 5 秒弱化模拟混乱 |
| `eagleairstrikestorm` 飞鹰空袭风暴 | [空袭炸弹](https://helldivers.wiki.gg/wiki/Eagle_Airstrike)6 枚，每枚直击 1500、爆炸 800，5 格内满伤，10 格衰减至零，14 格冲击 |

索敌范围和无目标时的投放参考[民主空间站的飞鹰风暴](https://helldivers.wiki.gg/wiki/DSS)。本服将机枪、毒气和常规空袭分为三项主动技能，出动间隔、随机航向和预警线为本服设计，沿用手动飞鹰的建筑保护、弹着散布和击退。毒云固定在落点。

### 轨道支援

输入 `/skill 轨道` 或 `/skill orbital` 打开菜单，也可在 `/skill` 后输入下表子命令或完整中文名。需资历 3 级，下表 11 项常规战备每次消耗 200 MDC，[节日战备](#节日战备)单独计价。每项独立冷却，沿用全场买单、纯净模式和 PVP 限制。没有无线电台词。

20 秒内左键点自身 20 格内的地图位置，含脚下和边界。点圈外、输入 `/n` 或超时取消，不扣费、不进冷却、不占名额。手动飞鹰和轨道共用一个瞄准位，每个账号每局合计限选 4 种。首次成功呼叫才占名额，同一战备可重复使用。激光炮每局 3 次，重连和刷新冷却均不恢复次数。换图或重置对局清空选择与次数。

红色光柱固定在信标位置，小地图同步标记。首弹前显示距抵达秒数，轨道炮直接显示距开火秒数。多轮轰炸在轮间停顿时继续倒计时，空爆计至最后一批破片。激光、电磁场和毒云各自显示持续时间，凝固汽油弹在末轮后显示最后一片火场的剩余时间。倒计时随游戏暂停，结束后移除标记。离开区域后的余毒和地图原生火焰不计入倒计时。

**20 格只限制信标位置。** 轰炸能超出选点圈，会误伤自己与友军单位。直接伤害保护己方和废弃建筑，原生火焰遵循地图规则。游走方向从玩家指向信标，点脚下按单位朝向。越界炮弹落空。

时间单位为秒，1 格按 1 米换算。弹间为同一轮内相邻两发的间隔，轮间从上轮末弹算到下轮首弹。伤害列依次为单发直击和爆炸满伤，半径列依次为满伤、外缘和冲击波。直击只结算一个目标，可与爆炸叠加。

| 子命令与名称 | 到达 / 冷却 | 射击方式 | 直击 + 爆炸 | 半径（格） |
|---|---|---|---|---|
| `orbitalprecision` 轨道精准攻击 | 4.45 / 80 | 信标中心 1 发 | 4000 + 1500 | 4 / 12 / 18 |
| `orbitalgatling` 轨道加特林火力网 | 3.05 / 70 | 4 × 60 发，弹间 0.045，14 × 14 格散布中心逐发游移，每 4 发有 1 发高爆 | 350 + 高爆 350 | 高爆 1.5 / 4.5 / 6.5 |
| `orbitalairburst` 轨道空爆攻击 | 4.45 / 90 | 4 轮，轮间 4，每轮 12 枚破片覆盖约 40 × 28 格 | 每片 300 + 350 | 3 / 6 / 8 |
| `orbital120` 轨道120MM高爆弹火力网 | 7.45 / 180 | 5 × 3 发，弹间 0.75，轮间 2，54 × 54 格 | 3500 + 1200 | 3.3 / 10 / 11 |
| `orbital380` 轨道380MM高爆弹火力网 | 8.45 / 240 | 5 × 3 发，弹间 1.5，轮间 3，72 × 72 格 | 4000 + 1500 | 4 / 12 / 18 |
| `orbitalwalking` 轨道游走火力网 | 5.45 / 240 | 5 × 3 发，弹间 1.5，轮间 3，50 × 50 格，每轮向前约 25 格 | 4000 + 1500 | 4 / 12 / 18 |
| `orbitalnapalm` 轨道凝固汽油弹火力网 | 7.45 / 240 | 5 × 5 发，弹间 0.5，轮间 2，50 × 50 格 | 500 + 350 | 3.3 / 10 / 11 |
| `orbitallaser` 轨道激光炮 | 2 / 300 | 50 格内优先重型敌军，其次敌方建筑，每秒移动 10 格，追击 25 秒 | 束心每秒 600，附带灼烧 | 束心 1.5 |
| `orbitalrailcannon` 轨道炮攻击 | 0 / 180 | 立即在 30 格内锁定大型敌军，以每秒 90 格跟踪 2 秒，无目标则打信标 | 10000 + 1000 | 2.5 / 2.5 / 10 |
| `orbitalgas` 轨道毒气攻击 | 4.45 / 75 | 毒云持续 15 秒，每秒 25，离开后余毒 6 秒、弱化 5 秒 | 300 + 0 | 毒云 15，冲击 20 |
| `orbitalems` 轨道电磁冲击波攻击 | 4.45 / 75 | 电磁场持续 15 秒，刷新 3 秒定身和缴械 | 300 + 0 | 电磁场 13，冲击特效 20 |

呼叫、冷却和基础伤害参考[战备表及各项解析](https://helldivers.wiki.gg/wiki/Stratagems)，散布和射击间隔取 [OTL 未升级炮击表](https://helldiversotl.com/research/barrages)。380MM 和游走的间隔与 Wiki 文字记录有出入，采用 OTL 的 1.5 秒弹间与 3 秒轮间。游走步长参考[游走火力网](https://helldivers.wiki.gg/wiki/Orbital_Walking_Barrage)。[激光炮](https://helldivers.wiki.gg/wiki/Orbital_Laser)与[轨道炮](https://helldivers.wiki.gg/wiki/Orbital_Railcannon_Strike)按基础射程、速度和持续时间换算。

本服用单位等级、体型和距离排序，沿用支援弹体的穿甲伤害和建筑占地判定。空爆投影、散布随机性、束心宽度、击退与视效为二维近似，不模拟原作部位耐久、拆除等级或地形遮挡。毒气用弱化模拟混乱。凝固汽油弹共用半径 18 格、持续 12.8 秒的收缩火场，同类灼烧和同类毒伤不重复叠加。加特林只给高爆弹绘制曳光，空爆分三批结算，轨道火场错开补火和特效更新。

### 节日战备

资历 3 级起，在轨道或飞鹰栏选择，或输入下表指令。20 秒内左键点自身 20 格内的位置，圈外或 `/n` 取消。四项均无无线电台词，无需输入方向组合。冷却相互独立，沿用纯净模式与 PVP 限制。

| 技能与指令 | MDC | 共用名额 | 呼叫 / 冷却（秒） | 效果 |
|---|---:|---|---|---|
| 轨道120MM高爆/电磁弹火力网 `/skill orbital120ems` | 400 | 占 1 种 | 7.45 / 180 | 6 轮，每轮先在信标释放电磁冲击波，再向半径 20 格内发射 6 枚 120MM 高爆弹 |
| 燃烧加特林火力网 `/skill orbitalincendiarygatling` | 250 | 占 1 种 | 3.05 / 70 | 4 轮各 60 发，每发直击 350，短暂定身并点燃落点附近地面单位 |
| 轨道彩纸秀 `/skill orbitalconfetti` | 0 | 不占 | 6 / 80 | 单发空爆，金色纸屑夹杂蓝黄闪光，无伤害 |
| 飞鹰掠过 `/skill eagleflyby`（别名 `飞鹰庆典飞越`） | 0 | 不占 | 2.85 / 15 | 飞鹰沿投掷方向飞越蓝色信标，无实体、无投弹。每 4 次重新武装 150 秒，独立于其他飞鹰 |

两款火力网与普通版分别计入每局 4 种名额，会误伤友方单位。满额后仍可使用两款庆典技能。飞鹰掠过按账号记录次数，刷新技能、重置或换图后恢复。

[清算节资料](https://helldivers.wiki.gg/zh/wiki/清算节)给出两款火力网的弹种和改型效果。120MM 轮数取[玩家实测](https://www.reddit.com/r/Helldivers/comments/1ppxb2v/)，沿用常规版 0.75 秒弹间和 2 秒轮间。同心电磁场持续至最后一次冲击后 15 秒。燃烧加特林沿用普通版散布和射速，以 0.1 秒定身模拟硬直，落点 1.5 格内触发本服普通灼烧，地面起火遵循地图规则。庆典效果与时间参考[轨道彩纸秀](https://helldivers.wiki.gg/wiki/Orbital_Confetti)和[飞鹰掠过](https://helldivers.wiki.gg/wiki/Eagle_Fly_By)。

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
| `Eagle`（飞鹰） | 页签全员可见，使用需资历 ≥ 3 级 | `SkillPrecheckLevel3` + `SkillNoPvp`，绕过普通 `@noSkills`，受投票纯净模式与 PVP 限制。详见[飞鹰支援](#飞鹰支援) |
| `Orbital`（轨道） | 页签全员可见；单技能需资历 ≥ 3 级 | `SkillPrecheckLevel3` + `SkillNoPvp`，同 3 级战略配备 | 轨道舰队打击独立分类（`/skill orbital` / `/skill 轨道`，14 项战备） |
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
