/* 【模块职责】验证 NativeWireCodec 与 ActorInventoryNativeCodec 的空载荷、bool8 双向守卫及 minElementBytes 列表边界校验。
 * 【上游入口与下游输出】独立运行无资产协议回归测试；直接调用 ActorInventoryNativeCodec 编解码并输出通过摘要。
 * 【线程模型与不变量】纯内存单线程测试；非法空载荷、非 0/1 布尔字节和放大容器计数必须在分配或进入子项前抛出 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 NativeWireCodec 或 ActorInventoryNativeCodec 后同步运行本测试与既有协议回归。
 */

package org.jfzr.zenith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.P12ItemWireHelper;

public final class L044ActorInventoryCodecTest {
  private L044ActorInventoryCodecTest() {}

  public static void main(String[] args) {
    verifyNullAndBoundaryInputs();
    verifyBool8StrictValidation();
    verifyMinElementBytesPrecheck();
    verifyAllOpcodesRoundTripAndMinWidths();
    verifyActorBuffDuration30112();
    verifyNativeItemExtendCountsAndRoundTrip();
    verifyNativeItemContainerMinWidthsAndPrecheck();
    verifyWireListWriteElementTypeGuard();
    System.out.println("l044_actor_inventory_codec: all checks passed");
  }

  private static void verifyNullAndBoundaryInputs() {
    expectIllegalArg("AI-4 decode(2300, null)", () -> ActorInventoryNativeCodec.decode(2300, null));
    expectIllegalArg("AI-4 decode(6821, null)", () -> ActorInventoryNativeCodec.decode(6821, null));
    expectIllegalArg(
        "AI-4 decode(43787, null)", () -> ActorInventoryNativeCodec.decode(43787, null));
    expectIllegalArg("AI-4 encode(2300, null)", () -> ActorInventoryNativeCodec.encode(2300, null));
    expectIllegalArg("AI-4 encode(6821, null)", () -> ActorInventoryNativeCodec.encode(6821, null));
    expectIllegalArg(
        "AI-1 unsupported decode opcode",
        () -> ActorInventoryNativeCodec.decode(99999, new byte[0]));
    expectIllegalArg(
        "AI-1 unsupported encode opcode", () -> ActorInventoryNativeCodec.encode(99999, Map.of()));
    expectIllegalArg(
        "AI-2 empty payload 2300", () -> ActorInventoryNativeCodec.decode(2300, new byte[0]));

    byte[] valid2300 =
        ActorInventoryNativeCodec.encode(
            2300, Map.of("EquipTab", "EQUIP", "EquipSlot", 1L, "Durability", 100.0F));
    expectIllegalArg(
        "AI-2 truncated 2300",
        () ->
            ActorInventoryNativeCodec.decode(2300, Arrays.copyOf(valid2300, valid2300.length - 1)));
    byte[] trailing2300 = Arrays.copyOf(valid2300, valid2300.length + 1);
    expectIllegalArg(
        "AI-3 trailing byte 2300", () -> ActorInventoryNativeCodec.decode(2300, trailing2300));
  }

  private static void verifyBool8StrictValidation() {
    byte[] valid6821 = ActorInventoryNativeCodec.skillLevel("SK_SLASH", 3, 1001, 0, true);
    int isLearnSkillOffset = valid6821.length - 3;
    assertEquals(1, valid6821[isLearnSkillOffset] & 0xFF, "IsLearnSkill byte offset");

    for (int badByte : new int[] {0x02, 0x7F, 0xFF}) {
      byte[] mutated = Arrays.copyOf(valid6821, valid6821.length);
      mutated[isLearnSkillOffset] = (byte) badByte;
      IllegalArgumentException ex =
          expectIllegalArg(
              "AI-6 decode 6821 IsLearnSkill=0x" + Integer.toHexString(badByte),
              () -> ActorInventoryNativeCodec.decode(6821, mutated));
      assertContains(ex.getMessage(), "Invalid bool8 IsLearnSkill", "bool8 error message");
    }

    for (long badValue : new long[] {-1L, 2L, 0x7FL, 255L}) {
      Map<String, Object> badMap = skillPacket(List.of(), badValue);
      expectIllegalArg(
          "AI-6 encode 6821 IsLearnSkill=" + badValue,
          () -> ActorInventoryNativeCodec.encode(6821, badMap));
    }

    byte[] valid30112 =
        ActorInventoryNativeCodec.encode(
            30112, Map.of("Items", List.of(Map.of("Value", droppedActor(false)))));
    byte[] badItemExists = Arrays.copyOf(valid30112, valid30112.length);
    badItemExists[badItemExists.length - 1] = 0x02;
    IllegalArgumentException ex =
        expectIllegalArg(
            "AI-6 decode 30112 ItemExists=0x02",
            () -> ActorInventoryNativeCodec.decode(30112, badItemExists));
    assertContains(ex.getMessage(), "Invalid bool8 ItemExists", "ItemExists bool8 message");

    Map<String, Object> badActor = droppedActor(false);
    badActor.put("ItemExists", 2L);
    expectIllegalArg(
        "AI-6 encode 30112 ItemExists=2",
        () ->
            ActorInventoryNativeCodec.encode(
                30112, Map.of("Items", List.of(Map.of("Value", badActor)))));
  }

  private static void verifyMinElementBytesPrecheck() {
    byte[] empty43787 = ActorInventoryNativeCodec.encode(43787, Map.of("Buffs", List.of()));
    byte[] forged43787 = forgeListCountWithPadding(empty43787, 4, 500, 500);
    assertContainerSizeRejected("AI-9 43787 Buffs count=500 with 500B", 43787, forged43787, "Buffs[0]");

    byte[] empty6821 = ActorInventoryNativeCodec.encode(6821, skillPacket(List.of(), 0L));
    byte[] forged6821 = forgeListCountWithPadding(empty6821, 8, 100, 100);
    assertContainerSizeRejected("AI-9 6821 Skills count=100 with 100B", 6821, forged6821, "Skills[0]");

    byte[] empty19427 = ActorInventoryNativeCodec.encode(19427, equipPacket(List.of(), List.of()));
    byte[] forged19427 = forgeListCountWithPadding(empty19427, 16, 100, 100);
    assertContainerSizeRejected(
        "AI-9 19427 EquipInfo count=100 with 100B", 19427, forged19427, "EquipInfo[0]");

    byte[] empty30112 = ActorInventoryNativeCodec.encode(30112, Map.of("Items", List.of()));
    byte[] forged30112 = forgeListCountWithPadding(empty30112, 4, 100, 100);
    assertContainerSizeRejected(
        "AI-9 30112 Items count=100 with 100B", 30112, forged30112, "Items[0]");

    byte[] empty25271 =
        ActorInventoryNativeCodec.encode(
            25271, Map.of("PlayerId", "", "InventoryTab", List.of(), "EquipTab", List.of()));
    byte[] forged25271 = forgeListCountWithPadding(empty25271, 8, 100, 100);
    assertContainerSizeRejected(
        "AI-9 25271 InventoryTab count=100 with 100B", 25271, forged25271, "InventoryTab[0]");
  }

  private static void verifyAllOpcodesRoundTripAndMinWidths() {
    assertRoundTrip(2300, Map.of("EquipTab", "", "EquipSlot", 0L, "Durability", 0.0F));
    assertRoundTrip(2300, Map.of("EquipTab", "EQUIP", "EquipSlot", 7L, "Durability", 88.5F));

    byte[] empty6821 = assertRoundTrip(6821, skillPacket(List.of(), 0L));
    byte[] oneMin6821 =
        assertRoundTrip(6821, skillPacket(List.of(Map.of("Value", minimalSkill())), 1L));
    assertEquals(42, oneMin6821.length - empty6821.length, "6821 Skills minElementBytes");

    byte[] empty43787 = assertRoundTrip(43787, Map.of("Buffs", List.of()));
    byte[] oneMin43787 =
        assertRoundTrip(43787, Map.of("Buffs", List.of(Map.of("Value", sampleBuff()))));
    assertEquals(34, oneMin43787.length - empty43787.length, "43787 Buffs minElementBytes");

    byte[] empty25271 =
        assertRoundTrip(
            25271, Map.of("PlayerId", "", "InventoryTab", List.of(), "EquipTab", List.of()));
    byte[] oneMin25271 =
        assertRoundTrip(
            25271,
            Map.of(
                "PlayerId",
                "",
                "InventoryTab",
                List.of(Map.of("Key", 1L, "Value", 1.5F)),
                "EquipTab",
                List.of()));
    assertEquals(8, oneMin25271.length - empty25271.length, "25271 InventoryTab minElementBytes");

    byte[] empty19427 = assertRoundTrip(19427, equipPacket(List.of(), List.of()));
    byte[] oneMinEquip19427 =
        assertRoundTrip(
            19427,
            equipPacket(
                List.of(Map.of("Key", pair(0L, 0L), "Value", minimalEmptyItem())), List.of()));
    assertEquals(18, oneMinEquip19427.length - empty19427.length, "19427 EquipInfo minElementBytes");
    byte[] oneSub19427 =
        assertRoundTrip(
            19427,
            equipPacket(
                List.of(), List.of(Map.of("Key", pair(1L, 2L), "Value", List.of()))));
    assertEquals(16, oneSub19427.length - empty19427.length, "19427 SubAvatar minElementBytes");

    byte[] empty30112 = assertRoundTrip(30112, Map.of("Items", List.of()));
    byte[] oneMin30112 =
        assertRoundTrip(
            30112, Map.of("Items", List.of(Map.of("Value", droppedActor(false)))));
    assertEquals(127, oneMin30112.length - empty30112.length, "30112 Items minElementBytes");
    assertRoundTrip(30112, Map.of("Items", List.of(Map.of("Value", droppedActor(true)))));

    assertRoundTrip(
        60812,
        Map.of(
            "TabIndex",
            0L,
            "ItemInfo",
            minimalEmptyItem(),
            "SlotIndex",
            2L,
            "DeltaStackCount",
            1L,
            "ChangeReason",
            3L,
            "OldItemId",
            ""));
  }

  private static void verifyActorBuffDuration30112() {
    Map<String, Object> actorWithZero = droppedActorWithBuff(0.0F);
    byte[] zeroBytes = assertRoundTrip(30112, Map.of("Items", List.of(Map.of("Value", actorWithZero))));
    assertRoundTrip(30112, Map.of("Items", List.of(Map.of("Value", droppedActorWithBuff(12.5F)))));

    IllegalArgumentException encodeEx =
        expectIllegalArg(
            "30112 encode negative BuffInstance.Duration",
            () ->
                ActorInventoryNativeCodec.encode(
                    30112, Map.of("Items", List.of(Map.of("Value", droppedActorWithBuff(-0.5F))))));
    assertContains(encodeEx.getMessage(), "Negative Duration", "30112 encode negative duration");

    NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(30112, zeroBytes);
    byte[] forged =
        patchFloatField(zeroBytes, decoded, "Items[0].Value.Buffs.List[0].Value.Duration", -1.0F);
    IllegalArgumentException decodeEx =
        expectIllegalArg(
            "30112 decode negative BuffInstance.Duration",
            () -> ActorInventoryNativeCodec.decode(30112, forged));
    assertContains(decodeEx.getMessage(), "Negative Duration", "30112 decode negative duration");
  }

  private static void verifyNativeItemExtendCountsAndRoundTrip() {
    Map<String, Object> fullItem = fullItemWithExtend(0L, 0L, 0L, 0L, 0L, -1L, -2L, -3L);
    byte[] encoded = assertItemRoundTrip(fullItem);
    NativeWireCodec.Decoded decoded = NativeItemCodec.decode(encoded);
    NativeItemCodec.Parsed parsed = NativeItemCodec.decodePrefix(encoded, 0);
    assertEquals(encoded.length, parsed.end(), "NativeItemCodec full extend decodePrefix");

    for (String field :
        List.of(
            "UnBindCount",
            "ReidentifyCount",
            "EventOptionChangeCount",
            "EnhancePoint",
            "EnhanceRate")) {
      Map<String, Object> badItem = fullItemWithExtend(0L, 0L, 0L, 0L, 0L, 1L, 0L, 0L);
      @SuppressWarnings("unchecked")
      Map<String, Object> extendInfo = (Map<String, Object>) badItem.get("ExtendInfo");
      extendInfo.put(field, -1L);
      IllegalArgumentException encodeEx =
          expectIllegalArg(
              "NativeItemCodec extend encode negative " + field,
              () -> NativeItemCodec.encode(badItem));
      assertContains(encodeEx.getMessage(), "Negative " + field, "extend encode " + field);

      byte[] forged = patchIntField(encoded, decoded, "ExtendInfo." + field, -1);
      IllegalArgumentException decodeEx =
          expectIllegalArg(
              "NativeItemCodec extend decode negative " + field,
              () -> NativeItemCodec.decode(forged));
      assertContains(decodeEx.getMessage(), "Negative " + field, "extend decode " + field);
    }
  }

  private static void verifyNativeItemContainerMinWidthsAndPrecheck() {
    Map<String, Object> baseItem = nonEmptyBaseItem();
    byte[] baseBytes = assertItemRoundTrip(baseItem);
    NativeWireCodec.Decoded baseDecoded = NativeItemCodec.decode(baseBytes);

    NativeWireCodec.Field statusSize = findField(baseDecoded, "Status.size");
    byte[] forgedStatus = forgeListCountWithPadding(baseBytes, statusSize.offset(), 50, 50);
    IllegalArgumentException statusEx =
        expectIllegalArg(
            "NativeItemCodec Status.size=50 with 50B remaining",
            () -> NativeItemCodec.decode(forgedStatus));
    assertContains(statusEx.getMessage(), "Invalid container size", "Status precheck");
    if (statusEx.getMessage().contains("Status[0]")) {
      throw new AssertionError("Status precheck entered element: " + statusEx.getMessage());
    }

    NativeWireCodec.Field incSize = findField(baseDecoded, "IncreaseStatusList.size");
    byte[] forgedEmpty = forgeListCountWithPadding(baseBytes, incSize.offset(), 1, 0);
    IllegalArgumentException emptyDecodeEx =
        expectIllegalArg(
            "NativeItemCodec empty() non-zero count decode",
            () -> NativeItemCodec.decode(forgedEmpty));
    assertContains(
        emptyDecodeEx.getMessage(),
        "Nonempty IncreaseStatusList needs a proven element codec",
        "empty decode");
    if (emptyDecodeEx.getMessage().contains("IncreaseStatusList[0]")) {
      throw new AssertionError("empty() entered element: " + emptyDecodeEx.getMessage());
    }

    Map<String, Object> badEmptyItem = nonEmptyBaseItem();
    badEmptyItem.put("IncreaseStatusList", List.of("invalid"));
    IllegalArgumentException emptyEncodeEx =
        expectIllegalArg(
            "NativeItemCodec empty() non-empty encode", () -> NativeItemCodec.encode(badEmptyItem));
    assertContains(
        emptyEncodeEx.getMessage(),
        "Nonempty IncreaseStatusList needs a proven element codec",
        "empty encode");

    Map<String, Object> withStatus = nonEmptyBaseItem();
    withStatus.put("Status", List.of(Map.of("Key", "", "Value", 1.0F)));
    assertEquals(8, assertItemRoundTrip(withStatus).length - baseBytes.length, "Status min bytes");

    Map<String, Object> withCategory = nonEmptyBaseItem();
    withCategory.put("Categories", List.of(Map.of("Key", "", "Value", "")));
    assertEquals(
        8, assertItemRoundTrip(withCategory).length - baseBytes.length, "Categories min bytes");

    Map<String, Object> withEvent = nonEmptyBaseItem();
    withEvent.put("EventOptions", List.of(Map.of("Value", minimalEventOption())));
    assertEquals(
        41, assertItemRoundTrip(withEvent).length - baseBytes.length, "EventOptions min bytes");

    Map<String, Object> withEnchant = nonEmptyBaseItem();
    withEnchant.put("Enchants", List.of(Map.of("Key", 1L, "Value", minimalEnchantData(List.of()))));
    byte[] enchantBytes = assertItemRoundTrip(withEnchant);
    assertEquals(28, enchantBytes.length - baseBytes.length, "Enchants min bytes");

    Map<String, Object> withEnchantStatus = nonEmptyBaseItem();
    withEnchantStatus.put(
        "Enchants",
        List.of(
            Map.of(
                "Key",
                1L,
                "Value",
                minimalEnchantData(List.of(Map.of("Value", minimalIncreaseStatus()))))));
    assertEquals(
        20,
        assertItemRoundTrip(withEnchantStatus).length - enchantBytes.length,
        "EnchantData.Statuses min bytes");

    Map<String, Object> withDye = nonEmptyBaseItem();
    withDye.put("DyePartColors", List.of(Map.of("Key", 1L, "Value", 2L)));
    assertEquals(
        8, assertItemRoundTrip(withDye).length - baseBytes.length, "DyePartColors min bytes");

    Map<String, Object> withStarEmpty = nonEmptyBaseItem();
    withStarEmpty.put("OptionalFlags", P12ItemWireHelper.FLAG_STAR_ENGRAVE);
    withStarEmpty.put("StarEngraveInfo", Map.of("Level", 1L, "Pieces", List.of()));
    byte[] starEmptyBytes = assertItemRoundTrip(withStarEmpty);

    Map<String, Object> withStarPiece = nonEmptyBaseItem();
    withStarPiece.put("OptionalFlags", P12ItemWireHelper.FLAG_STAR_ENGRAVE);
    withStarPiece.put(
        "StarEngraveInfo",
        Map.of(
            "Level",
            1L,
            "Pieces",
            List.of(Map.of("Key", 0L, "Value", Map.of("Active", 1L, "AttemptCount", 2L)))));
    assertEquals(
        13,
        assertItemRoundTrip(withStarPiece).length - starEmptyBytes.length,
        "StarEngraveInfo.Pieces min bytes");
  }

  private static void verifyWireListWriteElementTypeGuard() {
    IllegalArgumentException nonMapEx =
        expectIllegalArg(
            "Wire.list write non-Map element",
            () -> ActorInventoryNativeCodec.encode(43787, Map.of("Buffs", List.of("not-a-map"))));
    assertContains(nonMapEx.getMessage(), "Expected object element in Buffs", "non-Map message");

    List<Object> nullList = new ArrayList<>();
    nullList.add(null);
    IllegalArgumentException nullEx =
        expectIllegalArg(
            "Wire.list write null element",
            () -> ActorInventoryNativeCodec.encode(43787, Map.of("Buffs", nullList)));
    assertContains(nullEx.getMessage(), "Expected object element in Buffs", "null element message");

    Map<String, Object> badStatusItem = nonEmptyBaseItem();
    badStatusItem.put("Status", List.of(123));
    IllegalArgumentException itemNonMapEx =
        expectIllegalArg(
            "NativeItemCodec Wire.list write non-Map element",
            () -> NativeItemCodec.encode(badStatusItem));
    assertContains(
        itemNonMapEx.getMessage(), "Expected object element in Status", "item non-Map message");
  }

  private static byte[] assertItemRoundTrip(Map<String, Object> item) {
    byte[] encoded = NativeItemCodec.encode(item);
    NativeWireCodec.Decoded decoded = NativeItemCodec.decode(encoded);
    byte[] reencoded = NativeItemCodec.encode(decoded.values());
    if (!Arrays.equals(encoded, reencoded)) {
      throw new AssertionError("NativeItemCodec round-trip byte mismatch");
    }
    return encoded;
  }

  private static Map<String, Object> droppedActorWithBuff(float duration) {
    Map<String, Object> buff = new LinkedHashMap<>();
    buff.put("BuffId", "BUFF_TEST");
    buff.put("Level", 1L);
    buff.put("Serial", 2L);
    buff.put("CasterSerial", 3L);
    buff.put("CasterOwnerSerial", 4L);
    buff.put("TargetSerial", 5L);
    buff.put("EndTime", 0L);
    buff.put("Duration", duration);
    buff.put("RandomSeed", 7L);
    Map<String, Object> actor = droppedActor(false);
    actor.put("Buffs", Map.of("List", List.of(Map.of("Value", buff)), "NextSerial", 2L));
    return actor;
  }

  private static Map<String, Object> nonEmptyBaseItem() {
    return new LinkedHashMap<>(
        NativeItemCodec.basic(
            ItemHash.of("L044_ITEM_GUARD"),
            1001L,
            1,
            "COMMON",
            10.0F,
            10.0F,
            Map.of(),
            0L,
            0L,
            List.of()));
  }

  private static Map<String, Object> fullItemWithExtend(
      long unbindCount,
      long reidentifyCount,
      long eventOptionChangeCount,
      long enhancePoint,
      long enhanceRate,
      long version,
      long addBonusLevel,
      long rebalanceVersion) {
    Map<String, Object> item = nonEmptyBaseItem();
    item.put("OptionalFlags", P12ItemWireHelper.FLAG_EXTEND);
    Map<String, Object> extend = new LinkedHashMap<>();
    extend.put("Flags", 1L | 2L | 4L | 8L | 128L | 131072L | 524288L);
    extend.put("Version", version);
    extend.put("UnBindCount", unbindCount);
    extend.put("ReidentifyCount", reidentifyCount);
    extend.put("EventOptionChangeCount", eventOptionChangeCount);
    extend.put("AddBonusLevel", addBonusLevel);
    extend.put("RebalanceVersion", rebalanceVersion);
    extend.put("EnhancePoint", enhancePoint);
    extend.put("EnhanceRate", enhanceRate);
    item.put("ExtendInfo", extend);
    return item;
  }

  private static Map<String, Object> minimalEventOption() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("Hash", 0L);
    map.put("SkillId", "");
    map.put("SkillLevel", 0L);
    map.put("Params", List.of());
    map.put("ParentType", "");
    map.put("Serial", 0L);
    map.put("UseInPvp", 0L);
    map.put("AbilityEffect", "");
    map.put("AbilityIncreaseValue", 0.0F);
    return map;
  }

  private static Map<String, Object> minimalIncreaseStatus() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("Id", "");
    map.put("IncreaseType", "");
    map.put("Value", 0.0F);
    map.put("RelativeRate", 0.0F);
    return map;
  }

  private static Map<String, Object> minimalEnchantData(List<Map<String, Object>> statuses) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("Id", "");
    map.put("Statuses", statuses);
    map.put("EventOptions", List.of());
    return map;
  }

  private static NativeWireCodec.Field findField(NativeWireCodec.Decoded decoded, String name) {
    for (NativeWireCodec.Field field : decoded.fields()) {
      if (field.name().equals(name)) {
        return field;
      }
    }
    throw new AssertionError("Missing wire field " + name);
  }

  private static byte[] patchFloatField(
      byte[] source, NativeWireCodec.Decoded decoded, String name, float value) {
    NativeWireCodec.Field field = findField(decoded, name);
    byte[] copy = source.clone();
    ByteBuffer.wrap(copy, field.offset(), 4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value);
    return copy;
  }

  private static byte[] patchIntField(
      byte[] source, NativeWireCodec.Decoded decoded, String name, int value) {
    NativeWireCodec.Field field = findField(decoded, name);
    byte[] copy = source.clone();
    ByteBuffer.wrap(copy, field.offset(), 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value);
    return copy;
  }

  private static byte[] assertRoundTrip(int opcode, Map<String, Object> input) {
    byte[] encoded = ActorInventoryNativeCodec.encode(opcode, input);
    NativeWireCodec.Decoded decoded = ActorInventoryNativeCodec.decode(opcode, encoded);
    byte[] reencoded = ActorInventoryNativeCodec.encode(opcode, decoded.values());
    if (!Arrays.equals(encoded, reencoded)) {
      throw new AssertionError("Round-trip byte mismatch for opcode " + opcode);
    }
    return encoded;
  }

  private static void assertContainerSizeRejected(
      String label, int opcode, byte[] forgedPayload, String forbiddenToken) {
    IllegalArgumentException ex =
        expectIllegalArg(label, () -> ActorInventoryNativeCodec.decode(opcode, forgedPayload));
    assertContains(ex.getMessage(), "Invalid container size", label);
    if (ex.getMessage() != null && ex.getMessage().contains(forbiddenToken)) {
      throw new AssertionError(label + " unexpectedly entered element: " + ex.getMessage());
    }
  }

  private static byte[] forgeListCountWithPadding(
      byte[] baseEmptyPacket, int countOffset, int count, int trailingBytes) {
    byte[] forged = new byte[countOffset + 4 + trailingBytes];
    System.arraycopy(baseEmptyPacket, 0, forged, 0, countOffset);
    forged[countOffset] = (byte) (count & 0xFF);
    forged[countOffset + 1] = (byte) ((count >>> 8) & 0xFF);
    forged[countOffset + 2] = (byte) ((count >>> 16) & 0xFF);
    forged[countOffset + 3] = (byte) ((count >>> 24) & 0xFF);
    return forged;
  }

  private static Map<String, Object> skillPacket(
      List<Map<String, Object>> skills, long isLearnSkill) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("ActorSerial", 1L);
    map.put("Skills", skills);
    map.put("RemovedEventOptionSerials", List.of());
    map.put("IsLearnSkill", isLearnSkill);
    map.put("SkillTabIndex", 0L);
    return map;
  }

  private static Map<String, Object> minimalSkill() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("Id", "");
    map.put("Level", 0L);
    map.put("EventOptions", List.of());
    map.put("BonusPoint", 0L);
    map.put("OidSkill", 0L);
    map.put("BonusCooldown", 0.0F);
    map.put("CatalapisConsumeCount", 0L);
    map.put("UseOverClockPoint", 0L);
    return map;
  }

  private static Map<String, Object> sampleBuff() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("Serial", 1L);
    map.put("TargetSerial", 2L);
    map.put("CasterSerial", 3L);
    map.put("CasterOwnerSerial", 4L);
    map.put("Hash", 5L);
    map.put("Level", 1L);
    map.put("Duration", 10.0F);
    map.put("RandomSeed", 99L);
    return map;
  }

  private static Map<String, Object> equipPacket(
      List<Map<String, Object>> equipInfo, List<Map<String, Object>> oldSubAvatars) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("PlayerId", "");
    map.put("Serial", 1L);
    map.put("EquipmentChangeType", "");
    map.put("EquipInfo", equipInfo);
    map.put("OldSubAvatarSlots", oldSubAvatars);
    map.put("NewSubAvatarSlots", List.of());
    map.put("AvatarSetVisualEffectInfos", List.of());
    return map;
  }

  private static Map<String, Object> pair(long tab, long slot) {
    return Map.of("Tab", tab, "Slot", slot);
  }

  private static Map<String, Object> minimalEmptyItem() {
    return NativeItemCodec.basic(0, 0L, 0, "", 0.0F, 0.0F, Map.of(), 0L, 0L, List.of());
  }

  private static Map<String, Object> droppedActor(boolean itemExists) {
    Map<String, Object> vec = Map.of("X", 0.0F, "Y", 0.0F, "Z", 0.0F);
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("Serial", 1L);
    map.put("ActionListId", "");
    map.put("ActorId", "");
    map.put("Position", vec);
    map.put("Direction", vec);
    map.put("Scale", vec);
    map.put("ObjectType", 0L);
    map.put("Buffs", Map.of("List", List.of(), "NextSerial", 1L));
    map.put("DefaultActionId", "");
    map.put("RandomSeed", 0L);
    map.put("Team", "");
    map.put("Level", 1L);
    map.put("CollisionGroup", 0L);
    map.put("IsControllable", 0L);
    map.put("Hp", 100L);
    map.put("MaxHp", 100L);
    map.put("IsDead", 0L);
    map.put("Mp", 50L);
    map.put("MaxMp", 50L);
    map.put("ItemExists", itemExists ? 1L : 0L);
    if (itemExists) {
      map.put("OwnerSerial", 7L);
      map.put("ItemInstance", minimalEmptyItem());
      map.put("DropNpcRankType", 1L);
    }
    return map;
  }

  private static IllegalArgumentException expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return expected;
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

  private static void assertContains(String actual, String expectedSub, String label) {
    if (actual == null || !actual.contains(expectedSub)) {
      throw new AssertionError(label + ": expected message containing '" + expectedSub + "', got '" + actual + "'");
    }
  }
}
