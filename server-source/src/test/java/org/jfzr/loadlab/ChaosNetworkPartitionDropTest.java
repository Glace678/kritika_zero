// 【模块职责】L094 黑洞粘包续读单元测试、blackoutBurstKick 基线复现与 64 连接×300 次混沌网络压测套件。
// 【上游入口与下游输出】验证 L094_BlackoutBurstDrainGuard、原版 ConnectionHandler 基线行为及 SboxCryptor 密流同步。
// 【线程模型与不变量】回环压测与 EmbeddedChannel 隔离运行，结束后释放全部 ByteBuf、Socket 与 Netty EventLoopGroup。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改续读阈值或协议解码逻辑后直接执行本类 main() 回归。
package org.jfzr.loadlab;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.ReferenceCountUtil;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L094_BlackoutBurstDrainGuard;
import org.jfzr.redteam.guards.L094_BlackoutBurstDrainGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class ChaosNetworkPartitionDropTest {
  private static final int KEY_SEED = 5;
  private static final int BLACKOUT_BURST_FRAMES = 70;
  private static final int BASE_OPCODE = 0x6200;
  private static final int CHAOS_CONNECTIONS = 64;
  private static final int CHAOS_TOTAL_EVENTS = 300;

  private ChaosNetworkPartitionDropTest() {}

  public static void main(String[] args) throws Exception {
    testGuardUnitBurstAndIdempotency();
    testGuardUnitFloodAndBufferProtection();
    testGuardUnitNegativeClockWindow();
    testBaselineBlackoutBurstKickRepro();
    testGuardedBlackoutBurstZeroDesync();
    testChaos64Connections300Events();
    System.out.println("L094_ALL_TESTS_PASSED=true");
  }

  private static void testGuardUnitBurstAndIdempotency() {
    var guard = new L094_BlackoutBurstDrainGuard(Stage.GAME);
    var pipe = new EmbeddedChannel();
    long now = TimeUnit.SECONDS.toNanos(10);
    var resumeRuns = new AtomicInteger();
    var closeRuns = new AtomicInteger();
    try {
      require(guard.admitInboundBytes(now, 2800, 0) == Decision.DISPATCH, "合法入站字节被误拒");
      for (int i = 0; i < 64; i++) {
        require(guard.evaluateDispatch(i, 2800 - i * 40, now) == Decision.DISPATCH, "前 64 帧被误拒");
      }
      require(guard.evaluateDispatch(64, 240, now) == Decision.YIELD_AND_RESCHEDULE, "第 65 帧应让出续读");
      boolean keepGoing = guard.handlePerReadBudgetReached(
          pipe.eventLoop(), guard.windowFrames(), guard.windowBytes(), 240,
          resumeRuns::incrementAndGet, closeRuns::incrementAndGet);
      require(!keepGoing && closeRuns.get() == 0 && guard.drainScheduled(), "合法突发不应断线");
      require(guard.scheduleResume(pipe.eventLoop(), resumeRuns::incrementAndGet), "幂等调度失败");
      require(guard.yieldCount() == 1, "重复调度不应累加 yieldCount");

      pipe.runPendingTasks();
      require(resumeRuns.get() == 1 && guard.resumedCount() == 1 && !guard.drainScheduled(), "续读未执行");
      for (int i = 0; i < 6; i++) {
        require(guard.evaluateDispatch(i, 240 - i * 40, now) == Decision.DISPATCH, "续读轮次应放行剩余帧");
      }
      require(guard.windowFrames() == 70, "最终滑窗计数应为 70");

      guard.scheduleResume(pipe.eventLoop(), resumeRuns::incrementAndGet);
      guard.markClosed();
      pipe.runPendingTasks();
      require(resumeRuns.get() == 1, "断线后不应再执行已排程续读");
      System.out.println("unit_guard_burst_and_idempotency=PASS");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void testGuardUnitFloodAndBufferProtection() {
    long now = TimeUnit.SECONDS.toNanos(20);
    var pipe = new EmbeddedChannel();
    try {
      var ppsGuard = new L094_BlackoutBurstDrainGuard(Stage.GAME);
      var ppsClosed = new AtomicInteger();
      ppsGuard.handlePerReadBudgetReached(pipe.eventLoop(), 200, 8000, 240, () -> {}, ppsClosed::incrementAndGet);
      require(ppsClosed.get() == 1 && ppsGuard.lastDecision() == Decision.CLOSE_PPS_FLOOD, "200 pps 洪泛未拦截");

      var bpsGuard = new L094_BlackoutBurstDrainGuard(Stage.GAME);
      int overBps = L094_BlackoutBurstDrainGuard.DEFAULT_MAX_BPS + 1;
      require(bpsGuard.admitInboundBytes(now, overBps, 0) == Decision.CLOSE_BPS_FLOOD, "256 KB/s 洪泛未拦截");
      var bpsClosed = new AtomicInteger();
      bpsGuard.handlePerReadBudgetReached(pipe.eventLoop(), 64, overBps, 240, () -> {}, bpsClosed::incrementAndGet);
      require(bpsClosed.get() == 1 && bpsGuard.lastDecision() == Decision.CLOSE_BPS_FLOOD, "BPS 洪泛未回调断线");

      var bufGuard = new L094_BlackoutBurstDrainGuard(Stage.GAME);
      var bufClosed = new AtomicInteger();
      int overBuf = L094_BlackoutBurstDrainGuard.DEFAULT_MAX_ACC_BYTES + 1;
      bufGuard.handlePerReadBudgetReached(pipe.eventLoop(), 64, 65536, overBuf, () -> {}, bufClosed::incrementAndGet);
      require(bufClosed.get() == 1 && bufGuard.lastDecision() == Decision.CLOSE_BUFFER_OVERFLOW, "缓冲硬上限未拦截");
      System.out.println("unit_guard_flood_and_buffer=PASS");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void testGuardUnitNegativeClockWindow() {
    var guard = new L094_BlackoutBurstDrainGuard(Stage.WORLD_STATUS);
    long negativeT = -50_000_000L;
    for (int i = 0; i < L094_BlackoutBurstDrainGuard.DEFAULT_MAX_PPS_WORLD_STATUS; i++) {
      require(guard.evaluateDispatch(i, 64, negativeT) == Decision.DISPATCH, "负时钟合法帧被拒");
    }
    require(guard.evaluateDispatch(16, 64, negativeT) == Decision.CLOSE_PPS_FLOOD, "负时钟超限未拒");
    require(guard.evaluateDispatch(0, 64, 10_000_000_000L) == Decision.DISPATCH, "跨零点滑窗未重置");
    require(guard.windowFrames() == 1, "跨零点滑窗计数异常");
    System.out.println("unit_guard_negative_clock=PASS");
  }

  private static void testBaselineBlackoutBurstKickRepro() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(30));
    var dispatched = new AtomicInteger();
    StageHandler stageHandler = new StageHandler() {
      @Override public Stage stage() { return Stage.GAME; }
      @Override public void onConnect(Session s) { s.account("l094_baseline"); s.enableCrypt(KEY_SEED, KEY_SEED); }
      @Override public void onPacket(Session s, Packet p) { dispatched.incrementAndGet(); }
    };
    ConnectionHandler baseline = newBaselineConnectionHandler(sessions, codec, opcodes, Stage.GAME, stageHandler, now::get);
    var channel = new EmbeddedChannel(baseline);
    try {
      ByteBuf burst = buildEncryptedBurst(BLACKOUT_BURST_FRAMES, KEY_SEED, new ArrayList<>());
      channel.writeInbound(burst);
      channel.runPendingTasks();
      require(burst.refCnt() == 0, "基线探针 ByteBuf 泄漏");
      require(dispatched.get() == 64 && !channel.isActive(), "基线探针未复现 64 帧硬断线");
      require(sessions.size() == 0, "基线断线后会话未清理");
      System.out.printf("baseline_blackoutBurstKick=REPRODUCED framesDispatched=%d channelActive=%s%n",
          dispatched.get(), channel.isActive());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testGuardedBlackoutBurstZeroDesync() {
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(40));
    var expected = new ArrayList<ExpectedFrame>();
    var handler = new GuardedDecryptHandler(Stage.GAME, KEY_SEED, now::get);
    var channel = new EmbeddedChannel(handler);
    try {
      ByteBuf burst = buildEncryptedBurst(BLACKOUT_BURST_FRAMES, KEY_SEED, expected);
      channel.writeInbound(burst);
      channel.runPendingTasks();
      require(burst.refCnt() == 0, "胶囊路径 ByteBuf 泄漏");
      require(handler.firstYieldDispatched() == 64, "首轮让出时应恰好派发 64 帧");
      require(handler.guard().yieldCount() == 1 && handler.guard().resumedCount() == 1, "EventLoop 续读次数异常");
      require(handler.dispatchedCount() == BLACKOUT_BURST_FRAMES, "续读后应完整派发 70 帧");
      require(channel.isActive() && !handler.closedByMaxFramesPerRead(), "合法 70 帧突发被误踢");
      verifyDecryptedFrames(expected, handler.receivedFrames());

      byte[] tailFrame = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
      var followUpCipher = SboxCryptor.forServerDownlink(KEY_SEED);
      advanceCipherToMatch(followUpCipher, expected);
      followUpCipher.encodeInPlace(tailFrame, 4, tailFrame.length - 4);
      channel.writeInbound(Unpooled.wrappedBuffer(tailFrame));
      channel.runPendingTasks();
      require(channel.isActive() && handler.heartbeats() == 1, "续读后心跳恢复失败");
      require(handler.decryptorCounter() == followUpCipher.counter(), "S-box 密流计数器偏移");
      System.out.printf("guarded_blackoutBurst=PASS framesDispatched=%d channelClosedByMaxFramesPerRead=%s sboxStreamDesyncCount=0 yields=%d%n",
          handler.dispatchedCount(), handler.closedByMaxFramesPerRead(), handler.guard().yieldCount());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testChaos64Connections300Events() throws Exception {
    EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    EventLoopGroup worker = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    var metrics = new ChaosServerMetrics();
    Channel serverChannel = null;
    try {
      serverChannel = startChaosServer(boss, worker, metrics);
      int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
      ChaosResult result = runChaosClients(port);
      awaitZero(metrics.activeChannels, 5_000L);
      require(result.totalEvents == CHAOS_TOTAL_EVENTS, "混沌事件总数不匹配");
      require(result.burstEvents > 0 && result.rstEvents > 0 && result.halfPacketEvents > 0, "混沌事件分布缺失");
      int expectedBurstFrames = result.burstEvents * BLACKOUT_BURST_FRAMES;
      require(metrics.burstDecodedFrames.get() == expectedBurstFrames, "黑洞突发帧数不符");
      require(metrics.desyncCount.get() == 0, "混沌压测出现 S-box 密流错位");
      require(metrics.closedByMaxFrames.get() == 0, "混沌压测出现 64 帧误踢");
      System.out.printf("chaos_64conn_300events=PASS events=%d bursts=%d halfPackets=%d rsts=%d burstFrames=%d desync=0 activeLeft=%d%n",
          result.totalEvents, result.burstEvents, result.halfPacketEvents, result.rstEvents,
          metrics.burstDecodedFrames.get(), metrics.activeChannels.get());
    } finally {
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      boss.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
      worker.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static Channel startChaosServer(EventLoopGroup boss, EventLoopGroup worker, ChaosServerMetrics metrics)
      throws InterruptedException {
    var bootstrap = new ServerBootstrap()
        .group(boss, worker)
        .channel(NioServerSocketChannel.class)
        .option(ChannelOption.SO_BACKLOG, 128)
        .childOption(ChannelOption.TCP_NODELAY, true)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override protected void initChannel(SocketChannel ch) {
            ch.pipeline().addLast(new GuardedDecryptHandler(Stage.GAME, KEY_SEED, System::nanoTime, metrics));
          }
        });
    return bootstrap.bind("127.0.0.1", 0).sync().channel();
  }

  private static ChaosResult runChaosClients(int port) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(16);
    var burstCount = new AtomicInteger();
    var halfCount = new AtomicInteger();
    var rstCount = new AtomicInteger();
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      int basePerConn = CHAOS_TOTAL_EVENTS / CHAOS_CONNECTIONS;
      int extra = CHAOS_TOTAL_EVENTS % CHAOS_CONNECTIONS;
      for (int c = 0; c < CHAOS_CONNECTIONS; c++) {
        int connId = c;
        int rounds = basePerConn + (c < extra ? 1 : 0);
        tasks.add(() -> executeChaosConnection(port, connId, rounds, burstCount, halfCount, rstCount));
      }
      int total = 0;
      for (Future<Integer> future : pool.invokeAll(tasks)) {
        total += future.get(20, TimeUnit.SECONDS);
      }
      return new ChaosResult(total, burstCount.get(), halfCount.get(), rstCount.get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static int executeChaosConnection(
      int port, int connId, int rounds,
      AtomicInteger burstCount, AtomicInteger halfCount, AtomicInteger rstCount) throws Exception {
    int completed = 0;
    for (int r = 0; r < rounds; r++) {
      int mode = (connId + r) % 3;
      if (mode == 0) {
        sendBlackoutBurstOverTcp(port);
        burstCount.incrementAndGet();
      } else if (mode == 1) {
        sendHalfPacketTruncationOverTcp(port);
        halfCount.incrementAndGet();
      } else {
        sendTcpRstOverTcp(port);
        rstCount.incrementAndGet();
      }
      completed++;
    }
    return completed;
  }

  private static void sendBlackoutBurstOverTcp(int port) throws Exception {
    try (var socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
      socket.setTcpNoDelay(true);
      socket.setSoTimeout(3000);
      OutputStream out = socket.getOutputStream();
      out.write(buildEncryptedBurstBytes(BLACKOUT_BURST_FRAMES, KEY_SEED));
      out.flush();
      int ack = socket.getInputStream().read();
      require(ack == BLACKOUT_BURST_FRAMES, "TCP 黑洞突发服务端未回执完整 70 帧，收到=" + ack);
    }
  }

  private static void sendHalfPacketTruncationOverTcp(int port) throws Exception {
    try (var socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
      socket.setTcpNoDelay(true);
      byte[] wire = buildEncryptedBurstBytes(4, KEY_SEED);
      OutputStream out = socket.getOutputStream();
      out.write(wire, 0, wire.length / 2 + 3);
      out.flush();
    }
  }

  private static void sendTcpRstOverTcp(int port) throws Exception {
    try (var socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
      socket.setSoLinger(true, 0);
      byte[] wire = buildEncryptedBurstBytes(2, KEY_SEED);
      OutputStream out = socket.getOutputStream();
      out.write(wire, 0, 12);
      out.flush();
    }
  }

  private static ConnectionHandler newBaselineConnectionHandler(
      SessionManager sessions, FrameCodec codec, OpcodeRegistry opcodes,
      Stage stage, StageHandler handler, LongSupplier clock) throws Exception {
    Constructor<ConnectionHandler> ctor = ConnectionHandler.class.getDeclaredConstructor(
        SessionManager.class, FrameCodec.class, OpcodeRegistry.class,
        Stage.class, StageHandler.class, LongSupplier.class);
    ctor.setAccessible(true);
    return ctor.newInstance(sessions, codec, opcodes, stage, handler, clock);
  }

  private static ByteBuf buildEncryptedBurst(int count, int keySeed, List<ExpectedFrame> expected) {
    var cipher = SboxCryptor.forServerDownlink(keySeed);
    var buf = Unpooled.buffer(count * 40);
    for (int i = 0; i < count; i++) {
      int opcode = BASE_OPCODE + i;
      byte[] body = deterministicBody(i);
      expected.add(new ExpectedFrame(opcode, body));
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
      cipher.encodeInPlace(frame, 4, frame.length - 4);
      buf.writeBytes(frame);
    }
    return buf;
  }

  private static byte[] buildEncryptedBurstBytes(int count, int keySeed) {
    ByteBuf buf = buildEncryptedBurst(count, keySeed, new ArrayList<>());
    try {
      byte[] bytes = new byte[buf.readableBytes()];
      buf.readBytes(bytes);
      return bytes;
    } finally {
      buf.release();
    }
  }

  private static byte[] deterministicBody(int index) {
    byte[] body = new byte[34];
    for (int b = 0; b < body.length; b++) {
      body[b] = (byte) ((index * 31 + b * 17 + 7) & 0xFF);
    }
    return body;
  }

  private static void verifyDecryptedFrames(List<ExpectedFrame> expected, List<Packet> actual) {
    require(actual.size() == expected.size(), "解包帧数不符: expected=" + expected.size() + " actual=" + actual.size());
    for (int i = 0; i < expected.size(); i++) {
      require(actual.get(i).opcode() == expected.get(i).opcode(), "第 " + i + " 帧 opcode 错位");
      require(Arrays.equals(actual.get(i).body(), expected.get(i).body()), "第 " + i + " 帧 S-box 明文错位");
    }
  }

  private static void advanceCipherToMatch(SboxCryptor cipher, List<ExpectedFrame> frames) {
    for (ExpectedFrame frame : frames) {
      byte[] dummy = new byte[2 + frame.body().length];
      cipher.encodeInPlace(dummy, 0, dummy.length);
    }
  }

  private static void awaitZero(AtomicInteger counter, long timeoutMs) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (System.nanoTime() < deadline) {
      if (counter.get() == 0) {
        return;
      }
      Thread.sleep(15);
    }
    require(counter.get() == 0, "等待连接释放超时，剩余活跃连接=" + counter.get());
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private record ExpectedFrame(int opcode, byte[] body) {}
  private record ChaosResult(int totalEvents, int burstEvents, int halfPacketEvents, int rstEvents) {}

  private static final class ChaosServerMetrics {
    final AtomicInteger burstDecodedFrames = new AtomicInteger();
    final AtomicInteger desyncCount = new AtomicInteger();
    final AtomicInteger closedByMaxFrames = new AtomicInteger();
    final AtomicInteger activeChannels = new AtomicInteger();
  }

  private static final class GuardedDecryptHandler extends ChannelInboundHandlerAdapter {
    private final FrameCodec frameCodec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    private final L094_BlackoutBurstDrainGuard guard;
    private final SboxCryptor decryptor;
    private final LongSupplier clock;
    private final List<Packet> received = new ArrayList<>();
    private final ChaosServerMetrics metrics;
    private ChannelHandlerContext ctx;
    private byte[] acc = new byte[4096];
    private int accPos;
    private int accLen;
    private int dispatched;
    private int firstYieldDispatched = -1;
    private int heartbeats;
    private boolean closedByMaxFrames;

    private GuardedDecryptHandler(Stage stage, int keySeed, LongSupplier clock) {
      this(stage, keySeed, clock, null);
    }

    private GuardedDecryptHandler(Stage stage, int keySeed, LongSupplier clock, ChaosServerMetrics metrics) {
      this.guard = new L094_BlackoutBurstDrainGuard(stage);
      this.decryptor = SboxCryptor.forClientUplink(keySeed);
      this.clock = clock;
      this.metrics = metrics;
    }

    @Override public void channelActive(ChannelHandlerContext channelCtx) {
      this.ctx = channelCtx;
      this.guard.reset();
      if (this.metrics != null) {
        this.metrics.activeChannels.incrementAndGet();
      }
    }

    @Override public void channelRead(ChannelHandlerContext channelCtx, Object msg) {
      ByteBuf buf = (ByteBuf) msg;
      try {
        int readable = buf.readableBytes();
        if (readable <= 0 || this.guard.isClosed()) {
          return;
        }
        if (this.guard.admitInboundBytes(this.clock.getAsLong(), readable, buffered()).shouldClose()) {
          closeNow();
          return;
        }
        append(buf, readable);
        pump();
      } finally {
        ReferenceCountUtil.release(msg);
      }
    }

    private void pump() {
      int dispatchedInPump = 0;
      while (buffered() >= FrameCodec.HEADER_LEN && !this.guard.isClosed()) {
        FrameCodec.Verdict verdict = FrameCodec.validate(this.acc, this.accPos, buffered());
        if (verdict.reject() == FrameCodec.Reject.NEED_MORE || verdict.reject() == FrameCodec.Reject.INCOMPLETE) {
          compact();
          return;
        }
        if (verdict.fatal()) {
          closeNow();
          return;
        }
        Decision decision = this.guard.evaluateDispatch(dispatchedInPump, buffered(), this.clock.getAsLong());
        if (decision == Decision.YIELD_AND_RESCHEDULE) {
          if (this.firstYieldDispatched < 0) {
            this.firstYieldDispatched = this.dispatched;
          }
          this.guard.scheduleResume(this.ctx.executor(), this::pump);
          return;
        }
        if (decision.shouldClose()) {
          markMaxFrameClose();
          return;
        }
        consumeOneFrame(verdict.header().totalLength());
        dispatchedInPump++;
      }
    }

    private void consumeOneFrame(int frameLength) {
      byte[] frameBytes = new byte[frameLength];
      System.arraycopy(this.acc, this.accPos, frameBytes, 0, frameLength);
      this.accPos += frameLength;
      if (this.accPos >= this.accLen) {
        this.accPos = 0;
        this.accLen = 0;
      }
      this.decryptor.decodeInPlace(frameBytes, 4, frameLength - 4);
      FrameCodec.Decoded decoded = this.frameCodec.tryDecode(frameBytes, frameLength);
      if (decoded.frame() == null) {
        return;
      }
      if (FrameCodec.isHeartbeat(frameBytes)) {
        this.heartbeats++;
        return;
      }
      onBusinessPacket(decoded.frame());
    }

    private void onBusinessPacket(Packet packet) {
      int idx = this.dispatched++;
      if (this.metrics == null) {
        this.received.add(packet);
        return;
      }
      if (packet.opcode() != BASE_OPCODE + idx || !Arrays.equals(packet.body(), deterministicBody(idx))) {
        this.metrics.desyncCount.incrementAndGet();
      }
      if (this.dispatched == BLACKOUT_BURST_FRAMES) {
        this.metrics.burstDecodedFrames.addAndGet(this.dispatched);
        this.ctx.writeAndFlush(Unpooled.wrappedBuffer(new byte[] {(byte) this.dispatched}));
      }
    }

    private void append(ByteBuf src, int len) {
      if (this.accLen + len > this.acc.length) {
        compact();
      }
      if (this.accLen + len > this.acc.length) {
        int nextCap = Math.min(this.guard.maxPendingBytes(), Math.max(this.acc.length * 2, this.accLen + len));
        this.acc = Arrays.copyOf(this.acc, nextCap);
      }
      src.readBytes(this.acc, this.accLen, len);
      this.accLen += len;
    }

    private void compact() {
      if (this.accPos == 0) {
        return;
      }
      int rem = this.accLen - this.accPos;
      if (rem > 0) {
        System.arraycopy(this.acc, this.accPos, this.acc, 0, rem);
      }
      this.accPos = 0;
      this.accLen = rem;
    }

    private void markMaxFrameClose() {
      this.closedByMaxFrames = true;
      if (this.metrics != null) {
        this.metrics.closedByMaxFrames.incrementAndGet();
      }
      closeNow();
    }

    private void closeNow() {
      this.guard.markClosed();
      this.accPos = 0;
      this.accLen = 0;
      if (this.ctx != null) {
        this.ctx.close();
      }
    }

    @Override public void channelInactive(ChannelHandlerContext channelCtx) {
      this.guard.markClosed();
      this.accPos = 0;
      this.accLen = 0;
      if (this.metrics != null) {
        this.metrics.activeChannels.decrementAndGet();
      }
    }

    @Override public void exceptionCaught(ChannelHandlerContext channelCtx, Throwable cause) { closeNow(); }
    private int buffered() { return this.accLen - this.accPos; }
    L094_BlackoutBurstDrainGuard guard() { return this.guard; }
    int dispatchedCount() { return this.dispatched; }
    int firstYieldDispatched() { return this.firstYieldDispatched; }
    int heartbeats() { return this.heartbeats; }
    boolean closedByMaxFramesPerRead() { return this.closedByMaxFrames; }
    int decryptorCounter() { return this.decryptor.counter(); }
    List<Packet> receivedFrames() { return this.received; }
  }
}
