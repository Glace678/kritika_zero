/*
 * 【模块职责】在新建静态种子副本里验证十二个起始职业的两条可见任务注册路径、幂等与关闭后持久化。
 * 【上游入口与下游输出】QuestDao 取原始 ID，QuestRuntimeDao 走索引和逐项注册；只允许产生 AVAILABLE。
 * 【线程模型与不变量】独立 JVM 串行；等级使用初始默认值，禁止提交、发奖、补许可、编造已完成记录或读玩家库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用 zenith_quest_registration.py 复验，逐职业与独立 XML 预期核对。
 */
package org.jfzr.world.quest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.data.QuestRulesMigration;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;

public final class QuestInitialRegistrationRegression {
  private static final List<String> UNTOUCHED = List.of("character_inventory", "character_quest_history",
      "character_quest_reward_event", "character_exp_event", "character_stage_license", "character_quest_counter",
      "character_quest_objective", "character_quest_title", "character_quest_permanent_stat",
      "character_quest_equip_unlock");

  private record Snapshot(long row, String id, String timestamp) {}

  private record Services(QuestRuntimeDao index, QuestRuntimeDao fallback, List<String> candidates) {}

  private QuestInitialRegistrationRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 3) {
      throw new IllegalArgumentException("Expected Resource, static-only.db and an isolated work directory");
    }
    Path root = Path.of(args[0]).toRealPath();
    Path seed = Path.of(args[1]).toRealPath();
    Path work = Path.of(args[2]).toRealPath();
    check(seed.getFileName().toString().equals("static-only.db"), "Expected known static seed");
    check(!work.startsWith(root), "Do not write into Resource");
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = DriverManager.getConnection(url)) {
      empty(reference);
    }
    Path directory = Files.createTempDirectory(work, "initial-private-");
    Path file = directory.resolve("registration.db");
    try {
      try (var input = Files.newInputStream(seed)) {
        Files.copy(input, file);
      }
      experiment(file, root);
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(directory.resolve("registration.db" + suffix));
      }
      Files.deleteIfExists(directory);
    }
  }

  private static void empty(Connection db) throws Exception {
    for (String table : List.of("account", "game_character", "character_quest")) {
      check(number(db, "SELECT COUNT(*) FROM " + table) == 0, "Nonempty synthetic seed");
    }
    checkUntouched(db);
  }

  private static void checkUntouched(Connection db) throws Exception {
    for (String table : UNTOUCHED) {
      check(number(db, "SELECT COUNT(*) FROM " + table) == 0, "Unexpected change: " + table);
    }
    String changed = "SELECT COUNT(*) FROM game_character WHERE level<>1 OR exp<>0 OR gold<>0 OR dia<>0";
    check(number(db, changed) == 0, "Unexpected wallet or level");
    check(number(db, "SELECT COUNT(*) FROM character_quest WHERE state<>'AVAILABLE'") == 0, "Unexpected state");
  }

  private static long number(Connection db, String sql) throws Exception {
    try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
      check(rows.next(), "Missing aggregate");
      return rows.getLong(1);
    }
  }

  private static void experiment(Path file, Path root) throws Exception {
    var beforeClose = new TreeMap<Integer, Set<Snapshot>>();
    Map<Integer, String> templates;
    try (var db = new Database(file.toString()); var connection = db.open()) {
      empty(connection);
      QuestRulesMigration.apply(db, root.toString());
      templates = templates(connection);
      seedRoles(connection, templates);
      var services = services(db);
      rejects(connection, services, root);
      for (var entry : templates.entrySet()) {
        register(connection, services, entry.getKey(), entry.getValue(), beforeClose);
      }
      checkUntouched(connection);
    }
    reopen(file, templates, beforeClose);
  }

  private static Map<Integer, String> templates(Connection connection) throws Exception {
    var result = new TreeMap<Integer, String>();
    String query = """
        SELECT t.class_type,t.class_code FROM class_template t JOIN ClassInfo ci
        ON t.class_code=ci.Id AND t.class_type=CAST(ci.ClassType AS INTEGER)
        WHERE lower(ci.IsCreateableClass)='true'
        """;
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
      while (rows.next()) {
        check(result.put(rows.getInt(1), rows.getString(2)) == null, "Duplicate template");
      }
    }
    check(result.size() == 12 && new HashSet<>(result.values()).size() == 12, "Template set");
    return result;
  }

  private static void seedRoles(Connection db, Map<Integer, String> templates) throws Exception {
    String role = "INSERT INTO game_character(id,account_id,slot_index,name,class_id) VALUES(?,?,0,?,?)";
    try (var account = db.prepareStatement("INSERT INTO account(id,login) VALUES(?,?)");
        var character = db.prepareStatement(role)) {
      for (int type : templates.keySet()) {
        int first = owner(type);
        for (int id : List.of(first, first + 1)) {
          account.setInt(1, id);
          account.setString(2, "qa_account_" + id);
          check(account.executeUpdate() == 1, "Synthetic account");
          character.setInt(1, id);
          character.setInt(2, id);
          character.setString(3, "qa_role_" + id);
          character.setInt(4, type);
          check(character.executeUpdate() == 1, "Synthetic starting character");
        }
      }
    }
    check(number(db, "SELECT COUNT(*) FROM game_character") == 24, "Distinct paired roles");
    checkUntouched(db);
  }

  private static int owner(int type) {
    return 1000 + 2 * type;
  }

  private static Services services(Database db) {
    var index = new QuestRuntimeDao(db, true);
    var fallback = new QuestRuntimeDao(db, false);
    check(index.hasStageIndex() && !fallback.hasStageIndex(), "Missing service branch");
    return new Services(index, fallback, new QuestDao(db).allQuestIds());
  }

  private static void rejects(Connection db, Services services, Path root) throws Exception {
    var source = QuestXmlCorpus.read(root.resolve("Common/Database"));
    var omitted = new TreeSet<>(services.candidates());
    check(omitted.equals(source.rawIds()) && omitted.size() == 2107, "Raw identity set");
    omitted.removeAll(source.enabled().keySet());
    check(omitted.size() == 40, "Unexpected non-rule IDs");
    long items = omitted.stream().filter(source.itemIds()::contains).count();
    check(items == 37, "Misclassified item IDs");
    long version = number(db, "PRAGMA data_version");
    for (String key : omitted) {
      check(QuestRulesDao.find(db, key) == null, "Unexpected enabled rule");
      check(services.index().registerStageAvailable(owner(1), List.of(key), false) == 0, "Indexed inert ID");
      check(services.fallback().registerAvailable(owner(1) + 1, List.of(key)) == 0, "Fallback inert ID");
    }
    check(number(db, "SELECT COUNT(*) FROM character_quest") == 0, "Inert ID inserted");
    check(version == number(db, "PRAGMA data_version"), "Unexpected inert mutation");
    System.out.printf("registrationRejected=%d items=%d disabled=%d calls=%d writes=0%n",
        omitted.size(), items, omitted.size() - items, 2 * omitted.size());
  }

  private static void register(Connection db, Services services, int type, String code,
      Map<Integer, Set<Snapshot>> beforeClose) throws Exception {
    int indexed = owner(type);
    int plain = indexed + 1;
    int first = services.index().registerStageAvailable(indexed, List.of(), true);
    int second = services.fallback().registerAvailable(plain, services.candidates());
    var indexedRows = rows(db, indexed);
    var fallbackRows = rows(db, plain);
    check(first > 0 && first == indexedRows.size() && second == fallbackRows.size(), "Registration count");
    var ids = identities(indexedRows);
    check(ids.equals(identities(fallbackRows)), "Different initial candidate sets for " + code);
    check(services.index().registerStageAvailable(indexed, List.of(), true) == 0, "Indexed repeat");
    check(services.fallback().registerAvailable(plain, services.candidates()) == 0, "Fallback repeat");
    check(indexedRows.equals(rows(db, indexed)) && fallbackRows.equals(rows(db, plain)), "Repeat mutation");
    beforeClose.put(indexed, indexedRows);
    beforeClose.put(plain, fallbackRows);
    byte[] bytes = String.join("\n", ids).getBytes(StandardCharsets.UTF_8);
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    System.out.printf("initialTemplate=%d code=%s indexed=%d fallback=%d repeat=0 sha256=%s%n",
        type, code, first, second, hash);
  }

  private static Set<Snapshot> rows(Connection db, int owner) throws Exception {
    var result = new HashSet<Snapshot>();
    String query = """
        SELECT q.rowid,q.quest_id,q.updated_at,q.state,q.on_notice,q.source,q.accepted_at,q.completed_at,
               q.quest_type IS c.zh, q.progress
        FROM character_quest q JOIN quest_rule_definition d ON d.quest_id=q.quest_id
        LEFT JOIN quest_category_zh c ON c.category=d.category WHERE q.character_id=?
        """;
    try (var statement = db.prepareStatement(query)) {
      statement.setInt(1, owner);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          check(rows.getString(4).equals("AVAILABLE") && rows.getInt(5) == 0, "Not merely available");
          check(rows.getString(6).equals("quest-runtime"), "Unexpected registration source");
          check(rows.getString(7) == null && rows.getString(8) == null, "Unexpected acceptance");
          check(rows.getInt(9) == 1 && rows.getString(10).isEmpty(), "Unexpected category or progress");
          check(result.add(new Snapshot(rows.getLong(1), rows.getString(2), rows.getString(3))), "Duplicate");
        }
      }
    }
    return Set.copyOf(result);
  }

  private static Set<String> identities(Set<Snapshot> rows) {
    var ids = new TreeSet<String>();
    for (var row : rows) {
      check(ids.add(row.id()), "Duplicate ID");
    }
    return ids;
  }

  private static void reopen(Path file, Map<Integer, String> templates, Map<Integer, Set<Snapshot>> prior)
      throws Exception {
    int total = 0;
    try (var db = new Database(file.toString()); var connection = db.open()) {
      check(templates.equals(templates(connection)), "Changed templates");
      var services = services(db);
      for (int type : templates.keySet()) {
        int first = owner(type);
        check(services.fallback().registerAvailable(first, services.candidates()) == 0, "Fallback crossover");
        check(services.index().registerStageAvailable(first + 1, List.of(), true) == 0, "Index crossover");
        for (int id : List.of(first, first + 1)) {
          check(prior.get(id).equals(rows(connection, id)), "Persistence or path crossover mismatch");
          total += prior.get(id).size();
        }
      }
      check(number(connection, "SELECT COUNT(*) FROM character_quest") == total, "Unexpected rows");
      check(number(connection, "SELECT COUNT(*) FROM game_character") == prior.size(), "Role changes");
      checkUntouched(connection);
      try (var statement = connection.createStatement();
          var integrity = statement.executeQuery("PRAGMA foreign_key_check(character_quest)")) {
        check(!integrity.next(), "Orphan registration");
      }
    }
    System.out.printf("registrationRows=%d owners=%d crossovers=%d level=1 completed=0 awards=0 licenses=0%n",
        total, prior.size(), prior.size());
  }

  private static void check(boolean success, String message) {
    if (!success) {
      throw new AssertionError(message);
    }
  }
}
