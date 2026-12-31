// 【模块职责】验证已吊销会话阻断复活选角、跨 EventLoop 顶号视图安全重置与同连接正常换角等价性。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、EmbeddedChannel 与 LocalChannel 双 EventLoop 驱动真实 Session/SessionGatewayRouter。
// 【线程模型与不变量】吊销态与角色绑定在 detachLock 下互斥；跨 EventLoop 解绑将非线程安全视图重置投递回旧连接 EventLoop。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录运行，结束后关闭 EventLoop 并清理临时文件；修改 Session 或 SessionGatewayRouter 后须复跑。
package org.jfzr.handler;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoop;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RevokedSessionReselectAndEventLoopRegression {
  private static final int STRESS_ROUNDS = 500;
  private static int checks;

  private RevokedSessionReselectAndEventLoopRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("revoked-reselect-el-");
    String resourceRoot = Path.of("resource-minimal").toAbsolutePath().toString();
    var config = buildConfig(dir.resolve("test.db"), resourceRoot);
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db, resourceRoot);
      ctx = constructContext(config, db);
      var handler = new GameHandler(ctx);
      testProbe2RevokedReselectBlocked(ctx, handler);
      testRevokedGatewayEntryGuards(handler);
      testMultiEventLoopConcurrentTakeoverStress(ctx, handler);
      testNormalSameConnectionSwitch(ctx, handler);
      System.out.println("PASS RevokedSessionReselectAndEventLoopRegression checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void testProbe2RevokedReselectBlocked(GameContext ctx, GameHandler handler) {
    String account = "acct_probe2_revoked";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character heroA = ctx.characters().create(accId, 0, "ProbeHeroA", 1);
    CharacterDao.Character heroB = ctx.characters().create(accId, 1, "ProbeHeroB", 1);
    var ch = new EmbeddedChannel();
    try {
      Session session = new Session("probe2-old", ch, Stage.GAME);
      session.account(account);
      session.selectCharacter(heroA);
      session.playerSelected(true);
      session.combatPlayerMp(77.5);
      session.playerSerial(19);
      check(session.characterId() == heroA.id(), "probe2 initial character bound");

      session.revoke();
      SessionGatewayRouter.unbindActiveCharacter(handler, session);
      check(session.characterId() == -1, "probe2 unbind clears characterId");
      check(!session.tryClaimCharacterDetach(), "probe2 detach already claimed after unbind");

      expectIllegalState(() -> session.selectCharacter(heroA), "revoked selectCharacter(heroA)");
      expectIllegalState(() -> session.selectCharacter(heroB), "revoked selectCharacter(heroB)");
      expectIllegalState(
          () -> session.characterId(Math.toIntExact(heroA.id())), "revoked positive characterId");

      session.characterId(-1);
      check(session.characterId() == -1, "probe2 characterId remains -1 after rejected reselect");
      check(!session.tryClaimCharacterDetach(), "probe2 tryClaimCharacterDetach stays false");
      check(!session.playerSelected(), "probe2 playerSelected stays false");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testRevokedGatewayEntryGuards(GameHandler handler) {
    var ch = new EmbeddedChannel();
    try {
      Session revoked = new Session("revoked-entry", ch, Stage.GAME);
      revoked.account("acct_revoked_entry");
      revoked.revoke();
      Packet empty = new Packet(OpcodeCatalog.OP_REQUEST_SERVER_TIME, new byte[0]);
      SessionGatewayRouter.onSwitchChannel(handler, revoked, empty);
      SessionGatewayRouter.onRequestSwitchChannel(handler, revoked, empty);
      SessionGatewayRouter.onSecondPassword(handler, revoked, empty);
      SessionGatewayRouter.onListPlayers(handler, revoked, empty);
      SessionGatewayRouter.onRequestServerTime(handler, revoked, empty);
      check(drainOutbound(ch) == 0, "revoked session produces zero frames on gateway entry routes");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testMultiEventLoopConcurrentTakeoverStress(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_el_takeover_stress";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character heroA = ctx.characters().create(accId, 0, "StressHeroA", 1);
    CharacterDao.Character heroB = ctx.characters().create(accId, 1, "StressHeroB", 1);

    var serverGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var workerGroup = new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());
    var address = new LocalAddress("revoked-reselect-stress-" + System.nanoTime());
    Channel serverChannel = null;
    try {
      serverChannel =
          new ServerBootstrap()
              .group(serverGroup, serverGroup)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                  })
              .bind(address)
              .sync()
              .channel();

      EventLoop oldLoop = workerGroup.next();
      EventLoop newLoop = workerGroup.next();
      check(oldLoop != newLoop, "stress test uses two distinct worker EventLoops");

      var cmeCount = new AtomicInteger();
      for (int round = 0; round < STRESS_ROUNDS; round++) {
        runSingleTakeoverStressRound(
            handler, address, oldLoop, newLoop, account, heroA, heroB, round, cmeCount);
      }
      check(cmeCount.get() == 0, "zero ConcurrentModificationException across 500 stress rounds");
    } finally {
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
      serverGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }
  }

  private static void runSingleTakeoverStressRound(
      GameHandler handler,
      LocalAddress address,
      EventLoop oldLoop,
      EventLoop newLoop,
      String account,
      CharacterDao.Character heroA,
      CharacterDao.Character heroB,
      int round,
      AtomicInteger cmeCount)
      throws Exception {
    Channel oldChannel =
        new Bootstrap()
            .group(oldLoop)
            .channel(LocalChannel.class)
            .handler(new ChannelInboundHandlerAdapter())
            .connect(address)
            .sync()
            .channel();
    try {
      Session oldSession = new Session("stress-old-" + round, oldChannel, Stage.GAME);
      oldSession.account(account);
      oldLoop
          .submit(
              () -> {
                oldSession.selectCharacter(heroA);
                oldSession.playerSelected(true);
                oldSession.equipmentListRevisions().put(heroA.id(), "rev-init-" + round);
              })
          .get(5, TimeUnit.SECONDS);

      var barrier = new CyclicBarrier(2);
      var unexpected = new AtomicReference<Throwable>();

      Future<?> oldFuture =
          oldLoop.submit(
              () -> {
                try {
                  barrier.await(5, TimeUnit.SECONDS);
                  hammerOldSessionOnOwningLoop(oldSession, heroA, heroB, round);
                } catch (ConcurrentModificationException cme) {
                  cmeCount.incrementAndGet();
                  unexpected.compareAndSet(null, cme);
                } catch (Throwable ex) {
                  unexpected.compareAndSet(null, ex);
                }
              });

      Future<?> newFuture =
          newLoop.submit(
              () -> {
                try {
                  barrier.await(5, TimeUnit.SECONDS);
                  oldSession.revoke();
                  SessionGatewayRouter.unbindActiveCharacter(handler, oldSession);
                } catch (Throwable ex) {
                  unexpected.compareAndSet(null, ex);
                }
              });

      oldFuture.get(5, TimeUnit.SECONDS);
      newFuture.get(5, TimeUnit.SECONDS);
      // Wait for any reset task enqueued onto oldLoop by unbindActiveCharacter to finish.
      oldLoop.submit(() -> {}).get(5, TimeUnit.SECONDS);

      if (unexpected.get() != null) {
        throw new AssertionError("stress round=" + round + " failed", unexpected.get());
      }
      check(oldSession.isRevoked(), "stress round=" + round + " revoked");
      check(oldSession.characterId() == -1, "stress round=" + round + " characterId == -1");
      check(!oldSession.playerSelected(), "stress round=" + round + " playerSelected == false");
      check(!oldSession.tryClaimCharacterDetach(), "stress round=" + round + " detach claimed");
      check(
          oldSession.equipmentListRevisions().isEmpty(),
          "stress round=" + round + " equipmentListRevisions cleared on owning EventLoop");
      expectIllegalState(
          () -> oldSession.selectCharacter(heroA), "stress round=" + round + " post-unbind select");
    } finally {
      oldChannel.close().syncUninterruptibly();
    }
  }

  private static void hammerOldSessionOnOwningLoop(
      Session oldSession, CharacterDao.Character heroA, CharacterDao.Character heroB, int round) {
    for (int i = 0; i < 40; i++) {
      var revisions = oldSession.equipmentListRevisions();
      revisions.put((long) i, "rev-" + round + "-" + i);
      int seen = 0;
      for (var entry : revisions.entrySet()) {
        if (entry.getValue() != null) {
          seen++;
        }
      }
      if (seen < 0) {
        throw new AssertionError("unreachable");
      }
      try {
        oldSession.selectCharacter((i & 1) == 0 ? heroB : heroA);
      } catch (IllegalStateException revoked) {
        if (!oldSession.isRevoked()) {
          throw revoked;
        }
      }
    }
  }

  private static void testNormalSameConnectionSwitch(GameContext ctx, GameHandler handler) {
    String account = "acct_normal_switch";
    long accId = ctx.accounts().findOrCreate(account, "").id();
    CharacterDao.Character heroA = ctx.characters().create(accId, 0, "SwitchHeroA", 1);
    CharacterDao.Character heroB = ctx.characters().create(accId, 1, "SwitchHeroB", 1);
    var ch = new EmbeddedChannel();
    try {
      Session session = new Session("normal-switch", ch, Stage.GAME);
      session.account(account);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);
      session.selectCharacter(heroA);
      session.playerSelected(true);
      session.playerSerial(11);
      session.combatPlayerMp(55.0);
      session.equipmentListRevisions().put(heroA.id(), "rev-before-list");
      check(
          session.sceneMp(account, heroA, 11) == 55.0,
          "normal switch initial heroA mana recorded");

      handler.onPacket(session, new Packet(OpcodeCatalog.OP_LIST_PLAYERS, new byte[0]));
      check(session.characterId() == -1, "onListPlayers unbinds active character");
      check(!session.playerSelected(), "onListPlayers clears playerSelected");
      check(drainOutbound(ch) > 0, "onListPlayers emits role list frames");

      session.selectCharacter(heroB);
      session.playerSelected(true);
      session.playerSerial(12);
      session.combatPlayerMp(22.0);
      check(session.characterId() == heroB.id(), "normal switch binds heroB");
      check(session.sceneMp(account, heroB, 12) == 22.0, "normal switch heroB mana active");

      SessionGatewayRouter.unbindActiveCharacter(handler, session);
      check(session.characterId() == -1, "unbindActiveCharacter clears heroB");
      check(session.equipmentListRevisions().isEmpty(), "unbindActiveCharacter clears revisions");

      session.selectCharacter(heroA);
      session.playerSerial(13);
      check(session.characterId() == heroA.id(), "normal switch re-binds heroA");
      check(
          session.sceneMp(account, heroA, 13) == 55.0,
          "normal switch restores heroA mana seat balance");
      ctx.sessions().remove(session);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void expectIllegalState(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Expected IllegalStateException for: " + label);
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

  private static void seedTempDb(Database db, String resourceRoot) throws Exception {
    db.applySchema();
    org.jfzr.data.EquipmentMigration.apply(db, resourceRoot);
    try (Connection c = db.open();
        Statement s = c.createStatement()) {
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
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
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
      s.execute(
          "INSERT OR IGNORE INTO login_channel VALUES(1,'local-game','LocalGame',1,1000,0,0,'prop',100,800)");
      s.execute(
          "INSERT OR IGNORE INTO login_protocol_config VALUES('default.channel.id','local-game','test'),"
              + "('world.id','local-world','test'),('payments.url','','test'),"
              + "('portal.id','','test'),('gateway.channel.id','local-login','test'),"
              + "('period.event.elapsed.day','0','test')");
    }
  }

  private static void deleteTempDb(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    for (String f :
        new ArrayList<>(List.of("test.db-wal", "test.db-shm", "test.db-journal", "test.db"))) {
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
