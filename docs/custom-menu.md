# 自定义菜单（160.1 服务端下发菜单）：尝试、回退与参考实现

> **AI Agent 改菜单必用：菜单可视化渲染与自动体检（`tools/mdt-dev.ps1 menu-preview`）**
>
> 人类维护者可以直接进游戏查看菜单，但 AI Agent 改完或新增 `MenuV3` / `MenuV2` / `MenuBuilder` 页面后，**不要凭源码猜测排版**，必须运行：
> `pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/posts" -DebugOverlay -AutoStart`（支持 `-Clicks` 多步翻页点击、`-Mobile` 移动端缩放、`-Suite v3` 批量回归与 `-InputFile draft.msui` 离线预览），
> 然后直接读取 `.scratch/menu-preview/<时间>/frame-*-sheet.png` 与 `lint.json` 核对实际渲染效果、视口溢出、按钮折行裁切与坏色标。详见 [../tools/menu-preview/README.md](../tools/menu-preview/README.md)。

> **2026-09-19 补充：跨菜单"返回上一页"（`MenuNav`）**
>
> 问题：帮助菜单（`coreMindustry/menu.kts`）等入口用 `RootCommands.handleInput` 打开其它系统菜单
> （`/posts`、`/wiki`、`/achievements`），这些系统自己的"返回/关闭"只会关掉自己，回不到入口那页。
>
> 做法：新增模块库 `coreMindustry/lib/menuNav.kt`，提供 `MenuNav.push(player, label) { 重开上一页 }` /
> `peek` / `take` / `clear`：
> - 入口菜单在跳转**之前** push（帮助菜单已接入 `/posts`、`/wiki`、`/shop`、`/skill` 与各条目列表页，
>   回归动作是"重开同一页/同一分页"）；
> - 目标菜单用 `MenuNav.peek` 决定是否渲染 `返回` 按钮，点击时 `take` 取出并执行动作；
> - 每玩家**单层**（后进覆盖）、**TTL 3 分钟**，`push/peek` 时顺带清理过期项，不注册监听器，内存 O(在线玩家)；
> - 没有来源菜单（玩家自己敲指令进来）时 `peek` 为空 → 保持原来的单个"关闭"，行为不变。
>
> 已接入目标页：帖子分区页、Wiki 列表页、成就页。
>
> **旧式菜单（`MenuBuilder`/`Call.menu`）怎么用（2026-09-19 定稿：最小口径）**：
> - **入口记父页**：`MenuNav.push(player, "返回XX") { 重开父页 }`，放在跳转指令之前；
>   若入口回调里要执行指令，用 `launch(Dispatchers.game) { ... }` 执行，避免回调被目标菜单挂住。
> - **目标菜单各加一行**：`if (MenuNav.peek(player) != null) option("返回") { MenuNav.take(player)?.let { it.action() } }`
>   —— 已接入：技能菜单、商店列表、帮助菜单的条目列表页（后者优先回上一页、否则维持旧口径回帮助首页）。
> - **不要**在共享菜单库（`menu.lib.kt`）里做"给所有旧式菜单统一追加返回"的全局改造：曾试过一次，
>   因把脚本作用域的 `launch` 写进模块库导致 `coreMindustry` 编译失败并级联到全部依赖脚本。共享库只放通用能力，跨菜单导航这类需要脚本作用域的东西留在 `.kts`。
>
> **⚠️ 两个已踩的坑（2026-09-19 用户实测）**：
> 1. **从旧式聊天菜单跳进 MenuV3 页面时，旧菜单不会自动收掉**：旧式 `MenuBuilder.sendTo` 是在回调返回后才
>    `finally { close() }`，而 `/posts`、`/wiki`、`/achievements` 这类命令会在回调里一直 await 新对话框 →
>    旧聊天菜单（连带它自己的"返回"）残留在屏幕上，形成"两个不同样式的返回"。
>    修法：**把跳转命令丢到 `launch(Dispatchers.game)` 执行**，让原回调立刻返回。
>    注意 v160 的旧式 `Call.menu`（非 follow-up）在服务端没有隐藏接口（`Menus.hideFollowUpMenu` 只认 follow-up），
>    事后收不掉，只能避免叠加。
> 2. **MenuV3 的"返回"必须先 `close()` 当前菜单再打开上一页**，否则新菜单会叠在旧对话框上（旧对话框已失效但仍在画面里）。
>
> **⚠️ 原版对话框自带的"返回"大按钮（去不掉，别重复放）**：`Menus.menuBuilder` 在客户端建对话框时**无条件**执行
> `dialog.addCloseButton()`（`mindustry/ui/Menus.java:58`），而 `BaseDialog.addCloseButton()` =
> `buttons.button("@back", Icon.left, this::hide).size(210f, 64f)`（`mindustry/ui/dialogs/BaseDialog.java:73-82`）——
> 就是每个 MenuV3 页面底部那个左箭头大按钮。服务端能下发的 `MenuBuilder` 字段只有
> title/hideOnClick/hideExisting/fillScreen/token/id/ui（见 `ui/builder/MenuBuilder.java`），**没有任何开关能关掉它**；
> MindustryX 的 patch 列表也没有改动这一行。所以约定：**MenuV3 页面不要再自己加"关闭"按钮**，
> 退出统一用原版那个；跨菜单跳转的按钮命名为 **"返回上一页"**，避免两个按钮都叫"返回"。
> 玩家点原版大按钮时，客户端会回传一个只带 token 的 `MenuResult`（`Menus.java:66-74`），
> 本项目 `MenuV3.dispatch` 会走"无匹配 id → onCancel + 结束会话"分支，所以会话能正常收尾。
> 3. **反向同理：MenuV3 页面里打开旧式菜单（`MenuBuilder`/`Call.menu`）也必须先 `close()`**——旧式菜单不会顶掉
>    服务端对话框，两个菜单会同屏，旧菜单自带的"返回"就成了"堆叠之外的多余按钮"。
>    2026-09-19 实测中招的是 `wiki.kts` 阅读页的"最近修改"；论坛各入口此前已写 `close()` 所以没露出。


> **现行状态**：全服业务菜单已统一迁移至 `MenuV4`（`coreMindustry/lib/menuV4.kt`、`menuV4Theme.kt`、`menuV4Components.kt`、`menuV4Textures.kt`）与多级栈式 `MenuNav`（`coreMindustry/lib/menuNav.kt`，深度上限 5、TTL 3 分钟），逻辑尺寸交由客户端原生 `Scl.scl()` 缩放，`coreMindustry/lib/menuV3.kt` 已移除。`coreMindustry/menu.lib.kt`、`coreMindustry/menu.new.kt` 与 `wayzer/vote.lib.kt` 保持冻结兼容，仅服务于 `mapScript/*` 与轻量投票弹窗。新增或修改菜单时须遵守原版约束：`monoLabel`/`techLabel` 禁止内联色标；小尺寸图文按钮走 `iconTextButton()` / `preferSmallIcon()` 避免 30 sp 图标压字；纯图标按钮走 `imageButton()`；`pane` 内列表/网格使用 `responsiveListColumn()` / `responsiveGrid()`（嵌套单比较 `condition`，勿放无约束 `WrapTable`）；`/shop` 由 `wayzer/user/shopList.kts` 的 `registerShopTab` 提供统一标签页承载。

## 结论（2026-09-13 更新）

- 2026-09-12：自研的 `coreMindustry/lib/customMenu*.kt` 在四个入口（wiki/帖子/商店/成就）实测失败
  （按钮缩放异常、界面适配不了、缺失贴图），当日全部回退。
- 2026-09-13：找到并落地参考实现 `MenuV3`——它把布局、等宽、补空行、滚动、条件渲染都封装好了，
  **正是上次失败的根因所在**；编译与跨模块使用均已验证通过。菜单更新可以在这个基础上重启。

**回退原因（用户实测，2026-09-12）**：

1. **按钮缩放问题** —— 组件尺寸在客户端表现异常；
2. **界面适配问题** —— 布局无法稳定适配；
3. **缺失贴图** —— 需要的贴图在客户端不存在。

用户原话概括："实际几乎全是问题"。

## 回退了什么

- 删除新增库文件：`coreMindustry/lib/customMenu.kt`（会话层）、`coreMindustry/lib/customMenuParts.kt`（渲染件）。
- `wayzer/user/shopList.kts`、`wiki.kts`、`forumPosts.kts`、`achievement.kts`
  四个脚本整体还原到接入之前的版本（即 `3a0e5ef` 时的内容），保留原有聊天菜单实现。
- 复测：冷启动 `共找到158脚本,加载成功154,启用成功149,出错0`，与接入前完全一致。

## 上游能力（留档）

- **这是 v160 原版能力**：`mindustry/ui/builder/*`（`MenuBuilder`/`MenuResult`/`UiBuilder`/`UiTreeBuilder`/`UiDslParser`/
  `UiHotReload`/`UiKey`/`UiStyleLookup`）在**官方 Mindustry 仓库**里就存在，
  MindustryX 的 `patches/` 也没有改它 → 任何 **v160+ 客户端**都能渲染，不需要装 Mod。
- 下发：`Call.menuBuilder(con, menuId, token, title, hideOnClick, hideExisting, fillScreen, NodeBuilder)`
- 组件：`UiBuilder` 静态工厂 `table()/label()/button()/imageButton()/field()/check()/slider()/space()/buttonTable()/pane()/stack()`
- 回传：`Call.menuBuilderChoose(player, menuId, MenuResult)`；服务端 `Menus.menuBuilderListeners.get(menuId).get(player, result)` 派发，
  同时 fire `EventType.MenuBuilderOptionChooseEvent`
- `MenuResult` 字段：`token`、`result`（被点按钮 id，关闭时为 null）、`values`（输入框/滑条/开关的值）
- 局部更新：`MenuBuilder.update(player, elementId)` → `Call.menuBuilderUpdate(con, id, elementId, node)`，
  用于只换掉某个带 `id` 的节点，不必整页重发。

**关键约束**：`menuId` 是**客户端 `menuBuilderListeners` 数组的下标**，不是业务编号；
`Menus.registerMenuBuilder` 只增不删，所以**全局只能注册有限次**（原实现用"监听器池 + 全局递增 id + token 校验"处理，
`MenuV3` 落地时同样按 token 路由，见下文）。

## 实现期技术踩点（对写其它脚本同样有效）

1. **脚本（`.kts`）之间不能互相 import 顶层函数**：跨脚本只能走 `contextScript<T>()`；
   只有 `lib/*.kt` 是可被 import 的普通 Kotlin 代码（配合 `+IMPORT DefaultImport <模块>.lib.*`）。
   最初把会话层写成 `coreMindustry/customMenu.kts` 时，业务脚本 `import coreMindustry.sendCustomMenu` 全部解析失败。
2. `UiBuilder.table()/button()/label()` 是 **Java 静态方法**，Kotlin **不会**当带接收者的 lambda：
   只能 `val t = table(); t.xxx()`，不能写 `table { }`。
3. `LabelBuilder` 只有 `labelAlign("left"|"right"|"center")`，**没有** `left()/right()`（那是 cell 属性 `align`）。
4. 参数名不要叫 `build`：K2 分析器与 `kotlin.collections.build` 冲突，抛
   `FileAnalysisException ... FirNamedFunctionSymbol kotlin/collections/build found`。
5. `RootCommands.handleInput(...)` 与 `Player.hasPermission(...)` 都是 **suspend**，菜单回调不是挂起上下文，
   必须 `launch(Dispatchers.game) { ... }`，或把判断提前到 suspend 调用方。
6. Kotlin 支持**嵌套块注释**：注释正文里出现 `/*` 会被当作嵌套开始，导致 `Unclosed comment`。

## 2026-09-13：参考实现 `MenuV3` —— 布局问题有解了

用户提供了一份参考脚本（`menu.ui.kt`，`package coreMindustry`，460 行），是 `coreMindustry.MenuV3` +
`MenuV3.renderPaged` 的完整实现：**把 v160 的原生菜单 API 包成带布局引擎的 DSL**。已按它落地为
`coreMindustry/lib/menuV3.kt`（与既有 `coreMindustry/menu.new.kt` 的 MenuV2 并存，互不冲突）。

**来源说明（重要）**：该文件**不在上游 ScriptAgent 的任何 ref 里**（blob `53151fc…` 在
`git rev-list --all --objects` 中查不到）。上游 8.0 HEAD（`ad56edc`）的 `coreMindustry/menu.new.kt`
仍是旧 `Call.menu` 体系的 `MenuV2`。所以它是第三方/分支的演进版本，**按"自维护文件"处理**，不指望上游合并。

### 它为什么能解决"按钮缩放 / 错位 / 比例失调"

对照 Mindustry v160 源码（`work/core/src/mindustry/ui/builder/UiTreeBuilder.java`、`UiBuilder.java`）确认了机制：

1. **固定内容宽度**：`rootWidth = 520f`，根表 `.width(rootWidth).fillX()`，几何是确定的；
2. **每行单独包一层 Table**：外层表按行 `row()`，行内自成一张表 → 列宽不会跨行互相影响
   （旧实现一张大表混排，正是"错位"的根因）；
3. **显式等宽**：`columnWidth = rootWidth / columns - cellPad*2 - 1f`，落到 **cell 宽度**
   （`NodeBuilder.width()` 在运行时是 `Cell.width`）+ `fillX()`；
4. **不满行补空**：用 `space().width(columnWidth)` 占位 → 修掉"最后一个按钮被拉宽"的经典问题；
5. **固定 `optionHeight = 50f`、`cellPad = 4f`**：所有按钮同高同边距，缩放一致；
6. **溢出交给 pane**：内容包在 `ScrollPane`（`.growY().growX()`）里；`MenuBuilder.fillScreen` 默认 true，
   参考实现没有关掉（上游注释明确："大型复杂菜单必须为 true"）；
7. **文本换行**：`label(...).wrap()` + `labelAlign`，`msg` 单独占一行；
8. **客户端自适应**：`condition("portrait" / "landscape" / "width>=N")` 在**客户端**求值，
   不满足的节点直接不构建（无需重发菜单）；
9. **单选组**：`group("name")`，同组互斥且等宽同行；图标按 `btn.add(icon).size(32f)` 由原版排版。

### "缺失贴图"能缓解到什么程度

贴图解析走 `UiTreeBuilder.findDrawable(name, placeholder)`，回退链是
**atlas → `Icon.icons` 图标名 → `placeholder(...)` → `"nomap"`**。所以：

- 传一个不存在的 region 不会再让整个组件变形/空白，会退化成占位图；
- 图标名可以直接用原版图标名（`Icon.icons`），比自定义 region 安全得多；
- `image(region, size)` / `option(icon=…)` 都带显式尺寸，不会因缺图把布局撑坏。

结论没变的部分：**真正要显示的贴图必须客户端确实存在**——这是内容问题，不是布局问题；
工程上应只用原版 region/图标名，必要时显式给 `placeholder`。

### 落地时必须改的两处（已改）

1. **文件位置必须是 `lib/`**：实测把文件放在模块根目录（`coreMindustry/menuV3.kt`）时，
   探针脚本报 `Unresolved reference 'MenuV3'` —— 模块根 `.kt` 只对声明了
   `+DEPENDS coreMindustry module` 的脚本可见（例如 `wayzer/cmds/mapsCmd` 依赖 `coreMindustry/menu`），
   而 `lib/**` 才是对所有脚本可见的公共库（模块元数据里有 `+IMPORT DefaultImport coreMindustry.lib.*`）。
   最终位置：`coreMindustry/lib/menuV3.kt`，`package coreMindustry` 保持不变。
2. **回调注册不能按会话做**：v160 的 `Menus.registerMenuBuilder` 只往 `menuListeners` 数组尾部追加、
   **从不移除**，返回下标即回调 id。参考实现是"每个 MenuV3 实例注册一次"，会话结束后监听器仍被数组强引用，
   长期运行会无界增长。`MenuBuilder` 的字段注释写明 *"id 可以复用，只要按钮结果键唯一"*、`token` 就是给回调
   识别会话用的，因此改为：**全局只注册一次**（`sharedMenuId`，`lazy` + `runCatching` 兜底 -1），
   每次 `send()` 生成唯一 `sessionToken` 放进 `MenuBuilder.token(...)`，回调按 `result.token` 路由，
   `close()` 时 `releaseSession()`，同一玩家新开会话时回收旧会话。副作用是**过期点击会被忽略**（比原来更安全）。

### 验证（2026-09-13，X37 基线 + 清空编译缓存的全量重编译）

用两个**仅存在于测试副本**的探针脚本，把打算采用的调用姿势全部写了一遍
（`title/msg/rootWidth/cellPad/optionHeight/label/column/option/space/group/field/check/image/pane/condition/renderPaged/
`MenuResult.stringOrNull·floatOrNull·booleanOrNull``）：

| 场景 | 结果 |
| --- | --- |
| 文件放模块根目录 + 探针 | ❌ `Unresolved reference 'MenuV3'`（证明根目录 `.kt` 对无元数据依赖的脚本不可见） |
| 文件移到 `lib/` + coreMindustry 探针 | ✅ `158/154/149/出错0` |
| 再加 wayzer 模块探针（跨模块使用） | ✅ `159/155/150/出错0` |
| 去掉探针、真实脚本集全量重编译 | ✅ 全量编译加载出错 0 |

未覆盖边界：**真实客户端的观感（缩放/适配/图标是否齐全）必须由玩家侧实测**，
本轮只做到"编译通过 + 机制有源码依据"。

### 已接入的页面（2026-09-13）

| 页面 | 文件 | 版式口径 |
| --- | --- | --- |
| 成就页 | `wayzer/user/achievement.kts`（`showAchievementPage`） | 小页：`fillScreen=false` 居中、**无滚动**（整页一次渲染 + 翻页）、`rootWidth=440`、超时 300 秒 |
| Wiki 列表 / 阅读页 / 最近修改 / 格式帮助 | `wayzer/user/wiki.kts` | 阅读风：`fillScreen=false` + 内容限宽 `780`（正文滚动区高 `400`）；**只有正文进滚动区**（滚动条不再挤压按钮）、正文左对齐 + 自动换行；按钮按行分组；超时 30 分钟 |
| 帖子分区 / 列表 / 阅读页 / 评论 | `wayzer/user/forumPosts.kts` | 内容限宽 `860`（正文滚动区 `340`、评论滚动区 `380`）；正文/评论进滚动区；点赞·评论·管理按钮分行分组、按钮变小；超时 30 分钟 |
| 最近玩家列表 / 搜索结果 / 离线详情 | `wayzer/ext/playerInfoTripleTap.kts` | `fillScreen=false`、`rootWidth=540`；列表与搜索结果都用显式 `pane(260f)` 滚动、列表每页 25 条（搜索上限 30 条，避免超 32KB 发包上限）；`field` 输入关键字搜索（玩家名/短ID/UUID/IP），结果页按 uid/uuid 去重并高亮命中片段；跳转前先 `close()`；列表超时 300 秒、详情 120 秒 |

### 客户端缩放与移动端（2026-09-13 第三次补充）

- **菜单尺寸不吃客户端的 `Scl.scl()`**：`UiTreeBuilder.applyCellProp` 把下发的数值直接填进
  `cell.width/pad/height`，原版 UI 的 `Scl` 缩放只作用于组件内部（字体、按钮样式）。
  所以同一份 `rootWidth` 在不同 UI 缩放的设备上比例完全不同：玩家实测窗口 2560×961 的 scl≈1.07，
  安卓手机常见 0.45~1.2；窄屏（手机竖屏 720px 宽）下 860px 甚至会超过物理宽度。
- **DSL 里没有"按 scl 缩放"的键**：`UiKey` 无 scaledWidth 之类；`scaling` 键是 `Image.setScaling`
  （fit/fill/stretch/none），与 UI 缩放无关。
- **两个可用的客户端钩子**：①服务端可读的 `NetConnection.mobile`（判断安卓/移动端）；
  ②`condition("portrait"|"landscape"|"width>=N")`——**在客户端求值**，
  其中 `width/height` = `场景尺寸 / Scl.scl(1f)`（逻辑值，见 `UiTreeBuilder.evalCondition`）。
- 落地：`MenuV3.uiScale`（默认 = `defaultScale(player)`：移动端 `MOBILE_SCALE = 0.85f`、桌面 1.0），
  乘到 `rootWidth` / `optionHeight` / `cellPad` / `pane` 高度 / `image` 尺寸上；页面 DSL 可覆盖，取值区间 0.6~1.4。
  手机竖屏 720px 宽时 860→731，仍能塞下。
- 若要更强的自适应（按屏幕宽窄下发两套尺寸）：`condition` 可行，但两套的按钮回调 id 必须互不冲突
  （`option()` 生成的是递增 id），需要给每套加前缀并分别注册回调——成本明显更高，暂未做。

### 2026-09-13 第二次修正：宽度必须写在"行"上（源码级结论）

玩家截图实测"关闭按钮 2524px 宽（屏幕才 2560）、正文贴屏幕最左且不换行"的根因**不是** `fillX`：

1. `Menus.menuBuilder` 执行的是 `UiTreeBuilder.build(dialog.cont, 根节点)`——它把根节点的**子项直接加进 `dialog.cont`**，
   根节点自己的属性只会走 `applyTableProp`，而该方法**只认 `background` / `margin` / `align`**
   （Mindustry 官方源码 `core/src/mindustry/ui/builder/UiTreeBuilder.java` 第 40-75、270-277 行）。
   → **写在根节点上的 `width()` / `fillX()` / `growX()` 全部被静默丢弃**；第一轮"去掉根表 fillX"的改动因此毫无效果。
2. `fillScreen=true` → `Menus` 里 `dialog.setFillParent(true)` → 对话框 = 整个窗口；于是每行 `growX()` 被撑到窗口宽，
   单列按钮（`growX`）变成整屏宽按钮，而显式 `width()` 的按钮（多列行）不受影响、由行的默认居中排布——
   这正好解释了截图里"三列翻页行居中正常、单列按钮却铺满屏幕"的割裂现象。
3. `arc.scene.ui.Dialog.show(Scene)` 会 `pack()` + `centerWindow()`（javap 反汇编确认），
   所以 `fillScreen=false` 得到的是**尺寸跟着内容走、居中、不随窗口大小变化**的面板。

修正（`coreMindustry/lib/menuV3.kt`）：

- `buildTable(source, tableWidth)`：宽度写在**每一行**的 cell 上（`UiBuilder.table().width(tableWidth)`），不再 `growX()`；
  行的横向居中靠根节点的 `align("center")`（唯一生效的根属性 → 落到 `dialog.cont.align`）。
- `pane()` 的滚动内容宽度 = `tableWidth - cellPad*2 - 24`（给滚动条留位）；`condition {}` 同样按 `rootWidth` 限宽。
- `space()` 占位行高度改为与按钮一致（`optionHeight`）：本页条目不足时补齐行的真实高度一致，
  翻页时下方的按钮不再上下跳动（原来占位行只有 8px）。
- `fillScreen` 默认改为 `false`；Wiki / 帖子页显式 `false`（成就页本来就是 `false`）。
- 按"占的面积大一些"调尺寸：Wiki `780` / 正文 `400`；帖子 `860` / 正文 `340` / 评论 `380`。

**高度预算（写新页面必看）**：`fillScreen=false` 时对话框按内容 `pack()` 且**不会自动收缩**。
成本估算：一行按钮 ≈ 58（按钮 50 + 内边距 8），标题条 ≈ 40，`msg` 每行 ≈ 24。
总高控制在 **900 以内**（当前实测窗口 2560×961），否则底部按钮会被挤出屏幕。
当前最高的页面是帖子阅读页（管理员视角）：40 + 96 + 348 + 5 行按钮 290 ≈ 774。

要点与坑：

- **根节点属性会被丢弃**：菜单根节点上写 `width/fillX/growX` 一律无效（只有 `align/background/margin` 生效），
  宽度必须写在行 / 子节点上。详见下一节"第二次修正"。
- **滚动条会吃宽度**：`ScrollPane` 的滚动条占在内容右侧，凡是"按钮和正文在同一个滚动容器里"的写法都会让按钮左右不对称。
  正确做法是**只把正文/评论放进 `pane(...)`**，按钮放在 `pane` 外面。
- **长文本必须 `wrap`**：`MenuV3.label(text, align, wrap = true)`（2026-09-13 新增该参数）。不换行的 Label 会按整行宽度撑开布局。
- **文本输入流程前必须先 `close()`**：菜单弹窗是模态的，会挡住聊天输入框。所以所有"点了要打字"的入口
  （发帖/发评论/改帖/删除确认/Wiki 编辑/成就管理…）都是 `close()` 之后再进入原有聊天流程。
- **同一玩家开新菜单会顶掉旧菜单**：所有会话共用同一个 `menuId`（`hideExisting` 默认 true）。
  因此 `MenuV3.send()` 里会把该玩家的旧会话**回收并唤醒其 `await`**，否则每次翻页/跳转都会留下一个挂到超时的协程；
  同时旧会话不能再调 `close()`（会把玩家当前菜单一起关掉）。
- 权限按钮照旧按条件 `if (xxx) option(...)` 添加——权限不足就不渲染该按钮；
  成就管理入口的口径从"仅 `wayzer.admin.achievement`"放宽为"该权限 **或** 信任系统管理员"（与 Wiki 一致）。
- 未接入（仍是聊天菜单，进入前会先 `close()` 弹窗）：Wiki 的编辑/管理/回收站确认，帖子的新建/编辑/分区管理/回收站确认。
  这些是**管理流程**，版式收益小、改动风险大，等页面观感定稿后再决定是否一并迁移。

### 首个接入：成就页（2026-09-13，已按实测反馈调整）

- 初版把列表放进了固定高度 `pane`，实测**右侧滚动条占位导致按钮不对称** → 已改为**整页渲染 + 翻页**，无滚动区域；
- 超时从 60 秒提到 **300 秒**；
- 内容与旧聊天菜单逐字一致；旧实现 `showAchievementMenu` 原样保留，
  回退只需把命令体里的 `showAchievementPage(player!!)` 改回 `showAchievementMenu(player!!)`。

## 若将来要重启这个方向（已按 2026-09-13 结论更新）

1. **从单个只读页面起步**（wiki 最合适）：`MenuV3(player) { title/msg + 一个 pane + 若干 option }`，
   先确认缩放与滚动行为，再铺开到帖子/商店/成就；
2. **图标只用原版 region / `Icon.icons` 名**，必要时显式 `placeholder`；不要引用没同步过的定制贴图；
3. **保留聊天菜单回退**：旧客户端（<160）无法渲染，`MenuV3` 只在 160+ 使用，
   业务脚本要能在渲染失败/无响应时退回原聊天菜单；
4. **不要重写布局代码**：直接用 `MenuV3` 的 `column/group/pane/space`，不要自己算宽度——
   本次失败正是手写布局导致的。

## 2026-10-26：v160 替换对话框会回传取消事件——MenuV3 必须回收旧 token（翻页自动退出修复）

> 现象：Wiki 列表/正文、帖子列表/正文/评论、成就等 MenuV3 页面**翻页（`refresh()`/`send()` 重发）后菜单直接关闭**
> （玩家反馈"翻了就自动退出"）。修复提交 `1faa83e`（`coreMindustry/lib/menuV3.kt` `send()`，+19/−10）；冷启动验证通过、
> **运行时未实测**。本节供后续维护与自定义页面作者参考。

### 根因（客户端替换对话框 + 服务端 token 路由）

1. **客户端**：Mindustry 上游源码 `core/src/mindustry/ui/Menus.java` 的 `menuBuilder` 在 `hidePrevious=true`
   （默认）替换同 id 对话框时执行 `dialog.show(Core.scene, null); oldDialog.hide(null);`；旧对话框的 `hidden` 监听
   （约 L66-74）发现 `dialog.wasHidden == false`（不是玩家点关闭）时，会以**旧 token** 回传一个"取消"事件
   （`MenuResult.result = null`，约 L90-98）。
2. **服务端**：`MenuV3.send()` 每次重发生成新 token 并登记 `activeSessions[token] = this`，但**同一实例上一轮的旧 token
   条目没被清理**；旧 token 仍能路由进 `dispatch`，而此时 callbacks 已按新一页重建、找不到匹配回调 → 被当成"玩家返回"：
   `onCancel()` + `closedSignal.complete(Unit)`。
3. **结果**：`awaitWithTimeout` 被唤醒后 `finally { if(!closed) { onCancel(); close() } }` 把**刚下发的新对话框**关掉——
   表现为"翻一页就退出"。

### 修复方式

`send()` 重发前先**回收旧 token**：收集 `activeSessions` 中「本实例」与「同一玩家旧实例」的条目并移除
（旧实例置 `closed=true` 并唤醒其 await），再注册新 token 下发。旧 token 不再命中路由表 → 替换对话框产生的取消事件被忽略；
真实点击/"返回"始终携带新 token，行为不变。附带收益：不再累积同实例 stale token 路由表项。

### 对页面作者的含义

- **自定义 MenuV3 页面无需改动**：只要用 `refresh()`/`send()` 重发（含 `renderPaged` 分页），库已自动处理。
- **不要自行固定/复用 token**：token 由 `send()` 生成并回收；手动固定 token 会重新引入误路由。
- 若另有"自己实现对话框替换 + 自定义回调路由"的代码，替换前也要注销旧 token/回调，否则会遇到同类"取消事件误路由"；
- 分页仍保留"返回"按钮等入口：真实返回携带新 token，不受本次修复影响。

### 验证与未验证

- 冷启动验证（开发服）：banner `共找到164脚本,加载成功160,启用成功155,出错0`；`scriptdiag` 失败 0；`sa listFailed` 空；
  `wiki`/`forumPosts`/`achievement` 均 `Enabled`；KDoc **211 文件**干净。
- **运行时翻页待实机确认**：需真实客户端点击验证，详见 [backlog.md](backlog.md)。
- 代码位置：`mdtserver/config/scripts/coreMindustry/lib/menuV3.kt` 的 `send()`（约 L394-424，含 2026-10-24 修复注释）。
