// 【模块职责】验证 ConnectionHandler 同步泵与延迟续泵在派发异常时的统一故障隔离、日志输出、缓冲释放与断连契约。
// 【上游入口与下游输出】通过 Netty EmbeddedChannel 与 Logback ListAppender 驱动 ConnectionHandler 并断言状态归零。
// 【线程模型与不变量】基于冻结时钟的确定性单线程事件循环，确保 ByteBuf 引用计数归零且断连回调仅触发一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ConnectionHandler.pump/resumeDeferredPump/failAndClose 后必须运行本回归。
package org.jfzr.net;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class ConnectionHandlerDeferredPumpRegression {
  private static final int FRAME_OPCODE = 0x6101;
  private static final int FRAME_BYTES = 6;

  private ConnectionHandlerDeferredPumpRegression() {}

  public static void main(String[] args) {
    syncFrameExceptionClosesAndClearsBuffer();
    deferredPumpFrame17ExceptionClosesAndClearsBuffer();
    normalTwentyFrameBurstDispatchesAll();
    closedBeforeDeferredPumpExitsWithoutError();
    alreadyClosedBeforeDeferredExceptionRemainsIdempotent();
    System.out.println("CONNECTION_HANDLER_DEFERRED_PUMP_REGRESSION=PASS");
  }

  private static void syncFrameExceptionClosesAndClearsBuffer() {
    var harness = openAuthenticatedGameChannel(1, false);
    try {
      ByteBuf burst = coalescedEmptyFrames(4);
      harness.channel.writeInbound(burst);
      harness.channel.runPendingTasks();
      require(burst.refCnt() == 0, "sync failure leaked input ByteBuf");
      require(harness.handler.packets.get() == 1, "expected 1 packet dispatched before failure");
      require(!harness.channel.isActive(), "sync failure did not close channel");
      require(harness.inbound.bufferedBytes() == 0, "sync failure leaked buffered bytes");
      require(harness.inbound.accCapacity() == 0, "sync failure did not clear acc buffer");
      require(harness.sessions.size() == 0, "sync failure leaked session");
      require(harness.handler.disconnects.get() == 1, "sync failure disconnect count mismatch");
      require(
          countErrorLogs(harness.appender, "sync-frame-1-boom") == 1,
          "sync failure missing ERROR log with stack trace");
    } finally {
      harness.close();
    }
  }

  private static void deferredPumpFrame17ExceptionClosesAndClearsBuffer() {
    var harness = openAuthenticatedGameChannel(17, false);
    try {
      ByteBuf burst = coalescedEmptyFrames(20);
      harness.channel.writeInbound(burst);
      harness.channel.runPendingTasks();
      require(burst.refCnt() == 0, "deferred failure leaked input ByteBuf");
      require(
          harness.handler.packets.get() == 16,
          "expected 16 sync frames before deferred pump, got " + harness.handler.packets.get());
      require(
          harness.inbound.bufferedBytes() == 4 * FRAME_BYTES,
          "expected 24 buffered bytes before deferred pump, got " + harness.inbound.bufferedBytes());

      harness.advanceMillis(1);
      require(
          harness.handler.packets.get() == 17,
          "expected failure on 17th frame, got " + harness.handler.packets.get());
      require(!harness.channel.isActive(), "deferred pump failure did not close channel");
      require(
          harness.inbound.bufferedBytes() == 0,
          "deferred pump failure leaked buffered bytes=" + harness.inbound.bufferedBytes());
      require(harness.inbound.accCapacity() == 0, "deferred pump failure did not clear acc buffer");
      require(harness.sessions.size() == 0, "deferred pump failure leaked session");
      require(
          harness.handler.disconnects.get() == 1,
          "deferred pump failure expected disconnects=1, got " + harness.handler.disconnects.get());
      require(
          countErrorLogs(harness.appender, "deferred-frame-17-boom") == 1,
          "deferred pump failure missing ERROR log with stack trace");
    } finally {
      harness.close();
    }
  }

  private static void normalTwentyFrameBurstDispatchesAll() {
    var harness = openAuthenticatedGameChannel(-1, false);
    try {
      ByteBuf burst = coalescedEmptyFrames(20);
      harness.channel.writeInbound(burst);
      harness.channel.runPendingTasks();
      require(burst.refCnt() == 0, "normal burst leaked input ByteBuf");
      require(harness.handler.packets.get() == 16, "expected 16 frames dispatched synchronously");
      require(harness.channel.isActive(), "normal burst closed active channel prematurely");

      harness.advanceMillis(1);
      require(harness.handler.packets.get() == 20, "expected all 20 frames dispatched");
      require(harness.channel.isActive(), "channel should stay active after normal deferred pump");
      require(harness.inbound.bufferedBytes() == 0, "normal deferred pump left buffered bytes");
      require(harness.sessions.size() == 1, "normal deferred pump unexpectedly removed session");
      require(harness.handler.disconnects.get() == 0, "normal deferred pump triggered disconnect");
      require(countErrorLogs(harness.appender, "") == 0, "normal deferred pump logged ERROR");
    } finally {
      harness.close();
    }
  }

  private static void closedBeforeDeferredPumpExitsWithoutError() {
    var harness = openAuthenticatedGameChannel(17, false);
    try {
      ByteBuf burst = coalescedEmptyFrames(20);
      harness.channel.writeInbound(burst);
      harness.channel.runPendingTasks();
      require(burst.refCnt() == 0, "pre-close burst leaked input ByteBuf");
      require(harness.handler.packets.get() == 16, "expected 16 sync frames before external close");

      harness.channel.close();
      harness.channel.runPendingTasks();
      harness.advanceMillis(1);
      require(!harness.channel.isActive(), "channel should remain closed");
      require(harness.handler.packets.get() == 16, "closed channel should not dispatch 17th frame");
      require(harness.inbound.bufferedBytes() == 0, "closed channel retained buffered bytes");
      require(harness.sessions.size() == 0, "closed channel leaked session");
      require(harness.handler.disconnects.get() == 1, "closed channel disconnect count mismatch");
      require(countErrorLogs(harness.appender, "") == 0, "external close should not log ERROR");
    } finally {
      harness.close();
    }
  }

  private static void alreadyClosedBeforeDeferredExceptionRemainsIdempotent() {
    var harness = openAuthenticatedGameChannel(17, true);
    try {
      ByteBuf burst = coalescedEmptyFrames(20);
      harness.channel.writeInbound(burst);
      harness.channel.runPendingTasks();
      require(burst.refCnt() == 0, "idempotent test leaked input ByteBuf");

      harness.advanceMillis(1);
      require(!harness.channel.isActive(), "channel should be closed after idempotent failure");
      require(harness.inbound.bufferedBytes() == 0, "idempotent failure leaked buffered bytes");
      require(harness.inbound.accCapacity() == 0, "idempotent failure did not clear acc buffer");
      require(harness.sessions.size() == 0, "idempotent failure leaked session");
      require(
          harness.handler.disconnects.get() == 1,
          "disconnect must remain idempotent, got " + harness.handler.disconnects.get());
      require(
          countErrorLogs(harness.appender, "deferred-frame-17-boom") == 1,
          "idempotent failure missing ERROR log");
    } finally {
      harness.close();
    }
  }

  private static TestHarness openAuthenticatedGameChannel(
      int failOnPacketIndex, boolean closeChannelBeforeThrow) {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
    var handler = new FaultInjectingHandler(failOnPacketIndex, closeChannelBeforeThrow);
    var inbound = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, handler, now::get);

    Logger connLogger = (Logger) LoggerFactory.getLogger(ConnectionHandler.class);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    connLogger.addAppender(appender);

    var channel = new EmbeddedChannel(inbound);
    channel.freezeTime();
    return new TestHarness(sessions, inbound, handler, channel, now, connLogger, appender);
  }

  private static ByteBuf coalescedEmptyFrames(int count) {
    byte[] single = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, FRAME_OPCODE, new byte[0]);
    require(single.length == FRAME_BYTES, "expected 6-byte empty frame, got " + single.length);
    ByteBuf buf = Unpooled.buffer(count * FRAME_BYTES);
    for (int i = 0; i < count; i++) {
      buf.writeBytes(single);
    }
    return buf;
  }

  private static long countErrorLogs(ListAppender<ILoggingEvent> appender, String expectedCause) {
    return appender.list.stream()
        .filter(e -> e.getLevel() == Level.ERROR)
        .filter(e -> e.getFormattedMessage().contains("处理数据失败"))
        .filter(
            e ->
                expectedCause.isEmpty()
                    || (e.getThrowableProxy() != null
                        && expectedCause.equals(e.getThrowableProxy().getMessage())))
        .count();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private record TestHarness(
      SessionManager sessions,
      ConnectionHandler inbound,
      FaultInjectingHandler handler,
      EmbeddedChannel channel,
      AtomicLong now,
      Logger connLogger,
      ListAppender<ILoggingEvent> appender) {
    void advanceMillis(long millis) {
      now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
      channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
      channel.runScheduledPendingTasks();
      channel.runPendingTasks();
    }

    void close() {
      connLogger.detachAppender(appender);
      appender.stop();
      channel.finishAndReleaseAll();
    }
  }

  private static final class FaultInjectingHandler implements StageHandler.DisconnectObserver {
    private final int failOnPacketIndex;
    private final boolean closeChannelBeforeThrow;
    private final AtomicInteger packets = new AtomicInteger();
    private final AtomicInteger disconnects = new AtomicInteger();

    private FaultInjectingHandler(int failOnPacketIndex, boolean closeChannelBeforeThrow) {
      this.failOnPacketIndex = failOnPacketIndex;
      this.closeChannelBeforeThrow = closeChannelBeforeThrow;
    }

    @Override
    public Stage stage() {
      return Stage.GAME;
    }

    @Override
    public void onConnect(Session session) {
      session.account("deferred_pump_tester");
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      int index = packets.incrementAndGet();
      if (index == failOnPacketIndex) {
        if (closeChannelBeforeThrow) {
          session.channel().close();
        }
        String label = index == 1 ? "sync-frame-1-boom" : "deferred-frame-" + index + "-boom";
        throw new RuntimeException(label);
      }
    }

    @Override
    public void onDisconnect(Session session) {
      disconnects.incrementAndGet();
    }
  }
}
