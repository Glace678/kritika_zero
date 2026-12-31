# L005 公会零信任权限矩阵与 0xCA1A 白名单校验挂载指南

本模块位于 `server-source/src/main/java/org/jfzr/expansion/l005/L005GuildAuthorityGuard.java`，严格遵循零存量文件侵入约束。次日合入主线时，只需在以下 5 处执行 2 行替换/挂载即可完成全链路闭环。

## 1. 公会邀请（`GuildInvitations.java`）

- 位置：`server-source/src/main/java/org/jfzr/data/dao/GuildInvitations.java:L35-L38`
- 替换原硬编码 `List.of("MASTER", "MANAGER").contains(...)` 为：

```java
if (!org.jfzr.expansion.l005.L005GuildAuthorityGuard.canRecruit(
    connection, currentGuild.oid(), inviteId)) {
  return new GuildDao.Change(5, currentGuild, 0L, false);
}
```

## 2. 入会申请列表查询与广播过滤（`GuildApplications.java`）

- 位置 1：`server-source/src/main/java/org/jfzr/game/GuildApplications.java:L249-L255`（`applicants`）
- 位置 2：`server-source/src/main/java/org/jfzr/game/GuildApplications.java:L273-L277`（`notifyApplicants`）
- 在 `dao.transaction` 或数据库连接内使用 `L005GuildAuthorityGuard.canRecruit(conn, guild.oid(), characterId)` 替代硬编码 `MASTER`/`MANAGER`：

```java
if (!org.jfzr.expansion.l005.L005GuildAuthorityGuard.canRecruit(
    conn, guild.oid(), clientSession.characterId())) {
  sendApplicants(clientSession, 1L, List.of());
  return;
}
```

## 3. 公会技能学习/续期/过期与高危洗点（`SoloGuildProgress.java`）

- 位置：`server-source/src/main/java/org/jfzr/feature/SoloGuildProgress.java`
  - `learnSkill` (`0x3C2D`, L334)
  - `extendSkillExpiration` (`0x3D31`, L362)
  - `expireGuildSkills` (`0x5CBC`, L385)
  - `resetGuildSkills` (`0x78E9`, L420)
- 在 `GuildDao.loadOfficerGuild(...)` 之后追加 2 行矩阵守卫（`0x78E9` 默认仅 `MASTER` 允许，除非会长显式授予 `SKILL_RESET`）：

```java
// 0x3C2D / 0x3D31 / 0x5CBC:
if (!org.jfzr.expansion.l005.L005GuildAuthorityGuard.canManageSkills(conn, actor.oid(), characterId)) {
  return failLifecycle(actor);
}

// 0x78E9 (高危洗点，默认仅 MASTER):
if (!org.jfzr.expansion.l005.L005GuildAuthorityGuard.canResetSkills(conn, actor.oid(), characterId)) {
  return failLifecycle(actor);
}
```

## 4. `0xCA1A` 权限更新白名单校验与在线快照广播（`GuildExpeditionService.java`）

- 位置：`server-source/src/main/java/org/jfzr/pvp/GuildExpeditionService.java:L1686-L1706`（`handleUpdateManagementAuthority`）
- 使用 `L005GuildAuthorityGuard.applyAuthorityUpdate(...)` 替代原 `parseUpdateAuthorityRequest` + `loadAuthorizedActor` + `upsertAuthorityEntries`，并在成功后触发 `GuildSync.refreshGuild(ctx, guildOid)` 在线广播：

```java
var res = org.jfzr.expansion.l005.L005GuildAuthorityGuard.applyAuthorityUpdate(
    conn, 0L, actorCharacterId, body, System.currentTimeMillis(),
    guildOid -> org.jfzr.game.GuildSync.refreshGuild(ctx, guildOid));
```

## 5. 解散公会清理权限矩阵（`GuildGovernance.java`）

- 位置：`server-source/src/main/java/org/jfzr/data/dao/GuildGovernance.java:L143-L154`（`dissolveGuild`）
- 在删除 `game_guild` 前追加 1 行清理：

```java
org.jfzr.expansion.l005.L005GuildAuthorityGuard.cleanupDissolvedGuildAuthority(connection, guildId);
```

## 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
java -cp server-source/build/classes:app/lib/*:server-source/build/test-classes \
  org.jfzr.expansion.L005GuildAuthorityAdversarialTest
```

---

<!-- Merged from PR #924 -->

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
