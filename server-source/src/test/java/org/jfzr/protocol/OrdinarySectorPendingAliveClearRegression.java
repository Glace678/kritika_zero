// 【模块职责】验证普通副本扇区待判怪（pendingAlive）清区门禁、死亡销毁同步清理、延迟分类补探与过门纵深防线。
// 【上游入口与下游输出】通过 StageCombatState、StageMonsterRoster、StageSectorProgress 与 StageWaveRuntime 真实接口验证状态迁移。
// 【线程模型与不变量】单内嵌频道事件循环单写与离线房间监视器隔离；待判怪未清空前不写入 clearedSectors、不放行过门，排空后自动补探且 Boss 区不误开普通门。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main 方法，仅使用临时目录 XML 与内存夹具，不触碰生产库。
package org.jfzr.protocol;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageWaveRuntime;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class OrdinarySectorPendingAliveClearRegression {
  private static final String STAGE = "PendingGuardStage01";
  private static final String SECTOR = "Sector01";
  private static final String BOSS_SECTOR = "Sector03";
  private static final int PLAYER = 7101;
  private static final String HOSTILE_NPC = "HobGoblinWorker";
  private static final String FRIENDLY_NPC = "PendingGuardGuideNpc";

  public static void main(String[] args) throws Exception {
    Path stageDir = createMinimalStageDir();
    Path dbPath = stageDir.resolve("npc-fixture.db");
    Database db = new Database(dbPath.toString());
    try {
      seedNpcCatalog(db);
      NpcClassifier.bindSources(stageDir.toString(), db);
      require(NpcClassifier.kindOf(HOSTILE_NPC) == NpcClassifier.Kind.HOSTILE, "hostile fixture expected");
      require(NpcClassifier.kindOf(FRIENDLY_NPC) == NpcClassifier.Kind.FRIENDLY, "friendly fixture expected");

      var catalog = UniversalStageCatalog.load(stageDir);
      verifyPendingBlocksOrdinaryClearAndPassage(catalog);
      verifyDeathDestroyAndVisualCleanupClearPending(catalog);
      verifyLateClassificationTriggersClearProbe(catalog);
      verifyBossLateClassificationDoesNotOpenOrdinaryDoor(catalog);
      verifyClearedSectorsCacheCannotBypassPendingAlive(catalog);
    } finally {
      NpcClassifier.bindDatabase(null);
      db.close();
      deleteRecursively(stageDir);
    }
    System.out.println("ORDINARY_SECTOR_PENDING_ALIVE_CLEAR_REGRESSION passed=true cases=5");
  }

  private static void seedNpcCatalog(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id,RaceId,Ignorable,AiScript,HpGaugeLine)");
      sql.execute("INSERT INTO Npc VALUES(1,'" + HOSTILE_NPC + "','Creature','false','AI_Walk','1')");
      sql.execute("INSERT INTO Npc VALUES(2,'" + FRIENDLY_NPC + "','Creature','true','AI_Dummy','')");
    }
  }

  private static void verifyPendingBlocksOrdinaryClearAndPassage(UniversalStageCatalog catalog) {
    var channel = new EmbeddedChannel();
    try {
      var session = prepareSession(channel, catalog, SECTOR, false);
      var combat = session.stageRoom().combat();
      int hostileSerial = spawnClassifiedHostile(session, combat, 0);
      int pendingSerial = spawnPendingActor(session, combat, 1);

      require(combat.sectorAliveCount() == 1 && combat.pendingAliveCount() == 1, "initial counts");
      session.combatMonsterHp(hostileSerial, 0);
      boolean cleared = combat.onMonsterDeath(session, hostileSerial);
      require(!cleared, "pendingAlive must block ordinary clear on last hostile death");
      require(combat.sectorAliveCount() == 0 && combat.pendingAliveCount() == 1, "pending actor remains");
      require(!combat.sendSectorClearProbe(session, "direct-probe"), "probe must stay false while pending");
      require(!session.clearedSectors().contains(STAGE + "/" + SECTOR), "clearedSectors must not be written");
      require(
          session.stageRoom().waves().passage(session, combat, STAGE, SECTOR)
              == StageWaveRuntime.Passage.PENDING_ACTORS,
          "passage must return PENDING_ACTORS while pendingAlive > 0");
      require(combat.roster.pendingAlive.containsKey(pendingSerial), "pending serial still tracked");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDeathDestroyAndVisualCleanupClearPending(UniversalStageCatalog catalog) {
    // 1. Live onMonsterDeath removes pendingAlive and allows ordinary clear.
    var liveChannel = new EmbeddedChannel();
    try {
      var session = prepareSession(liveChannel, catalog, SECTOR, false);
      var combat = session.stageRoom().combat();
      int hostileSerial = spawnClassifiedHostile(session, combat, 0);
      int pendingSerial = spawnPendingActor(session, combat, 1);
      session.combatMonsterHp(hostileSerial, 0);
      require(!combat.onMonsterDeath(session, hostileSerial), "still blocked by pending actor");

      session.combatMonsterHp(pendingSerial, 0);
      require(combat.onMonsterDeath(session, pendingSerial), "killing pending actor must clear sector");
      require(combat.pendingAliveCount() == 0, "onMonsterDeath must remove pendingAlive");
      require(session.clearedSectors().contains(STAGE + "/" + SECTOR), "sector recorded cleared");
    } finally {
      liveChannel.finishAndReleaseAll();
    }

    // 2. Detached onActorDestroyed (clientSession == null) removes pendingAlive and clears sector.
    var detached = new StageCombatState();
    detached.setCurrentSector(null, SECTOR);
    detached.roster.namesBySerial.put(1001, "hostile#1001");
    detached.roster.classifySpawn(1001, NpcClassifier.Kind.FRIENDLY);
    detached.roster.namesBySerial.put(1002, "pending#1002");
    detached.roster.registerAlive(1002, null);
    require(detached.pendingAliveCount() == 1, "detached pending actor registered");
    require(!detached.sendSectorClearProbe(null, "detached-before-destroy"), "detached clear blocked");
    require(detached.onActorDestroyed(null, 1002), "onActorDestroyed must clear detached sector");
    require(detached.pendingAliveCount() == 0, "onActorDestroyed must remove pendingAlive");

    // 3. markDestroyed (markVisualCleanup) removes pendingAlive so subsequent clear probe succeeds.
    var cleanupChannel = new EmbeddedChannel();
    try {
      var session = prepareSession(cleanupChannel, catalog, SECTOR, false);
      var combat = session.stageRoom().combat();
      int hostileSerial = spawnClassifiedHostile(session, combat, 0);
      int pendingSerial = spawnPendingActor(session, combat, 1);
      session.combatMonsterHp(hostileSerial, 0);
      require(!combat.onMonsterDeath(session, hostileSerial), "blocked before visual cleanup");
      combat.markDestroyed(new int[] {pendingSerial});
      require(combat.pendingAliveCount() == 0, "markVisualCleanup must remove pendingAlive");
      require(combat.sendSectorClearProbe(session, "after-visual-cleanup"), "clear after visual cleanup");
      require(session.clearedSectors().contains(STAGE + "/" + SECTOR), "clearedSectors updated");
    } finally {
      cleanupChannel.finishAndReleaseAll();
    }
  }

  private static void verifyLateClassificationTriggersClearProbe(UniversalStageCatalog catalog) {
    var channel = new EmbeddedChannel();
    try {
      var session = prepareSession(channel, catalog, SECTOR, false);
      var combat = session.stageRoom().combat();
      int pendingSerial = spawnPendingActor(session, combat, 0);
      require(combat.sectorAliveCount() == 0 && combat.pendingAliveCount() == 1, "only 1 pending actor");
      require(!session.monsterDeathOpenedDoor(), "door initially closed");

      session.questNpc(pendingSerial, FRIENDLY_NPC);
      int registered = combat.flushPendingAlive(session);
      require(registered == 1, "pending actor classified");
      require(combat.pendingAliveCount() == 0, "pendingAlive drained");
      require(combat.sectorAliveCount() == 0, "non-hostile not added to alive");
      require(combat.sectors.cleared, "sector automatically cleared after late classification");
      require(session.clearedSectors().contains(STAGE + "/" + SECTOR), "clearedSectors recorded");
      require(session.monsterDeathOpenedDoor(), "ordinary sector door opened after late classification");
      require(
          session.stageRoom().waves().passage(session, combat, STAGE, SECTOR)
              == StageWaveRuntime.Passage.READY,
          "passage ready after late classification clear");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyBossLateClassificationDoesNotOpenOrdinaryDoor(UniversalStageCatalog catalog) {
    var channel = new EmbeddedChannel();
    try {
      var session = prepareSession(channel, catalog, BOSS_SECTOR, true);
      var combat = session.stageRoom().combat();
      int bossSerial = 9099;
      combat.setBossSerial(bossSerial);
      require(combat.settlement.markDead(bossSerial), "mark boss dead before pending flush");
      int pendingSerial = spawnPendingActor(session, combat, 0);
      require(combat.pendingAliveCount() == 1 && !session.monsterDeathOpenedDoor(), "boss sector setup");

      session.questNpc(pendingSerial, FRIENDLY_NPC);
      int registered = combat.flushPendingAlive(session);
      require(registered == 1 && combat.pendingAliveCount() == 0, "boss sector pending drained");
      require(combat.settlementDone(), "boss clear probe published settlement");
      require(!session.monsterDeathOpenedDoor(), "boss sector must not set monsterDeathOpenedDoor");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyClearedSectorsCacheCannotBypassPendingAlive(UniversalStageCatalog catalog) {
    var channel = new EmbeddedChannel();
    try {
      var session = prepareSession(channel, catalog, SECTOR, false);
      var combat = session.stageRoom().combat();
      int pendingSerial = spawnPendingActor(session, combat, 0);
      session.clearedSectors().add(STAGE + "/" + SECTOR);
      require(combat.pendingAliveCount() == 1, "pending actor present with cached clearedSectors");
      require(
          session.stageRoom().waves().passage(session, combat, STAGE, SECTOR)
              == StageWaveRuntime.Passage.PENDING_ACTORS,
          "clearedSectors cache must not bypass pendingAliveCount > 0");

      session.questNpc(pendingSerial, FRIENDLY_NPC);
      combat.flushPendingAlive(session);
      require(combat.pendingAliveCount() == 0, "pending cleared");
      require(
          session.stageRoom().waves().passage(session, combat, STAGE, SECTOR)
              == StageWaveRuntime.Passage.READY,
          "passage ready once pendingAlive is empty");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session prepareSession(
      EmbeddedChannel channel, UniversalStageCatalog catalog, String sector, boolean bossSector) {
    var session = new Session("pending-guard-session", channel, Stage.GAME);
    session.characterId(42);
    session.playerSerial(PLAYER);
    session.currentStage(STAGE);
    session.dungeonRunId("run-pending-guard-01");
    session.dungeonDifficulty(1);
    session.villageEntry(false);
    var combat = session.stageRoom().combat();
    combat.playerSerial = PLAYER;
    combat.setCurrentSector(session, sector);
    session.combatBossSector(bossSector);
    session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    return session;
  }

  private static int spawnClassifiedHostile(Session session, StageCombatState combat, int slot) {
    int serial = combat.baseSerial(slot);
    session.questNpc(serial, HOSTILE_NPC);
    combat.noteFrame(
        session, slot, 0xF704, StageCombatState.buildCreatePopInfoNpc(slot, serial, PLAYER, 500, 500));
    return serial;
  }

  private static int spawnPendingActor(Session session, StageCombatState combat, int slot) {
    int serial = combat.baseSerial(slot);
    combat.noteFrame(
        session, slot, 0xF704, StageCombatState.buildCreatePopInfoNpc(slot, serial, PLAYER, 500, 500));
    return serial;
  }

  private static Path createMinimalStageDir() throws Exception {
    Path dir = Files.createTempDirectory("pending-alive-stage-");
    Path dbDir = dir.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.writeString(
        dbDir.resolve("Stage/" + STAGE + ".xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"" + STAGE + "\"/><StageType value=\"Normal\"/>"
            + "<StartingSectorId value=\"" + SECTOR + "\"/><StartingPosition value=\"(0,0)\"/>"
            + "<Level value=\"1\"/><Sectors>"
            + "<item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"" + SECTOR + "\"/><SectorPath value=\"/Test/S1\"/>"
            + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"false\"/>"
            + "</item>"
            + "<item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"" + BOSS_SECTOR + "\"/><SectorPath value=\"/Test/S3\"/>"
            + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
            + "</item>"
            + "</Sectors></item></Stage></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
            + STAGE + ".xml\"/></StageList></allm>");
    return dir;
  }

  private static void deleteRecursively(Path dir) throws Exception {
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
