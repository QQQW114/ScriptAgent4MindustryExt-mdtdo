# 自定义菜单开发与交互约束（MenuV4）

> 本文汇总 MDT DO 菜单体系现行有效的技术约束、导航协议、原版客户端限制与可视化自检规范。
> 目标：为 AI Agent 与人类协作者开发或修改菜单页面时提供唯一权威口径。

---

## 1. 现行菜单技术栈与源码路径

| 组件 / 文件 | 职责与定位 |
|---|---|
| `scripts/coreMindustry/lib/menuV4.kt` | 现行全服服务端 UI 会话引擎（基于 Mindustry v160+ 原生 `MenuBuilder` / `UiTreeBuilder`），逻辑尺寸交由客户端原生 `Scl.scl()` 自适应缩放，支持手机横屏模式（`MenuV4MobileLayoutMode` / `/uimode`） |
| `scripts/coreMindustry/lib/menuV4Theme.kt` | 统一色板、字号、桌面/紧凑断点宽度、弹窗与按钮高度规范、`preferSmallIcon()` 映射 |
| `scripts/coreMindustry/lib/menuV4Components.kt` | 标准化公共组件（`breadcrumbBar`、`navBackButton`、`searchBar`、`kpiTile`、`pagerBar`、`pillTag`、`responsiveModal`、`responsiveListColumn`、`responsiveGrid`、`emptyState` 等） |
| `scripts/coreMindustry/lib/menuV4Textures.kt` | 动态贴图流（`NetServer.sendTexture`）双池调度（`pinned` 常驻池 / `LRU` 动态池）与 `net-` region 管理 |
| `scripts/coreMindustry/lib/menuNav.kt` | 跨菜单多级栈式返回导航 `MenuNav`（每玩家深度上限 `5`、TTL `3` 分钟） |
| `scripts/coreMindustry/lib/menuGuard.kt` | 全局菜单门禁 `IMenuOpenGuard`（`ServiceRegistry` + `registerGuard`），统一接入限速与游客锁定拦截 |
| `scripts/coreMindustry/menu.lib.kt`、`scripts/coreMindustry/menu.new.kt`、`scripts/wayzer/vote.lib.kt` | **冻结兼容层**：仅服务 `mapScript/*`、投票弹窗与旧式入口；`/shop` 由 `scripts/wayzer/user/shopList.kts` 的 `registerShopTab` 提供统一标签页承载 |

---

## 2. 必须遵守的原版客户端与布局约束

1. **包体、字体与贴图约束**：
   - 服务端单次下发的序列化菜单负载须小于 `32768B`（`MenuV4` 超过 `28000B` 输出告警）；分页列表严格控页容量（如 15–25 条/页），善用 `defaults {}` 与 `updateRegion()` 压缩包体。
   - `monoLabel` / `techLabel` 在客户端关闭了 `markupEnabled`，**禁止内联 `[#color]` 色标**，请通过 `color` 参数着色（`MenuV4` 会自动剥离误传色标并告警）。
   - 小尺寸图文按钮走 `iconTextButton()` / `MenuV4Theme.preferSmallIcon()` 避免 30 sp 图标压字；纯图标按钮走 `imageButton()`（底层以 `buttonTable + image` 规避原版 `ImageButton.setStyle` 覆写 `imageUp` 问题）；`Table.background(...)` 只能传 `Drawable` 名，禁止传 `ButtonStyle` 名（如 `grayt`/`flatBordert`）。
   - 贴图解析回退链为 `atlas → Icon.icons → placeholder → "nomap"`；图标优先使用原版 `Icon.icons` / region 名（或经 `MenuV4Textures` 下发的 `net-` 动态贴图），必要时显式指定 `placeholder`。
2. **根节点、滚动容器与响应式布局约束**：
   - 客户端 `UiTreeBuilder.build(dialog.cont, root)` 在**根节点上只认 `align` / `background` / `margin`**，写在根节点的 `width` / `fillX` / `growX` 会被静默丢弃；内容宽度必须写在子节点或行容器上。
   - 滚动列表/网格优先使用 `responsiveListColumn()` / `responsiveGrid()`（内部使用单比较 `condition`，如 `width >= N`、`width < N`、`portrait`、`landscape`），**不要把无约束的 `WrapTable` 直接放进 `pane`**，也**不要把导航/操作按钮放进滚动区内部**，避免右侧滚动条占位挤压按钮导致左右不对称。
   - 长文本 `label` 必须设置 `wrap = true`（`MenuV4.buttonTable` 默认附加 `minWidth(0f)` 防止未折行文案撑破容器）。
   - 手机客户端（`player.con.mobile == true`）默认启用 `MenuV4MobileLayoutMode.AUTO` 整页一体滚动（`flattenInnerPanes`），桌面端可通过右上角按钮或 `/uimode` 切换预览。
3. **局部热更新（`updateRegion`）的 `BuildContext` 输入值边界**：
   - 原版 `Call.menuBuilderUpdate` 局部更新某 `region` / `scrollRegion` 后，该区域内按钮回传的 `MenuResult.values` **仅包含该区域内的输入控件**，不包含根区域或其他区域的 `TextField`/`CheckBox`/`Slider`。
   - 推荐将搜索输入框放在根区（或提交按钮与输入框同处一区），把动态结果列表放进 `region` / `scrollRegion`。
4. **v160 原生对话框自带关闭按钮**：
   - 客户端 `Menus.menuBuilder` 建对话框时无条件执行 `dialog.addCloseButton()`（底部 `@back` 大按钮），服务端 `MenuBuilder` 无开关可隐藏；因此业务页面**不要再额外渲染一个功能相同的“关闭”按钮**，跨菜单返回统一走 `breadcrumbBar()` 或命名为**“返回上一页”**。
   - 点击原版底部关闭键会回传 `MenuResult.result == null`，`MenuV4.dispatch` 会按取消收尾并触发 `onCancel`。
5. **跨菜单跳转与聊天输入必须清场**：
   - 从旧式聊天菜单（`MenuBuilder`/`Call.menu`）跳入 `MenuV4` 页面时，须将跳转动作放入 `launch(Dispatchers.game) { ... }` 中执行，让旧菜单回调立即返回收尾；v160 非 follow-up 的 `Call.menu` 在服务端无隐藏接口，回调未返回前会与新菜单同屏残留。
   - 从 `MenuV4` 返回上一页、打开旧式聊天菜单、或进入文本输入流程（`UtilTextInput.textInput`，如发帖、评论、搜索、重命名）前，**必须先 `menu.close()` 关闭当前模态对话框**，避免遮挡聊天输入框或新旧对话框叠层。
6. **分层叠窗、监听器槽位与会话 Token 回收**：
   - 服务端 `Menus.registerMenuBuilder` 向 `Menus.menuBuilderListeners` 数组只增不删，因此 `MenuV4` 全局仅注册 **3 个固定永久槽位**（`MenuV4Layer.MAIN` / `MODAL` / `CONFIRM`），支持在主界面上直接叠加二级弹窗（`MenuV4.openModal`）与确认框（`MenuV4.confirm`）而不泄漏监听器；关闭 `MAIN` 时自动级联关闭上层叠窗（`closeUpperLayers`）。
   - `MenuV4.send()` 每次重发生成唯一动态 `sessionToken`，并在下发前仅回收**本实例及同一玩家同一分层**的旧 token（唤醒旧会话的 `await` 且不调其 `close()`，避免误关刚打开的新对话框）。严禁绕过 `MenuV4` 固定或复用旧 token，否则旧对话框被替换时客户端回传的 `MenuResult(result=null)` 会误路由为取消导致翻页秒关。
7. **SA 3.4.0 / K2 / 门禁与生命周期约束**：
   - 脚本（`.kts`）之间**不能**互相 `import` 顶层函数，可复用菜单/布局工具必须放在 `scripts/coreMindustry/lib/*.kt`（模块根目录 `.kt` 仅对显式依赖 `coreMindustry/module` 的脚本可见，而 `lib/**` 经 `DefaultImport` 全仓可见）。
   - 涉及挂起函数（`RootCommands.handleInput`、`Player.hasPermission`）的回调须包在 `launch(Dispatchers.game)` 中，或提前到挂起调用方完成。
   - `UiBuilder` 工厂为 Java 静态方法，不可当 Kotlin 带接收者 lambda 直接嵌套；`LabelBuilder` 对齐属性为 `labelAlign`；参数名避开与 `kotlin.collections.build` 冲突的 `build`；块注释内**严禁出现 `/*`**。
   - `MenuV4.send()` 已自动接入 `IMenuOpenGuard.checkBlocked(...)`（限速与游客锁定拦截）；登录等游客锁定期间必须放行的页面显式设置 `allowDuringGuestLock = true`；扩展自定义拦截器使用 `IMenuOpenGuard.registerGuard(id, guard)`。玩家断线或抓包收尾时调用 `MenuV4.closeAll(player)` 回收全部层会话。

---

## 3. 跨菜单返回导航（`MenuNav`）接入口径

`MenuNav`（`scripts/coreMindustry/lib/menuNav.kt`）为每玩家维护有界导航栈（深度上限 `5`、TTL `3` 分钟、连续压入同标题自动覆盖栈顶去重、惰性清理不注册监听器，内存上界 `O(在线玩家 × 5)`），提供 `push` / `peek` / `take` / `trail` / `popTo` / `clear`：

- **入口页在跳转前入栈**：先 `MenuNav.push(player, "返回XX") { 重开原页面并恢复状态 }`，再在 `launch(Dispatchers.game)` 中调用目标指令或函数。
- **MenuV4 目标页优先使用公共组件**：顶部调用 `breadcrumbBar(currentTitle)`（或底部调用 `navBackButton()`）；仅当 `MenuNav.peek(player)` 非空时渲染，点击时组件内部自动完成 `MenuNav.take(player)` → `menu.close()` → `MenuV4.launchGame { target.action() }`；玩家直接敲指令进入时不占纵向高度。
- **旧式菜单（`MenuBuilder`）最小口径**：仅在目标 `.kts` 菜单内按需加一行 `if (MenuNav.peek(player) != null) option("返回") { MenuNav.take(player)?.let { it.action() } }`；**严禁在共享兼容库 `scripts/coreMindustry/menu.lib.kt` 中做全局自动追加返回改造**（库内引入脚本作用域 `launch` 会导致 `coreMindustry` 编译失败并级联破坏全部依赖脚本）。

---

## 4. 菜单可视化预览与自动体检（AI Agent 必跑）

人类维护者可进游戏实测排版，AI Agent 修改或新增任何菜单文案、色标、列数、宽/高、分页、滚动区或跳转后，**必须**用 `tools/menu-preview/` 渲染多视口 PNG 拼图并核对 `lint.json`：

```powershell
# 抓取运行中（或 -AutoStart 启停的）服务端真实菜单：
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/help" -DebugOverlay -AutoStart

# 支持 -Mobile、-Clicks "text:玩家指令,next"、-Role guest|level1|admin4、-Suite v4|core
# 无本地测试服时可离线渲染 .msui 草稿：
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -InputFile .scratch\draft.msui -Title "草稿预览" -DebugOverlay
```

详细参数、体检规则代码（视口溢出、文字截断、失效颜色标签、`scroll_pane_starved` 等）与跨平台 Node 直接调用方法见 [../tools/menu-preview/README.md](../tools/menu-preview/README.md)。
