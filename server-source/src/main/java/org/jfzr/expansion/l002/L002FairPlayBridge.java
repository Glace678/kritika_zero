// 【模块职责】统一承接 L002 作弊即时斩杀、内存剖析分级上报与观战违规上报，桥接 FairPlay 计分、取证与断连。
// 【上游入口与下游输出】DevEnvGuardRouter、L002MemoryProfileGuard、L002SpectatorWriteGuard 与 L002WatchModeRegistry 调入；仅调用公开 FairPlay API。
// 【线程模型与不变量】并发安全；作弊通道恒定 hard=true 即时斩杀，数据库异常时不空吞并降级记录告警与观测，日志字段严格清洗。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整各场景信号权重或断连阈值后必须全绿运行全部 3 份 L002 回归测试。

package org.jfzr.expansion.l002;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified FairPlay bridge for L002 covering three distinct risk channels:
 * 1. High-risk DevEnv cheat/probe kill-switch ({@code hard=true} instant suspend on {@code 0x0C98})
 * 2. Graded memory-profile abuse reporting (oversize, non-GM probe, rate flood, control bytes)
 * 3. Watch-mode unauthorized probe, malformed packet, and spectator write violations
 */
public final class L002FairPlayBridge {
  public static final String ENFORCE_PROP = "jfzr.p9.fairplayEnforce";
  public static final String PROBE_HARD_PROP = "jfzr.l002.probeHard";

  public static final int WEIGHT_UNAUTHORIZED_WATCH = 45;
  public static final int WEIGHT_SPECTATOR_WRITE = 40;
  public static final int WEIGHT_MALFORMED_DEVENV = 30;
  public static final int DISCONNECT_VIOLATION_THRESHOLD = 3;

  private static final Logger log = LoggerFactory.getLogger(L002FairPlayBridge.class);
  private static final int HARD_SIGNAL_WEIGHT = 100;
  private static final int SOFT_PROBE_WEIGHT = 90;
  private static final double DEFAULT_HALF_LIFE_MS = 30_000.0;

  private static final ConcurrentHashMap<String, FairPlayEnforcementEngine> WATCH_FALLBACK_ENGINES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, AtomicInteger> WATCH_VIOLATION_COUNTS =
      new ConcurrentHashMap<>();

  public record EnforcementReceipt(
      double score,
      FairPlayEnforcementEngine.Grade grade,
      long banId,
      boolean disconnected,
      boolean evidencePersisted) {}

  public record CheatEnforcementOutcome(
      FairPlayEnforcementEngine.Decision decision,
      long banId,
      boolean evidenceRecorded,
      boolean disconnected) {
    static CheatEnforcementOutcome disconnectedOnly() {
      return new CheatEnforcementOutcome(null, 0L, false, true);
    }
  }

  public record WatchReportOutcome(
      FairPlayEnforcementEngine.Decision decision,
      int sessionViolationCount,
      boolean disconnected) {}

  private final FairPlayEnforcementEngine.Policy policy;
  private final boolean enforceActive;

  public L002FairPlayBridge() {
    this(FairPlayEnforcementEngine.Policy.standard(), true);
  }

  public L002FairPlayBridge(FairPlayEnforcementEngine.Policy policy, boolean enforceActive) {
    this.policy = policy == null ? FairPlayEnforcementEngine.Policy.standard() : policy;
    this.enforceActive = enforceActive;
  }

  // ==================== 1. MemoryProfile Graded Abuse Channel ====================

  public EnforcementReceipt reportViolation(
      Database db,
      SessionManager sessions,
      Session session,
      int opcode,
      int bodyLength,
      Signal signal,
      String reason,
      String sanitizedSummary,
      long nowMs) {
    if (db == null || signal == null || signal.allowedEvent()) {
      return new EnforcementReceipt(0.0, FairPlayEnforcementEngine.Grade.PASS, 0L, false, false);
    }
    String account = resolveMemoryProfileAccount(session);
    long ownerId = resolveOwnerId(session, account);
    long effectiveNow = Math.max(0L, nowMs);
    FairPlayEnforcementEngine engine =
        FairPlayRiskRegistry.engineFor(db, account, ownerId, policy);
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(ownerId, effectiveNow, signal);
    String remoteIp = L002GmRoleLookup.extractRemoteIp(session);
    long banId = 0L;
    boolean persisted = false;
    try {
      banId =
          FairPlayBanStore.enforceDecision(
              db, sessions, decision, account, remoteIp, enforceActive);
      persisted = true;
    } catch (Exception failure) {
      log.error(
          "[L002-FairPlay] enforceDecision failed op={} account={} err={}",
          formatOpcode(opcode),
          L002LogSanitizer.sanitizeMetadata(account),
          L002LogSanitizer.sanitizeMetadata(failure.getMessage()));
    }
    boolean disconnected = disconnectMemoryProfileIfRequired(session, decision);
    logSanitizedMemoryAudit(
        account, ownerId, opcode, bodyLength, reason, sanitizedSummary, decision, disconnected);
    return new EnforcementReceipt(decision.score(), decision.grade(), banId, disconnected, persisted);
  }

  private boolean disconnectMemoryProfileIfRequired(
      Session session, FairPlayEnforcementEngine.Decision decision) {
    if (!enforceActive || decision == null || !isSevereGrade(decision.grade())) {
      return false;
    }
    revokeAndClose(session);
    return true;
  }

  private void logSanitizedMemoryAudit(
      String account,
      long ownerId,
      int opcode,
      int bodyLength,
      String reason,
      String sanitizedSummary,
      FairPlayEnforcementEngine.Decision decision,
      boolean disconnected) {
    log.warn(
        "[L002-Guard] rejected op={} account={} owner={} len={} reason={} score={} grade={} kicked={} meta={}",
        formatOpcode(opcode),
        L002LogSanitizer.sanitizeMetadata(account),
        ownerId,
        bodyLength,
        L002LogSanitizer.sanitizeMetadata(reason),
        String.format(Locale.ROOT, "%.1f", decision.score()),
        decision.grade(),
        disconnected,
        L002LogSanitizer.sanitizeMetadata(sanitizedSummary));
  }

  // ==================== 2. High-Risk Cheat / Probe Kill-Switch Channel ====================

  public static Signal buildCheatSignal(int opcode) {
    if (opcode == L002DevEnvCodec.OP_C2S_CHEAT) {
      return new Signal(Signal.Kind.PHASE, HARD_SIGNAL_WEIGHT, opcode, 0, true);
    }
    boolean hardProbe = isProbeHardEnabled();
    int weight = hardProbe ? HARD_SIGNAL_WEIGHT : SOFT_PROBE_WEIGHT;
    return new Signal(Signal.Kind.PHASE, weight, opcode, 0, hardProbe);
  }

  public static boolean isProbeHardEnabled() {
    String raw = System.getProperty(PROBE_HARD_PROP, "true");
    return !"false".equalsIgnoreCase(raw.trim());
  }

  public static boolean isEnforceActive(Database db) {
    if (!Boolean.getBoolean(ENFORCE_PROP)) {
      return false;
    }
    if (db == null) {
      return true;
    }
    return ServerTuning.factor(db, "enforce") >= 0.5;
  }

  public static CheatEnforcementOutcome reportCheatAndEnforce(
      Database db, SessionManager sessions, Session session, int opcode) {
    return reportCheatAndEnforce(db, sessions, session, opcode, isEnforceActive(db));
  }

  public static CheatEnforcementOutcome reportCheatAndEnforce(
      Database db, SessionManager sessions, Session session, int opcode, boolean enforceActive) {
    if (session == null) {
      return new CheatEnforcementOutcome(null, 0L, false, false);
    }
    if (session.characterId() <= 0) {
      return handlePreCharacterCheatViolation(db, sessions, session, opcode, enforceActive);
    }
    Signal signal = buildCheatSignal(opcode);
    long owner = session.characterId();
    if (db == null) {
      return handleCheatWithoutDatabase(session, owner, signal, enforceActive);
    }
    return persistAndEnforceCheat(db, sessions, session, owner, signal, enforceActive);
  }

  private static CheatEnforcementOutcome handlePreCharacterCheatViolation(
      Database db, SessionManager sessions, Session session, int opcode, boolean enforceActive) {
    String account = L002GmRoleLookup.normalizeAccount(session.account());
    if (db == null || account.isEmpty()) {
      revokeAndClose(session);
      return CheatEnforcementOutcome.disconnectedOnly();
    }
    long fallbackOwner = session.accountId() > 0L ? session.accountId() : 1L;
    Signal signal = buildCheatSignal(opcode);
    CheatEnforcementOutcome outcome =
        persistAndEnforceCheat(db, sessions, session, fallbackOwner, signal, enforceActive);
    revokeAndClose(session);
    return new CheatEnforcementOutcome(
        outcome.decision(), outcome.banId(), outcome.evidenceRecorded(), true);
  }

  private static CheatEnforcementOutcome handleCheatWithoutDatabase(
      Session session, long owner, Signal signal, boolean enforceActive) {
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(owner, System.currentTimeMillis(), signal);
    SessionObservations.add(null, decision);
    boolean disconnect = enforceActive && isSevereGrade(decision.grade());
    if (disconnect) {
      revokeAndClose(session);
    }
    return new CheatEnforcementOutcome(decision, 0L, false, disconnect);
  }

  private static CheatEnforcementOutcome persistAndEnforceCheat(
      Database db,
      SessionManager sessions,
      Session session,
      long owner,
      Signal signal,
      boolean enforceActive) {
    FairPlayEnforcementEngine.Policy tunedPolicy = tunedPolicyFor(db);
    String account = session.account() == null ? "" : session.account().trim();
    FairPlayEnforcementEngine engine =
        FairPlayRiskRegistry.engineFor(db, account, owner, tunedPolicy);
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(owner, System.currentTimeMillis(), signal);
    String remoteIp = L002GmRoleLookup.extractRemoteIp(session);
    try {
      long banId =
          FairPlayBanStore.enforceDecision(
              db, sessions, decision, account, remoteIp, enforceActive);
      boolean disconnect = banId > 0L || (enforceActive && isSevereGrade(decision.grade()));
      if (disconnect) {
        revokeAndClose(session);
      }
      return new CheatEnforcementOutcome(decision, banId, true, disconnect);
    } catch (Exception failure) {
      log.warn(
          "[L002] FairPlay cheat enforceDecision failed, falling back to observation: {}",
          L002LogSanitizer.sanitizeMetadata(failure.getMessage()));
      SessionObservations.add(db, decision);
      boolean disconnect = enforceActive && isSevereGrade(decision.grade());
      if (disconnect) {
        revokeAndClose(session);
      }
      return new CheatEnforcementOutcome(decision, 0L, false, disconnect);
    }
  }

  // ==================== 3. Watch-Mode & Spectator Violation Channel ====================

  public static WatchReportOutcome recordUnauthorizedWatchProbe(
      Database db, Session session, int opcode, String reason) {
    Signal signal = new Signal(Signal.Kind.PHASE, WEIGHT_UNAUTHORIZED_WATCH, opcode, 0.0, false);
    return recordWatchViolation(db, session, signal, "watch_probe:" + reason);
  }

  public static WatchReportOutcome recordSpectatorWriteViolation(
      Database db, Session session, int opcode) {
    Signal signal = new Signal(Signal.Kind.SEQUENCE, WEIGHT_SPECTATOR_WRITE, opcode, 0.0, false);
    return recordWatchViolation(db, session, signal, "spectator_write:" + formatOpcode(opcode));
  }

  public static WatchReportOutcome recordMalformedDevEnvPacket(
      Database db, Session session, int opcode) {
    Signal signal = new Signal(Signal.Kind.SEQUENCE, WEIGHT_MALFORMED_DEVENV, opcode, 0.0, false);
    return recordWatchViolation(db, session, signal, "malformed_devenv:" + formatOpcode(opcode));
  }

  public static int violationCount(Session session) {
    if (session == null) {
      return 0;
    }
    AtomicInteger counter = WATCH_VIOLATION_COUNTS.get(sessionKey(session));
    return counter == null ? 0 : counter.get();
  }

  public static void clearSession(Session session) {
    if (session == null) {
      return;
    }
    String key = sessionKey(session);
    WATCH_VIOLATION_COUNTS.remove(key);
    WATCH_FALLBACK_ENGINES.remove(key);
  }

  public static void clearAll() {
    WATCH_VIOLATION_COUNTS.clear();
    WATCH_FALLBACK_ENGINES.clear();
  }

  private static WatchReportOutcome recordWatchViolation(
      Database db, Session session, Signal signal, String reasonTag) {
    long owner = resolveWatchOwner(session);
    String account = session == null || session.account() == null ? "" : session.account().trim();
    String key = sessionKey(session);
    int violations =
        WATCH_VIOLATION_COUNTS.computeIfAbsent(key, unused -> new AtomicInteger()).incrementAndGet();
    FairPlayEnforcementEngine engine = resolveWatchEngine(db, account, owner, key);
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(owner, System.currentTimeMillis(), signal);
    persistWatchEvidence(db, session, decision, account, reasonTag);
    boolean disconnect =
        violations >= DISCONNECT_VIOLATION_THRESHOLD || isSevereGrade(decision.grade());
    if (disconnect && session != null) {
      log.warn(
          "[L002-FairPlay] disconnecting session={} account={} reason={} score={} violations={}",
          L002LogSanitizer.sanitizeMetadata(session.id()),
          L002LogSanitizer.sanitizeMetadata(account),
          L002LogSanitizer.sanitizeMetadata(reasonTag),
          decision.score(),
          violations);
      revokeAndClose(session);
    }
    return new WatchReportOutcome(decision, violations, disconnect);
  }

  private static FairPlayEnforcementEngine resolveWatchEngine(
      Database db, String account, long owner, String key) {
    if (db != null) {
      return FairPlayRiskRegistry.engineFor(
          db, account, owner, FairPlayEnforcementEngine.Policy.standard());
    }
    return WATCH_FALLBACK_ENGINES.computeIfAbsent(
        key, unused -> new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard()));
  }

  private static void persistWatchEvidence(
      Database db,
      Session session,
      FairPlayEnforcementEngine.Decision decision,
      String account,
      String reasonTag) {
    if (db == null) {
      return;
    }
    try {
      FairPlayBanStore.enforceDecision(
          db, null, decision, account, L002GmRoleLookup.extractRemoteIp(session), false);
    } catch (Exception ex) {
      log.warn(
          "[L002-FairPlay] failed to persist watch evidence reason={} err={}",
          L002LogSanitizer.sanitizeMetadata(reasonTag),
          L002LogSanitizer.sanitizeMetadata(ex.getMessage()));
    }
  }

  // ==================== Shared Helpers ====================

  static void revokeAndClose(Session session) {
    if (session == null) {
      return;
    }
    session.revoke();
    if (session.channel() != null && session.channel().isOpen()) {
      session.channel().close();
    }
  }

  private static FairPlayEnforcementEngine.Policy tunedPolicyFor(Database db) {
    try {
      return new FairPlayEnforcementEngine.Policy(
          ServerTuning.factor(db, "observe"),
          ServerTuning.factor(db, "correct"),
          ServerTuning.factor(db, "quarantine"),
          ServerTuning.factor(db, "suspend"),
          DEFAULT_HALF_LIFE_MS);
    } catch (IllegalArgumentException invalid) {
      log.warn("[L002] Invalid ServerTuning FairPlay thresholds, using standard policy");
      return FairPlayEnforcementEngine.Policy.standard();
    }
  }

  private static boolean isSevereGrade(FairPlayEnforcementEngine.Grade grade) {
    return grade == FairPlayEnforcementEngine.Grade.QUARANTINE
        || grade == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND;
  }

  private static String resolveMemoryProfileAccount(Session session) {
    if (session != null && session.account() != null && !session.account().isBlank()) {
      return session.account().trim();
    }
    if (session != null && session.id() != null && !session.id().isBlank()) {
      return "anon:" + L002LogSanitizer.sanitizeMetadata(session.id());
    }
    return "anon:unknown";
  }

  private static long resolveOwnerId(Session session, String account) {
    if (session != null && session.characterId() > 0) {
      return session.characterId();
    }
    if (session != null && session.accountId() > 0L) {
      return session.accountId();
    }
    long hash = Math.abs((long) account.hashCode());
    return hash > 0L ? hash : 1L;
  }

  private static long resolveWatchOwner(Session session) {
    if (session == null) {
      return 1L;
    }
    if (session.characterId() > 0) {
      return session.characterId();
    }
    if (session.accountId() > 0L) {
      return session.accountId();
    }
    return 1L;
  }

  private static String sessionKey(Session session) {
    if (session == null) {
      return "anon";
    }
    if (session.id() != null && !session.id().isBlank()) {
      return session.id();
    }
    return "char:" + session.characterId();
  }

  private static String formatOpcode(int opcode) {
    return String.format("0x%04X", opcode & 0xFFFF);
  }
}
