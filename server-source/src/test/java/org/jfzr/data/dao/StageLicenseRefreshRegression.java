// 【模块职责】验证普通副本许可刷新必须整体落盘；正常和受控 SQLite 故障均使用新库。
// 【上游入口与下游输出】真实 StageLicenseDao.refresh，检查同一角色、其他角色和无效静态配置。
// 【线程模型与不变量】仅在合成角色表执行，真实数据库触发器模拟写入中断。
// 【安全修改指南】不要修改生产规则或用真实角色存档运行本例。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jfzr.data.Database;

public final class StageLicenseRefreshRegression {
  private StageLicenseRefreshRegression() {}

  public static void main(String[] args) throws Exception {
    runCase(Path.of(args[0]), args[1]);
  }

  static void run(Path folder) throws Exception {
    Files.createDirectory(folder);
    for (String mode : List.of("ordinary", "ignored", "removed")) {
      runCase(folder.resolve(mode + ".sqlite"), mode);
    }
  }

  private static void runCase(Path file, String mode) throws Exception {
    try (var db = new Database(file.toString())) {
      seed(db);
      var dao = new StageLicenseDao(db);
      if (!mode.equals("ordinary")) {
        rejectIncompleteRefresh(db, dao, mode);
      }
      var first = dao.refresh(101);
      var second = dao.refresh(101);
      check(first.equals(second), "Repeat changed the actual license identity");
      check(first.stream().map(StageLicenseDao.License::stageId).toList()
          .equals(List.of("alpha", "beta", "existing")), "Valid configured set not persisted");
      check(rows(db).equals("101:alpha;101:beta;101:existing;102:beta"),
          "Wrong owner or unconfigured static grant");
      System.out.println("OWNED_LICENSE_REFRESH " + mode + " ordinary/repeat exact");
    }
  }

  private static void rejectIncompleteRefresh(Database db, StageLicenseDao dao, String mode)
      throws Exception {
    String change = switch (mode) {
      case "ignored" -> "BEFORE INSERT ON character_stage_license WHEN NEW.character_id=101 "
          + "AND NEW.stage_id='beta' BEGIN SELECT RAISE(IGNORE); END";
      case "removed" -> "AFTER INSERT ON character_stage_license WHEN NEW.character_id=101 "
          + "AND NEW.stage_id='beta' BEGIN DELETE FROM character_stage_license "
          + "WHERE character_id=NEW.character_id AND stage_id=NEW.stage_id; END";
      default -> throw new IllegalArgumentException("Unknown fixture " + mode);
    };
    sql(db, "CREATE TRIGGER missing_license " + change);
    boolean rejected = false;
    try {
      dao.refresh(101);
    } catch (IllegalStateException failure) {
      rejected = failure.getCause() instanceof java.sql.SQLException
          && failure.getCause().getMessage().contains("Stage license was not persisted");
    }
    String after = rows(db);
    System.out.printf("OWNED_LICENSE_FAULT %s rejected=%s rows=%s%n", mode, rejected, after);
    check(rejected && after.equals("101:existing;102:beta"), "Partial refresh committed");
    sql(db, "DROP TRIGGER missing_license");
  }

  private static String rows(Database db) throws Exception {
    var result = new java.util.ArrayList<String>();
    String read = "SELECT character_id,stage_id FROM character_stage_license ORDER BY character_id,stage_id";
    try (var connection = db.open();
        var query = connection.createStatement();
        var row = query.executeQuery(read)) {
      while (row.next()) {
        result.add(row.getLong(1) + ":" + row.getString(2));
      }
    }
    return String.join(";", result);
  }

  private static void seed(Database db) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,level,class_id)",
        "CREATE TABLE ClassInfo(row_id,Id,ClassType)",
        "CREATE TABLE stage_default_license(class_code,stage_id,difficulty,source)",
        "CREATE TABLE gameplay_setting(key,value)",
        "CREATE TABLE StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,OpenAllDifficultiesByLevelUp)",
        "CREATE TABLE stage_difficulty_rule(stage_id,difficulty)",
        "CREATE TABLE stage_difficulty_enum(name PRIMARY KEY,wire_value)",
        "CREATE TABLE quest_stage_license_reward(stage_id,difficulty,quest_id,event)",
        "CREATE TABLE character_quest_history(character_id,quest_id)",
        "CREATE TABLE character_quest(character_id,quest_id,state)",
        "CREATE TABLE character_stage_license(character_id,stage_id,difficulty,oid INTEGER UNIQUE,"
            + "license_type,source,PRIMARY KEY(character_id,stage_id,difficulty))",
        "INSERT INTO game_character VALUES(101,1,1),(102,1,1)",
        "INSERT INTO ClassInfo VALUES(1,'fixture',1)",
        "INSERT INTO StageInfo VALUES(1,'alpha','STAGE',NULL,NULL),(2,'beta','STAGE',NULL,NULL),"
            + "(3,'existing','STAGE',NULL,NULL)",
        "INSERT INTO stage_difficulty_enum VALUES('NORMAL',0)",
        "INSERT INTO stage_default_license VALUES('','alpha','NORMAL','owned'),"
            + "('','beta','NORMAL','owned'),('','existing','NORMAL','owned'),"
            + "('','absent','NORMAL','unconfigured'),('','alpha','INVALID','unconfigured')",
        "INSERT INTO character_stage_license VALUES(101,'existing','NORMAL',10,0,'keep'),"
            + "(102,'beta','NORMAL',20,0,'other')");
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement()) {
      for (String statement : statements) {
        query.execute(statement);
      }
    }
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
