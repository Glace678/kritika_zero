/* 【模块职责】验证 IdentityCryptor 与 ICryptor 默认原地方法的前置边界校验、溢出防护与合法路径行为。
 * 【上游入口与下游输出】独立运行无资产纯内存回归测试，校验全部断言通过后以退出码 0 结束。
 * 【线程模型与不变量】纯内存单线程测试；越界长度、负参数与 int32 溢出必须在堆分配前抛出 IndexOutOfBoundsException，空缓冲抛出 NullPointerException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 IdentityCryptor、ICryptor 或 SboxCryptor 边界契约后，编译 server-source 并运行本测试。
 */

package org.jfzr.crypto;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

public final class IdentityCryptorBoundsRegression {
  private IdentityCryptorBoundsRegression() {}

  public static void main(String[] args) {
    verifyOutOfBoundsAndHugeLength();
    verifyInt32Overflow();
    verifyNegativeAndNullInputs();
    verifyValidBoundariesAndFrames();
    verifyDefaultInPlacePrecheck();
    verifySboxExceptionParity();
    System.out.println("identity_cryptor_bounds: all checks passed");
  }

  private static void verifyOutOfBoundsAndHugeLength() {
    byte[] buf = new byte[] {1, 2, 3, 4};
    IdentityCryptor cryptor = IdentityCryptor.INSTANCE;

    expectBounds("POC-1 encode(0, 1024)", () -> cryptor.encode(buf, 0, 1024));
    expectBounds("POC-1 decode(0, 1024)", () -> cryptor.decode(buf, 0, 1024));
    expectBounds("POC-1 encodeInPlace(0, 1024)", () -> cryptor.encodeInPlace(buf, 0, 1024));
    expectBounds("POC-1 decodeInPlace(0, 1024)", () -> cryptor.decodeInPlace(buf, 0, 1024));

    expectBounds("huge encode(0, 100_000_000)", () -> cryptor.encode(buf, 0, 100_000_000));
    expectBounds(
        "huge encodeInPlace(0, 100_000_000)", () -> cryptor.encodeInPlace(buf, 0, 100_000_000));
    expectBounds("huge decode(0, 100_000_000)", () -> cryptor.decode(buf, 0, 100_000_000));
    expectBounds(
        "huge decodeInPlace(0, 100_000_000)", () -> cryptor.decodeInPlace(buf, 0, 100_000_000));

    expectBounds("offset past end", () -> cryptor.encode(buf, 5, 0));
    expectBounds("offset at end with non-zero length", () -> cryptor.encode(buf, 4, 1));
    assertBytesEqual(new byte[] {1, 2, 3, 4}, buf, "buf unchanged after rejected calls");
  }

  private static void verifyInt32Overflow() {
    byte[] buf = new byte[8];
    IdentityCryptor cryptor = IdentityCryptor.INSTANCE;

    expectBounds(
        "overflow encode(4, MAX_VALUE)", () -> cryptor.encode(buf, 4, Integer.MAX_VALUE));
    expectBounds(
        "overflow decode(MAX_VALUE, 1)", () -> cryptor.decode(buf, Integer.MAX_VALUE, 1));
    expectBounds(
        "overflow encodeInPlace(4, MAX_VALUE)",
        () -> cryptor.encodeInPlace(buf, 4, Integer.MAX_VALUE));
    expectBounds(
        "overflow decodeInPlace(MAX_VALUE, 1)",
        () -> cryptor.decodeInPlace(buf, Integer.MAX_VALUE, 1));
  }

  private static void verifyNegativeAndNullInputs() {
    byte[] buf = new byte[] {1, 2, 3, 4};
    IdentityCryptor cryptor = IdentityCryptor.INSTANCE;

    expectBounds("negative offset encode(-1, 2)", () -> cryptor.encode(buf, -1, 2));
    expectBounds("negative offset decode(-1, 2)", () -> cryptor.decode(buf, -1, 2));
    expectBounds("negative offset encodeInPlace(-1, 2)", () -> cryptor.encodeInPlace(buf, -1, 2));
    expectBounds("negative offset decodeInPlace(-1, 2)", () -> cryptor.decodeInPlace(buf, -1, 2));

    expectBounds("negative length encode(0, -1)", () -> cryptor.encode(buf, 0, -1));
    expectBounds("negative length decode(0, -1)", () -> cryptor.decode(buf, 0, -1));
    expectBounds("negative length encodeInPlace(0, -1)", () -> cryptor.encodeInPlace(buf, 0, -1));
    expectBounds("negative length decodeInPlace(0, -1)", () -> cryptor.decodeInPlace(buf, 0, -1));

    expectNull("null encode", () -> cryptor.encode(null, 0, 0));
    expectNull("null decode", () -> cryptor.decode(null, 0, 0));
    expectNull("null encodeInPlace", () -> cryptor.encodeInPlace(null, 0, 0));
    expectNull("null decodeInPlace", () -> cryptor.decodeInPlace(null, 0, 0));
  }

  private static void verifyValidBoundariesAndFrames() {
    IdentityCryptor cryptor = IdentityCryptor.INSTANCE;
    byte[] full = new byte[] {10, 20, 30, 40};
    byte[] cloned = cryptor.encode(full, 0, full.length);
    assertBytesEqual(full, cloned, "full encode copy matches");
    if (cloned == full) {
      throw new AssertionError("full encode must return an independent copy");
    }
    cloned[0] = 99;
    if (full[0] != 10) {
      throw new AssertionError("mutating full encode result must not mutate source");
    }

    byte[] frame = new byte[] {0x0C, 0x00, 0x01, 0x02, 0x11, 0x22, 0x33, 0x44};
    byte[] expectedSlice = new byte[] {0x11, 0x22, 0x33, 0x44};
    assertBytesEqual(
        expectedSlice, cryptor.encode(frame, 4, frame.length - 4), "subrange encode slice");
    assertBytesEqual(
        expectedSlice, cryptor.decode(frame, 4, frame.length - 4), "subrange decode slice");

    byte[] emptyAtEnd = cryptor.encode(full, full.length, 0);
    assertBytesEqual(new byte[0], emptyAtEnd, "empty range at end encode");
    assertBytesEqual(new byte[0], cryptor.decode(full, full.length, 0), "empty range decode");
    cryptor.encodeInPlace(full, full.length, 0);
    cryptor.decodeInPlace(full, full.length, 0);

    byte[] frameSnapshot = frame.clone();
    cryptor.encodeInPlace(frame, 4, frame.length - 4);
    cryptor.decodeInPlace(frame, 4, frame.length - 4);
    assertBytesEqual(frameSnapshot, frame, "valid in-place calls preserve frame bytes");
  }

  private static void verifyDefaultInPlacePrecheck() {
    AtomicInteger calls = new AtomicInteger();
    ICryptor custom = createCountingXorCryptor(calls);
    byte[] small = new byte[] {1, 2, 3, 4};

    expectBounds("default encodeInPlace OOB", () -> custom.encodeInPlace(small, 0, 1024));
    expectBounds("default decodeInPlace OOB", () -> custom.decodeInPlace(small, 0, 1024));
    expectBounds(
        "default encodeInPlace overflow", () -> custom.encodeInPlace(small, 2, Integer.MAX_VALUE));
    expectBounds(
        "default decodeInPlace negative", () -> custom.decodeInPlace(small, -1, 2));
    expectNull("default encodeInPlace null", () -> custom.encodeInPlace(null, 0, 0));
    expectNull("default decodeInPlace null", () -> custom.decodeInPlace(null, 0, 0));
    if (calls.get() != 0) {
      throw new AssertionError(
          "default in-place methods must reject invalid bounds before calling encode/decode");
    }

    byte[] frame = new byte[] {0, 0, 0, 0, 0x10, 0x20};
    custom.encodeInPlace(frame, 4, 2);
    assertBytesEqual(
        new byte[] {0, 0, 0, 0, 0x4A, 0x7A}, frame, "default encodeInPlace valid transform");
    custom.decodeInPlace(frame, 4, 2);
    assertBytesEqual(
        new byte[] {0, 0, 0, 0, 0x10, 0x20}, frame, "default decodeInPlace valid roundtrip");
    if (calls.get() != 2) {
      throw new AssertionError("expected 2 valid delegate calls, got " + calls.get());
    }
  }

  private static ICryptor createCountingXorCryptor(AtomicInteger calls) {
    return new ICryptor() {
      @Override
      public String name() {
        return "test-xor";
      }

      @Override
      public byte[] encode(byte[] payload, int offset, int length) {
        calls.incrementAndGet();
        byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
          out[i] = (byte) (payload[offset + i] ^ 0x5A);
        }
        return out;
      }

      @Override
      public byte[] decode(byte[] payload, int offset, int length) {
        return encode(payload, offset, length);
      }

      @Override
      public ICryptor fresh() {
        return this;
      }
    };
  }

  private static void verifySboxExceptionParity() {
    SboxCryptor enc = SboxCryptor.forServerDownlink(0);
    SboxCryptor dec = SboxCryptor.forClientUplink(0);
    byte[] buf = new byte[8];

    expectBounds("sbox encode OOB", () -> enc.encode(buf, 0, 1024));
    expectBounds("sbox encodeInPlace OOB", () -> enc.encodeInPlace(buf, 0, 1024));
    expectBounds("sbox encode overflow", () -> enc.encode(buf, 4, Integer.MAX_VALUE));
    expectBounds("sbox encodeInPlace overflow", () -> enc.encodeInPlace(buf, 4, Integer.MAX_VALUE));
    expectNull("sbox encode null", () -> enc.encode(null, 0, 0));
    expectNull("sbox encodeInPlace null", () -> enc.encodeInPlace(null, 0, 0));

    expectBounds("sbox decode OOB", () -> dec.decode(buf, 0, 1024));
    expectBounds("sbox decodeInPlace OOB", () -> dec.decodeInPlace(buf, 0, 1024));
    expectBounds("sbox decode overflow", () -> dec.decode(buf, 4, Integer.MAX_VALUE));
    expectBounds("sbox decodeInPlace overflow", () -> dec.decodeInPlace(buf, 4, Integer.MAX_VALUE));
    expectNull("sbox decode null", () -> dec.decode(null, 0, 0));
    expectNull("sbox decodeInPlace null", () -> dec.decodeInPlace(null, 0, 0));

    verifySboxDirectionGuardPriority(enc, dec, buf);
  }

  private static void verifySboxDirectionGuardPriority(
      SboxCryptor enc, SboxCryptor dec, byte[] buf) {
    expectIllegalState("sbox uplink encode OOB direction guard", () -> dec.encode(buf, 0, 1024));
    expectIllegalState("sbox uplink encode null direction guard", () -> dec.encode(null, 0, 0));
    expectIllegalState(
        "sbox uplink encodeInPlace overflow direction guard",
        () -> dec.encodeInPlace(buf, 4, Integer.MAX_VALUE));
    expectIllegalState(
        "sbox uplink encodeInPlace null direction guard", () -> dec.encodeInPlace(null, 0, 0));

    expectIllegalState("sbox downlink decode OOB direction guard", () -> enc.decode(buf, 0, 1024));
    expectIllegalState("sbox downlink decode null direction guard", () -> enc.decode(null, 0, 0));
    expectIllegalState(
        "sbox downlink decodeInPlace overflow direction guard",
        () -> enc.decodeInPlace(buf, 4, Integer.MAX_VALUE));
    expectIllegalState(
        "sbox downlink decodeInPlace null direction guard", () -> enc.decodeInPlace(null, 0, 0));
  }

  private static void expectBounds(String label, Runnable action) {
    expectException(label, IndexOutOfBoundsException.class, action);
  }

  private static void expectNull(String label, Runnable action) {
    expectException(label, NullPointerException.class, action);
  }

  private static void expectIllegalState(String label, Runnable action) {
    expectException(label, IllegalStateException.class, action);
  }

  private static void expectException(
      String label, Class<? extends Throwable> expectedType, Runnable action) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expectedType.isInstance(thrown)) {
        return;
      }
      throw new AssertionError(
          label + " threw " + thrown.getClass().getName() + " instead of " + expectedType.getName(),
          thrown);
    }
    throw new AssertionError(label + " did not throw " + expectedType.getName());
  }

  private static void assertBytesEqual(byte[] expected, byte[] actual, String label) {
    if (!Arrays.equals(expected, actual)) {
      throw new AssertionError(
          label + ": expected " + Arrays.toString(expected) + ", got " + Arrays.toString(actual));
    }
  }
}
