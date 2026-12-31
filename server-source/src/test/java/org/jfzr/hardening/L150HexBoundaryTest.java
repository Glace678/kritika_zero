// 【模块职责】验证 org.jfzr.util.Hex 的边界校验、防溢出切片、严格十六进制解码与定宽读取拒绝契约。
// 【上游入口与下游输出】独立回归测试入口，覆盖正常往返与空值、负偏移、溢出、非法字符、奇数与超长输入。
// 【线程模型与不变量】纯内存无状态断言，不触碰文件系统、网络或全局可变状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 Hex.java 任意编解码或边界逻辑后必须执行本回归并保持 0 退出码。
package org.jfzr.hardening;

import java.util.Arrays;
import org.jfzr.util.Hex;

public final class L150HexBoundaryTest {
  private static int assertions;

  private L150HexBoundaryTest() {}

  public static void main(String[] args) {
    testNormalRoundTrip();
    testToHexBoundariesAndOverflow();
    testDumpBoundariesAndNull();
    testFromHexStrictValidation();
    testFixedWidthReads();
    System.out.println("PASS L150HexBoundaryTest (" + assertions + " assertions)");
  }

  private static void testNormalRoundTrip() {
    byte[] sample = new byte[] {0x00, 0x0f, 0x41, 0x7e, (byte) 0x80, (byte) 0xfe, (byte) 0xff};
    String encoded = Hex.toHex(sample);
    assertEquals("000f417e80feff", encoded, "完整字节数组编码");
    assertBytesEquals(sample, Hex.fromHex(encoded), "小写十六进制往返解码");
    assertBytesEquals(sample, Hex.fromHex("000F417E80FEFF"), "大写十六进制解码");
    assertBytesEquals(new byte[0], Hex.fromHex(""), "空字符串解码返回空数组");
    assertEquals("0f417e", Hex.toHex(sample, 1, 3), "常规切片编码");
    assertEquals("417e80  |A~.|", Hex.dump(sample, 2, 3), "常规转储格式");
    assertEquals("0x0F00", Hex.u16(sample, 0), "u16 小端序读取");
    assertEquals("0x7E410F00", Hex.u32(sample, 0), "u32 小端序读取");
    assertEquals("0xFFFE807E", Hex.u32(sample, 3), "u32 高位无符号读取");
  }

  private static void testToHexBoundariesAndOverflow() {
    byte[] data = new byte[] {0x01, 0x02, 0x03};
    assertEquals("(null)", Hex.toHex(null), "toHex(null) 保留日志契约");
    assertEquals("(null)", Hex.toHex(null, 0, 8), "toHex(null, 0, 8) 保留日志契约");
    assertEquals("", Hex.toHex(new byte[0]), "toHex 空数组返回空串");
    assertEquals("", Hex.toHex(data, data.length, 4), "offset == length 返回空串");
    assertEquals("", Hex.toHex(data, data.length + 5, 4), "offset > length 返回空串");
    assertEquals("", Hex.toHex(data, 1, 0), "长度为 0 返回空串");
    assertEquals("0203", Hex.toHex(data, 1, Integer.MAX_VALUE), "toHex(1, Integer.MAX_VALUE) 防溢出");
    assertIllegalArg(() -> Hex.toHex(data, -1, 2), "toHex 拒绝负偏移");
    assertIllegalArg(() -> Hex.toHex(data, 0, -1), "toHex 拒绝负长度");
    assertIllegalArg(() -> Hex.toHex(null, -1, 1), "toHex null 且负偏移拒绝");
  }

  private static void testDumpBoundariesAndNull() {
    byte[] data = new byte[] {0x41, 0x42, 0x00, 0x7e, 0x7f};
    assertEquals("(null)  ||", Hex.dump(null, 0, 4), "dump(null) 确定性返回空转储");
    assertEquals("  ||", Hex.dump(new byte[0], 0, 0), "dump 空数组返回空转储");
    assertEquals("  ||", Hex.dump(data, data.length, 4), "dump offset == length 返回空转储");
    assertEquals("42007e7f  |B.~.|", Hex.dump(data, 1, Integer.MAX_VALUE), "dump(1, MAX_VALUE) 防溢出");
    assertIllegalArg(() -> Hex.dump(data, 0, -1), "dump 拒绝负长度");
    assertIllegalArg(() -> Hex.dump(data, -1, 2), "dump 拒绝负偏移");
    assertIllegalArg(() -> Hex.dump(null, 0, -1), "dump null 且负长度拒绝");
  }

  private static void testFromHexStrictValidation() {
    assertIllegalArg(() -> Hex.fromHex(null), "fromHex 拒绝 null");
    assertIllegalArg(() -> Hex.fromHex("ZZ01G!"), "fromHex 拒绝非十六进制字符");
    assertIllegalArg(() -> Hex.fromHex("01 02"), "fromHex 拒绝空白字符");
    assertIllegalArg(() -> Hex.fromHex("0x01"), "fromHex 拒绝 0x 前缀");
    assertIllegalArg(() -> Hex.fromHex("\uff10\uff11"), "fromHex 拒绝非 ASCII 字符");
    assertIllegalArg(() -> Hex.fromHex("abc"), "fromHex 拒绝奇数长度");
    assertIllegalArg(() -> Hex.fromHex("a"), "fromHex 拒绝单字符奇数长度");

    String overLimit = "a".repeat(Hex.MAX_FROM_HEX_CHARS + 2);
    assertIllegalArg(() -> Hex.fromHex(overLimit), "fromHex 拒绝超长输入");

    String exactLimit = "ab".repeat(Hex.MAX_FROM_HEX_CHARS / 2);
    byte[] decodedMax = Hex.fromHex(exactLimit);
    assertEquals(
        String.valueOf(Hex.MAX_FROM_HEX_CHARS / 2),
        String.valueOf(decodedMax.length),
        "fromHex 允许上限内合法输入");
    assertEquals("ab", Hex.toHex(decodedMax, decodedMax.length - 1, 1), "上限边界末字节正确");
  }

  private static void testFixedWidthReads() {
    byte[] twoBytes = new byte[] {0x34, 0x12};
    byte[] fourBytes = new byte[] {0x78, 0x56, 0x34, 0x12};

    assertIllegalArg(() -> Hex.u16(null, 0), "u16 拒绝 null");
    assertIllegalArg(() -> Hex.u16(new byte[1], 0), "u16 拒绝长度不足 2");
    assertIllegalArg(() -> Hex.u16(twoBytes, -1), "u16 拒绝负偏移");
    assertIllegalArg(() -> Hex.u16(twoBytes, 1), "u16 拒绝尾部越界");
    assertIllegalArg(() -> Hex.u16(twoBytes, Integer.MAX_VALUE), "u16 拒绝超大偏移");

    assertIllegalArg(() -> Hex.u32(null, 0), "u32 拒绝 null");
    assertIllegalArg(() -> Hex.u32(new byte[3], 0), "u32 拒绝长度不足 4");
    assertIllegalArg(() -> Hex.u32(fourBytes, -1), "u32 拒绝负偏移");
    assertIllegalArg(() -> Hex.u32(fourBytes, 1), "u32 拒绝尾部越界");
    assertIllegalArg(() -> Hex.u32(fourBytes, Integer.MAX_VALUE), "u32 拒绝超大偏移");
  }

  private static void assertEquals(String expected, String actual, String label) {
    assertions++;
    if (!expected.equals(actual)) {
      throw new AssertionError(label + " | 期望=" + expected + " 实际=" + actual);
    }
  }

  private static void assertBytesEquals(byte[] expected, byte[] actual, String label) {
    assertions++;
    if (!Arrays.equals(expected, actual)) {
      throw new AssertionError(
          label + " | 期望=" + Arrays.toString(expected) + " 实际=" + Arrays.toString(actual));
    }
  }

  private static void assertIllegalArg(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable unexpected) {
      throw new AssertionError(
          label + " | 期望 IllegalArgumentException，实际抛出 " + unexpected.getClass().getName(),
          unexpected);
    }
    throw new AssertionError(label + " | 期望抛出 IllegalArgumentException，但正常返回");
  }
}
