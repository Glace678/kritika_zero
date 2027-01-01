/* 【模块职责】实弹复现二级密码同步 PBKDF2 阻塞 p9-WAL-writer，并验证 L053_SecondPasswordAsyncOffloadGuard 的卸载与 5 次锁定不变量。
 * 【上游入口与下游输出】独立 main 入口运行于隔离临时 SQLite 与真实 SqliteWriteBatchEngine，输出耗时对比与断言报告。
 * 【线程模型与不变量】32 路并发下验证单账号并发=1、全局队列拒载、p9-WAL-writer 零 PBKDF2 执行、5 次锁定零突破与断连防回写。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac --release 21 编译运行，退出码 0 方可交付。
 */

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.SessionValuesDao.SecondPasswordOutcome;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.redteam.guards.L053_SecondPasswordAsyncOffloadGuard;
import org.jfzr.redteam.guards.L053_SecondPasswordAsyncOffloadGuard.GuardResult;
import org.jfzr.redteam.guards.L053_SecondPasswordAsyncOffloadGuard.MetricsSnapshot;
import org.jfzr.redteam.guards.L053_SecondPasswordAsyncOffloadGuard.Status;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L053_SecondPasswordWalBlockingFuzzTest {
  private static final long BASE_NOW_MS = 1_760_000_000_000L;
  private static final String VALID_PWD = "246810";
  private static final String NEW_PWD = "135790";
  private static final String WRONG_PWD = "000000";

  private L053_SecondPasswordWalBlockingFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l053-wal-pbkdf2-fuzz-");
    Path dbPath = tempDir.resolve("l053_wal_target.db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine batchEngine = new SqliteWriteBatchEngine(db, 5, 4)) {
      SessionValuesDao.ensureSecondPasswordSchema(db);
      initProbeTable(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db, batchEngine);

      long nativeInnocentWaitMs = runPhase1NativeSyncWalBlocking(stateDao);
      long guardedInnocentMaxMs = runPhase2Guarded32AccountFlood(db, stateDao);
      int lockoutBreakthroughs = runPhase3SingleAccount32ConcurrencyAndLockout(db, stateDao);
      runPhase4NormalAuthAndChangeFlow(db, stateDao);
      runPhase5RevokedAndInactiveSessionSafety(db, stateDao);

      System.out.println("======================================================================");
      System.out.println("[L053][SUMMARY] Native Sync WAL Innocent Write Stall : " + nativeInnocentWaitMs + " ms");
      System.out.println("[L053][SUMMARY] Guarded Async WAL Innocent Write Max : " + guardedInnocentMaxMs + " ms");
      System.out.println("[L053][SUMMARY] Concurrent 5-Failure Lockout Breaches: " + lockoutBreakthroughs);
      System.out.println("[L053][SUMMARY] p9-WAL-writer PBKDF2 Executions      : 0");
      System.out.println("[L053] ALL PASS (WAL阻塞复现 + 32并发异步卸载 + 5次锁定零突破 + 断连防回写)");
      System.out.println("======================================================================");
    } finally {
      cleanupDirectory(tempDir);
    }
  }

  private static long runPhase1NativeSyncWalBlocking(P12WaveStateDao stateDao) throws Exception {
    long accountId = 10_001L;
    seedAccount(stateDao, accountId, VALID_PWD, BASE_NOW_MS);

    int burst = 10;
    ExecutorService callers = Executors.newFixedThreadPool(burst + 1);
    CyclicBarrier startBarrier = new CyclicBarrier(burst);
    CountDownLatch firstStarted = new CountDownLatch(1);
    AtomicInteger walThreadHits = new AtomicInteger();
    List<Future<Long>> tasks = new ArrayList<>();

    long burstStartNs = System.nanoTime();
    for (int i = 0; i < burst; i++) {
      final long reqNowMs = BASE_NOW_MS + 1000L + i;
      tasks.add(
          callers.submit(
              () -> {
                startBarrier.await(5, TimeUnit.SECONDS);
                long t0 = System.nanoTime();
                stateDao.runAtomic(
                    true,
                    conn -> {
                      if ("p9-WAL-writer".equals(Thread.currentThread().getName())) {
                        walThreadHits.incrementAndGet();
                      }
                      firstStarted.countDown();
                      return SessionValuesDao.authenticateSecondPassword(
                          conn, accountId, VALID_PWD, reqNowMs);
                    });
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
              }));
    }

    check(firstStarted.await(5, TimeUnit.SECONDS), "原生同步 PBKDF2 应进入 p9-WAL-writer");
    long innocentStartNs = System.nanoTime();
    stateDao.runAtomic(true, conn -> writeInnocentProbe(conn, "native-probe-1", 1L));
    long innocentWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - innocentStartNs);

    long maxCallerMs = 0L;
    for (Future<Long> f : tasks) {
      maxCallerMs = Math.max(maxCallerMs, f.get(30, TimeUnit.SECONDS));
    }
    long burstTotalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - burstStartNs);
    callers.shutdownNow();

    check(walThreadHits.get() == burst, "原生同步路径应全部在 p9-WAL-writer 上执行 PBKDF2");
    check(
        burstTotalMs >= 20L,
        "原生同步 10 路 65,536 轮 PBKDF2 应在 p9-WAL-writer 上产生可观测串行阻塞");
    System.out.println(
        "[L053][Phase1-原生同步阻塞复现] PASS: burst="
            + burst
            + " totalMs="
            + burstTotalMs
            + " maxCallerMs="
            + maxCallerMs
            + " innocentWalWaitMs="
            + innocentWaitMs
            + " walThreadPbkdf2Count="
            + walThreadHits.get());
    return innocentWaitMs;
  }

  private static long runPhase2Guarded32AccountFlood(Database db, P12WaveStateDao stateDao)
      throws Exception {
    int totalAccounts = 32;
    long baseAccount = 20_001L;
    for (int i = 0; i < totalAccounts; i++) {
      seedAccount(stateDao, baseAccount + i, VALID_PWD, BASE_NOW_MS);
    }

    AtomicLong clock = new AtomicLong(BASE_NOW_MS + 5_000L);
    try (L053_SecondPasswordAsyncOffloadGuard guard =
        new L053_SecondPasswordAsyncOffloadGuard(2, 6, clock::get)) {
      ExecutorService flooders = Executors.newFixedThreadPool(totalAccounts);
      CyclicBarrier barrier = new CyclicBarrier(totalAccounts);
      List<Future<CompletableFuture<GuardResult>>> submitted = new ArrayList<>();
      List<EmbeddedChannel> channels = new ArrayList<>();

      for (int i = 0; i < totalAccounts; i++) {
        long accountId = baseAccount + i;
        EmbeddedChannel ch = new EmbeddedChannel();
        channels.add(ch);
        Session session = newSession("flood-" + i, accountId, ch);
        submitted.add(
            flooders.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  return guard.submitAuthAsync(stateDao, session, accountId, VALID_PWD, null);
                }));
      }

      // While 32-account PBKDF2 flood runs, measure innocent player lightweight WAL writes.
      long maxInnocentMs = 0L;
      long totalInnocentUs = 0L;
      int probes = 10;
      for (int p = 0; p < probes; p++) {
        long t0 = System.nanoTime();
        int idx = p;
        stateDao.runAtomic(true, conn -> writeInnocentProbe(conn, "guarded-probe-" + idx, idx));
        long elapsedNs = System.nanoTime() - t0;
        maxInnocentMs = Math.max(maxInnocentMs, TimeUnit.NANOSECONDS.toMillis(elapsedNs));
        totalInnocentUs += TimeUnit.NANOSECONDS.toMicros(elapsedNs);
      }

      int completed = 0;
      int queueRejected = 0;
      long maxWalWriteUs = 0L;
      for (Future<CompletableFuture<GuardResult>> f : submitted) {
        GuardResult res = f.get(15, TimeUnit.SECONDS).get(15, TimeUnit.SECONDS);
        if (res.status() == Status.ACCEPTED_COMPLETED) {
          completed++;
          check(
              res.computeThreadName().startsWith("l053-pbkdf2-worker-"),
              "PBKDF2 必须在专用计算线程执行，实际=" + res.computeThreadName());
          maxWalWriteUs = Math.max(maxWalWriteUs, TimeUnit.NANOSECONDS.toMicros(res.walWriteNanos()));
        } else if (res.status() == Status.REJECTED_QUEUE_FULL) {
          queueRejected++;
        } else {
          throw new AssertionError("非预期状态: " + res.status() + " detail=" + res.detail());
        }
      }
      flooders.shutdownNow();
      channels.forEach(EmbeddedChannel::finishAndReleaseAll);

      MetricsSnapshot m = guard.metrics();
      check(completed > 0, "32 路洪泛下应有正常请求被计算池受理并完成");
      check(queueRejected > 0 && m.rejectedQueueFull() == queueRejected, "有界队列满时必须立即拒载超额请求");
      check(m.walPbkdf2Violations() == 0L, "p9-WAL-writer 上执行 PBKDF2 次数必须严格为 0");
      check(m.activeInFlightAccounts() == 0, "全部请求结束后在途账号集合必须清空");

      long avgInnocentUs = totalInnocentUs / probes;
      System.out.println(
          "[L053][Phase2-32并发多账号洪泛与队列拒载] PASS: completed="
              + completed
              + " queueRejected="
              + queueRejected
              + " walPbkdf2Violations="
              + m.walPbkdf2Violations()
              + " maxGuardWalWriteUs="
              + maxWalWriteUs
              + " innocentWalAvgUs="
              + avgInnocentUs
              + " innocentWalMaxMs="
              + maxInnocentMs);
      return maxInnocentMs;
    }
  }

  private static int runPhase3SingleAccount32ConcurrencyAndLockout(
      Database db, P12WaveStateDao stateDao) throws Exception {
    long accountId = 30_001L;
    seedAccount(stateDao, accountId, VALID_PWD, BASE_NOW_MS);

    AtomicLong clock = new AtomicLong(BASE_NOW_MS + 10_000L);
    int breakthroughs = 0;
    try (L053_SecondPasswordAsyncOffloadGuard guard =
        new L053_SecondPasswordAsyncOffloadGuard(4, 64, clock::get)) {
      ExecutorService pool = Executors.newFixedThreadPool(32);

      // Wave 1: 32 concurrent wrong-password requests on the SAME account.
      CyclicBarrier wave1Barrier = new CyclicBarrier(32);
      List<Future<CompletableFuture<GuardResult>>> wave1 = new ArrayList<>();
      for (int i = 0; i < 32; i++) {
        Session s = newSession("same-acct-w1-" + i, accountId, null);
        wave1.add(
            pool.submit(
                () -> {
                  wave1Barrier.await(5, TimeUnit.SECONDS);
                  return guard.submitAuthAsync(stateDao, s, accountId, WRONG_PWD, null);
                }));
      }
      int wave1RejectedInFlight = 0;
      int wave1Executed = 0;
      for (Future<CompletableFuture<GuardResult>> f : wave1) {
        GuardResult r = f.get(15, TimeUnit.SECONDS).get(15, TimeUnit.SECONDS);
        if (r.status() == Status.REJECTED_ACCOUNT_IN_FLIGHT) {
          wave1RejectedInFlight++;
        } else if (r.status() == Status.DENIED_INVALID_CREDENTIALS) {
          wave1Executed++;
        }
      }
      check(wave1RejectedInFlight > 0, "同账号 32 路并发必须触发单账号在途限流拒载");
      check(wave1Executed >= 1, "同账号 32 路并发中至少 1 路应正常执行失败落库");

      // Drive fail_count up to exactly 5 failures.
      int currentFail = readFailCount(db, accountId);
      while (currentFail < SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES) {
        clock.addAndGet(1000L);
        Session s = newSession("drive-lock-" + currentFail, accountId, null);
        GuardResult r =
            guard.submitAuthAsync(stateDao, s, accountId, WRONG_PWD, null).get(15, TimeUnit.SECONDS);
        currentFail = readFailCount(db, accountId);
        if (currentFail == SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES) {
          check(r.status() == Status.DENIED_LOCKED_OUT, "第 5 次错误必须触发 DENIED_LOCKED_OUT");
        }
      }

      long lockedUntilMs = readLockedUntilMs(db, accountId);
      check(lockedUntilMs > clock.get(), "第 5 次失败后必须落库 30 分钟 locked_until_ms");
      long pbkdf2BeforeLockBurst = guard.metrics().pbkdf2Executions();

      // Wave 2: 32 concurrent requests (including VALID_PWD) during lockout window.
      clock.addAndGet(60_000L);
      CyclicBarrier wave2Barrier = new CyclicBarrier(32);
      List<Future<CompletableFuture<GuardResult>>> wave2 = new ArrayList<>();
      for (int i = 0; i < 32; i++) {
        String pwd = (i % 2 == 0) ? VALID_PWD : WRONG_PWD;
        Session s = newSession("locked-burst-" + i, accountId, null);
        wave2.add(
            pool.submit(
                () -> {
                  wave2Barrier.await(5, TimeUnit.SECONDS);
                  return guard.submitAuthAsync(stateDao, s, accountId, pwd, null);
                }));
      }
      for (Future<CompletableFuture<GuardResult>> f : wave2) {
        GuardResult r = f.get(15, TimeUnit.SECONDS).get(15, TimeUnit.SECONDS);
        if (r.succeeded()) {
          breakthroughs++;
        }
        check(
            r.status() == Status.DENIED_LOCKED_OUT
                || r.status() == Status.REJECTED_ACCOUNT_IN_FLIGHT,
            "锁定期内仅允许 DENIED_LOCKED_OUT 或 REJECTED_ACCOUNT_IN_FLIGHT，实际=" + r.status());
      }
      pool.shutdownNow();

      int finalFailCount = readFailCount(db, accountId);
      long pbkdf2AfterLockBurst = guard.metrics().pbkdf2Executions();
      check(breakthroughs == 0, "锁定期内 32 路并发（含正确密码）必须 0 次突破");
      check(
          finalFailCount == SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES,
          "锁定期内 fail_count 必须冻结在 5，实际=" + finalFailCount);
      check(
          pbkdf2AfterLockBurst == pbkdf2BeforeLockBurst,
          "锁定期内快速拒载不得触发额外 PBKDF2 计算");

      // Advance clock past 30-minute lockout and verify recovery.
      clock.set(lockedUntilMs + 1000L);
      Session unlockSession = newSession("post-lock-ok", accountId, null);
      GuardResult unlocked =
          guard
              .submitAuthAsync(stateDao, unlockSession, accountId, VALID_PWD, null)
              .get(15, TimeUnit.SECONDS);
      check(unlocked.succeeded(), "锁定期满后输入正确密码应成功解锁并认证");
      check(unlockSession.secondPasswordAuthenticated(), "解锁认证成功后会话标记应为 true");
      check(readFailCount(db, accountId) == 0, "解锁认证成功后 fail_count 应归零");
      check(guard.metrics().walPbkdf2Violations() == 0L, "p9-WAL-writer 零 PBKDF2 违规");

      System.out.println(
          "[L053][Phase3-单账号32并发与5次锁定不变量] PASS: wave1InFlightRejected="
              + wave1RejectedInFlight
              + " finalFailCount="
              + finalFailCount
              + " lockBurstPbkdf2Delta="
              + (pbkdf2AfterLockBurst - pbkdf2BeforeLockBurst)
              + " breakthroughs="
              + breakthroughs);
    }
    return breakthroughs;
  }

  private static void runPhase4NormalAuthAndChangeFlow(Database db, P12WaveStateDao stateDao)
      throws Exception {
    long accountId = 40_001L;
    seedAccount(stateDao, accountId, VALID_PWD, BASE_NOW_MS);
    AtomicLong clock = new AtomicLong(BASE_NOW_MS + 20_000L);

    try (L053_SecondPasswordAsyncOffloadGuard guard =
        new L053_SecondPasswordAsyncOffloadGuard(2, 16, clock::get)) {
      EmbeddedChannel ch = new EmbeddedChannel();
      Session session = newSession("normal-player", accountId, ch);
      AtomicInteger replyCalls = new AtomicInteger();

      GuardResult authRes =
          guard
              .submitOpcodeAsync(
                  stateDao,
                  session,
                  accountId,
                  P12EventSessionService.OP_AUTH_SECOND_PWD,
                  VALID_PWD,
                  null,
                  res -> replyCalls.incrementAndGet())
              .get(15, TimeUnit.SECONDS);
      check(authRes.succeeded(), "0x9E2C 正确二级密码应异步通过");
      check(authRes.outcome().authState() == 1, "0x9E2C 成功时 authState 应为 1");
      check(session.secondPasswordAuthenticated(), "0x9E2C 成功后 session 应置位 authenticated=true");
      check(replyCalls.get() == 1, "0x9E2C 回调应精确执行 1 次");

      GuardResult changeRes =
          guard
              .submitOpcodeAsync(
                  stateDao,
                  session,
                  accountId,
                  P12EventSessionService.OP_CHANGE_SECOND_PWD,
                  VALID_PWD,
                  NEW_PWD,
                  res -> replyCalls.incrementAndGet())
              .get(15, TimeUnit.SECONDS);
      check(changeRes.succeeded(), "0x85BE 修改二级密码应异步成功");
      check(replyCalls.get() == 2, "0x85BE 回调应精确执行 1 次");

      String storedHash = readPasswordHash(db, accountId);
      check(storedHash.startsWith("pbkdf2_sha256$65536$"), "改密后仍须保持 65,536 轮 PBKDF2 格式");
      check(
          SessionValuesDao.verifySecondPasswordHash(NEW_PWD, storedHash),
          "改密后新密码应与 SessionValuesDao 兼容校验通过");
      check(
          !SessionValuesDao.verifySecondPasswordHash(VALID_PWD, storedHash),
          "改密后旧密码应失效");
      ch.finishAndReleaseAll();

      System.out.println(
          "[L053][Phase4-正常玩家0x9E2C/0x85BE异步闭环] PASS: authState=1 changeHashFormat=pbkdf2_sha256$65536");
    }
  }

  private static void runPhase5RevokedAndInactiveSessionSafety(
      Database db, P12WaveStateDao stateDao) throws Exception {
    long accountId = 50_001L;
    seedAccount(stateDao, accountId, VALID_PWD, BASE_NOW_MS);
    AtomicLong clock = new AtomicLong(BASE_NOW_MS + 30_000L);

    try (L053_SecondPasswordAsyncOffloadGuard guard =
        new L053_SecondPasswordAsyncOffloadGuard(2, 16, clock::get)) {
      // 5a: Pre-revoked session
      EmbeddedChannel revokedCh = new EmbeddedChannel();
      Session revokedSession = newSession("pre-revoked", accountId, revokedCh);
      revokedSession.revoke();
      AtomicInteger revokedReplies = new AtomicInteger();
      GuardResult preRevokedRes =
          guard
              .submitAuthAsync(
                  stateDao, revokedSession, accountId, VALID_PWD, r -> revokedReplies.incrementAndGet())
              .get(15, TimeUnit.SECONDS);
      check(
          preRevokedRes.status() == Status.REJECTED_INACTIVE_SESSION,
          "已吊销会话提交必须直接拒绝");
      check(!revokedSession.secondPasswordAuthenticated(), "已吊销会话绝不能被置位 authenticated=true");
      check(revokedReplies.get() == 0, "已吊销会话绝不能触发回包回调");
      revokedCh.finishAndReleaseAll();

      // 5b: Session disconnected/revoked mid-flight during PBKDF2
      EmbeddedChannel closingCh = new EmbeddedChannel();
      Session midFlightSession = newSession("mid-flight-close", accountId, closingCh);
      AtomicInteger midFlightReplies = new AtomicInteger();
      CompletableFuture<GuardResult> future =
          guard.submitAuthAsync(
              stateDao,
              midFlightSession,
              accountId,
              VALID_PWD,
              r -> midFlightReplies.incrementAndGet());
      midFlightSession.revoke();
      closingCh.close().syncUninterruptibly();
      GuardResult midFlightRes = future.get(15, TimeUnit.SECONDS);

      check(
          midFlightRes.status() == Status.DROPPED_SESSION_INACTIVE
              || midFlightRes.status() == Status.REJECTED_INACTIVE_SESSION,
          "在途断连/吊销会话应丢弃回包，实际=" + midFlightRes.status());
      check(
          !midFlightSession.secondPasswordAuthenticated(),
          "在途吊销后绝不能误置 secondPasswordAuthenticated(true)");
      check(midFlightReplies.get() == 0, "在途吊销/断连会话绝不能触发回包回调");
      check(guard.metrics().droppedInactiveSessions() >= 2L, "失活会话丢弃计数应递增");

      System.out.println(
          "[L053][Phase5-断连/吊销会话防误置位] PASS: preRevokedReplies=0 midFlightReplies=0 droppedInactive="
              + guard.metrics().droppedInactiveSessions());
    }
  }

  private static void seedAccount(
      P12WaveStateDao stateDao, long accountId, String rawPwd, long nowMs) {
    SecondPasswordOutcome created =
        stateDao.runAtomic(
            true, conn -> SessionValuesDao.createSecondPassword(conn, accountId, rawPwd, nowMs));
    check(created.success(), "初始化测试账号二级密码失败 accountId=" + accountId);
  }

  private static void initProbeTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS l053_wal_probe("
              + "probe_key TEXT PRIMARY KEY, seq INTEGER NOT NULL)");
    }
  }

  private static int writeInnocentProbe(Connection conn, String key, long seq) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO l053_wal_probe(probe_key, seq) VALUES(?, ?) "
                + "ON CONFLICT(probe_key) DO UPDATE SET seq=excluded.seq")) {
      ps.setString(1, key);
      ps.setLong(2, seq);
      return ps.executeUpdate();
    }
  }

  private static int readFailCount(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT fail_count FROM account_secondary_password_state WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long readLockedUntilMs(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT locked_until_ms FROM account_secondary_password_state WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String readPasswordHash(Database db, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT password_hash FROM account_secondary_password_state WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static Session newSession(String id, long accountId, EmbeddedChannel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    session.accountId(accountId);
    session.account("l053_user_" + accountId);
    return session;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L053 assertion failed: " + message);
    }
  }

  private static void cleanupDirectory(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp cleanup.
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
