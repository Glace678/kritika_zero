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
