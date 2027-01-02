/* 【模块职责】L127 安全回归测试：验证 EnhanceItemCatalog 符文加成有限值校验、范围解析 fail-closed 与负 rowId 绑定隔离。
 * 【上游入口与下游输出】独立临时 SQLite ItemInfo 表驱动 EnhanceItemCatalog 公开入口与 readItemMeta 反射校验。
 * 【线程模型与不变量】仅使用临时目录数据库并在结束时清理；任何非有限数值、畸形范围与负边界均不得放行或产生非法加成。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 EnhanceItemCatalog 解析或 SQL 查询后必须通过本回归与 EnhanceSdbRecognitionRegression。
 */
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.EnhanceItemCatalog;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;

public final class L127EnhanceItemCatalogFailClosedTest {
  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l127-enhance-catalog-");
    Path dbPath = dir.resolve("catalog-hardening.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedItemInfo(db);
      try (Connection conn = db.open()) {
        verifyNonFiniteAndNegativeBonusRejected(conn);
        verifyMalformedTargetLevelRangeFailClosed(conn);
        verifyMalformedEnhanceRangeFailClosed(conn);
        verifyProtectionItemMalformedRangeFailClosed(conn);
        verifyValidRangeFormatsAccepted(conn);
        verifyNegativeRowIdBinding(conn);
      }
      System.out.println("ALL L127 ENHANCE ITEM CATALOG FAIL-CLOSED CHECKS PASSED");
    } finally {
      try (var stream = Files.list(dir)) {
        for (Path p : stream.toList()) {
          Files.deleteIfExists(p);
        }
      }
      Files.deleteIfExists(dir);
    }
  }

  private static void seedItemInfo(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " EquipInfo_EquipPart TEXT, UsableInfo_UseEffect TEXT,"
              + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT,"
              + " UsableInfo_TargetLimitItemLevel TEXT)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Custom_Rune_Inf','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','Infinity','(0, 0)'),"
              + "(102,'Custom_Rune_NaN','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','NaN','(0, 0)'),"
              + "(103,'Custom_Rune_NegInf','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','-Infinity','(0, 0)'),"
              + "(104,'Custom_Rune_Neg','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','-10','(0, 0)'),"
              + "(105,'Custom_Rune_Valid','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','15.0','(0, 0)'),"
              + "(106,'Custom_Rune_Mat_Inf','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','Infinity','(0, 0)'),"
              + "(107,'Custom_Rune_Mat_Valid','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','15.0','(0, 0)'),"
              + "(201,'Stone_BadAlpha','CONSUME_TAB','','ENHANCE','','','(abc,def)'),"
              + "(202,'Stone_BadNegMin','CONSUME_TAB','','ENHANCE','','','(-5,10)'),"
              + "(203,'Stone_BadNegMax','CONSUME_TAB','','ENHANCE','','','(10,-5)'),"
              + "(204,'Stone_BadInverted','CONSUME_TAB','','ENHANCE','','','(20,10)'),"
              + "(205,'Stone_BadZeroMax','CONSUME_TAB','','ENHANCE','','','(10,0)'),"
              + "(206,'Stone_BadEmptyParen','CONSUME_TAB','','ENHANCE','','','()'),"
              + "(207,'Stone_BadUnclosed','CONSUME_TAB','','ENHANCE','','','(10,20'),"
              + "(208,'Stone_BadTrailingSep','CONSUME_TAB','','ENHANCE','','','10,'),"
              + "(301,'Rune_BadMinNonNum','CONSUME_TAB','','ENHANCE_ADD_RATE',"
              + "'SuccessRate|MinEnhanceLevel|MaxEnhanceLevel','0.10|abc|15','(0, 0)'),"
              + "(302,'Rune_BadMaxNonNum','CONSUME_TAB','','ENHANCE_ADD_RATE',"
              + "'SuccessRate|MinEnhanceLevel|MaxEnhanceLevel','0.10|10|xyz','(0, 0)'),"
              + "(303,'Rune_BadNegMin','CONSUME_TAB','','ENHANCE_ADD_RATE',"
              + "'SuccessRate|MinEnhanceLevel|MaxEnhanceLevel','0.10|-1|15','(0, 0)'),"
              + "(304,'Rune_BadNegMax','CONSUME_TAB','','ENHANCE_ADD_RATE',"
              + "'SuccessRate|MinEnhanceLevel|MaxEnhanceLevel','0.10|10|-5','(0, 0)'),"
              + "(305,'Rune_BadInvertedMinMax','CONSUME_TAB','','ENHANCE_ADD_RATE',"
              + "'SuccessRate|MinEnhanceLevel|MaxEnhanceLevel','0.10|15|10','(0, 0)'),"
              + "(306,'Rune_MinOnly','CONSUME_TAB','','ENHANCE_ADD_RATE',"
              + "'SuccessRate|MinEnhanceLevel','10.0|12','(0, 0)'),"
              + "(307,'Rune_MaxOnly','CONSUME_TAB','','ENHANCE_ADD_RATE',"
              + "'SuccessRate|MaxEnhanceLevel','10.0|12','(0, 0)'),"
              + "(401,'Protect_BadRangeAlpha','CONSUME_TAB','','ENHANCE_PROTECT',"
              + "'EnhanceLevelRange','(abc,def)','(0, 0)'),"
              + "(402,'Protect_BadRangeNeg','CONSUME_TAB','','ENHANCE_PROTECT',"
              + "'EnhanceLevelRange','(-5,10)','(0, 0)'),"
              + "(403,'Protect_BadMinMax','CONSUME_TAB','','ENHANCE_PROTECT',"
              + "'MinEnhanceLevel|MaxEnhanceLevel','bad|12','(0, 0)'),"
              + "(404,'Protect_BadLevel','CONSUME_TAB','','ENHANCE_PROTECT','','','(abc,def)'),"
              + "(501,'Stone_ValidBlank','CONSUME_TAB','','ENHANCE','','','   '),"
              + "(502,'Stone_ValidParen','CONSUME_TAB','','ENHANCE','','','(30, 44)'),"
              + "(503,'Stone_ValidTilde','CONSUME_TAB','','ENHANCE','','','30~44'),"
              + "(504,'Stone_ValidHyphen','CONSUME_TAB','','ENHANCE','','','30-44'),"
              + "(505,'Stone_ValidComma','CONSUME_TAB','','ENHANCE','','','30,44'),"
              + "(506,'Stone_BadSingle','CONSUME_TAB','','ENHANCE','','','40'),"
              + "(507,'Stone_BadSingleParen','CONSUME_TAB','','ENHANCE','','','(40)'),"
              + "(508,'Protect_BadSingleEnh','CONSUME_TAB','','ENHANCE_PROTECT',"
              + "'TargetEnhanceLevel','10','(0, 0)'),"
              + "(509,'Stone_ValidBracket','CONSUME_TAB','','ENHANCE','','','[30, 44]'),"
              + "(510,'Stone_ValidExactTuple','CONSUME_TAB','','ENHANCE','','','(40, 40)'),"
              + "(511,'Protect_ValidExactEnh','CONSUME_TAB','','ENHANCE_PROTECT',"
              + "'TargetEnhanceLevel','(10, 10)','(0, 0)'),"
              + "(601,'RowId_Check_Rune','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','20.0','(0, 0)'),"
              + "(602,'RowId_Check_Stone','CONSUME_TAB','','ENHANCE','','','(1, 70)')");
    }
  }

  private static void verifyNonFiniteAndNegativeBonusRejected(Connection conn) throws Exception {
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 101, "Custom_Rune_Inf", 60, 10, "MAIN_WEAPON") == 0,
        "V3a: SuccessRate=Infinity must return 0 bps");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 102, "Custom_Rune_NaN", 60, 10, "MAIN_WEAPON") == 0,
        "V3a: SuccessRate=NaN must return 0 bps");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 103, "Custom_Rune_NegInf", 60, 10, "MAIN_WEAPON") == 0,
        "V3a: SuccessRate=-Infinity must return 0 bps");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 104, "Custom_Rune_Neg", 60, 10, "MAIN_WEAPON") == 0,
        "V3a: SuccessRate=-10 must return 0 bps");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 105, "Custom_Rune_Valid", 60, 10, "MAIN_WEAPON")
            == 1500,
        "V3a control: valid CONSUME_TAB SuccessRate=15.0 returns 1500 bps");
    check(
        EnhanceSync.runeBonusBps(conn, 106, "Custom_Rune_Mat_Inf", 60, 10, "MAIN_WEAPON") == 0,
        "V3a: MATERIAL_TAB SuccessRate=Infinity must return 0 bps via EnhanceSync");
    check(
        EnhanceSync.runeBonusBps(conn, 107, "Custom_Rune_Mat_Valid", 60, 10, "MAIN_WEAPON") == 1500,
        "V3a control: valid MATERIAL_TAB SuccessRate=15.0 matches CONSUME_TAB 1500 bps");
    System.out.println("PASS [V3a]: parseBonusBps rejects Infinity/-Infinity/NaN/negative");
  }

  private static void verifyMalformedTargetLevelRangeFailClosed(Connection conn) throws Exception {
    long[] badIds = {201, 202, 203, 204, 205, 206, 207, 208};
    String[] badNames = {
      "Stone_BadAlpha",
      "Stone_BadNegMin",
      "Stone_BadNegMax",
      "Stone_BadInverted",
      "Stone_BadZeroMax",
      "Stone_BadEmptyParen",
      "Stone_BadUnclosed",
      "Stone_BadTrailingSep"
    };
    for (int i = 0; i < badIds.length; i++) {
      check(
          !EnhanceItemCatalog.isEnhanceStone(conn, badIds[i], badNames[i], 10, "MAIN_WEAPON"),
          "V3b: malformed TargetLimitItemLevel must fail-closed for " + badNames[i]);
    }
    System.out.println("PASS [V3b]: matchesRange fails closed on malformed level ranges");
  }

  private static void verifyMalformedEnhanceRangeFailClosed(Connection conn) throws Exception {
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 301, "Rune_BadMinNonNum", 60, 12, "MAIN_WEAPON") == 0,
        "V3c: non-numeric MinEnhanceLevel must fail-closed");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 302, "Rune_BadMaxNonNum", 60, 12, "MAIN_WEAPON") == 0,
        "V3c: non-numeric MaxEnhanceLevel must fail-closed");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 303, "Rune_BadNegMin", 60, 12, "MAIN_WEAPON") == 0,
        "V3c: negative MinEnhanceLevel must fail-closed");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 304, "Rune_BadNegMax", 60, 12, "MAIN_WEAPON") == 0,
        "V3c: negative MaxEnhanceLevel must fail-closed");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 305, "Rune_BadInvertedMinMax", 60, 12, "MAIN_WEAPON")
            == 0,
        "V3c: inverted MinEnhanceLevel > MaxEnhanceLevel must fail-closed");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 306, "Rune_MinOnly", 60, 12, "MAIN_WEAPON") == 1000
            && EnhanceItemCatalog.runeBonusBps(conn, 306, "Rune_MinOnly", 60, 11, "MAIN_WEAPON")
                == 0,
        "V3c control: MinEnhanceLevel-only allows >=12 and rejects 11");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 307, "Rune_MaxOnly", 60, 12, "MAIN_WEAPON") == 1000
            && EnhanceItemCatalog.runeBonusBps(conn, 307, "Rune_MaxOnly", 60, 13, "MAIN_WEAPON")
                == 0,
        "V3c control: MaxEnhanceLevel-only allows <=12 and rejects 13");
    System.out.println("PASS [V3c]: matchesEnhanceRange fails closed on malformed min/max");
  }

  private static void verifyProtectionItemMalformedRangeFailClosed(Connection conn)
      throws Exception {
    check(
        !EnhanceItemCatalog.isProtectionItem(
            conn, 401, "Protect_BadRangeAlpha", 60, 10, "MAIN_WEAPON"),
        "V3d: protection item with (abc,def) EnhanceLevelRange must fail-closed");
    check(
        !EnhanceItemCatalog.isProtectionItem(
            conn, 402, "Protect_BadRangeNeg", 60, 10, "MAIN_WEAPON"),
        "V3d: protection item with (-5,10) EnhanceLevelRange must fail-closed");
    check(
        !EnhanceItemCatalog.isProtectionItem(
            conn, 403, "Protect_BadMinMax", 60, 10, "MAIN_WEAPON"),
        "V3d: protection item with non-numeric MinEnhanceLevel must fail-closed");
    check(
        !EnhanceItemCatalog.isProtectionItem(conn, 404, "Protect_BadLevel", 60, 10, "MAIN_WEAPON"),
        "V3d: protection item with malformed TargetLimitItemLevel must fail-closed");
    System.out.println("PASS [V3d]: protection items fail closed on malformed ranges");
  }

  private static void verifyValidRangeFormatsAccepted(Connection conn) throws Exception {
    check(
        EnhanceItemCatalog.isEnhanceStone(conn, 501, "Stone_ValidBlank", 99, "MAIN_WEAPON"),
        "blank TargetLimitItemLevel remains unrestricted");
    long[] rangeIds = {502, 503, 504, 505, 509};
    String[] rangeNames = {
      "Stone_ValidParen", "Stone_ValidTilde", "Stone_ValidHyphen", "Stone_ValidComma", "Stone_ValidBracket"
    };
    for (int i = 0; i < rangeIds.length; i++) {
      check(
          EnhanceItemCatalog.isEnhanceStone(conn, rangeIds[i], rangeNames[i], 30, "MAIN_WEAPON")
              && EnhanceItemCatalog.isEnhanceStone(
                  conn, rangeIds[i], rangeNames[i], 44, "MAIN_WEAPON")
              && !EnhanceItemCatalog.isEnhanceStone(
                  conn, rangeIds[i], rangeNames[i], 29, "MAIN_WEAPON")
              && !EnhanceItemCatalog.isEnhanceStone(
                  conn, rangeIds[i], rangeNames[i], 45, "MAIN_WEAPON"),
          "valid range format works for " + rangeNames[i]);
    }
    check(
        !EnhanceItemCatalog.isEnhanceStone(conn, 506, "Stone_BadSingle", 40, "MAIN_WEAPON"),
        "single-value range 40 fails closed under strict 2-element range contract");
    check(
        !EnhanceItemCatalog.isEnhanceStone(conn, 507, "Stone_BadSingleParen", 40, "MAIN_WEAPON"),
        "parenthesized single-value range (40) fails closed under strict 2-element range contract");
    check(
        !EnhanceItemCatalog.isProtectionItem(
            conn, 508, "Protect_BadSingleEnh", 60, 10, "MAIN_WEAPON"),
        "single TargetEnhanceLevel=10 fails closed under strict 2-element range contract");
    check(
        EnhanceItemCatalog.isEnhanceStone(conn, 510, "Stone_ValidExactTuple", 40, "MAIN_WEAPON")
            && !EnhanceItemCatalog.isEnhanceStone(
                conn, 510, "Stone_ValidExactTuple", 41, "MAIN_WEAPON"),
        "exact 2-element range (40, 40) matches 40 and rejects 41");
    check(
        EnhanceItemCatalog.isProtectionItem(
                conn, 511, "Protect_ValidExactEnh", 60, 10, "MAIN_WEAPON")
            && !EnhanceItemCatalog.isProtectionItem(
                conn, 511, "Protect_ValidExactEnh", 60, 11, "MAIN_WEAPON"),
        "exact 2-element TargetEnhanceLevel=(10, 10) matches +10 and rejects +11");
    System.out.println("PASS [compat]: valid SDB range formats (blank/paren/bracket/tilde/hyphen/comma/exact-tuple)");
  }

  private static void verifyNegativeRowIdBinding(Connection conn) throws Exception {
    Method readItemMeta =
        EnhanceItemCatalog.class.getDeclaredMethod(
            "readItemMeta", Connection.class, long.class, String.class, boolean.class);
    readItemMeta.setAccessible(true);

    Object noFallback = readItemMeta.invoke(null, conn, -1L, "RowId_Check_Stone", false);
    check(
        noFallback == null,
        "V3e: readItemMeta(conn, -1L, itemId, false) must return null without shifting SQL params");

    Object withFallback = readItemMeta.invoke(null, conn, -1L, "RowId_Check_Rune", true);
    check(
        withFallback != null,
        "V3e: readItemMeta(conn, -1L, itemId, true) must fall back to Id lookup cleanly");

    check(
        EnhanceItemCatalog.runeBonusBps(conn, -1L, "RowId_Check_Rune", 60, 10, "MAIN_WEAPON")
            == 2000,
        "V3e: runeBonusBps with negative rowId resolves via Id fallback to 2000 bps");
    check(
        EnhanceItemCatalog.isEnhanceStone(conn, -1L, "RowId_Check_Stone", 40, "MAIN_WEAPON")
            && !EnhanceItemCatalog.isEnhanceStone(conn, -1L, "RowId_Check_Stone", 99, "MAIN_WEAPON"),
        "V3e: isEnhanceStone with negative rowId resolves via Id fallback and enforces (1, 70)");
    check(
        !EnhanceItemCatalog.isEnhanceStone(conn, 9999L, "RowId_Check_Stone", 40, "MAIN_WEAPON")
            && !EnhanceService.isEnhanceStone(conn, 9999L, "RowId_Check_Stone", 40, "MAIN_WEAPON")
            && EnhanceItemCatalog.runeBonusBps(conn, 9999L, "RowId_Check_Rune", 60, 10, "MAIN_WEAPON") == 0
            && !EnhanceItemCatalog.isEnhanceStone(conn, -1L, "Missing_Stone_Id", 40, "MAIN_WEAPON"),
        "V3e: positive mismatched rowId and missing Id fail closed without Id fallback");
    System.out.println("PASS [V3e]: negative rowId skips row_id query and binds SQL placeholders 1:1");
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
