/* 【模块职责】封装小游戏防跨日白嫖、通用模式防扣费锁死、事务内单调时钟窗口复核、会话分值上界校验与发奖 fail-closed 守卫。
 * 【上游入口与下游输出】供 P12MinigameEventService 最小接线调用，复用当前 SQLite 写事务连接读写 p12_minigame_*、p12_event_*、game_character 与库存表。
 * 【线程模型与不变量】纯静态无状态工具类；单调时钟委托 P12EventConfigStore.monotonicNowMillis；任一校验失败或库存发奖缺失一律抛 BusinessRejectionException 回滚整笔事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更配额、分值上界或 fail-closed 条件后运行 org.jfzr.redteam.race.L086_MinigameEventRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12MinigameEventService;
import org.jfzr.feature.P12StockSaveBridge;

/** 零冲突 L086 小游戏防白嫖、防锁死与 fail-closed 发奖守卫胶囊。 */
public final class L086_MinigameClaimGuard {
  public static final int GENERIC_DAILY_REWARD_LIMIT = 1;
  public static final long GENERIC_MIN_SESSION_ELAPSED_MS =
      P12MinigameEventService.KEYPUSH_MIN_ELAPSED_MS;
  public static final long GENERIC_MAX_SESSION_MS =
      P12MinigameEventService.KEYPUSH_MAX_SESSION_MS;
  public static final long GENERIC_MAX_SCORE_PER_SECOND =
      P12MinigameEventService.KEYPUSH_MAX_SCORE_PER_SECOND;

  private static final String[] REQUIRED_INVENTORY_TABLES = {
    "character_inventory", "character_inventory_expansion",
    "InventoryExtendLevelInfo", "ItemInfo", "inventory_tab_map"
  };

  private static final String DAILY_PARTICIPATION_UPSERT_SQL =
      "INSERT INTO p12_event_daily_participation(character_id,event_key,business_day,play_count,updated_at) "
          + "VALUES(?,?,?,1,?) ON CONFLICT(character_id,event_key,business_day) DO UPDATE SET "
          + "play_count=play_count+1, updated_at=excluded.updated_at WHERE play_count < ?";

  /** 事务内捕获的单调时钟与营业日快照。 */
  public record ClockSnapshot(long monotonicNowMillis, String businessDay) {}

  /** 通用小游戏受保护开局事务结果。 */
  public record GuardedGenericPlayOutcome(String effectiveDay, int playCount, boolean goldChanged) {}

  /** 受保护领奖事务结果。 */
  public record GuardedClaimOutcome(
      String effectiveDay, int milestoneValue, long goldGranted,
      List<FeatureDb.InventoryChange> items) {}

  private record StateRow(
      int playCount, int currentValue, int bestScore, boolean activeSession,
      int jackpotCount, String lastPlayDate, long updatedAt) {}

  private L086_MinigameClaimGuard() {}

  /** 推进全局单调高水位时钟并派生同一毫秒对应的 CST 营业日。 */
  public static ClockSnapshot captureMonotonicSnapshot(long rawNowMillis) {
    long monotonicNow = P12EventConfigStore.monotonicNowMillis(rawNowMillis);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(monotonicNow)).toString();
    return new ClockSnapshot(monotonicNow, businessDay);
  }

  /** 在写事务连接上原子复核活动开关与时间窗口，防止锁前校验 TOCTOU。 */
  public static void requireEventActiveInTx(
      Connection connection, String eventKey, long monotonicNowMillis) throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(connection, eventKey, monotonicNowMillis)) {
      throw new BusinessRejectionException("minigame event is not active: " + eventKey);
    }
  }

  /** 在事务内解析单调不回退的有效营业日。 */
  public static String resolveEffectiveDayInTx(
      Connection connection, int characterId, String eventKey, String businessDay)
      throws SQLException {
    String sql = "SELECT MAX(business_day) FROM p12_event_daily_participation "
        + "WHERE character_id = ? AND event_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventKey);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          String maxDay = rows.getString(1);
          if (maxDay != null && businessDay.compareTo(maxDay) < 0) {
            return maxDay;
          }
        }
      }
    }
    return businessDay;
  }

  /** 叠楼领奖资格核验：强制 minFloor > 0，校验当日营业日参与次数 > 0，并核对楼层与最近游玩日。 */
  public static int requireBuildingDailyParticipationInTx(
      Connection connection, int characterId, String effectiveDay, int minFloor)
      throws SQLException {
    if (characterId <= 0) {
      throw new BusinessRejectionException("invalid building reward actor");
    }
    if (minFloor <= 0 || minFloor > P12MinigameEventService.BUILDING_MAX_FLOOR) {
      throw new BusinessRejectionException("building minFloor must be positive");
    }
    int todayPlays = queryDailyCount(
        connection, characterId, P12MinigameEventService.EVENT_KEY_BUILDING, effectiveDay);
    if (todayPlays <= 0) {
      throw new BusinessRejectionException("no building participation for business day: " + effectiveDay);
    }
    StateRow state = selectStateRow(connection, characterId, P12MinigameEventService.GAME_BUILDING);
    if (state == null || state.playCount() <= 0 || state.currentValue() <= 0) {
      throw new BusinessRejectionException("no completed building record");
    }
    if (!effectiveDay.equals(state.lastPlayDate())) {
      throw new BusinessRejectionException("building state date mismatch: " + state.lastPlayDate());
    }
    if (state.currentValue() < minFloor) {
      throw new BusinessRejectionException("building floor requirement not met");
    }
    return state.currentValue();
  }

  /** 通用模式开局前领奖配额预检：校验当日未领奖且参与次数未达领奖上限，避免扣费后永久锁死。 */
  public static void requireGenericClaimQuotaAvailableInTx(
      Connection connection, int characterId, String effectiveDay) throws SQLException {
    if (characterId <= 0) {
      throw new BusinessRejectionException("invalid generic minigame actor");
    }
    if (hasRewardClaimInTx(connection, characterId, P12MinigameEventService.GAME_GENERIC, effectiveDay)) {
      throw new BusinessRejectionException("generic minigame reward already claimed today");
    }
    int dailyCount = queryDailyCount(
        connection, characterId, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME, effectiveDay);
    if (dailyCount >= GENERIC_DAILY_REWARD_LIMIT) {
      throw new BusinessRejectionException("daily generic minigame quota reached");
    }
  }

  /** 服务端会话分值上界核验：拒绝负分、超全局上限、瞬时结算高分及超出速率上界的伪造分值。 */
  public static int validateGenericSessionScore(
      int clientScore, long sessionStartedAtMs, long nowMillis) {
    if (clientScore < 0 || clientScore > P12MinigameEventService.KEYPUSH_MAX_SCORE) {
      throw new BusinessRejectionException("generic minigame score out of range");
    }
    if (sessionStartedAtMs <= 0L || nowMillis < sessionStartedAtMs) {
      throw new BusinessRejectionException("invalid generic minigame session timestamp");
    }
    if (clientScore == 0) {
      return 0;
    }
    long elapsedMs = nowMillis - sessionStartedAtMs;
    if (elapsedMs < GENERIC_MIN_SESSION_ELAPSED_MS) {
      throw new BusinessRejectionException("generic minigame session elapsed too short");
    }
    long boundedMs = Math.min(elapsedMs, GENERIC_MAX_SESSION_MS);
    long maxAllowed = Math.min(
        P12MinigameEventService.KEYPUSH_MAX_SCORE,
        (boundedMs / 1_000L) * GENERIC_MAX_SCORE_PER_SECOND);
    if (clientScore > maxAllowed) {
      throw new BusinessRejectionException("generic minigame score exceeds server session bound");
    }
    return clientScore;
  }

  /** Fail-Closed 道具发奖：要求桥接启用、库存 5 表与道具目录完备且成功入包，否则抛异常回滚。 */
  public static List<FeatureDb.InventoryChange> grantStockItemFailClosedInTx(
      Connection connection, int characterId, String itemId, int count) throws SQLException {
    if (count <= 0 || itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("invalid minigame reward item grant");
    }
    requireStockInventoryReadyInTx(connection, itemId);
    try {
      List<FeatureDb.InventoryChange> granted =
          RewardInventory.give(connection, characterId, itemId, count);
      if (granted == null || granted.isEmpty()) {
        throw new BusinessRejectionException("minigame reward item not granted");
      }
      return granted;
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for minigame reward");
    } catch (SQLException | BusinessRejectionException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("minigame reward grant failed: " + failure.getMessage());
    }
  }

  /** 受保护通用小游戏开局事务：单调时钟 + 事务内窗口复核 + 领奖配额预检 + 扣费置活跃态。 */
  public static GuardedGenericPlayOutcome runGuardedGenericPlayTx(
      Connection connection, int characterId, int mode, long rawNowMillis) throws SQLException {
    ClockSnapshot clock = captureMonotonicSnapshot(rawNowMillis);
    requireEventActiveInTx(
        connection, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME, clock.monotonicNowMillis());
    StateRow prev = selectStateRow(connection, characterId, P12MinigameEventService.GAME_GENERIC);
    if (prev != null && prev.activeSession()) {
      throw new BusinessRejectionException("generic minigame session already active");
    }
    String effectiveDay = resolveEffectiveDayInTx(
        connection, characterId, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME, clock.businessDay());
    requireGenericClaimQuotaAvailableInTx(connection, characterId, effectiveDay);
    boolean goldChanged = consumeEntryCostInTx(
        connection, characterId, P12MinigameEventService.TICKET_GENERIC,
        P12MinigameEventService.GENERIC_GOLD_COST, clock.monotonicNowMillis());
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int prevBest = prev == null ? 0 : prev.bestScore();
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    StateRow next = new StateRow(
        nextPlayCount, mode, prevBest, true, prevJackpots, effectiveDay, clock.monotonicNowMillis());
    upsertStateRow(connection, characterId, P12MinigameEventService.GAME_GENERIC, next);
    return new GuardedGenericPlayOutcome(effectiveDay, nextPlayCount, goldChanged);
  }

  /** 受保护通用小游戏领奖事务：单调时钟 + 事务内窗口复核 + 分值上界核验 + 原子领奖占位 + fail-closed 发奖。 */
  public static GuardedClaimOutcome runGuardedGenericRewardTx(
      Connection connection, int characterId, int clientScore, long rawNowMillis)
      throws SQLException {
    ClockSnapshot clock = captureMonotonicSnapshot(rawNowMillis);
    requireEventActiveInTx(
        connection, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME, clock.monotonicNowMillis());
    StateRow prev = selectStateRow(connection, characterId, P12MinigameEventService.GAME_GENERIC);
    if (prev == null || !prev.activeSession()) {
      throw new BusinessRejectionException("generic minigame session not active");
    }
    int verifiedScore = validateGenericSessionScore(clientScore, prev.updatedAt(), clock.monotonicNowMillis());
    String effectiveDay = claimDailyQuotaInTx(
        connection, characterId, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME,
        clock.businessDay(), GENERIC_DAILY_REWARD_LIMIT, clock.monotonicNowMillis());
    insertRewardClaimInTx(
        connection, characterId, P12MinigameEventService.GAME_GENERIC, effectiveDay, verifiedScore,
        P12MinigameEventService.REWARD_ITEM_GENERIC, 1,
        P12MinigameEventService.GENERIC_GOLD_REWARD, clock.monotonicNowMillis());
    settleGenericSessionInTx(
        connection, characterId, verifiedScore, Math.max(prev.bestScore(), verifiedScore),
        clock.monotonicNowMillis());
    grantProgressAndGoldInTx(
        connection, characterId, P12MinigameEventService.REWARD_GENERIC,
        P12MinigameEventService.GENERIC_GOLD_REWARD, 1, clock.monotonicNowMillis());
    List<FeatureDb.InventoryChange> items = grantStockItemFailClosedInTx(
        connection, characterId, P12MinigameEventService.REWARD_ITEM_GENERIC, 1);
    return new GuardedClaimOutcome(
        effectiveDay, verifiedScore, P12MinigameEventService.GENERIC_GOLD_REWARD, items);
  }

  /** 受保护叠楼活动领奖事务：单调时钟 + 事务内窗口复核 + 当日参与与 minFloor>0 核验 + fail-closed 发奖。 */
  public static GuardedClaimOutcome runGuardedBuildingRewardTx(
      Connection connection, int characterId, int minFloor, long rawNowMillis) throws SQLException {
    ClockSnapshot clock = captureMonotonicSnapshot(rawNowMillis);
    requireEventActiveInTx(
        connection, P12MinigameEventService.EVENT_KEY_BUILDING, clock.monotonicNowMillis());
    String effectiveDay = resolveEffectiveDayInTx(
        connection, characterId, P12MinigameEventService.EVENT_KEY_BUILDING, clock.businessDay());
    int verifiedFloor =
        requireBuildingDailyParticipationInTx(connection, characterId, effectiveDay, minFloor);
    insertRewardClaimInTx(
        connection, characterId, P12MinigameEventService.GAME_BUILDING, effectiveDay, verifiedFloor,
        P12MinigameEventService.REWARD_ITEM_BUILDING, 1,
        P12MinigameEventService.BUILDING_EVENT_BONUS_GOLD, clock.monotonicNowMillis());
    grantProgressAndGoldInTx(
        connection, characterId, P12MinigameEventService.REWARD_BUILDING,
        P12MinigameEventService.BUILDING_EVENT_BONUS_GOLD, 1, clock.monotonicNowMillis());
    List<FeatureDb.InventoryChange> items = grantStockItemFailClosedInTx(
        connection, characterId, P12MinigameEventService.REWARD_ITEM_BUILDING, 1);
    return new GuardedClaimOutcome(
        effectiveDay, verifiedFloor, P12MinigameEventService.BUILDING_EVENT_BONUS_GOLD, items);
  }

  private static void requireStockInventoryReadyInTx(Connection connection, String itemId)
      throws SQLException {
    if (!P12StockSaveBridge.isEnabled()) {
      throw new BusinessRejectionException("stock save bridge disabled for minigame reward");
    }
    for (String table : REQUIRED_INVENTORY_TABLES) {
      if (!TradeModels.tableExists(connection, table)) {
        throw new BusinessRejectionException("missing minigame reward inventory table: " + table);
      }
    }
    String sql = "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
        + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("minigame reward item missing in catalog: " + itemId);
        }
      }
    }
  }

  private static boolean hasRewardClaimInTx(
      Connection connection, int characterId, String gameType, String businessDay)
      throws SQLException {
    String sql = "SELECT 1 FROM p12_minigame_reward_claim "
        + "WHERE character_id = ? AND game_type = ? AND business_day = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, gameType);
      stmt.setString(3, businessDay);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int queryDailyCount(
      Connection connection, int characterId, String eventKey, String businessDay)
      throws SQLException {
    String sql = "SELECT play_count FROM p12_event_daily_participation "
        + "WHERE character_id = ? AND event_key = ? AND business_day = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventKey);
      stmt.setString(3, businessDay);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static String claimDailyQuotaInTx(
      Connection connection, int characterId, String eventKey, String businessDay,
      int dailyLimit, long nowMillis) throws SQLException {
    String effectiveDay = resolveEffectiveDayInTx(connection, characterId, eventKey, businessDay);
    try (PreparedStatement stmt = connection.prepareStatement(DAILY_PARTICIPATION_UPSERT_SQL)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, eventKey);
      stmt.setString(3, effectiveDay);
      stmt.setLong(4, nowMillis);
      stmt.setInt(5, dailyLimit);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("daily minigame limit reached");
      }
    }
    return effectiveDay;
  }

  private static void insertRewardClaimInTx(
      Connection connection, int characterId, String gameType, String businessDay,
      int milestone, String itemId, int count, long goldReward, long nowMillis)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO p12_minigame_reward_claim "
        + "(character_id, game_type, business_day, milestone_value, reward_item_id, "
        + "reward_count, gold_granted, claimed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, gameType);
      stmt.setString(3, businessDay);
      stmt.setInt(4, milestone);
      stmt.setString(5, itemId);
      stmt.setInt(6, count);
      stmt.setLong(7, goldReward);
      stmt.setLong(8, nowMillis);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("minigame reward already claimed today: " + gameType);
      }
    }
  }

  private static void settleGenericSessionInTx(
      Connection connection, int characterId, int score, int bestScore, long nowMillis)
      throws SQLException {
    String sql = "UPDATE p12_minigame_state SET current_value = ?, best_score = ?, "
        + "active_session = 0, updated_at = ? "
        + "WHERE character_id = ? AND game_type = ? AND active_session = 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, score);
      stmt.setInt(2, bestScore);
      stmt.setLong(3, nowMillis);
      stmt.setInt(4, characterId);
      stmt.setString(5, P12MinigameEventService.GAME_GENERIC);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("generic minigame session already settled");
      }
    }
  }

  private static boolean consumeEntryCostInTx(
      Connection connection, int characterId, String ticketKey, long goldCost, long nowMillis)
      throws SQLException {
    String ticketSql = "UPDATE p12_event_progress SET progress_value = progress_value - 1, "
        + "updated_at = ? WHERE character_id = ? AND event_key = ? AND progress_value >= 1";
    try (PreparedStatement stmt = connection.prepareStatement(ticketSql)) {
      stmt.setLong(1, nowMillis);
      stmt.setInt(2, characterId);
      stmt.setString(3, ticketKey);
      if (stmt.executeUpdate() == 1) {
        return false;
      }
    }
    adjustCharacterGoldCasInTx(connection, characterId, -goldCost);
    return true;
  }

  private static void grantProgressAndGoldInTx(
      Connection connection, int characterId, String rewardKey,
      long goldReward, int tokenReward, long nowMillis) throws SQLException {
    String sql = "INSERT INTO p12_event_progress (character_id, event_key, progress_value, updated_at) "
        + "VALUES (?, ?, ?, ?) ON CONFLICT(character_id, event_key) DO UPDATE SET "
        + "progress_value = progress_value + excluded.progress_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, rewardKey);
      stmt.setInt(3, tokenReward);
      stmt.setLong(4, nowMillis);
      stmt.executeUpdate();
    }
    adjustCharacterGoldCasInTx(connection, characterId, goldReward);
  }

  private static void adjustCharacterGoldCasInTx(
      Connection connection, int characterId, long goldDelta) throws SQLException {
    String selectSql = "SELECT gold FROM game_character WHERE id = ? AND typeof(gold) = 'integer' "
        + "AND gold BETWEEN 0 AND 2147483647";
    long currentGold;
    try (PreparedStatement stmt = connection.prepareStatement(selectSql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("unknown stock character: " + characterId);
        }
        currentGold = rows.getLong(1);
      }
    }
    long nextGold;
    try {
      nextGold = Math.addExact(currentGold, goldDelta);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("wallet arithmetic overflow");
    }
    if (nextGold < 0L || nextGold > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("insufficient funds or wallet ceiling exceeded");
    }
    String updateSql = "UPDATE game_character SET gold = ?, updated_at = datetime('now') "
        + "WHERE id = ? AND gold = ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, nextGold);
      stmt.setInt(2, characterId);
      stmt.setLong(3, currentGold);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("concurrent wallet mutation detected");
      }
    }
  }

  private static StateRow selectStateRow(Connection connection, int characterId, String gameType)
      throws SQLException {
    String sql = "SELECT play_count, current_value, best_score, active_session, jackpot_count, "
        + "last_play_date, updated_at FROM p12_minigame_state WHERE character_id = ? AND game_type = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, gameType);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new StateRow(
            rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4) == 1,
            rows.getInt(5), rows.getString(6), rows.getLong(7));
      }
    }
  }

  private static void upsertStateRow(
      Connection connection, int characterId, String gameType, StateRow state) throws SQLException {
    String sql = "INSERT INTO p12_minigame_state "
        + "(character_id, game_type, play_count, current_value, best_score, active_session, "
        + "jackpot_count, last_play_date, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
        + "ON CONFLICT(character_id, game_type) DO UPDATE SET "
        + "play_count = excluded.play_count, current_value = excluded.current_value, "
        + "best_score = excluded.best_score, active_session = excluded.active_session, "
        + "jackpot_count = excluded.jackpot_count, last_play_date = excluded.last_play_date, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, gameType);
      stmt.setInt(3, state.playCount());
      stmt.setInt(4, state.currentValue());
      stmt.setInt(5, state.bestScore());
      stmt.setInt(6, state.activeSession() ? 1 : 0);
      stmt.setInt(7, state.jackpotCount());
      stmt.setString(8, state.lastPlayDate());
      stmt.setLong(9, state.updatedAt());
      stmt.executeUpdate();
    }
  }
}
