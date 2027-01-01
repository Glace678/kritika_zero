/* 【模块职责】验证混合容量不放回波次重置、单人不可达位置事件过滤与 0 秒时限已清扇区过门防卡死。
 * 【上游入口与下游输出】直接驱动 StageWaveEngine、StageWaveRuntime 与嵌入式频道，核对清区与过门状态。
 * 【线程模型与不变量】所有测试在独立临时目录与 EmbeddedChannel 中执行，不修改外部资源或数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整波次重置、前沿判定或清区门槛后须同步运行本用例与 StageWaveRegression。
 */

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Condition;
import org.jfzr.world.stage.StageGraph.Key;
import org.jfzr.world.stage.StageGraph.Point;
import org.jfzr.world.stage.StageGraph.Pool;
import org.jfzr.world.stage.StageGraph.Population;
import org.jfzr.world.stage.StageGraph.Sector;
import org.jfzr.world.stage.StageGraph.Trigger;
import org.jfzr.world.stage.StageGraph.Vector;
import org.jfzr.world.stage.StageWaveEngine;
import org.jfzr.world.stage.StageWaveEngine.Facts;
import org.jfzr.world.stage.StageWaveEngine.Reason;
import org.jfzr.world.stage.StageWaveRuntime;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.jfzr.world.stage.WaveDependencies;

public final class L143WaveDeadlockGuardTest {
  private static final Key FIRST = new Key(0, 0);
  private static final Condition FREE = new Condition(
      0, 0, -1, "", "", "", "", 0, Set.of(), false, false);

  private L143WaveDeadlockGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyMixedCapacityWithoutReplacementReset();
    verifyTwoFittingAndOneOversizedPoolCycle();
    verifyIgnoreSectorLimitUsesAllPools();
    verifyUnreachableLocationEventsDoNotBlockSoloClear();
    verifyAuthoritativeLocationSkipsUnreachableWithoutDatabaseOpen();
    verifyZeroDeadlineClearedSectorPassageAndLimits();
    System.out.println("L143_WAVE_DEADLOCK_GUARD_TEST all checks passed");
  }

  private static void verifyMixedCapacityWithoutReplacementReset() throws Exception {
    var smallPool = new Pool(1.0, List.of(actor(0), actor(1)));
    var oversizedPool = new Pool(1.0, List.of(actor(0), actor(1), actor(2), actor(3)));
    var trigger = new Trigger(FIRST, 3, 0, false, false, true, FREE, List.of(smallPool, oversizedPool));
    var engine = buildEngine(2, trigger);

    require(frontsOf(engine).size() == 1, "active finite trigger should initially appear in fronts");
    for (int round = 1; round <= 3; round++) {
      var plan = engine.plan(FIRST, emptyFacts(round), () -> 0.5);
      require(plan.ready() && plan.pool() == 0,
          "round " + round + " must succeed on fitting pool 0, got " + plan.reason());
      engine.commit(plan);
      require(engine.completed(FIRST) == round, "completed count mismatch at round " + round);
    }

    var overflow = engine.plan(FIRST, emptyFacts(4), () -> 0.0);
    require(overflow.reason() == Reason.EXHAUSTED,
        "repeat quota must be strictly enforced after 3 rounds, got " + overflow.reason());
    require(frontsOf(engine).isEmpty(), "fronts must be empty once finite wave completes all repeats");

    var impossible = new Trigger(FIRST, 2, 0, false, false, true, FREE, List.of(oversizedPool));
    var blockedEngine = buildEngine(2, impossible);
    require(frontsOf(blockedEngine).isEmpty(),
        "trigger with no pool fitting maxActive must not block fronts");
  }

  private static void verifyTwoFittingAndOneOversizedPoolCycle() throws Exception {
    var poolOne = new Pool(1.0, List.of(actor(0)));
    var poolTwo = new Pool(1.0, List.of(actor(0), actor(1)));
    var oversized = new Pool(1.0, List.of(actor(0), actor(1), actor(2), actor(3)));
    var trigger = new Trigger(
        FIRST, 3, 0, false, false, true, FREE, List.of(poolOne, poolTwo, oversized));
    var engine = buildEngine(2, trigger);

    var r1 = engine.plan(FIRST, emptyFacts(1), () -> 0.0);
    require(r1.ready() && r1.pool() == 0, "round 1 should draw pool 0");
    engine.commit(r1);

    var r2 = engine.plan(FIRST, emptyFacts(2), () -> 0.0);
    require(r2.ready() && r2.pool() == 1, "round 2 should draw remaining fitting pool 1");
    engine.commit(r2);

    var r3 = engine.plan(FIRST, emptyFacts(3), () -> 0.0);
    require(r3.ready() && r3.pool() == 0, "round 3 should reset fitting pools instead of NO_CAPACITY");
    engine.commit(r3);
    require(frontsOf(engine).isEmpty(), "fronts must clear after 3rd repeat completes");
  }

  private static void verifyIgnoreSectorLimitUsesAllPools() {
    var smallPool = new Pool(1.0, List.of(actor(0)));
    var oversizedPool = new Pool(1.0, List.of(actor(0), actor(1), actor(2), actor(3)));
    var trigger = new Trigger(FIRST, 3, 0, true, false, true, FREE, List.of(smallPool, oversizedPool));
    var engine = buildEngine(1, trigger);

    var r1 = engine.plan(FIRST, emptyFacts(1), () -> 0.0);
    require(r1.ready() && r1.pool() == 0, "ignoreSectorLimit round 1 should draw pool 0");
    engine.commit(r1);

    var r2 = engine.plan(FIRST, emptyFacts(2), () -> 0.0);
    require(r2.ready() && r2.pool() == 1, "ignoreSectorLimit round 2 must still draw pool 1");
    engine.commit(r2);

    var r3 = engine.plan(FIRST, emptyFacts(3), () -> 0.0);
    require(r3.ready() && r3.pool() == 0, "ignoreSectorLimit round 3 should reset after all pools used");
    engine.commit(r3);
  }

  private static void verifyUnreachableLocationEventsDoNotBlockSoloClear() throws Exception {
    Path root = Files.createTempDirectory("l143-loc-guard-");
    var channel = new EmbeddedChannel();
    try {
      String stageXml =
          """
          <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="LocFilterStage"/><StageType value="Normal"/><StartingSectorId value="SectorUnreachable"/>
          <StartingPosition value="(0,0)"/><Level value="1"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="SectorUnreachable"/><SectorPath value="/Test/S1"/><SectorCenterPosition value="(0,0,0)"/>
              <SectorSpecificEvents>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="CoopOnlyEvt"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="0"/>
                    <LocationConditions>
                      <item><Position value="(10,10)"/><Range value="(4,4)"/><UserCount value="2"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve><CreateMonsterInfos>
                    <item><NpcId value="TestMob"/><Position value="(10,10)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos></Achieve>
                </item>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="MonsterThresholdEvt"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="1"/>
                    <LocationConditions>
                      <item><Position value="(12,12)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve><CreateMonsterInfos>
                    <item><NpcId value="TestMob"/><Position value="(12,12)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos></Achieve>
                </item>
              </SectorSpecificEvents>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="SectorMixed"/><SectorPath value="/Test/S2"/><SectorCenterPosition value="(0,0,0)"/>
              <SectorSpecificEvents>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="SoloReachableEvt"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="0"/>
                    <LocationConditions>
                      <item><Position value="(5,5)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve><CreateMonsterInfos>
                    <item><NpcId value="TestMob"/><Position value="(5,5)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos></Achieve>
                </item>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="CoopExtraEvt"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="0"/>
                    <LocationConditions>
                      <item><Position value="(20,20)"/><Range value="(4,4)"/><UserCount value="3"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve><CreateMonsterInfos>
                    <item><NpcId value="TestMob"/><Position value="(20,20)"/><Direction value="(0,0,1)"/></item>
                  </CreateMonsterInfos></Achieve>
                </item>
              </SectorSpecificEvents>
            </item>
          </Sectors></item></Stage></allm>
          """;
      var catalog = loadCatalog(root, "LocFilterStage", stageXml);
      var session = createSession(channel, "LocFilterStage", "SectorUnreachable");
      var room = session.stageRoom();
      room.waves().bind(session, catalog, System.nanoTime());

      require(!room.waves().blocksClear(session, Map.of()),
          "users>1 or monsters>0 location events must not block solo clear");
      require(room.waves().passage(session, room.combat(), "LocFilterStage", "SectorUnreachable")
              == StageWaveRuntime.Passage.READY,
          "sector with only unreachable location events must allow passage");

      session.combatSector("SectorMixed");
      room.combat().resetSectorClear();
      room.waves().bind(session, catalog, System.nanoTime());
      require(room.waves().blocksClear(session, Map.of()),
          "untriggered solo-reachable location event must still block clear");
      require(room.waves().passage(session, room.combat(), "LocFilterStage", "SectorMixed")
              == StageWaveRuntime.Passage.WAVE_OR_OBJECT,
          "untriggered solo-reachable location event must report WAVE_OR_OBJECT");
    } finally {
      channel.finishAndReleaseAll();
      deleteRecursively(root);
    }
  }

  private static void verifyAuthoritativeLocationSkipsUnreachableWithoutDatabaseOpen()
      throws Exception {
    Path root = Files.createTempDirectory("l143-loc-no-db-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    var channel = new EmbeddedChannel();
    Database db = null;
    GameContext context = null;
    try {
      writeSoloLocationFixtureXml(resources);
      db = createSoloLocationFixtureDb(dbPath);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      context = createGameContext(dbPath, resources, db);

      var session = createSession(channel, "SoloLocStage", "Sector01");
      session.stageRoom().combat().bindCombat(db, resources, session, 1, 1, "NORMAL");
      var waves = session.stageRoom().waves();
      waves.bind(session, context.stageInfos().catalog(), System.nanoTime());
      drainOutbound(channel);

      // 命中 users=1, monsters=2 触发盒：必须直接短路返回 0，不发刷怪包且不写入 emittedLocations。
      int blocked = invokeAuthoritativeLocation(waves, context, session, 10.0, 10.0);
      require(blocked == 0, "users=1, monsters=2 location event must return 0, got " + blocked);
      require(countSpawnPackets(channel) == 0, "unreachable location event must not emit 0x6D54");
      require(waves.confirmedLocationCount(session) == 0,
          "unreachable location event must not be recorded in emittedLocations");

      // 命中 users=1, monsters=0 触发盒：必须正常查库并刷出 1 只怪物。
      int spawned = invokeAuthoritativeLocation(waves, context, session, 20.0, 20.0);
      require(spawned == 1, "users=1, monsters=0 location event must spawn 1 mob, got " + spawned);
      require(countSpawnPackets(channel) == 1, "reachable location event must emit 1 0x6D54 packet");
      require(waves.confirmedLocationCount(session) == 1,
          "reachable location event must record emittedLocations count 1");

      // 关闭数据库后再次命中 users=1, monsters=2 与 users=2, monsters=0 触发盒：
      // 若进入 location() 调用 database().open() 将立即抛 IllegalStateException("Cannot verify...")，
      // 未抛异常且返回 0 证明热路径零开库。
      db.close();
      int afterCloseMonsters = invokeAuthoritativeLocation(waves, context, session, 10.0, 10.0);
      int afterCloseCoop = invokeAuthoritativeLocation(waves, context, session, 30.0, 30.0);
      require(afterCloseMonsters == 0,
          "closed-db monsters=2 trigger must short-circuit with 0 without opening DB");
      require(afterCloseCoop == 0,
          "closed-db users=2 trigger must short-circuit with 0 without opening DB");
      require(countSpawnPackets(channel) == 0, "closed-db unreachable triggers must not emit packets");
    } finally {
      NpcClassifier.bindDatabase(null);
      if (context != null) {
        context.close();
      } else if (db != null) {
        db.close();
      }
      channel.finishAndReleaseAll();
      deleteRecursively(root);
    }
  }

  private static int invokeAuthoritativeLocation(
      StageWaveRuntime waves, GameContext context, Session session, double x, double z)
      throws Exception {
    Method method = StageWaveRuntime.class.getDeclaredMethod(
        "authoritativeLocation", GameContext.class, Session.class, double.class, double.class);
    method.setAccessible(true);
    return (int) method.invoke(waves, context, session, x, z);
  }

  private static GameContext createGameContext(Path dbPath, Path resources, Database db)
      throws Exception {
    var config = new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void writeSoloLocationFixtureXml(Path resources) throws IOException {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    copyFormulaScripts(resources);
    Files.writeString(dbDir.resolve("Stage/SoloLocStage.xml"),
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="SoloLocStage"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="Sector01"/><SectorPath value="/Test/SoloLocS1"/><SectorCenterPosition value="(0,0,0)"/>
            <SectorSpecificEvents>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="MonsterThresholdLocEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="2"/>
                  <LocationConditions>
                    <item><Position value="(10,10)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve><CreateMonsterInfos>
                  <item><NpcId value="TestMob"/><Position value="(10,10)"/><Direction value="(0,0,1)"/></item>
                </CreateMonsterInfos></Achieve>
              </item>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="SoloReachableLocEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="0"/>
                  <LocationConditions>
                    <item><Position value="(20,20)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve><CreateMonsterInfos>
                  <item><NpcId value="TestMob"/><Position value="(20,20)"/><Direction value="(0,0,1)"/></item>
                </CreateMonsterInfos></Achieve>
              </item>
              <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                <Id value="CoopLocEvt"/>
                <Condition>
                  <SpecificConditionType value="ENTER_LOCATION"/>
                  <MonsterCount value="0"/>
                  <LocationConditions>
                    <item><Position value="(30,30)"/><Range value="(4,4)"/><UserCount value="2"/></item>
                  </LocationConditions>
                </Condition>
                <Achieve><CreateMonsterInfos>
                  <item><NpcId value="TestMob"/><Position value="(30,30)"/><Direction value="(0,0,1)"/></item>
                </CreateMonsterInfos></Achieve>
              </item>
            </SectorSpecificEvents>
          </item>
        </Sectors></item></Stage></allm>
        """);
    Files.writeString(dbDir.resolve("Stage/StageDifficultySettings.xml"),
        """
        <allm><StageDifficultySettings><item>
          <Id value="NORMAL"/>
          <StatusIncreaseRate>
            <item><key value="MaxHp"/><value value="1.0"/></item>
          </StatusIncreaseRate>
        </item></StageDifficultySettings></allm>
        """);
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/SoloLocStage.xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item></Npc></allm>");
  }

  private static void copyFormulaScripts(Path resources) throws IOException {
    String configured = System.getProperty("jfzr.test.resources");
    Path[] candidates = configured != null && !configured.isBlank()
        ? new Path[] {Path.of(configured, "Common/Script/Formula"),
            Path.of("resource-minimal/Common/Script/Formula"),
            Path.of("../resource-minimal/Common/Script/Formula")}
        : new Path[] {Path.of("resource-minimal/Common/Script/Formula"),
            Path.of("../resource-minimal/Common/Script/Formula")};
    Path source = null;
    for (Path candidate : candidates) {
      if (Files.isDirectory(candidate)) {
        source = candidate;
        break;
      }
    }
    require(source != null, "missing resource-minimal/Common/Script/Formula fixture directory");
    Path target = resources.resolve("Common/Script/Formula");
    Files.createDirectories(target);
    try (var stream = Files.list(source)) {
      for (Path file : stream.toList()) {
        if (Files.isRegularFile(file)) {
          Files.copy(file, target.resolve(file.getFileName()));
        }
      }
    }
  }

  private static Database createSoloLocationFixtureDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS LocationConditionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Position TEXT, Range TEXT, UserCount TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS CreateMonsterInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
      s.execute("INSERT INTO StageInfo(row_id,Id,StageType,StartingSectorId,StartingPosition,Level) VALUES(1,'SoloLocStage','STAGE','Sector01','(0,0)','1')");
      s.execute("INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,SectorCenterPosition,SectorPath,IsBossSector) VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','/Test/SoloLocS1','false')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(1,'Sector','1','0','MonsterThresholdLocEvt','ENTER_LOCATION','2')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(1,'SectorSpecificEventInfo','1','0','(10,10)','(4,4)','1')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(1,'SectorSpecificEventInfo','1','0','TestMob','(10,10)','(0,0,1)','')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(2,'Sector','1','1','SoloReachableLocEvt','ENTER_LOCATION','0')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(2,'SectorSpecificEventInfo','2','0','(20,20)','(4,4)','1')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(2,'SectorSpecificEventInfo','2','0','TestMob','(20,20)','(0,0,1)','')");
      s.execute("INSERT INTO SectorSpecificEventInfo VALUES(3,'Sector','1','2','CoopLocEvt','ENTER_LOCATION','0')");
      s.execute("INSERT INTO LocationConditionInfo VALUES(3,'SectorSpecificEventInfo','3','0','(30,30)','(4,4)','2')");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(3,'SectorSpecificEventInfo','3','0','TestMob','(30,30)','(0,0,1)','')");
      s.execute("INSERT INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT INTO npc_vital_default VALUES('TestMob',0,120,1.0,0.0)");
    }
    return db;
  }

  private static void drainOutbound(EmbeddedChannel channel) {
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      ReferenceCountUtil.release(msg);
    }
  }

  private static int countSpawnPackets(EmbeddedChannel channel) {
    int count = 0;
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      try {
        if (msg instanceof Packet packet && packet.opcode() == 0x6D54) {
          count++;
        } else if (msg instanceof ByteBuf buf && buf.readableBytes() >= 6
            && buf.getUnsignedShortLE(buf.readerIndex() + 4) == 0x6D54) {
          count++;
        }
      } finally {
        ReferenceCountUtil.release(msg);
      }
    }
    return count;
  }

  private static void verifyZeroDeadlineClearedSectorPassageAndLimits() throws Exception {
    Path root = Files.createTempDirectory("l143-deadline-guard-");
    var channel = new EmbeddedChannel();
    try {
      String stageXml =
          """
          <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="ZeroDeadlineStage"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
          <StartingPosition value="(0,0)"/><Level value="1"/>
          <FailConditions>
            <item>
              <Type value="SECTOR_TIME"/>
              <SectorFailDateTime>
                <item><key value="Sector01"/><value><Minute value="0"/><Second value="0"/></value></item>
              </SectorFailDateTime>
            </item>
            <item><Type value="PLAYER_DIE"/><Count value="2"/></item>
            <item>
              <Type value="NPC_DIE"/><Count value="1"/>
              <Params><item><key value="Npc"/><value value="EscortNpc"/></item></Params>
            </item>
          </FailConditions>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/S1"/><SectorCenterPosition value="(0,0,0)"/>
            </item>
          </Sectors></item></Stage></allm>
          """;
      var catalog = loadCatalog(root, "ZeroDeadlineStage", stageXml);
      var session = createSession(channel, "ZeroDeadlineStage", "Sector01");
      var room = session.stageRoom();
      var combat = room.combat();
      room.waves().bind(session, catalog, System.nanoTime());

      // Uncleared sector still enforces the 0-second deadline.
      require(room.waves().passage(session, combat, "ZeroDeadlineStage", "Sector01")
              == StageWaveRuntime.Passage.WAVE_OR_OBJECT,
          "uncleared 0-second deadline sector must still be blocked");

      // Cleared sector must not falsely trigger DEADLINE when deaths and escort limits are intact.
      session.clearedSectors().add("ZeroDeadlineStage/Sector01");
      require(room.waves().passage(session, combat, "ZeroDeadlineStage", "Sector01")
              == StageWaveRuntime.Passage.READY,
          "cleared 0-second deadline sector must return Passage.READY when limits are not exceeded");

      // Exceeding fatal player deaths must still block passage on a cleared sector.
      room.metrics().hitTaken(true);
      require(room.waves().passage(session, combat, "ZeroDeadlineStage", "Sector01")
              == StageWaveRuntime.Passage.READY,
          "single death below fatal limit 2 must still allow passage");
      room.metrics().hitTaken(true);
      require(room.waves().passage(session, combat, "ZeroDeadlineStage", "Sector01")
              == StageWaveRuntime.Passage.RUN_CONDITION,
          "reaching fatal player deaths must still return Passage.RUN_CONDITION");

      // Verify deadline-free failure check enforces both escort protection and fatal death limit.
      var graph = catalog.stage("ZeroDeadlineStage");
      require(failureWithoutDeadline(graph, 0, Map.of()) == Reason.READY,
          "failureWithoutDeadline must ignore 0-second deadline when limits are intact");
      require(failureWithoutDeadline(graph, 2, Map.of()) == Reason.PLAYER_DEATHS,
          "failureWithoutDeadline must still enforce fatal player deaths");
      require(failureWithoutDeadline(graph, 0, Map.of("EscortNpc", 1)) == Reason.PROTECTED_ACTOR,
          "failureWithoutDeadline must still enforce defeated escort target");
    } finally {
      channel.finishAndReleaseAll();
      deleteRecursively(root);
    }
  }

  private static UniversalStageCatalog loadCatalog(Path root, String stageId, String stageXml)
      throws IOException {
    Path dbDir = root.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/" + stageId + ".xml"), stageXml);
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/" + stageId
            + ".xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc>"
            + "<item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "<item><Id value=\"EscortNpc\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "</Npc></allm>");
    NpcClassifier.bindResourceRoot(root.toString());
    return UniversalStageCatalog.load(root);
  }

  private static Session createSession(EmbeddedChannel channel, String stageId, String sectorId) {
    var session = new Session("l143-guard", channel, Stage.GAME);
    session.characterId(1);
    session.currentStage(stageId);
    session.combatSector(sectorId);
    session.dungeonRunId("l143-run");
    session.playerSerial(77);
    byte[] actor = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(77).array();
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, actor);
    return session;
  }

  private static StageWaveEngine buildEngine(int maxActive, Trigger... steps) {
    Map<Key, Trigger> ordered = new LinkedHashMap<>();
    for (var step : steps) {
      ordered.put(step.key(), step);
    }
    var area = new Sector("Sector01", "/Test/S1", false, 0.0, null, Map.of(),
        List.of(), ordered, new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of()));
    var stage = new StageGraph("fixture", "L143Stage", "STAGE", "", 1, area.id(), 0,
        maxActive, 0, 0.0, 0, Set.of(), Map.of(), Map.of(),
        Set.of("normal"), Map.of(area.id(), area), List.of());
    return new StageWaveEngine(stage, area.id());
  }

  private static Population actor(int ordinal) {
    return new Population(ordinal, "TestMob", "", "NPC", "", "(1,2)", "(0,0,1)",
        new Point(1, 2), new Vector(0, 0, 1), false);
  }

  private static Facts emptyFacts(long nanos) {
    return new Facts(nanos, 0, 0, Map.of(), false, Map.of());
  }

  private static List<?> frontsOf(StageWaveEngine engine) throws Exception {
    Method fronts = StageWaveEngine.class.getDeclaredMethod("fronts");
    fronts.setAccessible(true);
    return (List<?>) fronts.invoke(engine);
  }

  private static Reason failureWithoutDeadline(
      StageGraph stage, long playerDeaths, Map<String, Integer> defeated) throws Exception {
    Method check = StageWaveEngine.class.getDeclaredMethod(
        "failureWithoutDeadline", StageGraph.class, long.class, Map.class);
    check.setAccessible(true);
    return (Reason) check.invoke(null, stage, playerDeaths, defeated);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
