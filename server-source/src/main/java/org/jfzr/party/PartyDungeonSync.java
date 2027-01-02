// 【模块职责】管理组队副本共享波次、怪物血量、队员血蓝快照、按拾取规则分配掉落及成员位置/城镇同步。
// 【上游入口与下游输出】PartyRuntimeService 开本时创建实例；战斗/掉落侧调用更新并通过监听器与 0x05C5/0x56A4 广播。
// 【线程模型与不变量】所有实例变更受 synchronized 保护；怪物血量夹紧于 [0,maxHp]，掉落 ID 幂等防重复分配。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在此直接发放背包物品；实际入库由结算服务按 DropAssignment 执行。

package org.jfzr.party;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;
import org.jfzr.world.stage.WaveDependencies;

/** Shared dungeon run state and loot-rule coordinator for multi-player parties. */
public final class PartyDungeonSync {
  public record MonsterHpSnapshot(int monsterSerial, long hp, long maxHp, boolean dead) {}

  public record MemberVitals(int characterId, long hp, long maxHp, int mp, int maxMp) {}

  public record DropAssignment(
      String dropId,
      String itemId,
      int quantity,
      int ownerCharId,
      LootRule rule,
      boolean freeForAll) {}

  public record SessionActivityDigest(
      long receivedFrames,
      int combatHits,
      String combatSector,
      int clearedSectorCount) {
    public SessionActivityDigest {
      combatSector = combatSector == null ? "" : combatSector;
    }
  }

  public record RunSnapshot(
      String runId,
      int partySerial,
      String stageId,
      String sectorId,
      int difficulty,
      int parallelMazeStep,
      int waveIndex,
      boolean completed,
      LootRule lootRule,
      Map<Integer, MonsterHpSnapshot> monsters,
      Map<Integer, MemberVitals> memberVitals,
      List<DropAssignment> drops) {}

  public record MazeRunSnapshot(
      String runId,
      int partySerial,
      String mazeStageId,
      String branchStageId,
      int parallelMazeStep,
      int currentStageIndex,
      String currentSectorId,
      int stageHashByParallelMaze,
      int confirmedPoints,
      int openingPoints,
      boolean bossUnlocked,
      List<String> selectedBuffs,
      List<String> candidateNextSectors,
      long startedAtMs,
      boolean completed,
      boolean cleared,
      double rewardRate) {}

  /**
   * Standard upstream dungeon lifecycle hook. All callbacks are strictly invoked outside
   * {@code synchronized(PartyState)} and {@code synchronized(PartyDungeonSync)} locks so upstream
   * stage routers can safely bind {@code Session.dungeonRunId} or call back into party APIs.
   */
  public interface DungeonEventListener {
    default void onRunStarted(RunSnapshot run) {}

    default void onWaveChanged(RunSnapshot run, int waveIndex) {}

    default void onMonsterHpChanged(
        RunSnapshot run, MonsterHpSnapshot monster, int attackerCharId) {}

    default void onMemberVitalsChanged(RunSnapshot run, MemberVitals vitals) {}

    default void onDropAssigned(RunSnapshot run, DropAssignment drop) {}

    default void onMazeStageAdvanced(RunSnapshot run, MazeRunSnapshot maze) {}

    default void onRunCompleted(RunSnapshot run) {}

    default void onRunAborted(RunSnapshot run, String reason) {}
  }

  record RunTermination(RunSnapshot run, boolean aborted, String reason) {}

  private static final class MazeRunState {
    final ParallelMazeRules.Route route;
    final long startedAtMs;
    int currentStageIndex;
    String currentSectorId;
    int stageHashByParallelMaze;
    int confirmedPoints;
    final List<String> selectedBuffs = new ArrayList<>();
    boolean bossClearedObserved;
    boolean cleared;
    double rewardRate = 1.0;
    Set<Integer> eligibleClearCharIds = Set.of();
    final Set<Integer> staleBossClearCharIds = new LinkedHashSet<>();

    MazeRunState(
        ParallelMazeRules.Route route,
        int initialStageHash,
        String initialSectorId,
        List<String> initialBuffs,
        long startedAtMs) {
      this.route = route;
      this.stageHashByParallelMaze = initialStageHash;
      this.currentSectorId = initialSectorId;
      this.startedAtMs = startedAtMs;
      if (initialBuffs != null) {
        this.selectedBuffs.addAll(initialBuffs);
      }
    }

    MazeRunSnapshot snapshot(MutableRun run) {
      boolean bossUnlocked = confirmedPoints >= route.maze().openingPoints();
      List<String> candidates = bossUnlocked
          ? List.of(route.boss().id())
          : route.choices().stream().map(StageGraph.Sector::id).toList();
      return new MazeRunSnapshot(
          run.runId,
          run.partySerial,
          route.maze().id(),
          route.stage(),
          route.step(),
          currentStageIndex,
          currentSectorId,
          stageHashByParallelMaze,
          confirmedPoints,
          route.maze().openingPoints(),
          bossUnlocked,
          List.copyOf(selectedBuffs),
          candidates,
          startedAtMs,
          run.completed,
          cleared,
          rewardRate);
    }
  }

  private static final class MutableRun {
    final String runId;
    final int partySerial;
    final String stageId;
    final String sectorId;
    final int difficulty;
    final int parallelMazeStep;
    final long startedAtNs;
    long lastActivityAtNs;
    LootRule lootRule;
    int leaderCharId;
    final List<Integer> memberOrder;
    final Set<Integer> inDungeonCharIds = new LinkedHashSet<>();
    final Set<Integer> participatedCharIds = new LinkedHashSet<>();
    int waveIndex = 1;
    int roundRobinCursor;
    boolean completed;
    final String launchVillage;
    boolean observedInDungeon;
    final Map<Integer, MonsterHpSnapshot> monsters = new LinkedHashMap<>();
    final Map<Integer, MemberVitals> vitals = new LinkedHashMap<>();
    final Map<String, DropAssignment> drops = new LinkedHashMap<>();
    final Map<Integer, Long> disconnectedMembers = new LinkedHashMap<>();
    final Map<Integer, SessionActivityDigest> memberActivity = new LinkedHashMap<>();
    MazeRunState mazeState;

    MutableRun(
        PartySnapshot party,
        String stageId,
        String sectorId,
        int difficulty,
        int step,
        long startedAtNs) {
      this.runId = UUID.randomUUID().toString();
      this.partySerial = party.partySerial();
      this.stageId = stageId == null ? party.stageId() : stageId;
      this.sectorId = sectorId == null ? "S1" : sectorId;
      this.difficulty = difficulty;
      this.parallelMazeStep = step;
      this.startedAtNs = startedAtNs;
      this.lastActivityAtNs = startedAtNs;
      this.lootRule = party.lootRule();
      this.leaderCharId = party.leaderCharId();
      String origin = this.stageId == null ? "" : this.stageId;
      this.memberOrder = new ArrayList<>();
      for (MemberSnapshot m : party.members()) {
        this.memberOrder.add(m.characterId());
        this.inDungeonCharIds.add(m.characterId());
        this.vitals.put(
            m.characterId(),
            new MemberVitals(m.characterId(), m.hp(), m.maxHp(), m.mp(), m.maxMp()));
        if (m.characterId() == this.leaderCharId && m.villageId() != null && !m.villageId().isBlank()) {
          origin = m.villageId();
        }
      }
      this.launchVillage = origin;
    }

    RunSnapshot snapshot() {
      return new RunSnapshot(
          runId,
          partySerial,
          stageId,
          sectorId,
          difficulty,
          parallelMazeStep,
          waveIndex,
          completed,
          lootRule,
          Collections.unmodifiableMap(new LinkedHashMap<>(monsters)),
          Collections.unmodifiableMap(new LinkedHashMap<>(vitals)),
          List.copyOf(drops.values()));
    }
  }

  private final Map<Integer, MutableRun> runs = new LinkedHashMap<>();
  private final SecureRandom random = new SecureRandom();
  private final LongSupplier clockNs;
  private volatile DungeonEventListener listener;
  private final CopyOnWriteArrayList<DungeonEventListener> extraListeners =
      new CopyOnWriteArrayList<>();
  private volatile StageReferences.Maze mazeConfig;
  private volatile Map<String, Integer> stageIdToHash = Map.of();
  private volatile Function<String, StageGraph> stageGraphLookup;
  private volatile LongSupplier clockMs = System::currentTimeMillis;
  private volatile Function<Integer, Session> sessionLookup;

  void configureSessionLookup(Function<Integer, Session> sessionLookup) {
    this.sessionLookup = sessionLookup;
  }

  void configureMazeContext(
      StageReferences.Maze maze,
      Map<String, Integer> stageIdToHash,
      Function<String, StageGraph> stageGraphLookup,
      LongSupplier clockMs) {
    this.mazeConfig = maze;
    this.stageIdToHash = stageIdToHash == null ? Map.of() : Map.copyOf(stageIdToHash);
    this.stageGraphLookup = stageGraphLookup;
    this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
  }

  public PartyDungeonSync() {
    this(System::nanoTime);
  }

  PartyDungeonSync(LongSupplier clockNs) {
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
  }

  private long nowNs() {
    return clockNs.getAsLong();
  }

  public void setListener(DungeonEventListener eventListener) {
    this.listener = eventListener;
  }

  public void addListener(DungeonEventListener eventListener) {
    if (eventListener != null && !extraListeners.contains(eventListener)) {
      extraListeners.add(eventListener);
    }
  }

  public void removeListener(DungeonEventListener eventListener) {
    if (eventListener != null) {
      extraListeners.remove(eventListener);
    }
  }

  private void dispatchEvent(Consumer<DungeonEventListener> action) {
    DungeonEventListener primary = listener;
    if (primary != null) {
      action.accept(primary);
    }
    for (DungeonEventListener extra : extraListeners) {
      if (extra != null && extra != primary) {
        action.accept(extra);
      }
    }
  }

  public RunSnapshot beginRun(
      PartySnapshot party, String stageId, String sectorId, int difficulty, int parallelMazeStep) {
    return beginRunIfAbsent(party, stageId, sectorId, difficulty, parallelMazeStep);
  }

  public RunSnapshot beginRunIfAbsent(
      PartySnapshot party, String stageId, String sectorId, int difficulty, int parallelMazeStep) {
    RunSnapshot snap =
        registerRunIfAbsent(party, stageId, sectorId, difficulty, parallelMazeStep);
    notifyRunStarted(snap);
    return snap;
  }

  RunSnapshot registerRunIfAbsent(
      PartySnapshot party, String stageId, String sectorId, int difficulty, int parallelMazeStep) {
    if (party == null || party.members().isEmpty()) {
      return null;
    }
    synchronized (this) {
      MutableRun existing = runs.get(party.partySerial());
      if (existing != null && !existing.completed) {
        return null;
      }
      MutableRun run =
          new MutableRun(party, stageId, sectorId, difficulty, parallelMazeStep, nowNs());
      run.mazeState = initMazeStateLocked(run.stageId, parallelMazeStep);
      runs.put(party.partySerial(), run);
      return run.snapshot();
    }
  }

  private MazeRunState initMazeStateLocked(String stageId, int step) {
    StageReferences.Maze maze = mazeConfig;
    if (step <= 0 || maze == null || !maze.id().equals(stageId) || !maze.steps().contains(step)) {
      return null;
    }
    StageReferences.Branch branch = maze.draw(step, random);
    ParallelMazeRules.Route route = buildRoute(maze, step, branch);
    List<String> initialBuffs = collectDrawnBuffs(maze.rules().drawGroup(random));
    int stageHash = resolveStageHash(branch.sourceStage(), maze.id());
    String initialSector = route.choices().get(0).id();
    return new MazeRunState(route, stageHash, initialSector, initialBuffs, clockMs.getAsLong());
  }

  private ParallelMazeRules.Route buildRoute(
      StageReferences.Maze maze, int step, StageReferences.Branch branch) {
    StageGraph graph = stageGraphLookup == null ? null : stageGraphLookup.apply(branch.sourceStage());
    List<StageGraph.Sector> choices = new ArrayList<>(branch.available().size());
    for (String sectorId : branch.available()) {
      choices.add(resolveSector(graph, branch.sourceStage(), sectorId, false));
    }
    StageGraph.Sector boss = resolveSector(graph, branch.sourceStage(), branch.boss(), true);
    return new ParallelMazeRules.Route(maze, step, branch.sourceStage(), choices, boss);
  }

  private static StageGraph.Sector resolveSector(
      StageGraph graph, String stageId, String sectorId, boolean boss) {
    if (graph != null && graph.sectors().containsKey(sectorId)) {
      return graph.sectors().get(sectorId);
    }
    var emptyDeps = new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());
    return new StageGraph.Sector(
        sectorId, stageId, boss, null, null, Map.of(), List.of(), Map.of(), emptyDeps);
  }

  private int resolveStageHash(String branchStageId, String fallbackStageId) {
    Map<String, Integer> lookup = stageIdToHash;
    Integer direct = lookup.get(branchStageId);
    if (direct != null && direct != 0) {
      return direct;
    }
    Integer fallback = lookup.get(fallbackStageId);
    if (fallback != null && fallback != 0) {
      return fallback;
    }
    int synthetic = branchStageId.hashCode();
    return synthetic != 0 ? synthetic : 1;
  }

  private static List<String> collectDrawnBuffs(List<ParallelMazeRules.Draw> draws) {
    List<String> out = new ArrayList<>();
    for (ParallelMazeRules.Draw draw : draws) {
      out.addAll(draw.buffs());
    }
    return out;
  }

  public synchronized MazeRunSnapshot getMazeRunSnapshot(int partySerial) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.mazeState == null) {
      return null;
    }
    return run.mazeState.snapshot(run);
  }

  public MazeRunSnapshot advanceMazeStage(
      int partySerial, String chosenGroupOrOptionId, int gainedPoints, long nowMs) {
    if (gainedPoints < 0) {
      return null;
    }
    RunSnapshot runSnap;
    MazeRunSnapshot mazeSnap;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed || run.mazeState == null) {
        return null;
      }
      MazeRunState ms = run.mazeState;
      ParallelMazeRules rules = ms.route.maze().rules();
      int nextPoints = Math.min(rules.maximumPoints(), ms.confirmedPoints + gainedPoints);
      StageGraph.Sector nextSector = selectNextMazeSector(ms.route, chosenGroupOrOptionId, nextPoints);
      if (nextSector == null) {
        return null;
      }
      ms.confirmedPoints = nextPoints;
      ms.currentStageIndex++;
      ms.currentSectorId = nextSector.id();
      run.lastActivityAtNs = nowNs();
      ms.stageHashByParallelMaze = resolveStageHash(ms.route.stage(), ms.route.maze().id());
      List<String> drawnBuffs = collectDrawnBuffs(rules.drawGroup(random));
      for (String buff : drawnBuffs) {
        if (!ms.selectedBuffs.contains(buff)) {
          ms.selectedBuffs.add(buff);
        }
      }
      if (chosenGroupOrOptionId != null
          && rules.buffs().contains(chosenGroupOrOptionId)
          && !ms.selectedBuffs.contains(chosenGroupOrOptionId)) {
        ms.selectedBuffs.add(chosenGroupOrOptionId);
      }
      runSnap = run.snapshot();
      mazeSnap = ms.snapshot(run);
    }
    dispatchEvent(cb -> cb.onMazeStageAdvanced(runSnap, mazeSnap));
    return mazeSnap;
  }

  private StageGraph.Sector selectNextMazeSector(
      ParallelMazeRules.Route route, String chosenOption, int nextPoints) {
    if (chosenOption == null || chosenOption.isBlank()) {
      return route.next(nextPoints, random);
    }
    boolean bossUnlocked = nextPoints >= route.maze().openingPoints();
    if (route.boss().id().equals(chosenOption)) {
      return bossUnlocked ? route.boss() : null;
    }
    for (StageGraph.Sector candidate : route.choices()) {
      if (candidate.id().equals(chosenOption)) {
        return candidate;
      }
    }
    ParallelMazeRules rules = route.maze().rules();
    if (rules.ranks().containsKey(chosenOption) || rules.buffs().contains(chosenOption)) {
      return route.next(nextPoints, random);
    }
    return null;
  }

  synchronized String launchVillage(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run == null || run.completed ? "" : run.launchVillage;
  }

  synchronized void seedMemberActivity(
      int partySerial, int characterId, SessionActivityDigest digest) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed || digest == null || !run.memberOrder.contains(characterId)) {
      return;
    }
    run.memberActivity.putIfAbsent(characterId, digest);
  }

  synchronized boolean observeMemberActivity(
      int partySerial, int characterId, SessionActivityDigest digest, long nowNs) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed || digest == null || !run.memberOrder.contains(characterId)) {
      return false;
    }
    SessionActivityDigest prev = run.memberActivity.put(characterId, digest);
    if (prev != null && !prev.equals(digest)) {
      run.lastActivityAtNs = nowNs;
      return true;
    }
    return false;
  }

  synchronized boolean hasAnyActiveRun() {
    for (MutableRun run : runs.values()) {
      if (!run.completed) {
        return true;
      }
    }
    return false;
  }

  synchronized boolean isActiveMazeRun(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run != null && !run.completed && run.mazeState != null;
  }

  synchronized boolean isObservedInDungeon(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run != null && !run.completed && run.observedInDungeon;
  }

  synchronized String mazeBossSectorId(int partySerial) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed || run.mazeState == null) {
      return null;
    }
    return run.mazeState.route.boss().id();
  }

  synchronized void markMazeBossClearedObserved(int partySerial) {
    MutableRun run = runs.get(partySerial);
    if (run != null && !run.completed && run.mazeState != null) {
      run.mazeState.bossClearedObserved = true;
    }
  }

  synchronized boolean isMazeBossClearedObserved(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run != null && !run.completed && run.mazeState != null && run.mazeState.bossClearedObserved;
  }

  synchronized void markMemberParticipated(int partySerial, int charId) {
    MutableRun run = runs.get(partySerial);
    if (run != null && !run.completed && run.memberOrder.contains(charId)) {
      run.participatedCharIds.add(charId);
    }
  }

  synchronized void seedStaleMazeBossClear(int partySerial, int charId) {
    MutableRun run = runs.get(partySerial);
    if (run != null && !run.completed && run.mazeState != null) {
      run.mazeState.staleBossClearCharIds.add(charId);
    }
  }

  synchronized void clearStaleMazeBossClear(int partySerial, int charId) {
    MutableRun run = runs.get(partySerial);
    if (run != null && !run.completed && run.mazeState != null) {
      run.mazeState.staleBossClearCharIds.remove(charId);
    }
  }

  synchronized boolean isStaleMazeBossClear(int partySerial, int charId) {
    MutableRun run = runs.get(partySerial);
    return run != null
        && !run.completed
        && run.mazeState != null
        && run.mazeState.staleBossClearCharIds.contains(charId);
  }

  synchronized Set<Integer> mazeClearEligibleCharIds(int partySerial) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.mazeState == null) {
      return Set.of();
    }
    return run.mazeState.eligibleClearCharIds;
  }

  synchronized RunTermination reconcileActiveRun(
      int partySerial,
      int onlineMemberCount,
      boolean anyInDungeon,
      boolean anyHasDungeonRunId,
      long nowNs,
      long maxIdleNs) {
    return reconcileActiveRun(
        partySerial,
        onlineMemberCount,
        anyInDungeon,
        anyHasDungeonRunId,
        false,
        nowNs,
        maxIdleNs);
  }

  synchronized RunTermination reconcileActiveRun(
      int partySerial,
      int onlineMemberCount,
      boolean anyInDungeon,
      boolean anyHasDungeonRunId,
      boolean anyActivityProgressed,
      long nowNs,
      long maxIdleNs) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed) {
      return null;
    }
    if (run.inDungeonCharIds.isEmpty()) {
      run.completed = true;
      return new RunTermination(run.snapshot(), false, "");
    }
    if (onlineMemberCount <= 0) {
      run.completed = true;
      run.inDungeonCharIds.clear();
      return new RunTermination(run.snapshot(), false, "");
    }
    if (anyInDungeon) {
      run.observedInDungeon = true;
      if (anyActivityProgressed) {
        run.lastActivityAtNs = nowNs;
        return null;
      }
      if (maxIdleNs > 0L && nowNs - run.lastActivityAtNs >= maxIdleNs) {
        run.completed = true;
        run.inDungeonCharIds.clear();
        return new RunTermination(run.snapshot(), true, "STALE_IDLE_TIMEOUT");
      }
      return null;
    }
    if (run.observedInDungeon
        || (!anyHasDungeonRunId && nowNs - run.lastActivityAtNs >= PartyModels.STALE_RUN_TTL_NS)) {
      run.completed = true;
      run.inDungeonCharIds.clear();
      return new RunTermination(run.snapshot(), false, "");
    }
    if (maxIdleNs > 0L && nowNs - run.lastActivityAtNs >= maxIdleNs) {
      run.completed = true;
      run.inDungeonCharIds.clear();
      return new RunTermination(run.snapshot(), true, "STALE_IDLE_TIMEOUT");
    }
    return null;
  }

  public MazeRunSnapshot settleMazeRun(int partySerial, boolean cleared, long nowMs) {
    RunSnapshot runSnap;
    MazeRunSnapshot mazeSnap;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed || run.mazeState == null) {
        return null;
      }
      MazeRunState ms = run.mazeState;
      Set<Integer> eligible = collectMazeClearEligibleLocked(run);
      boolean effectiveCleared = cleared && !eligible.isEmpty();
      long elapsedMs = Math.max(0L, nowMs - ms.startedAtMs);
      long elapsedNanos = elapsedMs * 1_000_000L;
      ParallelMazeRules rules = ms.route.maze().rules();
      if (effectiveCleared) {
        int clearBonus = ms.route.timedOut(elapsedNanos) ? rules.latePoints() : rules.clearPoints();
        ms.confirmedPoints = Math.min(rules.maximumPoints(), ms.confirmedPoints + clearBonus);
        ms.rewardRate = ms.route.rewardRate(elapsedNanos);
      } else {
        ms.rewardRate = 0.0;
      }
      ms.cleared = effectiveCleared;
      ms.eligibleClearCharIds = effectiveCleared ? Set.copyOf(eligible) : Set.of();
      run.completed = true;
      run.inDungeonCharIds.clear();
      runSnap = run.snapshot();
      mazeSnap = ms.snapshot(run);
    }
    notifyRunCompleted(runSnap);
    return mazeSnap;
  }

  private Set<Integer> collectMazeClearEligibleLocked(MutableRun run) {
    Set<Integer> eligible = new LinkedHashSet<>();
    Function<Integer, Session> lookup = sessionLookup;
    boolean requireParticipation = !run.participatedCharIds.isEmpty();
    for (int charId : run.memberOrder) {
      if (run.disconnectedMembers.containsKey(charId) || !run.inDungeonCharIds.contains(charId)) {
        continue;
      }
      if (requireParticipation && !run.participatedCharIds.contains(charId)) {
        continue;
      }
      if (lookup != null && lookup.apply(charId) == null) {
        continue;
      }
      eligible.add(charId);
    }
    return eligible;
  }

  synchronized void markMemberDisconnected(int partySerial, int charId, long deadlineMs) {
    MutableRun run = runs.get(partySerial);
    if (run != null && !run.completed && run.memberOrder.contains(charId)) {
      run.disconnectedMembers.put(charId, deadlineMs);
    }
  }

  synchronized void markMemberReconnected(int partySerial, int charId) {
    MutableRun run = runs.get(partySerial);
    if (run != null) {
      run.disconnectedMembers.remove(charId);
    }
  }

  synchronized void removeDisconnectedMember(int partySerial, int charId) {
    MutableRun run = runs.get(partySerial);
    if (run != null) {
      run.disconnectedMembers.remove(charId);
    }
  }

  public synchronized Map<Integer, Long> disconnectedMembers(int partySerial) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.disconnectedMembers.isEmpty()) {
      return Map.of();
    }
    return Collections.unmodifiableMap(new LinkedHashMap<>(run.disconnectedMembers));
  }

  void notifyRunStarted(RunSnapshot snap) {
    if (snap == null) {
      return;
    }
    dispatchEvent(cb -> cb.onRunStarted(snap));
  }

  public synchronized boolean hasActiveRun(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run != null && !run.completed;
  }

  public synchronized void syncPartyState(int partySerial, PartySnapshot party) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed) {
      return;
    }
    if (party == null || party.members().isEmpty()) {
      runs.remove(partySerial);
      return;
    }
    Set<Integer> activeIds = new HashSet<>();
    run.memberOrder.clear();
    for (MemberSnapshot m : party.members()) {
      int id = m.characterId();
      activeIds.add(id);
      run.memberOrder.add(id);
      run.vitals.putIfAbsent(id, new MemberVitals(id, m.hp(), m.maxHp(), m.mp(), m.maxMp()));
    }
    run.vitals.keySet().retainAll(activeIds);
    run.inDungeonCharIds.retainAll(activeIds);
    run.participatedCharIds.retainAll(activeIds);
    run.disconnectedMembers.keySet().retainAll(activeIds);
    run.memberActivity.keySet().retainAll(activeIds);
    run.leaderCharId =
        activeIds.contains(party.leaderCharId()) ? party.leaderCharId() : run.memberOrder.get(0);
    if (party.lootRule() != null) {
      run.lootRule = party.lootRule();
    }
    run.roundRobinCursor = Math.floorMod(run.roundRobinCursor, run.memberOrder.size());
  }

  synchronized RunTermination removeMemberFromActiveRun(int partySerial, int charId) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed) {
      return null;
    }
    boolean removedOrder = run.memberOrder.remove(Integer.valueOf(charId));
    run.vitals.remove(charId);
    boolean removedInDungeon = run.inDungeonCharIds.remove(charId);
    run.participatedCharIds.remove(charId);
    boolean removedDisconnected = run.disconnectedMembers.remove(charId) != null;
    run.memberActivity.remove(charId);
    if (!removedOrder && !removedInDungeon && !removedDisconnected) {
      return null;
    }
    run.lastActivityAtNs = nowNs();
    if (run.inDungeonCharIds.isEmpty()) {
      run.completed = true;
      runs.remove(partySerial);
      return new RunTermination(run.snapshot(), false, "");
    }
    if (run.memberOrder.isEmpty()) {
      run.completed = true;
      run.inDungeonCharIds.clear();
      runs.remove(partySerial);
      return new RunTermination(run.snapshot(), true, "NO_ACTIVE_MEMBERS");
    }
    if (run.leaderCharId == charId) {
      run.leaderCharId = run.memberOrder.get(0);
    }
    run.roundRobinCursor = Math.floorMod(run.roundRobinCursor, run.memberOrder.size());
    return null;
  }

  public RunSnapshot advanceWave(
      int partySerial, int newWaveIndex, Map<Integer, Long> monsterMaxHp) {
    if (newWaveIndex <= 0) {
      return null;
    }
    RunSnapshot snap;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed) {
        return null;
      }
      run.waveIndex = newWaveIndex;
      run.lastActivityAtNs = nowNs();
      run.monsters.clear();
      if (monsterMaxHp != null) {
        for (var e : monsterMaxHp.entrySet()) {
          long cap = Math.max(1L, e.getValue());
          run.monsters.put(e.getKey(), new MonsterHpSnapshot(e.getKey(), cap, cap, false));
        }
      }
      snap = run.snapshot();
    }
    dispatchEvent(cb -> cb.onWaveChanged(snap, newWaveIndex));
    return snap;
  }

  public MonsterHpSnapshot applyMonsterDamage(
      int partySerial, int monsterSerial, long rawDamage, int attackerCharId) {
    if (rawDamage <= 0) {
      return null;
    }
    RunSnapshot snap;
    MonsterHpSnapshot updated;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed || !run.memberOrder.contains(attackerCharId)) {
        return null;
      }
      boolean runActiveInDungeon = isAnyMemberActiveInDungeon(run);
      if (!isMemberPresentInRun(run, attackerCharId, runActiveInDungeon)
          || !isMemberAliveInRun(run, attackerCharId)) {
        return null;
      }
      MonsterHpSnapshot prev = run.monsters.get(monsterSerial);
      if (prev == null || prev.dead()) {
        return prev;
      }
      long nextHp = Math.max(0L, prev.hp() - rawDamage);
      updated = new MonsterHpSnapshot(monsterSerial, nextHp, prev.maxHp(), nextHp == 0L);
      run.monsters.put(monsterSerial, updated);
      run.participatedCharIds.add(attackerCharId);
      run.lastActivityAtNs = nowNs();
      snap = run.snapshot();
    }
    dispatchEvent(cb -> cb.onMonsterHpChanged(snap, updated, attackerCharId));
    return updated;
  }

  public MemberVitals syncMemberVitals(
      int partySerial, int characterId, long hp, long maxHp, int mp, int maxMp) {
    RunSnapshot snap;
    MemberVitals updated;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed || !run.memberOrder.contains(characterId)) {
        return null;
      }
      long safeMaxHp = Math.max(1L, maxHp);
      int safeMaxMp = Math.max(0, maxMp);
      long safeHp = Math.max(0L, Math.min(hp, safeMaxHp));
      int safeMp = Math.max(0, Math.min(mp, safeMaxMp));
      updated = new MemberVitals(characterId, safeHp, safeMaxHp, safeMp, safeMaxMp);
      run.vitals.put(characterId, updated);
      if (!run.completed) {
        run.lastActivityAtNs = nowNs();
      }
      snap = run.snapshot();
    }
    dispatchEvent(cb -> cb.onMemberVitalsChanged(snap, updated));
    return updated;
  }

  public DropAssignment assignDrop(
      int partySerial, String dropId, String itemId, int quantity, int killerCharId) {
    if (dropId == null || dropId.isBlank() || itemId == null || itemId.isBlank() || quantity <= 0) {
      return null;
    }
    RunSnapshot snap;
    DropAssignment assignment;
    boolean fresh;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null
          || run.completed
          || run.memberOrder.isEmpty()
          || !run.memberOrder.contains(killerCharId)) {
        return null;
      }
      DropAssignment existing = run.drops.get(dropId);
      if (existing != null) {
        return existing;
      }
      int owner = resolveDropOwner(run, killerCharId);
      boolean ffa = run.lootRule == LootRule.FREE_FOR_ALL || owner <= 0;
      assignment = new DropAssignment(dropId, itemId, quantity, owner, run.lootRule, ffa);
      run.drops.put(dropId, assignment);
      run.lastActivityAtNs = nowNs();
      snap = run.snapshot();
      fresh = true;
    }
    if (fresh) {
      dispatchEvent(cb -> cb.onDropAssigned(snap, assignment));
    }
    return assignment;
  }

  private int resolveDropOwner(MutableRun run, int killerCharId) {
    boolean runActiveInDungeon = isAnyMemberActiveInDungeon(run);
    List<Integer> candidates = new ArrayList<>(run.memberOrder.size());
    for (int charId : run.memberOrder) {
      if (isMemberPresentInRun(run, charId, runActiveInDungeon)) {
        candidates.add(charId);
      }
    }
    if (candidates.isEmpty()) {
      return 0;
    }
    return switch (run.lootRule) {
      case FREE_FOR_ALL -> candidates.contains(killerCharId) ? killerCharId : candidates.get(0);
      case LEADER_MASTER ->
          candidates.contains(run.leaderCharId) ? run.leaderCharId : candidates.get(0);
      case ROUND_ROBIN -> {
        int idx = Math.floorMod(run.roundRobinCursor, candidates.size());
        run.roundRobinCursor = (idx + 1) % candidates.size();
        yield candidates.get(idx);
      }
      case RANDOM -> candidates.get(random.nextInt(candidates.size()));
    };
  }

  private boolean isAnyMemberActiveInDungeon(MutableRun run) {
    if (run.observedInDungeon) {
      return true;
    }
    Function<Integer, Session> lookup = sessionLookup;
    if (lookup == null) {
      return false;
    }
    for (int id : run.inDungeonCharIds) {
      Session s = lookup.apply(id);
      if (s != null && (!s.villageEntry() || hasActiveRunId(s))) {
        return true;
      }
    }
    return false;
  }

  private boolean isMemberPresentInRun(MutableRun run, int charId, boolean runActiveInDungeon) {
    if (!run.memberOrder.contains(charId)
        || run.disconnectedMembers.containsKey(charId)
        || !run.inDungeonCharIds.contains(charId)) {
      return false;
    }
    Function<Integer, Session> lookup = sessionLookup;
    if (lookup == null) {
      return true;
    }
    Session session = lookup.apply(charId);
    if (session == null || !isStageMatched(run, session)) {
      return false;
    }
    return !runActiveInDungeon || !session.villageEntry() || hasActiveRunId(session);
  }

  private boolean isStageMatched(MutableRun run, Session session) {
    if (session == null || run.stageId == null || run.stageId.isBlank()) {
      return true;
    }
    String memberStage = session.currentStage();
    if (memberStage == null || memberStage.isBlank() || memberStage.equals(run.stageId)) {
      return true;
    }
    return run.mazeState != null && memberStage.equals(run.mazeState.route.stage());
  }

  private boolean isMemberAliveInRun(MutableRun run, int charId) {
    MemberVitals vitals = run.vitals.get(charId);
    if (vitals != null && vitals.hp() <= 0L) {
      return false;
    }
    Function<Integer, Session> lookup = sessionLookup;
    if (lookup != null) {
      Session session = lookup.apply(charId);
      if (session != null) {
        double hp = session.combatPlayerHp();
        if (Double.isNaN(hp) || (Double.isFinite(hp) && hp == 0.0)) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean hasActiveRunId(Session session) {
    String runId = session.dungeonRunId();
    return runId != null && !runId.isBlank();
  }

  public RunSnapshot markMemberReturnedToVillage(int partySerial, int characterId) {
    RunSnapshot snap;
    boolean completedNow = false;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed) {
        return run == null ? null : run.snapshot();
      }
      run.inDungeonCharIds.remove(characterId);
      run.lastActivityAtNs = nowNs();
      if (run.inDungeonCharIds.isEmpty()) {
        run.completed = true;
        completedNow = true;
      }
      snap = run.snapshot();
    }
    if (completedNow) {
      notifyRunCompleted(snap);
    }
    return snap;
  }

  synchronized RunSnapshot touchMemberInDungeon(int partySerial, int characterId) {
    MutableRun run = runs.get(partySerial);
    if (run == null || run.completed) {
      return run == null ? null : run.snapshot();
    }
    if (run.memberOrder.contains(characterId)) {
      run.inDungeonCharIds.add(characterId);
      run.participatedCharIds.add(characterId);
      run.observedInDungeon = true;
      run.lastActivityAtNs = nowNs();
    }
    return run.snapshot();
  }

  public RunSnapshot completeRun(int partySerial) {
    RunSnapshot snap;
    synchronized (this) {
      MutableRun run = runs.get(partySerial);
      if (run == null || run.completed) {
        return run == null ? null : run.snapshot();
      }
      run.completed = true;
      run.inDungeonCharIds.clear();
      snap = run.snapshot();
    }
    notifyRunCompleted(snap);
    return snap;
  }

  public RunSnapshot completeRunByRunId(String runId) {
    if (runId == null || runId.isBlank()) {
      return null;
    }
    RunSnapshot snap = null;
    boolean completedNow = false;
    synchronized (this) {
      for (MutableRun run : runs.values()) {
        if (!runId.equals(run.runId)) {
          continue;
        }
        if (run.completed) {
          return run.snapshot();
        }
        run.completed = true;
        run.inDungeonCharIds.clear();
        snap = run.snapshot();
        completedNow = true;
        break;
      }
    }
    if (completedNow) {
      notifyRunCompleted(snap);
    }
    return snap;
  }

  public List<RunSnapshot> reconcileStaleRuns(long nowNs, long maxIdleNs) {
    List<RunTermination> terminated = new ArrayList<>();
    synchronized (this) {
      for (MutableRun run : runs.values()) {
        RunTermination t = evaluateStaleLocked(run, nowNs, maxIdleNs);
        if (t != null) {
          terminated.add(t);
        }
      }
    }
    List<RunSnapshot> out = new ArrayList<>(terminated.size());
    for (RunTermination t : terminated) {
      notifyRunTermination(t);
      out.add(t.run());
    }
    return List.copyOf(out);
  }

  synchronized RunTermination reconcileRunIfStaleLocked(
      int partySerial, long nowNs, long maxIdleNs) {
    return evaluateStaleLocked(runs.get(partySerial), nowNs, maxIdleNs);
  }

  synchronized RunTermination abortRunLocked(int partySerial, String reason) {
    MutableRun run = runs.remove(partySerial);
    if (run == null || run.completed) {
      return null;
    }
    run.completed = true;
    run.inDungeonCharIds.clear();
    return new RunTermination(run.snapshot(), true, reason == null ? "ABORTED" : reason);
  }

  private RunTermination evaluateStaleLocked(MutableRun run, long nowNs, long maxIdleNs) {
    if (run == null || run.completed) {
      return null;
    }
    if (run.inDungeonCharIds.isEmpty()) {
      run.completed = true;
      return new RunTermination(run.snapshot(), false, "");
    }
    if (maxIdleNs > 0L && nowNs - run.lastActivityAtNs >= maxIdleNs) {
      run.completed = true;
      run.inDungeonCharIds.clear();
      return new RunTermination(run.snapshot(), true, "STALE_IDLE_TIMEOUT");
    }
    return null;
  }

  void notifyRunCompleted(RunSnapshot snap) {
    if (snap == null) {
      return;
    }
    dispatchEvent(cb -> cb.onRunCompleted(snap));
  }

  void notifyRunTermination(RunTermination termination) {
    if (termination == null || termination.run() == null) {
      return;
    }
    if (termination.aborted()) {
      dispatchEvent(cb -> cb.onRunAborted(termination.run(), termination.reason()));
    } else {
      dispatchEvent(cb -> cb.onRunCompleted(termination.run()));
    }
  }

  public synchronized void endRun(int partySerial) {
    runs.remove(partySerial);
  }

  public synchronized RunSnapshot snapshot(int partySerial) {
    MutableRun run = runs.get(partySerial);
    return run == null ? null : run.snapshot();
  }

  public int broadcastMemberPosition(
      SessionManager sessions,
      PartySnapshot party,
      Session mover,
      float x,
      float y,
      float z,
      BiConsumer<Session, Packet> sink) {
    if (sessions == null || party == null || mover == null || sink == null) {
      return 0;
    }
    String moverName = memberName(party, mover.characterId());
    if (moverName == null) {
      return 0;
    }
    Packet packet = PartyModels.encodeMemberSyncPosition(moverName, x, y, z);
    return sendToPeers(sessions, party, mover.characterId(), packet, sink);
  }

  public int broadcastMemberVillage(
      SessionManager sessions,
      PartySnapshot party,
      Session mover,
      String villageId,
      BiConsumer<Session, Packet> sink) {
    if (sessions == null || party == null || mover == null || sink == null) {
      return 0;
    }
    String moverName = memberName(party, mover.characterId());
    if (moverName == null) {
      return 0;
    }
    Packet packet =
        PartyModels.encodeMemberChangeVillage(moverName, villageId == null ? "" : villageId);
    return sendToPeers(sessions, party, mover.characterId(), packet, sink);
  }

  private static String memberName(PartySnapshot party, int charId) {
    for (MemberSnapshot m : party.members()) {
      if (m.characterId() == charId) {
        return m.name();
      }
    }
    return null;
  }

  private static int sendToPeers(
      SessionManager sessions,
      PartySnapshot party,
      int excludeCharId,
      Packet pkt,
      BiConsumer<Session, Packet> sink) {
    int count = 0;
    for (Session peer : sessions.byStage(Stage.GAME)) {
      if (!PartyState.isActiveGameSession(peer) || peer.characterId() == excludeCharId) {
        continue;
      }
      if (memberName(party, peer.characterId()) != null) {
        sink.accept(peer, pkt);
        count++;
      }
    }
    return count;
  }
}
