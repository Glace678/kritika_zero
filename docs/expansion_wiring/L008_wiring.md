# L008 旁路反黑装备与投票活性协调器 — 次日 2 行接线清单

## 1. 概述
L008 模块完全位于独占包 `org.jfzr.expansion.l008`，不改动任何存量共享表结构。
上线接线仅需 **2 行核心注册**（外加 1 行可选 Boss 血量实时上报回调）。

## 2. 次日 2 行核心接线

### 接线 1：路由拦截（`PartyAndRankActivity.handlePartyAndRaid` / `P12WaveRouter` 调用 `RaidInstanceService.handlePacket` 之前）
```java
if (org.jfzr.expansion.l008.L008AntiKickPolicyEngine.tryIntercept(
    stateDao, characterId, clientSession, packet, overrides,
    notice -> context.sendPacket(clientSession, notice))) {
  return;
}
```
> 说明：当 `-Djfzr.l008.antikick.enabled=false` 时，`tryIntercept` 立即返回 `false` 并 100% 透传至存量 `RaidInstanceService.handlePacket`。
> 拦截覆盖 `0x4701`/`0x7227`（发起踢人）、`0x97F0`/`0x7CF9`（投票响应）与 `0xD9CF`（移除超时成员）。

### 接线 2：事件监听器挂载（服务启动阶段注册 `RaidInstanceService.setEventListener`）
```java
org.jfzr.pvp.RaidInstanceService.setEventListener(
    org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator.createEventListener(
        stateDao, org.jfzr.pvp.RaidInstanceService.eventListener()));
```
> 说明：订阅 `LEFT` / `KICKED` / `DISBANDED` / `FAILED` / `CLEARED` 事件，在目标离队或团本结束时原子清理 `raid_kick_vote`，在已投票成员离队时剔除幽灵票。

## 3. 上游战斗模块 Boss HP 上报（可选 1 行回调）

### 3.1 Boss 血量实时上报
在 Boss 掉血回调处插入：
```java
org.jfzr.expansion.l008.L008RaidGuardStore.updateBossHpRatio(
    stateDao, raidSerial, bossHpRatioBps, System.currentTimeMillis());
```
- `bossHpRatioBps`：万分比整数（`0..10000`，`3000` 表示 30% 血量）。
- 一旦降至 `<= 3000` bps，自动置位 `antikick_locked = 1` 且同场战斗不可逆解锁（仅在失败重开时由 `resetOnRaidRetry` 重置）。
- **降级兜底**：若战斗房间尚未接入上述上报，引擎自动按 `current_phase >= max_phases - 1` 触发最终阶段防踢硬锁。

### 3.2 通关结算窗口锁（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.engageSettlementLock(
    stateDao, raidSerial, 30_000L, System.currentTimeMillis());
```

### 3.3 贡献托管与反套利分账上限查询（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.LootCapQuote cap =
    org.jfzr.expansion.l008.L008RaidGuardStore.computeAntiArbitrageLootCap(
        stateDao, raidSerial, goldPool, diaPool,
        org.jfzr.expansion.l008.L008RaidGuardStore.configuredMinContribDamage());
```

## 4. 开关与紧急回退参数

| JVM 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.antikick.enabled` | `true` | 设为 `false` 立即关闭 L008 路由拦截，100% 回退至基线逻辑，且不影响存量表可读性。 |
| `-Djfzr.l008.disconnectGraceMs` | `180000` | `0xD9CF` 服务端强制断线宽限期（毫秒），下限硬钳制为 `>= 180_000L` ms，客户端传入值一律忽略。 |
| `-Djfzr.l008.minContribDamage` | `1000` | 托管分账有效贡献最低伤害阈值（过滤 1 伤害挂机号，呼应 `PROBE8`）。 |

---

<!-- Merged from PR #953 -->

# L008 统一存活态断言门禁与 P12 重生令牌强校验代理 — 接线清单

本文档记录 `org.jfzr.expansion.l008` 模块在次日集成窗口内的最小接线点与回滚方案。本批次交付严格遵守零存量文件冲突红线，未修改任何存量 `.java` 文件。

## 1. 核心 2 行路由替换

### 1.1 `GameHandler.bindPhaseCEAndCombatRoutes`（P12 24 个战斗上报 Opcode）
- 文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（约第 308–314 行）
- 替换前：
```java
    index.game(
        "combat.statusBuffAction",
        (h, s, p) -> org.jfzr.feature.P12CombatReports.handle(h.ctx, s, p),
        2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
        3165, 27871, 60248, 42293, 27432, 59922,
        1345, 5544, 30711, 61218, 64824, 48911, 4372,
        32596);
```
- 替换后：
```java
    index.game(
        "combat.statusBuffAction",
        (h, s, p) -> org.jfzr.expansion.l008.L008P12ReportGuard.handle(h.ctx, s, p),
        2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
        3165, 27871, 60248, 42293, 27432, 59922,
        1345, 5544, 30711, 61218, 64824, 48911, 4372,
        32596);
```

### 1.2 `CombatActionRouter.onStageReward`（通关翻牌领取路由）
- 文件：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`（约第 148 行）
- 替换前：
```java
    game.stageSettlement.claim(clientSession, packet.body());
```
- 替换后：
```java
    org.jfzr.expansion.l008.L008SettlementClaimGuard.claim(
        game.ctx, game.stageSettlement, clientSession, packet.body());
```

## 2. 权威复活令牌颁发点
在服务端权威复活（消耗复活币/复活石/每日免费复活后恢复血量并允许客户端上报 `OP_REBIRTH_POS (2408)` 的协调器）成功分支中，追加一次性令牌颁发调用：
```java
org.jfzr.expansion.l008.L008RebirthTokenRegistry.issueToken(session);
```
- 默认 TTL 为 `10_000ms`（可通过 `issueToken(session, ttlMs)` 定制）。
- 令牌绑定 `(characterId, dungeonRunId, deathOrdinal)`，且在 `L008P12ReportGuard` 收到 `OP_REBIRTH_POS` 时原子单次消费；当 `OP_LOCAL_DEAD` 到达时自动递增 `deathOrdinal` 并作废旧死亡周期的残留令牌。
- 会话下线或切图清理时，可同步调用 `L008RebirthTokenRegistry.clear(session)`。

## 3. 团本记伤与组队战斗/分装调用方切入清单

| 场景 | 原直接调用 | 替换为 L008 代理调用 | 门禁效果 |
| --- | --- | --- | --- |
| 团本战斗记伤 | `RaidInstanceService.recordCombatDamage(dao, raidSerial, characterId, damage)` | `L008RaidCombatLootProxy.recordAliveRaidDamage(dao, raidSerial, attackerSession, damage)` | 校验 `isSessionAlive(attackerSession)` 且在 `dao.runAtomic(false, ...)` 中核验 `raid_member.member_state == 1` |
| 组队怪物扣血 | `partySync.applyMonsterDamage(partySerial, monsterSerial, rawDamage, attackerCharId)` | `L008RaidCombatLootProxy.applyAlivePartyMonsterDamage(partySync, partySerial, monsterSerial, rawDamage, attackerSession)` | 联合校验 `Session` 存活态与 `PartyDungeonSync.MemberVitals.hp() > 0` |
| 组队掉落分配 | `partySync.assignDrop(partySerial, dropId, itemId, quantity, killerCharId)` | `L008RaidCombatLootProxy.assignAlivePartyDrop(partySync, partySerial, dropId, itemId, quantity, killerSession, memberSessions)` | 校验击杀者存活；若底层轮询/随机/队长分配命中死亡队员，代理层改派至存活候选成员 |

## 4. 白名单兼容与快速回滚

- **死亡态白名单透传**：`L008P12ReportGuard` 对 `OP_LOCAL_DEAD (3165)`、`OP_STAGE_FAIL (60248)`、`OP_DETACH_ALL (1345)`、`OP_DETACH_BY_ID (5544)`、`OP_DETACH (30711)`、`OP_DETACH_BY_CAT (61218)`、`OP_REMOVE_FLOOR (64824)` 保持原样透传，避免客户端死亡态 Buff/地板清理状态机卡死。
- **零副作用回滚**：如次日接线后发现特殊客户端场景误拦，仅需将第 1 节中的 2 行路由替换还原为直通 `P12CombatReports.handle` 与 `game.stageSettlement.claim`，无任何数据库迁移或持久化状态残留。

---

<!-- Merged from PR #978 -->

# L008 团本三维有效贡献、满包待领兜底仓与战力核验网关接线清单

本模块完全隔离在 `org.jfzr.expansion.l008` 与独立扩展表（`l008_raid_contrib`、`l008_raid_pending_loot`）中，不修改任何存量共享或 Astra 禁区文件。次日合流接线仅需以下最小改动。

## 1. 路由前置挂载（2 处核心注册）

### 1.1 `CombatActionRouter.java`（翻牌结算前置门禁）
- **文件**：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`
- **位置 1（开启翻牌 `settleOnOwner`, L521）**：将 `game.stageSettlement.open(clientSession);` 替换为：
  ```java
  new org.jfzr.expansion.l008.L008RaidSettlementCoordinator(game.p12WaveStateDao, game.ctx)
      .guardStageSettlementOpen(game.stageSettlement, clientSession, activeRaidSerial);
  ```
- **位置 2（翻牌领奖 `onStageReward`, L148）**：将 `game.stageSettlement.claim(clientSession, packet.body());` 替换为：
  ```java
  new org.jfzr.expansion.l008.L008RaidSettlementCoordinator(game.p12WaveStateDao, game.ctx)
      .guardStageSettlementClaim(game.stageSettlement, clientSession, packet.body(), activeRaidSerial);
  ```
- **非团本兼容**：当 `activeRaidSerial <= 0`（单人/普通副本）时，`guardStageSettlementOpen/Claim` 自动透传至原 `StageSettlementSync.open/claim`，零影响。

### 1.2 `PartyAndRankActivity.java`（`OP_UPDATE_MEMBER_INFO / 0x57F0` 战力核验前置网关）
- **文件**：`server-source/src/main/java/org/jfzr/feature/PartyAndRankActivity.java`
- **位置（`handlePartyAndRaid`, L224-L227）**：在委派 `RaidInstanceService.handlePacket` 处替换为：
  ```java
  org.jfzr.expansion.l008.L008MemberPowerSanitizer.sanitizeAndDispatch(
      stateDao, new org.jfzr.data.dao.CharacterDao(stateDao.database()),
      characterId, clientSession, packet, overrides);
  ```
- **行为**：非 `0x57F0` 报文零开销透传；`0x57F0` 更新报文通过 `CharacterDao.findById` 与服务端权威战力快照覆写 `level`、`villageDps`、`overPower` 后再进入 `RaidInstanceService`，完整保留 `isReady` / `inWaiting` 标志位。

## 2. 战斗三维贡献回调挂接点

在战斗结算/伤害/治疗/机制事件管线中（当玩家处于团本 `raidSerial > 0` 时）挂接：

- **有效伤害**：
  ```java
  L008RaidContributionLedger.recordDamage(stateDao, raidSerial, characterId, actualDamage);
  ```
- **有效治疗（扣除溢出治疗后的真实恢复量）**：
  ```java
  L008RaidContributionLedger.recordEffectiveHeal(stateDao, raidSerial, characterId, effectiveHeal);
  ```
- **权威机制交互（破防、踩板、打断、传能等）**：
  ```java
  L008RaidContributionLedger.recordMechanicAction(stateDao, raidSerial, characterId, 1L);
  ```
- **默认有效贡献策略 (`L008ContributionPolicy.DEFAULT`)**：
  - `damageShare >= 0.03 && damageDealt >= 100`
  - OR `healShare >= 0.05 && effectiveHeal >= 100`
  - OR `mechanicScore >= 1`

## 3. 团本通关结算与满包待领仓提取入口

- **团本通关结算（含满包自动兜底落盘）**：
  ```java
  L008RaidSettlementCoordinator.SettlementOutcome outcome =
      L008RaidSettlementCoordinator.settleRaidClearWithFallback(
          stateDao, raidSerial, weekKey, goldPool, diaPool, bossItemId, bossItemQty);
  ```
  - 正常成员直接发奖并写入 `raid_weekly_lockout` / `raid_loot_log`；
  - 触发 `RewardInventory.Full` 的达标成员在同一 `BEGIN IMMEDIATE` 事务内回滚单人 savepoint，记录周锁定并 `INSERT OR IGNORE` 落盘至 `l008_raid_pending_loot(status='PENDING')`，默认 14 天过期。
- **查询待领列表（只读，不建表）**：
  ```java
  List<L008PendingLootVault.PendingLootEntry> pending =
      L008PendingLootVault.listPending(stateDao, characterId);
  ```
- **玩家清理背包后幂等补领**：
  ```java
  L008PendingLootVault.ClaimOutcome claim =
      L008PendingLootVault.claimPendingLoot(stateDao, characterId, pendingId);
  ```
  - 事务内先条件更新 `status='CLAIMED'` 再发物与入账；若仍满包则整事务回滚保持 `PENDING`；重复/并发补领返回 `ALREADY_CLAIMED` 且零双发。
- **过期清理任务（定时调用）**：
  ```java
  int expiredCount = L008PendingLootVault.purgeExpired(stateDao, System.currentTimeMillis());
  ```

## 4. 回滚方案

如需回滚，仅需撤销第 1 节中的 2 处路由注册行即可 100% 恢复原基线逻辑；`l008_raid_contrib` 与 `l008_raid_pending_loot` 为独立扩展表，不修改任何存量表结构与读写契约。

---

<!-- Merged from PR #1006 -->

# L008 断线延迟保护、贡献快照恢复与 0xFA8B 全员同步次日接线清单

## 1. 模块位置与隔离边界

- 断线保护与 0x555D 重连闭环：`server-source/src/main/java/org/jfzr/expansion/l008/L008DisconnectDelayManager.java`
- 失败重开清零与超时单一口径对账器：`server-source/src/main/java/org/jfzr/expansion/l008/L008DelayReconciler.java`
- 独立旁路表：`l008_raid_delay_session`（不修改任何存量表结构，不改动存量共享 `.java` 文件）
- 与 `L008TimeoutAndVoteCoordinator` 共享统一宽限期 `DEFAULT_GRACE_MS = 180_000L` ms 与 `is_delayed = 1` 判定口径。

## 2. 次日 2 行核心接线

### 2.1 断线钩子替换（`GameHandler.cleanupOnlineModesOnDisconnect`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L715`：

```java
// 原实现：
// runDisconnectCleanup("raid", characterId, () -> RaidInstanceService.onDisconnect(dao, characterId));

// 次日接线：IN_PROGRESS 团本由 L008DisconnectDelayManager 接管并广播 0xFA8B，其余状态回退存量逻辑
runDisconnectCleanup("raid", characterId, () -> {
  if (!L008DisconnectDelayManager.onDisconnect(dao, characterId, "")) {
    RaidInstanceService.onDisconnect(dao, characterId);
  }
});
```

### 2.2 `OP_AUTO_JOIN_DELAY (0x555D)` 接管路由注册（`GameHandler.buildRoutes`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 中 `buildRoutes()` / `bindPhaseCEAndCombatRoutes(index)`：

```java
index.game(
    "raid.l008.autoJoinDelay",
    (h, s, p) -> {
      var lane = h.endgameLane != null
          ? h.endgameLane
          : P12WaveRouter.batchEngineFor(h.ctx.database());
      P12WaveStateDao dao = new P12WaveStateDao(h.ctx.database(), lane);
      Map<String, Object> overrides = new LinkedHashMap<>();
      L008DisconnectDelayManager.handleAutoJoinDelay(dao, s.characterId(), s, overrides);
      Packet reply = P12BinaryWireCodec.encodeReply(
          P12BinaryWireCodec.route(RaidInstanceService.OP_AUTO_JOIN_DELAY), overrides);
      h.ctx.sendPacket(s, reply);
    },
    RaidInstanceService.OP_AUTO_JOIN_DELAY);
```

### 2.3 启动期监听器与会话登记（推荐配套）

- 服务端启动初始化 `P12WaveStateDao` 后挂载失败/重开对账监听器：
  ```java
  L008DelayReconciler.installEventListener(dao);
  ```
- 玩家进入或操作团本会话时登记活跃连接（以便事务外异步广播 `0xFA8B` 与 `0x0432`）：
  ```java
  L008DisconnectDelayManager.registerSession(session.characterId(), session);
  ```
- 超时清理路由统一委托至 `L008DelayReconciler.evictExpiredDelayedMembers(dao, raidSerial, nowMs, L008DisconnectDelayManager.DEFAULT_GRACE_MS)`。

## 3. 瞬时回退开关（Zero-Migration Rollback）

- JVM 启动参数设置：
  ```text
  -Djfzr.l008.delay.enabled=false
  ```
- 行为说明：关闭开关后 `L008DisconnectDelayManager.onDisconnect` 直接返回 `false`，立即回退至存量 `RaidInstanceService.onDisconnect`；独立旁路表 `l008_raid_delay_session` 无外键侵入，无需数据迁移或表结构回滚。

## 4. 验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CLASSPATH="server-source/build/server.jar:$(ls app/lib/*.jar | tr '\n' ':')"
javac --release 21 -encoding UTF-8 -cp "$CLASSPATH" -d server-source/build/l008-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L008DisconnectDelayRejoinTest.java
java -cp "server-source/build/l008-test-classes:$CLASSPATH" \
  org.jfzr.expansion.L008DisconnectDelayRejoinTest
```

---

<!-- Merged from PR #1012 -->

# L008 团本复活配额账本与冷却拦截器接线清单

## 1. 模块边界与零冲突声明

- 本扩展包独占路径：`server-source/src/main/java/org/jfzr/expansion/l008/`
  - `L008RaidRevivePolicy.java`：全团/分阶段复活配额与冷却策略。
  - `L008ReviveCodecExt.java`：`0x4B14` 真实 `BlockExpiration` 回包编码与 `S2C_RAID_FAIL` 团灭帧编码。
  - `L008RaidReviveStore.java`：基于 `P12WaveStateDao.runAtomic(true, ...)`（SQLite `BEGIN IMMEDIATE`）的 `l008_raid_revive_quota` 与 `l008_raid_revive_claim` 原子账本。
  - `L008RaidReviveCoordinator.java`：两阶段原子协调器（冷却校验 -> 团本配额预占 -> `ReviveDao.claim` -> 提交/补偿回滚 -> `0x4B14` / `ConsumableResourceSync` / `GoldSender` / `P12CombatReports.authorizeRebirth` / `PartyDungeonSync.syncMemberVitals` -> 自动团灭联动）。
- **严禁直接调用 `DailyReviveStore.consumeRevive`**：该类无条件更新与幂等键，且不属于实时复活主链；所有实时复活请求（团本、组队与单人）必须统一经由 `L008RaidReviveCoordinator -> ReviveDao.claim`。

## 2. 次日挂载接线（2 行核心路由替换）

### 2.1 `OP_COMBAT_REVIVE (0xBF61)` 路由委派

位置：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`（约第 54 行 `register` 方法）：

```java
// 替换前：
// index.game("combat.revive", (h, s, p) -> ReviveSync.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);

// 替换后（2 行）：
import org.jfzr.expansion.l008.L008RaidReviveCoordinator;
index.game("combat.revive", (h, s, p) -> L008RaidReviveCoordinator.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);
```

若需要将组队生命快照与 `PartyDungeonSync` 联动，可在 `GameHandler` 初始化完成后绑定一次：

```java
L008RaidReviveCoordinator.forDatabase(ctx.database()).bindPartyDungeonSync(partyService.dungeonSync());
```

### 2.2 角色死亡事件回调接线点

位置：`server-source/src/main/java/org/jfzr/feature/P12CombatReports.java`（`handleStageUplink` 中 `OP_LOCAL_DEAD` 分支，约第 386-401 行）或 `StageCombatState` 权威 HP 归零回调处：

```java
// 在确认 session.combatPlayerHp() <= 0.0 后追加：
if (db != null && session != null && session.characterId() > 0) {
  L008RaidReviveCoordinator coord = L008RaidReviveCoordinator.forDatabase(db);
  var activeRaid = coord.store().findActiveRaidReadOnly(session.characterId());
  if (activeRaid != null) {
    coord.onPlayerDeath(
        activeRaid.raidSerial(),
        activeRaid.currentPhase(),
        session.characterId(),
        aliveRaidMembers,
        session.stageRoom().metrics().deathCount(),
        fatalPlayerDeaths);
  } else {
    coord.recordPlayerDeath(session.characterId());
  }
}
```

### 2.3 团本开本与阶段推进配额初始化（可选挂钩）

位置：`RaidInstanceService` `RaidEventListener` 监听 `STARTED` / `STAGE_ADVANCED` 事件（零侵入）：

```java
RaidInstanceService.setEventListener(event -> {
  if (event.type() == RaidInstanceService.RaidEventType.STARTED
      || event.type() == RaidInstanceService.RaidEventType.STAGE_ADVANCED) {
    L008RaidReviveCoordinator coord = L008RaidReviveCoordinator.forDatabase(db);
    var p = coord.policy();
    coord.initializeRaidPhase(event.raidSerial(), phaseNumber, p.defaultRaidLimit(), p.defaultPhaseLimit());
  }
});
```

## 3. 回滚与摘除步骤

1. 在 `CombatActionRouter.java` 中还原第 54 行，重新指向 `ReviveSync.handle(h.ctx, s, p.body())`，并移除 `L008RaidReviveCoordinator` 导入。
2. 如已挂载 `OP_LOCAL_DEAD` 死亡回调与 `RaidEventListener`，删除对应回调代码块。
3. 独立扩展表 `l008_raid_revive_quota` 与 `l008_raid_revive_claim` 不影响存量任何表结构与读取逻辑，无需执行数据库迁移回滚（如需清理历史数据，可在停服后手工 `DROP TABLE IF EXISTS l008_raid_revive_claim; DROP TABLE IF EXISTS l008_raid_revive_quota;`）。
4. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 发布即可瞬时恢复原 `ReviveSync.handle` 行为。

---

<!-- Merged from PR #1013 -->

# L008 次日 2 行接线清单（双轨团本踢人适配器、全员 S2C 广播器与 0xF20B 鉴权守卫）

## 1. 概述与零冲突写锁说明

L008 模块全部业务代码位于独占包 `server-source/src/main/java/org/jfzr/expansion/l008/`，本批次未修改任何存量共享 `.java` 文件、`opcodes.csv` 或 `p12_wire_schemas.tsv`。在执行下方 2 行接线前，L008 处于编译就绪但未激活状态，对基线 `PhaseEPvpRaidRegression` 零影响。

## 2. 次日精确 2 行接线代码

### 第 1 行：在 `GameHandler.buildRoutes` 注册 L008 双轨路由与 0xF20B 守卫

文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`buildRoutes()` 内、`return index.freeze(...)` 之前）

```java
org.jfzr.expansion.l008.L008RaidExpansionModule.registerRoutes(index);
```

该调用向 `UnifiedOpcodeDispatcher.Builder<GameHandler>` 注册以下 6 个 C2S Opcode（与存量显式路由零冲突）：
- 标准轨：`0x7227`（`KickMemberFromRaid` -> `0x609B`）、`0x7CF9`（`AnswerKickMemberFromRaid` -> `0x93A4`）
- 存量轨：`0x4701`（`OP_KICK_MEMBER` -> `0x322B`）、`0x97F0`（`OP_ANSWER_KICK` -> `0x16CA`）、`0x723E`（`OP_CANCEL_KICK` -> `0x538C`）
- 成员鉴权守卫：`0xF20B`（`OP_REQ_SIMPLE_INFO` -> `0xE2D9` / 58073）

### 第 2 行：在服务端启动阶段挂接团本阶段/通关 S2C 广播监听器

文件：服务端启动入口（如 `ServerEntry` 或 `GameHandler` 构造初始化后）

```java
org.jfzr.expansion.l008.L008RaidS2cBroadcaster.attachListener();
```

该调用通过 `RaidInstanceService.setEventListener(...)` 链式挂接监听器（保留既有监听器），在 `STAGE_ADVANCED` 与 `CLEARED` 事件触发时自动通过只读查询读取团本全量快照，并向全部在线成员异步推送 `UpdateRaidStageState (0x3105)`、`RaidStageClear (0x0474)` 与完整 `SetRaidInfo (0x0432)`（含 `Members` 与 `StageInfos`）。

## 3. 运行时开关与 0 代码瞬时回退

| JVM 启动参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.kick.enabled=false` | `true` | **瞬时回退开关**：设为 `false` 后，L008 路由自动回退至 `P12WaveRouter.tryHandle`，0 代码恢复存量路由行为，无数据库结构回滚成本。 |
| `-Djfzr.l008.kick.allowLegacy1Byte=true` | `false` | **显式 1 字节旧载荷兼容开关**：默认关闭（严格要求 12 字节 `u64 oidPlayer + u32 voteResult`）；仅在确需兼容 1 字节旧回归脚本时显式开启。 |

## 4. 后续清理与真机联调备忘

- **存量死代码隔离**：受零冲突写锁约束，本次未删除 `RaidInstanceService.java` 内 12 个未接线历史死代码处理器（含 `handleKickOpcode` / `handleAnswerKickOpcode` 等），L008 路由已完全绕开并走 `P12WaveStateDao.runAtomic` 独立事务路径；建议在后续统一清理窗口中移除这些死代码方法。
- **真机客户端复核项**：标准轨 S2C 回包 `0x609B` 与 `0x93A4` 当前按小端序 `u32 Result (+ u32 VoteResult) + u64 OidPlayer` 编码，真机客户端联调时需复核实际反序列化字节序与字段对齐。

---

# L008 旁路反黑装备状态机与投票活性协调器次日接线清单

## 1. 路由拦截与事件监听（2 行接线）

1. 在 `PartyAndRankActivity.handlePartyAndRaid(...)` 委派 `RaidInstanceService.handlePacket(...)` 之前插入 1 行前置拦截（覆盖 `0x4701`/`0x7227`/`0x97F0`/`0x7CF9`/`0xD9CF`）：

```java
if (org.jfzr.expansion.l008.L008AntiKickPolicyEngine.tryIntercept(stateDao, characterId, clientSession, packet, overrides)) return;
```

2. 在服务端启动初始化（已持有共享 `P12WaveStateDao` 实例处）注册 1 行事件监听器，链式订阅 `LEFT`/`KICKED`/`DISBANDED`/`FAILED`：

```java
org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator.installEventListener(stateDao);
```

## 2. 上游战斗模块 Boss HP 与结算锁上报（可选 1 行回调）

- Boss 掉血回调（`hpRatioBps` 范围 `0..10000`，默认 `<= 3000` 即 30% 自动单向锁死反黑装备锁）：

```java
org.jfzr.expansion.l008.L008RaidGuardStore.updateBossHpRatio(stateDao, raidSerial, hpRatioBps, System.currentTimeMillis());
```

- 通关结算倒计时防飞人锁（可选）：

```java
org.jfzr.expansion.l008.L008RaidGuardStore.engageSettlementLock(stateDao, raidSerial, durationMs, System.currentTimeMillis());
```

- **降级兜底**：若上游战斗房间暂未接入 `updateBossHpRatio`，引擎会在 `l008_raid_guard_state` 无上报记录时自动按 `current_phase >= max_phases - 1` 触发最终阶段硬锁（`FINAL_PHASE`），确保残血/结算防飞人仍生效。

## 3. 回退与运行时调参

- **一键回退开关**（立即关闭 L008 拦截并回退至既有路径，不影响存量表可读性）：
  `-Djfzr.l008.antikick.enabled=false`
- **可选调参**：
  - `-Djfzr.l008.disconnectGraceMs=180000`（服务端强制下限 `>= 180_000L` ms，彻底忽略客户端 `thresholdMs`）
  - `-Djfzr.l008.minContribDamage=1000`（托管分账最低有效伤害阈值，过滤 1 伤害挂机号）

---

<!-- Merged from r4-wt-4 -->

# L008 旁路反黑装备与投票活性协调器 — 次日 2 行接线清单

## 1. 概述
L008 模块完全位于独占包 `org.jfzr.expansion.l008`，不改动任何存量共享表结构。
上线接线仅需 **2 行核心注册**（外加 1 行可选 Boss 血量实时上报回调）。

## 2. 次日 2 行核心接线

### 接线 1：路由拦截（`PartyAndRankActivity.handlePartyAndRaid` / `P12WaveRouter` 调用 `RaidInstanceService.handlePacket` 之前）
```java
if (org.jfzr.expansion.l008.L008AntiKickPolicyEngine.tryIntercept(
    stateDao, characterId, clientSession, packet, overrides,
    notice -> context.sendPacket(clientSession, notice))) {
  return;
}
```
> 说明：当 `-Djfzr.l008.antikick.enabled=false` 时，`tryIntercept` 立即返回 `false` 并 100% 透传至存量 `RaidInstanceService.handlePacket`。
> 拦截覆盖 `0x4701`/`0x7227`（发起踢人）、`0x97F0`/`0x7CF9`（投票响应）与 `0xD9CF`（移除超时成员）。

### 接线 2：事件监听器挂载（服务启动阶段注册 `RaidInstanceService.setEventListener`）
```java
org.jfzr.pvp.RaidInstanceService.setEventListener(
    org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator.createEventListener(
        stateDao, org.jfzr.pvp.RaidInstanceService.eventListener()));
```
> 说明：订阅 `LEFT` / `KICKED` / `DISBANDED` / `FAILED` / `CLEARED` 事件，在目标离队或团本结束时原子清理 `raid_kick_vote`，在已投票成员离队时剔除幽灵票。

## 3. 上游战斗模块 Boss HP 上报（可选 1 行回调）

### 3.1 Boss 血量实时上报
在 Boss 掉血回调处插入：
```java
org.jfzr.expansion.l008.L008RaidGuardStore.updateBossHpRatio(
    stateDao, raidSerial, bossHpRatioBps, System.currentTimeMillis());
```
- `bossHpRatioBps`：万分比整数（`0..10000`，`3000` 表示 30% 血量）。
- 一旦降至 `<= 3000` bps，自动置位 `antikick_locked = 1` 且同场战斗不可逆解锁（仅在失败重开时由 `resetOnRaidRetry` 重置）。
- **降级兜底**：若战斗房间尚未接入上述上报，引擎自动按 `current_phase >= max_phases - 1` 触发最终阶段防踢硬锁。

### 3.2 通关结算窗口锁（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.engageSettlementLock(
    stateDao, raidSerial, 30_000L, System.currentTimeMillis());
```

### 3.3 贡献托管与反套利分账上限查询（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.LootCapQuote cap =
    org.jfzr.expansion.l008.L008RaidGuardStore.computeAntiArbitrageLootCap(
        stateDao, raidSerial, goldPool, diaPool,
        org.jfzr.expansion.l008.L008RaidGuardStore.configuredMinContribDamage());
```

## 4. 开关与紧急回退参数

| JVM 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.antikick.enabled` | `true` | 设为 `false` 立即关闭 L008 路由拦截，100% 回退至基线逻辑，且不影响存量表可读性。 |
| `-Djfzr.l008.disconnectGraceMs` | `180000` | `0xD9CF` 服务端强制断线宽限期（毫秒），下限硬钳制为 `>= 180_000L` ms，客户端传入值一律忽略。 |
| `-Djfzr.l008.minContribDamage` | `1000` | 托管分账有效贡献最低伤害阈值（过滤 1 伤害挂机号，呼应 `PROBE8`）。 |

---

<!-- Merged from PR #953 -->

# L008 统一存活态断言门禁与 P12 重生令牌强校验代理 — 接线清单

本文档记录 `org.jfzr.expansion.l008` 模块在次日集成窗口内的最小接线点与回滚方案。本批次交付严格遵守零存量文件冲突红线，未修改任何存量 `.java` 文件。

## 1. 核心 2 行路由替换

### 1.1 `GameHandler.bindPhaseCEAndCombatRoutes`（P12 24 个战斗上报 Opcode）
- 文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（约第 308–314 行）
- 替换前：
```java
    index.game(
        "combat.statusBuffAction",
        (h, s, p) -> org.jfzr.feature.P12CombatReports.handle(h.ctx, s, p),
        2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
        3165, 27871, 60248, 42293, 27432, 59922,
        1345, 5544, 30711, 61218, 64824, 48911, 4372,
        32596);
```
- 替换后：
```java
    index.game(
        "combat.statusBuffAction",
        (h, s, p) -> org.jfzr.expansion.l008.L008P12ReportGuard.handle(h.ctx, s, p),
        2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
        3165, 27871, 60248, 42293, 27432, 59922,
        1345, 5544, 30711, 61218, 64824, 48911, 4372,
        32596);
```

### 1.2 `CombatActionRouter.onStageReward`（通关翻牌领取路由）
- 文件：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`（约第 148 行）
- 替换前：
```java
    game.stageSettlement.claim(clientSession, packet.body());
```
- 替换后：
```java
    org.jfzr.expansion.l008.L008SettlementClaimGuard.claim(
        game.ctx, game.stageSettlement, clientSession, packet.body());
```

## 2. 权威复活令牌颁发点
在服务端权威复活（消耗复活币/复活石/每日免费复活后恢复血量并允许客户端上报 `OP_REBIRTH_POS (2408)` 的协调器）成功分支中，追加一次性令牌颁发调用：
```java
org.jfzr.expansion.l008.L008RebirthTokenRegistry.issueToken(session);
```
- 默认 TTL 为 `10_000ms`（可通过 `issueToken(session, ttlMs)` 定制）。
- 令牌绑定 `(characterId, dungeonRunId, deathOrdinal)`，且在 `L008P12ReportGuard` 收到 `OP_REBIRTH_POS` 时原子单次消费；当 `OP_LOCAL_DEAD` 到达时自动递增 `deathOrdinal` 并作废旧死亡周期的残留令牌。
- 会话下线或切图清理时，可同步调用 `L008RebirthTokenRegistry.clear(session)`。

## 3. 团本记伤与组队战斗/分装调用方切入清单

| 场景 | 原直接调用 | 替换为 L008 代理调用 | 门禁效果 |
| --- | --- | --- | --- |
| 团本战斗记伤 | `RaidInstanceService.recordCombatDamage(dao, raidSerial, characterId, damage)` | `L008RaidCombatLootProxy.recordAliveRaidDamage(dao, raidSerial, attackerSession, damage)` | 校验 `isSessionAlive(attackerSession)` 且在 `dao.runAtomic(false, ...)` 中核验 `raid_member.member_state == 1` |
| 组队怪物扣血 | `partySync.applyMonsterDamage(partySerial, monsterSerial, rawDamage, attackerCharId)` | `L008RaidCombatLootProxy.applyAlivePartyMonsterDamage(partySync, partySerial, monsterSerial, rawDamage, attackerSession)` | 联合校验 `Session` 存活态与 `PartyDungeonSync.MemberVitals.hp() > 0` |
| 组队掉落分配 | `partySync.assignDrop(partySerial, dropId, itemId, quantity, killerCharId)` | `L008RaidCombatLootProxy.assignAlivePartyDrop(partySync, partySerial, dropId, itemId, quantity, killerSession, memberSessions)` | 校验击杀者存活；若底层轮询/随机/队长分配命中死亡队员，代理层改派至存活候选成员 |

## 4. 白名单兼容与快速回滚

- **死亡态白名单透传**：`L008P12ReportGuard` 对 `OP_LOCAL_DEAD (3165)`、`OP_STAGE_FAIL (60248)`、`OP_DETACH_ALL (1345)`、`OP_DETACH_BY_ID (5544)`、`OP_DETACH (30711)`、`OP_DETACH_BY_CAT (61218)`、`OP_REMOVE_FLOOR (64824)` 保持原样透传，避免客户端死亡态 Buff/地板清理状态机卡死。
- **零副作用回滚**：如次日接线后发现特殊客户端场景误拦，仅需将第 1 节中的 2 行路由替换还原为直通 `P12CombatReports.handle` 与 `game.stageSettlement.claim`，无任何数据库迁移或持久化状态残留。

---

<!-- Merged from PR #978 -->

# L008 团本三维有效贡献、满包待领兜底仓与战力核验网关接线清单

本模块完全隔离在 `org.jfzr.expansion.l008` 与独立扩展表（`l008_raid_contrib`、`l008_raid_pending_loot`）中，不修改任何存量共享或 Astra 禁区文件。次日合流接线仅需以下最小改动。

## 1. 路由前置挂载（2 处核心注册）

### 1.1 `CombatActionRouter.java`（翻牌结算前置门禁）
- **文件**：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`
- **位置 1（开启翻牌 `settleOnOwner`, L521）**：将 `game.stageSettlement.open(clientSession);` 替换为：
  ```java
  new org.jfzr.expansion.l008.L008RaidSettlementCoordinator(game.p12WaveStateDao, game.ctx)
      .guardStageSettlementOpen(game.stageSettlement, clientSession, activeRaidSerial);
  ```
- **位置 2（翻牌领奖 `onStageReward`, L148）**：将 `game.stageSettlement.claim(clientSession, packet.body());` 替换为：
  ```java
  new org.jfzr.expansion.l008.L008RaidSettlementCoordinator(game.p12WaveStateDao, game.ctx)
      .guardStageSettlementClaim(game.stageSettlement, clientSession, packet.body(), activeRaidSerial);
  ```
- **非团本兼容**：当 `activeRaidSerial <= 0`（单人/普通副本）时，`guardStageSettlementOpen/Claim` 自动透传至原 `StageSettlementSync.open/claim`，零影响。

### 1.2 `PartyAndRankActivity.java`（`OP_UPDATE_MEMBER_INFO / 0x57F0` 战力核验前置网关）
- **文件**：`server-source/src/main/java/org/jfzr/feature/PartyAndRankActivity.java`
- **位置（`handlePartyAndRaid`, L224-L227）**：在委派 `RaidInstanceService.handlePacket` 处替换为：
  ```java
  org.jfzr.expansion.l008.L008MemberPowerSanitizer.sanitizeAndDispatch(
      stateDao, new org.jfzr.data.dao.CharacterDao(stateDao.database()),
      characterId, clientSession, packet, overrides);
  ```
- **行为**：非 `0x57F0` 报文零开销透传；`0x57F0` 更新报文通过 `CharacterDao.findById` 与服务端权威战力快照覆写 `level`、`villageDps`、`overPower` 后再进入 `RaidInstanceService`，完整保留 `isReady` / `inWaiting` 标志位。

## 2. 战斗三维贡献回调挂接点

在战斗结算/伤害/治疗/机制事件管线中（当玩家处于团本 `raidSerial > 0` 时）挂接：

- **有效伤害**：
  ```java
  L008RaidContributionLedger.recordDamage(stateDao, raidSerial, characterId, actualDamage);
  ```
- **有效治疗（扣除溢出治疗后的真实恢复量）**：
  ```java
  L008RaidContributionLedger.recordEffectiveHeal(stateDao, raidSerial, characterId, effectiveHeal);
  ```
- **权威机制交互（破防、踩板、打断、传能等）**：
  ```java
  L008RaidContributionLedger.recordMechanicAction(stateDao, raidSerial, characterId, 1L);
  ```
- **默认有效贡献策略 (`L008ContributionPolicy.DEFAULT`)**：
  - `damageShare >= 0.03 && damageDealt >= 100`
  - OR `healShare >= 0.05 && effectiveHeal >= 100`
  - OR `mechanicScore >= 1`

## 3. 团本通关结算与满包待领仓提取入口

- **团本通关结算（含满包自动兜底落盘）**：
  ```java
  L008RaidSettlementCoordinator.SettlementOutcome outcome =
      L008RaidSettlementCoordinator.settleRaidClearWithFallback(
          stateDao, raidSerial, weekKey, goldPool, diaPool, bossItemId, bossItemQty);
  ```
  - 正常成员直接发奖并写入 `raid_weekly_lockout` / `raid_loot_log`；
  - 触发 `RewardInventory.Full` 的达标成员在同一 `BEGIN IMMEDIATE` 事务内回滚单人 savepoint，记录周锁定并 `INSERT OR IGNORE` 落盘至 `l008_raid_pending_loot(status='PENDING')`，默认 14 天过期。
- **查询待领列表（只读，不建表）**：
  ```java
  List<L008PendingLootVault.PendingLootEntry> pending =
      L008PendingLootVault.listPending(stateDao, characterId);
  ```
- **玩家清理背包后幂等补领**：
  ```java
  L008PendingLootVault.ClaimOutcome claim =
      L008PendingLootVault.claimPendingLoot(stateDao, characterId, pendingId);
  ```
  - 事务内先条件更新 `status='CLAIMED'` 再发物与入账；若仍满包则整事务回滚保持 `PENDING`；重复/并发补领返回 `ALREADY_CLAIMED` 且零双发。
- **过期清理任务（定时调用）**：
  ```java
  int expiredCount = L008PendingLootVault.purgeExpired(stateDao, System.currentTimeMillis());
  ```

## 4. 回滚方案

如需回滚，仅需撤销第 1 节中的 2 处路由注册行即可 100% 恢复原基线逻辑；`l008_raid_contrib` 与 `l008_raid_pending_loot` 为独立扩展表，不修改任何存量表结构与读写契约。

---

<!-- Merged from PR #1006 -->

# L008 断线延迟保护、贡献快照恢复与 0xFA8B 全员同步次日接线清单

## 1. 模块位置与隔离边界

- 断线保护与 0x555D 重连闭环：`server-source/src/main/java/org/jfzr/expansion/l008/L008DisconnectDelayManager.java`
- 失败重开清零与超时单一口径对账器：`server-source/src/main/java/org/jfzr/expansion/l008/L008DelayReconciler.java`
- 独立旁路表：`l008_raid_delay_session`（不修改任何存量表结构，不改动存量共享 `.java` 文件）
- 与 `L008TimeoutAndVoteCoordinator` 共享统一宽限期 `DEFAULT_GRACE_MS = 180_000L` ms 与 `is_delayed = 1` 判定口径。

## 2. 次日 2 行核心接线

### 2.1 断线钩子替换（`GameHandler.cleanupOnlineModesOnDisconnect`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L715`：

```java
// 原实现：
// runDisconnectCleanup("raid", characterId, () -> RaidInstanceService.onDisconnect(dao, characterId));

// 次日接线：IN_PROGRESS 团本由 L008DisconnectDelayManager 接管并广播 0xFA8B，其余状态回退存量逻辑
runDisconnectCleanup("raid", characterId, () -> {
  if (!L008DisconnectDelayManager.onDisconnect(dao, characterId, "")) {
    RaidInstanceService.onDisconnect(dao, characterId);
  }
});
```

### 2.2 `OP_AUTO_JOIN_DELAY (0x555D)` 接管路由注册（`GameHandler.buildRoutes`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 中 `buildRoutes()` / `bindPhaseCEAndCombatRoutes(index)`：

```java
index.game(
    "raid.l008.autoJoinDelay",
    (h, s, p) -> {
      var lane = h.endgameLane != null
          ? h.endgameLane
          : P12WaveRouter.batchEngineFor(h.ctx.database());
      P12WaveStateDao dao = new P12WaveStateDao(h.ctx.database(), lane);
      Map<String, Object> overrides = new LinkedHashMap<>();
      L008DisconnectDelayManager.handleAutoJoinDelay(dao, s.characterId(), s, overrides);
      Packet reply = P12BinaryWireCodec.encodeReply(
          P12BinaryWireCodec.route(RaidInstanceService.OP_AUTO_JOIN_DELAY), overrides);
      h.ctx.sendPacket(s, reply);
    },
    RaidInstanceService.OP_AUTO_JOIN_DELAY);
```

### 2.3 启动期监听器与会话登记（推荐配套）

- 服务端启动初始化 `P12WaveStateDao` 后挂载失败/重开对账监听器：
  ```java
  L008DelayReconciler.installEventListener(dao);
  ```
- 玩家进入或操作团本会话时登记活跃连接（以便事务外异步广播 `0xFA8B` 与 `0x0432`）：
  ```java
  L008DisconnectDelayManager.registerSession(session.characterId(), session);
  ```
- 超时清理路由统一委托至 `L008DelayReconciler.evictExpiredDelayedMembers(dao, raidSerial, nowMs, L008DisconnectDelayManager.DEFAULT_GRACE_MS)`。

## 3. 瞬时回退开关（Zero-Migration Rollback）

- JVM 启动参数设置：
  ```text
  -Djfzr.l008.delay.enabled=false
  ```
- 行为说明：关闭开关后 `L008DisconnectDelayManager.onDisconnect` 直接返回 `false`，立即回退至存量 `RaidInstanceService.onDisconnect`；独立旁路表 `l008_raid_delay_session` 无外键侵入，无需数据迁移或表结构回滚。

## 4. 验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CLASSPATH="server-source/build/server.jar:$(ls app/lib/*.jar | tr '\n' ':')"
javac --release 21 -encoding UTF-8 -cp "$CLASSPATH" -d server-source/build/l008-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L008DisconnectDelayRejoinTest.java
java -cp "server-source/build/l008-test-classes:$CLASSPATH" \
  org.jfzr.expansion.L008DisconnectDelayRejoinTest
```

---

<!-- Merged from PR #1012 -->

# L008 团本复活配额账本与冷却拦截器接线清单

## 1. 模块边界与零冲突声明

- 本扩展包独占路径：`server-source/src/main/java/org/jfzr/expansion/l008/`
  - `L008RaidRevivePolicy.java`：全团/分阶段复活配额与冷却策略。
  - `L008ReviveCodecExt.java`：`0x4B14` 真实 `BlockExpiration` 回包编码与 `S2C_RAID_FAIL` 团灭帧编码。
  - `L008RaidReviveStore.java`：基于 `P12WaveStateDao.runAtomic(true, ...)`（SQLite `BEGIN IMMEDIATE`）的 `l008_raid_revive_quota` 与 `l008_raid_revive_claim` 原子账本。
  - `L008RaidReviveCoordinator.java`：两阶段原子协调器（冷却校验 -> 团本配额预占 -> `ReviveDao.claim` -> 提交/补偿回滚 -> `0x4B14` / `ConsumableResourceSync` / `GoldSender` / `P12CombatReports.authorizeRebirth` / `PartyDungeonSync.syncMemberVitals` -> 自动团灭联动）。
- **严禁直接调用 `DailyReviveStore.consumeRevive`**：该类无条件更新与幂等键，且不属于实时复活主链；所有实时复活请求（团本、组队与单人）必须统一经由 `L008RaidReviveCoordinator -> ReviveDao.claim`。

## 2. 次日挂载接线（2 行核心路由替换）

### 2.1 `OP_COMBAT_REVIVE (0xBF61)` 路由委派

位置：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`（约第 54 行 `register` 方法）：

```java
// 替换前：
// index.game("combat.revive", (h, s, p) -> ReviveSync.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);

// 替换后（2 行）：
import org.jfzr.expansion.l008.L008RaidReviveCoordinator;
index.game("combat.revive", (h, s, p) -> L008RaidReviveCoordinator.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);
```

若需要将组队生命快照与 `PartyDungeonSync` 联动，可在 `GameHandler` 初始化完成后绑定一次：

```java
L008RaidReviveCoordinator.forDatabase(ctx.database()).bindPartyDungeonSync(partyService.dungeonSync());
```

### 2.2 角色死亡事件回调接线点

位置：`server-source/src/main/java/org/jfzr/feature/P12CombatReports.java`（`handleStageUplink` 中 `OP_LOCAL_DEAD` 分支，约第 386-401 行）或 `StageCombatState` 权威 HP 归零回调处：

```java
// 在确认 session.combatPlayerHp() <= 0.0 后追加：
if (db != null && session != null && session.characterId() > 0) {
  L008RaidReviveCoordinator coord = L008RaidReviveCoordinator.forDatabase(db);
  var activeRaid = coord.store().findActiveRaidReadOnly(session.characterId());
  if (activeRaid != null) {
    coord.onPlayerDeath(
        activeRaid.raidSerial(),
        activeRaid.currentPhase(),
        session.characterId(),
        aliveRaidMembers,
        session.stageRoom().metrics().deathCount(),
        fatalPlayerDeaths);
  } else {
    coord.recordPlayerDeath(session.characterId());
  }
}
```

### 2.3 团本开本与阶段推进配额初始化（可选挂钩）

位置：`RaidInstanceService` `RaidEventListener` 监听 `STARTED` / `STAGE_ADVANCED` 事件（零侵入）：

```java
RaidInstanceService.setEventListener(event -> {
  if (event.type() == RaidInstanceService.RaidEventType.STARTED
      || event.type() == RaidInstanceService.RaidEventType.STAGE_ADVANCED) {
    L008RaidReviveCoordinator coord = L008RaidReviveCoordinator.forDatabase(db);
    var p = coord.policy();
    coord.initializeRaidPhase(event.raidSerial(), phaseNumber, p.defaultRaidLimit(), p.defaultPhaseLimit());
  }
});
```

## 3. 回滚与摘除步骤

1. 在 `CombatActionRouter.java` 中还原第 54 行，重新指向 `ReviveSync.handle(h.ctx, s, p.body())`，并移除 `L008RaidReviveCoordinator` 导入。
2. 如已挂载 `OP_LOCAL_DEAD` 死亡回调与 `RaidEventListener`，删除对应回调代码块。
3. 独立扩展表 `l008_raid_revive_quota` 与 `l008_raid_revive_claim` 不影响存量任何表结构与读取逻辑，无需执行数据库迁移回滚（如需清理历史数据，可在停服后手工 `DROP TABLE IF EXISTS l008_raid_revive_claim; DROP TABLE IF EXISTS l008_raid_revive_quota;`）。
4. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 发布即可瞬时恢复原 `ReviveSync.handle` 行为。

---

<!-- Merged from PR #1013 -->

# L008 次日 2 行接线清单（双轨团本踢人适配器、全员 S2C 广播器与 0xF20B 鉴权守卫）

## 1. 概述与零冲突写锁说明

L008 模块全部业务代码位于独占包 `server-source/src/main/java/org/jfzr/expansion/l008/`，本批次未修改任何存量共享 `.java` 文件、`opcodes.csv` 或 `p12_wire_schemas.tsv`。在执行下方 2 行接线前，L008 处于编译就绪但未激活状态，对基线 `PhaseEPvpRaidRegression` 零影响。

## 2. 次日精确 2 行接线代码

### 第 1 行：在 `GameHandler.buildRoutes` 注册 L008 双轨路由与 0xF20B 守卫

文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`buildRoutes()` 内、`return index.freeze(...)` 之前）

```java
org.jfzr.expansion.l008.L008RaidExpansionModule.registerRoutes(index);
```

该调用向 `UnifiedOpcodeDispatcher.Builder<GameHandler>` 注册以下 6 个 C2S Opcode（与存量显式路由零冲突）：
- 标准轨：`0x7227`（`KickMemberFromRaid` -> `0x609B`）、`0x7CF9`（`AnswerKickMemberFromRaid` -> `0x93A4`）
- 存量轨：`0x4701`（`OP_KICK_MEMBER` -> `0x322B`）、`0x97F0`（`OP_ANSWER_KICK` -> `0x16CA`）、`0x723E`（`OP_CANCEL_KICK` -> `0x538C`）
- 成员鉴权守卫：`0xF20B`（`OP_REQ_SIMPLE_INFO` -> `0xE2D9` / 58073）

### 第 2 行：在服务端启动阶段挂接团本阶段/通关 S2C 广播监听器

文件：服务端启动入口（如 `ServerEntry` 或 `GameHandler` 构造初始化后）

```java
org.jfzr.expansion.l008.L008RaidS2cBroadcaster.attachListener();
```

该调用通过 `RaidInstanceService.setEventListener(...)` 链式挂接监听器（保留既有监听器），在 `STAGE_ADVANCED` 与 `CLEARED` 事件触发时自动通过只读查询读取团本全量快照，并向全部在线成员异步推送 `UpdateRaidStageState (0x3105)`、`RaidStageClear (0x0474)` 与完整 `SetRaidInfo (0x0432)`（含 `Members` 与 `StageInfos`）。

## 3. 运行时开关与 0 代码瞬时回退

| JVM 启动参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.kick.enabled=false` | `true` | **瞬时回退开关**：设为 `false` 后，L008 路由自动回退至 `P12WaveRouter.tryHandle`，0 代码恢复存量路由行为，无数据库结构回滚成本。 |
| `-Djfzr.l008.kick.allowLegacy1Byte=true` | `false` | **显式 1 字节旧载荷兼容开关**：默认关闭（严格要求 12 字节 `u64 oidPlayer + u32 voteResult`）；仅在确需兼容 1 字节旧回归脚本时显式开启。 |

## 4. 后续清理与真机联调备忘

- **存量死代码隔离**：受零冲突写锁约束，本次未删除 `RaidInstanceService.java` 内 12 个未接线历史死代码处理器（含 `handleKickOpcode` / `handleAnswerKickOpcode` 等），L008 路由已完全绕开并走 `P12WaveStateDao.runAtomic` 独立事务路径；建议在后续统一清理窗口中移除这些死代码方法。
- **真机客户端复核项**：标准轨 S2C 回包 `0x609B` 与 `0x93A4` 当前按小端序 `u32 Result (+ u32 VoteResult) + u64 OidPlayer` 编码，真机客户端联调时需复核实际反序列化字节序与字段对齐。

---

<!-- PR #1007 -->

# L008 接线清单：团本三维有效贡献门禁、满包待领兜底仓与 0x57F0 战力核验网关

本文档用于指导次日将 `org.jfzr.expansion.l008` 扩展模块安全挂载到生产主链路，所有存量共享文件在本次交付中均保持零修改。

## 1. 路由前置挂载（2 行核心注册代码）

### 1.1 通用翻牌/结算前置委派（`CombatActionRouter.java`）

在 `CombatActionRouter.settleOnOwner(...)`（约 `L521`）将原 `game.stageSettlement.open(clientSession)` 替换为经 `L008RaidSettlementCoordinator` 门禁委派，非团本（`raidSerial <= 0`）自动无感透传原逻辑：

```java
// 接线行 1：团本翻牌开启前置三维贡献门禁（非团本 raidSerial <= 0 直接透传）
game.l008SettlementCoordinator.guardStageSettlementOpen(
    game.stageSettlement, clientSession, resolveActiveRaidSerial(game, clientSession));
```

同样在翻牌领奖处理入口（`StageSettlementSync.claim` 上游路由）替换对应调用：

```java
// 翻牌领取前置三维贡献门禁（非团本 raidSerial <= 0 直接透传）
game.l008SettlementCoordinator.guardStageSettlementClaim(
    game.stageSettlement, clientSession, payload, resolveActiveRaidSerial(game, clientSession));
```

其中协调器初始化示例：

```java
L008RaidSettlementCoordinator l008SettlementCoordinator =
    new L008RaidSettlementCoordinator(
        p12WaveStateDao,
        L008ContributionPolicy.DEFAULT,
        game.ctx::sendPacket);
```

### 1.2 `OP_UPDATE_MEMBER_INFO (0x57F0)` 战力核验入口（`RaidInstanceService` 上游分发处）

在 `0x57F0` 报文进入 `RaidInstanceService.handlePacket(...)` 之前插入 1 行战力清洗委派，服务端按 `CharacterDao`、`rank_dps_record` 与 `rank_combat_power` 权威覆写 `level`、`villageDps`、`overPower` 并保留 `isReady`/`inWaiting` 尾部标志：

```java
// 接线行 2：0x57F0 进入 RaidInstanceService 前权威清洗战力载荷
Packet safePacket = L008MemberPowerSanitizer.sanitizePacket(dao, characterDao, session, packet);
RaidInstanceService.handlePacket(dao, characterId, session, safePacket, overrides);
```

或直接使用一体化转发入口：

```java
L008MemberPowerSanitizer.handleSanitizedUpdateMemberInfo(
    dao, characterDao, characterId, session, packet, overrides);
```

## 2. 战斗伤害、有效治疗与机制交互回调挂接点

在团本战斗服务确认权威伤害、有效治疗与 Boss 机制交互（如破防、机关触发、团队护盾）时，仅对已核实的团本实例（`raidSerial > 0`）写入三维贡献账本 `l008_raid_contrib`：

1. **权威伤害回调**（单次命中伤害确认后）：
   ```java
   L008RaidContributionLedger.recordDamage(dao, raidSerial, characterId, verifiedDamage);
   ```
2. **权威有效治疗回调**（排除过量治疗后的实际回血量）：
   ```java
   L008RaidContributionLedger.recordEffectiveHeal(dao, raidSerial, characterId, effectiveHeal);
   ```
3. **权威机制交互回调**（成功完成破防/机制点位交互）：
   ```java
   L008RaidContributionLedger.recordMechanicAction(dao, raidSerial, characterId, 1);
   ```

默认准入策略 `L008ContributionPolicy.DEFAULT`：
- 伤害达标：`damageShare >= 0.03` 且 `damageDealt >= 100`
- 或有效治疗达标：`healShare >= 0.05` 且 `effectiveHeal >= 100`
- 或机制交互达标：`mechanicScore >= 1`

## 3. 团本结算与满包待领仓提取入口

### 3.1 团本通关结算（替代直接调用 `completeRaidClear`）

```java
L008RaidSettlementCoordinator.SettlementOutcome outcome =
    L008RaidSettlementCoordinator.settleRaidClearWithFallback(
        dao, raidSerial, weekKey, goldPool, diaPool, bossItemId, bossItemQty);
```

- 仅对 `L008RaidContributionLedger` 判定达标且未周锁定的成员平分赏金与 Boss 装备。
- 若个别成员触发 `RewardInventory.Full`，单人 `SAVEPOINT` 回滚并在同一 `BEGIN IMMEDIATE` 事务中 `INSERT OR IGNORE` 写入 `l008_raid_pending_loot(status='PENDING')`，团本正常置为 `CLEARED` 且零丢奖。
- 若暂需兼容原 `RaidInstanceService.completeRaidClear` 返回值，可随后调用 `L008RaidSettlementCoordinator.stashFromRaidClearOutcome(...)` 对 `inventoryFullMembers()` 做补偿落盘。

### 3.2 玩家清包后补领与定时清理

1. **查询待领列表（纯只读，无建表副作用）**：
   ```java
   List<L008PendingLootVault.PendingLootRecord> pending =
       L008PendingLootVault.listPendingLoot(dao, characterId);
   ```
2. **幂等补领（先条件更新 `status='CLAIMED'` 再入包入账，满包整事务回滚保 `PENDING`）**：
   ```java
   L008PendingLootVault.ClaimResult result =
       L008PendingLootVault.claimPendingLoot(dao, characterId, pendingId);
   ```
3. **14 天过期清理定时任务**：
   ```java
   int expiredCount = L008PendingLootVault.expireStalePendingLoot(dao, System.currentTimeMillis());
   ```

## 4. 回滚方案

- 仅需撤销第 1 节中的 2 处路由注册代码，即可 100% 恢复至存量原逻辑。
- 独立扩展表 `l008_raid_contrib` 与 `l008_raid_pending_loot` 不修改任何存量表结构，不依赖 `MailService.java`，卸载或回滚不影响存量数据读写。

---

<!-- Merged from r4-wt-5 -->

# L008 旁路反黑装备与投票活性协调器 — 次日 2 行接线清单

## 1. 概述
L008 模块完全位于独占包 `org.jfzr.expansion.l008`，不改动任何存量共享表结构。
上线接线仅需 **2 行核心注册**（外加 1 行可选 Boss 血量实时上报回调）。

## 2. 次日 2 行核心接线

### 接线 1：路由拦截（`PartyAndRankActivity.handlePartyAndRaid` / `P12WaveRouter` 调用 `RaidInstanceService.handlePacket` 之前）
```java
if (org.jfzr.expansion.l008.L008AntiKickPolicyEngine.tryIntercept(
    stateDao, characterId, clientSession, packet, overrides,
    notice -> context.sendPacket(clientSession, notice))) {
  return;
}
```
> 说明：当 `-Djfzr.l008.antikick.enabled=false` 时，`tryIntercept` 立即返回 `false` 并 100% 透传至存量 `RaidInstanceService.handlePacket`。
> 拦截覆盖 `0x4701`/`0x7227`（发起踢人）、`0x97F0`/`0x7CF9`（投票响应）与 `0xD9CF`（移除超时成员）。

### 接线 2：事件监听器挂载（服务启动阶段注册 `RaidInstanceService.setEventListener`）
```java
org.jfzr.pvp.RaidInstanceService.setEventListener(
    org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator.createEventListener(
        stateDao, org.jfzr.pvp.RaidInstanceService.eventListener()));
```
> 说明：订阅 `LEFT` / `KICKED` / `DISBANDED` / `FAILED` / `CLEARED` 事件，在目标离队或团本结束时原子清理 `raid_kick_vote`，在已投票成员离队时剔除幽灵票。

## 3. 上游战斗模块 Boss HP 上报（可选 1 行回调）

### 3.1 Boss 血量实时上报
在 Boss 掉血回调处插入：
```java
org.jfzr.expansion.l008.L008RaidGuardStore.updateBossHpRatio(
    stateDao, raidSerial, bossHpRatioBps, System.currentTimeMillis());
```
- `bossHpRatioBps`：万分比整数（`0..10000`，`3000` 表示 30% 血量）。
- 一旦降至 `<= 3000` bps，自动置位 `antikick_locked = 1` 且同场战斗不可逆解锁（仅在失败重开时由 `resetOnRaidRetry` 重置）。
- **降级兜底**：若战斗房间尚未接入上述上报，引擎自动按 `current_phase >= max_phases - 1` 触发最终阶段防踢硬锁。

### 3.2 通关结算窗口锁（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.engageSettlementLock(
    stateDao, raidSerial, 30_000L, System.currentTimeMillis());
```

### 3.3 贡献托管与反套利分账上限查询（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.LootCapQuote cap =
    org.jfzr.expansion.l008.L008RaidGuardStore.computeAntiArbitrageLootCap(
        stateDao, raidSerial, goldPool, diaPool,
        org.jfzr.expansion.l008.L008RaidGuardStore.configuredMinContribDamage());
```

## 4. 开关与紧急回退参数

| JVM 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.antikick.enabled` | `true` | 设为 `false` 立即关闭 L008 路由拦截，100% 回退至基线逻辑，且不影响存量表可读性。 |
| `-Djfzr.l008.disconnectGraceMs` | `180000` | `0xD9CF` 服务端强制断线宽限期（毫秒），下限硬钳制为 `>= 180_000L` ms，客户端传入值一律忽略。 |
| `-Djfzr.l008.minContribDamage` | `1000` | 托管分账有效贡献最低伤害阈值（过滤 1 伤害挂机号，呼应 `PROBE8`）。 |

---

<!-- Merged from PR #953 -->

# L008 统一存活态断言门禁与 P12 重生令牌强校验代理 — 接线清单

本文档记录 `org.jfzr.expansion.l008` 模块在次日集成窗口内的最小接线点与回滚方案。本批次交付严格遵守零存量文件冲突红线，未修改任何存量 `.java` 文件。

## 1. 核心 2 行路由替换

### 1.1 `GameHandler.bindPhaseCEAndCombatRoutes`（P12 24 个战斗上报 Opcode）
- 文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（约第 308–314 行）
- 替换前：
```java
    index.game(
        "combat.statusBuffAction",
        (h, s, p) -> org.jfzr.feature.P12CombatReports.handle(h.ctx, s, p),
        2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
        3165, 27871, 60248, 42293, 27432, 59922,
        1345, 5544, 30711, 61218, 64824, 48911, 4372,
        32596);
```
- 替换后：
```java
    index.game(
        "combat.statusBuffAction",
        (h, s, p) -> org.jfzr.expansion.l008.L008P12ReportGuard.handle(h.ctx, s, p),
        2408, 26505, 55910, 46357, 55286, 13521, 23207, 47072, 63800, 56416,
        3165, 27871, 60248, 42293, 27432, 59922,
        1345, 5544, 30711, 61218, 64824, 48911, 4372,
        32596);
```

### 1.2 `CombatActionRouter.onStageReward`（通关翻牌领取路由）
- 文件：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`（约第 148 行）
- 替换前：
```java
    game.stageSettlement.claim(clientSession, packet.body());
```
- 替换后：
```java
    org.jfzr.expansion.l008.L008SettlementClaimGuard.claim(
        game.ctx, game.stageSettlement, clientSession, packet.body());
```

## 2. 权威复活令牌颁发点
在服务端权威复活（消耗复活币/复活石/每日免费复活后恢复血量并允许客户端上报 `OP_REBIRTH_POS (2408)` 的协调器）成功分支中，追加一次性令牌颁发调用：
```java
org.jfzr.expansion.l008.L008RebirthTokenRegistry.issueToken(session);
```
- 默认 TTL 为 `10_000ms`（可通过 `issueToken(session, ttlMs)` 定制）。
- 令牌绑定 `(characterId, dungeonRunId, deathOrdinal)`，且在 `L008P12ReportGuard` 收到 `OP_REBIRTH_POS` 时原子单次消费；当 `OP_LOCAL_DEAD` 到达时自动递增 `deathOrdinal` 并作废旧死亡周期的残留令牌。
- 会话下线或切图清理时，可同步调用 `L008RebirthTokenRegistry.clear(session)`。

## 3. 团本记伤与组队战斗/分装调用方切入清单

| 场景 | 原直接调用 | 替换为 L008 代理调用 | 门禁效果 |
| --- | --- | --- | --- |
| 团本战斗记伤 | `RaidInstanceService.recordCombatDamage(dao, raidSerial, characterId, damage)` | `L008RaidCombatLootProxy.recordAliveRaidDamage(dao, raidSerial, attackerSession, damage)` | 校验 `isSessionAlive(attackerSession)` 且在 `dao.runAtomic(false, ...)` 中核验 `raid_member.member_state == 1` |
| 组队怪物扣血 | `partySync.applyMonsterDamage(partySerial, monsterSerial, rawDamage, attackerCharId)` | `L008RaidCombatLootProxy.applyAlivePartyMonsterDamage(partySync, partySerial, monsterSerial, rawDamage, attackerSession)` | 联合校验 `Session` 存活态与 `PartyDungeonSync.MemberVitals.hp() > 0` |
| 组队掉落分配 | `partySync.assignDrop(partySerial, dropId, itemId, quantity, killerCharId)` | `L008RaidCombatLootProxy.assignAlivePartyDrop(partySync, partySerial, dropId, itemId, quantity, killerSession, memberSessions)` | 校验击杀者存活；若底层轮询/随机/队长分配命中死亡队员，代理层改派至存活候选成员 |

## 4. 白名单兼容与快速回滚

- **死亡态白名单透传**：`L008P12ReportGuard` 对 `OP_LOCAL_DEAD (3165)`、`OP_STAGE_FAIL (60248)`、`OP_DETACH_ALL (1345)`、`OP_DETACH_BY_ID (5544)`、`OP_DETACH (30711)`、`OP_DETACH_BY_CAT (61218)`、`OP_REMOVE_FLOOR (64824)` 保持原样透传，避免客户端死亡态 Buff/地板清理状态机卡死。
- **零副作用回滚**：如次日接线后发现特殊客户端场景误拦，仅需将第 1 节中的 2 行路由替换还原为直通 `P12CombatReports.handle` 与 `game.stageSettlement.claim`，无任何数据库迁移或持久化状态残留。

---

<!-- Merged from PR #978 -->

# L008 团本三维有效贡献、满包待领兜底仓与战力核验网关接线清单

本模块完全隔离在 `org.jfzr.expansion.l008` 与独立扩展表（`l008_raid_contrib`、`l008_raid_pending_loot`）中，不修改任何存量共享或 Astra 禁区文件。次日合流接线仅需以下最小改动。

## 1. 路由前置挂载（2 处核心注册）

### 1.1 `CombatActionRouter.java`（翻牌结算前置门禁）
- **文件**：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`
- **位置 1（开启翻牌 `settleOnOwner`, L521）**：将 `game.stageSettlement.open(clientSession);` 替换为：
  ```java
  new org.jfzr.expansion.l008.L008RaidSettlementCoordinator(game.p12WaveStateDao, game.ctx)
      .guardStageSettlementOpen(game.stageSettlement, clientSession, activeRaidSerial);
  ```
- **位置 2（翻牌领奖 `onStageReward`, L148）**：将 `game.stageSettlement.claim(clientSession, packet.body());` 替换为：
  ```java
  new org.jfzr.expansion.l008.L008RaidSettlementCoordinator(game.p12WaveStateDao, game.ctx)
      .guardStageSettlementClaim(game.stageSettlement, clientSession, packet.body(), activeRaidSerial);
  ```
- **非团本兼容**：当 `activeRaidSerial <= 0`（单人/普通副本）时，`guardStageSettlementOpen/Claim` 自动透传至原 `StageSettlementSync.open/claim`，零影响。

### 1.2 `PartyAndRankActivity.java`（`OP_UPDATE_MEMBER_INFO / 0x57F0` 战力核验前置网关）
- **文件**：`server-source/src/main/java/org/jfzr/feature/PartyAndRankActivity.java`
- **位置（`handlePartyAndRaid`, L224-L227）**：在委派 `RaidInstanceService.handlePacket` 处替换为：
  ```java
  org.jfzr.expansion.l008.L008MemberPowerSanitizer.sanitizeAndDispatch(
      stateDao, new org.jfzr.data.dao.CharacterDao(stateDao.database()),
      characterId, clientSession, packet, overrides);
  ```
- **行为**：非 `0x57F0` 报文零开销透传；`0x57F0` 更新报文通过 `CharacterDao.findById` 与服务端权威战力快照覆写 `level`、`villageDps`、`overPower` 后再进入 `RaidInstanceService`，完整保留 `isReady` / `inWaiting` 标志位。

## 2. 战斗三维贡献回调挂接点

在战斗结算/伤害/治疗/机制事件管线中（当玩家处于团本 `raidSerial > 0` 时）挂接：

- **有效伤害**：
  ```java
  L008RaidContributionLedger.recordDamage(stateDao, raidSerial, characterId, actualDamage);
  ```
- **有效治疗（扣除溢出治疗后的真实恢复量）**：
  ```java
  L008RaidContributionLedger.recordEffectiveHeal(stateDao, raidSerial, characterId, effectiveHeal);
  ```
- **权威机制交互（破防、踩板、打断、传能等）**：
  ```java
  L008RaidContributionLedger.recordMechanicAction(stateDao, raidSerial, characterId, 1L);
  ```
- **默认有效贡献策略 (`L008ContributionPolicy.DEFAULT`)**：
  - `damageShare >= 0.03 && damageDealt >= 100`
  - OR `healShare >= 0.05 && effectiveHeal >= 100`
  - OR `mechanicScore >= 1`

## 3. 团本通关结算与满包待领仓提取入口

- **团本通关结算（含满包自动兜底落盘）**：
  ```java
  L008RaidSettlementCoordinator.SettlementOutcome outcome =
      L008RaidSettlementCoordinator.settleRaidClearWithFallback(
          stateDao, raidSerial, weekKey, goldPool, diaPool, bossItemId, bossItemQty);
  ```
  - 正常成员直接发奖并写入 `raid_weekly_lockout` / `raid_loot_log`；
  - 触发 `RewardInventory.Full` 的达标成员在同一 `BEGIN IMMEDIATE` 事务内回滚单人 savepoint，记录周锁定并 `INSERT OR IGNORE` 落盘至 `l008_raid_pending_loot(status='PENDING')`，默认 14 天过期。
- **查询待领列表（只读，不建表）**：
  ```java
  List<L008PendingLootVault.PendingLootEntry> pending =
      L008PendingLootVault.listPending(stateDao, characterId);
  ```
- **玩家清理背包后幂等补领**：
  ```java
  L008PendingLootVault.ClaimOutcome claim =
      L008PendingLootVault.claimPendingLoot(stateDao, characterId, pendingId);
  ```
  - 事务内先条件更新 `status='CLAIMED'` 再发物与入账；若仍满包则整事务回滚保持 `PENDING`；重复/并发补领返回 `ALREADY_CLAIMED` 且零双发。
- **过期清理任务（定时调用）**：
  ```java
  int expiredCount = L008PendingLootVault.purgeExpired(stateDao, System.currentTimeMillis());
  ```

## 4. 回滚方案

如需回滚，仅需撤销第 1 节中的 2 处路由注册行即可 100% 恢复原基线逻辑；`l008_raid_contrib` 与 `l008_raid_pending_loot` 为独立扩展表，不修改任何存量表结构与读写契约。

---

<!-- Merged from PR #1006 -->

# L008 断线延迟保护、贡献快照恢复与 0xFA8B 全员同步次日接线清单

## 1. 模块位置与隔离边界

- 断线保护与 0x555D 重连闭环：`server-source/src/main/java/org/jfzr/expansion/l008/L008DisconnectDelayManager.java`
- 失败重开清零与超时单一口径对账器：`server-source/src/main/java/org/jfzr/expansion/l008/L008DelayReconciler.java`
- 独立旁路表：`l008_raid_delay_session`（不修改任何存量表结构，不改动存量共享 `.java` 文件）
- 与 `L008TimeoutAndVoteCoordinator` 共享统一宽限期 `DEFAULT_GRACE_MS = 180_000L` ms 与 `is_delayed = 1` 判定口径。

## 2. 次日 2 行核心接线

### 2.1 断线钩子替换（`GameHandler.cleanupOnlineModesOnDisconnect`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L715`：

```java
// 原实现：
// runDisconnectCleanup("raid", characterId, () -> RaidInstanceService.onDisconnect(dao, characterId));

// 次日接线：IN_PROGRESS 团本由 L008DisconnectDelayManager 接管并广播 0xFA8B，其余状态回退存量逻辑
runDisconnectCleanup("raid", characterId, () -> {
  if (!L008DisconnectDelayManager.onDisconnect(dao, characterId, "")) {
    RaidInstanceService.onDisconnect(dao, characterId);
  }
});
```

### 2.2 `OP_AUTO_JOIN_DELAY (0x555D)` 接管路由注册（`GameHandler.buildRoutes`）

定位 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 中 `buildRoutes()` / `bindPhaseCEAndCombatRoutes(index)`：

```java
index.game(
    "raid.l008.autoJoinDelay",
    (h, s, p) -> {
      var lane = h.endgameLane != null
          ? h.endgameLane
          : P12WaveRouter.batchEngineFor(h.ctx.database());
      P12WaveStateDao dao = new P12WaveStateDao(h.ctx.database(), lane);
      Map<String, Object> overrides = new LinkedHashMap<>();
      L008DisconnectDelayManager.handleAutoJoinDelay(dao, s.characterId(), s, overrides);
      Packet reply = P12BinaryWireCodec.encodeReply(
          P12BinaryWireCodec.route(RaidInstanceService.OP_AUTO_JOIN_DELAY), overrides);
      h.ctx.sendPacket(s, reply);
    },
    RaidInstanceService.OP_AUTO_JOIN_DELAY);
```

### 2.3 启动期监听器与会话登记（推荐配套）

- 服务端启动初始化 `P12WaveStateDao` 后挂载失败/重开对账监听器：
  ```java
  L008DelayReconciler.installEventListener(dao);
  ```
- 玩家进入或操作团本会话时登记活跃连接（以便事务外异步广播 `0xFA8B` 与 `0x0432`）：
  ```java
  L008DisconnectDelayManager.registerSession(session.characterId(), session);
  ```
- 超时清理路由统一委托至 `L008DelayReconciler.evictExpiredDelayedMembers(dao, raidSerial, nowMs, L008DisconnectDelayManager.DEFAULT_GRACE_MS)`。

## 3. 瞬时回退开关（Zero-Migration Rollback）

- JVM 启动参数设置：
  ```text
  -Djfzr.l008.delay.enabled=false
  ```
- 行为说明：关闭开关后 `L008DisconnectDelayManager.onDisconnect` 直接返回 `false`，立即回退至存量 `RaidInstanceService.onDisconnect`；独立旁路表 `l008_raid_delay_session` 无外键侵入，无需数据迁移或表结构回滚。

## 4. 验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
CLASSPATH="server-source/build/server.jar:$(ls app/lib/*.jar | tr '\n' ':')"
javac --release 21 -encoding UTF-8 -cp "$CLASSPATH" -d server-source/build/l008-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L008DisconnectDelayRejoinTest.java
java -cp "server-source/build/l008-test-classes:$CLASSPATH" \
  org.jfzr.expansion.L008DisconnectDelayRejoinTest
```

---

<!-- Merged from PR #1012 -->

# L008 团本复活配额账本与冷却拦截器接线清单

## 1. 模块边界与零冲突声明

- 本扩展包独占路径：`server-source/src/main/java/org/jfzr/expansion/l008/`
  - `L008RaidRevivePolicy.java`：全团/分阶段复活配额与冷却策略。
  - `L008ReviveCodecExt.java`：`0x4B14` 真实 `BlockExpiration` 回包编码与 `S2C_RAID_FAIL` 团灭帧编码。
  - `L008RaidReviveStore.java`：基于 `P12WaveStateDao.runAtomic(true, ...)`（SQLite `BEGIN IMMEDIATE`）的 `l008_raid_revive_quota` 与 `l008_raid_revive_claim` 原子账本。
  - `L008RaidReviveCoordinator.java`：两阶段原子协调器（冷却校验 -> 团本配额预占 -> `ReviveDao.claim` -> 提交/补偿回滚 -> `0x4B14` / `ConsumableResourceSync` / `GoldSender` / `P12CombatReports.authorizeRebirth` / `PartyDungeonSync.syncMemberVitals` -> 自动团灭联动）。
- **严禁直接调用 `DailyReviveStore.consumeRevive`**：该类无条件更新与幂等键，且不属于实时复活主链；所有实时复活请求（团本、组队与单人）必须统一经由 `L008RaidReviveCoordinator -> ReviveDao.claim`。

## 2. 次日挂载接线（2 行核心路由替换）

### 2.1 `OP_COMBAT_REVIVE (0xBF61)` 路由委派

位置：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`（约第 54 行 `register` 方法）：

```java
// 替换前：
// index.game("combat.revive", (h, s, p) -> ReviveSync.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);

// 替换后（2 行）：
import org.jfzr.expansion.l008.L008RaidReviveCoordinator;
index.game("combat.revive", (h, s, p) -> L008RaidReviveCoordinator.handle(h.ctx, s, p.body()), OP_COMBAT_REVIVE);
```

若需要将组队生命快照与 `PartyDungeonSync` 联动，可在 `GameHandler` 初始化完成后绑定一次：

```java
L008RaidReviveCoordinator.forDatabase(ctx.database()).bindPartyDungeonSync(partyService.dungeonSync());
```

### 2.2 角色死亡事件回调接线点

位置：`server-source/src/main/java/org/jfzr/feature/P12CombatReports.java`（`handleStageUplink` 中 `OP_LOCAL_DEAD` 分支，约第 386-401 行）或 `StageCombatState` 权威 HP 归零回调处：

```java
// 在确认 session.combatPlayerHp() <= 0.0 后追加：
if (db != null && session != null && session.characterId() > 0) {
  L008RaidReviveCoordinator coord = L008RaidReviveCoordinator.forDatabase(db);
  var activeRaid = coord.store().findActiveRaidReadOnly(session.characterId());
  if (activeRaid != null) {
    coord.onPlayerDeath(
        activeRaid.raidSerial(),
        activeRaid.currentPhase(),
        session.characterId(),
        aliveRaidMembers,
        session.stageRoom().metrics().deathCount(),
        fatalPlayerDeaths);
  } else {
    coord.recordPlayerDeath(session.characterId());
  }
}
```

### 2.3 团本开本与阶段推进配额初始化（可选挂钩）

位置：`RaidInstanceService` `RaidEventListener` 监听 `STARTED` / `STAGE_ADVANCED` 事件（零侵入）：

```java
RaidInstanceService.setEventListener(event -> {
  if (event.type() == RaidInstanceService.RaidEventType.STARTED
      || event.type() == RaidInstanceService.RaidEventType.STAGE_ADVANCED) {
    L008RaidReviveCoordinator coord = L008RaidReviveCoordinator.forDatabase(db);
    var p = coord.policy();
    coord.initializeRaidPhase(event.raidSerial(), phaseNumber, p.defaultRaidLimit(), p.defaultPhaseLimit());
  }
});
```

## 3. 回滚与摘除步骤

1. 在 `CombatActionRouter.java` 中还原第 54 行，重新指向 `ReviveSync.handle(h.ctx, s, p.body())`，并移除 `L008RaidReviveCoordinator` 导入。
2. 如已挂载 `OP_LOCAL_DEAD` 死亡回调与 `RaidEventListener`，删除对应回调代码块。
3. 独立扩展表 `l008_raid_revive_quota` 与 `l008_raid_revive_claim` 不影响存量任何表结构与读取逻辑，无需执行数据库迁移回滚（如需清理历史数据，可在停服后手工 `DROP TABLE IF EXISTS l008_raid_revive_claim; DROP TABLE IF EXISTS l008_raid_revive_quota;`）。
4. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 发布即可瞬时恢复原 `ReviveSync.handle` 行为。

---

<!-- Merged from PR #1013 -->

# L008 次日 2 行接线清单（双轨团本踢人适配器、全员 S2C 广播器与 0xF20B 鉴权守卫）

## 1. 概述与零冲突写锁说明

L008 模块全部业务代码位于独占包 `server-source/src/main/java/org/jfzr/expansion/l008/`，本批次未修改任何存量共享 `.java` 文件、`opcodes.csv` 或 `p12_wire_schemas.tsv`。在执行下方 2 行接线前，L008 处于编译就绪但未激活状态，对基线 `PhaseEPvpRaidRegression` 零影响。

## 2. 次日精确 2 行接线代码

### 第 1 行：在 `GameHandler.buildRoutes` 注册 L008 双轨路由与 0xF20B 守卫

文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`buildRoutes()` 内、`return index.freeze(...)` 之前）

```java
org.jfzr.expansion.l008.L008RaidExpansionModule.registerRoutes(index);
```

该调用向 `UnifiedOpcodeDispatcher.Builder<GameHandler>` 注册以下 6 个 C2S Opcode（与存量显式路由零冲突）：
- 标准轨：`0x7227`（`KickMemberFromRaid` -> `0x609B`）、`0x7CF9`（`AnswerKickMemberFromRaid` -> `0x93A4`）
- 存量轨：`0x4701`（`OP_KICK_MEMBER` -> `0x322B`）、`0x97F0`（`OP_ANSWER_KICK` -> `0x16CA`）、`0x723E`（`OP_CANCEL_KICK` -> `0x538C`）
- 成员鉴权守卫：`0xF20B`（`OP_REQ_SIMPLE_INFO` -> `0xE2D9` / 58073）

### 第 2 行：在服务端启动阶段挂接团本阶段/通关 S2C 广播监听器

文件：服务端启动入口（如 `ServerEntry` 或 `GameHandler` 构造初始化后）

```java
org.jfzr.expansion.l008.L008RaidS2cBroadcaster.attachListener();
```

该调用通过 `RaidInstanceService.setEventListener(...)` 链式挂接监听器（保留既有监听器），在 `STAGE_ADVANCED` 与 `CLEARED` 事件触发时自动通过只读查询读取团本全量快照，并向全部在线成员异步推送 `UpdateRaidStageState (0x3105)`、`RaidStageClear (0x0474)` 与完整 `SetRaidInfo (0x0432)`（含 `Members` 与 `StageInfos`）。

## 3. 运行时开关与 0 代码瞬时回退

| JVM 启动参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.kick.enabled=false` | `true` | **瞬时回退开关**：设为 `false` 后，L008 路由自动回退至 `P12WaveRouter.tryHandle`，0 代码恢复存量路由行为，无数据库结构回滚成本。 |
| `-Djfzr.l008.kick.allowLegacy1Byte=true` | `false` | **显式 1 字节旧载荷兼容开关**：默认关闭（严格要求 12 字节 `u64 oidPlayer + u32 voteResult`）；仅在确需兼容 1 字节旧回归脚本时显式开启。 |

## 4. 后续清理与真机联调备忘

- **存量死代码隔离**：受零冲突写锁约束，本次未删除 `RaidInstanceService.java` 内 12 个未接线历史死代码处理器（含 `handleKickOpcode` / `handleAnswerKickOpcode` 等），L008 路由已完全绕开并走 `P12WaveStateDao.runAtomic` 独立事务路径；建议在后续统一清理窗口中移除这些死代码方法。
- **真机客户端复核项**：标准轨 S2C 回包 `0x609B` 与 `0x93A4` 当前按小端序 `u32 Result (+ u32 VoteResult) + u64 OidPlayer` 编码，真机客户端联调时需复核实际反序列化字节序与字段对齐。

---

<!-- Merged PR #1008 -->

# L008 统一存活态断言门禁与 P12 重生令牌强校验代理接线清单

本文档列明将 `org.jfzr.expansion.l008` 挂载到主链路的最小接线改动与回滚方案。本次交付遵循零冲突文件锁，所有存量 `.java` 文件保持零改动，次日合流按以下清单执行。

## 1. P12 战斗上报路由接线（1 行替换）

- **目标文件**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`
- **位置**：`bindPhaseCEAndCombatRoutes(UnifiedOpcodeDispatcher.Builder<GameHandler> index)`（约 L308-L314，`combat.statusBuffAction` 的 24 个 P12 Opcode）
- **替换前**：
```java
        (h, s, p) -> org.jfzr.feature.P12CombatReports.handle(h.ctx, s, p),
```
- **替换后**：
```java
        (h, s, p) -> org.jfzr.expansion.l008.L008P12ReportGuard.handle(h.ctx, s, p),
```
- **效果**：
  - `OP_REBIRTH_POS (2408)` 必须先通过 `L008RebirthTokenRegistry.consumeIfValid(s)` 原子核销一次性令牌，再调用 `P12CombatReports.authorizeRebirth(s)` 透传，彻底封堵 `canAcceptRebirthPose` 的 150.0F 无令牌降级分支。
  - `OP_ADD_FLOOR (48911)`、`OP_CHANGE_FLOOR (4372)`、`OP_DEADLY_GAUGE (32596)` 在 `!L008AliveStateGate.isSessionAlive(s)` 时直接阻断。
  - `OP_LOCAL_DEAD (3165)`、`OP_STAGE_FAIL (60248)`、`OP_DETACH_ALL`、`OP_DETACH_BY_ID`、`OP_DETACH`、`OP_DETACH_BY_CAT`、`OP_REMOVE_FLOOR` 白名单原样透传；`OP_LOCAL_DEAD` 首次进入死亡态时自动推进 `deathOrdinal`。

## 2. 通关翻牌路由接线（1 行替换）

- **目标文件**：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`
- **位置**：`onStageReward(GameHandler game, Session clientSession, Packet packet)`（约 L148）
- **替换前**：
```java
    game.stageSettlement.claim(clientSession, packet.body());
```
- **替换后**：
```java
    org.jfzr.expansion.l008.L008SettlementClaimGuard.claim(
        game.ctx, game.stageSettlement, clientSession, packet.body());
```
- **效果**：角色死亡态（`combatPlayerHp() <= 0.0` 或 `state.dead`）尝试翻牌时，不调用 `StageSettlementSync.claim`，并下发 `3695` 系统提示包（`"角色已阵亡，请先复活后再领取通关翻牌奖励"`）。

## 3. 权威复活令牌颁发接入

- **接入点**：服务端复活协调器（消耗复活币/复活石并将角色血量恢复为 `> 0.0` 的权威事务提交之后）
- **调用代码**：
```java
org.jfzr.expansion.l008.L008RebirthTokenRegistry.issueToken(session);
```
- **说明**：默认 TTL 为 10 秒（`L008RebirthTokenRegistry.DEFAULT_TTL_MS`），绑定 `(characterId, dungeonRunId, deathOrdinal)`，客户端随后发来 `OP_REBIRTH_POS (2408)` 时一次性核销，重放自动拒绝。会话退出/换角时可调用 `L008RebirthTokenRegistry.clear(session)` 清理。

## 4. 团本记伤与组队副本调用方切入清单

| 原始调用 | 代理替换 | 附加防护 |
| --- | --- | --- |
| `RaidInstanceService.recordCombatDamage(dao, raidSerial, characterId, damage)` / `recordMemberDamage(...)` | `L008RaidCombatLootProxy.recordAliveRaidDamage(dao, raidSerial, attackerSession, damage)` | 校验 `L008AliveStateGate.isSessionAlive(attackerSession)` 并在 `dao.runAtomic(false, ...)` 中只读确认 `raid_member.member_state == 1` |
| `partyDungeonSync.applyMonsterDamage(partySerial, monsterSerial, rawDamage, attackerCharId)` | `L008RaidCombatLootProxy.applyAlivePartyMonsterDamage(partyDungeonSync, partySerial, monsterSerial, rawDamage, attackerSession)` | 联合校验 `Session` 存活态与 `PartyDungeonSync.MemberVitals.hp() > 0` |
| `partyDungeonSync.assignDrop(partySerial, dropId, itemId, quantity, killerCharId)` | `L008RaidCombatLootProxy.assignAlivePartyDrop(partyDungeonSync, partySerial, dropId, itemId, quantity, killerSession, memberSessions)` | 校验击杀者存活；若底层轮询/随机/队长分配选中 `hp <= 0` 成员，代理层改派给存活候选成员（或存活击杀者兜底）并按 `(runId, dropId)` 幂等缓存 |

## 5. 回滚与降级方案

- 如次日合流后遇到特殊客户端兼容场景需紧急降级，仅需撤销第 1 节与第 2 节中的 **2 行路由替换**，立即恢复直通 `P12CombatReports.handle` 与 `StageSettlementSync.claim`。
- 本模块不修改数据库表结构、不写入持久状态，回滚零数据迁移、零副作用。

---

# L008 线层快照统一真源与断线延迟单事务对账闭环补充说明

## 1. 线层编码单一真源（`0x0432` 与 `0xFA8B`）

- **`L008RaidStateReader` 唯一快照与编码真源**：
  - `loadSnapshot` 补齐 `raid_instance.created_at`，`loadMembers` 补齐 `is_delayed, logout_time_ms, village_dps, over_power`，`MemberView.wireMemberState()` 与原生 `RaidInstanceStore.MemberRow.wireMemberState()` 严格一致（`isDelayed || memberState <= 0` 返回 `0`，否则 `ready ? 2 : 1`）。
  - `encodeMembers` 在 `wireMemberState` 后严格写入 `LOGOUT_TIME_TAG16 (9145)`、`DATETIME_TYPE_TAG16 (30425)` 与 `.NET DateTime ticks`（`toDotNetTicks(logoutTimeMs)`），并对 `villageDps`/`overPower` 非负钳制，与 `RaidInstanceService.RaidWire.encodeMembers` 逐字节一致（7 字符角色名含 NUL 终止符元素精确 `77` 字节）。
  - `L008RaidS2cBroadcaster.encodeSetRaidInfo` 与 `L008DelayPacketBroadcaster.encodeFullSetRaidInfo` 共用同一编码路径，通过 `SoloRaidDirector.resolveRegionSpec` / `resolveRegionMetadata` 计算 `WaitingVillageId` 与 `ClearLimitTime`（`.NET DateTime ticks`）。
- **`0xFA8B NotifyDelayRaidMemberInfo` 时间戳规范**：
  - `L008DelayPacketBroadcaster.encodeNotifyDelayMember` 严格将 `LogoutTime` 编码为 `.NET DateTime ticks`（`(epochMs + 62_135_596_800_000L) * 10_000L`，`<= 0` 为 `0L`），对齐 `p12_s2c_catalog.tsv:738`。

## 2. 单事务断线写盘与 `grace_expires_at_ms` 统一对账

- **单事务断线与重连（`L008DisconnectDelayManager`）**：
  - `onDisconnect` 在单次 `dao.runAtomic(true, ...)`（`BEGIN IMMEDIATE`）内原子校验 `IN_PROGRESS` 状态、更新 `raid_member`（`is_delayed=1, logout_time_ms=?, member_state=0`）并 upsert `l008_raid_delay_session`，消除跨事务撕裂；事务提交后在 EventLoop 异步广播 `0xFA8B`。
  - `handleAutoJoinDelay` 在同一写事务内恢复成员、清理 `l008_raid_delay_session` 并读取完整 `RaidFullSnapshot`，事务提交后通过 `encodeFullSetRaidInfo` 异步广播完整 `0x0432`（含全员 `Members`、`StageInfos`、`WaitingVillageId` 与非零 `ClearLimitTime`）。
- **宽限期统一对账与零残留（`L008DelayReconciler` & `L008TimeoutAndVoteCoordinator`）**：
  - `L008DelayReconciler` 存在 `l008_raid_delay_session` 表时统一按 `grace_expires_at_ms <= nowMs`（无旁路行时回退 `logout_time_ms <= nowMs - graceMs`）判定过期，驱逐阶段严格按查询出的 `expired` 列表同步删除 `raid_member` 与 `l008_raid_delay_session`；无表时不建表只读回退。
  - `L008TimeoutAndVoteCoordinator` 在 `0xD9CF` 路径同时满足服务端强制下限（`>= 180_000ms`）与 `grace_expires_at_ms <= nowMs`，移除超时成员的同一事务内同步删除 `l008_raid_delay_session`（无表不建表直接跳过）。

## 3. 紧急回滚开关与兼容性

- 维持既有零迁移 JVM 回滚参数：`-Djfzr.l008.delay.enabled=false`、`-Djfzr.l008.antikick.enabled=false`、`-Djfzr.l008.raid.enabled=false` / `-Djfzr.l008.kick.enabled=false`。
- 不修改 `raid_instance`、`raid_member`、`raid_stage_state` 或 `l008_raid_delay_session` 表结构，回滚后存量数据 100% 可读。

