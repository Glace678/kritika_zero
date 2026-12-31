// 【模块职责】异步记录本运行期间的账号级正常游戏连接离开观测，不授权、不发奖。
// 【上游入口与下游输出】网关登录、游戏交接、连接关闭；仅写独立 SQLite 观测表。
// 【线程模型与不变量】同一有界顺序队列维护连接和账号，不在网络回调中访问 SQLite。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅核对隔离库；不能把跨运行记录当作连续离线证明。
package org.jfzr.game;

import java.sql.SQLException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class ReturneeExitObserver implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(ReturneeExitObserver.class);
  private static final int MAX_SESSIONS = 16_384;
  private static final int MAX_QUEUED_WRITES = 4_096;
  private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
  private final Database database;
  private final Clock clock;
  private final String runId = UUID.randomUUID().toString();
  private final ThreadPoolExecutor worker;
  private final Map<String, Long> sessions = new HashMap<>();
  private final Map<Long, AccountPresence> accounts = new HashMap<>();
  private volatile boolean accepting = true;
  private long lastRejectWarnNanos;
  private long suppressedRejects;
  private long lastFailureWarnNanos;
  private long suppressedFailures;

  private static final class AccountPresence {
    private int connections;
    private final Set<String> selectedSessions = new HashSet<>();
  }

  static ReturneeExitObserver create(ServerConfig config, Database database) {
    if (!database.solo().enabled() || config.frameMode() != ServerConfig.FrameMode.FRAMED
        || !Boolean.getBoolean("jfzr.p14.observeReturneeExit")) {
      return null;
    }
    try {
      return new ReturneeExitObserver(database, Clock.systemUTC());
    } catch (SQLException failure) {
      LOG.warn("Returnee exit observation unavailable: {}", failure.getClass().getSimpleName());
      return null;
    }
  }

  ReturneeExitObserver(Database database, Clock clock) throws SQLException {
    this(database, clock, MAX_QUEUED_WRITES);
  }

  ReturneeExitObserver(Database database, Clock clock, int queueCapacity) throws SQLException {
    this.database = database;
    this.clock = clock;
    this.worker = new ThreadPoolExecutor(
        1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(Math.max(1, queueCapacity)),
        task -> {
          Thread thread = new Thread(task, "returnee-exit-observer");
          thread.setDaemon(true);
          return thread;
        });
    try (var connection = database.open(); var statement = connection.createStatement()) {
      statement.execute("""
          CREATE TABLE IF NOT EXISTS p14_returnee_exit_observation (
            account_id INTEGER PRIMARY KEY REFERENCES account(id) ON DELETE CASCADE,
            run_id TEXT NOT NULL,
            disconnected_at_ms INTEGER
          )
          """);
    }
  }

  void accepted(String sessionId, String login) {
    enqueue(() -> recordEntry(sessionId, login));
  }

  void selected(String sessionId, long owner) {
    enqueue(() -> recordSelection(sessionId, owner));
  }

  void disconnected(String sessionId) {
    if (accepting) {
      long closedAt = clock.millis();
      enqueue(() -> recordExit(sessionId, closedAt));
    }
  }

  private void recordEntry(String sessionId, String login) throws SQLException {
    long owner = resolveAccount(login);
    Long previous = sessions.get(sessionId);
    if (previous != null) {
      if (previous != owner) {
        throw new IllegalStateException("Authenticated session changed its account");
      }
      return;
    }
    if (sessions.size() >= MAX_SESSIONS) {
      throw new IllegalStateException("Returnee observation session cap reached");
    }
    sessions.put(sessionId, owner);
    AccountPresence presence = accounts.computeIfAbsent(owner, ignored -> new AccountPresence());
    presence.connections++;
  }

  private void recordSelection(String sessionId, long owner) throws SQLException {
    Long acceptedOwner = sessions.get(sessionId);
    if (acceptedOwner == null) {
      return;
    }
    if (acceptedOwner != owner) {
      throw new IllegalStateException("Selected character belongs to another account");
    }
    AccountPresence presence = accounts.get(owner);
    if (presence == null || presence.selectedSessions.contains(sessionId)) {
      return;
    }
    store(owner, null);
    presence.selectedSessions.add(sessionId);
  }

  private void recordExit(String sessionId, long closedAt) throws SQLException {
    Long owner = sessions.remove(sessionId);
    if (owner == null) {
      return;
    }
    AccountPresence presence = accounts.get(owner);
    if (presence == null) {
      return;
    }
    presence.connections--;
    boolean wasSelected = presence.selectedSessions.remove(sessionId);
    boolean shouldPersistExit = wasSelected && presence.selectedSessions.isEmpty() && accepting;
    if (presence.connections <= 0) {
      accounts.remove(owner);
    }
    if (shouldPersistExit) {
      store(owner, closedAt);
    }
  }

  private long resolveAccount(String login) throws SQLException {
    try (var connection = database.open();
        var select = connection.prepareStatement("SELECT id FROM account WHERE login=?")) {
      select.setString(1, login);
      try (var rows = select.executeQuery()) {
        if (rows.next() && rows.getLong(1) > 0) {
          return rows.getLong(1);
        }
      }
    }
    throw new IllegalStateException("No persistent owner for accepted session");
  }

  private void store(long owner, Long closedAt) throws SQLException {
    try (var connection = database.open(); var write = connection.prepareStatement("""
        INSERT INTO p14_returnee_exit_observation(account_id, run_id, disconnected_at_ms)
        VALUES (?, ?, ?) ON CONFLICT(account_id) DO UPDATE SET
          run_id=excluded.run_id, disconnected_at_ms=excluded.disconnected_at_ms
        """)) {
      write.setLong(1, owner);
      write.setString(2, runId);
      if (closedAt == null) {
        write.setNull(3, java.sql.Types.BIGINT);
      } else {
        write.setLong(3, closedAt);
      }
      write.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface Write {
    void run() throws SQLException;
  }

  private synchronized void enqueue(Write write) {
    if (!accepting) {
      return;
    }
    try {
      worker.execute(() -> apply(write));
    } catch (RejectedExecutionException failure) {
      warnRejected(failure);
    }
  }

  private void apply(Write write) {
    if (!accepting) {
      return;
    }
    try {
      write.run();
    } catch (SQLException | RuntimeException failure) {
      warnFailure(failure);
    }
  }

  private void warnRejected(RejectedExecutionException failure) {
    long now = System.nanoTime();
    if (lastRejectWarnNanos != 0L && now - lastRejectWarnNanos < WARN_INTERVAL_NANOS) {
      suppressedRejects++;
      return;
    }
    long suppressed = suppressedRejects;
    suppressedRejects = 0L;
    lastRejectWarnNanos = now;
    LOG.warn("Returnee exit observation dropped event (suppressed={}): {}",
        suppressed, failure.getClass().getSimpleName());
  }

  private void warnFailure(Exception failure) {
    long now = System.nanoTime();
    if (lastFailureWarnNanos != 0L && now - lastFailureWarnNanos < WARN_INTERVAL_NANOS) {
      suppressedFailures++;
      return;
    }
    long suppressed = suppressedFailures;
    suppressedFailures = 0L;
    lastFailureWarnNanos = now;
    LOG.warn("Returnee exit observation event failed (suppressed={}): {}",
        suppressed, failure.getClass().getSimpleName());
  }

  synchronized void stopAccepting() {
    accepting = false;
  }

  int queuedCount() {
    return worker.getQueue().size();
  }

  @Override
  public void close() {
    stopAccepting();
    worker.shutdown();
    try {
      if (!worker.awaitTermination(10, TimeUnit.SECONDS)) {
        worker.shutdownNow();
      }
    } catch (InterruptedException interrupted) {
      worker.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}
