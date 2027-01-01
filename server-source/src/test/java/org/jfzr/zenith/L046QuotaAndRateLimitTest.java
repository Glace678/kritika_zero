// 【模块职责】验证 ConnectionQuota、InboundRateLimiter 与 ConnectionHandler 的并发配额、阶段隔离、IP 规范化及突发限流加固。
// 【上游入口与下游输出】独立 main 入口直接驱动三个网络核心组件及 EmbeddedChannel，输出逐项断言结果。
// 【线程模型与不变量】100 线程并发压测后全局/阶段/单 IP 计数必须全部归零；单调时钟与负数校验不得赠送额度。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后以 java -cp ... org.jfzr.zenith.L046QuotaAndRateLimitTest 运行全量验证。
package org.jfzr.zenith;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.ConnectionQuota;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.net.ReadIdleHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L046QuotaAndRateLimitTest {
  private L046QuotaAndRateLimitTest() {}

  public static void main(String[] args) throws Exception {
    verify100ThreadConcurrentAcquireAndReleaseZeroDrift();
    verifyNonPositiveQuotaFallback();
    verifyIpNormalizationEquivalence();
    verifyStageIsolationProtectsGame();
    verifyRateLimiterNegativeBytesAndSubWindowAndRollback();
    verifyConnectionHandlerStickyPacketAndUnauthBytes();
    verifyGamePreAuthRateTierHeartbeatCloseAndPromotion();
    System.out.println("L046_QUOTA_AND_RATE_LIMIT_TEST=PASS");
  }

  private static void verify100ThreadConcurrentAcquireAndReleaseZeroDrift() throws Exception {
    ConnectionQuota quota = new ConnectionQuota(200, 10);
    int threadCount = 100;
    int opsPerThread = 50;
    ExecutorService pool = Executors.newFixedThreadPool(threadCount);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(threadCount);

    try {
      for (int t = 0; t < threadCount; t++) {
        final int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  awaitLatch(startGate);
                  Stage stage = switch (workerId % 3) {
                    case 0 -> Stage.WORLD_STATUS;
                    case 1 -> Stage.GATEWAY;
                    default -> Stage.GAME;
                  };
                  String ip = "10.0.0." + (workerId % 16);
                  for (int i = 0; i < opsPerThread; i++) {
                    ConnectionQuota.AcquireResult res =
                        quota.tryAcquire(stage, InetSocketAddress.createUnresolved(ip, 10000 + i));
                    if (res.allowed()) {
                      ConnectionQuota.Permit permit = res.permit();
                      require(permit != null, "allowed result missing permit");
                      // Simulate abnormal duplicate release from concurrent closeFuture & channelInactive.
                      permit.release();
                      permit.release();
                    }
                  }
                }));
      }
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    require(quota.activeTotal() == 0, "expected activeTotal==0, got " + quota.activeTotal());
    require(quota.activeEntryStage() == 0, "expected activeEntryStage==0, got " + quota.activeEntryStage());
    for (int i = 0; i < 16; i++) {
      String ip = "10.0.0." + i;
      require(quota.activeForIp(ip) == 0, "expected perIpCount==0 for " + ip + ", got " + quota.activeForIp(ip));
    }
    System.out.println("check1_concurrent_100_threads_zero_drift=ok");
  }

  private static void verifyNonPositiveQuotaFallback() {
    ConnectionQuota zeroQuota = new ConnectionQuota(0, 0);
    require(
        zeroQuota.maxGlobal() == ConnectionQuota.DEFAULT_MAX_GLOBAL,
        "maxGlobal<=0 did not fallback: " + zeroQuota.maxGlobal());
    require(
        zeroQuota.maxPerIp() == ConnectionQuota.DEFAULT_MAX_PER_IP,
        "maxPerIp<=0 did not fallback: " + zeroQuota.maxPerIp());

    ConnectionQuota negQuota = new ConnectionQuota(-100, -1);
    require(
        negQuota.maxGlobal() == ConnectionQuota.DEFAULT_MAX_GLOBAL,
        "negative maxGlobal did not fallback: " + negQuota.maxGlobal());
    require(
        negQuota.maxPerIp() == ConnectionQuota.DEFAULT_MAX_PER_IP,
        "negative maxPerIp did not fallback: " + negQuota.maxPerIp());

    List<ConnectionQuota.Permit> permits = new ArrayList<>();
    try {
      for (int i = 0; i < ConnectionQuota.DEFAULT_MAX_PER_IP; i++) {
        ConnectionQuota.AcquireResult r = negQuota.tryAcquire(Stage.GAME, "192.168.1.10");
        require(r.allowed(), "permit " + i + " should be allowed under fallback perIp");
        permits.add(r.permit());
      }
      ConnectionQuota.AcquireResult overflow = negQuota.tryAcquire(Stage.GAME, "192.168.1.10");
      require(!overflow.allowed() && "per_ip_limit".equals(overflow.reason()), "fallback perIp cap did not enforce");
    } finally {
      permits.forEach(ConnectionQuota.Permit::release);
    }

    String prevGlobal = System.getProperty(ConnectionQuota.PROP_MAX_GLOBAL);
    String prevPerIp = System.getProperty(ConnectionQuota.PROP_MAX_PER_IP);
    try {
      System.setProperty(ConnectionQuota.PROP_MAX_GLOBAL, "0");
      System.setProperty(ConnectionQuota.PROP_MAX_PER_IP, "-5");
      ConnectionQuota shared = ConnectionQuota.shared();
      require(
          shared.maxGlobal() == ConnectionQuota.DEFAULT_MAX_GLOBAL,
          "system property maxConnections=0 bypassed fallback");
      require(
          shared.maxPerIp() == ConnectionQuota.DEFAULT_MAX_PER_IP,
          "system property maxConnectionsPerIp=-5 bypassed fallback");
    } finally {
      restoreProp(ConnectionQuota.PROP_MAX_GLOBAL, prevGlobal);
      restoreProp(ConnectionQuota.PROP_MAX_PER_IP, prevPerIp);
    }
    System.out.println("check2_non_positive_quota_fallback=ok");
  }

  private static void verifyIpNormalizationEquivalence() throws Exception {
    byte[] rawMapped = new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 127, 0, 0, 1};
    InetAddress mappedAddr = Inet6Address.getByAddress(null, rawMapped, -1);
    String extractedMapped = ConnectionQuota.extractRemoteIp(new InetSocketAddress(mappedAddr, 5000));
    require("127.0.0.1".equals(extractedMapped), "raw 16-byte mapped IPv6 not normalized: " + extractedMapped);

    String unresolvedMapped =
        ConnectionQuota.extractRemoteIp(InetSocketAddress.createUnresolved("::ffff:127.0.0.1", 5000));
    require("127.0.0.1".equals(unresolvedMapped), "unresolved ::ffff:127.0.0.1 not normalized: " + unresolvedMapped);

    String fullMapped = ConnectionQuota.normalizeIp("0:0:0:0:0:FFFF:127.0.0.1");
    require("127.0.0.1".equals(fullMapped), "full IPv4-mapped IPv6 not normalized: " + fullMapped);

    String zoneEth0 =
        ConnectionQuota.extractRemoteIp(InetSocketAddress.createUnresolved("fe80::1%eth0", 5000));
    String zoneEth1 =
        ConnectionQuota.extractRemoteIp(InetSocketAddress.createUnresolved("fe80::1%eth1", 5000));
    require(zoneEth0.equals(zoneEth1), "zoneId variants did not match: " + zoneEth0 + " vs " + zoneEth1);
    require(!zoneEth0.contains("%"), "zoneId was not stripped: " + zoneEth0);

    ConnectionQuota quota = new ConnectionQuota(10, 2);
    var p1 = quota.tryAcquire(Stage.GAME, InetSocketAddress.createUnresolved("127.0.0.1", 1001));
    var p2 = quota.tryAcquire(Stage.GAME, InetSocketAddress.createUnresolved("::ffff:127.0.0.1", 1002));
    var p3 = quota.tryAcquire(Stage.GAME, new InetSocketAddress(mappedAddr, 1003));
    require(p1.allowed() && p2.allowed() && !p3.allowed(), "IPv4 and ::ffff:127.0.0.1 not in same bucket");
    require("per_ip_limit".equals(p3.reason()), "expected per_ip_limit, got " + p3.reason());
    require(quota.activeForIp("127.0.0.1") == 2 && quota.activeForIp("::ffff:127.0.0.1") == 2, "alias count mismatch");
    p1.permit().release();
    p2.permit().release();

    var z1 = quota.tryAcquire(Stage.GAME, InetSocketAddress.createUnresolved("fe80::1%eth0", 2001));
    var z2 = quota.tryAcquire(Stage.GAME, InetSocketAddress.createUnresolved("fe80::1%eth1", 2002));
    var z3 = quota.tryAcquire(Stage.GAME, InetSocketAddress.createUnresolved("FE80:0:0:0:0:0:0:1%lo0", 2003));
    require(z1.allowed() && z2.allowed() && !z3.allowed(), "fe80::1%eth0 and %eth1 not in same bucket");
    require("per_ip_limit".equals(z3.reason()), "expected per_ip_limit for zone alias, got " + z3.reason());
    z1.permit().release();
    z2.permit().release();
    require(quota.activeTotal() == 0, "quota leaked after normalization test");
    System.out.println("check3_ip_normalization=ok");
  }

  private static void verifyStageIsolationProtectsGame() {
    ConnectionQuota quota = new ConnectionQuota(100, 100);
    int expectedEntryCap = quota.maxEntryStage();
    require(expectedEntryCap == 35, "expected 35% entry cap for 100 pool, got " + expectedEntryCap);

    List<ConnectionQuota.Permit> entryPermits = new ArrayList<>();
    List<ConnectionQuota.Permit> gamePermits = new ArrayList<>();
    try {
      for (int i = 0; i < expectedEntryCap; i++) {
        Stage stage = (i % 2 == 0) ? Stage.WORLD_STATUS : Stage.GATEWAY;
        var res = quota.tryAcquire(stage, "10.1.0." + (i + 1));
        require(res.allowed(), "entry stage acquire failed at " + i);
        entryPermits.add(res.permit());
      }
      var wsOverflow = quota.tryAcquire(Stage.WORLD_STATUS, "10.1.1.1");
      var gwOverflow = quota.tryAcquire(Stage.GATEWAY, "10.1.1.2");
      require(!wsOverflow.allowed() && "stage_limit".equals(wsOverflow.reason()), "WORLD_STATUS not capped by stage_limit");
      require(!gwOverflow.allowed() && "stage_limit".equals(gwOverflow.reason()), "GATEWAY not capped by stage_limit");

      // GAME must still be able to acquire the remaining 65% slots.
      for (int i = 0; i < 65; i++) {
        var gameRes = quota.tryAcquire(Stage.GAME, "10.2.0." + (i + 1));
        require(gameRes.allowed(), "GAME connection starved at " + i);
        gamePermits.add(gameRes.permit());
      }
      var globalOverflow = quota.tryAcquire(Stage.GAME, "10.2.1.1");
      require(!globalOverflow.allowed() && "global_limit".equals(globalOverflow.reason()), "global limit not enforced");
    } finally {
      entryPermits.forEach(ConnectionQuota.Permit::release);
      gamePermits.forEach(ConnectionQuota.Permit::release);
    }
    require(quota.activeTotal() == 0 && quota.activeEntryStage() == 0, "stage isolation leaked permits");
    System.out.println("check4_stage_isolation=ok");
  }

  private static void verifyRateLimiterNegativeBytesAndSubWindowAndRollback() {
    InboundRateLimiter gameLimiter = new InboundRateLimiter(Stage.GAME);
    require(
        gameLimiter.maxBytesPerSec() == InboundRateLimiter.DEFAULT_MAX_BPS_UNAUTH
            && gameLimiter.maxFramesPerSec() == InboundRateLimiter.DEFAULT_MAX_PPS_GATEWAY
            && gameLimiter.maxBurstFramesPer100Ms() == InboundRateLimiter.DEFAULT_MAX_BURST_GATEWAY,
        "unauth GAME limiter did not start at pre-auth tier");
    gameLimiter.promoteAuthenticated();
    long t0 = TimeUnit.SECONDS.toNanos(100);
    require(gameLimiter.tryConsumeBytes(t0, 1024), "initial valid bytes rejected");
    require(!gameLimiter.tryConsumeBytes(t0, -1), "negative bytes (-1) must be rejected");
    require(!gameLimiter.tryConsumeBytes(t0, -1024), "negative bytes (-1024) must be rejected");
    require(!gameLimiter.tryConsumeBytes(t0, Integer.MIN_VALUE), "MIN_VALUE bytes must be rejected");
    require(!gameLimiter.tryConsumeBytes(-50), "1-arg negative bytes must be rejected");
    require(gameLimiter.windowBytes() == 1024, "negative bytes altered windowBytes: " + gameLimiter.windowBytes());

    // <1ms burst on GAME must be capped at 40 frames/100ms, NOT 200.
    for (int i = 0; i < InboundRateLimiter.DEFAULT_MAX_BURST_GAME; i++) {
      require(gameLimiter.tryConsumeFrame(t0 + i * 10_000L), "GAME sub-window frame rejected at " + i);
    }
    require(
        !gameLimiter.tryConsumeFrame(t0 + 500_000L),
        "41st frame within <1ms must be rejected by 100ms sub-window cap");

    // Clock rollback must NOT grant extra quota.
    long rolledBack = t0 - TimeUnit.SECONDS.toNanos(5);
    require(!gameLimiter.tryConsumeFrame(rolledBack), "clock rollback must not grant extra frame quota");
    require(gameLimiter.windowFrames() == 40, "clock rollback cleared windowFrames: " + gameLimiter.windowFrames());

    // Advancing 100ms from the reset rollback baseline opens a fresh sub-window bucket.
    long after100Ms = rolledBack + TimeUnit.MILLISECONDS.toNanos(100);
    require(gameLimiter.tryConsumeFrame(after100Ms), "frame after 100ms sub-window advance should succeed");

    // Unauthenticated stages enforce 16 KiB/s byte quota and <=16 frames/100ms burst cap.
    InboundRateLimiter wsLimiter = new InboundRateLimiter(Stage.WORLD_STATUS);
    InboundRateLimiter gwLimiter = new InboundRateLimiter(Stage.GATEWAY);
    require(wsLimiter.maxBytesPerSec() == 16 * 1024, "WORLD_STATUS maxBps != 16KiB/s: " + wsLimiter.maxBytesPerSec());
    require(gwLimiter.maxBytesPerSec() == 16 * 1024, "GATEWAY maxBps != 16KiB/s: " + gwLimiter.maxBytesPerSec());
    require(gwLimiter.maxBurstFramesPer100Ms() <= 16, "GATEWAY burst cap > 16: " + gwLimiter.maxBurstFramesPer100Ms());
    require(gwLimiter.tryConsumeBytes(t0, 16 * 1024), "16KiB exact should pass");
    require(!gwLimiter.tryConsumeBytes(t0, 1), "16KiB + 1B should fail for GATEWAY");
    System.out.println("check5_rate_limiter_subwindow_negative_rollback=ok");
  }

  private static void verifyConnectionHandlerStickyPacketAndUnauthBytes() {
    SessionManager sessions = new SessionManager();
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(50));

    // 1) Unauthenticated GATEWAY sticky packet (64 frames): must cap at <= 8 and close immediately.
    AtomicInteger unauthDispatches = new AtomicInteger();
    ConnectionHandler unauthHandler =
        new ConnectionHandler(sessions, codec, opcodes, Stage.GATEWAY, countingHandler(Stage.GATEWAY, "", unauthDispatches), clock::get);
    EmbeddedChannel unauthChannel = new EmbeddedChannel(unauthHandler);
    try {
      ByteBuf sticky64 = coalescedFrames(64, 8);
      unauthChannel.writeInbound(sticky64);
      unauthChannel.runPendingTasks();
      require(sticky64.refCnt() == 0, "unauth sticky ByteBuf leaked");
      require(unauthDispatches.get() == 8, "expected 8 unauth dispatches, got " + unauthDispatches.get());
      require(!unauthChannel.isActive(), "unauth sticky packet did not disconnect channel");
      require(unauthHandler.bufferedBytes() == 0 && sessions.size() == 0, "unauth sticky leaked state");
    } finally {
      unauthChannel.finishAndReleaseAll();
    }

    // 2) Authenticated GAME sticky packet (64 frames): single channelRead must dispatch <= 16 synchronously.
    AtomicInteger gameDispatches = new AtomicInteger();
    ConnectionHandler gameHandler =
        new ConnectionHandler(
            sessions, codec, opcodes, Stage.GAME, countingHandler(Stage.GAME, "player1", gameDispatches), clock::get);
    EmbeddedChannel gameChannel = new EmbeddedChannel(gameHandler);
    try {
      ByteBuf sticky64 = coalescedFrames(64, 8);
      gameChannel.writeInbound(sticky64);
      require(sticky64.refCnt() == 0, "game sticky ByteBuf leaked");
      require(
          gameDispatches.get() == 16,
          "expected <=16 synchronous dispatches in single channelRead, got " + gameDispatches.get());
      require(gameChannel.isActive() && gameHandler.bufferedBytes() > 0, "authenticated GAME should yield, not immediately close at 16");

      // Advancing scheduled 1ms EventLoop turns drains up to the 40-frame 100ms burst cap, then closes on frame 41.
      for (int step = 0; step < 3 && gameChannel.isActive(); step++) {
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
        gameChannel.advanceTimeBy(1, TimeUnit.MILLISECONDS);
        gameChannel.runScheduledPendingTasks();
      }
      gameChannel.runPendingTasks();
      require(
          gameDispatches.get() == InboundRateLimiter.DEFAULT_MAX_BURST_GAME,
          "expected 40 total dispatches before 100ms burst cap disconnect, got " + gameDispatches.get());
      require(!gameChannel.isActive(), "64-frame burst on GAME did not disconnect after 100ms burst cap");
      require(gameHandler.bufferedBytes() == 0 && sessions.size() == 0, "GAME burst leaked state");
    } finally {
      gameChannel.finishAndReleaseAll();
    }

    // 3) Unauthenticated WORLD_STATUS tight byte quota (> 16 KiB/s) disconnects.
    AtomicInteger wsDispatches = new AtomicInteger();
    ConnectionHandler wsHandler =
        new ConnectionHandler(
            sessions, codec, opcodes, Stage.WORLD_STATUS, countingHandler(Stage.WORLD_STATUS, "", wsDispatches), clock::get);
    EmbeddedChannel wsChannel = new EmbeddedChannel(wsHandler);
    try {
      ByteBuf over16KiB = Unpooled.buffer(17 * 1024).writeZero(17 * 1024);
      wsChannel.writeInbound(over16KiB);
      wsChannel.runPendingTasks();
      require(over16KiB.refCnt() == 0, "unauth byte-cap ByteBuf leaked");
      require(!wsChannel.isActive(), "WORLD_STATUS >16KiB/s did not disconnect");
      require(wsHandler.bufferedBytes() == 0 && sessions.size() == 0, "WORLD_STATUS byte-cap leaked state");
    } finally {
      wsChannel.finishAndReleaseAll();
    }
    System.out.println("check6_connection_handler_sticky_and_unauth_bps=ok");
  }

  private static void verifyGamePreAuthRateTierHeartbeatCloseAndPromotion() {
    // 1) InboundRateLimiter(Stage.GAME) 预认证初始档位、提档幂等且保留当前窗口计数、reset 回退预认证档位。
    InboundRateLimiter limiter = new InboundRateLimiter(Stage.GAME);
    long t0 = TimeUnit.SECONDS.toNanos(200);
    require(
        limiter.maxBytesPerSec() == InboundRateLimiter.DEFAULT_MAX_BPS_UNAUTH,
        "pre-auth GAME maxBps != 16KiB/s: " + limiter.maxBytesPerSec());
    require(
        limiter.maxFramesPerSec() == InboundRateLimiter.DEFAULT_MAX_PPS_GATEWAY,
        "pre-auth GAME maxPps != 32: " + limiter.maxFramesPerSec());
    require(
        limiter.maxBurstFramesPer100Ms() == InboundRateLimiter.DEFAULT_MAX_BURST_GATEWAY,
        "pre-auth GAME maxBurst != 16: " + limiter.maxBurstFramesPer100Ms());
    require(
        limiter.maxFramesPerRead() == InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH,
        "pre-auth GAME maxFramesPerRead != 8: " + limiter.maxFramesPerRead());
    require(limiter.tryConsumeBytes(t0, 16 * 1024), "pre-auth GAME 16KiB exact should pass");
    require(!limiter.tryConsumeBytes(t0, 1), "pre-auth GAME 16KiB+1B must be rejected");
    for (int i = 0; i < InboundRateLimiter.DEFAULT_MAX_BURST_GATEWAY; i++) {
      require(limiter.tryConsumeFrame(t0), "pre-auth GAME burst frame rejected at " + i);
    }
    require(!limiter.tryConsumeFrame(t0), "pre-auth GAME 17th frame in 100ms must be rejected");

    // 提档幂等，且必须保留当前窗口已消耗的 16KiB 与 16 帧计数（不赠送额度）。
    limiter.promoteAuthenticated();
    limiter.promoteAuthenticated();
    require(
        limiter.maxBytesPerSec() == InboundRateLimiter.DEFAULT_MAX_BPS,
        "promoted GAME maxBps != 256KiB/s: " + limiter.maxBytesPerSec());
    require(
        limiter.maxFramesPerSec() == InboundRateLimiter.DEFAULT_MAX_PPS_GAME,
        "promoted GAME maxPps != 200: " + limiter.maxFramesPerSec());
    require(
        limiter.maxBurstFramesPer100Ms() == InboundRateLimiter.DEFAULT_MAX_BURST_GAME,
        "promoted GAME maxBurst != 40: " + limiter.maxBurstFramesPer100Ms());
    require(
        limiter.maxFramesPerRead() == InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_GAME,
        "promoted GAME maxFramesPerRead != 16: " + limiter.maxFramesPerRead());
    require(
        limiter.windowBytes() == 16 * 1024 && limiter.windowFrames() == 16,
        "promoteAuthenticated cleared existing window counters");
    require(
        limiter.tryConsumeBytes(t0, InboundRateLimiter.DEFAULT_MAX_BPS - 16 * 1024),
        "promoted GAME remaining byte quota rejected");
    require(!limiter.tryConsumeBytes(t0, 1), "promoted GAME byte quota exceeded should fail");
    for (int i = 16; i < InboundRateLimiter.DEFAULT_MAX_BURST_GAME; i++) {
      require(limiter.tryConsumeFrame(t0), "promoted GAME remaining burst frame rejected at " + i);
    }
    require(!limiter.tryConsumeFrame(t0), "promoted GAME 41st frame in 100ms must be rejected");
    limiter.reset();
    require(
        limiter.maxBytesPerSec() == InboundRateLimiter.DEFAULT_MAX_BPS_UNAUTH
            && limiter.maxFramesPerSec() == InboundRateLimiter.DEFAULT_MAX_PPS_GATEWAY
            && limiter.maxBurstFramesPer100Ms() == InboundRateLimiter.DEFAULT_MAX_BURST_GATEWAY,
        "reset() did not revert GAME limiter to pre-auth tier");

    SessionManager sessions = new SessionManager();
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    byte[] heartbeatFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);

    // 2) 未认证 Stage.GAME 连接：超过 16 KiB/s 立即断开。
    AtomicLong clock1 = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
    AtomicInteger unauthGameDispatches = new AtomicInteger();
    ConnectionHandler unauthByteHandler =
        new ConnectionHandler(
            sessions,
            codec,
            opcodes,
            Stage.GAME,
            countingHandler(Stage.GAME, "", unauthGameDispatches),
            clock1::get);
    EmbeddedChannel unauthByteChannel = new EmbeddedChannel(unauthByteHandler);
    try {
      ByteBuf over16KiB = Unpooled.buffer(17 * 1024).writeZero(17 * 1024);
      unauthByteChannel.writeInbound(over16KiB);
      unauthByteChannel.runPendingTasks();
      require(over16KiB.refCnt() == 0, "unauth GAME over-16KiB ByteBuf leaked");
      require(!unauthByteChannel.isActive(), "unauth GAME >16KiB/s did not disconnect");
      require(
          unauthByteHandler.bufferedBytes() == 0 && sessions.size() == 0,
          "unauth GAME byte-cap leaked state");
    } finally {
      unauthByteChannel.finishAndReleaseAll();
    }

    // 3) 未认证 Stage.GAME 连接：收到伪造心跳帧立即关闭通道。
    AtomicLong clock2 = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
    AtomicInteger unauthHbDispatches = new AtomicInteger();
    ConnectionHandler unauthHbHandler =
        new ConnectionHandler(
            sessions,
            codec,
            opcodes,
            Stage.GAME,
            countingHandler(Stage.GAME, "", unauthHbDispatches),
            clock2::get);
    EmbeddedChannel unauthHbChannel = new EmbeddedChannel(unauthHbHandler);
    try {
      ByteBuf hbBuf = Unpooled.wrappedBuffer(heartbeatFrame);
      unauthHbChannel.writeInbound(hbBuf);
      unauthHbChannel.runPendingTasks();
      require(hbBuf.refCnt() == 0, "unauth GAME heartbeat ByteBuf leaked");
      require(!unauthHbChannel.isActive(), "unauth GAME heartbeat did not close channel");
      require(
          unauthHbHandler.bufferedBytes() == 0 && sessions.size() == 0,
          "unauth GAME heartbeat close leaked state");
    } finally {
      unauthHbChannel.finishAndReleaseAll();
    }

    // 4) Stage.GAME 经首包认证后自动提档：支持 >16 KiB/s 与 40 帧/100ms 突发，且已认证心跳正常保活。
    AtomicLong clock3 = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
    AtomicInteger authDispatches = new AtomicInteger();
    int opAuthSim = 0x6201;
    StageHandler authOnSwitchHandler =
        new StageHandler() {
          @Override
          public Stage stage() {
            return Stage.GAME;
          }

          @Override
          public void onConnect(Session session) {}

          @Override
          public void onPacket(Session session, Packet packet) {
            authDispatches.incrementAndGet();
            if (packet.opcode() == opAuthSim) {
              session.account("promoted_player");
            }
          }
        };
    ConnectionHandler authHandler =
        new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, authOnSwitchHandler, clock3::get);
    EmbeddedChannel authChannel = new EmbeddedChannel();
    authChannel.freezeTime();
    authChannel
        .pipeline()
        .addLast(
            "readIdle",
            new ReadIdleHandler(
                TimeUnit.SECONDS.toNanos(45), TimeUnit.SECONDS.toNanos(10), clock3::get));
    authChannel.pipeline().addLast("connection", authHandler);
    authChannel.pipeline().fireChannelActive();
    try {
      // 未认证首包（切线鉴权）体积远低于 16 KiB，正常通过并触发 syncAuthenticationState() 提档。
      byte[] authFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opAuthSim, new byte[64]);
      authChannel.writeInbound(Unpooled.wrappedBuffer(authFrame));
      require(authDispatches.get() == 1 && authChannel.isActive(), "GAME auth packet failed");

      // 提档后可接受 32 KiB 帧（> 16 KiB 预认证上限，远低于 256 KiB/s 满额上限）。
      byte[] largeAuthFrame =
          FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0001, new byte[32 * 1024]);
      authChannel.writeInbound(Unpooled.wrappedBuffer(largeAuthFrame));
      require(
          authDispatches.get() == 2 && authChannel.isActive(),
          "promoted GAME connection rejected 32KiB frame");

      // 推进 30s 后发送已认证心跳，确认保活且刷新 45s 读空闲。
      clock3.addAndGet(TimeUnit.SECONDS.toNanos(30));
      authChannel.advanceTimeBy(30, TimeUnit.SECONDS);
      authChannel.runScheduledPendingTasks();
      ByteBuf authHb = Unpooled.wrappedBuffer(heartbeatFrame);
      authChannel.writeInbound(authHb);
      require(authHb.refCnt() == 0, "auth GAME heartbeat ByteBuf leaked");
      require(authChannel.isActive(), "auth GAME heartbeat closed channel");

      // 再推进 30s（总计 60s > 45s），因心跳刷新了读空闲，连接应仍保持活跃。
      clock3.addAndGet(TimeUnit.SECONDS.toNanos(30));
      authChannel.advanceTimeBy(30, TimeUnit.SECONDS);
      authChannel.runScheduledPendingTasks();
      require(authChannel.isActive(), "auth GAME heartbeat did not refresh read idle");
    } finally {
      authChannel.finishAndReleaseAll();
    }
    System.out.println("check7_game_preauth_tier_heartbeat_and_promotion=ok");
  }

  private static StageHandler countingHandler(Stage stage, String account, AtomicInteger counter) {
    return new StageHandler() {
      @Override
      public Stage stage() {
        return stage;
      }

      @Override
      public void onConnect(Session session) {
        if (account != null && !account.isEmpty()) {
          session.account(account);
        }
      }

      @Override
      public void onPacket(Session session, Packet packet) {
        counter.incrementAndGet();
      }
    };
  }

  private static ByteBuf coalescedFrames(int count, int bodyBytes) {
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0001, new byte[bodyBytes]);
    ByteBuf buf = Unpooled.buffer(frame.length * count);
    for (int i = 0; i < count; i++) {
      buf.writeBytes(frame);
    }
    return buf;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted waiting for start gate", ex);
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
