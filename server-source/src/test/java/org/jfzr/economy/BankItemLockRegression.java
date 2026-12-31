// 【模块职责】用隔离 SQLite 库对抗验证仓库锁拦截、swapBankSlots 锁主键迁移与过期/缺表兼容。
// 【上游入口与下游输出】直接调用 BankService 与 BankItemTransfers，核对锁定拒绝、换槽保锁与回滚不变式。
// 【线程模型与不变量】每个子用例使用独立临时库；活跃锁不可取出/销毁/移仓/合并，换槽零孤儿锁且新主键保持锁定。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 BankService 或 BankItemTransfers 锁逻辑后运行本回归确认全部断言通过。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.protocol.InventoryItemBusiness;

public final class BankItemLockRegression {
  private static final long ACCOUNT_ID = 101L;
  private static final long CHAR_ID = 1L;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int EQUIP_TAB = 0;
  private static final int CONSUME_TAB = 2;

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private BankItemLockRegression() {}

  public static void main(String[] args) throws Exception {
    Path work =
        args.length > 0
            ? Files.createDirectories(Path.of(args[0]).toAbsolutePath().normalize())
            : Files.createTempDirectory("bank-item-lock-reg-");
    boolean ownTemp = args.length == 0;
    try {
      verifyActiveLockBlocksAllMutations(work.resolve("active-lock.db"));
      verifySwapBankSlotsMigratesLocksAtomically(work.resolve("swap-lock.db"));
      verifyExpiredLockPermitsOperations(work.resolve("expired-lock.db"));
      verifyMissingLockTableCompatibility(work.resolve("no-lock-table.db"));
      System.out.println(
          "BANK_ITEM_LOCK_REGRESSION PASS active_lock_blocked=true "
              + "swap_lock_migrated=true expired_lock_unblocked=true missing_table_compat=true");
    } finally {
      if (ownTemp) {
        deleteTree(work);
      }
    }
  }

  private static void verifyActiveLockBlocksAllMutations(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db, true);
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.initialize(CHAR_ID, SHARED_CAT);

      long lockedEquipId =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 20L, "Weapon_01", 1, "MIDDLE", 100.0);
      long lockedPotionId =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 30L, "Potion_01", 5, "COMMON", 0.0);
      insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 2, 20L, "Weapon_01", 1, "MIDDLE", 100.0);
      insertBagItem(db, CHAR_ID, CONSUME_TAB, 0, 30L, "Potion_01", 3, "COMMON", 0.0);

      long futureMs = System.currentTimeMillis() + 3_600_000L;
      insertLock(db, lockedEquipId, CHAR_ID, PERSONAL_CAT, futureMs);
      insertLock(db, lockedPotionId, CHAR_ID, PERSONAL_CAT, futureMs);

      try (Connection conn = db.open()) {
        require(BankItemTransfers.isBankItemLocked(conn, lockedEquipId), "equip should be locked");
        require(BankItemTransfers.isBankItemLocked(conn, lockedPotionId), "potion should be locked");
      }

      // Direct takeItem (full & partial), removeItem (full & partial), moveItem (empty/swap/cross), putItem merge
      expectIllegalArg("full takeItem on locked equip",
          () -> bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, EQUIP_TAB, 1));
      expectIllegalArg("partial takeItem on locked potion",
          () -> bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 2, CONSUME_TAB, 1));
      expectIllegalArg("full removeItem on locked equip",
          () -> bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1));
      expectIllegalArg("partial removeItem on locked potion",
          () -> bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 2));
      expectIllegalArg("same-category moveItem to empty slot",
          () -> bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, PERSONAL_CAT, 0, 5));
      expectIllegalArg("same-category moveItem swap with locked target",
          () -> bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 2, 1, PERSONAL_CAT, 0, 0));
      expectIllegalArg("cross-category moveItem to shared bank",
          () -> bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, SHARED_CAT, 0, 0));
      expectIllegalArg("putItem merge onto locked stack",
          () -> bank.putItem(CHAR_ID, CONSUME_TAB, 0, 2, PERSONAL_CAT, 0, 1));

      require(queryLong(db, "SELECT stack_count FROM p8_bank_item WHERE id=" + lockedEquipId) == 1L,
          "locked equip untouched");
      require(queryLong(db, "SELECT stack_count FROM p8_bank_item WHERE id=" + lockedPotionId) == 5L,
          "locked potion stack untouched");
      require(queryLong(db, "SELECT stack_count FROM character_inventory WHERE tab=2 AND slot_index=0") == 3L,
          "bag potion stack untouched after rejected merge");
    }
  }

  private static void verifySwapBankSlotsMigratesLocksAtomically(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db, true);
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);

      long lockedId =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 20L, "Weapon_01", 1, "MIDDLE", 100.0);
      long plainId =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 21L, "Helm_01", 1, "MIDDLE", 100.0);
      long futureMs1 = System.currentTimeMillis() + 3_600_000L;
      insertLock(db, lockedId, CHAR_ID, PERSONAL_CAT, futureMs1);

      BankService.MoveResult singleSwap =
          runSwapInTx(db, CHAR_ID, PERSONAL_CAT, 0, 0, 1);
      long newLockedId = singleSwap.toAfter().id();
      long newPlainId = singleSwap.fromAfter().id();
      require(newLockedId != lockedId && newPlainId != plainId,
          "swapBankSlots must rotate bank item primary keys");

      try (Connection conn = db.open()) {
        require(!BankItemTransfers.isBankItemLocked(conn, lockedId), "old id must not stay locked");
        require(BankItemTransfers.isBankItemLocked(conn, newLockedId), "new id must inherit lock");
        require(!BankItemTransfers.isBankItemLocked(conn, newPlainId), "plain item must stay unlocked");
      }
      require(countOrphanLocks(db) == 0L, "zero orphan locks after single-locked swap");
      require(queryLong(db, "SELECT unlock_at_ms FROM p12_bank_item_lock WHERE bank_item_id=" + newLockedId)
          == futureMs1, "unlock_at_ms preserved after single-locked swap");

      // Subsequent takeItem/removeItem on the new slot (slot 1) must still be rejected
      expectIllegalArg("takeItem rejected after swapBankSlots key rotation",
          () -> bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1, EQUIP_TAB, 1));
      expectIllegalArg("removeItem rejected after swapBankSlots key rotation",
          () -> bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1));

      // Dual-locked swap preserves both distinct lock timestamps without orphan rows
      long futureMs2 = futureMs1 + 7_200_000L;
      insertLock(db, newPlainId, CHAR_ID, PERSONAL_CAT, futureMs2);
      BankService.MoveResult dualSwap =
          runSwapInTx(db, CHAR_ID, PERSONAL_CAT, 0, 0, 1);
      long afterSlot1Id = dualSwap.toAfter().id();
      long afterSlot0Id = dualSwap.fromAfter().id();
      require(countOrphanLocks(db) == 0L, "zero orphan locks after dual-locked swap");
      require(queryLong(db, "SELECT unlock_at_ms FROM p12_bank_item_lock WHERE bank_item_id=" + afterSlot1Id)
          == futureMs2, "dual swap target lock migrated");
      require(queryLong(db, "SELECT unlock_at_ms FROM p12_bank_item_lock WHERE bank_item_id=" + afterSlot0Id)
          == futureMs1, "dual swap source lock migrated");
    }
  }

  private static void verifyExpiredLockPermitsOperations(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db, true);
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.initialize(CHAR_ID, SHARED_CAT);

      long expiredEquipId =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 20L, "Weapon_01", 1, "MIDDLE", 100.0);
      long expiredPotionId =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 30L, "Potion_01", 4, "COMMON", 0.0);
      insertBagItem(db, CHAR_ID, CONSUME_TAB, 0, 30L, "Potion_01", 2, "COMMON", 0.0);

      long pastMs = System.currentTimeMillis() - 60_000L;
      insertLock(db, expiredEquipId, CHAR_ID, PERSONAL_CAT, pastMs);
      insertLock(db, expiredPotionId, CHAR_ID, PERSONAL_CAT, pastMs);

      try (Connection conn = db.open()) {
        require(!BankItemTransfers.isBankItemLocked(conn, expiredEquipId), "expired lock not active");
      }

      // Merge onto expired-lock stack succeeds
      var dep = bank.putItem(CHAR_ID, CONSUME_TAB, 0, 2, PERSONAL_CAT, 0, 1);
      require(dep.bankAfter().stackCount() == 6, "merge onto expired-lock slot should succeed");

      // Move expired-lock equip to shared bank and withdraw succeeds with 0 orphan locks
      bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, SHARED_CAT, 0, 0);
      require(countOrphanLocks(db) == 0L, "no orphan locks after moving expired-lock item");
      var wd = bank.takeItem(CHAR_ID, SHARED_CAT, 0, 0, 1, EQUIP_TAB, 1);
      require(wd.bankAfter() == null && wd.bagAfter().count() == 1, "expired item withdraw succeeds");
      bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 6);
      require(queryLong(db, "SELECT COUNT(*) FROM p12_bank_item_lock") == 0L,
          "all expired lock rows cleaned up");
    }
  }

  private static void verifyMissingLockTableCompatibility(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db, false);
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);

      long itemA =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 20L, "Weapon_01", 1, "MIDDLE", 100.0);
      insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 21L, "Helm_01", 1, "MIDDLE", 100.0);
      insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 2, 30L, "Potion_01", 3, "COMMON", 0.0);
      insertBagItem(db, CHAR_ID, CONSUME_TAB, 0, 30L, "Potion_01", 2, "COMMON", 0.0);

      try (Connection conn = db.open()) {
        require(!BankItemTransfers.isBankItemLocked(conn, itemA),
            "isBankItemLocked must return false when table missing");
      }

      bank.putItem(CHAR_ID, CONSUME_TAB, 0, 2, PERSONAL_CAT, 0, 2);
      bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, PERSONAL_CAT, 0, 1);
      var wd = bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1, EQUIP_TAB, 1);
      require(wd.bankAfter() == null && wd.bagAfter().count() == 1,
          "withdraw without lock table must succeed");
      bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1);
      require(queryLong(db, "SELECT COUNT(*) FROM p8_bank_item") == 1L,
          "only merged potion remains in bank");
    }
  }

  private static BankService.MoveResult runSwapInTx(
      Database db, long ownerId, int category, int page, int fromSlot, int toSlot)
      throws Exception {
    return EconomyTransaction.write(
        db,
        conn -> {
          var from = new BankItemTransfers.Address(ownerId, category, page, fromSlot);
          var to = new BankItemTransfers.Address(ownerId, category, page, toSlot);
          BankService.BankItem source = from.read(conn);
          BankService.BankItem target = to.read(conn);
          return BankItemTransfers.swapBankSlots(conn, from, to, source, target, source.stackCount());
        });
  }

  private static void seedSchema(Database db, boolean createLockTable) throws Exception {
    db.applySchema();
    exec(db, "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, BaseStatusId TEXT DEFAULT 'STR')");
    exec(db, "INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) VALUES(1, '1', 'WARRIOR', 'STR')");
    exec(db, "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'Alice','x')");
    exec(db,
        "INSERT OR IGNORE INTO game_character(id,account_id,name,class_id,level,exp,gold,dia,slot_index) "
            + "VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",'Alice',1,60,0,10000,100,0)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, "
            + "InventoryTab TEXT DEFAULT 'NORMAL', BindType TEXT DEFAULT 'NONE', "
            + "MaxStackCount INTEGER DEFAULT 1, ItemLevel INTEGER DEFAULT 60, "
            + "Grade TEXT DEFAULT 'MIDDLE', EquipInfo_EquipPart TEXT, "
            + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_BaseStatusId TEXT DEFAULT '', "
            + "src_file TEXT DEFAULT 'Item.xml', EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT DEFAULT '', "
            + "item_level INTEGER DEFAULT 60, grade TEXT DEFAULT 'MIDDLE', "
            + "attack_power REAL DEFAULT 0, src_file TEXT DEFAULT 'Item.xml')");
    exec(db, "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
    exec(db, "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
    exec(db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
            + "grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 100.0, "
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "expire_time TEXT, option_choice TEXT NOT NULL DEFAULT '')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,InventoryTab,BindType,MaxStackCount,Grade,EquipInfo_EquipPart) VALUES(20,'Weapon_01','NORMAL','NONE',1,'MIDDLE','WEAPON')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,InventoryTab,BindType,MaxStackCount,Grade,EquipInfo_EquipPart) VALUES(21,'Helm_01','NORMAL','NONE',1,'MIDDLE','HEAD')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,InventoryTab,BindType,MaxStackCount,Grade,EquipInfo_EquipPart) VALUES(30,'Potion_01','CONSUME','NONE',20,'COMMON','')");
    if (createLockTable) {
      try (Connection conn = db.open()) {
        InventoryActionDao.ensureBankItemLockSchema(conn);
      }
    }
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
  }

  private static long insertBankItem(
      Database db,
      long ownerId,
      int category,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int count,
      String grade,
      double durability)
      throws Exception {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice,is_bound) VALUES(?,?,?,?,?,?,?,0,?,?,'',0)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, count);
      ps.setString(8, grade);
      ps.setDouble(9, durability);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        require(keys.next(), "generated bank_item id missing");
        return keys.getLong(1);
      }
    }
  }

  private static void insertBagItem(
      Database db,
      long charId,
      int tab,
      int slot,
      long itemRowId,
      String itemId,
      int count,
      String grade,
      double durability)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,"
            + "item_row_id,item_id,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,0,0,?,?,'')";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      ps.setInt(4, slot);
      ps.setLong(5, 5000L + slot);
      ps.setLong(6, itemRowId);
      ps.setString(7, itemId);
      ps.setInt(8, count);
      ps.setString(9, grade);
      ps.setDouble(10, durability);
      ps.executeUpdate();
    }
  }

  private static void insertLock(
      Database db, long bankItemId, long ownerId, int category, long unlockAtMs) throws Exception {
    String sql =
        "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) VALUES(?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, bankItemId);
      ps.setLong(2, ownerId);
      ps.setInt(3, category);
      ps.setLong(4, unlockAtMs);
      ps.executeUpdate();
    }
  }

  private static long countOrphanLocks(Database db) throws Exception {
    return queryLong(
        db,
        "SELECT COUNT(*) FROM p12_bank_item_lock "
            + "WHERE bank_item_id NOT IN (SELECT id FROM p8_bank_item)");
  }

  private static void expectIllegalArg(String label, ThrowingAction action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + ": expected IllegalArgumentException, got " + unexpected, unexpected);
    }
    throw new AssertionError(label + ": expected IllegalArgumentException but succeeded");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
