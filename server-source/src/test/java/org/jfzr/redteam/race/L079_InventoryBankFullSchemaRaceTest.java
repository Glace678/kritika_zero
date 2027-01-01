// 【模块职责】全表绑定防假绿金库/背包并发压测套件，含守卫反例自证、32×200 混合压测与双定向爆破。
// 【上游入口与下游输出】独立临时 SQLite 库执行 db.applySchema 并绑定 InventoryItemBusiness；驱动 BankService、FeatureDb 与 InventoryActionDao。
// 【线程模型与不变量】32 线程同步起跑；校验 0 非白名单异常、10 类动作提交 > 0、0 装备克隆、0 堆叠漂移、0 重复槽位、0 ABBA 死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后运行本类并核验全量不变量与定向爆破输出全为 0。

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
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L079_BankTxnReadWriteGuard;
import org.jfzr.redteam.guards.L079_RaceRejectClassifierGuard;
import org.jfzr.util.SlotKey;

public final class L079_InventoryBankFullSchemaRaceTest {
  private static final int THREADS = 32;
  private static final int ROUNDS_PER_THREAD = 200;
  private static final int ACTION_COUNT = 10;
  private static final int BUSY_RETRY_BUDGET = 40;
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
  private static final int DUAL_EQUIP_ROUNDS = 50;
  private static final int SPLIT_INTERLEAVE_ROUNDS = 60;

  private record StressCounters(
      AtomicIntegerArray commits,
      AtomicInteger rejected,
      AtomicInteger unexpected,
      AtomicInteger walReads,
      AtomicLong discardedOre) {}

  private L079_InventoryBankFullSchemaRaceTest() {}

  public static void main(String[] args) throws Exception {
    verifyGuardNegativeCases();
    Path work = Files.createTempDirectory("l079-full-schema-race-");
    try {
      runMainFullSchemaStress(work.resolve("full-schema-race.db"));
      runDualCharSameEquipBurst(work.resolve("dual-char-equip.db"));
      runSplitTransferInterleaveBurst(work.resolve("split-interleave.db"));
      System.out.println("PASS: L079_InventoryBankFullSchemaRaceTest (all suites verified)");
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyGuardNegativeCases() {
    expectAssertionError(
        () -> L079_RaceRejectClassifierGuard.classifyOrThrow(
            new IllegalArgumentException("Invalid inventory snapshot input")),
        "Invalid inventory snapshot input");
    expectAssertionError(
        () -> L079_RaceRejectClassifierGuard.classifyOrThrow(
            new IllegalStateException("Read authoritative inventory item failed: 42")),
        "Read authoritative inventory item failed");
    expectAssertionError(
        () -> L079_RaceRejectClassifierGuard.classifyOrThrow(
            new SQLException("no such table: item_detail")),
        "no such table");
    expectAssertionError(
        () -> L079_RaceRejectClassifierGuard.classifyOrThrow(
            new SQLException("database is locked", "SQLITE_BUSY", 5)),
        "exhausted SQLITE_BUSY");
    expectAssertionError(
        () -> L079_RaceRejectClassifierGuard.assertPerActionCommitFloor(
            new int[] {5, 0, 3}, new int[] {1, 1, 1}),
        "zero commit floor");
    String reason = L079_RaceRejectClassifierGuard.classifyOrThrow(
        new IllegalArgumentException("Bank item unavailable"));
    require("Bank item unavailable".equals(reason), "whitelisted message must classify cleanly");
    System.out.println("PASS [1/4]: L079_RaceRejectClassifierGuard negative & whitelist self-tests");
  }

  private static void runMainFullSchemaStress(Path dbPath) throws Exception {
    try (Database db = openFullSchemaDb(dbPath)) {
      seedFullFixtures(db);
      var bank = new BankService(db);
      var featureDb = new FeatureDb(db);
      var actionDao = new InventoryActionDao(db);
      initBankAccountsAndOre(db, bank);

      var counters = new StressCounters(
          new AtomicIntegerArray(ACTION_COUNT),
          new AtomicInteger(),
          new AtomicInteger(),
          new AtomicInteger(),
          new AtomicLong());
      long startedNs = System.nanoTime();
      List<Throwable> failures = executeWorkers(db, bank, featureDb, actionDao, counters);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);

      int deadlocks = countDeadlocks();
      int[] commitArr = snapshotCommits(counters.commits());
      int[] minRequired = new int[ACTION_COUNT];
      Arrays.fill(minRequired, 1);

      require(failures.isEmpty(), "Unexpected worker failures: " + failures);
      require(counters.unexpected().get() == 0, "unexpected=" + counters.unexpected().get());
      require(deadlocks == 0, "DEADLOCKS=" + deadlocks);
      L079_RaceRejectClassifierGuard.assertPerActionCommitFloor(commitArr, minRequired);

      int swordAnomalies = verifyEquipmentUidIntegrity(db);
      long potionDrift = verifyItemConservation(db, "MAT_Potion_Red", INITIAL_POTION_TOTAL, 0L);
      long oreDrift = verifyItemConservation(
          db, "MAT_Discardable_Ore", INITIAL_ORE_TOTAL, counters.discardedOre().get());
      int dupSlots = verifyNoDuplicateSlots(db);
      int totalCommits = Arrays.stream(commitArr).sum();

      System.out.printf(
          "PASS [2/4]: FULL_SCHEMA_32x200 (%dms) totalCommits=%d commits=%s rejected=%d "
              + "unexpected=%d walReads=%d discardedOre=%d SWORD_ANOMALIES=%d "
              + "POTION_DRIFT=%d ORE_DRIFT=%d DUP_SLOTS=%d DEADLOCKS=%d%n",
          elapsedMs, totalCommits, Arrays.toString(commitArr), counters.rejected().get(),
          counters.unexpected().get(), counters.walReads().get(), counters.discardedOre().get(),
          swordAnomalies, potionDrift, oreDrift, dupSlots, deadlocks);
    }
  }

  private static List<Throwable> executeWorkers(
      Database db,
      BankService bank,
      FeatureDb featureDb,
      InventoryActionDao actionDao,
      StressCounters counters)
      throws Exception {
    var startGate = new CountDownLatch(1);
    var failures = new ArrayList<Throwable>();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    List<Future<Void>> futures = new ArrayList<>(THREADS);
    try {
      for (int t = 0; t < THREADS; t++) {
        final int workerId = t;
        futures.add(pool.submit(() -> {
          startGate.await();
          runWorkerRounds(workerId, db, bank, featureDb, actionDao, counters);
          return null;
        }));
      }
      startGate.countDown();
      collectFutures(futures, failures);
    } finally {
      pool.shutdownNow();
    }
    return failures;
  }

  private static void collectFutures(List<Future<Void>> futures, List<Throwable> failures) {
    for (Future<Void> future : futures) {
      try {
        future.get(120, TimeUnit.SECONDS);
      } catch (Throwable failure) {
        failures.add(failure);
      }
    }
  }

  private static void runWorkerRounds(
      int workerId,
      Database db,
      BankService bank,
      FeatureDb featureDb,
      InventoryActionDao actionDao,
      StressCounters counters) {
    Random rng = new Random(20260079L + workerId * 997L);
    for (int round = 0; round < ROUNDS_PER_THREAD; round++) {
      long charId = rng.nextBoolean() ? CHAR_A : CHAR_B;
      int action = rng.nextInt(ACTION_COUNT);
      try {
        executeSingleAction(action, charId, rng, db, bank, featureDb, actionDao, counters);
        counters.commits().incrementAndGet(action);
      } catch (Throwable failure) {
        classifyWorkerFailure(failure, counters);
      }
    }
  }

  private static void classifyWorkerFailure(Throwable failure, StressCounters counters) {
    try {
      L079_RaceRejectClassifierGuard.classifyOrThrow(failure);
      counters.rejected().incrementAndGet();
    } catch (AssertionError fatal) {
      counters.unexpected().incrementAndGet();
      throw fatal;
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
      StressCounters counters)
      throws Exception {
    switch (action) {
      case 0 -> putEquip(charId, SHARED_CAT, rng, bank);
      case 1 -> takeEquip(charId, SHARED_CAT, rng, bank);
      case 2 -> putMaterial(charId, rng, bank);
      case 3 -> takeMaterial(charId, rng, bank);
      case 4 -> moveBankMaterial(charId, PERSONAL_CAT, SHARED_CAT, rng, bank);
      case 5 -> moveBankMaterial(charId, SHARED_CAT, PERSONAL_CAT, rng, bank);
      case 6 -> swapBagSlots(charId, rng, featureDb);
      case 7 -> discardOre(charId, rng, bank, actionDao, counters.discardedOre());
      case 8 -> readWalPage(db, charId, rng, counters.walReads());
      default -> transferPersonalEquip(charId, rng, bank);
    }
  }

  private static void putEquip(long charId, int cat, Random rng, BankService bank) throws Exception {
    int bagSlot = rng.nextInt(10);
    int bankSlot = rng.nextInt(10);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> bank.putItem(charId, EQUIP_TAB, bagSlot, 1, cat, 0, bankSlot), BUSY_RETRY_BUDGET);
  }

  private static void takeEquip(long charId, int cat, Random rng, BankService bank) throws Exception {
    int bagSlot = rng.nextInt(10);
    int bankSlot = rng.nextInt(10);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> bank.takeItem(charId, cat, 0, bankSlot, 1, EQUIP_TAB, bagSlot), BUSY_RETRY_BUDGET);
  }

  private static void transferPersonalEquip(long charId, Random rng, BankService bank)
      throws Exception {
    if (rng.nextBoolean()) {
      putEquip(charId, PERSONAL_CAT, rng, bank);
    } else {
      takeEquip(charId, PERSONAL_CAT, rng, bank);
    }
  }

  private static void putMaterial(long charId, Random rng, BankService bank) throws Exception {
    int cat = rng.nextBoolean() ? SHARED_CAT : PERSONAL_CAT;
    int bagSlot = rng.nextInt(12);
    int bankSlot = 12 + rng.nextInt(12);
    int count = 1 + rng.nextInt(15);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> bank.putItem(charId, MAT_TAB, bagSlot, count, cat, 0, bankSlot), BUSY_RETRY_BUDGET);
  }

  private static void takeMaterial(long charId, Random rng, BankService bank) throws Exception {
    int cat = rng.nextBoolean() ? SHARED_CAT : PERSONAL_CAT;
    int bagSlot = rng.nextInt(12);
    int bankSlot = 12 + rng.nextInt(12);
    int count = 1 + rng.nextInt(15);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> bank.takeItem(charId, cat, 0, bankSlot, count, MAT_TAB, bagSlot), BUSY_RETRY_BUDGET);
  }

  private static void moveBankMaterial(
      long charId, int fromCat, int toCat, Random rng, BankService bank) throws Exception {
    int actualToCat = rng.nextBoolean() ? toCat : fromCat;
    int fromSlot = 12 + rng.nextInt(12);
    int toSlot = 12 + rng.nextInt(12);
    int count = 1 + rng.nextInt(10);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> bank.moveItem(charId, fromCat, 0, fromSlot, count, actualToCat, 0, toSlot),
        BUSY_RETRY_BUDGET);
  }

  private static void swapBagSlots(long charId, Random rng, FeatureDb featureDb) throws Exception {
    int tab = rng.nextBoolean() ? MAT_TAB : EQUIP_TAB;
    int maxSlot = tab == MAT_TAB ? 12 : 10;
    int src = rng.nextInt(maxSlot);
    int dst = rng.nextInt(maxSlot);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> featureDb.swapSlots(charId, tab, src, dst), BUSY_RETRY_BUDGET);
  }

  private static void discardOre(
      long charId, Random rng, BankService bank, InventoryActionDao actionDao, AtomicLong discarded)
      throws Exception {
    int qty = 1 + rng.nextInt(3);
    if (rng.nextBoolean()) {
      int bagSlot = 20 + rng.nextInt(6);
      InventoryActionDao.Removal res = L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> actionDao.remove(charId, "MATERIAL_TAB", bagSlot, qty), BUSY_RETRY_BUDGET);
      if (res.ok()) {
        discarded.addAndGet(qty);
      }
      return;
    }
    int bankSlot = 26 + rng.nextInt(6);
    L079_BankTxnReadWriteGuard.retryOnBusy(
        () -> bank.removeItem(charId, SHARED_CAT, 0, bankSlot, qty), BUSY_RETRY_BUDGET);
    discarded.addAndGet(qty);
  }

  private static void readWalPage(Database db, long charId, Random rng, AtomicInteger walReads)
      throws Exception {
    List<BankItem> page =
        L079_BankTxnReadWriteGuard.readPageSnapshot(db, charId, rng.nextInt(2), 0);
    require(page.size() <= BankService.SLOTS_PER_PAGE, "WAL page snapshot overflow");
    walReads.incrementAndGet();
  }

  private static void runDualCharSameEquipBurst(Path dbPath) throws Exception {
    try (Database db = openFullSchemaDb(dbPath)) {
      seedDualEquipFixtures(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_A, SHARED_CAT);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      int cloneRounds = 0;
      int winsA = 0;
      int winsB = 0;
      try {
        for (int r = 0; r < DUAL_EQUIP_ROUNDS; r++) {
          int[] outcome = runSingleDualEquipRound(pool, db, bank);
          winsA += outcome[0];
          winsB += outcome[1];
          if (outcome[2] != 1) {
            cloneRounds++;
          }
        }
      } finally {
        pool.shutdownNow();
      }
      require(cloneRounds == 0, "DUAL_CHAR_SAME_EQUIP_50R cloneRounds=" + cloneRounds);
      require(winsA + winsB == DUAL_EQUIP_ROUNDS, "Every round must have exactly 1 winner");
      System.out.printf(
          "PASS [3/4]: DUAL_CHAR_SAME_EQUIP_50R winsA=%d winsB=%d cloneRounds=%d%n",
          winsA, winsB, cloneRounds);
    }
  }

  private static int[] runSingleDualEquipRound(ExecutorService pool, Database db, BankService bank)
      throws Exception {
    resetDualEquipToSharedBank(db);
    var gate = new CountDownLatch(1);
    Future<Boolean> fa = pool.submit(() -> tryGrabSharedSword(gate, bank, CHAR_A));
    Future<Boolean> fb = pool.submit(() -> tryGrabSharedSword(gate, bank, CHAR_B));
    gate.countDown();
    boolean wonA = fa.get(30, TimeUnit.SECONDS);
    boolean wonB = fb.get(30, TimeUnit.SECONDS);
    require(!(wonA && wonB), "Both characters grabbed the same unique sword!");
    int totalCopies = (int) countItemEverywhere(db, "EQ_Burst_Sword");
    return new int[] {wonA ? 1 : 0, wonB ? 1 : 0, totalCopies};
  }

  private static boolean tryGrabSharedSword(CountDownLatch gate, BankService bank, long charId)
      throws Exception {
    gate.await();
    try {
      L079_BankTxnReadWriteGuard.retryOnBusy(
          () -> bank.takeItem(charId, SHARED_CAT, 0, 0, 1, EQUIP_TAB, 0), BUSY_RETRY_BUDGET);
      return true;
    } catch (Throwable failure) {
      L079_RaceRejectClassifierGuard.classifyOrThrow(failure);
      return false;
    }
  }

  private static void runSplitTransferInterleaveBurst(Path dbPath) throws Exception {
    try (Database db = openFullSchemaDb(dbPath)) {
      seedSplitInterleaveFixtures(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_A, PERSONAL_CAT);
      bank.initialize(CHAR_A, SHARED_CAT);
      long initialTotal = countItemEverywhere(db, "MAT_Potion_Red");
      ExecutorService pool = Executors.newFixedThreadPool(4);
      var committed = new AtomicInteger();
      try {
        for (int r = 0; r < SPLIT_INTERLEAVE_ROUNDS; r++) {
          runSingleSplitInterleaveRound(pool, bank, r, committed);
        }
      } finally {
        pool.shutdownNow();
      }
      long totalDelta = countItemEverywhere(db, "MAT_Potion_Red") - initialTotal;
      require(totalDelta == 0L, "SPLIT_TRANSFER_INTERLEAVE_60R totalDelta=" + totalDelta);
      require(committed.get() > 0, "SPLIT_TRANSFER_INTERLEAVE_60R must have commits > 0");
      System.out.printf(
          "PASS [4/4]: SPLIT_TRANSFER_INTERLEAVE_60R committed=%d totalDelta=%d%n",
          committed.get(), totalDelta);
    }
  }

  private static void runSingleSplitInterleaveRound(
      ExecutorService pool, BankService bank, int round, AtomicInteger committed) throws Exception {
    var gate = new CountDownLatch(1);
    List<Future<Void>> tasks = new ArrayList<>(4);
    for (int i = 0; i < 4; i++) {
      final int lane = i;
      tasks.add(pool.submit(() -> {
        gate.await();
        executeSplitLane(bank, lane, round, committed);
        return null;
      }));
    }
    gate.countDown();
    for (Future<Void> f : tasks) {
      f.get(30, TimeUnit.SECONDS);
    }
  }

  private static void executeSplitLane(
      BankService bank, int lane, int round, AtomicInteger committed) {
    int qty = 1 + ((round + lane) % 7);
    try {
      switch (lane) {
        case 0 -> L079_BankTxnReadWriteGuard.retryOnBusy(
            () -> bank.putItem(CHAR_A, MAT_TAB, 0, qty, SHARED_CAT, 0, 0), BUSY_RETRY_BUDGET);
        case 1 -> L079_BankTxnReadWriteGuard.retryOnBusy(
            () -> bank.takeItem(CHAR_A, SHARED_CAT, 0, 0, qty, MAT_TAB, 1), BUSY_RETRY_BUDGET);
        case 2 -> L079_BankTxnReadWriteGuard.retryOnBusy(
            () -> bank.moveItem(CHAR_A, SHARED_CAT, 0, 0, qty, PERSONAL_CAT, 0, 0),
            BUSY_RETRY_BUDGET);
        default -> L079_BankTxnReadWriteGuard.retryOnBusy(
            () -> bank.takeItem(CHAR_A, PERSONAL_CAT, 0, 0, qty, MAT_TAB, 0), BUSY_RETRY_BUDGET);
      }
      committed.incrementAndGet();
    } catch (Throwable failure) {
      L079_RaceRejectClassifierGuard.classifyOrThrow(failure);
    }
  }

  private static Database openFullSchemaDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    L079_BankTxnReadWriteGuard.resetSchemaCache(db);
    db.applySchema();
    createSupplementTables(db);
    InventoryItemBusiness.bind(db, new EquipmentDao(db));
    return db;
  }

  private static void createSupplementTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL DEFAULT 'GENERAL')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT DEFAULT 'COMMON', "
              + "BindType TEXT NOT NULL DEFAULT 'NONE', InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL DEFAULT 1, Discardable TEXT NOT NULL DEFAULT 'true', "
              + "ItemLevel INTEGER DEFAULT 1, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
              + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', "
              + "EquipInfo_Status_value TEXT DEFAULT '', EquipInfo_MaxDurability TEXT DEFAULT '100')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, tab INTEGER NOT NULL, "
              + "stack_count INTEGER NOT NULL CHECK(stack_count > 0), equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, grade TEXT NOT NULL DEFAULT 'COMMON', "
              + "durability REAL NOT NULL DEFAULT 100.0, option_choice TEXT NOT NULL DEFAULT '', "
              + "expire_time TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail("
              + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INTEGER, grade TEXT, "
              + "equip_category TEXT, equip_part TEXT, base_status_id TEXT, attack_power REAL, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL DEFAULT '', "
              + "PRIMARY KEY(instance_id, kind, status_key))");
    }
  }

  private static void seedFullFixtures(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      seedAccountsAndTabs(st);
      for (int i = 1; i <= EQUIP_COUNT; i++) {
        st.execute(
            "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,Discardable,EquipInfo_MaxDurability) "
                + "VALUES(" + (1000 + i) + ",'EQ_Unique_" + i + "','EPIC','NONE','EQUIP_TAB',1,'false','100')");
      }
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,Discardable,EquipInfo_MaxDurability) VALUES "
              + "(2001,'MAT_Potion_Red','COMMON','NONE','MATERIAL_TAB',999,'false','0'),"
              + "(2002,'MAT_Discardable_Ore','COMMON','NONE','MATERIAL_TAB',999,'true','0')");
      seedBagItems(st);
    }
  }

  private static void seedAccountsAndTabs(Statement st) throws SQLException {
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l079_acc','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(" + CHAR_A + "," + ACCOUNT_ID + ",0,'HeroA',1,60,100000),"
            + "(" + CHAR_B + "," + ACCOUNT_ID + ",1,'HeroB',1,60,100000)");
    st.execute(
        "INSERT OR REPLACE INTO inventory_tab_map(code,tab_value,scope) VALUES "
            + "('EQUIP_TAB',0,'GENERAL'),('MATERIAL_TAB',3,'GENERAL')");
  }

  private static void seedBagItems(Statement st) throws SQLException {
    for (int i = 1; i <= EQUIP_COUNT; i++) {
      long owner = i <= 4 ? CHAR_A : CHAR_B;
      int slot = (i - 1) % 4;
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_row_id,item_id,tab,stack_count,equipped,enhance_level,grade,durability,option_choice) "
              + "VALUES(" + owner + "," + SlotKey.of(slot) + "," + slot + "," + (50000 + i)
              + ",0," + (1000 + i) + ",'EQ_Unique_" + i + "',0,1,0," + i + ",'EPIC',100.0,'')");
    }
    for (int s = 0; s < 4; s++) {
      insertBagStack(st, CHAR_A, s, 60000 + s, 2001, "MAT_Potion_Red", 500);
      insertBagStack(st, CHAR_B, s, 61000 + s, 2001, "MAT_Potion_Red", 500);
    }
    for (int s = 0; s < 2; s++) {
      insertBagStack(st, CHAR_A, 20 + s, 70000 + s, 2002, "MAT_Discardable_Ore", 250);
      insertBagStack(st, CHAR_B, 20 + s, 71000 + s, 2002, "MAT_Discardable_Ore", 250);
    }
  }

  private static void initBankAccountsAndOre(Database db, BankService bank) throws Exception {
    L079_BankTxnReadWriteGuard.ensureBankSchemaOnce(db);
    bank.initialize(CHAR_A, PERSONAL_CAT);
    bank.initialize(CHAR_B, PERSONAL_CAT);
    bank.initialize(CHAR_A, SHARED_CAT);
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,2002,'MAT_Discardable_Ore',500,0,'COMMON',100.0,'')";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int s = 26; s < 28; s++) {
        ps.setLong(1, ACCOUNT_ID);
        ps.setInt(2, SHARED_CAT);
        ps.setInt(3, 0);
        ps.setInt(4, s);
        ps.executeUpdate();
      }
    }
  }

  private static void seedDualEquipFixtures(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      seedAccountsAndTabs(st);
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,Discardable,EquipInfo_MaxDurability) "
              + "VALUES(3001,'EQ_Burst_Sword','EPIC','NONE','EQUIP_TAB',1,'false','100')");
    }
  }

  private static void resetDualEquipToSharedBank(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory");
      st.execute("DELETE FROM p8_bank_item");
      st.execute(
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
              + "enhance_level,grade,durability,option_choice) "
              + "VALUES(" + ACCOUNT_ID + "," + SHARED_CAT
              + ",0,0,3001,'EQ_Burst_Sword',1,12,'EPIC',100.0,'')");
    }
  }

  private static void seedSplitInterleaveFixtures(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      seedAccountsAndTabs(st);
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,Grade,BindType,InventoryTab,MaxStackCount,Discardable,EquipInfo_MaxDurability) "
              + "VALUES(2001,'MAT_Potion_Red','COMMON','NONE','MATERIAL_TAB',999,'false','0')");
      insertBagStack(st, CHAR_A, 0, 80001, 2001, "MAT_Potion_Red", 400);
      insertBagStack(st, CHAR_A, 1, 80002, 2001, "MAT_Potion_Red", 200);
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

  private static int verifyEquipmentUidIntegrity(Database db) throws SQLException {
    Map<String, Integer> counts = new HashMap<>();
    Set<Long> serials = new HashSet<>();
    int anomalies = 0;
    try (Connection conn = db.open()) {
      anomalies += scanBagEquip(conn, counts, serials);
      anomalies += scanBankEquip(conn, counts);
    }
    for (int i = 1; i <= EQUIP_COUNT; i++) {
      if (counts.getOrDefault("EQ_Unique_" + i, 0) != 1) {
        anomalies++;
      }
    }
    require(anomalies == 0, "SWORD_ANOMALIES=" + anomalies);
    return anomalies;
  }

  private static int scanBagEquip(
      Connection conn, Map<String, Integer> counts, Set<Long> serials) throws SQLException {
    int anomalies = 0;
    String sql = "SELECT item_id,stack_count,item_serial FROM character_inventory WHERE item_id LIKE 'EQ_Unique_%'";
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (rs.getInt(2) != 1 || (rs.getLong(3) > 0L && !serials.add(rs.getLong(3)))) {
          anomalies++;
        }
        counts.merge(rs.getString(1), 1, Integer::sum);
      }
    }
    return anomalies;
  }

  private static int scanBankEquip(Connection conn, Map<String, Integer> counts) throws SQLException {
    int anomalies = 0;
    String sql = "SELECT item_id,stack_count FROM p8_bank_item WHERE item_id LIKE 'EQ_Unique_%'";
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (rs.getInt(2) != 1) {
          anomalies++;
        }
        counts.merge(rs.getString(1), 1, Integer::sum);
      }
    }
    return anomalies;
  }

  private static long verifyItemConservation(
      Database db, String itemId, long expected, long discarded) throws SQLException {
    long actual = countItemEverywhere(db, itemId);
    long drift = (actual + discarded) - expected;
    require(drift == 0L, itemId + " drift=" + drift + " actual=" + actual + " discarded=" + discarded);
    return drift;
  }

  private static long countItemEverywhere(Database db, String itemId) throws SQLException {
    try (Connection conn = db.open()) {
      long bag = queryLong(
          conn, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE item_id=?", itemId);
      long bank = queryLong(
          conn, "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item WHERE item_id=?", itemId);
      return bag + bank;
    }
  }

  private static long queryLong(Connection conn, String sql, String param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int verifyNoDuplicateSlots(Database db) throws SQLException {
    int dups = 0;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery(
          "SELECT COUNT(*) FROM (SELECT 1 FROM character_inventory WHERE equipped=0 "
              + "GROUP BY character_id,tab,slot_index HAVING COUNT(*) > 1)")) {
        dups += rs.next() ? rs.getInt(1) : 0;
      }
      try (ResultSet rs = st.executeQuery(
          "SELECT COUNT(*) FROM (SELECT 1 FROM p8_bank_item "
              + "GROUP BY owner_id,category,page,slot HAVING COUNT(*) > 1)")) {
        dups += rs.next() ? rs.getInt(1) : 0;
      }
    }
    require(dups == 0, "DUP_SLOTS=" + dups);
    return dups;
  }

  private static int countDeadlocks() {
    long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
    return deadlocked == null ? 0 : deadlocked.length;
  }

  private static int[] snapshotCommits(AtomicIntegerArray commits) {
    int[] out = new int[commits.length()];
    for (int i = 0; i < out.length; i++) {
      out[i] = commits.get(i);
    }
    return out;
  }

  private static void expectAssertionError(Runnable action, String label) {
    try {
      action.run();
    } catch (AssertionError expected) {
      return;
    }
    throw new AssertionError("Expected AssertionError for: " + label);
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
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (Exception cleanupError) {
      System.err.println("Failed to clean temp dir " + root + ": " + cleanupError.getMessage());
    }
  }
}
