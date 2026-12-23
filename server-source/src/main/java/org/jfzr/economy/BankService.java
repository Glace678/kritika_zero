// 【模块职责】维护银行容量、库存格与角色钱包的转入转出。
// 【上游入口与下游输出】BankSync 调用；查有效角色账户，读写 p8_bank_account 及银行物品记录。
// 【线程模型与不变量】账号归属与分类共同限定范围；黄金或物品移动按事务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更容量或分类需验证满仓、账号隔离及失败回滚。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.BankItemTransfers.DepositSource;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.BankItemTransfers.creditBag;
import static org.jfzr.economy.BankItemTransfers.debitBag;
import static org.jfzr.economy.BankItemTransfers.depositIntoSlot;
import static org.jfzr.economy.BankItemTransfers.moveToEmptySlot;
import static org.jfzr.economy.BankItemTransfers.readDepositSource;
import static org.jfzr.economy.BankItemTransfers.readDestinationBag;
import static org.jfzr.economy.BankItemTransfers.requireBankablePity;
import static org.jfzr.economy.BankItemTransfers.swapBankSlots;
import static org.jfzr.economy.BankLedgerRows.compactSlot;
import static org.jfzr.economy.BankLedgerRows.ensureSchema;
import static org.jfzr.economy.BankLedgerRows.findSlot;
import static org.jfzr.economy.BankLedgerRows.loadOrInit;
import static org.jfzr.economy.BankLedgerRows.ownerKey;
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
      String optionChoice) {}

  public record BankState(int category, long gold, int capacity, int totalItems) {}

  public record GoldTransfer(long walletGold, long bankGold) {}

  public record DepositResult(
      FeatureDb.InvRow bagBefore,
      FeatureDb.InvRow bagAfter,
      BankItem bankBefore,
      BankItem bankAfter) {}

  public record WithdrawResult(
      BankItem bankBefore,
      BankItem bankAfter,
      FeatureDb.InvRow bagAfter,
      int bagTab,
      int bagSlot) {}

  public record MoveResult(
      BankItem fromBefore, BankItem fromAfter, BankItem toBefore, BankItem toAfter) {}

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

  public List<BankItem> pageItems(long characterId, int category, int page) throws Exception {
    if (page < 0 || page >= MAX_CAPACITY / SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid bank page");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          loadOrInit(connection, owner, category);
          return readPage(connection, owner, category, page);
        });
  }

  public GoldTransfer putGold(long characterId, int category, long amount) throws Exception {
    if (amount <= 0) {
      throw new IllegalArgumentException("Invalid gold deposit");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          var st = loadOrInit(connection, owner, category);
          long nextBank = Math.addExact(st.gold(), amount);
          long nextWallet = EconomyTransaction.gold(connection, characterId, -amount);
          EconomyTransaction.change(
              connection,
              "UPDATE p8_bank_account SET gold=? WHERE owner_id=? AND category=?",
              nextBank,
              owner,
              category);
          var balances = new GoldTransfer(nextWallet, nextBank);
          postBankGold(connection, characterId, owner, category, amount, balances, true);
          return balances;
        });
  }

  public GoldTransfer takeGold(long characterId, int category, long amount) throws Exception {
    if (amount <= 0) {
      throw new IllegalArgumentException("Invalid gold withdrawal");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          var st = loadOrInit(connection, owner, category);
          if (st.gold() < amount) {
            throw new IllegalArgumentException("Insufficient bank gold");
          }

          long nextBank = st.gold() - amount;
          long nextWallet = EconomyTransaction.gold(connection, characterId, amount);
          EconomyTransaction.change(
              connection,
              "UPDATE p8_bank_account SET gold=? WHERE owner_id=? AND category=?",
              nextBank,
              owner,
              category);
          var balances = new GoldTransfer(nextWallet, nextBank);
          postBankGold(connection, characterId, owner, category, amount, balances, false);
          return balances;
        });
  }

  private void postBankGold(
      Connection connection, long character, long owner, int category, long amount,
      GoldTransfer balances, boolean deposit) throws SQLException {
    // The native request is unsigned 32-bit. Leave non-native direct calls outside this audit.
    if (!db.solo().enabled() || !UnifiedGameLedgerRepository.enabled() || amount > 0xFFFFFFFFL) {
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
          FeatureDb.InvRow bagBefore = deposit.bag();
          if (count > bagBefore.count()) {
            throw new IllegalArgumentException("Deposit count exceeds stack");
          }

          if (count == bagBefore.count() && db.solo().enabled() && UnifiedGameLedgerRepository.enabled()) {
            requireBankablePity(connection, bagBefore.id());
          }
          BankItem existing = findSlot(connection, owner, toCategory, toPage, toSlot);
          BankItem afterBank =
              depositIntoSlot(
                  connection, owner, toCategory, toPage, toSlot, count, existing, deposit);
          FeatureDb.InvRow bagAfter = debitBag(connection, characterId, count, bagBefore);
          return new DepositResult(bagBefore, bagAfter, existing, afterBank);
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

          FeatureDb.InvRow destExisting =
              readDestinationBag(connection, characterId, toTab, toSlot);
          FeatureDb.InvRow bagAfter =
              creditBag(connection, characterId, src, destExisting, toTab, toSlot, count);
          BankItem bankAfter = null;
          if (count == src.stackCount()) {
            EconomyTransaction.change(connection, "DELETE FROM p8_bank_item WHERE id=?", src.id());
          } else {
            int left = src.stackCount() - count;
            EconomyTransaction.change(
                connection, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", left, src.id());
            bankAfter = findSlot(connection, owner, fromCategory, fromPage, fromSlot);
          }
          return new WithdrawResult(src, bankAfter, bagAfter, toTab, toSlot);
        });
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
    if (fromPage < 0
        || fromSlot < 0
        || fromSlot >= SLOTS_PER_PAGE
        || toPage < 0
        || toSlot < 0
        || toSlot >= SLOTS_PER_PAGE
        || count <= 0) {
      throw new IllegalArgumentException("Invalid bank move");
    }
    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long fromOwner = ownerKey(connection, characterId, fromCat);
          long toOwner = ownerKey(connection, characterId, toCat);
          loadOrInit(connection, fromOwner, fromCat);
          var toSt = loadOrInit(connection, toOwner, toCat);
          if ((long) toPage * SLOTS_PER_PAGE + toSlot >= toSt.capacity()) {
            throw new IllegalArgumentException("Target bank slot locked");
          }

          BankItem src = findSlot(connection, fromOwner, fromCat, fromPage, fromSlot);
          if (src == null || count > src.stackCount()) {
            throw new IllegalArgumentException("Source bank item missing");
          }

          BankItem dst = findSlot(connection, toOwner, toCat, toPage, toSlot);
          if (fromCat == toCat && fromPage == toPage && fromSlot == toSlot) {
            return new MoveResult(src, src, src, src);
          }
          if (dst == null) {
            return moveToEmptySlot(
                connection,
                src,
                count,
                fromOwner,
                fromCat,
                fromPage,
                fromSlot,
                toOwner,
                toCat,
                toPage,
                toSlot);
          }
          return swapBankSlots(
              connection,
              src,
              dst,
              count,
              fromOwner,
              fromCat,
              fromPage,
              fromSlot,
              toOwner,
              toCat,
              toPage,
              toSlot);
        });
  }

  public BankItem removeItem(long characterId, int category, int page, int slot, int count)
      throws Exception {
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

          if (count == src.stackCount()) {
            EconomyTransaction.change(connection, "DELETE FROM p8_bank_item WHERE id=?", src.id());
            return null;
          }
          EconomyTransaction.change(
              connection,
              "UPDATE p8_bank_item SET stack_count=? WHERE id=?",
              src.stackCount() - count,
              src.id());
          return findSlot(connection, owner, category, page, slot);
        });
  }

  public List<BankItem> rearrangePage(long characterId, int category, int page) throws Exception {
    if (page < 0 || page >= MAX_CAPACITY / SLOTS_PER_PAGE) {
      throw new IllegalArgumentException("Invalid bank page");
    }

    return EconomyTransaction.write(
        db,
        connection -> {
          ensureSchema(connection);
          long owner = ownerKey(connection, characterId, category);
          var existing = readPage(connection, owner, category, page);
          // readPage is ordered by slot. Each target is empty or already holds this same item.
          for (int nextSlot = 0; nextSlot < existing.size(); nextSlot++) {
            BankItem item = existing.get(nextSlot);
            if (item.slot() != nextSlot) {
              compactSlot(connection, owner, category, item, nextSlot);
            }
          }
          return readPage(connection, owner, category, page);
        });
  }

  public BankState expand(long characterId, int category) throws Exception {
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
          EconomyTransaction.change(
              connection,
              "UPDATE p8_bank_account SET capacity=? WHERE owner_id=? AND category=?",
              nextCap,
              owner,
              category);
          if (db.solo().enabled() && UnifiedGameLedgerRepository.enabled()) {
            var journal = new UnifiedGameLedgerRepository(connection, 0xE060, null);
            journal.consume(characterId, "bank_expansion", "GOLD", 0, EXPAND_GOLD_COST, wallet);
          }
          return new BankState(category, st.gold(), nextCap, st.totalItems());
        });
  }
}
