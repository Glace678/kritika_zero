/* 【模块职责】封装账号级黑名单与禁言全生命周期防逃逸判定、改名冲突安全合并及物理删角前锚点快照。
 * 【上游入口与下游输出】供 FriendLedger、P12TownRenameGivenNameService、CharacterDao 与 ChatAudience 接线；读写延迟创建的账号影子表。
 * 【线程模型与不变量】无共享可变状态，仅使用调用方连接或 Database.open()；改名冲突强制 BLOCKED 优先，SQLite 异常严格 Fail-Closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改判定或影子表结构后运行 org.jfzr.redteam.fuzz.L074_ChatWhisperChannelFuzzTest 验证。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L074_IdentityLifecycleGuard {
  public static final String MUTE_ANCHOR_TABLE = "l074_account_mute_anchors";
  public static final String BLOCK_ANCHOR_TABLE = "l074_account_block_anchors";

  private static final Logger log = LoggerFactory.getLogger(L074_IdentityLifecycleGuard.class);

  private static final String CREATE_MUTE_ANCHORS_SQL =
      "CREATE TABLE IF NOT EXISTS "
          + MUTE_ANCHOR_TABLE
          + " ("
          + "account_id INTEGER PRIMARY KEY, "
          + "mute_until INTEGER NOT NULL, "
          + "source_character_id INTEGER NOT NULL, "
          + "updated_at INTEGER NOT NULL, "
          + "updated_by TEXT NOT NULL DEFAULT '')";

  private static final String CREATE_BLOCK_ANCHORS_SQL =
      "CREATE TABLE IF NOT EXISTS "
          + BLOCK_ANCHOR_TABLE
          + " ("
          + "blocker_account_id INTEGER NOT NULL, "
          + "blocked_account_id INTEGER NOT NULL, "
          + "source_character_id INTEGER NOT NULL, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (blocker_account_id, blocked_account_id))";

  private L074_IdentityLifecycleGuard() {}

  public static boolean isBlockedBetweenAccountsIgnoreSoftDelete(
      Database db, long accountA, long accountB) {
    if (accountA <= 0L || accountB <= 0L || accountA == accountB) {
      return false;
    }
    if (db == null) {
      log.warn("[L074] Fail-closed block check: database is null");
      return true;
    }
    try (Connection conn = db.open()) {
      return isBlockedBetweenAccountsIgnoreSoftDelete(conn, accountA, accountB);
    } catch (SQLException ex) {
      log.warn(
          "[L074] Fail-closed block check failed for accounts ({}, {}): {}",
          accountA,
          accountB,
          ex.getMessage());
      return true;
    }
  }

  public static boolean isBlockedBetweenAccountsIgnoreSoftDelete(
      Connection conn, long accountA, long accountB) {
    if (accountA <= 0L || accountB <= 0L || accountA == accountB) {
      return false;
    }
    if (conn == null) {
      log.warn("[L074] Fail-closed block check: connection is null");
      return true;
    }
    try {
      if (hasBlockAnchor(conn, accountA, accountB)) {
        return true;
      }
      if (!tableExists(conn, "p12_friend_relation") || !tableExists(conn, "game_character")) {
        return false;
      }
      return hasLiveBlockRelation(conn, accountA, accountB)
          || hasLiveBlockRelation(conn, accountB, accountA);
    } catch (SQLException ex) {
      log.warn(
          "[L074] Fail-closed block check SQL error for accounts ({}, {}): {}",
          accountA,
          accountB,
          ex.getMessage());
      return true;
    }
  }

  public static int resolveRenameRelationMerge(
      Connection conn, String oldName, String newName, long now) throws SQLException {
    if (conn == null) {
      throw new SQLException("L074 rename relation merge requires a non-null connection");
    }
    if (oldName == null || oldName.isBlank() || newName == null || newName.isBlank()) {
      return 0;
    }
    if (oldName.equals(newName) || !tableExists(conn, "p12_friend_relation")) {
      return 0;
    }
    int changes = upgradeCollidingTargetToBlocked(conn, oldName, newName, now);
    changes += deleteRedundantOldCollisions(conn, oldName, newName);
    changes += renameRemainingOldRows(conn, oldName, newName, now);
    return changes;
  }

  public static void snapshotBeforePurge(Connection conn, long charId, long accountId)
      throws SQLException {
    snapshotBeforePurge(conn, charId, accountId, AdminSupport.now());
  }

  public static void snapshotBeforePurge(
      Connection conn, long charId, long accountId, long nowSeconds) throws SQLException {
    if (conn == null) {
      throw new SQLException("L074 purge snapshot requires a non-null connection");
    }
    if (charId <= 0L || accountId <= 0L) {
      return;
    }
    ensureShadowTables(conn);
    snapshotActiveMute(conn, charId, accountId, nowSeconds);
    snapshotBlockRelationsAndCleanStale(conn, charId, accountId, nowSeconds);
  }

  public static boolean isAccountSilencedWithAnchors(Database db, long accountId) {
    return isAccountSilencedWithAnchors(db, accountId, AdminSupport.now());
  }

  public static boolean isAccountSilencedWithAnchors(
      Database db, long accountId, long nowSeconds) {
    if (accountId <= 0L) {
      return false;
    }
    if (db == null) {
      log.warn("[L074] Fail-closed mute check: database is null");
      return true;
    }
    try (Connection conn = db.open()) {
      return isAccountSilencedWithAnchors(conn, accountId, nowSeconds);
    } catch (SQLException ex) {
      log.warn(
          "[L074] Fail-closed mute check failed for account={}: {}", accountId, ex.getMessage());
      return true;
    }
  }

  public static boolean isAccountSilencedWithAnchors(
      Connection conn, long accountId, long nowSeconds) {
    if (accountId <= 0L) {
      return false;
    }
    if (conn == null) {
      log.warn("[L074] Fail-closed mute check: connection is null");
      return true;
    }
    try {
      if (hasActiveMuteAnchor(conn, accountId, nowSeconds)) {
        return true;
      }
      return hasLiveAccountMute(conn, accountId, nowSeconds);
    } catch (SQLException ex) {
      log.warn(
          "[L074] Fail-closed mute check SQL error for account={}: {}", accountId, ex.getMessage());
      return true;
    }
  }

  public static void ensureShadowTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_MUTE_ANCHORS_SQL);
      st.execute(CREATE_BLOCK_ANCHORS_SQL);
    }
  }

  private static boolean hasBlockAnchor(Connection conn, long accountA, long accountB)
      throws SQLException {
    if (!tableExists(conn, BLOCK_ANCHOR_TABLE)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM "
            + BLOCK_ANCHOR_TABLE
            + " WHERE (blocker_account_id = ? AND blocked_account_id = ?) "
            + "OR (blocker_account_id = ? AND blocked_account_id = ?) LIMIT 1";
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

  private static boolean hasLiveBlockRelation(
      Connection conn, long blockerAccountId, long blockedAccountId) throws SQLException {
    String sql =
        "SELECT 1 FROM game_character blocker "
            + "JOIN p12_friend_relation rel "
            + "ON rel.character_id = blocker.id AND rel.relation_type = 'BLOCKED' "
            + "JOIN game_character blocked ON blocked.account_id = ? "
            + "WHERE blocker.account_id = ? AND rel.target_name = blocked.name LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, blockedAccountId);
      ps.setLong(2, blockerAccountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int upgradeCollidingTargetToBlocked(
      Connection conn, String oldName, String newName, long now) throws SQLException {
    String sql =
        "UPDATE p12_friend_relation "
            + "SET relation_type = 'BLOCKED', memo = '', updated_at = ? "
            + "WHERE target_name = ? AND relation_type NOT IN ('BLOCKED', 'BEST_FRIEND') "
            + "AND EXISTS (SELECT 1 FROM p12_friend_relation old_rel "
            + "WHERE old_rel.character_id = p12_friend_relation.character_id "
            + "AND old_rel.target_name = ? AND old_rel.relation_type = 'BLOCKED')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setString(2, newName);
      ps.setString(3, oldName);
      return ps.executeUpdate();
    }
  }

  private static int deleteRedundantOldCollisions(Connection conn, String oldName, String newName)
      throws SQLException {
    String sql =
        "DELETE FROM p12_friend_relation "
            + "WHERE target_name = ? AND relation_type != 'BEST_FRIEND' "
            + "AND EXISTS (SELECT 1 FROM p12_friend_relation dup "
            + "WHERE dup.character_id = p12_friend_relation.character_id AND dup.target_name = ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, oldName);
      ps.setString(2, newName);
      return ps.executeUpdate();
    }
  }

  private static int renameRemainingOldRows(
      Connection conn, String oldName, String newName, long now) throws SQLException {
    String sql =
        "UPDATE p12_friend_relation SET target_name = ?, updated_at = ? "
            + "WHERE target_name = ? AND relation_type != 'BEST_FRIEND'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, newName);
      ps.setLong(2, now);
      ps.setString(3, oldName);
      return ps.executeUpdate();
    }
  }

  private static void snapshotActiveMute(
      Connection conn, long charId, long accountId, long nowSeconds) throws SQLException {
    if (!tableExists(conn, "p9_character_mutes")) {
      return;
    }
    String sql =
        "INSERT INTO "
            + MUTE_ANCHOR_TABLE
            + " (account_id, mute_until, source_character_id, updated_at, updated_by) "
            + "SELECT ?, m.mute_until, m.character_id, m.updated_at, m.updated_by "
            + "FROM p9_character_mutes m WHERE m.character_id = ? AND m.mute_until > ? "
            + "ON CONFLICT(account_id) DO UPDATE SET "
            + "mute_until = MAX("
            + MUTE_ANCHOR_TABLE
            + ".mute_until, excluded.mute_until), "
            + "source_character_id = CASE WHEN excluded.mute_until >= "
            + MUTE_ANCHOR_TABLE
            + ".mute_until THEN excluded.source_character_id ELSE "
            + MUTE_ANCHOR_TABLE
            + ".source_character_id END, "
            + "updated_at = MAX("
            + MUTE_ANCHOR_TABLE
            + ".updated_at, excluded.updated_at), "
            + "updated_by = CASE WHEN excluded.mute_until >= "
            + MUTE_ANCHOR_TABLE
            + ".mute_until THEN excluded.updated_by ELSE "
            + MUTE_ANCHOR_TABLE
            + ".updated_by END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, charId);
      ps.setLong(3, nowSeconds);
      ps.executeUpdate();
    }
  }

  private static void snapshotBlockRelationsAndCleanStale(
      Connection conn, long charId, long accountId, long nowSeconds) throws SQLException {
    if (!tableExists(conn, "p12_friend_relation") || !tableExists(conn, "game_character")) {
      return;
    }
    String purgedName = findCharacterName(conn, charId, accountId);
    snapshotOutgoingBlocks(conn, charId, accountId, nowSeconds);
    if (purgedName != null && !purgedName.isBlank()) {
      snapshotIncomingBlocks(conn, charId, accountId, purgedName, nowSeconds);
    }
    cleanupPurgedFriendRows(conn, charId, purgedName);
  }

  private static String findCharacterName(Connection conn, long charId, long accountId)
      throws SQLException {
    String sql = "SELECT name FROM game_character WHERE id = ? AND account_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void snapshotOutgoingBlocks(
      Connection conn, long charId, long accountId, long nowSeconds) throws SQLException {
    String sql =
        "INSERT INTO "
            + BLOCK_ANCHOR_TABLE
            + " (blocker_account_id, blocked_account_id, source_character_id, updated_at) "
            + "SELECT DISTINCT ?, target.account_id, ?, ? "
            + "FROM p12_friend_relation rel "
            + "JOIN game_character target ON target.name = rel.target_name "
            + "WHERE rel.character_id = ? AND rel.relation_type = 'BLOCKED' "
            + "AND target.account_id > 0 AND target.account_id != ? "
            + "ON CONFLICT(blocker_account_id, blocked_account_id) DO UPDATE SET "
            + "updated_at = MAX("
            + BLOCK_ANCHOR_TABLE
            + ".updated_at, excluded.updated_at)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, charId);
      ps.setLong(3, nowSeconds);
      ps.setLong(4, charId);
      ps.setLong(5, accountId);
      ps.executeUpdate();
    }
  }

  private static void snapshotIncomingBlocks(
      Connection conn, long charId, long accountId, String purgedName, long nowSeconds)
      throws SQLException {
    String sql =
        "INSERT INTO "
            + BLOCK_ANCHOR_TABLE
            + " (blocker_account_id, blocked_account_id, source_character_id, updated_at) "
            + "SELECT DISTINCT blocker.account_id, ?, ?, ? "
            + "FROM p12_friend_relation rel "
            + "JOIN game_character blocker ON blocker.id = rel.character_id "
            + "WHERE rel.target_name = ? AND rel.relation_type = 'BLOCKED' "
            + "AND blocker.account_id > 0 AND blocker.account_id != ? "
            + "ON CONFLICT(blocker_account_id, blocked_account_id) DO UPDATE SET "
            + "updated_at = MAX("
            + BLOCK_ANCHOR_TABLE
            + ".updated_at, excluded.updated_at)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, charId);
      ps.setLong(3, nowSeconds);
      ps.setString(4, purgedName);
      ps.setLong(5, accountId);
      ps.executeUpdate();
    }
  }

  private static void cleanupPurgedFriendRows(Connection conn, long charId, String purgedName)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("DELETE FROM p12_friend_relation WHERE character_id = ?")) {
      ps.setLong(1, charId);
      ps.executeUpdate();
    }
    if (purgedName == null || purgedName.isBlank()) {
      return;
    }
    String sql =
        "DELETE FROM p12_friend_relation "
            + "WHERE target_name = ? AND relation_type = 'BLOCKED' "
            + "AND NOT EXISTS (SELECT 1 FROM game_character other "
            + "WHERE other.id != ? AND other.name = ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, purgedName);
      ps.setLong(2, charId);
      ps.setString(3, purgedName);
      ps.executeUpdate();
    }
  }

  private static boolean hasActiveMuteAnchor(Connection conn, long accountId, long nowSeconds)
      throws SQLException {
    if (!tableExists(conn, MUTE_ANCHOR_TABLE)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM "
            + MUTE_ANCHOR_TABLE
            + " WHERE account_id = ? AND mute_until > ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, nowSeconds);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasLiveAccountMute(Connection conn, long accountId, long nowSeconds)
      throws SQLException {
    if (!tableExists(conn, "p9_character_mutes") || !tableExists(conn, "game_character")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM game_character sibling "
            + "JOIN p9_character_mutes m ON m.character_id = sibling.id "
            + "WHERE sibling.account_id = ? AND m.mute_until > ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, nowSeconds);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
