/* 【模块职责】端到端验证 StageWaveRuntime 非 TIME 波次容量恢复与 StageSettlementSync SQLITE_BUSY 令牌归还重试。
 * 【上游入口与下游输出】独立 main 入口，使用真实 GameContext、StageWaveRuntime、StageSettlementSync 与临时 SQLite 验证零卡死与零丢奖。
 * 【线程模型与不变量】所有测试在临时目录隔离运行，支持 200 房间并发压测，结束后清理资源与临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更波次重评估或结算重试逻辑后运行本测试及 L096_WaveAndSettlementGuardTest。
 */

package org.jfzr.loadlab;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L096_WaveAndSettlementIntegrationTest {
  private static final String WAVE_STAGE = "L096WaveStage";
  private static final String BOSS_STAGE = "L096BossStage";
  private static final String NO_RULE_STAGE = "L096NoRuleStage";
  private static final int ROOM_COUNT = 200;

  private L096_WaveAndSettlementIntegrationTest() {}

  public static void main(String[] args) throws Exception {
    verifyWaveCapacityRecoveryAnd200RoomConcurrency();
    verifySettlementSqliteBusyRetryAnd200ConcurrentClears();
    System.out.println("PASS: L096_WaveAndSettlementIntegrationTest (0 wave deadlocks, 0 lost/duplicate rewards)");
  }

  private static void verifyWaveCapacityRecoveryAnd200RoomConcurrency() throws Exception {
    Path root = Files.createTempDirectory("l096-wave-int-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("wave.db");
    GameContext ctx = null;
    Database db = null;
    try {
      writeWaveResources(resources);
      db = new Database(dbPath.toString(), SoloBalance.VANILLA);
      db.applySchema();
      seedWaveDb(db);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(buildConfig(dbPath, resources.toString(), SoloBalance.VANILLA), db);

      runSingleRoomWaveRecovery(ctx, "run-single-001");
      runConcurrent200RoomWaveRecovery(ctx);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      NpcClassifier.bindDatabase(null);
      deleteRecursively(root);
    }
  }

  private static void runSingleRoomWaveRecovery(GameContext ctx, String runId) {
    var channel = new EmbeddedChannel();
    try {
      Session session = createWaveSession(channel, runId);
      var room = session.stageRoom();
      var combat = room.combat();
      var waves = room.waves();
      waves.bind(session, ctx.stageInfos().catalog(), System.nanoTime());

      int initialSerial = combat.baseSerial(0);
      session.questNpc(initialSerial, "InitMob");
      combat.noteFrame(session, 0, 0xF704,
          StageCombatState.buildCreatePopInfoNpc(0, initialSerial, session.playerSerial(), 100, 100));

      // 场上活怪=1 达到 MaxMonsterCountInSector=1，请求波次 Key(0,0) 应被 NO_CAPACITY 拒绝并登记待重评估
      waves.handle(ctx, session, waveRequestPacket(0, 0));
      List<Integer> rejectedOps = drainOpcodes(channel);
      require(rejectedOps.contains(0x211C) && !rejectedOps.contains(0xF8EC),
          "expected 0x211C failure when room is at maxActive, got " + rejectedOps);
      require(waves.blocksClear(session, combat.defeatedWaveNpcCounts(session)),
          "blocksClear must stay true while deferred wave is uncommitted");

      // 击杀初始怪释放容量：onMonsterDeath 不应提前清区，而是触发事件循环重评估刷出 WaveMob
      session.combatMonsterHp(initialSerial, 0);
      require(!combat.onMonsterDeath(session, initialSerial),
          "killing initial mob must not clear sector before deferred wave spawns");
      channel.runPendingTasks();

      List<Integer> recoveredOps = drainOpcodes(channel);
      require(recoveredOps.contains(0x6D54) && recoveredOps.contains(0xF8EC),
          "deferred wave must spawn 0x6D54 and emit 0xF8EC after monster death, got " + recoveredOps);
      int waveSerial = combat.monsterSerials().keySet().stream()
          .filter(serial -> serial != initialSerial && "WaveMob".equals(session.questNpcId(serial)))
          .findFirst()
          .orElseThrow(() -> new AssertionError("WaveMob serial missing after deferred reevaluation"));

      // 击杀新刷出的 WaveMob 后，blocksClear 解除并正常清区开门
      session.combatMonsterHp(waveSerial, 0);
      require(combat.onMonsterDeath(session, waveSerial),
          "killing spawned WaveMob must clear sector");
      require(!waves.blocksClear(session, combat.defeatedWaveNpcCounts(session)),
          "blocksClear must become false after wave cleared");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void runConcurrent200RoomWaveRecovery(GameContext ctx) throws Exception {
    int workers = Math.min(16, Math.max(4, Runtime.getRuntime().availableProcessors() * 2));
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger deadlocks = new AtomicInteger();
    AtomicInteger cleared = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(ROOM_COUNT);
    try {
      for (int i = 0; i < ROOM_COUNT; i++) {
        String runId = "run-swarm-wave-" + i;
        futures.add(pool.submit(() -> {
          start.await();
          try {
            runSingleRoomWaveRecovery(ctx, runId);
            cleared.incrementAndGet();
          } catch (Throwable failure) {
            deadlocks.incrementAndGet();
            throw failure;
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
      require(deadlocks.get() == 0, "expected 0 wave deadlocks across 200 rooms, got " + deadlocks.get());
      require(cleared.get() == ROOM_COUNT, "expected all 200 rooms to clear, got " + cleared.get());
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void verifySettlementSqliteBusyRetryAnd200ConcurrentClears() throws Exception {
    Path root = Files.createTempDirectory("l096-settle-int-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("settle.db");
    SoloBalance solo = SoloBalance.VANILLA;
    GameContext ctx = null;
    Database db = null;
    try {
      writeSettlementResources(resources);
      db = new Database(dbPath.toString(), solo);
      seedSettlementDb(db);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(buildConfig(dbPath, resources.toString(), solo), db);
      var sync = new StageSettlementSync(ctx);

      verifySingleTransientBusyRecovery(ctx, sync, db, dbPath);
      verifyConfigErrorNeverReleasesClaim(ctx, sync);
      verify200ConcurrentSettlementsUnderBusyContention(ctx, sync, db, dbPath);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      NpcClassifier.bindDatabase(null);
      deleteRecursively(root);
    }
  }

  private static void verifySingleTransientBusyRecovery(
      GameContext ctx, StageSettlementSync sync, Database db, Path dbPath) throws Exception {
    var channel = new EmbeddedChannel();
    try {
      Session session = createBossClearedSession(ctx, channel, BOSS_STAGE, "run-busy-single");
      StageCombatState combat = session.stageRoom().combat();
      long claim = combat.reserveSettlement(combat.settlementEpoch());
      require(claim >= 0, "initial settlement reserve must succeed");

      // 注入瞬态 SQLITE_BUSY：首次 open 必须失败、不下发 CLEAR、归还 claim 并调度退避重试
      try (Connection c = db.open(); Statement s = c.createStatement()) {
        s.execute("CREATE TRIGGER inject_l096_busy BEFORE INSERT ON stage_settlement_run "
            + "BEGIN SELECT RAISE(ABORT, '[SQLITE_BUSY] The database file is locked'); END");
      }
      try {
        sync.open(session);
        require(drainOpcodes(channel).isEmpty(),
            "first busy attempt must not emit CLEAR or 3695");
        require(countWhere(db, "stage_settlement_run", "run_id='run-busy-single'") == 0,
            "first busy attempt must roll back cleanly");
        require(channel.runScheduledPendingTasks() >= 0,
            "transient SQLITE_BUSY must schedule an event-loop retry");
      } finally {
        try (Connection c = db.open(); Statement s = c.createStatement()) {
          s.execute("DROP TRIGGER IF EXISTS inject_l096_busy");
        }
      }

      // 故障恢复后推进事件循环定时重试：令牌被重新领用，结算成功且仅下发一次 CLEAR
      List<Integer> ops = new ArrayList<>(drainOpcodes(channel));
      long deadline = System.currentTimeMillis() + 5000L;
      while (!ops.contains(StageSettlementCodec.CLEAR) && System.currentTimeMillis() < deadline) {
        channel.runScheduledPendingTasks();
        channel.runPendingTasks();
        ops.addAll(drainOpcodes(channel));
        if (!ops.contains(StageSettlementCodec.CLEAR)) {
          Thread.sleep(20L);
        }
      }
      long clearCount = ops.stream().filter(op -> op == StageSettlementCodec.CLEAR).count();
      require(clearCount == 1, "expected exactly 1 CLEAR packet after busy recovery, got " + clearCount);
      require(countWhere(db, "stage_settlement_run", "run_id='run-busy-single'") == 1,
          "expected exactly 1 committed settlement row for run-busy-single");
      require(combat.reserveSettlement(combat.settlementEpoch()) < 0,
          "completed settlement must not allow duplicate reserve");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyConfigErrorNeverReleasesClaim(GameContext ctx, StageSettlementSync sync) {
    var channel = new EmbeddedChannel();
    try {
      Session session = createBossClearedSession(ctx, channel, NO_RULE_STAGE, "run-config-err");
      StageCombatState combat = session.stageRoom().combat();
      long claim = combat.reserveSettlement(combat.settlementEpoch());
      require(claim >= 0, "config error test must reserve initial claim");

      sync.open(session);
      List<Integer> ops = drainOpcodes(channel);
      require(ops.contains(3695) && !ops.contains(StageSettlementCodec.CLEAR),
          "RewardConfigurationException must emit 3695 only, got " + ops);
      require(combat.reserveSettlement(claim) < 0,
          "RewardConfigurationException must NOT return claim token");
      require(channel.runScheduledPendingTasks() < 0,
          "RewardConfigurationException must NOT schedule any retry");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verify200ConcurrentSettlementsUnderBusyContention(
      GameContext ctx, StageSettlementSync sync, Database db, Path dbPath) throws Exception {
    int workers = Math.min(16, Math.max(4, Runtime.getRuntime().availableProcessors() * 2));
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger lost = new AtomicInteger();
    AtomicInteger duplicates = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(ROOM_COUNT);

    // 并发期间穿插短暂 EXCLUSIVE 写锁脉冲制造真实 SQLITE_BUSY 争用
    Thread busyInjector = new Thread(() -> {
      try (Connection locker = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
          Statement st = locker.createStatement()) {
        start.await();
        for (int pulse = 0; pulse < 3; pulse++) {
          try {
            st.execute("BEGIN EXCLUSIVE");
            Thread.sleep(60L);
            st.execute("ROLLBACK");
          } catch (Exception ignored) {
            try {
              st.execute("ROLLBACK");
            } catch (Exception ignoredRollback) {
            }
          }
          Thread.sleep(20L);
        }
      } catch (Exception ignored) {
      }
    });
    busyInjector.start();

    try {
      for (int i = 0; i < ROOM_COUNT; i++) {
        String runId = "run-swarm-settle-" + i;
        futures.add(pool.submit(() -> {
          var channel = new EmbeddedChannel();
          try {
            Session session = createBossClearedSession(ctx, channel, BOSS_STAGE, runId);
            StageCombatState combat = session.stageRoom().combat();
            long claim = combat.reserveSettlement(combat.settlementEpoch());
            require(claim >= 0, "reserve must succeed for " + runId);
            start.await();
            sync.open(session);

            List<Integer> ops = new ArrayList<>(drainOpcodes(channel));
            long deadline = System.currentTimeMillis() + 10_000L;
            while (!ops.contains(StageSettlementCodec.CLEAR) && System.currentTimeMillis() < deadline) {
              channel.runScheduledPendingTasks();
              channel.runPendingTasks();
              ops.addAll(drainOpcodes(channel));
              if (!ops.contains(StageSettlementCodec.CLEAR)) {
                Thread.sleep(15L);
              }
            }
            long clears = ops.stream().filter(op -> op == StageSettlementCodec.CLEAR).count();
            if (clears == 0) {
              lost.incrementAndGet();
            } else if (clears > 1) {
              duplicates.incrementAndGet();
            }
          } finally {
            channel.finishAndReleaseAll();
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
      busyInjector.join(5000L);

      long rows = countWhere(db, "stage_settlement_run", "run_id LIKE 'run-swarm-settle-%'");
      require(lost.get() == 0, "expected 0 lost settlements across 200 concurrent clears, got " + lost.get());
      require(duplicates.get() == 0, "expected 0 duplicate CLEAR packets, got " + duplicates.get());
      require(rows == ROOM_COUNT, "expected 200 committed settlement rows, got " + rows);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static Packet waveRequestPacket(int group, int info) {
    byte[] fields = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(group).putInt(info).array();
    var wire = ByteBuffer.allocate(fields.length + 3).order(ByteOrder.LITTLE_ENDIAN);
    wire.put(fields).put((byte) 40);
    int length = org.jfzr.protocol.FrameCodec.HEADER_LEN + wire.capacity();
    var prefix = ByteBuffer.allocate(length - 2).order(ByteOrder.LITTLE_ENDIAN);
    prefix.putShort((short) length)
        .putShort((short) org.jfzr.protocol.FrameCodec.HASH_NETSTREAM)
        .putShort((short) 0x59CB)
        .put(wire.array(), 0, wire.position());
    int checksum = 0;
    for (byte input : prefix.array()) {
      checksum ^= (input & 255) << 8;
      for (int bit = 0; bit < 8; bit++) {
        int polynomial = (checksum & 32768) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ polynomial) & 65535;
      }
    }
    wire.put((byte) (checksum >>> 8)).put((byte) checksum);
    return new Packet(0x59CB, wire.array());
  }

  private static Session createWaveSession(EmbeddedChannel channel, String runId) {
    var session = new Session("wave-" + runId, channel, Stage.GAME);
    session.characterId(1);
    session.playerSerial(77);
    session.dungeonRunId(runId);
    session.dungeonDifficulty(1);
    session.currentStage(WAVE_STAGE);
    session.combatSector("Sector01");
    session.combatBossSector(false);
    session.villageEntry(false);
    session.stageRoom().combat().noteFrame(session, 0, 0x1DD9,
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(77).array());
    return session;
  }

  private static Session createBossClearedSession(
      GameContext ctx, EmbeddedChannel channel, String stageId, String runId) {
    var session = new Session("boss-" + runId, channel, Stage.GAME);
    session.characterId(1);
    session.playerSerial(7001);
    session.dungeonRunId(runId);
    session.dungeonDifficulty(1);
    session.currentStage(stageId);
    session.combatSector("SectorBoss");
    session.combatBossSector(true);
    session.villageEntry(false);
    session.stageRoom().waves().bind(session, ctx.stageInfos().catalog(), System.nanoTime());
    StageCombatState combat = session.stageRoom().combat();
    combat.setBossSerial(9901);
    require(combat.onMonsterDeath(session, 9901), "boss death must publish settlement for " + runId);
    return session;
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    List<Integer> ops = new ArrayList<>();
    Object outbound;
    while ((outbound = channel.readOutbound()) != null) {
      if (outbound instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            ops.add(buf.getUnsignedShortLE(4));
          }
        } finally {
          buf.release();
        }
      }
    }
    return ops;
  }

  private static void writeWaveResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/" + WAVE_STAGE + ".xml"),
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="L096WaveStage"/><StageType value="STAGE"/><StartingSectorId value="Sector01"/>
        <StartingPosition value="(0,0)"/><Level value="1"/><MaxMonsterCountInSector value="1"/>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="Sector01"/><SectorPath value="/Test/WaveS1"/><SectorCenterPosition value="(0,0,0)"/>
            <IsBossSector value="false"/>
            <AdditionalNpcPopInfos>
              <item type="Apple::Sdb::SectorInfo::AdditionalNpcPopInfo">
                <Condition>
                  <ActivateDelay value="0"/><MinSectorTime value="0"/><MaxNpcCount value="-1"/>
                  <StartEventTypeOfActivateDelay value="NONE"/>
                </Condition>
                <PopGroupInfos>
                  <item>
                    <RateValue value="1.0"/>
                    <PopInfos>
                      <item type="Apple::Sdb::SectorInfo::PopInfo"><NpcId value="WaveMob"/><Position value="(5,5)"/><Direction value="(0,0,1)"/></item>
                    </PopInfos>
                  </item>
                </PopGroupInfos>
              </item>
            </AdditionalNpcPopInfos>
          </item>
        </Sectors></item></Stage></allm>
        """);
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/" + WAVE_STAGE + ".xml\"/></StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/WaveMobs.xml"),
        "<allm><Npc>"
            + "<item><Id value=\"InitMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "<item><Id value=\"WaveMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "</Npc></allm>");
  }

  private static void seedWaveDb(Database db) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
      s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
      s.execute("INSERT INTO StageInfo(row_id,Id,StageType,StartingSectorId,StartingPosition,Level) VALUES(1,'" + WAVE_STAGE + "','STAGE','Sector01','(0,0)','1')");
      s.execute("INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,SectorCenterPosition,SectorPath,IsBossSector) VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','/Test/WaveS1','false')");
      s.execute("INSERT INTO Npc VALUES(1,'','InitMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT INTO Npc VALUES(2,'','WaveMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT INTO npc_vital_default VALUES('InitMob',0,100,1.0,0.0),('WaveMob',0,120,1.0,0.0)");
    }
  }

  private static void writeSettlementResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(dbDir.resolve("Stage/" + BOSS_STAGE + ".xml"),
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="L096BossStage"/><StageType value="STAGE"/><StartingSectorId value="SectorBoss"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Difficulties>
          <item><key value="NORMAL"/><value/></item>
          <item><key value="CHALLENGE"/><value/></item>
        </Difficulties>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="SectorBoss"/><SectorPath value="/Test/Boss"/><SectorCenterPosition value="(0,0,0)"/>
            <IsBossSector value="true"/>
          </item>
        </Sectors></item></Stage></allm>
        """);
    Files.writeString(dbDir.resolve("Stage/" + NO_RULE_STAGE + ".xml"),
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="L096NoRuleStage"/><StageType value="STAGE"/><StartingSectorId value="SectorBoss"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Difficulties><item><key value="NORMAL"/><value/></item></Difficulties>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="SectorBoss"/><SectorPath value="/Test/NoRule"/><SectorCenterPosition value="(0,0,0)"/>
            <IsBossSector value="true"/>
          </item>
        </Sectors></item></Stage></allm>
        """);
    Files.writeString(dbDir.resolve("StageList.xml"),
        "<allm><StageList>"
            + "<item type=\"resource\" value=\"/Database/Stage/" + BOSS_STAGE + ".xml\"/>"
            + "<item type=\"resource\" value=\"/Database/Stage/" + NO_RULE_STAGE + ".xml\"/>"
            + "</StageList></allm>");
    Files.writeString(dbDir.resolve("NpcList/Boss.xml"),
        "<allm><Npc><item><Id value=\"TestBoss\"/><RaceId value=\"MONSTER\"/><Rank value=\"BOSS\"/></item></Npc></allm>");
  }

  private static void seedSettlementDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      StageSettlementMigration.createSettlementTables(s);
      for (String sql : List.of(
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
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)",
          "CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))",
          "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, run_id))",
          "CREATE TABLE IF NOT EXISTS p4_daily_mission(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, accepted_at INTEGER NOT NULL, claimed_at INTEGER, points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))",
          "CREATE TABLE IF NOT EXISTS p4_daily_counter(owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, target TEXT NOT NULL, count INTEGER NOT NULL, PRIMARY KEY(owner, mission, period, target))",
          "CREATE TABLE IF NOT EXISTS p4_daily_evidence(owner INTEGER NOT NULL, event_id TEXT NOT NULL, PRIMARY KEY(owner, event_id))",
          "CREATE TABLE IF NOT EXISTS StageRewardGoldElement(row_id INTEGER PRIMARY KEY, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
          "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)")) {
        s.execute(sql);
      }
      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1')");
      s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(10,1000),(11,2000)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
      s.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0'),(2,'CHALLENGE','0','0')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + BOSS_STAGE + "','STAGE','SectorBoss','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','L096Rule','(8,12)','','','(18,0,0)')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'" + NO_RULE_STAGE + "','STAGE','SectorBoss','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','MissingRule','(8,12)','','','(18,0,0)')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','SectorBoss','(0,0,0)','/Test/Boss','true','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','SectorBoss','(0,0,0)','/Test/NoRule','true','')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + BOSS_STAGE + "','NORMAL'),('" + BOSS_STAGE + "','CHALLENGE'),('" + NO_RULE_STAGE + "','NORMAL')");
      String goldRuleXml = """
          <Reward><RandomDropInfo><DropCount value="1"/><DropNothingProbability value="0"/>
          <Gold><Probability value="1"/><AmountRange value="(25,25)"/></Gold>
          <Equipable><Probability value="0"/></Equipable><DropInfos/></RandomDropInfo></Reward>
          """;
      for (String rank : List.of("SS", "S", "A", "B", "C", "D")) {
        s.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('L096Rule','NORMAL','"
            + rank + "','" + goldRuleXml + "','test')");
      }
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
      s.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL',2,'SHARED')");
      s.execute("INSERT OR IGNORE INTO ItemInfo VALUES(1,'" + org.jfzr.balance.EnhanceService.MATERIAL + "','MATERIAL',999,0,'COMMON',0.0)");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'l096_user','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'L096Hero',1,10,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + BOSS_STAGE + "','NORMAL',1,0,'TEST'),(1,'" + NO_RULE_STAGE + "','NORMAL',2,0,'TEST')");
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resources, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resources, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static long countWhere(Database db, String table, String where) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement();
        var rs = s.executeQuery("SELECT COUNT(*) FROM " + table + " WHERE " + where)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L096 integration check failed: " + message);
    }
  }
}
