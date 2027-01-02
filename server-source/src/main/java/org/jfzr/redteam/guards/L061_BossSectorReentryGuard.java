// 【模块职责】提供 L061 领主扇区已结算防重进锁、切图/重置门禁与按单局领主维度限流的掉落/经验守卫胶囊。
// 【上游入口与下游输出】供 StageSectorProgress、StageWaveRuntime、StageSectorRouter、MonsterDropGeneration 与 MonsterExperienceDao 单行接入。
// 【线程模型与不变量】纯内存并发安全且无阻塞 I/O 与额外数据库锁；按 run_id 淘汰并设容量上限，满足 Netty 事件循环单写约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更判定逻辑后须运行 build.py、L061_BossReentryFarmTest 与 test.py --skip-probes。
package org.jfzr.redteam.guards;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.session.Session;

public final class L061_BossSectorReentryGuard {
  public static final int DEFAULT_BOSS_QUOTA_CAP = 1;
  public static final int DEFAULT_MAX_TRACKED_RUNS = 4096;

  private static final L061_BossSectorReentryGuard DEFAULT_INSTANCE =
      new L061_BossSectorReentryGuard(DEFAULT_MAX_TRACKED_RUNS);

  public enum ReasonCode {
    ALLOWED,
    INVALID_IDENTITY,
    BOSS_SECTOR_SETTLED_LOCKED,
    BOSS_REENTRY_RESET_DENIED,
    BOSS_RUN_LOOT_CAP_REACHED,
    BOSS_RUN_EXP_CAP_REACHED
  }

  public record Decision(
      boolean allowed, ReasonCode reasonCode, String detail, int usedCount, int cap) {
    public boolean isAllowed() {
      return allowed;
    }

    public boolean isDenied() {
      return !allowed;
    }

    public static Decision allow(String detail, int usedCount, int cap) {
      return new Decision(true, ReasonCode.ALLOWED, detail, usedCount, cap);
    }

    public static Decision deny(ReasonCode reasonCode, String detail, int usedCount, int cap) {
      return new Decision(false, reasonCode, detail, usedCount, cap);
    }
  }

  private record RunKey(long characterId, String runId) {}

  private record SectorKey(String stageId, String sectorId) {}

  private record BossQuotaKey(String sectorId, String bossNpcId) {}

  private static final class RunState {
    final Set<SectorKey> settledBossSectors = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<BossQuotaKey, AtomicInteger> lootCounts = new ConcurrentHashMap<>();
    final ConcurrentHashMap<BossQuotaKey, AtomicInteger> expCounts = new ConcurrentHashMap<>();
  }

  private final int maxTrackedRuns;
  private final ConcurrentHashMap<RunKey, RunState> runs = new ConcurrentHashMap<>();
  private final ConcurrentLinkedQueue<RunKey> insertionOrder = new ConcurrentLinkedQueue<>();

  public L061_BossSectorReentryGuard() {
    this(DEFAULT_MAX_TRACKED_RUNS);
  }

  public L061_BossSectorReentryGuard(int maxTrackedRuns) {
    if (maxTrackedRuns <= 0) {
      throw new IllegalArgumentException("maxTrackedRuns must be positive");
    }
    this.maxTrackedRuns = maxTrackedRuns;
  }

  public static L061_BossSectorReentryGuard defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  // --- Static 1-line wiring entrypoints backed by DEFAULT_INSTANCE ---

  public static boolean lockSettledBossSector(Session session) {
    if (session == null) {
      return false;
    }
    return DEFAULT_INSTANCE.lockSettledBossSector(
        session.characterId(),
        session.dungeonRunId(),
        session.currentStage(),
        session.combatSector());
  }

  public static Decision evaluateSectorPassage(
      Session session, boolean currentIsBossSector, boolean settlementDone) {
    if (session == null) {
      return Decision.deny(ReasonCode.INVALID_IDENTITY, "session is null", 0, 0);
    }
    return DEFAULT_INSTANCE.evaluateSectorPassage(
        session.characterId(),
        session.dungeonRunId(),
        session.currentStage(),
        session.combatSector(),
        currentIsBossSector,
        settlementDone,
        null);
  }

  public static Decision evaluateReentryReset(
      Session session, String stageId, String targetSectorId, boolean targetIsBossSector) {
    if (session == null) {
      return Decision.deny(ReasonCode.INVALID_IDENTITY, "session is null", 0, 0);
    }
    return DEFAULT_INSTANCE.evaluateReentryReset(
        session.characterId(),
        session.dungeonRunId(),
        stageId,
        targetSectorId,
        targetIsBossSector);
  }

  public static Decision tryConsumeBossLoot(
      long characterId, String runId, String sectorId, String bossNpcId) {
    return DEFAULT_INSTANCE.tryConsumeBossLootQuota(
        characterId, runId, sectorId, bossNpcId, DEFAULT_BOSS_QUOTA_CAP);
  }

  public static Decision tryConsumeBossExp(
      long characterId, String runId, String sectorId, String bossNpcId) {
    return DEFAULT_INSTANCE.tryConsumeBossExpQuota(
        characterId, runId, sectorId, bossNpcId, DEFAULT_BOSS_QUOTA_CAP);
  }

  public static void clearRun(Session session) {
    if (session == null) {
      return;
    }
    DEFAULT_INSTANCE.clearRun(session.characterId(), session.dungeonRunId());
  }

  // --- Instance API ---

  public boolean lockSettledBossSector(
      long characterId, String runId, String stageId, String sectorId) {
    if (characterId <= 0 || isBlank(runId) || isBlank(stageId) || isBlank(sectorId)) {
      return false;
    }
    RunKey runKey = new RunKey(characterId, runId.trim());
    RunState state = getOrCreateRunState(runKey);
    return state.settledBossSectors.add(new SectorKey(stageId.trim(), sectorId.trim()));
  }

  public boolean isBossSectorSettled(
      long characterId, String runId, String stageId, String sectorId) {
    if (characterId <= 0 || isBlank(runId) || isBlank(stageId) || isBlank(sectorId)) {
      return false;
    }
    RunState state = runs.get(new RunKey(characterId, runId.trim()));
    if (state == null) {
      return false;
    }
    return state.settledBossSectors.contains(new SectorKey(stageId.trim(), sectorId.trim()));
  }

  public Decision evaluateSectorPassage(
      long characterId,
      String runId,
      String stageId,
      String currentSectorId,
      boolean currentIsBossSector,
      boolean settlementDone,
      String targetSectorId) {
    if (characterId <= 0 || isBlank(runId) || isBlank(stageId) || isBlank(currentSectorId)) {
      return Decision.deny(ReasonCode.INVALID_IDENTITY, "invalid passage identity", 0, 0);
    }
    boolean currentLocked = isBossSectorSettled(characterId, runId, stageId, currentSectorId);
    if (currentIsBossSector && (settlementDone || currentLocked)) {
      return Decision.deny(
          ReasonCode.BOSS_SECTOR_SETTLED_LOCKED,
          "retreat blocked from settled boss sector " + currentSectorId.trim(),
          1,
          1);
    }
    if (!isBlank(targetSectorId)
        && isBossSectorSettled(characterId, runId, stageId, targetSectorId)) {
      return Decision.deny(
          ReasonCode.BOSS_SECTOR_SETTLED_LOCKED,
          "reentry blocked into settled boss sector " + targetSectorId.trim(),
          1,
          1);
    }
    return Decision.allow("sector passage allowed", 0, 1);
  }

  public Decision evaluateReentryReset(
      long characterId,
      String runId,
      String stageId,
      String targetSectorId,
      boolean targetIsBossSector) {
    if (characterId <= 0 || isBlank(runId) || isBlank(stageId) || isBlank(targetSectorId)) {
      return Decision.deny(ReasonCode.INVALID_IDENTITY, "invalid reentry identity", 0, 0);
    }
    boolean settled = isBossSectorSettled(characterId, runId, stageId, targetSectorId);
    if (settled) {
      return Decision.deny(
          ReasonCode.BOSS_REENTRY_RESET_DENIED,
          "settlement reset denied for settled boss sector "
              + targetSectorId.trim()
              + " (targetIsBossSector="
              + targetIsBossSector
              + ")",
          1,
          1);
    }
    return Decision.allow("sector reset allowed", 0, 1);
  }

  public Decision tryConsumeBossLootQuota(
      long characterId, String runId, String sectorId, String bossNpcId) {
    return tryConsumeBossLootQuota(
        characterId, runId, sectorId, bossNpcId, DEFAULT_BOSS_QUOTA_CAP);
  }

  public Decision tryConsumeBossLootQuota(
      long characterId, String runId, String sectorId, String bossNpcId, int maxGrants) {
    return consumeQuota(
        characterId,
        runId,
        sectorId,
        bossNpcId,
        maxGrants,
        true,
        ReasonCode.BOSS_RUN_LOOT_CAP_REACHED);
  }

  public Decision tryConsumeBossExpQuota(
      long characterId, String runId, String sectorId, String bossNpcId) {
    return tryConsumeBossExpQuota(
        characterId, runId, sectorId, bossNpcId, DEFAULT_BOSS_QUOTA_CAP);
  }

  public Decision tryConsumeBossExpQuota(
      long characterId, String runId, String sectorId, String bossNpcId, int maxGrants) {
    return consumeQuota(
        characterId,
        runId,
        sectorId,
        bossNpcId,
        maxGrants,
        false,
        ReasonCode.BOSS_RUN_EXP_CAP_REACHED);
  }

  public void clearRun(long characterId, String runId) {
    if (characterId <= 0 || isBlank(runId)) {
      return;
    }
    runs.remove(new RunKey(characterId, runId.trim()));
  }

  public void clearAll() {
    runs.clear();
    insertionOrder.clear();
  }

  public int trackedRunCount() {
    return runs.size();
  }

  private Decision consumeQuota(
      long characterId,
      String runId,
      String sectorId,
      String bossNpcId,
      int maxGrants,
      boolean isLoot,
      ReasonCode deniedCode) {
    if (characterId <= 0
        || isBlank(runId)
        || isBlank(sectorId)
        || isBlank(bossNpcId)
        || maxGrants <= 0) {
      return Decision.deny(ReasonCode.INVALID_IDENTITY, "invalid boss quota parameters", 0, 0);
    }
    RunKey runKey = new RunKey(characterId, runId.trim());
    RunState state = getOrCreateRunState(runKey);
    BossQuotaKey quotaKey = new BossQuotaKey(sectorId.trim(), bossNpcId.trim());
    ConcurrentHashMap<BossQuotaKey, AtomicInteger> table =
        isLoot ? state.lootCounts : state.expCounts;
    AtomicInteger counter = table.computeIfAbsent(quotaKey, ignored -> new AtomicInteger(0));
    int acquired = incrementIfBelowCap(counter, maxGrants);
    if (acquired < 0) {
      return Decision.deny(
          deniedCode,
          "boss quota exhausted for " + quotaKey.sectorId() + "/" + quotaKey.bossNpcId(),
          counter.get(),
          maxGrants);
    }
    return Decision.allow(
        "boss quota granted for " + quotaKey.sectorId() + "/" + quotaKey.bossNpcId(),
        acquired,
        maxGrants);
  }

  private static int incrementIfBelowCap(AtomicInteger counter, int cap) {
    while (true) {
      int current = counter.get();
      if (current >= cap) {
        return -1;
      }
      if (counter.compareAndSet(current, current + 1)) {
        return current + 1;
      }
    }
  }

  private RunState getOrCreateRunState(RunKey runKey) {
    RunState existing = runs.get(runKey);
    if (existing != null) {
      return existing;
    }
    boolean[] created = new boolean[] {false};
    RunState state =
        runs.computeIfAbsent(
            runKey,
            key -> {
              created[0] = true;
              insertionOrder.add(key);
              return new RunState();
            });
    if (created[0]) {
      evictOverflowRuns(runKey);
    }
    return state;
  }

  private void evictOverflowRuns(RunKey protectedKey) {
    int attempts = 0;
    while (runs.size() > maxTrackedRuns && attempts < maxTrackedRuns * 2) {
      RunKey oldest = insertionOrder.poll();
      attempts++;
      if (oldest == null) {
        return;
      }
      if (!oldest.equals(protectedKey)) {
        runs.remove(oldest);
      }
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
