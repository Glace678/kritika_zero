/*
 * 【模块职责】使用同一个只读测试类，在修前和候选服务上比较全部真实定义、接受条件、目标与活跃任务业务体。
 * 【上游入口与下游输出】zenith_quest_summon.py 传入空种子和隔离库；输出按顺序排列的逐任务摘要及封包长度。
 * 【线程模型与不变量】独立 JVM、只读快照；不提交任务，不记录用户名、请求正文或商业文本。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留旧版本原始解析异常；其他异常与意外缺行不得折算成一致。
 */
package org.jfzr.world.quest;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.protocol.QuestCodec;

public final class QuestSummonParity {
  private QuestSummonParity() {}

  public static void main(String[] args) throws Exception {
    check(args.length == 2, "Expected empty seed and projected database");
    Path seed = Path.of(args[0]).toRealPath();
    Path file = checkedFile(args[1]);
    check(!Files.isSameFile(file, seed) && seed.getFileName().toString().equals("static-only.db"), "Wrong seed");
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var source = DriverManager.getConnection(url);
        var sql = source.createStatement();
        var db = new Database(file.toString())) {
      sql.execute("PRAGMA query_only=ON");
      var dao = new QuestDao(db);
      try (var rows = sql.executeQuery("SELECT quest_id FROM quest_rule_definition ORDER BY quest_id")) {
        int number = 0;
        while (rows.next()) {
          compare(dao, rows.getString(1), ++number);
        }
        check(number > 0, "No enabled rules");
      }
      wire(dao);
    }
  }

  static Path checkedFile(String argument) throws Exception {
    Path file = Path.of(argument).toRealPath();
    var root = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
    check(file.getParent().getParent().equals(root), "Expected a private temporary database");
    check(file.getParent().getFileName().toString().startsWith("only-goals-"), "Unexpected folder");
    check(file.getFileName().toString().equals("goals.db") && Files.size(file) < 250L * 1024 * 1024,
        "Expected small synthetic projection");
    return file;
  }

  static void wire(QuestDao dao) throws Exception {
    var snapshot = dao.snapshot(1);
    check(snapshot.completed().isEmpty() && !snapshot.active().isEmpty(), "Expected only active QA goals");
    for (var entry : snapshot.active()) {
      check(entry.state().equals("ACCEPTED"), "Legacy goal changed");
      byte[] active = QuestCodec.genericActive("QA", entry, true);
      byte[] plain = QuestCodec.genericActive("QA", entry, false);
      System.out.printf("questWire=%s active=%d activeHash=%s plain=%d plainHash=%s%n",
          entry.questId(), active.length, hash(active), plain.length, hash(plain));
    }
  }

  private static void compare(QuestDao dao, String id, int number) throws Exception {
    var definition = dao.definition(id);
    var bounds = dao.acceptCondition(id);
    check(definition != null && id.equals(definition.questId()) && bounds != null, "Missing definition");
    var fixed = MessageDigest.getInstance("SHA-256");
    fields(fixed, id, definition.acceptNpc(), definition.completeNpc(), definition.stageIds(), definition.rowId(),
        definition.category(), definition.minimumDifficulty(), definition.classes());
    var levels = MessageDigest.getInstance("SHA-256");
    fields(levels, bounds.minLevel(), bounds.maxLevel(), bounds.preceding());
    String goals;
    try {
      goals = goalHash(dao.killConditions(definition));
    } catch (IllegalStateException error) {
      if (!(error.getCause() instanceof NumberFormatException cause)
          || !("Read quest objectives: " + id).equals(error.getMessage())
          || !"Cannot parse null string".equals(cause.getMessage())) {
        throw error;
      }
      goals = "NULL_NUMBER";
    }
    System.out.printf("questRow=%d definition=%s levels=%s goals=%s%n",
        number, hex(fixed.digest()), hex(levels.digest()), goals);
  }

  private static String goalHash(List<QuestDao.Objective> entries) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    fields(digest, entries.size());
    for (var goal : entries) {
      fields(digest, goal.type(), goal.key(), goal.required(), goal.remaining(), goal.approvedStages());
    }
    return hex(digest.digest());
  }

  private static void fields(MessageDigest digest, Object... values) {
    for (var value : values) {
      if (value == null) {
        digest.update(ByteBuffer.allocate(4).putInt(-1).array());
      } else {
        byte[] data = value.toString().getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(data.length).array());
        digest.update(data);
      }
    }
  }

  private static String hash(byte[] value) throws Exception {
    return hex(MessageDigest.getInstance("SHA-256").digest(value));
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  static void check(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }
}
