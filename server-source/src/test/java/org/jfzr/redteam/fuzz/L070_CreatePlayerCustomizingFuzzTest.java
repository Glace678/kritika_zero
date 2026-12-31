/* 【模块职责】实弹红队压测套件，验证 L070 创角自定义外观与性别防线对 V-C2 攻击载荷及边界输入的拦截与合法放行。
 * 【上游入口与下游输出】直接通过 java main 运行；调用 PlayerManagement、RoleOtherPlayerNativeCodec、AppearanceCatalog 与 L070_CreatePlayerCustomizingGuard。
 * 【线程模型与不变量】纯内存单线程自测，不落盘数据库、不修改服务端文件；任何断言失败立即抛出 AssertionError 并返回非零退出码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更校验规则后同步增补对应正反向二进制用例并复跑本测试。
 */

package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.redteam.guards.L070_CreatePlayerCustomizingGuard;

public final class L070_CreatePlayerCustomizingFuzzTest {
  private static final int CUSTOMIZING_LIST_TAG = 14652;
  private static final String TEST_CHAR_NAME = "L070Hero";
  private static int passedAssertions = 0;

  private record PartSpec(String partType, int meshIndex, int color1Index, int color2Index) {}

  private L070_CreatePlayerCustomizingFuzzTest() {}

  public static void main(String[] args) {
    testVc2CompositeExploitPayload();
    testNegativeByteIndicesRejected();
    testOutOfBoundsPositiveColorIndexRejected();
    testInvalidSkinIndicesRejected();
    testInvalidGenderBytesRejected();
    testDuplicateAndOversizedPartsRejected();
    testInvalidClassTypeRejected();
    testClampPersistedIndexAndCatalogBound();
    testValidCreatePayloadsPass();
    testOtherPlayerWireFrameChecks();
    System.out.println(
        "[L070_CreatePlayerCustomizingFuzzTest] PASS: 全部 "
            + passedAssertions
            + " 项实弹压测与正向回归断言通过");
  }

  private static void testVc2CompositeExploitPayload() {
    byte[] payload =
        buildCreatePlayerPayload(
            TEST_CHAR_NAME,
            2,
            1,
            List.of(new PartSpec("HEAD", -1, -128, 127)),
            -999999);
    String name = PlayerManagement.readLeadingWString(payload);
    int classType = PlayerManagement.parseClassType(payload, name);
    int parsedGender = PlayerManagement.parsePlayerGender(payload, name);
    PlayerManagement.Customizing parsed = PlayerManagement.parseCustomizing(payload, name);

    assertTrue(TEST_CHAR_NAME.equals(name), "V-C2 角色名解析应一致");
    assertTrue(classType == 1, "V-C2 职业应解析为 1");
    assertTrue(parsedGender == 0, "V-C2 非法性别字节 2 经现网解析返回 0");
    assertTrue(parsed != null, "V-C2 载荷证实可穿透现网 parseCustomizing");
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.verifyGender(parsedGender),
        "防线必须拦截 parsedGender == 0");
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(classType, parsedGender, parsed),
        "防线必须拦截 V-C2 组合攻击载荷");
  }

  private static void testNegativeByteIndicesRejected() {
    int[][] negativeCases = {
      {-1, 0, 0},
      {0, -128, 0},
      {0, 0, -1},
      {-128, -1, -2}
    };
    for (int[] triple : negativeCases) {
      byte[] payload =
          buildCreatePlayerPayload(
              TEST_CHAR_NAME,
              0,
              1,
              List.of(new PartSpec("HEAD", triple[0], triple[1], triple[2])),
              0);
      PlayerManagement.Customizing parsed =
          PlayerManagement.parseCustomizing(payload, TEST_CHAR_NAME);
      int gender = PlayerManagement.parsePlayerGender(payload, TEST_CHAR_NAME);
      assertTrue(parsed != null, "负字节用例应先被现网解析器读出以复现漏洞");
      assertTrue(
          !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(1, gender, parsed),
          "负字节索引必须被防线拦截");
    }
  }

  private static void testOutOfBoundsPositiveColorIndexRejected() {
    byte[] color2Overflow =
        buildCreatePlayerPayload(
            TEST_CHAR_NAME, 0, 1, List.of(new PartSpec("UPPER", 0, 0, 127)), 0);
    PlayerManagement.Customizing parsedOverflow =
        PlayerManagement.parseCustomizing(color2Overflow, TEST_CHAR_NAME);
    assertTrue(parsedOverflow != null, "SelectedPart2ColorIndex=127 应先通过现网解析");
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(1, 1, parsedOverflow),
        "越界 SelectedPart2ColorIndex=127 必须被默认上界拦截");
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.verifyCustomizing(1, parsedOverflow, 63, 63, 31),
        "显式上界 63 必须拦截 SelectedPart2ColorIndex=127");
  }

  private static void testInvalidSkinIndicesRejected() {
    int[] badSkins = {-999999, -1, Integer.MAX_VALUE, L070_CreatePlayerCustomizingGuard.DEFAULT_MAX_SKIN_INDEX + 1};
    for (int skin : badSkins) {
      byte[] payload =
          buildCreatePlayerPayload(
              TEST_CHAR_NAME, 1, 2, List.of(new PartSpec("FACE", 1, 2, 3)), skin);
      PlayerManagement.Customizing parsed =
          PlayerManagement.parseCustomizing(payload, TEST_CHAR_NAME);
      int gender = PlayerManagement.parsePlayerGender(payload, TEST_CHAR_NAME);
      assertTrue(parsed != null && gender == 2, "非法肤色用例性别与结构应先解析完成");
      assertTrue(
          !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(2, gender, parsed),
          "非法肤色索引 " + skin + " 必须被防线拦截");
    }
  }

  private static void testInvalidGenderBytesRejected() {
    int[] badRawGenders = {2, 255, -1, 1024};
    for (int rawGender : badRawGenders) {
      byte[] payload =
          buildCreatePlayerPayload(
              TEST_CHAR_NAME, rawGender, 1, validSevenParts(), 0);
      int parsedGender = PlayerManagement.parsePlayerGender(payload, TEST_CHAR_NAME);
      PlayerManagement.Customizing parsed =
          PlayerManagement.parseCustomizing(payload, TEST_CHAR_NAME);
      assertTrue(parsedGender == 0, "非法性别原始值 " + rawGender + " 应映射为 0");
      assertTrue(
          !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(1, parsedGender, parsed),
          "非法性别原始值 " + rawGender + " 必须被防线拦截");
    }
    assertTrue(!L070_CreatePlayerCustomizingGuard.verifyGender(0), "verifyGender(0) 必须返回 false");
    assertTrue(!L070_CreatePlayerCustomizingGuard.verifyGender(-1), "verifyGender(-1) 必须返回 false");
    assertTrue(!L070_CreatePlayerCustomizingGuard.verifyGender(3), "verifyGender(3) 必须返回 false");
  }

  private static void testDuplicateAndOversizedPartsRejected() {
    byte[] dupPayload =
        buildCreatePlayerPayload(
            TEST_CHAR_NAME,
            0,
            1,
            List.of(new PartSpec("HEAD", 0, 0, 0), new PartSpec("HEAD", 1, 1, 1)),
            0);
    assertTrue(
        PlayerManagement.parseCustomizing(dupPayload, TEST_CHAR_NAME) == null,
        "重复 PartType 应被解析器拒绝");

    List<PartSpec> eightParts = new ArrayList<>(validSevenParts());
    eightParts.add(new PartSpec("HEAD", 0, 0, 0));
    byte[] oversizedPayload =
        buildCreatePlayerPayload(TEST_CHAR_NAME, 0, 1, eightParts, 0);
    assertTrue(
        PlayerManagement.parseCustomizing(oversizedPayload, TEST_CHAR_NAME) == null,
        "超长部件列表(8 项)应被解析器拒绝");

    Map<String, Object> validHead =
        Map.of(
            "PartType",
            "HEAD",
            "SelectedMeshInfoIndex",
            0L,
            "SelectedPart1ColorIndex",
            0L,
            "SelectedPart2ColorIndex",
            0L);
    PlayerManagement.Customizing directDup =
        new PlayerManagement.Customizing(List.of(validHead, validHead), 0);
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(1, 1, directDup),
        "直接构造的重复部件 Customizing 必须被防线拦截");

    List<Map<String, Object>> directOversized = new ArrayList<>();
    for (int i = 0; i < PlayerManagement.APPEARANCE_SLOTS.length + 1; i++) {
      directOversized.add(validHead);
    }
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(
            1, 1, new PlayerManagement.Customizing(directOversized, 0)),
        "直接构造的超长部件 Customizing 必须被防线拦截");
  }

  private static void testInvalidClassTypeRejected() {
    byte[] payload = buildCreatePlayerPayload(TEST_CHAR_NAME, 0, 1, validSevenParts(), 0);
    PlayerManagement.Customizing parsed =
        PlayerManagement.parseCustomizing(payload, TEST_CHAR_NAME);
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(0, 1, parsed),
        "classType=0 必须被拦截");
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(-1, 1, parsed),
        "classType=-1 必须被拦截");
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.isValidCreateRequest(
            PlayerManagement.MAX_CLASS_TYPE + 1, 1, parsed),
        "超过 MAX_CLASS_TYPE 的职业必须被拦截");
  }

  private static void testClampPersistedIndexAndCatalogBound() {
    assertTrue(L070_CreatePlayerCustomizingGuard.clampPersistedIndex(-128, 63) == 0, "-128 夹紧为 0");
    assertTrue(L070_CreatePlayerCustomizingGuard.clampPersistedIndex(-1, 63) == 0, "-1 夹紧为 0");
    assertTrue(
        L070_CreatePlayerCustomizingGuard.clampPersistedIndex(-999999, 31) == 0, "-999999 夹紧为 0");
    assertTrue(L070_CreatePlayerCustomizingGuard.clampPersistedIndex(0, 63) == 0, "0 保持 0");
    assertTrue(L070_CreatePlayerCustomizingGuard.clampPersistedIndex(15, 63) == 15, "合法值 15 保持不变");
    assertTrue(L070_CreatePlayerCustomizingGuard.clampPersistedIndex(127, 63) == 63, "127 夹紧为 63");
    assertTrue(
        L070_CreatePlayerCustomizingGuard.clampPersistedIndex(Integer.MAX_VALUE, 31) == 31,
        "Integer.MAX_VALUE 夹紧为 31");
    assertTrue(
        L070_CreatePlayerCustomizingGuard.clampPersistedIndex(5, -1) == 0, "负上界安全回落为 0");

    AppearanceCatalog fallbackCatalog = AppearanceCatalog.fallback();
    int resolvedFallback =
        L070_CreatePlayerCustomizingGuard.resolveCatalogColorBound(
            fallbackCatalog, L070_CreatePlayerCustomizingGuard.DEFAULT_MAX_COLOR_INDEX);
    assertTrue(
        resolvedFallback == L070_CreatePlayerCustomizingGuard.DEFAULT_MAX_COLOR_INDEX,
        "缺省 AppearanceCatalog 应回落至安全非负默认上界");
    assertTrue(
        L070_CreatePlayerCustomizingGuard.resolveCatalogColorBound(null, 40) == 40,
        "null 目录应回落至传入默认上界");
  }

  private static void testValidCreatePayloadsPass() {
    int[] validRawGenders = {0, 1};
    int[] validClasses = {1, PlayerManagement.MAX_CLASS_TYPE};
    for (int rawGender : validRawGenders) {
      for (int classType : validClasses) {
        byte[] payload =
            buildCreatePlayerPayload(TEST_CHAR_NAME, rawGender, classType, validSevenParts(), 5);
        int parsedClass = PlayerManagement.parseClassType(payload, TEST_CHAR_NAME);
        int parsedGender = PlayerManagement.parsePlayerGender(payload, TEST_CHAR_NAME);
        PlayerManagement.Customizing parsed =
            PlayerManagement.parseCustomizing(payload, TEST_CHAR_NAME);
        assertTrue(parsedClass == classType, "合法职业解析一致");
        assertTrue(parsedGender == rawGender + 1, "合法性别解析一致");
        assertTrue(parsed != null && parsed.parts().size() == 7, "7 个合法外观部件解析完整");
        assertTrue(
            L070_CreatePlayerCustomizingGuard.isValidCreateRequest(
                parsedClass, parsedGender, parsed),
            "合法创角请求必须 100% 放行");
      }
    }
  }

  private static void testOtherPlayerWireFrameChecks() {
    byte[] validFrame = RoleOtherPlayerNativeCodec.encode(buildOtherPlayerFrame(validSevenParts(), 3));
    assertTrue(
        L070_CreatePlayerCustomizingGuard.verifyOtherPlayerCustomizingWire(validFrame, 63, 63, 31),
        "正常 0x5EEB 外观帧必须通过线协议校验");

    byte[] poisonedFrame =
        RoleOtherPlayerNativeCodec.encode(
            buildOtherPlayerFrame(List.of(new PartSpec("HEAD", -1, -128, 127)), -999999));
    assertTrue(
        !L070_CreatePlayerCustomizingGuard.verifyOtherPlayerCustomizingWire(
            poisonedFrame, 63, 63, 31),
        "含负字节/越界肤色的污染 0x5EEB 外观帧必须被拦截");

    int safeMesh = L070_CreatePlayerCustomizingGuard.clampPersistedIndex(-1, 63);
    int safeC1 = L070_CreatePlayerCustomizingGuard.clampPersistedIndex(-128, 63);
    int safeC2 = L070_CreatePlayerCustomizingGuard.clampPersistedIndex(127, 63);
    int safeSkin = L070_CreatePlayerCustomizingGuard.clampPersistedIndex(-999999, 31);
    byte[] clampedFrame =
        RoleOtherPlayerNativeCodec.encode(
            buildOtherPlayerFrame(List.of(new PartSpec("HEAD", safeMesh, safeC1, safeC2)), safeSkin));
    assertTrue(
        L070_CreatePlayerCustomizingGuard.verifyOtherPlayerCustomizingWire(clampedFrame, 63, 63, 31),
        "经 clampPersistedIndex 夹紧后的 0x5EEB 外观帧必须通过校验");
  }

  private static List<PartSpec> validSevenParts() {
    List<PartSpec> parts = new ArrayList<>(PlayerManagement.APPEARANCE_SLOTS.length);
    for (int i = 0; i < PlayerManagement.APPEARANCE_SLOTS.length; i++) {
      parts.add(new PartSpec(PlayerManagement.APPEARANCE_SLOTS[i], i, i + 1, i + 2));
    }
    return parts;
  }

  private static byte[] buildCreatePlayerPayload(
      String name, int rawGender, int classType, List<PartSpec> parts, int skinIndex) {
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(name));
    writer.u32(Integer.toUnsignedLong(rawGender));
    writer.u32(Integer.toUnsignedLong(classType));
    writer.fieldTag("CustomizingData");
    writer.fieldTag("Apple::CustomizingData");
    writer.fieldTag("CustomizingPartDatas");
    writer.u16(CUSTOMIZING_LIST_TAG);
    writer.u32(parts.size());
    for (int i = 0; i < parts.size(); i++) {
      PartSpec spec = parts.get(i);
      writer.fieldTag("item_" + i);
      writer.fieldTag("Apple::CustomizingData::CustomizingPartData");
      writer.bytes(RoleListBuilder.wstr(spec.partType()));
      writer.u8(spec.meshIndex());
      writer.u8(spec.color1Index());
      writer.u8(spec.color2Index());
    }
    writer.u32(Integer.toUnsignedLong(skinIndex));
    return writer.toByteArray();
  }

  private static Map<String, Object> buildOtherPlayerFrame(List<PartSpec> parts, int skinIndex) {
    List<Map<String, Object>> partEntries = new ArrayList<>(parts.size());
    for (PartSpec spec : parts) {
      Map<String, Object> partValue = new LinkedHashMap<>();
      partValue.put("PartType", spec.partType());
      partValue.put("SelectedMeshInfoIndex", (long) ((byte) spec.meshIndex()));
      partValue.put("SelectedPart1ColorIndex", (long) ((byte) spec.color1Index()));
      partValue.put("SelectedPart2ColorIndex", (long) ((byte) spec.color2Index()));
      partEntries.add(Map.of("Value", partValue));
    }

    Map<String, Object> customizingData = new LinkedHashMap<>();
    customizingData.put("CustomizingPartDatas", partEntries);
    customizingData.put("SelectedSkinColorIndex", (long) skinIndex);

    Map<String, Object> player = new LinkedHashMap<>();
    player.put("Serial", 1001L);
    player.put("ActorId", TEST_CHAR_NAME);
    player.put("Position", Map.of("X", 0.0f, "Y", 0.0f, "Z", 0.0f));
    player.put("Direction", Map.of("X", 0.0f, "Z", 1.0f));
    player.put("ObjectType", 1L);
    player.put("Level", 1L);
    player.put("MaxHp", 1000L);
    player.put("MaxMp", 500L);
    player.put("ClassType", "WARRIOR");
    player.put("OidPlayer", 1001L);
    player.put("PetSerials", List.of());
    player.put("VehicleHash", 0L);
    player.put("VehicleSerial", 0L);
    player.put("CustomizingData", customizingData);
    player.put("SelectedTitleIds", List.of());
    player.put("IsOvercome", 0L);
    player.put("TransformNpcHash", 0L);

    Map<String, Object> frame = new LinkedHashMap<>();
    frame.put("Player", player);
    frame.put("Status", List.of());
    frame.put("MinimumEquipRenderInfos", List.of());
    frame.put("BenefitType", 0L);
    frame.put("IsMembership", 0L);
    frame.put("DisableWeaponInVillage", 0L);
    frame.put("HiddenEquipments", List.of());
    frame.put("SubAvatarSlots", List.of());
    frame.put("NameDecoboard", 0L);
    frame.put("SpeechBubble", 0L);
    frame.put("AvatarSetVisualEffectInfos", List.of());
    frame.put("VipStep", 0L);
    frame.put("GraduateMentorName", "");
    return frame;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L070 断言失败: " + message);
    }
    passedAssertions++;
  }
}
