// 【模块职责】验证 VillageReturnCodec.success 参数契约与 INV-11 边界校验。
// 【上游入口与下游输出】直接调用 VillageReturnCodec.success 并用 PacketReader/QuestCodec 反向解码校验。
// 【线程模型与不变量】无外部依赖纯单测；拒绝空串、超 64 字符、ISO 控制字符及非 u32 时间戳。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持合法边界（0、0xFFFF_FFFF、64 字符）与全量非法样本覆盖。
package org.jfzr.protocol;

public final class VillageReturnCodecTest {
  private VillageReturnCodecTest() {}

  public static void main(String[] args) {
    verifyValidBoundaryRoundTrip();
    verifyRejectInvalidDestination();
    verifyRejectInvalidSector();
    verifyRejectInvalidTimestamp();
    System.out.println("PASS VillageReturnCodecTest INV-11 all assertions verified");
  }

  private static void verifyValidBoundaryRoundTrip() {
    String maxKey = "V".repeat(VillageReturnCodec.MAX_KEY_LENGTH);
    byte[] minFrame = VillageReturnCodec.success("Ep01Village01", "Sector01", 0L);
    verifyDecoded(minFrame, "Ep01Village01", "Sector01", 0L);

    byte[] maxFrame =
        VillageReturnCodec.success(maxKey, maxKey, VillageReturnCodec.MAX_TIMESTAMP_U32);
    verifyDecoded(maxFrame, maxKey, maxKey, VillageReturnCodec.MAX_TIMESTAMP_U32);
  }

  private static void verifyDecoded(
      byte[] body, String expectedVillage, String expectedSector, long expectedTimestamp) {
    PacketReader reader = new PacketReader(body);
    String village = QuestCodec.readString(reader);
    String sector = QuestCodec.readString(reader);
    long timestamp = reader.u32();
    need(expectedVillage.equals(village), "village round-trip mismatch: " + village);
    need(expectedSector.equals(sector), "sector round-trip mismatch: " + sector);
    need(expectedTimestamp == timestamp, "timestamp round-trip mismatch: " + timestamp);
    need(reader.remaining() == 0, "unexpected trailing bytes: " + reader.remaining());
  }

  private static void verifyRejectInvalidDestination() {
    expectIllegal(() -> VillageReturnCodec.success(null, "Sector01", 1L), "null village");
    expectIllegal(() -> VillageReturnCodec.success("", "Sector01", 1L), "empty village");
    expectIllegal(() -> VillageReturnCodec.success("   ", "Sector01", 1L), "blank village");
    expectIllegal(
        () -> VillageReturnCodec.success("A".repeat(65), "Sector01", 1L), "overlong village");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01\0Village", "Sector01", 1L), "NUL in village");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01\nVillage", "Sector01", 1L), "LF in village");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01\rVillage", "Sector01", 1L), "CR in village");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01\u001BVillage", "Sector01", 1L), "ESC in village");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01\u007FVillage", "Sector01", 1L), "DEL in village");
  }

  private static void verifyRejectInvalidSector() {
    expectIllegal(() -> VillageReturnCodec.success("Ep01Village01", null, 1L), "null sector");
    expectIllegal(() -> VillageReturnCodec.success("Ep01Village01", "", 1L), "empty sector");
    expectIllegal(() -> VillageReturnCodec.success("Ep01Village01", " \t ", 1L), "blank sector");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01Village01", "S".repeat(65), 1L), "overlong sector");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01Village01", "Sector\t01", 1L), "TAB in sector");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01Village01", "Sector\u008501", 1L), "NEL in sector");
  }

  private static void verifyRejectInvalidTimestamp() {
    expectIllegal(() -> VillageReturnCodec.success("Ep01Village01", "Sector01", -1L), "negative");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01Village01", "Sector01", Long.MIN_VALUE),
        "Long.MIN_VALUE");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01Village01", "Sector01", 0x1_0000_0000L),
        "u32 overflow +1");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01Village01", "Sector01", System.currentTimeMillis()),
        "epoch millis exceeding u32");
    expectIllegal(
        () -> VillageReturnCodec.success("Ep01Village01", "Sector01", Long.MAX_VALUE),
        "Long.MAX_VALUE");
  }

  private static void expectIllegal(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
