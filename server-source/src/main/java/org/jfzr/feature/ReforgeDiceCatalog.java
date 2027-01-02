/* 【模块职责】安全加载并缓存外部 Item/DiceInfo.xml 与 EventOptionInfoList.xml 骰子洗练配置。
 * 【上游入口与下游输出】供 ReforgeDiceService 解析原版骰子规则与词条白名单，缺配置一律 fail-closed。
 * 【线程模型与不变量】禁用 DTD/外部实体并校验路径与文件时间戳；严禁硬编码词条池或费用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 XML 字段映射后运行 ReforgeDiceRegression 缺配置与白名单用例。
 */

package org.jfzr.feature;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

final class ReforgeDiceCatalog {
  private static final Logger log = LoggerFactory.getLogger(ReforgeDiceCatalog.class);
  private static final long MAX_XML_BYTES = 4L * 1024L * 1024L;
  private static final int MAX_SLOTS = 16;

  private static volatile CachedCatalog cached;

  private final Map<String, DiceRule> exactRules;
  private final List<DiceRule> prefixRules;
  private final Set<String> validEventOptions;
  private final Map<String, Map<String, Float>> optionBonuses;

  record WeightedOption(String eventOptionId, int weight) {}

  record DiceRule(
      String itemId,
      String itemPrefix,
      String materialItemId,
      int materialCount,
      long goldCost,
      int slotCount,
      boolean allowLock,
      int maxLockCount,
      List<WeightedOption> optionPool,
      long totalWeight) {}

  private record FileStamp(Path path, long modifiedMillis, long size) {}

  private record CachedCatalog(FileStamp diceStamp, FileStamp optionStamp, ReforgeDiceCatalog data) {}

  private ReforgeDiceCatalog(
      Map<String, DiceRule> exactRules,
      List<DiceRule> prefixRules,
      Set<String> validEventOptions,
      Map<String, Map<String, Float>> optionBonuses) {
    this.exactRules = Map.copyOf(exactRules);
    this.prefixRules = List.copyOf(prefixRules);
    this.validEventOptions = Set.copyOf(validEventOptions);
    this.optionBonuses = Map.copyOf(optionBonuses);
  }

  static ReforgeDiceCatalog loadConfigured(P12WaveStateDao stateDao) {
    return loadConfigured(stateDao == null ? null : stateDao.database());
  }

  static ReforgeDiceCatalog loadConfigured(Database database) {
    Path root = resolveResourceRoot(database);
    if (root == null || !Files.isDirectory(root)) {
      return null;
    }
    Path dicePath = resolveSafeXml(root, "Common/Database/Item/DiceInfo.xml", "Item/DiceInfo.xml");
    Path optionPath =
        resolveSafeXml(
            root,
            "Common/Database/EventOptionInfoList.xml",
            "EventOptionInfoList.xml",
            "Common/Database/Item/EventOptionInfoList.xml");
    if (dicePath == null || optionPath == null) {
      return null;
    }
    FileStamp diceStamp = readStamp(dicePath);
    FileStamp optionStamp = readStamp(optionPath);
    if (diceStamp == null || optionStamp == null) {
      return null;
    }
    CachedCatalog current = cached;
    if (current != null
        && current.diceStamp().equals(diceStamp)
        && current.optionStamp().equals(optionStamp)) {
      return current.data();
    }
    ReforgeDiceCatalog parsed = parseCatalog(dicePath, optionPath);
    if (parsed != null) {
      cached = new CachedCatalog(diceStamp, optionStamp, parsed);
    }
    return parsed;
  }

  boolean hasDiceRules() {
    return !exactRules.isEmpty() || !prefixRules.isEmpty();
  }

  DiceRule matchDice(String itemId) {
    if (itemId == null || itemId.isBlank()) {
      return null;
    }
    DiceRule exact = exactRules.get(itemId);
    if (exact != null) {
      return exact;
    }
    for (DiceRule rule : prefixRules) {
      if (itemId.startsWith(rule.itemPrefix())) {
        return rule;
      }
    }
    return null;
  }

  boolean isKnownEventOption(String eventOptionId) {
    return eventOptionId != null && validEventOptions.contains(eventOptionId);
  }

  Map<String, Float> optionStatusBonuses(String eventOptionId) {
    if (eventOptionId == null || eventOptionId.isEmpty()) {
      return Map.of();
    }
    return optionBonuses.getOrDefault(eventOptionId, Map.of());
  }

  private static Path resolveResourceRoot(Database db) {
    String configured = firstNonBlank(
        System.getProperty("jfzr.resourceRoot"),
        System.getProperty("jfzr.resource.root"),
        System.getenv("JFZR_RESOURCE_ROOT"));
    if (configured != null) {
      return Path.of(configured).toAbsolutePath().normalize();
    }
    if (db != null && db.file() != null && db.file().getParent() != null) {
      Path derived = db.file().getParent().resolve("../../Resource").toAbsolutePath().normalize();
      if (Files.isDirectory(derived)) {
        return derived;
      }
    }
    Path fallback = Path.of("../Resource").toAbsolutePath().normalize();
    return Files.isDirectory(fallback) ? fallback : null;
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return null;
  }

  private static Path resolveSafeXml(Path root, String... candidates) {
    for (String relative : candidates) {
      Path candidate = root.resolve(relative).normalize();
      if (!candidate.startsWith(root) || Files.isSymbolicLink(candidate)) {
        continue;
      }
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  private static FileStamp readStamp(Path file) {
    try {
      long size = Files.size(file);
      if (size <= 0L || size > MAX_XML_BYTES) {
        return null;
      }
      long modified = Files.getLastModifiedTime(file).toMillis();
      return new FileStamp(file, modified, size);
    } catch (IOException failure) {
      log.warn("Failed to stat dice XML file {}", file, failure);
      return null;
    }
  }

  private static ReforgeDiceCatalog parseCatalog(Path dicePath, Path optionPath) {
    try {
      Element optionRoot = parseXml(optionPath);
      Set<String> validOptions = new HashSet<>();
      Map<String, Map<String, Float>> bonuses = new HashMap<>();
      collectOptionIdsAndBonuses(optionRoot, validOptions, bonuses);
      if (validOptions.isEmpty()) {
        return null;
      }
      Element diceRoot = parseXml(dicePath);
      return parseDiceRules(diceRoot, validOptions, bonuses);
    } catch (Exception failure) {
      log.warn("Failed to parse external dice XML config", failure);
      return null;
    }
  }

  private static Element parseXml(Path file) throws Exception {
    byte[] raw = Files.readAllBytes(file);
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return factory.newDocumentBuilder().parse(new ByteArrayInputStream(raw)).getDocumentElement();
  }

  private static void collectOptionIdsAndBonuses(
      Element parent, Set<String> ids, Map<String, Map<String, Float>> bonuses) {
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (!(node instanceof Element element)) {
        continue;
      }
      String id = readField(element, "EventOptionId", "OptionId", "Id", "id");
      if (!id.isEmpty()) {
        ids.add(id);
        Map<String, Float> parsed = parseOptionStatusBonuses(element);
        if (!parsed.isEmpty()) {
          bonuses.put(id, parsed);
        }
      } else {
        collectOptionIdsAndBonuses(element, ids, bonuses);
      }
    }
  }

  private static Map<String, Float> parseOptionStatusBonuses(Element element) {
    Map<String, Float> out = new java.util.LinkedHashMap<>();
    String singleKey = readField(element, "StatusKey");
    String singleVal = readField(element, "StatusValue");
    putFiniteOptionBonus(out, singleKey, singleVal);
    for (Element child : directElements(element)) {
      String tag = child.getTagName();
      if ("Status".equals(tag)) {
        putFiniteOptionBonus(out, readField(child, "Key", "StatusKey"), readField(child, "Value", "StatusValue"));
      } else if ("Statuses".equals(tag) || "StatusBonuses".equals(tag)) {
        for (Element item : directElements(child)) {
          putFiniteOptionBonus(out, readField(item, "Key", "StatusKey"), readField(item, "Value", "StatusValue"));
        }
      }
    }
    return out.isEmpty() ? Map.of() : Map.copyOf(out);
  }

  private static void putFiniteOptionBonus(Map<String, Float> out, String key, String raw) {
    if (key == null || key.isEmpty() || raw == null || raw.isEmpty()) {
      return;
    }
    try {
      float val = Float.parseFloat(raw);
      if (Float.isFinite(val)) {
        out.merge(key, val, Float::sum);
      }
    } catch (NumberFormatException ignored) {
      // ignore unparseable optional status value
    }
  }

  private static ReforgeDiceCatalog parseDiceRules(
      Element root, Set<String> validOptions, Map<String, Map<String, Float>> bonuses) {
    Map<String, DiceRule> exact = new HashMap<>();
    List<DiceRule> prefixes = new ArrayList<>();
    for (Element entry : directElements(root)) {
      DiceRule rule = parseDiceRule(entry, validOptions);
      if (rule == null) {
        continue;
      }
      if (!rule.itemId().isEmpty()) {
        exact.put(rule.itemId(), rule);
      } else if (!rule.itemPrefix().isEmpty()) {
        prefixes.add(rule);
      }
    }
    return new ReforgeDiceCatalog(exact, prefixes, validOptions, bonuses);
  }

  private static DiceRule parseDiceRule(Element entry, Set<String> validOptions) {
    String itemId = readField(entry, "ItemId", "DiceItemId", "Id", "item_id");
    String itemPrefix = readField(entry, "ItemPrefix", "CategoryPrefix", "item_prefix");
    if (itemId.isEmpty() && itemPrefix.isEmpty()) {
      return null;
    }
    String ruleKey = itemId.isEmpty() ? ("prefix:" + itemPrefix) : itemId;
    String materialId = readField(entry, "MaterialItemId", "ReforgeMaterialItemId", "material_item_id");
    String rawMaterialCount = readField(entry, "MaterialCount", "ReforgeMaterialCount", "material_count");
    String rawGoldCost = readField(entry, "GoldCost", "ReforgeGoldCost", "gold_cost");
    if (rawMaterialCount.isEmpty() || rawGoldCost.isEmpty()) {
      log.warn("Rejecting dice rule {}: missing MaterialCount or GoldCost", ruleKey);
      return null;
    }
    int materialCount = parseNonNegativeInt(rawMaterialCount, -1);
    long goldCost = parseNonNegativeLong(rawGoldCost, -1L);
    int slotCount = parseNonNegativeInt(readField(entry, "OptionSlotCount", "SlotCount", "option_slot_count"), 0);
    if (materialCount < 0 || goldCost < 0L || slotCount < 1 || slotCount > MAX_SLOTS) {
      log.warn("Rejecting dice rule {}: invalid cost or slot count", ruleKey);
      return null;
    }
    boolean allowZeroCost = Boolean.parseBoolean(readField(entry, "AllowZeroCost", "allow_zero_cost"));
    if (materialCount == 0 && goldCost == 0L && !allowZeroCost) {
      log.warn("Rejecting dice rule {}: zero MaterialCount and GoldCost without AllowZeroCost", ruleKey);
      return null;
    }
    if (materialCount > 0 && materialId.isEmpty()) {
      log.warn("Rejecting dice rule {}: positive MaterialCount without MaterialItemId", ruleKey);
      return null;
    }
    boolean allowLock = Boolean.parseBoolean(readField(entry, "AllowLock", "allow_lock"));
    int defaultLocks = allowLock ? Math.max(0, slotCount - 1) : 0;
    int maxLocks = parseNonNegativeInt(readField(entry, "MaxLockCount", "max_lock_count"), defaultLocks);
    List<WeightedOption> pool = parseOptionPool(entry, validOptions);
    if (pool.isEmpty()) {
      return null;
    }
    long totalWeight = 0L;
    for (WeightedOption option : pool) {
      totalWeight += option.weight();
    }
    if (totalWeight <= 0L) {
      return null;
    }
    return new DiceRule(
        itemId, itemPrefix, materialId, materialCount, goldCost, slotCount, allowLock, maxLocks,
        List.copyOf(pool), totalWeight);
  }

  private static List<WeightedOption> parseOptionPool(Element entry, Set<String> validOptions) {
    List<WeightedOption> pool = new ArrayList<>();
    for (Element child : directElements(entry)) {
      String tag = child.getTagName();
      if ("EventOptionPool".equals(tag) || "OptionPool".equals(tag) || "Options".equals(tag)) {
        for (Element opt : directElements(child)) {
          addWeightedOption(opt, validOptions, pool);
        }
      } else if ("Option".equals(tag) || "EventOption".equals(tag)) {
        addWeightedOption(child, validOptions, pool);
      }
    }
    return pool;
  }

  private static void addWeightedOption(
      Element element, Set<String> validOptions, List<WeightedOption> out) {
    String optionId = readField(element, "EventOptionId", "OptionId", "Id", "id");
    int weight = parseNonNegativeInt(readField(element, "Weight", "Rate", "weight"), 1);
    if (!optionId.isEmpty() && validOptions.contains(optionId) && weight > 0) {
      out.add(new WeightedOption(optionId, weight));
    }
  }

  private static List<Element> directElements(Element parent) {
    List<Element> list = new ArrayList<>();
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element) {
        list.add(element);
      }
    }
    return list;
  }

  private static String readField(Element element, String... names) {
    for (String name : names) {
      String childValue = findChildValue(element, name);
      if (!childValue.isEmpty()) {
        return childValue;
      }
      String attr = element.getAttribute(name);
      if (attr != null && !attr.isBlank()) {
        return attr.trim();
      }
    }
    return "";
  }

  private static String findChildValue(Element element, String tagName) {
    for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element child && tagName.equals(child.getTagName())) {
        String val = child.getAttribute("value");
        if (val != null && !val.isBlank()) {
          return val.trim();
        }
        String text = child.getTextContent();
        if (text != null && !text.isBlank()) {
          return text.trim();
        }
      }
    }
    return "";
  }

  private static int parseNonNegativeInt(String raw, int fallback) {
    if (raw == null || raw.isEmpty()) {
      return fallback;
    }
    try {
      return Integer.parseInt(raw);
    } catch (NumberFormatException invalid) {
      return -1;
    }
  }

  private static long parseNonNegativeLong(String raw, long fallback) {
    if (raw == null || raw.isEmpty()) {
      return fallback;
    }
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException invalid) {
      return -1L;
    }
  }
}
