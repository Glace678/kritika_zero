// 【模块职责】复现 NEW_4_BANK_SWAP_POSSESSION 跨仓反向交换绕过持有上限缺陷，并回归验证 L087_BankSwapPossessionGuard 防线。
// 【上游入口与下游输出】独立驱动 BankService 与 L087_BankSwapPossessionGuard，在隔离临时 SQLite 库上验证正向/反向交换与同物 1 换 1 边界。
// 【线程模型与不变量】含 32 线程并发写锁回归；断言防线保护下角色个人仓与背包总持有量严格不超过 MaxPossessionLimit 且同物 1 换 1 合法放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】接线 BankService.java:L551 前后均可运行本类核对基线绕过与防线回归契约。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.BankService;
import org.jfzr.redteam.guards.L087_BankSwapPossessionGuard;

public final class L087_BankSwapPossessionTest {
  private static final long CHAR_ID = 101L;
  private static final long ACCOUNT_ID = 10L;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final long LIMIT1_ROW_ID = 9001L;
  private static final String LIMIT1_ITEM_ID = "ITEM_LIMIT_1";
  private static final long LIMIT2_ROW_ID = 9002L;
  private static final String LIMIT2_ITEM_ID = "ITEM_LIMIT_2";
  private static final long DUMMY_ROW_ID = 9003L;
  private static final String DUMMY_ITEM_ID = "ITEM_DUMMY_TRADABLE";

  private L087_BankSwapPossessionTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l087-bank-swap-possession-");
    try {
      verifyBaselineReverseSwapBypass(workDir.resolve("baseline_bypass.db"));
      verifyGuardRejectsReverseSwapOverflow(workDir.resolve("guarded_reject.db"));
      verifySameItemLegalSwapAndDeltaBounds(workDir.resolve("same_item_swap.db"));
      verifyConcurrentGuardedReverseSwaps(workDir.resolve("concurrent_32t.db"));
      System.out.println("PASS: L087_BankSwapPossessionTest (all 4 suites passed)");
    } finally {
      deleteTempTree(workDir);
    }
  }

  private static void verifyBaselineReverseSwapBypass(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.initialize(CHAR_ID, SHARED_CAT);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, DUMMY_ROW_ID, DUMMY_ITEM_ID, 1);
      seedBankItem(db, ACCOUNT_ID, SHARED_CAT, 0, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);

      boolean directMoveBlocked = false;
      try {
        bank.moveItem(CHAR_ID, SHARED_CAT, 0, 0, 1, PERSONAL_CAT, 0, 2);
      } catch (IllegalArgumentException expected) {
        directMoveBlocked = expected.getMessage() != null
            && expected.getMessage().contains("max possession limit");
      }
      require(directMoveBlocked, "forward move from shared to personal must be blocked by limit=1");

      bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1, SHARED_CAT, 0, 0);
      long personalLimit1Count = countPersonalBankItem(db, CHAR_ID, LIMIT1_ITEM_ID);
      require(
          personalLimit1Count == 2L,
          "baseline reverse swap should reproduce bypass with personalBankLimit1Count=2, got "
              + personalLimit1Count);
      System.out.printf(
          "PASS [1/4] Baseline NEW_4_BANK_SWAP_POSSESSION reproduced: "
              + "directMoveBlocked=%s reverseSwapSucceeded=true personalBankLimit1Count=%d%n",
          directMoveBlocked, personalLimit1Count);
    }
  }

  private static void verifyGuardRejectsReverseSwapOverflow(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.initialize(CHAR_ID, SHARED_CAT);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, DUMMY_ROW_ID, DUMMY_ITEM_ID, 2);
      seedBankItem(db, ACCOUNT_ID, SHARED_CAT, 0, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);

      try (Connection conn = db.open()) {
        BankService.BankItem dummyPersonal = readBankItem(conn, CHAR_ID, PERSONAL_CAT, 0, 1);
        BankService.BankItem limit1Shared = readBankItem(conn, ACCOUNT_ID, SHARED_CAT, 0, 0);

        assertThrowsIllegalArg(
            () ->
                L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
                    conn, CHAR_ID, dummyPersonal, limit1Shared, 2),
            "reverse swap bringing second LIMIT1 into personal bank must be rejected");
        assertThrowsIllegalArg(
            () ->
                L087_BankSwapPossessionGuard.requireCrossBankMoveWithinPossessionLimit(
                    conn, CHAR_ID, PERSONAL_CAT, SHARED_CAT, dummyPersonal, limit1Shared, 2),
            "bidirectional guard reverse swap must reject overflow");
        assertThrowsIllegalArg(
            () ->
                L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
                    conn, CHAR_ID, dummyPersonal, limit1Shared, 1),
            "partial reverse swap must be rejected");
        L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
            conn, CHAR_ID, dummyPersonal, null, 1);
      }

      // Also verify bag-held item + reverse swap into personal bank is rejected.
      exec(db, "DELETE FROM p8_bank_item WHERE owner_id=" + CHAR_ID + " AND slot=0");
      seedBagItem(db, CHAR_ID, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);
      try (Connection conn = db.open()) {
        BankService.BankItem dummyPersonal = readBankItem(conn, CHAR_ID, PERSONAL_CAT, 0, 1);
        BankService.BankItem limit1Shared = readBankItem(conn, ACCOUNT_ID, SHARED_CAT, 0, 0);
        assertThrowsIllegalArg(
            () ->
                L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
                    conn, CHAR_ID, dummyPersonal, limit1Shared, 2),
            "reverse swap exceeding limit when existing item is in bag must be rejected");
      }
      System.out.println(
          "PASS [2/4] Guard rejects reverse swap overflow (personal bank & bag), blocks partial swap, allows empty-target move");
    }
  }

  private static void verifySameItemLegalSwapAndDeltaBounds(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.initialize(CHAR_ID, SHARED_CAT);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);
      seedBankItem(db, ACCOUNT_ID, SHARED_CAT, 0, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);

      try (Connection conn = db.open()) {
        BankService.BankItem personalLimit1 = readBankItem(conn, CHAR_ID, PERSONAL_CAT, 0, 0);
        BankService.BankItem sharedLimit1 = readBankItem(conn, ACCOUNT_ID, SHARED_CAT, 0, 0);
        L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
            conn, CHAR_ID, personalLimit1, sharedLimit1, 1);
        L087_BankSwapPossessionGuard.requireCrossBankMoveWithinPossessionLimit(
            conn, CHAR_ID, SHARED_CAT, PERSONAL_CAT, sharedLimit1, personalLimit1, 1);
      }
      // Execute the actual 1-for-1 swap and confirm total possession remains strictly 1.
      bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, SHARED_CAT, 0, 0);
      try (Connection conn = db.open()) {
        long total = RewardInventory.totalCount(conn, CHAR_ID, LIMIT1_ITEM_ID);
        require(total == 1L, "1-for-1 same itemId swap must preserve total=1, got " + total);
      }

      // Limit=2 stack delta boundary: personal(1) <-> shared(2) => projected 2 <= 2 (allowed);
      // with bag(1) added => projected 3 > 2 (rejected).
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, LIMIT2_ROW_ID, LIMIT2_ITEM_ID, 1);
      seedBankItem(db, ACCOUNT_ID, SHARED_CAT, 0, 1, LIMIT2_ROW_ID, LIMIT2_ITEM_ID, 2);
      try (Connection conn = db.open()) {
        BankService.BankItem personal1 = readBankItem(conn, CHAR_ID, PERSONAL_CAT, 0, 1);
        BankService.BankItem shared2 = readBankItem(conn, ACCOUNT_ID, SHARED_CAT, 0, 1);
        L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
            conn, CHAR_ID, personal1, shared2, 1);
      }
      seedBagItem(db, CHAR_ID, 1, LIMIT2_ROW_ID, LIMIT2_ITEM_ID, 1);
      try (Connection conn = db.open()) {
        BankService.BankItem personal1 = readBankItem(conn, CHAR_ID, PERSONAL_CAT, 0, 1);
        BankService.BankItem shared2 = readBankItem(conn, ACCOUNT_ID, SHARED_CAT, 0, 1);
        assertThrowsIllegalArg(
            () ->
                L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
                    conn, CHAR_ID, personal1, shared2, 1),
            "same itemId swap increasing total from 2 to 3 above limit=2 must be rejected");
      }
      System.out.println(
          "PASS [3/4] Same itemId 1-for-1 legal swap allowed; stack-delta limit=2 boundary enforced");
    }
  }

  private static void verifyConcurrentGuardedReverseSwaps(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.initialize(CHAR_ID, SHARED_CAT);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, DUMMY_ROW_ID, DUMMY_ITEM_ID, 1);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, DUMMY_ROW_ID, DUMMY_ITEM_ID, 1);
      seedBankItem(db, ACCOUNT_ID, SHARED_CAT, 0, 0, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);
      seedBankItem(db, ACCOUNT_ID, SHARED_CAT, 0, 1, LIMIT1_ROW_ID, LIMIT1_ITEM_ID, 1);

      int threads = 32;
      CyclicBarrier barrier = new CyclicBarrier(threads);
      AtomicInteger succeeded = new AtomicInteger();
      AtomicInteger rejectedByLimit = new AtomicInteger();
      AtomicInteger sqliteBusy = new AtomicInteger();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      List<Future<?>> futures = new ArrayList<>();
      try {
        for (int i = 0; i < threads; i++) {
          final int slot = i % 2;
          futures.add(
              pool.submit(
                  () -> {
                    barrier.await();
                    try {
                      boolean swapped = guardedReverseSwapInTx(db, CHAR_ID, slot, slot);
                      if (swapped) {
                        succeeded.incrementAndGet();
                      }
                    } catch (IllegalArgumentException e) {
                      if (e.getMessage() != null
                          && e.getMessage().contains("max possession limit")) {
                        rejectedByLimit.incrementAndGet();
                      }
                    } catch (SQLException e) {
                      if (e.getMessage() != null
                          && e.getMessage().toUpperCase().contains("BUSY")) {
                        sqliteBusy.incrementAndGet();
                      } else {
                        throw e;
                      }
                    }
                    return null;
                  }));
        }
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        pool.shutdownNow();
      }

      long finalPersonalLimit1 = countPersonalBankItem(db, CHAR_ID, LIMIT1_ITEM_ID);
      require(sqliteBusy.get() == 0, "expected sqliteBusy=0, got " + sqliteBusy.get());
      require(
          finalPersonalLimit1 == 1L,
          "guarded 32T reverse swaps must keep personal LIMIT1 count <= 1, got "
              + finalPersonalLimit1);
      require(succeeded.get() >= 1, "at least one legal swap to reach limit=1 must succeed");
      require(
          rejectedByLimit.get() >= 1,
          "subsequent reverse swaps exceeding limit=1 must be rejected");
      System.out.printf(
          "PASS [4/4] 32T guarded reverse swap concurrency: succeeded=%d rejectedByLimit=%d "
              + "finalPersonalLimit1=%d sqliteBusy=%d%n",
          succeeded.get(), rejectedByLimit.get(), finalPersonalLimit1, sqliteBusy.get());
    }
  }

  private static boolean guardedReverseSwapInTx(
      Database db, long characterId, int personalSlot, int sharedSlot) throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        BankService.BankItem source = readBankItem(conn, characterId, PERSONAL_CAT, 0, personalSlot);
        BankService.BankItem target = readBankItem(conn, ACCOUNT_ID, SHARED_CAT, 0, sharedSlot);
        if (source == null || target == null
            || !DUMMY_ITEM_ID.equals(source.itemId())
            || !LIMIT1_ITEM_ID.equals(target.itemId())) {
          tx.execute("ROLLBACK");
          return false;
        }
        L087_BankSwapPossessionGuard.requireReverseSwapWithinPossessionLimit(
            conn, characterId, source, target, source.stackCount());
        try (PreparedStatement del =
            conn.prepareStatement("DELETE FROM p8_bank_item WHERE id IN (?,?)")) {
          del.setLong(1, source.id());
          del.setLong(2, target.id());
          del.executeUpdate();
        }
        insertBankItemInTx(
            conn, ACCOUNT_ID, SHARED_CAT, 0, sharedSlot, source.itemRowId(), source.itemId(), 1);
        insertBankItemInTx(
            conn, characterId, PERSONAL_CAT, 0, personalSlot, target.itemRowId(), target.itemId(), 1);
        tx.execute("COMMIT");
        return true;
      } catch (Exception ex) {
        tx.execute("ROLLBACK");
        throw ex;
      }
    }
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,
            Id TEXT NOT NULL,
            BindType TEXT NOT NULL,
            InventoryTab TEXT NOT NULL,
            MaxPossessionLimit INTEGER NOT NULL DEFAULT 0,
            MaxStackCount INTEGER NOT NULL DEFAULT 1,
            Grade TEXT NOT NULL DEFAULT 'RARE'
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'RARE',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxPossessionLimit,MaxStackCount) VALUES"
            + "(" + LIMIT1_ROW_ID + ",'" + LIMIT1_ITEM_ID + "','NONE','CONSUME_TAB',1,10),"
            + "(" + LIMIT2_ROW_ID + ",'" + LIMIT2_ITEM_ID + "','NONE','CONSUME_TAB',2,10),"
            + "(" + DUMMY_ROW_ID + ",'" + DUMMY_ITEM_ID + "','NONE','CONSUME_TAB',0,99)");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l087','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",0,'L087SwapTester',1,60,10000)");
    return db;
  }

  private static void seedBankItem(
      Database db,
      long ownerId,
      int category,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int stackCount)
      throws Exception {
    try (Connection conn = db.open()) {
      insertBankItemInTx(conn, ownerId, category, page, slot, itemRowId, itemId, stackCount);
    }
  }

  private static void insertBankItemInTx(
      Connection conn,
      long ownerId,
      int category,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int stackCount)
      throws SQLException {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,0,'RARE',100,'')";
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
  }

  private static void seedBagItem(
      Database db, long charId, int slot, long itemRowId, String itemId, int stackCount)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,"
            + "item_row_id,stack_count,tab) VALUES(?,?,?,?,?,?,?,0)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, 10_000L + slot);
      ps.setString(5, itemId);
      ps.setLong(6, itemRowId);
      ps.setInt(7, stackCount);
      ps.executeUpdate();
    }
  }

  private static BankService.BankItem readBankItem(
      Connection conn, long ownerId, int category, int page, int slot) throws SQLException {
    String sql =
        "SELECT id,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,"
            + "COALESCE(option_choice,'') FROM p8_bank_item "
            + "WHERE owner_id=? AND category=? AND page=? AND slot=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new BankService.BankItem(
            rs.getLong(1),
            rs.getInt(2),
            rs.getInt(3),
            rs.getLong(4),
            rs.getString(5),
            rs.getInt(6),
            rs.getInt(7),
            rs.getString(8),
            rs.getDouble(9),
            rs.getString(10));
      }
    }
  }

  private static long countPersonalBankItem(Database db, long charId, String itemId)
      throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item "
            + "WHERE owner_id=? AND category=0 AND item_id=?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalArg(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTempTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
