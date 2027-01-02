// 【模块职责】L067 待确认受邀方双 PENDING 会话实弹靶场测试：复现基线缺陷并验证守卫胶囊拦截、自排除与拒绝/过期恢复语义。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 库，直接调用 TradeTransactionService 与 L067_PendingInviteeExclusivityGuard。
// 【线程模型与不变量】全部测试数据落盘至临时目录并在 finally 中清理，使用可控时钟确定性验证超时清理，不触碰存量业务代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后使用 javac --release 21 编译并以 java -ea 运行本类 main 入口。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Random;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_PendingInviteeExclusivityGuard;

public final class L067_PendingInviteeDualSessionFuzzTest {
  private static final long ALICE_ID = 1L;
  private static final long BOB_ID = 2L;
  private static final long CHARLIE_ID = 3L;
  private static final long DAVE_ID = 4L;
  private static final long DELETED_BOB_ID = 5L;

  private static int checks;

  private L067_PendingInviteeDualSessionFuzzTest() {}

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static final class MutableClock extends Clock {
    private Instant current;

    private MutableClock(Instant initial) {
      this.current = initial;
    }

    void advanceSeconds(long seconds) {
      this.current = this.current.plusSeconds(seconds);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current;
    }
  }

  public static void main(String[] args) throws Exception {
    verifyBaselineDualPendingReproductionAndGuardBlock();
    verifyAnswerExcludesSelfTradeOnly();
    verifyRecoveryAfterDeclineOrCancel();
    verifyRecoveryAfterPendingExpiration();
    verifyEdgeCasesAndSoftDeletedIsolation();
    verifyDeterministicFuzzMatrix();
    System.out.println("PASS L067_PendingInviteeDualSessionFuzzTest checks=" + checks);
  }

  /** 复现基线 Alice->Bob 后 Bob->Charlie 成功建双 PENDING（pendingCount=2），并断言胶囊 100% 拦截。 */
  private static void verifyBaselineDualPendingReproductionAndGuardBlock() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-dual-pending-");
    try (Database db = new Database(dir.resolve("dual.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      var clock = new MutableClock(Instant.ofEpochSecond(1_700_000_000L));
      var trade = new TradeTransactionService(db, clock, 0L);

      TradeSession aliceToBob = trade.beginTrade(ALICE_ID, "Bob");
      check("PENDING".equals(aliceToBob.status()), "Alice->Bob 建单应为 PENDING");
      check(aliceToBob.partnerId() == 0L, "PENDING 邀请受邀方 partner_id 应为 0");

      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, BOB_ID),
            "胶囊必须 100% 拦截已有 PENDING 邀请的受邀方 Bob");
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, ALICE_ID),
            "胶囊必须 100% 拦截已有 PENDING 发起单的 Alice");
        L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, CHARLIE_ID);
        checks++;
      }

      TradeSession bobToCharlie = trade.beginTrade(BOB_ID, "Charlie");
      check("PENDING".equals(bobToCharlie.status()), "基线复现：未接线前 Bob->Charlie 仍能建第二笔 PENDING");
      int pendingCount = countPendingSessions(db);
      check(pendingCount == 2, "基线复现：库中并发 PENDING 交易数应为 2，actual=" + pendingCount);
    } finally {
      deleteRecursively(dir);
    }
  }

  /** 验证 answerTrade 应答本笔邀请时传入 excludeTradeId 可排除自身，但若另有未决/活跃单仍被拦截。 */
  private static void verifyAnswerExcludesSelfTradeOnly() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-answer-exclude-");
    try (Database db = new Database(dir.resolve("exclude.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      var clock = new MutableClock(Instant.ofEpochSecond(1_700_001_000L));
      var trade = new TradeTransactionService(db, clock, 0L);

      TradeSession aliceToBob = trade.beginTrade(ALICE_ID, "Bob");
      try (Connection conn = db.open()) {
        L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(
            conn, BOB_ID, aliceToBob.tradeId());
        checks++;
        expectIllegalArgument(
            () ->
                L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(
                    conn, BOB_ID, "tr-unrelated-id"),
            "传入无关 tradeId 时仍必须拦截受邀方 Bob");
      }

      TradeSession bobToCharlie = trade.beginTrade(BOB_ID, "Charlie");
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () ->
                L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(
                    conn, BOB_ID, aliceToBob.tradeId()),
            "Bob 另发起 Bob->Charlie 后，即使排除 Alice->Bob 自身也必须被拦截");
      }

      trade.cancelTrade(BOB_ID, bobToCharlie.tradeId());
      TradeSession opened = trade.answerTrade(BOB_ID, aliceToBob.tradeId(), true);
      check("OPEN".equals(opened.status()), "清理并发单后 Bob 正常接受 Alice 邀请进入 OPEN");
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, BOB_ID),
            "进入 OPEN 状态后 Bob 必须继续被守卫拦截");
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  /** 验证 Bob 拒绝或取消 Alice 邀请后立即解除阻塞，可正常对 Charlie 发起交易。 */
  private static void verifyRecoveryAfterDeclineOrCancel() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-decline-");
    try (Database db = new Database(dir.resolve("decline.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      var clock = new MutableClock(Instant.ofEpochSecond(1_700_002_000L));
      var trade = new TradeTransactionService(db, clock, 0L);

      TradeSession aliceToBob = trade.beginTrade(ALICE_ID, "Bob");
      TradeSession declined = trade.answerTrade(BOB_ID, aliceToBob.tradeId(), false);
      check("ROLLED_BACK".equals(declined.status()), "Bob 拒绝邀请后会话应回滚为 ROLLED_BACK");

      try (Connection conn = db.open()) {
        L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, BOB_ID);
        L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, ALICE_ID);
        checks += 2;
      }

      TradeSession bobToCharlie = trade.beginTrade(BOB_ID, "Charlie");
      check("PENDING".equals(bobToCharlie.status()), "拒绝后 Bob->Charlie 应正常建单");
      check(countPendingSessions(db) == 1, "拒绝后仅存在 1 笔合法 PENDING 会话");
    } finally {
      deleteRecursively(dir);
    }
  }

  /** 验证超时未应答的幽灵 PENDING 邀请经 expireStaleSessions 清理后，Bob 立即恢复正常发起交易能力。 */
  private static void verifyRecoveryAfterPendingExpiration() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-expire-");
    try (Database db = new Database(dir.resolve("expire.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      var clock = new MutableClock(Instant.ofEpochSecond(1_700_003_000L));
      var trade = new TradeTransactionService(db, clock, 0L);

      TradeSession aliceToBob = trade.beginTrade(ALICE_ID, "Bob");
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, BOB_ID),
            "过期前 Bob 必须处于待确认互斥拦截态");
      }

      long ttl = TradeTransactionService.pendingTtlSec();
      clock.advanceSeconds(ttl + 5L);
      var report =
          TradeTransactionService.expireStaleSessions(
              db, clock.instant().getEpochSecond(), ttl, TradeTransactionService.openTtlSec());
      check(report.sessionsRolledBack() == 1, "过期清理应回滚 1 笔幽灵 PENDING 会话");
      check(
          "ROLLED_BACK".equals(trade.getSession(aliceToBob.tradeId()).status()),
          "幽灵 PENDING 邀请状态应更新为 ROLLED_BACK");

      try (Connection conn = db.open()) {
        L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, BOB_ID);
        checks++;
      }

      TradeSession bobToCharlie = trade.beginTrade(BOB_ID, "Charlie");
      check("PENDING".equals(bobToCharlie.status()), "过期清理后 Bob->Charlie 应恢复正常建单");
      check(countPendingSessions(db) == 1, "过期恢复后仅存在 1 笔合法 PENDING 会话");
    } finally {
      deleteRecursively(dir);
    }
  }

  /** 验证空连接、非法角色 ID、软删同名角色隔离及首尾空格 target_name 边界。 */
  private static void verifyEdgeCasesAndSoftDeletedIsolation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-edge-");
    try (Database db = new Database(dir.resolve("edge.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      TradeTransactionService.installSchema(db);
      try (Connection conn = db.open()) {
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(null, BOB_ID),
            "null 数据库连接必须 fail-closed 拒绝");
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, 0L),
            "charId=0 必须拒绝");
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, -7L),
            "负数 charId 必须拒绝");

        try (Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
                  + "first_confirmer_id,version,created_at,updated_at) "
                  + "VALUES('tr-pad-1',1,0,'  Bob  ','PENDING',0,0,1700004000,1700004000)");
        }
        expectIllegalArgument(
            () -> L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, BOB_ID),
            "带首尾空格的 target_name 仍必须匹配活跃角色 Bob 并拦截");
        L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, DELETED_BOB_ID);
        checks++;
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  /** 确定性 40 轮 Fuzz：随机邀请、应答、拒绝与超时，校验任意时刻受邀方并发发起均被守卫 100% 拦截。 */
  private static void verifyDeterministicFuzzMatrix() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-fuzz-");
    try (Database db = new Database(dir.resolve("fuzz.db").toString(), SoloBalance.VANILLA)) {
      seedCharacters(db);
      var clock = new MutableClock(Instant.ofEpochSecond(1_700_010_000L));
      var trade = new TradeTransactionService(db, clock, 0L);
      var rng = new Random(20270101L);
      long[] ids = {ALICE_ID, BOB_ID, CHARLIE_ID, DAVE_ID};
      String[] names = {"Alice", "Bob", "Charlie", "Dave"};

      for (int round = 0; round < 40; round++) {
        int a = rng.nextInt(ids.length);
        int b = (a + 1 + rng.nextInt(ids.length - 1)) % ids.length;
        TradeSession pending = trade.beginTrade(ids[a], names[b]);
        try (Connection conn = db.open()) {
          expectIllegalArgument(
              () ->
                  L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, ids[b]),
              "Fuzz 第 " + round + " 轮受邀方必须被拦截");
          L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(
              conn, ids[b], pending.tradeId());
          checks++;
        }
        if (round % 2 == 0) {
          trade.answerTrade(ids[b], pending.tradeId(), false);
        } else {
          clock.advanceSeconds(TradeTransactionService.pendingTtlSec() + 1L);
          TradeTransactionService.expireStaleSessions(
              db,
              clock.instant().getEpochSecond(),
              TradeTransactionService.pendingTtlSec(),
              TradeTransactionService.openTtlSec());
        }
        try (Connection conn = db.open()) {
          L067_PendingInviteeExclusivityGuard.requireNoActiveOrPendingTrade(conn, ids[b]);
          checks++;
        }
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static int countPendingSessions(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement("SELECT COUNT(*) FROM trade_sessions WHERE status='PENDING'");
        ResultSet rows = stmt.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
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
              + "(1, 1001, 'Alice', 5000, 1000, 60, NULL),"
              + "(2, 2002, 'Bob', 5000, 1000, 60, NULL),"
              + "(3, 3003, 'Charlie', 5000, 1000, 60, NULL),"
              + "(4, 4004, 'Dave', 5000, 1000, 60, NULL),"
              + "(5, 5005, 'Bob', 5000, 1000, 60, '2026-01-01T00:00:00Z')");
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
