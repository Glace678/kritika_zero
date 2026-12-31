// 【模块职责】提供本地可选的数据库诊断输出。
// 【上游入口与下游输出】FeatureHandler 按 FeatureConfig 开关启动独立工作线程，使用固定诊断表。
// 【线程模型与不变量】启用状态通过原子标记约束，不接入原生游戏请求。
// 【安全修改指南（供人类与轻量 AI 阅读）】只用本地合成库验证，勿扩展读取范围或触碰线上处分。
// 【OS 级防 TOCTOU 边界】启用 -Djfzr.admin.console=on 时，必须确保 data/ 目录归属服务端运行用户且权限为 0700，
// 防止具备本地目录写权限的非授权主体在路径校验与文件打开/原子替换之间实施目录切换攻击。

package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Types;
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
  public static final int MAX_CMD_BYTES = 65_536;
  public static final int MAX_SELECTED_COLUMNS = 32;
  public static final int MAX_CELL_CHARS = 512;
  public static final int MAX_OUTPUT_CHARS = 262_144;
  public static final int MAX_OUTPUT_BYTES = 262_144;
  public static final int QUERY_TIMEOUT_SECONDS = 5;
  private static final int SQLITE_BUSY_ERROR_CODE = 5;
  private static final String BINARY_PLACEHOLDER = "<binary omitted>";
  private static final int TRUNCATED_FOOTER_RESERVE = 32;
  private static final Set<PosixFilePermission> OWNER_READ_WRITE =
      PosixFilePermissions.fromString("rw-------");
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
          "character_inventory", "character_cash_storage", "cash_product", "cash_purchase_log",
          "account", "account_vip", "feature_state", "character_equipment",
          "inventory_tab_map", "game_character");
  private static final Map<String, Set<String>> EXCLUDED_COLUMNS =
      Map.of("account", Set.of("password_hash"), "game_character", Set.of("raw_blob"));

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

  public static boolean processCommandFile(Database database, Path cmdPath, Path outPath)
      throws Exception {
    String text = readCommandSafely(cmdPath);
    if (text == null) {
      return false;
    }
    if (text.startsWith("\ufeff")) {
      text = text.substring(1);
    }
    text = text.trim();
    if (text.isEmpty()) {
      return true;
    }
    return writeOutputSafely(outPath, executeInternal(database, text, "local-file"));
  }

  private static String readCommandSafely(Path cmdPath) throws IOException {
    if (!isSafeParentDirectory(cmdPath)) {
      return null;
    }
    BasicFileAttributes attrs = readNoFollowAttributes(cmdPath);
    if (attrs == null) {
      return null;
    }
    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
      log.warn("[admin] 拒绝读取非法命令文件(非常规文件或符号链接): {}", cmdPath);
      return null;
    }
    if (attrs.size() > MAX_CMD_BYTES) {
      log.warn("[admin] 拒绝读取超大命令文件({} > {} 字节): {}", attrs.size(), MAX_CMD_BYTES, cmdPath);
      safeDeleteCommandFile(cmdPath);
      return null;
    }
    byte[] rawBytes;
    try (InputStream in = Files.newInputStream(cmdPath, LinkOption.NOFOLLOW_LINKS)) {
      rawBytes = readBoundedBytes(in, MAX_CMD_BYTES);
    }
    safeDeleteCommandFile(cmdPath);
    if (rawBytes == null) {
      log.warn("[admin] 拒绝读取超过 {} 字节上限的命令文件: {}", MAX_CMD_BYTES, cmdPath);
      return null;
    }
    return new String(rawBytes, StandardCharsets.UTF_8);
  }

  private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
    byte[] buf = new byte[4096];
    int total = 0;
    while (true) {
      int read = in.read(buf, 0, Math.min(buf.length, (maxBytes + 1) - total));
      if (read < 0) {
        return out.toByteArray();
      }
      total += read;
      if (total > maxBytes) {
        return null;
      }
      out.write(buf, 0, read);
    }
  }

  private static void safeDeleteCommandFile(Path cmdPath) throws IOException {
    BasicFileAttributes attrs = readNoFollowAttributes(cmdPath);
    if (attrs != null && !attrs.isSymbolicLink() && attrs.isRegularFile()) {
      Files.deleteIfExists(cmdPath);
    }
  }

  private static boolean writeOutputSafely(Path outPath, String content) throws IOException {
    if (!isSafeParentDirectory(outPath) || !isSafeOutputTarget(outPath)) {
      return false;
    }
    Path parent = outPath.getParent() == null ? Paths.get(".") : outPath.getParent();
    Path tempFile = createRestrictedTempFile(parent);
    boolean moved = false;
    try {
      Files.writeString(
          tempFile, content, StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
      if (!isSafeParentDirectory(outPath) || !isSafeOutputTarget(outPath)) {
        return false;
      }
      moved = moveTempIntoPlace(tempFile, outPath);
      return moved;
    } finally {
      if (!moved) {
        Files.deleteIfExists(tempFile);
      }
    }
  }

  private static boolean moveTempIntoPlace(Path tempFile, Path outPath) throws IOException {
    try {
      Files.move(tempFile, outPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return true;
    } catch (AtomicMoveNotSupportedException fallback) {
      if (!isSafeOutputTarget(outPath)) {
        return false;
      }
      Files.move(tempFile, outPath, StandardCopyOption.REPLACE_EXISTING);
      return true;
    }
  }

  private static Path createRestrictedTempFile(Path parent) throws IOException {
    try {
      return Files.createTempFile(
          parent, ".admin_out_", ".tmp", PosixFilePermissions.asFileAttribute(OWNER_READ_WRITE));
    } catch (UnsupportedOperationException nonPosix) {
      log.debug("[admin] 文件系统不支持 POSIX 权限，降级创建临时输出文件: {}", nonPosix.toString());
      return Files.createTempFile(parent, ".admin_out_", ".tmp");
    }
  }

  private static BasicFileAttributes readNoFollowAttributes(Path path) throws IOException {
    try {
      return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (NoSuchFileException missing) {
      return null;
    }
  }

  private static boolean isSafeParentDirectory(Path path) throws IOException {
    if (path == null) {
      return false;
    }
    Path absParent = path.toAbsolutePath().getParent();
    if (absParent == null) {
      return false;
    }
    Path startPrefix = trustedAncestorPrefix(absParent);
    Path current = startPrefix == null ? absParent.getRoot() : startPrefix;
    if (current == null) {
      return false;
    }
    Path remainder = startPrefix == null ? absParent : startPrefix.relativize(absParent);
    if (remainder.getNameCount() == 0 || remainder.toString().isEmpty()) {
      return isRegularDirectoryNoFollow(absParent);
    }
    for (Path segment : remainder) {
      current = current.resolve(segment);
      if (!isRegularDirectoryNoFollow(current)) {
        return false;
      }
    }
    return true;
  }

  private static Path trustedAncestorPrefix(Path absParent) {
    Path cwd = Paths.get("").toAbsolutePath().normalize();
    Path best = absParent.startsWith(cwd) ? cwd : null;
    String tmpProp = System.getProperty("java.io.tmpdir");
    if (tmpProp != null && !tmpProp.isBlank()) {
      Path tmpRoot = Paths.get(tmpProp).toAbsolutePath().normalize();
      if (absParent.startsWith(tmpRoot)
          && (best == null || tmpRoot.getNameCount() > best.getNameCount())) {
        best = tmpRoot;
      }
    }
    return best;
  }

  private static boolean isRegularDirectoryNoFollow(Path dir) throws IOException {
    BasicFileAttributes attrs = readNoFollowAttributes(dir);
    if (attrs == null || attrs.isSymbolicLink() || !attrs.isDirectory()) {
      log.warn("[admin] 拒绝访问非法父目录(不存在、非常规目录或符号链接): {}", dir);
      return false;
    }
    return true;
  }

  private static boolean isSafeOutputTarget(Path outPath) throws IOException {
    BasicFileAttributes attrs = readNoFollowAttributes(outPath);
    if (attrs != null && (attrs.isSymbolicLink() || !attrs.isRegularFile())) {
      log.warn("[admin] 拒绝覆盖非法输出路径(非常规文件或符号链接): {}", outPath);
      return false;
    }
    return true;
  }

  private static void recordFailedCommand(Exception failure) {
    recordFailedCommand(OUT, failure);
  }

  public static void recordFailedCommand(Path outPath, Exception failure) {
    String errorCode = mapFailureToErrorCode(failure);
    try {
      writeOutputSafely(outPath, "ERROR " + errorCode + "\n");
    } catch (IOException ioException) {
      log.warn("[admin] 写入错误结果失败: {}", ioException.toString());
    }
    log.warn("[admin] \u6267\u884c\u5931\u8d25 ({}): {}", errorCode, failure == null ? "null" : failure.toString());
  }

  private static String mapFailureToErrorCode(Exception failure) {
    if (failure instanceof SQLTimeoutException) {
      return "query_timeout";
    }
    if (failure instanceof SQLException sqlException) {
      return isSqliteBusyTimeout(sqlException) ? "query_timeout" : "query_failed";
    }
    if (failure instanceof IOException) {
      return "io_failed";
    }
    return "command_failed";
  }

  private static boolean isSqliteBusyTimeout(SQLException ex) {
    for (Throwable current = ex; current != null; current = current.getCause()) {
      if (current instanceof SQLTimeoutException) {
        return true;
      }
      if (current instanceof SQLException sqlEx && isBusySqlException(sqlEx)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isBusySqlException(SQLException sqlEx) {
    int code = sqlEx.getErrorCode();
    if (code > 0 && (code & 0xFF) == SQLITE_BUSY_ERROR_CODE) {
      return true;
    }
    String message = sqlEx.getMessage();
    if (message == null) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    return lower.contains("sqlite_busy") || lower.contains("database is locked");
  }

  private static void loop(Database database) {
    while (true) {
      try {
        Thread.sleep(1000L);
        if (Files.exists(CMD, LinkOption.NOFOLLOW_LINKS)) {
          processCommandFile(database, CMD, OUT);
        }
      } catch (InterruptedException interruptedException) {
        return;
      } catch (Exception failure) {
        recordFailedCommand(failure);
      }
    }
  }

  private static int appendQueryResult(
      PreparedStatement statement, StringBuilder textBuilder) throws SQLException {
    try (ResultSet currentRows = statement.executeQuery()) {
      ResultSetMetaData metadata = currentRows.getMetaData();
      int columnCount = metadata.getColumnCount();
      boolean truncated = false;
      int index = 0;
      int totalBytes = 0;
      while (index < MAX_ROWS && currentRows.next()) {
        StringBuilder rowBuilder = new StringBuilder();
        boolean rowCellTruncated = formatRow(currentRows, metadata, columnCount, rowBuilder);
        String rowLine = rowBuilder.toString();
        int rowBytes = rowLine.getBytes(StandardCharsets.UTF_8).length;
        if (textBuilder.length() + rowLine.length() + TRUNCATED_FOOTER_RESERVE > MAX_OUTPUT_CHARS
            || totalBytes + rowBytes + TRUNCATED_FOOTER_RESERVE > MAX_OUTPUT_BYTES) {
          truncated = true;
          break;
        }
        textBuilder.append(rowLine);
        totalBytes += rowBytes;
        truncated = truncated || rowCellTruncated;
        index++;
      }
      textBuilder.append("OK rows=").append(index);
      if (truncated) {
        textBuilder.append(" truncated=true");
      }
      textBuilder.append('\n');
      return index;
    }
  }

  private static boolean formatRow(
      ResultSet currentRows, ResultSetMetaData metadata, int columnCount, StringBuilder rowBuilder)
      throws SQLException {
    boolean cellTruncated = false;
    for (int col = 1; col <= columnCount; col++) {
      if (col > 1) {
        rowBuilder.append(" | ");
      }
      rowBuilder.append(metadata.getColumnLabel(col)).append('=');
      if (appendCellValue(currentRows, metadata, col, rowBuilder)) {
        cellTruncated = true;
      }
    }
    rowBuilder.append('\n');
    return cellTruncated;
  }

  private static boolean appendCellValue(
      ResultSet currentRows, ResultSetMetaData metadata, int col, StringBuilder rowBuilder)
      throws SQLException {
    Object value = currentRows.getObject(col);
    if (value == null) {
      rowBuilder.append("null");
      return false;
    }
    if (value instanceof byte[]) {
      rowBuilder.append(BINARY_PLACEHOLDER);
      return false;
    }
    if (isBinaryType(metadata.getColumnType(col))
        && !(value instanceof CharSequence)
        && !(value instanceof Number)) {
      rowBuilder.append(BINARY_PLACEHOLDER);
      return false;
    }
    return appendSanitizedText(value.toString(), rowBuilder);
  }

  private static boolean appendSanitizedText(String text, StringBuilder rowBuilder) {
    boolean truncated = text.length() > MAX_CELL_CHARS;
    int limit = truncated ? MAX_CELL_CHARS - 3 : text.length();
    if (truncated && limit > 0 && Character.isHighSurrogate(text.charAt(limit - 1))) {
      limit--;
    }
    for (int i = 0; i < limit; i++) {
      char ch = text.charAt(i);
      rowBuilder.append(Character.isISOControl(ch) ? ' ' : ch);
    }
    if (truncated) {
      rowBuilder.append("...");
    }
    return truncated;
  }

  private static boolean isBinaryType(int sqlType) {
    return sqlType == Types.BLOB || sqlType == Types.BINARY
        || sqlType == Types.VARBINARY || sqlType == Types.LONGVARBINARY;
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
        log.info("[admin-audit] source={} operator={} status=REJECT table={} reason=invalid_column_or_table",
            source, operator, query.table());
        return "REJECT 非法列名或表不存在: " + query.table() + "\n";
      }
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        if (query.whereCol() != null) {
          statement.setObject(1, query.whereVal());
        }
        int rowCount = appendQueryResult(statement, out);
        log.info("[admin-audit] source={} operator={} status=OK table={} columns=[{}] rows={}",
            source, operator, query.table(), formatColumnSummary(query, validColumns), rowCount);
      }
    } catch (SQLException ex) {
      log.warn(
          "[admin-audit] source={} operator={} status=ERROR table={} error={} code={}",
          source,
          operator,
          query.table(),
          ex.getClass().getSimpleName(),
          mapFailureToErrorCode(ex));
      throw ex;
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
    Set<String> cols = new LinkedHashSet<>();
    for (String part : rawCols.split(",")) {
      String col = part.trim().toLowerCase(Locale.ROOT);
      if (!IDENT_PATTERN.matcher(col).matches() || !cols.add(col) || cols.size() > MAX_SELECTED_COLUMNS) {
        return null;
      }
    }
    return cols.isEmpty() ? null : new ArrayList<>(cols);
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
