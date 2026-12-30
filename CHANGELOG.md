# 变更日志（CHANGELOG）

> 维护规则：**只记录影响玩家体验、运维部署、接口契约或开发工作流的显性变化**，每条限 1–2 行，按时间倒序追加在顶部。  
> 详细实现过程与验证记录留在对应 Git Commit / Pull Request，不在此展开。

## Unreleased

- **[节日战备](docs/skill-system.md#节日战备)** 新增轨道120MM高爆/电磁弹火力网（400 MDC）和燃烧加特林火力网（250 MDC），各占一个飞鹰与轨道共用名额。轨道彩纸秀和飞鹰掠过免费、不占名额。四项均需资历 3 级，无无线电台词。

- **[飞鹰风暴](docs/skill-system.md#飞鹰风暴)** 新增跟随玩家自动支援的飞鹰机枪风暴、飞鹰毒气风暴（各 45 秒）和飞鹰空袭风暴（30 秒）。资历 3 级起，每次 500 MDC，各自冷却 360 秒，不占飞鹰与轨道的 4 个名额。

- **轨道支援**（`/skill orbital` / `/skill 轨道`）实装 11 项战备：精准攻击、加特林火力网、空爆攻击、120MM/380MM/游走/凝固汽油弹火力网、轨道激光炮（每局 3 次）、轨道炮攻击、毒气攻击和电磁冲击波攻击；需资历 3 级，每次 200 MDC、各自独立冷却，与飞鹰共用选点及每局 4 种名额，信标保留红柱与阶段倒计时并随游戏暂停。

- **飞鹰支援**（`/skill eagle` / `/skill 飞鹰`）补齐 7 项战备：机枪扫射（每局 7 次）、空袭、集束炸弹、凝固汽油弹空袭、110mm 火箭巢（优先追踪高 T 敌军）、500KG 炸弹与毒气空袭；需资历 3 级，每次 50 MDC、独立冷却 60 秒，与轨道按账号每局合计限选 4 种，共用毒云弱化、收缩火场与 500KG 特效。

- **秃鹫支援完善**（`/skill buzzard` / `/skill 秃鹫`）补齐 7 项战备（新增 500KG 轰炸、200KG 轰炸、重火力扫射、追踪导弹打击与毒气轰炸，并同步各战备专属无线电台词与重扫 150 发强化）。见[操作说明](docs/skill-system.md#秃鹫支援)。

- **秃鹫支援与独立栏目**　技能中心新增「秃鹫 / 飞鹰 / 轨道」独立栏（`/skill 秃鹫`、`/skill 飞鹰`、`/skill 轨道`），全员可查看，秃鹫技能需资历 3 级可使用。每人每局首次成功呼叫后锁定类型。凝固汽油弹限 3 次，冷却 60 秒。空投地狱火限 3 次，冷却 180 秒。每次均消耗 150 MDC。使用凝固汽油弹时，左键选定 20 格内的首弹落点，秃鹫沿瞄准方向投下 25 枚燃烧弹。见[操作说明](docs/skill-system.md#秃鹫凝固汽油弹)。

- **3 级小音效技能「A！」**　使用 `/skill a`（`A！` / `a!`）播放服务器 `a.ogg` 小音效，消耗 23 MDC，无冷却，全图/PVP/死亡/纯净模式均可用。

- **3 级技能「臭氧罐罐！」**　使用 `/skill ozonetank` 在脚下召唤装满臭氧的 2×2 强化流体容器，消耗 20 MDC，冷却 300 秒。范围内已有方块、越界或压到出生点时拒绝释放。

- **3 级技能「BOM-30 石焚器」**　用 `/skill 石焚器` 呼叫，消耗 500 MDC，冷却 180 秒。装置可搬运、布防及遥控引爆，40 格内所有单位都会受伤，己方建筑免受技能伤害。见[操作说明](docs/skill-system.md#bom-30-石焚器)。

- **模拟盘自动退市**：收盘严格低于 1 MDC 时按原归零规则退市，盘中低点不单独触发；30 分钟后按原流程自动重新上市。

- **主分服源码统一（#77）**：两服共用 `main` 源码，以本地启动配置区分角色；保留主服邮箱强验证、分服原有注册流程及各服独立账号、数据库与运营配置，统一更新和双服验收规范。迁移须冷启动。

- **技能异步结算、能源满充协议与主线程 DB 治理（#58 / #65）**：修复 `proto_full_battery` 能源满充协议、`proto_repair_all` 修复协议与 `health` 范围治愈改用 `team.data().buildings` 以覆盖原版 `update = false` 电池/墙体并同步客户端电量；修复 `supplyitem`、`tietie`、`hybrid`（含自选基因杂交）菜单触发 `skillBody` 重入导致误报“技能正在结算，请稍候”及拒签协议误耗冷却；为异步扣款技能补齐挂起后状态复核与自动退款；异步化 `fortune`/`gaokao`/`examtime`/`refundSkillCost`、`seniorityLevel`/`trustPointReward` `onDisable` 落盘及 `serverDescription` 预热回退路径；更新器 `UpdateCommon.ps1` 增加主/分服跨分支切换拦截，`update-subserver.ps1` 支持 `-ClearCache`。

- **模拟盘行情与新仓校验**：修正事件权重和报价取整，统一强平价预览与入账检查；已有合约沿用原结算规则。核心库更新需清缓存冷启动。见[模拟盘规则](docs/stock-market.md)。

- **模拟盘归零退市与分池风控**：收盘可跌至零。退市时全服该股现货作废、本金不退，杠杆按原合同结清；30 分钟后按发行价开新一期，旧仓不恢复。普通池和管理池独立预留赔付预算，默认各在 −30,000 MDC 停止新增；价格接近边界时只限制对应方向的新仓，不影响旧仓退出。涉及核心库和表结构，须停服清缓存冷启动。见[模拟盘规则](docs/stock-market.md)。

- **模拟盘分池**：普通与管理层（3++ 起）的资金池分别日补、结算和承受债务，行情仍共享。核心 4 级或控制台可用 `/stockadmin poolset <normal|staff> <目标余额>` 单独设置余额（可负、有审计）；重启核心库和脚本生效。

- **模拟盘新仓与市场风险**：全服聚合持仓小幅、对称、滞后地收窄自然行情；负池不再单向压涨或额外插针。仅新开杠杆盈利附加默认 0.5%，负池对高倍新仓设毛敞口与 5h 限额，保留退场与既有仓位税率；见[规则及配置](docs/stock-market.md)。核心库更新须停服清缓存冷启动。

- **模拟盘交易与公共赔付池**：现货、杠杆税后盈利不再被水池截断，保留杠杆单笔风控；修正印花税重复回收。缺口由公共池承担，负池先全额还债，正常默认 60% 回池、余款销毁。每个上海自然日固定向水池补入 1,000 MDC（不追补停服天数），支持核心 4 级调参和凭证补差。涉及核心库及数据表，须停服清缓存冷启动，见[模拟盘规则](docs/stock-market.md)。

- **性能采样 `/profiler` 安全加固**：将 `/profiler` 收敛至仅核心 `4` 级管理员与控制台可执行（硬拦截 `4-` 常务管理），移除原始参数透传并改为 `start|stop|status` / `event` / `interval`（`100us~100ms`）严格白名单校验、输出文件强制沙盒至 `cache/profiler/` 跨平台安全时间戳 `.jfr`、同步校验配置项 `command` 并妥善处理状态清理与平台不支持异常。
- **社区模拟盘 v2 线上体验与风控热修复**：修复攻防/生存图敌方 AI `Team.crux` 误触发「沙盒休市」并允许休市态退场卖出/平仓；改为同侧自然影线 + 低频显式「盘中双向插针洗盘」并在爆仓通知/弹窗写明本轮开/收与极值，彻底消除猜对方向仍被随机巨针误杀的误解；增加单笔杠杆毛利封顶（`2x–20x +150%`、`21x–100x +100%`）并修复手动亏损平仓公屏错报 `1x 做多`（含 `MdtStorage.kt` 变更，部署须停服清缓存冷启动）。
- **社区模拟盘 v2 重构与越界清理（#48）**：重写 `/stock` 为单文件 4 页签 `MenuV4` 宽屏终端（8 只分层标的配原版 UI 方块/资源图标、随机抖动脉冲定价与 15 分钟大事件、AI 五档订阅与 5 小时滑动配额、双向倍率单与首次概念教程、常驻「后悔卡中心」与 2 小时防上头冷静锁、签到风格单笔惨案榜与仅播报大亏反赌警醒、40% 进池 / 60% 销毁全服水池及核心 4 级手绘 K 线），加固久留美保险箱/后悔卡水池与同 IP 对敲/现货舍入与整仓税/外部驱动纯振幅防套利边界；数据库精简为 5 张 `MdtStockV2*` 轻量表（不删除旧表）；同步移除 `stats-web/markets.html`、`/api/markets`、`stock-market.json` 导出、`scoreboard.ext.stock` 及 `/rank` 股票榜。部署须停服更新核心库并清缓存冷启动，详见 [模拟盘规则](docs/stock-market.md)。
- **技能与商店结算（#58）**：扣费移出游戏主线程，商店扣款、发货与统计一次提交；部署需停服、清缓存冷启动。
- **拆除监控与最近玩家**：已确认豁免的连接不再进入拆除快照分析；最近玩家缓存按时间单趟更新，离线查询优先使用最新命中。手动封禁共享 IP 前统一复核受影响在线玩家的管理权限。
- **性能优化系统 v2 热修复与强力快照调频**：为入服/资产传输保护窗口增加单连接 25 秒上限防弱网僵尸连接锁死 `trafficLevel`，修复 `stabilizeTrafficLevel` 在 L2/L3 交替时重置防抖计数的问题，收紧空闲期单慢连接误触网络保护；`syncThrottle` 升级为 `200ms → 440ms → 800ms`（可调至 `1000ms`）两段式强力节流并引入 `20ms` 步长、`40ms` 降档死区与日志降噪，新增 `/syncthrottle` 管理指令，详见 `docs/performance-guard.md`。
- **服务器流畅度**：自动和投票存档在后台压缩写盘，保留原存档格式和回档入口；高压单位筛选不再对全部候选排序，清理规则和顺序不变。
- **性能优化系统 v2（#56）**：修复 `syncThrottle` 重启残留卡死 320ms 与 `limitLogicPacket` 速率公式/反射开销，新增 `blocksync` 降频、`planPreviewSyncTime` 蓝图预览限频、`healthSyncTime` 血量合并与 `200~380ms` 连续快照调频；引入传输尖峰抑制窗口、TPS 恢复线生效、上行升档防抖、分帧单位清理、逻辑处理器分级 O(K) 关闭/O(1) 恢复、移除 PPS 拆 `scathe`、精准挂机弹窗、自适应人数联动预算×85% 与高压回缩，新增 `/pressure diag` 并增强主线程 Watchdog（64 帧栈深+JVM/GC），移除过时 `tpsLimit.kts`，详见 `docs/performance-guard.md`。
- **核心 4 级邮件可配置无上限 MDC 发放（含 `.kt` 需停服清缓存更新）**：`MdtStorage.kt` 与 `mailSystem.kts` 新增可配置 `dailyMailMdcLimit`（默认 `0` 无上限，严格限定核心 `4` 级发信、`4-` 不可发信），单封抽奖券上限保持 `99` 张；详见 `docs/mail-system.md`。
- **社区合规治理、`4-` 常务管理隔离、统一 18+ 扩展玩法协议与门户规则页**：新增 `4-` 常务管理等级（保留日常高权、手改资历、手发成就、神权菜单、非 4 级账号改密、自设 MDC 与无限点赞，硬禁 `/js`、改等级、删号、`scriptAgent.*`、改他人 MDC、改 4 级账号、锁定 Wiki 与邮件发奖）；新增 `trustPointReward.kts` 被赞方每日获赞 MDC 上限（默认 `500`、可配置）；新增独立表 `MdtRiskAgreements` 与统一模块 `wayzer/user/riskAgreement.kts`（`/agreement`）为高波动签到、抽奖大厅、商店抽奖/终极随机提供首次 18+ 确认并落库；保留高波动/久留美签到广播与社区技能原名，柔化易误解台词；将 `facephd` 改造为纯荣誉无转币预言对决，默认关闭 `/pay`、个人 `/redpacket` 与邮件计次互换；补齐进服公告、幂等规则 Tips 补种、锁定合规 Wiki、门户 `rules.html`、`CF-Connecting-IP` 识别及 Cloudflare Tunnel 备用模板，详见 `docs/compliance-rules.md`。
- **生产更新器**：用 `-Commit` 锁定各组件的部署版本。脚本回滚按备份完整恢复，涉及 `.kt` 的更新和回滚必须停服，清理 `.ktc` 后手动冷启动。
- **封禁系统与原版 `settings.bin` 联动及防误封拦截**：拦截游戏内原版玩家列表「封禁」按钮误触发的永久+IP连坐封禁，打通 `/banlist`、`/banips`、`/unbanX`、`/unbanip` 与 `/security check` 对原版 `settings.bin` UUID/IP/网段封禁的展示、校验与同步解除。
- **服务端运行基线升级至 MindustryX B513（v160.8）**：主服（MDT DO）与分服（MDC DO）服务端 JAR 基线同步跟进至 `server-2026.11.28.B513.jar`（Mindustry v160.8 / `prerelease-2026.11.28.B513`），门户展示标签与兼容/架构/部署文档同步更新。
- **每日/每周签到系统（#46）**：新增 `wayzer/user/signIn.kts`（`/signin`、`/签到`）、`MdtSignInDaily`/`MdtSignInWeekly` 表及 `DatabaseFeature.SignIn`（`/signintoggle`、`/signinadmin`），按信任等级发放基础 MDC 与 `3++`/`4` 级自然周工资，提供稳妥（`×1`）、赌狗（`-2.5x~+2.5x`）与 2 级资历解锁的 `[pink]久留美`（`-100x~+80x`）模式（负倍率最低扣至 `0` 且不扣累计 MDC）、3 秒两段式全服广播及「今日排行榜」Top 10 子菜单，详见 `docs/trust-system.md`。
- **随机形态菜单扩展与移除每日 MDC 奖励**：`/randomform`（`/随机形态`、`/变换形态`）及个人中心「随机形态」入口统一升级为 MenuV4 形态选择面板（支持直接选择目标形态、随机抽取与恢复原状，并支持附带形态名/`random`/`clear` 参数），同步删除每日变换形态发放 MDC 的设计并更新 `/help` 文案。
- **上行超限挂机检测豁免 3++ 与 4 级管理**：`wayzer/reGrief/inactivePressureCheck.kts` 新增配置项 `exemptStaffEnabled`（默认开启），静默豁免已登录 3++/4 级及有效 `UUID+USID` 双因子协管凭据玩家，维持全服总人数触发门槛并在等待期间登录/提拔或超时移出前动态复核，详见 `docs/performance-guard.md`。
- **游戏内邮件系统与抽奖券/资产原子交换（#42）**：新增 `wayzer/user/mailSystem.kts`（`/mail [admin]`、`/mailtoggle`、`/mailstaffbind`、`/mailstaffunbind` 与个人中心「游戏邮件」入口）及 `MdtStorage` 6 张禁用级联外键的邮件/审计/券批次/双因子凭证表；发信与邮件管理（支持以服务器或个人名义、自由分段正文或预设模板编写，每人每日单人面额 `500 MDC` 行锁限额且不乘人数、每封 `0~99` 张单抽券、300 条/批全服派发与「永久有效/截止前登录补发」互斥、超时滞留 `DISPATCHING` 自动清理与手工「作废清理」、已领不追回的撤回）及计数型资产单向划转/双向原子互换后端接口均仅限 `4` 级管理员（`3++` 取消发信/管理/交换权限，仅保留个人收件箱及 `/mailstaffbind` 绑定后收件/领奖与 `/lottery` 资格与转正自动归档）；并接入通用奖励注册表（`MDC` / `LOTTERY_TICKET`）、`/lottery` 同事务 FEFO 优先核销/异常回滚与死锁退避重试，详见 `docs/mail-system.md`。
- **MenuV4 手机横屏适配（第一阶段）**：手机端默认开启整页一体滚动与非全屏弹窗全屏滚动防裁切，筛选芯片条在滚动容器内降级为响应式显式换行并收紧部分组件纵向间距，主菜单右上角与 `/uimode` 支持实时切换标准/横屏模式（同步 `tools/menu-preview` 横屏预设与 `scroll_pane_starved` 体检）；另合入红包详情卡片 `SURFACE_CARD_BG` 与背景防呆兜底。
- **数据库与公开榜单**。游戏服支持 PostgreSQL 17 与 HikariCP，持久化读写移出游戏主线程。提供 H2 和 KV 的离线迁移与核验工具，门户可从只读视图展示五类脱敏排行榜。
- **体验细节与玩法系统批量补强**：移除 `musicJukebox` 点歌带宽预算与队列人数上限拒绝逻辑并升级网易云分享链接解析（`163cn.tv` 短链跳转、`v3/song/detail` 与 `enhance/player/url` 双路兜底、放宽输入框长度）；解除 `fortune`/`gaokao`/`omg`/`imcute`/`lottery`/`proto_fireworks` 等非战局技能限制；新增文言夫子等随机形态并修复文案错字；补齐 `/rank` 全服个人排名/4 项新榜单及全榜单真实账号口径；为 `/redpackets`、`/grab` 与 `/seniority`（同屏展示资历与信任进度）上线 MenuV4 界面并扩充 8 项新系统成就；优化 `/lottery` 界面去重、持久化跳过动画、防换局携带菜单、修复三选一重复兜底并打通图鉴与 `/skill protocol` 跳转。
- **全服业务菜单与投票表态弹窗统一升级至 MenuV4（下线 MenuV3）**：补强 `coreMindustry/lib/menuV4.kt`、`menuV4Theme.kt`、`menuV4Components.kt`、`menuV4Textures.kt` 与 `menuNav.kt`（客户端原生 `Scl.scl()` 缩放、`buttonTable` 默认 `minWidth(0f)` 与容器 `maxWidth` 防长文案撑爆、双池 `pinned`/`LRU` 贴图流、`*Small` 图标防压字、`responsiveGrid`/`responsiveListColumn` 及 B/C 卡片组件）；将 `/maps`、`/help`（统一 `其他`/`全部` 排版、归类指令、收敛玩家页色标与权限胶囊、同步带参换图 `65%` 提示及未绑定邮箱/新手教程焦点卡）、`/vote`、`wayzer/vote.lib.kt` 通用投票确认弹窗、`/playerinfo`、`/recentplayers`、`/wiki`、`/posts`、`/achievements`、`/rank`、`/shop`（合并 `/skillshop` 与 `/titleshop` 并保留直达指令，称号商店/抽奖大厅增设克制焦点卡）、`/title`、`/skills`（含 3 级/杂交/神权）、`/lottery`、`/account`、`/music`、`/sfx`（单页隐藏分页栏并隐藏宿主机绝对路径）、检举与管理后台（含 `/banlist` 窄屏双行头部）统一迁至 MenuV4，移除 `coreMindustry/lib/menuV3.kt`；同步补强 `tools/menu-preview` 渲染/体检规则与 `tools/mdt-dev.ps1` 的 `sa listFailed` 异步日志过滤。
- **带参数换图投票门槛调整**：`/vote map` 与 `/vote nextmap` 带 DP/标签参数时的通过门槛由 80% 下调至 65%（无参保持 51%）；为支持运行中免停服热更新，暂不修改 `vote.lib.kt` 核心库中的静态帮助括号文案。
- **一键游客全封闭锁定与防御收口**：移除并归档 5 个攻防临时防御脚本（`ipRangeBan`/`freeProxyGuard`/`guestEarlyChatBan`/`guestEntryLock`/`guestVoteGuard`），保留 `joinNameDisplay.kts` 并改为仅折叠名字超原版上限 75% 的游客；新增 `wayzer/security/guestLockdown.kts`（`/guestlock` + `/security` 一键按钮）并将 `MenuV3`/`MenuV2`/`UtilTextInput` 全面接入 `IMenuOpenGuard`，开启后剥夺未登录游客全部游玩、发言、注册、投票与非登录菜单能力。
- **账号防 UUID 冒充升级与审计加固**：保持信任 USID 并在自动登录时刷新 `lastIp`；已绑定 UUID 遇到 USID 不匹配且跨 `/24` IP 跳跃时在连接入口隔离为独立游客会话，且认证态封禁与离线 IP 解析与游客 UUID 解耦；同步采纳安全审计修复（`rpcService` 单机进程内直连关闭 RMI 网络监听、`/forceUpdate` 仅控制台、`/load` 路径校验、点歌/像素画 SSRF 防护、外部图屏蔽特权简介标签与 `@pure`/`@noSkills` 防关闭、`/bindemail` 跨 QQ 迁移加密码校验、游戏内登录按 QQ 退避且换图不清零、`stats-web` 历史事件检索预算防 503 与 `HEAD`/`429` 修复）。
- **修复地图参数/标签 DP 回档消失**：回档（`SaveProvider`）时跳过原地图简介标签覆盖、在 `MapLoadFinishedEvent` 以最终 `rules.tags` 刷新 DP 策略，并优先接管存档内已载入的 DP 资产（`adoptServerCpIfLoadedInWorld`），避免二次重载清场删掉存档中的 DP 建筑、单位、物品与规则。
- **安全/经济/门户综合加固**：修复账号/游客封禁绕过与 `/unbanX` 通配符误删、删号与 `/emailbind reset` 邮箱/QQ 索引残留、全仓 `.with()` 占位符注入、MDC/红包并发原子锁与 `/rank` SQL 过滤、`@e[guest=false]`/`/tp NaN`/方括号解析、登录与改密 PBKDF2 异步化，以及 `stats-web` 防慢包/静态白名单/去 URL token 与 `email-service` POST 发信/降权。
- **全服菜单 MenuV3 升级与资源同步更新器**：整合 `/help`、`/maps`、`/vote tutorial`、玩家信息、账号、技能、排行榜、称号与商店菜单至 MenuV3，新增 `updater/update-assets.ps1` / `.bat` 支持同步 `assets/` 贴图与音效资源。
- **IP 准入风控**：新增 `wayzer/security/ipAccessGuard.kts` 与 `/ipaccess`，连接握手期按机房/数据中心、VPN、Tor、Cloudflare 四类 CIDR 名单拒绝入服；名单异步加载为内存区间表（握手零 IO），支持白名单、`log` 观察模式与运行时下载更新。
- **IP 封禁支持离线+按 IP 直达**：原 `/banip <玩家>` 改名为 `/banipuid`，在线优先、离线用最近玩家记录（≤1000 条）/账号最近登录 IP 解析后封其最近一次 IP；新 `/banip <IP>` 直接按 IP 封禁，能关联到玩家时沿用目标等级边界并记录关联玩家名/UUID。
- **最近玩家查询升级 MenuV3**：记录上限 80→1000，`/recentplayers` 每页 25 条分页，新增按玩家名/短ID/UUID/IP 搜索（结果按 uid/uuid 去重、命中片段高亮、完成后弹结果页），搜索为内存扫描并限制 8 秒预算，不查库。
- **抽奖系统 v3 全面升级（#24）**：升级 World Markers 视觉引擎与 6 套自制透明 PNG 法阵贴图，新增超越档（0.8%）与 11 项传说/超越协议技能（`/skillshop` 与 `/skill shop` 升级 MenuV3 双页签与抽奖互通），落地 3 选 1 弹窗、个人 80/300 双重保底、每日免费削弱抽与全服 300 抽共享三波 `300~500 MDC` 系统均值红包雨。
- **MDC 经济账户化重构**：MDC 的读写、获取、展示、转账/红包、商店、面对面读博与排行榜统一收口为仅已登录账号（`account:<id>`）可用，彻底阻断冒用他人 UUID 继承、转出或借注册/登录窃取 MDC；移除 `ConnectAsyncEvent` 写库与主线程同步查库，仅对原先已绑定同一账号的旧设备在认证成功后并回历史残留，并修复 `/trustpoint` 自动定位账号与防误改。
- **标准 Minecraft 风格目标选择器升级**：基于 `SelectorSyntax` 升级 `wayzer/cmds/unitSelector.lib.kt`，支持玩家与单位双模型（含无单位观察者）、`@e/@a/@p/@r/@s`、否定条件 `!`、`distance/r/rm`、`limit/c`、`sort=nearest|furthest|random|arbitrary`、`player/ob/guest`、精准中文报错与单目标护栏（惩罚/封禁/账户命令禁群选），并全面接入 `/kill`、`/tp`、`/effect`、`/team` 与 `/spawn`（兼容旧 `@t[...]`/`@u[...]`）。
- **通用抽奖系统**：新增 `/lottery`（`/抽奖`，`/skill` 主菜单并列入口，已登录且资历 ≥ 2 级开放）与 `/lotteryadmin`，内置能力/武器双槽模块化架构（32 主力单位、23 能力 + 22 武器共 45 模块、14 款招牌预设含 T5 180 秒限时）、混沌枪膛与 MenuV3 工业横幅四页签大厅及大世界演出，`MdtLotteryPity` 持久化 80 抽保底，详见 `docs/lottery-system.md`。
- **通用命令词法底座与换图启动参数/标签体系**：新增 Minecraft 风格 `@target[k=v,...]` 词法解析底座（`coreMindustry/lib/selectorSyntax.kt`）与中立地图标签注册表（`coreMindustry/lib/mapTags.kt`），支持 `/vote map`、`/vote nextmap`（无参 51% / 带参 80%）与 `/host` 附加 `@map[dp=...,unlimited=true,pure=false]`（别名 `@opt[...]`），新增 `@Unlimited` 标签脚本与 `/loadmapscript @标签` 支持，并修复换图规则加载与标签移除时序。
- **密码重置与改密设备吊销**：管理员 `/setpassword` 重置密码时在同一事务内吊销名下所有设备的自动登录绑定并安全退出在线会话（不踢人）；玩家自助 `/changepassword` 保留本机绑定并吊销其他设备的自动登录。
- **文档与工程规范重构**：精简重组 `docs/` 为四层现行文档（`architecture.md` / `workflow.md` / `dev-and-debug.md` / `deployment.md` / `backlog.md`），建立 Issue 驱动大改动、`.scratch/` 临时草稿箱与 `CHANGELOG.md` 分层体系，移除历史流水账与会话黑话文档。
- **入库开发调试工具链**：新增统一脚本 `tools/mdt-dev.ps1`（静态体检含 KDoc/`listenTo`/`@file:Depends`/文档防退化 Linter、无头冷启动、Socket 控制、热重载验收、Web/Email 隔离冒烟），并在本地主工作区新增双仓同步脚本 `tools/sync-repo.ps1`。
- **启动器 Socket 竞态修复**：`mdtserver/start-server.ps1` 先关闭 `socketInput` 再配置端口与地址后启用，消除 `Trigger.socketConfigChanged` 连续重启监听线程导致的 6859 绑定竞态；新增 `-Once` / `-Headless` / `-PidFile` 参数。
- **脚本卫生修复**：修复 `stats-web/start-web.bat` 换行符为 CRLF。

## 2026-11

- **2026-11-23** `fix(account)`：同 IP 小号公开广播隐藏完整游戏 UUID，仅保留名字与短 ID（日志仍留完整记录供管理排查）。
- **2026-11-22** `fix(mdc)`：封存已绑定账号 UUID 的游客态 MDC，连接/登录时自动并回账号，补齐 `accountAuth` 对 `trustPoint` 的 `@file:Depends`。
- **2026-11-19** `fix(idleBreakGuard)`：自然墙体/矿石等环境方块（`!block.hasBuilding()`）豁免批量拆除统计（V0.1.7）。
- **2026-11-16** `feat(web)`：门户 DP 上传单文件上限提高到 30 MB，地图保持 10 MB。
- **2026-11-16** `fix(idleBreakGuard)`：沙盒与编辑器模式豁免检测，忽略空 plan（V0.1.6）。
- **2026-11-07** `feat(idleBreakGuard)`：新增 21 种基础建筑豁免、接收台黑名单（只罚不还原）、多格建筑锚点修复与重连保留 OB 记录（V0.1.5）。
- **2026-11-06** `fix(web)`：门户安全加固（慢 body 限时、先验密码登录退避、`/api/health` 分级脱敏、公开事件流去 UUID 与指令过滤）。
- **2026-11-06** `feat(idleBreakGuard)`：非游客改为每日 04:00 后首次进服触发监控，游客每次进服监控。
- **2026-11-02** `feat(map)`：新增地图简介标签 `@dp` / `@nodp` 控制外部 DP 自动加载（`wayzer/map/mapDpTags.kts`）。
- **2026-11-02** `feat(account/email)`：主服上线 QQ 邮箱注册/补绑（移除旧 `/captcha`）、入服 10s 引导弹窗、本地 `email-service` 计划任务部署与限流（每日 100 封 / 全服注册 30 封每小时）；新增主服/分服一键更新脚本。
- **2026-11-01** `feat(updater)`：生产更新器支持运行中热更新（console socket 逐个 `sa unload/load` + `script-load/current.log` 判定 + 全服 `say` 广播）。
- **2026-11-01** `feat(quickOps)`：`/quickops` 协管快捷操作菜单迁移至 MenuV3 分页，支持 3++/4 免投票直达。

## 2026-10

- **2026-10-31** `feat(guard)`：新增新玩家批量框选拆除监控插件 `idleBreakGuard.kts`。
- **2026-10-28** `feat(punishment)`：检举投票收拢为仅已绑定玩家可发起与投票，赞成率阈值调整为 75%。
- **2026-10-26** `fix(menuV3)`：修复 `MenuV3.send()` 重发未回收旧 token 导致翻页自动关闭菜单的问题。
- **2026-10-24** `feat(security/punishment)`：新增 DOS 黑名单受信任 IP 白名单 `/doswhitelist`；投票观战取消 24h 自动到期（社区决议长期有效，非管理员直接观战仍保留 24h 上限）。
- **2026-10-18** `feat(web/punishment)`：门户 Web 新增服务器日志下载/尾部预览、历史事件抽屉与宿主机上行带宽卡；检举体系升级两段式投票检举、1 天/3 次永久直接限制、6 次永久限制类投票。
- **2026-10-17** `feat(core/web/punishment)`：升级 `stats-web` 为三页服务器门户与实时事件流；落地惩罚检举体系、`/votednd`、`/votetutorial`、`/vote quitMute`；新增 `scriptdiag` 诊断指令与 KDoc 嵌套块注释扫描器；完成全仓 `listen` → `listenTo` 修复与 DP 宽容加载改造。
- **2026-10-16** `chore(baseline)`：服务端基线跟进至 Mindustry v160.7 / MindustryX B509。
