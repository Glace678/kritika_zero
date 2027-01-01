// 【模块职责】验证 SboxCryptor 的 ReplayWindow 所有权隔离、stateLock 并发可见性与 decodeFrameChecked TOCTOU 防护。
// 【上游入口与下游输出】独立纯内存回归测试入口，直接校验 SboxCryptor 与 ReplayWindow 契约，无外部资产或网络副作用。
// 【线程模型与不变量】多线程并发修改输入缓冲与并发读写计数器/窗口快照；会话间防重放状态严格隔离且指纹与实际解密字节一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类 main 方法验证全部断言。
package org.jfzr.crypto;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

public final class SboxCryptorReplayWindowIsolationRegression {
  private static final int DEFAULT_SEED = 0xF8F2F2F8;
  private static final int REPLAY_DELTA = 185;

  private SboxCryptorReplayWindowIsolationRegression() {}

  public static void main(String[] args) throws Exception {
    verifyMultiSessionWindowIsolation();
    verifyNullWindowLazyInitialization();
    verifyGetterDefensiveCopyIsolation();
    verifyOffsetSliceReplayProtection();
    verifyDecodeFrameCheckedToctouConsistency();
    verifyConcurrentStateVisibility();
    System.out.println("PASS: SboxCryptorReplayWindowIsolationRegression");
  }

  private static void verifyMultiSessionWindowIsolation() {
    byte[] sensitivePlain = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
    byte[] fillerPlain = new byte[REPLAY_DELTA - sensitivePlain.length];
    new Random(101L).nextBytes(fillerPlain);

    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    byte[] firstCipher = clientEnc.encode(sensitivePlain, 0, sensitivePlain.length);
    byte[] fillerCipher = clientEnc.encode(fillerPlain, 0, fillerPlain.length);

    ReplayWindow sharedTemplate = new ReplayWindow(16, 4);
    sharedTemplate.checkAndRecord(SboxCryptor.rowOf(DEFAULT_SEED), firstCipher, 0, firstCipher.length);
    require(sharedTemplate.size() == 1, "模板窗口预写入失败");

    SboxCryptor sessionA = SboxCryptor.forClientUplink(DEFAULT_SEED, sharedTemplate);
    SboxCryptor sessionB = SboxCryptor.forClientUplink(DEFAULT_SEED, sharedTemplate);

    require(sessionA.replayWindow().capacity() == 16, "会话 A 应保留自定义容量");
    require(sessionA.replayWindow().minTrackedBytes() == 4, "会话 A 应保留自定义最小跟踪长度");
    require(sessionA.replayWindow().size() == 0, "会话 A 不应继承外部模板的历史记录");
    require(sessionB.replayWindow().size() == 0, "会话 B 不应继承外部模板的历史记录");

    require(Arrays.equals(sensitivePlain, sessionA.decodeFrameChecked(firstCipher, 0, firstCipher.length)),
        "会话 A 首帧解密应成功");
    require(Arrays.equals(fillerPlain, sessionA.decodeFrameChecked(fillerCipher, 0, fillerCipher.length)),
        "会话 A 填充帧解密应成功");
    require(sessionA.replayWindow().size() == 2, "会话 A 窗口应记录 2 帧");
    require(sessionB.replayWindow().size() == 0, "会话 A 推进不得污染会话 B 的窗口");

    // 外部重置或污染模板对象不得影响运行中的会话 A
    sharedTemplate.reset();
    expectReplayDetected(
        () -> sessionA.decodeFrameChecked(firstCipher, 0, firstCipher.length),
        "外部重置模板窗口不得清空会话 A 的防重放历史");
    require(sessionA.replayWindow().rejectedCount() == 1L, "会话 A 应记录 1 次重放拒绝");

    // 会话 B 仍可正常解密相同首帧，不受会话 A 的历史或拒绝影响
    require(Arrays.equals(sensitivePlain, sessionB.decodeFrameChecked(firstCipher, 0, firstCipher.length)),
        "会话 B 首帧解密不应受会话 A 干扰");
    require(sessionB.replayWindow().rejectedCount() == 0L, "会话 B 拒绝计数应为 0");
  }

  private static void verifyNullWindowLazyInitialization() {
    SboxCryptor uplink = SboxCryptor.forClientUplink(DEFAULT_SEED, null);
    require(uplink.replayWindow() == null, "传入 null 时未触发校验前 replayWindow 应为 null");

    byte[] cipher = SboxCryptor.forServerDownlink(DEFAULT_SEED).encode(new byte[] {1, 2, 3, 4, 5, 6}, 0, 6);
    uplink.decodeFrameChecked(cipher, 0, cipher.length);
    ReplayWindow snapshot = uplink.replayWindow();
    require(snapshot != null, "首次 decodeFrameChecked 后应延迟初始化 replayWindow");
    require(snapshot.capacity() == ReplayWindow.DEFAULT_CAPACITY, "延迟初始化应使用默认容量");
    require(snapshot.size() == 1, "延迟初始化后应记录当前帧");
  }

  private static void verifyGetterDefensiveCopyIsolation() {
    byte[] sensitivePlain = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28};
    byte[] fillerPlain = new byte[REPLAY_DELTA - sensitivePlain.length];
    new Random(202L).nextBytes(fillerPlain);

    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    byte[] firstCipher = clientEnc.encode(sensitivePlain, 0, sensitivePlain.length);
    byte[] fillerCipher = clientEnc.encode(fillerPlain, 0, fillerPlain.length);

    SboxCryptor session = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    session.decodeFrameChecked(firstCipher, 0, firstCipher.length);
    session.decodeFrameChecked(fillerCipher, 0, fillerCipher.length);

    ReplayWindow leaked = session.replayWindow();
    ReplayWindow secondSnapshot = session.replayWindow();
    require(leaked != null && secondSnapshot != null, "replayWindow 快照不应为 null");
    require(leaked != secondSnapshot, "每次调用 replayWindow() 必须返回独立副本");
    require(leaked.size() == 2, "快照应反映当前已记录帧数");

    leaked.reset();
    require(leaked.size() == 0, "外部副本 reset 仅作用于副本自身");
    require(session.replayWindow().size() == 2, "外部 reset 不得清空会话内部防重放历史");

    expectReplayDetected(
        () -> session.decodeFrameChecked(firstCipher, 0, firstCipher.length),
        "外部调用 replayWindow().reset() 后重放帧仍必须被拒绝");
    require(session.replayWindow().rejectedCount() == 1L, "只读观测 rejectedCount 应准确递增");
  }

  private static void verifyOffsetSliceReplayProtection() {
    byte[] sensitivePlain = {0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38};
    byte[] fillerPlain = new byte[REPLAY_DELTA - sensitivePlain.length];
    new Random(303L).nextBytes(fillerPlain);

    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(DEFAULT_SEED);
    byte[] firstCipher = clientEnc.encode(sensitivePlain, 0, sensitivePlain.length);
    byte[] fillerCipher = clientEnc.encode(fillerPlain, 0, fillerPlain.length);

    byte[] framedFirst = new byte[4 + firstCipher.length + 4];
    System.arraycopy(firstCipher, 0, framedFirst, 4, firstCipher.length);

    SboxCryptor session = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    byte[] decoded = session.decodeFrameChecked(framedFirst, 4, firstCipher.length);
    require(Arrays.equals(sensitivePlain, decoded), "带偏移切片解密结果不匹配");
    session.decodeFrameChecked(fillerCipher, 0, fillerCipher.length);

    expectReplayDetected(
        () -> session.decodeFrameChecked(framedFirst, 4, firstCipher.length),
        "带偏移切片在 +185 字节处重放必须被拒绝");
  }

  private static void verifyDecodeFrameCheckedToctouConsistency() throws Exception {
    int offset = 4;
    int length = 64;
    byte[] sharedPayload = new byte[offset + length + 4];
    new Random(404L).nextBytes(sharedPayload);

    AtomicBoolean stop = new AtomicBoolean(false);
    CountDownLatch mutatorRunning = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    Future<?> mutator = pool.submit(() -> runPayloadMutator(sharedPayload, offset, length, stop, mutatorRunning));

    try {
      mutatorRunning.await();
      for (int i = 0; i < 4000; i++) {
        int seed = DEFAULT_SEED + i * 17;
        SboxCryptor dec = SboxCryptor.forClientUplinkWithReplayWindow(seed);
        int startRow = SboxCryptor.rowOf(seed);
        byte[] decodedPlain = dec.decodeFrameChecked(sharedPayload, offset, length);
        byte[] actualCipher = SboxCryptor.forServerDownlink(seed).encode(decodedPlain, 0, length);
        ReplayWindow snapshot = dec.replayWindow();
        require(
            snapshot.contains(startRow, actualCipher, 0, length),
            "并发修改输入缓冲时，重放窗口指纹必须与实际解密字节完全一致 (iteration=" + i + ")");
      }
    } finally {
      stop.set(true);
      mutator.get();
      pool.shutdownNow();
    }
  }

  private static void runPayloadMutator(
      byte[] sharedPayload, int offset, int length, AtomicBoolean stop, CountDownLatch running) {
    running.countDown();
    int step = 0;
    while (!stop.get()) {
      int idx = offset + (step % length);
      sharedPayload[idx] = (byte) (sharedPayload[idx] ^ 0x5A);
      step++;
    }
  }

  private static void verifyConcurrentStateVisibility() throws Exception {
    int writers = 4;
    int readers = 2;
    int framesPerWriter = 400;
    int frameLen = 16;
    SboxCryptor shared = SboxCryptor.forClientUplinkWithReplayWindow(DEFAULT_SEED);
    AtomicBoolean writersDone = new AtomicBoolean(false);
    CountDownLatch ready = new CountDownLatch(writers + readers);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(writers + readers);
    Future<?>[] futures = new Future<?>[writers + readers];

    try {
      for (int w = 0; w < writers; w++) {
        final int writerId = w;
        futures[w] = pool.submit(() -> runFrameWriter(shared, writerId, framesPerWriter, frameLen, ready, start));
      }
      for (int r = 0; r < readers; r++) {
        futures[writers + r] = pool.submit(() -> runStateReader(shared, frameLen, writersDone, ready, start));
      }
      ready.await();
      start.countDown();
      for (int w = 0; w < writers; w++) {
        futures[w].get();
      }
      writersDone.set(true);
      for (int r = 0; r < readers; r++) {
        futures[writers + r].get();
      }
    } finally {
      pool.shutdownNow();
    }

    long expectedFrames = (long) writers * framesPerWriter;
    int expectedCounter = DEFAULT_SEED + writers * framesPerWriter * frameLen;
    require(shared.frameCount() == expectedFrames, "并发 frameCount 不匹配: " + shared.frameCount());
    require(shared.counter() == expectedCounter, "并发 counter 不匹配: " + shared.counter());
    require(shared.replayWindow().size() == ReplayWindow.DEFAULT_CAPACITY, "并发写入后窗口应填满至默认容量");
  }

  private static void runFrameWriter(
      SboxCryptor shared,
      int writerId,
      int framesPerWriter,
      int frameLen,
      CountDownLatch ready,
      CountDownLatch start) {
    ready.countDown();
    awaitLatch(start);
    byte[] frame = new byte[frameLen];
    for (int i = 0; i < framesPerWriter; i++) {
      frame[0] = (byte) writerId;
      frame[1] = (byte) (i & 0xFF);
      frame[2] = (byte) ((i >>> 8) & 0xFF);
      frame[3] = (byte) (i ^ writerId);
      shared.decodeFrameChecked(frame, 0, frameLen);
    }
  }

  private static void runStateReader(
      SboxCryptor shared,
      int frameLen,
      AtomicBoolean writersDone,
      CountDownLatch ready,
      CountDownLatch start) {
    ready.countDown();
    awaitLatch(start);
    long prevFrames = 0L;
    while (!writersDone.get()) {
      long frames = shared.frameCount();
      int counter = shared.counter();
      ReplayWindow snapshot = shared.replayWindow();
      require(frames >= prevFrames, "frameCount 必须单调非递减");
      require(snapshot != null && snapshot.size() <= snapshot.capacity(), "窗口快照容量不变量被破坏");
      require(((counter - DEFAULT_SEED) % frameLen) == 0, "counter 应按帧长整步推进");
      prevFrames = frames;
    }
  }

  private static void expectReplayDetected(Runnable action, String message) {
    try {
      action.run();
    } catch (ReplayDetectedException expected) {
      return;
    }
    throw new AssertionError("期望抛出 ReplayDetectedException: " + message);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("并发测试等待被中断", interrupted);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
