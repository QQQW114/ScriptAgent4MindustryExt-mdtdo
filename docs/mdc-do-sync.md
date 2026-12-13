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

在具备两条分支完整历史的克隆中比较两个目标提交。以下命令只读，均可传入具体提交代替远端跟踪分支。

```powershell
pwsh -NoProfile -File tools\mdt-dev.ps1 diff-subserver -MainRef origin/main -SubRef origin/mdc-do -Json
python3 tools/subserver-diff.py --main origin/main --sub origin/mdc-do --json
```

`mainOnly` 为主服独有文件，`dualCustom` 要逐处核对，`pendingSync` 列出待同步候选，`unknown` 需要人工确认。工具依据两端文件内容及历史分类，不能判断定制文件内部的通用修改是否已经跟进。对照结果后再决定同步范围。

### 应该从 `main` 同步到 `mdc-do` 的内容

- `scripts/**` 中的通用玩法、命令、地图标签、贴图资源、安全风控、性能保护、惩罚检举、游戏内邮件系统与后端计数型资产交换接口（`scripts/wayzer/user/mailSystem.kts` 与对应 `MdtStorage.kt` / `TrustSystemEvents.kt` / `DatabaseFeatureSettings.kt` 变更，不依赖 `email-service` 或邮箱绑定）与 Bug 修复；
- `assets/**` 中的通用服务器贴图与小音效资源（`sounds/` 等）；
- `stats-web/**` 门户代码与静态资源，包含 `server/leaderboards.sql` 和随门户分发的 `libs/` 驱动；
- `tools/**` 通用开发调试工具（含 `db-migration/`）和通用文档（`AGENTS.md`、`CONTRIBUTING.md`、`CHANGELOG.md`、`docs/**` 中的通用文档，含 `docs/mail-system.md`）；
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

> 另有共用文件 `scripts/wayzer/user/accountAuth.kts`、`scripts/coreMindustry/menu.kts` 在两分支上关于邮箱注册/绑定入口存在差异，同步通用修复时请按文件或 `git cherry-pick` 仔细核对，避免带入邮箱依赖。

### 通用文档指向主服专属文档的链接约定

- 同步到 `mdc-do` 的通用文档（如 `docs/architecture.md`、`docs/account-system.md`、`docs/deployment.md`）在引用主服专属文档（`docs/account-email-binding.md`、`docs/email-service.md`、`email-service/README.md`）时，**禁止使用仓库内相对链接**，必须使用指向 `main` 分支的明确链接，避免分服文档产生 404 断链；
- 核查分服或任意 Git ref 文档链接完整性可执行：
  ```powershell
  python3 tools/subserver-diff.py --check-paths --ref origin/mdc-do
  ```

---

## 3. 标准同步步骤

1. 确认目标提交已在 `main` 完成 review 并通过 `tools/mdt-dev.ps1 verify -Mode cold` 验收。
2. 切到 `mdc-do` 分支，只 `git cherry-pick` 通用功能提交（或按文件合并并排除上表清单）。
3. 在 `mdc-do` 分支执行门禁验证：
   ```powershell
   pwsh -NoProfile -File tools\mdt-dev.ps1 check
   pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold -SyncToServer
   ```
4. 检查 `git status` 未意外引入 `email-service/` 或邮箱脚本，经维护者确认后推送 `origin mdc-do`。
5. 生产分服端先运行 `updater/update-subserver.bat -DryRun` 核对变更清单，再正式更新。
