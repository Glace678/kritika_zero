// 【模块职责】无头回归验证结算入口缺局号 fail-closed、单事务原子回滚与重放/并发翻牌幂等。
// 【上游入口与下游输出】通过独立临时 SQLite、最小 XML 与 EmbeddedChannel 直接驱动 StageSettlementSync 与 StageSettlementDao。
// 【线程模型与不变量】主线程顺序验证 A/B 场景，C 场景以线程池并发翻牌；结束后清理临时目录，不触碰正式库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持缺局号不造 UUID/不清空指标、异常整事务回滚与 0x3BBF 互斥断言完整。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.DailyMissionSync;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageSettlementAtomicOpenRegression {
  private static final String STAGE = "AtomicOpenStage01";
  private static final String STAGE_NO_RULE = "AtomicNoRuleStage01";
  private static final String BOSS_SECTOR = "Sector02";
  private static final long CHAR_ID = 1L;

  private StageSettlementAtomicOpenRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("settlement-atomic-open-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    EmbeddedChannel channel = new EmbeddedChannel();
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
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
      var sync = new StageSettlementSync(ctx);
      var dao = new StageSettlementDao(db);
      Session session = createBossClearedSession(ctx, channel);

      verifyScenarioAMissingRunIdFailClosed(sync, session, channel, db);
      verifyScenarioBAtomicRollbackAndErrorSeparation(ctx, sync, dao, session, channel, db);
      verifyScenarioCReplayConcurrencyAndCrossProtocolMutex(sync, dao, session, channel, db);
      verifyScenarioDTransientFailureRecoveryAndBoundedRetry(resources, solo);
      System.out.println(
          "PASS StageSettlementAtomicOpenRegression all scenarios (A/B/C/D transient retry) verified");
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyScenarioAMissingRunIdFailClosed(
      StageSettlementSync sync, Session session, EmbeddedChannel channel, Database db)
      throws Exception {
    for (String badRunId : new String[] {null, "   "}) {
      session.dungeonRunId(badRunId);
      session.stageRoom().metrics().kill(1000L);
      session.stageRoom().metrics().hitTaken(false);
      long hitsBefore = session.stageRoom().metrics().questEvidence().hits();
      require(hitsBefore == 1L, "precondition: RunMetrics hits must be 1");

      sync.open(session);

      require(java.util.Objects.equals(badRunId, session.dungeonRunId()),
          "missing/blank dungeonRunId must remain unchanged");
      require(session.stageRoom().metrics().questEvidence().hits() == hitsBefore,
          "RunMetrics must not be reset when open rejects missing dungeonRunId");
      require(countRows(db, "stage_settlement_run") == 0, "stage_settlement_run must stay empty");
      require(countRows(db, "solo_run_performance") == 0, "solo_run_performance must stay empty");
      require(countRows(db, "character_stage_clear") == 0, "character_stage_clear must stay empty");
      require(drainOpcodes(channel).isEmpty(), "no settlement packet may be emitted on missing runId");
    }
  }

  private static void verifyScenarioBAtomicRollbackAndErrorSeparation(GameContext ctx,
      StageSettlementSync sync, StageSettlementDao dao, Session session, EmbeddedChannel channel,
      Database db) throws Exception {
    var daily = DailyMissionSync.forStageSettlement(ctx);
    require(daily != null, "test daily mission service must load from minimal XML");
    var stats = new org.jfzr.balance.RunMetrics.Snapshot(3, 0, 0, 1200, "SS", "SS");

    // B1 & B2: 执照表或日常进度表写入失败 -> 整事务全部回滚，且 open 不下发 3695 或 CLEAR 帧。
    verifyTriggerRollback(sync, dao, session, channel, db, stats, daily,
        "abort_clear", "character_stage_clear", "injected license failure", "run-b1");
    verifyTriggerRollback(sync, dao, session, channel, db, stats, daily,
        "abort_daily", "p4_daily_counter", "injected daily failure", "run-b2");

    // B3: 未配置难度 -> StageLicenseClear 返回 UNCONFIGURED 抛错回滚整事务。
    expectNonConfigFailure(() -> dao.prepareOpen(
        CHAR_ID, "run-b3-unconfigured", STAGE, "MASTER", "SS", 4, stats, daily), "unconfigured diff",
        "Unconfigured cleared difficulty");
    assertZeroSettlementRows(db, "B3 unconfigured");

    // B4: 奖励表配置缺失 -> 仅此类配置异常下发 3695 提示文本，且不下发 CLEAR、不残留行。
    session.currentStage(STAGE_NO_RULE);
    session.dungeonRunId("run-b4-missing-rule");
    sync.open(session);
    List<Integer> configOps = drainOpcodes(channel);
    require(configOps.contains(3695) && !configOps.contains(StageSettlementCodec.CLEAR),
        "missing reward config must send 3695 notice only, got " + configOps);
    assertZeroSettlementRows(db, "B4 missing rule");
    session.currentStage(STAGE);
  }

  private static void verifyTriggerRollback(StageSettlementSync sync, StageSettlementDao dao,
      Session session, EmbeddedChannel channel, Database db,
      org.jfzr.balance.RunMetrics.Snapshot stats, org.jfzr.feature.DailyMissionService daily,
      String triggerName, String table, String reason, String runPrefix) throws Exception {
    execSql(db, "CREATE TRIGGER " + triggerName + " BEFORE INSERT ON " + table
        + " BEGIN SELECT RAISE(ABORT,'" + reason + "'); END");
    try {
      expectNonConfigFailure(() -> dao.prepareOpen(
          CHAR_ID, runPrefix + "-dao", STAGE, "NORMAL", "SS", 4, stats, daily), triggerName, reason);
      assertZeroSettlementRows(db, runPrefix + " dao");
      session.dungeonRunId(runPrefix + "-sync");
      session.stageRoom().metrics().kill(2000L);
      sync.open(session);
      assertZeroSettlementRows(db, runPrefix + " sync");
      require(drainOpcodes(channel).isEmpty(), runPrefix + " DB failure must not emit 3695 or CLEAR");
    } finally {
      execSql(db, "DROP TRIGGER " + triggerName);
    }
  }

  private static void verifyScenarioCReplayConcurrencyAndCrossProtocolMutex(
      StageSettlementSync sync, StageSettlementDao dao, Session session, EmbeddedChannel channel,
      Database db) throws Exception {
    String runId = "run-c-idempotent-001";
    session.dungeonRunId(runId);
    session.stageRoom().metrics().kill(4000L);

    // 首次 open：单事务原子提交盘面、表现分、执照与日常。
    sync.open(session);
    List<Integer> firstOps = drainOpcodes(channel);
    require(firstOps.contains(StageSettlementCodec.CLEAR), "first open must emit CLEAR packet");
    require(!firstOps.contains(3695), "first open must not emit error 3695");
    require(countRows(db, "stage_settlement_run") == 1, "first open must create 1 board");
    require(countRows(db, "solo_run_performance") == 1, "first open must persist 1 performance row");
    require(countRows(db, "character_stage_clear") == 1, "first open must record 1 license clear");
    require(countWhere(db, "character_stage_license",
        "character_id=1 AND stage_id='" + STAGE + "' AND difficulty='CHALLENGE'") == 1,
        "first open must unlock CHALLENGE license");
    require(countRows(db, "p4_daily_evidence") == 1, "first open must record 1 daily evidence");
    require(scalar(db, "SELECT sum(count) FROM p4_daily_counter") == 1,
        "first open must increment daily counter once");

    // 第二次 open（同 runId 重放）：全部幂等且不重复下发执照变更包。
    sync.open(session);
    List<Integer> replayOps = drainOpcodes(channel);
    require(replayOps.equals(List.of(StageSettlementCodec.CLEAR)),
        "replay open must only re-emit CLEAR packet without re-publishing license, got " + replayOps);
    require(countRows(db, "stage_settlement_run") == 1, "replay open must not duplicate board");
    require(countRows(db, "character_stage_clear") == 1, "replay open must not duplicate clear");
    require(scalar(db, "SELECT sum(count) FROM p4_daily_counter") == 1,
        "replay open must not double-count daily mission");

    // 并发翻牌 claim：多线程同时领取卡片 0，仅一次非 replay，金币仅加一次。
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    runConcurrentClaims(dao, runId, 6);
    long goldAfter = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    require(goldAfter == goldBefore + 25L,
        "concurrent claims must grant card gold exactly once: before=" + goldBefore + " after=" + goldAfter);
    require(scalar(db, "SELECT sum(stack_count) FROM character_inventory WHERE character_id=1") == 2L,
        "concurrent claims must grant solo material exactly once (qty=2)");

    // 再次通过 StageSettlementSync.claim 走重放路径，确认无重复发放且 claimed_at 已落库供 0x3BBF 互斥。
    sync.claim(session, new PacketWriter().u32(0).toByteArray());
    List<Integer> claimOps = drainOpcodes(channel);
    require(claimOps.contains(StageSettlementCodec.REWARD), "claim replay must emit REWARD packet");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldAfter,
        "sync claim replay must not grant extra gold");
    require(countWhere(db, "stage_settlement_run",
        "character_id=1 AND run_id='" + runId + "' AND claimed_at IS NOT NULL") == 1,
        "claimed_at must be committed for 0x3BBF cross-protocol mutual exclusion");
  }

  private static void verifyScenarioDTransientFailureRecoveryAndBoundedRetry(
      Path resources, SoloBalance solo) throws Exception {
    verifyD1PendingRecoveryVsConfigNoRetry(resources, solo);
    verifyD2DelayedAutoOpenWithoutCombatPackets(resources, solo);
    verifyD3ScheduledRetryInvalidation(resources, solo);
    verifyD4BoundedRetriesUnderPersistentFailure(resources, solo);
  }

  private static void verifyD1PendingRecoveryVsConfigNoRetry(Path resources, SoloBalance solo)
      throws Exception {
    try (var env = TransientEnv.open(resources, solo)) {
      StageCombatState combat = env.session.stageRoom().combat();
      long claim = reserveOnOwner(combat, env.channel);
      require(claim >= 0, "D1 precondition: initial reserveSettlement must succeed");
      require(reserveOnOwner(combat, env.channel) < 0,
          "D1 precondition: pending must be false after reserve");

      env.session.dungeonRunId("run-d1-transient");
      execSql(env.db, "CREATE TRIGGER abort_d1 BEFORE INSERT ON character_stage_clear "
          + "BEGIN SELECT RAISE(ABORT,'transient sqlite lock'); END");
      try {
        env.sync.open(env.session);
      } finally {
        execSql(env.db, "DROP TRIGGER abort_d1");
      }
      env.channel.runPendingTasks();
      require(drainOpcodes(env.channel).isEmpty(), "D1 transient failure must not emit packets");
      assertZeroSettlementRows(env.db, "D1 transient failure");

      long reclaimed = reserveOnOwner(combat, env.channel, claim);
      require(reclaimed == claim + 1,
          "D1 transient failure must restore pending=true at retryEpoch=" + claim
              + ", got " + reclaimed);

      // B4 RewardConfigurationException must NOT restore pending or schedule retries.
      env.session.currentStage(STAGE_NO_RULE);
      env.session.dungeonRunId("run-d1-missing-config");
      env.sync.open(env.session);
      List<Integer> configOps = drainOpcodes(env.channel);
      require(configOps.contains(3695) && !configOps.contains(StageSettlementCodec.CLEAR),
          "D1 B4 missing config must emit 3695 only, got " + configOps);
      require(reserveOnOwner(combat, env.channel, reclaimed) < 0,
          "D1 B4 missing config must NOT restore pending=true");
      advanceAndRun(env.channel, 2000L);
      require(drainOpcodes(env.channel).isEmpty(),
          "D1 B4 missing config must NOT schedule any retry");
      assertZeroSettlementRows(env.db, "D1 B4 missing config");
    }
  }

  private static void verifyD2DelayedAutoOpenWithoutCombatPackets(
      Path resources, SoloBalance solo) throws Exception {
    try (var env = TransientEnv.open(resources, solo)) {
      StageCombatState combat = env.session.stageRoom().combat();
      long claim = reserveOnOwner(combat, env.channel);
      require(claim >= 0, "D2 precondition: reserveSettlement must succeed");
      env.session.dungeonRunId("run-d2-auto-open");
      env.session.stageRoom().metrics().kill(3000L);

      execSql(env.db, "CREATE TRIGGER abort_d2 BEFORE INSERT ON character_stage_clear "
          + "BEGIN SELECT RAISE(ABORT,'transient write busy'); END");
      try {
        env.sync.open(env.session);
      } finally {
        execSql(env.db, "DROP TRIGGER abort_d2");
      }
      require(drainOpcodes(env.channel).isEmpty(), "D2 initial failure must emit zero packets");
      assertZeroSettlementRows(env.db, "D2 initial failure");

      // Advance EmbeddedChannel without sending any combat packets -> delayed retry auto-opens.
      advanceAndRun(env.channel, 250L);
      List<Integer> retryOps = drainOpcodes(env.channel);
      require(retryOps.contains(StageSettlementCodec.CLEAR) && !retryOps.contains(3695),
          "D2 delayed retry must emit CLEAR without 3695, got " + retryOps);
      require(countRows(env.db, "stage_settlement_run") == 1,
          "D2 delayed retry must commit 1 stage_settlement_run");
      require(countRows(env.db, "character_stage_clear") == 1,
          "D2 delayed retry must commit 1 character_stage_clear");
      require(scalar(env.db, "SELECT sum(count) FROM p4_daily_counter") == 1,
          "D2 delayed retry must increment p4_daily_counter once");

      // Advancing further must not emit duplicate CLEAR packets.
      advanceAndRun(env.channel, 2000L);
      require(drainOpcodes(env.channel).isEmpty(), "D2 must not emit duplicate CLEAR after open");
    }
  }

  private static void verifyD3ScheduledRetryInvalidation(Path resources, SoloBalance solo)
      throws Exception {
    // D3a: External path claims retryEpoch before scheduled retry fires.
    try (var env = TransientEnv.open(resources, solo)) {
      StageCombatState combat = env.session.stageRoom().combat();
      long claim = reserveOnOwner(combat, env.channel);
      env.session.dungeonRunId("run-d3-external-claim");
      injectSingleTransientFailure(env, "abort_d3a");
      require(reserveOnOwner(combat, env.channel, claim) == claim + 1,
          "D3a external path must be able to claim restored retryEpoch");
      advanceAndRun(env.channel, 2000L);
      require(drainOpcodes(env.channel).isEmpty(), "D3a stale retry must emit zero packets");
      assertZeroSettlementRows(env.db, "D3a external claim");
    }

    // D3b: dungeonRunId switches before scheduled retry fires.
    try (var env = TransientEnv.open(resources, solo)) {
      reserveOnOwner(env.session.stageRoom().combat(), env.channel);
      env.session.dungeonRunId("run-d3-before-switch");
      injectSingleTransientFailure(env, "abort_d3b");
      env.session.dungeonRunId("run-d3-after-switch");
      advanceAndRun(env.channel, 2000L);
      require(drainOpcodes(env.channel).isEmpty(), "D3b switched runId retry must emit zero packets");
      assertZeroSettlementRows(env.db, "D3b runId switch");
    }

    // D3c: Room replaced (leaveStageRoom / reopen) before scheduled retry fires.
    try (var env = TransientEnv.open(resources, solo)) {
      reserveOnOwner(env.session.stageRoom().combat(), env.channel);
      env.session.dungeonRunId("run-d3-reopen");
      injectSingleTransientFailure(env, "abort_d3c");
      env.session.leaveStageRoom();
      advanceAndRun(env.channel, 2000L);
      require(drainOpcodes(env.channel).isEmpty(), "D3c left room retry must emit zero packets");
      assertZeroSettlementRows(env.db, "D3c room reopen");
    }
  }

  private static void verifyD4BoundedRetriesUnderPersistentFailure(
      Path resources, SoloBalance solo) throws Exception {
    try (var env = TransientEnv.open(resources, solo)) {
      StageCombatState combat = env.session.stageRoom().combat();
      long claim = reserveOnOwner(combat, env.channel);
      env.session.dungeonRunId("run-d4-persistent");
      execSql(env.db, "CREATE TRIGGER abort_d4 BEFORE INSERT ON character_stage_clear "
          + "BEGIN SELECT RAISE(ABORT,'persistent sqlite error'); END");
      try {
        env.sync.open(env.session);
        require(combat.settlementEpoch() == claim, "D4 initial failure keeps epoch=" + claim);

        advanceAndRun(env.channel, 250L);
        require(combat.settlementEpoch() == claim + 1, "D4 retry 1 must advance epoch by 1");

        advanceAndRun(env.channel, 500L);
        require(combat.settlementEpoch() == claim + 2, "D4 retry 2 must advance epoch by 2");

        advanceAndRun(env.channel, 1000L);
        require(combat.settlementEpoch() == claim + 3, "D4 retry 3 must advance epoch by 3");

        // Retry budget (MAX_OPEN_RETRIES = 3) exhausted: no more scheduled retries.
        advanceAndRun(env.channel, 5000L);
        require(combat.settlementEpoch() == claim + 3,
            "D4 must stop scheduling after MAX_OPEN_RETRIES, epoch=" + combat.settlementEpoch());
        require(env.channel.runScheduledPendingTasks() == -1L,
            "D4 no scheduled tasks may remain after retry budget exhaustion");
        require(drainOpcodes(env.channel).isEmpty(), "D4 persistent failure must emit zero packets");
        assertZeroSettlementRows(env.db, "D4 persistent failure");
        require(reserveOnOwner(combat, env.channel, claim + 3) == claim + 4,
            "D4 pending=true must remain preserved after retry exhaustion");
      } finally {
        execSql(env.db, "DROP TRIGGER abort_d4");
      }
    }
  }

  private static void injectSingleTransientFailure(TransientEnv env, String triggerName)
      throws Exception {
    execSql(env.db, "CREATE TRIGGER " + triggerName + " BEFORE INSERT ON character_stage_clear "
        + "BEGIN SELECT RAISE(ABORT,'transient failure'); END");
    try {
      env.sync.open(env.session);
    } finally {
      execSql(env.db, "DROP TRIGGER " + triggerName);
    }
    require(drainOpcodes(env.channel).isEmpty(), triggerName + " failure must emit zero packets");
  }

  private static long reserveOnOwner(StageCombatState combat, EmbeddedChannel channel) {
    return reserveOnOwner(combat, channel, combat.settlementEpoch());
  }

  private static long reserveOnOwner(StageCombatState combat, EmbeddedChannel channel, long epoch) {
    long[] result = new long[] {-1L};
    channel.eventLoop().execute(() -> result[0] = combat.reserveSettlement(epoch));
    channel.runPendingTasks();
    return result[0];
  }

  private static void advanceAndRun(EmbeddedChannel channel, long delayMs) {
    channel.advanceTimeBy(delayMs, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
  }

  private static final class TransientEnv implements AutoCloseable {
    final Path dir;
    final EmbeddedChannel channel;
    final Database db;
    final GameContext ctx;
    final StageSettlementSync sync;
    final Session session;

    private TransientEnv(Path dir, EmbeddedChannel channel, Database db, GameContext ctx,
        StageSettlementSync sync, Session session) {
      this.dir = dir;
      this.channel = channel;
      this.db = db;
      this.ctx = ctx;
      this.sync = sync;
      this.session = session;
    }

    static TransientEnv open(Path resources, SoloBalance solo) throws Exception {
      Path dir = Files.createTempDirectory("settlement-transient-retry-");
      Path dbPath = dir.resolve("test.db");
      EmbeddedChannel channel = new EmbeddedChannel();
      Database db = new Database(dbPath.toString(), solo);
      seedMinimalDb(db);
      ServerConfig config = buildConfig(dbPath, resources.toString(), solo);
      NpcClassifier.bindSources(resources.toString(), db);
      GameContext ctx = constructContext(config, db);
      StageSettlementSync sync = new StageSettlementSync(ctx);
      Session session = createBossClearedSession(ctx, channel);
      return new TransientEnv(dir, channel, db, ctx, sync, session);
    }

    @Override
    public void close() throws Exception {
      channel.finishAndReleaseAll();
      ctx.close();
      deleteRecursively(dir);
    }
  }

  private static void runConcurrentClaims(StageSettlementDao dao, String runId, int threads)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<StageSettlementDao.Claim>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          go.await();
          return dao.claim(CHAR_ID, runId, 0);
        }));
      }
      ready.await();
      go.countDown();
      int firstGrants = 0;
      for (var future : futures) {
        var result = future.get();
        require(result.ok(), "concurrent claim must succeed or replay: " + result.code());
        if (!result.replay()) {
          firstGrants++;
        }
      }
      require(firstGrants == 1, "exactly one concurrent claim may be non-replay, got " + firstGrants);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void expectNonConfigFailure(Runnable action, String label, String expectedMessage) {
    try {
      action.run();
      throw new AssertionError("Expected failure was not thrown: " + label);
    } catch (StageSettlementDao.RewardConfigurationException wrongType) {
      throw new AssertionError(label + " must not be classified as RewardConfigurationException", wrongType);
    } catch (IllegalStateException expected) {
      require(expected.getCause() != null, label + " must preserve root cause");
      String causeMsg = expected.getCause().getMessage();
      require(causeMsg != null && causeMsg.contains(expectedMessage),
          label + " unexpected cause: " + causeMsg);
    }
  }

  private static void assertZeroSettlementRows(Database db, String label) throws Exception {
    require(countRows(db, "stage_settlement_run") == 0, label + ": stage_settlement_run not rolled back");
    require(countRows(db, "stage_settlement_reward") == 0, label + ": stage_settlement_reward not rolled back");
    require(countRows(db, "solo_run_performance") == 0, label + ": solo_run_performance not rolled back");
    require(countRows(db, "character_stage_clear") == 0, label + ": character_stage_clear not rolled back");
    require(countWhere(db, "character_stage_license",
        "character_id=1 AND stage_id='" + STAGE + "' AND difficulty='CHALLENGE'") == 0,
        label + ": CHALLENGE license must not be unlocked on rollback");
    require(countRows(db, "p4_daily_evidence") == 0, label + ": p4_daily_evidence not rolled back");
    require(countRows(db, "p4_daily_counter") == 0, label + ": p4_daily_counter not rolled back");
  }

  private static Session createBossClearedSession(GameContext ctx, EmbeddedChannel channel)
      throws Exception {
    Session session = new Session("atomic-open-test", channel, Stage.GAME);
    session.account("atomicUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(CHAR_ID);
    require(role != null, "seeded character missing");
    session.selectCharacter(role);
    session.villageEntry(false);
    session.currentStage(STAGE);
    session.combatSector(BOSS_SECTOR);
    session.combatBossSector(true);
    session.dungeonDifficulty(1);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 5000L);
    markBossSettlementDone(session.stageRoom().combat(), channel);
    return session;
  }

  private static void markBossSettlementDone(StageCombatState combat, EmbeddedChannel channel) {
    channel.eventLoop().execute(() -> {
      try {
        combat.setBossSerial(9901);
        Field settlementField = StageCombatState.class.getDeclaredField("settlement");
        settlementField.setAccessible(true);
        Object settlement = settlementField.get(combat);
        var markDead = settlement.getClass().getDeclaredMethod("markDead", int.class);
        markDead.setAccessible(true);
        markDead.invoke(settlement, 9901);
        var publish = settlement.getClass().getDeclaredMethod("publish");
        publish.setAccessible(true);
        publish.invoke(settlement);
      } catch (Exception failure) {
        throw new AssertionError("Unable to mark settlement done in fixture", failure);
      }
    });
    channel.runPendingTasks();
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
    Files.createDirectories(dbDir.resolve("DailyTodo"));
    Files.createDirectories(resources.resolve("Common/Script/Formula"));
    Files.writeString(
        resources.resolve("Common/Script/Formula/ScoreFomula.lua"),
        "function CalculateScore(avgChainkill, avgMultikill) return avgChainkill * 10 + avgMultikill * 5 end\n");
    String dailyXml = """
        <allm><DailyTodoInfo><item><Id value="Atomic_Daily_Clear"/><MissionType value="REPEAT"/>
        <AcceptCondition><Enable value="true"/><Level value="1"/></AcceptCondition>
        <ExcludeCondition><Enable value="false"/></ExcludeCondition>
        <CompleteCondition><DetailConditionCompleteType value="OR"/><StageClearCount value="1"/>
        <StageConditions><item><key value="AtomicOpenStage01"/><value><ClearCount value="1"/></value></item>
        </StageConditions></CompleteCondition><CompleteReward><Gold value="1"/></CompleteReward>
        </item></DailyTodoInfo></allm>
        """;
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo.xml"), dailyXml);
    Files.writeString(dbDir.resolve("DailyTodo/DailyTodoInfo_CN.xml"), "<allm><DailyTodoInfo/></allm>");
  }

  private static void seedMinimalDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      seedSchemaTables(s);
      seedDataRows(s);
    }
  }

  private static void seedSchemaTables(Statement s) throws Exception {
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
        "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
        "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL CHECK(skill_points>=0), updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
        "CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)")) {
      s.execute(sql);
    }
  }

  private static void seedDataRows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('stage_license.level_unlock','false'),('progression.max_level','150'),('progression.experience_multiplier','1')");
    s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(10,1000),(11,2000)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test'),('MASTER',3,'test')");
    s.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0'),(2,'CHALLENGE','0','0')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'" + STAGE + "','STAGE','Sector01','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','RuleAtomic','(8,12)','','','(18,0,0)')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'" + STAGE_NO_RULE + "','STAGE','Sector01','(0,0)','(0,0,4,4)','0','0','10','10','false','false','0','1','false','','MissingRule','(8,12)','','','(18,0,0)')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector02','(20,0,0)','/Test/S2','true','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector02','(20,0,0)','/Test/S2','true','')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + STAGE + "','NORMAL'),('" + STAGE + "','CHALLENGE'),('" + STAGE_NO_RULE + "','NORMAL')");
    String goldRuleXml = """
        <Reward><RandomDropInfo><DropCount value="1"/><DropNothingProbability value="0"/>
        <Gold><Probability value="1"/><AmountRange value="(25,25)"/></Gold>
        <Equipable><Probability value="0"/></Equipable><DropInfos/></RandomDropInfo></Reward>
        """;
    for (String rank : List.of("SS", "S", "A", "B", "C", "D")) {
      for (String diff : List.of("NORMAL", "MASTER")) {
        s.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('RuleAtomic','" + diff + "','"
            + rank + "','" + goldRuleXml + "','test')");
      }
    }
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
    s.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL',2,'SHARED')");
    s.execute("INSERT OR IGNORE INTO ItemInfo VALUES(1,'" + org.jfzr.balance.EnhanceService.MATERIAL + "','MATERIAL',999,0,'COMMON',0.0)");
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'atomicUser','x',0,0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroAtomic',1,10,0,100)");
    s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(1,0)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'Ep01Village01')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + STAGE + "','NORMAL',1,0,'TEST'),(1,'" + STAGE_NO_RULE + "','NORMAL',2,0,'TEST')");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute(sql);
    }
  }

  private static long countRows(Database db, String table) throws Exception {
    return scalar(db, "SELECT count(*) FROM " + table);
  }

  private static long countWhere(Database db, String table, String where) throws Exception {
    return scalar(db, "SELECT count(*) FROM " + table + " WHERE " + where);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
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
