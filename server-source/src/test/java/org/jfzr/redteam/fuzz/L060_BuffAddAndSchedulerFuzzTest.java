// 【模块职责】实弹压测 L060_BuffAuthorityGuard 的 0xBB4E 门控、白名单校验、并发容量封顶及基线复现。
// 【上游入口与下游输出】独立 Java 21 main 入口，验证 L060_BuffAuthorityGuard 与隔离 BuffTickScheduler 行为。
// 【线程模型与不变量】8 线程并发压测验证全局 4096 与 actorHps 8192 封顶不越界；使用隔离实例不触碰数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 build.py，使用 javac --release 21 编译后直接运行 main。
package org.jfzr.redteam.fuzz;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.ItemHash;
import org.jfzr.redteam.guards.L060_BuffAuthorityGuard;
import org.jfzr.redteam.guards.L060_BuffAuthorityGuard.BuffDecision;

/**
 * L060 实弹渗透与压测套件（无 JUnit 依赖）。
 */
public final class L060_BuffAddAndSchedulerFuzzTest {
  private static final int PLAYER_SERIAL = 10_001;
  private static final int VICTIM_SERIAL = 20_002;
  private static final int THREAD_COUNT = 8;

  private L060_BuffAddAndSchedulerFuzzTest() {}

  public static void main(String[] args) throws Exception {
    L060_BuffAuthorityGuard.runSelfTest();
    System.out.println("L060_BuffAuthorityGuard.runSelfTest() PASS");

    runCaseA_ClientBuffEchoGate();
    runCaseB_SpecValidationAndPermanentRejection();
    runCaseC_FloodAndConcurrentCapacityCaps();
    runCaseD_RefreshConsistencyAndSaturation();
    runCaseE_BaselineReproductionAndNegativeControl();

    System.out.println("ALL L060 FUZZ AND STRESS CASES PASS");
  }

  /** 用例 A：非单人在线 0xBB4E 伪造载荷与跨角色 targetSerial 100% 抑制，离线编解码放行。 */
  private static void runCaseA_ClientBuffEchoGate() {
    int gmGodHash = ItemHash.of("GM_GOD_MODE");
    int legitimateHash = ItemHash.of("BUFF_SOLO_BLESSING_01");
    Set<Integer> allowedHashes = Set.of(legitimateHash);

    byte[] forgedPayload = buildBuffAddWirePayload(9001, VICTIM_SERIAL, gmGodHash, 99, 999_999.0F);
    require(
        forgedPayload.length == L060_BuffAuthorityGuard.BUFF_ADD_WIRE_SIZE,
        "0xBB4E payload length must be 30 bytes");

    ByteBuffer reader = ByteBuffer.wrap(forgedPayload).order(ByteOrder.LITTLE_ENDIAN);
    reader.getInt(); // Serial
    int decodedTargetSerial = reader.getInt();
    reader.getInt(); // CasterSerial
    reader.getInt(); // CasterOwnerSerial
    int decodedHash = reader.getInt();

    require(
        L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, decodedTargetSerial, PLAYER_SERIAL, decodedHash, allowedHashes),
        "forged cross-actor GM_GOD_MODE must be suppressed when soloRebalanceEnabled=false");
    require(
        L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, PLAYER_SERIAL, PLAYER_SERIAL, gmGodHash, allowedHashes),
        "forged self GM_GOD_MODE must be suppressed");
    require(
        L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, VICTIM_SERIAL, PLAYER_SERIAL, legitimateHash, allowedHashes),
        "cross-actor legitimate buff hash must still be suppressed");
    require(
        !L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            false, false, decodedTargetSerial, PLAYER_SERIAL, decodedHash, Set.of()),
        "offline channel (isOnlineChannel=false) must pass through for codec tests");
    require(
        !L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, PLAYER_SERIAL, PLAYER_SERIAL, legitimateHash, allowedHashes),
        "whitelisted self buff must be allowed");

    System.out.println("Case A (0xBB4E echo gate & offline passthrough) PASS");
  }

  /** 用例 B：0 时长永久化与超大叠层/超时长拦截。 */
  private static void runCaseB_SpecValidationAndPermanentRejection() {
    Set<String> whitelist = Set.of("BUFF_ATTACK_UP", "BUFF_PERM_AURA");

    BuffDecision zeroAndHugeStacks =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 1, 999_999, 0L, false, whitelist);
    require(
        !zeroAndHugeStacks.allowed()
            && "PERMANENT_BUFF_DISALLOWED".equals(zeroAndHugeStacks.reasonCode()),
        "durationMs=0 with allowPermanent=false must be rejected");

    BuffDecision overDuration =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 1, 5, 600_001L, false, whitelist);
    require(
        !overDuration.allowed() && "DURATION_EXCEEDS_LIMIT".equals(overDuration.reasonCode()),
        "durationMs=600_001L must be rejected");

    BuffDecision hugeStacks =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 1, 999_999, 30_000L, false, whitelist);
    require(
        !hugeStacks.allowed() && "MAX_STACKS_OUT_OF_RANGE".equals(hugeStacks.reasonCode()),
        "maxStacks=999999 must be rejected");

    BuffDecision badLevel =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 101, 5, 30_000L, false, whitelist);
    require(
        !badLevel.allowed() && "LEVEL_OUT_OF_RANGE".equals(badLevel.reasonCode()),
        "level=101 must be rejected");

    BuffDecision valid =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 10, 5, 600_000L, false, whitelist);
    require(valid.allowed() && valid.sanitizedSpec() != null, "valid spec must be accepted");

    System.out.println("Case B (zero-duration & bounds validation) PASS");
  }

  /** 用例 C：单角色 500 条洪泛在第 65 条封顶 + 8 线程并发 5000 条全局 4096 封顶 + actorHps 8192 封顶。 */
  private static void runCaseC_FloodAndConcurrentCapacityCaps() throws Exception {
    int acceptedSingle = 0;
    int rejectedSingle = 0;
    for (int i = 0; i < 500; i++) {
      BuffDecision d =
          L060_BuffAuthorityGuard.checkSchedulerCapacity(acceptedSingle, acceptedSingle, 1, false);
      if (d.allowed()) {
        acceptedSingle++;
      } else {
        rejectedSingle++;
      }
    }
    require(acceptedSingle == 64 && rejectedSingle == 436, "single-actor 500 flood must cap at 64");
    require(
        L060_BuffAuthorityGuard.checkSchedulerCapacity(acceptedSingle, 4096, 8192, true).allowed(),
        "refresh of existing buff must bypass new-entry cap");

    int globalAccepted = runConcurrentGlobalBuffFlood(5000);
    require(
        globalAccepted == L060_BuffAuthorityGuard.MAX_GLOBAL_BUFFS,
        "global 5000 concurrent flood must cap at 4096, got " + globalAccepted);

    int hpAccepted = runConcurrentActorHpFlood(9000);
    require(
        hpAccepted == L060_BuffAuthorityGuard.MAX_GLOBAL_ACTOR_HPS,
        "actorHps 9000 concurrent flood must cap at 8192, got " + hpAccepted);

    System.out.println(
        "Case C (single=64/500, global=" + globalAccepted + "/5000, actorHps=" + hpAccepted
            + "/9000) PASS");
  }

  private static int runConcurrentGlobalBuffFlood(int totalAttempts) throws Exception {
    return runConcurrentCapacityFlood(totalAttempts, true);
  }

  private static int runConcurrentActorHpFlood(int totalAttempts) throws Exception {
    return runConcurrentCapacityFlood(totalAttempts, false);
  }

  private static int runConcurrentCapacityFlood(int totalAttempts, boolean checkGlobalBuff)
      throws Exception {
    Object lock = new Object();
    AtomicInteger acceptedCount = new AtomicInteger(0);
    AtomicReference<Throwable> error = new AtomicReference<>();
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch doneGate = new CountDownLatch(THREAD_COUNT);
    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);

    int perThread = totalAttempts / THREAD_COUNT;
    try {
      for (int t = 0; t < THREAD_COUNT; t++) {
        int attempts = perThread + (t == 0 ? totalAttempts % THREAD_COUNT : 0);
        pool.execute(
            () ->
                executeFloodWorker(
                    attempts, checkGlobalBuff, lock, acceptedCount, error, startGate, doneGate));
      }
      startGate.countDown();
      require(doneGate.await(15, TimeUnit.SECONDS), "concurrent flood threads timed out");
    } finally {
      pool.shutdownNow();
    }
    require(error.get() == null, "unexpected error in concurrent flood: " + error.get());
    return acceptedCount.get();
  }

  private static void executeFloodWorker(
      int attempts,
      boolean checkGlobalBuff,
      Object lock,
      AtomicInteger acceptedCount,
      AtomicReference<Throwable> error,
      CountDownLatch startGate,
      CountDownLatch doneGate) {
    try {
      startGate.await();
      for (int i = 0; i < attempts; i++) {
        tryAcquireCapacitySlot(checkGlobalBuff, lock, acceptedCount);
      }
    } catch (Throwable ex) {
      error.compareAndSet(null, ex);
    } finally {
      doneGate.countDown();
    }
  }

  private static void tryAcquireCapacitySlot(
      boolean checkGlobalBuff, Object lock, AtomicInteger acceptedCount) {
    synchronized (lock) {
      int current = acceptedCount.get();
      BuffDecision decision =
          checkGlobalBuff
              ? L060_BuffAuthorityGuard.checkSchedulerCapacity(0, current, 0, false)
              : L060_BuffAuthorityGuard.checkSchedulerCapacity(0, 0, current, false);
      if (decision.allowed()) {
        acceptedCount.incrementAndGet();
      }
    }
  }

  /** 用例 D：叠层刷新统一使用 existing.spec.durationMs() 且在 Long.MAX_VALUE - 100 饱和不溢出。 */
  private static void runCaseD_RefreshConsistencyAndSaturation() {
    long nowMs = 1_700_000_000_000L;
    long existingDurationMs = 15_000L;
    long refreshed =
        L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nowMs, existingDurationMs, true);
    require(
        refreshed == nowMs + existingDurationMs,
        "refresh must use existing spec durationMs");

    long nearMaxNow = Long.MAX_VALUE - 100L;
    long saturated =
        L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nearMaxNow, 5_000L, true);
    require(
        saturated == Long.MAX_VALUE && saturated > 0L,
        "refresh near Long.MAX_VALUE must saturate to Long.MAX_VALUE without wraparound");

    long noRefresh =
        L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nowMs, existingDurationMs, false);
    require(noRefresh == -1L, "refreshOnStack=false must return -1L");

    long zeroDurRefresh = L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nowMs, 0L, true);
    long negDurRefresh = L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nowMs, -15_000L, true);
    long minDurRefresh =
        L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nowMs, Long.MIN_VALUE, true);
    require(
        zeroDurRefresh == -1L && zeroDurRefresh != Long.MAX_VALUE,
        "durationMs=0 refresh must return -1L and never Long.MAX_VALUE");
    require(
        negDurRefresh == -1L && negDurRefresh != Long.MAX_VALUE,
        "negative durationMs refresh must return -1L and never Long.MAX_VALUE");
    require(
        minDurRefresh == -1L && minDurRefresh != Long.MAX_VALUE,
        "Long.MIN_VALUE durationMs refresh must return -1L and never Long.MAX_VALUE");

    System.out.println("Case D (refresh consistency, saturating addition & non-positive rejection) PASS");
  }

  /** 用例 E：隔离 BuffTickScheduler 复现 C5 现状基线并核对 Case 8 地板防护阴性对照。 */
  private static void runCaseE_BaselineReproductionAndNegativeControl() {
    long nowMs = 1_000_000L;
    try (BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      BuffTickScheduler.BuffSpec permSpec =
          new BuffTickScheduler.BuffSpec(
              "C5_PERM_ZERO", "debug", 1, 1, 0L, 0L, 0.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSnapshot permSnap =
          scheduler.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, permSpec, nowMs);
      boolean permZeroObserved = permSnap.endTimeMs() == Long.MAX_VALUE;

      for (int i = 0; i < 500; i++) {
        BuffTickScheduler.BuffSpec floodSpec =
            new BuffTickScheduler.BuffSpec(
                "C5_FLOOD_" + i, "debug", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of(), false, false);
        scheduler.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, floodSpec, nowMs);
      }
      List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(PLAYER_SERIAL, nowMs);
      int activeCount = active.size();
      require(permZeroObserved, "baseline C5 must reproduce perm(dur=0)=true prior to wiring");
      require(activeCount == 501, "baseline C5 must reproduce flood_500_activeBuffs=501");

      // Case 8 阴性对照：BuffTickScheduler.addFloor 既有 Long.MAX_VALUE 与 NaN 防护必须保持有效
      scheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              PLAYER_SERIAL, 1, "C8_MAX_END", 0F, 0F, 0F, 0F, 0F, 1F, Long.MAX_VALUE, true));
      scheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              PLAYER_SERIAL, 2, "C8_NAN_POS", Float.NaN, 0F, 0F, 0F, 0F, 1F, nowMs + 5000L, true));
      int acceptedFloors = scheduler.activeFloors(nowMs).size();
      require(acceptedFloors == 0, "Case 8 negative control addFloor must reject invalid floors");

      System.out.println(
          "Case E [baseline C5] perm(dur=0)=" + permZeroObserved
              + ", flood_500_activeBuffs=" + activeCount
              + " | [negative C8] accepted=" + acceptedFloors + " PASS");
    }
  }

  private static byte[] buildBuffAddWirePayload(
      int serial, int targetSerial, int buffHash, int level, float durationSec) {
    ByteBuffer buf =
        ByteBuffer.allocate(L060_BuffAuthorityGuard.BUFF_ADD_WIRE_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putInt(targetSerial);
    buf.putInt(PLAYER_SERIAL);
    buf.putInt(PLAYER_SERIAL);
    buf.putInt(buffHash);
    buf.putShort((short) level);
    buf.putFloat(durationSec);
    buf.putInt(0x13572468);
    return buf.array();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060_BuffAddAndSchedulerFuzzTest failed: " + message);
    }
  }
}
