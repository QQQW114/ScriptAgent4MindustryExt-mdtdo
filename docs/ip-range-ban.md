# IP 段封禁（CIDR 网段连接期拒绝）

> 状态：2026-12-04 实现，2026-12-05 完成开发服（`mdtserver-test`）修复后终验（冷启动 + 控制台端到端）；**真实客户端连接拒绝未实测**（见 §8）。
> 实现文件：`scripts/wayzer/security/ipRangeBan.kts`（约 420 行）。
> 帮助入口：`coreMindustry/menu.kts` 管理分类「IP段封禁」（根指令 `/iprange`）。

## 1. 背景与目标

捣乱者常用同一个 /24 内的动态 IP 反复进服（换最后一位即可绕开单 IP 封禁）。旧手段有两类，都不合适：

- 逐 IP 执行 `/security banip`：一段 /24 要 254 条命令（5 段合计约 1270 条），会写约 1270 条 `security.ipBan.*` 记录，撤销要逐条 `/unbanip`。
- 服务端原生命令 `subnet-ban add 175.167.129.`：前缀字符串匹配、重启保留，但**没有到期、没有原因、没有列表/查询界面**，也无法给管理展示。

本插件提供真正的 **CIDR 网段封禁**（`/8`~/32），在连接握手阶段直接拒绝，带到期时间、原因、列表与查询；并内置默认封禁以下五段（开箱即生效）：

```
175.167.129.0/24  175.167.131.0/24  175.167.139.0/24  175.167.145.0/24  175.167.155.0/24
```

## 2. 工作方式

1. 连接握手在 `module.kts` 被 `listenPacket2ServerAsync<ConnectPacket>` 拦截并触发 `ConnectAsyncEvent`；脚本以 `Event.Priority.Intercept` 监听，命中即 `reject(playerMessage)` → `module.kts` 对连接执行 `con.kick("[red]拒绝入服: …")`。**玩家侧只看到统一短文案**（配置 `playerMessage`，默认 `此IP已被封禁`，即最终显示“拒绝入服: 此IP已被封禁”），**不显示“IP 网段已被封禁 / 具体 CIDR / 剩余时间”**；命中详情只写服务端日志与 `/iprange list`、`/iprange check`（管理侧原因见 `presetReason`）。玩家**不进服、不占在线位、不进统计**。
2. 判定顺序：总开关 → 本地/内网/`steam:*` 忽略 → **内置默认段** → 数据库手动段；任一段命中即拒绝。
3. 热路径只查内存前缀列表（内置段为只读快照，手动段为内存列表），**不读库、不联网、不解析配置**；握手线程不会被 I/O 拖慢。
4. 内置段来自配置项 `presetCidrs`（默认五个 /24）与 `presetReason`（默认 `14400000`），改配置后执行 `/iprange reload`（或 `sa config set` 时自动刷新）生效；内置段**只读**，`/iprange remove` 不能删除。
5. 手动段存 `MdtSettings` 键 `security.ipRangeBan.list`，每行 `cidr|untilMillis|reason`，跨重启保留；过期条目在加载时清理。与内置段重复或**被内置段覆盖**的手动规则会在加载时被丢弃并回写库，避免列表重复/误删歧义。
6. 新增手动段时，命中该段的在线玩家会被立即踢出（执行 `add` 的命令体运行在游戏线程，游戏内/控制台一致）；玩家侧同样只看到 `playerMessage` 短文案。
7. 边界：只处理 IPv4；IPv6 与 `steam:*` 地址直接放行（与 `securityGuard`/`ipAccessGuard` 口径一致）；本插件判断的是 `con.address`，服务器必须直连/透传真实客户端 IP（前置 TCP 代理会让所有玩家显示为内网地址，从而被 `ignoreLocalIp` 整体忽略）。

## 3. 配置项

SA 配置键全名 = `wayzer.security.ipRangeBan.<键名>`（`sa config get/set` 查看修改）：

| 键名 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 总开关。改配置后需 `/iprange reload`（或重启）生效；临时开关用 `/iprange on/off`（运行期覆盖，`reload` 不会丢弃，重启后恢复配置值） |
| `ignoreLocalIp` | `true` | 忽略本地/内网/`steam:*` 地址（方便测试；影响所有网段规则） |
| `defaultMinutes` | `0` | `/iprange add` 不写时长时的默认封禁分钟数，`0`=永久（上限 10 年） |
| `logHits` | `true` | 拒绝连接时是否写日志 `[IP段封禁] 拒绝连接 <ip>（命中 <cidr>，原因：<reason>）` |
| `playerMessage` | `此IP已被封禁` | 玩家侧看到的拒绝/踢出文本（最终显示“拒绝入服: <该文本>”）；不显示网段/CIDR/剩余时间，可改成 `拒绝入服`、`拒绝理由` 等 |
| `presetCidrs` | `175.167.129.0/24,175.167.131.0/24,175.167.139.0/24,175.167.145.0/24,175.167.155.0/24` | 内置默认封禁段（逗号/分号/空白分隔，支持 `a.b.c.d` 或 CIDR）；开箱即生效，不能用指令删除。`sa config set/reset` 后自动刷新（无需 reload），也可 `/iprange reload` |
| `presetReason` | `14400000` | 内置默认段在 `/iprange list`、`check` 与服务端日志里显示的原因（**玩家侧看不到**）；`sa config set/reset` 后自动刷新，也可 `/iprange reload` |

> 需要放行某个内置段（例如误封了整段）时：`sa config set wayzer.security.ipRangeBan.presetCidrs "<剩余段>"`（会自动刷新），或改完再 `/iprange reload`；恢复默认用 `sa config reset wayzer.security.ipRangeBan.presetCidrs`。内置段不支持“段内单 IP 放行”，只能整段移除或调整内置段范围。内置段的原因默认 `14400000`，需要改显示文案时用 `sa config set wayzer.security.ipRangeBan.presetReason "<文本>"`（同样自动刷新）。

## 4. 指令

**`/iprange`**（别名 `封段`、`段封`、`ip段封禁`；权限 `wayzer.admin.ipRangeBan`，默认仅 `@admin`，即 4级/admin；**3++ 协管没有该权限**；控制台拥有全部权限）：

| 子命令 | 说明 |
| --- | --- |
| `list`（默认） | 列出全部规则：内置默认段（永久、不可用指令解除）与手动段（剩余时长、原因） |
| `add <ip或CIDR> [分钟] [原因]` | 新增/覆盖手动网段规则；分钟省略走 `defaultMinutes`（0=永久，超出 10 年按 10 年截断）；**请求范围被内置段完整覆盖（相同或其子网）时拒绝**并提示改配置；更宽范围可添加但内置段仍优先判定；规则库未加载完成时拒绝（避免覆盖数据库旧规则）；落库在命令返回前完成 |
| `remove <ip或CIDR>` | 删除手动网段规则；被内置默认段完整覆盖时拒绝并提示改配置 |
| `check <ip>` | 查询某 IPv4 的判定结果（命中哪个段、内置/手动、剩余时间、原因）；只报判定结果，**不受 `/iprange on/off` 影响** |
| `reload` | 重载配置文件并刷新内置段；同时触发在线命中的内置段玩家重判踢出，数据库规则后台重新加载（失败重试 3 次；保留 `/iprange off` 的运行期开关） |
| `on` / `off` | 运行期启用/关闭（重启后回到配置值；`reload` 不会重置运行期开关） |

## 5. 与其他 IP 封禁系统的分工

| 组件 | 职责 | 数据/权限 |
| --- | --- | --- |
| `wayzer/security/securityGuard.kts` | 单 IP 精确封禁（`/security banip`、自动风控、`/banips` 列表） | `security.ipBan.*`；`wayzer.admin.security` |
| `wayzer/security/banIpCommands.kts` | `/banip`、`/banipuid` 指令封装（在线优先、离线最近 IP） | 同上，权限 `wayzer.admin.banIp` |
| `wayzer/security/ipAccessGuard.kts` | 连接期按机房/数据中心/VPN/Tor 名单**自动分类**拒绝 | `security.ipAccess.whitelist`；`wayzer.admin.ipAccessGuard` |
| **`wayzer/security/ipRangeBan.kts`（本插件）** | **显式 CIDR 网段封禁**，内置默认五段，带到期/原因/列表 | `security.ipRangeBan.list`；`wayzer.admin.ipRangeBan` |
| 原生 `subnet-ban` | 前缀字符串匹配，无到期/原因/界面 | server settings |
| `wayzer/security/dosWhitelist.kts` | 只自动解除内核 DOS 黑名单，不封禁、不影响网段规则 | `security.dosWhitelist.*` |

说明：多个连接期拦截入口（`securityGuard` 的单 IP 封禁、`ipRangeBan` 网段、`ipAccessGuard` 机房/VPN 分类名单）互不共享数据，**先命中先拒绝**；排查“某个玩家为什么进不来”时应同时看 `/banips`、`/iprange list`、`/ipaccess check` 与安全风控日志。`/iprange` 的封禁只能用 `/iprange remove` 或改内置配置解除，`/unbanip` 不处理网段规则。

## 6. 验证记录（2026-12-04 ~ 2026-12-05，开发服 `mdtserver-test`）

> 终验跑的是修复后的最终代码（冷启动 2026-12-05 00:02）。此前一轮独立审查发现并修复：权限收敛为仅 `@admin`、内置段「完整覆盖」判断、运行期开关跨 reload、规则库加载门禁、重载失败重试、add/remove 落库同步。

- **冷启动**（终验，00:02:15）：`共找到174脚本,加载成功170,启用成功165,出错0`；`scriptdiag count` → `共174 加载170 启用166 失败0`，`根指令注册数=186`；`sa listFailed` 无输出（0 条）。
- **脚本状态**：`scriptdiag state wayzer/security/ipRangeBan` = `Enabled failReason=无`；`coreMindustry/menu`（新增帮助条目）= `Enabled failReason=无`。
- **内置默认**：`sa config get wayzer.security.ipRangeBan.presetCidrs` 当前值/默认值均为五个 /24；`sa config get wayzer.security.ipRangeBan.presetReason` 当前值/默认值均为 `14400000`；`iprange list` → `网段封禁（共 5 条，其中内置默认 5 条）`，五段逐条显示「内置默认 原因：14400000（永久，不可用指令解除）」。
- **内置原因热更新**：`sa config set wayzer.security.ipRangeBan.presetReason "测试原因"` 后 `iprange check`/`list` 立即显示新原因；`sa config reset` 后恢复 `14400000`。
- **玩家侧文案**：`sa config get wayzer.security.ipRangeBan.playerMessage` 当前值/默认值均为 `此IP已被封禁`；连接拒绝时 `reject(playerMessage)`，最终由 `module.kts` 显示为“拒绝入服: 此IP已被封禁”（不含网段/CIDR/剩余时间）。真实玩家侧表现未实测（见 §8）。
- **命中/放行**（`/iprange check`）：`175.167.129.10`、`175.167.131.200`、`175.167.139.255`、`175.167.145.1`、`175.167.155.254` 均 `命中 <对应 /24>（内置默认，剩余 永久）`；`175.167.1.1` → `未命中任何网段封禁`。
- **覆盖保护（修复后新增验证）**：`add 175.167.129.5`（/32）、`add 175.167.129.0/25`、`remove 175.167.129.5` 均被拒绝，提示被 `175.167.129.0/24` 覆盖；`remove 175.167.129.0/24` 同样拒绝（提示改配置）。
- **手动段回归**：`iprange add 203.0.113.0/24 5 终验2` → `已封禁网段：203.0.113.0/24（4分59秒）`；`check 203.0.113.9` 命中（手动规则）；`reload` 后 `list` 为 6 条（手动规则跨 reload 保留）；`remove` 后恢复 5 条、check 未命中。
- **运行期开关（修复后新增验证）**：`iprange off` → `iprange reload` 回显 `启用=false`（运行期覆盖未被重置）；`iprange on` → `iprange reload` 回显 `启用=true`。
- **配置热更新**（前一轮）：`sa config set …presetCidrs "198.51.100.0/24"` 后 `check 198.51.100.5` 立即命中、`check 175.167.129.5` 不再命中；`sa config reset …presetCidrs` 后恢复五段并重新命中。
- **数据库清理**：历史遗留的手动规则 `175.167.129.0/24（原因：测试段）` 因被内置段完整覆盖，在加载时被丢弃并回写库；`list` 只剩 5 条内置段。
- **日志**：`console.err.log` 记录 `[IP段封禁] 内置默认封禁已刷新：5 条 …`、`已加载内置 5 条、数据库 0 条规则`；编译完成约 9.2 秒，无编译失败/异常。
- **注释安全**：KDoc 嵌套块注释扫描 219 个脚本 0 命中。
- **收尾**：测试服 `stop`→`exit`→（已知关机挂起）强杀；11451/6859 释放、无残留 java、`console-inbox.txt` 清空。

## 7. 生产部署

1. 同步 `scripts/wayzer/security/ipRangeBan.kts` 与 `scripts/coreMindustry/menu.kts` 到服务器 `config/scripts/`（按部署流程，不在运行中改 `.kts` 模块）。
2. 上线前先对账现有封禁层，避免“以为没生效”或“解不开”：
   - 控制台 `subnet-ban` 查看原生前缀封禁：如果历史上已用 `subnet-ban add 175.167.129.` 等封过同一五段，原生层会先拒绝，**本插件的拒绝日志不会出现**；决定保留还是清理由运维确认。
   - 检查 `server.properties` 的 `startCommands`（或历史脚本）里是否还有自补的 `subnet-ban` 命令。
   - `/banips` 查看历史单 IP 封禁记录：这些记录属于 `securityGuard`，本插件不读取也不会替它们解除；同一 IP 若同时被封，`/unbanip` 只解除单 IP 记录，网段封禁仍生效。
3. 重启或热重载脚本后，控制台执行 `iprange list` 应看到 5 条内置段；`iprange check 175.167.129.10` 应命中。
4. 默认就是 `enabled=true`，无需额外命令；若只想观察不拦截，先 `/iprange off`，确认日志/名单后再 `/iprange on`。

## 8. 未验证项 / 风险

1. **真实客户端连接拒绝未实测**：开发服无真实客户端，`ignoreLocalIp=true` 时本机 `127.0.0.1` 永远被忽略，无法用本机客户端覆盖“命中 → `reject` → `con.kick`”的玩家侧表现（包括“只显示原因文本、不显示封禁详情”的最终文案）；该链路与 `securityGuard` IP 封禁、`ipAccessGuard` 共用同一 `ConnectAsyncEvent` API，风险较低，但上线后建议用一个真实公网 IP（或临时 `ignoreLocalIp=false` + 测试段）实连确认。
2. **误封面**：五个 /24 已按用户要求整段拒绝；如果其中有正常玩家（运营商动态分配、共享出口），需用配置 `presetCidrs` 移除对应段并 `/iprange reload`。
3. **IPv6 不覆盖**：纯 IPv6 客户端不受本插件限制。
4. **多监听器重复拒绝**：若同一 IP 同时命中 `securityGuard` 单 IP 封禁 / `ipAccessGuard` 分类名单，最终 kick 文案取决于先命中者；不影响拒绝结果，但排查时需分别看日志。
5. **数据库依赖**：手动段需要 `MdtSettings`（`wayzer/mdtDatabase`）；数据库未就绪时手动段加载会每 2 秒重试（最多 30 次），内置默认段不依赖数据库、始终生效。
6. **加载门禁**：规则库未加载完成（`loaded=false`）时 `add/remove` 会被拒绝并提示稍后再试/`/iprange reload`，避免“加载未完成时新增 → 异步保存覆盖数据库旧规则”的丢规则问题；`reload` 的数据库重载失败会重试 3 次并写 warn 日志，失败期间门禁保持关闭。
7. **运行期开关与配置**：`/iprange on/off` 是运行期覆盖，`/iprange reload` 不会重置它，重启后恢复配置 `enabled` 值；直接 `sa config set enabled` 需 reload/重启才生效。
8. **`check` 与开关**：`/iprange check` 只做规则判定，不受 `on/off` 影响（用来排查“规则在不在”），不代表当前实际是否会拦截；实际拦截看 `enabled`/运行期开关与连接日志。

## 相关文档

- [安全风控](security-guard.md)
- [IP 准入风控](ip-access-guard.md)
- [DOS 黑名单白名单](dos-ip-whitelist.md)
- [帮助菜单](help-menu.md)
