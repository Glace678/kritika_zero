/*
 * 【模块职责】向 P12 供应静态道具价格、商店、经验、任务奖励和职业数据。
 * 【上游入口与下游输出】P12EconomyService 与 P12StockSaveBridge 消费目录记录或原目录查询。
 * 【线程模型与不变量】读方法租借连接或接收外层连接，可选结果明确区分不存在。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证 P12 投影缺失与原目录回落，不把价格查询当作经济变更。
 */
package org.jfzr.data.dao;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import org.jfzr.data.Database;

/**
 * Read-only server-side content catalog DAO backed by {@code p12_content_*} tables and/or stock
 * SDB tables ({@code ItemInfo}, {@code SellItem}, {@code DropItemInfo}, {@code ClassInfo},
 * {@code ExpInfo}, {@code Quest}, {@code LimitedNpcShopItemInfo}).
 *
 * <p>Never writes to stock tables; {@link #applyContentSchema(Database)} applies only the isolated
 * idempotent {@code /p12_content_schema.sql} DDL for testing or content-DB bootstrapping.
 */
public final class P12ContentCatalogDao {
  private final Database database;

  public P12ContentCatalogDao(Database inputDatabase) {
    this.database = inputDatabase;
  }

  public record ItemPriceRecord(
      String itemId, String grade, int itemLevel, long sellPrice, long buyPrice, boolean canSell) {}

  public record ShopOfferPrice(
      String shopEntryId,
      String itemId,
      long buyGold,
      int stackCount,
      long unitSellPrice,
      boolean canSell) {}

  public record QuestRewardRecord(
      String questId, int level, long rewardGold, String rewardTitle) {}

  public record ClassGrowthRecord(String classId, int classType, String className) {}

  public record CatalogStats(
      int dropCount,
      int itemCount,
      int classCount,
      int expLevels,
      int shopOfferCount,
      int questCount) {}

  /** Applies idempotent {@code /p12_content_schema.sql} DDL to an isolated database. */
  public static void applyContentSchema(Database targetDatabase) {
    String sqlText = loadResourceSql("/p12_content_schema.sql");
    try (Connection connection = targetDatabase.open();
        Statement statement = connection.createStatement()) {
      for (String rawStatement : sqlText.split(";")) {
        String cleaned = stripCommentLines(rawStatement);
        if (!cleaned.isEmpty()) {
          statement.execute(cleaned);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to apply p12_content_schema.sql", failure);
    }
  }

  private static String stripCommentLines(String block) {
    StringBuilder builder = new StringBuilder();
    for (String line : block.split("\\R")) {
      String trimmed = line.trim();
      if (!trimmed.isEmpty() && !trimmed.startsWith("--")) {
        builder.append(line).append('\n');
      }
    }
    return builder.toString().trim();
  }

  /**
   * Loads real runtime NPC shop buy/sell pairs from {@code p12_content_shop_item} joined with
   * {@code p12_content_item_price}, falling back to stock {@code SellItem} joined with
   * {@code ItemInfo}. Never fabricates buy prices.
   */
  public List<ShopOfferPrice> loadRuntimeNpcShopOffers() {
    try (Connection connection = this.database.open()) {
      if (tableExists(connection, "p12_content_shop_item")
          && tableExists(connection, "p12_content_item_price")) {
        List<ShopOfferPrice> contentOffers = queryContentShopOffers(connection);
        if (!contentOffers.isEmpty()) {
          return contentOffers;
        }
      }
      if (tableExists(connection, "SellItem") && tableExists(connection, "ItemInfo")) {
        return queryStockSellItemOffers(connection);
      }
      return List.of();
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load runtime NPC shop offers", failure);
    }
  }

  public Optional<ItemPriceRecord> findItemPrice(String itemId) {
    if (itemId == null || itemId.isBlank()) {
      return Optional.empty();
    }
    try (Connection connection = this.database.open()) {
      return findItemPriceInConnection(connection, itemId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query item price for " + itemId, failure);
    }
  }

  /** Queries item pricing on an existing SQLite connection (safe inside write transactions). */
  public static Optional<ItemPriceRecord> findItemPriceInConnection(
      Connection connection, String itemId) throws SQLException {
    if (connection == null || itemId == null || itemId.isBlank()) {
      return Optional.empty();
    }
    if (tableExists(connection, "p12_content_item_price")) {
      Optional<ItemPriceRecord> fromContent = queryContentItem(connection, itemId);
      if (fromContent.isPresent()) {
        return fromContent;
      }
    }
    if (tableExists(connection, "ItemInfo")) {
      return queryStockItem(connection, itemId);
    }
    return Optional.empty();
  }

  public OptionalLong findExpRequired(int level) {
    if (level <= 0) {
      return OptionalLong.empty();
    }
    try (Connection connection = this.database.open()) {
      if (tableExists(connection, "p12_content_exp_curve")) {
        OptionalLong fromContent =
            querySingleLong(
                connection,
                "SELECT exp_required FROM p12_content_exp_curve WHERE level = ? LIMIT 1",
                level);
        if (fromContent.isPresent()) {
          return fromContent;
        }
      }
      OptionalLong fromCurve = queryStockExpCurve(connection, level);
      if (fromCurve.isPresent()) {
        return fromCurve;
      }
      return queryStockExpInfo(connection, level);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query exp curve for level " + level, failure);
    }
  }

  public Optional<QuestRewardRecord> findQuestReward(String questId) {
    if (questId == null || questId.isBlank()) {
      return Optional.empty();
    }
    try (Connection connection = this.database.open()) {
      if (tableExists(connection, "p12_content_quest_reward")) {
        Optional<QuestRewardRecord> fromContent = queryContentQuest(connection, questId);
        if (fromContent.isPresent()) {
          return fromContent;
        }
      }
      if (tableExists(connection, "Quest")) {
        return queryStockQuest(connection, questId);
      }
      return Optional.empty();
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query quest reward for " + questId, failure);
    }
  }

  public Optional<ClassGrowthRecord> findClassGrowth(int classType) {
    try (Connection connection = this.database.open()) {
      if (tableExists(connection, "p12_content_class_growth")) {
        Optional<ClassGrowthRecord> fromContent = queryContentClass(connection, classType);
        if (fromContent.isPresent()) {
          return fromContent;
        }
      }
      if (tableExists(connection, "ClassInfo")) {
        return queryStockClass(connection, classType);
      }
      return Optional.empty();
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query class growth for " + classType, failure);
    }
  }

  public CatalogStats loadCatalogStats() {
    try (Connection connection = this.database.open()) {
      int drops = countBestTable(connection, "p12_content_drop_table", "DropItemInfo");
      int items = countBestTable(connection, "p12_content_item_price", "ItemInfo");
      int classes = countBestTable(connection, "p12_content_class_growth", "ClassInfo");
      int exp = countBestTable(connection, "p12_content_exp_curve", "ExpInfo");
      int shops = countBestTable(connection, "p12_content_shop_item", "SellItem");
      int quests = countBestTable(connection, "p12_content_quest_reward", "Quest");
      return new CatalogStats(drops, items, classes, exp, shops, quests);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query content catalog stats", failure);
    }
  }

  private static List<ShopOfferPrice> queryContentShopOffers(Connection connection)
      throws SQLException {
    String selectSql =
        "SELECT s.shop_entry_id, s.output_item_id, s.price, s.stack_count, i.sell_price, i.can_sell "
            + "FROM p12_content_shop_item s "
            + "JOIN p12_content_item_price i ON i.item_id = s.output_item_id "
            + "WHERE s.price > 0 AND i.can_sell = 1 AND i.sell_price > 0";
    List<ShopOfferPrice> offers = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(selectSql);
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        offers.add(
            new ShopOfferPrice(
                rows.getString(1),
                rows.getString(2),
                rows.getLong(3),
                Math.max(1, rows.getInt(4)),
                rows.getLong(5),
                rows.getInt(6) != 0));
      }
    }
    return List.copyOf(offers);
  }

  private static List<ShopOfferPrice> queryStockSellItemOffers(Connection connection)
      throws SQLException {
    String selectSql =
        "SELECT COALESCE(si.Id, CAST(si.row_id AS TEXT)), si.OutputItemId, "
            + "CAST(si.Price_Gold AS INTEGER), "
            + "COALESCE(NULLIF(CAST(si.OutputItemStackCount AS INTEGER), 0), 1), "
            + "i.SellPrice, i.CanSellTotheShop "
            + "FROM SellItem si JOIN ItemInfo i ON i.Id = si.OutputItemId "
            + "WHERE CAST(si.Price_Gold AS INTEGER) > 0";
    List<ShopOfferPrice> offers = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(selectSql);
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        long buyGold = rows.getLong(3);
        long unitSell = parseLongSafe(rows.getString(5));
        boolean canSell = parseCanSell(rows.getString(6));
        if (buyGold > 0L && canSell && unitSell > 0L) {
          offers.add(
              new ShopOfferPrice(
                  rows.getString(1),
                  rows.getString(2),
                  buyGold,
                  Math.max(1, rows.getInt(4)),
                  unitSell,
                  true));
        }
      }
    }
    return List.copyOf(offers);
  }

  private static Optional<ItemPriceRecord> queryContentItem(Connection connection, String itemId)
      throws SQLException {
    String selectSql =
        "SELECT item_id, grade, item_level, sell_price, buy_price, can_sell "
            + "FROM p12_content_item_price WHERE item_id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return Optional.of(
              new ItemPriceRecord(
                  rows.getString(1),
                  rows.getString(2),
                  rows.getInt(3),
                  rows.getLong(4),
                  rows.getLong(5),
                  rows.getInt(6) != 0));
        }
      }
    }
    return Optional.empty();
  }

  private static Optional<ItemPriceRecord> queryStockItem(Connection connection, String itemId)
      throws SQLException {
    String selectSql =
        "SELECT Id, COALESCE(Grade, ''), COALESCE(CAST(ItemLevel AS INTEGER), 1), "
            + "SellPrice, CanSellTotheShop FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          long sellPrice = Math.max(0L, parseLongSafe(rows.getString(4)));
          boolean canSell = parseCanSell(rows.getString(5));
          return Optional.of(
              new ItemPriceRecord(
                  rows.getString(1), rows.getString(2), rows.getInt(3), sellPrice, 0L, canSell));
        }
      }
    }
    return Optional.empty();
  }

  private static Optional<QuestRewardRecord> queryContentQuest(
      Connection connection, String questId) throws SQLException {
    String selectSql =
        "SELECT quest_id, quest_level, reward_gold, reward_title "
            + "FROM p12_content_quest_reward WHERE quest_id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, questId);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return Optional.of(
              new QuestRewardRecord(
                  rows.getString(1), rows.getInt(2), rows.getLong(3), rows.getString(4)));
        }
      }
    }
    return Optional.empty();
  }

  private static Optional<QuestRewardRecord> queryStockQuest(Connection connection, String questId)
      throws SQLException {
    boolean hasGold = hasColumn(connection, "Quest", "CompleteReward_Gold");
    boolean hasTitle = hasColumn(connection, "Quest", "CompleteReward_Title");
    String selectSql =
        hasGold && hasTitle
            ? "SELECT Id, COALESCE(CAST(Level AS INTEGER), 1), "
                + "COALESCE(CompleteReward_Gold, '0'), COALESCE(CompleteReward_Title, '') "
                + "FROM Quest WHERE Id = ? LIMIT 1"
            : "SELECT Id, COALESCE(CAST(Level AS INTEGER), 1) FROM Quest WHERE Id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, questId);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          long gold = hasGold && hasTitle ? Math.max(0L, parseLongSafe(rows.getString(3))) : 0L;
          String title = hasGold && hasTitle ? rows.getString(4) : "";
          return Optional.of(new QuestRewardRecord(rows.getString(1), rows.getInt(2), gold, title));
        }
      }
    }
    return Optional.empty();
  }

  private static OptionalLong queryStockExpCurve(Connection connection, int level)
      throws SQLException {
    if (!tableExists(connection, "character_exp_curve")) {
      return OptionalLong.empty();
    }
    if (hasColumn(connection, "character_exp_curve", "required_exp")) {
      return querySingleLong(
          connection,
          "SELECT required_exp FROM character_exp_curve WHERE level = ? LIMIT 1",
          level);
    }
    if (hasColumn(connection, "character_exp_curve", "exp_required")) {
      return querySingleLong(
          connection,
          "SELECT exp_required FROM character_exp_curve WHERE level = ? LIMIT 1",
          level);
    }
    return OptionalLong.empty();
  }

  private static OptionalLong queryStockExpInfo(Connection connection, int level)
      throws SQLException {
    if (!tableExists(connection, "ExpInfo")) {
      return OptionalLong.empty();
    }
    String selectSql =
        "SELECT ExpRange FROM ExpInfo WHERE CAST(Level AS INTEGER) = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setInt(1, level);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          long parsed = parseExpRangeLower(rows.getString(1));
          if (parsed > 0L) {
            return OptionalLong.of(parsed);
          }
        }
      }
    }
    return OptionalLong.empty();
  }

  private static long parseExpRangeLower(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    String cleaned = raw.trim();
    if (cleaned.startsWith("(") && cleaned.endsWith(")")) {
      cleaned = cleaned.substring(1, cleaned.length() - 1);
    }
    int comma = cleaned.indexOf(',');
    String first = comma >= 0 ? cleaned.substring(0, comma) : cleaned;
    return Math.max(0L, parseLongSafe(first));
  }

  private static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    String sql =
        switch (tableName) {
          case "character_exp_curve" -> "PRAGMA table_info(character_exp_curve)";
          case "Quest" -> "PRAGMA table_info(Quest)";
          default -> throw new IllegalArgumentException("Unsupported PRAGMA table: " + tableName);
        };
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static Optional<ClassGrowthRecord> queryContentClass(
      Connection connection, int classType) throws SQLException {
    String selectSql =
        "SELECT class_id, class_type, class_name FROM p12_content_class_growth "
            + "WHERE class_type = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setInt(1, classType);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return Optional.of(
              new ClassGrowthRecord(rows.getString(1), rows.getInt(2), rows.getString(3)));
        }
      }
    }
    return Optional.empty();
  }

  private static Optional<ClassGrowthRecord> queryStockClass(Connection connection, int classType)
      throws SQLException {
    String selectSql =
        "SELECT Id, CAST(ClassType AS INTEGER), COALESCE(ClassName, Id) "
            + "FROM ClassInfo WHERE CAST(ClassType AS INTEGER) = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setInt(1, classType);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return Optional.of(
              new ClassGrowthRecord(rows.getString(1), rows.getInt(2), rows.getString(3)));
        }
      }
    }
    return Optional.empty();
  }

  private static OptionalLong querySingleLong(Connection connection, String sql, int key)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, key);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return OptionalLong.of(rows.getLong(1));
        }
      }
    }
    return OptionalLong.empty();
  }

  private static int countBestTable(Connection connection, String primary, String fallback)
      throws SQLException {
    if (tableExists(connection, primary)) {
      int primaryCount = countTable(connection, primary);
      if (primaryCount > 0) {
        return primaryCount;
      }
    }
    if (tableExists(connection, fallback)) {
      return countTable(connection, fallback);
    }
    return 0;
  }

  private static int countTable(Connection connection, String tableName) throws SQLException {
    String sql =
        switch (tableName) {
          case "p12_content_drop_table" -> "SELECT COUNT(*) FROM p12_content_drop_table";
          case "DropItemInfo" -> "SELECT COUNT(*) FROM DropItemInfo";
          case "p12_content_item_price" -> "SELECT COUNT(*) FROM p12_content_item_price";
          case "ItemInfo" -> "SELECT COUNT(*) FROM ItemInfo";
          case "p12_content_class_growth" -> "SELECT COUNT(*) FROM p12_content_class_growth";
          case "ClassInfo" -> "SELECT COUNT(*) FROM ClassInfo";
          case "p12_content_exp_curve" -> "SELECT COUNT(*) FROM p12_content_exp_curve";
          case "ExpInfo" -> "SELECT COUNT(*) FROM ExpInfo";
          case "p12_content_shop_item" -> "SELECT COUNT(*) FROM p12_content_shop_item";
          case "SellItem" -> "SELECT COUNT(*) FROM SellItem";
          case "p12_content_quest_reward" -> "SELECT COUNT(*) FROM p12_content_quest_reward";
          case "Quest" -> "SELECT COUNT(*) FROM Quest";
          default -> throw new IllegalArgumentException("Unsupported table: " + tableName);
        };
    try (PreparedStatement statement = connection.prepareStatement(sql);
        ResultSet rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, tableName);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static long parseLongSafe(String text) {
    if (text == null || text.isBlank()) {
      return 0L;
    }
    try {
      return (long) Double.parseDouble(text.trim());
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  private static boolean parseCanSell(String text) {
    if (text == null || text.isBlank()) {
      return true;
    }
    String lower = text.trim().toLowerCase(Locale.ROOT);
    return !("false".equals(lower) || "no".equals(lower) || "0".equals(lower));
  }

  private static String loadResourceSql(String resourcePath) {
    try (InputStream stream = P12ContentCatalogDao.class.getResourceAsStream(resourcePath)) {
      if (stream == null) {
        throw new IllegalStateException("Missing SQL resource: " + resourcePath);
      }
      return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("Failed to read SQL resource: " + resourcePath, failure);
    }
  }
}
