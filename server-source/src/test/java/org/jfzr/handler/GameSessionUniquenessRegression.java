// 【模块职责】验证 GameHandler 在 OP_SWITCH_CHANNEL 认领成功后踢旧保新、断连不误删及并发切线唯一性。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与真实 GameContext/GameHandler 链路验证。
// 【线程模型与不变量】任一时刻同账号最多保留 1 条未撤销的活跃 Stage.GAME 会话，测试结束清理全部临时资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离临时库运行，不触碰真实存档；修改 GameHandler 切线逻辑后须复跑本用例。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.pvp.PvpMatchService;

public final class GameSessionUniquenessRegression {
  private static int checks;

  private GameSessionUniquenessRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("game-session-uniqueness-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      var handler = new GameHandler(ctx);
      testKickOldKeepNew(ctx, handler);
      testOldDisconnectPreservesNewSession(ctx, handler);
      testEvictsSessionManagerPreviousOwner(ctx, handler);
      testConcurrentSwitchRace(ctx, handler);
      testMultiEventLoopConcurrentSwitchRace(ctx, handler);
      testTakeoverCleansPvpQueueAndSharedState(ctx, handler);
      testDispatchTargetOwnershipGate(ctx, handler);
      testMixedCaseAccountTakeoverEvictsOldOwner(ctx, handler);
      testAccountRegistryMixedCaseQuotaEnforcement();
      testMixedCaseCharacterDaoAndLauncherTicket(ctx, dir);
      System.out.println("PASS GameSessionUniquenessRegression checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void testKickOldKeepNew(GameContext ctx, GameHandler handler) {
    String account = "acct_kick_old";
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    try {
      Session s1 = registerGameSession(ctx, "s1", ch1);
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      check(!s1.isRevoked() && ch1.isOpen(), "s1 active after initial switch");
      check(account.equals(s1.account()), "s1 bound to account");
      drainOutbound(ch1);

      Session s2 = registerGameSession(ctx, "s2", ch2);
      handler.onPacket(s2, issueSwitchPacket(ctx, account));
      check(s1.isRevoked(), "s1 revoked after s2 switch");
      check(!ch1.isOpen(), "s1 channel closed after s2 switch");
      check(!s2.isRevoked() && ch2.isOpen(), "s2 remains active");
      check(activeGameSession(handler, account) == s2, "activeGameSessions points to s2");
      check(ctx.sessions().isActiveAccountOwner(s2), "SessionManager owner is s2");
      check(!ctx.sessions().isActiveAccountOwner(s1), "SessionManager no longer owned by s1");
      drainOutbound(ch1);
      drainOutbound(ch2);

      handler.onPacket(s1, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      check(drainOutbound(ch1) == 0, "revoked s1 uplink blocked without routing");

      handler.onPacket(s2, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      check(drainOutbound(ch2) > 0, "active s2 uplink still routed normally");

      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      handler.onDisconnect(s2);
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testOldDisconnectPreservesNewSession(GameContext ctx, GameHandler handler) {
    String account = "acct_async_disconnect";
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    var ch3 = new EmbeddedChannel();
    try {
      Session s1 = registerGameSession(ctx, "d1", ch1);
      handler.onPacket(s1, issueSwitchPacket(ctx, account));

      Session s2 = registerGameSession(ctx, "d2", ch2);
      handler.onPacket(s2, issueSwitchPacket(ctx, account));
      check(s1.isRevoked() && !ch1.isOpen(), "d1 evicted by d2");
      check(!s2.isRevoked() && ch2.isOpen(), "d2 active after replacing d1");

      // Simulate delayed async disconnect of evicted d1 and remove d2 from SessionManager so that
      // only activeGameSessions tracks d2 — proving onDisconnect(d1) did not clear d2's entry.
      ctx.sessions().remove(s1);
      handler.onDisconnect(s1);
      ctx.sessions().remove(s2);

      Session s3 = registerGameSession(ctx, "d3", ch3);
      handler.onPacket(s3, issueSwitchPacket(ctx, account));
      check(s2.isRevoked() && !ch2.isOpen(), "d2 still tracked and evicted by d3");
      check(!s3.isRevoked() && ch3.isOpen(), "d3 remains active");

      ctx.sessions().remove(s3);
      handler.onDisconnect(s3);
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3.finishAndReleaseAll();
    }
  }

  private static void testEvictsSessionManagerPreviousOwner(GameContext ctx, GameHandler handler) {
    String account = "acct_owner_prev_only";
    var chOld = new EmbeddedChannel();
    var chNew = new EmbeddedChannel();
    try {
      Session staleOwner = new Session("stale-owner", chOld, Stage.GAME);
      staleOwner.account(account);
      ctx.sessions().claimAccountOwnership(staleOwner);
      check(ctx.sessions().isActiveAccountOwner(staleOwner), "staleOwner pre-registered in SessionManager");

      Session incoming = registerGameSession(ctx, "incoming-owner", chNew);
      handler.onPacket(incoming, issueSwitchPacket(ctx, account));
      check(staleOwner.isRevoked() && !chOld.isOpen(), "ownerPrev evicted and closed");
      check(!incoming.isRevoked() && chNew.isOpen(), "incoming remains active");
      check(activeGameSession(handler, account) == incoming, "activeGameSessions points to incoming");
      check(ctx.sessions().isActiveAccountOwner(incoming), "SessionManager owner is incoming");
      check(!ctx.sessions().isActiveAccountOwner(staleOwner), "staleOwner no longer owner");

      ctx.sessions().remove(incoming);
      handler.onDisconnect(incoming);
    } finally {
      chOld.finishAndReleaseAll();
      chNew.finishAndReleaseAll();
    }
  }

  private static void testConcurrentSwitchRace(GameContext ctx, GameHandler handler) throws Exception {
    for (int round = 0; round < 20; round++) {
      String account = "acct_race_" + round;
      runConcurrentRound(ctx, handler, account, round);
    }
  }

  private static void testMultiEventLoopConcurrentSwitchRace(
      GameContext ctx, GameHandler handler) throws Exception {
    DefaultEventLoopGroup eventLoops = new DefaultEventLoopGroup(3);
    try {
      for (int round = 0; round < 50; round++) {
        int participants = (round % 2 == 0) ? 2 : 3;
        runEventLoopRaceRound(ctx, handler, eventLoops, "acct_el_race_" + round, round, participants);
      }
    } finally {
      eventLoops.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }
  }

  private static void runEventLoopRaceRound(
      GameContext ctx,
      GameHandler handler,
      DefaultEventLoopGroup eventLoops,
      String account,
      int round,
      int participants) throws Exception {
    var channels = new ArrayList<EmbeddedChannel>(participants);
    var sessions = new ArrayList<Session>(participants);
    var packets = new ArrayList<Packet>(participants);
    for (int i = 0; i < participants; i++) {
      var ch = new EmbeddedChannel();
      channels.add(ch);
      sessions.add(registerGameSession(ctx, "el-" + round + "-" + i, ch));
      packets.add(issueSwitchPacket(ctx, account));
    }
    var barrier = new CyclicBarrier(participants);
    var failure = new AtomicReference<Throwable>();
    var futures = new ArrayList<Future<?>>(participants);
    for (int i = 0; i < participants; i++) {
      final Session s = sessions.get(i);
      final Packet p = packets.get(i);
      futures.add(
          eventLoops.next().submit(() -> {
            try {
              barrier.await(5, TimeUnit.SECONDS);
              handler.onPacket(s, p);
            } catch (Throwable ex) {
              failure.compareAndSet(null, ex);
            }
          }));
    }
    try {
      for (Future<?> f : futures) {
        f.get(5, TimeUnit.SECONDS);
      }
      if (failure.get() != null) {
        throw new AssertionError("event-loop concurrent switch threw exception", failure.get());
      }
      assertSingleWinnerAndDualTableParity(ctx, handler, account, sessions, channels, "el-round=" + round);
    } finally {
      for (Session s : sessions) {
        ctx.sessions().remove(s);
        handler.onDisconnect(s);
      }
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void assertSingleWinnerAndDualTableParity(
      GameContext ctx,
      GameHandler handler,
      String account,
      List<Session> sessions,
      List<EmbeddedChannel> channels,
      String tag) {
    Session winner = null;
    for (int i = 0; i < sessions.size(); i++) {
      Session s = sessions.get(i);
      EmbeddedChannel ch = channels.get(i);
      boolean alive = !s.isRevoked() && ch.isOpen();
      boolean dead = s.isRevoked() && !ch.isOpen();
      check(alive || dead, tag + " session in consistent state id=" + s.id()
          + " revoked=" + s.isRevoked() + " open=" + ch.isOpen());
      if (alive) {
        check(winner == null, tag + " duplicate surviving session " + s.id());
        winner = s;
      }
    }
    check(winner != null, tag + " mutual kill detected (zero surviving sessions)");
    check(activeGameSession(handler, account) == winner,
        tag + " activeGameSessions mismatch for account=" + account);
    check(ctx.sessions().isActiveAccountOwner(winner),
        tag + " SessionManager owner mismatch for winner=" + winner.id());
    for (Session s : sessions) {
      if (s != winner) {
        check(!ctx.sessions().isActiveAccountOwner(s),
            tag + " evicted session still marked owner id=" + s.id());
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static Session activeGameSession(GameHandler handler, String account) {
    try {
      Field field = GameHandler.class.getDeclaredField("activeGameSessions");
      field.setAccessible(true);
      Map<String, Session> map = (Map<String, Session>) field.get(handler);
      return map.get(account);
    } catch (ReflectiveOperationException ex) {
      throw new AssertionError("failed to inspect GameHandler.activeGameSessions", ex);
    }
  }

  private static void runConcurrentRound(
      GameContext ctx, GameHandler handler, String account, int round) throws Exception {
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    Session s1 = registerGameSession(ctx, "r1-" + round, ch1);
    Session s2 = registerGameSession(ctx, "r2-" + round, ch2);
    Packet p1 = issueSwitchPacket(ctx, account);
    Packet p2 = issueSwitchPacket(ctx, account);
    var barrier = new CyclicBarrier(2);
    var failure = new AtomicReference<Throwable>();
    Thread t1 = startSwitchThread(handler, s1, p1, barrier, failure);
    Thread t2 = startSwitchThread(handler, s2, p2, barrier, failure);
    try {
      t1.join(5000L);
      t2.join(5000L);
      check(!t1.isAlive() && !t2.isAlive(), "concurrent switch threads completed");
      if (failure.get() != null) {
        throw new AssertionError("concurrent switch threw exception", failure.get());
      }
      assertSingleWinnerAndDualTableParity(
          ctx, handler, account, List.of(s1, s2), List.of(ch1, ch2), "race-round=" + round);
    } finally {
      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      handler.onDisconnect(s1);
      handler.onDisconnect(s2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static Thread startSwitchThread(
      GameHandler handler,
      Session session,
      Packet packet,
      CyclicBarrier barrier,
      AtomicReference<Throwable> failure) {
    Thread thread =
        new Thread(
            () -> {
              try {
                barrier.await();
                handler.onPacket(session, packet);
              } catch (Throwable ex) {
                failure.compareAndSet(null, ex);
              }
            });
    thread.start();
    return thread;
  }

  private static Session registerGameSession(GameContext ctx, String id, EmbeddedChannel channel) {
    Session session = new Session(id, channel, Stage.GAME);
    ctx.sessions().add(session);
    return session;
  }

  private static Packet issueSwitchPacket(GameContext ctx, String account) {
    ctx.accounts().findOrCreate(account, "");
    var gatewayChannel = new EmbeddedChannel();
    try {
      Session gatewaySession = new Session("gw-" + account, gatewayChannel, Stage.GATEWAY);
      gatewaySession.account(account);
      Packet allow = ctx.loginFrames().allowSwitchChannel(gatewaySession);
      PacketReader reader = new PacketReader(allow.body());
      reader.u32(); // result
      String channelId = readWide(reader);
      String accountId = readWide(reader);
      String sessionKey = readWide(reader);
      PacketWriter writer = new PacketWriter();
      writeWide(writer, channelId);
      writeWide(writer, accountId);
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
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS login_channel(number INTEGER, id TEXT PRIMARY KEY, title TEXT, enabled INTEGER, capacity INTEGER, min_pvp_point INTEGER, max_pvp_point INTEGER, property_id TEXT, crowded_low INTEGER, crowded_high INTEGER)");
      s.execute("CREATE TABLE IF NOT EXISTS login_protocol_config(key TEXT PRIMARY KEY, value TEXT NOT NULL, evidence TEXT NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS account_login_profile(account_id INTEGER PRIMARY KEY, premium_slots INTEGER NOT NULL DEFAULT 0, kirenos_spent_fatigue INTEGER NOT NULL DEFAULT 0, is_returnee INTEGER NOT NULL DEFAULT 0, return_expiration TEXT, returnee_grade INTEGER NOT NULL DEFAULT 0, yesterday_fatigue_used INTEGER NOT NULL DEFAULT 0, return_attend_count INTEGER NOT NULL DEFAULT 0, returnee_fatigue_seed_grade INTEGER NOT NULL DEFAULT 0, leave_days INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS account_item_package_fever(account_id INTEGER NOT NULL, package_id INTEGER NOT NULL, point INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,package_id))");
      s.execute("INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute("INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),('world.id','local-world','test'),('payments.url','','test'),('portal.id','','test'),('gateway.channel.id','local-login','test'),('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteTempDb(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String f : new ArrayList<>(List.of("test.db-wal", "test.db-shm", "test.db-journal", "test.db"))) {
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

  private static void testTakeoverCleansPvpQueueAndSharedState(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_takeover_cleanup";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character hero = ctx.characters().create(accId, 0, "TakeoverHero", 1);
    int charId = Math.toIntExact(hero.id());
    try (Connection conn = ctx.database().open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
      st.execute(
          "INSERT OR IGNORE INTO character_progress(character_id, current_village) VALUES("
              + charId
              + ", 'InitialTown')");
    }
    var dao = new P12WaveStateDao(ctx.database(), null);
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    try {
      Session s1 = registerGameSession(ctx, "tk-1", ch1);
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      s1.selectCharacter(hero);
      s1.currentStage("TownBeforeTakeover");
      s1.villageEntry(true);
      handler.partyService.createParty(s1, "TakeoverParty", "TownBeforeTakeover", 0, "", 0, 4, "", true);
      PvpMatchService.enqueue(dao, charId, hero.name(), "RANKED_1V1");
      check(countPvpQueueRows(ctx.database(), charId) == 1, "s1 enqueued in pvp_match_queue");
      check(handler.partyService.memberIdsOf(charId).contains(charId), "s1 joined party");

      Session s2 = registerGameSession(ctx, "tk-2", ch2);
      handler.onPacket(s2, issueSwitchPacket(ctx, account));
      check(s1.isRevoked() && !ch1.isOpen(), "s1 revoked and closed on takeover");
      check(s1.isSharedStateCleaned(), "s1 shared state marked cleaned before ownership handoff");
      check(countPvpQueueRows(ctx.database(), charId) == 0,
          "pvp_match_queue cleared synchronously on takeover before s1 onDisconnect");
      check(handler.partyService.memberIdsOf(charId).isEmpty(),
          "party membership cleared synchronously on takeover");
      check("TownBeforeTakeover".equals(queryVillage(ctx.database(), charId)),
          "village persisted synchronously on takeover");
      check(handler.activeGameSession(account) == s2, "activeGameSessions points to s2");
      check(ctx.sessions().activeAccountOwner(account) == s2, "activeGameByAccount points to s2");

      s2.selectCharacter(hero);
      s2.currentStage("TownAfterTakeover");
      s2.villageEntry(true);
      handler.partyService.createParty(s2, "NewParty", "TownAfterTakeover", 0, "", 0, 4, "", true);
      PvpMatchService.enqueue(dao, charId, hero.name(), "RANKED_1V1");
      check(countPvpQueueRows(ctx.database(), charId) == 1, "s2 enqueued in pvp_match_queue");

      ctx.sessions().remove(s1);
      handler.onDisconnect(s1);
      check(countPvpQueueRows(ctx.database(), charId) == 1,
          "delayed s1 onDisconnect must not clear s2 pvp_match_queue");
      check(handler.partyService.memberIdsOf(charId).contains(charId),
          "delayed s1 onDisconnect must not kick s2 from party");
      check(ctx.sessions().isActiveAccountOwner(s2), "s2 retains ownership after s1 onDisconnect");
      check(handler.activeGameSession(account) == s2, "activeGameSessions retains s2 after s1 onDisconnect");

      handler.onDisconnect(s2);
      ctx.sessions().remove(s2);
      check(countPvpQueueRows(ctx.database(), charId) == 0, "s2 onDisconnect clears s2 pvp_match_queue");
      check("TownAfterTakeover".equals(queryVillage(ctx.database(), charId)),
          "s2 onDisconnect persists TownAfterTakeover");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testDispatchTargetOwnershipGate(GameContext ctx, GameHandler handler) {
    String account = "acct_dispatch_gate";
    var chOwner = new EmbeddedChannel();
    var chStale = new EmbeddedChannel();
    try {
      Session owner = registerGameSession(ctx, "gate-owner", chOwner);
      handler.onPacket(owner, issueSwitchPacket(ctx, account));
      owner.characterId(1);
      Session stale = registerGameSession(ctx, "gate-stale", chStale);
      stale.account(account);
      stale.characterId(1);

      var hits = new AtomicInteger();
      var target = new Target<GameHandler>(
          "test.ownership", Preparation.IMMEDIATE, (h, s, p) -> hits.incrementAndGet());
      handler.dispatchTarget(stale, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]), target, false);
      check(hits.get() == 0, "non-owner session blocked at dispatchTarget");
      check(!chStale.isOpen(), "non-owner channel closed by dispatchTarget");

      handler.dispatchTarget(owner, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]), target, false);
      check(hits.get() == 1, "active owner session allowed at dispatchTarget");

      ctx.sessions().remove(stale);
      ctx.sessions().remove(owner);
      handler.onDisconnect(owner);
    } finally {
      chOwner.finishAndReleaseAll();
      chStale.finishAndReleaseAll();
    }
  }

  private static int countPvpQueueRows(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM pvp_match_queue WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryVillage(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT current_village FROM character_progress WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void testMixedCaseAccountTakeoverEvictsOldOwner(
      GameContext ctx, GameHandler handler) {
    ctx.accounts().findOrCreate("Alice", "");
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    try {
      Session s1 = registerGameSession(ctx, "case-s1", ch1);
      handler.onPacket(s1, issueSwitchPacket(ctx, "alice"));
      check(!s1.isRevoked() && ch1.isOpen(), "alice session active after initial switch");
      check("Alice".equals(s1.account()), "claimSwitch backfills canonical DB login 'Alice' for 'alice'");
      check(ctx.sessions().isActiveAccountOwner(s1), "s1 is active owner");

      Session s2 = registerGameSession(ctx, "case-s2", ch2);
      handler.onPacket(s2, issueSwitchPacket(ctx, "Alice"));
      check(s1.isRevoked() && !ch1.isOpen(), "old 'alice' session evicted by 'Alice' login");
      check(!s2.isRevoked() && ch2.isOpen(), "new 'Alice' session remains active");
      check("Alice".equals(s2.account()), "s2 bound to canonical DB login 'Alice'");
      check(handler.activeGameSession("alice") == s2, "activeGameSession('alice') resolves to s2");
      check(handler.activeGameSession("ALICE") == s2, "activeGameSession('ALICE') resolves to s2");
      check(ctx.sessions().isActiveAccountOwner(s2), "SessionManager owner is s2");
      check(!ctx.sessions().isActiveAccountOwner(s1), "SessionManager no longer owned by s1");

      ctx.sessions().remove(s1);
      ctx.sessions().remove(s2);
      handler.onDisconnect(s2);
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  @SuppressWarnings("unchecked")
  private static void testAccountRegistryMixedCaseQuotaEnforcement() throws Exception {
    AccountRegistry registry = new AccountRegistry();
    String t1 = registry.issue("local-game", "alice");
    String t2 = registry.issue("local-game", "Alice");
    String t3 = registry.issue("local-game", "ALICE");

    Field awaitingField = AccountRegistry.class.getDeclaredField("awaiting");
    awaitingField.setAccessible(true);
    Map<String, ?> awaiting = (Map<String, ?>) awaitingField.get(registry);
    Field outstandingField = AccountRegistry.class.getDeclaredField("outstanding");
    outstandingField.setAccessible(true);
    Map<String, Integer> outstanding = (Map<String, Integer>) outstandingField.get(registry);

    check(awaiting.size() == 1, "AccountRegistry awaiting pool stays bounded at 1 across case variants");
    check(outstanding.size() == 1, "AccountRegistry outstanding has single normalized key");
    check(outstanding.getOrDefault("alice", 0) == 1, "AccountRegistry outstanding count <= perAccount (1)");
    check(!registry.claim("local-game", "alice", t1), "evicted t1 cannot be claimed");
    check(!registry.claim("local-game", "Alice", t2), "evicted t2 cannot be claimed");
    check(registry.claim("local-game", "alice", t3), "latest t3 can be claimed case-insensitively");
    check(awaiting.isEmpty() && outstanding.isEmpty(), "AccountRegistry empty after claiming t3");
  }

  private static void testMixedCaseCharacterDaoAndLauncherTicket(GameContext ctx, Path tempDir)
      throws Exception {
    String canonical = "AliceCaseTest";
    String lower = "alicecasetest";
    LauncherAccounts accounts = new LauncherAccounts(ctx.database());
    accounts.register(canonical, "StrongPass1!");

    GatewayHandler gatewayHandler = new GatewayHandler(ctx);
    var gwChannel = new EmbeddedChannel();
    try {
      Session gwSession = new Session("gw-case", gwChannel, Stage.GATEWAY);
      gatewayHandler.onPacket(gwSession, buildLogonPacket(lower, "StrongPass1!"));
      check(!gwSession.isRevoked() && gwChannel.isOpen(), "GatewayHandler accepts lowercase login for mixed-case account");
      check(canonical.equals(gwSession.account()), "GatewayHandler backfills canonical DB login 'AliceCaseTest'");
    } finally {
      gwChannel.finishAndReleaseAll();
    }

    CharacterDao.Character created =
        ctx.characters().create(lower, 0, "AliceCaseHero", 1, 1, null, null);
    check(created != null, "CharacterDao.create('alicecasetest', ...) matches canonical 'AliceCaseTest'");
    check(
        ctx.characters().listByLogin(lower).size() == 1,
        "CharacterDao.listByLogin('alicecasetest') returns created character");
    check(
        ctx.characters().countVisible(lower) == 1,
        "CharacterDao.countVisible('alicecasetest') returns 1");
    check(
        ctx.characters().findByName(lower, "AliceCaseHero") != null,
        "CharacterDao.findByName('alicecasetest', ...) finds character");

    Path keyFile = tempDir.resolve("launcher.key");
    String controlSecret = "test-launcher-control-key-0123456789abcdef0123456789";
    Files.writeString(keyFile, controlSecret, StandardCharsets.UTF_8);
    int port;
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", Integer.toString(port));
    try (LauncherApi ignored = new LauncherApi(ctx)) {
      HttpClient client = HttpClient.newHttpClient();
      HttpRequest loginReq =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/login"))
              .header("X-JFZR-Control", controlSecret)
              .POST(HttpRequest.BodyPublishers.ofString("account=" + lower + "&password=StrongPass1!"))
              .build();
      HttpResponse<String> loginRes = client.send(loginReq, HttpResponse.BodyHandlers.ofString());
      check(loginRes.statusCode() == 200, "LauncherApi /api/login with lowercase returns 200");
      check(
          loginRes.body().contains("\"account\":\"" + canonical + "\""),
          "LauncherApi /api/login returns canonical DB login");
      String sessionToken = extractJsonString(loginRes.body(), "session");
      check(!sessionToken.isEmpty(), "LauncherApi /api/login returned session token");

      HttpRequest ticketReq =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/ticket"))
              .header("X-JFZR-Control", controlSecret)
              .POST(HttpRequest.BodyPublishers.ofString("session=" + sessionToken))
              .build();
      HttpResponse<String> ticketRes = client.send(ticketReq, HttpResponse.BodyHandlers.ofString());
      check(ticketRes.statusCode() == 200, "LauncherApi /api/ticket returns 200 instead of 401");
      String ticket = extractJsonString(ticketRes.body(), "ticket");
      check(!ticket.isEmpty(), "LauncherApi /api/ticket returned ticket");
      check(
          LauncherApi.acceptNativeLogon(lower, ticket, false),
          "LauncherApi.acceptNativeLogon accepts lowercase account for canonical ticket");
    } finally {
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      Files.deleteIfExists(keyFile);
    }
  }

  private static Packet buildLogonPacket(String account, String loginKey) {
    PacketWriter w = new PacketWriter();
    writeWide(w, account);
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
    return new Packet(28971, w.toByteArray());
  }

  private static String extractJsonString(String json, String key) {
    String prefix = "\"" + key + "\":\"";
    int start = json.indexOf(prefix);
    if (start < 0) {
      return "";
    }
    int from = start + prefix.length();
    int end = json.indexOf('"', from);
    return end > from ? json.substring(from, end) : "";
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }
}
