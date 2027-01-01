// 【模块职责】验证网关切线签票后立即吊销关闭连接、拦截后续帧，以及启动器票据核销下沉至异步鉴权的防丢票与模式一致语义。
// 【上游入口与下游输出】在隔离临时 SQLite 库、EmbeddedChannel 与本机临时端口 LauncherApi 上驱动真实 GatewayHandler 与 GameHandler。
// 【线程模型与不变量】所有异步鉴权回调在 EmbeddedChannel 事件循环上显式推进，确保无竞态假阴性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GatewayHandler 或 GatewayBusinessRequests 后复跑本回归。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.LoginRateLimiter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GatewaySwitchRevokeAndAsyncTicketRegression {
  private static final int OP_LOGON = 28971;
  private static final int OP_ACCOUNT_OPTION = 2151; // 0x0867
  private static final int OP_REQUEST_SWITCH_CHANNEL = 4761; // 0x1299
  private static final int OP_ALLOW_SWITCH_CHANNEL = 28780; // 0x706C

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path tempDir = Files.createTempDirectory("gw-switch-async-ticket-");
    try {
      Path dbPath = tempDir.resolve("gw-regression.db");
      ServerConfig config =
          new ServerConfig(
              "127.0.0.1",
              23333,
              23332,
              23331,
              dbPath.toString(),
              tempDir.toString(),
              ServerConfig.FrameMode.FRAMED,
              4096,
              "TestWorld",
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
              SoloBalance.VANILLA);
      try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        db.applySchema();
        seedLoginTables(db);
        LauncherAccounts accounts = new LauncherAccounts(db);
        accounts.register("SwitchUser01", "StrongPass#2026");
        accounts.register("TicketUser01", "StrongPass#2026");
        accounts.register("QueueUser01", "StrongPass#2026");

        Constructor<GameContext> ctor =
            GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext ctx = ctor.newInstance(config, db)) {
          testSwitchChannelRevokesClosesAndBlocksSubsequentPackets(ctx);
          testLauncherActiveWithDisabledFlagAndReplayBlocked(ctx, tempDir);
          testQueueFullAndInFlightDedupDoNotConsumeTicket(ctx, tempDir);
          testLauncherEnabledWithoutActiveApiRejectsLogon(ctx);
        }
      }
      System.out.println("PASS: GatewaySwitchRevokeAndAsyncTicketRegression");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void seedLoginTables(Database db) throws Exception {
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
          "CREATE TABLE IF NOT EXISTS account_login_profile("
              + "account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0,"
              + " kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0,"
              + " is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT,"
              + " returnee_grade INTEGER NOT NULL DEFAULT 0,"
              + " yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0,"
              + " return_attend_count INTEGER NOT NULL DEFAULT 0,"
              + " returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0,"
              + " returnee_first_join_day TEXT, returnee_last_login_day TEXT,"
              + " returnee_previous_login_day TEXT, returnee_last_fatigue_reset_day TEXT,"
              + " returnee_previous_logout_at TEXT, returnee_qualified_at TEXT,"
              + " returnee_expire_at TEXT, returnee_policy_id TEXT,"
              + " returnee_granted_cycle INTEGER NOT NULL DEFAULT 0,"
              + " leave_days INTEGER NOT NULL DEFAULT 0,"
              + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_item_package_fever("
              + "account_id INTEGER NOT NULL, package_id INTEGER NOT NULL,"
              + " point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_protocol_option("
              + "account_id INTEGER PRIMARY KEY REFERENCES account(id),"
              + " json_value TEXT NOT NULL, input_command_reset INTEGER NOT NULL DEFAULT 0,"
              + " source TEXT NOT NULL, updated_at TEXT NOT NULL DEFAULT (datetime('now')))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY, is_configured INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS input_command_default("
              + "ordinal INTEGER PRIMARY KEY, active_state TEXT, key_name TEXT,"
              + " command_name TEXT, key_state TEXT, with_key TEXT, enabled INTEGER DEFAULT 1)");
      st.execute(
          "INSERT OR IGNORE INTO input_command_default VALUES(1,'ALL','W','MOVE_UP','DOWN','',1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ChannelProperty("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, LevelRanges TEXT,"
              + " RegionIds TEXT, XpFactor TEXT, SwitchingVillageId TEXT, EnterLevel TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ChannelProperty(Id,LevelRanges,RegionIds,XpFactor,SwitchingVillageId,EnterLevel)"
              + " VALUES('prop','(1,70)','','1.0','','1')");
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
    }
  }

  private static void testSwitchChannelRevokesClosesAndBlocksSubsequentPackets(GameContext ctx)
      throws Exception {
    String prevLauncherEnabled = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.launcher.enabled", "false");
    try (GatewayHandler gateway = new GatewayHandler(ctx)) {
      GameHandler game = new GameHandler(ctx);
      EmbeddedChannel gwCh = new EmbeddedChannel();
      EmbeddedChannel gameCh = new EmbeddedChannel();
      Session gwSession = new Session("gw-switch-1", gwCh, Stage.GATEWAY);
      Session gameSession = new Session("game-switch-1", gameCh, Stage.GAME);
      ctx.sessions().add(gwSession);
      ctx.sessions().add(gameSession);
      try {
        gateway.onPacket(gwSession, buildLogonPacket("SwitchUser01", "StrongPass#2026"));
        awaitEmbeddedLogon(gwCh, gwSession);
        check(!gwSession.isRevoked() && gwCh.isOpen(), "Scenario 1: logon succeeds");
        check("SwitchUser01".equals(gwSession.account()), "Scenario 1: canonical account bound");
        drainPackets(gwCh);

        // First 0x1299 RequestSwitchChannel -> emits exactly 1 0x706C, revokes, and closes channel.
        gateway.onPacket(gwSession, new Packet(OP_REQUEST_SWITCH_CHANNEL, new byte[0]));
        List<Packet> firstReplies = drainPackets(gwCh);
        check(
            firstReplies.size() == 1 && firstReplies.get(0).opcode() == OP_ALLOW_SWITCH_CHANNEL,
            "Scenario 1: first 0x1299 emits exactly 1 0x706C reply, got=" + firstReplies.size());
        check(gwSession.switchChannelRequested(), "Scenario 1: switchChannelRequested() is true");
        check(gwSession.isRevoked(), "Scenario 1: gwSession.isRevoked() is true after 0x706C");
        check(!gwCh.isOpen(), "Scenario 1: gateway channel is closed after sending 0x706C");

        // Second 0x1299 and 0x0867 must emit 0 replies.
        gateway.onPacket(gwSession, new Packet(OP_REQUEST_SWITCH_CHANNEL, new byte[0]));
        check(
            drainPackets(gwCh).isEmpty(),
            "Scenario 1: second 0x1299 after switch emits 0 replies");
        gateway.onPacket(gwSession, new Packet(OP_ACCOUNT_OPTION, new byte[0]));
        check(
            drainPackets(gwCh).isEmpty(),
            "Scenario 1: 0x0867 after switch emits 0 replies");

        // Verify switchChannelRequested() guard in GatewayHandler even on a fresh non-revoked session.
        EmbeddedChannel guardCh = new EmbeddedChannel();
        Session guardSession = new Session("gw-switch-guard", guardCh, Stage.GATEWAY);
        guardSession.account("SwitchUser01");
        guardSession.accountId(gwSession.accountId());
        guardSession.switchChannelRequested(true);
        try {
          gateway.onPacket(guardSession, new Packet(OP_REQUEST_SWITCH_CHANNEL, new byte[0]));
          check(
              drainPackets(guardCh).isEmpty(),
              "Scenario 1: switchChannelRequested=true blocks 0x1299 even if not revoked");
          check(!guardCh.isOpen(), "Scenario 1: switchChannelRequested=true closes channel");
        } finally {
          guardCh.finishAndReleaseAll();
        }

        // Verify the single emitted 0x706C ticket still works for game stage handoff.
        byte[] claimBody = extractSwitchClaimBody(firstReplies.get(0).body());
        game.onPacket(gameSession, new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, claimBody));
        check(
            !gameSession.isRevoked() && gameCh.isOpen(),
            "Scenario 1: emitted 0x706C ticket remains valid for game stage");
        check(
            "SwitchUser01".equals(gameSession.account()),
            "Scenario 1: game session bound to SwitchUser01");
      } finally {
        ctx.sessions().remove(gwSession);
        ctx.sessions().remove(gameSession);
        game.onDisconnect(gameSession);
        gwCh.finishAndReleaseAll();
        gameCh.finishAndReleaseAll();
      }
    } finally {
      restoreProperty("jfzr.launcher.enabled", prevLauncherEnabled);
    }
  }

  private static void testLauncherActiveWithDisabledFlagAndReplayBlocked(
      GameContext ctx, Path tempDir) throws Exception {
    Path keyFile = tempDir.resolve("launcher-s3.key");
    String controlSecret = "test-launcher-control-key-0123456789abcdef0123456789";
    Files.writeString(keyFile, controlSecret, StandardCharsets.UTF_8);
    int port = findFreePort();

    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    System.setProperty("jfzr.launcher.enabled", "false");
    try (LauncherApi ignored = new LauncherApi(ctx);
        GatewayHandler gateway = new GatewayHandler(ctx)) {
      String ticket = issueLauncherTicket(port, controlSecret, "TicketUser01", "StrongPass#2026");

      // 1. Plaintext password while LauncherApi is active must be rejected.
      EmbeddedChannel pwCh = new EmbeddedChannel();
      Session pwSession = new Session("gw-s3-pw", pwCh, Stage.GATEWAY);
      try {
        gateway.onPacket(pwSession, buildLogonPacket("TicketUser01", "StrongPass#2026"));
        awaitEmbeddedLogon(pwCh, pwSession);
        check(
            pwSession.isRevoked() && !pwCh.isOpen() && pwSession.account().isEmpty(),
            "Scenario 3: plaintext password rejected when LauncherApi is active");
      } finally {
        pwCh.finishAndReleaseAll();
      }

      // 2. Valid launcher ticket succeeds even though jfzr.launcher.enabled=false.
      EmbeddedChannel okCh = new EmbeddedChannel();
      Session okSession = new Session("gw-s3-ok", okCh, Stage.GATEWAY);
      try {
        gateway.onPacket(okSession, buildLogonPacket("ticketuser01", ticket));
        awaitEmbeddedLogon(okCh, okSession);
        check(
            !okSession.isRevoked() && okCh.isOpen(),
            "Scenario 3: valid launcher ticket succeeds when LauncherApi is active and enabled=false");
        check(
            "TicketUser01".equals(okSession.account()) && okSession.accountId() > 0L,
            "Scenario 3: canonical account & accountId bound, got=" + okSession.account());
      } finally {
        okCh.finishAndReleaseAll();
      }

      // 3. Replaying the exact same ticket on a new gateway session must be rejected.
      EmbeddedChannel replayCh = new EmbeddedChannel();
      Session replaySession = new Session("gw-s3-replay", replayCh, Stage.GATEWAY);
      try {
        gateway.onPacket(replaySession, buildLogonPacket("TicketUser01", ticket));
        awaitEmbeddedLogon(replayCh, replaySession);
        check(
            replaySession.isRevoked() && !replayCh.isOpen() && replaySession.account().isEmpty(),
            "Scenario 3: replayed launcher ticket is rejected");
      } finally {
        replayCh.finishAndReleaseAll();
      }
    } finally {
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      restoreProperty("jfzr.launcher.enabled", prevEnabled);
    }
  }

  private static void testQueueFullAndInFlightDedupDoNotConsumeTicket(GameContext ctx, Path tempDir)
      throws Exception {
    Path keyFile = tempDir.resolve("launcher-s2.key");
    String controlSecret = "test-launcher-control-key-fedcba9876543210fedcba987654";
    Files.writeString(keyFile, controlSecret, StandardCharsets.UTF_8);
    int port = findFreePort();

    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    System.setProperty("jfzr.launcher.enabled", "true");
    ExecutorService blockingExec = Executors.newSingleThreadExecutor();
    try (LauncherApi ignored = new LauncherApi(ctx)) {
      String ticket = issueLauncherTicket(port, controlSecret, "QueueUser01", "StrongPass#2026");

      // 1. Simulate authExecutor full (always throws RejectedExecutionException).
      ExecutorService rejectingExec =
          new AbstractExecutorService() {
            @Override
            public void shutdown() {}

            @Override
            public List<Runnable> shutdownNow() {
              return List.of();
            }

            @Override
            public boolean isShutdown() {
              return false;
            }

            @Override
            public boolean isTerminated() {
              return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
              return true;
            }

            @Override
            public void execute(Runnable command) {
              throw new RejectedExecutionException("simulated queue full");
            }
          };

      GatewayHandler fullGateway =
          new GatewayHandler(ctx, rejectingExec, new LoginRateLimiter());
      EmbeddedChannel fullCh = new EmbeddedChannel();
      Session fullSession = new Session("gw-s2-full", fullCh, Stage.GATEWAY);
      try {
        fullGateway.onPacket(fullSession, buildLogonPacket("QueueUser01", ticket));
        check(
            fullSession.isRevoked() && !fullCh.isOpen(),
            "Scenario 2: RejectedExecutionException rejects and closes session");
      } finally {
        fullCh.finishAndReleaseAll();
      }

      // 2. Simulate duplicate authInFlight logon on a session whose first logon is still blocked.
      CountDownLatch firstStarted = new CountDownLatch(1);
      CountDownLatch releaseFirst = new CountDownLatch(1);
      blockingExec.execute(
          () -> {
            firstStarted.countDown();
            try {
              releaseFirst.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          });
      check(firstStarted.await(5, TimeUnit.SECONDS), "Scenario 2: blocking worker ready");

      GatewayHandler blockedGateway =
          new GatewayHandler(ctx, blockingExec, new LoginRateLimiter());
      EmbeddedChannel dupCh = new EmbeddedChannel();
      Session dupSession = new Session("gw-s2-dup", dupCh, Stage.GATEWAY);
      try {
        // First logon queues into blockingExec (does not run yet -> ticket untouched).
        blockedGateway.onPacket(dupSession, buildLogonPacket("QueueUser01", ticket));
        // Second logon on same session hits authInFlight guard -> revokes & closes without consuming ticket.
        blockedGateway.onPacket(dupSession, buildLogonPacket("QueueUser01", ticket));
        check(
            dupSession.isRevoked() && !dupCh.isOpen(),
            "Scenario 2: duplicate in-flight logon revokes and closes session");
      } finally {
        releaseFirst.countDown();
        dupCh.finishAndReleaseAll();
      }
      // Wait for queued first task to finish observing revoked session and exiting without consuming ticket.
      CountDownLatch drained = new CountDownLatch(1);
      blockingExec.execute(drained::countDown);
      check(drained.await(5, TimeUnit.SECONDS), "Scenario 2: queued task drained");

      // 3. Queue recovers: the exact same ticket MUST still be valid and succeed on a fresh session!
      try (GatewayHandler recoveredGateway = new GatewayHandler(ctx)) {
        EmbeddedChannel okCh = new EmbeddedChannel();
        Session okSession = new Session("gw-s2-recovered", okCh, Stage.GATEWAY);
        try {
          recoveredGateway.onPacket(okSession, buildLogonPacket("QueueUser01", ticket));
          awaitEmbeddedLogon(okCh, okSession);
          check(
              !okSession.isRevoked() && okCh.isOpen(),
              "Scenario 2: unconsumed ticket succeeds after queue recovery");
          check(
              "QueueUser01".equals(okSession.account()) && okSession.accountId() > 0L,
              "Scenario 2: recovered logon binds QueueUser01");
        } finally {
          okCh.finishAndReleaseAll();
        }
      }
    } finally {
      blockingExec.shutdownNow();
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      restoreProperty("jfzr.launcher.enabled", prevEnabled);
    }
  }

  private static void testLauncherEnabledWithoutActiveApiRejectsLogon(GameContext ctx)
      throws Exception {
    String prevEnabled = System.getProperty("jfzr.launcher.enabled");
    System.setProperty("jfzr.launcher.enabled", "true");
    try (GatewayHandler gateway = new GatewayHandler(ctx)) {
      EmbeddedChannel ch = new EmbeddedChannel();
      Session session = new Session("gw-s4-no-api", ch, Stage.GATEWAY);
      try {
        gateway.onPacket(session, buildLogonPacket("SwitchUser01", "StrongPass#2026"));
        awaitEmbeddedLogon(ch, session);
        check(
            session.isRevoked() && !ch.isOpen() && session.account().isEmpty(),
            "Scenario 4: jfzr.launcher.enabled=true without active LauncherApi rejects logon");
      } finally {
        ch.finishAndReleaseAll();
      }
    } finally {
      restoreProperty("jfzr.launcher.enabled", prevEnabled);
    }
  }

  private static String issueLauncherTicket(
      int port, String controlSecret, String account, String password) throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    HttpRequest loginReq =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/login"))
            .header("X-JFZR-Control", controlSecret)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("account=" + account + "&password=" + password))
            .build();
    HttpResponse<String> loginRes = client.send(loginReq, HttpResponse.BodyHandlers.ofString());
    check(
        loginRes.statusCode() == 200,
        "LauncherApi /api/login returned " + loginRes.statusCode() + ": " + loginRes.body());
    String sessionToken = extractJsonString(loginRes.body(), "session");
    check(!sessionToken.isEmpty(), "LauncherApi /api/login returned session token");

    HttpRequest ticketReq =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/ticket"))
            .header("X-JFZR-Control", controlSecret)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("session=" + sessionToken))
            .build();
    HttpResponse<String> ticketRes = client.send(ticketReq, HttpResponse.BodyHandlers.ofString());
    check(
        ticketRes.statusCode() == 200,
        "LauncherApi /api/ticket returned " + ticketRes.statusCode() + ": " + ticketRes.body());
    String ticket = extractJsonString(ticketRes.body(), "ticket");
    check(!ticket.isEmpty(), "LauncherApi /api/ticket returned ticket");
    return ticket;
  }

  private static String extractJsonString(String json, String field) {
    Matcher m = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
    return m.find() ? m.group(1) : "";
  }

  private static int findFreePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  private static void awaitEmbeddedLogon(EmbeddedChannel ch, Session session) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      ch.runPendingTasks();
      if (!session.account().isEmpty() || session.isRevoked() || !ch.isOpen()) {
        return;
      }
      try {
        Thread.sleep(10L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    ch.runPendingTasks();
  }

  private static Packet buildLogonPacket(String account, String loginKey) {
    PacketWriter w = new PacketWriter();
    byte[] accBytes = account.getBytes(StandardCharsets.UTF_16LE);
    w.u16(account.length() + 1);
    w.bytes(accBytes);
    w.u16(0);
    w.u16(1);
    w.u16(0);
    byte[] keyBytes = loginKey.getBytes(StandardCharsets.ISO_8859_1);
    w.u16(keyBytes.length + 1);
    w.bytes(keyBytes);
    w.u8(0);
    w.u8(0);
    w.u8(0);
    w.u16(4);
    w.bytes("sig".getBytes(StandardCharsets.ISO_8859_1));
    w.u8(0);
    return new Packet(OP_LOGON, w.toByteArray());
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          if (raw.length >= 6) {
            int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
            byte[] body = new byte[raw.length - 6];
            System.arraycopy(raw, 6, body, 0, body.length);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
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

  private static Path resolveResourceRoot() {
    Path direct = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(direct)) {
      return direct;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
              });
    } catch (Exception ignored) {
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
