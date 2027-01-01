/* 【模块职责】管理平行迷宫局内路线绑定、安全积分推进、秘境彩蛋房路由与单事务幂等通关结算。
 * 【上游入口与下游输出】入图、过扇区与结算逻辑调用运行时状态机；落盘委托 L025ParallelMazeStore 并输出协议所需数值。
 * 【线程模型与不变量】活跃局表采用 ConcurrentHashMap，单局推进加对象锁；积分防溢出且绝不凭道具名猜测分值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持与 ParallelMazeRules.Route 的超时/倍率语义一致，改后跑 L025ParallelMazeRuntimeTest。
 */

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;

public final class L025ParallelMazeRuntime {
  public enum SectorRouteKind {
    NORMAL,
    SECRET_BOSS,
    FINAL_BOSS
  }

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
      String runId, int step, int mazeTypeKey, String stageId, String currentSectorId,
      long stageHashByParallelMaze, int confirmedPoints, int sectorIndex,
      boolean secretBossTriggered, boolean secretBossCleared, boolean finalBossUnlocked,
      List<String> drawnBuffs) {}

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
      String runId, ParallelMazeRules.Route route, long startedAtNanos) {
    return bindRoute(runId, route, startedAtNanos, 0L, null);
  }

  public RunStateSnapshot bindRoute(
      String runId, ParallelMazeRules.Route route, long startedAtNanos,
      long stageHashOverride, SecretBossConfig secretBossConfig) {
    validateRunId(runId);
    Objects.requireNonNull(route, "route");
    int mazeTypeKey = resolveMazeTypeKey(route.maze().rules(), route.step());
    long stageHash = resolveStageHash(route, stageHashOverride);
    String initialSector = route.choices().getFirst().id();
    ActiveRun run = new ActiveRun(
        runId, route, mazeTypeKey, stageHash, startedAtNanos, initialSector, secretBossConfig);
    activeRuns.put(runId, run);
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

  public void unbindRoute(String runId) {
    if (runId != null) {
      activeRuns.remove(runId);
    }
  }

  public AdvanceResult advanceSectorByRank(
      String runId, String rankId, RandomGenerator random) {
    validateRunId(runId);
    Objects.requireNonNull(random, "random");
    ActiveRun run = requireRun(runId);
    ParallelMazeRules.Rank rank = run.route.maze().rules().ranks().get(rankId);
    if (rank == null || rank.points() == null) {
      throw new IllegalStateException("Unverified parallel maze point source for rank: " + rankId);
    }
    return advanceSector(runId, rank.points().value(), random);
  }

  public AdvanceResult advanceSector(String runId, int gainedPoints, RandomGenerator random) {
    validateRunId(runId);
    Objects.requireNonNull(random, "random");
    if (gainedPoints < 0) {
      throw new IllegalArgumentException("gainedPoints must be non-negative: " + gainedPoints);
    }
    ActiveRun run = requireRun(runId);
    synchronized (run) {
      int nextPoints = safeAddPoints(run.confirmedPoints, gainedPoints);
      run.confirmedPoints = nextPoints;
      run.sectorIndex++;
      drawAndMergeBuffs(run, random);
      return routeNextSector(run, nextPoints, random);
    }
  }

  public RunStateSnapshot markSecretBossCleared(String runId) {
    validateRunId(runId);
    ActiveRun run = requireRun(runId);
    synchronized (run) {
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
    validateRunId(runId);
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    ActiveRun run = requireRun(runId);
    RunSnapshotForSettlement snap = captureSettlementSnapshot(run);
    long elapsedNanos = Math.max(0L, nowNanos - snap.startedAtNanos());
    boolean timedOut = snap.route().timedOut(elapsedNanos);
    double rewardRate = cleared ? snap.route().rewardRate(elapsedNanos) : 0.0;
    return executeTransactionalSettlement(
        conn, characterId, snap, cleared, timedOut, rewardRate, System.currentTimeMillis());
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
    if (currentPoints < 0 || gainedPoints < 0) {
      throw new IllegalArgumentException("Points must be non-negative");
    }
    long sum = (long) currentPoints + (long) gainedPoints;
    return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
  }

  private SettlementResult executeTransactionalSettlement(
      Connection conn, int characterId, RunSnapshotForSettlement snap,
      boolean cleared, boolean timedOut, double rewardRate, long settledAtMillis)
      throws SQLException {
    boolean originalAutoCommit = conn.getAutoCommit();
    if (originalAutoCommit) {
      ensureSettlementSchemas(conn);
    }
    Savepoint savepoint = originalAutoCommit ? null : conn.setSavepoint("l025_settle");
    if (originalAutoCommit) {
      conn.setAutoCommit(false);
    }
    try {
      if (!originalAutoCommit) {
        ensureSettlementSchemas(conn);
      }
      SettlementResult result = settleInsideTransaction(
          conn, characterId, snap, cleared, timedOut, rewardRate, settledAtMillis);
      commitOrRelease(conn, originalAutoCommit, savepoint);
      return result;
    } catch (SQLException | RuntimeException ex) {
      rollbackSettlement(conn, originalAutoCommit, savepoint);
      throw ex;
    } finally {
      if (originalAutoCommit) {
        conn.setAutoCommit(true);
      }
    }
  }

  private static void ensureSettlementSchemas(Connection conn) throws SQLException {
    L025ParallelMazeStore.ensureSchema(conn);
    if (!TradeModels.tableExists(conn, "p12_progression_state")) {
      P12WaveStateDao.ensureSchemaTables(conn);
    }
  }

  private SettlementResult settleInsideTransaction(
      Connection conn, int characterId, RunSnapshotForSettlement snap,
      boolean cleared, boolean timedOut, double rewardRate, long settledAtMillis)
      throws SQLException {
    var record = new L025ParallelMazeStore.RunSettlementRecord(
        characterId, snap.runId(), snap.route().step(), snap.confirmedPoints(),
        timedOut, rewardRate, snap.secretBossCleared(), settledAtMillis);
    boolean firstInsert = L025ParallelMazeStore.tryInsertRunSettlement(conn, record);
    var current = L025ParallelMazeStore.loadMazeProgress(conn, characterId, snap.mazeTypeKey());
    if (!firstInsert) {
      return new SettlementResult(
          snap.runId(), characterId, snap.mazeTypeKey(), snap.route().step(), cleared,
          true, timedOut, rewardRate, snap.confirmedPoints(), 0,
          current.abilityPoint(), current.maxClearStep(), snap.secretBossCleared(), List.of());
    }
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
    long capped = Math.min((long) rules.maximumPoints(), (long) current.abilityPoint() + rawGrant);
    int newAbility = (int) capped;
    int granted = Math.max(0, newAbility - current.abilityPoint());
    int newMaxStep = cleared ? Math.max(current.maxClearStep(), snap.route().step()) : current.maxClearStep();
    if (cleared) {
      // l025_parallel_maze_progress.ability_point 记录迷宫累计产出进度（不随升级扣减）；
      // AbilityLedger(p12_progression_state.ability_points) 记录当前可消费余额，同事务记账并随异常同步回滚。
      L025ParallelMazeStore.upsertMazeProgress(
          conn, characterId, snap.mazeTypeKey(), newMaxStep, newAbility, settledAtMillis);
      if (granted > 0) {
        AbilityLedger.grantAbilityPoints(
            conn, characterId, granted, rules.maximumPoints(), "l025_maze:" + snap.runId());
      }
    }
    List<GrantedDrop> drops = cleared ? buildClearDrops(snap, rewardRate) : List.of();
    return new SettlementResult(
        snap.runId(), characterId, snap.mazeTypeKey(), snap.route().step(), cleared, false,
        timedOut, rewardRate, snap.confirmedPoints(), granted, newAbility, newMaxStep,
        snap.secretBossCleared(), drops);
  }

  private static List<GrantedDrop> buildClearDrops(
      RunSnapshotForSettlement snap, double rewardRate) {
    List<GrantedDrop> drops = new ArrayList<>();
    String bossBundle = snap.route().requirements().bossBundle();
    if (bossBundle != null && !bossBundle.isBlank()) {
      drops.add(new GrantedDrop("BOSS", bossBundle, rewardRate));
    }
    if (snap.secretBossCleared() && snap.secretBossConfig() != null) {
      String secretBundle = snap.secretBossConfig().rewardBundleId();
      if (!secretBundle.isBlank()) {
        drops.add(new GrantedDrop("SECRET_BOSS", secretBundle, rewardRate));
      }
    }
    return List.copyOf(drops);
  }

  private static AdvanceResult routeNextSector(
      ActiveRun run, int nextPoints, RandomGenerator random) {
    boolean bossThresholdMet = nextPoints >= run.route.maze().openingPoints();
    if (bossThresholdMet) {
      run.finalBossUnlocked = true;
    }
    if (shouldTriggerSecretBoss(run, nextPoints, bossThresholdMet, random)) {
      run.secretBossTriggered = true;
      run.currentSectorId = run.secretBossConfig.sectorId();
      return makeAdvanceResult(run, SectorRouteKind.SECRET_BOSS);
    }
    StageGraph.Sector nextSector = run.route.next(nextPoints, random);
    run.currentSectorId = nextSector.id();
    SectorRouteKind kind = bossThresholdMet ? SectorRouteKind.FINAL_BOSS : SectorRouteKind.NORMAL;
    return makeAdvanceResult(run, kind);
  }

  private static boolean shouldTriggerSecretBoss(
      ActiveRun run, int nextPoints, boolean bossThresholdMet, RandomGenerator random) {
    if (!bossThresholdMet || run.secretBossTriggered || run.secretBossConfig == null) {
      return false;
    }
    if (nextPoints < run.secretBossConfig.minPoints()) {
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

  private static void commitOrRelease(
      Connection conn, boolean originalAutoCommit, Savepoint savepoint) throws SQLException {
    if (originalAutoCommit) {
      conn.commit();
      return;
    }
    if (savepoint != null) {
      conn.releaseSavepoint(savepoint);
    }
  }

  private static void rollbackSettlement(
      Connection conn, boolean originalAutoCommit, Savepoint savepoint) throws SQLException {
    if (originalAutoCommit) {
      conn.rollback();
      return;
    }
    if (savepoint != null) {
      conn.rollback(savepoint);
    }
  }

  private static long resolveStageHash(ParallelMazeRules.Route route, long stageHashOverride) {
    if (stageHashOverride != 0L) {
      return stageHashOverride;
    }
    int hash = route.stage().hashCode();
    return hash == 0 ? 1L : Integer.toUnsignedLong(hash);
  }

  private ActiveRun requireRun(String runId) {
    ActiveRun run = activeRuns.get(runId);
    if (run == null) {
      throw new IllegalStateException("No parallel maze route bound for runId: " + runId);
    }
    return run;
  }

  private static RunSnapshotForSettlement captureSettlementSnapshot(ActiveRun run) {
    synchronized (run) {
      return new RunSnapshotForSettlement(
          run.runId, run.route, run.mazeTypeKey, run.startedAtNanos,
          run.confirmedPoints, run.secretBossCleared, run.secretBossConfig);
    }
  }

  private static void validateRunId(String runId) {
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
  }

  private record RunSnapshotForSettlement(
      String runId, ParallelMazeRules.Route route, int mazeTypeKey, long startedAtNanos,
      int confirmedPoints, boolean secretBossCleared, SecretBossConfig secretBossConfig) {}

  private static final class ActiveRun {
    final String runId;
    final ParallelMazeRules.Route route;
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

    ActiveRun(
        String runId, ParallelMazeRules.Route route, int mazeTypeKey,
        long stageHashByParallelMaze, long startedAtNanos, String initialSectorId,
        SecretBossConfig secretBossConfig) {
      this.runId = runId;
      this.route = route;
      this.mazeTypeKey = mazeTypeKey;
      this.stageHashByParallelMaze = stageHashByParallelMaze;
      this.startedAtNanos = startedAtNanos;
      this.currentSectorId = initialSectorId;
      this.secretBossConfig = secretBossConfig;
    }

    RunStateSnapshot snapshot() {
      return new RunStateSnapshot(
          runId, route.step(), mazeTypeKey, route.stage(), currentSectorId,
          stageHashByParallelMaze, confirmedPoints, sectorIndex, secretBossTriggered,
          secretBossCleared, finalBossUnlocked, List.copyOf(drawnBuffs));
    }
  }
}
