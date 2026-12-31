// 【模块职责】离线核对时装可见性、颜色和渲染槽位的协议快照。
// 【上游入口与下游输出】CLI 读取合成场景文件，以 RoleScenePlayerNativeCodec 解码。
// 【线程模型与不变量】独立运行只比较输入，不将显示对齐当成落库成功。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更槽位或颜色字段应保留隐藏及不同通道的回归。

package org.jfzr.feature;

import java.nio.file.*;
import java.util.*;
import org.jfzr.protocol.*;

/** Tests only: independently consume complete native TCP bodies saved by the loopback client. */
public final class AppearanceWireCheck {
  public static final int MAX_CREATE_PART_INDEX = 127;
  public static final int MAX_CREATE_SKIN_INDEX = 63;
  private static final Set<String> VALID_APPEARANCE_SLOTS =
      Set.of(PlayerManagement.APPEARANCE_SLOTS);

  public static boolean isValidCreateGender(int playerGender) {
    return playerGender == 1 || playerGender == 2;
  }

  public static boolean isValidCreateCustomizing(PlayerManagement.Customizing customizing) {
    if (customizing == null || customizing.parts() == null) {
      return false;
    }
    List<Map<String, Object>> parts = customizing.parts();
    if (parts.isEmpty() || parts.size() > PlayerManagement.APPEARANCE_SLOTS.length) {
      return false;
    }
    int skinIndex = customizing.skinIndex();
    if (skinIndex < 0 || skinIndex > MAX_CREATE_SKIN_INDEX) {
      return false;
    }
    Set<String> seenParts = new HashSet<>(parts.size());
    for (Map<String, Object> part : parts) {
      if (!isValidCreatePart(part, seenParts)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isValidCreatePart(Map<String, Object> part, Set<String> seenParts) {
    if (part == null) {
      return false;
    }
    Object rawPartType = part.get("PartType");
    if (!(rawPartType instanceof String partType) || partType.isEmpty()) {
      return false;
    }
    if (!VALID_APPEARANCE_SLOTS.contains(partType) || !seenParts.add(partType)) {
      return false;
    }
    return isValidCreatePartIndex(part.get("SelectedMeshInfoIndex"))
        && isValidCreatePartIndex(part.get("SelectedPart1ColorIndex"))
        && isValidCreatePartIndex(part.get("SelectedPart2ColorIndex"));
  }

  private static boolean isValidCreatePartIndex(Object raw) {
    if (!(raw instanceof Number number)) {
      return false;
    }
    long value = number.longValue();
    return value >= 0L && value <= MAX_CREATE_PART_INDEX;
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> m(Object value) {
    return (Map<String, Object>) value;
  }

  private static List<?> list(Map<String, Object> lookup, String key) {
    return (List<?>) lookup.get(key);
  }

  private static long integer(Object value) {
    return ((Number) value).longValue();
  }

  private static void verifyScene(Path dir, int slot, String[] args) throws Exception {
    byte[] raw = Files.readAllBytes(dir.resolve("scene.bin"));
    var scene = verifySceneRenderPacket(raw);
    boolean av = false, pt = false;
    for (Object value : list(scene, "MinimumEquipRenderInfos")) {
      var pair = m(value);
      var key = m(pair.get("Key"));
      var lookup = m(pair.get("Value"));
      if (integer(key.get("Tab")) == 1 && integer(key.get("Slot")) == slot) {
        check(
            args[2].equals(lookup.get("ItemId")) && integer(lookup.get("IsVisible")) == 1,
            "scene visible avatar");
        var channelColors = list(lookup, "ChannelColors");
        check(!channelColors.isEmpty(), "scene dye channels present");
        var currentLookup = m(channelColors.get(0));
        String[] rgba = {"R", "G", "B", "A"};
        for (int i = 0; i < 4; i++) {
          check(
              Float.compare(
                      ((Number) currentLookup.get(rgba[i])).floatValue(),
                      Float.parseFloat(args[6 + i]))
                  == 0,
              "scene dye " + rgba[i]);
        }
        av = true;
      }
      if (integer(key.get("Tab")) == 3 && integer(key.get("Slot")) == 0) {
        check(
            args[3].equals(lookup.get("ItemId")) && args[4].equals(lookup.get("PetInfoId")),
            "scene pet definition");
        pt = true;
      }
    }
    check(av && pt, "both native render entries");
  }

  public static Map<String, Object> verifySceneRenderPacket(byte[] payload) {
    check(payload != null && payload.length > 0, "empty scene packet");
    var decoded = RoleScenePlayerNativeCodec.decode(payload).values();
    verifyRenderEntries(list(decoded, "MinimumEquipRenderInfos"));
    byte[] reencoded = RoleScenePlayerNativeCodec.encode(decoded);
    check(Arrays.equals(payload, reencoded), "scene packet byte boundary mismatch");
    return decoded;
  }

  public static Map<String, Object> verifyOtherPlayerPacket(byte[] payload) {
    check(payload != null && payload.length > 0, "empty other-player packet");
    var decoded = RoleOtherPlayerNativeCodec.decode(payload).values();
    verifyRenderEntries(list(decoded, "MinimumEquipRenderInfos"));
    verifyHiddenEquipments(list(decoded, "HiddenEquipments"));
    byte[] reencoded = RoleOtherPlayerNativeCodec.encode(decoded);
    check(Arrays.equals(payload, reencoded), "other-player packet byte boundary mismatch");
    return decoded;
  }

  public static Map<String, Object> verifyRoleEquipGroupsPacket(byte[] payload) {
    check(payload != null && payload.length > 0, "empty equip-groups packet");
    var decoded = RolePartialNativeCodec.decode(48117, payload).values();
    var groups = list(decoded, "EquipItems");
    check(groups != null && !groups.isEmpty(), "missing equip groups");
    for (Object groupObj : groups) {
      verifyEquipGroup(m(groupObj));
    }
    byte[] reencoded = RolePartialNativeCodec.encode(48117, decoded);
    check(Arrays.equals(payload, reencoded), "equip-groups packet byte boundary mismatch");
    return decoded;
  }

  public static Map<String, Object> verifyVisibleAvatarPacket(byte[] payload) {
    check(payload != null && payload.length > 0, "empty visible-avatar packet");
    var decoded = RolePartialNativeCodec.decode(16326, payload).values();
    var visible = list(decoded, "VisibleAvatar");
    check(visible != null && visible.size() <= 2, "invalid VisibleAvatar list");
    var seenTabs = new HashSet<Integer>();
    for (Object tabEntry : visible) {
      int tab = verifyVisibleTab(m(tabEntry));
      check(seenTabs.add(tab), "duplicate VisibleAvatar tab " + tab);
    }
    byte[] reencoded = RolePartialNativeCodec.encode(16326, decoded);
    check(Arrays.equals(payload, reencoded), "visible-avatar packet byte boundary mismatch");
    return decoded;
  }

  private static void verifyHiddenEquipments(List<?> entries) {
    check(entries != null, "missing HiddenEquipments");
    check(entries.size() <= 32, "excess HiddenEquipments");
    var seenSelectors = new HashSet<Integer>();
    for (Object entryObj : entries) {
      var entry = m(entryObj);
      long selector = integer(entry.get("Key"));
      long hidden = integer(entry.get("Value"));
      check(selector >= 0 && selector <= 31, "invalid HiddenEquipments selector " + selector);
      check(hidden == 0 || hidden == 1, "invalid HiddenEquipments flag " + hidden);
      check(seenSelectors.add((int) selector), "duplicate HiddenEquipments selector " + selector);
    }
  }

  private static void verifyRenderEntries(List<?> entries) {
    check(entries != null, "missing MinimumEquipRenderInfos");
    var seen = new HashSet<String>();
    for (Object entryObj : entries) {
      var pair = m(entryObj);
      var key = m(pair.get("Key"));
      int tab = (int) integer(key.get("Tab"));
      int slot = (int) integer(key.get("Slot"));
      check(isValidRenderSlot(tab, slot), "invalid render slot tab=" + tab + " slot=" + slot);
      check(seen.add(tab + ":" + slot), "duplicate render slot tab=" + tab + " slot=" + slot);
      verifyRenderValue(m(pair.get("Value")));
    }
  }

  private static boolean isValidRenderSlot(int tab, int slot) {
    if (tab == 0) {
      return slot >= 0 && slot < 32;
    }
    return AppearanceCatalog.isValidWearSlot(tab, slot);
  }

  private static void verifyRenderValue(Map<String, Object> value) {
    Object itemId = value.get("ItemId");
    check(itemId instanceof String, "missing render ItemId");
    if (((String) itemId).isEmpty()) {
      return;
    }
    long isVisible = integer(value.get("IsVisible"));
    long isBroken = integer(value.get("IsBroken"));
    check(isVisible == 0 || isVisible == 1, "invalid IsVisible flag");
    check(isBroken == 0 || isBroken == 1, "invalid IsBroken flag");
    var colors = list(value, "ChannelColors");
    check(colors != null && colors.size() <= AppearanceCatalog.MAX_DYE_CHANNELS, "too many dye channels");
    for (Object colorObj : colors) {
      verifyRgbaMap(m(colorObj));
    }
  }

  private static void verifyRgbaMap(Map<String, Object> rgba) {
    for (String component : List.of("R", "G", "B", "A")) {
      Object raw = rgba.get(component);
      check(raw instanceof Number, "missing RGBA " + component);
      float val = ((Number) raw).floatValue();
      check(Float.isFinite(val), "non-finite RGBA " + component);
    }
  }

  private static void verifyEquipGroup(Map<String, Object> group) {
    var slots = list(group, "Value");
    check(slots != null, "missing equip group slots");
    for (Object slotObj : slots) {
      var item = m(m(slotObj).get("Item"));
      var dyeColors = list(item, "DyePartColors");
      if (dyeColors == null) {
        continue;
      }
      verifyDyePartColors(dyeColors);
    }
  }

  private static void verifyDyePartColors(List<?> dyeColors) {
    check(dyeColors.size() <= AppearanceCatalog.MAX_DYE_CHANNELS, "excess DyePartColors");
    var channels = new HashSet<Integer>();
    for (Object entryObj : dyeColors) {
      var entry = m(entryObj);
      int ch = (int) integer(entry.get("Key"));
      int color = (int) integer(entry.get("Value"));
      check(AppearanceCatalog.isValidChannel(ch), "invalid dye channel " + ch);
      check(color >= 0, "negative dye color " + color);
      check(channels.add(ch), "duplicate dye channel " + ch);
    }
  }

  private static int verifyVisibleTab(Map<String, Object> tabEntry) {
    int tab = (int) integer(tabEntry.get("Key"));
    check(tab == 1 || tab == 2, "invalid VisibleAvatar tab " + tab);
    var slots = list(tabEntry, "Value");
    check(slots != null && slots.size() <= AppearanceCatalog.AVATAR_SLOT_COUNT, "excess VisibleAvatar slots");
    var seenSlots = new HashSet<Integer>();
    for (Object slotObj : slots) {
      var slotEntry = m(slotObj);
      int slot = (int) integer(slotEntry.get("Key"));
      long flag = integer(slotEntry.get("Value"));
      check(AppearanceCatalog.isValidWearSlot(tab, slot), "invalid VisibleAvatar slot " + slot);
      check(flag == 0 || flag == 1, "invalid VisibleAvatar flag " + flag);
      check(seenSlots.add(slot), "duplicate VisibleAvatar slot " + slot);
    }
    return tab;
  }

  public static void main(String[] args) throws Exception {
    check(args != null && args.length >= 10, "expected 10 wire check arguments");
    Path dir = Path.of(args[0]);
    int slot = Integer.parseInt(args[1]), expectedHash = ItemHash.of(args[2]);
    var groups = verifyRoleEquipGroupsPacket(Files.readAllBytes(dir.resolve("groups.bin")));
    var avatar = m(m(list(m(list(groups, "EquipItems").get(1)), "Value").get(slot)).get("Item"));
    check(
        integer(avatar.get("ItemHash")) == Integer.toUnsignedLong(expectedHash),
        "selection item hash");
    var tint = list(avatar, "DyePartColors");
    check(
        tint.size() == 1
            && integer(m(tint.get(0)).get("Key")) == 0
            && integer(m(tint.get(0)).get("Value")) == 1,
        "persistent native selection dye");
    var pet = m(m(list(m(list(groups, "EquipItems").get(3)), "Value").get(0)).get("Item"));
    check(
        integer(pet.get("ItemHash")) == Integer.toUnsignedLong(ItemHash.of(args[3])),
        "selection pet item hash");
    verifyScene(dir, slot, args);
    var gd =
        m(
            GuildCodec.decode(21060, Files.readAllBytes(dir.resolve("guild.bin")))
                .values()
                .get("MyGuild"));
    var skills = list(gd, "Skills");
    check(!skills.isEmpty(), "guild skill list");
    var sk = m(m(skills.get(0)).get("Value"));
    check(
        args[5].equals(sk.get("Id"))
            && integer(sk.get("Level")) > 0
            && integer(gd.get("UsedSp")) > 0,
        "guild passive rank and SP");
    System.out.println(
        "AppearanceWireCheck: selection hashes and dye, scene visibility/color/pet,"
            + " guild native rank and spent SP");
  }
}
