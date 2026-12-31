/* 【模块职责】独立实弹验证 L064_EnhanceCatalogFailClosedGuard 覆盖缺表回退、item_row_id 强绑定 fail-closed 与统一区间/部位校验。
 * 【上游入口与下游输出】在临时目录 SQLite 库中构造完整与精简 ItemInfo 场景，调用 L064_EnhanceCatalogFailClosedGuard 并断言 6 组用例。
 * 【线程模型与不变量】全程仅操作临时目录 SQLite 文件，退出前自动清理，不修改任何存量业务或数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整守卫胶囊或目录约束后编译并运行 org.jfzr.redteam.fuzz.L064_EnhanceCatalogFailClosedTest。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L064_EnhanceCatalogFailClosedGuard;

public final class L064_EnhanceCatalogFailClosedTest {
  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l064-enhance-catalog-fail-closed-");
    try {
      testFullSdbCases(tmpDir.resolve("full-sdb.db"));
      testMissingItemInfoFallback(tmpDir.resolve("no-iteminfo.db"));
      testRangeAndEquipPartMatrix();
      System.out.println("ALL L064 ENHANCE CATALOG FAIL-CLOSED GUARD TESTS PASSED (6/6)");
    } finally {
      try (var stream = Files.list(tmpDir)) {
        for (Path p : stream.toList()) {
          Files.deleteIfExists(p);
        }
      }
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void testFullSdbCases(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      seedItemInfo(conn);
      verifyCase1UnregisteredRowIdRejected(conn);
      verifyCase2MismatchedRowIdRejected(conn);
      verifyCase3NonPositiveRowIdFallbackById(conn);
      verifyCase4BracketAndParenRangeEquivalence(conn);
      verifyCase5OutOfRangeMalformedAndPartFailClosed(conn);
    }
  }

  private static void seedItemInfo(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT,"
              + " UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT,"
              + " UsableInfo_Params_value TEXT, UsableInfo_TargetLimitItemLevel TEXT)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(20,'EnhanceStone_2','CONSUME_TAB','','','30','ENHANCE','','','(30, 44)'),"
              + "(21,'EnhanceStone_Bracket','CONSUME_TAB','','','30','ENHANCE','','','[30, 44]'),"
              + "(22,'Unique_Sub_EnhanceStone_ACBind','CONSUME_TAB','','','65','ENHANCE',"
              + "'TargetEquipPart','SUB_WEAPON','(0, 0)'),"
              + "(23,'CN_Enhance_DestroyShield_TG10_01_Bind','CONSUME_TAB','','','40',"
              + "'ENHANCE_PROTECT','EnhanceLevelRange','(10, 10)','(0, 0)'),"
              + "(25,'RubyRune','CONSUME_TAB','','','65','ENHANCE_ADD_RATE',"
              + "'AddSuccessRate|EnhanceLevelRange','10.0|(15, 16)','(0, 0)'),"
              + "(26,'CN_Cash_RubyRune_MatTab','MATERIAL_TAB','','','65','ENHANCE_ADD_RATE',"
              + "'AddSuccessRate','0.15','(0, 0)'),"
              + "(30,'EnhanceStone_BadRange','CONSUME_TAB','','','40','ENHANCE','','','(abc,def)'),"
              + "(31,'EnhanceStone_Inverted','CONSUME_TAB','','','40','ENHANCE','','','(50, 30)'),"
              + "(32,'EnhanceStone_Negative','CONSUME_TAB','','','40','ENHANCE','','','(-5, 40)'),"
              + "(33,'EnhanceStone_SingleVal','CONSUME_TAB','','','40','ENHANCE','','','10'),"
              + "(34,'Rune_SingleValRange','CONSUME_TAB','','','40','ENHANCE_ADD_RATE',"
              + "'AddSuccessRate|EnhanceLevelRange','5.0|10','(0, 0)'),"
              + "(35,'Prot_SingleValRange','CONSUME_TAB','','','40','ENHANCE_PROTECT',"
              + "'EnhanceLevelRange','10','(0, 0)')");
    }
  }

  private static void verifyCase1UnregisteredRowIdRejected(Connection conn) throws Exception {
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 9999L, "Event_Bind_EnhanceStone", 40, "MAIN_WEAPON"),
        "Case 1: unregistered item_row_id=9999 Event_Bind_EnhanceStone must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 9999L, "EnhanceStone_2", 40, "MAIN_WEAPON"),
        "Case 1: unregistered item_row_id=9999 EnhanceStone_2 must fail-closed without Id fallback");
    System.out.println("PASS [1/6] unregistered item_row_id > 0 enhance stone rejected");
  }

  private static void verifyCase2MismatchedRowIdRejected(Connection conn) throws Exception {
    // row_id=25 belongs to RubyRune, NOT EnhanceStone_2; row_id=20 belongs to EnhanceStone_2, NOT RubyRune/TG10.
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 25L, "EnhanceStone_2", 40, "MAIN_WEAPON"),
        "Case 2: mismatched item_row_id=25 for EnhanceStone_2 must fail-closed");
    check(
        L064_EnhanceCatalogFailClosedGuard.runeBonusBps(
                conn, 9999L, "RubyRune", 65, 15, "MAIN_WEAPON")
            == 0,
        "Case 2: unregistered item_row_id=9999 for RubyRune must return 0");
    check(
        L064_EnhanceCatalogFailClosedGuard.runeBonusBps(
                conn, 20L, "RubyRune", 65, 15, "MAIN_WEAPON")
            == 0,
        "Case 2: mismatched item_row_id=20 for RubyRune must return 0");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isProtectionItem(
            conn, 9999L, "CN_Enhance_DestroyShield_TG10_01_Bind", 40, 10, "MAIN_WEAPON"),
        "Case 2: unregistered item_row_id=9999 for TG10 protection must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isProtectionItem(
            conn, 20L, "CN_Enhance_DestroyShield_TG10_01_Bind", 40, 10, "MAIN_WEAPON"),
        "Case 2: mismatched item_row_id=20 for TG10 protection must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isProtectionItem(
            conn, 9999L, "Event_Bind_ProtectScroll", 40, 10, "MAIN_WEAPON"),
        "Case 2: unregistered item_row_id=9999 for Event_Bind_ProtectScroll must fail-closed");
    System.out.println(
        "PASS [2/6] mismatched item_row_id > 0 stone/rune/protection all fail-closed");
  }

  private static void verifyCase3NonPositiveRowIdFallbackById(Connection conn) throws Exception {
    check(
        L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 0L, "EnhanceStone_2", 40, "MAIN_WEAPON"),
        "Case 3: item_row_id=0 EnhanceStone_2 falls back by Id and accepts Lv40");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 0L, "EnhanceStone_2", 70, "MAIN_WEAPON"),
        "Case 3: item_row_id=0 EnhanceStone_2 still enforces (30,44) and rejects Lv70");
    check(
        L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, -5L, "EnhanceStone_2", 40, "MAIN_WEAPON"),
        "Case 3: negative item_row_id=-5 EnhanceStone_2 safely falls back by Id");
    check(
        L064_EnhanceCatalogFailClosedGuard.runeBonusBps(
                conn, 0L, "RubyRune", 65, 15, "MAIN_WEAPON")
            == 1000,
        "Case 3: item_row_id=0 RubyRune falls back by Id and returns 1000 bps");
    check(
        L064_EnhanceCatalogFailClosedGuard.runeBonusBps(
                conn, 26L, "CN_Cash_RubyRune_MatTab", 65, 15, "MAIN_WEAPON")
            == 1500,
        "Case 3: exact row_id=26 MATERIAL_TAB rune returns 1500 bps");
    check(
        L064_EnhanceCatalogFailClosedGuard.isProtectionItem(
            conn, 0L, "CN_Enhance_DestroyShield_TG10_01_Bind", 40, 10, "MAIN_WEAPON"),
        "Case 3: item_row_id=0 TG10 protection falls back by Id and accepts +10");
    System.out.println("PASS [3/6] valid item_row_id <= 0 Id fallback accepted with constraints");
  }

  private static void verifyCase4BracketAndParenRangeEquivalence(Connection conn) throws Exception {
    check(
        L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 20L, "EnhanceStone_2", 40, "MAIN_WEAPON"),
        "Case 4: (30, 44) stone accepts Lv40");
    check(
        L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 21L, "EnhanceStone_Bracket", 40, "MAIN_WEAPON"),
        "Case 4: [30, 44] stone accepts Lv40 equivalently to (30, 44)");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 21L, "EnhanceStone_Bracket", 70, "MAIN_WEAPON"),
        "Case 4: [30, 44] stone rejects Lv70");
    System.out.println("PASS [4/6] [30, 44] and (30, 44) range equivalence verified");
  }

  private static void verifyCase5OutOfRangeMalformedAndPartFailClosed(Connection conn)
      throws Exception {
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 30L, "EnhanceStone_BadRange", 40, "MAIN_WEAPON"),
        "Case 5: (abc,def) range must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 31L, "EnhanceStone_Inverted", 40, "MAIN_WEAPON"),
        "Case 5: inverted (50, 30) range must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 32L, "EnhanceStone_Negative", 10, "MAIN_WEAPON"),
        "Case 5: negative (-5, 40) range must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 33L, "EnhanceStone_SingleVal", 40, "MAIN_WEAPON"),
        "Case 5: single-value SDB range '10' must fail-closed for stone");
    check(
        L064_EnhanceCatalogFailClosedGuard.runeBonusBps(
                conn, 34L, "Rune_SingleValRange", 40, 10, "MAIN_WEAPON")
            == 0,
        "Case 5: malformed SDB EnhanceLevelRange '10' must fail-closed for rune");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isProtectionItem(
            conn, 35L, "Prot_SingleValRange", 40, 10, "MAIN_WEAPON"),
        "Case 5: malformed SDB EnhanceLevelRange '10' must fail-closed for protection");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 22L, "Unique_Sub_EnhanceStone_ACBind", 65, ""),
        "Case 5: empty targetEquipPart must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 22L, "Unique_Sub_EnhanceStone_ACBind", 65, null),
        "Case 5: null targetEquipPart must fail-closed");
    check(
        !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 22L, "Unique_Sub_EnhanceStone_ACBind", 65, "MAIN_WEAPON"),
        "Case 5: mismatched targetEquipPart MAIN_WEAPON vs SUB_WEAPON must fail-closed");
    check(
        L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
            conn, 22L, "Unique_Sub_EnhanceStone_ACBind", 65, "SUB_WEAPON"),
        "Case 5: matching targetEquipPart SUB_WEAPON accepted");
    System.out.println("PASS [5/6] out-of-range, malformed range, and equipPart fail-closed");
  }

  private static void testMissingItemInfoFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open()) {
      check(
          L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
              conn, 9999L, "Event_Bind_EnhanceStone", 40, "MAIN_WEAPON"),
          "Case 6: missing ItemInfo falls back to stone whitelist without SQLiteException");
      check(
          !L064_EnhanceCatalogFailClosedGuard.isEnhanceStone(
              conn, 9999L, "CN_EnhanceStone_Fix10_100Per_01_Bind", 40, "MAIN_WEAPON"),
          "Case 6: missing ItemInfo still rejects non-official fix stone");
      check(
          L064_EnhanceCatalogFailClosedGuard.runeBonusBps(
                  conn, 9999L, "RubyRune", 65, 15, "MAIN_WEAPON")
              == 1000,
          "Case 6: missing ItemInfo falls back to rune whitelist (1000 bps)");
      check(
          L064_EnhanceCatalogFailClosedGuard.isProtectionItem(
              conn, 9999L, "Event_Bind_ProtectScroll", 40, 10, "MAIN_WEAPON"),
          "Case 6: missing ItemInfo falls back to protection whitelist");
      check(
          !L064_EnhanceCatalogFailClosedGuard.isProtectionItem(
              conn, 9999L, "Reidentify_Lock_Protect_Stone", 40, 10, "MAIN_WEAPON"),
          "Case 6: missing ItemInfo still rejects non-protection lock stone");
    }
    System.out.println(
        "PASS [6/6] missing ItemInfo table throws no SQLiteException and uses static whitelist");
  }

  private static void testRangeAndEquipPartMatrix() {
    check(
        L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("[30, 44]", 30)
            && L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("[30, 44]", 44)
            && !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("[30, 44]", 45),
        "matchesStrictRange handles [30, 44] bounds");
    check(
        L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("(30, 44)", 40)
            && L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("30~44", 40)
            && L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("30-44", 40),
        "matchesStrictRange handles (), ~, and - separators");
    check(
        L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("10", 10)
            && !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("10", 40),
        "matchesStrictRange handles single-value exact match");
    check(
        L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("(0, 0)", 70)
            && L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("[0, 0]", 70)
            && L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("", 70)
            && L064_EnhanceCatalogFailClosedGuard.matchesStrictRange(null, 70),
        "matchesStrictRange treats blank and (0,0)/[0,0] as unbounded");
    check(
        !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("(50, 30)", 40)
            && !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("(-1, 40)", 10)
            && !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("[30, 44)", 40)
            && !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("abc,def", 40)
            && !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("()", 40)
            && !L064_EnhanceCatalogFailClosedGuard.matchesStrictRange("[]", 40),
        "matchesStrictRange fails closed on inverted, negative, mismatched-bracket, and malformed inputs");
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
