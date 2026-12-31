// 【模块职责】验证预认证短生命周期硬截止、WORLD_STATUS 心跳/任意帧不续命与 0xFCAA 立即断连、未认证 4096B 缓冲上限及 readerIdleSec 安全下界护栏。
// 【上游入口与下游输出】独立回归测试入口，覆盖 ReadIdleHandler、ConnectionHandler 与 TcpService 的预认证安全防线。
// 【线程模型与不变量】虚拟时钟 EmbeddedChannel 与本机回环 TcpService 隔离执行，不依赖数据库或外部资源，结束时释放全部通道与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 org.jfzr.net 预认证超时、缓冲上限或读空闲策略后运行本测试。
package org.jfzr.zenith;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.ReadIdleHandler;
import org.jfzr.net.TcpService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L046PreAuthSlowlorisTest {
  private static final int OP_LOGIN_SIM = 0x6101;
  private static final int OP_PROBE_SIM = 0x6102;

  private L046PreAuthSlowlorisTest() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void advance(EmbeddedChannel pipe, AtomicLong now, long seconds) {
    now.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    pipe.advanceTimeBy(seconds, TimeUnit.SECONDS);
    pipe.runScheduledPendingTasks();
    pipe.runPendingTasks();
  }

  private static EmbeddedChannel openFrozen(
      long idleSeconds, long preAuthDeadlineSeconds, AtomicLong now, ConnectionHandler conn) {
    var pipe = new EmbeddedChannel();
    pipe.freezeTime();
    pipe.pipeline()
        .addLast(
            "readIdle",
            new ReadIdleHandler(
                TimeUnit.SECONDS.toNanos(idleSeconds),
                TimeUnit.SECONDS.toNanos(preAuthDeadlineSeconds),
                now::get));
    pipe.pipeline().addLast("connection", conn);
    pipe.pipeline().fireChannelActive();
    return pipe;
  }

  private static byte[] slowDripHeader(int totalLength) {
    byte[] header = new byte[6];
    header[0] = (byte) (totalLength & 0xFF);
    header[1] = (byte) ((totalLength >>> 8) & 0xFF);
    header[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
    header[3] = (byte) ((FrameCodec.HASH_NETSTREAM >>> 8) & 0xFF);
    header[4] = 0x34;
    header[5] = 0x12;
    return header;
  }

  // 场景 1：WORLD_STATUS 发送心跳帧与任意帧不刷新读空闲，发送 0xFCAA 立即断连。
  private static void testWorldStatusNoKeepAliveAndFcaaImmediateClose() {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    byte[] probeFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_PROBE_SIM, new byte[12]);
    byte[] fcaa = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, new byte[4]);

    // 1a) 心跳帧不刷新 WORLD_STATUS 读空闲（关闭预认证截止计时器以单独验证读空闲不被刷新）。
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new ProbeStageHandler(Stage.WORLD_STATUS, false);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, probe, now::get);
    var pipe = openFrozen(15, 0, now, conn);
    try {
      for (int i = 0; i < 2; i++) {
        advance(pipe, now, 7);
        ByteBuf buf = Unpooled.wrappedBuffer(hb);
        pipe.writeInbound(buf);
        require(buf.refCnt() == 0, "WORLD_STATUS heartbeat ByteBuf leaked");
        require(pipe.isActive(), "WORLD_STATUS closed before 15s idle at step " + i);
      }
      advance(pipe, now, 1);
      require(!pipe.isActive(), "WORLD_STATUS heartbeat refreshed read idle past 15s");
      require(sessions.size() == 0 && conn.accCapacity() == 0, "WORLD_STATUS leaked state on hb idle close");
    } finally {
      pipe.finishAndReleaseAll();
    }

    // 1b) 任意普通帧也不刷新 WORLD_STATUS 读空闲。
    var probe2 = new ProbeStageHandler(Stage.WORLD_STATUS, false);
    var now2 = new AtomicLong();
    var conn2 = new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, probe2, now2::get);
    var pipe2 = openFrozen(15, 0, now2, conn2);
    try {
      for (int i = 0; i < 2; i++) {
        advance(pipe2, now2, 7);
        ByteBuf buf = Unpooled.wrappedBuffer(probeFrame);
        pipe2.writeInbound(buf);
        require(buf.refCnt() == 0, "WORLD_STATUS arbitrary frame ByteBuf leaked");
        require(pipe2.isActive(), "WORLD_STATUS closed before 15s idle on probe frame");
      }
      advance(pipe2, now2, 1);
      require(!pipe2.isActive(), "WORLD_STATUS arbitrary frame refreshed read idle past 15s");
      require(sessions.size() == 0 && conn2.accCapacity() == 0, "WORLD_STATUS leaked state on probe idle close");
    } finally {
      pipe2.finishAndReleaseAll();
    }

    // 1c) 发送 0xFCAA 立即断连。
    var probe3 = new ProbeStageHandler(Stage.WORLD_STATUS, false);
    var now3 = new AtomicLong();
    var conn3 = new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, probe3, now3::get);
    var pipe3 = openFrozen(15, 10, now3, conn3);
    try {
      ByteBuf buf = Unpooled.wrappedBuffer(fcaa);
      pipe3.writeInbound(buf);
      pipe3.runPendingTasks();
      require(buf.refCnt() == 0, "WORLD_STATUS 0xFCAA ByteBuf leaked");
      require(!pipe3.isActive(), "WORLD_STATUS did not immediately close on 0xFCAA");
      require(
          sessions.size() == 0 && conn3.accCapacity() == 0 && conn3.bufferedBytes() == 0,
          "WORLD_STATUS 0xFCAA close leaked session or acc");
    } finally {
      pipe3.finishAndReleaseAll();
    }
    System.out.println("L046_case1_world_status_hardened=PASS");
  }

  // 场景 2：GATEWAY/GAME 慢速逐字节滴流未闭合帧在预认证截止时间到达或超过 4096B 时被硬切断，且 acc 释放。
  private static void testPreAuthSlowDripDeadlineAndAccCap() {
    for (Stage stage : new Stage[] {Stage.GATEWAY, Stage.GAME}) {
      // 2a) 慢速逐字节滴流在预认证截止时间（10s）硬切断，且诊断计数递增、acc 释放。
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var probe = new ProbeStageHandler(stage, false);
      var now = new AtomicLong();
      var conn = new ConnectionHandler(sessions, codec, null, stage, probe, now::get);
      long beforeTimeouts = ReadIdleHandler.preAuthTimeoutCount();
      var pipe = openFrozen(45, 10, now, conn);
      try {
        require(
            conn.accCapacity() == ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES,
            stage + " pre-auth initial accCapacity should be 4096, got " + conn.accCapacity());
        pipe.writeInbound(Unpooled.wrappedBuffer(slowDripHeader(60_000)));
        for (int sec = 1; sec <= 9; sec++) {
          advance(pipe, now, 1);
          ByteBuf drip = Unpooled.wrappedBuffer(new byte[] {0x01});
          pipe.writeInbound(drip);
          require(drip.refCnt() == 0, stage + " drip ByteBuf leaked");
          require(pipe.isActive(), stage + " closed before 10s pre-auth deadline at sec " + sec);
        }
        advance(pipe, now, 1);
        require(!pipe.isActive(), stage + " slow-drip survived past 10s pre-auth deadline");
        require(
            ReadIdleHandler.preAuthTimeoutCount() == beforeTimeouts + 1,
            stage + " preAuthTimeoutCount did not increment");
        require(
            sessions.size() == 0 && conn.accCapacity() == 0 && conn.bufferedBytes() == 0,
            stage + " pre-auth deadline close leaked session or acc");
      } finally {
        pipe.finishAndReleaseAll();
      }

      // 2b) 未认证累计缓冲超过 4096B 立即硬切断并释放 acc。
      var probeCap = new ProbeStageHandler(stage, false);
      var nowCap = new AtomicLong();
      var connCap = new ConnectionHandler(sessions, codec, null, stage, probeCap, nowCap::get);
      var pipeCap = openFrozen(45, 10, nowCap, connCap);
      try {
        pipeCap.writeInbound(Unpooled.wrappedBuffer(slowDripHeader(60_000)));
        byte[] fillToLimit = new byte[ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES - 6];
        pipeCap.writeInbound(Unpooled.wrappedBuffer(fillToLimit));
        require(
            pipeCap.isActive() && connCap.bufferedBytes() == ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES,
            stage + " closed at exact 4096B pre-auth limit");
        ByteBuf overflowByte = Unpooled.wrappedBuffer(new byte[] {0x7F});
        pipeCap.writeInbound(overflowByte);
        pipeCap.runPendingTasks();
        require(overflowByte.refCnt() == 0, stage + " overflow byte leaked");
        require(!pipeCap.isActive(), stage + " did not close at 4097B pre-auth acc overflow");
        require(
            sessions.size() == 0 && connCap.accCapacity() == 0 && connCap.bufferedBytes() == 0,
            stage + " 4096B overflow close leaked session or acc");
      } finally {
        pipeCap.finishAndReleaseAll();
      }
    }
    System.out.println("L046_case2_pre_auth_slowdrip_and_4096_cap=PASS");
  }

  // 场景 3：jfzr.net.readerIdleSec=0 与 -10 下仍安装 ReadIdleHandler 并按安全默认超时断连。
  private static void testReaderIdleSafeFallbackAndForcedInstall() throws Exception {
    String prevIdle = System.getProperty(ReadIdleHandler.PROP_READER_IDLE_SEC);
    String prevWsIdle = System.getProperty(ReadIdleHandler.PROP_WORLD_STATUS_READER_IDLE_SEC);
    String prevDeadline = System.getProperty(ReadIdleHandler.PROP_PRE_AUTH_DEADLINE_SEC);
    try {
      for (String bad : new String[] {"0", "-10", "not-a-number"}) {
        System.setProperty(ReadIdleHandler.PROP_READER_IDLE_SEC, bad);
        System.setProperty(ReadIdleHandler.PROP_WORLD_STATUS_READER_IDLE_SEC, bad);
        require(
            ReadIdleHandler.resolveIdleTimeoutMs(Stage.GAME) == 45_000L,
            "GAME readerIdleSec=" + bad + " did not fall back to 45000ms");
        require(
            ReadIdleHandler.resolveIdleTimeoutMs(Stage.GATEWAY) == 45_000L,
            "GATEWAY readerIdleSec=" + bad + " did not fall back to 45000ms");
        require(
            ReadIdleHandler.resolveIdleTimeoutMs(Stage.WORLD_STATUS) == 15_000L,
            "WORLD_STATUS readerIdleSec=" + bad + " did not fall back to 15000ms");
      }
      System.setProperty(ReadIdleHandler.PROP_READER_IDLE_SEC, "2");
      require(
          ReadIdleHandler.resolveIdleTimeoutMs(Stage.GAME) == 5_000L,
          "readerIdleSec=2 did not clamp to 5000ms lower bound");

      System.setProperty(ReadIdleHandler.PROP_PRE_AUTH_DEADLINE_SEC, "1");
      require(
          ReadIdleHandler.resolvePreAuthDeadlineMs() == 3_000L,
          "preAuthDeadlineSec=1 did not clamp to 3000ms");
      System.setProperty(ReadIdleHandler.PROP_PRE_AUTH_DEADLINE_SEC, "99");
      require(
          ReadIdleHandler.resolvePreAuthDeadlineMs() == 30_000L,
          "preAuthDeadlineSec=99 did not clamp to 30000ms");
      System.setProperty(ReadIdleHandler.PROP_PRE_AUTH_DEADLINE_SEC, "-5");
      require(
          ReadIdleHandler.resolvePreAuthDeadlineMs() == 10_000L,
          "preAuthDeadlineSec=-5 did not fall back to 10000ms");

      // 在 readerIdleSec=0 与 -10 下启动真实 TcpService，确认 ReadIdleHandler 强制安装并按预认证/读空闲断连。
      for (String bad : new String[] {"0", "-10"}) {
        System.setProperty(ReadIdleHandler.PROP_READER_IDLE_SEC, bad);
        System.setProperty(ReadIdleHandler.PROP_PRE_AUTH_DEADLINE_SEC, "3");
        var sessions = new SessionManager();
        var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
        var handler = new ProbeStageHandler(Stage.GATEWAY, false);
        long beforeTimeouts = ReadIdleHandler.preAuthTimeoutCount();
        try (var service =
            TcpService.withHandlerFactory(
                "127.0.0.1",
                0,
                Stage.GATEWAY,
                handler,
                () -> new ConnectionHandler(sessions, codec, null, Stage.GATEWAY, handler, System::nanoTime))) {
          service.start();
          int port = service.port();
          try (var sock = new Socket()) {
            sock.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            sock.setSoTimeout(5000);
            long startMs = System.currentTimeMillis();
            int eof = sock.getInputStream().read();
            long elapsedMs = System.currentTimeMillis() - startMs;
            require(eof == -1, "silent socket under readerIdleSec=" + bad + " was not closed");
            require(
                elapsedMs >= 2_500L && elapsedMs <= 4_800L,
                "unexpected close latency under readerIdleSec=" + bad + ": " + elapsedMs + "ms");
            require(
                ReadIdleHandler.preAuthTimeoutCount() == beforeTimeouts + 1,
                "ReadIdleHandler was not installed under readerIdleSec=" + bad);
          }
        }
        // 同时用虚拟时钟验证 resolveIdleTimeoutMs 返回的 45s 安全默认读空闲能正常切断静默连接。
        var now = new AtomicLong();
        var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, handler, now::get);
        long resolvedMs = ReadIdleHandler.resolveIdleTimeoutMs(Stage.GAME);
        var pipe = openFrozen(TimeUnit.MILLISECONDS.toSeconds(resolvedMs), 0, now, conn);
        try {
          advance(pipe, now, 44);
          require(pipe.isActive(), "closed before 45s fallback idle under readerIdleSec=" + bad);
          advance(pipe, now, 1);
          require(!pipe.isActive(), "did not close at 45s fallback idle under readerIdleSec=" + bad);
        } finally {
          pipe.finishAndReleaseAll();
        }
      }
    } finally {
      restoreProperty(ReadIdleHandler.PROP_READER_IDLE_SEC, prevIdle);
      restoreProperty(ReadIdleHandler.PROP_WORLD_STATUS_READER_IDLE_SEC, prevWsIdle);
      restoreProperty(ReadIdleHandler.PROP_PRE_AUTH_DEADLINE_SEC, prevDeadline);
    }
    System.out.println("L046_case3_reader_idle_safe_fallback_and_install=PASS");
  }

  // 场景 4：正常登录认证后自动取消预认证截止计时器，保留原版 45s 读空闲与完整报文尺寸。
  private static void testAuthenticatedCancelsDeadlineAndRestoresFullBuffer() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new ProbeStageHandler(Stage.GAME, true);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe, now::get);
    long beforeTimeouts = ReadIdleHandler.preAuthTimeoutCount();
    var pipe = openFrozen(45, 10, now, conn);
    try {
      // 第 2 秒完成登录认证。
      advance(pipe, now, 2);
      byte[] loginFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_LOGIN_SIM, new byte[16]);
      pipe.writeInbound(Unpooled.wrappedBuffer(loginFrame));
      require(probe.packets.get() == 1 && pipe.isActive(), "login packet failed");

      // 超过 10s 预认证截止窗口（推进 20s，总计 22s），连接必须保持存活且预认证超时计数不增长。
      advance(pipe, now, 20);
      require(pipe.isActive() && sessions.size() == 1, "authenticated session closed by cancelled pre-auth timer");
      require(
          ReadIdleHandler.preAuthTimeoutCount() == beforeTimeouts,
          "authenticated session incremented preAuthTimeoutCount");

      // 认证后恢复完整报文尺寸（40,000B > 4096B）且刷新 45s 读空闲。
      byte[] largeFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_PROBE_SIM, new byte[40_000]);
      pipe.writeInbound(Unpooled.wrappedBuffer(largeFrame));
      require(probe.packets.get() == 2 && pipe.isActive(), "authenticated session rejected 40KB frame");

      // 保留原版 45s 读空闲：44s 存活，第 45s 断开。
      advance(pipe, now, 44);
      require(pipe.isActive() && sessions.size() == 1, "authenticated session closed before 45s read idle");
      advance(pipe, now, 1);
      require(!pipe.isActive() && sessions.size() == 0, "authenticated session did not close at 45s read idle");
      require(conn.accCapacity() == 0 && conn.bufferedBytes() == 0, "authenticated close leaked acc");
    } finally {
      pipe.finishAndReleaseAll();
    }
    System.out.println("L046_case4_authenticated_cancels_deadline_and_full_buffer=PASS");
  }

  // 场景 5：GATEWAY 异步认证（deliverFrame 返回后在 EventLoop 写入 account）后发心跳或静默均不误断，未认证对照仍准时强断。
  private static void testGatewayAsyncAuthHeartbeatAndSilentSurvivePreAuthDeadline() {
    testGatewayAsyncAuthWithHeartbeat();
    testGatewayAsyncAuthSilentPastDeadline();
    testGatewayUnauthenticatedHeartbeatAndSilentClosed();
    System.out.println("L046_case5_gateway_async_auth_heartbeat_and_silent=PASS");
  }

  private static void testGatewayAsyncAuthWithHeartbeat() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new ProbeStageHandler(Stage.GATEWAY, false);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GATEWAY, probe, now::get);
    long beforeTimeouts = ReadIdleHandler.preAuthTimeoutCount();
    var pipe = openFrozen(45, 10, now, conn);
    try {
      advance(pipe, now, 1);
      byte[] loginFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_LOGIN_SIM, new byte[16]);
      pipe.writeInbound(Unpooled.wrappedBuffer(loginFrame));
      require(probe.packets.get() == 1 && probe.connectedSession != null, "async login frame failed");

      // deliverFrame 返回后在 EventLoop 异步写入账号，模拟 GatewayHandler.completeAuthenticatedLogOn。
      advance(pipe, now, 1);
      pipe.eventLoop().execute(() -> probe.connectedSession.account("alice"));
      pipe.runPendingTasks();

      // 发送合法心跳，应同步取消预认证截止器并刷新 45s 读空闲。
      advance(pipe, now, 3);
      byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
      ByteBuf hbBuf = Unpooled.wrappedBuffer(hb);
      pipe.writeInbound(hbBuf);
      require(hbBuf.refCnt() == 0 && pipe.isActive(), "GATEWAY async-auth heartbeat failed");

      // 推进至 11s（超过 10s 预认证截止期），连接存活且预认证超时计数不增长。
      advance(pipe, now, 6);
      require(pipe.isActive() && sessions.size() == 1, "GATEWAY async-auth heartbeat closed past 10s");
      require(
          ReadIdleHandler.preAuthTimeoutCount() == beforeTimeouts,
          "GATEWAY async-auth heartbeat incremented preAuthTimeoutCount");

      // 后续 45s 读空闲（自第 5s 心跳起算）正常生效：+38s（共 44s 静默）存活，+1s（45s）断开。
      advance(pipe, now, 38);
      require(pipe.isActive() && sessions.size() == 1, "GATEWAY async-auth closed before 45s idle");
      advance(pipe, now, 1);
      require(!pipe.isActive() && sessions.size() == 0, "GATEWAY async-auth did not close at 45s idle");
      require(
          ReadIdleHandler.preAuthTimeoutCount() == beforeTimeouts,
          "GATEWAY async-auth idle close incremented preAuthTimeoutCount");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void testGatewayAsyncAuthSilentPastDeadline() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new ProbeStageHandler(Stage.GATEWAY, false);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GATEWAY, probe, now::get);
    long beforeTimeouts = ReadIdleHandler.preAuthTimeoutCount();
    var pipe = openFrozen(45, 10, now, conn);
    try {
      require(probe.connectedSession != null, "GATEWAY session not captured on connect");
      pipe.eventLoop().execute(() -> probe.connectedSession.account("bob"));
      pipe.runPendingTasks();

      // 10s 内零入站帧（无业务帧也无心跳），推进至 11s 仍应保持活跃且计数增量为 0。
      advance(pipe, now, 11);
      require(pipe.isActive() && sessions.size() == 1, "GATEWAY async-auth silent closed at 10s deadline");
      require(
          ReadIdleHandler.preAuthTimeoutCount() == beforeTimeouts,
          "GATEWAY async-auth silent incremented preAuthTimeoutCount");

      // 继续静默至 45s（44s 存活、45s 由正常读空闲断开）。
      advance(pipe, now, 33);
      require(pipe.isActive() && sessions.size() == 1, "GATEWAY async-auth silent closed before 45s idle");
      advance(pipe, now, 1);
      require(!pipe.isActive() && sessions.size() == 0, "GATEWAY async-auth silent did not close at 45s idle");
      require(
          ReadIdleHandler.preAuthTimeoutCount() == beforeTimeouts,
          "GATEWAY async-auth silent idle close incremented preAuthTimeoutCount");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void testGatewayUnauthenticatedHeartbeatAndSilentClosed() {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);

    // 阴性对照 1：未认证 GATEWAY 发送心跳仍在 10s 截止期准时强断。
    var sessionsHb = new SessionManager();
    var probeHb = new ProbeStageHandler(Stage.GATEWAY, false);
    var nowHb = new AtomicLong();
    var connHb = new ConnectionHandler(sessionsHb, codec, null, Stage.GATEWAY, probeHb, nowHb::get);
    long beforeHb = ReadIdleHandler.preAuthTimeoutCount();
    var pipeHb = openFrozen(45, 10, nowHb, connHb);
    try {
      for (int i = 0; i < 2; i++) {
        advance(pipeHb, nowHb, 3);
        ByteBuf buf = Unpooled.wrappedBuffer(hb);
        pipeHb.writeInbound(buf);
        require(buf.refCnt() == 0 && pipeHb.isActive(), "unauth GATEWAY closed before 10s on hb");
      }
      advance(pipeHb, nowHb, 4);
      require(!pipeHb.isActive() && sessionsHb.size() == 0, "unauth GATEWAY hb survived 10s deadline");
      require(
          ReadIdleHandler.preAuthTimeoutCount() == beforeHb + 1,
          "unauth GATEWAY hb did not increment preAuthTimeoutCount");
    } finally {
      pipeHb.finishAndReleaseAll();
    }

    // 阴性对照 2：未认证 GATEWAY 静默在 10s 截止期准时强断。
    var sessionsSilent = new SessionManager();
    var probeSilent = new ProbeStageHandler(Stage.GATEWAY, false);
    var nowSilent = new AtomicLong();
    var connSilent =
        new ConnectionHandler(sessionsSilent, codec, null, Stage.GATEWAY, probeSilent, nowSilent::get);
    long beforeSilent = ReadIdleHandler.preAuthTimeoutCount();
    var pipeSilent = openFrozen(45, 10, nowSilent, connSilent);
    try {
      advance(pipeSilent, nowSilent, 9);
      require(pipeSilent.isActive(), "unauth GATEWAY silent closed before 10s");
      advance(pipeSilent, nowSilent, 1);
      require(!pipeSilent.isActive() && sessionsSilent.size() == 0, "unauth GATEWAY silent survived 10s");
      require(
          ReadIdleHandler.preAuthTimeoutCount() == beforeSilent + 1,
          "unauth GATEWAY silent did not increment preAuthTimeoutCount");
    } finally {
      pipeSilent.finishAndReleaseAll();
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static final class ProbeStageHandler implements StageHandler.DisconnectObserver {
    private final Stage stage;
    private final boolean authOnLoginPacket;
    private final AtomicInteger packets = new AtomicInteger();
    private Session connectedSession;

    private ProbeStageHandler(Stage stage, boolean authOnLoginPacket) {
      this.stage = stage;
      this.authOnLoginPacket = authOnLoginPacket;
    }

    @Override
    public Stage stage() {
      return stage;
    }

    @Override
    public void onConnect(Session session) {
      this.connectedSession = session;
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      packets.incrementAndGet();
      if (authOnLoginPacket && packet.opcode() == OP_LOGIN_SIM) {
        session.account("l046_player");
      }
    }

    @Override
    public void onDisconnect(Session session) {}
  }

  public static void main(String[] args) throws Exception {
    testWorldStatusNoKeepAliveAndFcaaImmediateClose();
    testPreAuthSlowDripDeadlineAndAccCap();
    testReaderIdleSafeFallbackAndForcedInstall();
    testAuthenticatedCancelsDeadlineAndRestoresFullBuffer();
    testGatewayAsyncAuthHeartbeatAndSilentSurvivePreAuthDeadline();
    System.out.println("L046PreAuthSlowlorisTest ALL PASS");
  }
}
