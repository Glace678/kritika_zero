// 【模块职责】回归验证 recentAudit 数据库层 rollback_token 脱敏及无参重载 Fail-Closed 语义。
// 【上游入口与下游输出】通过 AdminControlPlane 写入 edit_character/rates/denied 审计记录，核对 LiveGmOperator、GmDataOperations 与 HTTP 视图返回。
// 【线程模型与不变量】使用独立临时 SQLite 库运行并在退出时清理，不触碰工作区或线上数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 GmDataOperations/LiveGmOperator/ConsoleData 审计读取逻辑后重新构建并运行本测试。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126RecentAuditRedactionTest {
  private static int assertions;

  private L126RecentAuditRedactionTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-recent-audit-redaction-");
    Path dbFile = dir.resolve("recent-audit.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacter(db);
      Map<String, char[]> secrets =
          Map.of(
              "admin", "Adm1n-Strong#2026!AuditRed".toCharArray(),
              "operator", "Oper-Strong#2026!AuditRed".toCharArray(),
              "viewer", "View-Strong#2026!AuditRed".toCharArray());
      try (AdminControlPlane plane = new AdminControlPlane(db, new SessionManager(), 0, secrets, true)) {
        runAuditRedactionChecks(plane, db);
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126RecentAuditRedactionTest PASS assertions=" + assertions);
  }

  private static void runAuditRedactionChecks(AdminControlPlane plane, Database db)
      throws Exception {
    String base = "http://127.0.0.1:" + plane.port();
    HttpClient client = HttpClient.newHttpClient();
    SessionAuth admin = login(client, base, "admin", "Adm1n-Strong#2026!AuditRed");
    SessionAuth operator = login(client, base, "operator", "Oper-Strong#2026!AuditRed");

    String charToken = executeEditCharacter(client, base, admin);
    String rateToken = executeRatesUpdate(client, base, admin);
    triggerDeniedAudit(client, base, operator);

    LiveGmOperator gm = LiveGmOperator.activeInstance();
    check(gm != null, "LiveGmOperator.activeInstance() 不应为空");
    verifyLiveGmOperatorRoles(gm, charToken, rateToken);
    verifyGmDataOperationsDirect(gm, charToken, rateToken);
    verifyHttpAuditView(client, base, admin, operator, charToken, rateToken);
    try (var conn = db.open()) {
      check(LiveGmOperator.verifyAuditChain(conn), "审计哈希链应保持完整");
    }
    verifyDeniedQueryBranchRedactsToken(db, gm);
  }

  @SuppressWarnings("unchecked")
  private static void verifyDeniedQueryBranchRedactsToken(Database db, LiveGmOperator gm)
      throws Exception {
    String sentinel = "rb_denied_sentinel_token";
    try (var conn = db.open()) {
      int inserted =
          AdminSupport.update(
              conn,
              "INSERT INTO p9_admin_audit_log(at,actor,role,action,target,before_json,after_json,"
                  + "rollback_token,previous,digest) VALUES(?,?,?,?,?,?,?,?,?,?)",
              "2026-12-31T00:00:00Z",
              "operator",
              "GM_OPERATOR",
              "synthetic_denied",
              "char:101",
              "{}",
              "{}",
              sentinel,
              "prev",
              "dig");
      check(inserted == 1, "应成功插入合成 *_denied 审计记录用于验证 deniedOps 分支脱敏");
    }
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Method recentByRole = LiveGmOperator.class.getMethod("recentAudit", roleClass);
    Object superAdmin = Enum.valueOf(roleClass.asSubclass(Enum.class), "SUPER_ADMIN");
    List<Map<String, Object>> superRows =
        (List<Map<String, Object>>) recentByRole.invoke(gm, superAdmin);
    boolean superSawSentinel =
        superRows.stream()
            .anyMatch(
                r ->
                    String.valueOf(r.get("event")).endsWith("_denied")
                        && sentinel.equals(r.get("rollback_token")));
    check(superSawSentinel, "SUPER_ADMIN 应能读取 deniedOps 分支的 rollback_token");

    List<Map<String, Object>> redactedRows = gm.recentAudit();
    boolean sawDenied = false;
    for (Map<String, Object> row : redactedRows) {
      if (String.valueOf(row.get("event")).endsWith("_denied")) {
        sawDenied = true;
        check("".equals(row.get("rollback_token")), "deniedOps 分支在脱敏模式下必须返回空字符串");
      }
    }
    check(sawDenied, "脱敏查询结果应包含 *_denied 记录");
  }

  private static void seedCharacter(Database db) throws Exception {
    try (var conn = db.open()) {
      AdminSupport.update(conn, "INSERT INTO account(id,login,cash_point) VALUES(1,'p1',100)");
      AdminSupport.update(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,exp,gold) "
              + "VALUES(101,1,0,'Hero101',30,1,0,1000)");
    }
  }

  private static String executeEditCharacter(HttpClient client, String base, SessionAuth admin)
      throws Exception {
    HttpResponse<String> res =
        post(
            client,
            base + "/api/gm",
            admin.cookie(),
            admin.csrf(),
            form("action", "edit_character", "id", "101", "gold", "2500"));
    check(res.statusCode() == 200, "edit_character 应返回 200: " + res.body());
    String token = extractJsonString(res.body(), "rollbackToken");
    check(token != null && !token.isEmpty(), "edit_character 应返回非空 rollbackToken");
    return token;
  }

  private static String executeRatesUpdate(HttpClient client, String base, SessionAuth admin)
      throws Exception {
    HttpResponse<String> res =
        post(
            client,
            base + "/api/gm",
            admin.cookie(),
            admin.csrf(),
            form("action", "rates", "key", "experience", "value", "1.5"));
    check(res.statusCode() == 200, "rates 应返回 200: " + res.body());
    String token = extractJsonString(res.body(), "rollbackToken");
    check(token != null && token.startsWith("rb_rate_"), "rates 应返回 rb_rate_ 前缀令牌");
    return token;
  }

  private static void triggerDeniedAudit(HttpClient client, String base, SessionAuth operator)
      throws Exception {
    HttpResponse<String> res =
        post(
            client,
            base + "/api/gm",
            operator.cookie(),
            operator.csrf(),
            form("action", "edit_character", "id", "101", "gold", "3000"));
    check(res.statusCode() == 403, "GM_OPERATOR 调用 edit_character 应被拒绝 403");
  }

  @SuppressWarnings("unchecked")
  private static void verifyLiveGmOperatorRoles(
      LiveGmOperator gm, String charToken, String rateToken) throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Method recentByRole = LiveGmOperator.class.getMethod("recentAudit", roleClass);
    Object superAdmin = Enum.valueOf(roleClass.asSubclass(Enum.class), "SUPER_ADMIN");
    Object gmOperator = Enum.valueOf(roleClass.asSubclass(Enum.class), "GM_OPERATOR");
    Object viewer = Enum.valueOf(roleClass.asSubclass(Enum.class), "VIEWER");

    List<Map<String, Object>> superRows =
        (List<Map<String, Object>>) recentByRole.invoke(gm, superAdmin);
    assertContainsFullTokens(superRows, charToken, rateToken, "recentAudit(SUPER_ADMIN)");

    List<Map<String, Object>> opRows =
        (List<Map<String, Object>>) recentByRole.invoke(gm, gmOperator);
    assertAllTokensRedacted(opRows, charToken, rateToken, "recentAudit(GM_OPERATOR)");

    List<Map<String, Object>> viewerRows =
        (List<Map<String, Object>>) recentByRole.invoke(gm, viewer);
    assertAllTokensRedacted(viewerRows, charToken, rateToken, "recentAudit(VIEWER)");

    List<Map<String, Object>> nullRoleRows =
        (List<Map<String, Object>>) recentByRole.invoke(gm, new Object[] {null});
    assertAllTokensRedacted(nullRoleRows, charToken, rateToken, "recentAudit(null)");

    List<Map<String, Object>> defaultRows = gm.recentAudit();
    assertAllTokensRedacted(defaultRows, charToken, rateToken, "recentAudit() 无参重载");
  }

  @SuppressWarnings("unchecked")
  private static void verifyGmDataOperationsDirect(
      LiveGmOperator gm, String charToken, String rateToken) throws Exception {
    Field recordsField = LiveGmOperator.class.getDeclaredField("records");
    recordsField.setAccessible(true);
    Object records = recordsField.get(gm);
    Method byFlag = records.getClass().getDeclaredMethod("recentAudit", boolean.class);
    byFlag.setAccessible(true);
    Method noArg = records.getClass().getDeclaredMethod("recentAudit");
    noArg.setAccessible(true);

    List<Map<String, Object>> fullRows = (List<Map<String, Object>>) byFlag.invoke(records, true);
    assertContainsFullTokens(fullRows, charToken, rateToken, "GmDataOperations.recentAudit(true)");

    List<Map<String, Object>> redactedRows =
        (List<Map<String, Object>>) byFlag.invoke(records, false);
    assertAllTokensRedacted(
        redactedRows, charToken, rateToken, "GmDataOperations.recentAudit(false)");

    List<Map<String, Object>> defaultRows = (List<Map<String, Object>>) noArg.invoke(records);
    assertAllTokensRedacted(defaultRows, charToken, rateToken, "GmDataOperations.recentAudit()");
  }

  private static void verifyHttpAuditView(
      HttpClient client,
      String base,
      SessionAuth admin,
      SessionAuth operator,
      String charToken,
      String rateToken)
      throws Exception {
    HttpResponse<String> adminAudit = get(client, base + "/api/view?view=audit", admin.cookie());
    check(adminAudit.statusCode() == 200, "SUPER_ADMIN /api/view?view=audit 应返回 200");
    check(
        adminAudit.body().contains("\"rollback_token\":\"" + charToken + "\"")
            && adminAudit.body().contains("\"rollback_token\":\"" + rateToken + "\""),
        "SUPER_ADMIN HTTP 审计视图应保留完整 rollback_token");

    HttpResponse<String> opAudit = get(client, base + "/api/view?view=audit", operator.cookie());
    check(opAudit.statusCode() == 200, "GM_OPERATOR /api/view?view=audit 应返回 200");
    check(
        !opAudit.body().contains(charToken) && !opAudit.body().contains(rateToken),
        "GM_OPERATOR HTTP 审计视图不得泄露任何 rollback_token");
    check(
        opAudit.body().contains("\"rollback_token\":\"\""),
        "GM_OPERATOR HTTP 审计视图应返回空字符串 rollback_token");
  }

  private static void assertContainsFullTokens(
      List<Map<String, Object>> rows, String charToken, String rateToken, String label) {
    boolean foundChar = false;
    boolean foundRate = false;
    for (Map<String, Object> row : rows) {
      Object event = row.get("event");
      Object token = row.get("rollback_token");
      if ("edit_character".equals(event) && charToken.equals(token)) {
        foundChar = true;
      }
      if ("rates".equals(event) && rateToken.equals(token)) {
        foundRate = true;
      }
    }
    check(foundChar, label + " 应返回 edit_character 完整 rollback_token");
    check(foundRate, label + " 应返回 rates 完整 rollback_token");
  }

  private static void assertAllTokensRedacted(
      List<Map<String, Object>> rows, String charToken, String rateToken, String label) {
    boolean sawChar = false;
    boolean sawRate = false;
    for (Map<String, Object> row : rows) {
      Object event = row.get("event");
      Object token = row.get("rollback_token");
      check("".equals(token), label + " 所有记录 rollback_token 必须为空字符串，实际=" + token);
      check(!charToken.equals(token) && !rateToken.equals(token), label + " 不得泄露令牌");
      if ("edit_character".equals(event)) {
        sawChar = true;
      }
      if ("rates".equals(event)) {
        sawRate = true;
      }
    }
    check(sawChar && sawRate, label + " 应仍包含 edit_character 与 rates 审计记录");
  }

  private record SessionAuth(String cookie, String csrf) {}

  private static SessionAuth login(HttpClient client, String base, String user, String password)
      throws Exception {
    HttpResponse<String> res =
        post(client, base + "/api/login", null, null, form("user", user, "password", password));
    check(res.statusCode() == 200, "登录应返回 200: " + user);
    String cookie = extractCookie(res);
    String csrf = extractJsonString(res.body(), "csrf");
    check(cookie != null && !cookie.isEmpty() && csrf != null && !csrf.isEmpty(), "会话凭据有效");
    return new SessionAuth(cookie, csrf);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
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
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    }
  }
}
