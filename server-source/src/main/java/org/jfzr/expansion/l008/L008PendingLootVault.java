// 【模块职责】管理满包待领兜底仓（l008_raid_pending_loot），实现原子落盘、幂等补领与过期清理。
// 【上游入口与下游输出】L008RaidSettlementCoordinator 写入待领记录；玩家清理背包后调用 claimPendingLoot 入包并入账。
// 【线程模型与不变量】全部变更走 BEGIN IMMEDIATE 事务；先条件更新 CLAIMED 再发物，遇满包整事务回滚保 PENDING。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁依赖 MailService；变更事务或幂等逻辑后运行 L008ContributionAndPendingLootTest。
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L008PendingLootVault {
  private static final Logger log = LoggerFactory.getLogger(L008PendingLootVault.class);
  public static final String TABLE_PENDING_LOOT = "l008_raid_pending_loot";
  public static final String STATUS_PENDING = "PENDING";
  public static final String STATUS_CLAIMED = "CLAIMED";
  public static final String STATUS_EXPIRED = "EXPIRED";
  public static final long DEFAULT_TTL_MS = 14L * 24L * 60L * 60L * 1000L;

  private static final String ROLLBACK_INVENTORY_FULL = "L008_PENDING_INVENTORY_FULL";

  private static final String DDL_PENDING_LOOT =
      "CREATE TABLE IF NOT EXISTS l008_raid_pending_loot ("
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

  private static final String SELECT_COLUMNS =
      "pending_id, raid_serial, region_id, week_key, character_id, gold_reward, dia_reward, "
          + "item_id, item_qty, status, created_at, claimed_at, expires_at";

  private L008PendingLootVault() {}

  public record PendingLootEntry(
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

  public record ClaimOutcome(boolean claimed, String code, PendingLootEntry entry) {}

  @FunctionalInterface
  public interface WalletSyncCallback {
    void onWalletCredited(int characterId, long goldDelta, long diaDelta, PendingLootEntry entry);
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_PENDING_LOOT);
    }
  }

  public static PendingLootEntry depositPendingLoot(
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
      throw new BusinessRejectionException("Invalid pending loot deposit parameters");
    }
    long nowMs = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn ->
            depositPendingLoot(
                conn,
                raidSerial,
                regionId,
                weekKey,
                characterId,
                goldReward,
                diaReward,
                itemId,
                itemQty,
                nowMs,
                DEFAULT_TTL_MS));
  }

  public static PendingLootEntry depositPendingLoot(
      Connection conn,
      int raidSerial,
      String regionId,
      String weekKey,
      int characterId,
      long goldReward,
      long diaReward,
      String itemId,
      int itemQty,
      long nowMs,
      long ttlMs)
      throws SQLException {
    ensureSchema(conn);
    String safeRegion = regionId == null ? "" : regionId.trim();
    String safeWeek = weekKey == null ? "" : weekKey.trim();
    String safeItem = itemId == null ? "" : itemId.trim();
    int safeQty = safeItem.isEmpty() ? 0 : Math.max(0, itemQty);
    long effectiveTtl = ttlMs > 0L ? ttlMs : DEFAULT_TTL_MS;
    long expiresAt = Long.MAX_VALUE - nowMs < effectiveTtl ? Long.MAX_VALUE : nowMs + effectiveTtl;
    String sql =
        "INSERT OR IGNORE INTO l008_raid_pending_loot("
            + "raid_serial, region_id, week_key, character_id, gold_reward, dia_reward, "
            + "item_id, item_qty, status, created_at, claimed_at, expires_at) "
            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, 0, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, safeRegion);
      ps.setString(3, safeWeek);
      ps.setInt(4, characterId);
      ps.setLong(5, Math.max(0L, goldReward));
      ps.setLong(6, Math.max(0L, diaReward));
      ps.setString(7, safeItem);
      ps.setInt(8, safeQty);
      ps.setLong(9, nowMs);
      ps.setLong(10, expiresAt);
      ps.executeUpdate();
    }
    return findByRaidAndCharacter(conn, raidSerial, characterId);
  }

  public static ClaimOutcome claimPendingLoot(
      P12WaveStateDao dao, int characterId, long pendingId) {
    return claimPendingLoot(dao, characterId, pendingId, System.currentTimeMillis(), null);
  }

  public static ClaimOutcome claimPendingLoot(
      P12WaveStateDao dao, int characterId, long pendingId, long nowMs) {
    return claimPendingLoot(dao, characterId, pendingId, nowMs, null);
  }

  public static ClaimOutcome claimPendingLoot(
      P12WaveStateDao dao,
      int characterId,
      long pendingId,
      WalletSyncCallback walletSyncCallback) {
    return claimPendingLoot(
        dao, characterId, pendingId, System.currentTimeMillis(), walletSyncCallback);
  }

  public static ClaimOutcome claimPendingLoot(
      P12WaveStateDao dao,
      int characterId,
      long pendingId,
      long nowMs,
      WalletSyncCallback walletSyncCallback) {
    if (dao == null || characterId <= 0 || pendingId <= 0L) {
      return new ClaimOutcome(false, "INVALID_PARAMS", null);
    }
    ClaimOutcome outcome;
    try {
      outcome = dao.runAtomic(true, conn -> claimInTransaction(conn, characterId, pendingId, nowMs));
    } catch (BusinessRejectionException rejected) {
      if (ROLLBACK_INVENTORY_FULL.equals(rejected.getMessage())) {
        PendingLootEntry current = findById(dao, characterId, pendingId);
        return new ClaimOutcome(false, "INVENTORY_FULL", current);
      }
      throw rejected;
    }
    if (outcome != null && outcome.claimed() && outcome.entry() != null && walletSyncCallback != null) {
      notifyWalletSynced(walletSyncCallback, characterId, outcome.entry());
    }
    return outcome;
  }

  private static void notifyWalletSynced(
      WalletSyncCallback callback, int characterId, PendingLootEntry entry) {
    try {
      callback.onWalletCredited(characterId, entry.goldReward(), entry.diaReward(), entry);
    } catch (RuntimeException failure) {
      log.warn(
          "[l008] WalletSyncCallback failed after pending loot claim char={} pendingId={}",
          characterId,
          entry.pendingId(),
          failure);
    }
  }

  private static ClaimOutcome claimInTransaction(
      Connection conn, int characterId, long pendingId, long nowMs) throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, TABLE_PENDING_LOOT)) {
      return new ClaimOutcome(false, "NOT_FOUND", null);
    }
    PendingLootEntry entry = findById(conn, characterId, pendingId);
    if (entry == null) {
      return new ClaimOutcome(false, "NOT_FOUND", null);
    }
    if (!STATUS_PENDING.equals(entry.status())) {
      String code = STATUS_EXPIRED.equals(entry.status()) ? "EXPIRED" : "ALREADY_CLAIMED";
      return new ClaimOutcome(false, code, entry);
    }
    if (entry.expiresAt() > 0L && nowMs > entry.expiresAt()) {
      markExpired(conn, pendingId, characterId);
      return new ClaimOutcome(false, "EXPIRED", findById(conn, characterId, pendingId));
    }
    if (!markClaimedIfPending(conn, pendingId, characterId, nowMs)) {
      return new ClaimOutcome(false, "ALREADY_CLAIMED", findById(conn, characterId, pendingId));
    }
    deliverRewardOrRollback(conn, characterId, entry, nowMs);
    return new ClaimOutcome(true, "CLAIMED", findById(conn, characterId, pendingId));
  }

  private static boolean markClaimedIfPending(
      Connection conn, long pendingId, int characterId, long nowMs) throws SQLException {
    String sql =
        "UPDATE l008_raid_pending_loot SET status = 'CLAIMED', claimed_at = ? "
            + "WHERE pending_id = ? AND character_id = ? AND status = 'PENDING'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, pendingId);
      ps.setInt(3, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  private static void markExpired(Connection conn, long pendingId, int characterId)
      throws SQLException {
    String sql =
        "UPDATE l008_raid_pending_loot SET status = 'EXPIRED' "
            + "WHERE pending_id = ? AND character_id = ? AND status = 'PENDING'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, pendingId);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static void deliverRewardOrRollback(
      Connection conn, int characterId, PendingLootEntry entry, long nowMs) throws SQLException {
    if (!entry.itemId().isEmpty() && entry.itemQty() > 0) {
      try {
        RewardInventory.give(conn, characterId, entry.itemId(), entry.itemQty());
      } catch (RewardInventory.Full full) {
        throw new BusinessRejectionException(ROLLBACK_INVENTORY_FULL);
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (RuntimeException runtimeFailure) {
        throw runtimeFailure;
      } catch (Exception failure) {
        throw new SQLException("Pending loot item grant failed", failure);
      }
    }
    creditWalletIfPresent(conn, characterId, entry.goldReward(), entry.diaReward());
    L008RaidLockoutBridge.insertLootLogIfPresent(
        conn,
        entry.raidSerial(),
        entry.regionId(),
        entry.weekKey(),
        characterId,
        entry.goldReward(),
        entry.diaReward(),
        entry.itemId(),
        nowMs);
  }

  static void creditWalletIfPresent(Connection conn, int characterId, long gold, long dia)
      throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, "game_character")) {
      return;
    }
    String sql = "UPDATE game_character SET gold = gold + ?, dia = dia + ? WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, Math.max(0L, gold));
      ps.setLong(2, Math.max(0L, dia));
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  public static List<PendingLootEntry> listPending(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return List.of();
    }
    return dao.runRead(conn -> listPending(conn, characterId));
  }

  public static List<PendingLootEntry> listPending(Connection conn, int characterId)
      throws SQLException {
    if (conn == null
        || characterId <= 0
        || !L008RaidContributionLedger.tableExists(conn, TABLE_PENDING_LOOT)) {
      return List.of();
    }
    String sql =
        "SELECT "
            + SELECT_COLUMNS
            + " FROM l008_raid_pending_loot WHERE character_id = ? AND status = 'PENDING' "
            + "ORDER BY pending_id ASC";
    List<PendingLootEntry> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          entries.add(readRow(rs));
        }
      }
    }
    return List.copyOf(entries);
  }

  public static PendingLootEntry findByRaidAndCharacter(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return null;
    }
    return dao.runRead(conn -> findByRaidAndCharacter(conn, raidSerial, characterId));
  }

  public static PendingLootEntry findByRaidAndCharacter(
      Connection conn, int raidSerial, int characterId) throws SQLException {
    if (conn == null
        || raidSerial <= 0
        || characterId <= 0
        || !L008RaidContributionLedger.tableExists(conn, TABLE_PENDING_LOOT)) {
      return null;
    }
    String sql =
        "SELECT "
            + SELECT_COLUMNS
            + " FROM l008_raid_pending_loot WHERE raid_serial = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readRow(rs) : null;
      }
    }
  }

  public static PendingLootEntry findById(P12WaveStateDao dao, int characterId, long pendingId) {
    if (dao == null || characterId <= 0 || pendingId <= 0L) {
      return null;
    }
    return dao.runRead(conn -> findById(conn, characterId, pendingId));
  }

  private static PendingLootEntry findById(Connection conn, int characterId, long pendingId)
      throws SQLException {
    if (conn == null || !L008RaidContributionLedger.tableExists(conn, TABLE_PENDING_LOOT)) {
      return null;
    }
    String sql =
        "SELECT "
            + SELECT_COLUMNS
            + " FROM l008_raid_pending_loot WHERE pending_id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, pendingId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readRow(rs) : null;
      }
    }
  }

  public static int purgeExpired(P12WaveStateDao dao, long nowMs) {
    if (dao == null || nowMs <= 0L) {
      return 0;
    }
    return dao.runAtomic(
        true,
        conn -> {
          if (!L008RaidContributionLedger.tableExists(conn, TABLE_PENDING_LOOT)) {
            return 0;
          }
          String sql =
              "UPDATE l008_raid_pending_loot SET status = 'EXPIRED' "
                  + "WHERE status = 'PENDING' AND expires_at > 0 AND expires_at < ?";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nowMs);
            return ps.executeUpdate();
          }
        });
  }

  private static PendingLootEntry readRow(ResultSet rs) throws SQLException {
    return new PendingLootEntry(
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
