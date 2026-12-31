// 【模块职责】L067 实弹靶场测试：验证钻石向上取整计税边界、C09 拆单封堵与 C10 同账号跨角色阻断。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 库，直接调用 L067_TradeTaxAndAccountGuard 与 TradeTransactionService。
// 【线程模型与不变量】所有测试数据均落盘至临时目录并在 finally 清理，不触碰真实存档与存量业务代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后使用 javac --release 21 编译并以 java 运行本类 main 入口。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_TradeTaxAndAccountGuard;

public final class TradeEscrowTamperFuzzTest {
  private static int checks;

  private TradeEscrowTamperFuzzTest() {}

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    verifyDiaFeeCeilBoundaries();
    verifyC09SmallDiaStructuringBlocked();
    verifyC10SameAccountCrossCharBlocked();
    verifyLiveTradeEscrowBaselineVsGuard();
    System.out.println("PASS TradeEscrowTamperFuzzTest checks=" + checks);
  }

  private static void verifyDiaFeeCeilBoundaries() {
    long[][] expectedMatrix = {
      {0L, 0L},
      {1L, 1L},
      {19L, 1L},
      {20L, 1L},
      {21L, 2L},
      {100L, 5L},
      {Integer.MAX_VALUE, 107_374_183L}
    };
    for (long[] pair : expectedMatrix) {
      long amount = pair[0];
      long expectedFee = pair[1];
      long actualFee = L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(amount);
      check(
          actualFee == expectedFee,
          "calculateDiaFeeCeil(" + amount + ") expected=" + expectedFee + " actual=" + actualFee);
    }

    long maxIntFee = L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(Integer.MAX_VALUE);
    check(maxIntFee > 0L && maxIntFee * 20L >= Integer.MAX_VALUE, "Integer.MAX_VALUE 无溢出且满足向上取整");
    check((maxIntFee - 1L) * 20L < Integer.MAX_VALUE, "Integer.MAX_VALUE 税费为最小上界");

    expectIllegalArgument(() -> L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(-1L), "负数 -1 钻必须拒绝");
    expectIllegalArgument(() -> L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(-20L), "负数 -20 钻必须拒绝");
    expectIllegalArgument(
        () -> L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(Long.MIN_VALUE), "Long.MIN_VALUE 必须拒绝");

    L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(0L);
    L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(2L);
    expectIllegalArgument(
        () -> L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(1L), "1 钻交易税后净得 0 钻必须拒绝");
    expectIllegalArgument(
        () -> L067_TradeTaxAndAccountGuard.assertPositiveNetDiaOffer(-1L), "负数钻石报价必须拒绝");
  }

  private static void verifyC09SmallDiaStructuringBlocked() {
    long baselineTotalFee = 0L;
    long guardedTotalFee = 0L;
    for (int round = 0; round < 10; round++) {
      baselineTotalFee += TradeTransactionService.calculateDiaFee(19L);
      guardedTotalFee += L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(19L);
    }
    check(baselineTotalFee == 0L, "C09 基线复现：10x19 钻拆单税费恒为 0，actual=" + baselineTotalFee);
    check(guardedTotalFee >= 10L, "C09 封堵断言：10x19 钻拆单累计税费必须 >= 10，actual=" + guardedTotalFee);
    check(guardedTotalFee == 10L, "C09 精确断言：10x19 钻累计税费应为 10，actual=" + guardedTotalFee);

    for (long smallDia = 1L; smallDia <= 19L; smallDia++) {
      long fee = L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(smallDia);
      check(fee == 1L, "小额区间 1..19 钻必须收 1 钻税：dia=" + smallDia + ", fee=" + fee);
    }
  }

  private static void verifyC10SameAccountCrossCharBlocked() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-c10-");
    try (Database db = new Database(dir.resolve("c10.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 2),
            "C10 同账号双角色 (1,2) int 重载必须 100% 拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 2, 1),
            "C10 同账号双角色 (2,1) 反向调用必须 100% 拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1L, 2L),
            "C10 同账号双角色 (1L,2L) long 重载必须 100% 拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 1),
            "同角色自交易 (1,1) 必须拒绝");

        L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 3);
        L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 3, 1);
        L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 2L, 3L);
        checks += 3;

        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 4),
            "目标角色已软删必须拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 4, 1),
            "发起角色已软删必须拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 999),
            "目标角色不存在必须拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 999, 1),
            "发起角色不存在必须拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 5),
            "角色缺失 account_id 必须 fail-closed 拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 0, 3),
            "非正发起角色 ID 必须拒绝");
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(null, 1, 3),
            "空数据库连接必须拒绝");
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyLiveTradeEscrowBaselineVsGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-live-");
    try (Database db = new Database(dir.resolve("live.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      var sameAccountSession = trade.beginTrade(1L, "AliceAlt");
      check("PENDING".equals(sameAccountSession.status()), "基线复现：未接线前同账号 beginTrade 未被拒绝");
      trade.cancelTrade(1L, sameAccountSession.tradeId());

      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L067_TradeTaxAndAccountGuard.assertDistinctAccounts(conn, 1, 2),
            "胶囊生效：同账号 AliceMain(1) -> AliceAlt(2) 在建单前被阻断");
      }

      var crossAccountSession = trade.beginOpenTrade(1L, 3L, "BobMain");
      trade.putCurrency(1L, crossAccountSession.tradeId(), "DIA", 19L);
      int ver = trade.getSession(crossAccountSession.tradeId()).version();
      var first = trade.firstConfirm(1L, crossAccountSession.tradeId(), ver);
      var settled = trade.secondConfirmAndSettle(3L, crossAccountSession.tradeId(), first.version());
      check(settled.diaFee() == 0L, "基线复现：19 钻真实结算税费为 0");
      check(
          L067_TradeTaxAndAccountGuard.calculateDiaFeeCeil(19L) == 1L,
          "胶囊生效：19 钻向上取整税费为 1，封堵零税漏洞");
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
              + "(5, NULL, 'CorruptChar', 5000, 1000, 60, NULL)");
    }
  }

  private static void expectIllegalArgument(ThrowingAction action, String reason) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(reason + " (unexpected " + unexpected + ")", unexpected);
    }
    throw new AssertionError("Expected IllegalArgumentException: " + reason);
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
