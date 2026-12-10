# MDT DO 服务器门户 Web（stats-web）

> 门户首页提供服务器状态、趋势图、实时消息和全服公开排行榜，另有 DP/地图投稿及管理员审核后台。后端是独立于游戏服务器的 PowerShell HttpListener 进程，排行榜启用时读取本机 PostgreSQL。
>
> [门户配置、HTTP 接口与运维说明](../docs/web-portal.md)
>
> **开源仓库**：[`QQQW114/ScriptAgent4MindustryExt-mdtdo`](https://github.com/QQQW114/ScriptAgent4MindustryExt-mdtdo) 的 `stats-web/` 目录（public，含全部前端/后端/文档；运行时数据 `web-data/` 不入库；默认管理员凭据只是占位，部署后必须修改）。

## 快速启动

```powershell
cd stats-web

# 最简单：双击 start-web.bat，或命令行启动（默认 http://127.0.0.1:8090/）
.\start-web.ps1
.\start-web.ps1 -Port 8091                                 # 临时换端口

# 公网/局域网访问（两步）：
.\start-web.ps1 -InstallAcl -Port 8090                     # 管理员 PowerShell 执行一次，注册 URL 保留
.\start-web.ps1 -Bind 0.0.0.0 -Port 8090                   # 再普通权限启动 + 防火墙放行端口

# 生成管理员密码哈希（填 web-config.json 的 admin.passwordHash，并清空 admin.password）：
.\start-web.ps1 -GenPasswordHash "你的新密码"
```

在运行窗口按 `Ctrl+C` 停止。门户支持 Windows PowerShell 5.1 或 PowerShell 7，Npgsql 和依赖 DLL 随 `libs/` 分发。

## 默认配置与安全（部署前必读）

- **主配置**：`web-config.json`（监听地址/端口、管理员账号密码、上传限制、DP/地图目录、热重载开关等；相对路径以本目录为基准，改完重启生效）；
  `logs`、`bandwidth`、`events` 和 `pg` 缺失时使用默认值。升级时保留部署机的 `web-config.json`。
  `web-config.ps1` 仅用于**旧部署自动迁移**：没有 `web-config.json` 时启动会读取它的 `$WebBind/$WebPort/$WebStatsJson`
  自动生成 `web-config.json`，并把旧文件改名 `web-config.ps1.bak-<时间>` 备份（幂等；失败回退旧配置启动）。
- **公开排行榜**默认关闭。启用前用数据库管理员在游戏库执行 `server/leaderboards.sql`，为 `web_readonly` 设置 SCRAM 密码和本机登录规则，再填写本机 `web-config.json` 的 `pg` 段并重启。SQL 会收回当前库 `PUBLIC` 的默认临时表权限。 [启用步骤和配置字段](../docs/web-portal.md#23-启用本机-postgresql-公开排行榜)
- **默认管理员：`admin / ChangeMe_123456` —— 部署后第一件事就是修改它！** 启动横幅会持续红色警告；
  推荐改用 `admin.passwordHash`（见上面的 `-GenPasswordHash`）。
- `admin.passwordHash` 优先于明文 `admin.password`；**部署后请把 `admin.password` 置空**，只保留哈希。
  早期版本还有一个 `session.secret` 配置项，现已删除（它从未参与任何签名，留着只会让人误以为有保护）。
- 默认只监听 `127.0.0.1`，避免无意暴露；公网访问注意先改密码，必要时用反代 HTTPS。
- `web-data/` 是运行数据（提交记录/暂存文件/审计与运行日志），**已在 `.gitignore` 中忽略、分发时不要打包**。

## 功能一览

- **页面**：`/` 门户首页（欢迎页 + 服务器状态卡 + 折线图 + 实时消息事件流 + 公开排行榜）、`/upload.html` 公开投稿、
  `/admin.html` 管理员登录与审核后台；全部本地静态资源，无外网 CDN。
- **每日一言**：首页欢迎区显示随机句子，**45 秒自动轮换、点击换一条**；内置本地语料
  `assets/data/quotes.json`（**1484 条**，六类：游戏 / 文学 / 诗词 / 哲学 / 影视 / 动画，来源
  [hitokoto-osc/sentences-bundle](https://github.com/hitokoto-osc/sentences-bundle) 开源句子库），离线可用；
  浏览器能联网时会低频率（≥10 分钟）尝试从一言 API 取一条新句，失败静默降级到本地，不影响页面。
  轮换间隔与联网开关见 `assets/js/site-config.js` 的 `quote.rotateSeconds` / `quote.remoteEnabled`。
- **投稿与审核**：DP / 服务器地图投稿；DP 单文件 **≤30MB**、地图 **≤10MB**（扩展名 + 文件头双重校验）；**每种类型待审队列上限 10**
  （满返回 `QUEUE_FULL`）；**管理员审核通过后**才落盘到服务器目录——DP → `mdtserver\config\scripts\external-cp\`，
  地图 → `mdtserver\config\maps\`（通过后自动调用游戏控制台 `maps` 刷新服务器地图列表，免重启）；
  支持「更新现有 DP/地图」的替换语义、拒绝留原因、移除现有 DP/地图。
- **管理员**：配置文件决定账号密码；同一账号允许**多 IP/多会话**同时登录；会话 Bearer 校验。
- **游戏内事件流**：读取游戏侧 `wayzer/ext/liveEventFeed.kts` 写入的
  `mdtserver\config\stats\live-events.jsonl`（聊天/加入离开/投票/换图/系统事件，保留 Mindustry 颜色标记原文；
  文件不存在时接口返回空列表）；**历史消息抽屉**（第二期）可跨「当前 + 12 份旋转历史」按 1h/6h/今天/全部 + 类型/关键词
  筛选并分页（`/api/events/history`）。
- **服务器日志（第二期）**：管理后台「服务器日志」面板——文件列表 / 尾部预览 / 直链下载；**默认需管理员登录**
  （Bearer 或 `?token=` 直链），同时下载 **2** 个为上限、每 IP **5 次/5 分钟**、单文件 **50MB** 上限
  （超出分别返回 `429 BUSY` / `429 RATE_LIMITED` / `413`）。**日志含玩家 IP/聊天等敏感信息，下载 token 会出现在 URL，勿复制分享。**
- **上行带宽（第二期）**：首页「上行带宽（最近 5 分钟平均）」卡 + sparkline——宿主机网卡发送字节差分（单位 **B/s**），
  是**宿主机网卡总上行**（含游戏服/Web/系统流量），**游戏服与 Web 不同机时无意义**；采样失败自动降级不影响其它功能。
- **控制台桥 = 可选增强（第二期明确）**：生产不开 6859 调试端口是常态；控制台不可达时审核/删除仍成功（文件已落盘，
  游戏服重启或手动 `/externalcp load`/`maps` 后生效），后台以中性「可选/未开启」展示，**不报错**。
- **玩家名显示（第二期）**：前端显示上限放宽到 **512**（上游 `maxPlayerChars` 256 的 2 倍），残缺颜色标记自动收尾，
  长名换行 + 悬停/点击查看详情。
- **状态统计**：`/api/status` 规范化输出 + 兼容旧入口 `/server-status.json`；数据源仍是
  `wayzer/ext/serverStats.kts` 输出的 `mdtserver\config\stats\server-status.json`（口径见
  [`../docs/server-status-stats.md`](../docs/server-status-stats.md)）。
- **全服公开排行榜**可切换当前 MDC、游玩时长、成就、发帖和获赞。`/api/public/leaderboards` 使用 `web_readonly` 查询脱敏视图，按分类缓存 30 秒。关闭榜单或 PostgreSQL 暂不可用时，首页显示榜单暂不可用，实时状态和消息流照常加载。
- **DP 语义**：外部 CP/数据资产包格式与热重载机制见 [`../docs/v159-data-assets-hot-reload.md`](../docs/v159-data-assets-hot-reload.md)。
- 改动前端资源后更新引用处的 `?v=` 版本号。

## 文件说明

| 文件/目录 | 说明 |
| --- | --- |
| `index.html` | 门户首页（欢迎页 + 状态 + 图表 + 实时事件流 + 公开排行榜） |
| `upload.html` | 公开上传页（DP / 地图投稿） |
| `admin.html` | 管理员登录 + 审核后台 |
| `assets/` | 前端 css/js/mock 资源（纯本地、无构建）；`assets/data/quotes.json` 为每日一言本地语料 |
| `server/` | HTTP 后端、排行榜查询 `portal-db.ps1` 和只读视图部署脚本 `leaderboards.sql` |
| `libs/` | Npgsql 和所需的运行时 DLL |
| `start-web.ps1` / `start-web.bat` | 启动入口（bat 双击，参数透传） |
| `web-config.json` | ★ 主配置（含默认管理员凭据，务必修改） |
| `web-config.ps1` | 旧版配置兜底（仅在没有 web-config.json 时生效） |
| `web-data/` | 运行数据目录（自动创建、不入库、不打包） |

## 分发 / 复制到其它机器

- `updater/update-web.bat` 镜像门户代码和 `libs/`，保留部署机的 `web-config.json`、`web-config.ps1` 和 `web-data/`。
- 手工部署时，将以下内容复制到目标机器的同一目录。

  ```
  stats-web\
  ├─ index.html  upload.html  admin.html
  ├─ assets\                 （整个目录）
  ├─ libs\                   （整个目录）
  ├─ server\                 （整个目录）
  └─ start-web.ps1  start-web.bat
  ```

  配置在部署机创建或更新。打包时排除配置和 `web-data/`，以免分发管理员及数据库凭据。
- 在仓库根目录执行以下 PowerShell 命令打包。解压后的顶层目录是 `stats-web/`。

  ```powershell
  # 1) 暂存分发文件（robocopy 退出码 1 表示已复制）
  $stage = Join-Path $env:TEMP 'stats-web-pkg'
  Remove-Item $stage -Recurse -Force -ErrorAction SilentlyContinue
  robocopy .\stats-web (Join-Path $stage 'stats-web') /E /XD web-data /XF 'web-config.*' /NFL /NDL /NJH /NJS /NP | Out-Null
  # 2) 打包（传 staging 目录的绝对路径，压缩包内顶层为 stats-web\）
  Compress-Archive -Force -DestinationPath .\stats-web-portal.zip -Path (Join-Path $stage 'stats-web')
  # 3) 清理暂存
  Remove-Item $stage -Recurse -Force
  ```

  等价替代（.NET，`$stage` 同上，压缩包内顶层同样为 `stats-web\`）：

  ```powershell
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  [System.IO.Compression.ZipFile]::CreateFromDirectory(
    (Join-Path $stage 'stats-web'), (Join-Path (Get-Location) 'stats-web-portal.zip'),
    [System.IO.Compression.CompressionLevel]::Optimal, $true)
  ```

- 到目标机器把压缩包解压到部署目录（压缩包顶层即 `stats-web\`），先配置本机 `web-config.json`（管理员密码、监听地址/端口、
  DP/地图/统计/事件文件路径），再双击 `start-web.bat`。路径默认按 `stats-web` 相对 `mdtserver` 同级目录组织
  （如与默认不同请改 `statsJson`/`eventsJsonl`/`dirs.*`）。
- 旧部署只有 `web-config.ps1` 时，保留该文件。首次启动会迁移生成 `web-config.json`，将旧文件改名为 `.bak-<时间>`，并记录 `[升级]` 日志。 [配置说明](../docs/web-portal.md#2-启动公网部署与配置)

## 与游戏服务器的关系

- Web 是**独立进程**，可随时启动/停止，不占用游戏主线程，也不要求游戏在线（离线时显示最后数据/空事件）；
- `serverStats.kts` 定时写 `server-status.json`，`liveEventFeed.kts` 批量追加 `live-events.jsonl`。状态卡、图表和实时消息读取这两个文件，公开排行榜查询 PostgreSQL 的脱敏视图。日志面板读取白名单日志文件，带宽卡读取宿主机网卡计数器。
- 审核通过后的可选游戏侧动作通过**控制台 Socket（127.0.0.1:6859，需 `server.properties` 的 `socketInput=true`）**发送：
  DP 热重载 `externalcp load <文件名>`（默认关闭，后台勾选或配置开启）、地图列表刷新 `maps`（默认开启）；
  命令为异步、尽力而为，失败只记录到 `web-data/console-actions.log`，不影响审核结果。**控制台是可选增强：不开端口属正常状态。**

## 常见问题

| 现象 | 处理 |
| --- | --- |
| 启动报监听失败 / conflicts with an existing registration | 端口被占用（`netstat -ano | findstr :8090`）或 0.0.0.0 未执行 `-InstallAcl` |
| `/api/status` 返回 `available:false` | 游戏服未运行或 `serverStats.kts` 未输出；游戏内 `/serverstats status` 检查 |
| `/api/events` 为空 / `available:false` | `liveEventFeed.kts` 未加载或还没产生事件；控制台 `scriptdiag state wayzer/ext/liveEventFeed` |
| 公开排行榜暂不可用 | 检查本机 `pg` 配置、`libs/`、数据库登录规则和 `v_public_leaderboards` 视图 |
| 审核通过地图后服务器 `/maps` 看不到 | 检查地图目录配置、`console.enabled`、6859 是否监听；看 `web-data/console-actions.log`；也可游戏内手动 `/maps` |
| 管理员登录失败 | `admin.password` 与 `admin.passwordHash` 只保留一个（hash 非空时优先）；改完需重启 Web |
| `/api/logs` 返回 401 | 日志默认需管理员登录：先登录拿 token，列表/下载用 `Authorization: Bearer`；浏览器直链可拼 `?token=<token>` |
| 日志下载 429 BUSY / RATE_LIMITED / 413 | 分别为并发下载达上限（默认 2）、同一 IP 过频（默认 5 次/5 分钟）、单文件超 50MB；按 `Retry-After` 等待或改 `logs.*` 配置 |
| `/api/health.console.reachable=false` | **正常现象**：控制台是可选增强，生产通常不开调试端口；不影响审核/删除，文件落盘后游戏服重启/手动操作生效 |
| `/api/status.data.net.available=false` | 宿主机网卡采样失败（网卡名/计数器不可用）；可设 `bandwidth.interface` 指定网卡或 `bandwidth.enabled=false`，不影响其它功能 |
| 后端脚本中文乱码/语法错误 | 维护者注意：`.ps1` 必须保存为 **UTF-8 with BOM**（Windows PowerShell 5.1 要求） |

更多（API 契约、错误码、完整配置字段、安全措施、自测记录、已知限制）见 **[`../docs/web-portal.md`](../docs/web-portal.md)**。
