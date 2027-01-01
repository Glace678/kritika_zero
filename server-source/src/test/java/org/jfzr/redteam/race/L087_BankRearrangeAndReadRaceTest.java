// 【模块职责】复现 SCENARIO_8_BANK_LOCK 整理/合槽绕过，验证 L087 防线胶囊与 32 线程读写守恒。
// 【上游入口与下游输出】独立驱动 BankService、InventoryActionDao 与 L087_BankRearrangeAndReadGuard，使用隔离 SQLite 库。
// 【线程模型与不变量】32 线程并发混战；断言锁定槽位不变、合槽被拒、只读免写锁且金币/道具守恒误差与 SQLITE_BUSY 均为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】接线前后均可直接运行 main 验证基线复现、防线拦截、过期锁与 32 线程守恒。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L087_BankRearrangeAndReadGuard;
import org.jfzr.redteam.guards.L087_BankRearrangeAndReadGuard.LockedRearrangePolicy;
import org.jfzr.redteam.guards.L087_BankRearrangeAndReadGuard.ReadOnlyPageSnapshot;

public final class L087_BankRearrangeAndReadRaceTest {
  private static final int CHAR_ID = 201;
  private static final int ACCOUNT_ID = 20;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int BAG_TAB = 1;
  private static final long LOCK_24H_MS = 24L * 60L * 60L * 1000L;

  private L087_BankRearrangeAndReadRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l087-bank-rearrange-read-");
    try {
      verifyBaselineScenario8(workDir.resolve("baseline_s8.db"));
      verifyRearrangeGuardPoliciesAndExpiry(workDir.resolve("guarded_rearrange.db"));
      verifyPutItemMergeAndMoveCleanupGuard(workDir.resolve("guarded_merge.db"));
      verifyReadOnlyPageSnapshotAndFallback(workDir.resolve("readonly_snapshot.db"));
      verify32ThreadMixedReadWriteConservation(workDir.resolve("race_32t.db"));
      System.out.println("PASS: L087_BankRearrangeAndReadRaceTest (all 5 suites passed)");
    } finally {
      deleteTempTree(workDir);
    }
  }

  private static void verifyBaselineScenario8(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, 50_000L)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long nowMs = System.currentTimeMillis();
      long lockedId = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 5, 9001L, "POT_LOCKED", 5);
      seedLock(db, lockedId, CHAR_ID, PERSONAL_CAT, nowMs + LOCK_24H_MS);

      boolean removeBlocked = throwsIllegalArg(() -> bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 5, 1));
      boolean moveBlocked =
          throwsIllegalArg(() -> bank.moveItem(CHAR_ID, PERSONAL_CAT, 0, 5, 5, PERSONAL_CAT, 0, 1));
      require(removeBlocked && moveBlocked, "c76e293b7 baseline should block removeItem and moveItem");

      List<BankItem> afterRearrange = bank.rearrangePage(CHAR_ID, PERSONAL_CAT, 0);
      require(afterRearrange.size() == 1, "expected 1 item after rearrange");
      int slotAfter = afterRearrange.getFirst().slot();
      require(slotAfter == 0, "baseline rearrangePage should move locked slot 5 -> 0, got " + slotAfter);

      seedBagItem(db, CHAR_ID, BAG_TAB, 0, 9001L, "POT_LOCKED", 3);
      bank.putItem(CHAR_ID, BAG_TAB, 0, 3, PERSONAL_CAT, 0, 0);
      int mergedStack = (int) queryScalar(db, "SELECT stack_count FROM p8_bank_item WHERE id=" + lockedId);
      require(mergedStack == 8, "baseline putItem should merge into locked slot (5+3=8), got " + mergedStack);
      System.out.printf(
          "PASS [1/5] SCENARIO_8_BANK_LOCK baseline reproduced: removeBlocked=%s moveBlocked=%s "
              + "lockedSlotBefore=5 lockedSlotAfterRearrange=%d baselineMergeStack=%d%n",
          removeBlocked, moveBlocked, slotAfter, mergedStack);
    }
  }

  private static void verifyRearrangeGuardPoliciesAndExpiry(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, 50_000L)) {
      long nowMs = 1_750_000_000_000L;
      new BankService(db).initialize(CHAR_ID, PERSONAL_CAT);
      long u1 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 2, 9010L, "EQ_U1", 1);
      long lockedId = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 5, 9011L, "EQ_LOCKED", 1);
      long u2 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 7, 9012L, "EQ_U2", 1);
      long u3 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 9, 9013L, "EQ_U3", 1);
      seedLock(db, lockedId, CHAR_ID, PERSONAL_CAT, nowMs + LOCK_24H_MS);

      require(
          throwsIllegalArg(
              () ->
                  L087_BankRearrangeAndReadGuard.rearrangePageGuarded(
                      db, CHAR_ID, PERSONAL_CAT, 0, nowMs, LockedRearrangePolicy.REJECT_IF_MOVED)),
          "REJECT_IF_MOVED must reject moving locked slot 5");

      List<BankItem> pinned =
          L087_BankRearrangeAndReadGuard.rearrangePageGuarded(
              db, CHAR_ID, PERSONAL_CAT, 0, nowMs, LockedRearrangePolicy.PIN_IN_PLACE);
      require(slotOf(pinned, lockedId) == 5, "PIN_IN_PLACE must keep locked item at slot 5");
      require(slotOf(pinned, u1) == 0 && slotOf(pinned, u2) == 1 && slotOf(pinned, u3) == 2,
          "unlocked items must compact to 0,1,2");

      verifyDensePinnedSlotNoCollision(db, nowMs, lockedId);

      exec(db, "DELETE FROM p8_bank_item WHERE id IN (" + u1 + "," + u2 + ")");
      long afterExpiry = nowMs + LOCK_24H_MS;
      List<BankItem> expiredCompact =
          L087_BankRearrangeAndReadGuard.rearrangePageGuarded(
              db, CHAR_ID, PERSONAL_CAT, 0, afterExpiry, LockedRearrangePolicy.PIN_IN_PLACE);
      require(
          slotOf(expiredCompact, lockedId) == 3,
          "expired lock (unlock_at_ms<=nowMs) must compact from slot 5 to 3, got "
              + slotOf(expiredCompact, lockedId));
      System.out.println(
          "PASS [2/5] Rearrange guard verified: PIN_IN_PLACE keeps slot 5, REJECT_IF_MOVED rejects, expired lock compacts");
    }
  }

  private static void verifyDensePinnedSlotNoCollision(Database db, long nowMs, long lockedId)
      throws Exception {
    long u4 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 4, 9014L, "EQ_U4", 1);
    long u5 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 6, 9015L, "EQ_U5", 1);
    long u6 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 8, 9016L, "EQ_U6", 1);
    List<BankItem> dense =
        L087_BankRearrangeAndReadGuard.rearrangePageGuarded(
            db, CHAR_ID, PERSONAL_CAT, 0, nowMs, LockedRearrangePolicy.PIN_IN_PLACE);
    require(slotOf(dense, lockedId) == 5, "dense PIN_IN_PLACE must keep locked item at slot 5");
    require(slotOf(dense, u4) == 3 && slotOf(dense, u5) == 4 && slotOf(dense, u6) == 6,
        "dense unlocked items must skip pinned slot 5 cleanly");
  }

  private static void verifyPutItemMergeAndMoveCleanupGuard(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, 50_000L)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long nowMs = 1_750_000_000_000L;
      long lockedId = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 9001L, "POT_LOCKED", 5);
      seedLock(db, lockedId, CHAR_ID, PERSONAL_CAT, nowMs + LOCK_24H_MS);
      seedBagItem(db, CHAR_ID, BAG_TAB, 0, 9001L, "POT_LOCKED", 3);

      BankItem existing = bank.pageItems(CHAR_ID, PERSONAL_CAT, 0).getFirst();
      try (Connection conn = db.open()) {
        L087_BankRearrangeAndReadGuard.putItemMergeGuarded(conn, CHAR_ID, PERSONAL_CAT, null, nowMs);
        require(
            throwsIllegalArg(
                () ->
                    L087_BankRearrangeAndReadGuard.putItemMergeGuarded(
                        conn, CHAR_ID, PERSONAL_CAT, existing, nowMs)),
            "putItemMergeGuarded must reject merging into actively locked bank slot");
        require(
            throwsIllegalArg(
                () ->
                    L087_BankRearrangeAndReadGuard.cleanupMovedEmptySlotLockInTx(
                        conn, CHAR_ID, PERSONAL_CAT, ACCOUNT_ID, SHARED_CAT, lockedId, true, nowMs)),
            "cleanupMovedEmptySlotLockInTx must refuse active lock");
      }

      long afterExpiry = nowMs + LOCK_24H_MS;
      try (Connection conn = db.open()) {
        L087_BankRearrangeAndReadGuard.putItemMergeGuarded(
            conn, CHAR_ID, PERSONAL_CAT, existing, afterExpiry);
        int cleaned =
            L087_BankRearrangeAndReadGuard.cleanupMovedEmptySlotLockInTx(
                conn, CHAR_ID, PERSONAL_CAT, ACCOUNT_ID, SHARED_CAT, lockedId, true, afterExpiry);
        require(cleaned == 1, "expired lock row must be cleaned on cross-category empty-slot move");
      }
      bank.putItem(CHAR_ID, BAG_TAB, 0, 3, PERSONAL_CAT, 0, 0);
      long finalStack = queryScalar(db, "SELECT stack_count FROM p8_bank_item WHERE id=" + lockedId);
      require(finalStack == 8L, "merge after expiry must succeed with stack=8, got " + finalStack);
      System.out.println(
          "PASS [3/5] Merge & empty-slot lock guard verified: active merge blocked, expired merge & cleanup pass");
    }
  }

  private static void verifyReadOnlyPageSnapshotAndFallback(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, 50_000L)) {
      ReadOnlyPageSnapshot firstOpen =
          L087_BankRearrangeAndReadGuard.pageSnapshotReadOnly(db, CHAR_ID, PERSONAL_CAT, 0);
      require(firstOpen.initializedByFallback(), "first open on missing account must fallback init");
      require(firstOpen.pageCapacity() == 48 && firstOpen.items().isEmpty(), "expected empty 48-slot page");

      require(
          throwsIllegalArg(
              () -> L087_BankRearrangeAndReadGuard.pageSnapshotReadOnly(db, CHAR_ID, PERSONAL_CAT, 1)),
          "locked page 1 must throw IllegalArgumentException");

      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 3, 9001L, "POT_LOCKED", 7);
      try (Connection writer = db.open();
          Statement tx = writer.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        try {
          ReadOnlyPageSnapshot underWriteLock =
              L087_BankRearrangeAndReadGuard.pageSnapshotReadOnly(db, CHAR_ID, PERSONAL_CAT, 0);
          require(!underWriteLock.initializedByFallback(), "initialized account must not trigger fallback");
          require(underWriteLock.items().size() == 1, "read-only snapshot must succeed under active write lock");
          require(underWriteLock.items().getFirst().slot() == 3, "item slot mismatch");
        } finally {
          tx.execute("ROLLBACK");
        }
      }
      System.out.println(
          "PASS [4/5] pageSnapshotReadOnly verified: new-account fallback init + zero-block read under BEGIN IMMEDIATE");
    }
  }

  private static void verify32ThreadMixedReadWriteConservation(Path dbPath) throws Exception {
    long initialWallet = 200_000L;
    try (Database db = openIsolatedDb(dbPath, initialWallet)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      bank.expand(CHAR_ID, PERSONAL_CAT);
      long expectedTotalGold = initialWallet - BankService.EXPAND_GOLD_COST;
      long nowMs = System.currentTimeMillis();

      long lockedId = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 5, 9011L, "EQ_LOCKED_RACE", 1);
      seedLock(db, lockedId, CHAR_ID, PERSONAL_CAT, nowMs + LOCK_24H_MS);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 2, 9012L, "EQ_P0_A", 1);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 8, 9013L, "EQ_P0_B", 1);
      for (int s = 0; s < 12; s++) {
        seedBankItem(db, CHAR_ID, PERSONAL_CAT, 1, s, 9100L + s, "EQ_P1_" + s, 1);
      }
      long initialTotalItems = 15L;

      RaceStats stats = run32ThreadRace(db, bank, nowMs);
      int lockedSlotFinal = (int) queryScalar(db, "SELECT slot FROM p8_bank_item WHERE id=" + lockedId);
      long finalWallet = queryScalar(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID);
      long finalBankGold =
          queryScalar(db, "SELECT gold FROM p8_bank_account WHERE owner_id=" + CHAR_ID + " AND category=0");
      long finalBankItems = queryScalar(db, "SELECT COUNT(*) FROM p8_bank_item");
      long finalBagItems = queryScalar(db, "SELECT COUNT(*) FROM character_inventory");
      long goldError = Math.abs((finalWallet + finalBankGold) - expectedTotalGold);
      long itemError = Math.abs((finalBankItems + finalBagItems) - initialTotalItems);

      require(lockedSlotFinal == 5, "locked item drifted from slot 5 to " + lockedSlotFinal);
      require(goldError == 0L, "goldError=" + goldError);
      require(itemError == 0L, "itemError=" + itemError);
      require(stats.sqliteBusy() == 0, "sqliteBusy=" + stats.sqliteBusy());
      require(stats.readOnlyOk() == 8 * 8 && stats.readFallback() == 0, "unexpected read-only stats");
      System.out.printf(
          "PASS [5/5] 32-thread mixed race: lockedSlot=%d goldError=%d itemError=%d "
              + "sqliteBusy=%d readOnlyOk=%d readFallback=%d%n",
          lockedSlotFinal, goldError, itemError, stats.sqliteBusy(), stats.readOnlyOk(), stats.readFallback());
    }
  }

  private record RaceStats(int sqliteBusy, int readOnlyOk, int readFallback) {}

  private static RaceStats run32ThreadRace(Database db, BankService bank, long nowMs)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(32);
    try {
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger readOk = new AtomicInteger();
      AtomicInteger readFallback = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 32; i++) {
        int id = i;
        futures.add(pool.submit(() -> runWorker(db, bank, id, nowMs, start, busy, readOk, readFallback)));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      return new RaceStats(busy.get(), readOk.get(), readFallback.get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runWorker(
      Database db,
      BankService bank,
      int workerId,
      long nowMs,
      CountDownLatch start,
      AtomicInteger busy,
      AtomicInteger readOk,
      AtomicInteger readFallback) {
    try {
      start.await();
      if (workerId < 12) {
        bank.takeItem(CHAR_ID, PERSONAL_CAT, 1, workerId, 1, BAG_TAB, workerId);
        bank.putItem(CHAR_ID, BAG_TAB, workerId, 1, PERSONAL_CAT, 1, workerId);
      } else if (workerId < 18) {
        for (int r = 0; r < 4; r++) {
          bank.putGold(CHAR_ID, PERSONAL_CAT, 500L);
          bank.takeGold(CHAR_ID, PERSONAL_CAT, 500L);
        }
      } else if (workerId < 24) {
        for (int r = 0; r < 4; r++) {
          L087_BankRearrangeAndReadGuard.rearrangePageGuarded(
              db, CHAR_ID, PERSONAL_CAT, 0, nowMs, LockedRearrangePolicy.PIN_IN_PLACE);
        }
      } else {
        for (int r = 0; r < 8; r++) {
          ReadOnlyPageSnapshot snap =
              L087_BankRearrangeAndReadGuard.pageSnapshotReadOnly(db, CHAR_ID, PERSONAL_CAT, r % 2);
          if (snap.initializedByFallback()) {
            readFallback.incrementAndGet();
          }
          readOk.incrementAndGet();
        }
      }
    } catch (Exception ex) {
      if (isSqliteBusy(ex)) {
        busy.incrementAndGet();
      } else {
        throw new IllegalStateException("Worker failed: " + workerId, ex);
      }
    }
  }

  private static Database openIsolatedDb(Path dbPath, long initialGold) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,
            Id TEXT NOT NULL,
            BindType TEXT DEFAULT 'NONE',
            InventoryTab TEXT DEFAULT 'CONSUME_TAB',
            MaxStackCount INTEGER DEFAULT 99,
            Grade TEXT DEFAULT 'RARE',
            EquipInfo_MaxDurability REAL DEFAULT 100,
            ItemLevel INTEGER DEFAULT 1,
            EquipInfo_EquipPart TEXT DEFAULT '',
            src_file TEXT DEFAULT '',
            EquipInfo_Status_key TEXT DEFAULT '',
            EquipInfo_Status_value REAL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS item_detail(
            equip_id INTEGER PRIMARY KEY,
            attack_power REAL DEFAULT 0
        )
        """);
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
            instance_id INTEGER NOT NULL,
            kind TEXT NOT NULL,
            status_key TEXT NOT NULL,
            value REAL NOT NULL,
            source TEXT NOT NULL DEFAULT ''
        )
        """);
    exec(
        db,
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,Grade) "
            + "VALUES(9001,'POT_LOCKED','NONE','CONSUME_TAB',99,'RARE')");
    for (int s = 0; s < 12; s++) {
      exec(
          db,
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,Grade) "
              + "VALUES(" + (9100 + s) + ",'EQ_P1_" + s + "','NONE','EQUIP_TAB',1,'RARE')");
    }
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
            option_choice TEXT DEFAULT '',
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0,
            is_bound INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l087r2','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",0,'L087RearrangeTester',1,60," + initialGold + ")");
    return db;
  }

  private static long seedBankItem(
      Database db, long ownerId, int category, int page, int slot, long rowId, String itemId, int count)
      throws Exception {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,0,'RARE',100,'')";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        Statement st = conn.createStatement()) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, rowId);
      ps.setString(6, itemId);
      ps.setInt(7, count);
      ps.executeUpdate();
      try (ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void seedBagItem(
      Database db, long charId, int tab, int slot, long rowId, String itemId, int count)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,"
            + "item_row_id,grade,durability,stack_count,equipped,enhance_level,option_choice,tab,is_bound) "
            + "VALUES(?,?,?,?,?,?,'RARE',100,?,0,0,'',?,0)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, slot + 1);
      ps.setInt(3, slot);
      ps.setLong(4, 10_000L + slot);
      ps.setString(5, itemId);
      ps.setLong(6, rowId);
      ps.setInt(7, count);
      ps.setInt(8, tab);
      ps.executeUpdate();
    }
  }

  private static void seedLock(
      Database db, long bankItemId, long ownerId, int category, long unlockAtMs) throws Exception {
    try (Connection conn = db.open()) {
      InventoryActionDao.ensureBankItemLockSchema(conn);
      String sql =
          "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) VALUES(?,?,?,?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, bankItemId);
        ps.setLong(2, ownerId);
        ps.setInt(3, category);
        ps.setLong(4, unlockAtMs);
        ps.executeUpdate();
      }
    }
  }

  private static int slotOf(List<BankItem> items, long id) {
    for (BankItem item : items) {
      if (item.id() == id) {
        return item.slot();
      }
    }
    throw new AssertionError("BankItem not found: id=" + id);
  }

  private static boolean isSqliteBusy(Throwable ex) {
    for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
    }
    return false;
  }

  private static long queryScalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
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

  private static boolean throwsIllegalArg(ThrowingRunnable action) throws Exception {
    try {
      action.run();
      return false;
    } catch (IllegalArgumentException expected) {
      return true;
    }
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
