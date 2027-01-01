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

  public static ReviewFamily.Report reviewTelemetryTraces(
      List<List<SequentialMonitor.Trace>> anonymousTraceGroups) {
    return ReviewFamily.inspectTraces(anonymousTraceGroups);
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

  record RiskSnapshot(long at, double score, List<Long> violationTimestamps) {}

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

  synchronized RiskSnapshot snapshot() {
    return new RiskSnapshot(at, score, List.copyOf(violationWindow));
  }

  synchronized boolean isLowRisk() {
    return score <= 0.0 && violationWindow.isEmpty();
  }

  synchronized void resetState() {
    reset();
  }

  public synchronized void reset() {
    at = -1;
    score = 0.0;
    violationWindow.clear();
  }

  synchronized void restore(long restoredAt, double restoredScore, List<Long> violationTimestamps) {
    if (restoredAt < -1L || (this.at >= 0L && restoredAt < this.at)) {
      throw new IllegalArgumentException("clock");
    }
    if (!Double.isFinite(restoredScore) || restoredScore < 0.0 || restoredScore > 1000.0) {
      throw new IllegalArgumentException("score");
    }
    Policy currentPolicy = policy;
    List<Long> cleaned = sanitizeViolationTimestamps(restoredAt, violationTimestamps, currentPolicy);
    this.at = restoredAt;
    this.score = restoredScore;
    this.violationWindow.clear();
    this.violationWindow.addAll(cleaned);
  }

  private static List<Long> sanitizeViolationTimestamps(
      long restoredAt, List<Long> rawTimestamps, Policy currentPolicy) {
    if (restoredAt < 0L || rawTimestamps == null || rawTimestamps.isEmpty()) {
      return List.of();
    }
    List<Long> filtered = new ArrayList<>(rawTimestamps.size());
    for (Long ts : rawTimestamps) {
      if (ts != null && ts >= 0L && ts <= restoredAt && restoredAt - ts <= currentPolicy.windowMs) {
        filtered.add(ts);
      }
    }
    if (filtered.isEmpty()) {
      return List.of();
    }
    filtered.sort(Long::compareTo);
    int maxHistory = Math.max(currentPolicy.suspendViolationCap, MIN_WINDOW_HISTORY_CAPACITY);
    int fromIndex = Math.max(0, filtered.size() - maxHistory);
    return filtered.subList(fromIndex, filtered.size());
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

  synchronized double currentScoreSnapshot(long nowMs) {
    if (at < 0 || score <= 0.0) {
      return 0.0;
    }
    long elapsed = Math.max(0L, nowMs - at);
    if (elapsed == 0L) {
      return score;
    }
    return score * Math.pow(0.5, elapsed / policy.halfLifeMs);
  }

  synchronized boolean hasActiveViolations(long nowMs) {
    Long latest = violationWindow.peekLast();
    return latest != null && nowMs - latest <= policy.windowMs;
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
            + "detail TEXT NOT NULL,previous TEXT NOT NULL,digest TEXT UNIQUE NOT NULL,"
            + "account TEXT NOT NULL DEFAULT '',ip TEXT NOT NULL DEFAULT '',"
            + "ban_id INTEGER NOT NULL DEFAULT 0,digest_ver INTEGER NOT NULL DEFAULT 1)");
    migrateEvidenceColumns(inputConnection);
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

  private static void migrateEvidenceColumns(Connection inputConnection) throws SQLException {
    Set<String> existing = evidenceColumns(inputConnection);
    if (!existing.contains("account")) {
      update(
          inputConnection,
          "ALTER TABLE p9_fairplay_evidence ADD COLUMN account TEXT NOT NULL DEFAULT ''");
    }
    if (!existing.contains("ip")) {
      update(
          inputConnection,
          "ALTER TABLE p9_fairplay_evidence ADD COLUMN ip TEXT NOT NULL DEFAULT ''");
    }
    if (!existing.contains("ban_id")) {
      update(
          inputConnection,
          "ALTER TABLE p9_fairplay_evidence ADD COLUMN ban_id INTEGER NOT NULL DEFAULT 0");
    }
    if (!existing.contains("digest_ver")) {
      update(
          inputConnection,
          "ALTER TABLE p9_fairplay_evidence ADD COLUMN digest_ver INTEGER NOT NULL DEFAULT 1");
    }
  }

  private static Set<String> evidenceColumns(Connection inputConnection) throws SQLException {
    Set<String> cols = new HashSet<>();
    for (var col : rows(inputConnection, "PRAGMA table_info(p9_fairplay_evidence)")) {
      Object name = col.get("name");
      if (name != null) {
        cols.add(String.valueOf(name).toLowerCase(Locale.ROOT));
      }
    }
    return cols;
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

  public static void journal(
      Connection inputConnection, Decision decision, String account, String ip, long banId)
      throws Exception {
    if (decision.signal.allowedEvent()) {
      return;
    }

    if (inputConnection.getAutoCommit()) {
      try (var txn = WriteTxn.withFiveSecondWait(inputConnection)) {
        journalInTxn(inputConnection, decision, account, ip, banId);
        txn.commit();
      }
      return;
    }
    journalInTxn(inputConnection, decision, account, ip, banId);
  }

  /** Appends an evidence record assuming the caller already holds an active transaction. */
  static void journalInTxn(Connection inputConnection, Decision decision) throws Exception {
    journalInTxn(inputConnection, decision, "", "", 0L);
  }

  /** Appends a v2 evidence record with enforcement context in an active transaction. */
  static void journalInTxn(
      Connection inputConnection, Decision decision, String account, String ip, long banId)
      throws Exception {
    if (decision.signal.allowedEvent()) {
      return;
    }

    var prev =
        rows(
            inputConnection,
            "SELECT at, digest FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1");
    String previous = "0".repeat(64);
    long persistedAt = decision.at;
    if (!prev.isEmpty()) {
      previous = String.valueOf(prev.getFirst().get("digest"));
      long lastAt = ((Number) prev.getFirst().get("at")).longValue();
      persistedAt = Math.max(decision.at, lastAt);
    }
    String safeAccount = account == null ? "" : account.trim();
    String safeIp = ip == null ? "" : ip.trim();
    String detail =
        json(
            List.of(decision.signal.observed(), decision.signal.allowed(), decision.signal.hard()));
    String category = decision.signal.kind().name();
    String verdict = decision.grade.name();
    String digest =
        evidenceDigestV2(
            persistedAt,
            decision.owner,
            category,
            decision.score,
            verdict,
            detail,
            safeAccount,
            safeIp,
            banId,
            previous);
    update(
        inputConnection,
        "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest,"
            + "account,ip,ban_id,digest_ver) VALUES(?,?,?,?,?,?,?,?,?,?,?,2)",
        persistedAt,
        decision.owner,
        category,
        decision.score,
        verdict,
        detail,
        previous,
        digest,
        safeAccount,
        safeIp,
        banId);
  }

  private static String evidenceDigestV1(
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

  private static String evidenceDigestV2(
      long at,
      long owner,
      String category,
      double score,
      String verdict,
      String detail,
      String account,
      String ip,
      long banId,
      String previous)
      throws Exception {
    return sha(
        json(
            List.of(
                2, at, owner, category, score, verdict, detail, account, ip, banId, previous)));
  }

  public static boolean verifyJournal(Connection inputConnection) throws Exception {
    if (scalar(
            inputConnection,
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_evidence'")
        == 0) {
      return true;
    }
    Set<String> cols = evidenceColumns(inputConnection);
    boolean hasAnyV2 =
        cols.contains("account")
            || cols.contains("ip")
            || cols.contains("ban_id")
            || cols.contains("digest_ver");
    boolean hasAllV2 =
        cols.contains("account")
            && cols.contains("ip")
            && cols.contains("ban_id")
            && cols.contains("digest_ver");
    if (hasAnyV2 && !hasAllV2) {
      return false;
    }
    return verifyJournalRows(inputConnection, hasAllV2);
  }

  private static boolean verifyJournalRows(Connection inputConnection, boolean hasV2)
      throws Exception {
    String prevDigest = "0".repeat(64);
    long prevId = 0L;
    long prevAt = Long.MIN_VALUE;
    try (var statement = inputConnection.createStatement();
        var rows = statement.executeQuery("SELECT * FROM p9_fairplay_evidence ORDER BY id")) {
      while (rows.next()) {
        long rowId = rows.getLong("id");
        long rowAt = rows.getLong("at");
        if (rowId != prevId + 1
            || rowAt < prevAt
            || !prevDigest.equals(rows.getString("previous"))) {
          return false;
        }
        String expected = computeExpectedDigest(rows, hasV2, prevDigest);
        if (expected == null || !expected.equals(rows.getString("digest"))) {
          return false;
        }
        prevDigest = expected;
        prevId = rowId;
        prevAt = rowAt;
      }
    }
    return true;
  }

  private static String computeExpectedDigest(ResultSet rows, boolean hasV2, String prevDigest)
      throws Exception {
    long rowAt = rows.getLong("at");
    long owner = rows.getLong("owner");
    String category = rows.getString("category");
    double score = rows.getDouble("score");
    String verdict = rows.getString("verdict");
    String detail = rows.getString("detail");
    if (!hasV2) {
      return evidenceDigestV1(rowAt, owner, category, score, verdict, detail, prevDigest);
    }
    int ver = rows.getInt("digest_ver");
    if (rows.wasNull()) {
      return null;
    }
    String account = rows.getString("account");
    String ip = rows.getString("ip");
    long banId = rows.getLong("ban_id");
    if (rows.wasNull() || account == null || ip == null) {
      return null;
    }
    if (ver == 1) {
      if (!account.isEmpty() || !ip.isEmpty() || banId != 0L) {
        return null;
      }
      return evidenceDigestV1(rowAt, owner, category, score, verdict, detail, prevDigest);
    }
    if (ver == 2) {
      return evidenceDigestV2(
          rowAt, owner, category, score, verdict, detail, account, ip, banId, prevDigest);
    }
    return null;
  }

  synchronized boolean hasActiveRisk(long nowMs) {
    Policy currentPolicy = policy;
    if (!violationWindow.isEmpty()
        && nowMs - violationWindow.peekLast() <= currentPolicy.windowMs) {
      return true;
    }
    return currentRiskScore(nowMs) >= 1.0;
  }

  synchronized double currentRiskScore(long nowMs) {
    if (at < 0 || score <= 0.0) {
      return 0.0;
    }
    if (nowMs <= at) {
      return score;
    }
    double decayed = score * Math.pow(0.5, (nowMs - at) / policy.halfLifeMs);
    return Double.isFinite(decayed) && decayed > 0.0 ? decayed : 0.0;
  }
}
