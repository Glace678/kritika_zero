/* 【模块职责】提供二级密码三阶段异步 PBKDF2 卸载与单账号/全局有界队列守卫胶囊（L053）。
 * 【上游入口与下游输出】供 P12EventSessionService 1 行接入；只读查库、异步算哈希、轻量原子写回并切回 EventLoop 回包。
 * 【线程模型与不变量】单账号在途并发严格=1，全局有界队列满立即拒载；p9-WAL-writer 零 PBKDF2 计算，断连/吊销会话绝不置位或回包。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 L053_SecondPasswordWalBlockingFuzzTest 验证。
 */

package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.SessionValuesDao.SecondPasswordOutcome;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L053_SecondPasswordAsyncOffloadGuard implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L053_SecondPasswordAsyncOffloadGuard.class);
  private static final String WAL_WRITER_THREAD = "p9-WAL-writer";
  private static final int DEFAULT_WORKERS = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
  private static final int DEFAULT_QUEUE_CAPACITY = 64;
  private static final long MAX_RESET_EPOCH_MS =
      LocalDateTime.of(9999, 12, 31, 23, 59, 59).toInstant(ZoneOffset.UTC).toEpochMilli();
  private static final String SQL_SELECT_STATE =
      "SELECT is_configured,password_hash,fail_count,locked_until_ms,reset_effective_at_ms "
          + "FROM account_secondary_password_state WHERE account_id=?";
  private static final String SQL_UPSERT_CREATE =
      "INSERT INTO account_secondary_password_state(account_id,is_configured,password_hash,"
          + "fail_count,locked_until_ms,reset_requested_at_ms,reset_effective_at_ms,updated_at) "
          + "VALUES(?,1,?,0,0,0,0,CURRENT_TIMESTAMP) ON CONFLICT(account_id) DO UPDATE SET "
          + "is_configured=1,password_hash=excluded.password_hash,fail_count=0,locked_until_ms=0,"
          + "reset_requested_at_ms=0,reset_effective_at_ms=0,updated_at=CURRENT_TIMESTAMP";
  private static final String SQL_UPDATE_FAIL =
      "UPDATE account_secondary_password_state SET fail_count=?,locked_until_ms=?,"
          + "updated_at=CURRENT_TIMESTAMP WHERE account_id=?";
  private static final String SQL_UPDATE_CHANGE =
      "UPDATE account_secondary_password_state SET password_hash=?,fail_count=0,locked_until_ms=0,"
          + "reset_requested_at_ms=0,reset_effective_at_ms=0,updated_at=CURRENT_TIMESTAMP WHERE account_id=?";
  private static final String SQL_CLEAR_DELETE =
      "UPDATE account_secondary_password_state SET is_configured=0,password_hash='',fail_count=0,"
          + "locked_until_ms=0,reset_requested_at_ms=0,reset_effective_at_ms=0,updated_at=CURRENT_TIMESTAMP "
          + "WHERE account_id=?";

  private static volatile L053_SecondPasswordAsyncOffloadGuard sharedInstance;

  public enum Operation { AUTH, CHANGE, CREATE, DELETE }

  public enum Status {
    ACCEPTED_COMPLETED, DENIED_LOCKED_OUT, DENIED_INVALID_CREDENTIALS, DENIED_NOT_CONFIGURED,
    REJECTED_INVALID_INPUT, REJECTED_INACTIVE_SESSION, REJECTED_ACCOUNT_IN_FLIGHT,
    REJECTED_QUEUE_FULL, DROPPED_SESSION_INACTIVE, FAILED_INTERNAL
  }

  public record GuardResult(
      Status status, SecondPasswordOutcome outcome, String computeThreadName, long walWriteNanos, String detail) {
    public boolean succeeded() {
      return status == Status.ACCEPTED_COMPLETED && outcome != null && outcome.success();
    }
  }

  public record MetricsSnapshot(
      long pbkdf2Executions, long walPbkdf2Violations, long walWriteExecutions,
      long rejectedInFlight, long rejectedQueueFull, long droppedInactiveSessions, int activeInFlightAccounts) {}

  private record SnapshotRow(
      boolean configured, String passwordHash, int failCount, long lockedUntilMs, long resetEffectiveAtMs) {}

  private record ComputeOutcome(boolean matched, String newHash, String computeThreadName) {}

  private final ThreadPoolExecutor computePool;
  private final LongSupplier clockMs;
  private final Set<Long> inFlightAccounts = ConcurrentHashMap.newKeySet();
  private final LongAdder pbkdf2Executions = new LongAdder();
  private final LongAdder walPbkdf2Violations = new LongAdder();
  private final LongAdder walWriteExecutions = new LongAdder();
  private final LongAdder rejectedInFlight = new LongAdder();
  private final LongAdder rejectedQueueFull = new LongAdder();
  private final LongAdder droppedInactiveSessions = new LongAdder();

  public L053_SecondPasswordAsyncOffloadGuard() {
    this(DEFAULT_WORKERS, DEFAULT_QUEUE_CAPACITY, System::currentTimeMillis);
  }

  public L053_SecondPasswordAsyncOffloadGuard(int workerThreads, int maxQueueCapacity, LongSupplier clockMs) {
    if (workerThreads < 1 || maxQueueCapacity < 1) {
      throw new IllegalArgumentException("workerThreads and maxQueueCapacity must be >= 1");
    }
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.computePool = createComputePool(workerThreads, maxQueueCapacity);
  }

  public static L053_SecondPasswordAsyncOffloadGuard shared() {
    L053_SecondPasswordAsyncOffloadGuard current = sharedInstance;
    if (current != null) {
      return current;
    }
    synchronized (L053_SecondPasswordAsyncOffloadGuard.class) {
      if (sharedInstance == null) {
        sharedInstance = new L053_SecondPasswordAsyncOffloadGuard();
      }
      return sharedInstance;
    }
  }

  public CompletableFuture<GuardResult> submitAuthAsync(
      P12WaveStateDao stateDao, Session session, long accountId, String rawPassword, Consumer<GuardResult> reply) {
    return submitAsync(stateDao, session, accountId, Operation.AUTH, rawPassword, null, reply);
  }

  public CompletableFuture<GuardResult> submitChangeAsync(
      P12WaveStateDao stateDao, Session session, long accountId, String oldPwd, String newPwd, Consumer<GuardResult> reply) {
    return submitAsync(stateDao, session, accountId, Operation.CHANGE, oldPwd, newPwd, reply);
  }

  public CompletableFuture<GuardResult> submitOpcodeAsync(
      P12WaveStateDao stateDao, Session session, long accountId, int opcode,
      String firstPwd, String secondPwd, Consumer<GuardResult> reply) {
    Operation op = mapOpcode(opcode);
    if (op == null) {
      return rejectNow(Status.REJECTED_INVALID_INPUT, "unsupported opcode: " + opcode, reply, session);
    }
    return submitAsync(stateDao, session, accountId, op, firstPwd, secondPwd, reply);
  }

  public CompletableFuture<GuardResult> submitAsync(
      P12WaveStateDao stateDao, Session session, long accountId, Operation operation,
      String primaryPassword, String newPassword, Consumer<GuardResult> reply) {
    if (stateDao == null || operation == null || accountId <= 0L) {
      return rejectNow(Status.REJECTED_INVALID_INPUT, "invalid input", reply, session);
    }
    if (!isSessionActive(session)) {
      droppedInactiveSessions.increment();
      return CompletableFuture.completedFuture(
          result(Status.REJECTED_INACTIVE_SESSION, failedOutcome(0), "", "session inactive"));
    }
    if (!inFlightAccounts.add(accountId)) {
      rejectedInFlight.increment();
      return rejectNow(Status.REJECTED_ACCOUNT_IN_FLIGHT, "account already in flight", reply, session);
    }
    CompletableFuture<GuardResult> future = new CompletableFuture<>();
    try {
      computePool.execute(() ->
          executePipeline(stateDao, session, accountId, operation, primaryPassword, newPassword, reply, future));
    } catch (RejectedExecutionException full) {
      inFlightAccounts.remove(accountId);
      rejectedQueueFull.increment();
      dispatchOnEventLoop(session, operation,
          result(Status.REJECTED_QUEUE_FULL, failedOutcome(0), "", "PBKDF2 queue full"), reply, future, false);
    }
    return future;
  }

  public MetricsSnapshot metrics() {
    return new MetricsSnapshot(
        pbkdf2Executions.sum(), walPbkdf2Violations.sum(), walWriteExecutions.sum(),
        rejectedInFlight.sum(), rejectedQueueFull.sum(), droppedInactiveSessions.sum(), inFlightAccounts.size());
  }

  @Override
  public void close() {
    computePool.shutdownNow();
  }

  private void executePipeline(
      P12WaveStateDao stateDao, Session session, long accountId, Operation op,
      String primaryPwd, String newPwd, Consumer<GuardResult> reply, CompletableFuture<GuardResult> future) {
    try {
      GuardResult res = runStages(stateDao, session, accountId, op, primaryPwd, newPwd);
      dispatchOnEventLoop(session, op, res, reply, future, true);
    } catch (RuntimeException failure) {
      log.warn("[L053-AsyncPbkdf2] pipeline error accountId={} op={}", accountId, op, failure);
      GuardResult err = result(Status.FAILED_INTERNAL, failedOutcome(0), Thread.currentThread().getName(), failure.getMessage());
      dispatchOnEventLoop(session, op, err, reply, future, false);
    } finally {
      inFlightAccounts.remove(accountId);
    }
  }

  private GuardResult runStages(
      P12WaveStateDao stateDao, Session session, long accountId, Operation op, String primaryPwd, String newPwd) {
    long readNowMs = clockMs.getAsLong();
    SnapshotRow snapshot = stateDao.runRead(conn -> loadSnapshot(conn, accountId));
    GuardResult fastReject = evaluateStage1FastReject(snapshot, op, primaryPwd, newPwd, readNowMs);
    if (fastReject != null) {
      return fastReject;
    }
    ComputeOutcome computed = executeStage2Pbkdf2(op, snapshot, primaryPwd, newPwd);
    if (computed.matched() && !isSessionActive(session)) {
      droppedInactiveSessions.increment();
      return result(Status.DROPPED_SESSION_INACTIVE,
          failedOutcome(snapshot == null ? 0 : snapshot.failCount()), computed.computeThreadName(), "session inactive");
    }
    return executeStage3AtomicCommit(stateDao, accountId, op, snapshot, computed);
  }

  private GuardResult evaluateStage1FastReject(
      SnapshotRow snapshot, Operation op, String primaryPwd, String newPwd, long nowMs) {
    if (op == Operation.CREATE) {
      if (primaryPwd == null || primaryPwd.isEmpty()) {
        return result(Status.REJECTED_INVALID_INPUT, failedOutcome(0), "", "empty password");
      }
      if (snapshot != null && snapshot.configured() && !snapshot.passwordHash().isEmpty()) {
        return result(Status.DENIED_INVALID_CREDENTIALS,
            configuredFailure(snapshot.failCount(), snapshot.resetEffectiveAtMs()), "", "already configured");
      }
      return null;
    }
    if (snapshot == null || !snapshot.configured() || snapshot.passwordHash().isEmpty()) {
      return result(Status.DENIED_NOT_CONFIGURED, failedOutcome(0), "", "not configured");
    }
    if (snapshot.lockedUntilMs() > nowMs) {
      return result(Status.DENIED_LOCKED_OUT,
          configuredFailure(snapshot.failCount(), snapshot.resetEffectiveAtMs()), "", "account locked");
    }
    if (op == Operation.CHANGE && (newPwd == null || newPwd.isEmpty())) {
      int baseFail = (snapshot.lockedUntilMs() > 0L && snapshot.lockedUntilMs() <= nowMs) ? 0 : snapshot.failCount();
      return result(Status.REJECTED_INVALID_INPUT,
          configuredFailure(baseFail, snapshot.resetEffectiveAtMs()), "", "empty new password");
    }
    return null;
  }

  private ComputeOutcome executeStage2Pbkdf2(
      Operation op, SnapshotRow snapshot, String primaryPwd, String newPwd) {
    String threadName = Thread.currentThread().getName();
    if (WAL_WRITER_THREAD.equals(threadName)) {
      walPbkdf2Violations.increment();
    }
    pbkdf2Executions.increment();
    if (op == Operation.CREATE) {
      return new ComputeOutcome(true, SessionValuesDao.hashSecondPassword(primaryPwd), threadName);
    }
    boolean matched = SessionValuesDao.verifySecondPasswordHash(primaryPwd, snapshot.passwordHash());
    String nextHash = null;
    if (matched && op == Operation.CHANGE) {
      pbkdf2Executions.increment();
      nextHash = SessionValuesDao.hashSecondPassword(newPwd);
    }
    return new ComputeOutcome(matched, nextHash, threadName);
  }

  private GuardResult executeStage3AtomicCommit(
      P12WaveStateDao stateDao, long accountId, Operation op, SnapshotRow initial, ComputeOutcome computed) {
    long startNanos = System.nanoTime();
    walWriteExecutions.increment();
    GuardResult committed =
        stateDao.runAtomic(true, conn -> commitLightweightState(conn, accountId, op, initial, computed));
    long elapsedNanos = Math.max(0L, System.nanoTime() - startNanos);
    return new GuardResult(
        committed.status(), committed.outcome(), computed.computeThreadName(), elapsedNanos, committed.detail());
  }

  private GuardResult commitLightweightState(
      Connection conn, long accountId, Operation op, SnapshotRow initial, ComputeOutcome computed) throws SQLException {
    long commitNowMs = clockMs.getAsLong();
    SnapshotRow current = loadSnapshot(conn, accountId);
    if (op == Operation.CREATE) {
      return commitCreate(conn, accountId, current, computed);
    }
    if (current == null || !current.configured() || current.passwordHash().isEmpty()) {
      return result(Status.DENIED_NOT_CONFIGURED, failedOutcome(0), computed.computeThreadName(), "not configured");
    }
    if (current.lockedUntilMs() > commitNowMs) {
      return result(Status.DENIED_LOCKED_OUT,
          configuredFailure(current.failCount(), current.resetEffectiveAtMs()), computed.computeThreadName(), "locked");
    }
    if (!current.passwordHash().equals(initial.passwordHash())) {
      return result(Status.DENIED_INVALID_CREDENTIALS,
          configuredFailure(current.failCount(), current.resetEffectiveAtMs()), computed.computeThreadName(), "hash changed");
    }
    return computed.matched()
        ? commitMatched(conn, accountId, op, computed, toAppleMicros(current.resetEffectiveAtMs()))
        : commitFailure(conn, accountId, current, commitNowMs, computed.computeThreadName());
  }

  private GuardResult commitCreate(
      Connection conn, long accountId, SnapshotRow current, ComputeOutcome computed) throws SQLException {
    if (current != null && current.configured() && !current.passwordHash().isEmpty()) {
      return result(Status.DENIED_INVALID_CREDENTIALS,
          configuredFailure(current.failCount(), current.resetEffectiveAtMs()), computed.computeThreadName(), "exists");
    }
    try (PreparedStatement upsert = conn.prepareStatement(SQL_UPSERT_CREATE)) {
      upsert.setLong(1, accountId);
      upsert.setString(2, computed.newHash());
      upsert.executeUpdate();
    }
    return result(Status.ACCEPTED_COMPLETED,
        new SecondPasswordOutcome(true, 0, 0, 0, SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L),
        computed.computeThreadName(), "created");
  }

  private GuardResult commitMatched(
      Connection conn, long accountId, Operation op, ComputeOutcome computed, long resetMicros) throws SQLException {
    if (op == Operation.AUTH) {
      updateFailState(conn, accountId, 0, 0L);
      return result(Status.ACCEPTED_COMPLETED,
          new SecondPasswordOutcome(true, 0, 0, 1, SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED, resetMicros),
          computed.computeThreadName(), "authenticated");
    }
    String sql = op == Operation.CHANGE ? SQL_UPDATE_CHANGE : SQL_CLEAR_DELETE;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      if (op == Operation.CHANGE) {
        stmt.setString(1, computed.newHash());
        stmt.setLong(2, accountId);
      } else {
        stmt.setLong(1, accountId);
      }
      stmt.executeUpdate();
    }
    return result(Status.ACCEPTED_COMPLETED,
        new SecondPasswordOutcome(true, 0, 0, 0, SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED, 0L),
        computed.computeThreadName(), op == Operation.CHANGE ? "changed" : "deleted");
  }

  private GuardResult commitFailure(
      Connection conn, long accountId, SnapshotRow current, long commitNowMs, String threadName) throws SQLException {
    int baseFail = (current.lockedUntilMs() > 0L && current.lockedUntilMs() <= commitNowMs) ? 0 : current.failCount();
    int nextFail = baseFail + 1;
    long lockoutMs = lockoutMillis();
    long nextLock = 0L;
    if (nextFail >= SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES) {
      nextLock = commitNowMs > Long.MAX_VALUE - lockoutMs ? Long.MAX_VALUE : commitNowMs + lockoutMs;
    }
    updateFailState(conn, accountId, nextFail, nextLock);
    Status status = nextLock > 0L ? Status.DENIED_LOCKED_OUT : Status.DENIED_INVALID_CREDENTIALS;
    return result(status, configuredFailure(nextFail, current.resetEffectiveAtMs()),
        threadName, nextLock > 0L ? "lockout triggered" : "wrong password");
  }

  private void dispatchOnEventLoop(
      Session session, Operation op, GuardResult res,
      Consumer<GuardResult> reply, CompletableFuture<GuardResult> future, boolean applyFlags) {
    Runnable task = () -> {
      if (!isSessionActive(session)) {
        droppedInactiveSessions.increment();
        GuardResult out = applyFlags && res.status() != Status.DROPPED_SESSION_INACTIVE
            ? new GuardResult(Status.DROPPED_SESSION_INACTIVE, res.outcome(),
                res.computeThreadName(), res.walWriteNanos(), "session inactive before reply")
            : res;
        future.complete(out);
        return;
      }
      if (applyFlags) {
        applySessionFlags(session, op, res);
      }
      if (reply != null) {
        reply.accept(res);
      }
      future.complete(res);
    };
    Channel channel = session == null ? null : session.channel();
    EventLoop loop = channel == null ? null : channel.eventLoop();
    if (loop != null && !loop.inEventLoop()) {
      try {
        loop.execute(task);
      } catch (RejectedExecutionException closedLoop) {
        droppedInactiveSessions.increment();
        future.complete(new GuardResult(Status.DROPPED_SESSION_INACTIVE,
            res.outcome(), res.computeThreadName(), res.walWriteNanos(), "EventLoop closed"));
      }
      return;
    }
    task.run();
  }

  private static void applySessionFlags(Session session, Operation op, GuardResult res) {
    if (!res.succeeded()) {
      return;
    }
    switch (op) {
      case CREATE -> { session.secondPasswordRequired(true); session.secondPasswordAuthenticated(false); }
      case AUTH, CHANGE -> { session.secondPasswordRequired(true); session.secondPasswordAuthenticated(true); }
      case DELETE -> { session.secondPasswordRequired(false); session.secondPasswordAuthenticated(false); }
    }
  }

  public static boolean isSessionActive(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    Channel channel = session.channel();
    return channel == null || channel.isActive();
  }

  private CompletableFuture<GuardResult> rejectNow(
      Status status, String detail, Consumer<GuardResult> reply, Session session) {
    CompletableFuture<GuardResult> future = new CompletableFuture<>();
    dispatchOnEventLoop(session, Operation.AUTH, result(status, failedOutcome(0), "", detail), reply, future, false);
    return future;
  }

  private static SnapshotRow loadSnapshot(Connection conn, long accountId) throws SQLException {
    try (PreparedStatement query = conn.prepareStatement(SQL_SELECT_STATE)) {
      query.setLong(1, accountId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String hash = rows.getString(2);
        return new SnapshotRow(
            rows.getInt(1) != 0, hash == null ? "" : hash, rows.getInt(3), rows.getLong(4), rows.getLong(5));
      }
    }
  }

  private static void updateFailState(Connection conn, long accountId, int failCount, long lockedUntilMs) throws SQLException {
    try (PreparedStatement update = conn.prepareStatement(SQL_UPDATE_FAIL)) {
      update.setInt(1, failCount);
      update.setLong(2, lockedUntilMs);
      update.setLong(3, accountId);
      update.executeUpdate();
    }
  }

  private static Operation mapOpcode(int opcode) {
    return switch (opcode) {
      case P12EventSessionService.OP_AUTH_SECOND_PWD -> Operation.AUTH;
      case P12EventSessionService.OP_CHANGE_SECOND_PWD -> Operation.CHANGE;
      case P12EventSessionService.OP_CREATE_SECOND_PWD -> Operation.CREATE;
      case P12EventSessionService.OP_DELETE_SECOND_PWD -> Operation.DELETE;
      default -> null;
    };
  }

  private static GuardResult result(Status status, SecondPasswordOutcome outcome, String thread, String detail) {
    return new GuardResult(status, outcome, thread, 0L, detail);
  }

  private static SecondPasswordOutcome failedOutcome(int retryCount) {
    return new SecondPasswordOutcome(false, 1, retryCount, 0, SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
  }

  private static SecondPasswordOutcome configuredFailure(int failCount, long resetEffectiveAtMs) {
    return new SecondPasswordOutcome(
        false, 1, failCount, 0, SessionValuesDao.SECOND_PASSWORD_STATE_CONFIGURED, toAppleMicros(resetEffectiveAtMs));
  }

  private static ThreadPoolExecutor createComputePool(int workerThreads, int maxQueueCapacity) {
    AtomicInteger counter = new AtomicInteger(1);
    ThreadFactory factory = runnable -> {
      Thread thread = new Thread(runnable, "l053-pbkdf2-worker-" + counter.getAndIncrement());
      thread.setDaemon(true);
      return thread;
    };
    return new ThreadPoolExecutor(workerThreads, workerThreads, 0L, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(maxQueueCapacity), factory, new ThreadPoolExecutor.AbortPolicy());
  }

  private static long lockoutMillis() {
    String raw = System.getProperty(SessionValuesDao.PROP_SECOND_PASSWORD_LOCKOUT_MS);
    if (raw == null || raw.isBlank()) {
      return SessionValuesDao.DEFAULT_SECOND_PASSWORD_LOCKOUT_MS;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : SessionValuesDao.DEFAULT_SECOND_PASSWORD_LOCKOUT_MS;
    } catch (NumberFormatException invalid) {
      log.debug("Invalid lockout property '{}'; using default", raw, invalid);
      return SessionValuesDao.DEFAULT_SECOND_PASSWORD_LOCKOUT_MS;
    }
  }

  private static long toAppleMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochMilli(Math.min(epochMillis, MAX_RESET_EPOCH_MS)), ZoneOffset.UTC)
        .truncatedTo(ChronoUnit.SECONDS);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }
}
