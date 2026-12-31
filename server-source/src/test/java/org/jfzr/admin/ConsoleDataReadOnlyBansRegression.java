// 【模块职责】验证 ConsoleData 默认只读模式下 bans 视图按 query.active 透传 activeOnly，与读写模式一致。
// 【上游入口与下游输出】通过临时 SQLite 直接调用 ConsoleData.view 与 AdminControlPlane HTTP API 验证封禁过滤契约。
// 【线程模型与不变量】所有临时文件与本地端口在 try/finally 中关闭清理，不接触线上数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ConsoleData.bansView 或 FairPlayBanStore.list 后运行本回归测试。
package org.jfzr.admin;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.SessionManager;

/** 回归测试：验证只读 ConsoleData(gm==null) 与只读/读写 AdminControlPlane 的 bans active 过滤一致性。 */
public final class ConsoleDataReadOnlyBansRegression {
  private static final String ADMIN_PASS = "Adm1n-RoBan#2026!Ok";
  private static final String OPERATOR_PASS = "Oper-RoBan#2026!Ok";
  private static final String VIEWER_PASS = "View-RoBan#2026!Ok";
  private static final HttpClient CLIENT =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(Duration.ofSeconds(3))
          .build();
  private static int assertions;

  private ConsoleDataReadOnlyBansRegression() {}

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static Map<String, char[]> testSecrets() {
    return Map.of(
        "admin", ADMIN_PASS.toCharArray(),
        "operator", OPERATOR_PASS.toCharArray(),
        "viewer", VIEWER_PASS.toCharArray());
  }

  private static void verifyDirectConsoleData(Database db, SessionManager sessions)
      throws Exception {
    try (var sql = new SqliteWriteBatchEngine(db, 15, 1)) {
      var data = new ConsoleData(db, sessions, sql, null, null);

      check(
          data.view("bans", Map.of("active", "true"), AdminAuth.Role.SUPER_ADMIN).isEmpty(),
          "表不存在时 active=true 应返回空列表");
      check(
          data.view("bans", null, AdminAuth.Role.SUPER_ADMIN).isEmpty(),
          "表不存在时 query=null 应返回空列表且不抛空指针");

      long activeId;
      long unbannedId;
      try (var connection = db.open()) {
        activeId = FairPlayBanStore.ban(connection, "ACCOUNT", "active_user", 3600, "r1", "admin");
        unbannedId =
            FairPlayBanStore.ban(connection, "ACCOUNT", "lifted_user", 3600, "r2", "admin");
        check(FairPlayBanStore.unban(connection, unbannedId, "admin"), "应成功解封第二条封禁记录");
      }

      List<?> activeLower = data.view("bans", Map.of("active", "true"), AdminAuth.Role.SUPER_ADMIN);
      check(activeLower.size() == 1, "active=true 应仅返回 1 条生效封禁，实际=" + activeLower.size());
      check(
          containsTarget(activeLower, activeId, "active_user"),
          "active=true 返回记录应为生效封禁");

      List<?> activeUpper = data.view("bans", Map.of("active", "TRUE"), AdminAuth.Role.GM_OPERATOR);
      check(activeUpper.size() == 1, "active=TRUE 应忽略大小写仅返回 1 条生效封禁");
      check(
          containsTarget(activeUpper, activeId, "active_user"),
          "active=TRUE 返回记录应为生效封禁");

      List<?> allFalse = data.view("bans", Map.of("active", "false"), AdminAuth.Role.SUPER_ADMIN);
      check(allFalse.size() == 2, "active=false 应返回全量 2 条记录，实际=" + allFalse.size());
      check(
          containsTarget(allFalse, activeId, "active_user")
              && containsTarget(allFalse, unbannedId, "lifted_user"),
          "active=false 应包含生效与已解封两条记录");

      List<?> allDefault = data.view("bans", Map.of(), AdminAuth.Role.SUPER_ADMIN);
      check(allDefault.size() == 2, "未传 active 时应返回全量 2 条记录");

      List<?> allNullQuery = data.view("bans", null, AdminAuth.Role.SUPER_ADMIN);
      check(allNullQuery.size() == 2, "query=null 时应安全返回全量 2 条记录");

      Map<String, String> nullValQuery = new HashMap<>();
      nullValQuery.put("active", null);
      List<?> allNullVal = data.view("bans", nullValQuery, AdminAuth.Role.SUPER_ADMIN);
      check(allNullVal.size() == 2, "active=null 时应安全返回全量 2 条记录");
    }
  }

  private static void verifyHttpParity(Database db, SessionManager sessions, boolean writable)
      throws Exception {
    String mode = writable ? "read-write" : "read-only";
    try (var plane = new AdminControlPlane(db, sessions, 0, testSecrets(), writable)) {
      String base = "http://127.0.0.1:" + plane.port();
      String cookie = loginCookie(base, "admin", ADMIN_PASS);

      var activeLower = get(base + "/api/view?view=bans&active=true", cookie);
      check(activeLower.statusCode() == 200, mode + " active=true 应返回 200");
      check(
          activeLower.body().contains("\"target_value\":\"active_user\""),
          mode + " active=true 应包含生效封禁");
      check(
          !activeLower.body().contains("\"target_value\":\"lifted_user\""),
          mode + " active=true 不应包含已解封记录");

      var activeUpper = get(base + "/api/view?view=bans&active=TRUE", cookie);
      check(activeUpper.statusCode() == 200, mode + " active=TRUE 应返回 200");
      check(
          activeUpper.body().contains("\"target_value\":\"active_user\"")
              && !activeUpper.body().contains("\"target_value\":\"lifted_user\""),
          mode + " active=TRUE 应仅返回生效封禁");

      var allFalse = get(base + "/api/view?view=bans&active=false", cookie);
      check(allFalse.statusCode() == 200, mode + " active=false 应返回 200");
      check(
          allFalse.body().contains("\"target_value\":\"active_user\"")
              && allFalse.body().contains("\"target_value\":\"lifted_user\""),
          mode + " active=false 应包含生效与已解封两条记录");

      var allDefault = get(base + "/api/view?view=bans", cookie);
      check(allDefault.statusCode() == 200, mode + " 默认查询应返回 200");
      check(
          allDefault.body().contains("\"target_value\":\"active_user\"")
              && allDefault.body().contains("\"target_value\":\"lifted_user\""),
          mode + " 默认查询应返回全量 2 条记录");
    }
  }

  private static boolean containsTarget(List<?> rows, long expectedId, String expectedTarget) {
    for (Object item : rows) {
      if (!(item instanceof Map<?, ?> row)) {
        continue;
      }
      Object id = row.get("id");
      Object target = row.get("target_value");
      if (id instanceof Number num
          && num.longValue() == expectedId
          && expectedTarget.equals(target)) {
        return true;
      }
    }
    return false;
  }

  private static String loginCookie(String base, String user, String pass) throws Exception {
    String body =
        "user="
            + URLEncoder.encode(user, StandardCharsets.UTF_8)
            + "&password="
            + URLEncoder.encode(pass, StandardCharsets.UTF_8);
    var req =
        HttpRequest.newBuilder(URI.create(base + "/api/login"))
            .timeout(Duration.ofSeconds(6))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    var res = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
    check(res.statusCode() == 200, "login expected 200 got " + res.statusCode());
    return res.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
  }

  private static HttpResponse<String> get(String url, String cookie) throws Exception {
    var req =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(6))
            .header("Cookie", cookie)
            .GET()
            .build();
    return CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
  }

  private static void deleteTree(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    } catch (Exception ignored) {
      System.err.println("Warning: cleanup failed for " + dir + ": " + ignored.getMessage());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-ro-bans-reg-");
    Path dbFile = dir.resolve("ro-bans.db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      var sessions = new SessionManager();
      verifyDirectConsoleData(db, sessions);
      verifyHttpParity(db, sessions, false);
      verifyHttpParity(db, sessions, true);
      System.out.println("CONSOLE_DATA_READONLY_BANS_REGRESSION_PASS assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }
}
