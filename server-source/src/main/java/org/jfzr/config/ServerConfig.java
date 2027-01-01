// 【模块职责】解析启动配置及资源路径、回复索引等参数。
// 【上游入口与下游输出】启动层调用 load，读取后的配置提供给监听器和业务组件。
// 【线程模型与不变量】启动时形成配置；访问器不应隐式修改资源文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】改配置字段先核对旧配置加载与有效资源路径。
package org.jfzr.config;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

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
  private static final Set<String> VALID_LOG_LEVELS =
      Set.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");
  private static final ThreadLocal<Boolean> LOAD_ALLOW_NON_LOOPBACK = new ThreadLocal<>();
  private static final long MAX_CONFIG_BYTES = 1_048_576L;
  private static final String ALLOW_NON_LOOPBACK_PROP = "jfzr.allowNonLoopbackBind";
  private static final Set<String> ALLOWED_LOG_LEVELS = VALID_LOG_LEVELS;
  private static final int MAX_HEX_PAYLOAD_CHARS = 8192;
  private static final int MAX_PATH_CHARS = 4096;
  private static final int MAX_WORLD_TEXT_CHARS = 128;

  public ServerConfig {
    validatePorts(worldStatusPort, gatewayPort, gamePort);
    requireRange("frame.dump.limit", frameDumpLimit, 0, 16_777_216);
    requireRange("gateway.auto.advance.sec", autoAdvanceSec, 1, 3600);
    requireRange("keepalive.sec", keepAliveSec, 1, 3600);
    validateRoleListRange(roleListFrom, roleListTo);
    requireRange("worldstatus.reply.op", worldStatusReplyOp, 0, 0xFFFF);
    validateHostToken("bind.address", bindAddress);
    validateHostToken("gateway.advertise.host", advertiseHost);
    validatePathToken("db.path", databasePath);
    validatePathToken("resource.root", resourceRoot);
    validateDisplayText("world.name", worldName, MAX_WORLD_TEXT_CHARS);
    validateDisplayText("world.status.text", worldStatusText, MAX_WORLD_TEXT_CHARS);
    logLevel = validateLogLevel(logLevel);
    validateReplyIndices(loginBatchReplyIndices);
    validateHexPayload("worldstatus.push.hex", worldStatusPushHex);
    if (frameMode == null) {
      throw new IllegalArgumentException("frame.mode must not be null");
    }
    if (soloBalance == null) {
      throw new IllegalArgumentException("solo.balance must not be null");
    }
    validateNonLoopbackPolicy(
        bindAddress,
        frameMode,
        worldStatusPushHex,
        autoAdvanceEnabled,
        handshakeReplyEnabled,
        worldStatusReplyEnabled);
  }

  // Both legacy and newer call sites must resolve one runtime tree.
  public String resourceRoot() {
    String legacy = System.getProperty("jfzr.resourceRoot");
    if (legacy == null || legacy.isEmpty()) {
      return this.resourceRoot;
    }
    if (hasControlChars(legacy)) {
      throw new IllegalArgumentException(
          "jfzr.resourceRoot must not contain control characters");
    }
    if (legacy.isBlank()) {
      return this.resourceRoot;
    }
    validatePathToken("jfzr.resourceRoot", legacy);
    return legacy;
  }

  public String effectiveResourceRoot() {
    return resourceRoot();
  }

  public static final String PROP_HTTP_MAX_REQ_TIME = "sun.net.httpserver.maxReqTime";
  public static final String PROP_HTTP_MAX_RSP_TIME = "sun.net.httpserver.maxRspTime";
  public static final String PROP_HTTP_MAX_CONNECTIONS = "jdk.httpserver.maxConnections";
  public static final String DEFAULT_HTTP_MAX_REQ_TIME = "5";
  public static final String DEFAULT_HTTP_MAX_RSP_TIME = "600";
  public static final String DEFAULT_HTTP_MAX_CONNECTIONS = "128";
  private static volatile boolean httpServerDefaultsApplied;

  static {
    ensureHttpServerDefaults();
  }

  public static void ensureHttpServerDefaults() {
    setPropertyIfBlank(PROP_HTTP_MAX_REQ_TIME, DEFAULT_HTTP_MAX_REQ_TIME);
    setPropertyIfBlank(PROP_HTTP_MAX_RSP_TIME, DEFAULT_HTTP_MAX_RSP_TIME);
    setPropertyIfBlank(PROP_HTTP_MAX_CONNECTIONS, DEFAULT_HTTP_MAX_CONNECTIONS);
    httpServerDefaultsApplied = true;
  }

  public static boolean isHttpServerDefaultsApplied() {
    return httpServerDefaultsApplied;
  }

  private static void setPropertyIfBlank(String key, String defaultValue) {
    String current = System.getProperty(key);
    if (current == null || current.isBlank()) {
      System.setProperty(key, defaultValue);
    }
  }

  public static ServerConfig load() {
    ensureHttpServerDefaults();
    Properties properties = new Properties();
    String property = System.getProperty("jfzr.config");

    boolean hasExternalConfig = false;
    if (property != null && !property.isEmpty()) {
      if (hasControlChars(property)) {
        throw new IllegalArgumentException("jfzr.config must not contain control characters");
      }
      hasExternalConfig = !property.isBlank();
    }

    try {
      if (hasExternalConfig) {
        validatePathToken("jfzr.config", property);
        loadExternalProperties(Path.of(property), properties);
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
    } catch (IllegalArgumentException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u52a0\u8f7d\u914d\u7f6e\u5931\u8d25: " + failure.getClass().getSimpleName(), failure);
    }

    boolean allowNonLoopback =
        bool(properties, "bind.allow.nonloopback", "jfzr.allowNonLoopbackBind", false);
    LOAD_ALLOW_NON_LOOPBACK.set(allowNonLoopback);
    try {
      return new ServerConfig(
          str(properties, "bind.address", "jfzr.bind.address", "127.0.0.1"),
          integer(properties, "port.worldstatus", "jfzr.port.worldstatus", 39038),
          integer(properties, "port.gateway", "jfzr.port.gateway", 39036),
          integer(properties, "port.game", "jfzr.port.game", 39035),
          str(properties, "db.path", "jfzr.db.path", "data/jfzr.db"),
          str(properties, "resource.root", "jfzr.resource.root", "../Resource"),
          ServerConfig.FrameMode.valueOf(
              str(properties, "frame.mode", "jfzr.frame.mode", "framed")
                  .toUpperCase(Locale.ROOT)),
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
    } finally {
      LOAD_ALLOW_NON_LOOPBACK.remove();
    }
  }

  public List<Integer> replyIndices() {
    return parseReplyIndices(loginBatchReplyIndices);
  }

  private static List<Integer> parseReplyIndices(String rawIndices) {
    ArrayList<Integer> indices = new ArrayList<>();
    if (rawIndices == null || rawIndices.isBlank()) {
      return indices;
    }

    for (String entry : rawIndices.split(",")) {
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

  private static void loadExternalProperties(Path configPath, Properties properties)
      throws IOException {
    Path normalized = configPath.toAbsolutePath().normalize();
    validateNoSymlinkAncestors(normalized);
    BasicFileAttributes attrs =
        Files.readAttributes(normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
      throw new IllegalArgumentException("config_file_must_be_regular_file");
    }
    if (attrs.size() > MAX_CONFIG_BYTES) {
      throw new IllegalArgumentException("config_file_too_large");
    }
    byte[] rawBytes;
    try (InputStream input = Files.newInputStream(normalized, LinkOption.NOFOLLOW_LINKS)) {
      rawBytes = readBoundedConfigBytes(input);
    }
    try (InputStreamReader reader =
        new InputStreamReader(new ByteArrayInputStream(rawBytes), StandardCharsets.UTF_8)) {
      properties.load(reader);
    }
  }

  private static void validateNoSymlinkAncestors(Path normalizedTarget) {
    Path parent = normalizedTarget.getParent();
    if (parent == null || parent.getRoot() == null) {
      throw new IllegalArgumentException("config_path_ancestor_unsafe");
    }
    Path cursor = parent.getRoot();
    for (Path part : parent) {
      cursor = cursor.resolve(part);
      if (Files.isSymbolicLink(cursor)) {
        throw new IllegalArgumentException("config_path_symlink_ancestor_forbidden");
      }
      if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)
          && !Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) {
        throw new IllegalArgumentException("config_path_ancestor_unsafe");
      }
    }
  }

  private static byte[] readBoundedConfigBytes(InputStream input) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
    byte[] buffer = new byte[4096];
    long total = 0L;
    while (true) {
      int read = input.read(buffer);
      if (read < 0) {
        return out.toByteArray();
      }
      total += read;
      if (total > MAX_CONFIG_BYTES) {
        throw new IllegalArgumentException("config_file_too_large");
      }
      out.write(buffer, 0, read);
    }
  }

  public static int sectorClearRemain(String sectorKey) {
    int fallback =
        parseNonNegativeInt(
            System.getProperty("jfzr.sectorClearRemainDefault"),
            0,
            "jfzr.sectorClearRemainDefault");
    String overrides = System.getProperty("jfzr.sectorClearRemain", "");
    if (sectorKey == null || sectorKey.isBlank() || overrides == null || overrides.isBlank()) {
      return fallback;
    }

    for (String entry : overrides.split(",")) {
      int separator = entry.indexOf(':');
      if (separator <= 0
          || !entry.substring(0, separator).trim().equalsIgnoreCase(sectorKey.trim())) {
        continue;
      }
      return parseNonNegativeInt(
          entry.substring(separator + 1), -1, "jfzr.sectorClearRemain");
    }
    return fallback;
  }

  private static int parseNonNegativeInt(String raw, int defaultValue, String keyName) {
    if (raw == null || raw.isBlank()) {
      if (defaultValue >= 0) {
        return defaultValue;
      }
      throw new IllegalArgumentException(keyName + " must be a non-negative integer");
    }
    int parsed;
    try {
      parsed = Integer.parseInt(raw.trim());
    } catch (NumberFormatException ex) {
      throw new IllegalArgumentException(keyName + " must be a non-negative integer", ex);
    }
    if (parsed < 0) {
      throw new IllegalArgumentException(keyName + " must be >= 0, got " + parsed);
    }
    return parsed;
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
    String value = str(properties, boolKey, inputBoolKey, String.valueOf(enabled));
    if ("true".equalsIgnoreCase(value)) {
      return true;
    }
    if ("false".equalsIgnoreCase(value)) {
      return false;
    }
    throw new IllegalArgumentException("Invalid boolean for " + boolKey);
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

  public String maskedSummary() {
    String pushSummary = "<empty>";
    if (worldStatusPushHex != null && !worldStatusPushHex.isEmpty()) {
      pushSummary = "<redacted:" + (worldStatusPushHex.length() / 2) + " bytes>";
    }
    return "ServerConfig["
        + "bindAddress=" + bindAddress
        + ", worldStatusPort=" + worldStatusPort
        + ", gatewayPort=" + gatewayPort
        + ", gamePort=" + gamePort
        + ", databasePath=<redacted>"
        + ", resourceRoot=<redacted>"
        + ", frameMode=" + frameMode
        + ", frameDumpLimit=" + frameDumpLimit
        + ", logLevel=" + logLevel
        + ", keepAliveEnabled=" + keepAliveEnabled
        + ", keepAliveSec=" + keepAliveSec
        + ", autoAdvanceEnabled=" + autoAdvanceEnabled
        + ", autoAdvanceSec=" + autoAdvanceSec
        + ", roleList=" + roleListFrom + ".." + roleListTo
        + ", worldStatusPushHex=" + pushSummary
        + "]";
  }

  @Override
  public String toString() {
    return maskedSummary();
  }

  private int[] servicePorts() {
    return new int[] {worldStatusPort, gatewayPort, gamePort};
  }

  private static void validatePorts(int worldStatusPort, int gatewayPort, int gamePort) {
    requireRange("port.worldstatus", worldStatusPort, 1, 65535);
    requireRange("port.gateway", gatewayPort, 1, 65535);
    requireRange("port.game", gamePort, 1, 65535);
    if (worldStatusPort == gatewayPort
        || worldStatusPort == gamePort
        || gatewayPort == gamePort) {
      throw new IllegalArgumentException(
          "Ports must be distinct: worldStatusPort="
              + worldStatusPort
              + ", gatewayPort="
              + gatewayPort
              + ", gamePort="
              + gamePort);
    }
  }

  private static void requireRange(String name, int value, int min, int max) {
    if (value < min || value > max) {
      throw new IllegalArgumentException(
          name + " must be between " + min + " and " + max + ", got " + value);
    }
  }

  private static void validateRoleListRange(int from, int to) {
    requireRange("game.rolelist.from", from, 1, 64);
    requireRange("game.rolelist.to", to, 1, 64);
    if (from > to) {
      throw new IllegalArgumentException(
          "game.rolelist.from (" + from + ") must be <= game.rolelist.to (" + to + ")");
    }
  }

  private static void validateHostToken(String name, String value) {
    if (value == null || value.isEmpty()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
        throw new IllegalArgumentException(
            name + " must not contain whitespace or control characters");
      }
    }
  }

  private static void validatePathToken(String name, String value) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    if (value.length() > MAX_PATH_CHARS) {
      throw new IllegalArgumentException(name + " exceeds max length " + MAX_PATH_CHARS);
    }
    if (hasControlChars(value)) {
      throw new IllegalArgumentException(name + " must not contain control characters");
    }
  }

  private static void validateDisplayText(String name, String value, int maxLength) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    if (value.length() > maxLength) {
      throw new IllegalArgumentException(name + " exceeds max length " + maxLength);
    }
    if (hasControlChars(value)) {
      throw new IllegalArgumentException(
          name + " must not contain line breaks or control characters");
    }
  }

  private static boolean hasControlChars(String value) {
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch < 0x20 || ch == 0x7F || Character.isISOControl(ch)) {
        return true;
      }
    }
    return false;
  }

  private static String validateLogLevel(String value) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("log.level must not be blank");
    }
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (Character.isWhitespace(ch) || Character.isISOControl(ch)) {
        throw new IllegalArgumentException(
            "log.level must not contain whitespace or control characters");
      }
    }
    String normalized = value.toUpperCase(Locale.ROOT);
    if (!ALLOWED_LOG_LEVELS.contains(normalized)) {
      throw new IllegalArgumentException("Unsupported log.level: " + normalized);
    }
    return normalized;
  }

  private static void validateReplyIndices(String rawIndices) {
    parseReplyIndices(rawIndices);
  }

  private static void validateHexPayload(String name, String hex) {
    if (hex == null || hex.isEmpty()) {
      return;
    }
    if (hex.length() > MAX_HEX_PAYLOAD_CHARS) {
      throw new IllegalArgumentException(
          name + " exceeds max length " + MAX_HEX_PAYLOAD_CHARS);
    }
    if ((hex.length() % 2) != 0) {
      throw new IllegalArgumentException(name + " must have even length");
    }
    for (int i = 0; i < hex.length(); i++) {
      if (!isHexDigit(hex.charAt(i))) {
        throw new IllegalArgumentException(name + " must contain only hexadecimal characters");
      }
    }
  }

  private static boolean isHexDigit(char ch) {
    return (ch >= '0' && ch <= '9')
        || (ch >= 'a' && ch <= 'f')
        || (ch >= 'A' && ch <= 'F');
  }

  public static boolean isLoopbackHost(String host) {
    if (host == null || host.isBlank()) {
      return false;
    }
    String normalized = host.trim();
    if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() > 2) {
      normalized = normalized.substring(1, normalized.length() - 1).trim();
    }
    if ("127.0.0.1".equals(normalized)
        || "::1".equals(normalized)
        || "localhost".equalsIgnoreCase(normalized)) {
      return true;
    }
    if ("0.0.0.0".equals(normalized)
        || "::".equals(normalized)
        || "0:0:0:0:0:0:0:0".equals(normalized)
        || "*".equals(normalized)) {
      return false;
    }
    try {
      InetAddress address = InetAddress.getByName(normalized);
      return !address.isAnyLocalAddress() && address.isLoopbackAddress();
    } catch (UnknownHostException ex) {
      return false;
    }
  }

  private static void validateNonLoopbackPolicy(
      String bindAddress,
      FrameMode frameMode,
      String worldStatusPushHex,
      boolean autoAdvanceEnabled,
      boolean handshakeReplyEnabled,
      boolean worldStatusReplyEnabled) {
    if (isLoopbackHost(bindAddress)) {
      return;
    }
    if (!isNonLoopbackBindAllowed()) {
      throw new IllegalArgumentException(
          "Non-loopback bind.address ("
              + bindAddress
              + ") requires -Djfzr.allowNonLoopbackBind=true or bind.allow.nonloopback=true");
    }
    if (frameMode != FrameMode.FRAMED) {
      throw new IllegalArgumentException(
          "Non-loopback bind requires frame.mode=FRAMED, got " + frameMode);
    }
    if ((worldStatusPushHex != null && !worldStatusPushHex.isEmpty())
        || autoAdvanceEnabled
        || handshakeReplyEnabled
        || worldStatusReplyEnabled) {
      throw new IllegalArgumentException(
          "Non-loopback bind requires debug switches disabled (worldstatus.push.hex empty, "
              + "gateway.auto.advance=false, handshake.reply.enabled=false, "
              + "worldstatus.reply.enabled=false)");
    }
  }

  private static boolean isNonLoopbackBindAllowed() {
    Boolean fromLoad = LOAD_ALLOW_NON_LOOPBACK.get();
    if (fromLoad != null) {
      return fromLoad;
    }
    String raw = System.getProperty("jfzr.allowNonLoopbackBind");
    return raw != null && "true".equalsIgnoreCase(raw.trim());
  }

  /** Check the configured resource root and temporarily reserve each local port before boot. */
  public void checkLocalEnvironment() throws java.io.IOException {
    if (!java.nio.file.Files.isRegularFile(
        java.nio.file.Path.of(resourceRoot(), "Common", "Database", "DBList.xml"))) {
      throw new IllegalArgumentException(
          "Configured resourceRoot (<redacted>) does not contain Common/Database/DBList.xml");
    }
    for (int port : servicePorts()) {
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
