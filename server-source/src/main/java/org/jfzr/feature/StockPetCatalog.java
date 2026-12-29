/* 【模块职责】按权威商店目录解析宠物领养商品、价格、品质与物品行号。
 * 【上游入口与下游输出】供 StockInventoryTransactions 在写事务内校验 0xAFE6 客户端 itemHash，未登记即拒绝。
 * 【线程模型与不变量】复用外层事务连接只读查询，禁止按任意 itemHash 合成未登记物品或绕过正价校验。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改目录匹配规则后运行 ZenithLedgerRegression 与 P12DeepeningRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.protocol.ItemHash;

final class StockPetCatalog {
  private StockPetCatalog() {}

  record PetOffer(String itemId, long itemRowId, long price, String grade) {}

  static StockActionResult adoptPetInTx(
      Connection connection, int characterId, int itemHash, long nowMillis) throws SQLException {
    PetOffer offer = resolvePetOfferInTx(connection, itemHash);
    long[] after = StockLedgerRows.adjustCharacterWallet(connection, characterId, -offer.price(), 0L);
    StockInventoryTransactions.GrantedItem granted =
        StockInventoryTransactions.grantInventoryItemWithSlotInTx(
            connection, characterId, offer.itemId(), offer.itemRowId(), offer.grade(), 1);
    int adopted =
        StockLedgerRows.incrementProgressionInTx(
            connection, characterId, "pets_adopted", "ADOPTED", 1, nowMillis);
    if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(connection)) {
      var journal =
          new UnifiedGameLedgerRepository(
              connection, P12InventoryTransformService.OP_SHOP_ADOPT_PET, null);
      StockIdentity.assertWallet(connection, characterId, after[0], after[1]);
      StockIdentity.assertStack(connection, characterId, granted.uid(), offer.itemId(), 1);
      journal.consume(characterId, "shop", "GOLD", 0, offer.price(), after[0]);
      journal.grant(
          characterId,
          "shop",
          UnifiedGameLedgerRepository.item(offer.itemId()),
          granted.uid(),
          1,
          1);
    }
    return new StockActionResult(
        Outcome.COMMITTED,
        granted.uid(),
        adopted,
        List.of(new InventorySlotSync(granted.tab(), granted.slot(), 1)));
  }

  static PetOffer resolvePetOfferInTx(Connection connection, int itemHash) throws SQLException {
    PetOffer fromContent = findInContentShop(connection, itemHash);
    if (fromContent != null) {
      return fromContent;
    }
    PetOffer fromStock = findInStockShop(connection, itemHash);
    if (fromStock != null) {
      return fromStock;
    }
    throw new BusinessRejectionException("Unregistered pet catalog itemHash: " + itemHash);
  }

  private static PetOffer findInContentShop(Connection connection, int itemHash)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_content_shop_item")) {
      return null;
    }
    String sql =
        "SELECT shop_entry_id, output_item_id, price FROM p12_content_shop_item "
            + "WHERE UPPER(category) = 'PET' AND price > 0";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        String entryId = rows.getString(1);
        String itemId = rows.getString(2);
        long price = rows.getLong(3);
        if (matchesPetHash(entryId, itemId, itemHash) && price > 0L) {
          String grade = resolveItemGrade(connection, itemId);
          long rowId = resolveItemRowId(connection, itemId, itemHash);
          return new PetOffer(itemId, rowId, price, grade);
        }
      }
    }
    return null;
  }

  private static PetOffer findInStockShop(Connection connection, int itemHash) throws SQLException {
    if (!TradeModels.tableExists(connection, "SellItem")
        || !TradeModels.tableExists(connection, "ItemInfo")) {
      return null;
    }
    String sql =
        "SELECT i.row_id, i.Id, CAST(si.Price_Gold AS INTEGER), COALESCE(i.Grade, '') "
            + "FROM SellItem si JOIN ItemInfo i ON i.Id = si.OutputItemId "
            + "WHERE CAST(si.Price_Gold AS INTEGER) > 0 AND i.InventoryTab = 'PET_TAB'";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        long rowId = rows.getLong(1);
        String itemId = rows.getString(2);
        long price = rows.getLong(3);
        if (itemId != null && !itemId.isBlank() && price > 0L
            && (ItemHash.of(itemId) == itemHash || rowId == itemHash)) {
          String rawGrade = rows.getString(4);
          String grade = rawGrade != null && !rawGrade.isBlank() ? rawGrade : "RARE";
          return new PetOffer(itemId, rowId, price, grade);
        }
      }
    }
    return null;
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
