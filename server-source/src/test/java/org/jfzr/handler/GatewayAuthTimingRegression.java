// 【模块职责】验证网关登录认证在不存在账号、DB 封禁、FairPlay 账号封禁与异常哈希下均执行等代价 PBKDF2。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上直接调用 GatewayHandler 认证接口与登录包入口。
// 【线程模型与不变量】测试使用独立临时目录、受控单线程 authExecutor 与高阈值限流器，绝不触碰生产库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GatewayHandler 认证或封禁时序逻辑后须复跑本回归用例。
package org.jfzr.handler;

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
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

public final class GatewayAuthTimingRegression {
  private static final int SAMPLES = 7;
  private static final double MAX_TIMING_RATIO = 1.5;
  private static int assertions;

  private GatewayAuthTimingRegression() {}

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("GatewayAuthTimingRegression failed: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("gateway-auth-timing-");
    Path dbPath = dir.resolve("gateway-timing.db");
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

      testDirectAuthTimingAndSemantics(db);
      testGatewayLogonTimingAndBanSemantics(ctx);
      System.out.println("GATEWAY_AUTH_TIMING_REGRESSION PASS assertions=" + assertions);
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

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    String normalHash = GatewayHandler.hashSaltedPassword("NormalPass#2026");
    String dbBannedHash = GatewayHandler.hashSaltedPassword("DbBannedPass#2026");
    String fpBannedHash = GatewayHandler.hashSaltedPassword("FpBannedPass#2026");
    try (Connection conn = db.open()) {
      try (PreparedStatement ins =
          conn.prepareStatement(
              "INSERT INTO account(id, login, password_hash, publisher, banned)"
                  + " VALUES(?, ?, ?, 'tencent', ?)")) {
        insertAccount(ins, 2001L, "timing_normal", normalHash, 0);
        insertAccount(ins, 2002L, "timing_db_banned", dbBannedHash, 1);
        insertAccount(ins, 2003L, "timing_fp_banned", fpBannedHash, 0);
        insertAccount(ins, 2004L, "timing_malformed", "pbkdf2$notanumber$!!!$@@@", 0);
      }
      try (Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id, login, password_hash, publisher, banned)"
            + " VALUES(2005, 'timing_null_hash', '', 'tencent', 0)");
      }
      long acctBan = FairPlayBanStore.ban(conn, "ACCOUNT", "timing_fp_banned", 3600L, "fp_timing", "gm");
      long ipBan = FairPlayBanStore.ban(conn, "IP", "203.0.113.99", 3600L, "ip_timing", "gm");
      check(acctBan > 0L && ipBan > 0L, "seeded FairPlay account and IP bans");
    }
  }

  private static void insertAccount(
      PreparedStatement ins, long id, String login, String hash, int banned) throws Exception {
    ins.setLong(1, id);
    ins.setString(2, login);
    ins.setString(3, hash);
    ins.setInt(4, banned);
    ins.executeUpdate();
  }

  private static void testDirectAuthTimingAndSemantics(Database db) {
    // Warm up JIT and PBKDF2 paths.
    GatewayHandler.authenticateOrCreateAccount(db, "timing_normal", "WarmupWrong1!");
    GatewayHandler.authenticateOrCreateAccount(db, "no_such_warmup", "WarmupWrong1!");

    long[] existingWrong = new long[SAMPLES];
    long[] missingAccount = new long[SAMPLES];
    long[] dbBannedWrong = new long[SAMPLES];
    long[] dbBannedCorrect = new long[SAMPLES];
    long[] malformedHash = new long[SAMPLES];
    long[] emptyHash = new long[SAMPLES];

    for (int i = 0; i < SAMPLES; i++) {
      existingWrong[i] = measureDirectReject(db, "timing_normal", "WrongPass#" + i);
      missingAccount[i] = measureDirectReject(db, "ghost_user_" + i, "WrongPass#" + i);
      dbBannedWrong[i] = measureDirectReject(db, "timing_db_banned", "WrongPass#" + i);
      dbBannedCorrect[i] = measureDirectReject(db, "timing_db_banned", "DbBannedPass#2026");
      malformedHash[i] = measureDirectReject(db, "timing_malformed", "WrongPass#" + i);
      emptyHash[i] = measureDirectReject(db, "timing_null_hash", "WrongPass#" + i);
    }

    double medExisting = medianMs(existingWrong);
    assertTimingRatio("direct missing account", medExisting, medianMs(missingAccount));
    assertTimingRatio("direct DB-banned (wrong pass)", medExisting, medianMs(dbBannedWrong));
    assertTimingRatio("direct DB-banned (correct pass)", medExisting, medianMs(dbBannedCorrect));
    assertTimingRatio("direct malformed hash", medExisting, medianMs(malformedHash));
    assertTimingRatio("direct empty hash", medExisting, medianMs(emptyHash));

    long okId = GatewayHandler.authenticateOrCreateAccount(db, "timing_normal", "NormalPass#2026");
    check(okId == 2001L, "normal account still authenticates with correct password");
  }

  private static void testGatewayLogonTimingAndBanSemantics(GameContext ctx) throws Exception {
    AtomicInteger submitted = new AtomicInteger();
    ExecutorService rawPool = Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "gw-timing-auth");
      t.setDaemon(true);
      return t;
    });
    ExecutorService countingPool = new DelegatingCountingExecutor(rawPool, submitted);
    LoginRateLimiter highLimit = new LoginRateLimiter(1000, 1000, 60_000L, 60_000L, 256, System::currentTimeMillis);
    try (GatewayHandler gateway = new GatewayHandler(ctx, countingPool, highLimit)) {
      // Warm up end-to-end async logon path.
      measureLogonReject(gateway, "198.51.100.10", "timing_normal", "WarmupWrong1!");
      measureLogonReject(gateway, "198.51.100.10", "missing_warmup", "WarmupWrong1!");

      long[] existingWrong = new long[SAMPLES];
      long[] missingAccount = new long[SAMPLES];
      long[] dbBannedWrong = new long[SAMPLES];
      long[] fpBannedWrong = new long[SAMPLES];
      long[] fpBannedCorrect = new long[SAMPLES];

      for (int i = 0; i < SAMPLES; i++) {
        existingWrong[i] = measureLogonReject(gateway, "198.51.100.10", "timing_normal", "WrongPass#" + i);
        missingAccount[i] = measureLogonReject(gateway, "198.51.100.10", "missing_acct_" + i, "WrongPass#" + i);
        dbBannedWrong[i] = measureLogonReject(gateway, "198.51.100.10", "timing_db_banned", "WrongPass#" + i);
        fpBannedWrong[i] = measureLogonReject(gateway, "198.51.100.10", "timing_fp_banned", "WrongPass#" + i);
        fpBannedCorrect[i] = measureLogonReject(gateway, "198.51.100.10", "timing_fp_banned", "FpBannedPass#2026");
      }

      double medExisting = medianMs(existingWrong);
      assertTimingRatio("gateway missing account", medExisting, medianMs(missingAccount));
      assertTimingRatio("gateway DB-banned", medExisting, medianMs(dbBannedWrong));
      assertTimingRatio("gateway FairPlay-banned (wrong pass)", medExisting, medianMs(fpBannedWrong));
      assertTimingRatio("gateway FairPlay-banned (correct pass)", medExisting, medianMs(fpBannedCorrect));

      // Verify IP-level FairPlay ban still short-circuits pre-auth without touching authExecutor.
      int beforeIpBan = submitted.get();
      EmbeddedChannel ipCh = channelWithRemoteIp("203.0.113.99");
      try {
        Session ipSess = new Session("gw-timing-ipban", ipCh, Stage.GATEWAY);
        gateway.onPacket(ipSess, buildLogonPacket("timing_normal", "NormalPass#2026"));
        check(submitted.get() == beforeIpBan, "IP-level FairPlay ban skips PBKDF2 pre-auth");
        check(ipSess.isRevoked() && !ipCh.isActive(), "IP-level FairPlay ban revokes and closes immediately");
      } finally {
        ipCh.finishAndReleaseAll();
      }

      // Verify normal account logon still succeeds end-to-end.
      EmbeddedChannel okCh = channelWithRemoteIp("198.51.100.10");
      try {
        Session okSess = new Session("gw-timing-ok", okCh, Stage.GATEWAY);
        gateway.onPacket(okSess, buildLogonPacket("timing_normal", "NormalPass#2026"));
        awaitLogonCompletion(okCh, okSess);
        check(!okSess.isRevoked() && okCh.isActive(), "normal account logon stays active");
        check("timing_normal".equals(okSess.account()) && okSess.accountId() == 2001L,
            "normal account binds canonical login and id");
      } finally {
        okCh.finishAndReleaseAll();
      }
    } finally {
      rawPool.shutdownNow();
    }
  }

  private static long measureDirectReject(Database db, String account, String password) {
    long t0 = System.nanoTime();
    long id = GatewayHandler.authenticateOrCreateAccount(db, account, password);
    long elapsed = System.nanoTime() - t0;
    check(id == -1L, "expected rejection for account=" + account);
    return elapsed;
  }

  private static long measureLogonReject(
      GatewayHandler gateway, String remoteIp, String account, String password) throws Exception {
    EmbeddedChannel ch = channelWithRemoteIp(remoteIp);
    try {
      Session session = new Session("gw-timing-" + account, ch, Stage.GATEWAY);
      long t0 = System.nanoTime();
      gateway.onPacket(session, buildLogonPacket(account, password));
      awaitLogonCompletion(ch, session);
      long elapsed = System.nanoTime() - t0;
      check(session.isRevoked() && !ch.isActive(), "expected logon rejection for account=" + account);
      check(session.account().isEmpty(), "rejected logon must not bind session for account=" + account);
      return elapsed;
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void awaitLogonCompletion(EmbeddedChannel channel, Session session)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      channel.runPendingTasks();
      if (!session.account().isEmpty() || session.isRevoked() || !channel.isActive()) {
        return;
      }
      Thread.sleep(2L);
    }
    channel.runPendingTasks();
  }

  private static void assertTimingRatio(String label, double baselineMs, double candidateMs) {
    double ratio = Math.max(baselineMs, candidateMs) / Math.max(0.01, Math.min(baselineMs, candidateMs));
    System.out.printf("TIMING [%s] baseline=%.2fms candidate=%.2fms ratio=%.2fx%n",
        label, baselineMs, candidateMs, ratio);
    check(ratio <= MAX_TIMING_RATIO,
        label + " timing ratio must be <= " + MAX_TIMING_RATIO + "x (got " + String.format("%.2fx", ratio) + ")");
  }

  private static double medianMs(long[] nanos) {
    long[] copy = Arrays.copyOf(nanos, nanos.length);
    Arrays.sort(copy);
    return copy[copy.length / 2] / 1_000_000.0;
  }

  private static EmbeddedChannel channelWithRemoteIp(String ip) {
    InetSocketAddress remote = new InetSocketAddress(ip, 54321);
    return new EmbeddedChannel() {
      @Override
      protected SocketAddress remoteAddress0() {
        return remote;
      }
    };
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

  private static final class DelegatingCountingExecutor
      extends java.util.concurrent.AbstractExecutorService {
    private final ExecutorService delegate;
    private final AtomicInteger counter;

    DelegatingCountingExecutor(ExecutorService delegate, AtomicInteger counter) {
      this.delegate = delegate;
      this.counter = counter;
    }

    @Override
    public void execute(Runnable command) {
      counter.incrementAndGet();
      delegate.execute(command);
    }

    @Override
    public void shutdown() {
      delegate.shutdown();
    }

    @Override
    public java.util.List<Runnable> shutdownNow() {
      return delegate.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
      return delegate.isShutdown();
    }

    @Override
    public boolean isTerminated() {
      return delegate.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
      return delegate.awaitTermination(timeout, unit);
    }
  }
}
