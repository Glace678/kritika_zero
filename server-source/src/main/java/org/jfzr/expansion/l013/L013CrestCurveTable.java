// 【模块职责】基于只读纹章图鉴 XML 与静态星级表提供确定性强化上限、阶梯消耗、属性增量及重置成本曲线。
// 【上游入口与下游输出】L013CrestAdvancementHandler 与 L013CrestPassiveAggregator 调用；只读访问 CrestCollectionInfo_CN.xml 与 ItemInfo。
// 【线程模型与不变量】线程安全缓存，按规范化资源根只读加载；严禁修改原版曲线与星级上限，所有数值均为有限非负值。
// 【安全修改指南】调整曲线或星级映射前须核对原版数据表，修改后运行 L013CrestAdvancementTest 回归验证。
package org.jfzr.expansion.l013;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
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

/** Read-only crest star-tier curve table for enhancement, per-slot growth, and reset costs. */
public final class L013CrestCurveTable {
  public static final int SLOT_COUNT = 4;
  public static final int MIN_STAR = 1;
  public static final int MAX_STAR = 5;
  public static final int MAX_GROWTH_BATCH = 10;

  private static final int[] MAX_ENHANCE_BY_STAR = {0, 5, 7, 10, 12, 15};
  private static final int[] MAX_SLOT_GROWTH_BY_STAR = {0, 10, 15, 20, 25, 30};
  private static final long[] RESET_GOLD_BY_STAR = {0L, 5_000L, 10_000L, 20_000L, 40_000L, 80_000L};
  private static final String[] SLOT_STAT_KEYS = {
    "AttackPower", "CriticalRating", "CriticalDamageRate", "MaxHp"
  };
  private static final double[] SLOT_UNIT_BONUS = {6.0, 4.0, 0.0025, 35.0};

  private static final Logger LOG = LoggerFactory.getLogger(L013CrestCurveTable.class);

  private record XmlCrestCatalog(Set<String> knownCrests, Map<String, Integer> explicitStars) {
    static final XmlCrestCatalog EMPTY = new XmlCrestCatalog(Set.of(), Map.of());
  }

  private static final Map<Path, XmlCrestCatalog> XML_CATALOG_CACHE = new ConcurrentHashMap<>();

  public record CrestMeta(
      String crestId, int starTier, int maxEnhanceLevel, int maxSlotGrowth, long resetGoldCost) {}

  public record EnhanceCost(
      int fromLevel, int toLevel, int materialCount, String materialGlob, long goldCost) {}

  public record GrowthCost(
      int slotIndex, int fromGrowth, int toGrowth, int essenceCount, long goldCost) {}

  private L013CrestCurveTable() {}

  public static String slotStatKey(int slotIndex) {
    if (slotIndex < 0 || slotIndex >= SLOT_COUNT) {
      throw new IllegalArgumentException("Invalid crest growth slot: " + slotIndex);
    }
    return SLOT_STAT_KEYS[slotIndex];
  }

  public static int maxEnhanceLevel(int starTier) {
    validateStar(starTier);
    return MAX_ENHANCE_BY_STAR[starTier];
  }

  public static int maxSlotGrowth(int starTier) {
    validateStar(starTier);
    return MAX_SLOT_GROWTH_BY_STAR[starTier];
  }

  public static long resetGoldCost(int starTier) {
    validateStar(starTier);
    return RESET_GOLD_BY_STAR[starTier];
  }

  public static EnhanceCost enhanceCost(int starTier, int currentLevel) {
    validateStar(starTier);
    int maxLevel = MAX_ENHANCE_BY_STAR[starTier];
    if (currentLevel < 0 || currentLevel >= maxLevel) {
      throw new IllegalArgumentException(
          "Enhance level out of range: " + currentLevel + " (max " + maxLevel + ")");
    }
    int nextLevel = currentLevel + 1;
    int materialCount = starTier + currentLevel;
    String materialGlob =
        nextLevel >= 5 ? "Material_Crest_AdvancedGrowth*" : "Material_Crest_*Growth*";
    long goldCost = 1_000L * starTier * nextLevel * nextLevel;
    return new EnhanceCost(currentLevel, nextLevel, materialCount, materialGlob, goldCost);
  }

  public static GrowthCost growthCost(int starTier, int slotIndex, int currentGrowth, int steps) {
    validateStar(starTier);
    if (slotIndex < 0 || slotIndex >= SLOT_COUNT) {
      throw new IllegalArgumentException("Invalid growth slot: " + slotIndex);
    }
    if (steps <= 0 || steps > MAX_GROWTH_BATCH) {
      throw new IllegalArgumentException("Invalid growth steps: " + steps);
    }
    int maxGrowth = MAX_SLOT_GROWTH_BY_STAR[starTier];
    int targetGrowth = Math.addExact(currentGrowth, steps);
    if (currentGrowth < 0 || targetGrowth > maxGrowth) {
      throw new IllegalArgumentException(
          "Growth exceeds cap: " + targetGrowth + " > " + maxGrowth);
    }
    int essenceCount = 0;
    long goldCost = 0L;
    for (int g = currentGrowth + 1; g <= targetGrowth; g++) {
      int tierStep = 1 + (g - 1) / 5;
      essenceCount = Math.addExact(essenceCount, tierStep);
      goldCost = Math.addExact(goldCost, 500L * starTier * tierStep);
    }
    return new GrowthCost(slotIndex, currentGrowth, targetGrowth, essenceCount, goldCost);
  }

  public static Map<String, Double> enhanceBonuses(int starTier, int enhanceLevel) {
    validateStar(starTier);
    if (enhanceLevel <= 0) {
      return Map.of();
    }
    int clamped = Math.min(enhanceLevel, MAX_ENHANCE_BY_STAR[starTier]);
    double attack = 0.0;
    double critRating = 0.0;
    double critDamageRate = 0.0;
    double maxHp = 0.0;
    for (int lv = 1; lv <= clamped; lv++) {
      int band = 1 + (lv - 1) / 3;
      double milestone = (lv % 5 == 0) ? 1.5 : 1.0;
      attack += (12.0 * starTier * band) * milestone;
      critRating += (6.0 * starTier * band) * milestone;
      critDamageRate += (0.002 * starTier * band) * milestone;
      maxHp += (60.0 * starTier * band) * milestone;
    }
    Map<String, Double> out = new LinkedHashMap<>();
    out.put("AttackPower", attack);
    out.put("CriticalRating", critRating);
    out.put("CriticalDamageRate", critDamageRate);
    out.put("MaxHp", maxHp);
    return Collections.unmodifiableMap(out);
  }

  public static Map<String, Double> growthBonuses(int starTier, int[] slotGrowths) {
    validateStar(starTier);
    if (slotGrowths == null || slotGrowths.length != SLOT_COUNT) {
      throw new IllegalArgumentException("Expected " + SLOT_COUNT + " growth slots");
    }
    int maxGrowth = MAX_SLOT_GROWTH_BY_STAR[starTier];
    Map<String, Double> out = new LinkedHashMap<>();
    for (int slot = 0; slot < SLOT_COUNT; slot++) {
      int g = slotGrowths[slot];
      if (g < 0 || g > maxGrowth) {
        throw new IllegalArgumentException("Slot growth out of bounds: " + g);
      }
      if (g > 0) {
        double value = SLOT_UNIT_BONUS[slot] * starTier * g;
        out.put(SLOT_STAT_KEYS[slot], value);
      }
    }
    return Collections.unmodifiableMap(out);
  }

  public static CrestMeta resolveMeta(
      Connection connection, String resourceRoot, String crestId) throws SQLException {
    if (crestId == null || crestId.isBlank() || !crestId.equals(crestId.strip())) {
      throw new IllegalArgumentException("Invalid crestId");
    }
    XmlCrestCatalog xmlCatalog = loadXmlCatalog(resourceRoot);
    Integer star = xmlCatalog.explicitStars().get(crestId);
    if (star == null && connection != null) {
      star = resolveStarFromItemInfo(connection, crestId);
    }
    if (star == null && isKnownInCatalogue(resourceRoot, xmlCatalog, crestId)) {
      star = MIN_STAR;
    }
    if (star == null) {
      throw new IllegalArgumentException("Unknown crestId: " + crestId);
    }
    int validStar = clampStar(star);
    return new CrestMeta(
        crestId,
        validStar,
        MAX_ENHANCE_BY_STAR[validStar],
        MAX_SLOT_GROWTH_BY_STAR[validStar],
        RESET_GOLD_BY_STAR[validStar]);
  }

  public static Map<String, Integer> loadXmlStars(String resourceRoot) {
    return loadXmlCatalog(resourceRoot).explicitStars();
  }

  public static void clearCache() {
    XML_CATALOG_CACHE.clear();
  }

  private static XmlCrestCatalog loadXmlCatalog(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return XmlCrestCatalog.EMPTY;
    }
    Path key = Path.of(resourceRoot).toAbsolutePath().normalize();
    return XML_CATALOG_CACHE.computeIfAbsent(key, L013CrestCurveTable::parseXmlCatalog);
  }

  private static boolean isKnownInCatalogue(
      String resourceRoot, XmlCrestCatalog xmlCatalog, String crestId) {
    if (xmlCatalog.knownCrests().contains(crestId)) {
      return true;
    }
    for (var entry : CollectionPassiveService.catalog(resourceRoot).values()) {
      if (entry.category() == CollectionPassiveService.Category.CREST
          && entry.registrations().contains(crestId)) {
        return true;
      }
    }
    return false;
  }

  private static XmlCrestCatalog parseXmlCatalog(Path root) {
    // Trigger CollectionPassiveService validation so malformed crest catalogs are consistently handled.
    CollectionPassiveService.catalog(root.toString());
    Path xmlPath = root.resolve("Common/Database/CrestCollectionInfo_CN.xml");
    if (!Files.isRegularFile(xmlPath)) {
      return XmlCrestCatalog.EMPTY;
    }
    try {
      String xml = readXmlText(xmlPath);
      Document doc = secureFactory().newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
      Element info = firstChild(doc.getDocumentElement(), "CrestCollectionInfo");
      Element crests = info == null ? null : firstChild(info, "Crests");
      if (crests == null) {
        return XmlCrestCatalog.EMPTY;
      }
      Set<String> known = new LinkedHashSet<>();
      Map<String, Integer> stars = new LinkedHashMap<>();
      for (Node n = crests.getFirstChild(); n != null; n = n.getNextSibling()) {
        if (n instanceof Element item && "item".equals(item.getTagName())) {
          addCrestStarEntry(item, known, stars);
        }
      }
      return new XmlCrestCatalog(
          Collections.unmodifiableSet(known), Collections.unmodifiableMap(stars));
    } catch (Exception ex) {
      throw new IllegalStateException("Failed parsing CrestCollectionInfo_CN.xml", ex);
    }
  }

  private static void addCrestStarEntry(
      Element item, Set<String> knownOut, Map<String, Integer> starsOut) {
    Element keyEl = firstChild(item, "key");
    Element valEl = firstChild(item, "value");
    if (keyEl == null || valEl == null) {
      return;
    }
    String id = keyEl.getAttribute("value");
    if (id == null || id.isBlank()) {
      return;
    }
    String normalizedId = id.strip();
    knownOut.add(normalizedId);
    String raw = valEl.getAttribute("value");
    if (raw == null || raw.isBlank()) {
      return;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      starsOut.put(normalizedId, clampStar(parsed));
    } catch (NumberFormatException ex) {
      LOG.warn(
          "[l013] ignoring non-integer crest star value for crestId='{}': '{}'",
          normalizedId,
          raw);
    }
  }

  private static Integer resolveStarFromItemInfo(Connection connection, String crestId)
      throws SQLException {
    if (!tableExists(connection, "ItemInfo")) {
      return null;
    }
    boolean hasUseEffect = columnExists(connection, "ItemInfo", "UsableInfo_UseEffect");
    String sql =
        hasUseEffect
            ? "SELECT Grade FROM ItemInfo WHERE UsableInfo_Params_key='CrestId'"
                + " AND UsableInfo_Params_value=?"
                + " AND (UsableInfo_UseEffect='REGISTER_CREST' OR coalesce(UsableInfo_UseEffect,'')='')"
                + " ORDER BY CASE WHEN UsableInfo_UseEffect='REGISTER_CREST' THEN 0 ELSE 1 END, rowid LIMIT 1"
            : "SELECT Grade FROM ItemInfo WHERE UsableInfo_Params_key='CrestId'"
                + " AND UsableInfo_Params_value=? ORDER BY rowid LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, crestId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return gradeToStar(rs.getString(1));
      }
    }
  }

  private static int gradeToStar(String grade) {
    if (grade == null || grade.isBlank()) {
      return 2;
    }
    return switch (grade.trim().toUpperCase(Locale.ROOT)) {
      case "LOW", "NORMAL", "COMMON", "1" -> 1;
      case "MIDDLE", "MAGIC", "UNCOMMON", "2" -> 2;
      case "HIGH", "RARE", "3" -> 3;
      case "LEGEND", "UNIQUE", "EPIC", "4" -> 4;
      case "MYTH", "SUPER", "ANCIENT", "5" -> 5;
      default -> 2;
    };
  }

  private static boolean tableExists(Connection connection, String name) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean columnExists(Connection connection, String table, String column)
      throws SQLException {
    String sql = "SELECT 1 FROM pragma_table_info('" + table + "') WHERE name=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, column);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void validateStar(int starTier) {
    if (starTier < MIN_STAR || starTier > MAX_STAR) {
      throw new IllegalArgumentException("Star tier out of range [1..5]: " + starTier);
    }
  }

  private static int clampStar(int star) {
    return Math.max(MIN_STAR, Math.min(MAX_STAR, star));
  }

  private static Element firstChild(Element parent, String tag) {
    if (parent == null) {
      return null;
    }
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        return e;
      }
    }
    return null;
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
    } catch (ParserConfigurationException | IllegalArgumentException ex) {
      throw new IllegalStateException("Cannot configure secure XML parser", ex);
    }
    return dbf;
  }
}
