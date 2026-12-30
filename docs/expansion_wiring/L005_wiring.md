# L005 公会技能协议扩展接线说明

## 1. 背景与覆盖操作码

本扩展位于 `org.jfzr.expansion.l005` 独立包内，用于在不改动存量共享表（`p12_wire_schemas.tsv`）与既有回归兼容性的前提下，补齐公会技能协议的 3 字节客户端包尾解码与 S2C `0x6CCE` / `0x7E87` 推送及全会快照刷新：

- `0x3C2D`（`RequestLearnGuildSkill`）：双兼容解码 + 事务内采样时钟 + 成功广播 `0x6CCE`（`ChangeGuildSkillInfo`）并触发 `GuildSync.refreshGuild`，失败单播 `0x7E87`（`GuildSkillPointUseFailed`）。
- `0x3D31`（`RequestExtendGuildSkillExpiration`）：双兼容解码 + 事务内采样时钟 + 填充 `0xFA99` 回包字段 + 成功触发 `GuildSync.refreshGuild`。
- `0x5CBC`（`ExpireGuildSkill`）：双兼容解码 + 事务内采样时钟 + 成功触发 `GuildSync.refreshGuild`。
- `0x78E9`（`RequestResetGuildSkill`）：双兼容解码（含 0 参 + 3 字节尾）+ 事务内采样时钟 + 填充 `0x502E` 回包字段 + 成功触发 `GuildSync.refreshGuild`。

## 2. 次日挂载到总路由的 2 行委托代码

在 `server-source/src/main/java/org/jfzr/feature/P12WaveHandlers.java` 的 `applyBusinessLogic(...)` 中（`case 3 -> P12SocialService.handleWave3(...)` 之前），增加以下 2 行委托即可接管 4 条公会技能路由：

```java
if (org.jfzr.expansion.l005.L005GuildSkillDispatcher.supports(packet.opcode())) {
  org.jfzr.expansion.l005.L005GuildSkillDispatcher.handle(context, stateDao, clientSession, packet, overrides);
  return overrides;
}
```

> 说明：
> 1. `0xD288`（公会改名）不在 `L005GuildSkillDispatcher.SKILL_OPCODES` 内，继续走原有 `GuildExpeditionService` 路由，零影响既有改名冷却回归。
> 2. 无需修改 `p12_wire_schemas.tsv`（`0x3C2D` 保持 `s2c=0`），`0x6CCE` / `0x7E87` 由 `L005GuildSkillDispatcher` 直接通过 `GameContext.sendRaw` 推送。

## 3. 验证与回滚

- **上线前验证**：
  - `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
  - 运行 `org.jfzr.expansion.L005GuildSkillWireAndConcurrencyTest`
  - 运行 `org.jfzr.game.GuildSkillAndRenameRegression`
- **零冲突回滚**：移除上述 2 行委托代码即可瞬时回退到存量 `GuildExpeditionService` 路径，无数据库结构或协议表残留。
