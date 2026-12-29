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

  private static void archiveWrites(String table) throws Exception {
    if (!java.util.List.of("character_quest", "character_quest_objective",
        "character_quest_counter").contains(table)) {
      throw new IllegalArgumentException("Unknown archive fixture");
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE character_quest(character_id,quest_id,state,accepted_at,quest_type)");
      sql.execute("CREATE TABLE character_quest_history(character_id,quest_id,state,reward,accepted_at,"
          + "completed_at,submitted_at,source,quest_type,PRIMARY KEY(character_id,quest_id))");
      for (String name : java.util.List.of("character_quest_objective", "character_quest_counter")) {
        sql.execute("CREATE TABLE " + name + "(character_id,quest_id)");
        sql.execute("INSERT INTO " + name + " VALUES(1,'Q'),(2,'Q')");
      }
      sql.execute("INSERT INTO character_quest VALUES(1,'Q','COMPLETABLE','a','MAIN'),"
          + "(2,'Q','COMPLETABLE','b','MAIN')");
      sql.execute("CREATE TRIGGER ignore_archive BEFORE DELETE ON " + table
          + " WHEN OLD.character_id=1 BEGIN SELECT RAISE(IGNORE); END");
      sql.execute("BEGIN IMMEDIATE");
      boolean refused = false;
      try {
        QuestRewardGrantor.archiveCompletedQuest(db, 1, "Q", "", false);
        sql.execute("COMMIT");
      } catch (java.sql.SQLException failure) {
        sql.execute("ROLLBACK");
        refused = failure.getMessage().contains("Completed quest row was not cleared");
      }
      String history = scalar(sql, "SELECT COUNT(*) FROM character_quest_history");
      String remaining = scalar(sql, "SELECT COUNT(*) FROM " + table + " WHERE character_id=1");
      System.out.printf("archive %s refused=%s history=%s remaining=%s%n", table, refused, history, remaining);
      if (!refused || !"0".equals(history) || !"1".equals(remaining)) {
        throw new AssertionError("incomplete completion archive committed");
      }
      verifyArchiveRows(sql, "2");
      sql.execute("DROP TRIGGER ignore_archive");
      sql.execute("BEGIN IMMEDIATE");
      QuestRewardGrantor.archiveCompletedQuest(db, 1, "Q", "", false);
      sql.execute("COMMIT");
      verifyArchiveRows(sql, "1");
      if (!"1".equals(scalar(sql, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=1"))) {
        throw new AssertionError("archive retry missing");
      }
      System.out.println("PASS ordinary archive cleanup, rollback and other owner retention");
    }
  }

  private static void verifyArchiveRows(java.sql.Statement sql, String count) throws Exception {
    for (String name : java.util.List.of("character_quest", "character_quest_counter",
        "character_quest_objective")) {
      if (!count.equals(scalar(sql, "SELECT COUNT(*) FROM " + name))
          || !"1".equals(scalar(sql, "SELECT COUNT(*) FROM " + name + " WHERE character_id=2"))) {
        throw new AssertionError("mixed completion or wrong owner");
      }
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 0 || (args.length == 1 && args[0].equals("--quest-auxiliary"))) {
      verifyQuestAuxiliaryBounds();
      return;
    }
    if (args.length == 2 && args[0].equals("--archive")) {
      archiveWrites(args[1]);
      return;
    }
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
      if (mode.equals("collated-keys")) {
        checkCollatedKeys(first, setup);
      } else if (mode.startsWith("batch-")) {
        checkBatch(first, setup, Integer.parseInt(mode.substring(6)));
      } else if (mode.equals("notice-reset")) {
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
    String main = QuestHistorySnapshot.readActiveQuestSnapshot(db, 41, active, notices, "");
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

  private static String batchId(int index) {
    return switch (index) {
      case 0 -> "01";
      case 1 -> "1";
      case 2 -> "a";
      case 3 -> "A";
      case 4 -> "铜";
      default -> "quest_" + index;
    };
  }

  private static void registerRows(java.sql.Statement sql, int size) throws Exception {
    for (int index = 0; index < size; index++) {
      String id = batchId(index);
      String state = index % 2 == 0 ? "ACCEPTED" : "COMPLETABLE";
      String category = index % 3 == 0 ? "MAIN" : "SIDE";
      sql.executeUpdate("INSERT INTO character_quest VALUES(51,'" + id + "','" + state + "',1," + index + ")");
      sql.executeUpdate("INSERT INTO Quest(row_id,Id,Category,src_file) VALUES("
          + (100 + index * 2) + ",'" + id + "','" + category + "','Quest/Quest_CN.xml'),("
          + (101 + index * 2) + ",'" + id + "','MAIN','Quest/Quest.xml')");
      sql.executeUpdate("INSERT INTO character_quest_objective VALUES(51,'" + id + "','KILL','b',9,2,'B'),"
          + "(51,'" + id + "','ENTER','a',1,1,'A'),(52,'" + id + "','KILL','bad',99,99,'foreign')");
      sql.executeUpdate("INSERT INTO character_quest_counter VALUES(51,'" + id + "','ENTER','Town',2),"
          + "(51,'" + id + "','CLEAR','Town',4),(51,'" + id + "','CLEAR','Town',7),"
          + "(51,'" + id + "','CHAINS','Other',8),(51,'" + id + "','OTHER','IgnoredKind',2),"
          + "(51,'" + id + "','ENTER','*',18),(52,'" + id + "','ENTER','Foreign',45)");
    }
    sql.executeUpdate("INSERT INTO character_quest VALUES(51,'inactive','COMPLETED',1,0)");
    sql.executeUpdate("INSERT INTO character_quest_objective VALUES(51,'inactive','KILL','gone',3,2,'X')");
  }

  private static java.sql.Connection counting(java.sql.Connection real, int[] count) {
    return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
        Phase18QuestSnapshotProof.class.getClassLoader(), new Class<?>[] {java.sql.Connection.class},
        (proxy, method, arguments) -> {
          if (method.getName().equals("prepareStatement")) {
            count[0]++;
          }
          try {
            return method.invoke(real, arguments);
          } catch (java.lang.reflect.InvocationTargetException error) {
            throw error.getCause();
          }
        });
  }

  private static void checkBatch(java.sql.Connection db,
      java.sql.Statement sql, int size) throws Exception {
    if (size != 0 && size != 1 && size != 48) {
      throw new IllegalArgumentException("Unsupported controlled size");
    }
    registerRows(sql, size);
    int[] statements = {0};
    var active = new java.util.ArrayList<QuestDao.Active>();
    var notices = new java.util.ArrayList<String>();
    sql.execute("BEGIN");
    String main = QuestHistorySnapshot.readActiveQuestSnapshot(counting(db, statements), 51, active, notices, "");
    sql.execute("COMMIT");
    var expectedNotices = new java.util.ArrayList<String>();
    if (size != active.size() || !main.equals(size == 0 ? "" : batchId(0))) {
      throw new AssertionError("Active owner, count, or main version changed");
    }
    for (int index = 0; index < size; index++) {
      String id = batchId(index);
      var objectives = java.util.List.of(new QuestDao.Objective("ENTER", "a", 1, 1, "A"),
          new QuestDao.Objective("KILL", "b", 9, 2, "B"));
      var stages = java.util.List.of(new QuestDao.StageObjective("IgnoredKind", 0, 0),
          new QuestDao.StageObjective("Town", 7, 2));
      String state = index % 2 == 0 ? "ACCEPTED" : "COMPLETABLE";
      if (!active.get(index).equals(new QuestDao.Active(id, state, objectives, stages))) {
        throw new AssertionError("Per-owner binary ID, sorted conditions, or stage maxima changed at " + index);
      }
      if (index % 3 != 0 && expectedNotices.size() < 8) {
        expectedNotices.add(id);
      }
    }
    if (!expectedNotices.equals(notices)) {
      throw new AssertionError("Notice precedence, length or ordering changed");
    }
    System.out.printf("ACTIVE_SQL size=%d prepared=%d notices=%d main=%s%n",
        size, statements[0], notices.size(), main);
  }

  private static void checkCollatedKeys(java.sql.Connection db,
      java.sql.Statement sql) throws Exception {
    sql.execute("DROP TABLE character_quest_objective");
    sql.execute("DROP TABLE character_quest_counter");
    sql.execute("CREATE TABLE character_quest_objective(character_id,quest_id TEXT COLLATE NOCASE,"
        + "condition_type,condition_key,required_count,remaining_count,approved_stages)");
    sql.execute("CREATE TABLE character_quest_counter(character_id,quest_id TEXT COLLATE NOCASE,"
        + "kind,target,remaining_count)");
    sql.execute("INSERT INTO character_quest VALUES(77,'Mixed','ACCEPTED',1,0),(77,'MIXED','ACCEPTED',1,1)");
    sql.execute("INSERT INTO character_quest_objective VALUES(77,'mixed','ENTER','event',3,1,'Town')");
    sql.execute("INSERT INTO character_quest_counter VALUES(77,'miXed','CLEAR','Gate',6),"
        + "(77,'mIXED','ENTER','Gate',7)");
    var active = new java.util.ArrayList<QuestDao.Active>();
    var notices = new java.util.ArrayList<String>();
    sql.execute("BEGIN");
    String main = QuestHistorySnapshot.readActiveQuestSnapshot(db, 77, active, notices, "");
    sql.execute("COMMIT");
    var goal = java.util.List.of(new QuestDao.Objective("ENTER", "event", 3, 1, "Town"));
    var stages = java.util.List.of(new QuestDao.StageObjective("Gate", 6, 7));
    var expected = java.util.List.of(new QuestDao.Active("Mixed", "ACCEPTED", goal, stages),
        new QuestDao.Active("MIXED", "ACCEPTED", goal, stages));
    if (!main.isEmpty() || !active.equals(expected) || !notices.equals(java.util.List.of("Mixed", "MIXED"))) {
      throw new AssertionError("SQL detail collation did not bind to active quest identity");
    }
    System.out.println("Both binary active IDs received their matching case-insensitive details");
  }

  private static void verifyQuestAuxiliaryBounds() throws Exception {
    Path dir = java.nio.file.Files.createTempDirectory("quest-aux-proof-");
    try (var db = new org.jfzr.data.Database(dir.resolve("aux.db").toString())) {
      initAuxiliarySchema(db);
      verifyEquipUnlockWhitelist(db);
      verifyTierAttackPowerCap(db);
      verifyConcurrentTierAttackPowerCap(db);
    } finally {
      try (var walk = java.nio.file.Files.walk(dir)) {
        for (Path entry : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
          java.nio.file.Files.deleteIfExists(entry);
        }
      }
    }
  }

  private static void initAuxiliarySchema(org.jfzr.data.Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
      sql.execute("CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
          + "title_id TEXT NOT NULL,source_quest TEXT NOT NULL,UNIQUE(character_id,title_id))");
      sql.execute("CREATE TABLE character_quest_permanent_stat(character_id INTEGER NOT NULL,"
          + "status_key TEXT NOT NULL,value INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,status_key))");
      sql.execute("CREATE TABLE character_quest_equip_unlock(character_id INTEGER NOT NULL,"
          + "equip_part TEXT NOT NULL,source_quest TEXT NOT NULL,PRIMARY KEY(character_id,equip_part))");
      sql.execute("CREATE TABLE quest_equip_part_enum(name TEXT PRIMARY KEY,wire_value INTEGER NOT NULL,source TEXT NOT NULL)");
      sql.execute("INSERT INTO quest_equip_part_enum VALUES('DICE',19,'test'),('BELT',20,'test'),('BELTACC',21,'test')");
    }
  }

  private static void grantInWriteTxn(
      org.jfzr.data.Database db, long charId, String questId, String rewardXml) throws Exception {
    var parsed = QuestRulesDao.parse(rewardXml);
    try (var conn = db.open(); var tx = org.jfzr.feature.WriteTxn.withFiveSecondWait(conn)) {
      QuestAuxiliaryDao.grant(conn, charId, questId, parsed);
      tx.commit();
    }
  }

  private static void verifyEquipUnlockWhitelist(org.jfzr.data.Database db) throws Exception {
    String badXml = "<item><TierAttackPower value=\"100\"/><UnlockBasicEquipSlots type=\"array\">"
        + "<item type=\"wstring\" value=\"DICE\"/><item type=\"wstring\" value=\"UNKNOWN_SLOT_TEST\"/>"
        + "</UnlockBasicEquipSlots></item>";
    boolean rejected = false;
    try {
      grantInWriteTxn(db, 101L, "Q_BAD_SLOT", badXml);
    } catch (IllegalArgumentException expected) {
      rejected = expected.getMessage().contains("Unknown quest equip slot: UNKNOWN_SLOT_TEST");
    }
    var aux = new QuestAuxiliaryDao(db);
    if (!rejected || !aux.unlocked(101L).isEmpty() || !aux.statuses(101L).isEmpty()) {
      throw new AssertionError("Unknown equip slot was not rejected and rolled back cleanly");
    }
    String okXml = "<item><UnlockBasicEquipSlots type=\"array\">"
        + "<item type=\"wstring\" value=\"DICE\"/><item type=\"wstring\" value=\"IMPRINTING\"/>"
        + "</UnlockBasicEquipSlots></item>";
    grantInWriteTxn(db, 101L, "Q_OK_SLOT_1", okXml);
    grantInWriteTxn(db, 101L, "Q_OK_SLOT_2", okXml);
    var unlocked = aux.unlocked(101L);
    if (unlocked.size() != 2 || !Integer.valueOf(19).equals(unlocked.get("DICE"))
        || !Integer.valueOf(17).equals(unlocked.get("IMPRINTING"))) {
      throw new AssertionError("Valid equip slots missing or not idempotent: " + unlocked);
    }
    System.out.println("PASS unknown equip slot rejected+rolled back, valid slots persisted idempotently");
  }

  private static void verifyTierAttackPowerCap(org.jfzr.data.Database db) throws Exception {
    var aux = new QuestAuxiliaryDao(db);
    grantInWriteTxn(db, 202L, "Q_TAP_1", "<item><TierAttackPower value=\"1500000000\"/></item>");
    grantInWriteTxn(db, 202L, "Q_TAP_2", "<item><TierAttackPower value=\"647483647\"/></item>");
    grantInWriteTxn(db, 202L, "Q_TAP_0", "<item><TierAttackPower value=\"0\"/></item>");
    if (!Long.valueOf(2_147_483_647L).equals(aux.statuses(202L).get("TierAttackPower"))) {
      throw new AssertionError("Expected exact Integer.MAX_VALUE TierAttackPower");
    }
    boolean overflowed = false;
    try {
      grantInWriteTxn(db, 202L, "Q_TAP_3", "<item><TierAttackPower value=\"1\"/></item>");
    } catch (IllegalStateException expected) {
      overflowed = expected.getMessage().contains("exceeds native range");
    }
    if (!overflowed || !Long.valueOf(2_147_483_647L).equals(aux.statuses(202L).get("TierAttackPower"))) {
      throw new AssertionError("TierAttackPower overflow was not rejected and rolled back");
    }
    System.out.println("PASS TierAttackPower exact cap 2147483647 and +1 overflow rollback");
  }

  private static void verifyConcurrentTierAttackPowerCap(org.jfzr.data.Database db) throws Exception {
    String xml = "<item><TierAttackPower value=\"1500000000\"/></item>";
    var ready = new java.util.concurrent.CountDownLatch(2);
    var start = new java.util.concurrent.CountDownLatch(1);
    var succeeded = new java.util.concurrent.atomic.AtomicInteger();
    var overflowed = new java.util.concurrent.atomic.AtomicInteger();
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 2; i++) {
        String questId = "Q_CONC_" + i;
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          try {
            grantInWriteTxn(db, 303L, questId, xml);
            succeeded.incrementAndGet();
          } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("exceeds native range")) {
              throw expected;
            }
            overflowed.incrementAndGet();
          }
          return null;
        }));
      }
      ready.await();
      start.countDown();
      for (var future : futures) {
        future.get(15, java.util.concurrent.TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    Long actual = new QuestAuxiliaryDao(db).statuses(303L).get("TierAttackPower");
    if (succeeded.get() != 1 || overflowed.get() != 1 || !Long.valueOf(1_500_000_000L).equals(actual)) {
      throw new AssertionError("Concurrent cap failed: ok=" + succeeded.get()
          + " overflow=" + overflowed.get() + " actual=" + actual);
    }
    System.out.println("PASS concurrent TierAttackPower grants: 1 committed, 1 rolled back, value=1500000000");
  }

}
