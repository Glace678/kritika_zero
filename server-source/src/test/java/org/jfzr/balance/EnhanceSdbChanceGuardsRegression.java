/* 【模块职责】回归验证原版强化 SDB 成功率读取的防溢出封顶、显式零概率生效、非法值快速失败与回滚。
 * 【上游入口与下游输出】独立临时 SQLite 库驱动 EnhanceService 与 EnhanceSync，核对基点换算与事务原子性。
 * 【线程模型与不变量】仅触碰临时目录数据库并在结束时清理；非法 SDB 值必须抛异常且不得扣金币、材料或符文。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 readSdbEnhanceChanceBps 或符文原版叠加公式后重跑本回归。
 */

package org.jfzr.balance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;

public final class EnhanceSdbChanceGuardsRegression {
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
    Path tempDir = Files.createTempDirectory("enhance-sdb-chance-guards-");
    try {
      testOverflowClampsTo10000AndBoundaryRates(tempDir);
      testExplicitZeroRateAndRuneBonusClamping(tempDir);
      testInvalidValuesFailFastAndRollback(tempDir);
      testMissingRowAndSqlNullFallback(tempDir);
      testGuardMetaFailClosedAndNonFiniteMaterialRune(tempDir);
      System.out.println("ALL ENHANCE SDB CHANCE GUARDS REGRESSION CHECKS PASSED");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testOverflowClampsTo10000AndBoundaryRates(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("overflow.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE EnhanceInfo(EnhanceLevel INT, SuccessRate REAL)");
      exec(
          db,
          "INSERT INTO EnhanceInfo VALUES"
              + "(3, 2147483648.0),"
              + "(4, 1e15),"
              + "(5, 4294967796.0),"
              + "(6, 1e-6),"
              + "(7, 0.5),"
              + "(8, 1.0)");
      try (Connection conn = db.open()) {
        check(EnhanceService.vanillaChanceBps(conn, 3) == 10000, "2147483648.0 应封顶为 10000 bps");
        check(EnhanceService.vanillaChanceBps(conn, 4) == 10000, "1e15 应封顶为 10000 bps");
        check(EnhanceService.vanillaChanceBps(conn, 5) == 10000, "4294967796.0 应封顶为 10000 bps");
        check(EnhanceService.vanillaChanceBps(conn, 6) == 1, "极小正小数 1e-6 应保持最小非零 1 bps");
        check(EnhanceService.vanillaChanceBps(conn, 7) == 5000, "0.5 应换算为 5000 bps");
        check(EnhanceService.vanillaChanceBps(conn, 8) == 10000, "1.0 应换算为 10000 bps");
      }
    }
    System.out.println("PASS [1/4]: overflow values clamp to 10000 bps and boundary decimals preserved");
  }

  private static void testExplicitZeroRateAndRuneBonusClamping(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("zero-and-rune.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedVanillaEnhanceDb(db, 3);
      exec(db, "CREATE TABLE EnhanceInfo(EnhanceLevel INT, SuccessRate REAL)");
      exec(db, "INSERT INTO EnhanceInfo VALUES(3, 0.0),(4, 2147483648.0)");

      try (Connection conn = db.open()) {
        check(EnhanceService.vanillaChanceBps(conn, 3) == 0, "显式 0.0 应返回 0 bps");
      }

      // 裸强化在 0 bps 下即使 rng 返回 0 也必须失败
      var bare = new EnhanceService(db, new FixedRng(0)).apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
      check(!bare.improved() && bare.level() == 3, "0 bps 裸强化在 FixedRng(0) 下必须失败");

      // RuneEnhancement 在基础 0 bps 叠加幸运符文 (2500 bps) 时结果严格在 [0, 10000]
      var runeFromZero =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(5, 1), false, new FixedRng(2499), List.of());
      check(
          runeFromZero.chanceBps() == 2500
              && runeFromZero.chanceBps() >= 0
              && runeFromZero.chanceBps() <= 10000
              && runeFromZero.attempt().improved()
              && runeFromZero.attempt().level() == 4,
          "0 bps 基础概率叠加 2500 bps 符文应为 2500 bps 且在 [0, 10000] 内");

      // 基础 10000 bps（超大值封顶）再叠加 2500 bps 符文仍封顶 10000 bps
      var runeCapped =
          EnhanceSync.applyWithRunes(
              db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
              Map.of(5, 1), false, new FixedRng(9999), List.of());
      check(
          runeCapped.chanceBps() == 10000 && runeCapped.attempt().improved() && runeCapped.attempt().level() == 5,
          "10000 bps 基础概率叠加符文应严格封顶为 10000 bps");
    }
    System.out.println("PASS [2/4]: explicit 0.0 bps bare-fail and rune bonus clamping in [0, 10000]");
  }

  private static void testInvalidValuesFailFastAndRollback(Path tempDir) throws Exception {
    // 直接校验 NaN / ±Infinity / 负数在解析器快速失败
    expectIllegalArg(
        () -> EnhanceService.parseSdbEnhanceChanceBps(Double.NaN, 3),
        "NaN 必须抛出 IllegalArgumentException");
    expectIllegalArg(
        () -> EnhanceService.parseSdbEnhanceChanceBps(Double.POSITIVE_INFINITY, 3),
        "+Infinity 必须抛出 IllegalArgumentException");
    expectIllegalArg(
        () -> EnhanceService.parseSdbEnhanceChanceBps(Double.NEGATIVE_INFINITY, 3),
        "-Infinity 必须抛出 IllegalArgumentException");
    expectIllegalArg(
        () -> EnhanceService.parseSdbEnhanceChanceBps(-500.0, 3),
        "负数必须抛出 IllegalArgumentException");

    Path dbPath = tempDir.resolve("invalid-rollback.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedVanillaEnhanceDb(db, 3);
      exec(db, "CREATE TABLE EnhanceInfo(EnhanceLevel INT, SuccessRate REAL)");
      exec(db, "INSERT INTO EnhanceInfo VALUES(3, -500.0),(4, 9e999),(5, -9e999)");

      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      long stonesBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14");
      long runesBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15");

      // -500.0 触发快速失败并回滚（裸强化 + 符文强化）
      expectIllegalArg(
          () -> applyBareUnchecked(db),
          "SDB 负数 -500.0 裸强化必须抛出 IllegalArgumentException");
      expectIllegalArg(
          () -> applyRuneUnchecked(db),
          "SDB 负数 -500.0 符文强化必须抛出 IllegalArgumentException");

      // +Infinity (9e999) 触发快速失败并回滚
      exec(db, "UPDATE character_inventory SET enhance_level=4 WHERE id=10");
      expectIllegalArg(
          () -> applyBareUnchecked(db),
          "SDB +Infinity (9e999) 裸强化必须抛出 IllegalArgumentException");
      expectIllegalArg(
          () -> applyRuneUnchecked(db),
          "SDB +Infinity (9e999) 符文强化必须抛出 IllegalArgumentException");

      // -Infinity (-9e999) 触发快速失败并回滚
      exec(db, "UPDATE character_inventory SET enhance_level=5 WHERE id=10");
      expectIllegalArg(
          () -> applyBareUnchecked(db),
          "SDB -Infinity (-9e999) 裸强化必须抛出 IllegalArgumentException");

      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
          "非法 SDB 值回滚后金币必须保持不变");
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=14") == stonesBefore,
          "非法 SDB 值回滚后强化石数量必须保持不变");
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=15") == runesBefore,
          "非法 SDB 值回滚后符文数量必须保持不变");
      check(
          queryLong(db, "SELECT enhance_level FROM character_inventory WHERE id=10") == 5,
          "非法 SDB 值回滚后装备强化等级必须保持不变");
    }
    System.out.println("PASS [3/4]: negative/Infinity/NaN fail fast and roll back gold, stones, runes");
  }

  private static void testMissingRowAndSqlNullFallback(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("fallback.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      exec(db, "CREATE TABLE EnhanceInfo(EnhanceLevel INT, SuccessRate REAL)");
      exec(db, "INSERT INTO EnhanceInfo VALUES(3, NULL)");
      try (Connection conn = db.open()) {
        check(
            EnhanceService.vanillaChanceBps(conn, 3) == 8500,
            "SQL NULL 列值应回退内置 VANILLA_CHANCE_BPS[3]=8500");
        check(
            EnhanceService.vanillaChanceBps(conn, 5) == 7000,
            "缺失行应回退内置 VANILLA_CHANCE_BPS[5]=7000");
      }
    }
    System.out.println("PASS [4/5]: missing row and SQL NULL fall back to built-in VANILLA_CHANCE_BPS");
  }

  private static void testGuardMetaFailClosedAndNonFiniteMaterialRune(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("guard-fail-closed.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      exec(
          db,
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " EquipInfo_EquipPart TEXT, UsableInfo_UseEffect TEXT,"
              + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT,"
              + " UsableInfo_TargetLimitItemLevel TEXT)");
      exec(
          db,
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Mat_Rune_Inf','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','Infinity','(0, 0)'),"
              + "(102,'Mat_Rune_NegInf','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','-Infinity','(0, 0)'),"
              + "(103,'Mat_Rune_NaN','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','NaN','(0, 0)'),"
              + "(104,'Mat_Rune_Neg','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','-10','(0, 0)'),"
              + "(105,'Mat_Rune_Valid','MATERIAL_TAB','','ENHANCE_ADD_RATE','SuccessRate','0.15','(0, 0)'),"
              + "(201,'Event_Bind_EnhanceStone','CONSUME_TAB','','ENHANCE','','','(0, 0)'),"
              + "(202,'RubyRune','CONSUME_TAB','','ENHANCE_ADD_RATE','SuccessRate','10.0','(0, 0)'),"
              + "(203,'Event_Bind_ProtectScroll','CONSUME_TAB','','ENHANCE_PROTECT','','','(0, 0)')");
      try (Connection conn = db.open()) {
        check(
            EnhanceService.resolveRuneBonusBps(conn, 101, "Mat_Rune_Inf", 60, 10, "MAIN_WEAPON") == 0,
            "MATERIAL_TAB SuccessRate=Infinity 必须返回 0 bps");
        check(
            EnhanceService.resolveRuneBonusBps(conn, 102, "Mat_Rune_NegInf", 60, 10, "MAIN_WEAPON") == 0,
            "MATERIAL_TAB SuccessRate=-Infinity 必须返回 0 bps");
        check(
            EnhanceService.resolveRuneBonusBps(conn, 103, "Mat_Rune_NaN", 60, 10, "MAIN_WEAPON") == 0,
            "MATERIAL_TAB SuccessRate=NaN 必须返回 0 bps");
        check(
            EnhanceService.resolveRuneBonusBps(conn, 104, "Mat_Rune_Neg", 60, 10, "MAIN_WEAPON") == 0,
            "MATERIAL_TAB SuccessRate=-10 必须返回 0 bps");
        check(
            EnhanceService.resolveRuneBonusBps(conn, 105, "Mat_Rune_Valid", 60, 10, "MAIN_WEAPON") == 1500,
            "MATERIAL_TAB 合法小数 0.15 应换算为 1500 bps");

        check(
            !EnhanceService.isEnhanceStone(conn, 9999, "Event_Bind_EnhanceStone", 60, "MAIN_WEAPON"),
            "ItemInfo 存在时错配 row_id=9999 的强化石必须 fail-closed 拒绝");
        check(
            EnhanceService.resolveRuneBonusBps(conn, 9999, "RubyRune", 60, 10, "MAIN_WEAPON") == 0,
            "ItemInfo 存在时错配 row_id=9999 的符文必须 fail-closed 返回 0");
        check(
            !EnhanceService.resolveProtectionItem(conn, 9999, "Event_Bind_ProtectScroll", 60, 10, "MAIN_WEAPON"),
            "ItemInfo 存在时错配 row_id=9999 的保护卷必须 fail-closed 拒绝");

        check(
            !EnhanceService.isEnhanceStone(conn, -1, "Event_Bind_EnhanceStone", 60, "MAIN_WEAPON"),
            "负 rowId 的强化石必须 fail-closed 拒绝且不得错绑 Id 列");
        check(
            EnhanceService.resolveRuneBonusBps(conn, -1, "RubyRune", 60, 10, "MAIN_WEAPON") == 0,
            "负 rowId 的符文必须 fail-closed 返回 0 且不得错绑 Id 列");
        check(
            !EnhanceService.resolveProtectionItem(conn, -1, "Event_Bind_ProtectScroll", 60, 10, "MAIN_WEAPON"),
            "负 rowId 的保护卷必须 fail-closed 拒绝且不得错绑 Id 列");
      }
    }

    Path minimalDbPath = tempDir.resolve("minimal-no-iteminfo.db");
    try (Database db = new Database(minimalDbPath.toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open()) {
        check(
            EnhanceService.isEnhanceStone(conn, 9999, "Event_Bind_EnhanceStone", 60, "MAIN_WEAPON"),
            "无 ItemInfo 表的最小测试库应回退静态强化石名表");
        check(
            EnhanceService.resolveRuneBonusBps(conn, 9999, "Event_Bind_GoldRune", 60, 10, "MAIN_WEAPON") == 2500,
            "无 ItemInfo 表的最小测试库应回退静态符文名表");
        check(
            EnhanceService.resolveProtectionItem(conn, 9999, "Event_Bind_ProtectScroll", 60, 10, "MAIN_WEAPON"),
            "无 ItemInfo 表的最小测试库应回退静态保护卷名表");
      }
    }
    System.out.println("PASS [5/5]: MATERIAL_TAB Infinity blocked, row_id mismatch & negative rowId fail-closed");
  }

  private static void seedVanillaEnhanceDb(Database db, int initialEnh) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
            + " EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT,"
            + " slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT,"
            + " item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT,"
            + " tab INT, enhance_level INT DEFAULT 0)");
    exec(db, "CREATE TABLE solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
    exec(db, "INSERT INTO game_character VALUES(1, 5000000)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Sword_A','LEGENDARY','MAIN_WEAPON','true','70'),"
            + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18'),"
            + "(6,'Event_Bind_GoldRune','LEGENDARY','','','49')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)"
            + " VALUES"
            + "(10,1,0,0,7001,0,'Sword_A',1,'LEGENDARY',100.0,1,0,0," + initialEnh + "),"
            + "(14,1,4,4,7005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,50,0,1,0),"
            + "(15,1,5,5,7006,0,'Event_Bind_GoldRune',6,'LEGENDARY',0.0,10,0,1,0)");
  }

  private static void applyBareUnchecked(Database db) {
    try {
      new EnhanceService(db, new FixedRng(0)).apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
    } catch (java.sql.SQLException ex) {
      throw new AssertionError("Unexpected SQLException: " + ex.getMessage(), ex);
    }
  }

  private static void applyRuneUnchecked(Database db) {
    try {
      EnhanceSync.applyWithRunes(
          db, 1, 0, 0, false, 1, 4, EnhanceService.MATERIAL,
          Map.of(5, 1), false, new FixedRng(0), List.of());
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
