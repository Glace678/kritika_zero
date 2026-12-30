// 【模块职责】协调合法房间所有者的移动、读条、技能消耗与练习状态。
// 【上游入口与下游输出】从 StageRoom 的房间对象接入，继续使用原有协议、公式表和结算器。
// 【线程模型与不变量】实时房间保留所有者事件循环；离线模式使用同一房间监视器，不以领域对象替代原锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更须核对房间所有权、重复帧与重置代次，不能预判玩家输入。
package org.jfzr.protocol;

import org.jfzr.combat.NativeLaunchBook;
import org.jfzr.combat.SkillBlessingBook;
import org.jfzr.combat.SkillCast;

import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.session.Session;

final class StageCombatCoordinator {
  static Runnable writerFor(StageCombatState room, Runnable liveWriter) {
    if (liveWriter != null) {
      return liveWriter;
    }
    return () -> {
      if (!Thread.holdsLock(room)) {
        throw new IllegalStateException("Detached room writes require the battle monitor");
      }
    };
  }

  static org.jfzr.physics.Vec observeMotion(StageCombatState room, Session clientSession, Packet packet) {
    if (!room.detached) {
      requireLiveRoomOwner(room, clientSession);
      return recordMotion(room, clientSession, packet);
    }
    synchronized (room) {
      return recordMotion(room, clientSession, packet);
    }
  }

  static void requireLiveRoomOwner(StageCombatState room, Session clientSession) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      if (clientSession == null || clientSession.stageRoom().combat() != room) {
        throw new IllegalStateException("Room mutation requires the current room session");
      }
    }
  }

  private static final int OP_REBIRTH_POS = 0x0968;
  private static final double MIN_NPC_FACING_STEP = 0.01;

  static org.jfzr.physics.Vec recordMotion(StageCombatState room, Session clientSession, Packet packet) {
    long now = System.nanoTime();
    room.geometry.observe(clientSession, packet, now);
    refreshNpcPoses(room, clientSession, packet);
    var point = room.geometry.acceptedPosition(now);
    if (room.physics.enabled() && point != null && room.activePreload != null) {
      var sector = room.activePreload.get(clientSession.currentStage(),
          room.sectors.sectorOf(clientSession));
      if (sector != null) {
        room.physics.observe(clientSession.playerSerial(), sector.map(), point, now);
      } else {
        room.physics.remove(clientSession.playerSerial());
      }
    }
    return point;
  }

  private static void refreshNpcPoses(StageCombatState room, Session clientSession, Packet packet) {
    if (clientSession == null
        || packet == null
        || clientSession.villageEntry()
        || packet.opcode() == OP_REBIRTH_POS
        || !LootPositionCodec.supports(packet.opcode())) {
      return;
    }
    try {
      for (LootPositionCodec.Position sample : LootPositionCodec.read(packet.opcode(), packet.body())) {
        refreshNpcPose(room, clientSession, sample);
      }
    } catch (IllegalArgumentException invalid) {
      CombatHandler.log.debug(
          "[combat] 忽略无效 NPC 位置上报 op=0x{} len={}: {}",
          Integer.toHexString(packet.opcode()),
          packet.bodyLength(),
          invalid.getMessage());
    }
  }

  private static void refreshNpcPose(
      StageCombatState room, Session clientSession, LootPositionCodec.Position sample) {
    if (!isKnownHostileNpc(room, clientSession, sample.serial())
        || !Float.isFinite(sample.x())
        || !Float.isFinite(sample.y())
        || !Float.isFinite(sample.z())) {
      return;
    }
    float[] previous = clientSession.lootPosition(sample.serial());
    if (previous == null
        || previous.length < 3
        || !Float.isFinite(previous[0])
        || !Float.isFinite(previous[2])) {
      clientSession.lootPosition(sample.serial(), sample.vector());
      return;
    }
    double dx = sample.x() - previous[0];
    double dz = sample.z() - previous[2];
    double distance = Math.hypot(dx, dz);
    if (Double.isFinite(distance) && distance > MIN_NPC_FACING_STEP) {
      room.geometry.npc(
          sample.serial(),
          new org.jfzr.combat.EncounterGeometry.Pose(
              sample.x(), sample.z(), dx / distance, dz / distance));
      clientSession.lootPosition(sample.serial(), sample.vector());
    }
  }

  private static boolean isKnownHostileNpc(StageCombatState room, Session clientSession, int serial) {
    if (serial == 0
        || serial == clientSession.playerSerial()
        || room.roster.destroyed.containsKey(serial)
        || room.roster.monsterHp(serial) == 0.0) {
      return false;
    }
    return room.roster.opponents.containsKey(serial) || room.sectors.alive.containsKey(serial);
  }

  static SkillCast.PaidPractice paidPractice(StageCombatState room,
      Session owner, org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    if (!room.detached) {
      requireLiveRoomOwner(room, owner);
      return paidAtOrigin(room, owner, origin);
    }
    synchronized (room) {
      return paidAtOrigin(room, owner, origin);
    }
  }

  static SkillCast.PaidPractice paidAtOrigin(StageCombatState room,
      Session owner, org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    if (origin == null || !room.geometry.stillAtPracticeOrigin(origin)) {
      return null;
    }
    return room.casts.paidPractice(owner);
  }

  static boolean useSkill(StageCombatState room, Session clientSession, byte[] body) {
    return useSkill(room, clientSession, body, null, null, null);
  }

  static boolean useSkill(StageCombatState room, Session actor, byte[] body, NativeLaunchBook launches,
      SkillBlessingBook book, java.util.function.Consumer<Packet> changes) {
    if (!room.detached) {
      requireLiveRoomOwner(room, actor);
      return admitCast(room, actor, body, launches, book, changes);
    }
    synchronized (room) {
      return admitCast(room, actor, body, launches, book, changes);
    }
  }

  static boolean admitCast(StageCombatState room, Session actor, byte[] body, NativeLaunchBook launches,
      SkillBlessingBook book, java.util.function.Consumer<Packet> changes) {
    long now = System.nanoTime();
    if (room.combatDb == null || !room.casts.start(room.combatDb, room.combatResources, actor, body, now,
        launches)) {
      return false;
    }
    if (room.blessings != null && book != null && room.towerSession.current == null
        && !room.settlement.read().limitsCombat()) {
      room.blessings.paid(room.combatDb, room.combatResources, actor, room.casts.paidContact(), book,
          now, changes);
    }
    return true;
  }

  static Map<String, Double> panel(StageCombatState room, Session actor) {
    if (!room.detached) {
      requireLiveRoomOwner(room, actor);
      return panel(room, actor, System.nanoTime());
    }
    synchronized (room) {
      return panel(room, actor, System.nanoTime());
    }
  }

  static Map<String, Double> panel(StageCombatState room, Session actor, long now) {
    if (room.blessings == null) {
      return actor.actorStatusValues();
    }
    return room.blessings.panel(actor, now);
  }

  static int reserveBlessingSerial(StageCombatState room, int ownerSerial) {
    if (!room.detached) {
      room.monsterHealth.requireOwner();
      return nextBlessingSerial(room, ownerSerial);
    }
    synchronized (room) {
      return nextBlessingSerial(room, ownerSerial);
    }
  }

  static int nextBlessingSerial(StageCombatState room, int ownerSerial) {
    int key = room.nextWaveSerial();
    if (key <= 0 || key >= 0x50000000 || key == ownerSerial || room.roster.namesBySerial.containsKey(key)
        || room.waveSerials.contains(key) || key == StageSettlementCoordinator.bossSerial(room)) {
      return 0;
    }
    return key;
  }

  static void observeBlessing(StageCombatState room, Database db, Session actor, Packet packet) {
    requireLiveRoomOwner(room, actor);
    if (db == room.combatDb && room.towerSession.current == null
        && !room.settlement.read().limitsCombat() && room.blessings != null) {
      room.blessings.observe(actor, packet);
    }
  }

  static void clearBlessings(StageCombatState room) {
    if (room.blessings != null) {
      room.blessings.clear();
    }
  }

  /** Only the owner's event loop can issue this command. Check the current room before touching its cast. */
  static boolean requestPracticeReset(StageCombatState room, Database db, Session actor) {
    if (!room.detached) {
      return resetAuthorizedPractice(room, db, actor);
    }
    synchronized (room) {
      return resetAuthorizedPractice(room, db, actor);
    }
  }

  static boolean resetAuthorizedPractice(StageCombatState room, Database db, Session actor) {
    if (actor == null || actor.stageRoom().combat() != room || actor.channel() == null
        || !actor.channel().isActive() || !actor.channel().eventLoop().inEventLoop()
        || db != room.combatDb || room.towerSession.current != null
        || room.settlement.read().limitsCombat() || room.formulas == null) {
      return false;
    }
    return room.casts.resetPracticeCooldowns(db, actor);
  }
}
