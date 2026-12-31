// 【模块职责】封装 L085_RaidLootEscrowGuard 所需的 SQLite DDL 与团本/待领表读写辅助操作。
// 【上游入口与下游输出】仅由 org.jfzr.redteam.guards.L085_RaidLootEscrowGuard 调用，共享同一连接与事务边界。
// 【线程模型与不变量】无状态包私有辅助类；所有写操作在调用方 runAtomic 事务内执行，只读查询绝不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 SQL 列或约束后运行 WorldBossRaidRewardRaceTest 与 L085_RaidLootEscrowGuardTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.redteam.guards.L085_RaidLootEscrowGuard.PendingLootEntry;

final class L085_RaidLootEscrowStore {
  static final String PENDING_TABLE = "l085_raid_pending_loot";
  static final String STATUS_PENDING = "PENDING";
  static final String STATUS_CLAIMED = "CLAIMED";
  static final String ITEM_GRANT_SAVEPOINT = "l085_item_grant";

  private static final String CREATE_PENDING_LOOT_DDL =
      "CREATE TABLE IF NOT EXISTS " + PENDING_TABLE + " ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "raid_serial INTEGER NOT NULL, "
          + "region_id TEXT NOT NULL, "
          + "week_key TEXT NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "boss_item_id TEXT NOT NULL, "
          + "boss_item_qty INTEGER NOT NULL, "
          + "status TEXT NOT NULL, "
          + "created_at INTEGER NOT NULL, "
          + "claimed_at INTEGER NOT NULL DEFAULT 0, "
          + "UNIQUE(raid_serial, character_id, week_key, boss_item_id))";

  record RaidHeader(String regionId, String state, int currentPhase, int maxPhases) {}

  record PendingItemRow(long id, String bossItemId, int bossItemQty) {}

  private L085_RaidLootEscrowStore() {}

  static void ensureSchema(Connection conn) throws SQLException {
    execSql(conn, CREATE_PENDING_LOOT_DDL);
  }

  static RaidHeader queryRaidHeader(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT region_id, state, current_phase, max_phases FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RaidHeader(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
      }
    }
  }

  static List<Integer> loadContributingMemberIds(Connection conn, int raidSerial)
      throws SQLException {
    List<Integer> ids = new ArrayList<>();
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND damage_dealt > 0 AND member_state = 1 ORDER BY character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  static boolean isLockedOut(Connection conn, int characterId, String regionId, String weekKey)
      throws SQLException {
    if (hasMultiRaidLock(conn, characterId, regionId, weekKey)) {
      return true;
    }
    return hasSoloRaidLock(conn, characterId, regionId, weekKey);
  }

  private static boolean hasMultiRaidLock(
      Connection conn, int characterId, String regionId, String weekKey) throws SQLException {
    if (!tableExists(conn, "raid_weekly_lockout")) {
      return false;
    }
    String sql = "SELECT clear_count FROM raid_weekly_lockout "
        + "WHERE character_id=? AND region_id=? AND week_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static boolean hasSoloRaidLock(
      Connection conn, int characterId, String regionId, String weekKey) throws SQLException {
    if (!tableExists(conn, "p9_solo_raid_weekly_lock")) {
      return false;
    }
    String sql = "SELECT 1 FROM p9_solo_raid_weekly_lock "
        + "WHERE character_id=? AND region_id=? AND week_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static void upsertLockout(
      Connection conn, int characterId, String regionId, String weekKey, int raidSerial, long now)
      throws SQLException {
    String sql = "INSERT INTO raid_weekly_lockout(character_id,region_id,week_key,clear_count,"
        + "last_raid_serial,cleared_at) VALUES(?,?,?,1,?,?) "
        + "ON CONFLICT(character_id,region_id,week_key) DO UPDATE SET "
        + "clear_count=clear_count+1, last_raid_serial=excluded.last_raid_serial, "
        + "cleared_at=excluded.cleared_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setInt(4, raidSerial);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
    execSql(conn,
        "CREATE TABLE IF NOT EXISTS p9_solo_raid_weekly_lock ("
            + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
            + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
    String soloSql = "INSERT OR IGNORE INTO p9_solo_raid_weekly_lock("
        + "character_id,region_id,week_key,cleared_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(soloSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setLong(4, now / 1000L);
      ps.executeUpdate();
    }
  }

  static void insertLootLog(
      Connection conn, int raidSerial, String regionId, String weekKey,
      int characterId, long gold, long dia, String itemId, long now) throws SQLException {
    String sql = "INSERT INTO raid_loot_log(raid_serial,region_id,week_key,character_id,"
        + "gold_reward,dia_reward,item_id,granted_at) VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setInt(4, characterId);
      ps.setLong(5, gold);
      ps.setLong(6, dia);
      ps.setString(7, itemId == null ? "" : itemId);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static void creditWalletIfPresent(Connection conn, int characterId, long gold, long dia)
      throws SQLException {
    if (!tableExists(conn, "game_character")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE game_character SET gold=gold+?, dia=dia+? WHERE id=?")) {
      ps.setLong(1, Math.max(0L, gold));
      ps.setLong(2, Math.max(0L, dia));
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  static void markRaidCleared(Connection conn, int raidSerial, long now) throws SQLException {
    String sql = "UPDATE raid_instance SET state='CLEARED', current_phase=max_phases, updated_at=? "
        + "WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }

  static void insertPendingLoot(
      Connection conn, int raidSerial, String regionId, String weekKey,
      int characterId, String bossItemId, int bossItemQty, long now) throws SQLException {
    String sql = "INSERT OR IGNORE INTO " + PENDING_TABLE
        + "(raid_serial, region_id, week_key, character_id, boss_item_id, boss_item_qty, "
        + "status, created_at, claimed_at) VALUES(?,?,?,?,?,?,?,?,0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setInt(4, characterId);
      ps.setString(5, bossItemId);
      ps.setInt(6, bossItemQty);
      ps.setString(7, STATUS_PENDING);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static List<PendingItemRow> queryPendingItemsForClaim(
      Connection conn, int characterId, int raidSerial) throws SQLException {
    String sql = "SELECT id, boss_item_id, boss_item_qty FROM " + PENDING_TABLE
        + " WHERE character_id=? AND raid_serial=? AND status=? ORDER BY id ASC";
    List<PendingItemRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, raidSerial);
      ps.setString(3, STATUS_PENDING);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new PendingItemRow(rs.getLong(1), rs.getString(2), rs.getInt(3)));
        }
      }
    }
    return rows;
  }

  static boolean markPendingClaimed(Connection conn, long pendingId, long now)
      throws SQLException {
    String sql = "UPDATE " + PENDING_TABLE + " SET status=?, claimed_at=? WHERE id=? AND status=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STATUS_CLAIMED);
      ps.setLong(2, now);
      ps.setLong(3, pendingId);
      ps.setString(4, STATUS_PENDING);
      return ps.executeUpdate() == 1;
    }
  }

  static List<PendingLootEntry> queryPendingEntries(Connection conn, int characterId)
      throws SQLException {
    if (!tableExists(conn, PENDING_TABLE)) {
      return List.of();
    }
    String sql = "SELECT id, raid_serial, region_id, week_key, character_id, boss_item_id, "
        + "boss_item_qty, status, created_at, claimed_at FROM " + PENDING_TABLE
        + " WHERE character_id=? AND status=? ORDER BY id ASC";
    List<PendingLootEntry> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, STATUS_PENDING);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          entries.add(new PendingLootEntry(
              rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getInt(5),
              rs.getString(6), rs.getInt(7), rs.getString(8), rs.getLong(9), rs.getLong(10)));
        }
      }
    }
    return List.copyOf(entries);
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static void execSql(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  static void rollbackAndReleaseSavepoint(Connection conn) throws SQLException {
    execSql(conn, "ROLLBACK TO SAVEPOINT " + ITEM_GRANT_SAVEPOINT);
    execSql(conn, "RELEASE SAVEPOINT " + ITEM_GRANT_SAVEPOINT);
  }

  static void cleanupSavepointOnError(Connection conn, Throwable failure) {
    try {
      rollbackAndReleaseSavepoint(conn);
    } catch (SQLException cleanupFailure) {
      failure.addSuppressed(cleanupFailure);
    }
  }
}
