// 【模块职责】维护银行容量、库存格与角色钱包的转入转出。
// 【上游入口与下游输出】BankSync 调用；查有效角色账户，读写 p8_bank_account 及银行物品记录。
// 【线程模型与不变量】账号归属与分类共同限定范围；黄金或物品移动按事务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更容量或分类需验证满仓、账号隔离及失败回滚。

package org.jfzr.economy;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankLedgerRows.BankItemStatusPreview;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.BankLedgerRows.ensureSchema;
import static org.jfzr.economy.BankLedgerRows.itemIds;
import static org.jfzr.economy.BankLedgerRows.loadOrInit;
import static org.jfzr.economy.BankLedgerRows.ownerKey;
import static org.jfzr.economy.BankLedgerRows.postBankGold;
import static org.jfzr.economy.BankLedgerRows.readBankStatusMap;
import static org.jfzr.economy.BankLedgerRows.readPage;

/**
 * Atomic SQLite persistence for native BankSystem (personal character bank & shared account bank).
 * Tables are lazily created with CREATE TABLE IF NOT EXISTS so existing databases migrate
 * seamlessly.
 */
public final class BankService {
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

  public DepositResult putItem(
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

  public DepositResult putItemForSync(long characterId, int fromTab, int fromSlot, int count, int toCategory, int toPage, int toSlot) throws Exception {
    return putItem(characterId, fromTab, fromSlot, count, toCategory, toPage, toSlot);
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
    if (fromTab < 0
        || fromSlot < 0
        || count <= 0
        || toPage < 0
        || toSlot < 0
        || toSlot >= SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid deposit coordinates");
    }
    return EconomyTransaction.write(db, connection -> BankInventoryMoves.deposit(
        connection, characterId, fromTab, fromSlot, count, toCategory, toPage, toSlot));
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
    return takeItemWithSnapshot(characterId, fromCategory, fromPage, fromSlot, count, toTab, toSlot)
        .result();
  }

  public WithdrawResult takeItemForSync(long characterId, int fromCategory, int fromPage, int fromSlot, int count, int toTab, int toSlot) throws Exception {
    return takeItem(characterId, fromCategory, fromPage, fromSlot, count, toTab, toSlot);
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
    if (fromPage < 0
        || fromSlot < 0
        || fromSlot >= SLOTS_PER_PAGE
        || count <= 0
        || toTab < 0
        || toSlot < 0) {
      throw new IllegalArgumentException("Invalid withdrawal coordinates");
    }
    return EconomyTransaction.write(db, connection -> BankInventoryMoves.withdraw(
        connection, characterId, fromCategory, fromPage, fromSlot, count, toTab, toSlot));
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
    return EconomyTransaction.write(db, connection -> BankInventoryMoves.move(
        connection, characterId, fromCat, fromPage, fromSlot, count, toCat, toPage, toSlot));
  }

  private static boolean validBankSlot(int page, int slot) {
    return page >= 0 && slot >= 0 && slot < SLOTS_PER_PAGE;
  }

  static void requireUnlockedPage(int page, int capacity) {
    if ((long) page * SLOTS_PER_PAGE >= capacity) {
      throw new IllegalArgumentException("Bank page locked");
    }
  }

  static int pageCapacity(int page, int capacity) {
    return Math.min(SLOTS_PER_PAGE, Math.max(0, capacity - page * SLOTS_PER_PAGE));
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

    return EconomyTransaction.write(db, connection -> BankInventoryMoves.remove(
        connection, characterId, category, page, slot, count));
  }

  public List<BankItem> rearrangePage(long characterId, int category, int page) throws Exception {
    return rearrangePageSnapshot(characterId, category, page).items();
  }

  PageSnapshot rearrangePageSnapshot(long characterId, int category, int page) throws Exception {
    if (page < 0 || page >= MAX_CAPACITY / SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid bank page");
    }

    return EconomyTransaction.write(db, connection -> BankInventoryMoves.compact(
        connection, characterId, category, page));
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
