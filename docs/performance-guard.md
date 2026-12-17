# 统一性能优化与网络同步保护

## 脚本组成

```text
wayzer/map/performanceGuard.kts
wayzer/map/performanceGuardExperimental.kts
wayzer/reGrief/trafficMonitor.kts
wayzer/map/serverPressure.kts
wayzer/map/serverPressureActions.kts
wayzer/reGrief/worldResyncCoordinator.kts
wayzer/reGrief/syncThrottle.kts
wayzer/reGrief/inactivePressureCheck.kts
wayzer/map/adaptivePlayerLimit.kts
wayzer/reGrief/limitLogicPacket.kts
wayzer/reGrief/unitLimit.kts
wayzer/ext/mainThreadWatchdog.kts
```

## 设计边界

压力拆成两条互不混用的链路：

1. **性能压力**：TPS 与稳定态游戏同步上行。可触发火焰规则开关、按门槛清子弹、分批清理单位、暂停波次、分级关闭逻辑处理器和极端换图兜底；手动暂停仅通过 `/gamepause`、`/vote pause|resume` 触发。
2. **网络压力**：总上行、世界/资产流、TCP 待发积压与待加入连接。只触发无损节流（快照调频、`blocksync` 降频、蓝图预览限频、建筑血量更新合并）与挂机检测，不得触发清单位或阻塞新玩家入服。

## 流量口径与传输尖峰窗口

`trafficMonitor.kts` 通过 Windows `netstat -e` 读取网卡累计 Sent 字节（默认 2 秒采样，支持 32 位计数器回绕识别，**仅支持 Windows**），并缓存单连接 TCP 写缓冲反射与活动流统计：

- 统计指标包含实时/滑动平均上行、人均上行、待加入连接、最老等待时间、活动流数（资产协商/下载 + 内部重同步）、TCP 待发字节与拥塞连接数。
- **传输尖峰保护窗口**（`inTransferWindow`）：当存在换图后 20 秒内世界流、新玩家入服世界流（单连接仅在建立 25 秒内计入，防弱网半开僵尸连接长期锁死）、资产传输或内部重同步（及结束后 8 秒尾波）时开启。窗口内允许轻量网络保护与无损节流生效，但冻结游戏同步上行压力 `trafficLevel` 升档，并屏蔽严重上行/PPS 清理与换图首波刷屏播报。

积分板显示：

```text
总上行: x.xx Mbps
```

## 压力等级

`serverPressure.kts` 每 5 秒采样，默认使用 6 个样本：

- **TPS**：L1 `<45`、L2 `<35`、L3 `<30`、L4 `<25`，恢复线 `>=55`（已进入 TPS 压力后需回升至恢复线以上才归零）。换图暖机期内若前 2 个样本平均 TPS `<15`，允许提前介入 TPS 保护。
- **游戏同步上行**：预算 `100% / 115% / 140%` 对应 L1/L2/L3，连续 2 轮（10 秒）高于当前等级即按窗口内最低目标等级升档，既过滤毛刺又避免 L2/L3 交替卡死；传输尖峰窗口内冻结升档。
- **网络保护**：总上行、TCP 拥塞连接与待加入耗时（仅在总上行过半或待加入 ≥ 3 人时计入，防单个慢连接空闲期误触发）驱动 `networkLevel` 与 `throttleLevel`；预算 90%~100% 缓冲带内累计超限计数按轮衰减，降档时同步复位，避免锁死高档位。
- 最终性能等级取 TPS 与游戏同步上行中的较高值，非零降级与完全恢复均有连续采样滞回。

## 无损上行节流（`syncThrottle.kts`）

`syncThrottle.kts` 使用 200ms 协程循环（不挂 60Hz `Trigger.update`）按压力快照平滑执行无损节流，不拦截、不篡改任何包可靠性，压力过期或脚本卸载时自动还原默认状态：

1. **全局实体快照两段式连续闭环调频**：
   - 使用显式 `baseIntervalMillis`（默认 `200ms`）作为基准值，启动时若检测到 `settings.bin` 残留的高间隔会自动自愈回 `200ms`。
   - 轻中压期（85%~125% 预算 / L1-L2）平滑压升至 `softMaxIntervalMillis`（默认 `440ms`，实体快照省约 55%）；高负载极限期（>125% 预算 / L3）可进一步压升至 `maxIntervalMillis`（默认 `800ms`，实体快照省约 75%，支持通过 `/syncthrottle max <ms>` 在 `200~1000ms` 间调整）。
   - 采用 `20ms` 量化步长、升档 5 秒冷却与降档 12 秒冷却 + `40ms` 死区，消除小幅波动导致的 `settings.bin` 频繁写入与日志刷屏。
2. **`blocksync` 动态降频**：上行压力达到 L1 或预算 80%（且人数 ≥ 10）时，将原版 6 秒全图 `BlockFlag.synced` 快照拉长至 30~45 秒按需放行一次（启动与卸载时恢复基准开关，防异常残留）。
3. **同队蓝图预览限频（`planPreviewSyncTime`）**：压力期或多人高负载（人数 ≥ 14 且上行 ≥ 预算 70%）时，通过 `Timekeeper.reset()` 将 0.5 秒广播周期拉长至 2.5s / 4.5s / 10s，并截断超长预览队列（默认上限 64，不影响玩家实际建造）。
4. **TCP 建筑血量更新合并（`healthSyncTime`）**：压力期将 0.5 秒周期拉长至 1.2s / 1.8s，利用原版 `IntSet` 自动合并同一建筑的重复血量变化，仍走可靠 TCP。

同步限制提示每张地图最多播报一次且受跨地图最短间隔（默认 180 秒）限制，换图首波世界流不触发播报。

## 分级措施（`serverPressureActions.kts`）

`serverPressureActions.kts` 是唯一的性能措施执行器；`performanceGuard.kts` 的 `/perf status` 直接展示 `serverPressure` 实时状态，`performanceGuardExperimental.kts` 仅保留旧指令兼容入口：

- **等级 1**：关闭火焰蔓延规则（`state.rules.fire = false`，O(1) 开关，不遍历实体清理已有火焰）；当子弹数 ≥ 300 时仅清理非玩家队伍子弹；分批清理少量 T1 非玩家压力单位。
- **等级 2**：出波暂停开启（默认）时暂停波次并将 `wavetime` 推后 30 秒（1800 刻，恢复时使用哨兵判定并容忍 120 刻帧漂移）；子弹数 ≥ 100 时清全场子弹；分批清理 T1-T2 非玩家压力单位。不再通过压低 `unitCap` 限制上限，避免影响核心机复活。
- **等级 3**：禁用世界处理器，并通过 `TeamData.getBuildings(Block)` 按梯度关闭逻辑处理器（先关 `hyperProcessor`，持续 ≥ 2 轮再关 `logicProcessor`，L4 才关 `microProcessor`；恢复时用 `world.build(pos)` O(1) 精准恢复，不扫描 `Groups.build`）；扩大到玩家队伍分批清理 T1-T3。
- **等级 4**：分批清理到 T5 范围，并有上限分批清理数量前三的非辅助战斗单位；持续极端低 TPS 走极端换图兜底。

### 火焰处理（移除全部实体遍历）

火焰不再通过 `Groups.all` 遍历清理已有火焰实体，仅通过 **O(1) 规则开关** `state.rules.fire = false` 阻止新的火焰蔓延，压力恢复时还原。

### 单位清理与防雪崩规则

- 使用 Serpulo/Erekir T1-T5 显式分级表；不清理玩家附身单位、核心机、限时单位、方块挂载单位与不可击杀单位。
- 清理候选只保留本轮可入队的前 K 名，保持原优先级及同分顺序。所有批量清理均通过**分帧击杀队列**执行（默认每 100ms 最多 `kill()` 18 个单位），保留原版 `kill()` 死亡同步链路的同时避免单帧打出数百可靠 `unitDeath` 包导致雪崩。
- 优先清理波次队与非玩家队；玩家队伍中优先清理高发包导弹单位（`quell`、`disrupt`、`anthicus`），并将基础辅助线（`mono`、`pulsar`、`quasar`、`poly`、`mega`）排到最后保护。
- **疑似 PPS 顶满**：非传输窗口、同步上行达预算 90% 以上（且有拥塞或均值达线）、2 秒内至少 2 次退出或连续 3 次退出时，分批清理有上限（默认 120）的导弹与非辅助 T1-T3 单位，**不再拆毁玩家已建的 `scathe` 炮台**。
- **严重超量**：非传输窗口、游戏同步已达 L3 且上行达预算 200% 时，有上限（默认 200）分批清理非辅助 T4 及以下单位。

## 精准压力挂机检测（`inactivePressureCheck.kts`）

在 `throttleLevel > 0`、非传输尖峰窗口且在线人数达到自适应人数基础上限时启用：

- 持续记录每位玩家的入服时间与近期操作（聊天、点击地图、建造/拆除、方块配置、切换单位及低频位移），**仅向入服超过 2 分钟且连续无操作超过 2.5 分钟的疑似挂机玩家弹窗**，不打扰正在游玩的活跃玩家。
- 默认开启 `exemptStaffEnabled` 静默豁免已登录 `3++` / `4` 级及有效 `UUID+USID` 双因子协管凭据玩家；在线人数门槛仍按全服总人数计算。
- 默认 30 分钟冷却、90 秒响应超时；玩家点击按钮、聊天或点击地图后立即解除并关闭弹窗；压力恢复、快照过期、换图或 Reset 时自动取消。

## 自适应人数上限（`adaptivePlayerLimit.kts`）

- 延迟接管服务端启动时的原生 `playerLimit`（支持 `baseLimitOverride` 与 `maxDynamicLimit` 分服配置），不阻塞新玩家入服。
- 扩容需同时满足**无 TPS 压力、无上行压力、非传输窗口**且持续安静达标；扩容上行阈值默认设为 `0`（自动联动 `trafficBudgetMbps × 85%`，适配主服与分服不同带宽，亦可用 `/adaptiveplayerlimit threshold <Mbps|auto>` 覆写）。
- 持续高压（L2+ 或 `throttleLevel >= 2` 达 3 分钟）时，动态上限自动向基础上限平滑回缩（不踢已在线玩家）。

## 内部完整重同步与核心机兼容

- `worldResyncCoordinator.kts` 串行全服内部完整世界/资产重同步（优先级：CP > 杂交 > 普通 > 点歌 > 音效），使用低频事件驱动替代 60Hz 空转，队列上限 32、恢复间隔 2.5 秒、孤儿传输最长保留 120 秒后断开，异常时 fail-open。
- `coreUnitRespawnCompat.kts` 仅在主动取消附身或 `PlayerConnectionConfirmed` 后按需检查核心机重生，不重放旧可靠快照。

## 极端换图兜底与主线程卡顿诊断

- **极端换图**：仅当每次采样的当前 TPS 与滑动均值同时低于 5、连续达到 120 秒时允许随机换图；任一采样恢复或退出压力即清零计时。
- **主线程诊断**（`mainThreadWatchdog.kts`）：主线程停顿 ≥ 3 秒时转储堆栈（主线程默认保留 64 帧，其余关键线程 24 帧），并同步输出 JVM 堆使用率与 GC 累计/增量耗时，便于区分脚本/同步阻塞与 GC 停顿。

## 开关、投票与诊断指令

```text
/perf [status|on|off|reset]
/vote perf <on|off|status>
/gamepause <on|off|status> | /vote pause | /vote resume
/wavepause <on|off|status> | /vote wavepauseon | /vote wavepauseoff
/traffic [status|budget <Mbps>|reset]
/pressure [status|diag|tps|tps <L1> <L2> <L3> <L4> [恢复]|tps reset]
/syncthrottle [status|soft <ms>|max <ms>|reset]
/adaptiveplayerlimit [status|on|off|reset|base|max|threshold <Mbps|auto>|step|headroom|quiet]
/tickwatchdog [status]
/debugLogicPacket
```

## 维护注意

- 热路径禁止 `Groups.all` 全实体扫描与 `Groups.build.toList()` 全图建筑拷贝；按类别取实体用 `Groups.unit/bullet/player`，定位特定方块用 `TeamData.getBuildings(Block)` 与 `Vars.world.build(pos)`。
- 不要把 `Administration.Config.snapshotInterval` 的当前落盘值当作原生默认值，防止重启后永久卡在高间隔。
- 不要重新引入 `ConnectAsyncEvent` 入服门控或逐玩家手工实体序列化。
- 生产建议仅保留脚本 `autoSave.kts` 定时存档，避免与原版 `autosaveSpacing` 重复保存。脚本由游戏线程生成一致快照，再在后台压缩和写盘。
