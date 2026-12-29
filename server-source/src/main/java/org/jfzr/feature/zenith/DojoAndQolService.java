/* 【模块职责】提供练功房秒伤/受击帧遥测、毫秒级配装快照切换、高价值词条防误分解与零重载重开令牌。
 * 【上游入口与下游输出】供游戏会话与管理端调用，返回防误拆保护判定、配装预设快照与 DPS 统计。
 * 【线程模型与不变量】按 characterId 隔离状态，采用 ConcurrentHashMap 保证多线程并发读取安全。
 * 【安全修改指南（供人类与轻量 AI 阅读）】防误拆规则只收紧不放松，绝不绕过服务端装备归属校验。
 */

package org.jfzr.feature.zenith;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class DojoAndQolService {
  public record GearItemDescriptor(
      long uid, int rarityTier, int enhanceLevel, Set<String> rareAffixes, boolean manualLock) {}

  public record SalvageDecision(boolean blocked, String reason) {}

  public record
      LoadoutPreset(int slotIndex, String name, List<Long> equippedItemUids, List<Integer> skillIds) {
  }

  public record InstantRestartToken(long tokenId, String stageId, long resetLatencyMicros) {}

  public record DojoTelemetry(
      long totalDamage, int hitCount, int superArmorBreaks, double durationSec, double dps) {}

  private static final Set<String> PROTECTED_AFFIXES =
      Set.of("BOSS_DAMAGE", "CRIT_DAMAGE_MAX", "COOLDOWN_REDUCTION", "ELEMENTAL_PENETRATION");

  private final Map<Long, Map<Integer, LoadoutPreset>> presets = new ConcurrentHashMap<>();
  private final AtomicLong restartSeq = new AtomicLong(1L);

  /** 仅创建本线程独占的教学房，绝不修改原版实时房间或玩家 HP。 */
  public org.jfzr.feature.dojo.SparringRoom openSparring(
      int level, org.jfzr.feature.dojo.SparringRoom.Mode mode) {
    return new org.jfzr.feature.dojo.SparringRoom(level, mode);
  }

  public SalvageDecision evaluateAntiSalvage(GearItemDescriptor item) {
    if (item == null) {
      throw new IllegalArgumentException("GearItemDescriptor required");
    }
    if (item.manualLock()) {
      return new SalvageDecision(true, "MANUAL_VAULT_LOCK");
    }
    if (item.rarityTier() >= 4) {
      return new SalvageDecision(true, "LEGENDARY_OR_MYTHIC_PROTECTED");
    }
    if (item.enhanceLevel() >= 12) {
      return new SalvageDecision(true, "HIGH_ENHANCE_PROTECTED");
    }
    if (item.rareAffixes() != null) {
      for (String affix : item.rareAffixes()) {
        if (PROTECTED_AFFIXES.contains(affix)) {
          return new SalvageDecision(true, "RARE_AFFIX_" + affix);
        }
      }
    }
    return new SalvageDecision(false, "SAFE_TO_SALVAGE");
  }

  public LoadoutPreset savePreset(
      long characterId, int slotIndex, String name, List<Long> items, List<Integer> skills) {
    if (characterId <= 0 || slotIndex < 0 || slotIndex >= 8
        || name == null || name.isBlank() || items == null || skills == null) {
      throw new IllegalArgumentException("Valid characterId, preset slot 0..7, name, items, skills required");
    }
    LoadoutPreset preset =
        new LoadoutPreset(slotIndex, name.strip(), List.copyOf(items), List.copyOf(skills));
    presets.computeIfAbsent(characterId, k -> new ConcurrentHashMap<>()).put(slotIndex, preset);
    return preset;
  }

  public LoadoutPreset swapPreset(long characterId, int slotIndex) {
    Map<Integer, LoadoutPreset> bySlot = presets.get(characterId);
    if (bySlot == null || !bySlot.containsKey(slotIndex)) {
      throw new IllegalArgumentException("Preset slot empty: " + slotIndex);
    }
    return bySlot.get(slotIndex);
  }

  public InstantRestartToken issueZeroReloadRestart(String stageId, long resetStartNanos) {
    long elapsedUs = Math.max(1L, (System.nanoTime() - resetStartNanos) / 1_000L);
    return new InstantRestartToken(restartSeq.getAndIncrement(), stageId, elapsedUs);
  }

  public DojoTelemetry aggregateDojo(
      List<Long> hitDamages, int superArmorBreaks, double durationSec) {
    long total = 0L;
    for (long d : hitDamages) {
      total += Math.max(0L, d);
    }
    double safeSec = Math.max(0.05, durationSec);
    return new DojoTelemetry(
        total, hitDamages.size(), Math.max(0, superArmorBreaks), safeSec, total / safeSec);
  }
}
