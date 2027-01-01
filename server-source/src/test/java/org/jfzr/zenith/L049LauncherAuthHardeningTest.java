// 【模块职责】验证 L049 启动器认证加固：双维度有界退避限流、登录并发信号量与恒定时间 PBKDF2 校验。
// 【上游入口与下游输出】独立运行本类 main 方法，针对隔离 SQLite 库与本地回环 LauncherApi 输出断言结果。
// 【线程模型与不变量】测试使用独立临时目录、随机空闲端口与可注入时钟，不依赖外部资产或真实玩家库。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离测试夹具中扩展场景，不修改生产默认参数或吞掉断言失败。
package org.jfzr.zenith;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;

public final class L049LauncherAuthHardeningTest {
  private static final String CONTROL_KEY =
      "0123456789abcdef0123456789abcdef0123456789abcdef";

  private L049LauncherAuthHardeningTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l049-launcher-auth-");
    Path dbPath = tmpDir.resolve("launcher-auth.db");
    Path keyPath = tmpDir.resolve("launcher.key");
    Files.writeString(keyPath, CONTROL_KEY, StandardCharsets.UTF_8);

    int port = findFreePort();
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    System.setProperty("jfzr.launcher.key", keyPath.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));

    AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedAccounts(db);

      try (LauncherApi api = new LauncherApi(db, clockMs::get)) {
        String baseUrl = "http://127.0.0.1:" + port;
        HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        testConstantTimeAndUnifiedErrors(db, api, client, baseUrl, clockMs);
        testAccountBackoffAndExponentialWindow(client, baseUrl, clockMs);
        testSuccessResetsAccountCounter(client, baseUrl, clockMs);
        testIpDimensionBackoff(client, baseUrl, clockMs);
        testBoundedBackoffTableCap(api, clockMs);
        testActiveBackoffProtectedFromEviction(api, clockMs);
        testFullLockSaturationPreservesExistingBackoffs(api, clockMs);
        testConcurrencySemaphoreAntiStarvation(client, baseUrl, clockMs);
      }
      System.out.println("L049_LAUNCHER_AUTH_HARDENING_OK");
    } finally {
      restoreProp("jfzr.launcher.key", prevKey);
      restoreProp("jfzr.launcher.port", prevPort);
      deleteTree(tmpDir);
    }
  }

  private static void seedAccounts(Database db) throws Exception {
    LauncherAccounts accounts = new LauncherAccounts(db);
    accounts.register("alice", "AlicePass1!");
    accounts.register("banned_db", "BannedPass1!");
    accounts.register("banned_fp", "FairPlayPass1!");
    for (int i = 1; i <= 18; i++) {
      accounts.register("worker_" + i, "WorkerPass1!");
    }
    try (Connection conn = db.open()) {
      try (var st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS gameplay_setting("
                + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT)");
      }
      try (PreparedStatement banStmt =
          conn.prepareStatement("UPDATE account SET banned=1 WHERE login='banned_db'")) {
        banStmt.executeUpdate();
      }
      try (PreparedStatement malformedStmt =
          conn.prepareStatement("INSERT INTO account(login,password_hash) VALUES(?,?)")) {
        malformedStmt.setString(1, "malformed_hash");
        malformedStmt.setString(2, "pbkdf2$notanumber$!!!$@@@");
        malformedStmt.executeUpdate();
      }
      long banId =
          FairPlayBanStore.ban(conn, "ACCOUNT", "banned_fp", 3600L, "l049_test", "gm");
      check(banId > 0L, "FairPlay ban seeded");
    }
  }

  private static void testConstantTimeAndUnifiedErrors(
      Database db, LauncherApi api, HttpClient client, String baseUrl, AtomicLong clockMs)
      throws Exception {
    LauncherAccounts accounts = new LauncherAccounts(db);
    // Warm up PBKDF2 JIT paths before measuring medians.
    accounts.authenticateDetailed("alice", "WarmupWrong1!");
    accounts.authenticateDetailed("missing_warmup", "WarmupWrong1!");

    int samples = 7;
    long[] existingWrong = new long[samples];
    long[] missingAccount = new long[samples];
    long[] dbBannedWrong = new long[samples];
    long[] fpBannedWrong = new long[samples];
    long[] malformedHash = new long[samples];

    for (int i = 0; i < samples; i++) {
      existingWrong[i] = measureAuth(accounts, "alice", "WrongPass1!",
          LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
          LauncherAccounts.INVALID_CREDENTIALS_MESSAGE);
      missingAccount[i] = measureAuth(accounts, "no_such_user_" + i, "WrongPass1!",
          LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
          LauncherAccounts.INVALID_CREDENTIALS_MESSAGE);
      dbBannedWrong[i] = measureAuth(accounts, "banned_db", "WrongPass1!",
          LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
          LauncherAccounts.INVALID_CREDENTIALS_MESSAGE);
      fpBannedWrong[i] = measureAuth(accounts, "banned_fp", "WrongPass1!",
          LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
          LauncherAccounts.INVALID_CREDENTIALS_MESSAGE);
      malformedHash[i] = measureAuth(accounts, "malformed_hash", "WrongPass1!",
          LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
          LauncherAccounts.INVALID_CREDENTIALS_MESSAGE);
    }

    double medExisting = medianMs(existingWrong);
    double medMissing = medianMs(missingAccount);
    double medDbBanned = medianMs(dbBannedWrong);
    double medFpBanned = medianMs(fpBannedWrong);
    double medMalformed = medianMs(malformedHash);

    double ratioMissing = ratio(medExisting, medMissing);
    double ratioDbBanned = ratio(medExisting, medDbBanned);
    double ratioFpBanned = ratio(medExisting, medFpBanned);
    double ratioMalformed = ratio(medExisting, medMalformed);

    System.out.printf(
        "TIMING_MEDIAN_MS existing=%.2f missing=%.2f(%.2fx) dbBanned=%.2f(%.2fx) fpBanned=%.2f(%.2fx) malformed=%.2f(%.2fx)%n",
        medExisting, medMissing, ratioMissing, medDbBanned, ratioDbBanned,
        medFpBanned, ratioFpBanned, medMalformed, ratioMalformed);

    check(ratioMissing <= 1.5, "missing account timing ratio <= 1.5x (was " + ratioMissing + ")");
    check(ratioDbBanned <= 1.5, "DB-banned account timing ratio <= 1.5x (was " + ratioDbBanned + ")");
    check(ratioFpBanned <= 1.5, "FairPlay-banned account timing ratio <= 1.5x (was " + ratioFpBanned + ")");
    check(ratioMalformed <= 1.5, "malformed hash timing ratio <= 1.5x (was " + ratioMalformed + ")");

    // Correct password on banned account discloses ban status only after password match.
    LauncherAccounts.AuthOutcome dbBanCorrect =
        accounts.authenticateDetailed("banned_db", "BannedPass1!");
    check(dbBanCorrect.status() == LauncherAccounts.AuthStatus.ACCOUNT_BANNED
            && !dbBanCorrect.authenticated()
            && LauncherAccounts.ACCOUNT_BANNED_MESSAGE.equals(dbBanCorrect.message()),
        "DB-banned account with correct password returns ACCOUNT_BANNED");
    LauncherAccounts.AuthOutcome fpBanCorrect =
        accounts.authenticateDetailed("banned_fp", "FairPlayPass1!");
    check(fpBanCorrect.status() == LauncherAccounts.AuthStatus.ACCOUNT_BANNED
            && !fpBanCorrect.authenticated(),
        "FairPlay-banned account with correct password returns ACCOUNT_BANNED");

    // Verify HTTP /api/login returns identical error body across existing-wrong, missing, banned-wrong.
    HttpResponse<String> rExisting = postLogin(client, baseUrl, "alice", "WrongPass1!");
    HttpResponse<String> rMissing = postLogin(client, baseUrl, "ghost_user", "WrongPass1!");
    HttpResponse<String> rBanned = postLogin(client, baseUrl, "banned_db", "WrongPass1!");
    check(rExisting.statusCode() == 401 && rMissing.statusCode() == 401 && rBanned.statusCode() == 401,
        "HTTP login failures return 401");
    check(rExisting.body().equals(rMissing.body()) && rExisting.body().equals(rBanned.body()),
        "HTTP login error body identical across existing/missing/banned: " + rExisting.body());
    check(rExisting.body().contains(LauncherAccounts.INVALID_CREDENTIALS_MESSAGE),
        "HTTP login error body uses unified Invalid login or password. message");

    // Reset clock past idle TTL so subsequent tests start with a clean rate-limit state.
    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 10_000L);
    api.checkRateLimitSeconds("127.0.0.1", "alice");
  }

  private static void testAccountBackoffAndExponentialWindow(
      HttpClient client, String baseUrl, AtomicLong clockMs) throws Exception {
    for (int i = 1; i <= 15; i++) {
      long t0 = System.nanoTime();
      HttpResponse<String> res = postLogin(client, baseUrl, "alice", "BadPass_" + i);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
      if (i <= 5) {
        check(res.statusCode() == 401, "Attempt " + i + " expected 401, got " + res.statusCode());
        check(res.body().contains(LauncherAccounts.INVALID_CREDENTIALS_MESSAGE),
            "Attempt " + i + " has unified error message");
      } else {
        check(res.statusCode() == 429, "Attempt " + i + " expected 429, got " + res.statusCode());
        int retryAfter = parseRetryAfter(res);
        check(retryAfter == 2, "Attempt " + i + " expected Retry-After=2, got " + retryAfter);
        check(elapsedMs < 50L, "Rate-limited 429 must skip PBKDF2 (<50ms), took " + elapsedMs + "ms");
      }
    }

    // Advance clock deterministically through exponential windows: 2s -> 4s -> 8s -> 16s -> 32s -> 60s.
    long[] expectedBackoffSec = {4L, 8L, 16L, 32L, 60L, 60L};
    clockMs.addAndGet(2_000L);
    for (long expectedSec : expectedBackoffSec) {
      HttpResponse<String> failRes = postLogin(client, baseUrl, "alice", "BadPassExp");
      check(failRes.statusCode() == 401, "Post-window attempt returns 401, got " + failRes.statusCode());
      HttpResponse<String> blockedRes = postLogin(client, baseUrl, "alice", "BadPassBlocked");
      check(blockedRes.statusCode() == 429, "Immediate retry returns 429, got " + blockedRes.statusCode());
      int retryAfter = parseRetryAfter(blockedRes);
      check(retryAfter == expectedSec,
          "Expected exponential Retry-After=" + expectedSec + ", got " + retryAfter);
      clockMs.addAndGet(expectedSec * 1_000L);
    }

    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 10_000L);
  }

  private static void testSuccessResetsAccountCounter(
      HttpClient client, String baseUrl, AtomicLong clockMs) throws Exception {
    for (int i = 1; i <= 4; i++) {
      HttpResponse<String> res = postLogin(client, baseUrl, "alice", "WrongBeforeOk_" + i);
      check(res.statusCode() == 401, "Pre-success failure " + i + " expected 401");
    }
    HttpResponse<String> okRes = postLogin(client, baseUrl, "alice", "AlicePass1!");
    check(okRes.statusCode() == 200
            && okRes.body().contains("\"session\"")
            && okRes.body().contains("\"account\":\"alice\""),
        "Valid login succeeds with 200 and session payload: " + okRes.body());

    // After success, another 5 failures must return 401 before the 6th returns 429.
    for (int i = 1; i <= 5; i++) {
      HttpResponse<String> res = postLogin(client, baseUrl, "alice", "WrongAfterOk_" + i);
      check(res.statusCode() == 401, "Post-reset failure " + i + " expected 401, got " + res.statusCode());
    }
    HttpResponse<String> locked = postLogin(client, baseUrl, "alice", "WrongAfterOk_6");
    check(locked.statusCode() == 429 && parseRetryAfter(locked) >= 1,
        "6th failure after reset returns 429 with positive Retry-After");

    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 10_000L);
  }

  private static void testIpDimensionBackoff(
      HttpClient client, String baseUrl, AtomicLong clockMs) throws Exception {
    // 15 failures across 15 distinct accounts from same IP triggers IP-level backoff on 16th.
    for (int i = 1; i <= 15; i++) {
      HttpResponse<String> res = postLogin(client, baseUrl, "worker_" + i, "WrongSpray1!");
      check(res.statusCode() == 401, "IP spray attempt " + i + " expected 401, got " + res.statusCode());
    }
    HttpResponse<String> blocked = postLogin(client, baseUrl, "worker_16", "WrongSpray1!");
    check(blocked.statusCode() == 429 && parseRetryAfter(blocked) == 2,
        "16th IP spray attempt blocked with 429 + Retry-After=2, got " + blocked.statusCode());

    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 10_000L);
  }

  private static void testBoundedBackoffTableCap(LauncherApi api, AtomicLong clockMs) {
    for (int i = 0; i < 5_000; i++) {
      String fakeIp = "10." + ((i >> 16) & 255) + "." + ((i >> 8) & 255) + "." + (i & 255);
      api.recordAuthFailure(fakeIp, "forged_" + i);
      check(api.ipBackoffSize() <= LauncherApi.MAX_BACKOFF_ENTRIES,
          "ipBackoffSize exceeded 4096: " + api.ipBackoffSize());
      check(api.accountBackoffSize() <= LauncherApi.MAX_BACKOFF_ENTRIES,
          "accountBackoffSize exceeded 4096: " + api.accountBackoffSize());
    }
    check(api.ipBackoffSize() == LauncherApi.MAX_BACKOFF_ENTRIES,
        "ipBackoffSize capped at 4096");
    check(api.accountBackoffSize() == LauncherApi.MAX_BACKOFF_ENTRIES,
        "accountBackoffSize capped at 4096");

    // Advance clock past TTL and insert one fresh key -> expired entries evicted.
    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 5_000L);
    api.recordAuthFailure("192.0.2.1", "fresh_after_ttl");
    check(api.ipBackoffSize() == 1 && api.accountBackoffSize() == 1,
        "Expired backoff entries evicted cleanly; ip=" + api.ipBackoffSize()
            + " acct=" + api.accountBackoffSize());

    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 5_000L);
  }

  private static void testActiveBackoffProtectedFromEviction(LauncherApi api, AtomicLong clockMs) {
    // 1) 锁定受害账号后注入超过 MAX_BACKOFF_ENTRIES 的虚假账号失败，验证 retryAfterSeconds 不归零
    String victimAccount = "victim_backoff_acct";
    String victimAccountIp = "198.51.100.10";
    for (int i = 0; i < LauncherApi.ACCOUNT_FAILURE_THRESHOLD; i++) {
      api.recordAuthFailure(victimAccountIp, victimAccount);
    }
    long retryBefore = api.checkRateLimitSeconds(victimAccountIp, victimAccount);
    check(retryBefore > 0L, "受害账号触发退避后 retryAfterSeconds 应大于 0，实际=" + retryBefore);

    int floodCount = LauncherApi.MAX_BACKOFF_ENTRIES + 512;
    for (int i = 0; i < floodCount; i++) {
      String fakeIp = "10.99." + ((i >> 8) & 255) + "." + (i & 255);
      api.recordAuthFailure(fakeIp, "forged_evict_" + i);
      check(api.accountBackoffSize() <= LauncherApi.MAX_BACKOFF_ENTRIES,
          "accountBackoffSize 不得超过 4096，实际=" + api.accountBackoffSize());
    }
    long retryAfter = api.checkRateLimitSeconds(victimAccountIp, victimAccount);
    check(retryAfter > 0L, "注入超额虚假账号后受害账号退避不得归零，实际=" + retryAfter);
    check(api.accountBackoffSize() <= LauncherApi.MAX_BACKOFF_ENTRIES,
        "accountBackoffSize 最终不得超过 4096，实际=" + api.accountBackoffSize());

    // 2) 锁定受害 IP 后注入超过 MAX_BACKOFF_ENTRIES 的虚假 IP 失败，验证受害 IP 退避不被驱逐
    String victimIp = "203.0.113.88";
    for (int i = 0; i < LauncherApi.IP_FAILURE_THRESHOLD; i++) {
      api.recordAuthFailure(victimIp, "ip_victim_acct_" + i);
    }
    long ipRetryBefore = api.checkRateLimitSeconds(victimIp, "clean_account");
    check(ipRetryBefore > 0L, "受害 IP 触发退避后 retryAfterSeconds 应大于 0，实际=" + ipRetryBefore);

    for (int i = 0; i < floodCount; i++) {
      String fakeIp = "10.88." + ((i >> 8) & 255) + "." + (i & 255);
      api.recordAuthFailure(fakeIp, "forged_ip_evict_" + i);
      check(api.ipBackoffSize() <= LauncherApi.MAX_BACKOFF_ENTRIES,
          "ipBackoffSize 不得超过 4096，实际=" + api.ipBackoffSize());
    }
    long ipRetryAfter = api.checkRateLimitSeconds(victimIp, "clean_account");
    check(ipRetryAfter > 0L, "注入超额虚假 IP 后受害 IP 退避不得归零，实际=" + ipRetryAfter);

    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 5_000L);
  }

  private static void testFullLockSaturationPreservesExistingBackoffs(
      LauncherApi api, AtomicLong clockMs) {
    // 将 accountBackoff 全部 4096 个槽位均打入活跃退避状态
    for (int i = 0; i < LauncherApi.MAX_BACKOFF_ENTRIES; i++) {
      String ip = "10.77." + ((i >> 8) & 255) + "." + (i & 255);
      String acct = "sat_locked_" + i;
      for (int attempt = 0; attempt < LauncherApi.ACCOUNT_FAILURE_THRESHOLD; attempt++) {
        api.recordAuthFailure(ip, acct);
      }
    }
    check(api.accountBackoffSize() == LauncherApi.MAX_BACKOFF_ENTRIES,
        "全锁满容后 accountBackoffSize 应等于 4096，实际=" + api.accountBackoffSize());

    // 注入新的未锁虚假账号失败，不得驱逐任何已锁账号且不超上限
    for (int i = 0; i < 64; i++) {
      api.recordAuthFailure("10.78.0." + i, "sat_overflow_" + i);
      check(api.accountBackoffSize() == LauncherApi.MAX_BACKOFF_ENTRIES,
          "全锁满容拒写新未锁项时 accountBackoffSize 应保持 4096");
    }
    int[] probeIndices = {0, 1, LauncherApi.MAX_BACKOFF_ENTRIES / 2, LauncherApi.MAX_BACKOFF_ENTRIES - 1};
    for (int idx : probeIndices) {
      String ip = "10.77." + ((idx >> 8) & 255) + "." + (idx & 255);
      check(api.checkRateLimitSeconds(ip, "sat_locked_" + idx) > 0L,
          "全锁满容后已锁槽位 " + idx + " 不得被驱逐");
    }

    // 过期后自动回收并恢复新键追踪
    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 5_000L);
    api.recordAuthFailure("192.0.2.99", "sat_recovered");
    check(api.accountBackoffSize() == 1,
        "全锁过期后应回收并恢复新键追踪，实际=" + api.accountBackoffSize());
    clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 5_000L);
  }

  private static void testConcurrencySemaphoreAntiStarvation(
      HttpClient client, String baseUrl, AtomicLong clockMs) throws Exception {
    HttpClient statusClient =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    // Warm up dedicated /api/status client & connection before measuring under concurrent flood.
    for (int i = 0; i < 3; i++) {
      HttpResponse<String> warmStatus = getStatus(statusClient, baseUrl);
      check(warmStatus.statusCode() == 200, "Warmup /api/status returned 200");
    }

    int concurrentLogins = 6;
    ExecutorService pool = Executors.newFixedThreadPool(concurrentLogins + 1);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<HttpResponse<String>>> loginFutures = new ArrayList<>();
    try {
      for (int i = 1; i <= concurrentLogins; i++) {
        final String account = "worker_" + i;
        loginFutures.add(pool.submit(() -> {
          startGate.await();
          return postLogin(client, baseUrl, account, "ConcurrentWrong1!");
        }));
      }
      startGate.countDown();
      // Give login requests a brief moment to occupy the 2 auth permits.
      Thread.sleep(30L);

      long statusStart = System.nanoTime();
      HttpResponse<String> statusRes = getStatus(statusClient, baseUrl);
      long statusMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - statusStart);
      System.out.printf("CONCURRENT_STATUS_MS=%d status=%d%n", statusMs, statusRes.statusCode());
      check(statusRes.statusCode() == 200 && statusRes.body().contains("\"status\":\"ready\""),
          "/api/status returned 200 ready under concurrent login flood");
      check(statusMs < 50L, "/api/status responded in < 50ms under flood (was " + statusMs + "ms)");

      int count429 = 0;
      int count401 = 0;
      for (Future<HttpResponse<String>> future : loginFutures) {
        HttpResponse<String> res = future.get(10, TimeUnit.SECONDS);
        if (res.statusCode() == 429) {
          count429++;
          check(parseRetryAfter(res) == 1, "Semaphore-rejected 429 must have Retry-After: 1");
        } else if (res.statusCode() == 401) {
          count401++;
        } else {
          throw new AssertionError("Unexpected login status under concurrency: " + res.statusCode());
        }
      }
      System.out.printf("CONCURRENT_LOGIN_RESULTS ok401=%d throttled429=%d%n", count401, count429);
      check(count429 >= 1, "Expected at least one 429 when 6 logins compete for 2 permits");
      check(count401 >= 2, "Expected at least 2 logins to complete with 401");
    } finally {
      pool.shutdownNow();
      clockMs.addAndGet(LauncherApi.BACKOFF_IDLE_TTL_MS + 10_000L);
    }
  }

  private static long measureAuth(
      LauncherAccounts accounts,
      String login,
      String password,
      LauncherAccounts.AuthStatus expectedStatus,
      String expectedMessage)
      throws Exception {
    long t0 = System.nanoTime();
    LauncherAccounts.AuthOutcome outcome = accounts.authenticateDetailed(login, password);
    long elapsedNs = System.nanoTime() - t0;
    check(outcome.status() == expectedStatus,
        "Expected status " + expectedStatus + " for " + login + ", got " + outcome.status());
    check(expectedMessage.equals(outcome.message()),
        "Expected message '" + expectedMessage + "', got '" + outcome.message() + "'");
    return elapsedNs;
  }

  private static double medianMs(long[] nanos) {
    long[] copy = Arrays.copyOf(nanos, nanos.length);
    Arrays.sort(copy);
    return copy[copy.length / 2] / 1_000_000.0;
  }

  private static double ratio(double a, double b) {
    double hi = Math.max(a, b);
    double lo = Math.max(0.001, Math.min(a, b));
    return hi / lo;
  }

  private static HttpResponse<String> postLogin(
      HttpClient client, String baseUrl, String account, String password) throws Exception {
    String form =
        "account=" + URLEncoder.encode(account, StandardCharsets.UTF_8)
            + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(baseUrl + "/api/login"))
            .header("X-JFZR-Control", CONTROL_KEY)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofString(form))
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

  private static int parseRetryAfter(HttpResponse<String> res) {
    String header = res.headers().firstValue("Retry-After").orElse("");
    check(!header.isBlank(), "Missing Retry-After header on 429 response");
    int value = Integer.parseInt(header.trim());
    check(value > 0, "Retry-After must be positive integer, got " + value);
    return value;
  }

  private static int findFreePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
