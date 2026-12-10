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
  org.jfzr.balance.SoloBalance soloBalance
) {
  // Both legacy and newer call sites must resolve one runtime tree.
  public String resourceRoot() {
    String legacy = System.getProperty("jfzr.resourceRoot");
    return legacy == null || legacy.isBlank() ? this.resourceRoot : legacy;
  }

  public String effectiveResourceRoot() {
    return resourceRoot();
  }

  public static ServerConfig load() {
    Properties var0 = new Properties();
    String var1 = System.getProperty("jfzr.config");

    try {
      if (var1 != null && !var1.isBlank()) {
        try (
          InputStream var15 = Files.newInputStream(Path.of(var1));
          InputStreamReader var16 = new InputStreamReader(var15, StandardCharsets.UTF_8);
        ) {
          var0.load(var16);
        }
      } else {
        try (InputStream var2 = ServerConfig.class.getResourceAsStream("/config.properties")) {
          if (var2 == null) {
            throw new IllegalStateException("classpath \u4e0a\u627e\u4e0d\u5230 config.properties");
          }

          try (InputStreamReader var3 = new InputStreamReader(var2, StandardCharsets.UTF_8)) {
            var0.load(var3);
          }
        }
      }
    } catch (Exception var14) {
      throw new IllegalStateException("\u52a0\u8f7d\u914d\u7f6e\u5931\u8d25: " + var14.getMessage(), var14);
    }

    return new ServerConfig(
      str(var0, "bind.address", "jfzr.bind.address", "127.0.0.1"),
      integer(var0, "port.worldstatus", "jfzr.port.worldstatus", 39038),
      integer(var0, "port.gateway", "jfzr.port.gateway", 39036),
      integer(var0, "port.game", "jfzr.port.game", 39035),
      str(var0, "db.path", "jfzr.db.path", "data/jfzr.db"),
      str(var0, "resource.root", "jfzr.resource.root", "../Resource"),
      ServerConfig.FrameMode.valueOf(str(var0, "frame.mode", "jfzr.frame.mode", "dump").toUpperCase()),
      integer(var0, "frame.dump.limit", "jfzr.frame.dump.limit", 4096),
      str(var0, "world.name", "jfzr.world.name", "\u4e00\u533a"),
      str(var0, "world.status.text", "jfzr.world.status.text", "COMFORTABLE"),
      str(var0, "gateway.advertise.host", "jfzr.gateway.advertise.host", "127.0.0.1"),
      str(var0, "log.level", "jfzr.log.level", "INFO"),
      bool(var0, "worldstatus.reply.enabled", "jfzr.worldstatus.reply.enabled", false),
      hexOrInt(var0, "worldstatus.reply.op", "jfzr.worldstatus.reply.op", 65389),
      bool(var0, "handshake.reply.enabled", "jfzr.handshake.reply.enabled", false),
      bool(var0, "loginbatch.replay.enabled", "jfzr.loginbatch.replay.enabled", false),
      str(var0, "loginbatch.reply.indices", "jfzr.loginbatch.reply.indices", "13"),
      bool(var0, "gateway.auto.advance", "jfzr.gateway.auto.advance", false),
      integer(var0, "gateway.auto.advance.sec", "jfzr.gateway.auto.advance.sec", 6),
      integer(var0, "game.rolelist.from", "jfzr.game.rolelist.from", 8),
      integer(var0, "game.rolelist.to", "jfzr.game.rolelist.to", 30),
      integer(var0, "keepalive.sec", "jfzr.keepalive.sec", 15),
      bool(var0, "keepalive.enabled", "jfzr.keepalive.enabled", true),
      str(var0, "worldstatus.push.hex", "jfzr.worldstatus.push.hex", ""),
      org.jfzr.balance.SoloBalance.from(var0)
    );
  }

  public List<Integer> replyIndices() {
    ArrayList<Integer> indices = new ArrayList<>();
    if (loginBatchReplyIndices == null || loginBatchReplyIndices.isBlank()) return indices;
    for (String entry : loginBatchReplyIndices.split(",")) {
      if (entry.isBlank()) continue;
      int index;
      try { index = Integer.parseInt(entry.strip()); }
      catch (NumberFormatException ex) { throw new IllegalArgumentException("Invalid loginbatch.reply.indices", ex); }
      if (index < 1 || index > 17) throw new IllegalArgumentException("loginbatch.reply.indices must be between 1 and 17");
      indices.add(index);
    }
    return indices;
  }

  public static int sectorClearRemain(String var0) {
    int var1 = Integer.getInteger("jfzr.sectorClearRemainDefault", 0);
    String var2 = System.getProperty("jfzr.sectorClearRemain", "");
    if (var0 != null && !var0.isBlank() && var2 != null) {
      for (String var6 : var2.split(",")) {
        int var7 = var6.indexOf(58);
        if (var7 > 0 && var6.substring(0, var7).trim().equalsIgnoreCase(var0.trim())) {
          try {
            return Integer.parseInt(var6.substring(var7 + 1).trim());
          } catch (NumberFormatException var9) {
            return var1;
          }
        }
      }

      return var1;
    } else {
      return var1;
    }
  }

  private static String str(Properties var0, String var1, String var2, String var3) {
    String var4 = System.getProperty(var2);
    if (var4 != null && !var4.isBlank()) {
      return var4.trim();
    } else {
      var4 = var0.getProperty(var1);
      return var4 != null && !var4.isBlank() ? var4.trim() : var3;
    }
  }

  private static int integer(Properties var0, String var1, String var2, int var3) {
    return Integer.parseInt(str(var0, var1, var2, String.valueOf(var3)));
  }

  private static boolean bool(Properties var0, String var1, String var2, boolean var3) {
    return Boolean.parseBoolean(str(var0, var1, var2, String.valueOf(var3)));
  }

  private static int hexOrInt(Properties var0, String var1, String var2, int var3) {
    String var4 = str(var0, var1, var2, "0x" + Integer.toHexString(var3));
    return !var4.startsWith("0x") && !var4.startsWith("0X") ? Integer.parseInt(var4) : Integer.parseInt(var4.substring(2), 16);
  }

  public static enum FrameMode {
    DUMP,
    FRAMED;

    private FrameMode() {
    }
  }
}
