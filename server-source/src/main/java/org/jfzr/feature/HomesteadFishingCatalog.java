// 【模块职责】读取 FishingDropRules_CN.xml 鱼获权重表，计算鱼获品质尺寸并持久化钓鱼图鉴纪录。
// 【上游入口与下游输出】Phase9HomesteadActivities 调用；读资源目录并读写 p9_fishing_codex 表。
// 【线程模型与不变量】目录缓存并发共享；图鉴写入随外层事务原子提交或回滚，不改原有掉率表。
// 【修改后的验证入口】运行 Phase9EndgameAndWaterRegression、PhaseFLifeGmRegression 与 LoopG06HomesteadLifecycleRegression。
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.feature.Phase9HomesteadActivities.FishLoot;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

final class HomesteadFishingCatalog {
  record FishCodexEntry(
      String itemId,
      String grade,
      int catchCount,
      int maxSizeCm,
      int lastSizeCm,
      long firstCaughtAt,
      long lastCaughtAt) {}

  static final List<FishLoot> DEFAULT_LOOT_TABLE =
      List.of(
          new FishLoot("Material_Fishing_Fish02", "MATERIAL_TAB", "LOW", 35, 6, 11),
          new FishLoot("Material_Fishing_Fish03", "MATERIAL_TAB", "HIGH", 15, 12, 20),
          new FishLoot(
              "CN_Event_1306x_Fishing_Reward_08_Bind", "MATERIAL_TAB", "LEGENDARY", 10, 20, 35),
          new FishLoot("Box_Fishing_Random_Drop01", "CONSUME_TAB", "LEGENDARY", 8, 18, 30),
          new FishLoot("material_Lapisium_Shard", "MATERIAL_TAB", "LOW", 25, 5, 9),
          new FishLoot("CN_Event_1306x_Fishing_Reward_01_Bind", "CONSUME_TAB", "RARE", 7, 10, 16));

  private static final String CODEX_DDL =
      "CREATE TABLE IF NOT EXISTS p9_fishing_codex("
          + "owner INTEGER NOT NULL,item_id TEXT NOT NULL,grade TEXT NOT NULL,"
          + "catch_count INTEGER NOT NULL CHECK(catch_count>=0),"
          + "max_size_cm INTEGER NOT NULL CHECK(max_size_cm>=0),"
          + "last_size_cm INTEGER NOT NULL CHECK(last_size_cm>=0),"
          + "first_caught_at INTEGER NOT NULL,last_caught_at INTEGER NOT NULL,"
          + "PRIMARY KEY(owner,item_id))";

  static final List<String> DEFAULT_BAIT_IDS =
      List.of(
          "Consume_Fishing_Bait_01",
          "Consume_Fishing_Bait_02",
          "Consume_Fishing_Bait_03",
          "Consume_Fishing_Bait_04",
          "Consume_Fishing_Bait_05",
          "Consume_Event_Fishing_Bait_01");

  private static final List<String> BAIT_INFO_RELATIVE_PATHS =
      List.of("Common/Database/FishingInfo.xml");

  private static final Map<Path, List<FishLoot>> CACHE = new ConcurrentHashMap<>();
  private static final Map<Path, List<String>> BAIT_CACHE = new ConcurrentHashMap<>();

  private HomesteadFishingCatalog() {}

  static List<String> defaultBaitOrder(String root) {
    if (root == null || root.isBlank()) {
      return DEFAULT_BAIT_IDS;
    }
    Path key = Path.of(root).toAbsolutePath().normalize();
    return BAIT_CACHE.computeIfAbsent(key, HomesteadFishingCatalog::loadBaitOrderOrDefault);
  }

  static boolean isValidBaitItem(String root, String itemId) {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    String trimmed = itemId.trim();
    if (defaultBaitOrder(root).contains(trimmed)) {
      return true;
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    return lower.contains("bait") && !lower.startsWith("equip_");
  }

  static List<FishLoot> lootTable(String root) {
    if (root == null || root.isBlank()) {
      return DEFAULT_LOOT_TABLE;
    }
    Path key = Path.of(root).toAbsolutePath().normalize();
    return CACHE.computeIfAbsent(key, HomesteadFishingCatalog::loadOrDefault);
  }

  static FishLoot pickLoot(String root, long seed) {
    return pickFrom(lootTable(root), seed);
  }

  static FishLoot pickDefaultLoot(long seed) {
    return pickFrom(DEFAULT_LOOT_TABLE, seed);
  }

  static FishLoot pickFrom(List<FishLoot> table, long seed) {
    int totalWeight = 0;
    for (FishLoot loot : table) {
      totalWeight += loot.weight();
    }
    if (totalWeight <= 0) {
      return DEFAULT_LOOT_TABLE.getFirst();
    }
    int roll = (int) Math.floorMod(seed, (long) totalWeight);
    int acc = 0;
    for (FishLoot loot : table) {
      acc += loot.weight();
      if (roll < acc) {
        return loot;
      }
    }
    return table.getFirst();
  }

  static int fishSizeCm(FishLoot loot, long seed) {
    String grade = loot == null || loot.grade() == null ? "LOW" : loot.grade().toUpperCase(Locale.ROOT);
    int minCm =
        switch (grade) {
          case "LOW" -> 15;
          case "MIDDLE" -> 30;
          case "HIGH" -> 40;
          case "RARE" -> 60;
          case "LEGENDARY" -> 90;
          case "MYTH" -> 130;
          default -> 25;
        };
    int span =
        switch (grade) {
          case "LOW" -> 26;
          case "MIDDLE" -> 31;
          case "HIGH" -> 36;
          case "RARE" -> 41;
          case "LEGENDARY" -> 61;
          case "MYTH" -> 71;
          default -> 31;
        };
    long mixed = seed * 6364136223846793005L + 1442695040888963407L;
    return minCm + (int) Math.floorMod(mixed >>> 16, (long) span);
  }

  static void recordCatch(
      Connection connection, long owner, FishLoot loot, int sizeCm, long nowEpochSeconds)
      throws SQLException {
    ensureCodexTable(connection);
    String sql =
        "INSERT INTO p9_fishing_codex(owner,item_id,grade,catch_count,max_size_cm,last_size_cm,"
            + "first_caught_at,last_caught_at) VALUES(?,?,?,1,?,?,?,?) "
            + "ON CONFLICT(owner,item_id) DO UPDATE SET "
            + "grade=excluded.grade,"
            + "catch_count=catch_count+1,"
            + "max_size_cm=max(max_size_cm,excluded.max_size_cm),"
            + "last_size_cm=excluded.last_size_cm,"
            + "last_caught_at=excluded.last_caught_at";
    Phase9Endgame.exec(
        connection,
        sql,
        owner,
        loot.itemId(),
        loot.grade(),
        sizeCm,
        sizeCm,
        nowEpochSeconds,
        nowEpochSeconds);
  }

  static List<FishCodexEntry> listCodex(Phase9Endgame ctx) throws Exception {
    return ctx.read(
        connection -> {
          if (!hasCodexTable(connection)) {
            return List.of();
          }
          List<FishCodexEntry> out = new ArrayList<>();
          String sql =
              "SELECT item_id,grade,catch_count,max_size_cm,last_size_cm,first_caught_at,last_caught_at "
                  + "FROM p9_fishing_codex WHERE owner=? ORDER BY item_id";
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, ctx.who);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                out.add(
                    new FishCodexEntry(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getInt(3),
                        rs.getInt(4),
                        rs.getInt(5),
                        rs.getLong(6),
                        rs.getLong(7)));
              }
            }
          }
          return List.copyOf(out);
        });
  }

  private static void ensureCodexTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(CODEX_DDL);
    }
  }

  private static boolean hasCodexTable(Connection connection) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p9_fishing_codex' LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static final List<String> DROP_RULE_RELATIVE_PATHS =
      List.of(
          "Common/Database/FishingDropRules_CN.xml",
          "Common/Database/FishingDropRuleInfos.xml");

  private static List<FishLoot> loadOrDefault(Path root) {
    Path file = resolveDropRuleFile(root);
    if (file == null) {
      return DEFAULT_LOOT_TABLE;
    }
    try {
      List<FishLoot> parsed = parseXml(file);
      return parsed.isEmpty() ? DEFAULT_LOOT_TABLE : List.copyOf(parsed);
    } catch (Exception ex) {
      throw new IllegalArgumentException("Invalid fishing drop rules: " + file, ex);
    }
  }

  private static List<String> loadBaitOrderOrDefault(Path root) {
    Path file = resolveRelativeFile(root, BAIT_INFO_RELATIVE_PATHS);
    if (file == null) {
      return DEFAULT_BAIT_IDS;
    }
    try {
      List<String> parsed = parseBaitIdsXml(file);
      if (parsed.isEmpty()) {
        return DEFAULT_BAIT_IDS;
      }
      java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(parsed);
      merged.addAll(DEFAULT_BAIT_IDS);
      return List.copyOf(merged);
    } catch (Exception ex) {
      throw new IllegalArgumentException("Invalid fishing info: " + file, ex);
    }
  }

  private static List<String> parseBaitIdsXml(Path file) throws Exception {
    Document doc = parseDocument(file);
    if (doc == null) {
      return List.of();
    }
    NodeList items = doc.getElementsByTagName("item");
    java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
    for (int i = 0; i < items.getLength(); i++) {
      Element el = (Element) items.item(i);
      String baitId = firstValue(el, "BaitItemId", "BaitId");
      if (!baitId.isBlank()) {
        out.add(baitId);
      }
    }
    return List.copyOf(out);
  }

  private static Path resolveRelativeFile(Path root, List<String> relativePaths) {
    for (String relativePath : relativePaths) {
      Path candidate = root.resolve(relativePath);
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  private static Path resolveDropRuleFile(Path root) {
    return resolveRelativeFile(root, DROP_RULE_RELATIVE_PATHS);
  }

  private static Document parseDocument(Path file) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    byte[] bytes = Files.readAllBytes(file);
    var charset =
        bytes.length > 1 && (bytes[0] == -1 || bytes[0] == -2)
            ? StandardCharsets.UTF_16
            : StandardCharsets.UTF_8;
    String text = new String(bytes, charset);
    int xmlStart = text.indexOf('<');
    if (xmlStart < 0) {
      return null;
    }
    return factory
        .newDocumentBuilder()
        .parse(new InputSource(new java.io.StringReader(text.substring(xmlStart))));
  }

  private static List<FishLoot> parseXml(Path file) throws Exception {
    Document doc = parseDocument(file);
    if (doc == null) {
      return List.of();
    }
    NodeList items = doc.getElementsByTagName("item");
    List<FishLoot> out = new ArrayList<>();
    for (int i = 0; i < items.getLength(); i++) {
      FishLoot loot = parseItem((Element) items.item(i));
      if (loot != null) {
        out.add(loot);
      }
    }
    return out;
  }

  private static FishLoot parseItem(Element element) {
    String itemId = firstValue(element, "ItemId", "Id", "RewardItemId");
    if (itemId.isBlank()) {
      return null;
    }
    int weight = parsePositiveInt(firstValue(element, "Weight", "Rate", "Probability"), 0);
    if (weight <= 0) {
      return null;
    }
    String grade = firstValue(element, "Grade");
    String normalizedGrade = grade.isBlank() ? "LOW" : grade.trim().toUpperCase(Locale.ROOT);
    String tab = firstValue(element, "InventoryTab", "Tab");
    String normalizedTab = tab.isBlank() ? "MATERIAL_TAB" : tab.trim().toUpperCase(Locale.ROOT);
    int defaultMin = defaultMinGold(normalizedGrade);
    int defaultMax = defaultMaxGold(normalizedGrade);
    int minGold = parsePositiveInt(firstValue(element, "MinGold"), defaultMin);
    int maxGold = Math.max(minGold, parsePositiveInt(firstValue(element, "MaxGold"), defaultMax));
    return new FishLoot(itemId, normalizedTab, normalizedGrade, weight, minGold, maxGold);
  }

  private static String firstValue(Element element, String... tags) {
    for (String tag : tags) {
      NodeList nodes = element.getElementsByTagName(tag);
      if (nodes.getLength() > 0 && nodes.item(0) instanceof Element child) {
        String val = child.getAttribute("value");
        if (val != null && !val.isBlank()) {
          return val.trim();
        }
      }
      String attr = element.getAttribute(tag);
      if (attr != null && !attr.isBlank()) {
        return attr.trim();
      }
    }
    return "";
  }

  private static int parsePositiveInt(String raw, int fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      int value = Integer.parseInt(raw.trim());
      return value > 0 ? value : fallback;
    } catch (NumberFormatException ex) {
      return fallback;
    }
  }

  private static int defaultMinGold(String grade) {
    return switch (grade) {
      case "LOW" -> 6;
      case "MIDDLE" -> 9;
      case "HIGH" -> 12;
      case "RARE" -> 14;
      case "LEGENDARY" -> 20;
      case "MYTH" -> 30;
      default -> 8;
    };
  }

  private static int defaultMaxGold(String grade) {
    return switch (grade) {
      case "LOW" -> 11;
      case "MIDDLE" -> 15;
      case "HIGH" -> 20;
      case "RARE" -> 22;
      case "LEGENDARY" -> 35;
      case "MYTH" -> 50;
      default -> 14;
    };
  }
}
