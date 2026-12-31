// 【模块职责】实弹验证 L065 合成底材托管与穿戴拦截、合成双式账本、保护符/锁定石入账及 0xD73C 回包与 60812 同步矩阵。
// 【上游入口与下游输出】独立创建隔离临时 SQLite 库驱动 L065_CraftAndReidentifyLedgerGuard、StockIdentity 与 UnifiedGameLedgerRepository。
// 【线程模型与不变量】单进程独占临时目录，开启 PRAGMA foreign_keys=ON；全量校验双式借贷守恒、6 张托管表拦截与降级模式兼容。
// 【安全修改指南】不触碰真实存档；调整 L065_CraftAndReidentifyLedgerGuard 契约后必须重跑本测试。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L065_CraftAndReidentifyLedgerGuard;
import org.jfzr.redteam.guards.L065_CraftAndReidentifyLedgerGuard.ReidentifyReplyPlan;

public final class L065_CraftAndReidentifyLedgerFuzzTest {
  private static final long OWNER = 1L;
  private static final String MAT_ORE = "mat_l065_ore";
  private static final String MAT_CORE = "mat_l065_core";
  private static final String EQ_BASE = "eq_l065_base_sword";
  private static final String EQ_OUT = "eq_l065_crafted_sword";
  private static final String PROTECTOR = "Reidentify_Protector_L065";
  private static final String LOCK_STONE = "Reidentify_Lock_L065";

  private L065_CraftAndReidentifyLedgerFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l065-craft-reid-");
    verifyCustodyAndWornRejection(tempDir.resolve("custody.db"));
    verifyLegacyMinimalSchemaCompat(tempDir.resolve("legacy.db"));
    verifyCraftDoubleEntryLedger(tempDir.resolve("craft_ledger.db"));
    verifyCraftLedgerDegradedMode(tempDir.resolve("craft_degraded.db"));
    verifyReidentifyModifierLedger(tempDir.resolve("reidentify_ledger.db"));
    verifyReidentifyModifierDegradedMode(tempDir.resolve("reidentify_degraded.db"));
    verifyProtocolReplyAndSyncMatrix();
    System.out.println(
        "PASS L065_CraftAndReidentifyLedgerFuzzTest custody=true worn=true craftLedger=true "
            + "modifierLedger=true degraded=true protocolMatrix=true");
  }

  private static void verifyCustodyAndWornRejection(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedFullSchema(db);
      seedInventoryRow(db, 101L, 0, 0, 1001L, EQ_BASE, 1, 900101L, 0);
      seedInventoryRow(db, 102L, 0, 1, 1001L, EQ_BASE, 1, 900102L, 0);
      seedInventoryRow(db, 103L, 0, 2, 1001L, EQ_BASE, 1, 900103L, 0);
      seedInventoryRow(db, 104L, 0, 3, 1001L, EQ_BASE, 1, 900104L, 0);
      seedInventoryRow(db, 105L, 0, 4, 1001L, EQ_BASE, 1, 900105L, 0);
      seedInventoryRow(db, 106L, 0, 5, 1001L, EQ_BASE, 1, 900106L, 0);
      seedInventoryRow(db, 107L, 0, 6, 1001L, EQ_BASE, 1, 900107L, 0);
      seedInventoryRow(db, 108L, 0, 7, 1001L, EQ_BASE, 1, 900108L, 0);
      seedInventoryRow(db, 109L, 0, 8, 1001L, EQ_BASE, 1, 900109L, 0);

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO economy_auction_escrow VALUES(1,1,900101,'eq',1,100,999999,1001,'RARE',100,900101,0,0)");
        st.execute(
            "INSERT INTO auction_listings(id,status,item_uid) VALUES(1,'ACTIVE',900102)");
        st.execute(
            "INSERT INTO mail_attachments(id,state,item_uid) VALUES(1,'HELD',900103)");
        st.execute(
            "INSERT INTO trade_escrow_items(id,state,item_uid) VALUES(1,'HELD',900104)");
        st.execute(
            "INSERT INTO p14_salvage_recovery(ticket,item_serial,item_serial_hi) VALUES(1,900105,0)");
        st.execute(
            "INSERT INTO track2_merchant_sale(id,was_full,serial_lo,serial_hi) VALUES(1,1,900106,0)");
        st.execute(
            "INSERT INTO character_equipment(character_id,slot,instance_id) VALUES(1,'MAIN_WEAPON',107)");
        st.execute(
            "INSERT INTO p3_worn(character_id,slot,instance) VALUES(1,'SUB_WEAPON',108)");
      }

      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        for (long escrowedRowId = 101L; escrowedRowId <= 106L; escrowedRowId++) {
          long targetId = escrowedRowId;
          expectBusinessRejection(
              () -> L065_CraftAndReidentifyLedgerGuard.verifyCraftMaterialCustody(conn, OWNER, targetId),
              "Non-unique or absent stock identity");
        }
        require(L065_CraftAndReidentifyLedgerGuard.isWornInEquipmentTables(conn, OWNER, 107L),
            "character_equipment row must be detected as worn");
        expectBusinessRejection(
            () -> L065_CraftAndReidentifyLedgerGuard.verifyCraftMaterialCustody(conn, OWNER, 107L),
            "Craft material is currently equipped");
        require(L065_CraftAndReidentifyLedgerGuard.isWornInEquipmentTables(conn, OWNER, 108L),
            "p3_worn row must be detected as worn");
        expectBusinessRejection(
            () -> L065_CraftAndReidentifyLedgerGuard.verifyCraftMaterialCustody(conn, OWNER, 108L),
            "Craft material is currently equipped");

        long cleanUid = L065_CraftAndReidentifyLedgerGuard.verifyCraftMaterialCustody(conn, OWNER, 109L);
        require(cleanUid == 900109L, "clean base equipment must pass custody verification");

        var candidate = new FeatureDb.InvRow(101L, 0, 0, 1001L, EQ_BASE, 1, false, "");
        expectBusinessRejection(
            () -> L065_CraftAndReidentifyLedgerGuard.verifyAndCaptureMaterialUids(
                conn, OWNER, List.of(candidate), 1),
            "Non-unique or absent stock identity");
        tx.commit();
      }
    }
  }

  private static void verifyLegacyMinimalSchemaCompat(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE character_inventory (
              id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,
              item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL,
              stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL,
              slot_index INTEGER NOT NULL
            )
            """);
        st.execute(
            "INSERT INTO character_inventory VALUES(501,1,1001,'" + MAT_ORE + "',5,0,0)");
      }
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        require(!L065_CraftAndReidentifyLedgerGuard.isWornInEquipmentTables(conn, OWNER, 501L),
            "missing worn tables must return false");
        long uid = L065_CraftAndReidentifyLedgerGuard.verifyCraftMaterialCustody(conn, OWNER, 501L);
        require(uid == 501L, "legacy schema without serial columns must fall back to row id");
        tx.commit();
      }
    }
  }

  private static void verifyCraftDoubleEntryLedger(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedFullSchema(db);
      seedInventoryRow(db, 201L, 2, 0, 2001L, MAT_ORE, 10, 800201L, 0);
      seedInventoryRow(db, 202L, 2, 1, 2002L, MAT_CORE, 2, 800202L, 0);
      seedInventoryRow(db, 203L, 0, 0, 1001L, EQ_BASE, 1, 800203L, 0);

      var oreBefore = new FeatureDb.InvRow(201L, 0, 2, 2001L, MAT_ORE, 10, false, "");
      var coreBefore = new FeatureDb.InvRow(202L, 1, 2, 2002L, MAT_CORE, 2, false, "");
      var baseBefore = new FeatureDb.InvRow(203L, 0, 0, 1001L, EQ_BASE, 1, false, "");

      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        var captured = new LinkedHashMap<Long, Long>();
        captured.putAll(
            L065_CraftAndReidentifyLedgerGuard.verifyAndCaptureMaterialUids(
                conn, OWNER, List.of(oreBefore), 4));
        captured.putAll(
            L065_CraftAndReidentifyLedgerGuard.verifyAndCaptureMaterialUids(
                conn, OWNER, List.of(coreBefore), 2));
        captured.putAll(
            L065_CraftAndReidentifyLedgerGuard.verifyAndCaptureMaterialUids(
                conn, OWNER, List.of(baseBefore), 1));

        execSql(conn, "UPDATE game_character SET gold=gold-1500 WHERE id=1");
        execSql(conn, "UPDATE character_inventory SET stack_count=6 WHERE id=201");
        execSql(conn, "DELETE FROM character_inventory WHERE id IN (202, 203)");
        execSql(
            conn,
            "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_row_id,"
                + "item_id,stack_count,equipped,option_choice,item_serial,item_serial_hi,expire_time)"
                + " VALUES(204,1,0,0,'0:0',1002,'" + EQ_OUT + "',1,0,'',800204,0,'')");

        var oreAfter = new FeatureDb.InvRow(201L, 0, 2, 2001L, MAT_ORE, 6, false, "");
        var outRow = new FeatureDb.InvRow(204L, 0, 0, 1002L, EQ_OUT, 1, false, "");
        var consumed = List.of(
            new RewardInventory.Removed(oreBefore, oreAfter),
            new RewardInventory.Removed(coreBefore, null),
            new RewardInventory.Removed(baseBefore, null));
        var grants = List.of(new FeatureDb.InventoryChange(outRow, 1));

        L065_CraftAndReidentifyLedgerGuard.recordCraftLedger(
            conn, OWNER, 1500, 8500L, consumed, captured, grants);
        tx.commit();
      }

      try (Connection conn = db.open()) {
        require(scalar(conn, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=?", 0xE4E4) == 1,
            "craft must produce one 0xE4E4 ledger transaction");
        require(scalar(conn, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=?", 0xE4E4) == 10,
            "craft must record 5 double-entry pairs (10 rows): gold + 2 mats + base equip + output");
        require(scalar(conn, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0,
            "double-entry journal must conserve total delta to zero");
        assertJournalPair(conn, "GOLD", 0L, 1500L, 8500L, "character:1", "system:craft", 0xE4E4);
        assertJournalPair(conn, "ITEM:" + MAT_ORE, 800201L, 4L, 6L, "character:1", "system:craft", 0xE4E4);
        assertJournalPair(conn, "ITEM:" + MAT_CORE, 800202L, 2L, 0L, "character:1", "system:craft", 0xE4E4);
        assertJournalPair(conn, "ITEM:" + EQ_BASE, 800203L, 1L, 0L, "character:1", "system:craft", 0xE4E4);
        assertJournalPair(conn, "ITEM:" + EQ_OUT, 800204L, 1L, 1L, "system:craft", "character:1", 0xE4E4);
      }
    }
  }

  private static void verifyCraftLedgerDegradedMode(Path dbFile) throws Exception {
    String prev = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      require(!UnifiedGameLedgerRepository.enabled(), "legacyFallback=true must disable ledger");
      seedFullSchema(db);
      var before = new FeatureDb.InvRow(210L, 0, 2, 2001L, MAT_ORE, 5, false, "");
      var outRow = new FeatureDb.InvRow(211L, 0, 0, 1002L, EQ_OUT, 1, false, "");
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        L065_CraftAndReidentifyLedgerGuard.recordCraftLedger(
            conn,
            OWNER,
            500,
            9500L,
            List.of(new RewardInventory.Removed(before, null)),
            Map.of(210L, 800210L),
            List.of(new FeatureDb.InventoryChange(outRow, 1)));
        tx.commit();
      }
      try (Connection conn = db.open()) {
        require(scalar(conn,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'") == 0,
            "degraded mode must not create ledger tables");
      }
    } finally {
      restoreProperty("jfzr.ledger.legacyFallback", prev);
    }
  }

  private static void verifyReidentifyModifierLedger(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedFullSchema(db);
      seedInventoryRow(db, 301L, 1, 0, 3001L, PROTECTOR, 2, 700301L, 0);
      seedInventoryRow(db, 302L, 1, 1, 3002L, LOCK_STONE, 1, 700302L, 0);
      seedInventoryRow(db, 303L, 1, 2, 3002L, LOCK_STONE, 1, 700303L, 0);

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO trade_escrow_items(id,state,item_uid) VALUES(9,'HELD',700303)");
      }

      var protRow = new FeatureDb.InvRow(301L, 0, 1, 3001L, PROTECTOR, 2, false, "");
      var lockRow = new FeatureDb.InvRow(302L, 1, 1, 3002L, LOCK_STONE, 1, false, "");
      var escrowedLock = new FeatureDb.InvRow(303L, 2, 1, 3002L, LOCK_STONE, 1, false, "");

      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        var protRemoved = L065_CraftAndReidentifyLedgerGuard.consumeReidentifyModifierRow(
            conn, OWNER, protRow, true, L065_CraftAndReidentifyLedgerGuard.OP_REIDENTIFY_ALL_IN_ONE_C2S);
        require(protRemoved.after() != null && protRemoved.after().count() == 1,
            "protector stack must decrement from 2 to 1");

        var lockRemoved = L065_CraftAndReidentifyLedgerGuard.consumeReidentifyModifierRow(
            conn, OWNER, lockRow, true, L065_CraftAndReidentifyLedgerGuard.OP_REIDENTIFY_C2S);
        require(lockRemoved.after() == null, "lock stone stack of 1 must be deleted");

        expectBusinessRejection(
            () -> L065_CraftAndReidentifyLedgerGuard.consumeReidentifyModifierRow(
                conn, OWNER, escrowedLock, true, L065_CraftAndReidentifyLedgerGuard.OP_REIDENTIFY_ALL_IN_ONE_C2S),
            "Non-unique or absent stock identity");
        tx.commit();
      }

      try (Connection conn = db.open()) {
        assertJournalPair(
            conn, "ITEM:" + PROTECTOR, 700301L, 1L, 1L, "character:1", "system:reforge", 0xD73C);
        assertJournalPair(
            conn, "ITEM:" + LOCK_STONE, 700302L, 1L, 0L, "character:1", "system:reforge", 0xDAFF);
        require(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id=301") == 1,
            "persisted protector stack must be 1");
        require(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id=302") == 0,
            "consumed lock stone row must be deleted");
        require(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id=303") == 1,
            "escrowed lock stone must remain untouched");
      }
    }
  }

  private static void verifyReidentifyModifierDegradedMode(Path dbFile) throws Exception {
    String prev = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try (Database db = new Database(dbFile.toString(), soloBalance())) {
      seedFullSchema(db);
      seedInventoryRow(db, 311L, 1, 0, 3001L, PROTECTOR, 2, 700311L, 0);
      var protRow = new FeatureDb.InvRow(311L, 0, 1, 3001L, PROTECTOR, 2, false, "");
      try (Connection conn = db.open(); var tx = new WriteTxn(conn)) {
        require(!L065_CraftAndReidentifyLedgerGuard.shouldJournalModifier(true),
            "shouldJournalModifier must be false when ledger is disabled");
        var removed = L065_CraftAndReidentifyLedgerGuard.consumeReidentifyModifierRow(
            conn, OWNER, protRow, true, L065_CraftAndReidentifyLedgerGuard.OP_REIDENTIFY_ALL_IN_ONE_C2S);
        require(removed.after() != null && removed.after().count() == 1,
            "degraded mode must still decrement modifier stack");
        tx.commit();
      }
      try (Connection conn = db.open()) {
        require(scalar(conn,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'") == 0,
            "degraded mode must not create ledger tables");
      }
    } finally {
      restoreProperty("jfzr.ledger.legacyFallback", prev);
    }
  }

  private static void verifyProtocolReplyAndSyncMatrix() {
    ReidentifyReplyPlan allInOneNoMod =
        L065_CraftAndReidentifyLedgerGuard.planReidentifyReply(0xD73C, false, false);
    require(allInOneNoMod.replyOpcode() == 0xE45E
            && allInOneNoMod.useAllInOneReply()
            && allInOneNoMod.pushBackpackSync60812(),
        "0xD73C without modifiers must reply 0xE45E and push 60812");

    ReidentifyReplyPlan allInOneLockOnly =
        L065_CraftAndReidentifyLedgerGuard.planReidentifyReply(0xD73C, true, false);
    require(allInOneLockOnly.replyOpcode() == 0xE45E
            && allInOneLockOnly.useAllInOneReply()
            && allInOneLockOnly.pushBackpackSync60812(),
        "0xD73C lock stone without protector must reply 0xE45E and push 60812");

    ReidentifyReplyPlan allInOneProtectorPending =
        L065_CraftAndReidentifyLedgerGuard.planReidentifyReply(0xD73C, true, true);
    require(allInOneProtectorPending.replyOpcode() == 0xE45E
            && allInOneProtectorPending.useAllInOneReply()
            && !allInOneProtectorPending.pushBackpackSync60812(),
        "0xD73C with protector pending must reply 0xE45E without 60812");

    ReidentifyReplyPlan standardNoMod =
        L065_CraftAndReidentifyLedgerGuard.planReidentifyReply(0xDAFF, false, false);
    require(standardNoMod.replyOpcode() == 0x3234
            && !standardNoMod.useAllInOneReply()
            && standardNoMod.pushBackpackSync60812(),
        "0xDAFF without modifiers must reply 0x3234 and push 60812");

    ReidentifyReplyPlan standardLockOnly =
        L065_CraftAndReidentifyLedgerGuard.planReidentifyReply(0xDAFF, true, false);
    require(standardLockOnly.replyOpcode() == 0x3234
            && !standardLockOnly.useAllInOneReply()
            && standardLockOnly.pushBackpackSync60812(),
        "0xDAFF lock stone without protector must reply 0x3234 and push 60812");

    ReidentifyReplyPlan standardPending =
        L065_CraftAndReidentifyLedgerGuard.planReidentifyReply(0xDAFF, true, true);
    require(standardPending.replyOpcode() == 0x3234
            && !standardPending.useAllInOneReply()
            && !standardPending.pushBackpackSync60812(),
        "0xDAFF with protector pending must reply 0x3234 without 60812");

    require(L065_CraftAndReidentifyLedgerGuard.shouldPushBackpackSync(0xD73C, false),
        "non-pending 0xD73C must push 60812");
    require(!L065_CraftAndReidentifyLedgerGuard.shouldPushBackpackSync(0xD73C, true),
        "pending 0xD73C must not push 60812");

    expectIllegalArgument(
        () -> L065_CraftAndReidentifyLedgerGuard.planReidentifyReply(0xD73C, false, true),
        "Pending reidentify requires modifiers");
    expectIllegalArgument(
        () -> L065_CraftAndReidentifyLedgerGuard.resolveReidentifyReplyOpcode(0xE4E4),
        "Unsupported reidentify request opcode");
    expectIllegalArgument(
        () -> L065_CraftAndReidentifyLedgerGuard.requireReidentifyOpcode(0),
        "Unsupported reidentify journal opcode");
  }

  private static void seedFullSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(1, 10000, 0)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL)");
      st.execute("INSERT INTO ItemInfo VALUES(1001, '" + EQ_BASE + "', 'EQUIPMENT_TAB')");
      st.execute("INSERT INTO ItemInfo VALUES(1002, '" + EQ_OUT + "', 'EQUIPMENT_TAB')");
      st.execute("INSERT INTO ItemInfo VALUES(2001, '" + MAT_ORE + "', 'MATERIAL_TAB')");
      st.execute("INSERT INTO ItemInfo VALUES(2002, '" + MAT_CORE + "', 'MATERIAL_TAB')");
      st.execute("INSERT INTO ItemInfo VALUES(3001, '" + PROTECTOR + "', 'CONSUME_TAB')");
      st.execute("INSERT INTO ItemInfo VALUES(3002, '" + LOCK_STONE + "', 'CONSUME_TAB')");
      st.execute("""
          CREATE TABLE character_inventory (
            id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL,
            slot_index INTEGER NOT NULL, slot_key TEXT NOT NULL, item_row_id INTEGER NOT NULL,
            item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL,
            option_choice TEXT NOT NULL, item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER NOT NULL, expire_time TEXT
          )
          """);
      st.execute("CREATE TABLE character_equipment (character_id INTEGER, slot TEXT, instance_id INTEGER)");
      st.execute("CREATE TABLE p3_worn (character_id INTEGER, slot TEXT, instance INTEGER)");
      st.execute("""
          CREATE TABLE economy_auction_escrow (
            oid INTEGER PRIMARY KEY, seller INTEGER, item_uid INTEGER, item_id TEXT,
            qty INTEGER, price INTEGER, expires INTEGER, item_row_id INTEGER,
            grade TEXT, durability REAL, origin_uid INTEGER, tab INTEGER, origin_slot INTEGER
          )
          """);
      st.execute("CREATE TABLE auction_listings (id INTEGER PRIMARY KEY, status TEXT, item_uid INTEGER)");
      st.execute("CREATE TABLE mail_attachments (id INTEGER PRIMARY KEY, state TEXT, item_uid INTEGER)");
      st.execute("CREATE TABLE trade_escrow_items (id INTEGER PRIMARY KEY, state TEXT, item_uid INTEGER)");
      st.execute("CREATE TABLE p14_salvage_recovery (ticket INTEGER PRIMARY KEY, item_serial INTEGER, item_serial_hi INTEGER)");
      st.execute("CREATE TABLE track2_merchant_sale (id INTEGER PRIMARY KEY, was_full INTEGER, serial_lo INTEGER, serial_hi INTEGER)");
    }
  }

  private static void seedInventoryRow(
      Database db, long id, int tab, int slot, long itemRowId,
      String itemId, int count, long serialLo, long serialHi) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
      ps.setLong(1, id);
      ps.setLong(2, OWNER);
      ps.setInt(3, tab);
      ps.setInt(4, slot);
      ps.setString(5, tab + ":" + slot);
      ps.setLong(6, itemRowId);
      ps.setString(7, itemId);
      ps.setInt(8, count);
      ps.setInt(9, 0);
      ps.setString(10, "");
      ps.setLong(11, serialLo);
      ps.setLong(12, serialHi);
      ps.setString(13, "");
      ps.executeUpdate();
    }
  }

  private static void assertJournalPair(
      Connection conn, String asset, long uid, long delta, long playerBalanceAfter,
      String source, String sink, int opcode) throws SQLException {
    long debitCount = scalar(
        conn,
        "SELECT count(*) FROM economy_double_entry_journal WHERE asset_type=? AND item_uid=? "
            + "AND source_account=? AND sink_account=? AND delta_amount=? AND reason_opcode=? AND side=-1",
        asset, uid, source, sink, -delta, opcode);
    long creditCount = scalar(
        conn,
        "SELECT count(*) FROM economy_double_entry_journal WHERE asset_type=? AND item_uid=? "
            + "AND source_account=? AND sink_account=? AND delta_amount=? AND reason_opcode=? AND side=1",
        asset, uid, source, sink, delta, opcode);
    require(debitCount == 1 && creditCount == 1,
        "missing double-entry pair for asset=" + asset + " uid=" + uid);
    int playerSide = source.startsWith("character:") ? -1 : 1;
    long recordedAfter = scalar(
        conn,
        "SELECT balance_after FROM economy_double_entry_journal WHERE asset_type=? AND item_uid=? "
            + "AND reason_opcode=? AND side=?",
        asset, uid, opcode, playerSide);
    require(recordedAfter == playerBalanceAfter,
        "balance_after mismatch for " + asset + ": got " + recordedAfter + ", want " + playerBalanceAfter);
  }

  private static void execSql(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "expected scalar row for: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void expectBusinessRejection(ThrowingAction action, String expectedFragment)
      throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected BusinessRejectionException containing: " + expectedFragment);
    } catch (BusinessRejectionException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedFragment),
          "Unexpected BusinessRejectionException message: " + expected.getMessage());
    }
  }

  private static void expectIllegalArgument(ThrowingAction action, String expectedFragment) {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException containing: " + expectedFragment);
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedFragment),
          "Unexpected IllegalArgumentException message: " + expected.getMessage());
    } catch (Exception other) {
      throw new AssertionError("Unexpected exception type: " + other, other);
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static SoloBalance soloBalance() {
    return SoloBalance.from(new Properties());
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }
}
