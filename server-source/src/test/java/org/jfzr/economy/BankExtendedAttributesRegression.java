// 【模块职责】验证仓库 6 类装备扩展属性统一快照迁移、无条件保底拦截及并发/回滚/重放守恒。
// 【上游入口与下游输出】直接调用 BankService，在独立临时 SQLite 库中核对个人仓、共享仓与 7 张扩展表。
// 【线程模型与不变量】并发测试通过双线程同步屏障验证写锁互斥与资产守恒，系统属性在 finally 中还原。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部断言通过。
package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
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

public final class BankExtendedAttributesRegression {
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 102L;
  private static final long SERIAL_A = 9010L;
  private static final long SERIAL_B = 9011L;

  private BankExtendedAttributesRegression() {}

  public static void main(String[] args) throws Exception {
    verifyFullRoundTripAndSharedTransfer();
    verifyGivenNameOnlyGuards();
    verifyGivenNameSerialIndexAnd64BitRoundTrip();
    verifyUnconditionalPityGuard();
    verifyConcurrencyRollbackAndReplay();
    verifyLegacySchemaWithoutItemSerial();
    System.out.println("BANK_EXTENDED_ATTRIBUTES_REGRESSION PASS");
  }

  private static void verifyFullRoundTripAndSharedTransfer() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-ext-roundtrip-");
    Path dbPath = tmpDir.resolve("bank-ext.db");
    try (Database db = openDb(dbPath, true)) {
      setupFullSchema(db);
      seedFullFixtures(db);
      var bank = new BankService(db);

      String snapA = captureAllExtState(db, CHAR_A, 2010L);
      String snapB = captureAllExtState(db, CHAR_A, 2011L);
      require(!snapA.equals(snapB), "test fixtures A and B must differ");

      // Partial deposit of customized stackable item (2013, count=5, has dye) must be rejected.
      expectReject(
          () -> bank.putItem(CHAR_A, 3, 13, 2, 0, 0, 9), "partial deposit of customized stack");
      // Deposit plain item (2012), ensure customized item (2010) cannot merge onto it.
      bank.putItem(CHAR_A, 0, 12, 1, 1, 0, 4);
      expectReject(
          () -> bank.putItem(CHAR_A, 0, 10, 1, 1, 0, 4), "customized item merged onto plain");
      bank.takeItem(CHAR_A, 1, 0, 4, 1, 0, 12);

      // Personal bank deposit -> in-bank empty-slot move -> cross-bank move to shared bank.
      var depA = bank.putItem(CHAR_A, 0, 10, 1, 0, 0, 0);
      long bankIdA = depA.bankAfter().id();
      assertZeroExtRowsForInstance(db, CHAR_A, 2010L, SERIAL_A);
      require(countRows(db, "p8_bank_item_ext_attr") == 12, "expected 12 ext attr rows for A");

      var moveEmpty = bank.moveItem(CHAR_A, 0, 0, 0, 1, 0, 0, 5);
      require(moveEmpty.toAfter().id() == bankIdA, "empty move changed bank_item_id");
      var moveShared = bank.moveItem(CHAR_A, 0, 0, 5, 1, 1, 0, 0);
      require(moveShared.toAfter().id() == bankIdA, "cross-bank empty move changed bank_item_id");

      // Deposit B into shared bank slot 1, verify plain item cannot merge onto customized bank slot.
      bank.putItem(CHAR_A, 0, 11, 1, 1, 0, 1);
      assertZeroExtRowsForInstance(db, CHAR_A, 2011L, SERIAL_B);
      expectReject(
          () -> bank.putItem(CHAR_A, 0, 12, 1, 1, 0, 0), "plain item merged onto customized");

      // Swap shared bank slot 0 (A) and slot 1 (B).
      var swap = bank.moveItem(CHAR_A, 1, 0, 0, 1, 1, 0, 1);
      require(swap.toAfter().id() != bankIdA, "swap expected new bank_item_id");
      require(countRows(db, "p8_bank_item_ext_attr") == 24, "swap leaked ext attr rows");

      // Withdrawing customized bank item onto occupied plain bag slot 12 must be rejected.
      expectReject(
          () -> bank.takeItem(CHAR_A, 1, 0, 1, 1, 0, 12), "withdraw customized onto plain bag");

      // Withdraw A (at slot 1) to CHAR_B bag slot 20, and B (at slot 0) to CHAR_A bag slot 21.
      var wdA = bank.takeItem(CHAR_B, 1, 0, 1, 1, 0, 20);
      var wdB = bank.takeItem(CHAR_A, 1, 0, 0, 1, 0, 21);
      long newSerialA = findBagItemSerial(db, CHAR_B, wdA.bagAfter().id());
      long newSerialB = findBagItemSerial(db, CHAR_A, wdB.bagAfter().id());
      require(newSerialA > 0L && newSerialA != SERIAL_A, "A expected fresh positive item_serial");
      require(newSerialB > 0L && newSerialB != SERIAL_B, "B expected fresh positive item_serial");
      require(
          captureAllExtState(db, CHAR_B, wdA.bagAfter().id()).equals(snapA),
          "restored ext attrs mismatch for A on CHAR_B");
      require(
          captureAllExtState(db, CHAR_A, wdB.bagAfter().id()).equals(snapB),
          "restored ext attrs mismatch for B on CHAR_A");
      assertZeroExtRowsForInstance(db, CHAR_A, 2010L, SERIAL_A);
      assertZeroExtRowsForInstance(db, CHAR_A, 2011L, SERIAL_B);
      require(countRows(db, "p8_bank_item") == 0, "p8_bank_item not empty after full withdraw");
      require(countRows(db, "p8_bank_item_status") == 0, "p8_bank_item_status not empty");
      require(countRows(db, "p8_bank_item_ext_attr") == 0, "p8_bank_item_ext_attr not empty");

      // Plain bank item cannot merge onto customized bag slot (CHAR_A slot 21).
      bank.putItem(CHAR_A, 0, 12, 1, 0, 0, 2);
      expectReject(
          () -> bank.takeItem(CHAR_A, 0, 0, 2, 1, 0, 21), "plain withdraw merged onto customized");
      bank.takeItem(CHAR_A, 0, 0, 2, 1, 0, 12);

      // Deposit customized stackable item (2013) whole stack, then removeItem -> cascade deletes ext snapshot.
      bank.putItem(CHAR_A, 3, 13, 5, 0, 0, 3);
      require(countRows(db, "p8_bank_item_ext_attr") == 1, "expected 1 dye ext row for 2013");
      expectReject(
          () -> bank.moveItem(CHAR_A, 0, 0, 3, 2, 0, 0, 4), "partial move of customized bank item");
      expectReject(
          () -> bank.takeItem(CHAR_A, 0, 0, 3, 2, 3, 13), "partial withdraw of customized bank item");
      bank.removeItem(CHAR_A, 0, 0, 3, 5);
      require(countRows(db, "p8_bank_item_ext_attr") == 0, "removeItem left orphan ext attr rows");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyUnconditionalPityGuard() throws Exception {
    // Mode 1: singleplayer.rebalance.enabled = false
    runPityGuardCheck(false, false);
    // Mode 2: jfzr.ledger.legacyFallback = true (with solo enabled)
    runPityGuardCheck(true, true);
  }

  private static void runPityGuardCheck(boolean soloEnabled, boolean legacyFallback)
      throws Exception {
    String prevProp = System.getProperty("jfzr.ledger.legacyFallback");
    Path tmpDir = Files.createTempDirectory("bank-pity-guard-");
    Path dbPath = tmpDir.resolve("bank-pity.db");
    try {
      if (legacyFallback) {
        System.setProperty("jfzr.ledger.legacyFallback", "true");
      } else {
        System.clearProperty("jfzr.ledger.legacyFallback");
      }
      try (Database db = openDb(dbPath, soloEnabled)) {
        setupFullSchema(db);
        seedFullFixtures(db);
        var bank = new BankService(db);
        bank.initialize(CHAR_A, 0);
        // Slot 14 (2014) has solo_enhance_blessing misses=4; Slot 15 (2015) has economy_enhance_pity misses=3.
        expectReject(
            () -> bank.putItem(CHAR_A, 0, 14, 1, 0, 0, 0),
            "solo blessing pity bypassed (solo=" + soloEnabled + ", legacy=" + legacyFallback + ")");
        expectReject(
            () -> bank.putItem(CHAR_A, 0, 15, 1, 0, 0, 0),
            "economy pity bypassed (solo=" + soloEnabled + ", legacy=" + legacyFallback + ")");
        require(countRows(db, "p8_bank_item") == 0, "pity rejection modified p8_bank_item");
        require(countRows(db, "solo_enhance_blessing") == 1, "solo blessing row modified");
        require(countRows(db, "economy_enhance_pity") == 1, "economy pity row modified");
      }
    } finally {
      if (prevProp == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prevProp);
      }
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyConcurrencyRollbackAndReplay() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-ext-concurrency-");
    Path dbPath = tmpDir.resolve("bank-conc.db");
    try (Database db = openDb(dbPath, true)) {
      setupFullSchema(db);
      seedFullFixtures(db);
      var bank = new BankService(db);
      String expectedSnapA = captureAllExtState(db, CHAR_A, 2010L);
      long goldABefore = readGold(db, CHAR_A);
      long goldBBefore = readGold(db, CHAR_B);

      // 1. Concurrent dual putItem on the same bag slot (CHAR_A slot 10).
      runDualRace(
          () -> bank.putItem(CHAR_A, 0, 10, 1, 1, 0, 0),
          () -> bank.putItem(CHAR_A, 0, 10, 1, 1, 0, 0),
          "concurrent putItem");
      require(countRows(db, "p8_bank_item") == 1, "concurrent putItem item count drift");
      require(countRows(db, "p8_bank_item_ext_attr") == 12, "concurrent putItem ext attr drift");
      assertZeroExtRowsForInstance(db, CHAR_A, 2010L, SERIAL_A);
      require(readGold(db, CHAR_A) == goldABefore, "concurrent putItem altered gold");

      // 2. Duplicate replay putItem on already-emptied slot must fail with zero state change.
      expectReject(() -> bank.putItem(CHAR_A, 0, 10, 1, 1, 0, 0), "duplicate putItem succeeded");
      require(countRows(db, "p8_bank_item") == 1, "replay putItem altered bank");
      require(countRows(db, "p8_bank_item_ext_attr") == 12, "replay putItem altered ext snapshot");

      // 3. Inject SQL failure during withdraw ext-attr restore -> full transaction rollback.
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute(
            "CREATE TRIGGER fail_dice_restore BEFORE INSERT ON p12_dice_reforge_state "
                + "BEGIN SELECT RAISE(ABORT, 'injected_restore_failure'); END");
      }
      boolean failed = false;
      try {
        bank.takeItem(CHAR_B, 1, 0, 0, 1, 0, 25);
      } catch (SQLException expected) {
        failed = true;
      }
      require(failed, "trigger-injected withdraw failure did not throw SQLException");
      require(countRows(db, "p8_bank_item") == 1, "rollback lost p8_bank_item");
      require(countRows(db, "p8_bank_item_ext_attr") == 12, "rollback lost p8_bank_item_ext_attr");
      require(countBagSlot(db, CHAR_B, 0, 25) == 0, "rollback leaked bag item");
      require(countCharExtRows(db, CHAR_B) == 0, "rollback leaked restored ext rows");
      require(readGold(db, CHAR_B) == goldBBefore, "rollback altered gold");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("DROP TRIGGER fail_dice_restore");
      }

      // 3b. Inject SQL failure during p12_equipment_given_name restore -> rollback including item_serial_seq.
      long serialSeqBefore = readSerialSeq(db);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute(
            "CREATE TRIGGER fail_given_name_restore BEFORE INSERT ON p12_equipment_given_name "
                + "BEGIN SELECT RAISE(ABORT, 'injected_given_name_failure'); END");
      }
      boolean givenNameFailed = false;
      try {
        bank.takeItem(CHAR_B, 1, 0, 0, 1, 0, 25);
      } catch (SQLException expected) {
        givenNameFailed = true;
      }
      require(givenNameFailed, "given_name trigger failure did not throw SQLException");
      require(countRows(db, "p8_bank_item") == 1, "given_name rollback lost p8_bank_item");
      require(
          countRows(db, "p8_bank_item_ext_attr") == 12,
          "given_name rollback lost p8_bank_item_ext_attr");
      require(countBagSlot(db, CHAR_B, 0, 25) == 0, "given_name rollback leaked bag item");
      require(countCharExtRows(db, CHAR_B) == 0, "given_name rollback leaked restored ext rows");
      require(
          readSerialSeq(db) == serialSeqBefore,
          "given_name rollback leaked item_serial_seq");
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("DROP TRIGGER fail_given_name_restore");
      }

      // 4. Concurrent dual takeItem on the same bank slot (shared slot 0 -> CHAR_B slot 25).
      runDualRace(
          () -> bank.takeItem(CHAR_B, 1, 0, 0, 1, 0, 25),
          () -> bank.takeItem(CHAR_B, 1, 0, 0, 1, 0, 25),
          "concurrent takeItem");
      require(countRows(db, "p8_bank_item") == 0, "concurrent takeItem left bank item");
      require(countRows(db, "p8_bank_item_ext_attr") == 0, "concurrent takeItem left ext snapshot");
      require(countBagSlot(db, CHAR_B, 0, 25) == 1, "concurrent takeItem bag item count wrong");
      long restoredId = findBagItemId(db, CHAR_B, 0, 25);
      require(
          captureAllExtState(db, CHAR_B, restoredId).equals(expectedSnapA),
          "concurrent takeItem corrupted ext attrs");
      require(readGold(db, CHAR_B) == goldBBefore, "concurrent takeItem altered gold");

      // 5. Duplicate replay takeItem on already-emptied bank slot must fail with zero state change.
      expectReject(() -> bank.takeItem(CHAR_B, 1, 0, 0, 1, 0, 26), "duplicate takeItem succeeded");
      require(countBagSlot(db, CHAR_B, 0, 25) == 1, "replay takeItem altered bag");
      require(countBagSlot(db, CHAR_B, 0, 26) == 0, "replay takeItem created duplicate bag item");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void runDualRace(ThrowingAction a, ThrowingAction b, String label)
      throws Exception {
    var barrier = new CyclicBarrier(2);
    var successes = new AtomicInteger();
    var failures = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> f1 = pool.submit(() -> runBarrierTask(barrier, a, successes, failures));
      Future<?> f2 = pool.submit(() -> runBarrierTask(barrier, b, successes, failures));
      f1.get();
      f2.get();
    } finally {
      pool.shutdownNow();
    }
    require(
        successes.get() == 1 && failures.get() == 1,
        label + ": expected 1 success & 1 failure, got " + successes.get() + "/" + failures.get());
  }

  private static void runBarrierTask(
      CyclicBarrier barrier, ThrowingAction action, AtomicInteger successes, AtomicInteger failures) {
    try {
      barrier.await();
      action.run();
      successes.incrementAndGet();
    } catch (Exception expected) {
      failures.incrementAndGet();
    }
  }

  private static Database openDb(Path dbPath, boolean soloEnabled) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", Boolean.toString(soloEnabled));
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void setupFullSchema(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              slot_key INTEGER NOT NULL DEFAULT 0,
              slot_index INTEGER NOT NULL,
              item_serial INTEGER NOT NULL DEFAULT 0,
              item_serial_hi INTEGER DEFAULT 0,
              item_id TEXT NOT NULL,
              item_row_id INTEGER NOT NULL,
              grade TEXT DEFAULT 'LOW',
              durability REAL DEFAULT 100,
              stack_count INTEGER NOT NULL DEFAULT 1,
              equipped INTEGER NOT NULL DEFAULT 0,
              enhance_level INTEGER NOT NULL DEFAULT 0,
              option_choice TEXT DEFAULT '',
              expire_time TEXT,
              is_bound INTEGER NOT NULL DEFAULT 0,
              tab INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS ItemInfo (
              row_id INTEGER NOT NULL,
              Id TEXT NOT NULL,
              BindType TEXT NOT NULL,
              InventoryTab TEXT NOT NULL,
              MaxStackCount INTEGER NOT NULL DEFAULT 1,
              PRIMARY KEY (row_id, Id)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS economy_enhance_pity (
              instance_id INTEGER PRIMARY KEY,
              item_uid INTEGER NOT NULL,
              level INTEGER NOT NULL,
              misses INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS solo_enhance_blessing (
              instance_id INTEGER PRIMARY KEY,
              character_id INTEGER NOT NULL,
              misses INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS equipment_instance_status (
              instance_id INTEGER NOT NULL,
              kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),
              status_key TEXT NOT NULL,
              value REAL NOT NULL,
              source TEXT NOT NULL,
              PRIMARY KEY (instance_id, kind, status_key)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p3_dye (
              instance INTEGER NOT NULL REFERENCES character_inventory(id) ON DELETE CASCADE,
              channel INTEGER NOT NULL CHECK(channel BETWEEN 0 AND 3),
              color INTEGER NOT NULL,
              PRIMARY KEY (instance, channel)
          )
          """);
      EnchantService.ensureSchema(conn);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets (
              character_id INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2),
              primary_socket_shape_id TEXT NOT NULL DEFAULT '',
              secondary_socket_shape_id TEXT NOT NULL DEFAULT '',
              primary_jewel_id TEXT NOT NULL DEFAULT '',
              secondary_jewel_id TEXT NOT NULL DEFAULT '',
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, item_row_id)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave (
              character_id INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              star_level INTEGER NOT NULL DEFAULT 0 CHECK(star_level >= 0),
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, item_row_id)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces (
              character_id INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL,
              piece_slot INTEGER NOT NULL CHECK(piece_slot >= 0),
              active INTEGER NOT NULL DEFAULT 0 CHECK(active IN (0, 1)),
              attempt_count INTEGER NOT NULL DEFAULT 0 CHECK(attempt_count >= 0),
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, item_row_id, piece_slot)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_base_status_state (
              character_id INTEGER NOT NULL,
              instance_id INTEGER NOT NULL,
              base_status_id TEXT NOT NULL,
              current_value REAL NOT NULL DEFAULT 0,
              increase_steps INTEGER NOT NULL DEFAULT 0,
              override_count INTEGER NOT NULL DEFAULT 0,
              block_expiration_ms INTEGER NOT NULL DEFAULT 0,
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, instance_id)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_dice_reforge_state (
              character_id INTEGER NOT NULL,
              instance_id INTEGER NOT NULL,
              option_slot INTEGER NOT NULL,
              event_option_id TEXT NOT NULL,
              reforge_count INTEGER NOT NULL DEFAULT 1,
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, instance_id, option_slot)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_equipment_given_name (
              character_id INTEGER NOT NULL,
              item_serial INTEGER NOT NULL,
              given_name TEXT NOT NULL,
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, item_serial)
          )
          """);
    }
  }

  private static void seedFullFixtures(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'bank_ext_test','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'Alpha',1,70,50000),(102,10,1,'Beta',2,70,60000)");
      st.execute(
          """
          INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) VALUES
            (6,'Eq_Boe_Blade','BIND_ON_EQUIP','EQUIPMENT_TAB',10),
            (7,'Mat_Stackable','NONE','MATERIAL_TAB',99)
          """);
      st.execute(
          """
          INSERT INTO character_inventory(id,character_id,item_serial,item_row_id,item_id,tab,slot_index,
              stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES
            (2010,101,9010,6,'Eq_Boe_Blade',0,10,1,0,0,'EPIC',95.5,'optA',NULL),
            (2011,101,9011,6,'Eq_Boe_Blade',0,11,1,0,0,'EPIC',88.0,'optB',NULL),
            (2012,101,9012,6,'Eq_Boe_Blade',0,12,1,0,0,'EPIC',100.0,'',NULL),
            (2013,101,9013,7,'Mat_Stackable',3,13,5,0,0,'COMMON',0,'',NULL),
            (2014,101,9014,6,'Eq_Boe_Blade',0,14,1,0,9,'EPIC',70.0,'',NULL),
            (2015,101,9015,6,'Eq_Boe_Blade',0,15,1,0,11,'EPIC',65.0,'',NULL)
          """);
      st.execute(
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(2014,101,4)");
      st.execute(
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(2015,2015,11,3)");
      st.execute(
          """
          INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES
            (2010,'BASE','AttackPower',420.5,'catalog'),
            (2010,'ENHANCE','AttackPower',85.0,'enhance'),
            (2011,'BASE','AttackPower',390.0,'catalog')
          """);
      // 1. p3_dye (2 channels for A, 2 for B, 1 for stackable 2013)
      st.execute(
          "INSERT INTO p3_dye(instance,channel,color) VALUES "
              + "(2010,0,16711680),(2010,2,65280),(2011,1,255),(2011,3,16776960),(2013,0,111)");
      // 2. character_item_enchants (2 slots for A including escaped quote/backslash, 2 for B)
      st.execute(
          """
          INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,
              scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,
              market_product_id,applied_at) VALUES
            (101,2010,0,'ENC_"ALPHA"\\1','Scroll_Atk','RARE','AttackPower','PLUS',120.5,0.05,77,1700000001),
            (101,2010,1,'ENC_CRIT','Scroll_Crit','LEGENDARY','CriticalDamage','RATE',0.15,0.12,0,1700000002),
            (101,2011,0,'ENC_BETA_0','Scroll_Spd','HIGH','AttackSpeed','RATE',0.08,0.03,0,1700000003),
            (101,2011,1,'ENC_BETA_1','Scroll_Hp','RARE','MaxHp','PLUS',550.0,0.0,0,1700000004)
          """);
      // 3. p12_item_jewel_sockets (1 row each)
      st.execute(
          """
          INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,
              primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,
              secondary_jewel_id,updated_at) VALUES
            (101,2010,2,'CIRCLE','DIAMOND','Jewel_Ruby_T5','Jewel_Sapphire_T4',1700000010),
            (101,2011,1,'HEX','','Jewel_Emerald_T3','',1700000011)
          """);
      // 4. p12_item_star_engrave + p12_item_star_engrave_pieces
      st.execute(
          "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
              + "VALUES(101,2010,4,1700000020),(101,2011,2,1700000021)");
      st.execute(
          """
          INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,
              attempt_count,updated_at) VALUES
            (101,2010,0,1,3,1700000022),
            (101,2010,1,0,5,1700000023),
            (101,2011,0,1,1,1700000024),
            (101,2011,2,1,2,1700000025)
          """);
      // 5. p12_base_status_state (1 row each)
      st.execute(
          """
          INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,current_value,
              increase_steps,override_count,block_expiration_ms,updated_at) VALUES
            (101,2010,'BaseStat_Atk',999.25,6,2,1800000000000,1700000030),
            (101,2011,'BaseStat_Def',450.75,3,1,0,1700000031)
          """);
      // 6. p12_dice_reforge_state (2 slots each)
      st.execute(
          """
          INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,event_option_id,
              reforge_count,updated_at) VALUES
            (101,2010,0,'Opt_BossDmg_15',7,1700000040),
            (101,2010,1,'Opt_CritRate_8',4,1700000041),
            (101,2011,0,'Opt_Element_12',2,1700000042),
            (101,2011,1,'Opt_Cooldown_5',9,1700000043)
          """);
      // 7. p12_equipment_given_name (1 row each, including Chinese and escaped chars)
      st.execute(
          """
          INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) VALUES
            (101,9010,'苍穹之刃"Alpha"\\01',1700000050),
            (101,9011,'星辰守护·Beta',1700000051)
          """);
    }
  }

  private static String captureAllExtState(Database db, long charId, long instanceId)
      throws SQLException {
    var parts = new ArrayList<String>();
    parts.add("status=" + queryJoined(db,
        "SELECT kind,status_key,value,source FROM equipment_instance_status "
            + "WHERE instance_id=? ORDER BY kind,status_key", instanceId));
    parts.add("dye=" + queryJoined(db,
        "SELECT channel,color FROM p3_dye WHERE instance=? ORDER BY channel", instanceId));
    parts.add("enchant=" + queryJoined(db,
        "SELECT slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,"
            + "relative_rate,market_product_id,applied_at FROM character_item_enchants "
            + "WHERE character_id=? AND inventory_id=? ORDER BY slot_index", charId, instanceId));
    parts.add("jewel=" + queryJoined(db,
        "SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,"
            + "secondary_jewel_id,updated_at FROM p12_item_jewel_sockets "
            + "WHERE character_id=? AND item_row_id=?", charId, instanceId));
    parts.add("star=" + queryJoined(db,
        "SELECT star_level,updated_at FROM p12_item_star_engrave "
            + "WHERE character_id=? AND item_row_id=?", charId, instanceId));
    parts.add("pieces=" + queryJoined(db,
        "SELECT piece_slot,active,attempt_count,updated_at FROM p12_item_star_engrave_pieces "
            + "WHERE character_id=? AND item_row_id=? ORDER BY piece_slot", charId, instanceId));
    parts.add("base=" + queryJoined(db,
        "SELECT base_status_id,current_value,increase_steps,override_count,block_expiration_ms,"
            + "updated_at FROM p12_base_status_state WHERE character_id=? AND instance_id=?",
        charId, instanceId));
    parts.add("dice=" + queryJoined(db,
        "SELECT option_slot,event_option_id,reforge_count,updated_at FROM p12_dice_reforge_state "
            + "WHERE character_id=? AND instance_id=? ORDER BY option_slot", charId, instanceId));
    long itemSerial = findBagItemSerial(db, charId, instanceId);
    parts.add("given_name=" + queryJoined(db,
        "SELECT given_name,updated_at FROM p12_equipment_given_name "
            + "WHERE character_id=? AND item_serial=?", charId, itemSerial));
    return String.join("\n", parts);
  }

  private static void assertZeroExtRowsForInstance(
      Database db, long charId, long instanceId, long oldItemSerial) throws SQLException {
    require(countById(db, "equipment_instance_status", "instance_id", instanceId) == 0, "status orphan");
    require(countById(db, "p3_dye", "instance", instanceId) == 0, "dye orphan");
    require(countById(db, "character_item_enchants", "inventory_id", instanceId) == 0, "enchant orphan");
    require(countById(db, "p12_item_jewel_sockets", "item_row_id", instanceId) == 0, "jewel orphan");
    require(countById(db, "p12_item_star_engrave", "item_row_id", instanceId) == 0, "star orphan");
    require(countById(db, "p12_item_star_engrave_pieces", "item_row_id", instanceId) == 0, "pieces orphan");
    require(countById(db, "p12_base_status_state", "instance_id", instanceId) == 0, "base orphan");
    require(countById(db, "p12_dice_reforge_state", "instance_id", instanceId) == 0, "dice orphan");
    if (oldItemSerial > 0L) {
      require(countGivenName(db, charId, oldItemSerial) == 0, "given_name orphan");
    }
  }

  private static int countCharExtRows(Database db, long charId) throws SQLException {
    return countById(db, "character_item_enchants", "character_id", charId)
        + countById(db, "p12_item_jewel_sockets", "character_id", charId)
        + countById(db, "p12_item_star_engrave", "character_id", charId)
        + countById(db, "p12_item_star_engrave_pieces", "character_id", charId)
        + countById(db, "p12_base_status_state", "character_id", charId)
        + countById(db, "p12_dice_reforge_state", "character_id", charId)
        + countById(db, "p12_equipment_given_name", "character_id", charId);
  }

  private static List<String> queryJoined(Database db, String sql, long... args)
      throws SQLException {
    var out = new ArrayList<String>();
    try (Connection conn = db.open(); var ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setLong(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        int cols = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          var sb = new StringBuilder();
          for (int c = 1; c <= cols; c++) {
            if (c > 1) {
              sb.append('|');
            }
            sb.append(rs.getObject(c));
          }
          out.add(sb.toString());
        }
      }
    }
    return out;
  }

  private static int countById(Database db, String table, String col, long id) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + col + "=?")) {
      ps.setLong(1, id);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countBagSlot(Database db, long charId, int tab, int slot) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=?")) {
      ps.setLong(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long findBagItemId(Database db, long charId, int tab, int slot) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT id FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=?")) {
      ps.setLong(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("Missing bag item");
        }
        return rs.getLong(1);
      }
    }
  }

  private static long readGold(Database db, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long findBagItemSerial(Database db, long charId, long instanceId)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT ((COALESCE(item_serial,0) & 4294967295) | (COALESCE(item_serial_hi,0) << 32)) "
                + "FROM character_inventory WHERE id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countGivenName(Database db, long charId, long itemSerial) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?")) {
      ps.setLong(1, charId);
      ps.setLong(2, itemSerial);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readSerialSeq(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "item_serial_seq")) {
        return -1L;
      }
      try (var st = conn.createStatement();
          var rs = st.executeQuery("SELECT next_serial FROM item_serial_seq WHERE id=1")) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void verifyGivenNameOnlyGuards() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-given-name-only-");
    Path dbPath = tmpDir.resolve("bank-given-name-only.db");
    try (Database db = openDb(dbPath, true)) {
      setupFullSchema(db);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'given_only','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(101,10,0,'Alpha',1,70,50000)");
        st.execute(
            "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
                + "VALUES(7,'Mat_Stackable','NONE','MATERIAL_TAB',99)");
        st.execute(
            """
            INSERT INTO character_inventory(id,character_id,item_serial,item_row_id,item_id,tab,slot_index,
                stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES
              (3001,101,9100,7,'Mat_Stackable',3,1,5,0,0,'COMMON',0,'',NULL),
              (3002,101,9101,7,'Mat_Stackable',3,2,5,0,0,'COMMON',0,'',NULL)
            """);
        st.execute(
            "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
                + "VALUES(101,9100,'仅冠名材料',1700000099)");
      }
      var bank = new BankService(db);
      String snap = captureAllExtState(db, CHAR_A, 3001L);

      expectReject(
          () -> bank.putItem(CHAR_A, 3, 1, 2, 0, 0, 0),
          "partial deposit of given-name-only stack");
      bank.putItem(CHAR_A, 3, 2, 5, 0, 0, 1);
      expectReject(
          () -> bank.putItem(CHAR_A, 3, 1, 5, 0, 0, 1),
          "given-name-only item merged onto plain bank slot");

      bank.putItem(CHAR_A, 3, 1, 5, 0, 0, 0);
      require(countRows(db, "p8_bank_item_ext_attr") == 1, "expected 1 given_name ext row");
      require(countGivenName(db, CHAR_A, 9100L) == 0, "given_name orphan after full deposit");

      bank.takeItem(CHAR_A, 0, 0, 1, 5, 3, 2);
      expectReject(
          () -> bank.putItem(CHAR_A, 3, 2, 5, 0, 0, 0),
          "plain item merged onto given-name-only bank slot");
      expectReject(
          () -> bank.moveItem(CHAR_A, 0, 0, 0, 2, 0, 0, 2),
          "partial move of given-name-only bank item");
      expectReject(
          () -> bank.takeItem(CHAR_A, 0, 0, 0, 2, 3, 4),
          "partial withdraw of given-name-only bank item");
      expectReject(
          () -> bank.takeItem(CHAR_A, 0, 0, 0, 5, 3, 2),
          "withdraw given-name-only onto plain bag slot");

      var wd = bank.takeItem(CHAR_A, 0, 0, 0, 5, 3, 4);
      long newSerial = findBagItemSerial(db, CHAR_A, wd.bagAfter().id());
      require(newSerial > 0L && newSerial != 9100L, "given-name-only expected fresh item_serial");
      require(
          captureAllExtState(db, CHAR_A, wd.bagAfter().id()).equals(snap),
          "given-name-only restore mismatch");
      require(countRows(db, "p8_bank_item_ext_attr") == 0, "ext snapshot not empty after withdraw");

      bank.putItem(CHAR_A, 3, 2, 5, 0, 0, 1);
      expectReject(
          () -> bank.takeItem(CHAR_A, 0, 0, 1, 5, 3, 4),
          "plain withdraw merged onto given-name-only bag slot");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void verifyGivenNameSerialIndexAnd64BitRoundTrip() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-given-name-64bit-");
    Path dbPath = tmpDir.resolve("bank-given-name-64bit.db");
    int lowSigned = 0x80000042;
    long serial64Equip = (3L << 32) | (lowSigned & 0xFFFFFFFFL);
    long serial64Stack = (5L << 32) | 0x00002710L;
    try (Database db = openDb(dbPath, true)) {
      setupFullSchema(db);
      seedGivenName64BitFixtures(db, lowSigned, serial64Equip, serial64Stack);
      var bank = new BankService(db);
      verifyBoundAndUnboundGivenNameEquip(db, bank);
      verify64BitGivenNameEquipAndStack(db, bank, serial64Equip, serial64Stack);
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void seedGivenName64BitFixtures(
      Database db, int lowSigned, long serial64Equip, long serial64Stack) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'given_64bit','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'Alpha',1,70,50000)");
      st.execute(
          """
          INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) VALUES
            (6,'Eq_Boe_Blade','BIND_ON_EQUIP','EQUIPMENT_TAB',10),
            (7,'Mat_Stackable','NONE','MATERIAL_TAB',99)
          """);
      st.execute(
          """
          INSERT INTO character_inventory(id,character_id,item_serial,item_serial_hi,item_row_id,
              item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,
              option_choice,expire_time,is_bound) VALUES
            (5001,101,9201,0,6,'Eq_Boe_Blade',0,1,1,0,0,'EPIC',100.0,'',NULL,0),
            (5002,101,9202,0,6,'Eq_Boe_Blade',0,2,1,0,0,'EPIC',100.0,'',NULL,1),
            (5003,101,%d,3,6,'Eq_Boe_Blade',0,3,1,0,0,'EPIC',100.0,'',NULL,0),
            (5004,101,9204,0,6,'Eq_Boe_Blade',0,4,1,0,0,'EPIC',100.0,'',NULL,0),
            (5005,101,10000,5,7,'Mat_Stackable',3,5,5,0,0,'COMMON',0,'',NULL,0),
            (5006,101,9206,0,7,'Mat_Stackable',3,6,5,0,0,'COMMON',0,'',NULL,0)
          """.formatted(lowSigned));
      st.execute(
          """
          INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) VALUES
            (101,1,'干扰序列1',1700000200),
            (101,9201,'未绑定冠名刃',1700000201),
            (101,9202,'已绑定冠名刃',1700000202),
            (101,%d,'六十四位星辰剑',1700000203),
            (101,%d,'六十四位冠名材料',1700000204)
          """.formatted(serial64Equip, serial64Stack));
    }
  }

  private static void verifyBoundAndUnboundGivenNameEquip(Database db, BankService bank)
      throws Exception {
    String snapUnbound = captureAllExtState(db, CHAR_A, 5001L);
    String snapBound = captureAllExtState(db, CHAR_A, 5002L);
    bank.putItem(CHAR_A, 0, 4, 1, 0, 0, 0);
    expectReject(
        () -> bank.putItem(CHAR_A, 0, 1, 1, 0, 0, 0),
        "unbound given-name-only equip merged onto plain bank slot");

    var depUnbound = bank.putItem(CHAR_A, 0, 1, 1, 0, 0, 1);
    require(depUnbound.bankAfter().isBound() == 0, "unbound equip changed is_bound");
    require(
        countBankExtAttr(db, depUnbound.bankAfter().id(), "p12_equipment_given_name") == 1,
        "unbound given-name-only equip missing bank ext row");
    require(countGivenName(db, CHAR_A, 9201L) == 0, "unbound given_name orphan after deposit");

    var depBound = bank.putItem(CHAR_A, 0, 2, 1, 0, 0, 2);
    require(depBound.bankAfter().isBound() == 1, "bound equip lost is_bound=1");
    require(
        countBankExtAttr(db, depBound.bankAfter().id(), "p12_equipment_given_name") == 1,
        "bound given-name-only equip missing bank ext row");
    require(countGivenName(db, CHAR_A, 9202L) == 0, "bound given_name orphan after deposit");
    require(countGivenName(db, CHAR_A, 1L) == 1, "decoy item_serial=1 row was erroneously deleted");

    var wdUnbound = bank.takeItem(CHAR_A, 0, 0, 1, 1, 0, 11);
    require(
        captureAllExtState(db, CHAR_A, wdUnbound.bagAfter().id()).equals(snapUnbound),
        "unbound given-name-only equip restore mismatch");
    require(readBagIsBound(db, CHAR_A, wdUnbound.bagAfter().id()) == 0, "unbound is_bound drift");

    var wdBound = bank.takeItem(CHAR_A, 0, 0, 2, 1, 0, 12);
    require(
        captureAllExtState(db, CHAR_A, wdBound.bagAfter().id()).equals(snapBound),
        "bound given-name-only equip restore mismatch");
    require(readBagIsBound(db, CHAR_A, wdBound.bagAfter().id()) == 1, "bound is_bound drift");
  }

  private static void verify64BitGivenNameEquipAndStack(
      Database db, BankService bank, long serial64Equip, long serial64Stack) throws Exception {
    String snapEquip64 = captureAllExtState(db, CHAR_A, 5003L);
    String snapStack64 = captureAllExtState(db, CHAR_A, 5005L);
    expectReject(
        () -> bank.putItem(CHAR_A, 0, 3, 1, 0, 0, 0),
        "64-bit given-name-only equip merged onto plain bank slot");
    expectReject(
        () -> bank.putItem(CHAR_A, 3, 5, 2, 0, 0, 4),
        "partial deposit of 64-bit given-name-only stack");
    bank.putItem(CHAR_A, 3, 6, 5, 0, 0, 5);
    expectReject(
        () -> bank.putItem(CHAR_A, 3, 5, 5, 0, 0, 5),
        "64-bit given-name-only stack merged onto plain bank slot");

    var depEquip = bank.putItem(CHAR_A, 0, 3, 1, 0, 0, 3);
    require(
        countBankExtAttr(db, depEquip.bankAfter().id(), "p12_equipment_given_name") == 1,
        "64-bit equip missing p12_equipment_given_name snapshot");
    require(countGivenName(db, CHAR_A, serial64Equip) == 0, "64-bit equip given_name orphan");

    var depStack = bank.putItem(CHAR_A, 3, 5, 5, 0, 0, 4);
    require(
        countBankExtAttr(db, depStack.bankAfter().id(), "p12_equipment_given_name") == 1,
        "64-bit stack missing p12_equipment_given_name snapshot");
    require(countGivenName(db, CHAR_A, serial64Stack) == 0, "64-bit stack given_name orphan");

    var wdEquip = bank.takeItem(CHAR_A, 0, 0, 3, 1, 0, 13);
    require(
        captureAllExtState(db, CHAR_A, wdEquip.bagAfter().id()).equals(snapEquip64),
        "64-bit equip given_name restore mismatch");
    var wdStack = bank.takeItem(CHAR_A, 0, 0, 4, 5, 3, 14);
    require(
        captureAllExtState(db, CHAR_A, wdStack.bagAfter().id()).equals(snapStack64),
        "64-bit stack given_name restore mismatch");
    require(countRows(db, "p8_bank_item_ext_attr") == 0, "64-bit ext snapshot not empty");
  }

  private static int countBankExtAttr(Database db, long bankItemId, String attrTable)
      throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM p8_bank_item_ext_attr WHERE bank_item_id=? AND attr_table=?")) {
      ps.setLong(1, bankItemId);
      ps.setString(2, attrTable);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readBagIsBound(Database db, long charId, long instanceId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT COALESCE(is_bound,0) FROM character_inventory WHERE id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void verifyLegacySchemaWithoutItemSerial() throws Exception {
    Path tmpDir = Files.createTempDirectory("bank-legacy-no-serial-");
    Path dbPath = tmpDir.resolve("bank-legacy.db");
    try (Database db = openDb(dbPath, true)) {
      db.applySchema();
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS character_inventory (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                character_id INTEGER NOT NULL,
                slot_index INTEGER NOT NULL,
                item_id TEXT NOT NULL,
                item_row_id INTEGER NOT NULL,
                grade TEXT DEFAULT 'LOW',
                durability REAL DEFAULT 100,
                stack_count INTEGER NOT NULL DEFAULT 1,
                equipped INTEGER NOT NULL DEFAULT 0,
                enhance_level INTEGER NOT NULL DEFAULT 0,
                option_choice TEXT DEFAULT '',
                tab INTEGER NOT NULL DEFAULT 0
            )
            """);
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS ItemInfo (
                row_id INTEGER NOT NULL,
                Id TEXT NOT NULL,
                BindType TEXT NOT NULL,
                InventoryTab TEXT NOT NULL,
                MaxStackCount INTEGER NOT NULL DEFAULT 1,
                PRIMARY KEY (row_id, Id)
            )
            """);
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS p12_equipment_given_name (
                character_id INTEGER NOT NULL,
                item_serial INTEGER NOT NULL,
                given_name TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (character_id, item_serial)
            )
            """);
        st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'legacy_test','')");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
                + "VALUES(101,10,0,'Alpha',1,70,50000)");
        st.execute(
            "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
                + "VALUES(6,'Eq_Boe_Blade','BIND_ON_EQUIP','EQUIPMENT_TAB',1)");
        st.execute(
            """
            INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_index,
                stack_count,equipped,enhance_level,grade,durability,option_choice) VALUES
              (4001,101,6,'Eq_Boe_Blade',0,1,1,0,0,'EPIC',100.0,'')
            """);
      }
      var bank = new BankService(db);
      var dep = bank.putItem(CHAR_A, 0, 1, 1, 0, 0, 0);
      try (Connection conn = db.open();
          var ps = conn.prepareStatement(
              "INSERT INTO p8_bank_item_ext_attr(bank_item_id,attr_table,row_seq,payload_json) "
                  + "VALUES(?,?,?,?)")) {
        ps.setLong(1, dep.bankAfter().id());
        ps.setString(2, "p12_equipment_given_name");
        ps.setInt(3, 0);
        ps.setString(4, "[\"旧库冠名\",1700000100]");
        ps.executeUpdate();
      }
      bank.takeItem(CHAR_A, 0, 0, 0, 1, 0, 2);
      require(countBagSlot(db, CHAR_A, 0, 2) == 1, "legacy schema takeItem did not restore item");
      require(
          countRows(db, "p12_equipment_given_name") == 0,
          "legacy schema wrote dirty item_serial=0 given_name row");
    } finally {
      deleteTempDb(tmpDir, dbPath);
    }
  }

  private static void deleteTempDb(Path tmpDir, Path dbPath) throws Exception {
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(tmpDir);
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingAction action, String message) throws Exception {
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
}
