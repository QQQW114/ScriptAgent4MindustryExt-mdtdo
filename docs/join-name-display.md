# 进服提示长名游客折叠

> 实现文件：`scripts/wayzer/ext/joinNameDisplay.kts`、`scripts/wayzer/ext/welcomeMsg.kts`

## 行为口径

- 仅作用于 `wayzer/ext/welcomeMsg.kts` 进服/退服公告中的 `{player.joinName}` 占位符，不修改 `Player.name`。
- **已登录玩家**：始终展示原名字。
- **未登录游客**：
  - 取连接包原始名（不含称号/前后缀），按 Mindustry 原版名字上限 `Vars.maxNameLength`（40 UTF-8 字节）的 **75%**（默认 **30 UTF-8 字节**，约 10 个汉字或 30 个 ASCII 字符）判定；
  - 去除颜色标签后的纯文本字节数 `> 30`，或原始名字字节数 `> 40` 时，折叠显示为 `[游客] <3位短ID>`；
  - 未超过阈值的正常短名游客照常显示名字。

## 配置项

SA 配置前缀：`wayzer.ext.joinNameDisplay.`

| 键名 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `true` | 是否启用进服提示超长名字游客折叠 |
| `foldLengthRatio` | `0.75` | 相对 `Vars.maxNameLength`（40 字节）的折叠阈值比例 |
| `showFullUid` | `false` | 折叠时是否展示完整 UUID（默认展示 3 位短 ID） |
| `guestTag` | `[green][游客][]` | 折叠后短 ID 前的颜色标签 |
