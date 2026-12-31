// 【模块职责】实弹回归验证 L079 金库物品锁绕过（Probe B）与防线胶囊拦截、迁移、清理闭环。
// 【上游入口与下游输出】直接驱动真实 SQLite 库、BankService 与 L079_BankItemLockGuard，核对行级状态。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库，验证未过期锁 100% 拒绝、换槽 0 孤儿锁与过期锁自清。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改锁守卫或银行槽位逻辑后运行本类并确认全部断言通过。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.redteam.guards.L079_BankItemLockGuard;

public final class L079_BankItemLockGuardTest {
  private static final long ACCOUNT_ID = 10L;
  private static final long CHAR_ID = 101L;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int BAG_TAB = 3;
  private static final long NOW_MS = 1_700_000_000_000L;
  private static final long FUTURE_UNLOCK_MS = NOW_MS + 86_400_000L;
  private static final long FUTURE_UNLOCK_MS_B = NOW_MS + 172_800_000L;
  private static final long EXPIRED_UNLOCK_MS = NOW_MS - 60_000L;

  @FunctionalInterface
  private interface TxWork {
    void run(Connection conn) throws Exception;
  }

  private L079_BankItemLockGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l079-bank-lock-guard-");
    try {
      verifyProbeBUnwiredBypass(work.resolve("probe-b.db"));
      verifyGuardedUnexpiredLockRejectsOperations(work.resolve("guarded-reject.db"));
      verifyGuardedSameContainerSwapMigratesLocks(work.resolve("guarded-swap.db"));
      verifyExpiredLockAutoCleanedAndWithdrawable(work.resolve("expired-lock.db"));
      verifyMissingLockTableCompatibility(work.resolve("no-lock-table.db"));
      System.out.println("PASS: L079_BankItemLockGuardTest (all 5 suites verified)");
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyProbeBUnwiredBypass(Path dbPath) throws Exception {
    try (Database db = openBankDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long idTake = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 1001L, "EQ_Locked_Take", 1);
      long idRemove = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 1002L, "EQ_Locked_Del", 1);
      long idSwapA = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 2, 1003L, "EQ_Locked_SwapA", 1);
      insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 3, 1004L, "EQ_Plain_SwapB", 1);
      insertLock(db, idTake, CHAR_ID, PERSONAL_CAT, FUTURE_UNLOCK_MS);
      insertLock(db, idRemove, CHAR_ID, PERSONAL_CAT, FUTURE_UNLOCK_MS);
      insertLock(db, idSwapA, CHAR_ID, PERSONAL_CAT, FUTURE_UNLOCK_MS);

      BankService.WithdrawResult takeRes = bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, BAG_TAB, 0);
      boolean takeBypassed = takeRes.bankAfter() == null && takeRes.bagAfter().count() == 1;
      require(takeBypassed, "Probe B: unwired takeItem must reproduce lock bypass");

      BankService.BankItem removeRes = bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1);
      boolean removeBypassed = removeRes == null;
      require(removeBypassed, "Probe B: unwired removeItem must reproduce lock bypass");

      BankService.MoveResult swapRes =
          bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 2, 1, PERSONAL_CAT, 0, 3);
      long oldSwapId = swapRes.fromBefore().id();
      long newSwapId = swapRes.toAfter().id();
      require(oldSwapId == idSwapA && newSwapId != oldSwapId, "Probe B: swap must rotate bank_item id");

      long orphanLocks = countOrphanLocks(db);
      long migratedLocks = countLocksById(db, newSwapId);
      require(orphanLocks == 3L && migratedLocks == 0L,
          "Probe B: expected orphanLocks=3 migratedLocks=0, got " + orphanLocks + "/" + migratedLocks);

      int purgedFirst = runInTxAndReturn(db, L079_BankItemLockGuard::purgeOrphanLocksInTx);
      int purgedSecond = runInTxAndReturn(db, L079_BankItemLockGuard::purgeOrphanLocksInTx);
      require(purgedFirst == 3 && purgedSecond == 0 && countOrphanLocks(db) == 0L,
          "purgeOrphanLocksInTx must remove all 3 orphans idempotently");
      System.out.printf(
          "PASS [1/5]: Probe B reproduced (takeBypassed=%s removeBypassed=%s oldSwapId=%d->newSwapId=%d orphanLocks=%d migratedLocks=%d purged=%d)%n",
          takeBypassed, removeBypassed, oldSwapId, newSwapId, orphanLocks, migratedLocks, purgedFirst);
    }
  }

  private static void verifyGuardedUnexpiredLockRejectsOperations(Path dbPath) throws Exception {
    try (Database db = openBankDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.initialize(CHAR_ID, SHARED_CAT);
      long lockedPersonalId =
          insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 2001L, "EQ_Protected_01", 3);
      long lockedSharedId =
          insertBankItem(db, ACCOUNT_ID, SHARED_CAT, 0, 0, 2002L, "EQ_Shared_Locked", 1);
      insertLock(db, lockedPersonalId, CHAR_ID, PERSONAL_CAT, FUTURE_UNLOCK_MS);
      insertLock(db, lockedSharedId, ACCOUNT_ID, SHARED_CAT, FUTURE_UNLOCK_MS);

      expectLockedRejection(() -> runInTx(db, conn -> {
        L079_BankItemLockGuard.requireNotLockedInTx(
            conn, lockedPersonalId, CHAR_ID, PERSONAL_CAT, NOW_MS);
        execSql(conn, "DELETE FROM p8_bank_item WHERE id = " + lockedPersonalId);
      }), "guarded takeItem");

      expectLockedRejection(() -> runInTx(db, conn -> {
        L079_BankItemLockGuard.requireNotLockedInTx(
            conn, lockedPersonalId, CHAR_ID, PERSONAL_CAT, NOW_MS);
        execSql(conn, "UPDATE p8_bank_item SET stack_count = 1 WHERE id = " + lockedPersonalId);
      }), "guarded removeItem");

      expectLockedRejection(() -> runInTx(db, conn -> {
        L079_BankItemLockGuard.requireNotLockedInTx(
            conn, lockedPersonalId, CHAR_ID, PERSONAL_CAT, NOW_MS);
        execSql(conn, "UPDATE p8_bank_item SET owner_id = " + ACCOUNT_ID
            + ", category = " + SHARED_CAT + ", slot = 1 WHERE id = " + lockedPersonalId);
      }), "guarded cross-container moveItem (source locked)");

      expectLockedRejection(() -> runInTx(db, conn -> {
        L079_BankItemLockGuard.requireNotLockedInTx(
            conn, lockedSharedId, ACCOUNT_ID, SHARED_CAT, NOW_MS);
        execSql(conn, "DELETE FROM p8_bank_item WHERE id = " + lockedSharedId);
      }), "guarded cross-container swap (target locked)");

      require(queryLong(db, "SELECT stack_count FROM p8_bank_item WHERE id=" + lockedPersonalId) == 3L,
          "personal locked item must remain intact");
      require(queryLong(db, "SELECT COUNT(*) FROM p8_bank_item WHERE id=" + lockedSharedId) == 1L,
          "shared locked item must remain intact");
      require(queryLong(db, "SELECT COUNT(*) FROM character_inventory") == 0L,
          "bag must remain untouched");
      require(countLocksById(db, lockedPersonalId) == 1L && countLocksById(db, lockedSharedId) == 1L,
          "both unexpired lock rows must remain preserved");
      System.out.println("PASS [2/5]: guarded takeItem/removeItem/cross-container moveItem 100% rejected");
    }
  }

  private static void verifyGuardedSameContainerSwapMigratesLocks(Path dbPath) throws Exception {
    try (Database db = openBankDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long oldSrc1 = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 3001L, "EQ_Lock_SingleA", 1);
      long oldDst1 = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 3002L, "EQ_Open_SingleB", 1);
      insertLock(db, oldSrc1, CHAR_ID, PERSONAL_CAT, FUTURE_UNLOCK_MS);

      long[] newPair1 = executeGuardedSwapInTx(db, CHAR_ID, PERSONAL_CAT, 0, 0, 1);
      require(newPair1[0] != oldSrc1 && newPair1[1] != oldDst1, "single swap must rotate IDs");
      require(countLocksById(db, oldSrc1) == 0L, "old source lock must be removed");
      require(countOrphanLocks(db) == 0L, "zero orphan locks after single-locked swap");
      require(countLocksById(db, newPair1[0]) == 1L, "new source ID must carry migrated lock");
      require(queryUnlockAt(db, newPair1[0]) == FUTURE_UNLOCK_MS, "unlock_at_ms must stay unchanged");

      long oldSrc2 = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 2, 3003L, "EQ_Lock_DualA", 1);
      long oldDst2 = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 3, 3004L, "EQ_Lock_DualB", 1);
      insertLock(db, oldSrc2, CHAR_ID, PERSONAL_CAT, FUTURE_UNLOCK_MS);
      insertLock(db, oldDst2, CHAR_ID, PERSONAL_CAT, FUTURE_UNLOCK_MS_B);

      long[] newPair2 = executeGuardedSwapInTx(db, CHAR_ID, PERSONAL_CAT, 0, 2, 3);
      require(countOrphanLocks(db) == 0L, "zero orphan locks after dual-locked swap");
      require(countLocksById(db, oldSrc2) == 0L && countLocksById(db, oldDst2) == 0L,
          "both old dual-swap lock rows must be removed");
      require(queryUnlockAt(db, newPair2[0]) == FUTURE_UNLOCK_MS, "dual swap source lock preserved");
      require(queryUnlockAt(db, newPair2[1]) == FUTURE_UNLOCK_MS_B, "dual swap target lock preserved");
      System.out.println("PASS [3/5]: same-container swap lock migration verified (single + dual lock, 0 orphans)");
    }
  }

  private static void verifyExpiredLockAutoCleanedAndWithdrawable(Path dbPath) throws Exception {
    try (Database db = openBankDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long expiredId = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 4001L, "EQ_Expired_01", 1);
      long boundaryId = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 4002L, "EQ_Boundary_02", 1);
      insertLock(db, expiredId, CHAR_ID, PERSONAL_CAT, EXPIRED_UNLOCK_MS);
      insertLock(db, boundaryId, CHAR_ID, PERSONAL_CAT, NOW_MS);

      runInTx(db, conn -> {
        L079_BankItemLockGuard.requireNotLockedInTx(conn, expiredId, CHAR_ID, PERSONAL_CAT, NOW_MS);
        L079_BankItemLockGuard.requireNotLockedInTx(conn, boundaryId, CHAR_ID, PERSONAL_CAT, NOW_MS);
      });
      require(countLocksById(db, expiredId) == 0L, "expired lock row must be auto-cleaned");
      require(countLocksById(db, boundaryId) == 0L, "boundary (unlock_at_ms == nowMs) lock must be cleaned");

      BankService.WithdrawResult w1 = bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, BAG_TAB, 0);
      BankService.WithdrawResult w2 = bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1, BAG_TAB, 1);
      require(w1.bankAfter() == null && w1.bagAfter().count() == 1, "expired item withdraw must succeed");
      require(w2.bankAfter() == null && w2.bagAfter().count() == 1, "boundary item withdraw must succeed");
      System.out.println("PASS [4/5]: expired and boundary locks auto-cleaned without blocking withdrawal");
    }
  }

  private static void verifyMissingLockTableCompatibility(Path dbPath) throws Exception {
    try (Database db = openBankDb(dbPath, false)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long itemId = insertBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 5001L, "EQ_NoLockTable", 1);

      runInTx(db, conn -> {
        L079_BankItemLockGuard.requireNotLockedInTx(conn, itemId, CHAR_ID, PERSONAL_CAT, NOW_MS);
        int migrated = L079_BankItemLockGuard.migrateLockOnSwapInTx(conn, itemId, 99L, 2L, 100L);
        int purged = L079_BankItemLockGuard.purgeOrphanLocksInTx(conn);
        require(migrated == 0 && purged == 0, "missing lock table must return 0 safely");
      });
      System.out.println("PASS [5/5]: missing p12_bank_item_lock table compatibility verified");
    }
  }

  private static long[] executeGuardedSwapInTx(
      Database db, long ownerId, int category, int page, int srcSlot, int dstSlot) throws Exception {
    long[] rotated = new long[2];
    runInTx(db, conn -> {
      long oldSrcId = findItemId(conn, ownerId, category, page, srcSlot);
      long oldDstId = findItemId(conn, ownerId, category, page, dstSlot);
      String srcItem = findItemCode(conn, oldSrcId);
      String dstItem = findItemCode(conn, oldDstId);
      execSql(conn, "DELETE FROM p8_bank_item WHERE id IN (" + oldSrcId + "," + oldDstId + ")");
      long newSrcId = insertBankItemInTx(conn, ownerId, category, page, dstSlot, 3100L, srcItem, 1);
      long newDstId = insertBankItemInTx(conn, ownerId, category, page, srcSlot, 3101L, dstItem, 1);
      L079_BankItemLockGuard.migrateLockOnSwapInTx(conn, oldSrcId, newSrcId, oldDstId, newDstId);
      rotated[0] = newSrcId;
      rotated[1] = newDstId;
    });
    return rotated;
  }

  private static Database openBankDb(Path dbPath, boolean createLockTable) throws Exception {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "gold INTEGER NOT NULL DEFAULT 0, delete_at INTEGER)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "tab INTEGER NOT NULL, slot_key INTEGER NOT NULL DEFAULT 0, "
              + "slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL DEFAULT 0, "
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
              + "equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT '', durability REAL NOT NULL DEFAULT 100.0, "
              + "option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold) VALUES("
              + CHAR_ID + "," + ACCOUNT_ID + ",'L079Hero',100000)");
      if (createLockTable) {
        InventoryActionDao.ensureBankItemLockSchema(conn);
      }
    }
    return db;
  }

  private static long insertBankItem(
      Database db, long ownerId, int category, int page, int slot,
      long itemRowId, String itemId, int stackCount) throws Exception {
    try (Connection conn = db.open()) {
      return insertBankItemInTx(conn, ownerId, category, page, slot, itemRowId, itemId, stackCount);
    }
  }

  private static long insertBankItemInTx(
      Connection conn, long ownerId, int category, int page, int slot,
      long itemRowId, String itemId, int stackCount) throws SQLException {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,0,'RARE',100.0,'')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, stackCount);
      ps.executeUpdate();
    }
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void insertLock(
      Database db, long bankItemId, long ownerId, int category, long unlockAtMs) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) VALUES(?,?,?,?)")) {
      ps.setLong(1, bankItemId);
      ps.setLong(2, ownerId);
      ps.setInt(3, category);
      ps.setLong(4, unlockAtMs);
      ps.executeUpdate();
    }
  }

  private static void runInTx(Database db, TxWork work) throws Exception {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        work.run(conn);
        tx.execute("COMMIT");
      } catch (Exception | Error ex) {
        tx.execute("ROLLBACK");
        throw ex;
      }
    }
  }

  @FunctionalInterface
  private interface TxIntWork {
    int run(Connection conn) throws Exception;
  }

  private static int runInTxAndReturn(Database db, TxIntWork work) throws Exception {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        int result = work.run(conn);
        tx.execute("COMMIT");
        return result;
      } catch (Exception | Error ex) {
        tx.execute("ROLLBACK");
        throw ex;
      }
    }
  }

  private static void expectLockedRejection(RunnableWithEx action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      require("Bank item is locked".equals(expected.getMessage()),
          label + " unexpected message: " + expected.getMessage());
      return;
    }
    throw new AssertionError(label + " must throw IllegalStateException('Bank item is locked')");
  }

  @FunctionalInterface
  private interface RunnableWithEx {
    void run() throws Exception;
  }

  private static long countOrphanLocks(Database db) throws Exception {
    return queryLong(
        db,
        "SELECT COUNT(*) FROM p12_bank_item_lock "
            + "WHERE bank_item_id NOT IN (SELECT id FROM p8_bank_item)");
  }

  private static long countLocksById(Database db, long bankItemId) throws Exception {
    return queryLong(db, "SELECT COUNT(*) FROM p12_bank_item_lock WHERE bank_item_id=" + bankItemId);
  }

  private static long queryUnlockAt(Database db, long bankItemId) throws Exception {
    return queryLong(db, "SELECT unlock_at_ms FROM p12_bank_item_lock WHERE bank_item_id=" + bankItemId);
  }

  private static long findItemId(
      Connection conn, long ownerId, int category, int page, int slot) throws SQLException {
    String sql =
        "SELECT id FROM p8_bank_item WHERE owner_id=? AND category=? AND page=? AND slot=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "bank item missing at slot " + slot);
        return rs.getLong(1);
      }
    }
  }

  private static String findItemCode(Connection conn, long bankItemId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT item_id FROM p8_bank_item WHERE id=?")) {
      ps.setLong(1, bankItemId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "bank item missing id=" + bankItemId);
        return rs.getString(1);
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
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
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
