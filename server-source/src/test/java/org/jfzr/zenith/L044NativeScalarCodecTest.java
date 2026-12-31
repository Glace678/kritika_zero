/* 【模块职责】验证 NativeScalarCodec 空包与空包体守卫（D10/D11）及合法空体 opcode 回环解码契约。
 * 【上游入口与下游输出】独立运行无资产协议回归，直接调用 NativeScalarCodec.encode/decode 覆盖 7 个空体 opcode 与非法输入。
 * 【线程模型与不变量】纯内存单线程测试；packet==null 与 packet.body()==null 必须抛出 IllegalArgumentException，合法 new byte[0] 保持可解码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 NativeScalarCodec 或 native_scalar_schema.tsv 后同步运行本测试。
 */

package org.jfzr.zenith;

import java.util.Map;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;

public final class L044NativeScalarCodecTest {
  private static final int[] EMPTY_BODY_OPCODES = {
    12378, 59621, 53314, 29539, 25570, 33899, 1043
  };

  private L044NativeScalarCodecTest() {}

  public static void main(String[] args) {
    verifyD10NullPacketRejected();
    verifyD11NullBodyRejected();
    verifyEmptyBodyOpcodesRoundTrip();
    verifyEmptyBodyOpcodeRejectsTrailingBytes();
    System.out.println("PASS L044NativeScalarCodecTest: D10/D11 null guards and empty-body round-trip all passed");
  }

  private static void verifyD10NullPacketRejected() {
    expectIllegalArg("D10 decode(null)", () -> NativeScalarCodec.decode(null));
  }

  private static void verifyD11NullBodyRejected() {
    for (int opcode : EMPTY_BODY_OPCODES) {
      expectIllegalArg(
          "D11 empty-body opcode " + opcode + " with null body",
          () -> NativeScalarCodec.decode(new Packet(opcode, null)));
    }
    expectIllegalArg(
        "D11 scalar opcode 11186 with null body",
        () -> NativeScalarCodec.decode(new Packet(11186, null)));
    expectIllegalArg(
        "D11 unknown opcode with null body",
        () -> NativeScalarCodec.decode(new Packet(0xFFFF, null)));
  }

  private static void verifyEmptyBodyOpcodesRoundTrip() {
    for (int opcode : EMPTY_BODY_OPCODES) {
      Packet encoded = NativeScalarCodec.encode(opcode, Map.of());
      require(encoded.opcode() == opcode, "Encoded opcode mismatch for " + opcode);
      require(encoded.body() != null && encoded.body().length == 0, "Encoded empty body expected for " + opcode);

      Map<String, Object> decodedFromEncoded = NativeScalarCodec.decode(encoded);
      require(decodedFromEncoded.isEmpty(), "Decoded map must be empty for " + opcode);

      Map<String, Object> decodedFromZeroArray = NativeScalarCodec.decode(new Packet(opcode, new byte[0]));
      require(decodedFromZeroArray.isEmpty(), "Explicit new byte[0] must decode cleanly for " + opcode);
    }
  }

  private static void verifyEmptyBodyOpcodeRejectsTrailingBytes() {
    expectIllegalArg(
        "empty-body opcode 12378 rejects non-empty trailing byte",
        () -> NativeScalarCodec.decode(new Packet(12378, new byte[] {0})));
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of IllegalArgumentException",
          other);
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
