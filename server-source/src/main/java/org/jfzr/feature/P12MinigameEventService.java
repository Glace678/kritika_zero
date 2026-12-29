/* 【模块职责】独立管理纸飞机(0x12BB)、按键连打(0x4B53/0x9734)与盖楼(0xA3D1)的状态机与发奖。
 * 【上游入口与下游输出】P12EventSessionService 委派四条小游戏路由；写入 p12_minigame_state 及奖励账本。
 * 【线程模型与不变量】建表在独立幂等 ensureSchema 提交；单次请求在原子事务内完成消耗、更新与发奖，最高分单调不减。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更阈值、防作弊上限或事务逻辑后运行 P12MinigameEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.social.community.SocialBody;

/** Independent SQLite-backed state machines for Wave 5 Paper Airplane, Keypush, and Building. */
public final class P12MinigameEventService {
  public static final String GAME_PAPER_AIRPLANE = "PAPER_AIRPLANE";
  public static final String GAME_KEYPUSH = "KEYPUSH";
  public static final String GAME_BUILDING = "BUILDING";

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
  public static final int BUILDING_MAX_STEP = 5;
  public static final int BUILDING_MAX_FLOOR = 10_000;

  public static final long PAPER_AIRPLANE_GOLD_COST = 1_000L;
  public static final long KEYPUSH_GOLD_COST = 500L;
  public static final long BUILDING_GOLD_COST = 1_000L;

  private static final String SCHEMA_DDL =
      """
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
        PRIMARY KEY (character_id, game_type)
      )
      """;

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  public record MinigameState(
      int playCount,
      int currentValue,
      int bestScore,
      boolean activeSession,
      int jackpotCount,
      String lastPlayDate,
      long updatedAt) {}

  private record PaperAirplaneOutcome(int distance, int maxDistance, boolean jackpot) {}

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
        stateDao.runAtomic(
            true,
            connection -> {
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
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody.require(characterId > 0 && packet != null, "invalid paper airplane actor");
    int throwPower = parseOptionalInt(packet.body(), 0, PAPER_AIRPLANE_MAX_DISTANCE, "paper airplane");
    ensureSchemaCommitted(stateDao);
    String today = DailyGrants.businessDay().toString();
    long nowMillis = System.currentTimeMillis();
    PaperAirplaneOutcome outcome =
        stateDao.runAtomic(
            true,
            connection -> runPaperAirplaneTx(connection, characterId, throwPower, today, nowMillis));
    overrides.put("Result", 0);
    overrides.put("CurrentDistance", outcome.distance());
    overrides.put("MaxDistance", outcome.maxDistance());
    overrides.put("IsJackpot", outcome.jackpot());
  }

  public static void handleKeypushStart(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody.require(characterId > 0 && packet != null, "invalid keypush start actor");
    parseOptionalInt(packet.body(), 0, Integer.MAX_VALUE, "keypush start");
    ensureSchemaCommitted(stateDao);
    String today = DailyGrants.businessDay().toString();
    long nowMillis = System.currentTimeMillis();
    int playCount =
        stateDao.runAtomic(
            true, connection -> runKeypushStartTx(connection, characterId, today, nowMillis));
    overrides.put("Result", 0);
    overrides.put("PlayCount", playCount);
  }

  public static void handleKeypushReward(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody.require(characterId > 0 && packet != null, "invalid keypush reward actor");
    int score = parseExactInt(packet.body(), 0, KEYPUSH_MAX_SCORE, "keypush score");
    ensureSchemaCommitted(stateDao);
    long nowMillis = System.currentTimeMillis();
    int highestScore =
        stateDao.runAtomic(
            true, connection -> runKeypushRewardTx(connection, characterId, score, nowMillis));
    overrides.put("Result", 0);
    overrides.put("HighestScore", highestScore);
  }

  public static void handleBuilding(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody.require(characterId > 0 && packet != null, "invalid building actor");
    int rawStep = parseOptionalInt(packet.body(), 0, BUILDING_MAX_STEP, "building step");
    int step = rawStep == 0 ? 1 : rawStep;
    ensureSchemaCommitted(stateDao);
    String today = DailyGrants.businessDay().toString();
    long nowMillis = System.currentTimeMillis();
    int floorCount =
        stateDao.runAtomic(
            true, connection -> runBuildingTx(connection, characterId, step, today, nowMillis));
    overrides.put("Result", 0);
    overrides.put("BuildingFloorCount", floorCount);
  }

  public static MinigameState loadState(
      P12WaveStateDao stateDao, int characterId, String gameType) {
    ensureSchemaCommitted(stateDao);
    return stateDao.runAtomic(false, connection -> selectState(connection, characterId, gameType));
  }

  private static PaperAirplaneOutcome runPaperAirplaneTx(
      Connection connection, int characterId, int throwPower, String today, long nowMillis)
      throws SQLException {
    consumeEntryCost(connection, characterId, TICKET_PAPER_AIRPLANE, PAPER_AIRPLANE_GOLD_COST, nowMillis);
    MinigameState prev = selectState(connection, characterId, GAME_PAPER_AIRPLANE);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int distance = computeFlightDistance(characterId, nextPlayCount, throwPower);
    int prevBest = prev == null ? 0 : prev.bestScore();
    int bestDistance = Math.max(prevBest, distance);
    boolean jackpot = distance >= PAPER_AIRPLANE_JACKPOT_THRESHOLD;
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    int jackpotCount = jackpot ? Math.addExact(prevJackpots, 1) : prevJackpots;
    MinigameState next =
        new MinigameState(
            nextPlayCount, distance, bestDistance, false, jackpotCount, today, nowMillis);
    upsertState(connection, characterId, GAME_PAPER_AIRPLANE, next);
    String rewardKey = jackpot ? REWARD_PAPER_AIRPLANE_JACKPOT : REWARD_PAPER_AIRPLANE;
    long goldReward = jackpot ? 5_000L : 500L;
    int tokenReward = jackpot ? 5 : 1;
    grantReward(connection, characterId, rewardKey, goldReward, tokenReward, nowMillis);
    return new PaperAirplaneOutcome(distance, bestDistance, jackpot);
  }

  private static int runKeypushStartTx(
      Connection connection, int characterId, String today, long nowMillis) throws SQLException {
    MinigameState prev = selectState(connection, characterId, GAME_KEYPUSH);
    if (prev != null && prev.activeSession()) {
      throw new BusinessRejectionException("keypush session already active");
    }
    consumeEntryCost(connection, characterId, TICKET_KEYPUSH, KEYPUSH_GOLD_COST, nowMillis);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    MinigameState next =
        new MinigameState(
            nextPlayCount,
            prev == null ? 0 : prev.currentValue(),
            prev == null ? 0 : prev.bestScore(),
            true,
            prev == null ? 0 : prev.jackpotCount(),
            today,
            nowMillis);
    upsertState(connection, characterId, GAME_KEYPUSH, next);
    return nextPlayCount;
  }

  private static int runKeypushRewardTx(
      Connection connection, int characterId, int score, long nowMillis) throws SQLException {
    MinigameState prev = selectState(connection, characterId, GAME_KEYPUSH);
    if (prev == null || !prev.activeSession()) {
      throw new BusinessRejectionException("keypush session not active");
    }
    int bestScore = Math.max(prev.bestScore(), score);
    String settleSql =
        "UPDATE p12_minigame_state "
            + "SET current_value = ?, best_score = ?, active_session = 0, updated_at = ? "
            + "WHERE character_id = ? AND game_type = ? AND active_session = 1";
    try (PreparedStatement statement = connection.prepareStatement(settleSql)) {
      statement.setInt(1, score);
      statement.setInt(2, bestScore);
      statement.setLong(3, nowMillis);
      statement.setInt(4, characterId);
      statement.setString(5, GAME_KEYPUSH);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("keypush session already settled");
      }
    }
    long goldReward = Math.min(20_000L, 500L + (score / 100L) * 100L);
    int tokenReward = Math.max(1, Math.min(10, 1 + score / 2_000));
    grantReward(connection, characterId, REWARD_KEYPUSH, goldReward, tokenReward, nowMillis);
    return bestScore;
  }

  private static int runBuildingTx(
      Connection connection, int characterId, int step, String today, long nowMillis)
      throws SQLException {
    MinigameState prev = selectState(connection, characterId, GAME_BUILDING);
    int prevFloor = prev == null ? 0 : prev.currentValue();
    int nextFloor = Math.addExact(prevFloor, step);
    if (nextFloor > BUILDING_MAX_FLOOR) {
      throw new BusinessRejectionException("building floor cap reached");
    }
    long totalGoldCost = Math.multiplyExact(BUILDING_GOLD_COST, step);
    consumeEntryCost(connection, characterId, TICKET_BUILDING, totalGoldCost, nowMillis);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int bestFloor = Math.max(prev == null ? 0 : prev.bestScore(), nextFloor);
    MinigameState next =
        new MinigameState(
            nextPlayCount,
            nextFloor,
            bestFloor,
            false,
            prev == null ? 0 : prev.jackpotCount(),
            today,
            nowMillis);
    upsertState(connection, characterId, GAME_BUILDING, next);
    int tier = Math.min(10, 1 + nextFloor / 5);
    grantReward(connection, characterId, REWARD_BUILDING, 400L * tier, tier, nowMillis);
    return bestFloor;
  }

  private static int computeFlightDistance(int characterId, int playCount, int throwPower) {
    if (throwPower > 0) {
      return Math.max(PAPER_AIRPLANE_MIN_DISTANCE, Math.min(PAPER_AIRPLANE_MAX_DISTANCE, throwPower));
    }
    int spread = PAPER_AIRPLANE_MAX_DISTANCE - PAPER_AIRPLANE_MIN_DISTANCE + 1;
    int hash = Math.abs(characterId * 31 + playCount * 173);
    return PAPER_AIRPLANE_MIN_DISTANCE + (hash % spread);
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
      Connection connection, int characterId, String ticketKey, long goldCost, long nowMillis)
      throws SQLException {
    String consumeTicketSql =
        "UPDATE p12_event_progress "
            + "SET progress_value = progress_value - 1, updated_at = ? "
            + "WHERE character_id = ? AND event_key = ? AND progress_value >= 1";
    try (PreparedStatement statement = connection.prepareStatement(consumeTicketSql)) {
      statement.setLong(1, nowMillis);
      statement.setInt(2, characterId);
      statement.setString(3, ticketKey);
      if (statement.executeUpdate() == 1) {
        return;
      }
    }
    if (!TradeModels.tableExists(connection, "game_character")) {
      return;
    }
    String deductGoldSql = "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
    try (PreparedStatement statement = connection.prepareStatement(deductGoldSql)) {
      statement.setLong(1, goldCost);
      statement.setInt(2, characterId);
      statement.setLong(3, goldCost);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("insufficient minigame ticket or gold");
      }
    }
  }

  private static void grantReward(
      Connection connection,
      int characterId,
      String rewardKey,
      long goldReward,
      int tokenReward,
      long nowMillis)
      throws SQLException {
    String grantTokenSql =
        "INSERT INTO p12_event_progress "
            + "(character_id, event_key, progress_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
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
    if (!TradeModels.tableExists(connection, "game_character")) {
      return;
    }
    String creditGoldSql = "UPDATE game_character SET gold = gold + ? WHERE id = ?";
    try (PreparedStatement statement = connection.prepareStatement(creditGoldSql)) {
      statement.setLong(1, goldReward);
      statement.setInt(2, characterId);
      statement.executeUpdate();
    }
  }

  private static MinigameState selectState(
      Connection connection, int characterId, String gameType) throws SQLException {
    String sql =
        "SELECT play_count, current_value, best_score, active_session, jackpot_count, "
            + "last_play_date, updated_at "
            + "FROM p12_minigame_state WHERE character_id = ? AND game_type = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, gameType);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new MinigameState(
            rows.getInt(1),
            rows.getInt(2),
            rows.getInt(3),
            rows.getInt(4) == 1,
            rows.getInt(5),
            rows.getString(6),
            rows.getLong(7));
      }
    }
  }

  private static void upsertState(
      Connection connection, int characterId, String gameType, MinigameState state)
      throws SQLException {
    String sql =
        "INSERT INTO p12_minigame_state "
            + "(character_id, game_type, play_count, current_value, best_score, active_session, "
            + "jackpot_count, last_play_date, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, game_type) DO UPDATE SET "
            + "play_count = excluded.play_count, "
            + "current_value = excluded.current_value, "
            + "best_score = excluded.best_score, "
            + "active_session = excluded.active_session, "
            + "jackpot_count = excluded.jackpot_count, "
            + "last_play_date = excluded.last_play_date, "
            + "updated_at = excluded.updated_at";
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
      statement.executeUpdate();
    }
  }
}
