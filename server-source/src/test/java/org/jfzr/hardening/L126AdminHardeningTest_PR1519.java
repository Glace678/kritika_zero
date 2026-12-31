// 【模块职责】验证未认证拒绝噪声桶与已认证 RBAC 403 审计桶隔离的红队对抗回归测试。
// 【上游入口与下游输出】独立启动临时 SQLite 与本机 AdminControlPlane，校验 p9_admin_audit_log 落盘与审计链。
// 【线程模型与不变量】所有测试在临时隔离目录运行，结束后释放控制面、数据库连接与临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改拒绝审计节流逻辑后运行本测试及既有管理回归套件。
package org.jfzr.hardening;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

/**
 * L126 安全加固对抗测试：复现 P05_DENIED_AUDIT_GLOBAL_BLINDING，验证未认证洪泛不会致盲已认证 RBAC 403 审计。
 */
public final class L126AdminHardeningTest_PR1519 {
  private static final String ADMIN_PASS = "Adm1n-Hardening#2026!L126";
  private static final String OPERATOR_PASS = "Oper-Hardening#2026!L126";
  private static final String VIEWER_PASS = "View-Hardening#2026!L126";
  private static int assertions;

  private record SessionToken(String cookie, String csrf) {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-hardening-");
    try {
      verifyReadWriteUnauthFloodDoesNotBlindRbac403(dir.resolve("rw-hardening.db"));
      verifyReadOnlyUnauthFloodDoesNotBlindRbac403(dir.resolve("ro-hardening.db"));
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
  }

  private static void verifyReadWriteUnauthFloodDoesNotBlindRbac403(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, freshSecrets(), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = newHttpClient();

        // 1. 先建立合法 GM_OPERATOR 会话（模拟被盗取的运维会话）
        SessionToken operator = login(client, base, "operator", OPERATOR_PASS);

        // 2. 注入 35 次不同伪造账号的未认证登录失败，耗尽 30/min 未认证桶并验证防洪上限
        floodUnauthenticatedLogins(client, base, 35);
        try (Connection conn = db.open()) {
          long authDeniedRows = countAuditRows(conn, "auth_denied", null, null, null);
          check(
              authDeniedRows == 30L,
              "未认证登录洪泛应被严格限制在 30 条/分钟，实际写入=" + authDeniedRows);
        }

        // 3. 在未认证桶饱和后，GM_OPERATOR 越权调用高危接口仍必须落盘 403 拒绝审计
        assertGmForbidden(
            client, base, operator, form("action", "edit_character", "character_id", "1", "level", "99"));
        assertGmForbidden(client, base, operator, form("action", "backup"));
        assertGmForbidden(client, base, operator, form("action", "rollback", "token", "FakeRbTok126"));

        try (Connection conn = db.open()) {
          long editRows = countAuditRows(conn, "access_denied", "operator", "GM_OPERATOR", "edit_character:403");
          long backupRows = countAuditRows(conn, "access_denied", "operator", "GM_OPERATOR", "backup:403");
          long rollbackRows = countAuditRows(conn, "access_denied", "operator", "GM_OPERATOR", "rollback:403");
          check(editRows >= 1L, "30 次未认证失败后 edit_character 403 审计不得被致盲，实际=" + editRows);
          check(backupRows >= 1L, "30 次未认证失败后 backup 403 审计不得被致盲，实际=" + backupRows);
          check(rollbackRows >= 1L, "30 次未认证失败后 rollback 403 审计不得被致盲，实际=" + rollbackRows);
        }

        // 4. 验证已认证桶自身也具备单键 10/min 防洪边界，不会无限制放大 SQLite 写入
        for (int i = 0; i < 11; i++) {
          assertGmForbidden(
              client, base, operator, form("action", "edit_character", "character_id", "1", "level", "99"));
        }
        try (Connection conn = db.open()) {
          long editRowsAfterBurst =
              countAuditRows(conn, "access_denied", "operator", "GM_OPERATOR", "edit_character:403");
          check(
              editRowsAfterBurst == 10L,
              "已认证桶单键应受 10 条/分钟上限约束，实际写入=" + editRowsAfterBurst);
          check(LiveGmOperator.verifyAuditChain(conn), "审计哈希链在对抗测试后必须保持完整");
        }
      }
    }
  }

  private static void verifyReadOnlyUnauthFloodDoesNotBlindRbac403(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, freshSecrets(), false)) {
        String base = "http://127.0.0.1:" + plane.port();
        var client = newHttpClient();

        SessionToken viewer = login(client, base, "viewer", VIEWER_PASS);
        SessionToken admin = login(client, base, "admin", ADMIN_PASS);

        floodUnauthenticatedLogins(client, base, 35);

        HttpResponse<String> deniedView = get(client, base + "/api/view?view=audit", viewer.cookie());
        check(deniedView.statusCode() == 403, "VIEWER 访问 audit 视图应返回 403");

        HttpResponse<String> auditView = get(client, base + "/api/view?view=audit", admin.cookie());
        check(auditView.statusCode() == 200, "SUPER_ADMIN 读取 audit 视图应返回 200");
        check(
            auditView.body().contains("\"event\":\"access_denied\"")
                && auditView.body().contains("\"target\":\"view:audit:403\""),
            "只读模式下未认证洪泛后仍应记录已认证 VIEWER 的 view:audit:403 拒绝审计");
      }
    }
  }

  private static void floodUnauthenticatedLogins(HttpClient client, String base, int count)
      throws Exception {
    for (int i = 1; i <= count; i++) {
      String forgedUser = String.format("forged_attacker_%02d", i);
      HttpResponse<String> res =
          post(client, base + "/api/login", null, null, form("user", forgedUser, "password", "WrongPass#126!"));
      int code = res.statusCode();
      check(code == 401 || code == 429, "伪造登录应返回 401 或 429，实际=" + code);
    }
  }

  private static void assertGmForbidden(
      HttpClient client, String base, SessionToken token, String body) throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/gm", token.cookie(), token.csrf(), body);
    check(res.statusCode() == 403, "越权 GM 请求应返回 403，实际=" + res.statusCode());
  }

  private static long countAuditRows(
      Connection conn, String action, String actor, String role, String target) throws Exception {
    var sql = new StringBuilder("SELECT COUNT(*) FROM p9_admin_audit_log WHERE action=?");
    var params = new java.util.ArrayList<Object>();
    params.add(action);
    if (actor != null) {
      sql.append(" AND actor=?");
      params.add(actor);
    }
    if (role != null) {
      sql.append(" AND role=?");
      params.add(role);
    }
    if (target != null) {
      sql.append(" AND target=?");
      params.add(target);
    }
    return AdminSupport.scalar(conn, sql.toString(), params.toArray());
  }

  private static Map<String, char[]> freshSecrets() {
    var secrets = new HashMap<String, char[]>();
    secrets.put("admin", ADMIN_PASS.toCharArray());
    secrets.put("operator", OPERATOR_PASS.toCharArray());
    secrets.put("viewer", VIEWER_PASS.toCharArray());
    return secrets;
  }

  private static HttpClient newHttpClient() {
    return HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3))
        .build();
  }

  private static SessionToken login(
      HttpClient client, String base, String user, String password) throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", user, "password", password));
    check(res.statusCode() == 200, "登录失败 user=" + user + " status=" + res.statusCode());
    String rawCookie = res.headers().firstValue("Set-Cookie").orElse("");
    int semi = rawCookie.indexOf(';');
    String cookie = semi > 0 ? rawCookie.substring(0, semi) : rawCookie;
    String csrf = extractJsonString(res.body(), "csrf");
    check(!cookie.isEmpty() && csrf != null && csrf.length() >= 16, "应签发有效 cookie 与 csrf");
    return new SessionToken(cookie, csrf);
  }

  private static HttpResponse<String> get(HttpClient client, String url, String cookie)
      throws Exception {
    var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(6)).GET();
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, String cookie, String csrf, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(6))
            .header("Content-Type", "application/x-www-form-urlencoded");
    if (cookie != null && !cookie.isEmpty()) {
      builder.header("Cookie", cookie);
    }
    if (csrf != null && !csrf.isEmpty()) {
      builder.header("X-P9-CSRF", csrf);
    }
    return client.send(
        builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String form(String... kv) {
    var sb = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        sb.append('&');
      }
      sb.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
    }
    return sb.toString();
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

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 清理临时目录失败不影响主测试断言结果
        }
      });
    } catch (Exception ignored) {
      // 忽略临时目录遍历异常
    }
  }
}
