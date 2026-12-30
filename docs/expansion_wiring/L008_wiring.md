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
