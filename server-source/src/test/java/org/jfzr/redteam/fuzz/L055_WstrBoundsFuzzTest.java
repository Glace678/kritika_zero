// 【模块职责】L055 RoleTextFields.wstr 宽字符串编码边界回归与安全一致性测试。
// 【上游入口与下游输出】独立 main 入口或外部套件调用 runAll()，验证 L055_RenameWireGuard.encodeStrictWstr 拦截边界及与 RoleListBuilder.wstr 的正常编码一致性。
// 【线程模型与不变量】无外部 I/O 与全局共享状态，确定性随机种子可重复复现；任何断言失败立即抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更宽字符串编码规则后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L055_WstrBoundsFuzzTest。

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L055_RenameWireGuard;

public final class L055_WstrBoundsFuzzTest {
  private static final int MAX_UNITS = L055_RenameWireGuard.MAX_WIDE_STRING_CODE_UNITS;
  private static final String FUZZ_ALPHABET =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789剑魔破晓星耀之刃霜羽";
  private static int assertions;

  private L055_WstrBoundsFuzzTest() {}

  public static void main(String[] args) {
    boolean wired = runAll();
    System.out.println(
        "{\"l055WstrBoundsFuzzAssertions\":"
            + assertions
            + ",\"roleTextFieldsWstrWired\":"
            + wired
            + ",\"status\":\"PASS\"}");
  }

  public static boolean runAll() {
    assertions = 0;
    testEmptyAndNullContracts();
    testEmbeddedNulRejection();
    testUint16WraparoundAndMaxBoundary();
    testNormalChineseAndEnglishParity();
    testDeterministicFuzzSweep();
    return probeLegacyWstrWiringState();
  }

  /** 校验空串 "" 编码为 [0x01, 0x00, 0x00, 0x00]，null 明确抛 IllegalArgumentException。 */
  private static void testEmptyAndNullContracts() {
    byte[] expectedEmpty = new byte[] {0x01, 0x00, 0x00, 0x00};
    byte[] strictEmpty = L055_RenameWireGuard.encodeStrictWstr("");
    byte[] legacyEmpty = RoleListBuilder.wstr("");
    check(
        Arrays.equals(strictEmpty, expectedEmpty),
        "empty string must encode as [0x01, 0x00, 0x00, 0x00]");
    check(
        Arrays.equals(strictEmpty, legacyEmpty),
        "empty string encodeStrictWstr must match RoleListBuilder.wstr");
    check(
        "".equals(L055_RenameWireGuard.decodeStrictWideStringAt(strictEmpty, 0)),
        "empty string decodeStrictWideStringAt must return empty string");

    Object[] read = L055_RenameWireGuard.readStrictWstr(strictEmpty, 0);
    check(
        "".equals(read[0]) && ((Integer) read[1]) == 4,
        "empty string readStrictWstr must consume 4 bytes");

    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr(null),
        "encodeStrictWstr must reject null input");
  }

  /** 校验任意位置内嵌 '\u0000' 均被 L055_RenameWireGuard.encodeStrictWstr 拒绝。 */
  private static void testEmbeddedNulRejection() {
    List<String> embeddedNulCases =
        List.of("\u0000", "A\u0000B", "\u0000Hero", "Hero\u0000", "剑\u0000魔", "A\u0000\u0000B");
    for (String bad : embeddedNulCases) {
      expectIllegalArgument(
          () -> L055_RenameWireGuard.encodeStrictWstr(bad),
          "encodeStrictWstr must reject embedded NUL length=" + bad.length());
    }
  }

  /** 校验 65534 精确上界合法放行，65535/65536/70000 严格拒绝防 uint16 头回绕。 */
  private static void testUint16WraparoundAndMaxBoundary() {
    String maxValid = "A".repeat(MAX_UNITS);
    byte[] strictMax = L055_RenameWireGuard.encodeStrictWstr(maxValid);
    byte[] legacyMax = RoleListBuilder.wstr(maxValid);
    int header = readU16LE(strictMax, 0);
    check(header == 0xFFFF, "65534-char header must equal 0xFFFF (65535)");
    check(strictMax.length == 2 + 65535 * 2, "65534-char wire length must equal 131072 bytes");
    check(
        strictMax[strictMax.length - 2] == 0 && strictMax[strictMax.length - 1] == 0,
        "65534-char wire must end with UTF-16LE NUL");
    check(
        Arrays.equals(strictMax, legacyMax),
        "65534-char encodeStrictWstr must match RoleListBuilder.wstr byte-for-byte");
    check(
        maxValid.equals(L055_RenameWireGuard.decodeStrictWideStringAt(strictMax, 0)),
        "65534-char round-trip decode must preserve exact content");

    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr("A".repeat(65535)),
        "65535 chars (units=65536 -> uint16 wrap to 0) must be rejected");
    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr("B".repeat(65536)),
        "65536 chars (units=65537 -> uint16 wrap to 1) must be rejected");
    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr("C".repeat(70000)),
        "70000 chars must be rejected");
  }

  /** 校验正常中英文、数字与混合角色名与 RoleListBuilder.wstr 逐字节一致且无损回解。 */
  private static void testNormalChineseAndEnglishParity() {
    List<String> validNames =
        List.of("Hero", "NewHero01", "BladeKing", "剑魔02", "破晓之刃", "星耀皇冠", "霜刃Lv70", "A");
    for (String name : validNames) {
      assertValidEncodingParity(name);
    }
  }

  /** 确定性模糊验证：随机合法串逐字节一致，随机内嵌 NUL 串 100% 拒收。 */
  private static void testDeterministicFuzzSweep() {
    Random rng = new Random(20260551L);
    for (int i = 0; i < 100; i++) {
      String valid = randomValidName(rng, 1 + rng.nextInt(32));
      assertValidEncodingParity(valid);

      int split = rng.nextInt(valid.length() + 1);
      String poisoned = valid.substring(0, split) + '\u0000' + valid.substring(split);
      expectIllegalArgument(
          () -> L055_RenameWireGuard.encodeStrictWstr(poisoned),
          "fuzz poisoned string must be rejected at iter " + i);
    }
  }

  /** 探测 RoleTextFields.wstr 接线状态：未接线时复现基线缺陷，接线后校验 100% 拦截。 */
  private static boolean probeLegacyWstrWiringState() {
    boolean nulBlocked = probeLegacyEmbeddedNul();
    boolean wrapBlocked = probeLegacyUint16Wrap();
    boolean nullBlocked = probeLegacyNullInput();
    check(
        nulBlocked == wrapBlocked && wrapBlocked == nullBlocked,
        "legacy RoleListBuilder.wstr wiring state must be consistent across all probes");
    return nulBlocked;
  }

  private static boolean probeLegacyEmbeddedNul() {
    try {
      byte[] wire = RoleListBuilder.wstr("A\u0000B");
      check(readU16LE(wire, 0) == 4, "unwired legacy wstr('A\\0B') encodes header=4");
      return false;
    } catch (IllegalArgumentException wired) {
      assertions++;
      return true;
    }
  }

  private static boolean probeLegacyUint16Wrap() {
    try {
      byte[] wire = RoleListBuilder.wstr("A".repeat(65535));
      check(readU16LE(wire, 0) == 0, "unwired legacy wstr(65535) wraps uint16 header to 0");
      check(wire.length == 2 + 65536 * 2, "unwired legacy wstr(65535) writes 131074 bytes");
      return false;
    } catch (IllegalArgumentException wired) {
      assertions++;
      return true;
    }
  }

  private static boolean probeLegacyNullInput() {
    try {
      byte[] wire = RoleListBuilder.wstr(null);
      byte[] expectedNullText = "null\u0000".getBytes(StandardCharsets.UTF_16LE);
      check(readU16LE(wire, 0) == 5, "unwired legacy wstr(null) encodes literal 'null' header=5");
      check(
          Arrays.equals(Arrays.copyOfRange(wire, 2, wire.length), expectedNullText),
          "unwired legacy wstr(null) serializes literal 'null\\0'");
      return false;
    } catch (IllegalArgumentException wired) {
      assertions++;
      return true;
    }
  }

  private static void assertValidEncodingParity(String name) {
    byte[] strictWire = L055_RenameWireGuard.encodeStrictWstr(name);
    byte[] legacyWire = RoleListBuilder.wstr(name);
    int expectedUnits = name.length() + 1;
    check(readU16LE(strictWire, 0) == expectedUnits, "header must equal length+1 for: " + name);
    check(strictWire.length == 2 + expectedUnits * 2, "wire length mismatch for: " + name);
    check(
        strictWire[strictWire.length - 2] == 0 && strictWire[strictWire.length - 1] == 0,
        "missing trailing NUL for: " + name);
    check(
        Arrays.equals(strictWire, legacyWire),
        "encodeStrictWstr must match RoleListBuilder.wstr for: " + name);
    check(
        name.equals(L055_RenameWireGuard.decodeStrictWideStringAt(strictWire, 0)),
        "decodeStrictWideStringAt round-trip mismatch for: " + name);
    Object[] read = L055_RenameWireGuard.readStrictWstr(strictWire, 0);
    check(
        name.equals(read[0]) && ((Integer) read[1]) == strictWire.length,
        "readStrictWstr round-trip mismatch for: " + name);
  }

  private static String randomValidName(Random rng, int length) {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(FUZZ_ALPHABET.charAt(rng.nextInt(FUZZ_ALPHABET.length())));
    }
    return sb.toString();
  }

  private static int readU16LE(byte[] data, int offset) {
    return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}
