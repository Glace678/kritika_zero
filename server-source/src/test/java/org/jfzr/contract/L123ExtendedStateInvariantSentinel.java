/* 【模块职责】提供 L123 组合式扩展状态不变量哨兵，复用既有资产哨兵并补齐角色等级/经验、技能等级与团本战利品非负巡检。
 * 【上游入口与下游输出】供 L123ExtendedStateSentinelContractTest 及契约回归调用 inspect/assertAll；输出结构化 Report 或抛 AssertionError。
 * 【线程模型与不变量】只读委托 L123InvariantSentinel 并扫描扩展表，零修改生产表结构或数据；缺失必检表按严格开关显式报错或记录 skippedTables。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅测试层使用，禁止修改存量 L123InvariantSentinel 或 src/main；变更规则后运行 L123ExtendedStateSentinelContractTest。
 */

package org.jfzr.contract;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.contract.L123InvariantSentinel.Violation;
import org.jfzr.data.Database;

public final class L123ExtendedStateInvariantSentinel {
  public static final Set<String> DEFAULT_REQUIRED_TABLES =
      Set.of("game_character", "character_skill", "raid_loot_log");

  private static final Set<String> BASE_OVERLAP_TABLES = Set.of("game_character");

  public record Report(
      L123InvariantSentinel.Report baseReport,
      long elapsedNanos,
      int scannedTables,
      int activeSerialCount,
      List<String> skippedTables,
      List<Violation> violations) {
    public double elapsedMs() {
      return elapsedNanos / 1_000_000.0;
    }

    public boolean ok() {
      return violations.isEmpty();
    }
  }

  private record ExtendedRule(
      String kind,
      String table,
      String col,
      String ownerCol,
      String rowCol,
      String extraCol,
      String where) {}

  private static final List<ExtendedRule> EXTENDED_RULES = List.of(
      new ExtendedRule(
          "INVALID_CHARACTER_LEVEL", "game_character", "level", "id", "id", null, "level <= 0"),
      new ExtendedRule(
          "NEGATIVE_CHARACTER_EXP", "game_character", "exp", "id", "id", null, "exp < 0"),
      new ExtendedRule(
          "INVALID_SKILL_LEVEL",
          "character_skill",
          "level",
          "character_id",
          "rowid",
          "skill_id",
          "level <= 0"),
      new ExtendedRule(
          "NEGATIVE_RAID_GOLD_REWARD",
          "raid_loot_log",
          "gold_reward",
          "character_id",
          "loot_id",
          null,
          "gold_reward < 0"),
      new ExtendedRule(
          "NEGATIVE_RAID_DIA_REWARD",
          "raid_loot_log",
          "dia_reward",
          "character_id",
          "loot_id",
          null,
          "dia_reward < 0"));

  private L123ExtendedStateInvariantSentinel() {}

  public static Report assertAll(Database db) throws SQLException {
    return assertAll(db, DEFAULT_REQUIRED_TABLES, true);
  }

  public static Report assertAll(Database db, Set<String> requiredTables) throws SQLException {
    return assertAll(db, requiredTables, true);
  }

  public static Report assertAll(
      Database db, Set<String> requiredTables, boolean strictMissingTables) throws SQLException {
    Report report = inspect(db, requiredTables, strictMissingTables);
    throwIfViolated(report);
    return report;
  }

  public static Report assertAll(Connection conn) throws SQLException {
    return assertAll(conn, DEFAULT_REQUIRED_TABLES, true);
  }

  public static Report assertAll(Connection conn, Set<String> requiredTables) throws SQLException {
    return assertAll(conn, requiredTables, true);
  }

  public static Report assertAll(
      Connection conn, Set<String> requiredTables, boolean strictMissingTables) throws SQLException {
    Report report = inspect(conn, requiredTables, strictMissingTables);
    throwIfViolated(report);
    return report;
  }

  public static Report inspect(Database db) throws SQLException {
    return inspect(db, DEFAULT_REQUIRED_TABLES, true);
  }

  public static Report inspect(Database db, Set<String> requiredTables) throws SQLException {
    return inspect(db, requiredTables, true);
  }

  public static Report inspect(
      Database db, Set<String> requiredTables, boolean strictMissingTables) throws SQLException {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(requiredTables, "requiredTables");
    long start = System.nanoTime();
    L123InvariantSentinel.Report base = L123InvariantSentinel.inspect(db);
    int preLeases = db.openLeaseCounts()[0];
    Report body;
    try (Connection conn = db.open()) {
      body = inspectExtended(conn, base, start, requiredTables, strictMissingTables);
    }
    int postLeases = db.openLeaseCounts()[0];
    if (postLeases > preLeases) {
      List<Violation> merged = new ArrayList<>(body.violations());
      merged.add(
          new Violation(
              "LEAKED_DB_LEASE", "database", 0L, 0L, "extendedPostScanLeases=" + postLeases));
      return new Report(
          base,
          System.nanoTime() - start,
          body.scannedTables(),
          body.activeSerialCount(),
          body.skippedTables(),
          List.copyOf(merged));
    }
    return body;
  }

  public static Report inspect(Connection conn) throws SQLException {
    return inspect(conn, DEFAULT_REQUIRED_TABLES, true);
  }

  public static Report inspect(Connection conn, Set<String> requiredTables) throws SQLException {
    return inspect(conn, requiredTables, true);
  }

  public static Report inspect(
      Connection conn, Set<String> requiredTables, boolean strictMissingTables)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(requiredTables, "requiredTables");
    long start = System.nanoTime();
    L123InvariantSentinel.Report base = L123InvariantSentinel.inspect(conn);
    return inspectExtended(conn, base, start, requiredTables, strictMissingTables);
  }

  private static Report inspectExtended(
      Connection conn,
      L123InvariantSentinel.Report base,
      long startNanos,
      Set<String> requiredTables,
      boolean strictMissingTables)
      throws SQLException {
    List<Violation> violations = new ArrayList<>(base.violations());
    Set<String> existingTables = loadExistingTables(conn);
    Set<String> skippedTables = new LinkedHashSet<>();
    Set<String> extraScannedTables = new HashSet<>();

    checkRequiredTables(
        existingTables, requiredTables, strictMissingTables, skippedTables, violations);
    checkExtendedNumericRules(
        conn, existingTables, extraScannedTables, skippedTables, violations);

    int totalScanned = base.scannedTables() + extraScannedTables.size();
    return new Report(
        base,
        System.nanoTime() - startNanos,
        totalScanned,
        base.activeSerialCount(),
        List.copyOf(skippedTables),
        List.copyOf(violations));
  }

  private static void checkRequiredTables(
      Set<String> existingTables,
      Set<String> requiredTables,
      boolean strictMissingTables,
      Set<String> skippedTables,
      List<Violation> violations) {
    List<String> sortedRequired = new ArrayList<>(new TreeSet<>(requiredTables));
    for (String table : sortedRequired) {
      if (table == null || table.isBlank()) {
        throw new IllegalArgumentException("requiredTables must not contain blank table names");
      }
      if (existingTables.contains(table)) {
        continue;
      }
      skippedTables.add(table);
      if (strictMissingTables) {
        violations.add(
            new Violation("MISSING_REQUIRED_TABLE", table, 0L, 0L, "required table missing"));
      }
    }
  }

  private static void checkExtendedNumericRules(
      Connection conn,
      Set<String> existingTables,
      Set<String> extraScannedTables,
      Set<String> skippedTables,
      List<Violation> violations)
      throws SQLException {
    for (ExtendedRule rule : EXTENDED_RULES) {
      if (!existingTables.contains(rule.table())) {
        skippedTables.add(rule.table());
        continue;
      }
      if (!BASE_OVERLAP_TABLES.contains(rule.table())) {
        extraScannedTables.add(rule.table());
      }
      runRuleQuery(conn, rule, violations);
    }
  }

  private static void runRuleQuery(
      Connection conn, ExtendedRule rule, List<Violation> violations) throws SQLException {
    String selectCols = rule.rowCol() + "," + rule.ownerCol() + "," + rule.col();
    if (rule.extraCol() != null) {
      selectCols = selectCols + "," + rule.extraCol();
    }
    String sql = "SELECT " + selectCols + " FROM " + rule.table() + " WHERE " + rule.where();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        String detail = rule.col() + "=" + rs.getLong(3);
        if (rule.extraCol() != null) {
          detail = detail + " " + rule.extraCol() + "=" + rs.getString(4);
        }
        violations.add(
            new Violation(rule.kind(), rule.table(), rs.getLong(2), rs.getLong(1), detail));
      }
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
    return Collections.unmodifiableSet(tables);
  }

  private static void throwIfViolated(Report report) {
    if (report.ok()) {
      return;
    }
    StringBuilder sb = new StringBuilder();
    sb.append("L123ExtendedStateInvariantSentinel detected ")
        .append(report.violations().size())
        .append(" violation(s) across ")
        .append(report.scannedTables())
        .append(" table(s) in ")
        .append(String.format("%.2fms", report.elapsedMs()));
    if (!report.skippedTables().isEmpty()) {
      sb.append(" (skipped=").append(report.skippedTables()).append(')');
    }
    sb.append(':');
    for (Violation v : report.violations()) {
      sb.append("\n  - ").append(v.format());
    }
    throw new AssertionError(sb.toString());
  }
}
