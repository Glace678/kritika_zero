// 【模块职责】验证 L049 启动器认证加固：双维度有界退避、并发信号量与恒定时间 PBKDF2。
// 【上游入口与下游输出】直接驱动隔离 SQLite 库与本机 LauncherApi，输出全部断言结果。
// 【线程模型与不变量】使用隔离临时目录、可注入时钟与环回端口，不触碰真实玩家库。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离测试目录执行，变更认证策略后全量复跑。
package org.jfzr.zenith;

import java.lang.reflect.Constructor;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;

public final class L049LauncherAuthHardeningTest {
  private static final String CONTROL_KEY =
      "l049-launcher-hardening-test-control-key-0123456789abcdef";

  private L049LauncherAuthHardeningTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l049-launcher-auth-");
    Path dbPath = tempDir.resolve("launcher-auth.db");
    Path keyPath = tempDir.resolve("launcher.key");
    Files.writeString(keyPath, CONTROL_KEY, StandardCharsets.UTF_8);

    int port = findFreePort();
    AtomicLong clockMillis = new AtomicLong(1_700_000_000_000L);

    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevKey = System.getProperty("jfzr.launcher.key");
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    System.setProperty("jfzr.launcher.key", keyPath.toString());

    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedAccounts(db);

      testBoundedBackoffTrackerUnit();
      testConstantTimeAndMessagesDirect(db);

      try (GameContext ctx = createGameContext(db);
          LauncherApi api = new LauncherApi(ctx, clockMillis::get)) {
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        testUnifiedHttpErrorAndBannedAuth(client, baseUrl, clockMillis);
        testDualDimensionBackoffAndReset(client, baseUrl, clockMillis);
        testSemaphorePreventsStatusStarvation(client, baseUrl, clockMillis);
      }
    } finally {
      restoreProperty("jfzr.launcher.port", prevPort);
      restoreProperty("jfzr.launcher.key", prevKey);
      deleteTree(tempDir);
    }

    System.out.println("L049LauncherAuthHardeningTest: ALL PASSED");
  }

  private static void seedAccounts(Database db) throws Exception {
    LauncherAccounts accounts = new LauncherAccounts(db);
    accounts.register("alice_ok", "ValidPass#123");
    accounts.register("bob_banned", "ValidPass#123");
    accounts.register("carol_fairplay", "ValidPass#123");
    accounts.register("dave_reset", "ValidPass#123");
    accounts.register("eve_burst", "ValidPass#123");

    try (Connection conn = db.open()) {
      try (PreparedStatement createSetting =
          conn.prepareStatement(
              "CREATE TABLE IF NOT EXISTS gameplay_setting("
                  + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT)")) {
        createSetting.executeUpdate();
      }
      try (PreparedStatement banSql =
          conn.prepareStatement("UPDATE account SET banned=1 WHERE login=?")) {
        banSql.setString(1, "bob_banned");
        check(banSql.executeUpdate() == 1, "bob_banned marked banned=1");
      }
      long banId =
          FairPlayBanStore.ban(conn, "ACCOUNT", "carol_fairplay", 3600L, "l049_test", "gm");
      check(banId > 0L, "carol_fairplay recorded FairPlay ACCOUNT ban");
      try (PreparedStatement malformed =
          conn.prepareStatement(
              "INSERT INTO account(login,password_hash,publisher) VALUES(?,'pbkdf2$bad$!','tencent')")) {
        malformed.setString(1, "frank_malformed");
        malformed.executeUpdate();
      }
    }
  }

  private static void testBoundedBackoffTrackerUnit() {
    AtomicLong clock = new AtomicLong(10_000L);
    LauncherApi.BackoffTracker tracker = new LauncherApi.BackoffTracker(clock::get);

    // 1. Login threshold (5 failures -> 2s, 6th -> 4s, 7th -> 8s, ..., capped at 60s)
    for (int i = 1; i <= 4; i++) {
      tracker.recordFailure("10.0.0.1", "PlayerA");
      check(tracker.retryAfterSeconds("10.0.0.1", "playera") == 0L,
          "failure " + i + " should not lock yet");
    }
    tracker.recordFailure("10.0.0.1", "playera");
    check(tracker.retryAfterSeconds("10.0.0.1", "PLAYERA") == 2L,
        "5th failure locks for 2s (case-insensitive login)");

    clock.addAndGet(2_000L);
    check(tracker.retryAfterSeconds("10.0.0.1", "playera") == 0L,
        "lock expires deterministically at +2000ms");

    long[] expectedSeconds = {4L, 8L, 16L, 32L, 60L, 60L};
    for (long expected : expectedSeconds) {
      tracker.recordFailure("10.0.0.1", "playera");
      long actual = tracker.retryAfterSeconds("10.0.0.1", "playera");
      check(actual == expected, "exponential backoff expected " + expected + "s, got " + actual);
      clock.addAndGet(expected * 1000L);
    }

    // 2. Single-IP threshold (15 failures across distinct logins locks even a fresh login)
    for (int i = 0; i < 14; i++) {
      tracker.recordFailure("10.0.0.2", "acct_" + i);
      check(tracker.retryAfterSeconds("10.0.0.2", "fresh_acct") == 0L,
          "IP should not lock before 15th failure");
    }
    tracker.recordFailure("10.0.0.2", "acct_14");
    check(tracker.retryAfterSeconds("10.0.0.2", "fresh_acct") == 2L,
        "15th failure from same IP locks even brand-new login for 2s");

    // 3. Hard capacity cap <= 4096 under 5,000+ forged keys
    for (int i = 0; i < 5_000; i++) {
      tracker.recordFailure("192.168." + (i / 250) + "." + (i % 250), "user_" + i);
    }
    check(tracker.ipTableSize() <= LauncherApi.BackoffTracker.MAX_ENTRIES,
        "IP table bounded <= 4096, actual=" + tracker.ipTableSize());
    check(tracker.loginTableSize() <= LauncherApi.BackoffTracker.MAX_ENTRIES,
        "IP+login table bounded <= 4096, actual=" + tracker.loginTableSize());

    // 4. Idle TTL expiration cleanup
    clock.addAndGet(LauncherApi.BackoffTracker.IDLE_TTL_MS + 1_000L);
    tracker.recordFailure("10.9.9.9", "after_ttl");
    check(tracker.ipTableSize() == 1 && tracker.loginTableSize() == 1,
        "expired entries purged after IDLE_TTL_MS");
    System.out.println("  [PASS] testBoundedBackoffTrackerUnit");
  }

  private static void testConstantTimeAndMessagesDirect(Database db) throws Exception {
    LauncherAccounts accounts = new LauncherAccounts(db);

    // Warm up JIT / PBKDF2 provider
    for (int i = 0; i < 2; i++) {
      accounts.authenticateDetailed("alice_ok", "WrongPass#1");
      accounts.authenticateDetailed("no_such_user", "WrongPass#1");
      accounts.authenticateDetailed("bob_banned", "WrongPass#1");
      accounts.authenticateDetailed("carol_fairplay", "WrongPass#1");
      accounts.authenticateDetailed("frank_malformed", "WrongPass#1");
    }

    int samples = 7;
    long[] existingWrongNs = new long[samples];
    long[] missingNs = new long[samples];
    long[] dbBannedWrongNs = new long[samples];
    long[] fairPlayBannedWrongNs = new long[samples];
    long[] malformedNs = new long[samples];

    for (int i = 0; i < samples; i++) {
      existingWrongNs[i] = measureAuth(accounts, "alice_ok", "WrongPass#" + i, false, false);
      missingNs[i] = measureAuth(accounts, "missing_user_" + i, "WrongPass#" + i, false, false);
      dbBannedWrongNs[i] = measureAuth(accounts, "bob_banned", "WrongPass#" + i, false, false);
      fairPlayBannedWrongNs[i] =
          measureAuth(accounts, "carol_fairplay", "WrongPass#" + i, false, false);
      malformedNs[i] = measureAuth(accounts, "frank_malformed", "WrongPass#" + i, false, false);
    }

    double medExisting = medianMs(existingWrongNs);
    double medMissing = medianMs(missingNs);
    double medDbBanned = medianMs(dbBannedWrongNs);
    double medFpBanned = medianMs(fairPlayBannedWrongNs);
    double medMalformed = medianMs(malformedNs);

    double ratioMissing = ratio(medExisting, medMissing);
    double ratioDbBanned = ratio(medExisting, medDbBanned);
    double ratioFpBanned = ratio(medExisting, medFpBanned);
    double ratioMalformed = ratio(medExisting, medMalformed);

    System.out.printf(
        "  [INFO] Median PBKDF2 ms: existing=%.2f missing=%.2f(%.2fx) dbBanned=%.2f(%.2fx)"
            + " fpBanned=%.2f(%.2fx) malformed=%.2f(%.2fx)%n",
        medExisting,
        medMissing,
        ratioMissing,
        medDbBanned,
        ratioDbBanned,
        medFpBanned,
        ratioFpBanned,
        medMalformed,
        ratioMalformed);

    check(ratioMissing <= 1.5, "existing vs missing timing ratio <= 1.5x, got " + ratioMissing);
    check(ratioDbBanned <= 1.5, "existing vs dbBanned timing ratio <= 1.5x, got " + ratioDbBanned);
    check(ratioFpBanned <= 1.5, "existing vs fpBanned timing ratio <= 1.5x, got " + ratioFpBanned);
    check(ratioMalformed <= 1.5,
        "existing vs malformed timing ratio <= 1.5x, got " + ratioMalformed);

    // Verify banned account with CORRECT password still returns false on authenticate()
    // and reports banned only after password verifies.
    LauncherAccounts.AuthResult bannedValidPw =
        accounts.authenticateDetailed("bob_banned", "ValidPass#123");
    check(!bannedValidPw.authenticated() && bannedValidPw.banned()
            && LauncherAccounts.ACCOUNT_BANNED_MESSAGE.equals(bannedValidPw.message()),
        "banned account with valid password returns banned message");
    check(!accounts.authenticate("bob_banned", "ValidPass#123"),
        "authenticate() returns false for banned account even with valid password");
    check(accounts.authenticate("alice_ok", "ValidPass#123"),
        "authenticate() returns true for active account with valid password");
    System.out.println("  [PASS] testConstantTimeAndMessagesDirect");
  }

  private static void testUnifiedHttpErrorAndBannedAuth(
      HttpClient client, String baseUrl, AtomicLong clockMillis) throws Exception {
    HttpResponse<String> wrongExisting = postLogin(client, baseUrl, "alice_ok", "WrongPass#1");
    HttpResponse<String> missingUser = postLogin(client, baseUrl, "ghost_user", "WrongPass#1");
    HttpResponse<String> wrongBanned = postLogin(client, baseUrl, "bob_banned", "WrongPass#1");

    check(wrongExisting.statusCode() == 401, "existing wrong password -> 401");
    check(missingUser.statusCode() == 401, "missing user -> 401");
    check(wrongBanned.statusCode() == 401, "banned wrong password -> 401");
    check(wrongExisting.body().equals(missingUser.body())
            && wrongExisting.body().equals(wrongBanned.body()),
        "HTTP error bodies identical across existing/missing/banned wrong-password");
    check(wrongExisting.body().contains(LauncherAccounts.INVALID_CREDENTIALS_MESSAGE),
        "HTTP error body contains unified Invalid login or password. message");

    // Advance past idle TTL so subsequent tests start with a clean IP counter
    clockMillis.addAndGet(LauncherApi.BackoffTracker.IDLE_TTL_MS + 1_000L);
    System.out.println("  [PASS] testUnifiedHttpErrorAndBannedAuth");
  }

  private static void testDualDimensionBackoffAndReset(
      HttpClient client, String baseUrl, AtomicLong clockMillis) throws Exception {
    // 1. 15 consecutive wrong-password logins on same account:
    //    first 5 -> 401, attempts 6..15 -> 429 with positive Retry-After and fast (<50ms)
    for (int i = 1; i <= 15; i++) {
      long startNs = System.nanoTime();
      HttpResponse<String> resp = postLogin(client, baseUrl, "alice_ok", "WrongPass#" + i);
      long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
      if (i <= 5) {
        check(resp.statusCode() == 401, "attempt " + i + " expected 401, got " + resp.statusCode());
        check(resp.body().contains(LauncherAccounts.INVALID_CREDENTIALS_MESSAGE),
            "attempt " + i + " unified error message");
      } else {
        check(resp.statusCode() == 429, "attempt " + i + " expected 429, got " + resp.statusCode());
        String retryAfter = resp.headers().firstValue("Retry-After").orElse("");
        long retrySec = Long.parseLong(retryAfter);
        check(retrySec > 0L, "attempt " + i + " positive Retry-After, got " + retrySec);
        check(elapsedMs < 100L,
            "attempt " + i + " 429 should skip PBKDF2 (<100ms vs ~265ms), took " + elapsedMs + "ms");
      }
    }

    // 2. Successful login resets (IP, login) counter
    clockMillis.addAndGet(LauncherApi.BackoffTracker.IDLE_TTL_MS + 1_000L);
    for (int i = 1; i <= 4; i++) {
      HttpResponse<String> fail = postLogin(client, baseUrl, "dave_reset", "WrongPass#" + i);
      check(fail.statusCode() == 401, "pre-reset failure " + i + " -> 401");
    }
    HttpResponse<String> ok = postLogin(client, baseUrl, "dave_reset", "ValidPass#123");
    check(ok.statusCode() == 200 && ok.body().contains("\"session\""),
        "valid login succeeds with 200 and session token");

    for (int i = 1; i <= 5; i++) {
      HttpResponse<String> fail = postLogin(client, baseUrl, "dave_reset", "WrongAfterOk#" + i);
      check(fail.statusCode() == 401,
          "post-reset failure " + i + " should be 401 (counter reset), got " + fail.statusCode());
    }
    HttpResponse<String> locked = postLogin(client, baseUrl, "dave_reset", "WrongAfterOk#6");
    check(locked.statusCode() == 429, "6th failure after reset -> 429");

    clockMillis.addAndGet(LauncherApi.BackoffTracker.IDLE_TTL_MS + 1_000L);
    System.out.println("  [PASS] testDualDimensionBackoffAndReset");
  }

  private static void testSemaphorePreventsStatusStarvation(
      HttpClient client, String baseUrl, AtomicLong clockMillis) throws Exception {
    HttpResponse<String> warmup = getStatus(client, baseUrl);
    check(warmup.statusCode() == 200, "warmup /api/status returned 200");

    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<HttpResponse<String>>> loginFutures = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        String acct = "burst_user_" + i;
        loginFutures.add(pool.submit((Callable<HttpResponse<String>>)
            () -> postLogin(client, baseUrl, acct, "WrongPass#1")));
      }

      // Allow slow PBKDF2 requests to enter the 2 semaphore permits
      Thread.sleep(25L);

      long statusStartNs = System.nanoTime();
      HttpResponse<String> statusResp = getStatus(client, baseUrl);
      long statusMs = (System.nanoTime() - statusStartNs) / 1_000_000L;

      int count401 = 0;
      int count429 = 0;
      for (Future<HttpResponse<String>> future : loginFutures) {
        HttpResponse<String> resp = future.get();
        if (resp.statusCode() == 401) {
          count401++;
        } else if (resp.statusCode() == 429) {
          count429++;
          check("1".equals(resp.headers().firstValue("Retry-After").orElse("")),
              "semaphore 429 sets Retry-After: 1");
        }
      }

      System.out.printf(
          "  [INFO] Concurrent burst: /api/status=%d in %dms, logins 401=%d 429=%d%n",
          statusResp.statusCode(), statusMs, count401, count429);
      check(statusResp.statusCode() == 200 && statusResp.body().contains("\"ready\""),
          "/api/status returned 200 ready under concurrent login load");
      check(statusMs <= 50L, "/api/status responded within 50ms, actual=" + statusMs + "ms");
      check(count429 >= 1, "at least one concurrent excess login rejected with 429");
    } finally {
      pool.shutdownNow();
    }
    clockMillis.addAndGet(LauncherApi.BackoffTracker.IDLE_TTL_MS + 1_000L);
    System.out.println("  [PASS] testSemaphorePreventsStatusStarvation");
  }

  private static long measureAuth(
      LauncherAccounts accounts,
      String login,
      String password,
      boolean expectAuth,
      boolean expectBanned)
      throws Exception {
    long start = System.nanoTime();
    LauncherAccounts.AuthResult result = accounts.authenticateDetailed(login, password);
    long elapsed = System.nanoTime() - start;
    check(result.authenticated() == expectAuth && result.banned() == expectBanned,
        "unexpected auth result for " + login + ": " + result);
    if (!expectAuth && !expectBanned) {
      check(LauncherAccounts.INVALID_CREDENTIALS_MESSAGE.equals(result.message()),
          "expected unified error message for " + login + ", got " + result.message());
    }
    return elapsed;
  }

  private static double medianMs(long[] nanos) {
    long[] copy = Arrays.copyOf(nanos, nanos.length);
    Arrays.sort(copy);
    return copy[copy.length / 2] / 1_000_000.0;
  }

  private static double ratio(double a, double b) {
    return Math.max(a, b) / Math.max(0.001, Math.min(a, b));
  }

  private static HttpResponse<String> postLogin(
      HttpClient client, String baseUrl, String account, String password) throws Exception {
    String body =
        "account="
            + URLEncoder.encode(account, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8);
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(baseUrl + "/api/login"))
            .header("X-JFZR-Control", CONTROL_KEY)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> getStatus(HttpClient client, String baseUrl)
      throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(baseUrl + "/api/status"))
            .header("X-JFZR-Control", CONTROL_KEY)
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static GameContext createGameContext(Database db) throws Exception {
    ServerConfig config = ServerConfig.load();
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static int findFreePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
