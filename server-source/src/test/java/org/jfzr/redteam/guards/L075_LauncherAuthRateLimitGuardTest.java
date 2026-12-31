// 【模块职责】验证 L075_LauncherAuthRateLimitGuard 常量时间校验、双维度限流、指数退避、恢复清零与容量上限。
// 【上游入口与下游输出】独立 main 注入可控纳秒时钟执行零 sleep 单元测试并输出断言回执。
// 【线程模型与不变量】包含确定性单线程断言与多线程并发压力测试，不触碰真实数据库或网络端口。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增限流维度或退避参数时同步补充边界与并发用例。
package org.jfzr.redteam.guards;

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class L075_LauncherAuthRateLimitGuardTest {
  private static final long SEC = TimeUnit.SECONDS.toNanos(1L);
  private static int assertions;

  private L075_LauncherAuthRateLimitGuardTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L075 guard check failed: " + label);
    }
  }

  private static void testConstantTimeSecretValidation() {
    String validSecret = "jfzr-launcher-secret-0123456789abcdef0123456789";
    check(
        L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime(validSecret, validSecret),
        "exact secret match should pass");
    check(
        !L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime(
            validSecret, validSecret + "x"),
        "mismatched secret should fail");
    check(
        !L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime(validSecret, ""),
        "empty provided secret must be rejected");
    check(
        !L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime(validSecret, "   \t\n  "),
        "whitespace provided secret must be rejected");
    check(
        !L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime(validSecret, null),
        "null provided secret must be rejected");
    check(
        !L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime("", ""),
        "empty expected secret must be rejected");
    check(
        !L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime("   ", "   "),
        "blank expected secret must be rejected");
    check(
        !L075_LauncherAuthRateLimitGuard.verifyControlKeyConstantTime(null, validSecret),
        "null expected secret must be rejected");
  }

  private static void testControlKey20FailuresAndExponentialBackoff() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    L075_LauncherAuthRateLimitGuard guard = new L075_LauncherAuthRateLimitGuard(clock::get);
    String ip = "127.0.0.1";
    long[] expectedBackoffs = {5L, 10L, 20L, 40L, 80L, 160L, 300L};

    int rejectedCount = 0;
    for (int attempt = 1; attempt <= 20; attempt++) {
      L075_LauncherAuthRateLimitGuard.Decision decision = guard.recordControlKeyFailure(ip);
      check(decision.failureCount() == attempt, "control failureCount=" + attempt);
      if (attempt < 5) {
        check(decision.allowed(), "control attempt " + attempt + " below threshold allowed");
        check(decision.retryAfterSeconds() == 0L, "no retryAfter before threshold");
      } else {
        rejectedCount++;
        long expectedRetry = expectedBackoffs[Math.min(attempt - 5, expectedBackoffs.length - 1)];
        check(!decision.allowed(), "control attempt " + attempt + " must trigger 429");
        check(
            decision.retryAfterSeconds() == expectedRetry,
            "control attempt " + attempt + " expected retryAfter=" + expectedRetry
                + " got " + decision.retryAfterSeconds());
        L075_LauncherAuthRateLimitGuard.Decision preCheck = guard.checkControlKey(ip);
        check(!preCheck.allowed() && preCheck.retryAfterSeconds() == expectedRetry,
            "pre-check must short-circuit with 429");
      }
    }
    check(rejectedCount == 16, "20 control failures with threshold 5 must yield 16 locked decisions");
  }

  private static void testLogin15FailuresDualDimension() {
    AtomicLong clock = new AtomicLong(5_000_000_000L);
    L075_LauncherAuthRateLimitGuard guard = new L075_LauncherAuthRateLimitGuard(clock::get);

    // 1. Same IP + same account 15 consecutive failures.
    int lockedCount = 0;
    for (int attempt = 1; attempt <= 15; attempt++) {
      L075_LauncherAuthRateLimitGuard.Decision d = guard.recordLoginFailure("10.0.0.1", "player1");
      if (attempt < 5) {
        check(d.allowed(), "login attempt " + attempt + " should still allow retry");
      } else {
        lockedCount++;
        check(!d.allowed() && d.retryAfterSeconds() >= 5L, "login attempt " + attempt + " locked");
      }
    }
    check(lockedCount == 11, "15 login failures with threshold 5 must yield 11 locked decisions");

    // 2. Rotating IPs attacking one target account -> account dimension locks out.
    for (int i = 1; i <= 5; i++) {
      L075_LauncherAuthRateLimitGuard.Decision d =
          guard.recordLoginFailure("192.168.1." + i, "victimUser");
      if (i == 5) {
        check(!d.allowed() && d.retryAfterSeconds() == 5L, "account dimension must lock");
      }
    }
    check(
        !guard.checkLogin("203.0.113.99", "VICTIMUSER").allowed(),
        "case-insensitive account lockout must block fresh IP");

    // 3. Single IP spraying distinct accounts -> IP dimension locks out.
    for (int i = 1; i <= 5; i++) {
      L075_LauncherAuthRateLimitGuard.Decision d =
          guard.recordLoginFailure("198.51.100.7", "spray_" + i);
      if (i == 5) {
        check(!d.allowed() && d.retryAfterSeconds() == 5L, "IP dimension must lock");
      }
    }
    check(
        !guard.checkLogin("198.51.100.7", "brandNewAccount").allowed(),
        "IP lockout must block fresh account from same IP");
  }

  private static void testBackoffRecoveryAndWindowReset() {
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    L075_LauncherAuthRateLimitGuard guard = new L075_LauncherAuthRateLimitGuard(clock::get);
    String ip = "127.0.0.2";

    for (int i = 0; i < 5; i++) {
      guard.recordControlKeyFailure(ip);
    }
    check(!guard.checkControlKey(ip).allowed(), "locked immediately after 5th failure");

    // Advance 4 seconds -> still locked with 1s remaining.
    clock.addAndGet(4L * SEC);
    L075_LauncherAuthRateLimitGuard.Decision stillLocked = guard.checkControlKey(ip);
    check(!stillLocked.allowed() && stillLocked.retryAfterSeconds() == 1L, "1s remaining");

    // Advance 1 more second (total 5s) -> unlocked!
    clock.addAndGet(1L * SEC);
    L075_LauncherAuthRateLimitGuard.Decision recovered = guard.checkControlKey(ip);
    check(recovered.allowed() && recovered.retryAfterSeconds() == 0L, "recovered after 5s backoff");

    // Another failure within the 60s window escalates to 10s backoff.
    L075_LauncherAuthRateLimitGuard.Decision escalated = guard.recordControlKeyFailure(ip);
    check(!escalated.allowed() && escalated.retryAfterSeconds() == 10L, "escalated to 10s");

    // Advance past 60s full window -> failure count resets to 0.
    clock.addAndGet(61L * SEC);
    L075_LauncherAuthRateLimitGuard.Decision fresh = guard.checkControlKey(ip);
    check(fresh.allowed() && fresh.failureCount() == 0, "window expiry resets failure count");
  }

  private static void testSuccessClearsFailureCount() {
    AtomicLong clock = new AtomicLong(20_000_000_000L);
    L075_LauncherAuthRateLimitGuard guard = new L075_LauncherAuthRateLimitGuard(clock::get);

    // Control key: 2 occasional mistakes, then success resets count to 0.
    guard.recordControlKeyFailure("127.0.0.3");
    guard.recordControlKeyFailure("127.0.0.3");
    check(guard.checkControlKey("127.0.0.3").failureCount() == 2, "2 control failures recorded");
    guard.recordControlKeySuccess("127.0.0.3");
    L075_LauncherAuthRateLimitGuard.Decision afterControlOk = guard.checkControlKey("127.0.0.3");
    check(afterControlOk.allowed() && afterControlOk.failureCount() == 0, "control count cleared");

    // Login: 3 wrong passwords, then valid login clears both IP and account counters.
    for (int i = 0; i < 3; i++) {
      guard.recordLoginFailure("127.0.0.4", "legitPlayer");
    }
    check(guard.checkLogin("127.0.0.4", "legitPlayer").failureCount() == 3, "3 login failures");
    guard.recordLoginSuccess("127.0.0.4", "legitPlayer");
    L075_LauncherAuthRateLimitGuard.Decision afterLoginOk =
        guard.checkLogin("127.0.0.4", "legitPlayer");
    check(afterLoginOk.allowed() && afterLoginOk.failureCount() == 0, "login count cleared");
  }

  private static void testHighCardinalityBucketCapAntiOom() {
    AtomicLong clock = new AtomicLong(30_000_000_000L);
    int cap = 4096;
    L075_LauncherAuthRateLimitGuard guard = new L075_LauncherAuthRateLimitGuard(clock::get);

    // Insert 5500 unique spoofed IPs and random accounts.
    for (int i = 0; i < 5500; i++) {
      clock.addAndGet(1_000L);
      guard.recordLoginFailure("10." + (i / 256) + "." + (i % 256) + ".1", "rand_acct_" + i);
      guard.recordControlKeyFailure("172.16." + (i / 256) + "." + (i % 256));
    }
    check(guard.controlKeyBucketCount() <= cap, "controlKey buckets capped <= 4096");
    check(guard.loginIpBucketCount() <= cap, "loginIp buckets capped <= 4096");
    check(guard.loginAccountBucketCount() <= cap, "loginAccount buckets capped <= 4096");

    // Advance past window so all old buckets expire, then insert 1 new entry -> expired purged.
    clock.addAndGet(65L * SEC);
    guard.recordLoginFailure("10.99.99.99", "fresh_after_expiry");
    check(guard.loginIpBucketCount() == 1, "expired loginIp buckets must be purged");
    check(guard.loginAccountBucketCount() == 1, "expired loginAccount buckets must be purged");
  }

  private static void testConcurrentThreadSafety() throws Exception {
    AtomicLong clock = new AtomicLong(50_000_000_000L);
    int cap = 256;
    L075_LauncherAuthRateLimitGuard guard =
        new L075_LauncherAuthRateLimitGuard(5, 60L, 5L, 300L, cap, clock::get);

    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        final int workerId = t;
        tasks.add(
            () -> {
              int ops = 0;
              for (int i = 0; i < 200; i++) {
                String ip = "10.0." + workerId + "." + (i % 80);
                String acct = "user_" + workerId + "_" + (i % 80);
                guard.checkLogin(ip, acct);
                guard.recordLoginFailure(ip, acct);
                if (i % 17 == 0) {
                  guard.recordLoginSuccess(ip, acct);
                }
                ops++;
              }
              return ops;
            });
      }
      List<Future<Integer>> futures = pool.invokeAll(tasks);
      int totalOps = 0;
      for (Future<Integer> f : futures) {
        totalOps += f.get();
      }
      check(totalOps == 1600, "all concurrent operations completed");
      check(guard.loginIpBucketCount() <= cap, "concurrent loginIp buckets <= cap");
      check(guard.loginAccountBucketCount() <= cap, "concurrent loginAccount buckets <= cap");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testHttpExchangeOneLineWiring() throws Exception {
    AtomicLong clock = new AtomicLong(100_000_000_000L);
    L075_LauncherAuthRateLimitGuard guard = new L075_LauncherAuthRateLimitGuard(clock::get);
    String secret = "jfzr-valid-launcher-control-key-0123456789abcdef";
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/status",
        exchange -> {
          try {
            if (!guard.verifyControlKeyOrReply(exchange, secret)) {
              return;
            }
            byte[] ok = "{\"status\":\"ready\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
          } finally {
            exchange.close();
          }
        });
    server.start();
    try {
      HttpClient client = HttpClient.newHttpClient();
      URI statusUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/status");
      for (int i = 1; i <= 6; i++) {
        HttpRequest badReq =
            HttpRequest.newBuilder(statusUri).header("X-JFZR-Control", "wrong-" + i).GET().build();
        HttpResponse<String> resp = client.send(badReq, HttpResponse.BodyHandlers.ofString());
        if (i < 5) {
          check(resp.statusCode() == 403, "HTTP attempt " + i + " expected 403");
        } else {
          check(resp.statusCode() == 429, "HTTP attempt " + i + " expected 429");
          check(
              "5".equals(resp.headers().firstValue("Retry-After").orElse("")),
              "HTTP 429 must include Retry-After: 5");
        }
      }
      clock.addAndGet(5L * SEC);
      HttpRequest okReq =
          HttpRequest.newBuilder(statusUri).header("X-JFZR-Control", secret).GET().build();
      HttpResponse<String> okResp = client.send(okReq, HttpResponse.BodyHandlers.ofString());
      check(okResp.statusCode() == 200, "valid control key after backoff must return 200");
      check(guard.controlKeyBucketCount() == 0, "valid control key clears bucket");
    } finally {
      server.stop(0);
    }
  }

  public static void main(String[] args) throws Exception {
    testConstantTimeSecretValidation();
    testControlKey20FailuresAndExponentialBackoff();
    testLogin15FailuresDualDimension();
    testBackoffRecoveryAndWindowReset();
    testSuccessClearsFailureCount();
    testHighCardinalityBucketCapAntiOom();
    testConcurrentThreadSafety();
    testHttpExchangeOneLineWiring();
    System.out.println("L075_LauncherAuthRateLimitGuardTest OK (" + assertions + " assertions)");
  }
}
