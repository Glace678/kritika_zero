// 【模块职责】验证 ServerConfig 路径、区服展示文本与 soloBalance 的构造期与读取期脱敏校验。
// 【上游入口与下游输出】独立回归测试入口，覆盖 ServerConfig 构造器、resourceRoot() 覆盖读取与 checkLocalEnvironment() 脱敏边界。
// 【线程模型与不变量】单线程隔离临时目录与系统属性；结束后恢复系统属性并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ServerConfig 路径或展示文本校验后必须运行本测试并保持 0 退出码。
package org.jfzr.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;

public final class ServerConfigPathTextAndSoloBalanceRegression {
  private static int assertions;

  private ServerConfigPathTextAndSoloBalanceRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-server-config-path-text-");
    try {
      verifyPathValidationAndRedaction(workDir);
      verifyDisplayTextAndSoloBalanceValidation(workDir);
      verifyValidChineseAndPathCases(workDir);
      System.out.println(
          "PASS ServerConfigPathTextAndSoloBalanceRegression (" + assertions + " assertions)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void verifyPathValidationAndRedaction(Path workDir) throws Exception {
    Path validDb = workDir.resolve("valid.db");
    Path validRes = workDir.resolve("valid-res");
    SoloBalance balance = SoloBalance.from(new Properties());
    String secretSegment = "/secret/internal/path";

    for (String badPath :
        List.of(
            secretSegment + "\0bad",
            secretSegment + "\rbad",
            secretSegment + "\nbad",
            secretSegment + "\u001bbad",
            "",
            "   ")) {
      IllegalArgumentException dbEx =
          expectIllegalArgument(
              () -> buildConfig(badPath, validRes.toString(), "一区", "COMFORTABLE", balance),
              "invalid databasePath");
      check(
          !dbEx.getMessage().contains(secretSegment),
          "databasePath error must not leak raw path: " + dbEx.getMessage());

      IllegalArgumentException resEx =
          expectIllegalArgument(
              () -> buildConfig(validDb.toString(), badPath, "一区", "COMFORTABLE", balance),
              "invalid resourceRoot");
      check(
          !resEx.getMessage().contains(secretSegment),
          "resourceRoot error must not leak raw path: " + resEx.getMessage());
    }

    expectIllegalArgument(
        () -> buildConfig(null, validRes.toString(), "一区", "COMFORTABLE", balance),
        "null databasePath");
    expectIllegalArgument(
        () -> buildConfig(validDb.toString(), null, "一区", "COMFORTABLE", balance),
        "null resourceRoot");

    ServerConfig validCfg =
        buildConfig(validDb.toString(), validRes.toString(), "一区", "COMFORTABLE", balance);
    for (String badOverride :
        List.of(
            secretSegment + "\0override",
            secretSegment + "\noverride",
            secretSegment + "\u001boverride")) {
      withProperties(
          Map.of("jfzr.resourceRoot", badOverride),
          () -> {
            IllegalArgumentException propEx =
                expectIllegalArgument(validCfg::resourceRoot, "invalid jfzr.resourceRoot");
            check(
                !propEx.getMessage().contains(secretSegment)
                    && propEx.getMessage().contains("<redacted>"),
                "jfzr.resourceRoot error must be redacted: " + propEx.getMessage());
            check(propEx.getCause() == null, "redacted exception must not carry raw cause");

            IllegalArgumentException envEx =
                expectIllegalArgument(
                    validCfg::checkLocalEnvironment,
                    "checkLocalEnvironment with invalid jfzr.resourceRoot");
            check(
                !envEx.getMessage().contains(secretSegment)
                    && envEx.getMessage().contains("<redacted>"),
                "checkLocalEnvironment error must not leak raw path: " + envEx.getMessage());
            check(envEx.getCause() == null, "checkLocalEnvironment must not carry raw cause");
          });
    }

    withProperties(
        Map.of("jfzr.resourceRoot", ""),
        () ->
            check(
                validRes.toString().equals(validCfg.resourceRoot()),
                "empty jfzr.resourceRoot must fall back to configured resourceRoot"));
    withProperties(
        Map.of("jfzr.resourceRoot", "   "),
        () ->
            check(
                validRes.toString().equals(validCfg.resourceRoot()),
                "blank jfzr.resourceRoot must fall back to configured resourceRoot"));
  }

  private static void verifyDisplayTextAndSoloBalanceValidation(Path workDir) throws Exception {
    Path validDb = workDir.resolve("valid.db");
    Path validRes = workDir.resolve("valid-res");
    SoloBalance balance = SoloBalance.from(new Properties());
    String overMax = "A".repeat(65);

    for (String badText : List.of("一区\r", "一区\nINJECT", "一区\u001b[31m", "", "   ", overMax)) {
      expectIllegalArgument(
          () -> buildConfig(validDb.toString(), validRes.toString(), badText, "COMFORTABLE", balance),
          "invalid worldName");
      expectIllegalArgument(
          () -> buildConfig(validDb.toString(), validRes.toString(), "一区", badText, balance),
          "invalid worldStatusText");
    }

    expectIllegalArgument(
        () -> buildConfig(validDb.toString(), validRes.toString(), null, "COMFORTABLE", balance),
        "null worldName");
    expectIllegalArgument(
        () -> buildConfig(validDb.toString(), validRes.toString(), "一区", null, balance),
        "null worldStatusText");
    expectIllegalArgument(
        () -> buildConfig(validDb.toString(), validRes.toString(), "一区", "COMFORTABLE", null),
        "null soloBalance");
  }

  private static void verifyValidChineseAndPathCases(Path workDir) throws Exception {
    SoloBalance balance = SoloBalance.from(new Properties());
    ServerConfig defaults =
        buildConfig("data/jfzr.db", "../Resource", "一区", "COMFORTABLE", balance);
    check("一区".equals(defaults.worldName()), "Chinese worldName must pass");
    check("COMFORTABLE".equals(defaults.worldStatusText()), "status text must pass");
    check("data/jfzr.db".equals(defaults.databasePath()), "relative db.path must pass");
    check("../Resource".equals(defaults.resourceRoot()), "relative resource.root must pass");

    String max64 = "区".repeat(64);
    ServerConfig spaced =
        buildConfig(
            workDir.resolve("dir with spaces/jfzr.db").toString(),
            workDir.resolve("res with spaces").toString(),
            max64,
            "NORMAL 1",
            balance);
    check(max64.equals(spaced.worldName()), "64-char Chinese worldName must pass");
    check("NORMAL 1".equals(spaced.worldStatusText()), "printable status with space must pass");
  }

  private static ServerConfig buildConfig(
      String dbPath,
      String resourceRoot,
      String worldName,
      String worldStatusText,
      SoloBalance soloBalance) {
    return new ServerConfig(
        "127.0.0.1",
        39038,
        39036,
        39035,
        dbPath,
        resourceRoot,
        ServerConfig.FrameMode.FRAMED,
        4096,
        worldName,
        worldStatusText,
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        soloBalance);
  }

  private static IllegalArgumentException expectIllegalArgument(
      ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      assertions++;
      return expected;
    }
  }

  private static void withProperties(Map<String, String> overrides, ThrowingRunnable body)
      throws Exception {
    Map<String, String> previous = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : overrides.entrySet()) {
      previous.put(entry.getKey(), System.getProperty(entry.getKey()));
      if (entry.getValue().isEmpty()) {
        System.clearProperty(entry.getKey());
      } else {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
    try {
      body.run();
    } finally {
      for (Map.Entry<String, String> entry : previous.entrySet()) {
        if (entry.getValue() == null) {
          System.clearProperty(entry.getKey());
        } else {
          System.setProperty(entry.getKey(), entry.getValue());
        }
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
