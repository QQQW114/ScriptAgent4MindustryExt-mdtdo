# 分服（MDC DO / `mdc-do`）定位与同步规范

## 1. 分服定位：客制化的主服

本项目同时服务两个远端社区服，代码同源但分支配置不同：

| 维度 | 主服 MDT DO（`main`） | 分服 MDC DO（`mdc-do`） |
|---|---|---|
| **定位** | 功能完整的主线正式服 | 客制化经济宽松分服（玩法与通用功能跟随主服） |
| **账号体系** | 强制 QQ 邮箱注册/补绑（无 `/captcha`），配备本地 `email-service` | 账号系统宽松，**不启用邮箱绑定与 `email-service`**，直接 QQ 号 + 密码注册（无 `/captcha`） |
| **经济与社区** | 标准结算倍率与完整帖子/社区功能 | 货币（MDC）收入倍率调高（经济自由），运营侧关闭部分帖子系统 |
| **生产更新脚本** | `updater/update-mainserver.bat`（或仅插件版） | `updater/update-subserver.bat`（默认拉取 `mdc-do` 分支） |

> 帖子开关（`/forumtoggle`）、MDC 结算倍率（`/mdcmultiplier`）等由各服数据库各自保存。两服分别维护数据库连接、业务数据和门户配置。

---

## 2. 同步范围

> **工具入口硬性约定**：分服差异比较、候选生成与路径核验**一律走 `python tools/subserver-diff.py`**（或通过统一跨平台开发入口 `python tools/mdt-dev.py diff-subserver` / `sync-subserver` 调用；并行任务整合走 `python tools/mdt-integrate.py`，Windows 后端及 `smoke-web`/`smoke-email`/`menu-preview` 保留 `tools/mdt-dev.ps1`）。**严禁使用旧主工作区的 `tools/sync-repo.ps1` 同步分服**（它只做本机双仓目录镜像，不可替代分服三方合并与邮箱路径隔离）。

在具备两条分支完整历史的独立克隆中比较两个目标提交。推荐使用 Python 统一入口（Windows 用 `python`，Linux/macOS 用 `python3`），Windows 亦可用 `tools/mdt-dev.ps1` 包装：

```powershell
python tools/subserver-diff.py --main origin/main --sub origin/mdc-do --json
python tools/mdt-dev.py diff-subserver --main-ref origin/main --sub-ref origin/mdc-do --json
pwsh -NoProfile -File tools\mdt-dev.ps1 diff-subserver -MainRef origin/main -SubRef origin/mdc-do -Json
```

`mainOnly` 为主服独有文件，`dualCustom` 要逐处核对，`pendingSync` 列出待同步候选，`unknown` 需要人工确认。只读比较按两端文件及其历史分类，生成候选时再逐处合并定制文件。

### 应该从 `main` 同步到 `mdc-do` 的内容

- `scripts/**` 中的通用玩法、命令、地图标签、贴图资源、安全风控、性能保护、惩罚检举、游戏内邮件系统与后端计数型资产交换接口（`scripts/wayzer/user/mailSystem.kts`）、社区模拟盘（`scripts/wayzer/user/stockMarket.kts` 及其 `MdtStorage.kt` / `DatabaseFeatureSettings.kt` 变更，不依赖邮箱或发信服务）与 Bug 修复；
- `assets/**` 中的通用服务器贴图与小音效资源（`sounds/` 等）；
- `stats-web/**` 门户代码与静态资源，包含 `server/leaderboards.sql` 和随门户分发的 `libs/` 驱动；
- `tools/**` 通用开发调试工具（含 `db-migration/`）和通用文档（`AGENTS.md`、`CLAUDE.md`、`.github/copilot-instructions.md`、`CONTRIBUTING.md`、`CHANGELOG.md`、`docs/**` 中的通用文档，含 `docs/mail-system.md`、`docs/stock-market.md`）；
  - 社区模拟盘分服调参：分服可直接按 MDC 产率通过 `config.key` 调整 `goMonthlyMdc`、`plusMonthlyMdc`、`proMinAssetMdc`、`proMinMonthlyMdc`、`ultraMinAssetMdc`、`ultraMinMonthlyMdc`、`dailyPoolFloorMdc`、`poolLowThresholdMdc`、`poolRefillRatioPct`、`requiredSeniorityLevel`、`pulseIntervalSeconds`、`effectiveRoundMinutes`、`pvpMarketHalted` 与 `enableGlobalBroadcast`（详见 [stock-market.md](stock-market.md)），无需改动脚本源码。
- `updater/**` 中除主服邮件更新脚本外的通用改进。

门户通过独立的 Web 更新器分发。游戏服数据库连接、门户 `web-config.json`、数据库备份和运行数据由各服单独保管。

### 严禁同步到 `mdc-do` 的专属路径

以下路径仅属于主服邮箱体系，`mdc-do` 分支必须保持排除：

- `email-service/**`
- `docs/email-service.md`
- `docs/account-email-binding.md`
- `scripts/wayzer/user/emailBind.kts`
- `scripts/wayzer/user/emailOnboarding.kts`
- `scripts/wayzer/user/accountMigrate.kts`
- `updater/update-email-service.ps1` / `updater/update-email-service.bat`
- `updater/update-mainserver-scripts.bat`

比较与候选生成共用 [Python 工具](../tools/subserver-diff.py) 中的 `MAIN_ONLY_PREFIXES` 和 `MAIN_ONLY_EXACT`。两个分支中的 `scripts/wayzer/user/accountAuth.kts` 和 `scripts/coreMindustry/menu.kts` 分别保留各服的注册流程及菜单入口。

### 通用文档指向主服专属文档的链接约定

- 同步到 `mdc-do` 的通用文档（如 `docs/architecture.md`、`docs/account-system.md`、`docs/deployment.md`）在引用主服专属文档（`docs/account-email-binding.md`、`docs/email-service.md`、`email-service/README.md`）时，**禁止使用仓库内相对链接**，必须使用指向 `main` 分支的明确链接，避免分服文档产生 404 断链；
- 核查分服或任意 Git ref 文档链接完整性可执行：
  ```powershell
  python tools/subserver-diff.py --check-paths --ref origin/mdc-do
  ```

---

## 3. 生成并验收分服候选

确认主服目标已通过评审和验收。指定上次与该分服版本逐处核对过的主服提交作为 `--main-base`。它必须在主服目标历史中，且当时的定制差异已经确认。找不到同步记录时先对照两端源码，不能用分支领先数或 Git 共同祖先猜测同步点。

推荐使用 `python tools/subserver-diff.py` 或 `python tools/mdt-dev.py sync-subserver`（Windows 亦可用 `tools/mdt-dev.ps1 sync-subserver`）。将 `<基点>` 换成已确认的提交，指定仓库外尚不存在的目录：

```powershell
python tools/subserver-diff.py --main origin/main --sub origin/mdc-do --main-base <基点> --prepare-candidate ../mdc-candidate
python tools/mdt-dev.py sync-subserver --main-ref origin/main --sub-ref origin/mdc-do --main-base <基点> --candidate-dir ../mdc-candidate
pwsh -NoProfile -File tools\mdt-dev.ps1 sync-subserver -MainRef origin/main -SubRef origin/mdc-do -MainBase <基点> -CandidateDir ../mdc-candidate
```

工具只跟进分服仍与基点一致的通用变更。对两个定制脚本，以分服现状、主服基点和主服目标执行三方合并。基点有误、存在未知差异、合并冲突或触及邮箱依赖等情况会以非零状态退出。按错误或 `unknown` 中的文件和位置人工复核，必要时用 `git diff <基点> <目标> -- <文件>` 分别查看两侧变化。冲突行号对应带三方冲突标记的合并结果。未通过检查时不生成候选。

成功后在分服提交上创建独立工作树（分离 HEAD），变更已暂存。进入候选目录核对 `git diff --cached`，尤其检查 `mergedCustom` 中的通用修改和 `retainedCustom` 中保留的定制。确认主服仍有邮箱验证，分服 `/register` 仍使用 QQ 号与密码且没有绑定邮箱入口，两服游戏内邮件与签到均正常。

```powershell
python tools/subserver-diff.py --check-paths
python tools/mdt-dev.py check
python tools/mdt-dev.py verify --mode cold --sync-to-server --server-dir <分服隔离测试目录>
# Windows 后端等效命令（或执行 smoke-web / menu-preview 等 Windows 专属任务时使用）：
pwsh -NoProfile -File tools\mdt-dev.ps1 check
pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold -SyncToServer -ServerDir <分服隔离测试目录>
```

`clearCacheColdStart` 列出变更的 `.kt` 文件。列表非空时必须给冷启动命令加 `--clear-cache`（`-ClearCache`）。其他验收按 [AGENTS.md](../AGENTS.md) §5 执行。候选不会自动提交、推送或部署，后续操作遵守[合并与授权](workflow.md#合并与授权)。获准更新生产分服后，先运行 `updater/update-subserver.bat -DryRun` 核对变更清单。
