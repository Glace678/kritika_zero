// 【模块职责】管理 L014 审计/回执表幂等建表、表存在检测与 GM 账号权限核验。
// 【上游入口与下游输出】供 L014GmPetitionService 与 L014PetitionReceiptNotifier 复用；只操作 SQLite 元数据与账号权限表。
// 【线程模型与不变量】每个 Database 实例仅在首次写路径初始化一次建表门闩；权限核验遵循 fail-closed 原则。
// 【修改后的验证入口】运行 org.jfzr.expansion.L014GmPetitionWorkbenchTest 验证鉴权与幂等建表。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** Schema lifecycle and GM authority verification helpers for org.jfzr.expansion.l014. */
final class L014PetitionStoreSupport {
  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private static final class SchemaGate {
    private volatile boolean initialized;

    void ensure(Database db) throws SQLException {
      if (initialized || db.isReadOnlySnapshot()) {
        return;
      }
      synchronized (this) {
        if (initialized) {
          return;
        }
        try (Connection conn = db.open();
            WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
          ensureSchema(conn);
          tx.commit();
        }
        initialized = true;
      }
    }
  }

  private L014PetitionStoreSupport() {}

  static void ensureSchemaOnce(Database db) throws SQLException {
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(db, ignored -> new SchemaGate());
    }
    gate.ensure(db);
  }

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_petition_status ("
              + "ticket_id INTEGER PRIMARY KEY,"
              + "status TEXT NOT NULL DEFAULT 'OPEN' CHECK(status IN ('OPEN', 'IN_REVIEW', 'CLOSED')),"
              + "resolution TEXT NOT NULL DEFAULT '',"
              + "updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l014_gm_petition_audit ("
              + "audit_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "ticket_id INTEGER NOT NULL,"
              + "gm_account_id INTEGER NOT NULL,"
              + "previous_status TEXT NOT NULL,"
              + "new_status TEXT NOT NULL,"
              + "resolution_note TEXT NOT NULL,"
              + "resolved_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l014_petition_receipt ("
              + "ticket_id INTEGER PRIMARY KEY,"
              + "character_id INTEGER NOT NULL,"
              + "gm_note TEXT NOT NULL,"
              + "resolved_at INTEGER NOT NULL,"
              + "delivered_at INTEGER,"
              + "receipt_status TEXT NOT NULL DEFAULT 'CLOSED',"
              + "revision INTEGER NOT NULL DEFAULT 1)");
      ensureReceiptColumns(conn, st);
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_l014_audit_ticket ON l014_gm_petition_audit(ticket_id)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_l014_receipt_char_pending "
              + "ON l014_petition_receipt(character_id, delivered_at)");
    }
  }

  private static void ensureReceiptColumns(Connection conn, Statement st) throws SQLException {
    if (!columnExists(conn, "l014_petition_receipt", "receipt_status")) {
      st.execute(
          "ALTER TABLE l014_petition_receipt ADD COLUMN receipt_status TEXT NOT NULL DEFAULT 'CLOSED'");
    }
    if (!columnExists(conn, "l014_petition_receipt", "revision")) {
      st.execute(
          "ALTER TABLE l014_petition_receipt ADD COLUMN revision INTEGER NOT NULL DEFAULT 1");
    }
  }

  static boolean columnExists(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static void verifyGmAuthority(Connection conn, long gmAccountId) throws SQLException {
    if (!tableExists(conn, "account")) {
      throw new SecurityException("GM authorization table unavailable");
    }
    String login = loadActiveAccountLogin(conn, gmAccountId);
    if (login == null) {
      throw new SecurityException("Unauthorized or banned GM account: " + gmAccountId);
    }
    if (hasLoginProfileGmFlag(conn, gmAccountId) || hasP12GmPrivilege(conn, login)) {
      return;
    }
    throw new SecurityException("Account lacks GM privilege: " + gmAccountId);
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String loadActiveAccountLogin(Connection conn, long accountId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT login, banned FROM account WHERE id=? LIMIT 1")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getInt(2) != 0) {
          return null;
        }
        return rs.getString(1);
      }
    }
  }

  private static boolean hasLoginProfileGmFlag(Connection conn, long accountId) throws SQLException {
    if (!tableExists(conn, "account_login_profile")) {
      return false;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT is_gm FROM account_login_profile WHERE account_id=? LIMIT 1")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) != 0;
      }
    }
  }

  private static boolean hasP12GmPrivilege(Connection conn, String login) throws SQLException {
    if (login == null || login.isBlank() || !tableExists(conn, "p12_gm_privilege")) {
      return false;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT gm_level FROM p12_gm_privilege WHERE account_login=? LIMIT 1")) {
      ps.setString(1, login);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) >= 1;
      }
    }
  }
}
