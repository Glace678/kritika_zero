// 【模块职责】执行银行存入、取出、跨槽交换、移除和当前页整理的事务内部步骤。
// 【上游入口与下游输出】BankService 已校验坐标并开启事务；这里同时生成变更前后物品及状态快照。
// 【线程模型与不变量】只使用调用方持有的同一连接；全部属性、数量和客户端定义必须一起提交或回滚。
// 【安全修改指南】先验证个人与共享仓、整组属性及失败重试；不可在提交前发送网络包。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.BankItemSources.DepositSource;
import org.jfzr.economy.BankLedgerRows.BankItemStatusPreview;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.DepositResult;
import org.jfzr.economy.BankService.DepositSnapshot;
import org.jfzr.economy.BankService.MoveResult;
import org.jfzr.economy.BankService.MoveSnapshot;
import org.jfzr.economy.BankService.PageSnapshot;
import org.jfzr.economy.BankService.RemoveSnapshot;
import org.jfzr.economy.BankService.WithdrawResult;
import org.jfzr.economy.BankService.WithdrawSnapshot;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.BankItemSources.readDepositSource;
import static org.jfzr.economy.BankItemSources.readDestinationBag;
import static org.jfzr.economy.BankItemSources.requireBankableItem;
import static org.jfzr.economy.BankItemSources.requireBankablePity;
import static org.jfzr.economy.BankItemSources.requireSharedBankable;
import static org.jfzr.economy.BankItemTransfers.creditBag;
import static org.jfzr.economy.BankItemTransfers.debitBag;
import static org.jfzr.economy.BankItemTransfers.depositIntoSlot;
import static org.jfzr.economy.BankItemTransfers.moveToEmptySlot;
import static org.jfzr.economy.BankItemTransfers.requireAffected;
import static org.jfzr.economy.BankItemTransfers.requireMoveWithinPossessionLimit;
import static org.jfzr.economy.BankItemTransfers.requireWithdrawWithinPossessionLimit;
import static org.jfzr.economy.BankItemTransfers.swapBankSlots;
import static org.jfzr.economy.BankLedgerRows.compactSlot;
import static org.jfzr.economy.BankLedgerRows.ensureSchema;
import static org.jfzr.economy.BankLedgerRows.findSlot;
import static org.jfzr.economy.BankLedgerRows.itemIds;
import static org.jfzr.economy.BankLedgerRows.loadOrInit;
import static org.jfzr.economy.BankLedgerRows.ownerKey;
import static org.jfzr.economy.BankLedgerRows.readBankStatusMap;
import static org.jfzr.economy.BankLedgerRows.readItemStatus;
import static org.jfzr.economy.BankLedgerRows.readPage;
import static org.jfzr.economy.BankService.SLOTS_PER_PAGE;
import static org.jfzr.economy.BankService.pageCapacity;
import static org.jfzr.economy.BankService.requireUnlockedPage;

final class BankInventoryMoves {
  private BankInventoryMoves() {}

  static DepositSnapshot deposit(
      Connection connection, long characterId, int fromTab, int fromSlot, int count,
      int toCategory, int toPage, int toSlot) throws Exception {
    ensureSchema(connection);
    long owner = ownerKey(connection, characterId, toCategory);
    var st = loadOrInit(connection, owner, toCategory);
    if ((long) toPage * SLOTS_PER_PAGE + toSlot >= st.capacity()) {
      throw new IllegalArgumentException("Bank slot exceeds capacity");
    }

    DepositSource deposit = readDepositSource(connection, characterId, fromTab, fromSlot);
    requireBankableItem(toCategory, deposit);
    FeatureDb.InvRow bagBefore = deposit.bag();
    if (count > bagBefore.count()) {
      throw new IllegalArgumentException("Deposit count exceeds stack");
    }

    requireBankablePity(connection, bagBefore.id());
    BankItem existing = findSlot(connection, owner, toCategory, toPage, toSlot);
    BankItemStatusPreview beforeStatus = readItemStatus(connection, existing);
    var attributeTables = BankItemAttributes.availableTables(connection);
    BankItem afterBank =
        depositIntoSlot(
            connection,
            characterId,
            owner,
            toCategory,
            toPage,
            toSlot,
            count,
            existing,
            deposit,
            attributeTables);
    FeatureDb.InvRow bagAfter = debitBag(connection, characterId, count, deposit, attributeTables);
    byte[] bagDefinition = bagAfter == null
        ? null : BackpackSender.buildCommittedDefinition(connection, bagAfter);
    BankItemStatusPreview afterStatus = readItemStatus(connection, afterBank);
    var result = new DepositResult(bagBefore, bagAfter, existing, afterBank, bagDefinition);
    return new DepositSnapshot(result, beforeStatus, afterStatus);
  }

  static WithdrawSnapshot withdraw(
      Connection connection, long characterId, int fromCategory, int fromPage, int fromSlot,
      int count, int toTab, int toSlot) throws Exception {
    ensureSchema(connection);
    long owner = ownerKey(connection, characterId, fromCategory);
    loadOrInit(connection, owner, fromCategory);
    BankItem src = findSlot(connection, owner, fromCategory, fromPage, fromSlot);
    if (src == null || count > src.stackCount()) {
      throw new IllegalArgumentException("Bank item unavailable");
    }
    InventoryActionDao.requireBankItemUnlockedInTx(
        connection, owner, fromCategory, src.id(), System.currentTimeMillis());
    long resolvedItemRowId =
        validateWithdrawDestination(connection, characterId, src, toTab, toSlot);
    requireWithdrawWithinPossessionLimit(connection, characterId, fromCategory, src, count);
    BankItemStatusPreview beforeStatus = readItemStatus(connection, src);

    DepositSource destExisting =
        readDestinationBag(connection, characterId, toTab, toSlot);
    FeatureDb.InvRow bagAfter =
        creditBag(
            connection, characterId, src, resolvedItemRowId, destExisting, toTab, toSlot, count);
    BankItem bankAfter = null;
    if (count == src.stackCount()) {
      InventoryActionDao.deleteBankItemLockInTx(connection, src.id());
      requireAffected(
          EconomyTransaction.change(
              connection, "DELETE FROM p8_bank_item WHERE id=?", src.id()),
          1);
    } else {
      int left = src.stackCount() - count;
      requireAffected(
          EconomyTransaction.change(
              connection, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", left, src.id()),
          1);
      bankAfter = findSlot(connection, owner, fromCategory, fromPage, fromSlot);
    }
    byte[] bagDefinition = bagAfter == null
        ? null : BackpackSender.buildCommittedDefinition(connection, bagAfter);
    BankItemStatusPreview afterStatus = readItemStatus(connection, bankAfter);
    var result = new WithdrawResult(src, bankAfter, bagAfter, toTab, toSlot, bagDefinition);
    return new WithdrawSnapshot(result, beforeStatus, afterStatus);
  }

  private static long validateWithdrawDestination(
      Connection connection, long characterId, BankItem src, int toTab, int toSlot)
      throws Exception {
    if (!org.jfzr.economy.zenith.StockIdentity.table(connection, "inventory_tab_map")) {
      return src.itemRowId();
    }
    long resolvedRowId = src.itemRowId();
    if (src.itemRowId() > 0) {
      verifyPositiveWithdrawTab(connection, src.itemRowId(), toTab);
    } else {
      resolvedRowId = resolveFallbackWithdrawRowId(connection, src.itemId(), toTab);
    }
    int capacity = InventoryCapacityDao.capacity(connection, characterId, toTab);
    if (toSlot >= capacity) {
      throw new IllegalArgumentException("Destination inventory slot exceeds capacity");
    }
    return resolvedRowId;
  }

  private static void verifyPositiveWithdrawTab(
      Connection connection, long itemRowId, int toTab) throws SQLException {
    String sql =
        "SELECT m.tab_value FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab"
            + " WHERE i.row_id=? AND m.code<>'PENDING'";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, itemRowId);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != toTab) {
          throw new IllegalArgumentException("Invalid destination inventory tab");
        }
      }
    }
  }

  private static long resolveFallbackWithdrawRowId(
      Connection connection, String itemId, int toTab) throws SQLException {
    if (!BankItemSources.hasItemInfoIdColumn(connection)
        || itemId == null
        || itemId.isBlank()) {
      throw new IllegalArgumentException("Invalid destination inventory tab");
    }
    String fallbackSql =
        "SELECT i.row_id, m.tab_value FROM ItemInfo i"
            + " JOIN inventory_tab_map m ON m.code=i.InventoryTab"
            + " WHERE i.Id=? AND m.code NOT IN ('PENDING','QUEST_TAB')"
            + " ORDER BY i.row_id LIMIT 1";
    try (var query = connection.prepareStatement(fallbackSql)) {
      query.setString(1, itemId);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(2) != toTab) {
          throw new IllegalArgumentException("Invalid destination inventory tab");
        }
        long canonicalRowId = rows.getLong(1);
        return canonicalRowId > 0 ? canonicalRowId : 0L;
      }
    }
  }

  static MoveSnapshot move(
      Connection connection, long characterId, int fromCat, int fromPage, int fromSlot,
      int count, int toCat, int toPage, int toSlot) throws Exception {
    ensureSchema(connection);
    long fromOwner = ownerKey(connection, characterId, fromCat);
    var from = new BankItemTransfers.Address(fromOwner, fromCat, fromPage, fromSlot);
    long toOwner = ownerKey(connection, characterId, toCat);
    var to = new BankItemTransfers.Address(toOwner, toCat, toPage, toSlot);
    loadOrInit(connection, from.owner(), fromCat);
    var destination = loadOrInit(connection, to.owner(), toCat);
    if ((long) toPage * SLOTS_PER_PAGE + toSlot >= destination.capacity()) {
      throw new IllegalArgumentException("Target bank slot locked");
    }
    BankItem source = from.read(connection);
    if (source == null || count > source.stackCount()) {
      throw new IllegalArgumentException("Source bank item missing");
    }
    BankItem target = to.read(connection);
    BankItemStatusPreview sourceStatus = readItemStatus(connection, source);
    if (from.equals(to)) {
      var result = new MoveResult(source, source, source, source);
      return new MoveSnapshot(result, sourceStatus, sourceStatus, sourceStatus, sourceStatus);
    }
    BankItemStatusPreview targetStatus = readItemStatus(connection, target);
    long nowMillis = System.currentTimeMillis();
    InventoryActionDao.requireBankItemUnlockedInTx(
        connection, fromOwner, fromCat, source.id(), nowMillis);
    if (target != null) {
      InventoryActionDao.requireBankItemUnlockedInTx(
          connection, toOwner, toCat, target.id(), nowMillis);
    }
    if (fromCat == 0 && toCat >= 1) {
      requireSharedBankable(connection, source);
    } else if (fromCat >= 1 && toCat == 0) {
      if (target != null) {
        requireSharedBankable(connection, target);
        if (count != source.stackCount()) {
          throw new IllegalArgumentException("Partial swap unsupported");
        }
      }
      requireMoveWithinPossessionLimit(connection, characterId, source, target, count);
    }
    MoveResult result;
    if (target == null) {
      result = moveToEmptySlot(connection, from, to, source, count);
    } else {
      InventoryActionDao.deleteBankItemLockInTx(connection, source.id());
      InventoryActionDao.deleteBankItemLockInTx(connection, target.id());
      result = swapBankSlots(connection, from, to, source, target, count);
    }
    BankItemStatusPreview fromAfterStatus = readItemStatus(connection, result.fromAfter());
    BankItemStatusPreview toAfterStatus = readItemStatus(connection, result.toAfter());
    return new MoveSnapshot(result, sourceStatus, fromAfterStatus, targetStatus, toAfterStatus);
  }

  static RemoveSnapshot remove(
      Connection connection, long characterId, int category, int page, int slot, int count) throws Exception {
    ensureSchema(connection);
    long owner = ownerKey(connection, characterId, category);
    BankItem src = findSlot(connection, owner, category, page, slot);
    if (src == null || count > src.stackCount()) {
      throw new IllegalArgumentException("Bank item missing");
    }
    BankItemStatusPreview beforeStatus = readItemStatus(connection, src);
    InventoryActionDao.requireBankItemUnlockedInTx(
        connection, owner, category, src.id(), System.currentTimeMillis());

    if (count == src.stackCount()) {
      InventoryActionDao.deleteBankItemLockInTx(connection, src.id());
      requireAffected(
          EconomyTransaction.change(
              connection, "DELETE FROM p8_bank_item WHERE id=?", src.id()),
          1);
      return new RemoveSnapshot(src, null, beforeStatus, BankItemStatusPreview.EMPTY);
    }
    requireAffected(
        EconomyTransaction.change(
            connection,
            "UPDATE p8_bank_item SET stack_count=? WHERE id=?",
            src.stackCount() - count,
            src.id()),
        1);
    BankItem after = findSlot(connection, owner, category, page, slot);
    BankItemStatusPreview afterStatus = readItemStatus(connection, after);
    return new RemoveSnapshot(src, after, beforeStatus, afterStatus);
  }

  static PageSnapshot compact(
      Connection connection, long characterId, int category, int page) throws Exception {
    ensureSchema(connection);
    long owner = ownerKey(connection, characterId, category);
    var state = loadOrInit(connection, owner, category);
    requireUnlockedPage(page, state.capacity());
    var existing = readPage(connection, owner, category, page);
    // readPage is ordered by slot. Each target is empty or already holds this same item.
    for (int nextSlot = 0; nextSlot < existing.size(); nextSlot++) {
      BankItem item = existing.get(nextSlot);
      if (item.slot() != nextSlot) {
        compactSlot(connection, owner, category, item, nextSlot);
      }
    }
    var compacted = readPage(connection, owner, category, page);
    var statuses = readBankStatusMap(connection, itemIds(compacted));
    return new PageSnapshot(pageCapacity(page, state.capacity()), compacted, statuses);
  }
}
