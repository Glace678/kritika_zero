/* 【模块职责】提供好友、好友申请、黑名单、挚友快照与在线通知目标的纯只读 SQL 投影。
 * 【上游入口与下游输出】FriendLedger 委托本类读取 p12_friend_relation、game_character、account 与 ClassInfo。
 * 【线程模型与不变量】所有方法均无写副作用，调用方须在只读或事务连接内传入；不虚构任何不存在的表或记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整只读列表或通知目标 SQL 后运行 FriendReadPushAndBestFriendRegression。
 */

package org.jfzr.social.community;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class FriendQueries {
  private FriendQueries() {}

  public record FriendRecord(
      int characterId,
      long accountId,
      String characterName,
      String className,
      int level,
      String memo,
      long updatedAt) {}

  public record FriendApplyRecord(
      long oidApply,
      long accountId,
      int characterId,
      String characterName,
      String className,
      int level,
      long updatedAt) {}

  public record BlockingRecord(
      long oidBlock,
      int characterId,
      String characterName,
      String className,
      int level,
      String memo,
      long updatedAt) {}

  public record BestFriendSnapshot(
      long targetAccountId,
      String targetAccountLogin,
      int acceptType,
      int giftCount,
      String memo,
      long updatedAt) {}

  public record OnlineNotifyTargets(
      List<Integer> friendCharacterIds, List<Long> bestFriendAccountIds) {}

  public record RelationMeta(String memo, long updatedAt) {}

  public record CharacterRankSnapshot(long rankValue1, long rankValue2, long updatedAtMillis) {
    public static final CharacterRankSnapshot EMPTY = new CharacterRankSnapshot(0L, 0L, 0L);
  }

  public record FriendPresentState(
      long oidPresentSend, long presentSendAtMillis, long oidPresentReceive) {
    public static final FriendPresentState EMPTY = new FriendPresentState(0L, 0L, 0L);
  }

  public static List<FriendRecord> listFriends(Connection connection, int characterId)
      throws SQLException {
    String classExpr = CommunityIdentity.classNameExpression(connection, "target");
    String sql = "SELECT target.id, target.account_id, target.name, " + classExpr
        + ", target.level, COALESCE(me.memo, ''), me.updated_at "
        + "FROM game_character actor "
        + "JOIN p12_friend_relation me ON me.character_id=actor.id AND me.relation_type='FRIEND' "
        + "JOIN game_character target ON target.name=me.target_name AND target.delete_at IS NULL "
        + "JOIN p12_friend_relation peer ON peer.character_id=target.id "
        + "  AND peer.target_name=actor.name AND peer.relation_type='FRIEND' "
        + "WHERE actor.id=? AND actor.delete_at IS NULL "
        + "ORDER BY target.id ASC";
    List<FriendRecord> results = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          results.add(new FriendRecord(
              rows.getInt(1),
              rows.getLong(2),
              rows.getString(3),
              rows.getString(4),
              rows.getInt(5),
              rows.getString(6),
              rows.getLong(7)));
        }
      }
    }
    return List.copyOf(results);
  }

  public static List<FriendApplyRecord> listIncomingFriendApplies(
      Connection connection, String actorName) throws SQLException {
    String classExpr = CommunityIdentity.classNameExpression(connection, "sender");
    String sql = "SELECT peer.rowid, sender.account_id, sender.id, sender.name, " + classExpr
        + ", sender.level, peer.updated_at "
        + "FROM p12_friend_relation peer "
        + "JOIN game_character sender ON sender.id=peer.character_id AND sender.delete_at IS NULL "
        + "JOIN game_character actor ON actor.name=? AND actor.delete_at IS NULL "
        + "WHERE peer.target_name=actor.name AND peer.relation_type='FRIEND' "
        + "  AND NOT EXISTS ("
        + "    SELECT 1 FROM p12_friend_relation own "
        + "    WHERE own.character_id=actor.id AND own.target_name=sender.name"
        + "      AND own.relation_type='FRIEND'"
        + "  ) "
        + "ORDER BY peer.updated_at DESC, peer.rowid DESC";
    return queryApplies(connection, sql, actorName);
  }

  public static List<FriendApplyRecord> listOutgoingFriendApplies(
      Connection connection, int characterId, String actorName) throws SQLException {
    String classExpr = CommunityIdentity.classNameExpression(connection, "target");
    String sql = "SELECT own.rowid, target.account_id, target.id, target.name, " + classExpr
        + ", target.level, own.updated_at "
        + "FROM p12_friend_relation own "
        + "JOIN game_character target ON target.name=own.target_name AND target.delete_at IS NULL "
        + "WHERE own.character_id=? AND own.relation_type='FRIEND' "
        + "  AND NOT EXISTS ("
        + "    SELECT 1 FROM p12_friend_relation peer "
        + "    WHERE peer.character_id=target.id AND peer.target_name=?"
        + "      AND peer.relation_type='FRIEND'"
        + "  ) "
        + "ORDER BY own.updated_at DESC, own.rowid DESC";
    List<FriendApplyRecord> results = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, actorName);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          results.add(readApplyRow(rows));
        }
      }
    }
    return List.copyOf(results);
  }

  public static List<BlockingRecord> listBlocking(Connection connection, int characterId)
      throws SQLException {
    String classExpr = CommunityIdentity.classNameExpression(connection, "target");
    String sql = "SELECT rel.rowid, target.id, target.name, " + classExpr
        + ", target.level, COALESCE(rel.memo, ''), rel.updated_at "
        + "FROM p12_friend_relation rel "
        + "JOIN game_character target ON target.name=rel.target_name AND target.delete_at IS NULL "
        + "WHERE rel.character_id=? AND rel.relation_type='BLOCKED' "
        + "ORDER BY rel.updated_at DESC, rel.rowid DESC";
    List<BlockingRecord> results = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          results.add(new BlockingRecord(
              rows.getLong(1),
              rows.getInt(2),
              rows.getString(3),
              rows.getString(4),
              rows.getInt(5),
              rows.getString(6),
              rows.getLong(7)));
        }
      }
    }
    return List.copyOf(results);
  }

  public static Optional<BestFriendSnapshot> findBestFriendSnapshot(
      Connection connection, long accountId) throws SQLException {
    boolean isolated = CommunityIdentity.hasTables(connection, "p12_best_friend_relation");
    String sql = isolated
        ? """
            SELECT peerAcct.id, peerAcct.login, rel.character_id, COALESCE(rel.memo, ''), rel.updated_at,
                   EXISTS (
                     SELECT 1 FROM p12_best_friend_relation peerRel
                     JOIN game_character peerCh ON peerCh.id=peerRel.character_id AND peerCh.delete_at IS NULL
                     WHERE peerCh.account_id=peerAcct.id AND peerRel.target_login=myAcct.login
                   ) AS is_mutual
            FROM p12_best_friend_relation rel
            JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
            JOIN account myAcct ON myAcct.id=ch.account_id
            JOIN account peerAcct ON peerAcct.login=rel.target_login AND peerAcct.banned=0
            WHERE ch.account_id=?
            ORDER BY rel.character_id ASC
            LIMIT 1
            """
        : """
            SELECT peerAcct.id, peerAcct.login, rel.character_id, COALESCE(rel.memo, ''), rel.updated_at,
                   EXISTS (
                     SELECT 1 FROM p12_friend_relation peerRel
                     JOIN game_character peerCh ON peerCh.id=peerRel.character_id AND peerCh.delete_at IS NULL
                     WHERE peerCh.account_id=peerAcct.id AND peerRel.target_name=myAcct.login
                       AND peerRel.relation_type='BEST_FRIEND'
                   ) AS is_mutual
            FROM p12_friend_relation rel
            JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
            JOIN account myAcct ON myAcct.id=ch.account_id
            JOIN account peerAcct ON peerAcct.login=rel.target_name AND peerAcct.banned=0
            WHERE ch.account_id=? AND rel.relation_type='BEST_FRIEND'
            ORDER BY rel.character_id ASC
            LIMIT 1
            """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        long peerAccountId = rows.getLong(1);
        String peerLogin = rows.getString(2);
        int anchorCharId = rows.getInt(3);
        String memo = rows.getString(4);
        long updatedAt = rows.getLong(5);
        int acceptType = rows.getInt(6) == 1 ? 2 : 1;
        int giftCount = readBestGiftCount(connection, anchorCharId);
        return Optional.of(new BestFriendSnapshot(
            peerAccountId, peerLogin, acceptType, giftCount, memo, updatedAt));
      }
    }
  }

  public static OnlineNotifyTargets listOnlineNotifyTargets(
      Connection connection, int characterId, long accountId) throws SQLException {
    List<Integer> friendIds = new ArrayList<>();
    for (FriendRecord friend : listFriends(connection, characterId)) {
      friendIds.add(friend.characterId());
    }
    List<Long> bestAccounts = new ArrayList<>();
    Optional<BestFriendSnapshot> best = findBestFriendSnapshot(connection, accountId);
    if (best.isPresent() && best.get().acceptType() == 2) {
      bestAccounts.add(best.get().targetAccountId());
    }
    return new OnlineNotifyTargets(List.copyOf(friendIds), List.copyOf(bestAccounts));
  }

  public static Optional<RelationMeta> findRelationMeta(
      Connection connection, int characterId, String targetName, String kind) throws SQLException {
    if (FriendLedger.BEST.equals(kind)
        && CommunityIdentity.hasTables(connection, "p12_best_friend_relation")) {
      String bestSql = """
          SELECT COALESCE(rel.memo, ''), rel.updated_at
          FROM p12_best_friend_relation rel
          JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
          JOIN game_character actor ON actor.id=? AND actor.delete_at IS NULL
          WHERE ch.account_id=actor.account_id AND rel.target_login=?
          ORDER BY rel.character_id ASC LIMIT 1
          """;
      try (PreparedStatement statement = connection.prepareStatement(bestSql)) {
        statement.setInt(1, characterId);
        statement.setString(2, targetName);
        try (ResultSet rows = statement.executeQuery()) {
          if (!rows.next()) {
            return Optional.empty();
          }
          return Optional.of(new RelationMeta(rows.getString(1), rows.getLong(2)));
        }
      }
    }
    String sql = """
        SELECT COALESCE(memo, ''), updated_at FROM p12_friend_relation
        WHERE character_id=? AND target_name=? AND relation_type=? LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, targetName);
      statement.setString(3, kind);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        return Optional.of(new RelationMeta(rows.getString(1), rows.getLong(2)));
      }
    }
  }

  private static List<FriendApplyRecord> queryApplies(
      Connection connection, String sql, String param) throws SQLException {
    List<FriendApplyRecord> results = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, param);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          results.add(readApplyRow(rows));
        }
      }
    }
    return List.copyOf(results);
  }

  private static FriendApplyRecord readApplyRow(ResultSet rows) throws SQLException {
    return new FriendApplyRecord(
        rows.getLong(1),
        rows.getLong(2),
        rows.getInt(3),
        rows.getString(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getLong(7));
  }

  private static int readBestGiftCount(Connection connection, int anchorCharId) throws SQLException {
    if (!CommunityIdentity.hasTables(connection, "p12_event_progress")) {
      return 0;
    }
    String sql = """
        SELECT event_key, progress_value FROM p12_event_progress
        WHERE character_id=? AND event_key IN ('best_friend_gifts_acct', 'best_friend_gifts')
        """;
    int acctValue = -1;
    int legacyValue = 0;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, anchorCharId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          String key = rows.getString(1);
          int val = rows.getInt(2);
          if ("best_friend_gifts_acct".equals(key)) {
            acctValue = val;
          } else {
            legacyValue = val;
          }
        }
      }
    }
    return acctValue >= 0 ? acctValue : legacyValue;
  }

  public static CharacterRankSnapshot readCharacterRankSnapshot(
      Connection connection, int characterId) throws SQLException {
    if (characterId <= 0) {
      return CharacterRankSnapshot.EMPTY;
    }
    long rank1 = 0L;
    long rank2 = 0L;
    long updatedAt = 0L;
    if (CommunityIdentity.hasTables(connection, "rank_combat_power")) {
      String sql = "SELECT combat_power, updated_at FROM rank_combat_power WHERE character_id=? LIMIT 1";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            rank1 = Math.max(0L, rs.getLong(1));
            updatedAt = Math.max(updatedAt, rs.getLong(2));
          }
        }
      }
    }
    if (CommunityIdentity.hasTables(connection, "rank_dps_record")) {
      String sql = "SELECT COALESCE(MAX(dps), 0), COALESCE(MAX(updated_at), 0) "
          + "FROM rank_dps_record WHERE character_id=?";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            rank2 = Math.max(0L, rs.getLong(1));
            updatedAt = Math.max(updatedAt, rs.getLong(2));
          }
        }
      }
    }
    return new CharacterRankSnapshot(rank1, rank2, updatedAt);
  }

  public static Map<Integer, CharacterRankSnapshot> readCharacterRankSnapshots(
      Connection connection, List<FriendRecord> friends) throws SQLException {
    if (friends == null || friends.isEmpty()) {
      return Map.of();
    }
    Map<Integer, CharacterRankSnapshot> out = new HashMap<>();
    for (FriendRecord friend : friends) {
      out.put(friend.characterId(), readCharacterRankSnapshot(connection, friend.characterId()));
    }
    return out;
  }

  public static Map<Integer, FriendPresentState> readFriendPresentStates(
      Connection connection, int actorCharacterId, List<FriendRecord> friends) throws SQLException {
    if (actorCharacterId <= 0 || friends == null || friends.isEmpty()
        || !CommunityIdentity.hasTables(connection, "p12_event_progress")) {
      return Map.of();
    }
    String sentPrefix = "friend_sent_pair:" + FriendLedger.utcDay() + ":";
    String sql = "SELECT rowid, event_key, updated_at FROM p12_event_progress "
        + "WHERE character_id=? AND progress_value>0 AND event_key IN (?, ?)";
    Map<Integer, FriendPresentState> out = new HashMap<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (FriendRecord friend : friends) {
        String sentKey = sentPrefix + friend.characterId();
        String recvKey = "friend_pending:" + friend.characterId();
        ps.setInt(1, actorCharacterId);
        ps.setString(2, sentKey);
        ps.setString(3, recvKey);
        long sendOid = 0L;
        long sendAt = 0L;
        long recvOid = 0L;
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            long rowId = Math.max(1L, rs.getLong(1));
            if (sentKey.equals(rs.getString(2))) {
              sendOid = rowId;
              sendAt = Math.max(0L, rs.getLong(3));
            } else {
              recvOid = rowId;
            }
          }
        }
        out.put(friend.characterId(), new FriendPresentState(sendOid, sendAt, recvOid));
      }
    }
    return out;
  }
}
