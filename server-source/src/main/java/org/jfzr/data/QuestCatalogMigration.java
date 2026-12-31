/* 【模块职责】识别已有导入标记却漏掉的启用规则，逐项核对源表后只补缺行。
 * 【上游入口与下游输出】QuestRulesMigration 调用；读 Quest，写 quest_rule_definition、gameplay_import_state。
 * 【线程模型与不变量】复用上游启动事务；不覆盖原有或自定义定义，不借用禁用文件的同名行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动签名与来源匹配后运行 QuestCorpusRegression，验证同数量替换和故障回滚。
 */

package org.jfzr.data;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import org.jfzr.world.quest.QuestXmlCorpus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class QuestCatalogMigration {
  private static final Logger LOG = LoggerFactory.getLogger(QuestCatalogMigration.class);
  private static final VarHandle WORD =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());
  private static final long BYTE_ONES = 0x0101010101010101L;
  private static final long BYTE_HIGH_BITS = 0x8080808080808080L;
  private static final String KEY = "quest-enabled-catalog-v2";
  private static final String INSERT = """
      INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)
      VALUES(?, ?, ?, ?, ?)
      """;

  private QuestCatalogMigration() {}

  private record SourceRow(String id, String category, int level, String source) {}

  static void reconcile(Path root, Connection connection, boolean seeded) throws Exception {
    String original = QuestXmlCorpus.fingerprint(root);
    String previous = stamp(connection, KEY);
    if (previous != null && previous.equals(original + ":" + signature(connection))) {
      return;
    }
    var catalog = QuestXmlCorpus.read(root);
    var trusted = sourceRows(connection);
    Set<String> existing = existingIds(connection);
    int absent = unverifiedSources(catalog, trusted, existing);
    if (absent > 0) {
      if (!seeded) {
        throw new IllegalStateException("Missing static source rows for " + absent + " enabled quests");
      }
      LOG.warn("Quest upgrade deferred: {} absent source rows; existing rules kept", absent);
      clearObsoleteMarker(connection);
      return;
    }
    int added = appendMissing(connection, catalog, existing);
    if (!original.equals(QuestXmlCorpus.fingerprint(root))) {
      throw new IllegalStateException("Quest sources changed while importing");
    }
    if (!existingIds(connection).containsAll(catalog.enabled().keySet())) {
      throw new IllegalStateException("Quest rule import incomplete");
    }
    mark(connection, KEY, original + ":" + signature(connection));
    LOG.info("Quest sources={} enabled={} inserted={} duplicateRows={} divergentRows={}",
        catalog.sources().size(), catalog.enabled().size(), added,
        catalog.duplicateIds().size(), catalog.conflictingIds().size());
  }

  private static int unverifiedSources(
      QuestXmlCorpus.Snapshot catalog, Set<SourceRow> trusted, Set<String> existing) {
    int missing = 0;
    for (var entry : catalog.enabled().values()) {
      var rule = entry.rule();
      var candidate = new SourceRow(rule.id(), rule.category(), rule.level(), entry.source());
      if (!existing.contains(rule.id()) && !trusted.contains(candidate)) {
        missing++;
      }
    }
    return missing;
  }

  private static void clearObsoleteMarker(Connection connection) throws Exception {
    try (var remove = connection.prepareStatement("DELETE FROM gameplay_import_state WHERE source=?")) {
      remove.setString(1, KEY);
      remove.executeUpdate();
      if (stamp(connection, KEY) != null) {
        throw new java.sql.SQLException("Obsolete quest import marker was not removed");
      }
    }
  }

  private static int appendMissing(Connection connection, QuestXmlCorpus.Snapshot catalog, Set<String> existing)
      throws Exception {
    int count = 0;
    try (var insert = connection.prepareStatement(INSERT);
        var read = connection.prepareStatement("""
            SELECT category,level,definition_xml,source FROM quest_rule_definition WHERE quest_id=?
            """)) {
      for (var entry : catalog.enabled().values()) {
        var rule = entry.rule();
        if (existing.contains(rule.id())) {
          continue;
        }
        insert.setString(1, rule.id());
        insert.setString(2, rule.category());
        insert.setInt(3, rule.level());
        insert.setString(4, entry.xml());
        insert.setString(5, entry.source());
        if (insert.executeUpdate() != 1) {
          throw new java.sql.SQLException("Quest rule was not saved: " + rule.id());
        }
        verifyInserted(read, entry);
        count++;
      }
    }
    return count;
  }

  private static void verifyInserted(java.sql.PreparedStatement read, QuestXmlCorpus.Definition entry)
      throws java.sql.SQLException {
    var rule = entry.rule();
    read.setString(1, rule.id());
    try (var row = read.executeQuery()) {
      if (!row.next() || !rule.category().equals(row.getString(1))
          || rule.level() != row.getInt(2) || !entry.xml().equals(row.getString(3))
          || !entry.source().equals(row.getString(4))) {
        throw new java.sql.SQLException("Quest rule changed while writing: " + rule.id());
      }
    }
  }

  private static Set<SourceRow> sourceRows(Connection connection) throws Exception {
    var source = new HashSet<SourceRow>();
    String sql = "SELECT Id,Category,Level,src_file FROM Quest WHERE Id IS NOT NULL AND Category IS NOT NULL";
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        String level = rows.getString(3);
        int required = level == null || level.isBlank() ? 1 : Integer.parseInt(level);
        source.add(new SourceRow(rows.getString(1), rows.getString(2), required, rows.getString(4)));
      }
    }
    return source;
  }

  private static Set<String> existingIds(Connection connection) throws Exception {
    var installed = new HashSet<String>();
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT quest_id FROM quest_rule_definition")) {
      while (rows.next()) {
        installed.add(rows.getString(1));
      }
    }
    return installed;
  }

  private static String signature(Connection connection) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    boolean utf8 = utf8Database(connection);
    String sql = """
        SELECT quest_id, category, level, source, definition_xml
        FROM quest_rule_definition ORDER BY quest_id
        """;
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        for (int column = 1; column <= 4; column++) {
          digest.update(rows.getString(column).getBytes(StandardCharsets.UTF_8));
          digest.update((byte) 0);
        }
        // Ordinary XML is already UTF-8 in SQLite; only malformed or NUL-containing legacy text
        // needs the original JDBC string replacement semantics.
        byte[] definition = utf8 ? rows.getBytes(5) : null;
        if (definition == null || !directUtf8(definition)) {
          definition = rows.getString(5).getBytes(StandardCharsets.UTF_8);
        }
        digest.update(definition);
        digest.update((byte) 0);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static boolean utf8Database(Connection connection) throws java.sql.SQLException {
    try (var query = connection.createStatement();
        var rows = query.executeQuery("PRAGMA encoding")) {
      return rows.next() && "UTF-8".equalsIgnoreCase(rows.getString(1));
    }
  }

  private static boolean directUtf8(byte[] bytes) {
    int index = 0;
    while (index < bytes.length) {
      if (index + Long.BYTES <= bytes.length && asciiWord(bytes, index)) {
        index += Long.BYTES;
        continue;
      }
      int lead = bytes[index++] & 255;
      if (lead > 0 && lead < 128) {
        continue;
      }
      if (lead < 0xc2 || lead > 0xf4) {
        return false;
      }
      int extra = 1;
      if (lead >= 0xf0) {
        extra = 3;
      } else if (lead >= 0xe0) {
        extra = 2;
      }
      if (index + extra > bytes.length || !validSecond(lead, bytes[index] & 255)) {
        return false;
      }
      for (int offset = 1; offset < extra; offset++) {
        if (!continuation(bytes[index + offset] & 255)) {
          return false;
        }
      }
      index += extra;
    }
    return true;
  }

  private static boolean asciiWord(byte[] bytes, int index) {
    long word = (long) WORD.get(bytes, index);
    // Each byte must be nonzero and seven-bit; subtracting one exposes any zero byte's high bit.
    return ((word | (word - BYTE_ONES)) & BYTE_HIGH_BITS) == 0;
  }

  private static boolean continuation(int value) {
    return value >= 0x80 && value <= 0xbf;
  }

  private static boolean validSecond(int lead, int value) {
    return continuation(value)
        && (lead != 0xe0 || value >= 0xa0)
        && (lead != 0xed || value < 0xa0)
        && (lead != 0xf0 || value >= 0x90)
        && (lead != 0xf4 || value < 0x90);
  }

  static String stamp(Connection connection, String source) throws Exception {
    try (var query = connection.prepareStatement("SELECT stamp FROM gameplay_import_state WHERE source=?")) {
      query.setString(1, source);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  static void mark(Connection connection, String source, String stamp) throws Exception {
    String sql = """
        INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?)
        ON CONFLICT(source) DO UPDATE SET stamp=excluded.stamp
        """;
    try (var insert = connection.prepareStatement(sql)) {
      insert.setString(1, source);
      insert.setString(2, stamp);
      if (insert.executeUpdate() != 1 || !stamp.equals(stamp(connection, source))) {
        throw new java.sql.SQLException("Quest import marker was not saved: " + source);
      }
    }
  }
}
