// 【模块职责】L067 独立靶场回归测试：覆盖钻石税向上取整边界（含 Long.MAX_VALUE）、1 钻空净得拒绝与同账号/异常账号阻断。
// 【上游入口与下游输出】直接验证 L067_TradeTaxAndAccountGuard 契约，并在隔离临时 SQLite 库中对照 TradeTransactionService 基线行为。
// 【线程模型与不变量】无共享状态；所有临时 SQLite 目录在 finally 清理，不触碰生产代码与真实数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac --release 21 编译并用 java -ea 运行 main 入口。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_TradeTaxAndAccountGuard;

public final class L067_TradeDiaTaxAndSameAccountTest {
  private static final long EXPECTED_LONG_MAX_FEE = 461_168_601_842_738_791L;
  private static int checks;

  private L067_TradeDiaTaxAndSameAccountTest() {}

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    verifyDiaFeeCeilMatrixAndOverflow();
    verifyPositiveNetDiaOfferAndStructuring();
    verifySameAndCrossAccountChecks();
    verifyMissingAccountIdAndFaultTolerance();
    verifyBaselineLiveTradeProbeVsGuard();
    System.out.println("PASS L067_TradeDiaTaxAndSameAccountTest checks=" + checks);
  }

  private static void verifyDiaFeeCeilMatrixAndOverflow() {
    long[][] matrix = {
      {0L, 0L},
      {1L, 1L},
      {19L, 1L},
      {20L, 1L},
      {21L, 2L},
      {100L, 5L},
      {Integer.MAX_VALUE, 107_374_183L},
      {Long.MAX_VALUE, EXPECTED_LONG_MAX_FEE}
    };
    for (long[] pair : matrix) {
      long actual = L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(pair[0]);
      check(actual == pair[1], "fee(" + pair[0] + ") expected=" + pair[1] + " actual=" + actual);
    }

    BigInteger maxBig = BigInteger.valueOf(Long.MAX_VALUE);
    BigInteger feeBig = BigInteger.valueOf(EXPECTED_LONG_MAX_FEE);
    BigInteger divisor = BigInteger.valueOf(L067_TradeTaxAndAccountGuard.DIA_FEE_DIVISOR);
    check(feeBig.multiply(divisor).compareTo(maxBig) >= 0, "Long.MAX_VALUE 税费满足向上取整上界");
    check(
        feeBig.subtract(BigInteger.ONE).multiply(divisor).compareTo(maxBig) < 0,
        "Long.MAX_VALUE 税费为最小上界且无溢出");

    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(-1L),
        "负数 -1 钻必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(-20L),
        "负数 -20 钻必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(Long.MIN_VALUE),
        "Long.MIN_VALUE 必须拒绝");
  }

  private static void verifyPositiveNetDiaOfferAndStructuring() {
    L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(0L);
    L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(2L);
    L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(19L);
    L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(20L);
    L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(Long.MAX_VALUE);
    checks += 5;

    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(1L),
        "1 钻报价税后净额为 0 必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(-1L),
        "负数钻石报价必须拒绝");

    long baselineSum = 0L;
    long guardedSum = 0L;
    for (int i = 0; i < 10; i++) {
      baselineSum += TradeTransactionService.calculateDiaFee(19L);
      guardedSum += L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(19L);
    }
    check(baselineSum == 0L, "C10 基线复现：10x19 钻拆单税费恒为 0");
    check(guardedSum == 10L, "C10 封堵断言：10x19 钻拆单累计税费应为 10");
    for (long dia = 1L; dia <= 19L; dia++) {
      check(
          L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(dia) == 1L,
          "1..19 钻区间最低收 1 钻税：dia=" + dia);
    }
  }

  private static void verifySameAndCrossAccountChecks() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-acct-");
    try (Database db = new Database(dir.resolve("acct.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      try (Connection conn = db.open()) {
        expectException(
            IllegalArgumentException.class,
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 2),
            "同账号双角色 (1,2) int 重载必须拒绝");
        expectException(
            IllegalArgumentException.class,
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 2, 1),
            "同账号双角色 (2,1) 反向必须拒绝");
        expectException(
            IllegalArgumentException.class,
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 2L),
            "同账号双角色 (1L,2L) long 重载必须拒绝");
        expectException(
            IllegalArgumentException.class,
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 1L),
            "同角色自交易必须拒绝");

        L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 3);
        L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 3, 1);
        L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 2L, 3L);
        checks += 3;
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyMissingAccountIdAndFaultTolerance() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-fault-");
    try (Database db = new Database(dir.resolve("fault.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      try (Connection conn = db.open()) {
        assertInvalidAccountCases(conn);
      }
      verifySchemaFaultFailsClosed(dir);
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void assertInvalidAccountCases(Connection conn) {
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 5L),
        "目标角色缺少 account_id 必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 5L, 1L),
        "发起角色缺少 account_id 必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 4L),
        "目标角色已软删必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 4L, 1L),
        "发起角色已软删必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 999L),
        "目标角色不存在必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 0L, 3L),
        "非正角色 ID 必须拒绝");
    expectException(
        IllegalArgumentException.class,
        () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(null, 1L, 3L),
        "空数据库连接必须拒绝");
  }

  private static void verifySchemaFaultFailsClosed(Path dir) throws Exception {
    try (Database broken =
            new Database(dir.resolve("no_account_col.db").toString(), SoloBalance.VANILLA);
        Connection conn = broken.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, delete_at TEXT)");
      st.execute("INSERT INTO game_character(id, name, delete_at) VALUES (1, 'A', NULL), (2, 'B', NULL)");
      expectException(
          SQLException.class,
          () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 2L),
          "缺 account_id 列时必须 fail-closed 抛出 SQLException");
    }
  }

  private static void verifyBaselineLiveTradeProbeVsGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-probe-");
    try (Database db = new Database(dir.resolve("probe.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      var sameAcct = trade.beginTrade(1L, "AliceAlt");
      check("PENDING".equals(sameAcct.status()), "C11 基线复现：未接线前同账号建单成功");
      trade.cancelTrade(1L, sameAcct.tradeId());
      try (Connection conn = db.open()) {
        expectException(
            IllegalArgumentException.class,
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 2L),
            "C11 胶囊阻断：同账号建单校验拒绝");
      }

      var cross = trade.beginOpenTrade(1L, 3L, "BobMain");
      trade.putCurrencyOffer(1L, cross.tradeId(), 500L, 19L);
      int ver = trade.getSession(cross.tradeId()).version();
      var first = trade.firstConfirm(1L, cross.tradeId(), ver);
      var settled = trade.secondConfirmAndSettle(3L, cross.tradeId(), first.version());
      check(settled.diaFee() == 0L, "C10 基线复现：19 钻交易税实测为 0");
      check(L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(19L) == 1L, "C10 胶囊生效：19 钻税额为 1");
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, "
              + "gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold, dia, level, delete_at) VALUES "
              + "(1, 1001, 'AliceMain', 5000, 1000, 60, NULL),"
              + "(2, 1001, 'AliceAlt', 5000, 1000, 60, NULL),"
              + "(3, 2002, 'BobMain', 5000, 1000, 60, NULL),"
              + "(4, 2002, 'BobDeleted', 5000, 1000, 60, '2026-01-01T00:00:00Z'),"
              + "(5, NULL, 'NoAccountChar', 5000, 1000, 60, NULL)");
    }
  }

  private static void expectException(
      Class<? extends Exception> expectedType, ThrowingAction action, String reason) {
    try {
      action.run();
    } catch (Exception caught) {
      if (expectedType.isInstance(caught)) {
        checks++;
        return;
      }
      throw new AssertionError(reason + " (unexpected " + caught + ")", caught);
    }
    throw new AssertionError("Expected " + expectedType.getSimpleName() + ": " + reason);
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + reason);
    }
    checks++;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
