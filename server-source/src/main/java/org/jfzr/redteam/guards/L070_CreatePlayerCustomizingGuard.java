/* 【模块职责】校验创角请求中的职业、性别与自定义外观索引，并对历史持久化脏索引提供安全夹紧。
 * 【上游入口与下游输出】供 CharacterLifecycle.onCreatePlayer、RoleAppearanceValues 读取侧及红队压测套件调用；复用 PlayerManagement、AppearanceCatalog 与 AppearanceWireCheck 公开契约。
 * 【线程模型与不变量】纯无状态静态方法且线程安全；只读不写库、不改既有协议字节序，合法性别严格限定为 {1, 2}，所有外观与肤色索引必须非负且不越界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整默认上界或校验规则后，执行 server-source/build.py 与 org.jfzr.redteam.fuzz.L070_CreatePlayerCustomizingFuzzTest 验证。
 */

package org.jfzr.redteam.guards;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.AppearanceWireCheck;
import org.jfzr.protocol.PlayerManagement;

public final class L070_CreatePlayerCustomizingGuard {
  public static final int GENDER_MALE = 1;
  public static final int GENDER_FEMALE = 2;
  public static final int DEFAULT_MAX_MESH_INDEX = 63;
  public static final int DEFAULT_MAX_COLOR_INDEX = 63;
  public static final int DEFAULT_MAX_SKIN_INDEX = 31;
  private static final int MAX_SIGNED_BYTE_INDEX = Byte.MAX_VALUE;
  private static final Set<String> VALID_APPEARANCE_SLOTS =
      Set.copyOf(List.of(PlayerManagement.APPEARANCE_SLOTS));

  private L070_CreatePlayerCustomizingGuard() {}

  public static boolean verifyGender(int parsedGender) {
    return parsedGender == GENDER_MALE || parsedGender == GENDER_FEMALE;
  }

  public static boolean verifyCustomizing(
      int classType,
      PlayerManagement.Customizing customizing,
      int maxMeshIndex,
      int maxColorIndex,
      int maxSkinIndex) {
    if (!isValidClassAndBounds(classType, customizing, maxMeshIndex, maxColorIndex, maxSkinIndex)) {
      return false;
    }
    int skinIndex = customizing.skinIndex();
    if (skinIndex < 0 || skinIndex > maxSkinIndex) {
      return false;
    }
    List<Map<String, Object>> parts = customizing.parts();
    if (parts == null || parts.size() > PlayerManagement.APPEARANCE_SLOTS.length) {
      return false;
    }
    return verifyPartList(parts, maxMeshIndex, maxColorIndex);
  }

  public static boolean isValidCreateRequest(
      int classType, int parsedGender, PlayerManagement.Customizing customizing) {
    return isValidCreateRequest(
        classType,
        parsedGender,
        customizing,
        DEFAULT_MAX_MESH_INDEX,
        DEFAULT_MAX_COLOR_INDEX,
        DEFAULT_MAX_SKIN_INDEX);
  }

  public static boolean isValidCreateRequest(
      int classType,
      int parsedGender,
      PlayerManagement.Customizing customizing,
      int maxMeshIndex,
      int maxColorIndex,
      int maxSkinIndex) {
    return verifyGender(parsedGender)
        && verifyCustomizing(classType, customizing, maxMeshIndex, maxColorIndex, maxSkinIndex);
  }

  public static int clampPersistedIndex(int raw, int maxInclusive) {
    if (raw <= 0 || maxInclusive <= 0) {
      return 0;
    }
    if (raw > maxInclusive) {
      return maxInclusive;
    }
    return raw;
  }

  public static int resolveCatalogColorBound(AppearanceCatalog catalog, int fallbackMax) {
    int safeFallback = clampPersistedIndex(fallbackMax, MAX_SIGNED_BYTE_INDEX - 1);
    if (catalog == null || catalog.colors == null || catalog.colors.size() <= 1) {
      return safeFallback;
    }
    int maxKey = -1;
    for (Integer key : catalog.colors.keySet()) {
      if (key != null && key > maxKey) {
        maxKey = key;
      }
    }
    if (maxKey < 0) {
      return safeFallback;
    }
    return Math.min(maxKey, MAX_SIGNED_BYTE_INDEX - 1);
  }

  public static boolean verifyOtherPlayerCustomizingWire(
      byte[] payload, int maxMeshIndex, int maxColorIndex, int maxSkinIndex) {
    if (payload == null || maxMeshIndex < 0 || maxColorIndex < 0 || maxSkinIndex < 0) {
      return false;
    }
    Map<String, Object> decoded;
    try {
      decoded = AppearanceWireCheck.verifyOtherPlayerPacket(payload);
    } catch (AssertionError | IllegalArgumentException | IndexOutOfBoundsException failure) {
      return false;
    }
    Map<?, ?> player = asMap(decoded.get("Player"));
    Map<?, ?> customizingData = player == null ? null : asMap(player.get("CustomizingData"));
    if (customizingData == null) {
      return false;
    }
    return verifyDecodedCustomizingMap(customizingData, maxMeshIndex, maxColorIndex, maxSkinIndex);
  }

  private static boolean isValidClassAndBounds(
      int classType,
      PlayerManagement.Customizing customizing,
      int maxMeshIndex,
      int maxColorIndex,
      int maxSkinIndex) {
    if (classType < 1 || classType > PlayerManagement.MAX_CLASS_TYPE || customizing == null) {
      return false;
    }
    return maxMeshIndex >= 0
        && maxMeshIndex <= MAX_SIGNED_BYTE_INDEX
        && maxColorIndex >= 0
        && maxColorIndex <= MAX_SIGNED_BYTE_INDEX
        && maxSkinIndex >= 0;
  }

  private static boolean verifyPartList(
      List<Map<String, Object>> parts, int maxMeshIndex, int maxColorIndex) {
    Set<String> seenSlots = new HashSet<>(parts.size());
    for (Map<String, Object> part : parts) {
      if (!verifySinglePart(part, seenSlots, maxMeshIndex, maxColorIndex)) {
        return false;
      }
    }
    return true;
  }

  private static boolean verifySinglePart(
      Map<?, ?> part, Set<String> seenSlots, int maxMeshIndex, int maxColorIndex) {
    if (part == null) {
      return false;
    }
    Object rawPartType = part.get("PartType");
    if (!(rawPartType instanceof String partType)) {
      return false;
    }
    if (!VALID_APPEARANCE_SLOTS.contains(partType) || !seenSlots.add(partType)) {
      return false;
    }
    return isIntegralInRange(part.get("SelectedMeshInfoIndex"), 0, maxMeshIndex)
        && isIntegralInRange(part.get("SelectedPart1ColorIndex"), 0, maxColorIndex)
        && isIntegralInRange(part.get("SelectedPart2ColorIndex"), 0, maxColorIndex);
  }

  private static boolean verifyDecodedCustomizingMap(
      Map<?, ?> customizingData, int maxMeshIndex, int maxColorIndex, int maxSkinIndex) {
    if (!isIntegralInRange(customizingData.get("SelectedSkinColorIndex"), 0, maxSkinIndex)) {
      return false;
    }
    Object rawParts = customizingData.get("CustomizingPartDatas");
    if (!(rawParts instanceof List<?> entries)
        || entries.size() > PlayerManagement.APPEARANCE_SLOTS.length) {
      return false;
    }
    Set<String> seenSlots = new HashSet<>(entries.size());
    for (Object entry : entries) {
      Map<?, ?> wrapper = asMap(entry);
      Map<?, ?> value = wrapper == null ? null : asMap(wrapper.get("Value"));
      if (!verifySinglePart(value, seenSlots, maxMeshIndex, maxColorIndex)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isIntegralInRange(Object value, int minInclusive, int maxInclusive) {
    if (!(value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long)) {
      return false;
    }
    long numeric = ((Number) value).longValue();
    return numeric >= minInclusive && numeric <= maxInclusive;
  }

  private static Map<?, ?> asMap(Object value) {
    if (value instanceof Map<?, ?> map) {
      return map;
    }
    return null;
  }
}
