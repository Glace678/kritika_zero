// 【模块职责】按 item_uid 快照并原子恢复托管装备的附魔词条、双强化保底及染色/属性/宝石/星蚀/基础属性元数据。
// 【上游入口与下游输出】供 TradeModels 提取/恢复调用；读写 economy_escrow_enchants、economy_escrow_pity 及 6 张扩展快照表。
// 【线程模型与不变量】所有读写均在调用方 BEGIN IMMEDIATE 事务内执行；已存在同 UID 快照时拒绝覆盖。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更附魔或保底列结构后运行 PhaseDEconomyRegression 与 ZenithLedgerRegression。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;

public final class EscrowMetadataSnapshot {
  private static final String TABLE_ENCHANTS = "economy_escrow_enchants";
  private static final String TABLE_PITY = "economy_escrow_pity";
  private static final String[] SNAPSHOT_TABLES = {TABLE_ENCHANTS, TABLE_PITY};
  private static final String SRC_ENCHANTS = "character_item_enchants";
  private static final String SRC_SOLO_PITY = "solo_enhance_blessing";
  private static final String SRC_LEDGER_PITY = "economy_enhance_pity";

  private record PitySnapshot(Integer oldMisses, Integer ledgerLevel, Integer ledgerMisses) {
    boolean empty() {
      return oldMisses == null && ledgerMisses == null;
    }
  }

  private EscrowMetadataSnapshot() {}

  static void ensureTables(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute("""
          CREATE TABLE IF NOT EXISTS economy_escrow_enchants (
            item_uid INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            enchant_id TEXT NOT NULL,
            scroll_item_id TEXT NOT NULL,
            grade TEXT NOT NULL DEFAULT '',
            stat_key TEXT NOT NULL DEFAULT '',
            increase_type TEXT NOT NULL DEFAULT 'PLUS',
            stat_value REAL NOT NULL DEFAULT 0.0,
            relative_rate REAL NOT NULL DEFAULT 0.0,
            market_product_id INTEGER NOT NULL DEFAULT 0,
            applied_at INTEGER NOT NULL,
            PRIMARY KEY(item_uid, slot_index)
          ) STRICT
          """);
      stmt.execute("""
          CREATE TABLE IF NOT EXISTS economy_escrow_pity (
            item_uid INTEGER PRIMARY KEY,
            old_misses INTEGER,
            ledger_level INTEGER,
            ledger_misses INTEGER
          ) STRICT
          """);
    }
    EscrowExtendedMetadataSnapshot.ensureTables(connection);
  }

  public static void capture(Connection connection, long ownerId, long rowId, long escrowUid)
      throws SQLException {
    ensureTables(connection);
    rejectExistingSnapshot(connection, escrowUid);
    captureEnchants(connection, rowId, escrowUid);
    capturePity(connection, ownerId, rowId, escrowUid);
    EscrowExtendedMetadataSnapshot.capture(connection, ownerId, rowId, escrowUid);
  }

  public static void restore(Connection connection, long ownerId, long newRowId, long itemUid)
      throws SQLException {
    restoreEnchants(connection, ownerId, newRowId, itemUid);
    restorePity(connection, ownerId, newRowId, itemUid);
    EscrowExtendedMetadataSnapshot.restore(connection, ownerId, newRowId, itemUid);
  }

  static boolean hasSnapshot(Connection connection, long itemUid) throws SQLException {
    for (String table : SNAPSHOT_TABLES) {
      if (TradeModels.tableExists(connection, table)
          && count(connection, "SELECT count(*) FROM " + table + " WHERE item_uid=?", itemUid)
              != 0L) {
        return true;
      }
    }
    return EscrowExtendedMetadataSnapshot.hasSnapshot(connection, itemUid);
  }

  static void rekey(Connection connection, long oldUid, long newUid) throws SQLException {
    if (oldUid == newUid) {
      return;
    }
    if (hasSnapshot(connection, newUid)) {
      throw new IllegalStateException("Escrow metadata snapshot already exists for UID: " + newUid);
    }
    for (String table : SNAPSHOT_TABLES) {
      if (TradeModels.tableExists(connection, table)) {
        EconomyTransaction.change(
            connection, "UPDATE " + table + " SET item_uid=? WHERE item_uid=?", newUid, oldUid);
      }
    }
    EscrowExtendedMetadataSnapshot.rekey(connection, oldUid, newUid);
  }

  public static void discard(Connection connection, long itemUid) throws SQLException {
    if (TradeModels.tableExists(connection, TABLE_ENCHANTS)) {
      EconomyTransaction.change(
          connection, "DELETE FROM economy_escrow_enchants WHERE item_uid=?", itemUid);
    }
    if (TradeModels.tableExists(connection, TABLE_PITY)) {
      EconomyTransaction.change(
          connection, "DELETE FROM economy_escrow_pity WHERE item_uid=?", itemUid);
    }
    EscrowExtendedMetadataSnapshot.discard(connection, itemUid);
  }

  private static void rejectExistingSnapshot(Connection connection, long itemUid)
      throws SQLException {
    if (hasSnapshot(connection, itemUid)) {
      throw new IllegalStateException("Escrow metadata snapshot already exists for UID: " + itemUid);
    }
  }

  private static void captureEnchants(Connection connection, long rowId, long escrowUid)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SRC_ENCHANTS)) {
      return;
    }
    int copied = EconomyTransaction.change(connection, """
        INSERT INTO economy_escrow_enchants(
          item_uid,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        SELECT ?,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at
        FROM character_item_enchants WHERE inventory_id=?
        """, escrowUid, rowId);
    if (copied > 0) {
      int deleted = EconomyTransaction.change(
          connection, "DELETE FROM character_item_enchants WHERE inventory_id=?", rowId);
      if (deleted != copied) {
        throw new SQLException("Escrow enchant snapshot count mismatch for row: " + rowId);
      }
    }
  }

  private static void capturePity(Connection connection, long ownerId, long rowId, long escrowUid)
      throws SQLException {
    Integer oldMisses = readSoloPity(connection, ownerId, rowId);
    PitySnapshot ledger = readLedgerPity(connection, rowId, escrowUid);
    PitySnapshot combined = new PitySnapshot(oldMisses, ledger.ledgerLevel(), ledger.ledgerMisses());
    if (combined.empty()) {
      return;
    }
    String sql =
        "INSERT INTO economy_escrow_pity(item_uid,old_misses,ledger_level,ledger_misses) VALUES(?,?,?,?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, escrowUid);
      setNullableInt(stmt, 2, combined.oldMisses());
      setNullableInt(stmt, 3, combined.ledgerLevel());
      setNullableInt(stmt, 4, combined.ledgerMisses());
      if (stmt.executeUpdate() != 1) {
        throw new SQLException("Failed to save escrow pity snapshot for UID: " + escrowUid);
      }
    }
  }

  private static Integer readSoloPity(Connection connection, long ownerId, long rowId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SRC_SOLO_PITY)) {
      return null;
    }
    long wrongOwner = count(connection,
        "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=? AND character_id<>?",
        rowId, ownerId);
    if (wrongOwner != 0L) {
      throw new IllegalStateException("Mismatched solo_enhance_blessing owner for row: " + rowId);
    }
    String sql = "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, ownerId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? nullableInt(rows, 1) : null;
      }
    }
  }

  private static PitySnapshot readLedgerPity(Connection connection, long rowId, long escrowUid)
      throws SQLException {
    if (!TradeModels.tableExists(connection, SRC_LEDGER_PITY)) {
      return new PitySnapshot(null, null, null);
    }
    long wrongUid = count(connection,
        "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=? AND item_uid<>?",
        rowId, escrowUid);
    if (wrongUid != 0L) {
      throw new IllegalStateException("Mismatched economy_enhance_pity UID for row: " + rowId);
    }
    String sql = "SELECT level,misses FROM economy_enhance_pity WHERE instance_id=? AND item_uid=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, escrowUid);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new PitySnapshot(null, null, null);
        }
        return new PitySnapshot(null, nullableInt(rows, 1), nullableInt(rows, 2));
      }
    }
  }

  private static void restoreEnchants(
      Connection connection, long ownerId, long newRowId, long itemUid) throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_ENCHANTS)) {
      return;
    }
    long pending = count(
        connection, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=?", itemUid);
    if (pending == 0L) {
      return;
    }
    if (!TradeModels.tableExists(connection, SRC_ENCHANTS)) {
      EnchantService.ensureSchema(connection);
    }
    int restored = EconomyTransaction.change(connection, """
        INSERT INTO character_item_enchants(
          character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at)
        SELECT ?,?,slot_index,enchant_id,scroll_item_id,grade,stat_key,
          increase_type,stat_value,relative_rate,market_product_id,applied_at
        FROM economy_escrow_enchants WHERE item_uid=?
        """, ownerId, newRowId, itemUid);
    int cleared = EconomyTransaction.change(
        connection, "DELETE FROM economy_escrow_enchants WHERE item_uid=?", itemUid);
    if (restored != pending || cleared != pending) {
      throw new SQLException("Escrow enchant restore count mismatch for UID: " + itemUid);
    }
  }

  private static void restorePity(Connection connection, long ownerId, long newRowId, long itemUid)
      throws SQLException {
    if (!TradeModels.tableExists(connection, TABLE_PITY)) {
      return;
    }
    PitySnapshot snapshot = readEscrowPity(connection, itemUid);
    if (snapshot == null) {
      return;
    }
    if (snapshot.oldMisses() != null && TradeModels.tableExists(connection, SRC_SOLO_PITY)) {
      int inserted = EconomyTransaction.change(connection,
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?)",
          newRowId, ownerId, snapshot.oldMisses());
      if (inserted != 1) {
        throw new SQLException("Failed to restore solo_enhance_blessing for UID: " + itemUid);
      }
    }
    if (snapshot.ledgerMisses() != null && snapshot.ledgerLevel() != null
        && TradeModels.tableExists(connection, SRC_LEDGER_PITY)) {
      int inserted = EconomyTransaction.change(connection,
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(?,?,?,?)",
          newRowId, itemUid, snapshot.ledgerLevel(), snapshot.ledgerMisses());
      if (inserted != 1) {
        throw new SQLException("Failed to restore economy_enhance_pity for UID: " + itemUid);
      }
    }
    int cleared = EconomyTransaction.change(
        connection, "DELETE FROM economy_escrow_pity WHERE item_uid=?", itemUid);
    if (cleared != 1) {
      throw new SQLException("Failed to clear economy_escrow_pity for UID: " + itemUid);
    }
  }

  private static PitySnapshot readEscrowPity(Connection connection, long itemUid)
      throws SQLException {
    String sql = "SELECT old_misses,ledger_level,ledger_misses FROM economy_escrow_pity WHERE item_uid=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, itemUid);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new PitySnapshot(nullableInt(rows, 1), nullableInt(rows, 2), nullableInt(rows, 3));
      }
    }
  }

  static long count(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Missing escrow snapshot count result");
        }
        return rows.getLong(1);
      }
    }
  }

  private static Integer nullableInt(ResultSet rows, int index) throws SQLException {
    Object value = rows.getObject(index);
    return value == null ? null : ((Number) value).intValue();
  }

  private static void setNullableInt(PreparedStatement stmt, int index, Integer value)
      throws SQLException {
    if (value == null) {
      stmt.setNull(index, Types.INTEGER);
    } else {
      stmt.setInt(index, value);
    }
  }
}
