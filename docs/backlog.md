# 当前未决与待实测事项（Backlog）

> **维护铁律**：本文件**仅保留当前尚未完成或待真实环境验证的事项**。  
> - 某项办结后**必须直接删除**，不要在本文件堆积过期条目；  
> - 新功能开发与中/大改动请直接创建 **GitHub Issue** 跟踪，不要堆进本文件。

---

## 待真实客户端 / 生产环境验证项

1. **B513 / v160.8 与 MenuV4 移动端兼容实机观察**：服务端运行基线已升级至 MindustryX B513（v160.8）且全服业务菜单已统一迁至 `MenuV4`（含手机横屏适配 `/uimode` 与原版 `Scl.scl()` 缩放），真实桌面端与安卓客户端的界面观感、横屏模式切换、内容同步与 DP 表现仍待玩家反馈确认。
2. **惩罚与检举系统完整多人链路**：检举两段式投票理由菜单、75% 仅已绑定玩家阈值、3 次/6 次双封禁、面板封禁态按钮、`/vote quitMute` 解除临时禁言、投票观战长期有效与直罚 24h 到期对照，均待有人环境端到端确认。
3. **投票免打扰与新手投票教程（8 页）实机排版**：`/votednd`（`scripts/wayzer/cmds/voteDnd.kts`）多投票并发体验与 `/votetutorial`（`scripts/wayzer/cmds/voteTutorial.kts`）8 页客户端排版待真实玩家反馈。
4. **DOS 黑名单 IP 白名单（`/doswhitelist`）首次生产演练**：`scripts/wayzer/security/dosWhitelist.kts` 已通过冷启动，尚未执行真实 `dosBlacklist` 触发 → 自动 `unBlacklistDos` → 重连恢复与跨重启回读验证。
5. **生产环境启用更新器运行中热更新首次演练**：开发服 e2e 已通过，生产侧首次启用需验证 6859 本机绑定、`script-load/current.log` 写入、运行中更新 `exit 0` 与游戏内 `say` 广播可见性。
6. **门户 Web 生产实机边界**：真实多 IP 公网登录、反代 `trustedProxies` 配置、DP 审核通过后 `externalcp load` 端到端热重载与宿主机带宽对照压测待生产观察。
7. **大型 DP 包与运行中卸载观察**：真实多人在线且玩家附身 DP 新增单位时卸载 DP 的清场 `failures=0` 表现，仍需在低人数窗口受控观察。
8. **最近玩家 MenuV4 面板与离线 IP 封禁实机验证**：`scripts/wayzer/ext/playerInfoTripleTap.kts` 最近玩家面板已升级为 MenuV4（记录上限 1000、每页 25 条、按玩家名/短ID/UUID/IP 搜索），`scripts/wayzer/security/banIpCommands.kts` 中 `/banipuid` 支持离线封最近 IP、`/banip` 支持直接按 IP 封禁。需真实客户端确认大列表滚动、搜索输入回传、结果页排版与命中高亮、移动端横屏适配；带玩家身份时的目标等级边界与生产环境封禁列表的关联玩家元数据待验证。

---

## 长期暂缓的已知优化项（暂不排期）

- **ScriptAgent 上游 issue #50（KDoc 内嵌 `/**` 静默截断）与竞态修复正式发行版跟进**：当前运行维护者修复构建 `c2823c1`，并由 `tools/mdt-dev.ps1 check` 静态规避 KDoc 截断，待上游正式发布后再评估升级。
- **局内资产热重载替代缓解**：热门曲目常驻与逐玩家资产指纹跳过等优化维持暂缓（详见 [v159-network-sync.md](v159-network-sync.md)）。
