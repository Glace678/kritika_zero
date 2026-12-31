// 【模块职责】验证 L075 全部 5 个独立防线胶囊的正反例断言，覆盖 11 项失守向量。
// 【上游入口与下游输出】可独立运行或由 AdminHttpControlFuzzTest 调用，输出胶囊断言计数与通过状态。
// 【线程模型与不变量】仅使用临时目录与可控虚拟时钟，不依赖外部网络，退出前清理临时符号链接。
// 【修改后的验证入口】编译并运行 org.jfzr.redteam.fuzz.L075_GuardsUnitTest 或 AdminHttpControlFuzzTest。
package org.jfzr.redteam.fuzz;

import com.sun.net.httpserver.Headers;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.redteam.guards.L075_AdminRequestOriginGuard;
import org.jfzr.redteam.guards.L075_LauncherHttpHardeningGuard_PR1345;
import org.jfzr.redteam.guards.L075_LauncherRateLimitGuard;
import org.jfzr.redteam.guards.L075_PathSymlinkGuard;
import org.jfzr.redteam.guards.L075_TelemetryReadOnlyGuard;
import org.jfzr.runtime.p18.RuntimeTelemetry;

/** Unit tests proving 100% interception and legitimate compatibility for all L075_*Guard capsules. */
public final class L075_GuardsUnitTest {
  private L075_GuardsUnitTest() {}

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l075-guards-unit-");
    try {
      int passed = runAll(tmp);
      System.out.println("L075_GUARDS_UNIT_OK assertions=" + passed);
    } finally {
      deleteRecursivelyNoFollow(tmp);
    }
  }

  public static int runAll(Path tempRoot) throws Exception {
    int count = 0;
    count += testQuerySecretAndRefererGuard();
    count += testPathAndSymlinkGuard(tempRoot);
    count += testTelemetryReadOnlyGuard();
    count += testLauncherHttpHardeningGuard();
    count += testLauncherRateLimitGuard();
    return count;
  }

  private static int testQuerySecretAndRefererGuard() {
    int count = 0;
    // F01 negative: plaintext secret in query string rejected
    count += assertThrowsIae(() -> L075_AdminRequestOriginGuard.rejectQuerySecrets("view=live&password=abc"));
    count += assertThrowsIae(() -> L075_AdminRequestOriginGuard.rejectQuerySecrets("token=xyz&view=audit"));
    count += assertThrowsIae(() -> L075_AdminRequestOriginGuard.rejectQuerySecrets("%70assword=123"));
    count += assertThrowsIae(() -> L075_AdminRequestOriginGuard.rejectQuerySecrets("view=live\r\nX-Inj:1"));
    // F01 positive: normal query strings allowed
    L075_AdminRequestOriginGuard.rejectQuerySecrets(null);
    L075_AdminRequestOriginGuard.rejectQuerySecrets("");
    L075_AdminRequestOriginGuard.rejectQuerySecrets("view=characters&q=Jade&limit=10");
    count += 3;

    // F08 negative: cross-site Referer rejected
    count += assertTrue(!L075_AdminRequestOriginGuard.isAllowedReferer(
        "https://evil.example/phish", "127.0.0.1:8080", false), "cross-site referer");
    count += assertTrue(!L075_AdminRequestOriginGuard.isAllowedReferer(
        "https://127.0.0.1:8080/login", "127.0.0.1:8080", false), "scheme mismatch");
    count += assertTrue(!L075_AdminRequestOriginGuard.isAllowedReferer(
        "http://127.0.0.1:8080/\r\nInjected:1", "127.0.0.1:8080", false), "crlf referer");
    // F08 positive: absent or same-origin Referer allowed
    count += assertTrue(L075_AdminRequestOriginGuard.isAllowedReferer(
        null, "127.0.0.1:8080", false), "absent referer");
    count += assertTrue(L075_AdminRequestOriginGuard.isAllowedReferer(
        "http://127.0.0.1:8080/", "127.0.0.1:8080", false), "same-origin referer");
    count += assertTrue(L075_AdminRequestOriginGuard.isAllowedReferer(
        "https://admin.local:8443/app", "admin.local:8443", true), "https same-origin referer");
    return count;
  }

  private static int testPathAndSymlinkGuard(Path tempRoot) throws Exception {
    int count = 0;
    Path realDir = Files.createDirectories(tempRoot.resolve("real-outside"));
    Path secretFile = Files.writeString(realDir.resolve("manifest.json"), "{\"v\":1}");
    Path symlinkDir = Files.createSymbolicLink(tempRoot.resolve("link-parent"), realDir);
    Path escapedFile = symlinkDir.resolve("manifest.json");
    Path safeFile = Files.writeString(tempRoot.resolve("safe-manifest.json"), "{\"v\":1}");

    // F02 negative: ancestor symlink rejected even though leaf is a regular file
    count += assertThrowsIae(() -> L075_PathSymlinkGuard.assertNoAncestorSymlink(escapedFile));
    // F02 positive: clean path without symlinks allowed
    Path verified = L075_PathSymlinkGuard.assertNoAncestorSymlink(safeFile);
    count += assertTrue(verified.equals(safeFile.toAbsolutePath().normalize()), "safe path");
    count += assertTrue(Files.exists(secretFile), "outside file untouched");

    // F03 negative: percent-encoded and traversal raw paths rejected
    count += assertThrowsIae(() -> L075_PathSymlinkGuard.requireCanonicalRawPath(
        URI.create("http://127.0.0.1/api/%73tatus"), "/api/"));
    count += assertThrowsIae(() -> L075_PathSymlinkGuard.requireCanonicalRawPath(
        URI.create("http://127.0.0.1/api/../api/status"), "/api/"));
    count += assertThrowsIae(() -> L075_PathSymlinkGuard.requireCanonicalRawPath(
        URI.create("http://127.0.0.1/api//status"), "/api/"));
    // F03 positive: canonical launcher API paths allowed
    String canonical = L075_PathSymlinkGuard.requireCanonicalRawPath(
        URI.create("http://127.0.0.1/api/status"), "/api/");
    count += assertTrue("/api/status".equals(canonical), "canonical raw path");
    return count;
  }

  private static int testTelemetryReadOnlyGuard() {
    int count = 0;
    String prev = System.getProperty("p18.telemetry.gcPhases");
    RuntimeTelemetry.stop();
    try {
      System.setProperty("p18.telemetry.gcPhases", "true");
      Map<String, Object> snap = L075_TelemetryReadOnlyGuard.readOnlySnapshot();
      count += assertTrue(Boolean.FALSE.equals(snap.get("gc_stream_started")),
          "F09 guard must not start JFR stream on read");
      count += assertTrue("current_server_JVM".equals(snap.get("source")),
          "F09 guard preserves telemetry snapshot fields");
    } finally {
      RuntimeTelemetry.stop();
      if (prev == null) {
        System.clearProperty("p18.telemetry.gcPhases");
      } else {
        System.setProperty("p18.telemetry.gcPhases", prev);
      }
    }
    return count;
  }

  private static int testLauncherHttpHardeningGuard() {
    int count = 0;
    // F04 negative & positive: raw JDK exception sanitized, safe business error preserved
    String nfeMsg = L075_LauncherHttpHardeningGuard_PR1345.safeClientErrorMessage(
        new NumberFormatException("For input string: \"abc\""));
    count += assertTrue(!nfeMsg.contains("For input string"), "F04 hides NumberFormatException");
    String urlMsg = L075_LauncherHttpHardeningGuard_PR1345.safeClientErrorMessage(
        new IllegalArgumentException("URLDecoder: Illegal hex characters in escape (%) pattern"));
    count += assertTrue(!urlMsg.contains("URLDecoder"), "F04 hides URLDecoder detail");
    String bizMsg = L075_LauncherHttpHardeningGuard_PR1345.safeClientErrorMessage(
        new IllegalArgumentException("\u7ecf\u9a8c\u500d\u7387\u5fc5\u987b\u4e3a 1 \u81f3 20 \u7684\u6574\u6570"));
    count += assertTrue(bizMsg.contains("1 \u81f3 20"), "F04 preserves allowlisted business message");

    // F05 negative & positive: strict form parsing blocks CRLF, malformed %, duplicate keys
    count += assertThrowsIae(() -> L075_LauncherHttpHardeningGuard_PR1345.parseStrictFormBody(
        "multiplier=3&x%0d%0ay=z".getBytes(StandardCharsets.UTF_8), 4096));
    count += assertThrowsIae(() -> L075_LauncherHttpHardeningGuard_PR1345.parseStrictFormBody(
        "account=%ZZ&password=123".getBytes(StandardCharsets.UTF_8), 4096));
    count += assertThrowsIae(() -> L075_LauncherHttpHardeningGuard_PR1345.parseStrictFormBody(
        "multiplier=3&multiplier=5".getBytes(StandardCharsets.UTF_8), 4096));
    Map<String, String> parsed = L075_LauncherHttpHardeningGuard_PR1345.parseStrictFormBody(
        "account=hero01&password=Pass123456".getBytes(StandardCharsets.UTF_8), 4096);
    count += assertTrue("hero01".equals(parsed.get("account")), "F05 parses valid form");

    // F10 negative & positive: Host & Referer validation
    count += assertTrue(!L075_LauncherHttpHardeningGuard_PR1345.isAllowedLoopbackHost("evil.example:39039", 39039),
        "F10 blocks evil Host");
    count += assertTrue(L075_LauncherHttpHardeningGuard_PR1345.isAllowedLoopbackHost("127.0.0.1:39039", 39039),
        "F10 allows loopback Host");
    count += assertTrue(!L075_LauncherHttpHardeningGuard_PR1345.isAllowedLoopbackReferer(
        "https://evil.example/x", "127.0.0.1:39039"), "F10 blocks cross-site Referer");

    // F11 negative & positive: Content-Type & security response headers
    count += assertTrue(!L075_LauncherHttpHardeningGuard_PR1345.isFormUrlEncoded("text/plain; charset=utf-8"),
        "F11 blocks text/plain");
    count += assertTrue(L075_LauncherHttpHardeningGuard_PR1345.isFormUrlEncoded(
        "application/x-www-form-urlencoded; charset=UTF-8"), "F11 allows form-urlencoded");
    Headers headers = new Headers();
    L075_LauncherHttpHardeningGuard_PR1345.applySecurityHeaders(headers);
    count += assertTrue("nosniff".equals(headers.getFirst("X-Content-Type-Options")), "F11 nosniff");
    count += assertTrue("DENY".equals(headers.getFirst("X-Frame-Options")), "F11 frame-options");
    count += assertTrue("no-referrer".equals(headers.getFirst("Referrer-Policy")), "F11 referrer");
    count += assertTrue(headers.getFirst("Content-Security-Policy") != null, "F11 csp");
    return count;
  }

  private static int testLauncherRateLimitGuard() {
    int count = 0;
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    // F06 & F07: rapid failures trigger 429 lockout; recovery after backoff & reset on success
    L075_LauncherRateLimitGuard limiter = new L075_LauncherRateLimitGuard(2, clock::get);
    count += assertTrue(limiter.allow("127.0.0.1"), "initial allow");
    limiter.recordFailure("127.0.0.1");
    count += assertTrue(limiter.allow("127.0.0.1"), "1st failure within free quota");
    limiter.recordFailure("127.0.0.1");
    count += assertTrue(limiter.allow("127.0.0.1"), "2nd failure within free quota");
    limiter.recordFailure("127.0.0.1");
    count += assertTrue(!limiter.allow("127.0.0.1"), "3rd failure triggers 429 lockout");
    clock.addAndGet(600_000_000L);
    count += assertTrue(limiter.allow("127.0.0.1"), "unlocks after backoff window");
    limiter.recordSuccess("127.0.0.1");
    count += assertTrue(limiter.trackedKeys() == 0, "success clears failure record");
    return count;
  }

  private static int assertThrowsIae(Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return 1;
    }
    throw new AssertionError("Expected IllegalArgumentException");
  }

  private static int assertTrue(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("Guard assertion failed: " + detail);
    }
    return 1;
  }

  static void deleteRecursivelyNoFollow(Path root) throws Exception {
    if (root == null || !Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    if (Files.isSymbolicLink(root) || !Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      Files.deleteIfExists(root);
      return;
    }
    try (var stream = Files.list(root)) {
      for (Path child : stream.toList()) {
        deleteRecursivelyNoFollow(child);
      }
    }
    Files.deleteIfExists(root);
  }
}
