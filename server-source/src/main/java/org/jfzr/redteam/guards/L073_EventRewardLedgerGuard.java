/* 【模块职责】统一校验活动/狩猎发奖的服务端权威驻留时长、一次性完赛凭证及双分录账本落账前置条件。
 * 【上游入口与下游输出】供 P12SocialActivityEventService、P12MinigameEventService 与 StageEventLimitStore 接入调用，并复用 UnifiedGameLedgerRepository 写双分录账本。
 * 【线程模型与不变量】全静态无全局可变状态；严禁采信客户端自报时长或分数，正额发金未入账本一律拒绝提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后运行 L073_EventRewardLedgerGuardTest、PvpArenaBettingFuzzTest 与 P12C11EventRoutesRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * L073 活动/狩猎领奖服务端凭证与双分录账本守卫胶囊。
 */
public final class L073_EventRewardLedgerGuard {
  public static final long MILLIS_PER_MINUTE = 60_000L;
  public static final int MIN_AUTHORITATIVE_STAY_MINUTES = 1;
  private static final String TOKEN_DELIMITER = "::";

  private L073_EventRewardLedgerGuard() {}

  /**
   * 依据服务端入场时间戳与当前时钟核算真实驻留分钟数，完全忽略客户端自报 stayMinutes。
   * 强制要求真实驻留时长不少于 {@code Math.max(1, minRequiredMinutes)} 分钟。
   */
  public static int computeAuthoritativeStayMinutes(
      long enteredAtMs, long nowMs, int minRequiredMinutes) {
    if (enteredAtMs <= 0L || nowMs <= 0L) {
      throw new BusinessRejectionException("invalid server stay timestamp");
    }
    if (nowMs < enteredAtMs) {
      throw new BusinessRejectionException("negative authoritative stay duration");
    }
    long elapsedMs = nowMs - enteredAtMs;
    long stayMinutes = elapsedMs / MILLIS_PER_MINUTE;
    int requiredMinutes = Math.max(MIN_AUTHORITATIVE_STAY_MINUTES, minRequiredMinutes);
    if (stayMinutes < requiredMinutes) {
      throw new BusinessRejectionException(
          "authoritative stay minutes below minimum: " + stayMinutes + " < " + requiredMinutes);
    }
    if (stayMinutes > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("authoritative stay minutes overflow");
    }
    return (int) stayMinutes;
  }

  /**
   * 由服务端在确认狩猎副本或小游戏真实完赛时签发会话级一次性凭证，并登记至 issuedTokens。
   */
  public static String issueAuthoritativeClearToken(
      String sessionId, String activityKey, Set<String> issuedTokens) {
    if (issuedTokens == null) {
      throw new BusinessRejectionException("missing clear token store");
    }
    String token = buildClearToken(sessionId, activityKey);
    issuedTokens.add(token);
    return token;
  }

  /**
   * 一次性核销服务端签发的狩猎/小游戏完赛凭证，防止无凭证伪造、跨会话冒用与重放领奖。
   */
  public static String consumeAuthoritativeClearToken(
      String sessionId, String activityKey, Set<String> issuedTokens) {
    if (issuedTokens == null) {
      throw new BusinessRejectionException("missing clear token store");
    }
    String token = buildClearToken(sessionId, activityKey);
    if (!issuedTokens.remove(token)) {
      throw new BusinessRejectionException(
          "missing or already consumed authoritative clear token: " + activityKey);
    }
    return token;
  }

  /**
   * 强制校验正向金币发奖必须伴随已提交/已落账的双分录账本记录，阻断脱账暗账产出。
   */
  public static void requireLedgerRecorded(long deltaGold, boolean ledgerCommitted) {
    if (deltaGold < 0L) {
      throw new BusinessRejectionException("negative event reward gold delta: " + deltaGold);
    }
    if (deltaGold > 0L && !ledgerCommitted) {
      throw new BusinessRejectionException(
          "event reward gold grant rejected without double-entry ledger record");
    }
  }

  /**
   * 在调用方写事务内通过非 Astra 的 UnifiedGameLedgerRepository 写入活动金币发放双分录，
   * 并在落账后执行 requireLedgerRecorded 断言闭环。
   */
  public static boolean recordEventRewardGoldLedger(
      Connection connection,
      int characterId,
      int opcode,
      String sourceTag,
      String requestKey,
      long deltaGold,
      long balanceAfter)
      throws SQLException {
    if (connection == null) {
      throw new BusinessRejectionException("missing database connection for reward ledger");
    }
    if (characterId <= 0) {
      throw new BusinessRejectionException("invalid character id for reward ledger");
    }
    if (sourceTag == null || sourceTag.isBlank()) {
      throw new BusinessRejectionException("missing ledger source tag");
    }
    if (requestKey == null || requestKey.isBlank()) {
      throw new BusinessRejectionException("missing ledger request key");
    }
    if (deltaGold <= 0L || balanceAfter < 0L) {
      throw new BusinessRejectionException("invalid gold reward amount or balance");
    }
    UnifiedGameLedgerRepository ledger =
        new UnifiedGameLedgerRepository(connection, opcode, requestKey);
    ledger.grant(characterId, sourceTag.trim(), "GOLD", 0L, deltaGold, balanceAfter);
    requireLedgerRecorded(deltaGold, true);
    return true;
  }

  public static String buildClearToken(String sessionId, String activityKey) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new BusinessRejectionException("missing session id for clear token");
    }
    if (activityKey == null || activityKey.isBlank()) {
      throw new BusinessRejectionException("missing activity key for clear token");
    }
    String cleanSession = sessionId.trim();
    String cleanActivity = activityKey.trim();
    if (cleanSession.contains(TOKEN_DELIMITER) || cleanActivity.contains(TOKEN_DELIMITER)) {
      throw new BusinessRejectionException("illegal delimiter in clear token fields");
    }
    return cleanSession + TOKEN_DELIMITER + cleanActivity;
  }

  /**
   * 校验小游戏玩法时长窗口与分数速率上限，阻断瞬时交卷、时钟倒流及超速伪造高分。
   */
  public static int validateMinigameElapsedAndScore(
      long startedAtMs,
      long nowMs,
      long minElapsedMs,
      long maxSessionMs,
      long maxScorePerSecond,
      int reportedScore) {
    if (startedAtMs <= 0L || nowMs <= 0L || reportedScore < 0) {
      throw new BusinessRejectionException("invalid minigame timing or score");
    }
    long elapsedMs = nowMs - startedAtMs;
    if (elapsedMs < minElapsedMs) {
      throw new BusinessRejectionException("minigame elapsed time below minimum: " + elapsedMs);
    }
    if (elapsedMs > maxSessionMs) {
      throw new BusinessRejectionException("minigame session expired: " + elapsedMs);
    }
    long elapsedSeconds = Math.max(1L, (elapsedMs + 999L) / 1_000L);
    long maxAllowedScore = Math.multiplyExact(elapsedSeconds, maxScorePerSecond);
    if (reportedScore > maxAllowedScore) {
      throw new BusinessRejectionException(
          "minigame score exceeds rate cap: " + reportedScore + " > " + maxAllowedScore);
    }
    return reportedScore;
  }

  /**
   * 在缺少 dia/updated_at 列的精简库中执行严格防溢出 CAS 加金，溢出立即抛出 BusinessRejectionException 触发整单回滚。
   */
  public static long applyCharacterGoldDeltaStrict(
      Connection connection, int characterId, long goldDelta) throws SQLException {
    if (connection == null || characterId <= 0 || goldDelta <= 0L || goldDelta > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("invalid strict gold grant parameters");
    }
    long currentGold = readCharacterGoldStrict(connection, characterId);
    long nextGold = currentGold + goldDelta;
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("wallet ceiling exceeded for event reward");
    }
    String updateSql = "UPDATE game_character SET gold = ? WHERE id = ? AND gold = ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, nextGold);
      stmt.setInt(2, characterId);
      stmt.setLong(3, currentGold);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("concurrent wallet mutation detected");
      }
    }
    return nextGold;
  }

  private static long readCharacterGoldStrict(Connection connection, int characterId)
      throws SQLException {
    String sql =
        "SELECT gold FROM game_character WHERE id = ? AND typeof(gold) = 'integer' "
            + "AND gold BETWEEN 0 AND 2147483647";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("unknown or invalid wallet character: " + characterId);
        }
        return rows.getLong(1);
      }
    }
  }
}
