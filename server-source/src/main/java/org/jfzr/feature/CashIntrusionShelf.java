// 【模块职责】入侵商店的货架与轮换。
// 【事务约定】复用调用方传入的 Connection，不另开事务或改变价格、资格与奖励规则。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

final class CashIntrusionShelf {
  private CashIntrusionShelf() {}

  private static final int INTRUSION_SHELF_SLOTS = 6;

  static void replaceIntrusionShelfInTx(
      Connection connection,
      int characterId,
      int renewalRound,
      List<CashCatalogQueries.IntrusionCandidate> candidates,
      long now)
      throws SQLException {
    List<String> previousProductIds = readIntrusionShelfProductIds(connection, characterId);
    List<CashCatalogQueries.IntrusionCandidate> selected =
        selectDistinctIntrusionShelf(candidates, previousProductIds, characterId, renewalRound, now);
    try (PreparedStatement del =
        connection.prepareStatement("DELETE FROM p12_intrusion_shop_shelf WHERE character_id = ?")) {
      del.setInt(1, characterId);
      del.executeUpdate();
    }
    String insert =
        "INSERT INTO p12_intrusion_shop_shelf(character_id, renewal_round, slot_index,"
            + " oid_product, product_id, price_point, updated_at) VALUES(?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ins = connection.prepareStatement(insert)) {
      for (int slot = 0; slot < selected.size(); slot++) {
        CashCatalogQueries.IntrusionCandidate item = selected.get(slot);
        ins.setInt(1, characterId);
        ins.setInt(2, renewalRound);
        ins.setInt(3, slot);
        ins.setLong(4, item.oidProduct());
        ins.setString(5, item.productId());
        ins.setInt(6, item.pricePoint());
        ins.setLong(7, now);
        ins.addBatch();
      }
      ins.executeBatch();
    }
  }

  private static List<String> readIntrusionShelfProductIds(Connection connection, int characterId)
      throws SQLException {
    var ids = new ArrayList<String>();
    String sql =
        "SELECT product_id FROM p12_intrusion_shop_shelf WHERE character_id = ? ORDER BY slot_index";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getString(1));
        }
      }
    }
    return ids;
  }

  private static List<CashCatalogQueries.IntrusionCandidate> selectDistinctIntrusionShelf(
      List<CashCatalogQueries.IntrusionCandidate> candidates,
      List<String> previousProductIds,
      int characterId,
      int renewalRound,
      long now) {
    int slotCount = Math.min(INTRUSION_SHELF_SLOTS, candidates.size());
    var pool = new ArrayList<>(candidates);
    long seed = now ^ ((long) characterId << 32) ^ (renewalRound * 0x9E3779B97F4A7C15L);
    Collections.shuffle(pool, new Random(seed));
    var selected = new ArrayList<>(pool.subList(0, slotCount));
    if (previousProductIds.isEmpty()) {
      return selected;
    }
    if (pool.size() > slotCount && sameProductSet(selected, previousProductIds)) {
      Collections.rotate(pool, slotCount);
      return new ArrayList<>(pool.subList(0, slotCount));
    }
    if (slotCount > 1 && sameProductOrder(selected, previousProductIds)) {
      Collections.rotate(selected, 1);
    }
    return selected;
  }

  private static boolean sameProductSet(
      List<CashCatalogQueries.IntrusionCandidate> selected, List<String> previousProductIds) {
    if (selected.size() != previousProductIds.size()) {
      return false;
    }
    var currentSet = new HashSet<String>(selected.size());
    for (CashCatalogQueries.IntrusionCandidate item : selected) {
      currentSet.add(item.productId());
    }
    return currentSet.equals(new HashSet<>(previousProductIds));
  }

  private static boolean sameProductOrder(
      List<CashCatalogQueries.IntrusionCandidate> selected, List<String> previousProductIds) {
    if (selected.size() != previousProductIds.size()) {
      return false;
    }
    for (int i = 0; i < selected.size(); i++) {
      if (!selected.get(i).productId().equals(previousProductIds.get(i))) {
        return false;
      }
    }
    return true;
  }
}
