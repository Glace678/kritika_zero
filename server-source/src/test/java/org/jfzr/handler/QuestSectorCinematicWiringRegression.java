// 【模块职责】无头验证任务扇区过场全链路路由接线：0x3D5E 影片路径下发、重进防重、中段切扇区与全清去重及故障隔离。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动真实 CombatActionRouter、StageLoadRouter 与 StageSectorRouter；使用独立临时 SQLite。
// 【线程模型与不变量】单 JVM 隔离临时目录；不发 0xCC7D，不触碰正式数据库，异常降级不阻断开门与扇区切换。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更扇区过场路由接线后复跑本测试并核对全部 5 组验收场景。

package org.jfzr.handler;

import static org.jfzr.testing.GameAssertions.require;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.QuestSceneSync;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestCinematicDispatcher;
import org.jfzr.world.quest.QuestCinematicDispatcher.DispatchCue;
import org.jfzr.world.quest.QuestCinematicSink;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestCinematics.Variant;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class QuestSectorCinematicWiringRegression {
  private static final String OWNER = "sector-wiring-owner";
  private static final String STAGE_ID = "Ep04Stage02";
  private static final String SECTOR_1 = "Sector01";
  private static final String SECTOR_2 = "Sector02";
  private static final String SECTOR_3 = "Sector03";
  private static final String QUEST_WIRE = "Ep04Stage02_WIRE_001";
  private static final String QUEST_BAD_MOVIE = "Ep04Stage02_WIRE_BAD_MOVIE";
  private static final String MOVIE_PATH = "Movie/Ep04/Ep04Stage02_Sector02_Clear.bik";
  private static final int OP_SECTOR_CLEAR = 0x3D5E;
  private static final int OP_ENABLE_WARP_GATE = 0x43D1;

  private QuestSectorCinematicWiringRegression() {}

  public static void main(String[] args) throws Exception {
    Path resourceRoot = args.length > 0
        ? Path.of(args[0]).toRealPath()
        : Path.of("resource-minimal").toRealPath();
    Path scratch = Files.createTempDirectory("quest-sector-wiring-");
    Path dbPath = scratch.resolve("fixture.db");
    try {
      setupDatabase(dbPath);
      System.setProperty("jfzr.db.path", dbPath.toString());
      System.setProperty("jfzr.resource.root", resourceRoot.toString());
      System.setProperty("jfzr.frame.mode", "framed");
      System.setProperty("jfzr.bind.address", "127.0.0.1");
      System.setProperty("jfzr.extraSwitchFrames", "false");
      try (var ctx = openContext()) {
        var handler = new GameHandler(ctx);
        verifyFreshClearAndReopenGate(ctx, handler);
        verifyMidStageEnterAndClearedReentry(ctx, handler);
        verifyAllSectorsClearedNoDuplicate(ctx, handler);
        verifyInvalidMoviePathAndFaultIsolation(ctx, handler, scratch);
      }
      System.out.println("PASS QuestSectorCinematicWiringRegression all 5 scenarios verified");
    } finally {
      QuestCinematicDispatcher.resetShared();
      deleteTree(scratch);
    }
  }

  private static void verifyFreshClearAndReopenGate(GameContext ctx, GameHandler handler)
      throws Exception {
    var recorded = installRecorder(ctx);
    CharacterDao.Character role = createCharacter(ctx, 0, "WireHeroOne", 20);
    var channel = new EmbeddedChannel();
    try {
      Session session = bindDungeonSession(role, channel, SECTOR_2, "run-wire-1");
      handler.questSync.accept(session, RoleListBuilder.wstr(QUEST_WIRE));
      recorded.clear();
      drainPackets(channel);

      int stageEventsBefore = countStageEvents(ctx, role.id());
      session.clearedSectors().add(STAGE_ID + "/" + SECTOR_2);

      // Scenario 1: Fresh intermediate sector clear -> 0x3D5E carries full moviePath + 1 CLEAR_SECTOR
      CombatActionRouter.sendWarpGateOpen(handler, session, "0x8C56");
      List<Packet> freshPackets = drainPackets(channel);
      Packet sectorClear = findPacket(freshPackets, OP_SECTOR_CLEAR);
      Packet enableGate = findPacket(freshPackets, OP_ENABLE_WARP_GATE);
      require(sectorClear != null, "fresh clear must send 0x3D5E");
      require(enableGate != null, "fresh clear must send 0x43D1");
      int expectedBodyLen = 4 + 4 + (MOVIE_PATH.length() * 2) + 1;
      require(sectorClear.body().length == expectedBodyLen,
          "expected 0x3D5E body len=" + expectedBodyLen + " got=" + sectorClear.body().length);
      require(MOVIE_PATH.equals(readSectorClearMoviePath(sectorClear.body())),
          "0x3D5E moviePath mismatch: " + readSectorClearMoviePath(sectorClear.body()));
      require(recorded.size() == 1
          && recorded.getFirst().phase() == When.CLEAR_SECTOR
          && "CD_Wire_Clear_S2".equals(recorded.getFirst().scriptId())
          && MOVIE_PATH.equals(recorded.getFirst().moviePath()),
          "expected exactly 1 CLEAR_SECTOR cue on fresh intermediate clear");
      require(countStageEvents(ctx, role.id()) == stageEventsBefore,
          "intermediate sector clear must not touch p3_quest_stage_event");

      // Scenario 2: Re-entering already-cleared sector via StageLoadRouter.flushPendingSector (freshClear=false)
      recorded.clear();
      session.pendingSectorTail(new int[] {1, 0, 1, 0, 0, -1});
      session.pendingReopenGate(SECTOR_2);
      boolean flushed = StageLoadRouter.flushPendingSector(handler, session);
      require(flushed, "flushPendingSector should flush pending tail");
      List<Packet> reopenPackets = drainPackets(channel);
      Packet reopenClear = findPacket(reopenPackets, OP_SECTOR_CLEAR);
      Packet reopenGate = findPacket(reopenPackets, OP_ENABLE_WARP_GATE);
      require(reopenClear != null && reopenGate != null, "reopen must send 0x3D5E and 0x43D1");
      require(reopenClear.body().length == 9,
          "reopen 0x3D5E body must be 9 bytes empty path, got=" + reopenClear.body().length);
      require(readSectorClearMoviePath(reopenClear.body()).isEmpty(),
          "reopen 0x3D5E moviePath must be empty");
      require(recorded.isEmpty(), "reopen (freshClear=false) must not dispatch CLEAR_SECTOR");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyMidStageEnterAndClearedReentry(GameContext ctx, GameHandler handler)
      throws Exception {
    var recorded = installRecorder(ctx);
    CharacterDao.Character role = createCharacter(ctx, 1, "WireHeroTwo", 20);
    var channel = new EmbeddedChannel();
    try {
      Session session = bindDungeonSession(role, channel, SECTOR_1, "run-wire-2");
      handler.questSync.accept(session, RoleListBuilder.wstr(QUEST_WIRE));
      recorded.clear();
      drainPackets(channel);

      int stageEventsBefore = countStageEvents(ctx, role.id());
      var destS2 = new StageInfoDao.Destination(STAGE_ID, SECTOR_2, "WarpGate01");
      var planS2 = new StageSegmentSynthesizer.TransferPlan(0, 0, 1, 0, 0, false);

      // Scenario 3a: Mid-stage transfer into uncleared Sector02 -> 1 ENTER_SECTOR, 0 DB stage events
      StageSectorRouter.enterLinkedSector(
          handler, session, STAGE_ID, SECTOR_1, "WarpGate01", destS2, planS2);
      require(recorded.size() == 1
          && recorded.getFirst().phase() == When.ENTER_SECTOR
          && "CD_Wire_Enter_S2".equals(recorded.getFirst().scriptId()),
          "mid-stage enter into uncleared sector must dispatch 1 ENTER_SECTOR cue");
      require(countStageEvents(ctx, role.id()) == stageEventsBefore,
          "mid-stage enter must not modify p3_quest_stage_event");

      // Scenario 3b: Returning to already-cleared Sector02 -> 0 ENTER_SECTOR cues
      recorded.clear();
      session.clearedSectors().add(STAGE_ID + "/" + SECTOR_2);
      StageSectorRouter.enterLinkedSector(
          handler, session, STAGE_ID, SECTOR_3, "WarpGate02", destS2, planS2);
      require(recorded.isEmpty(),
          "returning to already-cleared sector must not dispatch ENTER_SECTOR");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyAllSectorsClearedNoDuplicate(GameContext ctx, GameHandler handler)
      throws Exception {
    var recorded = installRecorder(ctx);
    CharacterDao.Character role = createCharacter(ctx, 2, "WireHeroThree", 20);
    var channel = new EmbeddedChannel();
    try {
      Session session = bindDungeonSession(role, channel, SECTOR_3, "run-wire-3");
      handler.questSync.accept(session, RoleListBuilder.wstr(QUEST_WIRE));
      recorded.clear();
      drainPackets(channel);

      session.clearedSectors().add(STAGE_ID + "/" + SECTOR_1);
      session.clearedSectors().add(STAGE_ID + "/" + SECTOR_2);
      session.clearedSectors().add(STAGE_ID + "/" + SECTOR_3);

      // Scenario 4: All sectors cleared triggers stageEvent(true, true) -> CLEAR_SECTOR dispatched ONCE
      CombatActionRouter.sendWarpGateOpen(handler, session, "0x8C56");
      require(recorded.size() == 1
          && recorded.getFirst().phase() == When.CLEAR_SECTOR
          && "CD_Wire_Clear_S3".equals(recorded.getFirst().scriptId()),
          "all-sectors-cleared must dispatch CLEAR_SECTOR exactly once, got=" + recorded.size());

      // Even when all sectors are cleared, freshClear=false must not re-dispatch CLEAR_SECTOR
      recorded.clear();
      CombatActionRouter.sendWarpGateOpen(handler, session, "reopen-all-cleared", false);
      require(recorded.isEmpty(),
          "freshClear=false with all sectors cleared must not dispatch CLEAR_SECTOR");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyInvalidMoviePathAndFaultIsolation(
      GameContext ctx, GameHandler handler, Path scratch) throws Exception {
    // Scenario 5a: Throwing sink must not block 0x3D5E / 0x43D1 or quest state update
    var scripts = matchedScripts();
    QuestCinematicSink throwingSink = (sinkCtx, cue) -> {
      throw new IllegalStateException("injected sink failure " + cue.scriptId());
    };
    QuestCinematicDispatcher.installShared(
        new QuestCinematicDispatcher(ctx.database(), throwingSink, scripts, scripts));

    CharacterDao.Character role = createCharacter(ctx, 3, "WireHeroFault", 20);
    var channel = new EmbeddedChannel();
    try {
      Session session = bindDungeonSession(role, channel, SECTOR_2, "run-wire-fault");
      handler.questSync.accept(session, RoleListBuilder.wstr(QUEST_WIRE));
      drainPackets(channel);
      session.clearedSectors().add(STAGE_ID + "/" + SECTOR_2);

      CombatActionRouter.sendWarpGateOpen(handler, session, "0x8C56");
      List<Packet> packets = drainPackets(channel);
      require(findPacket(packets, OP_SECTOR_CLEAR) != null,
          "throwing sink must not block 0x3D5E");
      require(findPacket(packets, OP_ENABLE_WARP_GATE) != null,
          "throwing sink must not block 0x43D1");

      // Scenario 5b: Invalid moviePath (overlong > 65534) safely degrades to ""
      CharacterDao.Character badRole = createCharacter(ctx, 4, "WireHeroBadPath", 20);
      Session badSession = bindDungeonSession(badRole, channel, SECTOR_2, "run-wire-bad");
      handler.questSync.accept(badSession, RoleListBuilder.wstr(QUEST_BAD_MOVIE));
      drainPackets(channel);
      require(QuestSceneSync.sectorClearMoviePath(ctx, badSession, true).isEmpty(),
          "overlong moviePath must degrade to empty string");
      CombatActionRouter.sendWarpGateOpen(handler, badSession, "0x8C56");
      List<Packet> badPackets = drainPackets(channel);
      Packet badClear = findPacket(badPackets, OP_SECTOR_CLEAR);
      require(badClear != null && badClear.body().length == 9
          && readSectorClearMoviePath(badClear.body()).isEmpty(),
          "overlong moviePath must still send 9-byte empty 0x3D5E");

      // Scenario 5c: Runtime DB fault in QuestSceneSync.sectorClearMoviePath degrades to ""
      // without blocking 0x3D5E / 0x43D1 or dispatchSectorCinematic
      Path brokenDbPath = scratch.resolve("broken.db");
      setupDatabase(brokenDbPath);
      try (var brokenDb = new Database(brokenDbPath.toString())) {
        var config = ServerConfig.load();
        var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (var brokenCtx = ctor.newInstance(config, brokenDb)) {
          try (Connection conn = brokenDb.open(); Statement drop = conn.createStatement()) {
            drop.execute("DROP TABLE quest_rule_definition");
            drop.execute("DROP TABLE stage_difficulty_enum");
          }
          String degraded = QuestSceneSync.sectorClearMoviePath(brokenCtx, session, true);
          require(degraded.isEmpty(), "DB fault in sectorClearMoviePath must degrade to empty string");
          var brokenHandler = new GameHandler(brokenCtx);
          drainPackets(channel);
          CombatActionRouter.sendWarpGateOpen(brokenHandler, session, "0x8C56-db-fault");
          List<Packet> faultPackets = drainPackets(channel);
          Packet faultClear = findPacket(faultPackets, OP_SECTOR_CLEAR);
          Packet faultGate = findPacket(faultPackets, OP_ENABLE_WARP_GATE);
          require(faultClear != null && faultClear.body().length == 9
              && readSectorClearMoviePath(faultClear.body()).isEmpty(),
              "DB fault must still send 9-byte empty 0x3D5E");
          require(faultGate != null, "DB fault must still send 0x43D1");
        }
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static List<DispatchCue> installRecorder(GameContext ctx) {
    var recorded = new ArrayList<DispatchCue>();
    var scripts = matchedScripts();
    QuestCinematicSink sink = (sinkCtx, cue) -> recorded.add(cue);
    QuestCinematicDispatcher.installShared(
        new QuestCinematicDispatcher(ctx.database(), sink, scripts, scripts));
    return recorded;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    var out = new ArrayList<Packet>();
    while (true) {
      Object msg = channel.readOutbound();
      if (msg == null) {
        break;
      }
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int offset = 0;
          while (offset + FrameCodec.HEADER_LEN <= bytes.length) {
            int total = (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8);
            if (total < FrameCodec.HEADER_LEN || offset + total > bytes.length) {
              break;
            }
            int opcode = (bytes[offset + 4] & 0xFF) | ((bytes[offset + 5] & 0xFF) << 8);
            byte[] body = new byte[total - FrameCodec.HEADER_LEN];
            System.arraycopy(bytes, offset + FrameCodec.HEADER_LEN, body, 0, body.length);
            out.add(new Packet(opcode, body));
            offset += total;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    return null;
  }

  private static String readSectorClearMoviePath(byte[] body) {
    require(body != null && body.length >= 9, "0x3D5E body too short");
    Object[] parsed = RoleListBuilder.readWstr(body, 4);
    int bytesConsumed = (Integer) parsed[1];
    require(4 + bytesConsumed + 1 == body.length, "0x3D5E trailing clearFlag mismatch");
    return (String) parsed[0];
  }

  private static int countStageEvents(GameContext ctx, long charId) throws Exception {
    try (Connection conn = ctx.database().open()) {
      if (!StageSectorRouter.tableExists(conn, "p3_quest_stage_event")) {
        return 0;
      }
      try (var ps = conn.prepareStatement(
          "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=?")) {
        ps.setLong(1, charId);
        try (var rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static CharacterDao.Character createCharacter(
      GameContext ctx, int slot, String name, int level) throws Exception {
    var account = ctx.accounts().findOrCreate(OWNER, "");
    var role = ctx.characters().create(account.id(), slot, name, 27);
    try (Connection conn = ctx.database().open();
        var ps = conn.prepareStatement("UPDATE game_character SET level=? WHERE id=?")) {
      ps.setInt(1, level);
      ps.setLong(2, role.id());
      ps.executeUpdate();
    }
    try (Connection conn = ctx.database().open();
        var ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO character_progression(character_id, skill_points) VALUES(?, 0)")) {
      ps.setLong(1, role.id());
      ps.executeUpdate();
    }
    return ctx.characters().findById(role.id());
  }

  private static Session bindDungeonSession(
      CharacterDao.Character role, EmbeddedChannel channel, String sector, String runId) {
    Session session = new Session("wire-reg-" + role.id(), channel, Stage.GAME);
    session.account(OWNER);
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.villageEntry(false);
    session.currentStage(STAGE_ID);
    session.combatSector(sector);
    session.dungeonDifficulty(1);
    session.dungeonRunId(runId);
    return session;
  }

  private static void setupDatabase(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
        runResourceSql(sql, "/gameplay_defaults.sql");
        runResourceSql(sql, "/quest_runtime_defaults.sql");
        runResourceSql(sql, "/quest_auxiliary_defaults.sql");
        runResourceSql(sql, "/progression_defaults.sql");
        runResourceSql(sql, "/promotion_defaults.sql");
        sql.execute("CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,"
            + " source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + " instance_id INTEGER, PRIMARY KEY(character_id, slot))");
        sql.execute("CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, item_id TEXT, item_name TEXT, category TEXT,"
            + " sub_category TEXT, grade TEXT, max_durability REAL DEFAULT 100,"
            + " equip_slot TEXT, required_level INTEGER DEFAULT 1, status_xml TEXT DEFAULT '')");
        sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER DEFAULT 0, slot_index INTEGER DEFAULT 0,"
            + " item_serial INTEGER DEFAULT 1, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " grade TEXT DEFAULT 'LEGEND', durability REAL DEFAULT 100,"
            + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
            + " enhance_level INTEGER DEFAULT 0, tab INTEGER DEFAULT 0)");
        sql.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule("
            + "skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 0)");
        sql.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, OwnerClassType TEXT,"
            + " UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn TEXT,"
            + " SkillDetailInfo_MinLevelToLearn TEXT, SkillDetailInfo_LearnInterval TEXT,"
            + " SkillDetailInfo_MaxLevel TEXT, SkillDetailInfo_AutoLearnSkillLevel TEXT,"
            + " SkillDetailInfo_LimitedLevel TEXT)");
        sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(20, 100000, 'test')");
        sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
        sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
        sql.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT NOT NULL)");
        sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " ClassType INTEGER, EquipCategories TEXT, FirstStageId TEXT, DefaultQuest TEXT,"
            + " BaseStatusId TEXT, Scale TEXT)");
        sql.execute("INSERT INTO ClassInfo VALUES(1, 'F_WARRIOR', 27, '', 'Ep01Village01', '', '', '(1,1,1)')");
        sql.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
        sql.execute("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES"
            + "('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),"
            + "('object_type','1'),('collision_group','1'),('team','PLAYER'),"
            + "('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
        sql.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,"
            + " Key TEXT, StatusType TEXT, Range TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS vip_effect_status("
            + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
        sql.execute("CREATE TABLE IF NOT EXISTS vip_level_rule("
            + "level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
        sql.execute("CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER PRIMARY KEY, membership_expire TEXT, vip_point INTEGER)");
        sql.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
            + "character_id INTEGER, status_key TEXT, value REAL)");
        sql.execute("CREATE TABLE IF NOT EXISTS TutorialInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " StageId TEXT, _ordinal TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, AcceptNpc TEXT,"
            + " CompleteNpc TEXT, StageIds TEXT, Category TEXT, CompleteCondition_MinimumDifficulty TEXT,"
            + " AcceptCondition_Classes TEXT, AcceptCondition_PrecedingQuests TEXT, src_file TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
            + " MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT, OpenAllDifficultiesByLevelUp TEXT)");
        sql.execute("INSERT INTO StageInfo VALUES(1, '" + STAGE_ID + "', 'NORMAL', '1', '1~70', 'false')");
        sql.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT,"
            + " SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
        sql.execute("INSERT INTO Sector VALUES(1, '" + SECTOR_1 + "', 'StageInfo', '1', '0', '(0,0,0)', '', 'false')");
        sql.execute("INSERT INTO Sector VALUES(2, '" + SECTOR_2 + "', 'StageInfo', '1', '1', '(100,0,200)', '', 'false')");
        sql.execute("INSERT INTO Sector VALUES(3, '" + SECTOR_3 + "', 'StageInfo', '1', '2', '(200,0,300)', '', 'true')");
        sql.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType("
            + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo("
            + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
            + " _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT,"
            + " Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS PopGroupInfo("
            + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment("
            + "stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER,"
            + " PRIMARY KEY(stage_id, sector_id, kind))");
        sql.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, Id TEXT,"
            + " Position TEXT, Direction TEXT, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
        sql.execute("INSERT INTO WarpGate VALUES(1, 'WarpGate01', '(100,200)', '(0,0,1)', 'Sector', '2', '0')");
        sql.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
            + " _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
            + " _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT,"
            + " MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
        sql.execute("CREATE TABLE IF NOT EXISTS NpcCondition(row_id INTEGER PRIMARY KEY, Type TEXT,"
            + " Key TEXT, Value TEXT, ApprovedStages TEXT, _parent_table TEXT, _parent_row_id TEXT,"
            + " _ordinal TEXT)");
        sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL', 1, 'test')");
        sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted', '20', 'test')");
        sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level', '75', 'test')");
        sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10, 500, 120, 'test')");
        insertQuest(conn, 1, QUEST_WIRE, "MAIN", 10, wireQuestXml());
        insertQuest(conn, 2, QUEST_BAD_MOVIE, "MAIN", 10, badMovieQuestXml());
      }
      org.jfzr.data.LauncherMigration.apply(db);
    }
  }

  private static void insertQuest(
      Connection conn, int rowId, String id, String cat, int level, String xml) throws Exception {
    try (var ps = conn.prepareStatement(
        "INSERT INTO Quest VALUES(?, ?, '', '', ?, ?, 'NORMAL', '', '', 'Quest/Quest_CN.xml')")) {
      ps.setInt(1, rowId);
      ps.setString(2, id);
      ps.setString(3, STAGE_ID);
      ps.setString(4, cat);
      ps.executeUpdate();
    }
    try (var ps = conn.prepareStatement(
        "INSERT INTO quest_rule_definition VALUES(?, ?, ?, ?, 'test')")) {
      ps.setString(1, id);
      ps.setString(2, cat);
      ps.setInt(3, level);
      ps.setString(4, xml);
      ps.executeUpdate();
    }
  }

  private static String wireQuestXml() {
    return "<Quest>"
        + "<Id value=\"" + QUEST_WIRE + "\"/>"
        + "<Category value=\"MAIN\"/>"
        + "<Level value=\"10\"/>"
        + "<AcceptCondition/>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/></CompleteCondition>"
        + "<CompleteReward/>"
        + "<CinematicDialogInfo>"
        + "  <OnEnterSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_2
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Wire_Enter_S2\"/></Item>"
        + "  </OnEnterSector>"
        + "  <OnClearSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_2
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Wire_Clear_S2\"/>"
        + "    <QuestMoviePath value=\"" + MOVIE_PATH + "\"/></Item>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_3
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo><DialogId value=\"CD_Wire_Clear_S3\"/></Item>"
        + "  </OnClearSector>"
        + "</CinematicDialogInfo>"
        + "</Quest>";
  }

  private static String badMovieQuestXml() {
    String overlong = "a".repeat(65535);
    return "<Quest>"
        + "<Id value=\"" + QUEST_BAD_MOVIE + "\"/>"
        + "<Category value=\"MAIN\"/>"
        + "<Level value=\"10\"/>"
        + "<AcceptCondition/>"
        + "<CompleteCondition><MinimumDifficulty value=\"NORMAL\"/></CompleteCondition>"
        + "<CompleteReward/>"
        + "<CinematicDialogInfo>"
        + "  <OnClearSector>"
        + "    <Item><SectorInfo><StageId value=\"" + STAGE_ID + "\"/><SectorId value=\"" + SECTOR_2
        + "\"/><Difficulty value=\"NORMAL\"/></SectorInfo>"
        + "    <QuestMoviePath value=\"" + overlong + "\"/></Item>"
        + "  </OnClearSector>"
        + "</CinematicDialogInfo>"
        + "</Quest>";
  }

  private static Map<String, List<Line>> matchedScripts() {
    var scripts = new LinkedHashMap<String, List<Line>>();
    List<Line> line = List.of(new Line("NPC", 0, "LINE_OK",
        List.of(new Variant("F_WARRIOR", "LINE_OK", "NPC", "", "", "NORMAL", "DEFAULT")),
        "", "", 2.0f, List.of(), "NORMAL", "DEFAULT"));
    scripts.put("CD_Wire_Enter_S2", line);
    scripts.put("CD_Wire_Clear_S2", line);
    scripts.put("CD_Wire_Clear_S3", line);
    return scripts;
  }

  private static GameContext openContext() throws Exception {
    var config = ServerConfig.load();
    var db = new Database(config.databasePath(), config.soloBalance());
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void runResourceSql(Statement sql, String resource) throws Exception {
    try (var stream = QuestSectorCinematicWiringRegression.class.getResourceAsStream(resource)) {
      String text = stripComments(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
      boolean inQuote = false;
      var current = new StringBuilder();
      for (int i = 0; i < text.length(); i++) {
        char ch = text.charAt(i);
        if (ch == '\'') {
          inQuote = !inQuote;
        }
        if (ch == ';' && !inQuote) {
          String trimmed = current.toString().trim();
          if (!trimmed.isEmpty()) {
            sql.execute(trimmed);
          }
          current.setLength(0);
        } else {
          current.append(ch);
        }
      }
      String tail = current.toString().trim();
      if (!tail.isEmpty()) {
        sql.execute(tail);
      }
    }
  }

  private static String stripComments(String sqlText) {
    var out = new StringBuilder();
    for (String line : sqlText.split("\\R")) {
      if (!line.trim().startsWith("--")) {
        out.append(line).append('\n');
      }
    }
    return out.toString();
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

}
