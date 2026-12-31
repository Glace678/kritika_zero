/* 【模块职责】维护平行迷宫局内路线绑定、安全防溢出积分推进、秘境 Boss 彩蛋判定与原子幂等结算。
 * 【上游入口与下游输出】入图/过扇区/结算调用本运行时；下游读写 L025ParallelMazeStore_PR1403 并复用 ParallelMazeRules。
 * 【线程模型与不变量】ConcurrentHashMap 配合单局锁串行推进；不猜测道具积分，结算单事务提交并按 (character_id, run_id) 幂等。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更推进或结算规则后运行 build.py 与 L025ParallelMazeRuntimeTest。
 */

package org.jfzr.expansion.l025;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;

public final class L025ParallelMazeRuntime_PR1403 {
  public enum SectorType { NORMAL, SECRET_BOSS, FINAL_BOSS }

  public enum DropSource { FINAL_BOSS, SECRET_BOSS }

  public record SecretBossPolicy(
      int triggerMinPoints, double triggerChance, String sectorSuffix, String dropBundleId) {
    public SecretBossPolicy {
      if (triggerMinPoints < 0 || !Double.isFinite(triggerChance)
          || triggerChance < 0.0 || triggerChance > 1.0) {
        throw new IllegalArgumentException("Invalid secret boss trigger policy");
      }
      if (sectorSuffix == null || sectorSuffix.isBlank()) {
        throw new IllegalArgumentException("sectorSuffix must not be blank");
      }
      dropBundleId = dropBundleId == null ? "" : dropBundleId;
    }

    public static SecretBossPolicy defaults() {
      return new SecretBossPolicy(0, 0.15, "_SECRET_BOSS", "");
    }
  }

  public record DropGrant(String bundleId, double rewardRate, DropSource source) {}

  public record AdvanceResult(
      String runId, SectorType sectorType, String sectorId, long stageHashByParallelMaze,
      int confirmedPoints, int openingPoints, int sectorsCleared,
      boolean secretBossTriggered, boolean bossUnlocked, List<String> drawnBuffs) {
    public AdvanceResult {
      drawnBuffs = List.copyOf(drawnBuffs);
    }
  }

  public record RunSnapshot(
      String runId, int ownerCharacterId, int mazeTypeKey, int step, String stageId,
      String currentSectorId, long stageHashByParallelMaze, int confirmedPoints,
      int openingPoints, int sectorsCleared, boolean secretBossTriggered,
      boolean secretBossCleared, boolean bossUnlocked) {}

  public record SettlementResult(
      int characterId, String runId, int mazeTypeKey, int step, boolean cleared,
      boolean newlySettled, int confirmedPoints, boolean timedOut, double rewardRate,
      int abilityPointGranted, int totalAbilityPoint, int maxClearStep,
      boolean secretBossCleared, List<DropGrant> drops) {
    public SettlementResult {
      drops = List.copyOf(drops);
    }
  }

  private static final class ActiveRun {
    final String runId;
    final int ownerCharacterId;
    final int mazeTypeKey;
    final ParallelMazeRules.Route route;
    final long startedAtNanos;
    final long stageHashByParallelMaze;
    final Set<Integer> settledCharacters = new HashSet<>();
    int confirmedPoints;
    int sectorsCleared;
    String currentSectorId;
    boolean secretBossTriggered;
    boolean secretBossCleared;
    boolean bossUnlocked;

    ActiveRun(String runId, int ownerCharacterId, int mazeTypeKey,
        ParallelMazeRules.Route route, long startedAtNanos) {
      this.runId = runId;
      this.ownerCharacterId = ownerCharacterId;
      this.mazeTypeKey = mazeTypeKey;
      this.route = route;
      this.startedAtNanos = startedAtNanos;
      this.stageHashByParallelMaze = computeStageHash(route.stage(), route.maze().id());
      this.currentSectorId = route.choices().getFirst().id();
    }

    RunSnapshot snapshot() {
      return new RunSnapshot(
          runId, ownerCharacterId, mazeTypeKey, route.step(), route.stage(), currentSectorId,
          stageHashByParallelMaze, confirmedPoints, route.maze().openingPoints(), sectorsCleared,
          secretBossTriggered, secretBossCleared, bossUnlocked);
    }
  }

  private final L025ParallelMazeStore_PR1403 store;
  private final SecretBossPolicy secretBossPolicy;
  private final ConcurrentHashMap<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

  public L025ParallelMazeRuntime_PR1403(L025ParallelMazeStore_PR1403 store) {
    this(store, SecretBossPolicy.defaults());
  }

  public L025ParallelMazeRuntime_PR1403(L025ParallelMazeStore_PR1403 store, SecretBossPolicy secretBossPolicy) {
    this.store = Objects.requireNonNull(store, "store");
    this.secretBossPolicy = Objects.requireNonNull(secretBossPolicy, "secretBossPolicy");
  }

  public RunSnapshot bindRun(
      String runId, int ownerCharacterId, ParallelMazeRules.Route route, long startedAtNanos) {
    requireRunId(runId);
    if (ownerCharacterId <= 0) {
      throw new IllegalArgumentException("ownerCharacterId must be positive");
    }
    Objects.requireNonNull(route, "route");
    int mazeTypeKey = resolveMazeTypeKey(route.maze().rules(), route.step());
    ActiveRun created = new ActiveRun(runId, ownerCharacterId, mazeTypeKey, route, startedAtNanos);
    if (activeRuns.putIfAbsent(runId, created) != null) {
      throw new IllegalStateException("Maze run already bound: " + runId);
    }
    return created.snapshot();
  }

  public RunSnapshot getRunSnapshot(String runId) {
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

  public void unbindRun(String runId) {
    if (runId != null) {
      activeRuns.remove(runId);
    }
  }

  /** Uses only XML-verified Rank.points(), never guessing points from item names. */
  public AdvanceResult advanceSectorByRank(
      String runId, ParallelMazeRules.Rank rank, RandomGenerator random) {
    Objects.requireNonNull(rank, "rank");
    int verifiedPoints = rank.points() == null ? 0 : rank.points().value();
    return advanceSector(runId, verifiedPoints, random);
  }

  public AdvanceResult advanceSector(String runId, int gainedPoints, RandomGenerator random) {
    requireRunId(runId);
    Objects.requireNonNull(random, "random");
    if (gainedPoints < 0) {
      throw new IllegalArgumentException("gainedPoints must not be negative");
    }
    ActiveRun run = requireActiveRun(runId);
    synchronized (run) {
      int nextPoints = L025ParallelMazeStore_PR1403.safeAddCapped(
          run.confirmedPoints, gainedPoints, Integer.MAX_VALUE);
      run.confirmedPoints = nextPoints;
      run.sectorsCleared++;
      int openingPoints = run.route.maze().openingPoints();
      SectorType sectorType = selectNextSector(run, nextPoints, openingPoints, random);
      List<String> drawnBuffs = drawSectorBuffs(run.route.maze().rules(), random);
      return new AdvanceResult(
          run.runId, sectorType, run.currentSectorId, run.stageHashByParallelMaze,
          run.confirmedPoints, openingPoints, run.sectorsCleared,
          run.secretBossTriggered, run.bossUnlocked, drawnBuffs);
    }
  }

  private SectorType selectNextSector(
      ActiveRun run, int nextPoints, int openingPoints, RandomGenerator random) {
    if (nextPoints >= openingPoints) {
      StageGraph.Sector boss = run.route.next(nextPoints, random);
      run.currentSectorId = boss.id();
      run.bossUnlocked = true;
      return SectorType.FINAL_BOSS;
    }
    if (shouldTriggerSecretBoss(run, nextPoints, openingPoints, random)) {
      run.secretBossTriggered = true;
      run.currentSectorId = run.route.boss().id() + secretBossPolicy.sectorSuffix();
      return SectorType.SECRET_BOSS;
    }
    StageGraph.Sector normal = run.route.next(nextPoints, random);
    run.currentSectorId = normal.id();
    return SectorType.NORMAL;
  }

  public void markSecretBossCleared(String runId) {
    ActiveRun run = requireActiveRun(runId);
    synchronized (run) {
      if (!run.secretBossTriggered) {
        throw new IllegalStateException("Secret boss was not triggered for run: " + runId);
      }
      run.secretBossCleared = true;
    }
  }

  public SettlementResult settleRunAtomic(
      Connection conn, int characterId, String runId, boolean cleared, long completedAtNanos)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    requireRunId(runId);
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    store.ensureSchema(conn);
    var existing = store.findSettlement(conn, characterId, runId);
    if (existing != null) {
      return buildReplayResult(conn, existing);
    }
    ActiveRun run = requireActiveRun(runId);
    synchronized (run) {
      if (run.settledCharacters.contains(characterId)) {
        return buildReplayResult(
            conn, Objects.requireNonNull(store.findSettlement(conn, characterId, runId)));
      }
      return executeSettlementTxn(conn, run, characterId, cleared, completedAtNanos);
    }
  }

  public Map<String, Object> buildRoleDynamicOverrides(Connection conn, int characterId)
      throws SQLException {
    return store.buildRoleDynamicOverrides(conn, characterId);
  }

  private SettlementResult executeSettlementTxn(
      Connection conn, ActiveRun run, int characterId, boolean cleared, long completedAtNanos)
      throws SQLException {
    long elapsedNanos = Math.max(0L, completedAtNanos - run.startedAtNanos);
    boolean timedOut = run.route.timedOut(elapsedNanos);
    double rewardRate = cleared ? run.route.rewardRate(elapsedNanos) : 0.0;
    ParallelMazeRules rules = run.route.maze().rules();
    int abilityGranted = 0;
    if (cleared) {
      abilityGranted = timedOut ? rules.latePoints() : rules.clearPoints();
    }
    long nowMs = System.currentTimeMillis();
    var record = new L025ParallelMazeStore_PR1403.SettlementRecord(
        characterId, run.runId, run.route.step(), run.confirmedPoints,
        timedOut, rewardRate, run.secretBossCleared, nowMs);
    boolean manageTxn = conn.getAutoCommit();
    if (manageTxn) {
      conn.setAutoCommit(false);
    }
    try {
      return commitOrReplay(conn, run, record, cleared, abilityGranted, rules, manageTxn);
    } catch (SQLException | RuntimeException ex) {
      rollbackQuietly(conn, manageTxn, ex);
      throw ex;
    } finally {
      if (manageTxn) {
        conn.setAutoCommit(true);
      }
    }
  }

  private SettlementResult commitOrReplay(
      Connection conn, ActiveRun run, L025ParallelMazeStore_PR1403.SettlementRecord record,
      boolean cleared, int abilityGranted, ParallelMazeRules rules, boolean manageTxn)
      throws SQLException {
    if (!store.insertSettlementIdempotent(conn, record)) {
      if (manageTxn) {
        conn.rollback();
      }
      return buildReplayResult(conn, Objects.requireNonNull(
          store.findSettlement(conn, record.characterId(), run.runId)));
    }
    var progress = persistProgressOnClear(
        conn, run, record.characterId(), cleared, abilityGranted, rules, record.settledAt());
    if (manageTxn) {
      conn.commit();
    }
    run.settledCharacters.add(record.characterId());
    List<DropGrant> drops = collectClearDrops(run, cleared, record.rewardRate());
    int totalAbility = progress == null ? 0 : progress.abilityPoint();
    int maxStep = progress == null ? 0 : progress.maxClearStep();
    return new SettlementResult(
        record.characterId(), run.runId, run.mazeTypeKey, run.route.step(), cleared, true,
        run.confirmedPoints, record.timedOut(), record.rewardRate(), abilityGranted,
        totalAbility, maxStep, run.secretBossCleared, drops);
  }

  private L025ParallelMazeStore_PR1403.MazeProgress persistProgressOnClear(
      Connection conn, ActiveRun run, int characterId, boolean cleared,
      int abilityGranted, ParallelMazeRules rules, long nowMs) throws SQLException {
    if (!cleared) {
      return store.loadMazeProgressForType(conn, characterId, run.mazeTypeKey);
    }
    return store.upsertMazeProgress(
        conn, characterId, run.mazeTypeKey, run.route.step(),
        abilityGranted, rules.maximumPoints(), nowMs);
  }

  private SettlementResult buildReplayResult(
      Connection conn, L025ParallelMazeStore_PR1403.SettlementRecord persisted) throws SQLException {
    ActiveRun run = activeRuns.get(persisted.runId());
    int mazeTypeKey = run == null ? -1 : run.mazeTypeKey;
    int totalAbility = 0;
    int maxStep = 0;
    if (mazeTypeKey >= 0) {
      var progress = store.loadMazeProgressForType(conn, persisted.characterId(), mazeTypeKey);
      if (progress != null) {
        totalAbility = progress.abilityPoint();
        maxStep = progress.maxClearStep();
      }
    }
    return new SettlementResult(
        persisted.characterId(), persisted.runId(), mazeTypeKey, persisted.step(),
        persisted.rewardRate() > 0.0, false, persisted.confirmedPoints(), persisted.timedOut(),
        persisted.rewardRate(), 0, totalAbility, maxStep, persisted.secretBossCleared(), List.of());
  }

  private List<DropGrant> collectClearDrops(ActiveRun run, boolean cleared, double rewardRate) {
    if (!cleared) {
      return List.of();
    }
    List<DropGrant> drops = new ArrayList<>();
    String bossBundle = run.route.requirements().bossBundle();
    if (bossBundle != null && !bossBundle.isBlank()) {
      drops.add(new DropGrant(bossBundle, rewardRate, DropSource.FINAL_BOSS));
    }
    if (run.secretBossCleared) {
      String secretBundle =
          secretBossPolicy.dropBundleId().isBlank() ? bossBundle : secretBossPolicy.dropBundleId();
      if (secretBundle != null && !secretBundle.isBlank()) {
        drops.add(new DropGrant(secretBundle, rewardRate, DropSource.SECRET_BOSS));
      }
    }
    return drops;
  }

  private boolean shouldTriggerSecretBoss(
      ActiveRun run, int nextPoints, int openingPoints, RandomGenerator random) {
    if (run.secretBossTriggered || secretBossPolicy.triggerChance() <= 0.0) {
      return false;
    }
    int threshold = secretBossPolicy.triggerMinPoints() > 0
        ? secretBossPolicy.triggerMinPoints()
        : Math.max(1, openingPoints / 2);
    return nextPoints >= threshold && random.nextDouble() < secretBossPolicy.triggerChance();
  }

  private static List<String> drawSectorBuffs(ParallelMazeRules rules, RandomGenerator random) {
    List<String> out = new ArrayList<>();
    for (ParallelMazeRules.Draw draw : rules.drawGroup(random)) {
      for (String buff : draw.buffs()) {
        if (!out.contains(buff)) {
          out.add(buff);
        }
      }
    }
    return out;
  }

  public static int resolveMazeTypeKey(ParallelMazeRules rules, int step) {
    Objects.requireNonNull(rules, "rules");
    for (Map.Entry<Integer, ParallelMazeRules.Kind> entry : rules.kinds().entrySet()) {
      if (entry.getValue().steps().contains(step)) {
        return entry.getKey();
      }
    }
    throw new IllegalArgumentException("Unconfigured maze step for MazeTypeInfos: " + step);
  }

  private static long computeStageHash(String stageId, String mazeId) {
    String source = stageId != null && !stageId.isBlank() ? stageId : mazeId;
    int hash = source == null ? 1 : source.hashCode();
    return Integer.toUnsignedLong(hash == 0 ? 1 : hash);
  }

  private ActiveRun requireActiveRun(String runId) {
    ActiveRun run = activeRuns.get(runId);
    if (run == null) {
      throw new IllegalStateException("Maze run is not bound: " + runId);
    }
    return run;
  }

  private static void requireRunId(String runId) {
    if (runId == null || runId.isBlank()) {
      throw new IllegalArgumentException("runId must not be blank");
    }
  }

  private static void rollbackQuietly(Connection conn, boolean manageTxn, Exception primary) {
    if (!manageTxn) {
      return;
    }
    try {
      conn.rollback();
    } catch (SQLException rollbackEx) {
      primary.addSuppressed(rollbackEx);
    }
  }
}
