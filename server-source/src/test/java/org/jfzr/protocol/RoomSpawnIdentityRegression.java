/* 【模块职责】复核普通房间重新发布基础怪时，同一次出生不会被计为两个敌人。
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

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--ordinary-catalog-switch".equals(args[0])) {
      switchCatalog(Path.of(args[1]));
      return;
    }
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

  private static void switchCatalog(Path scratch) throws Exception {
    java.nio.file.Files.createDirectories(scratch);
    try (var first = new org.jfzr.data.Database(scratch.resolve("first.sqlite").toString());
        var second = new org.jfzr.data.Database(scratch.resolve("second.sqlite").toString())) {
      seedNpcCatalog(first, "old-helper");
      seedNpcCatalog(second, "next-helper");
      NpcClassifier.bindResourceRoot(scratch.toString());
      NpcClassifier.bindDatabase(first);
      registerFromDatabase(first);
      require(NpcClassifier.isQuestNpc("old-helper") && !NpcClassifier.countsForClear("old-helper"),
          "first catalog owns its quest helper");
      NpcClassifier.bindDatabase(second);
      registerFromDatabase(second);
      require(NpcClassifier.countsForClear("old-helper"),
          "stale previous-role NPC: " + NpcClassifier.kindOf("old-helper"));
      require(NpcClassifier.isQuestNpc("next-helper"), "second catalog lost its own helper");
      registerFromDatabase(first);
      require(NpcClassifier.countsForClear("old-helper"), "late old source re-registered a current hostile");
      verifyServicePositions(second);
      NpcClassifier.markQuestNpcs(second, java.util.List.of("current-service"));
      NpcClassifier.markQuestNpcs(first, java.util.List.of("obsolete-service"));
      require(NpcClassifier.isQuestNpc("current-service") && !NpcClassifier.isQuestNpc("obsolete-service"),
          "dynamic NPC must belong to the active database");
    }
    System.out.println("NPC_CATALOG_SWITCH old-quest-to-hostile=true late-old-update-rejected=true");
  }

  private static void verifyServicePositions(org.jfzr.data.Database db) throws Exception {
    try (var connection = db.open(); var schema = connection.createStatement()) {
      schema.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id,QuickServiceNpcPosition)");
      schema.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table,_parent_row_id,Id,"
          + "OverrideQuickServiceNpcPosition,SectorCenterPosition)");
      schema.execute("INSERT INTO StageInfo VALUES(1,'source','(2,3)'),(2,'center',NULL)");
      schema.execute("INSERT INTO Sector VALUES(1,'StageInfo','1','local','(9,8)','(1,7,4)'),"
          + "(2,'StageInfo','1','global','','(1,7,4)'),(3,'StageInfo','2','local','','(1,7,4)')");
    }
    var ordinary = Class.forName("org.jfzr.game.StageServiceNpcSync").getDeclaredMethod(
        "settledPosition", org.jfzr.data.Database.class, String.class, String.class);
    var tower = org.jfzr.combat.ChaosTower.class.getDeclaredMethod("servicePosition",
        org.jfzr.data.Database.class, org.jfzr.combat.ChaosTower.Source.class, float[].class);
    ordinary.setAccessible(true);
    tower.setAccessible(true);
    require(java.util.Arrays.equals((double[]) ordinary.invoke(null, db, "source", "local"),
        new double[] {9, 8}), "sector override");
    require(java.util.Arrays.equals((double[]) ordinary.invoke(null, db, "source", "global"),
        new double[] {2, 3}), "stage service geometry fallback");
    require(java.util.Arrays.equals((double[]) ordinary.invoke(null, db, "center", "local"),
        new double[] {1, 4}), "ordinary settlement uses its stored sector center");
    for (String sector : java.util.List.of("local", "missing")) {
      var room = new org.jfzr.combat.ChaosTower.Source("center", sector);
      var result = (float[]) tower.invoke(null, db, room, new float[] {10, 3, 20});
      require(java.util.Arrays.equals(result, new float[] {10, 20}), "tower uses its own center");
    }
    var preferred = new org.jfzr.combat.ChaosTower.Source("source", "local");
    require(java.util.Arrays.equals((float[]) tower.invoke(null, db, preferred, new float[] {10, 3, 20}),
        new float[] {9, 8}), "tower honors the same declared sector override");
  }

  private static void registerFromDatabase(org.jfzr.data.Database db) throws Exception {
    var loader = Class.forName("org.jfzr.game.GameStartupData")
        .getDeclaredMethod("registerQuestNpcs", org.jfzr.data.Database.class);
    loader.setAccessible(true);
    loader.invoke(null, db);
  }

  private static void seedNpcCatalog(org.jfzr.data.Database db, String helper) throws Exception {
    try (var connection = db.open(); var schema = connection.createStatement()) {
      schema.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id,RaceId,Ignorable,AiScript,HpGaugeLine)");
      schema.execute("INSERT INTO Npc VALUES(1,'old-helper','Creature','false','AI_Walk','1')");
      schema.execute("CREATE TABLE Quest(AcceptNpc,CompleteNpc)");
      try (var row = connection.prepareStatement("INSERT INTO Quest VALUES(?,NULL)")) {
        row.setString(1, helper);
        row.executeUpdate();
      }
    }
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
