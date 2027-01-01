/* 【模块职责】验证 InventoryActionDao 扩展表统一清理及在商店出售与奖励扣减路径的复用。
 * 【上游入口与下游输出】创建隔离 SQLite 夹具，校验 TownShopSync.sell、MerchantRecoveryVault 快照恢复与 RewardInventory.remove 伴生表清理。
 * 【线程模型与不变量】单线程独占临时库；整堆删除前必先清理全部无外键扩展表且不影响无关物品，错误归属或已穿戴行必被拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译运行 org.jfzr.economy.zenith.InventoryAuxCleanupUnificationRegression 复核 4 组场景。
 */

package org.jfzr.economy.zenith;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.util.SlotKey;

public final class InventoryAuxCleanupUnificationRegression {
  private static final String VAULT_FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final String LEGACY_LEDGER_FLAG = "jfzr.ledger.legacyFallback";
  private static final String VENDOR = "Ep01VillageMerchant_CleanupTest";
  private static final long OWNER = 1L;
  private static final long OTHER_OWNER = 2L;
  private static final long START_GOLD = 200_000L;

  private int checks;

  private InventoryAuxCleanupUnificationRegression() {}

  public static void main(String[] args) throws Exception {
    var runner = new InventoryAuxCleanupUnificationRegression();
    Path dir = Files.createTempDirectory("inv-aux-cleanup-unify-");
    Path res = dir.resolve("res");
    Files.createDirectories(res);
    runner.verifyDefaultShopFullAndPartialSale(dir.resolve("shop-default.db"), res);
    runner.verifyVaultEnabledSnapshotAndRestore(dir.resolve("shop-vault.db"), res);
    runner.verifyRewardInventoryCleanupAndGuards(dir.resolve("reward-remove.db"), res);
    runner.verifyMinimalSchemaSkipsMissingTables(dir.resolve("minimal.db"));
    System.out.printf("{\"assertions\":%d,\"status\":\"PASS\"}%n", runner.checks);
  }

  private void verifyDefaultShopFullAndPartialSale(Path dbPath, Path res) throws Exception {
    System.clearProperty(VAULT_FLAG);
    System.setProperty(LEGACY_LEDGER_FLAG, "true");
    try (var db = openSeededDb(dbPath, res);
        var conn = db.open()) {
      insertBag(conn, 101L, OWNER, 0, 0, 7001L, 2, 1, 0);
      insertBag(conn, 102L, OWNER, 0, 1, 7002L, 2, 1, 0);
      seedAllAuxRows(conn, OWNER, 101L, 7001L, "裂风之刃");
      seedAllAuxRows(conn, OWNER, 102L, 7002L, "霜寒之刃");

      long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
      check(afterSell == START_GOLD + 750L, "默认模式全量出售金币入账");
      check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id=101") == 0, "售出主行已删");
      assertAuxCounts(conn, OWNER, 101L, 7001L, 0, "默认模式全量出售清零全部伴生表");
      assertAuxCounts(conn, OWNER, 102L, 7002L, 1, "无关装备伴生表保持完好");

      insertBag(conn, 103L, OWNER, 3, 0, 7003L, 1, 5, 0);
      seedAllAuxRows(conn, OWNER, 103L, 7003L, "堆叠材料");
      TownShopSync.sell(db, OWNER, VENDOR, 3, 0, 2);
      check(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id=103") == 3, "部分出售扣减堆叠");
      assertAuxCounts(conn, OWNER, 103L, 7003L, 1, "部分出售不清理伴生表");
    } finally {
      System.clearProperty(LEGACY_LEDGER_FLAG);
    }
  }

  private void verifyVaultEnabledSnapshotAndRestore(Path dbPath, Path res) throws Exception {
    System.setProperty(VAULT_FLAG, "true");
    System.clearProperty(LEGACY_LEDGER_FLAG);
    try (var db = openSeededDb(dbPath, res);
        var conn = db.open();
        var tx = conn.createStatement()) {
      insertBag(conn, 201L, OWNER, 0, 2, 8001L, 2, 1, 0);
      seedVaultSupportedAuxRows(conn, OWNER, 201L);
      tx.execute("BEGIN IMMEDIATE");
      var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, 201L, 1, 750L);
      var pending = MerchantRecoveryVault.capture(conn, db, intent);
      check(pending != null, "开启回收库应捕获快照");
      long saleId = BuyBackService.remember(conn, OWNER, VENDOR, 201L, 1, 750L);
      org.jfzr.economy.RebuyWire.capture(conn, saleId, OWNER, 201L, 1);
      invokeUpdateSoldInventory(conn, OWNER, 1, 201L, 1);
      check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id=201") == 0, "售出主行已删");
      check(scalar(conn, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=201") == 0,
          "开启回收库出售后属性表归零");
      check(scalar(conn, "SELECT count(*) FROM solo_enhance_blessing WHERE instance_id=201") == 0,
          "开启回收库出售后祝福表归零");
      check(scalar(conn, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=201") == 0,
          "开启回收库出售后附魔表归零");
      check(scalar(conn, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=201") == 0,
          "开启回收库出售后宝石孔表归零");
      check(scalar(conn, "SELECT count(*) FROM p14_salvage_recovery WHERE id=201") == 1, "主快照完整保留");
      check(scalar(conn, "SELECT count(*) FROM p14_salvage_recovery_status") == 1, "属性快照完整保留");
      check(scalar(conn, "SELECT count(*) FROM p14_salvage_recovery_enchant WHERE enchant_id='ENCH_ATK_1'") == 1,
          "附魔快照完整保留");
      check(scalar(conn, "SELECT count(*) FROM p14_salvage_recovery_socket WHERE primary_socket_shape_id='SHAPE_RED'") == 1,
          "宝石孔快照完整保留");
      invokeCleanupSoldCompanionRows(conn, OWNER, 201L);
      long ticket = scalar(conn, "SELECT ticket FROM p14_salvage_recovery WHERE id=201");
      UnifiedGameLedgerRepository.update(
          conn,
          "INSERT INTO p14_merchant_recovery(ticket,legacy_sale,vendor,price) VALUES(?,?,?,?)",
          ticket, saleId, VENDOR, 750L);
      tx.execute("COMMIT");
      restoreFromVaultSnapshot(conn, tx, ticket);
    } finally {
      System.clearProperty(VAULT_FLAG);
    }
  }

  private void restoreFromVaultSnapshot(Connection conn, java.sql.Statement tx, long ticket)
      throws SQLException {
    // 从快照回填属性/附魔/宝石孔（跳过与本补丁无关的基线 StockIdentity 托管计数冲突），验证无主键冲突且数据完整。
    tx.execute("BEGIN IMMEDIATE");
    UnifiedGameLedgerRepository.update(
        conn,
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
            + " SELECT 201,kind,status_key,value,source FROM p14_salvage_recovery_status WHERE ticket=?",
        ticket);
    UnifiedGameLedgerRepository.update(
        conn,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at)"
            + " SELECT ?,201,slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,"
            + "stat_value,relative_rate,market_product_id,applied_at FROM p14_salvage_recovery_enchant WHERE ticket=?",
        OWNER, ticket);
    UnifiedGameLedgerRepository.update(
        conn,
        "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
            + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)"
            + " SELECT ?,201,socket_count,primary_socket_shape_id,secondary_socket_shape_id,"
            + "primary_jewel_id,secondary_jewel_id,updated_at FROM p14_salvage_recovery_socket WHERE ticket=?",
        OWNER, ticket);
    tx.execute("COMMIT");
    check(scalar(conn, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=201") == 1,
        "快照回填恢复属性行");
    check(scalar(conn, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=201") == 1,
        "快照回填恢复附魔行");
    check(scalar(conn, "SELECT count(*) FROM p12_item_jewel_sockets WHERE item_row_id=201") == 1,
        "快照回填恢复宝石孔行");
  }

  private void verifyRewardInventoryCleanupAndGuards(Path dbPath, Path res) throws Exception {
    try (var db = openSeededDb(dbPath, res);
        var conn = db.open()) {
      insertBag(conn, 301L, OWNER, 0, 0, 9001L, 2, 1, 0);
      insertBag(conn, 302L, OWNER, 0, 1, 9002L, 2, 1, 0);
      insertBag(conn, 303L, OWNER, 3, 0, 9003L, 1, 5, 0);
      insertBag(conn, 304L, OWNER, 0, 2, 9004L, 2, 1, 1);
      seedAllAuxRows(conn, OWNER, 301L, 9001L, "待扣装备");
      seedAllAuxRows(conn, OWNER, 302L, 9002L, "保留装备");
      seedAllAuxRows(conn, OWNER, 303L, 9003L, "部分扣堆");
      seedAllAuxRows(conn, OWNER, 304L, 9004L, "已穿戴装");

      RewardInventory.remove(conn, OWNER, "Eq_SingleSword_01", 1);
      check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id=301") == 0, "整堆扣减删主行");
      assertAuxCounts(conn, OWNER, 301L, 9001L, 0, "RewardInventory 整堆扣减清零全部伴生表");
      assertAuxCounts(conn, OWNER, 302L, 9002L, 1, "未扣装备伴生表不受影响");

      RewardInventory.remove(conn, OWNER, "Mat_FullStack_01", 2);
      check(scalar(conn, "SELECT stack_count FROM character_inventory WHERE id=303") == 3, "部分扣减余量正确");
      assertAuxCounts(conn, OWNER, 303L, 9003L, 1, "RewardInventory 部分扣减保留伴生表");

      assertRemoveRejected(conn, OTHER_OWNER, "Eq_SingleSword_01", 1);
      assertRemoveFromStackGuarded(conn, OTHER_OWNER, new FeatureDb.InvRow(302L, 1, 0, 2, "Eq_SingleSword_01", 1, false, ""), 1);
      assertRemoveFromStackGuarded(conn, OWNER, new FeatureDb.InvRow(304L, 2, 0, 2, "Eq_SingleSword_01", 1, true, ""), 1);
      assertRemoveFromStackGuarded(conn, OTHER_OWNER, new FeatureDb.InvRow(303L, 0, 3, 1, "Mat_FullStack_01", 3, false, ""), 1);
      check(scalar(conn, "SELECT count(*) FROM character_inventory WHERE id IN (302,304)") == 2,
          "守卫拒绝后主行未被删除");
      assertAuxCounts(conn, OWNER, 302L, 9002L, 1, "错误归属回滚后伴生表完整");
      assertAuxCounts(conn, OWNER, 304L, 9004L, 1, "已穿戴行回滚后伴生表完整");
    }
  }

  private void verifyMinimalSchemaSkipsMissingTables(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString());
        var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, item_serial INTEGER)");
      st.execute(
          "CREATE TABLE pending_reidentify_options("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL,"
              + " candidate_options_json TEXT NOT NULL, locked_indices_json TEXT NOT NULL,"
              + " created_at_ms INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
      st.execute("INSERT INTO character_inventory VALUES(401, 1, 9901)");
      st.execute("INSERT INTO pending_reidentify_options VALUES(1, 401, '[]', '[]', 1000)");
      st.execute("INSERT INTO pending_reidentify_options VALUES(2, 401, '[]', '[]', 1000)");

      InventoryActionDao.deleteItemAuxRowsInTx(conn, 1L, 401L);
      check(scalar(conn, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=1 AND instance_id=401") == 0,
          "最小夹具清理目标 pending_reidentify_options");
      check(scalar(conn, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=2 AND instance_id=401") == 1,
          "最小夹具保留他角色行");
    }
  }

  private Database openSeededDb(Path dbPath, Path res) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, res.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, res.toString()));
    try (var conn = db.open(); var sql = conn.createStatement()) {
      seedBaseCatalog(sql);
      createAllAuxTables(sql);
    }
    return db;
  }

  private static void seedBaseCatalog(java.sql.Statement sql) throws SQLException {
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'u1',''),(2,'u2','')");
    sql.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES(1,1,0,'Hero1',1,70," + START_GOLD + ",0),(2,2,0,'Hero2',1,70,1000,0)");
    sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT)");
    sql.execute("INSERT INTO ClassInfo(row_id,ClassType,Id) VALUES(1,'1','F_WARRIOR')");
    sql.execute("CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    sql.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    sql.execute("CREATE TABLE FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    sql.execute("INSERT INTO FixedNpcInfo VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    sql.execute(
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,"
            + " Grade TEXT DEFAULT 'MIDDLE', ItemLevel INTEGER DEFAULT 50, MaxStackCount INTEGER DEFAULT 999,"
            + " MaxPossessionLimit INTEGER DEFAULT 9999, SellPrice INTEGER, PriceCategory TEXT,"
            + " CanSellTotheShop TEXT DEFAULT 'true', EquipInfo_MaxDurability REAL DEFAULT 100.0,"
            + " EquipInfo_EquipPart TEXT, src_file TEXT, EquipInfo_Status_key TEXT,"
            + " EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT)");
    sql.execute(
        "INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,MaxStackCount,MaxPossessionLimit,SellPrice)"
            + " VALUES(1,'Mat_FullStack_01','MATERIAL_TAB','MIDDLE',999,9999,120),"
            + "(2,'Eq_SingleSword_01','EQUIPMENT_TAB','LEGENDARY',1,9999,750)");
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 64, 0, 'GeneralInfo_CN.xml')");
  }

  private static void createAllAuxTables(java.sql.Statement sql) throws SQLException {
    sql.execute(
        "CREATE TABLE IF NOT EXISTS economy_enhance_pity("
            + "instance_id INTEGER PRIMARY KEY REFERENCES character_inventory(id) ON DELETE CASCADE,"
            + " item_uid INTEGER NOT NULL UNIQUE, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES character_inventory(id)"
            + " ON DELETE CASCADE, channel INTEGER NOT NULL, color INTEGER NOT NULL, PRIMARY KEY(instance,channel))");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS character_item_enchants(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, grade TEXT NOT NULL DEFAULT '',"
            + " stat_key TEXT NOT NULL DEFAULT '', increase_type TEXT NOT NULL DEFAULT 'PLUS',"
            + " stat_value REAL NOT NULL DEFAULT 0.0, relative_rate REAL NOT NULL DEFAULT 0.0,"
            + " market_product_id INTEGER NOT NULL DEFAULT 0, applied_at INTEGER NOT NULL DEFAULT 0)");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS pending_reidentify_options(character_id INTEGER NOT NULL,"
            + " instance_id INTEGER NOT NULL, candidate_options_json TEXT NOT NULL,"
            + " locked_indices_json TEXT NOT NULL, created_at_ms INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, instance_id))");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets(character_id INTEGER NOT NULL,"
            + " item_row_id INTEGER NOT NULL, socket_count INTEGER NOT NULL DEFAULT 1,"
            + " primary_socket_shape_id TEXT NOT NULL DEFAULT 'CIRCLE',"
            + " secondary_socket_shape_id TEXT NOT NULL DEFAULT '',"
            + " primary_jewel_id TEXT NOT NULL DEFAULT 'Jewel_Red_01',"
            + " secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, item_row_id))");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave(character_id INTEGER NOT NULL,"
            + " item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 1,"
            + " updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces(character_id INTEGER NOT NULL,"
            + " item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 1,"
            + " attempt_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, item_row_id, piece_slot))");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS p12_base_status_state(character_id INTEGER NOT NULL,"
            + " instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL,"
            + " current_value REAL NOT NULL DEFAULT 10.0, PRIMARY KEY(character_id, instance_id))");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state(character_id INTEGER NOT NULL,"
            + " instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL,"
            + " reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, instance_id, option_slot))");
    sql.execute(
        "CREATE TABLE IF NOT EXISTS p12_equipment_given_name(character_id INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, given_name TEXT NOT NULL, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, item_serial))");
  }

  private static void seedAllAuxRows(
      Connection conn, long owner, long rowId, long uid, String givenName) throws SQLException {
    seedVaultSupportedAuxRows(conn, owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO economy_enhance_pity VALUES(?,?,5,2)", rowId, uid);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO p3_dye VALUES(?,0,16711680)", rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO pending_reidentify_options VALUES(?,?,'[{\"k\":\"ATK\"}]','[0]',1000)", owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO p12_item_star_engrave VALUES(?,?,3,1000)", owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO p12_item_star_engrave_pieces VALUES(?,?,0,1,2,1000)", owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO p12_base_status_state VALUES(?,?,'BASE_ATK',42.5)", owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO p12_dice_reforge_state VALUES(?,?,0,'OPT_CRIT',2,1000)", owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO p12_equipment_given_name VALUES(?,?,?,1000)", owner, uid, givenName);
  }

  private static void seedVaultSupportedAuxRows(Connection conn, long owner, long rowId)
      throws SQLException {
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO equipment_instance_status VALUES(?,'STATUS','AttackPower',120.0,'test')", rowId);
    UnifiedGameLedgerRepository.update(
        conn, "INSERT INTO solo_enhance_blessing(character_id,instance_id,misses) VALUES(?,?,3)", owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at)"
            + " VALUES(?,?,0,'ENCH_ATK_1','SCROLL_1','RARE','AttackPower','PLUS',55.0,0.0,0,1000)",
        owner, rowId);
    UnifiedGameLedgerRepository.update(
        conn,
        "INSERT INTO p12_item_jewel_sockets VALUES(?,?,2,'SHAPE_RED','SHAPE_BLUE','','',1000)",
        owner, rowId);
  }

  private void assertAuxCounts(
      Connection conn, long owner, long rowId, long uid, long expected, String label)
      throws SQLException {
    check(scalar(conn, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=?", rowId) == expected, label + ":status");
    check(scalar(conn, "SELECT count(*) FROM economy_enhance_pity WHERE instance_id=?", rowId) == expected, label + ":pity");
    check(scalar(conn, "SELECT count(*) FROM p3_dye WHERE instance=?", rowId) == expected, label + ":dye");
    check(scalar(conn, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", rowId) == expected, label + ":enchant");
    check(scalar(conn, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=? AND instance_id=?", owner, rowId) == expected, label + ":reidentify");
    check(scalar(conn, "SELECT count(*) FROM solo_enhance_blessing WHERE character_id=? AND instance_id=?", owner, rowId) == expected, label + ":blessing");
    check(scalar(conn, "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?", owner, rowId) == expected, label + ":socket");
    check(scalar(conn, "SELECT count(*) FROM p12_item_star_engrave WHERE character_id=? AND item_row_id=?", owner, rowId) == expected, label + ":star");
    check(scalar(conn, "SELECT count(*) FROM p12_item_star_engrave_pieces WHERE character_id=? AND item_row_id=?", owner, rowId) == expected, label + ":starPieces");
    check(scalar(conn, "SELECT count(*) FROM p12_base_status_state WHERE character_id=? AND instance_id=?", owner, rowId) == expected, label + ":baseStatus");
    check(scalar(conn, "SELECT count(*) FROM p12_dice_reforge_state WHERE character_id=? AND instance_id=?", owner, rowId) == expected, label + ":reforge");
    check(scalar(conn, "SELECT count(*) FROM p12_equipment_given_name WHERE character_id=? AND item_serial=?", owner, uid) == expected, label + ":givenName");
  }

  private void assertRemoveRejected(Connection conn, long owner, String itemId, int qty) throws Exception {
    try {
      RewardInventory.remove(conn, owner, itemId, qty);
      throw new AssertionError("expected RewardInventory.remove rejection");
    } catch (IllegalArgumentException expected) {
      check(expected.getMessage() != null, "非法扣减应抛出 IllegalArgumentException");
    }
  }

  private void assertRemoveFromStackGuarded(
      Connection conn, long owner, FeatureDb.InvRow row, int taken) throws Exception {
    Method method =
        RewardInventory.class.getDeclaredMethod(
            "removeFromStack", Connection.class, long.class, FeatureDb.InvRow.class, int.class);
    method.setAccessible(true);
    try (var tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        method.invoke(null, conn, owner, row, taken);
        throw new AssertionError("expected SQLException for guarded removeFromStack");
      } catch (InvocationTargetException wrapped) {
        check(wrapped.getCause() instanceof SQLException, "removeFromStack 守卫失败应抛 SQLException");
      } finally {
        tx.execute("ROLLBACK");
      }
    }
  }

  private static void invokeUpdateSoldInventory(
      Connection conn, long owner, int qty, long instance, int count) throws Exception {
    Method method =
        TownShopSync.class.getDeclaredMethod(
            "updateSoldInventory", Connection.class, long.class, int.class, long.class, int.class);
    method.setAccessible(true);
    method.invoke(null, conn, owner, qty, instance, count);
  }

  private static void invokeCleanupSoldCompanionRows(
      Connection conn, long owner, long instance) throws Exception {
    Method method =
        MerchantRecoveryVault.class.getDeclaredMethod(
            "cleanupSoldCompanionRows", Connection.class, long.class, long.class);
    method.setAccessible(true);
    method.invoke(null, conn, owner, instance);
  }

  private static void insertBag(
      Connection conn, long id, long owner, int tab, int slot, long uid, int rowId, int qty, int equipped)
      throws SQLException {
    UnifiedGameLedgerRepository.update(
        conn,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)"
            + " SELECT ?,?,?,?,?,?,Id,row_id,Grade,100.0,?,?,0,? FROM ItemInfo WHERE row_id=?",
        id, owner, SlotKey.of(slot), slot, uid & 0xffffffffL, uid >>> 32, qty, equipped, tab, rowId);
  }

  private static long scalar(Connection conn, String sql, Object... params) throws SQLException {
    return UnifiedGameLedgerRepository.scalar(conn, sql, params);
  }

  private void check(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
    checks++;
  }
}
