// 【模块职责】验证 GameHandler 在 OP_SWITCH_CHANNEL 认领成功后踢旧保新、断连不误删及并发切线唯一性。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与真实 GameContext/GameHandler 链路验证。
// 【线程模型与不变量】任一时刻同账号最多保留 1 条未撤销的活跃 Stage.GAME 会话，测试结束清理全部临时资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离临时库运行，不触碰真实存档；修改 GameHandler 切线逻辑后须复跑本用例。
package org.jfzr.handler;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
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
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.launcher.LauncherAccounts;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.AccountRegistry;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveRuntime;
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
      testCrossEventLoopTakeoverRetiresWavesAndSerializesHandover(ctx, handler);
      testCrossEventLoopBidirectionalTakeoverNoDeadlock(ctx, handler);
      testThirdConnectionSupersedesPendingHandover(ctx, handler);
      testRevokedSessionSkipsCheckEquipment(ctx, handler);
      testNormalSwitchDisconnectKeepsTicketValid(ctx, handler);
      testTakeoverRevokesPreIssuedSwitchTicket(dir);
      testCrossEventLoopPipelinedPacketBufferedAndReplayedInOrder(ctx, handler);
      testAsyncHandoverObserveReturneeLoginFailureRollsBackOwnership(ctx, handler);
      testThirdConnectionWaitsForDrainAfterOldChannelBecomesInactive(ctx, handler);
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

  private static Packet extractSwitchPacket(Packet allowPacket) {
    PacketReader reader = new PacketReader(allowPacket.body());
    reader.u32(); // result
    String channelId = readWide(reader);
    String accountId = readWide(reader);
    String sessionKey = readWide(reader);
    PacketWriter writer = new PacketWriter();
    writeWide(writer, channelId);
    writeWide(writer, accountId);
    writeWide(writer, sessionKey);
    return new Packet(OpcodeCatalog.OP_SWITCH_CHANNEL, writer.toByteArray());
  }

  private static Packet readOutboundPacket(EmbeddedChannel channel, FrameCodec codec) {
    channel.runPendingTasks();
    ByteBuf out = channel.readOutbound();
    check(out != null, "expected outbound frame on EmbeddedChannel");
    try {
      byte[] raw = new byte[out.readableBytes()];
      out.readBytes(raw);
      Packet inner = FrameCodec.unwrapContainer(raw);
      if (inner != null) {
        return inner;
      }
      FrameCodec.Decoded decoded = codec.tryDecode(raw, raw.length);
      check(decoded.frame() != null, "outbound frame must decode cleanly");
      return decoded.frame();
    } finally {
      out.release();
    }
  }

  private static void testNormalSwitchDisconnectKeepsTicketValid(
      GameContext ctx, GameHandler handler) {
    String account = "acct_normal_switch_ok";
    var ch1 = new EmbeddedChannel();
    var ch2 = new EmbeddedChannel();
    try {
      Session s1 = registerGameSession(ctx, "sw-1", ch1);
      handler.onPacket(s1, issueSwitchPacket(ctx, account));
      drainOutbound(ch1);

      s1.identityFrameSent(true);
      check(
          SessionSelectionSync.onPacket(
              ctx, s1, new Packet(OpcodeCatalog.OP_REQUEST_SWITCH_CHANNEL, new byte[0])),
          "OP_REQUEST_SWITCH_CHANNEL 签发切频票据");
      check(s1.switchPending(), "正常切频请求必须设置 switchPending=true");
      Packet allowPacket = readOutboundPacket(ch1, ctx.frameCodec());
      Packet reconnectPacket = extractSwitchPacket(allowPacket);

      ctx.sessions().remove(s1);
      handler.onDisconnect(s1);

      Session s2 = registerGameSession(ctx, "sw-2", ch2);
      handler.onPacket(s2, reconnectPacket);
      check(!s2.isRevoked() && ch2.isOpen(), "正常切频断开旧连接后，新连接使用该票据必须成功");
      check(ctx.sessions().isActiveAccountOwner(s2), "新连接应获得账号所有权");
      ctx.sessions().remove(s2);
      handler.onDisconnect(s2);
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void testCrossEventLoopTakeoverRetiresWavesAndSerializesHandover(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_xloop_handover";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character hero = ctx.characters().create(accId, 0, "XLoopHero", 1);
    var worker1 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var worker2 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("takeover-xloop-drain");
    Channel listener = null;
    Channel ch1 = null;
    Channel ch2 = null;
    Session s1 = null;
    Session s2 = null;
    try {
      listener = bindLocalServer(accepting, addr);
      ch1 = connectLocal(worker1, addr);
      ch2 = connectLocal(worker2, addr);

      var s2OutboundCount = new AtomicInteger();
      var s2FirstWriteNs = new AtomicLong();
      var s2ReplyLatch = new CountDownLatch(1);
      ch2.pipeline().addFirst(outboundObserver(s2OutboundCount, s2FirstWriteNs, s2ReplyLatch));

      s1 = new Session("xl-old", ch1, Stage.GAME);
      ctx.sessions().add(s1);
      s2 = new Session("xl-new", ch2, Stage.GAME);
      ctx.sessions().add(s2);

      final Session oldSess = s1;
      final Channel oldCh = ch1;
      final Packet switch1 = issueSwitchPacket(ctx, account);
      final StageRoom[] oldRoomRef = new StageRoom[1];
      final ScheduledFuture<?>[] waveFutureRef = new ScheduledFuture<?>[1];
      oldCh.eventLoop().submit(() -> {
        handler.onPacket(oldSess, switch1);
        oldSess.selectCharacter(hero);
        oldSess.currentStage("Ep01Stage01");
        oldSess.combatSector("Sec1");
        oldRoomRef[0] = oldSess.stageRoom();
        waveFutureRef[0] = oldCh.eventLoop().schedule(() -> {}, 60, TimeUnit.SECONDS);
        putPendingWave(oldRoomRef[0].waves(), new StageGraph.Key(1, 1), waveFutureRef[0]);
      }).syncUninterruptibly();

      var inFlightStarted = new CountDownLatch(1);
      var releaseInFlight = new CountDownLatch(1);
      var inFlightFinishedNs = new AtomicLong();
      oldCh.eventLoop().execute(() -> {
        inFlightStarted.countDown();
        try {
          releaseInFlight.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        inFlightFinishedNs.set(System.nanoTime());
      });
      check(inFlightStarted.await(5, TimeUnit.SECONDS), "old EventLoop entered in-flight task");

      final Session newSess = s2;
      final Packet switch2 = issueSwitchPacket(ctx, account);
      ch2.eventLoop().submit(() -> {
        check(!oldCh.eventLoop().inEventLoop(), "new session runs on a different EventLoop");
        handler.onPacket(newSess, switch2);
      }).syncUninterruptibly();

      check(oldSess.isRevoked(), "old session revoked immediately on cross-loop takeover");
      check(!ctx.sessions().isActiveAccountOwner(newSess),
          "new session does not claim ownership before old EventLoop drains");
      check(s2OutboundCount.get() == 0,
          "new session switch response deferred until old EventLoop drains");
      check(!waveFutureRef[0].isCancelled(),
          "old wave timer not touched cross-thread before owner EventLoop drains");

      releaseInFlight.countDown();
      check(oldCh.closeFuture().await(5, TimeUnit.SECONDS), "old channel closed on owner loop");
      check(s2ReplyLatch.await(5, TimeUnit.SECONDS), "new session received switch response after drain");
      ch2.eventLoop().submit(() -> {}).syncUninterruptibly();

      check(waveFutureRef[0].isCancelled(),
          "StageRoom.retireWavesOnOwner cancelled wave timer on old owner EventLoop");
      check(oldSess.stageRoom() != oldRoomRef[0], "old session rotated StageRoom on owner loop");
      check(oldSess.characterId() == -1 && oldSess.isSharedStateCleaned(),
          "old session unbound and cleaned on owner loop");
      check(ctx.sessions().isActiveAccountOwner(newSess), "new session owns account after drain");
      check(activeGameSession(handler, account) == newSess, "activeGameSessions points to new session");
      check(s2FirstWriteNs.get() >= inFlightFinishedNs.get(),
          "new session handover response strictly after old EventLoop in-flight work completed");
    } finally {
      if (s1 != null) {
        ctx.sessions().remove(s1);
        handler.onDisconnect(s1);
      }
      if (s2 != null) {
        ctx.sessions().remove(s2);
        handler.onDisconnect(s2);
      }
      closeQuietly(ch1, ch2, listener);
      worker1.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      worker2.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testCrossEventLoopBidirectionalTakeoverNoDeadlock(
      GameContext ctx, GameHandler handler) throws Exception {
    String acctA = "acct_bidir_a";
    String acctB = "acct_bidir_b";
    var worker1 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var worker2 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("takeover-xloop-bidir");
    Channel listener = null;
    Channel chA1 = null, chA2 = null, chB1 = null, chB2 = null;
    Session sA1 = null, sA2 = null, sB1 = null, sB2 = null;
    try {
      listener = bindLocalServer(accepting, addr);
      chA1 = connectLocal(worker1, addr);
      chB2 = connectLocal(worker1, addr);
      chB1 = connectLocal(worker2, addr);
      chA2 = connectLocal(worker2, addr);

      var a2Latch = new CountDownLatch(1);
      var b2Latch = new CountDownLatch(1);
      chA2.pipeline().addFirst(outboundObserver(new AtomicInteger(), new AtomicLong(), a2Latch));
      chB2.pipeline().addFirst(outboundObserver(new AtomicInteger(), new AtomicLong(), b2Latch));

      sA1 = new Session("bi-a1", chA1, Stage.GAME);
      sA2 = new Session("bi-a2", chA2, Stage.GAME);
      sB1 = new Session("bi-b1", chB1, Stage.GAME);
      sB2 = new Session("bi-b2", chB2, Stage.GAME);
      ctx.sessions().add(sA1);
      ctx.sessions().add(sA2);
      ctx.sessions().add(sB1);
      ctx.sessions().add(sB2);

      final Session fa1 = sA1, fa2 = sA2, fb1 = sB1, fb2 = sB2;
      final Packet pA1 = issueSwitchPacket(ctx, acctA);
      final Packet pB1 = issueSwitchPacket(ctx, acctB);
      chA1.eventLoop().submit(() -> handler.onPacket(fa1, pA1)).syncUninterruptibly();
      chB1.eventLoop().submit(() -> handler.onPacket(fb1, pB1)).syncUninterruptibly();

      final Packet pA2 = issueSwitchPacket(ctx, acctA);
      final Packet pB2 = issueSwitchPacket(ctx, acctB);
      var barrier = new CyclicBarrier(2);
      var failure = new AtomicReference<Throwable>();
      Future<?> f1 = chA2.eventLoop().submit(() -> {
        try {
          barrier.await(5, TimeUnit.SECONDS);
          handler.onPacket(fa2, pA2);
        } catch (Throwable ex) {
          failure.compareAndSet(null, ex);
        }
      });
      Future<?> f2 = chB2.eventLoop().submit(() -> {
        try {
          barrier.await(5, TimeUnit.SECONDS);
          handler.onPacket(fb2, pB2);
        } catch (Throwable ex) {
          failure.compareAndSet(null, ex);
        }
      });
      f1.get(5, TimeUnit.SECONDS);
      f2.get(5, TimeUnit.SECONDS);
      if (failure.get() != null) {
        throw new AssertionError("bidirectional takeover threw exception", failure.get());
      }
      check(chA1.closeFuture().await(5, TimeUnit.SECONDS), "bidir chA1 closed without deadlock");
      check(chB1.closeFuture().await(5, TimeUnit.SECONDS), "bidir chB1 closed without deadlock");
      check(a2Latch.await(5, TimeUnit.SECONDS), "bidir sA2 completed handover");
      check(b2Latch.await(5, TimeUnit.SECONDS), "bidir sB2 completed handover");
      check(ctx.sessions().isActiveAccountOwner(sA2), "bidir sA2 owns acctA");
      check(ctx.sessions().isActiveAccountOwner(sB2), "bidir sB2 owns acctB");
    } finally {
      for (Session s : new Session[] {sA1, sA2, sB1, sB2}) {
        if (s != null) {
          ctx.sessions().remove(s);
          handler.onDisconnect(s);
        }
      }
      closeQuietly(chA1, chA2, chB1, chB2, listener);
      worker1.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      worker2.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testThirdConnectionSupersedesPendingHandover(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_third_supersede";
    var worker1 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var worker2 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("takeover-xloop-third");
    Channel listener = null;
    Channel ch1 = null, ch2 = null, ch3 = null;
    Session s1 = null, s2 = null, s3 = null;
    try {
      listener = bindLocalServer(accepting, addr);
      ch1 = connectLocal(worker1, addr);
      ch2 = connectLocal(worker2, addr);
      ch3 = connectLocal(worker2, addr);

      var s2OutboundCount = new AtomicInteger();
      var s3ReplyLatch = new CountDownLatch(1);
      ch2.pipeline().addFirst(outboundObserver(s2OutboundCount, new AtomicLong(), new CountDownLatch(1)));
      ch3.pipeline().addFirst(outboundObserver(new AtomicInteger(), new AtomicLong(), s3ReplyLatch));

      s1 = new Session("th-1", ch1, Stage.GAME);
      s2 = new Session("th-2", ch2, Stage.GAME);
      s3 = new Session("th-3", ch3, Stage.GAME);
      ctx.sessions().add(s1);
      ctx.sessions().add(s2);
      ctx.sessions().add(s3);

      final Session f1 = s1, f2 = s2, f3 = s3;
      final Packet p1 = issueSwitchPacket(ctx, account);
      ch1.eventLoop().submit(() -> handler.onPacket(f1, p1)).syncUninterruptibly();

      var inFlightStarted = new CountDownLatch(1);
      var releaseInFlight = new CountDownLatch(1);
      ch1.eventLoop().execute(() -> {
        inFlightStarted.countDown();
        try {
          releaseInFlight.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      });
      check(inFlightStarted.await(5, TimeUnit.SECONDS), "third-conn test old loop blocked");

      final Packet p2 = issueSwitchPacket(ctx, account);
      final Packet p3 = issueSwitchPacket(ctx, account);
      ch2.eventLoop().submit(() -> handler.onPacket(f2, p2)).syncUninterruptibly();
      ch3.eventLoop().submit(() -> handler.onPacket(f3, p3)).syncUninterruptibly();

      check(f2.isRevoked(), "pending s2 revoked when s3 takes over");
      check(ch2.closeFuture().await(5, TimeUnit.SECONDS), "pending s2 channel closed when s3 takes over");

      releaseInFlight.countDown();
      check(ch1.closeFuture().await(5, TimeUnit.SECONDS), "s1 closed on owner loop");
      check(s3ReplyLatch.await(5, TimeUnit.SECONDS), "s3 received switch response after s1 drained");
      ch3.eventLoop().submit(() -> {}).syncUninterruptibly();

      check(s2OutboundCount.get() == 0, "superseded pending s2 received zero outbound frames");
      check(ctx.sessions().isActiveAccountOwner(f3), "s3 is active owner");
      check(activeGameSession(handler, account) == f3, "activeGameSessions points to s3");
    } finally {
      for (Session s : new Session[] {s1, s2, s3}) {
        if (s != null) {
          ctx.sessions().remove(s);
          handler.onDisconnect(s);
        }
      }
      closeQuietly(ch1, ch2, ch3, listener);
      worker1.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      worker2.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testRevokedSessionSkipsCheckEquipment(GameContext ctx, GameHandler handler) {
    String account = "acct_revoked_equip";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character hero = ctx.characters().create(accId, 0, "EquipGuardHero", 1);
    var ch = new EmbeddedChannel();
    try {
      Session session = registerGameSession(ctx, "eq-revoked", ch);
      handler.onPacket(session, issueSwitchPacket(ctx, account));
      drainOutbound(ch);
      session.selectCharacter(hero);
      session.equipmentPublishedRevision("stale-rev");

      session.revoke();
      RoleEquipmentFrames.checkEquipment(handler, session);
      check(drainOutbound(ch) == 0, "revoked session checkEquipment emits no outbound frames");
      check("stale-rev".equals(session.equipmentPublishedRevision()),
          "revoked session checkEquipment does not mutate equipmentPublishedRevision");

      ctx.sessions().remove(session);
      handler.onDisconnect(session);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static Channel bindLocalServer(MultiThreadIoEventLoopGroup accepting, LocalAddress addr) {
    return new ServerBootstrap()
        .group(accepting)
        .channel(LocalServerChannel.class)
        .childHandler(
            new ChannelInitializer<LocalChannel>() {
              @Override
              protected void initChannel(LocalChannel child) {
                child.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
            })
        .bind(addr)
        .syncUninterruptibly()
        .channel();
  }

  private static Channel connectLocal(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap()
        .group(group)
        .channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(address)
        .syncUninterruptibly()
        .channel();
  }

  private static ChannelOutboundHandlerAdapter outboundObserver(
      AtomicInteger counter, AtomicLong firstWriteNs, CountDownLatch firstWriteLatch) {
    return new ChannelOutboundHandlerAdapter() {
      @Override
      public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
          throws Exception {
        firstWriteNs.compareAndSet(0L, System.nanoTime());
        counter.incrementAndGet();
        firstWriteLatch.countDown();
        super.write(ctx, msg, promise);
      }
    };
  }

  private static void closeQuietly(Channel... channels) {
    for (Channel ch : channels) {
      if (ch != null) {
        ch.close().syncUninterruptibly();
      }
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

  private static void putPendingWave(
      StageWaveRuntime waves, StageGraph.Key key, ScheduledFuture<?> future) {
    try {
      Field field = StageWaveRuntime.class.getDeclaredField("pending");
      field.setAccessible(true);
      ((Map<StageGraph.Key, ScheduledFuture<?>>) field.get(waves)).put(key, future);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Failed to seed pending wave task", failure);
    }
  }

  private static void testTakeoverRevokesPreIssuedSwitchTicket(Path parentDir) throws Exception {
    String prevProp = System.getProperty("jfzr.gateway.pendingPerAccount");
    System.setProperty("jfzr.gateway.pendingPerAccount", "4");
    Path subDir = Files.createTempDirectory(parentDir, "takeover-ticket-");
    var config = buildConfig(subDir.resolve("test.db"), subDir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    var chA = new EmbeddedChannel();
    var chB = new EmbeddedChannel();
    var chReplay = new EmbeddedChannel();
    var chBNext = new EmbeddedChannel();
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      var handler = new GameHandler(ctx);
      String account = "acct_takeover_revoke_ticket";

      Session sA = registerGameSession(ctx, "tk-a", chA);
      handler.onPacket(sA, issueSwitchPacket(ctx, account));
      drainOutbound(chA);

      // 会话 B 先从网关拿到合法登录票据，同时在线旧会话 A 预囤切频票据。
      Packet packetB = issueSwitchPacket(ctx, account);
      sA.identityFrameSent(true);
      check(
          SessionSelectionSync.onPacket(
              ctx, sA, new Packet(OpcodeCatalog.OP_REQUEST_SWITCH_CHANNEL, new byte[0])),
          "旧会话 A 预囤切频票据成功");
      Packet hoardedByA = extractSwitchPacket(readOutboundPacket(chA, ctx.frameCodec()));

      // 会话 B 使用网关票据顶号接管，必须在接管瞬间作废 A 预囤的旧票据。
      Session sB = registerGameSession(ctx, "tk-b", chB);
      handler.onPacket(sB, packetB);
      check(sA.isRevoked() && !chA.isOpen(), "顶号后旧会话 A 被撤销并关闭");
      check(!sB.isRevoked() && chB.isOpen(), "顶号后合法新会话 B 保持活跃");
      drainOutbound(chB);

      Session replayA = registerGameSession(ctx, "tk-replay-a", chReplay);
      handler.onPacket(replayA, hoardedByA);
      check(replayA.isRevoked() && !chReplay.isOpen(), "旧会话 A 预囤票据已被即时作废，无法反踢 B");
      check(!sB.isRevoked() && chB.isOpen(), "合法新会话 B 不受作废票据重放影响");
      check(ctx.sessions().isActiveAccountOwner(sB), "账号所有权仍归属会话 B");

      // 合法会话 B 申请正常切频后，被驱逐旧会话 A 的延迟 onDisconnect 不得误删 B 的新票据。
      sB.identityFrameSent(true);
      check(
          SessionSelectionSync.onPacket(
              ctx, sB, new Packet(OpcodeCatalog.OP_REQUEST_SWITCH_CHANNEL, new byte[0])),
          "会话 B 正常申请切频票据");
      Packet nextForB = extractSwitchPacket(readOutboundPacket(chB, ctx.frameCodec()));

      ctx.sessions().remove(sA);
      handler.onDisconnect(sA);

      Session sBNext = registerGameSession(ctx, "tk-b-next", chBNext);
      handler.onPacket(sBNext, nextForB);
      check(!sBNext.isRevoked() && chBNext.isOpen(), "旧会话 A 延迟断连不得误吊销会话 B 的新切频票据");

      ctx.sessions().remove(replayA);
      ctx.sessions().remove(sB);
      ctx.sessions().remove(sBNext);
      handler.onDisconnect(sBNext);
    } finally {
      if (prevProp == null) {
        System.clearProperty("jfzr.gateway.pendingPerAccount");
      } else {
        System.setProperty("jfzr.gateway.pendingPerAccount", prevProp);
      }
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
      chReplay.finishAndReleaseAll();
      chBNext.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(subDir);
    }
  }

  @SuppressWarnings("unchecked")
  private static Session pendingHandover(GameHandler handler, String account) {
    try {
      Field field = GameHandler.class.getDeclaredField("pendingHandovers");
      field.setAccessible(true);
      Map<String, Session> map = (Map<String, Session>) field.get(handler);
      return map.get(account);
    } catch (ReflectiveOperationException ex) {
      throw new AssertionError("failed to inspect GameHandler.pendingHandovers", ex);
    }
  }

  @SuppressWarnings("unchecked")
  private static int pendingHandoverPacketsCount(GameHandler handler, Session session) {
    try {
      Field field = GameHandler.class.getDeclaredField("pendingHandoverPackets");
      field.setAccessible(true);
      Map<Session, Queue<Packet>> map = (Map<Session, Queue<Packet>>) field.get(handler);
      Queue<Packet> queue = map.get(session);
      return queue == null ? 0 : queue.size();
    } catch (ReflectiveOperationException ex) {
      throw new AssertionError("failed to inspect GameHandler.pendingHandoverPackets", ex);
    }
  }

  private static ChannelOutboundHandlerAdapter outboundOpcodeObserver(
      FrameCodec codec,
      List<Integer> opcodes,
      AtomicInteger counter,
      int clockOpcode,
      CountDownLatch clockReplyLatch) {
    return new ChannelOutboundHandlerAdapter() {
      @Override
      public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
          throws Exception {
        counter.incrementAndGet();
        if (msg instanceof ByteBuf buf) {
          ByteBuf dup = buf.duplicate();
          byte[] raw = new byte[dup.readableBytes()];
          dup.readBytes(raw);
          Packet decoded = FrameCodec.unwrapContainer(raw);
          if (decoded == null) {
            FrameCodec.Decoded frame = codec.tryDecode(raw, raw.length);
            decoded = frame == null ? null : frame.frame();
          }
          if (decoded != null) {
            opcodes.add(decoded.opcode());
            if (decoded.opcode() == clockOpcode) {
              clockReplyLatch.countDown();
            }
          }
        }
        super.write(ctx, msg, promise);
      }
    };
  }

  private static void testCrossEventLoopPipelinedPacketBufferedAndReplayedInOrder(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_xloop_pipelined";
    int clockOpcode = new StageBusinessFrames(ctx).clock().opcode();
    var worker1 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var worker2 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("takeover-xloop-pipelined");
    Channel listener = null;
    Channel ch1 = null;
    Channel ch2 = null;
    Channel chOverflow = null;
    Session s1 = null;
    Session s2 = null;
    Session sOverflow = null;
    try {
      listener = bindLocalServer(accepting, addr);
      ch1 = connectLocal(worker1, addr);
      ch2 = connectLocal(worker2, addr);

      var s2OutboundCount = new AtomicInteger();
      var s2Opcodes = new CopyOnWriteArrayList<Integer>();
      var clockReplyLatch = new CountDownLatch(2);
      ch2.pipeline()
          .addFirst(
              outboundOpcodeObserver(
                  ctx.frameCodec(), s2Opcodes, s2OutboundCount, clockOpcode, clockReplyLatch));

      s1 = new Session("pipe-old", ch1, Stage.GAME);
      s2 = new Session("pipe-new", ch2, Stage.GAME);
      ctx.sessions().add(s1);
      ctx.sessions().add(s2);

      final Session oldSess = s1;
      final Session newSess = s2;
      final Packet switch1 = issueSwitchPacket(ctx, account);
      ch1.eventLoop().submit(() -> handler.onPacket(oldSess, switch1)).syncUninterruptibly();

      var inFlightStarted = new CountDownLatch(1);
      var releaseInFlight = new CountDownLatch(1);
      ch1.eventLoop().execute(() -> {
        inFlightStarted.countDown();
        try {
          releaseInFlight.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      });
      check(inFlightStarted.await(5, TimeUnit.SECONDS), "管线帧测试旧 EventLoop 进入在途任务");

      final Packet switch2 = issueSwitchPacket(ctx, account);
      ch2.eventLoop().submit(() -> {
        handler.onPacket(newSess, switch2);
        // 模拟 ConnectionHandler.pump 在同一读缓冲迭代内紧随 OP_SWITCH_CHANNEL 派发常规业务包。
        handler.onPacket(newSess, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
        handler.onPacket(newSess, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      }).syncUninterruptibly();

      check(!ch2.config().isAutoRead(), "跨线程交接等待期间必须关闭新通道 autoRead");
      check(!newSess.isRevoked() && ch2.isOpen(), "交接期紧随管线业务包不得触发新会话自杀");
      check(s2OutboundCount.get() == 0, "旧 EventLoop 排空完成前不得提前写出交接或业务响应");
      check(pendingHandoverPacketsCount(handler, newSess) == 2, "交接期暂存队列应保留 2 个待回放业务包");

      releaseInFlight.countDown();
      check(ch1.closeFuture().await(5, TimeUnit.SECONDS), "旧通道在旧 EventLoop 完成排空并关闭");
      check(clockReplyLatch.await(5, TimeUnit.SECONDS), "交接完成后应按序回放暂存的 2 个时钟业务包");
      ch2.eventLoop().submit(() -> {}).syncUninterruptibly();

      check(ch2.config().isAutoRead(), "交接完成且回放结束后应恢复新通道 autoRead");
      check(!newSess.isRevoked() && ch2.isOpen(), "交接完成后新会话保持活跃");
      check(ctx.sessions().isActiveAccountOwner(newSess), "SessionManager 所有权归属新会话");
      check(activeGameSession(handler, account) == newSess, "activeGameSessions 指向新会话");
      check(pendingHandoverPacketsCount(handler, newSess) == 0, "回放完成后暂存队列应清空");
      int firstClockIdx = s2Opcodes.indexOf(clockOpcode);
      int lastClockIdx = s2Opcodes.lastIndexOf(clockOpcode);
      check(firstClockIdx > 0 && lastClockIdx > firstClockIdx,
          "暂存业务包响应必须排在切频切换响应之后且按 FIFO 全部回放");

      // 验证暂存队列超过上限（16 帧）时按协议保护吊销关闭连接。
      var overflowStarted = new CountDownLatch(1);
      var releaseOverflow = new CountDownLatch(1);
      ch2.eventLoop().execute(() -> {
        overflowStarted.countDown();
        try {
          releaseOverflow.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      });
      check(overflowStarted.await(5, TimeUnit.SECONDS), "超限测试阻塞 s2 所在 EventLoop");

      chOverflow = connectLocal(worker1, addr);
      sOverflow = new Session("pipe-overflow", chOverflow, Stage.GAME);
      ctx.sessions().add(sOverflow);
      final Session ovSess = sOverflow;
      final Packet switchOv = issueSwitchPacket(ctx, account);
      chOverflow.eventLoop().submit(() -> {
        handler.onPacket(ovSess, switchOv);
        for (int i = 0; i < 17; i++) {
          handler.onPacket(ovSess, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
        }
      }).syncUninterruptibly();
      check(ovSess.isRevoked(), "交接期暂存帧超过上限必须吊销会话");
      check(chOverflow.closeFuture().await(5, TimeUnit.SECONDS), "交接期暂存帧超限必须关闭通道");
      check(pendingHandoverPacketsCount(handler, ovSess) == 0, "超限中止后暂存队列必须清空");
      releaseOverflow.countDown();
      check(ch2.closeFuture().await(5, TimeUnit.SECONDS), "s2 在排空完成后关闭");
    } finally {
      for (Session s : new Session[] {s1, s2, sOverflow}) {
        if (s != null) {
          ctx.sessions().remove(s);
          handler.onDisconnect(s);
        }
      }
      closeQuietly(ch1, ch2, chOverflow, listener);
      worker1.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      worker2.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testAsyncHandoverObserveReturneeLoginFailureRollsBackOwnership(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_xloop_returnee_fail";
    var worker1 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var worker2 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("takeover-xloop-returnee-fail");
    Channel listener = null;
    Channel ch1 = null;
    Channel ch2 = null;
    Session s1 = null;
    Session s2 = null;
    try {
      listener = bindLocalServer(accepting, addr);
      ch1 = connectLocal(worker1, addr);
      ch2 = connectLocal(worker2, addr);

      var s2OutboundCount = new AtomicInteger();
      ch2.pipeline()
          .addFirst(outboundObserver(s2OutboundCount, new AtomicLong(), new CountDownLatch(1)));

      s1 = new Session("retfail-old", ch1, Stage.GAME);
      s2 = new Session("retfail-new", ch2, Stage.GAME);
      ctx.sessions().add(s1);
      ctx.sessions().add(s2);

      final Session oldSess = s1;
      final Session newSess = s2;
      final Packet switch1 = issueSwitchPacket(ctx, account);
      ch1.eventLoop().submit(() -> handler.onPacket(oldSess, switch1)).syncUninterruptibly();

      var inFlightStarted = new CountDownLatch(1);
      var releaseInFlight = new CountDownLatch(1);
      ch1.eventLoop().execute(() -> {
        inFlightStarted.countDown();
        try {
          releaseInFlight.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      });
      check(inFlightStarted.await(5, TimeUnit.SECONDS), "回滚测试旧 EventLoop 进入在途任务");

      handler.setReturneeLoginObserverForTest(session -> {
        if (session == newSess) {
          throw new IllegalStateException("simulated observeReturneeLogin failure");
        }
        ctx.observeReturneeLogin(session);
      });

      final Packet switch2 = issueSwitchPacket(ctx, account);
      ch2.eventLoop().submit(() -> {
        handler.onPacket(newSess, switch2);
        handler.onPacket(newSess, new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]));
      }).syncUninterruptibly();
      check(pendingHandoverPacketsCount(handler, newSess) == 1, "异常回滚前新会话已暂存 1 帧");

      releaseInFlight.countDown();
      check(ch1.closeFuture().await(5, TimeUnit.SECONDS), "回滚测试旧通道完成排空关闭");
      check(ch2.closeFuture().await(5, TimeUnit.SECONDS), "observeReturneeLogin 抛异常后新通道必须关闭");
      ch2.eventLoop().submit(() -> {}).syncUninterruptibly();

      check(newSess.isRevoked(), "observeReturneeLogin 异常后新会话必须被吊销");
      check(!ch2.config().isAutoRead(), "异常回滚路径不得恢复 autoRead");
      check(activeGameSession(handler, account) == null, "异常回滚后 activeGameSessions 必须彻底释放");
      check(pendingHandover(handler, account) == null, "异常回滚后 pendingHandovers 必须清空");
      check(!ctx.sessions().isActiveAccountOwner(newSess)
              && ctx.sessions().activeAccountOwner(account) == null,
          "异常回滚后 SessionManager 所有权必须彻底释放");
      check(pendingHandoverPacketsCount(handler, newSess) == 0, "异常回滚后暂存队列必须清空");
      check(s2OutboundCount.get() == 0, "异常回滚后不得向失败会话写出任何响应帧");
    } finally {
      handler.setReturneeLoginObserverForTest(null);
      for (Session s : new Session[] {s1, s2}) {
        if (s != null) {
          ctx.sessions().remove(s);
          handler.onDisconnect(s);
        }
      }
      closeQuietly(ch1, ch2, listener);
      worker1.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      worker2.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testThirdConnectionWaitsForDrainAfterOldChannelBecomesInactive(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_xloop_inactive_drain";
    var worker1 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var worker2 = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("takeover-xloop-inactive-drain");
    Channel listener = null;
    Channel ch1 = null;
    Channel ch2 = null;
    Channel ch3 = null;
    Session s1 = null;
    Session s2 = null;
    Session s3 = null;
    try {
      listener = bindLocalServer(accepting, addr);
      ch1 = connectLocal(worker1, addr);
      ch2 = connectLocal(worker2, addr);
      ch3 = connectLocal(worker2, addr);

      var s3OutboundCount = new AtomicInteger();
      var s3FirstWriteNs = new AtomicLong();
      var s3ReplyLatch = new CountDownLatch(1);
      ch3.pipeline().addFirst(outboundObserver(s3OutboundCount, s3FirstWriteNs, s3ReplyLatch));

      s1 = new Session("inact-1", ch1, Stage.GAME);
      s2 = new Session("inact-2", ch2, Stage.GAME);
      s3 = new Session("inact-3", ch3, Stage.GAME);
      ctx.sessions().add(s1);
      ctx.sessions().add(s2);
      ctx.sessions().add(s3);

      final Session f1 = s1;
      final Session f2 = s2;
      final Session f3 = s3;
      final Channel oldCh = ch1;
      final Packet p1 = issueSwitchPacket(ctx, account);
      ch1.eventLoop().submit(() -> handler.onPacket(f1, p1)).syncUninterruptibly();

      var inFlightStarted = new CountDownLatch(1);
      var closeOldChannelNow = new CountDownLatch(1);
      var oldChannelInactive = new CountDownLatch(1);
      var releaseInFlight = new CountDownLatch(1);
      var inFlightFinishedNs = new AtomicLong();
      ch1.eventLoop().execute(() -> {
        inFlightStarted.countDown();
        try {
          closeOldChannelNow.await(5, TimeUnit.SECONDS);
          // 模拟旧通道在排空途中先行失活，但旧 EventLoop 尚未执行完在途任务与 drainTask。
          oldCh.close();
          oldChannelInactive.countDown();
          releaseInFlight.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        inFlightFinishedNs.set(System.nanoTime());
      });
      check(inFlightStarted.await(5, TimeUnit.SECONDS), "失活排空测试旧 EventLoop 进入在途任务");

      final Packet p2 = issueSwitchPacket(ctx, account);
      ch2.eventLoop().submit(() -> handler.onPacket(f2, p2)).syncUninterruptibly();
      check(f1.isRevoked(), "s2 顶号后 s1 被标记撤销并进入 drainingByAccount");

      closeOldChannelNow.countDown();
      check(oldChannelInactive.await(5, TimeUnit.SECONDS), "旧通道在排空途中先行失活");
      check(!oldCh.isActive(), "旧通道已处于非活跃状态");
      check(!f1.isSharedStateCleaned(), "旧 EventLoop 尚未执行排空清理");

      final Packet p3 = issueSwitchPacket(ctx, account);
      ch3.eventLoop().submit(() -> handler.onPacket(f3, p3)).syncUninterruptibly();

      check(f2.isRevoked(), "s3 顶号后原 pending s2 被吊销");
      check(!ch3.config().isAutoRead(), "s3 等待旧会话排空期间应暂停 autoRead");
      check(!ctx.sessions().isActiveAccountOwner(f3),
          "旧通道提前失活时，s3 不得绕过排空同步抢占所有权");
      check(activeGameSession(handler, account) == null,
          "旧 EventLoop 排空完成前 activeGameSessions 仍应为空");
      check(s3OutboundCount.get() == 0, "旧 EventLoop 排空完成前 s3 不得提前写出切频响应");

      releaseInFlight.countDown();
      check(s3ReplyLatch.await(5, TimeUnit.SECONDS), "旧 EventLoop 排空完成后 s3 才完成接管并写出响应");
      ch3.eventLoop().submit(() -> {}).syncUninterruptibly();

      check(f1.isSharedStateCleaned(), "旧会话共享状态已在旧 EventLoop 清理完成");
      check(ctx.sessions().isActiveAccountOwner(f3), "排空完成后 s3 成为唯一活跃所有者");
      check(activeGameSession(handler, account) == f3, "activeGameSessions 指向 s3");
      check(ch3.config().isAutoRead(), "s3 接管完成后应恢复 autoRead");
      check(s3FirstWriteNs.get() >= inFlightFinishedNs.get(),
          "s3 接管响应时间严格晚于旧 EventLoop 在途任务完成时间");
    } finally {
      for (Session s : new Session[] {s1, s2, s3}) {
        if (s != null) {
          ctx.sessions().remove(s);
          handler.onDisconnect(s);
        }
      }
      closeQuietly(ch1, ch2, ch3, listener);
      worker1.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      worker2.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
