// 【模块职责】用真实SQLite验证装备初始默认项的新写、局部保留与事务回滚。
// 【上下游】普通 EquipmentMigration.apply 入口；仅访问各自独立合成ClassInfo。
// 【不变量】整个新批次与已有人工修正应精确留存；拒绝忽略、改写与重复写。
// 【修改指南】每种触发器失效都要验证原库回滚、移除触发器、正常重试一次。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;

public final class EquipmentClassDefaultsRegression {
  private EquipmentClassDefaultsRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectory(Path.of(args[0]));
    String mode = args[1];
    try (var db = new Database(root.resolve("fixture.sqlite").toString())) {
      boolean legacy = "legacy-real".equals(mode);
      seed(db, legacy);
      if (legacy) {
        verifyLegacyRealKeys(db, root);
        return;
      }
      if ("warm".equals(mode)) {
        verifyWarm(db, root);
        return;
      }
      setupFault(db, mode);
      requireRollback(db, root);
      execute(db, "DROP TRIGGER fault");
      verifyWarm(db, root);
      System.out.println("CLASS_DEFAULT_ROLLBACK " + mode + " original and clean retry");
    }
  }

  private static void seed(Database db, boolean legacy) throws Exception {
    String affinity = legacy ? "" : " INTEGER";
    String localId = legacy ? "710.0" : "710";
    execute(db, "CREATE TABLE ClassInfo(ClassType INTEGER,Id TEXT,DefaultEquipment_key TEXT,"
            + "DefaultEquipment_value_key TEXT,DefaultEquipment_value_value TEXT)",
        "CREATE TABLE class_default_equipment(class_type" + affinity + ",class_code TEXT,slot TEXT,item_id TEXT,grade TEXT)",
        "INSERT INTO class_default_equipment VALUES(" + localId + ",'custom','HEAD','local-hat','LOCAL')",
        "INSERT INTO ClassInfo VALUES(710,'source.first','HEAD|MAIN_WEAPON','unused|blade','LOW|HIGH'),"
            + "(711,'source.second','HEAD','hood','LOW'),(712,'bad.shape','HEAD|BODY','ignored','LOW')");
  }

  private static void verifyLegacyRealKeys(Database db, Path root) throws Exception {
    execute(db, "INSERT INTO class_default_equipment VALUES(711.5,'fraction','HEAD','fraction','LOCAL')",
        "INSERT INTO class_default_equipment VALUES('711','text','HEAD','text','LOCAL')");
    for (int boot = 0; boot < 3; boot++) {
      EquipmentMigration.apply(db, root.toString());
      check(count(db, "SELECT count(*) FROM class_default_equipment") == 5, "lost or duplicated legacy rows");
      check(count(db, "SELECT count(*) FROM class_default_equipment WHERE typeof(class_type)='real' "
          + "AND class_type=710 AND item_id='local-hat'") == 1, "overrode the original REAL class slot");
      check(count(db, "SELECT count(*) FROM class_default_equipment WHERE typeof(class_type)='integer' "
          + "AND class_type=711 AND item_id='hood'") == 1, "aliased a fraction or text to an integer ID");
      check(count(db, "SELECT count(*) FROM class_default_equipment WHERE item_id IN ('fraction','text')") == 2,
          "changed unrelated authored keys");
    }
  }

  private static void setupFault(Database db, String mode) throws Exception {
    String body = switch (mode) {
      case "rewrite" -> "UPDATE class_default_equipment SET item_id='wrong' WHERE rowid=NEW.rowid;";
      case "duplicate" -> "INSERT INTO class_default_equipment VALUES(711,'extra','HEAD','extra','LOW');";
      case "cross-local" -> "UPDATE class_default_equipment SET grade='wrong' WHERE class_type=710 AND slot='HEAD';";
      case "cross-new" -> "UPDATE class_default_equipment SET grade='wrong' WHERE class_type=710 AND slot='MAIN_WEAPON';";
      case "ignore" -> "SELECT RAISE(IGNORE);";
      default -> throw new IllegalArgumentException(mode);
    };
    String phase = mode.equals("ignore") ? "BEFORE" : "AFTER";
    execute(db, "CREATE TRIGGER fault " + phase + " INSERT ON class_default_equipment "
        + "WHEN NEW.class_type=711 AND NEW.item_id='hood' BEGIN " + body + " END");
  }

  private static void requireRollback(Database db, Path root) throws Exception {
    boolean failed = false;
    try {
      EquipmentMigration.apply(db, root.toString());
    } catch (IllegalStateException expected) {
      failed = expected.getCause() instanceof java.sql.SQLException;
    }
    if (!failed) {
      throw new AssertionError("class equipment defaults reported incomplete import as success");
    }
    check(count(db, "SELECT count(*) FROM class_default_equipment") == 1, "partial new row committed");
    check(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=710 AND class_code='custom'"
        + " AND slot='HEAD' AND item_id='local-hat' AND grade='LOCAL'") == 1, "local row not restored");
  }

  private static void verifyWarm(Database db, Path root) throws Exception {
    for (int boot = 0; boot < 3; boot++) {
      EquipmentMigration.apply(db, root.toString());
      check(count(db, "SELECT count(*) FROM class_default_equipment") == 3, "wrong complete row count");
      check(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=710 AND class_code='custom'"
          + " AND slot='HEAD' AND item_id='local-hat' AND grade='LOCAL'") == 1, "local row changed");
      check(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=710 AND class_code='source.first'"
          + " AND slot='MAIN_WEAPON' AND item_id='blade' AND grade='HIGH'") == 1, "wrong source weapon");
      check(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=711 AND class_code='source.second'"
          + " AND slot='HEAD' AND item_id='hood' AND grade='LOW'") == 1, "wrong second class");
    }
    System.out.println("CLASS_DEFAULT_WARM three boots exact local and authored rows");
  }

  private static void execute(Database db, String... sql) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String command : sql) {
        statement.execute(command);
      }
    }
  }

  private static int count(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      if (!row.next()) {
        throw new AssertionError("count absent");
      }
      return row.getInt(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
