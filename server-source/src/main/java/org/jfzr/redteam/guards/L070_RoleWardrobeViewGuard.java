// 【模块职责】为 RoleWardrobeView 提供染色目录空值回退、通道过滤、缺色号降级、场景字段空值防御、装备组槽位越界守卫及过期时装联动过滤。
// 【上游入口与下游输出】供 RoleWardrobeView（0xBBF5/0x1DD9/0x5EEB 编码路径）与 GameBatch 单行委托，复用 AppearanceCatalog 与 L070_P3WornAppearanceGuard 输出安全 RGBA、安全场景字段与有效穿戴列表。
// 【线程模型与不变量】无状态纯函数/只读查询工具类，线程安全；永不因空目录、脏色号、非法通道、空场景字段或越界 tab/slot 抛出 NPE/CCE/ISE/IOOBE。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 CharacterAppearanceService、AppearanceCatalog 及 L070_P3WornAppearanceGuard 语义一致，修改后运行 L070_RoleWardrobeViewFuzzTest 与 test.py。

package org.jfzr.redteam.guards;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.Phase3Gear;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fault-tolerance guard capsule for {@code RoleWardrobeView} wardrobe encoding paths.
 *
 * <p>Aligns {@code RoleWardrobeView.wardrobeColors} and {@code
 * RoleWardrobeView.withWardrobeRoleFields} with the safe fallback semantics established by {@code
 * CharacterAppearanceService} and {@link AppearanceCatalog}.
 */
public final class L070_RoleWardrobeViewGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L070_RoleWardrobeViewGuard.class);

  private L070_RoleWardrobeViewGuard() {}

  /**
   * Returns {@code catalog} if non-null; otherwise logs a warning and falls back to {@link
   * AppearanceCatalog#fallback()}.
   */
  public static AppearanceCatalog resolveSafeCatalog(AppearanceCatalog catalog) {
    if (catalog != null) {
      return catalog;
    }
    LOG.warn("Wardrobe appearance catalog is null; falling back to AppearanceCatalog.fallback()");
    return AppearanceCatalog.fallback();
  }

  /**
   * Safely resolves per-channel RGBA maps ({@code R/G/B/A}) for wardrobe render frames.
   *
   * <p>Filters channel keys via {@link AppearanceCatalog#isValidChannel(int)}, falls back to {@link
   * AppearanceCatalog#fallback()} when {@code catalog} is null, and delegates color lookup to
   * {@link AppearanceCatalog#resolveColor(int)} so missing color {@code 0} or retired color IDs
   * degrade cleanly to {@link AppearanceCatalog#DEFAULT_RGBA} without throwing.
   */
  public static List<Map<String, Float>> resolveSafeWardrobeColors(
      AppearanceCatalog catalog, Map<Integer, Integer> channels) {
    if (channels == null || channels.isEmpty()) {
      return List.of();
    }
    int maxChannel = findMaxValidChannel(channels);
    if (maxChannel < 0) {
      return List.of();
    }
    AppearanceCatalog safeCatalog = resolveSafeCatalog(catalog);
    var colors = new ArrayList<Map<String, Float>>(maxChannel + 1);
    for (int ch = 0; ch <= maxChannel; ch++) {
      Integer rawColor = channels.get(ch);
      int colorIndex = rawColor != null ? rawColor : 0;
      List<Float> rgba = safeCatalog.resolveColor(colorIndex);
      if (rgba == null || rgba.size() < 4) {
        rgba = AppearanceCatalog.DEFAULT_RGBA;
      }
      colors.add(
          Map.of("R", rgba.get(0), "G", rgba.get(1), "B", rgba.get(2), "A", rgba.get(3)));
    }
    return List.copyOf(colors);
  }

  /**
   * Checks whether {@code (tab, slot)} is both a valid wardrobe wear slot according to {@link
   * AppearanceCatalog#isValidWearSlot(int, int)} and safely within {@code [0, groupCount)} and
   * {@code [0, entryCount)}.
   */
  public static boolean isSafeEquipGroupTarget(
      int tab, int slot, int groupCount, int entryCount) {
    boolean validSlot = AppearanceCatalog.isValidWearSlot(tab, slot);
    boolean inBounds = tab >= 0 && tab < groupCount && slot >= 0 && slot < entryCount;
    if (validSlot && inBounds) {
      return true;
    }
    LOG.warn(
        "Skipping out-of-bounds wardrobe equip target: tab={}, slot={}, groupCount={}, entryCount={}",
        tab,
        slot,
        groupCount,
        entryCount);
    return false;
  }

  /**
   * Convenience overload for 1-line loop-top wiring in {@code
   * RoleWardrobeView.withWardrobeRoleFields}, validating {@code groups}, {@code groups.get(tab)},
   * its {@code "Value"} list, and {@link #isSafeEquipGroupTarget(int, int, int, int)}.
   */
  public static boolean isSafeEquipGroupTarget(
      List<Map<String, Object>> groups, int tab, int slot) {
    if (groups == null || tab < 0 || tab >= groups.size()) {
      LOG.warn(
          "Skipping wardrobe equip target due to null or short groups list: tab={}, slot={}, groupCount={}",
          tab,
          slot,
          groups == null ? -1 : groups.size());
      return false;
    }
    Map<String, Object> group = groups.get(tab);
    Object rawEntries = group != null ? group.get("Value") : null;
    if (!(rawEntries instanceof List<?> entries)) {
      LOG.warn(
          "Skipping wardrobe equip target due to missing Value list: tab={}, slot={}", tab, slot);
      return false;
    }
    return isSafeEquipGroupTarget(tab, slot, groups.size(), entries.size());
  }

  /**
   * Safely extracts a non-empty {@code Player.ActorId} from decoded scene packet values without
   * throwing {@link NullPointerException} or {@link ClassCastException}.
   */
  public static String resolveSceneActorId(Map<String, Object> vals) {
    if (vals == null) {
      LOG.warn("Scene wardrobe values map is null; skipping scene wardrobe projection");
      return null;
    }
    Object rawPlayer = vals.get("Player");
    if (!(rawPlayer instanceof Map<?, ?> player)) {
      LOG.warn("Scene wardrobe Player field is missing or not a Map; skipping projection");
      return null;
    }
    Object rawActorId = player.get("ActorId");
    if (!(rawActorId instanceof String actorId) || actorId.isEmpty()) {
      LOG.warn("Scene wardrobe Player.ActorId is missing, empty, or not a String; skipping");
      return null;
    }
    return actorId;
  }

  /**
   * Safely copies {@code MinimumEquipRenderInfos} from decoded scene packet values into a mutable
   * {@link ArrayList}, returning an empty mutable list when missing or malformed.
   */
  @SuppressWarnings("unchecked")
  public static List<Map<String, Object>> copySafeMinimumEquipRenderInfos(
      Map<String, Object> vals) {
    if (vals == null) {
      LOG.warn("Scene wardrobe values map is null; returning empty MinimumEquipRenderInfos");
      return new ArrayList<>();
    }
    Object rawInfos = vals.get("MinimumEquipRenderInfos");
    if (!(rawInfos instanceof List<?> infos)) {
      LOG.warn(
          "Scene wardrobe MinimumEquipRenderInfos is missing or not a List; returning empty list");
      return new ArrayList<>();
    }
    var copied = new ArrayList<Map<String, Object>>(infos.size());
    for (Object entry : infos) {
      if (entry instanceof Map<?, ?> map) {
        copied.add((Map<String, Object>) map);
      } else {
        LOG.warn("Ignoring malformed non-Map entry inside MinimumEquipRenderInfos");
      }
    }
    return copied;
  }

  /**
   * Filters {@code rawWorn} using {@link Clock#systemUTC()} by removing expired/malformed timed
   * items via {@link L070_P3WornAppearanceGuard#filterActiveWorn} and rejecting out-of-bounds wear
   * slots via {@link AppearanceCatalog#isValidWearSlot(int, int)}.
   */
  public static List<Phase3Gear.Worn> filterActiveAndSafeWorn(
      Database db, long characterId, List<Phase3Gear.Worn> rawWorn) {
    return filterActiveAndSafeWorn(db, characterId, rawWorn, Clock.systemUTC());
  }

  /**
   * Filters {@code rawWorn} against {@code db} and {@code clock} by delegating expiration checks to
   * {@link L070_P3WornAppearanceGuard#filterActiveWorn(Database, long, List, Clock)} and then
   * validating each wear slot with {@link AppearanceCatalog#isValidWearSlot(int, int)}.
   */
  public static List<Phase3Gear.Worn> filterActiveAndSafeWorn(
      Database db, long characterId, List<Phase3Gear.Worn> rawWorn, Clock clock) {
    if (rawWorn == null || rawWorn.isEmpty()) {
      return List.of();
    }
    List<Phase3Gear.Worn> activeWorn =
        L070_P3WornAppearanceGuard.filterActiveWorn(db, characterId, rawWorn, clock);
    if (activeWorn.isEmpty()) {
      return List.of();
    }
    var safeWorn = new ArrayList<Phase3Gear.Worn>(activeWorn.size());
    for (Phase3Gear.Worn worn : activeWorn) {
      if (worn == null) {
        continue;
      }
      if (!AppearanceCatalog.isValidWearSlot(worn.tab(), worn.slot())) {
        LOG.warn(
            "Skipping out-of-bounds wardrobe worn entry: characterId={}, tab={}, slot={}, instance={}",
            characterId,
            worn.tab(),
            worn.slot(),
            worn.instance());
        continue;
      }
      safeWorn.add(worn);
    }
    return List.copyOf(safeWorn);
  }

  private static int findMaxValidChannel(Map<Integer, Integer> channels) {
    int maxChannel = -1;
    for (Integer key : channels.keySet()) {
      if (key == null || !AppearanceCatalog.isValidChannel(key)) {
        LOG.warn("Ignoring invalid wardrobe dye channel: {}", key);
        continue;
      }
      if (key > maxChannel) {
        maxChannel = key;
      }
    }
    return maxChannel;
  }
}
