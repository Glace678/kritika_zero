// 【模块职责】回归验证市场发货原生 SQL 保存点、批写通道 autoCommit 不变量与背包扩展表缺失降级。
// 【上下游】经由 SqliteWriteBatchEngine 与 Phase9Endgame 驱动 Phase9MarketActivities.buy 并校验写连接与降级结果。
// 【线程模型与不变量】所有测试在独立临时 SQLite 库中运行；批写连接全程保持 autoCommit=true 且无保存点泄漏。
// 【修改后的验证入口】运行 python3 server-source/build.py 后编译并执行 org.jfzr.feature.Phase9MarketSavepointSchemaRegression。
package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.economy.MailService;
import org.jfzr.util.SlotKey;

public final class Phase9MarketSavepointSchemaRegression {
  private static final long BASE_EPOCH_SEC = 1_750_000_000L;
  private static final String RESTORE_AUTOCOMMIT_WARN =
      "Failed to restore SQLite writer autoCommit=true";
  private static int assertions;

  private Phase9MarketSavepointSchemaRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static Database openFullDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
    }
    Phase9Endgame.install(db);
    seedCatalogAndCharacter(db);
    return db;
  }

  private static void seedCatalogAndCharacter(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES (1,'buyer1','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES (1,1,0,'BuyerOne',1,70,2000)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
              + "tab_value INTEGER PRIMARY KEY, code TEXT, scope TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB','ROLE'),(1,'CONSUME_TAB','ROLE'),(2,'QUEST_TAB','ROLE'),"
              + "(3,'MATERIAL_TAB','ROLE'),(4,'AVATAR_TAB','ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 32, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INTEGER, "
              + "MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "MarketCategory TEXT, ItemLevel INTEGER, BindType TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,MaxPossessionLimit,Grade,"
              + "EquipInfo_MaxDurability,MarketCategory,ItemLevel,BindType) VALUES "
              + "(1001,'Material_Test_Ore','MATERIAL_TAB',999,0,'MIDDLE',0.0,'050200',10,'NONE'),"
              + "(1002,'Material_Filler','MATERIAL_TAB',1,0,'LOW',0.0,'050200',1,'NONE')");
    }
  }

  private static void insertOffer(Database db, long oid, long epoch, String item, long price)
      throws Exception {
    exec(
        db,
        "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES (?,?,?,?,?)",
        oid,
        epoch,
        item,
        price,
        10);
  }

  private static void fillMaterialBag(Database db, long charId) throws Exception {
    int cap;
    try (Connection conn = db.open()) {
      cap = InventoryCapacityDao.capacity(conn, charId, 3);
    }
    for (int slot = 0; slot < cap; slot++) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
              + "VALUES (?,?,?,?,0,'Material_Filler',1002,'LOW',0.0,1,0,3)",
          charId,
          SlotKey.of(slot),
          slot,
          60_000L + slot);
    }
  }

  private static void assertWriterAutoCommitTrue(SqliteWriteBatchEngine lane, String label)
      throws Exception {
    boolean autoCommit = lane.write(true, Connection::getAutoCommit);
    check(autoCommit, label + ": writer connection getAutoCommit() must stay true");
  }

  private static void testBatchEngineNormalAndFullBagKeepsAutoCommitTrue(Path dir)
      throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC), ZoneOffset.UTC);
    long epoch = BASE_EPOCH_SEC / 1800L;
    long normalOid = epoch * 100L + 1L;
    long fullBagOid = epoch * 100L + 2L;
    try (Database db = openFullDb(dir.resolve("batch-autocommit.db"));
        SqliteWriteBatchEngine lane = new SqliteWriteBatchEngine(db, 10, 1)) {
      insertOffer(db, normalOid, epoch, "Material_Test_Ore", 50L);
      insertOffer(db, fullBagOid, epoch, "Material_Test_Ore", 60L);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock, lane);

      Phase9MarketActivities.buy(buyer, normalOid, 1, UUID.randomUUID());
      assertWriterAutoCommitTrue(lane, "after normal inventory buy");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1950L, "normal buy gold");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 1L,
          "normal buy delivered to inventory");

      exec(db, "DELETE FROM character_inventory WHERE character_id=1");
      fillMaterialBag(db, 1L);
      Phase9MarketActivities.buy(buyer, fullBagOid, 1, UUID.randomUUID());
      assertWriterAutoCommitTrue(lane, "after full-bag mail fallback buy");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1890L, "full-bag buy gold");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM track2_mail "
                      + "WHERE owner=1 AND item='Material_Test_Ore' AND quantity=1")
              == 1L,
          "full-bag buy delivered by mail");
      check(lane.errors() == 0L, "batch engine recorded zero batch errors");
    }
  }

  private static void testNonFullExceptionRollsBackSavepointAndOuterTxn(Path dir) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC), ZoneOffset.UTC);
    long epoch = BASE_EPOCH_SEC / 1800L;
    long badOid = epoch * 100L + 10L;
    long goodOid = epoch * 100L + 11L;
    try (Database db = openFullDb(dir.resolve("nonfull-exception.db"));
        SqliteWriteBatchEngine lane = new SqliteWriteBatchEngine(db, 10, 1)) {
      insertOffer(db, badOid, epoch, "Material_Missing_In_ItemInfo", 75L);
      insertOffer(db, goodOid, epoch, "Material_Test_Ore", 50L);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock, lane);

      boolean failed = false;
      try {
        Phase9MarketActivities.buy(buyer, badOid, 1, UUID.randomUUID());
      } catch (Exception expected) {
        failed = true;
      }
      check(failed, "unknown ItemInfo item throws non-Full exception");
      assertWriterAutoCommitTrue(lane, "after non-Full reward inventory failure");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 2000L, "gold rolled back");
      check(scalar(db, "SELECT stock FROM p9_market WHERE oid=?", badOid) == 10L, "stock rolled back");
      check(scalar(db, "SELECT count(*) FROM p9_orders WHERE owner=1") == 0L, "order rolled back");

      Phase9MarketActivities.buy(buyer, goodOid, 1, UUID.randomUUID());
      assertWriterAutoCommitTrue(lane, "after follow-up valid buy on same batch writer");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1950L, "follow-up buy ok");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 1L,
          "follow-up buy delivered after prior savepoint rollback");

      verifyBridgeNonFullExceptionRollback(db, lane, buyer, epoch);
    }
  }

  private static void verifyBridgeNonFullExceptionRollback(
      Database db, SqliteWriteBatchEngine lane, Phase9Endgame buyer, long epoch) throws Exception {
    long bridgeErrOid = epoch * 100L + 12L;
    insertOffer(db, bridgeErrOid, epoch, "Material_Test_Ore", 50L);
    exec(db, "DROP TABLE character_inventory_expansion");
    exec(
        db,
        "CREATE TRIGGER trg_fail_bridge BEFORE UPDATE ON character_inventory "
            + "BEGIN SELECT RAISE(ABORT, 'simulated_bridge_write_error'); END");
    boolean bridgeFailed = false;
    try {
      Phase9MarketActivities.buy(buyer, bridgeErrOid, 1, UUID.randomUUID());
    } catch (Exception expected) {
      bridgeFailed = true;
    }
    check(bridgeFailed, "bridge non-INVENTORY_FULL failure throws");
    assertWriterAutoCommitTrue(lane, "after non-INVENTORY_FULL bridge failure");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1950L, "bridge err gold");
    check(
        scalar(db, "SELECT stock FROM p9_market WHERE oid=?", bridgeErrOid) == 10L,
        "bridge err stock rolled back");
    exec(db, "DROP TRIGGER trg_fail_bridge");
    Phase9MarketActivities.buy(buyer, bridgeErrOid, 1, UUID.randomUUID());
    assertWriterAutoCommitTrue(lane, "after follow-up bridge buy");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1900L, "bridge retry ok");
  }

  private static void testMissingExpansionTableDegradesWithoutCrash(
      Path dir, String droppedTable, String dbFile) throws Exception {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC), ZoneOffset.UTC);
    long epoch = BASE_EPOCH_SEC / 1800L;
    long bridgeOid = epoch * 100L + 20L;
    long mailOid = epoch * 100L + 21L;
    try (Database db = openFullDb(dir.resolve(dbFile));
        SqliteWriteBatchEngine lane = new SqliteWriteBatchEngine(db, 10, 1)) {
      exec(db, "DROP TABLE " + droppedTable);
      insertOffer(db, bridgeOid, epoch, "Material_Test_Ore", 40L);
      insertOffer(db, mailOid, epoch, "Material_Test_Ore", 45L);
      Phase9Endgame buyer = new Phase9Endgame(db, 1L, dir.toString(), clock, lane);

      // 缺少扩展表时降级到桥接背包发货
      Phase9MarketActivities.buy(buyer, bridgeOid, 1, UUID.randomUUID());
      assertWriterAutoCommitTrue(lane, "missing " + droppedTable + " bridge fallback");
      check(
          scalar(
                  db,
                  "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
                      + "WHERE character_id=1 AND item_id='Material_Test_Ore'")
              == 1L,
          "missing " + droppedTable + " degraded to bridge inventory");

      // 无 character_inventory 时继续降级到系统邮件
      exec(db, "DROP TABLE character_inventory");
      Phase9MarketActivities.buy(buyer, mailOid, 1, UUID.randomUUID());
      assertWriterAutoCommitTrue(lane, "missing " + droppedTable + " mail fallback");
      check(
          scalar(
                  db,
                  "SELECT count(*) FROM track2_mail "
                      + "WHERE owner=1 AND item='Material_Test_Ore' AND quantity=1")
              == 1L,
          "missing " + droppedTable + " and inventory degraded to mail");
    }
  }

  public static void main(String[] args) throws Exception {
    PrintStream origOut = System.out;
    PrintStream origErr = System.err;
    ByteArrayOutputStream logBuf = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(logBuf, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      Path dir = Files.createTempDirectory("p9-market-sp-schema-");
      testBatchEngineNormalAndFullBagKeepsAutoCommitTrue(dir);
      testNonFullExceptionRollsBackSavepointAndOuterTxn(dir);
      testMissingExpansionTableDegradesWithoutCrash(
          dir, "character_inventory_expansion", "missing-expansion.db");
      testMissingExpansionTableDegradesWithoutCrash(
          dir, "InventoryExtendLevelInfo", "missing-extend-info.db");
    } finally {
      System.setOut(origOut);
      System.setErr(origErr);
    }
    String logText = logBuf.toString(StandardCharsets.UTF_8);
    if (!logText.isEmpty()) {
      origOut.print(logText);
    }
    check(
        !logText.contains(RESTORE_AUTOCOMMIT_WARN),
        "logs must not contain '" + RESTORE_AUTOCOMMIT_WARN + "'");
    System.out.println(
        "PASS: Phase9MarketSavepointSchemaRegression assertions=" + assertions);
  }
}
