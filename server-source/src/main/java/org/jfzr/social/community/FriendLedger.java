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
import java.util.List;
import java.util.Optional;

public final class FriendLedger {
  static final String BEST = "BEST_FRIEND";
  static final String FRIEND = "FRIEND";
  static final String BLOCKED = "BLOCKED";
  static final int MAX_BEST_FRIENDS = 1;
  static final int MAX_FRIENDS = 100;
  static final int MAX_BLOCKED = 100;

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
    require(removeAccountRelations(actor.accountId(), targetLogin, BEST) >= 1,
        "unmatched social operation");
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

  private int removeAccountRelations(long accountId, String targetName, String kind)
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
      return statement.executeUpdate();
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
    boolean best = BEST.equals(kind);
    String sql = best
        ? """
            UPDATE p12_friend_relation SET memo=?,updated_at=?
            WHERE character_id IN (
              SELECT id FROM game_character WHERE account_id=? AND delete_at IS NULL
            ) AND target_name=? AND relation_type=? RETURNING rowid
            """
        : """
            UPDATE p12_friend_relation SET memo=?,updated_at=?
            WHERE character_id=? AND target_name=? AND relation_type=? RETURNING rowid
            """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, value);
      statement.setLong(2, System.currentTimeMillis());
      if (best) {
        statement.setLong(3, actor.accountId());
      } else {
        statement.setInt(3, actor.characterId());
      }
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
        SELECT DISTINCT rel.target_name FROM p12_friend_relation rel
        JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
        WHERE ch.account_id=? AND rel.relation_type='BEST_FRIEND' LIMIT 2
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, actor.accountId());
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
    if (BEST.equals(kind)) {
      return reciprocalBest(target, account);
    }
    String sql = """
        SELECT peer.character_id FROM p12_friend_relation me
        JOIN p12_friend_relation peer ON peer.target_name=? AND peer.relation_type=me.relation_type
        JOIN game_character ch ON ch.id=peer.character_id AND ch.delete_at IS NULL
        WHERE me.character_id=? AND me.target_name=? AND me.relation_type=?
          AND ch.account_id=? AND (?=0 OR ch.id=?) LIMIT 2
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, actor.name());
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

  private int reciprocalBest(String target, long account) throws SQLException {
    String sql = """
        SELECT MIN(peer.character_id) FROM p12_friend_relation me
        JOIN game_character meCh ON meCh.id=me.character_id AND meCh.delete_at IS NULL
        JOIN p12_friend_relation peer ON peer.target_name=? AND peer.relation_type='BEST_FRIEND'
        JOIN game_character ch ON ch.id=peer.character_id AND ch.delete_at IS NULL
        WHERE meCh.account_id=? AND me.target_name=? AND me.relation_type='BEST_FRIEND'
          AND ch.account_id=?
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, actor.login());
      statement.setLong(2, actor.accountId());
      statement.setString(3, target);
      statement.setLong(4, account);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "friendship is not reciprocal");
        int receiver = rows.getInt(1);
        require(receiver > 0, "friendship is not reciprocal");
        return receiver;
      }
    }
  }

  private int ownBestAnchor(String target) throws SQLException {
    String sql = """
        SELECT MIN(rel.character_id) FROM p12_friend_relation rel
        JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
        WHERE ch.account_id=? AND rel.target_name=? AND rel.relation_type='BEST_FRIEND'
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, actor.accountId());
      statement.setString(2, target);
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next() && rows.getInt(1) > 0, "no best friend");
        return rows.getInt(1);
      }
    }
  }

  int gift(String target, long account, int targetCharacter, boolean receive) throws SQLException {
    boolean best = targetCharacter == 0;
    int peer = reciprocal(best ? BEST : FRIEND, target, account, targetCharacter);
    if (!best) {
      return friendGift(peer, receive);
    }
    int actorAnchor = ownBestAnchor(target);
    if (receive) {
      consumeBestPending(actorAnchor, account, peer);
    } else {
      increment(peer, "best_friend_pending_acct:" + actor.accountId());
    }
    increment(actorAnchor, "best_friend_gifts");
    return increment(actorAnchor, "best_friend_gifts_acct");
  }

  private int friendGift(int peer, boolean receive) throws SQLException {
    String prefix = "friend_pending:";
    if (receive) {
      require(decrementPending(actor.characterId(), prefix + peer), "unmatched social operation");
    } else {
      increment(peer, prefix + actor.characterId());
    }
    return increment(actor.characterId(), "friend_presents");
  }

  private void consumeBestPending(int actorAnchor, long peerAccountId, int peerAnchor)
      throws SQLException {
    if (decrementPending(actorAnchor, "best_friend_pending_acct:" + peerAccountId)) {
      return;
    }
    if (decrementPending(actorAnchor, "best_friend_pending:" + peerAnchor)) {
      return;
    }
    if (actorAnchor != actor.characterId()
        && decrementPending(actor.characterId(), "best_friend_pending:" + peerAnchor)) {
      return;
    }
    require(false, "unmatched social operation");
  }

  private boolean decrementPending(int characterId, String eventKey) throws SQLException {
    String update = """
        UPDATE p12_event_progress SET progress_value=progress_value-1,updated_at=?
        WHERE character_id=? AND event_key=? AND progress_value>0
        """;
    try (PreparedStatement statement = connection.prepareStatement(update)) {
      statement.setLong(1, System.currentTimeMillis());
      statement.setInt(2, characterId);
      statement.setString(3, eventKey);
      return statement.executeUpdate() == 1;
    }
  }

  public static List<FriendQueries.FriendRecord> listFriends(
      Connection connection, int characterId) throws SQLException {
    return FriendQueries.listFriends(connection, characterId);
  }

  public static List<FriendQueries.FriendApplyRecord> listIncomingFriendApplies(
      Connection connection, String actorName) throws SQLException {
    return FriendQueries.listIncomingFriendApplies(connection, actorName);
  }

  public static List<FriendQueries.FriendApplyRecord> listOutgoingFriendApplies(
      Connection connection, int characterId, String actorName) throws SQLException {
    return FriendQueries.listOutgoingFriendApplies(connection, characterId, actorName);
  }

  public static List<FriendQueries.BlockingRecord> listBlocking(
      Connection connection, int characterId) throws SQLException {
    return FriendQueries.listBlocking(connection, characterId);
  }

  public static Optional<FriendQueries.BestFriendSnapshot> findBestFriendSnapshot(
      Connection connection, long accountId) throws SQLException {
    return FriendQueries.findBestFriendSnapshot(connection, accountId);
  }

  public static FriendQueries.OnlineNotifyTargets listOnlineNotifyTargets(
      Connection connection, int characterId, long accountId) throws SQLException {
    return FriendQueries.listOnlineNotifyTargets(connection, characterId, accountId);
  }

  Optional<FriendQueries.RelationMeta> findRelationMeta(String targetName, String kind)
      throws SQLException {
    return FriendQueries.findRelationMeta(connection, actor.characterId(), targetName, kind);
  }

  private int increment(int characterId, String key) throws SQLException {
    String sql = """
        INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at)
        VALUES(?,?,1,?)
        ON CONFLICT(character_id,event_key) DO UPDATE SET
          progress_value=progress_value+1,updated_at=excluded.updated_at
        WHERE progress_value>=0 AND progress_value<2147483647
        RETURNING progress_value
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, key);
      statement.setLong(3, System.currentTimeMillis());
      try (ResultSet rows = statement.executeQuery()) {
        require(rows.next(), "gift count overflow");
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
