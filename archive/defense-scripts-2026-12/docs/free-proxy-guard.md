# 免费代理 IP 封禁（握手拒绝）

> 实现文件：`scripts/wayzer/security/freeProxyGuard.kts`
> 游戏内入口：`/proxyguard`（别名 `代理封禁`、`免费代理`、`fpguard`、`freeproxy`）
> 权限：`wayzer.admin.freeProxyGuard`，默认 `@admin`；控制台拥有全部权限。

## 1. 背景与目标

免费代理列表每天都有大量公开 IP。用这些 IP 接入服务器可以绕过按玩家/账号的封禁，
也会被用来批量注册、刷连接与规避风控。

本功能按固定周期从公开免费代理列表拉取 IP，在**连接握手阶段直接拒绝**；每次刷新成功后
整体替换名单，旧 IP 自动放行、新 IP 自动生效，不写入服务器永久封禁表。

## 2. 与既有风控的分工

| 功能 | 判定对象 | 数据 | 生效方式 |
| --- | --- | --- | --- |
| `ipAccessGuard.kts` | 机房/VPN/Tor/Cloudflare **CIDR 网段** | X4BNet 等公开段表 | 握手 `reject` |
| `securityGuard.kts` | 单个 IP（手动/自动风控） | 管理员操作与行为风控 | 握手 `reject` + 封禁记录 |
| `ipRangeBan.kts` | 手动 CIDR 网段 | 管理员指令/配置 | 握手 `reject` + 在线踢出 |
| `freeProxyGuard.kts` | 免费代理列表里的**具体 IP** | 公开免费代理列表 | 握手 `reject`，名单每日整体轮换 |

四者互不写入对方的名单；本功能只维护自己的 `scripts/data/freeproxy/active.txt`。

## 3. 数据源

默认启用全部来源，可用配置 `sources` 删减。纯文本来源优先走 jsDelivr CDN，失败回退 GitHub raw。

| id | 名称 | 格式 | 地址示例 |
| --- | --- | --- | --- |
| `proxifly` | Proxifly | 纯文本 `协议://ip:port` | `https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/all/data.txt` |
| `proxyscrape` | ProxyScrape | 纯文本 `协议://ip:port` | `https://cdn.jsdelivr.net/gh/proxyscrape/free-proxy-list@main/proxies/all/data.txt`；另含官方 v4 API 兜底 |
| `monosans-http` | monosans HTTP | 纯文本 `ip:port` | `https://cdn.jsdelivr.net/gh/monosans/proxy-list@main/proxies/http.txt` |
| `monosans-socks4` | monosans SOCKS4 | 纯文本 `ip:port` | `.../proxies/socks4.txt` |
| `monosans-socks5` | monosans SOCKS5 | 纯文本 `ip:port` | `.../proxies/socks5.txt` |
| `thespeedx-http` | TheSpeedX HTTP | 纯文本 `ip:port` | `https://cdn.jsdelivr.net/gh/TheSpeedX/PROXY-List@master/http.txt` |
| `thespeedx-socks4` | TheSpeedX SOCKS4 | 纯文本 `ip:port` | `.../socks4.txt` |
| `thespeedx-socks5` | TheSpeedX SOCKS5 | 纯文本 `ip:port` | `.../socks5.txt` |
| `shiftytr-http` | ShiftyTR HTTP | 纯文本 `ip:port` | `https://cdn.jsdelivr.net/gh/ShiftyTR/Proxy-List@master/http.txt` |
| `shiftytr-socks4` | ShiftyTR SOCKS4 | 纯文本 `ip:port` | `.../socks4.txt` |
| `shiftytr-socks5` | ShiftyTR SOCKS5 | 纯文本 `ip:port` | `.../socks5.txt` |
| `clarketm` | clarketm | 纯文本 `ip:port` | `https://cdn.jsdelivr.net/gh/clarketm/proxy-list@master/proxy-list-raw.txt` |
| `hookzof-socks5` | hookzof SOCKS5 | 纯文本 `ip:port` | `https://cdn.jsdelivr.net/gh/hookzof/socks5_list@master/proxy.txt` |
| `proxylistdownload-http` | proxy-list.download HTTP | 纯文本 `ip:port` | `https://www.proxy-list.download/api/v1/get?type=http` |
| `proxylistdownload-socks4` | proxy-list.download SOCKS4 | 纯文本 `ip:port` | `...?type=socks4` |
| `proxylistdownload-socks5` | proxy-list.download SOCKS5 | 纯文本 `ip:port` | `...?type=socks5` |
| `geonode` | Geonode | JSON（按 `ip` 字段提取，分页 500/页） | `https://proxylist.geonode.com/api/proxy-list?limit=500&page=N&sort_by=lastChecked&sort_type=desc` |
| `proxydb` | ProxyDB | HTML 表格（按代理详情链接提取，http/https/socks5 分协议翻页） | `https://proxydb.net/?protocol=http&offset=N` |
| `freeproxylist` | free-proxy-list.net | HTML 表格（按 `<td>` IP 列提取） | `https://free-proxy-list.net/` |

未纳入的站点：

- `spys.one`：端口由页面脚本混淆生成，纯文本解析不可靠；
- `openproxy.space`：页面由脚本渲染，纯文本抓取不稳定；不纳入；
- `proxifly.dev` / `api.proxyscrape.com` 的实时 API：分别由 Proxifly GitHub 镜像与
  ProxyScrape 镜像/官方 API 兜底覆盖。

## 4. 工作方式

1. `onEnable` 在 `Dispatchers.IO` 读取本地名单（存在时立即恢复），再按
   `refreshHours` 计算下次到期时间。
2. 到期后按 `sources` 顺序抓取各来源，单个来源内部按地址列表回退；
   解析出 IPv4、校验并去重。
3. 合并所有来源的 IP（按 IP 去重），若总数低于 `minTotalIps` 则**放弃本次更新**，
   沿用上一份名单并告警；否则原子写入数据文件并一次性替换内存快照。
4. 握手阶段 `listenTo<ConnectAsyncEvent>` 只查内存 `HashSet`：
   命中且模式为 `reject` 时 `reject()`，玩家在“连接中”界面被踢；`log` 模式只记录。
5. 刷新失败或部分来源失败不会清空名单；全部来源失败时保留上一份并记录告警，
   下一次按重试间隔（`min(刷新间隔, 30 分钟)`，不小于 5 分钟）再试。

## 5. 配置项

SA 配置键全名 = `wayzer.security.freeProxyGuard.<键名>`（`sa config get/set` 查看修改，下一轮加载生效）：

| 键名 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 总开关（运行期 `/proxyguard on/off` 可临时切换，重启后回到配置值） |
| `mode` | `reject` | `reject`=拒绝入服；`log`=只记录不拦截 |
| `refreshHours` | `24` | 刷新间隔（小时，1~720） |
| `sources` | 全部内置来源 | 逗号分隔的来源 id；填错或为空时回退为全部来源 |
| `maxIps` | `60000` | 合并后的 IP 上限，超出时随机截断并告警 |
| `minTotalIps` | `200` | 本次有效 IP 少于该值则放弃更新，保留上一份名单 |
| `minSourceIps` | `20` | 单个来源有效 IP 少于该值则视为该源异常并跳过 |
| `ignoreLocalIp` | `true` | 忽略本地/内网/`steam:*` 地址 |
| `logHits` | `true` | 拒绝时写日志（同一 IP 60 秒内只记一次） |
| `playerMessage` | `检测到代理网络，无法进入服务器。如为误判请联系管理员。` | 玩家侧拒绝文本 |
| `proxyEnabled` | `false` | 下载名单是否走本机代理 |
| `proxyHost` / `proxyPort` / `proxyType` | `127.0.0.1` / `7890` / `HTTP` | 代理参数，类型 `HTTP` 或 `SOCKS` |

## 6. 命令

**`/proxyguard`**（权限 `wayzer.admin.freeProxyGuard`，默认 `@admin`）：

| 子命令 | 说明 |
| --- | --- |
| `status`（默认） | 启用/模式/当前名单数量/刷新间隔/下次刷新/上次结果/各来源计数/命中计数/数据文件 |
| `refresh` | 立即后台刷新，完成后私聊发起者（控制台写日志） |
| `list [页码]` | 分页查看当前名单（每页 20 条） |
| `check <ip>` | 查询某 IP 是否在当前名单中 |
| `reload` | 从磁盘重新加载名单（不重新下载；刷新进行中会被拒绝） |
| `mode log\|reject` | 运行期切换策略（重启后回到配置值） |
| `on` / `off` | 运行期启用/关闭（重启后回到配置值） |

## 7. 数据文件

- 路径：`config/scripts/data/freeproxy/active.txt`（**不入库、不提交仓库**）。
- 格式：

```text
# freeproxy-v1
# updated=1730000000000
# sources=proxifly:11720,proxyscrape:974
1.2.3.4
5.6.7.8
```

- 首行版本标记、`# updated=` 毫秒时间戳、`# sources=` 各来源计数；其余每行一个 IPv4。
- 写入使用临时文件 + `Files.move(REPLACE_EXISTING)` 原子替换，读取失败不会覆盖旧文件。
- 停用或卸载脚本会中止进行中的刷新（不写盘），并清空内存名单；再次启用时从磁盘重新加载。

## 8. 边界与风险

1. **只处理 IPv4**：纯 IPv6 与 `steam:*` 地址不参与判定。
2. **名单来自公开免费代理**：可能包含住宅/CGNAT 地址，存在误伤正常玩家的可能；
   本功能按需求**不提供白名单或单 IP 放行**，误伤时用 `/proxyguard off` 临时停用。
3. **每日整体轮换**：旧 IP 在下一次刷新成功后才放行；刷新失败会继续沿用旧名单。
4. **不写永久封禁表**：不与 `/security` 的 IP 封禁记录、`/banips` 列表混用；
   停用本功能或删除数据文件即可整体解除。
5. **来源可用性**：国内网络访问 jsDelivr 通常可达；GitHub raw 可能不稳定，脚本已做回退。
   个别 HTML 站点（ProxyDB、free-proxy-list.net）可能被 Cloudflare 拦截，失败时只影响该来源。
6. **规模**：全部来源去重后可能有数万 IP，内存占用与握手查找开销都很低；
   超过 `maxIps` 会随机截断。

## 相关文档

- [IP 准入风控](ip-access-guard.md)
- [安全风控](security-guard.md)
- [IP 段封禁](ip-range-ban.md)
- [开发与调试](dev-and-debug.md)
