// 【模块职责】无头回归验证领主扇区清场入账、结算后同图换区阻断、重进防刷兜底与跨图/普通扇区/新局放行。
// 【上游入口与下游输出】通过独立临时 SQLite、最小 XML 与 EmbeddedChannel 直接驱动 GameHandler、StageSectorRouter、StageSectorProgress 与 StageSettlementSync。
// 【线程模型与不变量】所有房间与协议操作均在 EmbeddedChannel 单事件循环内执行；结束时释放通道、关闭上下文并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持四组用例断言完整，修改后执行 build.py 并重跑本类与 StageWaveRegression、StageSettlementAtomicOpenRegression。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.StageSectorRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageWaveRuntime;

public final class BossSectorReentryGuardRegression {
  private static final String STAGE = "BossGuardStage01";
  private static final String VILLAGE = "Ep01Village01";
  private static final String SECTOR_0 = "Sector00";
  private static final String SECTOR_1 = "Sector01";
  private static final String BOSS_SECTOR = "Sector02";
  private static final long CHAR_ID = 1L;
  private static final int OP_STAGE_SECTOR = 0xD753;

  private BossSectorReentryGuardRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.extraSwitchFrames", "false");
    Path root = Files.createTempDirectory("boss-sector-reentry-guard-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    SoloBalance solo = SoloBalance.VANILLA;
    GameContext ctx = null;
    Database db = null;
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), solo);
      seedMinimalDb(db);
      ServerConfig config = buildConfig(dbPath, resources.toString(), solo);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(config, db);
      GameHandler game = new GameHandler(ctx);
      StageSettlementSync sync = new StageSettlementSync(ctx);

      Session session = createSession(ctx, channel, "run-guard-001", SECTOR_1, false);
      verifyCase1BossClearRecorded(ctx, game, session, channel);
      verifyCase2SameStageBacktrackBlocked(game, sync, session, channel);
      verifyCase3ClearedBossReentryFallback(ctx, game, session, channel, db);
      verifyCase4PositiveControls(ctx, game, channel);
      System.out.println("PASS BossSectorReentryGuardRegression all cases (1/2/3/4) verified");
    } finally {
      channel.finishAndReleaseAll();
      NpcClassifier.bindDatabase(null);
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyCase1BossClearRecorded(
      GameContext ctx, GameHandler game, Session session, EmbeddedChannel channel) throws Exception {
    runOnLoop(channel, () -> {
      var combat = session.stageRoom().combat();
      var catalog = ctx.stageInfos().catalog();
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
      require(session.stageRoom().waves().isBound(session),
          "waves must be bound: stage=" + catalog.stage(STAGE) + " records=" + catalog.records().size());
      int mobSerial = spawnActor(combat, session, 0, "NormalMob", 100);
      session.combatMonsterHp(mobSerial, 0);
      require(combat.onMonsterDeath(session, mobSerial), "Sector01 mob death must clear Sector01");
      require(session.clearedSectors().contains(STAGE + "/" + SECTOR_1),
          "Sector01 must be recorded in clearedSectors");
      drainOpcodes(channel);

      game.onPacket(session, changeSectorPacket("Gate1ToBoss"));
      require(BOSS_SECTOR.equals(session.combatSector()), "player must enter boss Sector02");
      require(session.combatBossSector(), "boss sector flag must be true");
      finishPendingLoad(session);
      drainOpcodes(channel);

      int bossSerial = spawnActor(combat, session, 0, "StageBossMob", 500);
      combat.setBossSerial(bossSerial);
      session.combatMonsterHp(bossSerial, 0);
      require(combat.onMonsterDeath(session, bossSerial), "boss death must trigger checkBossClear");
      require(combat.settlementDone(), "room.settlementDone() must be true after boss death");
      require(session.clearedSectors().contains(STAGE + "/" + BOSS_SECTOR),
          "boss Sector02 must be recorded in session.clearedSectors()");
    });
  }

  private static void verifyCase2SameStageBacktrackBlocked(
      GameHandler game, StageSettlementSync sync, Session session, EmbeddedChannel channel)
      throws Exception {
    runOnLoop(channel, () -> {
      drainOpcodes(channel);
      game.onPacket(session, changeSectorPacket("GateBossTo1"));

      require(BOSS_SECTOR.equals(session.combatSector()),
          "same-stage backtrack after settlement must keep combatSector at Sector02");
      require(session.stageRoom().combat().settlementDone(),
          "room.settlementDone() must stay true after rejected backtrack");
      require(drainOpcodes(channel).isEmpty(),
          "rejected same-stage backtrack must not emit change-sector frames");
      require(invokeHasClearAuthority(session, STAGE),
          "StageClearRewards.hasClearAuthority must remain true after rejected backtrack");

      sync.open(session);
      List<Integer> ops = drainOpcodes(channel);
      require(ops.contains(StageSettlementCodec.CLEAR),
          "StageSettlementSync.open must still emit CLEAR packet, got " + ops);
    });
  }

  private static void verifyCase3ClearedBossReentryFallback(
      GameContext ctx, GameHandler game, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    runOnLoop(channel, () -> {
      var destination = new StageInfoDao.Destination(STAGE, BOSS_SECTOR, "GateBossTo1");
      var plan = new StageSegmentSynthesizer.TransferPlan(0, 0, 10, 11, 1, true);
      drainOpcodes(channel);
      invokeEnterLinkedSector(game, session, STAGE, SECTOR_1, "Gate1ToBoss", destination, plan);

      require(session.clearedSectors().contains(STAGE + "/" + BOSS_SECTOR),
          "clearedSectors must still contain boss sector");
      int[] tail = session.pendingSectorTail();
      require(tail != null && tail.length >= 5 && tail[4] == 0,
          "re-entering cleared boss sector must set pendingSectorTail[4] == 0");
      require(session.pendingReopenGate() == null,
          "re-entering cleared boss sector must not set pendingReopenGate");

      finishPendingLoad(session);
      require(!invokeWaveRuntimeCurrent(session.stageRoom().waves()),
          "StageWaveRuntime.current must return false for cleared boss sector");
      require(session.stageRoom().combat().monsterSerials().isEmpty(),
          "cleared boss sector reentry must not allocate new npc_serials");
    });
    require(countRows(db, "monster_exp_death") == 0, "monster_exp_death must stay 0");
    require(countRows(db, "monster_ground_loot") == 0, "monster_ground_loot must stay 0");
  }

  private static void verifyCase4PositiveControls(
      GameContext ctx, GameHandler game, EmbeddedChannel channel) throws Exception {
    // 4a: 普通已清扇区未结算时可正常通过 0xD753 往返相邻已清普通扇区。
    Session ordinary = createSession(ctx, channel, "run-guard-002", SECTOR_0, false);
    runOnLoop(channel, () -> {
      var combat = ordinary.stageRoom().combat();
      ordinary.stageRoom().waves().bind(ordinary, ctx.stageInfos().catalog(), System.nanoTime());
      int s0Mob = spawnActor(combat, ordinary, 0, "NormalMob", 100);
      ordinary.combatMonsterHp(s0Mob, 0);
      require(combat.onMonsterDeath(ordinary, s0Mob), "Sector00 must clear");
      game.onPacket(ordinary, changeSectorPacket("Gate0To1"));
      require(SECTOR_1.equals(ordinary.combatSector()), "ordinary transfer Sector00 -> Sector01 failed");
      finishPendingLoad(ordinary);
      int s1Mob = spawnActor(combat, ordinary, 0, "NormalMob", 100);
      ordinary.combatMonsterHp(s1Mob, 0);
      require(combat.onMonsterDeath(ordinary, s1Mob), "Sector01 must clear");
      game.onPacket(ordinary, changeSectorPacket("Gate1To0"));
      require(SECTOR_0.equals(ordinary.combatSector()),
          "cleared ordinary sector backtrack Sector01 -> Sector00 must succeed");
      require(SECTOR_0.equals(ordinary.pendingReopenGate()),
          "re-entering cleared ordinary sector must keep pendingReopenGate");
      finishPendingLoad(ordinary);
    });

    // 4b: 已结算领主区的跨图传送门 (!stage.equals(destination.stageId())) 不被同图结算态阻断。
    Session cross = createSession(ctx, channel, "run-guard-003", BOSS_SECTOR, true);
    runOnLoop(channel, () -> {
      var combat = cross.stageRoom().combat();
      cross.stageRoom().waves().bind(cross, ctx.stageInfos().catalog(), System.nanoTime());
      int boss = spawnActor(combat, cross, 0, "StageBossMob", 500);
      combat.setBossSerial(boss);
      cross.combatMonsterHp(boss, 0);
      require(combat.onMonsterDeath(cross, boss), "cross-stage boss must settle");
      drainOpcodes(channel);
      game.onPacket(cross, changeSectorPacket("GateBossToVillage"));
      require(VILLAGE.equals(cross.currentStage()),
          "cross-stage portal from settled boss sector must not be blocked, stage=" + cross.currentStage());
      require(cross.villageEntry(), "cross-stage village transfer must set villageEntry=true");
    });

    // 4c: 切换 dungeonRunId 开启新局后 clearedSectors 清空，新局领主扇区正常刷怪与结算。
    runOnLoop(channel, () -> {
      cross.villageEntry(false);
      cross.currentStage(STAGE);
      cross.dungeonRunId("run-guard-004");
      require(cross.clearedSectors().isEmpty(), "new dungeonRunId must clear clearedSectors");
      var destination = new StageInfoDao.Destination(STAGE, BOSS_SECTOR, "GateBossTo1");
      var plan = new StageSegmentSynthesizer.TransferPlan(0, 0, 10, 11, 1, true);
      invokeEnterLinkedSector(game, cross, STAGE, SECTOR_1, "Gate1ToBoss", destination, plan);
      int[] tail = cross.pendingSectorTail();
      require(tail != null && tail.length >= 5 && tail[4] == 1,
          "new run boss sector must set pendingSectorTail[4] == 1 to spawn boss");
      finishPendingLoad(cross);
      var combat = cross.stageRoom().combat();
      int newBoss = spawnActor(combat, cross, 0, "StageBossMob", 500);
      combat.setBossSerial(newBoss);
      cross.combatMonsterHp(newBoss, 0);
      require(combat.onMonsterDeath(cross, newBoss), "new run boss must settle normally");
      require(combat.settlementDone() && cross.clearedSectors().contains(STAGE + "/" + BOSS_SECTOR),
          "new run boss settlement and clearedSectors must succeed");
    });
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, String runId, String sector, boolean boss)
      throws Exception {
    Session session = new Session("guard-test-" + runId, channel, Stage.GAME);
    session.account("guardUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    var role = ctx.characters().findById(CHAR_ID);
    require(role != null, "seeded character missing");
    session.selectCharacter(role);
    session.playerSerial(1001);
    session.villageEntry(false);
    session.currentStage(STAGE);
    session.combatSector(sector);
    session.combatBossSector(boss);
    session.dungeonDifficulty(1);
    session.dungeonRunId(runId);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 3000L);
    runOnLoop(channel, () -> {
      byte[] actor = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(1001).array();
      session.stageRoom().combat().noteFrame(session, 0, 0x1DD9, actor);
    });
    return session;
  }

  private static int spawnActor(
      StageCombatState combat, Session session, int popIndex, String npcId, int hp) {
    int serial = combat.baseSerial(popIndex);
    session.questNpc(serial, npcId);
    combat.noteFrame(session, popIndex, 0xF704,
        StageCombatState.buildCreatePopInfoNpc(popIndex, serial, session.playerSerial(), hp, hp));
    return serial;
  }

  private static void finishPendingLoad(Session session) {
    session.pendingSectorName(null);
    session.pendingSectorTail(null);
    session.pendingLoadEndBody(null);
    if (session.gate() != null) {
      session.gate().discard("test load complete");
    }
  }

  private static Packet changeSectorPacket(String gateId) {
    byte[] utf16 = (gateId + "\0").getBytes(StandardCharsets.UTF_16LE);
    int units = gateId.length() + 1;
    byte[] body = new byte[2 + utf16.length + 3];
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) units);
    buf.put(utf16);
    buf.put((byte) 1);
    int crc = computeNativeChecksum(OP_STAGE_SECTOR, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(OP_STAGE_SECTOR, body);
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
    int[] header = {total, total >>> 8, stream, stream >>> 8, opcode, opcode >>> 8};
    int val = 0;
    for (int h : header) {
      val = ((val << 8) & 0xFFFF) ^ table[(val >>> 8) ^ (h & 0xFF)];
    }
    for (int i = 0; i < body.length - 2; i++) {
      val = ((val << 8) & 0xFFFF) ^ table[(val >>> 8) ^ (body[i] & 0xFF)];
    }
    return val;
  }

  private static boolean invokeHasClearAuthority(Session session, String stageId) {
    try {
      Class<?> cls = Class.forName("org.jfzr.handler.StageClearRewards");
      Method m = cls.getDeclaredMethod("hasClearAuthority", Session.class, String.class);
      m.setAccessible(true);
      return (boolean) m.invoke(null, session, stageId);
    } catch (Exception e) {
      throw new AssertionError("invokeHasClearAuthority failed", e);
    }
  }

  private static void invokeEnterLinkedSector(GameHandler game, Session session, String stage,
      String sector, String gate, StageInfoDao.Destination dest,
      StageSegmentSynthesizer.TransferPlan plan) {
    try {
      Method m = StageSectorRouter.class.getDeclaredMethod("enterLinkedSector",
          GameHandler.class, Session.class, String.class, String.class, String.class,
          StageInfoDao.Destination.class, StageSegmentSynthesizer.TransferPlan.class);
      m.setAccessible(true);
      m.invoke(null, game, session, stage, sector, gate, dest, plan);
    } catch (Exception e) {
      throw new AssertionError("invokeEnterLinkedSector failed", e);
    }
  }

  private static boolean invokeWaveRuntimeCurrent(StageWaveRuntime waves) {
    try {
      Field snapField = StageWaveRuntime.class.getDeclaredField("snapshot");
      snapField.setAccessible(true);
      Object snap = snapField.get(waves);
      require(snap != null, "wave snapshot must be bound");
      Method bindingMethod = snap.getClass().getDeclaredMethod("binding");
      bindingMethod.setAccessible(true);
      Object binding = bindingMethod.invoke(snap);
      Method currentMethod = StageWaveRuntime.class.getDeclaredMethod("current", binding.getClass());
      currentMethod.setAccessible(true);
      return (boolean) currentMethod.invoke(waves, binding);
    } catch (Exception e) {
      throw new AssertionError("invokeWaveRuntimeCurrent failed", e);
    }
  }

  private static void runOnLoop(EmbeddedChannel channel, Runnable action) throws Exception {
    Throwable[] failure = new Throwable[1];
    channel.eventLoop().execute(() -> {
      try {
        action.run();
      } catch (Throwable t) {
        failure[0] = t;
      }
    });
    channel.runPendingTasks();
    if (failure[0] instanceof Exception ex) {
      throw ex;
    }
    if (failure[0] instanceof Error err) {
      throw err;
    }
    if (failure[0] != null) {
      throw new AssertionError(failure[0]);
    }
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int offset = 0; offset + 6 <= bytes.length; ) {
            int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
            if (length < 6 || length > bytes.length - offset) {
              break;
            }
            opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
            offset += length;
          }
        } finally {
          buf.release();
        }
      }
    }
    return opcodes;
  }

  private static void writeMinimalResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.createDirectories(dbDir.resolve("DailyTodo"));
    Path formula = resources.resolve("Common/Script/Formula");
    Files.createDirectories(formula);
    Files.writeString(formula.resolve("ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 10 + avgMultikill * 5 end\n");
    Files.writeString(formula.resolve("PlayerStatus.lua"),
        "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\nPlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
    Files.writeString(formula.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"AttackPower\" }\nfunction CommonStatusInit(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\nfunction CalculatePlayerStatus(actor)\n"
            + "actor:SetFloat(\"AttackPower\", 100);\nend\n");
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
    Files.writeString(dbDir.resolve("Stage/BossGuardStage.xml"), buildStageXml());
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/BossGuardStage.xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/GuardNpcs.xml"),
        "<allm><Npc>"
            + "<item><Id value=\"NormalMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "<item><Id value=\"StageBossMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"BOSS\"/></item>"
            + "</Npc></allm>");
  }

  private static String buildStageXml() {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="BossGuardStage01"/><StageType value="STAGE"/><StartingSectorId value="Sector00"/>
          <StartingPosition value="(0,0)"/><Level value="10"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector00"/><SectorPath value="/Test/S0"/><SectorCenterPosition value="(0,0,0)"/><IsBossSector value="false"/>
              <WarpGates><item><Id value="Gate0To1"/><Position value="(5,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item></WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="NormalMob"/><Position value="(2,0)"/><Direction value="(0,0,1)"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/S1"/><SectorCenterPosition value="(10,0,0)"/><IsBossSector value="false"/>
              <WarpGates>
                <item><Id value="Gate1To0"/><Position value="(8,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item>
                <item><Id value="Gate1ToBoss"/><Position value="(14,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item>
              </WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="NormalMob"/><Position value="(11,0)"/><Direction value="(0,0,1)"/></item></PopInfos>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector02"/><SectorPath value="/Test/S2"/><SectorCenterPosition value="(20,0,0)"/><IsBossSector value="true"/>
              <WarpGates>
                <item><Id value="GateBossTo1"/><Position value="(18,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item>
                <item><Id value="GateBossToVillage"/><Position value="(24,0)"/><Direction value="(0,0,1)"/><Radius value="2.0"/></item>
              </WarpGates>
              <PopInfos><item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="StageBossMob"/><Position value="(21,0)"/><Direction value="(0,0,1)"/></item></PopInfos>
            </item>
          </Sectors>
          <WarpGateLinkInfos>
            <item><Warpgates>
              <item><StageId value="BossGuardStage01"/><SectorId value="Sector00"/><WarpGateId value="Gate0To1"/></item>
              <item><StageId value="BossGuardStage01"/><SectorId value="Sector01"/><WarpGateId value="Gate1To0"/></item>
            </Warpgates></item>
            <item><Warpgates>
              <item><StageId value="BossGuardStage01"/><SectorId value="Sector01"/><WarpGateId value="Gate1ToBoss"/></item>
              <item><StageId value="BossGuardStage01"/><SectorId value="Sector02"/><WarpGateId value="GateBossTo1"/></item>
            </Warpgates></item>
          </WarpGateLinkInfos>
        </item></Stage></allm>
        """;
  }

  private static void seedMinimalDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      StageSettlementMigration.createSettlementTables(s);
      for (String sql : schemaSql()) {
        s.execute(sql);
      }
      for (String sql : dataSql()) {
        s.execute(sql);
      }
    }
  }

  private static List<String> schemaSql() {
    return List.of(
        "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN revive_daily_date TEXT",
        "ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE game_character ADD COLUMN daily_time TEXT",
        "ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, RecommandLevel TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT, LinkedStageId TEXT, QuickServiceNpcPosition TEXT)",
        "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT, OverrideQuickServiceNpcPosition TEXT)",
        "CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)",
        "CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)",
        "CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)",
        "CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)",
        "CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)",
        "CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)",
        "CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)",
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
        "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT, Scale TEXT, BaseStatusId TEXT)",
        "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)",
        "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
        "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)",
        "CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)",
        "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, status TEXT, completed_at TEXT, submitted_at TEXT, archived_at TEXT)",
        "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))",
        "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
        "CREATE TABLE IF NOT EXISTS p4_daily_mission(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))",
        "CREATE TABLE IF NOT EXISTS p4_daily_counter(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, target TEXT NOT NULL, count INTEGER NOT NULL, PRIMARY KEY(owner, mission, period, target))",
        "CREATE TABLE IF NOT EXISTS p4_daily_evidence(owner INTEGER NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(owner, event_id))",
        "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
        "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
        "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL DEFAULT 0, source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY, status_type TEXT NOT NULL, value TEXT NOT NULL, source TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS monster_exp_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, npc_level INTEGER NOT NULL, amount INTEGER NOT NULL, reason TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id, stage_id, npc_serial))",
        "CREATE TABLE IF NOT EXISTS monster_ground_loot(character_id INTEGER, run_id TEXT, sector_id TEXT, npc_serial INTEGER)");
  }

  private static List<String> dataSql() {
    String ruleXml = "<Reward><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
        + "<Gold><Probability value=\"1\"/><AmountRange value=\"(25,25)\"/></Gold>"
        + "<Equipable><Probability value=\"0\"/></Equipable><DropInfos/></RandomDropInfo></Reward>";
    List<String> rows = new ArrayList<>(List.of(
        "INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1'),('warp_spawn_margin','2.0')",
        "INSERT OR IGNORE INTO character_exp_curve VALUES(10,1000),(11,2000)",
        "INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')",
        "INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0'),(2,'CHALLENGE','0','0')",
        "INSERT OR IGNORE INTO StageInfo VALUES(1,'" + STAGE + "','STAGE','Sector00','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','RuleGuard','(8,12)','','','(18,0,0)')",
        "INSERT OR IGNORE INTO StageInfo VALUES(2,'" + VILLAGE + "','VILLAGE','Sector01','(0,0)','(0,0,4,4)','0','0','1','1','false','false','0','1','false','','','','','','(0,0,0)')",
        "INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector00','(0,0,0)','/Test/S0','false','')",
        "INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','1','1','Sector01','(10,0,0)','/Test/S1','false','')",
        "INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','1','2','Sector02','(20,0,0)','/Test/S2','true','')",
        "INSERT OR IGNORE INTO Sector VALUES(4,'StageInfo','2','0','Sector01','(0,0,0)','/Test/V1','false','')",
        "INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','1','Apple::Sdb::Sector','0','NormalMob','(2,0)','(0,0,1)','','','NPC')",
        "INSERT OR IGNORE INTO PopInfo VALUES(2,'Sector','2','Apple::Sdb::Sector','0','NormalMob','(11,0)','(0,0,1)','','','NPC')",
        "INSERT OR IGNORE INTO PopInfo VALUES(3,'Sector','3','Apple::Sdb::Sector','0','StageBossMob','(21,0)','(0,0,1)','','','NPC')",
        "INSERT OR IGNORE INTO WarpGate VALUES(1,'Sector','3','0','GateBossToVillage','(24,0)','(0,0,1)','','','')",
        "INSERT OR IGNORE INTO WarpGate VALUES(2,'Sector','4','0','GateFromBoss','(0,0)','(0,0,1)','','','')",
        "INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(1,'StageInfo','1','0')",
        "INSERT OR IGNORE INTO WarpGate VALUES(3,'WarpGateLinkInfo','1','0','','','','" + STAGE + "','Sector02','GateBossToVillage')",
        "INSERT OR IGNORE INTO WarpGate VALUES(4,'WarpGateLinkInfo','1','1','','','','" + VILLAGE + "','Sector01','GateFromBoss')",
        "INSERT OR IGNORE INTO Npc VALUES(1,'','NormalMob','MONSTER','WARRIOR','NORMAL','false','0','10','AI_Mob','','','false')",
        "INSERT OR IGNORE INTO Npc VALUES(2,'','StageBossMob','MONSTER','WARRIOR','BOSS','false','0','10','AI_Boss','','','false')",
        "INSERT OR IGNORE INTO npc_vital_default VALUES('NormalMob',0,100,1.0,0.0),('StageBossMob',0,500,1.0,0.0)",
        "INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + STAGE + "','NORMAL'),('" + STAGE + "','CHALLENGE')",
        "INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','','(1,1,1)','')",
        "INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL',2,'SHARED')",
        "INSERT OR IGNORE INTO ItemInfo VALUES(1,'" + org.jfzr.balance.EnhanceService.MATERIAL + "','MATERIAL',999,0,'COMMON',0.0)",
        "INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'guardUser','x',0,0)",
        "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroGuard',1,10,0,100)",
        "INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)",
        "INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')",
        "INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('object_type','0','test'),('collision_group','12906','test'),('team','PLAYER','test'),('scale_x','1','test'),('scale_y','1','test'),('scale_z','1','test'),('direction_x','0','test'),('direction_y','0','test'),('direction_z','1','test')",
        "INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + STAGE + "','NORMAL',1,0,'TEST')"));
    for (String rank : List.of("SS", "S", "A", "B", "C", "D")) {
      rows.add("INSERT OR IGNORE INTO stage_settlement_rule VALUES('RuleGuard','NORMAL','"
          + rank + "','" + ruleXml + "','test')");
    }
    return rows;
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static long countRows(Database db, String table) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement();
        var rs = s.executeQuery("SELECT count(*) FROM " + table)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
