// 【模块职责】验证单 IP 建连速率令牌桶在高频短连轮转、时钟回拨、负时间戳及大 IP 基数淘汰下的正确性。
// 【上游入口与下游输出】通过本地回环 TcpService 与单测直接驱动 ConnectionRateLimiter 并断言限流与零配额漂移。
// 【线程模型与不变量】覆盖单线程确定性时钟边界及多线程并发接入，确保桶表条目数严格有界且断连后资源归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 ConnectionRateLimiter 或 TcpService 接入逻辑后必须全量通过本回归。
package org.jfzr.net;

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

public final class ConnectionRateLimiterRegression {
  private ConnectionRateLimiterRegression() {}

  public static void main(String[] args) throws Exception {
    shortConnectionRotationBlockedAtIngress();
    clockRollbackAndNegativeNanoTimeBoundaries();
    multiIpCapacityAndTtlEvictionBounded();
    stageIsolationAndPropertyOverrides();
    normalLoginAndNatPlayersAllowed();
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
