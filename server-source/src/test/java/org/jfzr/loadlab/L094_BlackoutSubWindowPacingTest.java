// 【模块职责】L094 100ms 子窗口平滑排空测试套件：复现 c76e293b7 基线第 41 帧误踢并验证胶囊排空与洪泛硬断连。
// 【上游入口与下游输出】独立运行于 JDK 21 进程，驱动原版 ConnectionHandler、InboundRateLimiter 与 L094_BlackoutSubWindowPacingGuard。
// 【线程模型与不变量】基于 Netty EmbeddedChannel 单线程事件循环与可控单调时钟，结束前释放全部 ByteBuf 与通道。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做纯内存隔离验证，不改动存量源码；修改 L094 胶囊后全量复跑本类 main()。
package org.jfzr.loadlab;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L094_BlackoutSubWindowPacingGuard;
import org.jfzr.redteam.guards.L094_BlackoutSubWindowPacingGuard.Action;
import org.jfzr.redteam.guards.L094_BlackoutSubWindowPacingGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L094_BlackoutSubWindowPacingTest {
  private static final int KEY_SEED = 7;
  private static final int BLACKOUT_BURST_FRAMES = 70;
  private static final int FLOOD_PPS_FRAMES = 201;
  private static final int BASE_OPCODE = 0x6200;
  private static int checks;

  private L094_BlackoutSubWindowPacingTest() {}

  public static void main(String[] args) {
    testBaselineRepro41stFrameDisconnect();
    testGuardDecisionUnitMatrix();
    testGuarded70FrameBlackoutRecoveryZeroKickAndZeroDesync();
    testGuarded201PpsFloodTriggersCloseRateLimit();
    testGuardedUnauthLimitsTriggerHardClose();
    System.out.println("PASS L094_BlackoutSubWindowPacingTest checks=" + checks);
  }

  /**
   * 基线对照（c76e293b7）：已认证 GAME 连接在 5 秒黑洞后一次性收到 70 帧合法粘包。
   * 1ms 延迟泵在首 100ms 桶内连续派发 16 + 16 + 8 = 40 帧，第 41 帧被 tryConsumeFrame 误判并强断。
   */
  private static void testBaselineRepro41stFrameDisconnect() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
    var dispatched = new AtomicInteger();
    StageHandler handler = new StageHandler() {
      @Override public Stage stage() { return Stage.GAME; }
      @Override public void onConnect(Session s) {
        s.account("l094_baseline_41");
        s.enableCrypt(KEY_SEED, KEY_SEED);
      }
      @Override public void onPacket(Session s, Packet p) { dispatched.incrementAndGet(); }
    };
    var baseline = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, handler, now::get);
    var channel = new EmbeddedChannel(baseline);
    try {
      ByteBuf burst = buildEncryptedBurst(BLACKOUT_BURST_FRAMES, KEY_SEED, new ArrayList<>());
      channel.writeInbound(burst);
      int afterFirstRead = dispatched.get();
      assertEquals(16, afterFirstRead, "基线首轮读应恰好派发 16 帧后进入 1ms 延迟泵");
      assertTrue(channel.isActive(), "基线首轮 16 帧后通道仍应存活");

      for (int tick = 0; tick < 5 && channel.isActive(); tick++) {
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
        channel.advanceTimeBy(1, TimeUnit.MILLISECONDS);
        channel.runScheduledPendingTasks();
      }
      assertEquals(0, burst.refCnt(), "基线探针 ByteBuf 应完全释放");
      assertEquals(40, dispatched.get(), "c76e293b7 基线应在派发 40 帧后于第 41 帧断连");
      assertTrue(!channel.isActive(), "c76e293b7 基线通道应被帧速率超限强断");
      assertEquals(0, sessions.size(), "基线断连后会话应清理");
      System.out.printf(
          "baseline_c76e293b7_repro=CONFIRMED framesSent=%d framesAfterFirstRead=%d "
              + "framesDispatched=%d channelClosed=%s%n",
          BLACKOUT_BURST_FRAMES, afterFirstRead, dispatched.get(), !channel.isActive());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /**
   * 胶囊决策矩阵单元测试：验证 ALLOW、DEFER_NEXT_BUCKET(delayMs)、CLOSE_RATE_LIMIT 与边界保护。
   */
  private static void testGuardDecisionUnitMatrix() {
    Decision normal =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecision(
            false, 15, 200, 15, 40, TimeUnit.MILLISECONDS.toNanos(95));
    assertEquals(Action.ALLOW, normal.action(), "正常突发帧应放行");
    assertEquals(0L, normal.delayMs(), "ALLOW 不应附带延迟");

    Decision defer41 =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecision(
            false, 40, 200, 40, 40, TimeUnit.MILLISECONDS.toNanos(98));
    assertEquals(Action.DEFER_NEXT_BUCKET, defer41.action(), "已认证第 41 帧应平滑延迟至下一 100ms 桶");
    assertEquals(98L, defer41.delayMs(), "延迟毫秒应精确对齐下一 100ms 桶边界");

    Decision clampLow =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecision(false, 40, 200, 40, 40, 0L);
    assertEquals(Action.DEFER_NEXT_BUCKET, clampLow.action(), "0ns 边界仍应安全延迟");
    assertEquals(1L, clampLow.delayMs(), "延迟下界应夹紧至 1ms 防止忙等");

    Decision clampHigh =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecision(
            false, 40, 200, 40, 40, TimeUnit.MILLISECONDS.toNanos(250));
    assertEquals(100L, clampHigh.delayMs(), "延迟上界应夹紧至 100ms");

    Decision ppsFlood =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecision(
            false, 200, 200, 0, 40, TimeUnit.MILLISECONDS.toNanos(80));
    assertEquals(Action.CLOSE_RATE_LIMIT, ppsFlood.action(), "201 pps 洪泛必须硬断连");

    Decision unauthBurst =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecision(
            true, 16, 32, 16, 16, TimeUnit.MILLISECONDS.toNanos(90));
    assertEquals(Action.CLOSE_RATE_LIMIT, unauthBurst.action(), "未认证 100ms 突发超限必须硬断连");

    Decision bpsOverflow =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecisionWithBudget(
            false, 40, 200, 40, 40,
            InboundRateLimiter.DEFAULT_MAX_BPS + 1, InboundRateLimiter.DEFAULT_MAX_BPS,
            4096, InboundRateLimiter.DEFAULT_MAX_ACC_BYTES,
            TimeUnit.MILLISECONDS.toNanos(90));
    assertEquals(Action.CLOSE_RATE_LIMIT, bpsOverflow.action(), "超过 256 KB/s 预算必须硬断连");

    Decision accOverflow =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecisionWithBudget(
            false, 40, 200, 40, 40,
            4096, InboundRateLimiter.DEFAULT_MAX_BPS,
            InboundRateLimiter.DEFAULT_MAX_ACC_BYTES + 1, InboundRateLimiter.DEFAULT_MAX_ACC_BYTES,
            TimeUnit.MILLISECONDS.toNanos(90));
    assertEquals(Action.CLOSE_RATE_LIMIT, accOverflow.action(), "积压超过 DEFAULT_MAX_ACC_BYTES 必须硬断连");

    Decision invalidArgs =
        L094_BlackoutSubWindowPacingGuard.evaluateBurstDecision(false, -1, 200, 0, 40, 1000L);
    assertEquals(Action.CLOSE_RATE_LIMIT, invalidArgs.action(), "非法负参数必须 fail-closed");
    System.out.println("guard_decision_unit_matrix=PASS");
  }

  /**
   * 胶囊实弹演练：模拟 5 秒弱网黑洞恢复一次性到达 70 帧 S-box 加密突发。
   * 首 100ms 桶排空 40 帧（16+16+8）并暂停 autoRead，下一 100ms 桶平滑排空剩余 30 帧（16+14），
   * 全程 0 误踢、S-box 密流 0 错位且恢复 autoRead。
   */
  private static void testGuarded70FrameBlackoutRecoveryZeroKickAndZeroDesync() {
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(20));
    var expected = new ArrayList<ExpectedFrame>();
    var handler = new PacedGameHandler(Stage.GAME, false, KEY_SEED, now::get);
    var channel = new EmbeddedChannel(handler);
    try {
      ByteBuf burst = buildEncryptedBurst(BLACKOUT_BURST_FRAMES, KEY_SEED, expected);
      channel.writeInbound(burst);
      assertEquals(16, handler.dispatchedCount(), "首轮读应先派发 16 帧");
      assertTrue(!handler.closed() && channel.isActive(), "首轮后连接应保持存活");

      advanceMillis(now, channel, 1);
      assertEquals(32, handler.dispatchedCount(), "+1ms 延迟泵后应累计派发 32 帧");

      advanceMillis(now, channel, 1);
      assertEquals(40, handler.dispatchedCount(), "+2ms 触达 40 帧子窗口上限后应暂停排空");
      assertTrue(!handler.closed() && channel.isActive(), "第 41 帧触发子窗口平滑排空时不得误踢");
      assertEquals(Action.DEFER_NEXT_BUCKET, handler.guard().lastDecision().action(), "第 41 帧应决策延迟至下一桶");
      assertTrue(!channel.config().isAutoRead(), "延迟排空期间必须关闭 autoRead 防止缓冲无限积压");
      assertEquals(1, handler.guard().deferCount(), "应排程 1 次跨桶平滑续读");

      advanceMillis(now, channel, 98);
      assertEquals(56, handler.dispatchedCount(), "进入下一 100ms 桶后应继续派发 16 帧至 56 帧");
      assertTrue(!handler.closed() && channel.isActive(), "跨桶续读期间连接保持存活");

      advanceMillis(now, channel, 1);
      assertEquals(BLACKOUT_BURST_FRAMES, handler.dispatchedCount(), "70 帧黑洞突发应全部平滑排空");
      assertTrue(!handler.closed() && channel.isActive(), "70 帧排空后 closed 必须为 false");
      assertTrue(channel.config().isAutoRead(), "积压排空后必须恢复 autoRead");
      assertEquals(0, burst.refCnt(), "胶囊路径 ByteBuf 应完全释放");
      verifyDecryptedFrames(expected, handler.receivedFrames());
      System.out.printf(
          "guarded_70frames_blackout=PASS framesDispatched=%d closed=%s defers=%d sboxDesync=0%n",
          handler.dispatchedCount(), handler.closed(), handler.guard().deferCount());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /**
   * 201 pps 恶意洪泛：即使跨 100ms 桶分段发送，1s 内第 201 帧仍必须触发 CLOSE_RATE_LIMIT 硬断连。
   */
  private static void testGuarded201PpsFloodTriggersCloseRateLimit() {
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(40));
    var handler = new PacedGameHandler(Stage.GAME, false, KEY_SEED, now::get);
    var channel = new EmbeddedChannel(handler);
    try {
      var cipher = SboxCryptor.forServerDownlink(KEY_SEED);
      for (int bucket = 0; bucket < 5; bucket++) {
        ByteBuf batch = encodeFrames(40, bucket * 40, cipher);
        channel.writeInbound(batch);
        advanceMillis(now, channel, 1);
        advanceMillis(now, channel, 1);
        assertEquals((bucket + 1) * 40, handler.dispatchedCount(), "前 200 帧合法额度内应放行");
        assertTrue(!handler.closed() && channel.isActive(), "前 200 帧不应提前断连");
        if (bucket < 4) {
          advanceMillis(now, channel, 98);
        }
      }
      advanceMillis(now, channel, 98);
      ByteBuf frame201 = encodeFrames(1, 200, cipher);
      channel.writeInbound(frame201);
      assertEquals(200, handler.dispatchedCount(), "第 201 帧不得被派发");
      assertTrue(handler.closed() && !channel.isActive(), "201 pps 洪泛必须触发硬断连");
      assertEquals(
          Action.CLOSE_RATE_LIMIT,
          handler.guard().lastDecision().action(),
          "201 pps 洪泛决策必须为 CLOSE_RATE_LIMIT");
      System.out.printf(
          "guarded_201pps_flood=PASS framesDispatched=%d closed=%s decision=%s%n",
          handler.dispatchedCount(), handler.closed(), handler.guard().lastDecision().action());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /**
   * 未认证阶段回归：单次读超过 8 帧硬上限立即断连；分批到达但超出 100ms 桶上限同样硬断连。
   */
  private static void testGuardedUnauthLimitsTriggerHardClose() {
    var now1 = new AtomicLong(TimeUnit.SECONDS.toNanos(60));
    var h1 = new PacedGameHandler(Stage.GATEWAY, true, KEY_SEED, now1::get);
    var ch1 = new EmbeddedChannel(h1);
    try {
      ch1.writeInbound(buildEncryptedBurst(9, KEY_SEED, new ArrayList<>()));
      assertEquals(8, h1.dispatchedCount(), "未认证单次读应严格截断在 8 帧");
      assertTrue(h1.closed() && !ch1.isActive(), "未认证第 9 帧必须立即硬断连");
    } finally {
      ch1.finishAndReleaseAll();
    }

    var now2 = new AtomicLong(TimeUnit.SECONDS.toNanos(70));
    var h2 = new PacedGameHandler(Stage.GATEWAY, true, KEY_SEED, now2::get);
    var ch2 = new EmbeddedChannel(h2);
    try {
      var cipher = SboxCryptor.forServerDownlink(KEY_SEED);
      ch2.writeInbound(encodeFrames(8, 0, cipher));
      ch2.writeInbound(encodeFrames(8, 8, cipher));
      assertEquals(16, h2.dispatchedCount(), "未认证 100ms 桶内前 16 帧放行");
      assertTrue(!h2.closed() && ch2.isActive(), "未认证未超 16 帧前不应断连");

      ch2.writeInbound(encodeFrames(1, 16, cipher));
      assertEquals(16, h2.dispatchedCount(), "未认证第 17 帧不得放行");
      assertTrue(h2.closed() && !ch2.isActive(), "未认证 100ms 突发超限必须硬断连");
      assertEquals(
          Action.CLOSE_RATE_LIMIT,
          h2.guard().lastDecision().action(),
          "未认证 100ms 超限必须返回 CLOSE_RATE_LIMIT");
      System.out.println("guarded_unauth_hard_close=PASS");
    } finally {
      ch2.finishAndReleaseAll();
    }
  }

  private static void advanceMillis(AtomicLong now, EmbeddedChannel channel, long millis) {
    now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    channel.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
  }

  private static ByteBuf buildEncryptedBurst(int count, int keySeed, List<ExpectedFrame> expected) {
    var cipher = SboxCryptor.forServerDownlink(keySeed);
    ByteBuf out = Unpooled.buffer(count * 40);
    for (int i = 0; i < count; i++) {
      int opcode = BASE_OPCODE + (i % 16);
      byte[] payload = makePayload(i);
      byte[] wire = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, opcode, payload);
      expected.add(new ExpectedFrame(opcode, payload.clone()));
      cipher.encodeInPlace(wire, 4, wire.length - 4);
      out.writeBytes(wire);
    }
    return out;
  }

  private static ByteBuf encodeFrames(int count, int seqStart, SboxCryptor cipher) {
    ByteBuf out = Unpooled.buffer(count * 40);
    for (int i = 0; i < count; i++) {
      int seq = seqStart + i;
      byte[] wire = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, BASE_OPCODE, makePayload(seq));
      cipher.encodeInPlace(wire, 4, wire.length - 4);
      out.writeBytes(wire);
    }
    return out;
  }

  private static byte[] makePayload(int seq) {
    byte[] payload = new byte[32];
    for (int j = 0; j < payload.length; j++) {
      payload[j] = (byte) ((seq * 31 + j * 17 + 7) & 0xFF);
    }
    return payload;
  }

  private static void verifyDecryptedFrames(
      List<ExpectedFrame> expected, List<ExpectedFrame> actual) {
    assertEquals(expected.size(), actual.size(), "解密帧总数不匹配");
    for (int i = 0; i < expected.size(); i++) {
      assertEquals(expected.get(i).opcode(), actual.get(i).opcode(), "第 " + i + " 帧 opcode 错位");
      assertTrue(
          Arrays.equals(expected.get(i).payload(), actual.get(i).payload()),
          "第 " + i + " 帧 S-box 明文错位");
    }
  }

  private static void assertTrue(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    checks++;
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError("FAIL: " + message + " expected=" + expected + " actual=" + actual);
    }
  }

  private record ExpectedFrame(int opcode, byte[] payload) {}

  /**
   * 模拟接线 L094_BlackoutSubWindowPacingGuard 后的 ConnectionHandler 最小读泵状态机。
   */
  private static final class PacedGameHandler extends ChannelInboundHandlerAdapter {
    private final boolean unauth;
    private final LongSupplier clock;
    private final InboundRateLimiter limiter;
    private final L094_BlackoutSubWindowPacingGuard guard = new L094_BlackoutSubWindowPacingGuard();
    private final FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    private final SboxCryptor decryptor;
    private final List<ExpectedFrame> received = new ArrayList<>();
    private byte[] acc = new byte[4096];
    private int accPos;
    private int accLen;
    private long bucketStartNanos;
    private boolean bucketInitialized;
    private boolean pumpScheduled;
    private boolean closed;
    private ChannelHandlerContext ctx;

    PacedGameHandler(Stage stage, boolean unauth, int keySeed, LongSupplier clock) {
      this.unauth = unauth;
      this.clock = clock;
      this.limiter = new InboundRateLimiter(stage);
      this.decryptor = SboxCryptor.forClientUplink(keySeed);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
      this.ctx = ctx;
      this.limiter.reset();
      this.guard.reset();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
      try {
        ByteBuf buf = (ByteBuf) msg;
        int readable = buf.readableBytes();
        long now = this.clock.getAsLong();
        syncBucketAnchor(now);
        if (!this.limiter.tryConsumeBytes(now, readable)
            || (this.accLen - this.accPos) + readable > this.limiter.maxAccBytes()) {
          closeNow();
          return;
        }
        appendBytes(buf, readable);
        pump();
      } finally {
        ReferenceCountUtil.release(msg);
      }
    }

    private void pump() {
      int dispatchedInPump = 0;
      while (this.accLen - this.accPos >= 6 && !this.closed && this.ctx.channel().isActive()) {
        FrameCodec.Verdict verdict = FrameCodec.validate(this.acc, this.accPos, this.accLen - this.accPos);
        if (verdict.reject() == FrameCodec.Reject.NEED_MORE
            || verdict.reject() == FrameCodec.Reject.INCOMPLETE) {
          compact();
          return;
        }
        if (verdict.fatal() || !allowDispatch(dispatchedInPump, this.clock.getAsLong())) {
          return;
        }
        int frameLen = verdict.header().totalLength();
        byte[] frame = Arrays.copyOfRange(this.acc, this.accPos, this.accPos + frameLen);
        this.accPos += frameLen;
        if (this.accPos >= this.accLen) {
          this.accPos = 0;
          this.accLen = 0;
        }
        this.decryptor.decodeInPlace(frame, 4, frameLen - 4);
        Packet pkt = this.codec.tryDecode(frame, frameLen).frame();
        this.received.add(new ExpectedFrame(pkt.opcode(), pkt.body()));
        dispatchedInPump++;
      }
      if (!this.closed && this.accPos == this.accLen) {
        this.guard.restoreAutoReadIfPaused(this.ctx.channel());
      }
    }

    private boolean allowDispatch(int dispatchedInPump, long now) {
      syncBucketAnchor(now);
      int perRead =
          this.unauth
              ? Math.min(this.limiter.maxFramesPerRead(), InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH)
              : this.limiter.maxFramesPerRead();
      if (dispatchedInPump >= perRead) {
        if (this.unauth) {
          closeNow();
        } else {
          compact();
          scheduleDeferredPump();
        }
        return false;
      }
      if (!this.limiter.tryConsumeFrame(now)) {
        long nanosLeft = L094_BlackoutSubWindowPacingGuard.nanosUntilNextBucket(now, this.bucketStartNanos);
        this.guard.handleSubWindowLimit(
            this.ctx.channel(), this.limiter, this.unauth, this.accLen - this.accPos,
            nanosLeft, this::pump, this::closeNow);
        return false;
      }
      return true;
    }

    private void syncBucketAnchor(long now) {
      if (!this.bucketInitialized || now < this.bucketStartNanos) {
        this.bucketStartNanos = now;
        this.bucketInitialized = true;
        return;
      }
      long steps = (now - this.bucketStartNanos) / L094_BlackoutSubWindowPacingGuard.BUCKET_NANOS;
      if (steps > 0L) {
        this.bucketStartNanos += steps * L094_BlackoutSubWindowPacingGuard.BUCKET_NANOS;
      }
    }

    private void scheduleDeferredPump() {
      if (this.pumpScheduled || this.closed) {
        return;
      }
      this.pumpScheduled = true;
      this.ctx.channel().eventLoop().schedule(() -> {
        this.pumpScheduled = false;
        if (!this.closed && this.ctx.channel().isActive()) {
          pump();
        }
      }, 1L, TimeUnit.MILLISECONDS);
    }

    private void appendBytes(ByteBuf buf, int readable) {
      compact();
      if (this.accLen + readable > this.acc.length) {
        this.acc = Arrays.copyOf(this.acc, Math.max(this.acc.length * 2, this.accLen + readable));
      }
      buf.readBytes(this.acc, this.accLen, readable);
      this.accLen += readable;
    }

    private void compact() {
      if (this.accPos <= 0) {
        return;
      }
      int rem = this.accLen - this.accPos;
      if (rem > 0) {
        System.arraycopy(this.acc, this.accPos, this.acc, 0, rem);
      }
      this.accPos = 0;
      this.accLen = rem;
    }

    private void closeNow() {
      this.closed = true;
      this.guard.markClosed();
      this.accPos = 0;
      this.accLen = 0;
      this.ctx.close();
    }

    int dispatchedCount() { return this.received.size(); }
    boolean closed() { return this.closed; }
    L094_BlackoutSubWindowPacingGuard guard() { return this.guard; }
    List<ExpectedFrame> receivedFrames() { return this.received; }
  }
}
