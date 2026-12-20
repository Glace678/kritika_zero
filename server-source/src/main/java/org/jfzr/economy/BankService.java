// 【模块职责】维护银行容量、库存格与角色钱包的转入转出。
// 【上游入口与下游输出】BankSync 调用；查有效角色账户，读写 p8_bank_account 及银行物品记录。
// 【线程模型与不变量】账号归属与分类共同限定范围；黄金或物品移动按事务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更容量或分类需验证满仓、账号隔离及失败回滚。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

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

  private static void ensureSchema(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_account (
                    owner_id INTEGER NOT NULL,
                    category INTEGER NOT NULL,
                    gold INTEGER NOT NULL DEFAULT 0 CHECK(gold >= 0),
                    capacity INTEGER NOT NULL DEFAULT 48 CHECK(capacity BETWEEN 48 AND 288),
                    PRIMARY KEY (owner_id, category)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_bank_item (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner_id INTEGER NOT NULL,
                    category INTEGER NOT NULL,
                    page INTEGER NOT NULL CHECK(page >= 0 AND page < 6),
                    slot INTEGER NOT NULL CHECK(slot >= 0 AND slot < 48),
                    item_row_id INTEGER NOT NULL,
                    item_id TEXT NOT NULL,
                    stack_count INTEGER NOT NULL CHECK(stack_count > 0),
                    enhance_level INTEGER NOT NULL DEFAULT 0,
                    grade TEXT NOT NULL DEFAULT '',
                    durability REAL NOT NULL DEFAULT 0,
                    option_choice TEXT NOT NULL DEFAULT '',
                    UNIQUE (owner_id, category, page, slot)
                )
                """);
    }
  }

  /** Category 0 = Personal character bank; Category 1 (or >0) = Shared account bank. */
  private static long ownerKey(Connection connection, long characterId, int category)
      throws SQLException {
    if (category < 0 || category > 4) {
      throw new IllegalArgumentException("Invalid BankCategory: " + category);
    }

    if (category == 0) {
      return characterId;
    }

    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL")) {
      findGameCharacter.setLong(1, characterId);
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }

        return rows.getLong(1);
      }
    }
  }

  private static BankState loadOrInit(Connection connection, long ownerId, int category)
      throws SQLException {
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_account(owner_id,category,gold,capacity) VALUES(?,?,0,?) ON CONFLICT(owner_id,category) DO NOTHING",
        ownerId,
        category,
        DEFAULT_CAPACITY);
    long gold = 0;
    int cap = DEFAULT_CAPACITY;
    try (var findP =
        connection.prepareStatement(
            "SELECT gold,capacity FROM p8_bank_account WHERE owner_id=? AND category=?")) {
      findP.setLong(1, ownerId);
      findP.setInt(2, category);
      try (var rows = findP.executeQuery()) {
        if (rows.next()) {
          gold = rows.getLong(1);
          cap = rows.getInt(2);
        }
      }
    }
    int total = 0;
    try (var currentFindP =
        connection.prepareStatement(
            "SELECT COUNT(*) FROM p8_bank_item WHERE owner_id=? AND category=?")) {
      currentFindP.setLong(1, ownerId);
      currentFindP.setInt(2, category);
      try (var currentRows = currentFindP.executeQuery()) {
        if (currentRows.next()) {
          total = currentRows.getInt(1);
        }
      }
    }
    return new BankState(category, gold, cap, total);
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

  private static List<BankItem> readPage(
      Connection connection, long ownerId, int category, int page) throws SQLException {
    var out = new ArrayList<BankItem>();
    try (var findP =
        connection.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? ORDER BY slot")) {
      findP.setLong(1, ownerId);
      findP.setInt(2, category);
      findP.setInt(3, page);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          out.add(row(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  private static BankItem findSlot(
      Connection connection, long ownerId, int category, int page, int slot) throws SQLException {
    try (var findP =
        connection.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? AND slot=?")) {
      findP.setLong(1, ownerId);
      findP.setInt(2, category);
      findP.setInt(3, page);
      findP.setInt(4, slot);
      try (var rows = findP.executeQuery()) {
        return rows.next() ? row(rows) : null;
      }
    }
  }

  private static BankItem row(java.sql.ResultSet rows) throws SQLException {
    return new BankItem(
        rows.getLong(1),
        rows.getInt(2),
        rows.getInt(3),
        rows.getLong(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getInt(7),
        rows.getString(8),
        rows.getDouble(9),
        rows.getString(10));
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
          int globalSlot = toPage * SLOTS_PER_PAGE + toSlot;
          if (globalSlot >= st.capacity()) {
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

  private static void requireBankablePity(Connection connection, long instance) throws SQLException {
    for (String table : List.of("solo_enhance_blessing", "economy_enhance_pity")) {
      if (StockIdentity.table(connection, table) && hasAccruedPity(connection, table, instance)) {
        throw new IllegalArgumentException("Bank does not yet preserve accrued enhancement protection");
      }
    }
  }

  private static boolean hasAccruedPity(Connection connection, String table, long instance) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM " + table + " WHERE instance_id=? AND misses>0")) {
      query.setLong(1, instance);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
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
          if (toPage * SLOTS_PER_PAGE + toSlot >= toSt.capacity()) {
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

  private record DepositSource(
      FeatureDb.InvRow bag, int enhancement, String grade, double durability) {}

  private static DepositSource readDepositSource(
      Connection connection, long characterId, int fromTab, int fromSlot) throws SQLException {
    try (var findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,COALESCE(option_choice,''),"
                + "COALESCE(enhance_level,0),COALESCE(grade,''),COALESCE(durability,0) "
                + "FROM character_inventory WHERE character_id=? AND equipped=0 "
                + "AND tab=? AND slot_index=?")) {
      findCharacterInventory.setLong(1, characterId);
      findCharacterInventory.setInt(2, fromTab);
      findCharacterInventory.setInt(3, fromSlot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Bag item not found");
        }

        FeatureDb.InvRow bagBefore =
            new FeatureDb.InvRow(
                rows.getLong(1),
                rows.getInt(2),
                rows.getInt(3),
                rows.getLong(4),
                rows.getString(5),
                rows.getInt(6),
                false,
                rows.getString(8));
        return new DepositSource(bagBefore, rows.getInt(9), rows.getString(10), rows.getDouble(11));
      }
    }
  }

  private static BankItem depositIntoSlot(
      Connection connection,
      long owner,
      int toCategory,
      int toPage,
      int toSlot,
      int count,
      BankItem existing,
      DepositSource deposit)
      throws SQLException {
    FeatureDb.InvRow bagBefore = deposit.bag();
    int enh = deposit.enhancement();
    if (existing == null) {
      EconomyTransaction.change(
          connection,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
              + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
          owner,
          toCategory,
          toPage,
          toSlot,
          bagBefore.itemRowId(),
          bagBefore.itemId(),
          count,
          enh,
          deposit.grade(),
          deposit.durability(),
          bagBefore.optionChoice());
      return findSlot(connection, owner, toCategory, toPage, toSlot);
    } else if (existing.itemId().equals(bagBefore.itemId())
        && existing.enhanceLevel() == 0
        && enh == 0) {
      int merged = Math.addExact(existing.stackCount(), count);
      EconomyTransaction.change(
          connection, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", merged, existing.id());
      return findSlot(connection, owner, toCategory, toPage, toSlot);
    } else {
      throw new IllegalArgumentException("Destination bank slot occupied");
    }
  }

  private static FeatureDb.InvRow debitBag(
      Connection connection, long characterId, int count, FeatureDb.InvRow bagBefore)
      throws SQLException {
    FeatureDb.InvRow bagAfter = null;
    if (count == bagBefore.count()) {
      EconomyTransaction.change(
          connection,
          "DELETE FROM character_inventory WHERE id=? AND character_id=?",
          bagBefore.id(),
          characterId);
    } else {
      int left = bagBefore.count() - count;
      EconomyTransaction.change(
          connection,
          "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?",
          left,
          bagBefore.id(),
          characterId);
      bagAfter =
          new FeatureDb.InvRow(
              bagBefore.id(),
              bagBefore.slot(),
              bagBefore.tab(),
              bagBefore.itemRowId(),
              bagBefore.itemId(),
              left,
              false,
              bagBefore.optionChoice());
    }
    return bagAfter;
  }

  private static FeatureDb.InvRow readDestinationBag(
      Connection connection, long characterId, int toTab, int toSlot) throws SQLException {
    // Check destination bag slot
    FeatureDb.InvRow destExisting = null;
    try (var findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,COALESCE(option_choice,'') "
                + "FROM character_inventory WHERE character_id=? AND equipped=0 "
                + "AND tab=? AND slot_index=?")) {
      findCharacterInventory.setLong(1, characterId);
      findCharacterInventory.setInt(2, toTab);
      findCharacterInventory.setInt(3, toSlot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (rows.next()) {
          destExisting =
              new FeatureDb.InvRow(
                  rows.getLong(1),
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getLong(4),
                  rows.getString(5),
                  rows.getInt(6),
                  false,
                  rows.getString(8));
        }
      }
    }
    return destExisting;
  }

  private static FeatureDb.InvRow creditBag(
      Connection connection,
      long characterId,
      BankItem src,
      FeatureDb.InvRow destExisting,
      int toTab,
      int toSlot,
      int count)
      throws SQLException {
    if (destExisting == null) {
      return insertWithdrawnItem(connection, characterId, src, toTab, toSlot, count);
    } else if (destExisting.itemId().equals(src.itemId()) && src.enhanceLevel() == 0) {
      int merged = Math.addExact(destExisting.count(), count);
      EconomyTransaction.change(
          connection,
          "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?",
          merged,
          destExisting.id(),
          characterId);
      return new FeatureDb.InvRow(
          destExisting.id(),
          toSlot,
          toTab,
          destExisting.itemRowId(),
          destExisting.itemId(),
          merged,
          false,
          destExisting.optionChoice());
    } else {
      throw new IllegalArgumentException("Destination bag slot occupied");
    }
  }

  private static FeatureDb.InvRow insertWithdrawnItem(
      Connection connection, long characterId, BankItem src, int toTab, int toSlot, int count)
      throws SQLException {
    EconomyTransaction.change(
        connection,
        "INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,?,?,0,?,?,?,?)",
        characterId,
        src.itemRowId(),
        src.itemId(),
        toTab,
        toSlot,
        count,
        src.enhanceLevel(),
        src.grade(),
        src.durability(),
        src.optionChoice());
    try (var currentFindCharacterInventory =
        connection.prepareStatement(
            "SELECT id FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?")) {
      currentFindCharacterInventory.setLong(1, characterId);
      currentFindCharacterInventory.setInt(2, toTab);
      currentFindCharacterInventory.setInt(3, toSlot);
      try (var currentRows = currentFindCharacterInventory.executeQuery()) {
        currentRows.next();
        return new FeatureDb.InvRow(
            currentRows.getLong(1),
            toSlot,
            toTab,
            src.itemRowId(),
            src.itemId(),
            count,
            false,
            src.optionChoice());
      }
    }
  }

  private static MoveResult moveToEmptySlot(
      Connection connection,
      BankItem src,
      int count,
      long fromOwner,
      int fromCat,
      int fromPage,
      int fromSlot,
      long toOwner,
      int toCat,
      int toPage,
      int toSlot)
      throws SQLException {
    if (count == src.stackCount()) {
      EconomyTransaction.change(
          connection,
          "UPDATE p8_bank_item SET owner_id=?,category=?,page=?,slot=? WHERE id=?",
          toOwner,
          toCat,
          toPage,
          toSlot,
          src.id());
      return new MoveResult(src, null, null, findSlot(connection, toOwner, toCat, toPage, toSlot));
    }
    EconomyTransaction.change(
        connection,
        "UPDATE p8_bank_item SET stack_count=? WHERE id=?",
        src.stackCount() - count,
        src.id());
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        toOwner,
        toCat,
        toPage,
        toSlot,
        src.itemRowId(),
        src.itemId(),
        count,
        src.enhanceLevel(),
        src.grade(),
        src.durability(),
        src.optionChoice());
    return new MoveResult(
        src,
        findSlot(connection, fromOwner, fromCat, fromPage, fromSlot),
        null,
        findSlot(connection, toOwner, toCat, toPage, toSlot));
  }

  private static MoveResult swapBankSlots(
      Connection connection,
      BankItem src,
      BankItem dst,
      int count,
      long fromOwner,
      int fromCat,
      int fromPage,
      int fromSlot,
      long toOwner,
      int toCat,
      int toPage,
      int toSlot)
      throws SQLException {
    // Swap full slots cleanly via temporary slot=-1 (impossible due to CHECK, so
    // delete+reinsert inside transaction)
    if (count != src.stackCount()) {
      throw new IllegalArgumentException("Partial swap unsupported");
    }

    EconomyTransaction.change(
        connection, "DELETE FROM p8_bank_item WHERE id IN (?,?)", src.id(), dst.id());
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        toOwner,
        toCat,
        toPage,
        toSlot,
        src.itemRowId(),
        src.itemId(),
        src.stackCount(),
        src.enhanceLevel(),
        src.grade(),
        src.durability(),
        src.optionChoice());
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        fromOwner,
        fromCat,
        fromPage,
        fromSlot,
        dst.itemRowId(),
        dst.itemId(),
        dst.stackCount(),
        dst.enhanceLevel(),
        dst.grade(),
        dst.durability(),
        dst.optionChoice());
    return new MoveResult(
        src,
        findSlot(connection, fromOwner, fromCat, fromPage, fromSlot),
        dst,
        findSlot(connection, toOwner, toCat, toPage, toSlot));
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

  private static void compactSlot(Connection connection, long owner, int category, BankItem item, int nextSlot)
      throws SQLException {
    int moved = EconomyTransaction.change(
        connection,
        "UPDATE p8_bank_item SET slot=? WHERE id=? AND owner_id=? AND category=? AND page=? AND slot=?",
        nextSlot, item.id(), owner, category, item.page(), item.slot());
    if (moved != 1) {
      throw new SQLException("Warehouse rearrangement did not move exactly one item");
    }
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
