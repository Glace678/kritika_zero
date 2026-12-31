// 【模块职责】提供 L073 排位与锦标赛 PVP 结算防重放、0 秒投降拦截与单次落库幂等守卫。
// 【上游入口与下游输出】供 PvpPacketHandler、PvpMatchService、PvpMatchStore 接线调用，输出布尔放行或带错误码的校验决策。
// 【线程模型与不变量】核心校验方法无状态可重入；tryAcquireSettlementOnce 对入参集合加同步锁，确保同 roomSerial 仅获一次结算权。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 build.py 与 L073_PvpSettlementGuardTest、PvpArenaBettingFuzzTest 验证。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;

/**
 * L073 PVP 排位结算防重放守卫胶囊。
 *
 * <p>封装三道核心权威防线：
 * 1. 排位/锦标赛终态房间（SETTLED）禁止通过 OP_RETURN_ROOM 复活再战，同时 100% 放行普通自由练习房；
 * 2. OP_GIVE_UP 投降前强制校验房间处于 PLAYING、满足最短对局时长与双阵营存在性（及可选倒计时完成态）；
 * 3. 同一 roomSerial 结算幂等锁与 SQL 原子转换模板（WHERE room_serial=? AND state='PLAYING'）。
 */
public final class L073_PvpSettlementGuard {
  public static final long DEFAULT_MIN_FORFEIT_MS = 15_000L;

  public static final int ERR_OK = 0;
  public static final int ERR_ROOM_NOT_PLAYING = 7301;
  public static final int ERR_COUNTDOWN_INCOMPLETE = 7302;
  public static final int ERR_MIN_FORFEIT_DURATION_NOT_MET = 7303;
  public static final int ERR_INSUFFICIENT_TEAMS = 7304;
  public static final int ERR_INVALID_DURATION_CONFIG = 7305;
  public static final int ERR_RANKED_OR_TOURNAMENT_SETTLED = 7306;
  public static final int ERR_INVALID_RETURN_STATE = 7307;
  public static final int ERR_DUPLICATE_SETTLEMENT = 7308;

  public static final String STATE_WAITING = "WAITING";
  public static final String STATE_PLAYING = "PLAYING";
  public static final String STATE_SETTLED = "SETTLED";

  public static final String MODE_TOURNAMENT_PRELIM = "TOURNAMENT_PRELIM";
  public static final String MODE_TOURNAMENT_FINALS = "TOURNAMENT_FINALS";

  /** 次日接线用 SQL 模板：仅允许房间从 PLAYING 原子转入 SETTLED，避免重复落库。 */
  public static final String SQL_MARK_ROOM_SETTLED_ATOMIC =
      "UPDATE pvp_room SET is_playing=0, state='SETTLED', updated_at=? "
          + "WHERE room_serial=? AND state='PLAYING'";

  /** 次日接线用 SQL 模板：排位/锦标赛单场历史唯一索引（自由房如需复用房间号应另行生成新 room_serial）。 */
  public static final String SQL_UNIQUE_HISTORY_INDEX =
      "CREATE UNIQUE INDEX IF NOT EXISTS ux_pvp_match_history_room_serial "
          + "ON pvp_match_history(room_serial)";

  /** 守卫校验决策：allowed=true 时 errorCode 固定为 0，拒绝时返回非零错误码与原因。 */
  public record GuardDecision(boolean allowed, int errorCode, String reason) {
    public static GuardDecision allow() {
      return new GuardDecision(true, ERR_OK, "OK");
    }

    public static GuardDecision reject(int errorCode, String reason) {
      int safeCode = errorCode == ERR_OK ? ERR_INVALID_RETURN_STATE : errorCode;
      String safeReason = reason == null || reason.isBlank() ? "REJECTED" : reason;
      return new GuardDecision(false, safeCode, safeReason);
    }
  }

  private L073_PvpSettlementGuard() {}

  /** 判断房间模式是否属于锦标赛（预选赛或决赛）。 */
  public static boolean isTournamentMode(String mode) {
    String normalized = normalizeUpper(mode);
    return MODE_TOURNAMENT_PRELIM.equals(normalized) || MODE_TOURNAMENT_FINALS.equals(normalized);
  }

  /**
   * 校验房间是否允许响应 OP_RETURN_ROOM（0xA0BE）返回等待态。
   *
   * <p>排位房或锦标赛房进入 SETTLED 后严禁复活；非排位且非锦标赛的普通自由房放行。
   */
  public static boolean canReturnToRoom(
      boolean isRanked, boolean isTournament, String currentState) {
    return evaluateReturnToRoom(isRanked, isTournament, currentState).allowed();
  }

  /** 按房间模式字符串重载，便于在 PvpMatchStore.returnSettledRoom 单行接入。 */
  public static boolean canReturnToRoom(boolean isRanked, String mode, String currentState) {
    return canReturnToRoom(isRanked, isTournamentMode(mode), currentState);
  }

  /** 返回带非零错误码的回房守卫决策。 */
  public static GuardDecision evaluateReturnToRoom(
      boolean isRanked, boolean isTournament, String currentState) {
    String state = normalizeUpper(currentState);
    if (STATE_WAITING.equals(state)) {
      return GuardDecision.allow();
    }
    if (!STATE_SETTLED.equals(state)) {
      return GuardDecision.reject(
          ERR_INVALID_RETURN_STATE, "room state is not returnable: " + state);
    }
    if (isRanked || isTournament) {
      return GuardDecision.reject(
          ERR_RANKED_OR_TOURNAMENT_SETTLED,
          "settled ranked/tournament room cannot return to WAITING");
    }
    return GuardDecision.allow();
  }

  /**
   * 校验 OP_GIVE_UP（0x20ED）投降请求是否合法。
   *
   * <p>要求：房间处于 PLAYING、最短投降阈值有效、对局已耗时达标且存在至少 2 个有效阵营。
   */
  public static GuardDecision validateGiveUp(
      String roomState, long matchElapsedMs, long minForfeitMs, int distinctTeamCount) {
    return validateGiveUp(roomState, true, matchElapsedMs, minForfeitMs, distinctTeamCount);
  }

  /**
   * 带倒计时完成状态校验的 OP_GIVE_UP 守卫重载。
   */
  public static GuardDecision validateGiveUp(
      String roomState,
      boolean countdownCompleted,
      long matchElapsedMs,
      long minForfeitMs,
      int distinctTeamCount) {
    String state = normalizeUpper(roomState);
    if (!STATE_PLAYING.equals(state)) {
      return GuardDecision.reject(
          ERR_ROOM_NOT_PLAYING, "give-up requires PLAYING state, got: " + state);
    }
    if (!countdownCompleted) {
      return GuardDecision.reject(
          ERR_COUNTDOWN_INCOMPLETE, "give-up rejected before countdown completion");
    }
    if (minForfeitMs <= 0L || matchElapsedMs < 0L) {
      return GuardDecision.reject(
          ERR_INVALID_DURATION_CONFIG, "invalid forfeit timing parameters");
    }
    if (matchElapsedMs < minForfeitMs) {
      return GuardDecision.reject(
          ERR_MIN_FORFEIT_DURATION_NOT_MET,
          "match elapsed " + matchElapsedMs + "ms < minForfeitMs " + minForfeitMs + "ms");
    }
    if (distinctTeamCount < 2) {
      return GuardDecision.reject(
          ERR_INSUFFICIENT_TEAMS,
          "give-up requires at least 2 distinct teams, got: " + distinctTeamCount);
    }
    return GuardDecision.allow();
  }

  /**
   * 同一 roomSerial 结算幂等锁：仅首次调用返回 true，后续重放或并发竞争均返回 false。
   *
   * <p>配合 {@link #SQL_MARK_ROOM_SETTLED_ATOMIC} 使用，保证同一场对局仅落库一次历史与评分变更。
   */
  public static boolean tryAcquireSettlementOnce(long roomSerial, Set<Long> settledSerials) {
    if (roomSerial <= 0L || settledSerials == null) {
      return false;
    }
    synchronized (settledSerials) {
      return settledSerials.add(roomSerial);
    }
  }

  /** 返回带错误码的单次结算幂等决策。 */
  public static GuardDecision evaluateSettlementOnce(long roomSerial, Set<Long> settledSerials) {
    if (tryAcquireSettlementOnce(roomSerial, settledSerials)) {
      return GuardDecision.allow();
    }
    return GuardDecision.reject(
        ERR_DUPLICATE_SETTLEMENT, "roomSerial already settled or invalid: " + roomSerial);
  }

  private static String normalizeUpper(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }
}
