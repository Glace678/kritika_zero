# L006 Wiring Guide: Tournament Finalist Snapshot & Cross-Season Hall of Fame

## 1. Overview
`org.jfzr.expansion.l006.L006TournamentArchiveService` and `org.jfzr.expansion.l006.L006TournamentWireCodec` provide:
- Immutable per-round tournament finalist snapshots (`l006_tourn_final_snapshot`) keyed by `(season_id, round_number, slot_index)` with character OIDs (`red_oid`, `blue_oid`) and frozen player names (`red_name_frozen`, `blue_name_frozen`).
- Cross-season Hall of Fame archive (`l006_tourn_hall_of_fame`) with a display window `[crowned_at, display_until]` supporting fallback to the most recent prior champion while `nowMs <= display_until`.
- Byte-exact wire codecs for `0x8515` (`GetPvpTournamentFinalPlayerIds`) and `0x9758` (`GetPvpTournamentWinner`).

Under the 200-way zero-conflict write lock, existing files (`PvpMatchViews.java`, `PvpMatchStore.java`, `data/*Migration.java`) are untouched. Apply the minimal wiring below during integration.

## 2. Read-Path Wiring (`PvpMatchViews.java`)

### 2.1 `0x2F1A -> 0x8515` (`populateTournamentFinalPlayerIds`)
In `server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java` (L832-853):
1. Prefer frozen snapshot from `L006TournamentArchiveService.queryLatestFinalSnapshot(dao.database(), seasonId)`.
2. Only fall back to live `pvp_tournament_match` when no frozen snapshot exists yet for `seasonId`.

```java
var frozen = L006TournamentArchiveService.queryLatestFinalSnapshot(dao.database(), seasonId);
if (frozen.isPresent()) {
  L006TournamentArchiveService.populateFinalPlayerIdsOverrides(dao.database(), seasonId, overrides);
  return;
}
```

### 2.2 `0x658E -> 0x9758` (`populateTournamentWinner`)
In `server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java` (L855-883):
1. Query `L006TournamentArchiveService.queryDisplayChampion(dao.database(), seasonId, System.currentTimeMillis())`.
2. If present, populate `WinnerPlayerId` from the archived champion (which automatically returns the current season's champion once crowned, or falls back to the previous season's champion within `nowMs <= display_until`).
3. If empty (window expired and current season has no champion yet), fall back to live `pvp_tournament_entry` / `pvp_tournament_schedule` or return `""`.

```java
long nowMs = System.currentTimeMillis();
if (L006TournamentArchiveService.queryDisplayChampion(dao.database(), seasonId, nowMs).isPresent()) {
  L006TournamentArchiveService.populateWinnerOverrides(dao.database(), seasonId, nowMs, overrides);
  return;
}
```

## 3. Write-Path Wiring (Tournament Settlement Hooks)

1. **Finals Round Freeze**: When a finals round concludes in `PvpMatchService` (after updating `pvp_tournament_match`), invoke:
   ```java
   L006TournamentArchiveService.freezeRoundFromLiveMatches(
       dao.database(), seasonId, roundNumber, System.currentTimeMillis());
   ```
   (or call `freezeMatchSnapshot(...)` per settled match slot).
2. **Champion Archival**: When the finals winner is crowned in `PvpMatchService`, invoke:
   ```java
   long nowMs = System.currentTimeMillis();
   long displayUntilMs = nowMs + java.time.Duration.ofDays(14).toMillis();
   L006TournamentArchiveService.archiveSeasonChampion(
       dao.database(), seasonId, winnerOid, winnerName, finalsWins, finalsLosses, nowMs, displayUntilMs);
   ```

## 4. Wire Protocol Reference (`p12_s2c_catalog.tsv`)
- `0x8515` (`34069`, L652): `PrevFinalPlayerIds|struct_hdr|32084|45978;key|wstring;value|wstring`
- `0x9758` (`38744`, L654): `WinnerPlayerId|wstring`

## 5. Verification
- Build: `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- Dedicated test: `org.jfzr.expansion.l006.L006TournamentArchiveTest`
