// 【模块职责】回归验证跨图传送的共享进本互斥、通道活性门禁、统一运行态重置、进图任务记录与回城清理。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动真实 GameHandler、CrossStageTransfer、StageLifecycleRouter 与 StageLoadRouter。
// 【线程模型与不变量】使用独立临时 SQLite 与最小资源目录，不访问正式库；结束后清理所有临时目录与通道。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留全部 5 类场景断言，修改跨图或进本重置逻辑后必跑本回归。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CrossStageTransferRegression {
  private static final String VILLAGE = "CrossVillage01";
  private static final String STAGE_A = "CrossStageA";
  private static final String STAGE_B = "CrossStageB";
  private static final String SECTOR = "Sector01";
  private static final String QUEST_ENTRY = "Q_CROSS_STAGE_ENTRY";

  private CrossStageTransferRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("cross-stage-transfer-reg-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchema(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      prepareRuntimeTables(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      var ctor = GameContext.class.getDeclaredConstructor(
          ServerConfig.class, Database.class, WaveSpawner.View.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(config, db, view)) {
        seedFixtureData(ctx);
        org.jfzr.data.RoleProtocolMigration.apply(db, resRoot.toString());
        GameHandler handler = new GameHandler(ctx);
        if (args.length == 0 || !"--ordinary-arrival".equals(args[0])) {
          testMutualExclusionBetweenD20FAndCrossStage(ctx, handler);
          testInactiveChannelAndRevokedSessionDeniedWithZeroDebit(ctx, handler);
        }
        testStateResetMonotonicTimerAndRecordEntry(ctx, handler);
        testCrossStageReturnToVillageCleanup(ctx, handler);
      }
      System.out.println("CROSS_STAGE_TRANSFER_REGRESSION OK");
    } finally {
      deleteRecursive(tempRoot);
    }
  }

  private static void testMutualExclusionBetweenD20FAndCrossStage(
      GameContext ctx, GameHandler handler) throws Exception {
    var ch = new EmbeddedChannel();
    try {
      Session session = makeSession(ctx, 1, 1, VILLAGE, true, ch);
      session.account("u1");
      ctx.sessions().claimAccountOwnership(session);

      // 1a. 0xD20F in progress blocks cross-stage transfer with zero extra debit.
      handler.onPacket(session, new Packet(0xD20F, encodeStartStageBody(STAGE_A, false)));
      List<Integer> enterOps = drainOpcodes(ch);
      check(!enterOps.contains(StageLicenseCodec.FAILED), "0xD20F entry must succeed: " + enterOps);
      check(STAGE_A.equals(session.currentStage()) && !session.villageEntry(),
          "0xD20F must transition to STAGE_A");
      String runAfterD20F = session.dungeonRunId();
      int fatigueAfterD20F = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1");
      int entriesAfterD20F = queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1");

      CrossStageTransfer.useCrossStageLink(
          handler, session, STAGE_A, SECTOR, "WarpToB",
          new StageInfoDao.Destination(STAGE_B, SECTOR, "WarpFromA"));
      check(STAGE_A.equals(session.currentStage()) && runAfterD20F.equals(session.dungeonRunId()),
          "cross-stage during active 0xD20F load must be rejected without mutating session");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == fatigueAfterD20F,
          "rejected cross-stage must not debit fatigue");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == entriesAfterD20F,
          "rejected cross-stage must not insert dungeon entry");

      // Finish load handshake to release ENTRY_IN_PROGRESS.
      handler.onPacket(session, new Packet(0xFE97, new byte[0]));
      handler.onPacket(session, new Packet(0x9033, new byte[0]));
      drainOpcodes(ch);

      // 1b. Cross-stage transfer in progress blocks 0xD20F with 1293 and zero extra debit.
      CrossStageTransfer.useCrossStageLink(
          handler, session, STAGE_A, SECTOR, "WarpToB",
          new StageInfoDao.Destination(STAGE_B, SECTOR, "WarpFromA"));
      drainOpcodes(ch);
      check(STAGE_B.equals(session.currentStage()) && !session.villageEntry(),
          "cross-stage transfer after lock release must enter STAGE_B");
      String runAfterCross = session.dungeonRunId();
      int fatigueAfterCross = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1");
      int entriesAfterCross = queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1");

      handler.onPacket(session, new Packet(0xD20F, encodeStartStageBody(STAGE_A, false)));
      List<Integer> blockedOps = drainOpcodes(ch);
      check(blockedOps.contains(StageLicenseCodec.FAILED),
          "0xD20F during cross-stage load must receive 1293: " + blockedOps);
      check(STAGE_B.equals(session.currentStage()) && runAfterCross.equals(session.dungeonRunId()),
          "blocked 0xD20F must not mutate cross-stage session state");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == fatigueAfterCross,
          "blocked 0xD20F must not debit fatigue");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=1") == entriesAfterCross,
          "blocked 0xD20F must not insert dungeon entry");

      StageLifecycleRouter.clearEntryInProgress(session);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testInactiveChannelAndRevokedSessionDeniedWithZeroDebit(
      GameContext ctx, GameHandler handler) throws Exception {
    // 2a. Revoked session denied before any DB debit or session mutation.
    var chRevoked = new EmbeddedChannel();
    try {
      Session session = makeSession(ctx, 2, 2, VILLAGE, true, chRevoked);
      session.account("u2");
      session.revoke();
      CrossStageTransfer.useCrossStageLink(
          handler, session, VILLAGE, SECTOR, "WarpToB",
          new StageInfoDao.Destination(STAGE_B, SECTOR, "WarpFromVillage"));
      check(VILLAGE.equals(session.currentStage()) && session.villageEntry(),
          "revoked session must remain in VILLAGE");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=2") == 0,
          "revoked session must have zero fatigue debit");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=2") == 0,
          "revoked session must have zero dungeon entry rows");
    } finally {
      chRevoked.finishAndReleaseAll();
    }

    // 2b. Closed channel denied before any DB debit or session mutation.
    var chClosed = new EmbeddedChannel();
    Session closedSession = makeSession(ctx, 3, 3, VILLAGE, true, chClosed);
    closedSession.account("u3");
    chClosed.close().syncUninterruptibly();
    try {
      CrossStageTransfer.useCrossStageLink(
          handler, closedSession, VILLAGE, SECTOR, "WarpToB",
          new StageInfoDao.Destination(STAGE_B, SECTOR, "WarpFromVillage"));
      check(VILLAGE.equals(closedSession.currentStage()) && closedSession.villageEntry(),
          "closed channel session must remain in VILLAGE");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=3") == 0,
          "closed channel must have zero fatigue debit");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=3") == 0,
          "closed channel must have zero dungeon entry rows");
    } finally {
      chClosed.finishAndReleaseAll();
    }
  }

  private static void testStateResetMonotonicTimerAndRecordEntry(
      GameContext ctx, GameHandler handler) throws Exception {
    var ch = new EmbeddedChannel();
    try {
      Session session = makeSession(ctx, 4, 4, STAGE_A, false, ch);
      session.account("u4");
      session.dungeonRunId("stale-run-4");
      ctx.sessions().claimAccountOwnership(session);

      // Seed dirty per-run state and a stale LOADED_MARKS entry via 0x9033.
      session.questNpc(777, "OldQuestNpc");
      session.combatPlayerHp(50.0);
      session.combatPlayerMp(42.0);
      session.combatHits(7);
      session.nextStageEntry(true);
      session.monsterDeathOpenedDoor(true);
      handler.onPacket(session, new Packet(0xFE97, new byte[0]));
      handler.onPacket(session, new Packet(0x9033, new byte[0]));
      session.pendingSpawnBodies(List.of(new byte[] {1, 2, 3}));
      check(drainOpcodes(ch).contains(0x1DD9) && session.identityFrameSent(),
          "first ordinary map load must really publish the role identity");
      check(loadedMarksMap().containsKey(session), "pre-condition: LOADED_MARKS must contain stale mark");

      // Cross-stage transfer into STAGE_B.
      CrossStageTransfer.useCrossStageLink(
          handler, session, STAGE_A, SECTOR, "WarpToB",
          new StageInfoDao.Destination(STAGE_B, SECTOR, "WarpFromA"));
      drainOpcodes(ch);

      // Assert full per-run state cleanup, monotonic timer, and pendingSectorName == null.
      check(STAGE_B.equals(session.currentStage()) && !session.villageEntry(),
          "session must transition to STAGE_B");
      check(session.questNpcId(777) == null && !session.hasQuestNpc("OldQuestNpc"),
          "quest actors must be reset on cross-stage transfer");
      check(session.combatPlayerHp() == -1.0,
          "combatPlayerHp must be reset to -1.0, got " + session.combatPlayerHp());
      check(session.combatPlayerMp() == -1.0,
          "combatPlayerMp must be reset to -1.0, got " + session.combatPlayerMp());
      check(session.combatHits() == 0,
          "combatHits must be reset to 0, got " + session.combatHits());
      check(!session.nextStageEntry(), "nextStageEntry must be reset to false");
      check(!session.monsterDeathOpenedDoor(), "monsterDeathOpenedDoor must be reset to false");
      check(session.pendingSpawnBodies() == null, "pendingSpawnBodies must be reset to null");
      check(!loadedMarksMap().containsKey(session), "stale LOADED_MARKS must be cleared");
      check(session.dungeonRunId() != null && !"stale-run-4".equals(session.dungeonRunId()),
          "cross-stage dungeon entry must allocate a new dungeonRunId");
      check(StageLifecycleRouter.runStartNanos(session, session.dungeonRunId()) != null,
          "RUN_START_NANOS must be recorded for new cross-stage dungeonRunId");
      check(session.pendingSectorName() == null,
          "pendingSectorName must be null so 0x9033 runs initial dungeon load");
      check(session.pendingLoadEndBody() != null,
          "pendingLoadEndBody must remain scheduled for 0x9033");

      // Acknowledge the new loading gate before reporting the stage loaded.
      handler.onPacket(session, new Packet(0xFE97, new byte[0]));
      handler.onPacket(session, new Packet(0x9033, new byte[0]));
      drainOpcodes(ch);
      check(session.round1TailSent(), "0x9033 after cross-stage dungeon entry must set round1TailSent=true");
      check(queryInt(ctx,
          "SELECT remaining_count FROM character_quest_counter WHERE character_id=4 AND quest_id='"
              + QUEST_ENTRY + "' AND kind='ENTER'") == 0,
          "questSync.recordEntry must decrement ENTER quest objective to 0");
      check(StageLifecycleRouter.tryAcquireEntry(session),
          "ENTRY_IN_PROGRESS lock must be released after 0x9033");
      StageLifecycleRouter.clearEntryInProgress(session);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testCrossStageReturnToVillageCleanup(
      GameContext ctx, GameHandler handler) throws Exception {
    var ch = new EmbeddedChannel();
    try {
      Session session = makeSession(ctx, 5, 5, VILLAGE, true, ch);
      session.account("u5");
      ctx.sessions().claimAccountOwnership(session);

      // Enter STAGE_B via cross-stage first so DungeonEntry receipt & RUN_START_NANOS are populated.
      CrossStageTransfer.useCrossStageLink(
          handler, session, VILLAGE, SECTOR, "WarpToB",
          new StageInfoDao.Destination(STAGE_B, SECTOR, "WarpFromVillage"));
      handler.onPacket(session, new Packet(0xFE97, new byte[0]));
      handler.onPacket(session, new Packet(0x9033, new byte[0]));
      drainOpcodes(ch);
      String dungeonRunId = session.dungeonRunId();
      check(dungeonRunId != null && StageLifecycleRouter.runStartNanos(session, dungeonRunId) != null,
          "pre-condition: dungeonRunId and RUN_START_NANOS must exist before village return");
      check(receiptsMap().containsKey(session),
          "pre-condition: DungeonEntry receipt must exist before village return");

      // Cross-stage return to VILLAGE.
      CrossStageTransfer.useCrossStageLink(
          handler, session, STAGE_B, SECTOR, "WarpToVillage",
          new StageInfoDao.Destination(VILLAGE, SECTOR, "WarpFromB"));
      drainOpcodes(ch);

      check(session.villageEntry() && VILLAGE.equals(session.currentStage()),
          "cross-stage return must transition to VILLAGE");
      check(session.dungeonRunId() == null, "cross-stage return to village must clear dungeonRunId");
      check(StageLifecycleRouter.runStartNanos(session, dungeonRunId) == null,
          "cross-stage return to village must clear RUN_START_NANOS");
      check(!receiptsMap().containsKey(session),
          "cross-stage return to village must clear DungeonEntry receipt");
      check(!loadedMarksMap().containsKey(session),
          "cross-stage return to village must clear LOADED_MARKS");

      // Client completes village load with 0xFE97 -> ENTRY_IN_PROGRESS released.
      handler.onPacket(session, new Packet(0xFE97, new byte[0]));
      drainOpcodes(ch);
      check(StageLifecycleRouter.tryAcquireEntry(session),
          "ENTRY_IN_PROGRESS lock must be released after village 0xFE97");
      StageLifecycleRouter.clearEntryInProgress(session);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<Session, ?> loadedMarksMap() throws Exception {
    Field f = StageLoadRouter.class.getDeclaredField("LOADED_MARKS");
    f.setAccessible(true);
    return (Map<Session, ?>) f.get(null);
  }

  @SuppressWarnings("unchecked")
  private static Map<Session, ?> receiptsMap() throws Exception {
    Field f = DungeonEntry.class.getDeclaredField("RECEIPTS");
    f.setAccessible(true);
    return (Map<Session, ?>) f.get(null);
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39038, 39036, 39035,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    StageSameStageReentryRegression.copyFormulaFixtures(resRoot);
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 1.0 + avgMultikill * 1.0; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(
        dbDir.resolve("GeneralInfo.xml"),
        "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      installClassCatalog(st);
      st.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
              + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
              + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
              + " MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT,"
              + " StartingSectorId TEXT DEFAULT 'Sector01', StartingPosition TEXT DEFAULT '(0,0)',"
              + " StartingRectangle TEXT DEFAULT '(0,0,4,4)')");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT,"
              + " SectorCenterPosition TEXT DEFAULT '(0,0,0)', IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  static void installClassCatalog(Statement sql) throws Exception {
    sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER,"
        + " DefaultQuest TEXT DEFAULT '', Scale TEXT DEFAULT '(1,1,1)', BaseStatusId TEXT,"
        + " ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT,"
        + " DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0)");
  }

  static void installArrivalFixture(Statement sql) throws Exception {
    StageSameStageReentryRegression.installRoleColumns(sql);
    sql.execute("CREATE TABLE IF NOT EXISTS character_vip_reward(character_id INTEGER NOT NULL,"
        + "step INTEGER NOT NULL,granted_at TEXT,PRIMARY KEY(character_id,step))");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,"
        + "slot INTEGER NOT NULL,oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))");
    sql.execute("CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL)");
    sql.execute("CREATE TABLE IF NOT EXISTS p4_account_collection(account_id INTEGER,category TEXT,collection_id TEXT,"
        + "PRIMARY KEY(account_id,category,collection_id))");
    StageSameStageReentryRegression.installStatusTables(sql);
    StageSameStageReentryRegression.installNpcAndLootTables(sql);
    // These are synthetic level-5 and level-20 roles. Require an exact row, not the nearest-level fallback.
    sql.execute("INSERT INTO stage_combat_power_critical_requirement(level,required_rating) VALUES(5,100),(20,100)");
    sql.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,"
        + "instance INTEGER,visible INTEGER DEFAULT 1,PRIMARY KEY(character_id,tab,slot))");
    sql.execute("CREATE TABLE IF NOT EXISTS p3_dye(character_id INTEGER,instance INTEGER,channel INTEGER,"
        + "color INTEGER,PRIMARY KEY(character_id,instance,channel))");
    sql.execute("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,"
        + "visible INTEGER,PRIMARY KEY(character_id,tab,slot))");
    sql.execute("CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER,selector TEXT,hidden INTEGER,"
        + "PRIMARY KEY(character_id,selector))");
    sql.execute("CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, LevelRange TEXT, GainSkillPoint TEXT)");
    sql.execute("INSERT OR IGNORE INTO SkillPointInfo VALUES(1,'WARRIOR')");
    sql.execute("INSERT OR IGNORE INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(1,70)','1')");
    sql.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT,status_key TEXT,status_type TEXT,value TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,"
        + "slot TEXT,equip_id INTEGER,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,"
        + "equipped INTEGER,item_row_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY,slot_index INTEGER,"
        + "tab_index INTEGER,equip_tab TEXT,enabled INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY,character_id INTEGER,"
        + "title_id TEXT,source_quest TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,source_quest TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY,wire_value INTEGER)");
    for (String table : List.of("AdditionalNpcPopInfosType", "AdditionalNpcPopInfo", "PopGroupInfo")) {
      sql.execute("CREATE TABLE IF NOT EXISTS " + table
          + "(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT)");
    }
    sql.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY,"
        + "_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,Id TEXT,Position TEXT,Direction TEXT,Scale TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY,"
        + "_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,Visible TEXT,QuestId TEXT,QuestType TEXT,MinimumDifficulty TEXT)");
  }

  private static void prepareRuntimeTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, return_x REAL, return_y REAL, return_z REAL, return_dir_x REAL, return_dir_z REAL, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 50)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, definition_xml TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_counter(character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, kind TEXT NOT NULL, target TEXT NOT NULL, required_count INTEGER NOT NULL, remaining_count INTEGER NOT NULL, PRIMARY KEY(character_id, quest_id, kind, target))");
      st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      installArrivalFixture(st);
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('warp_spawn_margin','1.0'),('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO ClassInfo(row_id, ClassType, Id, ActionListId, StageDefaultActionId, VillageDefaultActionId) VALUES(1, 1, 'WARRIOR', 'WARRIOR_ACTION', 'Stand', 'Stand')",
        "INSERT INTO StageInfo(row_id, Id, StageType, MinimumLevelToGetLicense, OpenAllDifficultiesByLevelUp,"
            + " Level, IsStageLevelByPlayer, EnterLevelRange, MaxDailyPlayCount, RandomSector_Enable, src_file)"
            + " VALUES"
            + " (1, '" + VILLAGE + "', 'VILLAGE', '1', 'true', '1', 'false', '(1, 70)', '0', 'false', 'v.xml'),"
            + " (2, '" + STAGE_A + "', 'STAGE', '1', 'true', '10', 'false', '(1, 70)', '0', 'false', 'a.xml'),"
            + " (3, '" + STAGE_B + "', 'STAGE', '1', 'true', '10', 'false', '(1, 70)', '0', 'false', 'b.xml')",
        "INSERT INTO Sector(row_id, _parent_table, _parent_row_id, _ordinal, Id, StartingPosition, SectorPath)"
            + " VALUES"
            + " (1, 'StageInfo', '1', '0', '" + SECTOR + "', '0,0,0', 'v.sec'),"
            + " (2, 'StageInfo', '2', '0', '" + SECTOR + "', '0,0,0', 'a.sec'),"
            + " (3, 'StageInfo', '3', '0', '" + SECTOR + "', '0,0,0', 'b.sec')",
        "INSERT INTO WarpGate(row_id, _parent_table, _parent_row_id, Id, Position, Direction)"
            + " VALUES (1,'Sector','3','WarpFromA','(1,2)','(0,0,1)'),"
            + " (2,'Sector','3','WarpFromVillage','(2,3)','(0,0,1)'),"
            + " (3,'Sector','1','WarpFromB','(3,4)','(0,0,1)')",
        "INSERT INTO PopInfo(row_id, _parent_table, _parent_row_id, _parent_type, _ordinal, NpcId,"
            + " Position, Direction, LocationId, TeamId)"
            + " VALUES"
            + " (1, 'Sector', '2', 'Apple::Sdb::Sector', '0', 'MobA', '0,0,0', '0,0,1', 'Loc1', 'Enemy'),"
            + " (2, 'Sector', '3', 'Apple::Sdb::Sector', '0', 'MobB', '0,0,0', '0,0,1', 'Loc1', 'Enemy')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) "
            + "SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT INTO quest_rule_definition(quest_id, category, level, definition_xml, source) VALUES('"
            + QUEST_ENTRY + "', 'MAIN', 1, '<item><Id value=\"" + QUEST_ENTRY
            + "\"/><CompleteCondition><StageConditions><item><key value=\"" + STAGE_B
            + "\"/><value><EnterCount value=\"1\"/></value></item></StageConditions></CompleteCondition></item>', 'test')");

    for (int id = 1; id <= 5; id++) {
      execSql(ctx,
          "INSERT INTO account(id, login, password_hash) VALUES(" + id + ", 'u" + id + "', 'h')",
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(" + id + ", " + id + ", 0, 'Hero" + id + "', 1, 20, 1000)",
          "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
              + " VALUES(" + id + ", '" + today + "', 0, 0)");
      ctx.stageLicenses().refresh(id);
    }
    execSql(ctx,
        "INSERT INTO character_quest(character_id, quest_id, state) VALUES(4, '" + QUEST_ENTRY + "', 'ACCEPTED')",
        "INSERT INTO character_quest_counter(character_id, quest_id, kind, target, required_count, remaining_count)"
            + " VALUES(4, '" + QUEST_ENTRY + "', 'ENTER', '" + STAGE_B + "', 1, 1)");
  }

  private static Session makeSession(
      GameContext ctx, long accountId, int charId, String stage, boolean village, EmbeddedChannel channel) {
    Session s = new Session("cross-test-" + charId, channel, Stage.GAME);
    s.account("u" + accountId);
    s.accountId(accountId);
    s.playerSerial(1000 + charId);
    s.selectCharacter(ctx.characters().findById(charId));
    s.currentStage(stage);
    s.combatSector(SECTOR);
    s.dungeonDifficulty(1);
    s.villageEntry(village);
    return s;
  }

  private static byte[] encodeStartStageBody(String stageId, boolean restart) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(1)
        .u8(1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(restart ? 1 : 0)
        .u8(0)
        .u8(1)
        .u8(0)
        .u32(0)
        .u32(0)
        .toByteArray();
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    List<Integer> opcodes = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            opcodes.add(buf.getUnsignedShortLE(4));
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void execSql(GameContext ctx, String... statements) throws Exception {
    try (Connection conn = ctx.database().open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryInt(GameContext ctx, String sql) throws Exception {
    try (Connection conn = ctx.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "query returned no rows: " + sql);
      return rs.getInt(1);
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp directory cleanup.
        }
      });
    }
  }
}
