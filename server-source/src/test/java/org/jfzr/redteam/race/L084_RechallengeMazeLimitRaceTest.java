// 【模块职责】验证 EXTRA-2 重挑战迷宫越级拦截（8 参 verifyEntry）及 0xBDD4 与 0xD20F 32 线程混合并发互斥。
// 【上游入口与下游输出】独立 main 入口驱动 L084_RechallengeMazeLimitGuard、ParallelMazeRules 与 StageEntryResourceTxn；输出实测断言日志。
// 【线程模型与不变量】并发用例采用 32 线程 CyclicBarrier 同步齐射，隔离临时 SQLite 与合成迷宫资源，结束后清理临时目录与静态绑定。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持未解锁第 5 层拒绝、已解锁第 5 层放行、32 线程峰值并发 == 1 与资源仅扣减 1 次的核心断言。

package org.jfzr.redteam.race;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L084_RechallengeMazeLimitGuard;
import org.jfzr.redteam.guards.L084_RechallengeMazeLimitGuard.EntryChannel;
import org.jfzr.redteam.guards.L084_RechallengeMazeLimitGuard.UnifiedEntryLease;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;

public final class L084_RechallengeMazeLimitRaceTest {
  private static final int THREADS = 32;
  private static final int MUTEX_ROUNDS = 20;
  private static final String STAGE_MAZE = "TestParallelMaze";
  private static final String STAGE_NORMAL = "TestNormalStage";
  private static final String TICKET_ID = "Item_Maze_Ticket_05";

  private L084_RechallengeMazeLimitRaceTest() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l084-maze-limit-race-");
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
      try (GameContext ctx = openGameContext(config, db, view)) {
        seedFixtureData(ctx);
        StageReferences.Maze maze = ctx.stageInfos().catalog().references().maze();
        check(maze != null && maze.steps().contains(5), "Synthetic maze must configure step 5");
        testExtra2BaselineAndStepUnlockGuard(ctx, maze);
        test32ThreadMixedEntryMutexSharedSession();
        test32ThreadMixedEntryMutexMultiSessionSameChar();
        test32ThreadMixedEntryWithSqliteResourceAndEventLimit(ctx, maze);
      }
      System.out.println("L084_RECHALLENGE_MAZE_LIMIT_RACE_TEST OK");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursive(tempRoot);
    }
  }

  private static void testExtra2BaselineAndStepUnlockGuard(
      GameContext ctx, StageReferences.Maze maze) throws Exception {
    ParallelMazeRules.EntryCheck legacy6Arg =
        ParallelMazeRules.verifyEntry(maze, STAGE_MAZE, 5, 0, false, 1000L);
    check(legacy6Arg.allowed(), "[EXTRA-2 BASELINE] 6-arg verifyEntry reproduces step=5 bypass");

    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session lockedSession = makeSession(1, 1, STAGE_MAZE, 5, ch);
      ParallelMazeRules.EntryCheck blocked =
          L084_RechallengeMazeLimitGuard.verifyRechallengeMaze(
              ctx, lockedSession, 1, STAGE_MAZE, maze);
      check(!blocked.allowed(), "[EXTRA-2 GUARD] locked step 5 must be rejected");
      check(
          blocked.reason().contains("exceeds unlocked limit"),
          "[EXTRA-2 GUARD] expected unlocked limit reason, got " + blocked.reason());

      execSql(
          ctx,
          "INSERT OR REPLACE INTO party_maze_progress(character_id, max_unlocked_step, updated_at)"
              + " VALUES(1, 5, 1000)");
      ParallelMazeRules.EntryCheck allowedParty =
          L084_RechallengeMazeLimitGuard.verifyRechallengeMaze(
              ctx, lockedSession, 1, STAGE_MAZE, maze);
      check(
          allowedParty.allowed() && allowedParty.verifiedStep() == 5,
          "[EXTRA-2 GUARD] unlocked step 5 via party_maze_progress must pass, got " + allowedParty);

      execSql(
          ctx,
          "INSERT OR REPLACE INTO p12_progression_state"
              + "(character_id, state_key, state_value, level_value, updated_at)"
              + " VALUES(2, 'parallel_maze_unlocked_step', '" + STAGE_MAZE + "', 5, 1000)");
      Session progSession = makeSession(2, 2, STAGE_MAZE, 5, ch);
      ParallelMazeRules.EntryCheck allowedProg =
          L084_RechallengeMazeLimitGuard.verifyRechallengeMaze(
              ctx, progSession, 2, STAGE_MAZE, maze);
      check(
          allowedProg.allowed() && allowedProg.verifiedStep() == 5,
          "[EXTRA-2 GUARD] unlocked step 5 via p12_progression_state must pass");

      ParallelMazeRules.EntryCheck lowPower =
          L084_RechallengeMazeLimitGuard.verifyRechallengeMaze(
              ctx.database(), maze, STAGE_MAZE, 1, 6, 50L);
      check(!lowPower.allowed(), "[EXTRA-2 GUARD] step 6 with unlocked=5 must be rejected");

      ParallelMazeRules.EntryCheck lowDps =
          L084_RechallengeMazeLimitGuard.verifyRechallengeMaze(maze, STAGE_MAZE, 6, 6, 50L);
      check(
          !lowDps.allowed() && lowDps.reason().contains("combat power"),
          "[EXTRA-2 GUARD] insufficient combat power must remain rejected");

      ParallelMazeRules.EntryCheck nonMaze =
          L084_RechallengeMazeLimitGuard.verifyRechallengeMaze(
              ctx, lockedSession, 1, STAGE_NORMAL, maze);
      check(nonMaze.allowed() && "non-maze".equals(nonMaze.reason()), "non-maze must pass");
      System.out.println(
          "[EXTRA-2] 6-arg bypass=true, guard lockedStep5=false, unlockedStep5=true");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void test32ThreadMixedEntryMutexSharedSession() throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      Session shared = makeSession(10, 10, STAGE_MAZE, 1, ch);
      for (int round = 0; round < MUTEX_ROUNDS; round++) {
        int[] stats = runMixedMutexRound(pool, shared, 10, true);
        check(stats[0] == 1 && stats[1] == THREADS - 1, "shared-session round expected 1/31");
        check(stats[2] == 1, "shared-session peak concurrency must equal 1, got " + stats[2]);
        check(!L084_RechallengeMazeLimitGuard.isEntryLocked(shared, 10), "lock leaked");
      }
      verifyExceptionReleasesLock(shared, 10);
      System.out.println(
          "[MUTEX-SHARED] 20 rounds x 32 threads (16 0xBDD4 + 16 0xD20F): winners=1/31 peak=1");
    } finally {
      pool.shutdownNow();
      ch.finishAndReleaseAll();
    }
  }

  private static void test32ThreadMixedEntryMutexMultiSessionSameChar() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      for (int round = 0; round < MUTEX_ROUNDS; round++) {
        int[] stats = runMixedMutexRound(pool, null, 11, false);
        check(stats[0] == 1 && stats[1] == THREADS - 1, "multi-session round expected 1/31");
        check(stats[2] == 1, "multi-session peak concurrency must equal 1, got " + stats[2]);
        check(!L084_RechallengeMazeLimitGuard.isEntryLocked(null, 11), "char lock leaked");
      }
      System.out.println(
          "[MUTEX-CHAR] 20 rounds x 32 threads across sessions (16 0xBDD4 + 16 0xD20F): peak=1");
    } finally {
      pool.shutdownNow();
    }
  }

  private static int[] runMixedMutexRound(
      ExecutorService pool, Session sharedSession, int charId, boolean useShared) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    CountDownLatch losersDone = new CountDownLatch(THREADS - 1);
    AtomicInteger winners = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger active = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    for (int i = 0; i < THREADS; i++) {
      boolean isRechallenge = (i % 2) == 0;
      futures.add(
          pool.submit(
              () -> {
                EmbeddedChannel localCh = useShared ? null : new EmbeddedChannel();
                try {
                  Session s = useShared ? sharedSession : makeSession(charId, charId, STAGE_MAZE, 1, localCh);
                  barrier.await(15, TimeUnit.SECONDS);
                  boolean won = executeMixedAttempt(s, charId, isRechallenge, active, peak, losersDone);
                  if (won) {
                    winners.incrementAndGet();
                  } else {
                    rejected.incrementAndGet();
                    losersDone.countDown();
                  }
                } catch (Exception failure) {
                  throw new RuntimeException(failure);
                } finally {
                  if (localCh != null) {
                    localCh.finishAndReleaseAll();
                  }
                }
              }));
    }
    for (Future<?> f : futures) {
      f.get(30, TimeUnit.SECONDS);
    }
    return new int[] {winners.get(), rejected.get(), peak.get()};
  }

  private static boolean executeMixedAttempt(
      Session s,
      int charId,
      boolean isRechallenge,
      AtomicInteger active,
      AtomicInteger peak,
      CountDownLatch losersDone) {
    Runnable body =
        () -> {
          int now = active.incrementAndGet();
          peak.accumulateAndGet(now, Math::max);
          try {
            losersDone.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          } finally {
            active.decrementAndGet();
          }
        };
    if (isRechallenge) {
      Map<String, Object> overrides = new LinkedHashMap<>();
      boolean ok =
          L084_RechallengeMazeLimitGuard.runRechallengeWithUnifiedLock(s, charId, overrides, body);
      if (!ok) {
        check(Integer.valueOf(1).equals(overrides.get("Result")), "rejected 0xBDD4 must set Result=1");
      }
      return ok;
    }
    var leaseOpt =
        L084_RechallengeMazeLimitGuard.tryAcquireUnifiedEntry(
            s, charId, EntryChannel.STAGE_ENTER_0XD20F);
    if (leaseOpt.isEmpty()) {
      return false;
    }
    try (UnifiedEntryLease ignored = leaseOpt.get()) {
      body.run();
      return true;
    }
  }

  private static void verifyExceptionReleasesLock(Session session, int charId) {
    boolean threw = false;
    try {
      L084_RechallengeMazeLimitGuard.runRechallengeWithUnifiedLock(
          session,
          charId,
          new LinkedHashMap<>(),
          () -> {
            throw new IllegalStateException("simulated failure");
          });
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "exception must propagate");
    check(!L084_RechallengeMazeLimitGuard.isEntryLocked(session, charId), "lock must release on error");
  }

  private static void test32ThreadMixedEntryWithSqliteResourceAndEventLimit(
      GameContext ctx, StageReferences.Maze maze) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(ctx.database());
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_MAZE, 1, 5, true, 1);
    execSql(
        ctx,
        "INSERT OR REPLACE INTO party_maze_progress(character_id, max_unlocked_step, updated_at)"
            + " VALUES(3, 5, 1000)",
        "UPDATE game_character SET gold=100 WHERE id=3",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(3, 0, 0, '" + TICKET_ID + "', 1, 0)");

    int[] unlockedStats = runConcurrentMazeTxnRace(ctx, maze, 3, 5);
    check(
        unlockedStats[0] == 1 && unlockedStats[1] == THREADS - 1,
        "[SQLITE-32T] unlocked step 5 expected 1/31, got " + unlockedStats[0] + "/" + unlockedStats[1]);
    check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=3") == 0, "gold must be 0");
    check(queryInt(ctx, "SELECT COUNT(*) FROM character_inventory WHERE character_id=3") == 0, "ticket must be 0");
    check(
        queryInt(
                ctx,
                "SELECT used_count FROM g12_account_stage_limit_usage"
                    + " WHERE account_id=3 AND stage_key='" + STAGE_MAZE + "' AND period_type='DAILY'")
            == 1,
        "event daily used_count must equal 1");

    execSql(
        ctx,
        "UPDATE game_character SET gold=100 WHERE id=4",
        "INSERT INTO character_inventory(character_id, tab, slot, item_id, stack_count, equipped)"
            + " VALUES(4, 0, 0, '" + TICKET_ID + "', 1, 0)");
    int[] lockedStats = runConcurrentMazeTxnRace(ctx, maze, 4, 5);
    check(lockedStats[0] == 0 && lockedStats[1] == THREADS, "[SQLITE-32T] locked step 5 must be 0/32");
    check(queryInt(ctx, "SELECT gold FROM game_character WHERE id=4") == 100, "locked gold intact");
    check(queryInt(ctx, "SELECT COUNT(*) FROM character_inventory WHERE character_id=4") == 1, "locked ticket intact");
    System.out.println("[SQLITE-32T] unlockedStep5=1/31 (gold=0,ticket=0,event=1), lockedStep5=0/32");
  }

  private static int[] runConcurrentMazeTxnRace(
      GameContext ctx, StageReferences.Maze maze, int charId, int step) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < THREADS; i++) {
        EntryChannel chType =
            (i % 2) == 0 ? EntryChannel.RECHALLENGE_0XBDD4 : EntryChannel.STAGE_ENTER_0XD20F;
        futures.add(
            pool.submit(
                () -> {
                  EmbeddedChannel ch = new EmbeddedChannel();
                  try {
                    Session s = makeSession(charId, charId, STAGE_MAZE, step, ch);
                    barrier.await(15, TimeUnit.SECONDS);
                    if (tryEnterMazeWithGuard(ctx, maze, s, charId, chType)) {
                      ok.incrementAndGet();
                    } else {
                      rejected.incrementAndGet();
                    }
                  } catch (Exception failure) {
                    throw new RuntimeException(failure);
                  } finally {
                    ch.finishAndReleaseAll();
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      return new int[] {ok.get(), rejected.get()};
    } finally {
      pool.shutdownNow();
    }
  }

  private static boolean tryEnterMazeWithGuard(
      GameContext ctx, StageReferences.Maze maze, Session s, int charId, EntryChannel chType) {
    var leaseOpt = L084_RechallengeMazeLimitGuard.tryAcquireUnifiedEntry(s, charId, chType);
    if (leaseOpt.isEmpty()) {
      return false;
    }
    try (UnifiedEntryLease ignored = leaseOpt.get()) {
      ParallelMazeRules.EntryCheck check =
          L084_RechallengeMazeLimitGuard.verifyRechallengeMaze(ctx, s, charId, STAGE_MAZE, maze);
      if (!check.allowed()) {
        return false;
      }
      StageEntryResourceTxn.Request req =
          new StageEntryResourceTxn.Request(
              charId, STAGE_MAZE, "NORMAL", "", null, DailyGrants.businessDay(),
              0, null, 1, null, ctx.config().effectiveResourceRoot(), maze, check);
      StageEntryResourceTxn.BeforeCommitHook hook =
          L084_RechallengeMazeLimitGuard.wrapEventLimitBeforeCommit(s, charId, STAGE_MAZE, null);
      return StageEntryResourceTxn.execute(ctx.database(), ctx.stageInfos(), req, hook) != null;
    } catch (Exception rejected) {
      return false;
    }
  }

  private static GameContext openGameContext(
      ServerConfig config, Database db, WaveSpawner.View view) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(
            ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db, view);
  }

  private static Session makeSession(
      long accountId, int charId, String stageId, int diff, EmbeddedChannel ch) {
    Session s = new Session("l084-maze-" + charId, ch, Stage.GAME);
    s.accountId(accountId);
    s.characterId(charId);
    s.currentStage(stageId);
    s.combatSector("Sector01");
    s.villageEntry(false);
    s.dungeonDifficulty(diff);
    return s;
  }

  private static ServerConfig buildConfig(Path dbPath, Path resRoot) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resRoot.toString(),
        ServerConfig.FrameMode.DUMP, 4096, "TestWorld", "OK", "127.0.0.1", "WARN",
        false, 0, false, false, "", false, 1, 1, 1, 30, false, "",
        new SoloBalance(true, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(formulaDir.resolve("ScoreFomula.lua"), "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate>"
            + "</item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"), "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"), "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(dbDir.resolve("ToughnessGaugeInfo.xml"), "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/><ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons></item></ToughnessGaugeInfo></allm>");
    Files.writeString(stageDir.resolve(STAGE_MAZE + ".xml"), minimalStageXml(STAGE_MAZE));
    Files.writeString(dbDir.resolve("ParallelMazeInfo.xml"), minimalMazeXml());
    Files.writeString(Files.createDirectories(dbDir.resolve("Buff")).resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static String minimalStageXml(String stageId) {
    return "<allm><Stage><item type=\"Apple::Sdb::StageInfo\"><Id value=\"" + stageId + "\"/>"
        + "<StageType value=\"STAGE\"/><StartingSectorId value=\"Sector01\"/><Sectors>"
        + "<item type=\"Apple::Sdb::Sector\"><Id value=\"Sector01\"/><SectorPath value=\"m.sec\"/>"
        + "<StartingPosition value=\"(0, 0, 0)\"/><SectorCenterPosition value=\"(0, 0, 0)\"/><PopInfos>"
        + "<item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"Mob01\"/>"
        + "<Position value=\"(0, 0, 0)\"/><Direction value=\"(0, 0, 1)\"/>"
        + "<LocationId value=\"Loc1\"/><TeamId value=\"Enemy\"/></item></PopInfos></item>"
        + "<item type=\"Apple::Sdb::Sector\"><Id value=\"SectorBoss\"/><SectorPath value=\"mb.sec\"/>"
        + "<StartingPosition value=\"(0, 0, 0)\"/><SectorCenterPosition value=\"(0, 0, 0)\"/><PopInfos>"
        + "<item type=\"Apple::Sdb::SectorInfo::PopInfo\"><NpcId value=\"Mob01\"/>"
        + "<Position value=\"(0, 0, 0)\"/><Direction value=\"(0, 0, 1)\"/>"
        + "<LocationId value=\"Loc1\"/><TeamId value=\"Enemy\"/></item></PopInfos></item>"
        + "</Sectors></item></Stage></allm>";
  }

  private static String minimalMazeXml() {
    StringBuilder steps = new StringBuilder();
    for (int s = 1; s <= 6; s++) {
      long requiredDps = s == 6 ? 5000L : 0L;
      steps.append("<item><key value=\"").append(s).append("\"/><value><NpcLevel value=\"10\"/>")
          .append("<StageClearExp value=\"100\"/><BossItemBundleId value=\"\"/>")
          .append("<RequiredDPS value=\"").append(requiredDps).append("\"/>")
          .append("<EntranceFee value=\"100\"/><RequireItems><item><key value=\"")
          .append(TICKET_ID).append("\"/><value value=\"1\"/></item></RequireItems></value></item>");
    }
    return "<allm><ParallelMazeInfo><StageId value=\"" + STAGE_MAZE + "\"/>"
        + "<StageClearLimitMinutes value=\"10\"/><BossSectorOpenPoint value=\"100\"/>"
        + "<NpcPopValueRange value=\"(1, 2)\"/><NpcPopCountPerSector value=\"(1, 2)\"/>"
        + "<NpcPopCombineRadius value=\"5.0\"/><TimeOverRewardRate value=\"0.5\"/>"
        + "<DefaultClearStep value=\"1\"/><BonusStepCount value=\"1\"/>"
        + "<AbilityInfo><WithinTimeLimitClearPoint value=\"1\"/><TimeoutClearPoint value=\"1\"/>"
        + "<MaxPointLimit value=\"10\"/></AbilityInfo><SpecialBuffIds/><StepInfos>"
        + steps + "</StepInfos><MazeTypeInfos><item><key value=\"1\"/>"
        + "<value><StepRange value=\"(1, 10)\"/><UpgradableAbilitySetIndex value=\"1\"/></value></item>"
        + "</MazeTypeInfos><NpcRankInfos><item><Rank value=\"NORMAL\"/><PopCost value=\"1\"/>"
        + "<PopProbability value=\"100\"/><SpecialBuffCount value=\"(0, 0)\"/>"
        + "<SpecialBuffProbability value=\"0.0\"/><ItemBundleId value=\"B1\"/></item></NpcRankInfos>"
        + "<CandidateStageInfos><item><StageId value=\"" + STAGE_MAZE + "\"/>"
        + "<BossSectorId value=\"SectorBoss\"/><ExceptedSectorIds/></item></CandidateStageInfos>"
        + "</ParallelMazeInfo></allm>";
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      st.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
          + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
          + " Level TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT,"
          + " MaxDailyPlayCount TEXT, Fatigue TEXT, RandomSector_Enable TEXT, src_file TEXT,"
          + " StartingSectorId TEXT DEFAULT 'Sector01', StartingPosition TEXT DEFAULT '(0,0)',"
          + " StartingRectangle TEXT DEFAULT '(0,0,4,4)')");
      st.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT, IsBossSector TEXT DEFAULT 'false')");
      st.execute("CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT,"
          + " DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)");
      st.execute("CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
      st.execute("CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
      st.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT,"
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
      st.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, entered_at TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, slot INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS party_maze_progress(character_id INTEGER PRIMARY KEY, max_unlocked_step INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS p12_progression_state(character_id INTEGER NOT NULL, state_key TEXT NOT NULL, state_value TEXT NOT NULL DEFAULT '', level_value INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, state_key))");
    }
  }

  private static void seedFixtureData(GameContext ctx) throws Exception {
    execSql(
        ctx,
        "INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum(name, wire_value) VALUES('NORMAL', 1)",
        "INSERT INTO StageInfo(row_id,Id,StageType,MinimumLevelToGetLicense,OpenAllDifficultiesByLevelUp,"
            + "Level,IsStageLevelByPlayer,EnterLevelRange,MaxDailyPlayCount,Fatigue,RandomSector_Enable,src_file) VALUES"
            + " (1,'" + STAGE_MAZE + "','STAGE','1','true','10','false','(1,99)','1','0','false','m.xml'),"
            + " (2,'" + STAGE_NORMAL + "','STAGE','1','true','10','false','(1,99)','0','0','false','n.xml')",
        "INSERT INTO Sector(row_id,_parent_table,_parent_row_id,_ordinal,Id,StartingPosition,SectorPath) VALUES"
            + " (1,'StageInfo','1','0','Sector01','0,0,0','m.sec'),"
            + " (2,'StageInfo','1','1','SectorBoss','0,0,0','mb.sec'),"
            + " (3,'StageInfo','2','0','Sector01','0,0,0','n.sec')",
        "INSERT INTO PopInfo(row_id,_parent_table,_parent_row_id,_parent_type,_ordinal,NpcId,Position,Direction,LocationId,TeamId) VALUES"
            + " (1,'Sector','1','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy'),"
            + " (2,'Sector','2','Apple::Sdb::Sector','0','Mob01','(0, 0, 0)','(0, 0, 1)','Loc1','Enemy')",
        "INSERT OR REPLACE INTO stage_difficulty_rule(stage_id, difficulty) SELECT Id, 'NORMAL' FROM StageInfo");
    for (int id = 1; id <= 4; id++) {
      execSql(
          ctx,
          "INSERT INTO account(id, login, password_hash) VALUES(" + id + ", 'u" + id + "', 'h')",
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
              + " VALUES(" + id + "," + id + ",0,'Hero" + id + "',10,60,0)");
    }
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
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
