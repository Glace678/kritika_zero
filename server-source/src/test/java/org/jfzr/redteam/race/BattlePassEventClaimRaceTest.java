/* 【模块职责】在真实隔离 SQLite 上复现 L086 跨赛季战令积分/权益泄漏（P2a）、过期权益续购被 MAX 锁死（P2b）及 32 线程单阶并发领奖阴性对照（P1），并自测验证 L086_BattlePassSeasonGuard 全部防御能力。
 * 【上游入口与下游输出】独立 main 入口创建临时 SQLite 数据库，通过 P12ProgressionMiscService、BattlePassRewardService、P12WaveStateDao 与 L086_BattlePassSeasonGuard 校验落库状态与并发去重。
 * 【线程模型与不变量】测试独占临时库并在退出时清理；P1 使用 32 线程同步栅栏并发压测 0x9ECF，确保严格 1 次发奖、31 次重复拒绝与 1 条领奖回执。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先运行 python3 server-source/build.py，再用 JDK 21 编译并执行 org.jfzr.redteam.race.BattlePassEventClaimRaceTest（JFZR_RESOURCE_ROOT=resource-minimal）。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L086_BattlePassSeasonGuard;
import org.jfzr.session.Session;

/**
 * Live SQLite regression and concurrency test covering L086 P2a cross-season leak, P2b expired
 * entitlement repurchase lock, P1 32-thread single-step claim negative control, and guard capsule.
 */
public final class BattlePassEventClaimRaceTest {
  private static final byte[] EMPTY = new byte[0];
  private static final int OP_ROYAL = P12ProgressionMiscService.OP_SELECT_BP_ROYAL;
  private static final int OP_REWARD = P12ProgressionMiscService.OP_REWARD_BATTLE_PASS;
  private static final int RACE_THREADS = 32;

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private BattlePassEventClaimRaceTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    seedBaseTables();
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l086-battlepass-race-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      BattlePassEventClaimRaceTest suite = new BattlePassEventClaimRaceTest(database);
      suite.runAll();
      P12WaveRouter.shutdownBatchEngine(database);
      System.out.println(
          "BattlePassEventClaimRaceTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    testP2aCrossSeasonLeakAndGuard();
    testP2bExpiredRepurchaseLockAndGuard();
    testP1SingleStep32ThreadConcurrencyNegativeControl();
  }

  private void testP2aCrossSeasonLeakAndGuard() throws Exception {
    int charId = 201;
    long tS1 = 1_700_000_100L;
    long tS2 = 1_700_100_000L;
    long nowMillis = System.currentTimeMillis();

    // Seed S1 history: 500 claimed daily points and legacy permanent entitlement.
    configureSeasonWithTimestamp("S1", false, 50, 2, tS1 - 100L);
    configureSeasonWithTimestamp("S2", true, 50, 2, tS2);
    insertDailyMission(charId, "s1_daily_1", "2026-11-01", tS1 - 50L, tS1, 300);
    insertDailyMission(charId, "s1_daily_2", "2026-11-02", tS1 - 40L, tS1 + 10L, 200);
    dao.grantEntitlement(charId, "battle_pass:1001", 1, 0L);

    // 1. Reproduce baseline P2a leak on unwired BattlePassRewardService in S2.
    Session veteran = offlineSession(charId, 2001);
    long goldBefore = queryGold(charId);
    Map<String, Object> royalReply = invokeDirect(veteran, charId, OP_ROYAL, EMPTY);
    check(intVal(royalReply, "Result") == 0, "P2a baseline: 0xF250 leaks S1 entitlement into S2");
    int s2Step =
        queryInt(
            "SELECT unlocked_step FROM battle_pass_progress "
                + "WHERE character_id=" + charId + " AND season_id='S2'");
    int s2Royal =
        queryInt(
            "SELECT royal_unlocked FROM battle_pass_progress "
                + "WHERE character_id=" + charId + " AND season_id='S2'");
    check(s2Step == 5, "P2a baseline: s2_unlocked_step leaked as 5, got " + s2Step);
    check(s2Royal == 1, "P2a baseline: s2_royal leaked as 1, got " + s2Royal);

    byte[] paidStep5 = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> claimReply = invokeDirect(veteran, charId, OP_REWARD, paidStep5);
    long goldDelta = queryGold(charId) - goldBefore;
    check(
        intVal(claimReply, "Result") == BattlePassRewardService.RESULT_OK,
        "P2a baseline: 0x9ECF paid step 5 succeeds in S2");
    check(goldDelta == 3000L, "P2a baseline: gold_delta=3000, got " + goldDelta);

    // 2. Verify L086_BattlePassSeasonGuard blocks both cross-season points and entitlements.
    try (Connection conn = db.open()) {
      int guardedS2Points =
          L086_BattlePassSeasonGuard.readSeasonScopedDailyPoints(conn, charId, "S2");
      check(
          guardedS2Points == 0,
          "P2a guard: S2 scoped daily points must be 0, got " + guardedS2Points);

      insertDailyMission(charId, "s2_daily_1", "2026-12-01", tS2 + 10L, tS2 + 20L, 120);
      int guardedS2AfterNewMission =
          L086_BattlePassSeasonGuard.readSeasonScopedDailyPoints(conn, charId, "S2");
      check(
          guardedS2AfterNewMission == 120,
          "P2a guard: S2 scoped daily points counts only S2 missions (120), got "
              + guardedS2AfterNewMission);

      check(
          !L086_BattlePassSeasonGuard.hasSeasonScopedPaidEntitlement(conn, charId, "S2", nowMillis),
          "P2a guard: legacy battle_pass:1001 must not unlock S2");

      String s1Key = L086_BattlePassSeasonGuard.seasonScopedProductKey("S1", 1001L);
      L086_BattlePassSeasonGuard.upsertEntitlementSafeInTx(conn, charId, s1Key, 1, 0L, nowMillis);
      check(
          !L086_BattlePassSeasonGuard.hasSeasonScopedPaidEntitlement(conn, charId, "S2", nowMillis),
          "P2a guard: S1 scoped key must not unlock S2");

      String s2Key = L086_BattlePassSeasonGuard.seasonScopedProductKey("S2", 2002L);
      check("battle_pass:S2:2002".equals(s2Key), "P2a guard: seasonScopedProductKey format");
      L086_BattlePassSeasonGuard.upsertEntitlementSafeInTx(conn, charId, s2Key, 1, 0L, nowMillis);
      check(
          L086_BattlePassSeasonGuard.hasSeasonScopedPaidEntitlement(conn, charId, "S2", nowMillis),
          "P2a guard: S2 scoped key unlocks S2");
      check(
          !L086_BattlePassSeasonGuard.hasSeasonScopedPaidEntitlement(conn, charId, "S3", nowMillis),
          "P2a guard: S2 scoped key must not leak to S3");
    }
  }

  private void testP2bExpiredRepurchaseLockAndGuard() throws Exception {
    int charId = 202;
    long nowMillis = System.currentTimeMillis();
    long tPast = nowMillis - 3_600_000L;
    long tFuture = nowMillis + 3_600_000L;
    String s2Key = L086_BattlePassSeasonGuard.seasonScopedProductKey("S2", 3003L);

    // 1. Reproduce baseline P2b lock: grantEntitlement(0L) stays stuck at T_past.
    dao.grantEntitlement(charId, s2Key, 1, tPast);
    dao.grantEntitlement(charId, s2Key, 1, 0L);
    long stuckExpiry = queryEntitlementExpiry(charId, s2Key);
    check(
        stuckExpiry == tPast,
        "P2b baseline: MAX(expires_at, excluded.expires_at) locks expiry at T_past");

    // 2. Verify pure merge helper semantics.
    check(
        L086_BattlePassSeasonGuard.mergeEntitlementExpiry(tPast, 0L) == 0L,
        "P2b guard: mergeEntitlementExpiry(T_past, 0) must return 0");
    check(
        L086_BattlePassSeasonGuard.mergeEntitlementExpiry(0L, tPast) == 0L,
        "P2b guard: mergeEntitlementExpiry(0, T_past) must return 0");
    check(
        L086_BattlePassSeasonGuard.mergeEntitlementExpiry(tPast, tFuture) == tFuture,
        "P2b guard: mergeEntitlementExpiry(T_past, T_future) must return T_future");

    // 3. Verify upsertEntitlementSafeInTx restores permanent 0 and activates entitlement.
    int newQty =
        dao.runAtomic(
            true,
            conn ->
                L086_BattlePassSeasonGuard.upsertEntitlementSafeInTx(
                    conn, charId, s2Key, 1, 0L, nowMillis));
    long healedExpiry = queryEntitlementExpiry(charId, s2Key);
    check(newQty == 3, "P2b guard: upsertEntitlementSafeInTx increments quantity to 3");
    check(healedExpiry == 0L, "P2b guard: expires_at restored to permanent 0, got " + healedExpiry);
    try (Connection conn = db.open()) {
      check(
          L086_BattlePassSeasonGuard.hasSeasonScopedPaidEntitlement(conn, charId, "S2", nowMillis),
          "P2b guard: healed permanent entitlement is active for S2");
    }
  }

  private void testP1SingleStep32ThreadConcurrencyNegativeControl() throws Exception {
    int charId = 203;
    configureSeasonWithTimestamp("S1", true, 50, 2, 1_700_000_000L);
    configureSeasonWithTimestamp("S2", false, 50, 2, 1_700_000_000L);
    BattlePassRewardService.advanceProgress(dao, charId, "S1", 5);
    long goldBefore = queryGold(charId);

    CountDownLatch ready = new CountDownLatch(RACE_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger granted = new AtomicInteger();
    AtomicInteger duplicate = new AtomicInteger();
    AtomicInteger unexpected = new AtomicInteger();

    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
      for (int i = 0; i < RACE_THREADS; i++) {
        futures.add(
            pool.submit(
                () ->
                    runConcurrentClaim(
                        charId, ready, start, granted, duplicate, unexpected)));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    int claimRows =
        queryInt(
            "SELECT COUNT(*) FROM progression_reward_claim "
                + "WHERE character_id=" + charId + " AND reward_key='S1_g1_s5'");
    long goldDelta = queryGold(charId) - goldBefore;
    check(granted.get() == 1, "P1 negative control: granted must be 1, got " + granted.get());
    check(
        duplicate.get() == RACE_THREADS - 1,
        "P1 negative control: duplicate must be 31, got " + duplicate.get());
    check(
        unexpected.get() == 0,
        "P1 negative control: unexpected outcomes must be 0, got " + unexpected.get());
    check(claimRows == 1, "P1 negative control: claim_rows must be 1, got " + claimRows);
    check(goldDelta == 1000L, "P1 negative control: goldDelta must be 1000, got " + goldDelta);
  }

  private void runConcurrentClaim(
      int charId,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicInteger granted,
      AtomicInteger duplicate,
      AtomicInteger unexpected) {
    Session session = offlineSession(charId, 2003);
    byte[] freeStep5 = new PacketWriter().u32(1).u32(5).toByteArray();
    ready.countDown();
    try {
      start.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      unexpected.incrementAndGet();
      return;
    }
    Map<String, Object> reply = invokeDirect(session, charId, OP_REWARD, freeStep5);
    int result = intVal(reply, "Result");
    if (result == BattlePassRewardService.RESULT_OK
        && Boolean.TRUE.equals(reply.get("RewardGranted"))) {
      granted.incrementAndGet();
    } else if (result == BattlePassRewardService.RESULT_ALREADY_CLAIMED
        && Boolean.TRUE.equals(reply.get("DuplicateClaim"))) {
      duplicate.incrementAndGet();
    } else {
      unexpected.incrementAndGet();
    }
  }

  private void seedBaseTables() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, "
              + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, "
              + "points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))");
      for (int id = 201; id <= 203; id++) {
        st.execute(
            "INSERT INTO account(id,login,cash_point) VALUES(" + id + ",'l086_user_" + id + "',2000)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
                + id + "," + id + ",0,'L086Hero" + id + "',50,10000)");
      }
    }
  }

  private void configureSeasonWithTimestamp(
      String seasonId, boolean active, int maxStep, int maxGrade, long updatedAtSec)
      throws Exception {
    BattlePassRewardService.configureSeason(dao, seasonId, active, maxStep, maxGrade);
    dao.runAtomic(
        true,
        conn -> {
          String sql = "UPDATE battle_pass_season SET updated_at = ? WHERE season_id = ?";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, updatedAtSec);
            ps.setString(2, seasonId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private void insertDailyMission(
      long owner, String mission, String period, long acceptedAt, long claimedAt, int points)
      throws Exception {
    String sql =
        "INSERT OR REPLACE INTO p4_daily_mission"
            + "(owner,mission,period,accepted_at,claimed_at,points) VALUES(?,?,?,?,?,?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, mission);
      ps.setString(3, period);
      ps.setLong(4, acceptedAt);
      ps.setLong(5, claimedAt);
      ps.setInt(6, points);
      ps.executeUpdate();
    }
  }

  private Session offlineSession(int characterId, int serial) {
    Session session = new Session("l086-offline-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("l086_user_" + characterId);
    session.playerSerial(serial);
    return session;
  }

  private Map<String, Object> invokeDirect(
      Session session, int characterId, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("Result", 0);
    P12ProgressionMiscService.handleWave4(
        dao, characterId, session, "DailyTodoSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private long queryGold(int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character gold row missing for " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private long queryEntitlementExpiry(int characterId, String productKey) throws Exception {
    String sql =
        "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id=? AND product_key=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, productKey);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "entitlement row missing for " + characterId + "/" + productKey);
        return rs.getLong(1);
      }
    }
  }

  private int queryInt(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned empty: " + sql);
      return rs.getInt(1);
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("BattlePassEventClaimRaceTest failed: " + message);
    }
    assertions++;
  }
}
