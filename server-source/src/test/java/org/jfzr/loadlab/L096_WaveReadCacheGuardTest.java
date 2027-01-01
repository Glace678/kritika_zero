/* 【模块职责】实弹验证 L096_WaveReadCacheGuard 启动期快速失败、语义等价性、8x25 Netty EventLoop 并发零开库与离房零残留。
 * 【上游入口与下游输出】独立运行 main 入口，基于真实 SQLite Database、StageInfoDao、QuestDao 与 DefaultEventLoopGroup 对比基线与胶囊路径。
 * 【线程模型与不变量】所有测试文件位于临时目录并自动清理；8 条 Netty EventLoop 并发触发 200 房间压测并断言胶囊零 Database.open()。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整压测规模、延迟门禁或核验用例时保持基线与胶囊在相同并发写争用下公平对比。
 */

package org.jfzr.loadlab;

import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoop;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L096_WaveReadCacheGuard;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class L096_WaveReadCacheGuardTest {
  private static final String STAGE_ID = "L096CacheStage";
  private static final String SECTOR_ID = "Sector01";
  private static final String EVENT_ID = "LocEvt01";
  private static final String QUEST_ACTIVE_ID = "Q_L096_WAVE_ACTIVE";
  private static final String QUEST_COMPLETABLE_ID = "Q_L096_WAVE_COMPLETABLE";
  private static final String QUEST_DONE_ID = "Q_L096_WAVE_DONE";
  private static final int EVENT_LOOP_COUNT = 8;
  private static final int ROOMS_PER_LOOP = 25;
  private static final int TOTAL_ROOMS = EVENT_LOOP_COUNT * ROOMS_PER_LOOP;

  private L096_WaveReadCacheGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l096-wave-read-cache-test-");
    try {
      Fixture fixture = createFixture(tempRoot);
      try {
        verifyStartupFailFastOnSqlMismatch(fixture);
        verifySemanticEquivalenceWithProductionPaths(fixture);
        verifyNettyEventLoopZeroDbOpenAndLatencyUnderContention(fixture);
      } finally {
        fixture.db.close();
      }
      System.out.println("L096_WAVE_READ_CACHE_GUARD_TEST all scenarios passed");
    } finally {
      deleteTree(tempRoot);
    }
  }

  private record Fixture(
      Path resources,
      Database db,
      WaveSpawner.View waveView,
      StageInfoDao stageInfoDao,
      QuestDao questDao,
      StageGraph.LocationEffect locationEvent) {}

  private static Fixture createFixture(Path root) throws Exception {
    Path resources = root.resolve("res");
    Path stageDir = resources.resolve("Common/Database/Stage");
    Path npcDir = resources.resolve("Common/Database/NpcList");
    Files.createDirectories(stageDir);
    Files.createDirectories(npcDir);

    Files.writeString(
        stageDir.resolve("L096CacheStage.xml"),
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="L096CacheStage"/><StageType value="STAGE"/><StartingSectorId value="Sector01"/>
          <StartingPosition value="(0,0)"/><Level value="1"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="Sector01"/><SectorPath value="/Test/L096S1"/><SectorCenterPosition value="(0,0,0)"/>
              <PopInfos>
                <item type="Apple::Sdb::SectorInfo::PopInfo">
                  <NpcId value="TestMob"/><Position value="(2,0)"/><Direction value="(0,0,1)"/>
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
          </Sectors>
        </item></Stage></allm>
        """);

    Files.writeString(
        resources.resolve("Common/Database/StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/L096CacheStage.xml\"/></StageList></allm>");
    Files.writeString(
        npcDir.resolve("TestMob.xml"),
        "<allm><Npc>"
            + "<item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "<item><Id value=\"LocMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item>"
            + "</Npc></allm>");

    Path dbPath = root.resolve("l096_wave_cache.db");
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    db.applySchema();
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, Level TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS LocationConditionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Position TEXT, Range TEXT, UserCount TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS CreateMonsterInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      stmt.execute("INSERT INTO StageInfo VALUES(1,'L096CacheStage','STAGE','Sector01','(0,0)','1')");
      stmt.execute("INSERT INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(0,0,0)','/Test/L096S1','false')");
      stmt.execute("INSERT INTO SectorSpecificEventInfo VALUES(1,'Sector','1','0','LocEvt01','ENTER_LOCATION','0')");
      stmt.execute("INSERT INTO LocationConditionInfo VALUES(1,'SectorSpecificEventInfo','1','0','(10,10)','(4,4)','1')");
      stmt.execute("INSERT INTO CreateMonsterInfo VALUES(1,'SectorSpecificEventInfo','1','0','LocMob','(10,10)','(0,0,1)','')");
      stmt.execute("INSERT INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      stmt.execute("INSERT INTO Npc VALUES(2,'','LocMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      stmt.execute("INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'l096_tester','hash','tencent')");
      try (PreparedStatement insertChar =
          conn.prepareStatement(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia)"
                  + " VALUES(?,1,?,?,1,60,0,0,0)")) {
        insertChar.setLong(1, 1001L);
        insertChar.setInt(2, 0);
        insertChar.setString(3, "L096Hero1001");
        insertChar.addBatch();
        insertChar.setLong(1, 990001L);
        insertChar.setInt(2, 1);
        insertChar.setString(3, "L096BgWriter");
        insertChar.addBatch();
        for (int i = 0; i < TOTAL_ROOMS; i++) {
          insertChar.setLong(1, 20001L + i);
          insertChar.setInt(2, 2 + i);
          insertChar.setString(3, "L096RoomHero" + i);
          insertChar.addBatch();
        }
        insertChar.executeBatch();
      }
    }

    NpcClassifier.bindSources(resources.toString(), db);
    UniversalStageCatalog catalog = UniversalStageCatalog.load(resources);
    WaveSpawner.View waveView = new WaveSpawner.View(catalog);
    StageInfoDao stageInfoDao = new StageInfoDao(db, waveView);
    QuestDao questDao = new QuestDao(db);
    StageGraph.LocationEffect event = catalog.sector(STAGE_ID, SECTOR_ID).locations().get(0);
    return new Fixture(resources, db, waveView, stageInfoDao, questDao, event);
  }

  private static void verifyStartupFailFastOnSqlMismatch(Fixture fixture) throws Exception {
    L096_WaveReadCacheGuard uninitialized = new L096_WaveReadCacheGuard();
    expectThrows(
        IllegalStateException.class,
        () -> uninitialized.lookupVerifiedLocation(STAGE_ID, SECTOR_ID, fixture.locationEvent, 10.0, 10.0),
        "lookup before preload must fail fast");

    // 1. Missing LocationConditionInfo must fail fast
    try (Connection conn = fixture.db.open(); Statement s = conn.createStatement()) {
      s.execute("DELETE FROM LocationConditionInfo WHERE row_id=1");
    }
    L096_WaveReadCacheGuard guard = new L096_WaveReadCacheGuard();
    expectThrows(
        IllegalStateException.class,
        () -> guard.preloadLocations(fixture.db, fixture.waveView),
        "missing SQL LocationConditionInfo must fail fast");
    require(!guard.isLocationsPreloaded(), "failed preload must not publish partial snapshot");

    // 2. Geometry mismatch must fail fast
    try (Connection conn = fixture.db.open(); Statement s = conn.createStatement()) {
      s.execute("INSERT INTO LocationConditionInfo VALUES(1,'SectorSpecificEventInfo','1','0','(50,50)','(4,4)','1')");
    }
    expectThrows(
        IllegalStateException.class,
        () -> guard.preloadLocations(fixture.db, fixture.waveView),
        "mismatched SQL location geometry must fail fast");

    // Restore valid geometry, corrupt actor table
    try (Connection conn = fixture.db.open(); Statement s = conn.createStatement()) {
      s.execute("UPDATE LocationConditionInfo SET Position='(10,10)', Range='(4,4)' WHERE row_id=1");
      s.execute("UPDATE CreateMonsterInfo SET NpcId='WrongMob' WHERE row_id=1");
    }
    expectThrows(
        IllegalStateException.class,
        () -> guard.preloadLocations(fixture.db, fixture.waveView),
        "mismatched SQL CreateMonsterInfo actor must fail fast");

    // Restore valid actor, add unexpected extra actor row
    try (Connection conn = fixture.db.open(); Statement s = conn.createStatement()) {
      s.execute("UPDATE CreateMonsterInfo SET NpcId='LocMob' WHERE row_id=1");
      s.execute("INSERT INTO CreateMonsterInfo VALUES(2,'SectorSpecificEventInfo','1','1','LocMob','(10,10)','(0,0,1)','')");
    }
    expectThrows(
        IllegalStateException.class,
        () -> guard.preloadLocations(fixture.db, fixture.waveView),
        "unexpected extra SQL CreateMonsterInfo row must fail fast");

    // Restore clean SQL state and verify preload succeeds
    try (Connection conn = fixture.db.open(); Statement s = conn.createStatement()) {
      s.execute("DELETE FROM CreateMonsterInfo WHERE row_id=2");
    }
    int preloaded = guard.preloadLocations(fixture.db, fixture.waveView);
    require(preloaded == 1, "expected 1 preloaded location event, got " + preloaded);
    require(guard.isLocationsPreloaded(), "guard must report preloaded=true");
  }

  private static void verifySemanticEquivalenceWithProductionPaths(Fixture fixture) throws Exception {
    L096_WaveReadCacheGuard guard = new L096_WaveReadCacheGuard();
    guard.preloadLocations(fixture.db, fixture.waveView);

    double[][] probeCoords = {
      {10.0, 10.0},
      {8.0, 12.0},
      {12.0, 8.0},
      {12.01, 10.0},
      {0.0, 0.0},
      {Double.NaN, 10.0},
      {10.0, Double.POSITIVE_INFINITY}
    };
    try (Connection conn = fixture.db.open()) {
      for (double[] xy : probeCoords) {
        List<WaveSpawner.WaveNpc> baseline =
            fixture.stageInfoDao.verifiedLocation(
                conn, STAGE_ID, SECTOR_ID, fixture.locationEvent, xy[0], xy[1]);
        List<WaveSpawner.WaveNpc> cached =
            guard.lookupVerifiedLocation(STAGE_ID, SECTOR_ID, fixture.locationEvent, xy[0], xy[1]);
        requireSameNpcs(baseline, cached, "coords=(" + xy[0] + "," + xy[1] + ")");
      }
      require(
          guard.lookupVerifiedLocation("UnknownStage", SECTOR_ID, fixture.locationEvent, 10.0, 10.0).isEmpty(),
          "unknown stage must return empty list");
    }

    // Quest state equivalence & live mutation sync
    long charId = 1001L;
    fixture.questDao.upsert(charId, QUEST_ACTIVE_ID, QuestDao.ACCEPTED, 3, "test");
    fixture.questDao.upsert(charId, QUEST_COMPLETABLE_ID, QuestDao.COMPLETABLE, 4, "test");
    fixture.questDao.upsert(charId, QUEST_DONE_ID, QuestDao.COMPLETED, 5, "test");
    fixture.questDao.upsert(charId, "Q_AVAIL", QuestDao.AVAILABLE, 1, "test");

    int warmed = guard.warmCharacterQuests(charId, fixture.questDao);
    require(warmed == 2, "only ACCEPTED and COMPLETABLE should be cached, got " + warmed);

    for (String qid : List.of("", QUEST_ACTIVE_ID, QUEST_COMPLETABLE_ID, QUEST_DONE_ID, "Q_AVAIL", "Q_ABSENT")) {
      boolean baselineActive = baselineQuestActive(fixture.questDao, charId, qid);
      boolean cachedActive = guard.isQuestActive(charId, qid);
      require(
          baselineActive == cachedActive,
          "questActive mismatch for " + qid + ": baseline=" + baselineActive + ", cached=" + cachedActive);
    }

    // Live mutations: accept -> completable -> completed -> giveUp
    guard.onQuestAccepted(charId, "Q_DYNAMIC");
    require(guard.isQuestActive(charId, "Q_DYNAMIC"), "accepted quest must be active");
    require(QuestDao.ACCEPTED.equals(guard.stateOfCached(charId, "Q_DYNAMIC")), "state must be ACCEPTED");

    guard.onQuestCompletable(charId, "Q_DYNAMIC");
    require(guard.isQuestActive(charId, "Q_DYNAMIC"), "completable quest must stay active");
    require(QuestDao.COMPLETABLE.equals(guard.stateOfCached(charId, "Q_DYNAMIC")), "state must be COMPLETABLE");

    guard.onQuestCompleted(charId, "Q_DYNAMIC");
    require(!guard.isQuestActive(charId, "Q_DYNAMIC"), "completed quest must become inactive");

    guard.onQuestAccepted(charId, "Q_ABANDON");
    require(guard.isQuestActive(charId, "Q_ABANDON"), "newly accepted quest must be active");
    guard.onQuestGivenUp(charId, "Q_ABANDON");
    require(!guard.isQuestActive(charId, "Q_ABANDON"), "given-up quest must become inactive");

    // Non-warmed character must not leak entries on stray quest updates
    guard.onQuestAccepted(999999L, "Q_OFFLINE");
    require(!guard.isCharacterWarmed(999999L), "unwarmed character must not be inserted on update");

    guard.evictCharacter(charId);
    require(guard.activeCharacterCount() == 0, "character snapshot must be 0 after eviction");
  }

  private static void verifyNettyEventLoopZeroDbOpenAndLatencyUnderContention(Fixture fixture)
      throws Exception {
    L096_WaveReadCacheGuard guard = new L096_WaveReadCacheGuard();
    guard.preloadLocations(fixture.db, fixture.waveView);

    // Seed 200 rooms (characters 20001..20200): even characters have active quest, odd do not.
    try (Connection conn = fixture.db.open(); WriteTxn tx = new WriteTxn(conn)) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT OR REPLACE INTO character_quest(character_id, quest_id, state, state_num, source)"
                  + " VALUES(?,?,?,?,?)")) {
        for (int i = 0; i < TOTAL_ROOMS; i++) {
          long charId = 20001L + i;
          String state = (i % 2 == 0) ? QuestDao.ACCEPTED : QuestDao.COMPLETED;
          ps.setLong(1, charId);
          ps.setString(2, QUEST_ACTIVE_ID);
          ps.setString(3, state);
          ps.setInt(4, (i % 2 == 0) ? 3 : 5);
          ps.setString(5, "loadlab");
          ps.addBatch();
        }
        ps.executeBatch();
      }
      tx.commit();
    }

    // Warm all 200 characters BEFORE EventLoop combat hotpath (simulating room entry preload)
    for (int i = 0; i < TOTAL_ROOMS; i++) {
      long charId = 20001L + i;
      guard.warmCharacterQuests(charId, fixture.questDao);
    }
    require(guard.activeCharacterCount() == TOTAL_ROOMS, "all 200 rooms must be warmed");

    // Start background SQLite writer simulating high-concurrency dungeon settlement writes
    AtomicBoolean writerRunning = new AtomicBoolean(true);
    AtomicInteger writerCommits = new AtomicInteger();
    Thread writerThread = startContentionWriter(fixture.db, writerRunning, writerCommits);

    DefaultEventLoopGroup group = new DefaultEventLoopGroup(EVENT_LOOP_COUNT);
    try {
      // Wait for writer to begin active transactions
      while (writerCommits.get() < 3) {
        Thread.sleep(1L);
      }

      // Fair JIT warmup on EventLoops before timed measurement
      runEventLoopBenchmark(group, fixture, guard, false);
      runEventLoopBenchmark(group, fixture, guard, true);

      // 1. Baseline run on 8 EventLoops x 25 rooms using synchronous Database.open()
      BenchResult baseline = runEventLoopBenchmark(group, fixture, guard, false);

      // 2. Guarded capsule run on 8 EventLoops x 25 rooms using pure in-memory L096_WaveReadCacheGuard
      BenchResult guarded = runEventLoopBenchmark(group, fixture, guard, true);

      System.out.printf(
          Locale.ROOT,
          "L096_BENCH (8 EventLoops x 25 rooms = %d rooms, bgCommits=%d):%n"
              + "  BASELINE: dbOpens=%d, p50=%.3fms, p99=%.3fms, max=%.3fms%n"
              + "  GUARDED : dbOpens=%d, p50=%.3fms, p99=%.3fms, max=%.3fms%n",
          TOTAL_ROOMS,
          writerCommits.get(),
          baseline.dbOpenCount,
          baseline.p50Ms,
          baseline.p99Ms,
          baseline.maxMs,
          guarded.dbOpenCount,
          guarded.p50Ms,
          guarded.p99Ms,
          guarded.maxMs);

      require(baseline.dbOpenCount == TOTAL_ROOMS * 2, "baseline must execute 2 DB opens per room");
      require(guarded.dbOpenCount == 0, "guarded hotpath must execute strictly 0 Database.open() calls");
      require(
          Arrays.equals(baseline.locationSizes, guarded.locationSizes),
          "guarded location results must match baseline across all 200 rooms");
      require(
          Arrays.equals(baseline.questStates, guarded.questStates),
          "guarded questActive results must match baseline across all 200 rooms");
      require(
          guarded.p99Ms < 0.5,
          String.format(Locale.ROOT, "guarded p99 %.3fms exceeded 0.5ms budget", guarded.p99Ms));
    } finally {
      writerRunning.set(false);
      writerThread.join(3_000L);
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    // Room exit cleanup: all 200 rooms leave, verify 0 active character residue
    for (int i = 0; i < TOTAL_ROOMS; i++) {
      guard.evictCharacter(20001L + i);
    }
    L096_WaveReadCacheGuard.ResidueAudit audit = guard.auditResidue();
    require(audit.activeCharacters() == 0, "activeCharacters must be 0 after all rooms exit");
    require(audit.totalActiveQuests() == 0, "totalActiveQuests must be 0 after all rooms exit");
    require(audit.preloadedLocations() == 1, "static preloadedLocations must remain intact");
  }

  private record BenchResult(
      int dbOpenCount,
      double p50Ms,
      double p99Ms,
      double maxMs,
      int[] locationSizes,
      boolean[] questStates) {}

  private static BenchResult runEventLoopBenchmark(
      DefaultEventLoopGroup group,
      Fixture fixture,
      L096_WaveReadCacheGuard guard,
      boolean useGuard)
      throws Exception {
    long[] latenciesNanos = new long[TOTAL_ROOMS];
    int[] locationSizes = new int[TOTAL_ROOMS];
    boolean[] questStates = new boolean[TOTAL_ROOMS];
    AtomicInteger dbOpens = new AtomicInteger();
    AtomicReference<Throwable> error = new AtomicReference<>();
    CountDownLatch ready = new CountDownLatch(EVENT_LOOP_COUNT);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(EVENT_LOOP_COUNT);

    for (int loopIdx = 0; loopIdx < EVENT_LOOP_COUNT; loopIdx++) {
      int shardIndex = loopIdx;
      EventLoop loop = group.next();
      loop.execute(() -> {
        ready.countDown();
        try {
          start.await(5, TimeUnit.SECONDS);
          for (int r = 0; r < ROOMS_PER_LOOP; r++) {
            int roomIdx = shardIndex * ROOMS_PER_LOOP + r;
            long charId = 20001L + roomIdx;
            long t0 = System.nanoTime();
            if (useGuard) {
              List<WaveSpawner.WaveNpc> actors =
                  guard.lookupVerifiedLocation(STAGE_ID, SECTOR_ID, fixture.locationEvent, 10.0, 10.0);
              boolean active = guard.isQuestActive(charId, QUEST_ACTIVE_ID);
              locationSizes[roomIdx] = actors.size();
              questStates[roomIdx] = active;
            } else {
              List<WaveSpawner.WaveNpc> actors;
              try (Connection conn = fixture.db.open()) {
                dbOpens.incrementAndGet();
                actors =
                    fixture.stageInfoDao.verifiedLocation(
                        conn, STAGE_ID, SECTOR_ID, fixture.locationEvent, 10.0, 10.0);
              }
              dbOpens.incrementAndGet();
              boolean active = baselineQuestActive(fixture.questDao, charId, QUEST_ACTIVE_ID);
              locationSizes[roomIdx] = actors.size();
              questStates[roomIdx] = active;
            }
            latenciesNanos[roomIdx] = System.nanoTime() - t0;
          }
        } catch (Throwable failure) {
          error.compareAndSet(null, failure);
        } finally {
          done.countDown();
        }
      });
    }

    require(ready.await(5, TimeUnit.SECONDS), "event loops failed to start");
    start.countDown();
    require(done.await(30, TimeUnit.SECONDS), "benchmark timed out");
    if (error.get() != null) {
      throw new AssertionError("Benchmark execution failed", error.get());
    }

    long[] sorted = latenciesNanos.clone();
    Arrays.sort(sorted);
    double p50Ms = sorted[(int) (sorted.length * 0.50)] / 1_000_000.0;
    double p99Ms = sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * 0.99) - 1)] / 1_000_000.0;
    double maxMs = sorted[sorted.length - 1] / 1_000_000.0;
    return new BenchResult(dbOpens.get(), p50Ms, p99Ms, maxMs, locationSizes, questStates);
  }

  private static Thread startContentionWriter(
      Database db, AtomicBoolean running, AtomicInteger commits) {
    Thread writer = new Thread(() -> {
      long seq = 0L;
      while (running.get()) {
        try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn);
            PreparedStatement ps =
                conn.prepareStatement(
                    "INSERT OR REPLACE INTO character_quest(character_id, quest_id, state, state_num, source)"
                        + " VALUES(990001, 'Q_SETTLEMENT_BG', 'ACCEPTED', ?, 'bg-writer')")) {
          ps.setInt(1, (int) (seq++ & 0xFF));
          ps.executeUpdate();
          Thread.sleep(1L);
          tx.commit();
          commits.incrementAndGet();
        } catch (Exception ignored) {
          if (!running.get()) {
            return;
          }
        }
      }
    }, "l096-sqlite-contention-writer");
    writer.setDaemon(true);
    writer.start();
    return writer;
  }

  private static boolean baselineQuestActive(QuestDao questDao, long characterId, String questId) {
    if (questId.isEmpty()) {
      return true;
    }
    String state = questDao.stateOf(characterId, questId);
    return QuestDao.ACCEPTED.equals(state) || QuestDao.COMPLETABLE.equals(state);
  }

  private static void requireSameNpcs(
      List<WaveSpawner.WaveNpc> expected, List<WaveSpawner.WaveNpc> actual, String context) {
    require(
        expected.size() == actual.size(),
        context + ": size mismatch expected=" + expected.size() + ", actual=" + actual.size());
    for (int i = 0; i < expected.size(); i++) {
      WaveSpawner.WaveNpc a = expected.get(i);
      WaveSpawner.WaveNpc b = actual.get(i);
      require(
          a.npcId.equals(b.npcId) && Float.compare(a.x, b.x) == 0 && Float.compare(a.z, b.z) == 0
              && a.action.equals(b.action),
          context + ": WaveNpc mismatch at index " + i);
    }
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        return;
      }
      throw new AssertionError(message + " (unexpected exception: " + thrown + ")", thrown);
    }
    throw new AssertionError(message + " (no exception thrown)");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort temp cleanup
        }
      });
    }
  }
}
