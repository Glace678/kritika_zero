// 【职责】实测三个合法监听所有权组合，不需要账号、原版客户端或任何业务数据。
// 【上下游】对本机临时端口使用正式 TcpService，再验证外部提供的事件线程仍能接收任务。
// 【不变量】关闭单个监听只能释放自己创建的资源；零端口必须报告实际获分配的值。
// 【修改指南】配合正常 start-server.cmd 三监听验收，组件测试不替代业务联调。
package org.jfzr.net;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class TcpEventLoopOwnershipRegression {
  private TcpEventLoopOwnershipRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 1) {
      throw new IllegalArgumentException("Use boss, worker, bound-port, quota-and-idle or all");
    }
    if (args[0].equals("all")) {
      checkBorrowedGroup(true);
      checkBorrowedGroup(false);
      checkEphemeralPort();
      runQuotaAndIdleChecks();
      return;
    }
    if (args[0].equals("bound-port")) {
      checkEphemeralPort();
      return;
    }
    if (args[0].equals("quota-and-idle")) {
      runQuotaAndIdleChecks();
      return;
    }
    boolean boss = args[0].equals("boss");
    if (!boss && !args[0].equals("worker")) {
      throw new IllegalArgumentException("Unknown ownership case");
    }
    checkBorrowedGroup(boss);
  }

  private static void runQuotaAndIdleChecks() throws Exception {
    checkQuotaLimits();
    checkPerIpDisabledAndGlobalLimit();
    checkQuotaRejectWarnRateLimitLoopback();
    checkGatewayStageLimitProtectsGameLoopback();
    checkReadIdleAndHeartbeatLoopback();
    checkSlowDripLoopback();
    checkUnauthenticatedControlFramesLoopback();
    checkWorldStatusQuotaIsolationLoopback();
    checkWithHandlerFactoryWorldStatusIsolationLoopback();
    checkWorldStatusMaxLifetimeLoopback();
  }

  private static void checkBorrowedGroup(boolean boss) throws Exception {
    String label = boss ? "boss" : "worker";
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
        throw new AssertionError("listener stopped borrowed " + label);
      }
      int result = supplied.next().submit(() -> 41 + 1).get(3, TimeUnit.SECONDS);
      if (result != 42) {
        throw new AssertionError("existing event loop stopped executing ordinary work");
      }
    } finally {
      TcpService.shutdownGroup(supplied);
    }
    System.out.println("BORROWED " + label + " retained and released by its owner");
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
    var handler = new CountingHandler(Stage.GAME);
    var quota = new ConnectionQuota(2, 0);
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

  private static void checkQuotaRejectWarnRateLimitLoopback() throws Exception {
    Logger tcpLogger = (Logger) LoggerFactory.getLogger(TcpService.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    tcpLogger.addAppender(appender);
    try {
      // 1) 默认 5 秒窗口：配额满载后连续 10 次超额建连在窗口内仅输出 1 条 WARN，且连接全部关闭、配额无泄漏。
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var handler = new CountingHandler(Stage.GAME);
      var quota = new ConnectionQuota(2, 2);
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
              "two accepted connections for warn rate-limit test");
          for (int i = 0; i < 10; i++) {
            try (var rejected = connect(port)) {
              rejected.setSoTimeout(2000);
              require(
                  rejected.getInputStream().read() == -1,
                  "超额连接未被服务端关闭 index=" + i);
            }
          }
          require(handler.connects.get() == 2, "超额连接不应进入 onConnect");
          require(
              quota.activeGlobal() == 2 && quota.activeForIp("127.0.0.1") == 2,
              "超额拒连导致配额计数漂移");
          long warnCount = quotaRejectWarns(appender.list).size();
          require(warnCount == 1, "5 秒窗口内连续 10 次超额拒连应仅输出 1 条 WARN，实际=" + warnCount);
        }
        await(
            () ->
                sessions.size() == 0
                    && quota.activeGlobal() == 0
                    && quota.activeForIp("127.0.0.1") == 0,
            "quota permits released after rate-limit test");
      }

      // 2) 负时钟起点 + 跨 0 点窗口滚动：验证 suppressed=<count> 聚合输出并清零。
      appender.list.clear();
      var clock = new AtomicLong(-1_000_000_000L);
      var clockSessions = new SessionManager();
      var clockHandler = new CountingHandler(Stage.GAME);
      var clockQuota = new ConnectionQuota(2, 2);
      var clockRateLimiter = new ConnectionRateLimiter(100, 100);
      try (var service =
          new TcpService(
              "127.0.0.1",
              0,
              Stage.GAME,
              clockHandler,
              null,
              null,
              null,
              clockQuota,
              clockRateLimiter,
              TimeUnit.SECONDS.toMillis(10),
              () -> new ConnectionHandler(clockSessions, codec, null, Stage.GAME, clockHandler),
              clock::get,
              TcpService.QUOTA_REJECT_WARN_WINDOW_NANOS)) {
        service.start();
        int port = service.port();
        try (var s1 = connect(port);
            var s2 = connect(port)) {
          await(
              () -> clockSessions.size() == 2 && clockQuota.activeGlobal() == 2,
              "negative-clock accepted connections");
          for (int i = 0; i < 10; i++) {
            try (var rejected = connect(port)) {
              rejected.setSoTimeout(2000);
              require(rejected.getInputStream().read() == -1, "负时钟超额连接未关闭 index=" + i);
            }
          }
          require(quotaRejectWarns(appender.list).size() == 1, "负时钟首个窗口应仅输出 1 条 WARN");

          clock.addAndGet(TimeUnit.SECONDS.toNanos(4));
          try (var stillSuppressed = connect(port)) {
            stillSuppressed.setSoTimeout(2000);
            require(stillSuppressed.getInputStream().read() == -1, "跨0点4秒处超额连接未关闭");
          }
          require(quotaRejectWarns(appender.list).size() == 1, "跨0点不足5秒时仍应抑制 WARN");

          clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
          try (var nextWindow = connect(port)) {
            nextWindow.setSoTimeout(2000);
            require(nextWindow.getInputStream().read() == -1, "窗口过期后超额连接未关闭");
          }
          List<ILoggingEvent> warns = quotaRejectWarns(appender.list);
          require(warns.size() == 2, "满 5 秒窗口后应输出第 2 条 WARN，实际=" + warns.size());
          String secondMsg = warns.get(1).getFormattedMessage();
          require(
              secondMsg.contains("suppressed=10"),
              "第 2 条 WARN 应包含 suppressed=10，实际=" + secondMsg);
        }
        await(
            () -> clockSessions.size() == 0 && clockQuota.activeGlobal() == 0,
            "negative-clock quota permits released");
      }
      System.out.println(
          "LOOPBACK quota_reject_warn_window=5s burst10_warns=1 negative_clock_suppressed=10");
    } finally {
      tcpLogger.detachAppender(appender);
      appender.stop();
    }
  }

  private static List<ILoggingEvent> quotaRejectWarns(List<ILoggingEvent> events) {
    return events.stream()
        .filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("拒绝超额连接"))
        .toList();
  }

  private static void checkGatewayStageLimitProtectsGameLoopback() throws Exception {
    Logger tcpLogger = (Logger) LoggerFactory.getLogger(TcpService.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    tcpLogger.addAppender(appender);
    var gwSessions = new SessionManager();
    var gameSessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var gwHandler = new CountingHandler(Stage.GATEWAY);
    var gameHandler = new CountingHandler(Stage.GAME);
    var sharedQuota = new ConnectionQuota(10, 10);
    var rateLimiter = new ConnectionRateLimiter(100, 100);
    require(sharedQuota.maxEntryStage() == 3, "expected maxEntryStage=3 for global=10");
    try (var gwService =
            new TcpService(
                "127.0.0.1",
                0,
                Stage.GATEWAY,
                gwHandler,
                null,
                null,
                null,
                sharedQuota,
                rateLimiter,
                TimeUnit.SECONDS.toMillis(10),
                () -> new ConnectionHandler(gwSessions, codec, null, Stage.GATEWAY, gwHandler));
        var gameService =
            new TcpService(
                "127.0.0.1",
                0,
                Stage.GAME,
                gameHandler,
                null,
                null,
                null,
                sharedQuota,
                rateLimiter,
                TimeUnit.SECONDS.toMillis(10),
                () -> new ConnectionHandler(gameSessions, codec, null, Stage.GAME, gameHandler))) {
      gwService.start();
      gameService.start();
      List<Socket> gwSockets = new java.util.ArrayList<>();
      List<Socket> gameSockets = new java.util.ArrayList<>();
      try {
        for (int i = 0; i < 3; i++) {
          gwSockets.add(connect(gwService.port()));
        }
        await(
            () ->
                gwSessions.size() == 3
                    && sharedQuota.activeGlobal() == 3
                    && sharedQuota.activeEntryStage() == 3
                    && gwHandler.connects.get() == 3,
            "3 GATEWAY connections accepted");
        try (var rejectedGw = connect(gwService.port())) {
          rejectedGw.setSoTimeout(2000);
          require(rejectedGw.getInputStream().read() == -1, "4th GATEWAY socket was not rejected");
        }
        require(gwHandler.connects.get() == 3, "rejected GATEWAY socket reached onConnect");
        await(
            () ->
                quotaRejectWarns(appender.list).stream()
                    .anyMatch(e -> e.getFormattedMessage().contains("reason=stage_limit")),
            "stage_limit reject warn logged");

        for (int i = 0; i < 7; i++) {
          gameSockets.add(connect(gameService.port()));
        }
        await(
            () ->
                gameSessions.size() == 7
                    && sharedQuota.activeGlobal() == 10
                    && sharedQuota.activeEntryStage() == 3
                    && gameHandler.connects.get() == 7,
            "7 GAME connections accepted after GATEWAY stage_limit");
        try (var rejectedGame = connect(gameService.port())) {
          rejectedGame.setSoTimeout(2000);
          require(rejectedGame.getInputStream().read() == -1, "8th GAME socket was not rejected at global_limit");
        }
        require(gameHandler.connects.get() == 7, "over-global GAME socket reached onConnect");
      } finally {
        for (Socket s : gwSockets) {
          s.close();
        }
        for (Socket s : gameSockets) {
          s.close();
        }
      }
      await(
          () ->
              gwSessions.size() == 0
                  && gameSessions.size() == 0
                  && sharedQuota.activeGlobal() == 0
                  && sharedQuota.activeEntryStage() == 0
                  && sharedQuota.activeForIp("127.0.0.1") == 0,
          "shared gateway/game quota permits released");
      System.out.println("LOOPBACK gateway_stage_limit=3 game_protected=7 released=0");
    } finally {
      tcpLogger.detachAppender(appender);
      appender.stop();
    }
  }

  private static void checkReadIdleAndHeartbeatLoopback() throws Exception {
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
            300L,
            () -> new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, handler))) {
      service.start();
      int port = service.port();
      verifyIdleDisconnects(port, sessions, quota);
    }
    var authHandler = new CountingHandler(Stage.GAME, "loopback_player");
    try (var authService =
        new TcpService(
            "127.0.0.1",
            0,
            Stage.GAME,
            authHandler,
            null,
            null,
            null,
            quota,
            300L,
            () -> new ConnectionHandler(sessions, codec, null, Stage.GAME, authHandler))) {
      authService.start();
      verifyHeartbeatStaysOpen(authService.port(), sessions, quota);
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
    String prevWsGlobal = System.getProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL);
    String prevWsPerIp = System.getProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP);
    System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL, "2");
    System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP, "2");
    try {
      var wsSessions = new SessionManager();
      var gwSessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var wsHandler = new CountingHandler(Stage.WORLD_STATUS);
      var gwHandler = new CountingHandler(Stage.GATEWAY);
      var defaultWsProbe = new TcpService("127.0.0.1", 0, Stage.WORLD_STATUS, null, null);
      var defaultGwProbe = new TcpService("127.0.0.1", 0, Stage.GATEWAY, null, null);
      var defaultGameProbe = new TcpService("127.0.0.1", 0, Stage.GAME, null, null);
      require(defaultWsProbe.quota() == ConnectionQuota.worldStatus(), "public WORLD_STATUS ctor must use worldStatus quota");
      require(defaultGwProbe.quota() == ConnectionQuota.shared(), "public GATEWAY ctor must use shared quota");
      require(defaultGameProbe.quota() == ConnectionQuota.shared(), "public GAME ctor must use shared quota");

      try (var wsService =
              new TcpService(
                  "127.0.0.1",
                  0,
                  Stage.WORLD_STATUS,
                  wsHandler,
                  null,
                  null,
                  null,
                  null,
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
                  null,
                  TimeUnit.SECONDS.toMillis(10),
                  () -> new ConnectionHandler(gwSessions, codec, null, Stage.GATEWAY, gwHandler))) {
        wsService.start();
        gwService.start();
        try (var ws1 = connect(wsService.port());
            var ws2 = connect(wsService.port())) {
          await(
              () ->
                  wsSessions.size() == 2
                      && ConnectionQuota.worldStatus().activeGlobal() == 2
                      && wsHandler.connects.get() == 2,
              "WORLD_STATUS independent quota saturated");
          try (var wsRejected = connect(wsService.port())) {
            wsRejected.setSoTimeout(2000);
            require(wsRejected.getInputStream().read() == -1, "3rd WORLD_STATUS socket was not rejected");
          }
          require(wsHandler.connects.get() == 2, "rejected WORLD_STATUS socket reached onConnect");

          try (var gwClient = connect(gwService.port())) {
            await(
                () ->
                    gwSessions.size() == 1
                        && ConnectionQuota.shared().activeGlobal() == 1
                        && gwHandler.connects.get() == 1,
                "GATEWAY client connected while WORLD_STATUS quota full");
          }
        }
        await(
            () ->
                wsSessions.size() == 0
                    && gwSessions.size() == 0
                    && ConnectionQuota.worldStatus().activeGlobal() == 0
                    && ConnectionQuota.shared().activeGlobal() == 0,
            "isolated quota pools released");
      }
      System.out.println("LOOPBACK world_status_quota_isolated=true gateway_unblocked=true released=0");
    } finally {
      if (prevWsGlobal == null) {
        System.clearProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL);
      } else {
        System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL, prevWsGlobal);
      }
      if (prevWsPerIp == null) {
        System.clearProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP);
      } else {
        System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP, prevWsPerIp);
      }
    }
  }

  private static void checkWithHandlerFactoryWorldStatusIsolationLoopback() throws Exception {
    String prevWsGlobal = System.getProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL);
    String prevWsPerIp = System.getProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP);
    System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL, "4");
    System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP, "4");
    try {
      var wsSessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var wsHandler = new CountingHandler(Stage.WORLD_STATUS);
      try (var wsService =
          TcpService.withHandlerFactory(
              "127.0.0.1",
              0,
              Stage.WORLD_STATUS,
              wsHandler,
              () -> new ConnectionHandler(wsSessions, codec, null, Stage.WORLD_STATUS, wsHandler))) {
        require(
            wsService.quota() == ConnectionQuota.worldStatus(),
            "withHandlerFactory(WORLD_STATUS) must bind ConnectionQuota.worldStatus()");
        require(
            ConnectionQuota.worldStatus().maxEntryStage() == 4,
            "WORLD_STATUS_SHARED must not apply 35% entry cap");
        wsService.start();
        List<Socket> sockets = new java.util.ArrayList<>();
        try {
          for (int i = 0; i < 4; i++) {
            sockets.add(connect(wsService.port()));
          }
          await(
              () ->
                  wsSessions.size() == 4
                      && ConnectionQuota.worldStatus().activeGlobal() == 4
                      && ConnectionQuota.shared().activeGlobal() == 0
                      && wsHandler.connects.get() == 4,
              "withHandlerFactory WORLD_STATUS full 4/4 capacity");
          try (var rejected = connect(wsService.port())) {
            rejected.setSoTimeout(2000);
            require(rejected.getInputStream().read() == -1, "5th WORLD_STATUS socket was not rejected");
          }
          require(wsHandler.connects.get() == 4, "rejected WORLD_STATUS socket reached onConnect");
        } finally {
          for (Socket s : sockets) {
            s.close();
          }
        }
        await(
            () ->
                wsSessions.size() == 0
                    && ConnectionQuota.worldStatus().activeGlobal() == 0
                    && ConnectionQuota.worldStatus().activeEntryStage() == 0
                    && ConnectionQuota.worldStatus().activeForIp("127.0.0.1") == 0,
            "withHandlerFactory WORLD_STATUS quota permits released");
      }
      System.out.println("LOOPBACK with_handler_factory_world_status_isolated=true full_capacity=4 released=0");
    } finally {
      if (prevWsGlobal == null) {
        System.clearProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL);
      } else {
        System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL, prevWsGlobal);
      }
      if (prevWsPerIp == null) {
        System.clearProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP);
      } else {
        System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP, prevWsPerIp);
      }
    }
  }

  private static void checkWorldStatusMaxLifetimeLoopback() throws Exception {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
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
            250L,
            () ->
                new ConnectionHandler(
                    sessions, codec, null, Stage.WORLD_STATUS, handler, System::nanoTime, 500L))) {
      service.start();
      boolean closedByServer = false;
      try (var sock = connect(service.port())) {
        await(() -> sessions.size() == 1 && quota.activeGlobal() == 1, "WORLD_STATUS max-lifetime socket connected");
        sock.setSoTimeout(50);
        OutputStream out = sock.getOutputStream();
        InputStream in = sock.getInputStream();
        for (int i = 0; i < 20; i++) {
          Thread.sleep(80);
          try {
            out.write(hb);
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
            // Still open; continue sending heartbeats until max lifetime expires.
          } catch (java.io.IOException closed) {
            closedByServer = true;
            break;
          }
        }
        if (!closedByServer) {
          sock.setSoTimeout(1000);
          try {
            closedByServer = in.read() == -1;
          } catch (java.io.IOException closed) {
            closedByServer = true;
          }
        }
      }
      require(closedByServer, "WORLD_STATUS heartbeat socket was not closed on max lifetime");
      await(() -> sessions.size() == 0 && quota.activeGlobal() == 0, "WORLD_STATUS max-lifetime resources released");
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
    public void onPacket(Session session, Packet packet) {}

    @Override
    public void onDisconnect(Session session) {}
  }
}
