// 【模块职责】管理独立审计表 l001_security_telemetry_audit 的惰性建表、原子写入与只读查询。
// 【上游入口与下游输出】SecurityTelemetryRouter 写入解码摘要与风控结论，不触碰 Database.java 或迁移脚本。
// 【线程模型与不变量】按 Database 隔离建表缓存与写锁，经 WriteTxn.withFiveSecondWait 提交；只读查询绝不写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持建表幂等与只读路径无写操作，变更后运行 L001SecurityTelemetryEnforcementTest。

package org.jfzr.expansion.l001;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/**
 * Self-contained audit ledger for {@code l001_security_telemetry_audit}. Lazily creates its own
 * table via {@link Database#open()} and {@link WriteTxn#withFiveSecondWait(Connection)} without
 * touching core migrations.
 */
public final class SecurityTelemetryAuditStore {
  public static final String TABLE_NAME = "l001_security_telemetry_audit";
  private static final int MAX_SUMMARY_LEN = 512;
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='" + TABLE_NAME + "'";
  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS "
          + TABLE_NAME
          + "("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "created_at INTEGER NOT NULL,"
          + "session_id TEXT NOT NULL,"
          + "account TEXT NOT NULL,"
          + "character_id INTEGER NOT NULL,"
          + "remote_ip TEXT NOT NULL,"
          + "opcode INTEGER NOT NULL,"
          + "opcode_name TEXT NOT NULL,"
          + "decode_ok INTEGER NOT NULL,"
          + "summary TEXT NOT NULL,"
          + "signal_kind TEXT NOT NULL,"
          + "signal_weight INTEGER NOT NULL,"
          + "signal_hard INTEGER NOT NULL,"
          + "score REAL NOT NULL,"
          + "verdict TEXT NOT NULL,"
          + "ban_id INTEGER NOT NULL DEFAULT 0"
          + ")";
  private static final String CREATE_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_l001_sec_audit_account_op "
          + "ON "
          + TABLE_NAME
          + "(account, opcode, created_at)";

  private static final Object INIT_LOCK = new Object();
  private static final Set<Database> INITIALIZED = Collections.newSetFromMap(new WeakHashMap<>());
  private static final java.util.Map<Database, Object> WRITE_LOCKS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private SecurityTelemetryAuditStore() {}

  public record AuditEntry(
      long id,
      long createdAt,
      String sessionId,
      String account,
      long characterId,
      String remoteIp,
      int opcode,
      String opcodeName,
      boolean decodeOk,
      String summary,
      String signalKind,
      int signalWeight,
      boolean signalHard,
      double score,
      String verdict,
      long banId) {
    public AuditEntry {
      sessionId = nonNull(sessionId);
      account = nonNull(account);
      remoteIp = nonNull(remoteIp);
      opcodeName = nonNull(opcodeName);
      summary = truncate(nonNull(summary), MAX_SUMMARY_LEN);
      signalKind = nonNull(signalKind);
      verdict = nonNull(verdict);
    }
  }

  /** Lazily and idempotently creates the audit table and index outside any active transaction. */
  public static void ensureSchema(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    synchronized (INIT_LOCK) {
      if (INITIALIZED.contains(db)) {
        return;
      }
      synchronized (writeLock(db)) {
        try (Connection conn = db.open();
            WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
          ensureSchema(conn);
          txn.commit();
        }
      }
      INITIALIZED.add(db);
    }
  }

  /** Idempotently creates the canonical 16-column audit table and index on an open connection. */
  public static void ensureSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(CREATE_TABLE_SQL);
      stmt.execute(CREATE_INDEX_SQL);
    }
  }

  /** Persists one decoded or malformed telemetry audit row and returns its generated row id. */
  public static long record(Database db, AuditEntry entry) throws SQLException {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(entry, "entry");
    ensureSchema(db);
    synchronized (writeLock(db)) {
      try (Connection conn = db.open();
          WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
        long rowId = record(conn, entry);
        txn.commit();
        return rowId;
      }
    }
  }

  /** Persists one 16-column audit row on an open connection and returns its generated row id. */
  public static long record(Connection conn, AuditEntry entry) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(entry, "entry");
    return insertRow(conn, entry);
  }

  /** Read-only query returning recent audit rows for an account (newest first). */
  public static List<AuditEntry> listByAccount(Database db, String account, int limit)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    int safeLimit = Math.max(1, Math.min(limit, 500));
    try (Connection conn = db.open()) {
      if (!tableExists(conn)) {
        return List.of();
      }
      String sql =
          "SELECT id,created_at,session_id,account,character_id,remote_ip,opcode,opcode_name,"
              + "decode_ok,summary,signal_kind,signal_weight,signal_hard,score,verdict,ban_id "
              + "FROM "
              + TABLE_NAME
              + " WHERE LOWER(account)=LOWER(?) ORDER BY id DESC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, nonNull(account).trim());
        ps.setInt(2, safeLimit);
        return readEntries(ps);
      }
    }
  }

  /** Read-only query returning recent audit rows across all accounts (newest first). */
  public static List<AuditEntry> listAll(Database db, int limit) throws SQLException {
    Objects.requireNonNull(db, "db");
    int safeLimit = Math.max(1, Math.min(limit, 500));
    try (Connection conn = db.open()) {
      if (!tableExists(conn)) {
        return List.of();
      }
      String sql =
          "SELECT id,created_at,session_id,account,character_id,remote_ip,opcode,opcode_name,"
              + "decode_ok,summary,signal_kind,signal_weight,signal_hard,score,verdict,ban_id "
              + "FROM "
              + TABLE_NAME
              + " ORDER BY id DESC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, safeLimit);
        return readEntries(ps);
      }
    }
  }

  /** Read-only row count; returns 0 if the audit table has not been initialized yet. */
  public static long count(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      if (!tableExists(conn)) {
        return 0L;
      }
      try (Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + TABLE_NAME)) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long insertRow(Connection conn, AuditEntry entry) throws SQLException {
    String sql =
        "INSERT INTO "
            + TABLE_NAME
            + "(created_at,session_id,account,character_id,remote_ip,opcode,opcode_name,"
            + "decode_ok,summary,signal_kind,signal_weight,signal_hard,score,verdict,ban_id) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, entry.createdAt());
      ps.setString(2, entry.sessionId());
      ps.setString(3, entry.account());
      ps.setLong(4, entry.characterId());
      ps.setString(5, entry.remoteIp());
      ps.setInt(6, entry.opcode());
      ps.setString(7, entry.opcodeName());
      ps.setInt(8, entry.decodeOk() ? 1 : 0);
      ps.setString(9, entry.summary());
      ps.setString(10, entry.signalKind());
      ps.setInt(11, entry.signalWeight());
      ps.setInt(12, entry.signalHard() ? 1 : 0);
      ps.setDouble(13, entry.score());
      ps.setString(14, entry.verdict());
      ps.setLong(15, entry.banId());
      ps.executeUpdate();
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT last_insert_rowid()")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static List<AuditEntry> readEntries(PreparedStatement ps) throws SQLException {
    List<AuditEntry> result = new ArrayList<>();
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        result.add(
            new AuditEntry(
                rs.getLong("id"),
                rs.getLong("created_at"),
                rs.getString("session_id"),
                rs.getString("account"),
                rs.getLong("character_id"),
                rs.getString("remote_ip"),
                rs.getInt("opcode"),
                rs.getString("opcode_name"),
                rs.getInt("decode_ok") != 0,
                rs.getString("summary"),
                rs.getString("signal_kind"),
                rs.getInt("signal_weight"),
                rs.getInt("signal_hard") != 0,
                rs.getDouble("score"),
                rs.getString("verdict"),
                rs.getLong("ban_id")));
      }
    }
    return result;
  }

  private static boolean tableExists(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(TABLE_EXISTS_SQL)) {
      return rs.next() && rs.getLong(1) > 0L;
    }
  }

  private static Object writeLock(Database db) {
    return WRITE_LOCKS.computeIfAbsent(db, unused -> new Object());
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }

  private static String truncate(String value, int maxLen) {
    if (value.length() <= maxLen) {
      return value;
    }
    return value.substring(0, maxLen);
  }
}
