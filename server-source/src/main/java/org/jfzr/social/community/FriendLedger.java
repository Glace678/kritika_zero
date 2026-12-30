/* 【模块职责】在同一事务中核验好友关系、拒绝申请选项与双向赠礼计数。
 * 【上游入口与下游输出】FriendRequests 读写 p12_friend_relation、p12_player_preferences 与 p12_event_progress。
 * 【线程模型与不变量】仅使用上层 DAO 的事务连接。一次领取必须对应一条尚未领取的发送记录，不生成物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改关系类型或收件规则后运行 ZenithSocialRegression。
 */

package org.jfzr.social.community;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

public final class FriendLedger {
  static final String BEST = "BEST_FRIEND";
  static final String FRIEND = "FRIEND";
  static final String BLOCKED = "BLOCKED";
  static final int MAX_BEST_FRIENDS = 1;
  static final int MAX_FRIENDS = 100;
  static final int MAX_BLOCKED = 100;
  static final int MAX_FRIEND_SEND_PER_PAIR_DAILY = 1;
  static final int MAX_FRIEND_SEND_TOTAL_DAILY = 50;
  static final int MAX_FRIEND_RECV_TOTAL_DAILY = 50;
  static final int MAX_BEST_SEND_DAILY = 5;
  static final int MAX_BEST_RECV_DAILY = 5;

  private final Connection connection;
  private final CommunityIdentity actor;

  FriendLedger(Connection connection, CommunityIdentity actor) {
    this.connection = connection;
    this.actor = actor;
  }

  void denyInvites(boolean deny) throws SQLException {
    String sql = """
        INSERT INTO p12_player_preferences(character_id,pref_key,pref_value,updated_at)
        VALUES(?,'friend_apply_deny',?,?)
        ON CONFLICT(character_id,pref_key) DO UPDATE SET
        pref_value=excluded.pref_value,updated_at=excluded.updated_at
        """;
    change(sql, actor.characterId(), Boolean.toString(deny), System.currentTimeMillis());
  }

  void requireInvitationsAllowed(long accountId, int characterId) throws SQLException {
    String sql = """
        SELECT 1 FROM game_character ch JOIN p12_player_preferences pref ON ch.id=pref.character_id
        WHERE ch.account_id=? AND ch.delete_at IS NULL AND (?=0 OR ch.id=?)
          AND pref.pref_key='friend_apply_deny' AND pref.pref_value='true'
        LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, accountId);
      statement.setInt(2, characterId);
      statement.setInt(3, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        require(!rows.next(), "recipient disabled friend applications");
      }
    }
    requireNotBlocked(accountId, characterId);
  }

  void requireNotBlocked(long targetAccountId, int targetCharacterId) throws SQLException {
    require(!isBlocked(targetAccountId, targetCharacterId, actor.accountId(), 0), "blocked by recipient");
  }

  void requireNotMutuallyBlocked(String kind, long targetAccountId, int targetCharacterId)
      throws SQLException {
    requireNotBlocked(targetAccountId, targetCharacterId);
    int actorScope = BEST.equals(kind) ? 0 : actor.characterId();
    require(!isBlocked(actor.accountId(), actorScope, targetAccountId, targetCharacterId),
        "recipient is blocked");
  }

  public static boolean isAccountBlockedBy(
      Connection connection, long blockerAccountId, long blockedAccountId) throws SQLException {
    return isBlocked(connection, blockerAccountId, 0, blockedAccountId, 0);
  }

  public static boolean isBlockedBetweenAccounts(
      Connection connection, long accountA, long accountB) throws SQLException {
    return isAccountBlockedBy(connection, accountA, accountB)
        || isAccountBlockedBy(connection, accountB, accountA);
  }

  private boolean isBlocked(
      long blockerAccountId, int blockerCharacterId, long blockedAccountId, int blockedCharacterId)
      throws SQLException {
    return isBlocked(
        connection, blockerAccountId, blockerCharacterId, blockedAccountId, blockedCharacterId);
  }

  private static boolean isBlocked(
      Connection connection,
      long blockerAccountId,
      int blockerCharacterId,
      long blockedAccountId,
      int blockedCharacterId)
      throws SQLException {
    String sql = """
        SELECT 1 FROM game_character blocker
        JOIN p12_friend_relation rel ON rel.character_id=blocker.id AND rel.relation_type='BLOCKED'
        JOIN game_character blocked ON blocked.account_id=? AND blocked.delete_at IS NULL
          AND (?=0 OR blocked.id=?)
        WHERE blocker.account_id=? AND blocker.delete_at IS NULL AND (?=0 OR blocker.id=?)
          AND rel.target_name=blocked.name
        LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, blockedAccountId);
      statement.setInt(2, blockedCharacterId);
      statement.setInt(3, blockedCharacterId);
      statement.setLong(4, blockerAccountId);
      statement.setInt(5, blockerCharacterId);
      statement.setInt(6, blockerCharacterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  long save(String name, String kind) throws SQLException {
    int limit = quotaLimit(kind);
    if (!hasRelation(name, kind)) {
      require(countByKind(kind) < limit, "relation_limit_reached");
    }
    String sql = """
        INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at)
        VALUES(?,?,?,'',?)
        ON CONFLICT(character_id,target_name) DO UPDATE SET
          relation_type=excluded.relation_type,updated_at=excluded.updated_at,
          memo=CASE WHEN relation_type=excluded.relation_type THEN memo ELSE '' END
        WHERE relation_type=excluded.relation_type OR excluded.relation_type='BLOCKED'
        RETURNING rowid
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, actor.characterId());
      statement.setString(2, name);
      statement.setString(3, kind);
      statement.setLong(4, System.currentTimeMillis());
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "conflicting relationship");
        return rows.getLong(1);
      }
    }
  }

  private static int quotaLimit(String kind) {
    if (BEST.equals(kind)) {
      return MAX_BEST_FRIENDS;
    }
    if (FRIEND.equals(kind)) {
      return MAX_FRIENDS;
    }
    if (BLOCKED.equals(kind)) {
      return MAX_BLOCKED;
    }
    require(false, "unsupported_relation_type");
    return 0;
  }

  private boolean hasRelation(String name, String kind) throws SQLException {
    String sql = """
        SELECT 1 FROM p12_friend_relation
        WHERE character_id=? AND target_name=? AND relation_type=? LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, actor.characterId());
      statement.setString(2, name);
      statement.setString(3, kind);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private int countByKind(String kind) throws SQLException {
    boolean best = BEST.equals(kind);
    String sql = best
        ? """
            SELECT COUNT(*) FROM p12_friend_relation rel
            JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
            WHERE ch.account_id=? AND rel.relation_type=?
            """
        : """
            SELECT COUNT(*) FROM p12_friend_relation WHERE character_id=? AND relation_type=?
            """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      if (best) {
        statement.setLong(1, actor.accountId());
      } else {
        statement.setInt(1, actor.characterId());
      }
      statement.setString(2, kind);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  void remove(String name, String kind) throws SQLException {
    String sql = """
        DELETE FROM p12_friend_relation WHERE character_id=? AND target_name=? AND relation_type=?
        """;
    change(sql, actor.characterId(), name, kind);
  }

  void removeFriend(CommunityIdentity target) throws SQLException {
    remove(target.name(), FRIEND);
    removeCharacterRelationIfPresent(target.characterId(), actor.name(), FRIEND);
  }

  void cancelPendingFriend(CommunityIdentity target) throws SQLException {
    require(!hasPeerRelation(FRIEND, target.accountId(), target.characterId()),
        "relationship already established");
    remove(target.name(), FRIEND);
  }

  void removeBestFriend(String targetLogin, long targetAccountId) throws SQLException {
    remove(targetLogin, BEST);
    removeAccountRelations(targetAccountId, actor.login(), BEST);
  }

  void clearFriendlyRelationsOnBlock(CommunityIdentity target) throws SQLException {
    removeAccountRelations(actor.accountId(), target.login(), BEST);
    removeAccountRelations(target.accountId(), actor.login(), BEST);
    removeCharacterRelationIfPresent(target.characterId(), actor.name(), FRIEND);
  }

  void requireIncomingInvite(String kind, long senderAccountId, int senderCharacterId)
      throws SQLException {
    require(hasPeerRelation(kind, senderAccountId, senderCharacterId), "no pending invitation");
  }

  private boolean hasPeerRelation(String kind, long peerAccountId, int peerCharacterId)
      throws SQLException {
    String sql = """
        SELECT 1 FROM p12_friend_relation peer
        JOIN game_character ch ON ch.id=peer.character_id AND ch.delete_at IS NULL
        WHERE peer.target_name=? AND peer.relation_type=?
          AND ch.account_id=? AND (?=0 OR ch.id=?)
        LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, BEST.equals(kind) ? actor.login() : actor.name());
      statement.setString(2, kind);
      statement.setLong(3, peerAccountId);
      statement.setInt(4, peerCharacterId);
      statement.setInt(5, peerCharacterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  void declineIncomingInvite(
      String kind, String targetName, long senderAccountId, int senderCharacterId)
      throws SQLException {
    require(!hasOwnRelation(kind, targetName), "relationship already established");
    String sql = """
        DELETE FROM p12_friend_relation
        WHERE target_name=? AND relation_type=?
          AND character_id IN (
            SELECT ch.id FROM game_character ch
            WHERE ch.account_id=? AND ch.delete_at IS NULL AND (?=0 OR ch.id=?)
          )
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, BEST.equals(kind) ? actor.login() : actor.name());
      statement.setString(2, kind);
      statement.setLong(3, senderAccountId);
      statement.setInt(4, senderCharacterId);
      statement.setInt(5, senderCharacterId);
      require(statement.executeUpdate() >= 1, "no pending invitation");
    }
  }

  private boolean hasOwnRelation(String kind, String targetName) throws SQLException {
    boolean best = BEST.equals(kind);
    String sql = best
        ? """
            SELECT 1 FROM p12_friend_relation me
            JOIN game_character ch ON ch.id=me.character_id AND ch.delete_at IS NULL
            WHERE ch.account_id=? AND me.target_name=? AND me.relation_type=?
            LIMIT 1
            """
        : """
            SELECT 1 FROM p12_friend_relation
            WHERE character_id=? AND target_name=? AND relation_type=?
            LIMIT 1
            """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      if (best) {
        statement.setLong(1, actor.accountId());
      } else {
        statement.setInt(1, actor.characterId());
      }
      statement.setString(2, targetName);
      statement.setString(3, kind);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }


  private void removeCharacterRelationIfPresent(int characterId, String name, String kind)
      throws SQLException {
    String sql = """
        DELETE FROM p12_friend_relation WHERE character_id=? AND target_name=? AND relation_type=?
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, name);
      statement.setString(3, kind);
      statement.executeUpdate();
    }
  }

  private void removeAccountRelations(long accountId, String targetName, String kind)
      throws SQLException {
    String sql = """
        DELETE FROM p12_friend_relation
        WHERE target_name=? AND relation_type=?
          AND character_id IN (
            SELECT ch.id FROM game_character ch
            WHERE ch.account_id=? AND ch.delete_at IS NULL
          )
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, targetName);
      statement.setString(2, kind);
      statement.setLong(3, accountId);
      statement.executeUpdate();
    }
  }

  void breakPendingMentorApplications(long targetAccountId) throws SQLException {
    try (PreparedStatement check =
            connection.prepareStatement(
                "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='p12_mentor_binding' LIMIT 1");
        ResultSet rows = check.executeQuery()) {
      if (!rows.next()) {
        return;
      }
    }
    String sql = """
        UPDATE p12_mentor_binding
        SET status='BROKEN', updated_at=?
        WHERE status='PENDING'
          AND (
            (mentor_id IN (SELECT id FROM game_character WHERE account_id=?)
              AND apprentice_id IN (SELECT id FROM game_character WHERE account_id=?))
            OR
            (mentor_id IN (SELECT id FROM game_character WHERE account_id=?)
              AND apprentice_id IN (SELECT id FROM game_character WHERE account_id=?))
          )
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, Instant.now().getEpochSecond());
      statement.setLong(2, actor.accountId());
      statement.setLong(3, targetAccountId);
      statement.setLong(4, targetAccountId);
      statement.setLong(5, actor.accountId());
      statement.executeUpdate();
    }
  }

  long memo(String name, String kind, String value) throws SQLException {
    String sql = """
        UPDATE p12_friend_relation SET memo=?,updated_at=?
        WHERE character_id=? AND target_name=? AND relation_type=? RETURNING rowid
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, value);
      statement.setLong(2, System.currentTimeMillis());
      statement.setInt(3, actor.characterId());
      statement.setString(4, name);
      statement.setString(5, kind);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "no matching relationship to annotate");
        return rows.getLong(1);
      }
    }
  }

  String uniqueBest() throws SQLException {
    String sql = """
        SELECT target_name FROM p12_friend_relation
        WHERE character_id=? AND relation_type='BEST_FRIEND' LIMIT 2
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, actor.characterId());
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "no best friend");
        String name = rows.getString(1);
        require(!name.isBlank() && !rows.next(), "ambiguous best friend");
        return name;
      }
    }
  }

  private int reciprocal(String kind, String target, long account, int targetCharacter) throws SQLException {
    requireNotMutuallyBlocked(kind, account, targetCharacter);
    String sql = """
        SELECT peer.character_id FROM p12_friend_relation me
        JOIN p12_friend_relation peer ON peer.target_name=? AND peer.relation_type=me.relation_type
        JOIN game_character ch ON ch.id=peer.character_id AND ch.delete_at IS NULL
        WHERE me.character_id=? AND me.target_name=? AND me.relation_type=?
          AND ch.account_id=? AND (?=0 OR ch.id=?) LIMIT 2
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, BEST.equals(kind) ? actor.login() : actor.name());
      statement.setInt(2, actor.characterId());
      statement.setString(3, target);
      statement.setString(4, kind);
      statement.setLong(5, account);
      statement.setInt(6, targetCharacter);
      statement.setInt(7, targetCharacter);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "friendship is not reciprocal");
        int receiver = rows.getInt(1);
        require(!rows.next(), "ambiguous recipient");
        return receiver;
      }
    }
  }

  static String utcDay() {
    return LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE);
  }

  boolean canSendPresentToday(int peerCharacterId) throws SQLException {
    String day = utcDay();
    return readProgress(actor.characterId(), "friend_sent_pair:" + day + ":" + peerCharacterId)
        < MAX_FRIEND_SEND_PER_PAIR_DAILY
        && readProgress(actor.characterId(), "friend_sent_total:" + day)
        < MAX_FRIEND_SEND_TOTAL_DAILY;
  }

  int gift(String target, long account, int targetCharacter, boolean receive) throws SQLException {
    boolean best = targetCharacter == 0;
    int peer = reciprocal(best ? BEST : FRIEND, target, account, targetCharacter);
    String prefix = best ? "best_friend_pending:" : "friend_pending:";
    String day = utcDay();
    if (receive) {
      String update = "UPDATE p12_event_progress SET progress_value=progress_value-1,updated_at=?"
          + " WHERE character_id=? AND event_key=? AND progress_value>0";
      change(update, System.currentTimeMillis(), actor.characterId(), prefix + peer);
      String recvKey = best ? "best_recv_day:" + day : "friend_recv_total:" + day;
      int recvCap = best ? MAX_BEST_RECV_DAILY : MAX_FRIEND_RECV_TOTAL_DAILY;
      incrementCapped(actor.characterId(), recvKey, recvCap, "daily_present_recv_limit");
    } else if (best) {
      incrementCapped(actor.characterId(), "best_sent_day:" + day + ":" + account,
          MAX_BEST_SEND_DAILY, "daily_present_send_limit");
      increment(peer, prefix + actor.characterId());
    } else {
      incrementCapped(actor.characterId(), "friend_sent_pair:" + day + ":" + peer,
          MAX_FRIEND_SEND_PER_PAIR_DAILY, "daily_present_send_limit");
      incrementCapped(actor.characterId(), "friend_sent_total:" + day,
          MAX_FRIEND_SEND_TOTAL_DAILY, "daily_present_send_limit");
      increment(peer, prefix + actor.characterId());
    }
    return increment(actor.characterId(), best ? "best_friend_gifts" : "friend_presents");
  }

  int readProgress(int characterId, String key) throws SQLException {
    String sql = "SELECT progress_value FROM p12_event_progress WHERE character_id=? AND event_key=?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, key);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  int increment(int characterId, String key) throws SQLException {
    return incrementCapped(characterId, key, Integer.MAX_VALUE, "gift count overflow");
  }

  private int incrementCapped(int characterId, String key, int maxInclusive, String reason)
      throws SQLException {
    String sql = """
        INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at)
        VALUES(?,?,1,?)
        ON CONFLICT(character_id,event_key) DO UPDATE SET
          progress_value=progress_value+1,updated_at=excluded.updated_at
        WHERE progress_value>=0 AND progress_value<?
        RETURNING progress_value
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, key);
      statement.setLong(3, System.currentTimeMillis());
      statement.setInt(4, maxInclusive);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), reason);
        return rows.getInt(1);
      }
    }
  }

  private void change(String sql, Object... arguments) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int index = 0; index < arguments.length; index++) {
        statement.setObject(index + 1, arguments[index]);
      }
      require(statement.executeUpdate() == 1, "unmatched social operation");
    }
  }
}
