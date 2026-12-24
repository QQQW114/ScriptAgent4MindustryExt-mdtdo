# MDT DO 服务器插件与运维套件

本仓库是 **MDT DO（主服）** 与 **MDC DO（分服）** Mindustry 专服的服务端插件、门户 Web、邮件发信服务、生产更新器与开发工具集合，基于 [ScriptAgent4MindustryExt](https://github.com/way-zer/ScriptAgent4MindustryExt)（ScriptAgent 3.4.0）。仓库**只收录源码、工具与文档**，不含数据库、外部内容包、缓存、日志、密钥或服务端 JAR。

```text
warning：本仓库包含大量 AI 辅助生成与维护的代码与文档，稳定运行得益于 ScriptAgent 架构与自动化冷启动验收工具链。
```

## 协作者 4 步上手

1. **检查并初始化环境**：运行 `python tools/mdt-dev.py doctor`（首次克隆可跑 `setup`），再运行 `python tools/mdt-dev.py context` 查看版本、环境与并行任务状态。
2. **定位规则与代码入口**：AI Agent 先读 [AGENTS.md](AGENTS.md)；按需求查 [设计原则与能力索引](docs/architecture.md#面向需求的能力索引按想法速查) 与 [模块路由表](docs/architecture.md#4-模块与领域文档路由表)。
3. **隔离开发与范围验收**：用 `python tools/mdt-integrate.py start-task --name <任务名>` 创建隔离工作树，按 [AGENTS.md](AGENTS.md) §5 使用 `python tools/mdt-dev.py` 完成对应验收并本地提交。
4. **标记完成与统一整合**：在任务分支运行 `python tools/mdt-integrate.py mark-ready`，统一整合验收运行 `python tools/mdt-integrate.py integrate --verify`；统一代码主线 `main`，影响双服的改动须按[双服角色与配置规范](docs/mdc-do-sync.md)分别验收。

> **工具入口约定**：跨平台日常开发、诊断、初始化与验收统一推荐 **`python tools/mdt-dev.py`**，并行任务与统一整合验收统一推荐 **`python tools/mdt-integrate.py`**；`tools/mdt-dev.ps1` 保留为 Windows 后端及 Windows 专属任务入口（`smoke-web`、`smoke-email`、`menu-preview`）。

## 仓库目录

| 路径 | 内容 |
| --- | --- |
| `scripts/` | ScriptAgent 服务端插件树，部署到服务端 `config/scripts/` |
| `stats-web/` | 独立服务器门户 Web（状态看板、实时事件流、DP/地图投稿审核、日志面板） |
| `email-service/` | 主服本地 QQ 邮箱验证码发信服务（仅主服运行） |
| `updater/` | 生产自动更新器（双服同源 `main`、按各自部署角色更新，支持运行中热更新与回滚） |
| `tools/` | 统一跨平台开发与验收入口（`mdt-dev.py`）、并行整合工具（`mdt-integrate.py`）、Windows 后端与专属任务（`mdt-dev.ps1`）及 AI Agent 菜单可视化预览工具（`tools/menu-preview/`） |
| `docs/` | 架构路由、开发工作流、调试手册、部署规范与各系统现行文档 |
| `.scratch/` | 本地临时草稿箱（`.gitignore` 忽略，存放测试计划与排查笔记，不入库） |

## 双服角色与本地隔离

两服统一从 `main` 获取源码，运行时分别使用各自的 `server.properties` 设置服务器角色。主服保留 QQ 邮箱强验证和独立发信服务，分服不启用两者；账号、业务数据库、脚本配置、门户配置与运行数据仍分别管理。角色配置及迁移边界见 [双服角色与配置规范](docs/mdc-do-sync.md)。

## 运行环境

1. **操作系统**：**仅支持 Windows** 生产运行（`trafficMonitor.kts` 通过 `netstat -e` 采集网卡上行；门户 Web、邮件服务与更新器均为 PowerShell 脚本）；日常开发与脚本冷启动验收可通过 `python tools/mdt-dev.py` 跨平台执行。
2. **游戏服务端**：当前基线为 Mindustry **v160.8** / MindustryX `prerelease-2026.11.28.B513`（脚本已移除对 MindustryX 包事件的硬依赖，仅 `limitLogicPacket.kts` 可选反射兼容）。
3. **脚本引擎**：[ScriptAgent4MindustryExt](https://github.com/way-zer/ScriptAgent4MindustryExt) 3.4.0（放到 `config/mods/`）及对应依赖库（放到服务端 `libs/`）。
4. **部署与更新**：生产环境推荐使用 `updater/` 自动更新（保护 `scripts/data/`、`scripts/external-cp/`、`scripts/cache/` 与各服务配置），详见 [docs/deployment.md](docs/deployment.md)。

## 协作与文档入口

- **AI Agent 必读**：[AGENTS.md](AGENTS.md)（Claude Code / Copilot 亦提供 [CLAUDE.md](CLAUDE.md) 与 [.github/copilot-instructions.md](.github/copilot-instructions.md) 最小引导）
- **人类贡献者指南**：[CONTRIBUTING.md](CONTRIBUTING.md)
- **系统架构与能力索引**：[docs/architecture.md](docs/architecture.md)
- **任务分级、决定权、合并与发布授权**：[协作规则](docs/workflow.md)
- **本地调试与排障手册**：[docs/dev-and-debug.md](docs/dev-and-debug.md)
- **生产部署与双服角色配置**：[docs/deployment.md](docs/deployment.md) · [docs/mdc-do-sync.md](docs/mdc-do-sync.md)
- **未决事项与变更日志**：[docs/backlog.md](docs/backlog.md) · [CHANGELOG.md](CHANGELOG.md)

## 快速验证（本地开发 / 提 PR 前）

按 [AGENTS.md](AGENTS.md) §5 选择验收项。纯文档改动只跑静态检查。脚本改动必须冷启动，核心库改动须加 `--clear-cache`（`-ClearCache`），禁止热重载核心库。

```powershell
# 1. 跨平台日常检查与上下文查看（推荐统一主入口）
python tools/mdt-dev.py context
python tools/mdt-dev.py check

# 2. 独立克隆先用 python tools/mdt-dev.py setup 初始化（或手动配置 tools/dev-local.json 的 serverDir），再冷启动验收
python tools/mdt-dev.py verify --mode cold --sync-to-server

# 3. Windows 专属任务入口（Web/Email 隔离冒烟、AI Agent 菜单可视化预览）：
pwsh -NoProfile -File tools\mdt-dev.ps1 smoke-web
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/posts" -DebugOverlay -AutoStart -SyncToServer
#    无本地测试服时亦可离线渲染 .msui 草稿：
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -InputFile .scratch\draft.msui -Title "草稿预览" -DebugOverlay
```

## 许可与上游

本仓库是 [way-zer/ScriptAgent4MindustryExt](https://github.com/way-zer/ScriptAgent4MindustryExt) 的衍生项目，许可见 [LICENSE.md](LICENSE.md)。与 ScriptAgent 框架本体相关的问题请优先反馈上游。
