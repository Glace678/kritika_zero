/* 【模块职责】将真正启用的明文任务、AND/OR 前置和道具要求投影成独立离线图。
 * 【上游入口与下游输出】复用 QuestXmlCorpus 和 UniversalQuestUniverse；只创建新的 SQLite。
 * 【线程模型与不变量】一个事务、只有本次新文件，不修改任务规则、角色、历史或奖励。
 * 【安全修改指南】XML 可达不是玩家获准接取；有限 Items 目录里查不到的道具不可自行删除。
 */
package org.jfzr.world.quest;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

final class QuestXmlGraphExport {
  static final int APPLICATION = 0x50313851;
  private QuestXmlGraphExport() {}

  static boolean handle(String[] args) throws Exception {
    if (args.length == 0 || !args[0].equals("export-loose-xml-graph")) {
      return false;
    }
    if (args.length != 4) {
      throw new IllegalArgumentException(
          "export-loose-xml-graph <Database> <trusted XML fingerprint> <new.sqlite>");
    }
    export(Path.of(args[1]), args[2], Path.of(args[3]));
    return true;
  }

  private static void export(Path root, String expected, Path output) throws Exception {
    Path destination = output.toAbsolutePath().normalize();
    if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Use a fresh output; no file is patched in place");
    }
    var source = QuestXmlStockFiles.read(root, expected);
    var corpus = QuestXmlCorpus.read(root);
    var graph = UniversalQuestUniverse.from(corpus);
    QuestXmlStockFiles.read(root, expected);
    Path temp = Files.createTempFile(destination.getParent(), ".p18-quest-", ".sqlite");
    try {
      write(temp, source, corpus, graph);
      Files.move(temp, destination);
    } finally {
      Files.deleteIfExists(temp);
    }
    var reach = graph.analysis();
    System.out.printf("xmlFiles=%d enabled=%d reachable=%d blocked=%d missingParentIds=%d fingerprint=%s%n",
        source.files().size(), graph.nodes().size(), reach.reached().size(), reach.blocked().size(),
        reach.missing().size(), source.fingerprint());
  }

  private static void write(Path target, QuestXmlStockFiles.Inventory source, QuestXmlCorpus.Snapshot corpus,
      UniversalQuestUniverse graph) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + target)) {
      db.setAutoCommit(false);
      schema(db);
      sources(db, source, corpus);
      nodes(db, corpus, graph);
      db.commit();
    }
  }

  private static void schema(Connection db) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("PRAGMA application_id=" + APPLICATION);
      sql.execute("PRAGMA user_version=1");
      sql.execute("CREATE TABLE meta(name TEXT PRIMARY KEY,value TEXT NOT NULL) WITHOUT ROWID");
      sql.execute("CREATE TABLE source_file(name TEXT PRIMARY KEY,bytes INTEGER,sha256 TEXT,listed INTEGER,"
          + "kind TEXT,entries INTEGER) WITHOUT ROWID");
      sql.execute("CREATE TABLE quest(id TEXT PRIMARY KEY,source TEXT,category TEXT,level INTEGER,"
          + "reachable INTEGER NOT NULL) WITHOUT ROWID");
      sql.execute("CREATE TABLE requirement(child TEXT,relation TEXT,parent TEXT,"
          + "PRIMARY KEY(child,relation,parent)) WITHOUT ROWID");
      sql.execute("CREATE TABLE item_need(quest TEXT,item TEXT,qty INTEGER,seen_in_quest_items INTEGER,"
          + "PRIMARY KEY(quest,item)) WITHOUT ROWID");
      sql.execute("CREATE INDEX required_by ON requirement(parent,child)");
    }
  }

  private static void sources(Connection db, QuestXmlStockFiles.Inventory source,
      QuestXmlCorpus.Snapshot corpus) throws Exception {
    var byName = new TreeMap<String, QuestXmlCorpus.Source>();
    for (var entry : corpus.sources()) {
      byName.put(entry.path(), entry);
    }
    try (var meta = db.prepareStatement("INSERT INTO meta VALUES('xml_fingerprint',?)");
        var row = db.prepareStatement("INSERT INTO source_file VALUES(?,?,?,?,?,?)")) {
      meta.setString(1, source.fingerprint());
      meta.executeUpdate();
      for (var entry : new TreeMap<>(source.files()).entrySet()) {
        var data = byName.get(entry.getKey());
        row.setString(1, entry.getKey());
        row.setLong(2, entry.getValue().bytes());
        row.setString(3, entry.getValue().sha256());
        row.setBoolean(4, data == null || data.enabled());
        row.setString(5, data == null ? "QuestList" : data.container());
        row.setObject(6, data == null ? null : data.rows());
        row.addBatch();
      }
      row.executeBatch();
    }
  }

  private static void nodes(Connection db, QuestXmlCorpus.Snapshot corpus, UniversalQuestUniverse graph)
      throws Exception {
    try (var row = db.prepareStatement("INSERT INTO quest VALUES(?,?,?,?,?)");
        var edge = db.prepareStatement("INSERT INTO requirement VALUES(?,?,?)");
        var item = db.prepareStatement("INSERT INTO item_need VALUES(?,?,?,?)")) {
      for (String id : new TreeSet<>(graph.nodes().keySet())) {
        var node = graph.nodes().get(id);
        row.setString(1, id);
        row.setString(2, corpus.enabled().get(id).source());
        row.setString(3, node.rule().category());
        row.setInt(4, node.rule().level());
        row.setBoolean(5, graph.analysis().reached().contains(id));
        row.addBatch();
        edges(edge, id, "AND", node.prerequisites().all());
        edges(edge, id, "OR", node.prerequisites().any());
        items(item, id, node.items(), corpus.itemIds());
      }
      row.executeBatch();
      edge.executeBatch();
      item.executeBatch();
    }
  }

  private static void edges(PreparedStatement row, String id, String relation, Set<String> parents)
      throws Exception {
    for (String parent : new TreeSet<>(parents)) {
      row.setString(1, id);
      row.setString(2, relation);
      row.setString(3, parent);
      row.addBatch();
    }
  }

  private static void items(PreparedStatement row, String id, Map<String, Long> needs, Set<String> known)
      throws Exception {
    for (var entry : new TreeMap<>(needs).entrySet()) {
      row.setString(1, id);
      row.setString(2, entry.getKey());
      row.setLong(3, entry.getValue());
      row.setBoolean(4, known.contains(entry.getKey()));
      row.addBatch();
    }
  }
}
