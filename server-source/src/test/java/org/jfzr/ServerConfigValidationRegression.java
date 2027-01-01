// 【模块职责】验证 ServerConfig 路径文本边界校验与外部配置祖先目录符号链接阻断。
// 【上游入口与下游输出】独立回归测试入口，校验构造器字段约束、resourceRoot 动态系统属性与 loadExternalProperties 符号链接拦截。
// 【线程模型与不变量】单线程隔离临时目录与系统属性；所有用例在 finally 中恢复系统属性并清理临时文件。
// 【修改后的验证入口】运行 org.jfzr.ServerConfigValidationRegression 与 org.jfzr.zenith.L050ServerConfigGuardTest。
package org.jfzr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;

/** ServerConfig 路径文本校验与外部配置祖先符号链接阻断回归测试。 */
public final class ServerConfigValidationRegression {
  private static int assertions;

  private ServerConfigValidationRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("server-config-validation-");
    try {
      verifyConstructorPathAndTextBounds();
      verifyDynamicResourceRootValidation();
      verifyExternalConfigSymlinkProtection(tempDir);
      System.out.println(
          "PASS ServerConfigValidationRegression (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyConstructorPathAndTextBounds() throws Exception {
    ServerConfig valid = buildConfig("data/jfzr.db", "../Resource", "一区", "COMFORTABLE", SoloBalance.VANILLA);
    check("data/jfzr.db".equals(valid.databasePath()), "合法构造参数应通过校验");

    String[] badPaths =
        new String[] {null, "", "   ", "data/jfzr\0.db", "data/jfzr\n.db", "data/jfzr\r.db", "data/\u007f.db"};
    for (String bad : badPaths) {
      expectIllegalArgument(
          () -> buildConfig(bad, "../Resource", "一区", "COMFORTABLE", SoloBalance.VANILLA),
          "非法 databasePath 应拒绝: " + describe(bad));
      expectIllegalArgument(
          () -> buildConfig("data/jfzr.db", bad, "一区", "COMFORTABLE", SoloBalance.VANILLA),
          "非法 resourceRoot 应拒绝: " + describe(bad));
    }

    String overlong = "W".repeat(129);
    String[] badTexts =
        new String[] {null, "", "   ", "World\nInject", "World\rInject", "World\0Inject", "World\u007f", overlong};
    for (String bad : badTexts) {
      expectIllegalArgument(
          () -> buildConfig("data/jfzr.db", "../Resource", bad, "COMFORTABLE", SoloBalance.VANILLA),
          "非法 worldName 应拒绝: " + describe(bad));
      expectIllegalArgument(
          () -> buildConfig("data/jfzr.db", "../Resource", "一区", bad, SoloBalance.VANILLA),
          "非法 worldStatusText 应拒绝: " + describe(bad));
    }

    expectIllegalArgument(
        () -> buildConfig("data/jfzr.db", "../Resource", "一区", "COMFORTABLE", null),
        "null soloBalance 应被构造器拒绝");
  }

  private static void verifyDynamicResourceRootValidation() throws Exception {
    ServerConfig cfg =
        buildConfig("data/jfzr.db", "../Resource", "一区", "COMFORTABLE", SoloBalance.VANILLA);

    withProperties(
        Map.of("jfzr.resourceRoot", ""),
        () -> check("../Resource".equals(cfg.resourceRoot()), "未设置 jfzr.resourceRoot 时应回退构造值"));

    withProperties(
        Map.of("jfzr.resourceRoot", "/opt/jfzr/Resource"),
        () -> check("/opt/jfzr/Resource".equals(cfg.resourceRoot()), "合法 jfzr.resourceRoot 应生效"));

    String[] badOverrides = new String[] {"/opt/res\0evil", "/opt/res\nevil", "/opt/res\revil", "\n", "/opt/\u007f"};
    for (String bad : badOverrides) {
      withProperties(
          Map.of("jfzr.resourceRoot", bad),
          () ->
              expectIllegalArgument(
                  cfg::resourceRoot, "含控制字符的 jfzr.resourceRoot 应被拒绝: " + describe(bad)));
    }
  }

  private static void verifyExternalConfigSymlinkProtection(Path tempDir) throws Exception {
    Path realDir = tempDir.resolve("real-dir");
    Path nestedReal = realDir.resolve("nested");
    Files.createDirectories(nestedReal);
    Path realConfig = nestedReal.resolve("server.properties");
    Files.writeString(realConfig, "bind.address=127.0.0.1\nworld.name=SafeWorld\n");

    withProperties(
        Map.of("jfzr.config", realConfig.toString(), "jfzr.world.name", ""),
        () -> {
          ServerConfig loaded = ServerConfig.load();
          check("SafeWorld".equals(loaded.worldName()), "真实目录常规配置文件应正常加载");
        });

    Path symlinkParent = tempDir.resolve("symlink-parent");
    Files.createSymbolicLink(symlinkParent, nestedReal);
    Path viaDirectSymlinkParent = symlinkParent.resolve("server.properties");
    withProperties(
        Map.of("jfzr.config", viaDirectSymlinkParent.toString()),
        () ->
            expectIllegalArgument(
                ServerConfig::load, "经符号链接父目录加载外部配置应抛出 IllegalArgumentException"));

    Path symlinkGrandparent = tempDir.resolve("symlink-grandparent");
    Files.createSymbolicLink(symlinkGrandparent, realDir);
    Path viaGrandparentSymlink = symlinkGrandparent.resolve("nested").resolve("server.properties");
    withProperties(
        Map.of("jfzr.config", viaGrandparentSymlink.toString()),
        () ->
            expectIllegalArgument(
                ServerConfig::load, "经符号链接祖先目录加载外部配置应抛出 IllegalArgumentException"));

    Path symlinkLeaf = nestedReal.resolve("link-server.properties");
    Files.createSymbolicLink(symlinkLeaf, realConfig);
    withProperties(
        Map.of("jfzr.config", symlinkLeaf.toString()),
        () ->
            expectIllegalArgument(
                ServerConfig::load, "符号链接配置文件本身应抛出 IllegalArgumentException"));

    withProperties(
        Map.of("jfzr.config", realConfig.toString() + "\0bad"),
        () ->
            expectIllegalArgument(
                ServerConfig::load, "含 NUL 的 jfzr.config 路径应抛出 IllegalArgumentException"));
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
        true,
        "",
        soloBalance);
  }

  private static String describe(String value) {
    if (value == null) {
      return "<null>";
    }
    return value
        .replace("\0", "\\0")
        .replace("\r", "\\r")
        .replace("\n", "\\n")
        .replace("\u007f", "\\x7f");
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String label)
      throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for: " + label);
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && !expected.getMessage().isBlank(),
          "Exception message present for: " + label);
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

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
