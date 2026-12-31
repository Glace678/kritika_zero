/* 【模块职责】复现 L064 高强曲线倒挂与强化石目录绕过缺陷，并验证阴性对照与防御胶囊完备性。
 * 【上游入口与下游输出】独立创建临时 SQLite 数据库驱动 EnhanceService、EnhanceSync、EnhanceItemCatalog 与 L064 防御胶囊。
 * 【线程模型与不变量】全部用例仅读写临时目录并在 finally 清理，不触碰仓库数据库或生产状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】接线或调整 L064 防御胶囊后重跑本类以核验 V4/V5A/V5B/V5C 与 NC1/NC2。
 */

package org.jfzr.redteam.fuzz;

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
import org.jfzr.balance.SoloEconomy;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.EnhancementPrd;
import org.jfzr.game.EnhanceSync;
import org.jfzr.redteam.guards.L064_EnhanceCurveAndCatalogGuard;

public final class L064_EnhanceEnchantFuzzTest_PR1155 {
  private static final class FixedRng implements RandomGenerator {
    private final int bpsRoll;

    FixedRng(int bpsRoll) {
      this.bpsRoll = bpsRoll;
    }

    @Override
    public long nextLong() {
      return bpsRoll;
    }

    @Override
    public int nextInt(int bound) {
      return Math.min(bpsRoll, bound - 1);
    }

    @Override
    public double nextDouble() {
      return Math.min(bpsRoll, 9999) / 10000.0;
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l064-enhance-fuzz-");
    try {
      reproduceV4CurveInversion(dir);
      reproduceV5CatalogBypass(dir);
      verifyNegativeControls(dir);
      verifyHighLevelPrdGuard();
      verifyStrictRangeAndTruthyGuard();
      verifyStrictCatalogGuard(dir);
      System.out.println("ALL L064 ENHANCE CURVE & CATALOG GUARD CHECKS PASSED");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void reproduceV4CurveInversion(Path dir) throws Exception {
    EnhancementPrd.Profile lv14 = EnhancementPrd.profile(14);
    double lv14FirstChance = lv14.chance(0);
    int lv15FallbackBps = SoloEconomy.enhanceChance(15, 0);
    int lv19FallbackBps = SoloEconomy.enhanceChance(19, 0);
    check(lv14.target() == 0.08 && lv14.cap() == 18, "V4 基线: +14->+15 PRD 目标均值 8.00%、保底 18 次");
    check(lv14FirstChance < 0.01, "V4 基线: +14->+15 首抽概率低于 1%");
    check(lv15FallbackBps == 3700, "V4 复现: SoloEconomy +15->+16 倒挂跳升至 3700 bps (37.00%)");
    check(lv19FallbackBps == 2020, "V4 复现: SoloEconomy +19->+20 仍高达 2020 bps (20.20%)");

    Database db = openSeededDb(dir.resolve("v4.db"));
    try {
      // 使用 roll=3600 (36.00%)：+14->+15 首抽必败，但存量 +15->+16 因回退 SoloEconomy(37%) 竟直接成功
      var svc = new EnhanceService(db, new FixedRng(3600));
      var attempt14 = svc.apply(1, 0, 0, 1, "EnhanceStone_66_70");
      check(!attempt14.improved() && attempt14.level() == 14, "V4 复现: roll=36% 时 +14->+15 失败");

      exec(db, "UPDATE character_inventory SET enhance_level=15 WHERE id=10");
      var attempt15 = svc.apply(1, 0, 0, 1, "EnhanceStone_66_70");
      check(
          attempt15.improved() && attempt15.level() == 16,
          "V4 复现: 同一 roll=36% 在存量 EnhanceService +15->+16 因回退 37% 而倒挂成功");
      System.out.println("PASS V4 复现 (+14 首抽 0.78% vs 存量 +15 回退 SoloEconomy 37.00%)");
    } finally {
      db.close();
    }
  }

  private static void reproduceV5CatalogBypass(Path dir) throws Exception {
    Database db = openSeededDb(dir.resolve("v5.db"));
    try (Connection conn = db.open()) {
      // V5A: 畸形区间 [1,50] 在存量 EnhanceItemCatalog 中 fail-open 放行 Lv68 武器
      boolean v5a = EnhanceItemCatalog.isEnhanceStone(conn, 31, "EnhanceStone_BadBracket", 68, "MAIN_WEAPON");
      check(v5a, "V5A 复现: 存量 EnhanceItemCatalog 对畸形区间 [1,50] fail-open 放行");

      // V5B: EnhanceStone=false 在存量 EnhanceItemCatalog 中仅检查 containsKey 误判放行
      boolean v5b = EnhanceItemCatalog.isEnhanceStone(conn, 32, "NotAStone_DisabledFlag", 68, "MAIN_WEAPON");
      check(v5b, "V5B 复现: 存量 EnhanceItemCatalog 对 EnhanceStone=false 误判放行");

      // V5C: item_row_id 失配(999999) 时 fallbackById=false 退化为名称白名单，绕过 Lv30~44 与 SUB_WEAPON 限制
      boolean v5cLevel = EnhanceItemCatalog.isEnhanceStone(conn, 999999, "EnhanceStone_2", 68, "MAIN_WEAPON");
      boolean v5cPart =
          EnhanceItemCatalog.isEnhanceStone(
              conn, 999999, "Unique_Sub_EnhanceStone_ACBind", 65, "MAIN_WEAPON");
      check(v5cLevel && v5cPart, "V5C 复现: 存量 EnhanceItemCatalog 在 item_row_id 失配时绕过等级与部位限制");
      System.out.println("PASS V5A/V5B/V5C 复现 (畸形区间/EnhanceStone=false/row_id 失配绕过)");
    } finally {
      db.close();
    }
  }

  private static void verifyNegativeControls(Path dir) throws Exception {
    Database db = openSeededDb(dir.resolve("nc.db"));
    try {
      // NC1: +20 封顶阴性对照（EnhanceService 与 EnhanceSync.applyWithRunes 均必须拒绝）
      exec(db, "UPDATE character_inventory SET enhance_level=20 WHERE id=10");
      var svc = new EnhanceService(db, new FixedRng(0));
      expectIllegalArg(
          () -> svc.apply(1, 0, 0, 1, "EnhanceStone_66_70"),
          "NC1: EnhanceService 必须拒绝 +20 封顶装备继续强化");
      expectIllegalArg(
          () ->
              EnhanceSync.applyWithRunes(
                  db, 1, 0, 0, 1, "EnhanceStone_66_70", Map.of(), false, new FixedRng(0), List.of()),
          "NC1: RuneEnhancement 必须拒绝 +20 封顶装备继续强化");

      // NC2: 自装备当材料阴性对照（把装备实例 id=10 伪装到材料槽时必须拒绝）
      exec(db, "UPDATE character_inventory SET enhance_level=10 WHERE id=10");
      expectIllegalArg(
          () -> svc.apply(1, 0, 0, 0, 0, "Sword_Lv68"),
          "NC2: 不允许以自身装备或装备栏作为强化石材料");
      System.out.println("PASS NC1/NC2 阴性对照 (+20 封顶拒绝、自装备当材料拒绝)");
    } finally {
      db.close();
    }
  }

  private static void verifyHighLevelPrdGuard() {
    EnhancementPrd.Profile prev = L064_EnhanceCurveAndCatalogGuard.highLevelPrdProfile(14);
    check(prev.equals(EnhancementPrd.profile(14)), "0..14 无缝委托原生 EnhancementPrd");

    for (int lv = 15; lv < 20; lv++) {
      EnhancementPrd.Profile cur = L064_EnhanceCurveAndCatalogGuard.highLevelPrdProfile(lv);
      check(cur.target() < prev.target(), "目标综合成功率严格递减: +" + lv);
      check(cur.cap() > prev.cap(), "硬保底次数严格递增: +" + lv);
      check(cur.chance(0) > 0.0 && cur.chance(0) < prev.chance(0), "首抽概率严格递减: +" + lv);
      check(cur.chance(cur.cap() - 1) == 1.0, "达到硬保底必中: +" + lv);
      double expectation = EnhancementPrd.evaluate(cur.slope(), cur.cap()).expectation();
      double expectedMean = 1.0 / cur.target();
      check(Math.abs(expectation - expectedMean) < 1e-11, "吸收链精确期望匹配目标倒数: +" + lv);
      prev = cur;
    }

    double lv15FirstChance = L064_EnhanceCurveAndCatalogGuard.highLevelPrdProfile(15).chance(0);
    check(lv15FirstChance < 0.006, "+15->+16 首抽概率低于 0.6%，彻底消除 37% 倒挂");

    expectIllegalArg(
        () -> L064_EnhanceCurveAndCatalogGuard.highLevelPrdProfile(-1), "负等级必须抛异常");
    expectIllegalArg(
        () -> L064_EnhanceCurveAndCatalogGuard.highLevelPrdProfile(20), "+20 封顶越界必须抛异常");
    System.out.println("PASS 防御胶囊高强 PRD 曲线单测 (+14..+19 严格单调递减与精确期望校验)");
  }

  private static void verifyStrictRangeAndTruthyGuard() {
    // 合法区间与 SDB 兼容边界
    check(L064_EnhanceCurveAndCatalogGuard.matchesStrictRange(null, 68), "null 区间兼容无限制");
    check(L064_EnhanceCurveAndCatalogGuard.matchesStrictRange("   ", 68), "空串区间兼容无限制");
    check(L064_EnhanceCurveAndCatalogGuard.matchesStrictRange("(0, 0)", 68), "(0, 0) 兼容无限制");
    check(L064_EnhanceCurveAndCatalogGuard.matchesStrictRange("(0,0)", 1), "(0,0) 兼容无限制");
    check(L064_EnhanceCurveAndCatalogGuard.matchesStrictRange("(30, 44)", 30), "下界命中");
    check(L064_EnhanceCurveAndCatalogGuard.matchesStrictRange("(30, 44)", 44), "上界命中");
    check(!L064_EnhanceCurveAndCatalogGuard.matchesStrictRange("(30, 44)", 68), "越界拒绝");
    check(L064_EnhanceCurveAndCatalogGuard.matchesStrictRange("(50, 0)", 68), "无上界 (50,0) 合法");

    // 非标准畸形区间全部 fail-closed
    for (String bad : List.of("[1,50]", "1-50", "1~50", "(1,50", "(abc,50)", "(-1,50)", "(50,10)", "999")) {
      check(
          !L064_EnhanceCurveAndCatalogGuard.matchesStrictRange(bad, 25),
          "畸形区间必须 fail-closed: " + bad);
    }

    // 强化等级区间 fail-closed
    check(
        !L064_EnhanceCurveAndCatalogGuard.matchesStrictEnhanceRange(
            Map.of("minenhancelevel", "bad", "maxenhancelevel", "15"), 10),
        "非法 minenhancelevel 必须 fail-closed");
    check(
        !L064_EnhanceCurveAndCatalogGuard.matchesStrictEnhanceRange(
            Map.of("enhancelevelrange", "[10,15]"), 12),
        "畸形 enhancelevelrange 必须 fail-closed");
    check(
        L064_EnhanceCurveAndCatalogGuard.matchesStrictEnhanceRange(
            Map.of("minenhancelevel", "10", "maxenhancelevel", "15"), 12),
        "合法 min/maxenhancelevel 放行");

    // 严格判真
    for (String truthy : List.of("true", "TRUE", " 1 ", "yes", "ON")) {
      check(L064_EnhanceCurveAndCatalogGuard.isTruthyParam(truthy), "合法真值应放行: " + truthy);
    }
    for (String falsy : List.of("", " ", "false", "FALSE", "0", "no", "off", "disabled")) {
      check(!L064_EnhanceCurveAndCatalogGuard.isTruthyParam(falsy), "假值/无效值必须拦截: " + falsy);
    }
    check(!L064_EnhanceCurveAndCatalogGuard.isTruthyParam(null), "null 必须拦截");
    System.out.println("PASS 防御胶囊严格区间与参数判真单测");
  }

  private static void verifyStrictCatalogGuard(Path dir) throws Exception {
    Database db = openSeededDb(dir.resolve("guard-catalog.db"));
    try (Connection conn = db.open()) {
      // 阻断 V5A / V5B / V5C
      check(
          !L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 31, "EnhanceStone_BadBracket", 68, "MAIN_WEAPON"),
          "防御胶囊阻断 V5A: 畸形区间 [1,50]");
      check(
          !L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 32, "NotAStone_DisabledFlag", 68, "MAIN_WEAPON"),
          "防御胶囊阻断 V5B: EnhanceStone=false");
      check(
          !L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 33, "EnhanceStone_ExplicitFalse", 68, "MAIN_WEAPON"),
          "防御胶囊阻断 V5B 变体: 官方命名但显式 EnhanceStone=0 不得回退名称白名单");
      check(
          !L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 999999, "EnhanceStone_2", 68, "MAIN_WEAPON"),
          "防御胶囊阻断 V5C: row_id 失配时二次按 Id 查询并拦截 Lv68 武器");
      check(
          !L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 999999, "Unique_Sub_EnhanceStone_ACBind", 65, "MAIN_WEAPON"),
          "防御胶囊阻断 V5C: row_id 失配时二次按 Id 查询并拦截非 SUB_WEAPON 部位");

      // 合法合服行号漂移场景：row_id 失配但 ItemInfo 中存在对应 Id 且满足真实等级/部位限制 -> 放行
      check(
          L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 999999, "EnhanceStone_2", 40, "MAIN_WEAPON"),
          "合服行号漂移兼容: EnhanceStone_2 用于 Lv40 武器放行");
      check(
          L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 999999, "Unique_Sub_EnhanceStone_ACBind", 65, "SUB_WEAPON"),
          "合服行号漂移兼容: Unique_Sub_EnhanceStone_ACBind 用于 SUB_WEAPON 放行");

      // ItemInfo 中完全不存在对应 Id -> fail-closed 拒绝
      check(
          !L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 999999, "EnhanceStone_Ghost_NotInSdb", 40, "MAIN_WEAPON"),
          "未知强化石且 ItemInfo 无记录时必须 fail-closed 拒绝");

      // 显式 EnhanceStone=true 放行
      check(
          L064_EnhanceCurveAndCatalogGuard.validateEnhanceStoneStrict(
              conn, 34, "Custom_Stone_EnabledFlag", 40, "MAIN_WEAPON"),
          "显式 EnhanceStone=true 合法强化石放行");
      System.out.println("PASS 防御胶囊强化石目录严格校验单测 (V5A/V5B/V5C 阻断 + 合服兼容 + 未知拒收)");
    } finally {
      db.close();
    }
  }

  private static Database openSeededDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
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
    exec(db, "INSERT INTO game_character VALUES(1, 9000000)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Sword_Lv68','EQUIPMENT_TAB','MAIN_WEAPON','true','68','','','',''),"
            + "(20,'EnhanceStone_2','CONSUME_TAB','','','30','ENHANCE','','','(30, 44)'),"
            + "(21,'EnhanceStone_66_70','MATERIAL_TAB','','','66','ENHANCE','','','(66, 70)'),"
            + "(22,'Unique_Sub_EnhanceStone_ACBind','CONSUME_TAB','','','65','ENHANCE',"
            + "'TargetEquipPart','SUB_WEAPON','(0, 0)'),"
            + "(31,'EnhanceStone_BadBracket','CONSUME_TAB','','','1','ENHANCE','','','[1,50]'),"
            + "(32,'NotAStone_DisabledFlag','CONSUME_TAB','','','1','NONE','EnhanceStone','false','(0, 0)'),"
            + "(33,'EnhanceStone_ExplicitFalse','CONSUME_TAB','','','1','NONE','EnhanceStone','0','(0, 0)'),"
            + "(34,'Custom_Stone_EnabledFlag','CONSUME_TAB','','','1','NONE','EnhanceStone','true','(30, 50)')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,enhance_level) VALUES"
            + "(10,1,0,0,7001,0,'Sword_Lv68',1,1,0,0,14),"
            + "(20,1,1,1,7002,0,'EnhanceStone_66_70',21,99,0,3,0)");
    return db;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception other) {
      throw new AssertionError(message + " (意外异常: " + other + ")", other);
    }
    throw new AssertionError(message + " (未抛出 IllegalArgumentException)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void cleanupDir(Path dir) throws Exception {
    try (var stream = Files.list(dir)) {
      for (Path path : stream.toList()) {
        Files.deleteIfExists(path);
      }
    }
    Files.deleteIfExists(dir);
  }
}
