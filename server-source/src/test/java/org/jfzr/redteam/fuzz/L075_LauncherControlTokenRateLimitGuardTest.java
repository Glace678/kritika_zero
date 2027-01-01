// 【模块职责】验证 L075_LauncherControlTokenRateLimitGuard 控制密钥、管理令牌与纯源 IP 登录喷射的 429 限流契约。
// 【上游入口与下游输出】独立 main 入口注入可控单调毫秒时钟执行确定性单测与本地回环 HTTP 接线验证，输出可审查验证日志。
// 【线程模型与不变量】覆盖单线程边界断言、多线程并发读写压测与有界容量驱逐，不触碰存量业务代码或数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增桶维度或调整退避阶梯时同步更新对应断言矩阵。
package org.jfzr.redteam.fuzz;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L075_LauncherControlTokenRateLimitGuard;
import org.jfzr.redteam.guards.L075_LauncherControlTokenRateLimitGuard.Decision;
import org.jfzr.redteam.guards.L075_LauncherControlTokenRateLimitGuard.Dimension;

public final class L075_LauncherControlTokenRateLimitGuardTest {
  private static int assertions;

  private L075_LauncherControlTokenRateLimitGuardTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L075 control/token guard check failed: " + label);
    }
  }

  private static void testConstantTimeEquals() {
    String valid = "jfzr-secret-token-0123456789abcdef";
    check(
        L075_LauncherControlTokenRateLimitGuard.constantTimeEquals(valid, valid),
        "exact secret/token match must succeed");
    check(
        !L075_LauncherControlTokenRateLimitGuard.constantTimeEquals(valid, valid + "z"),
        "mismatched secret/token must fail");
    check(
        !L075_LauncherControlTokenRateLimitGuard.constantTimeEquals(valid, ""),
        "empty provided value must fail");
    check(
        !L075_LauncherControlTokenRateLimitGuard.constantTimeEquals(valid, "   \t\r\n "),
        "blank provided value must fail");
    check(
        !L075_LauncherControlTokenRateLimitGuard.constantTimeEquals(valid, null),
        "null provided value must fail");
    check(
        !L075_LauncherControlTokenRateLimitGuard.constantTimeEquals("", ""),
        "empty expected value must fail");
    check(
        !L075_LauncherControlTokenRateLimitGuard.constantTimeEquals("   ", "   "),
        "blank expected value must fail");
    check(
        !L075_LauncherControlTokenRateLimitGuard.constantTimeEquals(null, valid),
        "null expected value must fail");
    System.out.println("[PASS] constant_time_equals assertions=" + assertions);
  }

  private static void testControlSecretThresholdBackoffAndExpiry() {
    AtomicLong clockMs = new AtomicLong(100_000L);
    L075_LauncherControlTokenRateLimitGuard guard =
        new L075_LauncherControlTokenRateLimitGuard(clockMs::get);
    String ip = "127.0.0.1";

    for (int attempt = 1; attempt <= 5; attempt++) {
      Decision preCheck = guard.checkControlSecret(ip);
      check(preCheck.allowed(), "control attempt " + attempt + " preCheck must be allowed");
      check(preCheck.retryAfterSeconds() == 0L, "control attempt " + attempt + " retryAfter=0");
      check(
          preCheck.dimension() == Dimension.CONTROL_SECRET,
          "control preCheck dimension must be CONTROL_SECRET");
      guard.recordControlSecretFailure(ip);
    }

    Decision sixthPreCheck = guard.checkControlSecret(ip);
    check(!sixthPreCheck.allowed(), "control 6th request preCheck must be rejected");
    check(
        sixthPreCheck.retryAfterSeconds() >= 2L,
        "control 6th request retryAfterSeconds>=2, got " + sixthPreCheck.retryAfterSeconds());
    check(sixthPreCheck.failureCount() == 5, "control 6th request failureCount must be 5");
    check(
        sixthPreCheck.dimension() == Dimension.CONTROL_SECRET,
        "control 6th request dimension must be CONTROL_SECRET");

    long[] expectedBackoffs = {4L, 8L, 16L, 32L, 60L, 60L};
    for (int idx = 0; idx < expectedBackoffs.length; idx++) {
      long prevRetry = guard.checkControlSecret(ip).retryAfterSeconds();
      clockMs.addAndGet(prevRetry * 1000L);
      check(guard.checkControlSecret(ip).allowed(), "control bucket unlocks after backoff expires");
      Decision afterFail = guard.recordControlSecretFailure(ip);
      check(!afterFail.allowed(), "subsequent control failure must lock again");
      check(
          afterFail.retryAfterSeconds() == expectedBackoffs[idx],
          "exponential backoff step "
              + idx
              + " expected="
              + expectedBackoffs[idx]
              + " got="
              + afterFail.retryAfterSeconds());
    }

    clockMs.addAndGet(60_000L);
    check(guard.checkControlSecret(ip).allowed(), "control unlocks at 60s expiry");
    clockMs.addAndGet(L075_LauncherControlTokenRateLimitGuard.DEFAULT_IDLE_TTL_MS);
    Decision afterTtl = guard.checkControlSecret(ip);
    check(
        afterTtl.allowed() && afterTtl.failureCount() == 0,
        "control idle TTL expiry must reset failureCount to 0");
    System.out.println("[PASS] control_secret_threshold_backoff_and_expiry assertions=" + assertions);
  }

  private static void testAdminTokenIsolationAndSuccessClear() {
    AtomicLong clockMs = new AtomicLong(200_000L);
    L075_LauncherControlTokenRateLimitGuard guard =
        new L075_LauncherControlTokenRateLimitGuard(clockMs::get);
    String ip = "10.0.0.7";
    String otherIp = "10.0.0.8";

    for (int attempt = 1; attempt <= 5; attempt++) {
      Decision preCheck = guard.checkAdminToken(ip);
      check(preCheck.allowed(), "admin attempt " + attempt + " preCheck must be allowed");
      guard.recordAdminTokenFailure(ip);
    }

    Decision sixth = guard.checkAdminToken(ip);
    check(!sixth.allowed(), "admin 6th request must be rejected");
    check(sixth.retryAfterSeconds() == 2L, "admin 6th retryAfter must be 2s");
    check(sixth.dimension() == Dimension.ADMIN_TOKEN, "admin dimension must be ADMIN_TOKEN");

    check(
        guard.checkControlSecret(ip).allowed(),
        "admin lockout must NOT pollute controlSecretBucket for same IP");
    check(
        guard.checkLoginSpray(ip).allowed(),
        "admin lockout must NOT pollute loginSprayIpBucket for same IP");
    check(
        guard.checkAdminToken(otherIp).allowed(),
        "admin lockout on ip must NOT affect otherIp");

    clockMs.addAndGet(2_000L);
    check(guard.checkAdminToken(ip).allowed(), "admin unlocks after 2s");
    guard.recordAdminTokenSuccess(ip);
    Decision afterSuccess = guard.checkAdminToken(ip);
    check(
        afterSuccess.allowed() && afterSuccess.failureCount() == 0,
        "valid admin token success must clear failure count immediately");
    check(guard.adminTokenBucketSize() == 0, "cleared admin bucket must be removed");
    System.out.println("[PASS] admin_token_isolation_and_success_clear assertions=" + assertions);
  }

  private static void testLoginSprayHorizontalProtection() {
    AtomicLong clockMs = new AtomicLong(300_000L);
    L075_LauncherControlTokenRateLimitGuard guard =
        new L075_LauncherControlTokenRateLimitGuard(clockMs::get);
    String attackerIp = "192.168.50.10";
    String innocentIp = "192.168.50.11";

    for (int i = 1; i <= 15; i++) {
      Decision preCheck = guard.checkLoginSpray(attackerIp);
      check(preCheck.allowed(), "login spray attempt " + i + " preCheck must be allowed");
      guard.recordLoginSprayFailure(attackerIp, "spray_user_" + i);
    }

    Decision sixteenth = guard.checkLoginSpray(attackerIp);
    check(!sixteenth.allowed(), "16th login attempt across 15 distinct accounts must trip IP spray");
    check(sixteenth.retryAfterSeconds() >= 2L, "login spray retryAfterSeconds>=2");
    check(sixteenth.failureCount() == 15, "login spray failureCount must be 15");
    check(
        sixteenth.dimension() == Dimension.LOGIN_SPRAY_IP,
        "login spray dimension must be LOGIN_SPRAY_IP");

    check(
        guard.checkLoginSpray(innocentIp).allowed(),
        "innocent IP must remain unaffected by attacker IP spray");
    check(
        guard.checkControlSecret(attackerIp).allowed(),
        "login spray lockout must NOT pollute controlSecretBucket");
    check(
        guard.checkAdminToken(attackerIp).allowed(),
        "login spray lockout must NOT pollute adminTokenBucket");

    guard.clearLoginSpray(attackerIp);
    check(
        guard.checkLoginSpray(attackerIp).allowed()
            && guard.checkLoginSpray(attackerIp).failureCount() == 0,
        "clearLoginSpray must reset attacker IP spray state");
    System.out.println("[PASS] login_spray_horizontal_protection assertions=" + assertions);
  }

  private static void testBoundedEvictionUnderOverflow() {
    AtomicLong clockMs = new AtomicLong(400_000L);
    int maxEntries = 64;
    L075_LauncherControlTokenRateLimitGuard guard =
        new L075_LauncherControlTokenRateLimitGuard(
            5, 5, 15, 2_000L, 60_000L, 10_000L, maxEntries, clockMs::get);

    for (int i = 0; i < 200; i++) {
      clockMs.addAndGet(10L);
      String ip = "203.0.113." + i;
      guard.recordControlSecretFailure(ip);
      guard.recordAdminTokenFailure(ip);
      guard.recordLoginSprayFailure(ip, "acc_" + i);
      check(
          guard.controlSecretBucketSize() <= maxEntries,
          "controlSecretBucketSize must not exceed " + maxEntries);
      check(
          guard.adminTokenBucketSize() <= maxEntries,
          "adminTokenBucketSize must not exceed " + maxEntries);
      check(
          guard.loginSprayIpBucketSize() <= maxEntries,
          "loginSprayIpBucketSize must not exceed " + maxEntries);
    }

    check(
        guard.checkControlSecret("203.0.113.0").failureCount() == 0,
        "oldest IP must have been evicted first");
    check(
        guard.checkControlSecret("203.0.113.199").failureCount() == 1,
        "newest IP must remain retained");

    clockMs.addAndGet(15_000L);
    guard.recordControlSecretFailure("198.51.100.1");
    check(
        guard.controlSecretBucketSize() == 1,
        "expired entries must be purged during eviction before keeping fresh IP");
    System.out.println("[PASS] bounded_eviction_under_overflow assertions=" + assertions);
  }

  private static void testHttpOneLineWiringEndToEnd() throws Exception {
    AtomicLong clockMs = new AtomicLong(500_000L);
    L075_LauncherControlTokenRateLimitGuard guard =
        new L075_LauncherControlTokenRateLimitGuard(clockMs::get);
    String expectedControl = "super-secret-control-key-999";
    String expectedAdmin = "super-secret-admin-token-888";

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/status",
        exchange -> {
          try {
            if (!guard.verifyControlSecretOrReply(exchange, expectedControl)) {
              return;
            }
            byte[] ok = "{\"status\":\"ready\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
          } finally {
            exchange.close();
          }
        });
    server.createContext(
        "/api/experience",
        exchange -> {
          try {
            if (!guard.verifyAdminTokenOrReply(exchange, expectedAdmin, "127.0.0.1")) {
              return;
            }
            byte[] ok = "{\"multiplier\":2}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
          } finally {
            exchange.close();
          }
        });
    server.start();
    try {
      int port = server.getAddress().getPort();
      HttpClient client = HttpClient.newHttpClient();
      URI statusUri = URI.create("http://127.0.0.1:" + port + "/api/status");
      URI expUri = URI.create("http://127.0.0.1:" + port + "/api/experience");

      for (int i = 1; i <= 5; i++) {
        HttpRequest req =
            HttpRequest.newBuilder(statusUri)
                .header(L075_LauncherControlTokenRateLimitGuard.CONTROL_SECRET_HEADER, "wrong-" + i)
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        check(resp.statusCode() == 403, "HTTP control attempt " + i + " expected 403");
        check(!resp.body().contains("wrong-" + i), "HTTP 403 must never echo provided secret");
        check(!resp.body().contains(expectedControl), "HTTP 403 must never echo expected secret");
      }

      HttpRequest sixthControl =
          HttpRequest.newBuilder(statusUri)
              .header(L075_LauncherControlTokenRateLimitGuard.CONTROL_SECRET_HEADER, "wrong-6")
              .GET()
              .build();
      HttpResponse<String> resp6 = client.send(sixthControl, HttpResponse.BodyHandlers.ofString());
      check(resp6.statusCode() == 429, "HTTP control 6th attempt expected 429");
      String retryHeader = resp6.headers().firstValue("Retry-After").orElse("0");
      check(Long.parseLong(retryHeader) >= 2L, "HTTP 429 Retry-After header must be >= 2");

      clockMs.addAndGet(2_000L);
      HttpRequest validControl =
          HttpRequest.newBuilder(statusUri)
              .header(L075_LauncherControlTokenRateLimitGuard.CONTROL_SECRET_HEADER, expectedControl)
              .GET()
              .build();
      HttpResponse<String> okControl =
          client.send(validControl, HttpResponse.BodyHandlers.ofString());
      check(okControl.statusCode() == 200, "HTTP valid control after expiry expected 200");

      for (int i = 1; i <= 5; i++) {
        HttpRequest req =
            HttpRequest.newBuilder(expUri)
                .header(L075_LauncherControlTokenRateLimitGuard.ADMIN_TOKEN_HEADER, "bad-adm-" + i)
                .POST(HttpRequest.BodyPublishers.ofString("multiplier=2"))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        check(resp.statusCode() == 403, "HTTP admin attempt " + i + " expected 403");
        check(!resp.body().contains("bad-adm-" + i), "HTTP 403 must never echo provided token");
        check(!resp.body().contains(expectedAdmin), "HTTP 403 must never echo expected token");
      }

      HttpRequest sixthAdmin =
          HttpRequest.newBuilder(expUri)
              .header(L075_LauncherControlTokenRateLimitGuard.ADMIN_TOKEN_HEADER, "bad-adm-6")
              .POST(HttpRequest.BodyPublishers.ofString("multiplier=2"))
              .build();
      HttpResponse<String> admResp6 = client.send(sixthAdmin, HttpResponse.BodyHandlers.ofString());
      check(admResp6.statusCode() == 429, "HTTP admin 6th attempt expected 429");
      String admRetry = admResp6.headers().firstValue("Retry-After").orElse("0");
      check(Long.parseLong(admRetry) >= 2L, "HTTP admin 429 Retry-After must be >= 2");

      clockMs.addAndGet(2_000L);
      HttpRequest validAdmin =
          HttpRequest.newBuilder(expUri)
              .header(L075_LauncherControlTokenRateLimitGuard.ADMIN_TOKEN_HEADER, expectedAdmin)
              .POST(HttpRequest.BodyPublishers.ofString("multiplier=2"))
              .build();
      HttpResponse<String> okAdmin = client.send(validAdmin, HttpResponse.BodyHandlers.ofString());
      check(okAdmin.statusCode() == 200, "HTTP valid admin after expiry expected 200");
    } finally {
      server.stop(0);
    }
    System.out.println("[PASS] http_one_line_wiring_end_to_end assertions=" + assertions);
  }

  private static void testConcurrentThreadSafety() throws Exception {
    AtomicLong clockMs = new AtomicLong(600_000L);
    int maxEntries = 128;
    L075_LauncherControlTokenRateLimitGuard guard =
        new L075_LauncherControlTokenRateLimitGuard(
            5, 5, 15, 2_000L, 60_000L, 60_000L, maxEntries, clockMs::get);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Void>> tasks = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        int workerId = t;
        tasks.add(
            () -> {
              for (int i = 0; i < 200; i++) {
                String ip = "10." + workerId + ".0." + (i % 64);
                guard.checkControlSecret(ip);
                guard.recordControlSecretFailure(ip);
                guard.checkAdminToken(ip);
                guard.recordAdminTokenFailure(ip);
                guard.checkLoginSpray(ip);
                guard.recordLoginSprayFailure(ip, "u_" + i);
                if (i % 25 == 0) {
                  guard.recordControlSecretSuccess(ip);
                  guard.recordAdminTokenSuccess(ip);
                  guard.clearLoginSpray(ip);
                }
              }
              return null;
            });
      }
      List<Future<Void>> futures = pool.invokeAll(tasks);
      for (Future<Void> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(
        guard.controlSecretBucketSize() <= maxEntries,
        "concurrent controlSecretBucketSize within bound");
    check(
        guard.adminTokenBucketSize() <= maxEntries,
        "concurrent adminTokenBucketSize within bound");
    check(
        guard.loginSprayIpBucketSize() <= maxEntries,
        "concurrent loginSprayIpBucketSize within bound");
    System.out.println("[PASS] concurrent_thread_safety assertions=" + assertions);
  }

  public static void main(String[] args) throws Exception {
    testConstantTimeEquals();
    testControlSecretThresholdBackoffAndExpiry();
    testAdminTokenIsolationAndSuccessClear();
    testLoginSprayHorizontalProtection();
    testBoundedEvictionUnderOverflow();
    testHttpOneLineWiringEndToEnd();
    testConcurrentThreadSafety();
    System.out.println(
        "L075_LauncherControlTokenRateLimitGuardTest OK (assertions=" + assertions + ")");
  }
}
