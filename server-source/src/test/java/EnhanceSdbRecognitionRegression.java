/* 【模块职责】回归验证基于 SQLite ItemInfo SDB 字段识别强化石、保护熔丝与幸运符文，及精简库回退与防误判。
 * 【上游入口与下游输出】独立创建临时 SQLite 库调用 EnhanceService 与 EnhanceSync，验证正常落盘、基点读取与原子拒收。
 * 【线程模型与不变量】所有用例仅操作临时目录数据库，结束自动清理；拒收场景不得改动金币、装备等级或道具堆叠。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增 SDB 识别规则或约束字段时在此补充正反例与精简库回退断言。
 */
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;

public final class EnhanceSdbRecognitionRegression {
  private static final class FixedRng implements RandomGenerator {
    private final int value;

    FixedRng(int value) {
      this.value = value;
    }

    @Override
    public long nextLong() {
      return value;
    }

    @Override
    public int nextInt(int bound) {
      return Math.min(value, bound - 1);
    }

    @Override
    public double nextDouble() {
      return Math.min(value, 9999) / 10000.0;
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("enhance-sdb-reg-");
    try {
      testFullSdbRecognition(dir);
      testMinimalSchemaFallback(dir);
      testStaticFallbackClassification();
      System.out.println("ALL ENHANCE SDB RECOGNITION REGRESSION CHECKS PASSED");
    } finally {
      try (var stream = Files.list(dir)) {
        for (Path p : stream.toList()) {
          Files.deleteIfExists(p);
        }
      }
      Files.deleteIfExists(dir);
    }
  }

  private static void testFullSdbRecognition(Path dir) throws Exception {
    Path dbPath = dir.resolve("full-sdb.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedFullSdbSchema(db);
      verifySdbEnhanceStones(db);
      verifySdbProtectionAndRubyRunes(db);
      verifySdbRejectionsAndExpiry(db);
      verifyFailClosedGuardsAndMaterialTab(dir, db);
      System.out.println("PASS full SDB enhance stones, TG10 fuse, RubyRune bps/range, fail-closed guards, and rejections");
    } finally {
      db.close();
    }
  }

  private static void verifySdbEnhanceStones(Database db) throws Exception {
    var svc = new EnhanceService(db, new FixedRng(0));
    var r1 = svc.apply(1, 0, 0, 1, "EnhanceStone_2");
    check(r1.improved() && r1.level() == 11, "EnhanceStone_2 upgrades Lv40 weapon +10->+11");
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=20") == 9,
        "EnhanceStone_2 stack decremented");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM economy_double_entry_journal"
                    + " WHERE asset_type='ITEM:EnhanceStone_2' AND side=-1")
            == 1,
        "double-entry journal records actual stone item_id EnhanceStone_2");

    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 1, 1, "EnhanceStone_2"),
        "EnhanceStone_2 (Lv30~44) must reject Lv68 weapon");
    var r2 = svc.apply(1, 0, 1, 2, "EnhanceStone_66_70");
    check(r2.improved() && r2.level() == 16, "EnhanceStone_66_70 upgrades Lv68 weapon +15->+16");

    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 0, 3, "Unique_Sub_EnhanceStone_ACBind"),
        "SUB_WEAPON-restricted stone must reject MAIN_WEAPON");
    var r3 = svc.apply(1, 0, 2, 3, "Unique_Sub_EnhanceStone_ACBind");
    check(r3.improved() && r3.level() == 6, "SUB_WEAPON-restricted stone upgrades SUB_WEAPON");
  }

  private static void verifySdbProtectionAndRubyRunes(Database db) throws Exception {
    exec(db, "UPDATE character_inventory SET enhance_level=10 WHERE id=10");
    var tg10Fail =
        EnhanceSync.applyWithRunes(
            db, 1, 0, 0, 1, "EnhanceStone_2", Map.of(4, 1), true, new FixedRng(9999), List.of());
    check(
        !tg10Fail.attempt().improved()
            && tg10Fail.protectedApplied()
            && !tg10Fail.downgraded()
            && tg10Fail.attempt().level() == 10,
        "TG10 fuse protects +10 weapon on failure");

    exec(db, "UPDATE character_inventory SET enhance_level=11 WHERE id=10");
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(4, 1), true),
        "TG10 fuse must reject +11 weapon outside (10,10) range");

    var towerBead =
        EnhanceSync.applyWithRunes(
            db, 1, 0, 0, 1, "EnhanceStone_2", Map.of(5, 1), true, new FixedRng(9999), List.of());
    check(
        towerBead.protectedApplied() && !towerBead.downgraded() && towerBead.bonusBps() == 0,
        "trial tower protection bead protects +11 weapon without bonus bps");

    exec(db, "UPDATE character_inventory SET enhance_level=15 WHERE id=11");
    var rubyOk =
        EnhanceSync.applyWithRunes(
            db,
            1,
            0,
            1,
            2,
            "EnhanceStone_66_70",
            Map.of(6, 1),
            false,
            new FixedRng(0),
            List.of());
    check(
        rubyOk.bonusBps() == 1000 && rubyOk.attempt().improved() && rubyOk.attempt().level() == 16,
        "RubyRune reads 0.10 -> 1000 bps from SDB and upgrades +15->+16");

    var cnRubyOk =
        EnhanceSync.applyWithRunes(
            db,
            1,
            0,
            1,
            2,
            "EnhanceStone_66_70",
            Map.of(7, 1),
            false,
            new FixedRng(0),
            List.of());
    check(
        cnRubyOk.bonusBps() == 1200 && cnRubyOk.attempt().improved() && cnRubyOk.attempt().level() == 17,
        "CN_Cash_RubyRune_01_Bind reads 12 -> 1200 bps dynamically from SDB");

    exec(db, "UPDATE character_inventory SET enhance_level=10 WHERE id=10");
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(6, 1), false),
        "RubyRune restricted to (15,16) must reject +10 weapon");
  }

  private static void verifySdbRejectionsAndExpiry(Database db) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    var svc = new EnhanceService(db, new FixedRng(0));

    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 0, 8, "Item_Avatar_Shield"),
        "equip/shield item must be rejected as enhance stone");
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(8, 1), true),
        "normal shield with EquipInfo_EquipPart must be rejected as protection item");
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(9, 1), true),
        "reidentify lock stone must be rejected as protection item");
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(10, 1), false),
        "gift box with OPEN_ITEMPACKAGE must be rejected as luck rune");
    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 0, 11, "CN_EnhanceStone_Fix10_100Per_01_Bind"),
        "direct fixed-jump enhance stone must be rejected by normal enhance");
    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 0, 12, "EnhanceStone_2"),
        "expired enhance stone must be rejected");
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(13, 1), true),
        "expired TG10 protection fuse must be rejected");
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(14, 1), false),
        "expired RubyRune must be rejected");

    check(
        queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "all rejected attempts leave character gold untouched");
  }

  private static void verifyFailClosedGuardsAndMaterialTab(Path dir, Database db) throws Exception {
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(40,'Sword_Lv10','EQUIPMENT_TAB','MAIN_WEAPON','true','10','','','',''),"
            + "(41,'Sword_Lv70','EQUIPMENT_TAB','MAIN_WEAPON','true','70','','','',''),"
            + "(42,'Sword_EmptyLv','EQUIPMENT_TAB','MAIN_WEAPON','true','','','','',''),"
            + "(43,'EnhanceStone_Exact70','CONSUME_TAB','','','70','ENHANCE','','','70'),"
            + "(44,'EnhanceStone_BadRange','CONSUME_TAB','','','70','ENHANCE','','','abc'),"
            + "(45,'MaterialTab_ProtectFuse','MATERIAL_TAB','','','40','ENHANCE_PROTECT',"
            + "'EnhanceLevelRange','(10, 15)','(0, 0)'),"
            + "(46,'BadEnhanceRange_ProtectFuse','CONSUME_TAB','','','40','ENHANCE_PROTECT',"
            + "'MinEnhanceLevel','bad','(0, 0)'),"
            + "(47,'MaterialTab_RubyRune','MATERIAL_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate','0.10','(0, 0)'),"
            + "(48,'EnhanceStone_Lv1To10','CONSUME_TAB','','','1','ENHANCE','','','(1, 10)')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level,expire_time)"
            + " VALUES"
            + "(40,1,40,40,9040,0,'Sword_Lv10',40,1,0,0,5,''),"
            + "(41,1,41,41,9041,0,'Sword_Lv70',41,1,0,0,5,''),"
            + "(42,1,42,42,9042,0,'Sword_EmptyLv',42,1,0,0,0,''),"
            + "(43,1,43,43,9043,0,'EnhanceStone_Exact70',43,5,0,1,0,''),"
            + "(44,1,44,44,9044,0,'EnhanceStone_BadRange',44,5,0,1,0,''),"
            + "(45,1,45,45,9045,0,'MaterialTab_ProtectFuse',45,5,0,3,0,''),"
            + "(46,1,46,46,9046,0,'BadEnhanceRange_ProtectFuse',46,5,0,1,0,''),"
            + "(47,1,47,47,9047,0,'MaterialTab_RubyRune',47,5,0,3,0,''),"
            + "(48,1,48,48,9048,0,'EnhanceStone_Lv1To10',48,5,0,1,0,'')");

    var svc = new EnhanceService(db, new FixedRng(0));
    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 40, 43, "EnhanceStone_Exact70"),
        "single-value range '70' must fail-closed reject Lv10 weapon");
    var exactOk = svc.apply(1, 0, 41, 43, "EnhanceStone_Exact70");
    check(exactOk.improved() && exactOk.level() == 6, "single-value range '70' accepts Lv70 weapon");

    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 41, 44, "EnhanceStone_BadRange"),
        "malformed range 'abc' must fail-closed reject");
    expectIllegalArg(
        () -> applyRune(db, 0, 1, 2, "EnhanceStone_66_70", Map.of(46, 1), true),
        "malformed MinEnhanceLevel='bad' must fail-closed reject protection fuse");

    try (Connection conn = db.open()) {
      check(
          !EnhanceService.isEnhanceStone(conn, 20, "EnhanceStone_2", 40, "")
              && !EnhanceService.isEnhanceStone(conn, 20, "EnhanceStone_2", 40, null),
          "blank/null targetEquipPart must fail-closed reject enhance stone");
      check(
          !EnhanceSync.isProtectionItem(conn, 45, "MaterialTab_ProtectFuse", 40, 10, "")
              && EnhanceSync.runeBonusBps(conn, 47, "MaterialTab_RubyRune", 65, 10, "") == 0,
          "blank targetEquipPart must fail-closed reject protection fuse and lucky rune");
      check(
          EnhanceSync.isProtectionItem(conn, 45, "MaterialTab_ProtectFuse", 40, 10, "MAIN_WEAPON"),
          "MATERIAL_TAB protection fuse must be recognized");
      check(
          EnhanceSync.runeBonusBps(conn, 47, "MaterialTab_RubyRune", 65, 10, "MAIN_WEAPON") == 1000,
          "MATERIAL_TAB lucky rune must be recognized with 1000 bps");
    }

    // Unified empty ItemLevel -> 1 in EnhanceService.readTarget (shared with RuneEnhancement).
    var emptyLvOk = svc.apply(1, 0, 42, 48, "EnhanceStone_Lv1To10");
    check(emptyLvOk.improved() && emptyLvOk.level() == 1, "empty ItemLevel defaults to 1 (matches (1, 10) range)");

    // Vanilla >= +10 failure with MATERIAL_TAB protection fuse prevents downgrade and consumes 1 stack.
    Path vanPath = dir.resolve("vanilla-material-tab-fuse.db");
    try (Database vanDb = new Database(vanPath.toString(), SoloBalance.VANILLA)) {
      seedFullSdbSchema(vanDb);
      exec(
          vanDb,
          "INSERT INTO ItemInfo VALUES"
              + "(45,'MaterialTab_ProtectFuse','MATERIAL_TAB','','','40','ENHANCE_PROTECT',"
              + "'EnhanceLevelRange','(10, 15)','(0, 0)')");
      exec(
          vanDb,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level,expire_time)"
              + " VALUES(45,1,45,45,9045,0,'MaterialTab_ProtectFuse',45,3,0,3,0,'')");
      var vanFail =
          EnhanceSync.applyWithRunes(
              vanDb,
              1,
              0,
              0,
              1,
              "EnhanceStone_2",
              Map.of(45, 1),
              true,
              new FixedRng(9999),
              List.of());
      check(
          !vanFail.attempt().improved()
              && vanFail.protectedApplied()
              && !vanFail.downgraded()
              && vanFail.attempt().level() == 10
              && queryLong(vanDb, "SELECT stack_count FROM character_inventory WHERE id=45") == 2,
          "vanilla >=+10 failure with MATERIAL_TAB protection fuse prevents downgrade and consumes 1 stack");
    }
  }

  private static void testMinimalSchemaFallback(Path dir) throws Exception {
    Path dbPath = dir.resolve("minimal-fallback.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      exec(
          db,
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_EquipPart TEXT,"
              + " EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
      exec(
          db,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT,"
              + " slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT,"
              + " item_row_id INT, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
      exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
      exec(db, "INSERT INTO game_character VALUES(1, 500000)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'Sword_Min','MAIN_WEAPON','true','40'),"
              + "(2,'EnhanceStone_2','','','40'),"
              + "(3,'CN_Enhance_DestroyShield_TG10_01_Bind','','','40'),"
              + "(4,'CN_Cash_RubyRune_01_Bind','','','40'),"
              + "(5,'Reidentify_Lock_Protect_Stone','','','40')");
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level) VALUES"
              + "(10,1,0,0,8001,0,'Sword_Min',1,1,0,0,10),"
              + "(11,1,1,1,8002,0,'EnhanceStone_2',2,10,0,1,0),"
              + "(12,1,2,2,8003,0,'CN_Enhance_DestroyShield_TG10_01_Bind',3,2,0,1,0),"
              + "(13,1,3,3,8004,0,'CN_Cash_RubyRune_01_Bind',4,2,0,1,0),"
              + "(14,1,4,4,8005,0,'Reidentify_Lock_Protect_Stone',5,2,0,1,0)");

      var res =
          EnhanceSync.applyWithRunes(
              db,
              1,
              0,
              0,
              1,
              "EnhanceStone_2",
              Map.of(2, 1, 3, 1),
              true,
              new FixedRng(9999),
              List.of());
      check(
          res.protectedApplied() && !res.downgraded() && res.bonusBps() == 1000,
          "minimal schema safely falls back without SQLITE_ERROR: no such column");
      expectIllegalArg(
          () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(4, 1), true),
          "minimal schema still rejects Reidentify_Lock_Protect_Stone");
      System.out.println("PASS minimal schema fallback without missing-column SQL errors");
    } finally {
      db.close();
    }
  }

  private static void testStaticFallbackClassification() {
    for (String stone :
        List.of(
            "Event_Bind_EnhanceStone",
            "EnhanceStone_1",
            "EnhanceStone_66_70_ACBind",
            "EnhanceStone_Expand_75_Bind",
            "EnhanceStone_Catalapis",
            "Unique_Artifact_EnhanceStone",
            "CN_EnhanceStone_Nor_1to65_01_Bind")) {
      check(EnhanceService.isOfficialEnhanceStoneId(stone), "official stone accepted: " + stone);
    }
    for (String notStone :
        List.of(
            "CN_EnhanceStone_Fix10_100Per_01_Bind",
            "CN_EnhanceStone_MythFix12_100Per_70Lv_01_ACBind",
            "CN_ACBindCash_SubFuseAndEnhanceStoneBox",
            "Cheap_Potion",
            "Sword_Test")) {
      check(!EnhanceService.isOfficialEnhanceStoneId(notStone), "non-stone rejected: " + notStone);
    }
    for (String fuse :
        List.of(
            "CN_Enhance_DestroyShield_TG09_01_Bind",
            "CN_Enhance_DestroyShield_TG10_01_Bind",
            "CN_Enhance_DestroyShield_TG14_01_Bind",
            "Enhance_Fuse_Artifact_Bind",
            "Enhance_Fuse_Artifact_NewArena3_Bind",
            "HEAVEN_SUB_DestroyShiled_Rune_Bind",
            "MYTH_Artifact_DestroyShiled_Rune_ACBind",
            "Enhance_DestroyShiled_All_Bind",
            "SpecialEquip_Fuse_02_Bind")) {
      check(
          EnhanceSync.isProtectionItem(fuse) && EnhanceSync.runeBonusBps(fuse) == 0,
          "official protection fuse recognized with 0 bonus bps: " + fuse);
    }
    for (String notFuse :
        List.of(
            "Item_Avatar_Shield",
            "Reidentify_Lock_Protect_Stone",
            "CN_ACBindCash_FuseBox",
            "ACBindSelectBox_FuseRune_All")) {
      check(!EnhanceSync.isProtectionItem(notFuse), "non-protection rejected: " + notFuse);
    }
    check(EnhanceSync.runeBonusBps("RubyRune") == 1000, "RubyRune fallback bps");
    check(EnhanceSync.runeBonusBps("CN_Cash_RubyRune_01_Bind") == 1000, "CN RubyRune Bind bps");
    check(EnhanceSync.runeBonusBps("CN_Cash_RubyRune_01_ACBind") == 1000, "CN RubyRune ACBind bps");
    check(EnhanceSync.runeBonusBps("Event_WhiteRune_GiftBox") == 0, "rune gift box rejected");
    System.out.println("PASS static fallback classification for stones, fuses, and ruby runes");
  }

  private static void seedFullSdbSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT,"
            + " UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT,"
            + " UsableInfo_Params_value TEXT, UsableInfo_TargetLimitItemLevel TEXT)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT,"
            + " slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT,"
            + " item_row_id INT, stack_count INT, equipped INT, tab INT,"
            + " enhance_level INT DEFAULT 0, expire_time TEXT DEFAULT '')");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Sword_Lv40','EQUIPMENT_TAB','MAIN_WEAPON','true','40','','','',''),"
            + "(2,'Sword_Lv68','EQUIPMENT_TAB','MAIN_WEAPON','true','68','','','',''),"
            + "(3,'SubEquip_Lv65','EQUIPMENT_TAB','SUB_WEAPON','true','65','','','',''),"
            + "(20,'EnhanceStone_2','CONSUME_TAB','','','30','ENHANCE','','','(30, 44)'),"
            + "(21,'EnhanceStone_66_70','MATERIAL_TAB','','','66','ENHANCE','','','(66, 70)'),"
            + "(22,'Unique_Sub_EnhanceStone_ACBind','CONSUME_TAB','','','65','ENHANCE',"
            + "'TargetEquipPart','SUB_WEAPON','(0, 0)'),"
            + "(23,'CN_Enhance_DestroyShield_TG10_01_Bind','CONSUME_TAB','','','40',"
            + "'ENHANCE_PROTECT','EnhanceLevelRange','(10, 10)','(0, 0)'),"
            + "(24,'Enhance_DestroyShiled_All_Bind','CONSUME_TAB','','','40',"
            + "'PREVENT_ENHANCE_DESTROY','PreventDestroy','1','(0, 0)'),"
            + "(25,'RubyRune','CONSUME_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate|EnhanceLevelRange','0.10|(15, 16)','(0, 0)'),"
            + "(26,'CN_Cash_RubyRune_01_Bind','CONSUME_TAB','','','65','ENHANCE_LUCKY_RUNE',"
            + "'AddSuccessRate|MinEnhanceLevel|MaxEnhanceLevel','12|15|17','(0, 0)'),"
            + "(27,'Item_Avatar_Shield','CONSUME_TAB','SUB_WEAPON','','40','ENHANCE_PROTECT','','',''),"
            + "(28,'Reidentify_Lock_Protect_Stone','CONSUME_TAB','','','40','REIDENTIFY_ALL_GOOD',"
            + "'TargetItemType','ALL','(0, 0)'),"
            + "(29,'Event_WhiteRune_GiftBox','CONSUME_TAB','','','40','OPEN_ITEMPACKAGE',"
            + "'ItemPackageId','PKG_RUNE','(0, 0)'),"
            + "(30,'CN_EnhanceStone_Fix10_100Per_01_Bind','CONSUME_TAB','','','40','FIXED_ENHANCE',"
            + "'TargetEnhanceLevel','10','(1, 70)')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level,expire_time)"
            + " VALUES"
            + "(10,1,0,0,9001,0,'Sword_Lv40',1,1,0,0,10,''),"
            + "(11,1,1,1,9002,0,'Sword_Lv68',2,1,0,0,15,''),"
            + "(12,1,2,2,9003,0,'SubEquip_Lv65',3,1,0,0,5,''),"
            + "(20,1,1,1,9010,0,'EnhanceStone_2',20,10,0,1,0,''),"
            + "(21,1,2,2,9011,0,'EnhanceStone_66_70',21,10,0,3,0,''),"
            + "(22,1,3,3,9012,0,'Unique_Sub_EnhanceStone_ACBind',22,10,0,1,0,''),"
            + "(23,1,4,4,9013,0,'CN_Enhance_DestroyShield_TG10_01_Bind',23,5,0,1,0,''),"
            + "(24,1,5,5,9014,0,'Enhance_DestroyShiled_All_Bind',24,5,0,1,0,''),"
            + "(25,1,6,6,9015,0,'RubyRune',25,5,0,1,0,''),"
            + "(26,1,7,7,9016,0,'CN_Cash_RubyRune_01_Bind',26,5,0,1,0,''),"
            + "(27,1,8,8,9017,0,'Item_Avatar_Shield',27,5,0,1,0,''),"
            + "(28,1,9,9,9018,0,'Reidentify_Lock_Protect_Stone',28,5,0,1,0,''),"
            + "(29,1,10,10,9019,0,'Event_WhiteRune_GiftBox',29,5,0,1,0,''),"
            + "(30,1,11,11,9020,0,'CN_EnhanceStone_Fix10_100Per_01_Bind',30,5,0,1,0,''),"
            + "(31,1,12,12,9021,0,'EnhanceStone_2',20,5,0,1,0,'2020-01-01 00:00:00'),"
            + "(32,1,13,13,9022,0,'CN_Enhance_DestroyShield_TG10_01_Bind',23,5,0,1,0,'2020-01-01 00:00:00'),"
            + "(33,1,14,14,9023,0,'RubyRune',25,5,0,1,0,'2020-01-01 00:00:00')");
  }

  private static void applyNormal(
      EnhanceService svc, long owner, int tab, int slot, int stoneSlot, String stoneId) {
    try {
      svc.apply(owner, tab, slot, stoneSlot, stoneId);
    } catch (java.sql.SQLException ex) {
      throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
    }
  }

  private static void applyRune(
      Database db,
      int tab,
      int slot,
      int stoneSlot,
      String stoneId,
      Map<Integer, Integer> runes,
      boolean protect) {
    try {
      EnhanceSync.applyWithRunes(
          db, 1, tab, slot, stoneSlot, stoneId, runes, protect, new FixedRng(0), List.of());
    } catch (java.sql.SQLException ex) {
      throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
    }
  }

  private static void expectIllegalArg(Runnable action, String message) {
    boolean rejected = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, message);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
