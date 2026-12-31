// 【职责】验证 L064_ReidentifyGuard 防御胶囊单测，并在隔离 SQLite 靶场实弹复现 0xD73C 的 V1A/V1B 攻击面与拦截效果。
// 【上游入口与下游输出】独立 main 入口（java -ea 运行），直接调用 L064_ReidentifyGuard 与 RepairAndOptionService。
// 【线程模型与不变量】全程使用独立临时目录与临时 SQLite，退出前自动递归清理，不触碰仓库或生产数据。
// 【修改指南】每次调整 L064_ReidentifyGuard 或重鉴定接线逻辑后必须运行本测试套件。
package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Comparator;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.redteam.guards.L064_ReidentifyGuard;

public final class L064_EnhanceEnchantFuzzTest_PR1158 {
  public static void main(String[] args) throws Exception {
    testProtectorCancelGuard();
    testGoodPoolEligibilityGuard();
    testTargetItemTypeGuard();
    testLiveSqliteProbeV1aAndV1b();
    System.out.println("ALL L064 REIDENTIFY GUARD & FUZZ PROBE CHECKS PASSED (4/4)!");
  }

  private static void testProtectorCancelGuard() {
    expectIllegalArg(
        () -> L064_ReidentifyGuard.requireProtectorForPendingCancel(null, false),
        "null protector must reject confirm=false");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.requireProtectorForPendingCancel("", false),
        "empty protector must reject confirm=false");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.requireProtectorForPendingCancel("   ", false),
        "blank protector must reject confirm=false");

    L064_ReidentifyGuard.requireProtectorForPendingCancel(null, true);
    L064_ReidentifyGuard.requireProtectorForPendingCancel("", true);
    L064_ReidentifyGuard.requireProtectorForPendingCancel("Reidentify_Protect_01", true);
    L064_ReidentifyGuard.requireProtectorForPendingCancel("Reidentify_Protect_01", false);

    req(!L064_ReidentifyGuard.shouldStagePending(null), "null protector must not stage pending");
    req(!L064_ReidentifyGuard.shouldStagePending("  "), "blank protector must not stage pending");
    req(
        L064_ReidentifyGuard.shouldStagePending("Reidentify_Protect_01"),
        "valid protector may stage pending");
    System.out.println("PASS [1/4]: 零保护石拒收防线与暂存资格校验");
  }

  private static void testGoodPoolEligibilityGuard() {
    req(
        !L064_ReidentifyGuard.resolveGoodPoolEligibility("REIDENTIFY_ALL", false),
        "REIDENTIFY_ALL + flag=false must use normal pool");
    req(
        !L064_ReidentifyGuard.resolveGoodPoolEligibility("REIDENTIFY_ALL", true),
        "REIDENTIFY_ALL must NEVER escalate to good pool even if flag=true");
    req(
        !L064_ReidentifyGuard.resolveGoodPoolEligibility(" reidentify ", true),
        "REIDENTIFY must NEVER escalate to good pool");
    req(
        L064_ReidentifyGuard.resolveGoodPoolEligibility("REIDENTIFY_ALL_GOOD", true),
        "REIDENTIFY_ALL_GOOD must use good pool");
    req(
        L064_ReidentifyGuard.resolveGoodPoolEligibility("reidentify_good", false),
        "REIDENTIFY_GOOD must use good pool");
    req(
        !L064_ReidentifyGuard.resolveGoodPoolEligibility("REIDENTIFY_ALL_IN_ONE", false),
        "REIDENTIFY_ALL_IN_ONE must respect sdbGoodFlag=false (no hardcoded true)");
    req(
        L064_ReidentifyGuard.resolveGoodPoolEligibility("REIDENTIFY_ALL_IN_ONE", true),
        "REIDENTIFY_ALL_IN_ONE + sdbGoodFlag=true uses good pool");

    expectIllegalArg(
        () -> L064_ReidentifyGuard.resolveGoodPoolEligibility(null, true),
        "null UseEffect must fail closed");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.resolveGoodPoolEligibility("  ", true),
        "blank UseEffect must fail closed");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.resolveGoodPoolEligibility("REIDENTIFY_PROTECT", true),
        "non-catalyst UseEffect must fail closed");
    System.out.println("PASS [2/4]: 普通鉴定石越权抽高级词条池防线校验");
  }

  private static void testTargetItemTypeGuard() {
    L064_ReidentifyGuard.validateTargetItemType("", "MAIN_WEAPON", "");
    L064_ReidentifyGuard.validateTargetItemType(null, "MAIN_WEAPON", "");
    L064_ReidentifyGuard.validateTargetItemType("ALL", "MAIN_WEAPON", "");
    L064_ReidentifyGuard.validateTargetItemType("WEAPON", "MAIN_WEAPON", "");
    L064_ReidentifyGuard.validateTargetItemType("WEAPON", "SUB_WEAPON", "");
    L064_ReidentifyGuard.validateTargetItemType("ARMOR", "UPPER", "");
    L064_ReidentifyGuard.validateTargetItemType("ACCESSORY", "RING", "");
    L064_ReidentifyGuard.validateTargetItemType("AVATAR", "AVATAR_UPPER", "");
    L064_ReidentifyGuard.validateTargetItemType("AVATAR", "WING", "");
    L064_ReidentifyGuard.validateTargetItemType("WEAPON,ARMOR", "HEAD", "");
    L064_ReidentifyGuard.validateTargetItemType("KATANA", "MAIN_WEAPON", "KATANA");
    L064_ReidentifyGuard.validateTargetItemType("PET", "PET", "");

    expectIllegalArg(
        () -> L064_ReidentifyGuard.validateTargetItemType("PET", "MAIN_WEAPON", ""),
        "PET catalyst must be rejected on MAIN_WEAPON");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.validateTargetItemType("PET", "UPPER", "ARMOR"),
        "PET catalyst must be rejected on ARMOR");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.validateTargetItemType("WEAPON", "RING", ""),
        "WEAPON catalyst must be rejected on RING");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.validateTargetItemType("ARMOR", "MAIN_WEAPON", ""),
        "ARMOR catalyst must be rejected on MAIN_WEAPON");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.validateTargetItemType("ACCESSORY", "MAIN_WEAPON", ""),
        "ACCESSORY catalyst must be rejected on MAIN_WEAPON");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.validateTargetItemType("KATANA", "MAIN_WEAPON", "SWORD"),
        "KATANA catalyst must be rejected on SWORD category");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.validateTargetItemType("WEAPON", "", ""),
        "empty equipPart must be rejected for WEAPON catalyst");

    L064_ReidentifyGuard.validateTargetItemTypeParams(
        "TargetItemType", "WEAPON", "MAIN_WEAPON", "");
    expectIllegalArg(
        () ->
            L064_ReidentifyGuard.validateTargetItemTypeParams(
                "Mode|TargetItemType", "1|PET", "MAIN_WEAPON", ""),
        "params with TargetItemType=PET must reject MAIN_WEAPON");
    expectIllegalArg(
        () ->
            L064_ReidentifyGuard.validateTargetItemTypeParams(
                "TargetItemType", "", "MAIN_WEAPON", ""),
        "malformed params must fail closed");
    System.out.println("PASS [3/4]: TargetItemType 与 UsableInfo_Params 跨类型防线校验");
  }

  private static void testLiveSqliteProbeV1aAndV1b() throws Exception {
    Path tmpDir = Files.createTempDirectory("l064-reid-fuzz-");
    try {
      Path resDir = seedResources(tmpDir.resolve("res"));
      Path dbPath = tmpDir.resolve("l064_probe.db");
      try (var db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
        createSchema(db);
        seedProbeRows(db);
        var svc = new RepairAndOptionService(db, resDir);

        verifyV1aZeroProtectorAndGoodPoolEscalation(db, svc);
        verifyV1bPetCatalystBypassAndGuardIntercept(db, svc);
      }
    } finally {
      deleteRecursively(tmpDir);
    }
    System.out.println("PASS [4/4]: 隔离 SQLite 实弹靶场 V1A/V1B 复现与胶囊 100% 拦截验证");
  }

  private static void verifyV1aZeroProtectorAndGoodPoolEscalation(
      Database db, RepairAndOptionService svc) throws Exception {
    String baselineStats = queryStats(db, 101L);
    req(baselineStats.equals("AttackPower=50.0;"), "unexpected initial stats: " + baselineStats);

    var noProtectorMods = new RepairAndOptionService.ReidentifyModifiers("", "", Map.of());
    var staged = svc.reidentifyWithModifiers(1L, 0, 0, "Cat_Normal", noProtectorMods, 101L);

    // 复现 V1A-2: 存量 0xD73C 路径使用普通石 Cat_Normal (REIDENTIFY_ALL) 仍硬编码抽中 GoodOptionDetails
    req(
        staged.candidateOptions().containsKey("GoodOpt"),
        "baseline V1A-2 should reproduce GoodOpt roll on REIDENTIFY_ALL");
    req(
        !L064_ReidentifyGuard.resolveGoodPoolEligibility("REIDENTIFY_ALL", false),
        "L064 guard must block REIDENTIFY_ALL from GoodOptionDetails");

    // 复现 V1A-1: 存量 0xD73C 路径未带保护石仍写入 pending_reidentify_options 且允许 confirm=false 拒收
    String pendingProtector =
        queryString(
            db,
            "SELECT protector_item_id FROM pending_reidentify_options "
                + "WHERE character_id=1 AND instance_id=101");
    req(pendingProtector.isEmpty(), "baseline V1A-1 stages pending row with empty protector");
    expectIllegalArg(
        () -> L064_ReidentifyGuard.requireProtectorForPendingCancel(pendingProtector, false),
        "L064 guard must block zero-protector cancel");

    var canceled = svc.confirmPendingReidentify(1L, 101L, false);
    req(canceled != null && !canceled.confirmed(), "baseline V1A-1 allows zero-protector cancel");
    req(
        baselineStats.equals(queryStats(db, 101L)),
        "baseline V1A-1 preserves original stats without consuming any protector");
  }

  private static void verifyV1bPetCatalystBypassAndGuardIntercept(
      Database db, RepairAndOptionService svc) throws Exception {
    // 对照组 0xDAFF 路径: 严格拦截 TargetItemType=PET 的催化剂作用于 MAIN_WEAPON
    expectIllegalArg(
        () -> svc.reidentifyBag(1L, 0, 0, "Cat_Pet", 102L),
        "0xDAFF path must reject Cat_Pet on MAIN_WEAPON");

    // 复现 V1B: 存量 0xD73C 路径跳过 TargetItemType 校验，直接放行 Cat_Pet 作用于 MAIN_WEAPON
    var noMods = new RepairAndOptionService.ReidentifyModifiers("", "", Map.of());
    var bypassed = svc.reidentifyWithModifiers(1L, 0, 0, "Cat_Pet", noMods, 103L);
    req(bypassed != null && bypassed.instance() == 101L, "baseline V1B reproduces Cat_Pet bypass");

    // 胶囊 100% 拦截 V1B 跨类型请求
    String paramKey = queryString(db, "SELECT UsableInfo_Params_key FROM ItemInfo WHERE Id='Cat_Pet'");
    String paramVal = queryString(db, "SELECT UsableInfo_Params_value FROM ItemInfo WHERE Id='Cat_Pet'");
    String equipPart =
        queryString(db, "SELECT EquipInfo_EquipPart FROM ItemInfo WHERE Id='Wep_Rare_60'");
    String equipCat =
        queryString(db, "SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id='Wep_Rare_60'");
    expectIllegalArg(
        () ->
            L064_ReidentifyGuard.validateTargetItemTypeParams(
                paramKey, paramVal, equipPart, equipCat),
        "L064 guard must block TargetItemType=PET on MAIN_WEAPON");
  }

  private static void createSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT, level INT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT, ItemLevel TEXT, "
            + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
            + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
            + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
            + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
            + "UsableInfo_LimitLevel TEXT)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
            + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
            + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
            + "option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
    exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
    exec(
        db,
        "CREATE TABLE equipment_instance_status("
            + "instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
  }

  private static void seedProbeRows(Database db) throws Exception {
    exec(db, "INSERT INTO game_character VALUES(1, 50000, 65)");
    exec(
        db,
        "INSERT INTO equipment_level_status VALUES"
            + "(60,'AttackPower',1.0),(60,'GoodOpt',1.0),(60,'NormalOpt',1.0)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Wep_Rare_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
            + "(11,'Cat_Normal','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)'),"
            + "(12,'Cat_Pet','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','PET','(0,0)','(0,0)','(0,0)')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
            + "(101,1,0,0,1001,1,'Wep_Rare_60',1,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
            + "(201,1,0,0,2001,1,'Cat_Normal',11,'RARE',0.0,3,0,1,NULL,'2099-01-01 00:00:00'),"
            + "(202,1,1,1,2002,1,'Cat_Pet',12,'RARE',0.0,3,0,1,NULL,'2099-01-01 00:00:00')");
    exec(
        db,
        "INSERT INTO equipment_instance_status VALUES"
            + "(101,'STATUS','AttackPower',50.0,'p3:SDB-identify')");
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
        "<root><item><item value=\"/Database/IdentifyL064.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyL064.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/>"
            + "<ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses>"
            + "</item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/>"
            + "<ValueRange value=\"(88, 88)\"/><Probability value=\"1.0\"/></item></Statuses>"
            + "</item></GoodOptionDetails>"
            + "</item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      if (!rs.next()) {
        return "";
      }
      String val = rs.getString(1);
      return val == null ? "" : val;
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    var sb = new StringBuilder();
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT status_key, value FROM equipment_instance_status "
                    + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' "
                    + "ORDER BY status_key")) {
      ps.setLong(1, instanceId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  throw new IllegalStateException("Failed to delete temp path: " + path, ignored);
                }
              });
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingRunnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Expected IllegalArgumentException for " + label, unexpected);
    }
    throw new AssertionError("FAIL: expected IllegalArgumentException for " + label);
  }

  private static void req(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
