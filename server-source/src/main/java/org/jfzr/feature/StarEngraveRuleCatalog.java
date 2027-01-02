/* 【模块职责】从外部 SDB 资源加载并缓存原版 Item/StarEngraveInfo.xml 星纹规则配置。
 * 【上游入口与下游输出】StarEngraveService 读取当前规则集执行碎片刻印与星纹升级校验；缺失配置时严格返回空值 fail-closed。
 * 【线程模型与不变量】不可变规则快照配合 volatile/同步缓存，严禁硬编码星纹数值，拒绝外部 DTD 与路径穿越。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 XML 解析字段后运行 StarEngraveServiceRegression 覆盖缺配、合法夹具与非法配置用例。
 */

package org.jfzr.feature;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/** External XML rule loader for {@code Item/StarEngraveInfo.xml} with fail-closed semantics. */
public final class StarEngraveRuleCatalog {
  private static final Logger log = LoggerFactory.getLogger(StarEngraveRuleCatalog.class);
  private static final String RESOURCE_ROOT_PROP = "jfzr.resource.root";
  private static final String RESOURCE_ROOT_ENV = "JFZR_RESOURCE_ROOT";
  private static final long MAX_XML_BYTES = 8L * 1024L * 1024L;
  private static final Object CACHE_LOCK = new Object();

  private static volatile RuleSet testOverride;
  private static CachedCatalog cachedCatalog;

  private StarEngraveRuleCatalog() {}

  public record MaterialCost(String itemId, int count) {
    public MaterialCost {
      if (itemId == null || itemId.isBlank() || count <= 0) {
        throw new IllegalArgumentException("Invalid StarEngrave material cost");
      }
    }
  }

  public record PieceRule(
      int requiredPieces,
      long goldCost,
      List<MaterialCost> materials,
      double baseSuccessRate,
      double pityIncrementPerAttempt,
      int guaranteedAttempt) {
    public PieceRule {
      if (requiredPieces <= 0
          || goldCost < 0L
          || !Double.isFinite(baseSuccessRate)
          || baseSuccessRate < 0.0
          || baseSuccessRate > 1.0
          || !Double.isFinite(pityIncrementPerAttempt)
          || pityIncrementPerAttempt < 0.0
          || guaranteedAttempt < 0) {
        throw new IllegalArgumentException("Invalid StarEngrave piece rule");
      }
      materials = materials == null ? List.of() : List.copyOf(materials);
    }

    public double successRateForAttempt(int priorAttemptCount) {
      int attempts = Math.max(0, priorAttemptCount);
      if (guaranteedAttempt > 0 && attempts + 1 >= guaranteedAttempt) {
        return 1.0;
      }
      double rate = baseSuccessRate + attempts * pityIncrementPerAttempt;
      return Math.max(0.0, Math.min(1.0, rate));
    }
  }

  public record LevelUpRule(long goldCost, List<MaterialCost> materials) {
    public LevelUpRule {
      if (goldCost < 0L) {
        throw new IllegalArgumentException("Invalid StarEngrave level-up gold cost");
      }
      materials = materials == null ? List.of() : List.copyOf(materials);
    }
  }

  public record LevelRule(int starLevel, PieceRule pieceRule, LevelUpRule levelUpRule) {
    public LevelRule {
      if (starLevel < 0 || pieceRule == null || levelUpRule == null) {
        throw new IllegalArgumentException("Invalid StarEngrave level rule");
      }
    }
  }

  public record RuleSet(
      int maxLevel,
      Map<Integer, LevelRule> levels,
      Map<Integer, Map<String, Float>> statusBonusesByLevel) {
    public RuleSet(int maxLevel, Map<Integer, LevelRule> levels) {
      this(maxLevel, levels, Map.of());
    }

    public RuleSet {
      if (maxLevel <= 0 || levels == null || levels.isEmpty()) {
        throw new IllegalArgumentException("Invalid StarEngrave rule set");
      }
      levels = Collections.unmodifiableMap(new LinkedHashMap<>(levels));
      if (statusBonusesByLevel == null || statusBonusesByLevel.isEmpty()) {
        statusBonusesByLevel = Map.of();
      } else {
        Map<Integer, Map<String, Float>> copied = new LinkedHashMap<>();
        for (Map.Entry<Integer, Map<String, Float>> entry : statusBonusesByLevel.entrySet()) {
          if (entry.getKey() != null && entry.getValue() != null && !entry.getValue().isEmpty()) {
            copied.put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
          }
        }
        statusBonusesByLevel = Collections.unmodifiableMap(copied);
      }
    }

    public Optional<LevelRule> ruleForLevel(int currentLevel) {
      if (currentLevel < 0 || currentLevel >= maxLevel) {
        return Optional.empty();
      }
      return Optional.ofNullable(levels.get(currentLevel));
    }

    public Map<String, Float> statusBonusesForLevel(int starLevel) {
      if (starLevel <= 0) {
        return Map.of();
      }
      return statusBonusesByLevel.getOrDefault(starLevel, Map.of());
    }
  }

  private record CachedCatalog(Path filePath, FileTime lastModified, RuleSet ruleSet) {}

  public static void setTestOverride(RuleSet override) {
    testOverride = override;
  }

  public static void clearTestOverride() {
    testOverride = null;
  }

  public static Optional<RuleSet> current() {
    RuleSet override = testOverride;
    if (override != null) {
      return Optional.of(override);
    }
    Path xmlPath = resolveConfiguredXmlPath();
    if (xmlPath == null) {
      return Optional.empty();
    }
    return loadCached(xmlPath);
  }

  public static Optional<RuleSet> loadFromXml(Path xmlPath) {
    if (xmlPath == null) {
      return Optional.empty();
    }
    try {
      Path normalized = xmlPath.toAbsolutePath().normalize();
      if (!Files.isRegularFile(normalized) || Files.size(normalized) > MAX_XML_BYTES) {
        return Optional.empty();
      }
      Element root = parseDocumentRoot(Files.readAllBytes(normalized));
      return parseRuleSet(root);
    } catch (Exception failure) {
      log.warn("[p12-star-engrave] Failed to load StarEngraveInfo.xml from {}: {}",
          xmlPath, failure.getMessage());
      return Optional.empty();
    }
  }

  private static Optional<RuleSet> loadCached(Path xmlPath) {
    synchronized (CACHE_LOCK) {
      try {
        FileTime modified = Files.getLastModifiedTime(xmlPath);
        if (cachedCatalog != null
            && cachedCatalog.filePath().equals(xmlPath)
            && cachedCatalog.lastModified().equals(modified)) {
          return Optional.ofNullable(cachedCatalog.ruleSet());
        }
        Optional<RuleSet> loaded = loadFromXml(xmlPath);
        cachedCatalog = new CachedCatalog(xmlPath, modified, loaded.orElse(null));
        return loaded;
      } catch (IOException failure) {
        log.warn("[p12-star-engrave] Cannot stat {}: {}", xmlPath, failure.getMessage());
        return Optional.empty();
      }
    }
  }

  private static Path resolveConfiguredXmlPath() {
    String rootProp = System.getProperty(RESOURCE_ROOT_PROP);
    if (rootProp == null || rootProp.isBlank()) {
      rootProp = System.getenv(RESOURCE_ROOT_ENV);
    }
    if (rootProp == null || rootProp.isBlank()) {
      return null;
    }
    Path base = Path.of(rootProp).toAbsolutePath().normalize();
    Path commonPath = base.resolve("Common/Database/Item/StarEngraveInfo.xml").normalize();
    if (commonPath.startsWith(base) && Files.isRegularFile(commonPath)) {
      return commonPath;
    }
    Path directPath = base.resolve("Database/Item/StarEngraveInfo.xml").normalize();
    if (directPath.startsWith(base) && Files.isRegularFile(directPath)) {
      return directPath;
    }
    return null;
  }

  private static Element parseDocumentRoot(byte[] bytes) throws Exception {
    boolean utf16 =
        bytes.length >= 2
            && ((bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE)
                || (bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF));
    String xml = new String(bytes, utf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
    if (xml.startsWith("\uFEFF")) {
      xml = xml.substring(1);
    }
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    Document document = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    return document.getDocumentElement();
  }

  private static Optional<RuleSet> parseRuleSet(Element root) {
    Element container = findChild(root, "StarEngraveInfo");
    Element scope = container != null ? container : root;
    List<Element> levelNodes = collectLevelElements(scope);
    if (levelNodes.isEmpty()) {
      return Optional.empty();
    }
    Map<Integer, LevelRule> levels = new LinkedHashMap<>();
    int highestLevel = -1;
    for (Element node : levelNodes) {
      LevelRule rule = parseLevelRule(node);
      if (levels.put(rule.starLevel(), rule) != null) {
        return Optional.empty();
      }
      highestLevel = Math.max(highestLevel, rule.starLevel());
    }
    int maxLevel = readOptionalInt(scope, "MaxLevel", highestLevel + 1);
    if (maxLevel <= highestLevel) {
      return Optional.empty();
    }
    Map<Integer, Map<String, Float>> levelBonuses = parseLevelStatusBonuses(scope, levelNodes);
    return Optional.of(new RuleSet(maxLevel, levels, levelBonuses));
  }

  private static Map<Integer, Map<String, Float>> parseLevelStatusBonuses(
      Element scope, List<Element> levelNodes) {
    Map<Integer, Map<String, Float>> bonusesByLevel = new LinkedHashMap<>();
    for (Element node : levelNodes) {
      int level = readRequiredInt(node, "StarLevel", "Level");
      Map<String, Float> parsed = parseStatusElements(node);
      if (!parsed.isEmpty()) {
        int targetStarLevel = level + 1;
        bonusesByLevel.put(targetStarLevel, parsed);
      }
    }
    Element bonusContainer = findChild(scope, "StatusBonuses");
    if (bonusContainer != null) {
      for (Element child : childElements(bonusContainer)) {
        String lvlRaw = readValue(child, "StarLevel", "Level");
        if (!lvlRaw.isEmpty()) {
          int level = Integer.parseInt(lvlRaw);
          Map<String, Float> parsed = parseStatusElements(child);
          if (!parsed.isEmpty()) {
            bonusesByLevel.put(level, parsed);
          }
        }
      }
    }
    return bonusesByLevel;
  }

  private static Map<String, Float> parseStatusElements(Element parent) {
    Map<String, Float> out = new LinkedHashMap<>();
    for (Element child : childElements(parent)) {
      String tag = child.getTagName();
      if ("Status".equals(tag)) {
        putFiniteStatus(out, readValue(child, "Key", "StatusKey"), readValue(child, "Value", "StatusValue"));
      } else if ("Statuses".equals(tag) || "StatusBonuses".equals(tag)) {
        for (Element item : childElements(child)) {
          putFiniteStatus(out, readValue(item, "Key", "StatusKey"), readValue(item, "Value", "StatusValue"));
        }
      }
    }
    return out;
  }

  private static void putFiniteStatus(Map<String, Float> out, String key, String rawValue) {
    if (key == null || key.isEmpty() || rawValue == null || rawValue.isEmpty()) {
      return;
    }
    try {
      float parsed = Float.parseFloat(rawValue);
      if (Float.isFinite(parsed)) {
        out.merge(key, parsed, Float::sum);
      }
    } catch (NumberFormatException ignored) {
      // ignore unparseable optional status value
    }
  }

  private static List<Element> collectLevelElements(Element scope) {
    List<Element> result = new ArrayList<>();
    for (Element child : childElements(scope)) {
      String tag = child.getTagName();
      if ("Level".equals(tag) || "StarEngraveLevel".equals(tag) || "Entry".equals(tag)) {
        result.add(child);
      }
    }
    Element levelsContainer = findChild(scope, "Levels");
    if (result.isEmpty() && levelsContainer != null) {
      result.addAll(childElements(levelsContainer));
    }
    return result;
  }

  private static LevelRule parseLevelRule(Element node) {
    int starLevel = readRequiredInt(node, "StarLevel", "Level");
    int requiredPieces = readRequiredInt(node, "RequiredPieces", "PieceCount");
    long pieceGold = readRequiredLong(node, "PieceGoldCost", "MakePieceGold");
    double baseRate = readRequiredDouble(node, "BaseSuccessRate", "SuccessRate");
    double pityInc = readOptionalDouble(node, "PityIncrement", 0.0);
    int guaranteed = readOptionalInt(node, "GuaranteedAttempt", 0);
    List<MaterialCost> pieceMaterials = parseMaterials(findChild(node, "PieceMaterials"));
    long levelUpGold = readRequiredLong(node, "LevelUpGoldCost", "UpgradeGold");
    List<MaterialCost> levelUpMaterials = parseMaterials(findChild(node, "LevelUpMaterials"));
    PieceRule pieceRule =
        new PieceRule(requiredPieces, pieceGold, pieceMaterials, baseRate, pityInc, guaranteed);
    LevelUpRule levelUpRule = new LevelUpRule(levelUpGold, levelUpMaterials);
    return new LevelRule(starLevel, pieceRule, levelUpRule);
  }

  private static List<MaterialCost> parseMaterials(Element container) {
    if (container == null) {
      return List.of();
    }
    List<MaterialCost> costs = new ArrayList<>();
    for (Element child : childElements(container)) {
      String itemId = readValue(child, "ItemId", "Id");
      int count = readRequiredInt(child, "Count", "Quantity");
      costs.add(new MaterialCost(itemId, count));
    }
    return costs;
  }

  private static List<Element> childElements(Element parent) {
    List<Element> children = new ArrayList<>();
    if (parent == null) {
      return children;
    }
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element) {
        children.add(element);
      }
    }
    return children;
  }

  private static Element findChild(Element parent, String tagName) {
    for (Element child : childElements(parent)) {
      if (tagName.equals(child.getTagName())) {
        return child;
      }
    }
    return null;
  }

  private static String readValue(Element node, String primary, String alias) {
    String value = readSingleValue(node, primary);
    if (!value.isEmpty()) {
      return value;
    }
    return alias == null ? "" : readSingleValue(node, alias);
  }

  private static String readSingleValue(Element node, String key) {
    if (node.hasAttribute(key)) {
      return node.getAttribute(key).strip();
    }
    Element child = findChild(node, key);
    if (child == null) {
      return "";
    }
    if (child.hasAttribute("value")) {
      return child.getAttribute("value").strip();
    }
    return child.getTextContent().strip();
  }

  private static int readRequiredInt(Element node, String primary, String alias) {
    String raw = readValue(node, primary, alias);
    if (raw.isEmpty()) {
      throw new IllegalArgumentException("Missing integer field: " + primary);
    }
    return Integer.parseInt(raw);
  }

  private static int readOptionalInt(Element node, String key, int fallback) {
    String raw = readSingleValue(node, key);
    return raw.isEmpty() ? fallback : Integer.parseInt(raw);
  }

  private static long readRequiredLong(Element node, String primary, String alias) {
    String raw = readValue(node, primary, alias);
    if (raw.isEmpty()) {
      throw new IllegalArgumentException("Missing long field: " + primary);
    }
    return Long.parseLong(raw);
  }

  private static double readRequiredDouble(Element node, String primary, String alias) {
    String raw = readValue(node, primary, alias);
    if (raw.isEmpty()) {
      throw new IllegalArgumentException("Missing double field: " + primary);
    }
    return Double.parseDouble(raw);
  }

  private static double readOptionalDouble(Element node, String key, double fallback) {
    String raw = readSingleValue(node, key);
    return raw.isEmpty() ? fallback : Double.parseDouble(raw);
  }
}
