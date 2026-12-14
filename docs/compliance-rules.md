# 社区治理、权限分层、扩展玩法协议与反变相交易规范

> 本文记录 MDT DO（主服）与 MDC DO（沙盒/测试分服）共同遵循的务实社区风控规范：以“保留开源小服玩法趣味、堵死玩家间变相交易与越权风险、补齐前置告知与 HTTPS 反代”为核心目标。模块路由见 [architecture.md](architecture.md)，信任与积分规则见 [trust-system.md](trust-system.md)，门户部署见 [web-portal.md](web-portal.md)。

---

## 1. 社区定位与积分底线

- **免费非盈利开源社区**：基于 GPL-3.0 开源游戏 Mindustry 搭建，成本由服主与协作者自负，不提供任何形式的人民币充值、赞助换特权、提现或现实交易担保。
- **沙盒 / 测试分服定位**：分服定位为玩法体验沙盒服（上线即赠大量虚拟体验积分、随时可能清档重置），须在分服公告、门户及锁定 Wiki 中显式标明，避免与主服混淆。
- **反变相交易（RMT）底线**：允许玩家与系统进行高趣味随机玩法，但**封堵玩家 A 向玩家 B 稳定转移 MDC 的路径**，防止场外买卖与诈骗牵连。

---

## 2. 管理权限分层：`3++` / `4-` 常务管理 / 核心 `4` 级

新增 `4-`（常务管理）独立层级，用于隔离日常高权管理者与核心基础设施权限：

| 权限 / 能力 | `3++` 插件协管 | `4-` 常务管理（`@seniorAdmin`） | 核心 `4` 级（`@admin`，服主与核心协作者） |
|---|---|---|---|
| 封禁 / 解封 / 风控 / 禁言 / 换图 / 跳过投票 | 有限白名单（目标 `< 3++`） | 不限时长封禁与日常全高权（目标 `< 4-`） | 全局无限制 |
| 论坛管理 / Wiki 管理 / 管理员频道 / 统计与压力巡检 | 无（仅普通 3+ 管理） | 全部开放 | 全部开放 |
| 点赞 / 点踩每日额度 | 同 3 级 | **保留无限赞踩**（受被赞方日获币上限兜底） | **保留无限赞踩** |
| `/trustpoint` 查询与修改 | 无 | **允许只读查他人；仅可修改自己的 MDC**，硬禁修改他人 | 全局可读写 |
| `/setpassword`、`/accountqq`、`/deleteaccount` | 无 | **可操作非 4 级账号**，硬禁修改/删除任何 4 级管理员账号 | 全局可用 |
| `/js`、`/setlevel`、`/locklevel`、`/setadmin`、`scriptAgent.*`、`/mail admin` 发奖 | 硬禁用 | **硬禁用** | 仅核心 4 级与控制台 |

> 注意：`trustLevel.kts` 中原生 `player.admin == true` 会将在线会话视为 `4` 级；通过 `/setlevel <目标> 4-` 降级在线原生 admin 时，脚本会自动同步清除其原生 admin 标记以免生效被覆写。

---

## 3. 统一扩展玩法 18+ 授权协议模块（`riskAgreement.kts`）

- **脚本路径**：`scripts/wayzer/user/riskAgreement.kts`（命令 `/agreement`、`/协议`、`/授权协议`）。
- **设计目标**：为所有具有较强随机 MDC 增减、抽奖或模拟波动性质的扩展玩法提供统一的前置知晓与 **18 周岁自愿确认** 门槛，首次同意后写入数据库（`MdtSettings`，键 `risk_agree:<uid>`，记录版本号、签署时间戳与触发入口），后续不重复打扰；玩家也可随时在 `/agreement` 页面重看或自行撤销同意，4-/4/控制台可通过 `/agreement check <目标>` 核查签署记录。
- **当前已接入系统**：
  1. `signIn.kts`：保留 `稳妥签到`、`运气波动`（`-2.5x ~ +2.5x`）与 `久留美`（`-100x ~ +80x`）全部趣味模式，柔和化易被曲解为鼓励赌博的台词，默认关闭高波动全服公屏广播（`broadcastHighVolatilityResult = false`）；首次进入高波动模式须先确认协议，未确认仍可随时使用稳妥签到。
  2. `skillsLottery.kts`：首次进入 `/lottery` 抽奖大厅或发起抽奖前确认协议。
  3. `skillShop.kts`：`lottery`（商店抽奖，同步公示归一化概率：`1 MDC 47.62%` / `2 MDC 23.81%` / `5 MDC 14.29%` / `10 MDC 12.38%` / `99 MDC 1.90%`）与 `ultirandom`（终极随机，并将“涩图禁令”事件文案调整为“画板清理令”）接入协议。
  4. `skillsLevel3.kts`：`gaokao`（参加高考随机 MDC 增减）接入协议。
- **未来模块接入规范（含 PR #51 股票模拟盘）**：
  - 依赖 `@file:Depends("wayzer/user/riskAgreement", "扩展玩法18+授权协议")` 并在入口调用 `ensureRiskAgreementAccepted(player, "<玩法名>")`；
  - 股票模拟盘由协作者自行调整时，须满足：① 接入统一 `riskAgreement` 协议；② 合理限制每日转入/转出额度并审慎控制玩家间定向对敲空间；③ 禁止用全服公屏广播吸引/诱导参与；④ 柔化可能被误解为真实金融交易所或鼓励加注的文案。

---

## 4. 防变相转移与获赞上限

| 保护项 | 对应脚本 | 默认行为 |
|---|---|---|
| 玩家间转账与个人红包 | `scripts/wayzer/user/trustPoint.kts` | `allowPlayerTransferAndRedPacket` 默认 `false`，关闭 `/pay` 与个人 `/redpacket`（保留系统抽奖共振红包） |
| 面对面读博（`facephd`） | `scripts/wayzer/user/skillShop.kts` | 保留原技能与局势预言对决玩法，改造为**纯荣誉对决（不扣除、不转移任何 MDC）**，移除 `"赌博"` 别名，启动时自动退还任何历史遗留未结下注 |
| 邮件计数型资产互换 | `scripts/wayzer/user/mailSystem.kts` | `countableExchangeEnabled` 默认 `false`，单封抽奖券上限收紧为 `10` 张 |
| 被赞方每日获赞 MDC 上限 | `scripts/wayzer/user/trustPointReward.kts` | `dailyReceivedLikeMdcCap` 默认 `500` MDC（可配置，`0` 为不限），基于 `MdtKvExpirable` 跨重启持久化；超上限后口碑点赞仍正常累计，不再加币 |

---

## 5. 前置公告、Wiki、门户规则页与 HTTPS 反代

1. **进服公告与轮播提示**：`welcomeMsg.kts` 与 `tips.kts` 明确提示非盈利开源定位、禁止私下买卖 MDC、UGC 内容底线、`/agreement` 与 `/wiki` 入口。
2. **注册社区须知**：`accountAuth.kts` 在 `/register` 时先展示简洁社区须知确认窗。
3. **默认锁定合规 Wiki**：`wiki.kts` 启动幂等初始化并锁定 `compliance-disclaimer`、`mdc-policy`、`minor-protection` 三篇基础词条（不覆盖已有自定义词条）。
4. **门户规则页与 Cloudflare Tunnel 反代**：新增 `stats-web/rules.html` 静态规则与协议页，更新 `index.html`/`upload.html` 导航与页脚；`portal-http.ps1` 增加对受信代理 `CF-Connecting-IP` 头的识别并隔离 `deploy/` 目录；配套模板与无 443 端口 HTTPS 部署步骤见 [web-portal.md](web-portal.md)。
