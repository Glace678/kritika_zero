// 【模块职责】定向验证托管快照 6 张扩展表的 hasSnapshot、rekey、discard 与 UID 冲突重分配全链路保真。
// 【上游入口与下游输出】在隔离临时 SQLite 库中调用 TradeTransactionService 与 EscrowMetadataSnapshot，核对 8 张快照表及源表行数。
// 【线程模型与不变量】覆盖取消退回、成交过户、目标 UID 冲突拦截、全表清理与缺扩展表兼容，不接触任何真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部断言通过。

package org.jfzr.economy;

import org.jfzr.testing.SqliteFixture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class TradeEscrowExtendedMetadataRekeyRegression {
  private static final String[] ALL_SNAPSHOT_TABLES = {
      "economy_escrow_enchants",
      "economy_escrow_pity",
      "economy_escrow_dye",
      "economy_escrow_instance_status",
      "economy_escrow_jewel_sockets",
      "economy_escrow_star_engrave",
      "economy_escrow_star_engrave_pieces",
      "economy_escrow_base_status",
      "economy_escrow_dice_reforge",
      "economy_escrow_given_name"
  };

  private static int checks;

  private TradeEscrowExtendedMetadataRekeyRegression() {}

  public static void main(String[] args) throws Exception {
    verifyTradeCancelUidCollisionRekey();
    verifyTradeSettleUidCollisionRekey();
    verifyTargetUidExtendedCollisionGuard();
    verifyDiscardClearsAllEightTables();
    verifyMinimalDbWithoutExtendedTables();
    System.out.println("PASS TradeEscrowExtendedMetadataRekeyRegression checks=" + checks);
  }

  private static void verifyTradeCancelUidCollisionRekey() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-escrow-rekey-cancel-");
    try (Database db = new Database(dir.resolve("cancel.db").toString(), SoloBalance.VANILLA)) {
      initTradeSchema(db);
      long origUid = 5001L;
      long origRow = seedFullItem(db, 1L, 0, origUid);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var sess = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, sess.tradeId(), 0, 0, 1, origUid);

      long colliderRow = insertPlainItem(db, 1L, 1, origUid);
      trade.cancelTrade(1L, sess.tradeId());

      long restoredRow = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=1 AND id<>" + colliderRow);
      long restoredUid = scalar(db,
          "SELECT ((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)) "
              + "FROM character_inventory WHERE id=" + restoredRow);
      check(restoredRow > 0L && restoredRow != origRow, "cancel: restored row assigned");
      check(restoredUid != origUid, "cancel: reallocated non-colliding UID=" + restoredUid);
      assertFullMetadataRestored(db, 1L, restoredRow, restoredUid, "cancel");
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=1 "
          + "AND item_serial=" + origUid) == 0L, "cancel: zero old-uid given_name row");
      assertZeroSnapshotsForUid(db, origUid, "cancel oldUid");
      assertZeroSnapshotsForUid(db, restoredUid, "cancel newUid");

      var reEscrow = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, reEscrow.tradeId(), 0, 1, 1, origUid);
      check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='"
          + reEscrow.tradeId() + "' AND item_uid=" + origUid) == 1L,
          "cancel: colliding UID re-escrow succeeded");
      System.out.println("OK cancel rekey: oldUid=" + origUid + " -> newUid=" + restoredUid
          + " restoredRow=" + restoredRow + " orphans=0 reEscrow=OK");
    }
  }

  private static void verifyTradeSettleUidCollisionRekey() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-escrow-rekey-settle-");
    try (Database db = new Database(dir.resolve("settle.db").toString(), SoloBalance.VANILLA)) {
      initTradeSchema(db);
      long origUid = 6001L;
      long origRow = seedFullItem(db, 1L, 0, origUid);
      SqliteFixture.executeSql(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,"
          + "updated_at) VALUES(2," + origUid + ",'BobExistingBlade',1700001099)");
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var sess = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, sess.tradeId(), 0, 0, 1, origUid);

      long colliderRow = insertPlainItem(db, 2L, 0, origUid);
      var confirmed = trade.firstConfirm(1L, sess.tradeId(), trade.getSession(sess.tradeId()).version());
      trade.secondConfirmAndSettle(2L, sess.tradeId(), confirmed.version());

      long settledRow = scalar(db,
          "SELECT id FROM character_inventory WHERE character_id=2 AND id<>" + colliderRow);
      long settledUid = scalar(db,
          "SELECT ((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)) "
              + "FROM character_inventory WHERE id=" + settledRow);
      check(settledRow > 0L && settledRow != origRow, "settle: transferred row assigned");
      check(settledUid != origUid, "settle: reallocated non-colliding UID=" + settledUid);
      assertFullMetadataRestored(db, 2L, settledRow, settledUid, "settle");
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=1 "
          + "AND item_serial=" + origUid) == 0L, "settle: seller orphan given_name zero");
      check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=2 "
          + "AND item_serial=" + origUid + " AND given_name='BobExistingBlade'") == 1L,
          "settle: partner colliding given_name untouched");
      assertZeroSnapshotsForUid(db, origUid, "settle oldUid");
      assertZeroSnapshotsForUid(db, settledUid, "settle newUid");

      var reEscrow = trade.beginOpenTrade(2L, 1L, "Alice");
      trade.putItem(2L, reEscrow.tradeId(), 0, 0, 1, origUid);
      check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='"
          + reEscrow.tradeId() + "' AND item_uid=" + origUid) == 1L,
          "settle: colliding UID re-escrow succeeded");
      System.out.println("OK settle rekey: oldUid=" + origUid + " -> newUid=" + settledUid
          + " settledRow=" + settledRow + " orphans=0 reEscrow=OK");
    }
  }

  private static void verifyTargetUidExtendedCollisionGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-escrow-rekey-guard-");
    try (Database db = new Database(dir.resolve("guard.db").toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open()) {
        EscrowMetadataSnapshot.ensureTables(conn);
        seedAllSnapshotRows(conn, 7001L);
        EconomyTransaction.change(conn,
            "INSERT INTO economy_escrow_dye(item_uid,channel,color) VALUES(?,?,?)",
            7002L, 1, 999999);

        check(EscrowMetadataSnapshot.hasSnapshot(conn, 7002L),
            "guard: hasSnapshot detects extended-only UID");
        boolean rejected = false;
        try {
          EscrowMetadataSnapshot.rekey(conn, 7001L, 7002L);
        } catch (IllegalStateException ex) {
          rejected = ex.getMessage() != null && ex.getMessage().contains("7002");
        }
        check(rejected, "guard: rekey rejected extended-only target collision");
        for (String table : ALL_SNAPSHOT_TABLES) {
          long oldCnt = EscrowMetadataSnapshot.count(
              conn, "SELECT count(*) FROM " + table + " WHERE item_uid=?", 7001L);
          check(oldCnt == 1L, "guard: oldUid untouched in " + table);
        }
        long newDye = EscrowMetadataSnapshot.count(
            conn, "SELECT count(*) FROM economy_escrow_dye WHERE item_uid=? AND color=999999", 7002L);
        check(newDye == 1L, "guard: newUid dye untouched");
      }
      System.out.println("OK target UID extended collision guard: oldUid=7001 newUid=7002 untouched");
    }
  }

  private static void verifyDiscardClearsAllEightTables() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-escrow-discard-");
    try (Database db = new Database(dir.resolve("discard.db").toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open()) {
        EscrowMetadataSnapshot.ensureTables(conn);
        seedAllSnapshotRows(conn, 8001L);
        check(EscrowMetadataSnapshot.hasSnapshot(conn, 8001L), "discard: snapshot present before");
        TradeModels.discardEscrowMetadata(conn, 8001L);
        check(!EscrowMetadataSnapshot.hasSnapshot(conn, 8001L), "discard: hasSnapshot false after");
      }
      assertZeroSnapshotsForUid(db, 8001L, "discard");
      System.out.println("OK discard: all 10 snapshot tables cleared for uid=8001");
    }
  }

  private static void verifyMinimalDbWithoutExtendedTables() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-escrow-minimal-");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.VANILLA)) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE economy_escrow_enchants (
              item_uid INTEGER NOT NULL,
              slot_index INTEGER NOT NULL,
              enchant_id TEXT NOT NULL,
              scroll_item_id TEXT NOT NULL,
              grade TEXT NOT NULL DEFAULT '',
              stat_key TEXT NOT NULL DEFAULT '',
              increase_type TEXT NOT NULL DEFAULT 'PLUS',
              stat_value REAL NOT NULL DEFAULT 0.0,
              relative_rate REAL NOT NULL DEFAULT 0.0,
              market_product_id INTEGER NOT NULL DEFAULT 0,
              applied_at INTEGER NOT NULL,
              PRIMARY KEY(item_uid, slot_index)
            ) STRICT
            """);
        st.execute("""
            CREATE TABLE economy_escrow_pity (
              item_uid INTEGER PRIMARY KEY,
              old_misses INTEGER,
              ledger_level INTEGER,
              ledger_misses INTEGER
            ) STRICT
            """);
        check(!EscrowMetadataSnapshot.hasSnapshot(conn, 9001L), "minimal: hasSnapshot false");
        EscrowMetadataSnapshot.rekey(conn, 9001L, 9002L);
        EscrowMetadataSnapshot.discard(conn, 9002L);
        EscrowExtendedMetadataSnapshot.rejectExistingSnapshots(conn, 9002L);
      }
      System.out.println("OK minimal DB without extended tables: no SQLException");
    }
  }

  private static void initTradeSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),"
          + "(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) "
          + "VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',"
          + "60,'RARE',1)");
      EnchantService.ensureSchema(conn);
      createExtendedSourceTables(st);
    }
  }

  private static void createExtendedSourceTables(Statement st) throws Exception {
    st.execute("CREATE TABLE p3_dye(instance INTEGER NOT NULL, channel INTEGER NOT NULL, "
        + "color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
    st.execute("CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, "
        + "kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, "
        + "source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key))");
    st.execute("CREATE TABLE p12_item_jewel_sockets(character_id INTEGER NOT NULL, "
        + "item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL, "
        + "primary_socket_shape_id TEXT NOT NULL, secondary_socket_shape_id TEXT NOT NULL, "
        + "primary_jewel_id TEXT NOT NULL, secondary_jewel_id TEXT NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,item_row_id))");
    st.execute("CREATE TABLE p12_item_star_engrave(character_id INTEGER NOT NULL, "
        + "item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,item_row_id))");
    st.execute("CREATE TABLE p12_item_star_engrave_pieces(character_id INTEGER NOT NULL, "
        + "item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, active INTEGER NOT NULL, "
        + "attempt_count INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(character_id,item_row_id,piece_slot))");
    st.execute("CREATE TABLE p12_base_status_state(character_id INTEGER NOT NULL, "
        + "instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL, "
        + "current_value REAL NOT NULL, increase_steps INTEGER NOT NULL, "
        + "override_count INTEGER NOT NULL, block_expiration_ms INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,instance_id))");
    st.execute("CREATE TABLE p12_dice_reforge_state(character_id INTEGER NOT NULL, "
        + "instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, "
        + "event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,instance_id,option_slot))");
    st.execute("CREATE TABLE p12_equipment_given_name(character_id INTEGER NOT NULL, "
        + "item_serial INTEGER NOT NULL, given_name TEXT NOT NULL, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id,item_serial))");
  }

  private static long seedFullItem(Database db, long ownerId, int slot, long uid) throws Exception {
    long rowId = insertPlainItem(db, ownerId, slot, uid);
    check(rowId != uid, "seedFullItem requires item_serial != rowId");
    SqliteFixture.executeSql(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,"
        + "applied_at) VALUES(" + ownerId + "," + rowId
        + ",0,'ENCH_ATK_7','SCROLL_ATK_7','RARE','ATK','PLUS',42.5,0.125,77,1700000123)");
    SqliteFixture.executeSql(db, "INSERT INTO p3_dye(instance,channel,color) VALUES(" + rowId + ",0,1122867),("
        + rowId + ",2,11189196)");
    SqliteFixture.executeSql(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
        + "VALUES(" + rowId + ",'BASE','ATK',125.5,'BASE_ROLL'),"
        + "(" + rowId + ",'STATUS','CRIT_RATE',8.25,'IDENTIFY')");
    SqliteFixture.executeSql(db, "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
        + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,"
        + "updated_at) VALUES(" + ownerId + "," + rowId
        + ",2,'SHAPE_CIRCLE','SHAPE_STAR','JEWEL_ATK_5','JEWEL_CRIT_4',1700001001)");
    SqliteFixture.executeSql(db, "INSERT INTO p12_item_star_engrave(character_id,item_row_id,star_level,updated_at) "
        + "VALUES(" + ownerId + "," + rowId + ",3,1700001002)");
    SqliteFixture.executeSql(db, "INSERT INTO p12_item_star_engrave_pieces(character_id,item_row_id,piece_slot,active,"
        + "attempt_count,updated_at) VALUES(" + ownerId + "," + rowId + ",0,1,5,1700001003),("
        + ownerId + "," + rowId + ",1,0,2,1700001004)");
    SqliteFixture.executeSql(db, "INSERT INTO p12_base_status_state(character_id,instance_id,base_status_id,"
        + "current_value,increase_steps,override_count,block_expiration_ms,updated_at) VALUES("
        + ownerId + "," + rowId + ",'BASE_ATK_TIER1',210.75,4,2,1700099999000,1700001005)");
    SqliteFixture.executeSql(db, "INSERT INTO p12_dice_reforge_state(character_id,instance_id,option_slot,"
        + "event_option_id,reforge_count,updated_at) VALUES("
        + ownerId + "," + rowId + ",0,'EVT_OPT_CRIT_DMG',3,1700001006),("
        + ownerId + "," + rowId + ",1,'EVT_OPT_ATK_SPEED',5,1700001007)");
    SqliteFixture.executeSql(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,"
        + "updated_at) VALUES(" + ownerId + "," + uid + ",'Starbreaker',1700001008)");
    return rowId;
  }

  private static long insertPlainItem(Database db, long ownerId, int slot, long uid)
      throws Exception {
    SqliteFixture.executeSql(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
        + "enhance_level,option_choice) VALUES(" + ownerId + "," + (500 + slot) + "," + slot + ","
        + uid + ",0,'Equip_Blade_01',10,'RARE',96.0,1,0,0,9,'CRIT+9')");
    return scalar(db, "SELECT id FROM character_inventory WHERE character_id=" + ownerId
        + " AND slot_index=" + slot + " AND item_serial=" + uid);
  }

  private static void seedAllSnapshotRows(Connection conn, long uid) throws Exception {
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_enchants(item_uid,slot_index,enchant_id,scroll_item_id,"
            + "applied_at) VALUES(?,?,?,?,?)", uid, 0, "E1", "S1", 1700000001L);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_pity(item_uid,old_misses,ledger_level,ledger_misses) "
            + "VALUES(?,?,?,?)", uid, 2, 7, 3);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_dye(item_uid,channel,color) VALUES(?,?,?)", uid, 0, 12345);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_instance_status(item_uid,kind,status_key,value,source) "
            + "VALUES(?,?,?,?,?)", uid, "BASE", "ATK", 99.5, "ROLL");
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_jewel_sockets(item_uid,socket_count,primary_socket_shape_id,"
            + "secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at) "
            + "VALUES(?,?,?,?,?,?,?)", uid, 1, "C", "", "J1", "", 1700000002L);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_star_engrave(item_uid,star_level,updated_at) VALUES(?,?,?)",
        uid, 2, 1700000003L);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_star_engrave_pieces(item_uid,piece_slot,active,attempt_count,"
            + "updated_at) VALUES(?,?,?,?,?)", uid, 0, 1, 4, 1700000004L);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_base_status(item_uid,base_status_id,current_value,"
            + "increase_steps,override_count,block_expiration_ms,updated_at) "
            + "VALUES(?,?,?,?,?,?,?)", uid, "BS1", 180.0, 2, 1, 1700099999000L, 1700000005L);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_dice_reforge(item_uid,option_slot,event_option_id,"
            + "reforge_count,updated_at) VALUES(?,?,?,?,?)",
        uid, 0, "EVT_OPT_1", 3, 1700000006L);
    EconomyTransaction.change(conn,
        "INSERT INTO economy_escrow_given_name(item_uid,given_name,updated_at) VALUES(?,?,?)",
        uid, "Starbreaker", 1700000007L);
  }

  private static void assertFullMetadataRestored(
      Database db, long ownerId, long rowId, long itemUid, String phase) throws Exception {
    check(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE character_id=" + ownerId
        + " AND inventory_id=" + rowId) == 1L, phase + ": enchant restored");
    check(scalar(db, "SELECT count(*) FROM p3_dye WHERE instance=" + rowId) == 2L,
        phase + ": p3_dye restored");
    check(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + rowId)
        == 2L, phase + ": equipment_instance_status restored");
    check(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=" + ownerId
        + " AND item_row_id=" + rowId) == 1L, phase + ": p12_item_jewel_sockets restored");
    check(scalar(db, "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=" + ownerId
        + " AND item_row_id=" + rowId) == 1L, phase + ": p12_item_star_engrave restored");
    check(scalar(db, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id="
        + ownerId + " AND item_row_id=" + rowId) == 2L,
        phase + ": p12_item_star_engrave_pieces restored");
    check(scalar(db, "SELECT count(*) FROM p12_base_status_state WHERE character_id=" + ownerId
        + " AND instance_id=" + rowId) == 1L, phase + ": p12_base_status_state restored");
    check(scalar(db, "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=" + ownerId
        + " AND instance_id=" + rowId) == 2L, phase + ": p12_dice_reforge_state restored");
    check(scalar(db, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=" + ownerId
        + " AND item_serial=" + itemUid + " AND given_name='Starbreaker' AND updated_at=1700001008")
        == 1L, phase + ": p12_equipment_given_name restored");
  }

  private static void assertZeroSnapshotsForUid(Database db, long uid, String phase)
      throws Exception {
    for (String table : ALL_SNAPSHOT_TABLES) {
      check(scalar(db, "SELECT count(*) FROM " + table + " WHERE item_uid=" + uid) == 0L,
          phase + ": zero rows in " + table);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("Assertion failed: " + label);
    }
    checks++;
  }
}
