import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

/**
 * Adversarial regression tests for AdminAuth composite backoff keys, per-IP login slot isolation,
 * and optional trusted reverse-proxy X-Forwarded-For IP resolution.
 */
public final class AdminAuthBackoffAndSlotRegression {
  private static final String TEST_PASSWORD = "Admin-" + UUID.randomUUID();
  private static final String WRONG_PASSWORD = "Wrong-" + UUID.randomUUID();
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(3))
          .build();
  private static int assertions;

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static Map<String, char[]> newSecrets() {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", TEST_PASSWORD.toCharArray());
    secrets.put("operator", TEST_PASSWORD.toCharArray());
    secrets.put("viewer", TEST_PASSWORD.toCharArray());
    return secrets;
  }

  private static HttpResponse<String> postLogin(
      URI base, String user, String password, String xff) throws Exception {
    var builder =
        HttpRequest.newBuilder(base.resolve("/api/login"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (xff != null) {
      builder.header("X-Forwarded-For", xff);
    }
    String body = "user=" + user + "&password=" + password;
    return CLIENT.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> getSession(URI base, String cookie, String xff)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(base.resolve("/api/session"))
            .timeout(Duration.ofSeconds(6))
            .header("Cookie", cookie);
    if (xff != null) {
      builder.header("X-Forwarded-For", xff);
    }
    return CLIENT.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static Object getAuth(AdminControlPlane plane) throws Exception {
    Field authField = AdminControlPlane.class.getDeclaredField("auth");
    authField.setAccessible(true);
    return authField.get(plane);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> getAttempts(AdminControlPlane plane) throws Exception {
    Object auth = getAuth(plane);
    Field attemptsField = auth.getClass().getDeclaredField("attempts");
    attemptsField.setAccessible(true);
    return (Map<String, Object>) attemptsField.get(auth);
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<String, Integer> getLoginInFlightByIp(AdminControlPlane plane)
      throws Exception {
    Object auth = getAuth(plane);
    Field field = auth.getClass().getDeclaredField("loginInFlightByIp");
    field.setAccessible(true);
    return (ConcurrentHashMap<String, Integer>) field.get(auth);
  }

  private static Semaphore getLoginSlots(AdminControlPlane plane) throws Exception {
    Object auth = getAuth(plane);
    Field field = auth.getClass().getDeclaredField("loginSlots");
    field.setAccessible(true);
    return (Semaphore) field.get(auth);
  }

  private static Object newThrottle(int n, long afterNanos) throws Exception {
    Class<?> throttleClass = Class.forName("org.jfzr.admin.AdminAuth$Throttle");
    Constructor<?> ctor = throttleClass.getDeclaredConstructor(int.class, long.class);
    ctor.setAccessible(true);
    return ctor.newInstance(n, afterNanos);
  }

  /** Case 1: Viewer login on same IP cannot reset admin backoff; unknown users isolated & LRU. */
  private static void verifyViewerCannotResetAdminBackoff(Database db, SessionManager sessions)
      throws Exception {
    System.clearProperty("jfzr.p9.adminTrustedProxyCidr");
    try (var plane = new AdminControlPlane(db, sessions, 0, newSecrets())) {
      URI base = URI.create("http://127.0.0.1:" + plane.port());

      // 1st admin failure -> 401 (n=1, backoff 500ms)
      check(
          postLogin(base, "admin", WRONG_PASSWORD, null).statusCode() == 401,
          "admin 1st wrong password -> 401");
      Thread.sleep(600L);

      // Legitimate viewer login on same IP -> 200 (must NOT clear admin backoff)
      check(
          postLogin(base, "viewer", TEST_PASSWORD, null).statusCode() == 200,
          "viewer valid login -> 200");

      // 2nd admin failure -> 401 (n=2, backoff 1000ms)
      check(
          postLogin(base, "admin", WRONG_PASSWORD, null).statusCode() == 401,
          "admin 2nd wrong password -> 401");
      Thread.sleep(650L);

      // Still inside 1000ms window (would be 401 if viewer had reset n back to 0 -> 500ms)
      check(
          postLogin(base, "admin", WRONG_PASSWORD, null).statusCode() == 429,
          "admin 3rd attempt within 1000ms -> 429 (not reset by viewer)");
      Thread.sleep(450L);

      // Another viewer login -> 200 (viewer unaffected by admin backoff, still no reset)
      check(
          postLogin(base, "viewer", TEST_PASSWORD, null).statusCode() == 200,
          "viewer 2nd valid login -> 200");

      // 3rd admin failure -> 401 (n=3, backoff 2000ms)
      check(
          postLogin(base, "admin", WRONG_PASSWORD, null).statusCode() == 401,
          "admin 3rd wrong password -> 401 (escalates to 2000ms)");
      Thread.sleep(1100L);

      // Still inside 2000ms window after 1.1s wait -> must be 429
      check(
          postLogin(base, "admin", WRONG_PASSWORD, null).statusCode() == 429,
          "admin attempt after 1.1s inside 2000ms window -> 429");

      // Unknown usernames share a single per-IP <unknown> bucket and do not affect viewer
      check(
          postLogin(base, "random_ghost_alpha", WRONG_PASSWORD, null).statusCode() == 401,
          "unknown user 1 -> 401");
      check(
          postLogin(base, "random_ghost_beta", WRONG_PASSWORD, null).statusCode() == 429,
          "unknown user 2 immediately shares per-IP unknown bucket -> 429");
      check(
          postLogin(base, "viewer", TEST_PASSWORD, null).statusCode() == 200,
          "viewer remains unaffected by unknown user backoff -> 200");

      // Verify expire-first eviction when attempts reaches 4096
      Map<String, Object> attempts = getAttempts(plane);
      long now = System.nanoTime();
      synchronized (attempts) {
        attempts.clear();
        attempts.put("198.51.100.1\0admin", newThrottle(5, now + 60_000_000_000L));
        for (int i = 0; i < 16; i++) {
          attempts.put("192.0.2." + i + "\0admin", newThrottle(1, now - 1_000_000L));
        }
        for (int i = 0; i < 4079; i++) {
          attempts.put(
              "10.0." + (i / 256) + "." + (i % 256) + "\0viewer",
              newThrottle(1, now + 60_000_000_000L));
        }
        check(attempts.size() == 4096, "attempts seeded to 4096");
      }
      // Trigger one new failure for operator on 127.0.0.1 -> should purge expired entries first
      check(
          postLogin(base, "operator", WRONG_PASSWORD, null).statusCode() == 401,
          "operator failure triggers expire-first cleanup -> 401");
      synchronized (attempts) {
        check(attempts.size() == 4081, "16 expired entries purged before insert: " + attempts.size());
        check(
            attempts.containsKey("198.51.100.1\0admin"),
            "active admin backoff entry preserved during expire-first cleanup");
      }
    }
  }

  /** Case 2: Per-IP login slot cap (1) prevents single IP from starving global 3 PBKDF2 slots. */
  private static void verifyPerIpLoginSlotIsolation(Database db, SessionManager sessions)
      throws Exception {
    System.setProperty("jfzr.p9.adminTrustedProxyCidr", "127.0.0.1/32");
    try (var plane = new AdminControlPlane(db, sessions, 0, newSecrets())) {
      URI base = URI.create("http://127.0.0.1:" + plane.port());
      ExecutorService pool = Executors.newFixedThreadPool(4);
      try {
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> ipAFutures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
          ipAFutures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return postLogin(base, "viewer", TEST_PASSWORD, "203.0.113.10").statusCode();
                  }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "IP-A worker threads ready");
        go.countDown();

        // Give IP-A a brief moment to enter PBKDF2, then concurrently log in admin from IP-B
        Thread.sleep(15L);
        Future<Integer> ipBFuture =
            pool.submit(
                () -> postLogin(base, "admin", TEST_PASSWORD, "203.0.113.11").statusCode());

        int ipASuccess = 0;
        int ipARejected429 = 0;
        for (Future<Integer> future : ipAFutures) {
          int code = future.get(15, TimeUnit.SECONDS);
          if (code == 200) {
            ipASuccess++;
          } else if (code == 429) {
            ipARejected429++;
          } else {
            throw new AssertionError("unexpected IP-A status: " + code);
          }
        }
        int ipBCode = ipBFuture.get(15, TimeUnit.SECONDS);

        check(ipASuccess == 1, "IP-A allows exactly 1 concurrent PBKDF2 slot, got " + ipASuccess);
        check(
            ipARejected429 == 2,
            "IP-A rejects remaining 2 concurrent logins with 429, got " + ipARejected429);
        check(ipBCode == 200, "IP-B admin succeeds concurrently with 200, got " + ipBCode);
        check(
            getLoginInFlightByIp(plane).isEmpty(),
            "loginInFlightByIp empty after concurrent burst (no leak)");
        check(
            getLoginSlots(plane).availablePermits() == 3,
            "global loginSlots fully released after concurrent burst");
      } finally {
        pool.shutdownNow();
      }
    } finally {
      System.clearProperty("jfzr.p9.adminTrustedProxyCidr");
    }
  }

  /** Case 3: Trusted proxy CIDR isolates clients and blocks XFF spoofing when unconfigured. */
  private static void verifyTrustedProxyIsolationAndAntiSpoofing(
      Database db, SessionManager sessions) throws Exception {
    // 3a. Fail-fast on invalid trusted proxy CIDR
    System.setProperty("jfzr.p9.adminTrustedProxyCidr", "invalid-cidr");
    boolean failedFast = false;
    try (var unused = new AdminControlPlane(db, sessions, 0, newSecrets())) {
      // Expected failure
    } catch (IllegalArgumentException expected) {
      failedFast = true;
    } finally {
      System.clearProperty("jfzr.p9.adminTrustedProxyCidr");
    }
    check(failedFast, "invalid adminTrustedProxyCidr fails fast at startup");

    // 3b. Trusted proxy configured (127.0.0.1/32): client A backoff does not block client B
    System.setProperty("jfzr.p9.adminTrustedProxyCidr", "127.0.0.1/32");
    try (var plane = new AdminControlPlane(db, sessions, 0, newSecrets())) {
      URI base = URI.create("http://127.0.0.1:" + plane.port());

      check(
          postLogin(base, "admin", WRONG_PASSWORD, "203.0.113.10").statusCode() == 401,
          "trusted proxy client A 1st failure -> 401");
      check(
          postLogin(base, "admin", WRONG_PASSWORD, "203.0.113.10").statusCode() == 429,
          "trusted proxy client A immediate retry -> 429");
      check(
          postLogin(base, "admin", WRONG_PASSWORD, "198.51.100.99, 203.0.113.10").statusCode()
              == 429,
          "spoofed left-side XFF cannot bypass client A backoff -> 429");
      check(
          postLogin(base, "admin", WRONG_PASSWORD, "203.0.113.10, 127.0.0.1").statusCode() == 429,
          "proxy chain ending in trusted proxy resolves rightmost non-proxy client A -> 429");

      var clientBResp = postLogin(base, "admin", TEST_PASSWORD, "203.0.113.11");
      check(
          clientBResp.statusCode() == 200,
          "trusted proxy client B login succeeds while client A is throttled -> 200");
      String cookieB = clientBResp.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
      check(
          getSession(base, cookieB, "203.0.113.11").statusCode() == 200,
          "client B session valid for client B IP");
      check(
          getSession(base, cookieB, "203.0.113.10").statusCode() == 401,
          "client B session rejected when replayed from client A IP");
    } finally {
      System.clearProperty("jfzr.p9.adminTrustedProxyCidr");
    }

    // 3c. Trusted proxy NOT configured: spoofed XFF headers are completely ignored
    System.clearProperty("jfzr.p9.adminTrustedProxyCidr");
    try (var plane = new AdminControlPlane(db, sessions, 0, newSecrets())) {
      URI base = URI.create("http://127.0.0.1:" + plane.port());

      check(
          postLogin(base, "admin", WRONG_PASSWORD, "203.0.113.10").statusCode() == 401,
          "untrusted proxy 1st failure -> 401");
      check(
          postLogin(base, "admin", WRONG_PASSWORD, "203.0.113.11").statusCode() == 429,
          "switching XFF header without trusted proxy cannot bypass 127.0.0.1 backoff -> 429");
    }
  }

  public static void main(String[] args) throws Exception {
    var dir = Files.createTempDirectory("p9-backoff-slot-");
    try (var db = new Database(dir.resolve("fixture.db").toString())) {
      var sessions = new SessionManager();
      verifyViewerCannotResetAdminBackoff(db, sessions);
      verifyPerIpLoginSlotIsolation(db, sessions);
      verifyTrustedProxyIsolationAndAntiSpoofing(db, sessions);
    }
    System.out.println("{\"adminAuthBackoffAndSlotAssertions\":" + assertions + "}");
  }
}
