// 【模块职责】回归验证城镇坐骑与随从乘骑双向互斥、单表持有权查询、restoreRideState 只读优先及外键建表委托。
// 【上游入口与下游输出】在隔离临时 SQLite 库中调用 VehicleValidationService、PetAndServantLifecycleService 与 PermanentVehicleCollection。
// 【线程模型与不变量】并发写锁由独立连接持有 BEGIN IMMEDIATE；只读路径零写锁零建表；失败回滚绝不污染对方乘骑表；删号级联无孤儿行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 VehicleRideStore、VehicleValidationService 或 PetAndServantLifecycleService 后运行 org.jfzr.hardening.L148VehicleServantMutexAndRestoreTest。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.PermanentVehicleCollection;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.MountStatus;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.ServantAuthorizer;
import org.jfzr.feature.PetAndServantLifecycleService.ServantRideState;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.feature.VehicleValidationService.RideOutcome;
import org.jfzr.protocol.OpcodeHash;

public final class L148VehicleServantMutexAndRestoreTest {
  private static final long ACCOUNT_ID = 1001L;
  private static final long CHAR_ID = 2001L;
  private static final int PLAYER_SERIAL = 3001;
  private static final String BIKE_ID = "Vehicle_L148_Bike";
  private static final String TIMED_ID = "Vehicle_L148_Timed";
  private static final String UNOWNED_ID = "Vehicle_L148_Unowned";
  private static final String SERVANT_ID = "Servant_L148_Griffin";
  private static final long SERVANT_SERIAL = 800001L;
  private static final long EXPEDITION_PET_SERIAL = 800002L;
  private static final long BASE_EPOCH = 1_760_000_000L;
  private static final Clock BASE_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH), ZoneOffset.UTC);
  private static final ServantAuthorizer ALLOW_SERVANT =
      (conn, cid, sid, serial) ->
          cid == CHAR_ID && SERVANT_ID.equals(sid) && serial == SERVANT_SERIAL;

  private static int assertions;

  private L148VehicleServantMutexAndRestoreTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l148-vehicle-servant-mutex-");
    try {
      verifyBidirectionalMutexAndFailureNonPollution(root);
      verifyMissingPeerTableNoDdl(root);
      verifyGetMountStatusSingleTableOwnership(root);
      verifyRestoreRideStateReadonlyAndOnDemandWrite(root);
      verifyVehicleEnsureSchemaAuthoritativeFkCascade(root);
      System.out.println("L148VehicleServantMutexAndRestoreTest PASS assertions=" + assertions);
    } finally {
      deleteRecursively(root);
    }
  }

  private static void verifyBidirectionalMutexAndFailureNonPollution(Path root) throws Exception {
    Path dbPath = root.resolve("mutex.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    int unownedHash = (int) OpcodeHash.hash(UNOWNED_ID);
    try (Database db = new Database(dbPath.toString())) {
      seedBaseAccountAndVehicle(db, true);
      PetAndServantLifecycleService.ensureSchema(db);
      seedExpeditionBinding(db, CHAR_ID, EXPEDITION_PET_SERIAL);
      PetAndServantLifecycleService service =
          new PetAndServantLifecycleService(db, LifecycleRules.defaultRules(), BASE_CLOCK, ALLOW_SERVANT);

      RideOutcome mount1 =
          VehicleValidationService.validateAndBuild(db, CHAR_ID, PLAYER_SERIAL, bikeHash, true, true, BASE_CLOCK);
      check(mount1.allowed() && mount1.vehicleHash() == bikeHash, "首次上马城镇坐骑成功");
      check(("1:" + bikeHash + ":" + BIKE_ID).equals(readVehicleRide(db, CHAR_ID)), "坐骑表 mounted=1");

      // 骑乘城镇坐骑期间：未授权随从 / 远征中随从上马失败，绝不污染城镇坐骑表
      expectLifecycleFailure(
          () -> service.mountServant(CHAR_ID, "Servant_Unauthorized", 999999L),
          Reason.SERVANT_NOT_AUTHORIZED,
          "未授权随从上马应被拒绝");
      check(("1:" + bikeHash + ":" + BIKE_ID).equals(readVehicleRide(db, CHAR_ID)), "未授权随从失败不污染坐骑表");

      expectLifecycleFailure(
          () -> service.mountServant(CHAR_ID, "Pet_Expedition", EXPEDITION_PET_SERIAL),
          Reason.PET_ON_EXPEDITION,
          "远征中随从上马应被拒绝");
      check(("1:" + bikeHash + ":" + BIKE_ID).equals(readVehicleRide(db, CHAR_ID)), "远征随从失败不污染坐骑表");

      // 合法骑乘随从 -> 原子清除城镇坐骑表
      ServantRideState servantRide = service.mountServant(CHAR_ID, SERVANT_ID, SERVANT_SERIAL);
      check(servantRide.riding(), "随从上马返回 riding=true");
      check(readServantRiding(db, CHAR_ID) == 1, "p19_servant_ride_state.riding=1");
      check("0:0:".equals(readVehicleRide(db, CHAR_ID)), "随从上马后 p14_vehicle_ride_state 清零");

      // 骑乘随从期间：未持有 / 非主城 / 死亡态上马坐骑失败，绝不污染随从表
      RideOutcome notOwned =
          VehicleValidationService.validateAndBuild(db, CHAR_ID, PLAYER_SERIAL, unownedHash, true, true, BASE_CLOCK);
      check(!notOwned.allowed() && notOwned.result() == VehicleValidationService.RESULT_NOT_OWNED, "未持有坐骑被拒");
      check(readServantRiding(db, CHAR_ID) == 1, "未持有坐骑失败不污染随从表");

      RideOutcome badScene =
          VehicleValidationService.validateAndBuild(db, CHAR_ID, PLAYER_SERIAL, bikeHash, false, true, BASE_CLOCK);
      check(!badScene.allowed() && badScene.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN, "非主城被拒");
      check(readServantRiding(db, CHAR_ID) == 1, "非主城失败不污染随从表");

      RideOutcome dead =
          VehicleValidationService.validateAndBuild(db, CHAR_ID, PLAYER_SERIAL, bikeHash, true, false, BASE_CLOCK);
      check(!dead.allowed() && dead.result() == VehicleValidationService.RESULT_PLAYER_DEAD, "死亡态被拒");
      check(readServantRiding(db, CHAR_ID) == 1, "死亡态失败不污染随从表");

      // 反向再次上马城镇坐骑 -> 原子清除随从表
      RideOutcome mount2 =
          VehicleValidationService.validateAndBuild(db, CHAR_ID, PLAYER_SERIAL, bikeHash, true, true, BASE_CLOCK);
      check(mount2.allowed() && mount2.vehicleHash() == bikeHash, "反向重新上马城镇坐骑成功");
      check(("1:" + bikeHash + ":" + BIKE_ID).equals(readVehicleRide(db, CHAR_ID)), "反向重上马 mounted=1");
      check(readServantRiding(db, CHAR_ID) == 0, "反向重上马后 p19_servant_ride_state.riding=0");
    }
  }

  private static void verifyMissingPeerTableNoDdl(Path root) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    Path vehicleOnlyPath = root.resolve("vehicle-only.db");
    try (Database db = new Database(vehicleOnlyPath.toString())) {
      seedBaseAccountAndVehicle(db, true);
      RideOutcome mounted =
          VehicleValidationService.validateAndBuild(db, CHAR_ID, PLAYER_SERIAL, bikeHash, true, true, BASE_CLOCK);
      check(mounted.allowed() && mounted.vehicleHash() == bikeHash, "缺 p19 表时坐骑上马成功");
      check(!hasTable(db, "p19_servant_ride_state"), "缺 p19 表上马坐骑不得创建 p19_servant_ride_state");
    }

    Path servantOnlyPath = root.resolve("servant-only.db");
    try (Database db = new Database(servantOnlyPath.toString())) {
      PetAndServantLifecycleService.ensureSchema(db);
      PetAndServantLifecycleService service =
          new PetAndServantLifecycleService(db, LifecycleRules.defaultRules(), BASE_CLOCK, ALLOW_SERVANT);
      ServantRideState mounted = service.mountServant(CHAR_ID, SERVANT_ID, SERVANT_SERIAL);
      check(mounted.riding(), "缺 p14 表时随从上马成功");
      check(!hasTable(db, "p14_vehicle_ride_state"), "缺 p14 表上马随从不得创建 p14_vehicle_ride_state");
    }
  }

  private static void verifyGetMountStatusSingleTableOwnership(Path root) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    Path permOnlyPath = root.resolve("perm-only.db");
    try (Database db = new Database(permOnlyPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY)");
        st.execute("INSERT INTO account(id) VALUES (" + ACCOUNT_ID + ")");
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
        st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES (" + CHAR_ID + ", " + ACCOUNT_ID + ", NULL)");
        PermanentVehicleCollection.ensurePermanentVehicleTable(conn);
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (" + ACCOUNT_ID + ", '" + BIKE_ID + "', 71481)");
        PetAndServantLifecycleService service =
            new PetAndServantLifecycleService(db, LifecycleRules.defaultRules(), BASE_CLOCK, ALLOW_SERVANT);
        MountStatus status = service.getMountStatusInTx(conn, CHAR_ID, bikeHash);
        check(!hasTable(conn, "p14_character_vehicle"), "单永久表库不含 p14_character_vehicle");
        check(status.townVehicleOwned(), "仅含 p14_permanent_vehicle 时 getMountStatusInTx 返回 townVehicleOwned=true");
      }
    }

    Path collectionOnlyPath = root.resolve("collection-only.db");
    try (Database db = new Database(collectionOnlyPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
        st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES (" + CHAR_ID + ", " + ACCOUNT_ID + ", NULL)");
        st.execute(
            "CREATE TABLE p4_account_collection ("
                + "account_id INTEGER NOT NULL, category TEXT NOT NULL, collection_id TEXT NOT NULL)");
        st.execute(
            "INSERT INTO p4_account_collection(account_id, category, collection_id) "
                + "VALUES (" + ACCOUNT_ID + ", 'VEHICLE', '" + BIKE_ID + "')");
        PetAndServantLifecycleService service =
            new PetAndServantLifecycleService(db, LifecycleRules.defaultRules(), BASE_CLOCK, ALLOW_SERVANT);
        MountStatus status = service.getMountStatusInTx(conn, CHAR_ID, bikeHash);
        check(!hasTable(conn, "p14_permanent_vehicle") && !hasTable(conn, "p14_character_vehicle"), "仅含收藏表时无 p14 持有表");
        check(status.townVehicleOwned(), "仅含 p4_account_collection 时 getMountStatusInTx 返回 townVehicleOwned=true");
      }
    }
  }

  private static void verifyRestoreRideStateReadonlyAndOnDemandWrite(Path root) throws Exception {
    verifyEmptyDbRestoreUnderLock(root.resolve("restore-empty.db"));
    verifyTimedVehicleRestoreUnderLockAndExpiry(root.resolve("restore-timed.db"));
    verifyPvpRestoreAutoDismountWithoutExtraDdl(root.resolve("restore-pvp.db"));
  }

  private static void verifyEmptyDbRestoreUnderLock(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection lockConn = openLockConnection(dbPath)) {
        RideOutcome outcome =
            VehicleValidationService.restoreRideState(db, CHAR_ID, PLAYER_SERIAL, BASE_CLOCK);
        check(outcome.allowed() && outcome.vehicleHash() == 0, "空库持写锁 restoreRideState 返回未骑乘");
        rollbackQuietly(lockConn);
      }
      check(countP14Tables(db) == 0, "空库 restoreRideState 不得创建任何 p14_* 表");
    }
  }

  private static void verifyTimedVehicleRestoreUnderLockAndExpiry(Path dbPath) throws Exception {
    int timedHash = (int) OpcodeHash.hash(TIMED_ID);
    long unmountedChar = CHAR_ID + 1;
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
        st.execute("INSERT INTO game_character VALUES (" + CHAR_ID + ", " + ACCOUNT_ID + ", NULL)");
        st.execute("INSERT INTO game_character VALUES (" + unmountedChar + ", " + ACCOUNT_ID + ", NULL)");
        st.execute(
            "CREATE TABLE p14_vehicle_ride_state ("
                + "character_id INTEGER PRIMARY KEY, vehicle_hash INTEGER NOT NULL,"
                + " vehicle_id TEXT NOT NULL, mounted INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE p14_character_vehicle ("
                + "character_id INTEGER NOT NULL, vehicle_id TEXT NOT NULL,"
                + " expire_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (character_id, vehicle_id))");
        st.execute(
            "INSERT INTO p14_character_vehicle VALUES ("
                + CHAR_ID + ", '" + TIMED_ID + "', " + (BASE_EPOCH + 60) + ")");
        st.execute(
            "INSERT INTO p14_vehicle_ride_state VALUES ("
                + CHAR_ID + ", " + timedHash + ", '" + TIMED_ID + "', 1, " + BASE_EPOCH + ")");
        st.execute(
            "INSERT INTO p14_vehicle_ride_state VALUES ("
                + unmountedChar + ", 0, '', 0, " + BASE_EPOCH + ")");
      }

      try (Connection lockConn = openLockConnection(dbPath)) {
        RideOutcome unmounted =
            VehicleValidationService.restoreRideState(db, unmountedChar, PLAYER_SERIAL + 1, BASE_CLOCK);
        check(unmounted.allowed() && unmounted.vehicleHash() == 0, "未骑乘持写锁 restoreRideState 返回未骑乘");
        RideOutcome validMounted =
            VehicleValidationService.restoreRideState(db, CHAR_ID, PLAYER_SERIAL, BASE_CLOCK);
        check(validMounted.allowed() && validMounted.vehicleHash() == timedHash, "有效骑乘持写锁 restoreRideState 只读放行");
        rollbackQuietly(lockConn);
      }

      Clock expiredClock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH + 120), ZoneOffset.UTC);
      RideOutcome expired =
          VehicleValidationService.restoreRideState(db, CHAR_ID, PLAYER_SERIAL, expiredClock);
      check(expired.allowed() && expired.vehicleHash() == 0, "限时坐骑过期后 restoreRideState 自动下马");
      check("0:0:".equals(readVehicleRide(db, CHAR_ID)), "过期自动下马持久化 mounted=0");
      check(!hasTable(db, "p14_permanent_vehicle"), "过期下马按需写事务不得补建 p14_permanent_vehicle");
    }
  }

  private static void verifyPvpRestoreAutoDismountWithoutExtraDdl(Path dbPath) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY)");
        st.execute("INSERT INTO account(id) VALUES (" + ACCOUNT_ID + ")");
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
        st.execute("INSERT INTO game_character VALUES (" + CHAR_ID + ", " + ACCOUNT_ID + ", NULL)");
        PermanentVehicleCollection.ensurePermanentVehicleTable(conn);
        st.execute(
            "INSERT INTO p14_permanent_vehicle VALUES (" + ACCOUNT_ID + ", '" + BIKE_ID + "', 71482)");
        st.execute(
            "CREATE TABLE p14_vehicle_ride_state ("
                + "character_id INTEGER PRIMARY KEY, vehicle_hash INTEGER NOT NULL,"
                + " vehicle_id TEXT NOT NULL, mounted INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
        st.execute(
            "INSERT INTO p14_vehicle_ride_state VALUES ("
                + CHAR_ID + ", " + bikeHash + ", '" + BIKE_ID + "', 1, " + BASE_EPOCH + ")");
        st.execute("CREATE TABLE pvp_room (room_serial INTEGER PRIMARY KEY, is_playing INTEGER NOT NULL, state TEXT)");
        st.execute("CREATE TABLE pvp_room_member (room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL)");
        st.execute("INSERT INTO pvp_room VALUES (9001, 1, 'PLAYING')");
        st.execute("INSERT INTO pvp_room_member VALUES (9001, " + CHAR_ID + ")");
      }

      RideOutcome dismounted =
          VehicleValidationService.restoreRideState(db, CHAR_ID, PLAYER_SERIAL, BASE_CLOCK);
      check(dismounted.allowed() && dismounted.vehicleHash() == 0, "活跃 PVP 房间中 restoreRideState 自动下马");
      check("0:0:".equals(readVehicleRide(db, CHAR_ID)), "活跃 PVP 自动下马持久化 mounted=0");
      check(!hasTable(db, "p14_character_vehicle"), "PVP 自动下马不得补建缺失的 p14_character_vehicle");
    }
  }

  private static void verifyVehicleEnsureSchemaAuthoritativeFkCascade(Path root) throws Exception {
    Path dbPath = root.resolve("fk-cascade.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        VehicleValidationService.ensureSchema(conn);
        check(
            PermanentVehicleCollection.hasAccountCascadeForeignKey(conn),
            "先调 VehicleValidationService.ensureSchema 必须具备 account ON DELETE CASCADE 外键");

        st.execute("INSERT INTO account(id, login, password_hash) VALUES (5001, 'l148_acc1', '')");
        st.execute("INSERT INTO account(id, login, password_hash) VALUES (5002, 'l148_acc2', '')");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (5001, '" + BIKE_ID + "', 81481)");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (5002, '" + BIKE_ID + "', 81482)");
        check(countPermanentVehicles(conn, 5001L) == 1L, "账号 5001 永久坐骑已写入");
        check(countPermanentVehicles(conn, 5002L) == 1L, "账号 5002 永久坐骑已写入");

        st.execute("DELETE FROM account WHERE id = 5001");
        check(countPermanentVehicles(conn, 5001L) == 0L, "删号后账号 5001 永久坐骑完整级联删除");
        check(countPermanentVehicles(conn, 5002L) == 1L, "删号不影响其他账号 5002 永久坐骑");
      }
    }
  }

  private static void seedBaseAccountAndVehicle(Database db, boolean grantBike) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account (id INTEGER PRIMARY KEY)");
      st.execute("INSERT OR IGNORE INTO account(id) VALUES (" + ACCOUNT_ID + ")");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id, account_id, delete_at) "
              + "VALUES (" + CHAR_ID + ", " + ACCOUNT_ID + ", NULL)");
      if (grantBike) {
        PermanentVehicleCollection.ensurePermanentVehicleTable(conn);
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (" + ACCOUNT_ID + ", '" + BIKE_ID + "', 61481)");
      }
    }
  }

  private static void seedExpeditionBinding(Database db, long characterId, long petSerial)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding ("
              + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL,"
              + " pet_serial INTEGER NOT NULL UNIQUE, PRIMARY KEY (character_id, slot))");
      st.execute(
          "INSERT INTO p9_explore_pet_binding(character_id, slot, pet_serial) "
              + "VALUES (" + characterId + ", 0, " + petSerial + ")");
    }
  }

  private static String readVehicleRide(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT mounted, vehicle_hash, vehicle_id FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "NONE";
        }
        return rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getString(3);
      }
    }
  }

  private static int readServantRiding(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT riding FROM p19_servant_ride_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long countPermanentVehicles(Connection conn, long accountId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT count(*) FROM p14_permanent_vehicle WHERE account_id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countP14Tables(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE 'p14_%'");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static boolean hasTable(Database db, String tableName) throws Exception {
    try (Connection conn = db.open()) {
      return hasTable(conn, tableName);
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Connection openLockConnection(Path dbPath) throws Exception {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
    }
    return conn;
  }

  private static void rollbackQuietly(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    }
  }

  private static void expectLifecycleFailure(Runnable action, Reason expected, String label) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      check(
          ex.reason() == expected,
          label + " expected=" + expected + " actual=" + ex.reason() + " msg=" + ex.getMessage());
      return;
    }
    throw new AssertionError("FAIL: " + label + " (expected LifecycleException " + expected + ")");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ex) {
                  throw new IllegalStateException("Failed to delete temp file: " + path, ex);
                }
              });
    } catch (Exception ex) {
      throw new IllegalStateException("Failed to clean temp directory: " + root, ex);
    }
  }
}
