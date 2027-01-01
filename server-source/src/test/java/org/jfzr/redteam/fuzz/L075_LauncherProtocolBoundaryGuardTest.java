// 【职责】验证 L075_LauncherProtocolBoundaryGuard 协议边界守卫的全部正反例与边界变异。
// 【上下游】直接测试 org.jfzr.redteam.guards.L075_LauncherProtocolBoundaryGuard 的原始路径、来源头与表单项校验。
// 【线程/不变量】单进程确定性执行，零外部网络与数据库依赖；严格覆盖全部 7 个合法路由与三类协议绕过向量。
// 【验证入口】javac 编译后通过 java org.jfzr.redteam.fuzz.L075_LauncherProtocolBoundaryGuardTest 运行 main。
package org.jfzr.redteam.fuzz;

import org.jfzr.redteam.guards.L075_LauncherProtocolBoundaryGuard;

public final class L075_LauncherProtocolBoundaryGuardTest {
  private static final int TEST_PORT = 18080;
  private static int assertions;

  private L075_LauncherProtocolBoundaryGuardTest() {}

  public static void main(String[] args) {
    testAllowedRawPaths();
    testRejectedRawPaths();
    testOriginAndRefererRejection();
    testOriginAndRefererAllowance();
    testSafeFormEntries();
    testUnsafeFormEntries();
    System.out.println("L075_LauncherProtocolBoundaryGuardTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void testAllowedRawPaths() {
    String[] allowedPaths = {
      "/api/status",
      "/api/register",
      "/api/login",
      "/api/logout",
      "/api/ticket",
      "/api/experience",
      "/api/shutdown"
    };
    for (String path : allowedPaths) {
      check(
          L075_LauncherProtocolBoundaryGuard.isStrictAllowedRawPath(path),
          "合法启动器原始路径应放行: " + path);
    }
  }

  private static void testRejectedRawPaths() {
    String[] rejectedPaths = {
      null,
      "",
      "/",
      "/api/",
      "/api/st%61tus",
      "/api/%73tatus",
      "/api/log%6fut",
      "/api/%2e%2e/status",
      "/api/status%00",
      "/api/status/",
      "/api//status",
      "/api/..\\status",
      "/api/status\\x",
      "/api/../api/status",
      "/api/status?x=1",
      "/api/status\r\n",
      "/api/status\n",
      "/api/status\0",
      "/api/status\t",
      "/api/status\u007f",
      "/api/unknown",
      "/api/STATUS"
    };
    for (String path : rejectedPaths) {
      check(
          !L075_LauncherProtocolBoundaryGuard.isStrictAllowedRawPath(path),
          "非法或编码变异原始路径应拒绝: " + path);
    }
  }

  private static void testOriginAndRefererRejection() {
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            "http://127.0.0.1:18080", null, null, TEST_PORT),
        "携带同源 Origin 也应维持既有策略一律拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            "https://evil.example", null, null, TEST_PORT),
        "携带跨站 Origin 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            "", null, null, TEST_PORT),
        "携带空字符串 Origin 头应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "https://evil.example/attack", "cross-site", TEST_PORT),
        "省略 Origin 但携带跨站 Referer 与 Sec-Fetch-Site: cross-site 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://evil.example/attack", null, TEST_PORT),
        "仅携带跨站 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, null, "cross-site", TEST_PORT),
        "仅携带 Sec-Fetch-Site: cross-site 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, null, "same-site", TEST_PORT),
        "Sec-Fetch-Site: same-site 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, null, "", TEST_PORT),
        "显式空 Sec-Fetch-Site 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, null, "none\r\nX-Bad:1", TEST_PORT),
        "含控制字符的 Sec-Fetch-Site 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://127.0.0.1:18081/ui", null, TEST_PORT),
        "端口不匹配的回环 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "https://127.0.0.1:18080/ui", null, TEST_PORT),
        "非 http 协议的 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://127.0.0.1:18080@evil.example/attack", null, TEST_PORT),
        "含 userInfo 伪造的 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://user@127.0.0.1:18080/ui", null, TEST_PORT),
        "含 userInfo 的回环 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://127.0.0.1.evil.example:18080/ui", null, TEST_PORT),
        "前缀仿冒主机 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://127.0.0.1:18080/ui\r\n", null, TEST_PORT),
        "含控制字符的 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://[::1:bad uri", null, TEST_PORT),
        "畸形 Referer URI 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "", null, TEST_PORT),
        "显式空 Referer 应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://127.0.0.1:18080/ui", null, 0),
        "非法 boundPort=0 时带 Referer 应拒绝");
  }

  private static void testOriginAndRefererAllowance() {
    check(
        L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, null, null, TEST_PORT),
        "无 Origin/Referer/Sec-Fetch-Site 的本地原生启动器 CLI 应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://127.0.0.1:18080/launcher", "same-origin", TEST_PORT),
        "同源 127.0.0.1 回环 Referer 与 same-origin 应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://localhost:18080/index.html", "NONE", TEST_PORT),
        "同源 localhost 回环 Referer 与大小写不敏感 NONE 应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://[::1]:18080/status", "Same-Origin", TEST_PORT),
        "同源 IPv6 [::1] 回环 Referer 与 Same-Origin 应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "HTTP://LOCALHOST:18080/", null, TEST_PORT),
        "大小写不敏感 HTTP/LOCALHOST 回环 Referer 应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isAllowedOriginAndReferer(
            null, "http://127.0.0.1/ui", "none", 80),
        "boundPort=80 时省略端口的 http 回环 Referer 应放行");
  }

  private static void testSafeFormEntries() {
    check(
        L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("account", "player_01"),
        "合法 account 表单项应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isSafeFormEntry(
            "password", "P@ss!#$%^&*()-_=+[]{}|;:',.<>?/~"),
        "含常见标点符号的合法密码应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("password", "密码测试123!"),
        "含非控制 Unicode 字符的合法密码应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("multiplier", "4"),
        "合法 multiplier 表单项应放行");
    check(
        L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("session", ""),
        "空值表单项应放行给后续业务校验");
    check(
        L075_LauncherProtocolBoundaryGuard.isSafeFormEntry(
            "a123456789_123456789_123456789_123456789", "ok"),
        "精确 40 字符合法键名应放行");
  }

  private static void testUnsafeFormEntries() {
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("x\r\nX-Injected", "1"),
        "含 CRLF 的表单键应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("multiplier", "4\r\nX-Bad:1"),
        "含 CRLF 的表单值应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("multiplier", "val\nline"),
        "含 LF 的表单值应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("multiplier", "val\rline"),
        "含 CR 的表单值应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("account", "user\0admin"),
        "含空字节的表单值应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("key\0", "1"),
        "含空字节的表单键应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("", "1"),
        "空键名应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry(null, "1"),
        "null 键名应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("account", null),
        "null 表单值应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("bad-key", "1"),
        "含非法连字符的键名应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry("bad.key", "1"),
        "含点号的键名应拒绝");
    check(
        !L075_LauncherProtocolBoundaryGuard.isSafeFormEntry(
            "a123456789_123456789_123456789_1234567890", "1"),
        "超过 40 字符的键名应拒绝");
  }
}
