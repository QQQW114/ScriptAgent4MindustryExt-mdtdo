# 贡献指南（CONTRIBUTING）

欢迎参与 MDT DO 服务器仓库（`QQQW114/ScriptAgent4MindustryExt-mdtdo`）协作！本仓库基于 [way-zer/ScriptAgent4MindustryExt](https://github.com/way-zer/ScriptAgent4MindustryExt)，统一维护游戏服务端插件脚本、门户 Web、邮件发信服务、生产更新器、开发工具与权威文档。

> 使用 AI / Vibe Coding 协作前，请务必让模型先读根目录 [`AGENTS.md`](AGENTS.md)（Claude Code / Copilot 分别自带 [`CLAUDE.md`](CLAUDE.md) 与 [`.github/copilot-instructions.md`](.github/copilot-instructions.md) 入口）与 [`docs/workflow.md`](docs/workflow.md)。

## 仓库目录

| 目录 | 说明 |
|---|---|
| `scripts/` | ScriptAgent 服务端插件脚本（部署到 `config/scripts/`） |
| `stats-web/` | 独立门户 Web（Windows PowerShell HttpListener，零外部依赖） |
| `email-service/` | 主服本地 QQ 邮箱验证码发信服务（`127.0.0.1:40150`，不含密钥） |
| `updater/` | 生产自动更新器（主服 `main` / 分服 `mdc-do`、支持运行中热更新与回滚） |
| `tools/` | 跨平台开发与验收主入口（`mdt-dev.py`）、并行任务与整合验收（`mdt-integrate.py`）、Windows 后端与专属任务（`mdt-dev.ps1`）、分服同步（`subserver-diff.py`）及 AI Agent 菜单可视化预览（`tools/menu-preview/`） |
| `docs/` | 现行架构、工作流与各系统规范文档（只记现行事实） |
| `.scratch/` | 本地临时草稿箱（除 README 外全部 `.gitignore`，放测试计划与排查笔记） |

## 开发与交付

1. **查看上下文与决定权**：首次克隆先跑 `python tools/mdt-dev.py doctor` / `setup`，日常接手先跑 `python tools/mdt-dev.py context`。按 [协作规则](docs/workflow.md) 判断任务范围和决定权；中大型改动先创建或关联 Issue。通过 [能力索引与模块路由](docs/architecture.md#4-模块与领域文档路由表) 查阅相关源码和文档，按实际影响同步更新文档。
2. **并行隔离与双服同步**：通用改动从最新 `main` 切出分支，推荐使用 `python tools/mdt-integrate.py start-task --name <任务名>` 建隔离工作树，完成后跑 `mark-ready` 并由 `python tools/mdt-integrate.py integrate --verify` 统一整合验收。合入后按 [分服同步规范](docs/mdc-do-sync.md) 使用 `python tools/subserver-diff.py` 跟进 `mdc-do`（保留分服账号流程与运营配置）。
3. **统一入口验收**：跨平台日常开发/诊断/验收统一推荐 `python tools/mdt-dev.py`，`tools/mdt-dev.ps1` 保留为 Windows 后端与 Windows 专属任务入口（`smoke-web`、`smoke-email`、`menu-preview`）。按 [AGENTS.md](AGENTS.md) §5 执行适用验收，详见 [调试手册](docs/dev-and-debug.md)。只有静态检查结果时，不得把脚本标为已通过冷启动。
4. **提交规范**：提交信息用中文，格式为 `type(scope): 简明摘要`（`feat` / `fix` / `docs` / `refactor` / `chore` / `perf`）。正文写清动机、变更与验证结果。部分交付用 `Refs #N` 并注明剩余项。
5. **合并与授权**：有权限的协作者可自行合并已验收的常规 PR。紧急修复按团队约定处理。Agent 的远端操作与生产发布分别遵守 [授权规则](docs/workflow.md#合并与授权)。

## 绝对红线速览

- 不修改 `scripts/wayzer/vote.lib.kt`、`scripts/wayzer/lib/*.kt`（确需修改须先开 Issue + 清缓存冷启动验证）；
- 块注释内禁止出现字面量 `/*`；SA 自定义事件必须用 `listenTo<T>`；`contextScript<T>()` 必配 `@file:Depends(...)`；
- `.ps1` 保存为 UTF-8 with BOM（禁全角弯引号）；`.bat`/`.cmd` 保存为纯 ASCII + CRLF；
- 绝不提交密钥、凭据、生产配置与运行数据（`email-service/config.json`、`web-data/`、`scripts/data/`、`scripts/external-cp/` 等）；
- 不实现已明确否决的需求（详见 [`AGENTS.md`](AGENTS.md) §3.6 与 [`docs/architecture.md`](docs/architecture.md)）。

## AI 辅助开发声明

人类与 AI 辅助开发适用相同的验收标准。交付时写清受测版本、环境、检查结果、未覆盖项和分服状态。
