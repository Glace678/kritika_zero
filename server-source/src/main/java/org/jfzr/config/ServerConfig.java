// 【模块职责】解析启动配置及资源路径、回复索引等参数。
// 【上游入口与下游输出】启动层调用 load，读取后的配置提供给监听器和业务组件。
// 【线程模型与不变量】启动时形成配置；访问器不应隐式修改资源文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】改配置字段先核对旧配置加载与有效资源路径。
package org.jfzr.config;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public record ServerConfig(
    String bindAddress,
    int worldStatusPort,
    int gatewayPort,
    int gamePort,
    String databasePath,
    String resourceRoot,
    ServerConfig.FrameMode frameMode,
    int frameDumpLimit,
    String worldName,
    String worldStatusText,
    String advertiseHost,
    String logLevel,
    boolean worldStatusReplyEnabled,
    int worldStatusReplyOp,
    boolean handshakeReplyEnabled,
    boolean loginBatchReplayEnabled,
    String loginBatchReplyIndices,
    boolean autoAdvanceEnabled,
    int autoAdvanceSec,
    int roleListFrom,
    int roleListTo,
    int keepAliveSec,
    boolean keepAliveEnabled,
    String worldStatusPushHex,
    org.jfzr.balance.SoloBalance soloBalance) {
  // Both legacy and newer call sites must resolve one runtime tree.
  public String resourceRoot() {
    String legacy = System.getProperty("jfzr.resourceRoot");
    return legacy == null || legacy.isBlank() ? this.resourceRoot : legacy;
  }

  public String effectiveResourceRoot() {
    return resourceRoot();
  }

  public static ServerConfig load() {
    Properties properties = new Properties();
    String property = System.getProperty("jfzr.config");

    try {
      if (property != null && !property.isBlank()) {
        try (InputStream input = Files.newInputStream(Path.of(property));
            InputStreamReader inputStreamReader =
                new InputStreamReader(input, StandardCharsets.UTF_8); ) {
          properties.load(inputStreamReader);
        }
      } else {
        try (InputStream currentInput =
            ServerConfig.class.getResourceAsStream("/config.properties")) {
          if (currentInput == null) {
            throw new IllegalStateException("classpath \u4e0a\u627e\u4e0d\u5230 config.properties");
          }

          try (InputStreamReader currentInputStreamReader =
              new InputStreamReader(currentInput, StandardCharsets.UTF_8)) {
            properties.load(currentInputStreamReader);
          }
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u52a0\u8f7d\u914d\u7f6e\u5931\u8d25: " + failure.getMessage(), failure);
    }

    return new ServerConfig(
        str(properties, "bind.address", "jfzr.bind.address", "127.0.0.1"),
        integer(properties, "port.worldstatus", "jfzr.port.worldstatus", 39038),
        integer(properties, "port.gateway", "jfzr.port.gateway", 39036),
        integer(properties, "port.game", "jfzr.port.game", 39035),
        str(properties, "db.path", "jfzr.db.path", "data/jfzr.db"),
        str(properties, "resource.root", "jfzr.resource.root", "../Resource"),
        ServerConfig.FrameMode.valueOf(
            str(properties, "frame.mode", "jfzr.frame.mode", "dump").toUpperCase()),
        integer(properties, "frame.dump.limit", "jfzr.frame.dump.limit", 4096),
        str(properties, "world.name", "jfzr.world.name", "\u4e00\u533a"),
        str(properties, "world.status.text", "jfzr.world.status.text", "COMFORTABLE"),
        str(properties, "gateway.advertise.host", "jfzr.gateway.advertise.host", "127.0.0.1"),
        str(properties, "log.level", "jfzr.log.level", "INFO"),
        bool(properties, "worldstatus.reply.enabled", "jfzr.worldstatus.reply.enabled", false),
        hexOrInt(properties, "worldstatus.reply.op", "jfzr.worldstatus.reply.op", 65389),
        bool(properties, "handshake.reply.enabled", "jfzr.handshake.reply.enabled", false),
        bool(properties, "loginbatch.replay.enabled", "jfzr.loginbatch.replay.enabled", false),
        str(properties, "loginbatch.reply.indices", "jfzr.loginbatch.reply.indices", "13"),
        bool(properties, "gateway.auto.advance", "jfzr.gateway.auto.advance", false),
        integer(properties, "gateway.auto.advance.sec", "jfzr.gateway.auto.advance.sec", 6),
        integer(properties, "game.rolelist.from", "jfzr.game.rolelist.from", 8),
        integer(properties, "game.rolelist.to", "jfzr.game.rolelist.to", 30),
        integer(properties, "keepalive.sec", "jfzr.keepalive.sec", 15),
        bool(properties, "keepalive.enabled", "jfzr.keepalive.enabled", true),
        str(properties, "worldstatus.push.hex", "jfzr.worldstatus.push.hex", ""),
        org.jfzr.balance.SoloBalance.from(properties));
  }

  public List<Integer> replyIndices() {
    ArrayList<Integer> indices = new ArrayList<>();
    if (loginBatchReplyIndices == null || loginBatchReplyIndices.isBlank()) {
      return indices;
    }

    for (String entry : loginBatchReplyIndices.split(",")) {
      if (entry.isBlank()) {
        continue;
      }

      int index;
      try {
        index = Integer.parseInt(entry.strip());
      } catch (NumberFormatException ex) {
        throw new IllegalArgumentException("Invalid loginbatch.reply.indices", ex);
      }
      if (index < 1 || index > 17) {
        throw new IllegalArgumentException("loginbatch.reply.indices must be between 1 and 17");
      }

      indices.add(index);
    }
    return indices;
  }

  public static int sectorClearRemain(String sectorKey) {
    int fallback = Integer.getInteger("jfzr.sectorClearRemainDefault", 0);
    String overrides = System.getProperty("jfzr.sectorClearRemain", "");
    if (sectorKey == null || sectorKey.isBlank() || overrides == null) {
      return fallback;
    }

    for (String entry : overrides.split(",")) {
      int separator = entry.indexOf(':');
      if (separator <= 0
          || !entry.substring(0, separator).trim().equalsIgnoreCase(sectorKey.trim())) {
        continue;
      }
      // The first matching override wins, even if malformed.
      try {
        return Integer.parseInt(entry.substring(separator + 1).trim());
      } catch (NumberFormatException malformed) {
        return fallback;
      }
    }
    return fallback;
  }

  private static String str(
      Properties properties, String strKey, String inputStrKey, String localStrKey) {
    String property = System.getProperty(inputStrKey);
    if (property != null && !property.isBlank()) {
      return property.trim();
    } else {
      property = properties.getProperty(strKey);
      return property != null && !property.isBlank() ? property.trim() : localStrKey;
    }
  }

  private static int integer(
      Properties properties, String integerKey, String inputIntegerKey, int integerIndex) {
    return Integer.parseInt(
        str(properties, integerKey, inputIntegerKey, String.valueOf(integerIndex)));
  }

  private static boolean bool(
      Properties properties, String boolKey, String inputBoolKey, boolean enabled) {
    return Boolean.parseBoolean(str(properties, boolKey, inputBoolKey, String.valueOf(enabled)));
  }

  private static int hexOrInt(
      Properties properties, String hexOrIntKey, String inputHexOrIntKey, int hexOrIntIndex) {
    String currentStr =
        str(properties, hexOrIntKey, inputHexOrIntKey, "0x" + Integer.toHexString(hexOrIntIndex));
    return !currentStr.startsWith("0x") && !currentStr.startsWith("0X")
        ? Integer.parseInt(currentStr)
        : Integer.parseInt(currentStr.substring(2), 16);
  }

  public static enum FrameMode {
    DUMP,
    FRAMED;

    private FrameMode() {}
  }

  /** Check the configured resource root and temporarily reserve each local port before boot. */
  public void checkLocalEnvironment() throws java.io.IOException {
    if (!java.nio.file.Files.isRegularFile(
        java.nio.file.Path.of(resourceRoot(), "Common", "Database", "DBList.xml"))) {
      throw new IllegalArgumentException(
          "Resource root does not contain Common/Database/DBList.xml: " + resourceRoot());
    }
    java.util.Set<Integer> checkedPorts = new java.util.HashSet<>();
    for (int port : new int[] {worldStatusPort(), gatewayPort(), gamePort()}) {
      if (port < 1 || port > 65535 || !checkedPorts.add(port)) {
        throw new IllegalArgumentException(
            "Ports must be distinct and between 1 and 65535: " + port);
      }
      try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
        socket.setReuseAddress(false);
        socket.bind(new java.net.InetSocketAddress(bindAddress(), port));
      } catch (java.io.IOException ioException) {
        throw new java.io.IOException(
            "Cannot listen on "
                + bindAddress()
                + ":"
                + port
                + "; stop the other server or choose different ports",
            ioException);
      }
    }
  }
}
