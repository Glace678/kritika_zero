// 【模块职责】L055 改名解码与宽字符串回绕防御胶囊的模糊测试与边界回归验证。
// 【上游入口与下游输出】独立 main 入口执行或供 CharacterCreateDeleteFuzzTest 调用 runAll()，验证 L055_RenameWireGuard 对 G2 4 组探针与正向边界的拦截与保真。
// 【线程模型与不变量】无外部 I/O 与全局可变状态，确定性随机种子可重复复现；任何断言失败立即抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整 L055 边界规则后同步更新本测试并运行校验。

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L055_RenameWireGuard;

public final class L055_RenameWireFuzzTest {
  private static int assertions;

  private L055_RenameWireFuzzTest() {}

  public static void main(String[] args) {
    runAll();
    System.out.println(
        "{\"l055RenameWireFuzzAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  public static void runAll() {
    assertions = 0;
    testG2Probe1UnterminatedHero();
    testG2Probe2EmbeddedNulDecode();
    testG2Probe3EmbeddedNulAndNullEncode();
    testG2Probe4Uint16WraparoundAt65535();
    testBoundaryLengthsAndOffsets();
    testSanitizeRejectedAlterationName();
    testValidChineseAndEnglishRoundTripParity();
    testDeterministicFuzzSweep();
  }

  /** G2 Probe 1: 无尾 NUL 的 'Hero' (codeUnits=4, 无 0x00 0x00) 必须被拒绝而非静默截断为 'Her'。 */
  private static void testG2Probe1UnterminatedHero() {
    byte[] payload = "Hero".getBytes(StandardCharsets.UTF_16LE);
    byte[] wire = new byte[2 + payload.length];
    wire[0] = 4;
    wire[1] = 0;
    System.arraycopy(payload, 0, wire, 2, payload.length);

    String decoded = L055_RenameWireGuard.decodeStrictWideStringAt(wire, 0);
    check("".equals(decoded), "G2-1 unterminated 'Hero' must return empty sentinel, not 'Her'");

    Object[] read = L055_RenameWireGuard.readStrictWstr(wire, 0);
    check("".equals(read[0]) && ((Integer) read[1]) == 0,
        "G2-1 readStrictWstr rejects unterminated 'Hero'");
  }

  /** G2 Probe 2: 含内嵌 NUL 的 'A\0B\0' (codeUnits=4) 必须被拦截并返回空串。 */
  private static void testG2Probe2EmbeddedNulDecode() {
    byte[] payload = "A\u0000B\u0000".getBytes(StandardCharsets.UTF_16LE);
    byte[] wire = new byte[2 + payload.length];
    wire[0] = 4;
    wire[1] = 0;
    System.arraycopy(payload, 0, wire, 2, payload.length);

    String decoded = L055_RenameWireGuard.decodeStrictWideStringAt(wire, 0);
    check("".equals(decoded), "G2-2 embedded NUL 'A\\0B\\0' must be rejected");

    Object[] read = L055_RenameWireGuard.readStrictWstr(wire, 0);
    check("".equals(read[0]) && ((Integer) read[1]) == 0,
        "G2-2 readStrictWstr rejects embedded NUL 'A\\0B\\0'");
  }

  /** G2 Probe 3: encodeStrictWstr("A\0B") 与 null 必须抛出 IllegalArgumentException。 */
  private static void testG2Probe3EmbeddedNulAndNullEncode() {
    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr("A\u0000B"),
        "G2-3 encodeStrictWstr rejects embedded NUL");
    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr("\u0000"),
        "G2-3 encodeStrictWstr rejects single NUL");
    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr(null),
        "G2-3 encodeStrictWstr rejects null");
  }

  /** G2 Probe 4: 65535 字符输入必须被拦截，禁止 uint16 长度头回绕为 0。 */
  private static void testG2Probe4Uint16WraparoundAt65535() {
    String overflow65535 = "A".repeat(65535);
    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr(overflow65535),
        "G2-4 65535 chars must throw IllegalArgumentException instead of uint16 wraparound");

    String overflow65536 = "B".repeat(65536);
    expectIllegalArgument(
        () -> L055_RenameWireGuard.encodeStrictWstr(overflow65536),
        "G2-4 65536 chars must throw IllegalArgumentException");
  }

  /** 覆盖 0 字符、65534 上限、负偏移 offset=-1、整型溢出偏移、零码元与截断包。 */
  private static void testBoundaryLengthsAndOffsets() {
    // 0-char empty string
    byte[] emptyWire = L055_RenameWireGuard.encodeStrictWstr("");
    check(Arrays.equals(emptyWire, new byte[] {1, 0, 0, 0}),
        "0-char encode produces [0x01, 0x00, 0x00, 0x00]");
    check("".equals(L055_RenameWireGuard.decodeStrictWideStringAt(emptyWire, 0)),
        "0-char decode produces empty string");
    Object[] emptyRead = L055_RenameWireGuard.readStrictWstr(emptyWire, 0);
    check("".equals(emptyRead[0]) && ((Integer) emptyRead[1]) == 4,
        "0-char readStrictWstr consumes 4 bytes");

    // 65534-char exact max boundary (uint16 header = 65535 = 0xFFFF)
    String max65534 = "K".repeat(L055_RenameWireGuard.MAX_WIDE_STRING_CODE_UNITS);
    byte[] maxWire = L055_RenameWireGuard.encodeStrictWstr(max65534);
    int header = (maxWire[0] & 0xFF) | ((maxWire[1] & 0xFF) << 8);
    check(header == 65535, "65534-char header uint16 == 65535");
    check(maxWire.length == 2 + 65535 * 2, "65534-char total wire length == 131072");
    check(maxWire[maxWire.length - 2] == 0 && maxWire[maxWire.length - 1] == 0,
        "65534-char wire ends with 0x00 0x00");
    check(max65534.equals(L055_RenameWireGuard.decodeStrictWideStringAt(maxWire, 0)),
        "65534-char round-trip decode matches exactly");

    // Negative offset, overflow offset, null body, codeUnits=0, truncated buffer
    byte[] validHero = L055_RenameWireGuard.encodeStrictWstr("Hero");
    check("".equals(L055_RenameWireGuard.decodeStrictWideStringAt(validHero, -1)),
        "offset=-1 returns empty sentinel");
    check("".equals(L055_RenameWireGuard.decodeStrictWideStringAt(validHero, Integer.MAX_VALUE)),
        "offset=MAX_VALUE returns empty sentinel");
    check("".equals(L055_RenameWireGuard.decodeStrictWideStringAt(null, 0)),
        "null body returns empty sentinel");
    check("".equals(L055_RenameWireGuard.decodeStrictWideStringAt(new byte[] {0, 0, 0, 0}, 0)),
        "codeUnits=0 returns empty sentinel");
    check("".equals(L055_RenameWireGuard.decodeStrictWideStringAt(
        Arrays.copyOf(validHero, validHero.length - 1), 0)),
        "truncated buffer returns empty sentinel");

    Object[] negRead = L055_RenameWireGuard.readStrictWstr(validHero, -1);
    check("".equals(negRead[0]) && ((Integer) negRead[1]) == 0,
        "readStrictWstr rejects offset=-1");

    // Non-zero offset (RENAME_WSTRING_OFFSET = 6 in 0x9479)
    byte[] renamePacket = new byte[6 + validHero.length];
    System.arraycopy(validHero, 0, renamePacket, 6, validHero.length);
    check("Hero".equals(L055_RenameWireGuard.decodeStrictWideStringAt(renamePacket, 6)),
        "decode at offset=6 matches rename packet layout");
  }

  /** 验证改名拒绝路径清洗阻断脏输入反射，合法路径保持原样。 */
  private static void testSanitizeRejectedAlterationName() {
    check("".equals(L055_RenameWireGuard.sanitizeRejectedAlterationName("A\u0000B", false)),
        "rejected embedded-NUL name sanitized to empty");
    check("".equals(L055_RenameWireGuard.sanitizeRejectedAlterationName("Bad Name!", false)),
        "rejected invalid name sanitized to empty");
    check("".equals(L055_RenameWireGuard.sanitizeRejectedAlterationName("A".repeat(65535), false)),
        "rejected oversized name sanitized to empty");
    check("".equals(L055_RenameWireGuard.sanitizeRejectedAlterationName(null, false)),
        "rejected null name sanitized to empty");
    check("NewHero01".equals(L055_RenameWireGuard.sanitizeRejectedAlterationName("NewHero01", true)),
        "valid English name preserved");
    check("剑魔02".equals(L055_RenameWireGuard.sanitizeRejectedAlterationName("剑魔02", true)),
        "valid Chinese name preserved");
    check("".equals(L055_RenameWireGuard.sanitizeRejectedAlterationName("A\u0000B", true)),
        "defense-in-depth blocks embedded NUL even if isValid=true");
  }

  /** 正向回归：合法中英文改名编码与 RoleListBuilder.wstr 逐字节一致并可无损回解。 */
  private static void testValidChineseAndEnglishRoundTripParity() {
    List<String> validNames = List.of("NewHero01", "剑魔02", "破晓之刃", "星耀皇冠", "HeroA", "BladeKing");
    for (String name : validNames) {
      byte[] strictWire = L055_RenameWireGuard.encodeStrictWstr(name);
      byte[] legacyWire = RoleListBuilder.wstr(name);
      check(Arrays.equals(strictWire, legacyWire),
          "encodeStrictWstr byte-for-byte matches RoleListBuilder.wstr for: " + name);
      check(name.equals(L055_RenameWireGuard.decodeStrictWideStringAt(strictWire, 0)),
          "decodeStrictWideStringAt round-trips: " + name);
      Object[] read = L055_RenameWireGuard.readStrictWstr(strictWire, 0);
      check(name.equals(read[0]) && ((Integer) read[1]) == strictWire.length,
          "readStrictWstr round-trips with exact length for: " + name);
    }
  }

  /** 确定性模糊扫描：覆盖随机截断、无尾 NUL、内嵌 NUL、随机偏移与合法随机串。 */
  private static void testDeterministicFuzzSweep() {
    Random rng = new Random(2026055L);
    for (int i = 0; i < 200; i++) {
      int len = 1 + rng.nextInt(32);
      byte[] raw = new byte[len];
      rng.nextBytes(raw);
      int offset = rng.nextInt(len + 6) - 3;
      String decoded = L055_RenameWireGuard.decodeStrictWideStringAt(raw, offset);
      check(decoded != null && decoded.indexOf('\u0000') < 0,
          "fuzz decode never returns null or embedded NUL at iter " + i);
      Object[] read = L055_RenameWireGuard.readStrictWstr(raw, offset);
      String readText = (String) read[0];
      int consumed = (Integer) read[1];
      check(readText != null && readText.indexOf('\u0000') < 0 && consumed >= 0,
          "fuzz readStrictWstr maintains invariants at iter " + i);
    }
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
