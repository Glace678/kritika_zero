// 【模块职责】复现 L081 同装备 16 线程带保护石重鉴定（R3B）并发竞态并验证 L081_ReidentifyConcurrencyGuard 四项守卫。
// 【上游入口与下游输出】独立运行于临时 SQLite 与临时 XML 资源，验证 RepairAndOptionService 基线缺陷及胶囊拦截效果。
// 【线程模型与不变量】20 轮 × 16 线程齐射压测严格断言每轮 wins==1、catLeft==4、protLeft==4；空基线 100% 判定漂移；乐观扣料并发 100% 回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L081_ReidentifyConcurrencyGuard 后编译并执行本类 main 方法复验全部 5 组用例。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L081_ReidentifyConcurrencyGuard;
import org.jfzr.redteam.guards.L081_TradeLockRevisionGuard;

public final class L081_ReidentifySameGearRaceTest {
  private static final long OWNER_ID = 1L;
  private static final long GEAR_ID = 101L;
  private static final long GEAR_UID = 1001L;
  private static final long CATALYST_ROW_ID = 201L;
  private static final long PROTECTOR_ROW_ID = 202L;
  private static final int INITIAL_STACK = 5;
  private static final int THREADS = 16;
  private static final int GUARDED_ROUNDS = 20;

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l081-reid-race-");
    try {
      Path resDir = seedResources(workDir.resolve("res"));
      int[] baseline = runCase1_BaselineR3bRepro(workDir.resolve("baseline.db"), resDir);
      runCase2_GuardedSameGearRace20Rounds(workDir);
      runCase3_EmptyBaselineFailClosed(workDir.resolve("baseline-drift.db"));
      runCase4_OptimisticStackDecrementRollback(workDir.resolve("opt-cas.db"));
      runCase5_TradeLockLinkage(workDir.resolve("trade-lock.db"));
      System.out.println(
          "PASS L081_ReidentifySameGearRaceTest: baseline(wins="
              + baseline[0]
              + ", catLeft="
              + baseline[1]
              + ") guarded("
              + GUARDED_ROUNDS
              + "x"
              + THREADS
              + "t all wins=1 catLeft=4 protLeft=4) emptyBaseline=100%drifted"
              + " optimisticCasRollback=100% tradeLockLinkage=OK");
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static int[] runCase1_BaselineR3bRepro(Path dbPath, Path resDir) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedRaceFixture(db, INITIAL_STACK, INITIAL_STACK);
      RepairAndOptionService service = new RepairAndOptionService(db, resDir);
      var modifiers = new RepairAndOptionService.ReidentifyModifiers("Prot_Weapon", "", Map.of());

      AtomicInteger wins = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      runConcurrent(
          THREADS,
          worker -> {
            try {
              var staged =
                  service.reidentifyWithModifiers(
                      OWNER_ID, 0, 0, "Cat_Weapon", modifiers, 1000L + worker, 0xD73C);
              if (staged.pending()) {
                wins.incrementAndGet();
              }
            } catch (Exception expected) {
              rejected.incrementAndGet();
            }
          });

      int catLeft = queryStackOrZero(db, CATALYST_ROW_ID);
      int protLeft = queryStackOrZero(db, PROTECTOR_ROW_ID);
      check(
          wins.get() == INITIAL_STACK && catLeft == 0 && protLeft == 0,
          "Case1 baseline R3B must reproduce multi-win drain: wins="
              + wins.get()
              + " catLeft="
              + catLeft
              + " protLeft="
              + protLeft);
      return new int[] {wins.get(), catLeft};
    }
  }

  private static void runCase2_GuardedSameGearRace20Rounds(Path workDir) throws Exception {
    for (int round = 1; round <= GUARDED_ROUNDS; round++) {
      Path dbPath = workDir.resolve("guarded-r" + round + ".db");
      try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
        createSchema(db);
        seedRaceFixture(db, INITIAL_STACK, INITIAL_STACK);

        AtomicInteger wins = new AtomicInteger();
        AtomicInteger pendingRejected = new AtomicInteger();
        AtomicInteger winnerWorker = new AtomicInteger(-1);
        runConcurrent(
            THREADS,
            worker -> {
              try {
                boolean won = executeGuardedStageReidentifyTx(db, OWNER_ID, GEAR_ID, worker);
                if (won) {
                  wins.incrementAndGet();
                  winnerWorker.set(worker);
                }
              } catch (IllegalArgumentException rejected) {
                pendingRejected.incrementAndGet();
              } catch (Exception unexpected) {
                throw new RuntimeException(unexpected);
              }
            });

        int catLeft = queryStackOrZero(db, CATALYST_ROW_ID);
        int protLeft = queryStackOrZero(db, PROTECTOR_ROW_ID);
        long pendingCount =
            countRows(db, "pending_reidentify_options", "character_id=1 AND instance_id=101");
        String candidateJson =
            queryString(
                db,
                "SELECT candidate_options_json FROM pending_reidentify_options "
                    + "WHERE character_id=1 AND instance_id=101");
        check(
            wins.get() == 1 && pendingRejected.get() == THREADS - 1,
            "Round " + round + " must have exactly 1 win and 15 rejects, got wins=" + wins.get());
        check(catLeft == 4, "Round " + round + " catLeft must be 4, got " + catLeft);
        check(protLeft == 4, "Round " + round + " protLeft must be 4, got " + protLeft);
        check(pendingCount == 1, "Round " + round + " must store exactly 1 pending row");
        check(
            candidateJson.contains("WorkerOpt_" + winnerWorker.get()),
            "Round " + round + " pending candidate must not be overwritten");

        // Verify normal single-thread lifecycle: cancel/clear pending -> next reidentify succeeds.
        exec(db, "DELETE FROM pending_reidentify_options WHERE character_id=1 AND instance_id=101");
        check(
            executeGuardedStageReidentifyTx(db, OWNER_ID, GEAR_ID, 999),
            "Round " + round + " sequential stage after cancel must succeed");
        check(
            queryStackOrZero(db, CATALYST_ROW_ID) == 3,
            "Round " + round + " sequential stage consumes 1 more catalyst");

        // Verify orphan pending cleanup allows staging for valid gear.
        exec(db, "DELETE FROM pending_reidentify_options WHERE character_id=1");
        exec(
            db,
            "INSERT INTO pending_reidentify_options VALUES("
                + "1, 99999, '{\"Old\":1.0}', '{\"AttackPower\":100.0}', '[]', 'Prot', '', 'Cat', 100)");
        check(
            executeGuardedStageReidentifyTx(db, OWNER_ID, GEAR_ID, 1000),
            "Round " + round + " orphan pending must be purged before staging valid gear");
        check(
            countRows(db, "pending_reidentify_options", "character_id=1 AND instance_id=99999") == 0,
            "Round " + round + " orphan pending row must be deleted");
      }
    }
  }

  private static boolean executeGuardedStageReidentifyTx(
      Database db, long owner, long gearId, int worker) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      L081_ReidentifyConcurrencyGuard.assertReidentifyStageAllowed(
          conn, owner, gearId, candidateId -> gearExistsUnchecked(conn, owner, candidateId));
      int catStack = readStack(conn, owner, CATALYST_ROW_ID);
      int protStack = readStack(conn, owner, PROTECTOR_ROW_ID);
      L081_ReidentifyConcurrencyGuard.decrementStackOptimistic(
          conn, owner, CATALYST_ROW_ID, catStack, 1);
      L081_ReidentifyConcurrencyGuard.decrementStackOptimistic(
          conn, owner, PROTECTOR_ROW_ID, protStack, 1);
      insertPending(conn, owner, gearId, "{\"WorkerOpt_" + worker + "\":50.0}", "{\"AttackPower\":100.0}");
      tx.commit();
      return true;
    }
  }

  private static void runCase3_EmptyBaselineFailClosed(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedRaceFixture(db, INITIAL_STACK, INITIAL_STACK);

      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        // Gear 101 has existing AttackPower=100.0; null and empty baselines MUST drift (fail-closed).
        check(
            L081_ReidentifyConcurrencyGuard.hasBaselineDriftedStrict(conn, GEAR_ID, null),
            "null baseline with existing identified options must return drifted=true");
        check(
            L081_ReidentifyConcurrencyGuard.hasBaselineDriftedStrict(conn, GEAR_ID, Map.of()),
            "empty baseline with existing identified options must return drifted=true");

        // Simulate confirm flow detecting empty-baseline drift and clearing stale pending.
        insertPending(conn, OWNER_ID, GEAR_ID, "{\"Candidate\":999.0}", "");
        boolean drifted =
            L081_ReidentifyConcurrencyGuard.hasBaselineDriftedStrict(conn, GEAR_ID, Map.of());
        RepairAndOptionService.PendingConfirmStatus status;
        if (drifted) {
          deletePending(conn, OWNER_ID, GEAR_ID);
          status = RepairAndOptionService.PendingConfirmStatus.STALE_CLEARED;
        } else {
          status = RepairAndOptionService.PendingConfirmStatus.APPLIED;
        }
        check(
            status == RepairAndOptionService.PendingConfirmStatus.STALE_CLEARED,
            "empty baseline confirm must resolve to STALE_CLEARED");

        // Exact matching baseline -> not drifted.
        check(
            !L081_ReidentifyConcurrencyGuard.hasBaselineDriftedStrict(
                conn, GEAR_ID, Map.of("AttackPower", 100.0)),
            "matching baseline must return drifted=false");

        // Changed option value -> drifted.
        check(
            L081_ReidentifyConcurrencyGuard.hasBaselineDriftedStrict(
                conn, GEAR_ID, Map.of("AttackPower", 101.0)),
            "mismatched baseline value must return drifted=true");

        // Gear with zero identified options + empty baseline -> not drifted.
        check(
            !L081_ReidentifyConcurrencyGuard.hasBaselineDriftedStrict(conn, 999L, Map.of()),
            "empty baseline with empty current options must return drifted=false");
        check(
            !L081_ReidentifyConcurrencyGuard.hasBaselineDriftedStrict(conn, 999L, null),
            "null baseline with empty current options must return drifted=false");
        tx.commit();
      }
      check(
          countRows(db, "pending_reidentify_options", "character_id=1 AND instance_id=101") == 0,
          "STALE_CLEARED must remove stale pending row");
    }
  }

  private static void runCase4_OptimisticStackDecrementRollback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedRaceFixture(db, INITIAL_STACK, 1);

      // 1. Stale expectedStack rolls back entire transaction (including prior gold write).
      boolean rolledBack = false;
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        try (PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET gold=gold-1000 WHERE id=?")) {
          ps.setLong(1, OWNER_ID);
          ps.executeUpdate();
        }
        // Actual stack is 5, pass stale expectedStack=4 -> must throw IllegalStateException.
        L081_ReidentifyConcurrencyGuard.decrementStackOptimistic(
            conn, OWNER_ID, CATALYST_ROW_ID, 4, 1);
        tx.commit();
      } catch (IllegalStateException expected) {
        rolledBack = true;
      }
      check(rolledBack, "stale expectedStack must throw IllegalStateException");
      check(
          queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 50000L,
          "transaction rollback must restore gold on optimistic decrement conflict");
      check(
          queryStackOrZero(db, CATALYST_ROW_ID) == INITIAL_STACK,
          "catalyst stack must remain intact after rollback");

      // 2. Full depletion (stack 1 -> 0) deletes row cleanly.
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        L081_ReidentifyConcurrencyGuard.decrementStackOptimistic(
            conn, OWNER_ID, PROTECTOR_ROW_ID, 1, 1);
        tx.commit();
      }
      check(
          countRows(db, "character_inventory", "id=" + PROTECTOR_ROW_ID) == 0,
          "decrementing stack_count=1 by 1 must delete the row");

      // 3. 16 threads racing with the same stale snapshot expectedStack=5 -> strictly 1 wins.
      AtomicInteger casWins = new AtomicInteger();
      AtomicInteger casRollbacks = new AtomicInteger();
      runConcurrent(
          THREADS,
          worker -> {
            try (Connection conn = db.open();
                WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
              L081_ReidentifyConcurrencyGuard.decrementStackOptimistic(
                  conn, OWNER_ID, CATALYST_ROW_ID, INITIAL_STACK, 1);
              tx.commit();
              casWins.incrementAndGet();
            } catch (IllegalStateException conflict) {
              casRollbacks.incrementAndGet();
            } catch (Exception unexpected) {
              throw new RuntimeException(unexpected);
            }
          });
      check(
          casWins.get() == 1 && casRollbacks.get() == THREADS - 1,
          "16-thread stale-snapshot CAS must yield 1 win and 15 rollbacks, got wins="
              + casWins.get());
      check(
          queryStackOrZero(db, CATALYST_ROW_ID) == INITIAL_STACK - 1,
          "catalyst stack must be decremented strictly once (4)");
    }
  }

  private static void runCase5_TradeLockLinkage(Path dbPath) throws Exception {
    L081_TradeLockRevisionGuard.defaultGuard().clearAll();
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      createSchema(db);
      seedRaceFixture(db, INITIAL_STACK, INITIAL_STACK);

      try (Connection conn = db.open()) {
        L081_TradeLockRevisionGuard.lockTradeItems(conn, "TRADE-L081-REID", OWNER_ID, List.of(GEAR_UID));
      }

      boolean blockedByRow = false;
      try {
        L081_ReidentifyConcurrencyGuard.assertNotInActiveTrade(GEAR_ID);
      } catch (BusinessRejectionException expected) {
        blockedByRow = true;
      }
      check(blockedByRow, "trade-locked gear must be blocked by assertNotInActiveTrade(rowId)");

      boolean blockedByStage = false;
      try (Connection conn = db.open()) {
        L081_ReidentifyConcurrencyGuard.assertReidentifyStageAllowed(
            conn, OWNER_ID, GEAR_ID, id -> true);
      } catch (BusinessRejectionException expected) {
        blockedByStage = true;
      }
      check(blockedByStage, "trade-locked gear must be blocked by assertReidentifyStageAllowed");

      L081_TradeLockRevisionGuard.releaseTradeLock("TRADE-L081-REID");
      L081_ReidentifyConcurrencyGuard.assertNotInActiveTrade(GEAR_ID, GEAR_UID);
    } finally {
      L081_TradeLockRevisionGuard.defaultGuard().clearAll();
    }
  }

  private static void runConcurrent(int threads, IntConsumerChecked task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        final int worker = i;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(start);
                  task.accept(worker);
                }));
      }
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @FunctionalInterface
  private interface IntConsumerChecked {
    void accept(int worker);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new RuntimeException(interrupted);
    }
  }

  private static boolean gearExistsUnchecked(Connection conn, long owner, long gearId) {
    String sql = "SELECT 1 FROM character_inventory WHERE character_id=? AND id=? AND stack_count=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, gearId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    } catch (SQLException e) {
      throw new RuntimeException(e);
    }
  }

  private static int readStack(Connection conn, long owner, long rowId) throws SQLException {
    String sql = "SELECT stack_count FROM character_inventory WHERE character_id=? AND id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Material missing: rowId=" + rowId);
        }
        return rs.getInt(1);
      }
    }
  }

  private static void insertPending(
      Connection conn, long owner, long gearId, String candidateJson, String baselineJson)
      throws SQLException {
    String sql =
        "INSERT INTO pending_reidentify_options("
            + "character_id,instance_id,candidate_options_json,baseline_options_json,"
            + "locked_indices_json,protector_item_id,evaluation_item_id,catalyst_item_id,"
            + "created_at_ms) VALUES(?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, gearId);
      ps.setString(3, candidateJson);
      ps.setString(4, baselineJson);
      ps.setString(5, "[]");
      ps.setString(6, "Prot_Weapon");
      ps.setString(7, "");
      ps.setString(8, "Cat_Weapon");
      ps.setLong(9, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void deletePending(Connection conn, long owner, long gearId) throws SQLException {
    String sql = "DELETE FROM pending_reidentify_options WHERE character_id=? AND instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, gearId);
      ps.executeUpdate();
    }
  }

  private static void createSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INT, level INT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT, ItemLevel TEXT, "
            + "EquipInfo_MaxDurability REAL, EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, "
            + "EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT, "
            + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
            + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
            + "UsableInfo_LimitLevel TEXT)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
            + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
            + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
            + "tab INT, option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE character_equipment(character_id INT, slot TEXT, instance_id INT)");
    exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
    exec(
        db,
        "CREATE TABLE equipment_instance_status("
            + "instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
    exec(
        db,
        "CREATE TABLE pending_reidentify_options("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "candidate_options_json TEXT NOT NULL, baseline_options_json TEXT NOT NULL DEFAULT '', "
            + "locked_indices_json TEXT NOT NULL, protector_item_id TEXT NOT NULL DEFAULT '', "
            + "evaluation_item_id TEXT NOT NULL DEFAULT '', catalyst_item_id TEXT NOT NULL DEFAULT '', "
            + "created_at_ms INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
  }

  private static void seedRaceFixture(Database db, int catalystStack, int protectorStack)
      throws Exception {
    exec(db, "INSERT INTO game_character VALUES(1, 50000, 70)");
    exec(
        db,
        "INSERT INTO equipment_level_status VALUES"
            + "(60,'AttackPower',1.0),(60,'GoodOpt',1.0),(60,'NormalOpt',1.0)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Wep_Rare_60','EQUIPMENT_TAB','MAIN_WEAPON','','60',100.0,'true',NULL,NULL,'','','','','','',''),"
            + "(10,'Cat_Weapon','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)'),"
            + "(11,'Prot_Weapon','CONSUME_TAB','','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','TargetItemType','WEAPON','(1,5)','(50,70)','(60,75)')");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time) VALUES"
            + "(101,1,0,0,1001,0,'Wep_Rare_60',1,'RARE',100.0,1,0,0,'p3:SDB-identify',NULL),"
            + "(201,1,0,0,2001,0,'Cat_Weapon',10,'RARE',0.0,"
            + catalystStack
            + ",0,1,NULL,'2099-01-01 00:00:00'),"
            + "(202,1,1,1,2002,0,'Prot_Weapon',11,'RARE',0.0,"
            + protectorStack
            + ",0,1,NULL,'2099-01-01 00:00:00')");
    exec(
        db,
        "INSERT INTO equipment_instance_status VALUES(101,'STATUS','AttackPower',100.0,'p3:SDB-identify')");
  }

  private static Path seedResources(Path res) throws Exception {
    Path dbDir = res.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Path luaDir = res.resolve("Common/Script/Formula");
    Files.createDirectories(itemDir);
    Files.createDirectories(luaDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyOptionList.xml"),
        "<root><item><item value=\"/Database/IdentifyPools.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyPools.xml"),
        "<root><item>"
            + "<item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/><EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"NormalOpt\"/><ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item></Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item><LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(1, 1)\"/>"
            + "<Statuses><item><IncreaseType value=\"ADD\"/><Id value=\"GoodOpt\"/><ValueRange value=\"(50, 50)\"/><Probability value=\"1.0\"/></item></Statuses></item></GoodOptionDetails></item>"
            + "</item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"RARE\"/>"
            + "<LevelRange value=\"(1, 100)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long countRows(Database db, String table, String where) throws Exception {
    return queryLong(db, "SELECT COUNT(*) FROM " + table + " WHERE " + where);
  }

  private static int queryStackOrZero(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L081_ReidentifySameGearRaceTest FAILED: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    } catch (Exception ignored) {
      // Temp directory cleanup best-effort.
    }
  }
}
