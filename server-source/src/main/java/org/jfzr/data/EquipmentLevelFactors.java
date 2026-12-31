/* 【模块职责】以原始等级系数 XML 维护装备静态投影，不涉及角色行。
 * 【上游入口与下游输出】EquipmentMigration 在同一 SQLite 事务调用；成功后源与键回执匹配。
 * 【线程模型与不变量】源变化只替换旧原始投影；相同源仅补缺失键并保留管理员修正。
 * 【安全修改指南】拒绝不完整写入，直接使用私有库回归；不调整装备数值或原始 XML。
 */

package org.jfzr.data;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Owns the static level-factor projection inside the caller's equipment transaction. */
final class EquipmentLevelFactors {
  private static final String ORIGIN = "ItemStatusByLevel.xml";
  private static final String SOURCE_RECEIPT = "level-factor-source";
  private static final String KEYS_RECEIPT = "level-factor-keys";
  private static final int INSERT_CHUNK = 128;
  private static final String EXPECTED = "temp.equipment_factor_expected";
  private static final String COLUMNS = "level,status_key,factor,source";

  private EquipmentLevelFactors() {}

  private record Key(long level, String status) {}
  private record Factor(double value, String source) {}

  static void apply(Connection connection, Path source) throws Exception {
    if (!Files.isRegularFile(source)) {
      return;
    }
    String previousSource = receipt(connection, SOURCE_RECEIPT);
    String previousKeys = receipt(connection, KEYS_RECEIPT);
    if (!previousKeys.isEmpty() && previousSource.equals(sourceDigest(source))
        && previousKeys.equals(keyDigest(connection))) {
      return;
    }
    // Hash the exact parsed bytes, including if the file was replaced during the warm check.
    byte[] document = Files.readAllBytes(source);
    String digest = "sha256:" + hex(MessageDigest.getInstance("SHA-256").digest(document));
    boolean unchanged = digest.equals(previousSource);
    var authored = parse(document);
    buildExpected(connection, authored, unchanged);
    replaceMissing(connection, unchanged);
    String keys = keyDigest(connection);
    writeReceipt(connection, SOURCE_RECEIPT, digest);
    writeReceipt(connection, KEYS_RECEIPT, keys);
    if (!matchesExpected(connection) || !digest.equals(receipt(connection, SOURCE_RECEIPT))
        || !keys.equals(receipt(connection, KEYS_RECEIPT))) {
      throw new SQLException("Equipment level factor projection or receipt does not match");
    }
    try (var statement = connection.createStatement()) {
      statement.execute("DROP TABLE " + EXPECTED);
    }
  }

  private static void buildExpected(Connection connection, Map<Key, Factor> authored, boolean unchanged)
      throws SQLException {
    // This connection is owned by EquipmentMigration. SQLite keeps the expected projection private
    // and verifies exact values without materializing two complete Java maps.
    try (var statement = connection.createStatement()) {
      statement.execute("CREATE TEMP TABLE equipment_factor_expected(level INTEGER NOT NULL,"
          + "status_key TEXT NOT NULL,factor REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(level,status_key))");
    }
    String sql = "INSERT INTO " + EXPECTED + " SELECT " + COLUMNS + " FROM equipment_level_status";
    if (!unchanged) {
      sql += " WHERE source<>?";
    }
    try (var copy = connection.prepareStatement(sql)) {
      if (!unchanged) {
        copy.setString(1, ORIGIN);
      }
      copy.executeUpdate();
    }
    insertAuthored(connection, new ArrayList<>(authored.entrySet()));
  }

  private static void insertAuthored(Connection connection, List<Map.Entry<Key, Factor>> entries)
      throws SQLException {
    int fullEnd = entries.size() / INSERT_CHUNK * INSERT_CHUNK;
    if (fullEnd > 0) {
      try (var insert = connection.prepareStatement(insertSql(INSERT_CHUNK))) {
        for (int start = 0; start < fullEnd; start += INSERT_CHUNK) {
          insertChunk(insert, entries.subList(start, start + INSERT_CHUNK));
        }
      }
    }
    if (fullEnd < entries.size()) {
      var tail = entries.subList(fullEnd, entries.size());
      try (var insert = connection.prepareStatement(insertSql(tail.size()))) {
        insertChunk(insert, tail);
      }
    }
  }

  private static String insertSql(int size) {
    return "INSERT INTO " + EXPECTED + "(" + COLUMNS + ") VALUES (?,?,?,?)"
        + ",(?,?,?,?)".repeat(size - 1) + " ON CONFLICT(level,status_key) DO NOTHING";
  }

  private static void insertChunk(PreparedStatement insert, List<Map.Entry<Key, Factor>> rows)
      throws SQLException {
    int parameter = 1;
    for (var entry : rows) {
      insert.setLong(parameter++, entry.getKey().level());
      insert.setString(parameter++, entry.getKey().status());
      insert.setDouble(parameter++, entry.getValue().value());
      insert.setString(parameter++, ORIGIN);
    }
    insert.executeUpdate();
  }

  private static void replaceMissing(Connection connection, boolean unchanged) throws SQLException {
    if (!unchanged) {
      try (var delete = connection.prepareStatement("DELETE FROM equipment_level_status WHERE source=?")) {
        delete.setString(1, ORIGIN);
        delete.executeUpdate();
      }
    }
    String sql = "INSERT INTO equipment_level_status(" + COLUMNS + ") SELECT "
        + "wanted.level,wanted.status_key,wanted.factor,wanted.source FROM " + EXPECTED + " wanted "
        + "WHERE NOT EXISTS(SELECT 1 FROM equipment_level_status old "
        + "WHERE old.level=wanted.level AND old.status_key=wanted.status_key)";
    try (var insert = connection.createStatement()) {
      insert.executeUpdate(sql);
    }
  }

  private static boolean matchesExpected(Connection connection) throws SQLException {
    // Both sides have the same composite primary key. Use indexed lookups instead of sorting
    // the complete rows into two EXCEPT temporary B-trees.
    String key = "actual.level=wanted.level AND actual.status_key=wanted.status_key";
    String sql = "SELECT EXISTS(SELECT 1 FROM " + EXPECTED + " wanted WHERE NOT EXISTS("
        + "SELECT 1 FROM equipment_level_status actual WHERE " + key
        + " AND actual.factor=wanted.factor AND actual.source=wanted.source)) OR EXISTS("
        + "SELECT 1 FROM equipment_level_status actual WHERE NOT EXISTS(SELECT 1 FROM "
        + EXPECTED + " wanted WHERE " + key + "))";
    try (var statement = connection.createStatement(); var row = statement.executeQuery(sql)) {
      return row.next() && row.getInt(1) == 0;
    }
  }

  private static String receipt(Connection connection, String key) throws SQLException {
    try (var query = connection.prepareStatement("SELECT value FROM equipment_meta WHERE key=?")) {
      query.setString(1, key);
      try (var row = query.executeQuery()) {
        return row.next() ? row.getString(1) : "";
      }
    }
  }

  private static void writeReceipt(Connection connection, String key, String value) throws SQLException {
    if (value.equals(receipt(connection, key))) {
      return;
    }
    String sql = "INSERT INTO equipment_meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value";
    try (var write = connection.prepareStatement(sql)) {
      write.setString(1, key);
      write.setString(2, value);
      write.executeUpdate();
    }
  }

  // The warm path verifies the exact ordered key set without materializing 12,200 Java rows.
  // Hex encoding makes both key components and the separators unambiguous, including custom text.
  private static String keyDigest(Connection connection) throws Exception {
    String sql = "SELECT coalesce(group_concat(hex(CAST(level AS BLOB)) || ':' "
        + "|| hex(CAST(status_key AS BLOB)),char(10)),'') FROM "
        + "(SELECT level,status_key FROM equipment_level_status ORDER BY level,status_key COLLATE BINARY)";
    try (var statement = connection.createStatement(); var row = statement.executeQuery(sql)) {
      if (!row.next()) {
        throw new SQLException("Missing equipment level factor key projection");
      }
      byte[] keys = row.getString(1).getBytes(StandardCharsets.US_ASCII);
      return "sha256:" + hex(MessageDigest.getInstance("SHA-256").digest(keys));
    }
  }

  private static String sourceDigest(Path source) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    byte[] block = new byte[64 * 1024];
    try (var input = Files.newInputStream(source)) {
      for (int count; (count = input.read(block)) != -1; ) {
        digest.update(block, 0, count);
      }
    }
    return "sha256:" + hex(digest.digest());
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private static Map<Key, Factor> parse(byte[] document) throws Exception {
    XMLInputFactory xml = XMLInputFactory.newFactory();
    xml.setProperty("javax.xml.stream.supportDTD", false);
    xml.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    try (var input = new ByteArrayInputStream(document)) {
      XMLStreamReader reader = xml.createXMLStreamReader(input);
      try {
        return readFactors(reader);
      } finally {
        reader.close();
      }
    }
  }

  private static Map<Key, Factor> readFactors(XMLStreamReader reader) throws Exception {
    var result = new LinkedHashMap<Key, Factor>();
    int level = 0;
    String status = null;
    while (reader.hasNext()) {
      if (reader.next() != XMLStreamConstants.START_ELEMENT) {
        continue;
      }
      String name = reader.getLocalName();
      String type = reader.getAttributeValue(null, "type");
      String value = reader.getAttributeValue(null, "value");
      if ("key".equals(name) && "int".equals(type)) {
        level = Integer.parseInt(value);
        status = null;
      } else if ("key".equals(name) && "wstring".equals(type)) {
        status = value;
      } else if ("value".equals(name) && ("float".equals(type) || "int".equals(type))) {
        if (level <= 0 || status == null) {
          throw new XMLStreamException("Equipment factor has no level/status key");
        }
        result.put(new Key(level, status), new Factor(number(type, value, status), ORIGIN));
        status = null;
      }
    }
    if (result.isEmpty()) {
      throw new XMLStreamException("No equipment level factors in source");
    }
    return result;
  }

  private static double number(String type, String value, String status) throws XMLStreamException {
    double factor = "int".equals(type) ? Integer.parseInt(value) : Double.parseDouble(value);
    if (!Double.isFinite(factor)) {
      throw new XMLStreamException("Non-finite equipment factor for " + status);
    }
    return factor == 0.0 ? 0.0 : factor;
  }
}
