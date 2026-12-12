# 自定义菜单开发与交互约束（MenuV4）

> 本文提取并保留 MDT DO 菜单体系中现行有效的技术约束、导航协议、原版客户端限制与可视化自检规范。
> 目标：为 AI Agent 与人类协作者开发或修改菜单页面时提供唯一权威口径。

---

## 1. 现行菜单技术栈与源码路径

| 组件 / 文件 | 职责与定位 |
|---|---|
| `scripts/coreMindustry/lib/menuV4.kt` | 现行全服服务端 UI 会话引擎（基于 Mindustry v160 原生 `MenuBuilder` / `UiTreeBuilder`），逻辑尺寸交由客户端原生 `Scl.scl()` 自适应缩放 |
| `scripts/coreMindustry/lib/menuV4Theme.kt` | 统一色板、字号、桌面/紧凑断点宽度、弹窗与按钮高度规范 |
| `scripts/coreMindustry/lib/menuV4Components.kt` | 标准化公共组件（`breadcrumbBar`、`kpiTile`、`pagerBar`、`pillTag`、`responsiveModal`、`responsiveListColumn`、`responsiveGrid`、`emptyState` 等） |
| `scripts/coreMindustry/lib/menuV4Textures.kt` | 贴图双池调度（`pinned` / `LRU`）与下发节奏控制 |
| `scripts/coreMindustry/lib/menuNav.kt` | 跨菜单多级栈式返回导航 `MenuNav`（每玩家深度上限 `5`、TTL `3` 分钟） |
| `scripts/coreMindustry/menu.lib.kt`、`menu.new.kt`、`wayzer/vote.lib.kt` | **冻结兼容层**：仅服务 `mapScript/*`、投票弹窗与旧式入口；`coreMindustry/lib/menuGuard.kt` 的 `IMenuOpenGuard` 统一接入限速与游客锁定拦截 |

---

## 2. 必须遵守的原版客户端与布局约束

1. **包体与视觉约束**：
   - 服务端单次下发的序列化菜单负载须小于 `32768B`，分页列表建议严格控页容量（如 15–25 条/页）。
   - `monoLabel` / `techLabel` **禁止内联 `[#color]` 色标**；小尺寸图文按钮走 `iconTextButton()` / `preferSmallIcon()` 避免 30 sp 图标压字；纯图标按钮走 `imageButton()`。
   - 滚动列表/网格优先使用 `responsiveListColumn()` / `responsiveGrid()`（或外层包固定高 `pane(...)`），**不要把导航/操作按钮放进滚动区内部**，避免右侧滚动条挤压按钮导致左右不对称。
2. **v160 原生对话框自带关闭按钮**：
   - 客户端 `Menus.menuBuilder` 构建对话框时会无条件追加底部原版 `dialog.addCloseButton()`（左下/底部大按钮），服务端 `UiTreeBuilder` 无开关隐藏；因此业务页面不要自己再额外渲染一个功能相同的“关闭”按钮；跨菜单返回统一命名为**“返回上一页”**或接入 `MenuNav`。
3. **跨菜单跳转与聊天输入必须清场**：
   - 从旧式聊天菜单（`MenuBuilder`/`Call.menu`）跳入 `MenuV4` 页面时，须把跳转动作放到 `launch(Dispatchers.game) { ... }` 中执行，让旧菜单回调立即返回收尾，避免旧菜单（及旧按钮）残留在屏幕上。
   - 从 `MenuV4` 打开旧式聊天菜单、或进入聊天文本输入流程（发帖、评论、搜索、重命名等）前，**必须先关闭当前模态菜单**，避免模态对话框挡住聊天输入框或新旧对话框同屏叠层。
4. **会话 Token 与监听器池管理**：
   - 客户端 `Menus.menuBuilderListeners` 数组只增不删，因此全局只能通过共享监听器池 + 每次重发生成的动态 `token` 进行路由（严禁自行固定或复用旧 token）。
   - 同玩家同一页面重发或翻页时，`MenuV4` 内部会回收旧实例并清理旧 token；切勿绕过该机制直接手动下发未登记 token，否则新弹窗替换旧弹窗时会因旧对话框触发的 `MenuResult(result=null)` 误判取消而秒关。
5. **UiTree / K2 / SA 3.4.0 语言约束**：
   - 脚本（`.kts`）之间**不能**互相 `import` 顶层函数，可复用菜单/布局工具放进 `lib/*.kt`；涉及指令或权限挂起判断（`RootCommands.handleInput`、`Player.hasPermission`）的回调须包在 `launch(Dispatchers.game)` 中。
   - `UiBuilder` 工厂为 Java 静态方法，使用显式接收者调用；`LabelBuilder` 对齐属性为 `labelAlign`；函数参数名避开与 `kotlin.collections.build` 冲突的 `build`；KDoc / 块注释内**绝不出现 `/*`**。
   - 所有页面应接入 `MenuGuardRegistry`（`IMenuOpenGuard`）与有效对局/断线回收逻辑，并在换局或玩家离线时及时关闭残留会话（`MenuV4.closeAll(player)`）。

---

## 3. 跨菜单返回导航（`MenuNav`）接入口径

- **入口页在跳转前入栈**：`MenuNav.push(player, "返回XX") { 重开原页面并恢复页码 }`，再在 `launch(Dispatchers.game)` 中调用目标指令/函数；
- **目标页按需显示返回**：检查 `MenuNav.peek(player)` 非空时渲染返回按钮，点击后调用 `MenuNav.take(player)?.action?.invoke()`；玩家直接输入命令进入（`peek` 为空）时不显示多余返回按钮。

---

## 4. 菜单可视化预览与自动体检（AI Agent 必跑）

人类维护者可进游戏实测排版，AI Agent 修改或新增任何菜单文案、色标、列数、宽/高、分页、滚动区或跳转后，**必须**用 `tools/menu-preview/` 渲染多视口 PNG 拼图并核对 `lint.json`：

```powershell
# 抓取运行中（或 -AutoStart 启停的）服务端真实菜单：
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/stock" -DebugOverlay -AutoStart -SyncToServer

# 支持 -Mobile、-Clicks "tag:现货,tab:杠杆"、-Role guest|level1|admin4、-Suite v4|core
# 无本地测试服时可离线渲染 .msui 草稿：
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -InputFile .scratch\draft.msui -Title "草稿预览" -DebugOverlay
```

详细参数、体检规则代码（视口溢出、文字截断、失效颜色标签、`scroll_pane_starved` 等）与跨平台 Node 直接调用方法见 [../tools/menu-preview/README.md](../tools/menu-preview/README.md)。
