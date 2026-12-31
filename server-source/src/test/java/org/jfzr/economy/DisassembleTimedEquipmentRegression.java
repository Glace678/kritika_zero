/* 【模块职责】离线验证非恢复库模式下 DisassembleService.read 禁止任何非空 expire_time 限时装备进入分解。
 * 【上游入口与下游输出】构建隔离临时 SQLite 库与公式目录，直接驱动 DisassembleService.execute 并核验库存/金币/材料。
 * 【线程模型与不变量】单进程独占临时库；未过期、已过期、空白 expire_time 与混合批次均原子拒绝，永久装备及 Legacy 缺列库正常分解。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 DisassembleService.read 准入条件或限时字段口径后必须重跑本回归。
 */

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class DisassembleTimedEquipmentRegression {
  private static final long OWNER = 1L;
  private static final long INITIAL_GOLD = 50000L;
  private static final String SWORD = "Sword_Timed_Test";
  private static final String MATERIAL = "Material_Ore";
  private static final String BONUS_STONE = "Event_Bind_EnhanceStone";

  private DisassembleTimedEquipmentRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-disassemble-timed-");
    try {
      Path resource = prepareFormulaResource(tempDir.resolve("res"));
      verifyModernNonVaultDatabase(tempDir.resolve("modern.db"), resource);
      verifyLegacyDatabaseWithoutExpireColumn(tempDir.resolve("legacy.db"), resource);
      System.out.println("PASS DisassembleTimedEquipmentRegression modern=true legacy=true");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyModernNonVaultDatabase(Path dbFile, Path resource) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(nonVaultProps()))) {
      require(!SalvageRecoveryVault.enabled(db), "test must run in non-recovery-vault mode");
      seedDatabase(db, true);
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(7));

      // 槽位 0：未过期限时装备（2099-01-01 00:00:00）必须被拒绝且状态零变化。
      assertRejectedUnchanged(db, service, List.of(new DisassembleService.Slot(0, 0)), 5, INITIAL_GOLD, 0);
      // 槽位 1：已过期装备（2000-01-01 00:00:00）必须被拒绝且状态零变化。
      assertRejectedUnchanged(db, service, List.of(new DisassembleService.Slot(0, 1)), 5, INITIAL_GOLD, 0);
      // 槽位 2：仅含空白字符的 expire_time 必须按非空严格拒绝且状态零变化。
      assertRejectedUnchanged(db, service, List.of(new DisassembleService.Slot(0, 2)), 5, INITIAL_GOLD, 0);
      // 混合批次（永久装备 + 未过期限时装备）必须整批原子拒绝，永久装备不被消耗。
      assertRejectedUnchanged(
          db,
          service,
          List.of(new DisassembleService.Slot(0, 3), new DisassembleService.Slot(0, 0)),
          5,
          INITIAL_GOLD,
          0);

      // 槽位 3（expire_time IS NULL）与槽位 4（expire_time=''）均为永久装备，必须正常分解。
      var result = service.execute(
          OWNER, List.of(new DisassembleService.Slot(0, 3), new DisassembleService.Slot(0, 4)));
      require(result.removed().size() == 2, "permanent NULL and empty expire_time gear must disassemble");
      require(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id IN (104,105)") == 0,
          "disassembled permanent gear rows must be deleted");
      require(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id IN (101,102,103)") == 3,
          "rejected timed gear rows must remain intact");
      require(queryLong(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == INITIAL_GOLD - 200L,
          "gold must deduct fee for 2 permanent items only");
      require(queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?", MATERIAL) == 4,
          "disassembling 2 permanent items must grant 4 Material_Ore");
    }
  }

  private static void verifyLegacyDatabaseWithoutExpireColumn(Path dbFile, Path resource) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(nonVaultProps()))) {
      require(!SalvageRecoveryVault.enabled(db), "legacy test must run in non-recovery-vault mode");
      seedDatabase(db, false);
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(7));

      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
      require(result.removed().size() == 1, "legacy DB without expire_time column must disassemble gear");
      require(queryLong(db, "SELECT count(*) FROM character_inventory WHERE id=201") == 0,
          "legacy gear row must be consumed");
      require(queryLong(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == INITIAL_GOLD - 100L,
          "legacy disassemble must deduct fee");
      require(queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?", MATERIAL) == 2,
          "legacy disassemble must grant 2 Material_Ore");
    }
  }

  private static void assertRejectedUnchanged(
      Database db,
      DisassembleService service,
      List<DisassembleService.Slot> slots,
      long expectedGearCount,
      long expectedGold,
      long expectedMaterial) throws Exception {
    expectIllegalArgument(
        () -> service.execute(OWNER, slots),
        "Not an eligible bag equipment");
    require(queryLong(db, "SELECT count(*) FROM character_inventory WHERE item_id=?", SWORD) == expectedGearCount,
        "rejected disassemble must not alter equipment inventory");
    require(queryLong(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == expectedGold,
        "rejected disassemble must not alter gold");
    require(queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?", MATERIAL)
        == expectedMaterial,
        "rejected disassemble must not grant materials");
  }

  private static Path prepareFormulaResource(Path resDir) throws Exception {
    Path formulaDir = resDir.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    Files.writeString(formulaDir.resolve("PriceTable.lua"), "-- empty\n");
    Files.writeString(formulaDir.resolve("GetPrice.lua"), "function GetSellPrice(l, g) return 100 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l, g) return 100 end\n");
    Files.writeString(formulaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l, g) return 'Break_Test' end\n");
    return resDir;
  }

  private static void seedDatabase(Database db, boolean withExpireTime) throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      createSchema(sql, withExpireTime);
      seedCatalog(sql);
      seedInventory(sql, withExpireTime);
    }
  }

  private static void createSchema(Statement sql, boolean withExpireTime) throws SQLException {
    String expireDef = withExpireTime ? "expire_time TEXT," : "";
    sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
    sql.execute("CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    sql.execute("""
        CREATE TABLE ItemInfo(
          row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT,
          MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL,
          EquipInfo_EquipPart TEXT, ItemLevel TEXT, Disassemblable TEXT
        )
        """);
    sql.execute("CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT,"
        + "item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT,"
        + "grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT,"
        + "enhance_level INT DEFAULT 0, option_choice TEXT," + expireDef + "created_at TEXT)");
    sql.execute("CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
    sql.execute("CREATE TABLE p3_worn(character_id INT, tab INT, slot INT, instance INT)");
    sql.execute("CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    sql.execute("CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    sql.execute("CREATE TABLE ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    sql.execute("CREATE TABLE DisassemblyOutput(row_id INTEGER PRIMARY KEY, _parent_row_id INT, _parent_table TEXT, _ordinal INT, ItemId TEXT, QuantityRange TEXT)");
  }

  private static void seedCatalog(Statement sql) throws SQLException {
    sql.execute("INSERT INTO game_character VALUES(1, 40, " + INITIAL_GOLD + ")");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'" + SWORD + "','EQUIPMENT_TAB',1,0,'RARE',100.0,'MAIN_WEAPON','40','true'),"
        + "(2,'" + MATERIAL + "','MATERIAL_TAB',99,0,'LOW',0.0,'','10','false'),"
        + "(3,'" + BONUS_STONE + "','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','false')");
    sql.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'Break_Test')");
    sql.execute("INSERT INTO DisassemblyOutput VALUES(1,1,'ItemDisassemblyInfo',1,'" + MATERIAL + "','(2,2)')");
  }

  private static void seedInventory(Statement sql, boolean withExpireTime) throws SQLException {
    if (withExpireTime) {
      sql.execute("INSERT INTO character_inventory("
          + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
          + "grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
          + "(101,1,0,0,9101,0,'" + SWORD + "',1,'RARE',100.0,1,0,0,0,'2099-01-01 00:00:00'),"
          + "(102,1,1,1,9102,0,'" + SWORD + "',1,'RARE',100.0,1,0,0,0,'2000-01-01 00:00:00'),"
          + "(103,1,2,2,9103,0,'" + SWORD + "',1,'RARE',100.0,1,0,0,0,'   '),"
          + "(104,1,3,3,9104,0,'" + SWORD + "',1,'RARE',100.0,1,0,0,0,NULL),"
          + "(105,1,4,4,9105,0,'" + SWORD + "',1,'RARE',100.0,1,0,0,0,'')");
      return;
    }
    sql.execute("INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
        + "(201,1,0,0,9201,0,'" + SWORD + "',1,'RARE',100.0,1,0,0,0)");
  }

  private static Properties nonVaultProps() {
    var props = new Properties();
    props.setProperty("solo.enabled", "false");
    return props;
  }

  private static long queryLong(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "missing scalar result");
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String expectedMessage) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expectedMessage.equals(expected.getMessage()),
          "expected '" + expectedMessage + "' but got '" + expected.getMessage() + "'");
      return;
    }
    throw new AssertionError("expected IllegalArgumentException: " + expectedMessage);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
