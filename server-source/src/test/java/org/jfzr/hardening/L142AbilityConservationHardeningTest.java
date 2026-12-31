/* 【模块职责】L142 能力点全账本守恒、非负与整型防回绕守卫及装配 effectId 白名单回归测试。
 * 【上游入口与下游输出】直接调用 AbilityLedger 与 P12WaveRouter 在隔离临时 SQLite 库验证不变量。
 * 【线程模型与不变量】独立临时库与批引擎，含多线程并发加点/升级压测，结束后彻底清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main，保持总点数恒等守恒。
 */

package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.progression.social.AbilityLedger.EquippedAbility;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class L142AbilityConservationHardeningTest {
  private static final long ACCOUNT_A = 4294967401L;
  private static final long ACCOUNT_B = 4294967402L;
  private static final int OP_UPGRADE = P12ProgressionMiscService.OP_UPGRADE_ABILITY;
  private static final int OP_EQUIP = P12ProgressionMiscService.OP_EQUIP_ABILITIES;
  private static final String EFFECT_VALID = "DoubleSlash_Increase_Skill_Damage";
  private static final String EFFECT_PUNCT = "Skill-1.Bonus_2";

  private final AtomicInteger checks = new AtomicInteger();
  private final Database db;
  private final P12WaveStateDao dao;

  private L142AbilityConservationHardeningTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(4294967401,'L142A'),(4294967402,'L142B')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,4294967401,0,'HeroA',60),(202,4294967401,1,'HeroB',60),"
          + "(203,4294967401,2,'HeroC',60),(204,4294967401,3,'HeroD',60),"
          + "(205,4294967402,0,'HeroE',60),(206,4294967402,1,'HeroF',60)");
    }
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("l142-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private long queryLong(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getLong(1);
    }
  }

  private void execSql(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private boolean claimExists(int characterId, String claimKey) throws Exception {
    String sql = "SELECT count(*) FROM p12_progression_state WHERE character_id=? AND state_key=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, "ability_point_claim:" + claimKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0L;
      }
    }
  }

  private void expectRejected(Runnable action, String context) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks.incrementAndGet();
      return;
    }
    throw new AssertionError(context + ": expected BusinessRejectionException");
  }

  private void verifyEffectSpecificPointsCountedInCap() throws Exception {
    // Character 201: effect-specific prefix rows + spent level must count toward maxPointsCap=10.
    dao.upsertProgressionState(201, "ability_points:" + EFFECT_VALID, EFFECT_VALID, 6);
    dao.upsertProgressionState(201, "ability:" + EFFECT_VALID, EFFECT_VALID, 2);

    int poolAfterFirst = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 201, 5, 10, "eff_cap_1"));
    check(poolAfterFirst == 2, "expected only 2 granted (6 effect + 2 level + 2 pool = 10), got "
        + poolAfterFirst);

    int poolAfterSecond = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 201, 4, 10, "eff_cap_2"));
    check(poolAfterSecond == 2, "cap already reached; pool must stay 2, got " + poolAfterSecond);

    // Character 202: non-POOL ability_points row must also count toward maxPointsCap=5.
    dao.upsertProgressionState(202, AbilityLedger.POINTS_POOL_KEY, EFFECT_VALID, 5);
    int poolChar202 = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 202, 3, 5, "non_pool_cap_1"));
    check(poolChar202 == 0, "non-POOL row at cap=5 must block grant, got " + poolChar202);
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=202 AND state_key='ability_points'") == 5L,
        "non-POOL row must remain intact when grant headroom is 0");
  }

  private void verifyNegativePoolRejectedWithoutConsumingClaim() throws Exception {
    // Seed corrupt negative POOL row for character 203.
    dao.upsertProgressionState(203, AbilityLedger.POINTS_POOL_KEY,
        AbilityLedger.POINTS_POOL_VALUE, -5);

    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 203, 3, 10, "neg_claim_tx")),
        "negative pool inside runAtomic");
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=203 AND state_key='ability_points'") == -5L,
        "negative pool must remain -5 (not -2)");
    check(!claimExists(203, "neg_claim_tx"), "tx rejection must not consume claimKey");

    // Also verify on a direct auto-commit Connection (no outer transaction).
    try (Connection conn = db.open()) {
      expectRejected(() -> {
        try {
          AbilityLedger.grantAbilityPoints(conn, 203, 3, 10, "neg_claim_autocommit");
        } catch (BusinessRejectionException rejected) {
          throw rejected;
        } catch (Exception other) {
          throw new RuntimeException(other);
        }
      }, "negative pool on auto-commit connection");
    }
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=203 AND state_key='ability_points'") == -5L,
        "auto-commit negative pool must remain -5");
    check(!claimExists(203, "neg_claim_autocommit"),
        "auto-commit rejection must not consume claimKey");
  }

  private void verifyIntMaxOverflowAndDeltaGuards() throws Exception {
    // delta <= 0 rejected without claim consumption.
    for (int badDelta : new int[] {0, -1, Integer.MIN_VALUE}) {
      String key = "bad_delta_" + badDelta;
      expectRejected(() -> dao.runAtomic(true, conn ->
          AbilityLedger.grantAbilityPoints(conn, 204, badDelta, 10, key)),
          "delta=" + badDelta);
      check(!claimExists(204, key), "bad delta must not consume claimKey " + key);
    }

    // Exact Integer.MAX_VALUE boundary succeeds, then further grants cannot overflow.
    dao.upsertProgressionState(204, AbilityLedger.POINTS_POOL_KEY,
        AbilityLedger.POINTS_POOL_VALUE, Integer.MAX_VALUE - 2);
    int atMax = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 204, 5, Integer.MAX_VALUE, "reach_max"));
    check(atMax == Integer.MAX_VALUE, "expected exact Integer.MAX_VALUE, got " + atMax);

    int stillMax = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 204, 1, Integer.MAX_VALUE, "beyond_max"));
    check(stillMax == Integer.MAX_VALUE, "must stay at Integer.MAX_VALUE, got " + stillMax);

    // Direct creditPoolPoints overflow check via reflection.
    Method creditMethod = AbilityLedger.class.getDeclaredMethod(
        "creditPoolPoints", Connection.class, int.class, int.class, long.class);
    creditMethod.setAccessible(true);
    expectRejected(() -> dao.runAtomic(true, conn -> {
      try {
        return (int) creditMethod.invoke(null, conn, 204, 1, System.currentTimeMillis());
      } catch (InvocationTargetException wrapped) {
        if (wrapped.getCause() instanceof BusinessRejectionException rejected) {
          throw rejected;
        }
        throw new RuntimeException(wrapped.getCause());
      } catch (Exception other) {
        throw new RuntimeException(other);
      }
    }), "creditPoolPoints overflow at Integer.MAX_VALUE");
    check(queryLong("SELECT level_value FROM p12_progression_state "
        + "WHERE character_id=204 AND state_key='ability_points'") == Integer.MAX_VALUE,
        "overflow attempt must not wrap pool value");

    // Corrupted > Integer.MAX_VALUE row in SQLite must be rejected without consuming claimKey.
    execSql("UPDATE p12_progression_state SET level_value=2147483648 "
        + "WHERE character_id=204 AND state_key='ability_points'");
    expectRejected(() -> dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 204, 1, Integer.MAX_VALUE, "corrupt_high")),
        "corrupted > Integer.MAX_VALUE pool");
    check(!claimExists(204, "corrupt_high"), "corrupt high pool must not consume claimKey");

    // Saturating sum near Integer.MAX_VALUE + effect points must not wrap negative.
    dao.upsertProgressionState(204, AbilityLedger.POINTS_POOL_KEY,
        AbilityLedger.POINTS_POOL_VALUE, 0);
    dao.upsertProgressionState(204, "ability_points:" + EFFECT_VALID,
        EFFECT_VALID, Integer.MAX_VALUE);
    dao.upsertProgressionState(204, "ability:" + EFFECT_VALID, EFFECT_VALID, 50);
    int saturated = dao.runAtomic(true, conn ->
        AbilityLedger.grantAbilityPoints(conn, 204, 10, Integer.MAX_VALUE, "sat_check"));
    check(saturated == 0, "saturated totalEarned must block grant, got " + saturated);
  }

  private void verifyEquipEffectIdWhitelist() {
    Session hero = actor(205, ACCOUNT_B, "L142B");
    dao.upsertProgressionState(205, "ability:" + EFFECT_VALID, EFFECT_VALID, 3);
    dao.upsertProgressionState(205, "ability:" + EFFECT_PUNCT, EFFECT_PUNCT, 1);

    // Valid equip establishes baseline.
    byte[] validReq = encodeEquipPayload(new int[] {0, 1}, new String[] {EFFECT_VALID, EFFECT_PUNCT});
    check(dispatchEquipResult(hero, validReq) == 0, "valid equip must succeed");
    List<EquippedAbility> baseline = AbilityLedger.loadEquipped(dao, 205);
    check(baseline.size() == 2, "baseline must have 2 equipped slots");

    // Malformed effectIds must be rejected by requireValidEffectId without mutating slots.
    String[] badIds = {
        "bad;id!",
        "foo' OR 1=1--",
        "bad/path",
        "bad space",
        "a".repeat(65),
        ""
    };
    for (String badId : badIds) {
      byte[] badReq = encodeEquipPayload(new int[] {0}, new String[] {badId});
      check(dispatchEquipResult(hero, badReq) == 1,
          "malformed effectId must be rejected: " + badId);
    }
    check(baseline.equals(AbilityLedger.loadEquipped(dao, 205)),
        "rejected malformed equips must not mutate baseline slots");
  }

  private void verifyConcurrentGrantAndUpgradeConservation() throws Exception {
    Session hero = actor(206, ACCOUNT_B, "L142B");
    int maxCap = 40;
    int grantTasks = 60;
    int upgradeTasks = 60;
    ExecutorService pool = Executors.newFixedThreadPool(8);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < grantTasks; i++) {
        final String claim = "conc_grant_" + i;
        futures.add(pool.submit((Callable<Void>) () -> {
          start.await();
          dao.runAtomic(true, conn ->
              AbilityLedger.grantAbilityPoints(conn, 206, 1, maxCap, claim));
          return null;
        }));
      }
      for (int i = 0; i < upgradeTasks; i++) {
        final String effect = (i % 2 == 0) ? EFFECT_VALID : EFFECT_PUNCT;
        futures.add(pool.submit((Callable<Void>) () -> {
          start.await();
          List<Packet> out = new ArrayList<>();
          P12WaveRouter.dispatch(db, hero,
              new Packet(OP_UPGRADE, RoleListBuilder.wstr(effect)), out::add);
          return null;
        }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    P12WaveRouter.flushBatchEngine(db);
    long unspent = queryLong("SELECT COALESCE(SUM(level_value), 0) FROM p12_progression_state "
        + "WHERE character_id=206 AND (state_key='ability_points' "
        + "OR state_key LIKE 'ability\\_points:%' ESCAPE '\\') AND level_value > 0");
    long spentLevels = queryLong("SELECT COALESCE(SUM(level_value), 0) FROM p12_progression_state "
        + "WHERE character_id=206 AND state_key LIKE 'ability:%' AND level_value > 0");
    check(unspent >= 0L, "unspent pool must be non-negative: " + unspent);
    check(spentLevels >= 0L, "spent levels must be non-negative: " + spentLevels);
    check(unspent + spentLevels == maxCap,
        "strict conservation violated: unspent=" + unspent + " + spent=" + spentLevels
            + " != cap=" + maxCap);
  }

  private int dispatchEquipResult(Session session, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, P12WaveRouter.batchEngineFor(db), session, new Packet(OP_EQUIP, body), emitted::add);
    check(handled && emitted.size() == 1, "equip dispatch failed");
    Packet reply = emitted.getFirst();
    check(reply.opcode() == 0xACDA, "expected S2C 0xACDA, got 0x" + Integer.toHexString(reply.opcode()));
    return new SocialBody(reply).number();
  }

  private static byte[] encodeEquipPayload(int[] slots, String[] effects) {
    PacketWriter writer = new PacketWriter().u32(slots.length);
    for (int i = 0; i < slots.length; i++) {
      writer.u32(slots[i]).bytes(RoleListBuilder.wstr(effects[i]));
    }
    return writer.toByteArray();
  }

  private void run() throws Exception {
    verifyEffectSpecificPointsCountedInCap();
    verifyNegativePoolRejectedWithoutConsumingClaim();
    verifyIntMaxOverflowAndDeltaGuards();
    verifyEquipEffectIdWhitelist();
    verifyConcurrentGrantAndUpgradeConservation();
    P12WaveRouter.flushBatchEngine(db);
    check(P12WaveRouter.batchEngineFor(db).errors() == 0L, "batch engine reported SQL errors");
    check("ok".equals(queryString("PRAGMA quick_check")), "SQLite quick_check failed");
    System.out.println("{\"assertions\":" + checks.get() + ",\"result\":\"PASS\"}");
  }

  private String queryString(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l142-ability-hardening-");
    Path dbPath = tempDir.resolve("synthetic.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        new L142AbilityConservationHardeningTest(db).run();
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
