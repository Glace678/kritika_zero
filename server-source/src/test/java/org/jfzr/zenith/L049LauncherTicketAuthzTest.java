// 【模块职责】验证 LauncherApi 登录名大小写归一化、实时封禁复核与管理特权接口隔离审计。
// 【上游入口与下游输出】独立回归测试入口，使用临时 SQLite 库与回环端口验证票据签发、消费与管理写接口行为。
// 【线程模型与不变量】在隔离临时目录运行，结束后关闭服务、恢复系统属性并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 LauncherApi 或 ExperiencePolicy 后运行本测试确保全绿。
package org.jfzr.zenith;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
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
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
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
        verifyFairPlayBanBlocksTicketAndAccept(client, baseUrl, db);
        verifyAccountBannedColumnBlocksTicketAndAccept(client, baseUrl, db);
        verifyNumericAccountIdBanAcrossLauncherAndSwitch(client, baseUrl, db, ctx);
        verifyTicketLogoutRaceNeverLeavesUsableTicket(client, baseUrl, api);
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
    check(postBanTicketResp.statusCode() == 403,
        "banned account /api/ticket must return 403, got " + postBanTicketResp.statusCode());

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

  private static void verifyNumericAccountIdBanAcrossLauncherAndSwitch(
      HttpClient client, String baseUrl, Database db, GameContext ctx) throws Exception {
    HttpResponse<String> reg =
        post(
            client,
            baseUrl + "/api/register",
            Map.of("account", "NumericBanUser", "password", "StrongPass3!"),
            null);
    check(reg.statusCode() == 200, "register NumericBanUser should return 200");

    long accountId;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT id FROM account WHERE LOWER(login)=LOWER(?)")) {
      ps.setString(1, "NumericBanUser");
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "NumericBanUser row must exist");
        accountId = rs.getLong(1);
      }
    }
    check(accountId > 0L, "NumericBanUser must have positive accountId");

    HttpResponse<String> login =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "numericbanuser", "password", "StrongPass3!"),
            null);
    check(login.statusCode() == 200, "pre-ban login should return 200");
    String session = extract(SESSION_PATTERN, login.body(), "session");

    HttpResponse<String> ticketResp =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(ticketResp.statusCode() == 200, "pre-ban ticket should return 200");
    String preBanTicket = extract(TICKET_PATTERN, ticketResp.body(), "ticket");

    try (Connection conn = db.open();
        var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
      stmt.execute(
          "INSERT OR REPLACE INTO login_protocol_config(key,value) VALUES('default.channel.id','CH01')");
      stmt.execute(
          "INSERT OR REPLACE INTO login_protocol_config(key,value) VALUES('gateway.channel.id','GW01')");
    }

    Session gatewaySession = new Session("gw-num-ban", new EmbeddedChannel(), Stage.GATEWAY);
    gatewaySession.account("NumericBanUser");
    gatewaySession.accountId(accountId);
    Packet allowPacket = ctx.loginFrames().allowSwitchChannel(gatewaySession);
    byte[] switchBody = extractSwitchClaimBody(allowPacket.body());

    try (Connection conn = db.open()) {
      long banId =
          FairPlayBanStore.ban(
              conn, "ACCOUNT", Long.toString(accountId), 3600L, "numeric_id_ban", "gm_test");
      check(banId > 0L, "numeric accountId ban should return positive banId");
    }

    LauncherAccounts accounts = new LauncherAccounts(db);
    LauncherAccounts.AuthOutcome wrongPass =
        accounts.authenticateDetailed("NumericBanUser", "WrongPass3!");
    check(
        wrongPass.status() == LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
        "wrong password on numeric-banned account must still return INVALID_CREDENTIALS");
    LauncherAccounts.AuthOutcome rightPass =
        accounts.authenticateDetailed("NumericBanUser", "StrongPass3!");
    check(
        rightPass.status() == LauncherAccounts.AuthStatus.ACCOUNT_BANNED,
        "authenticateDetailed must return ACCOUNT_BANNED for numeric accountId ban, got "
            + rightPass.status());

    HttpResponse<String> postBanLogin =
        post(
            client,
            baseUrl + "/api/login",
            Map.of("account", "NumericBanUser", "password", "StrongPass3!"),
            null);
    check(
        postBanLogin.statusCode() == 401
            && postBanLogin.body().contains(LauncherAccounts.ACCOUNT_BANNED_MESSAGE),
        "numeric accountId ban /api/login must return 401 Account is banned, got "
            + postBanLogin.statusCode()
            + " "
            + postBanLogin.body());

    HttpResponse<String> postBanTicket =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(
        postBanTicket.statusCode() == 403,
        "numeric accountId ban /api/ticket must return 403, got " + postBanTicket.statusCode());
    HttpResponse<String> revokedTicket =
        post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
    check(
        revokedTicket.statusCode() == 401,
        "revoked session after numeric accountId ban must return 401, got "
            + revokedTicket.statusCode());

    check(
        !LauncherApi.accept("NumericBanUser", preBanTicket),
        "LauncherApi.accept must reject pre-ban ticket after numeric accountId ban");
    check(
        ctx.loginFrames().resolveActiveAccount(gatewaySession) == null,
        "resolveActiveAccount must reject numeric accountId ban");

    Session gameSession = new Session("game-num-ban", new EmbeddedChannel(), Stage.GAME);
    check(
        !ctx.loginFrames().claimSwitch(gameSession, switchBody),
        "claimSwitch must reject numeric accountId ban");
    check(gameSession.isRevoked(), "claimSwitch rejection must revoke game session");
  }

  private static byte[] extractSwitchClaimBody(byte[] allowBody) {
    PacketReader reader = new PacketReader(allowBody);
    reader.u32();
    int start = 4;
    for (int i = 0; i < 3; i++) {
      int charCount = reader.u16();
      reader.bytes(charCount * 2);
    }
    int end = allowBody.length - reader.remaining();
    return Arrays.copyOfRange(allowBody, start, end);
  }

  @SuppressWarnings("unchecked")
  private static void verifyTicketLogoutRaceNeverLeavesUsableTicket(
      HttpClient client, String baseUrl, LauncherApi api) throws Exception {
    HttpResponse<String> reg =
        post(
            client,
            baseUrl + "/api/register",
            Map.of("account", "RaceUser", "password", "StrongPass4!"),
            null);
    check(reg.statusCode() == 200, "register RaceUser should return 200");

    Field ticketsField = LauncherApi.class.getDeclaredField("tickets");
    ticketsField.setAccessible(true);
    ConcurrentMap<String, ?> ticketsMap = (ConcurrentMap<String, ?>) ticketsField.get(api);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      for (int iter = 0; iter < 30; iter++) {
        HttpResponse<String> login =
            post(
                client,
                baseUrl + "/api/login",
                Map.of("account", "RaceUser", "password", "StrongPass4!"),
                null);
        check(login.statusCode() == 200, "race login iter=" + iter + " should return 200");
        String session = extract(SESSION_PATTERN, login.body(), "session");

        CyclicBarrier barrier = new CyclicBarrier(2);
        Future<HttpResponse<String>> ticketFuture =
            pool.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  return post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
                });
        Future<HttpResponse<String>> logoutFuture =
            pool.submit(
                () -> {
                  barrier.await(5, TimeUnit.SECONDS);
                  return post(client, baseUrl + "/api/logout", Map.of("session", session), null);
                });

        HttpResponse<String> ticketResp = ticketFuture.get(10, TimeUnit.SECONDS);
        HttpResponse<String> logoutResp = logoutFuture.get(10, TimeUnit.SECONDS);
        check(
            logoutResp.statusCode() == 200,
            "concurrent /api/logout must return 200, got " + logoutResp.statusCode());
        check(
            ticketResp.statusCode() == 200 || ticketResp.statusCode() == 401,
            "concurrent /api/ticket must return 200 or 401, got " + ticketResp.statusCode());
        if (ticketResp.statusCode() == 200) {
          String issuedTicket = extract(TICKET_PATTERN, ticketResp.body(), "ticket");
          check(
              !ticketsMap.containsKey(issuedTicket),
              "ticket issued during concurrent /api/logout must not remain in tickets map");
          check(
              !LauncherApi.accept("RaceUser", issuedTicket),
              "ticket issued during concurrent /api/logout must not be accepted after logout 200");
        }
        HttpResponse<String> afterLogout =
            post(client, baseUrl + "/api/ticket", Map.of("session", session), null);
        check(
            afterLogout.statusCode() == 401,
            "subsequent /api/ticket after logout must return 401, got " + afterLogout.statusCode());
      }
    } finally {
      pool.shutdownNow();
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
