# 2026-12 攻防临时防御插件归档

本目录归档自 `ScriptAgent4MindustryExt-mdtdo` `2026-12-05 ~ 2026-12-06` 期间为应对特定攻击者合入的临时防御脚本（已由统一的一键「游客全封闭锁定」`wayzer/security/guestLockdown.kts` 与账号防 UUID 冒充升级替代）。

## 1. 已从 `origin/main` (`0fed6f2`) 移出并归档的 5 个单脚本

| 脚本 | 配套文档 | 原作用 |
|---|---|---|
| `scripts/ipRangeBan.kts` | `docs/ip-range-ban.md` | CIDR 网段封禁（`/iprange`，内置 5 个 175.167 段） |
| `scripts/freeProxyGuard.kts` | `docs/free-proxy-guard.md` | 定时拉取免费代理列表在握手期拒绝连接 |
| `scripts/guestEarlyChatBan.kts` | `docs/guest-early-chat-ban.md` | 游客进服速发言/观察期刷屏封 IP + 进服真人验证弹窗 |
| `scripts/guestEntryLock.kts` | `docs/guest-entry-lock.md` | 90% 投票开启 / 70% 投票解除的游客进服锁定 |
| `scripts/guestVoteGuard.kts` | `docs/guest-vote-guard.md` | 常驻禁止游客发起或参与投票（现由 `guestLockdown.kts` 按开关统一接管） |

## 2. 未合入 `main` 的远程分支备份

| 脚本 | 原分支 | 原作用 |
|---|---|---|
| `unmerged-branches/accountLoginGate.kts` | `origin/feat/account-login-gate` | 已绑定 UUID 未登录 60 秒后踢出 |
| `unmerged-branches/guestChatLock.kts` | `origin/feat/guest-chat-lock` | `/guestchatlock` 禁止游客发言 |

> 注：`wayzer/ext/joinNameDisplay.kts` 已保留在活跃脚本树中，并调整为仅在游客名字长度超过原版上限 75% 时折叠。
