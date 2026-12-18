/*
 * 【模块职责】在独立数据库保存启用 XML 与 QuestList 的任务前置拓扑及来源。
 * 【上游入口与下游输出】QuestCatalogInspector 显式导出至新文件，再只读按任务查询。
 * 【线程模型与不变量】离线单写，整体事务；从不读取角色数据或修改任务运行规则。
 * 【安全修改指南】增列须迁移本工具的格式版本；旧快照可重建，不能作任务资格依据。
 */
package org.jfzr.world.quest;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

final class QuestTopologyStore {
  private static final int APPLICATION = 0x4a465a51;
  private static final int VERSION = 1;
  private static final String SCHEMA = """
      CREATE TABLE source_file(name TEXT PRIMARY KEY, sha256 TEXT NOT NULL);
      CREATE TABLE quest(id TEXT PRIMARY KEY, xml INTEGER NOT NULL, binary INTEGER NOT NULL,
          topology_reached INTEGER NOT NULL, prerequisite_set_equal INTEGER, binary_level INTEGER);
      CREATE TABLE requirement(quest_id TEXT NOT NULL REFERENCES quest(id),
          source TEXT NOT NULL, kind TEXT NOT NULL, ordinal INTEGER NOT NULL, target_id TEXT NOT NULL,
          PRIMARY KEY(quest_id, source, kind, ordinal));
      """;

  private QuestTopologyStore() {}

  static void export(Path resource, Path directory, QuestReferenceIndex.Trust trust, Path output)
      throws Exception {
    Path resourceRoot = resource.toRealPath();
    Path binaryRoot = directory.toRealPath();
    Path file = output.toAbsolutePath().normalize();
    Path parent = file.getParent().toRealPath();
    if (!parent.equals(file.getParent()) || parent.startsWith(resourceRoot)
        || parent.startsWith(binaryRoot) || !file.getFileName().toString().endsWith(".sqlite")) {
      throw new IllegalArgumentException("Choose a new .sqlite beside neither static source");
    }
    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Topology destination already exists");
    }
    var topology = QuestReferenceIndex.topology(resourceRoot.resolve("Common/Database"), binaryRoot, trust);
    Files.createFile(file);
    try {
      write(file, topology);
    } catch (Exception failure) {
      Files.deleteIfExists(file);
      throw failure;
    }
    System.out.printf("xml=%d binary=%d sourceFiles=%d diagnosticOnly=true%n",
        topology.xmlPrerequisites().size(), topology.reference().binaryQuests().size(),
        topology.sources().size());
  }

  private static void write(Path file, QuestReferenceIndex.Topology topology) throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file)) {
      try (var sql = connection.createStatement()) {
        sql.execute("PRAGMA foreign_keys = ON");
      }
      connection.setAutoCommit(false);
      try (var sql = connection.createStatement()) {
        sql.execute("PRAGMA application_id = " + APPLICATION);
        sql.execute("PRAGMA user_version = " + VERSION);
        for (String statement : SCHEMA.strip().split(";")) {
          sql.execute(statement);
        }
      }
      try (var sources = connection.prepareStatement("INSERT INTO source_file VALUES(?,?)")) {
        for (var row : new TreeMap<>(topology.sources()).entrySet()) {
          sources.setString(1, row.getKey());
          sources.setString(2, row.getValue());
          sources.executeUpdate();
        }
      }
      writeQuests(connection, topology);
      connection.commit();
    }
  }

  private static void writeQuests(Connection connection, QuestReferenceIndex.Topology data)
      throws Exception {
    var xml = data.xmlPrerequisites();
    var binary = data.reference().binaryQuests();
    var ids = new TreeSet<>(xml.keySet());
    ids.addAll(binary.keySet());
    try (var row = connection.prepareStatement("INSERT INTO quest VALUES(?,?,?,?,?,?)");
        var edge = connection.prepareStatement("INSERT INTO requirement VALUES(?,?,?,?,?)")) {
      for (String id : ids) {
        var x = xml.get(id);
        var b = binary.get(id);
        row.setString(1, id);
        row.setBoolean(2, x != null);
        row.setBoolean(3, b != null);
        row.setBoolean(4, data.reference().reachability().reached().contains(id));
        row.setObject(5, matched(x, b));
        row.setObject(6, b == null ? null : b.header().level());
        row.executeUpdate();
        addEdges(edge, id, x, b);
      }
    }
  }

  private static Boolean matched(UniversalQuestUniverse.Prerequisites xml, QuestSdbRules.Entry binary) {
    if (xml == null || binary == null) {
      return null;
    }
    var actual = binary.acceptance();
    return xml.all().equals(new TreeSet<>(actual.preceding()))
        && xml.any().equals(new TreeSet<>(actual.alternatives()));
  }

  private static void addEdges(PreparedStatement edge, String id,
      UniversalQuestUniverse.Prerequisites xml, QuestSdbRules.Entry binary) throws Exception {
    if (xml != null) {
      add(edge, id, "xml", "AND", xml.all().stream().sorted().toList());
      add(edge, id, "xml", "OR", xml.any().stream().sorted().toList());
    }
    if (binary != null) {
      add(edge, id, "binary", "AND", binary.acceptance().preceding());
      add(edge, id, "binary", "OR", binary.acceptance().alternatives());
    }
  }

  private static void add(PreparedStatement edge, String id, String source, String kind, List<String> values)
      throws Exception {
    for (int i = 0; i < values.size(); i++) {
      edge.setString(1, id);
      edge.setString(2, source);
      edge.setString(3, kind);
      edge.setInt(4, i);
      edge.setString(5, values.get(i));
      edge.executeUpdate();
    }
  }

  static void query(Path file, String id) throws Exception {
    Path resolved = file.toAbsolutePath().normalize();
    if (!Files.isRegularFile(resolved) || !resolved.toRealPath().equals(resolved)) {
      throw new IllegalArgumentException("Expected a direct topology database file");
    }
    String url = "jdbc:sqlite:" + resolved.toUri().toASCIIString() + "?mode=ro";
    try (var connection = DriverManager.getConnection(url)) {
      requireFormat(connection);
      printQuest(connection, id);
      printEdges(connection, id);
    }
  }

  private static void requireFormat(Connection connection) throws Exception {
    if (pragma(connection, "application_id") != APPLICATION || pragma(connection, "user_version") != VERSION) {
      throw new IllegalArgumentException("Not a Quest topology snapshot");
    }
  }

  private static int pragma(Connection connection, String name) throws Exception {
    try (var sql = connection.createStatement(); var value = sql.executeQuery("PRAGMA " + name)) {
      return value.getInt(1);
    }
  }

  private static void printQuest(Connection connection, String id) throws Exception {
    try (var query = connection.prepareStatement(
        "SELECT xml,binary,topology_reached,prerequisite_set_equal,binary_level FROM quest WHERE id=?")) {
      query.setString(1, id);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Quest not in the static topology snapshot");
        }
        System.out.printf("xml=%b binary=%b xmlTopologyReached=%b prerequisiteSetEqual=%s binaryLevel=%s%n",
            row.getBoolean(1), row.getBoolean(2), row.getBoolean(3),
            Objects.toString(row.getObject(4), "not-comparable"), Objects.toString(row.getObject(5), "absent"));
      }
    }
  }

  private static void printEdges(Connection connection, String id) throws Exception {
    try (var query = connection.prepareStatement("""
        SELECT source,kind,ordinal,target_id FROM requirement WHERE quest_id=?
        ORDER BY source,kind,ordinal
        """)) {
      query.setString(1, id);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          System.out.printf("%s %s %d %s%n",
              rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4));
        }
      }
    }
  }
}
