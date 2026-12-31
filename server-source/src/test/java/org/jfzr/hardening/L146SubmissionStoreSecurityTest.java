// 【职责】专项验证 PlayerSubmissionStore 的规范化去重、32 线程并发唯一性、退避限速、只读上限与常量时间比对。
// 【入口】独立运行于临时 SQLite 数据库，通过 ContractAndLuckyService 公开门面与包内常量时间工具验证。
// 【不变量】同码变体并发仅 1 次成功落库；超频或连错触发退避零写库；只读列表严格截断至 200 行且拦截非正 ID。
// 【复核】执行 L146SubmissionStoreSecurityTest 并与 PhaseEWorldBossEndgameRegression 联合确认无回退。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.feature.ContractAndLuckyService;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;

public final class L146SubmissionStoreSecurityTest {
  private static final int CONCURRENT_THREADS = 32;
  private static final long BASE_NOW = 1_700_000_000L;

  private L146SubmissionStoreSecurityTest() {}

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("l146-submission-security-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      if (args.length == 2 && args[0].equals("--ordinary-receipt")) {
        verifyDurableWrite(db, args[1]);
        return;
      }
      verifyConcurrentNormalizedCashInputAndReportDedup(db);
      verifyFailureBackoffAndSlidingWindowRateLimit(db);
      verifyBoundsReadonlyLimitsAndConstantTimeEquals(db);
      System.out.println("PASS L146SubmissionStoreSecurityTest");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  private static ActionResult ordinarySubmission(Database db, boolean cash, long owner)
      throws SQLException {
    return cash ? ContractAndLuckyService.submitCashItemInput(db, owner, "Package", "CODE-73", 3, BASE_NOW)
        : ContractAndLuckyService.submitUserReport(db, owner, "OwnedTarget", 2, "Ordinary reason", BASE_NOW);
  }

  private static void verifyDurableWrite(Database db, String mode) throws Exception {
    boolean cash = mode.startsWith("cash");
    long owner = 511;
    String table = cash ? "e2_cash_item_inputs" : "e2_user_reports";
    String ownerColumn = cash ? "character_id" : "reporter_id";
    require(ordinarySubmission(db, cash, owner + 1).accepted(), "baseline submission");
    String event = mode.endsWith("ignore") ? "BEFORE INSERT ON " + table + " BEGIN SELECT RAISE(IGNORE); END"
        : "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET status='CHANGED' WHERE "
            + ownerColumn + "=NEW." + ownerColumn + "; END";
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("CREATE TRIGGER lost_submission " + event);
      try {
        ordinarySubmission(db, cash, owner);
        throw new AssertionError("Storage failure misclassified as a normal submission outcome: " + mode);
      } catch (SQLException expected) {
        require(expected.getMessage().contains("not recorded exactly"), "specific persistence failure");
      }
      try (var rows = stmt.executeQuery("SELECT count(*) FROM " + table)) {
        require(rows.next() && rows.getInt(1) == 1, "rollback leaves the unrelated baseline row");
      }
      stmt.execute("DROP TRIGGER lost_submission");
      require(ordinarySubmission(db, cash, owner).accepted(), "retry accepted");
      ActionResult duplicate = ordinarySubmission(db, cash, owner);
      require(!duplicate.accepted(), "genuine duplicate remains distinct");
    }
    System.out.println("SUBMISSION_DURABLE_OK " + mode);
  }

  private static void verifyConcurrentNormalizedCashInputAndReportDedup(Database db)
      throws Exception {
    String[] variants = {
        "CODE-2026",
        "code-2026",
        "ＣＯＤＥ-2026",
        "CODE-2026\u200B",
        "  code-2026  ",
        "\uFEFFCode-2026\u200D",
        "ｃｏｄｅ－２０２６",
        "Code-2026\u0007"
    };
    long characterId = 2001L;
    CountDownLatch ready = new CountDownLatch(CONCURRENT_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger acceptedCount = new AtomicInteger();
    AtomicInteger rejectedCount = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        String codeVariant = variants[i % variants.length];
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
            ActionResult result = ContractAndLuckyService.submitCashItemInput(
                db, characterId, "  Pkg_2026\u200B ", codeVariant, 1, BASE_NOW);
            if (result.accepted()) {
              acceptedCount.incrementAndGet();
            } else {
              rejectedCount.incrementAndGet();
            }
          } catch (Exception failure) {
            throw new RuntimeException(failure);
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    require(acceptedCount.get() == 1, "并发提交同码变体应恰好成功 1 次，实际=" + acceptedCount.get());
    require(rejectedCount.get() == CONCURRENT_THREADS - 1,
        "并发提交其余 31 次应全部拒绝，实际=" + rejectedCount.get());
    var rows = ContractAndLuckyService.listCashItemInputs(db, characterId);
    require(rows.size() == 1, "数据库 e2_cash_item_inputs 应仅存在 1 行，实际=" + rows.size());
    require("CODE-2026".equals(rows.get(0).inputCode()),
        "落库兑换码应规范化为 CODE-2026，实际=" + rows.get(0).inputCode());
    require("Pkg_2026".equals(rows.get(0).productKey()),
        "落库商品键应规范化为 Pkg_2026，实际=" + rows.get(0).productKey());

    long reporterId = 2002L;
    ActionResult firstReport = ContractAndLuckyService.submitUserReport(
        db, reporterId, " BotX\u200B ", 1, "spam", BASE_NOW);
    require(firstReport.accepted(), "首次举报应成功");
    ActionResult lowerDup = ContractAndLuckyService.submitUserReport(
        db, reporterId, "botx", 1, "spam", BASE_NOW + 1);
    require(!lowerDup.accepted() && "duplicate_report".equals(lowerDup.reason()),
        "小写变体举报应被拦截");
    ActionResult fullWidthDup = ContractAndLuckyService.submitUserReport(
        db, reporterId, "ＢｏｔＸ", 1, "spam", BASE_NOW + 2);
    require(!fullWidthDup.accepted() && "duplicate_report".equals(fullWidthDup.reason()),
        "全角变体举报应被拦截");
    var reports = ContractAndLuckyService.listReports(db, reporterId);
    require(reports.size() == 1 && "BotX".equals(reports.get(0).targetName()),
        "举报记录应仅保留 1 条且维持展示大小写 BotX");
  }

  private static void verifyFailureBackoffAndSlidingWindowRateLimit(Database db)
      throws SQLException {
    long backoffChar = 3001L;
    long now = BASE_NOW;
    for (int i = 0; i < 5; i++) {
      ActionResult bad = ContractAndLuckyService.submitCashItemInput(
          db, backoffChar, "Pkg_B", "   ", 1, now + i);
      require(!bad.accepted() && "invalid_input".equals(bad.reason()),
          "第 " + (i + 1) + " 次非法码应返回 invalid_input");
    }

    ActionResult locked = ContractAndLuckyService.submitCashItemInput(
        db, backoffChar, "Pkg_B", "VALID-LOCKED-1", 1, now + 10);
    require(!locked.accepted() && "rate_limited".equals(locked.reason()),
        "连错 5 次后锁定窗口内合法码应返回 rate_limited");
    require(ContractAndLuckyService.listCashItemInputs(db, backoffChar).isEmpty(),
        "退避锁定期间不得写入数据库");

    ActionResult recovered = ContractAndLuckyService.submitCashItemInput(
        db, backoffChar, "Pkg_B", "VALID-AFTER-30S", 1, now + 35);
    require(recovered.accepted(), "超过 30 秒退避窗口后合法码应成功落库");
    require(ContractAndLuckyService.listCashItemInputs(db, backoffChar).size() == 1,
        "恢复后应写入 1 条记录");

    long windowChar = 3002L;
    long windowStart = BASE_NOW + 1000L;
    for (int i = 0; i < 10; i++) {
      ActionResult ok = ContractAndLuckyService.submitCashItemInput(
          db, windowChar, "Pkg_W", "WIN-CODE-" + i, 1, windowStart + i);
      require(ok.accepted(), "60 秒窗口内第 " + (i + 1) + " 次合法提交应成功");
    }
    ActionResult eleventh = ContractAndLuckyService.submitCashItemInput(
        db, windowChar, "Pkg_W", "WIN-CODE-10", 1, windowStart + 30);
    require(!eleventh.accepted() && "rate_limited".equals(eleventh.reason()),
        "60 秒窗口内第 11 次提交应触发 rate_limited");

    ActionResult afterWindow = ContractAndLuckyService.submitCashItemInput(
        db, windowChar, "Pkg_W", "WIN-CODE-11", 1, windowStart + 65);
    require(afterWindow.accepted(), "滑出 60 秒窗口后应恢复允许提交");

    long millisChar = 3003L;
    long nowMillis = BASE_NOW * 1000L;
    for (int i = 0; i < 5; i++) {
      ActionResult fail = ContractAndLuckyService.submitCashItemInput(
          db, millisChar, "Pkg_M", "BAD CODE " + i, 1, nowMillis + i * 1000L);
      require(!fail.accepted(), "毫秒时间戳下含空白字符的非法码应被拒");
    }
    ActionResult millisLocked = ContractAndLuckyService.submitCashItemInput(
        db, millisChar, "Pkg_M", "MILLIS-OK-1", 1, nowMillis + 10_000L);
    require(!millisLocked.accepted() && "rate_limited".equals(millisLocked.reason()),
        "毫秒时间戳退避锁定应生效");
  }

  private static void verifyBoundsReadonlyLimitsAndConstantTimeEquals(Database db)
      throws Exception {
    String over64 = "A".repeat(65);
    ActionResult badCodeLen = ContractAndLuckyService.submitCashItemInput(
        db, 4001L, "Pkg_L", over64, 1, BASE_NOW);
    require(!badCodeLen.accepted() && "invalid_input".equals(badCodeLen.reason()),
        "超长兑换码(>64)应被拒");
    ActionResult badProductLen = ContractAndLuckyService.submitCashItemInput(
        db, 4002L, over64, "CODE-OK-1", 1, BASE_NOW);
    require(!badProductLen.accepted() && "invalid_input".equals(badProductLen.reason()),
        "超长商品键(>64)应被拒");
    ActionResult badTargetLen = ContractAndLuckyService.submitUserReport(
        db, 4003L, over64, 1, "spam", BASE_NOW);
    require(!badTargetLen.accepted() && "invalid_report".equals(badTargetLen.reason()),
        "超长被举报目标(>64)应被拒");
    ActionResult badNowCash = ContractAndLuckyService.submitCashItemInput(
        db, 4004L, "Pkg_L", "CODE-OK-2", 1, 0L);
    require(!badNowCash.accepted() && "invalid_input".equals(badNowCash.reason()),
        "now <= 0 时兑换码提交应被拒");
    ActionResult badNowReport = ContractAndLuckyService.submitUserReport(
        db, 4004L, "TargetA", 1, "spam", -1L);
    require(!badNowReport.accepted() && "invalid_report".equals(badNowReport.reason()),
        "now <= 0 时举报提交应被拒");

    long bulkChar = 4010L;
    seedBulkRows(db, bulkChar, 250);
    var cashRows = ContractAndLuckyService.listCashItemInputs(db, bulkChar);
    var reportRows = ContractAndLuckyService.listReports(db, bulkChar);
    require(cashRows.size() == 200, "listCashItemInputs 应限制最多返回 200 行，实际=" + cashRows.size());
    require(reportRows.size() == 200, "listReports 应限制最多返回 200 行，实际=" + reportRows.size());
    require(countRows(db, "e2_cash_item_inputs", "character_id", bulkChar) == 250,
        "底层表应确实预置 250 条兑换码记录");
    require(countRows(db, "e2_user_reports", "reporter_id", bulkChar) == 250,
        "底层表应确实预置 250 条举报记录");

    require(ContractAndLuckyService.listCashItemInputs(db, 0L).isEmpty(), "characterId=0 应返回空列表");
    require(ContractAndLuckyService.listCashItemInputs(db, -5L).isEmpty(), "characterId<0 应返回空列表");
    require(ContractAndLuckyService.listReports(db, 0L).isEmpty(), "reporterId=0 应返回空列表");
    require(ContractAndLuckyService.listReports(db, -5L).isEmpty(), "reporterId<0 应返回空列表");

    Method eqMethod = Class.forName("org.jfzr.feature.PlayerSubmissionStore")
        .getDeclaredMethod("constantTimeCodeEquals", String.class, String.class);
    eqMethod.setAccessible(true);
    require(Boolean.TRUE.equals(eqMethod.invoke(null, "code-2026", "CODE-2026")),
        "constantTimeCodeEquals 应接受大小写变体");
    require(Boolean.TRUE.equals(eqMethod.invoke(null, "ＣＯＤＥ-2026\u200B", "  code-2026  ")),
        "constantTimeCodeEquals 应接受全角与零宽变体");
    require(Boolean.FALSE.equals(eqMethod.invoke(null, "CODE-2026", "CODE-2027")),
        "constantTimeCodeEquals 对不同码应返回 false");
    require(Boolean.FALSE.equals(eqMethod.invoke(null, null, "CODE-2026")),
        "constantTimeCodeEquals 对 null 应返回 false");
    require(Boolean.FALSE.equals(eqMethod.invoke(null, "   ", "   ")),
        "constantTimeCodeEquals 对空白码应返回 false");
  }

  private static void seedBulkRows(Database db, long charId, int count) throws SQLException {
    String cashSql = "INSERT INTO e2_cash_item_inputs"
        + "(character_id,product_key,input_code,quantity,status,created_at)"
        + " VALUES(?,?,?,?, 'RECORDED', ?)";
    String reportSql = "INSERT INTO e2_user_reports"
        + "(reporter_id,target_name,category,reason,status,created_at)"
        + " VALUES(?,?,1,'bulk','OPEN',?)";
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (PreparedStatement cashPs = conn.prepareStatement(cashSql);
          PreparedStatement reportPs = conn.prepareStatement(reportSql)) {
        for (int i = 0; i < count; i++) {
          cashPs.setLong(1, charId);
          cashPs.setString(2, "Pkg_Bulk");
          cashPs.setString(3, "BULK-CODE-" + i);
          cashPs.setInt(4, 1);
          cashPs.setLong(5, BASE_NOW + i);
          cashPs.addBatch();

          reportPs.setLong(1, charId);
          reportPs.setString(2, "Target_" + i);
          reportPs.setLong(3, BASE_NOW + i);
          reportPs.addBatch();
        }
        cashPs.executeBatch();
        reportPs.executeBatch();
        conn.commit();
      }
    }
  }

  private static int countRows(Database db, String table, String col, long id) throws SQLException {
    String sql = "SELECT COUNT(*) FROM " + table + " WHERE " + col + "=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void cleanupDbFiles(Path dbPath) {
    try {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    } catch (Exception ignored) {
      // 临时测试文件清理失败不影响已通过的断言结果
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
