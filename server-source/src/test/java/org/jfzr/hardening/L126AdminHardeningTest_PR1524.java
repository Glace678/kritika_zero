// 【模块职责】验证后台批次撤回邮件的表存在性校验与已领删除台账隔离。
// 【上游入口与下游输出】独立红队单测在临时 SQLite 库启动 AdminControlPlane 并断言 HTTP 与持久化结果。
// 【线程模型与不变量】每个用例使用独立临时数据库与本地端口，结束后清理资源且不触碰生产库。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 L126AdminHardeningTest 复验空库 400、已领删除不误标及审计 mailIds。
package org.jfzr.hardening;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHardeningTest_PR1524 {
  private static final String ADMIN_PASS = "Adm1n-Strong#2026!Hardening";
  private static int assertions;

  private L126AdminHardeningTest_PR1524() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-hardening-");
    try {
      testRecallBatchOnEmptyDbReturnsBusinessError(dir);
      testRecallBatchDoesNotStampClaimedDeletedMailAndAuditsIds(dir);
      testRecallBatchWhenAllClaimedKeepsLedgerNull(dir);
      System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
    } finally {
      deleteRecursive(dir);
    }
  }

  private static void testRecallBatchOnEmptyDbReturnsBusinessError(Path dir) throws Exception {
    Path dbFile = dir.resolve("empty-recall-batch.db");
    try (Database db = new Database(dbFile.toString());
        AdminControlPlane plane =
            new AdminControlPlane(
                db, new SessionManager(), 0, Map.of("admin", ADMIN_PASS.toCharArray()), true)) {
      String base = "http://127.0.0.1:" + plane.port();
      HttpClient client = HttpClient.newHttpClient();
      AuthSession auth = loginAdmin(client, base);

      try (var conn = db.open()) {
        long mailTableCount =
            AdminSupport.scalar(
                conn, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='track2_mail'");
        ok(mailTableCount == 0, "empty db must not have track2_mail table");
      }

      HttpResponse<String> res =
          post(
              client,
              base + "/api/gm",
              auth.cookie(),
              auth.csrf(),
              form("action", "recall_mail", "batch_id", "mail_batch_1"));
      ok(
          res.statusCode() == 400 && res.body().contains("invalid_request"),
          "empty db recall_mail(batch_id) must return 400 invalid_request, got status="
              + res.statusCode()
              + " body="
              + res.body());
    }
  }

  private static void testRecallBatchDoesNotStampClaimedDeletedMailAndAuditsIds(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("ledger-recall-batch.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacters(db, 10L, 20L, 30L);

      try (AdminControlPlane plane =
          new AdminControlPlane(
              db, new SessionManager(), 0, Map.of("admin", ADMIN_PASS.toCharArray()), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession auth = loginAdmin(client, base);

        HttpResponse<String> sendRes =
            post(
                client,
                base + "/api/gm",
                auth.cookie(),
                auth.csrf(),
                form(
                    "action", "send_mail",
                    "owner", "0",
                    "confirm_broadcast", "true",
                    "title", "L126 Batch Recall Test",
                    "message", "Verify exact ledger update",
                    "gold", "500"));
        ok(sendRes.statusCode() == 200, "broadcast send_mail 200 got=" + sendRes.body());
        String batchId = extractJsonString(sendRes.body(), "batchId");
        ok(batchId != null && batchId.startsWith("mail_batch_"), "batchId issued");
        long milestone = -Long.parseLong(batchId.substring("mail_batch_".length()));

        final long claimedDeletedMailId;
        final long claimedActiveMailId;
        final long unclaimedMailId;
        try (var conn = db.open()) {
          claimedDeletedMailId =
              AdminSupport.scalar(
                  conn, "SELECT id FROM track2_mail WHERE milestone=? AND owner=10", milestone);
          claimedActiveMailId =
              AdminSupport.scalar(
                  conn, "SELECT id FROM track2_mail WHERE milestone=? AND owner=20", milestone);
          unclaimedMailId =
              AdminSupport.scalar(
                  conn, "SELECT id FROM track2_mail WHERE milestone=? AND owner=30", milestone);

          int u1 =
              AdminSupport.update(
                  conn, "UPDATE track2_mail SET claimed=1, deleted=1 WHERE id=?", claimedDeletedMailId);
          int u2 =
              AdminSupport.update(
                  conn, "UPDATE track2_mail SET claimed=1, deleted=0 WHERE id=?", claimedActiveMailId);
          ok(u1 == 1 && u2 == 1, "prepared claimed+deleted and claimed+active mails");
        }

        HttpResponse<String> recallRes =
            post(
                client,
                base + "/api/gm",
                auth.cookie(),
                auth.csrf(),
                form("action", "recall_mail", "batch_id", batchId));
        ok(
            recallRes.statusCode() == 200
                && extractJsonLong(recallRes.body(), "recalledCount") == 1
                && batchId.equals(extractJsonString(recallRes.body(), "batchId")),
            "batch recall succeeded for 1 unclaimed mail got=" + recallRes.body());
        long auditId = extractJsonLong(recallRes.body(), "auditId");

        try (var conn = db.open()) {
          ok(
              AdminSupport.scalar(
                      conn, "SELECT deleted FROM track2_mail WHERE id=?", unclaimedMailId)
                  == 1,
              "unclaimed mail marked deleted");
          ok(
              AdminSupport.scalar(
                      conn, "SELECT deleted FROM track2_mail WHERE id=?", claimedActiveMailId)
                  == 0,
              "claimed active mail remains undeleted");
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NOT NULL",
                      unclaimedMailId)
                  == 1,
              "unclaimed mail stamped recalled_at");
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NULL",
                      claimedDeletedMailId)
                  == 1,
              "claimed+deleted mail must keep recalled_at NULL");
          ok(
              AdminSupport.scalar(
                      conn,
                      "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NULL",
                      claimedActiveMailId)
                  == 1,
              "claimed+active mail must keep recalled_at NULL");

          var auditRows =
              AdminSupport.rows(
                  conn, "SELECT after_json FROM p9_admin_audit_log WHERE id=?", auditId);
          ok(auditRows.size() == 1, "audit row exists for recall_mail");
          String afterJson = String.valueOf(auditRows.getFirst().get("after_json"));
          String expectedMailIds = "\"mailIds\":[" + unclaimedMailId + "]";
          ok(
              afterJson.contains(expectedMailIds),
              "audit after_json must record exact recalled mailIds got=" + afterJson);
          int arrayStart = afterJson.indexOf("\"mailIds\":[") + "\"mailIds\":[".length();
          int arrayEnd = afterJson.indexOf(']', arrayStart);
          ok(
              arrayEnd > arrayStart
                  && afterJson.substring(arrayStart, arrayEnd).equals(Long.toString(unclaimedMailId)),
              "audit mailIds array must contain only the recalled mailId got=" + afterJson);
          ok(LiveGmOperator.verifyAuditChain(conn), "audit chain remains valid");
        }
      }
    }
  }

  private static void testRecallBatchWhenAllClaimedKeepsLedgerNull(Path dir) throws Exception {
    Path dbFile = dir.resolve("all-claimed-recall-batch.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacters(db, 101L, 102L);

      try (AdminControlPlane plane =
          new AdminControlPlane(
              db, new SessionManager(), 0, Map.of("admin", ADMIN_PASS.toCharArray()), true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        AuthSession auth = loginAdmin(client, base);

        HttpResponse<String> sendRes =
            post(
                client,
                base + "/api/gm",
                auth.cookie(),
                auth.csrf(),
                form(
                    "action", "send_mail",
                    "owner", "0",
                    "confirm_broadcast", "true",
                    "title", "All Claimed Batch",
                    "message", "Already claimed by all recipients",
                    "gold", "100"));
        ok(sendRes.statusCode() == 200, "all-claimed send_mail 200");
        String batchId = extractJsonString(sendRes.body(), "batchId");
        long milestone = -Long.parseLong(batchId.substring("mail_batch_".length()));

        try (var conn = db.open()) {
          AdminSupport.update(
              conn, "UPDATE track2_mail SET claimed=1, deleted=1 WHERE milestone=?", milestone);
        }

        HttpResponse<String> recallRes =
            post(
                client,
                base + "/api/gm",
                auth.cookie(),
                auth.csrf(),
                form("action", "recall_mail", "batch_id", batchId));
        ok(
            recallRes.statusCode() == 400 && recallRes.body().contains("invalid_request"),
            "all-claimed batch recall returns 400 got=" + recallRes.statusCode());

        try (var conn = db.open()) {
          long stamped =
              AdminSupport.scalar(
                  conn,
                  "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE batch_milestone=? AND recalled_at IS NOT NULL",
                  milestone);
          ok(stamped == 0, "all-claimed batch must not stamp any recalled_at");
        }
      }
    }
  }

  private record AuthSession(String cookie, String csrf) {}

  private static AuthSession loginAdmin(HttpClient client, String base) throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", "admin", "password", ADMIN_PASS));
    ok(res.statusCode() == 200, "admin login 200 got=" + res.statusCode());
    String cookie = extractCookie(res);
    String csrf = extractJsonString(res.body(), "csrf");
    ok(cookie != null && csrf != null && csrf.length() >= 16, "valid session cookie and csrf");
    return new AuthSession(cookie, csrf);
  }

  private static void seedCharacters(Database db, long... ids) throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(1,'acc1',500)");
      for (int i = 0; i < ids.length; i++) {
        long id = ids[i];
        AdminSupport.update(
            conn,
            "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
                + "VALUES(?,1,?,?,50,1,1000,1000)",
            id,
            i,
            "Hero" + id);
      }
    }
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, String cookie, String csrf, String body) throws Exception {
    HttpRequest.Builder req =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (cookie != null) {
      req.header("Cookie", cookie);
    }
    if (csrf != null) {
      req.header("X-P9-CSRF", csrf);
    }
    return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String form(String... kv) {
    StringBuilder sb = new StringBuilder();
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

  private static String extractCookie(HttpResponse<?> res) {
    String sc = res.headers().firstValue("Set-Cookie").orElse("");
    if (sc.isEmpty()) {
      return null;
    }
    int sep = sc.indexOf(';');
    return sep > 0 ? sc.substring(0, sep) : sc;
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

  private static long extractJsonLong(String json, String key) {
    String pat = "\"" + key + "\":";
    int idx = json.indexOf(pat);
    if (idx < 0) {
      throw new AssertionError("Missing key " + key + " in " + json);
    }
    int start = idx + pat.length();
    int end = start;
    while (end < json.length()
        && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) {
      end++;
    }
    return Long.parseLong(json.substring(start, end));
  }

  private static void ok(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
