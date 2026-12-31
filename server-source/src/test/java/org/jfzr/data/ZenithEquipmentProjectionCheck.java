/* 【模块职责】在临时空库验证装备投影补洞、旧槽位迁移及导入失败原子性。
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

  private static String factorXml(String value, boolean withRetired) {
    String extra = withRetired
        ? "<item><key type='wstring' value='Retired'/><value type='float' value='6'/></item>" : "";
    return "<allm><ItemStatusByLevel><Status><item><key type='int' value='1'/><value>"
        + "<item><key type='wstring' value='Attack'/><value type='float' value='" + value + "'/></item>"
        + "<item><key type='wstring' value='Defense'/><value type='int' value='100'/></item>"
        + extra + "</value></item></Status></ItemStatusByLevel></allm>";
  }

  private static void levelSources(Database db, Path resources) throws Exception {
    Path directory = Files.createDirectories(resources.resolve("Common/Database"));
    Path source = directory.resolve("ItemStatusByLevel.xml");
    Files.writeString(source, factorXml("7", true));
    var timestamp = Files.getLastModifiedTime(source);
    EquipmentMigration.apply(db, resources.toString());
    String origin = "SELECT count(*) FROM equipment_level_status WHERE level=1 AND ";
    expect(read(db, origin + "status_key='Attack' AND factor=7") == 1, "initial factor");
    execute(db, "INSERT INTO equipment_level_status VALUES(1,'LocallyAdded',13,'custom')");
    Files.writeString(source, factorXml("9", true));
    Files.setLastModifiedTime(source, timestamp);
    EquipmentMigration.apply(db, resources.toString());
    expect(read(db, origin + "status_key='Attack' AND factor=9") == 1, "same-size same-time edit was ignored");
    expect(read(db, origin + "status_key='Defense' AND factor=100") == 1, "explicit integer factor was lost");
    Files.writeString(source, factorXml("9", false));
    EquipmentMigration.apply(db, resources.toString());
    expect(read(db, origin + "status_key='Retired'") == 0, "removed source row survived");

    Files.writeString(source, factorXml("1", false)
        .replace("</Status>", "<value type='float' value='100'/></Status>"));
    expectFactorParseFailure(db, resources);
    expect(read(db, origin + "status_key='Attack' AND factor=9") == 1, "orphan value replaced a valid row");
    Files.writeString(source, "<allm><unclosed>");
    expectFactorParseFailure(db, resources);
    expect(read(db, origin + "status_key='Attack' AND factor=9") == 1, "parse failure was not atomic");
    expect(read(db, origin + "status_key='LocallyAdded' AND factor=13") == 1, "non-source row erased");
    Files.writeString(source, factorXml("9", false));
    EquipmentMigration.apply(db, resources.toString());
    expect(read(db, origin + "status_key='Attack' AND factor=9") == 1, "ordinary repeat failed");
  }

  private static void verifyReloadedFactor(Database database, Path resources, String mode) throws Exception {
    Path source = Files.createDirectories(resources.resolve("Common/Database")).resolve("ItemStatusByLevel.xml");
    Files.writeString(source, factorXml("7", true));
    EquipmentMigration.apply(database, resources.toString());
    String stat = "SELECT count(*) FROM equipment_level_status WHERE level=1 AND ";
    if (mode.equals("override")) {
      execute(database, "UPDATE equipment_level_status SET factor=42,source='local-tuning' WHERE status_key='Attack'");
      Files.writeString(source, factorXml("9", false).replace("value='100'", "value='103'"));
      EquipmentMigration.apply(database, resources.toString());
      expect(read(database, stat + "status_key='Attack' AND factor=42 AND source='local-tuning'") == 1,
          "reimport replaced a locally maintained override at the same level and status key");
      expect(read(database, stat + "status_key='Defense' AND factor=103") == 1, "valid update was lost");
      expect(read(database, stat + "status_key='Retired'") == 0, "retired imported row survived");
      return;
    }
    expect(mode.equals("finite"), "expected override or finite");
    String originalReceipt = levelFactorReceipt(database);
    for (String number : new String[] {"Infinity", "-Infinity", "1e999"}) {
      Files.writeString(source, factorXml(number, false));
      expectFactorParseFailure(database, resources);
      expect(read(database, stat + "status_key='Attack' AND factor=7") == 1,
          "invalid reimport changed a valid factor");
      expect(originalReceipt.equals(levelFactorReceipt(database)),
          "invalid reimport changed the previous source receipt");
    }
    Files.writeString(source, factorXml("9.25", false));
    EquipmentMigration.apply(database, resources.toString());
    expect(read(database, stat + "status_key='Attack' AND factor=9.25") == 1, "a valid retry failed");
  }

  private static String levelFactorReceipt(Database database) throws SQLException {
    try (var connection = database.open();
        var statement = connection.createStatement();
        var row = statement.executeQuery("SELECT value FROM equipment_meta WHERE key='level-factor-source'")) {
      expect(row.next(), "original source receipt missing");
      return row.getString(1);
    }
  }

  private static void expectFactorParseFailure(Database db, Path resources) {
    try {
      EquipmentMigration.apply(db, resources.toString());
      throw new AssertionError("broken source overwrote legitimate state");
    } catch (IllegalStateException expected) {
      expect(expected.getCause() instanceof javax.xml.stream.XMLStreamException, "wrong parse failure");
    }
  }

  private static void stockLevelFactors(Path resources, Path work) throws Exception {
    expect(Files.isRegularFile(resources.resolve("Common/Database/ItemStatusByLevel.xml")), "missing stock XML");
    Files.createDirectory(work);
    try (var db = new Database(work.resolve("only.db").toString())) {
      for (int pass = 0; pass < 7; pass++) {
        long before = System.nanoTime();
        EquipmentMigration.apply(db, resources.toString());
        long micros = (System.nanoTime() - before) / 1_000;
        int count = read(db, "SELECT count(*) FROM equipment_level_status WHERE source='ItemStatusByLevel.xml'");
        expect(count > 0, "no authoritative factors");
        System.out.println("stock factors pass=" + pass + " rows=" + count + " migration_us=" + micros);
      }
    }
  }

  private static void repairFactorKeys(Database database, Path resources, boolean legacy) throws Exception {
    Path source = Files.createDirectories(resources.resolve("Common/Database")).resolve("ItemStatusByLevel.xml");
    Files.writeString(source, factorXml("7", true));
    EquipmentMigration.apply(database, resources.toString());
    execute(database, "DELETE FROM equipment_level_status WHERE status_key='Defense'",
        "UPDATE equipment_level_status SET factor=42 WHERE status_key='Attack'",
        "INSERT INTO equipment_level_status VALUES(1,'Local',13,'custom')");
    if (legacy) {
      execute(database, "DELETE FROM equipment_meta WHERE key='level-factor-keys'");
    }
    EquipmentMigration.apply(database, resources.toString());
    String stat = "SELECT count(*) FROM equipment_level_status WHERE level=1 AND ";
    expect(read(database, stat + "status_key='Defense' AND factor=100") == 1, "missing factor not repaired");
    expect(read(database, stat + "status_key='Attack' AND factor=42") == 1, "local value rewritten");
    expect(read(database, stat + "status_key='Local' AND factor=13") == 1, "local row lost");
    EquipmentMigration.apply(database, resources.toString());
    expect(read(database, "SELECT count(*) FROM equipment_level_status") == 4, "repeat duplicated a factor");
  }

  private static String factorFault(String mode) {
    return switch (mode) {
      case "insert-ignore" -> "BEFORE INSERT ON equipment_level_status WHEN NEW.status_key='Defense' "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "rewrite" -> "AFTER INSERT ON equipment_level_status WHEN NEW.status_key='Defense' "
          + "BEGIN UPDATE equipment_level_status SET factor=999 WHERE status_key='Defense'; END";
      case "delete-ignore" -> "BEFORE DELETE ON equipment_level_status WHEN OLD.status_key='Retired' "
          + "BEGIN SELECT RAISE(IGNORE); END";
      case "receipt-ignore" -> "BEFORE UPDATE ON equipment_meta WHEN NEW.key='level-factor-source' "
          + "BEGIN SELECT RAISE(IGNORE); END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static void rejectIncompleteFactors(Database database, Path resources, String mode) throws Exception {
    Path source = Files.createDirectories(resources.resolve("Common/Database")).resolve("ItemStatusByLevel.xml");
    Files.writeString(source, factorXml("7", true));
    EquipmentMigration.apply(database, resources.toString());
    String previousReceipt = levelFactorReceipt(database);
    execute(database, "INSERT INTO equipment_level_status VALUES(1,'Local',13,'custom')",
        "CREATE TRIGGER factor_fault " + factorFault(mode));
    Files.writeString(source, factorXml("9.25", false).replace("value='100'", "value='103'"));
    try {
      EquipmentMigration.apply(database, resources.toString());
      throw new AssertionError("incomplete projection reported success: " + mode);
    } catch (IllegalStateException rejected) {
      expect(rejected.getCause() instanceof SQLException, "wrong write failure");
    }
    String stat = "SELECT count(*) FROM equipment_level_status WHERE level=1 AND ";
    expect(read(database, stat + "status_key='Attack' AND factor=7") == 1, "prior attack lost");
    expect(read(database, stat + "status_key='Defense' AND factor=100") == 1, "prior defense lost");
    expect(read(database, stat + "status_key='Retired'") == 1, "prior retired row lost");
    expect(previousReceipt.equals(levelFactorReceipt(database)), "prior receipt changed");
    execute(database, "DROP TRIGGER factor_fault");
    EquipmentMigration.apply(database, resources.toString());
    expect(read(database, stat + "status_key='Attack' AND factor=9.25") == 1, "retry attack");
    expect(read(database, stat + "status_key='Defense' AND factor=103") == 1, "retry defense");
    expect(read(database, stat + "status_key='Retired'") == 0, "retry retired");
    expect(read(database, stat + "status_key='Local' AND factor=13") == 1, "local row lost");
    expect(!previousReceipt.equals(levelFactorReceipt(database)), "retry receipt not refreshed");
    EquipmentMigration.apply(database, resources.toString());
    expect(read(database, "SELECT count(*) FROM equipment_level_status") == 3, "repeat duplicated a factor");
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && args[0].equals("--factor-fault")) {
      Path only = Files.createDirectory(Path.of(args[1]));
      try (var database = new Database(only.resolve("private.sqlite").toString())) {
        if (args[2].equals("missing") || args[2].equals("legacy-missing")) {
          repairFactorKeys(database, only.resolve("resources"), args[2].equals("legacy-missing"));
        } else {
          rejectIncompleteFactors(database, only.resolve("resources"), args[2]);
        }
      }
      System.out.println("FACTOR_FAULT " + args[2] + " passed");
      return;
    }
    if (args.length == 3 && args[0].equals("--stock-level-factors")) {
      stockLevelFactors(Path.of(args[1]), Path.of(args[2]));
      return;
    }
    if (args.length == 3 && args[0].equals("--factor-reload")) {
      Path only = Files.createDirectory(Path.of(args[1]));
      try (var database = new Database(only.resolve("private.sqlite").toString())) {
        verifyReloadedFactor(database, only.resolve("resources"), args[2]);
      }
      System.out.println("FACTOR_RELOAD " + args[2] + " passed");
      return;
    }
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
    try (var db = new Database(work.resolve("level-factors.db").toString())) {
      levelSources(db, resources);
    }
    for (String mode : new String[] {"override", "finite"}) {
      try (var database = new Database(work.resolve("checked-" + mode + ".db").toString())) {
        verifyReloadedFactor(database, work.resolve(mode), mode);
      }
    }
    GameplayHotIndexRegression.runAll();
    System.out.println("level factors: same-size/same-time reload; retired row pruned;"
        + " rollback; custom preserved");
    System.out.println("projection: 2 keyed schemas; 2 transaction failures; 2 slot upgrades;"
        + " partial x3; indexes 2/4 -> 4/4");
  }
}
