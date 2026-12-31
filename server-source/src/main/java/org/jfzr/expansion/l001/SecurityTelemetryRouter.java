// 【模块职责】路由五条 SecuritySystem C2S 报文，作为统一流水线门面编排解码、六大防御组件与 16 列审计落库。
// 【上游入口与下游输出】统一入口 dispatch/dispatchDetailed 供主路由挂载与单测注入，下游委托 SecurityTelemetryPipeline 执行。
// 【线程模型与不变量】按 Database 隔离持有默认流水线，支持选角前/加载期/游戏态；DevEnvSystem 恒返回 false，Signal.OK 默认零写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持公开静态签名兼容，变更后运行 L001PipelineIntegrationTest 与 L001SecurityTelemetryEnforcementTest。

package org.jfzr.expansion.l001;

import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.BeingDebuggedReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DiscardedPacketsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DllHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.PacketSendStatsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.ResourceHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.TelemetryReport;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

/**
 * Unified production facade for the 5 {@code SecuritySystem} C2S opcodes. Delegates to a
 * per-{@link Database} or explicitly injected {@link SecurityTelemetryPipeline} across
 * pre-character, loading-gate, and in-game states.
 */
public final class SecurityTelemetryRouter {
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

  private static final Map<Database, SecurityTelemetryPipeline> PIPELINES = new WeakHashMap<>();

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
   * Dispatches a SecuritySystem C2S telemetry packet using the default pipeline for {@code db}.
   * Returns {@code false} immediately for any unsupported opcode (including {@code DevEnvSystem}).
   */
  public static boolean dispatch(
      Database db, SessionManager sessions, Session session, Packet packet) {
    return dispatchDetailed(db, sessions, session, packet, System.currentTimeMillis(), true)
        .handled();
  }

  /** Dispatches a SecuritySystem C2S telemetry packet using an explicitly supplied pipeline. */
  public static boolean dispatch(
      SecurityTelemetryPipeline pipeline,
      Database db,
      SessionManager sessions,
      Session session,
      Packet packet) {
    return dispatchDetailed(
            pipeline, db, sessions, session, packet, System.currentTimeMillis(), true)
        .handled();
  }

  /** Detailed dispatch entry using the per-{@link Database} default pipeline. */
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
    SecurityTelemetryPipeline pipeline = pipelineFor(db, sessions);
    return pipeline.dispatchDetailed(db, sessions, session, packet, nowMs, enforceActive);
  }

  /** Detailed dispatch entry supporting explicit custom pipeline injection. */
  public static DispatchOutcome dispatchDetailed(
      SecurityTelemetryPipeline pipeline,
      Database db,
      SessionManager sessions,
      Session session,
      Packet packet,
      long nowMs,
      boolean enforceActive) {
    Objects.requireNonNull(pipeline, "pipeline");
    return pipeline.dispatchDetailed(db, sessions, session, packet, nowMs, enforceActive);
  }

  /** Returns or lazily creates the default {@link SecurityTelemetryPipeline} for {@code db}. */
  public static SecurityTelemetryPipeline pipelineFor(Database db, SessionManager sessions) {
    Objects.requireNonNull(db, "db");
    synchronized (PIPELINES) {
      return PIPELINES.computeIfAbsent(
          db, key -> SecurityTelemetryPipeline.createDefault(key, sessions));
    }
  }

  /** Registers a custom configured pipeline for {@code db} and closes any previous owned instance. */
  public static void registerPipeline(Database db, SecurityTelemetryPipeline pipeline) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(pipeline, "pipeline");
    SecurityTelemetryPipeline previous;
    synchronized (PIPELINES) {
      previous = PIPELINES.put(db, pipeline);
    }
    if (previous != null && previous != pipeline) {
      previous.close();
    }
  }

  /** Removes and closes the registered pipeline for {@code db}, if any. */
  public static void clearPipeline(Database db) {
    if (db == null) {
      return;
    }
    SecurityTelemetryPipeline previous;
    synchronized (PIPELINES) {
      previous = PIPELINES.remove(db);
    }
    if (previous != null) {
      previous.close();
    }
  }

  /** Disconnect cleanup hook releasing per-session drift and flood guard state. */
  public static void onSessionDisconnected(Database db, Session session) {
    if (db == null || session == null) {
      return;
    }
    SecurityTelemetryPipeline pipeline;
    synchronized (PIPELINES) {
      pipeline = PIPELINES.get(db);
    }
    if (pipeline != null) {
      pipeline.clearSession(session);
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

  static Signal evaluateBeingDebugged(BeingDebuggedReport report) {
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

  static Signal evaluateDllHash(DllHashReport report) {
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

  static Signal evaluateResourceHash(ResourceHashReport report) {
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

  static Signal evaluatePacketSendStats(PacketSendStatsReport report) {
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

  static Signal evaluateDiscardedPackets(DiscardedPacketsReport report) {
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

  /** Rejects null, non-32/64-char hex, and all-zero 32/64-char hex hashes. */
  static boolean isValidHexHash(String text) {
    return !TelemetryFloodGuard.isSpoofedHexHash(text);
  }
}
