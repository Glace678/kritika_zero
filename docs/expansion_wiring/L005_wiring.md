# L005 公会技能属性计算与到期清理挂载说明

## 1. 次日 2 行挂载：`PlayerStatusCalculator` 委派至 `L005GuildSkillBonusEngine`

目标文件：`server-source/src/main/java/org/jfzr/game/PlayerStatusCalculator.java`（`applyCharacterBonuses`，第 332–333 行）

```diff
-        org.jfzr.feature.SoloGuildProgress.bonuses(db, equipmentSnapshot.characterId())
-            .forEach((calculateKey2, v) -> extra.merge(calculateKey2, v, Double::sum));
+        org.jfzr.expansion.l005.L005GuildSkillBonusEngine.computeActiveBonuses(
+                db, equipmentSnapshot.characterId(), System.currentTimeMillis())
+            .forEach((calculateKey2, v) -> extra.merge(calculateKey2, v, Double::sum));
```

效果：角色面板属性与 `SoloGuildProgress.skillSnapshot`（21060 协议快照）统一以 `guild_skill_state` 为唯一数据源，彻底消除脑裂；技能到达 `expiration_time_ms` 后无需官员上线即可实时回退。

## 2. 可选后续挂载：`0x5CBC` 普通成员安全触发与定时清理

- `GuildExpeditionService.java:L854`（`OP_EXPIRE_GUILD_SKILL`）：将 `SoloGuildProgress.expireGuildSkills(conn, characterId, reqGuild, skillArg, nowMs)` 委派至 `L005GuildSkillExpirySweeper.expireGuildSkillsForMember(conn, characterId, reqGuild, skillArg, nowMs)`，允许任意本公会成员仅清理已到期技能，杜绝提前关闭未到期技能。
- 定时清理任务：周期性调用 `L005GuildSkillExpirySweeper.sweepAllExpiredSkills(conn, System.currentTimeMillis())`（或按公会调用 `sweepExpiredSkills(conn, guildId, nowMs)`）幂等落库 `buff_active = 0`。
