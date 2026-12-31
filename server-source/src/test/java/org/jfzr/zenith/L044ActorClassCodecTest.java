/* 【模块职责】验证 ActorClassCodec 参数校验、等级上下限、标量锚点防走私与转职/改级回环契约。
 * 【上游入口与下游输出】独立运行无资产回归测试，覆盖 AC-1 至 AC-5 对抗用例与合法角色帧回环。
 * 【线程模型与不变量】纯内存单线程测试；非法输入必须抛出 IllegalArgumentException，合法修改不得破坏原版 44B 标量布局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 ActorClassCodec 或角色帧标量布局后运行本测试与相关协议回归。
 */

package org.jfzr.zenith;

import java.util.Arrays;
import org.jfzr.protocol.ActorClassCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L044ActorClassCodecTest {
  private static final int COLLISION_GROUP_TAG = OpcodeHash.hash16("CollisionGroup");

  private L044ActorClassCodecTest() {}

  public static void main(String[] args) {
    verifyAc1NullBlankAndShortInputs();
    verifyAc2EmbeddedNulAndOversizedClassCode();
    verifyAc3LevelBoundsAndImmutability();
    verifyAc4TrailingSmugglingAndAnchorVerification();
    verifyAc5PromotionAndLevelRoundTrip();
    System.out.println("l044_actor_class_codec: all checks passed");
  }

  private static void verifyAc1NullBlankAndShortInputs() {
    byte[] validFrame = buildActorFrame("Hero", "Guild", 15, "WARRIOR", new byte[0]);
    byte[] literalNullFrame = buildActorFrame("Hero", "Guild", 15, "null", new byte[0]);

    expectIllegalArg("classTypeOffset null payload", () -> ActorClassCodec.classTypeOffset(null, "WARRIOR"));
    expectIllegalArg("classTypeOffset short payload", () -> ActorClassCodec.classTypeOffset(new byte[7], "WARRIOR"));
    expectIllegalArg("classTypeOffset null class", () -> ActorClassCodec.classTypeOffset(literalNullFrame, null));
    expectIllegalArg("classTypeOffset empty class", () -> ActorClassCodec.classTypeOffset(validFrame, ""));
    expectIllegalArg("classTypeOffset blank class", () -> ActorClassCodec.classTypeOffset(validFrame, "   \t"));

    expectIllegalArg(
        "promotedClass null payload with same class short-circuit",
        () -> ActorClassCodec.promotedClass(null, "WARRIOR", "WARRIOR"));
    expectIllegalArg(
        "promotedClass short payload with same class short-circuit",
        () -> ActorClassCodec.promotedClass(new byte[4], "WARRIOR", "WARRIOR"));
    expectIllegalArg(
        "promotedClass null oldClass",
        () -> ActorClassCodec.promotedClass(validFrame, null, "BERSERKER"));
    expectIllegalArg(
        "promotedClass null newClass",
        () -> ActorClassCodec.promotedClass(validFrame, "WARRIOR", null));
    expectIllegalArg(
        "promotedClass blank same class",
        () -> ActorClassCodec.promotedClass(validFrame, "  ", "  "));

    expectIllegalArg("levelOffset null payload", () -> ActorClassCodec.levelOffset(null, "WARRIOR"));
    expectIllegalArg("levelOffset blank class", () -> ActorClassCodec.levelOffset(validFrame, ""));
    expectIllegalArg("withLevel null payload", () -> ActorClassCodec.withLevel(null, "WARRIOR", 10));
    expectIllegalArg("withLevel null class", () -> ActorClassCodec.withLevel(validFrame, null, 10));
  }

  private static void verifyAc2EmbeddedNulAndOversizedClassCode() {
    byte[] validFrame = buildActorFrame("Hero", "Guild", 20, "WARRIOR", new byte[0]);
    String embeddedNul = "WAR\u0000RIOR";
    String exactMaxClass = "A".repeat(64);
    String oversizedClass = "A".repeat(65);

    expectIllegalArg("classTypeOffset embedded NUL", () -> ActorClassCodec.classTypeOffset(validFrame, embeddedNul));
    expectIllegalArg("promotedClass embedded NUL old", () -> ActorClassCodec.promotedClass(validFrame, embeddedNul, "WARRIOR"));
    expectIllegalArg("promotedClass embedded NUL new", () -> ActorClassCodec.promotedClass(validFrame, "WARRIOR", embeddedNul));
    expectIllegalArg("levelOffset embedded NUL", () -> ActorClassCodec.levelOffset(validFrame, embeddedNul));
    expectIllegalArg("withLevel embedded NUL", () -> ActorClassCodec.withLevel(validFrame, embeddedNul, 20));

    expectIllegalArg("classTypeOffset > 64 chars", () -> ActorClassCodec.classTypeOffset(validFrame, oversizedClass));
    expectIllegalArg("promotedClass > 64 chars", () -> ActorClassCodec.promotedClass(validFrame, "WARRIOR", oversizedClass));
    expectIllegalArg("withLevel > 64 chars", () -> ActorClassCodec.withLevel(validFrame, oversizedClass, 20));

    byte[] maxLenFrame = buildActorFrame("Hero", "Guild", 20, exactMaxClass, new byte[0]);
    assertTrue(ActorClassCodec.classTypeOffset(maxLenFrame, exactMaxClass) > 0, "64-char classCode should be accepted");
  }

  private static void verifyAc3LevelBoundsAndImmutability() {
    byte[] original = buildActorFrame("Hero", "Guild", 12, "WARRIOR", new byte[] {1, 2, 3, 4});
    byte[] snapshot = original.clone();

    expectIllegalArg("withLevel 0", () -> ActorClassCodec.withLevel(original, "WARRIOR", 0));
    expectIllegalArg("withLevel -1", () -> ActorClassCodec.withLevel(original, "WARRIOR", -1));
    expectIllegalArg("withLevel Integer.MIN_VALUE", () -> ActorClassCodec.withLevel(original, "WARRIOR", Integer.MIN_VALUE));
    expectIllegalArg("withLevel 101", () -> ActorClassCodec.withLevel(original, "WARRIOR", 101));
    expectIllegalArg("withLevel 999999", () -> ActorClassCodec.withLevel(original, "WARRIOR", 999999));
    expectIllegalArg("withLevel Integer.MAX_VALUE", () -> ActorClassCodec.withLevel(original, "WARRIOR", Integer.MAX_VALUE));

    byte[] minUpdated = ActorClassCodec.withLevel(original, "WARRIOR", 1);
    byte[] maxUpdated = ActorClassCodec.withLevel(original, "WARRIOR", 100);
    int levelOffset = ActorClassCodec.levelOffset(original, "WARRIOR");
    assertEquals(1, readU32(minUpdated, levelOffset), "min level 1 written");
    assertEquals(100, readU32(maxUpdated, levelOffset), "max level 100 written");
    assertTrue(Arrays.equals(snapshot, original), "original payload must remain immutable");
  }

  private static void verifyAc4TrailingSmugglingAndAnchorVerification() {
    byte[] smuggledTail = RoleListBuilder.wstr("WARRIOR");
    byte[] frameWithSmuggledTail = buildActorFrame("Hero", "Guild", 35, "WARRIOR", smuggledTail);
    byte[] cleanFrame = buildActorFrame("Hero", "Guild", 35, "WARRIOR", new byte[0]);

    int expectedClassOffset = ActorClassCodec.classTypeOffset(cleanFrame, "WARRIOR");
    int actualClassOffset = ActorClassCodec.classTypeOffset(frameWithSmuggledTail, "WARRIOR");
    assertEquals(expectedClassOffset, actualClassOffset, "trailing smuggled ClassType must be ignored");

    int levelOffset = ActorClassCodec.levelOffset(frameWithSmuggledTail, "WARRIOR");
    assertEquals(expectedClassOffset - 44, levelOffset, "levelOffset must point to real anchored scalar block");
    assertEquals(35, readU32(frameWithSmuggledTail, levelOffset), "level value at real anchor");

    byte[] onlySmuggledFrame = buildActorFrame("Hero", "Guild", 35, "ROGUE", smuggledTail);
    assertEquals(-1, ActorClassCodec.classTypeOffset(onlySmuggledFrame, "WARRIOR"), "unanchored trailing match must return -1");
    expectIllegalArg("levelOffset rejects unanchored trailing match", () -> ActorClassCodec.levelOffset(onlySmuggledFrame, "WARRIOR"));

    byte[] brokenFlagA = cleanFrame.clone();
    brokenFlagA[expectedClassOffset - 34] = 2;
    assertEquals(-1, ActorClassCodec.classTypeOffset(brokenFlagA, "WARRIOR"), "flag at pos-34 > 1 must fail anchor check");

    byte[] brokenFlagB = cleanFrame.clone();
    brokenFlagB[expectedClassOffset - 17] = 2;
    assertEquals(-1, ActorClassCodec.classTypeOffset(brokenFlagB, "WARRIOR"), "flag at pos-17 > 1 must fail anchor check");

    byte[] brokenTag = cleanFrame.clone();
    brokenTag[expectedClassOffset - 40] ^= 0x01;
    assertEquals(-1, ActorClassCodec.classTypeOffset(brokenTag, "WARRIOR"), "corrupted CollisionGroup tag must fail anchor check");

    byte[] secondAnchoredBlock = buildScalarAndClassTail(40, "WARRIOR");
    byte[] duplicateAnchoredFrame = buildActorFrame("Hero", "Guild", 35, "WARRIOR", secondAnchoredBlock);
    expectIllegalArg(
        "two valid anchored ClassType blocks must throw Ambiguous",
        () -> ActorClassCodec.classTypeOffset(duplicateAnchoredFrame, "WARRIOR"));
  }

  private static void verifyAc5PromotionAndLevelRoundTrip() {
    byte[] smuggledOldClass = RoleListBuilder.wstr("WARRIOR");
    byte[] original = buildActorFrame("Hero", "Guild", 18, "WARRIOR", smuggledOldClass);
    int originalClassOffset = ActorClassCodec.classTypeOffset(original, "WARRIOR");
    int originalLevelOffset = ActorClassCodec.levelOffset(original, "WARRIOR");

    byte[] sameClass = ActorClassCodec.promotedClass(original, "WARRIOR", "WARRIOR");
    assertTrue(sameClass == original, "same-class promotion should return original reference");

    expectIllegalArg(
        "D12 same-class rejects 8B garbage payload",
        () -> ActorClassCodec.promotedClass(new byte[8], "WARRIOR", "WARRIOR"));
    byte[] identityOnlyGarbage =
        new PacketWriter()
            .u64(0x0102030405060708L)
            .bytes(RoleListBuilder.wstr("Hero"))
            .bytes(RoleListBuilder.wstr("Guild"))
            .bytes(new byte[16])
            .toByteArray();
    expectIllegalArg(
        "D12 same-class rejects frame missing 44B scalar anchor",
        () -> ActorClassCodec.promotedClass(identityOnlyGarbage, "WARRIOR", "WARRIOR"));
    byte[] unanchoredSameClass = buildActorFrame("Hero", "Guild", 18, "ROGUE", smuggledOldClass);
    expectIllegalArg(
        "D12 same-class rejects frame without anchored target ClassType",
        () -> ActorClassCodec.promotedClass(unanchoredSameClass, "WARRIOR", "WARRIOR"));

    byte[] promoted = ActorClassCodec.promotedClass(original, "WARRIOR", "BERSERKER");
    assertEquals(originalClassOffset, ActorClassCodec.classTypeOffset(promoted, "BERSERKER"), "promoted ClassType offset preserved");
    assertEquals(-1, ActorClassCodec.classTypeOffset(promoted, "WARRIOR"), "old anchored ClassType replaced while trailing copy ignored");
    assertEquals(originalLevelOffset, ActorClassCodec.levelOffset(promoted, "BERSERKER"), "levelOffset preserved after length-changing promotion");

    byte[] idempotent = ActorClassCodec.promotedClass(promoted, "WARRIOR", "BERSERKER");
    assertTrue(idempotent == promoted, "already-promoted frame should return unchanged");

    byte[] leveled = ActorClassCodec.withLevel(promoted, "BERSERKER", 70);
    int leveledOffset = ActorClassCodec.levelOffset(leveled, "BERSERKER");
    assertEquals(originalLevelOffset, leveledOffset, "levelOffset unchanged after withLevel");
    assertEquals(70, readU32(leveled, leveledOffset), "updated level read back cleanly");
    assertEquals(COLLISION_GROUP_TAG, new PacketReader(leveled, leveledOffset + 4).u16(), "CollisionGroup tag intact");
  }

  private static byte[] buildActorFrame(
      String name, String guild, int level, String classCode, byte[] trailingBytes) {
    PacketWriter writer = new PacketWriter();
    writer.u64(0x0102030405060708L);
    writer.bytes(RoleListBuilder.wstr(name));
    writer.bytes(RoleListBuilder.wstr(guild));
    writer.bytes(buildScalarAndClassTail(level, classCode));
    if (trailingBytes != null && trailingBytes.length > 0) {
      writer.bytes(trailingBytes);
    }
    return writer.toByteArray();
  }

  private static byte[] buildScalarAndClassTail(int level, String classCode) {
    byte[] scalarBlock = new byte[44];
    for (int i = 0; i < 4; i++) {
      scalarBlock[i] = (byte) (level >>> (8 * i));
    }
    scalarBlock[4] = (byte) (COLLISION_GROUP_TAG & 0xFF);
    scalarBlock[5] = (byte) ((COLLISION_GROUP_TAG >>> 8) & 0xFF);
    scalarBlock[10] = 1;
    scalarBlock[27] = 0;

    return new PacketWriter()
        .bytes(scalarBlock)
        .bytes(RoleListBuilder.wstr(classCode))
        .toByteArray();
  }

  private static int readU32(byte[] data, int offset) {
    return (int) new PacketReader(data, offset).u32();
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
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }

  private static void assertEquals(int expected, int actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }

  private static void assertTrue(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError(label);
    }
  }
}
