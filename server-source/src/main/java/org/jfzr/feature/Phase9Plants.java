// 【模块职责】从中文植物资源文件读取植物 ID、品阶、种子费用、生长时长与收获表。
// 【上游入口与下游输出】Phase9Endgame 与 Phase9HomesteadActivities 通过资源根加载 PlantInfo_CN.xml。
// 【线程模型与不变量】配置缓存并发共享，不记录种植者或完成时间。
// 【安全修改指南（供人类与轻量 AI 阅读）】补植物需有原始资源行，读取失败不得当成已种植。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.protocol.ItemHash;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

final class Phase9Plants {
  private static final int DEFAULT_FREE_SLOTS = 1;
  private static final int DEFAULT_PREMIUM_SLOTS = 2;
  static final String HARVEST_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p9_plant_harvest("
          + "account_id INTEGER NOT NULL,"
          + "plant_id TEXT NOT NULL,"
          + "harvest_count INTEGER NOT NULL CHECK(harvest_count>=1),"
          + "PRIMARY KEY(account_id,plant_id))";
  static final String COLLECTION_REWARD_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p9_plant_collection_reward("
          + "account_id INTEGER NOT NULL,"
          + "collection_index INTEGER NOT NULL CHECK(collection_index>=1),"
          + "PRIMARY KEY(account_id,collection_index))";

  record AccountPlantSync(
      Map<Long, Integer> harvestedPlants, List<Integer> rewardedCollectionIndices) {}

  enum GrowthStage {
    SEED,
    SPROUT,
    GROWING,
    MATURE
  }

  record GrowthProgress(
      GrowthStage stage, long elapsedSeconds, long remainingSeconds, boolean mature) {}

  record GardenSlotLimits(int freeSlots, int premiumSlots) {}

  record PlantSpec(
      String id,
      String grade,
      int seedCost,
      long growthSeconds,
      int harvestGold,
      int harvestEssence,
      String rewardItem) {
    String seedItem() {
      return "Plant_Seed_" + id;
    }
  }

  private record PlantCatalog(Map<String, PlantSpec> specs, GardenSlotLimits slotLimits) {}

  private static final Map<Path, PlantCatalog> CACHE =
      new java.util.concurrent.ConcurrentHashMap<>();

  private Phase9Plants() {}

  static PlantSpec spec(String root, String id) {
    if (id == null || id.isBlank()) {
      return null;
    }
    return catalog(root).get(id);
  }

  static GardenSlotLimits slotLimits(String root) {
    return loadCatalog(root).slotLimits();
  }

  static GrowthProgress progress(PlantSpec spec, long readyEpochSeconds, long nowEpochSeconds) {
    long duration = spec == null ? 300L : Math.max(1L, spec.growthSeconds());
    long remaining = Math.max(0L, readyEpochSeconds - nowEpochSeconds);
    if (remaining == 0L) {
      return new GrowthProgress(GrowthStage.MATURE, duration, 0L, true);
    }
    long elapsed = Math.max(0L, Math.min(duration, duration - remaining));
    long scaled = elapsed * 3L;
    GrowthStage stage;
    if (scaled < duration) {
      stage = GrowthStage.SEED;
    } else if (scaled < duration * 2L) {
      stage = GrowthStage.SPROUT;
    } else {
      stage = GrowthStage.GROWING;
    }
    return new GrowthProgress(stage, elapsed, remaining, false);
  }

  static Map<String, PlantSpec> catalog(String root) {
    return loadCatalog(root).specs();
  }

  private static PlantCatalog loadCatalog(String root) {
    Path key = Path.of(root).toAbsolutePath().normalize();
    return CACHE.computeIfAbsent(key, Phase9Plants::read);
  }

  private static PlantSpec buildSpec(String id, String grade) {
    String normalized = (grade == null || grade.isBlank()) ? "HIGH" : grade.trim().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "LOW" -> new PlantSpec(id, normalized, 10, 120L, 20, 1, "Plant_Harvest_" + id);
      case "MIDDLE" -> new PlantSpec(id, normalized, 15, 180L, 30, 1, "Plant_Harvest_" + id);
      case "RARE" -> new PlantSpec(id, normalized, 35, 600L, 70, 3, "Plant_Harvest_" + id);
      case "LEGENDARY" -> new PlantSpec(id, normalized, 60, 1200L, 130, 4, "Plant_Harvest_" + id);
      case "MYTH" -> new PlantSpec(id, normalized, 100, 1800L, 220, 6, "Plant_Harvest_" + id);
      default -> new PlantSpec(id, normalized, 20, 300L, 35, 2, "Plant_Harvest_" + id);
    };
  }

  private static int readOptionalSlotCount(Document xml, String tag, int fallback) {
    Element el = (Element) xml.getElementsByTagName(tag).item(0);
    if (el == null) {
      return fallback;
    }
    String raw = el.getAttribute("value").trim();
    if (raw.isEmpty()) {
      return fallback;
    }
    int value = Integer.parseInt(raw);
    Phase9Endgame.require(value >= 0);
    return value;
  }

  private static PlantCatalog read(Path root) {
    try {
      var documentBuilderFactory = DocumentBuilderFactory.newInstance();
      documentBuilderFactory.setFeature(
          "http://apache.org/xml/features/disallow-doctype-decl", true);
      documentBuilderFactory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      documentBuilderFactory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      byte[] bytes = Files.readAllBytes(root.resolve("Common/Database/PlantInfo_CN.xml"));
      var charset =
          bytes.length > 1 && (bytes[0] == -1 || bytes[0] == -2)
              ? StandardCharsets.UTF_16
              : StandardCharsets.UTF_8;
      String text = new String(bytes, charset);
      var xml =
          documentBuilderFactory
              .newDocumentBuilder()
              .parse(new InputSource(new java.io.StringReader(text.substring(text.indexOf('<')))));
      int freeSlots = readOptionalSlotCount(xml, "FreeSlotMaxCount", DEFAULT_FREE_SLOTS);
      int premiumSlots = readOptionalSlotCount(xml, "PremiumSlotMaxCount", DEFAULT_PREMIUM_SLOTS);
      var list = (Element) xml.getElementsByTagName("Objects").item(0);
      var map = new LinkedHashMap<String, PlantSpec>();
      for (var node = list.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (!(node instanceof Element element) || !element.getTagName().equals("item")) {
          continue;
        }
        Element id = (Element) element.getElementsByTagName("Id").item(0);
        if (id == null || id.getAttribute("value").isBlank()) {
          continue;
        }
        String plantId = id.getAttribute("value");
        Element gradeEl = (Element) element.getElementsByTagName("Grade").item(0);
        String grade = gradeEl == null ? "HIGH" : gradeEl.getAttribute("value");
        map.put(plantId, buildSpec(plantId, grade));
      }
      return new PlantCatalog(Map.copyOf(map), new GardenSlotLimits(freeSlots, premiumSlots));
    } catch (Exception ex) {
      throw new IllegalArgumentException("Invalid plant catalog", ex);
    }
  }

  static void ensureAccountTables(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(HARVEST_TABLE_DDL);
      st.execute(COLLECTION_REWARD_TABLE_DDL);
    }
  }

  static long resolveAccountId(Connection connection, long owner) throws SQLException {
    if (!hasAccountIdColumn(connection)) {
      return owner;
    }
    return Phase9Endgame.one(connection, "SELECT account_id FROM game_character WHERE id=?", owner);
  }

  private static boolean hasAccountIdColumn(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('game_character')")) {
      while (rs.next()) {
        if ("account_id".equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static boolean recordHarvest(Connection connection, long owner, String plantId)
      throws SQLException {
    Phase9Endgame.require(plantId != null && !plantId.isBlank());
    ensureAccountTables(connection);
    long accountId = resolveAccountId(connection, owner);
    int inserted =
        Phase9Endgame.exec(
            connection,
            "INSERT OR IGNORE INTO p9_plant_harvest(account_id,plant_id,harvest_count)"
                + " VALUES(?,?,1)",
            accountId,
            plantId);
    if (inserted == 1) {
      return true;
    }
    Phase9Endgame.require(
        Phase9Endgame.exec(
                connection,
                "UPDATE p9_plant_harvest SET harvest_count=harvest_count+1"
                    + " WHERE account_id=? AND plant_id=?",
                accountId,
                plantId)
            == 1);
    return false;
  }

  static long harvestedSpeciesCount(Connection connection, long owner) throws SQLException {
    ensureAccountTables(connection);
    long accountId = resolveAccountId(connection, owner);
    return Phase9Endgame.one(
        connection,
        "SELECT count(*) FROM p9_plant_harvest WHERE account_id=? AND harvest_count>0",
        accountId);
  }

  static void recordCollectionReward(Connection connection, long owner, int index)
      throws SQLException {
    Phase9Endgame.require(index >= 1);
    ensureAccountTables(connection);
    long accountId = resolveAccountId(connection, owner);
    Phase9Endgame.require(
        Phase9Endgame.exec(
                connection,
                "INSERT OR IGNORE INTO p9_plant_collection_reward(account_id,collection_index)"
                    + " VALUES(?,?)",
                accountId,
                index)
            == 1);
  }

  static AccountPlantSync loadAccountSync(Phase9Endgame game) throws Exception {
    return game.read(
        connection -> {
          long accountId = resolveAccountId(connection, game.who);
          Map<Long, Integer> harvested = loadHarvestedPlants(connection, accountId);
          List<Integer> rewarded = loadRewardedIndices(connection, accountId);
          return new AccountPlantSync(Collections.unmodifiableMap(harvested), List.copyOf(rewarded));
        });
  }

  private static Map<Long, Integer> loadHarvestedPlants(Connection connection, long accountId)
      throws SQLException {
    Map<Long, Integer> harvested = new TreeMap<>();
    if (Phase9Endgame.one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p9_plant_harvest'")
        == 0) {
      return harvested;
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT plant_id,harvest_count FROM p9_plant_harvest"
                + " WHERE account_id=? AND harvest_count>0 ORDER BY plant_id")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long hashKey = Integer.toUnsignedLong(ItemHash.of(rs.getString(1)));
          harvested.merge(hashKey, rs.getInt(2), Integer::sum);
        }
      }
    }
    return harvested;
  }

  private static List<Integer> loadRewardedIndices(Connection connection, long accountId)
      throws SQLException {
    List<Integer> indices = new ArrayList<>();
    if (Phase9Endgame.one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table'"
                + " AND name='p9_plant_collection_reward'")
        == 0) {
      return indices;
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT collection_index FROM p9_plant_collection_reward"
                + " WHERE account_id=? ORDER BY collection_index")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          indices.add(rs.getInt(1));
        }
      }
    }
    return indices;
  }
}
