package org.jfzr.l109.fixtures;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.ExecutorService;

public final class L109_ac004_neg_allowlist_and_executor {
  private static final Set<String> ALLOWED_TABLES = Set.of("account", "game_character");

  interface SqlWriteWork<T> {
    T execute(Connection conn) throws SQLException;
  }

  public static boolean hasColumnWithSwitch(Connection conn, String tableName) throws SQLException {
    String sql =
        switch (tableName) {
          case "Quest" -> "PRAGMA table_info(Quest)";
          case "ItemInfo" -> "PRAGMA table_info(ItemInfo)";
          default -> throw new IllegalArgumentException("Unsupported table: " + tableName);
        };
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next();
    }
  }

  public static int queryWithSetAllowlist(Connection conn, long accountId, String field)
      throws SQLException {
    if (!Set.of("premium_slots", "kirenos_spent_fatigue").contains(field)) {
      throw new IllegalArgumentException("Unknown field");
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT " + field + " FROM account_login_profile WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public static void queryPragmaWithAllowedSet(Connection conn, String table) throws SQLException {
    if (!ALLOWED_TABLES.contains(table)) {
      return;
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
      rs.next();
    }
  }

  public static void nonSqlExecutors(
      ExecutorService workers, SqlWriteWork<Integer> work, Connection conn) throws SQLException {
    workers.execute(() -> System.out.println("SELECT not a sql call"));
    work.execute(conn);
  }
}
