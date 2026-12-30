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
