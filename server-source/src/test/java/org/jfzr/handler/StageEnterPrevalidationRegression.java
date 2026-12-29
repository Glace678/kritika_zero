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
import java.util.concurrent.atomic.AtomicInteger;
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
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", resDir.toString());
    System.setProperty("jfzr.log.dir", work.resolve("logs").toString());
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedStaticTables(db);
      try (GameContext ctx = constructContext(config, db)) {
        GameHandler handler = new GameHandler(ctx);
        var role = createCharacter(ctx, "preval_user", "PrevalHero");
        case1RandomSector0xD20F(ctx, handler, role, "sql");
        ctx.preloadStages();
        case1RandomSector0xD20F(ctx, handler, role, "index");
        case2CrossStageRandomSector(ctx, handler, role);
        case3UnselectedCharacterEarlyReturn(handler);
        case4ConcurrentSingleResourceBoundary(ctx, role);
        System.out.println("STAGE_ENTER_PREVALIDATION_OK cases=4 sql=1 index=1");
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

  private static void seedStaticTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT)");
      stmt.execute("INSERT INTO ClassInfo VALUES(1, '1', 'Warrior')");
      stmt.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, RandomSector_Enable TEXT,"
              + " IsStageLevelByPlayer TEXT, Level TEXT, StageType TEXT, MaxDailyPlayCount TEXT,"
              + " MinimumLevelToGetLicense TEXT, EnterLevelRange TEXT,"
              + " OpenAllDifficultiesByLevelUp TEXT)");
      stmt.execute(
          "INSERT INTO StageInfo VALUES"
              + " (1,'" + VILLAGE + "','false','false','1','VILLAGE','0','1','(1,70)','true'),"
              + " (2,'" + NORMAL_STAGE + "','false','false','5','STAGE','0','1','(1,70)','true'),"
              + " (3,'" + RANDOM_STAGE + "','true','false','5','STAGE','0','1','(1,70)','true')");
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
      stmt.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT,"
          + " PRIMARY KEY(stage_id, difficulty))");
      stmt.execute(
          "INSERT OR IGNORE INTO stage_difficulty_rule(stage_id, difficulty) VALUES"
              + " ('" + VILLAGE + "','NORMAL'),"
              + " ('" + NORMAL_STAGE + "','NORMAL'),"
              + " ('" + RANDOM_STAGE + "','NORMAL')");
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
          + " stage_id TEXT, difficulty TEXT, origin_village TEXT, entered_at INTEGER)");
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
