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
import org.jfzr.balance.EnhanceItemCatalog;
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
      testFailClosedAndRateUnitMonotonicity(dir);
      testFailClosedCatalogGuards(dir);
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
      System.out.println("PASS full SDB enhance stones, TG10 fuse, RubyRune bps/range, and rejections");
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
        "RubyRune reads 10.0% -> 1000 bps from SDB and upgrades +15->+16");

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

  private static void testFailClosedAndRateUnitMonotonicity(Path dir) throws Exception {
    Path dbPath = dir.resolve("fail-closed-rates.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      exec(
          db,
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT,"
              + " UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT,"
              + " UsableInfo_Params_value TEXT, UsableInfo_TargetLimitItemLevel TEXT)");
      exec(db, "CREATE TABLE EnhanceInfo(EnhanceLevel INTEGER PRIMARY KEY, SuccessRate REAL)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(101,'EnhanceStone_BadRange','CONSUME_TAB','','','40','ENHANCE','','','10'),"
              + "(102,'EnhanceStone_NanRange','CONSUME_TAB','','','40','ENHANCE','','','abc,def'),"
              + "(103,'EnhanceStone_ZeroRange','CONSUME_TAB','','','40','ENHANCE','','','(0, 0)'),"
              + "(104,'EnhanceStone_FalseFlag','CONSUME_TAB','','','40','','EnhanceStone','false','(0, 0)'),"
              + "(105,'EnhanceStone_ZeroFlag','CONSUME_TAB','','','40','','EnhanceStone','0','(0, 0)'),"
              + "(106,'Custom_Stone_True','CONSUME_TAB','','','40','','EnhanceStone','true','(0, 0)'),"
              + "(107,'Sub_Stone_Part','CONSUME_TAB','','','40','ENHANCE','TargetEquipPart','SUB_WEAPON','(0, 0)'),"
              + "(108,'Rune_BadRange','CONSUME_TAB','','','40','ENHANCE_ADD_RATE',"
              + "'AddSuccessRate|EnhanceLevelRange','5.0|10','(0, 0)'),"
              + "(109,'Rune_BadMin','CONSUME_TAB','','','40','ENHANCE_ADD_RATE',"
              + "'AddSuccessRate|MinEnhanceLevel','5.0|bad','(0, 0)'),"
              + "(110,'Rune_Part','CONSUME_TAB','','','40','ENHANCE_ADD_RATE',"
              + "'AddSuccessRate|TargetEquipPart','5.0|MAIN_WEAPON','(0, 0)'),"
              + "(111,'Prot_BadRange','CONSUME_TAB','','','40','ENHANCE_PROTECT',"
              + "'EnhanceLevelRange','10','(0, 0)'),"
              + "(112,'Prot_Part','CONSUME_TAB','','','40','ENHANCE_PROTECT',"
              + "'TargetEquipPart','MAIN_WEAPON','(0, 0)'),"
              + "(120,'Rune_Rate1','CONSUME_TAB','','','40','ENHANCE_ADD_RATE','AddSuccessRate','1.0','(0, 0)'),"
              + "(121,'Rune_Rate2','CONSUME_TAB','','','40','ENHANCE_ADD_RATE','AddSuccessRate','2.0','(0, 0)'),"
              + "(122,'Rune_Rate50','CONSUME_TAB','','','40','ENHANCE_ADD_RATE','AddSuccessRate','50.0','(0, 0)'),"
              + "(123,'Rune_Rate100','CONSUME_TAB','','','40','ENHANCE_ADD_RATE','AddSuccessRate','100.0','(0, 0)'),"
              + "(124,'Rune_Rate150','CONSUME_TAB','','','40','ENHANCE_ADD_RATE','AddSuccessRate','150.0','(0, 0)'),"
              + "(125,'Rune_Bps750','CONSUME_TAB','','','40','ENHANCE_ADD_RATE','BonusBps','750','(0, 0)')");
      exec(
          db,
          "INSERT INTO EnhanceInfo VALUES(1, 1.0), (2, 2.0), (3, 50.0), (4, 100.0), (5, 150.0)");

      try (Connection conn = db.open()) {
        check(
            !EnhanceItemCatalog.isEnhanceStone(conn, 101, "EnhanceStone_BadRange", 40, "MAIN_WEAPON"),
            "malformed range '10' must fail-closed for stone");
        check(
            !EnhanceItemCatalog.isEnhanceStone(conn, 102, "EnhanceStone_NanRange", 40, "MAIN_WEAPON"),
            "non-numeric range 'abc,def' must fail-closed for stone");
        check(
            EnhanceItemCatalog.isEnhanceStone(conn, 103, "EnhanceStone_ZeroRange", 40, "MAIN_WEAPON"),
            "(0, 0) range remains unbounded for stone");
        check(
            !EnhanceItemCatalog.isEnhanceStone(conn, 104, "EnhanceStone_FalseFlag", 40, "MAIN_WEAPON"),
            "EnhanceStone=false must be rejected even if ID matches stone pattern");
        check(
            !EnhanceItemCatalog.isEnhanceStone(conn, 105, "EnhanceStone_ZeroFlag", 40, "MAIN_WEAPON"),
            "EnhanceStone=0 must be rejected even if ID matches stone pattern");
        check(
            EnhanceItemCatalog.isEnhanceStone(conn, 106, "Custom_Stone_True", 40, "MAIN_WEAPON"),
            "EnhanceStone=true must be accepted");
        check(
            !EnhanceItemCatalog.isEnhanceStone(conn, 107, "Sub_Stone_Part", 40, ""),
            "empty targetEquipPart must fail-closed for part-restricted stone");
        check(
            !EnhanceItemCatalog.isEnhanceStone(conn, 107, "Sub_Stone_Part", 40, null),
            "null targetEquipPart must fail-closed for part-restricted stone");
        check(
            EnhanceItemCatalog.isEnhanceStone(conn, 107, "Sub_Stone_Part", 40, "SUB_WEAPON"),
            "matching targetEquipPart accepted for part-restricted stone");
        check(
            EnhanceItemCatalog.runeBonusBps(conn, 108, "Rune_BadRange", 40, 10, "MAIN_WEAPON") == 0,
            "malformed EnhanceLevelRange '10' must fail-closed for rune");
        check(
            EnhanceItemCatalog.runeBonusBps(conn, 109, "Rune_BadMin", 40, 10, "MAIN_WEAPON") == 0,
            "non-numeric MinEnhanceLevel must fail-closed for rune");
        check(
            EnhanceItemCatalog.runeBonusBps(conn, 110, "Rune_Part", 40, 10, "") == 0
                && EnhanceItemCatalog.runeBonusBps(conn, 110, "Rune_Part", 40, 10, null) == 0
                && EnhanceItemCatalog.runeBonusBps(conn, 110, "Rune_Part", 40, 10, "MAIN_WEAPON") == 500,
            "part-restricted rune must fail-closed on blank/null part and pass on MAIN_WEAPON");
        check(
            !EnhanceItemCatalog.isProtectionItem(conn, 111, "Prot_BadRange", 40, 10, "MAIN_WEAPON"),
            "malformed EnhanceLevelRange '10' must fail-closed for protection item");
        check(
            !EnhanceItemCatalog.isProtectionItem(conn, 112, "Prot_Part", 40, 10, "")
                && EnhanceItemCatalog.isProtectionItem(conn, 112, "Prot_Part", 40, 10, "MAIN_WEAPON"),
            "part-restricted protection item must fail-closed on blank part");
        check(
            !EnhanceItemCatalog.isEnhanceStone(conn, 9999, "Event_Bind_EnhanceStone", 40, "MAIN_WEAPON"),
            "mismatched item_row_id must fail-closed for stone when ItemInfo exists");
        check(
            !EnhanceService.isEnhanceStone(conn, 9999, "Event_Bind_EnhanceStone", 40, "MAIN_WEAPON"),
            "EnhanceService.isEnhanceStone must fail-closed on mismatched item_row_id when ItemInfo exists");
        check(
            !EnhanceService.isEnhanceStone(conn, 0, "Event_Bind_EnhanceStone", 40, "MAIN_WEAPON"),
            "EnhanceService.isEnhanceStone must fail-closed on missing row when ItemInfo exists");
        check(
            EnhanceItemCatalog.runeBonusBps(conn, 9999, "RubyRune", 65, 15, "MAIN_WEAPON") == 0,
            "mismatched item_row_id must fail-closed for rune when ItemInfo exists");
        check(
            EnhanceSync.runeBonusBps(conn, 9999, "RubyRune", 65, 15, "MAIN_WEAPON") == 0
                && EnhanceSync.runeBonusBps(conn, 0, "RubyRune", 65, 15, "MAIN_WEAPON") == 0,
            "EnhanceSync.runeBonusBps must fail-closed on mismatched row_id or missing row when ItemInfo exists");
        check(
            !EnhanceItemCatalog.isProtectionItem(conn, 9999, "Event_Bind_ProtectScroll", 40, 10, "MAIN_WEAPON"),
            "mismatched item_row_id must fail-closed for protection item when ItemInfo exists");
        check(
            !EnhanceSync.isProtectionItem(conn, 9999, "Event_Bind_ProtectScroll", 40, 10, "MAIN_WEAPON")
                && !EnhanceSync.isProtectionItem(conn, 0, "Event_Bind_ProtectScroll", 40, 10, "MAIN_WEAPON"),
            "EnhanceSync.isProtectionItem must fail-closed on mismatched row_id or missing row when ItemInfo exists");

        int r1 = EnhanceItemCatalog.runeBonusBps(conn, 120, "Rune_Rate1", 40, 10, "MAIN_WEAPON");
        int r2 = EnhanceItemCatalog.runeBonusBps(conn, 121, "Rune_Rate2", 40, 10, "MAIN_WEAPON");
        int r50 = EnhanceItemCatalog.runeBonusBps(conn, 122, "Rune_Rate50", 40, 10, "MAIN_WEAPON");
        int r100 = EnhanceItemCatalog.runeBonusBps(conn, 123, "Rune_Rate100", 40, 10, "MAIN_WEAPON");
        int r150 = EnhanceItemCatalog.runeBonusBps(conn, 124, "Rune_Rate150", 40, 10, "MAIN_WEAPON");
        int rBps = EnhanceItemCatalog.runeBonusBps(conn, 125, "Rune_Bps750", 40, 10, "MAIN_WEAPON");
        check(
            r1 == 100 && r2 == 200 && r50 == 5000 && r100 == 10000 && r150 == 10000 && rBps == 750,
            "rune bonus bps must follow explicit percentage/bps units without 1.0 inversion");
        check(r1 < r2 && r2 < r50 && r50 < r100, "rune bonus bps must be strictly monotonic");

        int s1 = EnhanceService.vanillaChanceBps(conn, 1);
        int s2 = EnhanceService.vanillaChanceBps(conn, 2);
        int s50 = EnhanceService.vanillaChanceBps(conn, 3);
        int s100 = EnhanceService.vanillaChanceBps(conn, 4);
        int s150 = EnhanceService.vanillaChanceBps(conn, 5);
        check(
            s1 == 100 && s2 == 200 && s50 == 5000 && s100 == 10000 && s150 == 10000,
            "SDB EnhanceInfo SuccessRate must follow explicit percentage units without 1.0 inversion");
        check(s1 < s2 && s2 < s50 && s50 < s100, "SDB EnhanceInfo rates must be strictly monotonic");
      }
    }

    Path noTablePath = dir.resolve("no-iteminfo.db");
    try (Database db = new Database(noTablePath.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      check(
          EnhanceItemCatalog.isEnhanceStone(conn, 9999, "Event_Bind_EnhanceStone", 40, "MAIN_WEAPON")
              && EnhanceService.isEnhanceStone(conn, 9999, "Event_Bind_EnhanceStone", 40, "MAIN_WEAPON"),
          "missing ItemInfo table still allows built-in stone fallback");
      check(
          EnhanceItemCatalog.runeBonusBps(conn, 9999, "RubyRune", 65, 15, "MAIN_WEAPON") == 1000
              && EnhanceSync.runeBonusBps(conn, 9999, "RubyRune", 65, 15, "MAIN_WEAPON") == 1000,
          "missing ItemInfo table still allows built-in rune fallback");
      check(
          EnhanceItemCatalog.isProtectionItem(conn, 9999, "Event_Bind_ProtectScroll", 40, 10, "MAIN_WEAPON")
              && EnhanceSync.isProtectionItem(conn, 9999, "Event_Bind_ProtectScroll", 40, 10, "MAIN_WEAPON"),
          "missing ItemInfo table still allows built-in protection fallback");
    }
    System.out.println("PASS fail-closed validation and monotonic percentage/bps unit conversion");

  }

  private static void testFailClosedCatalogGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("fail-closed.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      seedFullSdbSchema(db);
      seedFailClosedFixtures(db);
      verifyZeroRowIdGuards(db);
      verifyMalformedRangeAndPartGuards(db);
      verifyNoneEffectAndMaterialTabRunes(db);
      System.out.println("PASS fail-closed catalog guards (row_id=0, ranges, part, NONE rune, MATERIAL_TAB)");
    } finally {
      db.close();
    }
  }

  private static void seedFailClosedFixtures(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(40,'Sword_Lv70','EQUIPMENT_TAB','MAIN_WEAPON','true','70','','','',''),"
            + "(41,'EnhanceStone_Bracket_30_44','CONSUME_TAB','','','30','ENHANCE','','','[30,44]'),"
            + "(42,'EnhanceStone_BracketSpace_30_44','CONSUME_TAB','','','30','ENHANCE','','','[30, 44]'),"
            + "(43,'EnhanceStone_BadAlpha','CONSUME_TAB','','','30','ENHANCE','','','(abc,def)'),"
            + "(44,'EnhanceStone_SingleVal','CONSUME_TAB','','','30','ENHANCE','','','10'),"
            + "(45,'EnhanceStone_Inverted','CONSUME_TAB','','','30','ENHANCE','','','(50, 30)'),"
            + "(46,'EnhanceStone_Unlimited','CONSUME_TAB','','','30','ENHANCE','','','(0, 0)'),"
            + "(47,'RubyRune_BadEnhRange','CONSUME_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate|EnhanceLevelRange','0.10|(bad,range)','(0, 0)'),"
            + "(48,'RubyRune_BadMinMax','CONSUME_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate|MinEnhanceLevel|MaxEnhanceLevel','0.10|abc|15','(0, 0)'),"
            + "(49,'RubyRune_InvertedMinMax','CONSUME_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate|MinEnhanceLevel|MaxEnhanceLevel','0.10|16|10','(0, 0)'),"
            + "(50,'Craft_Potion_Luck','CONSUME_TAB','','','40','NONE',"
            + "'SuccessRate','0.20','(0, 0)'),"
            + "(51,'CN_Cash_RubyRune_MatTab','MATERIAL_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate','15.0','(0, 0)'),"
            + "(52,'CN_Cash_RubyRune_ConsumeTab','CONSUME_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate','15.0','(0, 0)'),"
            + "(53,'RubyRune_MatTab_Inf','MATERIAL_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate','Infinity','(0, 0)'),"
            + "(54,'RubyRune_MatTab_NegInf','MATERIAL_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate','-Infinity','(0, 0)'),"
            + "(55,'RubyRune_MatTab_NaN','MATERIAL_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate','NaN','(0, 0)'),"
            + "(56,'RubyRune_MatTab_Neg','MATERIAL_TAB','','','65','ENHANCE_ADD_RATE',"
            + "'AddSuccessRate','-5.0','(0, 0)')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level,expire_time)"
            + " VALUES"
            + "(40,1,3,3,9100,0,'Sword_Lv70',40,1,0,0,10,''),"
            + "(41,1,20,20,9101,0,'EnhanceStone_2',0,5,0,1,0,''),"
            + "(42,1,21,21,9102,0,'Unique_Sub_EnhanceStone_ACBind',0,5,0,1,0,''),"
            + "(43,1,22,22,9103,0,'Craft_Potion_Luck',50,5,0,1,0,''),"
            + "(44,1,23,23,9104,0,'CN_Cash_RubyRune_MatTab',51,5,0,3,0,'')");
  }

  private static void verifyZeroRowIdGuards(Database db) throws Exception {
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    long stackBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=41");
    var svc = new EnhanceService(db, new FixedRng(0));

    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 3, 20, "EnhanceStone_2"),
        "item_row_id=0 EnhanceStone_2 (30,44) must reject Lv70 weapon");
    check(
        queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
        "rejected item_row_id=0 EnhanceStone_2 must not deduct gold");
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=41") == stackBefore,
        "rejected item_row_id=0 EnhanceStone_2 must not deduct stack");

    expectIllegalArg(
        () -> applyNormal(svc, 1, 0, 0, 21, "Unique_Sub_EnhanceStone_ACBind"),
        "item_row_id=0 SUB_WEAPON stone must reject MAIN_WEAPON");

    var okLv40 = svc.apply(1, 0, 0, 20, "EnhanceStone_2");
    check(
        okLv40.improved() && okLv40.level() == 11,
        "item_row_id=0 EnhanceStone_2 still upgrades Lv40 weapon");
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=41") == stackBefore - 1,
        "valid item_row_id=0 EnhanceStone_2 decrements stack by 1");
  }

  private static void verifyMalformedRangeAndPartGuards(Database db) throws Exception {
    try (Connection conn = db.open()) {
      check(
          !EnhanceService.isEnhanceStone(conn, 41, "EnhanceStone_Bracket_30_44", 70, "MAIN_WEAPON"),
          "[30,44] stone must reject Lv70 weapon");
      check(
          EnhanceService.isEnhanceStone(conn, 42, "EnhanceStone_BracketSpace_30_44", 40, "MAIN_WEAPON"),
          "[30, 44] stone must accept Lv40 weapon");
      check(
          EnhanceService.isEnhanceStone(conn, 20, "EnhanceStone_2", 40, "MAIN_WEAPON"),
          "(30, 44) stone must accept Lv40 weapon");
      check(
          EnhanceService.isEnhanceStone(conn, 46, "EnhanceStone_Unlimited", 70, "MAIN_WEAPON"),
          "(0, 0) stone must accept Lv70 weapon");
      check(
          !EnhanceService.isEnhanceStone(conn, 43, "EnhanceStone_BadAlpha", 40, "MAIN_WEAPON"),
          "(abc,def) range must fail closed");
      check(
          !EnhanceService.isEnhanceStone(conn, 44, "EnhanceStone_SingleVal", 40, "MAIN_WEAPON"),
          "single-value '10' range must fail closed");
      check(
          !EnhanceService.isEnhanceStone(conn, 45, "EnhanceStone_Inverted", 40, "MAIN_WEAPON"),
          "inverted (50, 30) range must fail closed");
      check(
          !EnhanceService.isEnhanceStone(conn, 22, "Unique_Sub_EnhanceStone_ACBind", 65, ""),
          "blank targetEquipPart must fail closed for part-restricted stone");
      check(
          !EnhanceService.isEnhanceStone(conn, 22, "Unique_Sub_EnhanceStone_ACBind", 65, null),
          "null targetEquipPart must fail closed for part-restricted stone");
      check(
          !EnhanceService.isEnhanceStone(conn, -5L, "EnhanceStone_2", 70, "MAIN_WEAPON")
              && EnhanceService.isEnhanceStone(conn, -5L, "EnhanceStone_2", 40, "MAIN_WEAPON"),
          "negative itemRowId safely falls back by Id without parameter binding error");
      check(
          EnhanceSync.runeBonusBps(conn, 47, "RubyRune_BadEnhRange", 65, 10, "MAIN_WEAPON") == 0,
          "malformed EnhanceLevelRange must fail closed");
      check(
          EnhanceSync.runeBonusBps(conn, 48, "RubyRune_BadMinMax", 65, 10, "MAIN_WEAPON") == 0,
          "malformed MinEnhanceLevel must fail closed");
      check(
          EnhanceSync.runeBonusBps(conn, 49, "RubyRune_InvertedMinMax", 65, 12, "MAIN_WEAPON") == 0,
          "inverted MinEnhanceLevel/MaxEnhanceLevel must fail closed");
    }
  }

  private static void verifyNoneEffectAndMaterialTabRunes(Database db) throws Exception {
    try (Connection conn = db.open()) {
      check(
          EnhanceSync.runeBonusBps(conn, 50, "Craft_Potion_Luck", 40, 10, "MAIN_WEAPON") == 0,
          "NONE-effect non-rune consumable with SuccessRate=0.20 must return 0 bps");
      check(
          EnhanceSync.runeBonusBps(conn, 51, "CN_Cash_RubyRune_MatTab", 65, 15, "MAIN_WEAPON") == 1500
              && EnhanceSync.runeBonusBps(conn, 52, "CN_Cash_RubyRune_ConsumeTab", 65, 15, "MAIN_WEAPON") == 1500,
          "MATERIAL_TAB and CONSUME_TAB valid runes share identical 15.0 -> 1500 bps conversion");
      check(
          EnhanceSync.runeBonusBps(conn, 53, "RubyRune_MatTab_Inf", 65, 15, "MAIN_WEAPON") == 0
              && EnhanceSync.runeBonusBps(conn, 54, "RubyRune_MatTab_NegInf", 65, 15, "MAIN_WEAPON") == 0
              && EnhanceSync.runeBonusBps(conn, 55, "RubyRune_MatTab_NaN", 65, 15, "MAIN_WEAPON") == 0
              && EnhanceSync.runeBonusBps(conn, 56, "RubyRune_MatTab_Neg", 65, 15, "MAIN_WEAPON") == 0,
          "MATERIAL_TAB non-finite and negative rune rates must return 0 bps without fallback");
    }
    expectIllegalArg(
        () -> applyRune(db, 0, 0, 1, "EnhanceStone_2", Map.of(22, 1), false),
        "NONE-effect non-rune consumable must be rejected by EnhanceSync.applyWithRunes");

    var matTabRes =
        EnhanceSync.applyWithRunes(
            db, 1, 0, 1, 2, "EnhanceStone_66_70", Map.of(23, 1), false, new FixedRng(0), List.of());
    check(
        matTabRes.bonusBps() == 1500 && matTabRes.attempt().improved(),
        "MATERIAL_TAB valid rune applies 1500 bps in EnhanceSync.applyWithRunes");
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
            + "'AddSuccessRate|EnhanceLevelRange','10.0|(15, 16)','(0, 0)'),"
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
