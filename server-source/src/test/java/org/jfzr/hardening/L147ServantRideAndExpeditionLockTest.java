/* 【模块职责】回归验证 L147 随从骑乘存活/授权复检（含只读零写与写事务清理）及同账号跨角色图鉴远征锁。
 * 【上游入口与下游输出】在隔离临时 SQLite 库上调用 PetAndServantLifecycleService 读写入口与只读连接，校验骑乘态归零与远征互斥。
 * 【线程模型与不变量】每组用例独占临时库并在 finally 清理 WAL/SHM；只读与非事务查询严禁写盘，写事务上下文自动清理失效骑乘态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 getServantRideStateInTx、getMountStatusInTx 或 isPetInExpedition 后运行本测试。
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
import org.jfzr.feature.WriteTxn;

public final class L147ServantRideAndExpeditionLockTest {
  private static final long ACCOUNT_A = 9001L;
  private static final long ACCOUNT_B = 9002L;
  private static final long CHAR_A1 = 4101L;
  private static final long CHAR_A2 = 4102L;
  private static final long CHAR_B1 = 4103L;
  private static final long PET_A2_WOLF = 930001L;
  private static final long PET_A2_FOX = 930002L;
  private static final long PET_B1_WOLF = 930003L;
  private static final long TIMED_SERVANT_SERIAL = 780001L;
  private static final long DELETED_PET_SERIAL = 780002L;
  private static final String WOLF_ID = "Pet_Wolf_Alpha";
  private static final String FOX_ID = "Pet_Fox_Beta";
  private static final String TIMED_SERVANT_ID = "Servant_Timed_Steed";
  private static final String EVOLVE_STONE = "Pet_Evolve_Stone_T1";
  private static final String TALENT_STONE = "Pet_Talent_Transfer_Stone";
  private static final String SHAPE_STONE = "Pet_Shape_Change_Stone";
  private static final String RESTORE_STONE = "Pet_Shape_Restore_Stone";
  private static final String REROLL_STONE = "Pet_Stat_Reroll_Stone";
  private static int assertions;

  private L147ServantRideAndExpeditionLockTest() {}

  public static void main(String[] args) throws Exception {
    verifyTimedServantExpiryAndReadOnlySafety();
    verifyDeletedPetRideInvalidationAndCleanup();
    verifySameAccountCrossCharacterExpeditionLock();
    verifyLegacySchemaWithoutAccountIdFallback();
    System.out.println("L147ServantRideAndExpeditionLockTest PASS assertions=" + assertions);
  }

  private static void verifyTimedServantExpiryAndReadOnlySafety() throws Exception {
    Path dbPath = Files.createTempFile("l147-servant-expiry-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, true);
      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, testRules());
      PetAndServantLifecycleService.ensureSchema(db);
      exec(
          db,
          "INSERT INTO p4_account_collection(account_id, collection_id, category) VALUES "
              + "(" + ACCOUNT_A + ", '" + TIMED_SERVANT_ID + "', 'SERVANT')");
      exec(
          db,
          "INSERT INTO character_inventory("
              + "character_id, item_id, stack_count, equipped, tab, slot_index,"
              + " item_serial, item_serial_hi, expire_time) VALUES ("
              + CHAR_A1 + ", '" + TIMED_SERVANT_ID + "', 1, 0, 6, 1, "
              + TIMED_SERVANT_SERIAL + ", 0, datetime('now', '+60 seconds'))");

      ServantRideState mounted =
          lifecycle.mountServant(CHAR_A1, TIMED_SERVANT_ID, TIMED_SERVANT_SERIAL);
      require(mounted.riding(), "有效限时随从应允许骑乘");
      require(lifecycle.getMountStatus(CHAR_A1, 0).ridingServant(), "过期前 getMountStatus 应为 true");

      // 令限时随从过期 1 秒
      exec(
          db,
          "UPDATE character_inventory SET expire_time = datetime('now', '-1 seconds')"
              + " WHERE character_id = " + CHAR_A1 + " AND item_serial = " + TIMED_SERVANT_SERIAL);

      verifyReadOnlyAndLockedQueriesDoNotWrite(dbPath, db, lifecycle, CHAR_A1);
      verifyWriteTxCleansUpStaleRide(db, lifecycle, CHAR_A1);
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyReadOnlyAndLockedQueriesDoNotWrite(
      Path dbPath, Database db, PetAndServantLifecycleService lifecycle, long charId)
      throws Exception {
    String roUrl = "jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro";
    try (Connection roConn = DriverManager.getConnection(roUrl)) {
      Optional<ServantRideState> roState = lifecycle.getServantRideStateInTx(roConn, charId);
      require(roState.isPresent() && !roState.get().riding(), "只读连接过期 1 秒后应返回 riding=false");
      MountStatus roMount = lifecycle.getMountStatusInTx(roConn, charId, 0);
      require(!roMount.ridingServant(), "只读连接 getMountStatusInTx 过期后应返回 ridingServant=false");
    }
    require(readRawRidingFlag(db, charId) == 1, "只读连接查询不得修改 p19_servant_ride_state");

    try (Connection lockConn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      try (Statement st = lockConn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
      }
      try {
        MountStatus nonTxMount = lifecycle.getMountStatus(charId, 0);
        require(!nonTxMount.ridingServant(), "写锁占用期间非事务 getMountStatus 应无阻塞返回 false");
        Optional<ServantRideState> nonTxState = lifecycle.getServantRideState(charId);
        require(nonTxState.isPresent() && !nonTxState.get().riding(), "非事务 getServantRideState 应返回 false");
      } finally {
        try (Statement st = lockConn.createStatement()) {
          st.execute("ROLLBACK");
        }
      }
    }
    require(readRawRidingFlag(db, charId) == 1, "非事务查询不得写入清理 p19_servant_ride_state");
  }

  private static void verifyWriteTxCleansUpStaleRide(
      Database db, PetAndServantLifecycleService lifecycle, long charId) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      MountStatus txMount = lifecycle.getMountStatusInTx(conn, charId, 0);
      require(!txMount.ridingServant(), "WriteTxn 内过期随从应返回 ridingServant=false");
      tx.commit();
    }
    require(readRawRidingFlag(db, charId) == 0, "WriteTxn 内查询应清理 p19_servant_ride_state.riding=0");
  }

  private static void verifyDeletedPetRideInvalidationAndCleanup() throws Exception {
    Path dbPath = Files.createTempFile("l147-deleted-ride-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, true);
      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, testRules());
      PetAndServantLifecycleService.ensureSchema(db);
      lifecycle.hatchOrAdoptPet(CHAR_A1, DELETED_PET_SERIAL, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
      exec(
          db,
          "INSERT INTO character_inventory("
              + "character_id, item_id, stack_count, equipped, tab, slot_index,"
              + " item_serial, item_serial_hi, expire_time) VALUES ("
              + CHAR_A1 + ", '" + WOLF_ID + "', 1, 0, 6, 2, "
              + DELETED_PET_SERIAL + ", 0, '')");
      exec(
          db,
          "INSERT INTO p19_pet_inventory_link(pet_serial, character_id, created_at) VALUES ("
              + DELETED_PET_SERIAL + ", " + CHAR_A1 + ", 1700000000)");

      lifecycle.mountServant(CHAR_A1, WOLF_ID, DELETED_PET_SERIAL);
      require(lifecycle.getMountStatus(CHAR_A1, 0).ridingServant(), "删除前骑乘态应为 true");

      // 直接删除背包记录模拟过期清理或销毁
      exec(
          db,
          "DELETE FROM character_inventory WHERE character_id = "
              + CHAR_A1 + " AND item_serial = " + DELETED_PET_SERIAL);

      require(!lifecycle.getMountStatus(CHAR_A1, 0).ridingServant(), "删除背包记录后应返回 ridingServant=false");
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try {
          Optional<ServantRideState> state = lifecycle.getServantRideStateInTx(conn, CHAR_A1);
          require(state.isPresent() && !state.get().riding(), "setAutoCommit(false) 写事务应返回 riding=false");
          conn.commit();
        } finally {
          conn.setAutoCommit(true);
        }
      }
      require(readRawRidingFlag(db, CHAR_A1) == 0, "setAutoCommit(false) 写事务应落库清理 riding=0");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifySameAccountCrossCharacterExpeditionLock() throws Exception {
    Path dbPath = Files.createTempFile("l147-account-exp-lock-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, true);
      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, testRules());
      PetAndServantLifecycleService.ensureSchema(db);
      seedPetsForAccountLock(db, lifecycle);

      // 同账号角色 A1 派驻图鉴宠物 WOLF_ID 远征（pet_serial=0, account_id=ACCOUNT_A）
      exec(
          db,
          "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count, account_id)"
              + " VALUES (" + CHAR_A1 + ", 0, '" + WOLF_ID + "', 0, 0, " + ACCOUNT_A + ")");

      assertSameAccountCharA2Blocked(db, lifecycle);
      assertUnrelatedPetAndOtherAccountAllowed(db, lifecycle);

      // 解绑远征后角色 A2 恢复可骑乘与可改造
      exec(db, "DELETE FROM p9_explore_pet_binding WHERE owner = " + CHAR_A1);
      ServantRideState rideAfter = lifecycle.mountServant(CHAR_A2, WOLF_ID, PET_A2_WOLF);
      require(rideAfter.riding(), "远征解绑后同账号角色 A2 应可骑乘");
      lifecycle.dismountServant(CHAR_A2);
      lifecycle.changePetShape(CHAR_A2, PET_A2_WOLF, "Shape_Wolf_Unlocked");
      require(
          "Shape_Wolf_Unlocked".equals(lifecycle.getPet(CHAR_A2, PET_A2_WOLF).orElseThrow().shapeId()),
          "远征解绑后同账号角色 A2 应可改造");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void seedPetsForAccountLock(Database db, PetAndServantLifecycleService lifecycle)
      throws Exception {
    lifecycle.hatchOrAdoptPet(CHAR_A2, PET_A2_WOLF, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
    lifecycle.addExperience(CHAR_A2, PET_A2_WOLF, 150L);
    lifecycle.setPetTalent(CHAR_A2, PET_A2_WOLF, "Talent_Crit");
    lifecycle.hatchOrAdoptPet(CHAR_A2, PET_A2_FOX, FOX_ID, 80, 100, "Shape_Fox_Orig");
    lifecycle.hatchOrAdoptPet(CHAR_B1, PET_B1_WOLF, WOLF_ID, 80, 100, "Shape_Wolf_Orig");
    lifecycle.addExperience(CHAR_B1, PET_B1_WOLF, 150L);
    exec(
        db,
        "INSERT INTO p4_account_collection(account_id, collection_id, category) VALUES "
            + "(" + ACCOUNT_A + ", '" + WOLF_ID + "', 'PET'),"
            + "(" + ACCOUNT_B + ", '" + WOLF_ID + "', 'PET')");
    seedMaterials(db, CHAR_A2);
    seedMaterials(db, CHAR_B1);
  }

  private static void assertSameAccountCharA2Blocked(
      Database db, PetAndServantLifecycleService lifecycle) throws Exception {
    try (Connection conn = db.open()) {
      require(
          PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_A2_WOLF),
          "二参 isPetInExpeditionInTx 应识别同账号远征绑定");
      require(
          PetAndServantLifecycleService.isPetInExpeditionInTx(conn, CHAR_A2, WOLF_ID, 0L),
          "四参 isPetInExpeditionInTx 应识别同账号图鉴远征绑定");
      PetProjection proj = lifecycle.queryPetProjectionInTx(conn, CHAR_A2, PET_A2_WOLF).orElseThrow();
      require(proj.onExpedition(), "queryPetProjectionInTx 应标记同账号远征宠物为 onExpedition=true");
      List<PetProjection> list = lifecycle.listPetProjectionsInTx(conn, CHAR_A2);
      boolean wolfFlagged =
          list.stream().anyMatch(p -> p.petSerial() == PET_A2_WOLF && p.onExpedition());
      require(wolfFlagged, "listPetProjectionsInTx 应标记同账号远征宠物为 onExpedition=true");
    }
    require(!lifecycle.canDispatchToExpedition(CHAR_A2, PET_A2_WOLF), "同账号角色 A2 不可重复派驻远征");
    expectReason(
        () -> lifecycle.mountServant(CHAR_A2, WOLF_ID, PET_A2_WOLF),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 A2 骑乘远征中实体宠物应被拒");
    expectReason(
        () -> lifecycle.mountServant(CHAR_A2, WOLF_ID, 999888L),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 A2 骑乘远征中图鉴宠物应被拒");
    expectReason(
        () -> lifecycle.setSummoned(CHAR_A2, PET_A2_WOLF, true),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 A2 出战远征中宠物应被拒");
    expectReason(
        () -> lifecycle.evolvePet(CHAR_A2, PET_A2_WOLF, "Shape_Wolf_Evolved"),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 A2 进化远征中宠物应被拒");
    expectReason(
        () -> lifecycle.changePetShape(CHAR_A2, PET_A2_WOLF, "Shape_Wolf_New"),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 A2 变身远征中宠物应被拒");
    expectReason(
        () -> lifecycle.transferPetTalent(CHAR_A2, PET_A2_WOLF, PET_A2_FOX),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 A2 转移远征中宠物天赋应被拒");
    expectReason(
        () -> lifecycle.changePetStatusPercentage(CHAR_A2, PET_A2_WOLF, 120),
        Reason.PET_ON_EXPEDITION,
        "同账号角色 A2 洗练远征中宠物属性应被拒");
  }

  private static void assertUnrelatedPetAndOtherAccountAllowed(
      Database db, PetAndServantLifecycleService lifecycle) throws Exception {
    try (Connection conn = db.open()) {
      require(
          !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_A2_FOX),
          "同账号无关宠物不应被误锁");
      require(
          !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, PET_B1_WOLF),
          "不同账号同名宠物不应被误锁");
    }
    ServantRideState foxRide = lifecycle.mountServant(CHAR_A2, FOX_ID, PET_A2_FOX);
    require(foxRide.riding(), "同账号角色 A2 应可骑乘无关宠物");
    lifecycle.dismountServant(CHAR_A2);

    ServantRideState otherAccountRide = lifecycle.mountServant(CHAR_B1, WOLF_ID, PET_B1_WOLF);
    require(otherAccountRide.riding(), "不同账号角色 B1 应可骑乘同名宠物");
    lifecycle.dismountServant(CHAR_B1);
  }

  private static void verifyLegacySchemaWithoutAccountIdFallback() throws Exception {
    Path dbPath = Files.createTempFile("l147-legacy-exp-", ".db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseTables(db, false);
      PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, testRules());
      PetAndServantLifecycleService.ensureSchema(db);
      exec(
          db,
          "INSERT INTO p9_explore_pet_binding(owner, slot, pet_id, pet_serial, repeat_count)"
              + " VALUES (" + CHAR_A1 + ", 0, '" + WOLF_ID + "', 0, 0)");

      try (Connection conn = db.open()) {
        require(
            PetAndServantLifecycleService.isPetInExpeditionInTx(conn, CHAR_A1, WOLF_ID, 0L),
            "旧表缺少 account_id 时仍应按 owner 命中");
        require(
            !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, CHAR_A2, WOLF_ID, 0L),
            "旧表缺少 account_id 时优雅回退到 owner 维度且不抛异常");
        require(
            !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, 99999L, WOLF_ID, 0L),
            "无 game_character 映射角色应优雅回退不抛异常");
      }
      require(lifecycle.listPetProjections(CHAR_A2).isEmpty(), "旧表投影查询无异常");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static LifecycleRules testRules() {
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        80,
        1,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_STONE, 1, 500L)),
        new TransformRules(
            TALENT_STONE, 1, 300L,
            SHAPE_STONE, 1, 200L,
            RESTORE_STONE, 1, 100L,
            REROLL_STONE, 1, 250L,
            50, 150));
  }

  private static void seedBaseTables(Database db, boolean withAccountIdColumn) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
              + "gold INTEGER NOT NULL DEFAULT 50000, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, gold) VALUES "
              + "(" + CHAR_A1 + ", " + ACCOUNT_A + ", 'CharA1', 50000),"
              + "(" + CHAR_A2 + ", " + ACCOUNT_A + ", 'CharA2', 50000),"
              + "(" + CHAR_B1 + ", " + ACCOUNT_B + ", 'CharB1', 50000)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 8,"
              + "slot_index INTEGER NOT NULL DEFAULT 0, item_serial INTEGER DEFAULT 0,"
              + "item_serial_hi INTEGER DEFAULT 0, expire_time TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE p4_account_collection ("
              + "account_id INTEGER NOT NULL, collection_id TEXT NOT NULL, category TEXT NOT NULL)");
      String accountCol = withAccountIdColumn ? ", account_id INTEGER NOT NULL DEFAULT 0" : "";
      st.execute(
          "CREATE TABLE p9_explore_pet_binding ("
              + "owner INTEGER NOT NULL, slot INTEGER NOT NULL, pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL, repeat_count INTEGER NOT NULL DEFAULT 0"
              + accountCol
              + ", PRIMARY KEY(owner, slot))");
    }
  }

  private static void seedMaterials(Database db, long charId) throws Exception {
    String[] items = {EVOLVE_STONE, TALENT_STONE, SHAPE_STONE, RESTORE_STONE, REROLL_STONE};
    for (int i = 0; i < items.length; i++) {
      exec(
          db,
          "INSERT INTO character_inventory("
              + "character_id, item_id, stack_count, equipped, tab, slot_index) VALUES ("
              + charId + ", '" + items[i] + "', 5, 0, "
              + PetAndServantLifecycleService.PET_MATERIAL_TAB + ", " + (10 + i) + ")");
    }
  }

  private static int readRawRidingFlag(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT riding FROM p19_servant_ride_state WHERE character_id = ?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void expectReason(Runnable action, Reason expected, String msg) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      require(ex.reason() == expected, msg + " (actual=" + ex.reason() + ")");
      return;
    }
    throw new AssertionError("Expected LifecycleException(" + expected + "): " + msg);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }
}
