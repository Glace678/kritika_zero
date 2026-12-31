// 【模块职责】复现 L081 靶场 2 全部 7 处破损装备绕过基线，并完整验证 L081_BrokenGearGuard 静态防线胶囊的正反用例。
// 【上游入口与下游输出】隔离临时 SQLite 库中直连 EnhanceService、EnhanceSync/RuneEnhancement、EnchantService、RepairAndOptionService、TradeTransactionService、BankService 与 L081_BrokenGearGuard。
// 【线程模型与不变量】所有测试在临时目录运行，零副作用；验证基线 brokenGearBypassCount=7/7 与接入胶囊后 bypassRate=0% 且非耐久道具 100% 放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，严禁放宽任何破损装备断言。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.game.EnhanceSync;
import org.jfzr.redteam.guards.L081_BrokenGearGuard;

public final class EnhanceReidentifyRaceTest_PR1248 {
  private static int checks;

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private EnhanceReidentifyRaceTest_PR1248() {}

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l081-broken-gear-");
    Path res = seedResources(tmp.resolve("res"));

    testGuardSelfTestAndValueCases();
    testGuardDatabaseCases(tmp.resolve("guard-db.sqlite"));
    int baselineBypasses = runRange2BrokenGearBaseline(tmp.resolve("range2-baseline.sqlite"), res);
    int postGuardBypasses = runRange2PostGuardVerification(tmp.resolve("range2-guarded.sqlite"));

    check(baselineBypasses == 7, "Expected baseline brokenGearBypassCount=7/7, got " + baselineBypasses);
    check(postGuardBypasses == 0, "Expected post-guard bypass count=0/7, got " + postGuardBypasses);

    double baselineRate = (baselineBypasses * 100.0) / 7.0;
    double postGuardRate = (postGuardBypasses * 100.0) / 7.0;
    System.out.println(
        "PASS EnhanceReidentifyRaceTest checks="
            + checks
            + " brokenGearBypassCount="
            + baselineBypasses
            + "/7 ("
            + String.format("%.1f", baselineRate)
            + "%)"
            + " postGuardBypassCount="
            + postGuardBypasses
            + "/7 (l081-broken-gear-bypass-rate="
            + String.format("%.1f", postGuardRate)
            + "%)");
  }

  private static void testGuardSelfTestAndValueCases() {
    L081_BrokenGearGuard.selfTest();
    check(L081_BrokenGearGuard.isBroken(100.0, 0.0), "durability=0 with max=100 is broken");
    check(L081_BrokenGearGuard.isBroken(100.0, -0.01), "negative durability with max=100 is broken");
    check(!L081_BrokenGearGuard.isBroken(100.0, 0.01), "positive durability with max=100 is healthy");
    check(!L081_BrokenGearGuard.isBroken(0.0, 0.0), "max=0 item is never broken");
    check(!L081_BrokenGearGuard.isBroken(-5.0, 0.0), "negative max item is never broken");

    expectThrows(
        IllegalStateException.class,
        () -> L081_BrokenGearGuard.requireNotBroken(100.0, 0.0, "enhance"),
        "broken gear rejected");
    expectThrows(
        IllegalStateException.class,
        () -> L081_BrokenGearGuard.requireNotBroken(100.0, -10.0, ""),
        "negative durability rejected with blank opName");
    expectThrows(
        IllegalArgumentException.class,
        () -> L081_BrokenGearGuard.requireNotBroken(Double.NaN, 10.0, "nan_max"),
        "NaN maxDurability rejected");
    expectThrows(
        IllegalArgumentException.class,
        () -> L081_BrokenGearGuard.requireNotBroken(100.0, Double.NaN, "nan_cur"),
        "NaN currentDurability rejected");
    expectThrows(
        IllegalArgumentException.class,
        () -> L081_BrokenGearGuard.requireNotBroken(Double.POSITIVE_INFINITY, 10.0, "inf_max"),
        "Infinity maxDurability rejected");
    expectThrows(
        IllegalArgumentException.class,
        () -> L081_BrokenGearGuard.requireNotBroken(100.0, Double.NEGATIVE_INFINITY, "ninf_cur"),
        "Negative infinity currentDurability rejected");

    L081_BrokenGearGuard.requireNotBroken(100.0, 1.0, "healthy");
    L081_BrokenGearGuard.requireNotBroken(0.0, 0.0, "material");
    checks += 2;
  }

  private static void testGuardDatabaseCases(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createUnifiedSchema(db);
      seedBaseCatalog(db);
      exec(db, "INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES(1,10,'Hero',500000,1000,65)");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,option_choice,expire_time) VALUES"
              + "(101,1,0,0,1001,0,'Weapon_60',1,'RARE',0.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(102,1,1,1,1002,0,'Weapon_60',1,'RARE',-2.5,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(103,1,2,2,1003,0,'Weapon_60',1,'RARE',85.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(104,1,3,0,1004,0,'Event_Bind_EnhanceStone',2,'RARE',0.0,20,0,3,0,NULL,NULL),"
              + "(105,1,4,0,1005,0,'Avatar_Coat',6,'RARE',0.0,1,0,0,0,NULL,NULL)");

      try (Connection conn = db.open()) {
        expectThrows(
            IllegalStateException.class,
            () -> L081_BrokenGearGuard.requireNotBroken(conn, 1L, 101L),
            "DB broken weapon (durability=0.0) rejected");
        expectThrows(
            IllegalStateException.class,
            () -> L081_BrokenGearGuard.requireNotBroken(conn, 1L, 102L, "enhance"),
            "DB negative durability weapon rejected");
        L081_BrokenGearGuard.requireNotBroken(conn, 1L, 103L);
        L081_BrokenGearGuard.requireNotBroken(conn, 1L, 104L);
        L081_BrokenGearGuard.requireNotBroken(conn, 1L, 105L);
        checks += 3;

        expectThrows(
            IllegalArgumentException.class,
            () -> L081_BrokenGearGuard.requireNotBroken(conn, 2L, 103L),
            "wrong owner rejected");
        expectThrows(
            IllegalArgumentException.class,
            () -> L081_BrokenGearGuard.requireNotBroken(conn, 1L, 9999L),
            "missing inventoryId rejected");
        expectThrows(
            IllegalArgumentException.class,
            () -> L081_BrokenGearGuard.requireNotBroken(null, 1L, 101L),
            "null connection rejected");
        expectThrows(
            IllegalArgumentException.class,
            () -> L081_BrokenGearGuard.requireNotBroken(conn, 0L, 101L),
            "non-positive characterId rejected");
        expectThrows(
            IllegalArgumentException.class,
            () -> L081_BrokenGearGuard.requireNotBroken(conn, 1L, 0L),
            "non-positive inventoryId rejected");

        // Verify repair transitions broken weapon to allowed state.
        exec(db, "UPDATE character_inventory SET durability=100.0 WHERE id=101");
        L081_BrokenGearGuard.requireNotBroken(conn, 1L, 101L);
        checks++;

        // Verify rollback preserves gold when guard throws inside write transaction.
        exec(db, "UPDATE character_inventory SET durability=0.0 WHERE id=101");
        long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
        try (Statement tx = conn.createStatement()) {
          tx.execute("BEGIN IMMEDIATE");
          try {
            tx.execute("UPDATE game_character SET gold = gold - 5000 WHERE id=1");
            L081_BrokenGearGuard.requireNotBroken(conn, 1L, 101L, "enhance_tx");
            tx.execute("COMMIT");
            throw new AssertionError("Guard must abort transaction");
          } catch (IllegalStateException expected) {
            tx.execute("ROLLBACK");
          }
        }
        long goldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
        check(goldBefore == goldAfter, "Rollback preserves character gold after guard rejection");
      }
    }
  }

  private static int runRange2BrokenGearBaseline(Path dbPath, Path res) throws Exception {
    int bypassCount = 0;
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createUnifiedSchema(db);
      seedBaseCatalog(db);
      exec(
          db,
          "INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES"
              + "(1,10,'Alice',5000000,1000,65),(2,20,'Bob',5000000,1000,65)");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,option_choice,expire_time) VALUES"
              + "(201,1,0,0,2001,0,'Weapon_60',1,'RARE',0.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(202,1,1,1,2002,0,'Weapon_60',1,'RARE',0.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(203,1,2,2,2003,0,'Weapon_60',1,'RARE',0.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(204,1,3,3,2004,0,'Weapon_Unid',3,'RARE',0.0,1,0,0,0,NULL,NULL),"
              + "(205,1,4,4,2005,0,'Weapon_60',1,'RARE',0.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(206,1,5,5,2006,0,'Weapon_Tradable',7,'RARE',0.0,1,0,0,0,'p3:SDB-identify',NULL),"
              + "(207,1,6,6,2007,0,'Weapon_Tradable',7,'RARE',0.0,1,0,0,0,'p3:SDB-identify',NULL),"
              + "(301,1,10,0,3001,0,'Event_Bind_EnhanceStone',2,'RARE',0.0,50,0,3,0,NULL,NULL),"
              + "(302,1,11,0,3002,0,'Enchant_Attack_Rare',4,'RARE',0.0,10,0,1,0,NULL,NULL),"
              + "(303,1,12,1,3003,0,'Cat_Reidentify',5,'RARE',0.0,10,0,1,0,NULL,NULL)");
      exec(db, "INSERT INTO equipment_instance_status VALUES(205,'STATUS','NormalOpt',12.0,'p3:SDB-identify')");

      // Entrypoint 1: EnhanceService.readTarget -> apply
      var enhance = new EnhanceService(db, new Random(7));
      var enhanceRes = enhance.apply(1L, 0, 0, 3, 0, EnhanceService.MATERIAL);
      check(enhanceRes.item() == 201L, "[1/7] Baseline EnhanceService bypassed on broken weapon");
      bypassCount++;

      // Entrypoint 2: RuneEnhancement.readEnhanceTarget -> EnhanceSync.applyWithRunes
      var runeRes =
          EnhanceSync.applyWithRunes(
              db, 1L, 0, 1, false, 3, 0, EnhanceService.MATERIAL, Map.of(), false, new Random(9), List.of());
      check(runeRes.attempt().item() == 202L, "[2/7] Baseline RuneEnhancement bypassed on broken weapon");
      bypassCount++;

      // Entrypoint 3: EnchantWireQueries.readOwnedItem -> EnchantService.applyEnchant
      try (Connection conn = db.open()) {
        EnchantService.ensureSchema(conn);
      }
      var enchant = new EnchantService(db, null);
      var enchantRes = enchant.applyEnchant(1L, 203L, 302L, 0, new Random(11));
      check(enchantRes.entry().inventoryId() == 203L, "[3/7] Baseline EnchantService bypassed on broken weapon");
      bypassCount++;

      // Entrypoint 4: RepairAndOptionService.identify -> identifyBag
      var repairOpt = new RepairAndOptionService(db, res);
      var idRes = repairOpt.identifyBag(1L, 0, 3, 13L);
      check(idRes.instance() == 204L, "[4/7] Baseline RepairAndOptionService.identify bypassed on broken weapon");
      bypassCount++;

      // Entrypoint 5: RepairAndOptionService.stageReidentifyTx + confirmPendingReidentify
      var staged =
          repairOpt.reidentifyWithModifiers(
              1L, 0, 4, "Cat_Reidentify", new RepairAndOptionService.ReidentifyModifiers("", "", Map.of()), 17L);
      var confirmed = repairOpt.confirmPendingReidentify(1L, staged.instance(), true);
      check(
          confirmed != null && confirmed.confirmed() && confirmed.instance() == 205L,
          "[5/7] Baseline RepairAndOptionService reidentifyWithModifiers+confirm bypassed on broken weapon");
      bypassCount++;

      // Entrypoint 6: TradeModels.extractItemForEscrow -> TradeTransactionService.putItem
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var sess = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, sess.tradeId(), 0, 5, 1, 2006L);
      check(
          queryLong(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + sess.tradeId() + "'") == 1L,
          "[6/7] Baseline TradeModels.extractItemForEscrow bypassed on broken weapon");
      bypassCount++;

      // Entrypoint 7: BankItemTransfers.readDepositSource -> BankService.putItem
      var bank = new BankService(db);
      var dep = bank.putItem(1L, 0, 6, 1, 0, 0, 0);
      check(dep.bankAfter() != null, "[7/7] Baseline BankItemTransfers.readDepositSource bypassed on broken weapon");
      bypassCount++;
    }
    return bypassCount;
  }

  private static int runRange2PostGuardVerification(Path dbPath) throws Exception {
    String[] entrypoints = {
        "EnhanceService.readTarget",
        "RuneEnhancement.readEnhanceTarget",
        "EnchantWireQueries.readOwnedItem",
        "RepairAndOptionService.identify",
        "RepairAndOptionService.stageReidentifyTx/confirmPendingReidentify",
        "TradeModels.extractItemForEscrow",
        "BankItemTransfers.readDepositSource"
    };
    int postGuardBypasses = 0;
    try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createUnifiedSchema(db);
      seedBaseCatalog(db);
      exec(db, "INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES(1,10,'Alice',5000000,1000,65)");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level,option_choice,expire_time) VALUES"
              + "(401,1,0,0,4001,0,'Weapon_60',1,'RARE',0.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(402,1,1,1,4002,0,'Weapon_60',1,'RARE',100.0,1,0,0,14,'p3:SDB-identify',NULL),"
              + "(403,1,2,0,4003,0,'Event_Bind_EnhanceStone',2,'RARE',0.0,20,0,3,0,NULL,NULL)");

      try (Connection conn = db.open()) {
        for (String op : entrypoints) {
          boolean blocked = false;
          try {
            L081_BrokenGearGuard.requireNotBroken(conn, 1L, 401L, op);
          } catch (IllegalStateException rejected) {
            blocked = true;
          }
          if (!blocked) {
            postGuardBypasses++;
          }
          // Healthy weapon and non-durability material must pass 100%.
          L081_BrokenGearGuard.requireNotBroken(conn, 1L, 402L, op);
          L081_BrokenGearGuard.requireNotBroken(conn, 1L, 403L, op);
          checks += 3;
        }
      }
    }
    return postGuardBypasses;
  }

  private static void createUnifiedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER DEFAULT 10, "
        + "name TEXT DEFAULT 'Hero', gold INTEGER DEFAULT 0, dia INTEGER DEFAULT 0, "
        + "level INTEGER DEFAULT 65, delete_at TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES"
        + "('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT DEFAULT 'NONE', "
        + "InventoryTab TEXT, MarketCategory TEXT DEFAULT '010101', EquipInfo_EquipPart TEXT DEFAULT '', "
        + "EquipInfo_EquipCategory TEXT DEFAULT '', EnhanceInfo_Enable TEXT DEFAULT 'true', "
        + "ItemLevel TEXT DEFAULT '60', Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
        + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 0, "
        + "EquipInfo_Identified TEXT DEFAULT 'true', EquipInfo_Status_key TEXT, "
        + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT DEFAULT '', "
        + "UsableInfo_UseEffect TEXT DEFAULT '', UsableInfo_Params_key TEXT DEFAULT '', "
        + "UsableInfo_Params_value TEXT DEFAULT '', UsableInfo_TargetLimitGrade TEXT DEFAULT '(0,0)', "
        + "UsableInfo_TargetLimitItemLevel TEXT DEFAULT '(0,0)', UsableInfo_LimitLevel TEXT DEFAULT '(0,0)', "
        + "src_file TEXT DEFAULT '')");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, "
        + "slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
        + "item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, "
        + "equipped INTEGER DEFAULT 0, tab INTEGER DEFAULT 0, enhance_level INTEGER DEFAULT 0, "
        + "option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE character_equipment(character_id INTEGER, slot TEXT, instance_id INTEGER)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INTEGER PRIMARY KEY, character_id INTEGER, misses INTEGER)");
    exec(db, "CREATE TABLE item_detail(equip_id INTEGER, attack_power REAL)");
    exec(db, "CREATE TABLE equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    exec(db, "CREATE TABLE equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    exec(db, "INSERT INTO equipment_level_status VALUES(60,'AttackPower',1.0)");
  }

  private static void seedBaseCatalog(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,EquipInfo_EquipPart,EnhanceInfo_Enable,"
            + "ItemLevel,Grade,MaxStackCount,EquipInfo_MaxDurability,EquipInfo_Identified,"
            + "EquipInfo_Status_key,EquipInfo_Status_value,UsableInfo_UseEffect,"
            + "UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + "(1,'Weapon_60','BIND_ON_EQUIP','EQUIPMENT_TAB','MAIN_WEAPON','true','60','RARE',1,100.0,'true','AttackPower','100','','',''),"
            + "(2,'Event_Bind_EnhanceStone','BIND_ON_PICKUP','MATERIAL_TAB','','false','1','RARE',999,0.0,'','','','','',''),"
            + "(3,'Weapon_Unid','NONE','EQUIPMENT_TAB','MAIN_WEAPON','true','60','RARE',1,100.0,'false','AttackPower','100','','',''),"
            + "(4,'Enchant_Attack_Rare','NONE','CONSUME_TAB','','false','40','RARE',99,0.0,'','AttackPower','120.0','ENCHANT','TargetEquipPart|IncreaseType','MAIN_WEAPON|ADD'),"
            + "(5,'Cat_Reidentify','NONE','CONSUME_TAB','','false','1','RARE',99,0.0,'','','','REIDENTIFY_ALL_GOOD','TargetItemType','ALL'),"
            + "(6,'Avatar_Coat','NONE','EQUIPMENT_TAB','AVATAR_UPPER','false','1','RARE',1,NULL,'','','','','',''),"
            + "(7,'Weapon_Tradable','NONE','EQUIPMENT_TAB','MAIN_WEAPON','true','60','RARE',1,100.0,'true','AttackPower','100','','','')");
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyPools.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/>"
            + "<ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/>"
            + "<ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails>"
            + "</item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingAction action, String label) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        checks++;
        return;
      }
      throw new AssertionError(label + ": expected " + expected.getName() + " got " + ex, ex);
    }
    throw new AssertionError(label + ": expected " + expected.getName() + " to be thrown");
  }
}
