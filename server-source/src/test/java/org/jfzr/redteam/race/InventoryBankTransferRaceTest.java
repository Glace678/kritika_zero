// 【模块职责】32 线程 × 200 轮高并发压测背包与个人/共享金库的互转、拆分、合并、丢弃与双角色共库抽装。
// 【上游入口与下游输出】独立临时 SQLite WAL 库；交错驱动 BankService、FeatureDb、InventoryActionDao 与 L079 防线胶囊。
// 【线程模型与不变量】32 线程同步起跑；校验非堆叠装备 UID 克隆=0、堆叠总量漂移=0、重复槽位=0、ABBA 死锁=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动背包/银行事务或防线退避策略后运行本压测并确认 4 项不变量全为 0。

package org.jfzr.redteam.race;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.feature.FeatureDb;
import org.jfzr.redteam.guards.L079_BankTxnReadWriteGuard;
import org.jfzr.util.SlotKey;

public final class InventoryBankTransferRaceTest {
  private static final int THREADS = 32;
  private static final int ROUNDS_PER_THREAD = 200;
  private static final long ACCOUNT_ID = 500L;
  private static final long CHAR_A = 1001L;
  private static final long CHAR_B = 1002L;
  private static final int EQUIP_TAB = 0;
  private static final int MAT_TAB = 3;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int EQUIP_COUNT = 8;
  private static final long INITIAL_POTION_TOTAL = 4000L;
  private static final long INITIAL_ORE_TOTAL = 2000L;
  private static final int BUSY_RETRY_BUDGET = 40;

  private InventoryBankTransferRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l079-inv-bank-race-");
    Path dbPath = work.resolve("race.db");
    try (Database db = new Database(dbPath.toString())) {
      L079_BankTxnReadWriteGuard.resetSchemaCache(db);
      seedSchemaAndFixtures(db);
      runConcurrentStress(db);
    } finally {
      deleteTree(work);
    }
  }

  private static void runConcurrentStress(Database db) throws Exception {
    var bank = new BankService(db);
    var featureDb = new FeatureDb(db);
    var actionDao = new InventoryActionDao(db);

    L079_BankTxnReadWriteGuard.ensureBankSchemaOnce(db);
    bank.initialize(CHAR_A, PERSONAL_CAT);
    bank.initialize(CHAR_B, PERSONAL_CAT);
    bank.initialize(CHAR_A, SHARED_CAT);
    seedSharedBankDiscardOre(db);

    var startGate = new CountDownLatch(1);
    var committedOps = new AtomicInteger(0);
    var rejectedOps = new AtomicInteger(0);
    var walReads = new AtomicInteger(0);
    var discardedOre = new AtomicLong(0L);
    var unexpectedFailures = new ArrayList<Throwable>();

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    List<Future<Void>> futures = new ArrayList<>(THREADS);
    long startedNs = System.nanoTime();
    try {
      for (int t = 0; t < THREADS; t++) {
        final int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  startGate.await();
                  runWorkerRounds(
                      workerId, db, bank, featureDb, actionDao,
                      committedOps, rejectedOps, walReads, discardedOre);
                  return null;
                }));
      }
      startGate.countDown();

      for (Future<Void> future : futures) {
        try {
          future.get(120, TimeUnit.SECONDS);
        } catch (Throwable failure) {
          synchronized (unexpectedFailures) {
            unexpectedFailures.add(failure);
          }
        }
      }
    } finally {
      pool.shutdownNow();
    }

    long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
    int deadlockCount = deadlocked == null ? 0 : deadlocked.length;
    require(deadlockCount == 0, "检测到 ABBA 死锁线程数=" + deadlockCount);
    require(
        unexpectedFailures.isEmpty(),
        "压测出现未预期异常(" + unexpectedFailures.size() + "): "
            + (unexpectedFailures.isEmpty() ? "" : unexpectedFailures.getFirst()));

    verifyAllInvariants(db, discardedOre.get());
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);
    System.out.printf(
        "PASS: InventoryBankTransferRaceTest (%d threads x %d rounds = %d ops, %dms) "
            + "committed=%d rejected=%d walReads=%d discardedOre=%d "
            + "uid_clone=0 stack_drift=0 dup_slot=0 abba_deadlock=0%n",
        THREADS, ROUNDS_PER_THREAD, THREADS * ROUNDS_PER_THREAD, elapsedMs,
        committedOps.get(), rejectedOps.get(), walReads.get(), discardedOre.get());
  }

  private static void runWorkerRounds(
      int workerId,
      Database db,
      BankService bank,
      FeatureDb featureDb,
      InventoryActionDao actionDao,
      AtomicInteger committedOps,
      AtomicInteger rejectedOps,
      AtomicInteger walReads,
      AtomicLong discardedOre)
      throws Exception {
    Random rng = new Random(20260079L + workerId * 997L);
    for (int round = 0; round < ROUNDS_PER_THREAD; round++) {
      long charId = (rng.nextBoolean()) ? CHAR_A : CHAR_B;
      int action = rng.nextInt(10);
      try {
        executeSingleAction(action, charId, rng, db, bank, featureDb, actionDao, walReads, discardedOre);
        committedOps.incrementAndGet();
      } catch (IllegalArgumentException | IllegalStateException expectedBusinessReject) {
        if (L079_BankTxnReadWriteGuard.isBusy(expectedBusinessReject)) {
          throw expectedBusinessReject;
        }
        rejectedOps.incrementAndGet();
      }
    }
  }

  private static void executeSingleAction(
      int action,
      long charId,
      Random rng,
      Database db,
      BankService bank,
      FeatureDb featureDb,
      InventoryActionDao actionDao,
      AtomicInteger walReads,
      AtomicLong discardedOre)
      throws Exception {
    switch (action) {
      case 0, 1 -> raceSharedEquipmentTransfer(charId, rng, bank);
      case 2, 3 -> raceMaterialPingPongSplitMerge(charId, rng, bank);
      case 4, 5 -> raceBankMoveSplitSwap(charId, rng, bank);
      case 6 -> raceBagSwapInterleave(charId, rng, featureDb);
      case 7 -> raceDiscardOre(charId, rng, bank, actionDao, discardedOre);
      case 8 -> {
        List<BankItem> page =
            L079_BankTxnReadWriteGuard.readPageSnapshot(db, charId, rng.nextInt(2), 0);
        require(page.size() <= BankService.SLOTS_PER_PAGE, "WAL 快照分页槽数越界");
        walReads.incrementAndGet();
      }
      default -> racePersonalEquipmentTransfer(charId, rng, bank);
    }
  }

  /** 双角色共库抽装：CHAR_A 与 CHAR_B 并发争抢 category=1 共享仓非堆叠装备。 */
  private static void raceSharedEquipmentTransfer(long charId, Random rng, BankService bank)
      throws Exception {
    int bagSlot = rng.nextInt(10);
    int bankSlot = rng.nextInt(10);
    if (rng.nextBoolean()) {
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.takeItem(charId, SHARED_CAT, 0, bankSlot, 1, EQUIP_TAB, bagSlot),
          BUSY_RETRY_BUDGET);
    } else {
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.putItem(charId, EQUIP_TAB, bagSlot, 1, SHARED_CAT, 0, bankSlot),
          BUSY_RETRY_BUDGET);
    }
  }

  private static void racePersonalEquipmentTransfer(long charId, Random rng, BankService bank)
      throws Exception {
    int bagSlot = rng.nextInt(10);
    int bankSlot = rng.nextInt(10);
    if (rng.nextBoolean()) {
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.putItem(charId, EQUIP_TAB, bagSlot, 1, PERSONAL_CAT, 0, bankSlot),
          BUSY_RETRY_BUDGET);
    } else {
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.takeItem(charId, PERSONAL_CAT, 0, bankSlot, 1, EQUIP_TAB, bagSlot),
          BUSY_RETRY_BUDGET);
    }
  }

  /** 拆堆转仓交错：对堆叠材料执行部分存入/部分取出/合并。 */
  private static void raceMaterialPingPongSplitMerge(long charId, Random rng, BankService bank)
      throws Exception {
    int cat = rng.nextBoolean() ? SHARED_CAT : PERSONAL_CAT;
    int bagSlot = rng.nextInt(12);
    int bankSlot = 12 + rng.nextInt(12);
    int count = 1 + rng.nextInt(15);
    if (rng.nextBoolean()) {
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.putItem(charId, MAT_TAB, bagSlot, count, cat, 0, bankSlot),
          BUSY_RETRY_BUDGET);
    } else {
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.takeItem(charId, cat, 0, bankSlot, count, MAT_TAB, bagSlot),
          BUSY_RETRY_BUDGET);
    }
  }

  /** 仓内拆分/合并/个人与共享仓互转。 */
  private static void raceBankMoveSplitSwap(long charId, Random rng, BankService bank)
      throws Exception {
    int fromCat = rng.nextBoolean() ? SHARED_CAT : PERSONAL_CAT;
    int toCat = rng.nextBoolean() ? SHARED_CAT : PERSONAL_CAT;
    int fromSlot = 12 + rng.nextInt(12);
    int toSlot = 12 + rng.nextInt(12);
    int count = 1 + rng.nextInt(10);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> bank.moveItem(charId, fromCat, 0, fromSlot, count, toCat, 0, toSlot),
        BUSY_RETRY_BUDGET);
  }

  private static void raceBagSwapInterleave(long charId, Random rng, FeatureDb featureDb)
      throws Exception {
    int tab = rng.nextBoolean() ? MAT_TAB : EQUIP_TAB;
    int maxSlot = tab == MAT_TAB ? 12 : 10;
    int src = rng.nextInt(maxSlot);
    int dst = rng.nextInt(maxSlot);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> featureDb.swapSlots(charId, tab, src, dst),
        BUSY_RETRY_BUDGET);
  }

  private static void raceDiscardOre(
      long charId,
      Random rng,
      BankService bank,
      InventoryActionDao actionDao,
      AtomicLong discardedOre)
      throws Exception {
    int qty = 1 + rng.nextInt(3);
    if (rng.nextBoolean()) {
      int bagSlot = 20 + rng.nextInt(6);
      InventoryActionDao.Removal res =
          L079_BankTxnReadWriteGuard.retryOnBusy(
              () -> actionDao.remove(charId, "MATERIAL_TAB", bagSlot, qty),
              BUSY_RETRY_BUDGET);
      if (res.ok()) {
        discardedOre.addAndGet(qty);
      }
    } else {
      int bankSlot = 26 + rng.nextInt(6);
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.removeItem(charId, SHARED_CAT, 0, bankSlot, qty),
          BUSY_RETRY_BUDGET);
      discardedOre.addAndGet(qty);
    }
  }

  private static void verifyAllInvariants(Database db, long discardedOre) throws Exception {
    try (Connection conn = db.open()) {
      verifyEquipmentUidIntegrity(conn);
      verifyStackConservation(conn, discardedOre);
      verifyNoDuplicateSlots(conn);
    }
  }

  private static void verifyEquipmentUidIntegrity(Connection conn) throws SQLException {
    Map<String, Integer> counts = new HashMap<>();
    Set<Long> bagSerials = new HashSet<>();
    String bagSql =
        "SELECT item_id, stack_count, item_serial FROM character_inventory WHERE item_id LIKE 'EQ_Unique_%'";
    try (PreparedStatement ps = conn.prepareStatement(bagSql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String itemId = rs.getString(1);
        int stack = rs.getInt(2);
        long serial = rs.getLong(3);
        require(stack == 1, "非堆叠装备在背包中堆叠异常: " + itemId + " stack=" + stack);
        if (serial > 0L) {
          require(bagSerials.add(serial), "检测到背包非堆叠装备 UID/Serial 克隆: " + serial);
        }
        counts.merge(itemId, 1, Integer::sum);
      }
    }
    String bankSql =
        "SELECT item_id, stack_count FROM p8_bank_item WHERE item_id LIKE 'EQ_Unique_%'";
    try (PreparedStatement ps = conn.prepareStatement(bankSql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String itemId = rs.getString(1);
        int stack = rs.getInt(2);
        require(stack == 1, "非堆叠装备在仓库中堆叠异常: " + itemId + " stack=" + stack);
        counts.merge(itemId, 1, Integer::sum);
      }
    }
    for (int i = 1; i <= EQUIP_COUNT; i++) {
      String id = "EQ_Unique_" + i;
      int total = counts.getOrDefault(id, 0);
      require(total == 1, "非堆叠装备克隆或丢失: " + id + " count=" + total);
    }
  }

  private static void verifyStackConservation(Connection conn, long discardedOre)
      throws SQLException {
    long potionNow = sumItemEverywhere(conn, "MAT_Potion_Red");
    require(
        potionNow == INITIAL_POTION_TOTAL,
        "堆叠总量漂移(MAT_Potion_Red): expected=" + INITIAL_POTION_TOTAL + " actual=" + potionNow);

    long oreNow = sumItemEverywhere(conn, "MAT_Discardable_Ore");
    long oreAccounted = oreNow + discardedOre;
    require(
        oreAccounted == INITIAL_ORE_TOTAL,
        "堆叠总量漂移(MAT_Discardable_Ore): expected="
            + INITIAL_ORE_TOTAL + " actual=" + oreNow + " discarded=" + discardedOre);
  }

  private static long sumItemEverywhere(Connection conn, String itemId) throws SQLException {
    long bagSum = querySingleLong(
        conn, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?", itemId);
    long bankSum = querySingleLong(
        conn, "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE item_id=?", itemId);
    return bagSum + bankSum;
  }

  private static long querySingleLong(Connection conn, String sql, String param)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void verifyNoDuplicateSlots(Connection conn) throws SQLException {
    String dupBagSql =
        "SELECT character_id, tab, slot_index, COUNT(*) FROM character_inventory "
            + "WHERE equipped=0 GROUP BY character_id, tab, slot_index HAVING COUNT(*) > 1";
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(dupBagSql)) {
      require(!rs.next(), "检测到背包重复槽位");
    }
    String dupBankSql =
        "SELECT owner_id, category, page, slot, COUNT(*) FROM p8_bank_item "
            + "GROUP BY owner_id, category, page, slot HAVING COUNT(*) > 1";
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(dupBankSql)) {
      require(!rs.next(), "检测到仓库重复槽位");
    }
  }

  private static void seedSchemaAndFixtures(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      createBaseTables(st);
      seedCatalogAndCharacters(st);
      seedItems(st);
    }
  }

  private static void createBaseTables(Statement st) throws SQLException {
    st.execute(
        """
        CREATE TABLE game_character (
            id INTEGER PRIMARY KEY,
            account_id INTEGER NOT NULL,
            name TEXT NOT NULL,
            gold INTEGER NOT NULL DEFAULT 0,
            delete_at TEXT
        )
        """);
    st.execute(
        """
        CREATE TABLE inventory_tab_map (
            code TEXT PRIMARY KEY,
            tab_value INTEGER NOT NULL,
            scope TEXT NOT NULL DEFAULT 'GENERAL'
        )
        """);
    st.execute(
        """
        CREATE TABLE ItemInfo (
            row_id INTEGER PRIMARY KEY,
            Id TEXT NOT NULL,
            BindType TEXT NOT NULL DEFAULT 'NONE',
            InventoryTab TEXT NOT NULL,
            MaxStackCount INTEGER NOT NULL DEFAULT 1,
            Discardable TEXT NOT NULL DEFAULT 'true'
        )
        """);
    st.execute(
        """
        CREATE TABLE character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_row_id INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            tab INTEGER NOT NULL,
            stack_count INTEGER NOT NULL CHECK(stack_count > 0),
            equipped INTEGER NOT NULL DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT 'COMMON',
            durability REAL NOT NULL DEFAULT 100.0,
            option_choice TEXT NOT NULL DEFAULT '',
            expire_time TEXT
        )
        """);
  }

  private static void seedCatalogAndCharacters(Statement st) throws SQLException {
    st.execute(
        "INSERT INTO game_character(id,account_id,name,gold,delete_at) VALUES "
            + "(" + CHAR_A + "," + ACCOUNT_ID + ",'HeroA',100000,NULL),"
            + "(" + CHAR_B + "," + ACCOUNT_ID + ",'HeroB',100000,NULL)");
    st.execute(
        "INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES "
            + "('EQUIP_TAB',0,'GENERAL'),('MATERIAL_TAB',3,'GENERAL')");
    for (int i = 1; i <= EQUIP_COUNT; i++) {
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,Discardable) "
              + "VALUES(" + (1000 + i) + ",'EQ_Unique_" + i + "','NONE','EQUIP_TAB',1,'false')");
    }
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,Discardable) VALUES "
            + "(2001,'MAT_Potion_Red','NONE','MATERIAL_TAB',999,'false'),"
            + "(2002,'MAT_Discardable_Ore','NONE','MATERIAL_TAB',999,'true')");
  }

  private static void seedItems(Statement st) throws SQLException {
    // 8 件唯一非堆叠装备：4 件在 CHAR_A 背包，4 件在 CHAR_B 背包
    for (int i = 1; i <= EQUIP_COUNT; i++) {
      long owner = i <= 4 ? CHAR_A : CHAR_B;
      int slot = (i - 1) % 4;
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(" + owner + "," + SlotKey.of(slot) + "," + slot + "," + (50000 + i)
              + ",0," + (1000 + i) + ",'EQ_Unique_" + i + "',0,1,0," + i + ",'EPIC',100.0,'')");
    }
    // 4000 个 MAT_Potion_Red（每角色 4 槽 × 500）
    for (int s = 0; s < 4; s++) {
      insertBagStack(st, CHAR_A, s, 60000 + s, 2001, "MAT_Potion_Red", 500);
      insertBagStack(st, CHAR_B, s, 61000 + s, 2001, "MAT_Potion_Red", 500);
    }
    // 1000 个 MAT_Discardable_Ore 放在背包槽位 20..21（每角色 2 槽 × 250）
    for (int s = 0; s < 2; s++) {
      insertBagStack(st, CHAR_A, 20 + s, 70000 + s, 2002, "MAT_Discardable_Ore", 250);
      insertBagStack(st, CHAR_B, 20 + s, 71000 + s, 2002, "MAT_Discardable_Ore", 250);
    }
  }

  private static void seedSharedBankDiscardOre(Database db) throws SQLException {
    // 1000 个 MAT_Discardable_Ore 放在共享仓槽位 26..27（2 槽 × 500）
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,2002,'MAT_Discardable_Ore',500,0,'COMMON',100.0,'')";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int s = 26; s < 28; s++) {
        ps.setLong(1, ACCOUNT_ID);
        ps.setInt(2, SHARED_CAT);
        ps.setInt(3, 0);
        ps.setInt(4, s);
        ps.executeUpdate();
      }
    }
  }

  private static void insertBagStack(
      Statement st, long charId, int slot, long serial, long rowId, String itemId, int count)
      throws SQLException {
    st.execute(
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(" + charId + "," + SlotKey.of(slot) + "," + slot + "," + serial
            + ",0," + rowId + ",'" + itemId + "'," + MAT_TAB + "," + count + ",0,0,'COMMON',100.0,'')");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 清理临时测试目录
        }
      });
    } catch (Exception ignored) {
      // 清理临时测试目录
    }
  }
}
