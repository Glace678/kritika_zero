// 【模块职责】回归验证 SboxCryptor 公开查表访问器的防御性拷贝隔离与内部热路径污染免疫。
// 【上游入口与下游输出】独立命令行测试入口，验证 encodeTable/decodeTable 隔离性、加解密往返与生成器核验。
// 【线程模型与不变量】单进程独立执行；外部篡改公开返回数组不得污染任何活跃或新建 SboxCryptor 实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用隔离合成协议帧验证，不依赖外部数据库或线上会话状态。
package org.jfzr.crypto;

import java.util.Arrays;
import java.util.Random;

/** 独立回归测试：验证 SboxCryptor 公开表访问器返回防御性拷贝且外部篡改不影响加解密状态。 */
public final class SboxCryptorTableIsolationRegression {
  private static final int KEY_INIT = 0xF8F2F2F8;
  private static final int FRAME_HEADER_BYTES = 4;
  private static final int FRAME_BODY_BYTES = 1024;

  private SboxCryptorTableIsolationRegression() {}

  public static void main(String[] args) {
    byte[] expectedEncode = SboxCryptorGenerator.generateEncodeTable();
    byte[] expectedDecode = SboxCryptorGenerator.generateDecodeTable();

    byte[] enc1 = SboxCryptor.encodeTable();
    byte[] enc2 = SboxCryptor.encodeTable();
    byte[] dec1 = SboxCryptor.decodeTable();
    byte[] dec2 = SboxCryptor.decodeTable();

    assertTableIsolation(enc1, enc2, expectedEncode, "encodeTable");
    assertTableIsolation(dec1, dec2, expectedDecode, "decodeTable");

    byte[] originalFrame = buildSyntheticFrame();
    byte[] baselineCipher = computeBaselineCipher(originalFrame);
    SboxCryptor encBefore = SboxCryptor.forServerDownlink(KEY_INIT);
    SboxCryptor decBefore = SboxCryptor.forClientUplink(KEY_INIT);

    Arrays.fill(enc1, (byte) 0x00);
    Arrays.fill(dec1, (byte) 0xFF);

    assertBytesEqual(expectedEncode, SboxCryptor.encodeTable(), "篡改后 encodeTable 应保持与生成表一致");
    assertBytesEqual(expectedDecode, SboxCryptor.decodeTable(), "篡改后 decodeTable 应保持与生成表一致");

    assertRoundTripMatchesBaseline(encBefore, decBefore, originalFrame, baselineCipher, "活跃实例(encBefore/decBefore)");

    SboxCryptor encAfter = SboxCryptor.forServerDownlink(KEY_INIT);
    SboxCryptor decAfter = SboxCryptor.forClientUplink(KEY_INIT);
    assertRoundTripMatchesBaseline(encAfter, decAfter, originalFrame, baselineCipher, "新建实例(encAfter/decAfter)");

    assertRoundTripMatchesBaseline(
        (SboxCryptor) encBefore.fresh(),
        (SboxCryptor) decBefore.fresh(),
        originalFrame,
        baselineCipher,
        "派生实例(fresh)");

    SboxCryptorGenerator.verify();
    System.out.println("PASS: SboxCryptor 公开表防御性拷贝隔离与状态污染免疫回归全部通过");
  }

  private static void assertTableIsolation(byte[] first, byte[] second, byte[] expected, String name) {
    if (first == second) {
      throw new AssertionError(name + " 连续两次调用返回了同一数组引用");
    }
    if (first.length != SboxCryptor.TABLE_SIZE || second.length != SboxCryptor.TABLE_SIZE) {
      throw new AssertionError(
          name + " 长度异常: first=" + first.length + ", second=" + second.length);
    }
    assertBytesEqual(expected, first, name + " 首次返回内容与生成表不一致");
    assertBytesEqual(expected, second, name + " 二次返回内容与生成表不一致");
  }

  private static byte[] buildSyntheticFrame() {
    byte[] frame = new byte[FRAME_HEADER_BYTES + FRAME_BODY_BYTES];
    int totalLen = frame.length;
    frame[0] = (byte) (totalLen & 0xFF);
    frame[1] = (byte) ((totalLen >>> 8) & 0xFF);
    frame[2] = (byte) ((totalLen >>> 16) & 0xFF);
    frame[3] = (byte) ((totalLen >>> 24) & 0xFF);
    byte[] body = new byte[FRAME_BODY_BYTES];
    new Random(20260419L).nextBytes(body);
    System.arraycopy(body, 0, frame, FRAME_HEADER_BYTES, FRAME_BODY_BYTES);
    return frame;
  }

  private static byte[] computeBaselineCipher(byte[] originalFrame) {
    byte[] frame = originalFrame.clone();
    SboxCryptor baselineEnc = SboxCryptor.forServerDownlink(KEY_INIT);
    baselineEnc.encodeInPlace(frame, FRAME_HEADER_BYTES, frame.length - FRAME_HEADER_BYTES);
    return frame;
  }

  private static void assertRoundTripMatchesBaseline(
      SboxCryptor enc, SboxCryptor dec, byte[] originalFrame, byte[] baselineCipher, String label) {
    byte[] work = originalFrame.clone();
    enc.encodeInPlace(work, FRAME_HEADER_BYTES, work.length - FRAME_HEADER_BYTES);
    assertBytesEqual(baselineCipher, work, label + " 加密密文与篡改前基准不一致");
    dec.decodeInPlace(work, FRAME_HEADER_BYTES, work.length - FRAME_HEADER_BYTES);
    assertBytesEqual(originalFrame, work, label + " 解密后未能逐字节还原原始明文");
  }

  private static void assertBytesEqual(byte[] expected, byte[] actual, String message) {
    if (!Arrays.equals(expected, actual)) {
      throw new AssertionError(message);
    }
  }
}
