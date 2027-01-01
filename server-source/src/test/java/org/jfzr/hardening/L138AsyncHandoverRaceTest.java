// 【模块职责】验证跨 EventLoop 异步顶号暂停读取、完成回调异常收敛及多旧连接关闭异常隔离契约。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、受控 EventLoop 代理通道与真实 GameContext/GameHandler 链路验证。
// 【线程模型与不变量】待交接期暂停 autoRead 且后续包不触发自踢；完成回调抛错不遗留僵尸活跃所有者；单旧通道关闭抛错不阻断其余旧会话关闭。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GameHandler 顶号交接、autoRead 暂停恢复或关闭隔离逻辑后须复跑本用例。
package org.jfzr.hardening;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L138AsyncHandoverRaceTest {
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_FOLLOWUP_PIPELINE = 0x1001;
  private static int checks;

  private L138AsyncHandoverRaceTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("l138-async-handover-race-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedTempDb(db);
      ctx = constructContext(config, db);
      var handler = new GameHandler(ctx);
      testPauseAutoReadAndGuardPipelinedPacketsDuringAsyncHandover(ctx, handler);
      testAsyncHandoverCompletionExceptionRevokesAndCleansOwnership(ctx, handler);
      testMultipleEvictedChannelsCloseExceptionIsolated(ctx, handler);
      System.out.println("PASS L138AsyncHandoverRaceTest checks=" + checks);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDb(dir);
    }
  }

  private static void testPauseAutoReadAndGuardPipelinedPacketsDuringAsyncHandover(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_l138_async_pause";
    var oldLoop = new LoopHarness();
    var newLoop = new LoopHarness();
    var oldDelegate = new EmbeddedChannel();
    var newDelegate = new EmbeddedChannel();
    Channel oldCh = foreignLoopChannel(oldDelegate, oldLoop, false, null);
    Channel newCh = foreignLoopChannel(newDelegate, newLoop, false, null);
    Session oldSession = registerGameSession(ctx, "l138-pause-old", oldCh);
    Session newSession = registerGameSession(ctx, "l138-pause-new", newCh);
    try {
      oldLoop.runInLoop(() -> handler.onPacket(oldSession, issueSwitchPacket(ctx, account)));
      check(ctx.sessions().isActiveAccountOwner(oldSession), "oldSession owns account initially");
      check(newDelegate.config().isAutoRead(), "new channel starts with autoRead=true");

      // Cross-EventLoop takeover enters pendingHandovers and pauses autoRead.
      newLoop.runInLoop(() -> handler.onPacket(newSession, issueSwitchPacket(ctx, account)));
      check(!newDelegate.config().isAutoRead(), "autoRead paused during pending handover");
      check(pendingHandover(handler, account) == newSession, "newSession registered in pendingHandovers");
      check(!oldLoop.tasks.isEmpty(), "drain task queued on old session EventLoop");

      // Pipelined follow-up packet arrives before old loop finishes draining.
      newLoop.runInLoop(
          () -> handler.onPacket(newSession, new Packet(OP_FOLLOWUP_PIPELINE, new byte[0])));
      check(!newSession.isRevoked(), "pipelined packet must not revoke pending newSession");
      check(newDelegate.isActive() && newDelegate.isOpen(), "new channel stays active during handover");

      // Complete old loop drain, then run finishHandoverOnNewLoop on new loop.
      oldLoop.drain();
      check(!newLoop.tasks.isEmpty(), "finishHandoverOnNewLoop queued on new session EventLoop");
      newLoop.drain();

      check(!newSession.isRevoked(), "newSession active after handover completion");
      check(ctx.sessions().isActiveAccountOwner(newSession), "newSession owns account after handover");
      check(activeGameSession(handler, account) == newSession, "activeGameSessions updated to newSession");
      check(pendingHandover(handler, account) == null, "pendingHandovers cleared after completion");
      check(newDelegate.config().isAutoRead(), "autoRead restored to true after handover completion");
      check(!oldDelegate.isOpen(), "old channel closed after drain");
    } finally {
      newLoop.runInLoop(() -> handler.onDisconnect(newSession));
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      oldDelegate.finishAndReleaseAll();
      newDelegate.finishAndReleaseAll();
    }
  }

  private static void testAsyncHandoverCompletionExceptionRevokesAndCleansOwnership(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_l138_async_fail";
    var oldLoop = new LoopHarness();
    var newLoop = new LoopHarness();
    var oldDelegate = new EmbeddedChannel();
    var newDelegate = new EmbeddedChannel();
    Channel oldCh = foreignLoopChannel(oldDelegate, oldLoop, false, null);
    Channel newCh = foreignLoopChannel(newDelegate, newLoop, false, null);
    Session oldSession = registerGameSession(ctx, "l138-fail-old", oldCh);
    Session newSession = registerGameSession(ctx, "l138-fail-new", newCh);
    Object originalPlayers = readField(GameContext.class, ctx, "players");
    try {
      oldLoop.runInLoop(() -> handler.onPacket(oldSession, issueSwitchPacket(ctx, account)));
      newLoop.runInLoop(() -> handler.onPacket(newSession, issueSwitchPacket(ctx, account)));
      check(!newDelegate.config().isAutoRead(), "autoRead paused before completion failure");

      // Inject RuntimeException in observeReturneeLogin during finishHandoverOnNewLoop.
      setField(GameContext.class, ctx, "players", null);
      oldLoop.drain();
      check(!newLoop.tasks.isEmpty(), "finishHandoverOnNewLoop scheduled");
      newLoop.drain();

      check(newSession.isRevoked(), "newSession revoked when finishHandoverOnNewLoop throws");
      check(!newDelegate.isOpen(), "new channel closed when finishHandoverOnNewLoop throws");
      check(!ctx.sessions().isActiveAccountOwner(newSession), "failed newSession not active owner");
      check(ctx.sessions().activeAccountOwner(account) == null, "no zombie owner left in SessionManager");
      check(activeGameSession(handler, account) == null, "no zombie owner left in activeGameSessions");
      check(pendingHandover(handler, account) == null, "no stale entry left in pendingHandovers");
    } finally {
      setField(GameContext.class, ctx, "players", originalPlayers);
      newLoop.runInLoop(() -> handler.onDisconnect(newSession));
      ctx.sessions().remove(oldSession);
      ctx.sessions().remove(newSession);
      oldDelegate.finishAndReleaseAll();
      newDelegate.finishAndReleaseAll();
    }
  }

  private static void testMultipleEvictedChannelsCloseExceptionIsolated(
      GameContext ctx, GameHandler handler) throws Exception {
    String account = "acct_l138_multi_close_fault";
    var oldLoop = new LoopHarness();
    var newLoop = new LoopHarness();
    var old1Delegate = new EmbeddedChannel();
    var old2Delegate = new EmbeddedChannel();
    var newDelegate = new EmbeddedChannel();
    var close1Attempted = new AtomicBoolean(false);
    Channel old1Ch = foreignLoopChannel(old1Delegate, oldLoop, true, close1Attempted);
    Channel old2Ch = foreignLoopChannel(old2Delegate, oldLoop, false, null);
    Channel newCh = foreignLoopChannel(newDelegate, newLoop, false, null);
    Session old1 = registerGameSession(ctx, "l138-multi-old1", old1Ch);
    Session old2 = registerGameSession(ctx, "l138-multi-old2", old2Ch);
    Session incoming = registerGameSession(ctx, "l138-multi-new", newCh);
    try {
      oldLoop.runInLoop(() -> handler.onPacket(old1, issueSwitchPacket(ctx, account)));
      old2.account(account);

      newLoop.runInLoop(() -> handler.onPacket(incoming, issueSwitchPacket(ctx, account)));
      oldLoop.drain();
      newLoop.drain();

      check(close1Attempted.get(), "old1 close() attempted");
      check(old1.isRevoked(), "old1 revoked");
      check(old2.isRevoked(), "old2 revoked despite old1 close() failure");
      check(!old2Delegate.isOpen(), "old2 channel closed despite old1 close() failure");
      check(!incoming.isRevoked() && newDelegate.isOpen(), "new session remains active and open");
      check(ctx.sessions().isActiveAccountOwner(incoming), "new session owns account");
      check(activeGameSession(handler, account) == incoming, "activeGameSessions points to new session");
      check(newDelegate.config().isAutoRead(), "new channel autoRead restored after multi-eviction");
    } finally {
      newLoop.runInLoop(() -> handler.onDisconnect(incoming));
      ctx.sessions().remove(old1);
      ctx.sessions().remove(old2);
      ctx.sessions().remove(incoming);
      old1Delegate.finishAndReleaseAll();
      old2Delegate.finishAndReleaseAll();
      newDelegate.finishAndReleaseAll();
    }
  }

  private static final class LoopHarness {
    final Queue<Runnable> tasks = new ArrayDeque<>();
    final AtomicBoolean inLoop = new AtomicBoolean(false);

    void runInLoop(Runnable action) {
      inLoop.set(true);
      try {
        action.run();
      } finally {
        inLoop.set(false);
      }
    }

    void drain() {
      Runnable task;
      while ((task = tasks.poll()) != null) {
        runInLoop(task);
      }
    }
  }

  private static Channel foreignLoopChannel(
      EmbeddedChannel delegate,
      LoopHarness harness,
      boolean throwOnClose,
      AtomicBoolean closeAttempted) {
    EventLoop loopProxy = foreignEventLoop(delegate.eventLoop(), harness);
    return (Channel)
        Proxy.newProxyInstance(
            Channel.class.getClassLoader(),
            new Class<?>[] {Channel.class},
            (proxy, method, args) -> {
              if ("eventLoop".equals(method.getName())) {
                return loopProxy;
              }
              if (throwOnClose && "close".equals(method.getName())) {
                if (closeAttempted != null) {
                  closeAttempted.set(true);
                }
                throw new IllegalStateException("injected close failure");
              }
              return invokeDelegate(delegate, method, args);
            });
  }

  private static EventLoop foreignEventLoop(EventLoop delegate, LoopHarness harness) {
    return (EventLoop)
        Proxy.newProxyInstance(
            EventLoop.class.getClassLoader(),
            new Class<?>[] {EventLoop.class},
            (proxy, method, args) -> {
              if ("inEventLoop".equals(method.getName())) {
                return harness.inLoop.get();
              }
              if ("isShuttingDown".equals(method.getName())) {
                return false;
              }
              if ("execute".equals(method.getName()) && args != null && args.length == 1) {
                harness.tasks.add((Runnable) args[0]);
                return null;
              }
              return invokeDelegate(delegate, method, args);
            });
  }

  private static Object invokeDelegate(
      Object delegate, java.lang.reflect.Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(delegate, args);
    } catch (InvocationTargetException ex) {
      throw ex.getTargetException();
    }
  }

  @SuppressWarnings("unchecked")
  private static Session activeGameSession(GameHandler handler, String account) throws Exception {
    Map<String, Session> map = readField(GameHandler.class, handler, "activeGameSessions");
    return map.get(account);
  }

  @SuppressWarnings("unchecked")
  private static Session pendingHandover(GameHandler handler, String account) throws Exception {
    Map<String, Session> map = readField(GameHandler.class, handler, "pendingHandovers");
    return map.get(account);
  }

  @SuppressWarnings("unchecked")
  private static <T> T readField(Class<?> owner, Object instance, String name) throws Exception {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    return (T) f.get(instance);
  }

  private static void setField(Class<?> owner, Object instance, String name, Object value)
      throws Exception {
    Field f = owner.getDeclaredField(name);
    f.setAccessible(true);
    f.set(instance, value);
  }

  private static Session registerGameSession(GameContext ctx, String id, Channel channel) {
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
      reader.u32();
      String channelId = readWide(reader);
      String accountId = readWide(reader);
      String sessionKey = readWide(reader);
      PacketWriter writer = new PacketWriter();
      writeWide(writer, channelId);
      writeWide(writer, accountId);
      writeWide(writer, sessionKey);
      return new Packet(OP_SWITCH_CHANNEL, writer.toByteArray());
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
}
