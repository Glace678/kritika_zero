// 【模块职责】回归验证 RepairAndOptionService.repairScope 满耐久短路跳过计价及无定价受损装备边界。
// 【上游入口与下游输出】直接驱动 RepairAndOptionService.repairAll / repair，核对金币扣减与装备耐久更新。
// 【线程模型与不变量】使用独立临时 SQLite 库与最小公式资源目录；不修改存量生产数据或原版配置表。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 repairScope 过滤或计价逻辑后必须重跑本套件确认 3/3 全绿。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;

public final class RepairScopeFullDurabilityRegression {
  private static final long OWNER_ID = 101L;
  private static final long DAMAGED_RARE_ID = 6101L;
  private static final long FULL_UNPRICED_ID = 6102L;
  private static final long DAMAGED_UNPRICED_ID = 6103L;

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("repair-scope-full-durability-");
    Path resDir = seedResources(tmpDir.resolve("res"));
    verifyDamagedNormalWithFullUnpricedGear(tmpDir.resolve("case1.db"), resDir);
    verifyAllFullDurabilityZeroFee(tmpDir.resolve("case2.db"), resDir);
    verifyDamagedUnpricedGearStillRejected(tmpDir.resolve("case3.db"), resDir);
    System.out.println("ALL REPAIR SCOPE FULL-DURABILITY REGRESSION CHECKS PASSED (3/3)!");
  }

  private static void verifyDamagedNormalWithFullUnpricedGear(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = openAndSeed(dbPath, false)) {
      var svc = new RepairAndOptionService(db, resDir);
      var result = svc.repairAll(OWNER_ID);
      req(result.fee() == 500, "expected repairAll fee=500, got " + result.fee());
      req(result.wallet() == 49500L, "expected wallet=49500, got " + result.wallet());
      req(result.repaired().size() == 1 && result.repaired().get(0).id() == DAMAGED_RARE_ID,
          "expected only damaged rare gear repaired, got " + result.repaired());
      req(queryDouble(db, "SELECT durability FROM character_inventory WHERE id=" + DAMAGED_RARE_ID)
              == 100.0,
          "damaged rare gear durability must be restored to 100.0");
      req(queryDouble(db, "SELECT durability FROM character_inventory WHERE id=" + FULL_UNPRICED_ID)
              == 100.0,
          "full-durability unpriced gear must remain untouched at 100.0");
    }
    System.out.println(
        "PASS [1/3]: repairAll skips full-durability unpriced special gear and charges 500 for damaged gear");
  }

  private static void verifyAllFullDurabilityZeroFee(Path dbPath, Path resDir) throws Exception {
    try (Database db = openAndSeed(dbPath, false)) {
      var svc = new RepairAndOptionService(db, resDir);
      var first = svc.repairAll(OWNER_ID);
      req(first.fee() == 500 && first.wallet() == 49500L, "precondition first repair must charge 500");

      var second = svc.repairAll(OWNER_ID);
      req(second.fee() == 0, "all full-durability repairAll must charge 0, got " + second.fee());
      req(second.repaired().isEmpty(), "all full-durability repairAll must repair 0 items");
      req(second.wallet() == 49500L, "all full-durability repairAll must keep wallet unchanged");
    }
    System.out.println(
        "PASS [2/3]: repairAll with all full-durability gear (including unpriced special gear) returns fee=0");
  }

  private static void verifyDamagedUnpricedGearStillRejected(Path dbPath, Path resDir)
      throws Exception {
    try (Database db = openAndSeed(dbPath, true)) {
      var svc = new RepairAndOptionService(db, resDir);
      assertInvalidEquipmentPrice(() -> svc.repairAll(OWNER_ID), "repairAll");
      assertInvalidEquipmentPrice(() -> svc.repair(OWNER_ID, DAMAGED_UNPRICED_ID), "repairOne");
      req(queryLong(db, "SELECT gold FROM game_character WHERE id=" + OWNER_ID) == 50000L,
          "rejected unpriced repair must not deduct gold");
      req(queryDouble(db, "SELECT durability FROM character_inventory WHERE id=" + DAMAGED_RARE_ID)
              == 50.0,
          "rejected repairAll must roll back damaged rare gear durability");
      req(queryDouble(
                  db, "SELECT durability FROM character_inventory WHERE id=" + DAMAGED_UNPRICED_ID)
              == 50.0,
          "rejected repair must keep damaged unpriced gear durability at 50.0");
    }
    System.out.println(
        "PASS [3/3]: damaged unpriced special gear still throws Invalid equipment price and rolls back");
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertInvalidEquipmentPrice(ThrowingAction action, String label)
      throws Exception {
    boolean rejected = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      rejected =
          expected.getMessage() != null
              && expected.getMessage().contains("Invalid equipment price");
    }
    req(rejected, label + " must throw IllegalArgumentException(Invalid equipment price)");
  }

  private static Database openAndSeed(Path dbPath, boolean includeDamagedUnpriced) throws Exception {
    var props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      ensureColumn(conn, st, "character_inventory", "expire_time", "TEXT DEFAULT NULL");
      ensureColumn(conn, st, "game_character", "dia", "INTEGER NOT NULL DEFAULT 0");
      ensureColumn(conn, st, "game_character", "delete_at", "TEXT DEFAULT NULL");
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'repair_test','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,10,0,'RepairHero',1,60,50000)");
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, EquipInfo_MaxDurability REAL, Grade TEXT)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(201,'Sword_Rare_60','EQUIPMENT_TAB','MAIN_WEAPON','60',100.0,'RARE'),"
              + "(202,'Relic_Unpriced_Special','EQUIPMENT_TAB','NECKLACE','60',100.0,'SPECIAL_UNPRICED')");
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,"
              + "tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES"
              + "(6101,101,0,96101,201,'Sword_Rare_60',0,0,1,0,0,'RARE',50.0,'',NULL),"
              + "(6102,101,1,96102,202,'Relic_Unpriced_Special',0,1,1,0,0,'SPECIAL_UNPRICED',100.0,'',NULL)");
      if (includeDamagedUnpriced) {
        st.execute(
            "INSERT INTO character_inventory(id,character_id,slot_key,item_serial,item_row_id,item_id,"
                + "tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice,expire_time) VALUES"
                + "(6103,101,2,96103,202,'Relic_Unpriced_Special',0,2,1,0,0,'SPECIAL_UNPRICED',50.0,'',NULL)");
      }
    }
    return db;
  }

  private static void ensureColumn(Connection conn, Statement st, String table, String col, String def)
      throws Exception {
    if (!TradeModels.columnExists(conn, table, col)) {
      st.execute("ALTER TABLE " + table + " ADD COLUMN " + col + " " + def);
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
        "<root><item><item value=\"/Database/IdentifyEmpty.xml\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyEmpty.xml"), "<root><item/></root>");
    Files.writeString(
        itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(
        luaDir.resolve("GetPrice.lua"),
        "function GetSellPrice(l,g,k)\n"
            + "  if g == 'RARE' then return 10000 end\n"
            + "  return -1\n"
            + "end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(
        luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return res;
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static double queryDouble(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getDouble(1) : -1.0;
    }
  }

  private static void req(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
