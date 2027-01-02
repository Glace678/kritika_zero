/* 【模块职责】验证 0xAFE6 宠物领养同事务原子写入 p19_pet_instance、清除 pets_adopted 假计数与生命周期连贯性。
 * 【上游入口与下游输出】调用 P12WaveRouter、StockPetCatalog 与 PetAndServantLifecycleService，核对背包、实例、账本与回滚。
 * 【线程模型与不变量】每组测试使用独立临时 SQLite 库；关闭前先停批写引擎并清理 WAL/SHM 文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改宠物领养或 LifecycleRules 后运行本回归及 P12ShopHardeningRegression。
 */

package org.jfzr.feature;

import static org.jfzr.testing.SqliteFixture.executeSql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class StockPetAdoptLifecycleRegression {
  private static final int CHAR_ID = 1;
  private static final String PET_FOOD = "Pet_Food_Basic";
  private static final String EVOLVE_STONE = "Pet_Evolve_Stone_T1";

  private StockPetAdoptLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    verifyAtomicAdoptAndLifecycleContinuity();
    verifyTenAdoptionsNeverTriggerFakeMod10Jackpot();
    verifyConfiguredJackpotGradesAndCustomSatiety();
    verifyPetInstanceFailureRollsBackOuterTransaction();
    verifyOfflineDisabledAndMalformedAdoptRejections();
    System.out.println("StockPetAdoptLifecycleRegression PASS: 全部原子领养、回滚、无假计数与生命周期闭环断言通过");
  }

  private static void verifyAtomicAdoptAndLifecycleContinuity() throws Exception {
    Path dbPath = Files.createTempFile("p19-adopt-continuity-", ".db");
    try {
      long petSerial;
      try (Database db = openStockDatabase(dbPath)) {
        Session alice = makeSession(CHAR_ID, "AdoptAlice");
        Map<String, Object> reply = dispatchAdopt(db, alice, 47);
        require(((Number) reply.get("Result")).intValue() == 0, "合法领养应返回 Result=0");
        require(((Number) reply.get("ItemHash")).intValue() == 47, "回包 ItemHash 应匹配 47");
        require(Boolean.FALSE.equals(reply.get("IsJackpot")), "默认无静态 XML 品质表时 IsJackpot 应为 false");

        require(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 999_500L, "金币应扣除 500");
        petSerial = queryLong(db, "SELECT item_serial FROM character_inventory WHERE character_id=1 AND item_id='P12_Pet_47'");
        require(petSerial > 0L, "character_inventory 应写入有效宠物 UID");
        require(queryLong(db, "SELECT tab FROM character_inventory WHERE item_serial=" + petSerial) == 6L, "宠物应落入 PET_TAB=6");
        require(
            queryLong(db, "SELECT count(*) FROM p12_progression_state WHERE state_key='pets_adopted'") == 0L,
            "p12_progression_state 不得再写入 pets_adopted");
        require(
            queryLong(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xAFE6") == 4L,
            "0xAFE6 应保持 4 条平衡双分录流水");

        LifecycleRules rules = LifecycleRules.defaultRules();
        PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
        PetInstance adopted = lifecycle.getPet(CHAR_ID, petSerial).orElse(null);
        require(adopted != null, "领养后 p19_pet_instance 应立即存在对应 pet_serial");
        require("P12_Pet_47".equals(adopted.petId()), "pet_id 应等于 P12_Pet_47");
        require(adopted.level() == 1 && adopted.exp() == 0L, "初始等级应为 1 且经验为 0");
        require(adopted.satiety() == rules.defaultInitialSatiety() && adopted.maxSatiety() == rules.defaultMaxSatiety(),
            "初始饱食度与上限应取自 LifecycleRules");

        seedPetMaterial(db, CHAR_ID, 20, PET_FOOD, 2);
        seedPetMaterial(db, CHAR_ID, 21, EVOLVE_STONE, 1);
        PetInstance fed = lifecycle.feedPet(CHAR_ID, petSerial, PET_FOOD, 1, 10, 1750L);
        require(fed.level() == 5 && fed.evolveStage() == 0, "喂食后应按规则升级至 5 级");
        PetInstance evolved = lifecycle.evolvePet(CHAR_ID, petSerial, "Shape_Wolf_Evolved");
        require(evolved.evolveStage() == 1 && "Shape_Wolf_Evolved".equals(evolved.shapeId()), "进化与换形应命中同一 pet_serial");
        PetInstance summoned = lifecycle.setSummoned(CHAR_ID, petSerial, true);
        require(summoned.summoned(), "出战状态应持久化");
        P12WaveRouter.shutdownBatchEngine(db);
      }
      try (Database reopened = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        PetAndServantLifecycleService reloaded = new PetAndServantLifecycleService(reopened);
        PetInstance persisted = reloaded.getPet(CHAR_ID, petSerial).orElse(null);
        require(persisted != null, "重登查询应命中同一 pet_serial");
        require(persisted.level() == 5 && persisted.evolveStage() == 1, "重登后等级与进化阶段一致");
        require("Shape_Wolf_Evolved".equals(persisted.shapeId()) && persisted.summoned(), "重登后外形与出战状态一致");
        verifyRosterAfterOrdinaryExpedition(reopened, reloaded, petSerial);
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyRosterAfterOrdinaryExpedition(
      Database db, PetAndServantLifecycleService pets, long serial) throws Exception {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.execute("DROP TABLE IF EXISTS p9_explore_pet_binding");
      statement.execute("CREATE TABLE p9_explore_pet_binding("
          + "owner_character_id INTEGER, pet_id TEXT, pet_serial INTEGER, state TEXT)");
      statement.execute("INSERT INTO p9_explore_pet_binding VALUES(1, 'P12_Pet_47', 0, 'ACTIVE')");
      checkExpeditionViews(pets, connection, serial, true);
      statement.execute("UPDATE p9_explore_pet_binding SET pet_serial=" + serial + ", state='FINISHED'");
      checkExpeditionViews(pets, connection, serial, false);
      try (var sold = connection.prepareStatement(
          "DELETE FROM character_inventory WHERE character_id=? AND item_serial=?")) {
        sold.setLong(1, CHAR_ID);
        sold.setLong(2, serial);
        require(sold.executeUpdate() == 1, "已领养宠物的物品应当真实存在");
      }
      require(pets.listPetsInTx(connection, CHAR_ID).isEmpty()
              && pets.listPetProjectionsInTx(connection, CHAR_ID).isEmpty()
              && pets.queryPetProjectionInTx(connection, CHAR_ID, serial).isEmpty(),
          "物品已离开而绑定仍在时，普通与远征名单都不能显示旧宠物");
      // An expedition may outlive its inventory item. A closed row is history, not an active reservation.
      try (var remove = connection.prepareStatement("DELETE FROM p19_pet_instance WHERE pet_serial=?")) {
        remove.setLong(1, serial);
        require(remove.executeUpdate() == 1, "最后一只宠物实例应能在当前测试事务移除");
      }
      require(!PetAndServantLifecycleService.isPetInExpeditionInTx(connection, serial),
          "已结束的历史远征不应占用离开主人背包的宠物序列");
      statement.execute("UPDATE p9_explore_pet_binding SET state='ACTIVE'");
      require(PetAndServantLifecycleService.isPetInExpeditionInTx(connection, serial),
          "尚在活动的远征保留有来源的序列绑定");
      connection.rollback();
    }
  }

  private static void checkExpeditionViews(
      PetAndServantLifecycleService pets, Connection connection, long serial, boolean expected)
      throws Exception {
    var detail = pets.queryPetProjectionInTx(connection, CHAR_ID, serial).orElseThrow();
    var roster = pets.listPetProjectionsInTx(connection, CHAR_ID);
    require(roster.size() == 1 && roster.get(0).equals(detail) && detail.onExpedition() == expected,
        "同一只宠物在详情和登录名单中的远征状态不一致，应为 " + expected);
  }

  private static void verifyTenAdoptionsNeverTriggerFakeMod10Jackpot() throws Exception {
    Path dbPath = Files.createTempFile("p19-adopt-no-mod10-", ".db");
    try (Database db = openStockDatabase(dbPath)) {
      Session alice = makeSession(CHAR_ID, "AdoptTen");
      for (int i = 1; i <= 10; i++) {
        Map<String, Object> reply = dispatchAdopt(db, alice, 47);
        require(((Number) reply.get("Result")).intValue() == 0, "第 " + i + " 次领养应成功");
        require(Boolean.FALSE.equals(reply.get("IsJackpot")), "第 " + i + " 次领养不得触发 adopted % 10 == 0 假保底");
      }
      require(queryLong(db, "SELECT count(*) FROM p19_pet_instance WHERE character_id=1") == 10L, "应生成 10 条独立宠物实例");
      require(
          queryLong(db, "SELECT count(*) FROM p12_progression_state WHERE state_key='pets_adopted'") == 0L,
          "连续 10 次领养均不得写入 pets_adopted");
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyConfiguredJackpotGradesAndCustomSatiety() throws Exception {
    Path dbPath = Files.createTempFile("p19-adopt-jackpot-rules-", ".db");
    try (Database db = openStockDatabase(dbPath)) {
      executeSql(db, "INSERT INTO p12_content_item_price(item_id,source_xml,grade,item_level,sell_price,buy_price,can_sell) "
          + "VALUES ('P12_Pet_88','test.xml','LEGEND',1,0,500,0)");
      executeSql(db, "INSERT INTO p12_content_shop_item(shop_entry_id,shop_id,output_item_id,category,price,stack_count,source_xml) "
          + "VALUES ('pet:88','fixture','P12_Pet_88','PET',500,1,'test.xml')");
      LifecycleRules customRules =
          new LifecycleRules(
              5,
              List.of(100L, 200L, 300L, 400L),
              120,
              75,
              1,
              Map.of(1, new EvolveRule(1, 2, EVOLVE_STONE, 1)),
              Set.of("LEGEND"));
      try (Connection conn = db.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        P12StockSaveBridge.StockActionResult normal =
            StockPetCatalog.adoptPetInTx(conn, CHAR_ID, 47, 1_760_000_000_000L, null, 0L, false, customRules);
        P12StockSaveBridge.StockActionResult jackpot =
            StockPetCatalog.adoptPetInTx(conn, CHAR_ID, 88, 1_760_000_000_000L, null, 0L, false, customRules);
        tx.commit();
        require(normal.applied() && normal.secondaryValue() == 0L, "RARE 品质不应命中 LEGEND jackpot 集合");
        require(jackpot.applied() && jackpot.secondaryValue() == 1L, "LEGEND 品质应命中配置的 jackpot 集合");
        PetInstance inst = new PetAndServantLifecycleService(db, customRules).getPet(CHAR_ID, jackpot.primaryId()).orElse(null);
        require(inst != null && inst.satiety() == 75 && inst.maxSatiety() == 120, "自定义饱食度与上限应写入 p19_pet_instance");
      }
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyPetInstanceFailureRollsBackOuterTransaction() throws Exception {
    Path dbPath = Files.createTempFile("p19-adopt-rollback-", ".db");
    try (Database db = openStockDatabase(dbPath)) {
      PetAndServantLifecycleService.ensureSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      executeSql(db, "CREATE TRIGGER fail_pet_abort BEFORE INSERT ON p19_pet_instance "
          + "BEGIN SELECT RAISE(ABORT, 'pet_instance_fail'); END");
      assertThrows(() -> P12StockSaveBridge.adoptPetFromShopAtomic(dao, CHAR_ID, 47), "p19_pet_instance ABORT 异常不得被吞掉");
      assertCleanStateAfterRollback(db);
      executeSql(db, "DROP TRIGGER fail_pet_abort");

      executeSql(db, "CREATE TRIGGER fail_pet_ignore BEFORE INSERT ON p19_pet_instance BEGIN SELECT RAISE(IGNORE); END");
      boolean caughtLifecycle = false;
      try {
        P12StockSaveBridge.adoptPetFromShopAtomic(dao, CHAR_ID, 47);
      } catch (LifecycleException | IllegalStateException expected) {
        caughtLifecycle = true;
      }
      require(caughtLifecycle, "p19_pet_instance IGNORE 未插入行时必须抛错回滚");
      assertCleanStateAfterRollback(db);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyOfflineDisabledAndMalformedAdoptRejections() throws Exception {
    Path dbPath = Files.createTempFile("p19-adopt-offline-", ".db");
    String priorFlag = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    try (Database db = openStockDatabase(dbPath)) {
      Session alice = makeSession(CHAR_ID, "AdoptOffline");
      Map<String, Object> emptyReply = dispatchRawAdopt(db, alice, new byte[0]);
      require(((Number) emptyReply.get("Result")).intValue() == 1, "空载荷 0xAFE6 应返回 Result=1");
      Map<String, Object> shortReply = dispatchRawAdopt(db, alice, new byte[] {1, 2});
      require(((Number) shortReply.get("Result")).intValue() == 1, "短载荷 0xAFE6 应返回 Result=1");

      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
      Map<String, Object> disabledReply = dispatchAdopt(db, alice, 47);
      require(((Number) disabledReply.get("Result")).intValue() == 1, "stockSync=false 时离线领养应返回 Result=1");
      assertCleanStateAfterRollback(db);
      require(
          queryLong(db, "SELECT count(*) FROM p12_progression_state WHERE state_key='pets_adopted'") == 0L,
          "离线非 applied 分支不得回退写入 pets_adopted");
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      if (priorFlag == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, priorFlag);
      }
      deleteDbFiles(dbPath);
    }
  }

  private static void assertCleanStateAfterRollback(Database db) throws Exception {
    require(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == 1_000_000L, "回滚后金币必须保持 1000000");
    require(queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 0L, "回滚后背包不得残留宠物");
    if (tableExists(db, "economy_double_entry_journal")) {
      require(queryLong(db, "SELECT count(*) FROM economy_double_entry_journal WHERE reason_opcode=0xAFE6") == 0L, "回滚后流水必须为 0");
    }
    if (tableExists(db, "p19_pet_instance")) {
      require(queryLong(db, "SELECT count(*) FROM p19_pet_instance") == 0L, "回滚后 p19_pet_instance 不得残留记录");
    }
  }

  private static Database openStockDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    P12ContentCatalogDao.applyContentSchema(db);
    executeSql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
        + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT, delete_at TEXT)");
    executeSql(db, "INSERT INTO game_character(id, name, account_id, level, gold, dia) VALUES (1, 'AdoptAlice', 101, 60, 1000000, 10000)");
    executeSql(db, "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    executeSql(db, "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    executeSql(db, "INSERT INTO InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file) "
        + "VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
    executeSql(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
        + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
        + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, stack_count INTEGER NOT NULL, "
        + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
    executeSql(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
    executeSql(db, "INSERT INTO inventory_tab_map(tab_value, code, scope) VALUES (6, 'PET_TAB', 'ROLE')");
    executeSql(db, "INSERT INTO p12_content_shop_item(shop_entry_id, shop_id, output_item_id, category, price, stack_count, source_xml) "
        + "VALUES ('pet:47', 'fixture', 'P12_Pet_47', 'PET', 500, 1, 'test.xml')");
    return db;
  }

  private static void seedPetMaterial(Database db, int charId, int slot, String itemId, int count) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped, tab) "
                    + "VALUES (?, ?, ?, ?, ?, ?, 0, ?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, 22000 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, 90_000L + slot);
      ps.setString(5, itemId);
      ps.setInt(6, count);
      ps.setInt(7, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.executeUpdate();
    }
  }

  private static Map<String, Object> dispatchAdopt(Database db, Session session, int itemHash) {
    return dispatchRawAdopt(db, session, new PacketWriter().u32(itemHash).toByteArray());
  }

  private static Map<String, Object> dispatchRawAdopt(Database db, Session session, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(P12InventoryTransformService.OP_SHOP_ADOPT_PET, body), sink::add);
    require(!sink.isEmpty(), "0xAFE6 应回发 51280 响应包");
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(P12InventoryTransformService.OP_SHOP_ADOPT_PET), sink.get(0).body());
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("p19-adopt-" + charId, null, null);
    session.account(account);
    session.accountId(101L);
    session.characterId(charId);
    return session;
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void assertThrows(Runnable action, String message) {
    try {
      action.run();
    } catch (RuntimeException expected) {
      return;
    }
    throw new AssertionError("预期抛出异常但未抛出: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }
}
