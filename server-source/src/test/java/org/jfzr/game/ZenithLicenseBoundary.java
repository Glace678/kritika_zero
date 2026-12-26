/* 【模块职责】用空 SQLite 建最小关卡执照目录，覆盖级别、重复行、跨角色刷新及中断回滚。
 * 【上游入口与下游输出】只接受新建的临时库，调用 StageLicenseDao 真实 SQL，输出两种线程上的结果。
 * 【线程模型与不变量】先普通线程，再独立 Netty 循环；两次完全分库，结束时无租约或语句。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不可用实际账号库。保留空等级首行、变更后复读和写失败反例。
 */

package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.util.internal.ThreadExecutorMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.feature.WriteTxn;

public final class ZenithLicenseBoundary {
  private ZenithLicenseBoundary() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void write(Database db, String... statements) throws Exception {
    try (var connection = db.open();
        var tx = new WriteTxn(connection);
        var statement = connection.createStatement()) {
      for (String sql : statements) {
        statement.execute(sql);
      }
      tx.commit();
    }
  }

  private static void schema(Database db) throws Exception {
    write(db,
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType, Id)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level, class_id)",
        "CREATE TABLE gameplay_setting(key PRIMARY KEY, value)",
        "CREATE TABLE stage_default_license(stage_id, difficulty, source, class_code)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id, StageType, MinimumLevelToGetLicense TEXT,"
            + " OpenAllDifficultiesByLevelUp)",
        "CREATE TABLE stage_difficulty_rule(stage_id, difficulty, PRIMARY KEY(stage_id, difficulty))",
        "CREATE TABLE stage_difficulty_enum(name PRIMARY KEY, wire_value UNIQUE)",
        "CREATE TABLE quest_stage_license_reward(stage_id, difficulty, quest_id, event)",
        "CREATE TABLE character_quest_history(character_id, quest_id)",
        "CREATE TABLE character_quest(character_id, quest_id, state)",
        "CREATE TABLE character_stage_license(character_id, stage_id, difficulty, oid INTEGER UNIQUE,"
            + " license_type, source, PRIMARY KEY(character_id, stage_id, difficulty))");
  }

  private static void catalog(Database db) throws Exception {
    write(db,
        "INSERT INTO ClassInfo VALUES(1, 10, 'Mage'), (2, 20, 'Rogue')",
        "INSERT INTO game_character VALUES(1, 3, 10), (2, 1, 20)",
        "INSERT INTO gameplay_setting VALUES('stage_license.level_unlock','true')",
        "INSERT INTO stage_difficulty_enum VALUES('NORMAL',1), ('HARD',2)",
        "INSERT INTO StageInfo VALUES"
            + " (1,'Duplicate','STAGE',NULL,'true'), (2,'Duplicate','STAGE','1','true'),"
            + " (3,'Easy','STAGE','+2','false'), (4,'Open','STAGE','3','true'),"
            + " (5,'Malformed','STAGE',' 1','true'), (6,'Blank','STAGE','','true'),"
            + " (7,'Negative','STAGE','-1','true'), (8,'High','STAGE','4','false'),"
            + " (9,'Village','VILLAGE','2','true'), (10,'MageDefault','STAGE',NULL,NULL),"
            + " (11,'Quest','STAGE',NULL,'false'), (12,'History','STAGE',NULL,NULL),"
            + " (13,'Other','STAGE','1.0',NULL), (14,'Overflow','STAGE','2147483648','true')",
        "INSERT INTO stage_difficulty_rule SELECT DISTINCT Id, name FROM StageInfo, stage_difficulty_enum",
        "INSERT INTO stage_default_license VALUES ('MageDefault','NORMAL','A','Mage')",
        "INSERT INTO quest_stage_license_reward VALUES ('Quest','HARD','Q','ACCEPT'),"
            + " ('History','NORMAL','Q','COMPLETE')");
  }

  private static void initial(StageLicenseDao dao) {
    var licenses = dao.refresh(1);
    check(licenses.stream().map(StageLicenseDao.License::stageId).toList()
        .equals(List.of("Easy", "MageDefault", "Open", "Village")), "initial set");
    check(dao.allowed(1, "Open", "HARD"), "all difficulties");
    check(dao.allowed(1, "Easy", "NORMAL"), "signed threshold");
    check(!dao.allowed(1, "Easy", "HARD"), "normal only");
    check(!dao.allowed(1, "Duplicate", "NORMAL"), "NULL first row must win");
    check(!dao.allowed(1, "Open", "UNKNOWN"), "unknown wire");
    check(dao.refresh(1).equals(licenses), "duplicate grant or changing oid");
    check(dao.refresh(2).isEmpty(), "other seat");
    check(!dao.allowed(0, "Open", "NORMAL"), "missing character");
  }

  private static void changed(Database db, StageLicenseDao dao) throws Exception {
    write(db,
        "INSERT INTO character_quest VALUES (2,'Q','ACCEPTED')",
        "UPDATE game_character SET level=4 WHERE id=2",
        "UPDATE gameplay_setting SET value='false' WHERE key='stage_license.level_unlock'");
    check(dao.allowed(2, "Quest", "HARD"), "accepted quest");
    check(!dao.allowed(1, "Quest", "NORMAL"), "quest crossed seats");
    check(!dao.allowed(2, "History", "NORMAL"), "completion is separate");
    check(!dao.allowed(2, "High", "NORMAL"), "level unlock disabled");
    check(dao.allowed(2, "Village", "NORMAL"), "village remains independent");
    write(db,
        "INSERT INTO character_quest_history VALUES (2, 'Q')",
        "UPDATE gameplay_setting SET value='true' WHERE key='stage_license.level_unlock'");
    check(dao.allowed(2, "History", "NORMAL"), "quest history");
    check(dao.allowed(2, "High", "NORMAL"), "level changed");
    write(db, "DELETE FROM stage_difficulty_rule WHERE stage_id='High' AND difficulty='NORMAL'");
    check(!dao.allowed(2, "High", "NORMAL"), "stale rule after a commit");
    write(db, "INSERT INTO stage_difficulty_rule VALUES('High','NORMAL')");
    check(dao.allowed(2, "High", "NORMAL"), "rule restored");
  }

  private static void rollback(Database db, StageLicenseDao dao) throws Exception {
    write(db,
        "INSERT INTO game_character VALUES(3, 4, 10)",
        "CREATE TRIGGER stop_open BEFORE INSERT ON character_stage_license"
            + " WHEN NEW.character_id=3 AND NEW.stage_id='Open'"
            + " BEGIN SELECT RAISE(ABORT, 'fixture-stop-open'); END");
    try {
      dao.allowed(3, "High", "NORMAL");
      throw new AssertionError("grant failure was lost");
    } catch (IllegalStateException failure) {
      check(failure.getCause().getMessage().contains("fixture-stop-open"), "unrelated failure");
    }
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery("SELECT COUNT(*) FROM character_stage_license WHERE character_id=3")) {
      check(row.next() && row.getInt(1) == 0, "partial grant survived");
    }
    write(db, "DROP TRIGGER stop_open");
    check(dao.allowed(3, "High", "NORMAL"), "writer remained locked");
    check(db.openLeaseCounts()[0] == 0, "reader or writer leaked");
  }

  private static void sourcePriority(Database db, StageLicenseDao dao) throws Exception {
    write(db,
        "INSERT INTO game_character VALUES(4, 4, 10)",
        "INSERT INTO stage_default_license VALUES('Open','NORMAL','CURATED','Mage')",
        "INSERT INTO quest_stage_license_reward VALUES('Open','NORMAL','Q','ACCEPT')",
        "INSERT INTO character_quest VALUES(4,'Q','ACCEPTED')");
    var original = dao.refresh(4);
    check(dao.refresh(4).equals(original), "repeat changed priority or ordering");
    try (var connection = db.open();
        var query = connection.createStatement();
        var rows = query.executeQuery("SELECT difficulty,source FROM character_stage_license"
            + " WHERE character_id=4 AND stage_id='Open' ORDER BY oid")) {
      check(rows.next() && "NORMAL".equals(rows.getString(1)) && "DEFAULT:CURATED".equals(rows.getString(2)),
          "default must retain precedence over duplicate level/quest sources");
      check(rows.next() && "HARD".equals(rows.getString(1)) && "LEVEL:3".equals(rows.getString(2)),
          "independent higher difficulty must retain its authored source");
      check(!rows.next(), "duplicate persisted grant");
    }
  }

  private static void run(Database db) throws Exception {
    var dao = new StageLicenseDao(db);
    initial(dao);
    changed(db, dao);
    rollback(db, dao);
    sourcePriority(db, dao);
  }

  private static void onLoop(Database db) throws Exception {
    var events = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    var executor = events.next();
    var closed = new CountDownLatch(1);
    try {
      executor.submit(() -> {
        check(executor.inEventLoop() && ThreadExecutorMap.currentExecutor() == executor, "wrong loop");
        run(db);
        return null;
      }).get(30, TimeUnit.SECONDS);
      executor.terminationFuture().addListener(done -> closed.countDown());
    } finally {
      events.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
    check(closed.await(5, TimeUnit.SECONDS), "missing close");
    for (int count : db.openLeaseCounts()) {
      check(count == 0, "loop retained a lease or statement");
    }
  }

  private static void isolated(boolean loop) throws Exception {
    var root = Files.createTempDirectory(Path.of(".").toRealPath(), "stage-license-");
    var file = root.resolve("only-test.sqlite");
    try (var db = new Database(file.toString())) {
      schema(db);
      catalog(db);
      if (loop) {
        onLoop(db);
      } else {
        run(db);
      }
    }
    Files.delete(file);
    Files.delete(root);
  }

  /** Only copy a six-table static fixture; the actual importer never receives the caller's file. */
  private static void importFixture(Path fixture, Path resources) throws Exception {
    var allowed = java.util.Set.of("StageInfo", "Quest", "stage_difficulty_rule",
        "quest_stage_license_reward", "stage_default_license", "gameplay_import_state");
    var tables = new java.util.TreeSet<String>();
    var balance = org.jfzr.balance.SoloBalance.VANILLA;
    try (var snapshot = Database.readOnlySnapshot(fixture, balance);
        var connection = snapshot.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT name FROM sqlite_schema WHERE type='table'")) {
      while (rows.next()) {
        String name = rows.getString(1);
        if (!name.startsWith("sqlite_")) {
          tables.add(name);
        }
      }
    }
    check(tables.equals(allowed), "requires a six-table static license fixture without player tables");
    Path folder = Files.createTempDirectory(fixture.toAbsolutePath().getParent(), "license-import-");
    Path result = Files.copy(fixture, folder.resolve("result.db"));
    try (var db = new Database(result.toString())) {
      org.jfzr.data.StageLicenseRulesImporter.apply(db, resources.toString());
    }
    System.out.println("P22_LICENSE_DB=" + result.toAbsolutePath());
  }

  private static void checkImportRows(Database db, int count) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT (SELECT count(*) FROM stage_default_license),"
            + " (SELECT count(*) FROM gameplay_import_state)")) {
      check(rows.next() && rows.getInt(1) == count && rows.getInt(2) == count,
          "default license and import stamp must commit together");
    }
  }

  private static void importRollback() throws Exception {
    Path fixture = Files.createTempDirectory("license-import-rollback-");
    Path catalog = Files.createDirectories(fixture.resolve("Common/Database"));
    Files.writeString(catalog.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses><item>"
        + "<StageId value='practice'/><Difficulty value='NORMAL'/></item></DefaultLicenses></GeneralInfo></allm>");
    try (var db = new Database(fixture.resolve("static.sqlite").toString())) {
      write(db, "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id, src_file)",
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id, src_file)",
          "CREATE TABLE stage_difficulty_rule(stage_id, difficulty, rule_value, source)",
          "CREATE TABLE quest_stage_license_reward(quest_id, event, stage_id, difficulty, source)",
          "CREATE TABLE stage_default_license(class_code, stage_id, difficulty, source)",
          "CREATE TABLE gameplay_import_state(source PRIMARY KEY, stamp)",
          "CREATE TRIGGER stop_stamp BEFORE INSERT ON gameplay_import_state"
              + " BEGIN SELECT RAISE(ROLLBACK,'fixture-license-stamp'); END");
      try {
        org.jfzr.data.StageLicenseRulesImporter.apply(db, fixture.toString());
        throw new AssertionError("receipt write should fail");
      } catch (IllegalStateException failure) {
        check(failure.getCause().getMessage().contains("fixture-license-stamp"),
            "the import error must survive a rollback already executed by SQLite: " + failure.getCause());
      }
      checkImportRows(db, 0);
      write(db, "DROP TRIGGER stop_stamp");
      org.jfzr.data.StageLicenseRulesImporter.apply(db, fixture.toString());
      org.jfzr.data.StageLicenseRulesImporter.apply(db, fixture.toString());
      checkImportRows(db, 1);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--static-xml-fixture".equals(args[0])) {
      importFixture(Path.of(args[1]), Path.of(args[2]));
      return;
    }
    check(args.length == 0, "does not accept a database path");
    isolated(false);
    isolated(true);
    importRollback();
    System.out.println("ZENITH_LICENSE_BOUNDARY plain=1 netty=1");
  }
}
