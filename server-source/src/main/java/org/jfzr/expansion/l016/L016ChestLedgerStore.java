// 【模块职责】维护独立 SQLite 幂等账本表 l016_secret_chest_ledger 及原子写事务闭环。
// 【上游入口与下游输出】由 L016SecretRoomCoordinator 唯一 CAS 赢家调用；复用 Database.open 与 WriteTxn 落库。
// 【线程模型与不变量】建表 DDL 在事务外懒初始化且幂等；主键 (shared_run_key, sector_id, chest_id) 保证跨重启唯一结算。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁修改存量表结构；变更账本逻辑后复跑 L016PartyConcurrentLootTest。

package org.jfzr.expansion.l016;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** SQLite idempotent ledger store backing secret-room chest claims across process restarts. */
public final class L016ChestLedgerStore {
  public static final String TABLE_NAME = "l016_secret_chest_ledger";

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS "
          + TABLE_NAME
          + " ("
          + "shared_run_key TEXT NOT NULL, "
          + "sector_id TEXT NOT NULL, "
          + "chest_id TEXT NOT NULL, "
          + "opener_char_id INTEGER NOT NULL, "
          + "party_serial INTEGER NOT NULL, "
          + "drop_id TEXT NOT NULL, "
          + "loot_rule TEXT NOT NULL, "
          + "created_at_ms INTEGER NOT NULL, "
          + "PRIMARY KEY (shared_run_key, sector_id, chest_id)"
          + ")";

  private static final String CREATE_CREATED_AT_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_l016_chest_ledger_created_at ON "
          + TABLE_NAME
          + "(created_at_ms)";

  private static final String PRUNE_BATCH_SQL =
      "DELETE FROM "
          + TABLE_NAME
          + " WHERE rowid IN (SELECT rowid FROM "
          + TABLE_NAME
          + " WHERE created_at_ms < ? LIMIT ?)";

  private static final String INSERT_OR_IGNORE_SQL =
      "INSERT OR IGNORE INTO "
          + TABLE_NAME
          + " (shared_run_key, sector_id, chest_id, opener_char_id, party_serial, "
          + "drop_id, loot_rule, created_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

  private static final String SELECT_ONE_SQL =
      "SELECT opener_char_id, party_serial, drop_id, loot_rule, created_at_ms FROM "
          + TABLE_NAME
          + " WHERE shared_run_key = ? AND sector_id = ? AND chest_id = ?";

  private static final String COUNT_ONE_SQL =
      "SELECT COUNT(*) FROM "
          + TABLE_NAME
          + " WHERE shared_run_key = ? AND sector_id = ? AND chest_id = ?";

  public record LedgerEntry(
      String sharedRunKey,
      String sectorId,
      String chestId,
      int openerCharId,
      int partySerial,
      String dropId,
      String lootRule,
      long createdAtMs) {}

  public record InsertOutcome(boolean inserted, LedgerEntry entry) {}

  @FunctionalInterface
  public interface TransactionalAction {
    void execute(Connection conn) throws Exception;
  }

  private final Set<Database> initializedDatabases =
      Collections.newSetFromMap(new WeakHashMap<>());

  public void ensureSchema(Database db) throws SQLException {
    if (db == null) {
      return;
    }
    synchronized (initializedDatabases) {
      if (initializedDatabases.contains(db)) {
        return;
      }
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute("PRAGMA busy_timeout=5000");
        stmt.execute(CREATE_TABLE_SQL);
        stmt.execute(CREATE_CREATED_AT_INDEX_SQL);
      }
      initializedDatabases.add(db);
    }
  }

  public InsertOutcome insertAndSettle(
      Database db, LedgerEntry entry, TransactionalAction onInserted) throws Exception {
    if (db == null || entry == null) {
      throw new IllegalArgumentException("database and ledger entry are required");
    }
    ensureSchema(db);
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      int affected = executeInsertOrIgnore(conn, entry);
      if (affected != 1) {
        LedgerEntry existing = queryExisting(conn, entry);
        txn.rollback();
        return new InsertOutcome(false, existing != null ? existing : entry);
      }
      if (onInserted != null) {
        onInserted.execute(conn);
      }
      txn.commit();
      return new InsertOutcome(true, entry);
    }
  }

  public int pruneEntriesBefore(Database db, long cutoffEpochMs, int batchLimit)
      throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("database is required");
    }
    if (batchLimit <= 0) {
      throw new IllegalArgumentException("batchLimit must be positive");
    }
    ensureSchema(db);
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn);
        PreparedStatement ps = conn.prepareStatement(PRUNE_BATCH_SQL)) {
      ps.setLong(1, cutoffEpochMs);
      ps.setInt(2, batchLimit);
      int deleted = ps.executeUpdate();
      txn.commit();
      return deleted;
    }
  }

  public int countRows(Database db, String sharedRunKey, String sectorId, String chestId)
      throws SQLException {
    if (db == null) {
      return 0;
    }
    ensureSchema(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(COUNT_ONE_SQL)) {
      ps.setString(1, sharedRunKey);
      ps.setString(2, sectorId);
      ps.setString(3, chestId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int executeInsertOrIgnore(Connection conn, LedgerEntry entry) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(INSERT_OR_IGNORE_SQL)) {
      ps.setString(1, entry.sharedRunKey());
      ps.setString(2, entry.sectorId());
      ps.setString(3, entry.chestId());
      ps.setInt(4, entry.openerCharId());
      ps.setInt(5, entry.partySerial());
      ps.setString(6, entry.dropId());
      ps.setString(7, entry.lootRule());
      ps.setLong(8, entry.createdAtMs());
      return ps.executeUpdate();
    }
  }

  private static LedgerEntry queryExisting(Connection conn, LedgerEntry probe) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SELECT_ONE_SQL)) {
      ps.setString(1, probe.sharedRunKey());
      ps.setString(2, probe.sectorId());
      ps.setString(3, probe.chestId());
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new LedgerEntry(
            probe.sharedRunKey(),
            probe.sectorId(),
            probe.chestId(),
            rs.getInt(1),
            rs.getInt(2),
            rs.getString(3),
            rs.getString(4),
            rs.getLong(5));
      }
    }
  }
}
