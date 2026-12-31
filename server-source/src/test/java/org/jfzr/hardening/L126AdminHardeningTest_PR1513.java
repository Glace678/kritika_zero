// 【模块职责】验证管理审计视图对非 SUPER_ADMIN 角色脱敏 rollback_token，防止越权泄露回滚令牌。
// 【上游入口与下游输出】独立在临时 SQLite 库启动本机 AdminControlPlane，经真实 HTTP 接口验证各角色行为。
// 【线程模型与不变量】单测独立隔离，不触碰线上数据库或外部服务；测试结束后清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 ConsoleData.auditView 或回滚链路后重新编译并运行本类。
package org.jfzr.hardening;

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
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHardeningTest_PR1513 {
  private static int assertions;

  private L126AdminHardeningTest_PR1513() {}

  public static void main(String[] args) throws Exception {
    verifyAuditViewRedactsRollbackTokenForOperator();
    System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
  }

  private static void verifyAuditViewRedactsRollbackTokenForOperator() throws Exception {
    Path dir = Files.createTempDirectory("l126-audit-redaction-");
    Path dbFile = dir.resolve("l126-audit.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!L126Red".toCharArray(),
              "operator", "Oper-Strong#2026!L126Red".toCharArray(),
              "viewer", "View-Strong#2026!L126Red".toCharArray());
      try (var plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = HttpClient.newHttpClient();
        SessionAuth admin = login(client, base, "admin", "Adm1n-Strong#2026!L126Red");
        SessionAuth operator = login(client, base, "operator", "Oper-Strong#2026!L126Red");
        SessionAuth viewer = login(client, base, "viewer", "View-Strong#2026!L126Red");

        String rollbackToken = executeRateUpdate(client, base, admin);
        verifyAuditVisibility(client, base, admin, operator, viewer, rollbackToken);
        verifyRollbackStillWorks(client, base, admin, rollbackToken);
      }
      try (var conn = db.open()) {
        ok(LiveGmOperator.verifyAuditChain(conn), "p9_admin_audit_log hash chain remains valid");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static String executeRateUpdate(HttpClient client, String base, SessionAuth admin)
      throws Exception {
    HttpResponse<String> rateRes =
        post(
            client,
            base + "/api/gm",
            admin.cookie(),
            admin.csrf(),
            form("action", "rates", "key", "experience", "value", "1.5"));
    ok(rateRes.statusCode() == 200, "SUPER_ADMIN set_rate returns 200: " + rateRes.body());
    String rollbackToken = extractJsonString(rateRes.body(), "rollbackToken");
    ok(
        rollbackToken != null && rollbackToken.startsWith("rb_rate_"),
        "set_rate returns rollbackToken: " + rateRes.body());
    return rollbackToken;
  }

  private static void verifyAuditVisibility(
      HttpClient client,
      String base,
      SessionAuth admin,
      SessionAuth operator,
      SessionAuth viewer,
      String rollbackToken)
      throws Exception {
    HttpResponse<String> adminAudit = get(client, base + "/api/view?view=audit", admin.cookie());
    ok(adminAudit.statusCode() == 200, "SUPER_ADMIN audit view returns 200");
    ok(
        adminAudit.body().contains("\"rollback_token\":\"" + rollbackToken + "\""),
        "SUPER_ADMIN audit view contains full rollback_token");

    HttpResponse<String> opAudit = get(client, base + "/api/view?view=audit", operator.cookie());
    ok(opAudit.statusCode() == 200, "GM_OPERATOR audit view returns 200");
    ok(
        opAudit.body().contains("\"event\":\"rates\"")
            && opAudit.body().contains("\"target\":\"experience\""),
        "GM_OPERATOR audit view still shows audit event metadata");
    ok(
        !opAudit.body().contains(rollbackToken),
        "GM_OPERATOR audit view must not leak SUPER_ADMIN rollback_token");
    ok(
        opAudit.body().contains("\"rollback_token\":\"\""),
        "GM_OPERATOR audit view redacts rollback_token to empty string");

    HttpResponse<String> viewerAudit = get(client, base + "/api/view?view=audit", viewer.cookie());
    ok(viewerAudit.statusCode() == 403, "VIEWER audit view remains forbidden (403)");
  }

  private static void verifyRollbackStillWorks(
      HttpClient client, String base, SessionAuth admin, String rollbackToken) throws Exception {
    HttpResponse<String> rollbackRes =
        post(
            client,
            base + "/api/gm",
            admin.cookie(),
            admin.csrf(),
            form("action", "rollback", "token", rollbackToken));
    ok(rollbackRes.statusCode() == 200, "SUPER_ADMIN rollback still succeeds: " + rollbackRes.body());
    ok(rollbackRes.body().contains("\"ok\":true"), "SUPER_ADMIN rollback response ok=true");
  }

  private record SessionAuth(String cookie, String csrf) {}

  private static SessionAuth login(HttpClient client, String base, String user, String password)
      throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", user, "password", password));
    ok(res.statusCode() == 200, "login 200 for " + user + ": " + res.body());
    String cookie = extractCookie(res);
    String csrf = extractJsonString(res.body(), "csrf");
    ok(cookie != null && !cookie.isEmpty() && csrf != null && !csrf.isEmpty(), "session issued for " + user);
    return new SessionAuth(cookie, csrf);
  }

  private static void ok(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static String enc(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String form(String... kv) {
    var sb = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        sb.append('&');
      }
      sb.append(enc(kv[i])).append('=').append(enc(kv[i + 1]));
    }
    return sb.toString();
  }

  private static String extractCookie(HttpResponse<String> response) {
    String sc = response.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    return semi > 0 ? sc.substring(0, semi) : sc;
  }

  private static String extractJsonString(String json, String key) {
    String pat = "\"" + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      return null;
    }
    int start = idx + pat.length();
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }

  private static HttpResponse<String> get(HttpClient client, String url, String cookie)
      throws Exception {
    var builder = HttpRequest.newBuilder(URI.create(url)).GET();
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, String cookie, String csrf, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }
    if (csrf != null) {
      builder.header("X-P9-CSRF", csrf);
    }
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static void deleteTree(Path root) throws java.io.IOException {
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
