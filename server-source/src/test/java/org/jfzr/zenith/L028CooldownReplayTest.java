/* 【模块职责】L028 红队回归测试：验证小号助战最小冷却下限、同小号全局冷却、幂等防重放账本、双向归属鉴权与只读零 DDL/PRAGMA。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时 SQLite 测试库，退出码 0 表示全部安全断言通过。
 * 【线程模型与不变量】并发 WAL 测试使用独立 SQLite 连接与门闩同步，绝不触碰线上 jfzr.db。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 javac 编译后通过 java org.jfzr.zenith.L028CooldownReplayTest 验证。
 */

package org.jfzr.zenith;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.feature.zenith.AltSquadCompanionService;
import org.jfzr.feature.zenith.AltSquadCompanionService.ActionDecision;
import org.jfzr.feature.zenith.AltSquadCompanionService.AssistTriggerResult;
import org.jfzr.feature.zenith.AltSquadCompanionService.TacticalRole;

public final class L028CooldownReplayTest {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError(
        "FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l028_cooldown_replay_");
    try {
      var svc = new AltSquadCompanionService();
      verifyMinCooldownFloorAndGlobalCompanionCooldown(tempDir, svc);
      verifyIdempotentRequestIdAndCrossAccountReplayRejection(tempDir, svc);
      verifyConcurrentWalReplayAndCrossLeaderRace(tempDir, svc);
      verifyBidirectionalOwnershipAndBannedRejection(tempDir, svc);
      verifyReadOnlyZeroDdlAndPragma(tempDir, svc);
      verifyReplayPreValidationAndDecisionConsistency(tempDir, svc);
      verifyNullConnectionAndTimestampOverflowContracts(tempDir, svc);
      System.out.println("L028_COOLDOWN_REPLAY_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void seedStandardCharacters(Connection conn) throws Exception {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT, banned INTEGER DEFAULT 0)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'MainA', 70, 1, NULL, 0),"
              + "(102, 10, 'MainB', 70, 2, NULL, 0),"
              + "(103, 10, 'SharedAlt', 68, 3, NULL, 0),"
              + "(104, 10, 'DeletedAlt', 65, 4, '2026-12-30T00:00:00Z', 0),"
              + "(105, 10, 'BannedAlt', 65, 4, NULL, 1),"
              + "(201, 20, 'ForeignMain', 70, 1, NULL, 0),"
              + "(202, 20, 'ForeignAlt', 70, 2, NULL, 0)");
    }
  }

  private static void verifyMinCooldownFloorAndGlobalCompanionCooldown(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path db = dir.resolve("min_floor_global_cd.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
      seedStandardCharacters(conn);
      svc.saveSquad(conn, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      svc.saveSquad(conn, 10L, 102L, List.of(103L), List.of(TacticalRole.ROLE_DEFENDER_NEAR));

      check(AltSquadCompanionService.MIN_ASSIST_COOLDOWN_MS >= 1_000L, "最小冷却下限应至少为 1000ms");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 10_000L, 1L),
          "1ms 超短冷却必须被拒绝");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 10_000L,
              AltSquadCompanionService.MIN_ASSIST_COOLDOWN_MS - 1L),
          "低于最小冷却下限必须被拒绝");

      long minCd = AltSquadCompanionService.MIN_ASSIST_COOLDOWN_MS;
      AssistTriggerResult first = svc.triggerAssist(
          conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 10_000L, minCd);
      check(first.nextReadyAtMs() == 10_000L + minCd, "最小冷却下限边界值应正常放行");

      // 主号 A 触发后，主号 B 1ms 内借调同一小号 103 必须被全局冷却拦截
      checkThrows(
          IllegalStateException.class,
          () -> svc.triggerAssist(
              conn, 10L, 102L, 103L, ActionDecision.SYNERGY_BURST, 10_001L, minCd),
          "同账号切换主号 B 在 1ms 内借调同一小号必须被拦截");

      long remForB = svc.remainingCooldownMs(conn, 10L, 102L, 103L, 10_001L);
      check(remForB == minCd - 1L, "主号 B 应看到该小号真实全局剩余冷却，实际=" + remForB);

      AssistTriggerResult afterExpire = svc.triggerAssist(
          conn, 10L, 102L, 103L, ActionDecision.GUARD_AND_HEAL, 10_000L + minCd, minCd);
      check(afterExpire.leaderCharacterId() == 102L && afterExpire.nextReadyAtMs() == 10_000L + minCd * 2L,
          "全局冷却到期后主号 B 应能正常触发小号助战");
    }
    System.out.println("[PASS] 最小冷却下限与同小号全局冷却校验");
  }

  @SuppressWarnings("deprecation")
  private static void verifyIdempotentRequestIdAndCrossAccountReplayRejection(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path db = dir.resolve("idempotent_replay.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
      seedStandardCharacters(conn);
      svc.saveSquad(conn, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      svc.saveSquad(conn, 10L, 102L, List.of(103L), List.of(TacticalRole.ROLE_DEFENDER_NEAR));
      svc.saveSquad(conn, 20L, 201L, List.of(202L), List.of(TacticalRole.ROLE_SUPPORTER));

      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 20_000L, 10_000L, null),
          "null requestId 必须被拒绝");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 20_000L, 10_000L, "   "),
          "空白 requestId 必须被拒绝");

      AssistTriggerResult r1 = svc.triggerAssist(
          conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 20_000L, 10_000L, "req-l028-001");
      // 顺序重放同一 requestId（即使在冷却中或时间推进）必须幂等返回既有结果且不延长冷却
      AssistTriggerResult r2 = svc.triggerAssist(
          conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 22_000L, 10_000L, " req-l028-001 ");
      check(r1.equals(r2), "顺序重放应幂等返回完全一致的 AssistTriggerResult");
      check(svc.remainingCooldownMs(conn, 10L, 101L, 103L, 22_000L) == 8_000L,
          "幂等重放不应重复消耗或延长冷却");

      // 跨账号、跨主号重放同一 requestId 必须被拒绝
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 20L, 201L, 202L, ActionDecision.SYNERGY_BURST, 22_000L, 10_000L, "req-l028-001"),
          "跨账号重放同一 requestId 必须被拒绝");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 102L, 103L, ActionDecision.SYNERGY_BURST, 22_000L, 10_000L, "req-l028-001"),
          "同账号跨主号重放同一 requestId 必须被拒绝");
    }
    System.out.println("[PASS] 幂等 requestId 顺序重放与跨账号重放拒绝");
  }

  private static void verifyConcurrentWalReplayAndCrossLeaderRace(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path db = dir.resolve("wal_replay_race.db");
    String url = "jdbc:sqlite:" + db.toAbsolutePath();
    try (Connection setup = DriverManager.getConnection(url)) {
      try (var st = setup.createStatement()) {
        st.execute("PRAGMA journal_mode=WAL");
      }
      seedStandardCharacters(setup);
      svc.saveSquad(setup, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      svc.saveSquad(setup, 10L, 102L, List.of(103L), List.of(TacticalRole.ROLE_DEFENDER_NEAR));
    }

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (Connection connA = DriverManager.getConnection(url);
        Connection connB = DriverManager.getConnection(url)) {
      // 场景 1：相同 requestId 并发重放，双线程均应拿到完全一致的幂等结果
      CountDownLatch ready1 = new CountDownLatch(2);
      CountDownLatch go1 = new CountDownLatch(1);
      Future<AssistTriggerResult> f1 = pool.submit(() -> {
        ready1.countDown();
        go1.await();
        return svc.triggerAssist(connA, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 50_000L, 10_000L, "wal-idem-1");
      });
      Future<AssistTriggerResult> f2 = pool.submit(() -> {
        ready1.countDown();
        go1.await();
        return svc.triggerAssist(connB, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 50_000L, 10_000L, "wal-idem-1");
      });
      ready1.await();
      go1.countDown();
      AssistTriggerResult res1 = f1.get();
      AssistTriggerResult res2 = f2.get();
      check(res1.equals(res2) && res1.nextReadyAtMs() == 60_000L,
          "并发相同 requestId 应返回一致的幂等结果");

      // 场景 2：冷却到期后，主号 A 与主号 B 并发争抢同一小号 103，仅允许 1 次成功、1 次冷却拒绝
      for (int round = 0; round < 6; round++) {
        int roundIdx = round;
        long nowMs = 70_000L + roundIdx * 20_000L;
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        Future<Throwable> fa = pool.submit(() -> runCrossLeaderAttempt(
            svc, connA, 101L, 103L, nowMs, "race-a-" + roundIdx, ready, go, ok, rejected));
        Future<Throwable> fb = pool.submit(() -> runCrossLeaderAttempt(
            svc, connB, 102L, 103L, nowMs, "race-b-" + roundIdx, ready, go, ok, rejected));
        ready.await();
        go.countDown();
        check(fa.get() == null && fb.get() == null, "并发跨主号竞态不应出现非预期异常");
        check(ok.get() == 1 && rejected.get() == 1,
            "并发跨主号争抢同一小号应严格 1 成功 1 拒绝，实际=" + ok.get() + "/" + rejected.get());
      }
    } finally {
      pool.shutdownNow();
    }
    System.out.println("[PASS] 并发 WAL 幂等重放与跨主号同小号竞态拦截");
  }

  private static Throwable runCrossLeaderAttempt(
      AltSquadCompanionService svc, Connection conn, long leaderId, long companionId,
      long nowMs, String requestId, CountDownLatch ready, CountDownLatch go,
      AtomicInteger ok, AtomicInteger rejected) {
    try {
      ready.countDown();
      go.await();
      svc.triggerAssist(conn, 10L, leaderId, companionId, ActionDecision.SYNERGY_BURST, nowMs, 10_000L, requestId);
      ok.incrementAndGet();
      return null;
    } catch (IllegalStateException expected) {
      if (expected.getMessage() != null && expected.getMessage().contains("remainingMs=")) {
        rejected.incrementAndGet();
        return null;
      }
      return expected;
    } catch (Throwable t) {
      return t;
    }
  }

  @SuppressWarnings("deprecation")
  private static void verifyBidirectionalOwnershipAndBannedRejection(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path db = dir.resolve("ownership_auth.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
        var st = conn.createStatement()) {
      seedStandardCharacters(conn);
      st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account VALUES (10, 0), (20, 0), (30, 1)");
      st.execute("INSERT INTO game_character VALUES "
          + "(301, 30, 'BannedAccMain', 70, 1, NULL, 0),"
          + "(302, 30, 'BannedAccAlt', 70, 2, NULL, 0)");

      // 5 参跨账号 companionId / 软删除 / 封禁角色 / 封禁账号必须拒绝
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 10L, 101L, 202L, 1_000L),
          "5 参 remainingCooldownMs 必须拒绝跨账号 companionId");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 10L, 101L, 104L, 1_000L),
          "5 参 remainingCooldownMs 必须拒绝软删除 companionId");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 10L, 101L, 105L, 1_000L),
          "5 参 remainingCooldownMs 必须拒绝已封禁 companionId");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 30L, 301L, 302L, 1_000L),
          "5 参 remainingCooldownMs 必须拒绝已封禁账号");

      // 4 参跨账号探查 / 软删除 / 封禁角色 / 封禁账号必须拒绝
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 101L, 202L, 1_000L),
          "4 参 remainingCooldownMs 必须拒绝跨账号探查");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 101L, 104L, 1_000L),
          "4 参 remainingCooldownMs 必须拒绝软删除角色探查");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 101L, 105L, 1_000L),
          "4 参 remainingCooldownMs 必须拒绝封禁角色探查");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 301L, 302L, 1_000L),
          "4 参 remainingCooldownMs 必须拒绝封禁账号探查");

      // 同账号正常角色查询应放行
      check(svc.remainingCooldownMs(conn, 10L, 101L, 103L, 1_000L) == 0L, "同账号 5 参查询无冷却应返回 0");
      check(svc.remainingCooldownMs(conn, 101L, 103L, 1_000L) == 0L, "同账号 4 参查询无冷却应返回 0");
    }
    System.out.println("[PASS] 双向归属鉴权与软删除/封禁拦截");
  }

  @SuppressWarnings("deprecation")
  private static void verifyReadOnlyZeroDdlAndPragma(Path dir, AltSquadCompanionService svc)
      throws Exception {
    Path emptyDb = dir.resolve("empty_ro.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + emptyDb.toAbsolutePath())) {
      check(!init.isClosed(), "创建空 SQLite 文件失败");
    }
    List<String> executedSql = new ArrayList<>();
    try (Connection raw = DriverManager.getConnection("jdbc:sqlite:file:" + emptyDb.toAbsolutePath() + "?mode=ro")) {
      Connection ro = spyReadOnlyConnection(raw, executedSql);
      check(svc.remainingCooldownMs(ro, 101L, 103L, 1_000L) == 0L, "空只读库 4 参应返回 0");
      check(svc.remainingCooldownMs(ro, 10L, 101L, 103L, 1_000L) == 0L, "空只读库 5 参应返回 0");
    }

    Path charDb = dir.resolve("char_only_ro.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + charDb.toAbsolutePath())) {
      seedStandardCharacters(init);
    }
    try (Connection raw = DriverManager.getConnection("jdbc:sqlite:file:" + charDb.toAbsolutePath() + "?mode=ro")) {
      Connection ro = spyReadOnlyConnection(raw, executedSql);
      check(svc.remainingCooldownMs(ro, 101L, 103L, 1_000L) == 0L, "仅角色表只读库 4 参同账号应返回 0");
      check(svc.remainingCooldownMs(ro, 10L, 101L, 103L, 1_000L) == 0L, "仅角色表只读库 5 参同账号应返回 0");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(ro, 10L, 101L, 202L, 1_000L),
          "仅角色表只读库 5 参跨账号必须拒绝");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(ro, 101L, 202L, 1_000L),
          "仅角色表只读库 4 参跨账号必须拒绝");
    }

    check(!executedSql.isEmpty(), "应观察到只读 SQL 执行");
    for (String sql : executedSql) {
      String upper = sql.stripLeading().toUpperCase(Locale.ROOT);
      check(upper.startsWith("SELECT "), "只读路径严禁执行非 SELECT 语句: " + sql);
    }
    System.out.println("[PASS] 只读零 DDL/PRAGMA 与只读跨账号拦截");
  }

  private static void verifyReplayPreValidationAndDecisionConsistency(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path db = dir.resolve("replay_prevalidation_decision.db");
    long nowSec = System.currentTimeMillis() / 1000L;
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
        var st = conn.createStatement()) {
      seedStandardCharacters(conn);
      st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account VALUES (10, 0)");
      st.execute(
          "CREATE TABLE p9_fairplay_bans ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL, "
              + "expires_at INTEGER NOT NULL, target_type TEXT NOT NULL, target_value TEXT NOT NULL, "
              + "reason TEXT NOT NULL, actor TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1)");
      svc.saveSquad(conn, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));

      AssistTriggerResult first = svc.triggerAssist(
          conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 30_000L, 10_000L, "req-sec-001");
      // 合法状态同 decision 重放必须幂等返回
      AssistTriggerResult okReplay = svc.triggerAssist(
          conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 32_000L, 10_000L, "req-sec-001");
      check(first.equals(okReplay), "合法状态同 decision 重放应幂等返回");

      // 篡改 decision 重放必须拒绝
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.GUARD_AND_HEAL, 32_000L, 10_000L, "req-sec-001"),
          "篡改 decision 的同 requestId 重放必须被拒绝");

      // 账号 account.banned = 1 后重放必须拒绝
      st.execute("UPDATE account SET banned = 1 WHERE id = 10");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 32_000L, 10_000L, "req-sec-001"),
          "account.banned=1 后重放既有 requestId 必须被拒绝");
      st.execute("UPDATE account SET banned = 0 WHERE id = 10");

      // FairPlay ACCOUNT 封禁后重放必须拒绝
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + nowSec + ", 0, 'ACCOUNT', '10', 'fp_acct', 'gm', 1)");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 32_000L, 10_000L, "req-sec-001"),
          "FairPlay ACCOUNT 封禁后重放既有 requestId 必须被拒绝");
      st.execute("DELETE FROM p9_fairplay_bans");

      // FairPlay CHARACTER 封禁小号后重放必须拒绝
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + nowSec + ", 0, 'CHARACTER', '103', 'fp_alt', 'gm', 1)");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 32_000L, 10_000L, "req-sec-001"),
          "FairPlay CHARACTER 封禁小号后重放既有 requestId 必须被拒绝");
      st.execute("DELETE FROM p9_fairplay_bans");

      // FairPlay CHARACTER 封禁主号后重放必须拒绝
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + nowSec + ", 0, 'CHARACTER', '101', 'fp_leader', 'gm', 1)");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 32_000L, 10_000L, "req-sec-001"),
          "FairPlay CHARACTER 封禁主号后重放既有 requestId 必须被拒绝");
      st.execute("DELETE FROM p9_fairplay_bans");

      // 小号软删除后重放必须拒绝
      st.execute("UPDATE game_character SET delete_at = '2026-12-31T00:00:00Z' WHERE id = 103");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 32_000L, 10_000L, "req-sec-001"),
          "小号软删除后重放既有 requestId 必须被拒绝");
      st.execute("UPDATE game_character SET delete_at = NULL WHERE id = 103");

      // 小号解编后重放必须拒绝
      svc.clearSquad(conn, 10L, 101L);
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 32_000L, 10_000L, "req-sec-001"),
          "小号解编后重放既有 requestId 必须被拒绝");
    }
    System.out.println("[PASS] 重放前置封禁/删角/解编校验与 decision 一致性核验");
  }

  @SuppressWarnings("deprecation")
  private static void verifyNullConnectionAndTimestampOverflowContracts(
      Path dir, AltSquadCompanionService svc) throws Exception {
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.ensureSchema(null),
        "ensureSchema(null) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.saveSquad(null, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
        "saveSquad(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.clearSquad(null, 10L, 101L),
        "clearSquad(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.listEligibleCompanions(null, 10L, 101L),
        "listEligibleCompanions(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.loadSquad(null, 10L, 101L),
        "loadSquad(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.computeSquadBonus(null, 10L, 101L),
        "computeSquadBonus(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.triggerAssist(null, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 10_000L),
        "6 参 triggerAssist(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.triggerAssist(null, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 10_000L, 5_000L),
        "7 参 triggerAssist(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.triggerAssist(null, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, 10_000L, 5_000L, "req-null"),
        "8 参 triggerAssist(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.remainingCooldownMs(null, 10L, 101L, 103L, 10_000L),
        "5 参 remainingCooldownMs(null, ...) 必须抛出 IllegalArgumentException");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.remainingCooldownMs(null, 101L, 103L, 10_000L),
        "4 参 remainingCooldownMs(null, ...) 必须抛出 IllegalArgumentException");

    Path db = dir.resolve("timestamp_overflow.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
      seedStandardCharacters(conn);
      svc.saveSquad(conn, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));

      long minCd = AltSquadCompanionService.MIN_ASSIST_COOLDOWN_MS;
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, Long.MAX_VALUE),
          "nowMs=Long.MAX_VALUE 溢出必须抛出 IllegalArgumentException");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(
              conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, Long.MAX_VALUE - minCd + 1L, minCd, "req-ovf"),
          "nowMs + cooldownMs 边界溢出必须抛出 IllegalArgumentException");

      AssistTriggerResult maxSafe = svc.triggerAssist(
          conn, 10L, 101L, 103L, ActionDecision.SYNERGY_BURST, Long.MAX_VALUE - minCd, minCd, "req-max-safe");
      check(maxSafe.nextReadyAtMs() == Long.MAX_VALUE, "未溢出上界应成功且 nextReadyAtMs == Long.MAX_VALUE");
    }
    System.out.println("[PASS] 全公开 JDBC 空连接与时间戳溢出 IllegalArgumentException 契约校验");
  }

  private static Connection spyReadOnlyConnection(Connection delegate, List<String> sqlLog) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("prepareStatement".equals(method.getName())
              && args != null && args.length > 0 && args[0] instanceof String s) {
            sqlLog.add(s);
          } else if ("createStatement".equals(method.getName())) {
            throw new AssertionError("只读路径严禁调用 createStatement()");
          }
          return method.invoke(delegate, args);
        });
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
