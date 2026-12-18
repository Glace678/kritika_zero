/*
 * 【模块职责】用真实原件逐行复核已关闭的独立任务拓扑库。
 * 【上游入口与下游输出】QuestCatalogInspector 跨 JVM 导出后运行本入口；仅输出计数和源哈希校验结论。
 * 【线程模型与不变量】经 SQLite 只读复开，不创建或写入玩家数据，不把结构拓扑解释为可接取。
 * 【安全修改指南】改索引格式后逐行保留 XML 和二进制两条对账，不能只断言总数。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

public final class QuestTopologyStoreRegression {
  private QuestTopologyStoreRegression() {}

  public static void main(String[] args) throws Exception {
    var root = Path.of(args[0]).resolve("Common/Database");
    var sources = Path.of(args[1]);
    var trust = new QuestReferenceIndex.Trust(args[2], args[3], args[4]);
    var corpus = QuestXmlCorpus.read(root);
    var graph = UniversalQuestUniverse.from(corpus);
    var gameKeys = graph.nodes();
    var nativeRows = QuestSdbRules.read(sources);
    var authority = QuestSourceSnapshot.capture(root, sources, trust);
    var wanted = new TreeSet<>(gameKeys.keySet());
    wanted.addAll(nativeRows.keySet());
    String url = "jdbc:sqlite:" + Path.of(args[5]).toUri().toASCIIString() + "?mode=ro";
    try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
      try (var rows = sql.executeQuery("SELECT name,sha256 FROM source_file")) {
        verifySources(rows, authority);
      }
      try (var rows = sql.executeQuery("SELECT * FROM quest ORDER BY id");
          var edges = db.prepareStatement("""
              SELECT target_id FROM requirement WHERE quest_id=? AND source=? AND kind=?
              ORDER BY ordinal
              """)) {
        for (var id : wanted) {
          require(rows.next() && id.equals(rows.getString(1)), "quest union");
          var xml = gameKeys.get(id);
          var binary = nativeRows.get(id);
          require(rows.getBoolean(2) == (xml != null), "XML source membership");
          require(rows.getBoolean(3) == (binary != null), "SDB source membership");
          require(rows.getBoolean(4) == graph.analysis().reached().contains(id), "XML reachability");
          var xmlAnd = xml == null ? List.<String>of() : xml.prerequisites().all().stream().sorted().toList();
          var xmlOr = xml == null ? List.<String>of() : xml.prerequisites().any().stream().sorted().toList();
          var binaryAnd = binary == null ? List.<String>of() : binary.acceptance().preceding();
          var binaryOr = binary == null ? List.<String>of() : binary.acceptance().alternatives();
          require(tags(edges, id, "xml", "AND").equals(xmlAnd), "XML AND");
          require(tags(edges, id, "xml", "OR").equals(xmlOr), "XML OR");
          require(tags(edges, id, "binary", "AND").equals(binaryAnd), "SDB AND");
          require(tags(edges, id, "binary", "OR").equals(binaryOr), "SDB OR");
          boolean equal = sameSet(xmlAnd, binaryAnd) && sameSet(xmlOr, binaryOr);
          require(rows.getBoolean(5) == (equal && xml != null && binary != null), "untrusted equality");
          require(rows.wasNull() == (xml == null || binary == null), "incomparable sources");
          require(rows.getInt(6) == (binary == null ? 0 : binary.header().level()), "SDB level");
          require(rows.wasNull() == (binary == null), "unknown SDB level");
        }
        require(!rows.next(), "unexpected extra task");
      }
      try (var rows = sql.executeQuery("PRAGMA foreign_key_check")) {
        require(!rows.next(), "foreign key integrity");
      }
    }
    System.out.printf("verifiedReadOnly=true xml=%d binary=%d union=%d provenance=%d%n",
        gameKeys.size(), nativeRows.size(), wanted.size(), authority.files().size());
  }

  private static void verifySources(ResultSet rows, QuestSourceSnapshot.Key key) throws Exception {
    var expected = new TreeSet<>(key.files().keySet());
    while (rows.next()) {
      String name = rows.getString(1);
      require(expected.remove(name), "unexpected source record");
      require(rows.getString(2).equals(key.files().get(name).digest()), "wrong provenance hash");
    }
    require(expected.isEmpty(), "missing provenance record");
  }

  private static boolean sameSet(List<String> left, List<String> right) {
    return new TreeSet<>(left).equals(new TreeSet<>(right));
  }

  private static List<String> tags(java.sql.PreparedStatement query, String id, String source, String kind)
      throws Exception {
    query.setString(1, id);
    query.setString(2, source);
    query.setString(3, kind);
    var result = new ArrayList<String>();
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        result.add(rows.getString(1));
      }
    }
    return result;
  }

  private static void require(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError(label);
    }
  }
}
