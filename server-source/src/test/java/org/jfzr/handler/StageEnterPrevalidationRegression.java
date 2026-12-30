// 【模块职责】验证随机扇区进图与跨图传送前置拦截、未选角 26606 早退及单资源并发边界。
// 【上游入口与下游输出】在隔离临时 SQLite 上调用真实 DungeonEntry、StageLifecycleRouter 与 CrossStageTransfer。
// 【线程模型与不变量】主线程与受控并发线程仅操作隔离库和 EmbeddedChannel，不触及正式账号库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留 1293 拒包、零落库、零改态及 StageBusinessFrames.start 负控断言。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageEnterPrevalidationRegression {
  private static final String VILLAGE = "TestVillage01";
  private static final String NORMAL_STAGE = "TestNormalStage01";
  private static final String RANDOM_STAGE = "TestRandomStage01";
  private static final String SECTOR = "Sector01";

  private record WireFrame(int opcode, byte[] body) {}

  private StageEnterPrevalidationRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("stage-preval-");
    Path dbFile = work.resolve("preval.sqlite");
    Path resDir = Files.createDirectories(work.resolve("resources"));
    seedChaosTowerResources(resDir);
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", resDir.toString());
    System.setProperty("jfzr.log.dir", work.resolve("logs").toString());
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedStaticTables(db, true);
      try (GameContext ctx = constructContext(config, db)) {
        GameHandler handler = new GameHandler(ctx);
        var role = createCharacter(ctx, "preval_user", "PrevalHero");
        case1RandomSector0xD20F(ctx, handler, role, "sql");
        case5ChaosTowerExemption(ctx, role, "sql");
        ctx.preloadStages();
        case1RandomSector0xD20F(ctx, handler, role, "index");
        case5ChaosTowerExemption(ctx, role, "index");
        case2CrossStageRandomSector(ctx, handler, role);
        case3UnselectedCharacterEarlyReturn(handler);
        case4ConcurrentSingleResourceBoundary(ctx, role);
        case6SqlFailureFailClosedAndCrossStage(work, resDir);
        case7NormalCrossStageLinkAllowed(ctx, handler, role);
        System.out.println("STAGE_ENTER_PREVALIDATION_OK cases=7 sql=2 index=2");
      }
    } finally {
      deleteTree(work);
    }
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void seedStaticTables(Database db, boolean includeRandomCol) throws Exception {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT)");
      stmt.execute("INSERT INTO ClassInfo VALUES(1, '1', 'Warrior')");
      if (includeRandomCol) {
        stmt.execute(
            "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, RandomSector_Enable TEXT,"
                + " IsStageLevelByPlayer TEXT, Level TEXT, StageType TEXT, MaxDailyPlayCount TEXT,"
                + " MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT,"
                + " OpenAllDifficultiesByLevelUp TEXT)");
        stmt.execute(
            "INSERT INTO StageInfo VALUES"
                + " (1,'" + VILLAGE + "','false','false','1','VILLAGE','0','1','(1,70)','true'),"
                + " (2,'" + NORMAL_STAGE + "','false','false','5','STAGE','0','1','(1,70)','true'),"
                + " (3,'" + RANDOM_STAGE + "','true','false','5','STAGE','0','1','(1,70)','true'),"
                + " (4,'" + ChaosTower.ID + "','true','false','5','STAGE','0','1','(1,70)','true')");
      } else {
        stmt.execute(
            "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
                + " IsStageLevelByPlayer TEXT, Level TEXT, StageType TEXT, MaxDailyPlayCount TEXT,"
                + " MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT,"
                + " OpenAllDifficultiesByLevelUp TEXT)");
        stmt.execute(
            "INSERT INTO StageInfo VALUES"
                + " (1,'" + VILLAGE + "','false','1','VILLAGE','0','1','(1,70)','true'),"
                + " (2,'" + NORMAL_STAGE + "','false','5','STAGE','0','1','(1,70)','true'),"
                + " (3,'" + RANDOM_STAGE + "','false','5','STAGE','0','1','(1,70)','true')");
      }
      stmt.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_row_id TEXT,"
              + " _parent_table TEXT, _ordinal TEXT, SectorPath TEXT, StartSector TEXT,"
              + " IsBossSector TEXT)");
      stmt.execute(
          "INSERT INTO Sector VALUES"
              + " (10,'" + SECTOR + "','1','StageInfo','0','scene/v1.map','true','false'),"
              + " (20,'" + SECTOR + "','2','StageInfo','0','scene/n1.map','true','true'),"
              + " (30,'" + SECTOR + "','3','StageInfo','0','scene/r1.map','true','true')");
      stmt.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_row_id TEXT,"
              + " _parent_table TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT,"
              + " Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
      stmt.execute(
          "INSERT INTO PopInfo VALUES"
              + " (100,'20','Sector','Apple::Sdb::Sector','0','TestMob01','(0,0,0)','(0,0,1)','0','1'),"
              + " (101,'30','Sector','Apple::Sdb::Sector','0','TestMob02','(0,0,0)','(0,0,1)','0','1')");
      stmt.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY,"
          + " wire_value INTEGER UNIQUE)");
      stmt.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)");
      stmt.execute("INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('HARD', 2)");
      stmt.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT,"
          + " PRIMARY KEY(stage_id, difficulty))");
      stmt.execute(
          "INSERT OR IGNORE INTO stage_difficulty_rule(stage_id, difficulty) VALUES"
              + " ('" + VILLAGE + "','NORMAL'),"
              + " ('" + NORMAL_STAGE + "','NORMAL'),"
              + " ('" + RANDOM_STAGE + "','NORMAL'),"
              + " ('" + ChaosTower.ID + "','NORMAL'),"
              + " ('" + ChaosTower.ID + "','HARD')");
      stmt.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      stmt.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('stage_license.level_unlock','true')");
      stmt.execute("CREATE TABLE IF NOT EXISTS stage_default_license(stage_id TEXT, difficulty TEXT,"
          + " source TEXT, class_code TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT,"
          + " difficulty TEXT, quest_id TEXT, event TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER,"
          + " stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type INTEGER,"
          + " source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
      stmt.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(character_id INTEGER,"
          + " stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT,"
          + " origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
      stmt.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      stmt.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      stmt.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
          + " business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0,"
          + " membership_spent INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static CharacterDao.Character createCharacter(
      GameContext ctx, String login, String name) {
    ctx.accounts().findOrCreate(login, "");
    var role = ctx.characters().create(login, 0, name, 1, 10, null, null);
    require(role != null && role.id() > 0, "character creation failed");
    return role;
  }

  private static void case1RandomSector0xD20F(
      GameContext ctx, GameHandler handler, CharacterDao.Character role, String mode)
      throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = boundSession(channel, role, VILLAGE, true, "orig-run-1");
      Packet req = new Packet(OpcodeCatalog.OP_STAGE_ENTER_MID, buildStartStageBody(RANDOM_STAGE, 1));
      StageLifecycleRouter.onStageEnterMid(handler, session, req);
      List<WireFrame> frames = drainFrames(channel);
      require(frames.size() == 1, mode + ": expected exactly 1 rejection packet, got " + frames.size());
      WireFrame reject = frames.get(0);
      require(reject.opcode() == StageLicenseCodec.FAILED, mode + ": expected opcode 1293");
      require(readLastU32(reject.body()) == StageLicenseCodec.BLOCK_STAGE,
          mode + ": expected BLOCK_STAGE flag 15");
      require(frames.stream().noneMatch(f -> f.opcode() == StageLicenseCodec.START),
          mode + ": must not emit 36249");
      require(countRows(ctx, "character_dungeon_entry") == 0,
          mode + ": character_dungeon_entry must remain 0");
      require(VILLAGE.equals(session.currentStage()), mode + ": currentStage mutated");
      require(session.villageEntry(), mode + ": villageEntry mutated");
      require("orig-run-1".equals(session.dungeonRunId()), mode + ": dungeonRunId mutated");
      verifyDirectFrameCheckRouteStillThrows(ctx, channel, role);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDirectFrameCheckRouteStillThrows(
      GameContext ctx, EmbeddedChannel channel, CharacterDao.Character role) {
    Session direct = boundSession(channel, role, RANDOM_STAGE, false, "direct-check");
    direct.combatSector(SECTOR);
    StageBusinessFrames frames = new StageBusinessFrames(ctx);
    boolean threw = false;
    try {
      frames.start(direct);
    } catch (IllegalStateException expected) {
      threw = expected.getMessage() != null && expected.getMessage().contains("persisted route plan");
    }
    require(threw, "StageBusinessFrames.start must still throw IllegalStateException for random-sector");
  }

  private static void case2CrossStageRandomSector(
      GameContext ctx, GameHandler handler, CharacterDao.Character role) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = boundSession(channel, role, NORMAL_STAGE, false, "warp-orig-run");
      session.combatSector(SECTOR);
      var dest = new StageInfoDao.Destination(RANDOM_STAGE, SECTOR, "Warp01");
      CrossStageTransfer.useCrossStageLink(handler, session, NORMAL_STAGE, SECTOR, "Gate01", dest);
      List<WireFrame> frames = drainFrames(channel);
      require(frames.stream().noneMatch(f -> f.opcode() == StageLicenseCodec.START),
          "cross-stage random-sector must not emit 36249");
      require(frames.isEmpty(), "cross-stage random-sector must not emit packets");
      require(countRows(ctx, "character_warp_transition") == 0,
          "character_warp_transition must remain 0");
      require(countRows(ctx, "character_dungeon_entry") == 0,
          "character_dungeon_entry must remain 0");
      require(NORMAL_STAGE.equals(session.currentStage()), "cross-stage mutated currentStage");
      require(!session.villageEntry(), "cross-stage mutated villageEntry");
      require("warp-orig-run".equals(session.dungeonRunId()), "cross-stage mutated dungeonRunId");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void case3UnselectedCharacterEarlyReturn(GameHandler handler) {
    var channel = new EmbeddedChannel();
    try {
      Session session = new Session("unselected-session", channel, Stage.GAME);
      session.characterId(-1);
      session.villageEntry(false);
      session.currentStage("SentinelStage");
      session.entrySector("SentinelSector");
      session.enter151Pending(false);
      StageLifecycleRouter.onStageEnter(
          handler, session, new Packet(OpcodeCatalog.OP_STAGE_ENTER, new byte[8]));
      List<WireFrame> frames = drainFrames(channel);
      require(frames.isEmpty(), "unselected character must receive zero outbound frames");
      require(!session.villageEntry(), "villageEntry was mutated on null character");
      require("SentinelStage".equals(session.currentStage()),
          "currentStage was mutated on null character");
      require("SentinelSector".equals(session.entrySector()),
          "entrySector was mutated on null character");
      require(!session.enter151Pending(), "enter151Pending was mutated on null character");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void case4ConcurrentSingleResourceBoundary(
      GameContext ctx, CharacterDao.Character role) throws Exception {
    AtomicInteger resourceRemaining = new AtomicInteger(1);
    AtomicInteger randomAdmitted = new AtomicInteger();
    AtomicInteger normalSuccess = new AtomicInteger();
    AtomicInteger normalDeniedByResource = new AtomicInteger();
    int totalTasks = 8;
    var ready = new CountDownLatch(totalTasks);
    var go = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(totalTasks);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < totalTasks; i++) {
        boolean randomTarget = (i % 2 == 0);
        String stageId = randomTarget ? RANDOM_STAGE : NORMAL_STAGE;
        futures.add(pool.submit(() -> {
          var ch = new EmbeddedChannel();
          try {
            Session s = boundSession(ch, role, VILLAGE, true, "conc-run-" + stageId);
            StartStagePacket.Result req =
                new StartStagePacket.Result(ItemHash.of(stageId), true, "", 1, false, false, true, false, 0, 0);
            ready.countDown();
            require(go.await(5, TimeUnit.SECONDS), "concurrent start latch timeout");
            DungeonEntry.authorize(ctx, s, req, accepted -> {
              if (randomTarget) {
                randomAdmitted.incrementAndGet();
              }
              if (resourceRemaining.getAndUpdate(v -> v > 0 ? v - 1 : v) > 0) {
                normalSuccess.incrementAndGet();
                s.currentStage(accepted.stage().id());
                s.villageEntry(false);
              } else {
                normalDeniedByResource.incrementAndGet();
              }
            });
            if (randomTarget) {
              require(VILLAGE.equals(s.currentStage()) && s.villageEntry(),
                  "random concurrent request mutated session");
            }
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
          } finally {
            ch.finishAndReleaseAll();
          }
        }));
      }
      require(ready.await(5, TimeUnit.SECONDS), "workers did not become ready");
      go.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    require(randomAdmitted.get() == 0, "random-sector requests must never reach accepted callback");
    require(normalSuccess.get() == 1, "expected exactly 1 normal entry to consume single resource");
    require(normalDeniedByResource.get() == 3, "expected 3 remaining normal requests denied");
    require(resourceRemaining.get() == 0, "single resource must end at 0");
  }

  private static void seedChaosTowerResources(Path resDir) throws Exception {
    Path formulaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Path stageDir = Files.createDirectories(resDir.resolve("Common/Database/Stage"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<Root/>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<Root/>");
    StringBuilder floors = new StringBuilder();
    for (int f = 1; f <= 20; f++) {
      floors.append("<item><key value=\"").append(f)
          .append("\"/><value><NpcStatusBonus>"
              + "<item><key value=\"AttackPower\"/><value value=\"1\"/></item>"
              + "<item><key value=\"MaxHp\"/><value value=\"1\"/></item>"
              + "</NpcStatusBonus><RewardId value=\"R1\"/></value></item>");
    }
    String xml = "<Root><ChaosTowerInfo>"
        + "<StageId value=\"" + ChaosTower.ID + "\"/>"
        + "<Enable value=\"true\"/><NpcLevel value=\"60\"/>"
        + "<CandidateStageInfos><item><key value=\"" + NORMAL_STAGE
        + "\"/><value value=\"" + SECTOR + "\"/></item></CandidateStageInfos>"
        + "<FloorInfos><item><key value=\"1\"/><value>" + floors + "</value></item></FloorInfos>"
        + "<RewardTable><item><key value=\"R1\"/><value>"
        + "<item><key value=\"Gold\"/><value value=\"1\"/></item></value></item></RewardTable>"
        + "<SelectBuffListOnFloor/><BuffTable/></ChaosTowerInfo></Root>";
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), xml);
  }

  private static void case5ChaosTowerExemption(
      GameContext ctx, CharacterDao.Character role, String mode) {
    var channel = new EmbeddedChannel();
    try {
      Session session = boundSession(channel, role, VILLAGE, true, "tower-run-" + mode);
      StartStagePacket.Result req = new StartStagePacket.Result(
          ItemHash.of(ChaosTower.ID), true, "", 1, false, false, true, false, 0, 0);
      AtomicBoolean admitted = new AtomicBoolean();
      var authorized = DungeonEntry.authorize(ctx, session, req, frame -> admitted.set(true));
      List<WireFrame> frames = drainFrames(channel);
      require(authorized != null && ChaosTower.ID.equals(authorized.id()),
          mode + ": ChaosTower_Rank must be exempted from random-sector gate");
      require(admitted.get(), mode + ": ChaosTower_Rank must reach accepted callback");
      require(frames.stream().noneMatch(f -> f.opcode() == StageLicenseCodec.FAILED),
          mode + ": ChaosTower_Rank must not emit 1293 rejection");

      StartStagePacket.Result missingTier = new StartStagePacket.Result(
          ItemHash.of(ChaosTower.ID), true, "", 2, false, false, true, false, 0, 0);
      var denied = DungeonEntry.authorize(ctx, session, missingTier, frame -> {
        throw new AssertionError("missing tower tier must not be admitted");
      });
      List<WireFrame> deniedFrames = drainFrames(channel);
      require(denied == null, mode + ": missing tower tier must be rejected by hasEntry");
      require(deniedFrames.size() == 1 && deniedFrames.get(0).opcode() == StageLicenseCodec.FAILED
          && readLastU32(deniedFrames.get(0).body()) == StageLicenseCodec.BLOCK_STAGE,
          mode + ": missing tower tier must emit 1293/15");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void case6SqlFailureFailClosedAndCrossStage(Path work, Path resDir) throws Exception {
    Path brokenDbPath = work.resolve("broken-random.sqlite");
    System.setProperty("jfzr.db.path", brokenDbPath.toString());
    System.setProperty("jfzr.resource.root", resDir.toString());
    ServerConfig brokenConfig = ServerConfig.load();
    try (Database brokenDb = new Database(brokenDbPath.toString())) {
      brokenDb.applySchema();
      seedStaticTables(brokenDb, false);
      try (GameContext brokenCtx = constructContext(brokenConfig, brokenDb)) {
        GameHandler brokenHandler = new GameHandler(brokenCtx);
        var role = createCharacter(brokenCtx, "broken_user", "BrokenHero");
        var channel = new EmbeddedChannel();
        try {
          Session session = boundSession(channel, role, VILLAGE, true, "fail-closed-run");
          Packet req = new Packet(OpcodeCatalog.OP_STAGE_ENTER_MID, buildStartStageBody(NORMAL_STAGE, 1));
          StageLifecycleRouter.onStageEnterMid(brokenHandler, session, req);
          List<WireFrame> frames = drainFrames(channel);
          require(frames.size() == 1, "sql-fail: expected 1 rejection packet, got " + frames.size());
          require(frames.get(0).opcode() == StageLicenseCodec.FAILED, "sql-fail: expected opcode 1293");
          require(readLastU32(frames.get(0).body()) == StageLicenseCodec.BLOCK_STAGE,
              "sql-fail: expected BLOCK_STAGE (15)");
          require(countRows(brokenCtx, "character_dungeon_entry") == 0,
              "sql-fail: character_dungeon_entry must remain 0");
          require(VILLAGE.equals(session.currentStage()) && session.villageEntry()
              && "fail-closed-run".equals(session.dungeonRunId()), "sql-fail: session mutated");

          DungeonEntry.Consumption cross = DungeonEntry.authorizeCrossStage(
              brokenCtx, session, NORMAL_STAGE, "NORMAL", VILLAGE);
          require(cross != null, "authorizeCrossStage must not query RandomSector_Enable or fail");
          require(drainFrames(channel).isEmpty(), "authorizeCrossStage must not emit rejection frames");
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    }
  }

  private static void case7NormalCrossStageLinkAllowed(
      GameContext ctx, GameHandler handler, CharacterDao.Character role) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = boundSession(channel, role, VILLAGE, true, "warp-normal-run");
      session.combatSector(SECTOR);
      var dest = new StageInfoDao.Destination(NORMAL_STAGE, SECTOR, "Warp01");
      CrossStageTransfer.useCrossStageLink(handler, session, VILLAGE, SECTOR, "Gate01", dest);
      List<WireFrame> frames = drainFrames(channel);
      require(frames.stream().noneMatch(f -> f.opcode() == StageLicenseCodec.FAILED),
          "normal cross-stage transfer must not emit 1293");
      require(NORMAL_STAGE.equals(session.currentStage()) && !session.villageEntry(),
          "normal cross-stage transfer must transition to NORMAL_STAGE");
      require(countRows(ctx, "character_warp_transition") == 1,
          "normal cross-stage transfer must record character_warp_transition");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session boundSession(
      EmbeddedChannel channel, CharacterDao.Character role, String stage,
      boolean villageEntry, String runId) {
    Session session = new Session("preval-session", channel, Stage.GAME);
    session.account("preval_user");
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    session.currentStage(stage);
    session.villageEntry(villageEntry);
    session.dungeonRunId(runId);
    session.dungeonDifficulty(1);
    return session;
  }

  private static byte[] buildStartStageBody(String stageId, int difficulty) {
    return new PacketWriter()
        .u32(Integer.toUnsignedLong(ItemHash.of(stageId)))
        .u32(difficulty)
        .u8(1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(0)
        .u8(0)
        .u8(1)
        .u8(0)
        .u32(0)
        .u32(0)
        .toByteArray();
  }

  private static List<WireFrame> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<WireFrame> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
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

  private static int readLastU32(byte[] body) {
    require(body.length >= 4, "body too short for u32");
    int off = body.length - 4;
    return (body[off] & 0xFF)
        | ((body[off + 1] & 0xFF) << 8)
        | ((body[off + 2] & 0xFF) << 16)
        | ((body[off + 3] & 0xFF) << 24);
  }

  private static long countRows(GameContext ctx, String table) throws Exception {
    try (Connection conn = ctx.database().open(); Statement stmt = conn.createStatement()) {
      try (var exists = stmt.executeQuery(
          "SELECT 1 FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
        if (!exists.next()) {
          return 0L;
        }
      }
      try (var rows = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
