package org.jfzr.expansion.l025;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.ChaosTower;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard.ChangeType;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard.EmitResult;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard.SyncContext;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard.SyncKey;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * 校验 L025SyncChaosTowerGuard 的强类型枚举、按局状态机、发包后落锁与有界 LRU 行为。
 */
public final class L025SyncChaosTowerGuardTest {
  public static void main(String[] args) throws Exception {
    testInvalidChangeTypeAndFloorRejected();
    testDisconnectDoesNotLockAndReconnectSucceeds();
    testLoadingGateAndSinkFailureRollback();
    testFloorMonotonicityAndEnterClearStateMachine();
    testConcurrentSameKeyEmitsOnce();
    testLongRunInvariantAndBoundedLru();
    System.out.println("L025_SYNC_CHAOS_TOWER_GUARD_TEST OK");
  }

  private static void testInvalidChangeTypeAndFloorRejected() {
    int[] invalidCodes = {-1, -99, 3, Integer.MIN_VALUE, Integer.MAX_VALUE};
    L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();
    for (int code : invalidCodes) {
      expectIllegalArgument(() -> ChangeType.fromCode(code), "fromCode 必须拒绝非法 changeType=" + code);
      expectIllegalArgument(
          () -> new SyncKey("run-invalid", 1, code), "SyncKey 必须拒绝非法 changeType=" + code);
      expectIllegalArgument(
          () -> ctx("run-invalid", code, 1, 100L), "SyncContext 必须拒绝非法 changeType=" + code);
      expectIllegalArgument(
          () -> guard.hasEmitted("run-invalid", 1, code), "hasEmitted 必须拒绝非法 changeType=" + code);
    }
    expectIllegalArgument(() -> new SyncKey("run-invalid", 0, ChangeType.SYNC_ENTER), "floor=0 必须拒绝");
    expectIllegalArgument(() -> ctx("run-invalid", ChangeType.SYNC_ENTER, 0, 100L), "SyncContext floor=0 必须拒绝");
    expectIllegalArgument(() -> ctx("run-invalid", ChangeType.SYNC_ENTER, -5, 100L), "SyncContext 负楼层必须拒绝");
  }

  private static void testDisconnectDoesNotLockAndReconnectSucceeds() {
    L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();
    EmbeddedChannel inactiveCh = new EmbeddedChannel();
    inactiveCh.close();
    EmbeddedChannel activeCh = new EmbeddedChannel();
    try {
      Session nullChSession = new Session("s-null", null, Stage.GAME);
      Session disconnected = new Session("s-disc", inactiveCh, Stage.GAME);
      Session reconnected = new Session("s-reconn", activeCh, Stage.GAME);

      SyncContext enter20 = ctx("run-disc", ChangeType.SYNC_ENTER, 20, 100L);
      SyncContext clear20 = ctx("run-disc", ChangeType.SYNC_CLEAR, 20, 150L);

      EmitResult nullRes = guard.emitIfAllowed(nullChSession, enter20);
      check(!nullRes.emitted() && "CHANNEL_INACTIVE".equals(nullRes.status()),
          "null 通道必须返回 CHANNEL_INACTIVE");
      check(!guard.hasEmitted("run-disc", 20, ChangeType.SYNC_ENTER), "null 通道不得落锁");

      EmitResult discEnter = guard.emitIfAllowed(disconnected, enter20);
      check(!discEnter.emitted() && "CHANNEL_INACTIVE".equals(discEnter.status()),
          "失活通道发 SYNC_ENTER 必须返回 CHANNEL_INACTIVE");
      check(!guard.hasEmitted("run-disc", 20, ChangeType.SYNC_ENTER), "失活通道发 SYNC_ENTER 不得落锁");

      // 重连后先发 SYNC_ENTER 成功
      EmitResult reconnEnter = guard.emitIfAllowed(reconnected, enter20);
      check(reconnEnter.emitted() && "EMITTED".equals(reconnEnter.status()),
          "重连后 SYNC_ENTER 必须成功发出");

      // 清场瞬间再次断线：失活通道发 SYNC_CLEAR 不得落锁
      EmitResult discClear = guard.emitIfAllowed(disconnected, clear20);
      check(!discClear.emitted() && "CHANNEL_INACTIVE".equals(discClear.status()),
          "断线发 SYNC_CLEAR 必须返回 CHANNEL_INACTIVE");
      check(!guard.hasEmitted("run-disc", 20, ChangeType.SYNC_CLEAR), "断线发 SYNC_CLEAR 不得落锁");

      // 重连后补发 SYNC_CLEAR 必须成功且仅发 1 帧，再重发去重
      EmitResult reconnClear = guard.emitIfAllowed(reconnected, clear20);
      check(reconnClear.emitted() && "EMITTED".equals(reconnClear.status()),
          "重连补发 SYNC_CLEAR 必须成功发出");
      check(guard.hasEmitted("run-disc", 20, ChangeType.SYNC_CLEAR), "成功后必须落锁");

      EmitResult dupClear = guard.emitIfAllowed(reconnected, clear20);
      check(!dupClear.emitted() && "DUPLICATE_SUPPRESSED".equals(dupClear.status()),
          "补发成功后再次重复必须返回 DUPLICATE_SUPPRESSED");

      List<byte[]> frames = drainSyncBodies(activeCh);
      check(frames.size() == 2, "活跃通道应收到 1 帧 ENTER 与 1 帧 CLEAR，实际=" + frames.size());
      NativeWireCodec.Decoded decodedClear =
          NativeStructuredCodec.decode(ChaosTower.OP_SYNC_CHAOS_TOWER, frames.get(1));
      check(((Number) decodedClear.values().get("ChangeType")).longValue() == ChaosTower.SYNC_CLEAR,
          "第 2 帧必须为 SYNC_CLEAR");
    } finally {
      inactiveCh.finishAndReleaseAll();
      activeCh.finishAndReleaseAll();
    }
  }

  private static void testLoadingGateAndSinkFailureRollback() {
    L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();
    // 1. LoadingGate 拦截回滚并允许重试
    EmbeddedChannel ch = new EmbeddedChannel();
    boolean addedGateOp = LoadingGate.GATED_OPS.add(ChaosTower.OP_SYNC_CHAOS_TOWER);
    try {
      Session session = new Session("s-gate", ch, Stage.GAME);
      session.gate().open("l025-test-loading");
      SyncContext enter1 = ctx("run-gate", ChangeType.SYNC_ENTER, 1, 10L);

      EmitResult intercepted = guard.emitIfAllowed(session, enter1);
      check(!intercepted.emitted() && "GATE_INTERCEPTED".equals(intercepted.status()),
          "LoadingGate 拦截时必须返回 GATE_INTERCEPTED，实际=" + intercepted.status());
      check(!guard.hasEmitted("run-gate", 1, ChangeType.SYNC_ENTER),
          "LoadingGate 拦截后不得落锁");

      session.gate().discard("l025-test-done");
      EmitResult retryAfterGate = guard.emitIfAllowed(session, enter1);
      check(retryAfterGate.emitted() && "EMITTED".equals(retryAfterGate.status()),
          "LoadingGate 关闭后重试必须成功发出");
      check(drainSyncBodies(ch).size() == 1, "重试成功后应写出严格 1 帧");
    } finally {
      if (addedGateOp) {
        LoadingGate.GATED_OPS.remove(ChaosTower.OP_SYNC_CHAOS_TOWER);
      }
      ch.finishAndReleaseAll();
    }

    // 2. Consumer sink 抛出运行时异常释放 inFlight 允许重试
    SyncContext sinkEnter = ctx("run-sink", ChangeType.SYNC_ENTER, 1, 10L);
    boolean threw = false;
    try {
      guard.emitIfAllowed(
          sinkEnter,
          (Packet p) -> {
            throw new IllegalStateException("simulated sink failure");
          });
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "自定义 Consumer sink 抛出的异常应向上传播");
    check(!guard.hasEmitted("run-sink", 1, ChangeType.SYNC_ENTER), "sink 抛错后不得落锁");

    // 3. Predicate sink 返回 false 释放 inFlight 并返回 DELIVERY_FAILED
    EmitResult predFail = guard.emitIfDelivered(sinkEnter, (Packet p) -> false);
    check(!predFail.emitted() && "DELIVERY_FAILED".equals(predFail.status()),
        "Predicate sink 返回 false 时必须返回 DELIVERY_FAILED");
    check(!guard.hasEmitted("run-sink", 1, ChangeType.SYNC_ENTER), "Predicate 返回 false 后不得落锁");

    // 4. 随后重试成功发出
    AtomicInteger received = new AtomicInteger();
    EmitResult retryOk = guard.emitIfAllowed(sinkEnter, (Packet p) -> received.incrementAndGet());
    check(retryOk.emitted() && "EMITTED".equals(retryOk.status()), "异常回滚后重试必须成功");
    check(received.get() == 1 && guard.hasEmitted("run-sink", 1, ChangeType.SYNC_ENTER),
        "重试成功后应发出 1 帧并落锁");
  }

  private static void testFloorMonotonicityAndEnterClearStateMachine() {
    L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();
    List<Packet> sent = new ArrayList<>();

    // 未进第 1 层直接清场或领祝福必须拦截
    EmitResult clearNoEnter = guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_CLEAR, 1, 10L), sent::add);
    check(!clearNoEnter.emitted() && "OUT_OF_ORDER_REJECTED".equals(clearNoEnter.status()),
        "未发 SYNC_ENTER 直接发 SYNC_CLEAR 必须返回 OUT_OF_ORDER_REJECTED");
    EmitResult buffNoEnter = guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_BUFF, 1, 10L), sent::add);
    check(!buffNoEnter.emitted() && "OUT_OF_ORDER_REJECTED".equals(buffNoEnter.status()),
        "未发 SYNC_ENTER 直接发 SYNC_BUFF 必须返回 OUT_OF_ORDER_REJECTED");

    // 合法序列: F1 ENTER -> F1 CLEAR -> F1 CLEAR(dup) -> F2 ENTER -> F2 BUFF -> F2 CLEAR -> F2 CLEAR(dup)
    check(guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_ENTER, 1, 10L), sent::add).emitted(),
        "F1 ENTER 必须发出");
    check(guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_CLEAR, 1, 20L), sent::add).emitted(),
        "F1 CLEAR 必须发出");
    EmitResult f1DupClear = guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_CLEAR, 1, 21L), sent::add);
    check(!f1DupClear.emitted() && "DUPLICATE_SUPPRESSED".equals(f1DupClear.status()),
        "F1 重复 CLEAR 必须返回 DUPLICATE_SUPPRESSED");

    check(guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_ENTER, 2, 30L), sent::add).emitted(),
        "F2 ENTER 必须发出");
    check(guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_BUFF, 2, 35L), sent::add).emitted(),
        "F2 BUFF 必须发出");
    check(guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_CLEAR, 2, 40L), sent::add).emitted(),
        "F2 CLEAR 必须发出");
    EmitResult f2DupClear = guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_CLEAR, 2, 41L), sent::add);
    check(!f2DupClear.emitted() && "DUPLICATE_SUPPRESSED".equals(f2DupClear.status()),
        "F2 重复 CLEAR 必须返回 DUPLICATE_SUPPRESSED");
    EmitResult f2DupEnter = guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_ENTER, 2, 42L), sent::add);
    check(!f2DupEnter.emitted() && "DUPLICATE_SUPPRESSED".equals(f2DupEnter.status()),
        "F2 清场后重复 ENTER 必须返回 DUPLICATE_SUPPRESSED");

    // 推进到第 5 层后再发第 4 层事件必须拦截
    check(guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_ENTER, 5, 80L), sent::add).emitted(),
        "F5 ENTER 必须发出");
    EmitResult regressEnter = guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_ENTER, 4, 85L), sent::add);
    check(!regressEnter.emitted() && "OUT_OF_ORDER_REJECTED".equals(regressEnter.status()),
        "进入第 5 层后发第 4 层 ENTER 必须返回 OUT_OF_ORDER_REJECTED");
    EmitResult regressClear = guard.emitIfAllowed(ctx("run-sm", ChangeType.SYNC_CLEAR, 4, 86L), sent::add);
    check(!regressClear.emitted() && "OUT_OF_ORDER_REJECTED".equals(regressClear.status()),
        "进入第 5 层后发第 4 层 CLEAR 必须返回 OUT_OF_ORDER_REJECTED");
    check(sent.size() == 6, "合法事件总发包数应为 6，实际=" + sent.size());
  }

  private static void testConcurrentSameKeyEmitsOnce() throws Exception {
    L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();
    check(guard.emitIfAllowed(ctx("run-conc", ChangeType.SYNC_ENTER, 20, 100L), (Packet p) -> {}).emitted(),
        "并发前置 F20 ENTER 必须成功");

    int threads = 12;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger sinkCalls = new AtomicInteger();
    try {
      List<Future<EmitResult>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  return guard.emitIfAllowed(
                      ctx("run-conc", ChangeType.SYNC_CLEAR, 20, 200L),
                      (Packet p) -> {
                        try {
                          Thread.sleep(15L);
                        } catch (InterruptedException ie) {
                          Thread.currentThread().interrupt();
                        }
                        sinkCalls.incrementAndGet();
                      });
                }));
      }
      ready.await();
      start.countDown();

      int emittedCount = 0;
      int suppressedCount = 0;
      for (Future<EmitResult> f : futures) {
        EmitResult res = f.get();
        if (res.emitted()) {
          emittedCount++;
        } else if ("DUPLICATE_SUPPRESSED".equals(res.status())) {
          suppressedCount++;
        }
      }
      check(emittedCount == 1, "并发同键严格只能有 1 次 EMITTED，实际=" + emittedCount);
      check(suppressedCount == threads - 1, "其余并发线程必须全部 DUPLICATE_SUPPRESSED，实际=" + suppressedCount);
      check(sinkCalls.get() == 1, "并发同键底层发包严格只能执行 1 次，实际=" + sinkCalls.get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testLongRunInvariantAndBoundedLru() {
    L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard(4);
    long baseTs = 1_700_000_000_000L;

    // 模拟超 30 分钟（60 分钟）长局第 20 层 SYNC_CLEAR 不被时间窗口误淘汰
    SyncContext longEnter =
        new SyncContext("run-long", ChangeType.SYNC_ENTER, 202604, 2, 3, 20, 100L, 100, 4, baseTs, List.of());
    SyncContext longClear =
        new SyncContext("run-long", ChangeType.SYNC_CLEAR, 202604, 2, 3, 20, 200L, 0, 4, baseTs + 100_000L, List.of());
    SyncContext longClearLater =
        new SyncContext(
            "run-long", ChangeType.SYNC_CLEAR, 202604, 2, 3, 20, 3_800L, 0, 4, baseTs + 3_600_000L, List.of());

    check(guard.emitIfAllowed(longEnter, (Packet p) -> {}).emitted(), "长局 F20 ENTER 必须成功");
    check(guard.emitIfAllowed(longClear, (Packet p) -> {}).emitted(), "长局 F20 CLEAR 必须成功");
    EmitResult repeatAfterHour = guard.emitIfAllowed(longClearLater, (Packet p) -> {});
    check(!repeatAfterHour.emitted() && "DUPLICATE_SUPPRESSED".equals(repeatAfterHour.status()),
        "超过 30 分钟后重复触发第 20 层 SYNC_CLEAR 仍必须返回 DUPLICATE_SUPPRESSED");

    // 连续注入超过 MAX_TRACKED_RUNS(4) 的不同 runId，验证有界 LRU 回收最久未访问局
    for (int i = 1; i <= 10; i++) {
      String runId = "run-lru-" + i;
      check(guard.emitIfAllowed(ctx(runId, ChangeType.SYNC_ENTER, 1, 10L), (Packet p) -> {}).emitted(),
          runId + " ENTER 必须成功");
      check(guard.trackedRunCount() <= 4,
          "trackedRunCount 必须严格不超过上限 4，实际=" + guard.trackedRunCount());
    }
    check(guard.trackedRunCount() == 4, "注入 10 局后 trackedRunCount 应稳定为上限 4");
    check(!guard.hasEmitted("run-long", 20, ChangeType.SYNC_CLEAR), "最久未活跃局应被 LRU 整局淘汰");
    check(guard.hasEmitted("run-lru-10", 1, ChangeType.SYNC_ENTER), "最近活跃局应保留在 LRU 中");

    // clearRun 立即清空指定局
    guard.clearRun("run-lru-10");
    check(!guard.hasEmitted("run-lru-10", 1, ChangeType.SYNC_ENTER), "clearRun 后该局状态必须立即清空");
    check(guard.trackedRunCount() == 3, "clearRun 后 trackedRunCount 应减 1");
  }

  private static SyncContext ctx(String runId, ChangeType type, int floor, long playSeconds) {
    return new SyncContext(
        runId, type, 202604, 2, 3, floor, playSeconds, type == ChangeType.SYNC_CLEAR ? 0 : 100, 2, 0L, List.of());
  }

  private static SyncContext ctx(String runId, int rawType, int floor, long playSeconds) {
    return new SyncContext(
        runId, rawType, 202604, 2, 3, floor, playSeconds, rawType == ChaosTower.SYNC_CLEAR ? 0 : 100, 2, 0L, List.of());
  }

  private static List<byte[]> drainSyncBodies(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<byte[]> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          if (raw.length >= 6) {
            int opcode = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8);
            if (opcode == ChaosTower.OP_SYNC_CHAOS_TOWER) {
              byte[] body = new byte[raw.length - 6];
              System.arraycopy(raw, 6, body, 0, body.length);
              out.add(body);
            }
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
