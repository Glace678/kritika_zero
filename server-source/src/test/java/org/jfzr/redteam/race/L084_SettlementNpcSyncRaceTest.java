// 【模块职责】L084 翻牌同步层回执窗口与服务 NPC 并发注册 32 线程独占回归测试（对照无保护复现与胶囊门控）。
// 【上游入口与下游输出】独立 main 入口驱动真实 StageSettlementDao、StageServiceNpcSync 与 L084_SettlementPublishGuard；输出实测计数。
// 【线程模型与不变量】32 线程 CyclicBarrier 齐射，隔离临时 SQLite 与资源目录；门控后首领回执发布严格 == 1 且服务 NPC 注册严格 == 1。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时目录与隔离数据库，不修改存量 src/main/、原版 4 槽翻牌与奖励概率表。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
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
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageServiceNpcSync;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.redteam.guards.L084_SettlementPublishGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L084_SettlementNpcSyncRaceTest {
  private static final int THREADS = 32;
  private static final int ROUNDS = 10;
  private static final long CHAR_ID = 1L;
  private static final long CARD_GOLD = 50L;
  private static final String STAGE_ID = "TestStageL084";
  private static final String SECTOR_BOSS = "SectorBoss";
  private static final String SERVICE_NPC = "Npc_QuickService_L084";
  private static int checks;

  private L084_SettlementNpcSyncRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l084-settlement-npc-race-");
    Path dbPath = tempRoot.resolve("fixture.sqlite");
    Path resRoot = tempRoot.resolve("resources");
    try {
      prepareResources(resRoot);
      prepareCatalogSchema(dbPath);
      ServerConfig config = buildConfig(dbPath, resRoot);
      Database db = new Database(config.databasePath(), config.soloBalance());
      db.applySchema();
      seedSettlementFixture(db);
      WaveSpawner.View view = WaveSpawner.prepareResourceRoot(config.effectiveResourceRoot());
      try (GameContext ctx = openGameContext(config, db, view)) {
        StageSettlementDao dao = new StageSettlementDao(db);
        testUnprotectedServiceNpcRaceReproducesDuplicate(ctx, dao);
        testGuardedServiceNpc32ThreadsStrictOnce(ctx, dao);
        testSettlementReceiptWindowUnprotectedAndGuarded(ctx, dao);
      }
      System.out.println("PASS L084_SettlementNpcSyncRaceTest checks=" + checks
          + " threads=" + THREADS);
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursive(tempRoot);
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private static void testUnprotectedServiceNpcRaceReproducesDuplicate(
      GameContext ctx, StageSettlementDao dao) throws Exception {
    int maxRegistrations = 0;
    int maxPackets = 0;
    int concurrentErrors = 0;
    for (int round = 0; round < ROUNDS; round++) {
      String runId = "run-unprotected-npc-" + round;
      prepareClaimedRun(dao, runId);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = makeDungeonSession(runId, channel);
        List<Throwable> errors = runBarrier32(
            () -> StageServiceNpcSync.publish(ctx, session));
        concurrentErrors += errors.size();
        int regs = countQuestNpcs(session);
        int packets = drainOutboundCount(channel);
        maxRegistrations = Math.max(maxRegistrations, regs);
        maxPackets = Math.max(maxPackets, packets);
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    check(maxRegistrations > 1,
        "[VULN-4-BASE] 32 线程无保护 StageServiceNpcSync.publish 应稳定复现重复注册，实际 max="
            + maxRegistrations);
    System.out.println("[VULN-4-BASE] unprotected StageServiceNpcSync 32T reproduced: maxRegistrations="
        + maxRegistrations + ", maxPackets=" + maxPackets + ", concurrentErrors=" + concurrentErrors);
  }

  private static void testGuardedServiceNpc32ThreadsStrictOnce(
      GameContext ctx, StageSettlementDao dao) throws Exception {
    L084_SettlementPublishGuard guard = new L084_SettlementPublishGuard();
    for (int round = 0; round < ROUNDS; round++) {
      String runId = "run-guarded-npc-" + round;
      prepareClaimedRun(dao, runId);
      EmbeddedChannel channel = new EmbeddedChannel();
      try {
        Session session = makeDungeonSession(runId, channel);
        AtomicInteger wonCount = new AtomicInteger();
        List<Throwable> errors = runBarrier32(() -> {
          boolean won = guard.runServiceNpcOnce(
              session.characterId(), session.dungeonRunId(), session.combatSector(),
              () -> StageServiceNpcSync.publish(ctx, session));
          if (won) {
            wonCount.incrementAndGet();
          }
        });
        check(errors.isEmpty(), "[GUARD-NPC] round=" + round + " 门控并发不得抛异常: " + errors);
        int regs = countQuestNpcs(session);
        int packets = drainOutboundCount(channel);
        check(wonCount.get() == 1, "[GUARD-NPC] 胜出线程必须严格 == 1，实际=" + wonCount.get());
        check(regs == 1, "[GUARD-NPC] 服务 NPC 注册必须严格 == 1，实际=" + regs);
        check(packets == 1, "[GUARD-NPC] 0x6D54 服务 NPC 发包必须严格 == 1，实际=" + packets);
        String expectedKey = CHAR_ID + ":" + runId + ":" + SECTOR_BOSS;
        check(expectedKey.equals(session.lastServiceNpcKey()),
            "[GUARD-NPC] lastServiceNpcKey 必须匹配当前局");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    verifyServiceNpcRetryAfterFailure(ctx, dao, guard);
    System.out.println("[GUARD-NPC] guarded StageServiceNpcSync 32T x" + ROUNDS
        + " rounds: registrations=1, packets=1, retry-after-failure=OK");
  }

  private static void verifyServiceNpcRetryAfterFailure(
      GameContext ctx, StageSettlementDao dao, L084_SettlementPublishGuard guard) {
    String runId = "run-guarded-npc-retry";
    prepareClaimedRun(dao, runId);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeDungeonSession(runId, channel);
      boolean threw = false;
      try {
        guard.runServiceNpcOnce(CHAR_ID, runId, SECTOR_BOSS, () -> {
          throw new IllegalStateException("simulated db error before npc spawn");
        });
      } catch (IllegalStateException expected) {
        threw = true;
      }
      check(threw, "[GUARD-NPC-RETRY] 首次注册异常应向上抛出并释放单飞标记");
      boolean retried = guard.runServiceNpcOnce(
          CHAR_ID, runId, SECTOR_BOSS, () -> StageServiceNpcSync.publish(ctx, session));
      check(retried, "[GUARD-NPC-RETRY] 异常释放后重试必须成功");
      check(countQuestNpcs(session) == 1,
          "[GUARD-NPC-RETRY] 重试后服务 NPC 注册必须严格 == 1");
      check(!guard.claimServiceNpcOnce(CHAR_ID, runId, SECTOR_BOSS),
          "[GUARD-NPC-RETRY] 成功后再次抢占必须被门控拒绝");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testSettlementReceiptWindowUnprotectedAndGuarded(
      GameContext ctx, StageSettlementDao dao) throws Exception {
    int unprotectedPublishes = runUnprotectedReceiptWindow(dao, "run-receipt-unprotected");
    check(unprotectedPublishes > 1,
        "[RECEIPT-BASE] 事务外写回执窗口无保护时应复现重复首次发布，实际=" + unprotectedPublishes);

    L084_SettlementPublishGuard guard = new L084_SettlementPublishGuard();
    for (int round = 0; round < ROUNDS; round++) {
      String runId = "run-receipt-guarded-" + round;
      verifyGuardedReceiptRound(ctx, dao, guard, runId);
    }
    verifyReceiptRetryAfterFailure(dao, guard);
    System.out.println("[RECEIPT-GUARD] unprotectedPublishes=" + unprotectedPublishes
        + ", guarded 32T x" + ROUNDS + " rounds: firstPublish=1, serviceNpc=1, receiptRows=1");
  }

  private static int runUnprotectedReceiptWindow(StageSettlementDao dao, String runId)
      throws Exception {
    StageSettlementDao.Run board = dao.prepare(CHAR_ID, runId, STAGE_ID, "NORMAL", "SS", 4);
    check(board.cards().size() == 4, "[STOCK-PARITY] 原版翻牌槽位必须保持 4 张");
    AtomicInteger firstPublishes = new AtomicInteger();
    CountDownLatch enteredPublish = new CountDownLatch(1);
    CountDownLatch allowSaveReceipt = new CountDownLatch(1);
    List<Throwable> errors = runBarrier32(() -> {
      StageSettlementDao.Claim claim = dao.claim(CHAR_ID, runId, 0);
      check(claim.ok(), "[RECEIPT-BASE] 同卡翻牌应返回 ok");
      if (claim.replay()) {
        awaitQuietly(enteredPublish);
        if (dao.receipt(CHAR_ID, runId, 0) != null) {
          return;
        }
      }
      int order = firstPublishes.incrementAndGet();
      enteredPublish.countDown();
      if (order == 1) {
        awaitQuietly(allowSaveReceipt);
      } else {
        allowSaveReceipt.countDown();
      }
      dao.saveReceipt(CHAR_ID, runId, 0, ("receipt:" + runId).getBytes(StandardCharsets.UTF_8));
    });
    allowSaveReceipt.countDown();
    check(errors.isEmpty(), "[RECEIPT-BASE] 无保护回执窗口压测不应抛异常: " + errors);
    return firstPublishes.get();
  }

  private static void verifyGuardedReceiptRound(
      GameContext ctx, StageSettlementDao dao, L084_SettlementPublishGuard guard, String runId)
      throws Exception {
    long goldBefore = queryLong(ctx.database(), "SELECT gold FROM game_character WHERE id=" + CHAR_ID);
    StageSettlementDao.Run board = dao.prepare(CHAR_ID, runId, STAGE_ID, "NORMAL", "SS", 4);
    check(board.cards().size() == 4, "[STOCK-PARITY] 原版翻牌槽位必须保持 4 张");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = makeDungeonSession(runId, channel);
      AtomicInteger firstPublishes = new AtomicInteger();
      AtomicInteger replaySkips = new AtomicInteger();
      List<Throwable> errors = runBarrier32(() ->
          executeGuardedClaimStep(ctx, dao, guard, session, runId, firstPublishes, replaySkips));
      assertGuardedReceiptOutcome(
          ctx, dao, session, channel, runId, goldBefore, errors, firstPublishes, replaySkips);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void executeGuardedClaimStep(
      GameContext ctx, StageSettlementDao dao, L084_SettlementPublishGuard guard,
      Session session, String runId, AtomicInteger firstPublishes, AtomicInteger replaySkips) {
    StageSettlementDao.Claim claim = dao.claim(CHAR_ID, runId, 0);
    check(claim.ok(), "[RECEIPT-GUARD] 翻牌领取应成功");
    if (claim.replay() && dao.receipt(CHAR_ID, runId, 0) != null) {
      guard.runServiceNpcOnce(CHAR_ID, runId, SECTOR_BOSS,
          () -> StageServiceNpcSync.publish(ctx, session));
      replaySkips.incrementAndGet();
      return;
    }
    boolean published = guard.runFirstPublish(CHAR_ID, runId, () -> {
      firstPublishes.incrementAndGet();
      dao.saveReceipt(CHAR_ID, runId, 0, ("receipt:" + runId).getBytes(StandardCharsets.UTF_8));
      guard.runServiceNpcOnce(CHAR_ID, runId, SECTOR_BOSS,
          () -> StageServiceNpcSync.publish(ctx, session));
    });
    if (!published) {
      replaySkips.incrementAndGet();
    }
  }

  private static void assertGuardedReceiptOutcome(
      GameContext ctx, StageSettlementDao dao, Session session, EmbeddedChannel channel,
      String runId, long goldBefore, List<Throwable> errors,
      AtomicInteger firstPublishes, AtomicInteger replaySkips) throws Exception {
    check(errors.isEmpty(), "[RECEIPT-GUARD] 门控 32 线程不得抛异常: " + errors);
    check(firstPublishes.get() == 1,
        "[RECEIPT-GUARD] 首领回执发布必须严格 == 1，实际=" + firstPublishes.get());
    check(replaySkips.get() == THREADS - 1,
        "[RECEIPT-GUARD] 其余 31 线程应走回放或门控跳过，实际=" + replaySkips.get());
    check(countQuestNpcs(session) == 1, "[RECEIPT-GUARD] 联动服务 NPC 注册必须严格 == 1");
    check(drainOutboundCount(channel) == 1, "[RECEIPT-GUARD] 服务 NPC 发包必须严格 == 1");
    check(dao.receipt(CHAR_ID, runId, 0) != null, "[RECEIPT-GUARD] 回执必须落盘");
    long receiptRows = queryLong(ctx.database(),
        "SELECT COUNT(*) FROM stage_settlement_receipt WHERE character_id=" + CHAR_ID
            + " AND run_id='" + runId + "'");
    check(receiptRows == 1L, "[RECEIPT-GUARD] 回执表行数必须严格 == 1，实际=" + receiptRows);
    long goldAfter = queryLong(ctx.database(), "SELECT gold FROM game_character WHERE id=" + CHAR_ID);
    check(goldAfter - goldBefore == CARD_GOLD,
        "[STOCK-PARITY] 单局翻牌金币增量必须严格等于原版 " + CARD_GOLD + "，实际=" + (goldAfter - goldBefore));
  }

  private static void verifyReceiptRetryAfterFailure(
      StageSettlementDao dao, L084_SettlementPublishGuard guard) {
    String runId = "run-receipt-retry";
    prepareClaimedRun(dao, runId);
    boolean threw = false;
    try {
      guard.runFirstPublish(CHAR_ID, runId, () -> {
        throw new IllegalStateException("simulated failure before saveReceipt");
      });
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "[RECEIPT-RETRY] saveReceipt 前异常应抛出并回退单飞标志");
    boolean retried = guard.runFirstPublish(CHAR_ID, runId, () ->
        dao.saveReceipt(CHAR_ID, runId, 0, "retry-ok".getBytes(StandardCharsets.UTF_8)));
    check(retried, "[RECEIPT-RETRY] 回退后重试必须成功落盘回执");
    check(dao.receipt(CHAR_ID, runId, 0) != null, "[RECEIPT-RETRY] 重试后回执应可读");
    check(!guard.claimFirstPublish(CHAR_ID, runId), "[RECEIPT-RETRY] 回执落盘后重复发布必须被拦截");
  }

  private static void prepareClaimedRun(StageSettlementDao dao, String runId) {
    dao.prepare(CHAR_ID, runId, STAGE_ID, "NORMAL", "SS", 4);
    StageSettlementDao.Claim claim = dao.claim(CHAR_ID, runId, 0);
    check(claim.ok() && !claim.replay(), "fixture claim must succeed once for " + runId);
  }

  private static Session makeDungeonSession(String runId, EmbeddedChannel channel) {
    Session session = new Session("l084-" + runId, channel, Stage.GAME);
    session.accountId(1L);
    session.characterId((int) CHAR_ID);
    session.currentStage(STAGE_ID);
    session.combatSector(SECTOR_BOSS);
    session.villageEntry(false);
    session.dungeonDifficulty(1);
    session.dungeonRunId(runId);
    return session;
  }

  private static int countQuestNpcs(Session session) {
    int base = Integer.getInteger("jfzr.waveSerialStart", 505800);
    int count = 0;
    for (int serial = base + 1; serial <= base + 128; serial++) {
      if (SERVICE_NPC.equals(session.questNpcId(serial))) {
        count++;
      }
    }
    return count;
  }

  private static int drainOutboundCount(EmbeddedChannel channel) {
    channel.runPendingTasks();
    int count = 0;
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      count++;
      io.netty.util.ReferenceCountUtil.release(msg);
    }
    return count;
  }

  private static List<Throwable> runBarrier32(Runnable action) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Throwable> errors = new CopyOnWriteArrayList<>();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(pool.submit(() -> {
          try {
            barrier.await(15, TimeUnit.SECONDS);
            action.run();
          } catch (Throwable failure) {
            errors.add(failure);
          }
        }));
      }
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
      return errors;
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(2, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static GameContext openGameContext(
      ServerConfig config, Database db, WaveSpawner.View view) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(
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
        new SoloBalance(false, 0, 0, 0, 1, 1, 0));
  }

  private static void prepareResources(Path resRoot) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(resRoot.resolve("Common/Script/Formula"));
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 100;\n");
    Files.writeString(formulaDir.resolve("ScoreFomula.lua"), "function CalculateScore(a, b) return a + b; end\n");
    Files.writeString(stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate></item></StageDifficultySettings></allm>");
    Files.writeString(dbDir.resolve("FontConfig_zh-Hans.txt"), "TEST_KEY\t测试\n");
    Files.writeString(dbDir.resolve("GeneralInfo.xml"), "<allm><GeneralInfo><DefaultLicenses/></GeneralInfo></allm>");
    Files.writeString(dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"), "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/><ArmorIcons>"
            + "<item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons></item></ToughnessGaugeInfo></allm>");
    Files.writeString(Files.createDirectories(dbDir.resolve("Buff")).resolve("StageBuff.xml"), "<allm><Buffs/></allm>");
    Files.writeString(dbDir.resolve("StatusDeltaInfo.xml"), "<allm><StatusDeltaInfos/></allm>");
  }

  private static void prepareCatalogSchema(Path dbPath) throws Exception {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = conn.createStatement()) {
      execAll(st,
          "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)",
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, IsStageLevelByPlayer TEXT, EnterLevelRange TEXT, MaxDailyPlayCount TEXT, Fatigue TEXT, RandomSector_Enable TEXT, QuickServiceNpcPosition TEXT, src_file TEXT)",
          "CREATE TABLE StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, StartingPosition TEXT, SectorPath TEXT, OverrideQuickServiceNpcPosition TEXT, SectorCenterPosition TEXT, IsBossSector TEXT DEFAULT 'true')",
          "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT, LocationId TEXT, TeamId TEXT)",
          "CREATE TABLE WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)",
          "CREATE TABLE WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)",
          "CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, AcceptNpc TEXT, CompleteNpc TEXT, StageIds TEXT, src_file TEXT)",
          "CREATE TABLE NpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Type TEXT)",
          "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT)",
          "CREATE TABLE npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp REAL, hp_rate REAL, little_hp REAL)",
          "CREATE TABLE locale_text(key TEXT PRIMARY KEY, zh TEXT)");
    }
  }

  private static void seedSettlementFixture(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      StageSettlementMigration.createSettlementTables(st);
      addColumnIfMissing(st, "account", "cash_point", "INTEGER NOT NULL DEFAULT 0");
      addColumnIfMissing(st, "account", "bound_cash_point", "INTEGER NOT NULL DEFAULT 0");
      addColumnIfMissing(st, "game_character", "exp", "INTEGER NOT NULL DEFAULT 0");
      execAll(st,
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER UNIQUE)",
          "CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
          "CREATE TABLE IF NOT EXISTS quest_stage_license_reward(quest_id TEXT, event TEXT, stage_id TEXT, difficulty TEXT, source TEXT)",
          "CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER UNIQUE, license_type TEXT, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))",
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)",
          "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
          "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
          "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))");
      seedSettlementRows(st);
    }
  }

  private static void seedSettlementRows(Statement st) throws Exception {
    String ruleXml = "<Reward><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
        + "<Gold><Probability value=\"1\"/><AmountRange value=\"(" + CARD_GOLD + "," + CARD_GOLD + ")\"/></Gold>"
        + "<Equipable><Probability value=\"0\"/></Equipable><DropInfos/></RandomDropInfo></Reward>";
    execAll(st,
        "INSERT INTO ClassInfo VALUES(1, 10, 'Warrior')",
        "INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL', 1)",
        "INSERT INTO StageDifficultySettingInfo VALUES(1, 'NORMAL', '0', '0')",
        "INSERT INTO StageInfo VALUES(1,'" + STAGE_ID + "','STAGE','0','0','10','RuleL084','(8,12)','','1','true','false','(1,99)','0','1','false','(10.0, 20.0)','l084.xml')",
        "INSERT INTO Sector VALUES(1,'StageInfo','1','0','" + SECTOR_BOSS + "','0,0,0','boss.sec','(12.5, 24.5)','(12.5, 0.0, 24.5)','true')",
        "INSERT INTO NpcInfo VALUES(1,'" + SERVICE_NPC + "','NPC')",
        "INSERT OR REPLACE INTO stage_difficulty_rule VALUES('" + STAGE_ID + "','NORMAL')",
        "INSERT OR REPLACE INTO stage_settlement_rule VALUES('RuleL084','NORMAL','SS','" + ruleXml + "','test')",
        "INSERT OR REPLACE INTO gameplay_setting VALUES('stage.quick_service_npc','" + SERVICE_NPC + "'),('progression.max_level','150'),('progression.experience_multiplier','1')",
        "INSERT INTO character_exp_curve VALUES(10,1000),(11,2000)",
        "INSERT INTO account(id, login, password_hash) VALUES(1, 'l084u', 'h')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(" + CHAR_ID + ", 1, 0, 'L084Hero', 10, 10, 1000)",
        "INSERT INTO character_progression(character_id, skill_points) VALUES(" + CHAR_ID + ", 0)",
        "INSERT INTO character_stage_license VALUES(" + CHAR_ID + ",'" + STAGE_ID + "','NORMAL',1,'NORMAL','TEST')");
  }

  private static void execAll(Statement st, String... statements) throws Exception {
    for (String sql : statements) {
      st.execute(sql);
    }
  }

  private static void addColumnIfMissing(Statement st, String table, String column, String def)
      throws Exception {
    try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return;
        }
      }
    }
    st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + def);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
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
