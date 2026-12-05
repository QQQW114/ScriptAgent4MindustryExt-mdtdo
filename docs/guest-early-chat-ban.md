# 游客进服速发言 IP 封禁

> 实现文件：`scripts/wayzer/security/guestEarlyChatBan.kts`。

## 1. 目标

针对“连接成功后立刻刷屏”的机器人：未登录游客在进服窗口（默认 5 秒）内发出聊天时，立即封禁其来源 IP 并踢出，该条发言不广播。

## 2. 判定规则

1. “游客”：`PlayerData[player].authed == false`，即未登录且未自动登录。自动登录在连接握手阶段（`ConnectAsyncEvent`）完成，`PlayerJoin` 时登录态已定型。
2. “发言”：普通公屏消息，以及 `/t`、`/a` 两个聊天通道指令；`/login`、`/register`、`/help` 等指令不参与判定，避免误封正在登录的新玩家。
3. 计时起点：`PlayerJoin`（玩家真正进入服务器）。窗口内（`joinWindowMillis`，默认 5000ms）任一条发言即命中：先丢弃本条输入（`OnChat.received = true`），再执行封禁；窗口内后续发言同样丢弃，封禁每次进服只尝试一次。
4. 封禁：调用 `SecurityGuard.manualBanIp` 写入安全风控的 IP 封禁表（键 `security.ipBan.*`，跨重启保留），并立即踢出同 IP 的在线玩家。
5. 豁免：原生 admin（`player.admin`）；已登录/自动登录玩家；`securityGuard` 忽略的本地/内网 IP；`securityGuard` 总开关关闭时无法封禁（只写日志）。
6. 清理：玩家离开与换图（`ResetEvent`）清理进服计时与已命中记录。脚本热重载后已在线的玩家没有计时记录，不会被补判。

## 3. 配置项

SA 配置键全名 = `wayzer.security.guestEarlyChatBan.<键名>`（`sa config get/set` 查看修改）：

| 键名 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 默认开关；仅当数据库中没有持久化开关值时生效 |
| `joinWindowMillis` | `5000` | 进服后多少毫秒内发言判定为刷屏机器人 |
| `banMinutes` | `1440` | 命中后的 IP 封禁时长（分钟），不足 1 分钟按 1 分钟处理 |

## 4. 开关、指令与投票

运行期开关与 `enabled` 配置分离：开关状态持久化在 `MdtStorage` 的 `security.guestEarlyChatBan.enabled` 键（`mdt_settings` 表），重启后保留；数据库读不到时回退到 `enabled` 配置。关闭后聊天监听直接返回，不丢弃消息、不封禁、不踢人，等同未启用。

`/guestchatban [status|on|off|toggle]`（别名 `/游客速发言`、`/速发言封禁`；权限 `wayzer.admin.security`，与 `/security` 相同）：不带参数或 `status` 输出当前开关、判定窗口、封禁时长、计时中的在线玩家数与本次启动以来已命中数；`on`/`off`/`toggle` 切换开关并持久化。

`/vote guestchatban`（别名 `/vote 游客速发言封禁`、`/vote 速发言封禁投票`）：投票通过（默认 50%）后开启开关，与指令写入同一状态。投票沿用仓库既有规则：只作用于其他玩家的投票禁止游客发起，投票权仅限已登录玩家。

管理员技能菜单 `Admin` 页新增「开启游客速发言封禁」「关闭游客速发言封禁」两个按钮，点击分别执行 `/guestchatban on` 与 `/guestchatban off`，与投票共用同一开关。

## 5. 与其他 IP 封禁系统的关系

- 封禁记录就是 `securityGuard` 的单 IP 记录：`/banips` 可查看（原因为“游客进服5秒内发言，判定为刷屏机器人：…”），`/unbanip <ip>` 或 `/security unbanip <ip>` 解除。
- 与 `ipRangeBan`（CIDR 网段）、`ipAccessGuard`（机房/VPN/Tor）、`freeProxyGuard`（免费代理）互不共享数据，连接期先命中先拒绝。
- 与 `securityGuard` 的聊天限速叠加：本插件只处理“进服窗口内的聊天输入”，命中即封禁；窗口外的输入仍走原有风控限速。

## 6. 已知限制与风险

1. 只拦截“进服即刷屏”：机器人等到窗口结束后再发言则不会命中。
2. 同 IP 共用出口（宿舍、网吧、运营商 NAT）会被连带封禁；误封后用 `/unbanip` 解除。
3. 封禁目标是 `con.address`：IPv6 按字符串原样封禁；服务器前置 TCP 代理会改写客户端地址，封禁将落到代理地址上。
4. 数据库不可写时 `manualBanIp` 抛错：本条发言仍被丢弃，只写告警日志、不踢人。
5. 只覆盖客户端聊天输入路径（`SendChatMessageCallPacket`，含普通聊天与 `/t`、`/a`）；地图脚本或服务端直接调用 `Call.sendMessage` 不经过本规则。
6. 开关在启动时异步读取，读取完成前不拦截聊天；持久化写入失败只记告警，当前运行期的开关状态仍然立即生效。

## 相关文档

- [安全风控](security-guard.md)
- [IP 段封禁](ip-range-ban.md)
- [IP 准入风控](ip-access-guard.md)
