# AGENTS.md —— MDT DO / MDC DO 仓库 AI Agent 协作规范

适用范围：所有在本项目（开源仓 `QQQW114/ScriptAgent4MindustryExt-mdtdo` 或主维护工作区）协作的 AI Agent。

---

## 1. 定向启动与阅读方式（按影响范围按需读取，不强制限死篇数）

1. 先读本文件 `AGENTS.md`（掌握硬红线、权责边界与验收矩阵）。
2. 打开 [docs/architecture.md](docs/architecture.md)，通过**模块路由表**定位涉及的脚本目录、领域文档及「设计原则 / 系统例外 / 实现参考」对照表；同时支持在 `main` / `mdc-do` 场景按 [docs/mdc-do-sync.md](docs/mdc-do-sync.md) 评估双服影响。
3. **按任务影响范围精准读取相关领域文档与源码**：跨系统需求（如商店与抽奖、邮件与账号、经济与股票）应连读对应关联文档与源码，不硬限“固定只能读/改 1 篇文档”；但不要无目的地全仓乱读无关文件。涉及启停/编译/端口排查再读 [docs/dev-and-debug.md](docs/dev-and-debug.md)。
4. **对话节奏按任务实际需要决定**：不强制要求每次提交 PR 后必须结束或切换新对话；按清晰的 Issue / 子项边界推进即可。若多个对话并行开发且存在已提交任务需要汇总，可在任意会话执行整合与最新基线验证。

---

## 2. 改动分级、权责边界与信息分层

### 信息载体分工

| 信息类型 | 唯一存放位置 | 严禁做法 |
|---|---|---|
| 现行系统规范（行为/配置/命令/表结构/权威约束） | `docs/<系统>.md` | 禁止写开发过程、试错经过、测试流水账 |
| 较大改动的需求拆解与多步进度追踪 | **GitHub Issues**（用 `.github/ISSUE_TEMPLATE/`） | 禁止在 `docs/` 里建任务清单或进度跟踪文件 |
| 单次改动的动机、受测环境、验证数据与未覆盖边界 | **Git Commit & Pull Request** | 禁止在 `docs/` 按批次写流水账 |
| 面向运维/协作者的精炼变更摘要 | 根目录 `CHANGELOG.md`（每条 1–2 行） | 禁止写排查细节 |
| 开发中的测试计划、排查笔记、临时草稿 | **`.scratch/`**（已 `.gitignore`，不入库） | **绝对禁止提交进 `docs/`** |

### 决策权与概念区分（详见 [docs/architecture.md](docs/architecture.md#5-设计原则系统例外与实现参考)）

- **负责人把关**：全服方向调整、跨系统经济口径、改变全服货币体系（如负债/跨币种兑换/修改 `total_points` 统计模型）与权限边界变更。
- **需求方拍板**：局部玩法存在实质性体验/数值取舍时的方案选择。
- **Agent 自查代码解决**：同类菜单入口、已有服务/存储接口、技术实现细节与常规新增内容（例如遵循现行接口新增商店商品）。**严禁把某系统的局部例外（如签到负倍率可扣至 `0`、邮件 `staff:<uuid>` 双因子临时主体）私自推广为全服规则或套用到商店/其他模块**。
- **小改动**（单脚本 bugfix、文案、单参数微调、常规新增配置项）：直接开分支修改 → 按范围跑验收 → 交付/合入。
- **中/大改动**（新功能模块、跨多脚本协作、修改 `.kt` 核心库、新增数据库表、Web/更新器结构改动）：**先建立或关联 GitHub Issue** 明确目标与“明确不做”边界，分步交付时在 PR / 提交中用 `Refs #N` 关联进度并附验证结果与剩余项，不要提前关闭总单。

---

## 3. 硬性工程红线（安全、数据与编译底线）

1. **环境、远端写入与生产授权**：
   - 本地测试服目录（含主工作区 `mdtserver/` 或 `tools/dev-local.json` 配置的隔离目录）用于开发与自检；公开仓独立克隆不包含主工作区私有同步器/启动器，缺本机配套时应如实标明检查缺口；
   - **远端推送、整合与生产发布分开授权**：Agent 执行 `git push`、合并/创建 PR、推送 `main`/`mdc-do` 须依赖操作者明确授权，**严禁直推生产或操作生产目录**；仓库日常合入由有权限的协作者在通过对应验收后自行合并（紧急修复按团队约定处理），无需所有普通 PR 一律等待唯一负责人审批。
2. **核心库变更纪律**：
   - 默认不修改 `scripts/wayzer/vote.lib.kt` 与 `scripts/wayzer/lib/*.kt`（包含全局单例与持久化层，热重载会导致类重复定义与双实例）；
   - 确需修改时须先在 Issue 明确必要性，且**严禁热重载**，交付前必须执行清缓存冷启动验证（Windows：`pwsh -NoProfile -File tools/mdt-dev.ps1 verify -Mode cold -ClearCache`）。
3. **ScriptAgent 3.4.0 编译硬规则**：
   - **块注释内禁止出现字面量 `/*`**（SA 3.4.0 编译管线会静默截断 `.ktc` 产物，导致脚本显示 Enabled 但指令丢失）；
   - **SA 自定义事件必须用 `listenTo<T>`**（`listen<T>` 只挂 Arc 原生事件总线，监听自定义事件会静默失效）；
   - **跨脚本调用 `contextScript<T>()` 必须声明对应 `@file:Depends(...)`**，否则冷启动编译失败。
4. **Windows 脚本编码**：
   - 所有 `.ps1` 必须保存为 **UTF-8 with BOM**，且禁止使用全角弯引号；
   - 所有 `.bat`/`.cmd` 必须为 **纯 ASCII + CRLF**。
5. **凭据与运行数据绝不入库**：
   - 严禁提交或打印敏感凭据与运行态文件：`email-service/config.json`（真实配置）、`stats-web/web-config.json`（含真实凭据）、`mdtserver/server.properties`、`tools/dev-local.json`、`scripts/data/`、`scripts/cache/`、`scripts/external-cp/`、`stats-web/web-data/`、数据库文件与日志文件。
6. **已明确否决的需求（勿再提议或顺手实现）**：
   - 禁言拦截扩展到 `/r` 或私聊命令；
   - `/vote text` / `/vote sc` 增加冷却或敏感词过滤；
   - 玩家名规范化、同名冒充检测、或在投票文案追加 UUID/等级后缀；
   - IP 风控增加复杂行为语义规则（互骂/刷屏/票滥用判定）；
   - 自定义小音效切换至 Sound 通道或为此修改客户端；
   - 将游戏控制台 `6859` 端口暴露到公网（仅允许本机回环监听）。
7. **菜单改动必须可视化自检（AI Agent 专用）**：
   - 凡新增或修改任何 `MenuV4`（`MenuBuilder` / `MenuV2` / `wayzer/vote.lib.kt` 等现行菜单）的文案、颜色标记、按钮列数、宽/高、分页、滚动区或跨菜单跳转，交付前**必须**运行 `menu-preview` 渲染多视口 PNG 拼图并直接读图核对，同时复查 `lint.json`（视口越界、按钮文字裁切、无效颜色标签、叠窗残留等），详见 [tools/menu-preview/README.md](tools/menu-preview/README.md)。
8. **数据库线程与表结构**：
   - 游戏主线程 `HeadlessApplication` 禁止同步查库和写库。数据库操作切到 `Dispatchers.IO`，主线程只读取有界缓存，未命中时异步回填。
   - `MdtSettings` 只存系统标量配置。玩家状态、业务记录和结构化集合必须用独立业务表与索引，且禁用级联删除外键，详见 [docs/database-system.md](docs/database-system.md)。

---

## 4. 长期文档防退化纪律（机器自动拦截）

<!-- doc-lint-disable -->
为保证任何后续协作者都能直接读懂文档，以下规则由 `tools/mdt-dev.ps1 check` 自动检查（格式与断链检查不能替代设计判断，仅作基线护栏）：

1. **只写现行事实**：文档只描述当前生效的行为、配置、命令与代码位置；删掉旧逻辑时提取仍有效约束后删除历史开发日记。
2. **禁止写入会话与 Agent 黑话**：严禁出现子 Agent 角色名或内部会话代号（如 `Lead`、`punish-docs`、`docs-diag`、`task-N`、`第X批`、`方案 A/B/C`、`Q1/N1/D1`、`已闭环基线`、`待某某回写`、`本轮实测`）。
3. **禁止新建过程文档**：禁止在 `docs/` 下创建 `*-test-plan.md`、`*-audit.md`、`*-report.md`、`temp-*.md`、`doc-sync-*.md`、`*-changelog.md`、`scripts-maintenance.md` 等文件；临时内容放 `.scratch/`。
4. **禁止写入本机绝对路径与断链**：文档一律使用仓库相对路径，禁写 `C:\Users\...`、旧归档目录 `.agents/` 等；明确标注的源码/文档路径与 Markdown 相对链接必须存在且可解析。
5. **保持精简与登记**：`docs/backlog.md` 仅留未完成项（完成后直接删除，禁留 `✅`）；新增系统文档必须同步登记到 `docs/architecture.md` 的模块路由表；单篇文档建议不超过 400 行。
<!-- doc-lint-enable -->

---

## 5. 跨平台工具作用域与按改动范围验收矩阵

> **核心定位（必读）**：`tools/mdt-dev.ps1 check`（及跨平台静态检查）**只做轻量文本/正则/断链扫描，完全不运行 Kotlin / ScriptAgent 编译器，也不启动服务端**。**绝禁止用 `check PASS` 替代服务端冷启动验收。**  
> **跨平台报告口径**：JVM 服务端脚本编译冷启与菜单渲染支持 Windows 与 macOS/Linux；`tools/mdt-dev.ps1`、`stats-web/server/*.ps1`、`email-service/` 与 `updater/` 属于 **Windows / PowerShell** 套件。交付报告必须写清：**受测提交/分支、操作系统、数据库类型、检查范围、以及未在本机实测的平台或模块缺口**（未实测平台严禁宣称通过）。

| 本次改动范围 | 必跑验收项 | 交付前必须贴出的实测证据 |
|---|---|---|
| **任意 `.kts` 脚本改动** | 静态检查 + **真实冷启动** | 启动汇总（`出错0`）、可解析 `scriptdiag count`（`失败0`）、实际完成的 `sa listFailed`（空） |
| **`.kt` 核心库改动**（`wayzer/lib/*.kt`、`vote.lib.kt`） | 静态检查 + **清缓存冷启动**（`-ClearCache`） | 同上 + 明确已清缓存全量重编（严禁热重载） |
| **菜单 UI 改动** | 脚本冷启动验收 + **`menu-preview`** | 输出目录路径、直接读图核对结论与 `lint.json` 复查结果 |
| **`stats-web` / `email-service` 改动** | 静态检查 + **`smoke-web` / `smoke-email`** | Windows 跑对应冒烟；macOS/Linux 如用同构脚本验证须注明“PowerShell 服务端未实测” |
| **分服 `mdc-do` 同步/双服差异** | **`diff-subserver` / `tools/subserver-diff.py`** + 分服冷启动 | 主服独有/两服定制/待同步清单、两服各自验证状态 |
| **纯文档 / 纯非脚本工具改动** | 静态检查（含断链检查） | **显式写明**：本次未改动任何 `.kts`/`.kt`，豁免冷启动 |

```powershell
# Windows 标准命令（tools/mdt-dev.ps1）：
pwsh -NoProfile -File tools\mdt-dev.ps1 check
pwsh -NoProfile -File tools\mdt-dev.ps1 verify -Mode cold [-ClearCache] [-SyncToServer]
pwsh -NoProfile -File tools\mdt-dev.ps1 smoke-web
pwsh -NoProfile -File tools\mdt-dev.ps1 smoke-email
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/posts" -DebugOverlay -AutoStart
pwsh -NoProfile -File tools\mdt-dev.ps1 diff-subserver -MainRef main -SubRef mdc-do
```

完整协作流程、PR 规范与分服同步规则见 [docs/workflow.md](docs/workflow.md) 与 [CONTRIBUTING.md](CONTRIBUTING.md)。
