// 从本次会话实际可见的 NPC 解析正规商店；离线兼容逻辑不能扩展线上名单。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Predicate;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

final class StockShopAccess {
  private StockShopAccess() {}

  private static int catalogTables(Connection connection) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('FixedNpcInfo','ShopInfo')";
    try (var statement = connection.prepareStatement(sql); var row = statement.executeQuery()) {
      row.next();
      return row.getInt(1);
    }
  }

  static List<Integer> allowed(
      Connection connection,
      String visibleNpcId,
      Predicate<String> visibleNpcPredicate,
      boolean online)
      throws SQLException {
    int tables = catalogTables(connection);
    if (tables == 0) {
      return null;
    }
    if (visibleNpcId != null) {
      if (tables != 2) {
        throw new BusinessRejectionException("Missing canonical shop catalog tables");
      }
      int shopRowId = canonicalShop(connection, visibleNpcId);
      return List.of(shopRowId);
    }
    if (!online) {
      return null;
    }
    if (tables != 2 || visibleNpcPredicate == null) {
      throw new BusinessRejectionException("Missing visible canonical shop NPC");
    }
    var shopRowIds = new LinkedHashSet<Integer>();
    String sql =
        "SELECT f.Id, f.Shop_row_id FROM FixedNpcInfo f "
            + "JOIN ShopInfo i ON i.row_id = f.Shop_row_id "
            + "WHERE f.Shop_table = 'ShopInfo' AND i.IsCanonical = 1 "
            + "ORDER BY f.row_id";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        String npcId = rows.getString(1);
        if (npcId != null && visibleNpcPredicate.test(npcId)) {
          shopRowIds.add(rows.getInt(2));
        }
      }
    }
    if (shopRowIds.isEmpty()) {
      throw new BusinessRejectionException("No visible canonical shop NPC for online session");
    }
    return List.copyOf(shopRowIds);
  }

  private static int canonicalShop(Connection connection, String npcId)
      throws SQLException {
    String sql =
        "SELECT f.Shop_row_id FROM FixedNpcInfo f "
            + "JOIN ShopInfo i ON i.row_id = f.Shop_row_id "
            + "WHERE f.Id = ? AND f.Shop_table = 'ShopInfo' AND i.IsCanonical = 1 "
            + "ORDER BY f.row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, npcId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("NPC does not host a canonical shop: " + npcId);
        }
        return rows.getInt(1);
      }
    }
  }

  static void verifySeller(
      Connection connection, String visibleNpcId) throws SQLException {
    if (visibleNpcId == null) {
      return;
    }
    int tables = catalogTables(connection);
    if (tables == 0) {
      return;
    }
    if (tables != 2) {
      throw new BusinessRejectionException("Missing canonical shop catalog tables");
    }
    canonicalShop(connection, visibleNpcId);
  }
}
