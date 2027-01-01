// 【模块职责】验证 ServerConfig 路径与文本边界校验及外部配置祖先符号链接拦截。
// 【上游入口与下游输出】独立回归测试入口，直接校验 ServerConfig 构造器、resourceRoot() 与 loadExternalProperties。
// 【线程模型与不变量】单线程隔离临时目录与系统属性；结束后恢复系统属性并清理临时文件。
// 【修改后的验证入口】编译 server.jar 后运行 org.jfzr.ServerConfigValidationRegression。
package org.jfzr;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;

/** ServerConfig 路径/文本合法性与外部配置祖先符号链接防御回归测试。 */
public final class ServerConfigValidationRegression {
  private static int assertions;

  private ServerConfigValidationRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("server-config-validation-");
    try {
      verifyValidBaselineConfig();
      verifyDatabasePathAndResourceRootValidation();
      verifyWorldTextValidation();
      verifySoloBalanceNonNullValidation();
      verifyDynamicResourceRootValidation();
      verifyExternalConfigSymlinkAncestorBlocked(tempDir);
      verifyDefaultClasspathConfigLoads();
      System.out.println("PASS ServerConfigValidationRegression (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyValidBaselineConfig() {
    ServerConfig config =
        newConfig("data/jfzr.db", "../Resource", "一区 本地测试", "COMFORTABLE", SoloBalance.VANILLA);
    check("data/jfzr.db".equals(config.databasePath()), "合法 databasePath 应放行");
    check("../Resource".equals(config.resourceRoot()), "合法 resourceRoot 应放行");
    check("一区 本地测试".equals(config.worldName()), "含空格与中文的 worldName 应放行");
    check("COMFORTABLE".equals(config.worldStatusText()), "合法 worldStatusText 应放行");
  }

  private static void verifyDatabasePathAndResourceRootValidation() {
    List<String> invalidPaths =
        List.of("", "   ", "data/jfzr\0.db", "data/jfzr\n.db", "data/jfzr\r.db", "data/\u007f.db");
    expectIllegalArgument(
        () -> newConfig(null, "../Resource", "一区", "COMFORTABLE", SoloBalance.VANILLA),
        "null databasePath 应拒绝");
    expectIllegalArgument(
        () -> newConfig("data/jfzr.db", null, "一区", "COMFORTABLE", SoloBalance.VANILLA),
        "null resourceRoot 应拒绝");
    for (String bad : invalidPaths) {
      expectIllegalArgument(
          () -> newConfig(bad, "../Resource", "一区", "COMFORTABLE", SoloBalance.VANILLA),
          "非法 databasePath 应拒绝: " + escape(bad));
      expectIllegalArgument(
          () -> newConfig("data/jfzr.db", bad, "一区", "COMFORTABLE", SoloBalance.VANILLA),
          "非法 resourceRoot 应拒绝: " + escape(bad));
    }
  }

  private static void verifyWorldTextValidation() {
    String tooLong = "A".repeat(129);
    List<String> invalidTexts =
        List.of("", "   ", "World\nInjected", "World\rInjected", "World\0Null", "World\u007fDel", tooLong);
    expectIllegalArgument(
        () -> newConfig("data/jfzr.db", "../Resource", null, "COMFORTABLE", SoloBalance.VANILLA),
        "null worldName 应拒绝");
    expectIllegalArgument(
        () -> newConfig("data/jfzr.db", "../Resource", "一区", null, SoloBalance.VANILLA),
        "null worldStatusText 应拒绝");
    for (String bad : invalidTexts) {
      expectIllegalArgument(
          () -> newConfig("data/jfzr.db", "../Resource", bad, "COMFORTABLE", SoloBalance.VANILLA),
          "非法 worldName 应拒绝: " + escape(bad));
      expectIllegalArgument(
          () -> newConfig("data/jfzr.db", "../Resource", "一区", bad, SoloBalance.VANILLA),
          "非法 worldStatusText 应拒绝: " + escape(bad));
    }
  }

  private static void verifySoloBalanceNonNullValidation() {
    expectIllegalArgument(
        () -> newConfig("data/jfzr.db", "../Resource", "一区", "COMFORTABLE", null),
        "null soloBalance 应拒绝");
  }

  private static void verifyDynamicResourceRootValidation() throws Exception {
    ServerConfig config =
        newConfig("data/jfzr.db", "../Resource", "一区", "COMFORTABLE", SoloBalance.VANILLA);
    withProperties(
        Map.of("jfzr.resourceRoot", ""),
        () -> check("../Resource".equals(config.resourceRoot()), "未设置 jfzr.resourceRoot 应回退构造值"));
    withProperties(
        Map.of("jfzr.resourceRoot", "/tmp/valid resource root"),
        () ->
            check(
                "/tmp/valid resource root".equals(config.resourceRoot()),
                "合法 jfzr.resourceRoot 覆盖值应放行"));
    for (String bad : List.of("   ", "\n", "\r", "/tmp/res\0evil", "/tmp/res\nevil", "/tmp/res\u007f")) {
      withProperties(
          Map.of("jfzr.resourceRoot", bad),
          () ->
              expectIllegalArgument(
                  config::resourceRoot, "非法 jfzr.resourceRoot 覆盖值应拒绝: " + escape(bad)));
    }
  }

  private static void verifyExternalConfigSymlinkAncestorBlocked(Path tempDir) throws Exception {
    Path realDir = Files.createDirectories(tempDir.resolve("real-dir").resolve("nested"));
    Path realCfg = realDir.resolve("server.properties");
    Files.writeString(realCfg, "bind.address=127.0.0.1\nworld.name=一区\n");

    Path symlinkParent = Files.createSymbolicLink(tempDir.resolve("sym-parent"), realDir);
    Path cfgViaSymlinkParent = symlinkParent.resolve("server.properties");

    Path symlinkGrandParent =
        Files.createSymbolicLink(tempDir.resolve("sym-grand"), tempDir.resolve("real-dir"));
    Path cfgViaSymlinkGrandParent = symlinkGrandParent.resolve("nested").resolve("server.properties");

    Path symlinkLeaf = Files.createSymbolicLink(tempDir.resolve("sym-leaf.properties"), realCfg);
    Path relativeCfgViaSymlinkParent =
        Path.of("").toAbsolutePath().normalize().relativize(cfgViaSymlinkParent);

    Method loadExternal =
        ServerConfig.class.getDeclaredMethod("loadExternalProperties", Path.class, Properties.class);
    loadExternal.setAccessible(true);

    Properties okProps = new Properties();
    loadExternal.invoke(null, realCfg, okProps);
    check("127.0.0.1".equals(okProps.getProperty("bind.address")), "合法真实目录外部配置应加载成功");

    expectReflectedIllegalArgument(
        () -> loadExternal.invoke(null, cfgViaSymlinkParent, new Properties()),
        "符号链接父目录应被 loadExternalProperties 以 IllegalArgumentException 拒绝");

    expectReflectedIllegalArgument(
        () -> loadExternal.invoke(null, relativeCfgViaSymlinkParent, new Properties()),
        "相对路径符号链接父目录应被 loadExternalProperties 以 IllegalArgumentException 拒绝");

    expectReflectedIllegalArgument(
        () -> loadExternal.invoke(null, cfgViaSymlinkGrandParent, new Properties()),
        "符号链接祖父目录应被 loadExternalProperties 以 IllegalArgumentException 拒绝");

    expectReflectedIllegalArgument(
        () -> loadExternal.invoke(null, symlinkLeaf, new Properties()),
        "符号链接叶文件应被 loadExternalProperties 以 IllegalArgumentException 拒绝");

    withProperties(
        Map.of("jfzr.config", cfgViaSymlinkParent.toString()),
        () -> {
          try {
            ServerConfig.load();
            throw new AssertionError("经符号链接父目录调用 ServerConfig.load() 必须失败");
          } catch (IllegalStateException ex) {
            check(
                ex.getCause() instanceof IllegalArgumentException,
                "ServerConfig.load() 拒绝符号链接父目录的根因必须是 IllegalArgumentException");
          }
        });
  }

  private static void verifyDefaultClasspathConfigLoads() throws Exception {
    withProperties(
        Map.of("jfzr.config", "", "jfzr.resourceRoot", ""),
        () -> {
          ServerConfig loaded = ServerConfig.load();
          check(loaded.databasePath() != null && !loaded.databasePath().isBlank(), "默认配置 db.path 合法");
          check(loaded.resourceRoot() != null && !loaded.resourceRoot().isBlank(), "默认配置 resourceRoot 合法");
          check(loaded.worldName() != null && !loaded.worldName().isBlank(), "默认配置 worldName 合法");
          check(loaded.worldStatusText() != null && !loaded.worldStatusText().isBlank(), "默认配置 worldStatusText 合法");
          check(loaded.soloBalance() != null, "默认配置 soloBalance 非空");
        });
  }

  private static ServerConfig newConfig(
      String databasePath,
      String resourceRoot,
      String worldName,
      String worldStatusText,
      SoloBalance soloBalance) {
    return new ServerConfig(
        "127.0.0.1",
        39038,
        39036,
        39035,
        databasePath,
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

  private static void expectIllegalArgument(ThrowingRunnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for: " + label);
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && !expected.getMessage().isBlank(),
          "IllegalArgumentException message present for: " + label);
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for: " + label, unexpected);
    }
  }

  private static void expectReflectedIllegalArgument(ThrowingRunnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for: " + label);
    } catch (InvocationTargetException wrapped) {
      if (!(wrapped.getCause() instanceof IllegalArgumentException expected)) {
        throw new AssertionError("Expected IllegalArgumentException cause for: " + label, wrapped);
      }
      check(
          expected.getMessage() != null && !expected.getMessage().isBlank(),
          "Reflected IllegalArgumentException message present for: " + label);
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for: " + label, unexpected);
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

  private static String escape(String value) {
    return value
        .replace("\0", "\\0")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\u007f", "\\x7f");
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
