# L014 Expansion Wiring Guide: Title Meta Guard & Unified Sync Coordinator

## 1. Scope & File-Lock Compliance
- **Isolated package**: `org.jfzr.expansion.l014` (`L014TitleMetaGuard.java`, `L014TitleSyncCoordinator.java`)
- **Regression test**: `server-source/src/test/java/org/jfzr/expansion/L014TitleLifecycleGuardTest.java`
- **Zero-conflict guarantee**: No existing `.java` files modified; Astra off-limits files (`DailyTimer.java`, `QuestAuxiliaryDao.java`) remain untouched.

## 2. Next-Day Wiring Points

### 2.1 `QuestAuxiliaryDao.java` (lines 200-239)
- **Current issue**:
  - `ON CONFLICT` uses `expires_at <= 0 THEN 0`, promoting corrupted negative timestamps (`-1`) to permanent `0`.
  - `parsePeriodExpiry` falls back to `now + 7L * 86400L` (fail-open) on unrecognized non-empty `<PeriodOption>`.
- **Wiring target**:
  - Replace the body of `QuestAuxiliaryDao.saveTitleMeta(conn, owner, titleId, def)` with:
    ```java
    L014TitleMetaGuard.saveTitleMeta(
        conn, owner, titleId, def, System.currentTimeMillis() / 1000L);
    ```
  - Remove legacy `QuestAuxiliaryDao.parsePeriodExpiry`.

### 2.2 `QuestAuxiliarySync.java` (lines 56-62) & `QuestAuxiliaryCodec.java` (lines 16-34)
- **Current issue**:
  - `QuestAuxiliarySync.publish` pushes `0x23B5` from `questAuxiliaryDao.titles(...)` without checking `character_quest_title_meta` expiry and hardcodes permanent `ExpirationTime` (`271389657600000000L`).
- **Wiring target**:
  - Replace the `0x23B5` title loop in `QuestAuxiliarySync.publish` with `L014TitleSyncCoordinator.buildActiveTitlePackets(gameContext.database(), characterId, Instant.now().getEpochSecond())` (with existing per-session deduplication keyed by `characterId + ":title:" + view.oid()`).

### 2.3 `RoleBusinessFrames.java` (line 140)
- **Current issue**:
  - `case 8002` still delegates to legacy `this.panels.selectedTitleValues(inputSnapshot)` instead of `RoleSnapshotProjector.selectedTitleValuesAt`.
- **Wiring target**:
  - Delegate `case 8002` to `RoleSnapshotProjector.selectedTitleValues(this.ctx.database(), inputSnapshot.character().id())` (or `L014TitleSyncCoordinator.buildSelectedTitlesPacket`).

### 2.4 `P12ProgressionMiscService.java` (lines 528-531)
- **Current issue**:
  - `"TitleSystem"` (`0x9484`) only writes `title_expired_checked=CHECKED` without calling `TitleSelection.pruneExpiredAt` or refreshing `8002` + `0x221A`, causing up to 60s delay.
- **Wiring target**:
  - Hold a shared `L014TitleSyncCoordinator` instance (default 5-second per-character debounce).
  - On `"TitleSystem"` (`0x9484`), invoke:
    ```java
    titleSyncCoordinator.handleTitleExpired0x9484(
        gameContext, clientSession, Instant.now().getEpochSecond());
    ```
  - Only when expired slots are actually pruned will `8002` and `0x221A` (`ActorEquipmentStatusSync.publish`) be dispatched, preventing client-forged `0x9484` refresh storms.

## 3. Verification Commands
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# Compile & run L014TitleLifecycleGuardTest, TitleLifecycleFailClosedRegression, LoopG09TitleSnapshotCombatPowerRegression
```
