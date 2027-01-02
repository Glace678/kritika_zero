// 商店的 Crests 是实体物品价格。先读源货单及物品栏映射，再由现有背包扣减路径逐栈结算。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

final class PetShopCrests {
  record Cost(String item, int tab, int count) {}

  private PetShopCrests() {}

  static long gold(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      long value = Long.parseLong(raw.trim());
      if (value >= 0) {
        return value;
      }
    } catch (NumberFormatException ex) {
      throw new BusinessRejectionException("Invalid gold amount in the pet shop source");
    }
    throw new BusinessRejectionException("Negative gold amount in the pet shop source");
  }

  private static final List<String> OTHER_CURRENCIES = List.of(
      "Price_FriendPoint", "Price_GuildCoin", "Price_ImprintingCoin", "Price_WarPoint",
      "Price_MemberSiegeCoin", "Price_DestinyPoint", "Price_MentorPoint", "Price_MenteePoint", "Price_Mileage");
  static final String OTHER_CURRENCY_COLUMNS = String.join(", ", OTHER_CURRENCIES);

  static boolean supportsOffer(ResultSet row) throws SQLException {
    if (!zeroOrAbsent(row.getString("RequiredKirenosLevel"))) {
      return false;
    }
    for (String name : OTHER_CURRENCIES) {
      if (!zeroOrAbsent(row.getString(name))) {
        return false;
      }
    }
    return true;
  }

  private static boolean zeroOrAbsent(String text) {
    if (text == null || text.isBlank()) {
      return true;
    }
    try {
      return Long.parseLong(text.trim()) == 0;
    } catch (NumberFormatException unsupported) {
      return false;
    }
  }

  static List<Cost> read(Connection connection, long goodsRow) throws SQLException {
    if (!TradeModels.tableExists(connection, "CrestInfo_")) {
      return List.of();
    }
    String sql = """
        SELECT Id, Count FROM CrestInfo_
         WHERE _parent_table='SellItem' AND _parent_row_id=?
         ORDER BY CAST(_ordinal AS INTEGER), row_id
        """;
    var costs = new ArrayList<Cost>();
    try (var stmt = connection.prepareStatement(sql)) {
      // The original registry stores _parent_row_id as text; bind its canonical decimal ID.
      stmt.setString(1, Long.toString(goodsRow));
      try (var rows = stmt.executeQuery()) {
        while (rows.next()) {
          String item = rows.getString(1);
          int count;
          try {
            count = Integer.parseInt(rows.getString(2));
          } catch (NumberFormatException ex) {
            throw new BusinessRejectionException("Invalid crest quantity in the pet shop source");
          }
          if (item == null || item.isBlank() || count < 1) {
            throw new BusinessRejectionException("Pet shop crest needs a named item and positive quantity");
          }
          costs.add(new Cost(item, roleTab(connection, item), count));
        }
      }
    }
    return List.copyOf(costs);
  }

  private static int roleTab(Connection connection, String item) throws SQLException {
    String sql = """
        SELECT DISTINCT i.InventoryTab, m.tab_value, m.scope
          FROM ItemInfo i LEFT JOIN inventory_tab_map m ON m.code=i.InventoryTab
         WHERE i.Id=?
        """;
    try (var stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, item);
      try (var rows = stmt.executeQuery()) {
        if (!rows.next() || !"ROLE".equals(rows.getString(3))) {
          throw new BusinessRejectionException("Pet shop crest has no role inventory tab: " + item);
        }
        int tab = rows.getInt(2);
        if (rows.wasNull() || rows.next()) {
          throw new BusinessRejectionException("Pet shop crest has an ambiguous tab: " + item);
        }
        return tab;
      }
    }
  }
}
