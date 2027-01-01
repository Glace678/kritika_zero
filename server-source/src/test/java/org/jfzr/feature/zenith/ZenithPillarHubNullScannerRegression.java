/* 【模块职责】验证 ZenithPillarHub.resolveExplorationCatalog 在扫描器返回 null 时转入 FAILED 态而不触发 NPE。
 * 【上游入口与下游输出】独立 main() 回归测试，仅读写临时隔离目录并回收活跃中枢槽位，退出码 0 表示通过。
 * 【线程模型与不变量】覆盖单线程解析、活跃槽位快照、一次性失败缓存与并发 detachIfActive 不覆写错误态。
 * 【验证入口】编译后运行 org.jfzr.feature.zenith.ZenithPillarHubNullScannerRegression。
 */

package org.jfzr.feature.zenith;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ZenithPillarHubNullScannerRegression {
  private static final String EXPECTED_ERROR = "exploration catalog scanner returned null";

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("zenith_hub_null_scanner_reg_");
    try {
      verifyNullScannerTransitionsToFailedAndCaches(tempDir);
      verifyActiveStatusRowsSafeOnNullScanner(tempDir);
      verifyDetachDuringNullScanDoesNotRecordFailure(tempDir);
      System.out.println("ZENITH_PILLAR_HUB_NULL_SCANNER_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyNullScannerTransitionsToFailedAndCaches(Path dir) throws Exception {
    Path root = Files.createDirectories(dir.resolve("null_scan_failed"));
    ZenithPillarHub hub = ZenithPillarHub.createUnstarted(root);
    AtomicInteger calls = new AtomicInteger();

    ExplorationEffectCatalogService first = hub.resolveExplorationCatalog(() -> {
      calls.incrementAndGet();
      return null;
    });
    check(first == null, "扫描器返回 null 时 resolveExplorationCatalog 必须返回 null");
    check(calls.get() == 1, "首次解析应仅调用扫描器一次，实际=" + calls.get());

    List<Map<String, Object>> rows = hub.pillarStatusRows();
    check(rows.size() == 23, "pillarStatusRows 应返回 23 行，实际=" + rows.size());
    assertFailedPillarTwo(rows);

    ExplorationEffectCatalogService second = hub.resolveExplorationCatalog(() -> {
      calls.incrementAndGet();
      return ExplorationEffectCatalogService.scan(root);
    });
    check(second == null, "转入 FAILED 后再次调用应短路返回 null");
    check(calls.get() == 1, "转入 FAILED 后不应重复调用扫描器，实际=" + calls.get());
    assertFailedPillarTwo(hub.pillarStatusRows());
  }

  private static void verifyActiveStatusRowsSafeOnNullScanner(Path dir) throws Exception {
    Path root = Files.createDirectories(dir.resolve("active_slot_null_scan"));
    ZenithPillarHub hub = ZenithPillarHub.createUnstarted(root);
    AtomicReference<ZenithPillarHub> activeSlot = activeHubSlot();
    ZenithPillarHub previous = activeSlot.getAndSet(hub);
    try {
      check(hub.resolveExplorationCatalog(() -> null) == null, "活跃中枢空扫描应返回 null");
      List<Map<String, Object>> activeRows = ZenithPillarHub.activeStatusRows();
      check(activeRows.size() == 23, "activeStatusRows 应返回 23 行，实际=" + activeRows.size());
      assertFailedPillarTwo(activeRows);
    } finally {
      hub.detachIfActive();
      if (previous != null) {
        activeSlot.compareAndSet(null, previous);
      }
    }
  }

  private static void verifyDetachDuringNullScanDoesNotRecordFailure(Path dir) throws Exception {
    Path root = Files.createDirectories(dir.resolve("detach_during_null_scan"));
    ZenithPillarHub hub = ZenithPillarHub.createUnstarted(root);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicReference<ExplorationEffectCatalogService> result = new AtomicReference<>();
    AtomicReference<Throwable> unexpected = new AtomicReference<>();

    Thread worker = new Thread(() -> {
      try {
        result.set(hub.resolveExplorationCatalog(() -> {
          entered.countDown();
          release.await();
          return null;
        }));
      } catch (Throwable t) {
        unexpected.set(t);
      }
    }, "zenith-null-scanner-detach");
    worker.start();

    check(entered.await(5, TimeUnit.SECONDS), "扫描线程未按时进入 scanner.call()");
    hub.detachIfActive();
    release.countDown();
    worker.join(5_000L);

    check(!worker.isAlive(), "扫描线程应在 detachIfActive 后及时结束");
    check(unexpected.get() == null, "并发卸载期间不应抛出异常: " + unexpected.get());
    check(result.get() == null, "并发卸载期间返回 null 时应返回 null");

    Map<String, Object> p2 = findPillar(hub.pillarStatusRows(), "II");
    check("DETACHED".equals(p2.get("status")), "已卸载实例圣柱 II 状态应为 DETACHED，实际=" + p2.get("status"));
    check("detached".equals(p2.get("detail")), "已卸载实例圣柱 II 明细应为 detached，实际=" + p2.get("detail"));
    check(readExplorationError(hub) == null, "已卸载实例不应覆写 explorationError");
  }

  private static void assertFailedPillarTwo(List<Map<String, Object>> rows) {
    Map<String, Object> p2 = findPillar(rows, "II");
    check("FAILED".equals(p2.get("status")), "圣柱 II 状态应为 FAILED，实际=" + p2.get("status"));
    String detail = String.valueOf(p2.get("detail"));
    check(("scan_failed: " + EXPECTED_ERROR).equals(detail),
        "圣柱 II 明细应包含空扫描错误摘要，实际=" + detail);
  }

  @SuppressWarnings("unchecked")
  private static AtomicReference<ZenithPillarHub> activeHubSlot() throws Exception {
    Field field = ZenithPillarHub.class.getDeclaredField("ACTIVE_HUB");
    field.setAccessible(true);
    return (AtomicReference<ZenithPillarHub>) field.get(null);
  }

  private static String readExplorationError(ZenithPillarHub hub) throws Exception {
    Field field = ZenithPillarHub.class.getDeclaredField("explorationError");
    field.setAccessible(true);
    return (String) field.get(hub);
  }

  private static Map<String, Object> findPillar(List<Map<String, Object>> rows, String pillarId) {
    for (Map<String, Object> row : rows) {
      if (pillarId.equals(row.get("pillar"))) {
        return row;
      }
    }
    throw new AssertionError("未找到圣柱状态行: " + pillarId);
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
