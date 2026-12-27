// 【模块职责】从一次新建的本地资料库核验正式端任务历史读取去重与时间优先级。
// 【上下游】隔离副本路径与两个选定的原任务 ID；调用实际 QuestHistorySnapshot 只读成员。
// 【不变量】不运行身份服务、不增加任务完成、不碰玩家存档；验证的是快照投影而非领奖。
// 【修改指南】归档与已完成活动行同时存在时优先原归档，只让同一角色每个 ID 出现一次。
package org.jfzr.data.dao;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;

public final class Phase18QuestSnapshotProof {
  private Phase18QuestSnapshotProof() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 2) {
      exerciseNotice(Path.of(args[0]), args[1]);
      return;
    }
    String path = Path.of(args[0]).toAbsolutePath().toUri() + "?mode=ro&immutable=1";
    var rows = new ArrayList<QuestDao.Completed>();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      QuestHistorySnapshot.readCompletedQuestSnapshot(db, 11, rows);
    }
    var ids = new HashSet<String>();
    boolean corrected = false;
    boolean restored = false;
    for (var row : rows) {
      if (!ids.add(row.questId())) {
        throw new AssertionError("duplicate completed quest");
      }
      if (row.questId().equals(args[1])) {
        corrected = row.completedAt().equals(Instant.parse("2024-06-07T08:09:10Z"));
      }
      if (row.questId().equals(args[2])) {
        restored = row.completedAt().equals(Instant.parse("2024-08-08T12:00:00Z"));
      }
    }
    if (!corrected || !restored) {
      throw new AssertionError("archive precedence or retained receipt time");
    }
    System.out.println(
        "P18-QUEST-SNAPSHOT\t" + rows.size() + "\t" + ids.size() + "\tarchived-first");
  }
  private static void exerciseNotice(Path file, String mode) throws Exception {
    if (java.nio.file.Files.exists(file)) {
      throw new IllegalArgumentException("A new isolated file is required");
    }
    try (var db = new org.jfzr.data.Database(file.toString());
        var first = db.open();
        var writer = db.open();
        var setup = first.createStatement()) {
      setup.execute("CREATE TABLE character_quest(character_id,quest_id TEXT,state TEXT,"
          + "on_notice INT,notice_order INT)");
      setup.execute("INSERT INTO character_quest VALUES(41,'Q','ACCEPTED',1,0),(41,'B','AVAILABLE',0,NULL),"
          + "(42,'other','ACCEPTED',1,0)");
      setup.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,Category TEXT,src_file TEXT,AcceptNpc TEXT,"
          + "CompleteNpc TEXT,StageIds TEXT,CompleteCondition_MinimumDifficulty TEXT,"
          + "AcceptCondition_Classes TEXT)");
      setup.execute("INSERT INTO Quest(row_id,Id,Category,src_file) VALUES(1,'Q','SIDE','Quest/Quest_CN.xml'),"
          + "(2,'Q','MAIN','Quest/Quest.xml')");
      setup.execute("CREATE TABLE character_quest_objective(character_id,quest_id,condition_type,condition_key,"
          + "required_count,remaining_count,approved_stages)");
      setup.execute("CREATE TABLE character_quest_counter(character_id,quest_id,kind,target,remaining_count)");
      var dao = new QuestDao(db);
      if (mode.equals("notice-reset")) {
        checkIgnoredReset(dao, setup);
      } else if (mode.equals("notice-read")) {
        checkCategoryGeneration(dao, first, setup, writer);
      } else {
        throw new IllegalArgumentException("Unknown isolated notice mode");
      }
    }
  }

  private static String scalar(java.sql.Statement sql, String text) throws Exception {
    try (var result = sql.executeQuery(text)) {
      if (!result.next()) {
        throw new AssertionError("Expected a value");
      }
      return result.getString(1);
    }
  }

  private static java.util.List<String> notices(QuestDao dao, java.sql.Connection db) throws Exception {
    var active = new java.util.ArrayList<QuestDao.Active>();
    var notices = new java.util.ArrayList<String>();
    String main = QuestHistorySnapshot.readActiveQuestSnapshot(dao, db, 41, active, notices, "");
    if (!main.equals("Q") || active.size() != 1) {
      throw new AssertionError("Fallback MAIN or active ordering changed");
    }
    return notices;
  }

  private static void checkCategoryGeneration(QuestDao dao, java.sql.Connection first, java.sql.Statement read,
      java.sql.Connection writer) throws Exception {
    read.execute("BEGIN");
    if (!scalar(read, "SELECT Category FROM Quest WHERE row_id=1").equals("SIDE")) {
      throw new AssertionError("Wrong initial canonical definition");
    }
    try (var change = writer.createStatement()) {
      change.executeUpdate("UPDATE Quest SET Category='MAIN' WHERE row_id=1");
    }
    var before = notices(dao, first);
    read.execute("COMMIT");
    var after = notices(dao, first);
    if (!before.equals(java.util.List.of("Q")) || !after.isEmpty()) {
      throw new AssertionError("quest notice crossed catalog generation: " + before + " then " + after);
    }
    System.out.println("Canonical SIDE notice [Q] then MAIN []; fallback MAIN and order retained");
  }

  private static void checkIgnoredReset(QuestDao dao, java.sql.Statement sql) throws Exception {
    sql.executeUpdate("UPDATE character_quest SET state='ACCEPTED' WHERE quest_id='B'");
    sql.execute("CREATE TRIGGER refused BEFORE UPDATE OF on_notice ON character_quest "
        + "WHEN OLD.quest_id='Q' AND NEW.on_notice=0 BEGIN SELECT RAISE(IGNORE); END");
    boolean refused = false;
    try {
      dao.replaceNoticeList(41, java.util.List.of("B"));
    } catch (IllegalStateException failure) {
      var cause = failure.getCause();
      refused = cause != null && cause.getMessage().contains("notice reset did not persist");
    }
    String assigned = "SELECT group_concat(quest_id) FROM character_quest WHERE character_id=41 AND on_notice<>0";
    String actual = scalar(sql, assigned);
    if (!refused || !actual.equals("Q")) {
      throw new AssertionError("ignored reset was reported as saved: " + actual);
    }
    sql.execute("DROP TRIGGER refused");
    dao.replaceNoticeList(41, java.util.List.of("B"));
    if (!scalar(sql, assigned).equals("B") || !scalar(sql,
        "SELECT quest_id FROM character_quest WHERE character_id=42 AND on_notice=1").equals("other")) {
      throw new AssertionError("Retry or independent owner changed");
    }
    System.out.println("Ignored reset left Q, committed retry left B, other owner unchanged");
  }

}
