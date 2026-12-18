/*
 * 【模块职责】复核普通房间重新发布基础怪时，同一次出生不会被计为两个敌人。
 * 【上游入口与下游输出】通过真实 StageCombatState 的出怪采集、移动、死亡通知与换区入口读回状态。
 * 【线程模型与不变量】本机内嵌频道单线程，不启动监听，无玩家库；怪物种类来自只读原版 XML。
 * 【安全修改指南】只传入授权静态 Resource 根；HP 和位置是显式房间夹具，不是游戏实机证据。
 */
package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Map;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RoomSpawnIdentityRegression {
  private static final String NPC = "HobGoblinWorker";
  private static final int PLAYER = 2468;
  private static final long HEALTH = 237;

  public static void main(String[] args) {
    NpcClassifier.bindResourceRoot(Path.of(args[0]).toAbsolutePath().toString());
    require(NpcClassifier.kindOf(NPC) == NpcClassifier.Kind.HOSTILE, "official actor classification");
    var channel = new EmbeddedChannel();
    try {
      var session = new Session("isolated-room", channel, Stage.GAME);
      session.playerSerial(PLAYER);
      session.identityFrameSent(true);
      session.scenePosition(new float[] {10, 0, 10});
      session.sceneDirection(new float[] {1, 0, 0});
      var room = session.stageRoom().combat();
      room.noteFrame(session, 0, 0x1DD9, littleEndian(8).putInt(0).putInt(PLAYER).array());
      room.setCurrentSector(session, "Sector01");
      classifyAndReplay(session, room);
      lifetime(session, room);
    } finally {
      channel.finishAndReleaseAll();
    }

    System.out.println("ROOM_SPAWN_IDENTITY passed=true room_component=true tcp=false");
  }

  private static void classifyAndReplay(Session session, StageCombatState room) {
    int first = room.baseSerial(0);
    require(first == room.baseSerial(0), "stable fixture source");
    announce(session, room, 0, first);
    require(room.pendingAliveCount() == 1 && room.sectorClassified() == 0, "awaiting identity");
    session.questNpc(first, NPC);
    require(room.flushPendingAlive(session) == 1, "resolve official actor once");
    announce(session, room, 0, first);
    require(room.sectorClassified() == 1 && room.sectorAliveCount() == 1, "duplicate classification");
    require(room.sectorKindCount().equals(Map.of("HOSTILE", 1)), "duplicate kind totals");
    require(room.monsterMaxHp(first) == HEALTH && room.monsterMaxHp(12) == -1, "server HP source");
  }

  private static void lifetime(Session session, StageCombatState room) {
    int first = room.baseSerial(0);
    int second = room.baseSerial(1);
    session.questNpc(second, NPC);
    announce(session, room, 1, second);
    room.observeMotion(session, new Packet(43186,
        littleEndian(20).putInt(PLAYER).putFloat(12).putFloat(0).putFloat(11).putInt(0).array()));
    // Simulate a server-observed lethal hit without sending a client hit report.
    session.combatMonsterHp(first, 0);
    require(!room.onMonsterDeath(session, first), "another live enemy must keep this sector open");
    announce(session, room, 0, first);
    require(room.sectorAliveCount() == 1 && room.sectorClassified() == 2, "no respawn on reannouncement");
    room.setCurrentSector(session, "Sector02");
    require(room.sectorClassified() == 0 && room.monsterMaxHp(first) == -1, "old sector bindings cleared");
    int fresh = room.baseSerial(0);
    require(fresh != first && fresh != second, "next sector must allocate a fresh serial");
    session.questNpc(fresh, NPC);
    announce(session, room, 0, fresh);
    require(room.sectorClassified() == 1 && room.sectorAliveCount() == 1, "new sector starts clean");
    session.leaveStageRoom();
    require(session.stageRoom().combat().sectorClassified() == 0, "new room starts clean");
  }

  private static void announce(Session session, StageCombatState room, int slot, int serial) {
    room.noteFrame(session, slot, 0xF704,
        StageCombatState.buildCreatePopInfoNpc(slot, serial, PLAYER, HEALTH, HEALTH));
  }

  private static ByteBuffer littleEndian(int length) {
    return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
