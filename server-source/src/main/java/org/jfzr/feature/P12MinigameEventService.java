/* 【模块职责】管理纸飞机、按键连打与盖楼三类活动小游戏的独立状态机、消耗校验与奖励发放。
 * 【上游入口与下游输出】P12EventSessionService 委派 0x12BB/0x4B53/0x9734/0xA3D1；读写 p12_minigame_state 与权益表。
 * 【线程模型与不变量】建表 DDL 在独立幂等 ensureSchema 提交，严禁混入可回滚业务事务；三玩法主键隔离且最高分单调不减。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改协议字段或阈值后运行 P12MinigameEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.social.community.SocialBody;

public final class P12MinigameEventService {
  public static final String GAME_PAPER_AIRPLANE = "PAPER_AIRPLANE";
  public static final String GAME_KEYPUSH = "KEYPUSH";
  public static final String GAME_BUILDING = "BUILDING";

  public static final String TICKET_PAPER_AIRPLANE = "event_ticket:PAPER_AIRPLANE";
  public static final String TICKET_KEYPUSH = "event_ticket:KEYPUSH";
  public static final String TICKET_BUILDING = "event_ticket:BUILDING";

  public static final String REWARD_PAPER_AIRPLANE_NORMAL = "event_reward:PAPER_AIRPLANE_NORMAL";
  public static final String REWARD_PAPER_AIRPLANE_JACKPOT = "event_reward:PAPER_AIRPLANE_JACKPOT";
  public static final String REWARD_KEYPUSH_TIER_1 = "event_reward:KEYPUSH_TIER_1";
  public static final String REWARD_KEYPUSH_TIER_2 = "event_reward:KEYPUSH_TIER_2";
  public static final String REWARD_KEYPUSH_TIER_3 = "event_reward:KEYPUSH_TIER_3";
  public static final String REWARD_BUILDING_FLOOR = "event_reward:BUILDING_FLOOR";
  public static final String REWARD_BUILDING_MILESTONE = "event_reward:BUILDING_MILESTONE";

  public static final int PAPER_AIRPLANE_MIN_DISTANCE = 100;
  public static final int PAPER_AIRPLANE_MAX_DISTANCE = 1000;
  public static final int PAPER_AIRPLANE_JACKPOT_THRESHOLD = 900;
  public static final int MAX_KEYPUSH_SCORE = 100_000;
  public static final int KEYPUSH_TIER_2_THRESHOLD = 3_000;
  public static final int KEYPUSH_TIER_3_THRESHOLD = 8_000;
  public static final int MAX_BUILDING_STEP = 10;
  public static final int MAX_BUILDING_FLOOR = 1_000;
  public static final int BUILDING_MILESTONE_INTERVAL = 5;

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS p12_minigame_state ("
          + "character_id INTEGER NOT NULL,"
          + "game_type TEXT NOT NULL,"
          + "play_count INTEGER NOT NULL DEFAULT 0,"
          + "current_value INTEGER NOT NULL DEFAULT 0,"
          + "best_score INTEGER NOT NULL DEFAULT 0,"
          + "active_session INTEGER NOT NULL DEFAULT 0,"
          + "jackpot_count INTEGER NOT NULL DEFAULT 0,"
          + "last_play_date TEXT NOT NULL DEFAULT '',"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, game_type))";

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private P12MinigameEventService() {}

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

  public record MinigameState(
      int characterId,
      String gameType,
      int playCount,
      int currentValue,
      int bestScore,
      int activeSession,
      int jackpotCount,
      String lastPlayDate,
      long updatedAt) {}

  private record PaperAirplaneResult(int currentDistance, int maxDistance, boolean jackpot) {}

  public static void ensureSchema(P12WaveStateDao stateDao) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(stateDao.database(), ignored -> new SchemaGate());
    }
    gate.ensure(stateDao);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_TABLE_SQL);
    }
  }

  public static void handlePaperAirplane(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int requestParam = parseOptionalNonNegativeInt(packet.body(), "invalid paper airplane payload");
    ensureSchema(stateDao);
    String today = LocalDate.now().toString();
    long now = System.currentTimeMillis();
    PaperAirplaneResult outcome =
        stateDao.runAtomic(
            true,
            connection -> {
              consumeTicketIfProvisioned(connection, characterId, TICKET_PAPER_AIRPLANE, 1, now);
              MinigameState prev = loadRow(connection, characterId, GAME_PAPER_AIRPLANE);
              int nextPlays = prev == null ? 1 : prev.playCount() + 1;
              int distance = computePaperAirplaneDistance(characterId, nextPlays, requestParam);
              int prevBest = prev == null ? 0 : prev.bestScore();
              int maxDistance = Math.max(prevBest, distance);
              boolean jackpot = distance >= PAPER_AIRPLANE_JACKPOT_THRESHOLD;
              int prevJackpots = prev == null ? 0 : prev.jackpotCount();
              int nextJackpots = jackpot ? prevJackpots + 1 : prevJackpots;
              upsertRow(
                  connection,
                  characterId,
                  GAME_PAPER_AIRPLANE,
                  nextPlays,
                  distance,
                  maxDistance,
                  0,
                  nextJackpots,
                  today,
                  now);
              String rewardKey =
                  jackpot ? REWARD_PAPER_AIRPLANE_JACKPOT : REWARD_PAPER_AIRPLANE_NORMAL;
              grantReward(connection, characterId, rewardKey, 1, now);
              return new PaperAirplaneResult(distance, maxDistance, jackpot);
            });
    overrides.put("CurrentDistance", outcome.currentDistance());
    overrides.put("MaxDistance", outcome.maxDistance());
    overrides.put("IsJackpot", outcome.jackpot());
  }

  public static void handleKeypushStart(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    parseOptionalNonNegativeInt(packet.body(), "invalid keypush start payload");
    ensureSchema(stateDao);
    String today = LocalDate.now().toString();
    long now = System.currentTimeMillis();
    int playCount =
        stateDao.runAtomic(
            true,
            connection -> {
              consumeTicketIfProvisioned(connection, characterId, TICKET_KEYPUSH, 1, now);
              MinigameState prev = loadRow(connection, characterId, GAME_KEYPUSH);
              int nextPlays = prev == null ? 1 : prev.playCount() + 1;
              int currentVal = prev == null ? 0 : prev.currentValue();
              int bestScore = prev == null ? 0 : prev.bestScore();
              int jackpots = prev == null ? 0 : prev.jackpotCount();
              upsertRow(
                  connection,
                  characterId,
                  GAME_KEYPUSH,
                  nextPlays,
                  currentVal,
                  bestScore,
                  1,
                  jackpots,
                  today,
                  now);
              return nextPlays;
            });
    overrides.put("PlayCount", playCount);
  }

  public static void handleKeypushReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int score = parseKeypushScore(packet.body());
    ensureSchema(stateDao);
    long now = System.currentTimeMillis();
    int highestScore =
        stateDao.runAtomic(
            true,
            connection -> {
              MinigameState prev = loadRow(connection, characterId, GAME_KEYPUSH);
              SocialBody.require(prev != null && prev.activeSession() == 1, "no active keypush");
              int nextBest = Math.max(prev.bestScore(), score);
              closeKeypushSession(connection, characterId, score, nextBest, now);
              grantReward(connection, characterId, resolveKeypushRewardKey(score), 1, now);
              return nextBest;
            });
    overrides.put("HighestScore", highestScore);
  }

  public static void handleBuilding(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int steps = parseBuildingSteps(packet.body());
    ensureSchema(stateDao);
    String today = LocalDate.now().toString();
    long now = System.currentTimeMillis();
    int floorCount =
        stateDao.runAtomic(
            true,
            connection -> {
              consumeTicketIfProvisioned(connection, characterId, TICKET_BUILDING, steps, now);
              MinigameState prev = loadRow(connection, characterId, GAME_BUILDING);
              int prevFloor = prev == null ? 0 : prev.currentValue();
              int nextFloor = prevFloor + steps;
              SocialBody.require(nextFloor <= MAX_BUILDING_FLOOR, "building floor cap reached");
              int nextPlays = prev == null ? 1 : prev.playCount() + 1;
              int nextBest = Math.max(prev == null ? 0 : prev.bestScore(), nextFloor);
              int milestones =
                  (nextFloor / BUILDING_MILESTONE_INTERVAL)
                      - (prevFloor / BUILDING_MILESTONE_INTERVAL);
              int nextJackpots = (prev == null ? 0 : prev.jackpotCount()) + milestones;
              upsertRow(
                  connection,
                  characterId,
                  GAME_BUILDING,
                  nextPlays,
                  nextFloor,
                  nextBest,
                  0,
                  nextJackpots,
                  today,
                  now);
              grantReward(connection, characterId, REWARD_BUILDING_FLOOR, steps, now);
              if (milestones > 0) {
                grantReward(connection, characterId, REWARD_BUILDING_MILESTONE, milestones, now);
              }
              return nextBest;
            });
    overrides.put("BuildingFloorCount", floorCount);
  }

  public static MinigameState loadState(
      P12WaveStateDao stateDao, int characterId, String gameType) {
    ensureSchema(stateDao);
    try (Connection connection = stateDao.database().open()) {
      return loadRow(connection, characterId, gameType);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load minigame state", failure);
    }
  }

  private static int parseOptionalNonNegativeInt(byte[] body, String reason) {
    if (body == null || body.length == 0) {
      return 0;
    }
    SocialBody.require(body.length == 4, reason);
    int value = P12WireDecoders.readIntAt(body, 0);
    SocialBody.require(value >= 0, reason);
    return value;
  }

  private static int parseKeypushScore(byte[] body) {
    SocialBody.require(body != null && body.length == 4, "missing keypush score");
    int score = P12WireDecoders.readIntAt(body, 0);
    SocialBody.require(score > 0 && score <= MAX_KEYPUSH_SCORE, "keypush score out of range");
    return score;
  }

  private static int parseBuildingSteps(byte[] body) {
    if (body == null || body.length == 0) {
      return 1;
    }
    SocialBody.require(body.length == 4, "invalid building payload");
    int steps = P12WireDecoders.readIntAt(body, 0);
    SocialBody.require(steps >= 1 && steps <= MAX_BUILDING_STEP, "building steps out of range");
    return steps;
  }

  private static int computePaperAirplaneDistance(int characterId, int playCount, int param) {
    long seed = (characterId * 0x9E3779B97F4A7C15L) ^ (playCount * 0xBF58476D1CE4E5B9L) ^ param;
    seed = (seed ^ (seed >>> 30)) * 0xBF58476D1CE4E5B9L;
    seed = (seed ^ (seed >>> 27)) * 0x94D049BB133111EBL;
    seed = seed ^ (seed >>> 31);
    int span = PAPER_AIRPLANE_MAX_DISTANCE - PAPER_AIRPLANE_MIN_DISTANCE + 1;
    return PAPER_AIRPLANE_MIN_DISTANCE + Math.floorMod((int) seed, span);
  }

  private static String resolveKeypushRewardKey(int score) {
    if (score >= KEYPUSH_TIER_3_THRESHOLD) {
      return REWARD_KEYPUSH_TIER_3;
    }
    if (score >= KEYPUSH_TIER_2_THRESHOLD) {
      return REWARD_KEYPUSH_TIER_2;
    }
    return REWARD_KEYPUSH_TIER_1;
  }

  private static MinigameState loadRow(Connection connection, int characterId, String gameType)
      throws SQLException {
    String sql =
        "SELECT play_count, current_value, best_score, active_session, jackpot_count,"
            + " last_play_date, updated_at "
            + "FROM p12_minigame_state WHERE character_id = ? AND game_type = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, gameType);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new MinigameState(
            characterId,
            gameType,
            rows.getInt(1),
            rows.getInt(2),
            rows.getInt(3),
            rows.getInt(4),
            rows.getInt(5),
            rows.getString(6),
            rows.getLong(7));
      }
    }
  }

  private static void upsertRow(
      Connection connection,
      int characterId,
      String gameType,
      int playCount,
      int currentValue,
      int bestScore,
      int activeSession,
      int jackpotCount,
      String lastPlayDate,
      long updatedAt)
      throws SQLException {
    String sql =
        "INSERT INTO p12_minigame_state ("
            + "character_id, game_type, play_count, current_value, best_score,"
            + " active_session, jackpot_count, last_play_date, updated_at"
            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, game_type) DO UPDATE SET "
            + "play_count = excluded.play_count,"
            + "current_value = excluded.current_value,"
            + "best_score = MAX(best_score, excluded.best_score),"
            + "active_session = excluded.active_session,"
            + "jackpot_count = excluded.jackpot_count,"
            + "last_play_date = excluded.last_play_date,"
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, gameType);
      statement.setInt(3, playCount);
      statement.setInt(4, currentValue);
      statement.setInt(5, bestScore);
      statement.setInt(6, activeSession);
      statement.setInt(7, jackpotCount);
      statement.setString(8, lastPlayDate);
      statement.setLong(9, updatedAt);
      statement.executeUpdate();
    }
  }

  private static void closeKeypushSession(
      Connection connection, int characterId, int score, int bestScore, long updatedAt)
      throws SQLException {
    String sql =
        "UPDATE p12_minigame_state "
            + "SET current_value = ?, best_score = MAX(best_score, ?), "
            + "active_session = 0, updated_at = ? "
            + "WHERE character_id = ? AND game_type = ? AND active_session = 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, score);
      statement.setInt(2, bestScore);
      statement.setLong(3, updatedAt);
      statement.setInt(4, characterId);
      statement.setString(5, GAME_KEYPUSH);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("keypush session already settled");
      }
    }
  }

  private static void consumeTicketIfProvisioned(
      Connection connection, int characterId, String ticketKey, int cost, long updatedAt)
      throws SQLException {
    String querySql =
        "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?";
    Integer balance = null;
    try (PreparedStatement statement = connection.prepareStatement(querySql)) {
      statement.setInt(1, characterId);
      statement.setString(2, ticketKey);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          balance = rows.getInt(1);
        }
      }
    }
    if (balance == null) {
      return;
    }
    SocialBody.require(balance >= cost, "insufficient minigame ticket: " + ticketKey);
    String debitSql =
        "UPDATE p12_event_progress SET progress_value = progress_value - ?, updated_at = ? "
            + "WHERE character_id = ? AND event_key = ? AND progress_value >= ?";
    try (PreparedStatement statement = connection.prepareStatement(debitSql)) {
      statement.setInt(1, cost);
      statement.setLong(2, updatedAt);
      statement.setInt(3, characterId);
      statement.setString(4, ticketKey);
      statement.setInt(5, cost);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("minigame ticket debit conflict");
      }
    }
  }

  private static void grantReward(
      Connection connection, int characterId, String rewardKey, int count, long updatedAt)
      throws SQLException {
    String sql =
        "INSERT INTO p12_event_progress "
            + "(character_id, event_key, progress_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
            + "progress_value = progress_value + excluded.progress_value, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, rewardKey);
      statement.setInt(3, count);
      statement.setLong(4, updatedAt);
      statement.executeUpdate();
    }
  }
}
