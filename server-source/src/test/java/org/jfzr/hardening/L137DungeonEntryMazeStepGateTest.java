// 【模块职责】验证 DungeonEntry 接入 8 参平行迷宫权威阶梯校验、只读查表与缺配置 fail-closed 契约。
// 【上游入口与下游输出】独立 main 入口驱动 DungeonEntry.authorize 与 authorizeCrossStage，覆盖单人、跨图与 32 线程并发扣票。
// 【线程模型与不变量】所有测试在临时目录隔离 SQLite 与合成资源运行，结束后释放 GameContext 并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 DungeonEntry 迷宫校验逻辑后必须先执行 build.py 再运行本回归测试。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l025.L025ParallelMazeEntryGuard;
import org.jfzr.feature.DailyGrants;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L137DungeonEntryMazeStepGateTest {
  private static final String STAGE_VILLAGE = "TestVillage";
  private static final String STAGE_NORMAL = "TestStageNormal";
  private static final String STAGE_MAZE = "Stage_ParallelMaze";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final String SECTOR = "Sector01";

  private static int assertions;

  private L137DungeonEntryMazeStepGateTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-l137-maze-step-gate-");
    try {
      runWithMazeConfig(workDir.resolve("with-maze"));
      runWithoutMazeConfig(workDir.resolve("without-maze"));
      System.out.println("PASS L137DungeonEntryMazeStepGateTest (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void runWithMazeConfig(Path dir) throws Exception {
    Path dbPath = dir.resolve("maze.sqlite");
    Path resRoot = dir.resolve("resources");
    prepareResources(resRoot, true);
    try (GameContext ctx = openContext(dbPath, resRoot)) {
      seedFixture(ctx);
      testStepSkipBlockedWithoutTableDdl(ctx);
      testClearedProgressAllowedAndUpperBoundBlocked(ctx);
      testCrossStageBlocksMazeWhenConfigured(ctx);
      testNonMazeUnaffected(ctx);
      testConcurrent32ThreadsMazeTicketDebit(ctx);
    }
  }

  private static void runWithoutMazeConfig(Path dir) throws Exception {
    Path dbPath = dir.resolve("no-maze.sqlite");
    Path resRoot = dir.resolve("resources");
    prepareResources(resRoot, false);
    try (GameContext ctx = openContext(dbPath, resRoot)) {
      seedFixture(ctx);
      check(ctx.stageInfos().catalog().references().maze() == null,
          "缺配置测试固件的 maze 必须为 null");
      testMissingMazeConfigFailClosed(ctx);
      testNonMazeUnaffected(ctx);
    }
  }

  private static void testStepSkipBlockedWithoutTableDdl(GameContext ctx) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=500 WHERE id=1",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(1, 0, 0, '" + TICKET_ID + "', 3, 0)");
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, STAGE_VILLAGE, true, channel);
      var denied = DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 50));
      check(denied == null, "通关进度为 0 的角色请求第 50 层必须被拒绝");
      check(drainRejectionCode(channel) == 15, "越级拒绝必须下发 1293 且返回码为 15");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 500,
          "越级拒绝不得扣减金币");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=1") == 3,
          "越级拒绝不得扣减门票");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == 0,
          "越级拒绝不得扣减疲劳");
      check(queryInt(ctx,
          "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='l025_character_maze_progress'") == 0,
          "verifyMaze 只读查表不得触发 CREATE TABLE DDL");

      var step1 = DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 1));
      check(step1 != null && STAGE_MAZE.equals(step1.id()),
          "进度表未创建时角色进入初始第 1 层应放行");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 400,
          "第 1 层成功入场应扣减 100 金币");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=1") == 2,
          "第 1 层成功入场应扣减 1 张门票");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testClearedProgressAllowedAndUpperBoundBlocked(GameContext ctx)
      throws Exception {
    L025ParallelMazeEntryGuard.ensureSchema(ctx.database());
    try (Connection conn = ctx.database().open()) {
      L025ParallelMazeEntryGuard.recordClearStep(conn, 2L, 3);
    }
    execSql(ctx,
        "UPDATE game_character SET gold=1000 WHERE id=2",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(2, 0, 0, '" + TICKET_ID + "', 3, 0)");
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(2, STAGE_VILLAGE, true, channel);
      var overLimit = DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 50));
      check(overLimit == null, "已通关第 3 层(上限第 5 层)请求第 50 层必须被拒绝");
      check(drainRejectionCode(channel) == 15, "超上限拒绝返回码必须为 15");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=2") == 1000,
          "超上限拒绝不得扣减金币");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=2") == 3,
          "超上限拒绝不得扣减门票");

      var allowed = DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 5));
      check(allowed != null && STAGE_MAZE.equals(allowed.id()),
          "已通关第 3 层(base=1,bonus=1 -> maxAllowed=5)进入第 5 层应放行");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=2") == 800,
          "第 5 层成功入场应扣减 200 金币");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=2") == 2,
          "第 5 层成功入场应扣减 1 张门票");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossStageBlocksMazeWhenConfigured(GameContext ctx) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(3, STAGE_VILLAGE, true, channel);
      var cross = DungeonEntry.authorizeCrossStage(ctx, session, STAGE_MAZE, "NORMAL", STAGE_VILLAGE);
      check(cross == null, "有迷宫配置时跨图进入迷宫必须被拒绝");
      check(drainRejectionCode(channel) == 15, "跨图迷宫拒绝返回码必须为 15");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=3") == 0,
          "跨图迷宫拒绝不得扣减疲劳");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testMissingMazeConfigFailClosed(GameContext ctx) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=500 WHERE id=1",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(1, 0, 0, '" + TICKET_ID + "', 2, 0)");
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(1, STAGE_VILLAGE, true, channel);
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 0)) == null,
          "maze==null 时单人迷宫 step=0 必须 fail-closed 拒绝");
      check(drainRejectionCode(channel) == 15, "缺配置单人 step=0 拒绝返回码必须为 15");

      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, 1)) == null,
          "maze==null 时单人迷宫 step=1 必须 fail-closed 拒绝");
      check(drainRejectionCode(channel) == 15, "缺配置单人 step=1 拒绝返回码必须为 15");

      check(DungeonEntry.authorizeCrossStage(ctx, session, STAGE_MAZE, "NORMAL", STAGE_VILLAGE) == null,
          "maze==null 时跨图迷宫必须 fail-closed 拒绝");
      check(drainRejectionCode(channel) == 15, "缺配置跨图迷宫拒绝返回码必须为 15");

      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 500,
          "缺配置拒绝不得扣减金币");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=1") == 2,
          "缺配置拒绝不得扣减门票");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == 0,
          "缺配置拒绝不得扣减疲劳");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testNonMazeUnaffected(GameContext ctx) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(4, STAGE_VILLAGE, true, channel);
      var solo = DungeonEntry.authorize(ctx, session, stageReq(STAGE_NORMAL, 0));
      check(solo != null && STAGE_NORMAL.equals(solo.id()),
          "普通非迷宫单人进本不得受影响");
      var cross = DungeonEntry.authorizeCrossStage(ctx, session, STAGE_NORMAL, "NORMAL", STAGE_VILLAGE);
      check(cross != null, "普通非迷宫跨图进本不得受影响");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=4") == 2,
          "普通非迷宫两次入场应正常扣减 2 点疲劳");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testConcurrent32ThreadsMazeTicketDebit(GameContext ctx) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=100 WHERE id=5",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(5, 0, 0, '" + TICKET_ID + "', 1, 0)");
    int threads = 32;
    var ready = new CountDownLatch(threads);
    var go = new CountDownLatch(1);
    var ok = new AtomicInteger();
    var denied = new AtomicInteger();
    var req = stageReq(STAGE_MAZE, 1);
    try (var pool = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> runConcurrentAttempt(ctx, req, ready, go, ok, denied)));
      }
      check(ready.await(10, TimeUnit.SECONDS), "32 并发线程未能就绪");
      go.countDown();
      for (Future<?> future : futures) {
        future.get(20, TimeUnit.SECONDS);
      }
    }
    check(ok.get() == 1 && denied.get() == threads - 1,
        "32 线程并发扣票必须仅放行 1 次、拒绝 31 次，实际=" + ok.get() + "/" + denied.get());
    check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=5") == 0,
        "并发扣票后剩余金币必须为 0");
    check(queryInt(ctx,
        "SELECT COUNT(*) FROM character_inventory WHERE character_id=5 AND item_id='" + TICKET_ID + "'") == 0,
        "并发扣票耗尽后不得残留门票行");
  }

  private static void runConcurrentAttempt(
      GameContext ctx,
      StartStagePacket.Result req,
      CountDownLatch ready,
      CountDownLatch go,
      AtomicInteger ok,
      AtomicInteger denied) {
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(5, STAGE_VILLAGE, true, channel);
      ready.countDown();
      go.await(10, TimeUnit.SECONDS);
      if (DungeonEntry.authorize(ctx, session, req) != null) {
        ok.incrementAndGet();
      } else if (drainRejectionCode(channel) == 15) {
        denied.incrementAndGet();
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static GameContext openContext(Path dbPath, Path resRoot) throws Exception {
    Files.createDirectories(dbPath.getParent());
    prepareCatalogSchema(dbPath);
    ServerConfig config = buildConfig(dbPath, resRoot);
    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    prepareRuntimeTables(db);
    WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, view);
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135,
        dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096,
        "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot, boolean includeMazeXml) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(
        formulaDir.resolve("ScoreFomula.lua"),
        "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"), "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    Files.writeString(stageDir.resolve(STAGE_MAZE + ".xml"), minimalStageXml(STAGE_MAZE));
    if (includeMazeXml) {
      Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), mazeXml());
    }
  }

  private static String minimalStageXml(String stageId) {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="%s"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector"><Id value="Sector01"/><SectorPath value="m.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="SectorBoss"/><SectorPath value="mb.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
          </Sectors>
        </item></Stage></allm>
        """.formatted(stageId);
  }

  private static String mazeXml() {
    return """
        <allm><ParallelMazeInfo>
          <StageId value="Stage_ParallelMaze"/>
          <StageClearLimitMinutes value="10"/>
          <BossSectorOpenPoint value="100"/>
          <NpcPopValueRange value="(1, 2)"/>
          <NpcPopCountPerSector value="(1, 2)"/>
          <NpcPopCombineRadius value="5.0"/>
          <TimeOverRewardRate value="0.5"/>
          <DefaultClearStep value="1"/>
          <BonusStepCount value="1"/>
          <AbilityInfo><WithinTimeLimitClearPoint value="1"/><TimeoutClearPoint value="1"/><MaxPointLimit value="10"/></AbilityInfo>
          <SpecialBuffIds/>
          <StepInfos>
            <item><key value="1"/><value>
              <NpcLevel value="10"/><StageClearExp value="100"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="5"/><value>
              <NpcLevel value="50"/><StageClearExp value="500"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="200"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="50"/><value>
              <NpcLevel value="70"/><StageClearExp value="5000"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="500"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
          </StepInfos>
          <MazeTypeInfos>
            <item><key value="1"/><value><StepRange value="(1, 50)"/><UpgradableAbilitySetIndex value="1"/></value></item>
          </MazeTypeInfos>
          <NpcRankInfos>
            <item><Rank value="NORMAL"/><PopCost value="1"/><PopProbability value="100"/>
              <SpecialBuffCount value="(0, 0)"/><SpecialBuffProbability value="0.0"/><ItemBundleId value="B1"/>
            </item>
          </NpcRankInfos>
          <CandidateStageInfos>
            <item><StageId value="Stage_ParallelMaze"/><BossSectorId value="SectorBoss"/><ExceptedSectorIds/></item>
          </CandidateStageInfos>
        </ParallelMazeInfo></allm>
        """;
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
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
              + " IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute(
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
              + " AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)");
      st.execute("CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)");
      st.execute("CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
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
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0, tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub) VALUES(1, 0, 'BRONZE', 1)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT, step_level INTEGER, bonus INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO vip_fatigue_rule(vip_step, step_level, bonus) VALUES('BRONZE', 1, 0)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0, membership_expire TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(stage_level INTEGER PRIMARY KEY, required_critical REAL NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_solo_endgame_progress("
              + "character_id INTEGER NOT NULL, mode TEXT NOT NULL, content_id TEXT NOT NULL,"
              + " period TEXT NOT NULL, clear_count INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + " PRIMARY KEY(character_id, mode, content_id, period))");
    }
  }

  private static void seedFixture(GameContext ctx) throws Exception {
    execSql(ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,"
            + "OpenAllDifficultiesByLevelUp,Level,IsStageLevelByPlayer,EnterLevelRange,"
            + "MaxDailyPlayCount,RandomSector_Enable,src_file) VALUES"
            + " (1,'TestVillage','VILLAGE','1','true','1','false','(1,99)','0','false','v.xml'),"
            + " (2,'TestStageNormal','STAGE','1','true','10','false','(1,99)','0','false','n.xml'),"
            + " (3,'Stage_ParallelMaze','STAGE','1','true','10','false','(1,99)','0','false','m.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','0,0,0','v.sec'),"
            + " (2,'StageInfo','2','0','Sector01','0,0,0','n.sec'),"
            + " (3,'StageInfo','3','0','Sector01','0,0,0','m.sec'),"
            + " (4,'StageInfo','3','1','SectorBoss','0,0,0','mb.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,"
            + "Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (3,'Sector','4','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) "
            + "SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')");
    String today = DailyGrants.businessDay().toString();
    for (int id = 1; id <= 5; id++) {
      execSql(ctx,
          "INSERT INTO account(id, login, password_hash) VALUES(" + id + ", 'u" + id + "', 'h')",
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(" + id + "," + id + ",0,'Hero" + id + "',10,60,0)",
          "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
              + " VALUES(" + id + ",'" + today + "',0,0)");
      ctx.stageLicenses().refresh(id);
    }
  }

  private static Session makeSession(
      int charId, String stage, boolean village, EmbeddedChannel channel) {
    Session s = new Session("test-" + charId, channel, Stage.GAME);
    s.accountId(charId);
    s.characterId(charId);
    s.currentStage(stage);
    s.combatSector(SECTOR);
    s.dungeonDifficulty(1);
    s.villageEntry(village);
    return s;
  }

  private static StartStagePacket.Result stageReq(String stageId, int mazeStep) {
    return new StartStagePacket.Result(
        ItemHash.of(stageId), true, "", 1, false, false, true, false, mazeStep, 0);
  }

  private static int drainRejectionCode(EmbeddedChannel channel) {
    int code = -1;
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 10 && buf.getUnsignedShortLE(4) == 1293) {
            code = buf.getIntLE(buf.writerIndex() - 4);
          }
        } finally {
          buf.release();
        }
      }
    }
    return code;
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

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录尽力清理。
        }
      });
    } catch (Exception ignored) {
      // 临时测试目录尽力清理。
    }
  }
}
