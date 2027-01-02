// 【模块职责】红队复现与回归验证 L061 领主扇区重进刷怪与递增 npc_serial 绕过防线胶囊。
// 【上游入口与下游输出】独立运行 main 入口调用 L061_BossSectorReentryGuard，输出结构化断言结果并以退出码 0 表示全量通过。
// 【线程模型与不变量】每个用例使用独立守卫实例避免全局态污染，不触碰真实数据库或存档，并发用例同步起跑后回收线程池。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_BossSectorReentryGuard 后必须重新编译并运行本类确认全部断言通过。
package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L061_BossSectorReentryGuard;
import org.jfzr.redteam.guards.L061_BossSectorReentryGuard.Decision;
import org.jfzr.redteam.guards.L061_BossSectorReentryGuard.ReasonCode;

public final class L061_BossReentryFarmTest {
  private static final long CHAR_ID = 10042L;
  private static final long OTHER_CHAR_ID = 10099L;
  private static final String RUN_1 = "run-l061-001";
  private static final String RUN_2 = "run-l061-002";
  private static final String STAGE_ID = "Stage_Cathedral_01";
  private static final String PREV_SECTOR = "Sector_02";
  private static final String BOSS_SECTOR = "Sector_Boss";
  private static final String BOSS_NPC_A = "Npc_Boss_CathedralLord";
  private static final String BOSS_NPC_B = "Npc_Boss_TwinGuard";

  private static int assertionCount = 0;

  private L061_BossReentryFarmTest() {}

  public static void main(String[] args) throws Exception {
    testBossSectorLockBlocksRetreatAndReentryReset();
    testMonotonicSerialReplayBlockedByBossQuota();
    testNegativeRegressionNormalBacktrackNewRunAndMultiBoss();
    testConcurrentQuotaRaceAndCleanup();
    testBoundedCapacityEvictionAndInvalidInputs();
    System.out.println(
        "{\"l061BossReentryAssertions\":" + assertionCount + ",\"status\":\"PASS\"}");
  }

  private static void testBossSectorLockBlocksRetreatAndReentryReset() {
    var guard = new L061_BossSectorReentryGuard();

    boolean firstLock = guard.lockSettledBossSector(CHAR_ID, RUN_1, STAGE_ID, BOSS_SECTOR);
    assertTrue(firstLock, "首次锁定已结算领主扇区应返回 true");
    assertTrue(
        guard.isBossSectorSettled(CHAR_ID, RUN_1, STAGE_ID, BOSS_SECTOR),
        "已锁定领主扇区查询应返回 true");

    Decision retreat =
        guard.evaluateSectorPassage(
            CHAR_ID, RUN_1, STAGE_ID, BOSS_SECTOR, true, true, PREV_SECTOR);
    assertDenied(
        retreat, ReasonCode.BOSS_SECTOR_SETTLED_LOCKED, "已结算领主扇区沿来路传送门退回上一扇区必须被拒绝");

    Decision reentryPassage =
        guard.evaluateSectorPassage(
            CHAR_ID, RUN_1, STAGE_ID, PREV_SECTOR, false, false, BOSS_SECTOR);
    assertDenied(
        reentryPassage, ReasonCode.BOSS_SECTOR_SETTLED_LOCKED, "从上一扇区重进已锁定领主房必须被拒绝");

    Decision reentryReset =
        guard.evaluateReentryReset(CHAR_ID, RUN_1, STAGE_ID, BOSS_SECTOR, true);
    assertDenied(
        reentryReset, ReasonCode.BOSS_REENTRY_RESET_DENIED, "重进已结算领主房触发 settlement.reset 必须被拒绝");

    System.out.println("  [OK] Case 1: 领主清场锁定后退回上一扇区与重进重置 settlement 全部拦截");
  }

  private static void testMonotonicSerialReplayBlockedByBossQuota() {
    var guard = new L061_BossSectorReentryGuard();
    int[] simulatedSerials = new int[] {900001, 900002, 900003};

    for (int i = 0; i < simulatedSerials.length; i++) {
      int npcSerial = simulatedSerials[i];
      Decision loot = guard.tryConsumeBossLootQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A);
      Decision exp = guard.tryConsumeBossExpQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A);
      if (i == 0) {
        assertAllowed(loot, "首次击杀 serial=" + npcSerial + " 掉落应放行");
        assertAllowed(exp, "首次击杀 serial=" + npcSerial + " 经验应放行");
        assertEquals(1, loot.usedCount(), "首杀掉落计数应为 1");
        assertEquals(1, exp.usedCount(), "首杀经验计数应为 1");
      } else {
        assertDenied(
            loot,
            ReasonCode.BOSS_RUN_LOOT_CAP_REACHED,
            "递增重放 serial=" + npcSerial + " 掉落必须被单局领主配额拦截");
        assertDenied(
            exp,
            ReasonCode.BOSS_RUN_EXP_CAP_REACHED,
            "递增重放 serial=" + npcSerial + " 经验必须被单局领主配额拦截");
      }
    }

    // Explicit multi-phase cap=2 check
    Decision phase1 = guard.tryConsumeBossLootQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_B, 2);
    Decision phase2 = guard.tryConsumeBossLootQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_B, 2);
    Decision phase3 = guard.tryConsumeBossLootQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_B, 2);
    assertAllowed(phase1, "多阶段上限 cap=2 第 1 次应放行");
    assertAllowed(phase2, "多阶段上限 cap=2 第 2 次应放行");
    assertDenied(phase3, ReasonCode.BOSS_RUN_LOOT_CAP_REACHED, "多阶段上限 cap=2 第 3 次必须拒绝");

    System.out.println("  [OK] Case 2: 模拟 nextBaseSerial 递增 900001..900003 仅首杀放行，重复掉落与经验 100% 拦截");
  }

  private static void testNegativeRegressionNormalBacktrackNewRunAndMultiBoss() {
    var guard = new L061_BossSectorReentryGuard();
    guard.lockSettledBossSector(CHAR_ID, RUN_1, STAGE_ID, BOSS_SECTOR);
    assertAllowed(
        guard.tryConsumeBossLootQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A),
        "RUN_1 Boss A 首杀掉落放行");
    assertAllowed(
        guard.tryConsumeBossExpQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A),
        "RUN_1 Boss A 首杀经验放行");

    // 1. Ordinary non-boss sector backtracking remains allowed
    Decision ordinaryBacktrack =
        guard.evaluateSectorPassage(
            CHAR_ID, RUN_1, STAGE_ID, PREV_SECTOR, false, false, "Sector_01");
    assertAllowed(ordinaryBacktrack, "普通已清扇区回溯拾取不应被领主锁误拦");
    Decision ordinaryReset =
        guard.evaluateReentryReset(CHAR_ID, RUN_1, STAGE_ID, "Sector_01", false);
    assertAllowed(ordinaryReset, "普通扇区切图不应触发领主重置拒绝");

    // 2. Different boss NPC in same run & sector gets independent quota
    assertAllowed(
        guard.tryConsumeBossLootQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_B),
        "同局同扇区不同 boss_npc_id 掉落应正常放行");
    assertAllowed(
        guard.tryConsumeBossExpQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_B),
        "同局同扇区不同 boss_npc_id 经验应正常放行");

    // 3. New run_id gets clean lock and full first-kill quota
    assertTrue(
        !guard.isBossSectorSettled(CHAR_ID, RUN_2, STAGE_ID, BOSS_SECTOR),
        "新 run_id 不应继承上一局的领主扇区锁定");
    assertAllowed(
        guard.evaluateReentryReset(CHAR_ID, RUN_2, STAGE_ID, BOSS_SECTOR, true),
        "新 run_id 首次进入领主房应放行");
    assertAllowed(
        guard.tryConsumeBossLootQuota(CHAR_ID, RUN_2, BOSS_SECTOR, BOSS_NPC_A),
        "新 run_id 首杀掉落应正常放行");
    assertAllowed(
        guard.tryConsumeBossExpQuota(CHAR_ID, RUN_2, BOSS_SECTOR, BOSS_NPC_A),
        "新 run_id 首杀经验应正常放行");

    // 4. Different character_id is isolated
    assertAllowed(
        guard.tryConsumeBossLootQuota(OTHER_CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A),
        "不同角色不应受其他角色领主配额影响");

    System.out.println("  [OK] Case 3: 负向回归（普通扇区回溯、新 run_id、同局不同领主与跨角色隔离）全部放行");
  }

  private static void testConcurrentQuotaRaceAndCleanup() throws Exception {
    var guard = new L061_BossSectorReentryGuard();
    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger lootGranted = new AtomicInteger(0);
    AtomicInteger expGranted = new AtomicInteger(0);
    AtomicInteger lootDenied = new AtomicInteger(0);
    AtomicInteger expDenied = new AtomicInteger(0);

    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitQuietly(start);
                  Decision loot =
                      guard.tryConsumeBossLootQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A);
                  if (loot.isAllowed()) {
                    lootGranted.incrementAndGet();
                  } else if (loot.reasonCode() == ReasonCode.BOSS_RUN_LOOT_CAP_REACHED) {
                    lootDenied.incrementAndGet();
                  }
                  Decision exp =
                      guard.tryConsumeBossExpQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A);
                  if (exp.isAllowed()) {
                    expGranted.incrementAndGet();
                  } else if (exp.reasonCode() == ReasonCode.BOSS_RUN_EXP_CAP_REACHED) {
                    expDenied.incrementAndGet();
                  }
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    assertEquals(1, lootGranted.get(), "16 线程并发申请同一领主掉落仅允许成功 1 次");
    assertEquals(threads - 1, lootDenied.get(), "其余 15 次并发掉落必须返回 BOSS_RUN_LOOT_CAP_REACHED");
    assertEquals(1, expGranted.get(), "16 线程并发申请同一领主经验仅允许成功 1 次");
    assertEquals(threads - 1, expDenied.get(), "其余 15 次并发经验必须返回 BOSS_RUN_EXP_CAP_REACHED");

    guard.lockSettledBossSector(CHAR_ID, RUN_1, STAGE_ID, BOSS_SECTOR);
    assertEquals(1, guard.trackedRunCount(), "清理前应跟踪 1 个 run");
    guard.clearRun(CHAR_ID, RUN_1);
    assertEquals(0, guard.trackedRunCount(), "clearRun 后应回收该 run 全部状态");
    assertTrue(
        !guard.isBossSectorSettled(CHAR_ID, RUN_1, STAGE_ID, BOSS_SECTOR),
        "clearRun 后锁定状态应已清空");

    System.out.println("  [OK] Case 4: 16 线程并发竞态严格单次放行且 clearRun 正确回收内存");
  }

  private static void testBoundedCapacityEvictionAndInvalidInputs() {
    var guard = new L061_BossSectorReentryGuard(4);
    for (int i = 0; i < 10; i++) {
      guard.lockSettledBossSector(CHAR_ID, "run-evict-" + i, STAGE_ID, BOSS_SECTOR);
    }
    assertTrue(guard.trackedRunCount() <= 4, "容量上限保护应将跟踪 run 数控制在 maxTrackedRuns 以内");

    assertDenied(
        guard.evaluateSectorPassage(0L, RUN_1, STAGE_ID, BOSS_SECTOR, true, true, PREV_SECTOR),
        ReasonCode.INVALID_IDENTITY,
        "非法 characterId 应返回 INVALID_IDENTITY");
    assertDenied(
        guard.tryConsumeBossLootQuota(CHAR_ID, " ", BOSS_SECTOR, BOSS_NPC_A),
        ReasonCode.INVALID_IDENTITY,
        "空白 runId 应返回 INVALID_IDENTITY");
    assertDenied(
        guard.tryConsumeBossExpQuota(CHAR_ID, RUN_1, BOSS_SECTOR, BOSS_NPC_A, 0),
        ReasonCode.INVALID_IDENTITY,
        "非正数上限 cap 应返回 INVALID_IDENTITY");

    System.out.println("  [OK] Case 5: 有界容量淘汰与非法身份边界校验全部通过");
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void assertAllowed(Decision decision, String message) {
    assertionCount++;
    if (decision == null || !decision.isAllowed() || decision.reasonCode() != ReasonCode.ALLOWED) {
      throw new AssertionError(message + " | actual=" + decision);
    }
  }

  private static void assertDenied(Decision decision, ReasonCode expected, String message) {
    assertionCount++;
    if (decision == null || !decision.isDenied() || decision.reasonCode() != expected) {
      throw new AssertionError(
          message + " | expected=" + expected + " actual=" + decision);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    assertionCount++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(int expected, int actual, String message) {
    assertionCount++;
    if (expected != actual) {
      throw new AssertionError(message + " | expected=" + expected + " actual=" + actual);
    }
  }
}
