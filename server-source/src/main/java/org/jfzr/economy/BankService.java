// 【模块职责】维护银行容量、库存格与角色钱包的转入转出。
// 【上游入口与下游输出】BankSync 调用；查有效角色账户，读写 p8_bank_account 及银行物品记录。
// 【线程模型与不变量】账号归属与分类共同限定范围；黄金或物品移动按事务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更容量或分类需验证满仓、账号隔离及失败回滚。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.BankItemTransfers.DepositSource;
import org.jfzr.economy.BankLedgerRows.BankItemStatusPreview;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.economy.BankItemTransfers.creditBag;
import static org.jfzr.economy.BankItemTransfers.debitBag;
import static org.jfzr.economy.BankItemTransfers.depositIntoSlot;
import static org.jfzr.economy.BankItemTransfers.moveToEmptySlot;
import static org.jfzr.economy.BankItemTransfers.readDepositSource;
import static org.jfzr.economy.BankItemTransfers.readDestinationBag;
import static org.jfzr.economy.BankItemTransfers.requireAffected;
import static org.jfzr.economy.BankItemTransfers.requireBankableItem;
import static org.jfzr.economy.BankItemTransfers.requireBankablePity;
import static org.jfzr.economy.BankItemTransfers.requireMoveWithinPossessionLimit;
import static org.jfzr.economy.BankItemTransfers.requireSharedBankable;
import static org.jfzr.economy.BankItemTransfers.requireWithdrawWithinPossessionLimit;
import static org.jfzr.economy.BankItemTransfers.swapBankSlots;
import static org.jfzr.economy.BankLedgerRows.compactSlot;
import static org.jfzr.economy.BankLedgerRows.ensureSchema;
import static org.jfzr.economy.BankLedgerRows.findSlot;
import static org.jfzr.economy.BankLedgerRows.loadOrInit;
import static org.jfzr.economy.BankLedgerRows.ownerKey;
import static org.jfzr.economy.BankLedgerRows.readBankStatusMap;
import static org.jfzr.economy.BankLedgerRows.readPage;

/**
 * Atomic SQLite persistence for native BankSystem (personal character bank & shared account bank).
 * Tables are lazily created with CREATE TABLE IF NOT EXISTS so existing databases migrate
 * seamlessly.
 */
public final class BankService {
  private static final Logger log = LoggerFactory.getLogger(BankService.class);
  private static final String MISSING_GRADE_PREFIX = "Missing persisted inventory grade:";
  public static final int SLOTS_PER_PAGE = 48;
  public static final int DEFAULT_CAPACITY = 48;
  public static final int MAX_CAPACITY = 288; // 6 pages * 48 slots
  public static final int EXPAND_STEP = 48;
  public static final int EXPAND_GOLD_COST = 10000;
  public static final long MAX_BANK_GOLD = Integer.MAX_VALUE;

  public record BankItem(
      long id,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int stackCount,
      int enhanceLevel,
      String grade,
      double durability,
      String optionChoice,
      int isBound) {
    public BankItem(
        long id,
        int page,
        int slot,
        long itemRowId,
        String itemId,
        int stackCount,
        int enhanceLevel,
        String grade,
        double durability,
        String optionChoice) {
      this(
          id,
          page,
          slot,
          itemRowId,
          itemId,
          stackCount,
          enhanceLevel,
          grade,
          durability,
          optionChoice,
          0);
    }
  }

  public record BankState(int category, long gold, int capacity, int totalItems) {}

  public record GoldTransfer(long walletGold, long bankGold) {}

  public record ExpandResult(BankState state, long walletGold) {}

  public record DepositResult(
      FeatureDb.InvRow bagBefore,
      FeatureDb.InvRow bagAfter,
      BankItem bankBefore,
      BankItem bankAfter,
      byte[] bagDefinition) {
    public DepositResult(
        FeatureDb.InvRow bagBefore,
        FeatureDb.InvRow bagAfter,
        BankItem bankBefore,
        BankItem bankAfter) {
      this(bagBefore, bagAfter, bankBefore, bankAfter, null);
    }
  }

  public record WithdrawResult(
      BankItem bankBefore,
      BankItem bankAfter,
      FeatureDb.InvRow bagAfter,
      int bagTab,
      int bagSlot,
      byte[] bagDefinition) {
    public WithdrawResult(
        BankItem bankBefore,
        BankItem bankAfter,
        FeatureDb.InvRow bagAfter,
        int bagTab,
        int bagSlot) {
      this(bankBefore, bankAfter, bagAfter, bagTab, bagSlot, null);
    }
  }

  public record MoveResult(
      BankItem fromBefore, BankItem fromAfter, BankItem toBefore, BankItem toAfter) {}

  record InitSnapshot(
      BankState state,
      int pageCapacity,
      List<BankItem> pageItems,
      Map<Long, BankItemStatusPreview> statuses) {}

  record PageSnapshot(
      int pageCapacity, List<BankItem> items, Map<Long, BankItemStatusPreview> statuses) {}

  record RemoveSnapshot(
      BankItem before,
      BankItem after,
      BankItemStatusPreview beforeStatus,
      BankItemStatusPreview afterStatus) {}

  record DepositSnapshot(
      DepositResult result,
      BankItemStatusPreview bankBeforeStatus,
      BankItemStatusPreview bankAfterStatus) {}

  record WithdrawSnapshot(
      WithdrawResult result,
      BankItemStatusPreview bankBeforeStatus,
      BankItemStatusPreview bankAfterStatus) {}

  record MoveSnapshot(
      MoveResult result,
      BankItemStatusPreview fromBeforeStatus,
      BankItemStatusPreview fromAfterStatus,
      BankItemStatusPreview toBeforeStatus,
      BankItemStatusPreview toAfterStatus) {}

  private final Database db;

  public BankService(Database db) {
    this.db = db;
  }

  public BankState initialize(long characterId, int category) throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          return loadOrInit(connection, owner, category);
        });
  }

  InitSnapshot initializeSnapshot(long characterId, int category) throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          var state = loadOrInit(connection, owner, category);
          var items = readPage(connection, owner, category, 0);
          var statuses = readBankStatusMap(connection, itemIds(items));
          return new InitSnapshot(state, pageCapacity(0, state.capacity()), items, statuses);
        });
  }

  public List<InventoryActionDao.BankItemLock> activeLocks(long characterId, int category)
      throws Exception {
    return activeLocks(characterId, category, System.currentTimeMillis());
  }

  public List<InventoryActionDao.BankItemLock> activeLocks(
      long characterId, int category, long nowMillis) throws Exception {
    try (Connection connection = db.open()) {
      long owner = ownerKey(connection, characterId, category);
      return InventoryActionDao.loadActiveBankLocks(connection, owner, category, nowMillis);
    }
  }

  public List<BankItem> pageItems(long characterId, int category, int page) throws Exception {
    return pageSnapshot(characterId, category, page).items();
  }

  PageSnapshot pageSnapshot(long characterId, int category, int page) throws Exception {
    if (page < 0 || page >= MAX_CAPACITY / SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid bank page");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          var state = loadOrInit(connection, owner, category);
          requireUnlockedPage(page, state.capacity());
          var items = readPage(connection, owner, category, page);
          var statuses = readBankStatusMap(connection, itemIds(items));
          return new PageSnapshot(pageCapacity(page, state.capacity()), items, statuses);
        });
  }

  public GoldTransfer putGold(long characterId, int category, long amount) throws Exception {
    if (amount <= 0) {
      throw new IllegalArgumentException("Invalid gold deposit");
    }
    return moveGold(characterId, category, amount);
  }

  public GoldTransfer takeGold(long characterId, int category, long amount) throws Exception {
    if (amount <= 0) {
      throw new IllegalArgumentException("Invalid gold withdrawal");
    }
    return moveGold(characterId, category, -amount);
  }

  private GoldTransfer moveGold(long characterId, int category, long bankDelta) throws Exception {
    return EconomyTransaction.write(db, connection -> {
      ensureSchema(connection);
      long owner = ownerKey(connection, characterId, category);
      var state = loadOrInit(connection, owner, category);
      if (bankDelta < 0 && state.gold() < -bankDelta) {
        throw new IllegalArgumentException("Insufficient bank gold");
      }
      long bank = Math.addExact(state.gold(), bankDelta);
      if (bankDelta > 0 && bank > MAX_BANK_GOLD) {
        throw new IllegalArgumentException("Bank gold limit exceeded");
      }
      long wallet = EconomyTransaction.gold(connection, characterId, -bankDelta);
      BankLedgerRows.storeGold(connection, owner, category, bank);
      var balances = new GoldTransfer(wallet, bank);
      postBankGold(connection, characterId, owner, category, Math.abs(bankDelta), balances, bankDelta > 0);
      return balances;
    });
  }

  private void postBankGold(
      Connection connection, long character, long owner, int category, long amount,
      GoldTransfer balances, boolean deposit) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || amount <= 0) {
      return;
    }
    String wallet = UnifiedGameLedgerRepository.player(character);
    String bank = "bank:" + (category == 0 ? "character:" : "account:") + owner + ":" + category;
    var ledger = new UnifiedGameLedgerRepository(connection, deposit ? 0xA1F5 : 0xBD4D, null);
    String source = deposit ? wallet : bank;
    String sink = deposit ? bank : wallet;
    long sourceFinal = deposit ? balances.walletGold() : balances.bankGold();
    long sinkFinal = deposit ? balances.bankGold() : balances.walletGold();
    long remaining = amount;
    while (remaining > 0) {
      long units = Math.min(remaining, Integer.MAX_VALUE);
      remaining -= units;
      ledger.transfer(source, sink, "GOLD", 0, units, sourceFinal + remaining, sinkFinal - remaining);
    }
  }

  public DepositResult putItem(
      long characterId,
      int fromTab,
      int fromSlot,
      int count,
      int toCategory,
      int toPage,
      int toSlot)
      throws Exception {
    return putItemSnapshot(
            characterId, fromTab, fromSlot, count, toCategory, toPage, toSlot, false)
        .result();
  }

  public DepositResult putItemForSync(
      long characterId,
      int fromTab,
      int fromSlot,
      int count,
      int toCategory,
      int toPage,
      int toSlot)
      throws Exception {
    return putItemWithSnapshot(characterId, fromTab, fromSlot, count, toCategory, toPage, toSlot)
        .result();
  }

  DepositSnapshot putItemWithSnapshot(
      long characterId,
      int fromTab,
      int fromSlot,
      int count,
      int toCategory,
      int toPage,
      int toSlot)
      throws Exception {
    return putItemSnapshot(
        characterId, fromTab, fromSlot, count, toCategory, toPage, toSlot, true);
  }

  private DepositSnapshot putItemSnapshot(
      long characterId,
      int fromTab,
      int fromSlot,
      int count,
      int toCategory,
      int toPage,
      int toSlot,
      boolean includeBagDefinition)
      throws Exception {
    if (fromTab < 0
        || fromSlot < 0
        || count <= 0
        || toPage < 0
        || toSlot < 0
        || toSlot >= SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid deposit coordinates");
    }
    return EconomyTransaction.write(
        db,
        connection -> {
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
                  deposit);
          FeatureDb.InvRow bagAfter = debitBag(connection, characterId, count, bagBefore);
          byte[] bagDefinition =
              buildBagDefinitionSafely(connection, bagAfter, includeBagDefinition);
          BankItemStatusPreview afterStatus = readItemStatus(connection, afterBank);
          var result = new DepositResult(bagBefore, bagAfter, existing, afterBank, bagDefinition);
          return new DepositSnapshot(result, beforeStatus, afterStatus);
        });
  }

  public WithdrawResult takeItem(
      long characterId,
      int fromCategory,
      int fromPage,
      int fromSlot,
      int count,
      int toTab,
      int toSlot)
      throws Exception {
    return takeItemSnapshot(
            characterId, fromCategory, fromPage, fromSlot, count, toTab, toSlot, false)
        .result();
  }

  public WithdrawResult takeItemForSync(
      long characterId,
      int fromCategory,
      int fromPage,
      int fromSlot,
      int count,
      int toTab,
      int toSlot)
      throws Exception {
    return takeItemWithSnapshot(characterId, fromCategory, fromPage, fromSlot, count, toTab, toSlot)
        .result();
  }

  WithdrawSnapshot takeItemWithSnapshot(
      long characterId,
      int fromCategory,
      int fromPage,
      int fromSlot,
      int count,
      int toTab,
      int toSlot)
      throws Exception {
    return takeItemSnapshot(
        characterId, fromCategory, fromPage, fromSlot, count, toTab, toSlot, true);
  }

  private WithdrawSnapshot takeItemSnapshot(
      long characterId,
      int fromCategory,
      int fromPage,
      int fromSlot,
      int count,
      int toTab,
      int toSlot,
      boolean includeBagDefinition)
      throws Exception {
    if (fromPage < 0
        || fromSlot < 0
        || fromSlot >= SLOTS_PER_PAGE
        || count <= 0
        || toTab < 0
        || toSlot < 0) {
      throw new IllegalArgumentException("Invalid withdrawal coordinates");
    }
    return EconomyTransaction.write(
        db,
        connection -> {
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
          byte[] bagDefinition =
              buildBagDefinitionSafely(connection, bagAfter, includeBagDefinition);
          BankItemStatusPreview afterStatus = readItemStatus(connection, bankAfter);
          var result = new WithdrawResult(src, bankAfter, bagAfter, toTab, toSlot, bagDefinition);
          return new WithdrawSnapshot(result, beforeStatus, afterStatus);
        });
  }

  private static byte[] buildBagDefinitionSafely(
      Connection connection, FeatureDb.InvRow bagAfter, boolean includeBagDefinition) {
    if (!includeBagDefinition || bagAfter == null) {
      return null;
    }
    try {
      return BackpackSender.buildCommittedDefinition(connection, bagAfter);
    } catch (IllegalStateException ex) {
      if (ex.getCause() == null
          && ex.getMessage() != null
          && ex.getMessage().startsWith(MISSING_GRADE_PREFIX)) {
        log.warn(
            "Skipping bag snapshot for legacy blank-grade inventory row: id={}, tab={}, slot={}",
            bagAfter.id(),
            bagAfter.tab(),
            bagAfter.slot());
        return null;
      }
      throw ex;
    }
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
    if (!BankItemTransfers.hasItemInfoIdColumn(connection)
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

  public MoveResult moveItem(
      long characterId,
      int fromCat,
      int fromPage,
      int fromSlot,
      int count,
      int toCat,
      int toPage,
      int toSlot)
      throws Exception {
    return moveItemWithSnapshot(
            characterId, fromCat, fromPage, fromSlot, count, toCat, toPage, toSlot)
        .result();
  }

  MoveSnapshot moveItemWithSnapshot(
      long characterId,
      int fromCat,
      int fromPage,
      int fromSlot,
      int count,
      int toCat,
      int toPage,
      int toSlot)
      throws Exception {
    if (!validBankSlot(fromPage, fromSlot) || !validBankSlot(toPage, toSlot) || count <= 0) {
      throw new IllegalArgumentException("Invalid bank move");
    }
    return EconomyTransaction.write(db, connection -> {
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
    });
  }

  private static boolean validBankSlot(int page, int slot) {
    return page >= 0 && slot >= 0 && slot < SLOTS_PER_PAGE;
  }

  private static void requireUnlockedPage(int page, int capacity) {
    if ((long) page * SLOTS_PER_PAGE >= capacity) {
      throw new IllegalArgumentException("Bank page locked");
    }
  }

  static int pageCapacity(int page, int capacity) {
    return Math.min(SLOTS_PER_PAGE, Math.max(0, capacity - page * SLOTS_PER_PAGE));
  }

  private static List<Long> itemIds(List<BankItem> items) {
    return items.stream().map(BankItem::id).toList();
  }

  private static BankItemStatusPreview readItemStatus(Connection connection, BankItem item)
      throws SQLException {
    if (item == null) {
      return BankItemStatusPreview.EMPTY;
    }
    return readBankStatusMap(connection, List.of(item.id()))
        .getOrDefault(item.id(), BankItemStatusPreview.EMPTY);
  }

  public BankItem removeItem(long characterId, int category, int page, int slot, int count)
      throws Exception {
    return removeItemWithSnapshot(characterId, category, page, slot, count).after();
  }

  RemoveSnapshot removeItemWithSnapshot(
      long characterId, int category, int page, int slot, int count) throws Exception {
    if (page < 0 || slot < 0 || slot >= SLOTS_PER_PAGE || count <= 0) {
      throw new IllegalArgumentException("Invalid bank remove");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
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
        });
  }

  public List<BankItem> rearrangePage(long characterId, int category, int page) throws Exception {
    return rearrangePageSnapshot(characterId, category, page).items();
  }

  PageSnapshot rearrangePageSnapshot(long characterId, int category, int page) throws Exception {
    if (page < 0 || page >= MAX_CAPACITY / SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid bank page");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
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
        });
  }

  public BankState expand(long characterId, int category) throws Exception {
    return expandWithWallet(characterId, category).state();
  }

  public ExpandResult expandWithWallet(long characterId, int category) throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          var st = loadOrInit(connection, owner, category);
          if (st.capacity() >= MAX_CAPACITY) {
            throw new IllegalArgumentException("Bank already at max capacity");
          }

          long wallet = EconomyTransaction.gold(connection, characterId, -EXPAND_GOLD_COST);
          int nextCap = Math.min(MAX_CAPACITY, st.capacity() + EXPAND_STEP);
          BankLedgerRows.storeCapacity(connection, owner, category, nextCap);
          if (UnifiedGameLedgerRepository.enabled()) {
            var journal = new UnifiedGameLedgerRepository(connection, 0xE060, null);
            journal.consume(characterId, "bank_expansion", "GOLD", 0, EXPAND_GOLD_COST, wallet);
          }
          return new ExpandResult(
              new BankState(category, st.gold(), nextCap, st.totalItems()), wallet);
        });
  }
}
