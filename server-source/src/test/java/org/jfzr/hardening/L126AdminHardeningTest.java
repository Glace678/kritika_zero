// 【模块职责】红队验证 GM send_mail 显式 owner 必填校验，防止缺省 owner 静默触发全服广播。
// 【上游入口与下游输出】直接调用 GmMailOperations.sendMail 与 AdminControlPlane HTTP /api/gm，核对异常、状态码与 track2_mail 写入行数。
// 【线程模型与不变量】每个用例运行在独立临时 SQLite 库中，退出时清理临时目录，不污染工作区。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再编译并执行 org.jfzr.hardening.L126AdminHardeningTest。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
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
import java.util.Map;
import org.jfzr.admin.AdminControlPlane;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHardeningTest {
  private static int assertions;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-hardening-");
    Path dbFile = dir.resolve("hardening.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCharacters(db);
      Map<String, char[]> secrets =
          Map.of("admin", "Adm1n-Strong#2026!Hardening".toCharArray());
      SessionManager sessions = new SessionManager();
      try (AdminControlPlane plane = new AdminControlPlane(db, sessions, 0, secrets, true)) {
        verifyDirectSendMailRejectsInvalidOwner(plane, db);
        verifyHttpSendMailContract(plane, db);
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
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

  private static void verifyDirectSendMailRejectsInvalidOwner(
      AdminControlPlane plane, Database db) throws Exception {
    Object mailOps = extractMailOps(plane);
    Object adminLogin = createSuperAdminLogin();
    Method sendMail =
        mailOps.getClass().getDeclaredMethod("sendMail", adminLogin.getClass(), Map.class);
    sendMail.setAccessible(true);

    assertDirectOwnerRejected(sendMail, mailOps, adminLogin, db, "missing_owner",
        Map.of("gold", "100", "title", "缺失owner测试"));
    assertDirectOwnerRejected(sendMail, mailOps, adminLogin, db, "empty_owner",
        Map.of("owner", "", "gold", "100", "title", "空字符串owner测试"));
    assertDirectOwnerRejected(sendMail, mailOps, adminLogin, db, "blank_owner",
        Map.of("owner", "   ", "gold", "100", "title", "纯空白owner测试"));
    assertDirectOwnerRejected(sendMail, mailOps, adminLogin, db, "misspelled_character_id",
        Map.of("character_id", "101", "gold", "100", "title", "误传character_id测试"));
  }

  private static void assertDirectOwnerRejected(
      Method sendMail,
      Object mailOps,
      Object adminLogin,
      Database db,
      String caseName,
      Map<String, String> args)
      throws Exception {
    boolean threwExpected = false;
    try {
      sendMail.invoke(mailOps, adminLogin, args);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      threwExpected =
          cause instanceof IllegalArgumentException
              && "missing:owner".equals(cause.getMessage());
    }
    check(threwExpected, caseName + " 必须抛出 IllegalArgumentException(\"missing:owner\")");
    check(mailRowCount(db) == 0L, caseName + " 不得写入 track2_mail");
  }

  private static void verifyHttpSendMailContract(AdminControlPlane plane, Database db)
      throws Exception {
    String base = "http://127.0.0.1:" + plane.port();
    HttpClient client = HttpClient.newHttpClient();
    HttpResponse<String> loginRes =
        post(
            client,
            base + "/api/login",
            null,
            null,
            form("user", "admin", "password", "Adm1n-Strong#2026!Hardening"));
    check(loginRes.statusCode() == 200, "管理员登录应返回 200");
    String cookie = extractCookie(loginRes);
    String csrf = extractJsonString(loginRes.body(), "csrf");
    check(cookie != null && !cookie.isEmpty() && csrf != null, "登录应返回有效会话 Cookie 与 CSRF");

    assertHttpRejected400(client, base, cookie, csrf, db, "http_missing_owner",
        form("action", "send_mail", "gold", "100"));
    assertHttpRejected400(client, base, cookie, csrf, db, "http_empty_owner",
        form("action", "send_mail", "owner", "", "gold", "100"));
    assertHttpRejected400(client, base, cookie, csrf, db, "http_blank_owner",
        form("action", "send_mail", "owner", "   ", "gold", "100"));
    assertHttpRejected400(client, base, cookie, csrf, db, "http_misspelled_character_id",
        form("action", "send_mail", "character_id", "101", "gold", "100"));

    HttpResponse<String> singleRes =
        post(
            client,
            base + "/api/gm",
            cookie,
            csrf,
            form("action", "send_mail", "owner", "101", "gold", "100", "title", "单角色补发"));
    check(
        singleRes.statusCode() == 200 && singleRes.body().contains("\"sentCount\":1"),
        "显式 owner=101 应返回 200 且 sentCount=1, body=" + singleRes.body());
    check(mailRowCount(db) == 1L, "显式 owner=101 后 track2_mail 行数应为 1");

    HttpResponse<String> unconfirmedBroadcastRes =
        post(
            client,
            base + "/api/gm",
            cookie,
            csrf,
            form("action", "send_mail", "owner", "0", "gold", "50", "title", "未确认全服补偿"));
    check(
        unconfirmedBroadcastRes.statusCode() == 400,
        "owner=0 缺少 confirm_broadcast 应返回 HTTP 400, got="
            + unconfirmedBroadcastRes.statusCode()
            + " body="
            + unconfirmedBroadcastRes.body());
    check(mailRowCount(db) == 1L, "owner=0 未确认被拒后 track2_mail 行数仍应为 1");

    HttpResponse<String> broadcastRes =
        post(
            client,
            base + "/api/gm",
            cookie,
            csrf,
            form(
                "action",
                "send_mail",
                "owner",
                "0",
                "confirm_broadcast",
                "true",
                "gold",
                "50",
                "title",
                "显式全服补偿"));
    check(
        broadcastRes.statusCode() == 200 && broadcastRes.body().contains("\"sentCount\":2"),
        "显式 owner=0 且 confirm_broadcast=true 应返回 200 且 sentCount=2, body="
            + broadcastRes.body());
    check(mailRowCount(db) == 3L, "显式 owner=0 广播后 track2_mail 行数应为 3");
  }

  private static void assertHttpRejected400(
      HttpClient client,
      String base,
      String cookie,
      String csrf,
      Database db,
      String caseName,
      String body)
      throws Exception {
    HttpResponse<String> res = post(client, base + "/api/gm", cookie, csrf, body);
    check(
        res.statusCode() == 400,
        caseName + " 应返回 HTTP 400, got=" + res.statusCode() + " body=" + res.body());
    check(mailRowCount(db) == 0L, caseName + " 拒绝后 track2_mail 行数必须为 0");
  }

  private static Object extractMailOps(AdminControlPlane plane) throws Exception {
    Field gmField = AdminControlPlane.class.getDeclaredField("gm");
    gmField.setAccessible(true);
    Object gm = gmField.get(plane);
    Field mailField = gm.getClass().getDeclaredField("mail");
    mailField.setAccessible(true);
    return mailField.get(gm);
  }

  private static Object createSuperAdminLogin() throws Exception {
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Object superAdmin = findEnumConstant(roleClass, "SUPER_ADMIN");
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Constructor<?> ctor =
        loginClass.getDeclaredConstructor(
            String.class, roleClass, String.class, long.class, String.class);
    ctor.setAccessible(true);
    return ctor.newInstance("admin", superAdmin, "csrf-token-test-1234", 9_999_999_999L, "127.0.0.1");
  }

  private static Object findEnumConstant(Class<?> enumClass, String name) {
    Object[] constants = enumClass.getEnumConstants();
    for (Object constant : constants) {
      if (name.equals(((Enum<?>) constant).name())) {
        return constant;
      }
    }
    throw new IllegalStateException("Missing enum constant: " + name);
  }

  private static long mailRowCount(Database db) throws Exception {
    try (var conn = db.open()) {
      long exists =
          AdminSupport.scalar(
              conn, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='track2_mail'");
      if (exists == 0L) {
        return 0L;
      }
      return AdminSupport.scalar(conn, "SELECT COUNT(*) FROM track2_mail");
    }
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

  private static String extractCookie(HttpResponse<String> response) {
    String sc = response.headers().firstValue("Set-Cookie").orElse("");
    int semi = sc.indexOf(';');
    return semi > 0 ? sc.substring(0, semi) : sc;
  }

  private static String extractJsonString(String json, String key) {
    String pattern = "\"" + key + "\":\"";
    int idx = json.indexOf(pattern);
    if (idx < 0) {
      return null;
    }
    int start = idx + pattern.length();
    int end = json.indexOf('"', start);
    return end < 0 ? null : json.substring(start, end);
  }

  private static void deleteTree(Path root) throws Exception {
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
