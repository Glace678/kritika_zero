// 【模块职责】持有区块代次、存活分类、清场状态与传送门推进。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.config.ServerConfig;
import org.jfzr.session.Session;
import static org.jfzr.protocol.CombatHandler.log;

final class StageSectorProgress {
  private final StageCombatState room;
  // Unlike the settlement claim version, this changes only when this room resets its sector.
  volatile long entryGeneration;
  final Map<Integer, Boolean> alive = new ConcurrentHashMap<>();
  final Map<String, Integer> kindCounts = new ConcurrentHashMap<>();
  final Map<Integer, NpcClassifier.Kind> classified = new java.util.HashMap<>();
  final AtomicReference<String> fallback = new AtomicReference<>("Sector01");
  volatile boolean cleared;

  StageSectorProgress(StageCombatState room) {
    this.room = room;
  }

  Map<String, Integer> sectorKindCount() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return Map.copyOf(kindCounts);
    }
    synchronized (room) {
      return Map.copyOf(kindCounts);
    }
  }

  int sectorClassified() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return classified.size();
    }
    synchronized (room) {
      return classified.size();
    }
  }

  int sectorAliveCount() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return alive.size();
    }
    synchronized (room) {
      return alive.size();
    }
  }

  String sectorOf(Session clientSession) {
    if (clientSession == null) {
      return fallback.get();
    } else {
      String combatSector = clientSession.combatSector();
      return combatSector != null && !combatSector.isBlank() ? combatSector : "Sector01";
    }
  }

  void setCurrentSector(Session clientSession, String inputSector) {
    transitionSector(clientSession, inputSector, false);
  }

  /** Applies a validated link or floor transition once, including entry into a same-named sector. */
  void enterSectorAfterGate(Session clientSession, String inputSector) {
    if (inputSector == null || inputSector.isBlank()) {
      throw new IllegalArgumentException("Missing destination sector");
    }
    transitionSector(clientSession, inputSector, true);
  }

  void transitionSector(Session clientSession, String inputSector, boolean newInstance) {
    if (!room.detached) {
      StageCombatCoordinator.requireLiveRoomOwner(room, clientSession);
      setSector(clientSession, inputSector, newInstance);
      return;
    }
    synchronized (room) {
      setSector(clientSession, inputSector, newInstance);
    }
  }

  void setSector(Session clientSession, String inputSector, boolean newInstance) {
    String previousSector =
        clientSession == null ? fallback.get() : clientSession.combatSector();
    boolean changed = inputSector != null && !inputSector.isBlank() && !inputSector.equals(previousSector);
    if (newInstance || changed) {
      resetSectorClear();
    }
    if (changed) {
      log.info(
          "[combat] \u5f53\u524d\u6247\u533a {} \u2192 {}\uff08\u95e8\u69db {}\uff09",
          new Object[] {previousSector, inputSector, ServerConfig.sectorClearRemain(inputSector)});
    }

    if (clientSession == null) {
      fallback.set(inputSector);
    } else {
      clientSession.combatSector(inputSector);
    }
    if ((newInstance || changed) && room.physics.enabled()) {
      refreshPhysicsForSector(clientSession, sectorOf(clientSession));
    }

    if (inputSector == null || inputSector.isBlank()) {
      return;
    }
    List<String> entries = clientSession == null
        ? NpcClassifier.basePopInfos(inputSector) : clientSession.baseNpcIds();
    int hostileCount = 0;
    for (String id : entries) {
      if (NpcClassifier.countsForClear(id)) {
        hostileCount++;
      }
    }
    log.info("[combat] 已预加载基础 PopInfos：{} 共 {} 条（敌对怪 {} 只）",
        inputSector, entries.size(), hostileCount);
    room.roster.flushPendingAlive(clientSession);
  }

  void refreshPhysicsForSector(Session clientSession, String sectorId) {
    if (!room.physics.enabled()) {
      return;
    }
    String stage = clientSession == null ? room.boundStage : clientSession.currentStage();
    if ((stage == null || stage.isBlank()) && room.boundStage != null) {
      stage = room.boundStage;
    }
    var preload = room.activePreload;
    var sector = preload == null ? null : preload.get(stage, sectorId);
    if (sector == null) {
      log.debug(
          "[combat] 扇区物理障碍物未命中预加载映射：stage={}, sector={}，刷新为空障碍物世界",
          stage,
          sectorId);
      room.refreshPhysicsForMap(null);
      return;
    }
    room.refreshPhysicsForMap(sector.map());
  }

  void setCurrentSectorQuiet(Session clientSession, String inputSector) {
    if (clientSession == null) {
      fallback.set(inputSector);
    } else {
      clientSession.combatSector(inputSector);
      if (inputSector != null && !inputSector.isBlank()) {
        log.info("[combat] 已切换扇区 {}（静默：不重置清图状态）", inputSector);
      }
    }
  }

  String currentSector() {
    return fallback.get();
  }

  boolean isBossSector() {
    return room.isBossSector(null);
  }

  boolean isBossSector(Session clientSession) {
    if (clientSession != null) {
      return clientSession.combatBossSector();
    } else {
      String currentSectorOf = sectorOf(clientSession);
      return currentSectorOf != null && currentSectorOf.startsWith("Sector03");
    }
  }

  boolean onMonsterDeath(Session clientSession, int inputNpcSerial) {
    room.settlement.requireWriter();
    room.toughness.remove(inputNpcSerial);
    room.physics.remove(inputNpcSerial);
    if (clientSession != null) {
      clientSession.noteQuestDeath(inputNpcSerial);
    }
    room.roster.noteSummonedDeath(inputNpcSerial);

    alive.remove(inputNpcSerial);
    room.roster.destroyed.put(inputNpcSerial, Boolean.TRUE);
    noteBossDeath(inputNpcSerial);
    return room.sendSectorClearProbe(clientSession, "HP\u5f52\u96f6");
  }

  boolean onActorDestroyed(Session clientSession, int actorSerial) {
    // Live scene acknowledgements may remove visual objects, but cannot credit XP,
    // award loot, open a gate or settle a boss. Authoritative HP=0 does that once.
    if (clientSession != null) {
      return false;
    }

    room.settlement.requireWriter();
    room.roster.noteSummonedDeath(actorSerial);

    alive.remove(actorSerial);
    room.roster.destroyed.put(actorSerial, Boolean.TRUE);
    noteBossDeath(actorSerial);
    return room.sendSectorClearProbe(clientSession, "0x8C56");
  }

  void noteBossDeath(int inputNpcSerial) {
    if (room.settlement.markDead(inputNpcSerial)) {
      StageCombatCoordinator.clearBlessings(room);
      log.info("[combat] ★★★领主区真 boss serial={} 已死亡 ⇒ 满足结算前置条件", inputNpcSerial);
    }
  }

  boolean sendSectorClearProbe(Session clientSession, String reason) {
    StageCombatCoordinator.requireLiveRoomOwner(room, clientSession);
    int livingCount = alive.size();
    int knownNpcCount = room.roster.namesBySerial.size();
    String currentSectorOf = sectorOf(clientSession);
    int clearThreshold = room.towerSession.current != null ? 0 : ServerConfig.sectorClearRemain(currentSectorOf);
    int classifiedCount = classified.size();
    log.info(
        "[combat] 清图进度[{}]：存活={} ≤ 门槛={}（已知NPC={}）{}",
        new Object[] {
          reason,
          livingCount,
          clearThreshold,
          knownNpcCount,
          livingCount <= clearThreshold ? " \u21d2 \u5224\u5b9a\u5df2\u6e05\u5b8c" : ""
        });
    if (room.towerSession.current != null) {
      return room.towerSession.checkTowerClear(clientSession, livingCount, classifiedCount);
    }
    if (clientSession != null && clientSession.stageRoom().waves().needsClearCheck(clientSession)
        && clientSession.stageRoom().waves().blocksClear(
            clientSession, room.roster.defeatedWaveNpcCounts(clientSession))) {
      return false;
    }
    if (room.isBossSector(clientSession)) {
      return checkBossClear(livingCount);
    }
    return checkOrdinarySectorClear(
        clientSession,
        reason,
        currentSectorOf,
        livingCount,
        clearThreshold,
        knownNpcCount,
        classifiedCount);
  }

  boolean checkBossClear(int livingCount) {
    var before = room.settlement.read();
    if (!before.bossDead()) {
      log.info("[combat] ★★★【领主区】等待终结 BOSS 死亡后结算（小怪剩余={} 不参与领主区判定）", livingCount);
      return false;
    }
    if (before.done()) {
      log.info("[combat] ★★★领主区终结 BOSS 已死亡 ⇒ 结算已下发过（防重）");
      return false;
    }
    room.settlement.publish();
    log.info(
        "[combat] ★★★领主区终结 BOSS serial={} 已死亡（小怪剩余={}，不参与判定） ⇒ 【结算流程】下发官方结算序列",
        before.bossSerial(), livingCount);
    return true;
  }

  boolean checkOrdinarySectorClear(Session session, String reason, String sector, int livingCount,
      int clearThreshold, int knownNpcCount, int classifiedCount) {
    if (cleared || knownNpcCount <= 0) {
      return false;
    }
    if (classifiedCount <= 0) {
      log.info("[combat] 清图进度[{}]：已知NPC={} 但尚未分类任何怪（分类表未就绪）⇒ 暂不判清", reason, knownNpcCount);
      return false;
    }
    if (livingCount > clearThreshold) {
      return false;
    }
    rememberClearedSector(session);
    cleared = true;
    log.info("[combat] ★★★区域清空{}：存活={} ≤ 门槛={} ⇒ 下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门）",
        sector == null ? "" : " " + sector, livingCount, clearThreshold);
    return true;
  }

  private static void rememberClearedSector(Session session) {
    if (session == null || session.combatSector() == null) {
      return;
    }
    String stage = session.currentStage() == null ? "" : session.currentStage();
    session.clearedSectors().add(stage + "/" + session.combatSector());
    log.info("[combat] ★记录已清扇区：{}（本局已清 {} 个）", session.combatSector(), session.clearedSectors().size());
  }

  void resetSectorClear() {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      resetSectorOnWriter();
      return;
    }
    synchronized (room) {
      resetSectorOnWriter();
    }
  }

  void resetSectorOnWriter() {
    room.waveSerials.clearSector();
    room.toughness.reset();
    room.roster.destroyed.clear();
    alive.clear();
    kindCounts.clear();
    classified.clear();
    room.roster.pendingAlive.clear();
    room.roster.registryIndex.clear();
    room.roster.namesBySerial.clear();
    room.monsterHealth.clearSector();
    room.roster.opponents.clear();
    room.roster.phaseStarted.clear();
    room.roster.summonedStages.clear();
    room.roster.summonedDeadSerials.clear();
    room.roster.baseSerials.clear();
    room.casts.clearWindow();
    room.geometry.reset();
    room.physics.clear();
    if (room.detachedWaveReplies != null) {
      room.detachedWaveReplies.reset();
    }
    cleared = false;
    room.settlement.reset();
    entryGeneration++;
    log.info("[combat] 已重置清图/怪物 Serial 状态（进入新区域，存活登记已清空）");
  }
}
