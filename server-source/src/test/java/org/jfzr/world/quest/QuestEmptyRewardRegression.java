/* 【模块职责】复现空接取奖励的三类原生任务条件停在 ACCEPTED，并用同一通路的可交任务作对照。
 * 【上游入口与下游输出】QuestXmlCorpus 对账 QuestRulesDao，再由 QuestRuntimeDao 注册、接取、刷新并重开核验。
 * 【线程模型与不变量】单线程，每条规则一个新角色；仅允许 ACCEPT 去重记录，禁止提交、发奖、改等级及许可证。
 * 【安全修改指南（供人类与轻量 AI 阅读）】执行 zenith_quest_acceptance.py；变更判定时同步重核独立 XML 分组选样。
 */

package org.jfzr.world.quest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.data.QuestRulesMigration;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;

public final class QuestEmptyRewardRegression {
  private static final String CONTROL = "Information_Mentor_001";
  private static final List<String> GROUPS = List.of("AutoBattleConditions", "RaidConditions", "SlotOpening");
  private static final List<String> UNTOUCHED = List.of("character_inventory", "character_quest_history",
      "character_exp_event", "character_stage_license", "character_quest_counter", "character_quest_objective",
      "character_quest_title", "character_quest_permanent_stat", "character_quest_equip_unlock");

  private record Entry(int owner, String id, String group) {}
  private record State(long questRow, String state, String acceptedAt, String updatedAt,
      long eventRow, String cycle, String createdAt) {}

  private QuestEmptyRewardRegression() {}

  public static void main(String[] args) throws Exception {
    check(args.length == 3 || args.length == 4,
        "Expected Resource, static-only.db, work and optional failure case");
    Path root = Path.of(args[0]).toRealPath();
    Path seed = Path.of(args[1]).toRealPath();
    Path work = Path.of(args[2]).toRealPath();
    check(seed.getFileName().toString().equals("static-only.db"), "Wrong seed");
    check(!work.startsWith(root), "Do not write inside Resource");
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = DriverManager.getConnection(url)) {
      clean(reference, 0);
    }
    Path directory = Files.createTempDirectory(work, "accept-private-");
    Path file = directory.resolve("empty-reward.db");
    try {
      try (var input = Files.newInputStream(seed)) {
        Files.copy(input, file);
      }
      if (args.length == 3) {
        experiment(file, root);
      } else {
        refusedThenRetried(file, args[3]);
      }
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(directory.resolve("empty-reward.db" + suffix));
      }
      Files.deleteIfExists(directory);
    }
  }

  private static void experiment(Path file, Path root) throws Exception {
    Map<String, Entry> entries;
    Map<String, State> first;
    try (var db = new Database(file.toString()); var connection = db.open()) {
      clean(connection, 0);
      QuestRulesMigration.apply(db, root.toString());
      entries = select(connection, root);
      var service = new QuestRuntimeDao(db, true);
      check(service.hasStageIndex(), "Missing stage registration index");
      for (var entry : entries.values()) {
        prepare(connection, service, entry);
      }
      first = snapshot(connection, entries);
      repeat(connection, service, entries, first);
    }
    try (var db = new Database(file.toString()); var connection = db.open()) {
      check(first.equals(snapshot(connection, entries)), "Reopen changed state");
      repeat(connection, new QuestRuntimeDao(db, false), entries, first);
    }
    receipt(entries, first);
  }

  private static Map<String, Entry> select(Connection db, Path root) throws Exception {
    var source = QuestXmlCorpus.read(root.resolve("Common/Database"));
    var entries = new TreeMap<String, Entry>();
    for (var definition : source.enabled().values()) {
      var rule = definition.rule();
      String group = group(rule);
      if (group == null) {
        continue;
      }
      check(rule.equals(QuestRulesDao.find(db, rule.id())), "XML and DAO rule disagree");
      check(rule.reward("ACCEPT").name().equals("AcceptReward"), "Missing accept reward structure");
      check(rule.reward("ACCEPT").children().stream().allMatch(QuestRulesDao.Value::empty),
          "Nonempty reward in test group");
      entries.put(rule.id(), new Entry(4000 + entries.size(), rule.id(), group));
    }
    check(entries.size() == 42 && entries.containsKey(CONTROL), "Review XML selection");
    return entries;
  }

  private static String group(QuestRulesDao.Rule rule) {
    if (!rule.accept().value("Level").equals("(1 , 150)")) {
      return null;
    }
    if (rule.id().equals(CONTROL)) {
      return "control";
    }
    var names = new TreeSet<String>();
    for (var part : rule.complete().children()) {
      if (GROUPS.contains(part.name()) && otherCondition(part)) {
        names.add(part.name());
      }
    }
    if (names.isEmpty() || !Set.of("EVENT", "GUIDE").contains(rule.category())) {
      return null;
    }
    if (rule.accept().children().stream().anyMatch(QuestEmptyRewardRegression::otherCondition)) {
      return null;
    }
    check(names.size() == 1, "Expected exactly one unsupported field");
    return names.first();
  }

  private static boolean otherCondition(QuestRulesDao.Value value) {
    return !value.name().equals("Level") && (!value.children().isEmpty()
        || !Set.of("", "0", "false", "NONE", "(0, 0)", "(0,0)").contains(value.text()));
  }

  private static void prepare(Connection db, QuestRuntimeDao service, Entry entry) throws Exception {
    makeAvailable(db, service, entry);
    accept(service, entry, true);
  }

  private static void makeAvailable(Connection db, QuestRuntimeDao service, Entry entry) throws Exception {
    String role = "INSERT INTO game_character(id,account_id,slot_index,name,class_id) VALUES(?,?,0,?,27)";
    try (var account = db.prepareStatement("INSERT INTO account(id,login) VALUES(?,?)");
        var character = db.prepareStatement(role)) {
      account.setInt(1, entry.owner());
      account.setString(2, "qa_accept_account_" + entry.owner());
      check(account.executeUpdate() == 1, "Missing account");
      character.setInt(1, entry.owner());
      character.setInt(2, entry.owner());
      character.setString(3, "qa_accept_role_" + entry.owner());
      check(character.executeUpdate() == 1, "Missing role");
    }
    check(service.registerStageAvailable(entry.owner(), List.of(entry.id()), false) == 1, "Not registered");
    String sql = "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=? AND state='AVAILABLE'";
    try (var available = db.prepareStatement(sql)) {
      available.setInt(1, entry.owner());
      available.setString(2, entry.id());
      try (var row = available.executeQuery()) {
        check(row.next() && row.getInt(1) == 1, "Wrong available record");
      }
    }
  }

  private static void refusedThenRetried(Path file, String mode) throws Exception {
    var entry = new Entry(6001, CONTROL, "controlled");
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      var service = new QuestRuntimeDao(db, true);
      makeAvailable(connection, service, entry);
      boolean ignored = mode.equals("refuse-accept");
      check(ignored || mode.equals("rollback-notice"), "Unknown failure fixture");
      String target = ignored ? "state" : "on_notice";
      String expression = ignored ? "NEW.state='ACCEPTED'" : "NEW.on_notice=1";
      String refusal = ignored ? "IGNORE" : "ROLLBACK,'authored notice not saved'";
      String trigger = "CREATE TRIGGER fixture BEFORE UPDATE OF " + target + " ON character_quest "
          + "WHEN NEW.character_id=6001 AND " + expression + " BEGIN SELECT RAISE(" + refusal + "); END";
      sql.execute(trigger);
      IllegalStateException failure = null;
      try {
        service.accept(entry.owner(), entry.id());
      } catch (IllegalStateException problem) {
        failure = problem;
      }
      String cause = failure == null ? "" : failure.getCause().toString();
      String expected = ignored ? "Quest acceptance did not persist" : "authored notice not saved";
      check(cause.contains(expected), "original acceptance error missing: " + cause);
      if (!ignored) {
        check(failure.getCause().getSuppressed().length == 1, "Secondary rollback failure was not retained");
      }
      check(number(connection, "SELECT count(*) FROM character_quest WHERE state='AVAILABLE'") == 1,
          "Failed request changed quest state");
      check(number(connection, "SELECT count(*) FROM character_quest_reward_event") == 0,
          "A failed acceptance produced a receipt");
      sql.execute("DROP TRIGGER fixture");
      accept(service, entry, true);
      accept(service, entry, false);
      check(number(connection, "SELECT count(*) FROM character_quest_reward_event WHERE event='ACCEPT'") == 1,
          "Retry or replay duplicated a receipt");
      System.out.println("Active DAO preserved original error and rollback; "
          + "retry and replay recorded once: " + mode);
    }
  }

  private static void accept(QuestRuntimeDao service, Entry entry, boolean first) {
    var result = service.accept(entry.owner(), entry.id());
    check(result.ok() && result.changed() == first, "Unexpected accept transition");
    check(result.items().isEmpty() && result.removed().isEmpty(), "Inventory changed");
    check(result.gold() == 0 && result.oldGold() == 0, "Wallet changed");
    check(result.promotion() == null && result.progression() == null, "Unexpected progression");
  }

  private static void repeat(Connection db, QuestRuntimeDao service, Map<String, Entry> entries,
      Map<String, State> first) throws Exception {
    long version = number(db, "PRAGMA data_version");
    for (var entry : entries.values()) {
      accept(service, entry, false);
      check(service.refresh(entry.owner()).isEmpty(), "Refresh changed state");
    }
    check(number(db, "PRAGMA data_version") == version, "Unexpected repeat write");
    check(first.equals(snapshot(db, entries)), "Repeated accept or refresh changed persistence");
  }

  private static Map<String, State> snapshot(Connection db, Map<String, Entry> entries) throws Exception {
    clean(db, entries.size());
    var rows = new TreeMap<String, State>();
    String sql = """
        SELECT q.character_id,q.quest_id,q.rowid,q.state,q.state_num,q.accepted_at,q.updated_at,
               e.rowid,e.cycle,e.created_at
        FROM character_quest q JOIN character_quest_reward_event e
        ON e.character_id=q.character_id AND e.quest_id=q.quest_id
        WHERE q.completed_at IS NULL AND q.accepted_at IS NOT NULL AND q.source='quest-runtime'
          AND e.event='ACCEPT' AND e.selected_item='' AND e.created_at IS NOT NULL
        """;
    try (var statement = db.createStatement(); var row = statement.executeQuery(sql)) {
      while (row.next()) {
        String id = row.getString(2);
        check(row.getInt(1) == entries.get(id).owner(), "Owner mismatch");
        boolean control = id.equals(CONTROL);
        check(row.getString(4).equals(control ? "COMPLETABLE" : "ACCEPTED"), "Unexpected state");
        check(row.getInt(5) == (control ? 1 : 3), "Unexpected state code");
        var state = new State(row.getLong(3), row.getString(4), row.getString(6), row.getString(7),
            row.getLong(8), row.getString(9), row.getString(10));
        check(rows.put(id, state) == null, "Duplicate quest or event");
      }
    }
    check(rows.keySet().equals(entries.keySet()), "Missing persisted records");
    return rows;
  }

  private static void clean(Connection db, int size) throws Exception {
    for (String table : List.of("account", "game_character", "character_quest", "character_quest_reward_event")) {
      check(number(db, "SELECT COUNT(*) FROM " + table) == size, "Unexpected state count: " + table);
    }
    for (String table : UNTOUCHED) {
      check(number(db, "SELECT COUNT(*) FROM " + table) == 0, "Unexpected change: " + table);
    }
    String initial = "SELECT COUNT(*) FROM class_template WHERE class_type=27";
    check(number(db, initial) == 1, "Missing starting class");
    String changed = """
        SELECT COUNT(*) FROM game_character
        WHERE level<>1 OR exp<>0 OR gold<>0 OR dia<>0 OR class_id<>27 OR account_id<>id
        """;
    check(number(db, changed) == 0, "Unexpected level, class, owner or wallet");
  }

  private static long number(Connection db, String sql) throws Exception {
    try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
      check(rows.next(), "Missing aggregate");
      return rows.getLong(1);
    }
  }

  private static void receipt(Map<String, Entry> entries, Map<String, State> first) throws Exception {
    var groups = new TreeMap<String, TreeSet<String>>();
    for (var entry : entries.values()) {
      groups.computeIfAbsent(entry.group(), key -> new TreeSet<>()).add(entry.id());
    }
    for (var group : groups.entrySet()) {
      var keys = group.getValue();
      byte[] bytes = String.join("\n", keys).getBytes(StandardCharsets.UTF_8);
      String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      long ready = keys.stream().filter(key -> first.get(key).state().equals("COMPLETABLE")).count();
      System.out.printf("acceptGroup=%s owners=%d accepted=%d ready=%d sha256=%s%n",
          group.getKey(), keys.size(), keys.size() - ready, ready, digest);
    }
    System.out.printf("acceptRows=%d class=27 level=1 events=%d repeatCalls=%d refreshCalls=%d "
        + "reopened=%d repeatWrites=0 completed=0 awards=0 licenses=0%n",
        first.size(), first.size(), 2 * entries.size(), 2 * entries.size(), entries.size());
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
