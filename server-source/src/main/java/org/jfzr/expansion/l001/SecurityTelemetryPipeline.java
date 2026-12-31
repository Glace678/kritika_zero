// 【模块职责】统一编排 L001 五条安全遥测报文的解码、防洪、白名单、漂移校验、调试器锁存、幂等封禁与受控审计落库。
// 【上游入口与下游输出】由 SecurityTelemetryRouter 持有或显式注入调用；下游串联全部六个核心防御组件与 16 列审计表。
// 【线程模型与不变量】无锁/细粒度会话锁编排，绝不在防洪或会话锁内执行阻塞 SQLite WriteTxn；Signal.OK 默认零写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持单一编排顺序与锁序不变；变更后运行 L001PipelineIntegrationTest 与全部 L001 测试。

package org.jfzr.expansion.l001;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.DebuggerLatchAndReplayGuard.ReplayVerdict;
import org.jfzr.expansion.l001.SecurityEnforcementCoordinator.EnforcementResult;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.BeingDebuggedReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DiscardedPacketsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DllHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.PacketSendStatsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.ResourceHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.TelemetryReport;
import org.jfzr.expansion.l001.SecurityTelemetryRouter.DispatchOutcome;
import org.jfzr.expansion.l001.TelemetryFloodGuard.GuardVerdict;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Package-level orchestration pipeline unifying all L001 defense components behind {@link
 * SecurityTelemetryRouter}.
 */
public final class SecurityTelemetryPipeline implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(SecurityTelemetryPipeline.class);
  private static final int MALFORMED_PAYLOAD_WEIGHT = 45;
  private static final int DLL_TAMPER_WEIGHT = 90;
  private static final int DLL_CRITICAL_WEIGHT = 100;
  private static final int RESOURCE_TAMPER_WEIGHT = 85;

  private record EvaluationResult(Signal signal, boolean auditPermitted) {}

  private final SecurityHashWhitelist whitelist;
  private final TelemetryFloodGuard floodGuard;
  private final PacketDriftCrossValidator driftValidator;
  private final DebuggerLatchAndReplayGuard debuggerGuard;
  private final SecurityEnforcementCoordinator coordinator;
  private final boolean ownsCoordinator;
  private final boolean auditCleanSignals;
  private final ConcurrentHashMap<String, AtomicLong> sequenceCounters = new ConcurrentHashMap<>();

  private SecurityTelemetryPipeline(Builder builder) {
    this.whitelist = builder.whitelist;
    this.floodGuard = builder.floodGuard;
    this.driftValidator = builder.driftValidator;
    this.debuggerGuard = builder.debuggerGuard;
    this.coordinator = builder.coordinator;
    this.ownsCoordinator = builder.ownsCoordinator;
    this.auditCleanSignals = builder.auditCleanSignals;
  }

  public static SecurityTelemetryPipeline createDefault(Database db, SessionManager sessions) {
    return builder(db, sessions).build();
  }

  public static Builder builder(Database db, SessionManager sessions) {
    return new Builder(db, sessions);
  }

  public SecurityHashWhitelist whitelist() {
    return whitelist;
  }

  public TelemetryFloodGuard floodGuard() {
    return floodGuard;
  }

  public PacketDriftCrossValidator driftValidator() {
    return driftValidator;
  }

  public DebuggerLatchAndReplayGuard debuggerGuard() {
    return debuggerGuard;
  }

  public SecurityEnforcementCoordinator coordinator() {
    return coordinator;
  }

  public boolean auditCleanSignals() {
    return auditCleanSignals;
  }

  /** Releases per-session tracking state on disconnect. */
  public void clearSession(Session session) {
    if (session != null) {
      clearSession(session.id());
    }
  }

  /** Releases per-session tracking state by session id. */
  public void clearSession(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return;
    }
    driftValidator.clearSession(sessionId);
    floodGuard.clearSession(sessionId);
  }

  /** Executes the unified L001 decode -> defend -> enforce -> bounded audit pipeline. */
  public DispatchOutcome dispatchDetailed(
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

    long effectiveNow = Math.max(0L, nowMs);
    String account = safeString(session.account());
    String remoteIp = SecurityEnforcementCoordinator.extractRemoteIp(session);
    String identityKey = SecurityEnforcementCoordinator.resolveCanonicalIdentity(session, remoteIp);
    String sessionKey = resolveSessionKey(session, identityKey);

    TelemetryReport report = null;
    boolean decodeOk = true;
    String summary;
    EvaluationResult eval;
    try {
      report = SecurityTelemetryCodec.decode(packet);
      summary = report.summary();
      eval = evaluateDecoded(report, packet, session, sessionKey, identityKey, effectiveNow);
    } catch (IllegalArgumentException decodeFailure) {
      decodeOk = false;
      summary = "decode_error: " + decodeFailure.getMessage();
      Signal malformed =
          new Signal(Signal.Kind.SEQUENCE, MALFORMED_PAYLOAD_WEIGHT, packet.bodyLength(), 0, false);
      eval = new EvaluationResult(applyLatchedDebugger(identityKey, packet, effectiveNow, malformed), true);
    }

    EnforcementResult enforced =
        coordinator.recordAndEnforce(sessions, session, eval.signal(), effectiveNow, enforceActive);
    long auditRowId =
        maybePersistAudit(
            db, session, account, remoteIp, sessionKey, packet.opcode(),
            decodeOk, summary, eval, enforced, effectiveNow);
    return new DispatchOutcome(
        true, decodeOk, report, eval.signal(), enforced.decision(), enforced.banId(), auditRowId);
  }

  private EvaluationResult evaluateDecoded(
      TelemetryReport report,
      Packet packet,
      Session session,
      String sessionKey,
      String identityKey,
      long effectiveNow) {
    if (report instanceof ResourceHashReport r) {
      return evaluateResourceHash(r, packet, sessionKey, identityKey, effectiveNow);
    }
    if (report instanceof DllHashReport d) {
      return evaluateDllHash(d, packet, sessionKey, identityKey, effectiveNow);
    }
    if (report instanceof PacketSendStatsReport s) {
      Signal combined = evaluatePacketSendStats(session, s, effectiveNow);
      return new EvaluationResult(applyLatchedDebugger(identityKey, packet, effectiveNow, combined), true);
    }
    if (report instanceof DiscardedPacketsReport p) {
      Signal combined = evaluateDiscardedPackets(session, p, effectiveNow);
      return new EvaluationResult(applyLatchedDebugger(identityKey, packet, effectiveNow, combined), true);
    }
    if (report instanceof BeingDebuggedReport b) {
      Signal debugSignal = evaluateBeingDebugged(b, identityKey, effectiveNow);
      return new EvaluationResult(debugSignal, true);
    }
    return new EvaluationResult(Signal.OK, true);
  }

  private EvaluationResult evaluateResourceHash(
      ResourceHashReport report,
      Packet packet,
      String sessionKey,
      String identityKey,
      long effectiveNow) {
    byte[] hashBytes = TelemetryFloodGuard.decodeHexHashOrEmpty(report.reportedHash());
    GuardVerdict floodVerdict =
        floodGuard.evaluate(
            sessionKey, report.opcode(), report.resourcePath(), hashBytes, effectiveNow);
    Signal baseSignal = evaluateResourceWithWhitelist(report);
    Signal signal = moreSevere(baseSignal, floodVerdict.signal());
    signal = inspectHashTelemetryReplay(identityKey, packet, effectiveNow, signal);
    return new EvaluationResult(signal, floodVerdict.shouldPersist());
  }

  private Signal evaluateResourceWithWhitelist(ResourceHashReport report) {
    if (whitelist.resourceSnapshot().isEmpty()) {
      return SecurityTelemetryRouter.evaluateResourceHash(report);
    }
    Signal wlSignal = whitelist.verifyResourceHash(report.resourcePath(), report.reportedHash());
    boolean invalidHash = !SecurityTelemetryRouter.isValidHexHash(report.reportedHash());
    boolean badStatus = report.statusCode() != 0;
    boolean blankPath = report.resourcePath().isBlank();
    if (!invalidHash && !badStatus && !blankPath) {
      return wlSignal;
    }
    double observed = badStatus ? Integer.toUnsignedLong(report.statusCode()) : 1.0;
    Signal structural = new Signal(Signal.Kind.RESOURCE, RESOURCE_TAMPER_WEIGHT, observed, 0, false);
    return moreSevere(wlSignal, structural);
  }

  private EvaluationResult evaluateDllHash(
      DllHashReport report,
      Packet packet,
      String sessionKey,
      String identityKey,
      long effectiveNow) {
    byte[] hashBytes = TelemetryFloodGuard.decodeHexHashOrEmpty(report.reportedHash());
    GuardVerdict floodVerdict =
        floodGuard.evaluate(
            sessionKey, report.opcode(), report.moduleName(), hashBytes, effectiveNow);
    Signal baseSignal = evaluateDllWithWhitelist(report);
    Signal signal = moreSevere(baseSignal, floodVerdict.signal());
    signal = inspectHashTelemetryReplay(identityKey, packet, effectiveNow, signal);
    return new EvaluationResult(signal, floodVerdict.shouldPersist());
  }

  private Signal evaluateDllWithWhitelist(DllHashReport report) {
    if (whitelist.dllSnapshot().isEmpty()) {
      return SecurityTelemetryRouter.evaluateDllHash(report);
    }
    Signal wlSignal = whitelist.verifyDllHash(report.moduleName(), report.reportedHash());
    boolean invalidHash = !SecurityTelemetryRouter.isValidHexHash(report.reportedHash());
    boolean flagged = report.flags() != 0;
    boolean blankModule = report.moduleName().isBlank();
    if (!invalidHash && !flagged && !blankModule) {
      return wlSignal;
    }
    boolean critical = (report.flags() & 0x02) != 0;
    int weight = critical ? DLL_CRITICAL_WEIGHT : DLL_TAMPER_WEIGHT;
    double observed = flagged ? Integer.toUnsignedLong(report.flags()) : 1.0;
    Signal structural = new Signal(Signal.Kind.RESOURCE, weight, observed, 0, critical);
    return moreSevere(wlSignal, structural);
  }

  private Signal evaluatePacketSendStats(
      Session session, PacketSendStatsReport report, long effectiveNow) {
    Signal staticSignal = SecurityTelemetryRouter.evaluatePacketSendStats(report);
    if (session.id() == null || session.id().isBlank()) {
      return staticSignal;
    }
    Signal driftSignal =
        driftValidator.onPacketSendStatistics(
            session, effectiveNow, report.totalSentPackets(), report.windowMs());
    return moreSevere(staticSignal, driftSignal);
  }

  private Signal evaluateDiscardedPackets(
      Session session, DiscardedPacketsReport report, long effectiveNow) {
    Signal staticSignal = SecurityTelemetryRouter.evaluateDiscardedPackets(report);
    if (session.id() == null || session.id().isBlank()) {
      return staticSignal;
    }
    Signal driftSignal =
        driftValidator.onDiscardedPackets(session, effectiveNow, report.discardedCount());
    return moreSevere(staticSignal, driftSignal);
  }

  private Signal evaluateBeingDebugged(
      BeingDebuggedReport report, String identityKey, long effectiveNow) {
    long seq = advanceSequence(identityKey, report.clientTickMs());
    ReplayVerdict verdict =
        debuggerGuard.recordDebuggerReport(identityKey, report.debuggerFlags(), seq, effectiveNow);
    Signal baseSignal = SecurityTelemetryRouter.evaluateBeingDebugged(report);
    return moreSevere(baseSignal, verdict.signal());
  }

  private Signal inspectHashTelemetryReplay(
      String identityKey, Packet packet, long effectiveNow, Signal current) {
    long seq = nextMonotonicSequence(identityKey);
    ReplayVerdict verdict =
        debuggerGuard.inspectTelemetry(identityKey, packet.opcode(), seq, packet.body(), effectiveNow);
    if (verdict.debuggerLatched()) {
      return moreSevere(current, verdict.signal());
    }
    return current;
  }

  private Signal applyLatchedDebugger(
      String identityKey, Packet packet, long effectiveNow, Signal current) {
    if (!debuggerGuard.isDebuggerLatched(identityKey)) {
      return current;
    }
    long seq = nextMonotonicSequence(identityKey);
    ReplayVerdict verdict =
        debuggerGuard.inspectTelemetry(identityKey, packet.opcode(), seq, packet.body(), effectiveNow);
    return moreSevere(current, verdict.signal());
  }

  private long maybePersistAudit(
      Database db,
      Session session,
      String account,
      String remoteIp,
      String sessionKey,
      int opcode,
      boolean decodeOk,
      String summary,
      EvaluationResult eval,
      EnforcementResult enforced,
      long createdAtMs) {
    Signal signal = eval.signal();
    if (signal.allowedEvent() && !auditCleanSignals) {
      return 0L;
    }
    boolean isHashOpcode =
        opcode == SecurityTelemetryOpcodes.OP_CHECK_RESOURCE_HASH
            || opcode == SecurityTelemetryOpcodes.OP_CHECK_DLL_HASH;
    boolean permitted =
        isHashOpcode
            ? eval.auditPermitted()
            : floodGuard.tryAcquireAuditQuota(sessionKey, opcode, summary, createdAtMs);
    if (!permitted) {
      return 0L;
    }
    FairPlayEnforcementEngine.Decision decision = enforced.decision();
    double score = decision == null ? 0.0 : decision.score();
    String verdict =
        decision == null ? FairPlayEnforcementEngine.Grade.PASS.name() : decision.grade().name();
    SecurityTelemetryAuditStore.AuditEntry entry =
        new SecurityTelemetryAuditStore.AuditEntry(
            0L, createdAtMs, safeString(session.id()), account, session.characterId(),
            remoteIp, opcode, SecurityTelemetryOpcodes.nameOf(opcode), decodeOk, summary,
            signal.kind().name(), signal.weight(), signal.hard(), score, verdict, enforced.banId());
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

  private long nextMonotonicSequence(String identityKey) {
    return sequenceCounters.computeIfAbsent(identityKey, unused -> new AtomicLong()).incrementAndGet();
  }

  private long advanceSequence(String identityKey, long clientTickMs) {
    AtomicLong counter = sequenceCounters.computeIfAbsent(identityKey, unused -> new AtomicLong());
    if (clientTickMs > 0L) {
      counter.accumulateAndGet(clientTickMs, Math::max);
      return clientTickMs;
    }
    return counter.incrementAndGet();
  }

  static Signal moreSevere(Signal a, Signal b) {
    if (a == null || a.allowedEvent()) {
      return b == null ? Signal.OK : b;
    }
    if (b == null || b.allowedEvent()) {
      return a;
    }
    if (a.hard() != b.hard()) {
      return a.hard() ? a : b;
    }
    return b.weight() > a.weight() ? b : a;
  }

  private static String resolveSessionKey(Session session, String identityKey) {
    String id = session.id();
    return (id != null && !id.isBlank()) ? id : identityKey;
  }

  private static String safeString(String value) {
    return value == null ? "" : value;
  }

  @Override
  public void close() {
    if (ownsCoordinator) {
      coordinator.close();
    }
  }

  public static final class Builder {
    private final Database db;
    private final SessionManager sessions;
    private SecurityHashWhitelist whitelist = SecurityHashWhitelist.builder().build();
    private TelemetryFloodGuard floodGuard = new TelemetryFloodGuard();
    private PacketDriftCrossValidator driftValidator = new PacketDriftCrossValidator();
    private DebuggerLatchAndReplayGuard debuggerGuard = new DebuggerLatchAndReplayGuard();
    private SecurityEnforcementCoordinator coordinator;
    private boolean ownsCoordinator = true;
    private boolean auditCleanSignals;

    private Builder(Database db, SessionManager sessions) {
      this.db = Objects.requireNonNull(db, "db");
      this.sessions = sessions;
    }

    public Builder whitelist(SecurityHashWhitelist whitelist) {
      this.whitelist = Objects.requireNonNull(whitelist, "whitelist");
      return this;
    }

    public Builder floodGuard(TelemetryFloodGuard floodGuard) {
      this.floodGuard = Objects.requireNonNull(floodGuard, "floodGuard");
      return this;
    }

    public Builder driftValidator(PacketDriftCrossValidator driftValidator) {
      this.driftValidator = Objects.requireNonNull(driftValidator, "driftValidator");
      return this;
    }

    public Builder debuggerGuard(DebuggerLatchAndReplayGuard debuggerGuard) {
      this.debuggerGuard = Objects.requireNonNull(debuggerGuard, "debuggerGuard");
      return this;
    }

    public Builder coordinator(SecurityEnforcementCoordinator coordinator) {
      this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
      this.ownsCoordinator = false;
      return this;
    }

    public Builder auditCleanSignals(boolean auditCleanSignals) {
      this.auditCleanSignals = auditCleanSignals;
      return this;
    }

    public SecurityTelemetryPipeline build() {
      if (coordinator == null) {
        coordinator = new SecurityEnforcementCoordinator(db, sessions);
        ownsCoordinator = true;
      }
      return new SecurityTelemetryPipeline(this);
    }
  }
}
