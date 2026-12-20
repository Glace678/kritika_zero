// 【模块职责】只读查询已审核静态资料中显式关卡领主直接物品来源。
// 【上游入口与下游输出】本机命令接收静态目录和关卡／难度／领主／物品；只输出来源元数据。
// 【线程模型与不变量】离线核验，使用原版静态表与生产难度覆盖规则，不打开存档。
// 【安全修改指南】不合并分类、泛等级或随机池，不据权重估计实际掉率。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.QuestRulesDao.Value;

public final class BossDropSourceInspector {
  private static final String APPROVED = "8190daa3c526925b9b60be9544ca0968419a3b236e8b2c8e43464814108ef56e";

  private BossDropSourceInspector() {}

  public static void main(String[] args) throws Exception {
    boolean reverse = args.length == 4 && "--item".equals(args[2]);
    require(reverse || args.length == 6 || (args.length == 7 && "--json".equals(args[6])),
        "Expected resource root and catalogue, then <stage> <difficulty> <boss> <item> [--json] or --item <item>");
    Path root = Path.of(args[0]).toRealPath();
    Path catalog = Path.of(args[1]).toAbsolutePath().normalize();
    require(catalog.equals(catalog.toRealPath()) && Files.isRegularFile(catalog)
        && Files.size(catalog) == 151207936 && APPROVED.equals(digest(catalog)),
        "expected reviewed empty catalogue");
    for (String key : reverse ? List.of(args[3]) : List.of(args[2], args[3], args[4], args[5])) {
      require(validKey(key), "use exact authored identifiers");
    }
    try (var database = DriverManager.getConnection("jdbc:sqlite:" + catalog.toUri() + "?mode=ro&immutable=1");
        var statement = database.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
      statement.execute("PRAGMA trusted_schema=OFF");
      if (reverse) {
        reverse(database, root, args[3]);
      } else {
        inspect(database, root, args[2], args[3], args[4], args[5], args.length == 7);
      }
    }
  }

  private record Policy(String source, Value value) {}
  private record Hit(String stage, String difficulty, String boss, String file) {
    String json() {
      return """
          {"stageId":"%s","difficulty":"%s","npcId":"%s","dropSource":"%s"}
          """.formatted(stage, difficulty, boss, file).strip();
    }
  }

  private static void reverse(Connection db, Path root, String item) throws Exception {
    String itemPath = source(db, "SELECT src_file FROM ItemInfo WHERE Id=?", item);
    require(validItemPath(itemPath), "unsupported static item source path");
    Value master = read(db, root, "DBList.xml").child("DatabaseList");
    var policies = activePolicies(db, root, master, item);
    var eligible = verifiedBosses(db, root, master, policies);
    var stages = registry(db, root, master, "StageListFilePath", "StageList");
    require(stages.size() <= 1024, "registered stage list exceeds the reverse query bound");
    var hits = new ArrayList<Hit>();
    Set<String> seen = new HashSet<>();
    int skippedFiles = 0;
    for (String path : stages.stream().distinct().sorted().toList()) {
      String file = relative(path);
      if (!availableStage(db, root, file)) {
        skippedFiles++;
        continue;
      }
      for (Value stage : read(db, root, file).child("Stage").children()) {
        String id = stage.value("Id");
        if (validKey(id) && seeStage(db, id, file) && seen.add(id)) {
          collect(stage, id, item, eligible, hits);
        }
      }
    }
    printReverse(item, itemPath, hits, seen.size(), skippedFiles);
  }

  private static boolean availableStage(Connection db, Path root, String file) throws Exception {
    if (!Files.isRegularFile(root.resolve(file))) {
      return false;
    }
    try (var query = db.prepareStatement("SELECT 1 FROM sdb_source_import_state WHERE source_file=?")) {
      query.setString(1, file);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  private static boolean seeStage(Connection db, String id, String file) throws Exception {
    try (var query = db.prepareStatement("SELECT src_file FROM StageInfo WHERE Id=?")) {
      query.setString(1, id);
      try (var row = query.executeQuery()) {
        return row.next() && file.equals(row.getString(1)) && !row.next();
      }
    }
  }

  private static Map<String, Policy> activePolicies(Connection db, Path root, Value master, String item)
      throws Exception {
    Map<String, Policy> result = new HashMap<>();
    Set<String> duplicate = new HashSet<>();
    for (String path : registry(db, root, master, "NpcDropInfoListFilePath", "NpcDropInfoList")) {
      String file = relative(path);
      for (Value row : read(db, root, file).child("NpcDropInfos").children()) {
        String id = row.value("Id");
        if (result.putIfAbsent(id, new Policy(file, row)) != null) {
          duplicate.add(id);
        }
      }
    }
    result.keySet().removeAll(duplicate);
    result.entrySet().removeIf(entry -> !directCandidate(entry.getValue(), item));
    return result;
  }

  private static boolean directCandidate(Policy policy, String item) {
    if (!validItemPath(policy.source()) || !policy.source().endsWith("_CN.xml")) {
      return false;
    }
    return MonsterLootDao.hasDirectNpcItem(policy.value().child("ItemDropInfo"), item)
        || policy.value().child("ItemDropInfoByStageDifficulty").children().stream()
            .anyMatch(value -> MonsterLootDao.hasDirectNpcItem(value, item));
  }

  private static Map<String, Policy> verifiedBosses(Connection db, Path root, Value master,
      Map<String, Policy> policies) throws Exception {
    Map<String, Policy> result = new HashMap<>();
    var roster = Set.copyOf(registry(db, root, master, "NpcListFilePath", "NpcList"));
    Set<String> verified = new HashSet<>();
    try (var query = db.prepareStatement("SELECT src_file, Rank FROM Npc WHERE Id=?")) {
      for (var entry : policies.entrySet()) {
        query.setString(1, entry.getKey());
        try (var row = query.executeQuery()) {
          if (!row.next()) {
            continue;
          }
          String file = row.getString(1);
          if (!"BOSS".equals(row.getString(2)) || row.next() || !roster.contains("/Database/" + file)) {
            continue;
          }
          if (verified.add(file)) {
            read(db, root, file);
          }
          result.put(entry.getKey(), entry.getValue());
        }
      }
    }
    return result;
  }

  private static void collect(Value stage, String id, String item, Map<String, Policy> policies, List<Hit> hits) {
    var difficulty = stage.child("DifficultyInfos").children().stream().map(row -> row.value("key"))
        .filter(BossDropSourceInspector::validKey).distinct().sorted().toList();
    var actors = stage.child("Sectors").children().stream()
        .flatMap(sector -> sector.child("PopInfos").children().stream())
        .map(row -> row.value("NpcId")).filter(BossDropSourceInspector::validKey).distinct().sorted().toList();
    for (String boss : actors) {
      Policy policy = policies.get(boss);
      if (policy != null) {
        appendMatches(id, item, boss, policy, difficulty, hits);
      }
    }
  }

  private static void appendMatches(String id, String item, String boss, Policy policy, List<String> difficulty,
      List<Hit> hits) {
    for (String key : difficulty) {
      if (MonsterLootDao.hasDirectNpcItem(MonsterLootDao.npcItemPolicy(policy.value(), key), item)) {
        hits.add(new Hit(id, key, boss, policy.source()));
      }
    }
  }

  private static void printReverse(String item, String itemPath, List<Hit> hits, int stages, int skipped) {
    var rows = hits.stream().map(Hit::json).collect(java.util.stream.Collectors.joining(","));
    System.out.printf("""
        {"schema":"zenith.boss-drop-search.v2","scope":"static-explicit-NPC-item-list-only",
        "catalogSha256":"%s","itemId":"%s","itemSource":"%s","stagesInspected":%d,"stageFilesUnavailable":%d,
        "coverageComplete":false,"probabilityVerified":false,"pickupVerified":false,"entries":[%s]}%n
        """, APPROVED, item, itemPath, stages, skipped, rows);
  }

  private static boolean validKey(String key) {
    return key.matches("[A-Za-z0-9_]{1,128}") && !List.of("Gold", "DropNothing").contains(key);
  }

  private static boolean validItemPath(String path) {
    return path.matches("Item/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+[.]xml");
  }

  private static void inspect(Connection db, Path root, String stage, String difficulty, String boss, String item,
      boolean json) throws Exception {
    Value master = read(db, root, "DBList.xml").child("DatabaseList");
    String stageFile = source(db, "SELECT src_file FROM StageInfo WHERE Id=?", stage);
    String npcFile = source(db,
        "SELECT CASE WHEN Rank='BOSS' THEN src_file ELSE '' END FROM Npc WHERE Id=?", boss);
    require(!npcFile.isBlank(), "NPC does not have exact BOSS rank");
    read(db, root, npcFile);
    String itemFile = source(db, "SELECT src_file FROM ItemInfo WHERE Id=?", item);
    require(registry(db, root, master, "StageListFilePath", "StageList")
        .contains("/Database/" + stageFile)
        && registry(db, root, master, "NpcListFilePath", "NpcList").contains("/Database/" + npcFile),
        "stage or boss is not enabled in original registries");
    Value authoredStage = exact(read(db, root, stageFile).child("Stage"), stage);
    require(bossPlacement(authoredStage, boss), "boss is not an explicit authored placement in this stage");
    require(authoredStage.child("DifficultyInfos").children().stream()
        .anyMatch(row -> difficulty.equals(row.value("key"))),
        "difficulty is not explicitly authored in this stage");
    String provenance = directFrom(db, root, master, difficulty, boss, item);
    if (json) {
      printJson(stage, difficulty, boss, item, provenance, itemFile);
      return;
    }
    System.out.printf("stage=%s difficulty=%s rank=BOSS boss=%s item=%s directSource=%s itemSource=%s%n",
        stage, difficulty, boss, item, provenance, itemFile);
    System.out.println("scope=static-explicit-NPC-item-list-only"
        + " probabilityUnverified=true pickupUnverified=true");
  }

  private static void printJson(String stage, String difficulty, String boss, String item,
      String rulePath, String itemPath) {
    for (String path : List.of(rulePath, itemPath)) {
      require(path.matches("Item/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+[.]xml"),
          "unsupported relative source filename in JSON report");
    }
    System.out.printf("""
        {"schema":"zenith.boss-drop-source.v1","scope":"static-explicit-NPC-item-list-only",
        "catalogSha256":"%s","stageId":"%s","difficulty":"%s","rank":"BOSS",
        "npcId":"%s","itemId":"%s","dropSource":"%s","itemSource":"%s",
        "probabilityVerified":false,"pickupVerified":false}%n
        """, APPROVED, stage, difficulty, boss, item, rulePath, itemPath);
  }

  private static boolean bossPlacement(Value stage, String boss) {
    return stage.child("Sectors").children().stream()
        .flatMap(sector -> sector.child("PopInfos").children().stream())
        .anyMatch(row -> boss.equals(row.value("NpcId")));
  }

  private static String directFrom(Connection db, Path root, Value master, String difficulty, String boss,
      String item) throws Exception {
    List<String> hits = new ArrayList<>();
    for (String path : registry(db, root, master, "NpcDropInfoListFilePath", "NpcDropInfoList")) {
      String relative = relative(path);
      Value rows = read(db, root, relative).child("NpcDropInfos");
      for (Value entry : rows.children()) {
        if (boss.equals(entry.value("Id"))) {
          require(MonsterLootDao.hasDirectNpcItem(MonsterLootDao.npcItemPolicy(entry, difficulty), item),
              "no verified direct NPC-item-list source for that item and difficulty");
          hits.add(relative);
        }
      }
    }
    require(hits.size() == 1 && hits.getFirst().endsWith("_CN.xml"), "no unique active CN direct NPC source");
    return hits.getFirst();
  }

  private static Value exact(Value container, String id) {
    var rows = container.children().stream().filter(row -> id.equals(row.value("Id"))).toList();
    require(rows.size() == 1, "expected a unique authored stage");
    return rows.getFirst();
  }

  private static List<String> registry(Connection db, Path root, Value master, String key, String list)
      throws Exception {
    Value registry = read(db, root, relative(master.value(key))).child(list);
    require(!registry.empty(), "missing original resource registry");
    return registry.strings();
  }

  private static String relative(String path) {
    require(path.startsWith("/Database/"), "bad resource registry path");
    return path.substring("/Database/".length());
  }

  private static Value read(Connection db, Path root, String relative) throws Exception {
    Path path = root.resolve(relative).normalize();
    require(path.startsWith(root) && path.equals(path.toRealPath()) && Files.isRegularFile(path)
        && Files.size(path) <= 16 * 1024 * 1024, "expected an approved static XML file");
    String expected = source(db, "SELECT sha256 FROM sdb_source_import_state WHERE source_file=?", relative);
    require(expected.equals(digest(path)), "runtime XML differs from reviewed static source");
    return QuestRulesDao.read(QuestRulesDao.document(path).getDocumentElement());
  }

  private static String source(Connection db, String sql, String key) throws Exception {
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, key);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "missing exact static row");
        String result = rows.getString(1);
        require(!rows.next(), "ambiguous static row");
        return result;
      }
    }
  }

  private static String digest(Path path) throws Exception {
    var hash = MessageDigest.getInstance("SHA-256");
    try (var stream = new DigestInputStream(Files.newInputStream(path), hash)) {
      stream.transferTo(java.io.OutputStream.nullOutputStream());
    }
    return HexFormat.of().formatHex(hash.digest());
  }

  private static void require(boolean value, String message) {
    if (!value) {
      throw new IllegalArgumentException(message);
    }
  }
}
