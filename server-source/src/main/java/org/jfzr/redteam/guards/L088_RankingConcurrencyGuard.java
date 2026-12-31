// 【模块职责】提供排行榜战斗上报原子节流与阶梯领奖单调水位守卫胶囊，消除 Check 4 并发穿透与 Check 8 水位倒退。
// 【上游入口与下游输出】供 RankingPersistenceService 与 StageGradedRewardStore 次日 1 行接线调用，直接产出放行判定与 p12_progression_state 单调水位。
// 【线程模型与不变量】ConcurrentHashMap.compute 保证同角色窗口内仅放行 1 路且抗时钟回拨；SQLite ON CONFLICT MAX 保证水位严格单调不降。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更窗口比较、过期驱逐或单调 SQL 后运行 org.jfzr.redteam.race.L088_PvpBettingRankingRaceTest 验证。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.dao.P12WaveStateDao;

/**
 * Plug-and-play concurrency guard capsule for L088 ranking/reward hardening:
 *
 * <ul>
 *   <li>Atomic per-character combat-report throttling via {@link ConcurrentHashMap#compute} with
 *       expired-entry eviction instead of full-map {@code clear()} thundering herds.
 *   <li>Monotonic tier watermark calculation and in-transaction SQLite upsert for {@code
 *       graded_reward_last_tier} in {@code p12_progression_state}.
 * </ul>
 */
public final class L088_RankingConcurrencyGuard {
  public static final int DEFAULT_MAX_THROTTLE_CACHE_SIZE = 10_000;
  public static final String GRADED_REWARD_LAST_TIER_KEY = "graded_reward_last_tier";

  private static final String MONOTONIC_PROGRESSION_UPSERT_SQL =
      "INSERT INTO p12_progression_state "
          + "(character_id, state_key, state_value, level_value, updated_at) "
          + "VALUES (?, ?, ?, ?, ?) "
          + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
          + "state_value = CASE "
          + "  WHEN excluded.level_value >= p12_progression_state.level_value "
          + "  THEN excluded.state_value "
          + "  ELSE p12_progression_state.state_value END, "
          + "level_value = MAX(p12_progression_state.level_value, excluded.level_value), "
          + "updated_at = CASE "
          + "  WHEN excluded.level_value >= p12_progression_state.level_value "
          + "  THEN excluded.updated_at "
          + "  ELSE p12_progression_state.updated_at END "
          + "RETURNING level_value";

  private static final L088_RankingConcurrencyGuard DEFAULT_INSTANCE =
      new L088_RankingConcurrencyGuard(DEFAULT_MAX_THROTTLE_CACHE_SIZE);

  private final int maxThrottleEntries;
  private final ConcurrentHashMap<Integer, Long> lastWriteMs = new ConcurrentHashMap<>();
  private final AtomicBoolean evicting = new AtomicBoolean(false);

  public L088_RankingConcurrencyGuard() {
    this(DEFAULT_MAX_THROTTLE_CACHE_SIZE);
  }

  public L088_RankingConcurrencyGuard(int maxThrottleEntries) {
    if (maxThrottleEntries <= 0) {
      throw new IllegalArgumentException("maxThrottleEntries must be positive");
    }
    this.maxThrottleEntries = maxThrottleEntries;
  }

  /**
   * Drop-in static replacement for {@code RankingPersistenceService.allowCombatReportWrite}.
   * Atomically checks and updates the per-character throttle slot on the shared default guard.
   */
  public static boolean tryAcquireCombatReportSlot(int characterId, long nowMs, long windowMs) {
    return DEFAULT_INSTANCE.tryAcquireSlot(characterId, nowMs, windowMs);
  }

  /** Clears the shared default throttle table (test isolation helper). */
  public static void resetDefaultThrottleForTest() {
    DEFAULT_INSTANCE.resetThrottleForTest();
  }

  /**
   * Atomically acquires a combat-report write slot for {@code characterId}.
   *
   * <p>Semantics:
   * <ul>
   *   <li>{@code characterId <= 0}: rejected ({@code false}).
   *   <li>{@code windowMs <= 0}: throttling disabled, allowed ({@code true}).
   *   <li>Clock rollback ({@code nowMs < prev}): rejected ({@code false}) while preserving {@code
   *       prev} so the watermark never moves backward.
   *   <li>Within window ({@code 0 <= nowMs - prev < windowMs}): rejected ({@code false}).
   *   <li>Expired or first write: atomically records {@code nowMs} and returns {@code true}.
   * </ul>
   */
  public boolean tryAcquireSlot(int characterId, long nowMs, long windowMs) {
    if (characterId <= 0) {
      return false;
    }
    if (windowMs <= 0L) {
      return true;
    }
    if (lastWriteMs.size() >= maxThrottleEntries && !lastWriteMs.containsKey(characterId)) {
      evictExpiredOrOldest(nowMs, windowMs);
    }
    boolean[] acquired = new boolean[1];
    lastWriteMs.compute(
        characterId,
        (id, prev) -> {
          if (prev != null && !isExpired(prev, nowMs, windowMs)) {
            return prev;
          }
          acquired[0] = true;
          return nowMs;
        });
    return acquired[0];
  }

  public void resetThrottleForTest() {
    lastWriteMs.clear();
  }

  public int trackedCharacterCount() {
    return lastWriteMs.size();
  }

  /**
   * Computes a strictly non-decreasing, non-negative reward tier watermark. Handles first-claim
   * boundaries where {@code existingTier <= 0}.
   */
  public static int computeMonotonicTier(int existingTier, int newlyClaimedTier) {
    int safeExisting = Math.max(0, existingTier);
    int safeClaimed = Math.max(0, newlyClaimedTier);
    return Math.max(safeExisting, safeClaimed);
  }

  /**
   * In-transaction monotonic upsert into {@code p12_progression_state}. Never downgrades an
   * existing {@code level_value}, returning the effective monotonic watermark.
   */
  public static int upsertMonotonicProgressionTier(
      Connection conn,
      int characterId,
      String stateKey,
      String stateValue,
      int newlyClaimedTier,
      long nowMs)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("conn must not be null");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    if (stateKey == null || stateKey.isBlank()) {
      throw new IllegalArgumentException("stateKey must not be blank");
    }
    int safeTier = computeMonotonicTier(0, newlyClaimedTier);
    String safeValue = stateValue == null ? "" : stateValue;
    try (PreparedStatement ps = conn.prepareStatement(MONOTONIC_PROGRESSION_UPSERT_SQL)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      ps.setString(3, safeValue);
      ps.setInt(4, safeTier);
      ps.setLong(5, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("monotonic progression upsert returned no row");
        }
        return rs.getInt(1);
      }
    }
  }

  /**
   * One-line in-transaction helper for {@code StageGradedRewardStore.claimGradedRewardAtomic}.
   */
  public static int upsertMonotonicGradedRewardTier(
      Connection conn, int characterId, String stageId, int newlyClaimedTier, long nowMs)
      throws SQLException {
    return upsertMonotonicProgressionTier(
        conn, characterId, GRADED_REWARD_LAST_TIER_KEY, stageId, newlyClaimedTier, nowMs);
  }

  /**
   * One-line DAO helper for {@code StageGradedRewardStore.applyGrantedOverrides} when wiring
   * outside an open JDBC connection.
   */
  public static int upsertMonotonicGradedRewardTier(
      P12WaveStateDao dao, int characterId, String stageId, int newlyClaimedTier) {
    if (dao == null) {
      throw new IllegalArgumentException("dao must not be null");
    }
    long nowMs = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn ->
            upsertMonotonicGradedRewardTier(conn, characterId, stageId, newlyClaimedTier, nowMs));
  }

  private static boolean isExpired(long prevMs, long nowMs, long windowMs) {
    if (nowMs < prevMs) {
      return false;
    }
    long elapsed = nowMs - prevMs;
    return elapsed < 0L || elapsed >= windowMs;
  }

  private void evictExpiredOrOldest(long nowMs, long windowMs) {
    if (!evicting.compareAndSet(false, true)) {
      return;
    }
    try {
      lastWriteMs.entrySet().removeIf(entry -> isExpired(entry.getValue(), nowMs, windowMs));
      if (lastWriteMs.size() < maxThrottleEntries) {
        return;
      }
      int targetEvictions = Math.max(1, maxThrottleEntries / 8);
      List<Map.Entry<Integer, Long>> snapshot = new ArrayList<>(lastWriteMs.entrySet());
      snapshot.sort(Comparator.comparingLong(Map.Entry::getValue));
      int limit = Math.min(targetEvictions, snapshot.size());
      for (int i = 0; i < limit; i++) {
        Map.Entry<Integer, Long> entry = snapshot.get(i);
        lastWriteMs.remove(entry.getKey(), entry.getValue());
      }
    } finally {
      evicting.set(false);
    }
  }
}
