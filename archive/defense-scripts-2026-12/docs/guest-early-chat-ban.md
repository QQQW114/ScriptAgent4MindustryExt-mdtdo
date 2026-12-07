# 游客进服速发言 IP 封禁

> 实现文件：`scripts/wayzer/security/guestEarlyChatBan.kts`。

## 1. 目标

针对“连接成功后立刻刷屏”的机器人：未登录游客在进服窗口（默认 90 秒）内发出聊天时，立即封禁其来源 IP 并踢出，该条发言不广播。

另外，游客在监控期结束后、总监控时长（固定 300 秒，即 5 分钟）之内继续发言时，检测短时间连发（默认 2 秒内超过 2 条）与单条发言长度（默认超过 10 字），命中同样直接封禁来源 IP。已登录玩家与管理员不参与规则二。

## 2. 判定规则

1. “游客”：`PlayerData[player].authed == false`，即未登录且未自动登录。自动登录在连接握手阶段（`ConnectAsyncEvent`）完成，`PlayerJoin` 时登录态已定型。
2. “发言”：普通公屏消息，以及 `/t`、`/a` 两个聊天通道指令；`/login`、`/register`、`/help` 等指令不参与判定，避免误封正在登录的新玩家。
3. 计时起点：`PlayerJoin`（玩家真正进入服务器）。两条规则按进服时长依次生效：
   - 规则一（游客速发言）：游客在 `joinWindowMillis`（默认 90000ms，即 90 秒；可用 `/guestchatban window <秒>` 在 1~180 秒内调整，改完立即生效）内任一条发言即命中；
   - 规则二（连发/长文本）：游客在监控期（`joinWindowMillis`）之后、总监控时长（固定 300000ms，即 5 分钟，无配置项与指令入口）之内，满足下列任一条件即命中：
     - 连发：`spamWindowMillis`（默认 2 秒）内消息条数超过 `spamCount - 1`（默认 3 条，即超过 2 条）；
     - 长文本：单条消息去除空白后字数超过 `maxChars`（默认 10 字）。
   命中后先丢弃本条输入（`OnChat.received = true`），再执行封禁；每次进服只尝试一次封禁。
3. 真人验证（游客）：游客进服 `humanCheckDelayMillis`（默认 30000ms，即 30 秒）后弹出“真人验证”菜单，`humanCheckTimeoutMillis`（默认 20000ms，即 20 秒）内未点击“我是真人”或点了“关闭”，即判定为人机/脚本并直接踢出（不写 IP 封禁）。已登录、自动登录、原生 admin 不弹窗。
   - 弹窗等待期（进服第 30~50 秒）与规则一（90 秒内发言即封）存在时间重叠，**规则一优先**：游客在弹窗期间发言仍按规则一立即封禁并踢出，随后弹窗因玩家离开被取消；两者默认行为互不改变。
   - 踢出只断开连接，不落 `/banips`；需要人工处置时以日志中的 UUID/IP 为准。
4. 封禁：调用 `SecurityGuard.manualBanIp` 写入安全风控的 IP 封禁表（键 `security.ipBan.*`，跨重启保留），并立即踢出同 IP 的在线玩家。
5. 豁免与范围：原生 admin（`player.admin`）与其他非游客（已登录/自动登录）都跳过判定；两条规则都只作用于未登录游客；`securityGuard` 忽略的本地/内网 IP 不封禁；`securityGuard` 总开关关闭时无法封禁（只写日志）。
6. 清理：玩家离开与换图（`ResetEvent`）清理进服计时与已命中记录。脚本热重载后已在线的玩家没有计时记录，不会被补判。

## 3. 配置项

SA 配置键全名 = `wayzer.security.guestEarlyChatBan.<键名>`（`sa config get/set` 查看修改）：

| 键名 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 默认开关；仅当数据库中没有持久化开关值时生效 |
| `joinWindowMillis` | `90000` | 规则一：游客进服后多少毫秒内发言即判定为刷屏机器人（默认 90 秒；运行期可用 `/guestchatban window <秒>` 在 1~180 秒内修改，写入本键） |
| `banMinutes` | `1440` | 命中后的 IP 封禁时长（分钟），不足 1 分钟按 1 分钟处理 |
| `spamWindowMillis` | `2000` | 连发统计时间窗（毫秒） |
| `spamCount` | `3` | 连发：时间窗内消息条数达到该值即封禁（默认超过 2 条） |
| `maxChars` | `10` | 长文本：单条去除空白后字数超过该值即封禁 |
| `humanCheckEnabled` | `true` | 游客进服是否弹窗真人验证（关闭后不弹窗、也不踢人） |
| `humanCheckDelayMillis` | `30000` | 进服后多少毫秒弹窗（默认第 30 秒） |
| `humanCheckTimeoutMillis` | `20000` | 弹窗后等待点击确认的时长，超时踢出（默认 20 秒） |
| `humanCheckTitle` | `[gold]真人验证` | 弹窗标题 |
| `humanCheckMessage` | 见脚本默认值 | 弹窗正文，支持 `{seconds}` 占位符（超时秒数） |
| `humanCheckKickText` | `[red]未在规定时间内完成真人验证……` | 超时踢出提示文案 |

## 4. 开关、指令与投票

运行期开关与 `enabled` 配置分离：开关状态持久化在 `MdtStorage` 的 `security.guestEarlyChatBan.enabled` 键（`mdt_settings` 表），重启后保留；数据库读不到时回退到 `enabled` 配置。关闭后聊天监听直接返回，不丢弃消息、不封禁、不踢人，等同未启用。

`/guestchatban [status|on|off|toggle|window <秒>]`（别名 `/游客速发言`、`/速发言封禁`；权限 `wayzer.admin.security`，与 `/security` 相同）：不带参数或 `status` 输出当前开关、游客监控时间、总监控时长（固定 300 秒）、封禁时长、真人验证开关与延迟/超时、计时中的在线玩家数与本次启动以来已命中与真人验证踢出数；`on`/`off`/`toggle` 切换开关并持久化。

`/guestchatban window <秒>`（别名 `time`/`监控时间`/`窗口`）：运行期修改游客发言监控时间，参数为整数秒、范围 1~180（填 180 允许，超过 180、0、负数、非数字均报错且不修改原值），成功回显新值与生效范围。不带参数时弹出预设菜单（30/60/90/120/150/180 秒），选择后立即生效。修改写入 `joinWindowMillis` 配置，重启后保留。总监控时长固定 300 秒，本指令改不到它。

`/vote guestchatban`（别名 `/vote 游客速发言封禁`、`/vote 速发言封禁投票`）：投票通过（默认 50%）后开启开关，与指令写入同一状态。投票沿用仓库既有规则：只作用于其他玩家的投票禁止游客发起，投票权仅限已登录玩家。

管理员技能菜单 `Admin` 页新增「开启游客速发言封禁」「关闭游客速发言封禁」「游客监控时间(1~180秒)」三个按钮，前两个执行 `/guestchatban on` / `/guestchatban off`，第三个执行 `/guestchatban window` 打开预设时间菜单，与指令、投票共用同一状态。

## 5. 与其他 IP 封禁系统的关系

- 封禁记录就是 `securityGuard` 的单 IP 记录：`/banips` 可查看（原因为“游客进服速发言/连发/长文本，判定为刷屏机器人：…”），`/unbanip <ip>` 或 `/security unbanip <ip>` 解除。
- 与 `ipRangeBan`（CIDR 网段）、`ipAccessGuard`（机房/VPN/Tor）、`freeProxyGuard`（免费代理）互不共享数据，连接期先命中先拒绝。
- 与 `securityGuard` 的聊天限速叠加：本插件只处理“进服窗口内的聊天输入”，命中即封禁；窗口外的输入仍走原有风控限速。

## 6. 已知限制与风险

1. 总监控时长固定为进服后的前 300 秒（5 分钟）：机器人等到窗口结束后再刷屏则不会命中。
2. 同 IP 共用出口（宿舍、网吧、运营商 NAT）会被连带封禁；误封后用 `/unbanip` 解除。
3. 封禁目标是 `con.address`：IPv6 按字符串原样封禁；服务器前置 TCP 代理会改写客户端地址，封禁将落到代理地址上。
4. 数据库不可写时 `manualBanIp` 抛错：本条发言仍被丢弃，只写告警日志、不踢人。
5. 只覆盖客户端聊天输入路径（`SendChatMessageCallPacket`，含普通聊天与 `/t`、`/a`）；地图脚本或服务端直接调用 `Call.sendMessage` 不经过本规则。
6. 开关在启动时异步读取，读取完成前不拦截聊天；持久化写入失败只记告警，当前运行期的开关状态仍然立即生效。
7. 连发/长文本规则只作用于游客，阈值偏紧时会误伤正常聊天的游客（尤其 2 秒内连续发送 3 条、或单条超过 10 字）；误封后用 `/unbanip` 解除，或调整上述配置项。

## 相关文档

- [安全风控](security-guard.md)
- [IP 段封禁](ip-range-ban.md)
- [IP 准入风控](ip-access-guard.md)
