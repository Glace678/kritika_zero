// 【模块职责】回归验证 0xBDD4 重开挂起态清理、0x8C56 空白房拦截与任务击杀局号门禁。
// 【上游入口与下游输出】构造隔离 SQLite 与内嵌通道，驱动 GameHandler、StageCombatState 与 QuestSync。
// 【线程模型与不变量】覆盖事件循环在线态与非活跃离线态；无有效局号或视觉销毁均不得推进任务击杀。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持三层独立防线断言与正常局号正向对照，不依赖私有资源库。

package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RechallengeResetAndQuestKillGuardRegression {
  private static final String STAGE = "Ep99Stage01";
  private static final String SECTOR = "Sector01";
  private static final String QUEST_ID = "Q_RechallengeGuard_01";
  private static final String NPC_TARGET = "NpcGuardTarget01";
  private static final int OP_STAGE_LOAD_REQUEST = 0xFE97;
  private static final int OP_SPAWN_NPC = 0xF704;

  private RechallengeResetAndQuestKillGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("rechallenge-quest-guard-");
    Path dbPath = dir.resolve("fixture.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    try {
      seedDatabase(dbPath);
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
      var config = ServerConfig.load();
      var stages = org.jfzr.protocol.WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (var db = new Database(dbPath.toString());
          var context = new GameContext(config, db, stages)) {
        verifyRechallengeClearsPendingStateAndBlocksLateLoad(context, dir);
        verifyOfflineRechallengeFallbackClearsPendingState(context);
        verifyBlankRoomRejectsActorDestroyed();
        verifyDrainDeathsRequiresDungeonRunId(context);
      }
      System.out.println("RechallengeResetAndQuestKillGuardRegression PASS");
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      cleanup(dir);
    }
  }

  private static void verifyRechallengeClearsPendingStateAndBlocksLateLoad(
      GameContext context, Path tempDir) throws Exception {
    var handler = new GameHandler(context);
    var channel = new EmbeddedChannel();
    Session session = activeDungeonSession(channel, "run-before-rechallenge");
    context.sessions().claimAccountOwnership(session);
    try {
      seedPendingSectorState(session, false);
      settleCombatRoomForRechallenge(session, tempDir, 9901);
      dispatchInEventLoop(handler, session, channel,
          new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]));
      drainOpcodes(channel);
      assertPendingStateCleared(session);

      dispatchInEventLoop(handler, session, channel, new Packet(OP_STAGE_LOAD_REQUEST, new byte[0]));
      List<Integer> lateOps = drainOpcodes(channel);
      check(!lateOps.contains(OP_SPAWN_NPC),
          "0xFE97 after 0xBDD4 must not emit 0xF704 spawn frames, got=" + lateOps);

      seedPendingSectorState(session, true);
      settleCombatRoomForRechallenge(session, tempDir, 9902);
      channel.eventLoop().execute(() ->
          org.jfzr.feature.P12WaveRouter.dispatch(
              context.database(),
              session,
              new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]),
              ignored -> {}));
      channel.runPendingTasks();
      assertPendingStateCleared(session);
    } finally {
      context.sessions().releaseAccountOwnership(session);
      channel.finishAndReleaseAll();
    }
  }

  private static void settleCombatRoomForRechallenge(
      Session session, Path tempDir, int bossSerial) throws Exception {
    session.dungeonRunId("settle-run-" + bossSerial);
    session.combatSector(SECTOR);
    session.combatBossSector(true);
    Path resDir = Files.createDirectories(tempDir.resolve("settle-res"));
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.writeString(
        dbDir.resolve("Stage/" + STAGE + ".xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"" + STAGE + "\"/><StageType value=\"Normal\"/>"
            + "<StartingSectorId value=\"" + SECTOR + "\"/><StartingPosition value=\"(0,0)\"/>"
            + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"" + SECTOR + "\"/><SectorPath value=\"/Test/S1\"/>"
            + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
            + "</item></Sectors></item></Stage></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/" + STAGE + ".xml\"/>"
            + "</StageList></allm>");
    var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(resDir);
    session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    session.stageRoom().combat().setBossSerial(bossSerial);
    session.stageRoom().combat().onMonsterDeath(session, bossSerial);
    check(session.stageRoom().combat().settlementDone(),
        "combat room must be settled before legal 0xBDD4");
  }

  private static void verifyOfflineRechallengeFallbackClearsPendingState(GameContext context) {
    Session offline = activeDungeonSession(null, "run-offline-fallback");
    seedPendingSectorState(offline, true);
    org.jfzr.feature.P12WaveRouter.dispatch(
        context.database(),
        offline,
        new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]),
        ignored -> {});
    assertPendingStateCleared(offline);
  }

  private static void verifyBlankRoomRejectsActorDestroyed() {
    var channel = new EmbeddedChannel();
    try {
      Session session = activeDungeonSession(channel, null);
      session.leaveStageRoom();
      session.questNpc(7777, NPC_TARGET);
      boolean destroyed = session.stageRoom().combat().onActorDestroyed(session, 7777);
      check(!destroyed, "onActorDestroyed must return false for live session even when formulas == null");
      check(session.takeQuestDeaths().isEmpty(),
          "onActorDestroyed must not enqueue quest death for live session");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDrainDeathsRequiresDungeonRunId(GameContext context) throws Exception {
    var accept = context.stageQuestRuntime().accept(2L, QUEST_ID);
    check(accept.ok() && accept.changed(), "Quest must be accepted: " + accept.code());
    assertRemainingKillCount(context.database(), 2L, QUEST_ID, 1);

    var questSync = new QuestSync(context);
    var channel = new EmbeddedChannel();
    try {
      Session session = activeDungeonSession(channel, null);
      session.questNpc(7788, NPC_TARGET);
      session.noteQuestDeath(7788);
      questSync.drainDeaths(session);
      assertRemainingKillCount(context.database(), 2L, QUEST_ID, 1);
      check("ACCEPTED".equals(context.quests().stateOf(2L, QUEST_ID)),
          "null dungeonRunId must not advance quest state");
      check(session.takeQuestDeaths().isEmpty(),
          "drainDeaths must consume and discard stale deaths when dungeonRunId is null");

      session.dungeonRunId("   ");
      session.questNpc(7789, NPC_TARGET);
      session.noteQuestDeath(7789);
      questSync.drainDeaths(session);
      assertRemainingKillCount(context.database(), 2L, QUEST_ID, 1);
      check("ACCEPTED".equals(context.quests().stateOf(2L, QUEST_ID)),
          "blank dungeonRunId must not advance quest state");
      check(session.takeQuestDeaths().isEmpty(),
          "drainDeaths must consume and discard stale deaths when dungeonRunId is blank");

      session.dungeonRunId("run-valid-1");
      session.questNpc(7790, NPC_TARGET);
      session.noteQuestDeath(7790);
      questSync.drainDeaths(session);
      assertRemainingKillCount(context.database(), 2L, QUEST_ID, 0);
      check("COMPLETABLE".equals(context.quests().stateOf(2L, QUEST_ID)),
          "valid dungeonRunId must advance quest normally");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session activeDungeonSession(EmbeddedChannel channel, String runId) {
    var session = new Session("test-acc", channel, Stage.GAME);
    session.account("test-acc");
    session.accountId(1);
    session.characterId(2);
    session.playerSerial(1002);
    session.currentStage(STAGE);
    session.combatSector(SECTOR);
    session.villageEntry(false);
    session.dungeonDifficulty(1);
    session.dungeonRunId(runId);
    session.loadRound(1);
    session.tutorialASent(true);
    return session;
  }

  private static void seedPendingSectorState(Session session, boolean openGate) {
    session.pendingSectorName("Sector02");
    session.pendingSectorTail(new int[] {1, 2, 3, 4, 1, 0});
    session.pendingReopenGate(SECTOR);
    session.pendingLoadEndBody(new byte[] {1, 2, 3, 4});
    session.pendingSpawnBodies(List.of(new byte[] {9, 9}));
    session.entrySector(SECTOR);
    session.changeSectorLoadEndSent(true);
    session.round1TailSent(true);
    session.postEnterSent(true);
    if (openGate) {
      session.gate().open("test sector switch");
    }
  }

  private static void assertPendingStateCleared(Session session) {
    check(session.pendingSectorTail() == null, "pendingSectorTail must be null after 0xBDD4");
    check(session.pendingSectorName() == null, "pendingSectorName must be null after 0xBDD4");
    check(session.pendingLoadEndBody() == null, "pendingLoadEndBody must be null after 0xBDD4");
    check(session.pendingReopenGate() == null, "pendingReopenGate must be null after 0xBDD4");
    check(session.pendingSpawnBodies() == null, "pendingSpawnBodies must be null after 0xBDD4");
    check(session.entrySector() == null, "entrySector must be null after 0xBDD4");
    check(!session.changeSectorLoadEndSent(), "changeSectorLoadEndSent must be false after 0xBDD4");
    check(session.loadRound() == 0, "loadRound must be 0 after 0xBDD4");
    check(!session.tutorialASent(), "tutorialASent must be false after 0xBDD4");
    check(!session.round1TailSent(), "round1TailSent must be false after 0xBDD4");
    check(!session.postEnterSent(), "postEnterSent must be false after 0xBDD4");
    check(session.dungeonRunId() == null, "dungeonRunId must be null after 0xBDD4");
    check(!session.gate().isOpen(), "LoadingGate must be discarded after 0xBDD4");
  }

  private static void dispatchInEventLoop(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    List<Integer> ops = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            ops.add(buf.getUnsignedShortLE(buf.readerIndex() + 4));
          }
        } finally {
          buf.release();
        }
      }
    }
    return ops;
  }

  private static void assertRemainingKillCount(
      Database db, long charId, String questId, int expectedRemaining) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT remaining_count FROM character_quest_objective"
                + " WHERE character_id=? AND quest_id=? AND condition_key=?")) {
      ps.setLong(1, charId);
      ps.setString(2, questId);
      ps.setString(3, NPC_TARGET);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Missing quest objective row for " + questId);
        check(rs.getInt(1) == expectedRemaining,
            "Expected remaining_count=" + expectedRemaining + ", got " + rs.getInt(1));
      }
    }
  }

  private static void seedDatabase(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        for (String res : List.of(
            "/gameplay_defaults.sql",
            "/quest_runtime_defaults.sql",
            "/quest_auxiliary_defaults.sql",
            "/progression_defaults.sql",
            "/promotion_defaults.sql")) {
          applySql(st, res);
        }
        seedSchemaAndFixtures(st);
      }
    }
  }

  private static void applySql(Statement st, String resource) throws Exception {
    try (var in = Database.class.getResourceAsStream(resource)) {
      check(in != null, "Missing SQL resource " + resource);
      String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      StringBuilder clean = new StringBuilder();
      for (String line : raw.split("\n")) {
        if (!line.trim().startsWith("--")) {
          clean.append(line).append('\n');
        }
      }
      for (String stmt : clean.toString().split(";\\s*\\r?\\n")) {
        String trimmed = stmt.trim();
        if (trimmed.endsWith(";")) {
          trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        if (!trimmed.isEmpty()) {
          st.execute(trimmed);
        }
      }
    }
  }

  private static void seedSchemaAndFixtures(Statement st) throws Exception {
    st.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
    st.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
    st.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT)");
    st.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('GUIDE', '引导')");
    st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Level TEXT,"
        + " RandomSector_Enable TEXT, IsStageLevelByPlayer TEXT, StageType TEXT, MaxDailyPlayCount TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, Position TEXT,"
        + " Direction TEXT, Scale TEXT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, Visible TEXT,"
        + " QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, NpcId TEXT, TeamId TEXT,"
        + " DefaultActionId TEXT, LocationId TEXT, Position TEXT, Direction TEXT, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY,"
        + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, NpcId TEXT,"
        + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY,"
        + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS CreateNpcInfos(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT, StageId TEXT, SectorId TEXT, MinimumDifficulty TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS CreateNpcs(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT, Id TEXT, TeamId TEXT, DefaultActionId TEXT,"
        + " LocationId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS CreateMiscs(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT, Id TEXT, TeamId TEXT, DefaultActionId TEXT,"
        + " LocationId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, Id TEXT, DefaultActionId TEXT,"
        + " Scale TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT,"
        + " Level TEXT, _parent_type TEXT, AiScript TEXT, HpGaugeLine TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
        + " AcceptNpc TEXT, CompleteNpc TEXT, Level TEXT, AcceptCondition_Level TEXT,"
        + " AcceptCondition_PrecedingQuests TEXT, CompleteCondition_MinimumDifficulty TEXT,"
        + " AcceptCondition_Classes TEXT, StageIds TEXT, src_file TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS NpcCondition(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, _ordinal TEXT, Type TEXT, Key TEXT, Value TEXT,"
        + " ApprovedStages TEXT, SummonNpcHuntingCount TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(ClassType TEXT, Id TEXT, EquipCategories TEXT,"
        + " DefaultQuest TEXT)");
    st.execute("INSERT INTO ClassInfo VALUES('27', 'WARRIOR', '', '')");
    st.execute("INSERT OR IGNORE INTO quest_reward_by_level(level, exp, gold, source)"
        + " VALUES(1, 0, 0, 'test')");
    st.execute("INSERT OR IGNORE INTO gameplay_setting(key, value, source)"
        + " VALUES('quest.max_accepted', '30', 'test'), ('progression.max_level', '70', 'test')");
    st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule("
        + "id INTEGER PRIMARY KEY CHECK(id=1), base_max INTEGER NOT NULL, source TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_fatigue("
        + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
        + "base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
    st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max, source) VALUES(1, 100, 'test')");
    st.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value, source)"
        + " VALUES('NORMAL', 1, 'test')");
    st.execute("INSERT INTO StageInfo VALUES(1, '" + STAGE + "', '1', 'false', 'false', 'STAGE', '0')");
    st.execute("INSERT INTO Sector VALUES(10, '" + SECTOR + "', 'StageInfo', '1', '0')");
    st.execute("INSERT INTO Quest VALUES(101, '" + QUEST_ID + "', 'GUIDE', '', '', '1', '(1, 70)', '',"
        + " 'NORMAL', '', '" + STAGE + "', 'Quest/Quest.xml')");
    st.execute("INSERT INTO NpcCondition VALUES(301, 'Quest', '101', '0', 'ID', '"
        + NPC_TARGET + "', '1', '" + STAGE + "', NULL)");
    String xml = "<Quest><Id value=\"" + QUEST_ID + "\"/><Category value=\"GUIDE\"/><Level value=\"1\"/>"
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/>"
        + "<NpcConditions><item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
        + "<Type value=\"ID\"/><Key value=\"" + NPC_TARGET + "\"/><Value value=\"1\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + STAGE + "\"/></ApprovedStages>"
        + "</item></NpcConditions></CompleteCondition><AcceptReward/><CompleteReward/></Quest>";
    st.execute("INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source)"
        + " VALUES('" + QUEST_ID + "', 'GUIDE', 1, '" + xml + "', 'test')");
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'test-acc', 'x')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, gold)"
        + " VALUES(2, 1, 1, 'GuardRole', 27, 1, 0, 0)");
    st.execute("INSERT INTO character_quest(character_id, quest_id, state)"
        + " VALUES(2, '" + QUEST_ID + "', 'AVAILABLE')");
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void cleanup(Path dir) throws Exception {
    try (var stream = Files.walk(dir)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }
}
