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

---

<!-- Merged from PR #935 -->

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

---

<!-- Merged from PR #942 -->

# L005 扩展挂载说明：0xB263 公会贡献榜回包与账号级签到护栏

本扩展位于独立包 `org.jfzr.expansion.l005`，零侵入存量共享文件与 Astra 禁区（绝不触碰 `DailyTimer.java`、`Database.java`、`*Migration.java` 或 L004 公会 Boss/争霸榜单查询）。

## 次日一键挂载（仅需 2 行注册代码）

### 第 1 行：拦截 `0xB263`（`RequestContributionRank`）并返回 `0xBE91` 贡献榜回包

在 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java` 的 `binaryRequest(...)` 中、`P12WaveRouter.tryHandle(...)` 之前插入 1 行：

```java
if (org.jfzr.expansion.l005.L005GuildContributionHandler.tryHandle(game.ctx, session, packet)) { return; }
```

### 第 2 行：在公会登录/在线交互入口启用账号级跨日签到护栏

在 `server-source/src/main/java/org/jfzr/game/GuildSync.java` 的 `afterPacket(...)` 入口（以及需要在线跨日补偿的交互处）替换或前置 1 行：

```java
org.jfzr.expansion.l005.L005GuildAttendanceGuard.tryAttend(context.database(), session.characterId());
```

## 配套记账调用（按业务埋点按需接入）

当角色产生真实公会贡献行为时，调用带账号/角色归属校验的原子记账入口（同时更新 `guild_member.contribution` 与按东八区周四 06:00 对齐的 `guild_member_weekly_war`）：

```java
org.jfzr.expansion.l005.L005GuildContributionHandler.recordContribution(
    context.database(), session.accountId(), session.characterId(), delta);
```

## 回滚方式

移除上述 2 行调用即可立即回退至原行为；隔离表 `l005_guild_account_attendance` 不影响任何存量表结构与外键约束。

## 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc server-source/src/test/java/org/jfzr/expansion/L005ContribAndAttendanceBoundaryTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L005ContribAndAttendanceBoundaryTest
```

---

<!-- Merged from PR #949 -->

# L005 公会文本定长净化与公告/宣传幂等短路接线说明

## 1. 背景与目标

- **根因 1（转义后 5 倍膨胀与二次转义）**：`GuildGovernance.java:L20-L33` 的 `sanitizeText` 先按 `maxCodePoints` 校验原文本，再将 `&`/`<`/`>` 展开为 `&amp;`/`&lt;`/`&gt;`，未对转义后码点长度复检，导致宣传语（128→640）、公告正文（512→2560）和头衔（16→80）可膨胀 5 倍；同时客户端回显已转义文本再次提交会被二次转义为 `&amp;amp;`。
- **根因 2（重复提交写库与全公会广播）**：`GuildGovernance.java:L427-L482` 的 `editGuildNotice`（`0x6F91`）与 `editGuildPromotion`（`0x63DD`）未像 `editMemberMemo`（`L548`）那样做等值短路，重复提交相同内容仍执行 `UPDATE game_guild` 并返回 `changed=true`，触发 `GuildSync.refreshGuild` 全公会广播。
- **隔离模块**：`server-source/src/main/java/org/jfzr/expansion/l005/L005GuildTextGuard.java`。本次提交不修改任何存量共享文件。

## 2. 次日一键挂载（2 处委托接线）

在 `server-source/src/main/java/org/jfzr/data/dao/GuildGovernance.java` 中导入 `org.jfzr.expansion.l005.L005GuildTextGuard`，完成以下 2 处最小委托即可生效（`GuildHandler` 已有 `if (change5.changed()) GuildSync.refreshGuild(...)`，无需改动）：

### 接线 1：委托文本净化（`GuildGovernance.sanitizeText`）

```java
static String sanitizeText(String raw, int maxCodePoints, boolean allowNewline) {
  return L005GuildTextGuard.sanitizeBounded(raw, maxCodePoints, allowNewline);
}
```

### 接线 2：公告/宣传等值短路（`editGuildNotice` / `editGuildPromotion`）

在 `editGuildNotice`（`L444` 后、`UPDATE game_guild` 前）插入：

```java
if (!L005GuildTextGuard.isNoticeChanged(currentGuild, title, content)) {
  return new GuildDao.Change(0, currentGuild, editId, false);
}
```

在 `editGuildPromotion`（`L473` 后、`UPDATE game_guild` 前）插入：

```java
if (!L005GuildTextGuard.isPromotionChanged(currentGuild, promotion)) {
  return new GuildDao.Change(0, currentGuild, editId, false);
}
```

## 3. 挂载前边界核对

- `L005GuildTextGuard.sanitizeBounded` 强制要求**转义后码点数 `<= maxCodePoints`**。
- 次日挂载后复跑 `GuildTextAndHierarchyAdversarialRegression` 时，请核对 Case C 中两处测试夹具阈值：
  - 成员头衔 `rawTitle = "<b>A&B</b>"` 转义后为 26 码点（大于 `MAX_MEMBER_TITLE_CODE_POINTS = 16`）；
  - 公告标题 `HTML_PAYLOAD` 转义后为 61 码点（测试夹具 `MaxNoticeTitle = 60`）。
- 线上若需保持短 HTML 文本可保存，确认 `guild_rule` 阈值或调整对应测试夹具即可，所有合法中英文及转义后不超限的 `<script>`/`<font>` 短文本行为保持不变。

## 4. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
mkdir -p /tmp/l005-tc
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l005-tc \
  server-source/src/test/java/org/jfzr/expansion/L005GuildTextGuardTest.java \
  server-source/src/test/java/org/jfzr/game/GuildTextAndHierarchyAdversarialRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l005-tc:$CP" org.jfzr.expansion.L005GuildTextGuardTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l005-tc:$CP" org.jfzr.game.GuildTextAndHierarchyAdversarialRegression
```

---

<!-- Merged from PR #985 -->

# L005 公会远征查询与 0xAA6D 结算推送挂载指南

## 1. 模块范围与协议映射

独占包：`org.jfzr.expansion.l005`（零侵入存量源码）。

| 方向 | C2S Opcode | S2C Opcode（实机结构表） | 协议表别名（`opcodes.csv`） | 消息名 | 负责类 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 查询 | `0x7C2A` | `0xC2CC` (49868) | `0xFD95` | `GuildExpeditionClearInfoResult` | `L005ExpeditionQueryHandler` |
| 查询 | `0xD84B` | `0xC6F4` (50932) | `0x3987` | `GuildExpeditionTopRankList` | `L005ExpeditionQueryHandler` |
| 推送 | — | `0xAA6D` (43629) | `0xD24F` | `GuildExpedtionClearPointResult` | `L005ExpeditionClearPush` |

> 说明：`0xC2CC` / `0xC6F4` 对齐 `native_structured_schema.xml:L60,L108`，`0xAA6D` 对齐 `p12_s2c_catalog.tsv:L376`；`0xFD95` / `0x3987` / `0xD24F` 为 `opcodes.csv` 的 `hash16(md5(fullname))` 静态别名。

## 2. 次日一键挂载（2 行注册代码）

### 2.1 在 `P4ReadOnlyQueries.handle(...)` 优先委派（推荐）

在 `server-source/src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java` 的 `handle(GameContext context, Session session, Packet packet)` 入口（`WearSync.selected(context, session)` 校验之后、`Packet response = response(...)` 之前）插入以下 **2 行代码**：

```java
if (org.jfzr.expansion.l005.L005ExpeditionRouter.tryHandle(context, session, packet)) {
  return true;
}
```

挂载后行为：
- `0x7C2A` 与 `0xD84B` 不再落入 `NativeStructuredCodec.absentState(...)` 静态空回包，而是由 `L005ExpeditionQueryHandler` 只读查询 `guild_expedition_run` 与 `guild_expedition_contrib` 真实已结算数据。
- `P4FeatureRouter.guarded(...)` 继续统一捕获非法 `guildScope`（如 `guildScope=2`）或非法 3 字节包尾抛出的 `IllegalArgumentException`，保持原有拒绝语义不变。
- 其他所有 `P4ReadOnlyQueries` 只读查询（如 `0xA135`、`0x2F1A`、WorldBoss 查询等）完全不受影响。

### 2.2 可选：`GameHandler` / 副本结算点挂载 0xAA6D 推送

若需要在单人/小公会通关远征后立即推送 S2C `0xAA6D`，在受信任的远征结算调用点追加：

```java
org.jfzr.expansion.l005.L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
    context, session, stageHash, bossMaxHp, damageDealt, diamondPool);
```

或对已通过 `GuildHandler.settleExpedition(...)` 结算完成的 `runId`，仅以只读方式构造并下发推送：

```java
var push = org.jfzr.expansion.l005.L005ExpeditionClearPush.buildPushForSettledRun(
    context.database(), session.characterId(), runId);
if (push.ok()) {
  context.sendPacket(session, push.pushPacket());
}
```

## 3. 回滚拆除步骤

1. 删除 `server-source/src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java` 中上述 2 行 `L005ExpeditionRouter.tryHandle(...)` 委派代码（以及若已挂载的 `L005ExpeditionClearPush` 结算调用）。
2. 重新执行构建与回归验证：
   ```bash
   JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
   ```
3. `0x7C2A` 与 `0xD84B` 即刻无损回退至 `P4ReadOnlyQueries` 原有的 `absentState` 静态行为；`org.jfzr.expansion.l005` 包不写入任何新表结构，无需数据库回滚迁移。

---

<!-- Merged from PR #1009 -->

# L005 远征结算计分风控与有界榜单查询接线清单

## 1. 接入范围与前提

- **新增扩展模块（零存量改动）**：
  - `server-source/src/main/java/org/jfzr/expansion/l005/L005ExpeditionAntiFarmGuard.java`
  - `server-source/src/main/java/org/jfzr/expansion/l005/L005BoundedExpeditionRankQuery.java`
- **不变量与主线 `main@c76e293b7` 安全契约对齐**：
  - 不修改 `guild_expedition_claim_lock` 主键 `(character_id, stage_hash, week_key)` 与钻石周锁语义；`diamondPool == 0L` 与 `> 0L` 均一致落库 `guild_expedition_claim_lock`。
  - 所有只读榜单查询严格不建表、不改表；写路径 `L005ExpeditionAntiFarmGuard.ensureSchema(conn)` 幂等补充 `guild_expedition_run.week_key` 列与复合索引。
  - **零分红防死锁闭环**：`settleAtomic` 在 `eligible.isEmpty()` 且存在历史伤害时原子零分红清场（`settled=1, state='CLEARED', diamond_pool=0`）并清空该 run 无效 `clear_points`，仅全无历史伤害时抛出 `BusinessRejectionException`。
  - **软删过滤与统一权限矩阵**：`isGuildMember`、`loadEligibleDiamondContribs`、`requireGuildOfficer` 均探测并缓存 `game_character.delete_at` 过滤软删角色；官员校验委托 `L005GuildAuthorityGuard`（`KEY_SIEGE` / `AUTH_KEY_SIEGE`），兼容无配置默认规则。
  - **钻石双写与溢出钳位**：`awardMemberDiamonds` 写入 `guild_expedition_wallet`（64 位防溢出钳位）并同步双写 `game_character.dia`（int32 防溢出钳位，与包私有 `PvpMatchStore.creditWalletIfPresent` 语义对齐）。
  - **伤害前置风控与全 32 位哈希周锁**：`recordDamageAtomic` 前置校验 `run.week_key` 跨周过期与 `hasWeeklyStageLock`；`hasWeeklyStageLock` 使用 `stageHash == 0` 覆盖负数 32 位哈希。

## 2. 次日一键替换委派（2 行核心接线）

待窗口开放解锁 `server-source/src/main/java/org/jfzr/pvp/GuildExpeditionService.java` 后，按以下 2 处委派替换即可生效（解锁后可将 `allocateDiamondShares` 与 `GuildExpeditionService.computeHamiltonSplit` 合并为单一共享工具）：

### 接线 1：伤害上报去保底通胀 + 结算收口周锁计分

将 `GuildExpeditionService.java` 的伤害累加（`L486`）与结算收口（`L605` 之前）替换为：

```java
L005ExpeditionAntiFarmGuard.upsertDamageOnly(conn, runId, characterId, playerName, effective, now);
L005ExpeditionAntiFarmGuard.finalizeSettledClearPoints(conn, runId, guildId, stageHash, weekKey, now);
```

### 接线 2：有界排行榜与 `stageHash` 白名单风控

将 `GuildExpeditionService.java` 的榜单分发（`L736-L747`：`0x2773`、`0x6E65`、`0xD65A`）委派到 `L005BoundedExpeditionRankQuery`：

```java
// 0x2773 / 0x6E65 / 0xD65A 入口委派：
L005BoundedExpeditionRankQuery.fillMyRankListOverrides(dao, characterId, packet, null, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, overrides);
L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(dao, characterId, packet, null, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, overrides);
L005BoundedExpeditionRankQuery.fillStageTopRecordOverrides(dao, packet, null, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, overrides);
```

## 3. 接线后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
mkdir -p /tmp/l005-test-classes
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l005-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L005ExpeditionAntiFarmTest.java \
  server-source/src/test/java/org/jfzr/game/GuildExpeditionLifecycleRegression.java \
  server-source/src/test/java/org/jfzr/handler/GuildExpeditionQueryRegression.java
java -cp "/tmp/l005-test-classes:$CP" org.jfzr.expansion.L005ExpeditionAntiFarmTest
java -cp "/tmp/l005-test-classes:$CP" org.jfzr.game.GuildExpeditionLifecycleRegression
java -cp "/tmp/l005-test-classes:$CP" org.jfzr.handler.GuildExpeditionQueryRegression /tmp/l005-q.db
```
