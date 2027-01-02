// 【模块职责】对抗验证 GatewayHandler 按账号与源 IP 的在途并发配额、Worker 执行前二次冷却复核与全路径配额回收。
// 【上游入口与下游输出】使用隔离临时 SQLite 库、可控 ThreadPoolExecutor 与带远端 IP 的 EmbeddedChannel 验证真实 GatewayHandler。
// 【线程模型与不变量】所有测试在隔离临时目录执行，绝不触碰真实存档，结束时关闭线程池、通道与临时库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GatewayHandler 在途并发配额或二次冷却复核逻辑后必须复跑本用例。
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.LoginRateLimiter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GatewayInFlightQuotaAndLockoutRecheckRegression {
  private static final int OP_LOGON = 28971;
  private static final String VALID_PASS = "StrongPass#2026";
  private static int assertions;

  private GatewayInFlightQuotaAndLockoutRecheckRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("GatewayInFlightQuotaAndLockoutRecheckRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("gateway-inflight-quota-");
    Path dbPath = dir.resolve("quota.db");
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

      testScenario1SingleIpBurstQueueIsolation(ctx);
      testScenario2SingleAccountBurstCapAndRollback(ctx);
      testScenario3WorkerSecondaryLockoutShortCircuit(ctx);
      testScenario4AllPathQuotaReclamation(ctx);
      testScenario5ConnectSendInstantDisconnectAntiBypass(ctx);
      System.out.println(
          "GATEWAY_INFLIGHT_QUOTA_AND_LOCKOUT_RECHECK_PASS assertions=" + assertions);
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

  private static void testScenario1SingleIpBurstQueueIsolation(GameContext ctx) throws Exception {
    GatePool pool = new GatePool(10, "s1-auth");
    try {
      GatewayHandler gateway = new GatewayHandler(ctx, pool, new LoginRateLimiter(), 2, 4);
      List<EmbeddedChannel> attackerChannels = new ArrayList<>();
      List<Session> attackerSessions = new ArrayList<>();
      try {
        for (int i = 0; i < 10; i++) {
          EmbeddedChannel ch = channelWithRemoteIp("198.51.100.50");
          Session s = new Session("s1-atk-" + i, ch, Stage.GATEWAY);
          attackerChannels.add(ch);
          attackerSessions.add(s);
          gateway.onPacket(s, buildLogonPacket("burst_" + i, "WrongPass#" + i));
        }
        check(pool.submitted.get() == 4, "S1: 单 IP 突刺仅允许 4 条进入 authExecutor");
        check(gateway.inFlightIpCount("198.51.100.50") == 4, "S1: 攻击 IP 在途计数为 4");
        for (int i = 4; i < 10; i++) {
          check(
              attackerSessions.get(i).isRevoked() && !attackerChannels.get(i).isActive(),
              "S1: 超配额请求 #" + i + " 须立即拒绝并关闭");
        }

        // 攻击者任务仍在占位期间，另一合法 IP 应正常入队并认证成功
        EmbeddedChannel legitCh = channelWithRemoteIp("203.0.113.9");
        try {
          Session legit = new Session("s1-legit", legitCh, Stage.GATEWAY);
          gateway.onPacket(legit, buildLogonPacket("legit_user", VALID_PASS));
          check(pool.submitted.get() == 5, "S1: 合法 IP 请求须成功入队而非被 queue full 拒绝");
          check(!legit.isRevoked() && legitCh.isActive(), "S1: 合法 IP 会话入队后保持活跃");

          pool.releaseAll();
          awaitPoolIdle(pool, 5);
          awaitEmbeddedLogon(legitCh, legit);
          for (int i = 0; i < 4; i++) {
            awaitEmbeddedLogon(attackerChannels.get(i), attackerSessions.get(i));
          }
          check(
              "legit_user".equals(legit.account()) && legit.accountId() == 2001L,
              "S1: 合法 IP 玩家最终认证成功");
          check(!legit.isRevoked() && legitCh.isActive(), "S1: 合法 IP 玩家连接保持活跃");
          assertZeroTrackedQuotas(gateway, "S1");
        } finally {
          legitCh.finishAndReleaseAll();
        }
      } finally {
        for (EmbeddedChannel ch : attackerChannels) {
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      pool.releaseAll();
      pool.shutdownNow();
    }
  }

  private static void testScenario2SingleAccountBurstCapAndRollback(GameContext ctx)
      throws Exception {
    GatePool pool = new GatePool(10, "s2-auth");
    try {
      GatewayHandler gateway = new GatewayHandler(ctx, pool, new LoginRateLimiter(), 2, 8);
      String[] variants = {"Victim01", "VICTIM01", "victim01", "vIcTiM01", "VICTIM01"};
      List<EmbeddedChannel> channels = new ArrayList<>();
      List<Session> sessions = new ArrayList<>();
      try {
        for (int i = 0; i < variants.length; i++) {
          EmbeddedChannel ch = channelWithRemoteIp("198.51.100." + (11 + i));
          Session s = new Session("s2-acc-" + i, ch, Stage.GATEWAY);
          channels.add(ch);
          sessions.add(s);
          gateway.onPacket(s, buildLogonPacket(variants[i], "WrongPass#" + i));
        }
        check(pool.submitted.get() == 2, "S2: 跨 IP 大小写变体同账号突刺仅允许 2 条入队");
        check(gateway.inFlightAccountCount("victim01") == 2, "S2: 单账号在途计数严格为 2");
        for (int i = 2; i < variants.length; i++) {
          check(
              sessions.get(i).isRevoked() && !channels.get(i).isActive(),
              "S2: 超出账号配额请求 #" + i + " 须立即拒绝");
          check(
              gateway.inFlightIpCount("198.51.100." + (11 + i)) == 0,
              "S2: 账号配额拒绝后不得泄漏对应 IP 配额");
        }
        pool.releaseAll();
        awaitPoolIdle(pool, 2);
        for (int i = 0; i < 2; i++) {
          awaitEmbeddedLogon(channels.get(i), sessions.get(i));
        }
        assertZeroTrackedQuotas(gateway, "S2-account");
      } finally {
        for (EmbeddedChannel ch : channels) {
          ch.finishAndReleaseAll();
        }
      }

      // 额外校验：IP 配额超限时必须回滚第一步已预留的账号配额
      GatePool rollbackPool = new GatePool(10, "s2-rollback");
      try {
        GatewayHandler gwRollback =
            new GatewayHandler(ctx, rollbackPool, new LoginRateLimiter(), 4, 2);
        List<EmbeddedChannel> rbChannels = new ArrayList<>();
        try {
          for (int i = 0; i < 3; i++) {
            EmbeddedChannel ch = channelWithRemoteIp("198.51.100.88");
            Session s = new Session("s2-rb-" + i, ch, Stage.GATEWAY);
            rbChannels.add(ch);
            gwRollback.onPacket(s, buildLogonPacket("rb_acct_" + i, "WrongPass#" + i));
          }
          check(rollbackPool.submitted.get() == 2, "S2-rollback: IP 配额=2 仅允许 2 条入队");
          check(
              gwRollback.inFlightAccountCount("rb_acct_2") == 0,
              "S2-rollback: IP 配额失败时必须原子回滚账号配额");
          rollbackPool.releaseAll();
          awaitPoolIdle(rollbackPool, 2);
          assertZeroTrackedQuotas(gwRollback, "S2-rollback");
        } finally {
          for (EmbeddedChannel ch : rbChannels) {
            ch.finishAndReleaseAll();
          }
        }
      } finally {
        rollbackPool.releaseAll();
        rollbackPool.shutdownNow();
      }
    } finally {
      pool.releaseAll();
      pool.shutdownNow();
    }
  }

  private static void testScenario3WorkerSecondaryLockoutShortCircuit(GameContext ctx)
      throws Exception {
    AtomicLong fakeNow = new AtomicLong(1_700_200_000_000L);
    LoginRateLimiter limiter = new LoginRateLimiter(5, 7, 60_000L, 60_000L, 64, fakeNow::get);
    GatePool pool = new GatePool(10, "s3-auth");
    try {
      GatewayHandler gateway = new GatewayHandler(ctx, pool, limiter, 2, 8);
      EmbeddedChannel ch1 = channelWithRemoteIp("198.51.100.60");
      EmbeddedChannel ch2 = channelWithRemoteIp("198.51.100.60");
      try {
        Session s1 = new Session("s3-lock-1", ch1, Stage.GATEWAY);
        Session s2 = new Session("s3-lock-2", ch2, Stage.GATEWAY);
        // 入队时尚未锁定，提交正确密码
        gateway.onPacket(s1, buildLogonPacket("LockVictim", VALID_PASS));
        gateway.onPacket(s2, buildLogonPacket("lockvictim", VALID_PASS));
        check(pool.submitted.get() == 2, "S3: 入队前未锁定的两条请求进入队列");

        // 在 Worker 开始执行前触发账号冷却锁定
        for (int i = 0; i < 5; i++) {
          limiter.recordFailure("LockVictim", "198.51.100.99");
        }
        check(limiter.checkLockout("LockVictim", "198.51.100.60") != null, "S3: 账号已进入锁定态");

        long startNanos = System.nanoTime();
        pool.releaseAll();
        awaitPoolIdle(pool, 2);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        awaitEmbeddedLogon(ch1, s1);
        awaitEmbeddedLogon(ch2, s2);

        check(s1.isRevoked() && !ch1.isActive() && s1.account().isEmpty(), "S3: 任务1命中二次锁定短路拒绝");
        check(s2.isRevoked() && !ch2.isActive() && s2.account().isEmpty(), "S3: 任务2命中二次锁定短路拒绝");
        check(elapsedMs < 2000L, "S3: 二次锁定短路不得执行昂贵 PBKDF2，耗时=" + elapsedMs + "ms");
        assertZeroTrackedQuotas(gateway, "S3-account");
      } finally {
        ch1.finishAndReleaseAll();
        ch2.finishAndReleaseAll();
      }

      // 验证 IP 维度二次冷却短路
      GatePool ipPool = new GatePool(10, "s3-ip-auth");
      try {
        GatewayHandler gwIp = new GatewayHandler(ctx, ipPool, limiter, 2, 8);
        EmbeddedChannel ipCh = channelWithRemoteIp("198.51.100.61");
        try {
          Session ipSess = new Session("s3-ip-lock", ipCh, Stage.GATEWAY);
          gwIp.onPacket(ipSess, buildLogonPacket("legit_user", VALID_PASS));
          check(ipPool.submitted.get() == 1, "S3-IP: 任务入队时 IP 尚未锁定");
          for (int i = 0; i < 7; i++) {
            limiter.recordFailure("other_ip_acc_" + i, "198.51.100.61");
          }
          ipPool.releaseAll();
          awaitPoolIdle(ipPool, 1);
          awaitEmbeddedLogon(ipCh, ipSess);
          check(
              ipSess.isRevoked() && !ipCh.isActive() && ipSess.account().isEmpty(),
              "S3-IP: Worker 复核命中 IP 锁定后立即短路拒绝");
          assertZeroTrackedQuotas(gwIp, "S3-ip");
        } finally {
          ipCh.finishAndReleaseAll();
        }
      } finally {
        ipPool.releaseAll();
        ipPool.shutdownNow();
      }
    } finally {
      pool.releaseAll();
      pool.shutdownNow();
    }
  }

  private static void testScenario4AllPathQuotaReclamation(GameContext ctx) throws Exception {
    // (a) RejectedExecutionException 路径回收
    CountDownLatch holdTiny = new CountDownLatch(1);
    CountDownLatch tinyStarted = new CountDownLatch(1);
    ThreadPoolExecutor tinyPool =
        new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
            r -> daemonThread(r, "s4-tiny"), new ThreadPoolExecutor.AbortPolicy());
    try {
      tinyPool.execute(
          () -> {
            tinyStarted.countDown();
            awaitQuietly(holdTiny);
          });
      check(tinyStarted.await(5, TimeUnit.SECONDS), "S4a: tinyPool 占位");
      tinyPool.execute(() -> {});

      GatewayHandler gwTiny = new GatewayHandler(ctx, tinyPool, new LoginRateLimiter(), 2, 4);
      EmbeddedChannel rejCh = channelWithRemoteIp("198.51.100.41");
      try {
        Session rej = new Session("s4-rej", rejCh, Stage.GATEWAY);
        gwTiny.onPacket(rej, buildLogonPacket("legit_user", VALID_PASS));
        check(rej.isRevoked() && !rejCh.isActive(), "S4a: 队列满载触发 RejectedExecutionException 拒绝");
        assertZeroTrackedQuotas(gwTiny, "S4a-rejected");
      } finally {
        rejCh.finishAndReleaseAll();
      }
    } finally {
      holdTiny.countDown();
      tinyPool.shutdownNow();
    }

    // (b) 提前断连 + (c) 认证失败 + (d) 认证成功 + (e) 空 IP 全路径回收
    GatePool pool = new GatePool(10, "s4-paths");
    try {
      GatewayHandler gateway = new GatewayHandler(ctx, pool, new LoginRateLimiter(), 2, 4);

      // (b) 会话在 Worker 执行前关闭
      EmbeddedChannel discCh = channelWithRemoteIp("198.51.100.42");
      try {
        Session disc = new Session("s4-disc", discCh, Stage.GATEWAY);
        gateway.onPacket(disc, buildLogonPacket("legit_user", VALID_PASS));
        discCh.close();
        pool.releaseAll();
        awaitPoolIdle(pool, 1);
        assertZeroTrackedQuotas(gateway, "S4b-disconnected");
      } finally {
        discCh.finishAndReleaseAll();
      }

      // (c) 认证失败
      EmbeddedChannel failCh = channelWithRemoteIp("198.51.100.42");
      try {
        Session fail = new Session("s4-fail", failCh, Stage.GATEWAY);
        gateway.onPacket(fail, buildLogonPacket("legit_user", "WrongPass#999"));
        awaitPoolIdle(pool, 2);
        awaitEmbeddedLogon(failCh, fail);
        check(fail.isRevoked() && !failCh.isActive(), "S4c: 错密认证失败拒绝");
        assertZeroTrackedQuotas(gateway, "S4c-auth-failure");
      } finally {
        failCh.finishAndReleaseAll();
      }

      // (d) 认证成功
      EmbeddedChannel okCh = channelWithRemoteIp("198.51.100.42");
      try {
        Session ok = new Session("s4-ok", okCh, Stage.GATEWAY);
        gateway.onPacket(ok, buildLogonPacket("legit_user", VALID_PASS));
        awaitPoolIdle(pool, 3);
        awaitEmbeddedLogon(okCh, ok);
        check("legit_user".equals(ok.account()) && !ok.isRevoked(), "S4d: 后续合法登录成功");
        assertZeroTrackedQuotas(gateway, "S4d-auth-success");
      } finally {
        okCh.finishAndReleaseAll();
      }

      // (e) 空 IP（无 InetSocketAddress 的 EmbeddedChannel）仍受账号配额约束且正常回收
      EmbeddedChannel emptyIpCh = new EmbeddedChannel();
      try {
        Session emptyIp = new Session("s4-empty-ip", emptyIpCh, Stage.GATEWAY);
        gateway.onPacket(emptyIp, buildLogonPacket("legit_user", VALID_PASS));
        awaitPoolIdle(pool, 4);
        awaitEmbeddedLogon(emptyIpCh, emptyIp);
        check("legit_user".equals(emptyIp.account()), "S4e: 空 IP 通道可正常认证");
        assertZeroTrackedQuotas(gateway, "S4e-empty-ip");
      } finally {
        emptyIpCh.finishAndReleaseAll();
      }
    } finally {
      pool.releaseAll();
      pool.shutdownNow();
    }
  }

  private static void testScenario5ConnectSendInstantDisconnectAntiBypass(GameContext ctx)
      throws Exception {
    GatePool pool = new GatePool(10, "s5-auth");
    try {
      GatewayHandler gateway = new GatewayHandler(ctx, pool, new LoginRateLimiter(), 2, 2);
      EmbeddedChannel ch0 = channelWithRemoteIp("198.51.100.70");
      EmbeddedChannel ch1 = channelWithRemoteIp("198.51.100.70");
      EmbeddedChannel chBypass = channelWithRemoteIp("198.51.100.70");
      try {
        Session s0 = new Session("s5-flash-0", ch0, Stage.GATEWAY);
        Session s1 = new Session("s5-flash-1", ch1, Stage.GATEWAY);
        gateway.onPacket(s0, buildLogonPacket("flash_0", "WrongPass#0"));
        gateway.onPacket(s1, buildLogonPacket("flash_1", "WrongPass#1"));
        check(pool.submitted.get() == 2, "S5: 前 2 条发包进入队列");

        // 攻击者发包后立即秒断并触发 onDisconnect
        ch0.close();
        ch1.close();
        gateway.onDisconnect(s0);
        gateway.onDisconnect(s1);

        check(gateway.inFlightIpCount("198.51.100.70") == 2, "S5: 秒断后队列中任务配额不得被提前释放");
        check(gateway.inFlightAccountCount("flash_0") == 1, "S5: 秒断后 flash_0 配额仍保持占位");
        check(gateway.inFlightAccountCount("flash_1") == 1, "S5: 秒断后 flash_1 配额仍保持占位");

        // 尝试借秒断绕过配额继续提交第 3 条 -> 必须被拒绝
        Session sBypass = new Session("s5-bypass", chBypass, Stage.GATEWAY);
        gateway.onPacket(sBypass, buildLogonPacket("flash_2", "WrongPass#2"));
        check(pool.submitted.get() == 2, "S5: 秒断无法绕过在途配额继续塞入 authExecutor");
        check(sBypass.isRevoked() && !chBypass.isActive(), "S5: 第 3 条绕过请求被立即拒绝");

        // 放行 Worker，两条已断连任务退出后配额归零，后续合法登录恢复正常
        pool.releaseAll();
        awaitPoolIdle(pool, 2);
        assertZeroTrackedQuotas(gateway, "S5-after-drain");

        EmbeddedChannel okCh = channelWithRemoteIp("198.51.100.70");
        try {
          Session ok = new Session("s5-ok", okCh, Stage.GATEWAY);
          gateway.onPacket(ok, buildLogonPacket("legit_user", VALID_PASS));
          awaitPoolIdle(pool, 3);
          awaitEmbeddedLogon(okCh, ok);
          check("legit_user".equals(ok.account()) && !ok.isRevoked(), "S5: 任务退出归零后后续合法登录恢复");
          assertZeroTrackedQuotas(gateway, "S5-final");
        } finally {
          okCh.finishAndReleaseAll();
        }
      } finally {
        ch0.finishAndReleaseAll();
        ch1.finishAndReleaseAll();
        chBypass.finishAndReleaseAll();
      }
    } finally {
      pool.releaseAll();
      pool.shutdownNow();
    }
  }

  private static void assertZeroTrackedQuotas(GatewayHandler gateway, String tag) {
    check(gateway.trackedInFlightAccountKeys() == 0, tag + ": 账号配额表无空键残留");
    check(gateway.trackedInFlightIpKeys() == 0, tag + ": IP 配额表无空键残留");
  }

  private static final class GatePool extends ThreadPoolExecutor {
    private final CountDownLatch gate = new CountDownLatch(1);
    private final AtomicInteger submitted = new AtomicInteger();
    private final AtomicInteger completed = new AtomicInteger();

    private GatePool(int queueCapacity, String threadName) {
      super(
          1,
          1,
          0L,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(queueCapacity),
          r -> daemonThread(r, threadName),
          new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public void execute(Runnable command) {
      submitted.incrementAndGet();
      super.execute(
          () -> {
            awaitQuietly(gate);
            try {
              command.run();
            } finally {
              completed.incrementAndGet();
            }
          });
    }

    private void releaseAll() {
      gate.countDown();
    }
  }

  private static void awaitPoolIdle(GatePool pool, int expectedCompleted)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      if (pool.completed.get() >= expectedCompleted) {
        return;
      }
      Thread.sleep(10L);
    }
    check(
        pool.completed.get() >= expectedCompleted,
        "pool completed=" + pool.completed.get() + " expected=" + expectedCompleted);
  }

  private static void awaitEmbeddedLogon(EmbeddedChannel ch, Session session)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      ch.runPendingTasks();
      if (!session.account().isEmpty() || session.isRevoked() || !ch.isActive()) {
        return;
      }
      Thread.sleep(10L);
    }
    ch.runPendingTasks();
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static Thread daemonThread(Runnable r, String name) {
    Thread t = new Thread(r, name);
    t.setDaemon(true);
    return t;
  }

  private static EmbeddedChannel channelWithRemoteIp(String ip) {
    InetSocketAddress remote = new InetSocketAddress(ip, 45001);
    return new EmbeddedChannel() {
      @Override
      public SocketAddress remoteAddress() {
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
    return new Packet(OP_LOGON, w.toByteArray());
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    String pwHash = GatewayHandler.hashSaltedPassword(VALID_PASS);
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
        insertAccount(ins, 2001L, "legit_user", pwHash);
        insertAccount(ins, 2002L, "Victim01", pwHash);
        insertAccount(ins, 2003L, "LockVictim", pwHash);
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
}
