// 【职责】验证 L075_AdminAuthThrottleGuard 静态角色分桶胶囊，并保留 AdminControlPlane 双请求角色枚举对照探针。
// 【上下游】直接测试 org.jfzr.redteam.guards.L075_AdminAuthThrottleGuard，并在独立回环进程内实测 AdminControlPlane /api/login。
// 【线程/不变量】使用临时目录与独立 SQLite、随机回环端口（port=0），退出前完整关闭控制面与数据库连接并清理临时文件。
// 【验证入口】默认基线模式捕获未接线 429/401 差异并退出 0；接线完成后附加 -Dl075.strictWired=true 断言全角色一致返回 401。
package org.jfzr.redteam.fuzz;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L075_AdminAuthThrottleGuard;
import org.jfzr.session.SessionManager;

public final class L075_AdminAuthRoleEnumTest {
  private static final boolean STRICT_WIRED = Boolean.getBoolean("l075.strictWired");
  private static final String ADMIN_PASS = "L075-Admin-" + UUID.randomUUID();
  private static final String WRONG_PASS = "L075-Wrong-" + UUID.randomUUID();
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(3))
          .build();

  private static int assertions;

  private record LoginProbeResult(String user, int status, long elapsedMs) {}

  private L075_AdminAuthRoleEnumTest() {}

  public static void main(String[] args) throws Exception {
    testGuardStaticRoleNormalization();
    testGuardUnknownAndEdgeInputs();
    testGuardPerIpBucketUpperBound();
    testGuardThrottleKeyFormat();
    testLiveAdminControlPlaneRoleEnumProbe();
    System.out.println(
        "L075_AdminAuthRoleEnumTest PASS: assertions="
            + assertions
            + " strictWired="
            + STRICT_WIRED);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void testGuardStaticRoleNormalization() {
    check(
        "admin".equals(L075_AdminAuthThrottleGuard.normalizeBucketUser("admin")),
        "固定角色 admin 应归入独立 admin 桶");
    check(
        "operator".equals(L075_AdminAuthThrottleGuard.normalizeBucketUser("operator")),
        "固定角色 operator 无论是否配置均应归入独立 operator 桶");
    check(
        "viewer".equals(L075_AdminAuthThrottleGuard.normalizeBucketUser("viewer")),
        "固定角色 viewer 无论是否配置均应归入独立 viewer 桶");

    check(
        "admin".equals(L075_AdminAuthThrottleGuard.normalizeBucketUser("ADMIN")),
        "大写 ADMIN 应归一为小写 admin 桶");
    check(
        "operator".equals(L075_AdminAuthThrottleGuard.normalizeBucketUser("Operator")),
        "混合大小写 Operator 应归一为小写 operator 桶");
    check(
        "viewer".equals(L075_AdminAuthThrottleGuard.normalizeBucketUser("ViEwEr")),
        "混合大小写 ViEwEr 应归一为小写 viewer 桶");
  }

  private static void testGuardUnknownAndEdgeInputs() {
    List<String> unknownInputs =
        List.of(
            "nonexistent_probe",
            "root",
            "superuser",
            "gm",
            "admin1",
            "operator_2",
            " admin ",
            "viewer\n",
            "admin\0extra",
            "",
            "   ",
            "probe_" + UUID.randomUUID());

    check(
        L075_AdminAuthThrottleGuard.UNKNOWN_USER_BUCKET.equals(
            L075_AdminAuthThrottleGuard.normalizeBucketUser(null)),
        "null 用户名应归入 <unknown> 桶");

    for (String candidate : unknownInputs) {
      check(
          "<unknown>".equals(L075_AdminAuthThrottleGuard.normalizeBucketUser(candidate)),
          "未知或异常用户名应归入 <unknown> 桶: [" + candidate + "]");
    }
  }

  private static void testGuardPerIpBucketUpperBound() {
    Set<String> buckets = new HashSet<>();
    buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser("admin"));
    buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser("operator"));
    buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser("viewer"));
    buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser("ADMIN"));
    buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser("OPERATOR"));
    buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser("VIEWER"));
    buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser(null));
    for (int i = 0; i < 200; i++) {
      buckets.add(L075_AdminAuthThrottleGuard.normalizeBucketUser("rand_probe_" + UUID.randomUUID()));
    }
    check(
        buckets.size() == 4
            && buckets.equals(Set.of("admin", "operator", "viewer", "<unknown>")),
        "每 IP 限流分桶数上界必须严格为 4 个固定桶，实际=" + buckets);
  }

  private static void testGuardThrottleKeyFormat() {
    check(
        "127.0.0.1\0admin".equals(L075_AdminAuthThrottleGuard.throttleKey("127.0.0.1", "admin")),
        "admin throttleKey 格式应与 AdminAuth 保持一致");
    check(
        "127.0.0.1\0operator"
            .equals(L075_AdminAuthThrottleGuard.throttleKey("127.0.0.1", "Operator")),
        "operator throttleKey 应归一化为小写");
    check(
        "127.0.0.1\0<unknown>"
            .equals(L075_AdminAuthThrottleGuard.throttleKey("127.0.0.1", "nonexistent_probe")),
        "未知用户 throttleKey 应折叠为 <unknown>");
    check(
        "\0<unknown>".equals(L075_AdminAuthThrottleGuard.throttleKey(null, null)),
        "null address 与 null user 应安全返回默认键而不抛出 NPE");
  }

  @SuppressWarnings("try")
  private static void testLiveAdminControlPlaneRoleEnumProbe() throws Exception {
    Path tempDir = Files.createTempDirectory("l075-adminauth-role-enum-");
    String prevProxyCidr = System.getProperty("jfzr.p9.adminTrustedProxyCidr");
    System.clearProperty("jfzr.p9.adminTrustedProxyCidr");
    try {
      Path dbPath = tempDir.resolve("l075-role-enum.db");
      Map<String, char[]> singleRoleSecrets = new HashMap<>();
      singleRoleSecrets.put("admin", ADMIN_PASS.toCharArray());

      try (Database db = new Database(dbPath.toString())) {
        db.applySchema();
        SessionManager sessions = new SessionManager();
        try (AdminControlPlane plane = new AdminControlPlane(db, sessions, 0, singleRoleSecrets)) {
          URI base = URI.create("http://127.0.0.1:" + plane.port());

          // 预热 <unknown> 桶至第 2 级退避（1000ms），避免测试环境抖动导致窗口过期
          LoginProbeResult seed1 = postLogin(base, "nonexistent_probe", WRONG_PASS);
          check(seed1.status() == 401, "首次 nonexistent_probe 应返回 401，实际=" + seed1.status());
          Thread.sleep(550L);
          LoginProbeResult seed2 = postLogin(base, "nonexistent_probe", WRONG_PASS);
          check(seed2.status() == 401, "第二次 nonexistent_probe 应返回 401，实际=" + seed2.status());

          // 紧随 <unknown> 退避窗口立即探测未配置角色 operator/viewer 与已配置角色 admin
          LoginProbeResult operatorProbe = postLogin(base, "operator", WRONG_PASS);
          if (operatorProbe.status() == 401) {
            // 若已接线，PBKDF2 耗时可能超过 1000ms；刷新 <unknown> 退避后再测 viewer 确保探针有效
            Thread.sleep(400L);
            LoginProbeResult reseed = postLogin(base, "nonexistent_probe", WRONG_PASS);
            check(
                reseed.status() == 401 || reseed.status() == 429,
                "刷新 <unknown> 退避应返回 401 或 429，实际=" + reseed.status());
          }
          LoginProbeResult viewerProbe = postLogin(base, "viewer", WRONG_PASS);
          LoginProbeResult adminProbe = postLogin(base, "admin", WRONG_PASS);

          System.out.printf(
              "[L075-PROBE] seed1=%d(%dms) seed2=%d(%dms) operator=%d(%dms) viewer=%d(%dms) admin=%d(%dms)%n",
              seed1.status(),
              seed1.elapsedMs(),
              seed2.status(),
              seed2.elapsedMs(),
              operatorProbe.status(),
              operatorProbe.elapsedMs(),
              viewerProbe.status(),
              viewerProbe.elapsedMs(),
              adminProbe.status(),
              adminProbe.elapsedMs());

          if (STRICT_WIRED) {
            check(
                operatorProbe.status() == 401
                    && viewerProbe.status() == 401
                    && adminProbe.status() == 401,
                "接线后全角色应一致返回 401，避免 429/401 枚举差异，实际: operator="
                    + operatorProbe.status()
                    + " viewer="
                    + viewerProbe.status()
                    + " admin="
                    + adminProbe.status());
          } else {
            boolean enumDetected =
                operatorProbe.status() == 429
                    && viewerProbe.status() == 429
                    && adminProbe.status() == 401;
            boolean alreadyWired =
                operatorProbe.status() == 401
                    && viewerProbe.status() == 401
                    && adminProbe.status() == 401;
            check(
                enumDetected || alreadyWired,
                "实弹探针应稳定捕获未接线枚举差异(429/429/401)或接线后一致状态(401/401/401)，实际: operator="
                    + operatorProbe.status()
                    + " viewer="
                    + viewerProbe.status()
                    + " admin="
                    + adminProbe.status());
            System.out.println(
                enumDetected
                    ? "[L075-PROBE] STATUS=VULN-BASELINE (未接线状态稳定复现未配置角色 429 与已配置角色 401 枚举差异)"
                    : "[L075-PROBE] STATUS=WIRED-PASS (全角色一致返回 401，枚举差异已消除)");
          }

          // 验证退避窗口过期后合法 admin 凭据登录契约未受破坏
          Thread.sleep(600L);
          LoginProbeResult legitAdmin = postLogin(base, "admin", ADMIN_PASS);
          check(
              legitAdmin.status() == 200,
              "合法 admin 登录在退避窗口后应返回 200，实际=" + legitAdmin.status());
        }
      }
    } finally {
      if (prevProxyCidr == null) {
        System.clearProperty("jfzr.p9.adminTrustedProxyCidr");
      } else {
        System.setProperty("jfzr.p9.adminTrustedProxyCidr", prevProxyCidr);
      }
      deleteRecursively(tempDir);
    }
  }

  private static LoginProbeResult postLogin(URI base, String user, String password)
      throws Exception {
    String body =
        "user="
            + URLEncoder.encode(user, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(password, StandardCharsets.UTF_8);
    HttpRequest request =
        HttpRequest.newBuilder(base.resolve("/api/login"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    long startNanos = System.nanoTime();
    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    return new LoginProbeResult(user, response.statusCode(), elapsedMs);
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    if (Files.isDirectory(root)) {
      try (var stream = Files.list(root)) {
        for (Path child : stream.toList()) {
          deleteRecursively(child);
        }
      }
    }
    Files.deleteIfExists(root);
  }
}
