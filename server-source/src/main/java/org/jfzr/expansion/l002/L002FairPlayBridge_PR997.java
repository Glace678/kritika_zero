// 【模块职责】将 L002 越权观战探测与观战态非法写操作上报至 FairPlay 取证表并执行高危断连。
// 【上游入口与下游输出】DevEnvGuardRouter_PR997 与 L002SpectatorWriteGuard 调用，写入 p9_fairplay_evidence 并联动风控引擎。
// 【线程模型与不变量】并发安全；按库复用 FairPlayRiskRegistry，数据库不可用时退化至内存引擎并记录日志，不空吞异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整权重或断连阈值后复跑 L002WatchModeIsolationTest 验证取证落库与断连行为。

package org.jfzr.expansion.l002;

import java.net.InetSocketAddress;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L002FairPlayBridge_PR997 {
  private static final Logger log = LoggerFactory.getLogger(L002FairPlayBridge_PR997.class);
  public static final int WEIGHT_UNAUTHORIZED_WATCH = 45;
  public static final int WEIGHT_SPECTATOR_WRITE = 40;
  public static final int WEIGHT_MALFORMED_DEVENV = 30;
  public static final int DISCONNECT_VIOLATION_THRESHOLD = 3;

  private static final ConcurrentHashMap<String, FairPlayEnforcementEngine> FALLBACK_ENGINES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, AtomicInteger> VIOLATION_COUNTS =
      new ConcurrentHashMap<>();

  private L002FairPlayBridge_PR997() {}

  public record ReportOutcome(
      FairPlayEnforcementEngine.Decision decision,
      int sessionViolationCount,
      boolean disconnected) {}

  public static boolean isEnforceActive(Database db) {
    return L002FairPlayBridge_PR975.isEnforceActive(db);
  }

  public static ReportOutcome recordUnauthorizedWatchProbe(
      Database db, Session session, int opcode, String reason) {
    return recordUnauthorizedWatchProbe(
        db, null, L002WatchModeRegistry.shared(), session, opcode, reason);
  }

  public static ReportOutcome recordUnauthorizedWatchProbe(
      Database db,
      SessionManager sessions,
      L002WatchModeRegistry registry,
      Session session,
      int opcode,
      String reason) {
    Signal signal = new Signal(Signal.Kind.PHASE, WEIGHT_UNAUTHORIZED_WATCH, opcode, 0.0, false);
    return record(db, sessions, registry, session, signal, "watch_probe:" + reason);
  }

  public static ReportOutcome recordSpectatorWriteViolation(
      Database db, Session session, int opcode) {
    return recordSpectatorWriteViolation(db, null, L002WatchModeRegistry.shared(), session, opcode);
  }

  public static ReportOutcome recordSpectatorWriteViolation(
      Database db,
      SessionManager sessions,
      L002WatchModeRegistry registry,
      Session session,
      int opcode) {
    Signal signal = new Signal(Signal.Kind.SEQUENCE, WEIGHT_SPECTATOR_WRITE, opcode, 0.0, true);
    return record(
        db,
        sessions,
        registry,
        session,
        signal,
        "spectator_write:0x" + Integer.toHexString(opcode));
  }

  public static ReportOutcome recordMalformedDevEnvPacket(
      Database db, Session session, int opcode) {
    return recordMalformedDevEnvPacket(db, null, L002WatchModeRegistry.shared(), session, opcode);
  }

  public static ReportOutcome recordMalformedDevEnvPacket(
      Database db,
      SessionManager sessions,
      L002WatchModeRegistry registry,
      Session session,
      int opcode) {
    Signal signal = new Signal(Signal.Kind.SEQUENCE, WEIGHT_MALFORMED_DEVENV, opcode, 0.0, false);
    return record(
        db,
        sessions,
        registry,
        session,
        signal,
        "malformed_devenv:0x" + Integer.toHexString(opcode));
  }

  public static int violationCount(Session session) {
    if (session == null) {
      return 0;
    }
    AtomicInteger counter = VIOLATION_COUNTS.get(sessionKey(session));
    return counter == null ? 0 : counter.get();
  }

  public static void clearSession(Session session) {
    if (session == null) {
      return;
    }
    String key = sessionKey(session);
    VIOLATION_COUNTS.remove(key);
    FALLBACK_ENGINES.remove(key);
  }

  public static void clearAll() {
    VIOLATION_COUNTS.clear();
    FALLBACK_ENGINES.clear();
  }

  private static ReportOutcome record(
      Database db,
      SessionManager sessions,
      L002WatchModeRegistry registry,
      Session session,
      Signal signal,
      String reasonTag) {
    long owner = resolveOwner(session);
    String account = resolveAccount(session);
    String key = sessionKey(session);
    int violations = VIOLATION_COUNTS.computeIfAbsent(key, unused -> new AtomicInteger()).incrementAndGet();
    FairPlayEnforcementEngine engine = resolveEngine(db, account, owner, key);
    FairPlayEnforcementEngine.Decision decision =
        engine.assessMonotonic(owner, System.currentTimeMillis(), signal);
    persistEvidence(db, sessions, session, decision, account, reasonTag);
    boolean disconnect = shouldDisconnect(decision, violations);
    if (disconnect && session != null) {
      disconnectSession(registry, session, reasonTag, decision.score(), violations);
    }
    return new ReportOutcome(decision, violations, disconnect);
  }

  private static FairPlayEnforcementEngine resolveEngine(
      Database db, String account, long owner, String key) {
    if (db != null) {
      return FairPlayRiskRegistry.engineFor(
          db, account, owner, FairPlayEnforcementEngine.Policy.standard());
    }
    return FALLBACK_ENGINES.computeIfAbsent(
        key, unused -> new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard()));
  }

  private static void persistEvidence(
      Database db,
      SessionManager sessions,
      Session session,
      FairPlayEnforcementEngine.Decision decision,
      String account,
      String reasonTag) {
    if (db == null) {
      return;
    }
    boolean enforceActive = isEnforceActive(db);
    try {
      FairPlayBanStore.enforceDecision(
          db, sessions, decision, account, extractRemoteIp(session), enforceActive);
    } catch (Exception ex) {
      log.warn("[L002-FairPlay] failed to persist evidence reason={} error={}",
          reasonTag, ex.getMessage());
    }
  }

  private static boolean shouldDisconnect(
      FairPlayEnforcementEngine.Decision decision, int violations) {
    if (violations >= DISCONNECT_VIOLATION_THRESHOLD) {
      return true;
    }
    return decision.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
        || decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND;
  }

  private static void disconnectSession(
      L002WatchModeRegistry registry,
      Session session,
      String reasonTag,
      double score,
      int violations) {
    log.warn(
        "[L002-FairPlay] disconnecting session={} account={} reason={} score={} violations={}",
        session.id(),
        session.account(),
        reasonTag,
        score,
        violations);
    session.revoke();
    if (session.channel() != null && session.channel().isActive()) {
      session.channel().close();
    }
    if (registry != null) {
      registry.unbindSpectator(session);
    }
    L002WatchModeRegistry shared = L002WatchModeRegistry.shared();
    if (shared != registry) {
      shared.unbindSpectator(session);
    }
    clearSession(session);
  }

  private static long resolveOwner(Session session) {
    if (session == null) {
      return 1L;
    }
    if (session.characterId() > 0) {
      return session.characterId();
    }
    if (session.accountId() > 0) {
      return session.accountId();
    }
    return 1L;
  }

  private static String resolveAccount(Session session) {
    if (session == null || session.account() == null) {
      return "";
    }
    return session.account();
  }

  private static String sessionKey(Session session) {
    if (session == null) {
      return "anon";
    }
    return session.id() != null && !session.id().isBlank()
        ? session.id()
        : "char:" + session.characterId();
  }

  private static String extractRemoteIp(Session session) {
    if (session == null || session.channel() == null) {
      return "";
    }
    if (session.channel().remoteAddress() instanceof InetSocketAddress isa && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }
}
