/* 【模块职责】在同一事务中核验好友、挚友独立表、拒绝申请选项与双向赠礼计数。
 * 【上游入口与下游输出】FriendRequests 读写 p12_friend_relation、p12_best_friend_relation、p12_player_preferences 与 p12_event_progress。
 * 【线程模型与不变量】仅使用上层 DAO 的事务连接。账号挚友与角色好友/黑名单分表隔离，一次领取必须对应一条尚未领取的发送记录，不生成物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改关系类型或收件规则后运行 ZenithSocialRegression。
 */

package org.jfzr.social.community;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.OptionalInt;
import java.util.OptionalLong;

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
  private boolean bestFriendSchemaReady;

  FriendLedger(Connection connection, CommunityIdentity actor) {
    this.connection = connection;
    this.actor = actor;
  }

  private void ensureBestFriendSchema() throws SQLException {
    if (bestFriendSchemaReady) {
      return;
    }
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_best_friend_relation (
            character_id INTEGER NOT NULL,
            target_login TEXT NOT NULL,
            memo TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, target_login)
          )
          """);
      statement.execute(
          """
          INSERT OR IGNORE INTO p12_best_friend_relation(character_id,target_login,memo,updated_at)
          SELECT character_id,target_name,memo,updated_at
          FROM p12_friend_relation
          WHERE relation_type='BEST_FRIEND'
          """);
      statement.execute("DELETE FROM p12_friend_relation WHERE relation_type='BEST_FRIEND'");
    }
    bestFriendSchemaReady = true;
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
    require(!exists(sql, accountId, characterId, characterId), "recipient disabled friend applications");
    requireNotMutuallyBlocked(accountId);
  }

  void requireNotMutuallyBlocked(long targetAccountId) throws SQLException {
    require(!isBlockedBetweenAccounts(connection, actor.accountId(), targetAccountId),
        "blocked between accounts");
  }

  public static boolean isAccountBlockedBy(
      Connection connection, long blockerAccountId, long blockedAccountId) throws SQLException {
    String sql = """
        SELECT 1 FROM game_character blocker
        JOIN p12_friend_relation rel ON rel.character_id=blocker.id AND rel.relation_type='BLOCKED'
        JOIN game_character blocked ON blocked.account_id=? AND rel.target_name=blocked.name
        WHERE blocker.account_id=?
        LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, blockedAccountId);
      statement.setLong(2, blockerAccountId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean isBlockedBetweenAccounts(
      Connection connection, long accountA, long accountB) throws SQLException {
    return isAccountBlockedBy(connection, accountA, accountB)
        || isAccountBlockedBy(connection, accountB, accountA);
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
    try (PreparedStatement statement = prepare(
            connection, sql, blockedAccountId, blockedCharacterId, blockedCharacterId,
            blockerAccountId, blockerCharacterId, blockerCharacterId);
        ResultSet rows = statement.executeQuery()) {
      return rows.next();
    }
  }

  long insertOnce(String name, String kind) throws SQLException {
    ensureBestFriendSchema();
    require(!hasOwnRelation(kind, name), "relationship already exists");
    int limit = quotaLimit(kind);
    require(countByKind(kind) < limit, "relation_limit_reached");
    long now = System.currentTimeMillis();
    if (BEST.equals(kind)) {
      String sql = """
          INSERT OR IGNORE INTO p12_best_friend_relation(character_id,target_login,memo,updated_at)
          VALUES(?,?,'',?)
          RETURNING rowid
          """;
      return returningRowId(sql, "relationship already exists", actor.characterId(), name, now);
    }
    String sql = """
        INSERT OR IGNORE INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at)
        VALUES(?,?,?,'',?)
        RETURNING rowid
        """;
    return returningRowId(sql, "relationship already exists", actor.characterId(), name, kind, now);
  }

  long save(String name, String kind) throws SQLException {
    ensureBestFriendSchema();
    int limit = quotaLimit(kind);
    if (!hasRelation(name, kind)) {
      require(countByKind(kind) < limit, "relation_limit_reached");
    }
    long now = System.currentTimeMillis();
    if (BEST.equals(kind)) {
      String sql = """
          INSERT INTO p12_best_friend_relation(character_id,target_login,memo,updated_at)
          VALUES(?,?,'',?)
          ON CONFLICT(character_id,target_login) DO UPDATE SET
            updated_at=excluded.updated_at
          RETURNING rowid
          """;
      return returningRowId(sql, "conflicting relationship", actor.characterId(), name, now);
    }
    String sql = """
        INSERT INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at)
        VALUES(?,?,?,'',?)
        ON CONFLICT(character_id,target_name) DO UPDATE SET
          relation_type=excluded.relation_type,updated_at=excluded.updated_at,
          memo=CASE WHEN relation_type=excluded.relation_type THEN memo ELSE '' END
        WHERE relation_type=excluded.relation_type
          OR (excluded.relation_type='BLOCKED' AND relation_type='FRIEND')
        RETURNING rowid
        """;
    return returningRowId(sql, "conflicting relationship", actor.characterId(), name, kind, now);
  }

  private static int quotaLimit(String kind) {
    return switch (kind) {
      case BEST -> MAX_BEST_FRIENDS;
      case FRIEND -> MAX_FRIENDS;
      case BLOCKED -> MAX_BLOCKED;
      default -> {
        require(false, "unsupported_relation_type");
        yield 0;
      }
    };
  }

  private boolean hasRelation(String name, String kind) throws SQLException {
    if (BEST.equals(kind)) {
      ensureBestFriendSchema();
      return exists(
          "SELECT 1 FROM p12_best_friend_relation WHERE character_id=? AND target_login=? LIMIT 1",
          actor.characterId(), name);
    }
    if (BLOCKED.equals(kind)) {
      String sql = """
          SELECT 1 FROM p12_friend_relation rel
          JOIN game_character ch ON ch.id=rel.character_id
          WHERE ch.account_id=? AND rel.target_name=? AND rel.relation_type='BLOCKED'
          LIMIT 1
          """;
      return exists(sql, actor.accountId(), name);
    }
    return exists(
        "SELECT 1 FROM p12_friend_relation WHERE character_id=? AND target_name=? AND relation_type=? LIMIT 1",
        actor.characterId(), name, kind);
  }

  private int countByKind(String kind) throws SQLException {
    if (BEST.equals(kind)) {
      ensureBestFriendSchema();
      String sql = """
          SELECT COUNT(*) FROM p12_best_friend_relation rel
          JOIN game_character ch ON ch.id=rel.character_id
          WHERE ch.account_id=?
          """;
      return queryInt(sql, actor.accountId());
    }
    if (BLOCKED.equals(kind)) {
      String sql = """
          SELECT COUNT(DISTINCT rel.target_name) FROM p12_friend_relation rel
          JOIN game_character ch ON ch.id=rel.character_id
          WHERE ch.account_id=? AND rel.relation_type='BLOCKED'
          """;
      return queryInt(sql, actor.accountId());
    }
    return queryInt(
        "SELECT COUNT(*) FROM p12_friend_relation WHERE character_id=? AND relation_type=?",
        actor.characterId(), kind);
  }

  void remove(String name, String kind) throws SQLException {
    if (BEST.equals(kind)) {
      ensureBestFriendSchema();
      change("DELETE FROM p12_best_friend_relation WHERE character_id=? AND target_login=?",
          actor.characterId(), name);
      return;
    }
    if (BLOCKED.equals(kind)) {
      String sql = """
          DELETE FROM p12_friend_relation
          WHERE relation_type='BLOCKED' AND target_name=?
            AND character_id IN (SELECT id FROM game_character WHERE account_id=?)
          """;
      require(executeUpdate(sql, name, actor.accountId()) >= 1, "unmatched social operation");
      return;
    }
    change("DELETE FROM p12_friend_relation WHERE character_id=? AND target_name=? AND relation_type=?",
        actor.characterId(), name, kind);
  }

  OptionalInt findActivePeerCharacterId(String targetName) throws SQLException {
    String sql = """
        SELECT id FROM game_character
        WHERE name=? AND account_id!=? AND delete_at IS NULL
        LIMIT 2
        """;
    try (PreparedStatement statement = prepare(sql, targetName, actor.accountId());
        ResultSet rows = statement.executeQuery()) {
      if (!rows.next()) {
        return OptionalInt.empty();
      }
      int id = rows.getInt(1);
      if (rows.next() || id <= 0) {
        return OptionalInt.empty();
      }
      return OptionalInt.of(id);
    }
  }

  void removeFriendByName(String targetName) throws SQLException {
    remove(targetName, FRIEND);
    String sql = """
        DELETE FROM p12_friend_relation
        WHERE target_name=? AND relation_type='FRIEND'
          AND character_id IN (SELECT id FROM game_character WHERE name=? AND account_id!=?)
        """;
    executeUpdate(sql, actor.name(), targetName, actor.accountId());
  }

  void cancelPendingFriendByName(String targetName) throws SQLException {
    String sql = """
        SELECT 1 FROM p12_friend_relation peer
        JOIN game_character ch ON ch.id=peer.character_id
        WHERE peer.target_name=? AND peer.relation_type='FRIEND'
          AND ch.name=? AND ch.account_id!=?
        LIMIT 1
        """;
    require(!exists(sql, actor.name(), targetName, actor.accountId()),
        "relationship already established");
    remove(targetName, FRIEND);
  }

  void removeBestFriendAnyStatus(String targetLogin, OptionalLong targetAccountId) throws SQLException {
    ensureBestFriendSchema();
    require(removeAccountRelations(actor.accountId(), targetLogin) >= 1,
        "unmatched social operation");
    if (targetAccountId.isPresent()) {
      removeAccountRelations(targetAccountId.getAsLong(), actor.login());
    }
  }

  void clearFriendlyRelationsOnBlock(CommunityIdentity target) throws SQLException {
    ensureBestFriendSchema();
    removeAccountRelations(actor.accountId(), target.login());
    removeAccountRelations(target.accountId(), actor.login());
    removeAccountFriends(actor.accountId(), target.accountId());
    removeAccountFriends(target.accountId(), actor.accountId());
  }

  void requireIncomingInvite(String kind, long senderAccountId, int senderCharacterId)
      throws SQLException {
    require(hasPeerRelation(kind, senderAccountId, senderCharacterId), "no pending invitation");
  }

  private boolean hasPeerRelation(String kind, long peerAccountId, int peerCharacterId)
      throws SQLException {
    if (BEST.equals(kind)) {
      ensureBestFriendSchema();
      String sql = """
          SELECT 1 FROM p12_best_friend_relation peer
          JOIN game_character ch ON ch.id=peer.character_id AND ch.delete_at IS NULL
          WHERE peer.target_login=? AND ch.account_id=? AND (?=0 OR ch.id=?)
          LIMIT 1
          """;
      return exists(sql, actor.login(), peerAccountId, peerCharacterId, peerCharacterId);
    }
    String sql = """
        SELECT 1 FROM p12_friend_relation peer
        JOIN game_character ch ON ch.id=peer.character_id AND ch.delete_at IS NULL
        WHERE peer.target_name=? AND peer.relation_type=?
          AND ch.account_id=? AND (?=0 OR ch.id=?)
        LIMIT 1
        """;
    return exists(sql, actor.name(), kind, peerAccountId, peerCharacterId, peerCharacterId);
  }

  void declineIncomingInvite(
      String kind, String targetName, long senderAccountId, int senderCharacterId)
      throws SQLException {
    require(!hasOwnRelation(kind, targetName), "relationship already established");
    int deleted;
    if (BEST.equals(kind)) {
      ensureBestFriendSchema();
      String sql = """
          DELETE FROM p12_best_friend_relation
          WHERE target_login=?
            AND character_id IN (
              SELECT ch.id FROM game_character ch
              WHERE ch.account_id=? AND ch.delete_at IS NULL AND (?=0 OR ch.id=?)
            )
          """;
      deleted = executeUpdate(sql, actor.login(), senderAccountId, senderCharacterId, senderCharacterId);
    } else {
      String sql = """
          DELETE FROM p12_friend_relation
          WHERE target_name=? AND relation_type=?
            AND character_id IN (
              SELECT ch.id FROM game_character ch
              WHERE ch.account_id=? AND ch.delete_at IS NULL AND (?=0 OR ch.id=?)
            )
          """;
      deleted = executeUpdate(
          sql, actor.name(), kind, senderAccountId, senderCharacterId, senderCharacterId);
    }
    require(deleted >= 1, "no pending invitation");
  }

  private boolean hasOwnRelation(String kind, String targetName) throws SQLException {
    if (BEST.equals(kind)) {
      ensureBestFriendSchema();
      String sql = """
          SELECT 1 FROM p12_best_friend_relation me
          JOIN game_character ch ON ch.id=me.character_id AND ch.delete_at IS NULL
          WHERE ch.account_id=? AND me.target_login=?
          LIMIT 1
          """;
      return exists(sql, actor.accountId(), targetName);
    }
    String sql = """
        SELECT 1 FROM p12_friend_relation
        WHERE character_id=? AND target_name=? AND relation_type=?
        LIMIT 1
        """;
    return exists(sql, actor.characterId(), targetName, kind);
  }

  private void removeCharacterRelationIfPresent(int characterId, String name, String kind)
      throws SQLException {
    executeUpdate(
        "DELETE FROM p12_friend_relation WHERE character_id=? AND target_name=? AND relation_type=?",
        characterId, name, kind);
  }

  private int removeAccountRelations(long accountId, String targetLogin)
      throws SQLException {
    ensureBestFriendSchema();
    String sql = """
        DELETE FROM p12_best_friend_relation
        WHERE target_login=?
          AND character_id IN (
            SELECT ch.id FROM game_character ch WHERE ch.account_id=?
          )
        """;
    return executeUpdate(sql, targetLogin, accountId);
  }

  private void removeAccountFriends(long ownerAccountId, long targetAccountId) throws SQLException {
    String sql = """
        DELETE FROM p12_friend_relation
        WHERE relation_type='FRIEND'
          AND character_id IN (SELECT id FROM game_character WHERE account_id=?)
          AND target_name IN (SELECT name FROM game_character WHERE account_id=?)
        """;
    executeUpdate(sql, ownerAccountId, targetAccountId);
  }

  void breakMentorBindings(long targetAccountId) throws SQLException {
    if (!exists("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='p12_mentor_binding' LIMIT 1")) {
      return;
    }
    String sql = """
        UPDATE p12_mentor_binding
        SET status='BROKEN', updated_at=?
        WHERE status IN ('PENDING','ACTIVE','BREAK_PENDING')
          AND (
            (mentor_id IN (SELECT id FROM game_character WHERE account_id=?)
              AND apprentice_id IN (SELECT id FROM game_character WHERE account_id=?))
            OR
            (mentor_id IN (SELECT id FROM game_character WHERE account_id=?)
              AND apprentice_id IN (SELECT id FROM game_character WHERE account_id=?))
          )
        """;
    executeUpdate(sql, Instant.now().getEpochSecond(),
        actor.accountId(), targetAccountId, targetAccountId, actor.accountId());
  }

  long memo(String name, String kind, String value) throws SQLException {
    SocialBody.validateStoredMemo(value);
    long now = System.currentTimeMillis();
    if (BEST.equals(kind)) {
      ensureBestFriendSchema();
      String sql = """
          UPDATE p12_best_friend_relation SET memo=?,updated_at=?
          WHERE character_id IN (
            SELECT id FROM game_character WHERE account_id=? AND delete_at IS NULL
          ) AND target_login=? RETURNING rowid
          """;
      return returningRowId(
          sql, "no matching relationship to annotate", value, now, actor.accountId(), name);
    }
    if (BLOCKED.equals(kind)) {
      String sql = """
          UPDATE p12_friend_relation SET memo=?,updated_at=?
          WHERE relation_type='BLOCKED' AND target_name=?
            AND character_id IN (SELECT id FROM game_character WHERE account_id=?)
          RETURNING rowid
          """;
      return returningRowId(
          sql, "no matching relationship to annotate", value, now, name, actor.accountId());
    }
    String sql = """
        UPDATE p12_friend_relation SET memo=?,updated_at=?
        WHERE character_id=? AND target_name=? AND relation_type=? RETURNING rowid
        """;
    return returningRowId(
        sql, "no matching relationship to annotate", value, now, actor.characterId(), name, kind);
  }

  String uniqueBest() throws SQLException {
    ensureBestFriendSchema();
    String sql = """
        SELECT DISTINCT rel.target_login FROM p12_best_friend_relation rel
        JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
        WHERE ch.account_id=? LIMIT 2
        """;
    try (PreparedStatement statement = prepare(sql, actor.accountId());
        ResultSet rows = statement.executeQuery()) {
      require(rows.next(), "no best friend");
      String name = rows.getString(1);
      require(!name.isBlank() && !rows.next(), "ambiguous best friend");
      return name;
    }
  }

  private int reciprocal(String kind, String target, long account, int targetCharacter) throws SQLException {
    requireNotMutuallyBlocked(account);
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
    try (PreparedStatement statement = prepare(
            sql, actor.name(), actor.characterId(), target, kind, account, targetCharacter, targetCharacter);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next(), "friendship is not reciprocal");
      int receiver = rows.getInt(1);
      require(!rows.next(), "ambiguous recipient");
      return receiver;
    }
  }

  private int reciprocalBest(String target, long account) throws SQLException {
    ensureBestFriendSchema();
    String sql = """
        SELECT MIN(peer.character_id) FROM p12_best_friend_relation me
        JOIN game_character meCh ON meCh.id=me.character_id AND meCh.delete_at IS NULL
        JOIN p12_best_friend_relation peer ON peer.target_login=?
        JOIN game_character ch ON ch.id=peer.character_id AND ch.delete_at IS NULL
        WHERE meCh.account_id=? AND me.target_login=? AND ch.account_id=?
        """;
    try (PreparedStatement statement = prepare(sql, actor.login(), actor.accountId(), target, account);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next(), "friendship is not reciprocal");
      int receiver = rows.getInt(1);
      require(receiver > 0, "friendship is not reciprocal");
      return receiver;
    }
  }

  private int ownBestAnchor(String target) throws SQLException {
    ensureBestFriendSchema();
    String sql = """
        SELECT MIN(rel.character_id) FROM p12_best_friend_relation rel
        JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
        WHERE ch.account_id=? AND rel.target_login=?
        """;
    try (PreparedStatement statement = prepare(sql, actor.accountId(), target);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next() && rows.getInt(1) > 0, "no best friend");
      return rows.getInt(1);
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
    String day = utcDay();
    if (!best) {
      return friendGift(peer, receive, day);
    }
    int actorAnchor = ownBestAnchor(target);
    if (receive) {
      consumeBestPending(actorAnchor, account, peer);
      incrementCapped(actorAnchor, "best_recv_day:" + day, MAX_BEST_RECV_DAILY, "daily_present_recv_limit");
    } else {
      incrementCapped(actorAnchor, "best_sent_day:" + day + ":" + account,
          MAX_BEST_SEND_DAILY, "daily_present_send_limit");
      increment(peer, "best_friend_pending_acct:" + actor.accountId());
    }
    increment(actorAnchor, "best_friend_gifts");
    return increment(actorAnchor, "best_friend_gifts_acct");
  }

  private int friendGift(int peer, boolean receive, String day) throws SQLException {
    String prefix = "friend_pending:";
    if (receive) {
      require(decrementPending(actor.characterId(), prefix + peer), "unmatched social operation");
      incrementCapped(actor.characterId(), "friend_recv_total:" + day,
          MAX_FRIEND_RECV_TOTAL_DAILY, "daily_present_recv_limit");
    } else {
      incrementCapped(actor.characterId(), "friend_sent_pair:" + day + ":" + peer,
          MAX_FRIEND_SEND_PER_PAIR_DAILY, "daily_present_send_limit");
      incrementCapped(actor.characterId(), "friend_sent_total:" + day,
          MAX_FRIEND_SEND_TOTAL_DAILY, "daily_present_send_limit");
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

  int accountStackAnchor() throws SQLException {
    if (CommunityIdentity.hasTables(connection, "p12_best_friend_relation")) {
      String bestSql = """
          SELECT MIN(rel.character_id) FROM p12_best_friend_relation rel
          JOIN game_character ch ON ch.id=rel.character_id AND ch.delete_at IS NULL
          WHERE ch.account_id=?
          """;
      int bestAnchor = queryInt(bestSql, actor.accountId());
      if (bestAnchor > 0) {
        return bestAnchor;
      }
    }
    String charSql = "SELECT MIN(id) FROM game_character WHERE account_id=? AND delete_at IS NULL";
    int minChar = queryInt(charSql, actor.accountId());
    return minChar > 0 ? minChar : actor.characterId();
  }

  int readAccountStackProgress(int scopeId, String accountKey, String legacyKey)
      throws SQLException {
    int accountValue = readProgress(scopeId, accountKey);
    String legacySql = """
        SELECT COALESCE(MAX(p.progress_value), 0) FROM p12_event_progress p
        JOIN game_character ch ON ch.id=p.character_id
        WHERE ch.account_id=? AND p.event_key=?
        """;
    int legacyValue = queryInt(legacySql, actor.accountId(), legacyKey);
    return Math.max(accountValue, legacyValue);
  }

  void writeProgress(int characterId, String key, int value) throws SQLException {
    String sql = """
        INSERT INTO p12_event_progress(character_id,event_key,progress_value,updated_at)
        VALUES(?,?,?,?)
        ON CONFLICT(character_id,event_key) DO UPDATE SET
          progress_value=excluded.progress_value,updated_at=excluded.updated_at
        """;
    executeUpdate(sql, characterId, key, value, System.currentTimeMillis());
  }

  boolean hasAccountProgress(String legacyKey) throws SQLException {
    String sql = """
        SELECT 1 FROM p12_event_progress p
        JOIN game_character ch ON ch.id=p.character_id
        WHERE ch.account_id=? AND p.event_key=? AND p.progress_value>0
        LIMIT 1
        """;
    return exists(sql, actor.accountId(), legacyKey);
  }

  boolean claimProgressOnce(int characterId, String key) throws SQLException {
    String sql = """
        INSERT OR IGNORE INTO p12_event_progress(character_id,event_key,progress_value,updated_at)
        VALUES(?,?,1,?)
        """;
    return executeUpdate(sql, characterId, key, System.currentTimeMillis()) == 1;
  }

  Set<Integer> listAccountClaimedStackTiers(
      int scopeId, String accountPrefix, String legacyPrefix) throws SQLException {
    Set<Integer> tiers = new TreeSet<>();
    String acctSql = """
        SELECT event_key FROM p12_event_progress
        WHERE character_id=? AND progress_value>0 AND substr(event_key,1,?)=?
        """;
    collectPositiveTiers(acctSql, accountPrefix, tiers, scopeId, accountPrefix.length(), accountPrefix);
    String legacySql = """
        SELECT p.event_key FROM p12_event_progress p
        JOIN game_character ch ON ch.id=p.character_id
        WHERE ch.account_id=? AND p.progress_value>0 AND substr(p.event_key,1,?)=?
        """;
    collectPositiveTiers(
        legacySql, legacyPrefix, tiers, actor.accountId(), legacyPrefix.length(), legacyPrefix);
    return tiers;
  }

  private void collectPositiveTiers(
      String sql, String prefix, Set<Integer> tiers, Object... arguments) throws SQLException {
    try (PreparedStatement statement = prepare(sql, arguments);
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        parsePositiveTier(rows.getString(1).substring(prefix.length()), tiers);
      }
    }
  }

  private static void parsePositiveTier(String suffix, Set<Integer> tiers) {
    try {
      int tier = Integer.parseInt(suffix);
      if (tier > 0) {
        tiers.add(tier);
      }
    } catch (NumberFormatException ignored) {
      // 忽略旧数据中非数字档位后缀的键。
    }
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
    return (int) returningRowId(
        sql, reason, characterId, key, System.currentTimeMillis(), maxInclusive);
  }

  private PreparedStatement prepare(String sql, Object... arguments) throws SQLException {
    return prepare(connection, sql, arguments);
  }

  private static PreparedStatement prepare(
      Connection connection, String sql, Object... arguments) throws SQLException {
    PreparedStatement statement = connection.prepareStatement(sql);
    for (int index = 0; index < arguments.length; index++) {
      statement.setObject(index + 1, arguments[index]);
    }
    return statement;
  }

  private boolean exists(String sql, Object... arguments) throws SQLException {
    try (PreparedStatement statement = prepare(sql, arguments);
        ResultSet rows = statement.executeQuery()) {
      return rows.next();
    }
  }

  private int queryInt(String sql, Object... arguments) throws SQLException {
    try (PreparedStatement statement = prepare(sql, arguments);
        ResultSet rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private long returningRowId(String sql, String missingReason, Object... arguments)
      throws SQLException {
    try (PreparedStatement statement = prepare(sql, arguments);
        ResultSet rows = statement.executeQuery()) {
      require(rows.next(), missingReason);
      return rows.getLong(1);
    }
  }

  private int executeUpdate(String sql, Object... arguments) throws SQLException {
    try (PreparedStatement statement = prepare(sql, arguments)) {
      return statement.executeUpdate();
    }
  }

  private void change(String sql, Object... arguments) throws SQLException {
    require(executeUpdate(sql, arguments) == 1, "unmatched social operation");
  }
}
