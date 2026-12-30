/* 【模块职责】独立管理纸飞机(0x12BB)、按键连打(0x4B53/0x9734)与盖楼(0xA3D1)的状态机与发奖。
 * 【上游入口与下游输出】P12EventSessionService 委派四条小游戏路由；写入 p12_minigame_state、每日限次表及钱包。
 * 【线程模型与不变量】建表在独立幂等 ensureSchema 提交；单次请求在原子事务内完成限次占坑、扣费、状态更新与防溢出 CAS 发奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更阈值、防作弊上限或事务逻辑后运行 P12MinigameEventRegression 与 Phase19ProgressionProof。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.social.community.SocialBody;

/** Independent SQLite-backed state machines for Wave 5 Paper Airplane, Keypush, and Building. */
public final class P12MinigameEventService {
  public static final String GAME_PAPER_AIRPLANE = "PAPER_AIRPLANE";
  public static final String GAME_KEYPUSH = "KEYPUSH";
  public static final String GAME_BUILDING = "BUILDING";

  public static final String EVENT_KEY_PAPER_AIRPLANE = "minigame:paper_airplane";
  public static final String EVENT_KEY_KEYPUSH = "minigame:keypush";
  public static final String EVENT_KEY_BUILDING = "minigame:building";

  public static final String TICKET_PAPER_AIRPLANE = "minigame_paper_airplane_ticket";
  public static final String TICKET_KEYPUSH = "minigame_keypush_ticket";
  public static final String TICKET_BUILDING = "minigame_building_ticket";

  public static final String REWARD_PAPER_AIRPLANE = "minigame_paper_airplane_reward";
  public static final String REWARD_PAPER_AIRPLANE_JACKPOT = "minigame_paper_airplane_jackpot";
  public static final String REWARD_KEYPUSH = "minigame_keypush_reward";
  public static final String REWARD_BUILDING = "minigame_building_reward";

  public static final int PAPER_AIRPLANE_MIN_DISTANCE = 50;
  public static final int PAPER_AIRPLANE_MAX_DISTANCE = 1000;
  public static final int PAPER_AIRPLANE_JACKPOT_THRESHOLD = 800;
  public static final int KEYPUSH_MAX_SCORE = 100_000;
  public static final long KEYPUSH_MIN_ELAPSED_MS = 1_000L;
  public static final long KEYPUSH_MAX_SCORE_PER_SECOND = 1_000L;
  public static final int BUILDING_MAX_STEP = 5;
  public static final int BUILDING_MAX_FLOOR = 10_000;

  public static final int PAPER_AIRPLANE_DAILY_LIMIT = 5;
  public static final int KEYPUSH_DAILY_LIMIT = 5;
  public static final int BUILDING_DAILY_LIMIT = 5;

  public static final long PAPER_AIRPLANE_GOLD_COST = 1_000L;
  public static final long PAPER_AIRPLANE_NORMAL_GOLD_REWARD = 400L;
  public static final long PAPER_AIRPLANE_MAX_GOLD_REWARD = 1_500L;
  public static final long KEYPUSH_GOLD_COST = 500L;
  public static final long KEYPUSH_MAX_GOLD_REWARD = 450L;
  public static final long BUILDING_GOLD_COST = 1_000L;
  public static final long BUILDING_MAX_GOLD_REWARD = 800L;

  private static final String SCHEMA_DDL = """
      CREATE TABLE IF NOT EXISTS p12_minigame_state (
        character_id INTEGER NOT NULL,
        game_type TEXT NOT NULL CHECK(game_type IN ('PAPER_AIRPLANE', 'KEYPUSH', 'BUILDING')),
        play_count INTEGER NOT NULL DEFAULT 0 CHECK(play_count >= 0),
        current_value INTEGER NOT NULL DEFAULT 0 CHECK(current_value >= 0),
        best_score INTEGER NOT NULL DEFAULT 0 CHECK(best_score >= 0),
        active_session INTEGER NOT NULL DEFAULT 0 CHECK(active_session IN (0, 1)),
        jackpot_count INTEGER NOT NULL DEFAULT 0 CHECK(jackpot_count >= 0),
        last_play_date TEXT NOT NULL DEFAULT '',
        updated_at INTEGER NOT NULL,
        challenge_nonce INTEGER NOT NULL DEFAULT 0,
        expires_at INTEGER NOT NULL DEFAULT 0,
        challenge_params TEXT NOT NULL DEFAULT '',
        PRIMARY KEY (character_id, game_type)
      )""";

  private static final String DAILY_PARTICIPATION_DDL = """
      CREATE TABLE IF NOT EXISTS p12_event_daily_participation(
        character_id INTEGER NOT NULL, event_key TEXT NOT NULL, business_day TEXT NOT NULL,
        play_count INTEGER NOT NULL DEFAULT 0 CHECK(play_count >= 0), updated_at INTEGER NOT NULL,
        PRIMARY KEY(character_id,event_key,business_day)
      ) WITHOUT ROWID""";

  private static final String DAILY_PARTICIPATION_UPSERT = """
      INSERT INTO p12_event_daily_participation(character_id,event_key,business_day,play_count,updated_at)
      VALUES(?,?,?,1,?)
      ON CONFLICT(character_id,event_key,business_day) DO UPDATE SET
        play_count=play_count+1, updated_at=excluded.updated_at
      WHERE play_count < ?""";

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  public record MinigameState(
      int playCount, int currentValue, int bestScore, boolean activeSession,
      int jackpotCount, String lastPlayDate, long updatedAt,
      long challengeNonce, long challengeExpiresAt, String challengeParams) {
    public MinigameState(
        int playCount, int currentValue, int bestScore, boolean activeSession,
        int jackpotCount, String lastPlayDate, long updatedAt) {
      this(playCount, currentValue, bestScore, activeSession, jackpotCount, lastPlayDate, updatedAt,
          0L, 0L, "");
    }
  }

  private record PaperAirplaneOutcome(int distance, int maxDistance, boolean jackpot) {}

  private record KeypushStartOutcome(int playCount, P12KeypushChallenge.ChallengeSpec challenge) {}

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao stateDao) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        stateDao.runAtomic(true, connection -> {
          ensureSchema(connection);
          return null;
        });
        committed = true;
      }
    }
  }

  private P12MinigameEventService() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
      statement.execute(DAILY_PARTICIPATION_DDL);
      P12KeypushChallenge.ensureColumns(statement);
    }
  }

  private static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(stateDao.database(), ignored -> new SchemaGate());
    }
    gate.ensure(stateDao);
  }

  public static void handlePaperAirplane(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handlePaperAirplane(stateDao, characterId, packet, overrides, System.currentTimeMillis());
  }

  static void handlePaperAirplane(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid paper airplane actor");
    parseOptionalInt(packet.body(), 0, PAPER_AIRPLANE_MAX_DISTANCE, "paper airplane");
    requireEventActive(stateDao, EVENT_KEY_PAPER_AIRPLANE, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    PaperAirplaneOutcome outcome = stateDao.runAtomic(
        true, connection -> runPaperAirplaneTx(connection, characterId, businessDay, nowMillis));
    overrides.put("Result", 0);
    overrides.put("CurrentDistance", outcome.distance());
    overrides.put("MaxDistance", outcome.maxDistance());
    overrides.put("IsJackpot", outcome.jackpot());
  }

  public static void handleKeypushStart(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleKeypushStart(stateDao, characterId, packet, overrides, System.currentTimeMillis());
  }

  static void handleKeypushStart(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid keypush start actor");
    parseOptionalInt(packet.body(), 0, Integer.MAX_VALUE, "keypush start");
    requireEventActive(stateDao, EVENT_KEY_KEYPUSH, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    KeypushStartOutcome outcome = stateDao.runAtomic(
        true, connection -> runKeypushStartTx(connection, characterId, businessDay, nowMillis));
    overrides.put("Result", 0);
    overrides.put("PlayCount", outcome.playCount());
    overrides.put("ChallengeSeed", outcome.challenge().nonce());
    overrides.put("ExpiresAt", outcome.challenge().expiresAt());
    overrides.put("SequenceLength", outcome.challenge().sequenceLength());
  }

  public static void handleKeypushReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleKeypushReward(stateDao, characterId, packet, overrides, System.currentTimeMillis());
  }

  static void handleKeypushReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid keypush reward actor");
    P12KeypushChallenge.Submission submission = P12KeypushChallenge.decodeSubmission(packet.body());
    requireEventActive(stateDao, EVENT_KEY_KEYPUSH, nowMillis);
    ensureSchemaCommitted(stateDao);
    int highestScore = stateDao.runAtomic(
        true,
        connection -> runKeypushRewardTx(connection, characterId, submission, nowMillis));
    overrides.put("Result", 0);
    overrides.put("HighestScore", highestScore);
  }

  public static void handleBuilding(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleBuilding(stateDao, characterId, packet, overrides, System.currentTimeMillis());
  }

  static void handleBuilding(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid building actor");
    int rawStep = parseOptionalInt(packet.body(), 0, BUILDING_MAX_STEP, "building step");
    int step = rawStep == 0 ? 1 : rawStep;
    requireEventActive(stateDao, EVENT_KEY_BUILDING, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    int floorCount = stateDao.runAtomic(
        true, connection -> runBuildingTx(connection, characterId, step, businessDay, nowMillis));
    overrides.put("Result", 0);
    overrides.put("BuildingFloorCount", floorCount);
  }

  public static MinigameState loadState(
      P12WaveStateDao stateDao, int characterId, String gameType) {
    ensureSchemaCommitted(stateDao);
    return stateDao.runAtomic(false, connection -> selectState(connection, characterId, gameType));
  }

  private static void requireEventActive(
      P12WaveStateDao stateDao, String eventKey, long nowMillis) {
    if (!P12EventConfigStore.isEventActive(stateDao, eventKey, nowMillis)) {
      throw new BusinessRejectionException("minigame event is not active: " + eventKey);
    }
  }

  private static PaperAirplaneOutcome runPaperAirplaneTx(
      Connection connection, int characterId, String businessDay, long nowMillis)
      throws SQLException {
    String effectiveDay = claimDailyQuota(
        connection, characterId, EVENT_KEY_PAPER_AIRPLANE, businessDay,
        PAPER_AIRPLANE_DAILY_LIMIT, nowMillis);
    consumeEntryCost(
        connection, characterId, TICKET_PAPER_AIRPLANE, 1, PAPER_AIRPLANE_GOLD_COST, nowMillis);
    MinigameState prev = selectState(connection, characterId, GAME_PAPER_AIRPLANE);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int distance = computeFlightDistance();
    int bestDistance = Math.max(prev == null ? 0 : prev.bestScore(), distance);
    boolean jackpot = distance >= PAPER_AIRPLANE_JACKPOT_THRESHOLD;
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    int jackpotCount = jackpot ? Math.addExact(prevJackpots, 1) : prevJackpots;
    MinigameState next = new MinigameState(
        nextPlayCount, distance, bestDistance, false, jackpotCount, effectiveDay, nowMillis);
    upsertState(connection, characterId, GAME_PAPER_AIRPLANE, next);
    String rewardKey = jackpot ? REWARD_PAPER_AIRPLANE_JACKPOT : REWARD_PAPER_AIRPLANE;
    long goldReward = jackpot ? PAPER_AIRPLANE_MAX_GOLD_REWARD : PAPER_AIRPLANE_NORMAL_GOLD_REWARD;
    int tokenReward = jackpot ? 3 : 1;
    grantReward(connection, characterId, rewardKey, goldReward, tokenReward, nowMillis);
    return new PaperAirplaneOutcome(distance, bestDistance, jackpot);
  }

  private static KeypushStartOutcome runKeypushStartTx(
      Connection connection, int characterId, String businessDay, long nowMillis)
      throws SQLException {
    MinigameState prev = selectState(connection, characterId, GAME_KEYPUSH);
    if (prev != null && prev.activeSession()
        && (prev.challengeExpiresAt() <= 0L || nowMillis <= prev.challengeExpiresAt())) {
      throw new BusinessRejectionException("keypush session already active");
    }
    String effectiveDay = claimDailyQuota(
        connection, characterId, EVENT_KEY_KEYPUSH, businessDay, KEYPUSH_DAILY_LIMIT, nowMillis);
    consumeEntryCost(connection, characterId, TICKET_KEYPUSH, 1, KEYPUSH_GOLD_COST, nowMillis);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int prevValue = prev == null ? 0 : prev.currentValue();
    int prevBest = prev == null ? 0 : prev.bestScore();
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    P12KeypushChallenge.ChallengeSpec challenge = P12KeypushChallenge.issue(nowMillis);
    MinigameState next = new MinigameState(
        nextPlayCount, prevValue, prevBest, true, prevJackpots, effectiveDay, nowMillis,
        challenge.nonce(), challenge.expiresAt(), challenge.params());
    upsertState(connection, characterId, GAME_KEYPUSH, next);
    return new KeypushStartOutcome(nextPlayCount, challenge);
  }

  private static int runKeypushRewardTx(
      Connection connection, int characterId, P12KeypushChallenge.Submission submission,
      long nowMillis)
      throws SQLException {
    MinigameState prev = selectState(connection, characterId, GAME_KEYPUSH);
    if (prev == null || !prev.activeSession()) {
      throw new BusinessRejectionException("keypush session not active");
    }
    long elapsedMs = nowMillis - prev.updatedAt();
    int score = P12KeypushChallenge.evaluateScore(
        prev.challengeNonce(),
        prev.challengeExpiresAt(),
        prev.challengeParams(),
        submission,
        elapsedMs,
        nowMillis);
    int bestScore = Math.max(prev.bestScore(), score);
    String settleSql = "UPDATE p12_minigame_state "
        + "SET current_value = ?, best_score = ?, active_session = 0, "
        + "challenge_nonce = 0, expires_at = 0, challenge_params = '', updated_at = ? "
        + "WHERE character_id = ? AND game_type = ? AND active_session = 1 AND challenge_nonce = ?";
    try (PreparedStatement statement = connection.prepareStatement(settleSql)) {
      statement.setInt(1, score);
      statement.setInt(2, bestScore);
      statement.setLong(3, nowMillis);
      statement.setInt(4, characterId);
      statement.setString(5, GAME_KEYPUSH);
      statement.setLong(6, prev.challengeNonce());
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("keypush session already settled");
      }
    }
    long goldReward = Math.min(KEYPUSH_MAX_GOLD_REWARD, 100L + (score / 500L) * 50L);
    int tokenReward = Math.max(1, Math.min(5, 1 + score / 2_000));
    grantReward(connection, characterId, REWARD_KEYPUSH, goldReward, tokenReward, nowMillis);
    return bestScore;
  }

  private static int runBuildingTx(
      Connection connection, int characterId, int step, String businessDay, long nowMillis)
      throws SQLException {
    String effectiveDay = claimDailyQuota(
        connection, characterId, EVENT_KEY_BUILDING, businessDay, BUILDING_DAILY_LIMIT, nowMillis);
    MinigameState prev = selectState(connection, characterId, GAME_BUILDING);
    int prevFloor = prev == null ? 0 : prev.currentValue();
    int nextFloor = Math.addExact(prevFloor, step);
    if (nextFloor > BUILDING_MAX_FLOOR) {
      throw new BusinessRejectionException("building floor cap reached");
    }
    long totalGoldCost = Math.multiplyExact(BUILDING_GOLD_COST, step);
    consumeEntryCost(connection, characterId, TICKET_BUILDING, step, totalGoldCost, nowMillis);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int bestFloor = Math.max(prev == null ? 0 : prev.bestScore(), nextFloor);
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    MinigameState next = new MinigameState(
        nextPlayCount, nextFloor, bestFloor, false, prevJackpots, effectiveDay, nowMillis);
    upsertState(connection, characterId, GAME_BUILDING, next);
    int tier = Math.min(10, 1 + nextFloor / 5);
    long goldReward = Math.min(BUILDING_MAX_GOLD_REWARD, 300L + 50L * tier);
    grantReward(connection, characterId, REWARD_BUILDING, goldReward, tier, nowMillis);
    return bestFloor;
  }

  private static int computeFlightDistance() {
    return ThreadLocalRandom.current()
        .nextInt(PAPER_AIRPLANE_MIN_DISTANCE, PAPER_AIRPLANE_MAX_DISTANCE + 1);
  }

  private static String resolveEffectiveDay(
      Connection connection, int characterId, String eventKey, String businessDay)
      throws SQLException {
    String sql = "SELECT MAX(business_day) FROM p12_event_daily_participation "
        + "WHERE character_id = ? AND event_key = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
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

  private static String claimDailyQuota(
      Connection connection, int characterId, String eventKey, String businessDay,
      int dailyLimit, long nowMillis) throws SQLException {
    String effectiveDay = resolveEffectiveDay(connection, characterId, eventKey, businessDay);
    try (PreparedStatement statement = connection.prepareStatement(DAILY_PARTICIPATION_UPSERT)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      statement.setString(3, effectiveDay);
      statement.setLong(4, nowMillis);
      statement.setInt(5, dailyLimit);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("daily minigame limit reached");
      }
    }
    return effectiveDay;
  }

  private static int parseOptionalInt(byte[] body, int min, int max, String label) {
    if (body == null || body.length == 0) {
      return 0;
    }
    return parseExactInt(body, min, max, label);
  }

  private static int parseExactInt(byte[] body, int min, int max, String label) {
    SocialBody.require(body != null && body.length == 4, "invalid " + label + " payload");
    int value = P12WireDecoders.readIntAt(body, 0);
    SocialBody.require(value >= min && value <= max, label + " out of range");
    return value;
  }

  private static void consumeEntryCost(
      Connection connection, int characterId, String ticketKey, int ticketCost, long goldCost,
      long nowMillis) throws SQLException {
    SocialBody.require(ticketCost >= 1, "invalid ticket cost");
    String consumeTicketSql = "UPDATE p12_event_progress "
        + "SET progress_value = progress_value - ?, updated_at = ? "
        + "WHERE character_id = ? AND event_key = ? AND progress_value >= ?";
    try (PreparedStatement statement = connection.prepareStatement(consumeTicketSql)) {
      statement.setInt(1, ticketCost);
      statement.setLong(2, nowMillis);
      statement.setInt(3, characterId);
      statement.setString(4, ticketKey);
      statement.setInt(5, ticketCost);
      if (statement.executeUpdate() == 1) {
        return;
      }
    }
    StockLedgerRows.adjustCharacterWallet(connection, characterId, -goldCost, 0L);
  }

  private static void grantReward(
      Connection connection, int characterId, String rewardKey,
      long goldReward, int tokenReward, long nowMillis) throws SQLException {
    String grantTokenSql = "INSERT INTO p12_event_progress "
        + "(character_id, event_key, progress_value, updated_at) VALUES (?, ?, ?, ?) "
        + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
        + "progress_value = progress_value + excluded.progress_value, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(grantTokenSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, rewardKey);
      statement.setInt(3, tokenReward);
      statement.setLong(4, nowMillis);
      statement.executeUpdate();
    }
    StockLedgerRows.adjustCharacterWallet(connection, characterId, goldReward, 0L);
  }

  private static MinigameState selectState(
      Connection connection, int characterId, String gameType) throws SQLException {
    String sql = "SELECT play_count, current_value, best_score, active_session, jackpot_count, "
        + "last_play_date, updated_at, challenge_nonce, expires_at, challenge_params "
        + "FROM p12_minigame_state WHERE character_id = ? AND game_type = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, gameType);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new MinigameState(
            rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4) == 1,
            rows.getInt(5), rows.getString(6), rows.getLong(7),
            rows.getLong(8), rows.getLong(9), rows.getString(10));
      }
    }
  }

  private static void upsertState(
      Connection connection, int characterId, String gameType, MinigameState state)
      throws SQLException {
    String sql = "INSERT INTO p12_minigame_state "
        + "(character_id, game_type, play_count, current_value, best_score, active_session, "
        + "jackpot_count, last_play_date, updated_at, challenge_nonce, expires_at, challenge_params) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
        + "ON CONFLICT(character_id, game_type) DO UPDATE SET "
        + "play_count = excluded.play_count, current_value = excluded.current_value, "
        + "best_score = excluded.best_score, active_session = excluded.active_session, "
        + "jackpot_count = excluded.jackpot_count, last_play_date = excluded.last_play_date, "
        + "updated_at = excluded.updated_at, challenge_nonce = excluded.challenge_nonce, "
        + "expires_at = excluded.expires_at, challenge_params = excluded.challenge_params";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, gameType);
      statement.setInt(3, state.playCount());
      statement.setInt(4, state.currentValue());
      statement.setInt(5, state.bestScore());
      statement.setInt(6, state.activeSession() ? 1 : 0);
      statement.setInt(7, state.jackpotCount());
      statement.setString(8, state.lastPlayDate());
      statement.setLong(9, state.updatedAt());
      statement.setLong(10, state.challengeNonce());
      statement.setLong(11, state.challengeExpiresAt());
      statement.setString(12, state.challengeParams());
      statement.executeUpdate();
    }
  }
}
