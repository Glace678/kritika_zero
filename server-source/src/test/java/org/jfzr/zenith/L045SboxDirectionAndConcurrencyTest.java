// 【模块职责】验证 SboxCryptor 方向状态校验与实例级同步锁回归行为。
// 【上游入口与下游输出】直接调用 SboxCryptor 工厂与加解密入口；无网络和数据库副作用。
// 【线程模型与不变量】并发压测验证共享实例计数器无撕裂、独立实例间互不干扰。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用确定性合成载荷，修改后需全量通过本测试。
package org.jfzr.zenith;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.SboxCryptor;

public final class L045SboxDirectionAndConcurrencyTest {
  private static final int THREADS = 8;
  private static final int ITERATIONS_PER_THREAD = 500;
  private static final int CHUNK_BYTES = 64;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void expectIllegalState(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("期望抛出 IllegalStateException: " + message);
  }

  private static void expectOutOfBounds(Runnable action, String message) {
    try {
      action.run();
    } catch (IndexOutOfBoundsException expected) {
      return;
    }
    throw new AssertionError("期望抛出 IndexOutOfBoundsException: " + message);
  }

  private static byte[] sampleBytes(long seed, int length) {
    byte[] data = new byte[length];
    new Random(seed).nextBytes(data);
    return data;
  }

  private static byte[] referenceTransform(byte[] table, int keyInit, byte[] input) {
    byte[] out = input.clone();
    int k = keyInit;
    for (int i = 0; i < out.length; i++, k++) {
      int row = SboxCryptor.rowOf(k);
      out[i] = table[((row & 255) << 8) | (out[i] & 255)];
    }
    return out;
  }

  private static void verifyDownlinkDirectionGuard() {
    int keyInit = 0x123456;
    SboxCryptor downlink = SboxCryptor.forServerDownlink(keyInit);
    byte[] buffer = sampleBytes(11L, 64);
    byte[] snapshot = buffer.clone();

    expectIllegalState(() -> downlink.decode(buffer, 0, buffer.length), "下行实例调用 decode");
    require(downlink.counter() == keyInit, "下行误调 decode 不应推进 counter");
    require(Arrays.equals(buffer, snapshot), "下行误调 decode 不应修改输入缓冲");

    expectIllegalState(
        () -> downlink.decodeInPlace(buffer, 0, buffer.length), "下行实例调用 decodeInPlace");
    require(downlink.counter() == keyInit, "下行误调 decodeInPlace 不应推进 counter");
    require(Arrays.equals(buffer, snapshot), "下行误调 decodeInPlace 不应修改输入缓冲");

    downlink.encode(buffer, 0, 16);
    require(downlink.counter() == keyInit + 16, "下行正常 encode 应推进 counter");
    expectIllegalState(() -> downlink.decode(buffer, 0, 0), "下行推进后 0 长度 decode 仍应拒绝对调");
    require(downlink.counter() == keyInit + 16, "下行拒绝对调后 counter 应保持不变");

    ICryptor cloned = downlink.fresh();
    require(cloned instanceof SboxCryptor, "fresh 应返回 SboxCryptor");
    SboxCryptor freshDownlink = (SboxCryptor) cloned;
    require(freshDownlink.counter() == keyInit, "fresh 应重置 counter 到 keyInit");
    expectIllegalState(() -> freshDownlink.decodeInPlace(buffer, 0, 8), "fresh 下行实例应保留方向限制");
    require(Arrays.equals(buffer, snapshot), "fresh 下行误调不应修改缓冲");
  }

  private static void verifyUplinkDirectionGuard() {
    int keyInit = 0x654321;
    SboxCryptor uplink = SboxCryptor.forClientUplink(keyInit);
    byte[] buffer = sampleBytes(22L, 64);
    byte[] snapshot = buffer.clone();

    expectIllegalState(() -> uplink.encode(buffer, 0, buffer.length), "上行实例调用 encode");
    require(uplink.counter() == keyInit, "上行误调 encode 不应推进 counter");
    require(Arrays.equals(buffer, snapshot), "上行误调 encode 不应修改输入缓冲");

    expectIllegalState(
        () -> uplink.encodeInPlace(buffer, 0, buffer.length), "上行实例调用 encodeInPlace");
    require(uplink.counter() == keyInit, "上行误调 encodeInPlace 不应推进 counter");
    require(Arrays.equals(buffer, snapshot), "上行误调 encodeInPlace 不应修改输入缓冲");

    uplink.decode(buffer, 0, 20);
    require(uplink.counter() == keyInit + 20, "上行正常 decode 应推进 counter");
    expectIllegalState(() -> uplink.encodeInPlace(buffer, 0, 0), "上行推进后 0 长度 encodeInPlace 仍应拒绝对调");
    require(uplink.counter() == keyInit + 20, "上行拒绝对调后 counter 应保持不变");

    SboxCryptor freshUplink = (SboxCryptor) uplink.fresh();
    require(freshUplink.counter() == keyInit, "fresh 上行实例应重置 counter");
    expectIllegalState(() -> freshUplink.encode(buffer, 0, 8), "fresh 上行实例应保留方向限制");
    require(Arrays.equals(buffer, snapshot), "fresh 上行误调不应修改缓冲");
  }

  private static void verifyBoundsAndByteEquivalence() {
    int keyInit = 0xFFFFFFF0;
    SboxCryptor enc = SboxCryptor.forServerDownlink(keyInit);
    SboxCryptor dec = SboxCryptor.forClientUplink(keyInit);
    byte[] payload = sampleBytes(33L, 1024);
    byte[] snapshot = payload.clone();

    expectOutOfBounds(() -> enc.encode(payload, -1, 10), "负偏移 encode");
    expectOutOfBounds(() -> enc.encodeInPlace(payload, 1020, 10), "越界 encodeInPlace");
    expectOutOfBounds(() -> dec.decode(payload, 0, 1025), "越界 decode");
    expectOutOfBounds(() -> dec.decodeInPlace(payload, 10, -5), "负长度 decodeInPlace");
    require(enc.counter() == keyInit && dec.counter() == keyInit, "越界调用不得推进 counter");
    require(Arrays.equals(payload, snapshot), "越界调用不得修改缓冲");

    byte[] empty = enc.encode(payload, 4, 0);
    require(empty.length == 0 && enc.counter() == keyInit, "零长度 encode 不得推进 counter");

    byte[] expectedCipher = referenceTransform(SboxCryptor.encodeTable(), keyInit, payload);
    byte[] copiedCipher = enc.encode(payload, 0, payload.length);
    require(Arrays.equals(copiedCipher, expectedCipher), "encode 跨溢出边界必须与 rowOf 参考实现逐字节一致");

    byte[] inPlaceFrame = new byte[4 + payload.length];
    System.arraycopy(payload, 0, inPlaceFrame, 4, payload.length);
    SboxCryptor encInPlace = SboxCryptor.forServerDownlink(keyInit);
    encInPlace.encodeInPlace(inPlaceFrame, 4, payload.length);
    require(
        Arrays.equals(Arrays.copyOfRange(inPlaceFrame, 4, inPlaceFrame.length), expectedCipher),
        "encodeInPlace 必须与参考实现逐字节一致");

    dec.decodeInPlace(inPlaceFrame, 4, payload.length);
    require(
        Arrays.equals(Arrays.copyOfRange(inPlaceFrame, 4, inPlaceFrame.length), payload),
        "decodeInPlace 往返还原必须逐字节一致");
  }

  private static void verifySharedInstanceConcurrency(boolean downlink) throws Exception {
    int keyInit = 1024;
    SboxCryptor shared =
        downlink ? SboxCryptor.forServerDownlink(keyInit) : SboxCryptor.forClientUplink(keyInit);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    Future<?>[] futures = new Future<?>[THREADS];
    try {
      for (int t = 0; t < THREADS; t++) {
        final int workerId = t;
        futures[t] =
            pool.submit(
                () -> {
                  byte[] localBuf = sampleBytes(100L + workerId, CHUNK_BYTES);
                  ready.countDown();
                  awaitLatch(start);
                  runSharedWorker(shared, downlink, localBuf);
                });
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    int expected = keyInit + THREADS * ITERATIONS_PER_THREAD * CHUNK_BYTES;
    require(
        shared.counter() == expected,
        "共享实例并发 counter 撕裂: expected=" + expected + ", actual=" + shared.counter());
  }

  private static void runSharedWorker(SboxCryptor shared, boolean downlink, byte[] localBuf) {
    for (int i = 0; i < ITERATIONS_PER_THREAD; i++) {
      if (downlink) {
        shared.encodeInPlace(localBuf, 0, localBuf.length);
      } else {
        shared.decodeInPlace(localBuf, 0, localBuf.length);
      }
    }
  }

  private static void verifyIndependentInstancesConcurrency() throws Exception {
    int keyInit = 777;
    byte[] baselinePlain = sampleBytes(999L, 768);
    byte[] baselineCipher = SboxCryptor.forServerDownlink(keyInit).encode(baselinePlain, 0, 768);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    Future<?>[] futures = new Future<?>[THREADS];
    try {
      for (int t = 0; t < THREADS; t++) {
        futures[t] =
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  verifySingleInstanceStream(keyInit, baselinePlain, baselineCipher);
                });
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifySingleInstanceStream(
      int keyInit, byte[] baselinePlain, byte[] baselineCipher) {
    for (int round = 0; round < 20; round++) {
      SboxCryptor enc = SboxCryptor.forServerDownlink(keyInit);
      SboxCryptor dec = SboxCryptor.forClientUplink(keyInit);
      byte[] work = baselinePlain.clone();
      enc.encodeInPlace(work, 0, 127);
      enc.encodeInPlace(work, 127, 259);
      enc.encodeInPlace(work, 386, work.length - 386);
      require(Arrays.equals(work, baselineCipher), "独立实例并发密文必须与单线程基线逐字节一致");
      byte[] restored = dec.decode(work, 0, work.length);
      require(Arrays.equals(restored, baselinePlain), "独立实例并发往返明文必须逐字节一致");
      require(enc.counter() == keyInit + work.length, "独立加密实例 counter 必须准确");
      require(dec.counter() == keyInit + work.length, "独立解密实例 counter 必须准确");
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("并发测试等待中断", e);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyDownlinkDirectionGuard();
    verifyUplinkDirectionGuard();
    verifyBoundsAndByteEquivalence();
    verifySharedInstanceConcurrency(true);
    verifySharedInstanceConcurrency(false);
    verifyIndependentInstancesConcurrency();
    System.out.println("L045SboxDirectionAndConcurrencyTest PASS");
  }
}
