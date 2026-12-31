// 【模块职责】路由五条 SecuritySystem C2S 报文，完成解码、FairPlay 分层风控处置与独立审计落库。
// 【上游入口与下游输出】统一入口 dispatch 供主路由挂载，下游联动 FairPlayRiskRegistry、FairPlayBanStore 与 AuditStore。
// 【线程模型与不变量】支持选角前/加载期/游戏态无角色依赖；DevEnvSystem 恒返回 false，不修改 Signal.java。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整权重或阈值后运行 L001SecurityTelemetryEnforcementTest 复核分层处置。

package org.jfzr.expansion.l001;

import java.net.InetSocketAddress;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.BeingDebuggedReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DiscardedPacketsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DllHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.PacketSendStatsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.ResourceHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.TelemetryReport;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tiered enforcement router for the 5 {@code SecuritySystem} C2S opcodes. Operates across
 * pre-character, loading-gate, and in-game states without requiring a selected character.
 */
public final class SecurityTelemetryRouter {
  private static final Logger log = LoggerFactory.getLogger(SecurityTelemetryRouter.class);
  private static final int MALFORMED_PAYLOAD_WEIGHT = 45;
  private static final int BEING_DEBUGGED_WEIGHT = 100;
  private static final int DLL_TAMPER_WEIGHT = 90;
  private static final int DLL_CRITICAL_WEIGHT = 100;
  private static final int RESOURCE_TAMPER_WEIGHT = 85;
  private static final int MODERATE_STATS_WEIGHT = 35;
  private static final int SEVERE_STATS_WEIGHT = 60;
  private static final int MODERATE_DISCARD_WEIGHT = 35;
  private static final int SEVERE_DISCARD_WEIGHT = 65;
  private static final int CLOCK_DRIFT_WARN_MS = 1500;
  private static final int CLOCK_DRIFT_SEVERE_MS = 5000;
  private static final long PEAK_PPS_WARN = 120L;
  private static final long PEAK_PPS_SEVERE = 250L;
  private static final double AVG_PPS_WARN = 80.0;
  private static final long DISCARD_WARN_COUNT = 20L;
  private static final long DISCARD_SEVERE_COUNT = 100L;

  private SecurityTelemetryRouter() {}

  public record DispatchOutcome(
      boolean handled,
      boolean decodeOk,
      TelemetryReport report,
      Signal signal,
      FairPlayEnforcementEngine.Decision decision,
      long banId,
      long auditRowId) {}

  /**
   * Dispatches a SecuritySystem C2S telemetry packet. Returns {@code false} immediately for any
   * unsupported opcode (including {@code DevEnvSystem} opcodes).
   */
  public static boolean dispatch(
      Database db, SessionManager sessions, Session session, Packet packet) {
    return dispatchDetailed(db, sessions, session, packet, System.currentTimeMillis(), true)
        .handled();
  }

  /** Detailed dispatch entry supporting deterministic timestamps and test inspection. */
  public static DispatchOutcome dispatchDetailed(
      Database db,
      SessionManager sessions,
      Session session,
      Packet packet,
      long nowMs,
      boolean enforceActive) {
    if (packet == null || !SecurityTelemetryOpcodes.supports(packet.opcode())) {
      return new DispatchOutcome(false, false, null, Signal.OK, null, 0L, 0L);
    }
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(session, "session");

    TelemetryReport report = null;
    boolean decodeOk = true;
    String summary;
    Signal signal;
    try {
      report = SecurityTelemetryCodec.decode(packet);
      summary = report.summary();
      signal = evaluateReport(report);
    } catch (IllegalArgumentException decodeFailure) {
      decodeOk = false;
      summary = "decode_error: " + decodeFailure.getMessage();
      signal = new Signal(Signal.Kind.SEQUENCE, MALFORMED_PAYLOAD_WEIGHT, packet.bodyLength(), 0, false);
    }

    return assessAndPersist(
        db, sessions, session, packet, nowMs, enforceActive, decodeOk, report, summary, signal);
  }

  private static DispatchOutcome assessAndPersist(
      Database db,
      SessionManager sessions,
      Session session,
      Packet packet,
      long nowMs,
      boolean enforceActive,
      boolean decodeOk,
      TelemetryReport report,
      String summary,
      Signal signal) {
    String account = safeString(session.account());
    long characterId = Math.max(0L, session.characterId());
    long scoringOwner = resolveScoringOwner(session, account, characterId);
    String remoteIp = resolveRemoteIp(session);
    long effectiveNow = Math.max(0L, nowMs);

    FairPlayEnforcementEngine engine =
        FairPlayRiskRegistry.engineFor(
            db, account, scoringOwner, FairPlayEnforcementEngine.Policy.standard());
    FairPlayEnforcementEngine.Decision rawDecision =
        engine.assessMonotonic(scoringOwner, effectiveNow, signal);
    if (!signal.allowedEvent() && (!account.isBlank() || characterId > 0L)) {
      persistRiskSafely(db, account, scoringOwner, engine);
    }
    FairPlayEnforcementEngine.Decision decision =
        projectDecision(rawDecision, account, characterId);

    long banId =
        enforceIfNeeded(db, sessions, session, decision, account, characterId, remoteIp, enforceActive);
    long auditRowId =
        writeAuditRow(
            db,
            session,
            account,
            remoteIp,
            packet.opcode(),
            decodeOk,
            summary,
            signal,
            decision,
            banId,
            effectiveNow);
    return new DispatchOutcome(true, decodeOk, report, signal, decision, banId, auditRowId);
  }

  private static FairPlayEnforcementEngine.Decision projectDecision(
      FairPlayEnforcementEngine.Decision raw, String account, long characterId) {
    if (characterId <= 0L && !account.isBlank() && raw.owner() != 0L) {
      return new FairPlayEnforcementEngine.Decision(
          raw.at(), 0L, raw.signal(), raw.score(), raw.grade(), raw.accept());
    }
    return raw;
  }

  private static void persistRiskSafely(
      Database db, String account, long scoringOwner, FairPlayEnforcementEngine engine) {
    try {
      FairPlayRiskRegistry.persist(db, account, scoringOwner, engine);
    } catch (RuntimeException failure) {
      log.warn("[L001Security] risk state persist failed account={}: {}", account, failure.getMessage());
    }
  }

  private static long enforceIfNeeded(
      Database db,
      SessionManager sessions,
      Session session,
      FairPlayEnforcementEngine.Decision decision,
      String account,
      long characterId,
      String remoteIp,
      boolean enforceActive) {
    if (decision.signal().allowedEvent()) {
      return 0L;
    }
    try {
      return FairPlayBanStore.enforceDecision(
          db, sessions, decision, account, remoteIp, enforceActive);
    } catch (Exception failure) {
      log.error(
          "[L001Security] FairPlay enforcement failed account={} owner={} grade={}",
          account,
          decision.owner(),
          decision.grade(),
          failure);
      if (shouldFailClosed(decision, enforceActive)) {
        applyFailClosedFallback(db, sessions, session, decision, account, characterId, remoteIp);
      }
      return 0L;
    }
  }

  private static boolean shouldFailClosed(
      FairPlayEnforcementEngine.Decision decision, boolean enforceActive) {
    return enforceActive
        && (decision.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
            || decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND);
  }

  private static void applyFailClosedFallback(
      Database db,
      SessionManager sessions,
      Session session,
      FairPlayEnforcementEngine.Decision decision,
      String account,
      long characterId,
      String remoteIp) {
    SessionObservations.add(db, decision);
    SecurityEnforcementCoordinator.recordSharedTempBlock(db, account, characterId, remoteIp);
    session.revoke();
    if (session.channel() != null) {
      session.channel().close();
    }
    if (sessions == null) {
      return;
    }
    if (!account.isBlank()) {
      FairPlayBanStore.kickMatching(sessions, "ACCOUNT", account);
    }
    if (characterId > 0L) {
      FairPlayBanStore.kickMatching(sessions, "CHARACTER", Long.toString(characterId));
    }
  }

  private static long writeAuditRow(
      Database db,
      Session session,
      String account,
      String remoteIp,
      int opcode,
      boolean decodeOk,
      String summary,
      Signal signal,
      FairPlayEnforcementEngine.Decision decision,
      long banId,
      long createdAtMs) {
    SecurityTelemetryAuditStore.AuditEntry entry =
        new SecurityTelemetryAuditStore.AuditEntry(
            0L,
            createdAtMs,
            safeString(session.id()),
            account,
            session.characterId(),
            remoteIp,
            opcode,
            SecurityTelemetryOpcodes.nameOf(opcode),
            decodeOk,
            summary,
            signal.kind().name(),
            signal.weight(),
            signal.hard(),
            decision.score(),
            decision.grade().name(),
            banId);
    try {
      return SecurityTelemetryAuditStore.record(db, entry);
    } catch (Exception failure) {
      log.error(
          "[L001Security] audit record failed account={} op={}",
          account,
          String.format("0x%04X", opcode),
          failure);
      return 0L;
    }
  }

  static Signal evaluateReport(TelemetryReport report) {
    if (report instanceof BeingDebuggedReport b) {
      return evaluateBeingDebugged(b);
    }
    if (report instanceof DllHashReport d) {
      return evaluateDllHash(d);
    }
    if (report instanceof ResourceHashReport r) {
      return evaluateResourceHash(r);
    }
    if (report instanceof PacketSendStatsReport s) {
      return evaluatePacketSendStats(s);
    }
    if (report instanceof DiscardedPacketsReport p) {
      return evaluateDiscardedPackets(p);
    }
    return Signal.OK;
  }

  private static Signal evaluateBeingDebugged(BeingDebuggedReport report) {
    if (report.debuggerFlags() != 0) {
      return new Signal(
          Signal.Kind.PHASE,
          BEING_DEBUGGED_WEIGHT,
          Integer.toUnsignedLong(report.debuggerFlags()),
          0,
          true);
    }
    return Signal.OK;
  }

  private static Signal evaluateDllHash(DllHashReport report) {
    boolean invalidHash = !isValidHexHash(report.reportedHash());
    boolean mismatch =
        !report.expectedHash().isEmpty()
            && !report.reportedHash().equalsIgnoreCase(report.expectedHash());
    boolean flagged = report.flags() != 0;
    boolean blankModule = report.moduleName().isBlank();
    if (!invalidHash && !mismatch && !flagged && !blankModule) {
      return Signal.OK;
    }
    boolean criticalInjection = (report.flags() & 0x02) != 0;
    int weight = criticalInjection ? DLL_CRITICAL_WEIGHT : DLL_TAMPER_WEIGHT;
    double observed = flagged ? Integer.toUnsignedLong(report.flags()) : 1.0;
    return new Signal(Signal.Kind.RESOURCE, weight, observed, 0, criticalInjection);
  }

  private static Signal evaluateResourceHash(ResourceHashReport report) {
    boolean invalidHash = !isValidHexHash(report.reportedHash());
    boolean mismatch =
        !report.expectedHash().isEmpty()
            && !report.reportedHash().equalsIgnoreCase(report.expectedHash());
    boolean badStatus = report.statusCode() != 0;
    boolean blankPath = report.resourcePath().isBlank();
    if (!invalidHash && !mismatch && !badStatus && !blankPath) {
      return Signal.OK;
    }
    double observed = badStatus ? Integer.toUnsignedLong(report.statusCode()) : 1.0;
    return new Signal(Signal.Kind.RESOURCE, RESOURCE_TAMPER_WEIGHT, observed, 0, false);
  }

  private static Signal evaluatePacketSendStats(PacketSendStatsReport report) {
    long absDrift = Math.abs((long) report.clientClockDriftMs());
    if (absDrift > CLOCK_DRIFT_SEVERE_MS) {
      return new Signal(Signal.Kind.CLOCK, SEVERE_STATS_WEIGHT, absDrift, CLOCK_DRIFT_WARN_MS, false);
    }
    if (report.peakPacketsPerSec() > PEAK_PPS_SEVERE) {
      return new Signal(
          Signal.Kind.RATE, SEVERE_STATS_WEIGHT, report.peakPacketsPerSec(), PEAK_PPS_WARN, false);
    }
    if (absDrift > CLOCK_DRIFT_WARN_MS) {
      return new Signal(Signal.Kind.CLOCK, MODERATE_STATS_WEIGHT, absDrift, CLOCK_DRIFT_WARN_MS, false);
    }
    if (report.peakPacketsPerSec() > PEAK_PPS_WARN) {
      return new Signal(
          Signal.Kind.RATE, MODERATE_STATS_WEIGHT, report.peakPacketsPerSec(), PEAK_PPS_WARN, false);
    }
    if (report.windowMs() > 0L) {
      double avgPps = (report.totalSentPackets() * 1000.0) / report.windowMs();
      if (avgPps > AVG_PPS_WARN) {
        return new Signal(Signal.Kind.RATE, MODERATE_STATS_WEIGHT, avgPps, AVG_PPS_WARN, false);
      }
    }
    return Signal.OK;
  }

  private static Signal evaluateDiscardedPackets(DiscardedPacketsReport report) {
    if (report.discardedCount() >= DISCARD_SEVERE_COUNT) {
      return new Signal(
          Signal.Kind.SEQUENCE,
          SEVERE_DISCARD_WEIGHT,
          report.discardedCount(),
          DISCARD_WARN_COUNT,
          false);
    }
    if (report.discardedCount() >= DISCARD_WARN_COUNT) {
      return new Signal(
          Signal.Kind.SEQUENCE,
          MODERATE_DISCARD_WEIGHT,
          report.discardedCount(),
          DISCARD_WARN_COUNT,
          false);
    }
    return Signal.OK;
  }

  static boolean isValidHexHash(String text) {
    if (text == null) {
      return false;
    }
    int len = text.length();
    if (len != 32 && len != 64) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      char ch = text.charAt(i);
      boolean hex =
          (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
      if (!hex) {
        return false;
      }
    }
    return true;
  }

  private static long resolveScoringOwner(Session session, String account, long characterId) {
    if (characterId > 0L) {
      return characterId;
    }
    if (!account.isBlank()) {
      return 1L;
    }
    String seed = safeString(session.id());
    long hash = Integer.toUnsignedLong(seed.hashCode());
    return hash == 0L ? 1L : hash;
  }

  private static String resolveRemoteIp(Session session) {
    if (session.channel() == null) {
      return "";
    }
    if (session.channel().remoteAddress() instanceof InetSocketAddress isa) {
      return isa.getAddress() != null ? isa.getAddress().getHostAddress() : safeString(isa.getHostString());
    }
    return "";
  }

  private static String safeString(String value) {
    return value == null ? "" : value;
  }
}
