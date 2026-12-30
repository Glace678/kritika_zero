# L003 安全区互斥门禁与城镇 AOI 实时外观广播接线说明

> 并发隔离说明：当前交付遵守 200 路并发硬文件锁，未修改任何存量共享 `.java` 文件；所有逻辑封装在 `org.jfzr.expansion.l003` 包内，合入主干后按下列最小挂点接入即可。

## 1. 安全区双检门禁接线（`L003SafeZoneGate`）

在切职/换职服务入口（例如处理 `0x259A` 的服务或事务协调器）中：

```java
L003SafeZoneGate gate = new L003SafeZoneGate(P12SocialService::isCharacterInTradeOrPending);

L003SafeZoneGate.GuardedOutcome<ClassChangeResult> outcome =
    gate.executeGuarded(
        ctx.database(),
        clientSession,
        characterId,
        character.name(),
        txConn -> applyClassChangeInTransaction(txConn, characterId, request));

if (!outcome.committed()) {
  int err = outcome.decision().errorCode(); // 非零错误码，不扣券、不改职、不清状态
  return rejectWithCode(err, outcome.decision().detail());
}
```

### 双检语义
1. **写事务前预检（`checkPreTransaction`）**：先校验会话态与内存交易互斥，再在只读连接上查验 12 张跨系统表，命中即快速拒单且不抢占 SQLite 写锁。
2. **`BEGIN IMMEDIATE` 内二次复检（`checkInImmediateTransaction`）**：获取写锁后立即重检会话态、内存交易互斥与 12 张表，杜绝预检与落库之间的 TOCTOU 竞态；若命中则 `rollback()`，保证零脏写。

### 拦截清单
- **会话态**：`stage == Stage.GAME`、`channel.isActive()`、`villageEntry()`、`dungeonRunId() == null`、`gate == null || !gate.isOpen()`、`combatPlayerHp() > 0.0`。
- **跨系统只读查表（12 张）**：`pvp_match_queue`、`pvp_room_member`、`pvp_room_watcher`、`pvp_tournament_entry`、`pvp_guild_siege_entry`、`p14_auto_seat`、`raid_member`、`raid_join_requester`、`minigame_player`、`auction_listings(status='ACTIVE')`、`auction_bids(status='ACTIVE')`、`p12_special_attack_session(state <> 'IDLE')`。
- **内存交易互斥**：覆盖 `TradeEscrowBook.CHAR_TO_TRADE`、`TRADES_BY_ID` 与 `PENDING_BY_TARGET`。

## 2. `TradeEscrowBook` 包私有只读挂点（1 行改动建议）

`org.jfzr.feature.TradeEscrowBook` 为包私有类。在未合入接线前，`new L003SafeZoneGate()` 默认通过只读反射探查 `CHAR_TO_TRADE`、`TRADES_BY_ID` 与 `PENDING_BY_TARGET`。

合入主干后，推荐在 `org.jfzr.feature.P12SocialService` 中仅新增 1 行只读静态判定方法（不改 `TradeEscrowBook` 写入路径），并作为回调传入 `new L003SafeZoneGate(P12SocialService::isCharacterInTradeOrPending)`：

```java
// org.jfzr.feature.P12SocialService（只增 1 行只读判定挂点）
public static boolean isCharacterInTradeOrPending(int characterId, String characterName) {
  return TradeEscrowBook.currentTrade(characterId) != null
      || (characterName != null && TradeEscrowBook.PENDING_BY_TARGET.containsKey(characterName));
}
```

## 3. 提交后清理与城镇 AOI 广播接线（`L003PostCommitSync`）

仅在 `tx.commit()` 成功返回后调用 `L003PostCommitSync.afterCommit(ctx, clientSession, syncRequest)`：

```java
L003PostCommitSync.SyncResult sync =
    L003PostCommitSync.afterCommit(
        ctx,
        clientSession,
        new L003PostCommitSync.SyncRequest(
            oldClassCode,
            newClassCode,
            oldSp,
            newSp,
            removedSkills,
            grantedSkills,
            clearedQuickSlots,
            newQuickSlots,
            skillTabIndex,
            consumedVoucherBody, // 0xED8C 扣券帧正文，无扣券可传 null
            unequippedOldWeapon, // 若卸下旧职业武器则为 true，触发 WearSync.publish
            currentActorPayload, // 可选：触发 ActorClassCodec.promotedClass 更新
            buffTickScheduler,   // ServerListenerRun / P12CombatReports 共享调度器
            gameHandler.aoi,     // SpatialAoiGrid.Scenes 实例
            gameHandler.villagePositions, // VillagePositionStream 实例
            System.currentTimeMillis()));
```

### 执行顺序不变量
1. **战斗态清零**：清理 `StageCombatState`（`blessings.clear()`、`casts.reset()`、`skillCooldownReadyMs.clear()`、`modifiers.clear()`）、`BuffTickScheduler.detachAll(playerSerial, true, nowMs)` 及自有 `FloorEffect`、`Phase8GameplayRouter.clearAwakeningState(cid)`、`SpecialAttackStateService.resetActiveSession(...)`。
2. **本机职业/技能/快捷栏/扣券/换装与面板重推**：`ActorClassCodec.promotedClass` → `0x2465`（职业与 SP）→ `0xFE35`/`0x1AA5` → `0x187B` → `0xED8C` → `WearSync.publish`（若卸装）→ 强制 `equipmentSnapshot(ctx.equipment().snapshot(cid))` → `actorStatusPublishedRevision(null)` → `ActorEquipmentStatusSync.publish(ctx, clientSession)`（发送 `0x221A`）。
3. **城镇 AOI 广播**：通过 `SpatialAoiGrid.Scenes.candidates(clientSession, ctx.sessions())` 筛选同村同分线可见活跃会话，对每个 `peer` 在独立 `try/catch` 中顺序发送 `0xF7C0` 销毁帧 → 新职业/新装备实体重建帧（`RoleBusinessFrames.otherPlayer`，实际协议号 `0x5EEB`，与 `TownServiceRouter` 原生城镇入场广播一致）→ `0x0F20` 位置帧，并调用 `VillagePositionStream.introduced(...)` 更新位置流订阅；单个异常断线 `peer` 失败不阻断其他 `peer` 或主玩家。
