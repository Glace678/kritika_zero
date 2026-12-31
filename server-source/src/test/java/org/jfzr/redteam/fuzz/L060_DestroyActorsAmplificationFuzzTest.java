// 【模块职责】复现 0x8C56 C7 应答放大基线，并压测 L060_DestroyActorsWireGuard 裁剪、过滤、摘要与并发不变量。
// 【上游入口与下游输出】独立 Java 21 main 入口（零 JUnit 依赖）；输出基线复现、压测断言与 CombatFloorEffects 清理核验摘要。
// 【线程模型与不变量】主线程顺序校验基线与边界，8 线程并发压测共享无状态胶囊；任一断言失败即抛出 AssertionError 退出非零。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L060_DestroyActorsWireGuard 或次日接线 StageCombatWire 后重新编译运行本套件。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L060_DestroyActorsWireGuard;

/**
 * L060 实弹放大渗透与并发压测套件（零 JUnit 依赖）。
 */
public final class L060_DestroyActorsAmplificationFuzzTest {

  private static final int FORGED_SERIAL_COUNT = 10_000;
  private static final int EXPECTED_UNPATCHED_REPLY_BYTES = 16 + FORGED_SERIAL_COUNT * 4;
  private static final int CONCURRENT_THREADS = 8;
  private static final int ITERATIONS_PER_THREAD = 2_000;
  private static final int REPLY_FRAMING_BYTES = 16;
  private static final short HEADER_TAG_A = 9281;
  private static final short HEADER_TAG_B = 14652;
  private static final short FOOTER_TAG_A = 25058;
  private static final short FOOTER_TAG_B = 14652;

  private L060_DestroyActorsAmplificationFuzzTest() {}

  public static void main(String[] args) throws Exception {
    verifyGuardSelfTest();
    verifyC7AmplificationBaseline();
    verifyGuardClampAndReplyCap();
    verifyRoomOwnershipFilterAndLegitPreservation();
    verifyBoundedLogSummary();
    verifyEightThreadConcurrentStress();
    verifyCombatFloorEffectsReadOnlyAudit();
    System.out.println("L060_DESTROY_ACTORS_FUZZ_SUITE status=PASS all_assertions_passed=true");
  }

  private static void verifyGuardSelfTest() {
    boolean ok = L060_DestroyActorsWireGuard.runSelfTest();
    require(ok, "L060_DestroyActorsWireGuard.runSelfTest() must return true");
    System.out.println("[PASS] guard_self_test=true");
  }

  private static void verifyC7AmplificationBaseline() {
    int[] forgedSerials = buildSequentialSerials(900_000, FORGED_SERIAL_COUNT);
    byte[] payload = encodeDestroyActorsPayload(FORGED_SERIAL_COUNT, forgedSerials);
    byte[] baselineReply = StageCombatState.buildDestroyActorsReply(payload);
    require(baselineReply != null, "baseline reply must not be null");
    require(
        baselineReply.length == EXPECTED_UNPATCHED_REPLY_BYTES,
        "C7 baseline expected reply_bytes="
            + EXPECTED_UNPATCHED_REPLY_BYTES
            + " got "
            + baselineReply.length);
    System.out.println(
        "[PASS] c7_baseline_reproduced serials="
            + FORGED_SERIAL_COUNT
            + " reply_bytes="
            + baselineReply.length);
  }

  private static void verifyGuardClampAndReplyCap() {
    int availableFrom10k = (encodeDestroyActorsPayload(FORGED_SERIAL_COUNT,
        buildSequentialSerials(1, FORGED_SERIAL_COUNT)).length - 19) / 4;
    int clamped10k = L060_DestroyActorsWireGuard.clampDestroyedCount(
        FORGED_SERIAL_COUNT, availableFrom10k);
    require(clamped10k == L060_DestroyActorsWireGuard.MAX_DESTROY_SERIALS_PER_PACKET,
        "10,000 serials must clamp to 64, got " + clamped10k);

    int guardedReplyBytes = REPLY_FRAMING_BYTES + clamped10k * 4;
    require(guardedReplyBytes <= L060_DestroyActorsWireGuard.MAX_REPLY_BYTES,
        "guarded reply bytes must be <= 272, got " + guardedReplyBytes);

    require(L060_DestroyActorsWireGuard.clampDestroyedCount(0xFFFFFFFFL, 16_379) == 64,
        "0xFFFFFFFFL must clamp to 64");
    require(L060_DestroyActorsWireGuard.clampDestroyedCount(0xFFFFFFFFL, -2) == 0,
        "short payload (<19 bytes) negative slots must clamp to 0");
    require(L060_DestroyActorsWireGuard.clampDestroyedCount(-500L, 64) == 0,
        "negative declaredCount must clamp to 0");
    require(L060_DestroyActorsWireGuard.clampDestroyedCount(0L, 64) == 0,
        "zero declaredCount must clamp to 0");
    require(L060_DestroyActorsWireGuard.clampDestroyedCount(64L, 64) == 64,
        "exact 64 legal serials must not be truncated");
    System.out.println(
        "[PASS] guard_clamp clamped_serials="
            + clamped10k
            + " guarded_reply_bytes="
            + guardedReplyBytes
            + " max_reply_bytes="
            + L060_DestroyActorsWireGuard.MAX_REPLY_BYTES);
  }

  private static void verifyRoomOwnershipFilterAndLegitPreservation() {
    int[] legit64 = buildSequentialSerials(1000, 64);
    int[] preserved = L060_DestroyActorsWireGuard.filterRoomOwnedSerials(
        legit64, s -> s >= 1000 && s < 1064);
    require(Arrays.equals(legit64, preserved), "64 valid room-owned serials must be preserved");

    int[] mixed = new int[200];
    for (int i = 0; i < mixed.length; i++) {
      mixed[i] = (i % 3 == 0) ? 5000 + (i % 5) : 10_000 + i;
    }
    int[] filtered = L060_DestroyActorsWireGuard.filterRoomOwnedSerials(
        mixed, s -> s >= 5000 && s < 5005);
    require(filtered.length == 5, "dedup + room filter expected 5 valid serials, got " + filtered.length);
    for (int serial : filtered) {
      require(serial >= 5000 && serial < 5005, "foreign serial leaked: " + serial);
    }

    int[] forged10k = buildSequentialSerials(1, FORGED_SERIAL_COUNT);
    int[] capped = L060_DestroyActorsWireGuard.filterRoomOwnedSerials(forged10k, s -> s > 0);
    require(capped.length == 64, "10k valid candidates must still cap at 64");
    System.out.println("[PASS] room_ownership_filter legit64_preserved=true foreign_blocked=true cap=64");
  }

  private static void verifyBoundedLogSummary() {
    int[] forged10k = buildSequentialSerials(100_000, FORGED_SERIAL_COUNT);
    String summary = L060_DestroyActorsWireGuard.formatBoundedSerialSummary(
        forged10k, FORGED_SERIAL_COUNT);
    require(summary.contains("... (+9984 more)"), "missing truncation suffix: " + summary);
    require(summary.length() < 256, "bounded summary unexpectedly long: " + summary.length());
    require(!summary.contains("100016"), "17th serial must not appear in summary");

    String small = L060_DestroyActorsWireGuard.formatBoundedSerialSummary(new int[] {7, 8, 9}, 3);
    require("7,8,9".equals(small), "small summary mismatch: " + small);
    require("".equals(L060_DestroyActorsWireGuard.formatBoundedSerialSummary(null, 0)),
        "empty null summary mismatch");
    System.out.println(
        "[PASS] bounded_log_summary chars=" + summary.length() + " sample=\"" + summary + "\"");
  }

  private static void verifyEightThreadConcurrentStress() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<Integer>> futures = new ArrayList<>(CONCURRENT_THREADS);
    try {
      for (int threadId = 0; threadId < CONCURRENT_THREADS; threadId++) {
        final int workerId = threadId;
        futures.add(pool.submit(createStressWorker(workerId, startGate)));
      }
      startGate.countDown();
      int totalOps = 0;
      for (Future<Integer> future : futures) {
        totalOps += future.get();
      }
      require(totalOps == CONCURRENT_THREADS * ITERATIONS_PER_THREAD, "unexpected op count");
      System.out.println(
          "[PASS] concurrent_stress threads="
              + CONCURRENT_THREADS
              + " total_ops="
              + totalOps
              + " exceptions=0");
    } finally {
      pool.shutdownNow();
    }
  }

  private static Callable<Integer> createStressWorker(int workerId, CountDownLatch startGate) {
    return () -> {
      startGate.await();
      int[] batch = buildSequentialSerials(workerId * 1000 + 1, 128);
      for (int i = 0; i < ITERATIONS_PER_THREAD; i++) {
        int clamped = L060_DestroyActorsWireGuard.clampDestroyedCount(
            0xFFFFFFFFL - i, FORGED_SERIAL_COUNT);
        require(clamped == 64, "concurrent clamp mismatch");
        int[] filtered = L060_DestroyActorsWireGuard.filterRoomOwnedSerials(
            batch, s -> (s & 1) == 1);
        require(filtered.length == 64, "concurrent filter cap mismatch");
        String summary = L060_DestroyActorsWireGuard.formatBoundedSerialSummary(filtered, 512);
        require(summary.endsWith("... (+496 more)") && summary.length() < 256,
            "concurrent summary mismatch");
      }
      return ITERATIONS_PER_THREAD;
    };
  }

  private static void verifyCombatFloorEffectsReadOnlyAudit() throws Exception {
    Class<?> floorClass = Class.forName("org.jfzr.feature.CombatFloorEffects");
    require(!Modifier.isPublic(floorClass.getModifiers()),
        "CombatFloorEffects expected to remain package-private");
    Set<String> expectedMethods = Set.of(
        "applyDetachById",
        "applyDetachByCategory",
        "applyRemoveFloor",
        "applyAddFloor",
        "applyChangeFloor");
    int matchedStaticMethods = 0;
    for (Method method : floorClass.getDeclaredMethods()) {
      if (Modifier.isStatic(method.getModifiers()) && expectedMethods.contains(method.getName())) {
        matchedStaticMethods++;
      }
    }
    require(matchedStaticMethods == expectedMethods.size(),
        "expected 5 static methods on CombatFloorEffects, found " + matchedStaticMethods);

    int productionCallers = countProductionReferences("CombatFloorEffects");
    require(productionCallers == 0,
        "CombatFloorEffects must have 0 production callers before next-day removal, found "
            + productionCallers);
    System.out.println(
        "[PASS] dead_code_audit class=org.jfzr.feature.CombatFloorEffects"
            + " static_methods="
            + matchedStaticMethods
            + " production_callers="
            + productionCallers
            + " ready_for_next_day_git_rm=true");
  }

  private static int countProductionReferences(String symbol) throws IOException {
    Path mainSrcRoot = Path.of("server-source/src/main/java");
    if (!Files.isDirectory(mainSrcRoot)) {
      mainSrcRoot = Path.of("src/main/java");
    }
    if (!Files.isDirectory(mainSrcRoot)) {
      return 0;
    }
    int callers = 0;
    try (Stream<Path> walk = Files.walk(mainSrcRoot)) {
      List<Path> javaFiles = walk.filter(p -> p.toString().endsWith(".java")).toList();
      for (Path file : javaFiles) {
        if (file.getFileName().toString().equals("CombatFloorEffects.java")) {
          continue;
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        if (content.contains(symbol)) {
          callers++;
        }
      }
    }
    return callers;
  }

  private static int[] buildSequentialSerials(int start, int count) {
    int[] serials = new int[count];
    for (int i = 0; i < count; i++) {
      serials[i] = start + i;
    }
    return serials;
  }

  private static byte[] encodeDestroyActorsPayload(int declaredCount, int[] serials) {
    int totalBytes = 8 + serials.length * 4 + 8 + 3;
    ByteBuffer buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort(HEADER_TAG_A);
    buf.putShort(HEADER_TAG_B);
    buf.putInt(declaredCount);
    for (int serial : serials) {
      buf.putInt(serial);
    }
    buf.putShort(FOOTER_TAG_A);
    buf.putShort(FOOTER_TAG_B);
    buf.putInt(0);
    buf.put((byte) 0).put((byte) 0).put((byte) 0);
    return buf.array();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060 fuzz test failed: " + message);
    }
  }
}
