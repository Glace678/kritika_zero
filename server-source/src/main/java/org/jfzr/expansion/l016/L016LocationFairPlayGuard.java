// 【模块职责】执行服务端权威位置与扇区校验、跨区盲发/重放风控上报及跨会话原子幂等锁。
// 【上游入口与下游输出】L016LocationEventDispatcher 调用本守卫；只读调用 FairPlayReportBridge、StagePortals 与 WarpGateTable。
// 【线程模型与不变量】热路径全内存无锁查表 + ConcurrentHashMap.putIfAbsent 原子 CAS 抢占；有界容量与 TTL 惰性淘汰防泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整阈值或键格式后复跑 L016LocationEventEngineTest 核对红队 ①② 与 4 线程并发用例。
package org.jfzr.expansion.l016;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016LocationEventSpec.ZoneRule;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.WarpGateTable;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.UniversalStageCatalog;

/** 权威位置校验、跨成员并发幂等锁与 FairPlay 盲发/重放风控桥接器。 */
public final class L016LocationFairPlayGuard {
  private static final int MAX_CLAIM_ENTRIES = 16_384;
  private static final int MAX_REPLAY_ENTRIES = 16_384;
  private static final int MAX_ARRIVAL_ENTRIES = 4_096;
  private static final long CLAIM_TTL_MS = 30L * 60L * 1000L;
  private static final long REPLAY_WINDOW_MS = 10_000L;
  private static final long ARRIVAL_WINDOW_MS = 5_000L;
  private static final int MAX_BENIGN_REPLAYS = 2;
  private static final int MAX_BURST_PER_WINDOW = 8;

  private final ConcurrentHashMap<String, ClaimRecord> claims = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ReplayCounter> replayCounters = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> arrivalWindows =
      new ConcurrentHashMap<>();

  public record ClaimRecord(
      String claimKey, String winnerSessionId, long claimedAtMs, long sectorGeneration) {}

  public record GuardDecision(int resultCode, boolean claimed, Signal signal) {
    static GuardDecision reject(int resultCode, Signal signal) {
      return new GuardDecision(resultCode, false, signal == null ? Signal.OK : signal);
    }

    static GuardDecision accept(Signal signal) {
      return new GuardDecision(
          L016LocationEventCodec.RESULT_OK, true, signal == null ? Signal.OK : signal);
    }
  }

  private static final class ReplayCounter {
    long windowStartMs;
    int windowHits;
    int postClaimReplays;

    ReplayCounter(long nowMs) {
      this.windowStartMs = nowMs;
    }

    synchronized int recordHit(long nowMs) {
      if (nowMs - windowStartMs >= REPLAY_WINDOW_MS) {
        windowStartMs = nowMs;
        windowHits = 0;
      }
      windowHits++;
      return windowHits;
    }

    synchronized int recordPostClaimReplay(long nowMs) {
      recordHit(nowMs);
      postClaimReplays++;
      return postClaimReplays;
    }
  }

  /**
   * 依次完成场景/坐标/拓扑权威校验、重放限流、怪物与多人条件判定及原子幂等抢占。
   * 跨区盲发与高频重放同步经 FairPlayReportBridge.checkProtocolMessage 计入账号风控。
   */
  public GuardDecision evaluateAndClaim(
      Database db,
      Session session,
      String eventId,
      L016LocationEventSpec spec,
      UniversalStageCatalog stageCatalog) {
    long nowMs = System.currentTimeMillis();
    GuardDecision sceneCheck = verifyAuthoritativeScene(db, session, stageCatalog);
    if (sceneCheck != null) {
      return sceneCheck;
    }
    String stageId = session.currentStage();
    String sectorId = session.combatSector();
    if (spec == null) {
      Signal sig = reportPhaseViolation(db, session, Scene.STAGE);
      return GuardDecision.reject(L016LocationEventCodec.RESULT_OUT_OF_SECTOR, sig);
    }
    if (!"ENTER_LOCATION".equals(spec.conditionType())) {
      return GuardDecision.reject(L016LocationEventCodec.RESULT_CONDITION_NOT_MET, Signal.OK);
    }
    GuardDecision burstCheck = checkBurstRate(db, session, eventId, nowMs);
    if (burstCheck != null) {
      return burstCheck;
    }
    float[] pos = session.scenePosition();
    int zoneIdx = spec.matchingZoneIndex(pos[0], pos[2]);
    if (zoneIdx < 0) {
      Signal sig = reportPhaseViolation(db, session, Scene.STAGE);
      return GuardDecision.reject(L016LocationEventCodec.RESULT_CONDITION_NOT_MET, sig);
    }
    if (!monsterConditionMet(session, spec)) {
      return GuardDecision.reject(L016LocationEventCodec.RESULT_CONDITION_NOT_MET, Signal.OK);
    }
    return attemptClaim(db, session, stageId, sectorId, spec, zoneIdx, nowMs);
  }

  /** 报告协议载荷畸形异常。 */
  public Signal reportMalformedPayload(Database db, Session session) {
    Scene actual = isInDungeonStage(session) ? Scene.STAGE : Scene.TOWN;
    return FairPlayReportBridge.checkProtocolMessage(db, session, actual, Scene.STAGE, 1L, 0L);
  }

  /** 清空所有缓存状态（用于测试或局次重置）。 */
  public void clear() {
    claims.clear();
    replayCounters.clear();
    arrivalWindows.clear();
  }

  public boolean isClaimed(String dungeonRunId, String stageId, String sectorId, String eventId) {
    String key = claimKey(dungeonRunId, stageId, sectorId, eventId);
    return claims.containsKey(key);
  }

  /** 定向回滚当前会话持有的 CAS 幂等锁；仅当胜出者与当前会话一致时原子移除。 */
  public boolean releaseClaim(Session session, String stageId, String sectorId, String eventId) {
    if (session == null || stageId == null || sectorId == null || eventId == null) {
      return false;
    }
    String key = claimKey(effectiveRunId(session), stageId, sectorId, eventId);
    ClaimRecord existing = claims.get(key);
    if (existing == null || !session.id().equals(existing.winnerSessionId())) {
      return false;
    }
    return claims.remove(key, existing);
  }

  private GuardDecision verifyAuthoritativeScene(
      Database db, Session session, UniversalStageCatalog stageCatalog) {
    if (!isInDungeonStage(session)) {
      Signal sig = reportPhaseViolation(db, session, Scene.TOWN);
      return GuardDecision.reject(L016LocationEventCodec.RESULT_OUT_OF_SECTOR, sig);
    }
    String stageId = session.currentStage();
    String sectorId = session.combatSector();
    if (sectorId == null || sectorId.isBlank()) {
      Signal sig = reportPhaseViolation(db, session, Scene.STAGE);
      return GuardDecision.reject(L016LocationEventCodec.RESULT_OUT_OF_SECTOR, sig);
    }
    float[] pos = session.scenePosition();
    if (!FairPlayReportBridge.isWithinBounds(pos)) {
      Signal sig = reportPhaseViolation(db, session, Scene.STAGE);
      return GuardDecision.reject(L016LocationEventCodec.RESULT_OUT_OF_SECTOR, sig);
    }
    if (!verifySectorTopology(stageCatalog, stageId, sectorId)) {
      Signal sig = reportPhaseViolation(db, session, Scene.STAGE);
      return GuardDecision.reject(L016LocationEventCodec.RESULT_OUT_OF_SECTOR, sig);
    }
    return null;
  }

  private static boolean isInDungeonStage(Session session) {
    if (session == null || session.villageEntry()) {
      return false;
    }
    String stage = session.currentStage();
    return stage != null && !stage.isBlank();
  }

  private static boolean verifySectorTopology(
      UniversalStageCatalog stageCatalog, String stageId, String sectorId) {
    if (stageCatalog != null) {
      StageGraph graph = safeStageLookup(stageCatalog, stageId);
      if (graph != null && !graph.sectors().containsKey(sectorId)) {
        return false;
      }
      verifyGateConsistency(graph, stageId, sectorId);
    }
    return true;
  }

  private static StageGraph safeStageLookup(UniversalStageCatalog catalog, String stageId) {
    try {
      return catalog.stage(stageId);
    } catch (IllegalArgumentException ambiguous) {
      return null;
    }
  }

  private static void verifyGateConsistency(StageGraph graph, String stageId, String sectorId) {
    if (graph == null) {
      return;
    }
    WarpGateTable.SectorInfo info = WarpGateTable.sector(stageId, sectorId);
    if (info == null || info.gates.isEmpty()) {
      return;
    }
    for (String gateId : info.gates.keySet()) {
      StagePortals.hasGate(graph, sectorId, gateId);
    }
  }

  private static boolean monsterConditionMet(Session session, L016LocationEventSpec spec) {
    if (spec.requiredMonsterCount() < 0) {
      return true;
    }
    if (session == null || session.stageRoom() == null || session.stageRoom().combat() == null) {
      return false;
    }
    var combat = session.stageRoom().combat();
    int alive = Math.addExact(combat.sectorAliveCount(), combat.pendingAliveCount());
    return alive <= spec.requiredMonsterCount();
  }

  private GuardDecision checkBurstRate(
      Database db, Session session, String eventId, long nowMs) {
    evictReplaysIfNeeded(nowMs);
    String rKey = replayKey(session.id(), eventId);
    ReplayCounter counter = replayCounters.computeIfAbsent(rKey, ignored -> new ReplayCounter(nowMs));
    int hits = counter.recordHit(nowMs);
    if (hits > MAX_BURST_PER_WINDOW) {
      Signal sig =
          FairPlayReportBridge.checkProtocolMessage(
              db, session, Scene.STAGE, Scene.STAGE, hits, MAX_BURST_PER_WINDOW);
      return GuardDecision.reject(L016LocationEventCodec.RESULT_RATE_LIMITED, sig);
    }
    return null;
  }

  private GuardDecision attemptClaim(
      Database db,
      Session session,
      String stageId,
      String sectorId,
      L016LocationEventSpec spec,
      int zoneIdx,
      long nowMs) {
    evictClaimsIfNeeded(nowMs);
    String runId = effectiveRunId(session);
    String key = claimKey(runId, stageId, sectorId, spec.eventId());
    ClaimRecord existing = claims.get(key);
    if (existing != null && !isExpired(existing, nowMs)) {
      return handleReplay(db, session, spec.eventId(), nowMs);
    }
    if (existing != null) {
      claims.remove(key, existing);
    }
    ZoneRule zone = spec.zones().get(zoneIdx);
    if (!multiUserConditionMet(runId, stageId, sectorId, spec.eventId(), zoneIdx, zone, session, nowMs)) {
      return GuardDecision.reject(L016LocationEventCodec.RESULT_CONDITION_NOT_MET, Signal.OK);
    }
    long gen = session.stageRoom().combat().sectorEntryGeneration();
    ClaimRecord candidate = new ClaimRecord(key, session.id(), nowMs, gen);
    ClaimRecord prior = claims.putIfAbsent(key, candidate);
    if (prior != null) {
      return handleReplay(db, session, spec.eventId(), nowMs);
    }
    Signal okSignal =
        FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 0L, 1L);
    return GuardDecision.accept(okSignal);
  }

  private GuardDecision handleReplay(Database db, Session session, String eventId, long nowMs) {
    String rKey = replayKey(session.id(), eventId);
    ReplayCounter counter = replayCounters.computeIfAbsent(rKey, ignored -> new ReplayCounter(nowMs));
    int replays = counter.recordPostClaimReplay(nowMs);
    Signal sig =
        FairPlayReportBridge.checkProtocolMessage(
            db, session, Scene.STAGE, Scene.STAGE, replays, MAX_BENIGN_REPLAYS);
    if (replays > MAX_BENIGN_REPLAYS || !sig.allowedEvent()) {
      return GuardDecision.reject(L016LocationEventCodec.RESULT_RATE_LIMITED, sig);
    }
    return GuardDecision.reject(L016LocationEventCodec.RESULT_ALREADY_TRIGGERED, sig);
  }

  private boolean multiUserConditionMet(
      String runId,
      String stageId,
      String sectorId,
      String eventId,
      int zoneIdx,
      ZoneRule zone,
      Session session,
      long nowMs) {
    if (zone.requiredUsers() <= 1) {
      return true;
    }
    evictArrivalsIfNeeded(nowMs);
    String arrivalKey = runId + "|" + stageId + "|" + sectorId + "|" + eventId + "|" + zoneIdx;
    ConcurrentHashMap<String, Long> members =
        arrivalWindows.computeIfAbsent(arrivalKey, ignored -> new ConcurrentHashMap<>());
    members.put(session.id(), nowMs);
    members.entrySet().removeIf(entry -> nowMs - entry.getValue() > ARRIVAL_WINDOW_MS);
    return members.size() >= zone.requiredUsers();
  }

  private static Signal reportPhaseViolation(Database db, Session session, Scene actualScene) {
    return FairPlayReportBridge.checkProtocolMessage(db, session, actualScene, Scene.STAGE, 1L, 0L);
  }

  private static String effectiveRunId(Session session) {
    String runId = session.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return runId;
    }
    return "session:" + session.id();
  }

  private static String claimKey(String runId, String stageId, String sectorId, String eventId) {
    return runId + "|" + stageId + "|" + sectorId + "|" + eventId;
  }

  private static String replayKey(String sessionId, String eventId) {
    return sessionId + "|" + eventId;
  }

  private static boolean isExpired(ClaimRecord record, long nowMs) {
    return nowMs - record.claimedAtMs() > CLAIM_TTL_MS;
  }

  private void evictClaimsIfNeeded(long nowMs) {
    if (claims.size() < MAX_CLAIM_ENTRIES) {
      return;
    }
    claims.entrySet().removeIf(entry -> isExpired(entry.getValue(), nowMs));
    if (claims.size() >= MAX_CLAIM_ENTRIES) {
      claims.clear();
    }
  }

  private void evictReplaysIfNeeded(long nowMs) {
    if (replayCounters.size() < MAX_REPLAY_ENTRIES) {
      return;
    }
    replayCounters
        .entrySet()
        .removeIf(entry -> nowMs - entry.getValue().windowStartMs > REPLAY_WINDOW_MS * 6L);
    if (replayCounters.size() >= MAX_REPLAY_ENTRIES) {
      replayCounters.clear();
    }
  }

  private void evictArrivalsIfNeeded(long nowMs) {
    if (arrivalWindows.size() < MAX_ARRIVAL_ENTRIES) {
      return;
    }
    for (var entry : arrivalWindows.entrySet()) {
      entry.getValue().entrySet().removeIf(m -> nowMs - m.getValue() > ARRIVAL_WINDOW_MS);
    }
    arrivalWindows.entrySet().removeIf(entry -> entry.getValue().isEmpty());
  }
}
