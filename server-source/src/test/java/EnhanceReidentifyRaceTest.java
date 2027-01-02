// 【模块职责】固化靶场 3A/3B/3C 重鉴定基线竞态缺陷复现与 L081_ReidentifyRevisionGuard 防护胶囊全量验证。
// 【上游入口与下游输出】驱动 RepairAndOptionService、TradeTransactionService 与 L081_ReidentifyRevisionGuard，核对 SQLite 事务结果。
// 【线程模型与不变量】独立临时 SQLite 库与最小资源目录；16 线程 CyclicBarrier 压测不修改任何存量生产文件或原版权重池。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更重鉴定暂存逻辑或 L081 胶囊后必须重跑本套件确认 6/6 全绿。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L081_ReidentifyRevisionGuard;

public final class EnhanceReidentifyRaceTest {
  private static final long OWNER_ID = 101L;
  private static final long PARTNER_ID = 102L;
  private static final long GEAR1_ID = 5101L;
  private static final long GEAR2_ID = 5102L;
  private static final long CAT_GOOD_ID = 5201L;
  private static final long CAT_ALL_ID = 5202L;
  private static final long PROTECT_ID = 5203L;
  private static final String PROTECTOR_ITEM_ID = "Reidentify_Protect_01";
  private static final RepairAndOptionService.ReidentifyModifiers WITH_PROTECTOR =
      new RepairAndOptionService.ReidentifyModifiers(PROTECTOR_ITEM_ID, "", Map.of());

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l081-enhance-reidentify-race-");
    Path resDir = seedResources(tmpDir.resolve("res"));
    verifyBaseline3AStaleRollback(tmpDir.resolve("b3a.db"), resDir);
    verifyGuard3ARevisionRejectAndTxClear(tmpDir.resolve("g3a.db"), resDir);
    verifyBaseline3BConcurrentOverwrite(tmpDir.resolve("b3b.db"), resDir);
    verifyGuard3BConcurrentSingleWinner(tmpDir.resolve("g3b.db"), resDir);
    verifyBaseline3COrphanDeadlock(tmpDir.resolve("b3c.db"), resDir);
    verifyGuard3COrphanPurgeAndAdvance(tmpDir.resolve("g3c.db"), resDir);
    System.out.println("ALL L081 RANGE 3A/3B/3C BASELINE & GUARD TESTS PASSED (6/6)!");
  }

  private static void verifyBaseline3AStaleRollback(Path dbPath, Path resDir) throws Exception {
    try (Database db = openAndSeed(dbPath)) {
      var svc = new RepairAndOptionService(db, resDir);
      var immediate = svc.reidentifyWithModifiers(OWNER_ID, 0, 1, "Reidentify_AllGood_01", null, 10L);
      req(immediate.instance() == GEAR2_ID && !immediate.pending(),
          "3A contract: no-protector reidentify must apply immediately without pending");
      req(pendingCount(db, OWNER_ID) == 0, "3A contract: no-protector must leave 0 pending rows");
      req(queryStats(db, GEAR2_ID).equals("AttackPower=10.0;CriticalDamage=88.0;"),
          "3A contract: no-protector must write rolled options immediately");

      var staged = svc.reidentifyWithModifiers(
          OWNER_ID, 0, 0, "Reidentify_AllGood_01", WITH_PROTECTOR, 11L);
      req(staged.instance() == GEAR1_ID && staged.pending(), "3A contract: protector must stage gear1");
      req(pendingCount(db, OWNER_ID) == 1, "3A contract: protector must create 1 pending row");
      svc.reassignNative(OWNER_ID, GEAR1_ID, CAT_ALL_ID, 22L);
      String statsB = queryStats(db, GEAR1_ID);
      req(statsB.equals("AttackSpeed=12.0;HitRating=55.0;"), "3A contract expected B: " + statsB);
      req(pendingCount(db, OWNER_ID) == 0, "3A contract: reassignNative must clear pending in tx");
      req(svc.confirmPendingReidentify(OWNER_ID, null, true) == null,
          "3A contract: confirm after reassignNative must return null");

      var stagedAgain = svc.reidentifyWithModifiers(
          OWNER_ID, 0, 0, "Reidentify_AllGood_01", WITH_PROTECTOR, 12L);
      req(stagedAgain.pending() && pendingCount(db, OWNER_ID) == 1,
          "3A contract: second protected stage must create pending row");
      mutateGearOptions(db, GEAR1_ID, "AttackSpeed", 99.0);
      var drifted = svc.confirmPendingReidentify(OWNER_ID, GEAR1_ID, true);
      req(drifted != null
              && !drifted.confirmed()
              && drifted.status() == RepairAndOptionService.PendingConfirmStatus.STALE_CLEARED,
          "3A contract: baseline drift must return STALE_CLEARED");
      req(pendingCount(db, OWNER_ID) == 0, "3A contract: drifted pending must be cleared");
      req(queryStats(db, GEAR1_ID).equals("AttackSpeed=99.0;HitRating=55.0;"),
          "3A contract: baseline drift must not overwrite current options, got: "
              + queryStats(db, GEAR1_ID));
    }
    System.out.println(
        "PASS [1/6]: Contract 3A verified (no-protector immediate, reassign clears pending, drift rejected)");
  }

  private static void verifyGuard3ARevisionRejectAndTxClear(Path dbPath, Path resDir) throws Exception {
    try (Database db = openAndSeed(dbPath)) {
      var svc = new RepairAndOptionService(db, resDir);
      String digestBefore =
          TradeModels.runImmediate(
              db,
              conn -> L081_ReidentifyRevisionGuard.computeOptionRevisionDigest(conn, OWNER_ID, GEAR1_ID));
      var staged = svc.reidentifyWithModifiers(
          OWNER_ID, 0, 0, "Reidentify_AllGood_01", WITH_PROTECTOR, 11L);
      req(staged.pending() && pendingCount(db, OWNER_ID) == 1,
          "3A guard expected 1 protected pending row");
      TradeModels.runImmediate(
          db,
          conn -> {
            L081_ReidentifyRevisionGuard.recordPendingRevision(conn, OWNER_ID, GEAR1_ID, digestBefore);
            return null;
          });
      mutateGearOptions(db, GEAR1_ID, "AttackPower", 999.0);
      String statsB = queryStats(db, GEAR1_ID);
      req(statsB.equals("AttackPower=999.0;CriticalRating=45.0;"), "3A guard expected drifted stats: " + statsB);

      boolean rejected = false;
      try {
        TradeModels.runImmediate(
            db,
            conn -> {
              L081_ReidentifyRevisionGuard.verifyOptionRevisionUnchanged(conn, OWNER_ID, GEAR1_ID, null);
              return null;
            });
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      req(rejected, "3A guard must reject stale pending when gear options drifted");
      req(statsB.equals(queryStats(db, GEAR1_ID)), "3A guard must keep drifted stats intact (0 rollback)");

      int cleared =
          TradeModels.runImmediate(
              db, conn -> L081_ReidentifyRevisionGuard.clearPendingInTx(conn, OWNER_ID, GEAR1_ID));
      req(cleared == 1, "3A guard clearPendingInTx must remove 1 pending row");
      req(pendingCount(db, OWNER_ID) == 0, "3A guard pending table empty after tx clear");
      req(svc.confirmPendingReidentify(OWNER_ID, null, true) == null, "3A guard confirm returns null");
    }
    System.out.println("PASS [2/6]: Guard 3A verified (revision mismatch rejected, 0 rollback, tx clear OK)");
  }

  private static void verifyBaseline3BConcurrentOverwrite(Path dbPath, Path resDir) throws Exception {
    try (Database db = openAndSeed(dbPath)) {
      setStackCount(db, CAT_GOOD_ID, 2);
      setStackCount(db, PROTECT_ID, 2);
      var svc = new RepairAndOptionService(db, resDir);
      int threads = 16;
      AtomicInteger successes = new AtomicInteger();
      runConcurrent(
          threads,
          idx -> {
            try {
              svc.reidentifyWithModifiers(
                  OWNER_ID, 0, 0, "Reidentify_AllGood_01", WITH_PROTECTOR, 100L + idx);
              successes.incrementAndGet();
            } catch (Exception ignoredExpected) {
              // Concurrent callers fail once catalysts/protectors are exhausted or busy.
            }
          });
      long remaining = stackCount(db, CAT_GOOD_ID);
      long pendingRows = pendingCount(db, OWNER_ID);
      req(successes.get() == 2, "3B contract expected 2 same-gear protected wins, got " + successes.get());
      req(remaining == 0, "3B contract expected 2 catalysts deducted (0 left), got " + remaining);
      req(pendingRows == 1, "3B contract leaves 1 active pending row for gear1");

      restoreConsumeStack(db, CAT_GOOD_ID, 0, 95201L, 102, "Reidentify_AllGood_01", 1);
      restoreConsumeStack(db, PROTECT_ID, 2, 95203L, 104, PROTECTOR_ITEM_ID, 1);
      boolean secondGearRejected = false;
      try {
        svc.reidentifyWithModifiers(OWNER_ID, 0, 1, "Reidentify_AllGood_01", WITH_PROTECTOR, 200L);
      } catch (IllegalArgumentException expected) {
        secondGearRejected =
            expected.getMessage() != null
                && expected.getMessage().contains("Another equipment has a pending reidentify");
      }
      req(secondGearRejected,
          "3B contract: ensureSingleActivePending must reject staging gear2 while gear1 is pending");
      req(stackCount(db, CAT_GOOD_ID) == 1 && stackCount(db, PROTECT_ID) == 1,
          "3B contract: rejected second-gear stage must not consume catalyst or protector");
      req(pendingCount(db, OWNER_ID) == 1, "3B contract: pending count stays 1 after rejection");
    }
    System.out.println(
        "PASS [3/6]: Contract 3B verified (protected concurrency + ensureSingleActivePending rejects gear2)");
  }

  private static void verifyGuard3BConcurrentSingleWinner(Path dbPath, Path resDir) throws Exception {
    try (Database db = openAndSeed(dbPath)) {
      setStackCount(db, CAT_GOOD_ID, 2);
      ensurePendingAndRevisionTables(db);
      int threads = 16;
      AtomicInteger successes = new AtomicInteger();
      AtomicInteger rejectedByGuard = new AtomicInteger();
      runConcurrent(
          threads,
          idx -> {
            try {
              TradeModels.runImmediate(
                  db,
                  conn -> {
                    L081_ReidentifyRevisionGuard.assertNoActivePending(conn, OWNER_ID, GEAR1_ID);
                    String digest =
                        L081_ReidentifyRevisionGuard.computeOptionRevisionDigest(conn, OWNER_ID, GEAR1_ID);
                    decrementCatalystInTx(conn, OWNER_ID, CAT_GOOD_ID);
                    insertPendingInTx(conn, OWNER_ID, GEAR1_ID, "{\"AttackPower\":" + (10 + idx) + ".0}", 1000L + idx);
                    L081_ReidentifyRevisionGuard.recordPendingRevision(conn, OWNER_ID, GEAR1_ID, digest);
                    return null;
                  });
              successes.incrementAndGet();
            } catch (IllegalArgumentException rejected) {
              if (rejected.getMessage() != null && rejected.getMessage().contains("Active pending")) {
                rejectedByGuard.incrementAndGet();
              } else {
                throw new AssertionError("Unexpected IllegalArgumentException: " + rejected.getMessage(), rejected);
              }
            }
          });
      long remaining = stackCount(db, CAT_GOOD_ID);
      req(successes.get() == 1, "3B guard must allow exactly 1 winner, got " + successes.get());
      req(rejectedByGuard.get() == threads - 1, "3B guard must reject 15 callers, got " + rejectedByGuard.get());
      req(remaining == 1, "3B guard must deduct exactly 1 catalyst (1 left), got " + remaining);
      req(pendingCount(db, OWNER_ID) == 1, "3B guard must preserve 1 unoverwritten pending row");
    }
    System.out.println("PASS [4/6]: Guard 3B verified (16 threads -> 1 win, 15 rejected, 1 catalyst deducted, 0 overwrite)");
  }

  private static void verifyBaseline3COrphanDeadlock(Path dbPath, Path resDir) throws Exception {
    try (Database db = openAndSeed(dbPath)) {
      var optSvc = new RepairAndOptionService(db, resDir);
      var tradeSvc = new TradeTransactionService(db);
      var staged = optSvc.reidentifyWithModifiers(
          OWNER_ID, 0, 0, "Reidentify_AllGood_01", WITH_PROTECTOR, 31L);
      req(staged.pending() && pendingCount(db, OWNER_ID) == 1, "3C contract: gear1 staged");

      boolean blocked = false;
      try {
        optSvc.reidentifyWithModifiers(OWNER_ID, 0, 1, "Reidentify_AllGood_01", WITH_PROTECTOR, 32L);
      } catch (IllegalArgumentException expected) {
        blocked =
            expected.getMessage() != null
                && expected.getMessage().contains("Another equipment has a pending reidentify");
      }
      req(blocked, "3C contract: second gear must be blocked by ensureSingleActivePending");

      var session = tradeSvc.beginOpenTrade(OWNER_ID, PARTNER_ID, "TradePartner");
      tradeSvc.putItem(OWNER_ID, session.tradeId(), 0, 0, 1, 0L);

      var healed = optSvc.confirmPendingReidentify(OWNER_ID, null, true);
      req(healed != null
              && !healed.confirmed()
              && healed.status() == RepairAndOptionService.PendingConfirmStatus.STALE_CLEARED,
          "3C contract: escrowed orphan pending must self-heal as STALE_CLEARED without deadlock");
      req(pendingCount(db, OWNER_ID) == 0, "3C contract: orphan gear1 row removed after self-heal");
    }
    System.out.println(
        "PASS [5/6]: Contract 3C verified (single-pending enforced, escrowed orphan self-heals STALE_CLEARED)");
  }

  private static void verifyGuard3COrphanPurgeAndAdvance(Path dbPath, Path resDir) throws Exception {
    try (Database db = openAndSeed(dbPath)) {
      var optSvc = new RepairAndOptionService(db, resDir);
      var tradeSvc = new TradeTransactionService(db);
      stageGear1WithLegacyOrphanGear2(db, optSvc, tradeSvc);

      var selection =
          TradeModels.runImmediate(
              db,
              conn -> L081_ReidentifyRevisionGuard.purgeOrphanAndSelectValidPending(conn, OWNER_ID, null));
      req(selection.purgedInstanceIds().equals(List.of(GEAR2_ID)),
          "3C guard must purge orphan gear2, purged=" + selection.purgedInstanceIds());
      req(selection.active() != null && selection.active().instanceId() == GEAR1_ID,
          "3C guard must advance to valid gear1");

      var confirmed = optSvc.confirmPendingReidentify(OWNER_ID, selection.active().instanceId(), true);
      req(confirmed != null && confirmed.confirmed() && confirmed.instance() == GEAR1_ID,
          "3C guard must cleanly confirm gear1 after orphan purge");
      req(pendingCount(db, OWNER_ID) == 0, "3C guard leaves 0 pending rows after gear1 confirm");
      req(
          queryStats(db, GEAR1_ID).equals("AttackPower=10.0;CriticalDamage=88.0;"),
          "3C guard gear1 stats applied: " + queryStats(db, GEAR1_ID));
    }
    System.out.println("PASS [6/6]: Guard 3C verified (orphan gear2 purged, gear1 confirmed, 0 deadlock)");
  }

  private static void stageGear1WithLegacyOrphanGear2(
      Database db, RepairAndOptionService optSvc, TradeTransactionService tradeSvc) throws Exception {
    optSvc.reidentifyWithModifiers(OWNER_ID, 0, 0, "Reidentify_AllGood_01", WITH_PROTECTOR, 31L);
    TradeModels.runImmediate(
        db,
        conn -> {
          insertPendingInTx(
              conn,
              OWNER_ID,
              GEAR2_ID,
              "{\"AttackPower\":10.0,\"CriticalDamage\":88.0}",
              System.currentTimeMillis() + 1000L);
          return null;
        });
    req(pendingCount(db, OWNER_ID) == 2, "both gear1 and legacy orphan gear2 present");
    var session = tradeSvc.beginOpenTrade(OWNER_ID, PARTNER_ID, "TradePartner");
    tradeSvc.putItem(OWNER_ID, session.tradeId(), 0, 1, 1, 0L);
  }

  @FunctionalInterface
  private interface IndexedTask {
    void run(int index) throws Exception;
  }

  private static void runConcurrent(int threads, IndexedTask task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CyclicBarrier barrier = new CyclicBarrier(threads);
    List<Future<?>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  task.run(idx);
                  return null;
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static Database openAndSeed(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    seedDb(db);
    return db;
  }

  private static void seedDb(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      ensureColumn(conn, st, "character_inventory", "expire_time", "TEXT DEFAULT NULL");
      ensureColumn(conn, st, "game_character", "dia", "INTEGER NOT NULL DEFAULT 0");
      ensureColumn(conn, st, "game_character", "delete_at", "TEXT DEFAULT NULL");
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'l081_a',''),(11,'l081_b','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(101,10,0,'L081Hero',1,60,50000),(102,11,0,'TradePartner',1,60,50000)");
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_Identified TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
              + "EquipInfo_SpecificIdentifyTableId TEXT, UsableInfo_UseEffect TEXT, "
              + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT, "
              + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT, "
              + "UsableInfo_LimitLevel TEXT, Grade TEXT, MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '', "
              + "EquipInfo_BaseStatusId TEXT DEFAULT '', BindType TEXT DEFAULT 'NONE')");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Weapon_L081_01','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'true',NULL,NULL,'','','','','','','','RARE',1,0,'','','NONE'),"
              + "(102,'Reidentify_AllGood_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','NONE'),"
              + "(103,'Reidentify_All_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_ALL','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','NONE'),"
              + "(104,'Reidentify_Protect_01','CONSUME_TAB','','1',0.0,'',NULL,NULL,'','REIDENTIFY_PROTECT','TargetItemType','ALL','(0,0)','(0,0)','(0,0)','RARE',99,0,'','','NONE')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES"
              + "(5101,101,0,95101,101,'Weapon_L081_01',0,0,1,0,0,'RARE',100.0,'p3:SDB-identify',NULL),"
              + "(5102,101,1,95102,101,'Weapon_L081_01',0,1,1,0,0,'RARE',100.0,'p3:SDB-identify',NULL),"
              + "(5201,101,0,95201,102,'Reidentify_AllGood_01',1,0,10,0,0,'RARE',0,'',NULL),"
              + "(5202,101,1,95202,103,'Reidentify_All_01',1,1,10,0,0,'RARE',0,'',NULL),"
              + "(5203,101,2,95203,104,'Reidentify_Protect_01',1,2,10,0,0,'RARE',0,'',NULL)");
      st.execute(
          "INSERT INTO equipment_instance_status VALUES"
              + "(5101,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5101,'STATUS','CriticalRating',45.0,'p3:SDB-identify'),"
              + "(5102,'STATUS','AttackPower',123.5,'p3:SDB-identify'),"
              + "(5102,'STATUS','CriticalRating',45.0,'p3:SDB-identify')");
    }
  }

  private static void ensureColumn(Connection conn, Statement st, String table, String col, String def)
      throws Exception {
    if (!TradeModels.columnExists(conn, table, col)) {
      st.execute("ALTER TABLE " + table + " ADD COLUMN " + col + " " + def);
    }
  }

  private static void ensurePendingAndRevisionTables(Database db) throws Exception {
    TradeModels.runImmediate(
        db,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS pending_reidentify_options("
                    + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,"
                    + "candidate_options_json TEXT NOT NULL, locked_indices_json TEXT NOT NULL,"
                    + "protector_item_id TEXT NOT NULL DEFAULT '', evaluation_item_id TEXT NOT NULL DEFAULT '',"
                    + "catalyst_item_id TEXT NOT NULL DEFAULT '', created_at_ms INTEGER NOT NULL,"
                    + "PRIMARY KEY(character_id, instance_id))");
          }
          L081_ReidentifyRevisionGuard.ensureRevisionTable(conn);
          return null;
        });
  }

  private static void decrementCatalystInTx(Connection conn, long owner, long rowId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE character_inventory SET stack_count=stack_count-1 "
                + "WHERE id=? AND character_id=? AND stack_count>0")) {
      ps.setLong(1, rowId);
      ps.setLong(2, owner);
      if (ps.executeUpdate() != 1) {
        throw new IllegalArgumentException("Missing eligible reforge catalyst");
      }
    }
  }

  private static void insertPendingInTx(
      Connection conn, long owner, long instanceId, String json, long ts) throws Exception {
    String sql =
        "INSERT INTO pending_reidentify_options("
            + "character_id,instance_id,candidate_options_json,locked_indices_json,"
            + "protector_item_id,evaluation_item_id,catalyst_item_id,created_at_ms) "
            + "VALUES(?,?,?,'[]','','','Reidentify_AllGood_01',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, instanceId);
      ps.setString(3, json);
      ps.setLong(4, ts);
      ps.executeUpdate();
    }
  }

  private static void mutateGearOptions(
      Database db, long instanceId, String statusKey, double newValue) throws Exception {
    TradeModels.runImmediate(
        db,
        conn -> {
          String sql =
              "UPDATE equipment_instance_status SET value=? "
                  + "WHERE instance_id=? AND kind='STATUS' AND status_key=? AND source='p3:SDB-identify'";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setDouble(1, newValue);
            ps.setLong(2, instanceId);
            ps.setString(3, statusKey);
            req(ps.executeUpdate() == 1, "expected 1 mutated option row for " + statusKey);
          }
          return null;
        });
  }

  private static void restoreConsumeStack(
      Database db, long id, int slot, long serial, int itemRowId, String itemId, int count)
      throws Exception {
    TradeModels.runImmediate(
        db,
        conn -> {
          String sql =
              "INSERT OR REPLACE INTO character_inventory("
                  + "id,character_id,slot_key,item_serial,item_row_id,item_id,tab,slot_index,"
                  + "stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) "
                  + "VALUES(?,?,?,?,?,?,1,?,?,0,0,'RARE',0,'',NULL)";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, id);
            ps.setLong(2, OWNER_ID);
            ps.setInt(3, slot);
            ps.setLong(4, serial);
            ps.setInt(5, itemRowId);
            ps.setString(6, itemId);
            ps.setInt(7, slot);
            ps.setInt(8, count);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static void setStackCount(Database db, long id, int count) throws Exception {
    TradeModels.runImmediate(
        db,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement("UPDATE character_inventory SET stack_count=? WHERE id=?")) {
            ps.setInt(1, count);
            ps.setLong(2, id);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static long stackCount(Database db, long id) throws Exception {
    return queryLong(
        db, "SELECT COALESCE((SELECT stack_count FROM character_inventory WHERE id=" + id + "), 0)");
  }

  private static long pendingCount(Database db, long owner) throws Exception {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "pending_reidentify_options")) {
        return 0L;
      }
    }
    return queryLong(db, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=" + owner);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryStats(Database db, long instanceId) throws Exception {
    StringBuilder sb = new StringBuilder();
    String sql =
        "SELECT status_key, value FROM equipment_instance_status "
            + "WHERE instance_id=? AND kind='STATUS' AND source='p3:SDB-identify' "
            + "ORDER BY status_key";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          sb.append(rs.getString(1)).append('=').append(rs.getDouble(2)).append(';');
        }
      }
    }
    return sb.toString();
  }

  private static void req(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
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
        "<root><item><item value=\"/Database/IdentifyTest.xml\"/></item></root>");
    Files.writeString(
        dbDir.resolve("IdentifyTest.xml"),
        "<root><item><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"RARE\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"HitRating\"/>"
            + "<ValueRange value=\"(55, 55)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackSpeed\"/>"
            + "<ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></OptionDetails>"
            + "<GoodOptionDetails><item>"
            + "<LevelRange value=\"(1, 100)\"/><StatusCountRange value=\"(2, 2)\"/>"
            + "<EventOptionCountRange value=\"(0, 0)\"/><MasteryStatusCountRange value=\"(0, 0)\"/>"
            + "<Statuses>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"AttackPower\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>"
            + "<item><IncreaseType value=\"ADD\"/><Id value=\"CriticalDamage\"/>"
            + "<ValueRange value=\"(88, 88)\"/><Probability value=\"1.0\"/></item>"
            + "</Statuses></item></GoodOptionDetails></item></item></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }
}
