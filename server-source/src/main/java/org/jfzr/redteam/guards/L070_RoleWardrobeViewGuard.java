// 【模块职责】为 RoleWardrobeView 提供染色目录空值回退、通道过滤、缺色号降级与装备组槽位越界守卫。
// 【上游入口与下游输出】供 RoleWardrobeView（0xBBF5/0x1DD9/0x5EEB 编码路径）单行委托，复用 AppearanceCatalog 公开语义输出安全 RGBA 与槽位判定。
// 【线程模型与不变量】无状态纯函数工具类，线程安全；永不因空目录、脏色号、非法通道或越界 tab/slot 抛出 NPE/ISE/IOOBE。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 CharacterAppearanceService 及 AppearanceCatalog 语义一致，修改后运行 L070_RoleWardrobeViewFuzzTest 与 test.py。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.AppearanceCatalog;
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
