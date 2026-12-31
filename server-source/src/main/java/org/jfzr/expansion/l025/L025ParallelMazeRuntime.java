/* 【模块职责】管理平行迷宫局内成员绑定、RouteSession 状态推进、秘境彩蛋房路由与 BEGIN IMMEDIATE 幂等结算。
 * 【上游入口与下游输出】入图、过扇区与结算逻辑调用运行时状态机；落盘委托 L025ParallelMazeStore 并输出协议所需数值。
 * 【线程模型与不变量】活跃局表采用 ConcurrentHashMap 配合 putIfAbsent 防重绑，单局推进加对象锁；越权角色与未解锁 Boss 通关均强制拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持与 ParallelMazeRules.RouteSession 及超时倍率语义一致，改后跑 L025ParallelMazeRuntimeTest。
 */

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;

public final class L025ParallelMazeRuntime {
  public enum SectorRouteKind { NORMAL, SECRET_BOSS, FINAL_BOSS }

  public record SecretBossConfig(
      String sectorId, int minPoints, double triggerChance, String rewardBundleId) {
    public SecretBossConfig {
      if (sectorId == null || sectorId.isBlank()) {
        throw new IllegalArgumentException("secret boss sectorId must not be blank");
      }
      if (minPoints < 0 || !Double.isFinite(triggerChance)
          || triggerChance < 0.0 || triggerChance > 1.0) {
        throw new IllegalArgumentException("invalid secret boss trigger policy");
      }
      rewardBundleId = rewardBundleId == null ? "" : rewardBundleId;
    }
  }

  public record RunStateSnapshot(
      String runId, Set<Integer> allowedCharacterIds, int step, int mazeTypeKey, String stageId,
      String currentSectorId, long stageHashByParallelMaze, int confirmedPoints, int sectorIndex,
      boolean secretBossTriggered, boolean secretBossCleared, boolean finalBossUnlocked,
      boolean settled, List<String> drawnBuffs) {}

  public record AdvanceResult(
      String runId, SectorRouteKind routeKind, String nextSectorId, int confirmedPoints,
      int sectorIndex, long stageHashByParallelMaze, boolean finalBossUnlocked,
      boolean secretBossTriggered, List<String> drawnBuffs) {}

  public record GrantedDrop(String source, String bundleId, double rewardRate) {}

  public record SettlementResult(
      String runId, int characterId, int mazeTypeKey, int step, boolean cleared,
      boolean duplicateReplay, boolean timedOut, double rewardRate, int confirmedPoints,
      int abilityPointGranted, int totalAbilityPoint, int maxClearStep,
      boolean secretBossCleared, List<GrantedDrop> drops) {}

  private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

  public RunStateSnapshot bindRoute(
      String runId, Set<Integer> allowedCharacterIds, ParallelMazeRules.Route route,
      long startedAtNanos) {
    return bindRoute(runId, allowedCharacterIds, route, startedAtNanos, 0L, null);
  }

  public RunStateSnapshot bindRoute(
      String runId, Set<Integer> allowedCharacterIds, ParallelMazeRules.Route route,
      long startedAtNanos, long stageHashOverride, SecretBossConfig secretBossConfig) {
    requireNonBlank(runId);
    Set<Integer> members = copyValidatedMembers(allowedCharacterIds);
    Objects.requireNonNull(route, "route");
    int mazeTypeKey = resolveMazeTypeKey(route.maze().rules(), route.step());
    long stageHash = resolveStageHash(route, stageHashOverride);
    ActiveRun run = new ActiveRun(
        runId, members, route, mazeTypeKey, stageHash, startedAtNanos,
        route.choices().getFirst().id(), secretBossConfig);
    if (activeRuns.putIfAbsent(runId, run) != null) {
      throw new IllegalStateException("Parallel maze run already bound: " + runId);
    }
    return run.snapshot();
  }

  public RunStateSnapshot getRunSnapshot(String runId) {
    ActiveRun run = activeRuns.get(runId);
    if (run == null) {
      return null;
    }
    synchronized (run) {
      return run.snapshot();
    }
  }

  public long stageHashByParallelMaze(String runId) {
    ActiveRun run = activeRuns.get(runId);
    return run == null ? 0L : run.stageHashByParallelMaze;
  }

  public void unbindRoute(String runId) {
    if (runId != null) {
      activeRuns.remove(runId);
    }
  }

  public AdvanceResult advanceSectorByRank(
      String runId, int characterId, String rankId, RandomGenerator random) {
    validateRunAndChar(runId, characterId);
    Objects.requireNonNull(random, "random");
    ActiveRun run = requireRun(runId);
    requireAuthorizedMember(run, characterId);
    ParallelMazeRules.Rank rank = run.route.maze().rules().ranks().get(rankId);
    if (rank == null || rank.points() == null) {
      throw new IllegalStateException("Unverified parallel maze point source for rank: " + rankId);
    }
    return advanceSector(runId, characterId, rank.points().value(), random);
  }

  public AdvanceResult advanceSectorByRank(
      String runId, int characterId, ParallelMazeRules.Rank rank, RandomGenerator random) {
    Objects.requireNonNull(rank, "rank");
    if (rank.points() == null) {
      throw new IllegalStateException("Unverified parallel maze point source for rank: " + rank.id());
    }
    return advanceSector(runId, characterId, rank.points().value(), random);
  }

  public AdvanceResult advanceSector(
      String runId, int characterId, int gainedPoints, RandomGenerator random) {
    validateRunAndChar(runId, characterId);
    Objects.requireNonNull(random, "random");
    if (gainedPoints < 0) {
      throw new IllegalArgumentException("gainedPoints must be non-negative: " + gainedPoints);
    }
    ActiveRun run = requireRun(runId);
    synchronized (run) {
      requireAuthorizedMember(run, characterId);
      if (run.settled) {
        throw new IllegalStateException("Parallel maze run already settled: " + runId);
      }
      if (run.routeSession.bossEntered()) {
        throw new IllegalStateException("Parallel maze final boss already entered: " + runId);
      }
      int nextPoints = safeAddPoints(run.confirmedPoints, gainedPoints);
      run.confirmedPoints = nextPoints;
      run.sectorIndex++;
      drawAndMergeBuffs(run, random);
      return routeNextSector(run, nextPoints, random);
    }
  }

  public RunStateSnapshot markSecretBossCleared(String runId, int characterId) {
    validateRunAndChar(runId, characterId);
    ActiveRun run = requireRun(runId);
    synchronized (run) {
      requireAuthorizedMember(run, characterId);
      if (run.settled) {
        throw new IllegalStateException("Parallel maze run already settled: " + runId);
      }
      if (!run.secretBossTriggered) {
        throw new IllegalStateException("Secret boss was not triggered for run: " + runId);
      }
      run.secretBossCleared = true;
      return run.snapshot();
    }
  }

  public SettlementResult settleRunAtomic(
      Connection conn, int characterId, String runId, boolean cleared, long nowNanos)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    validateRunAndChar(runId, characterId);
    ActiveRun run = activeRuns.get(runId);
    if (run == null) {
      return replayPersistedOrThrow(conn, characterId, runId);
    }
    RunSnapshotForSettlement snap = captureAndVerifyForSettlement(run, characterId, cleared);
    if (conn.getAutoCommit()) {
      L025ParallelMazeStore.ensureSchema(conn);
    }
    long elapsedNanos = Math.max(0L, nowNanos - snap.startedAtNanos());
    boolean timedOut = snap.route().timedOut(elapsedNanos);
    double rewardRate = cleared ? snap.route().rewardRate(elapsedNanos) : 0.0;
    SettlementResult result = executeTransactionalSettlement(
        conn, characterId, snap, cleared, timedOut, rewardRate, System.currentTimeMillis());
    synchronized (run) {
      run.settled = true;
    }
    return result;
  }

  public static Map<String, Object> buildRoleDynamicOverrides(Connection conn, int characterId)
      throws SQLException {
    return L025ParallelMazeStore.buildRoleDynamicOverrides(conn, characterId);
  }

  public static int resolveMazeTypeKey(ParallelMazeRules rules, int step) {
    Objects.requireNonNull(rules, "rules");
    for (Map.Entry<Integer, ParallelMazeRules.Kind> entry : rules.kinds().entrySet()) {
      if (entry.getValue().steps().contains(step)) {
        return entry.getKey();
      }
    }
    throw new IllegalArgumentException("No maze type configured for step: " + step);
  }

  public static int safeAddPoints(int currentPoints, int gainedPoints) {
    return L025ParallelMazeStore.safeAddCapped(currentPoints, gainedPoints, Integer.MAX_VALUE);
  }

  private SettlementResult replayPersistedOrThrow(
      Connection conn, int characterId, String runId) throws SQLException {
    var persisted = L025ParallelMazeStore.findRunSettlement(conn, characterId, runId);
    if (persisted == null) {
      throw new IllegalStateException("No parallel maze route bound for runId: " + runId);
    }
    return buildReplayResult(conn, persisted);
  }

  private RunSnapshotForSettlement captureAndVerifyForSettlement(
      ActiveRun run, int characterId, boolean cleared) {
    synchronized (run) {
      requireAuthorizedMember(run, characterId);
      if (cleared) {
        int openingPoints = run.route.maze().openingPoints();
        if (run.confirmedPoints < openingPoints
            || !run.finalBossUnlocked
            || !run.routeSession.bossEntered()) {
          throw new IllegalStateException(
              "Cannot settle parallel maze as cleared before reaching final boss: runId="
                  + run.runId + " points=" + run.confirmedPoints + "/" + openingPoints);
        }
      }
      return new RunSnapshotForSettlement(
          run.runId, run.route, run.mazeTypeKey, run.startedAtNanos,
          run.confirmedPoints, run.secretBossCleared, run.secretBossConfig);
    }
  }

  private SettlementResult executeTransactionalSettlement(
      Connection conn, int characterId, RunSnapshotForSettlement snap,
      boolean cleared, boolean timedOut, double rewardRate, long settledAtMillis)
      throws SQLException {
    if (conn.getAutoCommit()) {
      try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        SettlementResult result = settleInsideTransaction(
            conn, characterId, snap, cleared, timedOut, rewardRate, settledAtMillis);
        tx.commit();
        return result;
      }
    }
    Savepoint savepoint = conn.setSavepoint("l025_settle");
    try {
      SettlementResult result = settleInsideTransaction(
          conn, characterId, snap, cleared, timedOut, rewardRate, settledAtMillis);
      conn.releaseSavepoint(savepoint);
      return result;
    } catch (SQLException | RuntimeException ex) {
      conn.rollback(savepoint);
      throw ex;
    }
  }

  private SettlementResult settleInsideTransaction(
      Connection conn, int characterId, RunSnapshotForSettlement snap,
      boolean cleared, boolean timedOut, double rewardRate, long settledAtMillis)
      throws SQLException {
    var record = new L025ParallelMazeStore.RunSettlementRecord(
        characterId, snap.runId(), snap.mazeTypeKey(), snap.route().step(), cleared,
        snap.confirmedPoints(), timedOut, rewardRate, snap.secretBossCleared(), settledAtMillis);
    if (!L025ParallelMazeStore.tryInsertRunSettlement(conn, record)) {
      var persisted = Objects.requireNonNull(
          L025ParallelMazeStore.findRunSettlement(conn, characterId, snap.runId()));
      return buildReplayResult(conn, persisted);
    }
    var current = L025ParallelMazeStore.loadMazeProgress(conn, characterId, snap.mazeTypeKey());
    return applyFirstSettlement(
        conn, characterId, snap, cleared, timedOut, rewardRate, settledAtMillis, current);
  }

  private SettlementResult applyFirstSettlement(
      Connection conn, int characterId, RunSnapshotForSettlement snap,
      boolean cleared, boolean timedOut, double rewardRate, long settledAtMillis,
      L025ParallelMazeStore.MazeProgress current) throws SQLException {
    ParallelMazeRules rules = snap.route().maze().rules();
    int rawGrant = 0;
    if (cleared) {
      rawGrant = timedOut ? rules.latePoints() : rules.clearPoints();
    }
    int newAbility = L025ParallelMazeStore.safeAddCapped(
        current.abilityPoint(), rawGrant, rules.maximumPoints());
    int actualGranted = Math.max(0, newAbility - current.abilityPoint());
    int newMaxStep = cleared
        ? Math.max(current.maxClearStep(), snap.route().step())
        : current.maxClearStep();
    if (cleared) {
      L025ParallelMazeStore.upsertMazeProgress(
          conn, characterId, snap.mazeTypeKey(), newMaxStep, newAbility, settledAtMillis);
    }
    List<GrantedDrop> drops = cleared ? buildClearDrops(snap, rewardRate) : List.of();
    return new SettlementResult(
        snap.runId(), characterId, snap.mazeTypeKey(), snap.route().step(), cleared, false,
        timedOut, rewardRate, snap.confirmedPoints(), actualGranted, newAbility, newMaxStep,
        snap.secretBossCleared(), drops);
  }

  private static SettlementResult buildReplayResult(
      Connection conn, L025ParallelMazeStore.RunSettlementRecord persisted) throws SQLException {
    var progress = L025ParallelMazeStore.loadMazeProgress(
        conn, persisted.characterId(), persisted.mazeTypeKey());
    return new SettlementResult(
        persisted.runId(), persisted.characterId(), persisted.mazeTypeKey(), persisted.step(),
        persisted.cleared(), true, persisted.timedOut(), persisted.rewardRate(),
        persisted.confirmedPoints(), 0, progress.abilityPoint(), progress.maxClearStep(),
        persisted.secretBossCleared(), List.of());
  }

  private static List<GrantedDrop> buildClearDrops(
      RunSnapshotForSettlement snap, double rewardRate) {
    List<GrantedDrop> drops = new ArrayList<>();
    String bossBundle = snap.route().requirements().bossBundle();
    if (bossBundle != null && !bossBundle.isBlank()) {
      drops.add(new GrantedDrop("BOSS", bossBundle, rewardRate));
    }
    if (snap.secretBossCleared() && snap.secretBossConfig() != null
        && !snap.secretBossConfig().rewardBundleId().isBlank()) {
      drops.add(new GrantedDrop("SECRET_BOSS", snap.secretBossConfig().rewardBundleId(), rewardRate));
    }
    return List.copyOf(drops);
  }

  private static AdvanceResult routeNextSector(
      ActiveRun run, int nextPoints, RandomGenerator random) {
    boolean bossThresholdMet = nextPoints >= run.route.maze().openingPoints();
    if (bossThresholdMet && shouldTriggerSecretBoss(run, nextPoints, random)) {
      run.secretBossTriggered = true;
      run.currentSectorId = run.secretBossConfig.sectorId();
      return makeAdvanceResult(run, SectorRouteKind.SECRET_BOSS);
    }
    StageGraph.Sector nextSector = run.routeSession.next(nextPoints, random);
    run.currentSectorId = nextSector.id();
    run.finalBossUnlocked = run.routeSession.bossEntered();
    SectorRouteKind kind = run.finalBossUnlocked ? SectorRouteKind.FINAL_BOSS : SectorRouteKind.NORMAL;
    return makeAdvanceResult(run, kind);
  }

  private static boolean shouldTriggerSecretBoss(
      ActiveRun run, int nextPoints, RandomGenerator random) {
    if (run.secretBossTriggered || run.secretBossConfig == null
        || nextPoints < run.secretBossConfig.minPoints()) {
      return false;
    }
    return random.nextDouble() < run.secretBossConfig.triggerChance();
  }

  private static AdvanceResult makeAdvanceResult(ActiveRun run, SectorRouteKind kind) {
    return new AdvanceResult(
        run.runId, kind, run.currentSectorId, run.confirmedPoints, run.sectorIndex,
        run.stageHashByParallelMaze, run.finalBossUnlocked, run.secretBossTriggered,
        List.copyOf(run.drawnBuffs));
  }

  private static void drawAndMergeBuffs(ActiveRun run, RandomGenerator random) {
    ParallelMazeRules rules = run.route.maze().rules();
    if (rules.buffs().isEmpty()) {
      return;
    }
    for (ParallelMazeRules.Draw draw : rules.drawGroup(random)) {
      for (String buff : draw.buffs()) {
        if (!run.drawnBuffs.contains(buff)) {
          run.drawnBuffs.add(buff);
        }
      }
    }
  }

  private static long resolveStageHash(ParallelMazeRules.Route route, long stageHashOverride) {
    if (stageHashOverride != 0L) {
      return stageHashOverride;
    }
    String source = route.stage() != null && !route.stage().isBlank()
        ? route.stage() : route.maze().id();
    int hash = source == null ? 1 : source.hashCode();
    return hash == 0 ? 1L : Integer.toUnsignedLong(hash);
  }

  private ActiveRun requireRun(String runId) {
    ActiveRun run = activeRuns.get(runId);
    if (run == null) {
      throw new IllegalStateException("No parallel maze route bound for runId: " + runId);
    }
    return run;
  }

  private static void requireAuthorizedMember(ActiveRun run, int characterId) {
    if (!run.allowedCharacterIds.contains(characterId)) {
      throw new SecurityException(
          "Unauthorized character " + characterId + " for parallel maze run: " + run.runId);
    }
  }

  private static Set<Integer> copyValidatedMembers(Set<Integer> allowedCharacterIds) {
    if (allowedCharacterIds == null || allowedCharacterIds.isEmpty()) {
      throw new IllegalArgumentException("allowedCharacterIds must not be empty");
    }
    for (Integer id : allowedCharacterIds) {
      if (id == null || id <= 0) {
        throw new IllegalArgumentException("allowedCharacterIds contains invalid characterId: " + id);
      }
    }
    return Set.copyOf(allowedCharacterIds);
  }

  private static void requireNonBlank(String runId) {
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
  }

  private static void validateRunAndChar(String runId, int characterId) {
    requireNonBlank(runId);
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }

  private record RunSnapshotForSettlement(
      String runId, ParallelMazeRules.Route route, int mazeTypeKey, long startedAtNanos,
      int confirmedPoints, boolean secretBossCleared, SecretBossConfig secretBossConfig) {}

  private static final class ActiveRun {
    final String runId;
    final Set<Integer> allowedCharacterIds;
    final ParallelMazeRules.Route route;
    final ParallelMazeRules.RouteSession routeSession;
    final int mazeTypeKey;
    final long stageHashByParallelMaze;
    final long startedAtNanos;
    final SecretBossConfig secretBossConfig;
    final List<String> drawnBuffs = new ArrayList<>();
    String currentSectorId;
    int confirmedPoints;
    int sectorIndex;
    boolean secretBossTriggered;
    boolean secretBossCleared;
    boolean finalBossUnlocked;
    boolean settled;

    ActiveRun(
        String runId, Set<Integer> allowedCharacterIds, ParallelMazeRules.Route route,
        int mazeTypeKey, long stageHashByParallelMaze, long startedAtNanos,
        String initialSectorId, SecretBossConfig secretBossConfig) {
      this.runId = runId;
      this.allowedCharacterIds = allowedCharacterIds;
      this.route = route;
      this.routeSession = route.openSession();
      this.mazeTypeKey = mazeTypeKey;
      this.stageHashByParallelMaze = stageHashByParallelMaze;
      this.startedAtNanos = startedAtNanos;
      this.currentSectorId = initialSectorId;
      this.secretBossConfig = secretBossConfig;
    }

    RunStateSnapshot snapshot() {
      return new RunStateSnapshot(
          runId, allowedCharacterIds, route.step(), mazeTypeKey, route.stage(),
          currentSectorId, stageHashByParallelMaze, confirmedPoints, sectorIndex,
          secretBossTriggered, secretBossCleared, finalBossUnlocked, settled,
          List.copyOf(drawnBuffs));
    }
  }
}
