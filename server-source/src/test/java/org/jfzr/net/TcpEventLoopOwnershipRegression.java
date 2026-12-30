// 【职责】实测三个合法监听所有权组合，不需要账号、原版客户端或任何业务数据。
// 【上下游】对本机临时端口使用正式 TcpService，再验证外部提供的事件线程仍能接收任务。
// 【不变量】关闭单个监听只能释放自己创建的资源；零端口必须报告实际获分配的值。
// 【修改指南】配合正常 start-server.cmd 三监听验收，组件测试不替代业务联调。
package org.jfzr.net;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class TcpEventLoopOwnershipRegression {
  private TcpEventLoopOwnershipRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 1) {
      throw new IllegalArgumentException("Use boss, worker, bound-port or quota-and-idle");
    }
    if (args[0].equals("bound-port")) {
      checkEphemeralPort();
      return;
    }
    if (args[0].equals("quota-and-idle")) {
      checkQuotaLimits();
      checkPerIpDisabledAndGlobalLimit();
      checkReadIdleAndHeartbeatLoopback();
      checkSlowDripLoopback();
      checkUnauthenticatedControlFramesLoopback();
      checkWorldStatusQuotaIsolationLoopback();
      checkWorldStatusInboundBlockedLoopback();
      checkWorldStatusMaxLifetimeLoopback();
      return;
    }
    boolean boss = args[0].equals("boss");
    if (!boss && !args[0].equals("worker")) {
      throw new IllegalArgumentException("Unknown ownership case");
    }
    io.netty.channel.EventLoopGroup bossGroup = null;
    io.netty.channel.EventLoopGroup workerGroup = null;
    if (boss) {
      bossGroup = TcpService.createSharedBoss();
    } else {
      workerGroup = TcpService.createSharedWorker();
    }
    var supplied = boss ? bossGroup : workerGroup;
    try {
      try (var subject = new TcpService("127.0.0.1", 0, Stage.WORLD_STATUS, null, null, bossGroup, workerGroup)) {
        subject.start();
      }
      if (supplied.isShuttingDown()) {
        throw new AssertionError("listener stopped borrowed " + args[0]);
      }
      int result = supplied.next().submit(() -> 41 + 1).get(3, TimeUnit.SECONDS);
      if (result != 42) {
        throw new AssertionError("existing event loop stopped executing ordinary work");
      }
    } finally {
      TcpService.shutdownGroup(supplied);
    }
    System.out.println("BORROWED " + args[0] + " retained and released by its owner");
  }

  private static void checkEphemeralPort() throws Exception {
    int assigned;
    try (var subject = new TcpService("127.0.0.1", 0, Stage.WORLD_STATUS, null, null)) {
      subject.start();
      assigned = subject.port();
      if (assigned <= 0) {
        throw new AssertionError("listener did not publish the kernel-assigned port");
      }
    }
    try (var next = new ServerSocket()) {
      next.bind(new InetSocketAddress("127.0.0.1", assigned));
      if (next.getLocalPort() != assigned) {
        throw new AssertionError("released port did not belong to the listener");
      }
    }
    System.out.println("EPHEMERAL actual port released=" + assigned);
  }

  private static void checkQuotaLimits() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var handler = new CountingHandler(Stage.GAME);
    var quota = new ConnectionQuota(3, 2);
    try (var service =
        new TcpService(
            "127.0.0.1",
            0,
            Stage.GAME,
            handler,
            null,
            null,
            null,
            quota,
            TimeUnit.SECONDS.toMillis(10),
            () -> new ConnectionHandler(sessions, codec, null, Stage.GAME, handler))) {
      service.start();
      int port = service.port();
      try (var s1 = connect(port);
          var s2 = connect(port)) {
        await(
            () -> sessions.size() == 2 && quota.activeGlobal() == 2 && handler.connects.get() == 2,
            "two accepted connections");
        try (var rejected = connect(port)) {
          rejected.setSoTimeout(2000);
          require(rejected.getInputStream().read() == -1, "over-quota connection was not closed");
        }
        require(handler.connects.get() == 2, "rejected connection reached onConnect");
        require(quota.activeGlobal() == 2 && quota.activeForIp("127.0.0.1") == 2, "quota drifted on reject");
        s1.close();
        await(() -> sessions.size() == 1 && quota.activeGlobal() == 1, "first connection release");
        try (var s3 = connect(port)) {
          await(() -> sessions.size() == 2 && handler.connects.get() == 3, "replacement connection");
        }
      }
      await(() -> sessions.size() == 0 && quota.activeGlobal() == 0 && quota.activeForIp("127.0.0.1") == 0,
          "all quota permits released");
      System.out.println("LOOPBACK per_ip_quota=2 rejected_before_onConnect=true released=0");
    }
  }

  private static void checkPerIpDisabledAndGlobalLimit() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var handler = new CountingHandler(Stage.GATEWAY);
    var quota = new ConnectionQuota(2, 0);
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
            TimeUnit.SECONDS.toMillis(10),
            () -> new ConnectionHandler(sessions, codec, null, Stage.GATEWAY, handler))) {
      service.start();
      int port = service.port();
      try (var s1 = connect(port);
          var s2 = connect(port)) {
        await(() -> sessions.size() == 2 && quota.activeGlobal() == 2, "global limit reached");
        try (var rejected = connect(port)) {
          rejected.setSoTimeout(2000);
          require(rejected.getInputStream().read() == -1, "over-global-quota connection was not closed");
        }
        require(handler.connects.get() == 2, "over-global-quota connection reached onConnect");
      }
      await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "global quota released");
      System.out.println("LOOPBACK per_ip_disabled_global_quota=2 released=0");
    }
  }

  private static void checkReadIdleAndHeartbeatLoopback() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var handler = new CountingHandler(Stage.GAME, "player1");
    var quota = new ConnectionQuota(10, 10);
    try (var service =
        new TcpService(
            "127.0.0.1",
            0,
            Stage.GAME,
            handler,
            null,
            null,
            null,
            quota,
            300L,
            () -> new ConnectionHandler(sessions, codec, null, Stage.GAME, handler))) {
      service.start();
      int port = service.port();
      verifyIdleDisconnects(port, sessions, quota);
      verifyHeartbeatStaysOpen(port, sessions, quota);
      System.out.println("LOOPBACK read_idle_silent=closed read_idle_half_packet=closed heartbeat=kept");
    }
  }

  private static void verifyIdleDisconnects(int port, SessionManager sessions, ConnectionQuota quota)
      throws Exception {
    try (var silent = connect(port)) {
      silent.setSoTimeout(2000);
      require(silent.getInputStream().read() == -1, "silent loopback socket did not idle-close");
    }
    try (var halfPacket = connect(port)) {
      halfPacket.setSoTimeout(2000);
      byte[] partial = new byte[106];
      partial[0] = (byte) 0xFF;
      partial[1] = (byte) 0xFF;
      partial[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
      partial[3] = (byte) ((FrameCodec.HASH_NETSTREAM >> 8) & 0xFF);
      partial[4] = 0x34;
      partial[5] = 0x12;
      OutputStream out = halfPacket.getOutputStream();
      out.write(partial);
      out.flush();
      require(halfPacket.getInputStream().read() == -1, "half-packet loopback socket did not idle-close");
    }
    await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "idle sockets released");
  }

  private static void verifyHeartbeatStaysOpen(
      int port, SessionManager sessions, ConnectionQuota quota) throws Exception {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    try (var active = connect(port)) {
      await(() -> sessions.size() == 1, "active heartbeat socket connected");
      OutputStream out = active.getOutputStream();
      InputStream in = active.getInputStream();
      active.setSoTimeout(50);
      for (int i = 0; i < 6; i++) {
        out.write(hb);
        out.flush();
        Thread.sleep(100);
        require(sessions.size() == 1, "heartbeat socket closed prematurely at iteration " + i);
      }
      require(in.available() == 0, "unexpected server response to heartbeat");
    }
    await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "active socket released");
  }

  private static void checkSlowDripLoopback() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var handler = new CountingHandler(Stage.WORLD_STATUS);
    var quota = new ConnectionQuota(10, 10);
    try (var service =
        new TcpService(
            "127.0.0.1",
            0,
            Stage.WORLD_STATUS,
            handler,
            null,
            null,
            null,
            quota,
            200L,
            () -> new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, handler))) {
      service.start();
      int port = service.port();
      byte[] header = new byte[6];
      header[0] = (byte) 0xFF;
      header[1] = (byte) 0xFF;
      header[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
      header[3] = (byte) ((FrameCodec.HASH_NETSTREAM >>> 8) & 0xFF);
      header[4] = 0x34;
      header[5] = 0x12;
      boolean closedByServer = false;
      try (var drip = connect(port)) {
        await(() -> sessions.size() == 1 && quota.activeGlobal() == 1, "slow-drip connected");
        drip.setSoTimeout(50);
        OutputStream out = drip.getOutputStream();
        InputStream in = drip.getInputStream();
        out.write(header);
        out.flush();
        for (int i = 0; i < 20; i++) {
          Thread.sleep(50);
          try {
            out.write(0x01);
            out.flush();
          } catch (java.io.IOException closed) {
            closedByServer = true;
            break;
          }
          try {
            if (in.read() == -1) {
              closedByServer = true;
              break;
            }
          } catch (java.net.SocketTimeoutException ignored) {
            // Still open; continue dripping until server closes on READER_IDLE.
          } catch (java.io.IOException closed) {
            closedByServer = true;
            break;
          }
        }
        if (!closedByServer) {
          drip.setSoTimeout(1000);
          try {
            closedByServer = in.read() == -1;
          } catch (java.io.IOException closed) {
            closedByServer = true;
          }
        }
      }
      require(closedByServer, "1B slow-drip loopback socket was not closed by server");
      await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "slow-drip resources released");
      System.out.println("LOOPBACK probe1b_slow_drip_closed=true sessions=0 quota=0");
    }
  }

  private static void checkUnauthenticatedControlFramesLoopback() throws Exception {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    byte[] fcaa = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, new byte[4]);
    for (Stage stage : new Stage[] {Stage.GAME, Stage.GATEWAY}) {
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var handler = new CountingHandler(stage);
      var quota = new ConnectionQuota(10, 10);
      try (var service =
          new TcpService(
              "127.0.0.1",
              0,
              stage,
              handler,
              null,
              null,
              null,
              quota,
              200L,
              () -> new ConnectionHandler(sessions, codec, null, stage, handler))) {
        service.start();
        int port = service.port();

        boolean hbClosed = false;
        try (var hbSock = connect(port)) {
          await(() -> sessions.size() == 1 && quota.activeGlobal() == 1, stage + " unauth hb connected");
          hbSock.setSoTimeout(50);
          OutputStream out = hbSock.getOutputStream();
          InputStream in = hbSock.getInputStream();
          for (int i = 0; i < 20; i++) {
            Thread.sleep(50);
            try {
              out.write(hb);
              out.flush();
            } catch (java.io.IOException closed) {
              hbClosed = true;
              break;
            }
            try {
              if (in.read() == -1) {
                hbClosed = true;
                break;
              }
            } catch (java.net.SocketTimeoutException ignored) {
              // Continue until READER_IDLE closes unauthenticated heartbeat socket.
            }
          }
          if (!hbClosed) {
            hbSock.setSoTimeout(1000);
            hbClosed = in.read() == -1;
          }
        }
        require(hbClosed, stage + " unauth heartbeat socket was not closed on READER_IDLE");
        await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, stage + " unauth hb released");

        try (var fcaaSock = connect(port)) {
          await(() -> sessions.size() == 1 && quota.activeGlobal() == 1, stage + " unauth 0xFCAA connected");
          fcaaSock.setSoTimeout(2000);
          OutputStream out = fcaaSock.getOutputStream();
          out.write(fcaa);
          out.flush();
          require(fcaaSock.getInputStream().read() == -1, stage + " unauth 0xFCAA socket was not closed");
        }
        await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, stage + " unauth 0xFCAA released");
      }
    }
    System.out.println("LOOPBACK probe2_unauth_hb_and_fcaa_closed=true sessions=0 quota=0");
  }

  private static void checkWorldStatusQuotaIsolationLoopback() throws Exception {
    var wsSessions = new SessionManager();
    var gwSessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var wsHandler = new CountingHandler(Stage.WORLD_STATUS);
    var gwHandler = new CountingHandler(Stage.GATEWAY);
    var quota = new ConnectionQuota(2, 2, 2, 2);
    try (var wsService =
            new TcpService(
                "127.0.0.1",
                0,
                Stage.WORLD_STATUS,
                wsHandler,
                null,
                null,
                null,
                quota,
                TimeUnit.SECONDS.toMillis(10),
                TimeUnit.SECONDS.toMillis(10),
                () -> new ConnectionHandler(wsSessions, codec, null, Stage.WORLD_STATUS, wsHandler));
        var gwService =
            new TcpService(
                "127.0.0.1",
                0,
                Stage.GATEWAY,
                gwHandler,
                null,
                null,
                null,
                quota,
                TimeUnit.SECONDS.toMillis(10),
                0L,
                () -> new ConnectionHandler(gwSessions, codec, null, Stage.GATEWAY, gwHandler))) {
      wsService.start();
      gwService.start();
      int wsPort = wsService.port();
      int gwPort = gwService.port();
      try (var ws1 = connect(wsPort);
          var ws2 = connect(wsPort)) {
        await(
            () ->
                wsSessions.size() == 2
                    && wsHandler.connects.get() == 2
                    && quota.activeForStage(Stage.WORLD_STATUS) == 2,
            "WORLD_STATUS stage quota saturated");
        try (var wsRejected = connect(wsPort)) {
          wsRejected.setSoTimeout(2000);
          require(
              wsRejected.getInputStream().read() == -1,
              "over-stage-quota WORLD_STATUS connection was not closed");
        }
        require(wsHandler.connects.get() == 2, "rejected WORLD_STATUS connection reached onConnect");

        try (var gw1 = connect(gwPort);
            var gw2 = connect(gwPort)) {
          await(
              () ->
                  gwSessions.size() == 2
                      && gwHandler.connects.get() == 2
                      && quota.activeForStage(Stage.GATEWAY) == 2
                      && quota.activeGlobal() == 4,
              "GATEWAY accepted while WORLD_STATUS saturated");
        }
      }
      await(
          () ->
              wsSessions.size() == 0
                  && gwSessions.size() == 0
                  && quota.activeGlobal() == 0
                  && quota.activeForIp("127.0.0.1") == 0,
          "all isolated stage quota permits released");
      System.out.println("LOOPBACK world_status_quota_isolated=true gw_rejected=false released=0");
    }
  }

  private static void checkWorldStatusInboundBlockedLoopback() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var handler = new CountingHandler(Stage.WORLD_STATUS);
    var quota = new ConnectionQuota(10, 10, 10, 10);
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    byte[] fcaa = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, new byte[4]);
    byte[] maxPlain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6101, new byte[65_529 - 6]);
    require(maxPlain.length == 65_529, "unexpected max plaintext frame size: " + maxPlain.length);
    try (var service =
        new TcpService(
            "127.0.0.1",
            0,
            Stage.WORLD_STATUS,
            handler,
            null,
            null,
            null,
            quota,
            TimeUnit.SECONDS.toMillis(10),
            TimeUnit.SECONDS.toMillis(10),
            () -> new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, handler))) {
      service.start();
      int port = service.port();
      for (byte[] frame : new byte[][] {hb, fcaa, maxPlain}) {
        try (var sock = connect(port)) {
          await(() -> sessions.size() == 1 && quota.activeGlobal() == 1, "WORLD_STATUS inbound probe connected");
          sock.setSoTimeout(2000);
          OutputStream out = sock.getOutputStream();
          out.write(frame);
          out.flush();
          require(
              sock.getInputStream().read() == -1,
              "WORLD_STATUS did not close immediately on inbound frame len=" + frame.length);
        }
        await(
            () -> sessions.size() == 0 && quota.activeGlobal() == 0,
            "WORLD_STATUS inbound probe released");
      }
      require(handler.packets.get() == 0, "WORLD_STATUS dispatched unexpected packets: " + handler.packets.get());
      System.out.println("LOOPBACK world_status_inbound_blocked=true packets=0 sessions=0 quota=0");
    }
  }

  private static void checkWorldStatusMaxLifetimeLoopback() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var handler = new CountingHandler(Stage.WORLD_STATUS);
    var quota = new ConnectionQuota(10, 10, 10, 10);
    try (var service =
        new TcpService(
            "127.0.0.1",
            0,
            Stage.WORLD_STATUS,
            handler,
            null,
            null,
            null,
            quota,
            TimeUnit.SECONDS.toMillis(10),
            200L,
            () -> new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, handler))) {
      service.start();
      int port = service.port();
      try (var silent = connect(port)) {
        silent.setSoTimeout(2000);
        require(silent.getInputStream().read() == -1, "WORLD_STATUS silent socket did not close at maxLifetime");
      }
      await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "WORLD_STATUS silent released");

      byte[] header = new byte[6];
      header[0] = (byte) 0xFF;
      header[1] = (byte) 0xFF;
      header[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
      header[3] = (byte) ((FrameCodec.HASH_NETSTREAM >>> 8) & 0xFF);
      header[4] = 0x34;
      header[5] = 0x12;
      boolean closedByServer = false;
      try (var drip = connect(port)) {
        await(() -> sessions.size() == 1 && quota.activeGlobal() == 1, "WORLD_STATUS half-packet connected");
        drip.setSoTimeout(50);
        OutputStream out = drip.getOutputStream();
        InputStream in = drip.getInputStream();
        out.write(header);
        out.flush();
        for (int i = 0; i < 20; i++) {
          Thread.sleep(40);
          try {
            out.write(0x01);
            out.flush();
          } catch (java.io.IOException closed) {
            closedByServer = true;
            break;
          }
          try {
            if (in.read() == -1) {
              closedByServer = true;
              break;
            }
          } catch (java.net.SocketTimeoutException ignored) {
            // Wait for maxLifetime close.
          } catch (java.io.IOException closed) {
            closedByServer = true;
            break;
          }
        }
        if (!closedByServer) {
          drip.setSoTimeout(1000);
          try {
            closedByServer = in.read() == -1;
          } catch (java.io.IOException closed) {
            closedByServer = true;
          }
        }
      }
      require(closedByServer, "WORLD_STATUS half-packet socket did not close at maxLifetime");
      await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "WORLD_STATUS half-packet released");
      System.out.println("LOOPBACK world_status_max_lifetime_closed=true sessions=0 quota=0");
    }
  }

  private static Socket connect(int port) throws Exception {
    var socket = new Socket();
    socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
    return socket;
  }

  private static void await(java.util.function.BooleanSupplier condition, String label)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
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
    private final String autoAccount;
    private final AtomicInteger connects = new AtomicInteger();
    private final AtomicInteger packets = new AtomicInteger();

    private CountingHandler(Stage stage) {
      this(stage, "");
    }

    private CountingHandler(Stage stage, String autoAccount) {
      this.stage = stage;
      this.autoAccount = autoAccount == null ? "" : autoAccount;
    }

    @Override
    public Stage stage() {
      return stage;
    }

    @Override
    public void onConnect(Session session) {
      if (!autoAccount.isEmpty()) {
        session.account(autoAccount);
      }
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
