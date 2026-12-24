# 本地开发、调试与排障手册

> 面向所有 Windows 与 macOS 维护者及协作 Agent。
> 核心原则：**统一主入口为跨平台 `python tools/mdt-dev.py`（覆盖 `context` / `doctor` / `setup` / `check` / `verify` / `smoke-biz` 等全流程）；`tools/mdt-dev.ps1` 定位为 Windows 后端与专属任务入口（`smoke-web` / `smoke-email` / `menu-preview` 抓包，并对 `context` / `doctor` / `setup` / `smoke-biz` 提供薄转发）。所有检查、冷启动、热重载与控制台交互均通过统一入口完成，不要手写临时启动脚本或粗暴杀全机 Java 进程。**

---

## 1. 跨平台环境准备与依赖清单

### 1.1 运行依赖清单（Windows 与 macOS）

| 依赖项 | Windows | macOS | 用途与来源 |
|---|---|---|---|
| **Java 21+** | 必装（`java` 在 `PATH` 或在 `server.properties` 指定） | 必装（`java` 在 `PATH` 或在 `server.properties` 指定） | 运行 MindustryX 服务端与 ScriptAgent 编译 |
| **MindustryX 服务端 JAR** | 放入隔离测试服根目录（如 `server-*.jar`，生产基线 B513） | 同左 | 服务端核心，启动器自动探测最新 `server-*.jar` 或由 `serverJar` 指定 |
| **ScriptAgent 3.4.0 JAR** | 放入测试服 `config/mods/ScriptAgent4MindustryExt-3.4.0-allInOne.jar` | 同左 | 插件加载与编译引擎（维护者竞态修复构建） |
| **服务端 `libs/` 依赖目录** | 测试服根目录 `libs/`（可用目录联接只读共享） | 测试服根目录 `libs/`（可用符号链接只读共享） | H2 / Exposed / 驱动等运行时库，避免冷启动重复联网拉取 |
| **Python 3（标准库）** | 推荐（运行 `tools/mdt-dev.py` 与 `tools/subserver-diff.py`） | 必装（`python3` 运行 `tools/mdt-dev.py` 与 `tools/subserver-diff.py`） | 跨平台静态检查、冷启动验收、环境自检与旧分支迁移核对工具 |
| **PowerShell 5.1 / `pwsh`** | 必装（运行 `tools/mdt-dev.ps1` 及 Windows 专属冒烟） | 不需要（纯 Python 入口不依赖 `pwsh`） | Windows 主入口、Web 门户与邮件服务冒烟 |
| **Node.js 22+** | 可选（改菜单时必装） | 可选（改菜单时必装） | `tools/menu-preview/` 菜单可视化渲染与自动体检 |

### 1.2 平台能力对照（生产目标仍为 Windows）

| 能力类别 | 涵盖范围 | Windows | macOS / Linux |
|---|---|---|---|
| **跨平台核心开发与验收** | `context`、`doctor`、`setup`、`check`、`env-check`、`status`、`start`、`stop`、`cmd`、`reload`、`verify`、`smoke-biz`、`logs`、`menu-preview` | 支持（`mdt-dev.py` 主入口；`mdt-dev.ps1` 为 Windows 后端/薄转发） | 支持（`mdt-dev.py` + `start-server.sh`） |
| **数据库路径标注** | 正式冷启动验收优先使用独立 PostgreSQL 测试库（配置检测仅用于预检）；无法运行 PostgreSQL 时可显式 `--allow-h2-fallback` 降级执行 H2 冷启动验收 | 支持 | 支持 |
| **Windows 专属能力** | `smoke-web`（`stats-web/server/*.ps1` HttpListener）、`smoke-email`（仅主服 `email-service/server.ps1` HttpListener）、`updater/*.ps1` 自动更新器、`wayzer/reGrief/trafficMonitor.kts`（依赖 Windows `netstat -e` 网卡采样） | 支持 | 不支持（摘要明确标注为未覆盖的 Windows 专属项） |

> 验收口径红线：未在对应平台或数据库上实测的项目，摘要 JSON 与交付说明必须诚实标出未测项（例如 Windows 下运行会标注未在 macOS 实测，H2 降级冷启动必须标注未测 PostgreSQL 且不能覆盖 PostgreSQL 验收，非 B513 JAR 会标注未测 B513 基线）。

### 1.3 干净克隆准备步骤

#### 情况 A：本机主开发工作区（`server/mdtdo/`，Windows）
目录已自带 `mdtserver/`、`stats-web/`、`email-service/`、`updater/` 与 `tools/`，**零配置直接使用**：

```powershell
cd server\mdtdo
python tools\mdt-dev.py context
```

#### 情况 B：独立克隆开源仓库（Windows 或 macOS）
1. **一键获取项目上下文与环境诊断**：
   - 运行 `python tools/mdt-dev.py context`（或 `--json`）秒级获取当前分支、远端对齐、并行任务、测试服占用与提醒；
   - 运行 `python tools/mdt-dev.py doctor`（或 `--json`）查看能力可用性以及缺失外部包（`server-2026.11.28.B513.jar`、`ScriptAgent4MindustryExt-3.4.0-allInOne.jar`、`libs/`）的精确文件名与放置路径；
   - 无服务端环境可直接运行静态预检：`python tools/mdt-dev.py check`。
2. **幂等初始化独立隔离测试服（推荐用 `setup`）**（放在仓库外，绝不放在 `.git` 源码树内，也不复制真实生产凭据或生产 `config/scripts/data/`）：
   - 运行一键初始化命令（自动创建目录骨架、复制 `tools/server-launchers/start-server.ps1` 与 `start-server.sh`、按 `server.properties.example` 生成 `server.properties` 并强制 `socketInput=true` / `socketInputAddress=127.0.0.1`、写出已 `.gitignore` 的 `tools/dev-local.json` 并自动调用 `doctor`）：
     ```bash
     python tools/mdt-dev.py setup --server-dir /path/to/isolated-mdtserver \
       --server-jar /path/to/server-2026.11.28.B513.jar \
       --sa-jar /path/to/ScriptAgent4MindustryExt-3.4.0-allInOne.jar \
       --libs-dir /path/to/libs --game-port 6567 --socket-port 6859 --server-role main --non-interactive
     ```
     - Windows 下 `--libs-dir` 默认通过 Junction 只读共享（macOS/Linux 使用 symlink）；未提供运行包时不会崩溃，而是建好骨架并精确列出仍缺失的包名与目标路径；
     - 主服与分服分别使用独立隔离测试目录、账号、数据库和运行配置；为分服另建隔离测试服并使用 `--server-role sub`，在各自的 `server.properties` 明确保存对应角色。`setup` 仅在新建时写入角色，已有文件不被此参数覆盖。启动器校验角色并传递给脚本，不可通过热重载改变；缺省保持主服强验证，错误值拒绝启动。也可手动复制 `tools/dev-local.example.json` 为 `tools/dev-local.json` 并配置 `serverDir` / `socketPort` / `gamePort`。
   - 运行冷启动验收与轻量业务回归：
     - 冷启动验收：`python tools/mdt-dev.py verify --mode cold --sync-to-server --server-dir <独立主服测试目录> --server-role main`；分服在自己的目录用 `--server-role sub`。涉及核心库改动须清缓存。
     - 轻量业务接线回归：`python tools/mdt-dev.py smoke-biz --mode main --server-role main --auto-start`（分服使用 `--mode sub --server-role sub`，并指定对应的 `--server-dir`；旧 `subserver` 为兼容模式名）。两者应分别指向角色匹配的独立测试服。双目录 PostgreSQL 冷启整合预检只比较两份 `coreLibrary/DBConnector` 显式单主机 JDBC 目标（主机、端口、库名），不报告连接信息；相同或无法辨认时拒绝。不同配置不等于不同实际库，代理或域名别名、真实数据隔离和重启持久化仍须另行实证，不能用目录、缓存或配置比较替代。
   - 注意：修改 `tools/dev-local.json` 的 `gamePort` / `socketPort` 仅改变探测端口，不会自动修改 `server.properties` 的实际监听端口（不一致时 `doctor` 与启停检查会明确预警）。
3. **AI Agent 菜单可视化预览（`menu-preview`）**：零外部依赖、克隆即用（无官方 Mindustry 资产时自动启用内置倒角按钮 + SVG 图标降级模式；如需升级为官方资产，运行 `node tools/menu-preview/sync-assets.mjs --download` 或配置 `mindustryAssetsDir`），详见 [../tools/menu-preview/README.md](../tools/menu-preview/README.md)。

---

## 2. 统一调试 CLI 速查（主入口 `tools/mdt-dev.py`，Windows 后端 `tools/mdt-dev.ps1`）

`tools/mdt-dev.py` 为跨平台统一主入口，`tools/mdt-dev.ps1` 为 Windows 后端与专属任务入口（对 `context`/`doctor`/`setup`/`smoke-biz` 薄转发至 Python）。两套入口共享完全一致的锁文件（`<ServerDir>/.mdt-dev-lock.json`）、旧服无锁占用拦截、PID 记录（`<ServerDir>/.mdt-dev-server.pid`）、三项冷启动硬证据门禁、受管脚本一致性证明（`scriptsVerification`）与验收摘要 JSON（`schemaVersion: 1`）：

| 命令（`mdt-dev.py` 主入口 / `mdt-dev.ps1` 等价） | 适用场景 | 行为与验收标准 |
|---|---|---|
| `context [--json]` | **接手任务第一步**：秒级获取确定性项目上下文 | 离线汇总项目布局、当前分支与远端对齐、OS/Java/JAR/SA/DB、工作树改动数、并行任务（已标记 + 未登记但含独立提交工作树）、测试服占用状态、双服角色相关环境信息、可用能力与提醒清单 |
| `doctor [--json]` | 环境诊断与缺失包定位（兼容旧 `env-check`） | 检查 Git/Python/Java/Node/PowerShell、`tools/dev-local.json`、测试服 JAR（区分 B513/B509/缺失）、ScriptAgent、`libs/`、`server.properties` 端口与 `socketInput`、数据库类型与菜单预览资产，精确列出缺失外部包的文件名、基线版本与目标路径 |
| `setup [--server-dir ...] [--server-role main\|sub] [--server-jar ...] [--sa-jar ...] [--libs-dir ...] [--game-port ...] [--socket-port ...] [--non-interactive] [--json]` | 幂等初始化隔离测试服 | 创建隔离目录骨架（绝不覆盖 `config/scripts/data/` 或密钥配置），复制启动器、生成 `server.properties`、复制/链接外部包、写出 `tools/dev-local.json` 并自动执行 `doctor` |
| `check`（`--base-ref` / `--summary-json`） | 每次改完代码或文档的**轻量快速静态预检** | 纯文本/正则/断链扫描：KDoc 嵌套 `/*`、`listen<T>` 误用、`contextScript` ↔ `@file:Depends` 缺失、`.ps1` BOM & 弯引号 / `.bat` ASCII+CRLF / `.sh` UTF-8 LF、文档防退化与路径校验（自动调用 `tools/subserver-diff.py --check-paths`）、敏感文件防泄漏、基线..`HEAD` 与工作区 `.kt` 核心库改动检测。**不编译 Kotlin、不启动服务端，不能替代脚本改动后的 `verify`** |
| `start`（`--clear-cache` / `--force-restart` / `--sync-to-server` / `--startup-timeout-sec` / `--wait-lock-sec`） | 启动后台无头开发服持续调试 | 安全目录校验 + 目录占用锁与无锁旧服拦截 → 核对端口一致性 → 可选镜像与清缓存 → 调用 `start-server.ps1`（Windows）或 `start-server.sh`（macOS/Linux）→ 严格校验本次启动汇总 `出错0` + 可解析 `scriptdiag count` + 确认执行完成的 `sa listFailed` 空 + 计算 `scriptsVerification`；默认超时 180s（清缓存 300s），超时自动抓 `jstack` |
| `stop` | 停止开发服 | 校验目录锁归属与无锁旧服防护（拒绝误杀其他工作树或无锁外部服务端进程）→ 仅按本锁 PID 精准停服 → 释放目录锁并等待端口释放 |
| `status` | 查看本机服务状态 | 输出目录占用锁与无锁占用检测、托管进程 PID、端口状态与一致性预警、在线 `scriptdiag count` / `sa listFailed` |
| `cmd "<指令>"` | 向运行中开发服发送控制台指令 | 严格 UTF-8 无 BOM 原始字节 + `\n` 发送，自动读取回显（例：`cmd "scriptdiag commands externalcp"`） |
| `reload`（`--scripts` / `--scan` / `--sync-to-server`） | 调试纯 `.kts` 脚本快速热重载 | 检测基线..`HEAD` 与工作区 `.kt` 核心库改动（有改动即拒绝）→ 静态体检 → 目录锁与无锁旧服校验 → 逐个 `sa load` 并校验 `Enabled failReason=无`、`scriptdiag count` 与 `sa listFailed` |
| `verify`（`--mode cold\|hot` / `--server-role main\|sub` / `--clear-cache` / `--keep-running` / `--sync-to-server` / `--base-ref` / `--summary-json`） | **提交 PR 前标准一键验收** | 仅执行 1 次静态预检；命中 `.kt` 核心库改动时拒绝 `hot`、`cold` 自动升级为清缓存（超时 300s）；`cold` 强制校验三项硬证据与 `scriptsVerification.scriptsContentMatch == true`（源码不一致直接判 FAIL），通过后默认自动停服并释放目录锁 |
| `smoke-biz [--mode main\|sub] [--server-role main\|sub] [--auto-start] [--with-menu-preview] [--json]` | **轻量业务接线与主分服边界回归** | 通过控制台 Socket 校验 `scriptdiag count` 失败 0、`sa listFailed` 空、核心业务命令注册完整、主分服 `bindemail` / `emailBind` 边界断言及可选个人中心→每日签到菜单导航回归，并明确列出仍需人工/正式库验证项 |
| `logs`（`--type console\|game\|script\|error` / `--tail 80`） | 快速排查最新日志 | 一键读取最新 `console-*.log`、`log-0.txt`、`script-load/current.log` 或 `script-load/last-error.log` |
| `smoke-web` / `smoke-email`（Windows 专属：`mdt-dev.ps1`） | Web 门户 / 邮件服务隔离冒烟 | 在独立临时目录与端口起 PowerShell HttpListener 实例验证契约后自动清理；非 Windows 平台明确拒绝并标注为 Windows 专属 |
| `menu-preview`（`mdt-dev.ps1 menu-preview` 或直接 `node tools/menu-preview/render.mjs`） | 菜单可视化渲染与布局体检 | 虚拟玩家抓包或离线渲染 `.msui`/JSON，输出多视口 PNG、拼图与 `lint.json` 到 `.scratch/menu-preview/` |
| `diff-subserver` / `sync-subserver` | 旧双分支历史迁移兼容 | 统一调用 `tools/subserver-diff.py`；新开发统一候选，不再通过分支同步维护分服 |

角色断言：支持 `--server-role main|sub`（Windows `-ServerRole main|sub`）的命令，参数用于确认目标服务器的本地配置，并非临时切换角色。若期望角色与目标服本地配置不符，工具应直接拒绝；冷启动验收须记录期望与实际启动角色一致。

### 目录占用锁、旧服无锁防护与验收摘要（含 `scriptsVerification`）

- **目标目录安全校验与双层占用防护**：执行同步、清缓存或启停前，两套工具均拒绝 `.git` 源码仓/工作树目录、与源码重叠路径、以及带 `.mdt-prod-lock` / `mdtDevForbid=true` 生产标记的目录。占用锁 `.mdt-dev-lock.json` 与 `.mdt-dev-server.pid` 落盘于目标测试服目录内并采用原子排他创建：
  - **跨工作树/跨工具锁互操作**：当多个工作树指向同一隔离测试服时，无论双方使用 `mdt-dev.py` 还是 `mdt-dev.ps1`，后到方都会在镜像脚本与停服前被直接阻断（返回非零码）；可传入 `--wait-lock-sec` 排队等待；
  - **无锁旧测试服占用拦截**：即使目标目录**不存在** `.mdt-dev-lock.json`（如旧启动器或手动启动的测试服），只要检测到命令行/工作目录指向目标测试服的存活 Java/服务端进程，或 `gamePort`/`socketPort` 已被非本锁进程监听，工具同样会在镜像脚本、清缓存与停服前直接拦截退出非零码，**绝不覆盖脚本、绝不误杀外部进程**；
  - 持锁进程与对应 Java 进程均已退出且无端口占用时，陈旧死锁会在下次操作自动清理。
- **严格冷启动三项硬证据与受管脚本一致性证明（`scriptsVerification`）**：冷启动仅读取本次 `wrapperPid` 写入的 `console-*.log` 与新于启动时间的 `log-0.txt`，必须同时取得 ① 本次启动汇总 `共找到N脚本,加载成功N,启用成功N,出错0` 与 `Server loaded.`、② 可解析的 `scriptdiag count`（`失败0` 且 `根指令注册数>0`）、③ `sa list` 正常且单连接哨兵确认执行完成的 `sa listFailed` 为空。诊断完成后，工具对工作树 `scripts/` 与受测 `<ServerDir>/config/scripts`（排除 `data/`、`external-cp/`、`cache/` 及 `*.ktc`、`*.db`、`*.log`、`.gitkeep`）计算确定性 SHA256，写入 Summary JSON v1 的 `scriptsVerification`（`syncedFromWorktree`、`worktreeScriptsDigest`、`serverScriptsDigest`、`scriptsContentMatch`）；`verify --mode cold` 若发现 `scriptsContentMatch == false`（如独立插件仓忘加 `--sync-to-server`），直接拒绝通过，杜绝拿旧脚本冷启冒充当前候选验收。
- **统一验收摘要 JSON（`schemaVersion: 1`）**：两套工具输出同口径结构，明确记录 `git`（`branch` / `headCommit` / `treeSha` / `dirty`）、`environment`（`os` / `osFamily` / `runtime` / `tool` / `java` / `serverJar` / `scriptAgentJar` / `database` 区分 `H2` 与 `PostgreSQL`）、`platformCapabilities`、`coreLibDiff`、`scriptsVerification`、`metrics`（含 `expectedServerRole`、`observedServerRole`、`serverRoleVerified`）与 `untested`（诚实标注未实测的 OS / JAR 版本 / 数据库）。

### 候选验收

- 在仓库根目录执行 `python tools/mdt-integrate.py plan-verify --base origin/main --candidate HEAD --json`，查看两棵树的差异、必跑项、复用来源或失效原因。旧 `--sub-ref` 只用于历史分支核对；统一源码当前候选须按双服角色分别验收。成功整合后也会输出计划。
- 用 `record-verify --summary-json .scratch/verify.json` 登记可信的本机摘要，须确认测试服已同步受测脚本。记录保存在 Git 共享目录的 `mdt-verify-cache/`。仅复用干净提交、同树、同系统和平台能力、同 Java 主版本、同 JAR、同数据库和运行时的通过项；复用结果还须与实际受测服务器角色一致，主服结果不得代替分服。清缓存冷启可覆盖普通冷启，实际跑过静态检查才覆盖 `check`。
- 规划时用 `--server-dir` 指定主服角色隔离测试服，`--sub-server-dir` 指定独立分服角色隔离测试服，或用 `--env-os`、`--env-java`、`--env-jar`、`--env-agent`、`--env-db`、`--env-runtime` 指定目标环境。默认采用 Python 运行时，Windows 冒烟采用 pwsh。
- 在干净候选工作树执行 `python tools/mdt-integrate.py verify-candidate --base origin/main --execute --server-dir <隔离主服测试服> --sub-server-dir <隔离分服测试服>`，或在整合时加 `--verify --server-dir <隔离主服测试服> --sub-server-dir <隔离分服测试服>`，执行缺失的自动检查并登记通过结果。冷启动会同步脚本。逐项完成 `pendingChecks` 与 `manualChecks`，包括读图和业务核对，分别报告两套角色环境的验收情况，详见 [双服角色与配置规范](mdc-do-sync.md)。

### 主工作区双仓同步（仅本机主维护工作区使用，独立克隆不含同步器）

```powershell
# 查看 6 个同步域（scripts / docs / stats-web / updater / email-service / tools）差异
pwsh -NoProfile -File tools\sync-repo.ps1 -Action status

# 从开源嵌套仓拉取到本地工作区（始终保护 data / external-cp / cache / web-data / 凭据配置）
pwsh -NoProfile -File tools\sync-repo.ps1 -Action pull -DryRun
pwsh -NoProfile -File tools\sync-repo.ps1 -Action pull

# 将本地已验收改动推送同步至开源嵌套仓（仅镜像文件，不自动 git commit/push）
pwsh -NoProfile -File tools\sync-repo.ps1 -Action push -DryRun
pwsh -NoProfile -File tools\sync-repo.ps1 -Action push
```

- 统一主线开发不需要以旧 `mdc-do` 分支继续同步分服。`sync-repo.ps1` 仅用于本地双仓镜像，不可覆盖任一服务器的本地配置与运行数据；
- 嵌套仓处于非常规分支时默认拒绝同步，防止误将代码同步到过期分支。

---

## 3. 日志体系与游戏内诊断指令

### 正式日志位置（均位于 `mdtserver/config/logs/`）

| 文件 | 记录内容 | 适用排查场景 |
|---|---|---|
| `console-<yyyyMMdd-HHmmss>.log` | 启动器实时落盘的 Java 完整 stdout + stderr（已清理 ANSI 码与 JLine 重绘） | **排查首选**：SA 顶层初始化异常、主线程 `StackOverflowError` / `Error` 堆栈、完整加载输出 |
| `log-0.txt` / `last.log` | Mindustry 引擎运行日志 | 启动汇总 `共找到N脚本,加载成功N,启用成功N,出错0`、`Server loaded.`、地图与业务日志 |
| `script-load/current.log` / `last.log` | `java.util.logging` 记录的 SA 逐脚本编译、加载、依赖与 DB 初始化日志 | 定位具体脚本编译报错行号、热重载完成判定 |
| `script-load/last-error.log` | 启动器自动过滤的脚本警告与错误快照 | 快速确认是否有新增编译或运行期警告 |
| `restart-supervisor.log` | 生产守护启动器的崩溃退避记录 | 排查异常退出码与崩溃重启频次 |

### `scriptdiag` 控制台诊断指令（`wayzer/cmds/scriptDiag.kts`）

当指令或菜单入口疑似消失时，**不要只看 `[Enable]` 和 `出错0`**，直接经 `mdt-dev.ps1 cmd` 核验：

- `scriptdiag count`：脚本总数 / 已加载 / 已启用 / 失败 + 根指令注册数；
- `scriptdiag commands [过滤词]`：按指令名或别名搜索已注册的根指令，直接判定指令是否真的注册成功；
- `scriptdiag state <脚本id>`：查看单个脚本状态与 `failReason`；
- `scriptdiag failed`：列出 `failReason` 非空的脚本（配合 `sa listFailed` 使用）。

---

## 4. ScriptAgent 3.4.0 与 Windows 常见坑速查

| 现象 | 根因 | 正确做法 |
|---|---|---|
| 脚本显示 `[Enabled]`、`出错0`，但注册的指令报“无效指令” | **SA 3.4.0 编译器 Bug**（上游 issue #50）：KDoc 块注释内出现字面量 `/*`（如 `` `bundles/**` ``）会静默截断 `.ktc` 字节码，截断点后的顶层 `command()` 与 `onEnable` 全部丢失 | 块注释内绝不写 `/*`（改写文字描述）；改完跑 `mdt-dev.ps1 check`；可用 `javap -p -cp <cache.ktc>` 核对主类方法是否被截断 |
| 监听器编译通过且 `Enabled`，但事件永远不触发 | `listen<T>` 只挂 `arc.Events` 原生总线；SA 自定义事件（实现 `cf.wayzer.scriptAgent.Event`、用 `emitAsync()` 派发）必须用 `listenTo<T>` | 按事件定义选 API；`listenTo<T>` 内事件是 receiver（无 `it`，早退用 `return@listenTo`）；交由 `mdt-dev.ps1 check` 扫描 |
| 某脚本编译报 `Unresolved reference` 或级联失败 | ① 误写 `import mindustry.core.Core`（应为 `arc.Core`）；② 脚本顶层用了 `private const val`（应改 `private val`）；③ 跨脚本 `contextScript<T>()` 漏写 `@file:Depends(...)` | 先修最底层根脚本编译错；`mdt-dev.ps1 check` 自动检查 `@file:Depends` |
| 服务端端口在线、Socket 可连，但所有游戏内命令与世界 tick 冻结（“假活”） | 命令内抛出 `Error`（如 `with(receiver) { 同名函数() }` 自递归导致 `StackOverflowError`）；SA 只 `catch (Exception)`，`Error` 直接杀掉主线程 `HeadlessApplication` | 转发包装函数一律用显式接收者 `receiver.fn(...)`；假活必须重启，堆栈只在 `console-*.log` / stderr |
| 改了 `wayzer/lib/*.kt` 或 `vote.lib.kt` 后热重载报 `NoSuchMethodError` 或出现双单例 | 模块库热重载会产生同名类与静态单例双份，且 `sa load` 不级联重编已加载依赖方 | 严禁热重载 `.kt` 文件；必须执行 `mdt-dev.ps1 verify -Mode cold -ClearCache` |
| `sa load <脚本>` 没有任何回显 | 源码未变化时 SA 命中 `.ktc` 缓存静默 no-op，不是命令失效 | 以 `script-load/current.log` 与 `scriptdiag state <id>` 为准；删掉临时脚本后需手动 `sa unload <id>` |
| 6859 Socket 发命令回显“无效指令”或无响应 | 发送字节带了 UTF-8 BOM，或连续发送多条 `config socketInput*` 触发 `ServerControl` 监听线程重启竞态 | 统一用 `mdt-dev.ps1 cmd`（UTF-8 无 BOM + `\n`）；新版 `start-server.ps1` 已按 `false → port → address → true` 消除竞态 |
| PowerShell 5.1 执行 `.ps1` 中文乱码或莫名语法错 | `.ps1` 缺少 UTF-8 BOM，或字符串里混入全角弯引号 | 所有 `.ps1` 存为 UTF-8 with BOM、禁用全角弯引号；`.bat` 存为纯 ASCII + CRLF；由 `mdt-dev.ps1 check` 自动校验 |
| `jstack` 查冷启动卡死 | 启动器用错误管道读取方式会导致 `ConsoleHandler` 死锁 | 统一使用 `mdt-dev.ps1 start`（文件落盘 + 保持 stdin 打开）；卡死直接看 `jstack <pid>` |

---

正式冷启动默认优先使用独立 PostgreSQL 测试库，仍运行原 `verify --mode cold` 或 `verify -Mode cold` 命令。先在隔离测试服 `config/scripts/data/config.conf` 中为 `coreLibrary/DBConnector` 显式设置测试库的 PostgreSQL JDBC URL；禁止使用生产库或复制生产凭据。工具先核对目标配置，随后从本次启动器的新日志确认 PostgreSQL 连接池已建立、表结构初始化后的 Provider 已注册，仅在摘要记录布尔证据 `metrics.postgresqlProviderReady`。若当前环境确实无法运行 PostgreSQL，可显式传入 `--allow-h2-fallback`（PowerShell：`-AllowH2Fallback`）降级执行 H2 冷启动验收：工具会确认 H2 Provider 就绪、记录 `metrics.h2FallbackUsed = true` 与 `metrics.databaseProviderReady = true`，并在 `untested` 诚实标注未测 PostgreSQL（已配置 PostgreSQL URL 时不允许静默回退 H2；H2 降级摘要/缓存只能复用 H2 环境，不能覆盖 PostgreSQL 验收）。缺少运行时证据的旧摘要/缓存不能覆盖冷启动或清缓存验收；存储专项仍需在隔离 PostgreSQL 上执行对应业务回归。

## 5. H2 数据库降级验收与本地排查

默认数据库：`mdtserver/config/scripts/data/h2DB.db`（`user=""`、`password=""`，仅在停服或确认文件锁安全时离线查询）：

```powershell
java -cp mdtserver\libs\h2-2.0.206.jar org.h2.tools.Shell `
  -url "jdbc:h2:$((Resolve-Path mdtserver\config\scripts\data\h2DB.db).Path)" `
  -user "" -password "" -sql "SHOW TABLES;"
```

- `INFORMATION_SCHEMA.TABLES` 表名为全大写（如 `MDTSTATSPLAYERS`），但 `MdtSettings` 列名为小写 `"key"` / `"value"`（`preserveKeywordCasing=true`）；
- `MdtStorage.transaction` 为私有，跨脚本只能调用其公开读写函数，不直接开事务。
