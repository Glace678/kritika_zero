// 【职责】验证 L075_AdminSingleHeaderGuard 胶囊对 5 类管理面安全头与重复 P9 Cookie 的正反例断言。
// 【上下游】直接测试 org.jfzr.redteam.guards.L075_AdminSingleHeaderGuard，无外部网络或数据库依赖。
// 【线程/不变量】单进程独立执行；合法单值请求 100% 放行，重复/拼接/畸形安全头与 Cookie 100% 拦截。
// 【验证入口】javac --release 21 编译后通过 java -ea 运行 org.jfzr.redteam.fuzz.L075_AdminMultiHeaderTest。
package org.jfzr.redteam.fuzz;

import com.sun.net.httpserver.Headers;
import org.jfzr.redteam.guards.L075_AdminSingleHeaderGuard;

public final class L075_AdminMultiHeaderTest {
  private static int assertions;

  private L075_AdminMultiHeaderTest() {}

  public static void main(String[] args) {
    testOriginHeader();
    testRefererHeader();
    testSecFetchSiteHeader();
    testContentTypeHeader();
    testCsrfHeader();
    testUniqueCookieExtraction();
    testBatchAdminSecurityHeaders();
    testInvalidArguments();
    System.out.println("L075_AdminMultiHeaderTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void expectRejected(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException 但放行: " + message);
  }

  private static void testOriginHeader() {
    Headers absent = new Headers();
    check(
        L075_AdminSingleHeaderGuard.validateSingleHeader(absent, "Origin") == null,
        "缺失 Origin 头应返回 null");

    Headers valid = new Headers();
    valid.add("Origin", "http://127.0.0.1:8080");
    check(
        "http://127.0.0.1:8080"
            .equals(L075_AdminSingleHeaderGuard.validateSingleHeader(valid, "Origin")),
        "单值合法 Origin 应放行");

    Headers padded = new Headers();
    padded.add("origin", "  https://admin.example.com  ");
    check(
        "https://admin.example.com"
            .equals(L075_AdminSingleHeaderGuard.validateSingleHeader(padded, "Origin")),
        "大小写不敏感与 OWS 去除后单值 Origin 应放行");

    Headers dup = new Headers();
    dup.add("Origin", "http://127.0.0.1:8080");
    dup.add("Origin", "http://evil.example");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(dup, "Origin"),
        "合法+恶意双 Origin 必须拒绝");

    Headers caseDup = new Headers();
    caseDup.add("Origin", "http://127.0.0.1:8080");
    caseDup.add("origin", "http://127.0.0.1:8080");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(caseDup, "Origin"),
        "即使值相同，重复 Origin 头仍必须 fail-closed 拒绝");

    Headers commaSmuggled = new Headers();
    commaSmuggled.add("Origin", "http://127.0.0.1:8080, http://evil.example");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(commaSmuggled, "Origin"),
        "逗号拼接多来源 Origin 必须拒绝");

    Headers spaceSmuggled = new Headers();
    spaceSmuggled.add("Origin", "http://127.0.0.1:8080 http://evil.example");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(spaceSmuggled, "Origin"),
        "空格拼接多来源 Origin 必须拒绝");

    Headers blank = new Headers();
    blank.add("Origin", "   ");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(blank, "Origin"),
        "空白 Origin 头必须拒绝");
  }

  private static void testRefererHeader() {
    Headers valid = new Headers();
    valid.add("Referer", "http://127.0.0.1:8080/index.html?view=live");
    check(
        "http://127.0.0.1:8080/index.html?view=live"
            .equals(L075_AdminSingleHeaderGuard.validateSingleHeader(valid, "Referer")),
        "单值合法 Referer 应放行");

    Headers dup = new Headers();
    dup.add("Referer", "http://127.0.0.1:8080/");
    dup.add("Referer", "https://attacker.evil/csrf");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(dup, "Referer"),
        "双 Referer 头必须拒绝");

    Headers comma = new Headers();
    comma.add("Referer", "http://127.0.0.1:8080/, https://attacker.evil/");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(comma, "Referer"),
        "逗号拼接多 Referer 必须拒绝");

    Headers crlf = new Headers();
    crlf.add("Referer", "http://127.0.0.1:8080/\r\n X-Injected: 1");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(crlf, "Referer"),
        "含 obs-fold CRLF 控制字符的 Referer 必须拒绝");

    Headers nul = new Headers();
    nul.add("Referer", "http://127.0.0.1:8080/\u0000evil");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(nul, "Referer"),
        "含 NUL 控制字符的 Referer 必须拒绝");
  }

  private static void testSecFetchSiteHeader() {
    Headers valid = new Headers();
    valid.add("Sec-Fetch-Site", "same-origin");
    check(
        "same-origin"
            .equals(L075_AdminSingleHeaderGuard.validateSingleHeader(valid, "Sec-Fetch-Site")),
        "单值合法 Sec-Fetch-Site 应放行");

    Headers dup = new Headers();
    dup.add("Sec-Fetch-Site", "same-origin");
    dup.add("Sec-Fetch-Site", "cross-site");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(dup, "Sec-Fetch-Site"),
        "双 Sec-Fetch-Site 头必须拒绝");

    Headers comma = new Headers();
    comma.add("Sec-Fetch-Site", "same-origin, cross-site");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(comma, "Sec-Fetch-Site"),
        "逗号拼接 Sec-Fetch-Site 必须拒绝");

    Headers space = new Headers();
    space.add("Sec-Fetch-Site", "same-origin cross-site");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(space, "Sec-Fetch-Site"),
        "空格拼接 Sec-Fetch-Site 必须拒绝");
  }

  private static void testContentTypeHeader() {
    Headers valid = new Headers();
    valid.add("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
    check(
        "application/x-www-form-urlencoded; charset=UTF-8"
            .equals(L075_AdminSingleHeaderGuard.validateSingleHeader(valid, "Content-Type")),
        "带 charset 参数的单值 Content-Type 应放行");

    Headers dup = new Headers();
    dup.add("Content-Type", "application/x-www-form-urlencoded");
    dup.add("Content-Type", "text/plain");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(dup, "Content-Type"),
        "双 Content-Type 头必须拒绝");

    Headers comma = new Headers();
    comma.add("Content-Type", "application/x-www-form-urlencoded, text/plain");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(comma, "Content-Type"),
        "逗号拼接 Content-Type 必须拒绝");

    Headers blank = new Headers();
    blank.add("Content-Type", "");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(blank, "Content-Type"),
        "空 Content-Type 头必须拒绝");
  }

  private static void testCsrfHeader() {
    Headers valid = new Headers();
    valid.add("X-P9-CSRF", "AbCdEf0123456789_-xyz");
    check(
        "AbCdEf0123456789_-xyz"
            .equals(L075_AdminSingleHeaderGuard.validateSingleHeader(valid, "X-P9-CSRF")),
        "单值合法 X-P9-CSRF 应放行");

    Headers dup = new Headers();
    dup.add("X-P9-CSRF", "valid_token_123");
    dup.add("X-P9-CSRF", "forged_token_456");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(dup, "X-P9-CSRF"),
        "双 X-P9-CSRF 头必须拒绝");

    Headers caseDup = new Headers();
    caseDup.add("X-P9-CSRF", "valid_token_123");
    caseDup.add("x-p9-csrf", "forged_token_456");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(caseDup, "X-P9-CSRF"),
        "大小写变体双 X-P9-CSRF 头必须拒绝");

    Headers comma = new Headers();
    comma.add("X-P9-CSRF", "valid_token_123, forged_token_456");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(comma, "X-P9-CSRF"),
        "逗号拼接 X-P9-CSRF 必须拒绝");
  }

  private static void testUniqueCookieExtraction() {
    Headers absent = new Headers();
    check(
        L075_AdminSingleHeaderGuard.extractUniqueCookie(absent, "P9") == null,
        "无 Cookie 头时提取 P9 应返回 null");

    Headers unrelated = new Headers();
    unrelated.add("Cookie", "theme=dark; P9_OTHER=ignored");
    check(
        L075_AdminSingleHeaderGuard.extractUniqueCookie(unrelated, "P9") == null,
        "仅含无关及前缀相似 Cookie 时应返回 null");

    Headers validSingle = new Headers();
    validSingle.add("Cookie", "theme=dark; P9=sessionToken_01; lang=zh-CN;");
    check(
        "sessionToken_01".equals(L075_AdminSingleHeaderGuard.extractUniqueCookie(validSingle, "P9")),
        "携带无关 Cookie 与单个 P9 Cookie 时应精准提取");

    Headers multiLineSingleP9 = new Headers();
    multiLineSingleP9.add("Cookie", "theme=dark");
    multiLineSingleP9.add("Cookie", "P9=sessionToken_02");
    check(
        "sessionToken_02"
            .equals(L075_AdminSingleHeaderGuard.extractUniqueCookie(multiLineSingleP9, "P9")),
        "多行 Cookie 头但仅含单个 P9 时应放行");

    Headers dupSameLine = new Headers();
    dupSameLine.add("Cookie", "P9=good_token; P9=evil_token");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(dupSameLine, "P9"),
        "同 Cookie 行中重复 P9= 片段必须拒绝");

    Headers dupIdentical = new Headers();
    dupIdentical.add("Cookie", "P9=same_token; P9=same_token");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(dupIdentical, "P9"),
        "同值重复 P9= 片段仍必须拒绝");

    Headers dupMultiLine = new Headers();
    dupMultiLine.add("Cookie", "P9=good_token");
    dupMultiLine.add("Cookie", "P9=evil_token");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(dupMultiLine, "P9"),
        "跨多行 Cookie 头的重复 P9= 必须拒绝");

    Headers dupPaddedKey = new Headers();
    dupPaddedKey.add("Cookie", "P9=good_token;  P9 = evil_token");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(dupPaddedKey, "P9"),
        "含空白填充的重复 P9 键必须拒绝");

    Headers commaFoldedCookie = new Headers();
    commaFoldedCookie.add("Cookie", "P9=good_token, P9=evil_token");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(commaFoldedCookie, "P9"),
        "逗号折叠的 P9 Cookie 必须拒绝");

    Headers crlfCookie = new Headers();
    crlfCookie.add("Cookie", "P9=good\r\n X-Inj: 1");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(crlfCookie, "P9"),
        "含 obs-fold CRLF 控制字符的 Cookie 头必须拒绝");

    Headers nulCookie = new Headers();
    nulCookie.add("Cookie", "P9=good\u0000evil");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(nulCookie, "P9"),
        "含 NUL 控制字符的 Cookie 头必须拒绝");
  }

  private static void testBatchAdminSecurityHeaders() {
    Headers clean = new Headers();
    clean.add("Origin", "http://127.0.0.1:8080");
    clean.add("Referer", "http://127.0.0.1:8080/");
    clean.add("Sec-Fetch-Site", "same-origin");
    clean.add("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
    clean.add("X-P9-CSRF", "csrf_token_abc");
    clean.add("Cookie", "P9=session_token_xyz");
    L075_AdminSingleHeaderGuard.validateAdminSecurityHeaders(clean);
    assertions++;

    Headers poisoned = new Headers();
    poisoned.add("Origin", "http://127.0.0.1:8080");
    poisoned.add("Content-Type", "application/x-www-form-urlencoded");
    poisoned.add("X-P9-CSRF", "csrf_token_abc");
    poisoned.add("Cookie", "P9=good; P9=evil");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateAdminSecurityHeaders(poisoned),
        "批量守卫必须拦截重复 P9 Cookie");
  }

  private static void testInvalidArguments() {
    Headers empty = new Headers();
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(null, "Origin"),
        "null Headers 必须 fail-closed 拒绝");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(empty, null),
        "null headerName 必须 fail-closed 拒绝");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.validateSingleHeader(empty, "  "),
        "空白 headerName 必须 fail-closed 拒绝");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(null, "P9"),
        "null Headers 提取 Cookie 必须 fail-closed 拒绝");
    expectRejected(
        () -> L075_AdminSingleHeaderGuard.extractUniqueCookie(empty, ""),
        "空 cookieName 必须 fail-closed 拒绝");
  }
}
