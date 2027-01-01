/* 【模块职责】验证 L081 符文强化保底单调向上自愈（pity=0 vs legacy=3）与神器/宠物/普通装备 4 参计费零偏差。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，驱动 L081_RuneEnhanceParityGuard、EnhancementJournal 与 EnhanceService。
 * 【线程模型与不变量】每个数据库用例使用隔离临时库并在 finally 清理；严禁改动原版强化曲线与费用公式。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L081_RuneEnhanceParityGuard 后编译并运行本类 main 方法复验全部断言。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.EnhancementJournal;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.redteam.guards.L081_RuneEnhanceParityGuard;

/** Regression suite for L081 rune enhancement pity self-healing and 4-arg vanilla fee parity. */
public final class L081_RuneEnhanceParityTest {
  private static final Random ALWAYS_MISS = new Random(0) {
    @Override
    public double nextDouble() {
      return Math.nextDown(1.0);
    }
  };
  private static int assertions;

  private L081_RuneEnhanceParityTest() {}

  public static void main(String[] args) throws Exception {
    verifyOffsetPitySelfHeal();
    verifyPityBoundaryAndFallbackBehavior();
    verifyExactPoC2AFeeArbitrageAndArtifactParity();
    verifyFullTierEquipPartFeeMatrix();
    System.out.println(
        "PASS L081_RuneEnhanceParityTest: assertions=" + assertions
            + " pet+10=240000(vs3arg=53) artifact+10=208000(vs3arg=212268) pitySelfHeal(0->3)=OK");
  }

  private static void verifyOffsetPitySelfHeal() throws Exception {
    Path tempDir = Files.createTempDirectory("l081-rune-parity-");
    Path dbPath = tempDir.resolve("l081_parity.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedSchema(db);
      var service = new EnhanceService(db, ALWAYS_MISS);
      // Seed offset state: economy_enhance_pity.misses = 0 vs solo_enhance_blessing.misses = 3 at +10.
      long uid101;
      long uid102;
      try (Connection conn = db.open()) {
        new org.jfzr.economy.zenith.UnifiedGameLedgerRepository(conn, 0xE61E, null);
        uid101 = StockIdentity.owned(conn, 1L, 101L);
        uid102 = StockIdentity.owned(conn, 1L, 102L);
      }
      exec(db, "UPDATE character_inventory SET enhance_level=10 WHERE id=101");
      exec(db,
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(101,?,10,0)",
          uid101);
      exec(db,
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(101,1,3)");

      // 1. Rollback isolation: self-heal inside an uncommitted tx must not leak if rolled back.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        var journal = new EnhancementJournal(
            conn, 1L, 101L, 201L, EnhanceService.MATERIAL, 50, List.of());
        int healed = L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(journal, 10, 3);
        check(healed == 3, "pity=0 vs legacy=3 must self-heal upward to 3");
        st.execute("ROLLBACK");
      }
      check(queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=101") == 0L,
          "rolled-back self-heal must leave persisted pity unchanged");

      // 2. Committed self-heal: returns 3 without throwing Inconsistent pity progress and persists 3.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        var journal = new EnhancementJournal(
            conn, 1L, 101L, 201L, EnhanceService.MATERIAL, 50, List.of());
        int healed = L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(journal, 10, 3);
        check(healed == 3, "committed pity=0 vs legacy=3 must return 3");
        st.execute("COMMIT");
      }
      check(queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=101") == 3L,
          "self-healed pity=3 must persist to economy_enhance_pity");

      // 3. Contrast with EnhanceService.apply on gear 102 with the exact same offset (pity=0, legacy=3).
      exec(db, "UPDATE character_inventory SET enhance_level=10 WHERE id=102");
      exec(db,
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(102,?,10,0)",
          uid102);
      exec(db,
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(102,1,3)");
      var attempt = service.apply(1L, 0, 1, 1, 20, EnhanceService.MATERIAL);
      check(!attempt.improved() && attempt.losses() == 4,
          "EnhanceService must self-heal pity=0/legacy=3 to 3 and advance to 4 on miss");
      check(queryLong(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=102") == 4L,
          "EnhanceService persisted pity must reach 4 after miss");

      // 4. Cap clamp & non-downgrade preservation via guard.
      exec(db, "UPDATE economy_enhance_pity SET level=1, misses=0 WHERE instance_id=101");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        var journal = new EnhancementJournal(
            conn, 1L, 101L, 201L, EnhanceService.MATERIAL, 49, List.of());
        int clamped = L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(journal, 1, 5);
        check(clamped == 1, "level=1 pity=0 vs legacy=5 must clamp to cap-1 (1)");
        st.execute("COMMIT");
      }
      exec(db, "UPDATE economy_enhance_pity SET level=14, misses=14 WHERE instance_id=101");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        var journal = new EnhancementJournal(
            conn, 1L, 101L, 201L, EnhanceService.MATERIAL, 49, List.of());
        int preserved = L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(journal, 14, 0);
        check(preserved == 14, "pity=14 vs legacy=0 must preserve 14 without downgrade");
        st.execute("COMMIT");
      }
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyPityBoundaryAndFallbackBehavior() throws Exception {
    for (int legacy = 0; legacy <= 10; legacy++) {
      int resolved = L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(null, 10, legacy);
      check(resolved == legacy, "journal==null must return valid legacyMisses=" + legacy);
    }
    expectThrows(IllegalArgumentException.class,
        () -> L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(null, 10, -1),
        "journal==null must reject legacyMisses < 0");
    expectThrows(IllegalArgumentException.class,
        () -> L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(null, 10, 11),
        "journal==null must reject legacyMisses > 10");
    expectThrows(IllegalArgumentException.class,
        () -> L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(null, -1, 0),
        "journal==null must reject curEnh < 0");
    expectThrows(IllegalArgumentException.class,
        () -> L081_RuneEnhanceParityGuard.resolvePriorMissesWithSelfHeal(null, 21, 0),
        "journal==null must reject curEnh > 20");
  }

  private static void verifyExactPoC2AFeeArbitrageAndArtifactParity() {
    // 60-level LEGEND pet equipment +10: 4-arg = 240,000 vs 3-arg = 53 (4528x arbitrage bug).
    int pet3Arg = EnhanceService.vanillaEnhanceFee(60, "LEGEND", 10);
    int pet4Arg = EnhanceService.vanillaEnhanceFee(60, "LEGEND", 10, 27);
    int petGuardNamed =
        L081_RuneEnhanceParityGuard.resolveVanillaFeeWithEquipPart(60, "LEGEND", 10, "PET_WEAPON");
    int petGuardNumeric =
        L081_RuneEnhanceParityGuard.resolveVanillaFeeWithEquipPart(60, "LEGEND", 10, "27");
    check(pet3Arg == 53, "3-arg 60lv LEGEND pet +10 baseline must be 53, got " + pet3Arg);
    check(pet4Arg == 240_000, "4-arg 60lv LEGEND pet +10 must be 240000, got " + pet4Arg);
    check(petGuardNamed == 240_000, "guard PET_WEAPON +10 must be 240000, got " + petGuardNamed);
    check(petGuardNumeric == 240_000, "guard part '27' +10 must be 240000, got " + petGuardNumeric);

    // 70-level LEGEND artifact +10: 4-arg = 208,000 vs 3-arg = 212,268.
    int art3Arg = EnhanceService.vanillaEnhanceFee(70, "LEGEND", 10);
    int art4Arg = EnhanceService.vanillaEnhanceFee(70, "LEGEND", 10, 15);
    int artGuardAether = L081_RuneEnhanceParityGuard.resolveVanillaFeeWithEquipPart(
        70, "LEGEND", 10, "AETHERARTIFACT");
    int artGuardArtifact = L081_RuneEnhanceParityGuard.resolveVanillaFeeWithEquipPart(
        70, "LEGEND", 10, "ARTIFACT");
    int artGuardCatalapis = L081_RuneEnhanceParityGuard.resolveVanillaFeeWithEquipPart(
        70, "LEGEND", 10, "CATALAPIS");
    int artGuardTalisman = L081_RuneEnhanceParityGuard.resolveVanillaFeeWithEquipPart(
        70, "LEGEND", 10, "TALISMAN");
    check(art3Arg == 212_268, "3-arg 70lv LEGEND artifact +10 baseline must be 212268, got " + art3Arg);
    check(art4Arg == 208_000, "4-arg 70lv LEGEND artifact +10 must be 208000, got " + art4Arg);
    check(artGuardAether == 208_000, "guard AETHERARTIFACT +10 must be 208000");
    check(artGuardArtifact == 208_000, "guard ARTIFACT +10 must be 208000");
    check(artGuardCatalapis == 208_000, "guard CATALAPIS +10 must be 208000");
    check(artGuardTalisman == 208_000, "guard TALISMAN +10 must be 208000");
  }

  private static void verifyFullTierEquipPartFeeMatrix() {
    String[] grades = {"LOW", "MIDDLE", "HIGH", "RARE", "RARE1", "RARE2", "RARE3", "LEGENDARY", "LEGEND", "MYTH"};
    int[] levels = {1, 60, 65, 69, 70, 80};
    int[] enhLevels = {0, 1, 9, 10, 14, 15, 20};
    Object[][] partCases = {
        {null, 0},
        {"", 0},
        {"   ", 0},
        {"MAIN_WEAPON", 0},
        {"UPPER", 0},
        {"RING", 0},
        {"AETHERARTIFACT", 15},
        {" aetherartifact ", 15},
        {"ARTIFACT", 15},
        {"15", 15},
        {"CATALAPIS", 17},
        {"17", 17},
        {"TALISMAN", 21},
        {"21", 21},
        {"PET_EQUIP", 27},
        {" pet_ring ", 27},
        {"27", 27},
        {"28", 28},
        {"30", 30},
        {"32", 32},
        {"-15", 0},
        {"99999999999999999999", 0},
        {"WEAPON_1", 0}
    };

    for (Object[] partCase : partCases) {
      String equipPart = (String) partCase[0];
      int expectedCode = (Integer) partCase[1];
      check(L081_RuneEnhanceParityGuard.equipPartCode(equipPart) == expectedCode,
          "equipPartCode(" + equipPart + ") must equal " + expectedCode);
      for (int lv : levels) {
        for (String grade : grades) {
          for (int enh : enhLevels) {
            int expected = EnhanceService.vanillaEnhanceFee(lv, grade, enh, expectedCode);
            int actual = L081_RuneEnhanceParityGuard.resolveVanillaFeeWithEquipPart(
                lv, grade, enh, equipPart);
            check(actual == expected,
                "fee mismatch for part=" + equipPart + ", lv=" + lv + ", grade=" + grade
                    + ", enh=" + enh + ": expected=" + expected + ", actual=" + actual);
          }
        }
      }
    }
  }

  private static void seedSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
          + "slot_index INTEGER NOT NULL, slot_key TEXT NOT NULL, item_row_id INTEGER NOT NULL, "
          + "item_id TEXT NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
          + "enhance_level INTEGER NOT NULL DEFAULT 0, grade TEXT NOT NULL DEFAULT 'RARE')");
      st.execute("CREATE TABLE character_equipment("
          + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, instance_id INTEGER NOT NULL)");
      st.execute("CREATE TABLE equipment_slot_map("
          + "slot TEXT PRIMARY KEY, enabled INTEGER NOT NULL, equip_tab TEXT NOT NULL, "
          + "tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL)");
      st.execute("CREATE TABLE ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, ItemLevel TEXT NOT NULL, "
          + "EquipInfo_EquipPart TEXT NOT NULL, EnhanceInfo_Enable TEXT NOT NULL, "
          + "Grade TEXT NOT NULL, InventoryTab TEXT NOT NULL)");
      st.execute("CREATE TABLE solo_enhance_blessing("
          + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
      st.execute("CREATE TABLE p12_trade_escrow("
          + "trade_id TEXT PRIMARY KEY, state TEXT NOT NULL, initiator_id INTEGER NOT NULL, "
          + "partner_id INTEGER NOT NULL, gold_a INTEGER NOT NULL, gold_b INTEGER NOT NULL, "
          + "dia_a INTEGER NOT NULL, dia_b INTEGER NOT NULL, items_a TEXT NOT NULL, items_b TEXT NOT NULL)");

      st.execute("INSERT INTO game_character VALUES(1, 5000000, 1000)");
      st.execute("INSERT INTO equipment_slot_map VALUES('MAIN_WEAPON', 1, 'BASIC', 0, 0)");
      st.execute("INSERT INTO ItemInfo VALUES(1, 'TestSword', '65', 'MAIN_WEAPON', 'TRUE', 'RARE', 'EQUIPMENT_TAB')");
      st.execute("INSERT INTO ItemInfo VALUES(2, '" + EnhanceService.MATERIAL
          + "', '1', '', 'FALSE', 'LOW', 'CONSUME_TAB')");
      st.execute("INSERT INTO character_inventory VALUES(101, 1, 0, 0, '0:0', 1, 'TestSword', 9001, 0, 1, 0, 10, 'RARE')");
      st.execute("INSERT INTO character_inventory VALUES(102, 1, 0, 1, '0:1', 1, 'TestSword', 9002, 0, 1, 0, 10, 'RARE')");
      st.execute("INSERT INTO character_inventory VALUES(201, 1, 1, 20, '1:20', 2, '"
          + EnhanceService.MATERIAL + "', 9003, 0, 50, 0, 0, 'LOW')");
    }
  }

  private static void exec(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "expected row for: " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L081_RuneEnhanceParityTest failed: " + message);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expectedType, ThrowingRunnable action, String message) {
    assertions++;
    try {
      action.run();
    } catch (Throwable ex) {
      if (expectedType.isInstance(ex)) {
        return;
      }
      throw new AssertionError(
          message + " (expected " + expectedType.getSimpleName() + ", got " + ex + ")", ex);
    }
    throw new AssertionError(message + " (expected " + expectedType.getSimpleName() + " to be thrown)");
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory.
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory.
    }
  }
}
