/* 【模块职责】L147 回归验证随从骑乘过期/删除复检、只读零写与写事务清理，以及同账号跨角色远征锁。
 * 【上游入口与下游输出】直接调用 PetAndServantLifecycleService 查询/骑乘/出战/改造与只读连接，校验 SQLite 持久态与拒绝原因。
 * 【线程模型与不变量】每组用例独占临时 SQLite 数据库并在 finally 清理 WAL/SHM；只读连接查询严禁触发写事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 getServantRideStateInTx、getMountStatusInTx 或 isPetInExpedition 后运行本测试与全量宠物回归。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.MountStatus;
import org.jfzr.feature.PetAndServantLifecycleService.PetProjection;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;

public final class L147ServantRideAndAccountExpeditionLockTest {
  private static final long CHAR_A = 4101L;
  private static final long CHAR_B = 4102L;
  private static final long CHAR_C = 4103L;
  private static final long CHAR_UNMAPPED = 4999L;
  private static final long ACC_SHARED = 9100L;
  private static final long ACC_OTHER = 9200L;
  private static final long TIMED_SERVANT_SERIAL = 78001L;
  private static final long LINKED_PET_SERIAL = 78002L;
  private static final long COLLECTION_SERVANT_SERIAL = 78003L;
  private static final long PET_A_WOLF = 930001L;
  private static final long PET_B_WOLF = 930002L;
  private static final long PET_C_WOLF = 930003L;
  private static final String WOLF_ID = "Pet_Wolf_Alpha";
  private static final String EVOLVE_STONE = "Pet_Evolve_Stone_T1";
  private static final String SHAPE_STONE = "Pet_Shape_Change_Stone";
  private static int assertions;

  private L147ServantRideAndAccountExpeditionLockTest() {}

  public static void main(String[] args) throws Exception {
    verifyTimedServantExpiryAndReadOnlyVsWriteTxCleanup();
    verifyDeletedServantAndRevokedCollectionInvalidateRide();
    verifyAccountLevelExpeditionLockBlocksSameAccountAlt();
    verifyLegacyExpeditionSchemaWithoutAccountIdFallback();
    System.out.println(
        "L147ServantRideAndAccountExpeditionLockTest PASS assertions=" + assertions);
  }

  private static void verifyTimedServantExpiryAndReadOnlyVsWriteTxCleanup() throws Exception {
    Path dbPath = Files.createTempFile("l147-servant-expiry-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, true);
      PetAndServantLifecycleService.ensureSchema(db);
      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db, testRules());

      exec(
          db,
          "INSERT INTO p4_account_collection(account_id, collection_id, category) VALUES ("
              + ACC_SHARED
              + ", 'Servant_Timed_Steed', 'SERVANT')");
      exec(
          db,
          "INSERT INTO character_inventory("
              + "character_id, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time)"
              + " VALUES ("
              + CHAR_A
              + ", 1, "
              + TIMED_SERVANT_SERIAL
              + ", 'Servant_Timed_Steed', 1, 0, 6, datetime('now', '+60 seconds'))");

      ServantRideState mounted =
          service.mountServant(CHAR_A, "Servant_Timed_Steed", TIMED_SERVANT_SERIAL);
      require(mounted.riding(), "限时随从未过期时应允许骑乘");
      require(
          service.getServantRideState(CHAR_A).orElseThrow().riding(),
          "过期前 getServantRideState 应返回 riding=true");
      require(
          service.getMountStatus(CHAR_A, 0).ridingServant(),
          "过期前 getMountStatus 应返回 ridingServant=true");

      // 模拟限时随从过期 1 秒
      exec(
          db,
          "UPDATE character_inventory SET expire_time = datetime('now', '-1 seconds')"
              + " WHERE character_id = "
              + CHAR_A
              + " AND item_serial = "
              + TIMED_SERVANT_SERIAL);

      // 只读连接查询：必须返回 ridingServant=false 且不得触发写事务或抛 SQLITE_READONLY
      String roUrl = "jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro";
      try (Connection roConn = DriverManager.getConnection(roUrl)) {
        MountStatus roMount = service.getMountStatusInTx(roConn, CHAR_A, 0);
        require(!roMount.ridingServant(), "只读连接查询过期随从应返回 ridingServant=false");
        Optional<ServantRideState> roRide = service.getServantRideStateInTx(roConn, CHAR_A);
        require(roRide.isPresent() && !roRide.get().riding(), "只读连接 getServantRideStateInTx 应归 false");
      }
      require(
          queryLong(db, "SELECT riding FROM p19_servant_ride_state WHERE character_id = " + CHAR_A)
              == 1L,
          "只读连接查询后不得修改数据库骑乘标记");

      // 非事务查询同样返回 false 且不触发写
      require(
          !service.getMountStatus(CHAR_A, 0).ridingServant(),
          "过期 1 秒后 getMountStatus 应返回 ridingServant=false");
      require(
          !service.getServantRideState(CHAR_A).orElseThrow().riding(),
          "过期 1 秒后 getServantRideState 应返回 riding=false");

      // 写事务上下文查询：返回 false 并清理失效骑乘态为 riding=0
      try (Connection writeConn = db.open()) {
        writeConn.setAutoCommit(false);
        MountStatus txMount = service.getMountStatusInTx(writeConn, CHAR_A, 0);
        require(!txMount.ridingServant(), "写事务内 getMountStatusInTx 应返回 ridingServant=false");
        writeConn.commit();
      }
      require(
          queryLong(db, "SELECT riding FROM p19_servant_ride_state WHERE character_id = " + CHAR_A)
              == 0L,
          "写事务上下文复检失效随从后应清理 p19_servant_ride_state.riding=0");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyDeletedServantAndRevokedCollectionInvalidateRide() throws Exception {
    Path dbPath = Files.createTempFile("l147-servant-deleted-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, true);
      PetAndServantLifecycleService.ensureSchema(db);
      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db, testRules());

      // 1) 关联背包的宠物随从：删除背包行后骑乘态自动失效
      service.hatchOrAdoptPet(CHAR_A, LINKED_PET_SERIAL, WOLF_ID);
      exec(
          db,
          "INSERT INTO character_inventory("
              + "character_id, slot_index, item_serial, item_id, stack_count, equipped, tab, expire_time)"
              + " VALUES ("
              + CHAR_A
              + ", 2, "
              + LINKED_PET_SERIAL
              + ", '"
              + WOLF_ID
              + "', 1, 0, 6, '')");
      try (Connection conn = db.open()) {
        PetAndServantLifecycleService.registerPetInventoryLinkInTx(
            conn, CHAR_A, LINKED_PET_SERIAL, 1_760_000_000L);
      }
      service.mountServant(CHAR_A, WOLF_ID, LINKED_PET_SERIAL);
      require(service.getMountStatus(CHAR_A, 0).ridingServant(), "删除背包前宠物骑乘有效");

      exec(
          db,
          "DELETE FROM character_inventory WHERE character_id = "
              + CHAR_A
              + " AND item_serial = "
              + LINKED_PET_SERIAL);
      require(
          !service.getMountStatus(CHAR_A, 0).ridingServant(),
          "删除关联背包行后 getMountStatus 应返回 ridingServant=false");

      // 2) 纯图鉴随从：收回图鉴授权后骑乘态自动失效
      exec(
          db,
          "INSERT INTO p4_account_collection(account_id, collection_id, category) VALUES ("
              + ACC_SHARED
              + ", 'Servant_Col_Revoke', 'SERVANT')");
      service.mountServant(CHAR_A, "Servant_Col_Revoke", COLLECTION_SERVANT_SERIAL);
      require(service.getMountStatus(CHAR_A, 0).ridingServant(), "收回图鉴前随从骑乘有效");

      exec(
          db,
          "DELETE FROM p4_account_collection WHERE account_id = "
              + ACC_SHARED
              + " AND collection_id = 'Servant_Col_Revoke'");
      require(
          !service.getMountStatus(CHAR_A, 0).ridingServant(),
          "收回图鉴授权后 getMountStatus 应返回 ridingServant=false");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyAccountLevelExpeditionLockBlocksSameAccountAlt() throws Exception {
    Path dbPath = Files.createTempFile("l147-account-expedition-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, true);
      PetAndServantLifecycleService.ensureSchema(db);
      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db, testRules());

      seedPetsAndMaterialsForAccountTest(db, service);

      // 角色 A 将账号级图鉴宠物派驻远征（pet_serial=0, account_id=ACC_SHARED）
      exec(
          db,
          "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count, account_id)"
              + " VALUES ("
              + CHAR_A
              + ", 0, '"
              + WOLF_ID
              + "', 0, 0, "
              + ACC_SHARED
              + ")");

      assertAltBlockedWhileAccountPetOnExpedition(db, service);
      assertOtherAccountUnaffected(db, service);

      // 角色 A 解除远征绑定后，角色 B 恢复骑乘、出战与改造
      exec(db, "DELETE FROM p9_explore_pet_binding WHERE owner = " + CHAR_A);
      require(
          service.mountServant(CHAR_B, WOLF_ID, PET_B_WOLF).riding(),
          "远征解绑后同账号角色 B 应可骑乘");
      service.dismountServant(CHAR_B);
      require(
          service.setSummoned(CHAR_B, PET_B_WOLF, true).summoned(),
          "远征解绑后同账号角色 B 应可出战");
      require(
          "Shape_Wolf_B_After".equals(service.changePetShape(CHAR_B, PET_B_WOLF, "Shape_Wolf_B_After").shapeId()),
          "远征解绑后同账号角色 B 应可改造");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void assertAltBlockedWhileAccountPetOnExpedition(
      Database db, PetAndServantLifecycleService service) throws Exception {
    try (Connection conn = db.open()) {
      require(
          PetAndServantLifecycleService.isPetInExpeditionInTx(conn, CHAR_B, WOLF_ID, PET_B_WOLF),
          "同账号角色 B 4参 isPetInExpeditionInTx 应命中账号级远征锁");
      require(
          PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_B_WOLF),
          "同账号角色 B 2参 isPetInExpeditionInTx 应命中账号级远征锁");
    }
    require(
        service.queryPetProjection(CHAR_B, PET_B_WOLF).orElseThrow().onExpedition(),
        "同账号角色 B queryPetProjection 应标记 onExpedition=true");
    List<PetProjection> projB = service.listPetProjections(CHAR_B);
    require(
        projB.size() == 1 && projB.get(0).onExpedition(),
        "同账号角色 B listPetProjections 应标记 onExpedition=true");
    require(
        !service.canDispatchToExpedition(CHAR_B, PET_B_WOLF),
        "同账号角色 B canDispatchToExpedition 应返回 false");

    assertLifecycleReason(
        () -> service.mountServant(CHAR_B, WOLF_ID, PET_B_WOLF),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 B 骑乘远征中图鉴宠物应抛 PET_ON_EXPEDITION");
    assertLifecycleReason(
        () -> service.setSummoned(CHAR_B, PET_B_WOLF, true),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 B 出战远征中图鉴宠物应抛 PET_ON_EXPEDITION");
    assertLifecycleReason(
        () -> service.changePetShape(CHAR_B, PET_B_WOLF, "Shape_Wolf_B_Blocked"),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 B 换形远征中图鉴宠物应抛 PET_ON_EXPEDITION");
    assertLifecycleReason(
        () -> service.evolvePet(CHAR_B, PET_B_WOLF, "Shape_Wolf_B_Evolved"),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 B 进化远征中图鉴宠物应抛 PET_ON_EXPEDITION");
  }

  private static void assertOtherAccountUnaffected(
      Database db, PetAndServantLifecycleService service) throws Exception {
    try (Connection conn = db.open()) {
      require(
          !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, CHAR_C, WOLF_ID, PET_C_WOLF),
          "不同账号角色 C 不应受账号级远征锁影响");
    }
    require(
        service.mountServant(CHAR_C, WOLF_ID, PET_C_WOLF).riding(),
        "不同账号角色 C 应可正常骑乘同名宠物");
    service.dismountServant(CHAR_C);
    require(
        "Shape_Wolf_C_Ok".equals(service.changePetShape(CHAR_C, PET_C_WOLF, "Shape_Wolf_C_Ok").shapeId()),
        "不同账号角色 C 应可正常改造同名宠物");
  }

  private static void verifyLegacyExpeditionSchemaWithoutAccountIdFallback() throws Exception {
    Path dbPath = Files.createTempFile("l147-legacy-expedition-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, false);
      PetAndServantLifecycleService.ensureSchema(db);
      PetAndServantLifecycleService service = new PetAndServantLifecycleService(db, testRules());
      service.hatchOrAdoptPet(CHAR_A, PET_A_WOLF, WOLF_ID);
      service.hatchOrAdoptPet(CHAR_B, PET_B_WOLF, WOLF_ID);
      service.hatchOrAdoptPet(CHAR_UNMAPPED, 930099L, WOLF_ID);

      exec(
          db,
          "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count)"
              + " VALUES ("
              + CHAR_A
              + ", 0, '"
              + WOLF_ID
              + "', 0, 0)");

      try (Connection conn = db.open()) {
        require(
            PetAndServantLifecycleService.isPetInExpeditionInTx(conn, CHAR_A, WOLF_ID, PET_A_WOLF),
            "无 account_id 列时 owner 维度应正常命中");
        require(
            !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, CHAR_B, WOLF_ID, PET_B_WOLF),
            "无 account_id 列时应优雅回退 owner 校验且不抛 SQL 异常");
        require(
            !PetAndServantLifecycleService.isPetInExpeditionInTx(
                conn, CHAR_UNMAPPED, WOLF_ID, 930099L),
            "无 game_character 映射角色应优雅回退不抛 SQL 异常");
      }
      require(
          service.listPetProjections(CHAR_A).get(0).onExpedition(),
          "无 account_id 列时 listPetProjections 对 owner 返回 true");
      require(
          !service.listPetProjections(CHAR_UNMAPPED).get(0).onExpedition(),
          "无 game_character 映射角色 listPetProjections 不抛 SQL 异常");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void seedBaseTables(Database db, boolean withAccountIdColumn) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
            + "gold INTEGER NOT NULL DEFAULT 50000, dia INTEGER NOT NULL DEFAULT 0,"
            + "delete_at TEXT)");
    exec(
        db,
        "INSERT INTO game_character(id, account_id, name) VALUES "
            + "("
            + CHAR_A
            + ", "
            + ACC_SHARED
            + ", 'CharA'),"
            + "("
            + CHAR_B
            + ", "
            + ACC_SHARED
            + ", 'CharB'),"
            + "("
            + CHAR_C
            + ", "
            + ACC_OTHER
            + ", 'CharC')");
    exec(
        db,
        "CREATE TABLE p4_account_collection("
            + "account_id INTEGER NOT NULL, collection_id TEXT NOT NULL, category TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
            + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
            + "tab INTEGER NOT NULL DEFAULT 8, expire_time TEXT DEFAULT '')");
    String accountCol = withAccountIdColumn ? ", account_id INTEGER NOT NULL DEFAULT 0" : "";
    exec(
        db,
        "CREATE TABLE p9_explore_pet_binding("
            + "owner INTEGER NOT NULL, slot INTEGER NOT NULL, pet_id TEXT NOT NULL,"
            + "pet_serial INTEGER NOT NULL, repeat_count INTEGER NOT NULL DEFAULT 0"
            + accountCol
            + ", PRIMARY KEY(owner, slot))");
  }

  private static void seedPetsAndMaterialsForAccountTest(
      Database db, PetAndServantLifecycleService service) throws Exception {
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id, collection_id, category) VALUES "
            + "("
            + ACC_SHARED
            + ", '"
            + WOLF_ID
            + "', 'PET'),"
            + "("
            + ACC_OTHER
            + ", '"
            + WOLF_ID
            + "', 'PET')");
    service.hatchOrAdoptPet(CHAR_A, PET_A_WOLF, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
    service.hatchOrAdoptPet(CHAR_B, PET_B_WOLF, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
    service.addExperience(CHAR_B, PET_B_WOLF, 150L);
    service.hatchOrAdoptPet(CHAR_C, PET_C_WOLF, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
    for (long cid : new long[] {CHAR_B, CHAR_C}) {
      exec(
          db,
          "INSERT INTO character_inventory(character_id, slot_index, item_id, stack_count, equipped, tab)"
              + " VALUES ("
              + cid
              + ", 1, '"
              + EVOLVE_STONE
              + "', 5, 0, "
              + PetAndServantLifecycleService.PET_MATERIAL_TAB
              + "), ("
              + cid
              + ", 2, '"
              + SHAPE_STONE
              + "', 5, 0, "
              + PetAndServantLifecycleService.PET_MATERIAL_TAB
              + ")");
    }
  }

  private static LifecycleRules testRules() {
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        80,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_STONE, 1, 500L)),
        new TransformRules(
            "Pet_Talent_Stone", 1, 300L,
            SHAPE_STONE, 1, 200L,
            "Pet_Restore_Stone", 1, 100L,
            "Pet_Reroll_Stone", 1, 250L,
            50, 150));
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
