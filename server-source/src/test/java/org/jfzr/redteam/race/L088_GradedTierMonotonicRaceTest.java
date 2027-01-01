// 【模块职责】32 线程并发齐射复现未接线 StageGradedRewardStore 水位倒退，并验证 L088_RankingConcurrencyGuard 单调不退化与同档防重。
// 【上游入口与下游输出】独立 main 入口；驱动 P12WaveRouter、StageGradedRewardStore 与 L088_RankingConcurrencyGuard 读写临时 SQLite。
// 【线程模型与不变量】32 线程 CyclicBarrier 并发争抢 1..5 档奖励，每档严格仅发放 1 次，单调水位恒等于 maxClaimed（5）且不因乱序倒退。
// 【安全修改指南（供人类与轻量 AI 阅读）】接线 StageGradedRewardStore.java:L278 或变更 L088_RankingConcurrencyGuard 后运行本测试验证。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.redteam.guards.L088_RankingConcurrencyGuard;
import org.jfzr.session.Session;

public final class L088_GradedTierMonotonicRaceTest {
  private static final int CONCURRENCY_THREADS = 32;
  private static final int MAX_TIER = 5;
  private static final int RACE_ROUNDS = 4;
  private static final String STAGE_ID = StageGradedRewardStore.DEFAULT_GRADED_STAGE;
  private static final String PROGRESSION_KEY =
      L088_RankingConcurrencyGuard.GRADED_REWARD_LAST_TIER_KEY;

  private static int assertions = 0;

  private L088_GradedTierMonotonicRaceTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l088-graded-tier-race-");
    Path dbPath = tempDir.resolve("graded_tier_race.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      configureAllTiers(dao);
      verifyUnwiredBaselineRegression(db, dao, 88201);
      verify32ThreadConcurrentClaimsNoDoubleGrant(db, dao, 88202);
      verify32ThreadMonotonicWatermarkRace(dao, 88210);
      verifyEdgeCasesFirstClaimAndStageSwitch(dao, 88230, 88231);
      System.out.println(
          "L088_GradedTierMonotonicRaceTest PASSED (assertions="
              + assertions
              + ", maxClaimed="
              + MAX_TIER
              + ", progressionLastTier="
              + MAX_TIER
              + ")");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTempSqlite(dbPath, tempDir);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INT, level INT NOT NULL, exp INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
              + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
              + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute("CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
      st.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");

      st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level', '70')");
      st.execute("INSERT INTO character_exp_curve VALUES(10, 10000), (11, 15000), (12, 20000)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(101, 'Consume_GradedPotion', 'CONSUME_TAB', 99, 0, 'MIDDLE', 0.0)");
      st.execute("INSERT INTO game_character VALUES(88201, 88201, 10, 0), (88202, 88202, 10, 0)");
    }
  }

  private static void configureAllTiers(P12WaveStateDao dao) {
    for (int tier = 1; tier <= MAX_TIER; tier++) {
      StageGradedRewardStore.configureTierReward(
          dao, STAGE_ID, tier, "Consume_GradedPotion", tier, tier * 100L);
    }
  }

  /**
   * Reproduces Check 8 on the unwired StageGradedRewardStore:
   * claiming tier 5 then tier 3 leaves maxClaimed=5 while graded_reward_last_tier regresses to 3.
   */
  private static void verifyUnwiredBaselineRegression(
      Database db, P12WaveStateDao dao, int charId) {
    StageGradedRewardStore.recordGradedClear(dao, charId, STAGE_ID, MAX_TIER, 2, 35_000L);
    Session session = makeSession(charId, "BaselineHero");

    long tier5Cleared = dispatchGradedClaim(db, session, 5);
    check(tier5Cleared == 5L, "baseline tier 5 claim granted");
    check(
        StageGradedRewardStore.maxClaimedGradedTier(dao, charId, STAGE_ID) == 5,
        "baseline maxClaimed is 5 after tier 5 claim");
    check(
        dao.loadProgressionLevel(charId, PROGRESSION_KEY, 0) == 5,
        "baseline progressionLastTier is 5 after tier 5 claim");

    long tier3Cleared = dispatchGradedClaim(db, session, 3);
    check(tier3Cleared == 3L, "baseline out-of-order tier 3 claim granted");
    int maxClaimed = StageGradedRewardStore.maxClaimedGradedTier(dao, charId, STAGE_ID);
    int progressionLastTier = dao.loadProgressionLevel(charId, PROGRESSION_KEY, 0);
    check(maxClaimed == 5, "baseline maxClaimed stays 5, got " + maxClaimed);
    check(
        progressionLastTier == 3,
        "baseline Check 8 defect reproduced: unwired progressionLastTier regressed to 3, got "
            + progressionLastTier);

    long dupTier5 = dispatchGradedClaim(db, session, 5);
    check(dupTier5 == 0L, "duplicate tier 5 claim rejected");
  }

  /**
   * Fires 32 threads via CyclicBarrier across tiers 1..5 on StageGradedRewardStore to verify
   * each tier is granted strictly once with zero double-grants.
   */
  private static void verify32ThreadConcurrentClaimsNoDoubleGrant(
      Database db, P12WaveStateDao dao, int charId) throws Exception {
    StageGradedRewardStore.recordGradedClear(dao, charId, STAGE_ID, MAX_TIER, 2, 30_000L);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try {
      CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_THREADS);
      AtomicInteger totalGrants = new AtomicInteger(0);
      AtomicIntegerArray perTierGrants = new AtomicIntegerArray(MAX_TIER + 1);
      List<Callable<Void>> tasks = new ArrayList<>(CONCURRENCY_THREADS);
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        int tier = ((i * 3) % MAX_TIER) + 1;
        String account = "RaceHero_" + i;
        tasks.add(
            () -> {
              Session session = makeSession(charId, account);
              barrier.await();
              long cleared = dispatchGradedClaim(db, session, tier);
              if (cleared > 0L) {
                totalGrants.incrementAndGet();
                perTierGrants.incrementAndGet((int) cleared);
              }
              return null;
            });
      }
      awaitAll(pool.invokeAll(tasks));
      check(totalGrants.get() == MAX_TIER, "exactly 5 total grants across 32 threads, got " + totalGrants.get());
      for (int tier = 1; tier <= MAX_TIER; tier++) {
        check(
            perTierGrants.get(tier) == 1,
            "tier " + tier + " granted strictly once, got " + perTierGrants.get(tier));
      }
      check(
          queryLong(db, "SELECT COUNT(*) FROM g12_graded_reward_claim WHERE character_id=?", charId)
              == MAX_TIER,
          "claim table has exactly 5 rows");
      check(
          queryLong(
                  db,
                  "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                      + "WHERE character_id=? AND item_id=?",
                  charId,
                  "Consume_GradedPotion")
              == 15L,
          "inventory total stack_count equals 1+2+3+4+5=15 (no double grant)");
      check(
          StageGradedRewardStore.maxClaimedGradedTier(dao, charId, STAGE_ID) == MAX_TIER,
          "maxClaimedGradedTier equals 5 after 32-thread salvo");
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Simulates the post-lock 1-line L278 wiring across 32 concurrent threads and multiple rounds:
   * atomic claim deduplication in g12_graded_reward_claim + monotonic watermark write via
   * L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier.
   */
  private static void verify32ThreadMonotonicWatermarkRace(P12WaveStateDao dao, int baseCharId)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try {
      for (int round = 0; round < RACE_ROUNDS; round++) {
        int charId = baseCharId + round;
        runWiredMonotonicRound(pool, dao, charId);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runWiredMonotonicRound(
      ExecutorService pool, P12WaveStateDao dao, int charId) throws Exception {
    CyclicBarrier claimBarrier = new CyclicBarrier(CONCURRENCY_THREADS);
    CyclicBarrier watermarkBarrier = new CyclicBarrier(MAX_TIER);
    AtomicIntegerArray perTierWins = new AtomicIntegerArray(MAX_TIER + 1);
    List<Callable<Void>> tasks = new ArrayList<>(CONCURRENCY_THREADS);
    for (int i = 0; i < CONCURRENCY_THREADS; i++) {
      int tier = (i % MAX_TIER) + 1;
      tasks.add(
          () -> {
            claimBarrier.await();
            boolean claimed = tryInsertClaimRow(dao, charId, STAGE_ID, tier);
            if (!claimed) {
              return null;
            }
            perTierWins.incrementAndGet(tier);
            watermarkBarrier.await();
            int effective =
                L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(
                    dao, charId, STAGE_ID, tier);
            check(
                effective >= tier && effective <= MAX_TIER,
                "monotonic return must be >= claimed tier " + tier + ", got " + effective);
            return null;
          });
    }
    awaitAll(pool.invokeAll(tasks));
    for (int tier = 1; tier <= MAX_TIER; tier++) {
      check(perTierWins.get(tier) == 1, "wired round tier " + tier + " won strictly once");
    }
    int maxClaimed = StageGradedRewardStore.maxClaimedGradedTier(dao, charId, STAGE_ID);
    int progressionLastTier = dao.loadProgressionLevel(charId, PROGRESSION_KEY, 0);
    check(maxClaimed == MAX_TIER, "wired round maxClaimed == 5, got " + maxClaimed);
    check(
        progressionLastTier == maxClaimed,
        "wired round progressionLastTier ("
            + progressionLastTier
            + ") must equal maxClaimed ("
            + maxClaimed
            + ")");
  }

  private static boolean tryInsertClaimRow(
      P12WaveStateDao dao, int charId, String stageId, int tier) {
    long now = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT OR IGNORE INTO g12_graded_reward_claim "
                  + "(character_id, stage_id, reward_tier, claimed_at) VALUES (?, ?, ?, ?)";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, charId);
            ps.setString(2, stageId);
            ps.setInt(3, tier);
            ps.setLong(4, now);
            return ps.executeUpdate() == 1;
          }
        });
  }

  private static void verifyEdgeCasesFirstClaimAndStageSwitch(
      P12WaveStateDao dao, int firstClaimCharId, int stageSwitchCharId) {
    check(
        dao.loadProgressionLevel(firstClaimCharId, PROGRESSION_KEY, 0) == 0,
        "empty watermark defaults to 0 before first claim");
    int first =
        L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(
            dao, firstClaimCharId, STAGE_ID, 2);
    check(first == 2, "first claim from empty watermark writes tier 2");
    check(
        STAGE_ID.equals(dao.loadProgressionValue(firstClaimCharId, PROGRESSION_KEY, "")),
        "first claim records stageId text");

    L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(
        dao, stageSwitchCharId, STAGE_ID, 5);
    int lowerOtherStage =
        L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(
            dao, stageSwitchCharId, "CHAOS_TOWER_GRADED", 3);
    check(lowerOtherStage == 5, "lower tier on switched stage does not downgrade watermark");
    check(
        STAGE_ID.equals(dao.loadProgressionValue(stageSwitchCharId, PROGRESSION_KEY, "")),
        "lower tier on switched stage preserves previous high-tier stageId");

    int equalOtherStage =
        L088_RankingConcurrencyGuard.upsertMonotonicGradedRewardTier(
            dao, stageSwitchCharId, "CHAOS_TOWER_GRADED", 5);
    check(equalOtherStage == 5, "equal tier on switched stage keeps maxClaimed=5");
    check(
        "CHAOS_TOWER_GRADED"
            .equals(dao.loadProgressionValue(stageSwitchCharId, PROGRESSION_KEY, "")),
        "equal/higher tier updates stageId text while keeping monotonic watermark");
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("l088-graded-" + charId + "-" + account, null, null);
    session.accountId(charId);
    session.account(account);
    session.characterId(charId);
    session.playerSerial(charId * 10);
    return session;
  }

  private static long dispatchGradedClaim(Database db, Session session, int tier) {
    List<Packet> replies = new ArrayList<>(1);
    byte[] body = new PacketWriter().u32(tier).toByteArray();
    boolean handled =
        P12WaveRouter.dispatch(
            db, session, new Packet(P12CombatStageService.OP_REQUEST_GRADED_REWARD, body), replies::add);
    check(handled && replies.size() == 1, "0x7408 RequestGradedReward dispatched with 1 reply");
    P12BinaryWireCodec.RouteSchema schema =
        P12BinaryWireCodec.route(P12CombatStageService.OP_REQUEST_GRADED_REWARD);
    check(schema != null, "0x7408 wire schema present");
    PacketReader reader = new PacketReader(replies.get(0).body());
    QuestCodec.readString(reader); // MvpPlayerId
    reader.u32(); // MvpPlayerClass
    return reader.u32(); // ClearedSectorCount
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void awaitAll(List<Future<Void>> futures) throws Exception {
    for (Future<Void> future : futures) {
      future.get();
    }
  }

  private static void deleteTempSqlite(Path dbPath, Path tempDir) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(tempDir);
  }
}
