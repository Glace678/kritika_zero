/* 【模块职责】将可接受的原始 SDB XML 文档离线投影成静态表。
 * 【上游入口与下游输出】Bootstrap 和 ServerEntry 调 importAll，写行、来源、字段映射与摘要。
 * 【线程模型与不变量】以源文件为提交单位；匹配摘要才可跳过一个文件，失败只回滚当前文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成资源验证冲突字段、源变化及二次导入，不用生产档试迁移。
 */

package org.jfzr.data.sdb;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.SdbImportRows.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SdbImporter {
  private static final Logger log = LoggerFactory.getLogger(SdbImporter.class);
  private final Database db;
  private SdbImportRows rows = new SdbImportRows();

  public SdbImporter(Database database) {
    this.db = database;
  }

  public List<TableResult> importAll(Path directory) {
    Path realRoot = resolveRealRoot(directory);
    rows = new SdbImportRows();
    List<Path> files = collectXmlFiles(realRoot);
    log.info("发现 {} 个 XML 文件", files.size());
    if (!files.isEmpty()) {
      importFiles(realRoot, files);
    }
    return rows.report();
  }

  private static Path resolveRealRoot(Path directory) {
    Path normalized = directory.toAbsolutePath().normalize();
    if (!Files.isDirectory(normalized)) {
      throw new IllegalArgumentException("不是目录: " + normalized);
    }
    try {
      Path realRoot = normalized.toRealPath();
      if (!Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) {
        throw new IllegalArgumentException("不是目录: " + realRoot);
      }
      return realRoot;
    } catch (IOException failure) {
      throw new IllegalArgumentException("无法解析真实目录: " + normalized, failure);
    }
  }

  private static List<Path> collectXmlFiles(Path realRoot) {
    List<Path> files = new ArrayList<>();
    try (Stream<Path> walk = Files.walk(realRoot)) {
      for (Path path : (Iterable<Path>) walk::iterator) {
        if (Files.isSymbolicLink(path)) {
          throw new IllegalArgumentException("SDB 目录不允许符号链接: " + path);
        }
        if (isXmlRegularFile(path)) {
          files.add(verifySafeFile(realRoot, path));
        }
      }
    } catch (IOException | UncheckedIOException failure) {
      throw new IllegalStateException("枚举目录失败: " + realRoot, failure);
    }
    Collections.sort(files);
    return files;
  }

  private static boolean isXmlRegularFile(Path path) {
    return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
  }

  private static Path verifySafeFile(Path realRoot, Path file) throws IOException {
    if (Files.isSymbolicLink(file)) {
      throw new IllegalArgumentException("SDB 源文件不允许符号链接: " + file);
    }
    Path realFile = file.toRealPath();
    if (!realFile.startsWith(realRoot)
        || !Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("SDB 源文件越界或非常规文件: " + file);
    }
    return realFile;
  }

  // The staging database is private to this import. Keep one session, but commit each source.
  private void importFiles(Path realRoot, List<Path> files) {
    String sourceName = realRoot.relativize(files.getFirst()).toString().replace('\\', '/');
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      SdbImportRows committedRows = rows.snapshot();
      try {
        createImportMetadataTables(connection);
        var factory = sourceFactory();
        for (Path file : files) {
          sourceName = realRoot.relativize(file).toString().replace('\\', '/');
          importFile(connection, realRoot, file, sourceName, factory);
          connection.commit();
          committedRows = rows.snapshot();
        }
      } catch (Exception failure) {
        rows = committedRows;
        rollbackImport(connection, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("SDB import stopped at " + sourceName, failure);
    }
  }

  private static XMLInputFactory sourceFactory() {
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.IS_COALESCING, Boolean.TRUE);
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setXMLResolver(
        (publicId, systemId, baseUri, namespace) -> {
          throw new XMLStreamException("External XML references are forbidden");
        });
    return factory;
  }

  static byte[] readRegularFileBytes(Path safeFile) throws IOException {
    try (var input = Files.newInputStream(safeFile, LinkOption.NOFOLLOW_LINKS)) {
      return input.readAllBytes();
    }
  }

  private void importFile(
      Connection connection, Path realRoot, Path file, String sourceFile, XMLInputFactory factory)
      throws Exception {
    Path safeFile = verifySafeFile(realRoot, file);
    byte[] bytes = readRegularFileBytes(safeFile);
    String digest = java.util.HexFormat.of()
        .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    if (sourceAlreadyImported(connection, sourceFile, digest)) {
      return;
    }

    var statementsByShape = new LinkedHashMap<String, PreparedStatement>(16, 0.75f, true);
    var reader = createSourceReader(factory, new ByteArrayInputStream(bytes), bytes);
    try (AutoCloseable statements = () -> closeStatements(statementsByShape.values());
        AutoCloseable source = reader::close) {
      var scanner = new RecordScanner();
      scanner.read(reader);
      writeSourceRows(connection, statementsByShape, scanner.entries, sourceFile);
      stampImportedSource(connection, sourceFile, digest);
    }
  }

  public static String evidenceTierOf(String sdbOrTable) {
    return SdbScalarOverrides.evidenceTierOf(sdbOrTable);
  }

  public static float decodeSkillOverrideExtra0(int rawBits) {
    return SdbScalarOverrides.decodeSkillOverrideExtra0(rawBits);
  }

  public static float decodeBloodDeltaValue(int rawBits) {
    return SdbScalarOverrides.decodeBloodDeltaValue(rawBits);
  }

  private static void createImportMetadataTables(Connection connection) throws SQLException {
    try (Statement state = connection.createStatement()) {
      state.execute(
          "CREATE TABLE IF NOT EXISTS sdb_source_field_map ("
              + ("table_name TEXT COLLATE NOCASE NOT NULL, raw_path TEXT NOT NULL, "
                  + "column_name TEXT COLLATE NOCASE NOT NULL,")
              + " PRIMARY KEY(table_name,raw_path), UNIQUE(table_name,column_name))");
      state.execute(
          "CREATE TABLE IF NOT EXISTS sdb_source_import_state "
              + "(source_file TEXT PRIMARY KEY, sha256 TEXT NOT NULL)");
    }
    SdbScalarOverrides.ensureMetadataTable(connection);
  }

  private static boolean sourceAlreadyImported(Connection connection, String text, String digest)
      throws SQLException {
    try (PreparedStatement state =
        connection.prepareStatement(
            "SELECT sha256 FROM sdb_source_import_state WHERE source_file=?")) {
      state.setString(1, text);
      try (ResultSet rs = state.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        if (!digest.equals(rs.getString(1))) {
          throw new IllegalStateException(
              "Changed catalog: rebuild a separate catalog; existing row IDs are preserved.");
        }
        return true;
      }
    }
  }

  private static XMLStreamReader createSourceReader(
      XMLInputFactory xmlInputFactory, ByteArrayInputStream sourceStream, byte[] allBytes)
      throws XMLStreamException {
    if (allBytes.length >= 2
        && ((allBytes[0] == (byte) 0xff && allBytes[1] == (byte) 0xfe)
            || (allBytes[0] == (byte) 0xfe && allBytes[1] == (byte) 0xff))) {
      var decoder = java.nio.charset.StandardCharsets.UTF_16.newDecoder();
      return xmlInputFactory.createXMLStreamReader(
          new java.io.InputStreamReader(sourceStream, decoder));
    }
    return xmlInputFactory.createXMLStreamReader(sourceStream);
  }

  private void writeSourceRows(
      Connection connection,
      Map<String, PreparedStatement> statementsByShape,
      List<RecordFrame> entries,
      String text)
      throws SQLException {
    for (RecordFrame rec : entries) {
      long parent = rec.parent == null ? 0L : rec.parent.rowId;
      rec.rowId =
          rows.writeRow(connection, statementsByShape, rec.row, text, rec.parentType, parent, rec.ordinal);
    }
  }

  private static void stampImportedSource(Connection connection, String text, String digest)
      throws SQLException {
    try (PreparedStatement stamp =
        connection.prepareStatement("INSERT INTO sdb_source_import_state VALUES(?,?)")) {
      stamp.setString(1, text);
      stamp.setString(2, digest);
      stamp.executeUpdate();
    }
  }

  private static void rollbackImport(Connection connection, Exception failure) {
    try {
      connection.rollback();
    } catch (Exception rollbackEx) {
      failure.addSuppressed(rollbackEx);
    }
  }

  // Preserve the original parse failure while still closing every statement in the batch.
  static void closeStatements(Iterable<? extends AutoCloseable> statements) throws Exception {
    Exception first = null;
    for (AutoCloseable statement : statements) {
      first = closeAndKeepFirst(statement, first);
    }
    if (first != null) {
      throw first;
    }
  }

  private static Exception closeAndKeepFirst(AutoCloseable statement, Exception first) {
    try {
      statement.close();
    } catch (Exception failure) {
      if (first == null) {
        return failure;
      }
      if (first != failure) {
        first.addSuppressed(failure);
      }
    }
    return first;
  }

  private static final class RecordFrame {
    final Row row;
    final int depth;
    final Deque<String> fieldPath = new ArrayDeque<>();
    final String parentType;
    final RecordFrame parent;
    final int ordinal;
    final Map<String, Integer> childCounts = new HashMap<>();
    long rowId;

    RecordFrame(Row row, int depth, String parentType, RecordFrame parent, int ordinal) {
      this.row = row;
      this.depth = depth;
      this.parentType = parentType;
      this.parent = parent;
      this.ordinal = ordinal;
    }
  }

  /** Owns only the XML state for one source; records remain in parent-first on-disk order. */
  private static final class RecordScanner {
    private final Map<String, Integer> rootCounts = new HashMap<>();
    private final Deque<RecordFrame> openRecords = new ArrayDeque<>();
    private final List<RecordFrame> entries = new ArrayList<>();
    private int elementDepth;

    void read(XMLStreamReader reader) throws XMLStreamException {
      while (reader.hasNext()) {
        int event = reader.next();
        if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
          throw new XMLStreamException("DTD and entity references are forbidden in SDB XML");
        }
        if (event == XMLStreamConstants.START_ELEMENT) {
          handleStart(reader);
        } else if (event == XMLStreamConstants.END_ELEMENT) {
          handleEnd(reader.getLocalName());
        }
      }
    }

    private void handleStart(XMLStreamReader reader) {
      elementDepth++;
      String localName = reader.getLocalName();
      String type = attr(reader, "type");
      String value = attr(reader, "value");
      RecordFrame record = openRecords.peek();
      if ("item".equals(localName)) {
        startItem(record, type, value);
      } else if (record != null && elementDepth > record.depth) {
        startField(record, localName, value);
      }
    }

    private void startItem(RecordFrame record, String type, String value) {
      if (type != null && type.contains("::")) {
        String parentType = record == null ? "" : record.row.type;
        var siblings = record == null ? rootCounts : record.childCounts;
        int ordinal = siblings.merge(type, 1, Integer::sum) - 1;
        RecordFrame child =
            new RecordFrame(new Row(type), elementDepth, parentType, record, ordinal);
        openRecords.push(child);
        entries.add(child);
      } else if (record != null) {
        record.row.append(pathKey(record.fieldPath), value);
      }
    }

    private void startField(RecordFrame record, String localName, String value) {
      Deque<String> deque = record.fieldPath;
      if (value != null) {
        String prefix = deque.isEmpty() ? "" : pathKey(deque) + "/";
        record.row.put(prefix + localName, value);
        deque.push("\u0000skip:" + localName);
      } else {
        deque.push(localName);
      }
    }

    private void handleEnd(String closedName) {
      RecordFrame record = openRecords.peek();
      if (record != null && elementDepth > record.depth) {
        finishField(record.fieldPath, closedName);
      }
      if ("item".equals(closedName) && record != null && record.depth == elementDepth) {
        openRecords.pop();
      }
      elementDepth--;
    }

    private static void finishField(Deque<String> fieldPath, String closedName) {
      if (fieldPath.isEmpty()) {
        return;
      }
      String tag = fieldPath.peek();
      boolean scalarEnded = tag.startsWith("\u0000skip:") && tag.endsWith(":" + closedName);
      boolean objectEnded = !"item".equals(closedName) && tag.equals(closedName);
      if (scalarEnded || objectEnded) {
        fieldPath.pop();
      }
    }
  }

  private static String pathKey(Deque<String> deque) {
    if (deque.isEmpty()) {
      return "array";
    }
    var entries = new ArrayList<>(deque);
    Collections.reverse(entries);
    return String.join("/", entries);
  }

  private static String attr(XMLStreamReader reader, String inputType) {
    for (int index = 0; index < reader.getAttributeCount(); index++) {
      if (inputType.equals(reader.getAttributeLocalName(index))) {
        return reader.getAttributeValue(index);
      }
    }

    return null;
  }

  static String tableNameOf(String typeName, String inputType) {
    String text = typeName != null && !typeName.isBlank() ? typeName : inputType;
    int separator = text.lastIndexOf("::");
    if (separator >= 0) {
      text = text.substring(separator + 2);
    }
    String table = colName(text);
    String resolved = table.isEmpty() ? "unknown" : table;
    SdbImportRows.validateTargetTableName(resolved);
    return resolved;
  }

  static boolean isAsciiIdentChar(char ch) {
    return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
        || (ch >= '0' && ch <= '9') || ch == '_';
  }

  static String colName(String rawName) {
    StringBuilder name = new StringBuilder(rawName.length());
    for (int i = 0; i < rawName.length(); i++) {
      char ch = rawName.charAt(i);
      name.append(isAsciiIdentChar(ch) ? ch : '_');
    }
    if (name.length() == 0) {
      name.append('_');
    }
    if (name.charAt(0) >= '0' && name.charAt(0) <= '9') {
      name.insert(0, '_');
    }
    return name.toString();
  }

  public Set<String> tables() {
    return rows.tables();
  }

  public static record TableResult(String table, String sourceFile, int rows, int columns) {}
}
