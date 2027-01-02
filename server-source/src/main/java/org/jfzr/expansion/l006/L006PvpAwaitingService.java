// 【模块职责】实现 0x6DB9 锦标赛备战态独立持久化状态机、参赛资格校验、幂等去重与频控限流。
// 【上游入口与下游输出】供 PvpPacketHandler 次日接线与 L006AwaitingMutexGuard 调用，输出 Result 与 IsPvpAwaiting 同步载荷。
// 【线程模型与不变量】建表置于原子事务外，状态变更走 P12WaveStateDao.runAtomic；只读查询零写盘，同态重放零广播。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更资格条件、冷却窗口或错误码后运行 L006PvpAwaitingTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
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
      out.put("IsPvpAwaiting", awaiting);
      out.put("SeasonId", seasonId);
      return out;
    }

    public Map<String, Object> toDynamicSyncPayload() {
      return Map.of("IsPvpAwaiting", awaiting);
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
                conn, characterId, requestedSeasonId, requestedMatchId, targetAwaiting, nowMs));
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
          return row.seasonId() == activeSeason;
        });
  }

  static boolean isAnyPvpAwaiting(
      P12WaveStateDao dao, int firstCharacterId, int secondCharacterId) {
    if (dao == null || firstCharacterId <= 0 || secondCharacterId <= 0) {
      return true;
    }
    return dao.runRead(
        conn -> {
          AwaitingRow first = L006PvpAwaitingStore.loadAwaitingRow(conn, firstCharacterId);
          AwaitingRow second =
              firstCharacterId == secondCharacterId
                  ? first
                  : L006PvpAwaitingStore.loadAwaitingRow(conn, secondCharacterId);
          boolean firstLocked = first != null && first.awaiting();
          boolean secondLocked = second != null && second.awaiting();
          if (!firstLocked && !secondLocked) {
            return false;
          }
          int activeSeason = L006PvpAwaitingStore.readActiveSeasonId(conn);
          return (firstLocked && first.seasonId() == activeSeason)
              || (secondLocked && second.seasonId() == activeSeason);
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
          int activeSeason = L006PvpAwaitingStore.readActiveSeasonId(conn);
          AwaitingRow existing = L006PvpAwaitingStore.loadAwaitingRow(conn, characterId);
          if (existing == null || !existing.awaiting() || existing.seasonId() != activeSeason) {
            return new AwaitingReleaseResult(false, characterId, 0, safeReason);
          }
          boolean released =
              L006PvpAwaitingStore.releaseAwaitingRow(conn, characterId, activeSeason);
          return new AwaitingReleaseResult(
              released, characterId, released ? activeSeason : 0, safeReason);
        });
  }

  private static void ensureSchemaCommitted(P12WaveStateDao dao) {
    boolean ready = dao.runRead(L006PvpAwaitingStore::hasCurrentSchema);
    if (ready) {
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
      long nowMs)
      throws SQLException {
    int activeSeason = L006PvpAwaitingStore.readActiveSeasonId(conn);
    AwaitingRow existing = L006PvpAwaitingStore.loadAwaitingRow(conn, characterId);
    boolean currentAwaiting =
        existing != null && existing.awaiting() && existing.seasonId() == activeSeason;

    if (requestedSeasonId != activeSeason) {
      return rejected(ERR_SEASON_MISMATCH, activeSeason, currentAwaiting, "SEASON_MISMATCH", 0L);
    }
    if (!targetAwaiting && !currentAwaiting) {
      if (existing != null && existing.awaiting()) {
        L006PvpAwaitingStore.clearStaleAwaitingRow(conn, characterId);
      }
      return new AwaitingToggleResult(
          true, RESULT_OK, activeSeason, false, false, false, "IDEMPOTENT_NOOP", 0L);
    }
    AwaitingToggleResult validationFailure =
        validateEligibilityAndSchedule(
            conn,
            characterId,
            activeSeason,
            requestedMatchId,
            targetAwaiting,
            currentAwaiting);
    if (validationFailure != null) {
      return validationFailure;
    }
    if (targetAwaiting == currentAwaiting) {
      return new AwaitingToggleResult(
          true, RESULT_OK, activeSeason, currentAwaiting, false, false, "IDEMPOTENT_NOOP", 0L);
    }
    return applyRateLimitedTransition(
        conn, characterId, activeSeason, existing, currentAwaiting, targetAwaiting, nowMs);
  }

  private static AwaitingToggleResult validateEligibilityAndSchedule(
      Connection conn,
      int characterId,
      int activeSeason,
      long requestedMatchId,
      boolean targetAwaiting,
      boolean currentAwaiting)
      throws SQLException {
    if (!targetAwaiting && currentAwaiting) {
      return null;
    }
    String phase = L006PvpAwaitingStore.loadTournamentSchedulePhase(conn, activeSeason);
    if (phase == null || !ACTIVE_SCHEDULE_PHASES.contains(phase)) {
      return rejected(ERR_INVALID_SCHEDULE, activeSeason, currentAwaiting, "SCHEDULE_CLOSED", 0L);
    }
    TournamentEntrySnapshot entry =
        L006PvpAwaitingStore.loadTournamentEntry(conn, activeSeason, characterId);
    if (entry == null || !ELIGIBLE_ENTRY_STATES.contains(entry.state())) {
      return rejected(ERR_NOT_ELIGIBLE, activeSeason, currentAwaiting, "NOT_ELIGIBLE", 0L);
    }
    if (requestedMatchId > 0L
        && !L006PvpAwaitingStore.isActiveMatchParticipant(
            conn, activeSeason, requestedMatchId, characterId)) {
      return rejected(ERR_INVALID_SCHEDULE, activeSeason, currentAwaiting, "FORGED_MATCH_ID", 0L);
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
    boolean sameSeason = existing != null && existing.seasonId() == activeSeason;
    if (sameSeason && existing.lastToggleAt() > 0L) {
      long elapsed = nowMs - existing.lastToggleAt();
      if (elapsed < MIN_TOGGLE_COOLDOWN_MS) {
        long retryAfter = elapsed < 0L ? MIN_TOGGLE_COOLDOWN_MS : MIN_TOGGLE_COOLDOWN_MS - elapsed;
        return rejected(
            ERR_COOLDOWN_ACTIVE, activeSeason, currentAwaiting, "COOLDOWN_ACTIVE", retryAfter);
      }
    }
    List<Long> recentToggles =
        sameSeason ? extractActiveWindowTimestamps(existing, nowMs) : new ArrayList<>();
    if (recentToggles.size() >= MAX_TOGGLES_PER_WINDOW) {
      long oldest = recentToggles.get(0);
      long retryAfter = Math.max(1L, TOGGLE_WINDOW_MS - (nowMs - oldest));
      return rejected(ERR_RATE_LIMITED, activeSeason, currentAwaiting, "RATE_LIMITED", retryAfter);
    }
    recentToggles.add(nowMs);
    long windowStart = recentToggles.get(0);
    long lockedAt = targetAwaiting ? nowMs : 0L;
    AwaitingRow updated =
        new AwaitingRow(
            characterId,
            activeSeason,
            targetAwaiting,
            lockedAt,
            nowMs,
            windowStart,
            recentToggles.size(),
            formatToggleTimestamps(recentToggles));
    L006PvpAwaitingStore.upsertAwaitingRow(conn, updated);
    return new AwaitingToggleResult(
        true, RESULT_OK, activeSeason, targetAwaiting, true, true, "UPDATED", 0L);
  }

  private static List<Long> extractActiveWindowTimestamps(AwaitingRow existing, long nowMs) {
    List<Long> active = new ArrayList<>();
    String raw = existing.toggleTimestamps();
    if (raw != null && !raw.isBlank()) {
      for (String part : raw.split(",")) {
        long ts = parseTimestamp(part);
        if (ts > 0L && nowMs - ts < TOGGLE_WINDOW_MS) {
          active.add(ts);
        }
      }
    } else if (existing.toggleCount() > 0 && existing.toggleWindowStart() > 0L) {
      long legacyStart = existing.toggleWindowStart();
      if (nowMs - legacyStart < TOGGLE_WINDOW_MS) {
        int count = Math.min(existing.toggleCount(), MAX_TOGGLES_PER_WINDOW);
        for (int i = 0; i < count; i++) {
          active.add(legacyStart);
        }
      }
    }
    Collections.sort(active);
    if (active.size() > MAX_TOGGLES_PER_WINDOW) {
      return new ArrayList<>(active.subList(active.size() - MAX_TOGGLES_PER_WINDOW, active.size()));
    }
    return active;
  }

  private static long parseTimestamp(String token) {
    if (token == null || token.isBlank()) {
      return 0L;
    }
    try {
      return Long.parseLong(token.trim());
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  private static String formatToggleTimestamps(List<Long> timestamps) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < timestamps.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(timestamps.get(i));
    }
    return sb.toString();
  }

  private static AwaitingToggleResult rejected(
      int errorCode, int seasonId, boolean currentAwaiting, String reason, long retryAfterMs) {
    return new AwaitingToggleResult(
        false, errorCode, seasonId, currentAwaiting, false, false, reason, retryAfterMs);
  }
}
