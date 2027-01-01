// 【模块职责】离线平衡与审计 CLI 无符号链接与有界文件读写安全门禁回归测试。
// 【上游入口与下游输出】独立 CLI 测试入口，覆盖 BalanceSafeFiles、CareerInputs、EconomyWorkbench 与 WorldBalanceAudit。
// 【线程模型与不变量】单线程顺序执行，所有临时目录与符号链接均在 /tmp 临时沙箱中创建并在 finally 中彻底清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整离线 CLI 文件上限或路径校验逻辑后需重跑 build.py 与本测试。

package org.jfzr.hardening;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.jfzr.balance.BalanceSafeFiles;
import org.jfzr.balance.WorldBalanceAudit;
import org.jfzr.balance.equilibrium.CareerInputs;
import org.jfzr.balance.equilibrium.EconomyWorkbench;

public final class BalanceCliSafeIoRegression {
  private static final String ROUTE_HEADER =
      "level\tachieved\tstage\tstageLevel\txp\tlow\thigh\tprobability\tdraws\tbonus\tstones\tseconds";
  private static final String GEAR_HEADER =
      "itemLevel\ttarget\tgrade\titem\tsamples\tsalvageGold\trepairFixtureGold\tsalvageStones";
  private static final String VALID_CONFIG =
      "singleplayer.rebalance.loot.pity-limit=12\n"
          + "singleplayer.rebalance.loot.smart-percent=75\n";

  private static int assertions;

  private BalanceCliSafeIoRegression() {}

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("balance-cli-safe-io-");
    try {
      Path validCatalog = createValidCatalog(tempRoot.resolve("valid-catalog"));
      Path validConfig = tempRoot.resolve("valid.properties");
      Files.writeString(validConfig, VALID_CONFIG, StandardCharsets.UTF_8);

      testSymlinkInputsRejected(tempRoot, validCatalog, validConfig);
      testSymlinkOutputRejected(tempRoot, validCatalog, validConfig);
      testNonRegularFilesRejected(tempRoot, validCatalog, validConfig);
      testOversizedFilesAndLineLimitsRejected(tempRoot, validCatalog);
      testValidRegularWorkflowProducesDeterministicReports(tempRoot, validCatalog, validConfig);

      System.out.println("PASS BalanceCliSafeIoRegression assertions=" + assertions);
    } finally {
      deleteRecursively(tempRoot);
    }
  }

  private static void testSymlinkInputsRejected(
      Path tempRoot, Path validCatalog, Path validConfig) throws Exception {
    Path linkCatalog = tempRoot.resolve("catalog-link");
    Files.createSymbolicLink(linkCatalog, validCatalog);
    requireThrows(
        IOException.class,
        () -> CareerInputs.read(linkCatalog),
        "CareerInputs.read 必须拒绝符号链接 catalog 目录");
    requireThrows(
        IOException.class,
        () -> runWorkbench(linkCatalog, validConfig, tempRoot.resolve("out-link-catalog")),
        "EconomyWorkbench.main 必须拒绝符号链接 catalog 目录");

    Path routeLinkDir = Files.createDirectory(tempRoot.resolve("route-link-dir"));
    Files.createSymbolicLink(routeLinkDir.resolve("route.tsv"), validCatalog.resolve("route.tsv"));
    Files.copy(validCatalog.resolve("gear.tsv"), routeLinkDir.resolve("gear.tsv"));
    requireThrows(
        IOException.class,
        () -> CareerInputs.read(routeLinkDir),
        "CareerInputs.read 必须拒绝符号链接 route.tsv");

    Path gearLinkDir = Files.createDirectory(tempRoot.resolve("gear-link-dir"));
    Files.copy(validCatalog.resolve("route.tsv"), gearLinkDir.resolve("route.tsv"));
    Files.createSymbolicLink(gearLinkDir.resolve("gear.tsv"), validCatalog.resolve("gear.tsv"));
    requireThrows(
        IOException.class,
        () -> CareerInputs.read(gearLinkDir),
        "CareerInputs.read 必须拒绝符号链接 gear.tsv");

    Path configLink = tempRoot.resolve("config-link.properties");
    Files.createSymbolicLink(configLink, validConfig);
    requireThrows(
        IOException.class,
        () -> runWorkbench(validCatalog, configLink, tempRoot.resolve("out-link-config")),
        "EconomyWorkbench.main 必须拒绝符号链接 config.properties");
    requireThrows(
        IOException.class,
        () -> WorldBalanceAudit.main(new String[] {"unused.db", configLink.toString()}),
        "WorldBalanceAudit.main 必须拒绝符号链接 config.properties");
  }

  private static void testSymlinkOutputRejected(
      Path tempRoot, Path validCatalog, Path validConfig) throws Exception {
    Path externalTarget = Files.createDirectory(tempRoot.resolve("external-target"));
    Path outputLink = tempRoot.resolve("output-link");
    Files.createSymbolicLink(outputLink, externalTarget);

    requireThrows(
        IOException.class,
        () -> runWorkbench(validCatalog, validConfig, outputLink),
        "EconomyWorkbench.main 必须拒绝指向外部目录的符号链接 output");
    check(!Files.exists(externalTarget.resolve("results.tsv")), "外部目录不得生成 results.tsv");
    check(!Files.exists(externalTarget.resolve("linear.tsv")), "外部目录不得生成 linear.tsv");

    Path nestedUnderLink = outputLink.resolve("nested/report");
    requireThrows(
        IOException.class,
        () -> runWorkbench(validCatalog, validConfig, nestedUnderLink),
        "EconomyWorkbench.main 必须拒绝含符号链接父目录的 output");
    check(!Files.exists(externalTarget.resolve("nested")), "外部目录不得被创建子目录");

    Path danglingLink = tempRoot.resolve("dangling-output-link");
    Files.createSymbolicLink(danglingLink, tempRoot.resolve("nonexistent-target"));
    requireThrows(
        IOException.class,
        () -> runWorkbench(validCatalog, validConfig, danglingLink),
        "EconomyWorkbench.main 必须拒绝悬空符号链接 output");

    Path regularFileAsOutput = tempRoot.resolve("not-a-dir.txt");
    Files.writeString(regularFileAsOutput, "occupied", StandardCharsets.UTF_8);
    requireThrows(
        IOException.class,
        () -> runWorkbench(validCatalog, validConfig, regularFileAsOutput),
        "EconomyWorkbench.main 必须拒绝常规文件作为 output 目录");

    Path outputWithLinkFile = Files.createDirectory(tempRoot.resolve("output-with-link-file"));
    Path externalResult = tempRoot.resolve("external-results.tsv");
    Files.createSymbolicLink(outputWithLinkFile.resolve("results.tsv"), externalResult);
    requireThrows(
        IOException.class,
        () -> runWorkbench(validCatalog, validConfig, outputWithLinkFile),
        "EconomyWorkbench.main 必须拒绝目录内已存在的符号链接输出文件");
    check(!Files.exists(externalResult), "符号链接指向的外部文件不得被创建");
  }

  private static void testNonRegularFilesRejected(
      Path tempRoot, Path validCatalog, Path validConfig) throws Exception {
    requireThrows(
        IOException.class,
        () -> WorldBalanceAudit.main(new String[] {"unused.db", validCatalog.toString()}),
        "WorldBalanceAudit.main 必须拒绝将目录当作配置文件");

    Path fifo = tempRoot.resolve("blocking.fifo");
    Process process = new ProcessBuilder("mkfifo", fifo.toString()).start();
    if (process.waitFor() == 0) {
      requireThrows(
          IOException.class,
          () -> WorldBalanceAudit.main(new String[] {"unused.db", fifo.toString()}),
          "WorldBalanceAudit.main 必须立即拒绝 FIFO 而非阻塞");
      requireThrows(
          IOException.class,
          () -> runWorkbench(validCatalog, fifo, tempRoot.resolve("out-fifo-cfg")),
          "EconomyWorkbench.main 必须立即拒绝 FIFO 配置文件");
      Path fifoCatalog = Files.createDirectory(tempRoot.resolve("fifo-catalog"));
      Process routeFifo =
          new ProcessBuilder("mkfifo", fifoCatalog.resolve("route.tsv").toString()).start();
      if (routeFifo.waitFor() == 0) {
        Files.copy(validCatalog.resolve("gear.tsv"), fifoCatalog.resolve("gear.tsv"));
        requireThrows(
            IOException.class,
            () -> CareerInputs.read(fifoCatalog),
            "CareerInputs.read 必须立即拒绝 FIFO route.tsv 而非阻塞");
      }
    }
  }

  private static void testOversizedFilesAndLineLimitsRejected(Path tempRoot, Path validCatalog)
      throws Exception {
    Path oversizedConfig = tempRoot.resolve("oversized.properties");
    writeSizedFile(oversizedConfig, VALID_CONFIG + "#", BalanceSafeFiles.MAX_PROPERTIES_BYTES + 1);
    requireThrows(
        IOException.class,
        () -> runWorkbench(validCatalog, oversizedConfig, tempRoot.resolve("out-big-cfg")),
        "EconomyWorkbench.main 必须拒绝超过 256 KiB 的配置文件");
    requireThrows(
        IOException.class,
        () -> WorldBalanceAudit.main(new String[] {"unused.db", oversizedConfig.toString()}),
        "WorldBalanceAudit.main 必须拒绝超过 256 KiB 的配置文件");

    Path oversizedTsvDir = Files.createDirectory(tempRoot.resolve("oversized-tsv"));
    writeSizedFile(
        oversizedTsvDir.resolve("route.tsv"),
        ROUTE_HEADER + "\n",
        BalanceSafeFiles.MAX_TSV_BYTES + 1);
    Files.copy(validCatalog.resolve("gear.tsv"), oversizedTsvDir.resolve("gear.tsv"));
    requireThrows(
        IOException.class,
        () -> CareerInputs.read(oversizedTsvDir),
        "CareerInputs.read 必须拒绝超过 16 MiB 的 route.tsv");

    Path tooManyLinesDir = Files.createDirectory(tempRoot.resolve("too-many-lines"));
    writeManyLinesFile(
        tooManyLinesDir.resolve("route.tsv"),
        ROUTE_HEADER,
        BalanceSafeFiles.MAX_TSV_LINES + 1);
    Files.copy(validCatalog.resolve("gear.tsv"), tooManyLinesDir.resolve("gear.tsv"));
    requireThrows(
        IOException.class,
        () -> CareerInputs.read(tooManyLinesDir),
        "CareerInputs.read 必须拒绝超过最大行数的 route.tsv");
  }

  private static void testValidRegularWorkflowProducesDeterministicReports(
      Path tempRoot, Path validCatalog, Path validConfig) throws Exception {
    CareerInputs loaded = CareerInputs.read(validCatalog);
    check(loaded.route().size() == 24, "合法 route.tsv 应完整解析 24 段");
    check(loaded.equipment().size() == CareerInputs.BRACKETS, "合法 gear.tsv 应完整解析 4 档装备");

    Path outA = tempRoot.resolve("valid-out-a/nested");
    Path outB = tempRoot.resolve("valid-out-b/nested");
    runWorkbench(validCatalog, validConfig, outA);
    runWorkbench(validCatalog, validConfig, outB);

    check(Files.isRegularFile(outA.resolve("results.tsv"), LinkOption.NOFOLLOW_LINKS),
        "常规运行应生成 results.tsv");
    check(Files.isRegularFile(outA.resolve("linear.tsv"), LinkOption.NOFOLLOW_LINKS),
        "常规运行应生成 linear.tsv");
    for (int band = 0; band < CareerInputs.BRACKETS; band++) {
      check(Files.isRegularFile(outA.resolve("attempts_" + band + ".tsv"), LinkOption.NOFOLLOW_LINKS),
          "常规运行应生成 attempts_" + band + ".tsv");
      check(Files.isRegularFile(outA.resolve("gold_" + band + ".tsv"), LinkOption.NOFOLLOW_LINKS),
          "常规运行应生成 gold_" + band + ".tsv");
      check(Files.isRegularFile(outA.resolve("states_" + band + ".tsv"), LinkOption.NOFOLLOW_LINKS),
          "常规运行应生成 states_" + band + ".tsv");
    }

    String linearA = Files.readString(outA.resolve("linear.tsv"), StandardCharsets.UTF_8);
    String linearB = Files.readString(outB.resolve("linear.tsv"), StandardCharsets.UTF_8);
    check(linearA.equals(linearB) && linearA.contains("objective\t"),
        "固定种子两次运行的 linear.tsv 必须确定性一致");

    List<String> resultsA = Files.readAllLines(outA.resolve("results.tsv"), StandardCharsets.UTF_8);
    List<String> resultsB = Files.readAllLines(outB.resolve("results.tsv"), StandardCharsets.UTF_8);
    check(resultsA.size() == resultsB.size() && resultsA.size() > 10,
        "固定种子两次运行的 results.tsv 行数应一致");
    check(resultsA.get(0).startsWith("SUMMARY\t10\t1\t10\t0\t10\t"),
        "SUMMARY 行应保留原有列头顺序与基线指标");
    for (int i = 1; i < resultsA.size(); i++) {
      check(resultsA.get(i).equals(resultsB.get(i)),
          "非计时结果行应与基线完全一致: line=" + i);
    }
  }

  private static void runWorkbench(Path catalog, Path config, Path output) throws IOException {
    EconomyWorkbench.main(
        new String[] {catalog.toString(), config.toString(), output.toString(), "10", "1"});
  }

  private static Path createValidCatalog(Path catalogDir) throws IOException {
    Files.createDirectories(catalogDir);
    int[][] segments = {
      {1, 3}, {3, 6}, {6, 9}, {9, 12}, {12, 14}, {14, 16},
      {16, 19}, {19, 22}, {22, 25}, {25, 28}, {28, 32}, {32, 36},
      {36, 39}, {39, 42}, {42, 45}, {45, 48}, {48, 52}, {52, 56},
      {56, 58}, {58, 60}, {60, 62}, {62, 64}, {64, 67}, {67, 70}
    };
    List<String> routeLines = new ArrayList<>();
    routeLines.add(ROUTE_HEADER);
    for (int i = 0; i < segments.length; i++) {
      int start = segments[i][0];
      int end = segments[i][1];
      routeLines.add(
          start + "\t" + end + "\tSTAGE_" + i + "\t" + start
              + "\t1000\t1000\t1000\t0.5\t2\t1000\t20\t2000");
    }
    Files.write(catalogDir.resolve("route.tsv"), routeLines, StandardCharsets.UTF_8);

    List<String> gearLines =
        List.of(
            GEAR_HEADER,
            "15\t1\tRARE\tGEAR_15\t1\t10\t5\t2",
            "35\t1\tRARE\tGEAR_35\t1\t10\t5\t2",
            "55\t1\tRARE\tGEAR_55\t1\t10\t5\t2",
            "70\t1\tRARE\tGEAR_70\t1\t10\t5\t2");
    Files.write(catalogDir.resolve("gear.tsv"), gearLines, StandardCharsets.UTF_8);
    return catalogDir;
  }

  private static void writeSizedFile(Path file, String prefix, int targetBytes) throws IOException {
    byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
    byte[] chunk = new byte[8192];
    java.util.Arrays.fill(chunk, (byte) 'a');
    try (OutputStream out = Files.newOutputStream(file)) {
      out.write(prefixBytes);
      int remaining = targetBytes - prefixBytes.length;
      while (remaining > 0) {
        int writeNow = Math.min(remaining, chunk.length);
        out.write(chunk, 0, writeNow);
        remaining -= writeNow;
      }
    }
  }

  private static void writeManyLinesFile(Path file, String header, int totalLines)
      throws IOException {
    try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      writer.write(header);
      writer.newLine();
      for (int i = 1; i < totalLines; i++) {
        writer.write("x");
        writer.newLine();
      }
    }
  }

  private static void requireThrows(
      Class<? extends Throwable> expected, ThrowingAction action, String message) {
    assertions++;
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        return;
      }
      throw new AssertionError(
          message + "，预期 " + expected.getSimpleName() + "，实际 " + thrown, thrown);
    }
    throw new AssertionError(message + "（未抛出 " + expected.getSimpleName() + "）");
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
