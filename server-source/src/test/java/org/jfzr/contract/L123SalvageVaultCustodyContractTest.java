/* 【模块职责】锁定阶段⑥装备分解（默认关闭/开启回收站）与商店回购七表托管计数的 L123 资产守恒契约。
 * 【上游入口与下游输出】独立临时 SQLite 实例驱动 DisassembleService、SalvageRecoveryVault、StockIdentity 与 L123InvariantSentinel。
 * 【线程模型与不变量】单进程隔离临时库运行，零改生产与存量测试；默认哨兵模式核对回滚与零孤儿行，-Dl123.strict.salvage.custody=true 启用严格门禁。
 * 【安全修改指南（供人类与轻量 AI 阅读）】经 build.py 编译后用 JDK 21 javac+java 独立运行；生产修复托管计数后加严格参数验收转绿。
 */

package org.jfzr.contract;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.SoloBalance;
import org.jfzr.contract.L123InvariantSentinel.Report;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.util.SlotKey;

public final class L123SalvageVaultCustodyContractTest {
  private static final String STRICT_PROP = "l123.strict.salvage.custody";
  private static final String VAULT_PROP = "jfzr.p14.salvageRecoveryVault";
  private static final long OWNER = 1L;
  private static final long START_GOLD = 500_000L;
  private static final int GEAR_SLOT = 5;
  private static final int ENHANCE_LEVEL = 9;
  private static final long GEAR_SERIAL_LO = 200_001L;
  private static final long GEAR_SERIAL_HI = 0L;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private static final int EXPECTED_SHARDS = 2;
  private static final int EXPECTED_STONES = 1;

  private record VaultSnapshot(
      long gearId, long uid, long gold, long shards, long stones, long ledgerTx, byte[] wire) {}

  private L123SalvageVaultCustodyContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    boolean strict = Boolean.getBoolean(STRICT_PROP);
    Path resource = resolveResourceRoot(args);
    Path workDir = Files.createTempDirectory("l123-salvage-vault-custody-");
    String prevVault = System.getProperty(VAULT_PROP);
    List<String> sentinels = new ArrayList<>();
    try {
      int defaultPassed = runDefaultDisassembleContract(workDir.resolve("default-salvage.db"), resource);
      String vaultStatus = runVaultEnabledContract(
          workDir.resolve("vault-salvage.db"), resource, strict, sentinels);
      int custodyChecks = runSevenTableCustodyBoundaryContract(
          workDir.resolve("custody-boundary.db"), resource);
      double elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0;
      System.out.printf(
          "PASS L123SalvageVaultCustodyContractTest defaultDisassemblePassed=%d vaultStatus=%s "
              + "custodyBoundaryChecks=%d sentinels=%d strict=%s elapsedMs=%.2f%n",
          defaultPassed, vaultStatus, custodyChecks, sentinels.size(), strict, elapsedMs);
    } finally {
      restoreProperty(VAULT_PROP, prevVault);
      deleteTree(workDir);
    }
  }

  private static int runDefaultDisassembleContract(Path dbFile, Path resource) throws Exception {
    System.setProperty(VAULT_PROP, "false");
    long expectedGold;
    long expectedLedgerTx;
    try (Database db = openSeededDb(dbFile, resource)) {
      VaultSnapshot before = captureSnapshot(db);
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      var result = service.execute(OWNER, List.of(new DisassembleService.Slot(0, GEAR_SLOT)));
      expectedGold = before.gold() - result.fee();
      require(result.wallet() == expectedGold, "gold wallet mismatch after default disassemble");
      require(result.fee() > 0, "expected positive disassemble fee");
      try (Connection conn = db.open()) {
        require(count(conn, "SELECT count(*) FROM character_inventory WHERE id=?", before.gearId()) == 0,
            "equipment row must be atomically removed from character_inventory");
        require(count(conn, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=?",
            before.gearId()) == 0, "equipment status rows must be cleaned up");
        require(count(conn, "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=?",
            before.gearId()) == 0, "enhance blessing rows must be cleaned up");
        require(!StockIdentity.table(conn, "p14_salvage_recovery")
            || count(conn, "SELECT count(*) FROM p14_salvage_recovery") == 0,
            "salvage vault must remain empty when toggle is false");
        require(RewardInventory.count(conn, OWNER, SHARD) == before.shards() + EXPECTED_SHARDS,
            "expected shard grant count mismatch");
        require(RewardInventory.count(conn, OWNER, STONE) == before.stones() + EXPECTED_STONES,
            "expected solo enhance stone grant count mismatch");
        require(StockIdentity.countActiveCustody(conn, before.uid()) == 0L,
            "retired equipment UID must have 0 active custody");
        expectedLedgerTx = ledgerTxCount(conn);
        require(expectedLedgerTx == before.ledgerTx() + 1, "expected exactly 1 salvage ledger tx");
      }
      L123InvariantSentinel.assertAll(db);
    }
    verifyDefaultColdRestart(dbFile, expectedGold, expectedLedgerTx);
    System.out.println(
        "[L123-Stage6] defaultDisassemble=PASS coldRestart=PASS gold=" + expectedGold
            + " ledgerTx=" + expectedLedgerTx);
    return 1;
  }

  private static void verifyDefaultColdRestart(
      Path dbFile, long expectedGold, long expectedLedgerTx) throws Exception {
    try (Database reopened = new Database(dbFile.toString(), soloBalance())) {
      try (Connection conn = reopened.open()) {
        require(scalar(conn, "SELECT gold FROM game_character WHERE id=?", OWNER) == expectedGold,
            "cold restart gold mismatch");
        require(count(conn, "SELECT count(*) FROM character_inventory WHERE character_id=? AND tab=0",
            OWNER) == 0, "cold restart equipment count mismatch");
        require(RewardInventory.count(conn, OWNER, SHARD) == EXPECTED_SHARDS,
            "cold restart shard count mismatch");
        require(RewardInventory.count(conn, OWNER, STONE) == EXPECTED_STONES,
            "cold restart stone count mismatch");
        require(ledgerTxCount(conn) == expectedLedgerTx,
            "cold restart ledger tx count mismatch");
      }
      L123InvariantSentinel.assertAll(reopened);
    }
  }

  private static String runVaultEnabledContract(
      Path dbFile, Path resource, boolean strict, List<String> sentinels) throws Exception {
    System.setProperty(VAULT_PROP, "true");
    try (Database db = openSeededDb(dbFile, resource)) {
      VaultSnapshot before = captureSnapshot(db);
      var service = new DisassembleService(db, new SalvageFormulas(resource), new SplittableRandom(0));
      DisassembleService.Result disResult;
      try {
        disResult = service.execute(OWNER, List.of(new DisassembleService.Slot(0, GEAR_SLOT)));
      } catch (Throwable ex) {
        if (!isStockIdentityConflict(ex)) {
          throw ex;
        }
        verifyDisassembleRollbackClean(db, before);
        String msg = "SENTINEL disassemble custody conflict caught and rolled back cleanly "
            + "(zero orphan p14_salvage_recovery rows)";
        sentinels.add("disassemble_stock_identity_conflict");
        System.out.println("[L123-Stage6] " + msg);
        if (strict) {
          throw new AssertionError("Strict salvage custody gate failed during disassemble", ex);
        }
        return "ROLLBACK_VERIFIED_SENTINEL";
      }
      return verifyVaultRestoreLifecycle(db, dbFile, before, disResult, strict, sentinels);
    }
  }

  private static void verifyDisassembleRollbackClean(Database db, VaultSnapshot before) throws Exception {
    try (Connection conn = db.open()) {
      require(scalar(conn, "SELECT gold FROM game_character WHERE id=?", OWNER) == before.gold(),
          "gold was not rolled back on custody conflict");
      require(count(conn, "SELECT count(*) FROM character_inventory WHERE id=? AND stack_count=1 "
          + "AND enhance_level=?", before.gearId(), ENHANCE_LEVEL) == 1,
          "equipment row must remain intact after rollback");
      require(RewardInventory.count(conn, OWNER, SHARD) == before.shards(),
          "shard grant was not rolled back");
      require(RewardInventory.count(conn, OWNER, STONE) == before.stones(),
          "stone grant was not rolled back");
      require(ledgerTxCount(conn) == before.ledgerTx(),
          "ledger tx was not rolled back");
      require(!StockIdentity.table(conn, "p14_salvage_recovery")
          || count(conn, "SELECT count(*) FROM p14_salvage_recovery") == 0,
          "orphan row leaked into p14_salvage_recovery after rollback");
      require(StockIdentity.countActiveCustody(conn, before.uid()) == 1L,
          "equipment UID custody count must remain 1 after rollback");
    }
    L123InvariantSentinel.assertAll(db);
  }

  private static String verifyVaultRestoreLifecycle(
      Database db, Path dbFile, VaultSnapshot before, DisassembleService.Result disResult,
      boolean strict, List<String> sentinels) throws Exception {
    try (Connection conn = db.open()) {
      require(count(conn, "SELECT count(*) FROM character_inventory WHERE id=?", before.gearId()) == 0,
          "equipment must be removed from bag after vault disassemble");
      require(count(conn, "SELECT count(*) FROM p14_salvage_recovery WHERE uid=?", before.uid()) == 1,
          "expected 1 vault ticket for disassembled equipment");
      require(StockIdentity.countActiveCustody(conn, before.uid()) == 1L,
          "vaulted equipment UID must have exactly 1 active custody");
    }
    L123InvariantSentinel.assertAll(db);
    var vault = new SalvageRecoveryVault(db);
    var offers = vault.offers(OWNER);
    require(offers.size() == 1 && offers.getFirst().item().equals(GEAR)
        && offers.getFirst().plus() == ENHANCE_LEVEL
        && offers.getFirst().originalFee() == disResult.fee(),
        "salvage vault offer metadata mismatch");
    long ticket = offers.getFirst().ticket();
    try {
      var recovered = vault.restore(OWNER, ticket);
      require(recovered.item().id() == before.gearId() && recovered.wallet() == before.gold(),
          "restored equipment id or refunded wallet mismatch");
    } catch (Throwable ex) {
      if (!isStockIdentityConflict(ex)) {
        throw ex;
      }
      verifyRestoreRollbackClean(db, before, disResult.wallet(), ticket);
      sentinels.add("restore_stock_identity_conflict");
      System.out.println("[L123-Stage6] SENTINEL restore custody conflict caught and rolled back cleanly");
      if (strict) {
        throw new AssertionError("Strict salvage custody gate failed during restore", ex);
      }
      return "RESTORE_ROLLBACK_VERIFIED_SENTINEL";
    }
    verifyRestoredStateAndColdReopen(db, dbFile, before);
    System.out.println("[L123-Stage6] vaultDisassembleAndRestore=PASS strict=" + strict);
    return "RESTORE_E2E_PASS";
  }

  private static void verifyRestoreRollbackClean(
      Database db, VaultSnapshot before, long postDisassembleGold, long ticket) throws Exception {
    try (Connection conn = db.open()) {
      require(scalar(conn, "SELECT gold FROM game_character WHERE id=?", OWNER) == postDisassembleGold,
          "wallet changed on failed restore");
      require(count(conn, "SELECT count(*) FROM character_inventory WHERE id=?", before.gearId()) == 0,
          "gear partially restored to bag on failed restore");
      require(count(conn, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", ticket) == 1,
          "salvage ticket lost on failed restore");
      require(StockIdentity.countActiveCustody(conn, before.uid()) == 1L,
          "vaulted UID custody count must remain 1 on failed restore");
    }
    L123InvariantSentinel.assertAll(db);
  }

  private static void verifyRestoredStateAndColdReopen(
      Database db, Path dbFile, VaultSnapshot before) throws Exception {
    try (Connection conn = db.open()) {
      require(count(conn, "SELECT count(*) FROM p14_salvage_recovery") == 0,
          "salvage ticket must be cleared after restore");
      require(count(conn, "SELECT count(*) FROM character_inventory WHERE id=? AND slot_index=? "
          + "AND enhance_level=?", before.gearId(), GEAR_SLOT, ENHANCE_LEVEL) == 1,
          "restored equipment row mismatch");
      require(scalar(conn, "SELECT gold FROM game_character WHERE id=?", OWNER) == before.gold(),
          "fee refund mismatch after restore");
      require(RewardInventory.count(conn, OWNER, SHARD) == before.shards(),
          "shards not fully returned on restore");
      require(RewardInventory.count(conn, OWNER, STONE) == before.stones(),
          "enhance stone not returned on restore");
      require(StockIdentity.countActiveCustody(conn, before.uid()) == 1L,
          "restored equipment UID custody count must be 1");
      require(Arrays.equals(before.wire(), encodeGearWire(conn, before.gearId())),
          "native wire bytes drifted after vault restore");
    }
    L123InvariantSentinel.assertAll(db);
    try (Database reopened = new Database(dbFile.toString(), soloBalance())) {
      L123InvariantSentinel.assertAll(reopened);
    }
  }

  private static int runSevenTableCustodyBoundaryContract(Path dbFile, Path resource) throws Exception {
    int checks;
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      db.applySchema();
      EquipmentMigration.apply(db, resource.toString());
      try (Connection conn = db.open()) {
        createSevenCustodyTables(conn);
        checks = verifyMerchantCustodyCases(conn) + verifyOverlapCustodyCases(conn);
      }
      L123InvariantSentinel.assertAll(db);
    }
    System.out.println("[L123-Stage6] sevenTableCustodyBoundaryChecks=" + checks + " status=PASS");
    return checks;
  }

  private static int verifyMerchantCustodyCases(Connection conn) throws Exception {
    long uidMerchant = (1L << 32) | 510_001L;
    long uidPartial = (1L << 32) | 510_002L;
    // Case 1: Full sale moved cleanly to track2_merchant_sale (was_full=1, absent from bag).
    insertMerchantSale(conn, 1, uidMerchant, 1);
    require(StockIdentity.countActiveCustody(conn, uidMerchant) == 1L,
        "full merchant sale custody count must be 1");
    StockIdentity.verify(conn, uidMerchant, 1);
    expectConflict(() -> StockIdentity.verify(conn, uidMerchant, 0),
        "full merchant sale must reject verify(0)");
    L123InvariantSentinel.assertAll(conn);
    // Case 2: Partial sale (was_full=0) coexisting with bag stack must count as 1.
    insertBagRow(conn, 100L, 0, uidPartial, "EQ_Partial_01", 2);
    insertMerchantSale(conn, 2, uidPartial, 0);
    require(StockIdentity.countActiveCustody(conn, uidPartial) == 1L,
        "partial merchant sale (was_full=0) must not double-count custody");
    StockIdentity.verify(conn, uidPartial, 1);
    L123InvariantSentinel.assertAll(conn);
    // Case 3: Duplicate custody across character_inventory + track2_merchant_sale(was_full=1).
    insertBagRow(conn, 101L, 1, uidMerchant, GEAR, 1);
    require(StockIdentity.countActiveCustody(conn, uidMerchant) == 2L,
        "bag + full merchant sale duplicate must yield custody count 2");
    expectConflict(() -> StockIdentity.verify(conn, uidMerchant, 1),
        "bag + full merchant sale duplicate must be rejected");
    assertDuplicateSerialDetected(conn, "character_inventory <-> track2_merchant_sale");
    exec(conn, "DELETE FROM character_inventory WHERE id=101");
    return 3;
  }

  private static int verifyOverlapCustodyCases(Connection conn) throws Exception {
    long uidDual = (1L << 32) | 510_003L;
    // Case 4: Dual custody across p14_salvage_recovery + track2_merchant_sale(was_full=1).
    insertSalvageTicket(conn, 201L, uidDual);
    insertMerchantSale(conn, 3, uidDual, 1);
    require(StockIdentity.countActiveCustody(conn, uidDual) == 2L,
        "salvage vault + full merchant sale overlap must yield custody count 2");
    expectConflict(() -> StockIdentity.verify(conn, uidDual, 0),
        "dual vault+merchant custody must reject verify(0)");
    expectConflict(() -> StockIdentity.verify(conn, uidDual, 1),
        "dual vault+merchant custody must reject verify(1)");
    assertDuplicateSerialDetected(conn, "p14_salvage_recovery <-> track2_merchant_sale");
    exec(conn, "DELETE FROM p14_salvage_recovery WHERE id=201");
    // Case 5: Duplicate custody across character_inventory + p14_salvage_recovery.
    insertBagRow(conn, 102L, 2, uidDual, GEAR, 1);
    exec(conn, "DELETE FROM track2_merchant_sale WHERE id=3");
    insertSalvageTicket(conn, 202L, uidDual);
    require(StockIdentity.countActiveCustody(conn, uidDual) == 2L,
        "bag + salvage vault duplicate must yield custody count 2");
    expectConflict(() -> StockIdentity.verify(conn, uidDual, 1),
        "bag + salvage vault duplicate must be rejected");
    assertDuplicateSerialDetected(conn, "character_inventory <-> p14_salvage_recovery");
    exec(conn, "DELETE FROM p14_salvage_recovery WHERE id=202");
    L123InvariantSentinel.assertAll(conn);
    return 2;
  }

  private static Database openSeededDb(Path dbFile, Path resource) throws Exception {
    Database db = new Database(dbFile.toString(), soloBalance());
    db.applySchema();
    EquipmentMigration.apply(db, resource.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resource.toString()));
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      seedCatalogAndCharacter(conn, st, resource);
    }
    return db;
  }

  private static void seedCatalogAndCharacter(Connection conn, Statement st, Path resource)
      throws Exception {
    st.executeUpdate("INSERT INTO account(id,login,password_hash) VALUES(1,'l123-salvage','')");
    st.executeUpdate(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(1,1,0,'L123SalvageHero',0,75," + START_GOLD + ")");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    st.execute(
        "INSERT INTO inventory_tab_map(code,tab_value,scope) "
            + "VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
        + "ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
        + "row_id INTEGER PRIMARY KEY,Id TEXT,ItemLevel INTEGER,Grade TEXT,"
        + "InventoryTab TEXT,EquipInfo_EquipPart TEXT,Disassemblable TEXT,"
        + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,"
        + "src_file TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)");
    st.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'" + GEAR + "',75,'RARE','EQUIPMENT_TAB','MAIN_WEAPON','true',1,0,100.0,"
        + "'Item/Weapon.xml','AttackPower','120'),"
        + "(2,'" + SHARD + "',1,'LOW','MATERIAL_TAB','','false',999,0,100.0,'Item/Material.xml',NULL,NULL),"
        + "(3,'" + STONE + "',1,'LOW','CONSUME_TAB','','false',999,0,100.0,'Item/Consume.xml',NULL,NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput("
        + "row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,"
        + "_ordinal TEXT,ItemId TEXT,QuantityRange TEXT)");
    var quote = new SalvageFormulas(resource)
        .quote(GEAR, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
    exec(conn, "INSERT INTO ItemDisassemblyInfo VALUES(1,?,?)", quote.outputKey(), "ItemDisassemblyInfo.xml");
    exec(conn, "INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0',?,?)",
        SHARD, "(" + EXPECTED_SHARDS + "," + EXPECTED_SHARDS + ")");
    st.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
        + "instance_id INTEGER PRIMARY KEY,character_id INTEGER NOT NULL,misses INTEGER NOT NULL DEFAULT 0)");
    st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
        + "VALUES(1," + SlotKey.of(GEAR_SLOT) + "," + GEAR_SLOT + "," + GEAR_SERIAL_LO + ","
        + GEAR_SERIAL_HI + ",'" + GEAR + "',1,'RARE',100.0,1,0," + ENHANCE_LEVEL + ",'',0)");
    long gearId = scalar(conn, "SELECT id FROM character_inventory WHERE character_id=1 AND slot_index=?",
        GEAR_SLOT);
    exec(conn, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
        + "VALUES(?,'ENHANCE','AttackPower',95.0,'l123-enhance')", gearId);
    exec(conn, "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,1,2)", gearId);
    st.execute("UPDATE item_serial_seq SET next_serial=300100 WHERE id=1");
  }

  private static VaultSnapshot captureSnapshot(Database db) throws Exception {
    try (Connection conn = db.open()) {
      long gearId = scalar(conn,
          "SELECT id FROM character_inventory WHERE character_id=? AND tab=0 AND slot_index=?",
          OWNER, GEAR_SLOT);
      long uid = StockIdentity.owned(conn, OWNER, gearId);
      long gold = scalar(conn, "SELECT gold FROM game_character WHERE id=?", OWNER);
      long shards = RewardInventory.count(conn, OWNER, SHARD);
      long stones = RewardInventory.count(conn, OWNER, STONE);
      long ledgerTx = ledgerTxCount(conn);
      byte[] wire = encodeGearWire(conn, gearId);
      return new VaultSnapshot(gearId, uid, gold, shards, stones, ledgerTx, wire);
    }
  }

  private static byte[] encodeGearWire(Connection conn, long gearId) throws SQLException {
    String sql = "SELECT item_row_id,option_choice FROM character_inventory WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, gearId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "missing gear row id=" + gearId);
        var row = new FeatureDb.InvRow(
            gearId, GEAR_SLOT, 0, rs.getLong(1), GEAR, 1, false, rs.getString(2));
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(conn, row, 1));
      }
    }
  }

  private static void createSevenCustodyTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate("INSERT INTO account(id,login,password_hash) VALUES(1,'custody-proof','')");
      st.executeUpdate("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'CustodyHero',0,75,100000)");
      st.execute("CREATE TABLE IF NOT EXISTS economy_auction_escrow("
          + "oid INTEGER PRIMARY KEY,seller INTEGER NOT NULL,item_uid INTEGER NOT NULL UNIQUE,"
          + "item_id TEXT NOT NULL,qty INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS auction_listings("
          + "listing_id INTEGER PRIMARY KEY,seller_id INTEGER NOT NULL,status TEXT NOT NULL,"
          + "item_uid INTEGER NOT NULL,stack_count INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE IF NOT EXISTS mail_attachments("
          + "attach_id INTEGER PRIMARY KEY,mail_id INTEGER NOT NULL DEFAULT 1,state TEXT NOT NULL,"
          + "item_uid INTEGER NOT NULL,stack_count INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE IF NOT EXISTS trade_escrow_items("
          + "escrow_id INTEGER PRIMARY KEY,owner_id INTEGER NOT NULL,state TEXT NOT NULL,"
          + "item_uid INTEGER NOT NULL,stack_count INTEGER NOT NULL DEFAULT 1)");
      st.execute("CREATE TABLE IF NOT EXISTS p14_salvage_recovery("
          + "ticket INTEGER PRIMARY KEY AUTOINCREMENT,uid INTEGER NOT NULL UNIQUE,fee INTEGER NOT NULL,"
          + "native_bytes BLOB NOT NULL,id INTEGER NOT NULL UNIQUE,character_id INTEGER NOT NULL,"
          + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,grade TEXT,"
          + "durability REAL,stack_count INTEGER NOT NULL,equipped INTEGER NOT NULL,"
          + "enhance_level INTEGER NOT NULL,created_at TEXT,option_choice TEXT,expire_time TEXT,"
          + "tab INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS track2_merchant_sale("
          + "id INTEGER PRIMARY KEY,owner INTEGER NOT NULL,vendor TEXT NOT NULL,sold_for INTEGER NOT NULL,"
          + "original_instance INTEGER NOT NULL,was_full INTEGER NOT NULL,original_tab INTEGER NOT NULL,"
          + "original_slot INTEGER NOT NULL,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,"
          + "serial_lo INTEGER NOT NULL,serial_hi INTEGER NOT NULL,grade TEXT,durability REAL,"
          + "enhance_level INTEGER NOT NULL,amount INTEGER NOT NULL)");
    }
  }

  private static void insertBagRow(
      Connection conn, long rowId, int slot, long uid, String itemId, int stack) throws SQLException {
    exec(conn,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab) "
            + "VALUES(?,1,?,?,?,?,?,1,'RARE',100.0,?,0,0,0)",
        rowId, SlotKey.of(slot), slot, uid & 0xFFFFFFFFL, uid >>> 32, itemId, stack);
  }

  private static void insertMerchantSale(Connection conn, long saleId, long uid, int wasFull)
      throws SQLException {
    exec(conn,
        "INSERT INTO track2_merchant_sale(id,owner,vendor,sold_for,original_instance,was_full,"
            + "original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,"
            + "durability,enhance_level,amount) "
            + "VALUES(?,1,'VendorTown',750,?,?,0,0,?,1,?,?,'RARE',100.0,9,1)",
        saleId, saleId, wasFull, GEAR, uid & 0xFFFFFFFFL, uid >>> 32);
  }

  private static void insertSalvageTicket(Connection conn, long origId, long uid) throws SQLException {
    exec(conn,
        "INSERT INTO p14_salvage_recovery(uid,fee,native_bytes,id,character_id,slot_key,slot_index,"
            + "item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
            + "enhance_level,tab) VALUES(?,1000,X'0102',?,1,1,0,?,?,?,1,'RARE',100.0,1,0,9,0)",
        uid, origId, uid & 0xFFFFFFFFL, uid >>> 32, GEAR);
  }

  private static void assertDuplicateSerialDetected(Connection conn, String expectedPair)
      throws SQLException {
    Report report = L123InvariantSentinel.inspect(conn);
    boolean found = report.violations().stream()
        .anyMatch(v -> "DUPLICATE_ITEM_SERIAL".equals(v.kind()) && expectedPair.equals(v.table()));
    require(found, "sentinel missed expected duplicate serial pair: " + expectedPair);
  }

  private static void expectConflict(SqlAction action, String message) throws Exception {
    try {
      action.run();
    } catch (Throwable ex) {
      if (isStockIdentityConflict(ex)) {
        return;
      }
      throw new AssertionError(message + " (unexpected exception: " + ex + ")", ex);
    }
    throw new AssertionError(message);
  }

  private static boolean isStockIdentityConflict(Throwable ex) {
    for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
      if (cur instanceof BusinessRejectionException
          && cur.getMessage() != null
          && cur.getMessage().contains("Non-unique or absent stock identity")) {
        return true;
      }
    }
    return false;
  }

  private static SoloBalance soloBalance() {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return SoloBalance.from(props);
  }

  private static Path resolveResourceRoot(String[] args) {
    if (args.length > 0) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    Path direct = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(direct)) {
      return direct;
    }
    Path parent = Path.of("../resource-minimal").toAbsolutePath().normalize();
    require(Files.isDirectory(parent), "resource-minimal directory not found");
    return parent;
  }

  private static void exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long ledgerTxCount(Connection conn) throws SQLException {
    return StockIdentity.table(conn, "economy_ledger_tx")
        ? count(conn, "SELECT count(*) FROM economy_ledger_tx")
        : 0L;
  }

  private static long count(Connection conn, String sql, Object... args) throws SQLException {
    return scalar(conn, sql, args);
  }

  private static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "query returned no row: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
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
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ex) {
          System.err.println("[L123SalvageVaultCustody] delete warning " + path + ": " + ex.getMessage());
        }
      });
    } catch (IOException ex) {
      System.err.println("[L123SalvageVaultCustody] cleanup warning: " + ex.getMessage());
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }
}
