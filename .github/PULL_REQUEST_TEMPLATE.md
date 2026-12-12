# PR 检查清单

> 提交前请逐项确认；未验证项与未覆盖平台请如实填写，不要留空或伪造。完整规范见 `AGENTS.md` 与 `docs/workflow.md`。

## 改动说明

- **关联 Issue**（部分交付用 `Refs #N`，最终完结可用 `Closes #N`）：`Refs #`
- **改了什么**：
- **为什么**：
- **受测基线与环境**：
  - 源分支 / 提交 SHA：
  - 操作系统：Windows / macOS / Linux
  - 数据库：PostgreSQL / H2 / 未涉及
- **影响范围**（勾选）：
  - [ ] `scripts/`（游戏插件脚本）
  - [ ] `scripts/wayzer/lib/*.kt` 或 `vote.lib.kt`（⚠️ 核心库变更，必须清缓存冷启动）
  - [ ] `stats-web/`（门户 Web）
  - [ ] `email-service/`（主服邮件服务）
  - [ ] `updater/`（更新器）
  - [ ] `tools/` / `docs/`
- **分服 `mdc-do` 状态**：无需同步 / 待同步（见 `diff-subserver`） / 已验证跟进

## 门禁与红线自查

- [ ] 静态检查与路径断链检查 **PASS（0 报错）**
- [ ] 未提交密钥、凭据、生产配置、运行数据或 `.scratch/` 临时文件
- [ ] 文档仅记录现行事实，无过程文档或会话黑话，未将局部例外误升格为全服规则
- [ ] 涉及玩家、运维或工作流显性变化，已在 `CHANGELOG.md` 顶部补充 1–2 行摘要

## 验证记录（按改动范围如实填写）

```text
# 示例：
# 静态体检：PASS（KDoc 0 / listen 0 / Depends 0 / 编码 PASS / 文档与路径检查 PASS）
# 冷启动汇总：共找到N脚本,加载成功N,启用成功N,出错0
# scriptdiag count：... | sa listFailed：(空)
```

- **未覆盖 / 未在当前平台实测项**（如 Windows `pwsh`、真实客户端、生产环境）：
- **回滚方式与风险**：
