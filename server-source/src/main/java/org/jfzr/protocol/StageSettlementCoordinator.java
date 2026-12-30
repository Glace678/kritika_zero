// 【模块职责】管理同一房间的首领身份、结算声明与重试。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;



final class StageSettlementCoordinator {
  static void setBossSerial(StageCombatState room, int serial) {
    if (room.detached) {
      synchronized (room) {
        room.settlement.boss(serial);
      }
      return;
    }
    room.settlement.boss(serial);
  }

  static StageSettlementState.Snapshot settlementSnapshot(StageCombatState room) {
    if (room.detached) {
      synchronized (room) {
        return room.settlement.read();
      }
    }
    return room.settlement.read();
  }

  static int bossSerial(StageCombatState room) {
    return settlementSnapshot(room).bossSerial();
  }

  static boolean isBossSerial(StageCombatState room, int serial) {
    return settlementSnapshot(room).isBoss(serial);
  }

  static boolean settlementDone(StageCombatState room) {
    return settlementSnapshot(room).done();
  }

  /** An owner-lane command may reserve only the sector epoch it observed before queueing. */
  static long settlementEpoch(StageCombatState room) {
    return settlementSnapshot(room).epoch();
  }

  static long reserveSettlement(StageCombatState room, long epoch) {
    if (room.detached) {
      synchronized (room) {
        return room.settlement.reserve(epoch);
      }
    }
    return room.settlement.reserve(epoch);
  }

  static long reserveSettlement(StageCombatState room) {
    if (room.detached) {
      synchronized (room) {
        return room.settlement.reserve(room.settlement.read().epoch());
      }
    }
    return room.settlement.reserve(room.settlement.read().epoch());
  }

  static void retrySettlement(StageCombatState room, long claim) {
    if (room.detached) {
      synchronized (room) {
        room.settlement.retry(claim);
      }
      return;
    }
    room.settlement.retry(claim);
  }

  static boolean takeSettlementRequested(StageCombatState room) {
    return reserveSettlement(room) >= 0;
  }
}
