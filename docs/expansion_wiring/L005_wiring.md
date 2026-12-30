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
