// 【模块职责】实弹复现 NEW_5_BANK_SERIAL_BUG 存仓命名丢失与错绑 item_serial=1，并验证 L087_BankSerialMetadataGuard 守恒与取仓防合并。
// 【上游入口与下游输出】独立驱动 BankService 与 L087_BankSerialMetadataGuard，使用隔离临时 SQLite 库验证基线缺陷与防线迁移。
// 【线程模型与不变量】所有防线迁移在同一 JDBC 事务内执行；断言未绑定命名丢失复现、已绑定错绑复现、防线迁移守恒误差为 0 与旧表兼容。
// 【安全修改指南（供人类与轻量 AI 阅读）】次日将 BankItemTransfers.java:L162 改为 rows.getLong(14) 前可运行本类核对基线复现与防线回归。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.BankService;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L087_BankSerialMetadataGuard;
import org.jfzr.redteam.guards.L087_BankSerialMetadataGuard.ConservationSnapshot;
import org.jfzr.redteam.guards.L087_BankSerialMetadataGuard.GivenNameRecord;

public final class L087_BankDepositSerialBugTest {
  private static final int CHAR_ID = 101;
  private static final int ACCOUNT_ID = 10;
  private static final int PERSONAL_CAT = 0;
  private static final int EQUIP_TAB = 0;
  private static final long UPDATED_AT = 1_700_000_123_000L;

  private L087_BankDepositSerialBugTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l087-bank-serial-bug-");
    try {
      verifyBaselineUnboundGivenNameLoss(workDir.resolve("baseline_unbound_loss.db"));
      verifyBaselineBoundMisreadsSerialOne(workDir.resolve("baseline_bound_serial1.db"));
      verifyBaselineWithdrawAntiMergeBypass(workDir.resolve("baseline_withdraw_merge.db"));
      verifyGuardUnboundMigrationAndWithdrawRestore(workDir.resolve("guarded_unbound.db"));
      verifyGuardBoundMigrationNoCrossContamination(workDir.resolve("guarded_bound.db"));
      verifyGuardWithdrawAntiMergeProtection(workDir.resolve("guarded_withdraw_merge.db"));
      verifyLegacySchemaFallbackAndConservationCheck(workDir.resolve("legacy_fallback.db"));
      System.out.println("PASS: L087_BankDepositSerialBugTest (all 7 checks passed)");
    } finally {
      deleteTempTree(workDir);
    }
  }

  private static void verifyBaselineUnboundGivenNameLoss(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long realSerial = 50_001L;
      seedBagItem(db, CHAR_ID, EQUIP_TAB, 0, realSerial, 7560L, "EQ_Excalibur", 1, 0);
      seedGivenName(db, CHAR_ID, realSerial, "Excalibur", UPDATED_AT);

      ConservationSnapshot before = captureSnapshot(db, CHAR_ID, CHAR_ID, PERSONAL_CAT);
      require(before.equipTableCount() == 1 && before.bankBackupCount() == 0, "expected 1 equip name");

      bank.putItem(CHAR_ID, EQUIP_TAB, 0, 1, PERSONAL_CAT, 0, 0);

      ConservationSnapshot after = captureSnapshot(db, CHAR_ID, CHAR_ID, PERSONAL_CAT);
      require(after.equipTableCount() == 0, "baseline bug must delete real serial from equip table");
      require(after.bankBackupCount() == 0, "baseline bug must skip ext_attr backup when is_bound=0");
      assertThrowsIllegalState(
          () -> L087_BankSerialMetadataGuard.assertGivenNameConservation(before, after),
          "conservation guard must flag unbound given-name loss");
      System.out.printf(
          "PASS [1/7] Baseline unbound loss reproduced: putItem=OK givenNameLeftInEquipTable=%d extAttrBackupCount=%d%n",
          after.equipTableCount(), after.bankBackupCount());
    }
  }

  private static void verifyBaselineBoundMisreadsSerialOne(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long decoySerial = 1L;
      long boundSerial = 50_002L;
      seedBagItem(db, CHAR_ID, EQUIP_TAB, 0, decoySerial, 7561L, "EQ_Decoy", 1, 0);
      seedGivenName(db, CHAR_ID, decoySerial, "DecoySerialOne", UPDATED_AT);
      seedBagItem(db, CHAR_ID, EQUIP_TAB, 1, boundSerial, 7562L, "EQ_Mjolnir", 1, 1);
      seedGivenName(db, CHAR_ID, boundSerial, "Mjolnir", UPDATED_AT);

      bank.putItem(CHAR_ID, EQUIP_TAB, 1, 1, PERSONAL_CAT, 0, 0);

      String backedUpPayload = querySingleString(
          db,
          "SELECT payload_json FROM p8_bank_item_ext_attr WHERE attr_table='p12_equipment_given_name'");
      require(
          backedUpPayload != null && backedUpPayload.contains("DecoySerialOne"),
          "baseline bug must misread item_serial=1 for bound item, got: " + backedUpPayload);
      int mjolnirLeft = countRows(
          db, "SELECT COUNT(*) FROM p12_equipment_given_name WHERE item_serial=" + boundSerial);
      require(mjolnirLeft == 0, "baseline debitBag must still delete Mjolnir real serial");
      System.out.println(
          "PASS [2/7] Baseline bound misread reproduced: is_bound=1 stole DecoySerialOne and dropped Mjolnir");
    }
  }

  private static void verifyBaselineWithdrawAntiMergeBypass(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      seedStackableItemInfo(db, 8801L, "STACK_CHARM", 99);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 8801L, "STACK_CHARM", 2, 0);
      seedBagItem(db, CHAR_ID, EQUIP_TAB, 0, 50_003L, 8801L, "STACK_CHARM", 1, 0);
      seedGivenName(db, CHAR_ID, 50_003L, "NamedStack", UPDATED_AT);

      bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 2, EQUIP_TAB, 0);

      int mergedStack = (int) queryScalar(
          db, "SELECT stack_count FROM character_inventory WHERE character_id=" + CHAR_ID + " AND slot_index=0");
      require(mergedStack == 3, "baseline creditBag bypasses anti-merge onto named unbound slot, got " + mergedStack);
      System.out.println(
          "PASS [3/7] Baseline withdraw anti-merge bypass reproduced: unnamed bank stack merged onto named unbound slot (stack=3)");
    }
  }

  private static void verifyGuardUnboundMigrationAndWithdrawRestore(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long realSerial = 50_001L;
      String specialName = "Excalibur \"MK-II\"";
      long invId = seedBagItem(db, CHAR_ID, EQUIP_TAB, 0, realSerial, 7560L, "EQ_Excalibur", 1, 0);
      seedGivenName(db, CHAR_ID, realSerial, specialName, UPDATED_AT);

      long bankItemId = runGuardedDepositTx(db, CHAR_ID, invId, PERSONAL_CAT, 0, 0, 7560L, "EQ_Excalibur", 0);

      ConservationSnapshot afterDeposit = captureSnapshot(db, CHAR_ID, CHAR_ID, PERSONAL_CAT);
      require(afterDeposit.equipTableCount() == 0, "equip table row must be migrated away");
      require(afterDeposit.bankBackupCount() == 1, "bank ext_attr backup must hold 1 row");
      require(afterDeposit.totalCount() == 1, "total given-name count must stay conserved at 1");

      var withdrawn = bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, EQUIP_TAB, 0);
      long newSerial = queryScalar(
          db, "SELECT item_serial FROM character_inventory WHERE id=" + withdrawn.bagAfter().id());
      require(newSerial > 0L, "withdrawn item must receive positive allocated item_serial");
      String restoredName = querySingleString(
          db,
          "SELECT given_name FROM p12_equipment_given_name WHERE character_id="
              + CHAR_ID
              + " AND item_serial="
              + newSerial);
      require(
          specialName.equals(restoredName),
          "withdrawn item must restore exact given name, expected=" + specialName + ", got=" + restoredName);
      System.out.printf(
          "PASS [4/7] Guarded unbound deposit + withdraw restore verified: bankItemId=%d restored=%s under serial=%d%n",
          bankItemId, restoredName, newSerial);
    }
  }

  private static void verifyGuardBoundMigrationNoCrossContamination(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, true)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      seedBagItem(db, CHAR_ID, EQUIP_TAB, 0, 1L, 7561L, "EQ_Decoy", 1, 0);
      seedGivenName(db, CHAR_ID, 1L, "DecoySerialOne", UPDATED_AT);
      long namedBoundId = seedBagItem(db, CHAR_ID, EQUIP_TAB, 1, 50_002L, 7562L, "EQ_Mjolnir", 1, 1);
      seedGivenName(db, CHAR_ID, 50_002L, "Mjolnir", UPDATED_AT);
      long unnamedBoundId = seedBagItem(db, CHAR_ID, EQUIP_TAB, 2, 50_004L, 7563L, "EQ_PlainBound", 1, 1);

      long namedBankId =
          runGuardedDepositTx(db, CHAR_ID, namedBoundId, PERSONAL_CAT, 0, 0, 7562L, "EQ_Mjolnir", 1);
      long unnamedBankId =
          runGuardedDepositTx(db, CHAR_ID, unnamedBoundId, PERSONAL_CAT, 0, 1, 7563L, "EQ_PlainBound", 1);

      String namedPayload = querySingleString(
          db,
          "SELECT payload_json FROM p8_bank_item_ext_attr WHERE bank_item_id=" + namedBankId);
      require(
          namedPayload != null && namedPayload.contains("Mjolnir") && !namedPayload.contains("DecoySerialOne"),
          "bound named item must migrate Mjolnir, got: " + namedPayload);
      int unnamedBackups = countRows(
          db, "SELECT COUNT(*) FROM p8_bank_item_ext_attr WHERE bank_item_id=" + unnamedBankId);
      require(unnamedBackups == 0, "bound unnamed item must not steal DecoySerialOne");
      String decoyStillPresent = querySingleString(
          db, "SELECT given_name FROM p12_equipment_given_name WHERE character_id=" + CHAR_ID + " AND item_serial=1");
      require("DecoySerialOne".equals(decoyStillPresent), "decoy item_serial=1 must stay untouched");
      ConservationSnapshot finalSnap = captureSnapshot(db, CHAR_ID, CHAR_ID, PERSONAL_CAT);
      require(finalSnap.equipTableCount() == 1 && finalSnap.bankBackupCount() == 1, "total names must stay 2");
      System.out.println(
          "PASS [5/7] Guarded bound deposit verified: Mjolnir migrated, plain bound stayed empty, decoy serial=1 untouched");
    }
  }

  private static void verifyGuardWithdrawAntiMergeProtection(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, true)) {
      long decoyId = seedBagItem(db, CHAR_ID, EQUIP_TAB, 0, 1L, 7561L, "EQ_Decoy", 1, 0);
      seedGivenName(db, CHAR_ID, 1L, "DecoySerialOne", UPDATED_AT);
      long unboundNamedId = seedBagItem(db, CHAR_ID, EQUIP_TAB, 1, 50_003L, 8801L, "STACK_CHARM", 1, 0);
      seedGivenName(db, CHAR_ID, 50_003L, "NamedStack", UPDATED_AT);
      long boundUnnamedId = seedBagItem(db, CHAR_ID, EQUIP_TAB, 2, 50_004L, 8801L, "STACK_CHARM", 1, 1);

      try (Connection conn = db.open()) {
        require(
            L087_BankSerialMetadataGuard.readRealItemSerialBySlot(conn, CHAR_ID, EQUIP_TAB, 1) == 50_003L,
            "slot 1 real serial must be 50003");
        require(
            L087_BankSerialMetadataGuard.hasRealEquipmentGivenName(conn, CHAR_ID, decoyId),
            "decoy must report given name");
        assertThrowsIllegalArg(
            () -> L087_BankSerialMetadataGuard.requireDestinationBagHasNoGivenName(conn, CHAR_ID, unboundNamedId),
            "withdraw merge onto unbound named slot must be rejected");
        L087_BankSerialMetadataGuard.requireDestinationBagHasNoGivenName(conn, CHAR_ID, boundUnnamedId);
      }
      System.out.println(
          "PASS [6/7] Guarded withdraw anti-merge verified: unbound named rejected, bound unnamed allowed despite serial=1 decoy");
    }
  }

  private static void verifyLegacySchemaFallbackAndConservationCheck(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, false)) {
      long legacyInvId = seedLegacyBagItemWithoutSerial(db, CHAR_ID, EQUIP_TAB, 0, 7560L, "EQ_Legacy");
      try (Connection conn = db.open()) {
        long serial = L087_BankSerialMetadataGuard.readRealItemSerial(conn, CHAR_ID, legacyInvId);
        long slotSerial = L087_BankSerialMetadataGuard.readRealItemSerialBySlot(conn, CHAR_ID, EQUIP_TAB, 0);
        require(serial == 0L && slotSerial == 0L, "legacy schema without item_serial must fall back to 0L");
        GivenNameRecord rec =
            L087_BankSerialMetadataGuard.readGivenNameByRealSerial(conn, CHAR_ID, legacyInvId);
        require(rec == null, "legacy schema without given_name table must return null");
        L087_BankSerialMetadataGuard.requireDestinationBagHasNoGivenName(conn, CHAR_ID, legacyInvId);
        ConservationSnapshot snap =
            L087_BankSerialMetadataGuard.captureConservationSnapshot(conn, CHAR_ID, CHAR_ID, PERSONAL_CAT);
        require(snap.totalCount() == 0, "legacy schema conservation snapshot must be 0");
      }
      System.out.println(
          "PASS [7/7] Legacy schema without item_serial / p12_equipment_given_name degraded safely to 0L");
    }
  }

  private static long runGuardedDepositTx(
      Database db,
      long characterId,
      long invId,
      int category,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int isBound)
      throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try {
        long bankItemId = insertBankItemInTx(conn, characterId, category, page, slot, itemRowId, itemId, isBound);
        L087_BankSerialMetadataGuard.migrateGivenNameToBankAtomic(
            conn, characterId, invId, bankItemId, characterId, category);
        try (PreparedStatement del =
            conn.prepareStatement("DELETE FROM character_inventory WHERE id=? AND character_id=?")) {
          del.setLong(1, invId);
          del.setLong(2, characterId);
          require(del.executeUpdate() == 1, "expected 1 deleted bag row");
        }
        conn.commit();
        return bankItemId;
      } catch (Exception ex) {
        conn.rollback();
        throw ex;
      }
    }
  }

  private static long insertBankItemInTx(
      Connection conn,
      long ownerId,
      int category,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int isBound)
      throws Exception {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice,is_bound) VALUES(?,?,?,?,?,?,1,0,'RARE',100,'',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        Statement st = conn.createStatement()) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, isBound);
      ps.executeUpdate();
      try (ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static ConservationSnapshot captureSnapshot(
      Database db, long characterId, long ownerId, int category) throws Exception {
    try (Connection conn = db.open()) {
      return L087_BankSerialMetadataGuard.captureConservationSnapshot(conn, characterId, ownerId, category);
    }
  }

  private static Database openIsolatedDb(Path dbPath, boolean modernSchema) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    if (modernSchema) {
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
      exec(
          db,
          """
          CREATE TABLE IF NOT EXISTS p12_equipment_given_name(
              character_id INTEGER NOT NULL,
              item_serial INTEGER NOT NULL,
              given_name TEXT NOT NULL,
              updated_at INTEGER NOT NULL,
              PRIMARY KEY (character_id, item_serial)
          )
          """);
      exec(
          db,
          """
          CREATE TABLE IF NOT EXISTS ItemInfo(
              row_id INTEGER PRIMARY KEY,
              Id TEXT NOT NULL,
              BindType TEXT NOT NULL DEFAULT 'NONE',
              InventoryTab TEXT NOT NULL DEFAULT 'EQUIP',
              MaxStackCount INTEGER NOT NULL DEFAULT 1,
              Grade TEXT NOT NULL DEFAULT 'RARE',
              EquipInfo_MaxDurability REAL NOT NULL DEFAULT 100,
              ItemLevel INTEGER NOT NULL DEFAULT 1,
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
              attack_power REAL NOT NULL DEFAULT 0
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
              source TEXT NOT NULL
          )
          """);
      exec(
          db,
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,Grade,EquipInfo_MaxDurability) VALUES "
              + "(7560,'EQ_Excalibur','NONE','EQUIP',1,'RARE',100),"
              + "(7561,'EQ_Decoy','NONE','EQUIP',1,'RARE',100),"
              + "(7562,'EQ_Mjolnir','NONE','EQUIP',1,'RARE',100),"
              + "(7563,'EQ_PlainBound','NONE','EQUIP',1,'RARE',100)");
    } else {
      exec(
          db,
          """
          CREATE TABLE IF NOT EXISTS character_inventory(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              slot_index INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              item_row_id INTEGER DEFAULT 0,
              grade TEXT DEFAULT 'RARE',
              durability REAL DEFAULT 100,
              stack_count INTEGER DEFAULT 1,
              equipped INTEGER DEFAULT 0,
              enhance_level INTEGER NOT NULL DEFAULT 0,
              option_choice TEXT DEFAULT '',
              tab INTEGER NOT NULL DEFAULT 0
          )
          """);
    }
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l087_serial','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",0,'L087SerialTester',1,60,10000)");
    InventoryItemBusiness.bind(db, new EquipmentDao(db, ""));
    return db;
  }

  private static long seedBagItem(
      Database db,
      long characterId,
      int tab,
      int slot,
      long itemSerial,
      long itemRowId,
      String itemId,
      int stackCount,
      int isBound)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,option_choice,tab,is_bound) "
            + "VALUES(?,?,?,?,0,?,?,'RARE',100,?,0,0,'',?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        Statement st = conn.createStatement()) {
      ps.setLong(1, characterId);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, itemSerial);
      ps.setString(5, itemId);
      ps.setLong(6, itemRowId);
      ps.setInt(7, stackCount);
      ps.setInt(8, tab);
      ps.setInt(9, isBound);
      ps.executeUpdate();
      try (ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static long seedLegacyBagItemWithoutSerial(
      Database db, long characterId, int tab, int slot, long itemRowId, String itemId)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_index,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(?,?,?,?,1,0,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        Statement st = conn.createStatement()) {
      ps.setLong(1, characterId);
      ps.setInt(2, slot);
      ps.setString(3, itemId);
      ps.setLong(4, itemRowId);
      ps.setInt(5, tab);
      ps.executeUpdate();
      try (ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void seedGivenName(
      Database db, long characterId, long itemSerial, String givenName, long updatedAt)
      throws Exception {
    String sql =
        "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
            + "VALUES(?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, itemSerial);
      ps.setString(3, givenName);
      ps.setLong(4, updatedAt);
      ps.executeUpdate();
    }
  }

  private static void seedBankItem(
      Database db,
      long ownerId,
      int category,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int stackCount,
      int isBound)
      throws Exception {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice,is_bound) VALUES(?,?,?,?,?,?,?,0,'RARE',100,'',?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, stackCount);
      ps.setInt(8, isBound);
      ps.executeUpdate();
    }
  }

  private static void seedStackableItemInfo(
      Database db, long rowId, String itemId, int maxStackCount) throws Exception {
    String sql =
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount,Grade,EquipInfo_MaxDurability) "
            + "VALUES(?,?,'NONE','EQUIP',?,'RARE',100)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      ps.setString(2, itemId);
      ps.setInt(3, maxStackCount);
      ps.executeUpdate();
    }
  }

  private static int countRows(Database db, String sql) throws Exception {
    return (int) queryScalar(db, sql);
  }

  private static long queryScalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static String querySingleString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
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

  private static void assertThrowsIllegalState(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalStateException: " + message);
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
