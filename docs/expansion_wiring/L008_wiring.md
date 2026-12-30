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
