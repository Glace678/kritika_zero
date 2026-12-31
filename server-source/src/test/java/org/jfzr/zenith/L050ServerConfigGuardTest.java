// 【模块职责】验证 ServerConfig、Bootstrap 与 ServerEntry 启动强校验与路径脱敏契约。
// 【上游入口与下游输出】独立回归测试入口，校验最小配置默认帧模式、非环回绑定门禁、急切参数校验与路径脱敏。
// 【线程模型与不变量】单线程隔离临时目录与系统属性；所有断言结束后恢复系统属性并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整启动校验或脱敏格式后，必须先运行本测试与 BootstrapCliContractRegression。
package org.jfzr.zenith;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.Bootstrap;
import org.jfzr.ServerEntry;
import org.jfzr.config.ServerConfig;

/** 启动强校验与路径脱敏回归测试（L050）。 */
public final class L050ServerConfigGuardTest {
  private static int assertions;

  private L050ServerConfigGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l050-config-guard-");
    try {
      verifyMinimalConfigDefaultsToFramed(tempDir);
      verifyLoopbackHostDetection();
      verifyNonLoopbackBindAuthorization(tempDir);
      verifyNonLoopbackRejectsUnsafeDebugFlags(tempDir);
      verifyEagerValidationForStartupParameters(tempDir);
      verifyPathMaskingInEnvironmentAndImportFresh(tempDir);
      System.out.println("PASS L050ServerConfigGuardTest (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyMinimalConfigDefaultsToFramed(Path tempDir) throws Exception {
    Path cfg = tempDir.resolve("minimal.properties");
    Files.writeString(cfg, "bind.address=127.0.0.1\n");
    withProperties(
        Map.of(
            "jfzr.config", cfg.toString(),
            "jfzr.frame.mode", "",
            "jfzr.bind.address", "",
            "jfzr.allowNonLoopbackBind", ""),
        () -> {
          ServerConfig loaded = ServerConfig.load();
          check(
              loaded.frameMode() == ServerConfig.FrameMode.FRAMED,
              "最小配置缺省 frame.mode 必须默认解析为 FRAMED");
        });
  }

  private static void verifyLoopbackHostDetection() throws Exception {
    check(ServerConfig.isLoopbackHost("127.0.0.1"), "127.0.0.1 应识别为环回");
    check(ServerConfig.isLoopbackHost("127.0.0.2"), "127.0.0.2 应经全量解析识别为环回");
    check(ServerConfig.isLoopbackHost("::1"), "::1 应识别为环回");
    check(ServerConfig.isLoopbackHost("[::1]"), "[::1] 应识别为环回");
    check(ServerConfig.isLoopbackHost("localhost"), "localhost 应识别为环回");
    check(ServerConfig.isLoopbackHost("LOCALHOST"), "LOCALHOST 应识别为环回");
    check(!ServerConfig.isLoopbackHost("0.0.0.0"), "0.0.0.0 禁止视为环回");
    check(!ServerConfig.isLoopbackHost("::"), ":: 禁止视为环回");
    check(!ServerConfig.isLoopbackHost("[::]"), "[::] 禁止视为环回");
    check(!ServerConfig.isLoopbackHost("0:0:0:0:0:0:0:0"), "0:0:0:0:0:0:0:0 禁止视为环回");
    check(!ServerConfig.isLoopbackHost("*"), "* 通配符禁止视为环回");
    check(!ServerConfig.isLoopbackHost("192.168.1.10"), "局域网地址 192.168.1.10 禁止视为环回");
    check(!ServerConfig.isLoopbackHost(""), "空地址禁止视为环回");
    check(!ServerConfig.isLoopbackHost("   "), "纯空白地址禁止视为环回");
    check(!ServerConfig.isLoopbackHost("[   ]"), "空方括号地址禁止视为环回");
    check(!ServerConfig.isLoopbackHost(null), "null 地址禁止视为环回");
    check(
        !ServerConfig.isLoopbackHost("nonexistent.invalid.local.jfzr"),
        "不可解析主机名必须 fail-closed 视为非环回");

    InetAddress ipv4Loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
    InetAddress ipv4LoopbackAlt = InetAddress.getByAddress(new byte[] {127, 0, 0, 2});
    InetAddress ipv6Loopback =
        InetAddress.getByAddress(
            new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1});
    InetAddress lanIpv4 = InetAddress.getByAddress(new byte[] {(byte) 192, (byte) 168, 1, 10});
    InetAddress wildcardIpv4 = InetAddress.getByAddress(new byte[] {0, 0, 0, 0});
    InetAddress wildcardIpv6 = InetAddress.getByAddress(new byte[16]);

    check(
        ServerConfig.areAllLoopbackAddresses(new InetAddress[] {ipv4Loopback, ipv6Loopback}),
        "多地址全为环回（127.0.0.1 + ::1）应判定为环回");
    check(
        ServerConfig.areAllLoopbackAddresses(new InetAddress[] {ipv4Loopback, ipv4LoopbackAlt}),
        "多地址全为 IPv4 环回（127.0.0.1 + 127.0.0.2）应判定为环回");
    check(
        !ServerConfig.areAllLoopbackAddresses(new InetAddress[] {ipv4Loopback, lanIpv4}),
        "首条环回叠加局域网 IP 必须 fail-closed 拒绝视为环回");
    check(
        !ServerConfig.areAllLoopbackAddresses(new InetAddress[] {lanIpv4, ipv4Loopback}),
        "局域网 IP 叠加环回地址禁止视为环回");
    check(
        !ServerConfig.areAllLoopbackAddresses(new InetAddress[] {ipv4Loopback, wildcardIpv4}),
        "环回叠加 0.0.0.0 通配地址禁止视为环回");
    check(
        !ServerConfig.areAllLoopbackAddresses(new InetAddress[] {ipv4Loopback, wildcardIpv6}),
        "环回叠加 :: 通配地址禁止视为环回");
    check(!ServerConfig.areAllLoopbackAddresses(new InetAddress[0]), "空地址数组禁止视为环回");
    check(!ServerConfig.areAllLoopbackAddresses(null), "null 地址数组禁止视为环回");
    check(
        !ServerConfig.areAllLoopbackAddresses(new InetAddress[] {ipv4Loopback, null}),
        "含 null 元素的地址数组禁止视为环回");
  }

  private static void verifyNonLoopbackBindAuthorization(Path tempDir) throws Exception {
    Path cfg = tempDir.resolve("nonloopback.properties");
    Files.writeString(cfg, "bind.address=0.0.0.0\n");

    withProperties(
        Map.of(
            "jfzr.config", cfg.toString(),
            "jfzr.bind.address", "",
            "jfzr.frame.mode", "",
            "jfzr.allowNonLoopbackBind", ""),
        () ->
            expectIllegalArgument(
                ServerConfig::load, "bind.address=0.0.0.0 未显式授权必须拒启"));

    withProperties(
        Map.of(
            "jfzr.config", cfg.toString(),
            "jfzr.bind.address", "",
            "jfzr.frame.mode", "",
            "jfzr.allowNonLoopbackBind", "true"),
        () -> {
          ServerConfig allowedBySysProp = ServerConfig.load();
          check(
              "0.0.0.0".equals(allowedBySysProp.bindAddress())
                  && allowedBySysProp.frameMode() == ServerConfig.FrameMode.FRAMED,
              "显式 -Djfzr.allowNonLoopbackBind=true 且安全配置下应允许加载");
        });

    Files.writeString(cfg, "bind.address=0.0.0.0\nbind.allow.nonloopback=true\n");
    withProperties(
        Map.of(
            "jfzr.config", cfg.toString(),
            "jfzr.bind.address", "",
            "jfzr.frame.mode", "",
            "jfzr.allowNonLoopbackBind", ""),
        () -> {
          ServerConfig allowedByConfig = ServerConfig.load();
          check(
              "0.0.0.0".equals(allowedByConfig.bindAddress()),
              "显式 bind.allow.nonloopback=true 且安全配置下应允许加载");
        });
  }

  private static void verifyNonLoopbackRejectsUnsafeDebugFlags(Path tempDir) throws Exception {
    Path cfg = tempDir.resolve("nonloopback-unsafe.properties");
    String[] unsafeConfigs =
        new String[] {
          "bind.address=0.0.0.0\nbind.allow.nonloopback=true\nframe.mode=dump\n",
          "bind.address=0.0.0.0\nbind.allow.nonloopback=true\nworldstatus.push.hex=deadbeef\n",
          "bind.address=0.0.0.0\nbind.allow.nonloopback=true\ngateway.auto.advance=true\n",
          "bind.address=0.0.0.0\nbind.allow.nonloopback=true\nhandshake.reply.enabled=true\n",
          "bind.address=0.0.0.0\nbind.allow.nonloopback=true\nworldstatus.reply.enabled=true\n"
        };

    for (String content : unsafeConfigs) {
      Files.writeString(cfg, content);
      withProperties(
          Map.of(
              "jfzr.config", cfg.toString(),
              "jfzr.bind.address", "",
              "jfzr.frame.mode", "",
              "jfzr.allowNonLoopbackBind", "true"),
          () ->
              expectIllegalArgument(
                  ServerConfig::load, "非环回绑定叠加危险调试开关必须拒启: " + content.replace("\n", "; ")));
    }
  }

  private static void verifyEagerValidationForStartupParameters(Path tempDir) throws Exception {
    Path cfg = tempDir.resolve("eager.properties");
    Map<String, String> baseProps =
        Map.of(
            "jfzr.config", cfg.toString(),
            "jfzr.bind.address", "",
            "jfzr.frame.mode", "",
            "jfzr.log.level", "",
            "jfzr.loginbatch.reply.indices", "");

    Files.writeString(cfg, "log.level=VERBOSE\n");
    withProperties(
        baseProps,
        () -> expectIllegalArgument(ServerConfig::load, "非法 log.level=VERBOSE 应在构造期拦截"));

    Files.writeString(cfg, "log.level=debug\n");
    withProperties(
        baseProps,
        () -> {
          ServerConfig loaded = ServerConfig.load();
          check("DEBUG".equals(loaded.logLevel()), "合法小写 log.level=debug 应规范化为大写 DEBUG");
        });

    Files.writeString(cfg, "log.level=WaRn\n");
    withProperties(
        baseProps,
        () -> {
          ServerConfig loaded = ServerConfig.load();
          check("WARN".equals(loaded.logLevel()), "合法混合大小写 log.level=WaRn 应规范化为大写 WARN");
        });

    for (String badIndices : new String[] {"abc", "0", "18", "13,99"}) {
      Files.writeString(cfg, "loginbatch.reply.indices=" + badIndices + "\n");
      withProperties(
          baseProps,
          () ->
              expectIllegalArgument(
                  ServerConfig::load, "非法 loginbatch.reply.indices=" + badIndices + " 应在构造期拦截"));
    }

    withProperties(
        Map.of("jfzr.sectorClearRemainDefault", "-1", "jfzr.sectorClearRemain", ""),
        () ->
            expectIllegalArgument(
                () -> ServerConfig.sectorClearRemain("S1"),
                "负数 jfzr.sectorClearRemainDefault 应拒绝"));

    withProperties(
        Map.of("jfzr.sectorClearRemainDefault", "bad", "jfzr.sectorClearRemain", ""),
        () ->
            expectIllegalArgument(
                () -> ServerConfig.sectorClearRemain("S1"),
                "非整数 jfzr.sectorClearRemainDefault 应拒绝"));

    withProperties(
        Map.of("jfzr.sectorClearRemainDefault", "0", "jfzr.sectorClearRemain", "S1:-3"),
        () ->
            expectIllegalArgument(
                () -> ServerConfig.sectorClearRemain("S1"),
                "负数 jfzr.sectorClearRemain 覆盖值应拒绝"));

    withProperties(
        Map.of("jfzr.sectorClearRemainDefault", "0", "jfzr.sectorClearRemain", "S1:notanint"),
        () ->
            expectIllegalArgument(
                () -> ServerConfig.sectorClearRemain("S1"),
                "非整数 jfzr.sectorClearRemain 覆盖值应拒绝"));

    withProperties(
        Map.of("jfzr.sectorClearRemainDefault", "0", "jfzr.sectorClearRemain", "S1:2"),
        () ->
            check(
                ServerConfig.sectorClearRemain("S1") == 2,
                "合法非负 jfzr.sectorClearRemain 覆盖值应生效"));

    Files.writeString(cfg, "bind.address=127.0.0.1\n");
    for (String badKeep : new String[] {"-1", "0", "1", "65", "abc"}) {
      withProperties(
          Map.of("jfzr.config", cfg.toString(), "jfzr.p9.keep", badKeep),
          () -> {
            expectIllegalArgument(
                Bootstrap::resolveGuardianKeep, "非法 jfzr.p9.keep=" + badKeep + " 应被拦截");
            expectIllegalArgument(
                () -> Bootstrap.main(new String[] {"--schema-only"}),
                "Bootstrap.main 启动期应拦截非法 jfzr.p9.keep=" + badKeep);
          });
    }

    withProperties(
        Map.of("jfzr.p9.keep", "16"),
        () -> check(Bootstrap.resolveGuardianKeep() == 16, "合法 jfzr.p9.keep=16 应放行"));
  }

  private static void verifyPathMaskingInEnvironmentAndImportFresh(Path tempDir) throws Exception {
    Path secretRoot = tempDir.resolve("host-secret-root");
    Path missingRes = secretRoot.resolve("missing-resource");
    Files.createDirectories(missingRes);
    String secretPrefix = tempDir.toAbsolutePath().normalize().toString();

    Path cfg = tempDir.resolve("masking.properties");
    Files.writeString(
        cfg,
        "bind.address=127.0.0.1\n"
            + "resource.root="
            + missingRes.toAbsolutePath()
            + "\n"
            + "db.path="
            + secretRoot.resolve("out.db").toAbsolutePath()
            + "\n");

    withProperties(
        Map.of("jfzr.config", cfg.toString(), "jfzr.resourceRoot", ""),
        () -> {
          ServerConfig config = ServerConfig.load();
          IllegalArgumentException envEx =
              expectIllegalArgument(
                  config::checkLocalEnvironment, "缺少 DBList.xml 时 checkLocalEnvironment 应报错");
          check(
              envEx.getMessage().contains("Common/Database/DBList.xml"),
              "checkLocalEnvironment 错误消息应提示缺少 Common/Database/DBList.xml");
          check(
              !envEx.getMessage().contains(secretPrefix),
              "checkLocalEnvironment 错误消息不得泄露宿主机绝对路径: " + envEx.getMessage());

          IllegalArgumentException missingCatalogEx =
              expectIllegalArgument(
                  () -> ServerEntry.main(new String[] {"--import-sdb"}),
                  "缺少 Common/Database 目录时 importFresh 应报错");
          check(
              !missingCatalogEx.getMessage().contains(secretPrefix),
              "importFresh 缺目录错误消息不得泄露宿主机绝对路径: " + missingCatalogEx.getMessage());
        });

    Files.createDirectories(missingRes.resolve("Common").resolve("Database"));
    withProperties(
        Map.of("jfzr.config", cfg.toString(), "jfzr.resourceRoot", ""),
        () -> {
          try {
            ServerEntry.main(new String[] {"--import-sdb"});
            throw new AssertionError("空目录 importFresh 应抛出 IllegalStateException");
          } catch (IllegalStateException ex) {
            check(
                ex.getMessage() != null && !ex.getMessage().contains(secretPrefix),
                "importFresh 失败异常消息不得泄露 staging 完整绝对路径: " + ex.getMessage());
          }
        });

    Path existingDb = secretRoot.resolve("out.db");
    Files.createDirectories(existingDb.getParent());
    Files.writeString(existingDb, "existing");
    withProperties(
        Map.of("jfzr.config", cfg.toString(), "jfzr.resourceRoot", ""),
        () -> {
          try {
            ServerEntry.main(new String[] {"--import-sdb"});
            throw new AssertionError("目标库已存在时 importFresh 应抛出 FileAlreadyExistsException");
          } catch (FileAlreadyExistsException ex) {
            check(
                ex.getMessage() != null && !ex.getMessage().contains(secretPrefix),
                "importFresh 已存在目标库异常不得泄露宿主机完整绝对路径: " + ex.getMessage());
          }
        });
  }

  private static IllegalArgumentException expectIllegalArgument(
      ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for: " + label);
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && !expected.getMessage().isBlank(),
          "Exception message present for: " + label);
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
