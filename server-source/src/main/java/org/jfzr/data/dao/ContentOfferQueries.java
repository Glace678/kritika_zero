// 【模块职责】查询自有内容表或静态原表的商店报价、物价和任务奖励。
// 【上游入口与下游输出】P12ContentCatalogDao 保留优先级与公共入口；本模块返回只读记录。
// 【线程模型与不变量】传入同一查询连接，不写价格、不缓存当前玩家状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】对比两个来源的同类行、无记录和旧表缺列情形；不改变原定价。

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jfzr.data.dao.P12ContentCatalogDao.ShopOfferPrice;
import org.jfzr.data.dao.P12ContentCatalogDao.ItemPriceRecord;
import org.jfzr.data.dao.P12ContentCatalogDao.QuestRewardRecord;
import static org.jfzr.data.dao.P12ContentCatalogDao.hasColumn;
import static org.jfzr.data.dao.P12ContentCatalogDao.parseLongSafe;
import static org.jfzr.data.dao.P12ContentCatalogDao.parseCanSell;

final class ContentOfferQueries {
  private ContentOfferQueries() {}

  static List<ShopOfferPrice> queryContentShopOffers(Connection connection)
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

  static List<ShopOfferPrice> queryStockSellItemOffers(Connection connection)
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
    String selectSql =
        hasGold && hasTitle
            ? "SELECT Id, COALESCE(CAST(Level AS INTEGER), 1), "
                + "COALESCE(CompleteReward_Gold, '0'), COALESCE(CompleteReward_Title, '') "
                + "FROM Quest WHERE Id = ? LIMIT 1"
            : "SELECT Id, COALESCE(CAST(Level AS INTEGER), 1) FROM Quest WHERE Id = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
      statement.setString(1, questId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        long gold = hasGold && hasTitle ? Math.max(0L, parseLongSafe(rows.getString(3))) : 0L;
        String title = hasGold && hasTitle ? rows.getString(4) : "";
        return Optional.of(new QuestRewardRecord(rows.getString(1), rows.getInt(2), gold, title));
      }
    }
  }
}
