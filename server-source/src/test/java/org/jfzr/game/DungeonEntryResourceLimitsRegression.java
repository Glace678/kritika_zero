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
import org.jfzr.feature.DailyGrants;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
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
      }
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
              + " MaxDailyPlayCount TEXT, RandomSector_Enable TEXT, src_file TEXT)");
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

  private static void seedFixtureData(GameContext ctx) throws Exception {
    execSql(ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo VALUES"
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
            + " (1,'Sector','2','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (2,'Sector','3','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (3,'Sector','4','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (7,'Sector','8','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (4,'Sector','5','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (5,'Sector','6','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (6,'Sector','7','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy'),"
            + " (8,'Sector','9','Apple::Sdb::Sector','0','Mob01','0,0,0','0,0,1','Loc1','Enemy')",
        "INSERT INTO WarpGateLinkInfo(row_id, Id) VALUES(1, 'Link_V_to_N'),(2, 'Link_V_to_CrossEndgame')",
        "INSERT INTO WarpGate(row_id,_parent_table,_parent_row_id,StageId,SectorId,WarpGateId) VALUES"
            + " (1,'WarpGateLinkInfo','1','TestVillage','Sector01','WarpToNormal'),"
            + " (2,'WarpGateLinkInfo','1','TestStageNormal','Sector01','WarpFromVillage'),"
            + " (3,'WarpGateLinkInfo','2','TestVillage','Sector01','WarpToCrossEndgame'),"
            + " (4,'WarpGateLinkInfo','2','WorldBoss_Cross_01','Sector01','WarpFromVillageCross')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) "
            + "SELECT Id, 'NORMAL' FROM StageInfo",
        "INSERT OR REPLACE INTO gameplay_setting(key, value) VALUES"
            + " ('stage_license.level_unlock','true'),"
            + " ('dungeon_entry.enforce_fatigue_in_solo','true'),"
            + " ('dungeon_entry.default_fatigue_cost','1')");
    seedCharacters(ctx);
  }

  private static void seedCharacters(GameContext ctx) throws Exception {
    String today = DailyGrants.businessDay().toString();
    for (int id = 1; id <= 8; id++) {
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
    var req = stageReq(STAGE_MAZE, false, false, 1, 1);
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
      Packet[] p36249 = new Packet[1];
      var stage = DungeonEntry.authorize(ctx, session, spoofReq, accepted -> {
        session.currentStage(STAGE_NORMAL);
        session.combatSector(SECTOR);
        session.dungeonDifficulty(1);
        session.villageEntry(false);
        p36249[0] = new StageBusinessFrames(ctx, accepted).start(session, spoofReq);
      });
      check(stage != null && p36249[0] != null, "non-maze spoofed affix/intrusion should sanitize and enter");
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
      Session session = makeSession(5, 5, STAGE_VILLAGE, true, channel);
      session.account("u5");
      ctx.sessions().claimAccountOwnership(session);
      Packet warpPkt = buildSectorChangePacket("WarpToNormal");
      handler.onPacket(session, warpPkt);
      check(drainReceived1293(channel), "cross-stage warp with 0 fatigue must emit 1293");
      check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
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
      Session session = makeSession(6, 6, STAGE_VILLAGE, true, channel);
      session.account("u6");
      ctx.sessions().claimAccountOwnership(session);
      handler.onPacket(session, buildSectorChangePacket("WarpToCrossEndgame"));
      List<Integer> ops = drainOpcodes(channel);
      check(ops.contains(1293), "cross-stage persist failure must emit 1293: " + ops);
      check(!ops.contains(36249) && !ops.contains(60229),
          "cross-stage persist failure must emit no business packets: " + ops);
      check(STAGE_VILLAGE.equals(session.currentStage()) && session.villageEntry(),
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
            Session session = makeSession(8, 8, STAGE_VILLAGE, true, channel);
            session.account("u8-" + workerIdx);
            ctx.sessions().claimAccountOwnership(session);
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            handler.onPacket(session, buildSectorChangePacket("WarpToCrossEndgame"));
            List<Integer> ops = drainOpcodes(channel);
            if (STAGE_CROSS_ENDGAME.equals(session.currentStage())
                && !session.villageEntry()
                && ops.contains(36249)
                && ops.contains(60229)) {
              ok.incrementAndGet();
            } else if (ops.contains(1293) && STAGE_VILLAGE.equals(session.currentStage())) {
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
