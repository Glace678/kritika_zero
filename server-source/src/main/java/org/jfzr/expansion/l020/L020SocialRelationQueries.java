/* 【模块职责】提供 L020 零信任策略所需的纯只读 SQL 关系与隐身偏好查询，并按数据源/连接缓存表列元数据。
 * 【上游入口与下游输出】L020ZeroTrustSocialPolicy 调入，只读查询 game_character、account、p12_friend_relation、p12_social_block、p12_mentor_binding 与 p12_player_preferences。
 * 【线程模型与不变量】无写副作用；调用方管理连接生命周期；表/列元数据按非内存 JDBC URL 或连接 WeakHashMap 缓存，未知黑名单表结构严格 Fail-Closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整黑名单、密友或元数据缓存后运行 L020FriendPrivacyAndStormTest 与 L020RelationQueryAndMentorOpcodeTest。
 */

package org.jfzr.expansion.l020;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.social.community.FriendLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L020SocialRelationQueries {
  private static final Logger log = LoggerFactory.getLogger(L020SocialRelationQueries.class);
  private static final String INVISIBLE_KEYS_SQL =
      "('friend_invisible','social_invisible','appear_offline','stealth_mode')";
  private static final int MAX_URL_CACHE_ENTRIES = 64;

  private static final ConcurrentHashMap<String, SchemaSnapshot> URL_SCHEMA_CACHE =
      new ConcurrentHashMap<>();
  private static final Map<Connection, SchemaSnapshot> CONNECTION_SCHEMA_CACHE =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final AtomicLong SCHEMA_PROBE_COUNT = new AtomicLong();
  private static final AtomicLong UNKNOWN_SOCIAL_BLOCK_SCHEMA_COUNT = new AtomicLong();

  private record SchemaSnapshot(Set<String> tables, String[] socialBlockColumns) {
    boolean hasTable(String tableName) {
      return tables.contains(tableName);
    }
  }

  record IdentityRow(int characterId, long accountId, String characterName, String login) {}

  private L020SocialRelationQueries() {}

  public static void invalidateSchemaCache() {
    URL_SCHEMA_CACHE.clear();
    synchronized (CONNECTION_SCHEMA_CACHE) {
      CONNECTION_SCHEMA_CACHE.clear();
    }
  }

  public static long schemaProbeCount() {
    return SCHEMA_PROBE_COUNT.get();
  }

  public static void resetSchemaProbeCount() {
    SCHEMA_PROBE_COUNT.set(0L);
  }

  public static long unknownSocialBlockSchemaCount() {
    return UNKNOWN_SOCIAL_BLOCK_SCHEMA_COUNT.get();
  }

  public static void resetUnknownSocialBlockSchemaCount() {
    UNKNOWN_SOCIAL_BLOCK_SCHEMA_COUNT.set(0L);
  }

  static boolean isMutualFriend(Connection conn, IdentityRow actor, IdentityRow target)
      throws SQLException {
    if (!hasTable(conn, "p12_friend_relation")) {
      return false;
    }
    String sql =
        """
        SELECT 1 FROM p12_friend_relation a
        JOIN p12_friend_relation b
          ON b.character_id=? AND b.target_name=? AND b.relation_type='FRIEND'
        WHERE a.character_id=? AND a.target_name=? AND a.relation_type='FRIEND'
        LIMIT 1
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, target.characterId());
      ps.setString(2, actor.characterName());
      ps.setInt(3, actor.characterId());
      ps.setString(4, target.characterName());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static boolean isMutualBestFriend(Connection conn, long accountA, long accountB)
      throws SQLException {
    if (hasTable(conn, "p12_best_friend_relation")) {
      return hasBestFriendEdge(conn, accountA, accountB, true)
          && hasBestFriendEdge(conn, accountB, accountA, true);
    }
    if (!hasTable(conn, "p12_friend_relation")) {
      return false;
    }
    return hasBestFriendEdge(conn, accountA, accountB, false)
        && hasBestFriendEdge(conn, accountB, accountA, false);
  }

  public static boolean isMutuallyBlockedAccount(Connection conn, long accountA, long accountB)
      throws SQLException {
    if (isBlockedInSocialBlockTable(conn, accountA, accountB)) {
      return true;
    }
    if (!hasTable(conn, "p12_friend_relation")) {
      return false;
    }
    return FriendLedger.isBlockedBetweenAccounts(conn, accountA, accountB);
  }

  static boolean hasActiveBlockedMentorPartner(
      Connection conn, int targetCharacterId, long targetAccountId) throws SQLException {
    if (!hasTable(conn, "p12_mentor_binding") || !hasTable(conn, "game_character")) {
      return false;
    }
    String sql =
        """
        SELECT DISTINCT ch.account_id
        FROM p12_mentor_binding mb
        JOIN game_character ch
          ON ch.id = CASE WHEN mb.mentor_id=? THEN mb.apprentice_id ELSE mb.mentor_id END
        WHERE mb.status='ACTIVE' AND (mb.mentor_id=? OR mb.apprentice_id=?)
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, targetCharacterId);
      ps.setInt(2, targetCharacterId);
      ps.setInt(3, targetCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (isMutuallyBlockedAccount(conn, rs.getLong(1), targetAccountId)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  static boolean isCharacterInvisibleInDb(Connection conn, int characterId, long accountId)
      throws SQLException {
    if (!hasTable(conn, "p12_player_preferences")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_player_preferences pref "
            + "JOIN game_character ch ON ch.id=pref.character_id AND ch.delete_at IS NULL "
            + "WHERE (pref.character_id=? OR ch.account_id=?) "
            + "AND pref.pref_key IN " + INVISIBLE_KEYS_SQL
            + " AND LOWER(pref.pref_value) IN ('true','1','on') LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean isAccountInvisibleInDb(Connection conn, long accountId) throws SQLException {
    if (!hasTable(conn, "p12_player_preferences")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_player_preferences pref "
            + "JOIN game_character ch ON ch.id=pref.character_id AND ch.delete_at IS NULL "
            + "WHERE ch.account_id=? AND pref.pref_key IN " + INVISIBLE_KEYS_SQL
            + " AND LOWER(pref.pref_value) IN ('true','1','on') LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static Optional<IdentityRow> findCharacterById(Connection conn, int characterId)
      throws SQLException {
    if (!hasTable(conn, "game_character") || !hasTable(conn, "account")) {
      return Optional.empty();
    }
    String sql =
        """
        SELECT ch.id, ch.account_id, ch.name, a.login
        FROM game_character ch
        JOIN account a ON a.id=ch.account_id AND a.banned=0
        WHERE ch.id=? AND ch.delete_at IS NULL
        LIMIT 1
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      return readSingleIdentity(ps);
    }
  }

  static Optional<IdentityRow> findCharacterByName(Connection conn, String name)
      throws SQLException {
    if (!hasTable(conn, "game_character") || !hasTable(conn, "account")) {
      return Optional.empty();
    }
    String sql =
        """
        SELECT ch.id, ch.account_id, ch.name, a.login
        FROM game_character ch
        JOIN account a ON a.id=ch.account_id AND a.banned=0
        WHERE ch.name=? AND ch.delete_at IS NULL
        LIMIT 1
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, name);
      return readSingleIdentity(ps);
    }
  }

  static long findAccountIdByLogin(Connection conn, String login) throws SQLException {
    if (!hasTable(conn, "account")) {
      return -1L;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT id FROM account WHERE login=? AND banned=0 LIMIT 1")) {
      ps.setString(1, login);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  static boolean accountExists(Connection conn, long accountId) throws SQLException {
    if (!hasTable(conn, "account")) {
      return false;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM account WHERE id=? AND banned=0 LIMIT 1")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasBestFriendEdge(
      Connection conn, long fromAccountId, long toAccountId, boolean isolatedTable)
      throws SQLException {
    String sql = isolatedTable
        ? """
          SELECT 1 FROM p12_best_friend_relation rel
          JOIN game_character ch ON ch.id=rel.character_id
          JOIN account fromAcct ON fromAcct.id=ch.account_id AND fromAcct.banned=0
          JOIN account targetAcct ON targetAcct.login=rel.target_login AND targetAcct.banned=0
          WHERE ch.account_id=? AND targetAcct.id=?
          LIMIT 1
          """
        : """
          SELECT 1 FROM p12_friend_relation rel
          JOIN game_character ch ON ch.id=rel.character_id
          JOIN account fromAcct ON fromAcct.id=ch.account_id AND fromAcct.banned=0
          JOIN account targetAcct ON targetAcct.login=rel.target_name AND targetAcct.banned=0
          WHERE ch.account_id=? AND targetAcct.id=? AND rel.relation_type='BEST_FRIEND'
          LIMIT 1
          """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, fromAccountId);
      ps.setLong(2, toAccountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static boolean isBlockedInSocialBlockTable(Connection conn, long accountA, long accountB)
      throws SQLException {
    SchemaSnapshot schema = loadSchema(conn);
    if (!schema.hasTable("p12_social_block")) {
      return false;
    }
    String[] cols = schema.socialBlockColumns();
    if (cols == null) {
      long hits = UNKNOWN_SOCIAL_BLOCK_SCHEMA_COUNT.incrementAndGet();
      if (hits == 1L) {
        log.warn("[l020] p12_social_block exists with unrecognized columns; failing closed");
      }
      return true;
    }
    String sql = "SELECT 1 FROM p12_social_block WHERE (" + cols[0] + "=? AND " + cols[1]
        + "=?) OR (" + cols[0] + "=? AND " + cols[1] + "=?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountA);
      ps.setLong(2, accountB);
      ps.setLong(3, accountB);
      ps.setLong(4, accountA);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String[] resolveSocialBlockColumns(Connection conn) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(p12_social_block)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        cols.add(rs.getString("name"));
      }
    }
    if (cols.contains("blocker_account_id") && cols.contains("blocked_account_id")) {
      return new String[] {"blocker_account_id", "blocked_account_id"};
    }
    if (cols.contains("account_id") && cols.contains("target_account_id")) {
      return new String[] {"account_id", "target_account_id"};
    }
    return null;
  }

  private static Optional<IdentityRow> readSingleIdentity(PreparedStatement ps)
      throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return Optional.empty();
      }
      return Optional.of(new IdentityRow(
          rs.getInt(1), rs.getLong(2), rs.getString(3), rs.getString(4)));
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    return loadSchema(conn).hasTable(tableName);
  }

  private static SchemaSnapshot loadSchema(Connection conn) throws SQLException {
    String urlKey = resolveSharedUrlKey(conn);
    if (urlKey != null) {
      SchemaSnapshot cached = URL_SCHEMA_CACHE.get(urlKey);
      if (cached != null) {
        return cached;
      }
      SchemaSnapshot probed = probeSchema(conn);
      if (URL_SCHEMA_CACHE.size() >= MAX_URL_CACHE_ENTRIES) {
        URL_SCHEMA_CACHE.clear();
      }
      SchemaSnapshot existing = URL_SCHEMA_CACHE.putIfAbsent(urlKey, probed);
      return existing != null ? existing : probed;
    }
    synchronized (CONNECTION_SCHEMA_CACHE) {
      SchemaSnapshot cached = CONNECTION_SCHEMA_CACHE.get(conn);
      if (cached != null) {
        return cached;
      }
      SchemaSnapshot probed = probeSchema(conn);
      CONNECTION_SCHEMA_CACHE.put(conn, probed);
      return probed;
    }
  }

  private static SchemaSnapshot probeSchema(Connection conn) throws SQLException {
    SCHEMA_PROBE_COUNT.incrementAndGet();
    Set<String> tables = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(
            "SELECT name FROM sqlite_schema WHERE type='table'");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        tables.add(rs.getString(1));
      }
    }
    String[] blockCols = tables.contains("p12_social_block")
        ? resolveSocialBlockColumns(conn)
        : null;
    return new SchemaSnapshot(Set.copyOf(tables), blockCols);
  }

  private static String resolveSharedUrlKey(Connection conn) {
    try {
      DatabaseMetaData meta = conn.getMetaData();
      String url = meta == null ? null : meta.getURL();
      if (url == null || url.isBlank()) {
        return null;
      }
      String trimmed = url.trim();
      if ("jdbc:sqlite::memory:".equalsIgnoreCase(trimmed)
          || "jdbc:sqlite:".equalsIgnoreCase(trimmed)) {
        return null;
      }
      return trimmed;
    } catch (SQLException ignored) {
      return null;
    }
  }
}
