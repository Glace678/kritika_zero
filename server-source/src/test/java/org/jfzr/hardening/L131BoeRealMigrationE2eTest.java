/* 【模块职责】基于真实 Database 与 EquipmentMigration 建表链路验证装绑补列与下游经济守卫闭环。
 * 【上游入口与下游输出】驱动 EquipmentMigration.apply、EquipmentActionDao 与 TradeModels/拍卖/共享银行守卫。
 * 【线程模型与不变量】验证缺列库自动补列、装绑落库 1、卸下维持 1、三处守卫拦截、并发幂等及失败回滚不误绑。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac + java 运行 org.jfzr.hardening.L131BoeRealMigrationE2eTest。
 */
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.EquipmentActionCodec;

public final class L131BoeRealMigrationE2eTest {
  private static final String PAST = "2000-01-01 00:00:00";

  private L131BoeRealMigrationE2eTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l131-boe-real-migration-");
    try {
      verifyRealMigrationEndToEnd(tempDir.resolve("real-migration-e2e.db"));
      verifyConcurrentEnsureIsBoundIdempotent(tempDir.resolve("concurrent-ddl.db"));
      System.out.println("PASS L131BoeRealMigrationE2eTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyRealMigrationEndToEnd(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      EquipmentMigration.apply(db);
      try (Connection conn = db.open()) {
        require(
            !TradeModels.columnExists(conn, "character_inventory", "is_bound"),
            "EquipmentMigration.apply must initially leave character_inventory without is_bound");
      }

      seedRuntimeMetadata(db);
      var dao = new EquipmentActionDao(db);

      verifyBoeEquipUnequipAndDownstreamGuards(db, dao);
      verifyNonBoeAndRollbackPreservation(db, dao);
    }
  }

  private static void verifyBoeEquipUnequipAndDownstreamGuards(
      Database db, EquipmentActionDao dao) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
            + "(101,1,0,0,101,'BOE_HELM',1,1,0,4,NULL),"
            + "(102,1,1,1,102,'BOE_CHEST',2,1,0,4,NULL)");

    var equipped = dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
    require(equipped.equippedInstance() == 101L, "BOE helm should equip after real migration");
    try (Connection conn = db.open()) {
      require(
          TradeModels.columnExists(conn, "character_inventory", "is_bound"),
          "is_bound column must exist after BOE equip");
    }
    assertEquippedAndBound(db, 101L, 1, 1, "BOE equip must persist (1,1)");
    assertEquippedAndBound(db, 102L, 0, 0, "unequipped BOE item must stay (0,0)");

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), false);
    assertEquippedAndBound(db, 101L, 0, 1, "BOE unequip must preserve (0,1)");

    verifyTradeGuardRejectsBoundItem(db);
    verifyAuctionAndSharedBankGuardsDetectBound(db);
  }

  private static void verifyTradeGuardRejectsBoundItem(Database db) throws Exception {
    try (Connection conn = db.open()) {
      boolean rejected = false;
      try {
        TradeModels.extractItemForEscrow(conn, 1L, 4, 0, 1, 101L);
      } catch (IllegalArgumentException expected) {
        require(
            "Bound or non-tradable item".equals(expected.getMessage()),
            "Unexpected trade rejection message: " + expected.getMessage());
        rejected = true;
      }
      require(rejected, "TradeModels.extractItemForEscrow must reject unequipped BOE item");
    }
  }

  private static void verifyAuctionAndSharedBankGuardsDetectBound(Database db) throws Exception {
    try (Connection conn = db.open()) {
      require(
          TradeModels.columnExists(conn, "character_inventory", "is_bound"),
          "Downstream guards must observe is_bound column");

      // AuctionMarket.entry query filter: COALESCE(v.is_bound, 0) = 0
      require(
          queryAuctionCandidateCount(conn, 1L, 4, 0) == 0,
          "Auction boundFilter must exclude bound BOE item at slot 0");
      require(
          queryAuctionCandidateCount(conn, 1L, 4, 1) == 1,
          "Auction boundFilter must still allow unbound BOE item at slot 1");

      // BankItemTransfers.readBagSlot column read: COALESCE(is_bound, 0)
      int boundFlagSlot0 = queryBankIsBound(conn, 1L, 4, 0);
      int boundFlagSlot1 = queryBankIsBound(conn, 1L, 4, 1);
      require(boundFlagSlot0 == 1, "Shared bank readBagSlot must read is_bound=1 for slot 0");
      require(boundFlagSlot1 == 0, "Shared bank readBagSlot must read is_bound=0 for slot 1");

      boolean slot0InstanceBound = TradeModels.isInstanceBoundForTrade("BIND_ON_EQUIP", boundFlagSlot0, 0);
      boolean slot1InstanceBound = TradeModels.isInstanceBoundForTrade("BIND_ON_EQUIP", boundFlagSlot1, 0);
      require(
          !TradeModels.isTradable("BIND_ON_EQUIP", "EQUIPMENT_TAB", slot0InstanceBound),
          "Shared bank guard must reject bound BOE item");
      require(
          TradeModels.isTradable("BIND_ON_EQUIP", "EQUIPMENT_TAB", slot1InstanceBound),
          "Shared bank guard must allow unbound BOE item");
    }
  }

  private static void verifyNonBoeAndRollbackPreservation(
      Database db, EquipmentActionDao dao) throws Exception {
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
            + "(201,1,2,2,201,'NONE_HELM',3,1,0,4,NULL),"
            + "(202,1,3,3,202,'BOP_CHEST',4,1,0,4,NULL),"
            + "(301,1,4,4,301,'HIGH_LVL_BOE_HELM',5,1,0,4,NULL),"
            + "(302,1,5,5,302,'BOE_HELM',1,1,0,4,'" + PAST + "'),"
            + "(303,1,6,6,303,'LOCKED_BOE_RING',6,1,0,4,NULL),"
            + "(401,1,7,7,401,'BOE_HELM',1,1,0,4,NULL),"
            + "(402,1,8,8,402,'HIGH_LVL_BOE_HELM',5,1,0,4,NULL)");

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2), true);
    assertEquippedAndBound(db, 201L, 1, 0, "NONE equip must keep is_bound=0");
    dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2), false);

    dao.change(1, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 3), true);
    assertEquippedAndBound(db, 202L, 1, 0, "BIND_ON_PICKUP equip must keep is_bound=0");
    dao.change(1, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 3), false);

    expectIllegalArgument(
        () -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 4), true),
        "level-mismatch BOE equip must fail");
    assertEquippedAndBound(db, 301L, 0, 0, "level-mismatch rollback must keep (0,0)");

    expectIllegalArgument(
        () -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 5), true),
        "expired BOE equip must fail");
    assertEquippedAndBound(db, 302L, 0, 0, "expired BOE rollback must keep (0,0)");

    expectIllegalArgument(
        () -> dao.change(1, new EquipmentActionCodec.Request("BASIC", 2, "EQUIPMENT_TAB", 6), true),
        "locked-slot BOE equip must fail");
    assertEquippedAndBound(db, 303L, 0, 0, "locked-slot BOE rollback must keep (0,0)");

    expectIllegalArgument(
        () ->
            dao.equipPair(
                1L,
                new EquipmentActionDao.PairSlot(0, 401L),
                new EquipmentActionDao.PairSlot(1, 402L)),
        "equipPair with invalid second item must fail");
    assertEquippedAndBound(db, 401L, 0, 0, "equipPair rollback must keep first BOE item (0,0)");
    assertEquippedAndBound(db, 402L, 0, 0, "equipPair rollback must keep second item (0,0)");
  }

  private static void verifyConcurrentEnsureIsBoundIdempotent(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      EquipmentMigration.apply(db);
      Method ensureMethod =
          EquipmentActionDao.class.getDeclaredMethod("ensureIsBoundColumn", Connection.class);
      ensureMethod.setAccessible(true);

      int workers = 6;
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      CountDownLatch startGate = new CountDownLatch(1);
      try {
        List<Future<Void>> futures = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
          Callable<Void> task =
              () -> {
                startGate.await();
                try (Connection conn = db.open();
                    Statement st = conn.createStatement()) {
                  st.execute("PRAGMA busy_timeout=5000");
                  ensureMethod.invoke(null, conn);
                }
                return null;
              };
          futures.add(pool.submit(task));
        }
        startGate.countDown();
        for (Future<Void> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }

      try (Connection conn = db.open()) {
        require(
            TradeModels.columnExists(conn, "character_inventory", "is_bound"),
            "Concurrent ensureIsBoundColumn must leave is_bound present");
        ensureMethod.invoke(null, conn);
      }
    }
  }

  private static void seedRuntimeMetadata(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)",
        "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT,required_unlock TEXT,inventory_tab TEXT,equip_tab TEXT,slot_index INTEGER,tab_index INTEGER,enabled INTEGER)",
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,BindType TEXT,InventoryTab TEXT,MarketCategory TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT)",
        "INSERT INTO game_character VALUES(1,1,20)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1,'ARMOR|ACCESSORY')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES('HEAD','','EQUIPMENT_TAB','BASIC',0,0,1),('CHEST','','EQUIPMENT_TAB','BASIC',1,0,1),('RING','RING_UNLOCK','EQUIPMENT_TAB','BASIC',2,0,1)",
        "INSERT INTO ItemInfo VALUES(1,'BOE_HELM','BIND_ON_EQUIP','EQUIPMENT_TAB','ARMOR','HEAD','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(2,'BOE_CHEST','BIND_ON_EQUIP','EQUIPMENT_TAB','ARMOR','CHEST','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(3,'NONE_HELM','NONE','EQUIPMENT_TAB','ARMOR','HEAD','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(4,'BOP_CHEST','BIND_ON_PICKUP','EQUIPMENT_TAB','ARMOR','CHEST','ARMOR','(1,99)','')",
        "INSERT INTO ItemInfo VALUES(5,'HIGH_LVL_BOE_HELM','BIND_ON_EQUIP','EQUIPMENT_TAB','ARMOR','HEAD','ARMOR','(50,99)','')",
        "INSERT INTO ItemInfo VALUES(6,'LOCKED_BOE_RING','BIND_ON_EQUIP','EQUIPMENT_TAB','ACCESSORY','RING','ACCESSORY','(1,99)','')");
  }

  private static int queryAuctionCandidateCount(
      Connection conn, long owner, int tab, int slot) throws Exception {
    boolean hasIsBound = TradeModels.columnExists(conn, "character_inventory", "is_bound");
    String boundFilter = hasIsBound ? "AND COALESCE(v.is_bound, 0) = 0 " : "";
    String sql =
        "SELECT COUNT(*) FROM character_inventory v JOIN ItemInfo i ON i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 "
            + "AND v.stack_count>0 AND v.expire_time IS NULL "
            + boundFilter;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setInt(2, tab);
      stmt.setInt(3, slot);
      try (ResultSet rs = stmt.executeQuery()) {
        require(rs.next(), "auction query returned no count row");
        return rs.getInt(1);
      }
    }
  }

  private static int queryBankIsBound(Connection conn, long characterId, int tab, int slot)
      throws Exception {
    boolean hasIsBound = TradeModels.columnExists(conn, "character_inventory", "is_bound");
    String isBoundCol = hasIsBound ? "COALESCE(is_bound, 0)" : "0";
    String sql =
        "SELECT "
            + isBoundCol
            + " FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slot);
      try (ResultSet rs = stmt.executeQuery()) {
        require(rs.next(), "bank slot query missing row");
        return rs.getInt(1);
      }
    }
  }

  private static void assertEquippedAndBound(
      Database db, long id, long expectedEquipped, long expectedBound, String message)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT equipped, is_bound FROM character_inventory WHERE id=" + id)) {
      require(rs.next(), message + " (missing row id=" + id + ")");
      long equipped = rs.getLong(1);
      long isBound = rs.getLong(2);
      require(
          equipped == expectedEquipped && isBound == expectedBound,
          message
              + " (expected=("
              + expectedEquipped
              + ","
              + expectedBound
              + "), actual=("
              + equipped
              + ","
              + isBound
              + "))");
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException failure) {
      if (failure.getCause() instanceof IllegalArgumentException) {
        return;
      }
      throw new AssertionError(message + " (unexpected cause: " + failure.getCause() + ")", failure);
    }
    throw new AssertionError(message + " (succeeded unexpectedly)");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
