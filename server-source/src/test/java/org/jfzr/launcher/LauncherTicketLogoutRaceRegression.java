// 【模块职责】验证 LauncherApi /api/ticket 与登出、封禁吊销及并发二次登录间的原子复核不变量。
// 【上游入口与下游输出】独立回归测试入口，使用临时 SQLite 库与本机回环 HTTP 验证票据签发与核销边界。
// 【线程模型与不变量】通过独占事务确定性暂停查库窗口，验证锁内复核拦截已失效会话且不泄漏 tickets/localLaunches。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 LauncherApi 签票或会话吊销逻辑后运行本测试确保全绿。
package org.jfzr.launcher;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;

public final class LauncherTicketLogoutRaceRegression {
  private static final String CONTROL_SECRET =
      "race-regression-control-secret-0123456789abcdef0123456789abcdef";
  private static final Pattern SESSION_PATTERN = Pattern.compile("\"session\":\"([^\"]+)\"");
  private static final Pattern TICKET_PATTERN = Pattern.compile("\"ticket\":\"([^\"]+)\"");
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-launcher-ticket-race-");
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");

    try {
      Path keyFile = workDir.resolve("launcher.key");
      Files.writeString(keyFile, CONTROL_SECRET + "\n", StandardCharsets.UTF_8);
      int port = freePort();
      System.setProperty("jfzr.launcher.key", keyFile.toString());
      System.setProperty("jfzr.launcher.port", Integer.toString(port));
      System.setProperty("jfzr.launcher.enabled", "true");

      Path dbPath = workDir.resolve("race.db");
      try (Database db = new Database(dbPath.toString())) {
        db.applySchema();
        switchToDeleteJournalMode(db);
        try (LauncherApi api = new LauncherApi(db, System::currentTimeMillis)) {
          HttpClient client = HttpClient.newHttpClient();
          String baseUrl = "http://127.0.0.1:" + port;

          verifyTicketVsLogoutRace(client, baseUrl, db, api);
          verifyTicketVsRevokeBanRace(client, baseUrl, db, api);
          verifyTicketVsSecondLoginRace(client, baseUrl, db, api);
          verifyNormalPathAndBoundaries(client, baseUrl, db, api);
        }
      }
      System.out.println(
          "PASS LauncherTicketLogoutRaceRegression (" + assertions + " assertions)");
    } finally {
      restoreProp("jfzr.launcher.key", prevKey);
      restoreProp("jfzr.launcher.port", prevPort);
      restoreProp("jfzr.launcher.enabled", prevEnabled);
      deleteTree(workDir);
    }
  }

  private static void verifyTicketVsLogoutRace(
      HttpClient client, String baseUrl, Database db, LauncherApi api) throws Exception {
    String account = "LogoutRaceUser";
    String session = registerAndLogin(client, baseUrl, account, "StrongPass1!");

    HttpResponse<String> ticketResp =
        runTicketPausedInDbCheck(
            client,
            baseUrl,
            db,
            session,
            () -> {
              HttpResponse<String> logoutResp =
                  post(client, baseUrl + "/api/logout", Map.of("session", session));
              check(
                  logoutResp.statusCode() == 200,
                  "case1: /api/logout must return 200, got " + logoutResp.statusCode());
            });

    check(
        ticketResp.statusCode() == 401,
        "case1: /api/ticket after concurrent logout must return 401, got "
            + ticketResp.statusCode()
            + " body="
            + ticketResp.body());
    check(
        ticketResp.body().contains("登录已过期，请重新登录"),
        "case1: /api/ticket error body mismatch: " + ticketResp.body());
    assertNoLeakedTickets(api, account, "case1");
  }

  private static void verifyTicketVsRevokeBanRace(
      HttpClient client, String baseUrl, Database db, LauncherApi api) throws Exception {
    String account = "BanRevokeRaceUser";
    String session = registerAndLogin(client, baseUrl, account, "StrongPass2!");

    HttpResponse<String> ticketResp =
        runTicketPausedInDbCheck(
            client,
            baseUrl,
            db,
            session,
            () -> api.revokeAccountCredentials(account));

    check(
        ticketResp.statusCode() == 401,
        "case2: /api/ticket after concurrent revokeAccountCredentials must return 401, got "
            + ticketResp.statusCode()
            + " body="
            + ticketResp.body());
    check(
        ticketResp.body().contains("登录已过期，请重新登录"),
        "case2: /api/ticket error body mismatch: " + ticketResp.body());
    assertNoLeakedTickets(api, account, "case2");
  }

  private static void verifyTicketVsSecondLoginRace(
      HttpClient client, String baseUrl, Database db, LauncherApi api) throws Exception {
    String account = "ReloginRaceUser";
    String sessionA = registerAndLogin(client, baseUrl, account, "StrongPass3!");
    String[] sessionBHolder = new String[1];
    String[] ticketBHolder = new String[1];

    HttpResponse<String> ticketAResp =
        runTicketPausedInDbCheck(
            client,
            baseUrl,
            db,
            sessionA,
            () -> {
              String sessionB = invokeIssueSession(api, account);
              Object credB = readMap(api, "sessions").get(sessionB);
              check(credB != null, "case3: session B credential must exist");
              String ticketB = invokeIssueTicketForSession(api, sessionB, credB);
              check(ticketB != null && !ticketB.isEmpty(), "case3: session B ticket must be issued");
              sessionBHolder[0] = sessionB;
              ticketBHolder[0] = ticketB;
            });

    check(
        ticketAResp.statusCode() == 401,
        "case3: superseded session A /api/ticket must return 401, got "
            + ticketAResp.statusCode()
            + " body="
            + ticketAResp.body());
    check(
        ticketAResp.body().contains("登录已过期，请重新登录"),
        "case3: session A error body mismatch: " + ticketAResp.body());

    String sessionB = sessionBHolder[0];
    String ticketB = ticketBHolder[0];
    ConcurrentMap<?, ?> sessions = readMap(api, "sessions");
    ConcurrentMap<?, ?> accountSessions = readMap(api, "accountSessions");
    ConcurrentMap<?, ?> tickets = readMap(api, "tickets");
    ConcurrentMap<?, ?> localLaunches = readMap(api, "localLaunches");

    check(!sessions.containsKey(sessionA), "case3: session A must remain removed");
    check(sessions.containsKey(sessionB), "case3: session B must remain active");
    check(
        sessionB.equals(accountSessions.get(account.toLowerCase())),
        "case3: accountSessions must still point to session B");
    check(
        tickets.size() == 1 && tickets.containsKey(ticketB),
        "case3: tickets must contain only session B ticket, got size=" + tickets.size());
    check(
        ticketB.equals(localLaunches.get(account.toLowerCase())),
        "case3: localLaunches must preserve session B ticket");
    check(
        LauncherApi.accept(account, ticketB),
        "case3: session B ticket must be accepted by LauncherApi.accept");
    check(
        !LauncherApi.accept(account, ticketB),
        "case3: session B ticket replay must be rejected");
  }

  private static void verifyNormalPathAndBoundaries(
      HttpClient client, String baseUrl, Database db, LauncherApi api) throws Exception {
    String account = "NormalBoundaryUser";
    String session = registerAndLogin(client, baseUrl, account, "StrongPass4!");

    HttpResponse<String> okResp = post(client, baseUrl + "/api/ticket", Map.of("session", session));
    check(okResp.statusCode() == 200, "case4: normal /api/ticket must return 200, got " + okResp.statusCode());
    String ticket = extract(TICKET_PATTERN, okResp.body(), "ticket");
    check(LauncherApi.accept(account, ticket), "case4: normal ticket must be accepted once");
    check(!LauncherApi.accept(account, ticket), "case4: normal ticket replay must return false");

    HttpResponse<String> unknownResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", "nonexistent-session-token"));
    check(
        unknownResp.statusCode() == 401,
        "case4: unknown session must return 401, got " + unknownResp.statusCode());

    String expiredToken = "expired-session-token-for-test";
    insertExpiredSession(api, expiredToken, account);
    HttpResponse<String> expiredResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", expiredToken));
    check(
        expiredResp.statusCode() == 401,
        "case4: expired session must return 401, got " + expiredResp.statusCode());

    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE account SET banned=1 WHERE login=?")) {
      ps.setString(1, account);
      check(ps.executeUpdate() == 1, "case4: account.banned=1 update must affect 1 row");
    }
    HttpResponse<String> bannedResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session));
    check(
        bannedResp.statusCode() == 403,
        "case4: account.banned=1 direct /api/ticket must return 403, got "
            + bannedResp.statusCode());
  }

  private static HttpResponse<String> runTicketPausedInDbCheck(
      HttpClient client,
      String baseUrl,
      Database db,
      String session,
      ThrowingRunnable concurrentAction)
      throws Exception {
    try (Connection lockConn = db.open();
        Statement lockStmt = lockConn.createStatement()) {
      lockStmt.execute("BEGIN EXCLUSIVE");
      CompletableFuture<HttpResponse<String>> ticketFuture =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return post(client, baseUrl + "/api/ticket", Map.of("session", session));
                } catch (Exception ex) {
                  throw new RuntimeException(ex);
                }
              });
      try {
        waitUntilTicketInAccountsEnabled();
        concurrentAction.run();
      } finally {
        lockStmt.execute("ROLLBACK");
      }
      return ticketFuture.get(5, TimeUnit.SECONDS);
    }
  }

  private static void waitUntilTicketInAccountsEnabled() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (System.nanoTime() < deadline) {
      for (StackTraceElement[] stack : Thread.getAllStackTraces().values()) {
        for (StackTraceElement frame : stack) {
          if (LauncherApi.class.getName().equals(frame.getClassName())
              && "accountsEnabled".equals(frame.getMethodName())) {
            return;
          }
        }
      }
      Thread.sleep(5L);
    }
    throw new AssertionError("Timed out waiting for /api/ticket to enter accountsEnabled()");
  }

  private static void assertNoLeakedTickets(LauncherApi api, String account, String label)
      throws Exception {
    ConcurrentMap<?, ?> tickets = readMap(api, "tickets");
    ConcurrentMap<?, ?> localLaunches = readMap(api, "localLaunches");
    check(tickets.isEmpty(), label + ": tickets map must be empty, got " + tickets.size());
    check(
        localLaunches.isEmpty(),
        label + ": localLaunches map must be empty, got " + localLaunches.size());
    check(
        !LauncherApi.accept(account, ""),
        label + ": LauncherApi.accept with empty ticket must return false");
    check(
        !LauncherApi.acceptNativeLogon(account, "", true),
        label + ": LauncherApi.acceptNativeLogon must return false when no ticket leaked");
  }

  private static String registerAndLogin(
      HttpClient client, String baseUrl, String account, String password) throws Exception {
    HttpResponse<String> reg =
        post(client, baseUrl + "/api/register", Map.of("account", account, "password", password));
    check(reg.statusCode() == 200, "register " + account + " must return 200, got " + reg.statusCode());
    HttpResponse<String> login =
        post(client, baseUrl + "/api/login", Map.of("account", account, "password", password));
    check(login.statusCode() == 200, "login " + account + " must return 200, got " + login.statusCode());
    return extract(SESSION_PATTERN, login.body(), "session");
  }

  private static void switchToDeleteJournalMode(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA journal_mode=DELETE");
    }
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentMap<Object, Object> readMap(LauncherApi api, String fieldName)
      throws Exception {
    Field field = LauncherApi.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (ConcurrentMap<Object, Object>) field.get(api);
  }

  private static String invokeIssueSession(LauncherApi api, String account) throws Exception {
    Method method = LauncherApi.class.getDeclaredMethod("issueSession", String.class);
    method.setAccessible(true);
    return (String) method.invoke(api, account);
  }

  private static String invokeIssueTicketForSession(
      LauncherApi api, String sessionToken, Object credential) throws Exception {
    Class<?> credClass = Class.forName("org.jfzr.launcher.LauncherApi$Credential");
    Method method =
        LauncherApi.class.getDeclaredMethod("issueTicketForSession", String.class, credClass);
    method.setAccessible(true);
    return (String) method.invoke(api, sessionToken, credential);
  }

  private static void insertExpiredSession(LauncherApi api, String token, String account)
      throws Exception {
    Class<?> credClass = Class.forName("org.jfzr.launcher.LauncherApi$Credential");
    var ctor = credClass.getDeclaredConstructor(String.class, long.class);
    ctor.setAccessible(true);
    Object expiredCred = ctor.newInstance(account, System.currentTimeMillis() - 60_000L);
    readMap(api, "sessions").put(token, expiredCred);
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, Map<String, String> form) throws Exception {
    StringBuilder body = new StringBuilder();
    for (Map.Entry<String, String> entry : form.entrySet()) {
      if (!body.isEmpty()) {
        body.append('&');
      }
      body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
    }
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .header("X-JFZR-Control", CONTROL_SECRET)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static String extract(Pattern pattern, String body, String field) {
    Matcher matcher = pattern.matcher(body);
    check(matcher.find(), "missing JSON field " + field + " in " + body);
    return matcher.group(1);
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp directory cleanup.
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp directory cleanup.
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
