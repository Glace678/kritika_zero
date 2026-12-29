// 【模块职责】提供本地可选的数据库诊断输出。
// 【上游入口与下游输出】FeatureHandler 按 FeatureConfig 开关启动独立工作线程，使用固定诊断表。
// 【线程模型与不变量】启用状态通过原子标记约束，不接入原生游戏请求。
// 【安全修改指南（供人类与轻量 AI 阅读）】只用本地合成库验证，勿扩展读取范围或触碰线上处分。

package org.jfzr.feature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AdminDbConsole {
  private static final Logger log = LoggerFactory.getLogger(AdminDbConsole.class);
  private static final AtomicBoolean STARTED = new AtomicBoolean();
  private static final Path CMD = Paths.get("data", "admin_cmd.txt");
  private static final Path OUT = Paths.get("data", "admin_out.txt");
  private static final int MAX_ROWS = 200;
  private static final Pattern IDENT_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
  private static final Pattern SELECT_PATTERN =
      Pattern.compile(
          "^SELECT\\s+(\\*|[A-Za-z_][A-Za-z0-9_]*(?:\\s*,\\s*[A-Za-z_][A-Za-z0-9_]*)*)"
              + "\\s+FROM\\s+([A-Za-z_][A-Za-z0-9_]*)"
              + "(?:\\s+WHERE\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*('[^']*'|-?\\d+(?:\\.\\d+)?))?"
              + "(?:\\s+LIMIT\\s+(\\d{1,4}))?$",
          Pattern.CASE_INSENSITIVE);
  private static final Set<String> ALLOWED_TABLES =
      Set.of(
          "character_inventory",
          "character_cash_storage",
          "cash_product",
          "cash_purchase_log",
          "account",
          "account_vip",
          "feature_state",
          "character_equipment",
          "inventory_tab_map",
          "game_character");
  private static final Map<String, Set<String>> EXCLUDED_COLUMNS =
      Map.of("account", Set.of("password_hash"));

  private record ParsedQuery(
      String table, List<String> columns, String whereCol, Object whereVal, int limit) {}

  private AdminDbConsole() {}

  static Runnable start(Database db) {
    if (!FeatureConfig.ADMIN_CONSOLE || db == null || !STARTED.compareAndSet(false, true)) {
      return () -> {};
    }

    Thread worker =
        new Thread(
            () -> {
              try {
                loop(db);
              } finally {
                STARTED.set(false);
              }
            },
            "admin-db-console");
    worker.setDaemon(true);
    try {
      worker.start();
    } catch (RuntimeException ex) {
      STARTED.set(false);
      throw ex;
    }
    return () -> {
      worker.interrupt();
      if (Thread.currentThread() != worker) {
        try {
          worker.join(2000);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        }
      }
    };
  }

  private static void executePendingCommand(Database database) throws Exception {
    String text = Files.readString(CMD, StandardCharsets.UTF_8).trim();
    if (text.startsWith("\ufeff")) {
      text = text.substring(1);
    }

    Files.deleteIfExists(CMD);
    if (!text.isEmpty()) {
      String currentExecute = executeInternal(database, text, "local-file");
      Files.writeString(OUT, currentExecute, StandardCharsets.UTF_8);
    }
  }

  private static void recordFailedCommand(Throwable failure) {
    Throwable currentFailure = failure;

    try {
      Files.writeString(OUT, "ERROR " + currentFailure, StandardCharsets.UTF_8);
    } catch (IOException ioException) {
      log.warn("[admin] 写入错误结果失败: {}", ioException.toString());
    }

    log.warn("[admin] \u6267\u884c\u5931\u8d25: {}", failure.toString());
  }

  private static void loop(Database database) {
    while (true) {
      try {
        Thread.sleep(1000L);
        if (Files.exists(CMD)) {
          executePendingCommand(database);
        }
      } catch (InterruptedException interruptedException) {
        return;
      } catch (Throwable failure) {
        recordFailedCommand(failure);
      }
    }
  }

  private static int appendQueryResult(
      PreparedStatement statement, StringBuilder textBuilder) throws SQLException {
    try (ResultSet currentRows = statement.executeQuery()) {
      ResultSetMetaData metadata = currentRows.getMetaData();
      int columnCount = metadata.getColumnCount();
      int index;
      for (index = 0; currentRows.next() && index < MAX_ROWS; index++) {
        for (int currentIndex = 1; currentIndex <= columnCount; currentIndex++) {
          textBuilder
              .append(metadata.getColumnLabel(currentIndex))
              .append('=')
              .append(currentRows.getString(currentIndex))
              .append(currentIndex < columnCount ? " | " : "");
        }
        textBuilder.append('\n');
      }
      textBuilder.append("OK rows=").append(index).append('\n');
      return index;
    }
  }

  public static String execute(Database database, String rawCommand) throws Exception {
    return executeInternal(database, rawCommand, "direct");
  }

  private static String executeInternal(Database database, String rawCommand, String source)
      throws Exception {
    String operator = System.getProperty("user.name", "unknown");
    if (database == null || rawCommand == null) {
      log.info("[admin-audit] source={} operator={} status=REJECT reason=empty_command", source, operator);
      return "REJECT 空命令\n";
    }
    ParsedQuery query = parseAllowedQuery(rawCommand.trim());
    if (query == null) {
      log.info("[admin-audit] source={} operator={} status=REJECT reason=disallowed_query", source, operator);
      return "REJECT 非白名单只读查询: " + rawCommand.trim() + "\n";
    }
    StringBuilder out = new StringBuilder();
    try (Connection connection = database.open()) {
      try (Statement pragma = connection.createStatement()) {
        pragma.execute("PRAGMA query_only = ON");
      }
      Set<String> validColumns = loadTableColumns(connection, query.table());
      String sql = buildParameterizedSql(query, validColumns);
      if (sql == null) {
        log.info(
            "[admin-audit] source={} operator={} status=REJECT table={} reason=invalid_column_or_table",
            source,
            operator,
            query.table());
        return "REJECT 非法列名或表不存在: " + query.table() + "\n";
      }
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        if (query.whereCol() != null) {
          statement.setObject(1, query.whereVal());
        }
        int rowCount = appendQueryResult(statement, out);
        log.info(
            "[admin-audit] source={} operator={} status=OK table={} columns=[{}] rows={}",
            source,
            operator,
            query.table(),
            formatColumnSummary(query, validColumns),
            rowCount);
      }
    }
    return out.toString();
  }

  private static ParsedQuery parseAllowedQuery(String command) {
    if (command.isEmpty() || containsForbiddenSyntax(command)) {
      return null;
    }
    Matcher matcher = SELECT_PATTERN.matcher(command);
    if (!matcher.matches()) {
      return null;
    }
    String table = matcher.group(2).toLowerCase(Locale.ROOT);
    if (!IDENT_PATTERN.matcher(table).matches() || !ALLOWED_TABLES.contains(table)) {
      return null;
    }
    List<String> columns = parseColumnList(matcher.group(1));
    if (columns == null) {
      return null;
    }
    String whereCol = matcher.group(3) == null ? null : matcher.group(3).toLowerCase(Locale.ROOT);
    Object whereVal = whereCol == null ? null : parseLiteral(matcher.group(4));
    if (whereCol != null && (!IDENT_PATTERN.matcher(whereCol).matches() || whereVal == null)) {
      return null;
    }
    int limit = matcher.group(5) == null ? MAX_ROWS : Math.max(1, Math.min(MAX_ROWS, Integer.parseInt(matcher.group(5))));
    return new ParsedQuery(table, columns, whereCol, whereVal, limit);
  }

  private static boolean containsForbiddenSyntax(String command) {
    return command.indexOf(';') >= 0
        || command.indexOf('\0') >= 0
        || command.indexOf('\n') >= 0
        || command.indexOf('\r') >= 0
        || command.contains("--")
        || command.contains("/*")
        || command.contains("*/");
  }

  private static List<String> parseColumnList(String rawCols) {
    if ("*".equals(rawCols)) {
      return List.of("*");
    }
    List<String> cols = new ArrayList<>();
    for (String part : rawCols.split(",")) {
      String col = part.trim().toLowerCase(Locale.ROOT);
      if (!IDENT_PATTERN.matcher(col).matches()) {
        return null;
      }
      cols.add(col);
    }
    return cols.isEmpty() ? null : cols;
  }

  private static Object parseLiteral(String literal) {
    if (literal == null || literal.isEmpty()) {
      return null;
    }
    if (literal.startsWith("'") && literal.endsWith("'") && literal.length() >= 2) {
      return literal.substring(1, literal.length() - 1);
    }
    try {
      return literal.indexOf('.') >= 0 ? Double.parseDouble(literal) : Long.parseLong(literal);
    } catch (NumberFormatException invalid) {
      return null;
    }
  }

  private static Set<String> loadTableColumns(Connection connection, String table)
      throws SQLException {
    Set<String> cols = new LinkedHashSet<>();
    if (!ALLOWED_TABLES.contains(table)) {
      return cols;
    }
    Set<String> excluded = EXCLUDED_COLUMNS.getOrDefault(table, Set.of());
    try (Statement stmt = connection.createStatement();
        ResultSet rows = stmt.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
      while (rows.next()) {
        String col = rows.getString(2).toLowerCase(Locale.ROOT);
        if (!excluded.contains(col)) {
          cols.add(col);
        }
      }
    }
    return cols;
  }

  private static String buildParameterizedSql(ParsedQuery query, Set<String> validColumns) {
    if (validColumns.isEmpty()) {
      return null;
    }
    List<String> selectedColumns = resolveSelectedColumns(query, validColumns);
    if (selectedColumns == null || selectedColumns.isEmpty()) {
      return null;
    }
    String selectExpr = quoteIdentifiers(selectedColumns);
    StringBuilder sql =
        new StringBuilder("SELECT ").append(selectExpr).append(" FROM \"").append(query.table()).append('"');
    if (query.whereCol() != null) {
      if (!validColumns.contains(query.whereCol())) {
        return null;
      }
      sql.append(" WHERE \"").append(query.whereCol()).append("\" = ?");
    }
    sql.append(" LIMIT ").append(query.limit());
    return sql.toString();
  }

  private static List<String> resolveSelectedColumns(ParsedQuery query, Set<String> validColumns) {
    if (query.columns().size() == 1 && "*".equals(query.columns().get(0))) {
      return new ArrayList<>(validColumns);
    }
    for (String col : query.columns()) {
      if (!validColumns.contains(col)) {
        return null;
      }
    }
    return query.columns();
  }

  private static String quoteIdentifiers(List<String> columns) {
    List<String> quoted = new ArrayList<>(columns.size());
    for (String col : columns) {
      quoted.add("\"" + col + "\"");
    }
    return String.join(", ", quoted);
  }

  private static String formatColumnSummary(ParsedQuery query, Set<String> validColumns) {
    List<String> selected = resolveSelectedColumns(query, validColumns);
    return selected == null ? "" : String.join(",", selected);
  }
}
