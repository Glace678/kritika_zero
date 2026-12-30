// 【模块职责】组队、公会、竞技和好友状态的持久化。
// 【上游入口与下游输出】沿用 P12WaveStateDao 的公共方法和同一个事务通道，SQL 按业务集中。
// 【线程模型与不变量】每次调用归同一条连接；创建、更新和读回保留原始业务定义。
// 【安全修改指南】在隔离的真实 SQLite 上复查正常与回滚，不改角色数值及物品来源。
package org.jfzr.data.dao;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.jfzr.pvp.arena.PracticeRating;

final class WaveSocialState {
  private WaveSocialState() {}

  static void upsertPartyRoster(
      P12WaveStateDao storage,
      String partyId, int leaderId, String membersCsv, String mode, int minigameScore, String state) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_party_roster "
            + "(party_id, leader_id, members_csv, mode, minigame_score, state, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(party_id) DO UPDATE SET "
            + "leader_id = excluded.leader_id, members_csv = excluded.members_csv, "
            + "mode = excluded.mode, minigame_score = excluded.minigame_score, "
            + "state = excluded.state, updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setString(1, partyId);
            statement.setInt(2, leaderId);
            statement.setString(3, membersCsv);
            statement.setString(4, mode);
            statement.setInt(5, minigameScore);
            statement.setString(6, state);
            statement.setLong(7, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  static int[] loadPvpStats(P12WaveStateDao storage, int characterId) {
    String selectSql =
        "SELECT rating, wins, losses FROM p12_pvp_match WHERE character_id = ?";
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            try (ResultSet rows = statement.executeQuery()) {
              if (rows.next()) {
                return new int[] {rows.getInt(1), rows.getInt(2), rows.getInt(3)};
              }
            }
          }
          return new int[] {PracticeRating.START, 0, 0};
        });
  }

  static void upsertGuildCompetition(
      P12WaveStateDao storage,
      int characterId, String mode, int score, int stageCleared) {
    if (characterId <= 0 || mode == null || mode.isBlank() || score < 0 || stageCleared < 0) {
      return;
    }
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_guild_competition "
            + "(character_id, mode, score, stage_cleared, season_key, updated_at) "
            + "VALUES (?, ?, ?, ?, 'CURRENT', ?) "
            + "ON CONFLICT(character_id, mode, season_key) DO UPDATE SET "
            + "score = excluded.score, stage_cleared = excluded.stage_cleared, "
            + "updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, mode);
            statement.setInt(3, score);
            statement.setInt(4, stageCleared);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  static void setPvpRoomState(P12WaveStateDao storage, int characterId, String roomState) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_pvp_match (character_id, mode, rating, wins, losses, room_state, updated_at) "
            + "VALUES (?, 'ARENA', ?, 0, 0, ?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "room_state = excluded.room_state, updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setInt(2, PracticeRating.START);
            statement.setString(3, roomState);
            statement.setLong(4, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  static void upsertFriendRelation(
      P12WaveStateDao storage,
      int characterId, String targetName, String relationType, String memo) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_friend_relation "
            + "(character_id, target_name, relation_type, memo, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, relation_type, target_name) DO UPDATE SET "
            + "memo = excluded.memo, updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, targetName);
            statement.setString(3, relationType);
            statement.setString(4, memo);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  static void deleteFriendRelation(
      P12WaveStateDao storage, int characterId, String targetName, String relationType) {
    String deleteSql =
        "DELETE FROM p12_friend_relation "
            + "WHERE character_id = ? AND target_name = ? AND relation_type = ?";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(deleteSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, targetName);
            statement.setString(3, relationType);
            statement.executeUpdate();
          }
          return null;
        });
  }

  static Map<String, Set<String>> loadFriendRelations(P12WaveStateDao storage, int characterId) {
    String selectSql =
        "SELECT target_name, relation_type FROM p12_friend_relation "
            + "WHERE character_id = ? ORDER BY target_name, relation_type";
    return storage.runRead(
        connection -> {
          LinkedHashMap<String, Set<String>> relations = new LinkedHashMap<>();
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            try (ResultSet rows = statement.executeQuery()) {
              while (rows.next()) {
                relations
                    .computeIfAbsent(rows.getString(1), ignored -> new LinkedHashSet<>())
                    .add(rows.getString(2));
              }
            }
          }
          return relations;
        });
  }
}
