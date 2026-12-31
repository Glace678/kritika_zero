/* 【模块职责】单 JVM 串联全部 4 套 L124 历史库兼容契约测试并硬性卡控 20 秒总耗时。
 * 【上游入口与下游输出】由 l124_run_compat_matrix.py 或命令行 main 调用；输出逐套件清单、耗时统计与 L124_UNIFIED_SUITE_OK 门禁信号。
 * 【线程模型与不变量】单线程顺序执行 4 套隔离临时库测试；任一子套件失败或总耗时超预算立即抛错，绝不吞错或误报成功。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅作零冲突聚合入口，不改存量测试；通过 python3 server-source/tools/l124_run_compat_matrix.py 验证。
 */
package org.jfzr.contract;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class L124UnifiedCompatSuiteTest {
  private static final long DEFAULT_BUDGET_MS = 20_000L;
  private static final String BUDGET_PROP = "l124.budgetMs";
  private static final String DEFAULT_PKG_CLASS = "L124LegacySchemaCompatMatrixTest";

  private record Config(String resourceRoot, long budgetMs) {}

  private record SuiteSpec(
      String id,
      String className,
      int fixtureCount,
      String scope,
      ThrowingRunnable action) {}

  private record SuiteResult(
      String id,
      String className,
      int fixtureCount,
      String scope,
      String status,
      long elapsedMs) {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private L124UnifiedCompatSuiteTest() {}

  public static void main(String[] args) throws Exception {
    Config config = parseArgs(args);
    if (config.budgetMs() <= 0L) {
      throw new IllegalArgumentException("budgetMs must be positive, got: " + config.budgetMs());
    }
    List<SuiteSpec> suites = buildSuites(config.resourceRoot());
    List<SuiteResult> results = new ArrayList<>(suites.size());
    long totalStartNs = System.nanoTime();

    for (SuiteSpec suite : suites) {
      results.add(runSuite(suite));
      long runningElapsedMs = elapsedMsSince(totalStartNs);
      if (runningElapsedMs > config.budgetMs()) {
        throw new AssertionError(
            "L124 unified suite exceeded budget after "
                + suite.id()
                + ": "
                + runningElapsedMs
                + "ms > "
                + config.budgetMs()
                + "ms");
      }
    }

    long totalElapsedMs = elapsedMsSince(totalStartNs);
    if (totalElapsedMs > config.budgetMs()) {
      throw new AssertionError(
          "L124 unified suite exceeded budget: "
              + totalElapsedMs
              + "ms > "
              + config.budgetMs()
              + "ms");
    }
    printSummary(results, totalElapsedMs, config.budgetMs());
  }

  private static Config parseArgs(String[] args) {
    String resourceRoot = null;
    long budgetMs = readDefaultBudgetMs();
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      if ("--resource-root".equals(arg) && i + 1 < args.length) {
        resourceRoot = args[++i];
      } else if ("--budget-ms".equals(arg) && i + 1 < args.length) {
        budgetMs = Long.parseLong(args[++i]);
      } else if (!arg.startsWith("--") && resourceRoot == null) {
        resourceRoot = arg;
      } else {
        throw new IllegalArgumentException("Unsupported argument: " + arg);
      }
    }
    return new Config(resourceRoot, budgetMs);
  }

  private static long readDefaultBudgetMs() {
    String raw = System.getProperty(BUDGET_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_BUDGET_MS;
    }
    return Long.parseLong(raw.trim());
  }

  private static List<SuiteSpec> buildSuites(String resourceRoot) {
    String[] pr1533Args =
        resourceRoot == null || resourceRoot.isBlank()
            ? new String[0]
            : new String[] {resourceRoot};
    return List.of(
        new SuiteSpec(
            "pr1533_10_era_matrix",
            L124LegacySchemaCompatMatrixTest_PR1533.class.getName(),
            10,
            "v01-v10 10-era full compatibility matrix",
            () -> L124LegacySchemaCompatMatrixTest_PR1533.main(pr1533Args)),
        new SuiteSpec(
            "contract_v02_durability_diag",
            L124LegacySchemaCompatMatrixTest.class.getName(),
            1,
            "v02 missing EquipInfo_MaxDurability diagnostic",
            () -> L124LegacySchemaCompatMatrixTest.main(new String[0])),
        new SuiteSpec(
            "pr1528_bag_slots_index_drift",
            L124LegacySchemaCompatMatrixTest_PR1528.class.getName(),
            2,
            "v02/v10 idx_inventory_bag_slots index drift comparison",
            () -> L124LegacySchemaCompatMatrixTest_PR1528.main(new String[0])),
        new SuiteSpec(
            "default_pkg_trigger_probes",
            DEFAULT_PKG_CLASS,
            2,
            "v01/v03 and trigger prerequisite missing-table probes",
            L124UnifiedCompatSuiteTest::invokeDefaultPackageSuite));
  }

  private static SuiteResult runSuite(SuiteSpec suite) throws Exception {
    System.out.printf(
        Locale.ROOT,
        "[L124-SUITE] START id=%s class=%s fixtures=%d scope=%s%n",
        suite.id(),
        suite.className(),
        suite.fixtureCount(),
        suite.scope());
    long startNs = System.nanoTime();
    try {
      suite.action().run();
      long elapsedMs = elapsedMsSince(startNs);
      System.out.printf(
          Locale.ROOT,
          "[L124-SUITE] RESULT id=%s class=%s status=PASS fixtures=%d elapsed_ms=%d%n",
          suite.id(),
          suite.className(),
          suite.fixtureCount(),
          elapsedMs);
      return new SuiteResult(
          suite.id(), suite.className(), suite.fixtureCount(), suite.scope(), "PASS", elapsedMs);
    } catch (Throwable failure) {
      long elapsedMs = elapsedMsSince(startNs);
      System.out.printf(
          Locale.ROOT,
          "[L124-SUITE] RESULT id=%s class=%s status=FAIL fixtures=%d elapsed_ms=%d error=%s%n",
          suite.id(),
          suite.className(),
          suite.fixtureCount(),
          elapsedMs,
          failure.getClass().getSimpleName() + ": " + failure.getMessage());
      rethrow(failure);
      throw new AssertionError("Unreachable", failure);
    }
  }

  private static void invokeDefaultPackageSuite() throws Exception {
    Class<?> defaultPkgClass = Class.forName(DEFAULT_PKG_CLASS);
    Method mainMethod = defaultPkgClass.getMethod("main", String[].class);
    try {
      mainMethod.invoke(null, (Object) new String[0]);
    } catch (InvocationTargetException wrapped) {
      rethrow(wrapped.getCause());
    }
  }

  private static void rethrow(Throwable cause) throws Exception {
    if (cause instanceof Error error) {
      throw error;
    }
    if (cause instanceof Exception exception) {
      throw exception;
    }
    throw new AssertionError(cause);
  }

  private static long elapsedMsSince(long startNs) {
    return (System.nanoTime() - startNs) / 1_000_000L;
  }

  private static void printSummary(List<SuiteResult> results, long totalElapsedMs, long budgetMs) {
    int totalFixtures = 0;
    System.out.println("=== L124 Unified Compatibility Suite Manifest ===");
    for (SuiteResult item : results) {
      totalFixtures += item.fixtureCount();
      System.out.printf(
          Locale.ROOT,
          "  - [%s] %s (%s) | fixtures=%d | elapsed_ms=%d | %s%n",
          item.status(),
          item.id(),
          item.className(),
          item.fixtureCount(),
          item.elapsedMs(),
          item.scope());
    }
    System.out.printf(
        Locale.ROOT,
        "L124_UNIFIED_SUITE_OK: suites=%d fixtures=%d total_elapsed_ms=%d budget_ms=%d%n",
        results.size(),
        totalFixtures,
        totalElapsedMs,
        budgetMs);
  }
}
