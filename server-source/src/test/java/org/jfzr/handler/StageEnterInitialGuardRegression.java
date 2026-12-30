// 【模块职责】无头验证 0x67EE 一次性初入守卫在首次入场、切角重入、普通副本、混沌之塔与教程关下的阻断边界。
// 【上游入口与下游输出】在隔离临时 SQLite 与 EmbeddedChannel 上驱动真实 StageLifecycleRouter、DungeonEntry 与 StageWaveRuntime。
// 【线程模型与不变量】主线程顺序执行；仅使用临时目录与隔离库，不触及正式数据或外部私有资产。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整 0x67EE 守卫时须同步运行本回归与 StageEnterPrevalidationRegression。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageWaveRuntime;

public final class StageEnterInitialGuardRegression {
  private static final String VILLAGE = "Ep01Village01";
  private static final String NORMAL_STAGE = "GuardStage01";
  private static final String TUTORIAL_STAGE = "GuardTutorial01";
  private static final String SECTOR = "Sector01";

  private record WireFrame(int opcode, byte[] body) {}

  private StageEnterInitialGuardRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path work = Files.createTempDirectory("stage-enter-guard-");
    Path resources = work.resolve("res");
    Path dbPath = work.resolve("guard.sqlite");
    Database db = null;
    GameContext ctx = null;
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      seedDatabase(db);
      ServerConfig config = buildConfig(dbPath, resources.toString());
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);

      case1FirstEntryAndCharacterSwitch(ctx, handler);
      case2NormalDungeonReplayBlocked(ctx, handler);
      case3ChaosTowerReplayBlocked(ctx, handler);
      case4TutorialStageForcedVillageReplayBlocked(ctx, handler);
      System.out.println("PASS StageEnterInitialGuardRegression all 4 scenarios verified");
    } finally {
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteTree(work);
    }
  }

  private static void case1FirstEntryAndCharacterSwitch(GameContext ctx, GameHandler handler) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      CharacterDao.Character veteran = requireRole(ctx, 1L);
      Session session = freshSelectedSession(channel, veteran);
      int enterCountBefore = enterCount(ctx, veteran.id());

      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      List<WireFrame> firstFrames = drainFrames(channel);
      require(hasOpcode(firstFrames, OpcodeCatalog.F_JOIN_VILLAGE),
          "first 0x67EE must emit 0xA425 JoinVillage");
      require(session.villageEntry(), "first 0x67EE for veteran must set villageEntry=true");
      require(VILLAGE.equals(session.currentStage()),
          "first 0x67EE must set currentStage=" + VILLAGE);
      int enterCountAfterFirst = enterCount(ctx, veteran.id());
      require(enterCountAfterFirst > enterCountBefore, "first 0x67EE must record village enter");

      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      List<WireFrame> dupFrames = drainFrames(channel);
      require(dupFrames.isEmpty(), "duplicate 0x67EE in village must emit zero frames");
      require(enterCount(ctx, veteran.id()) == enterCountAfterFirst,
          "duplicate 0x67EE in village must not write character_progress");

      SessionSelectionSync.reset(session);
      require(session.currentStage() == null, "reset must clear currentStage");
      require(session.dungeonRunId() == null, "reset must clear dungeonRunId");
      session.selectCharacter(veteran);
      session.playerSerial(Math.toIntExact(veteran.id()));

      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      List<WireFrame> switchFrames = drainFrames(channel);
      require(hasOpcode(switchFrames, OpcodeCatalog.F_JOIN_VILLAGE),
          "first 0x67EE after character switch must emit 0xA425");
      require(session.villageEntry() && VILLAGE.equals(session.currentStage()),
          "first 0x67EE after character switch must restore village state");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void case2NormalDungeonReplayBlocked(GameContext ctx, GameHandler handler)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      CharacterDao.Character veteran = requireRole(ctx, 1L);
      Session session = freshSelectedSession(channel, veteran);
      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      drainFrames(channel);

      dispatch(handler, session, channel, startStagePacket(NORMAL_STAGE, 1, true, false));
      String runId = session.dungeonRunId();
      require(!session.villageEntry(), "0xD20F dungeon entry must set villageEntry=false");
      require(NORMAL_STAGE.equals(session.currentStage()),
          "0xD20F must set currentStage=" + NORMAL_STAGE);
      require(runId != null && !runId.isBlank(), "0xD20F must assign dungeonRunId");

      StageCombatState combat = session.stageRoom().combat();
      session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
      markAliveActor(combat, 9101);
      require(
          session.stageRoom().waves().passage(session, combat, NORMAL_STAGE, SECTOR)
              != StageWaveRuntime.Passage.READY,
          "precondition: uncleared dungeon sector must block passage");

      int enterCountBefore = enterCount(ctx, veteran.id());
      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      List<WireFrame> replayFrames = drainFrames(channel);
      require(replayFrames.isEmpty(), "mid-dungeon 0x67EE replay must emit zero frames");
      require(!session.villageEntry(), "mid-dungeon 0x67EE must not flip villageEntry");
      require(NORMAL_STAGE.equals(session.currentStage()),
          "mid-dungeon 0x67EE must not mutate currentStage");
      require(runId.equals(session.dungeonRunId()),
          "mid-dungeon 0x67EE must not mutate dungeonRunId");
      require(enterCount(ctx, veteran.id()) == enterCountBefore,
          "mid-dungeon 0x67EE must not call recordVillageEnter");
      require(
          session.stageRoom().waves().passage(session, combat, NORMAL_STAGE, SECTOR)
              != StageWaveRuntime.Passage.READY,
          "StageWaveRuntime.passage must remain blocked after 0x67EE replay");

      // Subsequent 0xD20F village entry and daily-capped same-stage re-entry remain rejected.
      StageLifecycleRouter.onStageEnterMid(
          handler, session, startStagePacket(VILLAGE, 1, false, false));
      List<WireFrame> villageReject = drainFrames(channel);
      require(hasOpcode(villageReject, StageLicenseCodec.FAILED),
          "0xD20F to village while in dungeon must still be rejected by DungeonEntry.authorize");

      StageLifecycleRouter.onStageEnterMid(
          handler, session, startStagePacket(NORMAL_STAGE, 1, false, false));
      List<WireFrame> reentryReject = drainFrames(channel);
      require(hasOpcode(reentryReject, StageLicenseCodec.FAILED),
          "0xD20F same-stage re-entry beyond daily limit must be rejected by DungeonEntry.authorize");
      require(runId.equals(session.dungeonRunId()),
          "rejected 0xD20F re-entry must preserve original dungeonRunId");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void case3ChaosTowerReplayBlocked(GameContext ctx, GameHandler handler)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      CharacterDao.Character veteran = requireRole(ctx, 1L);
      Session session = freshSelectedSession(channel, veteran);
      session.villageEntry(false);
      session.currentStage(ChaosTower.ID);
      session.dungeonRunId("tower-run-01");
      installDummyTower(session);
      require(session.stageRoom().combat().hasTower(), "precondition: hasTower must be true");

      int enterCountBefore = enterCount(ctx, veteran.id());
      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      List<WireFrame> frames = drainFrames(channel);
      require(frames.isEmpty(), "ChaosTower 0x67EE replay must emit zero frames");
      require(!session.villageEntry(), "ChaosTower 0x67EE must keep villageEntry=false");
      require(ChaosTower.ID.equals(session.currentStage()),
          "ChaosTower 0x67EE must keep currentStage");
      require("tower-run-01".equals(session.dungeonRunId()),
          "ChaosTower 0x67EE must keep dungeonRunId");
      require(session.stageRoom().combat().hasTower(), "ChaosTower 0x67EE must preserve tower");
      require(enterCount(ctx, veteran.id()) == enterCountBefore,
          "ChaosTower 0x67EE must not call recordVillageEnter");

      // Pure hasTower=true defense even when currentStage and dungeonRunId are null.
      session.currentStage(null);
      session.dungeonRunId(null);
      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      require(drainFrames(channel).isEmpty(), "pure hasTower 0x67EE replay must emit zero frames");
      require(session.currentStage() == null && !session.villageEntry(),
          "pure hasTower guard must not mutate stage or villageEntry");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void case4TutorialStageForcedVillageReplayBlocked(
      GameContext ctx, GameHandler handler) {
    EmbeddedChannel channel = new EmbeddedChannel();
    String previousRoute = System.getProperty("jfzr.entryRoute");
    try {
      System.clearProperty("jfzr.entryRoute");
      CharacterDao.Character rookie = requireRole(ctx, 2L);
      Session session = freshSelectedSession(channel, rookie);

      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      List<WireFrame> firstFrames = drainFrames(channel);
      require(hasOpcode(firstFrames, OpcodeCatalog.F_JOIN_VILLAGE),
          "rookie initial 0x67EE must emit 0xA425 for tutorial");
      require(!session.villageEntry(), "rookie initial 0x67EE must set villageEntry=false");
      require(TUTORIAL_STAGE.equals(session.currentStage()),
          "rookie initial 0x67EE must enter tutorial stage");
      require(session.dungeonRunId() == null, "tutorial initial entry has null dungeonRunId");
      require(!ctx.tutorials().state(rookie.id()).tutorialDone(),
          "precondition: rookie tutorialDone must be false");

      int enterCountBefore = enterCount(ctx, rookie.id());
      System.setProperty("jfzr.entryRoute", "village");
      StageLifecycleRouter.onStageEnter(handler, session, stageEnterPacket());
      List<WireFrame> replayFrames = drainFrames(channel);
      require(replayFrames.isEmpty(),
          "tutorial 0x67EE replay under -Djfzr.entryRoute=village must emit zero frames");
      require(!session.villageEntry(), "tutorial 0x67EE replay must not flip villageEntry");
      require(TUTORIAL_STAGE.equals(session.currentStage()),
          "tutorial 0x67EE replay must not overwrite tutorial currentStage");
      require(session.dungeonRunId() == null, "tutorial 0x67EE replay must keep null dungeonRunId");
      require(enterCount(ctx, rookie.id()) == enterCountBefore,
          "tutorial 0x67EE replay must not call recordVillageEnter");
      require(!ctx.tutorials().state(rookie.id()).tutorialDone(),
          "tutorial 0x67EE replay must not mark tutorialDone=true");
    } finally {
      if (previousRoute == null) {
        System.clearProperty("jfzr.entryRoute");
      } else {
        System.setProperty("jfzr.entryRoute", previousRoute);
      }
      channel.finishAndReleaseAll();
    }
  }

  private static Session freshSelectedSession(EmbeddedChannel channel, CharacterDao.Character role) {
    Session session = new Session("guard-session-" + role.id(), channel, Stage.GAME);
    session.account("guardUser");
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    return session;
  }

  private static CharacterDao.Character requireRole(GameContext ctx, long id) {
    CharacterDao.Character role = ctx.characters().findById(id);
    require(role != null, "seeded character missing: " + id);
    return role;
  }

  private static int enterCount(GameContext ctx, long charId) {
    var progress = ctx.progress().find(charId);
    return progress == null ? 0 : progress.enterCount();
  }

  private static void installDummyTower(Session session) throws Exception {
    var ctor = ChaosTower.class.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    var plan = new ChaosTower.Plan(1, List.of(), Map.of(), null, Map.of());
    ChaosTower tower = (ChaosTower) ctor.newInstance(List.of(), List.of(), 1, plan);
    session.stageRoom().combat().tower(tower);
  }

  @SuppressWarnings("unchecked")
  private static void markAliveActor(StageCombatState combat, int serial) throws Exception {
    Field sectorsField = combat.getClass().getDeclaredField("sectors");
    sectorsField.setAccessible(true);
    Object sectors = sectorsField.get(combat);
    Field aliveField = sectors.getClass().getDeclaredField("alive");
    aliveField.setAccessible(true);
    ((Map<Integer, Boolean>) aliveField.get(sectors)).put(serial, Boolean.TRUE);
  }

  private static void dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    handler.ctx.sessions().claimAccountOwnership(session);
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
    drainFrames(channel);
  }

  private static Packet stageEnterPacket() {
    return new Packet(OpcodeCatalog.OP_STAGE_ENTER, new byte[0]);
  }

  private static Packet startStagePacket(
      String stageId, int difficulty, boolean firstEntry, boolean restart) {
    return new Packet(
        OpcodeCatalog.OP_STAGE_ENTER_MID,
        new PacketWriter()
            .u32(Integer.toUnsignedLong(ItemHash.of(stageId)))
            .u32(difficulty)
            .u8(firstEntry ? 1 : 0)
            .bytes(RoleListBuilder.wstr(""))
            .u8(restart ? 1 : 0)
            .u8(0)
            .u8(0)
            .u8(0)
            .u32(0)
            .u32(0)
            .toByteArray());
  }

  private static boolean hasOpcode(List<WireFrame> frames, int opcode) {
    return frames.stream().anyMatch(frame -> frame.opcode() == opcode);
  }

  private static List<WireFrame> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<WireFrame> out = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      ByteBuf buf = (ByteBuf) msg;
      try {
        byte[] raw = new byte[buf.readableBytes()];
        buf.readBytes(raw);
        require(raw.length >= 6, "frame too short: " + raw.length);
        int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
        out.add(new WireFrame(opcode, Arrays.copyOfRange(raw, 6, raw.length)));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static void writeMinimalResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/" + NORMAL_STAGE + ".xml"), stageXml());
    Files.writeString(dbDir.resolve("Stage/StageDifficultySettings.xml"), difficultyXml());
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
            + NORMAL_STAGE
            + ".xml\"/></StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/>"
            + "</item></Npc></allm>");
    Path formulaSrc = Path.of("resource-minimal/Common/Script/Formula");
    if (Files.isDirectory(formulaSrc)) {
      Path formulaDst = resources.resolve("Common/Script/Formula");
      Files.createDirectories(formulaDst);
      try (var files = Files.list(formulaSrc)) {
        for (Path src : files.toList()) {
          if (Files.isRegularFile(src)) {
            Files.copy(src, formulaDst.resolve(src.getFileName()));
          }
        }
      }
    }
  }

  private static String difficultyXml() {
    return "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
        + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
        + "</StatusIncreaseRate></item></StageDifficultySettings></allm>";
  }

  private static String stageXml() {
    return "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
        + "<Id value=\"" + NORMAL_STAGE + "\"/><StageType value=\"Normal\"/>"
        + "<StartingSectorId value=\"" + SECTOR + "\"/><StartingPosition value=\"(0,0)\"/>"
        + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
        + "<Id value=\"" + SECTOR + "\"/><SectorPath value=\"/Test/S1\"/>"
        + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
        + "<PopInfos><item type=\"Apple::Sdb::SectorInfo::PopInfo\">"
        + "<NpcId value=\"TestMob\"/><Position value=\"(10,0)\"/><Direction value=\"(0,0,1)\"/>"
        + "</item></PopInfos></item></Sectors></item></Stage></allm>";
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement s = conn.createStatement()) {
      seedSchema(s);
      seedRows(s);
    }
  }

  private static void seedSchema(Statement s) throws Exception {
    s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
    for (String col : List.of(
        "revive_stone INTEGER NOT NULL DEFAULT 0",
        "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
        "revive_daily_date TEXT",
        "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
        "daily_time TEXT")) {
      s.execute("ALTER TABLE game_character ADD COLUMN " + col);
    }
    s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
    s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, kind))");
    s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, sector_id, kind))");
    s.execute("CREATE TABLE IF NOT EXISTS protocol_frame_sequence(name TEXT, ordinal INTEGER, frame_index INTEGER, PRIMARY KEY(name, ordinal))");
    s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultStage TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))");
    s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
    s.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER, tutorial_id TEXT, PRIMARY KEY(character_id, tutorial_id))");
    s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
    s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
    s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedRows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','" + VILLAGE + "'),('stage_license.level_unlock','false')");
    s.execute("INSERT OR IGNORE INTO protocol_frame_sequence VALUES('village.data',0,345)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + VILLAGE + "','VILLAGE','" + SECTOR + "','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'" + NORMAL_STAGE + "','STAGE','" + SECTOR + "','(0,0)','(0,0,4,4)','100','200','1','false','false','1','1','false','(1,70)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'" + TUTORIAL_STAGE + "','STAGE','" + SECTOR + "','(0,0)','(0,0,4,4)','0','0','1','false','false','0','1','false','(1,70)','','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','" + SECTOR + "','(1,0,2)','/Test/V1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','" + SECTOR + "','(0,0,0)','/Test/S1','true')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','3','0','" + SECTOR + "','(0,0,0)','/Test/T1','true')");
    s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','2','Apple::Sdb::Sector','0','TestMob','(10,0)','(0,0,1)','','NPC','')");
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','" + TUTORIAL_STAGE + "')");
    s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
    s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + NORMAL_STAGE + "','NORMAL')");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'guardUser','x',0,0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'VeteranHero',1,10,0,100),(2,1,1,'RookieHero',1,1,0,0)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,enter_count,tutorial_done,tutorial_stage,current_village) VALUES(1,0,1,'" + TUTORIAL_STAGE + "','" + VILLAGE + "'),(2,0,0,'" + TUTORIAL_STAGE + "','" + VILLAGE + "')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + NORMAL_STAGE + "','NORMAL',1,0,'TEST')");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
