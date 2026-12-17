/*
 * 【模块职责】在临时空库验证装备投影补洞、旧槽位迁移及导入失败原子性。
 * 【上游入口与下游输出】从 main 调用正式启动迁移；仅输出已核实的数据量，不使用现有角色。
 * 【线程模型与不变量】每次只在新建子目录的私有 SQLite 上执行，重复启动不得改变自定义行或已有物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留中间缺行、无行号及无隐式 rowid 三种对照，禁止跳过失败。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

public final class ZenithEquipmentProjectionCheck {
  private ZenithEquipmentProjectionCheck() {}

  private static void expect(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void execute(Database db, String... commands) throws SQLException {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      for (String sql : commands) {
        statement.execute(sql);
      }
    }
  }

  private static int read(Database db, String sql) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      expect(row.next(), "no result");
      return row.getInt(1);
    }
  }

  private static void expectDetails(Database db, int expected) throws SQLException {
    expect(read(db, "SELECT count(*) FROM item_detail") == expected, "detail count");
    String existing = "SELECT count(*) FROM item_detail WHERE equip_id=5 AND note='custom'";
    expect(read(db, existing) == 1, "existing detail was replaced");
  }

  private static void keyed(Database db, Path resources, String suffix) throws SQLException {
    execute(db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_EquipPart TEXT)" + suffix,
        "INSERT INTO ItemInfo VALUES(5,'original','HEAD'),(70,'second','FOOT')");
    EquipmentMigration.apply(db, resources.toString());
    execute(db,
        "UPDATE item_detail SET note='custom' WHERE equip_id=5",
        "INSERT INTO ItemInfo VALUES (20,'middle','HAND'),(21,'', 'HEAD'),(22,'plain',NULL)");
    EquipmentMigration.apply(db, resources.toString());
    expectDetails(db, 3);
    execute(db, "DELETE FROM item_detail WHERE equip_id=20");
    EquipmentMigration.apply(db, resources.toString());
    expectDetails(db, 3);
    execute(db, "UPDATE ItemInfo SET Id='replaced-in-source' WHERE row_id=5");
    EquipmentMigration.apply(db, resources.toString());
    expectDetails(db, 3);
    expect(read(db, "SELECT count(*) FROM item_detail WHERE item_def_id='original'") == 1,
        "existing definition should not change");
  }

  private static void atomic(Database db, Path resources) throws SQLException {
    execute(db,
        "INSERT INTO ItemInfo VALUES(31,'safe','HAND'),(32,'halt','HEAD')",
        "CREATE TRIGGER stop_detail BEFORE INSERT ON item_detail WHEN NEW.equip_id=32 "
            + "BEGIN SELECT RAISE(ABORT,'test rollback'); END");
    try {
      EquipmentMigration.apply(db, resources.toString());
      throw new AssertionError("rejected detail was treated as a success");
    } catch (IllegalStateException expected) {
      expect(expected.getCause() instanceof SQLException, "wrong failure");
      expect(expected.getCause().getMessage().contains("test rollback"), "wrong constraint");
    }
    expectDetails(db, 3);
    execute(db, "DROP TRIGGER stop_detail");
    EquipmentMigration.apply(db, resources.toString());
    expectDetails(db, 5);
  }

  private static void partial(Database db, Path resources) throws SQLException {
    execute(db, "CREATE TABLE ItemInfo(Id TEXT, EquipInfo_EquipPart TEXT)",
        "INSERT INTO ItemInfo VALUES('unnumbered','HEAD')");
    for (int pass = 0; pass < 3; pass++) {
      EquipmentMigration.apply(db, resources.toString());
      expect(read(db, "SELECT count(*) FROM item_detail") == 0, "assigned an anonymous key");
    }
  }

  private static void slots(Database db) throws SQLException {
    execute(db,
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY, equip_tab TEXT NOT NULL,"
            + "tab_index INTEGER NOT NULL,slot_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,"
            + "enabled INTEGER NOT NULL DEFAULT 0,UNIQUE(tab_index,slot_index))",
        "INSERT INTO equipment_slot_map VALUES('HEAD','BASIC',0,1,'EQUIPMENT_TAB',0)");
    EquipmentActionMigration.apply(db);
    EquipmentActionMigration.apply(db);
    expect(read(db, "SELECT count(*) FROM equipment_slot_map") == 22, "expected all slots");
    expect(read(db, "SELECT enabled FROM equipment_slot_map WHERE slot='HEAD'") == 0, "local slot changed");
    String gates = "SELECT count(*) FROM equipment_slot_map WHERE required_unlock IN ('BELT','BELTACC')";
    expect(read(db, gates) == 2, "missing unlock mapping");
  }

  private static void optionalIndexes(Database db) throws SQLException {
    execute(db,
        "CREATE TABLE class_skill(class_code TEXT,source TEXT,sort_idx INTEGER)",
        "CREATE TABLE idx_class_skill_code_src(test_conflict INTEGER)",
        "CREATE TABLE Skill(ownerclasstype TEXT)",
        "CREATE TABLE Npc(Rank TEXT)",
        "CREATE TABLE StageInfo(unrelated TEXT)");
    GameplayMigration.ensureHotQueryIndexes(db);
    String count = "SELECT count(*) FROM sqlite_master WHERE type='index' AND name "
        + "IN ('idx_class_skill_code_src','idx_skill_owner_class','idx_stageinfo_type','idx_npc_rank')";
    expect(read(db, count) == 2, "an unavailable optional index interrupted the next one");
    execute(db, "DROP TABLE idx_class_skill_code_src", "ALTER TABLE StageInfo ADD COLUMN StageType TEXT");
    GameplayMigration.ensureHotQueryIndexes(db);
    GameplayMigration.ensureHotQueryIndexes(db);
    expect(read(db, count) == 4, "later schema recovery missed an index");
  }

  public static void main(String[] args) throws Exception {
    expect(args.length == 1, "expected dedicated workspace");
    var work = Files.createTempDirectory(Path.of(args[0]), "projection-");
    var resources = Files.createDirectory(work.resolve("resources"));
    for (String suffix : new String[] {"", " WITHOUT ROWID"}) {
      var folder = Files.createTempDirectory(work, "keyed-");
      try (var db = new Database(folder.resolve("only.db").toString())) {
        keyed(db, resources, suffix);
        atomic(db, resources);
        slots(db);
      }
    }
    try (var db = new Database(work.resolve("partial.db").toString())) {
      partial(db, resources);
      optionalIndexes(db);
    }
    System.out.println("projection: 2 keyed schemas; 2 transaction failures; 2 slot upgrades;"
        + " partial x3; indexes 2/4 -> 4/4");
  }
}
