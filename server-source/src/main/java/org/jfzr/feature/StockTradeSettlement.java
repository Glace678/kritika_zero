/* 【模块职责】在一次既有 SQLite 交易中处理双向钱包与完整库存移动。
 * 【上下游】P12StockSaveBridge 的现役业务和同包组件共同使用。
 * 【线程模型与不变量】保留全部 UID 守恒、所有权、装备状态、先腾槽和逐行提交检查；不在外层开启第二事务。
 * 【修改指南】配对运行 ZenithLedgerRegression、库存与经济回归并核对隔离账本。
 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.TradeJournal;
import org.jfzr.util.SlotKey;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge.Outcome;

final class StockTradeSettlement {
  private StockTradeSettlement() {}

  private record OwnedRow(long rowId, int tab, int slotIndex, long canonicalUid) {}

  static Outcome commit(
      P12WaveStateDao stateDao,
      P12SocialService.TradeEscrowState beforeCommit,
      P12SocialService.TradeEscrowState afterCommit,
      String itemsACsvAfter,
      String itemsBCsvAfter,
      Map<Long, Integer> quantities) {
    if (!P12StockSaveBridge.isEnabled() || stateDao == null) {
      return Outcome.NOT_APPLICABLE;
    }
    int partyA = beforeCommit.initiatorId();
    int partyB = beforeCommit.partnerId();
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!TradeModels.tableExists(connection, "game_character")) {
              return Outcome.NOT_APPLICABLE;
            }
            if (partyA <= 0
                || partyB <= 0
                || partyA == partyB
                || !StockLedgerRows.hasStockCharacter(connection, partyA)
                || !StockLedgerRows.hasStockCharacter(connection, partyB)
                || !TradeJournal.ids(afterCommit.itemsA()).equals(itemsACsvAfter)
                || !TradeJournal.ids(afterCommit.itemsB()).equals(itemsBCsvAfter)) {
              throw new BusinessRejectionException("Invalid trade identity or missing participant");
            }
            var journal = new TradeJournal(connection, beforeCommit, afterCommit, quantities);
            applyBilateralWalletSwap(connection, partyA, partyB, beforeCommit, journal);
            applyBilateralInventorySwap(connection, partyA, partyB, beforeCommit, quantities, journal);
            writeCommittedEscrowRow(connection, afterCommit, itemsACsvAfter, itemsBCsvAfter);
            return Outcome.COMMITTED;
          });
    } catch (BusinessRejectionException rejected) {
      return Outcome.REJECTED;
    }
  }

  private static void applyBilateralWalletSwap(
      Connection connection,
      int partyA,
      int partyB,
      P12SocialService.TradeEscrowState beforeCommit,
      TradeJournal journal)
      throws SQLException {
    long goldA = beforeCommit.gold();
    long goldB = beforeCommit.partnerGold();
    long diaA = beforeCommit.dia();
    long diaB = beforeCommit.partnerDia();
    if (goldA < 0L || goldB < 0L || diaA < 0L || diaB < 0L) {
      throw new BusinessRejectionException("Negative trade currency");
    }
    long netDiaToB = diaA - (diaA / 20L);
    long netDiaToA = diaB - (diaB / 20L);
    long deltaGoldA;
    long deltaGoldB;
    long deltaDiaA;
    long deltaDiaB;
    try {
      deltaGoldA = Math.subtractExact(goldB, goldA);
      deltaGoldB = Math.subtractExact(goldA, goldB);
      deltaDiaA = Math.subtractExact(netDiaToA, diaA);
      deltaDiaB = Math.subtractExact(netDiaToB, diaB);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Trade currency delta overflow");
    }
    long[] walletA = StockLedgerRows.readCharacterWallet(connection, partyA);
    long[] walletB = StockLedgerRows.readCharacterWallet(connection, partyB);
    if (walletA[0] < goldA || walletA[1] < diaA || walletB[0] < goldB || walletB[1] < diaB) {
      throw new BusinessRejectionException("Insufficient currency for bilateral trade");
    }
    long[] afterA =
        StockLedgerRows.adjustCharacterWallet(connection, partyA, deltaGoldA, deltaDiaA);
    long[] afterB =
        StockLedgerRows.adjustCharacterWallet(connection, partyB, deltaGoldB, deltaDiaB);
    journal.wallet(connection, walletA, walletB, afterA, afterB);
  }

  private static void applyBilateralInventorySwap(
      Connection connection,
      int partyA,
      int partyB,
      P12SocialService.TradeEscrowState beforeCommit,
      Map<Long, Integer> quantities,
      TradeJournal journal)
      throws SQLException {
    Set<Long> itemsA = beforeCommit.itemsA();
    Set<Long> itemsB = beforeCommit.itemsB();
    if (itemsA.isEmpty() && itemsB.isEmpty()) {
      verifyLockedSnapshotHash(connection, beforeCommit, quantities);
      return;
    }
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      throw new BusinessRejectionException("character_inventory missing for item trade");
    }
    boolean hasTab = StockLedgerRows.hasColumn(connection, "character_inventory", "tab");
    InventorySnapshot beforeA = inventorySnapshot(connection, partyA, itemsA, hasTab);
    InventorySnapshot beforeB = inventorySnapshot(connection, partyB, itemsB, hasTab);
    verifyLockedSnapshotHash(connection, beforeCommit, quantities);
    List<OwnedRow> outA = beforeA.offered();
    List<OwnedRow> outB = beforeB.offered();
    Map<Integer, Integer> slotsForA = planRecipientSlots(connection, partyB, outB, outA, hasTab);
    Map<Integer, Integer> slotsForB = planRecipientSlots(connection, partyA, outA, outB, hasTab);
    stageOutgoing(connection, partyA, outA);
    stageOutgoing(connection, partyB, outB);
    executePlannedMoves(connection, partyA, partyB, outA, slotsForA, journal);
    executePlannedMoves(connection, partyB, partyA, outB, slotsForB, journal);
    Set<Long> afterUidsA = loadCharacterInventoryUids(connection, partyA);
    Set<Long> afterUidsB = loadCharacterInventoryUids(connection, partyB);
    if (!P12EconomyService.verifyUidConservation(
        beforeA.uids(), beforeB.uids(), afterUidsA, afterUidsB)) {
      throw new BusinessRejectionException("Stock inventory UID conservation violated");
    }
  }

  private static void verifyLockedSnapshotHash(
      Connection connection,
      P12SocialService.TradeEscrowState beforeCommit,
      Map<Long, Integer> quantities)
      throws SQLException {
    String expectedHash = TradeEscrowBook.LOCKED_SNAPSHOT_HASH.get(beforeCommit.tradeId());
    if (expectedHash == null) {
      return;
    }
    String actualHash = TradeEscrowBook.computeSnapshotHash(connection, beforeCommit, quantities);
    if (!TradeEscrowBook.constantTimeEquals(expectedHash, actualHash)) {
      throw new BusinessRejectionException("Trade snapshot hash mismatch");
    }
  }

  private record InventorySnapshot(Set<Long> uids, List<OwnedRow> offered) {}

  private static InventorySnapshot inventorySnapshot(
      Connection connection, int owner, Set<Long> requested, boolean hasTab) throws SQLException {
    boolean hasItemInfo = TradeModels.tableExists(connection, "ItemInfo");
    boolean hasExpireTime = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    boolean hasIsBound = TradeModels.columnExists(connection, "character_inventory", "is_bound");
    boolean hasEnhanceLevel =
        TradeModels.columnExists(connection, "character_inventory", "enhance_level");
    String tab = hasTab ? "COALESCE(v.tab, 0)" : "0";
    String expireCol = hasExpireTime ? "v.expire_time" : "NULL";
    String itemCols = hasItemInfo ? "i.BindType, i.InventoryTab" : "NULL, NULL";
    String isBoundCol = hasIsBound ? "COALESCE(v.is_bound, 0)" : "0";
    String enhanceCol = hasEnhanceLevel ? "COALESCE(v.enhance_level, 0)" : "0";
    String joinItemInfo =
        hasItemInfo ? "LEFT JOIN ItemInfo i ON i.row_id = v.item_row_id AND i.Id = v.item_id " : "";
    String sql =
        "SELECT v.id, v.item_serial, COALESCE(v.item_serial_hi, 0), "
            + tab
            + ", v.slot_index, CASE WHEN v.equipped = 0 THEN 1 ELSE 0 END, "
            + expireCol
            + ", "
            + itemCols
            + ", "
            + isBoundCol
            + ", "
            + enhanceCol
            + " FROM character_inventory v "
            + joinItemInfo
            + "WHERE v.character_id = ?";
    Set<Long> uids = new HashSet<>();
    Map<Long, OwnedRow> eligible = new HashMap<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, owner);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          collectOfferedRow(rows, uids, requested, eligible, hasItemInfo, hasExpireTime);
        }
      }
    }
    List<OwnedRow> ordered = new ArrayList<>(requested.size());
    for (long uid : requested) {
      OwnedRow row = eligible.get(uid);
      if (row == null) {
        throw new BusinessRejectionException("Escrowed item UID not owned unequipped: " + uid);
      }
      ordered.add(row);
    }
    return new InventorySnapshot(uids, ordered);
  }

  private static void collectOfferedRow(
      ResultSet rows,
      Set<Long> uids,
      Set<Long> requested,
      Map<Long, OwnedRow> eligible,
      boolean hasItemInfo,
      boolean hasExpireTime)
      throws SQLException {
    long uid = readUniqueUid(rows, uids);
    if (!rows.getBoolean(6) || !requested.contains(uid)) {
      return;
    }
    if (hasExpireTime && isNonBlank(rows.getString(7))) {
      throw new BusinessRejectionException("Item is not tradable: " + uid);
    }
    String bindType = rows.getString(8);
    String inventoryTab = rows.getString(9);
    boolean instanceBound =
        TradeModels.isInstanceBoundForTrade(bindType, rows.getInt(10), rows.getInt(11));
    if ((hasItemInfo && !TradeModels.isTradable(bindType, inventoryTab, instanceBound))
        || instanceBound) {
      throw new BusinessRejectionException("Item is not tradable: " + uid);
    }
    eligible.put(uid, new OwnedRow(rows.getLong(1), rows.getInt(4), rows.getInt(5), uid));
  }

  private static boolean isNonBlank(String value) {
    return value != null && !value.isBlank();
  }

  private static long readUniqueUid(ResultSet rows, Set<Long> uids) throws SQLException {
    long serial = (rows.getLong(3) << 32) | (rows.getLong(2) & 0xffffffffL);
    long uid = serial == 0 ? rows.getLong(1) : serial;
    if (!uids.add(uid)) {
      throw new BusinessRejectionException("Duplicate stock item identity");
    }
    return uid;
  }

  private static Map<Integer, Integer> planRecipientSlots(
      Connection connection,
      int recipientId,
      List<OwnedRow> recipientOutgoing,
      List<OwnedRow> incoming,
      boolean hasTab)
      throws SQLException {
    Set<Long> vacatedIds = new HashSet<>(recipientOutgoing.size() * 2);
    for (OwnedRow out : recipientOutgoing) {
      vacatedIds.add(out.rowId());
    }
    Map<Integer, Set<Integer>> usedByTab = new HashMap<>();
    Map<Integer, Integer> capacityByTab = new HashMap<>();
    Map<Integer, Integer> assignments = new HashMap<>(incoming.size() * 2);
    boolean canResolveCapacity =
        !incoming.isEmpty() && hasTab && canResolveExpandedTabCapacity(connection);
    for (int index = 0; index < incoming.size(); index++) {
      int tabKey = hasTab ? incoming.get(index).tab() : 0;
      Set<Integer> used = usedByTab.get(tabKey);
      if (used == null) {
        used =
            StockInventoryTransactions.loadUsedSlots(
                connection, recipientId, tabKey, hasTab, vacatedIds);
        usedByTab.put(tabKey, used);
        int tabCapacity =
            canResolveCapacity
                ? StockInventoryTransactions.resolveTabCapacityInTx(connection, recipientId, tabKey)
                : InventoryDao.SLOT_COUNT;
        capacityByTab.put(tabKey, tabCapacity);
      }
      int freeSlot = StockInventoryTransactions.nextUnusedSlot(used, capacityByTab.get(tabKey));
      if (freeSlot < 0) {
        throw new BusinessRejectionException("Recipient inventory full: " + recipientId);
      }
      used.add(freeSlot);
      assignments.put(index, freeSlot);
    }
    return assignments;
  }

  private static boolean canResolveExpandedTabCapacity(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "inventory_tab_map")
        && TradeModels.columnExists(connection, "inventory_tab_map", "scope")
        && TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        && TradeModels.tableExists(connection, "character_inventory_expansion");
  }

  private static void stageOutgoing(Connection connection, int owner, List<OwnedRow> outgoing)
      throws SQLException {
    // Reserve private negative slots only inside this transaction, before either recipient is
    // filled.
    String sql =
        """
        UPDATE character_inventory SET slot_index=?,slot_key=?
        WHERE id=? AND character_id=? AND equipped=0 AND slot_index=?
        """;
    try (var statement = connection.prepareStatement(sql)) {
      int reserved = Integer.MIN_VALUE;
      for (var row : outgoing) {
        StockIdentity.verify(connection, row.canonicalUid(), 1);
        statement.setInt(1, reserved);
        statement.setInt(2, reserved++);
        statement.setLong(3, row.rowId());
        statement.setInt(4, owner);
        statement.setInt(5, row.slotIndex());
        if (row.slotIndex() < 0 || statement.executeUpdate() != 1) {
          throw new BusinessRejectionException("Invalid outgoing slot");
        }
      }
    }
  }

  private static void executePlannedMoves(
      Connection connection,
      int fromCharId,
      int toCharId,
      List<OwnedRow> rows,
      Map<Integer, Integer> targetSlots,
      TradeJournal journal)
      throws SQLException {
    String updateSql =
        "UPDATE character_inventory SET character_id = ?, slot_index = ?, slot_key = ? "
            + "WHERE id = ? AND character_id = ? AND equipped = 0";
    try (PreparedStatement statement = connection.prepareStatement(updateSql)) {
      for (int index = 0; index < rows.size(); index++) {
        OwnedRow row = rows.get(index);
        int targetSlot = targetSlots.get(index);
        statement.setInt(1, toCharId);
        statement.setInt(2, targetSlot);
        statement.setInt(3, SlotKey.of(targetSlot));
        statement.setLong(4, row.rowId());
        statement.setInt(5, fromCharId);
        if (statement.executeUpdate() != 1) {
          throw new BusinessRejectionException(
              "Concurrent inventory modification on row " + row.rowId());
        }
        journal.move(connection, fromCharId, toCharId, row.rowId(), row.canonicalUid());
      }
    }
  }

  private static Set<Long> loadCharacterInventoryUids(Connection connection, int characterId)
      throws SQLException {
    Set<Long> uids = new HashSet<>();
    String sql =
        "SELECT id, item_serial, COALESCE(item_serial_hi, 0) FROM character_inventory "
            + "WHERE character_id = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          readUniqueUid(rows, uids);
        }
      }
    }
    return uids;
  }

  private static void writeCommittedEscrowRow(
      Connection connection,
      P12SocialService.TradeEscrowState afterCommit,
      String itemsACsv,
      String itemsBCsv)
      throws SQLException {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_trade_escrow "
            + "(trade_id, initiator_id, partner_id, gold_a, gold_b, dia_a, dia_b,"
            + " items_a, items_b, state, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'COMMITTED', ?) "
            + "ON CONFLICT(trade_id) DO UPDATE SET "
            + "partner_id = excluded.partner_id, gold_a = excluded.gold_a, gold_b = excluded.gold_b, "
            + "dia_a = excluded.dia_a, dia_b = excluded.dia_b, "
            + "items_a = excluded.items_a, items_b = excluded.items_b, state = 'COMMITTED', "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
      statement.setString(1, afterCommit.tradeId());
      statement.setInt(2, afterCommit.initiatorId());
      statement.setInt(3, afterCommit.partnerId());
      statement.setLong(4, Math.max(0L, afterCommit.gold()));
      statement.setLong(5, Math.max(0L, afterCommit.partnerGold()));
      statement.setLong(6, Math.max(0L, afterCommit.dia()));
      statement.setLong(7, Math.max(0L, afterCommit.partnerDia()));
      statement.setString(8, itemsACsv);
      statement.setString(9, itemsBCsv);
      statement.setLong(10, nowMillis);
      statement.executeUpdate();
    }
  }
}
