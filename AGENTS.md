# AGENTS.md —— MDT DO / MDC DO 开发总入口

本项目统一维护 **MDT DO**（主服，含 QQ 邮箱验证与 `email-service`）与 **MDC DO**（分服，无邮箱强验证，共用游戏内邮件与通用玩法）的服务端插件脚本、门户 Web、生产更新器与调试工具链。两服统一维护 `main` 源码，运行角色和本地配置独立。

## 1. 上手与查询顺序

1. **查看上下文**：接到任务第一步运行 `python tools/mdt-dev.py context`（已汇总当前分支、运行环境与并行任务，无需为摸底重复运行 `discover`）；首次在本机克隆先运行 `python tools/mdt-dev.py doctor` / `setup`。
2. **查规则与能力**：设计原则与例外看 [设计原则与例外](docs/architecture.md#5-设计原则系统例外与实现参考)；按想法查现有能力看 [面向需求的能力索引](docs/architecture.md#面向需求的能力索引按想法速查) 与 [模块路由表](docs/architecture.md#4-模块与领域文档路由表)；本地启停与编译排障看 [调试手册](docs/dev-and-debug.md)。
3. **并行开发与收尾**：新任务用 `python tools/mdt-integrate.py start-task --name <任务名>` 创建隔离工作树，完成后按 §5 验收、本地提交并运行 `python tools/mdt-integrate.py mark-ready`；整合用 `python tools/mdt-integrate.py integrate --verify`；双服共用源码，分别核验运行角色和配置（见 [双服角色与配置规范](docs/mdc-do-sync.md)，禁用旧式整目录覆盖分服）。

## 2. 决定权与授权边界

- **项目负责人决定**：全服方向、跨系统经济或权限规则变更；**当前需求方决定**：局部玩法存在实质取舍时；**Agent 自决**：同类入口、接口与技术实现，先查源码确认后直接落地。
- **远端与生产授权**：本地提交、任务整合、远端写入（推送/PR/Issue/标签）与生产服操作（更新/回滚）彼此独立；写入远端与操作生产服分别须操作者明确授权，禁止擅自直推 `main`，详见 [合并与授权](docs/workflow.md#合并与授权)。

## 3. 硬性工程红线

1. **凭据与运行数据绝不入库**：严禁提交或打印 `email-service/config.json`、`stats-web/web-config.json`、`mdtserver/server.properties`、`tools/dev-local.json`、`scripts/data/`、`scripts/cache/`、`scripts/external-cp/`、`stats-web/web-data/`、数据库与日志。
2. **`.kt` 核心库禁热重载**：默认不改 `scripts/wayzer/vote.lib.kt` 与 `scripts/wayzer/lib/*.kt`；确需修改须先开 Issue，**严禁热重载**，必须清缓存冷启动全量验收。
3. **SA 3.4.0 编译三规则**：块注释内禁止字面量 `/*`；SA 自定义事件必须用 `listenTo<T>`（`listen<T>` 只监听原生事件）；跨脚本 `contextScript<T>()` 必配 `@file:Depends(...)`。
4. **主线程零阻塞 IO 与独立表**：`HeadlessApplication` 禁止同步查写库，数据库事务切 `Dispatchers.IO` + 主线程有界缓存；`MdtSettings` 仅存系统标量，玩家状态与结构化集合建独立业务表与索引（见 [数据库文档](docs/database-system.md)）。
5. **菜单改动必须可视化自检**：凡新增或修改 `MenuV4` / `MenuBuilder` / `PagedMenuBuilder` / `MenuV2` 文案、色标、布局、分页或跳转，交付前必须运行 `tools/mdt-dev.ps1 menu-preview` 渲染多视口 PNG 拼图并直接读图核对，同时复查 `lint.json`（见 [tools/menu-preview/README.md](tools/menu-preview/README.md)）。
6. **编码与已否决需求**：`.ps1` 须 UTF-8 with BOM（禁全角弯引号）；`.bat`/`.cmd` 须纯 ASCII + CRLF。以下 6 项已明确否决，勿再提议或实现：禁言扩至 `/r` 或私聊；`/vote text`/`/vote sc` 加冷却或敏感词过滤；玩家名规范化/同名冒充检测/投票追加 UUID 或等级；IP 风控加行为语义规则；自定义小音效切 Sound 通道或改客户端；将 6859 控制台端口暴露到公网。
7. **双服隔离与角色契约**：角色由可信的本地启动配置确定，不得由玩家、命令或数据库的运营开关改变。主服必须保留邮箱强验证，分服不启用该功能；账号与业务数据库、运营参数、门户及运行数据始终分别管理。影响角色或双服公共行为时，必须使用同一源码在 `main` / `sub` 两套隔离环境独立验收；角色迁移须冷启动，并记录受测角色期望值和实际启动值一致。

## 4. 文档防退化纪律（机器拦截）

<!-- doc-lint-disable -->
文档只写现行事实，删旧逻辑同步删旧描述；严禁写入会话/Agent 黑话（`Lead`、`task-N`、`第X批`、`方案 A/B/C`、`本轮实测`、`已闭环基线`）、本机绝对路径（`C:\Users\...`、`.agents/`）及过程文档（`*-test-plan.md`、`*-audit.md`、`*-report.md`、`temp-*.md`，临时内容放 `.scratch/`）；`docs/backlog.md` 仅留未完成项；新增系统文档须登记到 `docs/architecture.md` 路由表，单篇建议 ≤ 400 行（超 450 行告警）。
<!-- doc-lint-enable -->

## 5. 强制验收矩阵

> 正式冷启动及存储验收优先使用独立 PostgreSQL 测试库（不连生产，不以仅声明驱动的配置代替 PostgreSQL 实测）；如当前环境无法运行 PostgreSQL，可显式使用 `--allow-h2-fallback`（PowerShell：`-AllowH2Fallback`）降级执行 H2 冷启动验收，并在摘要与交付说明中诚实标注未测 PostgreSQL。

> **`check` 仅做秒级文本/路径预检，不编译 Kotlin 也不启动 JVM，绝不可替代服务端冷启动验收。**

| 改动范围 | 必跑验收命令（主入口 `python tools/mdt-dev.py`，Windows 后端亦可用 `tools/mdt-dev.ps1`） | 交付实测证据 |
|---|---|---|
| **任意 `.kts` 脚本** | `check` + **`verify --mode cold`**（或 `mdt-dev.ps1 verify -Mode cold`） | 启动汇总 `出错0`、`scriptdiag count` `失败0`、`sa listFailed` 空 |
| **`.kt` 核心库** | `check` + **`verify --mode cold --clear-cache`**（严禁热重载） | 同上 + 注明已清缓存全量重编 |
| **菜单 UI** | 以上冷启动验收 + **`tools/mdt-dev.ps1 menu-preview`** | 输出目录、直接读图核对结论与 `lint.json` 复查结果 |
| **`stats-web` / `email-service`** | `check` + **`tools/mdt-dev.ps1 smoke-web` / `smoke-email`** | 隔离冒烟 `PASS` 结果 |
| **纯文档 / 纯 `tools/` 非脚本工具** | `check`（`mdt-dev.py check` 与 `mdt-dev.ps1 check`） | 显式声明未改 `.kts`/`.kt`，豁免冷启动 |

双仓注意：嵌套开源仓改动 `scripts/` 后，须切回主工作区或配置 `tools/dev-local.json` 并加 `--sync-to-server`（`-SyncToServer`）跑真实冷启动。完整协作细则见 [docs/workflow.md](docs/workflow.md) 与 [CONTRIBUTING.md](CONTRIBUTING.md)。
