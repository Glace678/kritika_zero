// 【模块职责】将观察信号分类，并另提供无身份的脱机遥测复核。
// 【上游入口与下游输出】reviewTelemetry 只接匿名 SequentialMonitor，返回 ReviewFamily 报告。
// 【线程模型与不变量】复核结果与业务判定分开，不增加普通策略分数或修改请求是否接受。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留观察和执行接口隔离；仅用匿名离线样本确认本边界。

package org.jfzr.fairplay;

import java.util.*;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.feature.WriteTxn;
import java.sql.*;
import static org.jfzr.admin.AdminSupport.*;

/**
 * Deterministic scoring with an explicit boundary between a policy recommendation and operator
 * action. This class has no access to account records, channels, or identity bans.
 */
public final class FairPlayEnforcementEngine {
  /**
   * Offline, identity-free review only. The result cannot be passed to enforceDecision. Does not
   * increase the ordinary policy score or alter a session's event acceptance.
   */
  public static ReviewFamily.Report reviewTelemetry(List<SequentialMonitor> anonymousStreams) {
    return ReviewFamily.inspect(anonymousStreams);
  }

  public enum Grade {
    PASS,
    OBSERVE,
    CORRECT,
    QUARANTINE,
    AUTO_SUSPEND
  }

  public static final long DEFAULT_WINDOW_MS = 15L * 60L * 1000L;
  public static final int DEFAULT_QUARANTINE_VIOLATION_CAP = 6;
  public static final int DEFAULT_SUSPEND_VIOLATION_CAP = 12;
  private static final int MIN_WINDOW_HISTORY_CAPACITY = 256;

  public record Policy(
      double watch,
      double correct,
      double quarantine,
      double suspend,
      double halfLifeMs,
      long windowMs,
      int quarantineViolationCap,
      int suspendViolationCap) {
    public Policy(
        double watch, double correct, double quarantine, double suspend, double halfLifeMs) {
      this(
          watch,
          correct,
          quarantine,
          suspend,
          halfLifeMs,
          DEFAULT_WINDOW_MS,
          DEFAULT_QUARANTINE_VIOLATION_CAP,
          DEFAULT_SUSPEND_VIOLATION_CAP);
    }

    public Policy {
      if (!(watch > 0
          && watch < correct
          && correct < quarantine
          && quarantine < suspend
          && suspend <= 1000
          && halfLifeMs > 0
          && Double.isFinite(halfLifeMs)
          && windowMs > 0
          && quarantineViolationCap > 0
          && suspendViolationCap > quarantineViolationCap)) {
        throw new IllegalArgumentException("policy");
      }
    }

    public static Policy standard() {
      return new Policy(30, 60, 85, 100, 30000);
    }

    Grade grade(double score) {
      if (score >= suspend) {
        return Grade.AUTO_SUSPEND;
      } else {
        if (score >= quarantine) {
          return Grade.QUARANTINE;
        } else {
          if (score >= correct) {
            return Grade.CORRECT;
          } else {
            if (score >= watch) {
              return Grade.OBSERVE;
            } else {
              return Grade.PASS;
            }
          }
        }
      }
    }
  }

  public record Decision(
      long at, long owner, Signal signal, double score, Grade grade, boolean accept) {}

  private long at = -1;
  private double score;
  private final ArrayDeque<Long> violationWindow = new ArrayDeque<>();
  private volatile Policy policy;

  public FairPlayEnforcementEngine(Policy inputPolicy) {
    configure(inputPolicy);
  }

  public void configure(Policy inputPolicy) {
    policy = Objects.requireNonNull(inputPolicy);
  }

  public synchronized Decision assess(long owner, long now, Signal inputSignal) {
    Objects.requireNonNull(inputSignal, "signal");
    if (owner <= 0 || now < 0 || now < at) {
      throw new IllegalArgumentException("identity/clock");
    }
    return evaluateValidated(owner, now, inputSignal);
  }

  public synchronized Decision assessMonotonic(long owner, long epochMs, Signal inputSignal) {
    Objects.requireNonNull(inputSignal, "signal");
    if (owner <= 0 || epochMs < 0) {
      throw new IllegalArgumentException("identity/clock");
    }
    long effectiveNow = at >= 0 && epochMs < at ? at : epochMs;
    return evaluateValidated(owner, effectiveNow, inputSignal);
  }

  private Decision evaluateValidated(long owner, long now, Signal inputSignal) {
    Policy currentPolicy = policy;
    if (at >= 0) {
      score *= Math.pow(.5, (now - at) / currentPolicy.halfLifeMs);
    }

    at = now;
    pruneWindow(now, currentPolicy.windowMs);
    score = Math.min(1000, score + inputSignal.weight());
    if (!inputSignal.allowedEvent()) {
      score = applyViolationFloors(now, currentPolicy, inputSignal, score);
    }

    return new Decision(
        now, owner, inputSignal, score, currentPolicy.grade(score), inputSignal.allowedEvent());
  }

  private void pruneWindow(long now, long windowMs) {
    while (!violationWindow.isEmpty() && now - violationWindow.peekFirst() > windowMs) {
      violationWindow.removeFirst();
    }
  }

  private double applyViolationFloors(
      long now, Policy currentPolicy, Signal inputSignal, double currentScore) {
    violationWindow.addLast(now);
    int maxHistory = Math.max(currentPolicy.suspendViolationCap, MIN_WINDOW_HISTORY_CAPACITY);
    while (violationWindow.size() > maxHistory) {
      violationWindow.removeFirst();
    }
    double lifted = currentScore;
    if (inputSignal.hard() || violationWindow.size() >= currentPolicy.suspendViolationCap) {
      lifted = Math.max(lifted, currentPolicy.suspend);
    } else if (violationWindow.size() >= currentPolicy.quarantineViolationCap) {
      lifted = Math.max(lifted, currentPolicy.quarantine);
    }
    return lifted;
  }

  /**
   * Test/observation store: caller owns the connection; schema does not grant mutation of player
   * data.
   */
  public static void createJournal(Connection inputConnection) throws SQLException {
    update(
        inputConnection,
        "CREATE TABLE IF NOT EXISTS p9_fairplay_evidence(id INTEGER PRIMARY KEY,at INTEGER NOT NULL,"
            + "owner INTEGER NOT NULL,category TEXT NOT NULL,score REAL NOT NULL,verdict TEXT NOT NULL,"
            + "detail TEXT NOT NULL,previous TEXT NOT NULL,digest TEXT UNIQUE NOT NULL)");
    for (String operation : List.of("UPDATE", "DELETE")) {
      update(
          inputConnection,
          "CREATE TRIGGER IF NOT EXISTS p9_evidence_no_"
              + operation
              + " BEFORE "
              + operation
              + " ON p9_fairplay_evidence BEGIN SELECT RAISE(ABORT,'append-only evidence');END");
    }
  }

  private static final int DEFERRED_BUSY_MAX_RETRIES = 3;
  private static final long DEFERRED_BUSY_BASE_BACKOFF_MS = 50L;
  private static final String GENESIS_DIGEST = "0".repeat(64);
  private static final String JOURNAL_SAVEPOINT = "fp_journal_sp";

  record EvidenceContext(String account, String ip, long banId, long recordedAtMs) {
    static final EvidenceContext EMPTY = new EvidenceContext("", "", 0L, 0L);

    EvidenceContext {
      account = account == null ? "" : account.trim();
      ip = ip == null ? "" : ip.trim();
      banId = Math.max(0L, banId);
      recordedAtMs = Math.max(0L, recordedAtMs);
    }
  }

  record JournalHead(long id, String digest) {
    boolean isConsistentWith(JournalHead dbHead) {
      if (dbHead == null || dbHead.id < id) {
        return false;
      }
      return dbHead.id > id || Objects.equals(digest, dbHead.digest);
    }
  }

  public static void journal(Connection inputConnection, Decision decision) throws Exception {
    if (decision.signal.allowedEvent()) {
      return;
    }

    if (inputConnection.getAutoCommit()) {
      try (var txn = WriteTxn.withFiveSecondWait(inputConnection)) {
        journalInTxn(inputConnection, decision);
        txn.commit();
      }
      return;
    }
    journalDeferredWithRetry(inputConnection, decision);
  }

  private static void journalDeferredWithRetry(Connection connection, Decision decision)
      throws Exception {
    executeSql(connection, "PRAGMA busy_timeout=5000");
    SQLException lastBusy = null;
    for (int attempt = 0; attempt <= DEFERRED_BUSY_MAX_RETRIES; attempt++) {
      boolean savepointCreated = false;
      try {
        executeSql(connection, "SAVEPOINT " + JOURNAL_SAVEPOINT);
        savepointCreated = true;
        // Acquire RESERVED write lock while busy_timeout applies, before reading latest digest.
        executeSql(connection, "UPDATE p9_fairplay_evidence SET id=id WHERE 0");
        journalInTxn(connection, decision);
        executeSql(connection, "RELEASE SAVEPOINT " + JOURNAL_SAVEPOINT);
        return;
      } catch (SQLException ex) {
        rollbackSavepoint(connection, savepointCreated, ex);
        if (!isSqliteBusy(ex)) {
          throw ex;
        }
        lastBusy = ex;
        if (attempt < DEFERRED_BUSY_MAX_RETRIES) {
          sleepBusyBackoff(attempt, lastBusy);
        }
      } catch (Exception ex) {
        rollbackSavepoint(connection, savepointCreated, ex);
        throw ex;
      }
    }
    throw new SQLException(
        "FairPlay journal write failed after "
            + DEFERRED_BUSY_MAX_RETRIES
            + " retries due to SQLITE_BUSY (deferred/read-only outer transaction cannot upgrade "
            + "to write lock; use BEGIN IMMEDIATE or autoCommit=true)",
        lastBusy.getSQLState(),
        lastBusy.getErrorCode(),
        lastBusy);
  }

  private static void executeSql(Connection connection, String sql) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static void rollbackSavepoint(
      Connection connection, boolean savepointCreated, Exception primary) {
    if (!savepointCreated) {
      return;
    }
    try {
      executeSql(connection, "ROLLBACK TO SAVEPOINT " + JOURNAL_SAVEPOINT);
      executeSql(connection, "RELEASE SAVEPOINT " + JOURNAL_SAVEPOINT);
    } catch (SQLException rollbackError) {
      primary.addSuppressed(rollbackError);
    }
  }

  private static boolean isSqliteBusy(SQLException ex) {
    int code = ex.getErrorCode();
    if (code == 5 || code == 517) {
      return true;
    }
    String msg = ex.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void sleepBusyBackoff(int attempt, SQLException lastBusy) throws SQLException {
    try {
      Thread.sleep(DEFERRED_BUSY_BASE_BACKOFF_MS << attempt);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new SQLException(
          "FairPlay journal retry interrupted while waiting on SQLITE_BUSY",
          lastBusy.getSQLState(),
          lastBusy.getErrorCode(),
          interrupted);
    }
  }

  /** Appends an evidence record assuming the caller already holds an active transaction. */
  static void journalInTxn(Connection inputConnection, Decision decision) throws Exception {
    journalInTxn(inputConnection, decision, EvidenceContext.EMPTY);
  }

  /** Appends a v2 evidence record with audit context inside an active transaction. */
  static JournalHead journalInTxn(
      Connection inputConnection, Decision decision, EvidenceContext context) throws Exception {
    if (decision.signal.allowedEvent()) {
      return null;
    }

    EvidenceContext ctx = context == null ? EvidenceContext.EMPTY : context;
    long recordedAtMs = ctx.recordedAtMs() > 0L ? ctx.recordedAtMs() : System.currentTimeMillis();
    var prev =
        rows(
            inputConnection,
            "SELECT id,at,digest FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1");
    long prevId = 0L;
    String previous = GENESIS_DIGEST;
    if (!prev.isEmpty()) {
      var last = prev.getFirst();
      prevId = ((Number) last.get("id")).longValue();
      long prevAt = ((Number) last.get("at")).longValue();
      if (decision.at < prevAt) {
        throw new IllegalArgumentException("evidence_timestamp_rollback");
      }
      previous = String.valueOf(last.get("digest"));
    }

    long expectedId = prevId + 1L;
    String detail = v2DetailJson(decision.signal, ctx, recordedAtMs);
    String digest =
        computeV2Digest(
            expectedId,
            decision.at,
            decision.owner,
            decision.signal.kind().name(),
            decision.score,
            decision.grade.name(),
            detail,
            previous);
    update(
        inputConnection,
        "INSERT INTO p9_fairplay_evidence(id,at,owner,category,score,verdict,detail,previous,digest)"
            + " VALUES(?,?,?,?,?,?,?,?,?)",
        expectedId,
        decision.at,
        decision.owner,
        decision.signal.kind().name(),
        decision.score,
        decision.grade.name(),
        detail,
        previous,
        digest);
    return new JournalHead(expectedId, digest);
  }

  static JournalHead readHead(Connection connection) throws SQLException {
    var latest =
        rows(connection, "SELECT id,digest FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1");
    if (latest.isEmpty()) {
      return null;
    }
    var row = latest.getFirst();
    return new JournalHead(((Number) row.get("id")).longValue(), String.valueOf(row.get("digest")));
  }

  private static String v2DetailJson(Signal signal, EvidenceContext ctx, long recordedAtMs) {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("v", 2);
    payload.put("observed", signal.observed());
    payload.put("allowed", signal.allowed());
    payload.put("hard", signal.hard());
    payload.put("weight", signal.weight());
    payload.put("account", ctx.account());
    payload.put("ip", ctx.ip());
    payload.put("banId", ctx.banId());
    payload.put("recordedAt", recordedAtMs);
    return json(payload);
  }

  private static boolean isV2Detail(String detail) {
    return detail != null && detail.startsWith("{\"v\":2,");
  }

  private static String computeV1Digest(
      long at,
      long owner,
      String category,
      double score,
      String verdict,
      String detail,
      String previous)
      throws Exception {
    return sha(json(List.of(at, owner, category, score, verdict, detail, previous)));
  }

  private static String computeV2Digest(
      long id,
      long at,
      long owner,
      String category,
      double score,
      String verdict,
      String detail,
      String previous)
      throws Exception {
    return sha(json(List.of(id, at, owner, category, score, verdict, detail, previous)));
  }

  public static boolean verifyJournal(Connection inputConnection) throws Exception {
    String prevDigest = GENESIS_DIGEST;
    long prevId = 0L;
    long prevAt = Long.MIN_VALUE;
    boolean hasPrev = false;
    try (var statement = inputConnection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT id,at,owner,category,score,verdict,detail,previous,digest"
                    + " FROM p9_fairplay_evidence ORDER BY id")) {
      while (rows.next()) {
        long id = rows.getLong("id");
        long at = rows.getLong("at");
        String category = rows.getString("category");
        String verdict = rows.getString("verdict");
        String detail = rows.getString("detail");
        String previous = rows.getString("previous");
        String digest = rows.getString("digest");
        if (id <= prevId || (hasPrev && at < prevAt)) {
          return false;
        }
        if (category == null || verdict == null || detail == null || !prevDigest.equals(previous)) {
          return false;
        }
        String expected =
            isV2Detail(detail)
                ? computeV2Digest(
                    id, at, rows.getLong("owner"), category, rows.getDouble("score"), verdict, detail, prevDigest)
                : computeV1Digest(
                    at, rows.getLong("owner"), category, rows.getDouble("score"), verdict, detail, prevDigest);
        if (!expected.equals(digest)) {
          return false;
        }
        prevDigest = expected;
        prevId = id;
        prevAt = at;
        hasPrev = true;
      }
    }
    return true;
  }
}
