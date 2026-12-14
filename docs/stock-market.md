# 生态指数模拟盘系统（`stockMarket`）

> 权威脚本：`scripts/wayzer/user/stockMarket.kts`（唯一新增游戏插件）<br>
> 核心持久化与风控账本：`scripts/wayzer/lib/MdtStorage.kt`、`scripts/wayzer/lib/DatabaseFeatureSettings.kt`（`DatabaseFeature.StockMarket`）<br>
> 关联展示：`scoreboard.ext.stock`、`stats-web/markets.html`（`GET /api/markets` ← `config/stats/stock-market.json`）

---

## 1. 设计目标与合规风控约束

本模块为非盈利开源游戏社区内部的**生态活跃度 1x 现货模拟玩法**（不具备任何真实证券、期货或金融交易属性，MDC 无现实货币价值）：

1. **默认关闭高危衍生与玩家撮合**：
   - `allowMarginTrading` 默认 **`false`**：关闭杠杆多空与强平开仓，界面隐藏杠杆页签（仅当存在历史遗留未平仓位时保留退场平仓入口）；
   - `allowPlayerLimitOrderBook` 默认 **`false`**：关闭玩家限价挂单与玩家间盘口撮合，全部买卖均按系统做市商基准报价即时成交，彻底切断跨账号/跨 IP 对敲转移 MDC 路径；
   - `dailyTransferInCapMdc` 默认收紧至 **`2,000 MDC/日`**；
   - `restrictStockAdminWriteToConsole` 默认 **`true`**：`/stockadmin` 的 `nextday`/`ipo`/`news`/`sweep` 写操作收拢为仅控制台可执行，游戏内管理员仅保留只读 `status`。
2. **极简插件架构**：游戏侧仅新增 `scripts/wayzer/user/stockMarket.kts` 单一插件脚本；原子资金与持仓事务统一收敛于 `MdtStorage.kt`。
3. **整数 MDC 与四舍五入结算**：行情报价与锚定价值内部保留千分位毫 MDC 精度（`1 MDC = 1000 mMDC`），**反映到玩家钱包、账户余额、成交清算、手续费与退还的全部 MDC 一律为整数，统一按 `RoundingMode.HALF_UP` 四舍五入落账**。
4. **保级底仓锁定（可归零不可负债）**：从主钱包转入模拟账户时，依据 `trustPromotion.kts` 的未锁定降级线保留主钱包最低现存 MDC（`3+` 留 `101 MDC`、`3` 留 `51 MDC`，`0/1/2/3++/4` 及锁定账号或原生 `admin` 留 `0`）；转出回主钱包仅增加 `current_points`（**绝不增加 `total_points`**）。
5. **PvP 与沙盒休市停盘**：地图满足 `state.rules.pvp || MapManager.current.mode == Gamemode.pvp` 或处于沙盒/编辑器/`@unlimited` 模式时，市场自动休市，仅允许只读查看与资金转出回主钱包。

---

## 2. 准入、标的与混合撮合机制

### 2.1 开户与交易门槛
- **强制正式账号登录**：未登录游客与临时 `staff:<uuid>` 主体只可只读看盘，禁止银证划转与交易。
- **资历门槛**：要求已登录账号满足 `资历等级 >= requiredSeniorityLevel`（默认 `2` 级，`trust4` 与原生 `admin` 豁免）。
- **注销拦截**：账号持有任意正证券资金、现货持仓、未结限价单、未平仓杠杆持仓或待配售 IPO 申购时，`accountAuth.kts` 自助删号将被安全拦截；管理员清理账号时会按 `cleanupStockSubjectInTx` 回收股本与保证金，保持总股本守恒。

### 2.2 上市标的与基本面采集
| 代码 | 名称 | 板块 | 默认基准价 | 驱动来源（仅 `OPEN` 状态采集） |
|---|---|---|---|---|
| `MDTIDX` | MDT 生态活跃综合指数 | 生态总指数 | `100.000` | 成分板块总市值加权（只读参考，不可交易） |
| `LOTT` | 星际科研探索社 | 探索活跃 | `120.000` | `LotteryDrawnEvent` 探索次数与高稀有命中 |
| `KRMI` | 社区签到气象站 | 日常活跃 | `150.000` | `SignInTodayStats` 每日签到活跃度 |
| `MILT` | 星际工坊制造局 | 技能战备 | `200.000` | `ShopPurchaseEvent` 商店采购与在线人数刻度 |
| `MEDI` | 社区文娱传媒 | 论坛口碑 | `100.000` | 发帖、点赞、认可、红包事件活跃度 |
| `INFRA` | 基建能源资源 | 对局建设 | `180.000` | 非拆除有效建造事件（`BlockBuildEndEvent`）与在线时长 |

### 2.3 交易规则与撮合模型
- **混合撮合**：同价位优先撮合真实玩家限价盘口（价格优先、时间优先）；当真实玩家挂单劣于做市报价或流动性不足时，由库存感知系统做市商（按做市库存偏离动态调节买卖报价；买盘展示深度受当日剩余 `makerDailyCapMdc` 净买出预算约束，预设 6 股总股本 `100,000` 中 `60%` 即 `60,000` 股为做市初始库存、其余 `40%` 为未发行战略储备锁仓股）自动承接。
- **现货风控**：
  - 实行 **T+1 锁仓**：当日买入股份需待下一有效交易日日结后解锁可卖；
  - 涨跌幅限制：常规交易日 `±10%`（`dailyLimitBps = 1000`），IPO 上市首日 `±20%`（`ipoDay1LimitBps = 2000`）；切日切换涨跌停带宽时，超出新交易日有效价格带的历史未成交限价挂单将自动撤单退还资金或解锁股份（写 `DAY_LIMIT_EXPIRED` 审计）；
  - 现货单人单股总持仓上限 `15%`（`maxHoldingPctBps = 1500`，含未成交买单），单人单股最多同时保留 `10` 笔活跃限价挂单，撤单冷却 `3s`；新股 IPO 一级市场认缴与配售**豁免 15% 上限**（单人最高可申购当期公开发行量 `offerShares`）。
- **24 小时同 IP 对敲拦截**：结合 `MdtStockAccounts.last_ip`（24h 内）与 `MdtIpAccountBindings`，撮合时自动跳过同一 IP 关联小号挂出的对手单并写入 `WASH_SKIP` 审计，防止自成交刷量或操纵价位。

---

## 3. 交易日推进、1000x 逐仓杠杆与 IPO/新闻

### 3.1 有效对局交易日
- 仅当市场处于 `OPEN` 且存在在线玩家时每 10 秒累计有效时长。
- **15 分钟有效日结**：在 `GameOverEvent` 或 `MapChangeEvent` 时，若跨局累计有效时长达到 `minEffectiveRoundMinutes`（默认 `15` 分钟），自动执行日结并推进 `tradingDay + 1`（短局时长自动并入下一局）；长局连续开启达 `autoRolloverRoundMinutes`（默认 `90` 分钟）时强制触发盘中自动切日。

### 3.2 最高 `1000x` 逐仓杠杆与零穿仓保护
- **逐仓与阶梯限额**：`1–10x`（单股保证金上限 `5,000` / 维持率 `20%`）、`11–100x`（上限 `500` / `30%`）、`101–500x`（上限 `100` / `40%`）、`501–1000x`（上限 `50` / `50%`）；单笔最低保证金 `10 MDC`，单股总杠杆名义价值不超过 `50,000 MDC`。
- **标记价与强平**：杠杆开仓、平仓与强平的标记价 `markPriceMilli` 统一锚定基本面价值 `anchorPriceMilli`（**彻底与单笔现货成交价 `lastPriceMilli` 脱钩**），杜绝单账号 1 股做市价差或两人对敲操控杠杆强平与套利；并设开仓后最短手动平仓冷静期（`minMarginHoldSeconds = 120s`，风控强平与日结不受此限）。突发新闻与周期强平巡检触发 `runStockMarginLiquidationSweepInTx`：触及维持率即按 `0` 返还强平并把保证金全额划入 `insurancePoolMdc`，**绝对零穿仓且不扣除可用余额或主钱包资金**。
- **保险池与 ADL/日上限封顶**：开平仓手续费（`marginFeeBps = 2`，保底 `1 MDC`、上限 `<= 保证金 20%`）50% 销毁、50% 注入风险保险池；盈利平仓收益由风险保险池兑付，超出池内余额触发 ADL 封顶赔付，同时单个账号每日从风险池净盈利受 `maxDailyMarginProfitMdc`（默认 `1,500 MDC/日`）上限约束；系统做市商每日受 `makerDailyCapMdc`（默认 `50,000 MDC`）有限净买出额度约束，所有证券转出仅增加 `current_points`、不计入累计经验/等级（`total_points`）。
- **日结规则与 IPO 限制**：日结先更新当期基本面目标锚定价 `anchorPriceMilli`，再对 `>10x` 高倍杠杆仓位按最新标记价自动平仓结算；IPO 上市首日与指数 `MDTIDX` 禁止开杠杆与做空。

### 3.3 突发财经新闻与新股 IPO
- **突发新闻**：对局内抽奖/商店采购/发帖/点赞/红包/有效基建事件只作有界基本面增量统计（未切日时保留计数，仅在真正日结后扣减）；盘中在 `OPEN` 且有人在线时每隔 `newsCooldownMs`（默认 3 分钟）按随机双向宏观情绪配合均值回归触发有界新闻冲击（`±220 bps` 内，彻底移除可预测正模数刷单触发）并联动强平巡检；管理员也可通过 `/stockadmin news` 手动发布。
- **新股 IPO**：支持管理员开启 IPO 招股，玩家在 `MenuV4`「IPO」页签冻结整数 MDC 认缴；到期或手动结算时，超募按认缴比例分配加确定性余股抽签，未中签资金原数整额解冻退回可用余额，新股随即按 `ipoListedDay = listingDay` 挂牌上市。

---

## 4. 指令、三端联动与运维配置

### 4.1 指令清单
- 玩家指令：
  - `/stock`（别名 `/股市`、`/股票`、`/stockmarket`）：打开 8 标签 `MenuV4` 交易终端（`大盘 / 现货 / 杠杆 / 挂单 / IPO / 快讯 / 转账 / 流水`）。
  - `/stock alert [on|off]`：开关全服大单、强平、财经新闻与日结快讯播报。
  - 个人中心 `/playerinfo` 亦可直接跳转「股票市场」。
- 管理指令（`wayzer.admin.stockMarket` 默认 `@admin`、`wayzer.admin.serverFeatures`）：
  - `/stocktoggle`（`/股市开关`）：启用/停用 `DatabaseFeature.StockMarket`。停用进入 `CLOSED_ADMIN` **控制退场**模式：禁止资金转入、现货买卖下单、新开杠杆仓与 IPO 打新，但仍允许只读看盘、撤回未成交限价单、平掉已有杠杆仓位与资金转出回主钱包。
  - `/stockadmin status`：查看当前市场状态、交易日、累计时长、指数、保险池与销毁总量。
  - `/stockadmin nextday`：强制推进一次交易日日结。
  - `/stockadmin ipo <demo|create|settle>`：发起或手动结算 IPO 新股发行。
  - `/stockadmin news <代码> <标题> [bps]`：发布突发新闻（`bps` 钳位 `-500..500`）。
  - `/stockadmin sweep`：手动执行一次全市场杠杆强平扫描。

### 4.2 记分板与 `stats-web` 只读 K 线看板
- **`scoreboard.ext.stock`**：接入 `coreMindustry/scoreboard.kts` 的 `{listPrefix scoreboard.ext|joinLines}`，开市时单行显示当日 MDT 指数与涨跌幅，PvP/沙盒模式下直接提示休市停盘。
- **`stats-web` 纯只读展示**：`stockMarket.kts` 在 `Dispatchers.IO` 原子导出脱敏快照至 `config/stats/stock-market.json`；门户后端通过 `GET /api/markets` 与白名单页面 `/markets.html`（`stats-web/markets.html` + `assets/js/markets.js`）提供只读日线 K 线蜡烛图、成交量、五档盘口、IPO 与快讯展示，不含任何登录或资金写接口。

### 4.3 `mdc-do` 分服调参提示
`stockMarket.kts` 通过 `config.key(...)` 暴露转账上限（`dailyTransferInCapMdc`）、手续费万分比（`spotFeeBps`/`marginFeeBps`）、单笔门槛（`minOrderNotionalMdc`/`minOrderFeeMdc`）、做市额度（`makerDailyCapMdc`）与杠杆名义上限（`maxMarginNotionalMdc`），分服可直接按自身 MDC 产率调参而无需改动脚本代码。

---

## 5. 数据库持久化（PostgreSQL / H2）

全系列表均禁用级联删除外键，由 `MdtStorage` 统一注册与事务保护（并发按 UID 升序加锁并配死锁重试）：

| 表名 | 用途 |
|---|---|
| `MdtStockMarketState` | 全局交易日、有效局累计毫秒、做市单日净投入、风险保险池与累计销毁 |
| `MdtStockSymbols` | 上市标的/指数、`total_shares` / `maker_shares`、`ipo_listed_day` 与日内开高低收量（`WithUpgrade v2`） |
| `MdtStockAccounts` | 玩家整数证券可用/冻结余额、单日转入与杠杆风险池净盈利限额、24h 最近交易 IP（`WithUpgrade v3`） |
| `MdtStockPositions` | 现货持仓股数、挂单冻结数、T+1 锁仓数与解锁交易日（仅更新含锁仓行） |
| `MdtStockOrders` | 限价/市价委托、成交统计、手续费、冻结预算与幂等请求号 |
| `MdtStockBars` | 标的每日 OHLCV 日线 K 线历史（含 `trading_day` 索引，`WithUpgrade v2`） |
| `MdtStockMarginPositions` | `1–1000x` 逐仓杠杆多空持仓、强平维持率与结算盈亏 |
| `MdtStockNews` | 突发财经新闻、基本面锚定冲击 `bps` 与历史 |
| `MdtStockIpoOffers` / `MdtStockIpoSubs` | IPO 招股发行配置、玩家整数冻结认缴及配售/退款明细 |
| `MdtStockAudits` | 银证划转、撮合成交、同 IP 对敲拦截、杠杆强平、IPO 与日结全量审计流水（随日结自动清理 >90 天历史流水） |
