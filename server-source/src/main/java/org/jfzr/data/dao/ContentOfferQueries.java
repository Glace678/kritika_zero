// 【模块职责】在同一连接合并内容表与原表的商店买卖价，读取具体道具及任务奖励。
// 【上游入口与下游输出】P12ContentCatalogDao 保留优先级与公共入口；本模块返回只读记录。
// 【线程模型与不变量】传入同一查询连接，不写价格、不缓存当前玩家状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】对比两个来源的同类行、无记录和旧表缺列情形；不改变原定价。

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.List;
import java.util.Optional;
import org.jfzr.data.dao.P12ContentCatalogDao.ShopOfferPrice;
import org.jfzr.data.dao.P12ContentCatalogDao.ItemPriceRecord;
import org.jfzr.data.dao.P12ContentCatalogDao.QuestRewardRecord;
import static org.jfzr.data.dao.P12ContentCatalogDao.hasColumn;
import static org.jfzr.data.dao.P12ContentCatalogDao.tableExists;
import static org.jfzr.data.dao.P12ContentCatalogDao.parseLongSafe;
import static org.jfzr.data.dao.P12ContentCatalogDao.parseCanSell;

final class ContentOfferQueries {
  private ContentOfferQueries() {}

  static List<ShopOfferPrice> runtimeOffers(Connection connection) throws SQLException {
    Map<String, Long> maxSellByItem = loadMaxSellPrices(connection);
    if (maxSellByItem.isEmpty()) {
      return List.of();
    }
    List<ShopOfferPrice> merged = new ArrayList<>();
    appendContentShopOffers(connection, maxSellByItem, merged);
    appendStockShopOffers(connection, maxSellByItem, merged);
    return List.copyOf(merged);
  }

  static OptionalLong minUnitBuyGold(Connection connection, String itemId) throws SQLException {
    OptionalLong stock = queryMinStockUnitBuyGold(connection, itemId);
    OptionalLong content = queryMinContentUnitBuyGold(connection, itemId);
    if (stock.isEmpty()) {
      return content;
    }
    if (content.isEmpty()) {
      return stock;
    }
    return OptionalLong.of(Math.min(stock.getAsLong(), content.getAsLong()));
  }

  static String shopFingerprint(Connection connection) throws SQLException {
    StringBuilder fp = new StringBuilder(96);
    appendContentShopFingerprint(connection, fp);
    appendContentPriceFingerprint(connection, fp);
    appendStockShopFingerprint(connection, fp);
    appendStockItemFingerprint(connection, fp);
    return fp.toString();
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
    Set<String> itemColumns = stockColumns(connection, "ItemInfo");
    if (itemColumns.contains("id") && itemColumns.contains("sellprice")) {
      boolean hasCanSell = itemColumns.contains("canselltotheshop");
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
    Set<String> columns = stockColumns(connection, "SellItem");
    if (!columns.contains("outputitemid") || !columns.contains("price_gold")) {
      return;
    }
    String idExpr =
        columns.contains("id")
            ? "COALESCE(Id, CAST(row_id AS TEXT))"
            : "CAST(row_id AS TEXT)";
    String stackExpr =
        columns.contains("outputitemstackcount")
            ? "COALESCE(NULLIF(CAST(OutputItemStackCount AS INTEGER), 0), 1)"
            : "1";
    String kindFilter =
        columns.contains("rowkind")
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
    Set<String> columns = stockColumns(connection, "SellItem");
    if (!columns.contains("outputitemid") || !columns.contains("price_gold")) {
      return OptionalLong.empty();
    }
    String stackExpr =
        columns.contains("outputitemstackcount")
            ? "CASE WHEN CAST(OutputItemStackCount AS INTEGER) > 0 "
                + "THEN CAST(OutputItemStackCount AS INTEGER) ELSE 1 END"
            : "1";
    String kindFilter =
        columns.contains("rowkind")
            ? " AND (RowKind IS NULL OR RowKind = 'GOODS')"
            : "";
    String sql =
        "SELECT MIN(CAST(Price_Gold AS INTEGER) / "
            + stackExpr
            + ") FROM SellItem WHERE OutputItemId = ? AND CAST(Price_Gold AS INTEGER) > 0"
            + kindFilter;
    return minPrice(connection, itemId, sql);
  }

  private static OptionalLong queryMinContentUnitBuyGold(Connection connection, String itemId)
      throws SQLException {
    if (!tableExists(connection, "p12_content_shop_item")) {
      return OptionalLong.empty();
    }
    String sql =
        "SELECT MIN(price / CASE WHEN stack_count > 0 THEN stack_count ELSE 1 END) "
            + "FROM p12_content_shop_item WHERE output_item_id = ? AND price > 0";
    return minPrice(connection, itemId, sql);
  }

  private static OptionalLong minPrice(Connection connection, String itemId, String sql)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return OptionalLong.empty();
        }
        long price = rows.getLong(1);
        return rows.wasNull() ? OptionalLong.empty() : OptionalLong.of(price);
      }
    }
  }

  // Only existing tables qualify; views are not automatically treated as a stock catalog.
  private static Set<String> stockColumns(Connection connection, String table) throws SQLException {
    if (!tableExists(connection, table)) {
      return Set.of();
    }
    String sql = switch (table) {
      case "SellItem" -> "PRAGMA table_info(SellItem)";
      case "ItemInfo" -> "PRAGMA table_info(ItemInfo)";
      default -> throw new IllegalArgumentException("Unknown stock catalog: " + table);
    };
    Set<String> columns = new HashSet<>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        columns.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return columns;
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

  static Optional<ItemPriceRecord> queryContentItem(Connection connection, String itemId)
      throws SQLException {
    String selectSql =
        "SELECT item_id, grade, item_level, sell_price, buy_price, can_sell "
            + "FROM p12_content_item_price WHERE item_id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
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

  static Optional<ItemPriceRecord> queryStockItem(Connection connection, String itemId)
      throws SQLException {
    String selectSql =
        "SELECT Id, COALESCE(Grade, ''), COALESCE(CAST(ItemLevel AS INTEGER), 1), "
            + "SellPrice, CanSellTotheShop FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        long sellPrice = Math.max(0L, parseLongSafe(rows.getString(4)));
        boolean canSell = parseCanSell(rows.getString(5));
        return Optional.of(
            new ItemPriceRecord(
                rows.getString(1), rows.getString(2), rows.getInt(3), sellPrice, 0L, canSell));
      }
    }
  }

  static Optional<QuestRewardRecord> queryContentQuest(
      Connection connection, String questId) throws SQLException {
    String selectSql =
        "SELECT quest_id, quest_level, reward_gold, reward_title "
            + "FROM p12_content_quest_reward WHERE quest_id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, questId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        return Optional.of(
            new QuestRewardRecord(
                rows.getString(1), rows.getInt(2), rows.getLong(3), rows.getString(4)));
      }
    }
  }

  static Optional<QuestRewardRecord> queryStockQuest(Connection connection, String questId)
      throws SQLException {
    boolean hasGold = hasColumn(connection, "Quest", "CompleteReward_Gold");
    boolean hasTitle = hasColumn(connection, "Quest", "CompleteReward_Title");
    String gold = hasGold ? "COALESCE(CompleteReward_Gold, '0')" : "'0'";
    String title = hasTitle ? "COALESCE(CompleteReward_Title, '')" : "''";
    String selectSql = "SELECT Id, COALESCE(CAST(Level AS INTEGER), 1), " + gold + ", " + title
        + " FROM Quest WHERE Id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, questId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        long rewardGold = Math.max(0L, parseLongSafe(rows.getString(3)));
        return Optional.of(
            new QuestRewardRecord(rows.getString(1), rows.getInt(2), rewardGold, rows.getString(4)));
      }
    }
  }
}
