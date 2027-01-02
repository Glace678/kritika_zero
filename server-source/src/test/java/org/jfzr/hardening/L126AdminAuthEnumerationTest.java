// 【模块职责】红队对抗验证 AdminAuth 登录限流按静态角色白名单分桶，防止通过 429 与耗时差异枚举已配置角色。
// 【上游入口与下游输出】通过 AdminControlPlane HTTP /api/login 与反射检查 AdminAuth 内部限流桶状态，核对状态码、PBKDF2 耗时与内存有界性。
// 【线程模型与不变量】每个用例运行在独立临时 SQLite 库与随机端口中，退出时关闭控制面并清理临时目录，不污染工作区。
// 【修改后的验证入口】构建 server.jar 后编译并运行 org.jfzr.hardening.L126AdminAuthEnumerationTest。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminAuthEnumerationTest {
  private static final String ADMIN_PASSWORD = "Adm1n-Strong#2026!EnumGuard";
  private static final String WRONG_PASSWORD = "Wrong-Password#2026!Probe01";
  private static final long MIN_PBKDF2_ELAPSED_MS = 10L;
  private static int assertions;

  private L126AdminAuthEnumerationTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-auth-enum-");
    Path dbFile = dir.resolve("auth-enum.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      verifyRoleIndistinguishabilityAndBuckets(db);
      verifySingleRoleBackoffAndRecovery(db);
      verifyUnknownUsersShareBucketAndEdgeCases(db);
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminAuthEnumerationTest PASS assertions=" + assertions);
  }

  private static void verifyRoleIndistinguishabilityAndBuckets(Database db) throws Exception {
    Map<String, char[]> secrets = Map.of("admin", ADMIN_PASSWORD.toCharArray());
    try (AdminControlPlane plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
      HttpClient client = HttpClient.newHttpClient();
      String loginUrl = "http://127.0.0.1:" + plane.port() + "/api/login";

      // 先用不存在的用户名触发 <unknown> 桶退避
      TimedResponse unknownPrime = postLogin(client, loginUrl, "ghost_probe_1", WRONG_PASSWORD);
      check(
          unknownPrime.status == 401,
          "首次未知用户名应返回 401, got=" + unknownPrime.status);

      // 立刻再次探测另一个未知用户名，确认 <unknown> 桶已进入 429 退避
      TimedResponse unknownBlocked = postLogin(client, loginUrl, "ghost_probe_2", WRONG_PASSWORD);
      check(
          unknownBlocked.status == 429,
          "<unknown> 桶退避期内再次探测未知用户应返回 429, got=" + unknownBlocked.status);

      // 在 <unknown> 桶退避期间立即探测未配置的 operator、viewer 与已配置的 admin
      // 三者必须均返回 401 且均执行完整 PBKDF2，不能对未配置角色返回 0ms 429
      for (String role : new String[] {"operator", "viewer", "admin"}) {
        TimedResponse res = postLogin(client, loginUrl, role, WRONG_PASSWORD);
        check(
            res.status == 401,
            "角色 " + role + " 无论是否配置均应独立分桶并返回 401, got=" + res.status);
        check(
            res.elapsedMs >= MIN_PBKDF2_ELAPSED_MS,
            "角色 " + role + " 应执行完整 PBKDF2（>= " + MIN_PBKDF2_ELAPSED_MS + "ms）, got=" + res.elapsedMs + "ms");
      }

      Map<?, ?> attempts = extractAttemptsMap(plane);
      check(attempts.size() == 4, "attempts 应恰好包含 <unknown>/operator/viewer/admin 共 4 个桶, got=" + attempts.size());
      Set<String> expectedSuffixes = Set.of("\0<unknown>", "\0operator", "\0viewer", "\0admin");
      for (String suffix : expectedSuffixes) {
        boolean found = attempts.keySet().stream().map(Object::toString).anyMatch(k -> k.endsWith(suffix));
        check(found, "attempts 缺少预期桶后缀: " + suffix);
      }
    }
  }

  private static void verifySingleRoleBackoffAndRecovery(Database db) throws Exception {
    Map<String, char[]> secrets = Map.of("admin", ADMIN_PASSWORD.toCharArray());
    try (AdminControlPlane plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
      HttpClient client = HttpClient.newHttpClient();
      String loginUrl = "http://127.0.0.1:" + plane.port() + "/api/login";

      // 同一未配置角色 operator 连续失败：第 1 次 401（退避 250ms * 2^1 = 500ms），立即重试 429
      TimedResponse firstFail = postLogin(client, loginUrl, "operator", WRONG_PASSWORD);
      check(firstFail.status == 401, "operator 首次错误口令应返回 401, got=" + firstFail.status);

      TimedResponse immediateRetry = postLogin(client, loginUrl, "operator", WRONG_PASSWORD);
      check(immediateRetry.status == 429, "operator 立即重试应触发 429 退避, got=" + immediateRetry.status);

      // 等待 500ms 退避窗口过后再次失败（n=2 -> 250ms * 2^2 = 1000ms），随后立即重试再次 429
      Thread.sleep(600L);
      TimedResponse secondFail = postLogin(client, loginUrl, "operator", WRONG_PASSWORD);
      check(secondFail.status == 401, "退避窗口结束后 operator 再次失败应返回 401, got=" + secondFail.status);

      TimedResponse secondThrottle = postLogin(client, loginUrl, "operator", WRONG_PASSWORD);
      check(secondThrottle.status == 429, "operator 第二次失败后应进入更长退避返回 429, got=" + secondThrottle.status);

      // 已配置 admin 正常凭据仍可成功登录，不受 operator 退避影响
      TimedResponse adminOk = postLogin(client, loginUrl, "admin", ADMIN_PASSWORD);
      check(
          adminOk.status == 200 && adminOk.body.contains("\"csrf\""),
          "admin 正确凭据应正常返回 200 与 csrf, status=" + adminOk.status);
    }
  }

  private static void verifyUnknownUsersShareBucketAndEdgeCases(Database db) throws Exception {
    Map<String, char[]> secrets = Map.of("admin", ADMIN_PASSWORD.toCharArray());
    try (AdminControlPlane plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
      HttpClient client = HttpClient.newHttpClient();
      String loginUrl = "http://127.0.0.1:" + plane.port() + "/api/login";

      // 任意随机未知用户名共享同一个 <unknown> 桶，防止 attempts 内存膨胀
      TimedResponse firstUnknown = postLogin(client, loginUrl, "rand_user_0", WRONG_PASSWORD);
      check(firstUnknown.status == 401, "首个随机未知用户应返回 401, got=" + firstUnknown.status);

      int throttledCount = 0;
      for (int i = 1; i <= 15; i++) {
        TimedResponse res = postLogin(client, loginUrl, "rand_user_" + i, WRONG_PASSWORD);
        if (i == 1) {
          check(
              res.status == 429,
              "紧邻的随机未知用户 rand_user_1 应立即共享 <unknown> 桶返回 429, got=" + res.status);
        }
        check(
            res.status == 429 || res.status == 401,
            "随机未知用户 rand_user_" + i + " 仅应返回 429 或退避到期后的 401, got=" + res.status);
        if (res.status == 429) {
          throttledCount++;
        }
      }
      check(throttledCount >= 10, "多个随机未知用户应大量命中共享 <unknown> 桶返回 429, got=" + throttledCount);

      Map<?, ?> attempts = extractAttemptsMap(plane);
      check(
          attempts.size() == 1,
          "16 个不同随机未知用户名在 attempts 中只能占用 1 个 <unknown> 桶, got=" + attempts.size());
      String onlyKey = attempts.keySet().iterator().next().toString();
      check(onlyKey.endsWith("\0<unknown>"), "唯一桶键应以 \\0<unknown> 结尾, got=" + onlyKey);
      verifyThrottleKeyEdgeCasesAndDeadCodeRemoved(plane);
    }
  }

  private static void verifyThrottleKeyEdgeCasesAndDeadCodeRemoved(AdminControlPlane plane)
      throws Exception {
    // 边界校验：user == null 与超长用户名在 throttleKey 中安全归入 <unknown> 且不抛 NPE
    Object auth = extractAuth(plane);
    Method throttleKey =
        auth.getClass().getDeclaredMethod("throttleKey", String.class, String.class);
    throttleKey.setAccessible(true);
    String nullKey = (String) throttleKey.invoke(auth, "127.0.0.1", null);
    String longUser = "u".repeat(128);
    String longKey = (String) throttleKey.invoke(auth, "127.0.0.1", longUser);
    check("127.0.0.1\0<unknown>".equals(nullKey), "null 用户名应归入 <unknown> 桶, got=" + nullKey);
    check("127.0.0.1\0<unknown>".equals(longKey), "超长用户名应归入 <unknown> 桶, got=" + longKey);

    // 确认死代码 recordFailedAttempt 已被清理
    boolean hasDeadMethod = false;
    for (Method m : auth.getClass().getDeclaredMethods()) {
      if ("recordFailedAttempt".equals(m.getName())) {
        hasDeadMethod = true;
      }
    }
    check(!hasDeadMethod, "死代码 recordFailedAttempt 必须已从 AdminAuth 移除");
  }

  private record TimedResponse(int status, long elapsedMs, String body) {}

  private static TimedResponse postLogin(
      HttpClient client, String url, String user, String password) throws Exception {
    String form =
        "user="
            + URLEncoder.encode(user, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8);
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
            .build();
    long startNanos = System.nanoTime();
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    return new TimedResponse(response.statusCode(), elapsedMs, response.body());
  }

  private static Object extractAuth(AdminControlPlane plane) throws Exception {
    Field authField = AdminControlPlane.class.getDeclaredField("auth");
    authField.setAccessible(true);
    return authField.get(plane);
  }

  private static Map<?, ?> extractAttemptsMap(AdminControlPlane plane) throws Exception {
    Object auth = extractAuth(plane);
    Field attemptsField = auth.getClass().getDeclaredField("attempts");
    attemptsField.setAccessible(true);
    return (Map<?, ?>) attemptsField.get(auth);
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
