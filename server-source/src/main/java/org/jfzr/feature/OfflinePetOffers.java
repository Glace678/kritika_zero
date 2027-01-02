// Only the historical offline shop can quote the p12 content table. Network purchases always use the visible canonical merchant.
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.ItemHash;
import org.jfzr.feature.StockPetCatalog.PetOffer;

final class OfflinePetOffers {
  private OfflinePetOffers() {}

  static PetOffer find(Connection connection, int hash) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_content_shop_item")) {
      return null;
    }
    String sql = """
        SELECT shop_entry_id, output_item_id, price FROM p12_content_shop_item
         WHERE UPPER(category)='PET' AND price>0 ORDER BY shop_entry_id
        """;
    try (var stmt = connection.prepareStatement(sql); var rows = stmt.executeQuery()) {
      while (rows.next()) {
        String item = rows.getString(2);
        long price = rows.getLong(3);
        if (!matchesPetHash(rows.getString(1), item, hash) || price <= 0) {
          continue;
        }
        int tab = resolveContentPetTab(connection, item);
        String grade = resolveItemGrade(connection, item);
        long row = resolveItemRowId(connection, item, hash);
        return new PetOffer(item, row, price, grade, tab, resolveMaxPossessionLimit(connection, item), List.of());
      }
    }
    return null;
  }

  private static int resolveContentPetTab(Connection connection, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "inventory_tab_map")) {
      return 0;
    }
    if (TradeModels.tableExists(connection, "ItemInfo") && hasItemInfoRow(connection, itemId)) {
      String sql =
          "SELECT m.tab_value FROM ItemInfo i "
              + "JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING' "
              + "WHERE i.Id = ?"
              + " ORDER BY i.row_id LIMIT 1";
      try (PreparedStatement query = connection.prepareStatement(sql)) {
        query.setString(1, itemId);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            return rows.getInt(1);
          }
          throw new BusinessRejectionException("Unmapped inventory tab for pet item: " + itemId);
        }
      }
    }
    String petTabSql =
        "SELECT tab_value FROM inventory_tab_map "
            + "WHERE code = 'PET_TAB' AND code <> 'PENDING' LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(petTabSql);
        ResultSet rows = query.executeQuery()) {
      if (rows.next()) {
        return rows.getInt(1);
      }
      return 0;
    }
  }

  private static boolean hasItemInfoRow(Connection connection, String itemId) throws SQLException {
    String sql = "SELECT 1 FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int resolveMaxPossessionLimit(Connection connection, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "MaxPossessionLimit")) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(CAST(MaxPossessionLimit AS INTEGER), 0) "
            + "FROM ItemInfo WHERE Id = ? ORDER BY row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? Math.max(0, rows.getInt(1)) : 0;
      }
    }
  }

  private static boolean matchesPetHash(String entryId, String itemId, int itemHash) {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (ItemHash.of(itemId) == itemHash || itemId.equals("P12_Pet_" + itemHash)) {
      return true;
    }
    if (entryId == null || entryId.isBlank()) {
      return false;
    }
    return entryId.equals(Integer.toString(itemHash)) || entryId.equals("pet:" + itemHash);
  }

  private static String resolveItemGrade(Connection connection, String itemId) throws SQLException {
    if (TradeModels.tableExists(connection, "p12_content_item_price")) {
      String sql = "SELECT grade FROM p12_content_item_price WHERE item_id = ? LIMIT 1";
      String grade = querySingleText(connection, sql, itemId);
      if (grade != null && !grade.isBlank()) {
        return grade;
      }
    }
    if (TradeModels.tableExists(connection, "ItemInfo")) {
      String sql = "SELECT Grade FROM ItemInfo WHERE Id = ? LIMIT 1";
      String grade = querySingleText(connection, sql, itemId);
      if (grade != null && !grade.isBlank()) {
        return grade;
      }
    }
    return "RARE";
  }

  private static long resolveItemRowId(Connection connection, String itemId, int fallbackHash)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")) {
      return fallbackHash;
    }
    String sql = "SELECT row_id FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : fallbackHash;
      }
    }
  }

  private static String querySingleText(Connection connection, String sql, String param)
      throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, param);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }
}
