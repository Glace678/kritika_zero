/* 【模块职责】回归验证共享交易托管守卫（附魔/修理/鉴定/重鉴定/强化）与附魔角色等级缺失 fail-closed 判定。
 * 【上游入口与下游输出】独立运行于临时 SQLite 与最小 XML 资源，覆盖 EscrowGuard、EnchantService、RepairAndOptionService 与 EnhanceService。
 * 【线程模型与不变量】所有受拦截写事务均在提交前抛出 IllegalArgumentException 且零落盘回滚；内部钩子 wear 与 clearPendingIfExists 不被误拦。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更交易托管状态枚举或卷轴等级校验逻辑后运行本测试与 L134EnchantGuardTest。
 */
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.RepairAndOptionService;

public final class TradeEscrowAndEnchantLevelGuardRegression {
  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("trade-escrow-enchant-guard-");
    try {
      Path res = seedResources(tmp.resolve("res"));
      testTradeEscrowMatrix(tmp.resolve("escrow-open-init.db"), res, "OPEN", 1L, 2L, "COMMITTED");
      testTradeEscrowMatrix(tmp.resolve("escrow-locked-partner.db"), res, "LOCKED", 2L, 1L, "ROLLED_BACK");
      testEnchantLevelFailClosedMatrix(tmp);
      testEnhanceEscrowCompat(tmp.resolve("enhance-escrow.db"));
      System.out.println("ALL TRADE ESCROW & ENCHANT LEVEL GUARD REGRESSION CHECKS PASSED!");
    } finally {
      deleteRecursive(tmp);
    }
  }

  private static void testTradeEscrowMatrix(
      Path dbPath, Path res, String activeState, long initiatorId, long partnerId, String terminalState)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedEscrowTestDb(db);
      var enchant = new EnchantService(db);
      var repair = new RepairAndOptionService(db, res);

      // Prepare existing enchant on item 102 and pending reidentify on item 103 before opening escrow.
      enchant.applyEnchant(1L, 102L, 201L, 0, new Random(1));
      var staged = repair.reidentifyWithModifiers(
          1L, 0, 2, "Cat_All", new RepairAndOptionService.ReidentifyModifiers("Prot_1", "", Map.of()), 11L);
      check(staged.pending(), "setup should stage a pending reidentify");

      exec(db, "INSERT INTO p12_trade_escrow VALUES('tr-1'," + initiatorId + "," + partnerId + ",'" + activeState + "')");

      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      long scrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201");
      long catBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=202");
      long protBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=203");
      double dur101Before = queryDouble(db, "SELECT durability FROM character_inventory WHERE id=101");
      double dur102Before = queryDouble(db, "SELECT durability FROM character_inventory WHERE id=102");
      long enchantsBefore = queryLong(db, "SELECT COUNT(*) FROM character_item_enchants");
      long statsBefore = queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status");
      long pendingBefore = queryLong(db, "SELECT COUNT(*) FROM pending_reidentify_options");

      assertAllPlayerWritesBlocked(enchant, repair, activeState);

      check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore, "gold unchanged");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == scrollBefore, "scroll unchanged");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=202") == catBefore, "catalyst unchanged");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=203") == protBefore, "protector unchanged");
      check(queryDouble(db, "SELECT durability FROM character_inventory WHERE id=101") == dur101Before, "dur101 unchanged");
      check(queryDouble(db, "SELECT durability FROM character_inventory WHERE id=102") == dur102Before, "dur102 unchanged");
      check(queryLong(db, "SELECT COUNT(*) FROM character_item_enchants") == enchantsBefore, "enchants unchanged");
      check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status") == statsBefore, "stats unchanged");
      check(queryLong(db, "SELECT COUNT(*) FROM pending_reidentify_options") == pendingBefore, "pending unchanged");

      // Internal non-player hooks must remain unblocked during active trade escrow.
      double wornAfter = repair.wear(1L, 104L, RepairAndOptionService.Wear.WEAPON_HIT);
      check(wornAfter < 100.0, "internal wear hook must not be blocked by active trade escrow");
      repair.clearPendingIfExists(1L, 9999L);

      // Transition to terminal state and verify all operations recover cleanly.
      exec(db, "UPDATE p12_trade_escrow SET state='" + terminalState + "' WHERE trade_id='tr-1'");
      assertAllPlayerWritesRecover(enchant, repair);
    }
    System.out.println("PASS [escrow]: state=" + activeState + " -> " + terminalState
        + " (init=" + initiatorId + ", partner=" + partnerId + ")");
  }

  private static void assertAllPlayerWritesBlocked(
      EnchantService enchant, RepairAndOptionService repair, String state) throws Exception {
    expectReject(() -> enchant.applyEnchant(1L, 101L, 201L, 0, new Random(2)), state + " blocks applyEnchant");
    expectReject(() -> enchant.replaceEnchant(1L, 102L, 201L, 0, new Random(3)), state + " blocks replaceEnchant");
    expectReject(() -> enchant.applyEnchantAtSlot(1L, 0, 0, false, 1, 0, 0, new Random(4)),
        state + " blocks applyEnchantAtSlot");
    expectReject(() -> enchant.removeEnchant(1L, 102L, 0), state + " blocks removeEnchant");
    expectReject(() -> repair.repair(1L, 101L), state + " blocks repair");
    expectReject(() -> repair.repairAll(1L), state + " blocks repairAll");
    expectReject(() -> repair.identify(1L, 101L, (Long) null, 21L), state + " blocks identify");
    expectReject(() -> repair.reidentifyBag(1L, 0, 1, "Cat_All", 22L), state + " blocks reidentifyBag");
    expectReject(() -> repair.reidentifyWithModifiers(
        1L, 0, 1, "Cat_All", new RepairAndOptionService.ReidentifyModifiers("", "", Map.of()), 23L),
        state + " blocks reidentifyWithModifiers");
    expectReject(() -> repair.confirmPendingReidentify(1L, 103L, true),
        state + " blocks confirmPendingReidentify");
  }

  private static void assertAllPlayerWritesRecover(EnchantService enchant, RepairAndOptionService repair)
      throws Exception {
    var applied = enchant.applyEnchantAtSlot(1L, 0, 1, false, 1, 0, 0, new Random(31));
    check(applied.targetInventoryId() == 102L, "applyEnchantAtSlot recovers");
    var replaced = enchant.replaceEnchant(1L, 102L, 201L, 0, new Random(32));
    check(replaced.replacedEnchantId() != null, "replaceEnchant recovers");
    check(enchant.removeEnchant(1L, 102L, 0), "removeEnchant recovers");
    var identified = repair.identify(1L, 101L, (Long) null, 33L);
    check(!identified.rolls().isEmpty(), "identify recovers");
    var applied101 = enchant.applyEnchant(1L, 101L, 201L, 0, new Random(34));
    check(applied101.entry().inventoryId() == 101L, "applyEnchant recovers");
    var repairedOne = repair.repair(1L, 101L);
    check(repairedOne.repaired().size() == 1, "repair recovers");
    var repairedAll = repair.repairAll(1L);
    check(!repairedAll.repaired().isEmpty(), "repairAll recovers");
    var confirmed = repair.confirmPendingReidentify(1L, 103L, true);
    check(confirmed != null && confirmed.confirmed(), "confirmPendingReidentify recovers");
    var reidBag = repair.reidentifyBag(1L, 0, 1, "Cat_All", 35L);
    check(!reidBag.rolls().isEmpty(), "reidentifyBag recovers");
    var reidMods = repair.reidentifyWithModifiers(
        1L, 0, 1, "Cat_All", new RepairAndOptionService.ReidentifyModifiers("", "", Map.of()), 36L);
    check(!reidMods.candidateOptions().isEmpty(), "reidentifyWithModifiers recovers");
  }

  private static void testEnchantLevelFailClosedMatrix(Path tmp) throws Exception {
    // 1. Missing both game_character and characters tables.
    try (var db = new Database(tmp.resolve("lvl-no-table.db").toString())) {
      seedEnchantLimitSchema(db, null);
      assertLimitedRejectedUnlimitedAllowed(db, "missing character tables");
    }
    // 2. game_character exists without level column.
    try (var db = new Database(tmp.resolve("lvl-no-col.db").toString())) {
      seedEnchantLimitSchema(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT)");
      exec(db, "INSERT INTO game_character VALUES(1, 1000)");
      assertLimitedRejectedUnlimitedAllowed(db, "missing level column");
    }
    // 3a. game_character has level column, but character row does not exist.
    try (var db = new Database(tmp.resolve("lvl-no-row-gc.db").toString())) {
      seedEnchantLimitSchema(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT)");
      var svc = new EnchantService(db);
      expectReject(() -> svc.applyEnchant(1L, 101L, 201L, 0, new Random(40)),
          "limited scroll must reject when game_character row is missing");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 5,
          "scroll stack preserved when game_character row is missing");
      check(svc.queryEnchants(1L, 101L).isEmpty(), "no enchant written when game_character row is missing");
    }
    // 3b. legacy characters table has level column, but character row does not exist.
    try (var db = new Database(tmp.resolve("lvl-no-row-legacy.db").toString())) {
      seedEnchantLimitSchema(db, "CREATE TABLE characters(id INTEGER PRIMARY KEY, level INT)");
      assertLimitedRejectedUnlimitedAllowed(db, "missing legacy characters row");
    }
    // 4. game_character.level is SQL NULL.
    try (var db = new Database(tmp.resolve("lvl-null.db").toString())) {
      seedEnchantLimitSchema(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT)");
      exec(db, "INSERT INTO game_character VALUES(1, NULL)");
      assertLimitedRejectedUnlimitedAllowed(db, "SQL NULL character level");
    }
    System.out.println("PASS [level]: 缺表/缺列/缺角色行/SQL NULL 全拒绝，无限制卷轴在精简库正常放行");
  }

  private static void assertLimitedRejectedUnlimitedAllowed(Database db, String label) throws Exception {
    var svc = new EnchantService(db);
    expectRejectWithMsg(() -> svc.applyEnchant(1L, 101L, 201L, 0, new Random(41)),
        "Character level unavailable for scroll limit (50,70)",
        "limited scroll (50,70) must reject when " + label);
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 5,
        "limited scroll stack preserved (" + label + ")");
    check(svc.queryEnchants(1L, 101L).isEmpty(),
        "no enchant written on rejection (" + label + ")");

    var okBlank = svc.applyEnchant(1L, 101L, 202L, 0, new Random(42));
    check(okBlank.remainingScrolls() == 4, "blank limit scroll succeeds (" + label + ")");
    var okZero = svc.applyEnchant(1L, 102L, 203L, 0, new Random(43));
    check(okZero.remainingScrolls() == 4, "(0,0) limit scroll succeeds (" + label + ")");
  }

  private static void testEnhanceEscrowCompat(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString()); Connection conn = db.open()) {
      // Missing table -> allowed.
      EnhanceService.assertNoActiveTradeEscrow(conn, 1L);

      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE p12_trade_escrow("
            + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER, partner_id INTEGER, state TEXT)");
        st.execute("INSERT INTO p12_trade_escrow VALUES('e-1', 1, 2, 'OPEN')");
      }
      expectRejectWithMsg(() -> EnhanceService.assertNoActiveTradeEscrow(conn, 1L),
          "Active trade escrow blocks enhancement", "OPEN blocks initiator");
      expectRejectWithMsg(() -> EnhanceService.assertNoActiveTradeEscrow(conn, 2L),
          "Active trade escrow blocks enhancement", "OPEN blocks partner");

      exec(db, "UPDATE p12_trade_escrow SET state='LOCKED' WHERE trade_id='e-1'");
      expectRejectWithMsg(() -> EnhanceService.assertNoActiveTradeEscrow(conn, 1L),
          "Active trade escrow blocks enhancement", "LOCKED blocks initiator");

      exec(db, "UPDATE p12_trade_escrow SET state='COMMITTED' WHERE trade_id='e-1'");
      EnhanceService.assertNoActiveTradeEscrow(conn, 1L);
      exec(db, "UPDATE p12_trade_escrow SET state='ROLLED_BACK' WHERE trade_id='e-1'");
      EnhanceService.assertNoActiveTradeEscrow(conn, 2L);
    }
    System.out.println("PASS [enhance]: EnhanceService.assertNoActiveTradeEscrow 契约与放行兼容");
  }

  private static void seedEscrowTestDb(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT, level INT)");
    exec(db, "CREATE TABLE p12_trade_escrow(trade_id TEXT PRIMARY KEY, initiator_id INT, partner_id INT, state TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT, ItemLevel TEXT, "
        + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
        + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
        + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
        + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
        + "UsableInfo_LimitLevel TEXT, Grade TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
        + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
        + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
        + "option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
    exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
    exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
    exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    exec(db, "INSERT INTO game_character VALUES(1, 50000, 65),(2, 50000, 65)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_Unid','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'false','AttackPower','100','','','','','','','','RARE'),"
        + "(2,'Sword_Id','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true','AttackPower','100','','','','','','','','RARE'),"
        + "(10,'Scroll_Eq','CONSUME_TAB','','','60',0.0,'','','','','ENCHANT','','','(0,0)','(0,0)','(50,70)','RARE'),"
        + "(11,'Cat_All','CONSUME_TAB','','','1',0.0,'','','','','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE'),"
        + "(12,'Prot_1','CONSUME_TAB','','','1',0.0,'','','','','REIDENTIFY_PROTECT','','','(0,0)','(0,0)','(0,0)','RARE')");
    exec(db, "INSERT INTO EnchantInfo VALUES(1,'Scroll_Eq','MAIN_WEAPON')");
    exec(db, "INSERT INTO IncreaseStatus VALUES(1,'EnchantInfo','1','0','AttackPower','ADD','120.0')");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
        + "(101,1,0,0,1001,1,'Sword_Unid',1,'RARE',50.0,1,0,0,'',NULL),"
        + "(102,1,1,1,1002,1,'Sword_Id',2,'RARE',60.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(103,1,2,2,1003,1,'Sword_Id',2,'RARE',70.0,1,0,0,'p3:SDB-identify',NULL),"
        + "(104,1,0,0,1004,1,'Sword_Id',2,'RARE',100.0,1,1,0,'p3:SDB-identify',NULL),"
        + "(201,1,0,0,2001,1,'Scroll_Eq',10,'RARE',0.0,10,0,1,'',NULL),"
        + "(202,1,1,1,2002,1,'Cat_All',11,'RARE',0.0,10,0,1,'','2099-01-01 00:00:00'),"
        + "(203,1,2,2,2003,1,'Prot_1',12,'RARE',0.0,5,0,1,'','2099-01-01 00:00:00')");
    exec(db, "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',104)");
    exec(db, "INSERT INTO equipment_instance_status VALUES(103,'STATUS','NormalOpt',12.0,'p3:SDB-identify')");
  }

  private static void seedEnchantLimitSchema(Database db, String charTableDdl)
      throws Exception {
    if (charTableDdl != null) {
      exec(db, charTableDdl);
    }
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, "
        + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, UsableInfo_LimitLevel TEXT)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, "
        + "slot_index INT, item_id TEXT, item_row_id INT, stack_count INT, equipped INT)");
    exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
    exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_A','RARE','MAIN_WEAPON','60','',''),"
        + "(2,'Scroll_Lim','RARE','','60','ENCHANT','(50,70)'),"
        + "(3,'Scroll_Blank','RARE','','60','ENCHANT',''),"
        + "(4,'Scroll_Zero','RARE','','60','ENCHANT','(0,0)')");
    exec(db, "INSERT INTO EnchantInfo VALUES"
        + "(1,'Scroll_Lim','MAIN_WEAPON'),(2,'Scroll_Blank','MAIN_WEAPON'),(3,'Scroll_Zero','MAIN_WEAPON')");
    exec(db, "INSERT INTO IncreaseStatus VALUES"
        + "(1,'EnchantInfo','1','0','AttackPower','ADD','100.0'),"
        + "(2,'EnchantInfo','2','0','AttackPower','ADD','80.0'),"
        + "(3,'EnchantInfo','3','0','AttackPower','ADD','70.0')");
    exec(db, "INSERT INTO character_inventory VALUES"
        + "(101,1,0,'Sword_A',1,1,0),(102,1,1,'Sword_A',1,1,0),"
        + "(201,1,2,'Scroll_Lim',2,5,0),(202,1,3,'Scroll_Blank',3,5,0),(203,1,4,'Scroll_Zero',4,5,0)");
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyPools.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item></item></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingRun action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void expectRejectWithMsg(ThrowingRun action, String expectedMsg, String label)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(expectedMsg.equals(expected.getMessage()),
          label + " expected msg '" + expectedMsg + "', got '" + expected.getMessage() + "'");
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static double queryDouble(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getDouble(1);
    }
  }

  private static void deleteRecursive(Path path) {
    try (var walk = Files.walk(path)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp directory.
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
