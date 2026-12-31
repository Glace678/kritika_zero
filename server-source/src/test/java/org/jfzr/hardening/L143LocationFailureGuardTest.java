/* 【模块职责】验证 StageWaveRuntime 位置触发入口在扇区硬失败时阻断刷怪，且不影响正常扇区触发。
 * 【上游入口与下游输出】构造最小关卡 XML 与 SQLite 夹具，直接验证 authoritativeLocation 与 onValidatedPosition。
 * 【线程模型与不变量】所有调用均在嵌入式 Netty 事件循环中同步执行，退出时释放数据库、上下文与临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增硬失败类型时同步补齐对应阻断用例及 emittedLocations 零污染断言。
 */

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageWaveRuntime;

public final class L143LocationFailureGuardTest {
  private static final String STAGE_ID = "LocFailGuardStage";
  private static final String SECTOR_ID = "Sector01";
  private static final String ESCORT_NPC = "EscortCrystal";
  private static final String LOC_MOB = "LocMob";
  private static final long SECOND = 1_000_000_000L;
  private static final Method AUTHORITATIVE_LOCATION = lookupAuthoritativeLocation();

  private L143LocationFailureGuardTest() {}

  public static void main(String[] args) throws Exception {
    try (var env = FixtureEnv.create()) {
      verifyDeadlineFailureBlocksLocationSpawn(env);
      verifyPlayerDeathsFailureBlocksLocationSpawn(env);
      verifyProtectedActorFailureBlocksLocationSpawn(env);
      verifyNormalSectorTriggersLocationSpawn(env);
    }
    System.out.println("L143_LOCATION_FAILURE_GUARD_OK");
  }

  private static Method lookupAuthoritativeLocation() {
    try {
      Method method = StageWaveRuntime.class.getDeclaredMethod(
          "authoritativeLocation", GameContext.class, Session.class, double.class, double.class);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("无法定位 StageWaveRuntime.authoritativeLocation", e);
    }
  }

  private static int invokeAuthoritativeLocation(
      StageWaveRuntime waves, GameContext context, Session session, double x, double z) {
    try {
      return (int) AUTHORITATIVE_LOCATION.invoke(waves, context, session, x, z);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("调用 authoritativeLocation 失败", e);
    }
  }

  private static void verifyDeadlineFailureBlocksLocationSpawn(FixtureEnv env) {
    var channel = new EmbeddedChannel();
    try {
      var session = createSession(env, channel, "run-deadline");
      var waves = session.stageRoom().waves();
      // 扇区限时 5 秒，将开始时间回拨 10 秒以确定性触发 DEADLINE 硬失败。
      waves.bind(session, env.context.stageInfos().catalog(), System.nanoTime() - 10 * SECOND);
      drainOutbound(channel);

      int direct = invokeAuthoritativeLocation(waves, env.context, session, 10.0, 10.0);
      int validated = waves.onValidatedPosition(env.context, session, 10.0, 10.0);
      require(direct == 0, "超时扇区 authoritativeLocation 必须返回 0，实际: " + direct);
      require(validated == 0, "超时扇区 onValidatedPosition 必须返回 0，实际: " + validated);
      require(countSpawnPackets(channel) == 0, "超时扇区禁止下发 0x6D54 刷怪包");
      require(countLocMobs(session) == 0, "超时扇区禁止生成新的 LocMob");
      require(waves.confirmedLocationCount(session) == 0, "超时扇区禁止将事件写入 emittedLocations");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPlayerDeathsFailureBlocksLocationSpawn(FixtureEnv env) {
    var channel = new EmbeddedChannel();
    try {
      var session = createSession(env, channel, "run-player-deaths");
      var room = session.stageRoom();
      var waves = room.waves();
      waves.bind(session, env.context.stageInfos().catalog(), System.nanoTime());
      // 关卡配置 PLAYER_DIE=2，累计死亡 2 次进入 PLAYER_DEATHS 硬失败。
      room.metrics().hitTaken(true);
      room.metrics().hitTaken(true);
      drainOutbound(channel);

      int direct = invokeAuthoritativeLocation(waves, env.context, session, 10.0, 10.0);
      int validated = waves.onValidatedPosition(env.context, session, 10.0, 10.0);
      require(direct == 0, "死亡超限扇区 authoritativeLocation 必须返回 0，实际: " + direct);
      require(validated == 0, "死亡超限扇区 onValidatedPosition 必须返回 0，实际: " + validated);
      require(countSpawnPackets(channel) == 0, "死亡超限扇区禁止下发 0x6D54 刷怪包");
      require(countLocMobs(session) == 0, "死亡超限扇区禁止生成新的 LocMob");
      require(waves.confirmedLocationCount(session) == 0, "死亡超限扇区禁止将事件写入 emittedLocations");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyProtectedActorFailureBlocksLocationSpawn(FixtureEnv env) {
    var channel = new EmbeddedChannel();
    try {
      var session = createSession(env, channel, "run-protected-actor");
      var room = session.stageRoom();
      var combat = room.combat();
      var waves = room.waves();
      waves.bind(session, env.context.stageInfos().catalog(), System.nanoTime());

      // 登记并击杀受保护护送对象，触发 PROTECTED_ACTOR 硬失败。
      int escortSerial = combat.baseSerial(0);
      session.questNpc(escortSerial, ESCORT_NPC);
      combat.noteFrame(session, 0, 0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, escortSerial, session.playerSerial(), 100, 100));
      session.combatMonsterHp(escortSerial, 0);
      combat.onMonsterDeath(session, escortSerial);
      require(combat.defeatedWaveNpcCounts(session).getOrDefault(ESCORT_NPC, 0) == 1,
          "护送对象阵亡计数未正确记录");
      drainOutbound(channel);

      int direct = invokeAuthoritativeLocation(waves, env.context, session, 10.0, 10.0);
      int validated = waves.onValidatedPosition(env.context, session, 10.0, 10.0);
      require(direct == 0, "护送失败扇区 authoritativeLocation 必须返回 0，实际: " + direct);
      require(validated == 0, "护送失败扇区 onValidatedPosition 必须返回 0，实际: " + validated);
      require(countSpawnPackets(channel) == 0, "护送失败扇区禁止下发 0x6D54 刷怪包");
      require(countLocMobs(session) == 0, "护送失败扇区禁止生成新的 LocMob");
      require(waves.confirmedLocationCount(session) == 0, "护送失败扇区禁止将事件写入 emittedLocations");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyNormalSectorTriggersLocationSpawn(FixtureEnv env) {
    var channel = new EmbeddedChannel();
    try {
      var session = createSession(env, channel, "run-normal-ready");
      var waves = session.stageRoom().waves();
      waves.bind(session, env.context.stageInfos().catalog(), System.nanoTime());
      require(waves.blocksClear(session, Map.of()), "未触发位置事件前应阻止清区");
      drainOutbound(channel);

      int spawned = invokeAuthoritativeLocation(waves, env.context, session, 10.0, 10.0);
      require(spawned == 1, "正常未失败扇区应触发 1 只位置怪物，实际: " + spawned);
      require(countSpawnPackets(channel) == 1, "正常未失败扇区应下发 1 个 0x6D54 刷怪包");
      require(countLocMobs(session) == 1, "正常未失败扇区应注册 1 只 LocMob");
      require(waves.confirmedLocationCount(session) == 1, "正常触发后 emittedLocations 应计为 1");
      require(!waves.blocksClear(session, Map.of()), "位置事件全部触发后 blocksClear 应放行");

      // 重复踩入同一位置触发盒应严格去重。
      int replay = waves.onValidatedPosition(env.context, session, 10.0, 10.0);
      require(replay == 0, "已触发位置事件重复踩入必须去重返回 0");
      require(countSpawnPackets(channel) == 0, "重复踩入禁止再次下发 0x6D54 包");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session createSession(FixtureEnv env, EmbeddedChannel channel, String runId) {
    var session = new Session("l143-guard", channel, Stage.GAME);
    session.characterId(1);
    session.currentStage(STAGE_ID);
    session.combatSector(SECTOR_ID);
    session.dungeonRunId(runId);
    session.playerSerial(77);
    var combat = session.stageRoom().combat();
    combat.bindCombat(env.db, env.resources, session, 1, 1, "NORMAL");
    byte[] actor = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(77).array();
    combat.noteFrame(session, 0, 0x1DD9, actor);
    return session;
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
        } else if (msg instanceof ByteBuf buf && buf.readableBytes() >= 6) {
          int opcode = buf.getUnsignedShortLE(buf.readerIndex() + 4);
          if (opcode == 0x6D54) {
            count++;
          }
        }
      } finally {
        ReferenceCountUtil.release(msg);
      }
    }
    return count;
  }

  private static long countLocMobs(Session session) {
    return session.stageRoom().combat().monsterSerials().keySet().stream()
        .filter(serial -> LOC_MOB.equals(session.questNpcId(serial)))
        .count();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class FixtureEnv implements AutoCloseable {
    private final Path root;
    private final Path resources;
    private final Database db;
    private final GameContext context;

    private FixtureEnv(Path root, Path resources, Database db, GameContext context) {
      this.root = root;
      this.resources = resources;
      this.db = db;
      this.context = context;
    }

    private static FixtureEnv create() throws Exception {
      Path root = Files.createTempDirectory("l143-loc-guard-");
      Path resources = root.resolve("res");
      Path dbPath = root.resolve("test.db");
      Database db = null;
      GameContext context = null;
      try {
        writeFixtureXml(resources);
        db = createFixtureDb(dbPath);
        NpcClassifier.bindSources(resources.toString(), db);
        WaveSpawner.bindResourceRoot(resources.toString());
        var config = new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331,
            dbPath.toString(), resources.toString(), ServerConfig.FrameMode.FRAMED, 4096,
            "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
            SoloBalance.VANILLA);
        Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        context = ctor.newInstance(config, db);
        return new FixtureEnv(root, resources, db, context);
      } catch (Exception e) {
        if (context != null) {
          context.close();
        } else if (db != null) {
          db.close();
        }
        deleteRecursively(root);
        throw e;
      }
    }

    private static void writeFixtureXml(Path resources) throws Exception {
      Path dbDir = resources.resolve("Common/Database");
      Files.createDirectories(dbDir.resolve("Stage"));
      Files.createDirectories(dbDir.resolve("NpcList"));
      copyFormulaScripts(resources);
      Files.writeString(dbDir.resolve("Stage/" + STAGE_ID + ".xml"),
          """
          <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="LocFailGuardStage"/><StageType value="Normal"/><StartingSectorId value="Sector01"/>
          <StartingPosition value="(0,0)"/><Level value="1"/>
          <FailConditions>
            <item>
              <Type value="SECTOR_TIME"/>
              <SectorFailDateTime>
                <item><key value="Sector01"/><value><Minute value="0"/><Second value="5"/></value></item>
              </SectorFailDateTime>
            </item>
            <item>
              <Type value="PLAYER_DIE"/>
              <Count value="2"/>
            </item>
            <item>
              <Type value="NPC_DIE"/>
              <Count value="1"/>
              <Params><item><key value="Npc"/><value value="EscortCrystal"/></item></Params>
            </item>
          </FailConditions>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/L143S1"/><SectorCenterPosition value="(0,0,0)"/>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="EscortCrystal"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
                </item>
              </PopInfos>
              <SectorSpecificEvents>
                <item type="Apple::Sdb::SectorInfo::SectorSpecificEventInfo">
                  <Id value="LocEvt01"/>
                  <Condition>
                    <SpecificConditionType value="ENTER_LOCATION"/>
                    <MonsterCount value="0"/>
                    <LocationConditions>
                      <item><Position value="(10,10)"/><Range value="(4,4)"/><UserCount value="1"/></item>
                    </LocationConditions>
                  </Condition>
                  <Achieve>
                    <CreateMonsterInfos>
                      <item><NpcId value="LocMob"/><Position value="(10,10)"/><Direction value="(0,0,1)"/></item>
                    </CreateMonsterInfos>
                  </Achieve>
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
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/" + STAGE_ID + ".xml\"/></StageList></allm>");
      Files.writeString(dbDir.resolve("NpcList/L143Npcs.xml"),
          "<allm><Npc>"
              + "<item><Id value=\"" + ESCORT_NPC + "\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
              + "<item><Id value=\"" + LOC_MOB + "\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
              + "</Npc></allm>");
    }

    private static void copyFormulaScripts(Path resources) throws Exception {
      Path source = resolveFormulaDir();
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

    private static Path resolveFormulaDir() {
      String configured = System.getProperty("jfzr.test.resources");
      Path[] candidates = configured != null && !configured.isBlank()
          ? new Path[] {Path.of(configured, "Common/Script/Formula"),
              Path.of("resource-minimal/Common/Script/Formula"),
              Path.of("../resource-minimal/Common/Script/Formula")}
          : new Path[] {Path.of("resource-minimal/Common/Script/Formula"),
              Path.of("../resource-minimal/Common/Script/Formula")};
      for (Path candidate : candidates) {
        if (Files.isDirectory(candidate)) {
          return candidate;
        }
      }
      throw new IllegalStateException("找不到 resource-minimal/Common/Script/Formula 测试夹具目录");
    }

    private static Database createFixtureDb(Path dbPath) throws Exception {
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
        s.execute("INSERT INTO StageInfo(row_id,Id,StageType,StartingSectorId,StartingPosition,Level) VALUES(1,'LocFailGuardStage','STAGE','Sector01','(0,0)','1')");
        s.execute("INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,SectorCenterPosition,SectorPath,IsBossSector) VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','/Test/L143S1','false')");
        s.execute("INSERT INTO SectorSpecificEventInfo VALUES(1,'Sector','1','0','LocEvt01','ENTER_LOCATION','0')");
        s.execute("INSERT INTO LocationConditionInfo VALUES(1,'SectorSpecificEventInfo','1','0','(10,10)','(4,4)','1')");
        s.execute("INSERT INTO CreateMonsterInfo VALUES(1,'SectorSpecificEventInfo','1','0','LocMob','(10,10)','(0,0,1)','')");
        s.execute("INSERT INTO Npc VALUES(1,'','EscortCrystal','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
        s.execute("INSERT INTO Npc VALUES(2,'','LocMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
        s.execute("INSERT INTO npc_vital_default VALUES('EscortCrystal',0,100,1.0,0.0),('LocMob',0,120,1.0,0.0)");
      }
      return db;
    }

    @Override
    public void close() {
      NpcClassifier.bindDatabase(null);
      if (context != null) {
        context.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }

    private static void deleteRecursively(Path root) {
      try (var walk = Files.walk(root)) {
        walk.sorted(Comparator.reverseOrder()).forEach(path -> {
          try {
            Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      } catch (Exception ignored) {
      }
    }
  }
}
