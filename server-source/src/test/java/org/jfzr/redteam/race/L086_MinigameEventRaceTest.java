/* 【模块职责】实弹复现 P12MinigameEventService 的 N1 叠楼白嫖、N2 通用二局锁死，并验证 L086_MinigameClaimGuard 防护与 32 线程并发领奖守恒。
 * 【上游入口与下游输出】独立运行 main，在 /tmp 临时 SQLite WAL 库与 SqliteWriteBatchEngine 上驱动主服务与守卫胶囊并输出结构化结果。
 * 【线程模型与不变量】所有用例基于递增未来营业日时间戳避免污染全局单调高水位；每组用例独立建库并在 finally 关闭批引擎与清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L086_MinigameClaimGuard 后编译 server.jar 并以 java -ea 运行本类 main。
 */

package org.jfzr.redteam.race;

import java.io.IOException;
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
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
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
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12MinigameEventService;
import org.jfzr.feature.P12MinigameEventService.MinigameState;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L086_MinigameClaimGuard;

/** L086 小游戏防白嫖、防锁死、TOCTOU、Fail-Closed 与 32 线程并发领奖实弹验证套件。 */
public final class L086_MinigameEventRaceTest {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final long INITIAL_GOLD = 50_000L;
  private static final int CONCURRENCY_THREADS = 32;
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private static final Method HANDLE_BUILDING_AT = resolveServiceMethod("handleBuilding");
  private static final Method HANDLE_BUILDING_REWARD_AT =
      resolveServiceMethod("handleBuildingEventReward");
  private static final Method HANDLE_GENERIC_PLAY_AT = resolveServiceMethod("handleMiniGamePlay");
  private static final Method HANDLE_GENERIC_REWARD_AT =
      resolveServiceMethod("handleMiniGameReward");

  private L086_MinigameEventRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("kz-l086-minigame-");
    try {
      long anchor =
          Math.max(System.currentTimeMillis(), Instant.parse("2026-07-01T00:00:00Z").toEpochMilli());
      LocalDate baseDay = DailyGrants.businessDay(Instant.ofEpochMilli(anchor)).plusDays(5);

      verifyN1BuildingCrossDayFreeFarmAndGuard(tempDir, baseDay);
      verifyN2GenericSecondPlaySoftlockAndGuard(tempDir, baseDay.plusDays(5));
      verifyEventWindowToctouAndMonotonicClock(tempDir, baseDay.plusDays(8));
      verifyGenericScoreBounds(baseDay.plusDays(11));
      verifyFailClosedMissingItemTableRollback(tempDir, baseDay.plusDays(13));
      verify32ThreadConcurrentClaimConservation(tempDir, baseDay.plusDays(16));

      System.out.println(
          "PASS: L086_MinigameEventRaceTest (" + ASSERTIONS.get() + " assertions passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  /** N1：复现主服务叠楼一次游玩后 D2/D3 零成本白嫖 1400 金币 + 2 颗强化石，并验证胶囊拦截。 */
  private static void verifyN1BuildingCrossDayFreeFarmAndGuard(Path tempDir, LocalDate day1)
      throws Exception {
    Path dbPath = tempDir.resolve("n1.db");
    int baselineChar = 8601;
    int guardedChar = 8602;
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine batch = new SqliteWriteBatchEngine(db, 5, 2)) {
      seedDatabase(db, baselineChar, guardedChar);
      P12WaveStateDao dao = new P12WaveStateDao(db, batch);
      enableMinigameEvents(dao, 0L, 0L);

      long d1Ms = cstMillis(day1, LocalTime.of(10, 0, 0));
      long d2Ms = cstMillis(day1.plusDays(1), LocalTime.of(10, 0, 0));
      long d3Ms = cstMillis(day1.plusDays(2), LocalTime.of(10, 0, 0));

      // 1) 主服务基线复现 N1：D1 玩 1 次叠楼并领奖，D2/D3 未游玩直接领奖仍被放行
      invokeService(HANDLE_BUILDING_AT, dao, baselineChar, u32(1), d1Ms);
      invokeService(HANDLE_BUILDING_REWARD_AT, dao, baselineChar, u32(0), d1Ms + 1_000L);
      long goldAfterD1 = queryGold(db, baselineChar);
      int itemAfterD1 = queryItemCount(db, baselineChar, P12MinigameEventService.REWARD_ITEM_BUILDING);

      invokeService(HANDLE_BUILDING_REWARD_AT, dao, baselineChar, u32(0), d2Ms);
      invokeService(HANDLE_BUILDING_REWARD_AT, dao, baselineChar, u32(0), d3Ms);
      long freeFarmGold = queryGold(db, baselineChar) - goldAfterD1;
      int freeFarmItems =
          queryItemCount(db, baselineChar, P12MinigameEventService.REWARD_ITEM_BUILDING) - itemAfterD1;
      check(freeFarmGold == 1_400L, "N1 baseline free-farm gold == 1400");
      check(freeFarmItems == 2, "N1 baseline free-farm items == 2");

      // 2) 胶囊保护：D1 玩 1 次叠楼；minFloor<=0 被拒；合法 minFloor=1 领奖成功；D2/D3 未游玩被拒
      invokeService(HANDLE_BUILDING_AT, dao, guardedChar, u32(1), d1Ms + 2_000L);
      expectRejected(
          () ->
              dao.runAtomic(
                  true,
                  conn -> L086_MinigameClaimGuard.runGuardedBuildingRewardTx(conn, guardedChar, 0, d1Ms + 3_000L)),
          "guarded building reward rejects minFloor=0");

      long guardGoldBeforeD1Claim = queryGold(db, guardedChar);
      int guardItemsBeforeD1Claim =
          queryItemCount(db, guardedChar, P12MinigameEventService.REWARD_ITEM_BUILDING);
      dao.runAtomic(
          true,
          conn ->
              L086_MinigameClaimGuard.runGuardedBuildingRewardTx(conn, guardedChar, 1, d1Ms + 4_000L));
      check(
          queryGold(db, guardedChar) - guardGoldBeforeD1Claim
              == P12MinigameEventService.BUILDING_EVENT_BONUS_GOLD,
          "guarded D1 building reward grants +700 gold");
      check(
          queryItemCount(db, guardedChar, P12MinigameEventService.REWARD_ITEM_BUILDING)
                  - guardItemsBeforeD1Claim
              == 1,
          "guarded D1 building reward grants +1 item");

      long guardGoldAfterD1 = queryGold(db, guardedChar);
      int guardItemsAfterD1 =
          queryItemCount(db, guardedChar, P12MinigameEventService.REWARD_ITEM_BUILDING);
      expectRejected(
          () ->
              dao.runAtomic(
                  true,
                  conn -> L086_MinigameClaimGuard.runGuardedBuildingRewardTx(conn, guardedChar, 1, d2Ms + 1_000L)),
          "guarded D2 unplayed building claim rejected");
      expectRejected(
          () ->
              dao.runAtomic(
                  true,
                  conn -> L086_MinigameClaimGuard.runGuardedBuildingRewardTx(conn, guardedChar, 1, d3Ms + 1_000L)),
          "guarded D3 unplayed building claim rejected");
      check(queryGold(db, guardedChar) == guardGoldAfterD1, "guarded D2/D3 gold delta == 0");
      check(
          queryItemCount(db, guardedChar, P12MinigameEventService.REWARD_ITEM_BUILDING)
              == guardItemsAfterD1,
          "guarded D2/D3 item delta == 0");
      System.out.println(
          "N1_PASS baseline_free_gold=" + freeFarmGold + " baseline_free_items=" + freeFarmItems
              + " guarded_d2_d3_delta=0");
    }
  }

  /** N2：复现主服务通用模式第 2 局扣 500 金币后领奖必拒且 active_session=1 永久锁死，并验证胶囊预检防锁死。 */
  private static void verifyN2GenericSecondPlaySoftlockAndGuard(Path tempDir, LocalDate day)
      throws Exception {
    Path dbPath = tempDir.resolve("n2.db");
    int baselineChar = 8611;
    int guardedChar = 8612;
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine batch = new SqliteWriteBatchEngine(db, 5, 2)) {
      seedDatabase(db, baselineChar, guardedChar);
      P12WaveStateDao dao = new P12WaveStateDao(db, batch);
      enableMinigameEvents(dao, 0L, 0L);

      long t0 = cstMillis(day, LocalTime.of(11, 0, 0));

      // 1) 主服务基线复现 N2：第 1 局成功，第 2 局扣 500 金币开局成功但领奖主键冲突，active_session=1 锁死
      invokeService(HANDLE_GENERIC_PLAY_AT, dao, baselineChar, u32(1), t0);
      invokeService(HANDLE_GENERIC_REWARD_AT, dao, baselineChar, u32(500), t0 + 5_000L);
      long goldAfterRound1 = queryGold(db, baselineChar);
      check(goldAfterRound1 == INITIAL_GOLD + 100L, "N2 baseline round 1 net +100 gold");

      invokeService(HANDLE_GENERIC_PLAY_AT, dao, baselineChar, u32(1), t0 + 10_000L);
      check(
          queryGold(db, baselineChar) == goldAfterRound1 - P12MinigameEventService.GENERIC_GOLD_COST,
          "N2 baseline round 2 deducts 500 gold despite exhausted daily claim");
      expectRejected(
          () -> invokeService(HANDLE_GENERIC_REWARD_AT, dao, baselineChar, u32(500), t0 + 15_000L),
          "N2 baseline round 2 reward fails on daily unique PK");
      MinigameState lockedState =
          P12MinigameEventService.loadState(dao, baselineChar, P12MinigameEventService.GAME_GENERIC);
      check(lockedState != null && lockedState.activeSession(), "N2 baseline softlocked active_session=1");
      expectRejected(
          () -> invokeService(HANDLE_GENERIC_PLAY_AT, dao, baselineChar, u32(1), t0 + 20_000L),
          "N2 baseline round 3 blocked permanently by active_session=1");

      // 2) 胶囊保护：第 1 局开局+领奖成功，第 2 局开局前被配额预检拦截，零扣费且 active_session=0
      dao.runAtomic(
          true,
          conn -> L086_MinigameClaimGuard.runGuardedGenericPlayTx(conn, guardedChar, 1, t0 + 25_000L));
      dao.runAtomic(
          true,
          conn ->
              L086_MinigameClaimGuard.runGuardedGenericRewardTx(conn, guardedChar, 500, t0 + 30_000L));
      long guardGoldAfterRound1 = queryGold(db, guardedChar);
      check(guardGoldAfterRound1 == INITIAL_GOLD + 100L, "guarded generic round 1 net +100 gold");

      expectRejected(
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      L086_MinigameClaimGuard.runGuardedGenericPlayTx(conn, guardedChar, 1, t0 + 35_000L)),
          "guarded round 2 play rejected before charging gold");
      check(queryGold(db, guardedChar) == guardGoldAfterRound1, "guarded round 2 charges 0 gold");
      MinigameState cleanState =
          P12MinigameEventService.loadState(dao, guardedChar, P12MinigameEventService.GAME_GENERIC);
      check(cleanState != null && !cleanState.activeSession(), "guarded active_session remains 0");
      System.out.println("N2_PASS baseline_softlocked=true guarded_round2_gold_delta=0 active_session=0");
    }
  }

  /** 场景 3：验证活动关闭/过期 TOCTOU 事务内拦截与完整回滚，以及单调时钟防回拨。 */
  private static void verifyEventWindowToctouAndMonotonicClock(Path tempDir, LocalDate day)
      throws Exception {
    Path dbPath = tempDir.resolve("toctou.db");
    int charId = 8621;
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine batch = new SqliteWriteBatchEngine(db, 5, 2)) {
      seedDatabase(db, charId);
      P12WaveStateDao dao = new P12WaveStateDao(db, batch);
      long tStart = cstMillis(day, LocalTime.of(10, 0, 0));
      long tEnd = cstMillis(day, LocalTime.of(10, 30, 0));
      enableMinigameEvents(dao, tStart, tEnd);

      invokeService(HANDLE_BUILDING_AT, dao, charId, u32(1), tStart + 1_000L);
      long goldBefore = queryGold(db, charId);
      int itemsBefore = queryItemCount(db, charId, P12MinigameEventService.REWARD_ITEM_BUILDING);

      // 3a) 锁前校验通过后、进入写事务前管理员停用活动，事务内 requireEventActiveInTx 必须拦截并回滚
      CountDownLatch preCheckDone = new CountDownLatch(1);
      CountDownLatch adminDisabled = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<Boolean> player =
            pool.submit(
                () -> {
                  check(
                      P12EventConfigStore.isEventActive(
                          dao, P12MinigameEventService.EVENT_KEY_BUILDING, tStart + 2_000L),
                      "pre-lock event active check passes");
                  preCheckDone.countDown();
                  check(adminDisabled.await(5, TimeUnit.SECONDS), "wait admin disable");
                  try {
                    dao.runAtomic(
                        true,
                        conn ->
                            L086_MinigameClaimGuard.runGuardedBuildingRewardTx(
                                conn, charId, 1, tStart + 3_000L));
                    return Boolean.FALSE;
                  } catch (BusinessRejectionException expected) {
                    return Boolean.TRUE;
                  }
                });
        Future<Void> admin =
            pool.submit(
                () -> {
                  check(preCheckDone.await(5, TimeUnit.SECONDS), "wait pre-lock check");
                  P12EventConfigStore.configureWindow(
                      dao, P12MinigameEventService.EVENT_KEY_BUILDING, false, tStart, tEnd);
                  adminDisabled.countDown();
                  return null;
                });
        admin.get(5, TimeUnit.SECONDS);
        check(Boolean.TRUE.equals(player.get(5, TimeUnit.SECONDS)), "TOCTOU admin disable rejected in tx");
      } finally {
        pool.shutdownNow();
      }
      check(queryGold(db, charId) == goldBefore, "TOCTOU rollback preserves gold");
      check(
          queryItemCount(db, charId, P12MinigameEventService.REWARD_ITEM_BUILDING) == itemsBefore,
          "TOCTOU rollback preserves items");
      check(queryClaimCount(db, charId, P12MinigameEventService.GAME_BUILDING) == 0, "TOCTOU rollback 0 claims");

      // 3b) 重新开启但越过 end_at 窗口后必须拒绝
      P12EventConfigStore.configureWindow(
          dao, P12MinigameEventService.EVENT_KEY_BUILDING, true, tStart, tEnd);
      expectRejected(
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      L086_MinigameClaimGuard.runGuardedBuildingRewardTx(conn, charId, 1, tEnd + 1_000L)),
          "expired event window rejected in tx");

      // 3c) 时钟回拨保护：传入更早时间戳时单调快照不得回退到旧营业日
      L086_MinigameClaimGuard.ClockSnapshot high =
          L086_MinigameClaimGuard.captureMonotonicSnapshot(tEnd + 5_000L);
      L086_MinigameClaimGuard.ClockSnapshot rolledBack =
          L086_MinigameClaimGuard.captureMonotonicSnapshot(tStart - 86_400_000L);
      check(
          rolledBack.monotonicNowMillis() >= high.monotonicNowMillis(),
          "monotonic clock never moves backwards");
      check(rolledBack.businessDay().equals(high.businessDay()), "business day does not roll back");
      System.out.println("TOCTOU_AND_CLOCK_PASS admin_disable=BLOCKED expired=BLOCKED monotonic=OK");
    }
  }

  /** 场景 4：验证服务端会话分值上界核验。 */
  private static void verifyGenericScoreBounds(LocalDate day) {
    long startMs = cstMillis(day, LocalTime.of(12, 0, 0));
    expectRejected(
        () -> L086_MinigameClaimGuard.validateGenericSessionScore(500, startMs, startMs + 200L),
        "reject instant high score < 1s");
    expectRejected(
        () -> L086_MinigameClaimGuard.validateGenericSessionScore(1_000, startMs, startMs + 2_000L),
        "reject score exceeding 250/s bound");
    expectRejected(
        () -> L086_MinigameClaimGuard.validateGenericSessionScore(-1, startMs, startMs + 5_000L),
        "reject negative score");
    expectRejected(
        () ->
            L086_MinigameClaimGuard.validateGenericSessionScore(
                P12MinigameEventService.KEYPUSH_MAX_SCORE + 1, startMs, startMs + 60_000L),
        "reject score above global max");
    int valid = L086_MinigameClaimGuard.validateGenericSessionScore(800, startMs, startMs + 4_000L);
    check(valid == 800, "accept score within elapsed server bound");
    System.out.println("SCORE_BOUND_PASS valid_score=" + valid);
  }

  /** 场景 5：验证道具表缺失或道具目录缺项时 fail-closed 整笔事务回滚，不静默吞奖。 */
  private static void verifyFailClosedMissingItemTableRollback(Path tempDir, LocalDate day)
      throws Exception {
    Path dbPath = tempDir.resolve("failclosed.db");
    int buildingChar = 8631;
    int genericChar = 8632;
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine batch = new SqliteWriteBatchEngine(db, 5, 2)) {
      seedDatabase(db, buildingChar, genericChar);
      P12WaveStateDao dao = new P12WaveStateDao(db, batch);
      enableMinigameEvents(dao, 0L, 0L);

      long t0 = cstMillis(day, LocalTime.of(13, 0, 0));
      invokeService(HANDLE_BUILDING_AT, dao, buildingChar, u32(1), t0);
      dao.runAtomic(
          true,
          conn -> L086_MinigameClaimGuard.runGuardedGenericPlayTx(conn, genericChar, 1, t0 + 1_000L));

      long buildingGoldBefore = queryGold(db, buildingChar);
      long genericGoldBefore = queryGold(db, genericChar);

      // 5a) 删除 ItemInfo 中道具定义 -> 通用领奖 fail-closed 回滚，金币与 active_session 保持原状
      dao.runAtomic(
          true,
          conn -> {
            try (Statement st = conn.createStatement()) {
              st.execute("DELETE FROM ItemInfo");
            }
            return Boolean.TRUE;
          });
      expectRejected(
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      L086_MinigameClaimGuard.runGuardedGenericRewardTx(conn, genericChar, 200, t0 + 5_000L)),
          "missing ItemInfo row triggers fail-closed rollback");
      check(queryGold(db, genericChar) == genericGoldBefore, "missing item row rolls back gold");
      check(queryClaimCount(db, genericChar, P12MinigameEventService.GAME_GENERIC) == 0, "0 claim rows");
      MinigameState stillActive =
          P12MinigameEventService.loadState(dao, genericChar, P12MinigameEventService.GAME_GENERIC);
      check(stillActive != null && stillActive.activeSession(), "active_session rolled back cleanly");

      // 5b) 删除 ItemInfo 整表 -> 叠楼领奖 fail-closed 回滚，金币与领奖表零残留
      dao.runAtomic(
          true,
          conn -> {
            try (Statement st = conn.createStatement()) {
              st.execute("DROP TABLE ItemInfo");
            }
            return Boolean.TRUE;
          });
      expectRejected(
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      L086_MinigameClaimGuard.runGuardedBuildingRewardTx(conn, buildingChar, 1, t0 + 6_000L)),
          "dropped ItemInfo table triggers fail-closed rollback");
      check(queryGold(db, buildingChar) == buildingGoldBefore, "dropped table rolls back building gold");
      check(queryClaimCount(db, buildingChar, P12MinigameEventService.GAME_BUILDING) == 0, "0 building claims");
      System.out.println("FAIL_CLOSED_PASS missing_catalog=ROLLBACK dropped_table=ROLLBACK");
    }
  }

  /** 场景 6：32 线程 CyclicBarrier 并发冲击叠楼领奖与通用模式领奖，严格校验 ok=1/32 守恒。 */
  private static void verify32ThreadConcurrentClaimConservation(Path tempDir, LocalDate day)
      throws Exception {
    Path dbPath = tempDir.resolve("race32.db");
    int buildingChar = 8641;
    int genericChar = 8642;
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine batch = new SqliteWriteBatchEngine(db, 5, 2)) {
      seedDatabase(db, buildingChar, genericChar);
      P12WaveStateDao dao = new P12WaveStateDao(db, batch);
      enableMinigameEvents(dao, 0L, 0L);

      long t0 = cstMillis(day, LocalTime.of(14, 0, 0));

      // 6a) 32 线程并发叠楼领奖
      invokeService(HANDLE_BUILDING_AT, dao, buildingChar, u32(1), t0);
      long bGoldBefore = queryGold(db, buildingChar);
      int bItemsBefore = queryItemCount(db, buildingChar, P12MinigameEventService.REWARD_ITEM_BUILDING);
      int[] bCounts =
          runBarrierRace(
              CONCURRENCY_THREADS,
              () ->
                  dao.runAtomic(
                      true,
                      conn ->
                          L086_MinigameClaimGuard.runGuardedBuildingRewardTx(
                              conn, buildingChar, 1, t0 + 2_000L)));
      check(bCounts[0] == 1, "32-thread building claim ok == 1, actual=" + bCounts[0]);
      check(bCounts[1] == CONCURRENCY_THREADS - 1, "32-thread building claim rejected == 31");
      check(bCounts[2] == 0, "32-thread building claim unexpected errors == 0");
      check(
          queryGold(db, buildingChar) - bGoldBefore == P12MinigameEventService.BUILDING_EVENT_BONUS_GOLD,
          "32-thread building gold delta == 700");
      check(
          queryItemCount(db, buildingChar, P12MinigameEventService.REWARD_ITEM_BUILDING) - bItemsBefore
              == 1,
          "32-thread building item delta == 1");
      check(queryClaimCount(db, buildingChar, P12MinigameEventService.GAME_BUILDING) == 1, "1 building claim row");

      // 6b) 32 线程并发通用小游戏领奖
      dao.runAtomic(
          true,
          conn -> L086_MinigameClaimGuard.runGuardedGenericPlayTx(conn, genericChar, 1, t0 + 3_000L));
      long gGoldBefore = queryGold(db, genericChar);
      int gItemsBefore = queryItemCount(db, genericChar, P12MinigameEventService.REWARD_ITEM_GENERIC);
      int[] gCounts =
          runBarrierRace(
              CONCURRENCY_THREADS,
              () ->
                  dao.runAtomic(
                      true,
                      conn ->
                          L086_MinigameClaimGuard.runGuardedGenericRewardTx(
                              conn, genericChar, 400, t0 + 8_000L)));
      check(gCounts[0] == 1, "32-thread generic claim ok == 1, actual=" + gCounts[0]);
      check(gCounts[1] == CONCURRENCY_THREADS - 1, "32-thread generic claim rejected == 31");
      check(gCounts[2] == 0, "32-thread generic claim unexpected errors == 0");
      check(
          queryGold(db, genericChar) - gGoldBefore == P12MinigameEventService.GENERIC_GOLD_REWARD,
          "32-thread generic gold delta == 600");
      check(
          queryItemCount(db, genericChar, P12MinigameEventService.REWARD_ITEM_GENERIC) - gItemsBefore
              == 1,
          "32-thread generic item delta == 1");
      check(queryClaimCount(db, genericChar, P12MinigameEventService.GAME_GENERIC) == 1, "1 generic claim row");
      MinigameState settled =
          P12MinigameEventService.loadState(dao, genericChar, P12MinigameEventService.GAME_GENERIC);
      check(settled != null && !settled.activeSession(), "32-thread generic active_session == 0");

      System.out.println(
          "RACE32_PASS building_ok=" + bCounts[0] + "/" + CONCURRENCY_THREADS
              + " generic_ok=" + gCounts[0] + "/" + CONCURRENCY_THREADS);
    }
  }

  private static int[] runBarrierRace(int threads, Runnable action) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger unexpected = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await(10, TimeUnit.SECONDS);
                    action.run();
                    ok.incrementAndGet();
                  } catch (BusinessRejectionException expected) {
                    rejected.incrementAndGet();
                  } catch (Exception failure) {
                    unexpected.incrementAndGet();
                    failure.printStackTrace(System.err);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      return new int[] {ok.get(), rejected.get(), unexpected.get()};
    } finally {
      pool.shutdownNow();
    }
  }

  private static void seedDatabase(Database db, int... characterIds) throws SQLException {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      P12MinigameEventService.ensureSchema(conn);
      for (int id : characterIds) {
        st.execute("INSERT INTO account(id, login) VALUES (" + (100_000 + id) + ", 'L086Acc" + id + "')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, level, gold, dia) VALUES ("
                + id + ", " + (100_000 + id) + ", 0, 'L086Hero" + id + "', 60, " + INITIAL_GOLD + ", 0)");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES (101, '"
              + P12MinigameEventService.REWARD_ITEM_ID
              + "', 'MATERIAL', 9999, 9999, 'RARE', 100.0)");
    }
  }

  private static void enableMinigameEvents(P12WaveStateDao dao, long startAt, long endAt) {
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_BUILDING, true, startAt, endAt);
    P12EventConfigStore.configureWindow(
        dao, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME, true, startAt, endAt);
  }

  private static Method resolveServiceMethod(String name) {
    try {
      Method m =
          P12MinigameEventService.class.getDeclaredMethod(
              name, P12WaveStateDao.class, int.class, Packet.class, Map.class, long.class);
      m.setAccessible(true);
      return m;
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException("missing P12MinigameEventService." + name, missing);
    }
  }

  private static void invokeService(
      Method method, P12WaveStateDao dao, int charId, byte[] body, long nowMillis) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet packet = new Packet(0, body);
    try {
      method.invoke(null, dao, charId, packet, overrides, nowMillis);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException("service invocation failed", wrapped.getCause());
    } catch (IllegalAccessException illegal) {
      throw new IllegalStateException("cannot invoke service method", illegal);
    }
  }

  private static byte[] u32(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static long cstMillis(LocalDate day, LocalTime time) {
    return day.atTime(time).atZone(CST).toInstant().toEpochMilli();
  }

  private static long queryGold(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character exists: " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private static int queryItemCount(Database db, int characterId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryClaimCount(Database db, int characterId, String gameType)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p12_minigame_reward_claim "
                    + "WHERE character_id = ? AND game_type = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, gameType);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void expectRejected(Runnable action, String label) {
    boolean rejected = false;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, label);
  }

  private static void check(boolean condition, String label) {
    ASSERTIONS.incrementAndGet();
    if (!condition) {
      throw new AssertionError("L086_MinigameEventRaceTest failed: " + label);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // best-effort cleanup of temp directory
        }
      });
    }
  }
}
