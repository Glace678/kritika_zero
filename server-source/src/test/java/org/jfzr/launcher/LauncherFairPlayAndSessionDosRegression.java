// 【模块职责】验证 LauncherApi 双源封禁拦截、主动注销及单账号会话上限驱逐。
// 【上游入口与下游输出】通过本机隔离 HTTP 启动器与临时 SQLite 库回归测试封禁与 5000 次登录抗 DoS。
// 【线程模型与不变量】隔离临时库与随机空闲端口运行；单账号活跃会话严格不超过配额且不影响无辜账号。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时目录与临时库；修改 LauncherApi 或 LauncherAccounts 后须复跑。
package org.jfzr.launcher;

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
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;

public final class LauncherFairPlayAndSessionDosRegression {
  private static final String CONTROL_SECRET =
      "0123456789abcdef0123456789abcdef0123456789abcdef";
  private static int checks;

  private LauncherFairPlayAndSessionDosRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("launcher-fairplay-dos-");
    Path dbPath = dir.resolve("launcher-test.db");
    Path keyPath = dir.resolve("launcher.key");
    Files.writeString(keyPath, CONTROL_SECRET, StandardCharsets.UTF_8);
    int port = findFreePort();

    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    String prevMax = System.getProperty("jfzr.launcher.maxSessionsPerAccount");
    System.setProperty("jfzr.launcher.key", keyPath.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    System.setProperty("jfzr.launcher.enabled", "true");
    System.clearProperty("jfzr.launcher.maxSessionsPerAccount");

    ServerConfig config = buildConfig(dbPath, dir.toString());
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      db.applySchema();
      ctx = constructContext(config, db);
      try (LauncherApi api = new LauncherApi(ctx)) {
        HttpClient http = HttpClient.newHttpClient();
        String baseUrl = "http://127.0.0.1:" + port;
        testFairPlayBanBlocksTicketRenewalAndRevokesSession(http, baseUrl, db, api);
        testFairPlayBanBlocksPreIssuedTicketAccept(http, baseUrl, db, api);
        testExplicitRevokeAccountInvalidatesCredentials(http, baseUrl, api);
        testSingleAccount5000LoginsCannotDosOtherAccounts(http, baseUrl, db, api);
        testConfigurableMaxSessionsPerAccount(http, baseUrl, api);
      }
      System.out.println("PASS LauncherFairPlayAndSessionDosRegression checks=" + checks);
    } finally {
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      restoreProperty("jfzr.launcher.enabled", prevEnabled);
      restoreProperty("jfzr.launcher.maxSessionsPerAccount", prevMax);
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testFairPlayBanBlocksTicketRenewalAndRevokesSession(
      HttpClient http, String baseUrl, Database db, LauncherApi api) throws Exception {
    HttpResponse<String> reg =
        post(http, baseUrl + "/api/register", "account", "AlicePlayer01", "password", "StrongPass1!");
    check(reg.statusCode() == 200, "register AlicePlayer01 returns 200");

    HttpResponse<String> login =
        post(http, baseUrl + "/api/login", "account", "aliceplayer01", "password", "StrongPass1!");
    check(login.statusCode() == 200, "login with lowercase variant returns 200");
    check(
        "AlicePlayer01".equals(extractJsonString(login.body(), "account")),
        "login returns canonical DB account name");
    String session1 = extractJsonString(login.body(), "session");
    check(session1 != null && session1.length() == 64, "login issues 64-hex session");

    HttpResponse<String> ticketBeforeBan =
        post(http, baseUrl + "/api/ticket", "session", session1);
    check(ticketBeforeBan.statusCode() == 200, "ticket issuance succeeds before FairPlay ban");

    long banId;
    try (Connection conn = db.open()) {
      banId =
          FairPlayBanStore.ban(conn, "ACCOUNT", "ALICEPLAYER01", 3600L, "fairplay_renewal", "gm");
    }
    check(banId > 0L, "FairPlay ACCOUNT ban inserted");

    HttpResponse<String> ticketAfterBan =
        post(http, baseUrl + "/api/ticket", "session", session1);
    check(ticketAfterBan.statusCode() == 401, "FairPlay ban blocks /api/ticket renewal with 401");
    check(
        countCredentialsForAccount(api, "sessions", "aliceplayer01") == 0,
        "FairPlay ban check evicts existing sessions for banned account");

    try (Connection conn = db.open()) {
      check(FairPlayBanStore.unban(conn, banId, "gm"), "FairPlay unban succeeds");
    }
    HttpResponse<String> oldSessionAfterUnban =
        post(http, baseUrl + "/api/ticket", "session", session1);
    check(
        oldSessionAfterUnban.statusCode() == 401,
        "previously revoked session remains invalid even after unban");
  }

  private static void testFairPlayBanBlocksPreIssuedTicketAccept(
      HttpClient http, String baseUrl, Database db, LauncherApi api) throws Exception {
    HttpResponse<String> login =
        post(http, baseUrl + "/api/login", "account", "AlicePlayer01", "password", "StrongPass1!");
    check(login.statusCode() == 200, "re-login after unban returns 200");
    String session = extractJsonString(login.body(), "session");

    HttpResponse<String> ticketResp = post(http, baseUrl + "/api/ticket", "session", session);
    check(ticketResp.statusCode() == 200, "pre-ban ticket minted");
    String preBanTicket = extractJsonString(ticketResp.body(), "ticket");
    check(preBanTicket != null && preBanTicket.length() == 64, "pre-ban ticket is 64-hex");

    long banId;
    try (Connection conn = db.open()) {
      banId = FairPlayBanStore.ban(conn, "ACCOUNT", "aliceplayer01", 3600L, "post_ticket", "gm");
    }
    check(
        !LauncherApi.accept("AlicePlayer01", preBanTicket),
        "FairPlay ban blocks LauncherApi.accept on pre-issued ticket");
    check(
        countCredentialsForAccount(api, "sessions", "aliceplayer01") == 0
            && countCredentialsForAccount(api, "tickets", "aliceplayer01") == 0,
        "failed accept due to FairPlay ban purges remaining credentials");

    try (Connection conn = db.open()) {
      check(FairPlayBanStore.unban(conn, banId, "gm"), "unban after pre-issued ticket check");
    }
    HttpResponse<String> relogin =
        post(http, baseUrl + "/api/login", "account", "AlicePlayer01", "password", "StrongPass1!");
    String freshTicket =
        extractJsonString(
            post(http, baseUrl + "/api/ticket", "session", extractJsonString(relogin.body(), "session"))
                .body(),
            "ticket");
    check(
        LauncherApi.accept("ALICEPLAYER01", freshTicket),
        "LauncherApi.accept matches account case-insensitively when unbanned");
  }

  private static void testExplicitRevokeAccountInvalidatesCredentials(
      HttpClient http, String baseUrl, LauncherApi api) throws Exception {
    HttpResponse<String> login =
        post(http, baseUrl + "/api/login", "account", "AlicePlayer01", "password", "StrongPass1!");
    String session = extractJsonString(login.body(), "session");
    String ticket =
        extractJsonString(post(http, baseUrl + "/api/ticket", "session", session).body(), "ticket");
    check(ticket != null && ticket.length() == 64, "ticket issued before explicit revoke");

    LauncherApi.revokeAccount("ALICEPLAYER01");
    check(
        countCredentialsForAccount(api, "sessions", "aliceplayer01") == 0
            && countCredentialsForAccount(api, "tickets", "aliceplayer01") == 0,
        "revokeAccount clears sessions and tickets case-insensitively");
    check(
        post(http, baseUrl + "/api/ticket", "session", session).statusCode() == 401,
        "revoked session rejected by /api/ticket");
    check(
        !LauncherApi.accept("AlicePlayer01", ticket),
        "revoked ticket rejected by LauncherApi.accept");
    check(
        !LauncherApi.acceptNativeLogon("aliceplayer01", "", true),
        "revoked localLaunch rejected by acceptNativeLogon");
  }

  private static void testSingleAccount5000LoginsCannotDosOtherAccounts(
      HttpClient http, String baseUrl, Database db, LauncherApi api) throws Exception {
    insertSaltedShaAccount(db, "DosAttacker01", "AttackPass1!");
    HttpResponse<String> bobReg =
        post(http, baseUrl + "/api/register", "account", "InnocentBob01", "password", "BobPass123!");
    check(bobReg.statusCode() == 200, "register InnocentBob01 returns 200");

    String[] variants = {"DosAttacker01", "dosattacker01", "DOSATTACKER01"};
    String firstSession = null;
    String lastSession = null;
    for (int i = 0; i < 5000; i++) {
      String variant = variants[i % variants.length];
      HttpResponse<String> resp =
          post(http, baseUrl + "/api/login", "account", variant, "password", "AttackPass1!");
      if (resp.statusCode() != 200) {
        throw new AssertionError("login #" + i + " failed status=" + resp.statusCode() + " " + resp.body());
      }
      String session = extractJsonString(resp.body(), "session");
      if (i == 0) {
        firstSession = session;
      }
      lastSession = session;
    }

    int attackerSessions = countCredentialsForAccount(api, "sessions", "dosattacker01");
    check(
        attackerSessions == 1,
        "attacker retains exactly 1 active session after 5000 case-variant logins, got="
            + attackerSessions);
    check(
        post(http, baseUrl + "/api/ticket", "session", firstSession).statusCode() == 401,
        "oldest attacker session was evicted");
    check(
        post(http, baseUrl + "/api/ticket", "session", lastSession).statusCode() == 200,
        "newest attacker session remains valid");

    HttpResponse<String> bobLogin =
        post(http, baseUrl + "/api/login", "account", "InnocentBob01", "password", "BobPass123!");
    check(bobLogin.statusCode() == 200, "innocent account login succeeds after 5000-login flood");
    String bobSession = extractJsonString(bobLogin.body(), "session");
    HttpResponse<String> bobTicketResp =
        post(http, baseUrl + "/api/ticket", "session", bobSession);
    check(bobTicketResp.statusCode() == 200, "innocent account ticket succeeds after flood");
    check(
        LauncherApi.accept("InnocentBob01", extractJsonString(bobTicketResp.body(), "ticket")),
        "innocent account ticket accepted after flood");
  }

  private static void testConfigurableMaxSessionsPerAccount(
      HttpClient http, String baseUrl, LauncherApi api) throws Exception {
    System.setProperty("jfzr.launcher.maxSessionsPerAccount", "3");
    try {
      String[] issued = new String[5];
      for (int i = 0; i < 5; i++) {
        HttpResponse<String> resp =
            post(http, baseUrl + "/api/login", "account", "InnocentBob01", "password", "BobPass123!");
        check(resp.statusCode() == 200, "multi-session login #" + i + " succeeds");
        issued[i] = extractJsonString(resp.body(), "session");
      }
      int activeCount = countCredentialsForAccount(api, "sessions", "innocentbob01");
      check(activeCount == 3, "maxSessionsPerAccount=3 keeps exactly 3 sessions, got=" + activeCount);
      check(
          post(http, baseUrl + "/api/ticket", "session", issued[0]).statusCode() == 401
              && post(http, baseUrl + "/api/ticket", "session", issued[1]).statusCode() == 401,
          "oldest 2 sessions evicted when maxSessionsPerAccount=3");
      check(
          post(http, baseUrl + "/api/ticket", "session", issued[2]).statusCode() == 200
              && post(http, baseUrl + "/api/ticket", "session", issued[3]).statusCode() == 200
              && post(http, baseUrl + "/api/ticket", "session", issued[4]).statusCode() == 200,
          "newest 3 sessions remain valid when maxSessionsPerAccount=3");
    } finally {
      System.clearProperty("jfzr.launcher.maxSessionsPerAccount");
    }
  }

  private static void insertSaltedShaAccount(Database db, String login, String password)
      throws Exception {
    byte[] salt = "dos_regression_salt".getBytes(StandardCharsets.UTF_8);
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    sha.update(salt);
    String hash =
        "sha256$"
            + Base64.getEncoder().encodeToString(salt)
            + "$"
            + HexFormat.of().formatHex(sha.digest(password.getBytes(StandardCharsets.UTF_8)));
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account(login,password_hash,publisher) VALUES(?,?,'tencent')")) {
      ps.setString(1, login);
      ps.setString(2, hash);
      ps.executeUpdate();
    }
  }

  @SuppressWarnings("unchecked")
  private static int countCredentialsForAccount(
      LauncherApi api, String fieldName, String normalizedAccount) throws Exception {
    Field field = LauncherApi.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    Map<String, Object> map = (Map<String, Object>) field.get(api);
    int count = 0;
    for (Object cred : map.values()) {
      String norm =
          (String) cred.getClass().getDeclaredMethod("normalizedAccount").invoke(cred);
      if (normalizedAccount.toLowerCase(Locale.ROOT).equals(norm)) {
        count++;
      }
    }
    return count;
  }

  private static HttpResponse<String> post(HttpClient http, String url, String... kv)
      throws Exception {
    StringBuilder body = new StringBuilder();
    for (int i = 0; i < kv.length; i += 2) {
      if (i > 0) {
        body.append('&');
      }
      body.append(URLEncoder.encode(kv[i], StandardCharsets.UTF_8))
          .append('=')
          .append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
    }
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .header("X-JFZR-Control", CONTROL_SECRET)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
            .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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

  private static int findFreePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23343, 23342, 23341,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String name :
        List.of(
            "launcher.key",
            "launcher-test.db-wal",
            "launcher-test.db-shm",
            "launcher-test.db-journal",
            "launcher-test.db")) {
      Files.deleteIfExists(dir.resolve(name));
    }
    Files.deleteIfExists(dir);
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
