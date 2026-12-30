// 【模块职责】验证账号登录名大小写规范化与内存/SQL 索引归一化，拦截顶号绕过、凭证池耗尽与认证分裂。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与本地临时端口启动器验证完整登录与切线链路。
// 【线程模型与不变量】同账号任意大小写变体在注册表、会话管理与启动器内共享唯一身份，测试结束彻底清理资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离临时目录运行，不触碰真实存档；修改登录/切线/启动器鉴权后须复跑。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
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
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class AccountCaseCanonicalizationRegression {
  private static final int OP_LOGON = 28971;
  private static int checks;

  private AccountCaseCanonicalizationRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    System.clearProperty("jfzr.launcher.enabled");
    System.clearProperty(GatewayHandler.ALLOW_TEST_AUTO_CREATE_PROP);
    Path dir = Files.createTempDirectory("account-case-canonical-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      testProbe1AAccountRegistryPerAccountQuota();
      testProbe1BAccountRegistryPoolExhaustionBlocked();
      testProbe1CSessionManagerCaseEviction();
      testGatewayHandleLogOnCanonicalizesAccount(ctx);
      testSwitchChannelTakeoverAndCharacterDaoCompat(ctx);
      testProbe3CAuthenticatedAccountCaseInsensitive(ctx);
      testLauncherCanonicalLoginAndCaseInsensitiveTickets(ctx, dir);
      System.out.println("PASS AccountCaseCanonicalizationRegression checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testProbe1AAccountRegistryPerAccountQuota() {
    AccountRegistry registry = new AccountRegistry(Duration.ofMinutes(2), 16, System::nanoTime);
    String t1 = registry.issue("CH_01", "AlicePlayer01");
    String t2 = registry.issue("CH_01", "aliceplayer01");
    String t3 = registry.issue("CH_01", "ALICEPLAYER01");
    check(!registry.claim("CH_01", "AlicePlayer01", t1), "PROBE-1A: t1 evicted by case variant");
    check(!registry.claim("CH_01", "aliceplayer01", t2), "PROBE-1A: t2 evicted by case variant");
    check(registry.claim("CH_01", "aLiCePlAyEr01", t3), "PROBE-1A: latest ticket claimable by any case");
    check(!registry.claim("CH_01", "ALICEPLAYER01", t3), "PROBE-1A: claimed ticket cannot be replayed");
  }

  private static void testProbe1BAccountRegistryPoolExhaustionBlocked() {
    AccountRegistry registry = new AccountRegistry(Duration.ofMinutes(2), 16, System::nanoTime);
    String base = "aliceplayer01";
    String lastToken = null;
    for (int mask = 0; mask < 32; mask++) {
      String variant = applyCaseMask(base, mask);
      lastToken = registry.issue("CH_01", variant);
    }
    String innocentToken = registry.issue("CH_01", "BobPlayer02");
    check(innocentToken != null && innocentToken.length() == 36,
        "PROBE-1B: innocent player still gets ticket when attacker cycles 32 case variants");
    check(registry.claim("CH_01", "bobplayer02", innocentToken),
        "PROBE-1B: innocent player claims switch ticket");
    check(registry.claim("CH_01", "AlicePlayer01", lastToken),
        "PROBE-1B: attacker retains only 1 latest slot");
  }

  private static void testProbe1CSessionManagerCaseEviction() {
    SessionManager manager = new SessionManager();
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    try {
      Session s1 = new Session("sm-1", ch1, Stage.GAME);
      s1.account("AlicePlayer01");
      Session s2 = new Session("sm-2", ch2, Stage.GAME);
      s2.account("aliceplayer01");
      manager.add(s1);
      manager.add(s2);

      check(manager.claimAccountOwnership(s1) == null, "PROBE-1C: s1 becomes initial owner");
      check(manager.isActiveAccountOwner(s1), "PROBE-1C: s1 is active owner");
      check(manager.activeAccountOwner("ALICEPLAYER01") == s1,
          "PROBE-1C: activeAccountOwner lookup is case-insensitive");

      Session displaced = manager.claimAccountOwnership(s2);
      check(displaced == s1, "PROBE-1C: lowercase s2 displaces mixed-case s1");
      check(!manager.isActiveAccountOwner(s1), "PROBE-1C: s1 is no longer active owner");
      check(manager.isActiveAccountOwner(s2), "PROBE-1C: s2 is sole active owner");
      check(manager.activeAccountOwner("AlicePlayer01") == s2,
          "PROBE-1C: activeAccountOwner points to s2 regardless of case");
      check(!manager.releaseAccountOwnership(s1),
          "PROBE-1C: stale s1 release does not clear s2 ownership");
      check(manager.isActiveAccountOwner(s2), "PROBE-1C: s2 remains owner after stale s1 release");

      manager.remove(s1);
      check(manager.activeAccountOwner("AlicePlayer01") == s2,
          "PROBE-1C: removing s1 preserves s2 ownership");
      manager.remove(s2);
      check(manager.activeAccountOwner("AlicePlayer01") == null,
          "PROBE-1C: removing s2 clears ownership");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testGatewayHandleLogOnCanonicalizesAccount(GameContext ctx) throws Exception {
    String canonical = "AlicePlayer01";
    String password = "StrongPassword1!";
    long dbAccountId = ctx.accounts().findOrCreate(canonical, password).id();
    GatewayHandler gateway = new GatewayHandler(ctx);

    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    var chBanned = new EmbeddedChannel();
    try {
      Session sLower = new Session("gw-lower", ch1, Stage.GATEWAY);
      gateway.onPacket(sLower, buildLogOnPacket("aliceplayer01", password));
      check(!sLower.isRevoked() && ch1.isOpen(), "Gateway accepts lowercase login for AlicePlayer01");
      check(canonical.equals(sLower.account()),
          "Gateway binds canonical DB login AlicePlayer01 instead of aliceplayer01");
      check(sLower.accountId() == dbAccountId, "Gateway binds matching DB accountId");
      drainOutbound(ch1);

      Session sUpper = new Session("gw-upper", ch2, Stage.GATEWAY);
      gateway.onPacket(sUpper, buildLogOnPacket("ALICEPLAYER01", password));
      check(!sUpper.isRevoked() && ch2.isOpen(), "Gateway accepts uppercase login for AlicePlayer01");
      check(canonical.equals(sUpper.account()),
          "Gateway binds canonical DB login AlicePlayer01 instead of ALICEPLAYER01");
      drainOutbound(ch2);

      long banId;
      try (Connection conn = ctx.database().open()) {
        banId = FairPlayBanStore.ban(conn, "ACCOUNT", canonical, 3600L, "case_ban_test", "gm");
      }
      try {
        Session sBanned = new Session("gw-banned", chBanned, Stage.GATEWAY);
        gateway.onPacket(sBanned, buildLogOnPacket("aliceplayer01", password));
        check(sBanned.isRevoked() && !chBanned.isOpen(),
            "FairPlay ban on canonical AlicePlayer01 rejects lowercase aliceplayer01");
      } finally {
        try (Connection conn = ctx.database().open()) {
          FairPlayBanStore.unban(conn, banId, "gm");
        }
      }
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      chBanned.finishAndReleaseAll();
    }
  }

  private static void testSwitchChannelTakeoverAndCharacterDaoCompat(GameContext ctx)
      throws Exception {
    String canonical = "AlicePlayer01";
    long accId = ctx.accounts().findOrCreate(canonical, "StrongPassword1!").id();
    CharacterDao.Character hero = ctx.characters().create(accId, 0, "AliceHero", 1);
    GameHandler game = new GameHandler(ctx);

    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    try {
      Session s1 = new Session("sw-1", ch1, Stage.GAME);
      ctx.sessions().add(s1);
      game.onPacket(s1, issueSwitchPacket(ctx, canonical, canonical));
      check(!s1.isRevoked() && ch1.isOpen(), "s1 active after canonical switch");
      check(canonical.equals(s1.account()), "s1 bound to canonical AlicePlayer01");
      check(ctx.characters().listByLogin(s1.account()).size() == 1,
          "CharacterDao.listByLogin works for s1");
      drainOutbound(ch1);

      Session s2 = new Session("sw-2", ch2, Stage.GAME);
      ctx.sessions().add(s2);
      game.onPacket(s2, issueSwitchPacket(ctx, "aliceplayer01", "ALICEPLAYER01"));
      check(s1.isRevoked() && !ch1.isOpen(),
          "lowercase/uppercase switch evicts and closes existing AlicePlayer01 game session");
      check(!s2.isRevoked() && ch2.isOpen(), "s2 active after takeover");
      check(canonical.equals(s2.account()),
          "claimSwitch binds canonical AlicePlayer01 instead of client ALICEPLAYER01");
      check(s2.accountId() == accId, "claimSwitch binds matching accountId");
      check(ctx.sessions().isActiveAccountOwner(s2) && !ctx.sessions().isActiveAccountOwner(s1),
          "SessionManager enforces single owner across case variants");
      check(game.activeGameSession(canonical) == s2,
          "GameHandler activeGameSessions points to s2 under canonical key");
      List<CharacterDao.Character> chars = ctx.characters().listByLogin(s2.account());
      check(chars.size() == 1 && hero.name().equals(chars.get(0).name()),
          "CharacterDao.listByLogin returns AliceHero after lowercase switch");
      drainOutbound(ch2);

      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      game.onDisconnect(s2);
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testProbe3CAuthenticatedAccountCaseInsensitive(GameContext ctx)
      throws Exception {
    String canonical = "AlicePlayer01";
    ctx.accounts().findOrCreate(canonical, "StrongPassword1!");
    var ch = new EmbeddedChannel();
    try {
      Session lowerSession = new Session("opt-lower", ch, Stage.GATEWAY);
      lowerSession.account("aliceplayer01");
      Packet optionReply = ctx.loginFrames().byIndex(lowerSession, 15);
      check(optionReply != null && optionReply.opcode() == 0x0867,
          "PROBE-3C: authenticatedAccount accepts lowercase session for AlicePlayer01");

      String bannedName = "BannedCaseUser";
      ctx.accounts().findOrCreate(bannedName, "StrongPassword1!");
      try (Connection conn = ctx.database().open();
          Statement st = conn.createStatement()) {
        st.execute("UPDATE account SET banned=1 WHERE login='" + bannedName + "'");
      }
      Session bannedSession = new Session("opt-banned", ch, Stage.GATEWAY);
      bannedSession.account("bannedcaseuser");
      boolean rejected = false;
      try {
        ctx.loginFrames().byIndex(bannedSession, 15);
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      check(rejected, "PROBE-3C: banned account rejected regardless of case");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testLauncherCanonicalLoginAndCaseInsensitiveTickets(
      GameContext ctx, Path dir) throws Exception {
    String canonical = "AlicePlayer01";
    String password = "StrongPassword1!";
    LauncherAccounts launcherAccounts = new LauncherAccounts(ctx.database());
    check(canonical.equals(launcherAccounts.authenticateCanonical("aliceplayer01", password)),
        "LauncherAccounts.authenticateCanonical returns canonical AlicePlayer01");
    check(launcherAccounts.authenticate("ALICEPLAYER01", password),
        "LauncherAccounts.authenticate stays compatible");

    String controlKey = "k".repeat(48);
    Path keyFile = dir.resolve("launcher.key");
    Files.writeString(keyFile, controlKey, StandardCharsets.UTF_8);
    int port = findFreePort();
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    try (LauncherApi ignored = new LauncherApi(ctx)) {
      HttpClient client = HttpClient.newHttpClient();
      HttpResponse<String> loginRes =
          postForm(
              client,
              port,
              controlKey,
              "/api/login",
              "account=aliceplayer01&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8));
      check(loginRes.statusCode() == 200, "Launcher /api/login succeeds with lowercase variant");
      check(canonical.equals(jsonString(loginRes.body(), "account")),
          "Launcher /api/login returns canonical account AlicePlayer01");
      String sessionToken = jsonString(loginRes.body(), "session");
      check(sessionToken != null && !sessionToken.isEmpty(), "Launcher /api/login issued session");

      HttpResponse<String> ticketRes1 =
          postForm(client, port, controlKey, "/api/ticket", "session=" + sessionToken);
      check(ticketRes1.statusCode() == 200, "Launcher /api/ticket succeeds via LOWER(login)");
      String ticket1 = jsonString(ticketRes1.body(), "ticket");
      check(LauncherApi.accept("ALICEPLAYER01", ticket1),
          "LauncherApi.accept validates ticket across case variants");
      check(!LauncherApi.accept("AlicePlayer01", ticket1),
          "LauncherApi.accept rejects replayed ticket");

      HttpResponse<String> ticketRes2 =
          postForm(client, port, controlKey, "/api/ticket", "session=" + sessionToken);
      check(ticketRes2.statusCode() == 200, "Second Launcher /api/ticket succeeds");
      check(LauncherApi.acceptNativeLogon("aliceplayer01", "", true),
          "LauncherApi.acceptNativeLogon resolves localLaunches across case variants");
    } finally {
      System.clearProperty("jfzr.launcher.key");
      System.clearProperty("jfzr.launcher.port");
    }
  }

  private static HttpResponse<String> postForm(
      HttpClient client, int port, String controlKey, String path, String body) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("X-JFZR-Control", controlKey)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private static String jsonString(String json, String field) {
    Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\":\"([^\"]*)\"").matcher(json);
    return m.find() ? m.group(1) : null;
  }

  private static int findFreePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static String applyCaseMask(String base, int mask) {
    StringBuilder sb = new StringBuilder(base.length());
    for (int i = 0; i < base.length(); i++) {
      char c = base.charAt(i);
      if (i < 10 && ((mask >> i) & 1) == 1 && Character.isLetter(c)) {
        sb.append(Character.toUpperCase(c));
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  private static Packet buildLogOnPacket(String account, String loginKey) {
    PacketWriter w = new PacketWriter();
    writeWide(w, account);
    writeWide(w, "");
    writeNarrow(w, loginKey);
    w.u8(0);
    w.u8(0);
    writeNarrow(w, "");
    return new Packet(OP_LOGON, w.toByteArray());
  }

  private static Packet issueSwitchPacket(
      GameContext ctx, String issueAccount, String claimAccount) {
    var gatewayChannel = new EmbeddedChannel();
    try {
      Session gatewaySession = new Session("gw-sw-" + issueAccount, gatewayChannel, Stage.GATEWAY);
      gatewaySession.account(issueAccount);
      Packet allow = ctx.loginFrames().allowSwitchChannel(gatewaySession);
      PacketReader reader = new PacketReader(allow.body());
      reader.u32();
      String channelId = readWide(reader);
      readWide(reader);
      String sessionKey = readWide(reader);
      PacketWriter writer = new PacketWriter();
      writeWide(writer, channelId);
      writeWide(writer, claimAccount);
      writeWide(writer, sessionKey);
      return new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, writer.toByteArray());
    } finally {
      gatewayChannel.finishAndReleaseAll();
    }
  }

  private static String readWide(PacketReader reader) {
    int count = reader.u16();
    byte[] raw = reader.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeWide(PacketWriter writer, String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    writer.u16(text.length() + 1);
    writer.bytes(utf16);
    writer.u16(0);
  }

  private static void writeNarrow(PacketWriter writer, String text) {
    byte[] raw = text.getBytes(StandardCharsets.ISO_8859_1);
    writer.u16(raw.length + 1);
    writer.bytes(raw);
    writer.u8(0);
  }

  private static int drainOutbound(EmbeddedChannel channel) {
    channel.runPendingTasks();
    int count = 0;
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
      count++;
    }
    return count;
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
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

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open();
        Statement s = c.createStatement()) {
      s.execute(
          "CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY,"
              + " title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER,"
              + " max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER,"
              + " crowded_high INTEGER)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY,"
              + " value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY,"
              + " premium_slots INTEGER NOT NULL DEFAULT 0,"
              + " kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0,"
              + " is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT,"
              + " returnee_grade INTEGER NOT NULL DEFAULT 0,"
              + " yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0,"
              + " return_attend_count INTEGER NOT NULL DEFAULT 0,"
              + " returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0,"
              + " leave_days INTEGER NOT NULL DEFAULT 0)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL,"
              + " package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(account_id,package_id))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS account_protocol_option(account_id INTEGER PRIMARY KEY"
              + " REFERENCES account(id), json_value TEXT NOT NULL,"
              + " input_command_reset INTEGER NOT NULL DEFAULT 0,"
              + " source TEXT NOT NULL, updated_at TEXT NOT NULL DEFAULT (datetime('now')))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS input_command_default(ordinal INTEGER PRIMARY KEY,"
              + " command_name TEXT NOT NULL, key_name TEXT NOT NULL, key_state TEXT NOT NULL,"
              + " active_state TEXT NOT NULL, with_key TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1)");
      s.execute(
          "INSERT OR IGNORE INTO input_command_default VALUES(1,'Attack','Z','DOWN','NORMAL','',1)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state(account_id INTEGER PRIMARY"
              + " KEY, is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))");
      s.execute(
          "INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute(
          "INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),"
              + "('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),"
              + "('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String f :
        new ArrayList<>(
            List.of("launcher.key", "test.db-wal", "test.db-shm", "test.db-journal", "test.db"))) {
      Files.deleteIfExists(dir.resolve(f));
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
