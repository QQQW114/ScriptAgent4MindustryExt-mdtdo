# 进服提示名字折叠

## 目的

游客（未登录、没有账号名）进服时，进服欢迎/离开提示只展示其 UID，不展示自由填写的名字，降低冒充与撞名风险；已登录玩家保持原名字。

「折叠」指：把提示模板里的名字替换为 UID，并非隐藏整条提示，也**不会**修改 `Player.name`，所以聊天、TAB、排行榜等位置的名字显示不受影响。

## 规则

| 玩家 | 进服/离开提示展示 |
|---|---|
| 已登录（`PlayerData.authed == true`，有账号名） | 原名字（含称号、前缀、后缀） |
| 未登录游客（`authed == false`） | `guestTag` + 3 位短 ID（`{player.shortID}` 同口径），默认 `[游客] 1oJX` |

判定沿用 `PlayerData[player].authed`（`id != uuid`），与游客速发言封禁等模块一致；展示值只用于 `{player.joinName}` 占位符，由 `wayzer/ext/welcomeMsg.kts` 的进服与离开模板引用。

## 配置

| 键 | 默认 | 说明 |
|---|---|---|
| `wayzer.ext.joinNameDisplay.enabled` | `true` | 关闭后进服提示一律显示原名字 |
| `wayzer.ext.joinNameDisplay.showFullUid` | `false` | 游客展示完整 UUID（默认只展示 3 位短 ID） |
| `wayzer.ext.joinNameDisplay.guestTag` | `[green][游客][]` | 游客 UID 前的颜色标签，留空则只显示 UID |

## 已知限制

- 只影响进服欢迎、离开提示；聊天、TAB、投票等其它位置仍显示原名。
- `guestTag` 对所有游客生效，若不需要标签配成空字符串即可。
- 关闭 `enabled` 后 `{player.joinName}` 回落为原名字，模板无需回改。
