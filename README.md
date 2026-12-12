# MDT DO / MDC DO 服务器插件与运维套件

本仓库是 **MDT DO（主服 `main`）** 与 **MDC DO（分服 `mdc-do`）** Mindustry 专服的服务端插件、门户 Web、邮件发信服务、生产更新器与开发工具集合，基于 [ScriptAgent4MindustryExt](https://github.com/way-zer/ScriptAgent4MindustryExt)（ScriptAgent 3.4.0）。仓库**只收录源码、工具与文档**，不含数据库、外部内容包、缓存、日志、密钥或服务端 JAR。

```text
协作前请先阅读 AGENTS.md、docs/architecture.md 与 docs/workflow.md，
遵守权责边界、核心库冷启与按改动范围实测验收规范。
```

## 仓库目录

| 路径 | 内容 |
| --- | --- |
| `scripts/` | ScriptAgent 服务端插件树，部署到服务端 `config/scripts/` |
| `stats-web/` | 独立服务器门户 Web（状态看板、股市行情 K 线、实时事件流、投稿审核、日志面板） |
| `email-service/` | 主服本地 QQ 邮箱验证码发信服务（`127.0.0.1:40150`，仅 `main` 分支） |
| `updater/` | 生产自动更新器（主服 `main` / 分服 `mdc-do`、运行中热更新与回滚） |
| `tools/` | 静态体检、冷启动/热重载调试工具（`mdt-dev.ps1`）、双服对比工具（`subserver-diff.py`）及菜单可视化预览（`tools/menu-preview/`） |
| `docs/` | 架构路由、工作流、设计原则/例外、调试运维手册与各系统现行文档 |
| `.scratch/` | 本地临时草稿箱（`.gitignore` 忽略，不入库） |

## 运行与开发跨平台说明

1. **JVM 游戏服务端（支持 Windows / macOS / Linux）**：Mindustry **v160.8** / MindustryX `prerelease-2026.11.28.B513` 与 ScriptAgent 3.4.0 可在多平台本地编译、冷启动、运行 PostgreSQL/H2 持久化自检及 `tools/menu-preview/`（Node.js）视觉预览。
2. **Windows 专属能力**：`tools/mdt-dev.ps1` 编排脚手架、`stats-web/server/*.ps1` PowerShell `HttpListener` 门户服务、`email-service/`、`updater/` 与 `wayzer/reGrief/trafficMonitor.kts`（依赖 Windows `netstat -e`）为 Windows / PowerShell 实现。跨平台交付时须如实注明受测环境及未覆盖的 Windows 专属项。
3. **部署与更新**：生产环境推荐使用 `updater/` 自动更新（保护 `scripts/data/`、`scripts/external-cp/`、`scripts/cache/` 与各服务配置），详见 [docs/deployment.md](docs/deployment.md)。

## 协作与文档入口

- **AI Agent 与核心红线**：[AGENTS.md](AGENTS.md)
- **贡献者指南**：[CONTRIBUTING.md](CONTRIBUTING.md)
- **系统架构、设计原则与模块路由**：[docs/architecture.md](docs/architecture.md)
- **统一工作流与文档纪律**：[docs/workflow.md](docs/workflow.md)
- **本地调试与排障手册**：[docs/dev-and-debug.md](docs/dev-and-debug.md)
- **生产部署与双服同步**：[docs/deployment.md](docs/deployment.md) · [docs/mdc-do-sync.md](docs/mdc-do-sync.md)
- **未决事项与变更日志**：[docs/backlog.md](docs/backlog.md) · [CHANGELOG.md](CHANGELOG.md)

## 快速验证（本地开发 / 提 PR 前）

```powershell
# 1. 静态体检（含断链与路径检查；Windows）
pwsh -NoProfile -File tools\mdt-dev.ps1 check

# 2. 冷启动全量验收（改动 .kts/.kt 后必跑；改 .kt 核心库必须加 -ClearCache）
pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold -SyncToServer

# 3. 涉及菜单（MenuV4 / MenuBuilder / MenuV2）改动时的视觉与布局自检
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/posts" -DebugOverlay -AutoStart -SyncToServer
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -InputFile .scratch\draft.msui -Title "草稿预览" -DebugOverlay

# 4. 只读对比主服/分服历史或候选提交（macOS / Linux / Windows 均可直接运行 python3）
python3 tools/subserver-diff.py --main main --sub mdc-do
```

## 许可与上游

本仓库是 [way-zer/ScriptAgent4MindustryExt](https://github.com/way-zer/ScriptAgent4MindustryExt) 的衍生项目，许可见 [LICENSE.md](LICENSE.md)。与 ScriptAgent 框架本体相关的问题请优先反馈上游。
