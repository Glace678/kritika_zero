/* 【模块职责】验证 ZenithPillarHub 空根参数拒绝、重复创建自动卸载、并发卸载竞态、Error 隔离与原生核纯 Java 降级状态机。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时隔离目录，调用 ZenithPillarHub 公开生命周期与熔断接口。
 * 【线程模型与不变量】每个子用例隔离创建并卸载 ZenithPillarHub 实例，结束时必清空全局活跃槽位并清理临时目录。
 * 【验证入口】编译 server-source 后运行 java -cp ... org.jfzr.zenith.L036ZenithHubResilienceTest。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.feature.zenith.ExplorationEffectCatalogService;
import org.jfzr.feature.zenith.ZenithPillarHub;
import org.jfzr.feature.zenith.ZenithPillarHub.NativeKernelMode;
import org.jfzr.feature.zenith.ZenithPillarHub.NativeKernelSnapshot;
import org.jfzr.feature.zenith.ZenithPillarHub.NativePhysicsKernelGuard;

public final class L036ZenithHubResilienceTest {
  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l036_zenith_hub_resilience_");
    try {
      verifyNullResourceRootRejected();
      verifyRepeatedCreateAutoDetachesPrevious(tempDir);
      verifyIdempotentDetachAndDetachedStatusRows(tempDir);
      verifyConcurrentDetachPreventsActiveWriteback(tempDir);
      verifyLinkageErrorIsolatedAndVirtualMachineErrorPropagated(tempDir);
      verifyPillar21LoadErrorSummaryRetained(tempDir);
      verifyNativePhysicsKernelGuardFallbackAndCircuitBreaker(tempDir);
      System.out.println("L036_ZENITH_HUB_RESILIENCE_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyNullResourceRootRejected() {
    boolean threwIllegalArg = false;
    try {
      ZenithPillarHub.create(null);
    } catch (IllegalArgumentException e) {
      threwIllegalArg = e.getMessage() != null && e.getMessage().contains("resourceRoot");
    }
    check(threwIllegalArg, "ZenithPillarHub.create(null) must throw IllegalArgumentException");
  }

  private static void verifyRepeatedCreateAutoDetachesPrevious(Path dir) throws Exception {
    Path root1 = Files.createDirectories(dir.resolve("replace_1"));
    Path root2 = Files.createDirectories(dir.resolve("replace_2"));
    ZenithPillarHub hub1 = ZenithPillarHub.create(root1);
    check(!hub1.isDetached(), "hub1 should start attached");
    ZenithPillarHub hub2 = ZenithPillarHub.create(root2);
    try {
      check(hub1.isDetached(), "create(root2) must automatically detach previous hub1");
      check(!hub2.isDetached(), "hub2 must remain attached as active hub");
      List<Map<String, Object>> activeRows = ZenithPillarHub.activeStatusRows();
      check(activeRows.size() == 23, "Active slot must still serve hub2 rows");
      check("ACTIVE".equals(findPillar(activeRows, "I").get("status")),
          "Active hub2 Pillar I must remain ACTIVE");
      check("DETACHED".equals(findPillar(hub1.pillarStatusRows(), "I").get("status")),
          "Replaced hub1 Pillar I must report DETACHED");
    } finally {
      hub2.detachIfActive();
    }
    check(ZenithPillarHub.activeStatusRows().isEmpty(),
        "Active slot must be empty after hub2 detaches");
  }

  private static void verifyIdempotentDetachAndDetachedStatusRows(Path dir) throws Exception {
    Path root = Files.createDirectories(dir.resolve("idempotent_detach"));
    ZenithPillarHub hub = ZenithPillarHub.create(root);
    check(hub.nativePhysicsGuard().verifyNativeAbi(1, 1),
        "ABI match must activate NATIVE_ACTIVE before detach");
    hub.detachIfActive();
    hub.detachIfActive();
    hub.detachIfActive();
    check(hub.isDetached(), "Hub must remain detached after repeated detachIfActive calls");
    check(hub.explorationCatalog() == null, "Detached hub explorationCatalog() must return null");
    List<Map<String, Object>> rows = hub.pillarStatusRows();
    check(rows.size() == 23, "Detached hub must still return 23 status rows");
    check("DETACHED".equals(findPillar(rows, "I").get("status")),
        "Detached Pillar I must report DETACHED");
    check("DETACHED".equals(findPillar(rows, "II").get("status")),
        "Detached Pillar II must report DETACHED");
    Map<String, Object> p4 = findPillar(rows, "IV");
    Map<String, Object> p5 = findPillar(rows, "V");
    check("DETACHED".equals(p4.get("status")),
        "Detached Pillar IV must report DETACHED");
    check("DETACHED".equals(p5.get("status")),
        "Detached Pillar V must report DETACHED");
    check(String.valueOf(p4.get("detail")).contains("detached"),
        "Detached Pillar IV detail must note detached context");
    check(String.valueOf(p5.get("detail")).contains("detached"),
        "Detached Pillar V detail must note detached context");
    check("DETACHED".equals(findPillar(rows, "XXI").get("status")),
        "Detached Pillar XXI must report DETACHED");
  }

  private static void verifyConcurrentDetachPreventsActiveWriteback(Path dir) throws Exception {
    Path root = Files.createDirectories(dir.resolve("concurrent_detach"));
    ZenithPillarHub hub = ZenithPillarHub.createUnstarted(root);
    CountDownLatch scanEntered = new CountDownLatch(1);
    CountDownLatch allowScanFinish = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<ExplorationEffectCatalogService> future = pool.submit(() ->
          hub.resolveExplorationCatalog(() -> {
            scanEntered.countDown();
            allowScanFinish.await(5, TimeUnit.SECONDS);
            return ExplorationEffectCatalogService.scan(root);
          }));
      check(scanEntered.await(5, TimeUnit.SECONDS), "Scanner must enter before detach");
      hub.detachIfActive();
      allowScanFinish.countDown();
      ExplorationEffectCatalogService result = future.get(5, TimeUnit.SECONDS);
      check(result == null, "Scan completing after concurrent detachIfActive must return null");
      check("DETACHED".equals(findPillar(hub.pillarStatusRows(), "II").get("status")),
          "Pillar II must report DETACHED and never ACTIVE after concurrent detach");
    } finally {
      allowScanFinish.countDown();
      hub.detachIfActive();
      pool.shutdownNow();
    }
  }

  private static void verifyLinkageErrorIsolatedAndVirtualMachineErrorPropagated(Path dir)
      throws Exception {
    Path linkRoot = Files.createDirectories(dir.resolve("linkage_err"));
    ZenithPillarHub linkHub = ZenithPillarHub.createUnstarted(linkRoot);
    try {
      ExplorationEffectCatalogService res = linkHub.resolveExplorationCatalog(() -> {
        throw new UnsatisfiedLinkError("missing_native_symbol");
      });
      check(res == null, "LinkageError must return null instead of crashing");
      Map<String, Object> p2 = findPillar(linkHub.pillarStatusRows(), "II");
      check("FAILED".equals(p2.get("status")),
          "Pillar II must report FAILED on LinkageError, got " + p2.get("status"));
      check(String.valueOf(p2.get("detail")).contains("missing_native_symbol"),
          "Pillar II detail must retain LinkageError summary, got " + p2.get("detail"));
    } finally {
      linkHub.detachIfActive();
    }

    Path oomRoot = Files.createDirectories(dir.resolve("oom_err"));
    ZenithPillarHub oomHub = ZenithPillarHub.createUnstarted(oomRoot);
    boolean oomPropagated = false;
    try {
      oomHub.resolveExplorationCatalog(() -> {
        throw new OutOfMemoryError("simulated_oom");
      });
    } catch (OutOfMemoryError expected) {
      oomPropagated = "simulated_oom".equals(expected.getMessage());
    } finally {
      oomHub.detachIfActive();
    }
    check(oomPropagated, "VirtualMachineError (OutOfMemoryError) must not be swallowed");
  }

  private static void verifyPillar21LoadErrorSummaryRetained(Path dir) throws Exception {
    Path badRoot = Files.createDirectories(dir.resolve("bad_p21"));
    Path dbDir = Files.createDirectories(badRoot.resolve("Common/Database"));
    Files.writeString(dbDir.resolve("ReturneeInfo.xml"), "<broken-xml");
    ZenithPillarHub hub = ZenithPillarHub.createUnstarted(badRoot);
    try {
      check(hub.returneeWishlist() == null, "Malformed ReturneeInfo.xml must degrade cleanly");
      check(hub.pillar21LoadErrors().containsKey("returnee"),
          "Pillar XXI load error summary must record returnee failure");
      Map<String, Object> p21 = findPillar(hub.pillarStatusRows(), "XXI");
      check("DEGRADED".equals(p21.get("status")), "Pillar XXI must report DEGRADED");
      check(String.valueOf(p21.get("detail")).contains("errors="),
          "Pillar XXI detail must expose retained load errors");
    } finally {
      hub.detachIfActive();
    }
  }

  private static void verifyNativePhysicsKernelGuardFallbackAndCircuitBreaker(Path dir)
      throws Exception {
    Path root = Files.createDirectories(dir.resolve("native_guard"));
    ZenithPillarHub hub = ZenithPillarHub.createUnstarted(root);
    try {
      NativePhysicsKernelGuard guard = hub.nativePhysicsGuard();
      NativeKernelSnapshot initial = guard.snapshot();
      check(initial.mode() == NativeKernelMode.JAVA_AUTHORITATIVE_FALLBACK,
          "Default native kernel mode must be JAVA_AUTHORITATIVE_FALLBACK");
      check(initial.isJavaFallback(), "Default mode must route to Java authoritative fallback");
      check(initial.authoritativePath().contains("org.jfzr.physics.geometry")
          && initial.authoritativePath().contains("org.jfzr.physics.fluid"),
          "Fallback path must reference org.jfzr.physics.geometry and org.jfzr.physics.fluid");

      check("JAVA_AUTHORITATIVE_FALLBACK".equals(findPillar(hub.pillarStatusRows(), "IV").get("status")),
          "Pillar IV must reflect JAVA_AUTHORITATIVE_FALLBACK");
      check("JAVA_AUTHORITATIVE_FALLBACK".equals(findPillar(hub.pillarStatusRows(), "V").get("status")),
          "Pillar V must reflect JAVA_AUTHORITATIVE_FALLBACK");

      check(guard.verifyNativeAbi(1, 1), "Matching ABI version must activate NATIVE_ACTIVE");
      check(guard.snapshot().mode() == NativeKernelMode.NATIVE_ACTIVE,
          "Mode must transition to NATIVE_ACTIVE on ABI match");
      check(!guard.verifyNativeAbi(1, 2), "Mismatched ABI must trip circuit breaker");
      check(guard.snapshot().mode() == NativeKernelMode.CIRCUIT_OPEN_FALLBACK,
          "ABI mismatch must transition to CIRCUIT_OPEN_FALLBACK");
      check(guard.snapshot().tripCount() == 1, "ABI mismatch must increment tripCount to 1");

      guard.recordNativeLinkageError(new UnsatisfiedLinkError("kritika_phys_next.dll"));
      check(guard.snapshot().tripCount() == 2, "LinkageError must increment tripCount to 2");
      verifyConcurrentNativeTrips(guard, 8);
      check(guard.snapshot().tripCount() == 10,
          "Concurrent failures must atomically increment tripCount to 10");
      Map<String, Object> p5Tripped = findPillar(hub.pillarStatusRows(), "V");
      check("CIRCUIT_OPEN_FALLBACK".equals(p5Tripped.get("status")),
          "Pillar V must reflect CIRCUIT_OPEN_FALLBACK");
      check(String.valueOf(p5Tripped.get("detail")).contains("trips=10"),
          "Pillar V detail must reflect trips=10");
      verifyNonPositiveAbiGuard(guard);
    } finally {
      hub.detachIfActive();
    }
  }

  private static void verifyNonPositiveAbiGuard(NativePhysicsKernelGuard guard) {
    int prevExpected = guard.snapshot().expectedAbiVersion();
    int prevTrips = guard.snapshot().tripCount();
    check(prevExpected > 0, "Prior expectedAbiVersion must be positive");
    int[][] invalidPairs = {{-5, -5}, {0, 0}, {-1, 1}};
    for (int i = 0; i < invalidPairs.length; i++) {
      int exp = invalidPairs[i][0];
      int act = invalidPairs[i][1];
      check(!guard.verifyNativeAbi(exp, act),
          "Non-positive expected ABI must fail verification: (" + exp + "," + act + ")");
      NativeKernelSnapshot snap = guard.snapshot();
      check(snap.mode() == NativeKernelMode.CIRCUIT_OPEN_FALLBACK,
          "Non-positive ABI must trip CIRCUIT_OPEN_FALLBACK");
      check(snap.expectedAbiVersion() > 0 && snap.expectedAbiVersion() == prevExpected,
          "expectedAbiVersion must remain positive and retain previous value");
      check(snap.tripCount() == prevTrips + i + 1,
          "Non-positive ABI must increment tripCount");
      check(snap.fallbackReason().contains("expected=" + exp + ",actual=" + act),
          "fallbackReason must record raw illegal inputs");
    }
  }

  private static void verifyConcurrentNativeTrips(NativePhysicsKernelGuard guard, int count)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Future<?>> tasks = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        final int idx = i;
        tasks.add(pool.submit(() -> guard.recordNativeFailure("concurrent_fault_" + idx)));
      }
      for (Future<?> task : tasks) {
        task.get(5, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static Map<String, Object> findPillar(List<Map<String, Object>> rows, String pillarId) {
    for (Map<String, Object> row : rows) {
      if (pillarId.equals(row.get("pillar"))) {
        return row;
      }
    }
    throw new AssertionError("Pillar row not found: " + pillarId);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
