// 【模块职责】管理组队、小游戏与排名的普通查询及已报名活动。
// 【上游入口与下游输出】自有社交分发器调用；玩法服务和 SQLite 保持原入口。
// 【线程模型与不变量】队伍状态按实际角色索引，查询和活动回执仍互相独立。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查创建队伍和重查状态；不得增加权限、奖励或跨队信息。

package org.jfzr.feature;

import static org.jfzr.feature.P12SocialService.PartyRosterState;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import static org.jfzr.feature.P12SocialService.OP_PARTY_CREATE;

public final class PartyAndRankActivity {
  public record ActivityRankEntry(
      int rank, int characterId, String actorName, long score, long updatedAt) {}

  private static final ConcurrentHashMap<Integer, PartyRosterState> PARTY_ROSTERS =
      new ConcurrentHashMap<>();

  private PartyAndRankActivity() {}

  static PartyRosterState currentPartyRoster(int characterId) {
    return PARTY_ROSTERS.get(characterId);
  }

  public static ActivityRankEntry addActivityScore(
      P12WaveStateDao stateDao,
      String activityId,
      int characterId,
      String actorName,
      long scoreDelta) {
    if (stateDao == null
        || activityId == null
        || activityId.isBlank()
        || characterId <= 0
        || scoreDelta <= 0) {
      throw new BusinessRejectionException("invalid_activity_score");
    }
    String normalizedActivity = activityId.trim();
    String safeName = actorName == null ? "" : actorName.trim();
    return stateDao.runAtomic(
        true,
        conn -> {
          ensureActivityRankSchema(conn);
          long existing = loadActivityScore(conn, normalizedActivity, characterId);
          if (Long.MAX_VALUE - existing < scoreDelta) {
            throw new BusinessRejectionException("activity_score_overflow");
          }
          long nextScore = existing + scoreDelta;
          long now = Instant.now().toEpochMilli();
          upsertActivityScore(conn, normalizedActivity, characterId, safeName, nextScore, now);
          return loadMyActivityRank(conn, normalizedActivity, characterId);
        });
  }

  public static List<ActivityRankEntry> topActivityRanks(
      P12WaveStateDao stateDao, String activityId, int limit) {
    if (stateDao == null || activityId == null || activityId.isBlank() || limit <= 0) {
      return List.of();
    }
    int safeLimit = Math.min(200, limit);
    String normalizedActivity = activityId.trim();
    return runReadOnly(
        stateDao,
        List.of(),
        conn -> {
          if (!tableExists(conn, "p12_activity_rank")) {
            return List.of();
          }
          List<ActivityRankEntry> out = new ArrayList<>();
          String sql =
              "SELECT character_id,actor_name,score,updated_at FROM p12_activity_rank "
                  + "WHERE activity_id=? ORDER BY score DESC, updated_at ASC, character_id ASC LIMIT ?";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, normalizedActivity);
            ps.setInt(2, safeLimit);
            try (ResultSet rs = ps.executeQuery()) {
              int rank = 1;
              while (rs.next()) {
                out.add(
                    new ActivityRankEntry(
                        rank++,
                        rs.getInt(1),
                        rs.getString(2),
                        rs.getLong(3),
                        rs.getLong(4)));
              }
            }
          }
          return List.copyOf(out);
        });
  }

  public static ActivityRankEntry queryMyActivityRank(
      P12WaveStateDao stateDao, String activityId, int characterId) {
    if (stateDao == null || activityId == null || activityId.isBlank() || characterId <= 0) {
      return null;
    }
    String normalizedActivity = activityId.trim();
    return runReadOnly(
        stateDao,
        null,
        conn -> {
          if (!tableExists(conn, "p12_activity_rank")) {
            return null;
          }
          return loadMyActivityRank(conn, normalizedActivity, characterId);
        });
  }

  private static <T> T runReadOnly(
      P12WaveStateDao stateDao, T emptyResult, P12WaveStateDao.SqlWriteWork<T> work) {
    if (stateDao.database() == null) {
      return emptyResult;
    }
    if (stateDao.usesBatchEngine()) {
      if (!activityRankTableExists(stateDao)) {
        return emptyResult;
      }
      return stateDao.runRead(work);
    }
    try (Connection conn = stateDao.database().open()) {
      return work.execute(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Activity rank read failed", failure);
    }
  }

  private static boolean activityRankTableExists(P12WaveStateDao stateDao) {
    try (Connection conn = stateDao.database().open()) {
      return tableExists(conn, "p12_activity_rank");
    } catch (SQLException failure) {
      throw new IllegalStateException("Activity rank read failed", failure);
    }
  }

  private static void ensureActivityRankSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_activity_rank (
            activity_id TEXT NOT NULL,
            character_id INTEGER NOT NULL,
            actor_name TEXT NOT NULL DEFAULT '',
            score INTEGER NOT NULL DEFAULT 0 CHECK(score >= 0),
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (activity_id, character_id)
          )
          """);
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static long loadActivityScore(
      Connection conn, String activityId, int characterId) throws SQLException {
    String sql = "SELECT score FROM p12_activity_rank WHERE activity_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, activityId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void upsertActivityScore(
      Connection conn,
      String activityId,
      int characterId,
      String actorName,
      long score,
      long updatedAt)
      throws SQLException {
    String sql =
        "INSERT INTO p12_activity_rank(activity_id,character_id,actor_name,score,updated_at) "
            + "VALUES(?,?,?,?,?) ON CONFLICT(activity_id,character_id) DO UPDATE SET "
            + "actor_name=CASE WHEN excluded.actor_name<>'' THEN excluded.actor_name ELSE p12_activity_rank.actor_name END,"
            + "score=excluded.score, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, activityId);
      ps.setInt(2, characterId);
      ps.setString(3, actorName);
      ps.setLong(4, score);
      ps.setLong(5, updatedAt);
      ps.executeUpdate();
    }
  }

  private static ActivityRankEntry loadMyActivityRank(
      Connection conn, String activityId, int characterId) throws SQLException {
    String selfSql =
        "SELECT actor_name,score,updated_at FROM p12_activity_rank "
            + "WHERE activity_id=? AND character_id=?";
    String name;
    long score;
    long updatedAt;
    try (PreparedStatement ps = conn.prepareStatement(selfSql)) {
      ps.setString(1, activityId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        name = rs.getString(1);
        score = rs.getLong(2);
        updatedAt = rs.getLong(3);
      }
    }
    String rankSql =
        "SELECT COUNT(*) + 1 FROM p12_activity_rank WHERE activity_id=? AND ("
            + "score > ? OR (score = ? AND (updated_at < ? OR (updated_at = ? AND character_id < ?))))";
    try (PreparedStatement ps = conn.prepareStatement(rankSql)) {
      ps.setString(1, activityId);
      ps.setLong(2, score);
      ps.setLong(3, score);
      ps.setLong(4, updatedAt);
      ps.setLong(5, updatedAt);
      ps.setInt(6, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = rs.next() ? rs.getInt(1) : 1;
        return new ActivityRankEntry(rank, characterId, name, score, updatedAt);
      }
    }
  }

  static void handlePartyAndRaid(P12WaveStateDao stateDao, int characterId,
      Session clientSession, String systemName, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("RaidSystem".equals(systemName) && org.jfzr.pvp.RaidInstanceService.supports(opcode)) {
      org.jfzr.pvp.RaidInstanceService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("PartyMiniGameSystem".equals(systemName)
        && org.jfzr.pvp.PartyMiniGameService.supports(opcode)) {
      org.jfzr.pvp.PartyMiniGameService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    String account = clientSession.account() == null ? "Player" : clientSession.account();
    PartyRosterState prev = PARTY_ROSTERS.get(characterId);
    int prevScore = prev == null ? 0 : prev.minigameScore();
    String partyId = prev == null ? "party-" + characterId : prev.partyId();
    String state = systemName + ":" + Integer.toHexString(opcode).toUpperCase();
    PartyRosterState roster =
        new PartyRosterState(partyId, characterId, systemName, prevScore, state);
    stateDao.upsertPartyRoster(partyId, characterId, account, systemName, prevScore, state);
    if (opcode == OP_PARTY_CREATE) {
      stateDao.putPreference(characterId, "party_state", state);
    }
    PARTY_ROSTERS.put(characterId, roster);
  }

  static void handleRank(P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (org.jfzr.pvp.RankingPersistenceService.supports(packet.opcode())) {
      org.jfzr.pvp.RankingPersistenceService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    overrides.put("TotalCount", 0L);
    overrides.put("TotalRankCount", 0L);
    overrides.put("ListCount", 0L);
  }
}
