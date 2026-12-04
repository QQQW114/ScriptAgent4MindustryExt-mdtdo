# IP 段封禁（CIDR 网段连接期拒绝）

> 实现文件：`scripts/wayzer/security/ipRangeBan.kts`。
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
2. 判定顺序：总开关 → 本地/内网/`steam:*` 忽略 → **内置默认段** → 手动段；内置段无条件优先，同一类内按**前缀长度降序、base 升序**取第一条命中（被内置段覆盖的手动规则只展示、不参与判定）。任一段命中即拒绝，封禁结果是所有规则的并集。
3. 热路径只查内存前缀列表（内置段与手动段均为不可变快照），**不读库、不联网、不解析配置**；握手线程不会被 I/O 拖慢。
4. 内置段来自配置项 `presetCidrs`（默认五个 /24）与 `presetReason`（默认 `14400000`），`sa config set/reset` 时即时刷新（只影响后续连接），也可 `/iprange reload`（此时会同时重判在线玩家）；内置段**只读**，`/iprange remove` 不能删除。
5. 手动段存 `MdtSettings` 键 `security.ipRangeBan.list`，每行 `cidr|untilMillis|reason`，跨重启保留。加载时：
   - 过期条目不再进入有效规则，并在下一次写入（add/remove）时被清理；
   - 解析失败的行只告警跳过，**加载时不自动回写清洗**（避免永久丢弃历史数据）；这些行会在下一次 add/remove 写入时被一并清理，写入前会打一条 warning；
   - 与内置段相同或被内置段完整覆盖的手动规则**保留在库中**，但不参与判定、列表里标注“被内置默认段覆盖，不生效”。
6. 一致性：启动加载、`reload`、`add`、`remove` 由脚本级 `Mutex` 串行；命令侧先在 IO 线程 `setSetting`，**写库成功后**才一次性发布新的内存快照。写库失败时不发布、不踢人、不回成功，命令明确返回失败并保持上一次成功快照。
7. 在线重判：`add` 成功与 `reload` 完成后，按**当前有效状态**统一重判在线玩家（连接期与在线重判共用同一套地址提取、开关、`ignoreLocalIp`、有效期判断），命中即以 `playerMessage` 踢出；踢人在游戏线程执行。`remove` 不踢人，`on` 不补踢（见 §4）。
8. 动态文本：原因、非法输入等一律拼成纯文本后以 `asPlaceHoldString` 输出，不会再被当作占位符模板解析；原因会做去换行/去制表符、`|`→`/`、长度 120 截断，空白填默认文案；原因里的颜色标记在管理侧照常渲染（玩家侧看不到）。
9. 内置段配置 `presetCidrs` 非空但一条都无法解析时，**保留上一次的内置段快照**并在 `list`/`check` 的加载状态里显示配置错误，避免误改配置静默清空内置拦截；把配置改成空字符串才是“明确停用内置段”。
10. 边界：只处理 IPv4；IPv6 与 `steam:*` 地址直接放行（与 `securityGuard`/`ipAccessGuard` 口径一致）；本插件判断的是 `con.address`，服务器必须直连/透传真实客户端 IP（前置 TCP 代理会让所有玩家显示为内网地址，从而被 `ignoreLocalIp` 整体忽略）。

## 3. 配置项

SA 配置键全名 = `wayzer.security.ipRangeBan.<键名>`（`sa config get/set` 查看修改）：

| 键名 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 总开关。改配置后需 `/iprange reload`（或重启）生效；临时开关用 `/iprange on/off`（运行期覆盖，`reload` 不会丢弃，重启后恢复配置值） |
| `ignoreLocalIp` | `true` | 忽略本地/内网/`steam:*` 地址（方便测试）；**连接期与在线重判使用同一判断**，开启后不会出现“在线被踢、重连又放行” |
| `defaultMinutes` | `0` | `/iprange add` **省略**时长时的默认分钟数，`0`=永久；显式写时长时以命令参数为准（见 §4）。配置值会被限制在 `0`~10 年（负数按 0/永久、超上限按 10 年截断并告警），命令显式参数越界则直接拒绝 |
| `logHits` | `true` | 拒绝连接 / 踢出在线玩家时是否写日志 |
| `playerMessage` | `此IP已被封禁` | 玩家侧看到的拒绝/踢出文本（最终显示“拒绝入服: <该文本>”）；不显示网段/CIDR/剩余时间，可改成 `拒绝入服`、`拒绝理由` 等 |
| `presetCidrs` | `175.167.129.0/24,175.167.131.0/24,175.167.139.0/24,175.167.145.0/24,175.167.155.0/24` | 内置默认封禁段（逗号/分号/空白分隔，支持 `a.b.c.d` 或 CIDR）；开箱即生效，不能用指令删除。`sa config set/reset` 后自动刷新（无需 reload），也可 `/iprange reload`。配成非空但一条都无法解析时保留上一次内置段并显示配置错误；配成空字符串才是明确停用内置段 |
| `presetReason` | `14400000` | 内置默认段在 `/iprange list`、`check` 与服务端日志里显示的原因（**玩家侧看不到**）；`sa config set/reset` 后自动刷新，也可 `/iprange reload` |

> 需要放行某个内置段（例如误封了整段）时：`sa config set wayzer.security.ipRangeBan.presetCidrs "<剩余段>"`（会自动刷新），或改完再 `/iprange reload`；恢复默认用 `sa config reset wayzer.security.ipRangeBan.presetCidrs`。内置段不支持“段内单 IP 放行”，只能整段移除或调整内置段范围。内置段的原因默认 `14400000`，需要改显示文案时用 `sa config set wayzer.security.ipRangeBan.presetReason "<文本>"`（同样自动刷新）。

## 4. 指令

**`/iprange`**（别名 `封段`、`段封`、`ip段封禁`；权限 `wayzer.admin.ipRangeBan`，默认仅 `@admin`，即 4级/admin；**3++ 协管没有该权限**；控制台拥有全部权限）：

| 子命令 | 说明 |
| --- | --- |
| `list [页码]` | 分页列出规则：内置默认段（永久、不可用指令解除）与手动段（剩余时长、原因；被内置覆盖的标“不生效”）。每页最多 8 条并限制单条消息字符预算，表头给出总条数、内置/手动条数、每页页码与加载状态 |
| `add <ip或CIDR> [分钟] [原因]` | 新增/覆盖手动网段规则（同 CIDR 覆盖旧记录）。时长：**省略**走 `defaultMinutes`；**显式 `0`=永久**；正数=限时，**上限 10 年，超过直接拒绝**；负数/数值溢出报错。第三参数只要以数字或 `+`/`-` 开头就按时长解析，**必须是整数分钟**（`60分`、`1.5` 直接报错，不会退化成“原因 + 默认永久”）；要写以数字开头的原因时把时长写在前面。完整校验 IPv4/CIDR（`1.2.3.4.5`、`9991.2.3.4` 之类直接拒绝），回显规范化后的 CIDR、时长与覆盖地址数。请求范围被内置段完整覆盖（相同或其子网）时拒绝并提示改配置；更宽范围可添加但内置段仍优先判定。规则库未加载完成时拒绝（避免覆盖数据库旧规则）；落库成功后才生效并回复成功 |
| `remove <ip或CIDR>` | 删除存储的手动网段规则；成功以落库为准，失败明确报错。若该范围仍被内置默认段覆盖，回复会提示“手动规则已删除，但内置段仍拦截”，放行需改配置 |
| `check <ip>` | 查询某个 **IPv4**（只接受 `a.b.c.d`，不接受 CIDR/多余字符）的判定结果（命中哪个段、内置/手动、剩余时间、原因）；只报规则判定结果，**不受 `/iprange on/off` 影响，也不考虑 `ignoreLocalIp`**（本地/内网地址在连接期会被忽略，因此 check 命中不代表实际会被拦截）；手动规则加载中/刷新失败/无内置段配置异常时会在回执里附带加载状态 |
| `reload` | 重载配置文件并刷新内置段；同步重新读取数据库手动规则（最多尝试 3 次，仍失败则保留上一次成功快照并启动后台退避重试，回复中明确报错）；完成后按当前有效状态重判在线玩家。保留 `/iprange off` 的运行期开关 |
| `on` / `off` | 运行期启用/关闭（重启后回到配置值；`reload` 不会重置运行期开关）。`on` 只影响后续连接，不会立即踢出当前在线玩家（需要立即重判请 `reload`）；`off` 时 `add` 仍会落库并提示“当前停用” |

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

## 6. 加载状态与故障处理

- `/iprange list`、`check` 会显示加载状态：加载中 / 正常 / 沿用上一次成功快照（刷新失败）/ 未加载（数据库不可用）。
- 启动加载失败按 2s→4s→…→60s 退避由**单一后台任务**重试，不整表覆盖未知数据库；内置默认段不依赖数据库、始终生效。
- 规则库未加载完成（`loadedOnce=false`）时 `add`/`remove` 会被拒绝并提示，避免“加载未完成时写入覆盖数据库旧规则”；`reload` 失败时旧的内存快照与门禁保持，不清空手动规则。
- 数据库故障期间的紧急止损仍用 `/iprange off`（运行期关闭），不新增隐式临时解封协议。

## 7. 生产部署

1. 同步 `scripts/wayzer/security/ipRangeBan.kts` 与 `scripts/coreMindustry/menu.kts` 到服务器 `config/scripts/`（按部署流程，不在运行中改 `.kts` 模块）。
2. 上线前先对账现有封禁层，避免“以为没生效”或“解不开”：
   - 控制台 `subnet-ban` 查看原生前缀封禁：如果历史上已用 `subnet-ban add 175.167.129.` 等封过同一五段，原生层会先拒绝，**本插件的拒绝日志不会出现**；决定保留还是清理由运维确认。
   - 检查 `server.properties` 的 `startCommands`（或历史脚本）里是否还有自补的 `subnet-ban` 命令。
   - `/banips` 查看历史单 IP 封禁记录：这些记录属于 `securityGuard`，本插件不读取也不会替它们解除；同一 IP 若同时被封，`/unbanip` 只解除单 IP 记录，网段封禁仍生效。
3. 重启或热重载脚本后，控制台执行 `iprange list` 应看到 5 条内置段；`iprange check 175.167.129.10` 应命中。
4. 默认就是 `enabled=true`，无需额外命令；若只想观察不拦截，先 `/iprange off`，确认日志/名单后再 `/iprange on`。

## 8. 已知限制与风险

1. **误封面**：五个 /24 已按用户要求整段拒绝；如果其中有正常玩家（运营商动态分配、共享出口），需用配置 `presetCidrs` 移除对应段并 `/iprange reload`。
2. **IPv6 不覆盖**：纯 IPv6 客户端不受本插件限制。
3. **多监听器重复拒绝**：若同一 IP 同时命中 `securityGuard` 单 IP 封禁 / `ipAccessGuard` 分类名单，最终 kick 文案取决于先命中者；不影响拒绝结果，但排查时需分别看日志。
4. **数据库依赖与挂起风险**：手动段需要 `MdtSettings`（`wayzer/mdtDatabase`）；数据库未就绪时手动段加载按退避重试并显示“加载中/未加载/沿用上一次快照”，内置默认段不依赖数据库、始终生效。持久化层是禁改核心库且未提供语句超时，若数据库连接挂死，`add`/`remove`/`reload` 会一直等待（加载状态在 `list` 可见，但不会自动中断）。
5. **宽网段当前无二次确认**：支持 `/8`~`/32`；添加时只回显规范化 CIDR、时长与覆盖地址数，不额外要求确认（是否增加确认步骤见 [backlog.md](backlog.md)）。
6. **`on` 不补踢**：`/iprange on` 只影响后续连接，已在线的命中玩家不会被立即踢出；需要立即生效用 `/iprange reload`。
7. **原因文本策略**：原因按纯文本绑定展示（`{}` 不解析），不做颜色标记剥离——管理侧可能看到原因里自带的颜色标记，玩家侧看不到原因。

## 相关文档

- [安全风控](security-guard.md)
- [IP 准入风控](ip-access-guard.md)
- [DOS 黑名单白名单](dos-ip-whitelist.md)
- [帮助菜单](help-menu.md)
