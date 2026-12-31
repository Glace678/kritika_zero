// 【模块职责】按 item_uid 原子快照并重绑定恢复染色、实例属性、宝石孔位、星蚀、基础属性与骰子重铸养成 7 张表。
// 【上游入口与下游输出】供 EscrowMetadataSnapshot 调用；读写 7 张 economy_escrow_* STRICT 快照表与对应源表。
// 【线程模型与不变量】所有读写均在调用方 BEGIN IMMEDIATE 事务内执行；同 UID 冲突、归属错配或恢复缺表均直接失败回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 7 张源表列结构后同步更新本类并运行 PhaseDEconomyRegression 与 ZenithLedgerRegression。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

final class EscrowExtendedMetadataSnapshot {
  private record TableSpec(
      String snapshotTable,
      String sourceTable,
      String rowIdColumn,
      boolean hasOwnerColumn,
      boolean keyByItemUid,
      String dataColumns) {}

  private static final List<TableSpec> SPECS = List.of(
      new TableSpec("economy_escrow_dye", "p3_dye", "instance", false, false, "channel,color"),
      new TableSpec(
          "economy_escrow_instance_status",
          "equipment_instance_status",
          "instance_id",
          false,
          false,
          "kind,status_key,value,source"),
      new TableSpec(
          "economy_escrow_jewel_sockets",
          "p12_item_jewel_sockets",
          "item_row_id",
          true,
          false,
          "socket_count,primary_socket_shape_id,secondary_socket_shape_id,"
              + "primary_jewel_id,secondary_jewel_id,updated_at"),
      new TableSpec(
          "economy_escrow_star_engrave",
          "p12_item_star_engrave",
          "item_row_id",
          true,
          false,
          "star_level,updated_at"),
      new TableSpec(
          "economy_escrow_star_engrave_pieces",
          "p12_item_star_engrave_pieces",
          "item_row_id",
          true,
          false,
          "piece_slot,active,attempt_count,updated_at"),
      new TableSpec(
          "economy_escrow_base_status",
          "p12_base_status_state",
          "instance_id",
          true,
          false,
          "base_status_id,current_value,increase_steps,override_count,"
              + "block_expiration_ms,updated_at"),
      new TableSpec(
          "economy_escrow_dice_reforge",
          "p12_dice_reforge_state",
          "instance_id",
          true,
          false,
          "option_slot,event_option_id,reforge_count,updated_at"),
      new TableSpec(
          "economy_escrow_given_name",
          "p12_equipment_given_name",
          "item_serial",
          true,
          true,
          "given_name,updated_at"));

  private EscrowExtendedMetadataSnapshot() {}

  static void ensureTables(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      ensureBasicTables(stmt);
      ensureP12Tables(stmt);
    }
  }

  private static void ensureBasicTables(Statement stmt) throws SQLException {
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_dye (
          item_uid INTEGER NOT NULL,
          channel INTEGER NOT NULL,
          color INTEGER NOT NULL,
          PRIMARY KEY(item_uid, channel)
        ) STRICT
        """);
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_instance_status (
          item_uid INTEGER NOT NULL,
          kind TEXT NOT NULL,
          status_key TEXT NOT NULL,
          value REAL NOT NULL,
          source TEXT NOT NULL,
          PRIMARY KEY(item_uid, kind, status_key)
        ) STRICT
        """);
  }

  private static void ensureP12Tables(Statement stmt) throws SQLException {
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_jewel_sockets (
          item_uid INTEGER PRIMARY KEY,
          socket_count INTEGER NOT NULL,
          primary_socket_shape_id TEXT NOT NULL,
          secondary_socket_shape_id TEXT NOT NULL,
          primary_jewel_id TEXT NOT NULL,
          secondary_jewel_id TEXT NOT NULL,
          updated_at INTEGER NOT NULL
        ) STRICT
        """);
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_star_engrave (
          item_uid INTEGER PRIMARY KEY,
          star_level INTEGER NOT NULL,
          updated_at INTEGER NOT NULL
        ) STRICT
        """);
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_star_engrave_pieces (
          item_uid INTEGER NOT NULL,
          piece_slot INTEGER NOT NULL,
          active INTEGER NOT NULL,
          attempt_count INTEGER NOT NULL,
          updated_at INTEGER NOT NULL,
          PRIMARY KEY(item_uid, piece_slot)
        ) STRICT
        """);
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_base_status (
          item_uid INTEGER PRIMARY KEY,
          base_status_id TEXT NOT NULL,
          current_value REAL NOT NULL,
          increase_steps INTEGER NOT NULL,
          override_count INTEGER NOT NULL,
          block_expiration_ms INTEGER NOT NULL,
          updated_at INTEGER NOT NULL
        ) STRICT
        """);
    ensureP12ReforgeTables(stmt);
  }

  private static void ensureP12ReforgeTables(Statement stmt) throws SQLException {
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_dice_reforge (
          item_uid INTEGER NOT NULL,
          option_slot INTEGER NOT NULL,
          event_option_id TEXT NOT NULL,
          reforge_count INTEGER NOT NULL,
          updated_at INTEGER NOT NULL,
          PRIMARY KEY(item_uid, option_slot)
        ) STRICT
        """);
    stmt.execute("""
        CREATE TABLE IF NOT EXISTS economy_escrow_given_name (
          item_uid INTEGER PRIMARY KEY,
          given_name TEXT NOT NULL,
          updated_at INTEGER NOT NULL
        ) STRICT
        """);
  }

  static boolean hasSnapshot(Connection connection, long itemUid) throws SQLException {
    for (TableSpec spec : SPECS) {
      if (TradeModels.tableExists(connection, spec.snapshotTable())
          && EscrowMetadataSnapshot.count(
                  connection,
                  "SELECT count(*) FROM " + spec.snapshotTable() + " WHERE item_uid=?",
                  itemUid)
              != 0L) {
        return true;
      }
    }
    return false;
  }

  static void rekey(Connection connection, long oldUid, long newUid) throws SQLException {
    if (oldUid == newUid) {
      return;
    }
    for (TableSpec spec : SPECS) {
      if (TradeModels.tableExists(connection, spec.snapshotTable())) {
        EconomyTransaction.change(
            connection,
            "UPDATE " + spec.snapshotTable() + " SET item_uid=? WHERE item_uid=?",
            newUid,
            oldUid);
      }
    }
  }

  static void discard(Connection connection, long itemUid) throws SQLException {
    for (TableSpec spec : SPECS) {
      if (TradeModels.tableExists(connection, spec.snapshotTable())) {
        EconomyTransaction.change(
            connection,
            "DELETE FROM " + spec.snapshotTable() + " WHERE item_uid=?",
            itemUid);
      }
    }
  }

  static void rejectExistingSnapshots(Connection connection, long itemUid) throws SQLException {
    if (hasSnapshot(connection, itemUid)) {
      throw new IllegalStateException(
          "Escrow metadata snapshot already exists for UID: " + itemUid);
    }
  }

  static void capture(Connection connection, long ownerId, long rowId, long escrowUid)
      throws SQLException {
    for (TableSpec spec : SPECS) {
      captureTable(connection, spec, ownerId, rowId, escrowUid);
    }
  }

  static void restore(Connection connection, long ownerId, long newRowId, long itemUid)
      throws SQLException {
    for (TableSpec spec : SPECS) {
      restoreTable(connection, spec, ownerId, newRowId, itemUid);
    }
  }

  private static void captureTable(
      Connection connection, TableSpec spec, long ownerId, long rowId, long escrowUid)
      throws SQLException {
    if (!TradeModels.tableExists(connection, spec.sourceTable())) {
      return;
    }
    long sourceKey = spec.keyByItemUid() ? escrowUid : rowId;
    if (spec.hasOwnerColumn() && !spec.keyByItemUid()) {
      rejectMismatchedOwner(connection, spec, ownerId, rowId);
    }
    int copied = copyToSnapshot(connection, spec, ownerId, sourceKey, escrowUid);
    if (copied > 0) {
      int deleted = deleteFromSource(connection, spec, ownerId, sourceKey);
      if (deleted != copied) {
        throw new SQLException(
            "Escrow " + spec.sourceTable() + " snapshot count mismatch for row: " + rowId);
      }
    }
  }

  private static void rejectMismatchedOwner(
      Connection connection, TableSpec spec, long ownerId, long rowId) throws SQLException {
    long wrongOwner = EscrowMetadataSnapshot.count(
        connection,
        "SELECT count(*) FROM " + spec.sourceTable()
            + " WHERE " + spec.rowIdColumn() + "=? AND character_id<>?",
        rowId, ownerId);
    if (wrongOwner != 0L) {
      throw new IllegalStateException(
          "Mismatched " + spec.sourceTable() + " owner for row: " + rowId);
    }
  }

  private static int copyToSnapshot(
      Connection connection, TableSpec spec, long ownerId, long rowId, long escrowUid)
      throws SQLException {
    if ("equipment_instance_status".equals(spec.sourceTable())
        && !TradeModels.columnExists(connection, spec.sourceTable(), "source")) {
      String sql = "INSERT INTO economy_escrow_instance_status(item_uid,kind,status_key,value,source) "
          + "SELECT ?,kind,status_key,value,'' FROM equipment_instance_status WHERE instance_id=?";
      return EconomyTransaction.change(connection, sql, escrowUid, rowId);
    }
    if (spec.hasOwnerColumn()) {
      String sql = "INSERT INTO " + spec.snapshotTable() + "(item_uid," + spec.dataColumns() + ") "
          + "SELECT ?," + spec.dataColumns() + " FROM " + spec.sourceTable()
          + " WHERE character_id=? AND " + spec.rowIdColumn() + "=?";
      return EconomyTransaction.change(connection, sql, escrowUid, ownerId, rowId);
    }
    String sql = "INSERT INTO " + spec.snapshotTable() + "(item_uid," + spec.dataColumns() + ") "
        + "SELECT ?," + spec.dataColumns() + " FROM " + spec.sourceTable()
        + " WHERE " + spec.rowIdColumn() + "=?";
    return EconomyTransaction.change(connection, sql, escrowUid, rowId);
  }

  private static int deleteFromSource(
      Connection connection, TableSpec spec, long ownerId, long rowId) throws SQLException {
    if (spec.hasOwnerColumn()) {
      return EconomyTransaction.change(
          connection,
          "DELETE FROM " + spec.sourceTable() + " WHERE character_id=? AND " + spec.rowIdColumn() + "=?",
          ownerId, rowId);
    }
    return EconomyTransaction.change(
        connection,
        "DELETE FROM " + spec.sourceTable() + " WHERE " + spec.rowIdColumn() + "=?",
        rowId);
  }

  private static void restoreTable(
      Connection connection, TableSpec spec, long ownerId, long newRowId, long itemUid)
      throws SQLException {
    if (!TradeModels.tableExists(connection, spec.snapshotTable())) {
      return;
    }
    long pending = EscrowMetadataSnapshot.count(
        connection,
        "SELECT count(*) FROM " + spec.snapshotTable() + " WHERE item_uid=?",
        itemUid);
    if (pending == 0L) {
      return;
    }
    if (!TradeModels.tableExists(connection, spec.sourceTable())) {
      throw new SQLException(
          "Missing source table " + spec.sourceTable() + " for escrow UID: " + itemUid);
    }
    int restored = copyToSource(connection, spec, ownerId, newRowId, itemUid);
    int cleared = EconomyTransaction.change(
        connection,
        "DELETE FROM " + spec.snapshotTable() + " WHERE item_uid=?",
        itemUid);
    if (restored != pending || cleared != pending) {
      throw new SQLException(
          "Escrow " + spec.sourceTable() + " restore count mismatch for UID: " + itemUid);
    }
  }

  private static int copyToSource(
      Connection connection, TableSpec spec, long ownerId, long newRowId, long itemUid)
      throws SQLException {
    long targetKey = spec.keyByItemUid() ? itemUid : newRowId;
    if ("equipment_instance_status".equals(spec.sourceTable())
        && !TradeModels.columnExists(connection, spec.sourceTable(), "source")) {
      String sql = "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value) "
          + "SELECT ?,kind,status_key,value FROM economy_escrow_instance_status WHERE item_uid=?";
      return EconomyTransaction.change(connection, sql, targetKey, itemUid);
    }
    if (spec.hasOwnerColumn()) {
      String sql = "INSERT INTO " + spec.sourceTable()
          + "(character_id," + spec.rowIdColumn() + "," + spec.dataColumns() + ") "
          + "SELECT ?,?," + spec.dataColumns() + " FROM " + spec.snapshotTable()
          + " WHERE item_uid=?";
      return EconomyTransaction.change(connection, sql, ownerId, targetKey, itemUid);
    }
    String sql = "INSERT INTO " + spec.sourceTable()
        + "(" + spec.rowIdColumn() + "," + spec.dataColumns() + ") "
        + "SELECT ?," + spec.dataColumns() + " FROM " + spec.snapshotTable()
        + " WHERE item_uid=?";
    return EconomyTransaction.change(connection, sql, targetKey, itemUid);
  }
}
