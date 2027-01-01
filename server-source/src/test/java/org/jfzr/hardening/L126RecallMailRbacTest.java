// 【模块职责】回归验证 recallMail 与 recallMailBatch 的签发者 RBAC 权限隔离与防抵赖拒绝审计。
// 【上游入口与下游输出】通过 AdminControlPlane HTTP /api/gm 与隔离 SQLite 库驱动单封和批次撤信，核对 403/200 状态码、数据库行状态与 p9_admin_audit_log。
// 【线程模型与不变量】每个场景使用独立临时目录并在退出时清理，不修改任何共享库或游戏资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 build.py，再编译并运行 org.jfzr.hardening.L126RecallMailRbacTest。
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126RecallMailRbacTest {
  private static final String ADMIN_PASS = "Adm1n-Strong#2026!RecallRbac";
  private static final String OPERATOR_PASS = "Oper8r-Strong#2026!RecallRbac";
  private static int assertions;

  private record SessionToken(String cookie, String csrf) {}

  private L126RecallMailRbacTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-recall-mail-rbac-");
    try {
      verifyHttpRecallRbacMatrix(dir.resolve("rbac-matrix.db"));
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126RecallMailRbacTest PASS assertions=" + assertions);
  }

  private static void verifyHttpRecallRbacMatrix(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacters(db);
      Map<String, char[]> secrets = new LinkedHashMap<>();
      secrets.put("admin", ADMIN_PASS.toCharArray());
      secrets.put("operator", OPERATOR_PASS.toCharArray());
      try (AdminControlPlane plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        String base = "http://127.0.0.1:" + plane.port();
        HttpClient client = HttpClient.newHttpClient();
        SessionToken admin = login(client, base, "admin", ADMIN_PASS);
        SessionToken operator = login(client, base, "operator", OPERATOR_PASS);

        verifyOperatorDeniedOnSuperAdminSingleMail(client, base, admin, operator, db);
        verifyOperatorDeniedOnSuperAdminBatch(client, base, admin, operator, db);
        verifyOperatorDeniedOnSystemAndBlankIssuers(client, base, operator, db);
        verifyOperatorDeniedOnMixedIssuerBatch(client, base, operator, db);
        verifyOperatorCanRecallOwnSingleAndBatch(client, base, operator, db);
        verifySuperAdminCanRecallAnyMail(client, base, admin, operator, db);
      }
    }
  }

  private static void verifyOperatorDeniedOnSuperAdminSingleMail(
      HttpClient client, String base, SessionToken admin, SessionToken operator, Database db)
      throws Exception {
    HttpResponse<String> sent =
        gmPost(client, base, admin, form("action", "send_mail", "owner", "101", "gold", "500"));
    check(sent.statusCode() == 200, "SUPER_ADMIN send_mail single must succeed: " + sent.body());
    long mailId = extractFirstMailId(sent.body());

    HttpResponse<String> denied =
        gmPost(client, base, operator, form("action", "recall_mail", "mail_id", String.valueOf(mailId)));
    check(
        denied.statusCode() == 403,
        "GM_OPERATOR recall SUPER_ADMIN single mail must return 403, got=" + denied.statusCode());
    assertMailUntouched(db, mailId);
    assertDeniedAuditPresent(db, "mail:" + mailId, "admin");
  }

  private static void verifyOperatorDeniedOnSuperAdminBatch(
      HttpClient client, String base, SessionToken admin, SessionToken operator, Database db)
      throws Exception {
    HttpResponse<String> sent =
        gmPost(
            client,
            base,
            admin,
            form("action", "send_mail", "owner", "0", "confirm_broadcast", "true", "gold", "300"));
    check(sent.statusCode() == 200, "SUPER_ADMIN broadcast must succeed: " + sent.body());
    String batchId = extractJsonString(sent.body(), "batchId");
    long milestone = batchMilestone(batchId);

    HttpResponse<String> denied =
        gmPost(client, base, operator, form("action", "recall_mail", "batch_id", batchId));
    check(
        denied.statusCode() == 403,
        "GM_OPERATOR recall SUPER_ADMIN batch must return 403, got=" + denied.statusCode());
    assertBatchUntouched(db, milestone, 2L);
    assertDeniedAuditPresent(db, "batch:" + batchId, "admin");
  }

  private static void verifyOperatorDeniedOnSystemAndBlankIssuers(
      HttpClient client, String base, SessionToken operator, Database db) throws Exception {
    long sysMailId = seedSyntheticDispatch(db, 101L, -900001L, "system");
    HttpResponse<String> sysDenied =
        gmPost(client, base, operator, form("action", "recall_mail", "mail_id", String.valueOf(sysMailId)));
    check(
        sysDenied.statusCode() == 403,
        "GM_OPERATOR recall system-issued mail must return 403, got=" + sysDenied.statusCode());
    assertMailUntouched(db, sysMailId);
    assertDeniedAuditPresent(db, "mail:" + sysMailId, "system");

    long blankMailId = seedSyntheticDispatch(db, 102L, -900002L, "");
    HttpResponse<String> blankDenied =
        gmPost(
            client,
            base,
            operator,
            form("action", "recall_mail", "mail_id", String.valueOf(blankMailId)));
    check(
        blankDenied.statusCode() == 403,
        "GM_OPERATOR recall blank-issuer mail must return 403, got=" + blankDenied.statusCode());
    assertMailUntouched(db, blankMailId);
    assertDeniedAuditPresent(db, "mail:" + blankMailId, "unknown");

    HttpResponse<String> blankBatchDenied =
        gmPost(client, base, operator, form("action", "recall_mail", "batch_id", "mail_batch_900002"));
    check(
        blankBatchDenied.statusCode() == 403,
        "GM_OPERATOR recall blank-issuer batch must return 403, got=" + blankBatchDenied.statusCode());
    assertBatchUntouched(db, -900002L, 1L);
    assertDeniedAuditPresent(db, "batch:mail_batch_900002", "unknown");
  }

  private static void verifyOperatorDeniedOnMixedIssuerBatch(
      HttpClient client, String base, SessionToken operator, Database db) throws Exception {
    seedSyntheticDispatch(db, 101L, -900003L, "operator");
    seedSyntheticDispatch(db, 102L, -900003L, "admin");

    HttpResponse<String> denied =
        gmPost(client, base, operator, form("action", "recall_mail", "batch_id", "mail_batch_900003"));
    check(
        denied.statusCode() == 403,
        "GM_OPERATOR recall mixed-issuer batch must return 403, got=" + denied.statusCode());
    assertBatchUntouched(db, -900003L, 2L);
    assertDeniedAuditPresent(db, "batch:mail_batch_900003", "admin");
  }

  private static void verifyOperatorCanRecallOwnSingleAndBatch(
      HttpClient client, String base, SessionToken operator, Database db) throws Exception {
    HttpResponse<String> singleSent =
        gmPost(client, base, operator, form("action", "send_mail", "owner", "101", "gold", "200"));
    check(singleSent.statusCode() == 200, "GM_OPERATOR single send must succeed");
    long mailId = extractFirstMailId(singleSent.body());

    HttpResponse<String> singleRecall =
        gmPost(client, base, operator, form("action", "recall_mail", "mail_id", String.valueOf(mailId)));
    check(
        singleRecall.statusCode() == 200 && singleRecall.body().contains("\"ok\":true"),
        "GM_OPERATOR recall own single mail must succeed, body=" + singleRecall.body());
    assertMailRecalled(db, mailId);

    HttpResponse<String> batchSent =
        gmPost(
            client,
            base,
            operator,
            form("action", "send_mail", "owner", "0", "confirm_broadcast", "true", "gold", "150"));
    check(batchSent.statusCode() == 200, "GM_OPERATOR broadcast must succeed");
    String batchId = extractJsonString(batchSent.body(), "batchId");

    HttpResponse<String> batchRecall =
        gmPost(client, base, operator, form("action", "recall_mail", "batch_id", batchId));
    check(
        batchRecall.statusCode() == 200 && batchRecall.body().contains("\"recalledCount\":2"),
        "GM_OPERATOR recall own batch must succeed, body=" + batchRecall.body());
    assertBatchRecalled(db, batchMilestone(batchId), 2L);
  }

  private static void verifySuperAdminCanRecallAnyMail(
      HttpClient client, String base, SessionToken admin, SessionToken operator, Database db)
      throws Exception {
    HttpResponse<String> opSingle =
        gmPost(client, base, operator, form("action", "send_mail", "owner", "101", "gold", "100"));
    check(opSingle.statusCode() == 200, "GM_OPERATOR send single for admin recall must succeed");
    long opMailId = extractFirstMailId(opSingle.body());

    HttpResponse<String> adminRecallOpSingle =
        gmPost(client, base, admin, form("action", "recall_mail", "mail_id", String.valueOf(opMailId)));
    check(
        adminRecallOpSingle.statusCode() == 200,
        "SUPER_ADMIN recall GM_OPERATOR single mail must succeed, got="
            + adminRecallOpSingle.statusCode());
    assertMailRecalled(db, opMailId);

    HttpResponse<String> opBatch =
        gmPost(
            client,
            base,
            operator,
            form("action", "send_mail", "owner", "0", "confirm_broadcast", "true", "gold", "100"));
    check(opBatch.statusCode() == 200, "GM_OPERATOR send batch for admin recall must succeed");
    String opBatchId = extractJsonString(opBatch.body(), "batchId");

    HttpResponse<String> adminRecallOpBatch =
        gmPost(client, base, admin, form("action", "recall_mail", "batch_id", opBatchId));
    check(
        adminRecallOpBatch.statusCode() == 200 && adminRecallOpBatch.body().contains("\"recalledCount\":2"),
        "SUPER_ADMIN recall GM_OPERATOR batch must succeed, body=" + adminRecallOpBatch.body());
    assertBatchRecalled(db, batchMilestone(opBatchId), 2L);
  }

  private static long seedSyntheticDispatch(
      Database db, long owner, long milestone, String actor) throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(
          conn,
          "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) "
              + "VALUES(?,?,?,?,?,?,?,?)",
          owner,
          milestone,
          "SyntheticMail",
          "SyntheticBody",
          1_700_000_000L,
          100L,
          "",
          0L);
      long mailId = AdminSupport.scalar(conn, "SELECT last_insert_rowid()");
      AdminSupport.update(
          conn,
          "INSERT INTO p9_gm_mail_dispatches(mail_id,owner,actor,batch_milestone,sent_at) "
              + "VALUES(?,?,?,?,?)",
          mailId,
          owner,
          actor,
          milestone,
          1_700_000_000L);
      return mailId;
    }
  }

  private static void assertMailUntouched(Database db, long mailId) throws Exception {
    try (var conn = db.open()) {
      long deleted = AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", mailId);
      long recalled =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NOT NULL",
              mailId);
      check(deleted == 0L, "denied mail must remain deleted=0, mailId=" + mailId);
      check(recalled == 0L, "denied mail dispatch must keep recalled_at IS NULL, mailId=" + mailId);
    }
  }

  private static void assertMailRecalled(Database db, long mailId) throws Exception {
    try (var conn = db.open()) {
      long deleted = AdminSupport.scalar(conn, "SELECT deleted FROM track2_mail WHERE id=?", mailId);
      long recalled =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_gm_mail_dispatches WHERE mail_id=? AND recalled_at IS NOT NULL",
              mailId);
      check(deleted == 1L, "recalled mail must have deleted=1, mailId=" + mailId);
      check(recalled == 1L, "recalled mail dispatch must have recalled_at set, mailId=" + mailId);
    }
  }

  private static void assertBatchUntouched(Database db, long milestone, long expectedActive)
      throws Exception {
    try (var conn = db.open()) {
      long activeMails =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM track2_mail WHERE milestone=? AND deleted=0", milestone);
      long recalledDispatches =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_gm_mail_dispatches "
                  + "WHERE batch_milestone=? AND recalled_at IS NOT NULL",
              milestone);
      check(activeMails == expectedActive, "denied batch mails must stay deleted=0");
      check(recalledDispatches == 0L, "denied batch dispatches must keep recalled_at IS NULL");
    }
  }

  private static void assertBatchRecalled(Database db, long milestone, long expectedRecalled)
      throws Exception {
    try (var conn = db.open()) {
      long deletedMails =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM track2_mail WHERE milestone=? AND deleted=1", milestone);
      long recalledDispatches =
          AdminSupport.scalar(
              conn,
              "SELECT COUNT(*) FROM p9_gm_mail_dispatches "
                  + "WHERE batch_milestone=? AND recalled_at IS NOT NULL",
              milestone);
      check(deletedMails == expectedRecalled, "recalled batch mails must have deleted=1");
      check(recalledDispatches == expectedRecalled, "recalled batch dispatches must set recalled_at");
    }
  }

  private static void assertDeniedAuditPresent(Database db, String target, String expectedIssuer)
      throws Exception {
    try (var conn = db.open()) {
      var rows =
          AdminSupport.rows(
              conn,
              "SELECT actor, role, after_json FROM p9_admin_audit_log "
                  + "WHERE action='recall_mail_denied' AND target=? ORDER BY id DESC LIMIT 1",
              target);
      check(!rows.isEmpty(), "recall_mail_denied audit must be written for target=" + target);
      String afterJson = String.valueOf(rows.getFirst().get("after_json"));
      check(
          afterJson.contains("\"reason\":\"protected_mail_issuer\""),
          "denied audit must contain reason=protected_mail_issuer, got=" + afterJson);
      check(
          afterJson.contains("\"issuer\":\"" + expectedIssuer + "\""),
          "denied audit must contain issuer=" + expectedIssuer + ", got=" + afterJson);
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(1,'p1',0)");
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(2,'p2',0)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(101,1,0,'Hero101',30,1,0,1000)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(102,2,0,'Hero102',25,2,0,1000)");
    }
  }

  private static SessionToken login(HttpClient client, String base, String user, String pass)
      throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", user, "password", pass));
    check(res.statusCode() == 200, "login failed for " + user + ": " + res.statusCode());
    String cookie = extractCookie(res);
    String csrf = extractJsonString(res.body(), "csrf");
    check(cookie != null && csrf != null, "login must return cookie and csrf for " + user);
    return new SessionToken(cookie, csrf);
  }

  private static HttpResponse<String> gmPost(
      HttpClient client, String base, SessionToken token, String body) throws Exception {
    return post(client, base + "/api/gm", token.cookie(), token.csrf(), body);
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
      sb.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8));
      sb.append('=');
      sb.append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
    }
    return sb.toString();
  }

  private static String extractCookie(HttpResponse<String> res) {
    for (String header : res.headers().allValues("Set-Cookie")) {
      int semi = header.indexOf(';');
      return semi > 0 ? header.substring(0, semi) : header;
    }
    return null;
  }

  private static String extractJsonString(String json, String key) {
    Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\":\"([^\"]+)\"").matcher(json);
    check(m.find(), "missing JSON string key " + key + " in " + json);
    return m.group(1);
  }

  private static long extractFirstMailId(String json) {
    Matcher m = Pattern.compile("\"mailIds\":\\[(\\d+)").matcher(json);
    check(m.find(), "missing mailIds in " + json);
    return Long.parseLong(m.group(1));
  }

  private static long batchMilestone(String batchId) {
    return -Long.parseLong(batchId.substring("mail_batch_".length()));
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
