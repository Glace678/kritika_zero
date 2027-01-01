// 【模块职责】从外部原版 XML 目录加载宝石打孔、升孔、镶嵌与合成规则，缺配严格 fail-closed。
// 【上游入口与下游输出】JewelSocketService 读取不可变规则快照；支持系统属性、环境变量与测试夹具注入。
// 【线程模型与不变量】规则快照完全不可变且按路径缓存；禁止硬编码原版数值，XML 解析禁用外部实体与越界路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 XML 字段映射后运行 JewelSocketServiceRegression 核验缺配与全链路用例。

package org.jfzr.feature;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.util.InventoryTabIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class JewelRuleCatalog {
  public static final String DATABASE_DIR_PROP = "jfzr.jewel.databaseDir";
  public static final String RESOURCE_ROOT_PROP = "jfzr.resource.root";
  public static final String DATABASE_DIR_ENV = "JFZR_JEWEL_DATABASE_DIR";
  public static final String RESOURCE_ROOT_ENV = "JFZR_RESOURCE_ROOT";

  static final String SOCKET_XML = "Item/EquipmentJewelSocketInfo.xml";
  static final String JEWEL_XML = "Item/JewelInfo.xml";
  static final String COMBINE_XML = "Item/EnchantJewelCombineInfo.xml";

  private static final Logger log = LoggerFactory.getLogger(JewelRuleCatalog.class);
  private static final Object CACHE_LOCK = new Object();
  private static volatile Rules testOverride;
  private static volatile Path cachedDir;
  private static volatile Rules cachedRules = Rules.EMPTY;

  private JewelRuleCatalog() {}

  public record SocketRule(
      String equipmentItemId,
      int socketIndex,
      String initialShapeId,
      String materialItemId,
      int materialCount,
      long goldCost) {}

  public record SocketUpgradeRule(
      String fromShapeId,
      String toShapeId,
      String materialItemId,
      int materialCount,
      long goldCost) {}

  public record JewelSpec(
      String jewelId,
      Set<String> compatibleShapes,
      Set<String> compatibleEquipIds,
      long insertGoldCost,
      Map<String, Float> statusBonuses) {
    public JewelSpec(
        String jewelId,
        Set<String> compatibleShapes,
        Set<String> compatibleEquipIds,
        long insertGoldCost) {
      this(jewelId, compatibleShapes, compatibleEquipIds, insertGoldCost, Map.of());
    }

    public JewelSpec {
      statusBonuses = statusBonuses == null ? Map.of() : Collections.unmodifiableMap(new java.util.LinkedHashMap<>(statusBonuses));
    }
  }

  public record CombineRecipe(
      String recipeId,
      String inputJewelId,
      int inputCount,
      String materialItemId,
      int materialCount,
      long goldCost,
      String outputJewelId,
      int outputCount,
      int outputTab) {}

  public record Rules(
      Map<String, SocketRule> socketRules,
      Map<String, SocketUpgradeRule> upgradeRules,
      Map<String, JewelSpec> jewels,
      Map<String, CombineRecipe> combineRecipes) {
    public static final Rules EMPTY = new Rules(Map.of(), Map.of(), Map.of(), Map.of());

    public SocketRule findSocketRule(String equipmentItemId, int socketIndex) {
      if (equipmentItemId == null || equipmentItemId.isEmpty()) {
        return null;
      }
      return socketRules.get(socketKey(equipmentItemId, socketIndex));
    }

    public SocketUpgradeRule findUpgradeRule(String fromShapeId) {
      return fromShapeId == null ? null : upgradeRules.get(fromShapeId);
    }

    public JewelSpec findJewel(String jewelId) {
      return jewelId == null ? null : jewels.get(jewelId);
    }

    public CombineRecipe findCombineRecipe(String inputJewelId) {
      return inputJewelId == null ? null : combineRecipes.get(inputJewelId);
    }
  }

  public static String socketKey(String equipmentItemId, int socketIndex) {
    return equipmentItemId + "#" + socketIndex;
  }

  public static void setTestOverride(Rules rules) {
    testOverride = rules;
  }

  public static void clearTestOverride() {
    testOverride = null;
  }

  public static void clearCache() {
    synchronized (CACHE_LOCK) {
      cachedDir = null;
      cachedRules = Rules.EMPTY;
    }
  }

  public static Rules current() {
    Rules override = testOverride;
    if (override != null) {
      return override;
    }
    Path dbDir = resolveConfiguredDatabaseDir();
    if (dbDir == null || !Files.isDirectory(dbDir)) {
      return Rules.EMPTY;
    }
    if (dbDir.equals(cachedDir)) {
      return cachedRules;
    }
    synchronized (CACHE_LOCK) {
      if (dbDir.equals(cachedDir)) {
        return cachedRules;
      }
      cachedRules = loadFromDirectory(dbDir);
      cachedDir = dbDir;
      return cachedRules;
    }
  }

  public static Rules loadFromDirectory(Path databaseDir) {
    if (databaseDir == null || !Files.isDirectory(databaseDir)) {
      return Rules.EMPTY;
    }
    Map<String, SocketRule> sockets = new HashMap<>();
    Map<String, SocketUpgradeRule> upgrades = new HashMap<>();
    Map<String, JewelSpec> jewels = new HashMap<>();
    Map<String, CombineRecipe> combines = new HashMap<>();
    parseSocketFile(databaseDir, sockets, upgrades);
    parseJewelFile(databaseDir, jewels);
    parseCombineFile(databaseDir, combines);
    return new Rules(
        Collections.unmodifiableMap(sockets),
        Collections.unmodifiableMap(upgrades),
        Collections.unmodifiableMap(jewels),
        Collections.unmodifiableMap(combines));
  }

  private static Path resolveConfiguredDatabaseDir() {
    String explicit = firstNonBlank(System.getProperty(DATABASE_DIR_PROP), System.getenv(DATABASE_DIR_ENV));
    if (explicit != null) {
      return Path.of(explicit).toAbsolutePath().normalize();
    }
    String resourceRoot =
        firstNonBlank(System.getProperty(RESOURCE_ROOT_PROP), System.getenv(RESOURCE_ROOT_ENV));
    if (resourceRoot != null) {
      return Path.of(resourceRoot).resolve("Common/Database").toAbsolutePath().normalize();
    }
    return null;
  }

  private static void parseSocketFile(
      Path dbDir, Map<String, SocketRule> sockets, Map<String, SocketUpgradeRule> upgrades) {
    Element root = readOptionalXml(dbDir, SOCKET_XML);
    if (root == null) {
      return;
    }
    for (Element entry : directChildElements(root)) {
      String tag = entry.getTagName();
      if ("SocketRule".equals(tag) || "MakeSocket".equals(tag)) {
        addSocketRule(entry, sockets);
      } else if ("SocketUpgradeRule".equals(tag) || "UpgradeSocket".equals(tag)) {
        addUpgradeRule(entry, upgrades);
      }
    }
  }

  private static void addSocketRule(Element entry, Map<String, SocketRule> out) {
    String equipId = field(entry, "EquipmentItemId");
    int idx = parseInt(field(entry, "SocketIndex"), -1);
    String shape = field(entry, "InitialShapeId");
    String matId = field(entry, "MaterialItemId");
    int matCount = parseInt(field(entry, "MaterialCount"), 0);
    long gold = parseLong(field(entry, "GoldCost"), -1L);
    if (equipId.isEmpty() || idx < 0 || idx >= 2 || shape.isEmpty() || matCount < 0 || gold < 0L) {
      return;
    }
    out.put(socketKey(equipId, idx), new SocketRule(equipId, idx, shape, matId, matCount, gold));
  }

  private static void addUpgradeRule(Element entry, Map<String, SocketUpgradeRule> out) {
    String from = field(entry, "FromShapeId");
    String to = field(entry, "ToShapeId");
    String matId = field(entry, "MaterialItemId");
    int matCount = parseInt(field(entry, "MaterialCount"), 0);
    long gold = parseLong(field(entry, "GoldCost"), -1L);
    if (from.isEmpty() || to.isEmpty() || from.equals(to) || matCount < 0 || gold < 0L) {
      return;
    }
    out.put(from, new SocketUpgradeRule(from, to, matId, matCount, gold));
  }

  private static void parseJewelFile(Path dbDir, Map<String, JewelSpec> jewels) {
    Element root = readOptionalXml(dbDir, JEWEL_XML);
    if (root == null) {
      return;
    }
    for (Element entry : directChildElements(root)) {
      String jewelId = field(entry, "JewelId");
      Set<String> shapes = splitCsv(field(entry, "CompatibleShapes"));
      Set<String> equips = splitCsv(field(entry, "CompatibleEquipIds"));
      long gold = parseLong(field(entry, "InsertGoldCost"), 0L);
      Map<String, Float> bonuses = parseStatusBonuses(entry);
      if (!jewelId.isEmpty() && !shapes.isEmpty() && gold >= 0L) {
        jewels.put(jewelId, new JewelSpec(jewelId, shapes, equips, gold, bonuses));
      }
    }
  }

  private static Map<String, Float> parseStatusBonuses(Element entry) {
    Map<String, Float> bonuses = new java.util.LinkedHashMap<>();
    String singleKey = field(entry, "StatusKey");
    String singleVal = field(entry, "StatusValue");
    if (!singleKey.isEmpty() && !singleVal.isEmpty()) {
      putFiniteBonus(bonuses, singleKey, singleVal);
    }
    for (Element child : directChildElements(entry)) {
      String tag = child.getTagName();
      if ("Status".equals(tag)) {
        putFiniteBonus(bonuses, field(child, "Key"), field(child, "Value"));
      } else if ("Statuses".equals(tag) || "StatusBonuses".equals(tag)) {
        for (Element item : directChildElements(child)) {
          putFiniteBonus(bonuses, field(item, "Key"), field(item, "Value"));
        }
      }
    }
    return bonuses.isEmpty() ? Map.of() : Collections.unmodifiableMap(bonuses);
  }

  private static void putFiniteBonus(Map<String, Float> out, String key, String rawVal) {
    if (key == null || key.isEmpty() || rawVal == null || rawVal.isEmpty()) {
      return;
    }
    try {
      float parsed = Float.parseFloat(rawVal);
      if (Float.isFinite(parsed)) {
        out.merge(key, parsed, Float::sum);
      }
    } catch (NumberFormatException ignored) {
      // ignore unparseable optional status value
    }
  }

  private static void parseCombineFile(Path dbDir, Map<String, CombineRecipe> combines) {
    Element root = readOptionalXml(dbDir, COMBINE_XML);
    if (root == null) {
      return;
    }
    for (Element entry : directChildElements(root)) {
      String recipeId = field(entry, "RecipeId");
      String inputId = field(entry, "InputJewelId");
      int inputCount = parseInt(field(entry, "InputCount"), 0);
      String matId = field(entry, "MaterialItemId");
      int matCount = parseInt(field(entry, "MaterialCount"), 0);
      long gold = parseLong(field(entry, "GoldCost"), -1L);
      String outputId = field(entry, "OutputJewelId");
      int outputCount = parseInt(field(entry, "OutputCount"), 0);
      String rawOutputTab = field(entry, "OutputTab");
      int outputTab;
      try {
        outputTab = resolveOutputTab(rawOutputTab);
      } catch (IllegalArgumentException ex) {
        log.warn(
            "Skipping jewel combine recipe {} with invalid OutputTab '{}'",
            recipeId.isEmpty() ? inputId : recipeId,
            rawOutputTab);
        continue;
      }
      if (inputId.isEmpty() || outputId.isEmpty() || inputCount <= 0 || outputCount <= 0
          || matCount < 0 || gold < 0L) {
        continue;
      }
      String id = recipeId.isEmpty() ? inputId : recipeId;
      combines.put(
          inputId,
          new CombineRecipe(id, inputId, inputCount, matId, matCount, gold, outputId, outputCount, outputTab));
    }
  }

  private static int resolveOutputTab(String raw) {
    if (raw == null || raw.isEmpty()) {
      return InventoryTabIndex.ofStrict("JEWEL_TAB");
    }
    int parsed = parseInt(raw, -1);
    if (InventoryTabIndex.isValidNamedTab(parsed)) {
      return parsed;
    }
    return InventoryTabIndex.ofStrict(raw);
  }

  private static Element readOptionalXml(Path dbDir, String relativePath) {
    try {
      Path root = dbDir.toRealPath();
      Path target = root.resolve(relativePath).normalize();
      if (!Files.isRegularFile(target)) {
        return null;
      }
      Path realTarget = target.toRealPath();
      if (!realTarget.startsWith(root)) {
        throw new IOException("Jewel XML path escapes Database root: " + relativePath);
      }
      try (InputStream in = Files.newInputStream(realTarget)) {
        return parseSafeXml(in);
      }
    } catch (Exception failure) {
      log.warn("Failed to load external jewel XML {}: {}", relativePath, failure.getMessage());
      return null;
    }
  }

  private static Element parseSafeXml(InputStream in) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return factory.newDocumentBuilder().parse(in).getDocumentElement();
  }

  private static java.util.List<Element> directChildElements(Element parent) {
    java.util.List<Element> out = new java.util.ArrayList<>();
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element) {
        out.add(element);
      }
    }
    return out;
  }

  private static String field(Element entry, String name) {
    if (entry.hasAttribute(name)) {
      return entry.getAttribute(name).trim();
    }
    for (Node node = entry.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element child && name.equals(child.getTagName())) {
        String val = child.getAttribute("value");
        return val != null && !val.isEmpty() ? val.trim() : child.getTextContent().trim();
      }
    }
    return "";
  }

  private static Set<String> splitCsv(String csv) {
    if (csv == null || csv.isEmpty()) {
      return Set.of();
    }
    Set<String> items = new HashSet<>();
    for (String part : csv.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        items.add(trimmed);
      }
    }
    return Collections.unmodifiableSet(items);
  }

  private static String firstNonBlank(String primary, String secondary) {
    if (primary != null && !primary.isBlank()) {
      return primary.trim();
    }
    if (secondary != null && !secondary.isBlank()) {
      return secondary.trim();
    }
    return null;
  }

  private static int parseInt(String text, int fallback) {
    if (text == null || text.isEmpty()) {
      return fallback;
    }
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static long parseLong(String text, long fallback) {
    if (text == null || text.isEmpty()) {
      return fallback;
    }
    try {
      return Long.parseLong(text);
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }
}
