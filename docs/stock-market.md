# 社区模拟盘系统（`stockMarket`）

> 权威脚本：`scripts/wayzer/user/stockMarket.kts`（单文件实现，支持热重载）<br>
> 核心持久化与开关：`scripts/wayzer/lib/MdtStorage.kt`、`scripts/wayzer/lib/DatabaseFeatureSettings.kt`（`DatabaseFeature.StockMarket`）<br>
> 18+ 授权协议：`scripts/wayzer/user/riskAgreement.kts`（`/agreement`）<br>
> 交互入口：`/stock`（4 页签 `MenuV4` 原生终端）及 `/playerinfo` 个人中心「社区模拟盘」

---

## 1. 定位与核心约束

社区模拟盘是面向服内 MDC 经济与社区活跃事件的**非盈利娱乐玩法**：MDC 为纯虚构娱乐积分，无现实价值，不设充值、提现或现实货币兑换。系统完全收口于游戏内 `MenuV4` 面板，**不占用** `scoreboard` 记分板、**不写入** `/rank` 全服榜单，也**不导出**门户 Web JSON 文件。

1. **18+ 扩展玩法授权**：依赖 `wayzer/user/riskAgreement`，首次进入前须完成 18 周岁确认并同意 `/agreement`；拒绝或撤销仅停用本玩法，不影响常规联机对局。
2. **准入与只读态**：未登录游客仅可只读看盘；已登录正式账号满足 `资历等级 >= requiredSeniorityLevel`（默认 `0`）且签署 18+ 协议即可交易。
3. **精度与舍入口径**：行情价格内部以整数毫 MDC 存储（`1 MDC = 1000 mMDC`）；玩家资金、税费与盈亏均为整数 MDC。现货成交额与全口径持仓市值按 `HALF_UP` 四舍五入；订阅价、后悔卡价、后悔返还、印花税与亏损手续费按 `ceil` 向上取整。
4. **红涨绿跌**：全插件统一使用红涨（`#e55454`）、绿跌（`#38d667`）、灰平（`#7e8796`），采用原生彩色条形图展示（桌面 16 根、手机 10 根）。
5. **休市与退场态**：
   - **自动休市**：PvP、沙盒、编辑器或 `@unlimited` 地图自动休市，脉冲与倍率单到期计数均冻结；禁止交易、转入与订阅，仍可只读看盘与转出现金。空服或对局结束期间同样暂停脉冲。
   - **管理停用（`CLOSED_ADMIN`）**：通过 `/stocktoggle` 停用后进入退场态，禁止买入、开仓、转入与订阅，仍允许卖出、平仓与转出（退场态跳过 1 脉冲解锁/防秒平、5 小时转出配额及资历等级门槛限制，仅要求已登录正式账号）。
6. **注销拦截与清理**：账号持有模拟盘现金、现货持仓或未平仓倍率单时，`accountAuth.kts` 拦截自助注销（提示先在 `/stock` 平仓、卖出并提现）。管理删号通过 `deleteStockV2PlayerDataInTx` 清理单用户行，不锁全局市场表。
7. **通知策略**：默认关闭全服公屏广播（`enableGlobalBroadcast = false`）；玩家可通过 `/stock alert on|off` 开关个人私发爆仓与快讯提醒。爆仓警示以匿名形式写入面板内警示墙，在线玩家下次打开 `/stock` 时弹出结算提示。

---

## 2. 保级底仓与资金安全

- **可归零不可负债**：亏损与爆仓仅在模拟盘账户内结算，最多归零，绝不倒扣主钱包。
- **保级底仓锁定**：从主钱包转入，或订阅套餐、加购后悔卡触发跨钱包扣款时，未锁定账号须保留主钱包最低现存 MDC：
  - 信任等级 `3` 级保留 **`51 MDC`**；
  - 信任等级 `3+` 级保留 **`101 MDC`**；
  - `0/1/2/3++/4-/4` 级、已锁定等级账号及原生 `admin` 保留 **`0 MDC`**。
- **累计积分隔离**：资金转出回主钱包仅增加 `current_points`，**绝不增加 `total_points`**，避免通过划转影响资历与累计排行。

---

## 3. 分层标的（8 只）

全部战局与社区驱动因子使用 O(1) 原子计数器，严禁扫描地图方块或遍历全量实体；`KRMI` 签到统计在 IO 线程读取。高档标的在行情页橱窗可见实时走势，未达档位时锁定下单。

| 代码 | 名称 | 解锁档位 | 初价 (MDC) | 持仓上限 | 单脉冲 `sigma` | `wickFactor` | 风格与驱动因子 |
|---|---|---|---:|---:|---|---:|---|
| `TI00` | 缺钛新材 | `FREE` | `12` | `30` | `1.5%–4.0%` | `0.5` | 温和；在线人数 + 波次事件（微扰上限 `±1.0%`） |
| `NEKO` | 猫娘智算 | `FREE` | `25` | `20` | `2.0%–5.0%` | `0.5` | 活泼；抽奖、点赞、发帖与随机形态（`catgirl` 权重 ×2，上限 `±1.2%`） |
| `KRMI` | 久留美数科 | `GO` | `80` | `25` | `2.5%–6.5%` | `0.8` | 中盘；今日签到统计（IO 读取，上限 `±1.2%`） |
| `HYBD` | 杂交微电 | `GO` | `140` | `20` | `3.0%–7.0%` | `0.8` | 中高波；商店采购 + 单位摧毁（仅放大随机方向振幅） |
| `GPTX` | 嘉豪云算 | `PLUS` | `280` | `30` | `4.0%–9.0%` | `1.1` | 缓涨急跌；社区活跃增量放大随机震荡 |
| `ANUK` | Anuke 半导体 | `PRO` | `450` | `40` | `4.0%–10.0%` | `1.1` | 硬核高波；高阶建筑建造/拆除计数放大随机波动 |
| `SING` | 奇点算力控股 | `ULTRA` | `680` | `60` | `6.0%–15.0%` | `1.6` | 25% 概率暴拉大阳柱（`+7%..+15%`）+ 急回撤 + 宽插针 + 控水 |
| `THOR` | 钍核超算光电 | `ULTRA` | `999` | `60` | `8.0%–22.0%` | `1.6` | 极端过山车 + 双面宽插针 + 控水 |

> `ANUK` 白名单高阶建筑：`impact-reactor`、`thorium-reactor`、`overdrive-dome`、`surge-smelter`、`phase-weaver`、`foreshadow`、`meltdown`、`spectre`、`launch-pad`（建加拆减）。

---

## 4. 脉冲定价与 15 分钟大事件

- **推进节奏**：每 `pulseIntervalSeconds`（默认 `180s`）检查一次，仅当 `OPEN` 且有人在线且未处于对局结束态时推进 1 根脉冲。无论有无成交均推进，`open = prevClose`；`barsCompact` 保留最新 24 根，跨上海自然日重置 `dayOpenMilli`。
- **15 分钟大事件**：开市有人时累计 `activeRoundMillis`，满 `effectiveRoundMinutes`（默认 `15` 分钟）或正常对局结束累计满时，从内置 ≥20 条社区梗剧本库中抽取 1 只标的施加 `±3%~±12%` 冲击，写入快讯与该股 `lastEventText`，并归零计时与 O(1) 计数器。
- **手绘队列优先**：若标的 `drawQueueCompact` 非空，优先弹出队头执行：`pct:<bps>` 按相对涨跌幅计算 `close`，`abs:<milli>` 直接设目标 `close`（插针型自动拉长影线）。
- **弹性均值回归**：价格边界为 `[max(1_000 mMDC, round(base * 0.45)), round(base * 2.20)]`；常态回归项为 `-(open - base) / base * 0.08`，低于 `0.60 * base` 叠加向上反弹，高于 `1.75 * base` 叠加回落拉力。
- **影线与水池控水**：上下影线为 `open * rng(0.2 * sigma, wickFactor * sigma)` 并钳位在价格区间内。当赔付水池 `payoutPoolMdc < poolLowThresholdMdc`（默认 `1,000`）时，高价/妖股收紧正幅系数并放大双向影线，避免形成单边下跌。

---

## 5. AI 五档订阅与 5 小时滑动配额

### 5.1 全口径总资产与周期系数

`Pro` / `Ultra` 门槛与动态价格按**全口径总资产**实时计算（防并发藏钱）：

```text
netWorth = walletCurrentMdc + stockCashMdc + sum(roundHalfUp(shares * lastPriceMilli / 1000))
         + sum(openLev.marginMdc) + activeSentRedPacketRemainingMdc
```

其中 `activeSentRedPacketRemainingMdc` 汇总本人 `status = "active"` 的未领完发出红包总额。周期系数统一按 `ceil` 向上取整：`MONTH(30d) = 1.0`、`WEEK(7d) = 14/30`、`DAY(1d) = 4/30`。

### 5.2 五档权益与价格表

| 档位 | 资产门槛 | 月 / 周 / 日价 (MDC) | 5h 划转 / 成交额度 | 倍率与单笔保证金上限 | 同时持仓 | 月卡后悔卡权益 |
|---|---:|---|---|---|---|---|
| `FREE` | `0` | `0 / 0 / 0` | `300 / 600` | 无倍率 | `0` | 无 |
| `GO` | `0` | `500 / 240 / 70` | `1,500 / 3,000` | `5x`（≤ `500`） | `1` 笔 | 无 |
| `PLUS` | `0` | `1,000 / 470 / 135` | `4,000 / 8,000` | `20x`（≤ `2,000`） | `2` 笔 | 赠 1 次；加购 `350`（每期限 `2`） |
| `PRO` | `4,000` | 月 `max(ceil(nw×0.20), 1,500)`（周底 `700` / 日底 `200`） | `12,000 / 25,000` | `50x`（≤ `5,000`） | `2` 笔 | 赠 1 次；加购 `1,200`（每期限 `2`） |
| `ULTRA` | `6,000` | 月 `max(ceil(nw/3), 2,250)`（周底 `1,050` / 日底 `300`） | `40,000 / 100,000` | `100x`（≤ `20,000`） | `3` 笔 | 赠 1 次；动态加购（默认不限） |

### 5.3 配额、扣款与升降续费

- **5 小时滑动窗口（`18,000s`）**：转入与转出计入划转额度，买入与开仓计入成交额度；**卖出与平仓不消耗额度**（满额或降级后始终可卖出旧持仓、平掉旧仓位，但禁止加仓或新开）。
- **跨钱包扣款**：订阅与加购后悔卡优先扣模拟盘现金，差额从主钱包超底仓部分原子扣除。
- **升档与续费**：升档立即生效，不退旧天数，清零旧 `freeRegretLeft` 与 `paidRegretUsed`（升档买月卡置 `1`，日/周卡置 `0`），并提高 5h 上限但不清空已用量；同档月卡仅剩余 `≤ 7` 天可续费，到期时间顺延且 `freeRegretLeft = min(1, freeRegretLeft + 1)`。

---

## 6. 现货交易、双向倍率单与三档后悔卡

### 6.1 现货交易

- **锁仓**：买入后 `unlockPulse = currentPulse + 1`，下一脉冲解锁可卖。
- **卖出印花税**（`ceil` 向上取整，最低 `1 MDC` 且不超过成交额）：
  - `≤ 300`：`0.5%` | `301..2,000`：`1.5%` | `2,001..10,000`：`3%` | `> 10,000`：`5%`。

### 6.2 双向倍率单

- **开平限制**：禁止同股反向对冲（默认同股最多 1 笔）；手动平仓须满足 `currentPulse >= openedPulse + 1`。下单支持勾选自动止盈（`+30%`）与自动止损（`-20%`）。
- **爆仓线与最长持仓**：`moveRatio = cushion / leverage`，做多爆仓 `round(entry * (1 - moveRatio))`，做空爆仓 `round(entry * (1 + moveRatio))`。

| 倍率区间 | 爆仓系数 `cushion` | 最长持仓脉冲 |
|---|---:|---:|
| `2..5x` | `0.90` | `480`（约 24h） |
| `6..20x` | `0.84` | `80`（约 4h） |
| `21..50x` | `0.80` | `40`（约 2h） |
| `51..100x` | `0.75` | `40`（约 2h） |

- **脉冲结算优先级**：① 爆仓（`low`/`high` 击穿）→ ② 自动止盈/止损（按 `close`）→ ③ 到期平仓（`currentPulse >= expirePulse`）。
- **盈利抽成与亏损费用**：
  - 盈利按超额累进阶梯抽成：`0..500` 为 `1%`（保底 `1 MDC`）、`501..2,000` 为 `10%`、`2,001..10,000` 为 `25%`、`> 10,000` 为 `45%`；最终兑付净盈利受全服水池余额封顶。
  - 亏损平仓手续费 `max(1, ceil(margin * 0.01))`，绝不穿仓。

### 6.3 三档后悔卡

- **使用条件**：仅限本人已结算的亏损倍率单（`LEVERAGE`）、未使用过、且在结算后 `regretWindowSeconds`（默认 `600s`）内。
- **真实净亏口径**：`eligibleLoss = max(0, orderLoss - recentPositiveGain5h)`，其中 `recentPositiveGain5h` 为近 5 小时 `pnlEvents5h` 中所有 `> 0` 项之和（防止先赚后亏套利）。
- **三段返还比例**（按 `0..5,000` / `5,001..10,000` / `> 10,000` 分段，`ceil` 向上取整，受档位封顶与 `orderLoss` 双重上限）：
  - `PLUS`：`30% / 10% / 1%`，封顶 `5,000 MDC`；
  - `PRO`：`60.6% / 18% / 2%`，封顶 `10,000 MDC`；
  - `ULTRA`：`91% / 25% / 3%`，封顶 `15,000 MDC`（`ultraRegretMaxRefundMdc`）。
- **加购与拦截**：返还金额入模拟盘现金且不计入盈利。`ULTRA` 临时加购价为 `max(ceil((netWorth + orderLoss) * 0.15), 800)`；任意档位临时加购若 `cardPrice >= refund` 将直接拦截。

---

## 7. 全服赔付水池

- **40% 进池 / 60% 销毁**：订阅费、现货印花税、倍率单盈利抽成、亏损手续费、爆仓保证金与后悔卡加购费按 `poolRefillRatioPct` 拆分——默认 **`40%`（向下取整）注入 `payoutPoolMdc`，`60%` 永久销毁并计入 `totalBurnedMdc`**。
- **每日保底**：跨上海自然日时，若 `payoutPoolMdc < dailyPoolFloorMdc`（默认 `300 MDC`），自动抬升至保底值。

---

## 8. 界面、核心 4 级手绘 K 线与指令

### 8.1 主界面四页签

- **行情**：0 余额新手快捷转入引导、8 只标的卡片（迷你 6 柱色条、按档位/涨跌排序）、点击打开个股详情与下单弹窗。
- **持仓**：现货持仓（含解锁倒计时）、活跃倍率单（含爆仓安全度血条与平仓）、近期白话结算记录（近 10 条，窗口内可点使用后悔卡）。
- **套餐与资金**：快捷划转卡片（展示主钱包、保级留底、模拟盘现金、5h 剩余额度）与 AI 五档订阅卡片。
- **榜单与快讯**：匿名风控警示墙、社区梗快讯流、内部趣味榜（今日收益 Top 10、高档订阅排面）。

### 8.2 指令清单与权限边界

| 指令 | 别名 | 权限 / 说明 |
|---|---|---|
| `/stock [alert on\|off]` | `/股市`、`/股票`、`/stockmarket` | 打开模拟盘菜单（游客只读），或开关个人私发提醒 |
| `/stocktoggle` | `/股市开关` | 启用/停用 `DatabaseFeature.StockMarket`（停用进入退场态） |
| `/stockadmin status` | `/股市管理`、`/股票管理` | 查看市场状态、水池、销毁总量与活跃手绘队列摘要 |
| `/stockadmin step [1..5]` | 同上 | 立即手动步进 1–5 根脉冲 |
| `/stockadmin draw <代码> <序列\|clear>` | 同上 | 向手绘队列追加 `pct:<bps>` / `abs:<milli>` 或清空本股；`draw clearall` 清空全部 |
| `/stockadmin event [代码]` | 同上 | 触发一次大事件脉冲冲击 |

- **核心 4 级隔离**：`/stockadmin`（节点 `wayzer.admin.stockMarket`）写操作与顶栏「4级调试」手绘面板**仅限核心 `4` 级或控制台**（复用全服 `isTrustAdmin(player)`），未登录原生 `player.admin`、`4-` 常务管理与 `3++` 协管均被拦截（已登录原生 `admin` 按全服 `trustLevel` 口径视同 `4` 级）。
- **4 级调试面板**：支持切换标的、预览历史/待走柱、快捷追加涨跌与插针（`+2%` / `+6%` / `+12%` / `-2%` / `-6%` / `-12%`）、立即步进、撤销末根、清空本股与清空全部。

---

## 9. 关键配置项（`config.key`）

| 配置键 | 默认值 | 说明 |
|---|---:|---|
| `pulseIntervalSeconds` | `180` | 脉冲推进间隔（秒） |
| `effectiveRoundMinutes` | `15` | 触发大事件的累计有效对局时长（分钟） |
| `dailyPoolFloorMdc` | `300` | 全服赔付水池每日保底（MDC） |
| `poolRefillRatioPct` | `40` | 回收资金注入水池比例（%），其余销毁 |
| `poolLowThresholdMdc` | `1000` | 触发高价/妖股控水的水池低位阈值（MDC） |
| `requiredSeniorityLevel` | `0` | 交易最低资历等级 |
| `pvpMarketHalted` | `true` | PvP 地图是否自动休市 |
| `enableGlobalBroadcast` | `false` | 是否开启全服公屏广播（默认关闭） |
| `goMonthlyMdc` / `plusMonthlyMdc` | `500` / `1000` | `GO` / `PLUS` 月卡价格（MDC） |
| `proMinAssetMdc` / `proMinMonthlyMdc` | `4000` / `1500` | `PRO` 资产门槛与月卡保底价（MDC） |
| `ultraMinAssetMdc` / `ultraMinMonthlyMdc` | `6000` / `2250` | `ULTRA` 资产门槛与月卡保底价（MDC） |
| `ultraRegretMaxRefundMdc` | `15000` | `ULTRA` 后悔卡单笔返还封顶（MDC） |
| `regretWindowSeconds` | `600` | 后悔卡有效申请窗口（秒） |
| `ultraMaxPaidRegretPerCycle` | `0` | `ULTRA` 每周期加购上限（`0` 为不限） |

---

## 10. 数据库持久化（PostgreSQL / H2）

共注册 5 张 `MdtStockV2*` 轻量表，全部禁用级联删除外键，由 `MdtStorage` 统一管理（升级时不执行破坏性 `DROP TABLE`，旧表自然隔离不冲突）。涉及 `MdtStorage.kt` 变更须停服清缓存冷启动。

| 表名 | 主键 | 核心用途 |
|---|---|---|
| `MdtStockV2State` | `key`（`"global"`） | 全局 `pulse_seq`、有效局累计毫秒、水池余额、保底日期、累计销毁/回收、最近 20 条快讯与警示 JSON |
| `MdtStockV2Symbols` | `symbol` | 8 只标的基准/最新/前收/日开毫 MDC 价、紧凑 K 线串（最多 24 根）、手绘队列串（最多 24 项）与最新事件 |
| `MdtStockV2Accounts` | `uid` | 模拟盘现金、订阅档位/周期/到期、后悔卡余次与已购次、5h 划转/成交/盈亏事件串、日净收益与 `last_ip` |
| `MdtStockV2Holdings` | 自增 ID | 现货持仓股数、加权均价（毫 MDC）与解锁脉冲（`uniqueIndex(uid, symbol)`、`index(symbol)`） |
| `MdtStockV2Positions` | 自增 ID | 双向倍率单（`LEVERAGE`）与现货简记（`SPOT_LOG`）、状态、强平/止盈止损、后悔卡标记与中文白话备注 |

- **锁序约束**：全模块统一无环锁序 `MdtStockV2State("global")` → `Accounts(id)` → `TrustProfiles(uid 升序)` → `MdtStockV2Accounts(uid 升序)` → `MdtStockV2Positions(id 升序)`；涉及读写 `MdtStockV2State` 的写事务均在最外层先锁全局状态行，删号事务不锁 `MdtStockV2State`。
- **自动裁剪**：每次新增已结算记录后，按 `uid` 仅保留最新 30 条 `status != "OPEN"` 记录。
