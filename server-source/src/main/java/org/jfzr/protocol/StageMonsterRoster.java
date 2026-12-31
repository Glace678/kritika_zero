// 【模块职责】持有本房间怪物名册、待分类演员、死亡与退场记录。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageMonsterRoster {
  static final double MAX_NPC_STEP_HORIZONTAL = 350.0;
  static final double MAX_NPC_STEP_VERTICAL = 250.0;
  static final double MAX_NPC_ANCHOR_DRIFT_HORIZONTAL = 1200.0;
  static final double MAX_NPC_ANCHOR_DRIFT_VERTICAL = 300.0;

  record BoundedPositionResult(
      float[] position, boolean driftRejected, double observed, double allowed) {}

  private final StageCombatState room;
  private final Object positionLock = new Object();
  private volatile long positionGeneration;
  final Map<Integer, String> namesBySerial = new ConcurrentHashMap<>();
  final Map<Integer, String> pendingAlive = new ConcurrentHashMap<>();
  final Map<Integer, Integer> registryIndex = new ConcurrentHashMap<>();
  final Map<Integer, Boolean> destroyed = new ConcurrentHashMap<>();
  final Map<Integer, float[]> spawnAnchors = new ConcurrentHashMap<>();
  final Map<Integer, float[]> lastValidPositions = new ConcurrentHashMap<>();
  final Map<Integer, Opponent> opponents = new java.util.HashMap<>();
  final Map<Integer, Integer> baseSerials = new java.util.HashMap<>();
  int nextBaseSerial = Integer.getInteger("jfzr.baseNpcSerialStart", 900000);
  org.jfzr.world.stage.StageObjectPermit retiringScriptedActor;
  /**
   * Only an already-destroyed, same-room boss named by a native wave condition can start a new
   * phase.
   */
  final java.util.Set<Integer> phaseStarted = new java.util.HashSet<>();
  static final int DEFAULT_MAX_SUMMON_REVIVES =
      Math.max(1, Integer.getInteger("jfzr.maxSummonRevives", 1));
  final Map<Integer, String> summonedStages = new ConcurrentHashMap<>();
  final Map<Integer, String> summonedDeadStages = new java.util.HashMap<>();
  final Map<Integer, Integer> summonedReviveCounts = new java.util.HashMap<>();
  final java.util.Set<Integer> summonedDeadSerials = new java.util.HashSet<>();
  final java.util.List<String> summonedDeaths = new java.util.ArrayList<>();
  final Map<Integer, String> intrusionNpcs = new ConcurrentHashMap<>();
  final Map<Integer, String> transformedForms = new ConcurrentHashMap<>();

  StageMonsterRoster(StageCombatState room) {
    this.room = room;
  }

  record Opponent(String npcId, NpcCombatStatsResolver.Stats stats) {}

  /** Repeated delivery in one sector is stable; a previous sector/run never regains its serials. */
  int baseSerial(int popIndex) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return allocateBaseSerial(popIndex);
    }
    synchronized (room) {
      return allocateBaseSerial(popIndex);
    }
  }

  int allocateBaseSerial(int popIndex) {
    if (popIndex < 0) {
      throw new IllegalArgumentException("negative PopInfo");
    }

    return baseSerials.computeIfAbsent(
        popIndex,
        ignored -> {
          if (nextBaseSerial < 1 || nextBaseSerial >= 0x50000000) {
            throw new IllegalStateException("Room serial range exhausted");
          }

          return nextBaseSerial++;
        });
  }

  Map<Integer, String> monsterSerials() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return Map.copyOf(namesBySerial);
    }
    synchronized (room) {
      return Map.copyOf(namesBySerial);
    }
  }

  void registerAlive(int serial, String npcId) {
    if (destroyed.containsKey(serial) || room.sectors.classified.containsKey(serial)) {
      return;
    }

    var kind = NpcClassifier.kindOf(npcId);
    if (kind == NpcClassifier.Kind.UNKNOWN) {
      pendingAlive.put(serial, npcId == null ? "" : npcId);
      return;
    }

    if (classifySpawn(serial, kind)) {
      log.info("[combat] 首次分类 serial={} npc={} 类型={}", serial, npcId, kind);
    }
  }

  // Current live owner lane or detached battle monitor; reannouncements retain their serial.
  boolean classifySpawn(int serial, NpcClassifier.Kind kind) {
    pendingAlive.remove(serial);
    if (room.sectors.classified.putIfAbsent(serial, kind) != null) {
      return false;
    }

    room.sectors.kindCounts.merge(kind.name(), 1, Integer::sum);
    if (kind == NpcClassifier.Kind.HOSTILE && !destroyed.containsKey(serial)) {
      room.sectors.alive.put(serial, Boolean.TRUE);
    }

    return true;
  }

  int flushPendingAlive(Session clientSession) {
    if (!room.detached) {
      StageCombatCoordinator.requireLiveRoomOwner(room, clientSession);
      return classifyPending(clientSession);
    }
    synchronized (room) {
      return classifyPending(clientSession);
    }
  }

  int classifyPending(Session clientSession) {
    int registered = 0;
    for (int serial : List.copyOf(pendingAlive.keySet())) {
      var kind = NpcClassifier.kindOf(npcForSerial(clientSession, serial));
      if (kind != NpcClassifier.Kind.UNKNOWN && classifySpawn(serial, kind)) {
        registered++;
      }
    }

    if (registered > 0) {
      log.info("[combat] ★已回填 {} 只待判怪的分类（敌对存活={}）", registered, room.sectors.alive.size());
    }

    return registered;
  }

  String npcForSerial(Session clientSession, int inputNpcSerial) {
    if (clientSession != null) {
      return clientSession.questNpcId(inputNpcSerial);
    } else {
      Integer regionIndex = registryIndex.get(inputNpcSerial);
      return regionIndex != null ? StageCombatWire.baseNpc(room.sectors.sectorOf(clientSession), regionIndex) : null;
    }
  }

  /** Capture registered actors on their only writer lane, never from planned frames. */
  StageCombatState.EntryRoster captureEntryRoster(Session session, long generation) {
    StageCombatCoordinator.requireLiveRoomOwner(room, session);
    if (room.detached || generation != room.sectors.entryGeneration) {
      return null;
    }
    var actors = new java.util.HashMap<Integer, StageCombatState.EntryActor>();
    for (int serial : namesBySerial.keySet()) {
      var kind = room.sectors.classified.getOrDefault(serial, NpcClassifier.Kind.UNKNOWN);
      actors.put(serial, new StageCombatState.EntryActor(session.questNpcId(serial), kind,
          room.sectors.alive.containsKey(serial), destroyed.containsKey(serial)));
    }
    return new StageCombatState.EntryRoster(generation, actors);
  }

  /** 仅清理已到期的非战斗脚本对象；不置死亡标志、不产生任务、击杀、掉落、开门或结算回调。 */
  boolean retireScriptedActor(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (!room.detached) {
      if (owner == null || owner.channel() == null || !owner.channel().eventLoop().inEventLoop()
          || owner.stageRoom().combat() != room) {
        return false;
      }
      room.monsterHealth.requireOwner();
      return retireOnWriter(owner, permit);
    }
    synchronized (room) {
      return retireOnWriter(owner, permit);
    }
  }

  boolean retireOnWriter(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (owner == null || permit == null || owner.stageRoom().combat() != room || room.formulas == null
        || room.boundRun == null || !room.boundRun.equals(owner.dungeonRunId()) || owner.playerSerial() != room.playerSerial
        || !java.util.Objects.equals(room.boundStage, owner.currentStage())
        || room.boundDifficulty != owner.dungeonDifficulty() || !permit.authorizes(owner)) {
      return false;
    }
    room.monsterHealth.requireOwner();
    int serial = permit.serial();
    if (serial == room.playerSerial || serial == room.settlement.read().bossSerial() || owner.isTrialMentor(serial)
        || !permit.npc().equals(owner.questNpcId(serial)) || destroyed.containsKey(serial)
        || opponents.containsKey(serial) || room.sectors.alive.containsKey(serial) || pendingAlive.containsKey(serial)
        || !namesBySerial.containsKey(serial) || !unlinkScriptedActor(owner, permit)) {
      return false;
    }
    namesBySerial.remove(serial);
    registryIndex.remove(serial);
    lastValidPositions.remove(serial);
    spawnAnchors.remove(serial);
    room.monsterHealth.retire(serial);
    room.toughness.remove(serial);
    room.physics.remove(serial);
    return true;
  }

  boolean unlinkScriptedActor(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (retiringScriptedActor != null) {
      return false;
    }
    retiringScriptedActor = permit;
    try {
      return owner.expireScriptObject(permit);
    } finally {
      retiringScriptedActor = null;
    }
  }

  /** Session consumes only a checked, synchronous retirement, never a bare timer token. */
  boolean consumeScriptedRetirement(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (permit == null || owner == null || owner.channel() == null || !owner.channel().eventLoop().inEventLoop()
        || owner.stageRoom().combat() != room) {
      return false;
    }
    room.monsterHealth.requireOwner();
    if (retiringScriptedActor != permit) {
      return false;
    }
    retiringScriptedActor = null;
    return true;
  }

  /** 同一场景中独立序号的零血死亡；不消耗任务、经验或掉落队列，不接收视觉销毁代替死亡。 */
  Map<String, Integer> defeatedWaveNpcCounts(Session clientSession) {
    if (!room.detached) {
      StageCombatCoordinator.requireLiveRoomOwner(room, clientSession);
      return readDefeatedWaveNpcCounts(clientSession);
    }
    synchronized (room) {
      return readDefeatedWaveNpcCounts(clientSession);
    }
  }

  Map<String, Integer> readDefeatedWaveNpcCounts(Session clientSession) {
    if (clientSession == null || clientSession.stageRoom().combat() != room || room.formulas == null
        || room.boundRun == null || !room.boundRun.equals(clientSession.dungeonRunId())
        || !java.util.Objects.equals(room.boundStage, clientSession.currentStage())
        || room.boundDifficulty != clientSession.dungeonDifficulty()) {
      return Map.of();
    }
    var counts = new java.util.HashMap<String, Integer>();
    for (var serial : destroyed.keySet()) {
      if (namesBySerial.containsKey(serial) && monsterHp(serial) == 0d) {
        String npc = clientSession.questNpcId(serial);
        if (npc != null && !npc.isBlank()) {
          counts.merge(npc, 1, Integer::sum);
        }
      }
    }
    return Map.copyOf(counts);
  }

  int pendingAliveCount() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return pendingAlive.size();
    }
    synchronized (room) {
      return pendingAlive.size();
    }
  }

  /** Remaining HP is scoped to the currently loaded sector, not to the login session. */
  double monsterHp(int serial) {
    if (!room.detached) {
      return room.monsterHealth.remaining(serial);
    }
    synchronized (room) {
      return room.monsterHealth.remaining(serial);
    }
  }

  void monsterHp(int serial, double hp) {
    if (!room.detached) {
      room.monsterHealth.setRemaining(serial, hp);
      return;
    }
    synchronized (room) {
      room.monsterHealth.setRemaining(serial, hp);
    }
  }

  void clearMonsterHp() {
    if (!room.detached) {
      room.monsterHealth.clearRemaining();
      return;
    }
    synchronized (room) {
      room.monsterHealth.clearRemaining();
    }
  }

  double monsterMaxHp(int serial) {
    if (!room.detached) {
      return room.monsterHealth.maximum(serial);
    }
    synchronized (room) {
      return room.monsterHealth.maximum(serial);
    }
  }

  int[] aliveSerials() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return readAliveSerials();
    }
    synchronized (room) {
      return readAliveSerials();
    }
  }

  int[] readAliveSerials() {
    if (room.sectors.alive.isEmpty()) {
      return new int[0];
    } else {
      int[] actorSerials = new int[room.sectors.alive.size()];
      int writeIndex = 0;

      for (Integer aliveSerial : room.sectors.alive.keySet()) {
        actorSerials[writeIndex++] = aliveSerial;
      }

      return actorSerials;
    }
  }

  void markDestroyed(int[] actorSerials) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      markVisualCleanup(actorSerials);
      return;
    }
    synchronized (room) {
      markVisualCleanup(actorSerials);
    }
  }

  private void syncPositionGeneration() {
    if (room == null || room.sectors == null) {
      return;
    }
    long generation = room.sectors.entryGeneration;
    if (positionGeneration != generation) {
      synchronized (positionLock) {
        if (positionGeneration != generation) {
          spawnAnchors.clear();
          lastValidPositions.clear();
          positionGeneration = generation;
        }
      }
    }
  }

  private static boolean isValidNonZeroPosition(float[] pos) {
    if (pos == null
        || pos.length < 3
        || !Float.isFinite(pos[0])
        || !Float.isFinite(pos[1])
        || !Float.isFinite(pos[2])) {
      return false;
    }
    return pos[0] != 0.0f || pos[1] != 0.0f || pos[2] != 0.0f;
  }

  private static float[] copyPos(float[] pos) {
    return pos == null ? null : new float[] {pos[0], pos[1], pos[2]};
  }

  void recordValidPosition(int serial, float[] pos) {
    syncPositionGeneration();
    if (!isValidNonZeroPosition(pos)) {
      return;
    }
    synchronized (positionLock) {
      spawnAnchors.putIfAbsent(serial, copyPos(pos));
      lastValidPositions.put(serial, copyPos(pos));
    }
  }

  float[] lastValidPosition(int serial) {
    syncPositionGeneration();
    return copyPos(lastValidPositions.get(serial));
  }

  float[] spawnAnchor(int serial) {
    syncPositionGeneration();
    return copyPos(spawnAnchors.get(serial));
  }

  void seedAnchorFromSectorIfPresent(Session clientSession, int serial) {
    syncPositionGeneration();
    if (spawnAnchors.containsKey(serial)
        || clientSession == null
        || room == null
        || room.combatDb == null) {
      return;
    }
    Integer ordinal = registryIndex.get(serial);
    String stage = clientSession.currentStage();
    String sector = clientSession.combatSector();
    if (ordinal == null || ordinal < 0 || stage == null || stage.isBlank()
        || sector == null || sector.isBlank()) {
      return;
    }
    float[] anchor = loadSectorAnchor(stage, sector, ordinal);
    if (!isValidNonZeroPosition(anchor)) {
      return;
    }
    synchronized (positionLock) {
      if (spawnAnchors.putIfAbsent(serial, copyPos(anchor)) == null) {
        lastValidPositions.putIfAbsent(serial, copyPos(anchor));
      }
    }
  }

  private float[] loadSectorAnchor(String stage, String sector, int ordinal) {
    try (Connection conn = room.combatDb.open()) {
      long sectorRow = SdbSectorReader.sectorRowId(conn, stage, sector);
      if (sectorRow < 0L) {
        return null;
      }
      String posText = findPopPositionText(conn, sectorRow, stage, sector, ordinal);
      double[] coords = SdbSectorReader.parseVec(posText);
      if (coords == null || coords.length < 2) {
        return null;
      }
      float x = (float) coords[0];
      float y = coords.length >= 3 ? (float) coords[1] : 0.0f;
      float z = coords.length >= 3 ? (float) coords[2] : (float) coords[1];
      return new float[] {x, y, z};
    } catch (Exception failure) {
      log.debug("[combat] seedAnchorFromSectorIfPresent failed stage={} sector={} ord={}: {}",
          stage, sector, ordinal, failure.getMessage());
      return null;
    }
  }

  private static String findPopPositionText(
      Connection conn, long sectorRow, String stage, String sector, int ordinal) {
    List<SdbSectorReader.Pop> pops = SdbSectorReader.popInfos(conn, sectorRow);
    for (SdbSectorReader.Pop pop : pops) {
      if (pop.ordinal() == ordinal && pop.position() != null) {
        return pop.position();
      }
    }
    if (ordinal >= 0 && ordinal < pops.size() && pops.get(ordinal).position() != null) {
      return pops.get(ordinal).position();
    }
    for (SdbSectorReader.WaveGroup group : SdbSectorReader.waveGroups(conn, stage, sector)) {
      for (SdbSectorReader.WaveEntry entry : group.entries()) {
        if (entry.registryIndex() == ordinal && entry.position() != null) {
          return entry.position();
        }
      }
    }
    return null;
  }

  BoundedPositionResult resolveBoundedPosition(
      Session clientSession, int serial, float[] candidate) {
    syncPositionGeneration();
    seedAnchorFromSectorIfPresent(clientSession, serial);
    boolean candidateValid = isValidNonZeroPosition(candidate);
    synchronized (positionLock) {
      float[] anchor = spawnAnchors.get(serial);
      float[] lastValid = lastValidPositions.get(serial);
      if (!candidateValid) {
        float[] fallback = lastValid != null ? lastValid : anchor;
        return new BoundedPositionResult(copyPos(fallback), false, 0.0, 0.0);
      }
      if (anchor == null && lastValid == null) {
        spawnAnchors.put(serial, copyPos(candidate));
        lastValidPositions.put(serial, copyPos(candidate));
        return new BoundedPositionResult(copyPos(candidate), false, 0.0, 0.0);
      }
      float[] effectiveAnchor = anchor != null ? anchor : lastValid;
      if (anchor == null) {
        spawnAnchors.putIfAbsent(serial, copyPos(effectiveAnchor));
      }
      float[] base = lastValid != null ? lastValid : effectiveAnchor;
      BoundedPositionResult rejected = evaluateBounds(base, effectiveAnchor, candidate);
      if (rejected != null) {
        return rejected;
      }
      lastValidPositions.put(serial, copyPos(candidate));
      return new BoundedPositionResult(copyPos(candidate), false, 0.0, 0.0);
    }
  }

  private static BoundedPositionResult evaluateBounds(
      float[] base, float[] anchor, float[] candidate) {
    double stepH = Math.hypot((double) candidate[0] - base[0], (double) candidate[2] - base[2]);
    double stepV = Math.abs((double) candidate[1] - base[1]);
    double driftH = Math.hypot((double) candidate[0] - anchor[0], (double) candidate[2] - anchor[2]);
    double driftV = Math.abs((double) candidate[1] - anchor[1]);
    if (!Double.isFinite(stepH) || stepH > MAX_NPC_STEP_HORIZONTAL) {
      return new BoundedPositionResult(copyPos(base), true, stepH, MAX_NPC_STEP_HORIZONTAL);
    }
    if (!Double.isFinite(stepV) || stepV > MAX_NPC_STEP_VERTICAL) {
      return new BoundedPositionResult(copyPos(base), true, stepV, MAX_NPC_STEP_VERTICAL);
    }
    if (!Double.isFinite(driftH) || driftH > MAX_NPC_ANCHOR_DRIFT_HORIZONTAL) {
      return new BoundedPositionResult(copyPos(base), true, driftH, MAX_NPC_ANCHOR_DRIFT_HORIZONTAL);
    }
    if (!Double.isFinite(driftV) || driftV > MAX_NPC_ANCHOR_DRIFT_VERTICAL) {
      return new BoundedPositionResult(copyPos(base), true, driftV, MAX_NPC_ANCHOR_DRIFT_VERTICAL);
    }
    return null;
  }

  void markVisualCleanup(int[] actorSerials) {
    if (actorSerials != null) {
      for (int actorSerial : actorSerials) {
        room.sectors.alive.remove(actorSerial);
        lastValidPositions.remove(actorSerial);
        spawnAnchors.remove(actorSerial);
        destroyed.put(actorSerial, Boolean.TRUE);
      }
    }
  }

  void onNativeBossReplacement(int serial, String triggerNpcId) {
    if (triggerNpcId == null
        || triggerNpcId.isBlank()
        || serial <= 0
        || phaseStarted.contains(serial)) {
      return;
    }

    var next = opponents.get(serial);
    if (next == null
        || !"BOSS".equals(next.stats().actor().rank())
        || destroyed.containsKey(serial)) {
      return;
    }

    // MONSTER_SERIALS contains "frame#..." display markers, not authoritative SDB identities.
    for (var entry : opponents.entrySet()) {
      int prior = entry.getKey();
      var prev = entry.getValue();
      if (prior != serial
          && triggerNpcId.equals(prev.npcId())
          && Boolean.TRUE.equals(destroyed.get(prior))
          && "BOSS".equals(prev.stats().actor().rank())) {
        phaseStarted.add(serial);
        room.toughness.phase(serial, System.nanoTime());
        return;
      }
    }
  }

  void registerSummonedNpc(int serial, String stageId) {
    if (serial == 0 || stageId == null || stageId.isBlank()) {
      return;
    }
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      summonedStages.put(serial, stageId);
      return;
    }
    synchronized (room) {
      summonedStages.put(serial, stageId);
    }
  }

  boolean isSummonedNpc(int serial) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return summonedStages.containsKey(serial);
    }
    synchronized (room) {
      return summonedStages.containsKey(serial);
    }
  }

  void noteSummonedDeath(int serial) {
    String stageId = summonedStages.remove(serial);
    if (stageId != null && summonedDeadSerials.add(serial)) {
      summonedDeadStages.put(serial, stageId);
      summonedDeaths.add(stageId);
      room.sectors.alive.remove(serial);
      destroyed.put(serial, Boolean.TRUE);
    }
  }

  void recordSummonedDeath(int serial) {
    if (serial <= 0) {
      return;
    }
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      noteSummonedDeath(serial);
      return;
    }
    synchronized (room) {
      noteSummonedDeath(serial);
    }
  }

  List<Integer> deadSummonedSerials() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return readDeadSummonedSerials();
    }
    synchronized (room) {
      return readDeadSummonedSerials();
    }
  }

  private List<Integer> readDeadSummonedSerials() {
    if (summonedDeadSerials.isEmpty()) {
      return List.of();
    }
    var sorted = new java.util.ArrayList<>(summonedDeadSerials);
    java.util.Collections.sort(sorted);
    return List.copyOf(sorted);
  }

  List<Integer> reviveDeadSummonedNpcs(String stageId, int maxRevivesPerActor) {
    int cap = Math.max(0, maxRevivesPerActor);
    if (cap <= 0) {
      return List.of();
    }
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return reviveDeadSummonsOnWriter(stageId, cap);
    }
    synchronized (room) {
      return reviveDeadSummonsOnWriter(stageId, cap);
    }
  }

  private List<Integer> reviveDeadSummonsOnWriter(String stageId, int maxRevivesPerActor) {
    if (summonedDeadSerials.isEmpty()) {
      return List.of();
    }
    var candidates = new java.util.ArrayList<>(summonedDeadSerials);
    java.util.Collections.sort(candidates);
    var revived = new java.util.ArrayList<Integer>();
    for (int serial : candidates) {
      String deadStage = summonedDeadStages.get(serial);
      if (stageId != null && !stageId.isBlank() && deadStage != null && !stageId.equals(deadStage)) {
        continue;
      }
      int used = summonedReviveCounts.getOrDefault(serial, 0);
      if (used >= maxRevivesPerActor) {
        continue;
      }
      summonedDeadSerials.remove(serial);
      destroyed.remove(serial);
      summonedReviveCounts.put(serial, used + 1);
      String restoreStage = (deadStage != null && !deadStage.isBlank()) ? deadStage : stageId;
      if (restoreStage != null && !restoreStage.isBlank()) {
        summonedStages.put(serial, restoreStage);
      }
      double maxHp = room.monsterHealth.maximum(serial);
      double restoredHp = maxHp > 0.0 ? maxHp : 1000.0;
      room.monsterHealth.setMaximum(serial, restoredHp);
      room.monsterHealth.setRemaining(serial, restoredHp);
      room.sectors.alive.put(serial, Boolean.TRUE);
      revived.add(serial);
    }
    return List.copyOf(revived);
  }

  int registerIntrusionNpc(Session clientSession, String npcId) {
    if (npcId == null || npcId.isBlank()) {
      return 0;
    }
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return registerIntrusionOnWriter(clientSession, npcId);
    }
    synchronized (room) {
      return registerIntrusionOnWriter(clientSession, npcId);
    }
  }

  private int registerIntrusionOnWriter(Session clientSession, String npcId) {
    int serial = room.waveSerials.next();
    namesBySerial.put(serial, "intrusion#" + npcId);
    intrusionNpcs.put(serial, npcId);
    if (clientSession != null) {
      clientSession.questNpc(serial, npcId);
    }
    double maxHp = resolveNpcMaxHp(npcId, 0.0, 0);
    destroyed.remove(serial);
    room.monsterHealth.setMaximum(serial, maxHp);
    room.monsterHealth.setRemaining(serial, maxHp);
    registerAlive(serial, npcId);
    room.sectors.alive.put(serial, Boolean.TRUE);
    bindOpponentIfAvailable(serial, npcId);
    return serial;
  }

  Map<Integer, String> intrusionNpcs() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return Map.copyOf(intrusionNpcs);
    }
    synchronized (room) {
      return Map.copyOf(intrusionNpcs);
    }
  }

  boolean applyMonsterTransform(int serial, String targetNpcId, double profileMaxHp, int profileLevel) {
    if (serial <= 0 || targetNpcId == null || targetNpcId.isBlank()) {
      return false;
    }
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return applyTransformOnWriter(serial, targetNpcId, profileMaxHp, profileLevel);
    }
    synchronized (room) {
      return applyTransformOnWriter(serial, targetNpcId, profileMaxHp, profileLevel);
    }
  }

  private boolean applyTransformOnWriter(
      int serial, String targetNpcId, double profileMaxHp, int profileLevel) {
    if (destroyed.containsKey(serial)) {
      return false;
    }
    boolean aliveInRoom =
        room.sectors.alive.containsKey(serial) || room.monsterHealth.remaining(serial) > 0.0;
    if (!aliveInRoom) {
      return false;
    }
    double oldMax = room.monsterHealth.maximum(serial);
    double oldCur = room.monsterHealth.remaining(serial);
    double ratio = 1.0;
    if (oldMax > 0.0 && oldCur > 0.0) {
      ratio = Math.clamp(oldCur / oldMax, 0.0, 1.0);
    }
    double targetMaxHp = resolveNpcMaxHp(targetNpcId, profileMaxHp, profileLevel);
    if (targetMaxHp <= 0.0) {
      targetMaxHp = oldMax > 0.0 ? oldMax : 1000.0;
    }
    double nextCur = Math.max(1.0, Math.round(targetMaxHp * ratio));
    room.monsterHealth.setMaximum(serial, targetMaxHp);
    room.monsterHealth.setRemaining(serial, nextCur);
    transformedForms.put(serial, targetNpcId);
    bindOpponentIfAvailable(serial, targetNpcId);
    return true;
  }

  String transformedForm(int serial) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return transformedForms.get(serial);
    }
    synchronized (room) {
      return transformedForms.get(serial);
    }
  }

  private double resolveNpcMaxHp(String npcId, double profileMaxHp, int profileLevel) {
    if (room.formulas != null) {
      var stats = room.formulas.get(npcId);
      if (stats.isPresent() && stats.get().maxHp() > 0L) {
        return (double) stats.get().maxHp();
      }
    }
    if (Double.isFinite(profileMaxHp) && profileMaxHp > 0.0) {
      return profileMaxHp;
    }
    long waveHp = WaveSpawner.hpOf(npcId);
    if (waveHp > 0L) {
      return (double) waveHp;
    }
    if (profileLevel > 0) {
      return Math.max(1000.0, profileLevel * 100.0);
    }
    return 1000.0;
  }

  private void bindOpponentIfAvailable(int serial, String npcId) {
    if (room.formulas == null) {
      return;
    }
    var found = room.formulas.get(npcId);
    if (found.isPresent()) {
      opponents.put(serial, new Opponent(npcId, found.get()));
    }
  }

  List<String> takeSummonedDeaths() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return drainSummonedDeaths();
    }
    synchronized (room) {
      return drainSummonedDeaths();
    }
  }

  private List<String> drainSummonedDeaths() {
    if (summonedDeaths.isEmpty()) {
      return List.of();
    }
    var batch = List.copyOf(summonedDeaths);
    summonedDeaths.clear();
    return batch;
  }
}
