// 【模块职责】验证 L082 装备附属表 9 表统一级联清理胶囊在全表/缺表/回滚场景下的正确性，并固化 Probe 3B-1 批量出售孤儿复现与 Probe 3B-2 锻造已清零基线。
// 【上游入口与下游输出】独立 SQLite 临时库驱动 L082_EquipmentAuxCleanupGuard、P12StockSaveBridge 与 CraftingService，输出断言与探针结果。
// 【线程模型与不变量】每个用例隔离独立临时目录并在 finally 递归清理，零仓库文件污染、零存量文件修改。
// 【安全修改指南（供人类与轻量 AI 阅读）】次日接线后可继续运行本测试验证防线生效；执行 java -ea org.jfzr.redteam.race.JewelImprintCraftRaceTest_PR1245。

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.CraftingService;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.redteam.guards.L082_EquipmentAuxCleanupGuard;
import org.jfzr.redteam.guards.L082_EquipmentAuxCleanupGuard.CleanupReport;

public final class JewelImprintCraftRaceTest_PR1245 {
  private static int assertions;

  private JewelImprintCraftRaceTest_PR1245() {}

  public static void main(String[] args) throws Exception {
    verifyFullSchemaCleanupAndAuditCounts();
    verifyPartialAndEmptySchemaCleanup();
    verifyTransactionRollbackAtomicityAndInputValidation();
    probe3B1BatchSaleOrphanReproductionAndGuardRecovery();
    probe3B2CraftEquipmentOrphanReproductionAndGuardRecovery();
    System.out.println("{\"l082Assertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void verifyFullSchemaCleanupAndAuditCounts() throws Exception {
    Path tempDir = Files.createTempDirectory("l082-full-");
    try (Database db = new Database(tempDir.resolve("full.db").toString())) {
      createAllAuxTables(db);
      seedAuxRows(db, 101L, 5001L);
      seedExtraStatusAndEnchantAndPieces(db, 101L, 5001L);
      seedAuxRows(db, 101L, 5002L);
      seedAuxRows(db, 102L, 5003L);

      CleanupReport report;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        report = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        conn.commit();
      }

      check(report.equipmentInstanceStatusDeleted() == 2, "full: status deleted == 2");
      check(report.soloEnhanceBlessingDeleted() == 1, "full: blessing deleted == 1");
      check(report.characterItemEnchantsDeleted() == 2, "full: enchants deleted == 2");
      check(report.jewelSocketsDeleted() == 1, "full: sockets deleted == 1");
      check(report.starEngraveDeleted() == 1, "full: star engrave deleted == 1");
      check(report.starEngravePiecesDeleted() == 3, "full: star pieces deleted == 3");
      check(report.baseStatusStateDeleted() == 1, "full: base status deleted == 1");
      check(report.diceReforgeStateDeleted() == 2, "full: dice reforge deleted == 2");
      check(report.pendingReidentifyOptionsDeleted() == 1, "full: pending reidentify deleted == 1");
      check(report.totalDeleted() == 14, "full: totalDeleted == 14");
      Map<String, Integer> map = report.countsByTable();
      check(
          map.size() == 9
              && map.get(L082_EquipmentAuxCleanupGuard.TABLE_STAR_ENGRAVE_PIECES) == 3
              && map.get(L082_EquipmentAuxCleanupGuard.TABLE_BASE_STATUS_STATE) == 1
              && map.get(L082_EquipmentAuxCleanupGuard.TABLE_DICE_REFORGE_STATE) == 2
              && map.get(L082_EquipmentAuxCleanupGuard.TABLE_PENDING_REIDENTIFY_OPTIONS) == 1,
          "full: 9-table audit map");

      assertAuxCounts(db, 101L, 5001L, 0, 0, 0, 0, 0, 0, 0, 0, 0, "full: target cleaned to zero");
      assertAuxCounts(
          db, 101L, 5002L, 1, 1, 1, 1, 1, 1, 1, 1, 1, "full: same-char bystander intact");
      assertAuxCounts(
          db, 102L, 5003L, 1, 1, 1, 1, 1, 1, 1, 1, 1, "full: other-char bystander intact");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyPartialAndEmptySchemaCleanup() throws Exception {
    Path tempDir = Files.createTempDirectory("l082-partial-");
    try (Database partialDb = new Database(tempDir.resolve("partial.db").toString());
        Database emptyDb = new Database(tempDir.resolve("empty.db").toString())) {
      exec(
          partialDb,
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key))");
      exec(
          partialDb,
          "CREATE TABLE p12_item_star_engrave("
              + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY(character_id,item_row_id))");
      exec(
          partialDb,
          "INSERT INTO equipment_instance_status VALUES(5001,'STATUS','AttackPower',120.0,'BASE')");
      exec(partialDb, "INSERT INTO p12_item_star_engrave VALUES(101,5001,2,1000)");

      CleanupReport partialReport;
      try (Connection conn = partialDb.open()) {
        conn.setAutoCommit(false);
        partialReport = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        conn.commit();
      }
      check(partialReport.equipmentInstanceStatusDeleted() == 1, "partial: status == 1");
      check(partialReport.soloEnhanceBlessingDeleted() == 0, "partial: missing blessing == 0");
      check(partialReport.characterItemEnchantsDeleted() == 0, "partial: missing enchants == 0");
      check(partialReport.jewelSocketsDeleted() == 0, "partial: missing sockets == 0");
      check(partialReport.starEngraveDeleted() == 1, "partial: star == 1");
      check(partialReport.starEngravePiecesDeleted() == 0, "partial: missing pieces == 0");
      check(partialReport.baseStatusStateDeleted() == 0, "partial: missing base status == 0");
      check(partialReport.diceReforgeStateDeleted() == 0, "partial: missing dice reforge == 0");
      check(
          partialReport.pendingReidentifyOptionsDeleted() == 0,
          "partial: missing pending reidentify == 0");
      check(partialReport.totalDeleted() == 2, "partial: totalDeleted == 2");
      check(partialReport.countsByTable().size() == 9, "partial: 9-table map keys");
      check(countIfExists(partialDb, "equipment_instance_status", "instance_id=5001") == 0, "p1");
      check(
          countIfExists(partialDb, "p12_item_star_engrave", "character_id=101 AND item_row_id=5001")
              == 0,
          "p2");

      try (Connection conn = emptyDb.open()) {
        conn.setAutoCommit(false);
        CleanupReport emptyReport =
            L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        conn.commit();
        check(emptyReport.totalDeleted() == 0, "empty schema: zero exceptions and total == 0");
      }
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyTransactionRollbackAtomicityAndInputValidation() throws Exception {
    Path tempDir = Files.createTempDirectory("l082-tx-");
    try (Database db = new Database(tempDir.resolve("tx.db").toString())) {
      createAllAuxTables(db);
      seedAuxRows(db, 101L, 5001L);

      try (Connection conn = db.open()) {
        expectIllegalArg(
            () -> L082_EquipmentAuxCleanupGuard.cleanupAllInTx(null, 101L, 5001L),
            "null connection rejected");
        expectIllegalArg(
            () -> L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 0L, 5001L),
            "non-positive characterId rejected");
        expectIllegalArg(
            () -> L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, -1L),
            "non-positive inventoryRowId rejected");

        conn.setAutoCommit(false);
        CleanupReport report = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        check(report.totalDeleted() == 9, "tx pre-rollback deleted 9 rows");
        conn.rollback();
      }
      assertAuxCounts(
          db, 101L, 5001L, 1, 1, 1, 1, 1, 1, 1, 1, 1, "tx rollback preserves all 9 aux tables");

      exec(
          db,
          "CREATE TRIGGER fail_pending_delete BEFORE DELETE ON pending_reidentify_options "
              + "BEGIN SELECT RAISE(ABORT, 'simulated aux delete failure'); END");
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        boolean propagated = false;
        try {
          L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 101L, 5001L);
        } catch (SQLException expected) {
          propagated = true;
          conn.rollback();
        }
        check(propagated, "tx sql exception propagates without swallowing");
      }
      assertAuxCounts(
          db,
          101L,
          5001L,
          1,
          1,
          1,
          1,
          1,
          1,
          1,
          1,
          1,
          "tx sql failure rollback preserves all 9 aux tables");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void probe3B1BatchSaleOrphanReproductionAndGuardRecovery() throws Exception {
    Path tempDir = Files.createTempDirectory("l082-probe3b1-");
    try (Database db = new Database(tempDir.resolve("probe3b1.db").toString())) {
      prepareBatchSaleFixture(db, 1, 7001L);
      seedAuxRows(db, 1L, 7001L);

      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      var saleResult =
          P12StockSaveBridge.sellInventoryItemsAtomic(
              stateDao, 1, List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1)));
      check(saleResult.applied(), "Probe 3B-1: batch sale must commit");
      check(
          countIfExists(db, "character_inventory", "id=7001") == 0,
          "Probe 3B-1: equipment row deleted from character_inventory");

      int sock = countIfExists(db, "p12_item_jewel_sockets", "character_id=1 AND item_row_id=7001");
      int star = countIfExists(db, "p12_item_star_engrave", "character_id=1 AND item_row_id=7001");
      int pcs =
          countIfExists(db, "p12_item_star_engrave_pieces", "character_id=1 AND item_row_id=7001");
      int enchants = countIfExists(db, "character_item_enchants", "inventory_id=7001");
      int baseStatus =
          countIfExists(db, "p12_base_status_state", "character_id=1 AND instance_id=7001");
      int diceReforge =
          countIfExists(db, "p12_dice_reforge_state", "character_id=1 AND instance_id=7001");
      int pendingReidentify =
          countIfExists(db, "pending_reidentify_options", "character_id=1 AND instance_id=7001");
      System.out.println(
          "[Probe 3B-1] post-sale residuals: sock="
              + sock
              + ", star="
              + star
              + ", pcs="
              + pcs
              + ", enchants="
              + enchants
              + ", baseStatus="
              + baseStatus
              + ", diceReforge="
              + diceReforge
              + ", pendingReidentify="
              + pendingReidentify);
      check(
          sock == 1
              && star == 1
              && pcs == 1
              && enchants == 1
              && baseStatus == 1
              && diceReforge == 1
              && pendingReidentify == 1,
          "Probe 3B-1: unpatched batch sale leaves all 7 extended aux table orphans");

      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        CleanupReport cleaned = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 1L, 7001L);
        conn.commit();
        check(cleaned.totalDeleted() == 7, "Probe 3B-1: guard sweeps all 7 orphaned rows");
      }
      assertAuxCounts(
          db, 1L, 7001L, 0, 0, 0, 0, 0, 0, 0, 0, 0, "Probe 3B-1: guard achieves zero orphans");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void probe3B2CraftEquipmentOrphanReproductionAndGuardRecovery() throws Exception {
    Path tempDir = Files.createTempDirectory("l082-probe3b2-");
    Path resDir = writeCraftFixtureResources(tempDir);
    try (Database db = new Database(tempDir.resolve("probe3b2.db").toString())) {
      prepareCraftFixture(db, 1L, 8001L);
      seedAuxRows(db, 1L, 8001L);

      CraftingService crafting = new CraftingService(db, resDir);
      crafting.craft(1L, "NPC_Smith", 2, 1, 0.0);
      check(
          countIfExists(db, "character_inventory", "id=8001") == 0,
          "Probe 3B-2: crafted equipment material row deleted");

      int sock = countIfExists(db, "p12_item_jewel_sockets", "character_id=1 AND item_row_id=8001");
      int star = countIfExists(db, "p12_item_star_engrave", "character_id=1 AND item_row_id=8001");
      int pcs =
          countIfExists(db, "p12_item_star_engrave_pieces", "character_id=1 AND item_row_id=8001");
      int enchants = countIfExists(db, "character_item_enchants", "inventory_id=8001");
      int baseStatus =
          countIfExists(db, "p12_base_status_state", "character_id=1 AND instance_id=8001");
      int diceReforge =
          countIfExists(db, "p12_dice_reforge_state", "character_id=1 AND instance_id=8001");
      int pendingReidentify =
          countIfExists(db, "pending_reidentify_options", "character_id=1 AND instance_id=8001");
      System.out.println(
          "[Probe 3B-2] post-craft residuals: sock="
              + sock
              + ", star="
              + star
              + ", pcs="
              + pcs
              + ", enchants="
              + enchants
              + ", baseStatus="
              + baseStatus
              + ", diceReforge="
              + diceReforge
              + ", pendingReidentify="
              + pendingReidentify);
      check(
          sock == 0
              && star == 0
              && pcs == 0
              && enchants == 0
              && baseStatus == 0
              && diceReforge == 0
              && pendingReidentify == 0,
          "Probe 3B-2: post-PR1672 craft cleans all 9 aux tables to zero");

      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        CleanupReport cleaned = L082_EquipmentAuxCleanupGuard.cleanupAllInTx(conn, 1L, 8001L);
        conn.commit();
        check(cleaned.totalDeleted() == 0, "Probe 3B-2: guard is idempotent when already clean");
      }
      assertAuxCounts(
          db, 1L, 8001L, 0, 0, 0, 0, 0, 0, 0, 0, 0, "Probe 3B-2: all 9 aux tables remain zero");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void prepareBatchSaleFixture(Database db, int charId, long equipRowId)
      throws SQLException {
    db.applySchema();
    createAllAuxTables(db);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER, slot_index INTEGER NOT NULL, item_serial INTEGER, "
            + "item_serial_hi INTEGER, item_id TEXT NOT NULL, item_row_id INTEGER, "
            + "grade TEXT, durability REAL, stack_count INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, "
            + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, Grade TEXT, "
            + "ItemLevel INTEGER DEFAULT 1, MaxStackCount INTEGER, SellPrice INTEGER, "
            + "CanSellTotheShop TEXT)");
    exec(db, "INSERT OR REPLACE INTO account(id, login) VALUES(1, 'l082-probe')");
    exec(
        db,
        "INSERT OR REPLACE INTO game_character("
            + "id, account_id, slot_index, name, class_id, level, gold, dia) "
            + "VALUES("
            + charId
            + ", 1, 0, 'L082Probe', 1, 60, 10000, 0)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id, Id, InventoryTab, Grade, MaxStackCount, SellPrice, CanSellTotheShop) "
            + "VALUES(1, 'Sword_L082_Sell', 'EQUIPMENT_TAB', 'RARE', 1, 250, 'true')");
    exec(
        db,
        "INSERT INTO character_inventory("
            + "id, character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped, tab) "
            + "VALUES("
            + equipRowId
            + ", "
            + charId
            + ", 0, 0, 9901, 0, 'Sword_L082_Sell', 1, 'RARE', 100.0, 1, 0, 0)");
  }

  private static Path writeCraftFixtureResources(Path tempDir) throws IOException {
    Path res = tempDir.resolve("craft-res");
    Path dbDir = res.resolve("Common/Database");
    Files.createDirectories(dbDir);
    Files.writeString(
        dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><MaxCraftAndBuyCount value=\"10\"/></item></root>");
    Files.writeString(
        dbDir.resolve("ShopInfoList.xml"),
        "<root><list><item value=\"/Database/ShopL082.xml\"/></list></root>");
    Files.writeString(
        dbDir.resolve("ShopL082.xml"),
        "<root><list><item><Id type=\"wstring\" value=\"SHOP_L082\"/><CraftItems type=\"array\">"
            + "<item><key type=\"int\" value=\"2\"/><value type=\"Apple::Sdb::ShopInfo::CraftItem\">"
            + "<OutputItemId value=\"Event_Bind_EnhanceStone\"/><OutputItemStackCount value=\"1\"/>"
            + "<RequiredGold value=\"100\"/><RequiredLevelRange value=\"(0, 100)\"/>"
            + "<RequiredTierAttackPowerRange value=\"(0, 1000)\"/>"
            + "<RequiredItems type=\"associative_array\"><item>"
            + "<key value=\"Sword_CraftIn\"/><value value=\"1\"/></item></RequiredItems>"
            + "</value></item></CraftItems></item></list></root>");
    return res;
  }

  private static void prepareCraftFixture(Database db, long charId, long equipRowId)
      throws SQLException {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT)");
    exec(db, "CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
    exec(db, "CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
            + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
    exec(
        db,
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
            + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
            + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
            + "tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, expire_time TEXT)");
    createAllAuxTables(db);
    exec(db, "INSERT INTO game_character VALUES(" + charId + ", 40, 50000)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(
        db,
        "INSERT INTO inventory_tab_map VALUES"
            + "('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    exec(db, "INSERT INTO FixedNpcInfo VALUES('NPC_Smith','ShopInfo',1)");
    exec(db, "INSERT INTO ShopInfo VALUES(1,'SHOP_L082',1)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES"
            + "(1,'Sword_CraftIn','EQUIPMENT_TAB',1,0,'RARE',100.0),"
            + "(3,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0)");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,expire_time) "
            + "VALUES("
            + equipRowId
            + ","
            + charId
            + ",0,0,9102,0,'Sword_CraftIn',1,'RARE',100.0,1,0,0,NULL)");
  }

  private static void createAllAuxTables(Database db) throws SQLException {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id,kind,status_key))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
            + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_item_enchants("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, enchant_id TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "socket_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,item_row_id))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,item_row_id))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces("
            + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
            + "piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0, "
            + "attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,item_row_id,piece_slot))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_base_status_state("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0, "
            + "value REAL GENERATED ALWAYS AS (current_value) VIRTUAL, "
            + "increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0, "
            + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,instance_id))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, "
            + "reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
            + "PRIMARY KEY(character_id,instance_id,option_slot))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS pending_reidentify_options("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "candidate_options_json TEXT NOT NULL, baseline_options_json TEXT NOT NULL DEFAULT '', "
            + "locked_indices_json TEXT NOT NULL, protector_item_id TEXT NOT NULL DEFAULT '', "
            + "evaluation_item_id TEXT NOT NULL DEFAULT '', catalyst_item_id TEXT NOT NULL DEFAULT '', "
            + "created_at_ms INTEGER NOT NULL, PRIMARY KEY(character_id,instance_id))");
  }

  private static void seedAuxRows(Database db, long charId, long rowId) throws SQLException {
    exec(
        db,
        "INSERT INTO equipment_instance_status VALUES("
            + rowId
            + ",'STATUS','AttackPower',150.0,'BASE')");
    exec(db, "INSERT INTO solo_enhance_blessing VALUES(" + rowId + "," + charId + ",3)");
    exec(
        db,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id) "
            + "VALUES("
            + charId
            + ","
            + rowId
            + ",0,'Enchant_Attack_Rare')");
    exec(db, "INSERT INTO p12_item_jewel_sockets VALUES(" + charId + "," + rowId + ",2,1000)");
    exec(db, "INSERT INTO p12_item_star_engrave VALUES(" + charId + "," + rowId + ",3,1000)");
    exec(
        db,
        "INSERT INTO p12_item_star_engrave_pieces VALUES("
            + charId
            + ","
            + rowId
            + ",0,1,2,1000)");
    exec(
        db,
        "INSERT INTO p12_base_status_state("
            + "character_id,instance_id,base_status_id,current_value,increase_steps,"
            + "override_count,block_expiration_ms,updated_at) VALUES("
            + charId
            + ","
            + rowId
            + ",'BASE_ATK',120.5,2,1,0,1000)");
    exec(
        db,
        "INSERT INTO p12_dice_reforge_state VALUES("
            + charId
            + ","
            + rowId
            + ",0,'OPT_CRIT_DMG',2,1000)");
    exec(
        db,
        "INSERT INTO pending_reidentify_options VALUES("
            + charId
            + ","
            + rowId
            + ",'[{\"key\":\"Crit\",\"val\":12}]','[]','[0]','','','',1000)");
  }

  private static void seedExtraStatusAndEnchantAndPieces(Database db, long charId, long rowId)
      throws SQLException {
    exec(
        db,
        "INSERT INTO equipment_instance_status VALUES("
            + rowId
            + ",'ENHANCE','Critical',25.0,'ENHANCE')");
    exec(
        db,
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id) "
            + "VALUES("
            + charId
            + ","
            + rowId
            + ",1,'Enchant_Crit_Rare')");
    exec(
        db,
        "INSERT INTO p12_item_star_engrave_pieces VALUES("
            + charId
            + ","
            + rowId
            + ",1,1,1,1000),"
            + "("
            + charId
            + ","
            + rowId
            + ",2,0,4,1000)");
    exec(
        db,
        "INSERT INTO p12_dice_reforge_state VALUES("
            + charId
            + ","
            + rowId
            + ",1,'OPT_ATK_SPEED',1,1000)");
  }

  private static void assertAuxCounts(
      Database db,
      long charId,
      long rowId,
      int status,
      int blessing,
      int enchants,
      int sockets,
      int star,
      int pieces,
      int baseStatus,
      int diceReforge,
      int pendingReidentify,
      String label)
      throws SQLException {
    check(
        countIfExists(db, "equipment_instance_status", "instance_id=" + rowId) == status,
        label + " (status)");
    check(
        countIfExists(
                db, "solo_enhance_blessing", "instance_id=" + rowId + " AND character_id=" + charId)
            == blessing,
        label + " (blessing)");
    check(
        countIfExists(db, "character_item_enchants", "inventory_id=" + rowId) == enchants,
        label + " (enchants)");
    check(
        countIfExists(
                db, "p12_item_jewel_sockets", "character_id=" + charId + " AND item_row_id=" + rowId)
            == sockets,
        label + " (sockets)");
    check(
        countIfExists(
                db, "p12_item_star_engrave", "character_id=" + charId + " AND item_row_id=" + rowId)
            == star,
        label + " (star)");
    check(
        countIfExists(
                db,
                "p12_item_star_engrave_pieces",
                "character_id=" + charId + " AND item_row_id=" + rowId)
            == pieces,
        label + " (pieces)");
    check(
        countIfExists(
                db, "p12_base_status_state", "character_id=" + charId + " AND instance_id=" + rowId)
            == baseStatus,
        label + " (baseStatus)");
    check(
        countIfExists(
                db,
                "p12_dice_reforge_state",
                "character_id=" + charId + " AND instance_id=" + rowId)
            == diceReforge,
        label + " (diceReforge)");
    check(
        countIfExists(
                db,
                "pending_reidentify_options",
                "character_id=" + charId + " AND instance_id=" + rowId)
            == pendingReidentify,
        label + " (pendingReidentify)");
  }

  private static int countIfExists(Database db, String table, String where) throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, table)) {
        return 0;
      }
      try (PreparedStatement ps =
              conn.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + where);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(true, label);
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L082 regression failed: " + label);
    }
  }

  private static void deleteRecursive(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
