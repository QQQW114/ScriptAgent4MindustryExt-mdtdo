# GitHub Copilot Instructions

本仓库唯一权威 Agent 规范位于 [AGENTS.md](../AGENTS.md)，开始任何任务前请先完整阅读。

1. 接到任务第一步：运行 `python tools/mdt-dev.py context` 查看版本、环境、并行任务与分服状态（首次在本机克隆先跑 `python tools/mdt-dev.py doctor` / `setup`）。
2. 查规则与能力入口：见 [设计原则与例外](../docs/architecture.md#5-设计原则系统例外与实现参考) 与 [能力索引与模块路由](../docs/architecture.md#4-模块与领域文档路由表)。
3. 严守 [AGENTS.md](../AGENTS.md) 中的工程红线、授权边界与强制验收矩阵（`check` 不替代冷启动）。
