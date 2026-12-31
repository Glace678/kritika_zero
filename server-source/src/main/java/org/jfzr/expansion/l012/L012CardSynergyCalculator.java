// 【模块职责】计算激活卡组单卡星级与同系列协同被动词条，优先兼容真实 CardCollectionInfo_CN.xml 并保留默认兜底。
// 【上下游】由 L012CardDeckPresetService 调用；委托 L012CardSynergyCatalogLoader 读取只读 XML 目录，不写库。
// 【线程模型与不变量】目录缓存采用 ConcurrentHashMap 按规范路径存储不可变快照；严禁魔改原版数值或产生 NaN/Infinity。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展计算规则时保持原版语义，改后运行 L012DeckPresetAndSynergyTest。
package org.jfzr.expansion.l012;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.feature.CollectionPassiveService;

public final class L012CardSynergyCalculator {
  public static final double DEFAULT_STAR_SCALE_PER_LEVEL = 0.1;
  private static final double FALLBACK_TWO_CARD_SYNERGY_RATIO = 0.05;
  private static final double FALLBACK_THREE_CARD_SYNERGY_RATIO = 0.10;
  private static final Map<Path, SynergyCatalog> CATALOG_CACHE = new ConcurrentHashMap<>();

  public record CardMeta(
      String cardId, Set<String> seriesTags, double starScale, Map<String, Double> baseStats) {}

  public record SynergyRule(
      String ruleId,
      String seriesTag,
      int requiredCount,
      int minStarLevel,
      int minTotalStarLevel,
      Map<String, Double> rewardStatus) {}

  public record EquippedCard(String cardId, int starLevel) {
    public EquippedCard {
      if (cardId == null || cardId.isBlank()) {
        throw new IllegalArgumentException("cardId must not be blank");
      }
      if (starLevel < 0) {
        throw new IllegalArgumentException("starLevel must be non-negative");
      }
    }
  }

  public record ActivatedSynergy(
      String ruleId,
      String seriesTag,
      int matchedCount,
      int requiredCount,
      Map<String, Double> bonusStats) {}

  public record SynergyResult(
      Map<String, Double> singleCardStats,
      Map<String, Double> synergyStats,
      Map<String, Double> totalStats,
      List<ActivatedSynergy> activatedSynergies) {}

  public record SynergyCatalog(Map<String, CardMeta> cards, List<SynergyRule> rules) {
    static final SynergyCatalog EMPTY = new SynergyCatalog(Map.of(), List.of());
  }

  private L012CardSynergyCalculator() {}

  public static void clearCache() {
    CATALOG_CACHE.clear();
  }

  public static SynergyCatalog catalog(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return SynergyCatalog.EMPTY;
    }
    Path key = Path.of(resourceRoot).toAbsolutePath().normalize();
    return CATALOG_CACHE.computeIfAbsent(key, L012CardSynergyCatalogLoader::loadCatalog);
  }

  public static SynergyResult calculate(String resourceRoot, List<EquippedCard> equippedCards) {
    if (equippedCards == null || equippedCards.isEmpty()) {
      return new SynergyResult(Map.of(), Map.of(), Map.of(), List.of());
    }
    SynergyCatalog cat = catalog(resourceRoot);
    Map<String, Map<String, Double>> fallbackCatalog =
        CollectionPassiveService.cardCatalog(resourceRoot);
    Map<String, EquippedCard> uniqueEquipped = deduplicate(equippedCards);
    Map<String, Double> singleStats =
        accumulateSingleCardStats(uniqueEquipped, cat, fallbackCatalog);
    List<ActivatedSynergy> activated = evaluateSynergies(uniqueEquipped, cat, fallbackCatalog);
    Map<String, Double> synergyStats = new LinkedHashMap<>();
    for (ActivatedSynergy synergy : activated) {
      mergeFinite(synergyStats, synergy.bonusStats(), 1.0);
    }
    Map<String, Double> totalStats = new LinkedHashMap<>();
    mergeFinite(totalStats, singleStats, 1.0);
    mergeFinite(totalStats, synergyStats, 1.0);
    return new SynergyResult(
        Collections.unmodifiableMap(singleStats),
        Collections.unmodifiableMap(synergyStats),
        Collections.unmodifiableMap(totalStats),
        List.copyOf(activated));
  }

  private static Map<String, EquippedCard> deduplicate(List<EquippedCard> equippedCards) {
    Map<String, EquippedCard> unique = new LinkedHashMap<>();
    for (EquippedCard card : equippedCards) {
      if (card != null && !unique.containsKey(card.cardId())) {
        unique.put(card.cardId(), card);
      }
    }
    return unique;
  }

  private static Map<String, Double> accumulateSingleCardStats(
      Map<String, EquippedCard> uniqueEquipped,
      SynergyCatalog cat,
      Map<String, Map<String, Double>> fallbackCatalog) {
    Map<String, Double> totals = new LinkedHashMap<>();
    for (EquippedCard equipped : uniqueEquipped.values()) {
      CardMeta meta = cat.cards().get(equipped.cardId());
      Map<String, Double> base = resolveBaseStats(meta, fallbackCatalog.get(equipped.cardId()));
      if (base.isEmpty()) {
        continue;
      }
      double scale = 1.0 + equipped.starLevel() * resolveStarScale(meta);
      if (!Double.isFinite(scale) || scale < 0.0) {
        throw new IllegalArgumentException("Invalid star scale for card: " + equipped.cardId());
      }
      mergeFinite(totals, base, scale);
    }
    return totals;
  }

  private static double resolveStarScale(CardMeta meta) {
    if (meta == null) {
      return DEFAULT_STAR_SCALE_PER_LEVEL;
    }
    if (meta.starScale() < 0.0) {
      throw new IllegalArgumentException("Negative star scale for card: " + meta.cardId());
    }
    return meta.starScale() > 0.0 ? meta.starScale() : DEFAULT_STAR_SCALE_PER_LEVEL;
  }

  private static Map<String, Double> resolveBaseStats(
      CardMeta meta, Map<String, Double> fallbackStats) {
    if (meta != null && !meta.baseStats().isEmpty()) {
      return meta.baseStats();
    }
    return fallbackStats == null ? Map.of() : fallbackStats;
  }

  private static List<ActivatedSynergy> evaluateSynergies(
      Map<String, EquippedCard> uniqueEquipped,
      SynergyCatalog cat,
      Map<String, Map<String, Double>> fallbackCatalog) {
    if (cat.rules().isEmpty()) {
      return evaluateDefaultFallbackSynergies(uniqueEquipped, cat, fallbackCatalog);
    }
    List<ActivatedSynergy> activated = new ArrayList<>();
    for (SynergyRule rule : cat.rules()) {
      int matchedCount = 0;
      int matchedStars = 0;
      for (EquippedCard equipped : uniqueEquipped.values()) {
        CardMeta meta = cat.cards().get(equipped.cardId());
        if (meta != null
            && meta.seriesTags().contains(rule.seriesTag())
            && equipped.starLevel() >= rule.minStarLevel()) {
          matchedCount++;
          matchedStars = Math.addExact(matchedStars, equipped.starLevel());
        }
      }
      if (matchedCount >= rule.requiredCount() && matchedStars >= rule.minTotalStarLevel()) {
        activated.add(
            new ActivatedSynergy(
                rule.ruleId(),
                rule.seriesTag(),
                matchedCount,
                rule.requiredCount(),
                rule.rewardStatus()));
      }
    }
    return activated;
  }

  private static List<ActivatedSynergy> evaluateDefaultFallbackSynergies(
      Map<String, EquippedCard> uniqueEquipped,
      SynergyCatalog cat,
      Map<String, Map<String, Double>> fallbackCatalog) {
    Map<String, Double> baseCombined = new LinkedHashMap<>();
    int matchedCards = 0;
    for (EquippedCard equipped : uniqueEquipped.values()) {
      CardMeta meta = cat.cards().get(equipped.cardId());
      Map<String, Double> base = resolveBaseStats(meta, fallbackCatalog.get(equipped.cardId()));
      if (!base.isEmpty()) {
        matchedCards++;
        mergeFinite(baseCombined, base, 1.0);
      }
    }
    if (matchedCards < 2 || baseCombined.isEmpty()) {
      return List.of();
    }
    double ratio =
        matchedCards >= 3 ? FALLBACK_THREE_CARD_SYNERGY_RATIO : FALLBACK_TWO_CARD_SYNERGY_RATIO;
    int required = matchedCards >= 3 ? 3 : 2;
    String ruleId = matchedCards >= 3 ? "CardCollection_3Set" : "CardCollection_2Set";
    Map<String, Double> bonus = new LinkedHashMap<>();
    mergeFinite(bonus, baseCombined, ratio);
    return List.of(
        new ActivatedSynergy(
            ruleId, "CardCollection", matchedCards, required, Collections.unmodifiableMap(bonus)));
  }

  private static void mergeFinite(
      Map<String, Double> target, Map<String, Double> delta, double multiplier) {
    for (var entry : delta.entrySet()) {
      double scaled = entry.getValue() * multiplier;
      double next = target.getOrDefault(entry.getKey(), 0.0) + scaled;
      if (!Double.isFinite(scaled) || !Double.isFinite(next)) {
        throw new IllegalArgumentException("Non-finite stat accumulation for " + entry.getKey());
      }
      if (next != 0.0) {
        target.put(entry.getKey(), next);
      }
    }
  }
}
