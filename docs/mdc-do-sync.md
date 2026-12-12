# 分服（MDC DO / `mdc-do`）定位与同步规范

## 1. 分服定位：客制化的主服

本项目同时服务两个远端社区服，代码同源但分支配置不同：

| 维度 | 主服 MDT DO（`main`） | 分服 MDC DO（`mdc-do`） |
|---|---|---|
| **定位** | 功能完整的主线正式服 | 客制化经济宽松分服（基础账号与通用玩法随主服） |
| **账号体系** | 强制 QQ 邮箱注册/补绑（无 `/captcha`），配备本地 `email-service/` | 保留账号系统，**不启用邮箱绑定与 `email-service/`**，直接 QQ 号 + 密码注册（无 `/captcha`） |
| **经济与社区** | 标准结算倍率与完整帖子/社区功能 | 货币（MDC）收入倍率调高，运营侧关闭部分帖子系统 |
| **生产更新脚本** | `updater/update-mainserver.bat`（或 `updater/update-mainserver-scripts.bat`） | `updater/update-subserver.bat`（默认指向 `mdc-do`） |

> 帖子开关（`/forumtoggle`）、MDC 结算倍率（`/mdcmultiplier`）等由各服数据库各自保存；两服各自保管数据库连接、业务数据、门户 `stats-web/web-config.json` 与备份。

---

## 2. 四类差异边界与路径清单（R3a/R3b 口径）

比较主服目标提交与分服提交时，先运行只读差异分类工具（禁止只按“提交领先数”或“共同祖先以来变动文件数”简单判定）：

```powershell
# Windows:
pwsh -NoProfile -File tools\mdt-dev.ps1 diff-subserver -MainRef main -SubRef mdc-do
# 跨平台（Windows / macOS / Linux）:
python3 tools/subserver-diff.py --main main --sub mdc-do
```

差异路径严格分为四类：

1. **主服独有（`mainOnly`，严禁同步至 `mdc-do`）**：
   - `email-service/` 目录下全部文件（含 `.gitignore`、`config.example.json`、`Send-Email.ps1`、`server.ps1`、部署文档与启动脚本）
   - `docs/email-service.md`、`docs/account-email-binding.md`
   - `scripts/wayzer/user/emailBind.kts`、`scripts/wayzer/user/emailOnboarding.kts`、`scripts/wayzer/user/accountMigrate.kts`
   - `updater/update-email-service.ps1`、`updater/update-email-service.bat`、`updater/update-mainserver-scripts.bat`
2. **两服定制共用文件（`dualCustom`，必须逐处合并）**：
   - `scripts/wayzer/user/accountAuth.kts`
   - `scripts/coreMindustry/menu.kts`
   - 合并原则：**严禁整文件覆盖（会带入邮箱依赖/破坏分服注册）或整文件跳过（会丢失通用修复或 `/help` 新入口）**。例如接入股票系统时，仅合入 `accountAuth.kts` 删号资金校验与 `menu.kts` 中的 `/stock` 帮助条目，保留分服直连 QQ+密码注册逻辑。
3. **待同步通用改动（`pendingSync`，应跟进 `mdc-do`）**：
   - 除上列两类外、仅在主服侧相对 `merge-base` 新增或修改的功能、脚本、库与文档，包括：`mailSystem.kts`、`signIn.kts`、`stockMarket.kts`（及其 `MdtStorage.kt` / `DatabaseFeatureSettings.kt` / `trustPoint.kts` / `serverFeatureSettings.kts` / `playerInfoTripleTap.kts` 等配套）、`stats-web/`（只读 K 线看板等）、通用文档（`docs/mail-system.md`、`docs/stock-market.md` 等）与 `tools/`、`updater/` 通用修复。
   - 其中股票系统在 `mdc-do` 无需修改脚本逻辑，分服可通过 `config.key`（如 `dailyTransferInCapMdc`、`makerDailyCapMdc`、`maxMarginNotionalMdc`）按经济倍率调参。
4. **无法判断（`unknown`）**：
   - 分服侧相对共同祖先存在额外修改、历史分叉无共同祖先或超出上述清单的文件；生成分服候选前必须先人工核对原因，不得盲目覆写或忽略。

---

## 3. 分服同步与双服复验步骤

1. **只读比对（先分类）**：运行 `tools/mdt-dev.ps1 diff-subserver` 或 `python3 tools/subserver-diff.py` 确认 `mainOnly`、`dualCustom`、`pendingSync` 与 `unknown`（确认无未解释分叉）。
2. **生成隔离候选**：仅合入/覆盖 `pendingSync` 通用改动并排除全部 `mainOnly` 路径；对 `accountAuth.kts` 与 `coreMindustry/menu.kts` 基于 `merge-base..main` 增量补丁逐 hunk 合入（亦可用 `python3 tools/subserver-diff.py --prepare-candidate <隔离工作树目录> --main <源提交> --sub mdc-do` 生成待合并工作树与双定制补丁）。
3. **双服分别验证**：
   - 主服（`main`）：验证 QQ 邮箱注册入口、`emailBind`/`emailOnboarding` 依赖、`stockMarket`/`mailSystem`/`signIn` 启用状态并跑清缓存冷启动（改 `.kt` 库加 `-ClearCache`）。
   - 分服（`mdc-do`）：核对 `git status` 未引入邮箱脚本/发信服务，验证直接 QQ 号+密码 `/register` 入口、无 `/captcha` 与邮箱依赖，并执行 `verify -Mode cold -ClearCache -SyncToServer` 获取启动汇总、`scriptdiag count` 与 `sa listFailed`。
4. **按授权推送与发版**：源码推送与生产发版分开授权；分服生产端先跑 `updater/update-subserver.bat -DryRun` 核对清单后再正式更新。

> **历史回归样本参考（非硬编码规则）**：可用 `python3 tools/subserver-diff.py --verify-samples` 验证对实测历史基线（`2aa2414` vs `e81a627` 检出 `19 mainOnly + 2 dualCustom + DBApi.kt pendingSync`；`2aa2414` vs `72987ad` 与 `07f0604` vs `5d6ec78` 收敛为 `19 + 2 + 0 pending`）的分类准确性；具体差异始终以真实树比对为准，不以提交数或历史树规模做硬性判定。
