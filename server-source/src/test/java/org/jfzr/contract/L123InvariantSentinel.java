/* 【模块职责】提供 L123 全表资产非负守恒、跨 7 张物品/托管表 ItemSerial 全局唯一性与零泄漏事务锁哨兵断言。
 * 【上游入口与下游输出】供 L123AssetInvariantContractTest 及契约回归调用 assertAll(Database/Connection)；输出结构化 Report 或抛 AssertionError。
 * 【线程模型与不变量】只读扫描全部货币/库存/托管表并在非只读库上探测写锁无泄漏；零修改生产表结构或数据，单次执行目标 < 50ms。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增物品托管表或货币列时同步更新 NUMERIC_RULES/SERIAL_SCANS 并运行 L123AssetInvariantContractTest。
 */

package org.jfzr.contract;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;

public final class L123InvariantSentinel {
  private static final long LOW_MASK = 0xFFFFFFFFL;

  public record SerialKey(long serialHi, long serialLo) {
    public String format() {
      return "(hi=" + serialHi + ",lo=" + serialLo + ")";
    }
  }

  public record SerialLocation(String table, long rowId, long ownerId, SerialKey serial) {}

  public record Violation(String kind, String table, long ownerId, long rowId, String detail) {
    public String format() {
      return "[" + kind + "] table=" + table + " owner=" + ownerId + " row=" + rowId + " " + detail;
    }
  }

  public record Report(
      long elapsedNanos, int scannedTables, int activeSerialCount, List<Violation> violations) {
    public double elapsedMs() {
      return elapsedNanos / 1_000_000.0;
    }

    public boolean ok() {
      return violations.isEmpty();
    }
  }

  private record NumericRule(
      String kind, String table, String col, String ownerCol, String rowCol, String where) {}

  private static final List<NumericRule> NUMERIC_RULES = List.of(
      new NumericRule("NEGATIVE_CURRENCY", "account", "cash_point", "id", "id", "cash_point < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "game_character", "gold", "id", "id", "gold < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "game_character", "dia", "id", "id", "dia < 0"),
      new NumericRule("INVALID_STACK_COUNT", "character_inventory", "stack_count", "character_id", "id", "stack_count <= 0"),
      new NumericRule("NEGATIVE_CURRENCY", "character_currency_balance", "balance", "character_id", "character_id", "balance < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "p8_bank_account", "gold", "owner_id", "owner_id", "gold < 0"),
      new NumericRule("INVALID_STACK_COUNT", "p8_bank_item", "stack_count", "owner_id", "id", "stack_count <= 0"),
      new NumericRule("INVALID_STACK_COUNT", "character_cash_storage", "stack_count", "character_id", "id", "stack_count <= 0"),
      new NumericRule("NEGATIVE_CURRENCY", "track2_mail", "gold", "owner", "id", "gold < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "mail_currency_meta", "dia", "mail_id", "mail_id", "dia < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "mail_currency_meta", "quartz", "mail_id", "mail_id", "quartz < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "trade_escrow_currency", "amount", "owner_id", "owner_id", "amount < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "economy_cash_escrow", "gold", "seller", "order_id", "gold < 0"),
      new NumericRule("NEGATIVE_CURRENCY", "economy_cash_escrow", "dia", "seller", "order_id", "dia < 0"),
      new NumericRule("INVALID_STACK_COUNT", "p14_salvage_recovery", "stack_count", "character_id", "ticket", "stack_count <= 0"),
      new NumericRule("INVALID_STACK_COUNT", "economy_auction_escrow", "qty", "seller", "oid", "qty <= 0"),
      new NumericRule("INVALID_STACK_COUNT", "mail_attachments", "stack_count", "mail_id", "attach_id", "state='HELD' AND stack_count <= 0"),
      new NumericRule("INVALID_STACK_COUNT", "trade_escrow_items", "stack_count", "owner_id", "escrow_id", "state='HELD' AND stack_count <= 0"),
      new NumericRule("INVALID_STACK_COUNT", "auction_listings", "stack_count", "seller_id", "listing_id", "status='ACTIVE' AND stack_count <= 0"),
      new NumericRule("INVALID_STACK_COUNT", "track2_merchant_sale", "amount", "owner", "id", "amount <= 0"));

  private L123InvariantSentinel() {}

  public static Report assertAll(Database db) throws SQLException {
    Report report = inspect(db);
    throwIfViolated(report);
    return report;
  }

  public static Report assertAll(Connection conn) throws SQLException {
    Report report = inspect(conn);
    throwIfViolated(report);
    return report;
  }

  public static Report inspect(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    long start = System.nanoTime();
    List<Violation> preViolations = new ArrayList<>();
    int openLeases = db.openLeaseCounts()[0];
    if (openLeases > 0) {
      preViolations.add(
          new Violation("LEAKED_DB_LEASE", "database", 0L, 0L, "checkedOutLeases=" + openLeases));
    }
    if (!db.isReadOnlySnapshot()) {
      probeWriteLock(db, preViolations);
    }
    Report body;
    try (Connection conn = db.open()) {
      body = inspectInternal(conn, start, preViolations);
    }
    int postLeases = db.openLeaseCounts()[0];
    if (postLeases > openLeases) {
      List<Violation> merged = new ArrayList<>(body.violations());
      merged.add(
          new Violation("LEAKED_DB_LEASE", "database", 0L, 0L, "postScanLeases=" + postLeases));
      return new Report(
          System.nanoTime() - start, body.scannedTables(), body.activeSerialCount(), List.copyOf(merged));
    }
    return body;
  }

  public static Report inspect(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    return inspectInternal(conn, System.nanoTime(), List.of());
  }

  private static Report inspectInternal(
      Connection conn, long startNanos, List<Violation> initialViolations) throws SQLException {
    List<Violation> violations = new ArrayList<>(initialViolations);
    Set<String> tables = loadExistingTables(conn);
    Set<String> scanned = new HashSet<>();

    checkNumericInvariants(conn, tables, scanned, violations);
    checkOptionalBoundCashPoint(conn, tables, scanned, violations);
    int activeSerials = checkGlobalSerialUniqueness(conn, tables, scanned, violations);

    return new Report(
        System.nanoTime() - startNanos, scanned.size(), activeSerials, List.copyOf(violations));
  }

  private static void probeWriteLock(Database db, List<Violation> violations) {
    try (Connection probe = db.open();
        Statement st = probe.createStatement()) {
      st.execute("PRAGMA busy_timeout=50");
      st.execute("BEGIN IMMEDIATE");
      st.execute("ROLLBACK");
    } catch (SQLException ex) {
      violations.add(
          new Violation(
              "LEAKED_WRITE_LOCK",
              "sqlite_lock",
              0L,
              0L,
              "BEGIN IMMEDIATE probe failed: " + ex.getMessage()));
    }
  }

  private static Set<String> loadExistingTables(Connection conn) throws SQLException {
    Set<String> tables = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
      while (rs.next()) {
        tables.add(rs.getString(1));
      }
    }
    return tables;
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static void checkNumericInvariants(
      Connection conn, Set<String> tables, Set<String> scanned, List<Violation> violations)
      throws SQLException {
    for (NumericRule rule : NUMERIC_RULES) {
      if (!tables.contains(rule.table())) {
        continue;
      }
      scanned.add(rule.table());
      String sql =
          "SELECT " + rule.rowCol() + "," + rule.ownerCol() + "," + rule.col()
              + " FROM " + rule.table() + " WHERE " + rule.where();
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery(sql)) {
        while (rs.next()) {
          violations.add(
              new Violation(
                  rule.kind(), rule.table(), rs.getLong(2), rs.getLong(1), rule.col() + "=" + rs.getLong(3)));
        }
      }
    }
  }

  private static void checkOptionalBoundCashPoint(
      Connection conn, Set<String> tables, Set<String> scanned, List<Violation> violations)
      throws SQLException {
    if (!tables.contains("account") || !hasColumn(conn, "account", "bound_cash_point")) {
      return;
    }
    scanned.add("account");
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery("SELECT id, bound_cash_point FROM account WHERE bound_cash_point < 0")) {
      while (rs.next()) {
        long accountId = rs.getLong(1);
        violations.add(
            new Violation(
                "NEGATIVE_CURRENCY", "account", accountId, accountId, "bound_cash_point=" + rs.getLong(2)));
      }
    }
  }

  private static int checkGlobalSerialUniqueness(
      Connection conn, Set<String> tables, Set<String> scanned, List<Violation> violations)
      throws SQLException {
    Map<SerialKey, SerialLocation> seen = new HashMap<>();
    int count = 0;
    count += scanPair(conn, tables, scanned, "character_inventory",
        "SELECT id, character_id, COALESCE(item_serial_hi,0), item_serial FROM character_inventory",
        seen, violations);
    count += scanPair(conn, tables, scanned, "p14_salvage_recovery",
        "SELECT ticket, character_id, COALESCE(item_serial_hi,0), item_serial FROM p14_salvage_recovery",
        seen, violations);
    count += scanUid(conn, tables, scanned, "economy_auction_escrow",
        "SELECT oid, seller, item_uid FROM economy_auction_escrow", seen, violations);
    String mailSql = tables.contains("track2_mail")
        ? "SELECT a.attach_id, COALESCE(m.owner,0), a.item_uid FROM mail_attachments a "
            + "LEFT JOIN track2_mail m ON m.id=a.mail_id WHERE a.state='HELD'"
        : "SELECT attach_id, 0, item_uid FROM mail_attachments WHERE state='HELD'";
    count += scanUid(conn, tables, scanned, "mail_attachments", mailSql, seen, violations);
    count += scanUid(conn, tables, scanned, "trade_escrow_items",
        "SELECT escrow_id, owner_id, item_uid FROM trade_escrow_items WHERE state='HELD'",
        seen, violations);
    count += scanUid(conn, tables, scanned, "auction_listings",
        "SELECT listing_id, seller_id, item_uid FROM auction_listings WHERE status='ACTIVE'",
        seen, violations);
    count += scanPair(conn, tables, scanned, "track2_merchant_sale",
        "SELECT id, owner, COALESCE(serial_hi,0), serial_lo FROM track2_merchant_sale WHERE was_full=1",
        seen, violations);
    return count;
  }

  private static int scanPair(
      Connection conn, Set<String> tables, Set<String> scanned, String table, String sql,
      Map<SerialKey, SerialLocation> seen, List<Violation> violations) throws SQLException {
    if (!tables.contains(table)) {
      return 0;
    }
    scanned.add(table);
    int rows = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        SerialKey key = new SerialKey(rs.getLong(3) & LOW_MASK, rs.getLong(4) & LOW_MASK);
        recordSerial(table, rs.getLong(1), rs.getLong(2), key, seen, violations);
        rows++;
      }
    }
    return rows;
  }

  private static int scanUid(
      Connection conn, Set<String> tables, Set<String> scanned, String table, String sql,
      Map<SerialKey, SerialLocation> seen, List<Violation> violations) throws SQLException {
    if (!tables.contains(table)) {
      return 0;
    }
    scanned.add(table);
    int rows = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long uid = rs.getLong(3);
        SerialKey key = new SerialKey((uid >>> 32) & LOW_MASK, uid & LOW_MASK);
        recordSerial(table, rs.getLong(1), rs.getLong(2), key, seen, violations);
        rows++;
      }
    }
    return rows;
  }

  private static void recordSerial(
      String table, long rowId, long ownerId, SerialKey key,
      Map<SerialKey, SerialLocation> seen, List<Violation> violations) {
    SerialLocation current = new SerialLocation(table, rowId, ownerId, key);
    SerialLocation existing = seen.putIfAbsent(key, current);
    if (existing != null) {
      String conflictTables = existing.table() + " <-> " + current.table();
      String detail = "serial=" + key.format()
          + " first=" + existing.table() + "(row=" + existing.rowId() + ",char=" + existing.ownerId() + ")"
          + " second=" + current.table() + "(row=" + current.rowId() + ",char=" + current.ownerId() + ")";
      violations.add(new Violation("DUPLICATE_ITEM_SERIAL", conflictTables, ownerId, rowId, detail));
    }
  }

  private static void throwIfViolated(Report report) {
    if (report.ok()) {
      return;
    }
    StringBuilder sb = new StringBuilder();
    sb.append("L123InvariantSentinel detected ")
        .append(report.violations().size())
        .append(" violation(s) across ")
        .append(report.scannedTables())
        .append(" table(s) in ")
        .append(String.format("%.2fms", report.elapsedMs()))
        .append(':');
    for (Violation v : report.violations()) {
      sb.append("\n  - ").append(v.format());
    }
    throw new AssertionError(sb.toString());
  }
}
