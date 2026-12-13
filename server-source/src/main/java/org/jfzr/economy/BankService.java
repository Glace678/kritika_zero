package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

/**
 * Atomic SQLite persistence for native BankSystem (personal character bank & shared account bank).
 * Tables are lazily created with CREATE TABLE IF NOT EXISTS so existing databases migrate seamlessly.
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
        String optionChoice
    ) {}

    public record BankState(int category, long gold, int capacity, int totalItems) {}
    public record GoldTransfer(long walletGold, long bankGold) {}
    public record DepositResult(FeatureDb.InvRow bagBefore, FeatureDb.InvRow bagAfter, BankItem bankBefore, BankItem bankAfter) {}
    public record WithdrawResult(BankItem bankBefore, BankItem bankAfter, FeatureDb.InvRow bagAfter, int bagTab, int bagSlot) {}
    public record MoveResult(BankItem fromBefore, BankItem fromAfter, BankItem toBefore, BankItem toAfter) {}

    private final Database db;

    public BankService(Database db) {
        this.db = db;
    }

    private static void ensureSchema(Connection c) throws SQLException {
        try (var st = c.createStatement()) {
            st.execute("""
                CREATE TABLE IF NOT EXISTS p8_bank_account (
                    owner_id INTEGER NOT NULL,
                    category INTEGER NOT NULL,
                    gold INTEGER NOT NULL DEFAULT 0 CHECK(gold >= 0),
                    capacity INTEGER NOT NULL DEFAULT 48 CHECK(capacity BETWEEN 48 AND 288),
                    PRIMARY KEY (owner_id, category)
                )
                """);
            st.execute("""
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
    private static long ownerKey(Connection c, long characterId, int category) throws SQLException {
        if (category < 0 || category > 4) throw new IllegalArgumentException("Invalid BankCategory: " + category);
        if (category == 0) return characterId;
        try (var q = c.prepareStatement("SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL")) {
            q.setLong(1, characterId);
            try (var r = q.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("Unknown character");
                return r.getLong(1);
            }
        }
    }

    private static BankState loadOrInit(Connection c, long ownerId, int category) throws SQLException {
        EconomyTransaction.change(c,
            "INSERT INTO p8_bank_account(owner_id,category,gold,capacity) VALUES(?,?,0,?) ON CONFLICT(owner_id,category) DO NOTHING",
            ownerId, category, DEFAULT_CAPACITY);
        long gold = 0;
        int cap = DEFAULT_CAPACITY;
        try (var q = c.prepareStatement("SELECT gold,capacity FROM p8_bank_account WHERE owner_id=? AND category=?")) {
            q.setLong(1, ownerId);
            q.setInt(2, category);
            try (var r = q.executeQuery()) {
                if (r.next()) {
                    gold = r.getLong(1);
                    cap = r.getInt(2);
                }
            }
        }
        int total = 0;
        try (var q = c.prepareStatement("SELECT COUNT(*) FROM p8_bank_item WHERE owner_id=? AND category=?")) {
            q.setLong(1, ownerId);
            q.setInt(2, category);
            try (var r = q.executeQuery()) {
                if (r.next()) total = r.getInt(1);
            }
        }
        return new BankState(category, gold, cap, total);
    }

    public BankState initialize(long characterId, int category) throws Exception {
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, category);
            return loadOrInit(c, owner, category);
        });
    }

    public List<BankItem> pageItems(long characterId, int category, int page) throws Exception {
        if (page < 0 || page >= MAX_CAPACITY / SLOTS_PER_PAGE) throw new IllegalArgumentException("Invalid bank page");
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, category);
            loadOrInit(c, owner, category);
            return readPage(c, owner, category, page);
        });
    }

    private static List<BankItem> readPage(Connection c, long ownerId, int category, int page) throws SQLException {
        var out = new ArrayList<BankItem>();
        try (var q = c.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? ORDER BY slot")) {
            q.setLong(1, ownerId);
            q.setInt(2, category);
            q.setInt(3, page);
            try (var r = q.executeQuery()) {
                while (r.next()) out.add(row(r));
            }
        }
        return List.copyOf(out);
    }

    private static BankItem findSlot(Connection c, long ownerId, int category, int page, int slot) throws SQLException {
        try (var q = c.prepareStatement(
            "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice "
                + "FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? AND slot=?")) {
            q.setLong(1, ownerId);
            q.setInt(2, category);
            q.setInt(3, page);
            q.setInt(4, slot);
            try (var r = q.executeQuery()) {
                return r.next() ? row(r) : null;
            }
        }
    }

    private static BankItem row(java.sql.ResultSet r) throws SQLException {
        return new BankItem(
            r.getLong(1), r.getInt(2), r.getInt(3), r.getLong(4), r.getString(5),
            r.getInt(6), r.getInt(7), r.getString(8), r.getDouble(9), r.getString(10));
    }

    public GoldTransfer putGold(long characterId, int category, long amount) throws Exception {
        if (amount <= 0) throw new IllegalArgumentException("Invalid gold deposit");
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, category);
            var st = loadOrInit(c, owner, category);
            long nextBank = Math.addExact(st.gold(), amount);
            long nextWallet = EconomyTransaction.gold(c, characterId, -amount);
            EconomyTransaction.change(c, "UPDATE p8_bank_account SET gold=? WHERE owner_id=? AND category=?", nextBank, owner, category);
            return new GoldTransfer(nextWallet, nextBank);
        });
    }

    public GoldTransfer takeGold(long characterId, int category, long amount) throws Exception {
        if (amount <= 0) throw new IllegalArgumentException("Invalid gold withdrawal");
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, category);
            var st = loadOrInit(c, owner, category);
            if (st.gold() < amount) throw new IllegalArgumentException("Insufficient bank gold");
            long nextBank = st.gold() - amount;
            long nextWallet = EconomyTransaction.gold(c, characterId, amount);
            EconomyTransaction.change(c, "UPDATE p8_bank_account SET gold=? WHERE owner_id=? AND category=?", nextBank, owner, category);
            return new GoldTransfer(nextWallet, nextBank);
        });
    }

    public DepositResult putItem(long characterId, int fromTab, int fromSlot, int count, int toCategory, int toPage, int toSlot) throws Exception {
        if (fromTab < 0 || fromSlot < 0 || count <= 0 || toPage < 0 || toSlot < 0 || toSlot >= SLOTS_PER_PAGE) {
            throw new IllegalArgumentException("Invalid deposit coordinates");
        }
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, toCategory);
            var st = loadOrInit(c, owner, toCategory);
            int globalSlot = toPage * SLOTS_PER_PAGE + toSlot;
            if (globalSlot >= st.capacity()) throw new IllegalArgumentException("Bank slot exceeds capacity");
            FeatureDb.InvRow bagBefore;
            int enh;
            String grade;
            double dur;
            try (var q = c.prepareStatement(
                "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,COALESCE(option_choice,''),"
                    + "COALESCE(enhance_level,0),COALESCE(grade,''),COALESCE(durability,0) "
                    + "FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?")) {
                q.setLong(1, characterId);
                q.setInt(2, fromTab);
                q.setInt(3, fromSlot);
                try (var r = q.executeQuery()) {
                    if (!r.next()) throw new IllegalArgumentException("Bag item not found");
                    bagBefore = new FeatureDb.InvRow(r.getLong(1), r.getInt(2), r.getInt(3), r.getLong(4), r.getString(5), r.getInt(6), false, r.getString(8));
                    enh = r.getInt(9);
                    grade = r.getString(10);
                    dur = r.getDouble(11);
                }
            }
            if (count > bagBefore.count()) throw new IllegalArgumentException("Deposit count exceeds stack");
            BankItem existing = findSlot(c, owner, toCategory, toPage, toSlot);
            BankItem afterBank;
            if (existing == null) {
                EconomyTransaction.change(c,
                    "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    owner, toCategory, toPage, toSlot, bagBefore.itemRowId(), bagBefore.itemId(), count, enh, grade, dur, bagBefore.optionChoice());
                afterBank = findSlot(c, owner, toCategory, toPage, toSlot);
            } else if (existing.itemId().equals(bagBefore.itemId()) && existing.enhanceLevel() == 0 && enh == 0) {
                int merged = Math.addExact(existing.stackCount(), count);
                EconomyTransaction.change(c, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", merged, existing.id());
                afterBank = findSlot(c, owner, toCategory, toPage, toSlot);
            } else {
                throw new IllegalArgumentException("Destination bank slot occupied");
            }
            FeatureDb.InvRow bagAfter = null;
            if (count == bagBefore.count()) {
                EconomyTransaction.change(c, "DELETE FROM character_inventory WHERE id=? AND character_id=?", bagBefore.id(), characterId);
            } else {
                int left = bagBefore.count() - count;
                EconomyTransaction.change(c, "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?", left, bagBefore.id(), characterId);
                bagAfter = new FeatureDb.InvRow(bagBefore.id(), bagBefore.slot(), bagBefore.tab(), bagBefore.itemRowId(), bagBefore.itemId(), left, false, bagBefore.optionChoice());
            }
            return new DepositResult(bagBefore, bagAfter, existing, afterBank);
        });
    }

    public WithdrawResult takeItem(long characterId, int fromCategory, int fromPage, int fromSlot, int count, int toTab, int toSlot) throws Exception {
        if (fromPage < 0 || fromSlot < 0 || fromSlot >= SLOTS_PER_PAGE || count <= 0 || toTab < 0 || toSlot < 0) {
            throw new IllegalArgumentException("Invalid withdrawal coordinates");
        }
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, fromCategory);
            loadOrInit(c, owner, fromCategory);
            BankItem src = findSlot(c, owner, fromCategory, fromPage, fromSlot);
            if (src == null || count > src.stackCount()) throw new IllegalArgumentException("Bank item unavailable");
            // Check destination bag slot
            FeatureDb.InvRow destExisting = null;
            try (var q = c.prepareStatement(
                "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,COALESCE(option_choice,'') "
                    + "FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?")) {
                q.setLong(1, characterId);
                q.setInt(2, toTab);
                q.setInt(3, toSlot);
                try (var r = q.executeQuery()) {
                    if (r.next()) {
                        destExisting = new FeatureDb.InvRow(r.getLong(1), r.getInt(2), r.getInt(3), r.getLong(4), r.getString(5), r.getInt(6), false, r.getString(8));
                    }
                }
            }
            FeatureDb.InvRow bagAfter;
            if (destExisting == null) {
                EconomyTransaction.change(c,
                    "INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) "
                        + "VALUES(?,?,?,?,?,?,0,?,?,?,?)",
                    characterId, src.itemRowId(), src.itemId(), toTab, toSlot, count, src.enhanceLevel(), src.grade(), src.durability(), src.optionChoice());
                try (var q = c.prepareStatement(
                    "SELECT id FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?")) {
                    q.setLong(1, characterId);
                    q.setInt(2, toTab);
                    q.setInt(3, toSlot);
                    try (var r = q.executeQuery()) {
                        r.next();
                        bagAfter = new FeatureDb.InvRow(r.getLong(1), toSlot, toTab, src.itemRowId(), src.itemId(), count, false, src.optionChoice());
                    }
                }
            } else if (destExisting.itemId().equals(src.itemId()) && src.enhanceLevel() == 0) {
                int merged = Math.addExact(destExisting.count(), count);
                EconomyTransaction.change(c, "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?", merged, destExisting.id(), characterId);
                bagAfter = new FeatureDb.InvRow(destExisting.id(), toSlot, toTab, destExisting.itemRowId(), destExisting.itemId(), merged, false, destExisting.optionChoice());
            } else {
                throw new IllegalArgumentException("Destination bag slot occupied");
            }
            BankItem bankAfter = null;
            if (count == src.stackCount()) {
                EconomyTransaction.change(c, "DELETE FROM p8_bank_item WHERE id=?", src.id());
            } else {
                int left = src.stackCount() - count;
                EconomyTransaction.change(c, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", left, src.id());
                bankAfter = findSlot(c, owner, fromCategory, fromPage, fromSlot);
            }
            return new WithdrawResult(src, bankAfter, bagAfter, toTab, toSlot);
        });
    }

    public MoveResult moveItem(long characterId, int fromCat, int fromPage, int fromSlot, int count, int toCat, int toPage, int toSlot) throws Exception {
        if (fromPage < 0 || fromSlot < 0 || fromSlot >= SLOTS_PER_PAGE || toPage < 0 || toSlot < 0 || toSlot >= SLOTS_PER_PAGE || count <= 0) {
            throw new IllegalArgumentException("Invalid bank move");
        }
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long fromOwner = ownerKey(c, characterId, fromCat);
            long toOwner = ownerKey(c, characterId, toCat);
            loadOrInit(c, fromOwner, fromCat);
            var toSt = loadOrInit(c, toOwner, toCat);
            if (toPage * SLOTS_PER_PAGE + toSlot >= toSt.capacity()) throw new IllegalArgumentException("Target bank slot locked");
            BankItem src = findSlot(c, fromOwner, fromCat, fromPage, fromSlot);
            if (src == null || count > src.stackCount()) throw new IllegalArgumentException("Source bank item missing");
            BankItem dst = findSlot(c, toOwner, toCat, toPage, toSlot);
            if (fromCat == toCat && fromPage == toPage && fromSlot == toSlot) {
                return new MoveResult(src, src, src, src);
            }
            if (dst == null) {
                if (count == src.stackCount()) {
                    EconomyTransaction.change(c, "UPDATE p8_bank_item SET owner_id=?,category=?,page=?,slot=? WHERE id=?",
                        toOwner, toCat, toPage, toSlot, src.id());
                    return new MoveResult(src, null, null, findSlot(c, toOwner, toCat, toPage, toSlot));
                }
                EconomyTransaction.change(c, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", src.stackCount() - count, src.id());
                EconomyTransaction.change(c,
                    "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    toOwner, toCat, toPage, toSlot, src.itemRowId(), src.itemId(), count, src.enhanceLevel(), src.grade(), src.durability(), src.optionChoice());
                return new MoveResult(src, findSlot(c, fromOwner, fromCat, fromPage, fromSlot), null, findSlot(c, toOwner, toCat, toPage, toSlot));
            }
            // Swap full slots cleanly via temporary slot=-1 (impossible due to CHECK, so delete+reinsert inside transaction)
            if (count != src.stackCount()) throw new IllegalArgumentException("Partial swap unsupported");
            EconomyTransaction.change(c, "DELETE FROM p8_bank_item WHERE id IN (?,?)", src.id(), dst.id());
            EconomyTransaction.change(c,
                "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                toOwner, toCat, toPage, toSlot, src.itemRowId(), src.itemId(), src.stackCount(), src.enhanceLevel(), src.grade(), src.durability(), src.optionChoice());
            EconomyTransaction.change(c,
                "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                fromOwner, fromCat, fromPage, fromSlot, dst.itemRowId(), dst.itemId(), dst.stackCount(), dst.enhanceLevel(), dst.grade(), dst.durability(), dst.optionChoice());
            return new MoveResult(src, findSlot(c, fromOwner, fromCat, fromPage, fromSlot), dst, findSlot(c, toOwner, toCat, toPage, toSlot));
        });
    }

    public BankItem removeItem(long characterId, int category, int page, int slot, int count) throws Exception {
        if (page < 0 || slot < 0 || slot >= SLOTS_PER_PAGE || count <= 0) throw new IllegalArgumentException("Invalid bank remove");
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, category);
            BankItem src = findSlot(c, owner, category, page, slot);
            if (src == null || count > src.stackCount()) throw new IllegalArgumentException("Bank item missing");
            if (count == src.stackCount()) {
                EconomyTransaction.change(c, "DELETE FROM p8_bank_item WHERE id=?", src.id());
                return null;
            }
            EconomyTransaction.change(c, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", src.stackCount() - count, src.id());
            return findSlot(c, owner, category, page, slot);
        });
    }

    public List<BankItem> rearrangePage(long characterId, int category, int page) throws Exception {
        if (page < 0 || page >= MAX_CAPACITY / SLOTS_PER_PAGE) throw new IllegalArgumentException("Invalid bank page");
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, category);
            var existing = readPage(c, owner, category, page);
            EconomyTransaction.change(c, "DELETE FROM p8_bank_item WHERE owner_id=? AND category=? AND page=?", owner, category, page);
            int nextSlot = 0;
            for (var it : existing) {
                EconomyTransaction.change(c,
                    "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    owner, category, page, nextSlot++, it.itemRowId(), it.itemId(), it.stackCount(), it.enhanceLevel(), it.grade(), it.durability(), it.optionChoice());
            }
            return readPage(c, owner, category, page);
        });
    }

    public BankState expand(long characterId, int category) throws Exception {
        return EconomyTransaction.write(db, c -> {
            ensureSchema(c);
            long owner = ownerKey(c, characterId, category);
            var st = loadOrInit(c, owner, category);
            if (st.capacity() >= MAX_CAPACITY) throw new IllegalArgumentException("Bank already at max capacity");
            EconomyTransaction.gold(c, characterId, -EXPAND_GOLD_COST);
            int nextCap = Math.min(MAX_CAPACITY, st.capacity() + EXPAND_STEP);
            EconomyTransaction.change(c, "UPDATE p8_bank_account SET capacity=? WHERE owner_id=? AND category=?", nextCap, owner, category);
            return new BankState(category, st.gold(), nextCap, st.totalItems());
        });
    }
}
