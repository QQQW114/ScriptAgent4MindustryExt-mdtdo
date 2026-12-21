# 社区治理、权限分层、扩展玩法协议与反变相交易规范

> 本文记录 MDT DO（主服）与 MDC DO（分服）共同遵循的务实社区风控规范：以“保留开源小服玩法趣味、堵死玩家间变相交易与越权风险、补齐前置告知”为核心目标。模块路由见 [architecture.md](architecture.md)，信任与积分规则见 [trust-system.md](trust-system.md)，门户部署见 [web-portal.md](web-portal.md)。

---

## 1. 社区定位与积分底线

- **免费非盈利开源社区**：基于 GPL-3.0 开源游戏 Mindustry 搭建，成本由服主与协作者自负，不提供任何形式的人民币充值、赞助换特权、提现或现实交易担保。
- **反变相交易（RMT）底线**：允许玩家与系统进行高趣味随机玩法，但**封堵玩家 A 向玩家 B 稳定转移 MDC 的路径**，防止场外买卖与诈骗牵连。

---

## 2. 管理权限分层：`3++` / `4-` 常务管理 / 核心 `4` 级

新增 `4-`（常务管理）独立层级，用于隔离日常高权管理者与核心基础设施权限：

| 权限 / 能力 | `3++` 插件协管 | `4-` 常务管理（`@seniorAdmin`） | 核心 `4` 级（`@admin`，服主与核心协作者） |
|---|---|---|---|
| 封禁 / 解封 / 风控 / 禁言 / 换图 / 跳过投票 | 有限白名单（目标 `< 3++`） | 不限时长封禁与日常全高权（目标 `< 4-`） | 全局无限制 |
| 论坛管理 / 普通 Wiki 管理 / 管理员频道 / 统计与压力巡检 | 无（仅普通 3+ 管理） | 全部开放 | 全部开放 |
| 手改资历 / 手发成就 / 神权菜单 | 无 | **全部开放** | 全部开放 |
| 点赞 / 点踩每日额度 | 同 3 级 | **保留无限赞踩**（受被赞方日获币上限兜底） | **保留无限赞踩** |
| `/trustpoint` 查询与修改 | 无 | **允许只读查他人；仅可修改自己的 MDC**，硬禁修改他人 | 全局可读写 |
| `/setpassword`、`/accountqq` | 无 | **可操作非 4 级账号**，硬禁修改任何 4 级管理员账号 | 全局可用 |
| `/deleteaccount`、锁定/解锁/修改锁定 Wiki | 硬禁用 | **硬禁用** | 仅核心 4 级与控制台 |
| `/js`、`/profiler`、`/setlevel`、`/locklevel`、`/setadmin`、`scriptAgent.*`、`/mail admin` 发奖、`serverFeatureSettings` | 硬禁用 | **硬禁用** | 仅核心 4 级与控制台 |

> 注意：`trustLevel.kts` 中原生 `player.admin == true` 会将在线会话视为 `4` 级；通过 `/setlevel <目标> 4-` 降级在线原生 admin 时，脚本会自动同步清除其原生 admin 标记以免生效被覆写。

---

## 3. 统一扩展玩法 18+ 授权协议模块（`riskAgreement.kts`）

- **脚本路径**：`scripts/wayzer/user/riskAgreement.kts`（命令 `/agreement`、`/协议`、`/授权协议`）。
- **设计目标**：为具有较强随机 MDC 增减、抽奖或模拟波动性质的扩展玩法提供统一的前置知晓与 **18 周岁自愿确认** 门槛，首次同意后写入独立数据表 `MdtRiskAgreements`（记录账号主体、版本号、签署时间戳、玩家名与触发入口），后续不重复打扰；玩家也可随时在 `/agreement` 页面重看或自行撤销同意，4-/4/控制台可通过 `/agreement check <目标>` 核查签署记录。默认监护人反馈渠道为 `服主 QQ：3571850781（或官方 QQ 群管理员）`。
- **当前已接入系统**：
  1. `signIn.kts`：保留 `稳妥签到`、`运气波动`（`-2.5x ~ +2.5x`）与 `久留美`（`-100x ~ +80x`）全部趣味模式与 3 秒全服广播（`broadcastHighVolatilityResult = true`，可配置），柔和化易被曲解为鼓励赌博的台词；首次进入高波动模式须先确认协议，未确认仍可随时使用稳妥签到。
  2. `skillsLottery.kts`：首次进入 `/lottery` 抽奖大厅或发起抽奖前确认协议。
  3. `skillShop.kts`：`lottery`（商店抽奖，同步公示归一化概率：`1 MDC 47.62%` / `2 MDC 23.81%` / `5 MDC 14.29%` / `10 MDC 12.38%` / `99 MDC 1.90%`）与 `ultirandom`（终极随机，保留全部原有社区梗名）接入协议。
  4. `stockMarket.kts`（社区模拟盘）：首次进入 `/stock` 须确认 18+ 协议；采用系统脉冲定价且无玩家间撮合，配 5 小时滑动划转/成交额度、保级底仓锁定（`3` 级留 `51` / `3+` 级留 `101`）、默认关闭全服公屏广播、PvP/沙盒/编辑器/`@unlimited` 自动休市、普通玩家与 3++ 及以上管理层分别计账，各池默认 60% 回水 / 40% 销毁（先 100% 偿还本池欠款）。分池不放宽个人 5 小时限额或额外授予管理权限； `/stockadmin` 写操作与调试面板仅限核心 `4` 级或控制台（详见 [stock-market.md](stock-market.md)）。
- **新增扩展玩法接入规范**：依赖 `@file:Depends("wayzer/user/riskAgreement", "扩展玩法18+授权协议")` 并在入口调用 `ensureRiskAgreementAccepted(player, "<玩法名>")`；明确标示非盈利娱乐积分定位，避免全服公屏诱导广播。

---

## 4. 防变相转移、获赞上限与核心 4 级邮件发放

| 保护项 | 对应脚本 | 默认行为 |
|---|---|---|
| 玩家间转账与个人红包 | `scripts/wayzer/user/trustPoint.kts` | `allowPlayerTransferAndRedPacket` 默认 `false`，关闭 `/pay` 与个人 `/redpacket`（保留系统抽奖共振红包） |
| 面对面读博（`facephd`） | `scripts/wayzer/user/skillShop.kts` | 保留原技能与局势预言对决玩法，改造为**纯荣誉对决（不扣除、不转移任何 MDC）**，移除 `"赌博"` 别名，启动时自动退还历史遗留未结下注 |
| 邮件发奖与资产互换 | `scripts/wayzer/user/mailSystem.kts`、`MdtStorage.kt` | `/mail admin` 严格限定**仅核心 4 级**（`4-` 不可发信），单封抽奖券上限保持 `99` 张，每日单人 MDC 面额上限 `dailyMailMdcLimit` 默认 `0`（**无上限**，可配置）；跨账号计数型资产互换 `countableExchangeEnabled` 默认 `false` |
| 被赞方每日获赞 MDC 上限 | `scripts/wayzer/user/trustPointReward.kts` | `dailyReceivedLikeMdcCap` 默认 `500` MDC（可配置，`0` 为不限），基于 `MdtKvExpirable` 跨重启持久化；超上限后口碑点赞仍正常累计，不再加币 |

---

## 5. 前置公告、Wiki、门户规则页与运维安全

1. **进服公告与轮播提示**：`welcomeMsg.kts` 默认模板与 `tips.kts`（含一次性幂等补种 `tips.compliance.seeded.v1`，可自动注入老库）明确提示非盈利开源定位、禁止私下买卖 MDC、4- 分层规则及 `/agreement`、`/wiki` 入口。
2. **注册社区须知**：`accountAuth.kts` 在 `/register` 时先展示简洁社区须知确认窗。
3. **默认锁定合规 Wiki**：`wiki.kts` 启动幂等初始化并锁定 `compliance-disclaimer`、`mdc-policy`、`minor-protection` 三篇基础词条（不覆盖已有自定义词条，仅核心 4 级可修改/解锁）。
4. **门户规则页与安全配置**：新增 `stats-web/rules.html` 静态规则页；共享 DP 审稿密码部署时建议关闭 `logs.enabled: false` 并改用复杂 `admin.passwordHash`；另在 `stats-web/deploy/cloudflared/` 预留反代模板（含国内机房 `protocol: http2`）与 `CF-Connecting-IP` 识别供按需启用。
