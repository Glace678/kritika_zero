package org.jfzr.launcher;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jfzr.game.GameContext;
import org.slf4j.LoggerFactory;

public final class LauncherApi implements AutoCloseable {
  private static volatile LauncherApi active;
  private final HttpServer server;
  private final ExecutorService executor = Executors.newFixedThreadPool(4);
  private final GameContext ctx;
  private final String secret;
  private final ConcurrentMap<String, LauncherApi.Credential> sessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, LauncherApi.Credential> tickets = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> localLaunches = new ConcurrentHashMap<>();

  public LauncherApi(GameContext var1) throws Exception {
    this.ctx = var1;
    this.secret = Files.readString(Path.of(System.getProperty("jfzr.launcher.key", "data/launcher.key"))).trim();
    if (this.secret.length() < 40) {
      throw new IllegalStateException("Invalid launcher control key");
    } else {
      this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.getInteger("jfzr.launcher.port", 39039)), 8);
      this.server.setExecutor(this.executor);
      this.server.createContext("/api/", this::handle);
      active = this;
      this.server.start();
    }
  }

  public static boolean accept(String var0, String var1) {
    LauncherApi var2 = active;
    if (var2 == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    } else {
      String key = var1.replace("\u0000", "");
      LauncherApi.Credential var3 = var2.tickets.get(key);
      if (var3 != null && var3.expires() > System.currentTimeMillis() && var3.account().equals(var0)
          && var2.tickets.remove(key, var3)) {
        var2.localLaunches.remove(var0, key);

        try {
          return var2.accountsEnabled(var0);
        } catch (Exception var5) {
          return false;
        }
      } else {
        return false;
      }
    }
  }

  public static boolean acceptNativeLogon(String var0, String var1, boolean var2) {
    LauncherApi var3 = active;
    if (var3 == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    } else if (!var1.isEmpty()) {
      return accept(var0, var1);
    } else if (!var2) {
      return false;
    } else {
      String var4 = var3.localLaunches.remove(var0);
      return var4 != null && accept(var0, var4);
    }
  }

  private String issue(ConcurrentMap<String, LauncherApi.Credential> var1, String var2, long var3) {
    long var5 = System.currentTimeMillis();
    var1.entrySet().removeIf(var2x -> ((LauncherApi.Credential)var2x.getValue()).expires() < var5);
    if (var1.size() > 4096) {
      throw new IllegalArgumentException("\u767b\u5f55\u8bf7\u6c42\u8fc7\u591a\uff0c\u8bf7\u7a0d\u540e\u91cd\u8bd5");
    } else {
      byte[] var7 = new byte[32];
      new SecureRandom().nextBytes(var7);
      String var8 = HexFormat.of().formatHex(var7);
      var1.put(var8, new LauncherApi.Credential(var2, var5 + var3));
      return var8;
    }
  }

  private void handle(HttpExchange var1) {
    try {
      try {
        String var2 = var1.getRequestURI().getPath();
        if (var1.getRequestHeaders().containsKey("Origin")) {
          reply(var1, 403, "error", "\u62d2\u7edd\u6d4f\u89c8\u5668\u8de8\u7ad9\u8bf7\u6c42");
          return;
        }

        if (!MessageDigest.isEqual(
          this.secret.getBytes(StandardCharsets.UTF_8),
          Objects.toString(var1.getRequestHeaders().getFirst("X-JFZR-Control"), "").getBytes(StandardCharsets.UTF_8)
        )) {
          reply(var1, 403, "error", "\u542f\u52a8\u5668\u51ed\u636e\u65e0\u6548");
          return;
        }

        if (var2.equals("/api/status") && var1.getRequestMethod().equals("GET")) {
          try (Connection var27 = this.ctx.database().open()) {
            reply(var1, 200, "status", "ready", "multiplier", ExperiencePolicy.get(var27), "pid", ProcessHandle.current().pid());
            return;
          }
        }

        if (!var1.getRequestMethod().equals("POST")) {
          reply(var1, 405, "error", "\u9700\u8981 POST \u8bf7\u6c42");
          return;
        }

        byte[] var3 = var1.getRequestBody().readNBytes(4097);
        if (var3.length > 4096) {
          reply(var1, 413, "error", "\u8bf7\u6c42\u8fc7\u5927");
          return;
        }

        HashMap<String, String> var4 = new HashMap<>();

        for (String var8 : new String(var3, StandardCharsets.UTF_8).split("&")) {
          String[] var9 = var8.split("=", 2);
          if (var9.length == 2) {
            var4.put(URLDecoder.decode(var9[0], StandardCharsets.UTF_8), URLDecoder.decode(var9[1], StandardCharsets.UTF_8));
          }
        }

        LauncherAccounts var28 = new LauncherAccounts(this.ctx.database());
        switch (var2) {
          case "/api/register":
            var28.register(var4.getOrDefault("account", ""), var4.getOrDefault("password", ""));
            reply(var1, 200, "message", "\u6ce8\u518c\u6210\u529f\uff0c\u8bf7\u767b\u5f55");
            return;
          case "/api/login":
            String var32 = var4.getOrDefault("account", "");
            if (var28.authenticate(var32, var4.getOrDefault("password", ""))) {
              reply(var1, 200, "session", this.issue(this.sessions, var32, 86400000L), "account", var32);
              return;
            }

            reply(var1, 401, "error", "\u8d26\u53f7\u6216\u5bc6\u7801\u9519\u8bef\uff0c\u6216\u8d26\u53f7\u5df2\u505c\u7528");
            return;
          case "/api/ticket":
            LauncherApi.Credential var31 = this.sessions.get(var4.getOrDefault("session", ""));
            if (var31 != null && var31.expires() >= System.currentTimeMillis() && this.accountsEnabled(var31.account())) {
              String var34 = this.issue(this.tickets, var31.account(), 300000L);
              this.localLaunches.entrySet().removeIf(var1x -> !this.tickets.containsKey(var1x.getValue()));
              String var10 = this.localLaunches.put(var31.account(), var34);
              if (var10 != null) {
                this.tickets.remove(var10);
              }

              reply(var1, 200, "ticket", var34);
              return;
            }

            reply(var1, 401, "error", "\u767b\u5f55\u5df2\u8fc7\u671f\uff0c\u8bf7\u91cd\u65b0\u767b\u5f55");
            return;
          case "/api/experience":
            int var30 = Integer.parseInt(var4.getOrDefault("multiplier", "0"));

            try (Connection var33 = this.ctx.database().open()) {
              ExperiencePolicy.set(var33, var30);
            }

            reply(var1, 200, "multiplier", var30);
            return;
          case "/api/shutdown":
            reply(var1, 200, "message", "\u670d\u52a1\u7aef\u6b63\u5728\u5173\u95ed");
            Thread.ofPlatform().start(() -> {
              try {
                Thread.sleep(250L);
              } catch (InterruptedException var1x) {
              }

              System.exit(0);
            });
            return;
          default:
            reply(var1, 404, "error", "\u63a5\u53e3\u4e0d\u5b58\u5728");
        }
      } catch (IllegalArgumentException var24) {
        safeReply(var1, 400, var24.getMessage());
      } catch (Exception var25) {
        LoggerFactory.getLogger(LauncherApi.class).error("Launcher API failed", var25);
        safeReply(var1, 500, "\u670d\u52a1\u7aef\u64cd\u4f5c\u5931\u8d25\uff0c\u8bf7\u67e5\u770b\u65e5\u5fd7");
      }
    } finally {
      var1.close();
    }
  }

  private boolean accountsEnabled(String var1) throws Exception {
    boolean var5;
    try (
      Connection var2 = this.ctx.database().open();
      PreparedStatement var3 = var2.prepareStatement("SELECT banned FROM account WHERE login=?");
    ) {
      var3.setString(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        var5 = var4.next() && var4.getInt(1) == 0;
      }
    }

    return var5;
  }

  private static String quote(String var0) {
    StringBuilder var1 = new StringBuilder("\"");

    for (char var5 : var0.toCharArray()) {
      switch (var5) {
        case '\t':
          var1.append("\\t");
          break;
        case '\n':
          var1.append("\\n");
          break;
        case '\r':
          var1.append("\\r");
          break;
        case '"':
          var1.append("\\\"");
          break;
        case '\\':
          var1.append("\\\\");
          break;
        default:
          if (var5 < ' ') {
            var1.append(String.format("\\u%04x", Integer.valueOf(var5)));
          } else {
            var1.append(var5);
          }
      }
    }

    return var1.append('"').toString();
  }

  private static void reply(HttpExchange var0, int var1, Object... var2) throws Exception {
    StringJoiner var3 = new StringJoiner(",", "{", "}");

    for (byte var4 = 0; var4 < var2.length; var4 += 2) {
      var3.add(quote(var2[var4].toString()) + ":" + (var2[var4 + 1] instanceof Number ? var2[var4 + 1] : quote(var2[var4 + 1].toString())));
    }

    byte[] var5 = var3.toString().getBytes(StandardCharsets.UTF_8);
    var0.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    var0.getResponseHeaders().set("Cache-Control", "no-store");
    var0.sendResponseHeaders(var1, (long)var5.length);
    var0.getResponseBody().write(var5);
  }

  private static void safeReply(HttpExchange var0, int var1, String var2) {
    try {
      reply(var0, var1, "error", Objects.toString(var2, "\u65e0\u6548\u8bf7\u6c42"));
    } catch (Exception var4) {
    }
  }

  @Override
  public void close() {
    active = null;
    this.server.stop(0);
    this.executor.shutdownNow();
    this.sessions.clear();
    this.tickets.clear();
    this.localLaunches.clear();
  }

  private static record Credential(String account, long expires) {
  }
}
