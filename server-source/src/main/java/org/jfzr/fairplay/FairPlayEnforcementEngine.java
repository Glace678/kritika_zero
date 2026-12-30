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
  private static final long LONG_WINDOW_MS = 60L * 60L * 1000L;
  private static final double LONG_WINDOW_QUARANTINE_WEIGHT = 480.0;
  private static final double LONG_WINDOW_SUSPEND_WEIGHT = 900.0;
  private static final int MIN_LONG_WINDOW_HISTORY_CAPACITY = 512;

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

  private record WeightedViolation(long atMs, double weight) {}

  private long at = -1;
  private double score;
  private final ArrayDeque<Long> violationWindow = new ArrayDeque<>();
  private final ArrayDeque<WeightedViolation> longViolationWindow = new ArrayDeque<>();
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
    while (!longViolationWindow.isEmpty()
        && now - longViolationWindow.peekFirst().atMs() > LONG_WINDOW_MS) {
      longViolationWindow.removeFirst();
    }
  }

  private double applyViolationFloors(
      long now, Policy currentPolicy, Signal inputSignal, double currentScore) {
    violationWindow.addLast(now);
    int maxHistory = Math.max(currentPolicy.suspendViolationCap, MIN_WINDOW_HISTORY_CAPACITY);
    while (violationWindow.size() > maxHistory) {
      violationWindow.removeFirst();
    }
    longViolationWindow.addLast(new WeightedViolation(now, inputSignal.weight()));
    int maxLongHistory =
        Math.max(MIN_LONG_WINDOW_HISTORY_CAPACITY, currentPolicy.suspendViolationCap * 4);
    while (longViolationWindow.size() > maxLongHistory) {
      longViolationWindow.removeFirst();
    }
    double longWeightSum = 0.0;
    for (WeightedViolation entry : longViolationWindow) {
      longWeightSum += entry.weight();
    }
    double lifted = currentScore;
    if (inputSignal.hard()
        || violationWindow.size() >= currentPolicy.suspendViolationCap
        || longWeightSum >= LONG_WINDOW_SUSPEND_WEIGHT) {
      lifted = Math.max(lifted, currentPolicy.suspend);
    } else if (violationWindow.size() >= currentPolicy.quarantineViolationCap
        || longWeightSum >= LONG_WINDOW_QUARANTINE_WEIGHT) {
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
    journalInTxn(inputConnection, decision);
  }

  /** Appends an evidence record assuming the caller already holds an active transaction. */
  static void journalInTxn(Connection inputConnection, Decision decision) throws Exception {
    if (decision.signal.allowedEvent()) {
      return;
    }

    var prev =
        rows(inputConnection, "SELECT digest FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1");
    String previous =
        prev.isEmpty() ? "0".repeat(64) : String.valueOf(prev.getFirst().get("digest"));
    String detail =
        json(
            List.of(decision.signal.observed(), decision.signal.allowed(), decision.signal.hard()));
    String digest =
        sha(
            json(
                List.of(
                    decision.at,
                    decision.owner,
                    decision.signal.kind().name(),
                    decision.score,
                    decision.grade.name(),
                    detail,
                    previous)));
    update(
        inputConnection,
        "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest)"
            + " VALUES(?,?,?,?,?,?,?,?)",
        decision.at,
        decision.owner,
        decision.signal.kind().name(),
        decision.score,
        decision.grade.name(),
        detail,
        previous,
        digest);
  }

  public static boolean verifyJournal(Connection inputConnection) throws Exception {
    String prev = "0".repeat(64);
    try (var statement = inputConnection.createStatement();
        var rows = statement.executeQuery("SELECT * FROM p9_fairplay_evidence ORDER BY id")) {
      while (rows.next()) {
        if (!prev.equals(rows.getString("previous"))) {
          return false;
        }

        prev =
            sha(
                json(
                    List.of(
                        rows.getLong("at"),
                        rows.getLong("owner"),
                        rows.getString("category"),
                        rows.getDouble("score"),
                        rows.getString("verdict"),
                        rows.getString("detail"),
                        prev)));
        if (!prev.equals(rows.getString("digest"))) {
          return false;
        }
      }
    }
    return true;
  }
}
