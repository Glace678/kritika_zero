// 【职责】验证保存箱领取合并排除限时/选项/零数量堆叠、兼容无 expire_time 旧库及单行 DML 零命中回滚。
// 【上下游】隔离临时 SQLite 夹具 -> FeatureDb.claimToInventory / InventoryStorageStore / CashStorageStacks；不触碰真实存档或网络。
// 【不变量】永久保存箱道具绝不并入限时/过期/带选项/零数量槽位，满包回滚，单行 UPDATE 影响行数非 1 整笔回滚且保存箱保持 STORED。
// 【复核】运行本地编译并执行本回归与 InventoryCreditRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;

public final class CashStorageStacksMergeRegression {
  private static final int TAB_BAG = 1;
  private static final int CATEGORY_ACCOUNT = 1;

  private record SlotSnapshot(int slot, int count, String expireTime, String optionChoice) {}

  private CashStorageStacksMergeRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectories(Path.of(args[0]));
    verifyModernSchemaCases(root.resolve("modern.sqlite"));
    verifyLegacySchemaWithoutExpireTime(root.resolve("legacy.sqlite"));
    System.out.println(
        "PASS CashStorageStacksMergeRegression (timed/option/zero-count exclusion, full-bag, legacy DB, DML rollback, possession limit)");
  }

  private static void verifyModernSchemaCases(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true);
      var featureDb = new FeatureDb(db);
      verifyTimedStacksNotMerged(db, featureDb);
      verifyOptionAndZeroCountSkippedAndAscendingMerge(db, featureDb);
      verifyFullBagWithOnlyExpiredStackRejects(db, featureDb);
      verifyZeroRowUpdateRollsBackTransaction(db, featureDb);
      verifyPossessionLimitRejectsOverCapAndRollsBack(db, featureDb);
      verifyPossessionLimitAllowsExactCap(db, featureDb);
      verifyZeroAndNullPossessionLimitUnlimited(db, featureDb);
    }
  }

  private static void verifyTimedStacksNotMerged(Database db, FeatureDb featureDb) throws Exception {
    long characterId = 101L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(101,2)");
      sql.execute("""
          INSERT INTO character_inventory(
            id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time)
          VALUES
            (1001,101,0,0,5001,0,'Potion',1,'LOW',100,2,0,1,NULL,'2020-01-01 00:00:00'),
            (1002,101,1,1,5002,0,'Potion',1,'LOW',100,3,0,1,'','2099-12-31 23:59:59')
          """);
      sql.execute("""
          INSERT INTO character_cash_storage(
            id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
          VALUES(9001,101,1,'Potion','P1','STORED','',NULL,'PURCHASE',0,10)
          """);
    }

    var claim = featureDb.claimToInventory(characterId, 9001L, CATEGORY_ACCOUNT);
    require("OK".equals(claim.code()), "expected OK claim into new empty slot, got " + claim.code());
    require(claim.changes().size() == 1 && claim.changes().getFirst().item().slot() == 2,
        "claimed permanent stack must allocate slot 2");

    var rows = snapshotSlots(db, characterId, true);
    require(rows.size() == 3, "expected 3 inventory rows, got " + rows.size());
    require(rows.get(0).slot() == 0 && rows.get(0).count() == 2
        && "2020-01-01 00:00:00".equals(rows.get(0).expireTime()),
        "expired stack must remain untouched: " + rows.get(0));
    require(rows.get(1).slot() == 1 && rows.get(1).count() == 3
        && "2099-12-31 23:59:59".equals(rows.get(1).expireTime()),
        "unexpired timed stack must remain untouched: " + rows.get(1));
    require(rows.get(2).slot() == 2 && rows.get(2).count() == 10
        && (rows.get(2).expireTime() == null || rows.get(2).expireTime().isEmpty()),
        "claimed permanent stack must stay permanent in slot 2: " + rows.get(2));
    int total = rows.stream().mapToInt(SlotSnapshot::count).sum();
    require(total == 15, "total item quantity must be conserved (2+3+10=15), got " + total);
    require("CLAIMED".equals(storageStatus(db, 9001L)), "claimed order must be marked CLAIMED");
  }

  private static void verifyOptionAndZeroCountSkippedAndAscendingMerge(
      Database db, FeatureDb featureDb) throws Exception {
    long characterId = 102L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(102,2)");
      sql.execute("""
          INSERT INTO character_inventory(
            id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time)
          VALUES
            (2001,102,0,0,6001,0,'Potion',1,'LOW',100,4,0,1,'OPT_CRIT',NULL),
            (2002,102,1,1,6002,0,'Potion',1,'LOW',100,0,0,1,NULL,NULL),
            (2003,102,2,2,6003,0,'Potion',1,'LOW',100,7,0,1,'',NULL),
            (2004,102,3,3,6004,0,'Potion',1,'LOW',100,8,0,1,NULL,'')
          """);
      sql.execute("""
          INSERT INTO character_cash_storage(
            id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
          VALUES(9002,102,1,'Potion','P2','STORED','',NULL,'PURCHASE',0,9)
          """);
    }

    var claim = featureDb.claimToInventory(characterId, 9002L, CATEGORY_ACCOUNT);
    require("OK".equals(claim.code()), "expected OK ascending merge + overflow, got " + claim.code());

    var rows = snapshotSlots(db, characterId, true);
    require(rows.size() == 5, "expected 5 rows after overflow into slot 4, got " + rows.size());
    require(rows.get(0).slot() == 0 && rows.get(0).count() == 4
        && "OPT_CRIT".equals(rows.get(0).optionChoice()),
        "optioned stack must not be merged");
    require(rows.get(1).slot() == 1 && rows.get(1).count() == 0,
        "zero-count row must not be merged");
    require(rows.get(2).slot() == 2 && rows.get(2).count() == 10,
        "slot 2 permanent stack must fill to cap 10");
    require(rows.get(3).slot() == 3 && rows.get(3).count() == 10,
        "slot 3 permanent stack must fill to cap 10");
    require(rows.get(4).slot() == 4 && rows.get(4).count() == 4,
        "overflow remainder (9 - 3 - 2 = 4) must allocate slot 4");
  }

  private static void verifyFullBagWithOnlyExpiredStackRejects(
      Database db, FeatureDb featureDb) throws Exception {
    long characterId = 103L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(103,1)");
      sql.execute("""
          INSERT INTO character_inventory(
            id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time)
          VALUES
            (3001,103,0,0,7001,0,'Potion',1,'LOW',100,2,0,1,NULL,'2020-01-01 00:00:00'),
            (3002,103,1,1,7002,0,'Potion',1,'LOW',100,3,0,1,NULL,'2099-12-31 23:59:59')
          """);
      sql.execute("""
          INSERT INTO character_cash_storage(
            id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
          VALUES(9003,103,1,'Potion','P3','STORED','',NULL,'PURCHASE',0,5)
          """);
    }

    var claim = featureDb.claimToInventory(characterId, 9003L, CATEGORY_ACCOUNT);
    require("INVENTORY_FULL".equals(claim.code()),
        "full bag with only timed stacks must return INVENTORY_FULL, got " + claim.code());
    var rows = snapshotSlots(db, characterId, true);
    require(rows.size() == 2 && rows.get(0).count() == 2 && rows.get(1).count() == 3,
        "full bag rejection must leave timed stacks unchanged");
    require("STORED".equals(storageStatus(db, 9003L)),
        "full bag rejection must leave cash storage STORED");
  }

  private static void verifyZeroRowUpdateRollsBackTransaction(
      Database db, FeatureDb featureDb) throws Exception {
    long characterId = 104L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(104,2)");
      sql.execute("""
          INSERT INTO character_inventory(
            id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time)
          VALUES
            (4001,104,0,0,8001,0,'Potion',1,'LOW',100,8,0,1,NULL,NULL),
            (4002,104,1,1,8002,0,'Potion',1,'LOW',100,6,0,1,NULL,NULL)
          """);
      sql.execute("""
          INSERT INTO character_cash_storage(
            id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
          VALUES(9004,104,1,'Potion','P4','STORED','',NULL,'PURCHASE',0,5)
          """);
      sql.execute("""
          CREATE TRIGGER ignore_second_merge BEFORE UPDATE OF stack_count ON character_inventory
          WHEN OLD.id = 4002 BEGIN SELECT RAISE(IGNORE); END
          """);
    }

    try {
      try {
        featureDb.claimToInventory(characterId, 9004L, CATEGORY_ACCOUNT);
        throw new AssertionError("0-row merge UPDATE must throw and roll back");
      } catch (IllegalStateException expected) {
        require(expected.getCause() instanceof SQLException,
            "expected SQLException cause, got " + expected.getCause());
      }

      var rows = snapshotSlots(db, characterId, true);
      require(rows.size() == 2 && rows.get(0).count() == 8 && rows.get(1).count() == 6,
          "0-row UPDATE must roll back earlier slot merge too: " + rows);
      require("STORED".equals(storageStatus(db, 9004L)),
          "0-row UPDATE rollback must keep cash storage STORED");
    } finally {
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("DROP TRIGGER IF EXISTS ignore_second_merge");
      }
    }
  }

  private static void verifyPossessionLimitRejectsOverCapAndRollsBack(
      Database db, FeatureDb featureDb) throws Exception {
    long characterId = 105L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(105,2),(106,2)");
      sql.execute("""
          INSERT INTO character_inventory(
            id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time)
          VALUES
            (5101,105,0,0,8101,0,'LimitedPotion',2,'LOW',100,3,0,1,NULL,NULL),
            (5102,105,1,1,8102,0,'LimitedPotion',2,'LOW',100,1,1,1,NULL,'2099-12-31 23:59:59'),
            (5103,105,2,2,8103,0,'LimitedPotion',2,'LOW',100,5,0,1,NULL,'2020-01-01 00:00:00')
          """);
      sql.execute("""
          INSERT INTO character_cash_storage(
            id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
          VALUES
            (9005,105,2,'LimitedPotion','P_LIM_OVER','STORED','',NULL,'PURCHASE',0,3),
            (9007,106,2,'LimitedPotion','P_LIM_SINGLE','STORED','',NULL,'PURCHASE',0,6)
          """);
    }

    var overClaim = featureDb.claimToInventory(characterId, 9005L, CATEGORY_ACCOUNT);
    require("INVENTORY_FULL".equals(overClaim.code()),
        "over possession limit (4+3 > 5) must reject with INVENTORY_FULL, got " + overClaim.code());
    require(overClaim.changes().isEmpty(), "over-limit rejection must report no changes");
    var rows = snapshotSlots(db, characterId, true);
    require(rows.size() == 3 && rows.get(0).count() == 3 && rows.get(1).count() == 1
        && rows.get(2).count() == 5,
        "over-limit rejection must leave inventory unchanged: " + rows);
    require("STORED".equals(storageStatus(db, 9005L)),
        "over-limit rejection must keep cash storage STORED");

    var singleOver = featureDb.claimToInventory(106L, 9007L, CATEGORY_ACCOUNT);
    require("INVENTORY_FULL".equals(singleOver.code()),
        "single claim exceeding cap (0+6 > 5) must reject, got " + singleOver.code());
    require(snapshotSlots(db, 106L, true).isEmpty(),
        "single claim rejection must leave empty bag untouched");
    require("STORED".equals(storageStatus(db, 9007L)),
        "single claim rejection must keep cash storage STORED");
  }

  private static void verifyPossessionLimitAllowsExactCap(
      Database db, FeatureDb featureDb) throws Exception {
    long characterId = 105L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("""
          INSERT INTO character_cash_storage(
            id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
          VALUES(9006,105,2,'LimitedPotion','P_LIM_EXACT','STORED','',NULL,'PURCHASE',1,1)
          """);
    }

    var exactClaim = featureDb.claimToInventory(characterId, 9006L, CATEGORY_ACCOUNT);
    require("OK".equals(exactClaim.code()),
        "exact possession limit (4+1 == 5, excluding expired) must succeed, got " + exactClaim.code());
    var rows = snapshotSlots(db, characterId, true);
    require(rows.size() == 3 && rows.get(0).count() == 4 && rows.get(1).count() == 1
        && rows.get(2).count() == 5,
        "exact-cap claim must merge into slot 0 (3+1=4) without altering equipped/expired rows: " + rows);
    require("CLAIMED".equals(storageStatus(db, 9006L)),
        "exact-cap claim must mark cash storage CLAIMED");
  }

  private static void verifyZeroAndNullPossessionLimitUnlimited(
      Database db, FeatureDb featureDb) throws Exception {
    long characterId = 107L;
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(107,2)");
      sql.execute("""
          INSERT INTO character_inventory(
            id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,expire_time)
          VALUES
            (5201,107,0,0,8201,0,'Potion',1,'LOW',100,10,0,1,NULL,NULL),
            (5202,107,1,1,8202,0,'NullLimitPotion',3,'LOW',100,5,0,1,NULL,NULL)
          """);
      sql.execute("""
          INSERT INTO character_cash_storage(
            id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
          VALUES
            (9008,107,1,'Potion','P_UNLIM_ZERO','STORED','',NULL,'PURCHASE',0,15),
            (9009,107,3,'NullLimitPotion','P_UNLIM_NULL','STORED','',NULL,'PURCHASE',1,8)
          """);
    }

    var zeroLimitClaim = featureDb.claimToInventory(characterId, 9008L, CATEGORY_ACCOUNT);
    require("OK".equals(zeroLimitClaim.code()),
        "MaxPossessionLimit=0 must be unlimited, got " + zeroLimitClaim.code());
    require("CLAIMED".equals(storageStatus(db, 9008L)), "zero-limit order must be CLAIMED");

    var nullLimitClaim = featureDb.claimToInventory(characterId, 9009L, CATEGORY_ACCOUNT);
    require("OK".equals(nullLimitClaim.code()),
        "MaxPossessionLimit=NULL must be unlimited, got " + nullLimitClaim.code());
    require("CLAIMED".equals(storageStatus(db, 9009L)), "null-limit order must be CLAIMED");

    var rows = snapshotSlots(db, characterId, true);
    int totalCount = rows.stream().mapToInt(SlotSnapshot::count).sum();
    require(totalCount == 38, "unlimited claims must conserve total count (10+15+5+8=38), got " + totalCount);
  }

  private static void verifyLegacySchemaWithoutExpireTime(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db, false);
      var featureDb = new FeatureDb(db);
      long characterId = 201L;
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO game_character VALUES(201,2)");
        sql.execute("""
            INSERT INTO character_inventory(
              id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice)
            VALUES(5001,201,0,0,9001,0,'Potion',1,'LOW',100,4,0,1,NULL)
            """);
        sql.execute("""
            INSERT INTO character_cash_storage(
              id,character_id,item_row_id,item_id,product_id,status,purchased_at,claimed_at,tab,slot_index,stack_count)
            VALUES(9101,201,1,'Potion','P_LEG','STORED','',NULL,'PURCHASE',0,5)
            """);
      }

      var claim = featureDb.claimToInventory(characterId, 9101L, CATEGORY_ACCOUNT);
      require("OK".equals(claim.code()), "legacy DB without expire_time must claim OK, got " + claim.code());
      var rows = snapshotSlots(db, characterId, false);
      require(rows.size() == 1 && rows.get(0).slot() == 0 && rows.get(0).count() == 9,
          "legacy DB must merge into existing permanent stack: " + rows);
      require("CLAIMED".equals(storageStatus(db, 9101L)), "legacy DB claim must mark CLAIMED");
    }
  }

  private static void seedBaseSchema(Database db, boolean withExpireTime) throws SQLException {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      String limitColumn = withExpireTime ? ",MaxPossessionLimit INT" : "";
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INT,"
          + "InventoryTab TEXT,Grade TEXT,EquipInfo_MaxDurability TEXT" + limitColumn + ")");
      if (withExpireTime) {
        sql.execute("""
            INSERT INTO ItemInfo VALUES
              (1,'Potion',10,'BAG','LOW','100',0),
              (2,'LimitedPotion',10,'BAG','LOW','100',5),
              (3,'NullLimitPotion',10,'BAG','LOW','100',NULL)
            """);
      } else {
        sql.execute("INSERT INTO ItemInfo VALUES(1,'Potion',10,'BAG','LOW','100')");
      }
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT,tab_value INT,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('BAG',1,'ROLE')");
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT)");
      sql.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,2,0,'GeneralInfo_CN.xml'),(2,8,0,'GeneralInfo_CN.xml')");
      String expireColumn = withExpireTime ? ",expire_time TEXT" : "";
      sql.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY,character_id INT,slot_key INT,slot_index INT,"
          + "item_serial INT,item_serial_hi INT,item_id TEXT,item_row_id INT,grade TEXT,"
          + "durability REAL,stack_count INT,equipped INT,tab INT,option_choice TEXT"
          + expireColumn
          + ",UNIQUE(character_id,tab,slot_index))");
      sql.execute("""
          CREATE TABLE character_cash_storage(
            id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,product_id TEXT,
            status TEXT,purchased_at TEXT,claimed_at TEXT,tab TEXT,slot_index INT,stack_count INT)
          """);
    }
  }

  private static List<SlotSnapshot> snapshotSlots(
      Database db, long characterId, boolean withExpireTime) throws SQLException {
    String expireExpr = withExpireTime ? "expire_time" : "NULL";
    String sql = "SELECT slot_index,stack_count," + expireExpr + ",option_choice"
        + " FROM character_inventory WHERE character_id=? AND tab=? ORDER BY slot_index";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, TAB_BAG);
      var list = new ArrayList<SlotSnapshot>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          list.add(new SlotSnapshot(rows.getInt(1), rows.getInt(2), rows.getString(3), rows.getString(4)));
        }
      }
      return list;
    }
  }

  private static String storageStatus(Database db, long orderId) throws SQLException {
    try (var conn = db.open();
        var query = conn.prepareStatement("SELECT status FROM character_cash_storage WHERE id=?")) {
      query.setLong(1, orderId);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "missing storage order " + orderId);
        return rows.getString(1);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
