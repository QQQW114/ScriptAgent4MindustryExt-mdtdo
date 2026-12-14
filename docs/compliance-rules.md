# 社区合规、权限收拢与反变相交易规范

> 本文记录 MDT DO 与 MDC DO 两服统一执行的非盈利社区定位、MDC 单向闭环积分边界、高危管理权限收拢策略、玩法合规限制及隐私/未成年人保护机制。模块路由见 [architecture.md](architecture.md)，信任与积分规则见 [trust-system.md](trust-system.md)。

---

## 1. 社区定位与积分性质

- **纯非盈利兴趣社区**：服务器基于开源游戏 Mindustry 搭建，维护与硬件成本由维护者自负，不提供人民币充值、赞助返利、提现、回购或现实货币交易担保。
- **MDC 单向闭环定位**：MDC（MDT DO Credit）仅为局内成长与娱乐积分，不具备任何法定货币、虚拟货币或现实财产属性，仅允许账号本人在局内按规则获取与消耗，严禁任何站内外现实交易、代充或赌博用途。

---

## 2. 积分流转与玩法合规约束

| 模块 / 机制 | 对应脚本 | 现行合规约束 |
|---|---|---|
| 玩家间转账与个人红包 | `scripts/wayzer/user/trustPoint.kts` | `allowPlayerTransferAndRedPacket` 默认 `false`，硬性关闭 `/pay` 玩家转账与 `/redpacket` 个人红包收发；仅保留全服活动系统红包领取兼容 |
| 互动对赌（`facephd`） | `scripts/wayzer/user/skillShop.kts` | 标记为 `retired = true`，从 `/skillshop` 与 `/skill` 菜单下架，移除敏感别名，指令调用直接拦截提示已下线；启动时自动退还任何遗留未结算下注 |
| 每日签到（`/signin`） | `scripts/wayzer/user/signIn.kts` | 仅保留 `稳妥签到`（固定 `×1`）与 `幸运波动`（纯正向随机 `+0.8x ~ +1.5x`），零余额门槛、永不扣减本金、移除负倍率清零与涉赌广播文案；历史旧记录保持只读展示兼容 |
| 商店抽奖（`/skill lottery`） | `scripts/wayzer/user/skillShop.kts` | 商店详情明确公示归一化概率：`1 MDC (47.6%)` / `2 MDC (23.8%)` / `5 MDC (14.3%)` / `10 MDC (12.4%)` / `99 MDC (1.9%)` |
| 模拟高考（`/skill gaokao`） | `scripts/wayzer/user/ext/skillsLevel3.kts` | 400 分以下不再额外倒扣当前 MDC，仅保留趣味播报与正向高分奖励 |
| 邮件计数型资产交换接口 | `scripts/wayzer/user/mailSystem.kts` | `countableExchangeEnabled` 默认 `false`，默认关闭跨账号资产划转与双边互换接口 |
| 技能与提示文案去敏 | `scripts/wayzer/user/ext/skills*.kts`、`skillShop.kts` | 统一将易引起误解的谐音/敏感展示名替换为中性工业主题名称（`快速重生`、`应急过载`、`便携处理器`、`画板清理令`） |

---

## 3. 管理权限收拢策略

为防止权限扩散、内部越权印钞或敏感信息泄露，以下高危能力默认收拢为**仅服务器控制台可执行**（或受独立配置开关硬约束）：

| 权限域 | 涉及指令 / 接口 | 默认边界与配置开关 |
|---|---|---|
| 任意代码执行 | `/js`（`scripts/wayzer/cmds/jsCmd.kts`） | 硬性限定**仅服务器控制台可执行**，禁止所有游戏内玩家（含 4 级与原生 admin）调用；`@admin` 权限组同步移除 `scriptAgent.*` 通配权 |
| 玩家 MDC 修改 | `/trustpoint <目标> set\|add\|spend\|totalSet\|totalAdd` | `allowInGameAdminMdcModify` 默认 `false`；游戏内 4 级管理员仅保留只读余额查询，修改余额仅限控制台 |
| 信任等级与原生管理任命 | `/setlevel`、`/locklevel`、`/setadmin`、`/mailstaffbind`、`/mailstaffunbind` | `restrictHighPrivilegeCommandsToConsole` 默认 `true`，收拢为仅控制台可执行 |
| 账号隐私查询与处置 | `/accountqq`、`/setpassword`、`/deleteaccount` | `restrictAccountAdminToConsole` 默认 `true`，收拢为仅控制台可执行，防止游戏内批量查询玩家 QQ 或越权改密/删号 |
| 邮件发奖控制 | `/mail admin` 附带 MDC / 抽奖券 | `allowInGameAdminMailReward` 默认 `false`（游戏内仅可发纯文本通知邮件），单封抽奖券上限收紧至 `10` 张 |
| 4 级点赞/点踩防刷 | `scripts/wayzer/ext/playerReputation.kts` | 取消 4 级无限额度，统一与 3 级共享每日上限（赞：单目标 8 次/总 50 次；踩：单目标 5 次/总 12 次） |

---

## 4. 隐私告知、内置合规 Wiki 与未成年人保护

1. **注册前明示确认**：`scripts/wayzer/user/accountAuth.kts` 在玩家发起 `/register` 时先弹出确认窗，明示非盈利性质、MDC 不可现金交易、QQ/邮箱仅用于账号区分与防刷（支持 `/deleteownaccount` 自助注销）以及未成年人需在监护人同意下合理游戏。
2. **默认锁定合规词条**：`scripts/wayzer/user/wiki.kts` 启动时幂等初始化并自动加保护锁的 3 篇基础词条（`compliance-disclaimer`、`mdc-policy`、`minor-protection`），不覆盖既有自定义词条，确保主服与分服均具备可查规则。
3. **门户显式声明**：`stats-web/index.html` 与 `stats-web/upload.html` 页脚均展示非盈利开源社区声明、禁现实交易声明、投稿内容红线及监护人反馈指引。
