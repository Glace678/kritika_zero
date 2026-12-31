// 【模块职责】验证 LiveGmOperator.banTarget 对 reason 中 ISO 控制字符的拒绝校验与正常封禁兼容。
// 【上游入口与下游输出】通过 AdminControlPlane HTTP 接口提交 POST /api/gm action=ban，校验状态码与 p9_fairplay_bans 落库结果。
// 【线程模型与不变量】每次运行使用独立临时 SQLite 库与随机端口，结束后关闭控制面并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 banTarget 参数校验后复跑本测试与 LiveGmAndBanRegression。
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
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHardeningTest_PR1512 {
  private static int assertions;

  private L126AdminHardeningTest_PR1512() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-hardening-");
    Path dbFile = dir.resolve("hardening.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedFixture(db);
      var secrets = Map.of("admin", "Adm1n-Strong#2026!Hardening".toCharArray());
      var sessions = new SessionManager();
      try (var plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        runBanReasonChecks(db, "http://127.0.0.1:" + plane.port());
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
  }

  private static void runBanReasonChecks(Database db, String base) throws Exception {
    var client = HttpClient.newHttpClient();
    var login =
        post(
            client,
            base + "/api/login",
            null,
            null,
            form("user", "admin", "password", "Adm1n-Strong#2026!Hardening"));
    ok(login.statusCode() == 200, "admin login 200");
    String cookie = extractCookie(login);
    String csrf = extractJsonString(login.body(), "csrf");
    ok(cookie != null && !cookie.isEmpty() && csrf != null && csrf.length() >= 16, "auth tokens");

    verifyRejectedReasons(db, client, base, cookie, csrf);
    verifyAcceptedReasons(db, client, base, cookie, csrf);
  }

  private static void verifyRejectedReasons(
      Database db, HttpClient client, String base, String cookie, String csrf) throws Exception {
    List<String> payloads =
        List.of(
            "cheat\r\nFAKE_AUDIT_ENTRY",
            "\u001b[31mred-ban-reason\u001b[0m",
            "line1\nline2",
            "tab\treason",
            "nul\u0000reason");
    for (String badReason : payloads) {
      var res =
          post(
              client,
              base + "/api/gm",
              cookie,
              csrf,
              form(
                  "action",
                  "ban",
                  "target_type",
                  "ACCOUNT",
                  "target_value",
                  "player1",
                  "duration",
                  "3600",
                  "reason",
                  badReason));
      ok(res.statusCode() == 400, "control char reason must be rejected 400: " + res.statusCode());
      ok(res.body().contains("\"invalid_request\""), "error body invalid_request");
    }
    ok(countBans(db) == 0, "p9_fairplay_bans must remain empty after rejected reasons");
    ok(countBanAudits(db) == 0, "p9_admin_audit_log must have zero ban entries after rejections");
  }

  private static void verifyAcceptedReasons(
      Database db, HttpClient client, String base, String cookie, String csrf) throws Exception {
    String chineseReason = "外挂加速（实证封禁，禁止申诉）！";
    var resChinese =
        post(
            client,
            base + "/api/gm",
            cookie,
            csrf,
            form(
                "action",
                "ban",
                "target_type",
                "ACCOUNT",
                "target_value",
                "player1",
                "duration",
                "3600",
                "reason",
                chineseReason));
    ok(resChinese.statusCode() == 200, "normal Chinese reason accepted 200");
    ok(resChinese.body().contains("\"ok\":true"), "Chinese ban ok=true");
    ok(chineseReason.equals(latestBanReason(db, "player1")), "Chinese reason persisted");

    var resBlank =
        post(
            client,
            base + "/api/gm",
            cookie,
            csrf,
            form(
                "action",
                "ban",
                "target_type",
                "ACCOUNT",
                "target_value",
                "player2",
                "duration",
                "1800",
                "reason",
                "   "));
    ok(resBlank.statusCode() == 200, "blank reason falls back to default 200");
    ok("GM 停权处理".equals(latestBanReason(db, "player2")), "blank reason stored default");

    var resOmitted =
        post(
            client,
            base + "/api/gm",
            cookie,
            csrf,
            form(
                "action",
                "ban",
                "target_type",
                "ACCOUNT",
                "target_value",
                "player3",
                "duration",
                "1800"));
    ok(resOmitted.statusCode() == 200, "omitted reason falls back to default 200");
    ok("GM 停权处理".equals(latestBanReason(db, "player3")), "omitted reason stored default");
    ok(countBans(db) == 3, "exactly three valid bans persisted");
  }

  private static void seedFixture(Database db) throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(1,'player1',0)");
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(2,'player2',0)");
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(3,'player3',0)");
    }
  }

  private static long countBans(Database db) throws Exception {
    try (var conn = db.open()) {
      var tables =
          AdminSupport.rows(
              conn, "SELECT name FROM sqlite_master WHERE type='table' AND name='p9_fairplay_bans'");
      if (tables.isEmpty()) {
        return 0;
      }
      return AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans");
    }
  }

  private static long countBanAudits(Database db) throws Exception {
    try (var conn = db.open()) {
      var tables =
          AdminSupport.rows(
              conn,
              "SELECT name FROM sqlite_master WHERE type='table' AND name='p9_admin_audit_log'");
      if (tables.isEmpty()) {
        return 0;
      }
      return AdminSupport.scalar(
          conn, "SELECT COUNT(*) FROM p9_admin_audit_log WHERE action='ban'");
    }
  }

  private static String latestBanReason(Database db, String targetValue) throws Exception {
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT reason FROM p9_fairplay_bans WHERE target_value=? ORDER BY id DESC LIMIT 1",
              targetValue);
      ok(!rows.isEmpty(), "ban row exists for " + targetValue);
      return String.valueOf(rows.get(0).get("reason"));
    }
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

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void ok(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }
}
