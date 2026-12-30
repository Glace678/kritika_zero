import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Base64;
import java.util.HexFormat;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Adversarial regression verifying constant-time PBKDF2 calibration across GatewayHandler and
 * LauncherAccounts, generic registration conflict messaging, and bounded sliding-window rate
 * limiting on Gateway OP_LOGON and Launcher HTTP /api/login & /api/register.
 */
public final class AuthTimingAndRateLimitRegression {
  private static int assertions;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("auth-timing-ratelimit-");
    Path dbPath = dir.resolve("auth-test.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedAccounts(db);
      verifyGatewayConstantTime(db);
      verifyLauncherConstantTimeAndGenericRegister(db);
      verifyRateLimiterBoundsAndWindow();
      verifyGatewayRateLimit(dir, dbPath);
      verifyLauncherHttpRateLimit(dir, dbPath);
    } finally {
      cleanDir(dir);
    }
    System.out.println("AUTH_TIMING_AND_RATE_LIMIT_REGRESSION PASS assertions=" + assertions);
  }

  private static void seedAccounts(Database db) throws Exception {
    String validHash = GatewayHandler.hashSaltedPassword("ValidPass1!");
    String sha256Hash = buildLegacySha256Hash("LegacyPass1!");
    try (Connection conn = db.open()) {
      insertAccount(conn, "alice_gw", validHash, 0);
      insertAccount(conn, "bob_gw", validHash, 0);
      insertAccount(conn, "banned_gw", validHash, 1);
      insertAccount(conn, "locked_gw", "!locked", 0);
      insertAccount(conn, "malformed_gw", "pbkdf2$bad$salt$hash", 0);
      insertAccount(conn, "sha256_gw", sha256Hash, 0);
      insertAccount(conn, "alice_ln", validHash, 0);
      insertAccount(conn, "bob_ln", validHash, 0);
      insertAccount(conn, "banned_ln", validHash, 1);
      insertAccount(conn, "fp_banned_ln", validHash, 0);
      FairPlayBanStore.ban(conn, "ACCOUNT", "fp_banned_ln", 3600L, "timing_test", "gm");
    }
  }

  private static void insertAccount(Connection conn, String login, String hash, int banned)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO account(login, password_hash, banned, publisher) VALUES(?,?,?,'tencent')")) {
      ps.setString(1, login);
      ps.setString(2, hash);
      ps.setInt(3, banned);
      ps.executeUpdate();
    }
  }

  private static String buildLegacySha256Hash(String password) throws Exception {
    byte[] salt = "1234567890abcdef".getBytes(StandardCharsets.UTF_8);
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    md.update(salt);
    String digestHex = HexFormat.of().formatHex(md.digest(password.getBytes(StandardCharsets.UTF_8)));
    return "sha256$" + Base64.getEncoder().encodeToString(salt) + "$" + digestHex;
  }

  private static void verifyGatewayConstantTime(Database db) throws Exception {
    // Functional checks first (also warms up JIT/JCA).
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "alice_gw", "ValidPass1!") > 0L,
        "gateway valid pbkdf2 login succeeds");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "sha256_gw", "LegacyPass1!") > 0L,
        "gateway legacy sha256 valid login succeeds");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "banned_gw", "ValidPass1!") == -1L,
        "gateway banned account rejected");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "locked_gw", "ValidPass1!") == -1L,
        "gateway !locked account rejected");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "malformed_gw", "ValidPass1!") == -1L,
        "gateway malformed pbkdf2 account rejected");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "sha256_gw", "WrongPass1!") == -1L,
        "gateway legacy sha256 wrong password rejected");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "ghost_gw", "WrongPass1!") == -1L,
        "gateway non-existent account rejected");

    // Fast-fail for invalid formats (should NOT burn PBKDF2 CPU).
    long badStart = System.nanoTime();
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "bad.name", "ValidPass1!") == -1L,
        "gateway invalid account name rejected");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "alice_gw", "") == -1L,
        "gateway empty password rejected");
    check(
        GatewayHandler.authenticateOrCreateAccount(db, "alice_gw", "x".repeat(129)) == -1L,
        "gateway oversized password rejected");
    double badMs = (System.nanoTime() - badStart) / 1_000_000.0;
    check(badMs < 50.0, "gateway invalid format inputs fail fast (was " + badMs + "ms)");

    // Warm-up dummy path too.
    GatewayHandler.verifyDummyPassword("WarmupPass1!");

    int samples = 6;
    double existingWrong =
        avgMs(samples, () -> check(GatewayHandler.authenticateOrCreateAccount(db, "alice_gw", "WrongPass1!") == -1L, "existing wrong"));
    double missing =
        avgMs(samples, () -> check(GatewayHandler.authenticateOrCreateAccount(db, "ghost_gw", "WrongPass1!") == -1L, "missing"));
    double dbBanned =
        avgMs(samples, () -> check(GatewayHandler.authenticateOrCreateAccount(db, "banned_gw", "ValidPass1!") == -1L, "db banned"));
    double locked =
        avgMs(samples, () -> check(GatewayHandler.authenticateOrCreateAccount(db, "locked_gw", "WrongPass1!") == -1L, "locked"));
    double sha256Wrong =
        avgMs(samples, () -> check(GatewayHandler.authenticateOrCreateAccount(db, "sha256_gw", "WrongPass1!") == -1L, "sha256 wrong"));

    double min = Math.min(Math.min(existingWrong, missing), Math.min(Math.min(dbBanned, locked), sha256Wrong));
    double max = Math.max(Math.max(existingWrong, missing), Math.max(Math.max(dbBanned, locked), sha256Wrong));
    double ratio = max / Math.max(0.001, min);
    System.out.printf(
        "Gateway avg ms: existingWrong=%.2f missing=%.2f dbBanned=%.2f locked=%.2f sha256Wrong=%.2f ratio=%.2fx%n",
        existingWrong, missing, dbBanned, locked, sha256Wrong, ratio);
    check(ratio <= 1.5, "GatewayHandler timing ratio <= 1.5x (actual=" + String.format("%.2fx", ratio) + ")");
  }

  private static void verifyLauncherConstantTimeAndGenericRegister(Database db) throws Exception {
    LauncherAccounts launcher = new LauncherAccounts(db);
    check(launcher.authenticate("alice_ln", "ValidPass1!"), "launcher valid login succeeds");
    check(!launcher.authenticate("alice_ln", "WrongPass1!"), "launcher wrong password rejected");
    check(!launcher.authenticate("ghost_ln", "WrongPass1!"), "launcher missing account rejected");
    check(!launcher.authenticate("banned_ln", "ValidPass1!"), "launcher db banned rejected");
    check(!launcher.authenticate("fp_banned_ln", "ValidPass1!"), "launcher FairPlay banned rejected");

    // Duplicate registration must throw IllegalArgumentException with non-enumerating message.
    for (String dup : new String[] {"alice_ln", "ALICE_LN"}) {
      IllegalArgumentException caught = null;
      try {
        launcher.register(dup, "AnotherPass1!");
      } catch (IllegalArgumentException expected) {
        caught = expected;
      }
      check(caught != null, "duplicate register(" + dup + ") throws IllegalArgumentException");
      String msg = caught.getMessage() == null ? "" : caught.getMessage();
      check(
          !msg.contains("已存在") && !msg.contains("请直接登录"),
          "duplicate register(" + dup + ") does not leak account existence: " + msg);
    }

    int samples = 6;
    double existingWrong =
        avgMs(samples, () -> check(!launcher.authenticate("alice_ln", "WrongPass1!"), "ln existing wrong"));
    double missing =
        avgMs(samples, () -> check(!launcher.authenticate("ghost_ln", "WrongPass1!"), "ln missing"));
    double dbBanned =
        avgMs(samples, () -> check(!launcher.authenticate("banned_ln", "ValidPass1!"), "ln db banned"));
    double fpBanned =
        avgMs(samples, () -> check(!launcher.authenticate("fp_banned_ln", "ValidPass1!"), "ln fp banned"));

    double min = Math.min(Math.min(existingWrong, missing), Math.min(dbBanned, fpBanned));
    double max = Math.max(Math.max(existingWrong, missing), Math.max(dbBanned, fpBanned));
    double ratio = max / Math.max(0.001, min);
    System.out.printf(
        "Launcher avg ms: existingWrong=%.2f missing=%.2f dbBanned=%.2f fpBanned=%.2f ratio=%.2fx%n",
        existingWrong, missing, dbBanned, fpBanned, ratio);
    check(ratio <= 1.5, "LauncherAccounts timing ratio <= 1.5x (actual=" + String.format("%.2fx", ratio) + ")");
  }

  private static void verifyRateLimiterBoundsAndWindow() throws Exception {
    LauncherAccounts.AuthRateLimiter limiter = new LauncherAccounts.AuthRateLimiter();
    try {
      System.setProperty(LauncherAccounts.AuthRateLimiter.WINDOW_MS_PROP, "60000");
      System.setProperty(LauncherAccounts.AuthRateLimiter.MAX_FAILURES_PROP, "5");
      System.setProperty(LauncherAccounts.AuthRateLimiter.MAX_IP_FAILURES_PROP, "30");
      for (int i = 0; i < 4500; i++) {
        limiter.recordFailure("acct_" + i, "");
      }
      check(
          limiter.bucketCount() <= 4096,
          "AuthRateLimiter bucket count capped at 4096 (actual=" + limiter.bucketCount() + ")");
      limiter.reset();
      check(limiter.bucketCount() == 0, "AuthRateLimiter.reset clears all buckets");

      // Window expiry & cooldown check
      System.setProperty(LauncherAccounts.AuthRateLimiter.WINDOW_MS_PROP, "120");
      System.setProperty(LauncherAccounts.AuthRateLimiter.MAX_FAILURES_PROP, "2");
      System.setProperty(LauncherAccounts.AuthRateLimiter.COOLDOWN_MS_PROP, "250");
      limiter.recordFailure("WinUser", "10.0.0.1");
      check(!limiter.isBlocked("winuser", "10.0.0.1"), "1 failure below threshold 2");
      limiter.recordFailure("winuser", "10.0.0.1");
      check(limiter.isBlocked("WINUSER", "10.0.0.1"), "2 failures triggers case-insensitive block");
      Thread.sleep(150L);
      check(limiter.isBlocked("winuser", "10.0.0.1"), "cooldown keeps block active past window");
      Thread.sleep(150L);
      check(!limiter.isBlocked("winuser", "10.0.0.1"), "block clears after cooldown and window expire");
    } finally {
      clearRateLimitProps();
    }
  }

  private static void verifyGatewayRateLimit(Path dir, Path dbPath) throws Exception {
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database gwDb = new Database(config.databasePath(), SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    GameContext ctx = ctor.newInstance(config, gwDb);
    try {
      System.setProperty(LauncherAccounts.AuthRateLimiter.WINDOW_MS_PROP, "60000");
      System.setProperty(LauncherAccounts.AuthRateLimiter.MAX_FAILURES_PROP, "3");
      System.setProperty(LauncherAccounts.AuthRateLimiter.MAX_IP_FAILURES_PROP, "6");

      GatewayHandler gateway = new GatewayHandler(ctx);
      // 3 failed logins for alice_gw
      for (int i = 0; i < 3; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
          Session sess = new Session("gw-fail-" + i, ch, Stage.GATEWAY);
          gateway.onPacket(sess, buildLogonPacket("alice_gw", "WrongPass1!"));
          check(sess.isRevoked() && !ch.isOpen(), "gateway failed login #" + (i + 1) + " revoked");
        } finally {
          ch.finishAndReleaseAll();
        }
      }

      // 4th attempt (even with valid password!) must be rate-limited immediately without PBKDF2
      EmbeddedChannel blockedCh = new EmbeddedChannel();
      try {
        Session blockedSess = new Session("gw-blocked", blockedCh, Stage.GATEWAY);
        long t0 = System.nanoTime();
        gateway.onPacket(blockedSess, buildLogonPacket("alice_gw", "ValidPass1!"));
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        check(blockedSess.isRevoked() && !blockedCh.isOpen(), "gateway 4th attempt rate-limited");
        check(elapsedMs < 50.0, "gateway rate-limited logon skips PBKDF2 (" + elapsedMs + "ms)");
      } finally {
        blockedCh.finishAndReleaseAll();
      }

      // bob_gw: 2 failures, then 1 success resets bucket, then 2 more failures still allowed to succeed
      for (int i = 0; i < 2; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
          Session sess = new Session("bob-fail-a-" + i, ch, Stage.GATEWAY);
          gateway.onPacket(sess, buildLogonPacket("bob_gw", "WrongPass1!"));
          check(sess.isRevoked(), "bob_gw initial fail #" + i + " rejected");
        } finally {
          ch.finishAndReleaseAll();
        }
      }
      EmbeddedChannel bobOk1 = new EmbeddedChannel();
      try {
        Session sess = new Session("bob-ok-1", bobOk1, Stage.GATEWAY);
        gateway.onPacket(sess, buildLogonPacket("bob_gw", "ValidPass1!"));
        check(!sess.isRevoked() && "bob_gw".equals(sess.account()), "bob_gw succeeds before limit and resets bucket");
      } finally {
        bobOk1.finishAndReleaseAll();
      }
      for (int i = 0; i < 2; i++) {
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
          Session sess = new Session("bob-fail-b-" + i, ch, Stage.GATEWAY);
          gateway.onPacket(sess, buildLogonPacket("bob_gw", "WrongPass1!"));
          check(sess.isRevoked(), "bob_gw post-reset fail #" + i + " rejected");
        } finally {
          ch.finishAndReleaseAll();
        }
      }
      EmbeddedChannel bobOk2 = new EmbeddedChannel();
      try {
        Session sess = new Session("bob-ok-2", bobOk2, Stage.GATEWAY);
        gateway.onPacket(sess, buildLogonPacket("bob_gw", "ValidPass1!"));
        check(!sess.isRevoked() && "bob_gw".equals(sess.account()), "bob_gw still succeeds after reset");
      } finally {
        bobOk2.finishAndReleaseAll();
      }

      // IP-dimension rate limit across distinct accounts from the same remote IP
      InetSocketAddress attackerIp = new InetSocketAddress("198.51.100.42", 54321);
      for (int i = 0; i < 6; i++) {
        EmbeddedChannel ch = new RemoteEmbeddedChannel(attackerIp);
        try {
          Session sess = new Session("ip-spray-" + i, ch, Stage.GATEWAY);
          gateway.onPacket(sess, buildLogonPacket("spray_user_" + i, "WrongPass1!"));
          check(sess.isRevoked(), "ip spray #" + i + " rejected");
        } finally {
          ch.finishAndReleaseAll();
        }
      }
      EmbeddedChannel ipBlockedCh = new RemoteEmbeddedChannel(attackerIp);
      try {
        Session sess = new Session("ip-blocked", ipBlockedCh, Stage.GATEWAY);
        long t0 = System.nanoTime();
        gateway.onPacket(sess, buildLogonPacket("bob_gw", "ValidPass1!"));
        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
        check(sess.isRevoked() && !ipBlockedCh.isOpen(), "IP rate limit blocks valid account from same IP");
        check(elapsedMs < 50.0, "IP rate limit skips PBKDF2 (" + elapsedMs + "ms)");
      } finally {
        ipBlockedCh.finishAndReleaseAll();
      }
    } finally {
      clearRateLimitProps();
      ctx.close();
    }
  }

  private static void verifyLauncherHttpRateLimit(Path dir, Path dbPath) throws Exception {
    int port;
    try (ServerSocket ss = new ServerSocket(0)) {
      port = ss.getLocalPort();
    }
    Path keyFile = dir.resolve("launcher.key");
    String controlKey = "test-launcher-control-key-0123456789abcdef0123456789";
    Files.writeString(keyFile, controlKey, StandardCharsets.UTF_8);

    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database lnDb = new Database(config.databasePath(), SoloBalance.VANILLA);
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    GameContext ctx = ctor.newInstance(config, lnDb);

    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty(LauncherAccounts.AuthRateLimiter.WINDOW_MS_PROP, "60000");
    System.setProperty(LauncherAccounts.AuthRateLimiter.MAX_FAILURES_PROP, "3");
    System.setProperty(LauncherAccounts.AuthRateLimiter.MAX_IP_FAILURES_PROP, "20");
    try (LauncherApi api = new LauncherApi(ctx)) {
      HttpClient http = HttpClient.newHttpClient();
      String base = "http://127.0.0.1:" + port;

      // 3 wrong-password logins -> 401
      for (int i = 0; i < 3; i++) {
        HttpResponse<String> res = postForm(http, base + "/api/login", controlKey, "account", "alice_ln", "password", "WrongPass1!");
        check(res.statusCode() == 401, "/api/login fail #" + (i + 1) + " returns 401 (was " + res.statusCode() + ")");
      }
      // 4th attempt (even with right password) -> 429 fast without PBKDF2
      long t0 = System.nanoTime();
      HttpResponse<String> res429 = postForm(http, base + "/api/login", controlKey, "account", "alice_ln", "password", "ValidPass1!");
      double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
      check(res429.statusCode() == 429, "/api/login 4th attempt returns 429 (was " + res429.statusCode() + ")");
      check(res429.body().contains("请求过于频繁"), "/api/login 429 body contains rate limit message: " + res429.body());
      check(elapsedMs < 80.0, "/api/login 429 skips PBKDF2 (" + elapsedMs + "ms)");

      // bob_ln: 2 failures -> 401, then 1 success -> 200 (resets bucket), then 2 more failures -> 401, then success -> 200
      for (int i = 0; i < 2; i++) {
        HttpResponse<String> r = postForm(http, base + "/api/login", controlKey, "account", "bob_ln", "password", "WrongPass1!");
        check(r.statusCode() == 401, "bob_ln pre-reset fail #" + i + " returns 401");
      }
      HttpResponse<String> bobOk1 = postForm(http, base + "/api/login", controlKey, "account", "bob_ln", "password", "ValidPass1!");
      check(bobOk1.statusCode() == 200, "bob_ln login succeeds and resets failure bucket");
      for (int i = 0; i < 2; i++) {
        HttpResponse<String> r = postForm(http, base + "/api/login", controlKey, "account", "bob_ln", "password", "WrongPass1!");
        check(r.statusCode() == 401, "bob_ln post-reset fail #" + i + " returns 401 (not 429)");
      }
      HttpResponse<String> bobOk2 = postForm(http, base + "/api/login", controlKey, "account", "bob_ln", "password", "ValidPass1!");
      check(bobOk2.statusCode() == 200, "bob_ln login still succeeds after reset");

      // /api/register conflict rate limiting & generic message
      for (int i = 0; i < 3; i++) {
        HttpResponse<String> r = postForm(http, base + "/api/register", controlKey, "account", "bob_ln", "password", "AnotherPass1!");
        check(r.statusCode() == 400, "/api/register conflict #" + (i + 1) + " returns 400");
        check(!r.body().contains("已存在"), "/api/register conflict #" + (i + 1) + " does not leak existence: " + r.body());
      }
      HttpResponse<String> reg429 = postForm(http, base + "/api/register", controlKey, "account", "bob_ln", "password", "AnotherPass1!");
      check(reg429.statusCode() == 429, "/api/register 4th conflict returns 429 (was " + reg429.statusCode() + ")");
    } finally {
      System.clearProperty("jfzr.launcher.port");
      System.clearProperty("jfzr.launcher.key");
      clearRateLimitProps();
      ctx.close();
    }
  }

  private static HttpResponse<String> postForm(
      HttpClient http, String url, String controlKey, String... kv) throws Exception {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        sb.append('&');
      }
      sb.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
    }
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(url))
            .header("X-JFZR-Control", controlKey)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(sb.toString()))
            .build();
    return http.send(req, HttpResponse.BodyHandlers.ofString());
  }

  private static Packet buildLogonPacket(String account, String loginKey) {
    PacketWriter w = new PacketWriter();
    byte[] accBytes = account.getBytes(StandardCharsets.UTF_16LE);
    w.u16(account.length() + 1);
    w.bytes(accBytes);
    w.u16(0);
    w.u16(1);
    w.u16(0);
    byte[] keyBytes = loginKey.getBytes(StandardCharsets.ISO_8859_1);
    w.u16(keyBytes.length + 1);
    w.bytes(keyBytes);
    w.u8(0);
    w.u8(0);
    w.u8(0);
    w.u16(4);
    w.bytes("sig".getBytes(StandardCharsets.ISO_8859_1));
    w.u8(0);
    return new Packet(28971, w.toByteArray());
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static double avgMs(int samples, ThrowingRunnable task) throws Exception {
    long totalNs = 0L;
    for (int i = 0; i < samples; i++) {
      long start = System.nanoTime();
      task.run();
      totalNs += (System.nanoTime() - start);
    }
    return (totalNs / 1_000_000.0) / samples;
  }

  private static void clearRateLimitProps() {
    System.clearProperty(LauncherAccounts.AuthRateLimiter.WINDOW_MS_PROP);
    System.clearProperty(LauncherAccounts.AuthRateLimiter.MAX_FAILURES_PROP);
    System.clearProperty(LauncherAccounts.AuthRateLimiter.MAX_IP_FAILURES_PROP);
    System.clearProperty(LauncherAccounts.AuthRateLimiter.COOLDOWN_MS_PROP);
  }

  private static void cleanDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }

  private static final class RemoteEmbeddedChannel extends EmbeddedChannel {
    private final SocketAddress remote;

    RemoteEmbeddedChannel(SocketAddress remote) {
      this.remote = remote;
    }

    @Override
    public SocketAddress remoteAddress() {
      return remote;
    }
  }
}
