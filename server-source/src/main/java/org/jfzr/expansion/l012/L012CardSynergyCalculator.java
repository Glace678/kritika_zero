// 【模块职责】只读解析原版 Cards.xml 与 CardCollectionInfo_CN.xml，计算激活卡组单卡星级与同系列协同被动词条。
// 【上下游】由 L012CardDeckPresetService 调用；只读访问资源目录 XML 与 CollectionPassiveService.cardCatalog，不写库。
// 【线程模型与不变量】目录缓存采用 ConcurrentHashMap 按规范路径存储不可变快照；严禁魔改原版数值或产生 NaN/Infinity。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展 XML 字段时保持 XXE 防护与原版语义，改后运行 L012DeckPresetAndSynergyTest。
package org.jfzr.expansion.l012;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jfzr.feature.CollectionPassiveService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

public final class L012CardSynergyCalculator {
  private static final Logger log = LoggerFactory.getLogger(L012CardSynergyCalculator.class);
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

  private record LoadOutcome(SynergyCatalog catalog, boolean complete) {}

  private L012CardSynergyCalculator() {}

  public static void clearCache() {
    CATALOG_CACHE.clear();
  }

  public static SynergyCatalog catalog(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return SynergyCatalog.EMPTY;
    }
    Path key = Path.of(resourceRoot).toAbsolutePath().normalize();
    SynergyCatalog cached = CATALOG_CACHE.get(key);
    if (cached != null) {
      return cached;
    }
    LoadOutcome outcome = loadCatalog(key);
    if (outcome.complete()) {
      SynergyCatalog previous = CATALOG_CACHE.putIfAbsent(key, outcome.catalog());
      return previous != null ? previous : outcome.catalog();
    }
    return outcome.catalog();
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
    List<ActivatedSynergy> activated = evaluateSynergies(uniqueEquipped, cat);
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
      double scale = meta == null ? 1.0 : (1.0 + equipped.starLevel() * meta.starScale());
      if (!Double.isFinite(scale) || scale < 0.0) {
        throw new IllegalArgumentException("Invalid star scale for card: " + equipped.cardId());
      }
      mergeFinite(totals, base, scale);
    }
    return totals;
  }

  private static Map<String, Double> resolveBaseStats(
      CardMeta meta, Map<String, Double> fallbackStats) {
    if (meta != null && !meta.baseStats().isEmpty()) {
      return meta.baseStats();
    }
    return fallbackStats == null ? Map.of() : fallbackStats;
  }

  private static List<ActivatedSynergy> evaluateSynergies(
      Map<String, EquippedCard> uniqueEquipped, SynergyCatalog cat) {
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

  private static LoadOutcome loadCatalog(Path root) {
    Map<String, CardMeta> cards = new LinkedHashMap<>();
    List<SynergyRule> rules = new ArrayList<>();
    boolean complete = true;
    Path cardsXml = resolveCardsXml(root);
    if (cardsXml != null) {
      complete &= parseXmlInto(cardsXml, cards, rules);
    }
    Path collectionXml = root.resolve("Common/Database/CardCollectionInfo_CN.xml");
    if (Files.isRegularFile(collectionXml)) {
      complete &= parseXmlInto(collectionXml, cards, rules);
    }
    SynergyCatalog snapshot =
        new SynergyCatalog(Collections.unmodifiableMap(cards), List.copyOf(rules));
    return new LoadOutcome(snapshot, complete);
  }

  private static Path resolveCardsXml(Path root) {
    Path primary = root.resolve("AppleMain/Cards.xml");
    if (Files.isRegularFile(primary)) {
      return primary;
    }
    Path fallback = root.resolve("Common/Database/Cards.xml");
    if (Files.isRegularFile(fallback)) {
      return fallback;
    }
    return null;
  }

  private static boolean parseXmlInto(
      Path xmlPath, Map<String, CardMeta> cards, List<SynergyRule> rules) {
    try {
      String text = readXmlText(xmlPath);
      Document doc =
          secureFactory().newDocumentBuilder().parse(new InputSource(new StringReader(text)));
      Map<String, CardMeta> localCards = new LinkedHashMap<>(cards);
      List<SynergyRule> localRules = new ArrayList<>(rules);
      parseCardContainers(doc, localCards);
      parseSynergyContainers(doc, localRules);
      cards.clear();
      cards.putAll(localCards);
      rules.clear();
      rules.addAll(localRules);
      return true;
    } catch (Exception ex) {
      log.warn("[l012-synergy] failed parsing {}: {}", xmlPath.getFileName(), ex.getMessage());
      return false;
    }
  }

  private static void parseCardContainers(Document doc, Map<String, CardMeta> cards) {
    for (String tag : List.of("Cards", "CardInfo", "Collections")) {
      var nodes = doc.getElementsByTagName(tag);
      for (int i = 0; i < nodes.getLength(); i++) {
        parseCardItems(nodes.item(i), cards);
      }
    }
  }

  private static void parseCardItems(Node container, Map<String, CardMeta> cards) {
    for (Node child = container.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String id = firstNonBlankAttr(item, "Id", "CardId", "key");
      if (id == null) {
        continue;
      }
      Set<String> tags = parseSeriesTags(item);
      double starScale = parseOptionalDouble(item, "StarScale", "StarBonusPerLevel", "LevelScale");
      Map<String, Double> stats = parseStatusBlock(item);
      mergeCardMeta(cards, id, tags, starScale, stats);
    }
  }

  private static void mergeCardMeta(
      Map<String, CardMeta> cards,
      String id,
      Set<String> newTags,
      double newStarScale,
      Map<String, Double> newStats) {
    CardMeta existing = cards.get(id);
    if (existing == null) {
      cards.put(id, new CardMeta(id, Set.copyOf(newTags), newStarScale, Map.copyOf(newStats)));
      return;
    }
    Set<String> mergedTags = new LinkedHashSet<>(existing.seriesTags());
    mergedTags.addAll(newTags);
    double scale = existing.starScale() != 0.0 ? existing.starScale() : newStarScale;
    Map<String, Double> mergedStats =
        existing.baseStats().isEmpty() ? Map.copyOf(newStats) : existing.baseStats();
    cards.put(id, new CardMeta(id, Set.copyOf(mergedTags), scale, mergedStats));
  }

  private static void parseSynergyContainers(Document doc, List<SynergyRule> rules) {
    Set<String> seenRuleIds = new LinkedHashSet<>();
    for (SynergyRule existing : rules) {
      seenRuleIds.add(existing.ruleId());
    }
    for (String tag : List.of("Synergies", "SynergySets", "CardSynergies", "SetBonuses")) {
      var nodes = doc.getElementsByTagName(tag);
      for (int i = 0; i < nodes.getLength(); i++) {
        parseSynergyItems(nodes.item(i), rules, seenRuleIds);
      }
    }
  }

  private static void parseSynergyItems(
      Node container, List<SynergyRule> rules, Set<String> seenRuleIds) {
    for (Node child = container.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      SynergyRule rule = readSynergyRule(item);
      if (rule != null && seenRuleIds.add(rule.ruleId())) {
        rules.add(rule);
      }
    }
  }

  private static SynergyRule readSynergyRule(Element item) {
    String series = firstNonBlankAttr(item, "Series", "Faction", "SetId", "Group");
    int requiredCount = parseOptionalInt(item, "RequiredCount", "Threshold", "MinCount", "Count");
    Map<String, Double> reward = parseStatusBlock(item);
    if (series == null || requiredCount <= 0 || reward.isEmpty()) {
      return null;
    }
    String explicitId = firstNonBlankAttr(item, "Id", "RuleId", "key");
    String ruleId = explicitId != null ? explicitId : (series + ":" + requiredCount);
    int minStar = parseOptionalInt(item, "MinStarLevel", "RequiredStarLevel");
    int minTotalStars = parseOptionalInt(item, "MinTotalStarLevel", "RequiredTotalStarLevel");
    return new SynergyRule(
        ruleId,
        series,
        requiredCount,
        Math.max(0, minStar),
        Math.max(0, minTotalStars),
        Map.copyOf(reward));
  }

  private static Set<String> parseSeriesTags(Element item) {
    Set<String> tags = new LinkedHashSet<>();
    for (String tagName : List.of("Series", "Faction", "SetId", "Group")) {
      String val = childOrAttr(item, tagName);
      if (val != null && !val.isBlank()) {
        for (String part : val.split(",")) {
          String trimmed = part.trim();
          if (!trimmed.isEmpty()) {
            tags.add(trimmed);
          }
        }
      }
    }
    return tags;
  }

  private static Map<String, Double> parseStatusBlock(Element item) {
    Map<String, Double> stats = new LinkedHashMap<>();
    for (String blockTag : List.of("RewardStatus", "BonusStatus", "BaseStatus", "Stats")) {
      Element block = firstChild(item, blockTag);
      if (block == null) {
        continue;
      }
      for (Node rn = block.getFirstChild(); rn != null; rn = rn.getNextSibling()) {
        if (rn instanceof Element pair && "item".equals(pair.getTagName())) {
          appendStatusPair(pair, stats);
        }
      }
    }
    return stats;
  }

  private static void appendStatusPair(Element pair, Map<String, Double> stats) {
    String key = childOrAttr(pair, "key");
    String literal = childOrAttr(pair, "value");
    if (key == null || key.isBlank() || literal == null || literal.isBlank()) {
      return;
    }
    double amount = Double.parseDouble(literal.trim());
    if (!Double.isFinite(amount)) {
      throw new IllegalArgumentException("Non-finite card synergy stat: " + key);
    }
    if (amount == 0.0) {
      return;
    }
    double next = stats.getOrDefault(key, 0.0) + amount;
    if (!Double.isFinite(next)) {
      throw new IllegalArgumentException("Card synergy stat overflow: " + key);
    }
    if (next != 0.0) {
      stats.put(key, next);
    } else {
      stats.remove(key);
    }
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
      } else {
        target.remove(entry.getKey());
      }
    }
  }

  private static String firstNonBlankAttr(Element item, String... names) {
    for (String name : names) {
      String val = childOrAttr(item, name);
      if (val != null && !val.isBlank()) {
        return val.trim();
      }
    }
    return null;
  }

  private static int parseOptionalInt(Element item, String... names) {
    String literal = firstNonBlankAttr(item, names);
    if (literal == null) {
      return 0;
    }
    return Integer.parseInt(literal);
  }

  private static double parseOptionalDouble(Element item, String... names) {
    String literal = firstNonBlankAttr(item, names);
    if (literal == null) {
      return 0.0;
    }
    double val = Double.parseDouble(literal);
    if (!Double.isFinite(val)) {
      throw new IllegalArgumentException("Non-finite XML numeric attribute");
    }
    return val;
  }

  private static Element firstChild(Element parent, String tag) {
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element && tag.equals(element.getTagName())) {
        return element;
      }
    }
    return null;
  }

  private static String childOrAttr(Element parent, String name) {
    Element child = firstChild(parent, name);
    if (child != null) {
      String value = child.getAttribute("value");
      if (value != null && !value.isBlank()) {
        return value;
      }
      String text = child.getTextContent();
      if (text != null && !text.isBlank()) {
        return text.trim();
      }
    }
    String attr = parent.getAttribute(name);
    return (attr == null || attr.isBlank()) ? null : attr;
  }

  private static String readXmlText(Path xmlPath) throws Exception {
    byte[] raw = Files.readAllBytes(xmlPath);
    String text;
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      text = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    } else if (raw.length >= 3
        && (raw[0] & 0xFF) == 0xEF
        && (raw[1] & 0xFF) == 0xBB
        && (raw[2] & 0xFF) == 0xBF) {
      text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
    } else {
      text = new String(raw, StandardCharsets.UTF_8);
    }
    int lt = text.indexOf('<');
    return lt > 0 ? text.substring(lt) : text;
  }

  private static DocumentBuilderFactory secureFactory() {
    DocumentBuilderFactory dbf = DocumentBuilderFactory.newDefaultInstance();
    try {
      dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      dbf.setXIncludeAware(false);
      dbf.setExpandEntityReferences(false);
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    } catch (ParserConfigurationException | IllegalArgumentException invalid) {
      throw new IllegalStateException("Cannot restrict XML parser to local files", invalid);
    }
    return dbf;
  }
}
