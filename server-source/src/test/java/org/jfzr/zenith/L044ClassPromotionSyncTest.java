/* 【模块职责】验证 ClassPromotionSync 的 0x2465 编解码校验、publish 参数守卫与死重载清理。
 * 【上游入口与下游输出】独立运行无数据库协议回归，直接调用 ClassPromotionSync.classChanged/decodeClassChanged/publish/parseSkillTabIndex。
 * 【线程模型与不变量】纯内存单线程测试；保持原版 0x2465 线缆字节序不变并严拒截断、尾字节走私与非法字段。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 ClassPromotionSync 后同步运行本测试与 PromotionQuickSlotAndSkillSyncRegression。
 */

package org.jfzr.zenith;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.protocol.ClassPromotionSync;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L044ClassPromotionSyncTest {
  private L044ClassPromotionSyncTest() {}

  public static void main(String[] args) {
    verifyCpm1NullAndBlankRejected();
    verifyCpm2EmbeddedNulRejected();
    verifyCpm3LengthLimitAndUtf16Accepted();
    verifyCpm4SameClassSelfPromotionRejected();
    verifyCpm5PublishGuardsAndDeadOverloadRemoved();
    verifyWireLayoutAndRoundTrip();
    verifyTruncatedAndTrailingBytesRejected();
    verifyCorruptedWireFieldsRejected();
    System.out.println("PASS L044ClassPromotionSyncTest: CPm-1..CPm-5 and 0x2465 wire round-trip all passed");
  }

  private static void verifyCpm1NullAndBlankRejected() {
    expectIllegalArg("CPm-1 null characterName", () -> ClassPromotionSync.classChanged(null, "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-1 empty characterName", () -> ClassPromotionSync.classChanged("", "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-1 blank characterName", () -> ClassPromotionSync.classChanged("   ", "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-1 null oldClass", () -> ClassPromotionSync.classChanged("浮生如梦彡", null, "WARRIOR_ADV"));
    expectIllegalArg("CPm-1 blank oldClass", () -> ClassPromotionSync.classChanged("浮生如梦彡", " \t ", "WARRIOR_ADV"));
    expectIllegalArg("CPm-1 null newClass", () -> ClassPromotionSync.classChanged("浮生如梦彡", "WARRIOR", null));
    expectIllegalArg("CPm-1 blank newClass", () -> ClassPromotionSync.classChanged("浮生如梦彡", "WARRIOR", "  "));
    expectIllegalArg("CPm-1 whitespace in oldClass", () -> ClassPromotionSync.classChanged("Hero", "WAR RIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-1 whitespace in newClass", () -> ClassPromotionSync.classChanged("Hero", "WARRIOR", "WARRIOR ADV"));
  }

  private static void verifyCpm2EmbeddedNulRejected() {
    expectIllegalArg("CPm-2 NUL in characterName", () -> ClassPromotionSync.classChanged("Hero\u0000Tail", "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-2 single NUL characterName", () -> ClassPromotionSync.classChanged("\u0000", "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-2 NUL in oldClass", () -> ClassPromotionSync.classChanged("Hero", "WAR\u0000RIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-2 NUL in newClass", () -> ClassPromotionSync.classChanged("Hero", "WARRIOR", "WARRIOR\u0000ADV"));
  }

  private static void verifyCpm3LengthLimitAndUtf16Accepted() {
    String overLimitName = "剑".repeat(ClassPromotionSync.MAX_CHARACTER_NAME_CHARS + 1);
    String wraparoundName = "A".repeat(32767);
    String wraparoundU16 = "A".repeat(65536);
    String overLimitClass = "C".repeat(ClassPromotionSync.MAX_CLASS_ID_CHARS + 1);
    expectIllegalArg("CPm-3 characterName > max", () -> ClassPromotionSync.classChanged(overLimitName, "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-3 characterName 32767", () -> ClassPromotionSync.classChanged(wraparoundName, "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-3 characterName 65536 u16 wrap", () -> ClassPromotionSync.classChanged(wraparoundU16, "WARRIOR", "WARRIOR_ADV"));
    expectIllegalArg("CPm-3 oldClass > max", () -> ClassPromotionSync.classChanged("Hero", overLimitClass, "WARRIOR_ADV"));
    expectIllegalArg("CPm-3 newClass > max", () -> ClassPromotionSync.classChanged("Hero", "WARRIOR", overLimitClass));

    String exactMaxChinese = "梦".repeat(ClassPromotionSync.MAX_CHARACTER_NAME_CHARS);
    byte[] encoded = ClassPromotionSync.classChanged(exactMaxChinese, "WARRIOR", "WARRIOR_ADV");
    ClassPromotionSync.ClassChangedPayload decoded = ClassPromotionSync.decodeClassChanged(encoded);
    require(exactMaxChinese.equals(decoded.characterName()), "Exact max UTF-16 Chinese name must round-trip");
  }

  private static void verifyCpm4SameClassSelfPromotionRejected() {
    expectIllegalArg("CPm-4 same class self-promotion", () -> ClassPromotionSync.classChanged("浮生如梦彡", "WARRIOR", "WARRIOR"));
  }

  private static void verifyCpm5PublishGuardsAndDeadOverloadRemoved() {
    ClassPromotionSync.publish(null, null, null);
    expectIllegalArg("CPm-5 negative oldSp", () -> ClassPromotionSync.publish(null, null, change("WARRIOR", "WARRIOR_ADV", 1, 2, -1, 10)));
    expectIllegalArg("CPm-5 negative newSp", () -> ClassPromotionSync.publish(null, null, change("WARRIOR", "WARRIOR_ADV", 1, 2, 10, -1)));
    expectIllegalArg("CPm-5 same oldType and newType", () -> ClassPromotionSync.publish(null, null, change("WARRIOR", "WARRIOR_ADV", 1, 1, 10, 12)));
    expectIllegalArg("CPm-5 same oldClass and newClass", () -> ClassPromotionSync.publish(null, null, change("WARRIOR", "WARRIOR", 1, 2, 10, 12)));

    require(ClassPromotionSync.parseSkillTabIndex("0") == 0, "skillTabIndex 0 valid");
    require(ClassPromotionSync.parseSkillTabIndex("65535") == 65535, "skillTabIndex 65535 valid");
    expectIllegalArg("CPm-5 negative skillTabIndex", () -> ClassPromotionSync.parseSkillTabIndex("-1"));
    expectIllegalArg("CPm-5 overflow skillTabIndex", () -> ClassPromotionSync.parseSkillTabIndex("65536"));
    expectIllegalArg("CPm-5 blank skillTabIndex", () -> ClassPromotionSync.parseSkillTabIndex(" "));
    expectIllegalArg("CPm-5 non-numeric skillTabIndex", () -> ClassPromotionSync.parseSkillTabIndex("abc"));

    try {
      ClassPromotionSync.class.getDeclaredMethod(
          "skillLevel", byte[].class, String.class, int.class, int.class, int.class);
      throw new AssertionError("Dead overload skillLevel(byte[], String, int, int, int) must be removed");
    } catch (NoSuchMethodException expected) {
      // Confirmed removed.
    }
  }

  private static void verifyWireLayoutAndRoundTrip() {
    String[] names = {"Hero01", "浮生如梦彡", "风行者_Alpha"};
    for (String name : names) {
      byte[] encoded = ClassPromotionSync.classChanged(name, "WARRIOR", "WARRIOR_ADV");
      byte[] expected =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr(name))
              .u32(8L)
              .bytes(RoleListBuilder.wstr("WARRIOR_ADV"))
              .bytes(RoleListBuilder.wstr("WARRIOR"))
              .u32(0L)
              .toByteArray();
      require(Arrays.equals(expected, encoded), "0x2465 wire byte order must match original layout for " + name);

      ClassPromotionSync.ClassChangedPayload decoded = ClassPromotionSync.decodeClassChanged(encoded);
      require(name.equals(decoded.characterName()), "Decoded characterName mismatch");
      require("WARRIOR".equals(decoded.oldClass()), "Decoded oldClass mismatch");
      require("WARRIOR_ADV".equals(decoded.newClass()), "Decoded newClass mismatch");

      byte[] reencoded =
          ClassPromotionSync.classChanged(decoded.characterName(), decoded.oldClass(), decoded.newClass());
      require(Arrays.equals(encoded, reencoded), "Round-trip re-encoded bytes must equal original bytes");
    }
  }

  private static void verifyTruncatedAndTrailingBytesRejected() {
    byte[] valid = ClassPromotionSync.classChanged("浮生如梦彡", "WARRIOR", "WARRIOR_ADV");
    expectIllegalArg("null payload", () -> ClassPromotionSync.decodeClassChanged(null));
    for (int len = 0; len < valid.length; len++) {
      byte[] truncated = Arrays.copyOf(valid, len);
      int cutLen = len;
      expectIllegalArg("truncated 0x2465 at len=" + cutLen, () -> ClassPromotionSync.decodeClassChanged(truncated));
    }

    byte[] withOneTrailingByte = Arrays.copyOf(valid, valid.length + 1);
    expectIllegalArg("1 trailing byte smuggling", () -> ClassPromotionSync.decodeClassChanged(withOneTrailingByte));

    byte[] withFourTrailingBytes = Arrays.copyOf(valid, valid.length + 4);
    withFourTrailingBytes[valid.length] = 0x7F;
    expectIllegalArg("4 trailing bytes smuggling", () -> ClassPromotionSync.decodeClassChanged(withFourTrailingBytes));
  }

  private static void verifyCorruptedWireFieldsRejected() {
    byte[] badMarker =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("Hero"))
            .u32(9L)
            .bytes(RoleListBuilder.wstr("WARRIOR_ADV"))
            .bytes(RoleListBuilder.wstr("WARRIOR"))
            .u32(0L)
            .toByteArray();
    expectIllegalArg("wrong marker u32=9", () -> ClassPromotionSync.decodeClassChanged(badMarker));

    byte[] badTrailer =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("Hero"))
            .u32(8L)
            .bytes(RoleListBuilder.wstr("WARRIOR_ADV"))
            .bytes(RoleListBuilder.wstr("WARRIOR"))
            .u32(1L)
            .toByteArray();
    expectIllegalArg("wrong trailer u32=1", () -> ClassPromotionSync.decodeClassChanged(badTrailer));

    byte[] sameClassWire =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("Hero"))
            .u32(8L)
            .bytes(RoleListBuilder.wstr("WARRIOR"))
            .bytes(RoleListBuilder.wstr("WARRIOR"))
            .u32(0L)
            .toByteArray();
    expectIllegalArg("same class in wire bytes", () -> ClassPromotionSync.decodeClassChanged(sameClassWire));

    byte[] missingTrailingNul =
        new PacketWriter()
            .u16(4)
            .bytes("Hero".getBytes(StandardCharsets.UTF_16LE))
            .u32(8L)
            .bytes(RoleListBuilder.wstr("WARRIOR_ADV"))
            .bytes(RoleListBuilder.wstr("WARRIOR"))
            .u32(0L)
            .toByteArray();
    expectIllegalArg("missing trailing NUL in wstr", () -> ClassPromotionSync.decodeClassChanged(missingTrailingNul));

    byte[] embeddedNulWire =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("He\u0000ro"))
            .u32(8L)
            .bytes(RoleListBuilder.wstr("WARRIOR_ADV"))
            .bytes(RoleListBuilder.wstr("WARRIOR"))
            .u32(0L)
            .toByteArray();
    expectIllegalArg("embedded NUL in wire wstr", () -> ClassPromotionSync.decodeClassChanged(embeddedNulWire));
  }

  private static CharacterPromotionDao.Change change(
      String oldClass, String newClass, int oldType, int newType, int oldSp, int newSp) {
    return new CharacterPromotionDao.Change(
        oldClass, newClass, oldType, newType, List.of(), List.of(), List.of(), oldSp, newSp);
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
