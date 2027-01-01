// 【模块职责】提供 L123 R4 对齐版契约测试的统一 Java 21 运行入口，串行调度 5 大契约模块并汇总耗时。
// 【上游入口与下游输出】依次调用资产不变量、冷重启隔离、R4 拍卖边界、R4 转职洗点与 R4 团本链路测试，输出逐项结果与总汇总。
// 【线程模型与不变量】严格串行执行，任一子套件失败立即汇总并抛出异常使进程非零退出；支持仓库根目录与 server-source 双工作目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或替换 L123 契约模块后更新 SUITES 列表，并在仓库根目录与 server-source 各连跑 3 次校验。
package org.jfzr.contract;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class L123R4AlignedContractSuite {
  @FunctionalInterface
  private interface SuiteAction {
    void run() throws Exception;
  }

  private record SuiteEntry(String name, SuiteAction action) {}
  private record SuiteResult(String name, long elapsedMs) {}

  private static final List<SuiteEntry> SUITES = List.of(
      new SuiteEntry("L123AssetInvariantContractTest",
          () -> L123AssetInvariantContractTest.main(new String[0])),
      new SuiteEntry("L123ColdRestartIsolationContractTest",
          () -> L123ColdRestartIsolationContractTest.main(new String[0])),
      new SuiteEntry("L123R4AuctionBoundaryContractTest",
          () -> L123R4AuctionBoundaryContractTest.main(new String[0])),
      new SuiteEntry("L123R4PromotionSkillContractTest",
          () -> L123R4PromotionSkillContractTest.main(new String[0])),
      new SuiteEntry("L123R4RaidWireContractTest",
          () -> L123R4RaidWireContractTest.main(new String[0])));

  private L123R4AlignedContractSuite() {}

  public static void main(String[] args) throws Exception {
    long totalStartNs = System.nanoTime();
    Path cwd = Path.of("").toAbsolutePath().normalize();
    Path resolvedResourceRoot = L123ResourceRootResolver.resolve();
    System.out.printf(
        "[L123-R4-Suite] START suites=%d cwd=%s resourceRoot=%s%n",
        SUITES.size(), cwd, resolvedResourceRoot);

    List<SuiteResult> passed = new ArrayList<>(SUITES.size());
    for (SuiteEntry entry : SUITES) {
      passed.add(runSuite(entry));
    }

    long totalElapsedMs = (System.nanoTime() - totalStartNs) / 1_000_000L;
    printSummary(passed, totalElapsedMs);
  }

  private static SuiteResult runSuite(SuiteEntry entry) throws Exception {
    long startNs = System.nanoTime();
    try {
      entry.action().run();
      long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
      System.out.printf("[L123-R4-Suite] PASS %-40s elapsedMs=%d%n", entry.name(), elapsedMs);
      return new SuiteResult(entry.name(), elapsedMs);
    } catch (Throwable failure) {
      long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
      System.err.printf(
          "[L123-R4-Suite] FAIL %-40s elapsedMs=%d reason=%s%n",
          entry.name(), elapsedMs, failure.getMessage());
      if (failure instanceof Exception ex) {
        throw ex;
      }
      if (failure instanceof Error err) {
        throw err;
      }
      throw new RuntimeException(failure);
    }
  }

  private static void printSummary(List<SuiteResult> passed, long totalElapsedMs) {
    StringBuilder breakdown = new StringBuilder();
    for (int i = 0; i < passed.size(); i++) {
      SuiteResult r = passed.get(i);
      if (i > 0) {
        breakdown.append(", ");
      }
      breakdown.append(r.name()).append('=').append(r.elapsedMs()).append("ms");
    }
    System.out.printf(
        "PASS L123R4AlignedContractSuite passed=%d/%d violations=0 totalElapsedMs=%d (%s)%n",
        passed.size(), SUITES.size(), totalElapsedMs, breakdown);
  }
}
