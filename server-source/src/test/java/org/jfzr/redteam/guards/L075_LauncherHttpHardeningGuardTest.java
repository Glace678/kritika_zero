// 【模块职责】验证 L075_LauncherHttpHardeningGuard 的五项协议入口校验、响应头加固与错误脱敏能力。
// 【上游入口与下游输出】独立运行于 JDK 21，直接测试胶囊纯函数及本地回环 HttpServer 端到端行为。
// 【线程模型与不变量】单线程启动临时回环监听并在 finally 中释放，不触碰生产库、配置与既有代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单路由、跨站策略或安全头时同步补充本单测正反例。
package org.jfzr.redteam.guards;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class L075_LauncherHttpHardeningGuardTest {
  private static int assertions;

  private L075_LauncherHttpHardeningGuardTest() {}

  public static void main(String[] args) throws Exception {
    testStrictAllowedRawPath();
    testAllowedLoopbackHost();
    testAllowedClientRequest();
    testSecurityHeadersAndCrlfRejection();
    testSanitizeClientErrorMessage();
    testEnforceRequestEndToEndLoopback();
    System.out.println(
        "L075_LauncherHttpHardeningGuardTest PASS: assertions="
            + assertions
            + " rawPath=OK host=OK csrfCt=OK headers=OK errorSanitize=OK e2e=OK");
  }

  private static void testStrictAllowedRawPath() {
    List<String> validPaths =
        List.of(
            "/api/status",
            "/api/register",
            "/api/login",
            "/api/ticket",
            "/api/experience",
            "/api/shutdown");
    for (String path : validPaths) {
      check(
          L075_LauncherHttpHardeningGuard.isStrictAllowedRawPath(path),
          "expected valid rawPath: " + path);
    }

    List<String> invalidPaths =
        List.of(
            "/api/st%61tus",
            "/api/%73tatus",
            "/api/%2e%2e/api/status",
            "/api/%252e%252e/status",
            "/api/../api/status",
            "/api/status\\evil",
            "/api//status",
            "/api/status\u0000",
            "/api/status\r\n",
            "/api/status/",
            "/api/unknown",
            "/status",
            "",
            "   ");
    for (String path : invalidPaths) {
      check(
          !L075_LauncherHttpHardeningGuard.isStrictAllowedRawPath(path),
          "expected rejected rawPath: " + path);
    }
    check(!L075_LauncherHttpHardeningGuard.isStrictAllowedRawPath(null), "null rawPath rejected");
  }

  private static void testAllowedLoopbackHost() {
    check(
        L075_LauncherHttpHardeningGuard.isAllowedLoopbackHost("127.0.0.1:39039", 39039),
        "127.0.0.1:<port> allowed");
    check(
        L075_LauncherHttpHardeningGuard.isAllowedLoopbackHost("localhost:39039", 39039),
        "localhost:<port> allowed");
    check(
        L075_LauncherHttpHardeningGuard.isAllowedLoopbackHost("LOCALHOST:39039", 39039),
        "LOCALHOST:<port> allowed");
    check(
        L075_LauncherHttpHardeningGuard.isAllowedLoopbackHost("[::1]:39039", 39039),
        "[::1]:<port> allowed");

    List<String> evilHosts =
        List.of(
            "evil.attacker.com:39039",
            "127.0.0.1:39040",
            "127.0.0.1",
            "localhost",
            "0.0.0.0:39039",
            "127.0.0.1.evil.com:39039",
            "127.0.0.1:39039@evil.com",
            "127.0.0.1:39039\r\nX-Evil: 1",
            " 127.0.0.1:39039",
            "");
    for (String host : evilHosts) {
      check(
          !L075_LauncherHttpHardeningGuard.isAllowedLoopbackHost(host, 39039),
          "expected rejected Host: " + host);
    }
    check(!L075_LauncherHttpHardeningGuard.isAllowedLoopbackHost(null, 39039), "null Host rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedLoopbackHost("127.0.0.1:0", 0),
        "port 0 rejected");
  }

  private static void testAllowedClientRequest() {
    check(
        L075_LauncherHttpHardeningGuard.isAllowedClientRequest("GET", null, null, null, null),
        "native launcher GET allowed");
    check(
        L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, null, null),
        "native launcher POST without Content-Type allowed");
    check(
        L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, null, "application/x-www-form-urlencoded"),
        "native launcher POST form-urlencoded allowed");
    check(
        L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, "none", "application/x-www-form-urlencoded; charset=UTF-8"),
        "POST with charset=UTF-8 and Sec-Fetch-Site=none allowed");
    check(
        L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST",
            null,
            "http://127.0.0.1:39039/",
            "same-origin",
            "application/x-www-form-urlencoded"),
        "same-origin loopback referer allowed");

    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", "http://127.0.0.1:39039", null, null, "application/x-www-form-urlencoded"),
        "any Origin rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "GET", "null", null, null, null),
        "Origin: null rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "GET", "", null, null, null),
        "empty Origin header rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST",
            null,
            "https://evil.attacker.example/csrf",
            null,
            "application/x-www-form-urlencoded"),
        "cross-site Referer rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST",
            null,
            "http://127.0.0.1:39039@evil.com/csrf",
            null,
            "application/x-www-form-urlencoded"),
        "userinfo Referer rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, "cross-site", "application/x-www-form-urlencoded"),
        "Sec-Fetch-Site: cross-site rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, "same-site", "application/x-www-form-urlencoded"),
        "Sec-Fetch-Site: same-site rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, null, "text/plain"),
        "POST text/plain rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, null, "text/plain; charset=utf-8"),
        "POST text/plain; charset=utf-8 rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, null, "multipart/form-data; boundary=----abc"),
        "POST multipart/form-data rejected");
    check(
        !L075_LauncherHttpHardeningGuard.isAllowedClientRequest(
            "POST", null, null, null, "application/json"),
        "POST application/json rejected");
  }

  private static void testSecurityHeadersAndCrlfRejection() {
    Headers headers = new Headers();
    L075_LauncherHttpHardeningGuard.applySecurityHeaders(headers);

    check(
        "nosniff".equals(headers.getFirst("X-Content-Type-Options")),
        "X-Content-Type-Options set");
    check("DENY".equals(headers.getFirst("X-Frame-Options")), "X-Frame-Options set");
    check(
        "default-src 'none'; frame-ancestors 'none'"
            .equals(headers.getFirst("Content-Security-Policy")),
        "Content-Security-Policy set");
    check("no-referrer".equals(headers.getFirst("Referrer-Policy")), "Referrer-Policy set");

    check(
        "safe-value".equals(L075_LauncherHttpHardeningGuard.requireSafeHeaderValue("X-Test", "safe-value")),
        "safe header value passes");

    assertThrowsIllegalArgument(
        () -> L075_LauncherHttpHardeningGuard.requireSafeHeaderValue("X-Test", "val\r\nX-Injected: 1"),
        "CRLF in header value rejected");
    assertThrowsIllegalArgument(
        () -> L075_LauncherHttpHardeningGuard.requireSafeHeaderValue("X-Test", "val\nnext"),
        "LF in header value rejected");
    assertThrowsIllegalArgument(
        () -> L075_LauncherHttpHardeningGuard.requireSafeHeaderValue("X-Test", "val\u0000null"),
        "NUL in header value rejected");
    assertThrowsIllegalArgument(
        () -> L075_LauncherHttpHardeningGuard.requireSafeHeaderValue("X-Bad\r\nName", "val"),
        "CRLF in header name rejected");
    assertThrowsIllegalArgument(
        () -> L075_LauncherHttpHardeningGuard.requireSafeHeaderValue("X-Bad:Name", "val"),
        "colon in header name rejected");
  }

  private static void testSanitizeClientErrorMessage() {
    NumberFormatException nfe =
        new NumberFormatException("For input string: \"1\r\nX-Injected: evil12\"");
    String sanitizedNfe = L075_LauncherHttpHardeningGuard.sanitizeClientErrorMessage(nfe);
    check("参数格式无效".equals(sanitizedNfe), "NumberFormatException sanitized");
    check(!sanitizedNfe.contains("\r") && !sanitizedNfe.contains("\n"), "no CRLF in sanitized error");

    IllegalArgumentException jdkLeak =
        new IllegalArgumentException("URLDecoder: Illegal hex characters in escape (%) pattern");
    check(
        "参数格式无效".equals(L075_LauncherHttpHardeningGuard.sanitizeClientErrorMessage(jdkLeak)),
        "JDK IllegalArgumentException sanitized");

    IllegalArgumentException crlfInjectedWhitelist =
        new IllegalArgumentException("密码须为 6 至 128 位\r\nX-Injected: 1");
    check(
        "参数格式无效"
            .equals(L075_LauncherHttpHardeningGuard.sanitizeClientErrorMessage(crlfInjectedWhitelist)),
        "CRLF appended to whitelisted message rejected");

    List<String> whitelisted =
        List.of(
            "登录请求过多，请稍后重试",
            "账号须为 3 至 32 位字母、数字或下划线",
            "密码须为 6 至 128 位",
            "账号已存在，请直接登录",
            "经验倍率必须为 1 至 20 的整数");
    for (String msg : whitelisted) {
      String result =
          L075_LauncherHttpHardeningGuard.sanitizeClientErrorMessage(
              new IllegalArgumentException(msg));
      check(msg.equals(result), "whitelisted business message preserved: " + msg);
    }

    check(
        "参数格式无效".equals(L075_LauncherHttpHardeningGuard.sanitizeClientErrorMessage(null)),
        "null throwable sanitized");
  }

  private static void testEnforceRequestEndToEndLoopback() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
    int port = server.getAddress().getPort();
    server.createContext(
        "/api/",
        exchange -> {
          try {
            if (!L075_LauncherHttpHardeningGuard.enforceRequest(exchange)) {
              return;
            }
            byte[] ok = "{\"status\":\"ready\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            L075_LauncherHttpHardeningGuard.applySecurityHeaders(exchange.getResponseHeaders());
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
          } finally {
            exchange.close();
          }
        });
    server.start();
    try {
      String okResp =
          sendRawHttp(
              port,
              "GET /api/status HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "Connection: close\r\n\r\n");
      check(okResp.startsWith("HTTP/1.1 200"), "valid /api/status returns 200");
      check(okResp.contains("X-content-type-options: nosniff") || okResp.contains("X-Content-Type-Options: nosniff"), "200 has nosniff");
      check(okResp.contains("X-frame-options: DENY") || okResp.contains("X-Frame-Options: DENY"), "200 has DENY");

      String encodedResp =
          sendRawHttp(
              port,
              "GET /api/st%61tus HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "Connection: close\r\n\r\n");
      check(encodedResp.startsWith("HTTP/1.1 400"), "encoded /api/st%61tus returns 400");

      String evilHostResp =
          sendRawHttp(
              port,
              "GET /api/status HTTP/1.1\r\n"
                  + "Host: evil.attacker.com:"
                  + port
                  + "\r\n"
                  + "Connection: close\r\n\r\n");
      check(evilHostResp.startsWith("HTTP/1.1 403"), "evil Host returns 403");

      String csrfTextPlainResp =
          sendRawHttp(
              port,
              "POST /api/experience HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "Content-Type: text/plain\r\n"
                  + "Content-Length: 12\r\n"
                  + "Connection: close\r\n\r\n"
                  + "multiplier=5");
      check(csrfTextPlainResp.startsWith("HTTP/1.1 415"), "POST text/plain returns 415");

      String csrfRefererResp =
          sendRawHttp(
              port,
              "POST /api/experience HTTP/1.1\r\n"
                  + "Host: 127.0.0.1:"
                  + port
                  + "\r\n"
                  + "Referer: https://evil.attacker.example/csrf\r\n"
                  + "Content-Type: application/x-www-form-urlencoded\r\n"
                  + "Content-Length: 12\r\n"
                  + "Connection: close\r\n\r\n"
                  + "multiplier=5");
      check(csrfRefererResp.startsWith("HTTP/1.1 403"), "cross-site Referer returns 403");
    } finally {
      server.stop(0);
    }
  }

  private static String sendRawHttp(int port, String rawRequest) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(3000);
      OutputStream out = socket.getOutputStream();
      out.write(rawRequest.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      BufferedReader reader =
          new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
      StringBuilder response = new StringBuilder();
      String line;
      while ((line = reader.readLine()) != null) {
        response.append(line).append('\n');
      }
      return response.toString();
    }
  }

  private static void assertThrowsIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
