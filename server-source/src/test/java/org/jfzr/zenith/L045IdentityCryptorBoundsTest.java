// 【模块职责】验证 IdentityCryptor、ICryptor 默认原地方法与 SboxCryptor 的切片边界异常契约一致。
// 【上游入口与下游输出】通过 main 独立运行合成字节夹具，不依赖外部网络或数据库。
// 【线程模型与不变量】单线程隔离执行；非法切片禁止静默补零，必须与 SboxCryptor 抛出同类型异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 crypto 边界校验后执行 build.py 并运行本测试。
package org.jfzr.zenith;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.crypto.SboxCryptor;

public final class L045IdentityCryptorBoundsTest {
  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static Class<? extends Throwable> captureException(Runnable action, String label) {
    try {
      action.run();
    } catch (Throwable thrown) {
      return thrown.getClass();
    }
    throw new AssertionError("预期抛出异常但正常返回: " + label);
  }

  private static void assertSameException(
      String caseName,
      Class<? extends Throwable> expectedType,
      Runnable identityAction,
      Runnable sboxAction) {
    Class<? extends Throwable> idEx = captureException(identityAction, "Identity/" + caseName);
    Class<? extends Throwable> sboxEx = captureException(sboxAction, "Sbox/" + caseName);
    require(
        expectedType.isAssignableFrom(idEx),
        "IdentityCryptor 异常类型不符 [" + caseName + "]: 期望 " + expectedType.getName() + ", 实际 " + idEx.getName());
    require(
        idEx == sboxEx,
        "IdentityCryptor 与 SboxCryptor 异常类型不一致 [" + caseName + "]: Identity=" + idEx.getName() + ", Sbox=" + sboxEx.getName());
  }

  private static void verifyInvalidSliceCase(
      String label, byte[] payload, int offset, int length, Class<? extends Throwable> expectedType) {
    IdentityCryptor identity = new IdentityCryptor();
    SboxCryptor sboxEnc = SboxCryptor.forServerDownlink(5);
    SboxCryptor sboxDec = SboxCryptor.forClientUplink(5);

    assertSameException(
        label + ".encode",
        expectedType,
        () -> identity.encode(payload, offset, length),
        () -> sboxEnc.encode(payload, offset, length));
    assertSameException(
        label + ".decode",
        expectedType,
        () -> identity.decode(payload, offset, length),
        () -> sboxDec.decode(payload, offset, length));
    assertSameException(
        label + ".encodeInPlace",
        expectedType,
        () -> identity.encodeInPlace(payload, offset, length),
        () -> sboxEnc.encodeInPlace(payload, offset, length));
    assertSameException(
        label + ".decodeInPlace",
        expectedType,
        () -> identity.decodeInPlace(payload, offset, length),
        () -> sboxDec.decodeInPlace(payload, offset, length));
  }

  private static void testInvalidBoundsParityWithSbox() {
    byte[] sample = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
    verifyInvalidSliceCase("overslice(0,16)", sample, 0, 16, IndexOutOfBoundsException.class);
    verifyInvalidSliceCase("negativeOffset(-1,2)", sample, -1, 2, IndexOutOfBoundsException.class);
    verifyInvalidSliceCase("negativeLength(2,-1)", sample, 2, -1, IndexOutOfBoundsException.class);
    verifyInvalidSliceCase(
        "intOverflow(2,MAX_VALUE)", sample, 2, Integer.MAX_VALUE, IndexOutOfBoundsException.class);
    verifyInvalidSliceCase("nullPayload(null,0,0)", null, 0, 0, NullPointerException.class);
  }

  private static void testValidZeroLengthAndSubSliceRoundTrip() {
    IdentityCryptor identity = IdentityCryptor.INSTANCE;
    byte[] empty = new byte[0];
    require(identity.encode(empty, 0, 0).length == 0, "空数组 (0,0) encode 应返回空数组");
    require(identity.decode(empty, 0, 0).length == 0, "空数组 (0,0) decode 应返回空数组");
    identity.encodeInPlace(empty, 0, 0);
    identity.decodeInPlace(empty, 0, 0);

    byte[] sample = new byte[] {10, 20, 30, 40, 50, 60, 70, 80};
    require(identity.encode(sample, 0, 0).length == 0, "非空数组 (0,0) encode 应返回空数组");
    require(identity.decode(sample, sample.length, 0).length == 0, "末尾 (len,0) decode 应返回空数组");

    byte[] fullCopy = identity.encode(sample, 0, sample.length);
    require(fullCopy != sample && Arrays.equals(fullCopy, sample), "全数组 encode 应返回独立副本");

    byte[] subEncoded = identity.encode(sample, 4, sample.length - 4);
    byte[] subDecoded = identity.decode(sample, 4, sample.length - 4);
    byte[] expectedSub = new byte[] {50, 60, 70, 80};
    require(Arrays.equals(subEncoded, expectedSub), "子切片 [4, len-4] encode 结果不符");
    require(Arrays.equals(subDecoded, expectedSub), "子切片 [4, len-4] decode 结果不符");

    byte[] inPlaceFrame = sample.clone();
    identity.encodeInPlace(inPlaceFrame, 4, inPlaceFrame.length - 4);
    identity.decodeInPlace(inPlaceFrame, 4, inPlaceFrame.length - 4);
    require(Arrays.equals(inPlaceFrame, sample), "IdentityCryptor 原地往返不应篡改字节");
  }

  private static void testDefaultInPlaceGuardOnCustomCryptor() {
    AtomicInteger invocations = new AtomicInteger();
    ICryptor xorCryptor =
        new ICryptor() {
          @Override
          public String name() {
            return "test-xor";
          }

          @Override
          public byte[] encode(byte[] payload, int offset, int length) {
            invocations.incrementAndGet();
            byte[] out = Arrays.copyOfRange(payload, offset, offset + length);
            for (int i = 0; i < out.length; i++) {
              out[i] = (byte) (out[i] ^ 0x5A);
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

    byte[] sample = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
    assertDefaultInPlaceRejects(xorCryptor, sample, 0, 16, IndexOutOfBoundsException.class);
    assertDefaultInPlaceRejects(xorCryptor, sample, -1, 2, IndexOutOfBoundsException.class);
    assertDefaultInPlaceRejects(xorCryptor, sample, 2, -1, IndexOutOfBoundsException.class);
    assertDefaultInPlaceRejects(
        xorCryptor, sample, 2, Integer.MAX_VALUE, IndexOutOfBoundsException.class);
    assertDefaultInPlaceRejects(xorCryptor, null, 0, 0, NullPointerException.class);
    require(invocations.get() == 0, "非法边界应在 ICryptor 默认方法入口拦截，不应进入 encode/decode");

    byte[] frame = sample.clone();
    xorCryptor.encodeInPlace(frame, 4, frame.length - 4);
    require(frame[0] == 1 && frame[3] == 4 && frame[4] == (byte) (5 ^ 0x5A), "默认 encodeInPlace 应仅改写目标切片");
    xorCryptor.decodeInPlace(frame, 4, frame.length - 4);
    require(Arrays.equals(frame, sample), "默认 decodeInPlace 往返应还原原始字节");
  }

  private static void assertDefaultInPlaceRejects(
      ICryptor cryptor,
      byte[] frame,
      int offset,
      int length,
      Class<? extends Throwable> expectedType) {
    Class<? extends Throwable> encEx =
        captureException(() -> cryptor.encodeInPlace(frame, offset, length), "default.encodeInPlace");
    Class<? extends Throwable> decEx =
        captureException(() -> cryptor.decodeInPlace(frame, offset, length), "default.decodeInPlace");
    require(expectedType.isAssignableFrom(encEx), "默认 encodeInPlace 异常类型不符: " + encEx.getName());
    require(expectedType.isAssignableFrom(decEx), "默认 decodeInPlace 异常类型不符: " + decEx.getName());
  }

  public static void main(String[] args) {
    testInvalidBoundsParityWithSbox();
    testValidZeroLengthAndSubSliceRoundTrip();
    testDefaultInPlaceGuardOnCustomCryptor();
    System.out.println("L045IdentityCryptorBoundsTest OK");
  }
}
