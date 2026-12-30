// 【职责】L070 RoleWardrobeView 编码容错防线胶囊的边界压测与正向回归套件。
// 【输入输出】构造空目录、缺失 0 号色目录、脏色号/非法通道、越界 tab/slot 及标准衣柜渲染帧，校验 L070_RoleWardrobeViewGuard 与 AppearanceWireCheck 契约。
// 【不变量】所有异常与边界输入均零异常平滑降级；合法染色与穿戴槽位输出与既有 RGBA 及协议字节契约严格等价。
// 【修改指南】新增染色通道或穿戴槽位规则时同步扩充边界与正向断言。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.AppearanceWireCheck;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.redteam.guards.L070_RoleWardrobeViewGuard;

public final class L070_RoleWardrobeViewFuzzTest {
  private static int checks;

  private L070_RoleWardrobeViewFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l070-wardrobe-guard-fuzz-");
    try {
      AppearanceCatalog standardCatalog = AppearanceCatalog.load(writeStandardCatalog(work));
      AppearanceCatalog noZeroCatalog = AppearanceCatalog.load(writeNoZeroCatalog(work));

      testNullCatalogFallback();
      testNonZeroChannelWithMissingColorZero(noZeroCatalog);
      testDirtyColorsAndInvalidChannels(standardCatalog, noZeroCatalog);
      testOutOfBoundsEquipGroupTargets();
      testDeterministicRandomizedFuzz(standardCatalog, noZeroCatalog);
      testPositiveRegressionAndWireContract(standardCatalog);

      System.out.println("PASS L070_RoleWardrobeViewFuzzTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testNullCatalogFallback() {
    AppearanceCatalog safe = L070_RoleWardrobeViewGuard.resolveSafeCatalog(null);
    require(safe != null, "resolveSafeCatalog(null) must return non-null fallback");
    require(
        safe.resolveColor(0).equals(AppearanceCatalog.DEFAULT_RGBA),
        "fallback catalog resolves color 0 to DEFAULT_RGBA");

    require(
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(null, null).isEmpty(),
        "null catalog + null channels returns empty list");
    require(
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(null, Map.of()).isEmpty(),
        "null catalog + empty channels returns empty list");

    List<Map<String, Float>> ch0 =
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(null, Map.of(0, 1));
    require(ch0.size() == 1, "null catalog + ch0 produces 1 color");
    requireRgba(ch0.get(0), 1.0f, 1.0f, 1.0f, 1.0f, "null catalog ch0 fallback RGBA");

    List<Map<String, Float>> ch2 =
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(null, Map.of(2, 999));
    require(ch2.size() == 3, "null catalog + ch2 produces channels 0..2");
    for (int i = 0; i < 3; i++) {
      requireRgba(ch2.get(i), 1.0f, 1.0f, 1.0f, 1.0f, "null catalog ch" + i);
    }
  }

  private static void testNonZeroChannelWithMissingColorZero(AppearanceCatalog noZeroCatalog) {
    require(!noZeroCatalog.hasColor(0), "noZeroCatalog intentionally omits color 0");
    require(noZeroCatalog.hasColor(2), "noZeroCatalog defines color 2");

    List<Map<String, Float>> colors =
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(noZeroCatalog, Map.of(2, 2));
    require(colors.size() == 3, "non-zero channel=2 expands to 3 channels (0..2)");
    requireRgba(colors.get(0), 1.0f, 1.0f, 1.0f, 1.0f, "missing color 0 degrades ch0 to DEFAULT_RGBA");
    requireRgba(colors.get(1), 1.0f, 1.0f, 1.0f, 1.0f, "missing color 0 degrades ch1 to DEFAULT_RGBA");
    requireRgba(colors.get(2), 0.1f, 0.5f, 0.9f, 1.0f, "ch2 preserves exact color 2 RGBA");

    List<Map<String, Float>> retired =
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(noZeroCatalog, Map.of(2, 8888));
    require(retired.size() == 3, "retired color on noZeroCatalog produces 3 channels");
    for (int i = 0; i < 3; i++) {
      requireRgba(retired.get(i), 1.0f, 1.0f, 1.0f, 1.0f, "retired color degrades ch" + i);
    }
  }

  private static void testDirtyColorsAndInvalidChannels(
      AppearanceCatalog standardCatalog, AppearanceCatalog noZeroCatalog) {
    // Purely invalid channels must yield empty list (never allocate 100-element list or throw)
    Map<Integer, Integer> onlyInvalid = new HashMap<>();
    onlyInvalid.put(-1, 1);
    onlyInvalid.put(4, 2);
    onlyInvalid.put(99, 1);
    onlyInvalid.put(Integer.MAX_VALUE, 1);
    onlyInvalid.put(null, 1);
    require(
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(standardCatalog, onlyInvalid).isEmpty(),
        "purely invalid channels return empty list");

    // Mixed valid + invalid channels + dirty/negative/null color values
    Map<Integer, Integer> mixed = new HashMap<>();
    mixed.put(-1, 1);
    mixed.put(99, 2);
    mixed.put(0, -42);
    mixed.put(1, 77777);
    mixed.put(2, null);
    mixed.put(3, Integer.MIN_VALUE);

    List<Map<String, Float>> stdResolved =
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(standardCatalog, mixed);
    require(stdResolved.size() == 4, "mixed valid/invalid channels clamp to 0..3");
    for (int ch = 0; ch < 4; ch++) {
      // Standard catalog defines color 0 as (0.9, 0.8, 0.7, 1.0)
      requireRgba(stdResolved.get(ch), 0.9f, 0.8f, 0.7f, 1.0f, "dirty color falls back to catalog 0");
    }

    List<Map<String, Float>> noZeroResolved =
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(noZeroCatalog, mixed);
    require(noZeroResolved.size() == 4, "noZeroCatalog mixed channels clamp to 0..3");
    for (int ch = 0; ch < 4; ch++) {
      requireRgba(
          noZeroResolved.get(ch), 1.0f, 1.0f, 1.0f, 1.0f, "dirty color falls back to DEFAULT_RGBA");
    }
  }

  private static void testOutOfBoundsEquipGroupTargets() {
    // Primitive overload: invalid tabs & slots
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(-1, 0, 4, 15), "tab=-1 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(0, 0, 4, 15), "tab=0 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(4, 0, 10, 15), "tab=4 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(9, 0, 10, 15), "tab=9 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(1, -1, 4, 15), "slot=-1 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(1, 15, 4, 20), "slot=15 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(2, 99, 4, 100), "slot=99 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(3, 1, 4, 15), "pet slot=1 rejected");

    // Primitive overload: short groupCount or entryCount
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(1, 0, 0, 15), "groupCount=0 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(1, 0, 1, 15), "groupCount<=tab rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(1, 14, 4, 14), "entryCount<=slot rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(3, 0, 3, 1), "pet groupCount=3 rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(3, 0, 4, 0), "pet entryCount=0 rejected");

    // List overload: null/short groups, null group, missing/non-list Value, short entries
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(null, 1, 0), "null groups rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(List.of(), 1, 0), "empty groups rejected");

    List<Map<String, Object>> malformedGroups = new ArrayList<>();
    malformedGroups.add(Map.of("Value", List.of()));
    malformedGroups.add(null);
    malformedGroups.add(Map.of("Value", "not-a-list"));
    malformedGroups.add(Map.of("Value", List.of()));
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(malformedGroups, 1, 0), "null group rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(malformedGroups, 2, 0), "non-list Value rejected");
    require(!L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(malformedGroups, 3, 0), "empty entries rejected");
  }

  private static void testDeterministicRandomizedFuzz(
      AppearanceCatalog standardCatalog, AppearanceCatalog noZeroCatalog) {
    Random rng = new Random(0x70070L);
    AppearanceCatalog[] catalogs = {null, standardCatalog, noZeroCatalog, AppearanceCatalog.fallback()};
    for (int iter = 0; iter < 2000; iter++) {
      AppearanceCatalog cat = catalogs[rng.nextInt(catalogs.length)];
      Map<Integer, Integer> dirtyMap = new HashMap<>();
      int pairs = rng.nextInt(8);
      for (int p = 0; p < pairs; p++) {
        Integer ch = rng.nextInt(10) == 0 ? null : rng.nextInt(120) - 20;
        Integer color = rng.nextInt(10) == 0 ? null : rng.nextInt(200) - 50;
        dirtyMap.put(ch, color);
      }
      List<Map<String, Float>> colors =
          L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(cat, dirtyMap);
      require(
          colors.size() <= AppearanceCatalog.MAX_DYE_CHANNELS,
          "fuzz colors size never exceeds MAX_DYE_CHANNELS");
      for (Map<String, Float> rgba : colors) {
        require(
            Float.isFinite(rgba.get("R"))
                && Float.isFinite(rgba.get("G"))
                && Float.isFinite(rgba.get("B"))
                && Float.isFinite(rgba.get("A")),
            "fuzz RGBA components are always finite");
      }
      int tab = rng.nextInt(20) - 5;
      int slot = rng.nextInt(30) - 5;
      int groupCount = rng.nextInt(6);
      int entryCount = rng.nextInt(20);
      boolean safe = L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(tab, slot, groupCount, entryCount);
      if (safe) {
        require(
            AppearanceCatalog.isValidWearSlot(tab, slot)
                && tab >= 0
                && tab < groupCount
                && slot >= 0
                && slot < entryCount,
            "fuzz safe target satisfies all invariants");
      }
    }
  }

  private static void testPositiveRegressionAndWireContract(AppearanceCatalog standardCatalog) {
    // 1. Standard catalog resolveSafeCatalog returns exact same instance
    require(
        L070_RoleWardrobeViewGuard.resolveSafeCatalog(standardCatalog) == standardCatalog,
        "non-null catalog preserved");

    // 2. Valid 0..3 channels match legacy RoleWardrobeView RGBA output exactly
    Map<Integer, Integer> validPalette = Map.of(0, 1, 2, 2, 3, 3);
    List<Map<String, Float>> resolved =
        L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(standardCatalog, validPalette);
    require(resolved.size() == 4, "channels 0,2,3 produce 4 RGBA entries");
    requireRgba(resolved.get(0), 0.25f, 0.75f, 0.5f, 1.0f, "ch0 = color 1");
    requireRgba(resolved.get(1), 0.9f, 0.8f, 0.7f, 1.0f, "ch1 = default color 0");
    requireRgba(resolved.get(2), 0.1f, 0.5f, 0.9f, 1.0f, "ch2 = color 2");
    requireRgba(resolved.get(3), 0.4f, 0.2f, 0.6f, 0.8f, "ch3 = color 3");

    // 3. All legal avatar/look slots (tab 1,2 slot 0..14) and pet slot (tab 3 slot 0) pass
    List<Map<String, Object>> standardGroups = buildStandardEquipGroups();
    for (int tab = 1; tab <= 2; tab++) {
      for (int slot = 0; slot < AppearanceCatalog.AVATAR_SLOT_COUNT; slot++) {
        require(
            L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(standardGroups, tab, slot),
            "valid avatar slot tab=" + tab + " slot=" + slot);
      }
    }
    require(
        L070_RoleWardrobeViewGuard.isSafeEquipGroupTarget(standardGroups, 3, 0),
        "valid pet slot tab=3 slot=0");

    // 4. Wire contract check via AppearanceWireCheck for normal wardrobe render frame (0x5EEB)
    var avatarRender = buildRenderInfo("AvHead_01", 1, "", resolved);
    var petRender =
        buildRenderInfo(
            "PetItem_01",
            1,
            "PET_01",
            L070_RoleWardrobeViewGuard.resolveSafeWardrobeColors(standardCatalog, Map.of()));
    List<Map<String, Object>> renderInfos =
        List.of(
            Map.of("Key", Map.of("Tab", 1, "Slot", 1), "Value", avatarRender),
            Map.of("Key", Map.of("Tab", 3, "Slot", 0), "Value", petRender));
    byte[] otherPlayerWire = RoleOtherPlayerNativeCodec.encode(minimalOtherPlayerMap(renderInfos));
    Map<String, Object> decoded = AppearanceWireCheck.verifyOtherPlayerPacket(otherPlayerWire);
    List<?> decodedInfos = (List<?>) decoded.get("MinimumEquipRenderInfos");
    require(decodedInfos != null && decodedInfos.size() == 2, "wire round-trip preserves 2 render entries");
  }

  private static List<Map<String, Object>> buildStandardEquipGroups() {
    List<Map<String, Object>> groups = new ArrayList<>();
    groups.add(Map.of("Value", placeholderList(32)));
    groups.add(Map.of("Value", placeholderList(AppearanceCatalog.AVATAR_SLOT_COUNT)));
    groups.add(Map.of("Value", placeholderList(AppearanceCatalog.AVATAR_SLOT_COUNT)));
    groups.add(Map.of("Value", placeholderList(1)));
    return groups;
  }

  private static List<Map<String, Object>> placeholderList(int count) {
    var list = new ArrayList<Map<String, Object>>(count);
    for (int i = 0; i < count; i++) {
      list.add(Map.of());
    }
    return list;
  }

  private static Map<String, Object> buildRenderInfo(
      String itemId, int visible, String petInfoId, List<Map<String, Float>> channelColors) {
    var info = new LinkedHashMap<String, Object>();
    info.put("ItemId", itemId);
    info.put("OptionId", "");
    info.put("EnhanceLevel", 0);
    info.put("Durability", 100.0f);
    info.put("IsVisible", visible);
    info.put("IsBroken", 0);
    info.put("GradeId", "RARE");
    info.put("GivenName", "");
    info.put("PetInfoId", petInfoId);
    info.put("PetExp", 0);
    info.put("ChannelColors", channelColors);
    return info;
  }

  private static Map<String, Object> minimalOtherPlayerMap(List<Map<String, Object>> renderInfos) {
    var player = new LinkedHashMap<String, Object>();
    player.put("Serial", 1001L);
    player.put("ActorId", "WardrobeHero");
    player.put("Position", Map.of("X", 0f, "Y", 0f, "Z", 0f));
    player.put("Direction", Map.of("X", 0f, "Z", 1f));
    player.put("ObjectType", 1L);
    player.put("Level", 50L);
    player.put("MaxHp", 2000L);
    player.put("MaxMp", 1000L);
    player.put("ClassType", "WARRIOR");
    player.put("OidPlayer", 1L);
    player.put("PetSerials", List.of());
    player.put("VehicleHash", 0L);
    player.put("VehicleSerial", 0L);
    player.put(
        "CustomizingData",
        Map.of("CustomizingPartDatas", List.of(), "SelectedSkinColorIndex", 0L));
    player.put("SelectedTitleIds", List.of());
    player.put("IsOvercome", 0L);
    player.put("TransformNpcHash", 0L);

    var root = new LinkedHashMap<String, Object>();
    root.put("Player", player);
    root.put("Status", List.of());
    root.put("MinimumEquipRenderInfos", renderInfos);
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

  private static Path writeStandardCatalog(Path work) throws Exception {
    Path root = work.resolve("std-catalog");
    writeXmlCatalog(
        root,
        """
        <item><key value="0"/><value value="(0.9, 0.8, 0.7, 1.0)"/></item>
        <item><key value="1"/><value value="(0.25, 0.75, 0.5, 1.0)"/></item>
        <item><key value="2"/><value value="(0.1, 0.5, 0.9, 1.0)"/></item>
        <item><key value="3"/><value value="(0.4, 0.2, 0.6, 0.8)"/></item>
        """);
    return root;
  }

  private static Path writeNoZeroCatalog(Path work) throws Exception {
    Path root = work.resolve("no-zero-catalog");
    writeXmlCatalog(
        root,
        """
        <item><key value="1"/><value value="(0.25, 0.75, 0.5, 1.0)"/></item>
        <item><key value="2"/><value value="(0.1, 0.5, 0.9, 1.0)"/></item>
        """);
    return root;
  }

  private static void writeXmlCatalog(Path root, String colorItems) throws Exception {
    Path dbDir = root.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("AvatarDyeColorInfo.xml"),
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + colorItems
            + "</ColorInfoList></AvatarDyeColorInfo></Root>");
    Files.writeString(
        dbDir.resolve("GuildInfo.xml"),
        """
        <Root><GuildInfo>
          <MaxLevel value="1"/>
          <XpTable><item value="0"/></XpTable>
          <ConnectionGainGuildXp value="5"/>
          <SpentFatigueGainGuildXp value="1"/>
          <SpGainPerLevelUp value="1"/>
          <Skills><item><Id value="G1"/></item></Skills>
        </GuildInfo></Root>
        """);
  }

  private static void requireRgba(
      Map<String, Float> actual, float r, float g, float b, float a, String label) {
    require(
        Float.compare(actual.get("R"), r) == 0
            && Float.compare(actual.get("G"), g) == 0
            && Float.compare(actual.get("B"), b) == 0
            && Float.compare(actual.get("A"), a) == 0,
        label + " expected=(" + r + "," + g + "," + b + "," + a + ") actual=" + actual);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L070 fuzz assertion failed: " + message);
    }
    checks++;
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temp directory in test harness.
                }
              });
    }
  }
}
