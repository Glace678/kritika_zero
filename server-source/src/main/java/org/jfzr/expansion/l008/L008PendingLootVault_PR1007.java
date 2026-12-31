// 【模块职责】管理满包兜底待领仓 l008_raid_pending_loot 的持久化、幂等补领与过期清理。
// 【上游入口与下游输出】L008RaidSettlementCoordinator_PR1007 满包转存，玩家清包后调用 claimPendingLoot 入包入账。
// 【线程模型与不变量】先条件更新 status='CLAIMED' 再发奖，遇 RewardInventory.Full 整事务回滚保 PENDING 零双发。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动补领事务顺序前须核验并发补领与满包回滚测试，绝不依赖 MailService。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;

/**
 * 团本满包待领兜底仓：不依赖 MailService，通过独立 SQLite 扩展表实现原子转存与幂等补领。
 */
public final class L008PendingLootVault_PR1007 {
  public static final String TABLE_PENDING_LOOT = "l008_raid_pending_loot";
  public static final String STATUS_PENDING = "PENDING";
  public static final String STATUS_CLAIMED = "CLAIMED";
  public static final String STATUS_EXPIRED = "EXPIRED";
  public static final long DEFAULT_TTL_MILLIS = 14L * 24L * 60L * 60L * 1000L;

  private static final String SCHEMA_DDL =
      "CREATE TABLE IF NOT EXISTS "
          + TABLE_PENDING_LOOT
          + " ("
          + "pending_id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "raid_serial INTEGER NOT NULL, "
          + "region_id TEXT NOT NULL, "
          + "week_key TEXT NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "gold_reward INTEGER NOT NULL, "
          + "dia_reward INTEGER NOT NULL, "
          + "item_id TEXT NOT NULL, "
          + "item_qty INTEGER NOT NULL, "
          + "status TEXT NOT NULL DEFAULT 'PENDING', "
          + "created_at INTEGER NOT NULL, "
          + "claimed_at INTEGER NOT NULL DEFAULT 0, "
          + "expires_at INTEGER NOT NULL, "
          + "UNIQUE(raid_serial, character_id))";

  public record PendingLootRecord(
      long pendingId,
      int raidSerial,
      String regionId,
      String weekKey,
      int characterId,
      long goldReward,
      long diaReward,
      String itemId,
      int itemQty,
      String status,
      long createdAt,
      long claimedAt,
      long expiresAt) {}

  public record ClaimResult(
      boolean claimed,
      String code,
      long pendingId,
      long goldReward,
      long diaReward,
      String itemId,
      int itemQty) {
    static ClaimResult fail(String code, long pendingId) {
      return new ClaimResult(false, code, pendingId, 0L, 0L, "", 0);
    }
  }

  private static final String ROLLBACK_INVENTORY_FULL = "l008_pending_inventory_full";

  private L008PendingLootVault_PR1007() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(SCHEMA_DDL);
    }
  }

  public static void ensureSchema(P12WaveStateDao dao) {
    if (dao == null) {
      return;
    }
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          return null;
        });
  }

  public static long stashPendingLoot(
      P12WaveStateDao dao,
      int raidSerial,
      String regionId,
      String weekKey,
      int characterId,
      long goldReward,
      long diaReward,
      String itemId,
      int itemQty) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return -1L;
    }
    ensureSchema(dao);
    long now = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn ->
            stashPendingLoot(
                conn,
                raidSerial,
                regionId,
                weekKey,
                characterId,
                goldReward,
                diaReward,
                itemId,
                itemQty,
                now,
                DEFAULT_TTL_MILLIS));
  }

  public static long stashPendingLoot(
      Connection conn,
      int raidSerial,
      String regionId,
      String weekKey,
      int characterId,
      long goldReward,
      long diaReward,
      String itemId,
      int itemQty,
      long nowMillis,
      long ttlMillis)
      throws SQLException {
    String safeRegion = regionId == null ? "" : regionId.trim();
    String safeWeek = weekKey == null ? "" : weekKey.trim();
    String safeItem = itemId == null ? "" : itemId.trim();
    int safeQty = safeItem.isEmpty() ? 0 : Math.max(0, itemQty);
    long expiresAt = nowMillis + Math.max(1L, ttlMillis);
    String insertSql =
        "INSERT OR IGNORE INTO "
            + TABLE_PENDING_LOOT
            + "(raid_serial, region_id, week_key, character_id, gold_reward, dia_reward, "
            + "item_id, item_qty, status, created_at, claimed_at, expires_at) "
            + "VALUES(?,?,?,?,?,?,?,?,?, ?, 0, ?)";
    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, safeRegion);
      ps.setString(3, safeWeek);
      ps.setInt(4, characterId);
      ps.setLong(5, Math.max(0L, goldReward));
      ps.setLong(6, Math.max(0L, diaReward));
      ps.setString(7, safeItem);
      ps.setInt(8, safeQty);
      ps.setString(9, STATUS_PENDING);
      ps.setLong(10, nowMillis);
      ps.setLong(11, expiresAt);
      ps.executeUpdate();
    }
    return queryPendingId(conn, raidSerial, characterId);
  }

  public static ClaimResult claimPendingLoot(
      P12WaveStateDao dao, int characterId, long pendingId) {
    return claimPendingLoot(dao, characterId, pendingId, System.currentTimeMillis());
  }

  public static ClaimResult claimPendingLoot(
      P12WaveStateDao dao, int characterId, long pendingId, long nowMillis) {
    if (dao == null || characterId <= 0 || pendingId <= 0L) {
      return ClaimResult.fail("INVALID_PARAM", pendingId);
    }
    ensureSchema(dao);
    try {
      return dao.runAtomic(true, conn -> claimAtomic(conn, characterId, pendingId, nowMillis));
    } catch (BusinessRejectionException rejected) {
      if (ROLLBACK_INVENTORY_FULL.equals(rejected.getMessage())) {
        return ClaimResult.fail("INVENTORY_FULL", pendingId);
      }
      throw rejected;
    }
  }

  public static List<PendingLootRecord> listPendingLoot(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return List.of();
    }
    return dao.runRead(conn -> listPendingLoot(conn, characterId));
  }

  public static PendingLootRecord findPendingLoot(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return null;
    }
    return dao.runRead(conn -> findByRaidAndCharacter(conn, raidSerial, characterId));
  }

  public static int expireStalePendingLoot(P12WaveStateDao dao, long nowMillis) {
    if (dao == null) {
      return 0;
    }
    return dao.runAtomic(
        true,
        conn -> {
          if (!L008RaidContributionLedger_PR1007.tableExists(conn, TABLE_PENDING_LOOT)) {
            return 0;
          }
          String sql =
              "UPDATE "
                  + TABLE_PENDING_LOOT
                  + " SET status=? WHERE status=? AND expires_at < ?";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, STATUS_EXPIRED);
            ps.setString(2, STATUS_PENDING);
            ps.setLong(3, nowMillis);
            return ps.executeUpdate();
          }
        });
  }

  private static ClaimResult claimAtomic(
      Connection conn, int characterId, long pendingId, long nowMillis) throws SQLException {
    PendingLootRecord row = loadByPendingId(conn, pendingId, characterId);
    if (row == null) {
      return ClaimResult.fail("NOT_FOUND", pendingId);
    }
    if (STATUS_CLAIMED.equals(row.status())) {
      return ClaimResult.fail("ALREADY_CLAIMED", pendingId);
    }
    if (STATUS_EXPIRED.equals(row.status()) || (row.expiresAt() > 0L && nowMillis > row.expiresAt())) {
      markExpired(conn, pendingId);
      return ClaimResult.fail("EXPIRED", pendingId);
    }
    if (!markClaimedIfPending(conn, pendingId, characterId, nowMillis)) {
      return ClaimResult.fail("ALREADY_CLAIMED", pendingId);
    }
    deliverPendingRewards(conn, characterId, row);
    return new ClaimResult(
        true,
        STATUS_CLAIMED,
        pendingId,
        row.goldReward(),
        row.diaReward(),
        row.itemId(),
        row.itemQty());
  }

  private static void deliverPendingRewards(
      Connection conn, int characterId, PendingLootRecord row) throws SQLException {
    if (!row.itemId().isEmpty() && row.itemQty() > 0) {
      try {
        RewardInventory.give(conn, characterId, row.itemId(), row.itemQty());
      } catch (RewardInventory.Full full) {
        throw new BusinessRejectionException(ROLLBACK_INVENTORY_FULL);
      } catch (SQLException failure) {
        throw failure;
      } catch (Exception failure) {
        throw new SQLException("Pending loot RewardInventory.give failed", failure);
      }
    }
    creditWalletIfPresent(conn, characterId, row.goldReward(), row.diaReward());
  }

  static void creditWalletIfPresent(Connection conn, int characterId, long gold, long dia)
      throws SQLException {
    if ((gold <= 0L && dia <= 0L)
        || !L008RaidContributionLedger_PR1007.tableExists(conn, "game_character")) {
      return;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold=gold+?, dia=dia+? WHERE id=?")) {
      ps.setLong(1, Math.max(0L, gold));
      ps.setLong(2, Math.max(0L, dia));
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  private static boolean markClaimedIfPending(
      Connection conn, long pendingId, int characterId, long nowMillis) throws SQLException {
    String sql =
        "UPDATE "
            + TABLE_PENDING_LOOT
            + " SET status=?, claimed_at=? WHERE pending_id=? AND character_id=? AND status=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STATUS_CLAIMED);
      ps.setLong(2, nowMillis);
      ps.setLong(3, pendingId);
      ps.setInt(4, characterId);
      ps.setString(5, STATUS_PENDING);
      return ps.executeUpdate() == 1;
    }
  }

  private static void markExpired(Connection conn, long pendingId) throws SQLException {
    String sql = "UPDATE " + TABLE_PENDING_LOOT + " SET status=? WHERE pending_id=? AND status=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, STATUS_EXPIRED);
      ps.setLong(2, pendingId);
      ps.setString(3, STATUS_PENDING);
      ps.executeUpdate();
    }
  }

  private static long queryPendingId(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql =
        "SELECT pending_id FROM "
            + TABLE_PENDING_LOOT
            + " WHERE raid_serial=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static PendingLootRecord loadByPendingId(
      Connection conn, long pendingId, int characterId) throws SQLException {
    String sql =
        "SELECT pending_id, raid_serial, region_id, week_key, character_id, "
            + "gold_reward, dia_reward, item_id, item_qty, status, created_at, claimed_at, expires_at "
            + "FROM "
            + TABLE_PENDING_LOOT
            + " WHERE pending_id=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, pendingId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readRecord(rs) : null;
      }
    }
  }

  private static PendingLootRecord findByRaidAndCharacter(
      Connection conn, int raidSerial, int characterId) throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, TABLE_PENDING_LOOT)) {
      return null;
    }
    String sql =
        "SELECT pending_id, raid_serial, region_id, week_key, character_id, "
            + "gold_reward, dia_reward, item_id, item_qty, status, created_at, claimed_at, expires_at "
            + "FROM "
            + TABLE_PENDING_LOOT
            + " WHERE raid_serial=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readRecord(rs) : null;
      }
    }
  }

  private static List<PendingLootRecord> listPendingLoot(Connection conn, int characterId)
      throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, TABLE_PENDING_LOOT)) {
      return List.of();
    }
    String sql =
        "SELECT pending_id, raid_serial, region_id, week_key, character_id, "
            + "gold_reward, dia_reward, item_id, item_qty, status, created_at, claimed_at, expires_at "
            + "FROM "
            + TABLE_PENDING_LOOT
            + " WHERE character_id=? AND status=? ORDER BY pending_id ASC";
    List<PendingLootRecord> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, STATUS_PENDING);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readRecord(rs));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static PendingLootRecord readRecord(ResultSet rs) throws SQLException {
    return new PendingLootRecord(
        rs.getLong(1),
        rs.getInt(2),
        rs.getString(3),
        rs.getString(4),
        rs.getInt(5),
        rs.getLong(6),
        rs.getLong(7),
        rs.getString(8),
        rs.getInt(9),
        rs.getString(10),
        rs.getLong(11),
        rs.getLong(12),
        rs.getLong(13));
  }
}
