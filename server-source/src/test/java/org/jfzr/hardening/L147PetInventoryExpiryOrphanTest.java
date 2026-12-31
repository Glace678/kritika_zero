/* 【模块职责】验证 L147 宠物/随从背包存活与时效硬校验，覆盖孤儿宠物、过期/负槽位与图鉴防绕过。
 * 【上游入口与下游输出】经 P12StockSaveBridge、PetAndServantLifecycleService 与 P12PetTransformBridge 端到端校验 SQLite 持久化与拒绝分支。
 * 【线程模型与不变量】每组用例独占临时 SQLite 数据库并在 finally 清理 WAL/SHM 及全局测试规则。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改宠物背包存活校验或随从授权逻辑后运行本测试与全量宠物回归。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12PetTransformBridge;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L147PetInventoryExpiryOrphanTest {
  private static final int CHAR_ID = 1;
  private static final int ACCOUNT_ID = 101;
  private static final String EVOLVE_T1 = "Pet_Evolve_Stone_T1";
  private static final String TALENT_STONE = "Pet_Talent_Transfer_Stone";
  private static final String SHAPE_STONE = "Pet_Shape_Change_Stone";
  private static final String RESTORE_STONE = "Pet_Shape_Restore_Stone";
  private static final String REROLL_STONE = "Pet_Stat_Reroll_Stone";
  private static int assertions;

  private L147PetInventoryExpiryOrphanTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyAdoptedPetDeletionRejectsAllLifecycleAndTransformOps();
      verifyExpiredAndNegativeSlotPetRejectedAndRestored();
      verifyServantAuthorizerBlocksExpiredAndNegativeSlotWithoutCollectionFallback();
      verifyDeletePetInstanceInTxCleansAuxiliaryState();
      System.out.println("L147PetInventoryExpiryOrphanTest PASS assertions=" + assertions);
    } finally {
      P12PetTransformBridge.resetRulesForTest();
      P12PetTransformBridge.resetPercentageRollerForTest();
    }
  }

  private static LifecycleRules testRules() {
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        80,
        1,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_T1, 1, 500L)),
        new TransformRules(
            TALENT_STONE, 1, 300L,
            SHAPE_STONE, 1, 200L,
            RESTORE_STONE, 1, 100L,
            REROLL_STONE, 1, 250L,
            50, 150));
  }

  private static void verifyAdoptedPetDeletionRejectsAllLifecycleAndTransformOps() throws Exception {
    Path dbPath = Files.createTempFile("l147-orphan-", ".db");
    LifecycleRules rules = testRules();
    P12PetTransformBridge.setRulesForTest(rules);
    P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 125);
    try (Database db = openStockDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      StockActionResult adopted = P12StockSaveBridge.adoptPetFromShopAtomic(dao, CHAR_ID, 47);
      long petSerial = adopted.primaryId();
      StockActionResult targetAdopted = P12StockSaveBridge.adoptPetFromShopAtomic(dao, CHAR_ID, 47);
      long targetSerial = targetAdopted.primaryId();
      require(petSerial > 0L && targetSerial > 0L, "领养应返回有效 petSerial");
      require(
          queryLong(db, "SELECT count(*) FROM p19_pet_inventory_link WHERE pet_serial=" + petSerial)
              == 1L,
          "StockPetCatalog.adoptPetInTx 应写入 p19_pet_inventory_link");

      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
      lifecycle.addExperience(CHAR_ID, petSerial, 150L);
      lifecycle.setPetTalent(CHAR_ID, petSerial, "Talent_Crit");
      lifecycle.setSummoned(CHAR_ID, petSerial, true);
      require(lifecycle.getActivePet(CHAR_ID).isPresent(), "删除背包前应能查到出战宠物");

      seedTransformMaterials(db, CHAR_ID);
      long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID);

      // 删除背包行模拟售出/销毁/转移
      exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND item_serial=" + petSerial);

      try (Connection conn = db.open()) {
        require(
            PetAndServantLifecycleService.getPetInTx(conn, CHAR_ID, petSerial).isEmpty(),
            "背包行删除后 getPetInTx 应返回 empty");
      }
      assertLifecycleReason(
          () -> lifecycle.setSummoned(CHAR_ID, petSerial, true),
          Reason.PET_NOT_FOUND,
          "背包行删除后 setSummoned 应抛出 PET_NOT_FOUND");
      require(lifecycle.getActivePet(CHAR_ID).isEmpty(), "背包行删除后 getActivePet 应返回 empty");
      require(
          lifecycle.listPets(CHAR_ID).stream().noneMatch(p -> p.petSerial() == petSerial),
          "listPets 不得返回已删除背包行的宠物");
      require(
          lifecycle.listPetProjections(CHAR_ID).stream().noneMatch(p -> p.petSerial() == petSerial),
          "listPetProjections 不得返回已删除背包行的宠物");
      require(
          !lifecycle.canDispatchToExpedition(CHAR_ID, petSerial),
          "canDispatchToExpedition 应拒绝已删除背包行的宠物");
      assertLifecycleReason(
          () -> lifecycle.mountServant(CHAR_ID, "P12_Pet_47", petSerial),
          Reason.SERVANT_NOT_AUTHORIZED,
          "背包行删除后 mountServant 应抛出 SERVANT_NOT_AUTHORIZED");

      assertAllFiveTransformsRejected(dao, petSerial, targetSerial);
      require(
          queryLong(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID) == goldBefore,
          "孤儿宠物改造被拒时金币不得扣除");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyExpiredAndNegativeSlotPetRejectedAndRestored() throws Exception {
    Path dbPath = Files.createTempFile("l147-expiry-", ".db");
    LifecycleRules rules = testRules();
    P12PetTransformBridge.setRulesForTest(rules);
    P12PetTransformBridge.setPercentageRollerForTest((min, max) -> 130);
    try (Database db = openStockDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      StockActionResult adopted = P12StockSaveBridge.adoptPetFromShopAtomic(dao, CHAR_ID, 47);
      long petSerial = adopted.primaryId();
      StockActionResult targetAdopted = P12StockSaveBridge.adoptPetFromShopAtomic(dao, CHAR_ID, 47);
      long targetSerial = targetAdopted.primaryId();

      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
      lifecycle.addExperience(CHAR_ID, petSerial, 150L);
      lifecycle.setPetTalent(CHAR_ID, petSerial, "Talent_Speed");
      lifecycle.setSummoned(CHAR_ID, petSerial, true);
      seedTransformMaterials(db, CHAR_ID);

      // 1) 过期时间设为过去
      exec(
          db,
          "UPDATE character_inventory SET expire_time = '2000-01-01 00:00:00' "
              + "WHERE character_id=1 AND item_serial="
              + petSerial);
      assertPetInvalidated(db, dao, lifecycle, petSerial, targetSerial, "过期宠物");

      // 2) 恢复未过期但放入负槽位
      exec(
          db,
          "UPDATE character_inventory SET expire_time = '2099-12-31 23:59:59', slot_index = -1 "
              + "WHERE character_id=1 AND item_serial="
              + petSerial);
      assertPetInvalidated(db, dao, lifecycle, petSerial, targetSerial, "负槽位宠物");

      // 3) 恢复有效槽位且未来过期时间后全部恢复放行
      exec(
          db,
          "UPDATE character_inventory SET expire_time = '2099-12-31 23:59:59', slot_index = 2 "
              + "WHERE character_id=1 AND item_serial="
              + petSerial);
      try (Connection conn = db.open()) {
        require(
            PetAndServantLifecycleService.getPetInTx(conn, CHAR_ID, petSerial).isPresent(),
            "恢复有效时间与槽位后 getPetInTx 应放行");
      }
      require(lifecycle.getActivePet(CHAR_ID).isPresent(), "恢复后 getActivePet 应返回出战宠物");
      require(
          lifecycle.listPetProjections(CHAR_ID).stream().anyMatch(p -> p.petSerial() == petSerial),
          "恢复后 listPetProjections 应包含宠物");
      PetInstance resummoned = lifecycle.setSummoned(CHAR_ID, petSerial, true);
      require(resummoned.summoned(), "恢复后 setSummoned 应成功");
      ServantRideState mounted = lifecycle.mountServant(CHAR_ID, "P12_Pet_47", petSerial);
      require(mounted.riding(), "恢复后 mountServant 应成功");

      Map<String, Object> rerollOut = new LinkedHashMap<>();
      P12PetTransformBridge.handleChangePetStatPct(
          dao,
          CHAR_ID,
          makeSession(CHAR_ID),
          new Packet(
              P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
              P12PetTransformBridge.encodeChangePetStatPctRequest(petSerial)),
          rerollOut);
      require(((Number) rerollOut.get("Result")).intValue() == 0, "恢复后改造应放行");
      require(((Number) rerollOut.get("NewPercentage")).intValue() == 130, "改造结果百分比应为 130");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyServantAuthorizerBlocksExpiredAndNegativeSlotWithoutCollectionFallback()
      throws Exception {
    Path dbPath = Files.createTempFile("l147-servant-auth-", ".db");
    try (Database db = openStockDatabase(dbPath)) {
      exec(
          db,
          "CREATE TABLE p4_account_collection("
              + "account_id INTEGER NOT NULL, collection_id TEXT NOT NULL, category TEXT NOT NULL)");
      exec(
          db,
          "INSERT INTO p4_account_collection(account_id, collection_id, category) VALUES "
              + "(101, 'Servant_Expired', 'SERVANT'),"
              + "(101, 'Servant_NegSlot', 'SERVANT'),"
              + "(101, 'Servant_CollectionOnly', 'SERVANT')");
      exec(
          db,
          "INSERT INTO character_inventory("
              + "character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, stack_count, equipped, tab, expire_time)"
              + " VALUES (1, 1001, 1, 77001, 0, 'Servant_Expired', 1, 0, 6, '2000-01-01 00:00:00')");
      exec(
          db,
          "INSERT INTO character_inventory("
              + "character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, stack_count, equipped, tab, expire_time)"
              + " VALUES (1, 1002, -1, 77002, 0, 'Servant_NegSlot', 1, 0, 6, '')");

      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db);
      assertLifecycleReason(
          () -> lifecycle.mountServant(CHAR_ID, "Servant_Expired", 77001L),
          Reason.SERVANT_NOT_AUTHORIZED,
          "过期随从不得回退至纯图鉴放行");
      assertLifecycleReason(
          () -> lifecycle.mountServant(CHAR_ID, "Servant_NegSlot", 77002L),
          Reason.SERVANT_NOT_AUTHORIZED,
          "负槽位随从不得回退至纯图鉴放行");

      ServantRideState collectionOnly =
          lifecycle.mountServant(CHAR_ID, "Servant_CollectionOnly", 77003L);
      require(
          collectionOnly.riding() && "Servant_CollectionOnly".equals(collectionOnly.servantId()),
          "无背包记录的纯图鉴随从应正常骑乘");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyDeletePetInstanceInTxCleansAuxiliaryState() throws Exception {
    Path dbPath = Files.createTempFile("l147-delete-helper-", ".db");
    try (Database db = openStockDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      StockActionResult adopted = P12StockSaveBridge.adoptPetFromShopAtomic(dao, CHAR_ID, 47);
      long petSerial = adopted.primaryId();
      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db);
      lifecycle.mountServant(CHAR_ID, "P12_Pet_47", petSerial);

      try (Connection conn = db.open()) {
        require(
            !PetAndServantLifecycleService.deletePetInstanceInTx(conn, 999L, petSerial),
            "非归属角色调用 deletePetInstanceInTx 不应删除宠物");
        require(
            PetAndServantLifecycleService.deletePetInstanceInTx(conn, CHAR_ID, petSerial),
            "归属角色调用 deletePetInstanceInTx 应返回 true");
      }
      require(
          queryLong(db, "SELECT count(*) FROM p19_pet_instance WHERE pet_serial=" + petSerial)
              == 0L,
          "deletePetInstanceInTx 应删除 p19_pet_instance");
      require(
          queryLong(
                  db,
                  "SELECT count(*) FROM p19_pet_transform_state WHERE pet_serial=" + petSerial)
              == 0L,
          "deletePetInstanceInTx 应删除 p19_pet_transform_state");
      require(
          queryLong(
                  db, "SELECT count(*) FROM p19_pet_inventory_link WHERE pet_serial=" + petSerial)
              == 0L,
          "deletePetInstanceInTx 应删除 p19_pet_inventory_link");
      require(
          queryLong(db, "SELECT riding FROM p19_servant_ride_state WHERE character_id=" + CHAR_ID)
              == 0L,
          "deletePetInstanceInTx 应清除该宠物的骑乘状态");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void assertPetInvalidated(
      Database db,
      P12WaveStateDao dao,
      PetAndServantLifecycleService lifecycle,
      long petSerial,
      long targetSerial,
      String label)
      throws Exception {
    try (Connection conn = db.open()) {
      require(
          PetAndServantLifecycleService.getPetInTx(conn, CHAR_ID, petSerial).isEmpty(),
          label + " getPetInTx 应返回 empty");
    }
    assertLifecycleReason(
        () -> lifecycle.setSummoned(CHAR_ID, petSerial, true),
        Reason.PET_NOT_FOUND,
        label + " setSummoned 应抛出 PET_NOT_FOUND");
    require(lifecycle.getActivePet(CHAR_ID).isEmpty(), label + " getActivePet 应返回 empty");
    require(
        lifecycle.listPets(CHAR_ID).stream().noneMatch(p -> p.petSerial() == petSerial),
        label + " listPets 应过滤无效宠物");
    require(
        lifecycle.listPetProjections(CHAR_ID).stream().noneMatch(p -> p.petSerial() == petSerial),
        label + " listPetProjections 应过滤无效宠物");
    assertLifecycleReason(
        () -> lifecycle.mountServant(CHAR_ID, "P12_Pet_47", petSerial),
        Reason.SERVANT_NOT_AUTHORIZED,
        label + " mountServant 应抛出 SERVANT_NOT_AUTHORIZED");
    assertAllFiveTransformsRejected(dao, petSerial, targetSerial);
  }

  private static void assertAllFiveTransformsRejected(
      P12WaveStateDao dao, long petSerial, long targetSerial) {
    Session session = makeSession(CHAR_ID);
    Map<String, Object> evolveOut = new LinkedHashMap<>();
    P12PetTransformBridge.handleEvolvePet(
        dao,
        CHAR_ID,
        session,
        new Packet(
            P12InventoryTransformService.OP_EVOLVE_PET,
            P12PetTransformBridge.encodeEvolvePetRequest(petSerial, "Shape_New")),
        evolveOut);
    require(((Number) evolveOut.get("Result")).intValue() == 1, "无效宠物进化应被拒绝");

    Map<String, Object> transferOut = new LinkedHashMap<>();
    P12PetTransformBridge.handleTransferPetTalent(
        dao,
        CHAR_ID,
        session,
        new Packet(
            P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
            P12PetTransformBridge.encodeTransferPetTalentRequest(petSerial, targetSerial)),
        transferOut);
    require(((Number) transferOut.get("Result")).intValue() == 1, "无效宠物天赋转移应被拒绝");
    require(((Number) transferOut.get("InvenTab")).intValue() == 0, "被拒后不得触发 PET_TAB 静默回退");

    Map<String, Object> restoreOut = new LinkedHashMap<>();
    P12PetTransformBridge.handleRestorePetShape(
        dao,
        CHAR_ID,
        session,
        new Packet(
            P12InventoryTransformService.OP_RESTORE_PET_SHAPE,
            P12PetTransformBridge.encodeRestorePetShapeRequest(petSerial)),
        restoreOut);
    require(((Number) restoreOut.get("Result")).intValue() == 1, "无效宠物恢复原形应被拒绝");

    Map<String, Object> shapeOut = new LinkedHashMap<>();
    P12PetTransformBridge.handleChangePetShape(
        dao,
        CHAR_ID,
        session,
        new Packet(
            P12InventoryTransformService.OP_CHANGE_PET_SHAPE,
            P12PetTransformBridge.encodeChangePetShapeRequest(petSerial, "Shape_Alt")),
        shapeOut);
    require(((Number) shapeOut.get("Result")).intValue() == 1, "无效宠物换形应被拒绝");

    Map<String, Object> statOut = new LinkedHashMap<>();
    P12PetTransformBridge.handleChangePetStatPct(
        dao,
        CHAR_ID,
        session,
        new Packet(
            P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
            P12PetTransformBridge.encodeChangePetStatPctRequest(petSerial)),
        statOut);
    require(((Number) statOut.get("Result")).intValue() == 1, "无效宠物洗属性百分比应被拒绝");
  }

  private static Session makeSession(int characterId) {
    Session session = new Session("l147-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(50000 + characterId);
    session.account("L147Tester");
    return session;
  }

  private static Database openStockDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    P12ContentCatalogDao.applyContentSchema(db);
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
            + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT, delete_at TEXT)");
    exec(
        db,
        "INSERT INTO game_character(id, name, account_id, level, gold, dia) "
            + "VALUES (1, 'L147Tester', "
            + ACCOUNT_ID
            + ", 60, 1000000, 10000)");
    exec(
        db,
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    exec(
        db,
        "INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) "
            + "VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
            + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, stack_count INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "expire_time TEXT DEFAULT '')");
    exec(
        db,
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
    exec(db, "INSERT INTO inventory_tab_map(tab_value, code, scope) VALUES (6, 'PET_TAB', 'ROLE')");
    exec(
        db,
        "INSERT INTO p12_content_shop_item(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
            + "VALUES ('pet:47', 'fixture', 'P12_Pet_47', 'PET', 500, 1, 'test.xml')");
    return db;
  }

  private static void seedTransformMaterials(Database db, int charId) throws Exception {
    String[] items = {EVOLVE_T1, TALENT_STONE, SHAPE_STONE, RESTORE_STONE, REROLL_STONE};
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory("
                    + "character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab)"
                    + " VALUES (?, ?, ?, ?, ?, 5, 0, ?)")) {
      for (int i = 0; i < items.length; i++) {
        ps.setInt(1, charId);
        ps.setInt(2, 25000 + i);
        ps.setInt(3, 10 + i);
        ps.setLong(4, 95_000L + i);
        ps.setString(5, items[i]);
        ps.setInt(6, PetAndServantLifecycleService.PET_MATERIAL_TAB);
        ps.executeUpdate();
      }
    }
  }

  private static void assertLifecycleReason(Runnable action, Reason expected, String message) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      if (ex.reason() == expected) {
        assertions++;
        return;
      }
      throw new AssertionError(
          message + " (expected=" + expected + ", actual=" + ex.reason() + ")", ex);
    }
    throw new AssertionError(message + " (expected LifecycleException " + expected + ")");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void deleteDbFiles(Path dbPath) {
    try {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    } catch (Exception ignored) {
    }
  }
}
