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
      verifyConcurrentNormalizedCashInputAndReportDedup(db);
      verifyFailureBackoffAndSlidingWindowRateLimit(db);
      verifyBoundsReadonlyLimitsAndConstantTimeEquals(db);
      verifyReportAndCashInputBackoffIsolation(db);
      verifyMultiDimensionalRateLimitAndConcurrency(db);
      verifyLockedStateEvictionProtectionAndFailClosed();
      verifyUppercaseExpansionLengthGuard(db);
      verifyCrossCharacterUniqueRedemptionAndLegacyDegradation(db);
      System.out.println("PASS L146SubmissionStoreSecurityTest");
    } finally {
      cleanupDbFiles(dbPath);
    }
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

  private static void verifyReportAndCashInputBackoffIsolation(Database db) throws SQLException {
    long charId = 5001L;
    long now = BASE_NOW + 2000L;
    for (int i = 0; i < 4; i++) {
      ActionResult bad = ContractAndLuckyService.submitCashItemInput(
          db, charId, "Pkg_Iso", "   ", 1, now + i);
      require(!bad.accepted() && "invalid_input".equals(bad.reason()),
          "前 4 次非法兑换码应返回 invalid_input");
    }
    ActionResult reportOk = ContractAndLuckyService.submitUserReport(
        db, charId, "IsoTarget", 1, "legit report", now + 4);
    require(reportOk.accepted() && "submitted".equals(reportOk.reason()),
        "穿插合法举报应返回 submitted");

    ActionResult fifthBad = ContractAndLuckyService.submitCashItemInput(
        db, charId, "Pkg_Iso", "   ", 1, now + 5);
    require(!fifthBad.accepted() && "invalid_input".equals(fifthBad.reason()),
        "第 5 次非法兑换码应返回 invalid_input 并触发退避锁定");

    ActionResult sixthValid = ContractAndLuckyService.submitCashItemInput(
        db, charId, "Pkg_Iso", "ISO-VALID-CODE", 1, now + 10);
    require(!sixthValid.accepted() && "rate_limited".equals(sixthValid.reason()),
        "成功举报不得重置兑换码失败计数，第 6 次合法提交应返回 rate_limited");
    require(ContractAndLuckyService.listCashItemInputs(db, charId).isEmpty(),
        "退避锁定期间不得落库兑换码记录");

    ActionResult reportStillOk = ContractAndLuckyService.submitUserReport(
        db, charId, "IsoTarget2", 1, "second report", now + 11);
    require(reportStillOk.accepted() && "submitted".equals(reportStillOk.reason()),
        "兑换码退避锁定不得阻塞独立类型的合法举报");
  }

  private static void verifyMultiDimensionalRateLimitAndConcurrency(Database db) throws Exception {
    Method multiCash = Class.forName("org.jfzr.feature.PlayerSubmissionStore")
        .getDeclaredMethod("cashInput", Database.class, long.class, long.class, String.class,
            String.class, String.class, int.class, long.class);
    multiCash.setAccessible(true);

    long now = BASE_NOW + 3000L;
    long sharedAccount = 6100L;
    for (int i = 0; i < 5; i++) {
      ActionResult res = (ActionResult) multiCash.invoke(
          null, db, 6101L + i, sharedAccount, "198.51.100." + (10 + i),
          "Pkg_Multi", "   ", 1, now + i);
      require(!res.accepted() && "invalid_input".equals(res.reason()),
          "同账号换角色第 " + (i + 1) + " 次失败应返回 invalid_input");
    }
    ActionResult acctLocked = (ActionResult) multiCash.invoke(
        null, db, 6106L, sharedAccount, "198.51.100.99",
        "Pkg_Multi", "ACCT-LOCKED-CODE", 1, now + 10);
    require(!acctLocked.accepted() && "rate_limited".equals(acctLocked.reason()),
        "同账号累计 5 次失败后切换新角色应触发账号级 rate_limited");
    require(ContractAndLuckyService.listCashItemInputs(db, 6106L).isEmpty(),
        "账号级限流拦截后不得落库");

    ActionResult unconsumedChar = (ActionResult) multiCash.invoke(
        null, db, 6106L, 6199L, "198.51.100.99",
        "Pkg_Multi", "ACCT-FREE-CODE", 1, now + 11);
    require(unconsumedChar.accepted(),
        "被其他维度拦截时不应消耗未锁定维度的配额");

    String sharedIp = "203.0.113.7";
    for (int i = 0; i < 5; i++) {
      String ipVariant = (i % 2 == 0) ? sharedIp : "  " + sharedIp + "  ";
      ActionResult res = (ActionResult) multiCash.invoke(
          null, db, 6211L + i, 6201L + i, ipVariant,
          "Pkg_Ip", "   ", 1, now + 20 + i);
      require(!res.accepted() && "invalid_input".equals(res.reason()),
          "同 IP 换账号第 " + (i + 1) + " 次失败应返回 invalid_input");
    }
    ActionResult ipLocked = (ActionResult) multiCash.invoke(
        null, db, 6216L, 6206L, sharedIp,
        "Pkg_Ip", "IP-LOCKED-CODE", 1, now + 30);
    require(!ipLocked.accepted() && "rate_limited".equals(ipLocked.reason()),
        "不同账号同 IP 累计 5 次失败应触发 IP 级 rate_limited");

    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        int idx = i;
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
            long cId = 6300L + (idx % 4);
            long aId = 6400L + ((idx + 1) % 3);
            String ip = "192.0.2." + (idx % 2);
            multiCash.invoke(null, db, cId, aId, ip,
                "Pkg_Conc", "   ", 1, now + 100 + idx);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyLockedStateEvictionProtectionAndFailClosed() throws Exception {
    Path floodDbPath = Files.createTempFile("l146-evict-protect-", ".db");
    try (Database floodDb = new Database(floodDbPath.toString())) {
      long now = BASE_NOW + 4000L;
      long lockedChar = 7001L;
      for (int i = 0; i < 5; i++) {
        ActionResult bad = ContractAndLuckyService.submitCashItemInput(
            floodDb, lockedChar, "Pkg_Evict", "   ", 1, now + i);
        require(!bad.accepted() && "invalid_input".equals(bad.reason()),
            "预置锁定角色失败计数应正常递增");
      }
      for (int i = 0; i < 4200; i++) {
        ActionResult flood = ContractAndLuckyService.submitCashItemInput(
            floodDb, 7100L + i, "Pkg_Evict", "   ", 1, now + 5);
        require(!flood.accepted() && "invalid_input".equals(flood.reason()),
            "灌入新角色未锁定请求应正常处理并仅淘汰未锁定项");
      }
      ActionResult stillLocked = ContractAndLuckyService.submitCashItemInput(
          floodDb, lockedChar, "Pkg_Evict", "EVICT-BYPASS-CODE", 1, now + 10);
      require(!stillLocked.accepted() && "rate_limited".equals(stillLocked.reason()),
          "灌入超过 4096 个新角色后，退避窗口内的锁定角色不得被驱逐");
      require(ContractAndLuckyService.listCashItemInputs(floodDb, lockedChar).isEmpty(),
          "被保护的锁定角色不得写入数据库");
    } finally {
      cleanupDbFiles(floodDbPath);
    }

    Path fullLockDbPath = Files.createTempFile("l146-full-lock-", ".db");
    try (Database fullLockDb = new Database(fullLockDbPath.toString())) {
      long now = BASE_NOW + 5000L;
      for (int i = 0; i < 4096; i++) {
        long cid = 8000L + i;
        for (int attempt = 0; attempt < 5; attempt++) {
          ActionResult bad = ContractAndLuckyService.submitCashItemInput(
              fullLockDb, cid, "Pkg_Full", "   ", 1, now + attempt);
          require(!bad.accepted() && "invalid_input".equals(bad.reason()),
              "填满 4096 锁定槽位时失败应返回 invalid_input");
        }
      }
      ActionResult overflow = ContractAndLuckyService.submitCashItemInput(
          fullLockDb, 99999L, "Pkg_Full", "OVERFLOW-NEW-CODE", 1, now + 10);
      require(!overflow.accepted() && "rate_limited".equals(overflow.reason()),
          "4096 槽位全为活跃锁定时，第 4097 个新角色应 fail-closed 返回 rate_limited");
      require(ContractAndLuckyService.listCashItemInputs(fullLockDb, 99999L).isEmpty(),
          "fail-closed 拒绝的新角色不得落库");
      ActionResult firstStillLocked = ContractAndLuckyService.submitCashItemInput(
          fullLockDb, 8000L, "Pkg_Full", "FIRST-STILL-LOCKED", 1, now + 10);
      require(!firstStillLocked.accepted() && "rate_limited".equals(firstStillLocked.reason()),
          "满容 fail-closed 后原有锁定槽位不得被驱逐");
    } finally {
      cleanupDbFiles(fullLockDbPath);
    }
  }

  private static void verifyUppercaseExpansionLengthGuard(Database db) throws Exception {
    String sixtyFourSharpS = "\u00DF".repeat(64);
    ActionResult expanded = ContractAndLuckyService.submitCashItemInput(
        db, 12501L, "Pkg_Case", sixtyFourSharpS, 1, BASE_NOW + 6000L);
    require(!expanded.accepted() && "invalid_input".equals(expanded.reason()),
        "64 个 ß 大写膨胀至 128 字符应返回 invalid_input");
    require(ContractAndLuckyService.listCashItemInputs(db, 12501L).isEmpty(),
        "大写膨胀超长码不得落库");

    Method eqMethod = Class.forName("org.jfzr.feature.PlayerSubmissionStore")
        .getDeclaredMethod("constantTimeCodeEquals", String.class, String.class);
    eqMethod.setAccessible(true);
    require(Boolean.FALSE.equals(eqMethod.invoke(null, sixtyFourSharpS, "S".repeat(128))),
        "constantTimeCodeEquals 对 64 个 ß 应返回 false");
    require(Boolean.FALSE.equals(eqMethod.invoke(null, sixtyFourSharpS, sixtyFourSharpS)),
        "constantTimeCodeEquals 对两个 64 个 ß 均应返回 false");

    String thirtyTwoSharpS = "\u00DF".repeat(32);
    ActionResult exact64 = ContractAndLuckyService.submitCashItemInput(
        db, 12502L, "Pkg_Case", thirtyTwoSharpS, 1, BASE_NOW + 6001L);
    require(exact64.accepted() && "recorded".equals(exact64.reason()),
        "32 个 ß 大写后恰为 64 个 S 应合法通过");
    var rows = ContractAndLuckyService.listCashItemInputs(db, 12502L);
    require(rows.size() == 1 && "S".repeat(64).equals(rows.get(0).inputCode()),
        "32 个 ß 落库后应规范化为 64 个 S");
  }

  private static void verifyCrossCharacterUniqueRedemptionAndLegacyDegradation(Database db)
      throws Exception {
    long now = BASE_NOW + 7000L;
    ActionResult charA = ContractAndLuckyService.submitCashItemInput(
        db, 13001L, "Pkg_Cross", "ONCE-SERIAL-1", 1, now);
    require(charA.accepted() && "recorded".equals(charA.reason()),
        "角色 A 首次兑换一次性码应返回 recorded");
    ActionResult charB = ContractAndLuckyService.submitCashItemInput(
        db, 13002L, "Pkg_Cross", "once-serial-1\u200B", 1, now + 1);
    require(!charB.accepted() && "duplicate_code".equals(charB.reason()),
        "角色 B 串行重复兑换同一码应返回 duplicate_code");
    require(countCodeRows(db, "ONCE-SERIAL-1") == 1,
        "全库 ONCE-SERIAL-1 应仅保留 1 条记录");

    String[] variants = {
        "ONCE-CONC-2026",
        "once-conc-2026",
        "ＯＮＣＥ-CONC-2026",
        "ONCE-CONC-2026\u200B",
        "  once-conc-2026  ",
        "\uFEFFOnce-Conc-2026\u200D",
        "ｏｎｃｅ－ｃｏｎｃ－２０２６",
        "Once-Conc-2026\u0007"
    };
    CountDownLatch ready = new CountDownLatch(CONCURRENT_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger recordedCount = new AtomicInteger();
    AtomicInteger duplicateCount = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        long cid = 13100L + i;
        String variant = variants[i % variants.length];
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
            ActionResult res = ContractAndLuckyService.submitCashItemInput(
                db, cid, "Pkg_Cross", variant, 1, now + 10);
            if (res.accepted() && "recorded".equals(res.reason())) {
              recordedCount.incrementAndGet();
            } else if (!res.accepted() && "duplicate_code".equals(res.reason())) {
              duplicateCount.incrementAndGet();
            } else {
              throw new AssertionError("意外返回: " + res);
            }
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        }));
      }
      ready.await();
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    require(recordedCount.get() == 1,
        "32 线程跨角色并发提交同一兑换码变体应仅 1 次成功，实际=" + recordedCount.get());
    require(duplicateCount.get() == CONCURRENT_THREADS - 1,
        "其余 31 次跨角色并发提交应全部返回 duplicate_code，实际=" + duplicateCount.get());
    require(countCodeRows(db, "ONCE-CONC-2026") == 1,
        "全库 ONCE-CONC-2026 应仅保留 1 条记录");

    Path legacyDbPath = Files.createTempFile("l146-legacy-dup-", ".db");
    try (Database legacyDb = new Database(legacyDbPath.toString())) {
      try (Connection conn = legacyDb.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE e2_cash_item_inputs ("
            + "input_id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, input_code TEXT NOT NULL,"
            + "quantity INTEGER NOT NULL CHECK(quantity > 0), status TEXT NOT NULL,"
            + "created_at INTEGER NOT NULL, UNIQUE(character_id, input_code))");
        st.execute("INSERT INTO e2_cash_item_inputs"
            + "(character_id,product_key,input_code,quantity,status,created_at)"
            + " VALUES(14001,'Pkg_Old','LEGACY-DUP-1',1,'RECORDED',1700000000)");
        st.execute("INSERT INTO e2_cash_item_inputs"
            + "(character_id,product_key,input_code,quantity,status,created_at)"
            + " VALUES(14002,'Pkg_Old','LEGACY-DUP-1',1,'RECORDED',1700000001)");
      }
      ActionResult replayLegacy = ContractAndLuckyService.submitCashItemInput(
          legacyDb, 14003L, "Pkg_Old", "legacy-dup-1", 1, now + 20);
      require(!replayLegacy.accepted() && "duplicate_code".equals(replayLegacy.reason()),
          "存在历史重复行的旧库应优雅降级并拦截历史重复码再兑");
      ActionResult freshFirst = ContractAndLuckyService.submitCashItemInput(
          legacyDb, 14003L, "Pkg_Old", "LEGACY-NEW-1", 1, now + 21);
      require(freshFirst.accepted() && "recorded".equals(freshFirst.reason()),
          "旧库降级模式下新兑换码首次兑换应成功");
      ActionResult freshSecond = ContractAndLuckyService.submitCashItemInput(
          legacyDb, 14004L, "Pkg_Old", "LEGACY-NEW-1", 1, now + 22);
      require(!freshSecond.accepted() && "duplicate_code".equals(freshSecond.reason()),
          "旧库降级模式下新兑换码跨角色重复兑换应被拦截");
      require(countCodeRows(legacyDb, "LEGACY-NEW-1") == 1,
          "旧库新兑换码应仅保留 1 条记录");
    } finally {
      cleanupDbFiles(legacyDbPath);
    }
  }

  private static int countCodeRows(Database db, String inputCode) throws SQLException {
    String sql = "SELECT COUNT(*) FROM e2_cash_item_inputs WHERE input_code=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, inputCode);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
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
