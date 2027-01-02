// 【模块职责】主城 0x81A0 同副本票据幂等复用定向回归测试，验证 StageEventLimitStore 接入 L084_EventLimitTxnGuard 后的全链路契约。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库中调用 StageEventLimitStore.handleStartEventStage 校验限次、狩猎会话与进度计数。
// 【线程模型与不变量】覆盖主城连续/多线程并发重放、大小写变体归一、跨副本互斥、30 分钟 TTL 与 06:00 Asia/Shanghai 跨日过期及非主城拒重语义。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageEventLimitStore 或 L084_EventLimitTxnGuard 后运行本测试与 LoopG12StageRankingEventRegression。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class StageEventLimitTownReplayTest {
  private static final int OP_START_EVENT_STAGE = 0x81A0;
  private static final String STAGE_A = "Event_CaseShare";
  private static final String STAGE_B = "Event_OtherVault";
  private static final int CONCURRENT_THREADS = 16;
  private static int assertions;

  private StageEventLimitTownReplayTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageEventLimitTownReplayTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("stage-event-town-replay-");
    Path dbPath = tempDir.resolve("town_replay.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedFixture(db, dao);

      testTownSequentialAndConcurrentReplayIdempotent(db, dao);
      testTownCaseVariantSharesCanonicalTicket(db, dao);
      testTownOtherStageRejectedWhileActiveTicketValid(db, dao);
      testTownTtlAndBusinessDayBoundaryExpireAndReserve(db, dao);
      testNonTownDuplicateStillRejected(db, dao);

      System.out.println(
          "STAGE_EVENT_LIMIT_TOWN_REPLAY_TEST OK (assertions=" + assertions + ")");
    } finally {
      StageEventLimitStore.resetClock();
      deleteRecursive(tempDir);
    }
  }

  private static void seedFixture(Database db, P12WaveStateDao dao) throws SQLException {
    dao.runAtomic(true, conn -> {
      StageEventLimitStore.ensureSchema(conn);
      return null;
    });
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (int idx = 1; idx <= 5; idx++) {
        long accountId = 5000L + idx;
        int charId = 500 + idx;
        st.executeUpdate(
            "INSERT OR REPLACE INTO account(id, login) VALUES("
                + accountId + ", 'town_replay_" + idx + "')");
        st.executeUpdate(
            "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level) VALUES("
                + charId + ", " + accountId + ", 0, 'TownHero" + idx + "', 70)");
      }
    }
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_A, 3, 10, true, 10);
    StageEventLimitStore.configureStageLimitRule(dao, STAGE_B, 3, 10, true, 10);
  }

  /**
   * 场景 1：主城（Ep01Village01 / Village_01）同副本连续与多线程并发重放 0x81A0 均返回 true，
   * 且 dailyUsed==1、weeklyUsed==1、event_stage_runs==1、ACTIVE==1、EXPIRED==0。
   */
  private static void testTownSequentialAndConcurrentReplayIdempotent(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant t0 = Instant.parse("2026-04-10T04:00:00Z"); // 2026-04-10 12:00 Asia/Shanghai
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    Session hero = makeSession(501, 5001L, "Ep01Village01");

    check(dispatchStartEventStage(dao, hero, STAGE_A), "主城首次 0x81A0 预占应成功");
    check(dispatchStartEventStage(dao, hero, STAGE_A), "主城连续二次重放 0x81A0 应复用票据返回 true");

    hero.currentStage("Village_01");
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CountDownLatch ready = new CountDownLatch(CONCURRENT_THREADS);
    CountDownLatch fire = new CountDownLatch(1);
    List<Future<Boolean>> futures = new ArrayList<>(CONCURRENT_THREADS);
    try {
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          check(fire.await(10, TimeUnit.SECONDS), "并发起跑等待超时");
          return dispatchStartEventStage(dao, hero, STAGE_A);
        }));
      }
      check(ready.await(10, TimeUnit.SECONDS), "并发线程全部就绪");
      fire.countDown();
      for (Future<Boolean> future : futures) {
        check(Boolean.TRUE.equals(future.get(15, TimeUnit.SECONDS)), "主城并发重放应全部返回 true");
      }
    } finally {
      pool.shutdownNow();
    }

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 5001L, t0);
    check(Integer.valueOf(1).equals(snap.dailyUsed().get(STAGE_A)),
        "主城连续+并发重放后 dailyUsed 必须为 1，实际=" + snap.dailyUsed().get(STAGE_A));
    check(Integer.valueOf(1).equals(snap.weeklyUsed().get(STAGE_A)),
        "主城连续+并发重放后 weeklyUsed 必须为 1，实际=" + snap.weeklyUsed().get(STAGE_A));
    check(dao.loadProgressionLevel(501, "event_stage_runs", 0) == 1,
        "主城连续+并发重放后 event_stage_runs 必须为 1");
    check("ACTIVE".equals(readSessionState(db, 501)), "狩猎会话状态应保持 ACTIVE");
    check(countSessionsByState(db, 501, "EXPIRED") == 0, "不应产生 EXPIRED 归档记录");
  }

  /**
   * 场景 2：主城大小写变体（event_caseshare 与 Event_CaseShare / EVENT_CASESHARE）命中同一规范票据不重扣。
   */
  private static void testTownCaseVariantSharesCanonicalTicket(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant t0 = Instant.parse("2026-04-10T04:10:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    Session hero = makeSession(502, 5002L, "Ep01Village01");

    check(dispatchStartEventStage(dao, hero, "event_caseshare"), "小写变体首次主城预占应成功");
    check(dispatchStartEventStage(dao, hero, STAGE_A), "规范大小写重放应复用同一票据");
    check(dispatchStartEventStage(dao, hero, "EVENT_CASESHARE"), "大写变体重放应复用同一票据");

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 5002L, t0);
    check(snap.dailyUsed().size() == 1 && Integer.valueOf(1).equals(snap.dailyUsed().get(STAGE_A)),
        "大小写变体应归一到唯一规范键且 dailyUsed==1");
    check(snap.weeklyUsed().size() == 1 && Integer.valueOf(1).equals(snap.weeklyUsed().get(STAGE_A)),
        "大小写变体应归一到唯一规范键且 weeklyUsed==1");
    check(dao.loadProgressionLevel(502, "event_stage_runs", 0) == 1,
        "大小写变体重放不应重复递增 event_stage_runs");
    check("ACTIVE".equals(readSessionState(db, 502)), "大小写变体重放后会话保持 ACTIVE");
  }

  /**
   * 场景 3：主城持有 A 副本未过期 ACTIVE 票据时对 B 副本发 0x81A0 返回 false 且不扣 B 额度。
   */
  private static void testTownOtherStageRejectedWhileActiveTicketValid(
      Database db, P12WaveStateDao dao) throws Exception {
    Instant t0 = Instant.parse("2026-04-10T04:20:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    Session hero = makeSession(503, 5003L, "Village_01");

    check(dispatchStartEventStage(dao, hero, STAGE_A), "主城预占 A 副本应成功");
    check(!dispatchStartEventStage(dao, hero, STAGE_B), "持有 A 未过期票据时切 B 副本应被拒绝");

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 5003L, t0);
    check(Integer.valueOf(1).equals(snap.dailyUsed().get(STAGE_A)), "A 副本 dailyUsed 保持 1");
    check(!snap.dailyUsed().containsKey(STAGE_B), "被拒绝的 B 副本不得扣减 dailyUsed");
    check(!snap.weeklyUsed().containsKey(STAGE_B), "被拒绝的 B 副本不得扣减 weeklyUsed");
    check(dao.loadProgressionLevel(503, "event_stage_runs", 0) == 1, "B 副本被拒后计数保持 1");
    check("ACTIVE".equals(readSessionState(db, 503)), "A 副本 ACTIVE 票据不应被破坏");
  }

  /**
   * 场景 4：主城跨 30 分钟 TTL 与跨 06:00 Asia/Shanghai 业务日边界后，旧 ACTIVE 票据自动过期并重新预占。
   */
  private static void testTownTtlAndBusinessDayBoundaryExpireAndReserve(
      Database db, P12WaveStateDao dao) throws Exception {
    // 2026-04-10 21:55 UTC == 2026-04-11 05:55 Asia/Shanghai（距离 06:00 换日仅 5 分钟）
    Instant beforeReset = Instant.parse("2026-04-10T21:55:00Z");
    StageEventLimitStore.useClock(Clock.fixed(beforeReset, ZoneOffset.UTC));
    Session hero = makeSession(504, 5004L, "Ep01Village01");

    check(dispatchStartEventStage(dao, hero, STAGE_A), "换日前首次主城预占应成功");
    check(readSessionStartedAt(db, 504) == beforeReset.toEpochMilli(), "首次票据时间戳匹配 beforeReset");

    // 跨过 06:00 Asia/Shanghai（仅过 10 分钟 < 30 分钟 TTL，但已跨业务日）
    Instant afterReset = Instant.parse("2026-04-10T22:05:00Z"); // 2026-04-11 06:05 Asia/Shanghai
    StageEventLimitStore.useClock(Clock.fixed(afterReset, ZoneOffset.UTC));
    check(dispatchStartEventStage(dao, hero, STAGE_A), "跨 06:00 业务日后旧票据应过期并按新日配额重新预占");
    check(readSessionStartedAt(db, 504) == afterReset.toEpochMilli(), "跨日后应生成新票据时间戳");

    StageEventLimitStore.AccountStageLimitSnapshot newDaySnap =
        StageEventLimitStore.listAccountLimits(dao, 5004L, afterReset);
    check(Integer.valueOf(1).equals(newDaySnap.dailyUsed().get(STAGE_A)), "新业务日 dailyUsed 应为 1");
    check(Integer.valueOf(2).equals(newDaySnap.weeklyUsed().get(STAGE_A)), "同周 weeklyUsed 应累计为 2");
    check(dao.loadProgressionLevel(504, "event_stage_runs", 0) == 2, "跨日新预占应使 event_stage_runs==2");

    // 同日内跨 30 分钟 TTL
    Instant afterTtl = afterReset.plusMillis(StageEventLimitStore.HUNTING_SESSION_TTL_MS);
    StageEventLimitStore.useClock(Clock.fixed(afterTtl, ZoneOffset.UTC));
    check(dispatchStartEventStage(dao, hero, STAGE_A), "跨 30 分钟 TTL 后旧票据应过期并重新预占");
    check(readSessionStartedAt(db, 504) == afterTtl.toEpochMilli(), "跨 TTL 后应生成新票据时间戳");

    StageEventLimitStore.AccountStageLimitSnapshot afterTtlSnap =
        StageEventLimitStore.listAccountLimits(dao, 5004L, afterTtl);
    check(Integer.valueOf(2).equals(afterTtlSnap.dailyUsed().get(STAGE_A)), "跨 TTL 重预占后 dailyUsed==2");
    check(Integer.valueOf(3).equals(afterTtlSnap.weeklyUsed().get(STAGE_A)), "跨 TTL 重预占后 weeklyUsed==3");
    check(dao.loadProgressionLevel(504, "event_stage_runs", 0) == 3, "跨 TTL 重预占后 event_stage_runs==3");
  }

  /**
   * 场景 5：非主城路径（当前地图为空或已在战斗副本内）重复 0x81A0 仍返回 false 且不重复扣次。
   */
  private static void testNonTownDuplicateStillRejected(Database db, P12WaveStateDao dao)
      throws Exception {
    Instant t0 = Instant.parse("2026-04-10T05:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    Session emptyStageHero = makeSession(505, 5005L, null);

    check(dispatchStartEventStage(dao, emptyStageHero, STAGE_A), "空地图首次 0x81A0 应成功");
    check(!dispatchStartEventStage(dao, emptyStageHero, STAGE_A), "空地图重复 0x81A0 应保持拒绝");

    emptyStageHero.currentStage(STAGE_A);
    check(!dispatchStartEventStage(dao, emptyStageHero, STAGE_A), "已在战斗副本内重复 0x81A0 应保持拒绝");

    StageEventLimitStore.AccountStageLimitSnapshot snap =
        StageEventLimitStore.listAccountLimits(dao, 5005L, t0);
    check(Integer.valueOf(1).equals(snap.dailyUsed().get(STAGE_A)), "非主城重复被拒后 dailyUsed 保持 1");
    check(Integer.valueOf(1).equals(snap.weeklyUsed().get(STAGE_A)), "非主城重复被拒后 weeklyUsed 保持 1");
    check(dao.loadProgressionLevel(505, "event_stage_runs", 0) == 1, "非主城重复被拒后计数保持 1");
    check("ACTIVE".equals(readSessionState(db, 505)), "非主城拒重后原 ACTIVE 会话保持不变");
  }

  private static boolean dispatchStartEventStage(
      P12WaveStateDao dao, Session session, String stageKey) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet packet = new Packet(OP_START_EVENT_STAGE, RoleListBuilder.wstr(stageKey));
    StageEventLimitStore.handleStartEventStage(
        dao, session.characterId(), session, packet, overrides);
    return Boolean.TRUE.equals(overrides.get("IsValidationPass"));
  }

  private static Session makeSession(int characterId, long accountId, String currentStage) {
    Session session = new Session("town-replay-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.playerSerial(characterId * 10);
    session.account("TownHero" + characterId);
    if (currentStage != null) {
      session.currentStage(currentStage);
    }
    return session;
  }

  private static String readSessionState(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM g12_npc_hunting_session WHERE character_id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long readSessionStartedAt(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT started_at FROM g12_npc_hunting_session WHERE character_id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countSessionsByState(Database db, int characterId, String state)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_npc_hunting_session WHERE character_id = ? AND state = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, state);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void deleteRecursive(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception failure) {
          System.err.println("cleanup failed for " + path + ": " + failure.getMessage());
        }
      });
    } catch (Exception failure) {
      System.err.println("cleanup walk failed for " + root + ": " + failure.getMessage());
    }
  }
}
