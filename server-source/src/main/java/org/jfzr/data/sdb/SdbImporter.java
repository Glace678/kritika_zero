/* 【模块职责】将可接受的原始 SDB XML 文档离线投影成静态表。
 * 【上游入口与下游输出】Bootstrap 和 ServerEntry 调 importAll，写行、来源、字段映射与摘要。
 * 【线程模型与不变量】以源文件为提交单位；匹配摘要才可跳过一个文件，失败只回滚当前文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成资源验证冲突字段、源变化及二次导入，不用生产档试迁移。
 */

package org.jfzr.data.sdb;

import java.io.ByteArrayInputStream;
import java.io.IOException;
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
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.SdbImportRows.Row;
import org.jfzr.feature.WriteTxn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SdbImporter {
  private static final Logger log = LoggerFactory.getLogger(SdbImporter.class);
  private final Database db;
  private final SdbImportLimits limits;
  private SdbImportRows rows = new SdbImportRows();

  public SdbImporter(Database database) {
    this(database, SdbImportLimits.DEFAULT);
  }

  SdbImporter(Database database, SdbImportLimits limits) {
    this.db = database;
    this.limits = limits == null ? SdbImportLimits.DEFAULT : limits;
  }

  public List<TableResult> importAll(Path directory) {
    return importAll(directory, null);
  }

  public List<TableResult> importAll(Path directory, Map<String, String> expectedSha256ByFile) {
    Path realRoot = SdbImportLimits.resolveRealRoot(directory);
    SdbManifestVerifier manifest = SdbManifestVerifier.resolve(realRoot, expectedSha256ByFile);
    rows = new SdbImportRows();
    List<Path> files = limits.collectXmlFiles(realRoot);
    log.info("发现 {} 个 XML 文件", files.size());
    if (!files.isEmpty()) {
      importFiles(realRoot, files, manifest);
    }
    return rows.report();
  }

  // The staging database is private to this import. Keep one session, but commit each source.
  private void importFiles(Path realRoot, List<Path> files, SdbManifestVerifier manifest) {
    String sourceName = realRoot.relativize(files.getFirst()).toString().replace('\\', '/');
    SdbImportRows committedRows = rows.snapshot();
    try (var connection = db.open()) {
      var factory = sourceFactory(limits);
      for (Path file : files) {
        sourceName = realRoot.relativize(file).toString().replace('\\', '/');
        committedRows =
            importSingleFile(connection, realRoot, file, sourceName, factory, manifest);
      }
    } catch (Exception failure) {
      rows = committedRows;
      throw new IllegalStateException("SDB import stopped at " + sourceName, failure);
    }
  }

  private SdbImportRows importSingleFile(
      Connection connection,
      Path realRoot,
      Path file,
      String sourceName,
      XMLInputFactory factory,
      SdbManifestVerifier manifest)
      throws Exception {
    try (var tx = new WriteTxn(connection)) {
      createImportMetadataTables(connection);
      importFile(connection, realRoot, file, sourceName, factory, manifest);
      tx.commit();
      return rows.snapshot();
    }
  }

  private static XMLInputFactory sourceFactory(SdbImportLimits limits) {
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    if (factory.isPropertySupported(XMLConstants.FEATURE_SECURE_PROCESSING)) {
      factory.setProperty(XMLConstants.FEATURE_SECURE_PROCESSING, Boolean.TRUE);
    }
    factory.setProperty(XMLInputFactory.IS_COALESCING, Boolean.TRUE);
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    setIfSupported(factory, "jdk.xml.maxElementDepth", limits.maxElementDepth());
    setIfSupported(factory, "jdk.xml.entityExpansionLimit", 1);
    setIfSupported(factory, "jdk.xml.totalEntitySizeLimit", 1024);
    factory.setXMLResolver(
        (publicId, systemId, baseUri, namespace) -> {
          throw new XMLStreamException("External XML references are forbidden");
        });
    return factory;
  }

  private static void setIfSupported(XMLInputFactory factory, String property, Object value) {
    if (factory.isPropertySupported(property)) {
      factory.setProperty(property, value);
    }
  }

  static byte[] readRegularFileBytes(Path safeFile) throws IOException {
    return SdbImportLimits.readRegularFileBytes(safeFile, SdbImportLimits.DEFAULT.maxFileBytes());
  }

  private void importFile(
      Connection connection,
      Path realRoot,
      Path file,
      String sourceFile,
      XMLInputFactory factory,
      SdbManifestVerifier manifest)
      throws Exception {
    Path safeFile = SdbImportLimits.verifySafeFile(realRoot, file);
    byte[] bytes = SdbImportLimits.readRegularFileBytes(safeFile, limits.maxFileBytes());
    String digest = java.util.HexFormat.of()
        .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    manifest.verify(sourceFile, digest);
    if (sourceAlreadyImported(connection, sourceFile, digest)) {
      return;
    }

    var statementsByShape = new LinkedHashMap<String, PreparedStatement>(16, 0.75f, true);
    var reader = createSourceReader(factory, new ByteArrayInputStream(bytes), bytes);
    try (AutoCloseable statements = () -> closeStatements(statementsByShape.values());
        AutoCloseable source = reader::close) {
      var scanner = new RecordScanner(limits);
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

  private record PathSegment(String name, boolean scalar) {}

  private static final class RecordFrame {
    final Row row;
    final int depth;
    final Deque<PathSegment> fieldPath = new ArrayDeque<>();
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
    private final SdbImportLimits limits;
    private final Map<String, Integer> rootCounts = new HashMap<>();
    private final Deque<RecordFrame> openRecords = new ArrayDeque<>();
    private final List<RecordFrame> entries = new ArrayList<>();
    private int elementDepth;

    RecordScanner(SdbImportLimits limits) {
      this.limits = limits;
    }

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

    private void handleStart(XMLStreamReader reader) throws XMLStreamException {
      elementDepth++;
      if (elementDepth > limits.maxElementDepth()) {
        throw new XMLStreamException(
            "XML 元素嵌套深度超出上限: " + elementDepth + " > " + limits.maxElementDepth());
      }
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

    private void startItem(RecordFrame record, String type, String value)
        throws XMLStreamException {
      if (type != null && type.contains("::")) {
        if (entries.size() >= limits.maxRecordsPerFile()) {
          throw new XMLStreamException("SDB 单文件记录数超出上限: > " + limits.maxRecordsPerFile());
        }
        String parentType = record == null ? "" : record.row.type;
        var siblings = record == null ? rootCounts : record.childCounts;
        int ordinal = siblings.merge(type, 1, Integer::sum) - 1;
        RecordFrame child =
            new RecordFrame(new Row(type), elementDepth, parentType, record, ordinal);
        openRecords.push(child);
        entries.add(child);
      } else if (record != null) {
        String rawPath = pathKey(record.fieldPath);
        validateRawPath(rawPath);
        record.row.append(rawPath, value);
        enforceFieldLimit(record.row);
      }
    }

    private void startField(RecordFrame record, String localName, String value)
        throws XMLStreamException {
      Deque<PathSegment> deque = record.fieldPath;
      if (value != null) {
        String prefix = deque.isEmpty() ? "" : pathKey(deque) + "/";
        String rawPath = prefix + localName;
        validateRawPath(rawPath);
        record.row.put(rawPath, value);
        enforceFieldLimit(record.row);
        deque.push(new PathSegment(localName, true));
      } else {
        deque.push(new PathSegment(localName, false));
      }
    }

    private void enforceFieldLimit(Row row) throws XMLStreamException {
      if (row.cols.size() > limits.maxFieldsPerRow()) {
        throw new XMLStreamException(
            "SDB 单行字段数超出上限: " + row.cols.size() + " > " + limits.maxFieldsPerRow());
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

    private static void finishField(Deque<PathSegment> fieldPath, String closedName) {
      PathSegment segment = fieldPath.peek();
      if (segment == null) {
        return;
      }
      boolean scalarEnded = segment.scalar() && segment.name().equals(closedName);
      boolean objectEnded =
          !segment.scalar() && !"item".equals(closedName) && segment.name().equals(closedName);
      if (scalarEnded || objectEnded) {
        fieldPath.pop();
      }
    }
  }

  private static String pathKey(Deque<PathSegment> deque) {
    if (deque.isEmpty()) {
      return "array";
    }
    var entries = new ArrayList<String>(deque.size());
    for (PathSegment segment : deque) {
      entries.add(segment.name());
    }
    Collections.reverse(entries);
    return String.join("/", entries);
  }

  private static void validateRawPath(String rawPath) throws XMLStreamException {
    for (int i = 0; i < rawPath.length(); i++) {
      if (Character.isISOControl(rawPath.charAt(i))) {
        throw new XMLStreamException("SDB 字段路径包含非法控制字符");
      }
    }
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
