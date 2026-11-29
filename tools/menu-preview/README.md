# AI Agent 菜单可视化预览与自动布局体检工具（`tools/menu-preview/`）

> **定位说明**：本工具**专门面向 AI Agent** 做菜单视觉自检与回归体检（人类维护者可直接打开游戏客户端实测）。
> 凡涉及 `MenuBuilder` / `PagedMenuBuilder` / `MenuV2` / `MenuV3` 菜单的新增或修改，Agent 交付前均应通过本工具渲染 PNG 拼图并直接读图核对，不要仅凭 Kotlin 源码猜测实际排版。

---

## 1. 为什么 Agent 必须用这个工具

本服菜单横跨两套客户端渲染管线（旧式 `Call.menu` / `Call.followUpMenu` 400×50 固定框，以及新式 `MenuV3` `Call.menuBuilder` + `BaseDialog` + `UiTreeBuilder`），纯读源码无法肉眼确认：

- 不同视口与 `Scl.scl` 下对话框是否溢出屏幕（如 720p 纵向挤出底部按钮、720 宽竖屏或高密手机横向越界）；
- 定高 `50f` 按钮内长文案折成 3 行以上时是否被垂直裁切；
- 颜色标签是否因大小写/下划线拼错（如 `[light_gray]`，正确应为 `[lightgray]`）而在真机上直接显示字面量；
- `MenuV3` 页面与原版 `BaseDialog.addCloseButton()` 自带“返回”大按钮、独立滚动区 `pane(...)` 配合的实际视觉比例；
- 跨菜单跳转或翻页是否出现旧窗叠窗残留或旧 token 误路由关闭。

---

## 2. Agent 标准自检闭环

```powershell
# 第 1 步：改完菜单脚本后，抓拍目标指令的多视口 PNG 拼图 + 自动布局体检
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/posts" -Role admin4 -DebugOverlay -AutoStart

# 第 2 步：读取终端摘要与 .scratch/menu-preview/<时间戳>/lint.json，确认 0 非预期越界/裁切/坏色标

# 第 3 步：直接用图像读取工具打开 .scratch/menu-preview/<时间戳>/frame-01-sheet.png 肉眼核对版式

# 第 4 步：如修改了多步交互/移动端表现，补充点击流与移动端抓拍
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/help" -Clicks "text:玩家指令,next" -DebugOverlay -AutoStart
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/posts" -Mobile -Viewports "mobile-portrait,mobile-hi" -DebugOverlay -AutoStart
```

所有渲染产物默认输出到 `.scratch/menu-preview/<时间戳>/`（已 `.gitignore`，不污染 Git 仓库）。

---

## 3. 协作者共享与零配置使用指南

本工具随仓库 `tools/menu-preview/`、`tools/mdt-dev.ps1` 与 `scripts/wayzer/cmds/menuPreviewCapture.kts` 一起分发，**零 `npm` 第三方依赖**，协作者克隆仓库即可开箱给自己的 Agent 使用。

### 前置依赖（Windows 常见环境均自带）

- **Node.js 22+**（使用内置 `WebSocket` 与 `fetch`）
- **Microsoft Edge 或 Google Chrome**（Windows 自带 Edge，工具自动探测，也可在 `tools/dev-local.json` 填 `browserPath`）

### 三种运行方式（按本地条件自动适配）

| 场景 | 是否需要本地 `mdtserver` | 怎么用 |
|---|---|---|
| **无本地测试服（纯离线原型）** | 否 | 直接渲染 `.msui` 草稿或已有 `capture.json`：`pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -InputFile .scratch\draft.msui -Title "草稿预览" -DebugOverlay` |
| **有本地测试服（独立克隆仓库）** | 是 | 复制 `tools/dev-local.example.json` 为 `tools/dev-local.json` 填 `serverDir`，运行带 `-SyncToServer -AutoStart` 的 `menu-preview` |
| **主开发工作区（`server/mdtdo/`）** | 是（内置） | 零配置直接运行 `mdt-dev.ps1 menu-preview ...` |

### 渲染资产：零配置降级 vs 官方像素级升级

- **零配置降级模式（克隆即用）**：找不到官方 Mindustry 资产时，自动使用内置 45° 倒角按钮 CSS + 矢量 SVG 图标/复选框 + 常用中文键回退；**布局几何、视口尺寸、颜色查表与自动体检规则完全一致**，不会出现缺字豆腐块或裂图。
- **官方原版资产模式（推荐，像素级还原 `font.woff` + `icon.ttf` + `.9.png` 九宫格）**：渲染器按以下顺序自动查找官方资产：
  1. CLI 参数 `--assets-dir` / 环境变量 `MDT_MINDUSTRY_ASSETS` / `tools/dev-local.json` 的 `mindustryAssetsDir`；
  2. 本地缓存 `.scratch/menu-preview-assets/core/`（已 `.gitignore`，可通过下方一键命令生成）；
  3. 工作区只读参考源码 `references/mindustry/Mindustry-master/core/`。

协作者任选一种方式即可一键补齐本地官方资产缓存（不入库）：

```powershell
# 方式 1：直接从官方 GitHub Anuken/Mindustry@v160.7 拉取最小 UI 资产集（约 3.7MB）
node tools\menu-preview\sync-assets.mjs --download --tag v160.7

# 方式 2：从本机已安装的 Mindustry 桌面客户端 JAR 提取字体与中文语言包
node tools\menu-preview\sync-assets.mjs --from-jar "D:\Games\Mindustry\Mindustry.jar"

# 方式 3：从本机已有的 Mindustry 源码目录复制
node tools\menu-preview\sync-assets.mjs --from-source "D:\src\Mindustry"
```

---

## 4. 全部 CLI 参数与回归套件

```powershell
# 跑预设回归套件（core=8个核心V1/V2/V3菜单, v3=MenuV3专项, v2=旧管线专项）
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Suite core -DebugOverlay -AutoStart

# 指定角色（guest / level1 / admin4）与多步点击（逗号分隔：下标 / text:关键字 / next / prev / id:opt_N / back）
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/wiki" -Role admin4 -Clicks "0" -DebugOverlay -AutoStart

# 只渲染最后一帧（适合多步翻页直达目标页）
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/help" -Clicks "text:玩家指令,next,next" -Frame last -DebugOverlay -AutoStart

# 自定义视口列表（支持预设名或 WxH@S）
pwsh -NoProfile -File tools\mdt-dev.ps1 menu-preview -Command "/quickops" -Viewports "desktop-1080p,desktop-720p,desktop-1080p-125,1600x900@1.0" -AutoStart
```

### 内置视口预设

| 预设名 | 分辨率 | `Scl.scl` | 用途 |
|---|---|---|---|
| `desktop-1080p` | `1920×1080` | `1.0` | 主流桌面标准视图 |
| `desktop-720p` | `1280×720` | `1.0` | 小屏/笔记本纵向高度压测 |
| `desktop-wide` | `2560×961` | `1.0` | 带鱼屏/矮窗口基线 |
| `desktop-1080p-125` | `1920×1080` | `1.25` | 桌面 125% UI 缩放压测 |
| `mobile-portrait` | `720×1280` | `1.0` | 窄屏手机竖屏压测 |
| `mobile-hi` | `1080×2400` | `1.5` | 高密手机竖屏压测 |

---

## 5. 自动布局体检项（`lint.json`）

| 代码 | 级别 | 检查内容 |
|---|---|---|
| `viewport_overflow_x` / `viewport_overflow_y` | `error` | 对话框宽/高超出目标视口（精确给出超出像素） |
| `invalid_color_tag` | `error` | 严格按 `Arc Colors + UI.loadColors` 校验，拦截 `[light_gray]` 等客户端按明文显示的坏色标 |
| `missing_icon_or_region` | `error` | `option(icon=...)` 或 `image(region=...)` 不在原版图标与 UI 图集中 |
| `capture_runtime_warning` | `error` | 实时抓包检测到的叠窗残留、翻页误关、命令抛异常或点击目标未命中 |
| `button_text_clip` | `warn` | 按钮文案实际高度超过定高按钮可用空间（例如 `50f` 按钮内折成 3+ 行被垂直裁切） |
| `v3_wrap_in_pane_pack` | `warn` | `MenuV3` 在 `fillScreen=false` 下仍使用默认 `wrapInPane=true` 导致多余滚动套壳与 24px 宽度损失 |
| `v3_root_ignored_prop` | `warn` | `MenuV3` 根节点携带会被 `UiTreeBuilder` 静默丢弃的属性且子行未补设宽度 |
| `v3_duplicate_close` | `info` | `MenuV3` 自定义了“关闭/返回”按钮，与原版 `BaseDialog` 强制自带的“返回”大按钮并存 |
| `empty_padding_buttons` | `info` | 旧管线 `MenuV2` / `PagedMenuBuilder` 产生的空白可点击占位按钮计数 |

---

## 6. 实现文件说明

- `scripts/wayzer/cmds/menuPreviewCapture.kts`：控制台专用抓包脚本（玩家端不可调用，不写库，抓完自动清理会话）；
- `tools/menu-preview/render.mjs`：无头 Chrome/Edge CDP 渲染驱动、多视口拼图生成器与 `lint.json` 汇总；
- `tools/menu-preview/template.html`：官方九宫格切图解析、`UiDslParser`、`Colors`/`GlyphLayout` 标记解析与 DOM 像素测量器；
- `tools/menu-preview/icon-codes.json`：官方 `Icon` 与 `Iconc` Unicode 码表；
- `tools/menu-preview/suites.json`：内置回归菜单套件清单；
- `tools/menu-preview/sync-assets.mjs`：协作者可选官方 UI 资产同步脚本。
