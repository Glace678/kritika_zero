// 【模块职责】定向验证异步登录在途账号吊销与 EventLoop 落盘前双源封禁复核竞态防御。
// 【上游入口与下游输出】使用受控阻塞队列、隔离临时 SQLite 库与 EmbeddedChannel 驱动真实 GatewayHandler 与 SessionManager。
// 【线程模型与不变量】所有用例在临时目录与内存通道中确定性复现跨线程交接窗口，不触碰真实存档并在结束时释放资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Session.pendingAccount、SessionManager.revokeAccountSessions 或 GatewayHandler 异步登录流程后须复跑本套件。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.LoginRateLimiter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GatewayPendingAccountBanRecheckTest {
  private static final String PASSWORD = "StrongPass#2026";
  private static final String REMOTE_IP = "203.0.113.42";
  private static int assertions;

  private GatewayPendingAccountBanRecheckTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("GatewayPendingAccountBanRecheckTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("gateway-pending-ban-recheck-");
    Path dbPath = dir.resolve("pending-ban.db");
    ServerConfig config =
        new ServerConfig(
            "127.0.0.1", 23333, 23332, 23331, dbPath.toString(), dir.toString(),
            ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
            false, 65389, false, true, "", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    GameContext ctx = null;
    try {
      seedDatabase(db);
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);

      testScenario1InFlightRevokeAccountSessions(ctx);
      testScenario2DbBanWindowWithoutRevoke(ctx, db);
      testScenario3FairPlayWindowWithoutRevoke(ctx, db);
      testScenario4ShutdownRequestedRaceDefense(ctx);
      testScenario5NormalFailureDisconnectAndRejectionCleanup(ctx);
      System.out.println("GATEWAY_PENDING_ACCOUNT_BAN_RECHECK_PASS assertions=" + assertions);
    } finally {
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void testScenario1InFlightRevokeAccountSessions(GameContext ctx) {
    QueueExecutor authQueue = new QueueExecutor();
    LoginRateLimiter limiter = newFixedRateLimiter();
    GatewayHandler gateway = new GatewayHandler(ctx, authQueue, limiter);
    EmbeddedChannel ch = new RemoteEmbeddedChannel(REMOTE_IP);
    Session session = new Session("race-s1", ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    try {
      gateway.onPacket(session, buildLogonPacket("raceplayer01", PASSWORD));
      check(session.account().isEmpty(), "S1: unauthenticated account() stays empty before worker runs");
      check("raceplayer01".equals(session.pendingAccount()), "S1: pendingAccount set before worker runs");

      authQueue.runNext();
      check(session.account().isEmpty(), "S1: account() stays empty while EventLoop callback is queued");
      check("RacePlayer01".equals(session.pendingAccount()), "S1: pendingAccount refreshed to canonical login");

      int revoked = ctx.sessions().revokeAccountSessions("RACEPLAYER01");
      check(revoked >= 1, "S1: revokeAccountSessions hits in-flight session via pendingAccount");
      check(session.isRevoked(), "S1: in-flight session revoked immediately");
      check(!ch.isOpen(), "S1: in-flight channel closed immediately");
      check(session.pendingAccount().isEmpty(), "S1: pendingAccount cleared on revoke");

      ch.runPendingTasks();
      check(session.account().isEmpty(), "S1: account() stays empty after draining EventLoop");
      check(drainOutbound(ch) == 0, "S1: no login frames emitted after in-flight revocation");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testScenario2DbBanWindowWithoutRevoke(GameContext ctx, Database db)
      throws Exception {
    QueueExecutor authQueue = new QueueExecutor();
    LoginRateLimiter limiter = newFixedRateLimiter();
    limiter.recordFailure("DbWindowPlayer02", REMOTE_IP);
    GatewayHandler gateway = new GatewayHandler(ctx, authQueue, limiter);
    EmbeddedChannel ch = new RemoteEmbeddedChannel(REMOTE_IP);
    Session session = new Session("race-s2", ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    try {
      gateway.onPacket(session, buildLogonPacket("DbWindowPlayer02", PASSWORD));
      authQueue.runNext();
      check(!session.isRevoked() && ch.isOpen(), "S2: session still active before DB ban update");

      setAccountBanned(db, "DbWindowPlayer02", true);
      ch.runPendingTasks();

      check(session.isRevoked(), "S2: completeAuthenticatedLogOn revokes DB-banned session");
      check(!ch.isOpen(), "S2: completeAuthenticatedLogOn closes DB-banned channel");
      check(session.account().isEmpty(), "S2: account() remains empty after DB ban rejection");
      check(session.pendingAccount().isEmpty(), "S2: pendingAccount cleared after DB ban rejection");
      check(drainOutbound(ch) == 0, "S2: no outbound login frames on DB ban rejection");

      limiter.recordFailure("DbWindowPlayer02", REMOTE_IP);
      check(
          "account temporarily locked".equals(limiter.checkLockout("DbWindowPlayer02", REMOTE_IP)),
          "S2: prior login failure count was not cleared by recordSuccess");
    } finally {
      setAccountBanned(db, "DbWindowPlayer02", false);
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testScenario3FairPlayWindowWithoutRevoke(GameContext ctx, Database db)
      throws Exception {
    verifyFairPlayWindowCase(ctx, db, "ACCOUNT", "FpWindowPlayer03", "FpWindowPlayer03", "203.0.113.43");
    verifyFairPlayWindowCase(ctx, db, "IP", "203.0.113.44", "FpWindowPlayer04", "203.0.113.44");
  }

  private static void verifyFairPlayWindowCase(
      GameContext ctx,
      Database db,
      String banType,
      String banTarget,
      String account,
      String ip)
      throws Exception {
    QueueExecutor authQueue = new QueueExecutor();
    LoginRateLimiter limiter = newFixedRateLimiter();
    limiter.recordFailure(account, ip);
    GatewayHandler gateway = new GatewayHandler(ctx, authQueue, limiter);
    EmbeddedChannel ch = new RemoteEmbeddedChannel(ip);
    Session session = new Session("race-s3-" + banType, ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    long banId = -1L;
    try {
      gateway.onPacket(session, buildLogonPacket(account, PASSWORD));
      authQueue.runNext();
      try (Connection conn = db.open()) {
        banId = FairPlayBanStore.ban(conn, banType, banTarget, 3600, "window_fp_ban", "gm");
      }
      check(!session.isRevoked() && ch.isOpen(), "S3(" + banType + "): session unrevoked prior to EventLoop recheck");

      ch.runPendingTasks();
      check(session.isRevoked(), "S3(" + banType + "): FairPlay final recheck revokes session");
      check(!ch.isOpen(), "S3(" + banType + "): FairPlay final recheck closes channel");
      check(session.account().isEmpty(), "S3(" + banType + "): account() remains empty");
      check(session.pendingAccount().isEmpty(), "S3(" + banType + "): pendingAccount cleared");
      check(drainOutbound(ch) == 0, "S3(" + banType + "): no outbound login frames");

      limiter.recordFailure(account, ip);
      check(
          "account temporarily locked".equals(limiter.checkLockout(account, ip)),
          "S3(" + banType + "): prior login failure count preserved");
    } finally {
      if (banId > 0L) {
        try (Connection conn = db.open()) {
          FairPlayBanStore.unban(conn, banId, "test_cleanup");
        }
      }
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testScenario4ShutdownRequestedRaceDefense(GameContext ctx) {
    QueueExecutor authQueue = new QueueExecutor();
    LoginRateLimiter limiter = newFixedRateLimiter();
    limiter.recordFailure("ShutdownPlayer05", REMOTE_IP);
    GatewayHandler gateway = new GatewayHandler(ctx, authQueue, limiter);
    EmbeddedChannel ch = new RemoteEmbeddedChannel(REMOTE_IP);
    Session session = new Session("race-s4", ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    try {
      gateway.onPacket(session, buildLogonPacket("ShutdownPlayer05", PASSWORD));
      authQueue.runNext();
      session.shutdownRequested(true);
      ch.runPendingTasks();

      check(session.account().isEmpty(), "S4: shutdownRequested skips account binding");
      check(session.pendingAccount().isEmpty(), "S4: shutdownRequested clears pendingAccount");
      check(drainOutbound(ch) == 0, "S4: shutdownRequested emits zero login frames");
      limiter.recordFailure("ShutdownPlayer05", REMOTE_IP);
      check(
          "account temporarily locked".equals(limiter.checkLockout("ShutdownPlayer05", REMOTE_IP)),
          "S4: shutdownRequested skips recordSuccess");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void testScenario5NormalFailureDisconnectAndRejectionCleanup(GameContext ctx) {
    verifyNormalLoginClearsPendingAccount(ctx);
    verifyWrongPasswordClearsPendingAccount(ctx);
    verifyDisconnectClearsPendingAccount(ctx);
    verifyQueueRejectionClearsPendingAccount(ctx);
  }

  private static void verifyNormalLoginClearsPendingAccount(GameContext ctx) {
    QueueExecutor authQueue = new QueueExecutor();
    GatewayHandler gateway = new GatewayHandler(ctx, authQueue, newFixedRateLimiter());
    EmbeddedChannel ch = new RemoteEmbeddedChannel(REMOTE_IP);
    Session session = new Session("race-s5-ok", ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    try {
      gateway.onPacket(session, buildLogonPacket("cleanplayer06", PASSWORD));
      authQueue.runNext();
      ch.runPendingTasks();

      check(!session.isRevoked() && ch.isOpen(), "S5-normal: login succeeds");
      check("CleanPlayer06".equals(session.account()), "S5-normal: canonical account bound");
      check(session.pendingAccount().isEmpty(), "S5-normal: pendingAccount cleared after binding");
      check(drainOutbound(ch) > 0, "S5-normal: login batch / membership frames emitted");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyWrongPasswordClearsPendingAccount(GameContext ctx) {
    QueueExecutor authQueue = new QueueExecutor();
    GatewayHandler gateway = new GatewayHandler(ctx, authQueue, newFixedRateLimiter());
    EmbeddedChannel ch = new RemoteEmbeddedChannel(REMOTE_IP);
    Session session = new Session("race-s5-badpw", ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    try {
      gateway.onPacket(session, buildLogonPacket("CleanPlayer06", "WrongPass#999"));
      authQueue.runNext();
      ch.runPendingTasks();

      check(session.isRevoked(), "S5-badpw: session revoked");
      check(session.account().isEmpty(), "S5-badpw: account() empty");
      check(session.pendingAccount().isEmpty(), "S5-badpw: pendingAccount cleared");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyDisconnectClearsPendingAccount(GameContext ctx) {
    QueueExecutor authQueue = new QueueExecutor();
    GatewayHandler gateway = new GatewayHandler(ctx, authQueue, newFixedRateLimiter());
    EmbeddedChannel ch = new RemoteEmbeddedChannel(REMOTE_IP);
    Session session = new Session("race-s5-disc", ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    try {
      gateway.onPacket(session, buildLogonPacket("CleanPlayer06", PASSWORD));
      check(!session.pendingAccount().isEmpty(), "S5-disc: pendingAccount populated while queued");
      gateway.onDisconnect(session);
      check(session.pendingAccount().isEmpty(), "S5-disc: onDisconnect clears pendingAccount");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyQueueRejectionClearsPendingAccount(GameContext ctx) {
    ExecutorService rejecting = new RejectingExecutor();
    GatewayHandler gateway = new GatewayHandler(ctx, rejecting, newFixedRateLimiter());
    EmbeddedChannel ch = new RemoteEmbeddedChannel(REMOTE_IP);
    Session session = new Session("race-s5-reject", ch, Stage.GATEWAY);
    ctx.sessions().add(session);
    try {
      gateway.onPacket(session, buildLogonPacket("CleanPlayer06", PASSWORD));
      check(session.isRevoked(), "S5-reject: session revoked on RejectedExecutionException");
      check(session.pendingAccount().isEmpty(), "S5-reject: pendingAccount cleared on queue rejection");
    } finally {
      ctx.sessions().remove(session);
      ch.finishAndReleaseAll();
    }
  }

  private static LoginRateLimiter newFixedRateLimiter() {
    return new LoginRateLimiter(2, 30, 60_000L, 60_000L, 128, () -> 1_000L);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    String pwHash = GatewayHandler.hashSaltedPassword(PASSWORD);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("ALTER TABLE account ADD COLUMN daily_time TEXT");
      st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
              + " vip_step INTEGER NOT NULL DEFAULT 0, last_daily_grant TEXT,"
              + " membership_expire TEXT, noble_ticket_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule("
              + "level INTEGER, tier TEXT, sub INTEGER, min_point INTEGER)");
      st.execute("INSERT OR IGNORE INTO vip_level_rule VALUES(1,'BRONZE',1,0)");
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
              + " leave_days INTEGER NOT NULL DEFAULT 0)");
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
      try (PreparedStatement ins =
          conn.prepareStatement(
              "INSERT INTO account(id,login,password_hash,publisher,banned,cash_point)"
                  + " VALUES(?,?,?,'tencent',0,100)")) {
        insertAccount(ins, 2001L, "RacePlayer01", pwHash);
        insertAccount(ins, 2002L, "DbWindowPlayer02", pwHash);
        insertAccount(ins, 2003L, "FpWindowPlayer03", pwHash);
        insertAccount(ins, 2004L, "FpWindowPlayer04", pwHash);
        insertAccount(ins, 2005L, "ShutdownPlayer05", pwHash);
        insertAccount(ins, 2006L, "CleanPlayer06", pwHash);
      }
    }
  }

  private static void insertAccount(PreparedStatement ins, long id, String login, String pwHash)
      throws Exception {
    ins.setLong(1, id);
    ins.setString(2, login);
    ins.setString(3, pwHash);
    ins.executeUpdate();
  }

  private static void setAccountBanned(Database db, String login, boolean banned) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE account SET banned=? WHERE LOWER(login)=LOWER(?)")) {
      ps.setInt(1, banned ? 1 : 0);
      ps.setString(2, login);
      ps.executeUpdate();
    }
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
    return new Packet(28971, w.toByteArray());
  }

  private static int drainOutbound(EmbeddedChannel ch) {
    int count = 0;
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
      count++;
    }
    return count;
  }

  private static final class RemoteEmbeddedChannel extends EmbeddedChannel {
    private final SocketAddress remote;

    RemoteEmbeddedChannel(String host) {
      this.remote = new InetSocketAddress(host, 54321);
    }

    @Override
    protected SocketAddress remoteAddress0() {
      return this.remote;
    }
  }

  private static final class QueueExecutor extends AbstractExecutorService {
    private final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    private volatile boolean shutdown;

    void runNext() {
      Runnable task = queue.poll();
      check(task != null, "expected queued async auth task");
      task.run();
    }

    @Override
    public void execute(Runnable command) {
      queue.add(command);
    }

    @Override
    public void shutdown() {
      shutdown = true;
    }

    @Override
    public List<Runnable> shutdownNow() {
      shutdown = true;
      List<Runnable> drained = new ArrayList<>();
      queue.drainTo(drained);
      return drained;
    }

    @Override
    public boolean isShutdown() {
      return shutdown;
    }

    @Override
    public boolean isTerminated() {
      return shutdown && queue.isEmpty();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return isTerminated();
    }
  }

  private static final class RejectingExecutor extends AbstractExecutorService {
    @Override
    public void execute(Runnable command) {
      throw new RejectedExecutionException("queue full");
    }

    @Override
    public void shutdown() {}

    @Override
    public List<Runnable> shutdownNow() {
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return true;
    }

    @Override
    public boolean isTerminated() {
      return true;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return true;
    }
  }
}
