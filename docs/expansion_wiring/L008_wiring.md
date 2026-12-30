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
