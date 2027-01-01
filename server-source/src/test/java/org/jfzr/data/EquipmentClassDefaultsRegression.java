// 【职责】核验装备职业默认槽与装备详情导入，各保留自己的 fixture、断言和旧 JVM 运行入口。
// 【上下游】两个既有主类共用真实 SQLite 执行、计数及失败回执；都运行 EquipmentMigration.apply。
// 【不变量】SQL 失败要保留其类型，各域独立核验回滚行、人工值、重复启动与正常重试。
// 【运行】编译本文件，再选择 EquipmentClassDefaultsRegression 或 EquipmentDetailImportRegression 与原有参数。
package org.jfzr.data;

import static org.jfzr.data.EquipmentImportFixture.check;
import static org.jfzr.data.EquipmentImportFixture.count;
import static org.jfzr.data.EquipmentImportFixture.execute;
import static org.jfzr.data.EquipmentImportFixture.expectSqlRollback;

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
    expectSqlRollback(db, root, "class equipment defaults reported incomplete import as success");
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
}

final class EquipmentDetailImportRegression {
  private EquipmentDetailImportRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[0]);
    String mode = args[1];
    if ("catalog".equals(mode)) {
      try (var database = new Database(root.toString())) {
        EquipmentMigration.apply(database, root.getParent().toString());
        EquipmentMigration.apply(database, root.getParent().toString());
        System.out.println("DETAIL_ACTUAL_CATALOG normal two boots");
      }
      return;
    }
    Files.createDirectory(root);
    try (var db = new Database(root.resolve("fixture.sqlite").toString())) {
      seed(db, root);
      if ("warm".equals(mode)) {
        verifyWarm(db, root);
        return;
      }
      fault(db, mode);
      requireRollback(db, root);
      execute(db, "DROP TRIGGER detail_fault");
      verifyWarm(db, root);
      System.out.println("DETAIL_IMPORT_ROLLBACK " + mode);
    }
  }

  private static void seed(Database db, Path root) throws Exception {
    execute(db, """
        CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Name TEXT,Name_cn TEXT,IconPath TEXT,
          EquipInfo_MeshPaths TEXT,ItemLevel TEXT,Grade TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_EquipPart TEXT,
          EquipInfo_BaseStatusId TEXT,DropModelCategory TEXT,EquipInfo_Status_key TEXT,
          EquipInfo_Status_value TEXT,src_file TEXT)
        """, """
        INSERT INTO ItemInfo VALUES
          (100,'owned-a','source A','甲','icon-a','mesh-a','12','LOW','A','HEAD','base-a','drop-a','AttackPower','1.5','owned.xml'),
          (101,'owned-b','source B','乙','icon-b','mesh-b','23','HIGH','B','MAIN_WEAPON','base-b','drop-b','AttackPower','5.25','owned.xml'),
          (102,'owned-c','source C','丙','icon-c',NULL,'34','MIDDLE','C','HEAD',NULL,'drop-c','Other','8.0','owned.xml'),
          (103,'ineligible',NULL,NULL,NULL,NULL,'8','LOW',NULL,NULL,NULL,NULL,NULL,NULL,'owned.xml')
        """);
    EquipmentMigration.apply(db, root.toString());
    execute(db, "UPDATE item_detail SET name_cn='local kept',note='custom' WHERE equip_id=100",
        "DELETE FROM item_detail WHERE equip_id IN (101,102)");
  }

  private static void fault(Database db, String mode) throws Exception {
    String action = switch (mode) {
      case "ignore" -> "SELECT RAISE(IGNORE);";
      case "rewrite" -> "UPDATE item_detail SET item_def_id='wrong' WHERE equip_id=102;";
      case "numeric" -> "UPDATE item_detail SET attack_power=8.0 WHERE equip_id=102;";
      case "cross-new" -> "UPDATE item_detail SET name_cn='wrong' WHERE equip_id=101;";
      case "move" -> "UPDATE item_detail SET equip_id=999 WHERE equip_id=102;";
      default -> throw new IllegalArgumentException(mode);
    };
    String phase = mode.equals("ignore") ? "BEFORE" : "AFTER";
    execute(db, "CREATE TRIGGER detail_fault " + phase + " INSERT ON item_detail "
        + "WHEN NEW.equip_id=102 BEGIN " + action + " END");
  }

  private static void requireRollback(Database db, Path root) throws Exception {
    expectSqlRollback(db, root, "equipment detail import reported incomplete row as success");
    check(count(db, "SELECT count(*) FROM item_detail WHERE equip_id IN (101,102,999)") == 0,
        "partial detail rows committed");
    check(count(db, "SELECT count(*) FROM item_detail WHERE equip_id=100 AND name_cn='local kept' "
        + "AND note='custom'") == 1, "local customization changed");
  }

  private static void verifyWarm(Database db, Path root) throws Exception {
    for (int boot = 0; boot < 3; boot++) {
      EquipmentMigration.apply(db, root.toString());
      check(count(db, "SELECT count(*) FROM item_detail WHERE equip_id=100 AND name_cn='local kept' "
          + "AND note='custom'") == 1, "local customization lost");
      check(count(db, "SELECT count(*) FROM item_detail WHERE equip_id=101 AND item_def_id='owned-b'"
          + " AND item_level=23 AND grade='HIGH' AND attack_power=5.25 AND name_cn='乙'") == 1,
          "authored item wrong");
      check(count(db, "SELECT count(*) FROM item_detail WHERE equip_id=102 AND item_def_id='owned-c'"
          + " AND item_level=34 AND grade='MIDDLE' AND mesh_path IS NULL AND attack_power IS NULL") == 1,
          "null projection wrong");
      check(count(db, "SELECT count(*) FROM item_detail WHERE equip_id IN (100,101,102,103,999)") == 3,
          "wrong exact target row count");
    }
    System.out.println("DETAIL_IMPORT_WARM exact three boots and preserved custom row");
  }
}

/** Only the transport of the equipment test receipts is shared; each domain owns its value assertions. */
final class EquipmentImportFixture {
  private EquipmentImportFixture() {}

  static void expectSqlRollback(Database database, Path root, String message) {
    try {
      EquipmentMigration.apply(database, root.toString());
    } catch (IllegalStateException failure) {
      if (failure.getCause() instanceof java.sql.SQLException) {
        return;
      }
      throw failure;
    }
    throw new AssertionError(message);
  }

  static void execute(Database db, String... sql) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String command : sql) {
        statement.execute(command);
      }
    }
  }

  static int count(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      if (!row.next()) {
        throw new AssertionError("equipment fixture count returned no row");
      }
      return row.getInt(1);
    }
  }

  static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
