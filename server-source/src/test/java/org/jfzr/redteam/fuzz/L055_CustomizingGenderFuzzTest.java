/* 【模块职责】对 L055 外观与性别防御胶囊执行 G4 实弹探针、多维笛卡尔边界及隔离 SQLite 广播编码验证。
 * 【上游入口与下游输出】独立运行或由 CharacterCreateDeleteFuzzTest 调用；直接验证 PlayerManagement、L055_CustomizingGenderGuard 与 RoleOtherPlayerNativeCodec。
 * 【线程模型与不变量】单线程顺序执行，SQLite 临时库建于系统临时目录并在 finally 完整清理，不触碰仓库任何既有文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更防御边界或广播编解码逻辑后运行本测试确保全部断言通过。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.redteam.guards.L055_CustomizingGenderGuard;

public final class L055_CustomizingGenderFuzzTest {
  private static int checks = 0;

  private L055_CustomizingGenderFuzzTest() {}

  public static void main(String[] args) throws Exception {
    checks = 0;
    verifyG4LiveProbes();
    verifyGenderAndClassCartesian();
    verifyCustomizingCartesian();
    verifyBroadcastSanitizeWithIsolatedSqlite();
    System.out.println("PASS: L055_CustomizingGenderFuzzTest (" + checks + " checks)");
  }

  private static void verifyG4LiveProbes() {
    String name1 = "G4ProbeOne";
    byte[] probe1Payload = buildCreatePayload(name1, 99, 1, List.of(), -999);
    int parsedGender1 = PlayerManagement.parsePlayerGender(probe1Payload, name1);
    PlayerManagement.Customizing parsedCust1 =
        PlayerManagement.parseCustomizing(probe1Payload, name1);
    require(parsedGender1 == 0, "baseline parsePlayerGender maps wire gender=99 to 0 (UNKNOWN)");
    require(
        parsedCust1 != null && parsedCust1.parts().isEmpty() && parsedCust1.skinIndex() == -999,
        "baseline parseCustomizing allows 0 parts and skinIndex=-999");
    require(
        !L055_CustomizingGenderGuard.isValidGender(parsedGender1),
        "guard rejects G4 probe1 gender=0");
    require(
        !L055_CustomizingGenderGuard.isValidGender(99),
        "guard rejects raw G4 probe1 gender=99");
    require(
        !L055_CustomizingGenderGuard.validateGenderForClass(parsedGender1, 1, "WARRIOR"),
        "guard rejects G4 probe1 gender=0 for WARRIOR");
    require(
        !L055_CustomizingGenderGuard.validateCustomizing(parsedCust1),
        "guard rejects G4 probe1 empty parts + skinIndex=-999");

    String name2 = "G4ProbeTwo";
    List<PartSpec> probe2Parts = List.of(new PartSpec("HEAD", -128, -1, -5));
    byte[] probe2Payload = buildCreatePayload(name2, 0, 1, probe2Parts, -777);
    PlayerManagement.Customizing parsedCust2 =
        PlayerManagement.parseCustomizing(probe2Payload, name2);
    require(
        parsedCust2 != null
            && parsedCust2.parts().size() == 1
            && ((Number) parsedCust2.parts().get(0).get("SelectedMeshInfoIndex")).intValue() == -128
            && ((Number) parsedCust2.parts().get(0).get("SelectedPart1ColorIndex")).intValue() == -1
            && ((Number) parsedCust2.parts().get(0).get("SelectedPart2ColorIndex")).intValue() == -5
            && parsedCust2.skinIndex() == -777,
        "baseline parseCustomizing passes signed negative mesh/color/skin");
    require(
        !L055_CustomizingGenderGuard.validateCustomizing(parsedCust2),
        "guard rejects G4 probe2 negative HEAD mesh/color and skinIndex=-777");
  }

  private static void verifyGenderAndClassCartesian() {
    int[] invalidGenders = {Integer.MIN_VALUE, -2, -1, 0, 3, 99, Integer.MAX_VALUE};
    for (int bad : invalidGenders) {
      require(!L055_CustomizingGenderGuard.isValidGender(bad), "reject invalid gender=" + bad);
    }
    require(L055_CustomizingGenderGuard.isValidGender(1), "accept MALE=1");
    require(L055_CustomizingGenderGuard.isValidGender(2), "accept FEMALE=2");

    Map<String, Integer> canonicalClasses =
        Map.ofEntries(
            Map.entry("WARRIOR", 1),
            Map.entry("MAGICGUNNER", 1),
            Map.entry("MONK", 1),
            Map.entry("SIDECHARACTER4", 1),
            Map.entry("THIEF", 2),
            Map.entry("F_SCYTHE_00", 2),
            Map.entry("F_LOLITA_00", 2),
            Map.entry("F_WARRIOR", 2),
            Map.entry("SIDECHARACTER1", 2),
            Map.entry("SIDECHARACTER2", 2),
            Map.entry("SIDECHARACTER3", 2),
            Map.entry("SIDECHARACTER5", 2));

    int classType = 1;
    for (var entry : canonicalClasses.entrySet()) {
      String code = entry.getKey();
      int expectedGender = entry.getValue();
      int oppositeGender = expectedGender == 1 ? 2 : 1;
      require(
          L055_CustomizingGenderGuard.validateGenderForClass(expectedGender, classType, code),
          "accept canonical " + code + " gender=" + expectedGender);
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(oppositeGender, classType, code),
          "reject mismatched gender=" + oppositeGender + " for " + code);
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(0, classType, code),
          "reject UNKNOWN gender=0 for " + code);
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(99, classType, code),
          "reject illegal gender=99 for " + code);
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(expectedGender, 0, code),
          "reject classType=0 for " + code);
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(
              expectedGender, PlayerManagement.MAX_CLASS_TYPE + 1, code),
          "reject classType>MAX for " + code);
      classType++;
    }

    String[] unknownClasses = {null, "", "   ", "UNKNOWN", "BERSERKER", "SHADOW_MAGE", "GHOST_99"};
    for (String badClass : unknownClasses) {
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(1, 1, badClass),
          "reject unknown/promoted class=" + badClass + " male");
      require(
          !L055_CustomizingGenderGuard.validateGenderForClass(2, 1, badClass),
          "reject unknown/promoted class=" + badClass + " female");
    }
  }

  private static void verifyCustomizingCartesian() {
    require(!L055_CustomizingGenderGuard.validateCustomizing(null), "reject null customizing");
    require(
        !L055_CustomizingGenderGuard.validateCustomizing(new PlayerManagement.Customizing(null, 0)),
        "reject null parts list");

    verifyPartCountBoundaries();
    verifyIndexValueCartesian();
    verifySkinIndexBoundaries();
    verifySlotIntegrityChecks();
  }

  private static void verifyPartCountBoundaries() {
    String[] slots = PlayerManagement.APPEARANCE_SLOTS;
    for (int count = 0; count <= 8; count++) {
      List<Map<String, Object>> parts = new ArrayList<>();
      for (int i = 0; i < count; i++) {
        String slot = i < slots.length ? slots[i] : "EXTRA_" + i;
        parts.add(partMap(slot, i, i + 1, i + 2));
      }
      boolean valid =
          L055_CustomizingGenderGuard.validateCustomizing(
              new PlayerManagement.Customizing(parts, 0));
      boolean expected = count >= 1 && count <= slots.length;
      require(valid == expected, "partCount=" + count + " expected=" + expected);
    }
  }

  private static void verifyIndexValueCartesian() {
    int[] boundaryValues = {-128, -1, 0, 1, 127, 128, 255};
    for (int mesh : boundaryValues) {
      for (int c1 : boundaryValues) {
        for (int c2 : boundaryValues) {
          PlayerManagement.Customizing sample =
              new PlayerManagement.Customizing(List.of(partMap("HEAD", mesh, c1, c2)), 0);
          boolean valid = L055_CustomizingGenderGuard.validateCustomizing(sample);
          boolean expected =
              mesh >= 0 && mesh <= 127 && c1 >= 0 && c1 <= 127 && c2 >= 0 && c2 <= 127;
          require(
              valid == expected,
              "index triple (" + mesh + "," + c1 + "," + c2 + ") expected=" + expected);
        }
      }
    }
  }

  private static void verifySkinIndexBoundaries() {
    int[] skins = {
      Integer.MIN_VALUE,
      -999,
      -777,
      -1,
      0,
      7,
      L055_CustomizingGenderGuard.MAX_SKIN_INDEX,
      L055_CustomizingGenderGuard.MAX_SKIN_INDEX + 1,
      Integer.MAX_VALUE
    };
    List<Map<String, Object>> fullSevenParts = validSevenSlotParts();
    for (int skin : skins) {
      boolean valid =
          L055_CustomizingGenderGuard.validateCustomizing(
              new PlayerManagement.Customizing(fullSevenParts, skin));
      boolean expected = skin >= 0 && skin <= L055_CustomizingGenderGuard.MAX_SKIN_INDEX;
      require(valid == expected, "skinIndex=" + skin + " expected=" + expected);
    }
  }

  private static void verifySlotIntegrityChecks() {
    List<Map<String, Object>> dupParts =
        List.of(partMap("HEAD", 1, 2, 3), partMap("HEAD", 4, 5, 6));
    require(
        !L055_CustomizingGenderGuard.validateCustomizing(
            new PlayerManagement.Customizing(dupParts, 0)),
        "reject duplicate slot HEAD");

    List<Map<String, Object>> badSlot = List.of(partMap("WINGS", 1, 2, 3));
    require(
        !L055_CustomizingGenderGuard.validateCustomizing(
            new PlayerManagement.Customizing(badSlot, 0)),
        "reject unknown slot WINGS");

    Map<String, Object> floatPart = new LinkedHashMap<>();
    floatPart.put("PartType", "HEAD");
    floatPart.put("SelectedMeshInfoIndex", 1.5);
    floatPart.put("SelectedPart1ColorIndex", 0L);
    floatPart.put("SelectedPart2ColorIndex", 0L);
    require(
        !L055_CustomizingGenderGuard.validateCustomizing(
            new PlayerManagement.Customizing(List.of(floatPart), 0)),
        "reject non-integral mesh index");
  }

  private static void verifyBroadcastSanitizeWithIsolatedSqlite() throws Exception {
    require(L055_CustomizingGenderGuard.clampNonNegative(Integer.MIN_VALUE) == 0, "clamp MIN_VALUE");
    require(L055_CustomizingGenderGuard.clampNonNegative(-999) == 0, "clamp -999");
    require(L055_CustomizingGenderGuard.clampNonNegative(0) == 0, "clamp 0");
    require(L055_CustomizingGenderGuard.clampNonNegative(12) == 12, "clamp 12");

    PlayerManagement.Customizing dirty1 =
        new PlayerManagement.Customizing(List.of(), -999);
    PlayerManagement.Customizing dirty2 =
        new PlayerManagement.Customizing(
            List.of(
                partMap("HEAD", -128, -1, -5),
                partMap("EYE", 128, 255, 7),
                partMap("INVALID_SLOT", -9, -9, -9)),
            -777);

    Path tempDir = Files.createTempDirectory("l055-fuzz-sqlite-");
    Path dbPath = tempDir.resolve("isolated_l055.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      initCustomizingTables(conn);

      verifyRoundTripThroughSqliteAndCodec(conn, 1001L, dirty1);
      verifyRoundTripThroughSqliteAndCodec(conn, 1002L, dirty2);
      verifyRoundTripThroughSqliteAndCodec(
          conn, 1003L, new PlayerManagement.Customizing(validSevenSlotParts(), 7));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  @SuppressWarnings("unchecked")
  private static void verifyRoundTripThroughSqliteAndCodec(
      Connection conn, long characterId, PlayerManagement.Customizing raw) throws Exception {
    PlayerManagement.Customizing sanitized =
        L055_CustomizingGenderGuard.sanitizeCustomizingForBroadcast(raw);
    persistCustomizing(conn, characterId, sanitized);
    Map<String, Object> customizingWireMap = loadCustomizingForCodec(conn, characterId);
    byte[] encoded = RoleOtherPlayerNativeCodec.encode(buildOtherPlayerPacketMap(customizingWireMap));
    NativeWireCodec.Decoded decoded = RoleOtherPlayerNativeCodec.decode(encoded);

    Map<String, Object> player = (Map<String, Object>) decoded.values().get("Player");
    Map<String, Object> wireCust = (Map<String, Object>) player.get("CustomizingData");
    long wireSkin = ((Number) wireCust.get("SelectedSkinColorIndex")).longValue();
    require(wireSkin >= 0, "characterId=" + characterId + " wireSkin >= 0, got " + wireSkin);

    List<Map<String, Object>> wireParts =
        (List<Map<String, Object>>) wireCust.get("CustomizingPartDatas");
    for (Map<String, Object> wrapper : wireParts) {
      Map<String, Object> val = (Map<String, Object>) wrapper.get("Value");
      long mesh = ((Number) val.get("SelectedMeshInfoIndex")).longValue();
      long c1 = ((Number) val.get("SelectedPart1ColorIndex")).longValue();
      long c2 = ((Number) val.get("SelectedPart2ColorIndex")).longValue();
      require(
          mesh >= 0 && mesh <= 127 && c1 >= 0 && c1 <= 127 && c2 >= 0 && c2 <= 127,
          "characterId=" + characterId + " wire part indices in [0,127], got " + val);
    }
  }

  private static void initCustomizingTables(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing("
              + "character_id INTEGER NOT NULL, part_type TEXT NOT NULL,"
              + " mesh_index INTEGER NOT NULL, color1_index INTEGER NOT NULL,"
              + " color2_index INTEGER NOT NULL, source TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, part_type))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state("
              + "character_id INTEGER PRIMARY KEY, skin_index INTEGER NOT NULL, source TEXT NOT NULL)");
    }
  }

  private static void persistCustomizing(
      Connection conn, long characterId, PlayerManagement.Customizing customizing) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO character_protocol_customizing VALUES(?,?,?,?,?,?) ON CONFLICT(character_id,part_type)"
                + " DO UPDATE SET mesh_index=excluded.mesh_index,color1_index=excluded.color1_index,"
                + "color2_index=excluded.color2_index,source=excluded.source")) {
      for (Map<String, Object> part : customizing.parts()) {
        ps.setLong(1, characterId);
        ps.setString(2, (String) part.get("PartType"));
        ps.setInt(3, ((Number) part.get("SelectedMeshInfoIndex")).intValue());
        ps.setInt(4, ((Number) part.get("SelectedPart1ColorIndex")).intValue());
        ps.setInt(5, ((Number) part.get("SelectedPart2ColorIndex")).intValue());
        ps.setString(6, "l055_fuzz_sanitized");
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO character_protocol_customizing_state VALUES(?,?,'l055_fuzz_sanitized')"
                + " ON CONFLICT(character_id) DO UPDATE SET skin_index=excluded.skin_index")) {
      ps.setLong(1, characterId);
      ps.setInt(2, customizing.skinIndex());
      ps.executeUpdate();
    }
  }

  private static Map<String, Object> loadCustomizingForCodec(Connection conn, long characterId)
      throws Exception {
    int skinIndex = 0;
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT skin_index FROM character_protocol_customizing_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          skinIndex = rs.getInt(1);
        }
      }
    }
    List<Map<String, Object>> entries = new ArrayList<>();
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT part_type,mesh_index,color1_index,color2_index FROM character_protocol_customizing"
                + " WHERE character_id=? ORDER BY part_type")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          Map<String, Object> value = new LinkedHashMap<>();
          value.put("PartType", rs.getString(1));
          value.put("SelectedMeshInfoIndex", (long) ((byte) rs.getInt(2)));
          value.put("SelectedPart1ColorIndex", (long) ((byte) rs.getInt(3)));
          value.put("SelectedPart2ColorIndex", (long) ((byte) rs.getInt(4)));
          entries.add(Map.of("Value", value));
        }
      }
    }
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("CustomizingPartDatas", entries);
    data.put("SelectedSkinColorIndex", (long) skinIndex);
    return data;
  }

  private static Map<String, Object> buildOtherPlayerPacketMap(Map<String, Object> customizingData) {
    Map<String, Object> player = new LinkedHashMap<>();
    player.put("Serial", 101L);
    player.put("ActorId", "L055Peer");
    player.put("Position", Map.of("X", 0.0f, "Y", 0.0f, "Z", 0.0f));
    player.put("Direction", Map.of("X", 0.0f, "Z", 1.0f));
    player.put("ObjectType", 0L);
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
    Map<String, Object> root = new LinkedHashMap<>();
    root.put("Player", player);
    root.put("Status", List.of());
    root.put("MinimumEquipRenderInfos", List.of());
    root.put("BenefitType", 0L);
    root.put("IsMembership", 0L);
    root.put("DisableWeaponInVillage", 0L);
    root.put("HiddenEquipments", List.of());
    root.put("SubAvatarSlots", List.of());
    root.put("NameDecoboard", 0L);
    root.put("SpeechBubble", 0L);
    root.put("AvatarSetVisualEffectInfos", List.of());
    root.put("VipStep", 0L);
    root.put("GraduateMentorName", "");
    return root;
  }

  private static byte[] buildCreatePayload(
      String name, int wireGender, int classType, List<PartSpec> parts, int skinIndex) {
    PacketWriter out =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(name))
            .u32(wireGender)
            .u32(classType)
            .fieldTag("CustomizingData")
            .fieldTag("Apple::CustomizingData")
            .fieldTag("CustomizingPartDatas")
            .u16(14652)
            .u32(parts.size());
    for (int i = 0; i < parts.size(); i++) {
      PartSpec spec = parts.get(i);
      out.fieldTag("item_" + i)
          .fieldTag("Apple::CustomizingData::CustomizingPartData")
          .bytes(RoleListBuilder.wstr(spec.slot()))
          .u8(spec.mesh() & 0xFF)
          .u8(spec.color1() & 0xFF)
          .u8(spec.color2() & 0xFF);
    }
    return out.u32(skinIndex).toByteArray();
  }

  private static List<Map<String, Object>> validSevenSlotParts() {
    List<Map<String, Object>> parts = new ArrayList<>();
    String[] slots = PlayerManagement.APPEARANCE_SLOTS;
    for (int i = 0; i < slots.length; i++) {
      parts.add(partMap(slots[i], i, i + 1, i + 2));
    }
    return parts;
  }

  private static Map<String, Object> partMap(String slot, int mesh, int c1, int c2) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("PartType", slot);
    map.put("SelectedMeshInfoIndex", (long) mesh);
    map.put("SelectedPart1ColorIndex", (long) c1);
    map.put("SelectedPart2ColorIndex", (long) c2);
    return map;
  }

  private static void require(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }

  private record PartSpec(String slot, int mesh, int color1, int color2) {}
}
