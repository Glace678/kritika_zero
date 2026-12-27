/* 【模块职责】验证副本怪物当前生命与最大生命具有相同房间/扇区寿命。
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
    if (args.length == 2 && args[1].equals("retirement-ack")) {
      ordinaryRetirementAcknowledgements();
      return;
    }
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

      if (args.length == 2 && args[1].equals("normal-target-damage")) {
        verifyNormalTargetDamage(session, room);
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

  private static void ordinaryRetirementAcknowledgements() {
    int[] normal = {17, 18};
    int[] repeated = {17, 18, 17};
    int[] existing = {18};
    int[] withNew = {18, 19};
    verifyRetired(normal, existing, 17, 18);
    verifyRetired(normal, withNew, 17, 18, 19);
    verifyRetired(repeated, existing, 17, 18);
    verifyRetired(repeated, withNew, 17, 18, 19);
    System.out.println("ORDINARY_RETIREMENT normal and repeated slots preserve every outgoing actor");
  }

  private static void verifyRetired(int[] incoming, int[] extra, int... expected) {
    byte[] frame = StageCombatWire.buildDestroyActorsFrame(incoming);
    byte[] reply = StageCombatWire.buildDestroyActorsReply(frame, extra);
    var fields = java.nio.ByteBuffer.wrap(reply).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    require(fields.getShort() == 9281 && fields.getShort() == 14652, "retirement header");
    require(fields.getInt() == expected.length, "retirement count");
    for (int id : expected) {
      int actual = fields.getInt();
      require(actual == id, "retirement actor " + actual + " instead of " + id);
    }
    require(fields.getShort() == 25058 && fields.getShort() == 14652, "retirement footer");
    require(fields.getInt() == 0 && !fields.hasRemaining(), "retirement trailing bytes");
  }

  private static void verifyNormalTargetDamage(Session session, StageCombatState room) {
    int first = spawn(session, room, 0);
    int last = spawn(session, room, 1);
    require(hit(room, session, PLAYER, first, 3) == -1, "player without a known maximum");
    session.actorStatusValues(java.util.Map.of("MaxHp", 100.0));
    require(hit(room, session, PLAYER, first, 2.5) == 97.5, "player starts at authoritative maximum");
    session.combatPlayerHp(150);
    require(hit(room, session, PLAYER, first, 2.5) == 97.5, "overfull player clamped before damage");
    require(hit(room, session, first, PLAYER, Double.NaN) == -1, "invalid amount");
    require(hit(room, session, first, PLAYER, 0) == -1, "zero amount");
    require(hit(room, session, 0, PLAYER, 5) == -1, "missing target");
    require(hit(room, session, first, PLAYER, 1.25) == MAX - 1.25, "first hit uses monster maximum");
    require(hit(room, session, first, PLAYER, 1000) == 0, "first defeated");
    require(hit(room, session, first, PLAYER, 1) == -1, "defeated monster cannot die twice");
    require(!session.monsterDeathOpenedDoor(), "second living actor still holds the door");
    require(hit(room, session, last, PLAYER, 1000) == 0, "last defeated");
    require(session.monsterDeathOpenedDoor(), "ordinary final enemy opens the exit");
    require(session.takeLootDeaths().equals(java.util.List.of(first, last)), "one loot notice per death");
    require(session.takeExperienceDeaths().equals(java.util.List.of(first, last)),
        "one experience notice per death");
    require(hit(room, session, PLAYER, first, 1000) == 0, "zero-health player");
    require(session.combatPlayerHp() == 0, "zero stored once the player is down");
    System.out.println("NORMAL_TARGET_DAMAGE player=97.5/97.5/0 first=371.75/0/-1 last=0 doors=false/true");
  }

  private static double hit(StageCombatState room, Session session, int target, int attacker, double amount) {
    return StageTargetDamage.damageTarget(room, session, target, attacker, amount);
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
