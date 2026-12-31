// 【模块职责】回归验证 StagePreloadHintService.load 的物理文件校验、pin 格式、路径白名单、去重与上限。
// 【上游入口与下游输出】构造临时 TSV 夹具并调用 StagePreloadHintService.load/suggest；校验异常类型与结果。
// 【线程模型与不变量】仅读写测试临时目录，不触碰生产数据或外部网络，退出前清理临时文件。
// 【安全修改指南】先运行 python3 server-source/build.py，再编译运行本测试类与 StagePreloadRegression --authored。
package org.jfzr.zenith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.jfzr.physics.StagePreloadHintService;
import org.jfzr.physics.StagePreloadHintService.Gate;

public final class L042StagePreloadHintTest_PR1239 {
  private static final String HEADER = "P18_STAGE_GATE_HINTS_V1";

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l042-stage-preload-hint-").toRealPath();
    try {
      testValidUnixAndWindowsWithBlankLines(tempDir);
      testSymlinkAndDirectoryRejected(tempDir);
      testInvalidPinAndNullPathRejected(tempDir);
      testMaliciousPathsRejected(tempDir);
      testDuplicateTargetsDeduplicated(tempDir);
      testMaxTargetsPerGateExceeded(tempDir);
      testMaxLinesExceeded(tempDir);
      testMaxGatesExceeded(tempDir);
      System.out.println("L042_STAGE_PRELOAD_HINT_TEST PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void testValidUnixAndWindowsWithBlankLines(Path dir) throws Exception {
    String content =
        HEADER
            + "\r\n"
            + "\r\n"
            + row("St01", "Sec01", "DoorA", 10.0, 0.0, "St01", "Sec02", "DoorB",
                "database/stage/st01.xml", "maps/st01_02.exportedmap")
            + "\r\n"
            + "\n"
            + row("St01", "Sec01", "DoorA", 10.0, 0.0, "St01", "Sec03", "DoorC",
                "database/stage/st01_alt.xml", "maps/st01_03.exportedmap")
            + "\n";
    Path file = dir.resolve("valid.tsv");
    String pin = writeAndHash(file, content);
    var svc = StagePreloadHintService.load(file, pin);
    var hint = svc.suggest(new Gate("St01", "Sec01", "DoorA"), 0.0, 0.0, 1.0, 0.0);
    require(hint.eligible(), "expected eligible hint");
    require(hint.targets().size() == 2, "expected 2 targets");
    require(hint.targets().get(0).xml().equals("database/stage/st01.xml"), "first xml order");
    require(hint.targets().get(1).mapReference().equals("maps/st01_03.exportedmap"), "second map");
  }

  private static void testSymlinkAndDirectoryRejected(Path dir) throws Exception {
    String content =
        HEADER
            + "\n"
            + row("St01", "Sec01", "DoorA", 10.0, 0.0, "St01", "Sec02", "DoorB",
                "stage/a.xml", "maps/a.exportedmap")
            + "\n";
    Path target = dir.resolve("real.tsv");
    String pin = writeAndHash(target, content);
    Path link = dir.resolve("link.tsv");
    Files.createSymbolicLink(link, target);
    expectThrows(IOException.class, () -> StagePreloadHintService.load(link, pin), "symlink file");

    Path subDir = Files.createDirectory(dir.resolve("sub"));
    Path subFile = subDir.resolve("nested.tsv");
    String subPin = writeAndHash(subFile, content);
    Path dirLink = dir.resolve("sub-link");
    Files.createSymbolicLink(dirLink, subDir);
    expectThrows(
        IOException.class,
        () -> StagePreloadHintService.load(dirLink.resolve("nested.tsv"), subPin),
        "symlink parent dir");

    expectThrows(IOException.class, () -> StagePreloadHintService.load(subDir, pin), "directory");
  }

  private static void testInvalidPinAndNullPathRejected(Path dir) throws Exception {
    Path file = dir.resolve("pin-check.tsv");
    String pin = writeAndHash(file, HEADER + "\n");
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(null, pin),
        "null path");
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(file, null),
        "null pin");
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(file, pin.toUpperCase()),
        "uppercase pin");
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(file, pin.substring(0, 63)),
        "short pin");
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(file, "g".repeat(64)),
        "non-hex pin");
  }

  private static void testMaliciousPathsRejected(Path dir) throws Exception {
    String[][] badCases = {
      {"../../etc/passwd.xml", "maps/ok.exportedmap"},
      {"stage/../evil.xml", "maps/ok.exportedmap"},
      {"/abs/stage.xml", "maps/ok.exportedmap"},
      {"stage\\win.xml", "maps/ok.exportedmap"},
      {" stage/ok.xml", "maps/ok.exportedmap"},
      {"stage/ok.xml ", "maps/ok.exportedmap"},
      {"stage/ok\0.xml", "maps/ok.exportedmap"},
      {"stage/.xml", "maps/ok.exportedmap"},
      {".xml", "maps/ok.exportedmap"},
      {"stage/ok.txt", "maps/ok.exportedmap"},
      {"stage/ok.xml", "../../evil.exportedmap"},
      {"stage/ok.xml", "/abs/map.exportedmap"},
      {"stage/ok.xml", "maps\\win.exportedmap"},
      {"stage/ok.xml", "maps/ok.exportedmap "},
      {"stage/ok.xml", "maps/.exportedmap"},
      {"stage/ok.xml", "maps/ok.map"},
      {"stage/ok.xml", "C:/maps/ok.exportedmap"},
      {"stage//ok.xml", "maps/ok.exportedmap"},
      {"./stage/ok.xml", "maps/ok.exportedmap"},
      {"stage/..xml", "maps/ok.exportedmap"}
    };
    for (int i = 0; i < badCases.length; i++) {
      String content =
          HEADER
              + "\n"
              + row("St01", "Sec01", "DoorA", 1.0, 2.0, "St01", "Sec02", "DoorB",
                  badCases[i][0], badCases[i][1])
              + "\n";
      Path file = dir.resolve("bad-" + i + ".tsv");
      String pin = writeAndHash(file, content);
      String label = "badCase[" + i + "] xml=" + badCases[i][0] + " map=" + badCases[i][1];
      expectThrows(
          IllegalArgumentException.class,
          () -> StagePreloadHintService.load(file, pin),
          label);
    }
  }

  private static void testDuplicateTargetsDeduplicated(Path dir) throws Exception {
    var sb = new StringBuilder(HEADER).append('\n');
    for (int i = 0; i < StagePreloadHintService.MAX_TARGETS_PER_GATE; i++) {
      String line =
          row("St01", "Sec01", "DoorA", 5.0, 0.0, "St01", "Sec" + i, "Door" + i,
              "stage/s" + i + ".xml", "maps/m" + i + ".exportedmap");
      sb.append(line).append('\n');
      sb.append(line).append('\n');
    }
    Path file = dir.resolve("dedup.tsv");
    String pin = writeAndHash(file, sb.toString());
    var svc = StagePreloadHintService.load(file, pin);
    var hint = svc.suggest(new Gate("St01", "Sec01", "DoorA"), 0.0, 0.0, 1.0, 0.0);
    require(hint.eligible(), "dedup hint eligible");
    require(
        hint.targets().size() == StagePreloadHintService.MAX_TARGETS_PER_GATE,
        "expected deduplicated target count=" + StagePreloadHintService.MAX_TARGETS_PER_GATE);
  }

  private static void testMaxTargetsPerGateExceeded(Path dir) throws Exception {
    var sb = new StringBuilder(HEADER).append('\n');
    for (int i = 0; i <= StagePreloadHintService.MAX_TARGETS_PER_GATE; i++) {
      sb.append(
              row("St01", "Sec01", "DoorA", 5.0, 0.0, "St01", "Sec" + i, "Door" + i,
                  "stage/s" + i + ".xml", "maps/m" + i + ".exportedmap"))
          .append('\n');
    }
    Path file = dir.resolve("too-many-targets.tsv");
    String pin = writeAndHash(file, sb.toString());
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(file, pin),
        "exceed max targets per gate");
  }

  private static void testMaxLinesExceeded(Path dir) throws Exception {
    var sb = new StringBuilder(HEADER).append('\n');
    String line =
        row("St01", "Sec01", "DoorA", 5.0, 0.0, "St01", "Sec02", "DoorB",
            "stage/a.xml", "maps/a.exportedmap");
    for (int i = 0; i <= StagePreloadHintService.MAX_LINES; i++) {
      sb.append(line).append('\n');
    }
    Path file = dir.resolve("too-many-lines.tsv");
    String pin = writeAndHash(file, sb.toString());
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(file, pin),
        "exceed max lines");
  }

  private static void testMaxGatesExceeded(Path dir) throws Exception {
    var sb = new StringBuilder(HEADER).append('\n');
    for (int i = 0; i <= StagePreloadHintService.MAX_GATES; i++) {
      sb.append(
              row("St" + i, "Sec01", "DoorA", 5.0, 0.0, "St" + i, "Sec02", "DoorB",
                  "stage/a.xml", "maps/a.exportedmap"))
          .append('\n');
    }
    Path file = dir.resolve("too-many-gates.tsv");
    String pin = writeAndHash(file, sb.toString());
    expectThrows(
        IllegalArgumentException.class,
        () -> StagePreloadHintService.load(file, pin),
        "exceed max gates");
  }

  private static String row(
      String fromStage,
      String fromSector,
      String fromDoor,
      double x,
      double z,
      String toStage,
      String toSector,
      String toDoor,
      String xml,
      String mapRef) {
    return String.join(
        "\t",
        fromStage,
        fromSector,
        fromDoor,
        Double.toString(x),
        Double.toString(z),
        toStage,
        toSector,
        toDoor,
        xml,
        mapRef);
  }

  private static String writeAndHash(Path file, String content) throws Exception {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    Files.write(file, bytes);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingAction action, String label) {
    try {
      action.run();
    } catch (Throwable actual) {
      if (expected.isInstance(actual)) {
        return;
      }
      throw new AssertionError(
          label + ": expected " + expected.getName() + " but got " + actual.getClass().getName(),
          actual);
    }
    throw new AssertionError(label + ": expected " + expected.getName() + " but succeeded");
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    if (Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      try (var stream = Files.list(root)) {
        for (Path child : stream.toList()) {
          deleteRecursively(child);
        }
      }
    }
    Files.deleteIfExists(root);
  }
}
