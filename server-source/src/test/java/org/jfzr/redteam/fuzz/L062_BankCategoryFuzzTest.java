/* 【模块职责】复现主干仓库分类越界创建影子共享仓基线，并全量模糊验证 L062_BankCategoryGuard 拦截与资产守恒。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 BankService 与 L062_BankCategoryGuard，核验 9 组边界分类与只读巡检计数。
 * 【线程模型与不变量】单进程隔离临时目录运行并在 finally 中清理；合法 0/1 正常读写，非法分类 100% 拒绝且账户行/物品/金币严格守恒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类，确认主干复现、守卫边界与资产守恒全部通过。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.redteam.guards.L062_BankCategoryGuard;
import org.jfzr.redteam.guards.L062_BankCategoryGuard.ShadowBankAudit;

public final class L062_BankCategoryFuzzTest {
  private static final long ACCOUNT_ID = 1L;
  private static final long[] CHAR_IDS = {101L, 102L, 103L, 104L};
  private static final int[] BOUNDARY_CATEGORIES = {
    Integer.MIN_VALUE, -1, 0, 1, 2, 3, 4, 5, Integer.MAX_VALUE
  };
  private static final int RANDOM_FUZZ_ROUNDS = 256;

  private static int passed = 0;

  private record LedgerSnapshot(
      long accountRows, long itemRows, long totalStacks, long totalBankGold, long walletGold) {}

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private L062_BankCategoryFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l062-bank-category-fuzz-");
    try {
      testFreshDbShadowAudit(tmpDir.resolve("fresh.sqlite"));
      testTrunkShadowBankBaseline(tmpDir.resolve("baseline.sqlite"));
      testGuardBoundaryMatrix();
      testGuardedOperationsAndConservation(tmpDir.resolve("guarded.sqlite"));
      System.out.println("PASS L062_BankCategoryFuzzTest assertions=" + passed);
    } finally {
      cleanupDir(tmpDir);
    }
  }

  private static void testFreshDbShadowAudit(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      db.applySchema();
      try (Connection conn = db.open()) {
        ShadowBankAudit audit = L062_BankCategoryGuard.countShadowBankAccounts(conn);
        check(audit.shadowAccountRows() == 0L, "fresh DB shadowAccountRows expected 0");
        check(audit.shadowItemRows() == 0L, "fresh DB shadowItemRows expected 0");
        check(audit.shadowGoldTotal() == 0L, "fresh DB shadowGoldTotal expected 0");
        check(!audit.hasShadowData(), "fresh DB hasShadowData expected false");
      }
    }
    expectIllegalArg(
        () -> L062_BankCategoryGuard.countShadowBankAccounts(null),
        "Database connection is required");
  }

  private static void testTrunkShadowBankBaseline(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedAccountAndCharacters(db, Integer.MAX_VALUE);
      var bank = new BankService(db);

      for (int cat = 0; cat <= 4; cat++) {
        BankService.BankState st = bank.initialize(CHAR_IDS[0], cat);
        check(st.category() == cat, "baseline init category mismatch: " + cat);
        check(st.capacity() == BankService.DEFAULT_CAPACITY, "baseline capacity expected 48");
      }

      for (int i = 0; i < 4; i++) {
        int sharedCat = i + 1;
        BankService.GoldTransfer tx = bank.putGold(CHAR_IDS[i], sharedCat, Integer.MAX_VALUE);
        check(tx.bankGold() == Integer.MAX_VALUE, "baseline putGold failed for cat=" + sharedCat);
      }

      try (Connection conn = db.open()) {
        try (Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
                  + "stack_count,enhance_level,grade,durability,option_choice) "
                  + "VALUES(1,2,0,0,9001,'SHADOW_ITEM',3,0,'COMMON',0.0,'')");
        }
        long totalSharedGold =
            queryScalar(
                conn, "SELECT COALESCE(SUM(gold),0) FROM p8_bank_account WHERE owner_id=1 AND category>=1");
        ShadowBankAudit audit = L062_BankCategoryGuard.countShadowBankAccounts(conn);
        long freeExtraSlots = audit.shadowAccountRows() * BankService.DEFAULT_CAPACITY;
        check(audit.shadowAccountRows() == 3L, "baseline shadowAccountRows expected 3");
        check(freeExtraSlots == 144L, "baseline freeExtraSlots expected 144");
        check(totalSharedGold == 8_589_934_588L, "baseline totalSharedGold expected 8589934588");
        check(audit.shadowItemRows() == 1L, "baseline shadowItemRows expected 1");
        check(audit.shadowGoldTotal() == 3L * Integer.MAX_VALUE, "baseline shadowGoldTotal mismatch");
        check(audit.hasShadowData(), "baseline hasShadowData expected true");
        System.out.printf(
            "L062_BASELINE_POC shadowAccountRows=%d freeExtraSlots=%d totalSharedGold=%d shadowItemRows=%d%n",
            audit.shadowAccountRows(), freeExtraSlots, totalSharedGold, audit.shadowItemRows());
      }
    }
  }

  private static void testGuardBoundaryMatrix() throws Exception {
    for (int cat : BOUNDARY_CATEGORIES) {
      if (cat == 0 || cat == 1) {
        check(L062_BankCategoryGuard.isSupportedCategory(cat), "supported category rejected: " + cat);
        check(
            L062_BankCategoryGuard.requireSupportedCategory(cat) == cat,
            "requireSupportedCategory mismatch for " + cat);
        check(
            L062_BankCategoryGuard.resolveOwnerCategory(cat) == cat,
            "resolveOwnerCategory mismatch for " + cat);
      } else {
        check(!L062_BankCategoryGuard.isSupportedCategory(cat), "illegal category accepted: " + cat);
        String expectedMsg = "Invalid BankCategory: " + cat;
        expectIllegalArg(
            () -> L062_BankCategoryGuard.requireSupportedCategory(cat), expectedMsg);
        expectIllegalArg(
            () -> L062_BankCategoryGuard.resolveOwnerCategory(cat), expectedMsg);
      }
    }
  }

  private static void testGuardedOperationsAndConservation(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedAccountAndCharacters(db, 100_000L);
      var bank = new BankService(db);

      seedValidBanks(db, bank);
      LedgerSnapshot before = captureSnapshot(db, CHAR_IDS[0]);
      check(before.accountRows() == 2L, "expected 2 valid bank accounts (cat 0 and 1)");
      check(before.itemRows() == 2L, "expected 2 seeded bank items");
      check(before.totalStacks() == 15L, "expected 15 total bank item stacks");
      check(before.totalBankGold() == 30_000L, "expected 30000 total bank gold");

      int rejectedCount = runGuardedFuzzMatrix(bank);
      check(rejectedCount == 7 + RANDOM_FUZZ_ROUNDS, "unexpected rejected count: " + rejectedCount);

      LedgerSnapshot after = captureSnapshot(db, CHAR_IDS[0]);
      check(before.equals(after), "ledger not conserved: before=" + before + ", after=" + after);

      try (Connection conn = db.open()) {
        ShadowBankAudit audit = L062_BankCategoryGuard.countShadowBankAccounts(conn);
        check(!audit.hasShadowData(), "guarded DB must have zero shadow rows: " + audit);
      }
    }
  }

  private static void seedValidBanks(Database db, BankService bank) throws Exception {
    for (int validCat : new int[] {0, 1}) {
      int checked = L062_BankCategoryGuard.requireSupportedCategory(validCat);
      BankService.BankState init = bank.initialize(CHAR_IDS[0], checked);
      check(init.category() == validCat && init.capacity() == 48, "valid init failed: " + validCat);
      BankService.GoldTransfer put = bank.putGold(CHAR_IDS[0], checked, 20_000L);
      check(put.bankGold() == 20_000L, "valid putGold failed: " + validCat);
      BankService.GoldTransfer take = bank.takeGold(CHAR_IDS[0], checked, 5_000L);
      check(take.bankGold() == 15_000L, "valid takeGold failed: " + validCat);
      check(bank.pageItems(CHAR_IDS[0], checked, 0).isEmpty(), "valid pageItems failed: " + validCat);
    }
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
              + "stack_count,enhance_level,grade,durability,option_choice) VALUES"
              + "(101,0,0,0,5001,'POTION_HP',10,0,'COMMON',0.0,''),"
              + "(1,1,0,0,5002,'POTION_MP',5,0,'COMMON',0.0,'')");
    }
  }

  private static int runGuardedFuzzMatrix(BankService bank) throws Exception {
    int rejected = 0;
    for (int cat : BOUNDARY_CATEGORIES) {
      if (cat == 0 || cat == 1) {
        continue;
      }
      assertGuardedCategoryRejected(bank, cat);
      rejected++;
    }
    SplittableRandom rng = new SplittableRandom(0x0620_CAFE_BABEL);
    for (int i = 0; i < RANDOM_FUZZ_ROUNDS; i++) {
      int candidate = rng.nextInt();
      if (candidate == 0 || candidate == 1) {
        candidate += 2;
      }
      assertGuardedCategoryRejected(bank, candidate);
      rejected++;
    }
    return rejected;
  }

  private static void assertGuardedCategoryRejected(BankService bank, int cat) throws Exception {
    String expected = "Invalid BankCategory: " + cat;
    expectIllegalArg(
        () -> bank.initialize(CHAR_IDS[0], L062_BankCategoryGuard.requireSupportedCategory(cat)),
        expected);
    expectIllegalArg(
        () -> bank.putGold(CHAR_IDS[0], L062_BankCategoryGuard.requireSupportedCategory(cat), 100L),
        expected);
    expectIllegalArg(
        () -> bank.takeGold(CHAR_IDS[0], L062_BankCategoryGuard.requireSupportedCategory(cat), 100L),
        expected);
    expectIllegalArg(
        () -> bank.pageItems(CHAR_IDS[0], L062_BankCategoryGuard.resolveOwnerCategory(cat), 0),
        expected);
  }

  private static LedgerSnapshot captureSnapshot(Database db, long charId) throws SQLException {
    try (Connection conn = db.open()) {
      long accounts = queryScalar(conn, "SELECT COUNT(*) FROM p8_bank_account");
      long items = queryScalar(conn, "SELECT COUNT(*) FROM p8_bank_item");
      long stacks = queryScalar(conn, "SELECT COALESCE(SUM(stack_count), 0) FROM p8_bank_item");
      long bankGold = queryScalar(conn, "SELECT COALESCE(SUM(gold), 0) FROM p8_bank_account");
      long walletGold =
          queryScalar(conn, "SELECT gold FROM game_character WHERE id=" + charId);
      return new LedgerSnapshot(accounts, items, stacks, bankGold, walletGold);
    }
  }

  private static Database openTestDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static void seedAccountAndCharacters(Database db, long goldPerChar) throws SQLException {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l062_bank_tester','')");
      for (int i = 0; i < CHAR_IDS.length; i++) {
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES("
                + CHAR_IDS[i]
                + ","
                + ACCOUNT_ID
                + ","
                + i
                + ",'BankTester"
                + i
                + "',1,20,"
                + goldPerChar
                + ")");
      }
    }
  }

  private static long queryScalar(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L062_BankCategoryFuzzTest FAIL: " + message);
    }
    passed++;
  }

  private static void expectIllegalArg(ThrowingAction action, String expectedMessage)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException actual) {
      if (!expectedMessage.equals(actual.getMessage())) {
        throw new AssertionError(
            "Expected IllegalArgumentException('"
                + expectedMessage
                + "'), got '"
                + actual.getMessage()
                + "'");
      }
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + expectedMessage);
  }

  private static void cleanupDir(Path dir) throws Exception {
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
