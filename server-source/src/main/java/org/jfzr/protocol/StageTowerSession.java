// 【模块职责】持有塔模式会话并根据区块和结算状态推进塔波次。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.session.Session;

final class StageTowerSession {
  private final StageCombatState room;
  volatile org.jfzr.combat.ChaosTower current;
  private volatile Session ownerSession;

  StageTowerSession(StageCombatState room) {
    this.room = room;
  }

  /** Mode only; callers that use the mutable tower still follow its existing owner/monitor paths. */
  boolean hasTower() {
    return current != null;
  }

  org.jfzr.combat.ChaosTower tower() {
    return current;
  }

  void tower(org.jfzr.combat.ChaosTower chaosTower) {
    current = chaosTower;
    if (chaosTower == null) {
      ownerSession = null;
    }
  }

  /** An ordinary entry in an already ordinary room has no tower state to mutate. */
  void configureEntryTower(Session owner, org.jfzr.combat.ChaosTower route) {
    StageCombatCoordinator.requireLiveRoomOwner(room, owner);
    if (room.detached || route != null || hasTower()) {
      if (route != null) {
        route.bindOwnerDifficulty(owner);
      }
      room.tower(route);
      if (route != null) {
        ownerSession = owner;
      }
    }
  }

  void claimTowerBuff(byte[] body) {
    if (room.towerMayAdvance() && body != null && (body.length == 0 || body.length == 3)) {
      if (current.claim(room.modifiers, System.nanoTime())) {
        current.syncSnapshot(ownerSession, org.jfzr.combat.ChaosTower.SYNC_BUFF);
      }
    }
  }

  boolean towerMayAdvance() {
    return current != null
        && room.sectors.cleared
        && room.sectors.alive.isEmpty()
        && !room.settlement.read().done()
        && !org.jfzr.world.stage.StageWaveRuntime.isDungeonPlayerDead(ownerSession);
  }

  boolean towerWaveDue() {
    return current != null
        && current.hasWave()
        && room.sectors.classified.size() > 0
        && room.sectors.alive.isEmpty()
        && !room.sectors.cleared;
  }

  boolean checkTowerClear(Session clientSession, int livingCount, int classifiedCount) {
    if (livingCount != 0
        || !room.roster.pendingAlive.isEmpty()
        || classifiedCount <= 0
        || current.hasWave()
        || room.sectors.cleared
        || room.settlement.read().done()) {
      return false;
    }

    room.settlement.requireWriter();
    room.sectors.cleared = true;
    if (clientSession != null) {
      ownerSession = clientSession;
      clientSession.clearedSectors().add(org.jfzr.combat.ChaosTower.ID + "/Floor" + current.number());
    }
    current.markFloorCleared(System.currentTimeMillis());
    if (current.last()) {
      room.settlement.publish();
    } else {
      current.syncSnapshot(clientSession, org.jfzr.combat.ChaosTower.SYNC_CLEAR);
    }

    return true;
  }
}
