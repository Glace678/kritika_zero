// 【模块职责】经正常关卡结算入口核对角色暂不可读、恢复重试与重复结算。
// 【上游入口与下游输出】PhaseBStageReplayRegression 的隔离 SQLite、GameHandler 与内存频道。
// 【线程模型与不变量】临时库单写；村庄应答不计奖，副本不可假报，恢复后每局仅一次。
// 【安全修改指南】只操作测试创建的角色和库，不读取人物母库。
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.handler.GameHandler;
import org.jfzr.session.Session;

final class StageClearPublicationCases {
  private StageClearPublicationCases() {}

  private static void unavailableCharacterRead(
      GameHandler game, Session session, EmbeddedChannel channel, Database db, byte[] body) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("ALTER TABLE game_character RENAME COLUMN part_eye TO temporary_unreadable_eye");
      try {
        session.villageEntry(true);
        PhaseBStageReplayRegression.dispatch(game, session, 0x3BBF, body);
        var village = PhaseBStageReplayRegression.drainOpcodes(channel);
        PhaseBStageReplayRegression.check(village.contains(8773), "ordinary village acknowledgement");
        session.villageEntry(false);
        PhaseBStageReplayRegression.dispatch(game, session, 0x3BBF, body);
        var dungeon = PhaseBStageReplayRegression.drainOpcodes(channel);
        PhaseBStageReplayRegression.check(!dungeon.contains(8773),
            "unreadable role falsely acknowledged dungeon clear");
        int gold = PhaseBStageReplayRegression.queryInt(db, "SELECT gold FROM game_character WHERE id=1");
        PhaseBStageReplayRegression.check(gold == 100, "failed role lookup changed gold");
      } finally {
        session.villageEntry(false);
        sql.execute("ALTER TABLE game_character RENAME COLUMN temporary_unreadable_eye TO part_eye");
      }
    }
  }

  private static void assertRejectedClear(
      GameHandler handler,
      Session session,
      EmbeddedChannel channel,
      Database db,
      byte[] body,
      String label) throws Exception {
    PhaseBStageReplayRegression.dispatch(handler, session, 0x3BBF, body);
    List<Integer> ops = PhaseBStageReplayRegression.drainOpcodes(channel);
    PhaseBStageReplayRegression.check(!ops.contains(8773), label + ": must not emit 0x2245 ack");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, "SELECT gold FROM game_character WHERE id=1") == 100,
        label + ": gold unchanged");
    PhaseBStageReplayRegression.check(
        PhaseBStageReplayRegression.queryInt(db, "SELECT exp FROM game_character WHERE id=1") == 0,
        label + ": exp unchanged");
    PhaseBStageReplayRegression.check(
        tableRowCount(db, "stage_clear_commit") == 0,
        label + ": stage_clear_commit row count remained 0");
    PhaseBStageReplayRegression.check(
        tableRowCount(db, "character_stage_clear") == 0,
        label + ": character_stage_clear row count remained 0");
  }

  private static int tableRowCount(Database db, String table) throws Exception {
    int exists = PhaseBStageReplayRegression.queryInt(
        db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='" + table + "'");
    if (exists == 0) {
      return 0;
    }
    return PhaseBStageReplayRegression.queryInt(db, "SELECT COUNT(*) FROM " + table);
  }

  private static void completeBossClear(Session session, int bossSerial) throws Exception {
    if (session.playerSerial() == 0) {
      session.playerSerial(1001);
    }
    var combat = session.stageRoom().combat();
    combat.resetSectorClear();
    session.combatSector("Sector03");
    session.combatBossSector(true);
    bindMinimalBossSector(session, session.currentStage(), "Sector03");
    combat.setBossSerial(bossSerial);
    boolean cleared = combat.onMonsterDeath(session, bossSerial);
    PhaseBStageReplayRegression.check(cleared && combat.settlementDone(),
        "authoritative boss death published settlementDone");
  }

  private static void bindMinimalBossSector(Session session, String stageId, String sectorId)
      throws Exception {
    var dir = java.nio.file.Files.createTempDirectory("clear-pub-stage-");
    try {
      var dbDir = dir.resolve("Common/Database");
      java.nio.file.Files.createDirectories(dbDir.resolve("Stage"));
      java.nio.file.Files.writeString(
          dbDir.resolve("Stage/" + stageId + ".xml"),
          "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
              + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
              + "<StartingSectorId value=\"" + sectorId + "\"/><StartingPosition value=\"(0,0)\"/>"
              + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
              + "<Id value=\"" + sectorId + "\"/><SectorPath value=\"/Test/S3\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
              + "</item></Sectors></item></Stage></allm>");
      java.nio.file.Files.writeString(
          dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
              + stageId + ".xml\"/></StageList></allm>");
      var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(dir);
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    } finally {
      try (var walk = java.nio.file.Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
          try {
            java.nio.file.Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
  }

  static void verify(
      GameHandler handler, Session session, EmbeddedChannel channel, Database db) throws Exception {
    byte[] clearBody = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(42.5F).putInt(0).array();
    session.currentStage("Ep01Stage01");
    session.villageEntry(false);
    session.dungeonDifficulty(1);
    session.dungeonRunId("run-b2-clear-001");

    // 1. Non-boss sector (isBossSector == false) must reject 0x3BBF.
    session.stageRoom().combat().resetSectorClear();
    session.combatSector("Sector01");
    session.combatBossSector(false);
    assertRejectedClear(handler, session, channel, db, clearBody, "non-boss sector");

    // 2. Boss sector not cleared (isBossSector == true && settlementDone == false) must reject 0x3BBF.
    session.combatSector("Sector03");
    session.combatBossSector(true);
    assertRejectedClear(handler, session, channel, db, clearBody, "uncleared boss sector");

    // 3. Boss sector cleared (settlementDone == true) with null/blank dungeonRunId must reject without synthetic runId.
    completeBossClear(session, 9001);
    session.dungeonRunId(null);
    assertRejectedClear(handler, session, channel, db, clearBody, "null dungeonRunId");
    PhaseBStageReplayRegression.check(session.dungeonRunId() == null,
        "null dungeonRunId must not be replaced by synthetic clear-*");
    session.dungeonRunId("   ");
    assertRejectedClear(handler, session, channel, db, clearBody, "blank dungeonRunId");
    PhaseBStageReplayRegression.check("   ".equals(session.dungeonRunId()),
        "blank dungeonRunId must not be replaced by synthetic clear-*");

    // 4. Valid boss-cleared session with unreadable character: village still acks, dungeon rejects.
    session.dungeonRunId("run-b2-clear-001");
    unavailableCharacterRead(handler, session, channel, db, clearBody);

    // 5. Valid boss-cleared session: first 0x3BBF credits and persists, replay acks without double-granting.
    PhaseBStageReplayRegression.dispatch(handler, session, 0x3BBF, clearBody);
    List<Integer> ops1 = PhaseBStageReplayRegression.drainOpcodes(channel);
    PhaseBStageReplayRegression.check(ops1.contains(8773), "0x3BBF emitted 0x2245 ack");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT gold FROM game_character WHERE id=1") == 600, "0x3BBF granted 500 gold (100->600)");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT exp FROM game_character WHERE id=1") == 122, "0x3BBF granted 122 exp (240*(1-0.49))");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT COUNT(*) FROM stage_clear_commit WHERE character_id=1 AND run_id='run-b2-clear-001'") == 1,
        "stage_clear_commit row persisted");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT COUNT(*) FROM character_stage_clear WHERE character_id=1 AND run_id='run-b2-clear-001'") == 1,
        "character_stage_clear row persisted");

    PhaseBStageReplayRegression.dispatch(handler, session, 0x3BBF, clearBody);
    List<Integer> ops2 = PhaseBStageReplayRegression.drainOpcodes(channel);
    PhaseBStageReplayRegression.check(ops2.contains(8773), "duplicate 0x3BBF still returned 0x2245 ack");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT gold FROM game_character WHERE id=1") == 600, "duplicate 0x3BBF did not double-grant gold");
    PhaseBStageReplayRegression.check(PhaseBStageReplayRegression.queryInt(db, "SELECT exp FROM game_character WHERE id=1") == 122, "duplicate 0x3BBF did not double-grant exp");
  }
}
