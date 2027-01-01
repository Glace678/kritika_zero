// 【模块职责】对抗验证登录名与数字 accountId 双键封禁核查、凭据全量清理与切线票据级联吊销。
// 【上游入口与下游输出】使用隔离临时 SQLite 库验证 LauncherAccounts、LauncherApi 与 LoginBusinessFrames。
// 【线程模型与不变量】所有用例在独立临时目录执行，结束时释放连接、服务与临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改双键封禁、凭据吊销或切线票据逻辑后须复跑本用例。
package org.jfzr.launcher;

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
import java.sql.Statement;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.LoginBusinessFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DualKeyBanAndRevocationRegression {
  private static int assertions;

  private DualKeyBanAndRevocationRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("DualKeyBanAndRevocationRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("dual-key-ban-regression-");
    Path dbPath = dir.resolve("dual-key-ban.db");
    Path keyFile = dir.resolve("launcher-control.key");
    String controlKey = "0123456789abcdef0123456789abcdef0123456789abcdef";
    Files.writeString(keyFile, controlKey, StandardCharsets.UTF_8);

    int port;
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port = socket.getLocalPort();
    }

    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    System.setProperty("jfzr.launcher.enabled", "true");

    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedDatabase(db);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);

      try (LauncherApi launcher = new LauncherApi(ctx, () -> {})) {
        String base = "http://127.0.0.1:" + port;
        HttpClient client = HttpClient.newHttpClient();

        testNumericAccountIdBanFullChain(ctx, db, launcher, client, base, controlKey);
        testDirectSqliteBanClearsAllCredentials(db, launcher, client, base, controlKey);
        testFairPlayListenerPurgesSwitchTickets(ctx, db);
        testReplyWithTicketConcurrentRevocationGuard(launcher, client, base, controlKey);
        testNormalUnbannedEndToEnd(ctx, launcher, client, base, controlKey);
      }

      System.out.println("DUAL_KEY_BAN_AND_REVOCATION_REGRESSION PASS assertions=" + assertions);
    } finally {
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      restoreProperty("jfzr.launcher.enabled", prevEnabled);
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(keyFile);
      Files.deleteIfExists(dir);
    }
  }

  private static void testNumericAccountIdBanFullChain(
      GameContext ctx,
      Database db,
      LauncherApi launcher,
      HttpClient client,
      String base,
      String controlKey)
      throws Exception {
    String login = "NumBanUser01";
    String password = "StrongPass#2026";
    registerAndVerify(client, base, controlKey, login, password);
    long accountId = lookupAccountId(db, login);
    check(accountId > 0L, "numeric ban target accountId > 0");

    String sessionToken = loginLauncher(client, base, controlKey, login, password);
    String oldTicket = requestTicket(client, base, controlKey, sessionToken);
    Map<String, ?> sessionsMap = inspectLauncherMap(launcher, "sessions");
    Map<String, ?> ticketsMap = inspectLauncherMap(launcher, "tickets");
    Map<String, ?> localLaunchesMap = inspectLauncherMap(launcher, "localLaunches");
    check(sessionsMap.containsKey(sessionToken), "session exists before numeric accountId ban");
    check(ticketsMap.containsKey(oldTicket), "ticket exists before numeric accountId ban");

    Session gwBeforeBan = new Session("num-ban-gw-before", null, Stage.GATEWAY);
    gwBeforeBan.account(login);
    byte[] preBanClaimBody =
        extractSwitchClaimBody(ctx.loginFrames().allowSwitchChannel(gwBeforeBan).body());

    long banId;
    try (Connection conn = db.open()) {
      banId =
          FairPlayBanStore.ban(
              conn, "ACCOUNT", Long.toString(accountId), 3600, "numeric_id_ban", "gm");
    }
    try {
      // 1. LauncherAccounts.authenticateDetailed must return ACCOUNT_BANNED for right password
      //    and INVALID_CREDENTIALS for wrong password.
      LauncherAccounts accounts = new LauncherAccounts(db);
      LauncherAccounts.AuthOutcome wrongOutcome = accounts.authenticateDetailed(login, "WrongPass#1");
      check(
          wrongOutcome.status() == LauncherAccounts.AuthStatus.INVALID_CREDENTIALS,
          "wrong password returns INVALID_CREDENTIALS even when numeric accountId banned");
      LauncherAccounts.AuthOutcome rightOutcome = accounts.authenticateDetailed(login, password);
      check(
          rightOutcome.status() == LauncherAccounts.AuthStatus.ACCOUNT_BANNED,
          "right password returns ACCOUNT_BANNED when numeric accountId banned");

      // 2. LauncherApi /api/ticket must return 403 and clean up session/ticket/localLaunches.
      HttpResponse<String> ticketRes =
          postLauncher(client, base + "/api/ticket", controlKey, form("session", sessionToken));
      check(
          ticketRes.statusCode() == 403,
          "numeric accountId ban /api/ticket returns 403, got " + ticketRes.statusCode());
      check(!sessionsMap.containsKey(sessionToken), "numeric ban /api/ticket evicted session");
      check(!ticketsMap.containsKey(oldTicket), "numeric ban /api/ticket evicted old ticket");
      check(
          !localLaunchesMap.containsKey(login.toLowerCase(java.util.Locale.ROOT)),
          "numeric ban /api/ticket evicted localLaunches");
      check(!LauncherApi.accept(login, oldTicket), "old ticket rejected by LauncherApi.accept");

      // 3. LoginBusinessFrames.resolveActiveAccount returns null.
      Session gwCheck = new Session("num-ban-gw-check", null, Stage.GATEWAY);
      gwCheck.account(login);
      check(
          ctx.loginFrames().resolveActiveAccount(gwCheck) == null,
          "resolveActiveAccount returns null when numeric accountId banned");

      // 4. LoginBusinessFrames.allowSwitchChannel throws IllegalArgumentException and revokes session.
      boolean threw = false;
      try {
        ctx.loginFrames().allowSwitchChannel(gwCheck);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      check(threw, "allowSwitchChannel throws IllegalArgumentException when numeric accountId banned");
      check(gwCheck.isRevoked(), "allowSwitchChannel revokes session on numeric accountId ban");

      // 5. LoginBusinessFrames.claimSwitch returns false for pre-ban ticket.
      Session gameSession = new Session("num-ban-game", null, Stage.GAME);
      check(
          !ctx.loginFrames().claimSwitch(gameSession, preBanClaimBody),
          "claimSwitch returns false when numeric accountId banned");
      check(gameSession.account().isEmpty(), "claimSwitch leaves gameSession.account empty");
    } finally {
      try (Connection conn = db.open()) {
        FairPlayBanStore.unban(conn, banId, "test_cleanup");
      }
    }
  }

  private static void testDirectSqliteBanClearsAllCredentials(
      Database db,
      LauncherApi launcher,
      HttpClient client,
      String base,
      String controlKey)
      throws Exception {
    String password = "StrongPass#2026";
    Map<String, ?> sessionsMap = inspectLauncherMap(launcher, "sessions");
    Map<String, ?> ticketsMap = inspectLauncherMap(launcher, "tickets");
    Map<String, ?> localLaunchesMap = inspectLauncherMap(launcher, "localLaunches");

    // Control account that must remain unaffected.
    String bystander = "BystanderUser01";
    registerAndVerify(client, base, controlKey, bystander, password);
    String bystanderSession = loginLauncher(client, base, controlKey, bystander, password);
    String bystanderTicket = requestTicket(client, base, controlKey, bystanderSession);

    // 2a. Direct SQLite insert by login name (was previously bypassing revokeAccountCredentials at L834).
    String loginBanUser = "DirectSqlLoginBan01";
    registerAndVerify(client, base, controlKey, loginBanUser, password);
    String s1 = loginLauncher(client, base, controlKey, loginBanUser, password);
    String t1 = requestTicket(client, base, controlKey, s1);
    try (Connection conn = db.open()) {
      insertDirectBan(conn, loginBanUser.toLowerCase(java.util.Locale.ROOT), "direct_sql_login");
    }
    check(sessionsMap.containsKey(s1) && ticketsMap.containsKey(t1), "pre-check credentials present (login)");
    HttpResponse<String> res1 =
        postLauncher(client, base + "/api/ticket", controlKey, form("session", s1));
    check(res1.statusCode() == 403, "direct SQL login ban /api/ticket returns 403, got " + res1.statusCode());
    check(!sessionsMap.containsKey(s1), "direct SQL login ban cleared session");
    check(!ticketsMap.containsKey(t1), "direct SQL login ban cleared historical ticket");
    check(
        !localLaunchesMap.containsKey(loginBanUser.toLowerCase(java.util.Locale.ROOT)),
        "direct SQL login ban cleared localLaunches");

    // 2b. Direct SQLite insert by numeric accountId.
    String idBanUser = "DirectSqlIdBan01";
    registerAndVerify(client, base, controlKey, idBanUser, password);
    long idBanAccountId = lookupAccountId(db, idBanUser);
    String s2 = loginLauncher(client, base, controlKey, idBanUser, password);
    String t2 = requestTicket(client, base, controlKey, s2);
    try (Connection conn = db.open()) {
      insertDirectBan(conn, Long.toString(idBanAccountId), "direct_sql_id");
    }
    check(sessionsMap.containsKey(s2) && ticketsMap.containsKey(t2), "pre-check credentials present (id)");
    HttpResponse<String> res2 =
        postLauncher(client, base + "/api/ticket", controlKey, form("session", s2));
    check(res2.statusCode() == 403, "direct SQL numeric id ban /api/ticket returns 403, got " + res2.statusCode());
    check(!sessionsMap.containsKey(s2), "direct SQL numeric id ban cleared session");
    check(!ticketsMap.containsKey(t2), "direct SQL numeric id ban cleared historical ticket");
    check(
        !localLaunchesMap.containsKey(idBanUser.toLowerCase(java.util.Locale.ROOT)),
        "direct SQL numeric id ban cleared localLaunches");

    // Bystander remains intact.
    check(sessionsMap.containsKey(bystanderSession), "bystander session unaffected");
    check(ticketsMap.containsKey(bystanderTicket), "bystander ticket unaffected");
  }

  private static void testFairPlayListenerPurgesSwitchTickets(GameContext ctx, Database db)
      throws Exception {
    LoginBusinessFrames frames = ctx.loginFrames();
    String loginA = "ListenerByLogin01";
    String loginB = "ListenerById01";
    long idA = insertRawAccount(db, loginA);
    long idB = insertRawAccount(db, loginB);
    check(idA > 0L && idB > 0L, "listener test accounts created");

    // 3a. Ban by login name immediately purges switch ticket in AccountRegistry.
    Session gwA = new Session("listener-a-gw", null, Stage.GATEWAY);
    gwA.account(loginA);
    byte[] claimBodyA = extractSwitchClaimBody(frames.allowSwitchChannel(gwA).body());
    long banIdA;
    try (Connection conn = db.open()) {
      banIdA = FairPlayBanStore.ban(conn, "ACCOUNT", loginA, 3600, "listener_login", "gm");
    }
    // Even if unbanned immediately, the ticket must ALREADY be purged from AccountRegistry!
    check(
        frames.revokeSwitchTickets(loginA) == 0,
        "FairPlayBanStore.ban by login immediately cleared pending switch ticket");
    try (Connection conn = db.open()) {
      FairPlayBanStore.unban(conn, banIdA, "test_cleanup");
    }
    Session gameA = new Session("listener-a-game", null, Stage.GAME);
    check(
        !frames.claimSwitch(gameA, claimBodyA),
        "purged switch ticket (login ban) cannot be claimed even after unban");

    // 3b. Ban by numeric accountId immediately purges switch ticket in AccountRegistry.
    Session gwB = new Session("listener-b-gw", null, Stage.GATEWAY);
    gwB.account(loginB);
    byte[] claimBodyB = extractSwitchClaimBody(frames.allowSwitchChannel(gwB).body());
    long banIdB;
    try (Connection conn = db.open()) {
      banIdB =
          FairPlayBanStore.ban(conn, "ACCOUNT", Long.toString(idB), 3600, "listener_id", "gm");
    }
    check(
        frames.revokeSwitchTickets(loginB) == 0,
        "FairPlayBanStore.ban by numeric accountId immediately cleared pending switch ticket");
    try (Connection conn = db.open()) {
      FairPlayBanStore.unban(conn, banIdB, "test_cleanup");
    }
    Session gameB = new Session("listener-b-game", null, Stage.GAME);
    check(
        !frames.claimSwitch(gameB, claimBodyB),
        "purged switch ticket (numeric id ban) cannot be claimed even after unban");
  }

  private static void testReplyWithTicketConcurrentRevocationGuard(
      LauncherApi launcher, HttpClient client, String base, String controlKey) throws Exception {
    String login = "ConcurrentGuardUser01";
    String password = "StrongPass#2026";
    registerAndVerify(client, base, controlKey, login, password);
    String sessionToken = loginLauncher(client, base, controlKey, login, password);

    Map<String, ?> sessionsMap = inspectLauncherMap(launcher, "sessions");
    Map<String, ?> ticketsMap = inspectLauncherMap(launcher, "tickets");
    Map<String, ?> localLaunchesMap = inspectLauncherMap(launcher, "localLaunches");
    Object capturedCredential = sessionsMap.get(sessionToken);
    check(capturedCredential != null, "captured credential before concurrent logout");

    // Simulate concurrent /api/logout after accountsEnabled() succeeded, right before issueTicket().
    HttpResponse<String> logoutRes =
        postLauncher(client, base + "/api/logout", controlKey, form("session", sessionToken));
    check(logoutRes.statusCode() == 200, "logout returns 200");
    check(!sessionsMap.containsKey(sessionToken), "session removed by logout");

    Class<?> credClass = capturedCredential.getClass();
    Method issueTicket =
        LauncherApi.class.getDeclaredMethod("issueTicket", String.class, credClass);
    issueTicket.setAccessible(true);
    Object issued = issueTicket.invoke(launcher, sessionToken, capturedCredential);
    check(issued == null, "issueTicket returns null when session was concurrently revoked");
    check(
        !localLaunchesMap.containsKey(login.toLowerCase(java.util.Locale.ROOT)),
        "no stale ticket inserted into localLaunches after concurrent logout");

    HttpResponse<String> afterLogoutTicket =
        postLauncher(client, base + "/api/ticket", controlKey, form("session", sessionToken));
    check(
        afterLogoutTicket.statusCode() == 401,
        "/api/ticket after logout returns 401, got " + afterLogoutTicket.statusCode());
    check(
        !ticketsMap.containsValue(capturedCredential),
        "no ticket leaked into tickets map after logout");
  }

  private static void testNormalUnbannedEndToEnd(
      GameContext ctx, LauncherApi launcher, HttpClient client, String base, String controlKey)
      throws Exception {
    String login = "NormalFlowUser01";
    String password = "StrongPass#2026";
    registerAndVerify(client, base, controlKey, login, password);

    LauncherAccounts accounts = new LauncherAccounts(ctx.database());
    LauncherAccounts.AuthOutcome auth = accounts.authenticateDetailed(login, password);
    check(auth.authenticated(), "unbanned account authenticates OK");

    String sessionToken = loginLauncher(client, base, controlKey, login, password);
    String ticket = requestTicket(client, base, controlKey, sessionToken);
    check(LauncherApi.accept(login, ticket), "unbanned launcher ticket accepted");

    Session gw = new Session("normal-gw", null, Stage.GATEWAY);
    gw.account(login);
    check(ctx.loginFrames().resolveActiveAccount(gw) != null, "unbanned resolveActiveAccount non-null");
    Packet allow = ctx.loginFrames().allowSwitchChannel(gw);
    byte[] claimBody = extractSwitchClaimBody(allow.body());

    Session game = new Session("normal-game", null, Stage.GAME);
    check(ctx.loginFrames().claimSwitch(game, claimBody), "unbanned claimSwitch returns true");
    check(login.equals(game.account()), "unbanned game session account bound");
    check(game.accountId() > 0L, "unbanned game session accountId bound");
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_channel("
              + "number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER,"
              + " capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER,"
              + " property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config("
              + "key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL DEFAULT 'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT OR IGNORE INTO login_channel VALUES("
              + "1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      st.execute(
          "INSERT OR IGNORE INTO login_protocol_config(key,value,evidence) VALUES"
              + "('default.channel.id','local-game','test'),"
              + "('world.id','local-world','test'),"
              + "('payments.url','','test'),"
              + "('portal.id','','test'),"
              + "('gateway.channel.id','local-login','test'),"
              + "('period.event.elapsed.day','0','test')");
      FairPlayBanStore.ensureSchema(conn);
    }
  }

  private static long insertRawAccount(Database db, String login) throws Exception {
    String hash = LauncherAccounts.hash("StrongPass#2026");
    try (Connection conn = db.open();
        PreparedStatement ins =
            conn.prepareStatement(
                "INSERT INTO account(login,password_hash,publisher,banned,cash_point)"
                    + " VALUES(?,?,'tencent',0,0)")) {
      ins.setString(1, login);
      ins.setString(2, hash);
      ins.executeUpdate();
    }
    return lookupAccountId(db, login);
  }

  private static void insertDirectBan(Connection conn, String targetValue, String reason)
      throws Exception {
    try (PreparedStatement ins =
        conn.prepareStatement(
            "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)"
                + " VALUES(1,0,'ACCOUNT',?,?, 'ops_sql', 1)")) {
      ins.setString(1, targetValue);
      ins.setString(2, reason);
      ins.executeUpdate();
    }
  }

  private static long lookupAccountId(Database db, String login) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT id FROM account WHERE LOWER(login)=LOWER(?)")) {
      ps.setString(1, login);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void registerAndVerify(
      HttpClient client, String base, String controlKey, String login, String password)
      throws Exception {
    HttpResponse<String> res =
        postLauncher(
            client, base + "/api/register", controlKey, form("account", login, "password", password));
    check(res.statusCode() == 200, "register " + login + " returns 200, got " + res.statusCode());
  }

  private static String loginLauncher(
      HttpClient client, String base, String controlKey, String login, String password)
      throws Exception {
    HttpResponse<String> res =
        postLauncher(
            client, base + "/api/login", controlKey, form("account", login, "password", password));
    check(res.statusCode() == 200, "login " + login + " returns 200, got " + res.statusCode());
    String session = extractJsonString(res.body(), "session");
    check(session != null && !session.isEmpty(), "login returned non-empty session");
    return session;
  }

  private static String requestTicket(
      HttpClient client, String base, String controlKey, String sessionToken) throws Exception {
    HttpResponse<String> res =
        postLauncher(client, base + "/api/ticket", controlKey, form("session", sessionToken));
    check(res.statusCode() == 200, "/api/ticket returns 200, got " + res.statusCode());
    String ticket = extractJsonString(res.body(), "ticket");
    check(ticket != null && !ticket.isEmpty(), "/api/ticket returned non-empty ticket");
    return ticket;
  }

  private static HttpResponse<String> postLauncher(
      HttpClient client, String url, String controlKey, String body) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-JFZR-Control", controlKey)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, ?> inspectLauncherMap(LauncherApi launcher, String fieldName)
      throws Exception {
    Field field = LauncherApi.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Map<String, ?>) field.get(launcher);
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

  private static byte[] extractSwitchClaimBody(byte[] allowBody) {
    PacketReader reader = new PacketReader(allowBody);
    reader.u32();
    String channelId = readWide(reader);
    String accountId = readWide(reader);
    String sessionKey = readWide(reader);
    PacketWriter writer = new PacketWriter();
    writeWide(writer, channelId);
    writeWide(writer, accountId);
    writeWide(writer, sessionKey);
    return writer.toByteArray();
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWide(PacketWriter writer, String text) {
    byte[] raw = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(raw);
    writer.u16(0);
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
