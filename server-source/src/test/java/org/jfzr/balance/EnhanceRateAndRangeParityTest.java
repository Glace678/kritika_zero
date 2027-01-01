/* 【模块职责】回归验证 CONSUME_TAB 与 MATERIAL_TAB 强化加成换算一致性、非有限值拒收及范围解析统一契约。
 * 【上游入口与下游输出】独立临时 SQLite ItemInfo 表驱动 EnhanceItemCatalog 与 EnhanceService 公开及包级校验入口。
 * 【线程模型与不变量】仅使用临时目录数据库并在结束时清理；相同配置在两类页签下必须产出一致基点且畸形/非有限值 fail-closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 EnhanceItemCatalog.rateToBps/matchesRange 或 EnhanceService 委托逻辑后重跑本测试。
 */
package org.jfzr.balance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.data.Database;

public final class EnhanceRateAndRangeParityTest {
  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("enhance-rate-range-parity-");
    Path dbPath = dir.resolve("parity.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedItemInfo(db);
      try (Connection conn = db.open()) {
        verifyTabRateParityAndNonFiniteGuards(conn);
        verifyUnifiedRangeMatching();
      }
      System.out.println("ALL ENHANCE RATE AND RANGE PARITY CHECKS PASSED");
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
              + "(101,'Consume_Rune_Dec','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','0.15','(0, 0)'),"
              + "(102,'Mat_Rune_Dec','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','0.15','(0, 0)'),"
              + "(103,'Consume_Rune_Pct10','CONSUME_TAB','','ENHANCE_ADD_RATE','AddSuccessRate','10.0','(0, 0)'),"
              + "(104,'Mat_Rune_Pct10','MATERIAL_TAB','','ENHANCE_ADD_RATE','AddSuccessRate','10.0','(0, 0)'),"
              + "(105,'Consume_Rune_Pct12','CONSUME_TAB','','ENHANCE_ADD_RATE','AddSuccessRate','12','(0, 0)'),"
              + "(106,'Mat_Rune_Pct12','MATERIAL_TAB','','ENHANCE_ADD_RATE','AddSuccessRate','12','(0, 0)'),"
              + "(107,'Mat_Rune_Inf','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','Infinity','(0, 0)'),"
              + "(108,'Mat_Rune_NegInf','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','-Infinity','(0, 0)'),"
              + "(109,'Mat_Rune_NaN','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','NaN','(0, 0)')");
    }
  }

  private static void verifyTabRateParityAndNonFiniteGuards(Connection conn) throws Exception {
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 101, "Consume_Rune_Dec", 60, 10, "MAIN_WEAPON")
            == 1500,
        "CONSUME_TAB SuccessRate=0.15 must return 1500 bps");
    check(
        EnhanceService.resolveRuneBonusBps(conn, 102, "Mat_Rune_Dec", 60, 10, "MAIN_WEAPON")
            == 1500,
        "MATERIAL_TAB SuccessRate=0.15 must return 1500 bps");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 103, "Consume_Rune_Pct10", 60, 10, "MAIN_WEAPON")
            == 1000
            && EnhanceService.resolveRuneBonusBps(
                    conn, 104, "Mat_Rune_Pct10", 60, 10, "MAIN_WEAPON")
                == 1000,
        "Both tabs must convert AddSuccessRate=10.0 to 1000 bps");
    check(
        EnhanceItemCatalog.runeBonusBps(conn, 105, "Consume_Rune_Pct12", 60, 10, "MAIN_WEAPON")
            == 1200
            && EnhanceService.resolveRuneBonusBps(
                    conn, 106, "Mat_Rune_Pct12", 60, 10, "MAIN_WEAPON")
                == 1200,
        "Both tabs must convert AddSuccessRate=12 to 1200 bps");
    check(
        EnhanceService.resolveRuneBonusBps(conn, 107, "Mat_Rune_Inf", 60, 10, "MAIN_WEAPON") == 0
            && EnhanceService.resolveRuneBonusBps(
                    conn, 108, "Mat_Rune_NegInf", 60, 10, "MAIN_WEAPON")
                == 0
            && EnhanceService.resolveRuneBonusBps(conn, 109, "Mat_Rune_NaN", 60, 10, "MAIN_WEAPON")
                == 0,
        "MATERIAL_TAB Infinity/-Infinity/NaN must return 0 bps");
    System.out.println("PASS [1/2]: CONSUME_TAB and MATERIAL_TAB rate parity and non-finite guards");
  }

  private static void verifyUnifiedRangeMatching() {
    checkRangeBoth("40", 40, true);
    checkRangeBoth("40", 41, false);
    checkRangeBoth("(40)", 40, true);
    checkRangeBoth("[40]", 40, true);
    checkRangeBoth("10", 10, true);
    checkRangeBoth("[30, 44]", 30, true);
    checkRangeBoth("[30, 44]", 44, true);
    checkRangeBoth("[30, 44]", 45, false);
    checkRangeBoth("(0, 0)", 70, true);
    checkRangeBoth("(10,0)", 10, false);
    checkRangeBoth("(20,10)", 15, false);
    checkRangeBoth("(abc,def)", 10, false);
    checkRangeBoth("()", 10, false);
    checkRangeBoth("(10,20", 15, false);
    checkRangeBoth("10,", 10, false);
    checkRangeBoth("(-5,10)", 5, false);
    checkRangeBoth("(10,-5)", 5, false);
    System.out.println("PASS [2/2]: unified single-value, bracket, and fail-closed range matching");
  }

  private static void checkRangeBoth(String rawRange, int value, boolean expected) {
    boolean catalog = EnhanceItemCatalog.matchesRange(rawRange, value);
    boolean service = EnhanceService.matchesStrictRange(rawRange, value);
    check(
        catalog == expected && service == expected,
        "range '" + rawRange + "' for value " + value + " expected " + expected);
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
