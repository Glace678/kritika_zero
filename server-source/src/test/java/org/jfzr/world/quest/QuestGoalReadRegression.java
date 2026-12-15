/*
 * 【模块职责】逐个调用实际 QuestDao 定义及杀敌条件查询，保留原始异常并验证即时重读。
 * 【上游入口与下游输出】由 zenith_quest_goal_read.py 启动；种子只读启用 ID，查询库只有静态列与空任务结构。
 * 【线程模型与不变量】串行一次临时库；无角色、不模拟击杀、不接取、不交付、不写入进度。
 * 【安全修改指南（供人类与轻量 AI 阅读）】失败条目必须进入摘要且使全量门禁报红，不可默认为零或跳过。
 */
package org.jfzr.world.quest;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;

public final class QuestGoalReadRegression {
  private final MessageDigest definitions;
  private final MessageDigest targets;
  private int failures;
  private int populated;
  private int objectives;

  private QuestGoalReadRegression() throws Exception {
    definitions = MessageDigest.getInstance("SHA-256");
    targets = MessageDigest.getInstance("SHA-256");
  }

  public static void main(String[] args) throws Exception {
    check(args.length == 2, "Expected static-only.db and a new projected database");
    Path seed = Path.of(args[0]).toRealPath();
    Path file = Path.of(args[1]).toRealPath();
    Path work = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
    check(seed.getFileName().toString().equals("static-only.db") && !seed.startsWith(work), "Wrong seed");
    check(file.getParent().getParent().equals(work) && file.getFileName().toString().equals("goals.db"),
        "Wrong test directory");
    check(file.getParent().getFileName().toString().startsWith("only-goals-"), "Not a test database");
    check(!Files.isSameFile(file, seed) && Files.size(file) < 250L * 1024 * 1024, "Unexpected input size");
    var ids = readKeys(seed);
    try (var db = new Database(file.toString()); var observer = db.open()) {
      try (var sql = observer.createStatement()) {
        sql.execute("PRAGMA query_only=ON");
      }
      long version = checkEmpty(observer);
      new QuestGoalReadRegression().inspect(new QuestDao(db), ids);
      check(checkEmpty(observer) == version, "Database changed during goal reads");
    }
  }

  private static List<String> readKeys(Path seed) throws Exception {
    var ids = new ArrayList<String>();
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
      sql.execute("PRAGMA query_only=ON");
      try (var rows = sql.executeQuery("SELECT quest_id FROM quest_rule_definition ORDER BY quest_id")) {
        while (rows.next()) {
          ids.add(rows.getString(1));
        }
      }
    }
    check(!ids.isEmpty(), "Expected enabled definitions");
    return List.copyOf(ids);
  }

  private static long checkEmpty(Connection db) throws Exception {
    String allowed = "('Quest','NpcCondition','character_quest','sqlite_sequence')";
    try (var sql = db.createStatement()) {
      String query = "SELECT name FROM sqlite_schema WHERE type='table' AND name NOT IN " + allowed;
      try (var tables = sql.executeQuery(query)) {
        check(!tables.next(), "Unexpected table in static projection");
      }
      try (var rows = sql.executeQuery("SELECT 1 FROM character_quest LIMIT 1")) {
        check(!rows.next(), "Progress data is not allowed");
      }
      try (var rows = sql.executeQuery("PRAGMA data_version")) {
        check(rows.next(), "Version missing");
        return rows.getLong(1);
      }
    }
  }

  private void inspect(QuestDao dao, List<String> ids) {
    for (String id : ids) {
      var definition = dao.definition(id);
      check(definition != null && id.equals(definition.questId()), "Wrong definition");
      digestDefinition(definition);
      text(targets, id);
      try {
        digestObjectives(dao.killConditions(definition));
      } catch (IllegalStateException failure) {
        inspectFailure(dao, definition, failure);
      }
    }
    System.out.printf("goalReads=%d successful=%d populated=%d objectives=%d failed=%d%n",
        ids.size(), ids.size() - failures, populated, objectives, failures);
    System.out.printf("goalDefinitions=%s goals=%s%n",
        HexFormat.of().formatHex(definitions.digest()), HexFormat.of().formatHex(targets.digest()));
  }

  private void digestDefinition(QuestDao.Def data) {
    text(definitions, data.questId());
    text(definitions, data.acceptNpc());
    text(definitions, data.completeNpc());
    text(definitions, data.stageIds());
    number(definitions, Math.toIntExact(data.rowId()));
    text(definitions, data.category());
    text(definitions, data.minimumDifficulty());
    text(definitions, data.classes());
  }

  private void digestObjectives(List<QuestDao.Objective> rows) {
    number(targets, rows.size());
    if (!rows.isEmpty()) {
      populated++;
    }
    for (var goal : rows) {
      text(targets, goal.type());
      text(targets, goal.key());
      number(targets, goal.required());
      number(targets, goal.remaining());
      text(targets, goal.approvedStages());
      objectives++;
    }
  }

  private void inspectFailure(QuestDao dao, QuestDao.Def definition, IllegalStateException failure) {
    if (!(failure.getCause() instanceof NumberFormatException cause)) {
      throw failure;
    }
    String id = definition.questId();
    check(("Read quest objectives: " + id).equals(failure.getMessage()), "Unexpected failure location");
    check("Cannot parse null string".equals(cause.getMessage()), "Review new numeric error");
    int caller = daoLine(failure);
    int parse = daoLine(cause);
    try {
      dao.killConditions(definition);
      throw new AssertionError("Original failure did not reproduce");
    } catch (IllegalStateException repeated) {
      var again = repeated.getCause();
      check(again instanceof NumberFormatException && again.getMessage().equals(cause.getMessage()),
          "Different parse result on retry");
      check(daoLine(repeated) == caller && daoLine(again) == parse, "Different failure lines on retry");
    }
    failures++;
    number(targets, -1);
    System.out.printf("goalFailure=%s wrapper=%s root=%s caller=%d parse=%d reproduced=true%n",
        id, failure.getClass().getSimpleName(), cause.getClass().getSimpleName(), caller, parse);
    System.out.println("Original: " + failure.getMessage() + " | " + cause.getMessage());
  }

  private static int daoLine(Throwable error) {
    for (var frame : error.getStackTrace()) {
      boolean method = frame.getMethodName().equals("killConditions");
      if (method && frame.getClassName().equals(QuestDao.class.getName())) {
        return frame.getLineNumber();
      }
    }
    throw new AssertionError("Missing DAO failure frame");
  }

  private static void number(MessageDigest digest, int value) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
  }

  private static void text(MessageDigest digest, String value) {
    if (value == null) {
      number(digest, -1);
    } else {
      byte[] data = value.getBytes(StandardCharsets.UTF_8);
      number(digest, data.length);
      digest.update(data);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
