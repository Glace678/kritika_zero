/* 【模块职责】离线回归验证 DisassembleService.read 优先采用实例品级 v.grade 参与分解报价与配方查表。
 * 【上游入口与下游输出】构造隔离 SQLite 临时库与 resource-minimal Lua 公式，驱动 DisassembleService.execute 校验费用与产出。
 * 【线程模型与不变量】单进程独占临时库；非空实例品级覆盖模板品级，NULL/空串/空白及缺列旧库稳定回退至 ItemInfo.Grade。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 DisassembleService.read/gradeProjection 后必须重跑本回归并核对 Lua 公式零偏差。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.random.RandomGenerator;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.SalvageFormulas;

public final class L134DisassembleInstanceGradeTest {
  private static final long OWNER = 1L;
  private static final int ITEM_LEVEL = 75;
  private static final String ARTIFACT_ID = "EQ_ARTIFACT_Test_75_01";
  private static final String MAT_LOW = "Mat_Low_Shard";
  private static final String MAT_LEGENDARY = "Mat_Legendary_Shard";
  private static final String MAT_RARE = "Mat_Rare_Shard";
  private static final long START_GOLD = 500_000L;

  private L134DisassembleInstanceGradeTest() {}

  public static void main(String[] args) throws Exception {
    Path resource = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("jfzr-l134-disassemble-grade-");
    var formulas = new SalvageFormulas(resource);

    verifyInstanceGradeOverride(tempDir.resolve("instance-override.db"), formulas);
    verifyTrimmedInstanceGrade(tempDir.resolve("trimmed-grade.db"), formulas);
    verifyBlankAndNullFallbacks(tempDir.resolve("fallback-grades.db"), formulas);
    verifyFixedGradeUnchanged(tempDir.resolve("fixed-grade.db"), formulas);
    verifyLegacySchemaWithoutGradeColumn(tempDir.resolve("legacy-no-grade.db"), formulas);

    System.out.println(
        "PASS L134DisassembleInstanceGradeTest instanceOverride=true trimmedGrade=true "
            + "blankAndNullFallbacks=true fixedGradeUnchanged=true legacyNoGradeColumn=true");
  }

  private static void verifyInstanceGradeOverride(Path dbFile, SalvageFormulas formulas)
      throws Exception {
    var expectedLow = quoteFor(formulas, "LOW");
    var expectedLegendary = quoteFor(formulas, "LEGENDARY");
    require("Break_LOW_Artifact_01".equals(expectedLow.outputKey()),
        "expected LOW artifact recipe key, got " + expectedLow.outputKey());
    require("Break_LEGENDARY_Artifact_01".equals(expectedLegendary.outputKey()),
        "expected LEGENDARY artifact recipe key, got " + expectedLegendary.outputKey());
    require(expectedLegendary.fee() != expectedLow.fee(),
        "expected distinct fees between LOW and LEGENDARY grades");

    try (Database db = openDb(dbFile, true)) {
      seedBaseCatalog(db, "LOW");
      insertEquipment(db, 0, 100001L, "LEGENDARY", true);
      var service = new DisassembleService(db, formulas, fixedRng());
      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));

      require(result.fee() == expectedLegendary.fee(),
          "fee deviation from GetDisassembleFee.lua: expected=" + expectedLegendary.fee()
              + " actual=" + result.fee());
      require(result.wallet() == START_GOLD - expectedLegendary.fee(),
          "wallet mismatch after LEGENDARY disassembly");
      require(grantedQty(result, MAT_LEGENDARY) == 3,
          "expected Break_LEGENDARY_Artifact_01 grant Mat_Legendary_Shard x3");
      require(grantedQty(result, MAT_LOW) == 0,
          "must not grant Break_LOW_Artifact_01 material Mat_Low_Shard");
    }
  }

  private static void verifyTrimmedInstanceGrade(Path dbFile, SalvageFormulas formulas)
      throws Exception {
    var expectedLegendary = quoteFor(formulas, "LEGENDARY");
    try (Database db = openDb(dbFile, true)) {
      seedBaseCatalog(db, "LOW");
      insertEquipment(db, 0, 100002L, "  LEGENDARY  ", true);
      var service = new DisassembleService(db, formulas, fixedRng());
      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));

      require(result.fee() == expectedLegendary.fee(),
          "trimmed instance grade fee mismatch: expected=" + expectedLegendary.fee()
              + " actual=" + result.fee());
      require(grantedQty(result, MAT_LEGENDARY) == 3,
          "trimmed instance grade should hit Break_LEGENDARY_Artifact_01");
      require(grantedQty(result, MAT_LOW) == 0,
          "trimmed instance grade must not fall back to Break_LOW_Artifact_01");
    }
  }

  private static void verifyBlankAndNullFallbacks(Path dbFile, SalvageFormulas formulas)
      throws Exception {
    var expectedLow = quoteFor(formulas, "LOW");
    try (Database db = openDb(dbFile, true)) {
      seedBaseCatalog(db, "LOW");
      insertEquipment(db, 0, 100010L, null, true);
      insertEquipment(db, 1, 100011L, "", true);
      insertEquipment(db, 2, 100012L, "   ", true);
      var service = new DisassembleService(db, formulas, fixedRng());

      for (int slot = 0; slot < 3; slot++) {
        var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, slot)));
        require(result.fee() == expectedLow.fee(),
            "fallback slot " + slot + " fee mismatch: expected=" + expectedLow.fee()
                + " actual=" + result.fee());
        require(grantedQty(result, MAT_LOW) == 1,
            "fallback slot " + slot + " should grant Break_LOW_Artifact_01 Mat_Low_Shard x1");
        require(grantedQty(result, MAT_LEGENDARY) == 0,
            "fallback slot " + slot + " must not grant LEGENDARY material");
      }
    }
  }

  private static void verifyFixedGradeUnchanged(Path dbFile, SalvageFormulas formulas)
      throws Exception {
    var expectedRare = quoteFor(formulas, "RARE");
    require("Break_RARE_Artifact_01".equals(expectedRare.outputKey()),
        "expected RARE artifact recipe key, got " + expectedRare.outputKey());
    try (Database db = openDb(dbFile, true)) {
      seedBaseCatalog(db, "RARE");
      insertEquipment(db, 0, 100020L, "RARE", true);
      var service = new DisassembleService(db, formulas, fixedRng());
      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));

      require(result.fee() == expectedRare.fee(),
          "fixed-grade RARE fee mismatch: expected=" + expectedRare.fee()
              + " actual=" + result.fee());
      require(grantedQty(result, MAT_RARE) == 2,
          "fixed-grade RARE should grant Break_RARE_Artifact_01 Mat_Rare_Shard x2");
    }
  }

  private static void verifyLegacySchemaWithoutGradeColumn(Path dbFile, SalvageFormulas formulas)
      throws Exception {
    var expectedRare = quoteFor(formulas, "RARE");
    try (Database db = openDb(dbFile, false)) {
      seedBaseCatalog(db, "RARE");
      insertEquipment(db, 0, 100030L, null, false);
      try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
        sql.execute(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,durability,stack_count,equipped,"
                + "enhance_level,tab) VALUES(1,0,0,100031,0,'" + MAT_RARE + "',4,100.0,1,0,0,3)");
      }
      var service = new DisassembleService(db, formulas, fixedRng());
      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));

      require(result.fee() == expectedRare.fee(),
          "legacy no-grade-column fee mismatch: expected=" + expectedRare.fee()
              + " actual=" + result.fee());
      require(grantedQty(result, MAT_RARE) == 2,
          "legacy no-grade-column should fall back to template ItemInfo.Grade=RARE");
    }
  }

  private static SalvageFormulas.Quote quoteFor(SalvageFormulas formulas, String grade) {
    return formulas.quote(ARTIFACT_ID, ITEM_LEVEL, grade, "EQUIPMENT_TAB", "ARTIFACT", fixedRng());
  }

  private static RandomGenerator fixedRng() {
    return new RandomGenerator() {
      @Override
      public long nextLong() {
        return 0L;
      }

      @Override
      public double nextDouble() {
        return 0.1;
      }
    };
  }

  private static int grantedQty(DisassembleService.Result result, String itemId) {
    int total = 0;
    for (var grant : result.grants()) {
      if (itemId.equals(grant.item().itemId())) {
        total += grant.added();
      }
    }
    return total;
  }

  private static Database openDb(Path dbFile, boolean withGradeColumn) throws SQLException {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createSchema(sql, withGradeColumn);
    }
    return db;
  }

  private static void createSchema(Statement sql, boolean withGradeColumn) throws SQLException {
    sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY,login TEXT,password_hash TEXT)");
    sql.execute("""
        CREATE TABLE game_character(
          id INTEGER PRIMARY KEY,account_id INTEGER,slot_index INTEGER,
          name TEXT,class_id INTEGER,level INTEGER,gold INTEGER,dia INTEGER DEFAULT 0)
        """);
    String gradeColumn = withGradeColumn ? "grade TEXT," : "";
    sql.execute(
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
            + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
            + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
            + gradeColumn
            + "durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE item_serial_seq(id INTEGER PRIMARY KEY,next_serial INTEGER NOT NULL)");
    sql.execute("INSERT INTO item_serial_seq(id,next_serial) VALUES(1,200010)");
    sql.execute("CREATE TABLE character_equipment(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
    sql.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))");
    sql.execute("CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
    sql.execute("""
        CREATE TABLE ItemInfo(
          row_id INTEGER PRIMARY KEY,Id TEXT,ItemLevel INTEGER,Grade TEXT,
          InventoryTab TEXT,EquipInfo_EquipPart TEXT,Disassemblable TEXT,
          MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,
          src_file TEXT)
        """);
    sql.execute("CREATE TABLE ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
    sql.execute("CREATE TABLE DisassemblyOutput(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,ItemId TEXT,QuantityRange TEXT)");
  }

  private static void seedBaseCatalog(Database db, String templateGrade) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-grade','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'GradeHero',0,75," + START_GOLD + ")");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("INSERT INTO ItemInfo VALUES"
          + "(1,'" + ARTIFACT_ID + "'," + ITEM_LEVEL + ",'" + templateGrade
          + "','EQUIPMENT_TAB','ARTIFACT','true',1,0,100.0,'Item/Artifact.xml'),"
          + "(2,'" + MAT_LOW + "',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml'),"
          + "(3,'" + MAT_LEGENDARY + "',1,'LEGENDARY','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml'),"
          + "(4,'" + MAT_RARE + "',1,'RARE','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml')");
      sql.execute("""
          INSERT INTO ItemDisassemblyInfo VALUES
            (1,'Break_LOW_Artifact_01','ItemDisassemblyInfo.xml'),
            (2,'Break_LEGENDARY_Artifact_01','ItemDisassemblyInfo.xml'),
            (3,'Break_RARE_Artifact_01','ItemDisassemblyInfo.xml')
          """);
      sql.execute("INSERT INTO DisassemblyOutput VALUES"
          + "(1,'ItemDisassemblyInfo','1','0','" + MAT_LOW + "','(1,1)'),"
          + "(2,'ItemDisassemblyInfo','2','0','" + MAT_LEGENDARY + "','(3,3)'),"
          + "(3,'ItemDisassemblyInfo','3','0','" + MAT_RARE + "','(2,2)')");
    }
  }

  private static void insertEquipment(
      Database db, int slotIndex, long serial, String instanceGrade, boolean withGradeColumn)
      throws SQLException {
    String sql = withGradeColumn
        ? "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) VALUES(1,?,?,?,0,?,1,?,100.0,1,0,0,0)"
        : "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,durability,stack_count,equipped,enhance_level,tab) VALUES(1,?,?,?,0,?,1,100.0,1,0,0,0)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, slotIndex);
      ps.setInt(2, slotIndex);
      ps.setLong(3, serial);
      ps.setString(4, ARTIFACT_ID);
      if (withGradeColumn) {
        ps.setString(5, instanceGrade);
      }
      ps.executeUpdate();
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
