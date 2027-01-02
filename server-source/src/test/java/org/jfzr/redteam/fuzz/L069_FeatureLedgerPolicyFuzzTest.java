// 【模块职责】复现 L069 商城账本等级绕过、character_id=0 跨账号冷却 DoS 与 UTC/上海 8 小时冷却漂移并验证守卫胶囊拦截效果。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 FeatureService/FeatureLedger 基线与 L069_FeatureLedgerPolicyGuard 守卫契约。
// 【线程模型与不变量】单测独占临时库并在退出时清理；所有断言基于真实 SQLite 事务回读，覆盖基线复现、边界条件与确定性 Fuzz 矩阵。
// 【安全修改指南】执行 python3 server-source/build.py 后编译并运行 org.jfzr.redteam.fuzz.L069_FeatureLedgerPolicyFuzzTest。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.redteam.guards.L069_FeatureLedgerPolicyGuard;

/**
 * Red-team exploit reproduction and guard verification suite for L069 FeatureLedger policy,
 * Asia/Shanghai purchase timestamp, and character_id=0 cross-account cooldown isolation.
 */
public final class L069_FeatureLedgerPolicyFuzzTest {
  private static final DateTimeFormatter TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private static final long ACC_A = 1001L;
  private static final long ACC_B = 1002L;
  private static final long ACC_C = 1003L;
  private static final long ACC_NO_CHAR = 1004L;
  private static final long CHAR_LOW = 2001L;
  private static final long CHAR_MID = 2002L;
  private static final long CHAR_HIGH = 2003L;
  private static final long CHAR_MAX_OVER = 2004L;
  private static final long CHAR_ACC_B = 2005L;

  private static final String PROD_ITEM_MIN50_MAX70 = "l069_item_lvl50_70";
  private static final String PROD_VIP_CD_1D = "l069_vip_cd_1d";
  private static final String PROD_VIP_MIN50 = "l069_vip_min50";
  private static final String PROD_ITEM_CD_1D = "l069_item_cd_1d";

  private final Database db;
  private final FeatureDb featureDb;
  private final FeatureService featureService;
  private int assertions;

  private L069_FeatureLedgerPolicyFuzzTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    applyFeatureStorageLayout();
    seedFixture();
    this.featureDb = new FeatureDb(db);
    this.featureService = new FeatureService(featureDb);
  }

  private void applyFeatureStorageLayout() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL DEFAULT '')");
      Class<?> layout = Class.forName("org.jfzr.feature.FeatureStorageLayout");
      var createTables = layout.getDeclaredMethod("createTables", Connection.class);
      createTables.setAccessible(true);
      createTables.invoke(null, conn);
      var addColumns = layout.getDeclaredMethod("addColumns", Connection.class);
      addColumns.setAccessible(true);
      addColumns.invoke(null, conn);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l069-feature-ledger-policy-", ".db");
    try (Database database = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      L069_FeatureLedgerPolicyFuzzTest suite = new L069_FeatureLedgerPolicyFuzzTest(database);
      suite.runAll();
      System.out.println(
          "L069_FeatureLedgerPolicyFuzzTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void seedFixture() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      ensureLevelColumns(conn, st);
      seedAccountsAndCharacters(st);
      seedCatalogProducts(st);
    }
  }

  private void ensureLevelColumns(Connection conn, Statement st) throws Exception {
    boolean hasMin = false;
    boolean hasMax = false;
    try (ResultSet rs = st.executeQuery("PRAGMA table_info(cash_product)")) {
      while (rs.next()) {
        String col = rs.getString("name");
        if ("min_level".equalsIgnoreCase(col)) {
          hasMin = true;
        } else if ("max_level".equalsIgnoreCase(col)) {
          hasMax = true;
        }
      }
    }
    if (!hasMin) {
      st.execute("ALTER TABLE cash_product ADD COLUMN min_level INTEGER NOT NULL DEFAULT 0");
    }
    if (!hasMax) {
      st.execute("ALTER TABLE cash_product ADD COLUMN max_level INTEGER NOT NULL DEFAULT 0");
    }
  }

  private void seedAccountsAndCharacters(Statement st) throws Exception {
    long[] accounts = {ACC_A, ACC_B, ACC_C, ACC_NO_CHAR};
    for (long acc : accounts) {
      st.execute(
          "INSERT INTO account(id,login,cash_point) VALUES("
              + acc + ",'l069_ledger_" + acc + "',50000)");
    }
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
            + "(" + CHAR_LOW + "," + ACC_A + ",0,'LowLv10',1,10),"
            + "(" + CHAR_MID + "," + ACC_A + ",1,'MidLv50',1,50),"
            + "(" + CHAR_HIGH + "," + ACC_A + ",2,'HighLv70',1,70),"
            + "(" + CHAR_MAX_OVER + "," + ACC_A + ",3,'OverLv71',1,71),"
            + "(" + CHAR_ACC_B + "," + ACC_B + ",0,'AccBLv60',1,60)");
  }

  private void seedCatalogProducts(Statement st) throws Exception {
    st.execute(
        "INSERT INTO cash_product("
            + "product_id,item_row_id,item_id,category,item_count,price_point,discount_price,"
            + "on_shelf,usable_class,product_type,is_cash_usable,purchase_interval,"
            + "min_level,max_level,memo) VALUES"
            + "('" + PROD_ITEM_MIN50_MAX70 + "',5001,'item_5001','CONSUME',1,100,0,1,0,1,1,0,50,70,''),"
            + "('" + PROD_VIP_CD_1D + "',0,'','MEMBERSHIP',1,300,0,1,0,0,1,1,0,0,'30天会员'),"
            + "('" + PROD_VIP_MIN50 + "',0,'','MEMBERSHIP',1,300,0,1,0,0,1,0,50,0,'30天会员'),"
            + "('" + PROD_ITEM_CD_1D + "',5002,'item_5002','CONSUME',1,150,0,1,0,1,1,1,1,0,'')");
  }

  private void runAll() throws Exception {
    testBaselineUnpatchedExploitsRepro();
    clearPurchaseLogs();
    testGuardRoleLevelEnforcementAndPreSelectMembership();
    clearPurchaseLogs();
    testGuardCrossAccountZeroCharacterCooldownIsolation();
    clearPurchaseLogs();
    testGuardShanghaiTimestampAndExactCooldownBoundary();
    clearPurchaseLogs();
    testDeterministicFuzzMatrix();
  }

  private void clearPurchaseLogs() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM cash_purchase_log");
      st.executeUpdate("DELETE FROM character_cash_storage");
    }
  }

  private void testBaselineUnpatchedExploitsRepro() throws Exception {
    // 1) Baseline Bug 1: Level-10 character bypasses min_level=50 via FeatureLedger.
    FeatureService.Result lowLevelBuy =
        featureService.purchase(ACC_A, CHAR_LOW, PROD_ITEM_MIN50_MAX70);
    assertTrue(
        lowLevelBuy.ok(),
        "Baseline should reproduce level bypass on unpatched FeatureLedger.validatePurchase");

    // 2) Baseline Bug 2: Account A pre-select membership (role=0) blocks Account B (role=0).
    FeatureService.Result accABuy = featureService.purchase(ACC_A, 0L, PROD_VIP_CD_1D);
    assertTrue(accABuy.ok(), "Baseline Account A pre-select membership purchase should succeed");
    FeatureService.Result accBBuy = featureService.purchase(ACC_B, 0L, PROD_VIP_CD_1D);
    assertTrue(
        !accBBuy.ok() && "UNAVAILABLE".equals(accBBuy.code()),
        "Baseline should reproduce cross-account character_id=0 cooldown DoS against Account B");

    // 3) Baseline Bug 3: Unpatched recordPurchase omits `at` -> UTC CURRENT_TIMESTAMP drifts 8h.
    String baselineAt = queryRawAt(ACC_A, PROD_VIP_CD_1D);
    assertTrue(baselineAt != null && !baselineAt.isBlank(), "Baseline log row should have default at");
    LocalDateTime parsedBaselineAt = LocalDateTime.parse(baselineAt, TS_FMT);
    LocalDateTime shanghaiNow = L069_FeatureLedgerPolicyGuard.nowShanghai();
    long driftHours = Duration.between(parsedBaselineAt, shanghaiNow).toHours();
    assertTrue(
        driftHours >= 7L && driftHours <= 9L,
        "Baseline DEFAULT CURRENT_TIMESTAMP should lag Asia/Shanghai by ~8 hours, got " + driftHours);
  }

  private void testGuardRoleLevelEnforcementAndPreSelectMembership() throws Exception {
    LocalDateTime now = LocalDateTime.of(2026, 8, 15, 20, 0, 0);
    try (Connection conn = db.open()) {
      // Low level (10 < 50) rejected.
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_MIN50_MAX70, ACC_A, CHAR_LOW, 1, now),
          "Guard must reject level 10 character buying min_level=50 product");
      // Exact min boundary (50 == 50) allowed.
      assertTrue(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_MIN50_MAX70, ACC_A, CHAR_MID, 1, now),
          "Guard must allow level 50 character buying min_level=50 product");
      // Exact max boundary (70 == 70) allowed.
      assertTrue(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_MIN50_MAX70, ACC_A, CHAR_HIGH, 1, now),
          "Guard must allow level 70 character buying max_level=70 product");
      // Over max boundary (71 > 70) rejected.
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_MIN50_MAX70, ACC_A, CHAR_MAX_OVER, 1, now),
          "Guard must reject level 71 character buying max_level=70 product");
      // Cross-account character ownership rejected (CHAR_ACC_B belongs to ACC_B, not ACC_A).
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_MIN50_MAX70, ACC_A, CHAR_ACC_B, 1, now),
          "Guard must reject cross-account character ownership");
      // Non-membership item with role=0 rejected.
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_MIN50_MAX70, ACC_A, 0L, 0, now),
          "Guard must reject non-membership purchase when role <= 0");
      // Pre-character-select 0x16C3 membership (role=0, membership=true) MUST remain allowed!
      assertTrue(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_VIP_MIN50, ACC_NO_CHAR, 0L, 0, now),
          "Guard must preserve legal pre-select 0x16C3 membership renewal when role == 0");
      // In-game membership (role > 0) with min_level=50 enforces real character level.
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_VIP_MIN50, ACC_A, CHAR_LOW, 1, now),
          "Guard must enforce min_level=50 when role > 0 buys level-gated membership");
      assertTrue(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_VIP_MIN50, ACC_A, CHAR_MID, 1, now),
          "Guard must allow level 50 character buying level-gated membership");
    }
  }

  private void testGuardCrossAccountZeroCharacterCooldownIsolation() throws Exception {
    LocalDateTime t0 = LocalDateTime.of(2026, 8, 15, 20, 0, 0);
    LocalDateTime t1 = t0.plusMinutes(5);
    try (Connection conn = db.open()) {
      L069_FeatureLedgerPolicyGuard.recordPurchaseWithShanghaiAt(
          conn, ACC_A, 0L, PROD_VIP_CD_1D, 300, 49700, t0);

      // Account A is in cooldown with role=0.
      String tsA =
          L069_FeatureLedgerPolicyGuard.queryLatestPurchaseTimestampIsolated(
              conn, "at", ACC_A, 0L, PROD_VIP_CD_1D);
      assertEquals("2026-08-15 20:00:00", tsA, "Account A should see its own pre-select receipt");
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_VIP_CD_1D, ACC_A, 0L, 0, t1),
          "Account A must be blocked within 1-day cooldown");

      // Account B with role=0 MUST NOT be blocked by Account A's character_id=0 row.
      String tsB =
          L069_FeatureLedgerPolicyGuard.queryLatestPurchaseTimestampIsolated(
              conn, "at", ACC_B, 0L, PROD_VIP_CD_1D);
      assertTrue(tsB == null, "Account B must not match Account A's character_id=0 row");
      assertTrue(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_VIP_CD_1D, ACC_B, 0L, 0, t1),
          "Account B pre-select membership must succeed without cross-account DoS");

      // Negative characterId also stays strictly account-isolated.
      String tsC =
          L069_FeatureLedgerPolicyGuard.queryLatestPurchaseTimestampIsolated(
              conn, "at", ACC_C, -1L, PROD_VIP_CD_1D);
      assertTrue(tsC == null, "Negative characterId must stay strictly account-isolated");

      // Account B with positive characterId also succeeds because neither character nor account bought.
      assertTrue(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_VIP_CD_1D, ACC_B, CHAR_ACC_B, 1, t1),
          "Account B with active character must not be affected by Account A's character_id=0 row");

      // Account A with positive characterId IS still blocked because account_id matches.
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_VIP_CD_1D, ACC_A, CHAR_MID, 1, t1),
          "Account A with active character must still honor account-level cooldown");

      // Invalid tsColumn must throw IllegalArgumentException (fail-closed against SQL injection).
      boolean rejectedBadCol = false;
      try {
        L069_FeatureLedgerPolicyGuard.queryLatestPurchaseTimestampIsolated(
            conn, "at; DROP TABLE cash_purchase_log", ACC_A, 0L, PROD_VIP_CD_1D);
      } catch (IllegalArgumentException expected) {
        rejectedBadCol = true;
      }
      assertTrue(rejectedBadCol, "Invalid tsColumn must be rejected with IllegalArgumentException");
    }
  }

  private void testGuardShanghaiTimestampAndExactCooldownBoundary() throws Exception {
    LocalDateTime t0Shanghai = LocalDateTime.of(2026, 8, 15, 20, 0, 0);
    String formatted = L069_FeatureLedgerPolicyGuard.formatShanghaiPurchaseTimestamp(t0Shanghai);
    assertEquals(
        "2026-08-15 20:00:00",
        formatted,
        "formatShanghaiPurchaseTimestamp must emit yyyy-MM-dd HH:mm:ss");

    // Verify no-arg formatter matches Asia/Shanghai (UTC+8), not UTC.
    LocalDateTime nowUtc = ZonedDateTime.now(ZoneOffset.UTC).toLocalDateTime();
    LocalDateTime nowGuard =
        LocalDateTime.parse(L069_FeatureLedgerPolicyGuard.formatShanghaiPurchaseTimestamp(), TS_FMT);
    long hoursAheadOfUtc = Duration.between(nowUtc, nowGuard).toHours();
    assertTrue(
        hoursAheadOfUtc >= 7L && hoursAheadOfUtc <= 9L,
        "Guard Shanghai timestamp must be ~8 hours ahead of UTC, got " + hoursAheadOfUtc);

    try (Connection conn = db.open()) {
      L069_FeatureLedgerPolicyGuard.recordPurchaseWithShanghaiAt(
          conn, ACC_A, CHAR_MID, PROD_ITEM_CD_1D, 150, 49850, t0Shanghai);
      assertEquals(
          "2026-08-15 20:00:00",
          queryRawAt(ACC_A, PROD_ITEM_CD_1D),
          "cash_purchase_log.at must store explicit Shanghai timestamp");

      // At T0 + 16h00m01s (where UTC-drift bug would falsely unlock), guard MUST still reject.
      LocalDateTime utcDriftWindow = t0Shanghai.plusHours(16).plusSeconds(1);
      var driftDecision =
          L069_FeatureLedgerPolicyGuard.evaluatePurchaseCooldownIsolated(
              conn, ACC_A, CHAR_MID, PROD_ITEM_CD_1D, 1, utcDriftWindow);
      assertFalse(driftDecision.allowed(), "Guard must reject repurchase 8h early (UTC drift window)");
      assertEquals(1L, driftDecision.remainDays(), "Remain days should be 1 at T0+16h00m01s");

      // At T0 + 23h59m59s (1 second before unlock), guard MUST reject.
      LocalDateTime oneSecBefore = t0Shanghai.plusDays(1).minusSeconds(1);
      assertFalse(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_CD_1D, ACC_A, CHAR_MID, 1, oneSecBefore),
          "Guard must reject repurchase at T0 + 23h59m59s");

      // At exact T0 + 24h00m00s, guard MUST allow.
      LocalDateTime exactUnlock = t0Shanghai.plusDays(1);
      var unlockDecision =
          L069_FeatureLedgerPolicyGuard.evaluatePurchaseCooldownIsolated(
              conn, ACC_A, CHAR_MID, PROD_ITEM_CD_1D, 1, exactUnlock);
      assertTrue(unlockDecision.allowed(), "Guard must allow repurchase at exact T0 + 24h00m00s");
      assertEquals(0L, unlockDecision.remainDays(), "Remain days should be 0 on unlock");
      assertTrue(
          L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
              conn, PROD_ITEM_CD_1D, ACC_A, CHAR_MID, 1, exactUnlock),
          "validateRoleLevelAndPolicy must allow repurchase at exact unlock boundary");
    }
  }

  private void testDeterministicFuzzMatrix() throws Exception {
    LocalDateTime base = LocalDateTime.of(2026, 9, 1, 12, 0, 0);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      // Seed 20 fuzz accounts and characters across levels 1..80.
      for (int i = 0; i < 20; i++) {
        long acc = 5000L + i;
        long ch = 6000L + i;
        int lvl = 40 + i * 2; // 40, 42, ..., 78
        st.execute("INSERT INTO account(id,login,cash_point) VALUES(" + acc + ",'fuzz_" + acc + "',9999)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES("
                + ch + "," + acc + ",0,'Fuzz" + i + "',1," + lvl + ")");
      }
      // Record pre-select membership cooldown on even accounts only.
      for (int i = 0; i < 20; i += 2) {
        L069_FeatureLedgerPolicyGuard.recordPurchaseWithShanghaiAt(
            conn, 5000L + i, 0L, PROD_VIP_CD_1D, 300, 9699, base);
      }
      long[] secondOffsets = {0L, 60L, 8 * 3600L, 16 * 3600L + 1L, 24 * 3600L - 1L, 24 * 3600L};
      for (int i = 0; i < 20; i++) {
        long acc = 5000L + i;
        long ch = 6000L + i;
        int lvl = 40 + i * 2;
        boolean expectLevelOk = lvl >= 50 && lvl <= 70;
        boolean actualLevelOk =
            L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
                conn, PROD_ITEM_MIN50_MAX70, acc, ch, 1, base);
        assertEquals(expectLevelOk, actualLevelOk, "Fuzz level check mismatch for lvl=" + lvl);

        for (long offset : secondOffsets) {
          LocalDateTime probe = base.plusSeconds(offset);
          boolean boughtBefore = (i % 2 == 0);
          boolean expectVipOk = !boughtBefore || offset >= 24 * 3600L;
          boolean actualVipOk =
              L069_FeatureLedgerPolicyGuard.validateRoleLevelAndPolicy(
                  conn, PROD_VIP_CD_1D, acc, 0L, 0, probe);
          assertEquals(
              expectVipOk,
              actualVipOk,
              "Fuzz cooldown mismatch acc=" + acc + " offsetSec=" + offset);
        }
      }
    }
  }

  private String queryRawAt(long accountId, String productId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT at FROM cash_purchase_log WHERE account_id=? AND product_id=?"
                    + " ORDER BY id DESC LIMIT 1")) {
      ps.setLong(1, accountId);
      ps.setString(2, productId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private void assertTrue(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private void assertFalse(boolean condition, String message) {
    assertTrue(!condition, message);
  }

  private void assertEquals(Object expected, Object actual, String message) {
    assertions++;
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
