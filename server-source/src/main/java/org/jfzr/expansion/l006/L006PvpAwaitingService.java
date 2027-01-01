// 【模块职责】实现 0x6DB9 锦标赛备战态独立持久化状态机、参赛资格校验、幂等去重与频控限流。
// 【上游入口与下游输出】供 PvpPacketHandler 次日接线与 L006AwaitingMutexGuard 调用，输出 Result 与 IsPvpAwaiting 同步载荷。
// 【线程模型与不变量】建表置于原子事务外，状态变更走 P12WaveStateDao.runAtomic；只读查询零写盘，同态重放零广播。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更资格条件、冷却窗口或错误码后运行 L006PvpAwaitingTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006PvpAwaitingStore.AwaitingRow;
import org.jfzr.expansion.l006.L006PvpAwaitingStore.TournamentEntrySnapshot;
import org.jfzr.pvp.PvpMatchService;

public final class L006PvpAwaitingService {
  public static final int OP_SET_AWAITING = PvpMatchService.OP_SET_AWAITING;
  public static final long MIN_TOGGLE_COOLDOWN_MS = 1500L;
  public static final long TOGGLE_WINDOW_MS = 60_000L;
  public static final int MAX_TOGGLES_PER_WINDOW = 6;

  public static final int RESULT_OK = 0;
  public static final int ERR_INVALID_REQUEST = 1;
  public static final int ERR_NOT_ELIGIBLE = 2;
  public static final int ERR_SEASON_MISMATCH = 3;
  public static final int ERR_INVALID_SCHEDULE = 4;
  public static final int ERR_COOLDOWN_ACTIVE = 5;
  public static final int ERR_RATE_LIMITED = 6;
  public static final int ERR_CONFLICTING_ACTIVITY = 7;

  @FunctionalInterface
  public interface ActivityConflictChecker {
    String findConflictReason(int characterId);
  }

  private static final Set<String> ELIGIBLE_ENTRY_STATES =
      Set.of(PvpMatchService.TOURN_REGISTERED, PvpMatchService.TOURN_QUALIFIED_FINALS);
  private static final Set<String> ACTIVE_SCHEDULE_PHASES =
      Set.of("REGISTRATION", "PRELIM", "FINALS");

  public record AwaitingToggleResult(
      boolean accepted,
      int resultCode,
      int seasonId,
      boolean awaiting,
      boolean changed,
      boolean broadcastRequired,
      String reason,
      long retryAfterMs) {
    public Map<String, Object> toReplyOverrides() {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("Result", resultCode);
      out.put("IsPvpAwaiting", awaiting ? 1L : 0L);
      out.put("SeasonId", seasonId);
      return out;
    }

    public Map<String, Object> toDynamicSyncPayload() {
      return Map.of("IsPvpAwaiting", awaiting ? 1L : 0L);
    }
  }

  public record AwaitingReleaseResult(
      boolean released, int characterId, int previousSeasonId, String reason) {}

  public record AwaitingStateSnapshot(
      int characterId,
      int seasonId,
      boolean awaiting,
      long lockedAt,
      long lastToggleAt,
      long toggleWindowStart,
      int toggleCount) {}

  private L006PvpAwaitingService() {}

  public static AwaitingToggleResult setAwaiting(
      P12WaveStateDao dao, int characterId, int requestedSeasonId, boolean targetAwaiting) {
    return setAwaiting(
        dao, characterId, requestedSeasonId, 0L, targetAwaiting, System.currentTimeMillis());
  }

  public static AwaitingToggleResult setAwaiting(
      P12WaveStateDao dao,
      int characterId,
      int requestedSeasonId,
      long requestedMatchId,
      boolean targetAwaiting,
      long nowMs) {
    return setAwaiting(
        dao, characterId, requestedSeasonId, requestedMatchId, targetAwaiting, nowMs, null);
  }

  public static AwaitingToggleResult setAwaiting(
      P12WaveStateDao dao,
      int characterId,
      int requestedSeasonId,
      long requestedMatchId,
      boolean targetAwaiting,
      long nowMs,
      ActivityConflictChecker conflictChecker) {
    if (dao == null || characterId <= 0 || nowMs < 0L) {
      return rejected(ERR_INVALID_REQUEST, 0, false, "INVALID_REQUEST", 0L);
    }
    if (requestedSeasonId <= 0) {
      return rejected(ERR_SEASON_MISMATCH, 0, false, "INVALID_SEASON_ID", 0L);
    }
    if (requestedMatchId < 0L) {
      return rejected(ERR_INVALID_SCHEDULE, requestedSeasonId, false, "INVALID_MATCH_ID", 0L);
    }
    ensureSchemaCommitted(dao);
    return dao.runAtomic(
        true,
        conn ->
            applyToggleAtomic(
                conn,
                characterId,
                requestedSeasonId,
                requestedMatchId,
                targetAwaiting,
                nowMs,
                conflictChecker));
  }

  public static boolean isPvpAwaiting(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    return dao.runRead(
        conn -> {
          AwaitingRow row = L006PvpAwaitingStore.loadAwaitingRow(conn, characterId);
          if (row == null || !row.awaiting()) {
            return false;
          }
          int activeSeason = L006PvpAwaitingStore.readActiveSeasonId(conn);
          if (row.seasonId() != activeSeason) {
            return false;
          }
          return isAwaitingLive(conn, activeSeason, characterId);
        });
  }

  public static AwaitingStateSnapshot loadState(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return null;
    }
    return dao.runRead(
        conn -> {
          AwaitingRow row = L006PvpAwaitingStore.loadAwaitingRow(conn, characterId);
          if (row == null) {
            return null;
          }
          return new AwaitingStateSnapshot(
              row.characterId(),
              row.seasonId(),
              row.awaiting(),
              row.lockedAt(),
              row.lastToggleAt(),
              row.toggleWindowStart(),
              row.toggleCount());
        });
  }

  public static AwaitingReleaseResult releaseLock(
      P12WaveStateDao dao, int characterId, String reason) {
    String safeReason = reason == null || reason.isBlank() ? "SYSTEM_RELEASE" : reason;
    if (dao == null || characterId <= 0) {
      return new AwaitingReleaseResult(false, characterId, 0, safeReason);
    }
    boolean hasTable =
        dao.runRead(conn -> L006PvpAwaitingStore.hasTable(conn, L006PvpAwaitingStore.TABLE_AWAITING));
    if (!hasTable) {
      return new AwaitingReleaseResult(false, characterId, 0, safeReason);
    }
    return dao.runAtomic(
        true,
        conn -> {
          AwaitingRow existing = L006PvpAwaitingStore.loadAwaitingRow(conn, characterId);
          if (existing == null || !existing.awaiting()) {
            return new AwaitingReleaseResult(false, characterId, 0, safeReason);
          }
          boolean released = L006PvpAwaitingStore.releaseAwaitingRow(conn, characterId);
          return new AwaitingReleaseResult(
              released, characterId, released ? existing.seasonId() : 0, safeReason);
        });
  }

  public static int releaseSeasonLocks(P12WaveStateDao dao, int seasonId) {
    if (dao == null || seasonId <= 0) {
      return 0;
    }
    boolean hasTable =
        dao.runRead(conn -> L006PvpAwaitingStore.hasTable(conn, L006PvpAwaitingStore.TABLE_AWAITING));
    if (!hasTable) {
      return 0;
    }
    return dao.runAtomic(true, conn -> L006PvpAwaitingStore.releaseSeasonAwaitingRows(conn, seasonId));
  }

  private static boolean isAwaitingLive(Connection conn, int activeSeason, int characterId)
      throws SQLException {
    String phase = L006PvpAwaitingStore.loadTournamentSchedulePhase(conn, activeSeason);
    if (phase != null && !ACTIVE_SCHEDULE_PHASES.contains(phase)) {
      return false;
    }
    if (!L006PvpAwaitingStore.hasTable(conn, "pvp_tournament_entry")) {
      return true;
    }
    TournamentEntrySnapshot entry =
        L006PvpAwaitingStore.loadTournamentEntry(conn, activeSeason, characterId);
    return entry != null && ELIGIBLE_ENTRY_STATES.contains(entry.state());
  }

  private static void ensureSchemaCommitted(P12WaveStateDao dao) {
    boolean exists =
        dao.runRead(conn -> L006PvpAwaitingStore.hasTable(conn, L006PvpAwaitingStore.TABLE_AWAITING));
    if (exists) {
      return;
    }
    dao.runAtomic(
        true,
        conn -> {
          L006PvpAwaitingStore.ensureSchema(conn);
          return null;
        });
  }

  private static AwaitingToggleResult applyToggleAtomic(
      Connection conn,
      int characterId,
      int requestedSeasonId,
      long requestedMatchId,
      boolean targetAwaiting,
      long nowMs,
      ActivityConflictChecker conflictChecker)
      throws SQLException {
    int activeSeason = L006PvpAwaitingStore.readActiveSeasonId(conn);
    AwaitingRow existing = L006PvpAwaitingStore.loadAwaitingRow(conn, characterId);
    boolean currentAwaiting =
        existing != null && existing.awaiting() && existing.seasonId() == activeSeason;
    boolean effectiveAwaiting = currentAwaiting && isAwaitingLive(conn, activeSeason, characterId);

    AwaitingToggleResult validationFailure =
        validateEligibilityAndSchedule(
            conn,
            characterId,
            activeSeason,
            requestedSeasonId,
            requestedMatchId,
            targetAwaiting,
            currentAwaiting,
            effectiveAwaiting,
            conflictChecker);
    if (validationFailure != null) {
      return validationFailure;
    }
    if (targetAwaiting == currentAwaiting) {
      return new AwaitingToggleResult(
          true, RESULT_OK, activeSeason, effectiveAwaiting, false, false, "IDEMPOTENT_NOOP", 0L);
    }
    return applyRateLimitedTransition(
        conn, characterId, activeSeason, existing, currentAwaiting, targetAwaiting, nowMs);
  }

  private static AwaitingToggleResult validateEligibilityAndSchedule(
      Connection conn,
      int characterId,
      int activeSeason,
      int requestedSeasonId,
      long requestedMatchId,
      boolean targetAwaiting,
      boolean currentAwaiting,
      boolean effectiveAwaiting,
      ActivityConflictChecker conflictChecker)
      throws SQLException {
    if (requestedSeasonId != activeSeason) {
      return rejected(ERR_SEASON_MISMATCH, activeSeason, effectiveAwaiting, "SEASON_MISMATCH", 0L);
    }
    if (!targetAwaiting && currentAwaiting) {
      return null;
    }
    String phase = L006PvpAwaitingStore.loadTournamentSchedulePhase(conn, activeSeason);
    if (phase != null && !ACTIVE_SCHEDULE_PHASES.contains(phase)) {
      return rejected(ERR_INVALID_SCHEDULE, activeSeason, effectiveAwaiting, "SCHEDULE_CLOSED", 0L);
    }
    TournamentEntrySnapshot entry =
        L006PvpAwaitingStore.loadTournamentEntry(conn, activeSeason, characterId);
    if (entry == null || !ELIGIBLE_ENTRY_STATES.contains(entry.state())) {
      return rejected(ERR_NOT_ELIGIBLE, activeSeason, effectiveAwaiting, "NOT_ELIGIBLE", 0L);
    }
    if (requestedMatchId > 0L
        && !L006PvpAwaitingStore.isActiveMatchParticipant(
            conn, activeSeason, requestedMatchId, characterId)) {
      return rejected(ERR_INVALID_SCHEDULE, activeSeason, effectiveAwaiting, "FORGED_MATCH_ID", 0L);
    }
    if (targetAwaiting) {
      String conflict = findReverseMutexConflict(conn, characterId, conflictChecker);
      if (conflict != null) {
        return rejected(ERR_CONFLICTING_ACTIVITY, activeSeason, effectiveAwaiting, conflict, 0L);
      }
    }
    return null;
  }

  static String findReverseMutexConflict(
      Connection conn, int characterId, ActivityConflictChecker conflictChecker) throws SQLException {
    if (L006PvpAwaitingStore.isInAutoBattleSeat(conn, characterId)) {
      return "CONFLICT_AUTO_BATTLE_SEAT";
    }
    if (L006PvpAwaitingStore.isInActivePvpRoom(conn, characterId)) {
      return "CONFLICT_ACTIVE_PVP_ROOM";
    }
    if (conflictChecker != null) {
      String externalConflict = conflictChecker.findConflictReason(characterId);
      if (externalConflict != null && !externalConflict.isBlank()) {
        return externalConflict.trim();
      }
    }
    return null;
  }

  private static AwaitingToggleResult applyRateLimitedTransition(
      Connection conn,
      int characterId,
      int activeSeason,
      AwaitingRow existing,
      boolean currentAwaiting,
      boolean targetAwaiting,
      long nowMs)
      throws SQLException {
    if (currentAwaiting && !targetAwaiting) {
      long windowStart = existing == null ? 0L : existing.toggleWindowStart();
      int windowCount = existing == null ? 0 : existing.toggleCount();
      AwaitingRow unlocked =
          new AwaitingRow(characterId, activeSeason, false, 0L, nowMs, windowStart, windowCount);
      L006PvpAwaitingStore.upsertAwaitingRow(conn, unlocked);
      return new AwaitingToggleResult(true, RESULT_OK, activeSeason, false, true, true, "UPDATED", 0L);
    }
    if (existing != null && existing.lastToggleAt() > 0L) {
      long elapsed = nowMs - existing.lastToggleAt();
      if (elapsed < MIN_TOGGLE_COOLDOWN_MS) {
        long retryAfter = elapsed < 0L ? MIN_TOGGLE_COOLDOWN_MS : MIN_TOGGLE_COOLDOWN_MS - elapsed;
        return rejected(
            ERR_COOLDOWN_ACTIVE, activeSeason, currentAwaiting, "COOLDOWN_ACTIVE", retryAfter);
      }
    }
    long windowStart = existing == null ? 0L : existing.toggleWindowStart();
    int windowCount = existing == null ? 0 : existing.toggleCount();
    if (windowStart <= 0L || nowMs < windowStart || nowMs - windowStart >= TOGGLE_WINDOW_MS) {
      windowStart = nowMs;
      windowCount = 0;
    }
    if (windowCount >= MAX_TOGGLES_PER_WINDOW) {
      long retryAfter = Math.max(1L, TOGGLE_WINDOW_MS - (nowMs - windowStart));
      return rejected(ERR_RATE_LIMITED, activeSeason, currentAwaiting, "RATE_LIMITED", retryAfter);
    }
    long lockedAt = targetAwaiting ? nowMs : 0L;
    AwaitingRow updated =
        new AwaitingRow(
            characterId, activeSeason, targetAwaiting, lockedAt, nowMs, windowStart, windowCount + 1);
    L006PvpAwaitingStore.upsertAwaitingRow(conn, updated);
    return new AwaitingToggleResult(
        true, RESULT_OK, activeSeason, targetAwaiting, true, true, "UPDATED", 0L);
  }

  private static AwaitingToggleResult rejected(
      int errorCode, int seasonId, boolean currentAwaiting, String reason, long retryAfterMs) {
    return new AwaitingToggleResult(
        false, errorCode, seasonId, currentAwaiting, false, false, reason, retryAfterMs);
  }
}
