// 【模块职责】回归验证主城加载握手顺序（0xFE97→0x9033/0x8D5C）、回城防重放与 enter_count 幂等落库。
// 【上游入口与下游输出】隔离临时 SQLite + EmbeddedChannel + 真实 GameHandler / StageLoadRouter / TownServiceRouter / TownTravelSync / SceneTransitionGate。
// 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；乱序加载不得关闭 LoadingGate，主城稳态与加载期 0x943F 均不得重发 0x2B67 或递增 enter_count。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改主城加载握手或回城门禁后须全量重跑本测试与 ZenithDispatchRegression。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownTravelSync;
import org.jfzr.gateway.SceneTransitionGate;
import org.jfzr.gateway.SceneTransitionGate.DenyReason;
import org.jfzr.gateway.SceneTransitionGate.SceneEpochToken;
import org.jfzr.gateway.SceneTransitionGate.ScenePhase;
import org.jfzr.gateway.SceneTransitionGate.ScenePolicy;
import org.jfzr.gateway.SceneTransitionGate.TransitionDecision;
import org.jfzr.handler.OpcodeCatalog;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.VillageReturnCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class VillageLoadHandshakeAndReturnGuardRegression {
  private static final String VILLAGE_A = "Ep01Village01";
  private static final String VILLAGE_B = "Ep02Village01";
  private static final String DUNGEON_STAGE = "Ep01Stage02";
  private static final String SECTOR = "Sector01";

  private VillageLoadHandshakeAndReturnGuardRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("village-handshake-return-guard-");
    Path dbPath = workDir.resolve("fixture.sqlite");
    Path resourceDir = resolveResourceDir();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resourceDir.toString());
    System.setProperty("jfzr.resourceRoot", resourceDir.toString());
    System.setProperty("jfzr.entryRoute", "village");
    System.setProperty("jfzr.frame.mode", "framed");
    System.setProperty("jfzr.keepalive.enabled", "false");

    ServerConfig config = ServerConfig.load();
    try (GameContext ctx = openFixtureContext(config)) {
      GameHandler handler = new GameHandler(ctx);
      try {
        verifyOutOfOrderVillageLoadRejectedThenAccepted(ctx, handler);
        verifyInitialVillageEntryHandshake(ctx, handler);
        verifyTownTravelHandshake(ctx, handler);
        verifyReturnVillageReplayAndEnterCountIdempotency(ctx, handler);
        verifyDungeonLoadingBlocksReturnVillage(ctx, handler);
      } finally {
        P12WaveRouter.shutdownBatchEngine(ctx.database());
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
    System.out.println("PASS: VillageLoadHandshakeAndReturnGuardRegression");
  }

  private static void verifyOutOfOrderVillageLoadRejectedThenAccepted(
      GameContext ctx, GameHandler handler) throws Exception {
    CharacterDao.Character role = createCharacter(ctx, "ooo_acc", "OooHero");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "ooo-session", role);
      session.villageEntry(true);
      session.villageASent(false);
      session.villageCSent(false);
      session.currentStage(VILLAGE_A);
      session.combatSector(SECTOR);
      check(session.gate().open("village-entry-ooo"), "precondition: LoadingGate open");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_ACTORS_LOADED, new byte[0]));
      List<Packet> after9033 = drain(channel);
      check(session.gate().isOpen(), "out-of-order 0x9033 must keep LoadingGate open");
      check(!session.villageCSent(), "out-of-order 0x9033 must not set villageCSent");
      check(
          !hasOpcode(after9033, OpcodeCatalog.F_VILLAGE_LOAD_END),
          "out-of-order 0x9033 must not emit 0x305A VillageLoadEnd");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REPORT, new byte[0]));
      List<Packet> after8D5C = drain(channel);
      check(session.gate().isOpen(), "out-of-order 0x8D5C must keep LoadingGate open");
      check(!session.villageCSent(), "out-of-order 0x8D5C must not set villageCSent");
      check(
          !hasOpcode(after8D5C, OpcodeCatalog.F_VILLAGE_LOAD_END),
          "out-of-order 0x8D5C must not emit 0x305A VillageLoadEnd");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      drain(channel);
      check(session.villageASent(), "0xFE97 must mark villageASent=true");
      check(!session.gate().isOpen(), "0xFE97 closes LoadingGate");
      check(!session.villageCSent(), "0xFE97 alone must not set villageCSent");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_ACTORS_LOADED, new byte[0]));
      List<Packet> tailPackets = drain(channel);
      check(session.villageCSent(), "ordered 0x9033 after 0xFE97 must set villageCSent=true");
      check(!session.gate().isOpen(), "LoadingGate remains closed after tail");
      check(
          hasOpcode(tailPackets, OpcodeCatalog.F_VILLAGE_LOAD_END),
          "ordered 0x9033 after 0xFE97 must emit 0x305A VillageLoadEnd");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyInitialVillageEntryHandshake(GameContext ctx, GameHandler handler)
      throws Exception {
    CharacterDao.Character role = createCharacter(ctx, "init_acc", "InitHero");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "init-village-session", role);
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_ENTER, new byte[0]));
      List<Packet> enterPackets = drain(channel);
      check(hasOpcode(enterPackets, OpcodeCatalog.F_JOIN_VILLAGE), "0x67EE emits 0xA425 JoinVillage");
      check(
          session.villageEntry() && !session.villageASent() && !session.villageCSent(),
          "0x67EE initializes villageEntry=true, villageASent=false, villageCSent=false");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      drain(channel);
      check(session.villageASent(), "initial entry 0xFE97 sets villageASent=true");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_ACTORS_LOADED, new byte[0]));
      List<Packet> tail = drain(channel);
      check(session.villageCSent(), "initial entry 0x9033 sets villageCSent=true");
      check(!session.gate().isOpen(), "initial entry closes LoadingGate");
      check(hasOpcode(tail, OpcodeCatalog.F_VILLAGE_LOAD_END), "initial entry emits 0x305A");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyTownTravelHandshake(GameContext ctx, GameHandler handler)
      throws Exception {
    CharacterDao.Character role = createCharacter(ctx, "travel_acc", "TravelHero");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "town-travel-session", role);
      session.villageEntry(true);
      session.villageASent(true);
      session.villageCSent(true);
      session.identityFrameSent(true);
      session.currentStage(VILLAGE_A);
      session.combatSector(SECTOR);

      byte[] travelBody = new PacketWriter().bytes(RoleListBuilder.wstr(VILLAGE_B)).toByteArray();
      boolean handled =
          TownTravelSync.onPacket(
              ctx, session, new Packet(OpcodeCatalog.OP_TOWN_TRAVEL_E760, travelBody));
      check(handled, "TownTravelSync handles 0xE760");
      drain(channel);
      check(
          session.villageEntry()
              && VILLAGE_B.equals(session.currentStage())
              && !session.villageASent()
              && !session.villageCSent(),
          "TownTravelSync resets villageASent/villageCSent for destination village");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      drain(channel);
      check(session.villageASent(), "town travel 0xFE97 sets villageASent=true");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_ACTORS_LOADED, new byte[0]));
      List<Packet> tail = drain(channel);
      check(session.villageCSent(), "town travel 0x9033 sets villageCSent=true");
      check(!session.gate().isOpen(), "town travel closes LoadingGate");
      check(hasOpcode(tail, OpcodeCatalog.F_VILLAGE_LOAD_END), "town travel emits 0x305A");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyReturnVillageReplayAndEnterCountIdempotency(
      GameContext ctx, GameHandler handler) throws Exception {
    CharacterDao.Character role = createCharacter(ctx, "replay_acc", "ReplayHero");
    int baselineEnterCount = enterCountOf(ctx, role.id());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "return-replay-session", role);
      session.villageEntry(false);
      session.currentStage(DUNGEON_STAGE);
      session.combatSector(SECTOR);
      session.dungeonRunId("run-replay-1");

      // 1st 0x943F from dungeon steady state: must succeed and increment enter_count by 1.
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      List<Packet> firstReply = drain(channel);
      check(
          hasOpcode(firstReply, VillageReturnCodec.RESULT),
          "1st 0x943F from dungeon steady state must emit 0x2B67");
      check(session.villageEntry(), "1st 0x943F transitions session to villageEntry=true");
      check(session.gate().isOpen(), "1st 0x943F opens LoadingGate");
      check(
          enterCountOf(ctx, role.id()) == baselineEnterCount + 1,
          "1st 0x943F must increment enter_count exactly once");

      // 2nd & 3rd 0x943F during return loading: rejected at both handler and direct router layers.
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      TownServiceRouter.onReturnVillage(
          handler, session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      List<Packet> loadingReplays = drain(channel);
      check(
          !hasOpcode(loadingReplays, VillageReturnCodec.RESULT),
          "2nd/3rd 0x943F during return loading must not emit 0x2B67");
      check(
          enterCountOf(ctx, role.id()) == baselineEnterCount + 1,
          "2nd/3rd 0x943F during return loading must not increment enter_count");

      // Complete village handshake (0xFE97 -> 0x8D5C) to reach village steady state.
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REQUEST, new byte[0]));
      drain(channel);
      check(session.villageASent(), "return-village 0xFE97 sets villageASent=true");
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_STAGE_LOAD_REPORT, new byte[0]));
      List<Packet> tail = drain(channel);
      check(session.villageCSent(), "return-village 0x8D5C sets villageCSent=true");
      check(!session.gate().isOpen(), "return-village closes LoadingGate");
      check(hasOpcode(tail, OpcodeCatalog.F_VILLAGE_LOAD_END), "return-village emits 0x305A");

      // Village steady-state replay of 0x943F: rejected by both GameHandler and TownServiceRouter.
      long sceneBlockedBefore = handler.sceneBlockedHits();
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      check(
          handler.sceneBlockedHits() == sceneBlockedBefore + 1L,
          "village steady-state 0x943F must be blocked by DUNGEON_ONLY scene policy");
      TownServiceRouter.onReturnVillage(
          handler, session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      List<Packet> steadyReplays = drain(channel);
      check(
          !hasOpcode(steadyReplays, VillageReturnCodec.RESULT),
          "village steady-state 0x943F must not emit 0x2B67");
      check(!session.gate().isOpen(), "village steady-state 0x943F must not reopen LoadingGate");
      check(
          session.villageASent() && session.villageCSent(),
          "village steady-state 0x943F must not reset villageASent/villageCSent");
      check(
          enterCountOf(ctx, role.id()) == baselineEnterCount + 1,
          "village steady-state 0x943F must not increment enter_count");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDungeonLoadingBlocksReturnVillage(
      GameContext ctx, GameHandler handler) throws Exception {
    check(
        !OpcodeCatalog.isAllowedDuringLoading(OpcodeCatalog.OP_RETURN_VILLAGE),
        "OpcodeCatalog must disallow OP_RETURN_VILLAGE during loading");
    check(
        OpcodeCatalog.scenePolicyFor(OpcodeCatalog.OP_RETURN_VILLAGE, "stage.return")
            == OpcodeCatalog.ScenePolicy.DUNGEON_ONLY,
        "OpcodeCatalog must enforce DUNGEON_ONLY for OP_RETURN_VILLAGE");
    check(
        !SceneTransitionGate.isLoadingAllowedOpcode(OpcodeCatalog.OP_RETURN_VILLAGE),
        "SceneTransitionGate must disallow OP_RETURN_VILLAGE during loading");

    CharacterDao.Character role = createCharacter(ctx, "dload_acc", "DLoadHero");
    int baselineEnterCount = enterCountOf(ctx, role.id());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newSession(ctx, channel, "dungeon-loading-session", role);
      session.villageEntry(false);
      session.currentStage(DUNGEON_STAGE);
      session.combatSector(SECTOR);
      session.dungeonRunId("run-loading-1");
      check(session.gate().open("dungeon-enter-load"), "precondition: dungeon LoadingGate open");

      SceneTransitionGate transitionGate = new SceneTransitionGate();
      SceneEpochToken token = transitionGate.snapshotToken(session);
      TransitionDecision decision =
          transitionGate.validateInFlight(
              session, token.epoch(), ScenePolicy.forOpcode(OpcodeCatalog.OP_RETURN_VILLAGE, true));
      check(
          !decision.allowed() && decision.reason() == DenyReason.TRANSITION_IN_PROGRESS,
          "SceneTransitionGate must deny 0x943F while dungeon LoadingGate is open");

      long blockedBefore = handler.loadingGateBlockedHits();
      handler.onPacket(session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      check(
          handler.loadingGateBlockedHits() == blockedBefore + 1L,
          "GameHandler must block 0x943F while dungeon LoadingGate is open");

      TownServiceRouter.onReturnVillage(
          handler, session, new Packet(OpcodeCatalog.OP_RETURN_VILLAGE, new byte[0]));
      List<Packet> outbound = drain(channel);
      check(outbound.isEmpty(), "dungeon-loading 0x943F must emit 0 frames");
      check(!session.villageEntry(), "dungeon-loading 0x943F must keep villageEntry=false");
      check(session.gate().isOpen(), "dungeon-loading 0x943F must keep LoadingGate open");
      check(
          enterCountOf(ctx, role.id()) == baselineEnterCount,
          "dungeon-loading 0x943F must not increment enter_count");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static CharacterDao.Character createCharacter(
      GameContext ctx, String login, String name) throws Exception {
    var account = ctx.accounts().findOrCreate(login, "");
    CharacterDao.Character role = ctx.characters().create(account.id(), 0, name, 1);
    check(role != null && role.id() > 0, "fixture character created");
    ctx.progress().upsert(role.id(), VILLAGE_A, DUNGEON_STAGE, true);
    try (Connection conn = ctx.database().open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "INSERT OR IGNORE INTO character_stage_license"
              + "(character_id, stage_id, difficulty, oid, license_type, source)"
              + " VALUES(" + role.id() + ", '" + VILLAGE_A + "', 'NORMAL', 1, 0, 'TEST'),"
              + " (" + role.id() + ", '" + VILLAGE_B + "', 'NORMAL', 2, 0, 'TEST')");
    }
    return role;
  }

  private static Session newSession(
      GameContext ctx, EmbeddedChannel channel, String id, CharacterDao.Character role) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("fixture-" + role.id());
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static int enterCountOf(GameContext ctx, long characterId) {
    CharacterProgressDao.Progress progress = ctx.progress().find(characterId);
    return progress == null ? 0 : progress.enterCount();
  }

  private static Path resolveResourceDir() {
    Path local = Path.of("resource-minimal").toAbsolutePath();
    if (Files.isDirectory(local)) {
      return local;
    }
    return Path.of("../resource-minimal").toAbsolutePath();
  }

  private static GameContext openFixtureContext(ServerConfig config) throws Exception {
    Database db = new Database(config.databasePath(), config.soloBalance());
    try {
      db.applySchema();
      seedMinimalTables(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception ex) {
      db.close();
      throw ex;
    }
  }

  private static void seedMinimalTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultStage TEXT,"
              + " DefaultQuest TEXT, Scale TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO ClassInfo(row_id, Id, ClassType, DefaultStage, DefaultQuest, Scale)"
              + " VALUES(1, 'WARRIOR', '1', '" + DUNGEON_STAGE + "', '', '(1.0,1.0,1.0)')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT,"
              + " StartingPosition TEXT, StartingRectangle TEXT,"
              + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
              + " EnterLevelRange TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id, Id, StageType, StartingSectorId,"
              + " StartingPosition, StartingRectangle, MinimumLevelToGetLicense,"
              + " OpenAllDifficultiesByLevelUp, EnterLevelRange)"
              + " VALUES(1, '" + VILLAGE_A + "', 'VILLAGE', '" + SECTOR + "', '(0,0)', '(0,0,8,8)', '1', 'false', '(1,70)')");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id, Id, StageType, StartingSectorId,"
              + " StartingPosition, StartingRectangle, MinimumLevelToGetLicense,"
              + " OpenAllDifficultiesByLevelUp, EnterLevelRange)"
              + " VALUES(2, '" + VILLAGE_B + "', 'VILLAGE', '" + SECTOR + "', '(0,0)', '(0,0,8,8)', '1', 'false', '(1,70)')");
      sql.execute(
          "INSERT OR REPLACE INTO StageInfo(row_id, Id, StageType, StartingSectorId,"
              + " StartingPosition, StartingRectangle, MinimumLevelToGetLicense,"
              + " OpenAllDifficultiesByLevelUp, EnterLevelRange)"
              + " VALUES(3, '" + DUNGEON_STAGE + "', 'STAGE', '" + SECTOR + "', '(0,0)', '(0,0,4,4)', '1', 'false', '(1,70)')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state("
              + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, tutorial_id))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS Sector("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT,"
              + " Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO Sector VALUES(1, 'StageInfo', '1', '0', '" + SECTOR + "', '(0,0,0)', 'v1', 'false')");
      sql.execute(
          "INSERT OR REPLACE INTO Sector VALUES(2, 'StageInfo', '2', '0', '" + SECTOR + "', '(0,0,0)', 'v2', 'false')");
      sql.execute(
          "INSERT OR REPLACE INTO Sector VALUES(3, 'StageInfo', '3', '0', '" + SECTOR + "', '(0,0,0)', 's1', 'false')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS FixedNpc("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT,"
              + " Id TEXT, Position TEXT, Direction TEXT, Scale TEXT, NpcId TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS FixedNpcByQuest("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT,"
              + " Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, AcceptNpc TEXT, CompleteNpc TEXT,"
              + " StageIds TEXT, src_file TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY, category TEXT, StageIds TEXT, definition_xml TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
      sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL', 1, 'test')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT,"
              + " PRIMARY KEY(stage_id, difficulty))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS stage_default_license("
              + "class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward("
              + "stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_license("
              + "character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER,"
              + " license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest("
              + "character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0,"
              + " notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_history("
              + "character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER,"
              + " archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title("
              + "character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER, status_key TEXT, value INTEGER)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
              + "character_id INTEGER, equip_part TEXT)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO role_protocol_scene_rule(key, value) VALUES"
              + "('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),"
              + "('object_type','1'),('collision_group','1'),('team','PLAYER'),"
              + "('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0,"
              + " PRIMARY KEY(character_id, slot))");
      sql.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      sql.execute(
          "INSERT OR REPLACE INTO gameplay_setting(key, value)"
              + " VALUES('default_village', '" + VILLAGE_A + "')");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_stage_clear("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
              + " difficulty TEXT NOT NULL, next_difficulty TEXT,"
              + " PRIMARY KEY(character_id, run_id))");
      sql.execute(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL,"
              + " origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL,"
              + " entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      try {
        sql.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      } catch (Exception ignored) {
        // column already exists
      }
    }
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    return packets.stream().anyMatch(packet -> packet.opcode() == opcode);
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    List<Packet> result = new ArrayList<>();
    channel.runPendingTasks();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        check(data.readUnsignedShortLE() == FrameCodec.HASH_NETSTREAM, "native frame signature");
        int opcode = data.readUnsignedShortLE();
        check(length == data.readableBytes() + FrameCodec.HEADER_LEN, "native frame length");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
