# 贡献指南（CONTRIBUTING）

欢迎参与 MDT DO / MDC DO 服务器仓库（`QQQW114/ScriptAgent4MindustryExt-mdtdo`）协作！本仓库统一维护游戏服务端插件脚本、门户 Web、邮件发信服务、生产更新器、开发工具与权威文档。

> 使用 AI / 自动化工具协作前，请先读根目录 [`AGENTS.md`](AGENTS.md)、[`docs/architecture.md`](docs/architecture.md) 与 [`docs/workflow.md`](docs/workflow.md)。

## 仓库目录

| 目录 | 说明 |
|---|---|
| `scripts/` | ScriptAgent 服务端插件脚本（部署到 `config/scripts/`） |
| `stats-web/` | 独立门户 Web（Windows PowerShell HttpListener 后端 + 静态前端） |
| `email-service/` | 主服本地 QQ 邮箱验证码发信服务（`127.0.0.1:40150`，不含密钥） |
| `updater/` | 生产自动更新器（主服 `main` / 分服 `mdc-do`、运行中热更新与回滚） |
| `tools/` | 静态体检、冷启/热重载调试脚本（`mdt-dev.ps1`）、双服对比工具（`subserver-diff.py`）与菜单预览（`tools/menu-preview/`） |
| `docs/` | 现行架构、工作流、分服规范与各系统权威文档（只记现行事实） |
| `.scratch/` | 本地临时草稿箱（仅本机使用，不入库） |

## 分支与同步策略

- **`main`**：主服（MDT DO）主线分支，包含完整功能（含 QQ 邮箱绑定与 `email-service/`）。通用改动与新功能优先进入 `main`，禁止直推生产。
- **`mdc-do`**：分服（MDC DO）分支，客制化主服（保留基础账号与通用玩法，关闭部分帖子功能、经济倍率宽松、**不含邮箱验证与 `email-service/`**）。通用功能合入 `main` 后按 [`docs/mdc-do-sync.md`](docs/mdc-do-sync.md) 跟进 `mdc-do`。
- **特性/修复分支**：`feat/<topic>`、`fix/<topic>`、`docs/<topic>`、`chore/<topic>`。

## 标准协作流程

1. **先分大小与明确决策权**：
   - 小改动（单脚本修复/文案/单参数调整/常规新增内容）：直接从目标分支切分支开发。
   - 中/大改动（新模块、跨多脚本、`.kt` 核心库、数据库表变更、Web/更新器架构改动）：先建 GitHub Issue（可用 `.github/ISSUE_TEMPLATE/feature-task.md`）明确边界；部分交付用 `Refs #N` 关联，不提前关闭总单。
   - 涉及全服方向、跨系统经济、货币体系变更或权限模型调整由负责人把关；同类菜单入口、已有接口与常规新增商品由协作者/Agent 查阅现行代码按原则实现。
2. **按需协作与最小改动**：不顺手重构无关文件；无需在每提交一个 PR 后强制终止或切换对话，按任务边界自然推进即可。
3. **跑通对应范围的本地验收门禁**：
   - 静态预检：`pwsh -NoProfile -File tools\mdt-dev.ps1 check`（macOS/Linux 可配合 `python3 tools/subserver-diff.py --check-paths` 进行断链与路径校验）。
   - 修改 `scripts/`：配置 `tools/dev-local.json`（参考 `tools/dev-local.example.json`），执行 `pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold -SyncToServer`（改 `.kt` 库须加 `-ClearCache`），交付需贴出启动汇总、`scriptdiag count` 与 `sa listFailed`。
   - 修改 `stats-web/` 或 `email-service/`：运行 `smoke-web` / `smoke-email`（Windows 专属能力在非 Windows 环境未实测须如实注明）。
   - 涉及菜单（`MenuV4` / `MenuV2` / `MenuBuilder`）改动：AI Agent 须运行 `menu-preview` 生成多视口 PNG 拼图并直接读图核对 `lint.json`（详见 `tools/menu-preview/README.md`）。
4. **文档同步**：行为/配置/指令/接口变化时，同步更新受影响的 `docs/<系统>.md`（不硬限仅改 1 篇，只写现行事实），并在 `CHANGELOG.md` 顶部补充 1 行摘要。
5. **合并与推送权限**：**通过对应验收门禁的常规 PR 可由有权限的协作者自行合并**（紧急修复按团队约定处理），不必一律等待单一负责人审批；Agent 远端推送/建 PR/合入需操作者明确授权，并与生产发布分开。

## 绝对红线速览

- 改 `scripts/wayzer/vote.lib.kt`、`scripts/wayzer/lib/*.kt` 必须执行清缓存冷启动验收（严禁热重载）；
- 块注释内禁止字面量 `/*`；SA 自定义事件用 `listenTo<T>`；`contextScript<T>()` 配 `@file:Depends(...)`；
- `.ps1` 保存为 UTF-8 with BOM（禁全角弯引号）；`.bat`/`.cmd` 保存为纯 ASCII + CRLF；
- 绝不提交密钥、凭据、生产配置与运行数据（`email-service/config.json`、`stats-web/web-config.json` 含真实凭据版、`scripts/data/`、`scripts/cache/`、`scripts/external-cp/`、`web-data/` 等）；
- 不把系统局部例外（如签到亏损扣至 0、邮件 `staff:<uuid>` 临时主体）擅自外推为全服或商店规则；不实现已明确否决的需求。

## AI 辅助开发声明

本仓库欢迎人类协作者与 AI Agent 共同维护，并适用同等工程与实测验收标准；交付说明中必须如实写明受测版本、系统、数据库、实测范围及未实测平台/边界。
