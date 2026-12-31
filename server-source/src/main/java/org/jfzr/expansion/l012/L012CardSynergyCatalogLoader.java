// 【模块职责】只读解析真实 CardCollectionInfo_CN.xml 与可选 Cards.xml，构建协同目录快照（含 XXE 防护）。
// 【上下游】仅供同包 L012CardSynergyCalculator 调用；只读访问资源目录 XML，不写库。
// 【线程模型与不变量】无可变状态；优先加载 CardCollectionInfo_CN.xml，可选 Cards.xml 覆盖其上，严禁 NaN/Infinity。
// 【修改后的验证入口】运行 python3 server-source/build.py 与 org.jfzr.expansion.L012DeckPresetAndSynergyTest。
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
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jfzr.expansion.l012.L012CardSynergyCalculator.CardMeta;
import org.jfzr.expansion.l012.L012CardSynergyCalculator.SynergyCatalog;
import org.jfzr.expansion.l012.L012CardSynergyCalculator.SynergyRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/** Read-only XML loader for {@link L012CardSynergyCalculator}. */
final class L012CardSynergyCatalogLoader {
  private static final Logger log = LoggerFactory.getLogger(L012CardSynergyCatalogLoader.class);

  private L012CardSynergyCatalogLoader() {}

  static SynergyCatalog loadCatalog(Path root) {
    Map<String, CardMeta> cards = new LinkedHashMap<>();
    List<SynergyRule> rules = new ArrayList<>();
    Path collectionXml = root.resolve("Common/Database/CardCollectionInfo_CN.xml");
    if (Files.isRegularFile(collectionXml)) {
      parseXmlInto(collectionXml, cards, rules);
    }
    Path cardsXml = resolveCardsXml(root);
    if (cardsXml != null) {
      parseXmlInto(cardsXml, cards, rules);
    }
    return new SynergyCatalog(Collections.unmodifiableMap(cards), List.copyOf(rules));
  }

  private static Path resolveCardsXml(Path root) {
    Path primary = root.resolve("AppleMain/Cards.xml");
    if (Files.isRegularFile(primary)) {
      return primary;
    }
    Path fallback = root.resolve("Common/Database/Cards.xml");
    return Files.isRegularFile(fallback) ? fallback : null;
  }

  private static void parseXmlInto(
      Path xmlPath, Map<String, CardMeta> cards, List<SynergyRule> rules) {
    try {
      String text = readXmlText(xmlPath);
      Document doc =
          secureFactory().newDocumentBuilder().parse(new InputSource(new StringReader(text)));
      parseCardContainers(doc, cards, rules);
      parseSynergyContainers(doc, rules);
    } catch (Exception ex) {
      log.warn("[l012-synergy] failed parsing {}: {}", xmlPath.getFileName(), ex.getMessage());
    }
  }

  private static void parseCardContainers(
      Document doc, Map<String, CardMeta> cards, List<SynergyRule> rules) {
    Set<String> seenRuleIds = collectRuleIds(rules);
    for (String tag : List.of("Collections", "Cards", "CardInfo")) {
      var nodes = doc.getElementsByTagName(tag);
      for (int i = 0; i < nodes.getLength(); i++) {
        parseCardItems(nodes.item(i), cards, rules, seenRuleIds);
      }
    }
  }

  private static void parseCardItems(
      Node container,
      Map<String, CardMeta> cards,
      List<SynergyRule> rules,
      Set<String> seenRuleIds) {
    for (Node child = container.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String id = firstNonBlankAttr(item, "Id", "CardId", "key");
      if (id == null) {
        continue;
      }
      Map<String, Double> stats = parseStatusBlock(item);
      List<String> targets = parseTargetCardIds(item);
      if (targets.size() >= 2 && !stats.isEmpty()) {
        registerCollectionSynergySet(id, targets, stats, cards, rules, seenRuleIds);
        continue;
      }
      Set<String> tags = parseSeriesTags(item);
      double starScale = parseOptionalDouble(item, "StarScale", "StarBonusPerLevel", "LevelScale");
      mergeCardMeta(cards, id, tags, starScale, stats);
    }
  }

  private static void registerCollectionSynergySet(
      String collectionId,
      List<String> targetCardIds,
      Map<String, Double> rewardStatus,
      Map<String, CardMeta> cards,
      List<SynergyRule> rules,
      Set<String> seenRuleIds) {
    for (String targetCardId : targetCardIds) {
      mergeCardMeta(cards, targetCardId, Set.of(collectionId), 0.0, Map.of());
    }
    if (seenRuleIds.add(collectionId)) {
      rules.add(
          new SynergyRule(
              collectionId,
              collectionId,
              targetCardIds.size(),
              0,
              0,
              Map.copyOf(rewardStatus)));
    }
  }

  private static List<String> parseTargetCardIds(Element item) {
    Set<String> targets = new LinkedHashSet<>();
    for (String listTag : List.of("TargetItemIds", "TargetCardIds", "CardIds")) {
      Element block = firstChild(item, listTag);
      if (block == null) {
        continue;
      }
      for (Node n = block.getFirstChild(); n != null; n = n.getNextSibling()) {
        if (n instanceof Element elem && "item".equals(elem.getTagName())) {
          String val = firstNonBlankAttr(elem, "value", "Id", "CardId");
          if (val != null) {
            targets.add(val);
          }
        }
      }
    }
    return List.copyOf(targets);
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
    double scale = newStarScale != 0.0 ? newStarScale : existing.starScale();
    Map<String, Double> mergedStats =
        newStats.isEmpty() ? existing.baseStats() : Map.copyOf(newStats);
    cards.put(id, new CardMeta(id, Set.copyOf(mergedTags), scale, mergedStats));
  }

  private static Set<String> collectRuleIds(List<SynergyRule> rules) {
    Set<String> seen = new LinkedHashSet<>();
    for (SynergyRule existing : rules) {
      seen.add(existing.ruleId());
    }
    return seen;
  }

  private static void parseSynergyContainers(Document doc, List<SynergyRule> rules) {
    Set<String> seenRuleIds = collectRuleIds(rules);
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
      if (val == null || val.isBlank()) {
        continue;
      }
      for (String part : val.split(",")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          tags.add(trimmed);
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
    if (amount != 0.0) {
      double next = stats.getOrDefault(key, 0.0) + amount;
      if (!Double.isFinite(next)) {
        throw new IllegalArgumentException("Card synergy stat overflow: " + key);
      }
      stats.put(key, next);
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
    return literal == null ? 0 : Integer.parseInt(literal);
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
