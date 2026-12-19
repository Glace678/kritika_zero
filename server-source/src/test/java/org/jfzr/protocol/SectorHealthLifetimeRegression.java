/*
 * 【模块职责】验证副本怪物当前生命与最大生命具有相同房间/扇区寿命。
 * 【上游入口与下游输出】通过真实房间出怪、死亡、换区接口及 Session 门面读写状态。
 * 【线程模型与不变量】单内嵌频道，无监听或数据库，使用显式的正常受伤/死亡夹具。
 * 【安全修改指南】输入只读授权静态 Resource；不得使用真实角色或宣称已验证完整伤害或掉落链。
 */
package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Path;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class SectorHealthLifetimeRegression {
  private static final String NPC = "HobGoblinWorker";
  private static final int PLAYER = 5828;
  private static final long MAX = 373;
  private static final double REMAINING = 250;

  public static void main(String[] args) {
    NpcClassifier.bindResourceRoot(Path.of(args[0]).toAbsolutePath().toString());
    require(NpcClassifier.kindOf(NPC) == NpcClassifier.Kind.HOSTILE, "official actor source");
    var channel = new EmbeddedChannel();
    try {
      var session = new Session("isolated-health-room", channel, Stage.GAME);
      session.playerSerial(PLAYER);
      var room = session.stageRoom().combat();
      room.setCurrentSector(session, "Sector01");
      if (args.length == 2 && args[1].equals("same-sector-reset")) {
        verifySameSectorReset(session, room);
        return;
      }

      int defeated = spawn(session, room, 0);
      int survivor = spawn(session, room, 1);
      encounter(session, room, defeated, survivor);
      room.resetSectorClear();
      room.setCurrentSector(session, "Sector02");
      require(session.combatMonsterHp(defeated) == -1, "defeated HP leaked into next sector");
      require(session.combatMonsterHp(survivor) == -1, "damaged HP leaked into next sector");
      require(room.monsterMaxHp(defeated) == -1 && room.monsterMaxHp(survivor) == -1, "old ceilings");
      int next = spawn(session, room, 0);
      require(next != defeated && next != survivor && session.combatMonsterHp(next) == -1,
          "fresh spawn inherited predecessor health");
      session.combatMonsterHp(next, REMAINING);
      session.leaveStageRoom();
      require(session.combatMonsterHp(next) == -1, "departed room health leaked to its successor");
      // The old room remains an isolated instance; clearing the new one cannot mutate it.
      session.resetQuestActors();
      require(room.monsterMaxHp(next) == MAX, "replacement room mutated departed room");
    } finally {
      channel.finishAndReleaseAll();
    }

    System.out.println("SECTOR_HEALTH_LIFETIME passed=true room_component=true fixture_damage=true tcp=false");
  }

  private static void verifySameSectorReset(Session session, StageCombatState room) {
    int old = spawn(session, room, 0);
    session.combatMonsterHp(old, REMAINING);
    room.resetSectorClear();
    room.setCurrentSector(session, "Sector01");
    require(session.combatMonsterHp(old) == -1 && room.monsterMaxHp(old) == -1,
        "same-sector reset retained old remaining HP");
    int newSerial = spawn(session, room, 0);
    require(newSerial != old && session.combatMonsterHp(newSerial) == -1, "old HP reached replacement spawn");
    System.out.println("SAME_SECTOR_RESET passed=true room_component=true");
  }

  private static void encounter(Session session, StageCombatState room, int defeated, int survivor) {
    session.combatMonsterHp(survivor, REMAINING);
    require(spawn(session, room, 1) == survivor, "same-sector reannouncement changed identity");
    require(session.combatMonsterHp(survivor) == REMAINING && room.monsterMaxHp(survivor) == MAX,
        "same-sector reannouncement reset remaining health");
    session.combatMonsterHp(defeated, 0);
    require(!room.onMonsterDeath(session, defeated), "second living enemy must keep sector open");
    require(session.takeLootDeaths().equals(java.util.List.of(defeated)), "death queue changed");
    require(session.takeExperienceDeaths().equals(java.util.List.of(defeated)), "experience queue changed");
  }

  private static int spawn(Session session, StageCombatState room, int slot) {
    int serial = room.baseSerial(slot);
    session.questNpc(serial, NPC);
    room.noteFrame(session, slot, 0xF704,
        StageCombatState.buildCreatePopInfoNpc(slot, serial, PLAYER, MAX, MAX));
    return serial;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
