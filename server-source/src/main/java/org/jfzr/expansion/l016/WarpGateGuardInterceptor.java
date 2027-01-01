// 【模块职责】作为 0x75AA 与 0xD753 路由的前置零侵入拦截器，执行门距核验、踏门内存节流与切区 FairPlay 基线同步。
// 【上游入口与下游输出】总路由挂载调用静态入口；前置校验后透传下游 Runnable，并调用 FairPlayReportBridge 上报只读信号或 recordWarp。
// 【线程模型与不变量】内部零 SQLite 读写；线程安全共享 WarpPresenceMemoryCache，切区成功后立即清理缓存并同步最新坐标。
// 【安全修改指南】变更拦截顺序或后置同步判定后运行 L016WarpGateGuardTest 验证全部回归场景。
package org.jfzr.expansion.l016;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.WarpGateGeometryChecker.DistanceVerdict;
import org.jfzr.expansion.l016.WarpGateGeometryChecker.LookupContext;
import org.jfzr.expansion.l016.WarpGateGeometryChecker.SectorLookup;
import org.jfzr.expansion.l016.WarpGatePacketParser.StepInRequest;
import org.jfzr.expansion.l016.WarpPresenceMemoryCache.ThrottleDecision;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WarpGateGuardInterceptor {

  private static final Logger log = LoggerFactory.getLogger(WarpGateGuardInterceptor.class);

  private static final WarpGateGuardInterceptor DEFAULT =
      new WarpGateGuardInterceptor(
          WarpGateGeometryChecker.DEFAULT_LOOKUP,
          System::currentTimeMillis,
          new WarpPresenceMemoryCache(),
          WarpGateGuardConfig::fromSystemProperties);

  private final WarpGateGeometryChecker geometryChecker;
  private final LongSupplier clockMs;
  private final WarpPresenceMemoryCache presenceCache;
  private final Supplier<WarpGateGuardConfig> configSupplier;

  private record TransitionSnapshot(
      String stageId, String sectorId, long generation, float[] position) {}

  public WarpGateGuardInterceptor(
      SectorLookup sectorLookup,
      LongSupplier clockMs,
      WarpPresenceMemoryCache presenceCache,
      Supplier<WarpGateGuardConfig> configSupplier) {
    this.geometryChecker = new WarpGateGeometryChecker(sectorLookup);
    this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    this.presenceCache = Objects.requireNonNull(presenceCache, "presenceCache");
    this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
  }

  public static void handleStepIn(
      GameContext ctx, Session session, Packet packet, Runnable downstream) {
    Database db = ctx == null ? null : ctx.database();
    DEFAULT.onStepIn(db, session, packet, downstream);
  }

  public static void handleChangeSector(
      GameContext ctx, Session session, Packet packet, Runnable downstream) {
    Database db = ctx == null ? null : ctx.database();
    DEFAULT.onChangeSector(db, session, packet, downstream);
  }

  public WarpPresenceMemoryCache presenceCache() {
    return presenceCache;
  }

  public void onStepIn(Database db, Session session, Packet packet, Runnable downstream) {
    if (session == null || packet == null || downstream == null) {
      return;
    }
    if (session.characterId() <= 0) {
      return;
    }
    StepInRequest request = WarpGatePacketParser.parseStepIn(packet);
    if (request.gateId().isBlank()) {
      downstream.run();
      return;
    }
    LookupContext lookup = WarpGateGeometryChecker.resolveLookupContext(session);
    if (lookup == null || isBlank(lookup.stageId()) || isBlank(lookup.sectorId())) {
      downstream.run();
      return;
    }
    WarpGateGuardConfig config = resolveConfig();
    String cacheStage = fallbackStage(session, lookup);
    String cacheSector = fallbackSector(session, lookup);
    long nowMs = clockMs.getAsLong();
    if (!request.stepIn()) {
      boolean hasActive =
          presenceCache.hasActiveStepIn(session, cacheStage, cacheSector, request.gateId());
      if (!verifyGateDistance(db, session, lookup, request.gateId(), config, "0x75AA")) {
        if (hasActive) {
          presenceCache.revokeStepIn(session, cacheStage, cacheSector, request.gateId(), nowMs);
        }
        return;
      }
    } else if (!verifyGateDistance(db, session, lookup, request.gateId(), config, "0x75AA")) {
      return;
    }
    ThrottleDecision decision =
        presenceCache.evaluateStepInThrottle(
            session,
            cacheStage,
            cacheSector,
            request.gateId(),
            request.stepIn(),
            nowMs,
            config.stepInThrottleMs());
    if (decision == ThrottleDecision.THROTTLED) {
      return;
    }
    downstream.run();
  }

  public void onChangeSector(Database db, Session session, Packet packet, Runnable downstream) {
    if (session == null || packet == null || downstream == null) {
      return;
    }
    String gateId = WarpGatePacketParser.parseChangeSectorGate(packet);
    if (isBlank(gateId)) {
      return;
    }
    LookupContext lookup = WarpGateGeometryChecker.resolveLookupContext(session);
    if (lookup == null || isBlank(lookup.stageId()) || isBlank(lookup.sectorId())) {
      downstream.run();
      return;
    }
    WarpGateGuardConfig config = resolveConfig();
    if (!verifyGateDistance(db, session, lookup, gateId, config, "0xD753")) {
      return;
    }
    if (config.requireStepIn() && !verifyFreshStepIn(db, session, lookup, gateId, config)) {
      return;
    }
    TransitionSnapshot before = captureSnapshot(session);
    downstream.run();
    syncPostTransition(session, before);
  }

  private boolean verifyGateDistance(
      Database db,
      Session session,
      LookupContext lookup,
      String gateId,
      WarpGateGuardConfig config,
      String opcodeTag) {
    DistanceVerdict verdict =
        geometryChecker.evaluateDistance(
            session, lookup.stageId(), lookup.sectorId(), gateId, config);
    if (verdict.allowed()) {
      return true;
    }
    long maxCm = Math.max(0L, Math.round(verdict.maxAllowedDistance() * 100.0));
    long distCm = Math.max(maxCm + 1L, Math.round(verdict.observedDistance() * 100.0));
    reportProtocolAnomaly(db, session, distCm, maxCm);
    log.debug(
        "[l016] Rejected {} char={} stage={} sector={} gate={} reason={} observed={} max={}",
        opcodeTag,
        session.characterId(),
        lookup.stageId(),
        lookup.sectorId(),
        gateId,
        verdict.reason(),
        verdict.observedDistance(),
        verdict.maxAllowedDistance());
    return false;
  }

  private boolean verifyFreshStepIn(
      Database db,
      Session session,
      LookupContext lookup,
      String gateId,
      WarpGateGuardConfig config) {
    String cacheStage = fallbackStage(session, lookup);
    String cacheSector = fallbackSector(session, lookup);
    boolean fresh =
        presenceCache.hasFreshStepIn(
            session, cacheStage, cacheSector, gateId, clockMs.getAsLong(), config.stepInTtlMs());
    if (fresh) {
      return true;
    }
    reportProtocolAnomaly(db, session, 1L, 0L);
    log.debug(
        "[l016] Rejected 0xD753 without fresh step-in char={} stage={} sector={} gate={}",
        session.characterId(),
        cacheStage,
        cacheSector,
        gateId);
    return false;
  }

  private void reportProtocolAnomaly(Database db, Session session, long observed, long maximum) {
    EconomyAndProtocolValidator.Scene actual =
        session.villageEntry()
            ? EconomyAndProtocolValidator.Scene.TOWN
            : EconomyAndProtocolValidator.Scene.STAGE;
    FairPlayReportBridge.checkProtocolMessage(
        db, session, actual, EconomyAndProtocolValidator.Scene.STAGE, observed, maximum);
  }

  private void syncPostTransition(Session session, TransitionSnapshot before) {
    TransitionSnapshot after = captureSnapshot(session);
    if (!transitionOccurred(before, after)) {
      return;
    }
    presenceCache.clear(session);
    if (isValidPosition(after.position())) {
      FairPlayReportBridge.recordWarp(session, after.position());
    }
  }

  private static TransitionSnapshot captureSnapshot(Session session) {
    long generation = 0L;
    if (session.stageRoom() != null && session.stageRoom().combat() != null) {
      generation = session.stageRoom().combat().sectorEntryGeneration();
    }
    return new TransitionSnapshot(
        session.currentStage(),
        session.combatSector(),
        generation,
        copyPosition(session.scenePosition()));
  }

  private static boolean transitionOccurred(TransitionSnapshot before, TransitionSnapshot after) {
    if (!Objects.equals(before.stageId(), after.stageId())) {
      return true;
    }
    if (!Objects.equals(before.sectorId(), after.sectorId())) {
      return true;
    }
    if (before.generation() != after.generation()) {
      return true;
    }
    return !Arrays.equals(before.position(), after.position());
  }

  private WarpGateGuardConfig resolveConfig() {
    WarpGateGuardConfig cfg = configSupplier.get();
    return cfg == null ? WarpGateGuardConfig.defaults() : cfg;
  }

  private static String fallbackStage(Session session, LookupContext lookup) {
    return isBlank(session.currentStage()) ? lookup.stageId() : session.currentStage();
  }

  private static String fallbackSector(Session session, LookupContext lookup) {
    return isBlank(session.combatSector()) ? lookup.sectorId() : session.combatSector();
  }

  private static float[] copyPosition(float[] pos) {
    return pos == null ? null : Arrays.copyOf(pos, pos.length);
  }

  private static boolean isValidPosition(float[] pos) {
    return pos != null
        && pos.length >= 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
