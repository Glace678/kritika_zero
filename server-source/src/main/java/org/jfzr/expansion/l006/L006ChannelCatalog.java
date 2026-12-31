/* 【模块职责】维护受控自动对战公开频道目录、白名单地图映射与隐藏/私密/测试/幽灵房可见性守卫。
 * 【上游入口与下游输出】供 L006AutoBattleChannelService 与 L006ChannelRequestGuard 只读查询，不访问数据库。
 * 【线程模型与不变量】构造后完全不可变，频道按 channelId 升序排列，每个白名单 stageId 仅归属一个公开频道。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整频道目录或过滤前缀后，运行 L006AutoBattleChannelTest 校验白名单与防探测用例。
 */

package org.jfzr.expansion.l006;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Controlled public auto-battle channel catalog and hidden/test/ghost room visibility guard. */
public final class L006ChannelCatalog {
  private static final List<String> BLOCKED_PREFIXES =
      List.of("TEST_", "GM_", "HIDDEN_", "PRIVATE_");

  private static final L006ChannelCatalog DEFAULT_CATALOG =
      new L006ChannelCatalog(
          List.of(
              new ChannelDefinition(101, "新手自动对战频道", 0, 50, Set.of("RgCd01_St01")),
              new ChannelDefinition(102, "进阶自动对战频道", 15_000, 50, Set.of("RgCd01_St02")),
              new ChannelDefinition(103, "精英自动对战频道", 50_000, 40, Set.of("RgCd02_St01")),
              new ChannelDefinition(104, "巅峰自动对战频道", 120_000, 30, Set.of("RgCd02_St02"))));

  public record ChannelDefinition(
      int channelId,
      String channelName,
      int minCombatPower,
      int maxRooms,
      Set<String> allowedStageIds) {
    public ChannelDefinition {
      if (channelId <= 0) {
        throw new IllegalArgumentException("channelId must be positive: " + channelId);
      }
      if (channelName == null || channelName.isBlank()) {
        throw new IllegalArgumentException("channelName must not be blank");
      }
      if (minCombatPower < 0 || minCombatPower > L006ChannelRequestGuard.MAX_COMBAT_POWER) {
        throw new IllegalArgumentException("minCombatPower out of bounds: " + minCombatPower);
      }
      if (maxRooms <= 0) {
        throw new IllegalArgumentException("maxRooms must be positive: " + maxRooms);
      }
      if (allowedStageIds == null || allowedStageIds.isEmpty()) {
        throw new IllegalArgumentException("allowedStageIds must not be empty");
      }
      allowedStageIds = Set.copyOf(allowedStageIds);
    }
  }

  private final List<ChannelDefinition> orderedChannels;
  private final Map<Integer, ChannelDefinition> channelsById;
  private final Map<String, Integer> stageToChannelId;

  public L006ChannelCatalog(List<ChannelDefinition> definitions) {
    if (definitions == null || definitions.isEmpty()) {
      throw new IllegalArgumentException("channel definitions must not be empty");
    }
    List<ChannelDefinition> sorted = new ArrayList<>(definitions);
    sorted.sort(Comparator.comparingInt(ChannelDefinition::channelId));
    Map<Integer, ChannelDefinition> byId = new LinkedHashMap<>();
    Map<String, Integer> byStage = new HashMap<>();
    for (ChannelDefinition def : sorted) {
      if (byId.putIfAbsent(def.channelId(), def) != null) {
        throw new IllegalArgumentException("duplicate channelId: " + def.channelId());
      }
      registerStages(def, byStage);
    }
    this.orderedChannels = List.copyOf(sorted);
    this.channelsById = Map.copyOf(byId);
    this.stageToChannelId = Map.copyOf(byStage);
  }

  private static void registerStages(ChannelDefinition def, Map<String, Integer> byStage) {
    for (String stageId : def.allowedStageIds()) {
      if (stageId == null || stageId.isBlank() || hasBlockedPrefix(stageId)) {
        throw new IllegalArgumentException("invalid public stageId: " + stageId);
      }
      if (byStage.putIfAbsent(stageId, def.channelId()) != null) {
        throw new IllegalArgumentException("duplicate public stageId: " + stageId);
      }
    }
  }

  public static L006ChannelCatalog defaultCatalog() {
    return DEFAULT_CATALOG;
  }

  public List<ChannelDefinition> channels() {
    return orderedChannels;
  }

  public boolean hasChannel(int channelId) {
    return channelsById.containsKey(channelId);
  }

  public ChannelDefinition channel(int channelId) {
    return channelsById.get(channelId);
  }

  public Integer channelIdForStage(String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return null;
    }
    return stageToChannelId.get(stageId);
  }

  public boolean isPublicRoom(String title, String stageId, int ownerId, boolean ownerAlive) {
    if (ownerId <= 0 || !ownerAlive) {
      return false;
    }
    if (!isCleanPublicText(title) || !isCleanPublicText(stageId)) {
      return false;
    }
    if (hasBlockedPrefix(title) || hasBlockedPrefix(stageId)) {
      return false;
    }
    return stageToChannelId.containsKey(stageId);
  }

  public static boolean hasBlockedPrefix(String value) {
    if (value == null) {
      return true;
    }
    String normalized = value.strip().toUpperCase(Locale.ROOT);
    for (String prefix : BLOCKED_PREFIXES) {
      if (normalized.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isCleanPublicText(String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    return value.chars().noneMatch(Character::isISOControl);
  }
}
