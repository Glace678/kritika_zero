// 【模块职责】验证 LauncherApi 登录名大小写归一化、实时封禁复核与管理特权接口隔离审计。
// 【上游入口与下游输出】独立回归测试入口，使用临时 SQLite 库与回环端口验证票据签发、消费与管理写接口行为。
// 【线程模型与不变量】在隔离临时目录运行，结束后关闭服务、恢复系统属性并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 LauncherApi 或 ExperiencePolicy 后运行本测试确保全绿。
package org.jfzr.zenith;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.lang.reflect.Constructor;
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
import java.sql.ResultSet;
import java.util.Comparator;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.ExperiencePolicy;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.slf4j.LoggerFactory;

public final class L049LauncherTicketAuthzTest {
  private static final String CONTROL_SECRET =
      "l049-launcher-control-secret-0123456789abcdef0123456789abcdef";
  private static final Pattern SESSION_PATTERN = Pattern.compile("\"session\":\"([^\"]+)\"");
  private static final Pattern ACCOUNT_PATTERN = Pattern.compile("\"account\":\"([^\"]+)\"");
  private static final Pattern TICKET_PATTERN = Pattern.compile("\"ticket\":\"([^\"]+)\"");
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("jfzr-l049-launcher-authz-");
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    String prevAdminToken = System.getProperty(LauncherApi.ADMIN_TOKEN_PROP);

    Logger launcherLogger = (Logger) LoggerFactory.getLogger(LauncherApi.class);
    Logger expLogger = (Logger) LoggerFactory.getLogger(ExperiencePolicy.class);
    ListAppender<ILoggingEvent> auditAppender = new ListAppender<>();
    auditAppender.start();
    launcherLogger.addAppender(auditAppender);
    expLogger.addAppender(auditAppender);

    try {
      Path keyFile = workDir.resolve("launcher.key");
      Files.writeString(keyFile, CONTROL_SECRET + "\n", StandardCharsets.UTF_8);
      int port = freePort();
      System.setProperty("jfzr.launcher.key", keyFile.toString());
      System.setProperty("jfzr.launcher.port", Integer.toString(port));
      System.setProperty("jfzr.launcher.enabled", "true");
      System.clearProperty(LauncherApi.ADMIN_TOKEN_PROP);

      Path dbPath = workDir.resolve("l049.db");
      ServerConfig config = testConfig(workDir, dbPath);
      Database db = new Database(dbPath.toString(), config.soloBalance());
      db.applySchema();
      try (Connection conn = db.open();
          var stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT)");
      }

      AtomicBoolean shutdownCalled = new AtomicBoolean(false);
      CountDownLatch shutdownLatch = new CountDownLatch(1);
      try (GameContext ctx = openContext(config, db);
          LauncherApi api =
              new LauncherApi(
                  ctx,
                  () -> {
                    shutdownCalled.set(true);
                    shutdownLatch.countDown();
                  })) {
        HttpClient client = HttpClient.newHttpClient();
        String baseUrl = "http://127.0.0.1:" + port;

        verifyCaseInsensitiveLoginAndTicket(client, baseUrl);
        verifyLogoutAndReloginPreventZombieTicket(client, baseUrl, api);
        verifyFairPlayBanBlocksTicketAndAccept(client, baseUrl, db);
        verifyNumericAccountIdBanBlocksLoginTicketAndAccept(client, baseUrl, db, api);
        verifyAccountBannedColumnBlocksTicketAndAccept(client, baseUrl, db);
        verifyExperienceAndShutdownPrivilegeIsolation(
            client, baseUrl, db, api.adminToken(), shutdownCalled, shutdownLatch, auditAppender);
      }
      System.out.println("PASS L049LauncherTicketAuthzTest (" + assertions + " assertions)");
    } finally {
      launcherLogger.detachAppender(auditAppender);
      expLogger.detachAppender(auditAppender);
      auditAppender.stop();
      restoreProp("jfzr.launcher.key", prevKey);
      restoreProp("jfzr.launcher.port", prevPort);
      restoreProp("jfzr.launcher.enabled", prevEnabled);
      restoreProp(LauncherApi.ADMIN_TOKEN_PROP, prevAdminToken);
      deleteTree(workDir);
    }
  }

  private static void verifyCaseInsensitiveLoginAndTicket(HttpClient client, String baseUrl)
      throws Exception {
    HttpResponse<String> reg =
        post(client, baseUrl + "/api/register", Map.of("account", "AliceUser", "password", "StrongPass1!"), null);
    check(reg.statusCode() == 200, "register AliceUser should return 200, got " + reg.statusCode());

    HttpResponse<String> login =
        post(client, baseUrl + "/api/login", Map.of("account", "aliceuser", "password", "StrongPass1!"), null);
    check(login.statusCode() == 200, "lowercase login should return 200, got " + login.statusCode());
    String canonicalAccount = extract(ACCOUNT_PATTERN, login.body(), "account");
    check("AliceUser".equals(canonicalAccount), "login should bind canonical account AliceUser, got " + canonicalAccount);
    String session = extract(SESSION_PATTERN, login.body(), "session");

    HttpResponse<String> ticketResp1 =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(ticketResp1.statusCode() == 200, "ticket for lowercase login should return 200, got " + ticketResp1.statusCode());
    String ticket1 = extract(TICKET_PATTERN, ticketResp1.body(), "ticket");
    check(LauncherApi.accept("AliceUser", ticket1), "accept(AliceUser, ticket) should return true");
    check(!LauncherApi.accept("AliceUser", ticket1), "reused ticket must be rejected");

    HttpResponse<String> ticketResp2 =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(ticketResp2.statusCode() == 200, "second ticket should return 200");
    String ticket2 = extract(TICKET_PATTERN, ticketResp2.body(), "ticket");
    check(LauncherApi.accept("aliceuser", ticket2), "accept(aliceuser, ticket) should return true");
  }

  private static void verifyFairPlayBanBlocksTicketAndAccept(
      HttpClient client, String baseUrl, Database db) throws Exception {
    HttpResponse<String> login =
        post(client, baseUrl + "/api/login", Map.of("account", "aliceuser", "password", "StrongPass1!"), null);
    check(login.statusCode() == 200, "pre-ban login should return 200");
    String session = extract(SESSION_PATTERN, login.body(), "session");

    HttpResponse<String> preBanTicketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(preBanTicketResp.statusCode() == 200, "pre-ban ticket should return 200");
    String preBanTicket = extract(TICKET_PATTERN, preBanTicketResp.body(), "ticket");

    try (Connection conn = db.open()) {
      long banId =
          FairPlayBanStore.ban(conn, "ACCOUNT", "AliceUser", 3600L, "l049_test_ban", "gm_test");
      check(banId > 0L, "FairPlayBanStore.ban should return positive ban id");
    }

    HttpResponse<String> postBanTicketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(postBanTicketResp.statusCode() == 401 || postBanTicketResp.statusCode() == 403,
        "banned account /api/ticket must be rejected with 401 or 403, got "
            + postBanTicketResp.statusCode());

    HttpResponse<String> afterRevokeTicketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(afterRevokeTicketResp.statusCode() == 401,
        "revoked session must return 401 on subsequent call, got " + afterRevokeTicketResp.statusCode());

    check(!LauncherApi.accept("AliceUser", preBanTicket),
        "pre-ban ticket must be rejected by accept() after FairPlayBanStore.ban()");
    check(!LauncherApi.accept("aliceuser", preBanTicket),
        "pre-ban ticket must remain removed and rejected");
  }

  private static void verifyAccountBannedColumnBlocksTicketAndAccept(
      HttpClient client, String baseUrl, Database db) throws Exception {
    HttpResponse<String> reg =
        post(client, baseUrl + "/api/register", Map.of("account", "BobPlayer", "password", "StrongPass2!"), null);
    check(reg.statusCode() == 200, "register BobPlayer should return 200");
    HttpResponse<String> login =
        post(client, baseUrl + "/api/login", Map.of("account", "bobplayer", "password", "StrongPass2!"), null);
    check(login.statusCode() == 200, "login bobplayer should return 200");
    String session = extract(SESSION_PATTERN, login.body(), "session");

    HttpResponse<String> ticketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(ticketResp.statusCode() == 200, "pre-ban bobplayer ticket should return 200");
    String ticket = extract(TICKET_PATTERN, ticketResp.body(), "ticket");

    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE account SET banned=1 WHERE login=?")) {
      ps.setString(1, "BobPlayer");
      check(ps.executeUpdate() == 1, "account.banned=1 update should affect 1 row");
    }

    HttpResponse<String> blocked =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(blocked.statusCode() == 403,
        "account.banned=1 /api/ticket must return 403, got " + blocked.statusCode());
    check(!LauncherApi.accept("BobPlayer", ticket),
        "account.banned=1 must cause accept() to return false");
  }

  private static void verifyLogoutAndReloginPreventZombieTicket(
      HttpClient client, String baseUrl, LauncherApi api) throws Exception {
    HttpResponse<String> reg =
        post(
            client,
            baseUrl + "/api/register",
            Map.of("account", "RaceUser", "password", "StrongPassRace1!"),
            null);
    check(reg.statusCode() == 200, "register RaceUser should return 200, got " + reg.statusCode());

    // 1) Logout prevents delayed/concurrent ticket issuance and returns 401.
    HttpResponse<String> login1 =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "RaceUser", "password", "StrongPassRace1!"),
            null);
    check(login1.statusCode() == 200, "login1 RaceUser should return 200");
    String session1 = extract(SESSION_PATTERN, login1.body(), "session");

    HttpResponse<String> logout =
        post(client, baseUrl + "/api/logout", Map.of("session", session1), null);
    check(logout.statusCode() == 200, "logout RaceUser should return 200");

    HttpResponse<String> postLogoutTicket =
        post(client, baseUrl + "/api/ticket", Map.of("session", session1), null);
    check(
        postLogoutTicket.statusCode() == 401,
        "logged-out session /api/ticket must return 401, got " + postLogoutTicket.statusCode());

    String zombieAfterLogout = invokeIssueTicketForSession(api, session1, "RaceUser");
    check(
        zombieAfterLogout == null,
        "issueTicketForSession must return null after logout instead of minting zombie ticket");
    check(
        !internalMap(api, "localLaunches").containsKey("raceuser"),
        "logged-out session must not populate localLaunches");

    // 2) Re-login supersedes old session; old session ticket attempt must not evict new ticket.
    HttpResponse<String> loginOld =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "RaceUser", "password", "StrongPassRace1!"),
            null);
    check(loginOld.statusCode() == 200, "loginOld RaceUser should return 200");
    String oldSession = extract(SESSION_PATTERN, loginOld.body(), "session");

    HttpResponse<String> loginNew =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "raceuser", "password", "StrongPassRace1!"),
            null);
    check(loginNew.statusCode() == 200, "loginNew raceuser should return 200");
    String newSession = extract(SESSION_PATTERN, loginNew.body(), "session");
    check(!oldSession.equals(newSession), "re-login must issue a distinct session token");

    HttpResponse<String> newTicketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", newSession), null);
    check(newTicketResp.statusCode() == 200, "new session /api/ticket must return 200");
    String newTicket = extract(TICKET_PATTERN, newTicketResp.body(), "ticket");

    HttpResponse<String> oldTicketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", oldSession), null);
    check(
        oldTicketResp.statusCode() == 401,
        "superseded session /api/ticket must return 401, got " + oldTicketResp.statusCode());

    String zombieAfterRelogin = invokeIssueTicketForSession(api, oldSession, "RaceUser");
    check(
        zombieAfterRelogin == null,
        "issueTicketForSession must reject superseded session token");
    check(
        newTicket.equals(internalMap(api, "localLaunches").get("raceuser")),
        "superseded session must not evict new session localLaunch");
    check(
        LauncherApi.accept("RaceUser", newTicket),
        "new session ticket must remain redeemable after old session ticket attempt");
  }

  private static void verifyNumericAccountIdBanBlocksLoginTicketAndAccept(
      HttpClient client, String baseUrl, Database db, LauncherApi api) throws Exception {
    // 1) Ban by numeric accountId blocks /api/login, /api/ticket (403 + revoke), and accept().
    HttpResponse<String> reg1 =
        post(
            client,
            baseUrl + "/api/register",
            Map.of("account", "IdBanUser1", "password", "StrongPassId1!"),
            null);
    check(reg1.statusCode() == 200, "register IdBanUser1 should return 200");
    long accountId1 = findAccountId(db, "IdBanUser1");
    check(accountId1 > 0L, "IdBanUser1 must have positive numeric accountId");

    HttpResponse<String> login1 =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "IdBanUser1", "password", "StrongPassId1!"),
            null);
    check(login1.statusCode() == 200, "pre-ban IdBanUser1 login should return 200");
    String session1 = extract(SESSION_PATTERN, login1.body(), "session");

    HttpResponse<String> preBanTicketResp1 =
        post(client, baseUrl + "/api/ticket", Map.of("session", session1), null);
    check(preBanTicketResp1.statusCode() == 200, "pre-ban IdBanUser1 ticket should return 200");
    String preBanTicket1 = extract(TICKET_PATTERN, preBanTicketResp1.body(), "ticket");

    try (Connection conn = db.open()) {
      long banId =
          FairPlayBanStore.ban(
              conn, "ACCOUNT", Long.toString(accountId1), 3600L, "l049_numeric_id_ban", "gm_test");
      check(banId > 0L, "numeric accountId ban should return positive ban id");
    }

    LauncherAccounts accounts = new LauncherAccounts(db);
    LauncherAccounts.AuthOutcome wrongPassOutcome =
        accounts.authenticateDetailed("IdBanUser1", "WrongPassId1!");
    check(
        wrongPassOutcome.status() == LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
        "wrong password on numeric-ID banned account must still return INVALID_CREDENTIALS");
    LauncherAccounts.AuthOutcome rightPassOutcome =
        accounts.authenticateDetailed("IdBanUser1", "StrongPassId1!");
    check(
        rightPassOutcome.status() == LauncherAccounts.AuthStatus.ACCOUNT_BANNED
            && !rightPassOutcome.authenticated(),
        "correct password on numeric-ID banned account must return ACCOUNT_BANNED");

    HttpResponse<String> bannedLoginResp =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "IdBanUser1", "password", "StrongPassId1!"),
            null);
    check(
        bannedLoginResp.statusCode() == 401
            && bannedLoginResp.body().contains(LauncherAccounts.ACCOUNT_BANNED_MESSAGE),
        "numeric-ID banned /api/login must return 401 ACCOUNT_BANNED, got "
            + bannedLoginResp.statusCode()
            + " "
            + bannedLoginResp.body());

    HttpResponse<String> bannedTicketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session1), null);
    check(
        bannedTicketResp.statusCode() == 403,
        "numeric-ID banned /api/ticket must return 403, got " + bannedTicketResp.statusCode());

    HttpResponse<String> afterRevokeTicketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session1), null);
    check(
        afterRevokeTicketResp.statusCode() == 401,
        "session must be revoked after numeric-ID ban hit on /api/ticket, got "
            + afterRevokeTicketResp.statusCode());
    check(
        !internalMap(api, "sessions").containsKey(session1)
            && !internalMap(api, "tickets").containsKey(preBanTicket1)
            && !internalMap(api, "localLaunches").containsKey("idbanuser1"),
        "accountsEnabled must revoke residual sessions/tickets/localLaunches on numeric-ID ban");
    check(
        !LauncherApi.accept("IdBanUser1", preBanTicket1),
        "pre-ban ticket must be rejected by accept() after numeric-ID ban");

    // 2) Direct accept() on numeric-ID banned account (without /api/ticket first) rejects & revokes.
    HttpResponse<String> reg2 =
        post(
            client,
            baseUrl + "/api/register",
            Map.of("account", "IdBanUser2", "password", "StrongPassId2!"),
            null);
    check(reg2.statusCode() == 200, "register IdBanUser2 should return 200");
    long accountId2 = findAccountId(db, "IdBanUser2");
    check(accountId2 > 0L, "IdBanUser2 must have positive numeric accountId");

    HttpResponse<String> login2 =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "IdBanUser2", "password", "StrongPassId2!"),
            null);
    check(login2.statusCode() == 200, "pre-ban IdBanUser2 login should return 200");
    String session2 = extract(SESSION_PATTERN, login2.body(), "session");

    HttpResponse<String> preBanTicketResp2 =
        post(client, baseUrl + "/api/ticket", Map.of("session", session2), null);
    check(preBanTicketResp2.statusCode() == 200, "pre-ban IdBanUser2 ticket should return 200");
    String preBanTicket2 = extract(TICKET_PATTERN, preBanTicketResp2.body(), "ticket");

    try (Connection conn = db.open()) {
      long banId =
          FairPlayBanStore.ban(
              conn, "ACCOUNT", Long.toString(accountId2), 3600L, "l049_numeric_id_ban_2", "gm");
      check(banId > 0L, "numeric accountId ban 2 should return positive ban id");
    }

    check(
        !LauncherApi.accept("IdBanUser2", preBanTicket2),
        "direct accept() must reject ticket for numeric-ID banned account");
    check(
        !internalMap(api, "sessions").containsKey(session2)
            && !internalMap(api, "tickets").containsKey(preBanTicket2)
            && !internalMap(api, "localLaunches").containsKey("idbanuser2"),
        "direct accept() rejection must revoke residual session/ticket/localLaunch");
  }

  private static String invokeIssueTicketForSession(
      LauncherApi api, String sessionToken, String account) throws Exception {
    Method method =
        LauncherApi.class.getDeclaredMethod("issueTicketForSession", String.class, String.class);
    method.setAccessible(true);
    return (String) method.invoke(api, sessionToken, account);
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentMap<String, ?> internalMap(LauncherApi api, String fieldName)
      throws Exception {
    Field field = LauncherApi.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (ConcurrentMap<String, ?>) field.get(api);
  }

  private static long findAccountId(Database db, String login) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT id FROM account WHERE LOWER(login)=LOWER(?)")) {
      ps.setString(1, login);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void verifyExperienceAndShutdownPrivilegeIsolation(
      HttpClient client,
      String baseUrl,
      Database db,
      String validAdminToken,
      AtomicBoolean shutdownCalled,
      CountDownLatch shutdownLatch,
      ListAppender<ILoggingEvent> auditAppender)
      throws Exception {
    check(validAdminToken != null && !validAdminToken.isBlank() && !validAdminToken.equals(CONTROL_SECRET),
        "process admin token must be distinct from static X-JFZR-Control");

    int initialMultiplier;
    try (Connection conn = db.open()) {
      initialMultiplier = ExperiencePolicy.get(conn);
    }

    HttpResponse<String> expNoToken =
        post(client, baseUrl + "/api/experience", Map.of("multiplier", "10"), null);
    check(expNoToken.statusCode() == 403,
        "/api/experience with only X-JFZR-Control must return 403, got " + expNoToken.statusCode());

    HttpResponse<String> expStaticToken =
        post(client, baseUrl + "/api/experience", Map.of("multiplier", "10"), CONTROL_SECRET);
    check(expStaticToken.statusCode() == 403,
        "/api/experience with X-JFZR-Control reused as admin token must return 403");

    HttpResponse<String> shutdownNoToken =
        post(client, baseUrl + "/api/shutdown", Map.of(), null);
    check(shutdownNoToken.statusCode() == 403,
        "/api/shutdown with only X-JFZR-Control must return 403, got " + shutdownNoToken.statusCode());
    check(!shutdownCalled.get(), "denied /api/shutdown must not invoke shutdown action");

    try (Connection conn = db.open()) {
      check(ExperiencePolicy.get(conn) == initialMultiplier,
          "denied /api/experience must not alter gameplay_setting");
    }

    HttpResponse<String> expOutOfRange =
        post(client, baseUrl + "/api/experience", Map.of("multiplier", "25"), validAdminToken);
    check(expOutOfRange.statusCode() == 400,
        "/api/experience out-of-range [1,20] must return 400, got " + expOutOfRange.statusCode());
    try (Connection conn = db.open()) {
      check(ExperiencePolicy.get(conn) == initialMultiplier,
          "out-of-range /api/experience must not pollute gameplay_setting");
    }

    HttpResponse<String> expAllowed =
        post(client, baseUrl + "/api/experience", Map.of("multiplier", "8"), validAdminToken);
    check(expAllowed.statusCode() == 200,
        "/api/experience with valid admin token must return 200, got " + expAllowed.statusCode());
    try (Connection conn = db.open()) {
      check(ExperiencePolicy.get(conn) == 8, "ExperiencePolicy should be updated to 8");
    }

    HttpResponse<String> shutdownAllowed =
        post(client, baseUrl + "/api/shutdown", Map.of(), validAdminToken);
    check(shutdownAllowed.statusCode() == 200,
        "/api/shutdown with valid admin token must return 200, got " + shutdownAllowed.statusCode());
    check(shutdownLatch.await(3, TimeUnit.SECONDS) && shutdownCalled.get(),
        "authorized /api/shutdown must invoke shutdown action");

    boolean sawDeniedAudit =
        auditAppender.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .anyMatch(msg -> msg.contains("AUDIT launcher_admin_denied") && msg.contains("sourceIp="));
    boolean sawExpAudit =
        auditAppender.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .anyMatch(
                msg ->
                    msg.contains("AUDIT experience_multiplier_updated")
                        && msg.contains("sourceIp=127.0.0.1")
                        && msg.contains("oldMultiplier=" + initialMultiplier)
                        && msg.contains("newMultiplier=8")
                        && msg.contains("timestamp="));
    boolean sawShutdownAudit =
        auditAppender.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .anyMatch(
                msg ->
                    msg.contains("AUDIT launcher_shutdown_requested")
                        && msg.contains("sourceIp=127.0.0.1")
                        && msg.contains("timestamp="));
    check(sawDeniedAudit, "expected AUDIT launcher_admin_denied log");
    check(sawExpAudit, "expected AUDIT experience_multiplier_updated log");
    check(sawShutdownAudit, "expected AUDIT launcher_shutdown_requested log");
  }

  private static HttpResponse<String> post(
      HttpClient client, String url, Map<String, String> form, String adminToken) throws Exception {
    StringBuilder body = new StringBuilder();
    for (Map.Entry<String, String> entry : form.entrySet()) {
      if (!body.isEmpty()) {
        body.append('&');
      }
      body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
    }
    HttpRequest.Builder req =
        HttpRequest.newBuilder(URI.create(url))
            .header("X-JFZR-Control", CONTROL_SECRET)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
    if (adminToken != null) {
      req.header(LauncherApi.ADMIN_TOKEN_HEADER, adminToken);
    }
    return client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static String extract(Pattern pattern, String body, String field) {
    Matcher matcher = pattern.matcher(body);
    check(matcher.find(), "missing JSON field " + field + " in " + body);
    return matcher.group(1);
  }

  private static GameContext openContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static ServerConfig testConfig(Path workDir, Path dbPath) throws Exception {
    Path resourceRoot = workDir.resolve("resources");
    Path fontConfig = resourceRoot.resolve("Common").resolve("Font").resolve("FontConfig.txt");
    Files.createDirectories(fontConfig.getParent());
    Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n", StandardCharsets.UTF_8);
    Path formula =
        resourceRoot
            .resolve("Common")
            .resolve("Script")
            .resolve("Formula")
            .resolve("ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula,
        "function CalculateScore(avgChainkill, avgMultikill)\n"
            + "  return avgChainkill * 1.0 + avgMultikill * 1.0\n"
            + "end\n",
        StandardCharsets.ISO_8859_1);
    return new ServerConfig(
        "127.0.0.1",
        freePort(),
        freePort(),
        freePort(),
        dbPath.toAbsolutePath().toString(),
        resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED,
        4096,
        "测试区",
        "COMFORTABLE",
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        SoloBalance.from(new Properties()));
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
}
