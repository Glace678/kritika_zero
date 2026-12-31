// 【模块职责】L066 商店买卖算术溢出与点券 32 位入账上限守卫的边界搜索及 SQLite 回归测试。
// 【上游入口与下游输出】直接验证 L066_WalletArithmeticGuard；仅使用临时目录 SQLite 夹具，不触碰正式存档。
// 【线程模型与不变量】单线程确定性种子模糊搜索与事务边界验证，确保所有超界乘法与入账都被 fail-closed 拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩充边界用例时保持确定性随机种子，并核对拒绝后数据库余额未被修改。
package org.jfzr.redteam.fuzz;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EconomyService.RebateClaimResult;
import org.jfzr.redteam.guards.L066_WalletArithmeticGuard;

public final class L066_ShopBuyBackSellFuzzTest {
  private static final long FUZZ_SEED = 0x4C303636L;
  private static final int FUZZ_ITERATIONS = 2_000;
  private static final BigInteger MAX_INT_BIG = BigInteger.valueOf(Integer.MAX_VALUE);

  private L066_ShopBuyBackSellFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path root =
        args.length > 0
            ? Files.createDirectories(Path.of(args[0]))
            : Files.createTempDirectory("l066-wallet-guard-");
    checkMultiplyExplicitBoundaries();
    checkMultiplyInvalidArguments();
    fuzzMultiply32And64BitBoundaries();
    checkCashPointOverflowRejected(root.resolve("overflow.sqlite"));
    checkCashPointExactMaxAccepted(root.resolve("exact-max.sqlite"));
    checkCashPointEdgeRejections(root.resolve("edge-rejections.sqlite"));
    checkCashPointNormalCredit(root.resolve("normal-credit.sqlite"));
    checkRebateClaimBoundedTx(root.resolve("rebate-claim-bounded.sqlite"));
    System.out.println("PASS L066_ShopBuyBackSellFuzzTest (multiply fuzz + bounded cash_point tx)");
  }

  private static void checkMultiplyExplicitBoundaries() {
    require(
        L066_WalletArithmeticGuard.safeMultiplyPriceQty(Integer.MAX_VALUE, 1, 1)
            == Integer.MAX_VALUE,
        "exact MAX_VALUE * 1 should succeed");
    require(
        L066_WalletArithmeticGuard.safeMultiplyPriceQty(46_340L, 46_340, 50_000) == 2_147_395_600,
        "46340 * 46340 should fit in 32-bit int");
    require(
        L066_WalletArithmeticGuard.safeMultiplyPriceQty(1_073_741_823L, 2, 10) == 2_147_483_646,
        "1073741823 * 2 should fit in 32-bit int");

    expectArithmeticOverflow(1_073_741_824L, 2, 10, "32-bit exact +1 overflow");
    expectArithmeticOverflow(46_341L, 46_341, 50_000, "32-bit square overflow");
    expectArithmeticOverflow((long) Integer.MAX_VALUE + 1L, 1, 1, "unitPrice > Integer.MAX_VALUE");
    expectArithmeticOverflow(Long.MAX_VALUE, 2, 10, "64-bit long max * 2 overflow");
    expectArithmeticOverflow((Long.MAX_VALUE / 2L) + 1L, 2, 10, "64-bit half-max + 1 overflow");
    expectArithmeticOverflow(1L << 40, 1 << 24, 1 << 25, "64-bit power-of-two wraparound");
  }

  private static void checkMultiplyInvalidArguments() {
    expectIllegalArgument(0L, 1, 10, "zero unitPrice");
    expectIllegalArgument(-1L, 1, 10, "negative unitPrice");
    expectIllegalArgument(Long.MIN_VALUE, 1, 10, "Long.MIN_VALUE unitPrice");
    expectIllegalArgument(100L, 0, 10, "zero qty");
    expectIllegalArgument(100L, -1, 10, "negative qty");
    expectIllegalArgument(100L, Integer.MIN_VALUE, 10, "Integer.MIN_VALUE qty");
    expectIllegalArgument(100L, 11, 10, "qty exceeding maxStack");
    expectIllegalArgument(100L, 1, 0, "zero maxStack");
    expectIllegalArgument(100L, 1, -5, "negative maxStack");
  }

  private static void fuzzMultiply32And64BitBoundaries() {
    Random rng = new Random(FUZZ_SEED);
    for (int i = 0; i < FUZZ_ITERATIONS; i++) {
      long unitPrice = sampleBoundaryLong(rng, i);
      int maxStack = 1 + rng.nextInt(100_000);
      int qty = 1 + rng.nextInt(maxStack);
      verifyAgainstBigIntOracle(unitPrice, qty, maxStack);
    }
  }

  private static long sampleBoundaryLong(Random rng, int iteration) {
    int mode = iteration % 4;
    if (mode == 0) {
      return 1L + rng.nextInt(100_000);
    }
    if (mode == 1) {
      return Math.max(1L, (long) Integer.MAX_VALUE - rng.nextInt(4_096) + rng.nextInt(4_096));
    }
    if (mode == 2) {
      return Math.max(1L, (1L << (20 + rng.nextInt(42))) + rng.nextInt(1_024));
    }
    long raw = rng.nextLong() & Long.MAX_VALUE;
    return raw == 0L ? 1L : raw;
  }

  private static void verifyAgainstBigIntOracle(long unitPrice, int qty, int maxStack) {
    BigInteger expected = BigInteger.valueOf(unitPrice).multiply(BigInteger.valueOf(qty));
    boolean shouldFit = expected.compareTo(MAX_INT_BIG) <= 0;
    if (shouldFit) {
      int actual = L066_WalletArithmeticGuard.safeMultiplyPriceQty(unitPrice, qty, maxStack);
      require(
          actual == expected.intValueExact(),
          "oracle mismatch for " + unitPrice + " * " + qty + ": got " + actual);
      return;
    }
    expectArithmeticOverflow(unitPrice, qty, maxStack, "fuzz oracle overflow");
  }

  private static void checkCashPointOverflowRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      initAccountTable(conn);
      seedAccount(conn, 1001L, Integer.MAX_VALUE - 10);

      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 1001L, 11),
          "MAX_VALUE - 10 + 11 must reject instead of wrapping negative");

      long persistedLong = readRawLong(conn, 1001L);
      int persistedInt = readRawInt(conn, 1001L);
      require(
          persistedLong == (long) Integer.MAX_VALUE - 10L,
          "rejected overflow must leave cash_point unchanged, got " + persistedLong);
      require(persistedInt == Integer.MAX_VALUE - 10, "int view must remain non-negative");
    }
  }

  private static void checkCashPointExactMaxAccepted(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      initAccountTable(conn);
      seedAccount(conn, 1002L, Integer.MAX_VALUE - 10);

      int after = L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 1002L, 10);
      require(after == Integer.MAX_VALUE, "exact Integer.MAX_VALUE boundary must succeed");
      require(readRawLong(conn, 1002L) == Integer.MAX_VALUE, "persisted exact max mismatch");
      require(readRawInt(conn, 1002L) == Integer.MAX_VALUE, "int readback exact max mismatch");

      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 1002L, 1),
          "MAX_VALUE + 1 must be rejected");
      require(readRawLong(conn, 1002L) == Integer.MAX_VALUE, "balance must stay at MAX_VALUE");
    }
  }

  private static void checkCashPointEdgeRejections(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      initAccountTable(conn);
      seedAccount(conn, 2001L, 500);
      seedAccount(conn, 2002L, -100);

      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 2001L, 0),
          "delta == 0 must reject");
      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 2001L, -1),
          "negative int delta must reject");
      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 2001L, Integer.MIN_VALUE),
          "Integer.MIN_VALUE delta must reject");
      expectBusinessRejection(
          () ->
              L066_WalletArithmeticGuard.creditCashPointBoundedInTx(
                  conn, 2001L, (long) Integer.MAX_VALUE + 1L),
          "long delta > Integer.MAX_VALUE must reject");
      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 2002L, 50),
          "historical negative balance must reject");
      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 9999L, 10),
          "missing account must reject");
      expectBusinessRejection(
          () -> L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 0L, 10),
          "non-positive accountId must reject");

      require(readRawLong(conn, 2001L) == 500L, "account 2001 must remain untouched");
      require(readRawLong(conn, 2002L) == -100L, "negative account 2002 must remain untouched");
    }
  }

  private static void checkCashPointNormalCredit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      initAccountTable(conn);
      seedAccount(conn, 3001L, 1_000);

      int intAfter = L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 3001L, 250);
      require(intAfter == 1_250, "int credit result mismatch: " + intAfter);
      long longAfter = L066_WalletArithmeticGuard.creditCashPointBoundedInTx(conn, 3001L, 750L);
      require(longAfter == 2_000L, "long credit result mismatch: " + longAfter);
      require(readRawLong(conn, 3001L) == 2_000L, "final balance mismatch");
    }
  }

  private static void checkRebateClaimBoundedTx(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      initRebateFixtureSchema(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db);

      // 1. 精确命中 Integer.MAX_VALUE 应入账成功，再超限 1 点应拒绝并完整回滚
      seedRebateAccount(db, 4001L, 401, Integer.MAX_VALUE - 10L);
      seedPendingRebate(db, 9001L, 4001L, 401, 10L);
      RebateClaimResult exact = P12EconomyService.claimCashShopPointRebates(stateDao, 401);
      require(exact.claimed() && exact.cashPointAfter() == Integer.MAX_VALUE, "exact max rebate failed");
      require(readRawLong(db, 4001L) == Integer.MAX_VALUE, "exact max rebate balance mismatch");
      require("CLAIMED".equals(readLedgerStatus(db, 9001L)), "exact max ledger should be CLAIMED");

      seedPendingRebate(db, 9002L, 4001L, 401, 1L);
      RebateClaimResult overOne = P12EconomyService.claimCashShopPointRebates(stateDao, 401);
      require(!overOne.claimed() && overOne.resultCode() == 1, "MAX_VALUE + 1 rebate must reject");
      require(readRawLong(db, 4001L) == Integer.MAX_VALUE, "overflow rebate must leave balance unchanged");
      require("PENDING".equals(readLedgerStatus(db, 9002L)), "overflow rebate must roll back ledger status");
      require(countClaimHistory(db, 4001L) == 1L, "overflow rebate must not insert claim history");

      // 2. 汇总 deltaPoints > Integer.MAX_VALUE 应在减法前拦截并完整回滚
      seedRebateAccount(db, 4002L, 402, 0L);
      seedPendingRebate(db, 9003L, 4002L, 402, 1_500_000_000L);
      seedPendingRebate(db, 9004L, 4002L, 402, 1_500_000_000L);
      RebateClaimResult overIntDelta = P12EconomyService.claimCashShopPointRebates(stateDao, 402);
      require(!overIntDelta.claimed(), "sum delta > Integer.MAX_VALUE must reject");
      require(readRawLong(db, 4002L) == 0L, "over-int delta must leave balance 0");
      require("PENDING".equals(readLedgerStatus(db, 9003L)), "first ledger must roll back to PENDING");
      require("PENDING".equals(readLedgerStatus(db, 9004L)), "second ledger must roll back to PENDING");
      require(countClaimHistory(db, 4002L) == 0L, "over-int delta must not insert history");

      // 3. 历史负余额账户拒绝入账并回滚；正常账户正常入账
      seedRebateAccount(db, 4003L, 403, -50L);
      seedPendingRebate(db, 9005L, 4003L, 403, 100L);
      RebateClaimResult negAcct = P12EconomyService.claimCashShopPointRebates(stateDao, 403);
      require(!negAcct.claimed(), "negative balance account rebate must reject");
      require(readRawLong(db, 4003L) == -50L, "negative account must remain unchanged");
      require("PENDING".equals(readLedgerStatus(db, 9005L)), "negative account ledger must roll back");

      seedRebateAccount(db, 4004L, 404, 1_000L);
      seedPendingRebate(db, 9006L, 4004L, 404, 250L);
      RebateClaimResult normal = P12EconomyService.claimCashShopPointRebates(stateDao, 404);
      require(normal.claimed() && normal.claimedPoints() == 250L && normal.cashPointAfter() == 1_250L,
          "normal rebate claim should succeed");
      require(readRawLong(db, 4004L) == 1_250L, "normal rebate balance mismatch");
      require("CLAIMED".equals(readLedgerStatus(db, 9006L)), "normal rebate ledger should be CLAIMED");
    }
  }

  private static void initRebateFixtureSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account("
              + "id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL, bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at INTEGER)");
      st.execute(
          "CREATE TABLE p12_cashshop_point_ledger("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "purchase_log_id INTEGER NOT NULL UNIQUE,"
              + "account_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
              + "oid_product INTEGER NOT NULL DEFAULT 0, spent_points INTEGER NOT NULL,"
              + "rebate_points INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING',"
              + "created_at INTEGER NOT NULL, claimed_at INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE p12_cashshop_point_history("
              + "history_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "account_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
              + "event_type TEXT NOT NULL, points INTEGER NOT NULL,"
              + "balance_after INTEGER NOT NULL DEFAULT 0, ledger_count INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL)");
    }
  }

  private static void seedRebateAccount(Database db, long accountId, int characterId, long cashPoint)
      throws Exception {
    try (Connection conn = db.open()) {
      seedAccount(conn, accountId, cashPoint);
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO game_character(id, account_id, delete_at) VALUES(?, ?, NULL)")) {
        ps.setInt(1, characterId);
        ps.setLong(2, accountId);
        ps.executeUpdate();
      }
    }
  }

  private static void seedPendingRebate(
      Database db, long purchaseLogId, long accountId, int characterId, long rebatePoints)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_cashshop_point_ledger("
                    + "purchase_log_id, account_id, character_id, spent_points, rebate_points,"
                    + " status, created_at) VALUES(?, ?, ?, ?, ?, 'PENDING', ?)")) {
      ps.setLong(1, purchaseLogId);
      ps.setLong(2, accountId);
      ps.setInt(3, characterId);
      ps.setLong(4, rebatePoints);
      ps.setLong(5, rebatePoints);
      ps.setLong(6, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static long readRawLong(Database db, long accountId) throws Exception {
    try (Connection conn = db.open()) {
      return readRawLong(conn, accountId);
    }
  }

  private static String readLedgerStatus(Database db, long purchaseLogId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ?")) {
      ps.setLong(1, purchaseLogId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "missing ledger row for purchaseLogId=" + purchaseLogId);
        return rs.getString(1);
      }
    }
  }

  private static long countClaimHistory(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id = ?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "missing history count");
        return rs.getLong(1);
      }
    }
  }

  private static void initAccountTable(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL)");
    }
  }

  private static void seedAccount(Connection conn, long accountId, long cashPoint) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("INSERT INTO account(id, cash_point) VALUES(?, ?)")) {
      ps.setLong(1, accountId);
      ps.setLong(2, cashPoint);
      ps.executeUpdate();
    }
  }

  private static long readRawLong(Connection conn, long accountId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "missing account row: " + accountId);
        return rs.getLong(1);
      }
    }
  }

  private static int readRawInt(Connection conn, long accountId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "missing account row: " + accountId);
        return rs.getInt(1);
      }
    }
  }

  private static void expectArithmeticOverflow(
      long unitPrice, int qty, int maxStack, String scenario) {
    try {
      int actual = L066_WalletArithmeticGuard.safeMultiplyPriceQty(unitPrice, qty, maxStack);
      throw new AssertionError(
          "expected ArithmeticException for " + scenario + " but got " + actual);
    } catch (ArithmeticException expected) {
      require(expected.getMessage() != null, "overflow exception should carry message");
    }
  }

  private static void expectIllegalArgument(
      long unitPrice, int qty, int maxStack, String scenario) {
    try {
      int actual = L066_WalletArithmeticGuard.safeMultiplyPriceQty(unitPrice, qty, maxStack);
      throw new AssertionError(
          "expected IllegalArgumentException for " + scenario + " but got " + actual);
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null, "invalid-arg exception should carry message");
    }
  }

  private static void expectBusinessRejection(ThrowingAction action, String scenario)
      throws Exception {
    try {
      action.run();
      throw new AssertionError("expected BusinessRejectionException for " + scenario);
    } catch (BusinessRejectionException expected) {
      require(expected.getMessage() != null, "rejection exception should carry message");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }
}
