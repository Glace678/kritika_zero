// 【职责】验证 L075_AdminControlHardeningGuard 独立防线胶囊的全部正反例与边界条件。
// 【上下游】直接测试 org.jfzr.redteam.guards.L075_AdminControlHardeningGuard 与 RuntimeTelemetry 只读不变量。
// 【线程/不变量】单进程独立执行，零外部网络与数据库依赖；严格验证 GET 遥测读取不触发 ShutdownHook 注册。
// 【验证入口】javac --release 21 编译后通过 java -Dp18.telemetry.gcPhases=true 运行 main。
package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L075_AdminControlHardeningGuard;
import org.jfzr.runtime.p18.RuntimeTelemetry;

public final class L075_AdminControlHardeningGuardTest {
  private static final String HOST = "127.0.0.1:8080";
  private static int assertions;

  private L075_AdminControlHardeningGuardTest() {}

  public static void main(String[] args) throws Exception {
    testOriginValidation();
    testRefererValidation();
    testSecFetchSiteValidation();
    testLoopbackCliCompatibility();
    testSensitiveQueryParamRejection();
    testNormalQueryParamPassThrough();
    testReadOnlyTelemetrySnapshotContract();
    System.out.println("L075_AdminControlHardeningGuardTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void testOriginValidation() {
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "http://127.0.0.1:8080", null, "same-origin", HOST, false),
        "同源 HTTP Origin 应放行");
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "https://127.0.0.1:8080", null, "same-origin", HOST, true),
        "同源 HTTPS Origin 在 secureCookie=true 时应放行");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "http://evil.example:8080", null, null, HOST, false),
        "跨站 Origin 应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "null", null, null, HOST, false),
        "沙箱 iframe 发送的 Origin: null 应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "", null, null, HOST, false),
        "显式空白 Origin 头应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "https://127.0.0.1:8080", null, null, HOST, false),
        "secureCookie=false 时 HTTPS Origin 协议不匹配应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "http://127.0.0.1:8080", null, null, HOST, true),
        "secureCookie=true 时 HTTP Origin 协议降级应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "http://127.0.0.1:8081", null, null, HOST, false),
        "不同端口 Origin 应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "http://127.0.0.1:8080", null, null, null, false),
        "Host 缺失时应拦截");
  }

  private static void testRefererValidation() {
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "http://127.0.0.1:8080/index.html?view=live", "same-origin", HOST, false),
        "缺失 Origin 但携带同源 Referer 应放行");
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "HTTP://127.0.0.1:8080/admin", null, HOST, false),
        "同源大写 scheme Referer 应放行");
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "https://127.0.0.1:8080/console", null, HOST, true),
        "secureCookie=true 时同源 HTTPS Referer 应放行");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "http://attacker.evil/csrf.html", null, HOST, false),
        "跨站 Referer 应拦截（V5-ADMIN-LOGIN-CSRF-REFERER）");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "http://127.0.0.1:8080.evil.com/login", null, HOST, false),
        "子域/前缀伪造 Referer 应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "http://127.0.0.1:8080@evil.com/login", null, HOST, false),
        "userinfo 伪造 Referer 应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "https://127.0.0.1:8080/login", null, HOST, false),
        "Referer 协议与 secureCookie=false 不一致时应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "http://127.0.0.1:8080/login", null, HOST, true),
        "Referer 协议降级（secureCookie=true）时应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "", null, HOST, false),
        "显式空白 Referer 应拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "http://[::1:bad uri", null, HOST, false),
        "畸形 Referer URI 应 fail-closed 拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, "javascript:alert(1)", null, HOST, false),
        "无 authority 的 javascript: Referer 应拦截");
  }

  private static void testSecFetchSiteValidation() {
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, null, "cross-site", HOST, false),
        "Sec-Fetch-Site: cross-site 在无 Origin/Referer 时仍应无条件拦截");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            "http://127.0.0.1:8080", "http://127.0.0.1:8080/", " Cross-Site ", HOST, false),
        "Sec-Fetch-Site: Cross-Site（含大小写与空白）应无条件拦截");
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, null, "same-origin", HOST, false),
        "Sec-Fetch-Site: same-origin 且无跨站来源时应放行");
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, null, "none", HOST, false),
        "Sec-Fetch-Site: none 应放行");
  }

  private static void testLoopbackCliCompatibility() {
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, null, null, HOST, false),
        "无 Origin/Referer/Sec-Fetch-Site 的本地回环 HTTP 运维 CLI 应放行");
    check(
        L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, null, null, "localhost:8080", true),
        "无 Origin/Referer/Sec-Fetch-Site 的本地回环 HTTPS 运维 CLI 应放行");
    check(
        !L075_AdminControlHardeningGuard.isAllowedOriginOrReferer(
            null, null, null, "   ", false),
        "空白 Host 即使无 Origin/Referer 也应拦截");
  }

  private static void testSensitiveQueryParamRejection() {
    String[] blockedQueries = {
      "view=live&password=secret",
      "view=live&pass=1234",
      "view=live&pwd=abc",
      "view=live&token=xyz",
      "view=live&secret=s1",
      "view=live&csrf=deadbeef",
      "view=live&auth=bearer",
      "view=live&key=k1",
      "view=live&TOKEN=UPPER",
      "PaSsWoRd=mixed",
      "view=live&%70assword=encoded",
      "view=live&%2570assword=double_encoded",
      "view=live&%74%6f%6b%65%6e=hex_encoded",
      "view=live&%54%4F%4B%45%4E=upper_hex",
      "view=live&token",
      "view=live&api_key=abc",
      "view=live&csrf-token=abc",
      "view=live&user.secret=abc",
      "view=live&%20password%20=padded"
    };
    for (String query : blockedQueries) {
      check(
          L075_AdminControlHardeningGuard.hasSensitiveQueryParam(query),
          "应拦截敏感查询串: " + query);
    }
  }

  private static void testNormalQueryParamPassThrough() {
    String[] allowedQueries = {
      null,
      "",
      "   ",
      "view=live",
      "view=telemetry",
      "view=bans&active=true",
      "view=catalog&q=sword",
      "view=characters&q=password",
      "view=audit&author=alice&compass=north&keyword=blade",
      "view=live&&q=ok",
      "view=live&bad%ZZkey=1"
    };
    for (String query : allowedQueries) {
      check(
          !L075_AdminControlHardeningGuard.hasSensitiveQueryParam(query),
          "正常查询串不应误杀: " + query);
    }
  }

  private static void testReadOnlyTelemetrySnapshotContract() throws Exception {
    System.setProperty("p18.telemetry.gcPhases", "true");
    Map<String, Object> snapshot =
        L075_AdminControlHardeningGuard.readOnlyTelemetrySnapshot(RuntimeTelemetry::snapshot);
    check(
        "current_server_JVM".equals(snapshot.get("source")),
        "只读遥测快照应包含当前 JVM 来源标识");
    check(
        Boolean.FALSE.equals(snapshot.get("gc_stream_started")),
        "只读遥测守卫绝不得启动 JFR RecordingStream（V5-ADMIN-GET-SIDEEFFECT-TELEMETRY）");

    Method hookCheck = RuntimeTelemetry.class.getDeclaredMethod("isShutdownHookRegistered");
    hookCheck.setAccessible(true);
    boolean hookRegistered = (boolean) hookCheck.invoke(null);
    check(!hookRegistered, "只读遥测守卫绝不得注册 RuntimeTelemetry ShutdownHook");

    boolean immutable = false;
    try {
      snapshot.put("mutated", true);
    } catch (UnsupportedOperationException expected) {
      immutable = true;
    }
    check(immutable, "只读遥测快照返回 Map 必须不可修改");

    AtomicInteger supplierCalls = new AtomicInteger();
    Map<String, Object> mutableSource = new LinkedHashMap<>();
    mutableSource.put("heap_used_bytes", 1024L);
    Map<String, Object> copied =
        L075_AdminControlHardeningGuard.readOnlyTelemetrySnapshot(
            () -> {
              supplierCalls.incrementAndGet();
              return mutableSource;
            });
    mutableSource.put("heap_used_bytes", 2048L);
    check(supplierCalls.get() == 1, "snapshotSupplier 应仅调用一次");
    check(Long.valueOf(1024L).equals(copied.get("heap_used_bytes")), "快照应为防御性副本");

    Map<String, Object> empty =
        L075_AdminControlHardeningGuard.readOnlyTelemetrySnapshot(() -> null);
    check(empty.isEmpty(), "null 快照应安全返回空不可变 Map");

    boolean rejectedNullSupplier = false;
    try {
      L075_AdminControlHardeningGuard.readOnlyTelemetrySnapshot(null);
    } catch (NullPointerException expected) {
      rejectedNullSupplier = true;
    }
    check(rejectedNullSupplier, "null snapshotSupplier 应抛出 NullPointerException");
  }
}
