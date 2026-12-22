/* 【模块职责】将可接受的原始 SDB XML 文档离线投影成静态表。
 * 【上游入口与下游输出】Bootstrap 和 ServerEntry 调 importAll，写行、来源、字段映射与摘要。
 * 【线程模型与不变量】以源文件为提交单位；匹配摘要才可跳过一个文件，失败只回滚当前文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成资源验证冲突字段、源变化及二次导入，不用生产档试迁移。
 */

package org.jfzr.data.sdb;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SdbImporter {
  private static final Logger log = LoggerFactory.getLogger(SdbImporter.class);
  private static final int MAX_INCLUDE_DEPTH = 8;
  private static final int RECORD_DEPTH = 3;
  private final Database db;
  private final Map<String, LinkedHashSet<String>> schema = new LinkedHashMap<>();
  private final Map<String, Integer> rowCount = new LinkedHashMap<>();
  private final Map<String, String> sourceOf = new LinkedHashMap<>();
  private final Map<String, Map<String, String>> fieldNames = new HashMap<>();
  private final Map<String, Set<String>> occupiedColumns = new HashMap<>();
  private final Map<String, String> canonicalTables = new HashMap<>();
  private final Set<String> createdTables = new LinkedHashSet<>();
  private final Deque<SdbImporter.Deferred> deferred = new ArrayDeque<>();

  public SdbImporter(Database inputDb) {
    this.db = inputDb;
  }

  public List<SdbImporter.TableResult> importAll(Path inputPath) {
    if (!Files.isDirectory(inputPath)) {
      throw new IllegalArgumentException("\u4e0d\u662f\u76ee\u5f55: " + inputPath.toAbsolutePath());
    } else {
      inputPath = inputPath.toAbsolutePath().normalize();
      schema.clear();
      sourceOf.clear();
      rowCount.clear();
      createdTables.clear();
      canonicalTables.clear();
      fieldNames.clear();
      occupiedColumns.clear();
      deferred.clear();
      ArrayList entries = new ArrayList();

      try (Stream<Path> stream = Files.walk(inputPath)) {
        stream
            .filter(localPath -> Files.isRegularFile(localPath))
            .filter(
                path2 -> path2.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml"))
            .sorted()
            .forEach(entries::add);
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u679a\u4e3e\u76ee\u5f55\u5931\u8d25: " + inputPath, failure);
      }

      log.info("\u53d1\u73b0 {} \u4e2a XML \u6587\u4ef6", entries.size());
      LinkedHashSet members = new LinkedHashSet();

      for (Path currentPath : (java.lang.Iterable<Path>) (java.lang.Iterable<?>) (entries)) {
        try {
          this.parseFile(currentPath, inputPath, 0, members);
        } catch (Exception currentFailure) {
          throw new IllegalStateException(
              "SDB import stopped at " + inputPath.relativize(currentPath), currentFailure);
        }
      }

      ArrayList<SdbImporter.TableResult> tableResultList = new ArrayList<>();

      for (Entry entry : this.schema.entrySet()) {
        tableResultList.add(
            new SdbImporter.TableResult(
                (String) entry.getKey(),
                this.sourceOf.getOrDefault(entry.getKey(), "?"),
                this.rowCount.getOrDefault(entry.getKey(), 0),
                ((LinkedHashSet) entry.getValue()).size()));
      }

      tableResultList.sort(
          (tableResult, inputTableResult) ->
              Integer.compare(inputTableResult.rows(), tableResult.rows()));
      return tableResultList;
    }
  }

  private void parseFile(Path inputPath, Path localPath, int offset, Set<Path> pathList)
      throws Exception {
    Path currentPath = inputPath.toAbsolutePath().normalize();
    if (offset > 8 || !pathList.add(currentPath) || !Files.exists(currentPath)) {
      return;
    }

    byte[] allBytes = Files.readAllBytes(currentPath);
    String text = localPath.relativize(currentPath).toString().replace('\\', '/');
    XMLInputFactory xmlInputFactory = XMLInputFactory.newInstance();
    xmlInputFactory.setProperty("javax.xml.stream.isCoalescing", Boolean.TRUE);
    xmlInputFactory.setProperty("javax.xml.stream.supportDTD", Boolean.FALSE);
    xmlInputFactory.setProperty("javax.xml.stream.isSupportingExternalEntities", Boolean.FALSE);

    try (ByteArrayInputStream sourceStream = new ByteArrayInputStream(allBytes);
        Connection connection = this.db.open()) {
      connection.setAutoCommit(false);
      String digest =
          java.util.HexFormat.of()
              .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(allBytes));
      createImportMetadataTables(connection);
      if (commitMatchingSource(connection, text, digest)) {
        return;
      }
      LinkedHashMap<String, PreparedStatement> orderedLookup = new LinkedHashMap<>();
      XMLStreamReader reader = createSourceReader(xmlInputFactory, sourceStream, allBytes);
      try (AutoCloseable statements = () -> closeStatements(orderedLookup.values());
          AutoCloseable source = reader::close) {
        var scanner = new RecordScanner(localPath, offset);
        scanner.read(reader);
        writeSourceRows(connection, orderedLookup, scanner.entries, text);
        stampImportedSource(connection, text, digest);
      } catch (Exception failure) {
        rollbackImport(connection, failure);
        throw failure;
      }

      connection.commit();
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

  private static boolean commitMatchingSource(Connection connection, String text, String digest)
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
        connection.commit();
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
      Map<String, PreparedStatement> orderedLookup,
      List<RecordFrame> entries,
      String text)
      throws SQLException {
    for (RecordFrame rec : entries) {
      long parent = rec.parent == null ? 0L : rec.parent.rowId;
      rec.rowId =
          writeRow(connection, orderedLookup, rec.row, text, rec.parentType, parent, rec.ordinal);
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
      try {
        statement.close();
      } catch (Exception failure) {
        if (first == null) {
          first = failure;
        } else if (first != failure) {
          first.addSuppressed(failure);
        }
      }
    }
    if (first != null) {
      throw first;
    }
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
  private final class RecordScanner {
    private final Path localPath;
    private final int offset;
    private final Map<String, Integer> lookup = new HashMap<>();
    private final Deque<RecordFrame> arrayDeque = new ArrayDeque<>();
    private final List<RecordFrame> entries = new ArrayList<>();
    private String currentText;
    private int currentNumber = -1;
    private int localNumber;

    RecordScanner(Path localPath, int offset) {
      this.localPath = localPath;
      this.offset = offset;
    }

    void read(XMLStreamReader reader) throws XMLStreamException {
      while (reader.hasNext()) {
        int number2 = reader.next();
        if (number2 == XMLStreamConstants.START_ELEMENT) {
          handleStart(reader);
        } else if (number2 == XMLStreamConstants.END_ELEMENT) {
          handleEnd(reader.getLocalName());
        }
      }
    }

    private void handleStart(XMLStreamReader reader) {
      localNumber++;
      String localName = reader.getLocalName();
      String currentAttr = attr(reader, "type");
      String localAttr = attr(reader, "value");
      RecordFrame currentRec = arrayDeque.peek();
      if ("item".equals(localName)) {
        startItem(currentRec, currentAttr, localAttr);
      } else if (currentRec != null && localNumber > currentRec.depth) {
        startField(currentRec, localName, localAttr);
      }
    }

    private void startItem(RecordFrame currentRec, String currentAttr, String localAttr) {
      if (currentAttr != null && currentAttr.contains("::")) {
        String localText = currentRec == null ? "" : currentRec.row.type;
        int number3 =
            currentRec == null
                ? lookup.getOrDefault(currentAttr, 0)
                : currentRec.childCounts.merge(currentAttr, 1, Integer::sum) - 1;
        if (currentRec == null) {
          lookup.merge(currentAttr, 1, Integer::sum);
        }
        RecordFrame localRec =
            new RecordFrame(new Row(currentAttr), localNumber, localText, currentRec, number3);
        arrayDeque.push(localRec);
        entries.add(localRec);
      } else if (currentRec == null && "resource".equals(currentAttr) && localAttr != null) {
        currentText = localAttr;
        currentNumber = localNumber;
      } else if (currentRec != null) {
        currentRec.row.append(pathKey(currentRec.fieldPath), localAttr);
      }
    }

    private void startField(RecordFrame currentRec, String localName, String localAttr) {
      Deque<String> deque = currentRec.fieldPath;
      if (localAttr != null) {
        String text2 = deque.isEmpty() ? "" : pathKey(deque) + "/";
        currentRec.row.put(text2 + localName, localAttr);
        deque.push("\u0000skip:" + localName);
      } else {
        deque.push(localName);
      }
    }

    private void handleEnd(String currentLocalName) {
      RecordFrame currentRec = arrayDeque.peek();
      if (currentRec != null && localNumber > currentRec.depth) {
        finishField(currentRec.fieldPath, currentLocalName);
      }
      if ("item".equals(currentLocalName)) {
        finishItem(currentRec);
      }
      localNumber--;
    }

    private void finishField(Deque<String> currentDeque, String currentLocalName) {
      if (currentDeque.isEmpty()) {
        return;
      }
      String top = currentDeque.peek();
      if (top.startsWith("\u0000skip:") && top.endsWith(":" + currentLocalName)) {
        currentDeque.pop();
      } else if (!"item".equals(currentLocalName) && top.equals(currentLocalName)) {
        currentDeque.pop();
      }
    }

    private void finishItem(RecordFrame currentRec) {
      if (currentRec != null && currentRec.depth == localNumber) {
        arrayDeque.pop();
      } else if (currentRec == null && currentText != null && currentNumber == localNumber) {
        Path path2 = resolveInclude(localPath, currentText);
        currentText = null;
        currentNumber = -1;
        if (path2 != null) {
          SdbImporter.this.deferred.push(new Deferred(path2, offset + 1));
        }
      }
    }
  }

  private static String pathKey(Deque<String> deque) {
    if (deque.isEmpty()) {
      return "array";
    } else {
      ArrayList entries = new ArrayList(deque);
      Collections.reverse(entries);
      return String.join("/", entries);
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

  private static Path resolveInclude(Path inputPath, String inputType) {
    String startsWith;
    if (inputType.startsWith("/Database/")) {
      startsWith = inputType.substring("/Database/".length());
    } else {
      if (inputType.startsWith("/")) {
        startsWith = inputType.substring(1);
      } else {
        startsWith = inputType;
      }
    }

    Path currentPath = inputPath.resolve(startsWith).normalize();
    return Files.exists(currentPath) ? currentPath : null;
  }

  static String tableNameOf(String tableNameOfKey, String inputType) {
    String text = tableNameOfKey != null && !tableNameOfKey.isBlank() ? tableNameOfKey : inputType;
    int lastIndexOf = text.lastIndexOf("::");
    if (lastIndexOf >= 0) {
      text = text.substring(lastIndexOf + 2);
    }

    String currentColName = colName(text);
    return currentColName.isEmpty() ? "unknown" : currentColName;
  }

  static String colName(String colNameKey) {
    StringBuilder textBuilder = new StringBuilder(colNameKey.length());

    for (char character : colNameKey.toCharArray()) {
      textBuilder.append(
          !Character.isLetterOrDigit(character) && character != '_' ? '_' : character);
    }

    if (textBuilder.length() == 0) {
      textBuilder.append('_');
    }

    if (Character.isDigit(textBuilder.charAt(0))) {
      textBuilder.insert(0, '_');
    }

    return textBuilder.toString();
  }

  private static String asciiKey(String name) {
    StringBuilder key = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char ch = name.charAt(i);
      key.append(ch >= 'A' && ch <= 'Z' ? (char) (ch + ('a' - 'A')) : ch);
    }
    return key.toString();
  }

  private String columnFor(Connection connection, String table, String raw, Set<String> schema)
      throws SQLException {
    Map<String, String> names = fieldNames.get(table);
    if (names == null) {
      names = new HashMap<>();
      Set<String> occupied = new java.util.HashSet<>();
      for (String col : schema) {
        occupied.add(asciiKey(col));
      }

      try (var findSdbSourceFieldMap =
          connection.prepareStatement(
              "SELECT raw_path,column_name FROM sdb_source_field_map WHERE table_name=?")) {
        findSdbSourceFieldMap.setString(1, table);
        try (var rows = findSdbSourceFieldMap.executeQuery()) {
          while (rows.next()) {
            names.put(rows.getString(1), rows.getString(2));
            occupied.add(asciiKey(rows.getString(2)));
          }
        }
      }
      fieldNames.put(table, names);
      occupiedColumns.put(table, occupied);
    }
    if (names.containsKey(raw)) {
      return names.get(raw);
    }

    String base = colName(raw.replace('/', '_'));
    if (Set.of("row_id", "src_file", "_parent_type", "_parent_row_id", "_ordinal")
        .contains(asciiKey(base))) {
      base = "f_" + base;
    }

    String candidate = base;
    Set<String> occupied = occupiedColumns.get(table);
    // A pre-existing catalog column may be adopted only by its exact spelling.
    if (occupied.contains(asciiKey(candidate))
        && (!schema.contains(candidate) || names.containsValue(candidate))) {
      int suffix = 2;
      do {
        candidate = base + "_" + suffix++;
      } while (occupied.contains(asciiKey(candidate)));
    }
    try (var save = connection.prepareStatement("INSERT INTO sdb_source_field_map VALUES(?,?,?)")) {
      save.setString(1, table);
      save.setString(2, raw);
      save.setString(3, candidate);
      save.executeUpdate();
    }
    occupied.add(asciiKey(candidate));
    names.put(raw, candidate);
    return candidate;
  }

  private long writeRow(
      Connection inputType,
      Map<String, PreparedStatement> preparedStatementByKey,
      SdbImporter.Row inputRow,
      String writeRowKey,
      String inputWriteRowKey,
      long writeRowId,
      int offset)
      throws SQLException {
    String proposed = tableNameOf(inputRow.type, "record");
    // SQLite treats ASCII case variants as one physical table. All state for
    // both spellings must therefore share one key, including the source stamp check.
    String text = canonicalTables.computeIfAbsent(asciiKey(proposed), ignored -> proposed);
    LinkedHashSet members =
        this.schema.computeIfAbsent(text, localWriteRowKey -> new LinkedHashSet<>());
    this.sourceOf.putIfAbsent(text, writeRowKey);

    for (String currentText : new String[] {"_parent_type", "_parent_row_id", "_ordinal"}) {
      members.add(currentText);
    }

    boolean currentAdd = this.createdTables.add(text);
    if (currentAdd) {
      try (Statement probe = inputType.createStatement();
          ResultSet columns = probe.executeQuery("PRAGMA table_info(" + quote(text) + ")")) {
        while (columns.next()) {
          members.add(columns.getString("name"));
        }
      }
    }
    ArrayList entries = new ArrayList();
    LinkedHashMap orderedLookup = new LinkedHashMap();

    for (String localText : inputRow.cols.keySet()) {
      String currentColumnFor = columnFor(inputType, text, localText, members);
      orderedLookup.put(localText, currentColumnFor);
      if (members.add(currentColumnFor)) {
        entries.add(currentColumnFor);
      }
    }

    ensureRowTableShape(inputType, text, currentAdd, members, entries);

    checkLegacyCatalogRows(inputType, preparedStatementByKey, text, writeRowKey);
    return insertCatalogRow(
        inputType,
        preparedStatementByKey,
        inputRow,
        writeRowKey,
        inputWriteRowKey,
        writeRowId,
        offset,
        text,
        orderedLookup);
  }

  private long insertCatalogRow(
      Connection inputType,
      Map<String, PreparedStatement> preparedStatementByKey,
      SdbImporter.Row inputRow,
      String writeRowKey,
      String inputWriteRowKey,
      long writeRowId,
      int offset,
      String text,
      LinkedHashMap orderedLookup)
      throws SQLException {
    ArrayList<String> currentEntries = new ArrayList<>();
    ArrayList localEntries = new ArrayList();
    currentEntries.add("src_file");
    localEntries.add(writeRowKey);
    currentEntries.add("_parent_type");
    localEntries.add(inputWriteRowKey);
    currentEntries.add("_parent_row_id");
    localEntries.add(String.valueOf(writeRowId));
    currentEntries.add("_ordinal");
    localEntries.add(String.valueOf(offset));

    for (Entry entry :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (orderedLookup.entrySet())) {
      String rawPath = (String) entry.getKey();
      String columnName = (String) entry.getValue();
      String rawValue = inputRow.cols.get(rawPath);
      currentEntries.add(columnName);
      localEntries.add(SdbScalarOverrides.normalizeImportedValue(text, columnName, rawValue));
    }

    String text4 =
        "INSERT INTO "
            + quote(text)
            + " ("
            + String.join(",", currentEntries.stream().map(SdbImporter::quote).toList())
            + ") VALUES ("
            + String.join(",", Collections.nCopies(currentEntries.size(), "?"))
            + ")";
    PreparedStatement localStatement =
        (PreparedStatement)
            preparedStatementByKey.get(text + "|" + String.join(",", currentEntries));
    if (localStatement == null) {
      localStatement = inputType.prepareStatement(text4);
      preparedStatementByKey.put(text + "|" + String.join(",", currentEntries), localStatement);
    }

    for (int index = 0; index < localEntries.size(); index++) {
      localStatement.setString(index + 1, (String) localEntries.get(index));
    }

    localStatement.executeUpdate();
    this.rowCount.merge(text, 1, Integer::sum);

    long identifier;
    try (Statement statement2 = inputType.createStatement();
        ResultSet currentRows = statement2.executeQuery("SELECT last_insert_rowid()"); ) {
      identifier = currentRows.next() ? currentRows.getLong(1) : 0L;
    }

    return identifier;
  }

  private static String quote(String quoteKey) {
    return "\"" + quoteKey.replace("\"", "\"\"") + "\"";
  }

  private static String sha256(byte[] payload) throws Exception {
    MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
    byte[] currentDigest = messageDigest.digest(payload);
    StringBuilder textBuilder = new StringBuilder(currentDigest.length * 2);

    for (byte flag : currentDigest) {
      textBuilder.append(String.format("%02x", flag));
    }

    return textBuilder.toString();
  }

  public Set<String> tables() {
    return new TreeSet<>(this.schema.keySet());
  }

  private static record Deferred(Path path, int depth) {}

  private static final class Row {
    final String type;
    final LinkedHashMap<String, String> cols = new LinkedHashMap<>();

    Row(String inputType) {
      this.type = inputType;
    }

    void put(String putKey, String inputPutKey) {
      if (inputPutKey != null) {
        this.cols.putIfAbsent(putKey, inputPutKey);
      }
    }

    void append(String appendKey, String inputAppendKey) {
      if (inputAppendKey != null) {
        this.cols.merge(
            appendKey,
            inputAppendKey,
            (localAppendKey, appendKey2) -> localAppendKey + "|" + appendKey2);
      }
    }
  }

  public static record TableResult(String table, String sourceFile, int rows, int columns) {}

  private static void ensureRowTableShape(
      Connection inputType, String text, boolean currentAdd, LinkedHashSet members, List entries)
      throws SQLException {
    try (Statement currentStatement = inputType.createStatement()) {
      if (currentAdd && !members.contains("row_id")) {
        StringBuilder textBuilder =
            new StringBuilder(
                "CREATE TABLE IF NOT EXISTS "
                    + quote(text)
                    + " (row_id INTEGER PRIMARY KEY AUTOINCREMENT, src_file TEXT");

        for (String text2 : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
          textBuilder.append(", ").append(quote(text2)).append(" TEXT");
        }

        textBuilder.append(')');
        currentStatement.execute(textBuilder.toString());
      } else {
        for (String text3 : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          currentStatement.execute(
              "ALTER TABLE " + quote(text) + " ADD COLUMN " + quote(text3) + " TEXT");
        }
      }
    }
  }

  private static void checkLegacyCatalogRows(
      Connection inputType,
      Map<String, PreparedStatement> preparedStatementByKey,
      String text,
      String writeRowKey)
      throws SQLException {
    String legacyKey = text + "|legacy-file-check|" + writeRowKey;
    if (!preparedStatementByKey.containsKey(legacyKey)) {
      PreparedStatement prior =
          inputType.prepareStatement("SELECT 1 FROM " + quote(text) + " WHERE src_file=? LIMIT 1");
      preparedStatementByKey.put(legacyKey, prior);
      prior.setString(1, writeRowKey);
      try (ResultSet rows = prior.executeQuery()) {
        if (rows.next()) {
          throw new SQLException(
              "Catalog contains rows for this source without an import stamp; rebuild separately");
        }
      }
    }
  }
}
