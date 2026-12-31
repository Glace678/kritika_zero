// 【模块职责】使用真实SQLite验证普通装备明细只补缺、精确回读、整批回滚。
// 【上下游】普通 EquipmentMigration.apply 入口；使用完全隔离的ItemInfo。
// 【不变量】新行全部成功才提交；已有本地属性不覆盖，去故障后正常重试。
// 【修改指南】故障触发器仅在自造测试库；真实目录另做完整列及索引计划对照。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;

public final class EquipmentDetailImportRegression {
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
    boolean failed = false;
    try {
      EquipmentMigration.apply(db, root.toString());
    } catch (IllegalStateException expected) {
      failed = expected.getCause() instanceof java.sql.SQLException;
    }
    check(failed, "equipment detail import reported incomplete row as success");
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
        var rows = statement.executeQuery(sql)) {
      if (!rows.next()) {
        throw new AssertionError("missing count");
      }
      return rows.getInt(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
