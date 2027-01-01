// 【模块职责】验证单 IP 建连速率令牌桶在高频短连轮转、时钟回拨、负时间戳及大 IP 基数淘汰下的正确性。
// 【上游入口与下游输出】通过本地回环 TcpService 与单测直接驱动 ConnectionRateLimiter 并断言限流与零配额漂移。
// 【线程模型与不变量】覆盖单线程确定性时钟边界及多线程并发接入，确保桶表条目数严格有界且断连后资源归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 ConnectionRateLimiter 或 TcpService 接入逻辑后必须全量通过本回归。
package org.jfzr.net;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class ConnectionRateLimiterRegression {
  private ConnectionRateLimiterRegression() {}

  public static void main(String[] args) throws Exception {
    shortConnectionRotationBlockedAtIngress();
    clockRollbackAndNegativeNanoTimeBoundaries();
    multiIpCapacityAndTtlEvictionBounded();
    stageIsolationAndPropertyOverrides();
    normalLoginAndNatPlayersAllowed();
    ipv6Prefix64RotationSharesBucket();
    ipv4MappedIpv6MergesWithIpv4Bucket();
    globalCpsFallbackBlocksMultiSourceFlood();
    rateLimitRejectWarnThrottledOnLoopback();
    System.out.println("CONNECTION_RATE_LIMITER_REGRESSION=PASS");
  }

  private static void shortConnectionRotationBlockedAtIngress() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var handler = new CountingHandler(Stage.GATEWAY);
    var quota = new ConnectionQuota(64, 32);
    int cps = 8;
    int burst = 16;
    var rateLimiter = new ConnectionRateLimiter(cps, burst);
    byte[] probeFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6101, new byte[8]);

    try (var service =
        new TcpService(
            "127.0.0.1",
            0,
            Stage.GATEWAY,
            handler,
            null,
            null,
            null,
            quota,
            rateLimiter,
            TimeUnit.SECONDS.toMillis(5),
            () -> new ConnectionHandler(sessions, codec, null, Stage.GATEWAY, handler))) {
      service.start();
      int port = service.port();
      int attempts = 160;
      long startNanos = System.nanoTime();
      for (int i = 0; i < attempts; i++) {
        sendSingleShortConnFrame(port, probeFrame);
      }
      long elapsedNanos = Math.max(1L, System.nanoTime() - startNanos);
      await(
          () -> sessions.size() == 0 && quota.activeGlobal() == 0 && quota.activeForIp("127.0.0.1") == 0,
          "short-conn rotation cleanup");

      double elapsedSec = elapsedNanos / 1_000_000_000.0;
      int maxAllowed = burst + (int) Math.ceil(elapsedSec * cps);
      int accepted = handler.connects.get();
      int delivered = handler.packets.get();
      require(
          accepted <= maxAllowed,
          "accepted connections exceeded burst+ceil(elapsed*cps): accepted="
              + accepted
              + " maxAllowed="
              + maxAllowed);
      require(
          delivered <= maxAllowed,
          "delivered frames exceeded burst+ceil(elapsed*cps): delivered="
              + delivered
              + " maxAllowed="
              + maxAllowed);
      require(
          delivered < attempts / 2,
          "expected majority of 160 short connections blocked, delivered=" + delivered);
      require(
          quota.activeGlobal() == 0 && quota.activeForIp("127.0.0.1") == 0 && sessions.size() == 0,
          "quota or session leaked after short-conn rotation");
      System.out.printf(
          "short_conn_rotation attempts=%d accepted=%d delivered=%d maxAllowed=%d elapsed_ms=%.1f quota=%d sessions=%d%n",
          attempts, accepted, delivered, maxAllowed, elapsedSec * 1000.0, quota.activeGlobal(), sessions.size());
    }
  }

  private static void sendSingleShortConnFrame(int port, byte[] frame) {
    try (var socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
      socket.setSoTimeout(50);
      OutputStream out = socket.getOutputStream();
      out.write(frame);
      out.flush();
    } catch (IOException ignored) {
      // 超速连接在服务端入口被立即关闭，写或关闭抛 IOException 属预期行为。
    }
  }

  private static void clockRollbackAndNegativeNanoTimeBoundaries() {
    var now = new AtomicLong(-1_000_000_000_000L);
    var limiter = new ConnectionRateLimiter(4, 6, 128, TimeUnit.SECONDS.toNanos(60), now::get);

    for (int i = 0; i < 6; i++) {
      var res = limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1");
      require(res.allowed(), "negative nanoTime initial burst rejected at " + i);
    }
    var blocked = limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1");
    require(
        !blocked.allowed() && ConnectionRateLimiter.REASON_RATE_LIMITED.equals(blocked.reason()),
        "7th connect at same negative nanoTime must be rate limited");

    // 时钟回拨（delta < 0）不得补充令牌，也不得倒退水位。
    now.addAndGet(-TimeUnit.SECONDS.toNanos(5));
    require(!limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1").allowed(), "clock rollback refilled tokens");
    now.addAndGet(TimeUnit.SECONDS.toNanos(4));
    require(
        !limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1").allowed(),
        "advancing below previous high-water mark refilled tokens");

    // 回到原水位并推进 1 秒，应恰好补充 4 个令牌。
    now.addAndGet(TimeUnit.SECONDS.toNanos(2));
    for (int i = 0; i < 4; i++) {
      require(limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1").allowed(), "1s refill missing token " + i);
    }
    require(!limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1").allowed(), "refilled more than cps tokens");

    // 跨零点大跨度推进，验证不溢出且补满突发容量。
    now.set(10_000_000_000L);
    for (int i = 0; i < 6; i++) {
      require(limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1").allowed(), "zero-crossing refill failed at " + i);
    }
    require(!limiter.tryAcquire(Stage.GATEWAY, "10.1.0.1").allowed(), "zero-crossing exceeded burst");

    // 极端 Long.MIN_VALUE -> Long.MAX_VALUE 跨度防溢出验证。
    var extremeClock = new AtomicLong(Long.MIN_VALUE + 100L);
    var extremeLimiter =
        new ConnectionRateLimiter(10, 5, 16, TimeUnit.SECONDS.toNanos(60), extremeClock::get);
    for (int i = 0; i < 5; i++) {
      require(extremeLimiter.tryAcquire(Stage.GAME, "10.1.0.2").allowed(), "extreme min burst failed");
    }
    require(!extremeLimiter.tryAcquire(Stage.GAME, "10.1.0.2").allowed(), "extreme min cap failed");
    extremeClock.set(Long.MAX_VALUE - 100L);
    for (int i = 0; i < 5; i++) {
      require(extremeLimiter.tryAcquire(Stage.GAME, "10.1.0.2").allowed(), "extreme max refill failed");
    }
    System.out.println("clock_rollback_and_negative_nano_ok=true");
  }

  private static void multiIpCapacityAndTtlEvictionBounded() throws Exception {
    int maxEntries = 64;
    var now = new AtomicLong(1_000_000L);
    var limiter = new ConnectionRateLimiter(10, 20, maxEntries, TimeUnit.SECONDS.toNanos(60), now::get);

    // 1) 多线程大 IP 基数并发注入，严格校验表大小不超过上限。
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Void>> tasks = new ArrayList<>();
      for (int t = 0; t < 4; t++) {
        int workerId = t;
        tasks.add(
            () -> {
              for (int i = 0; i < 300; i++) {
                String ip = "192.168." + workerId + "." + i;
                limiter.tryAcquire(Stage.GATEWAY, ip);
                require(
                    limiter.trackedEntries() <= maxEntries,
                    "trackedEntries exceeded cap: " + limiter.trackedEntries());
              }
              return null;
            });
      }
      for (Future<Void> f : pool.invokeAll(tasks)) {
        f.get(5, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    require(
        limiter.trackedEntries() == maxEntries,
        "expected table filled to maxEntries=" + maxEntries + ", got " + limiter.trackedEntries());

    // 2) 超过空闲 TTL（60s）后惰性淘汰旧条目。
    now.addAndGet(TimeUnit.SECONDS.toNanos(61));
    require(limiter.tryAcquire(Stage.GATEWAY, "203.0.113.1").allowed(), "post-TTL connect failed");
    require(
        limiter.trackedEntries() == 1,
        "expired buckets were not lazily evicted, remaining=" + limiter.trackedEntries());
    System.out.println("multi_ip_bounded_and_ttl_evicted=true maxEntries=" + maxEntries);
  }

  private static void stageIsolationAndPropertyOverrides() {
    var now = new AtomicLong(5_000_000L);
    var limiter = new ConnectionRateLimiter(2, 2, 32, TimeUnit.SECONDS.toNanos(60), now::get);
    require(limiter.tryAcquire(Stage.GATEWAY, "10.2.0.1").allowed(), "gateway 1 failed");
    require(limiter.tryAcquire(Stage.GATEWAY, "10.2.0.1").allowed(), "gateway 2 failed");
    require(!limiter.tryAcquire(Stage.GATEWAY, "10.2.0.1").allowed(), "gateway 3 should block");
    // 同一 IP 切换至 GAME 阶段应拥有独立桶。
    require(limiter.tryAcquire(Stage.GAME, "10.2.0.1").allowed(), "game stage not isolated");

    String prevCps = System.getProperty(ConnectionRateLimiter.PROP_MAX_CPS_GATEWAY);
    String prevBurst = System.getProperty(ConnectionRateLimiter.PROP_MAX_BURST_GATEWAY);
    try {
      System.setProperty(ConnectionRateLimiter.PROP_MAX_CPS_GATEWAY, "2");
      System.setProperty(ConnectionRateLimiter.PROP_MAX_BURST_GATEWAY, "3");
      ConnectionRateLimiter shared = ConnectionRateLimiter.shared();
      shared.clear();
      for (int i = 0; i < 3; i++) {
        require(shared.tryAcquire(Stage.GATEWAY, "10.9.0.1").allowed(), "override burst failed at " + i);
      }
      require(!shared.tryAcquire(Stage.GATEWAY, "10.9.0.1").allowed(), "override burst did not block");

      // 传 <= 0 可关闭限流。
      System.setProperty(ConnectionRateLimiter.PROP_MAX_CPS_GATEWAY, "0");
      var disabled = shared.tryAcquire(Stage.GATEWAY, "10.9.0.1");
      require(
          disabled.allowed() && ConnectionRateLimiter.REASON_DISABLED.equals(disabled.reason()),
          "setting <= 0 did not disable rate limiter");
      shared.clear();
    } finally {
      restoreProperty(ConnectionRateLimiter.PROP_MAX_CPS_GATEWAY, prevCps);
      restoreProperty(ConnectionRateLimiter.PROP_MAX_BURST_GATEWAY, prevBurst);
    }
    System.out.println("stage_isolation_and_property_override_ok=true");
  }

  private static void normalLoginAndNatPlayersAllowed() {
    ConnectionRateLimiter shared = ConnectionRateLimiter.shared();
    shared.clear();
    // 模拟同局域网/网吧 8 名玩家通过同一 NAT 出口 IP 依次完成 WORLD_STATUS -> GATEWAY -> GAME 登录切图。
    String natIp = "198.51.100.10";
    for (int player = 0; player < 8; player++) {
      require(shared.tryAcquire(Stage.WORLD_STATUS, natIp).allowed(), "NAT worldstatus blocked at " + player);
      require(shared.tryAcquire(Stage.GATEWAY, natIp).allowed(), "NAT gateway blocked at " + player);
      require(shared.tryAcquire(Stage.GAME, natIp).allowed(), "NAT game blocked at " + player);
    }
    shared.clear();
    System.out.println("nat_shared_ip_normal_login_ok=true");
  }

  private static void ipv6Prefix64RotationSharesBucket() {
    var now = new AtomicLong(10_000_000L);
    // 极小 maxEntries=4，若按 /128 归桶则 16 个同 /64 地址轮转会不断触发 LRU 淘汰并重置 burst。
    var limiter = new ConnectionRateLimiter(2, 4, 4, TimeUnit.SECONDS.toNanos(60), now::get);
    int allowed = 0;
    int blocked = 0;
    for (int i = 1; i <= 16; i++) {
      String addr = i == 1 ? "[2001:0db8:0001:0002::1%eth0]" : ("2001:db8:1:2::" + Integer.toHexString(i));
      ConnectionRateLimiter.Decision decision = limiter.tryAcquire(Stage.GATEWAY, addr);
      if (i == 1) {
        require(
            "2001:db8:1:2:0:0:0:1".equals(decision.remoteIp()),
            "Decision.remoteIp should retain normalized IPv6, got " + decision.remoteIp());
      }
      if (decision.allowed()) {
        allowed++;
      } else {
        require(
            ConnectionRateLimiter.REASON_RATE_LIMITED.equals(decision.reason()),
            "expected per-ip rate limit reason, got " + decision.reason());
        blocked++;
      }
    }
    require(allowed == 4 && blocked == 12, "same /64 rotation should allow 4 and block 12, got " + allowed + "/" + blocked);
    require(limiter.trackedEntries() == 1, "same /64 addresses must share 1 bucket, got " + limiter.trackedEntries());

    // 不同 /64 前缀拥有独立桶。
    require(limiter.tryAcquire(Stage.GATEWAY, "2001:db8:1:3::1").allowed(), "distinct /64 prefix should be allowed");
    require(limiter.trackedEntries() == 2, "distinct /64 prefix should add 2nd bucket, got " + limiter.trackedEntries());

    // 异常 IPv6 字符串不抛异常并安全回退。
    require(
        "bad::ipv6::addr".equals(ConnectionRateLimiter.bucketKeyIp("bad::ipv6::addr")),
        "malformed IPv6 should fall back without throwing");
    require(
        "10.0.0.1".equals(ConnectionRateLimiter.bucketKeyIp("::ffff:10.0.0.1")),
        "IPv4-mapped IPv6 must never collapse into 0:0:0:0::/64");
    System.out.println("ipv6_prefix64_rotation_shared_bucket_ok=true trackedEntries=" + limiter.trackedEntries());
  }

  private static void ipv4MappedIpv6MergesWithIpv4Bucket() {
    var now = new AtomicLong(20_000_000L);
    var limiter = new ConnectionRateLimiter(2, 3, 16, TimeUnit.SECONDS.toNanos(60), now::get);

    var d1 = limiter.tryAcquire(Stage.GATEWAY, "10.0.0.1");
    var d2 = limiter.tryAcquire(Stage.GATEWAY, "::ffff:10.0.0.1");
    var d3 = limiter.tryAcquire(Stage.GATEWAY, "[::ffff:10.0.0.1]");
    var d4 = limiter.tryAcquire(Stage.GATEWAY, "10.0.0.1");

    require(d1.allowed() && "10.0.0.1".equals(d1.remoteIp()), "IPv4 first acquire failed");
    require(d2.allowed() && "10.0.0.1".equals(d2.remoteIp()), "IPv4-mapped second acquire failed");
    require(d3.allowed() && "10.0.0.1".equals(d3.remoteIp()), "bracketed IPv4-mapped third acquire failed");
    require(
        !d4.allowed() && ConnectionRateLimiter.REASON_RATE_LIMITED.equals(d4.reason()),
        "4th acquire across IPv4 and IPv4-mapped must be blocked");
    require(limiter.trackedEntries() == 1, "IPv4 and ::ffff:IPv4 must merge into 1 bucket, got " + limiter.trackedEntries());
    System.out.println("ipv4_mapped_ipv6_merged_bucket_ok=true trackedEntries=" + limiter.trackedEntries());
  }

  private static void globalCpsFallbackBlocksMultiSourceFlood() {
    var now = new AtomicLong(-5_000_000_000L);
    var limiter =
        new ConnectionRateLimiter(
            10, 20, 5, 10, 64, TimeUnit.SECONDS.toNanos(60), now::get);

    int allowed = 0;
    int globalBlocked = 0;
    for (int i = 1; i <= 20; i++) {
      var decision = limiter.tryAcquire(Stage.GATEWAY, "198.51.100." + i);
      if (decision.allowed()) {
        allowed++;
      } else {
        require(
            ConnectionRateLimiter.REASON_GLOBAL_RATE_LIMITED.equals(decision.reason()),
            "expected global rate limit reason, got " + decision.reason());
        require(
            decision.maxCps() == 5 && decision.maxBurst() == 10,
            "expected global limits in decision, got " + decision.maxCps() + "/" + decision.maxBurst());
        globalBlocked++;
      }
    }
    require(allowed == 10 && globalBlocked == 10, "expected 10 allowed and 10 global-blocked, got " + allowed + "/" + globalBlocked);
    // 不同 Stage 拥有独立全局桶。
    require(limiter.tryAcquire(Stage.GAME, "198.51.101.1").allowed(), "GAME global bucket should be isolated from GATEWAY");

    // 时钟回拨不补全局桶，推进 1 秒后精确补充 5 个全局令牌。
    now.addAndGet(-TimeUnit.SECONDS.toNanos(3));
    require(!limiter.tryAcquire(Stage.GATEWAY, "198.51.102.1").allowed(), "clock rollback refilled global bucket");
    now.addAndGet(TimeUnit.SECONDS.toNanos(4));
    for (int i = 1; i <= 5; i++) {
      require(limiter.tryAcquire(Stage.GATEWAY, "198.51.103." + i).allowed(), "1s global refill missing token " + i);
    }
    var afterRefill = limiter.tryAcquire(Stage.GATEWAY, "198.51.103.6");
    require(
        !afterRefill.allowed() && ConnectionRateLimiter.REASON_GLOBAL_RATE_LIMITED.equals(afterRefill.reason()),
        "global bucket refilled more than globalCps tokens");

    // 单 IP 超速拒绝不得消耗全局令牌。
    var isolated =
        new ConnectionRateLimiter(1, 2, 10, 5, 64, TimeUnit.SECONDS.toNanos(60), now::get);
    require(isolated.tryAcquire(Stage.GATEWAY, "203.0.113.10").allowed(), "attacker 1 failed");
    require(isolated.tryAcquire(Stage.GATEWAY, "203.0.113.10").allowed(), "attacker 2 failed");
    for (int i = 0; i < 10; i++) {
      var denied = isolated.tryAcquire(Stage.GATEWAY, "203.0.113.10");
      require(!denied.allowed() && ConnectionRateLimiter.REASON_RATE_LIMITED.equals(denied.reason()), "attacker should hit per-ip limit");
    }
    for (int i = 1; i <= 3; i++) {
      require(isolated.tryAcquire(Stage.GATEWAY, "203.0.113." + (20 + i)).allowed(), "per-ip rejections drained global tokens at " + i);
    }

    // 动态属性覆盖与 <= 0 关闭全局兜底。
    String prevGlobalCps = System.getProperty(ConnectionRateLimiter.PROP_MAX_GLOBAL_CPS);
    String prevGlobalBurst = System.getProperty(ConnectionRateLimiter.PROP_MAX_GLOBAL_BURST);
    try {
      System.setProperty(ConnectionRateLimiter.PROP_MAX_GLOBAL_CPS, "2");
      System.setProperty(ConnectionRateLimiter.PROP_MAX_GLOBAL_BURST, "3");
      ConnectionRateLimiter shared = ConnectionRateLimiter.shared();
      shared.clear();
      for (int i = 1; i <= 3; i++) {
        require(shared.tryAcquire(Stage.WORLD_STATUS, "192.0.2." + i).allowed(), "shared global override failed at " + i);
      }
      var globalDenied = shared.tryAcquire(Stage.WORLD_STATUS, "192.0.2.4");
      require(
          !globalDenied.allowed() && ConnectionRateLimiter.REASON_GLOBAL_RATE_LIMITED.equals(globalDenied.reason()),
          "shared global override did not block 4th IP");

      System.setProperty(ConnectionRateLimiter.PROP_MAX_GLOBAL_CPS, "0");
      require(shared.tryAcquire(Stage.WORLD_STATUS, "192.0.2.5").allowed(), "global <= 0 did not disable global fallback");
      shared.clear();
    } finally {
      restoreProperty(ConnectionRateLimiter.PROP_MAX_GLOBAL_CPS, prevGlobalCps);
      restoreProperty(ConnectionRateLimiter.PROP_MAX_GLOBAL_BURST, prevGlobalBurst);
    }
    System.out.println("global_cps_fallback_ok=true");
  }

  private static void rateLimitRejectWarnThrottledOnLoopback() throws Exception {
    Logger tcpLogger = (Logger) LoggerFactory.getLogger(TcpService.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    tcpLogger.addAppender(appender);
    try {
      var warnClock = new AtomicLong(-1_000_000_000L);
      var limiterClock = new AtomicLong(1_000_000L);
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var handler = new CountingHandler(Stage.GATEWAY);
      var quota = new ConnectionQuota(64, 64);
      var rateLimiter = new ConnectionRateLimiter(1, 2, 16, TimeUnit.SECONDS.toNanos(60), limiterClock::get);

      try (var service =
          new TcpService(
              "127.0.0.1",
              0,
              Stage.GATEWAY,
              handler,
              null,
              null,
              null,
              quota,
              rateLimiter,
              TimeUnit.SECONDS.toMillis(5),
              () -> new ConnectionHandler(sessions, codec, null, Stage.GATEWAY, handler),
              warnClock::get,
              TcpService.QUOTA_REJECT_WARN_WINDOW_NANOS)) {
        service.start();
        int port = service.port();

        // 先消耗 2 个初始突发令牌。
        try (var ok1 = new Socket();
            var ok2 = new Socket()) {
          ok1.connect(new InetSocketAddress("127.0.0.1", port), 1000);
          ok2.connect(new InetSocketAddress("127.0.0.1", port), 1000);
          await(() -> handler.connects.get() == 2 && quota.activeGlobal() == 2, "initial burst accepted");
        }
        await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "initial burst released");

        // 连续 15 次超速建连在 5 秒窗口内仅输出 1 条 WARN（抑制 14 条）。
        for (int i = 0; i < 15; i++) {
          connectAndExpectImmediateClose(port, "burst reject index=" + i);
        }
        List<ILoggingEvent> warns = rateLimitRejectWarns(appender.list);
        require(warns.size() == 1, "5s window with 15 rate-limit rejects should emit 1 WARN, got " + warns.size());

        // 跨零点推进 4 秒（不足 5 秒窗口），仍应抑制（累计抑制 15 条）。
        warnClock.addAndGet(TimeUnit.SECONDS.toNanos(4));
        connectAndExpectImmediateClose(port, "4s still suppressed");
        require(
            rateLimitRejectWarns(appender.list).size() == 1,
            "WARN emitted before 5s window elapsed");

        // 再推进 1 秒（满 5 秒窗口），输出第 2 条 WARN 并附带 suppressed=15。
        warnClock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        connectAndExpectImmediateClose(port, "5s next window");
        warns = rateLimitRejectWarns(appender.list);
        require(warns.size() == 2, "expected 2nd WARN after 5s window, got " + warns.size());
        String secondMsg = warns.get(1).getFormattedMessage();
        require(
            secondMsg.contains("suppressed=15"),
            "expected suppressed=15 in 2nd WARN, got " + secondMsg);

        // 再推进 5 秒窗口，确认抑制计数已清零。
        warnClock.addAndGet(TimeUnit.SECONDS.toNanos(5));
        connectAndExpectImmediateClose(port, "next clean window");
        warns = rateLimitRejectWarns(appender.list);
        require(warns.size() == 3, "expected 3rd WARN after next 5s window, got " + warns.size());
        require(
            !warns.get(2).getFormattedMessage().contains("suppressed="),
            "suppressed count was not reset after previous flush: " + warns.get(2).getFormattedMessage());

        require(sessions.size() == 0 && quota.activeGlobal() == 0, "quota or session leaked after throttled rejects");
      }
      System.out.println("rate_limit_reject_warn_throttled_ok=true burst15_warns=1 suppressed=15");
    } finally {
      tcpLogger.detachAppender(appender);
      appender.stop();
    }
  }

  private static void connectAndExpectImmediateClose(int port, String label) throws IOException {
    try (var rejected = new Socket()) {
      rejected.connect(new InetSocketAddress("127.0.0.1", port), 1000);
      rejected.setSoTimeout(2000);
      require(rejected.getInputStream().read() == -1, "rate-limited socket not closed: " + label);
    }
  }

  private static List<ILoggingEvent> rateLimitRejectWarns(List<ILoggingEvent> events) {
    return events.stream()
        .filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("拒绝超速建连"))
        .toList();
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void await(BooleanSupplier condition, String label) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("Timed out waiting for: " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class CountingHandler implements StageHandler.DisconnectObserver {
    private final Stage stage;
    private final AtomicInteger connects = new AtomicInteger();
    private final AtomicInteger packets = new AtomicInteger();

    private CountingHandler(Stage stage) {
      this.stage = stage;
    }

    @Override
    public Stage stage() {
      return stage;
    }

    @Override
    public void onConnect(Session session) {
      connects.incrementAndGet();
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      packets.incrementAndGet();
    }

    @Override
    public void onDisconnect(Session session) {}
  }
}
