// 【模块职责】隔离临时库与最小迷宫资源，回归验证副本准入资源扣减、参数校验与跨图/重开边界。
// 【上游入口与下游输出】独立 main 入口调用 DungeonEntry、StageBusinessFrames、StageArrivalNotices 与 GameHandler。
// 【线程模型与不变量】并发场景使用 CountDownLatch 对齐 8 线程争抢，结束后清理全部临时文件且无负数/半扣减。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时库与合成目录，保留全部 5 类边界断言。

package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.protocol.StartStagePacket;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DungeonEntryResourceLimitsRegression {
  private static final String STAGE_NORMAL = "TestStageNormal";
  private static final String STAGE_DAILY = "TestStageDaily";
  private static final String STAGE_MAZE = "TestStageMaze";
  private static final String STAGE_RANDOM = "TestStageRandom";
  private static final String STAGE_VILLAGE = "TestVillage";
  private static final String STAGE_ENDGAME = "WorldBoss_Test_01";
  private static final String STAGE_CROSS_ENDGAME = "WorldBoss_Cross_01";
  private static final String TICKET_ID = "Item_Maze_Ticket_01";
  private static final String SECTOR = "Sector01";

  private DungeonEntryResourceLimitsRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("dungeon-entry-limits-");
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
      try (GameContext ctx = new GameContext(config, db, view)) {
        seedFixtureData(ctx);
        testConcurrentFatigue(ctx);
        testConcurrentMazeTicketAndGold(ctx);
        testDailyAndEndgameLimits(ctx);
        testParamTamperingAndRandomSector(ctx);
        testCrossStageAndChaosTowerEarlyReturn(ctx);
        testCrossStagePersistFailureRollsBackAllResources(ctx);
        testChaosTowerPrebuildFailureDoesNotDebit(ctx);
        testConcurrentCrossStageWarp(ctx);
        testLoadingPeriodDuplicateD20FRejected(ctx);
        testBeforeCommitFailureRollsBackAllResources(ctx);
        testCommitPhaseFailurePreservesMemoryAndRollsBackAllResources(ctx);
        testMazeUnlockStepEnforcementAcrossAllEntries(ctx);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
      testMissingFatigueTableFailsClosed(tempRoot, resRoot);
      testMissingMazeConfigFailsClosed(tempRoot, resRoot);
      System.out.println("DUNGEON_ENTRY_RESOURCE_LIMITS_REGRESSION OK");
    } finally {
      deleteRecursive(tempRoot);
    }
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
    Files.writeString(stageDir.resolve(STAGE_NORMAL + ".xml"), minimalNormalStageXml(STAGE_NORMAL));
    Files.writeString(stageDir.resolve(STAGE_MAZE + ".xml"), minimalStageXml(STAGE_MAZE));
    Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), minimalMazeXml());
    Path buffDir = Files.createDirectories(dbDir.resolve("Buff"));
    Files.writeString(buffDir.resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
    Files.writeString(dbDir.resolve("ChaosTowerInfo_CN.xml"), minimalChaosTowerXml());
  }

  private static String minimalChaosTowerXml() {
    StringBuilder floors = new StringBuilder();
    for (int f = 1; f <= 20; f++) {
      floors.append("<item><key value=\"").append(f).append("\"/><value>")
          .append("<NpcStatusBonus><item><key value=\"AttackPower\"/><value value=\"1.0\"/></item>")
          .append("<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>")
          .append("<item><key value=\"DamageMinusRate\"/><value value=\"0.0\"/></item></NpcStatusBonus>")
          .append("<RewardId value=\"R1\"/></value></item>");
    }
    return "<allm><ChaosTowerInfo>"
        + "<StageId value=\"ChaosTower_Rank\"/><Enable value=\"true\"/><NpcLevel value=\"10\"/>"
        + "<CandidateStageInfos><item><key value=\"TestStageNormal\"/><value value=\"Sector01\"/></item></CandidateStageInfos>"
        + "<FloorInfos><item><key value=\"1\"/><value>" + floors + "</value></item></FloorInfos>"
        + "<RewardTable><item><key value=\"R1\"/><value><item><key value=\"Gold\"/><value value=\"10\"/></item></value></item></RewardTable>"
        + "<SelectBuffListOnFloor/><BuffTable/>"
        + "</ChaosTowerInfo></allm>";
  }

  private static String minimalNormalStageXml(String stageId) {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="%s"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector"><Id value="Sector01"/><SectorPath value="n.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
          </Sectors>
        </item></Stage></allm>
        """.formatted(stageId);
  }

  private static String minimalStageXml(String stageId) {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="%s"/>
          <StageType value="STAGE"/>
          <StageSelectUIType value="PARALLEL_MAZE"/>
          <StartingSectorId value="Sector01"/>
          <Sectors>
            <item type="Apple::Sdb::Sector"><Id value="Sector01"/><SectorPath value="m.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <WarpGates><item><Id value="WarpFromVillageMaze"/><Position value="(0, 0)"/><Direction value="(0, 0, 1)"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector"><Id value="SectorBoss"/><SectorPath value="mb.sec"/><StartingPosition value="(0, 0, 0)"/><SectorCenterPosition value="(0, 0, 0)"/>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="Mob01"/><Position value="(0, 0, 0)"/><Direction value="(0, 0, 1)"/><LocationId value="Loc1"/><TeamId value="Enemy"/></item></PopInfos>
            </item>
          </Sectors>
        </item></Stage></allm>
        """.formatted(stageId);
  }

  private static String minimalMazeXml() {
    return """
        <allm><ParallelMazeInfo>
          <StageId value="TestStageMaze"/>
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
            <item><key value="2"/><value>
              <NpcLevel value="20"/><StageClearExp value="200"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="3"/><value>
              <NpcLevel value="30"/><StageClearExp value="300"/><BossItemBundleId value=""/>
              <RequiredDPS value="0"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
            <item><key value="5"/><value>
              <NpcLevel value="70"/><StageClearExp value="500"/><BossItemBundleId value=""/>
              <RequiredDPS value="9999999"/><EntranceFee value="100"/>
              <RequireItems><item><key value="Item_Maze_Ticket_01"/><value value="1"/></item></RequireItems>
            </value></item>
          </StepInfos>
          <MazeTypeInfos>
            <item><key value="1"/><value><StepRange value="(1, 10)"/><UpgradableAbilitySetIndex value="1"/></value></item>
          </MazeTypeInfos>
          <NpcRankInfos>
            <item><Rank value="NORMAL"/><PopCost value="1"/><PopProbability value="100"/>
              <SpecialBuffCount value="(0, 0)"/><SpecialBuffProbability value="0.0"/><ItemBundleId value="B1"/>
            </item>
          </NpcRankInfos>
          <CandidateStageInfos>
            <item><StageId value="TestStageMaze"/><BossSectorId value="SectorBoss"/><ExceptedSectorIds/></item>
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
              + " StartingSectorId TEXT DEFAULT 'Sector01', StartingPosition TEXT DEFAULT '(0, 0)',"
              + " StartingRectangle TEXT DEFAULT '(0,0,4,4)')");
      st.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorCenterPosition TEXT DEFAULT '(0, 0, 0)',"
              + " SectorPath TEXT, IsBossSector TEXT DEFAULT 'false')");
      st.execute(
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
              + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute(
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
              + " _parent_row_id TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
              + " Id TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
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

  private static void seedFixtureData(GameContext ctx) throws Exception {
    execSql(ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1), ('HARD', 2)",
        "INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,"
            + "OpenAllDifficultiesByLevelUp,Level,IsStageLevelByPlayer,EnterLevelRange,"
            + "MaxDailyPlayCount,RandomSector_Enable,src_file) VALUES"
            + " (1,'TestVillage','VILLAGE','1','true','1','false','(1,99)','0','false','v.xml'),"
            + " (2,'TestStageNormal','STAGE','1','true','10','false','(1,99)','0','false','n.xml'),"
            + " (3,'TestStageDaily','STAGE','1','true','10','false','(1,99)','2','false','d.xml'),"
            + " (4,'TestStageMaze','STAGE','1','true','10','false','(1,99)','0','false','m.xml'),"
            + " (5,'TestStageRandom','STAGE','1','true','10','false','(1,99)','0','true','r.xml'),"
            + " (6,'ChaosTower_Rank','STAGE','1','true','10','false','(1,99)','2','false','t.xml'),"
            + " (7,'WorldBoss_Test_01','STAGE','1','true','10','false','(1,99)','0','false','e.xml'),"
            + " (8,'WorldBoss_Cross_01','STAGE','1','true','10','false','(1,99)','2','false','ec.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','0,0,0','v.sec'),(2,'StageInfo','2','0','Sector01','0,0,0','n.sec'),"
            + " (3,'StageInfo','3','0','Sector01','0,0,0','d.sec'),(4,'StageInfo','4','0','Sector01','0,0,0','m.sec'),"
            + " (8,'StageInfo','4','1','SectorBoss','0,0,0','mb.sec'),"
            + " (5,'StageInfo','5','0','Sector01','0,0,0','r.sec'),(6,'StageInfo','6','0','Sector01','0,0,0','t.sec'),"
            + " (7,'StageInfo','7','0','Sector01','0,0,0','e.sec'),(9,'StageInfo','8','0','Sector01','0,0,0','ec.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,"
            + "Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (3,'Sector','4','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (7,'Sector','8','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (4,'Sector','5','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (5,'Sector','6','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (6,'Sector','7','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (8,'Sector','9','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy')",
        "INSERT INTO WarpGateLinkInfo(row_id, Id) VALUES(1, 'Link_V_to_N'),(2, 'Link_V_to_CrossEndgame'),(3, 'Link_V_to_Maze')",
        "INSERT INTO WarpGate(row_id,_parent_table,_parent_row_id,Id,StageId,SectorId,WarpGateId) VALUES"
            + " (1,'WarpGateLinkInfo','1',NULL,'TestStageNormal','Sector01','WarpToNormal'),"
            + " (2,'WarpGateLinkInfo','1',NULL,'TestStageDaily','Sector01','WarpFromVillage'),"
            + " (3,'WarpGateLinkInfo','2',NULL,'TestStageNormal','Sector01','WarpToCrossEndgame'),"
            + " (4,'WarpGateLinkInfo','2',NULL,'WorldBoss_Cross_01','Sector01','WarpFromVillageCross'),"
            + " (5,'WarpGateLinkInfo','3',NULL,'TestStageNormal','Sector01','WarpToMaze'),"
            + " (6,'WarpGateLinkInfo','3',NULL,'TestStageMaze','Sector01','WarpFromVillageMaze'),"
            + " (11,'Sector','2','WarpToNormal',NULL,NULL,NULL),"
            + " (12,'Sector','3','WarpFromVillage',NULL,NULL,NULL),"
            + " (13,'Sector','2','WarpToCrossEndgame',NULL,NULL,NULL),"
            + " (14,'Sector','9','WarpFromVillageCross',NULL,NULL,NULL),"
            + " (15,'Sector','2','WarpToMaze',NULL,NULL,NULL),"
            + " (16,'Sector','4','WarpFromVillageMaze',NULL,NULL,NULL)",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) "
            + "SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) "
            + "VALUES('TestStageMaze', 'HARD')",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')");
    seedCharacters(ctx);
  }

  private static void seedCharacters(GameContext ctx) throws Exception {
    String today = DailyGrants.businessDay().toString();
    for (int id = 1; id <= 14; id++) {
      execSql(ctx,
          "INSERT INTO account(id, login, password_hash) VALUES(" + id + ", 'u" + id + "', 'h')",
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(" + id + "," + id + ",0,'Hero" + id + "',10,60,0)",
          "INSERT INTO character_fatigue(character_id, business_day, base_spent, membership_spent)"
              + " VALUES(" + id + ",'" + today + "',0,0)");
      ctx.stageLicenses().refresh(id);
    }
  }

  private static void testConcurrentFatigue(GameContext ctx) throws Exception {
    int baseMax = queryInt(ctx, "SELECT base_max FROM fatigue_rule WHERE id=1");
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "UPDATE character_fatigue SET business_day='" + today + "', base_spent=" + (baseMax - 1)
            + ", membership_spent=0 WHERE character_id=1");
    var req = stageReq(STAGE_NORMAL, false, false, 0, 0);
    int[] counts = runConcurrentEntries(ctx, 1, STAGE_VILLAGE, req, 8);
    check(counts[0] == 1 && counts[1] == 7,
        "expected 1 success and 7 rejects for fatigue, got " + counts[0] + "/" + counts[1]);
    int spent = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1");
    check(spent == baseMax, "base_spent must equal base_max (" + baseMax + "), got " + spent);
  }

  private static void testConcurrentMazeTicketAndGold(GameContext ctx) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=100 WHERE id=2",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(2, 0, 0, '" + TICKET_ID + "', 1, 0)");
    var req = stageReq(STAGE_MAZE, false, false, 1, 0);
    var lastFrame = new DungeonEntry.FrameInput[1];
    int[] counts = runConcurrentEntriesCapture(ctx, 2, STAGE_VILLAGE, req, 8, lastFrame);
    check(counts[0] == 1 && counts[1] == 7,
        "expected 1 maze success and 7 rejects, got " + counts[0] + "/" + counts[1]);
    int gold = queryInt(ctx, "SELECT gold FROM game_character WHERE id=2");
    int tickets = queryInt(ctx,
        "SELECT COUNT(*) FROM character_inventory WHERE character_id=2 AND item_id='" + TICKET_ID + "'");
    check(gold == 0, "gold must be 0 after 1 maze entry, got " + gold);
    check(tickets == 0, "depleted ticket slot must be deleted, remaining rows=" + tickets);

    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(2, 2, STAGE_MAZE, false, channel);
      Packet p40805 = new StageArrivalNotices(ctx).loadEnd(session, lastFrame[0]);
      Map<String, Object> decoded = StageLifecycleNativeCodec.decode(40805, p40805.body()).values();
      @SuppressWarnings("unchecked")
      Map<String, Object> info = (Map<String, Object>) decoded.get("LoadEndInfos");
      check(Long.valueOf(1L).equals(info.get("UsedStagePlayCountTicket")),
          "40805 UsedStagePlayCountTicket must be 1, got " + info);
      check(TICKET_ID.equals(info.get("UsedStagePlayCountTicketId")),
          "40805 UsedStagePlayCountTicketId mismatch: " + info);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testDailyAndEndgameLimits(GameContext ctx) throws Exception {
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "INSERT INTO character_dungeon_entry(character_id, stage_id, difficulty, entered_at)"
            + " VALUES(3, '" + STAGE_DAILY + "', 'NORMAL', '" + today + " 08:00:00')");
    var req = stageReq(STAGE_DAILY, false, false, 0, 0);
    int[] counts = runConcurrentEntries(ctx, 3, STAGE_VILLAGE, req, 6);
    check(counts[0] == 1 && counts[1] == 5,
        "expected 1 daily success and 5 rejects, got " + counts[0] + "/" + counts[1]);
    int totalRows = queryInt(ctx,
        "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=3 AND stage_id='" + STAGE_DAILY + "'");
    check(totalRows == 2, "daily rows must be capped at 2, got " + totalRows);

    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(3, 3, STAGE_DAILY, false, channel);
      Packet p40805 = new StageArrivalNotices(ctx).loadEnd(session);
      @SuppressWarnings("unchecked")
      Map<String, Object> info = (Map<String, Object>)
          StageLifecycleNativeCodec.decode(40805, p40805.body()).values().get("LoadEndInfos");
      check(Long.valueOf(0L).equals(info.get("StagePlayCount")),
          "40805 StagePlayCount must reflect 0 remaining, got " + info);
    } finally {
      channel.finishAndReleaseAll();
    }

    var mode = org.jfzr.feature.SoloEndgamePolicy.Mode.WORLD_BOSS;
    String period = org.jfzr.feature.SoloEndgamePolicy.currentPeriod(mode);
    int limit = org.jfzr.feature.SoloEndgamePolicy.maxSoloRuns(mode);
    execSql(ctx,
        "INSERT OR REPLACE INTO p4_solo_endgame_progress"
            + "(character_id, mode, content_id, period, clear_count, updated_at)"
            + " VALUES(3, 'WORLD_BOSS', '" + STAGE_ENDGAME + "', '" + period + "', "
            + (limit - 1) + ", '2026-01-01')");
    var endReq = stageReq(STAGE_ENDGAME, false, false, 0, 0);
    int[] endCounts = runConcurrentEntries(ctx, 3, STAGE_VILLAGE, endReq, 6);
    check(endCounts[0] == 1 && endCounts[1] == 5,
        "expected 1 endgame success and 5 rejects, got " + endCounts[0] + "/" + endCounts[1]);
  }

  private static void testParamTamperingAndRandomSector(GameContext ctx) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=500 WHERE id=4",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(4, 0, 0, '" + TICKET_ID + "', 2, 0)");
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(4, 4, STAGE_VILLAGE, true, channel);
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 99, 0)) == null,
          "unconfigured parallelMazeStep must be rejected");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 5, 0)) == null,
          "low DPS maze step must be rejected");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=4") == 500,
          "rejected maze step must not deduct gold");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=4") == 2,
          "rejected maze step must not deduct ticket");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_NORMAL, false, false, 1, 0)) == null,
          "non-maze stage with parallelMazeStep!=0 must be rejected");

      int fatigueBefore = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=4");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_RANDOM, false, false, 0, 0)) == null,
          "RandomSector_Enable=true must be rejected");
      int fatigueAfter = queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=4");
      check(fatigueBefore == fatigueAfter, "random-sector rejection must happen before fatigue debit");

      var spoofReq = stageReq(STAGE_NORMAL, false, true, 0, 9);
      check(DungeonEntry.authorize(ctx, session, spoofReq) == null && drainReceived1293(channel),
          "non-maze spoofed affix/intrusion must be explicitly rejected");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_NORMAL, false, false, 0, 9)) == null
              && drainReceived1293(channel),
          "non-maze non-zero affixLevel must be explicitly rejected");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_NORMAL, false, true, 0, 0)) == null
              && drainReceived1293(channel),
          "non-maze intrusionItem=true must be explicitly rejected");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=4") == fatigueAfter,
          "rejected spoofed affix/intrusion must not deduct fatigue");

      var cleanReq = stageReq(STAGE_NORMAL, false, false, 0, 0);
      Packet[] p36249 = new Packet[1];
      var stage = DungeonEntry.authorize(ctx, session, cleanReq, accepted -> {
        session.currentStage(STAGE_NORMAL);
        session.combatSector(SECTOR);
        session.dungeonDifficulty(1);
        session.villageEntry(false);
        p36249[0] = new StageBusinessFrames(ctx, accepted).start(session, cleanReq);
      });
      check(stage != null && p36249[0] != null, "clean non-maze entry must succeed");
      Map<String, Object> decoded = StageLifecycleNativeCodec.decode(36249, p36249[0].body()).values();
      check(Long.valueOf(0L).equals(decoded.get("ParallelMazeStep")), "ParallelMazeStep must be 0");
      check(Long.valueOf(0L).equals(decoded.get("AffixLevel")), "AffixLevel must be 0");
      check(Long.valueOf(0L).equals(decoded.get("UsingIntrusionItem")), "UsingIntrusionItem must be 0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossStageAndChaosTowerEarlyReturn(GameContext ctx) throws Exception {
    int baseMax = queryInt(ctx, "SELECT base_max FROM fatigue_rule WHERE id=1");
    String today = DailyGrants.businessDay().toString();
    execSql(ctx,
        "UPDATE character_fatigue SET business_day='" + today + "', base_spent=" + baseMax
            + ", membership_spent=0 WHERE character_id=5");
    GameHandler handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session session = makeCrossStageSession(ctx, 5, 5, "u5", channel);
      Packet warpPkt = buildSectorChangePacket("WarpToNormal");
      handler.onPacket(session, warpPkt);
      check(drainReceived1293(channel), "cross-stage warp with 0 fatigue must emit 1293");
      check(STAGE_NORMAL.equals(session.currentStage()) && !session.villageEntry(),
          "cross-stage warp with 0 fatigue must not alter session");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=5") == 0,
          "rejected cross-stage warp must not write character_dungeon_entry");

      execSql(ctx,
          "UPDATE character_fatigue SET business_day='" + today + "', base_spent=0 WHERE character_id=5");
      Session towerSession = makeSession(5, 5, ChaosTower.ID, false, channel);
      towerSession.account("u5");
      ctx.sessions().claimAccountOwnership(towerSession);
      installDummyTower(towerSession);
      byte[] body = encodeStartStageBody(ChaosTower.ID, false);
      handler.onPacket(towerSession, new Packet(53775, body));
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=5") == 0,
          "ChaosTower non-restart early-return must not deduct fatigue");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=5") == 0,
          "ChaosTower non-restart early-return must not deduct daily count");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossStagePersistFailureRollsBackAllResources(GameContext ctx) throws Exception {
    execSql(ctx,
        "CREATE TABLE IF NOT EXISTS character_warp_transition("
            + "character_id INTEGER PRIMARY KEY, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL,"
            + "from_gate TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL,"
            + "to_gate TEXT NOT NULL, transition_type TEXT NOT NULL, transitioned_at INTEGER NOT NULL)",
        "CREATE TRIGGER trg_inject_warp_fail BEFORE INSERT ON character_warp_transition "
            + "BEGIN SELECT RAISE(ABORT, 'injected_warp_fail'); END");
    GameHandler handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session session = makeCrossStageSession(ctx, 6, 6, "u6", channel);
      handler.onPacket(session, buildSectorChangePacket("WarpToCrossEndgame"));
      List<Integer> ops = drainOpcodes(channel);
      check(ops.contains(1293), "cross-stage persist failure must emit 1293: " + ops);
      check(!ops.contains(36249) && !ops.contains(60229),
          "cross-stage persist failure must emit no business packets: " + ops);
      check(STAGE_NORMAL.equals(session.currentStage()) && !session.villageEntry(),
          "cross-stage persist failure must keep session unchanged");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=6") == 0,
          "cross-stage persist failure must roll back fatigue");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=6") == 0,
          "cross-stage persist failure must roll back character_dungeon_entry");
      check(queryInt(ctx, "SELECT COUNT(*) FROM p4_solo_endgame_progress WHERE character_id=6") == 0,
          "cross-stage persist failure must roll back solo endgame quota");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=6") == 0,
          "cross-stage persist failure must leave no warp transition row");
    } finally {
      execSql(ctx, "DROP TRIGGER IF EXISTS trg_inject_warp_fail");
      channel.finishAndReleaseAll();
    }
  }

  private static void testChaosTowerPrebuildFailureDoesNotDebit(GameContext ctx) throws Exception {
    GameHandler handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(7, 7, STAGE_VILLAGE, true, channel);
      session.account("u7");
      ctx.sessions().claimAccountOwnership(session);
      byte[] body = encodeStartStageBody(ChaosTower.ID, false);
      handler.onPacket(session, new Packet(53775, body));
      List<Integer> ops = drainOpcodes(channel);
      check(ops.contains(1293), "ChaosTower prebuild failure must emit 1293: " + ops);
      check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
          "ChaosTower prebuild failure must keep session unchanged");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=7") == 0,
          "ChaosTower prebuild failure must not deduct fatigue");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=7") == 0,
          "ChaosTower prebuild failure must not deduct daily count");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testConcurrentCrossStageWarp(GameContext ctx) throws Exception {
    int baseMax = queryInt(ctx, "SELECT base_max FROM fatigue_rule WHERE id=1");
    String today = DailyGrants.businessDay().toString();
    var mode = org.jfzr.feature.SoloEndgamePolicy.Mode.WORLD_BOSS;
    String period = org.jfzr.feature.SoloEndgamePolicy.currentPeriod(mode);
    int limit = org.jfzr.feature.SoloEndgamePolicy.maxSoloRuns(mode);
    execSql(ctx,
        "UPDATE character_fatigue SET business_day='" + today + "', base_spent=" + (baseMax - 1)
            + ", membership_spent=0 WHERE character_id=8",
        "INSERT INTO character_dungeon_entry(character_id, stage_id, difficulty, entered_at)"
            + " VALUES(8, '" + STAGE_CROSS_ENDGAME + "', 'NORMAL', '" + today + " 08:00:00')",
        "INSERT OR REPLACE INTO p4_solo_endgame_progress"
            + "(character_id, mode, content_id, period, clear_count, updated_at)"
            + " VALUES(8, 'WORLD_BOSS', '" + STAGE_CROSS_ENDGAME + "', '" + period + "', "
            + (limit - 1) + ", '2026-01-01')");

    int threads = 6;
    var ready = new CountDownLatch(threads);
    var go = new CountDownLatch(1);
    var ok = new AtomicInteger();
    var denied = new AtomicInteger();
    GameHandler handler = new GameHandler(ctx);
    try (var pool = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        final int workerIdx = i;
        futures.add(pool.submit(() -> {
          var channel = new EmbeddedChannel();
          try {
            Session session = makeCrossStageSession(ctx, 8, 8, "u8-" + workerIdx, channel);
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            handler.onPacket(session, buildSectorChangePacket("WarpToCrossEndgame"));
            List<Integer> ops = drainOpcodes(channel);
            if (STAGE_CROSS_ENDGAME.equals(session.currentStage())
                && !session.villageEntry()
                && ops.contains(36249)
                && ops.contains(60229)) {
              ok.incrementAndGet();
            } else if (ops.contains(1293) && STAGE_NORMAL.equals(session.currentStage())) {
              denied.incrementAndGet();
            }
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
          } finally {
            channel.finishAndReleaseAll();
          }
        }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "cross-stage workers did not become ready");
      go.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    }
    check(ok.get() == 1 && denied.get() == threads - 1,
        "expected 1 cross-stage success and " + (threads - 1) + " rejects, got " + ok.get() + "/" + denied.get());
    check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=8") == baseMax,
        "concurrent cross-stage fatigue must equal base_max");
    check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=8 AND stage_id='"
        + STAGE_CROSS_ENDGAME + "'") == 2,
        "concurrent cross-stage daily rows must be capped at 2");
    check(queryInt(ctx, "SELECT clear_count FROM p4_solo_endgame_progress WHERE character_id=8 AND content_id='"
        + STAGE_CROSS_ENDGAME + "'") == limit,
        "concurrent cross-stage endgame clear_count must equal limit");
    check(queryInt(ctx, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=8 AND to_stage='"
        + STAGE_CROSS_ENDGAME + "'") == 1,
        "concurrent cross-stage must persist exactly 1 warp transition row");
  }

  private static void testLoadingPeriodDuplicateD20FRejected(GameContext ctx) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=500 WHERE id=9",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(9, 0, 0, '" + TICKET_ID + "', 2, 0)");
    GameHandler handler = new GameHandler(ctx);
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(9, 9, STAGE_VILLAGE, true, channel);
      session.account("u9");
      ctx.sessions().claimAccountOwnership(session);

      // Normal dungeon double-click before 0xFE97/0x9033.
      byte[] normalBody = encodeStartStageBody(STAGE_NORMAL, false, 0, 0);
      handler.onPacket(session, new Packet(53775, normalBody));
      List<Integer> firstOps = drainOpcodes(channel);
      check(!firstOps.contains(1293), "first normal 0xD20F must succeed: " + firstOps);
      var firstRoom = session.stageRoom();
      String firstRunId = session.dungeonRunId();
      check(STAGE_NORMAL.equals(session.currentStage()) && firstRunId != null && !firstRunId.isBlank(),
          "first normal 0xD20F must establish stage and runId");

      handler.onPacket(session, new Packet(53775, normalBody));
      List<Integer> dupNormalOps = drainOpcodes(channel);
      check(dupNormalOps.contains(1293), "duplicate normal 0xD20F must emit 1293: " + dupNormalOps);
      check(session.stageRoom() == firstRoom && firstRunId.equals(session.dungeonRunId()),
          "duplicate normal 0xD20F must preserve StageRoom and dungeonRunId");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=9") == 1,
          "duplicate normal 0xD20F must deduct fatigue only once");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=9") == 1,
          "duplicate normal 0xD20F must insert only 1 character_dungeon_entry row");

      // Complete load handshake, then test restart=true double-click.
      handler.onPacket(session, new Packet(0xFE97, new byte[0]));
      handler.onPacket(session, new Packet(0x9033, new byte[0]));
      drainOpcodes(channel);

      byte[] restartBody = encodeStartStageBody(STAGE_NORMAL, true, 0, 0);
      handler.onPacket(session, new Packet(53775, restartBody));
      List<Integer> restart1Ops = drainOpcodes(channel);
      check(!restart1Ops.contains(1293), "first restart=true after load must succeed: " + restart1Ops);
      var restartRoom = session.stageRoom();
      String restartRunId = session.dungeonRunId();
      check(restartRoom != firstRoom && !firstRunId.equals(restartRunId),
          "first restart=true must allocate new StageRoom and dungeonRunId");

      handler.onPacket(session, new Packet(53775, restartBody));
      List<Integer> restart2Ops = drainOpcodes(channel);
      check(restart2Ops.contains(1293), "duplicate restart=true during load must emit 1293: " + restart2Ops);
      check(session.stageRoom() == restartRoom && restartRunId.equals(session.dungeonRunId()),
          "duplicate restart=true must preserve StageRoom and dungeonRunId");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=9") == 2,
          "duplicate restart=true must deduct fatigue only once");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=9") == 2,
          "duplicate restart=true must insert only 1 additional entry row");

      // Complete load handshake, then test ParallelMaze double-click (gold + ticket).
      handler.onPacket(session, new Packet(0xFE97, new byte[0]));
      handler.onPacket(session, new Packet(0x9033, new byte[0]));
      drainOpcodes(channel);

      byte[] mazeBody = encodeStartStageBody(STAGE_MAZE, false, 1, 0);
      handler.onPacket(session, new Packet(53775, mazeBody));
      List<Integer> maze1Ops = drainOpcodes(channel);
      check(!maze1Ops.contains(1293), "first maze 0xD20F must succeed: " + maze1Ops);
      var mazeRoom = session.stageRoom();
      String mazeRunId = session.dungeonRunId();

      handler.onPacket(session, new Packet(53775, mazeBody));
      List<Integer> maze2Ops = drainOpcodes(channel);
      check(maze2Ops.contains(1293), "duplicate maze 0xD20F during load must emit 1293: " + maze2Ops);
      check(session.stageRoom() == mazeRoom && mazeRunId.equals(session.dungeonRunId()),
          "duplicate maze 0xD20F must preserve StageRoom and dungeonRunId");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=9") == 400,
          "duplicate maze 0xD20F must debit gold only once");
      check(queryInt(ctx,
          "SELECT stack_count FROM character_inventory WHERE character_id=9 AND item_id='" + TICKET_ID + "'") == 1,
          "duplicate maze 0xD20F must debit ticket only once");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=9") == 3,
          "duplicate maze 0xD20F must debit fatigue only once");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testBeforeCommitFailureRollsBackAllResources(GameContext ctx) throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=500 WHERE id=10",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(10, 0, 0, '" + TICKET_ID + "', 2, 0)");
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(10, 10, STAGE_VILLAGE, true, channel);
      session.account("u10");
      ctx.sessions().claimAccountOwnership(session);

      // 1. Injected beforeCommit exception on ParallelMaze (fatigue + gold + ticket).
      var mazeRes = DungeonEntry.authorize(
          ctx, session, stageReq(STAGE_MAZE, false, false, 1, 0), null,
          (conn, recorded) -> {
            throw new IllegalStateException("injected maze beforeCommit failure");
          },
          frame -> {
            throw new AssertionError("accepted must not run when beforeCommit throws");
          });
      check(mazeRes == null && drainReceived1293(channel),
          "maze beforeCommit failure must return null and emit 1293");
      check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
          "maze beforeCommit failure must not mutate session");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=10") == 0,
          "maze beforeCommit failure must roll back fatigue");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=10") == 500,
          "maze beforeCommit failure must roll back gold");
      check(queryInt(ctx,
          "SELECT stack_count FROM character_inventory WHERE character_id=10 AND item_id='" + TICKET_ID + "'") == 2,
          "maze beforeCommit failure must roll back ticket");

      // 2. Injected beforeCommit exception on daily + solo endgame stage (fatigue + daily + endgame quota).
      var endRes = DungeonEntry.authorize(
          ctx, session, stageReq(STAGE_CROSS_ENDGAME, false, false, 0, 0), null,
          (conn, recorded) -> {
            throw new IllegalStateException("injected endgame beforeCommit failure");
          },
          frame -> {
            throw new AssertionError("accepted must not run when beforeCommit throws");
          });
      check(endRes == null && drainReceived1293(channel),
          "endgame beforeCommit failure must return null and emit 1293");
      check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
          "endgame beforeCommit failure must not mutate session");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=10") == 0,
          "endgame beforeCommit failure must roll back fatigue");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=10") == 0,
          "endgame beforeCommit failure must roll back character_dungeon_entry");
      check(queryInt(ctx, "SELECT COUNT(*) FROM p4_solo_endgame_progress WHERE character_id=10") == 0,
          "endgame beforeCommit failure must roll back solo endgame quota");

      // 3. Full onStageEnterMid path with SQLite trigger aborting character_dungeon_entry inside beforeCommit.
      execSql(ctx,
          "CREATE TRIGGER trg_inject_entry_fail BEFORE INSERT ON character_dungeon_entry "
              + "BEGIN SELECT RAISE(ABORT, 'injected_entry_fail'); END");
      GameHandler handler = new GameHandler(ctx);
      try {
        handler.onPacket(session, new Packet(53775, encodeStartStageBody(STAGE_MAZE, false, 1, 0)));
        List<Integer> failOps = drainOpcodes(channel);
        check(failOps.contains(1293) && !failOps.contains(36249),
            "onStageEnterMid beforeCommit DB failure must emit 1293 and no 36249: " + failOps);
        check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
            "onStageEnterMid beforeCommit DB failure must preserve session stage/villageEntry");
        check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=10") == 0,
            "onStageEnterMid beforeCommit DB failure must roll back fatigue");
        check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=10") == 500,
            "onStageEnterMid beforeCommit DB failure must roll back gold");
        check(queryInt(ctx,
            "SELECT stack_count FROM character_inventory WHERE character_id=10 AND item_id='" + TICKET_ID + "'") == 2,
            "onStageEnterMid beforeCommit DB failure must roll back ticket");
      } finally {
        execSql(ctx, "DROP TRIGGER IF EXISTS trg_inject_entry_fail");
      }

      // Verify re-entry lock was released on rollback so subsequent valid 0xD20F succeeds.
      handler.onPacket(session, new Packet(53775, encodeStartStageBody(STAGE_NORMAL, false, 0, 0)));
      List<Integer> recoverOps = drainOpcodes(channel);
      check(!recoverOps.contains(1293) && STAGE_NORMAL.equals(session.currentStage()) && !session.villageEntry(),
          "after rollback, re-entry lock must be released and subsequent 0xD20F must succeed: " + recoverOps);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCommitPhaseFailurePreservesMemoryAndRollsBackAllResources(GameContext ctx)
      throws Exception {
    execSql(ctx,
        "UPDATE game_character SET gold=500 WHERE id=11",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(11, 0, 0, '" + TICKET_ID + "', 2, 0)",
        "CREATE TABLE commit_fail_parent(id INTEGER PRIMARY KEY)",
        "CREATE TABLE commit_fail_child("
            + "parent_id INTEGER REFERENCES commit_fail_parent(id) DEFERRABLE INITIALLY DEFERRED)",
        "CREATE TRIGGER trg_inject_commit_fail AFTER INSERT ON character_dungeon_entry "
            + "BEGIN INSERT INTO commit_fail_child(parent_id) VALUES(999999); END");
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(11, 11, STAGE_VILLAGE, true, channel);
      session.account("u11");
      ctx.sessions().claimAccountOwnership(session);
      var initialRoom = session.stageRoom();
      session.combatPlayerHp(888.5);
      session.combatHits(7);
      GameHandler handler = new GameHandler(ctx);

      try {
        // 1. Maze entry: recordEntryInTxn succeeds inside beforeCommit, then SQLite COMMIT fails.
        handler.onPacket(session, new Packet(53775, encodeStartStageBody(STAGE_MAZE, false, 1, 0)));
        List<Integer> mazeOps = drainOpcodes(channel);
        check(mazeOps.contains(1293) && !mazeOps.contains(36249),
            "commit-phase maze failure must emit 1293 and no 36249: " + mazeOps);
        check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=11") == 0,
            "commit-phase maze failure must roll back fatigue");
        check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=11") == 500,
            "commit-phase maze failure must roll back gold");
        check(queryInt(ctx,
            "SELECT stack_count FROM character_inventory WHERE character_id=11 AND item_id='" + TICKET_ID + "'") == 2,
            "commit-phase maze failure must roll back ticket");
        check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=11") == 0,
            "commit-phase maze failure must roll back character_dungeon_entry");
        check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
            "commit-phase maze failure must preserve currentStage and villageEntry");
        check(session.dungeonRunId() == null && session.stageRoom() == initialRoom,
            "commit-phase maze failure must preserve dungeonRunId and stageRoom instance");
        check(session.combatPlayerHp() == 888.5 && session.combatHits() == 7,
            "commit-phase maze failure must preserve combatPlayerHp and combatHits");
        check(DungeonEntry.latestConsumption(session, STAGE_MAZE) == null,
            "commit-phase maze failure must not record DungeonEntry receipt");

        // 2. Daily-limited stage: reserveDailyPlay inserts entry, then SQLite COMMIT fails.
        handler.onPacket(session, new Packet(53775, encodeStartStageBody(STAGE_DAILY, false, 0, 0)));
        List<Integer> dailyOps = drainOpcodes(channel);
        check(dailyOps.contains(1293) && !dailyOps.contains(36249),
            "commit-phase daily failure must emit 1293 and no 36249: " + dailyOps);
        check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=11") == 0,
            "commit-phase daily failure must roll back fatigue");
        check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=11") == 0,
            "commit-phase daily failure must roll back daily play count entry");
        check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
            "commit-phase daily failure must preserve currentStage and villageEntry");
        check(session.dungeonRunId() == null && session.stageRoom() == initialRoom,
            "commit-phase daily failure must preserve dungeonRunId and stageRoom instance");
        check(session.combatPlayerHp() == 888.5 && session.combatHits() == 7,
            "commit-phase daily failure must preserve combatPlayerHp and combatHits");
        check(DungeonEntry.latestConsumption(session, STAGE_DAILY) == null,
            "commit-phase daily failure must not record DungeonEntry receipt");
      } finally {
        execSql(ctx,
            "DROP TRIGGER IF EXISTS trg_inject_commit_fail",
            "DROP TABLE IF EXISTS commit_fail_child",
            "DROP TABLE IF EXISTS commit_fail_parent");
      }

      // 3. Re-entry lock must be released so subsequent valid 0xD20F succeeds with new room & runId.
      handler.onPacket(session, new Packet(53775, encodeStartStageBody(STAGE_NORMAL, false, 0, 0)));
      List<Integer> recoverOps = drainOpcodes(channel);
      check(!recoverOps.contains(1293),
          "after commit-phase rollback, subsequent 0xD20F must succeed: " + recoverOps);
      check(STAGE_NORMAL.equals(session.currentStage()) && !session.villageEntry(),
          "after commit-phase rollback, subsequent 0xD20F must enter target stage");
      check(session.stageRoom() != initialRoom
          && session.dungeonRunId() != null && !session.dungeonRunId().isBlank(),
          "after commit-phase rollback, subsequent 0xD20F must allocate new StageRoom and dungeonRunId");
      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=11") == 1,
          "after commit-phase rollback, subsequent 0xD20F must debit fatigue once");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=11") == 1,
          "after commit-phase rollback, subsequent 0xD20F must insert 1 character_dungeon_entry row");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testMazeUnlockStepEnforcementAcrossAllEntries(GameContext ctx) throws Exception {
    ctx.mazeProgress().ensureSchema();
    execSql(ctx,
        "INSERT OR REPLACE INTO party_maze_progress(character_id, max_unlocked_step, updated_at) VALUES(12, 2, 1000)",
        "INSERT OR REPLACE INTO party_maze_progress(character_id, max_unlocked_step, updated_at) VALUES(13, 1, 1000)",
        "UPDATE game_character SET gold=1000 WHERE id IN (12, 13, 14)",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped) VALUES"
            + " (12, 0, 0, '" + TICKET_ID + "', 10, 0),"
            + " (13, 0, 0, '" + TICKET_ID + "', 10, 0),"
            + " (14, 0, 0, '" + TICKET_ID + "', 10, 0)");
    GameHandler handler = new GameHandler(ctx);
    verifyLockedStepDeniedAcrossAllEntries(ctx, handler);
    verifyUnlockedStepAllowedAcrossAllEntries(ctx, handler);
    verifySharedProgressStoreLiveCache(ctx);
  }

  private static void verifyLockedStepDeniedAcrossAllEntries(GameContext ctx, GameHandler handler)
      throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(13, 13, STAGE_VILLAGE, true, channel);
      session.account("u13");
      ctx.sessions().claimAccountOwnership(session);

      // 0xD20F: max_unlocked_step=1, requesting step 2 and step 3 must be rejected with zero debit.
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 2, 0)) == null
              && drainReceived1293(channel),
          "0xD20F must reject locked maze step 2 when max_unlocked_step=1");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 3, 0)) == null
              && drainReceived1293(channel),
          "0xD20F must reject locked maze step 3 when max_unlocked_step=1");

      // 0x16B4: cross-stage warp into maze with dungeonDifficulty=2 (> max_unlocked_step=1) must fail.
      Session crossSession = makeCrossStageSession(ctx, 13, 13, "u13", 2, channel);
      handler.onPacket(crossSession, buildSectorChangePacket("WarpToMaze"));
      check(drainReceived1293(channel) && STAGE_NORMAL.equals(crossSession.currentStage()),
          "0x16B4 must reject locked maze step 2 and keep session in origin stage");

      // 0xBDD4: rechallenge in maze with dungeonDifficulty=2 (> max_unlocked_step=1) must fail.
      Session mazeSession = makeSession(13, 13, STAGE_MAZE, false, channel);
      mazeSession.account("u13");
      ctx.sessions().claimAccountOwnership(mazeSession);
      mazeSession.dungeonDifficulty(2);
      new P12WaveStateDao(ctx.database()).upsertProgressionState(13, "stage_restart_ready", "READY", 1);
      var roomBefore = mazeSession.stageRoom();
      check(rechallengeResult(ctx, mazeSession) == 1 && mazeSession.stageRoom() == roomBefore,
          "0xBDD4 must reject locked maze step 2 and preserve StageRoom");

      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=13") == 0,
          "locked maze step rejections must not deduct fatigue");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=13") == 1000,
          "locked maze step rejections must not deduct gold");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=13 AND item_id='"
          + TICKET_ID + "'") == 10,
          "locked maze step rejections must not deduct ticket");
      check(queryInt(ctx, "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=13") == 0,
          "locked maze step rejections must not insert dungeon entry row");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyUnlockedStepAllowedAcrossAllEntries(GameContext ctx, GameHandler handler)
      throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(12, 12, STAGE_VILLAGE, true, channel);
      session.account("u12");
      ctx.sessions().claimAccountOwnership(session);

      // 0xD20F: max_unlocked_step=2 -> step 2 allowed, step 3 rejected.
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 2, 0)) != null,
          "0xD20F must allow unlocked maze step 2 when max_unlocked_step=2");
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 3, 0)) == null
              && drainReceived1293(channel),
          "0xD20F must reject locked maze step 3 when max_unlocked_step=2");

      // 0x16B4: cross-stage warp with dungeonDifficulty=2 (<= max_unlocked_step=2) must succeed.
      Session crossSession = makeCrossStageSession(ctx, 12, 12, "u12", 2, channel);
      handler.onPacket(crossSession, buildSectorChangePacket("WarpToMaze"));
      List<Integer> warpOps = drainOpcodes(channel);
      check(!warpOps.contains(1293) && STAGE_MAZE.equals(crossSession.currentStage()) && !crossSession.villageEntry(),
          "0x16B4 must allow unlocked maze step 2: " + warpOps);

      // 0xBDD4: rechallenge with dungeonDifficulty=2 (<= max_unlocked_step=2) must succeed.
      Session mazeSession = makeSession(12, 12, STAGE_MAZE, false, channel);
      mazeSession.account("u12");
      ctx.sessions().claimAccountOwnership(mazeSession);
      mazeSession.dungeonDifficulty(2);
      new P12WaveStateDao(ctx.database()).upsertProgressionState(12, "stage_restart_ready", "READY", 1);
      var roomBefore = mazeSession.stageRoom();
      check(rechallengeResult(ctx, mazeSession) == 0 && mazeSession.stageRoom() != roomBefore,
          "0xBDD4 must allow unlocked maze step 2 and reset StageRoom");

      check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=12") == 3,
          "3 unlocked maze entries must deduct 3 fatigue");
      check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=12") == 700,
          "3 unlocked maze entries must deduct 300 gold");
      check(queryInt(ctx, "SELECT stack_count FROM character_inventory WHERE character_id=12 AND item_id='"
          + TICKET_ID + "'") == 7,
          "3 unlocked maze entries must deduct 3 tickets");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifySharedProgressStoreLiveCache(GameContext ctx) {
    var channel = new EmbeddedChannel();
    try {
      Session session = makeSession(14, 14, STAGE_VILLAGE, true, channel);
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 2, 0)) == null
              && drainReceived1293(channel),
          "fresh character without party_maze_progress row must be capped at initial step 1");
      var maze = ctx.stageInfos().catalog().references().maze();
      ctx.mazeProgress().recordClear(14, maze, 1, false, 2000L);
      check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 2, 0)) != null,
          "clearing step 1 via shared GameContext.mazeProgress() must immediately unlock step 2");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testMissingMazeConfigFailsClosed(Path tempRoot, Path resRoot) throws Exception {
    Path noMazeRes = tempRoot.resolve("resources-no-maze");
    copyDirectory(resRoot, noMazeRes);
    Files.deleteIfExists(noMazeRes.resolve("Common/Database/ParallelMazeInfo.xml"));
    Path isolatedDb = tempRoot.resolve("missing-maze.sqlite");
    prepareCatalogSchema(isolatedDb);
    ServerConfig config = buildConfig(isolatedDb, noMazeRes);
    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    prepareRuntimeTables(db);
    WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
    try (GameContext ctx = new GameContext(config, db, view)) {
      seedFixtureData(ctx);
      check(ctx.stageInfos().catalog().references().maze() == null,
          "isolated fixture must have StageReferences.Maze == null");
      execSql(ctx,
          "UPDATE game_character SET gold=500 WHERE id=1",
          "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
              + " VALUES(1, 0, 0, '" + TICKET_ID + "', 2, 0)");
      GameHandler handler = new GameHandler(ctx);
      var channel = new EmbeddedChannel();
      try {
        Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel);
        session.account("u1");
        ctx.sessions().claimAccountOwnership(session);

        check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 0, 0)) == null
                && drainReceived1293(channel),
            "0xD20F must fail closed when mazeStageExpected=true and StageReferences.Maze==null (step=0)");
        check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_MAZE, false, false, 1, 0)) == null
                && drainReceived1293(channel),
            "0xD20F must fail closed when mazeStageExpected=true and StageReferences.Maze==null (step=1)");

        Session crossSession = makeCrossStageSession(ctx, 1, 1, "u1", channel);
        handler.onPacket(crossSession, buildSectorChangePacket("WarpToMaze"));
        check(drainReceived1293(channel) && STAGE_NORMAL.equals(crossSession.currentStage()),
            "0x16B4 must fail closed when mazeStageExpected=true and StageReferences.Maze==null");

        Session mazeSession = makeSession(1, 1, STAGE_MAZE, false, channel);
        mazeSession.account("u1");
        ctx.sessions().claimAccountOwnership(mazeSession);
        new P12WaveStateDao(ctx.database()).upsertProgressionState(1, "stage_restart_ready", "READY", 1);
        check(rechallengeResult(ctx, mazeSession) == 1,
            "0xBDD4 must fail closed when mazeStageExpected=true and StageReferences.Maze==null");

        check(queryInt(ctx, "SELECT base_spent FROM character_fatigue WHERE character_id=1") == 0,
            "fail-closed maze rejections must not deduct fatigue");
        check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=1") == 500,
            "fail-closed maze rejections must not deduct gold");

        // Non-maze stage must remain allowed when StageReferences.Maze == null.
        check(DungeonEntry.authorize(ctx, session, stageReq(STAGE_NORMAL, false, false, 0, 0)) != null,
            "non-maze stage must remain allowed when StageReferences.Maze==null");
      } finally {
        channel.finishAndReleaseAll();
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static int rechallengeResult(GameContext ctx, Session session) {
    EmbeddedChannel ch = (EmbeddedChannel) session.channel();
    drainOpcodes(ch);
    boolean handled = P12WaveRouter.tryHandle(
        ctx, session, new Packet(P12CombatStageService.OP_REQUEST_RECHALLENGE, new byte[0]));
    check(handled, "P12WaveRouter.tryHandle handled 0xBDD4");
    ByteBuf out = (ByteBuf) ch.readOutbound();
    check(out != null, "0xBDD4 emitted reply packet on EmbeddedChannel");
    try {
      check(out.readableBytes() >= FrameCodec.HEADER_LEN, "reply frame has full header");
      byte[] body = new byte[out.readableBytes() - FrameCodec.HEADER_LEN];
      out.getBytes(FrameCodec.HEADER_LEN, body);
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_RECHALLENGE), body);
      return ((Number) decoded.get("Result")).intValue();
    } finally {
      out.release();
    }
  }

  private static void copyDirectory(Path src, Path dst) throws Exception {
    try (var walk = Files.walk(src)) {
      for (Path p : walk.toList()) {
        Path rel = src.relativize(p);
        Path target = dst.resolve(rel);
        if (Files.isDirectory(p)) {
          Files.createDirectories(target);
        } else {
          Files.createDirectories(target.getParent());
          Files.copy(p, target);
        }
      }
    }
  }

  private static void testMissingFatigueTableFailsClosed(Path tempRoot, Path resRoot) throws Exception {
    Path isolatedDb = tempRoot.resolve("missing-fatigue.sqlite");
    prepareCatalogSchema(isolatedDb);
    ServerConfig config = buildConfig(isolatedDb, resRoot);
    Database db = new Database(config.databasePath(), config.soloBalance());
    db.applySchema();
    prepareRuntimeTables(db);
    WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
    try (GameContext ctx = new GameContext(config, db, view)) {
      seedFixtureData(ctx);
      execSql(ctx, "DROP TABLE character_fatigue");
      var channel = new EmbeddedChannel();
      try {
        Session session = makeSession(1, 1, STAGE_VILLAGE, true, channel);
        var stage = DungeonEntry.authorize(ctx, session, stageReq(STAGE_NORMAL, false, false, 0, 0));
        check(stage == null, "missing character_fatigue table with fatigueCost>0 must return null");
        check(drainReceived1293(channel), "missing character_fatigue table must emit 1293");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void installDummyTower(Session session) throws Exception {
    var ctor = ChaosTower.class.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    var plan = new ChaosTower.Plan(1, List.of(), Map.of(), null, Map.of());
    ChaosTower tower = (ChaosTower) ctor.newInstance(List.of(), List.of(), 1, plan);
    session.stageRoom().combat().tower(tower);
  }

  private static int[] runConcurrentEntries(
      GameContext ctx, int charId, String origin, StartStagePacket.Result req, int threads)
      throws Exception {
    return runConcurrentEntriesCapture(ctx, charId, origin, req, threads, new DungeonEntry.FrameInput[1]);
  }

  private static int[] runConcurrentEntriesCapture(
      GameContext ctx, int charId, String origin, StartStagePacket.Result req, int threads,
      DungeonEntry.FrameInput[] captured) throws Exception {
    var ready = new CountDownLatch(threads);
    var go = new CountDownLatch(1);
    var ok = new AtomicInteger();
    var denied = new AtomicInteger();
    try (var pool = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          var channel = new EmbeddedChannel();
          try {
            Session session = makeSession(charId, charId, origin, true, channel);
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            var stage = DungeonEntry.authorize(ctx, session, req, frame -> captured[0] = frame);
            if (stage != null) {
              ok.incrementAndGet();
            } else if (drainReceived1293(channel)) {
              denied.incrementAndGet();
            }
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
          } finally {
            channel.finishAndReleaseAll();
          }
        }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "workers did not become ready");
      go.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    }
    return new int[] {ok.get(), denied.get()};
  }

  private static boolean drainReceived1293(EmbeddedChannel channel) {
    return drainOpcodes(channel).contains(1293);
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

  private static Session makeCrossStageSession(
      GameContext ctx, long accountId, int charId, String account, EmbeddedChannel channel) {
    return makeCrossStageSession(ctx, accountId, charId, account, 1, channel);
  }

  private static Session makeCrossStageSession(
      GameContext ctx, long accountId, int charId, String account, int difficulty, EmbeddedChannel channel) {
    Session s = makeSession(accountId, charId, STAGE_NORMAL, false, channel);
    s.account(account);
    s.dungeonDifficulty(difficulty);
    int serial = 1000 + charId;
    s.dungeonRunId("cross-run-" + charId);
    s.playerSerial(serial);
    s.stageRoom().combat().noteFrame(s, 0, 7641, new PacketWriter().u32(0).u32(serial).toByteArray());
    ctx.sessions().claimAccountOwnership(s);
    s.stageRoom().waves().bind(s, ctx.stageInfos().catalog(), System.nanoTime());
    s.clearedSectors().add(STAGE_NORMAL + "/" + SECTOR);
    return s;
  }

  private static Session makeSession(
      long accountId, int charId, String stage, boolean village, EmbeddedChannel channel) {
    Session s = new Session("test-" + charId, channel, Stage.GAME);
    s.accountId(accountId);
    s.characterId(charId);
    s.currentStage(stage);
    s.combatSector(SECTOR);
    s.dungeonDifficulty(1);
    s.villageEntry(village);
    return s;
  }

  private static StartStagePacket.Result stageReq(
      String stageId, boolean restart, boolean intrusion, int mazeStep, int affix) {
    return new StartStagePacket.Result(
        ItemHash.of(stageId), true, "", 1, restart, intrusion, true, false, mazeStep, affix);
  }

  private static byte[] encodeStartStageBody(String stageId, boolean restart) {
    return encodeStartStageBody(stageId, restart, 0, 0);
  }

  private static byte[] encodeStartStageBody(
      String stageId, boolean restart, int mazeStep, int affixLevel) {
    return new PacketWriter()
        .u32(ItemHash.of(stageId))
        .u32(1)
        .u8(1)
        .bytes(RoleListBuilder.wstr(""))
        .u8(restart ? 1 : 0)
        .u8(0)
        .u8(1)
        .u8(0)
        .u32(mazeStep)
        .u32(affixLevel)
        .toByteArray();
  }

  private static Packet buildSectorChangePacket(String gateId) {
    byte[] utf16 = (gateId + "\0").getBytes(StandardCharsets.UTF_16LE);
    int units = gateId.length() + 1;
    byte[] body = new byte[2 + utf16.length + 3];
    body[0] = (byte) (units & 0xFF);
    body[1] = (byte) ((units >>> 8) & 0xFF);
    System.arraycopy(utf16, 0, body, 2, utf16.length);
    int crc = computeNativeChecksum(0xD753, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(0xD753, body);
  }

  private static int computeNativeChecksum(int opcode, byte[] body) {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] hdr = {total, total >>> 8, stream, stream >>> 8, opcode, opcode >>> 8};
    for (int h : hdr) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (h & 0xFF)];
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (body[i] & 0xFF)];
    }
    return crc;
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
