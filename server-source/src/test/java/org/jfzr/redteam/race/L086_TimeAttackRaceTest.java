/* 【模块职责】基于真实 SQLite 验证 TimeAttack 跨日泄漏、滞后覆写、跨 06:00 CST 在线绕过及 32 线程并发去重。
 * 【上游入口与下游输出】main 驱动 P12PreventLeavingTimeAttackService 与 L086_TimeAttackDayGuard，输出结构化自测结果。
 * 【线程模型与不变量】每组用例使用隔离临时 SQLite 数据库并在 finally 中关闭批引擎与清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 JDK 21 与 JFZR_RESOURCE_ROOT=resource-minimal 运行本测试类。
 */

package org.jfzr.redteam.race;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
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
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12PreventLeavingTimeAttackService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L086_TimeAttackDayGuard;
import org.jfzr.session.Session;

/** L086 TimeAttack 跨日兼容态泄漏、滞后覆写污染、跨夜在线资格与并发去重实测套件。 */
public final class L086_TimeAttackRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final byte[] EMPTY_BODY = new byte[0];
  private static final long INITIAL_GOLD = 500L;
  private static final int CONCURRENCY_THREADS = 32;
  private static final Method HANDLE_AT_METHOD = resolveHandleAtMethod();
  private static int assertions;

  private L086_TimeAttackRaceTest() {}

  private static Method resolveHandleAtMethod() {
    try {
      Method method =
          P12PreventLeavingTimeAttackService.class.getDeclaredMethod(
              "handle",
              P12WaveStateDao.class,
              int.class,
              Session.class,
              Packet.class,
              Map.class,
              long.class);
      method.setAccessible(true);
      return method;
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException("missing P12PreventLeavingTimeAttackService.handle", missing);
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L086_TimeAttackRaceTest failed: " + label);
    }
  }

  private static long cstMillis(int year, int month, int day, int hour, int minute, int second) {
    return ZonedDateTime.of(year, month, day, hour, minute, second, 0, CST)
        .toInstant()
        .toEpochMilli();
  }

  private static void seedCharacters(Database db, int... characterIds) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "updated_at TEXT)");
      for (int id : characterIds) {
        st.execute(
            "INSERT INTO game_character(id, account_id, name, level, gold, dia) "
                + "VALUES (" + id + ", " + id + ", 'L086Hero" + id + "', 70, " + INITIAL_GOLD
                + ", 0)");
      }
    }
  }

  private static long queryGold(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int claimAt(P12WaveStateDao dao, int characterId, long nowMillis) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet packet = new Packet(P12EventSessionService.OP_PREVENT_LEAVING_REWARD, EMPTY_BODY);
    try {
      HANDLE_AT_METHOD.invoke(null, dao, characterId, null, packet, overrides, nowMillis);
      return ((Number) overrides.getOrDefault("Result", 0)).intValue();
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof BusinessRejectionException) {
        return 1;
      }
      throw new IllegalStateException("unexpected claim invocation failure", wrapped.getCause());
    } catch (IllegalAccessException illegalAccess) {
      throw new IllegalStateException("cannot access handle method", illegalAccess);
    }
  }

  /** P4b：复现首日 READY 跨日泄漏，并验证守卫胶囊严格过滤非当日与无日期遗留值。 */
  private static void verifyP4bCrossDayCompatLeakAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p4b.db");
    int charId = 9001;
    try (Database db = new Database(dbPath.toString())) {
      seedCharacters(db, charId);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);

      long day1Ms = cstMillis(2026, 6, 14, 23, 0, 0);
      long day2Ms = cstMillis(2026, 6, 15, 6, 1, 0);

      // 现有未接线服务：首日仅 markReady 不领奖，次日直接发包被放行发奖 1000 金币
      P12PreventLeavingTimeAttackService.markReady(dao, charId, 3_600_000L, day1Ms);
      int day2Result = claimAt(dao, charId, day2Ms);
      long day2GoldDelta = queryGold(db, charId) - INITIAL_GOLD;
      check(day2Result == 0, "P4b baseline unpatched service leaks day1 READY into day2");
      check(
          day2GoldDelta == P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
          "P4b baseline day2_gold_delta == 1000");

      // 守卫胶囊：首日编码值在当日有效、次日返回空串；无日期遗留旧值在次日返回空串
      String day1Encoded = L086_TimeAttackDayGuard.encodeDayScopedCompat("2026-06-14", "READY");
      check("2026-06-14:READY".equals(day1Encoded), "encodeDayScopedCompat formats day:state");
      check(
          "READY".equals(L086_TimeAttackDayGuard.extractStateForBusinessDay(day1Encoded, "2026-06-14")),
          "guard accepts matching business day");
      check(
          "".equals(L086_TimeAttackDayGuard.extractStateForBusinessDay(day1Encoded, "2026-06-15")),
          "guard rejects previous business day READY");
      check(
          "".equals(L086_TimeAttackDayGuard.extractStateForBusinessDay("READY", "2026-06-15")),
          "guard rejects legacy unprefixed READY");
      System.out.println(
          "P4b_PASS day2_result=" + day2Result + " day2_gold_delta=" + day2GoldDelta
              + " guard_day2_extract=EMPTY");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  /** P4c：复现滞后首日 markReady 覆写次日 CLAIMED 并污染第三日，并验证单调写入守卫阻断回写。 */
  private static void verifyP4cStaleOverwritePoisonAndGuard(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p4c.db");
    int liveChar = 9101;
    int guardChar = 9102;
    int legacyChar = 9103;
    try (Database db = new Database(dbPath.toString())) {
      seedCharacters(db, liveChar, guardChar, legacyChar);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EventConfigStore.configureWindow(
          dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);

      long day1Ms = cstMillis(2026, 6, 14, 23, 0, 0);
      long day2Ms = cstMillis(2026, 6, 15, 6, 1, 0);
      long day3Ms = cstMillis(2026, 6, 16, 6, 1, 0);

      // 现有未接线服务：首日 ACTIVE -> 次日 markReady+领奖(CLAIMED) -> 滞后首日 markReady 覆写为 READY -> 第三日白嫖
      P12PreventLeavingTimeAttackService.startChallenge(dao, liveChar, 86_400_000L, day1Ms);
      P12PreventLeavingTimeAttackService.markReady(dao, liveChar, 3_600_000L, day2Ms);
      check(claimAt(dao, liveChar, day2Ms) == 0, "P4c day2 claim succeeds");
      String compatAfterDay2 =
          dao.loadProgressionValue(liveChar, L086_TimeAttackDayGuard.STATE_KEY_COMPAT, "");
      check("CLAIMED".equals(compatAfterDay2), "P4c compat after day2 claim is CLAIMED");

      P12PreventLeavingTimeAttackService.markReady(dao, liveChar, 3_600_000L, day1Ms + 1_000L);
      String compatAfterStale =
          dao.loadProgressionValue(liveChar, L086_TimeAttackDayGuard.STATE_KEY_COMPAT, "");
      check("READY".equals(compatAfterStale), "P4c stale day1 markReady overwrites compat to READY");

      long goldBeforeDay3 = queryGold(db, liveChar);
      int day3Result = claimAt(dao, liveChar, day3Ms);
      long day3GoldDelta = queryGold(db, liveChar) - goldBeforeDay3;
      check(day3Result == 0 && day3GoldDelta == 1000L, "P4c poisoned compat grants day3 1000 gold");

      // 守卫胶囊：次日写入 CLAIMED 后，滞后首日写入 READY 被单调守卫拒绝且维持次日 CLAIMED
      verifyMonotonicGuardOnDb(dao, guardChar, legacyChar, day1Ms, day2Ms);
      System.out.println(
          "P4c_PASS compat_after_day2=" + compatAfterDay2
              + " compat_after_stale=" + compatAfterStale
              + " day3_gold_delta=" + day3GoldDelta + " guard_monotonic=BLOCKED");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyMonotonicGuardOnDb(
      P12WaveStateDao dao, int guardChar, int legacyChar, long day1Ms, long day2Ms) {
    boolean day2Written =
        dao.runAtomic(
            true,
            conn ->
                L086_TimeAttackDayGuard.syncCompatMonotonic(
                    conn, guardChar, "2026-06-15", "CLAIMED", 1, day2Ms));
    check(day2Written, "guard writes day2 CLAIMED");

    boolean staleRejected =
        dao.runAtomic(
            true,
            conn ->
                L086_TimeAttackDayGuard.syncCompatMonotonic(
                    conn, guardChar, "2026-06-14", "READY", 1, day1Ms + 1_000L));
    check(!staleRejected, "guard rejects stale day1 overwrite after day2 CLAIMED");

    String storedAfterStale =
        dao.loadProgressionValue(guardChar, L086_TimeAttackDayGuard.STATE_KEY_COMPAT, "");
    check("2026-06-15:CLAIMED".equals(storedAfterStale), "guard preserves day2 CLAIMED in db");
    check(
        "".equals(L086_TimeAttackDayGuard.extractStateForBusinessDay(storedAfterStale, "2026-06-16")),
        "day3 cannot inherit day2 CLAIMED");

    // 遗留无前缀行兜底：仅凭 updated_at 对应的次日营业日亦阻断滞后首日回写
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p12_progression_state"
                      + "(character_id, state_key, state_value, level_value, updated_at) "
                      + "VALUES (?, ?, 'CLAIMED', 1, ?)")) {
            ps.setInt(1, legacyChar);
            ps.setString(2, L086_TimeAttackDayGuard.STATE_KEY_COMPAT);
            ps.setLong(3, day2Ms);
            ps.executeUpdate();
          }
          return null;
        });
    boolean legacyStaleRejected =
        dao.runAtomic(
            true,
            conn ->
                L086_TimeAttackDayGuard.syncCompatMonotonic(
                    conn, legacyChar, "2026-06-14", "READY", 1, day1Ms + 1_000L));
    check(!legacyStaleRejected, "guard rejects stale day1 overwrite over legacy day2 updated_at");
  }

  /** 跨 06:00 CST 在线资格单测：05:50 上线在 06:02 返回 false，在 06:05 返回 true。 */
  private static void verifyCrossMidnightOnlineQualification() {
    long connectedAt0550 = cstMillis(2026, 6, 15, 5, 50, 0);
    long at055959 = cstMillis(2026, 6, 15, 5, 59, 59);
    long at060000 = cstMillis(2026, 6, 15, 6, 0, 0);
    long at060200 = cstMillis(2026, 6, 15, 6, 2, 0);
    long at060500 = cstMillis(2026, 6, 15, 6, 5, 0);
    long qualifyMs = P12PreventLeavingTimeAttackService.DEFAULT_ONLINE_QUALIFY_MS;

    long day1Start = L086_TimeAttackDayGuard.businessDayStartMillisCst(at055959);
    long day2Start = L086_TimeAttackDayGuard.businessDayStartMillisCst(at060200);
    check(
        day1Start == DailyGrants.dayStartEpochSecond(DailyGrants.businessDay(Instant.ofEpochMilli(at055959))) * 1000L,
        "05:59:59 CST businessDayStart matches DailyGrants");
    check(day2Start == at060000, "06:02 CST businessDayStart equals 06:00:00 CST");

    boolean at0602Qualified =
        L086_TimeAttackDayGuard.isDayScopedOnlineQualified(
            connectedAt0550, at060200, day2Start, qualifyMs);
    boolean at0605Qualified =
        L086_TimeAttackDayGuard.isDayScopedOnlineQualified(
            connectedAt0550, at060500, L086_TimeAttackDayGuard.businessDayStartMillisCst(at060500),
            qualifyMs);
    check(!at0602Qualified, "05:50 -> 06:02 CST (2m in day) returns false");
    check(at0605Qualified, "05:50 -> 06:05 CST (5m in day) returns true");
    System.out.println(
        "ONLINE_CUT_PASS at_0602=" + at0602Qualified + " at_0605=" + at0605Qualified);
  }

  /** P4a 阴性对照：同日 32 线程并发领奖，验证原子去重维持 ok=1, rejected=31, gold_delta=1000。 */
  private static void verifyP4aSameDayConcurrencyControl(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l086-p4a.db");
    int charId = 9201;
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedCharacters(db, charId);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        P12EventConfigStore.configureWindow(
            dao, P12PreventLeavingTimeAttackService.EVENT_KEY_PREVENT_LEAVING, true, 0L, 0L);

        long day1Ms = cstMillis(2026, 6, 14, 23, 0, 0);
        P12PreventLeavingTimeAttackService.markReady(dao, charId, 3_600_000L, day1Ms);

        int[] counts = runConcurrentClaims(dao, charId, day1Ms);
        dao.flush();
        long goldDelta = queryGold(db, charId) - INITIAL_GOLD;
        check(counts[0] == 1, "P4a ok == 1 (got " + counts[0] + ")");
        check(counts[1] == CONCURRENCY_THREADS - 1, "P4a rejected == 31 (got " + counts[1] + ")");
        check(
            goldDelta == P12PreventLeavingTimeAttackService.DEFAULT_REWARD_GOLD,
            "P4a gold_delta == 1000 (got " + goldDelta + ")");
        System.out.println(
            "P4a_PASS threads=" + CONCURRENCY_THREADS + " ok=" + counts[0]
                + " rejected=" + counts[1] + " gold_delta=" + goldDelta);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static int[] runConcurrentClaims(P12WaveStateDao dao, int charId, long nowMillis)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rejectedCount = new AtomicInteger();
    try {
      List<Future<?>> futures = new ArrayList<>(CONCURRENCY_THREADS);
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    start.await();
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  int result = claimAt(dao, charId, nowMillis);
                  if (result == 0) {
                    okCount.incrementAndGet();
                  } else {
                    rejectedCount.incrementAndGet();
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
      return new int[] {okCount.get(), rejectedCount.get()};
    } finally {
      pool.shutdownNow();
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l086-timeattack-");
    try {
      verifyP4bCrossDayCompatLeakAndGuard(tempDir);
      verifyP4cStaleOverwritePoisonAndGuard(tempDir);
      verifyCrossMidnightOnlineQualification();
      verifyP4aSameDayConcurrencyControl(tempDir);
      System.out.println("{\"l086Assertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }
}
