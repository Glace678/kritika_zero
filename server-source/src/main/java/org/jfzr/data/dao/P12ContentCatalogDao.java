/* 【模块职责】向 P12 供应静态道具价格、商店、经验、任务奖励和职业数据。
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
   * Loads and merges all real runtime NPC shop buy/sell pairs across {@code p12_content_shop_item},
   * {@code SellItem}, {@code p12_content_item_price}, and {@code ItemInfo}. Never short-circuits
   * stock tables when P12 content tables are non-empty, and never fabricates buy prices.
   */
  public List<ShopOfferPrice> loadRuntimeNpcShopOffers() {
    try (Connection connection = this.database.open()) {
      Map<String, Long> maxSellByItem = loadMaxSellPrices(connection);
      if (maxSellByItem.isEmpty()) {
        return List.of();
      }
      List<ShopOfferPrice> merged = new ArrayList<>();
      appendContentShopOffers(connection, maxSellByItem, merged);
      appendStockShopOffers(connection, maxSellByItem, merged);
      return List.copyOf(merged);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load runtime NPC shop offers", failure);
    }
  }

  /**
   * Returns the minimum effective unit gold buy price ({@code buyGold / stackCount}) for
   * {@code itemId} across both {@code SellItem} and {@code p12_content_shop_item}. Non-gold offers
   * ({@code Price_Gold <= 0}) are ignored.
   */
  public static OptionalLong findMinUnitBuyGoldInConnection(Connection connection, String itemId)
      throws SQLException {
    if (connection == null || itemId == null || itemId.isBlank()) {
      return OptionalLong.empty();
    }
    long minBuy = Long.MAX_VALUE;
    boolean found = false;
    OptionalLong stockMin = queryMinStockUnitBuyGold(connection, itemId);
    if (stockMin.isPresent()) {
      minBuy = Math.min(minBuy, stockMin.getAsLong());
      found = true;
    }
    OptionalLong contentMin = queryMinContentUnitBuyGold(connection, itemId);
    if (contentMin.isPresent()) {
      minBuy = Math.min(minBuy, contentMin.getAsLong());
      found = true;
    }
    return found ? OptionalLong.of(minBuy) : OptionalLong.empty();
  }

  /** Computes a lightweight version fingerprint across all runtime shop/item price tables. */
  public String computeShopCatalogFingerprint() {
    try (Connection connection = this.database.open()) {
      StringBuilder fp = new StringBuilder(96);
      appendContentShopFingerprint(connection, fp);
      appendContentPriceFingerprint(connection, fp);
      appendStockShopFingerprint(connection, fp);
      appendStockItemFingerprint(connection, fp);
      return fp.toString();
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to compute shop catalog fingerprint", failure);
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
      Optional<ItemPriceRecord> fromContent = ContentOfferQueries.queryContentItem(connection, itemId);
      if (fromContent.isPresent()) {
        return fromContent;
      }
    }
    if (tableExists(connection, "ItemInfo")) {
      return ContentOfferQueries.queryStockItem(connection, itemId);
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
        Optional<QuestRewardRecord> fromContent = ContentOfferQueries.queryContentQuest(connection, questId);
        if (fromContent.isPresent()) {
          return fromContent;
        }
      }
      if (tableExists(connection, "Quest")) {
        return ContentOfferQueries.queryStockQuest(connection, questId);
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

  private static Map<String, Long> loadMaxSellPrices(Connection connection) throws SQLException {
    Map<String, Long> maxSellByItem = new HashMap<>();
    if (tableExists(connection, "p12_content_item_price")) {
      String sql =
          "SELECT item_id, sell_price FROM p12_content_item_price "
              + "WHERE can_sell = 1 AND sell_price > 0";
      try (PreparedStatement stmt = connection.prepareStatement(sql);
          ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          String itemId = rows.getString(1);
          long sellPrice = rows.getLong(2);
          if (itemId != null && !itemId.isBlank() && sellPrice > 0L) {
            maxSellByItem.merge(itemId, sellPrice, Math::max);
          }
        }
      }
    }
    if (tableExists(connection, "ItemInfo")
        && hasColumn(connection, "ItemInfo", "Id")
        && hasColumn(connection, "ItemInfo", "SellPrice")) {
      boolean hasCanSell = hasColumn(connection, "ItemInfo", "CanSellTotheShop");
      String sql =
          hasCanSell
              ? "SELECT Id, SellPrice, CanSellTotheShop FROM ItemInfo WHERE Id IS NOT NULL"
              : "SELECT Id, SellPrice, 'true' FROM ItemInfo WHERE Id IS NOT NULL";
      try (PreparedStatement stmt = connection.prepareStatement(sql);
          ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          String itemId = rows.getString(1);
          long sellPrice = parseLongSafe(rows.getString(2));
          if (itemId != null && !itemId.isBlank() && sellPrice > 0L && parseCanSell(rows.getString(3))) {
            maxSellByItem.merge(itemId, sellPrice, Math::max);
          }
        }
      }
    }
    return maxSellByItem;
  }

  private static void appendContentShopOffers(
      Connection connection, Map<String, Long> maxSellByItem, List<ShopOfferPrice> out)
      throws SQLException {
    if (!tableExists(connection, "p12_content_shop_item")) {
      return;
    }
    String sql =
        "SELECT shop_entry_id, output_item_id, price, stack_count "
            + "FROM p12_content_shop_item WHERE price > 0";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        String itemId = rows.getString(2);
        Long maxSell = maxSellByItem.get(itemId);
        if (maxSell != null && maxSell > 0L) {
          out.add(
              new ShopOfferPrice(
                  rows.getString(1), itemId, rows.getLong(3), Math.max(1, rows.getInt(4)), maxSell, true));
        }
      }
    }
  }

  private static void appendStockShopOffers(
      Connection connection, Map<String, Long> maxSellByItem, List<ShopOfferPrice> out)
      throws SQLException {
    if (!tableExists(connection, "SellItem")
        || !hasColumn(connection, "SellItem", "OutputItemId")
        || !hasColumn(connection, "SellItem", "Price_Gold")) {
      return;
    }
    String idExpr =
        hasColumn(connection, "SellItem", "Id")
            ? "COALESCE(Id, CAST(row_id AS TEXT))"
            : "CAST(row_id AS TEXT)";
    String stackExpr =
        hasColumn(connection, "SellItem", "OutputItemStackCount")
            ? "COALESCE(NULLIF(CAST(OutputItemStackCount AS INTEGER), 0), 1)"
            : "1";
    String kindFilter =
        hasColumn(connection, "SellItem", "RowKind")
            ? " AND (RowKind IS NULL OR RowKind = 'GOODS')"
            : "";
    String sql =
        "SELECT "
            + idExpr
            + ", OutputItemId, CAST(Price_Gold AS INTEGER), "
            + stackExpr
            + " FROM SellItem WHERE CAST(Price_Gold AS INTEGER) > 0"
            + kindFilter;
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        String itemId = rows.getString(2);
        long buyGold = rows.getLong(3);
        Long maxSell = maxSellByItem.get(itemId);
        if (buyGold > 0L && maxSell != null && maxSell > 0L) {
          out.add(
              new ShopOfferPrice(
                  rows.getString(1), itemId, buyGold, Math.max(1, rows.getInt(4)), maxSell, true));
        }
      }
    }
  }

  private static OptionalLong queryMinStockUnitBuyGold(Connection connection, String itemId)
      throws SQLException {
    if (!tableExists(connection, "SellItem")
        || !hasColumn(connection, "SellItem", "OutputItemId")
        || !hasColumn(connection, "SellItem", "Price_Gold")) {
      return OptionalLong.empty();
    }
    String stackExpr =
        hasColumn(connection, "SellItem", "OutputItemStackCount")
            ? "CASE WHEN CAST(OutputItemStackCount AS INTEGER) > 0 "
                + "THEN CAST(OutputItemStackCount AS INTEGER) ELSE 1 END"
            : "1";
    String kindFilter =
        hasColumn(connection, "SellItem", "RowKind")
            ? " AND (RowKind IS NULL OR RowKind = 'GOODS')"
            : "";
    String sql =
        "SELECT MIN(CAST(Price_Gold AS INTEGER) / "
            + stackExpr
            + ") FROM SellItem WHERE OutputItemId = ? AND CAST(Price_Gold AS INTEGER) > 0"
            + kindFilter;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          long val = rows.getLong(1);
          if (!rows.wasNull()) {
            return OptionalLong.of(val);
          }
        }
      }
    }
    return OptionalLong.empty();
  }

  private static OptionalLong queryMinContentUnitBuyGold(Connection connection, String itemId)
      throws SQLException {
    if (!tableExists(connection, "p12_content_shop_item")) {
      return OptionalLong.empty();
    }
    String sql =
        "SELECT MIN(price / CASE WHEN stack_count > 0 THEN stack_count ELSE 1 END) "
            + "FROM p12_content_shop_item WHERE output_item_id = ? AND price > 0";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          long val = rows.getLong(1);
          if (!rows.wasNull()) {
            return OptionalLong.of(val);
          }
        }
      }
    }
    return OptionalLong.empty();
  }

  private static void appendContentShopFingerprint(Connection connection, StringBuilder fp)
      throws SQLException {
    if (!tableExists(connection, "p12_content_shop_item")) {
      fp.append("cs:0;");
      return;
    }
    appendTripleSummary(
        connection,
        "SELECT COUNT(*), COALESCE(SUM(price), 0), COALESCE(SUM(stack_count), 0) "
            + "FROM p12_content_shop_item",
        "cs:",
        fp);
  }

  private static void appendContentPriceFingerprint(Connection connection, StringBuilder fp)
      throws SQLException {
    if (!tableExists(connection, "p12_content_item_price")) {
      fp.append("cp:0;");
      return;
    }
    appendTripleSummary(
        connection,
        "SELECT COUNT(*), COALESCE(SUM(sell_price), 0), COALESCE(SUM(can_sell), 0) "
            + "FROM p12_content_item_price",
        "cp:",
        fp);
  }

  private static void appendStockShopFingerprint(Connection connection, StringBuilder fp)
      throws SQLException {
    if (!tableExists(connection, "SellItem") || !hasColumn(connection, "SellItem", "Price_Gold")) {
      fp.append("ss:0;");
      return;
    }
    String stackSum =
        hasColumn(connection, "SellItem", "OutputItemStackCount")
            ? "COALESCE(SUM(CAST(OutputItemStackCount AS INTEGER)), 0)"
            : "0";
    appendTripleSummary(
        connection,
        "SELECT COUNT(*), COALESCE(SUM(CAST(Price_Gold AS INTEGER)), 0), " + stackSum + " FROM SellItem",
        "ss:",
        fp);
  }

  private static void appendStockItemFingerprint(Connection connection, StringBuilder fp)
      throws SQLException {
    if (!tableExists(connection, "ItemInfo") || !hasColumn(connection, "ItemInfo", "SellPrice")) {
      fp.append("si:0;");
      return;
    }
    String sellableExpr =
        hasColumn(connection, "ItemInfo", "CanSellTotheShop")
            ? "COALESCE(SUM(CASE WHEN LOWER(COALESCE(CanSellTotheShop,'')) "
                + "IN ('false','no','0') THEN 0 ELSE 1 END), 0)"
            : "COUNT(*)";
    appendTripleSummary(
        connection,
        "SELECT COUNT(*), COALESCE(SUM(CAST(SellPrice AS INTEGER)), 0), "
            + sellableExpr
            + " FROM ItemInfo",
        "si:",
        fp);
  }

  private static void appendTripleSummary(
      Connection connection, String sql, String prefix, StringBuilder fp) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      fp.append(prefix);
      if (rows.next()) {
        fp.append(rows.getLong(1)).append(',').append(rows.getLong(2)).append(',').append(rows.getLong(3));
      }
      fp.append(';');
    }
  }

  static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    String sql =
        switch (tableName) {
          case "character_exp_curve" -> "PRAGMA table_info(character_exp_curve)";
          case "Quest" -> "PRAGMA table_info(Quest)";
          case "SellItem" -> "PRAGMA table_info(SellItem)";
          case "ItemInfo" -> "PRAGMA table_info(ItemInfo)";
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

  static long parseLongSafe(String text) {
    if (text == null || text.isBlank()) {
      return 0L;
    }
    try {
      return (long) Double.parseDouble(text.trim());
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }

  static boolean parseCanSell(String text) {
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
