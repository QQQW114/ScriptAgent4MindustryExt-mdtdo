# IP 准入风控（拒绝机房/数据中心/VPN/Tor 出口）

> 状态：2026-12-03 实现（开发服冷启动与分类判定已验证；**实机连接拒绝未实测**，见 §8/§9）。
> 实现文件：`scripts/wayzer/security/ipAccessGuard.kts`（约 480 行）。
> 帮助入口：`coreMindustry/menu.kts` 管理分类新增「IP准入」。

## 1. 背景与目标

玩家侧常见的翻墙方式（机场、自建 VPS、商业 VPN 的机房出口、Tor）与游戏加速器，出口 IP 绝大多数落在
**机房/数据中心/云厂商**段；而正常玩家的家宽、移动、校园网、CGNAT 出口属于运营商 ISP 段。

本功能因此采用一条可解释的规则：

> **连接来源 IP 属于机房/数据中心/云厂商/VPN 服务商/Tor 出口 → 拒绝入服；属于运营商 ISP 段 → 正常进入。**

“商业 VPN 的住宅出口”“住宅代理”“家宽上的自建代理”不在覆盖范围内（IP 层无法区分，按需求明确不处理）。

### 1.1 为什么能做在脚本层

Mindustry 的连接握手在 `module.kts` 里被 `listenPacket2ServerAsync<ConnectPacket>` 拦截，
脚本可以监听 `ConnectAsyncEvent` 并 `reject()`，后者会让 `module.kts` 直接 `con.kick(...)`：

- `scripts/wayzer/module.kts`：`ConnectAsyncEvent(con, packet).emitAsync()` → 取消则 `con.kick("[red]拒绝入服: …")`
- `scripts/wayzer/lib/ConnectAsyncEvent.kt`：`fun reject(reason: String)`
- 对照实现：`securityGuard.kts` 的 IP 临时封禁已在连接期用同一链路拒绝入服

玩家在“连接中”界面看到拒绝原因，**不会进服、不占在线位、不进统计**。

## 2. 判定数据源

| 类别 | 数据 | 默认来源 | 规模（2026-12-03） |
| --- | --- | --- | --- |
| 机房/数据中心 | X4BNet `datacenter/ipv4.txt`（ASN 分类） | jsDelivr 镜像 → GitHub raw 兜底 | 46,078 行 CIDR（合并后 34,109 段） |
| VPN/代理 | X4BNet `vpn/ipv4.txt` | 同上 | 11,301 行（合并后 7,064 段） |
| Tor 出口 | SecOps-Institute `tor-exit-nodes.lst`，兜底 dan.me.uk | GitHub raw | 2,128 行（合并后 649 段） |
| 云厂商（Cloudflare） | 官方 `https://www.cloudflare.com/ips-v4` | 官方 | 15 行（合并后 14 段） |

补充说明：

- Cloudflare 官方网段不在 X4BNet 机房表内，但它是 WARP/Workers 等免费代理的常见出口，故单独作为“云厂商”一类拦截；
  `1.1.1.0/24`（DNS 服务）不在官方列表内，不会被拦。
- 数据文件放在 `config/scripts/data/ipaccess/`（即 SA 的 `dataDirectory/scripts/data/ipaccess`），**不入库、不提交仓库**。
- 数据缺失时功能 **fail-open**（不拦截），`/ipaccess status` 明确显示“数据缺失（未生效）”，避免误以为已生效。

## 3. 工作方式

1. `onEnable` 在 `Dispatchers.IO` 异步加载：先读 `MdtSettings` 白名单（数据库未就绪时每 2 秒重试，最多 60 秒），
   再读四份 CIDR 文件，解析为 `LongArray` 起止区间并合并重叠，得到只读 `RangeTable`。
2. 连接握手时 `listenTo<ConnectAsyncEvent>(Event.Priority.Intercept)`：
   - 总开关 / 本地与内网忽略 → 放行；
   - IPv4 解析失败（IPv6、`steam:*`）→ 放行（不参与判定）；
   - 白名单命中 → 放行；
   - 数据未加载 → 放行（fail-open）；
   - 依次查 数据中心 → Cloudflare → VPN → Tor，命中即按策略处理。
3. 策略 `mode`：
   - `reject`（默认）：`reject(...)` 拒绝入服；
   - `log`：只记录命中，不拦截（用于灰度观察误伤）。
4. 热路径只做内存二分（毫秒级以下），**不读库、不联网**；连接线程不会被 I/O 拖慢。
5. 命中日志按 IP 限频 60 秒，避免刷屏；本次启用以来的计数在 `/ipaccess status` 展示。

## 4. 配置项

SA 配置键全名 = `wayzer.security.ipAccessGuard.<键名>`（`sa config get/set` 查看修改，下一轮加载生效）：

| 键名 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 总开关（运行期 `/ipaccess on/off` 可临时切换） |
| `mode` | `reject` | `reject`=拒绝入服；`log`=只记录（运行期 `/ipaccess mode` 可切换） |
| `blockDatacenter` | `true` | 拦截机房/数据中心/云厂商段 |
| `blockVpn` | `true` | 拦截已知 VPN/代理服务商段 |
| `blockTor` | `true` | 拦截 Tor 出口 |
| `blockCloudflare` | `true` | 拦截 Cloudflare 官方网段 |
| `ignoreLocalIp` | `true` | 忽略本地/内网/`steam:*` 地址 |
| `autoUpdate` | `true` | 启动时数据缺失或超过间隔自动下载 |
| `updateIntervalHours` | `24` | 数据自动更新间隔（小时） |
| `proxyEnabled` | `false` | 下载数据是否走本机代理 |
| `proxyHost` / `proxyPort` / `proxyType` | `127.0.0.1` / `7890` / `HTTP` | 代理参数（类型 `HTTP`/`SOCKS`） |

## 5. 命令

**`/ipaccess`**（别名 `ip准入`、`机房拦截`、`ipaccessguard`；权限 `wayzer.admin.ipAccessGuard`，默认 `@admin`；
控制台拥有全部权限）：

| 子命令 | 说明 |
| --- | --- |
| `status`（默认） | 启用/策略/数据加载状态、四类段数、开关、白名单数、加载/更新时间、本次启用以来拒绝/log 计数、数据目录与文件状态 |
| `check <ip>` | 查某 IP 的白名单与判定结果 |
| `reload` | 重新读取数据文件与白名单 |
| `update [类别]` | 后台下载并更新数据（类别：`dc`/`vpn`/`tor`/`cf` 或 `all`） |
| `mode log\|reject` | 运行期切换策略（重启后回到配置值） |
| `on` / `off` | 运行期启用/关闭（重启后回到配置值） |
| `allow <ip\|cidr> [备注]` | 加入白名单（IPv4/前缀 0–32） |
| `deny <ip\|cidr>` | 移出白名单 |
| `whitelist` | 列出白名单 |

## 6. 白名单

- 存在 `MdtSettings` 键 `security.ipAccess.whitelist`，每行 `ip或CIDR|备注`。
- 白名单**优先于判定**，用于误判兜底（例如某运营商段被 X4BNet 误标为机房）。
- 增删内存立即生效，落库在 `Dispatchers.IO` 异步完成；冷启动时若数据库尚未就绪会自动重试加载。

## 7. 数据更新与镜像

- 默认先走 jsDelivr 镜像（国内通常可达），失败回退 GitHub raw；Tor 走 GitHub raw，失败回退 dan.me.uk。
- 下载后按“可解析行数”做基本校验（数据量低于阈值视为异常，放弃该文件并保留旧数据），再原子替换。
- 手动更新：`/ipaccess update`；离线部署可把四份文件直接放到 `config/scripts/data/ipaccess/` 后 `/ipaccess reload`。
- 代理下载：把 `proxyEnabled=true` 并按本机 Clash/V2Ray 端口配置 `proxyHost/Port/Type`。

## 8. 验证记录（2026-12-03，开发服 `mdtserver-test`）

- **冷启动**：`共找到173脚本,加载成功169,启用成功164,出错0`；`scriptdiag count` = `共173 加载169 启用164 失败0`；
  `sa listFailed` 无输出（0 条）。
- **脚本状态**：`scriptdiag state wayzer/security/ipAccessGuard` = `Enabled failReason=无`。
- **数据加载**：`机房=34109 段，VPN=7064 段，Tor=649 段，Cloudflare=14 段`。
- **分类抽样**（`/ipaccess check`）：

  | IP | 期望 | 实际 |
  | --- | --- | --- |
  | `8.8.8.8`（Google） | 机房 | 机房/数据中心 ✅ |
  | `47.96.0.1`（阿里云） | 机房 | 机房/数据中心 ✅ |
  | `45.32.0.1`（Vultr） | 机房 | 机房/数据中心 ✅ |
  | `3.5.140.2` / `34.64.0.1` / `20.0.0.1`（AWS/GCP/Azure） | 机房 | 机房/数据中心 ✅ |
  | `162.158.0.1`（Cloudflare） | 云厂商 | Cloudflare 云网络 ✅ |
  | `2.29.201.23`（Tor 出口） | 命中 | 命中（该 IP 同时在机房表，标签显示机房）✅ |
  | `123.246.110.231` / `183.192.135.240` / `120.244.63.51`（国内家宽/移动，来自历史日志） | 放行 | 不拦截 ✅ |

- **白名单**：`allow 203.0.113.0/24` → 内存命中 → `reload` 后仍为 1 条（证明已落库）→ `deny` 清理为 0。
- **注释安全**：新脚本无任何块注释（`/*` 出现 0 次），不存在 KDoc 嵌套截断风险。

## 9. 未验证项 / 风险

1. **实机连接拒绝未跑通**：本次验证没有真实客户端，`ConnectAsyncEvent → reject → con.kick` 的最终玩家侧表现
   未实测；该链路与 `securityGuard` 的 IP 封禁共用同一 API，风险较低，但上线后需用一个机房/VPN 出口实连确认。
2. **加速器覆盖未验证**：X4BNet 机房表基于 ASN 分类；国内加速器若租用运营商 IDC 段（非独立 ASN），可能不被识别。
   建议上线初期先用 `mode log` 观察一周，确认真实玩家中机房命中的实际比例。
3. **住宅代理 / 家宽 VPN**：按需求不覆盖。
4. **IPv6**：当前只判定 IPv4；纯 IPv6 与 `steam:*` 直接放行。
5. **误判兜底依赖白名单**：X4BNet 数据漂移可能导致个别运营商段被误标，需保留 `/ipaccess allow` 快速放行。
6. **数据源可用性**：国内网络访问 jsDelivr/GitHub raw 可能不稳定；失败时沿用旧数据，长期失效需手动更新或配代理。

## 相关文档

- [安全风控](security-guard.md)
- [DOS 黑名单白名单](dos-ip-whitelist.md)
- [帮助菜单](help-menu.md)
- [开发与调试](dev-and-debug.md)
