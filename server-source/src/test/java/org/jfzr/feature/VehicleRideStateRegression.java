// 【职责】回归验证载具双维度持有校验、骑乘状态原子持久化、切图/重登恢复与城镇移速倍率查询闭环。
// 【上下游】在隔离 SQLite 库上调用 VehicleValidationService 全部公开接口并校验数据库持久化行与 0x1089 包体。
// 【线程模型与不变量】可注入时钟推进过期边界；拒绝请求严禁污染既有骑乘态；SQL 异常必须显式抛出不吞错。
// 【复核】编译后独立运行 org.jfzr.feature.VehicleRideStateRegression，并同步复跑 Phase8/Phase9 回归。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

public final class VehicleRideStateRegression {
  private static final class MutableClock extends Clock {
    private long epochSeconds;

    private MutableClock(long initialSeconds) {
      this.epochSeconds = initialSeconds;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(epochSeconds);
    }

    void advanceSeconds(long delta) {
      this.epochSeconds += delta;
    }
  }

  private static int assertions;

  private VehicleRideStateRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void checkPacket(
      Packet packet, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(packet != null && packet.opcode() == VehicleValidationService.OP_RIDE_VEHICLE, label + " opcode");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    int serial = (int) reader.u32();
    int hash = (int) reader.u32();
    check(reader.remaining() == 0, label + " exact 12-byte payload");
    check(result == expectedResult, label + " result");
    check(serial == expectedSerial, label + " serial");
    check(hash == expectedHash, label + " hash");
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection connection = db.open();
        var st = connection.createStatement()) {
      VehicleValidationService.ensureSchema(connection);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p4_account_collection (
            account_id INTEGER NOT NULL,
            category TEXT NOT NULL,
            collection_id TEXT NOT NULL,
            PRIMARY KEY (account_id, category, collection_id)
          )
          """);
      st.execute("INSERT INTO account(id, login, password_hash) VALUES (10, 'acc_one', '')");
      st.execute("INSERT INTO account(id, login, password_hash) VALUES (20, 'acc_two', '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (101, 10, 0, 'RiderA', 1, 60, 1000)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (102, 10, 1, 'RiderAlt', 2, 60, 1000)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (201, 20, 0, 'OtherAcc', 1, 60, 1000)");

      // Account 10 permanent vehicle and collection vehicle
      st.execute(
          "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
              + "VALUES (10, 'Vehicle_Account_Bike', 9001)");
      st.execute(
          "INSERT INTO p4_account_collection(account_id, category, collection_id) "
              + "VALUES (10, 'VEHICLE', 'Vehicle_Account_Hover')");
      // Character 101 permanent (expire_at=0), active timed (expire_at=2000), expired (expire_at=900)
      st.execute(
          "INSERT INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (101, 'Vehicle_Char_Perm', 0)");
      st.execute(
          "INSERT INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (101, 'Vehicle_Char_Timed', 2000)");
      st.execute(
          "INSERT INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (101, 'Vehicle_Char_Expired', 900)");
    }
  }

  private static String readPersistedState(Database db, long characterId) throws Exception {
    try (Connection connection = db.open();
        var ps =
            connection.prepareStatement(
                "SELECT mounted, vehicle_hash, vehicle_id FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "NONE";
        }
        return rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getString(3);
      }
    }
  }

  private static void verifyDualScopeOwnership(Database db, MutableClock clock) throws Exception {
    int accBikeHash = (int) OpcodeHash.hash("Vehicle_Account_Bike");
    int accHoverHash = (int) OpcodeHash.hash("Vehicle_Account_Hover");
    int charPermHash = (int) OpcodeHash.hash("Vehicle_Char_Perm");
    int charTimedHash = (int) OpcodeHash.hash("Vehicle_Char_Timed");
    int charExpiredHash = (int) OpcodeHash.hash("Vehicle_Char_Expired");
    int unownedHash = (int) OpcodeHash.hash("Vehicle_Not_Owned");

    check(VehicleValidationService.ownsVehicleHash(db, 101, accBikeHash, clock), "char 101 owns account permanent");
    check(VehicleValidationService.ownsVehicleHash(db, 102, accBikeHash, clock), "alt char 102 shares account permanent");
    check(VehicleValidationService.ownsVehicleHash(db, 102, accHoverHash, clock), "alt char 102 shares account collection");
    check(VehicleValidationService.ownsVehicleHash(db, 101, charPermHash, clock), "char 101 owns char permanent");
    check(!VehicleValidationService.ownsVehicleHash(db, 102, charPermHash, clock), "alt char 102 does NOT own char 101 vehicle");
    check(VehicleValidationService.ownsVehicleHash(db, 101, charTimedHash, clock), "char 101 owns active timed vehicle");
    check(!VehicleValidationService.ownsVehicleHash(db, 101, charExpiredHash, clock), "char 101 rejects expired vehicle");
    check(!VehicleValidationService.ownsVehicleHash(db, 201, accBikeHash, clock), "other account cannot use account 10 vehicle");
    check(!VehicleValidationService.ownsVehicleHash(db, 101, unownedHash, clock), "unowned vehicle rejected");

    try (Connection connection = db.open()) {
      Optional<String> resolved =
          VehicleValidationService.resolveOwnedVehicleId(connection, 101, charTimedHash, 1000L);
      check(resolved.equals(Optional.of("Vehicle_Char_Timed")), "resolveOwnedVehicleId returns canonical vehicle_id");
      Optional<String> expiredAtBoundary =
          VehicleValidationService.resolveOwnedVehicleId(connection, 101, charTimedHash, 2000L);
      check(expiredAtBoundary.isEmpty(), "expire_at boundary == now is treated as expired");
    }
  }

  private static void verifyMountPersistRestoreAndDismount(Database db, MutableClock clock)
      throws Exception {
    int accBikeHash = (int) OpcodeHash.hash("Vehicle_Account_Bike");
    int unownedHash = (int) OpcodeHash.hash("Vehicle_Not_Owned");
    int expiredHash = (int) OpcodeHash.hash("Vehicle_Char_Expired");

    // 1. Mount owned account vehicle -> persisted
    var mounted = VehicleValidationService.validateAndBuild(db, 101, 555, accBikeHash, clock);
    check(mounted.allowed() && mounted.vehicleHash() == accBikeHash, "mount owned vehicle");
    checkPacket(mounted.replyPacket(), VehicleValidationService.RESULT_OK, 555, accBikeHash, "mount packet");
    check(
        ("1:" + accBikeHash + ":Vehicle_Account_Bike").equals(readPersistedState(db, 101)),
        "mounted state persisted in SQLite");

    // 2. Unowned and expired mount attempts rejected without corrupting persisted ride state
    var deniedUnowned = VehicleValidationService.validateAndBuild(db, 101, 555, unownedHash, clock);
    check(!deniedUnowned.allowed() && deniedUnowned.result() == VehicleValidationService.RESULT_NOT_OWNED, "reject unowned");
    checkPacket(deniedUnowned.replyPacket(), VehicleValidationService.RESULT_NOT_OWNED, 555, 0, "reject unowned packet");

    var deniedExpired = VehicleValidationService.validateAndBuild(db, 101, 555, expiredHash, clock);
    check(!deniedExpired.allowed() && deniedExpired.result() == VehicleValidationService.RESULT_NOT_OWNED, "reject expired");
    check(
        ("1:" + accBikeHash + ":Vehicle_Account_Bike").equals(readPersistedState(db, 101)),
        "rejected mount attempts must not overwrite existing ride state");

    // 3. Relog / town scene switch restores mounted state with new playerSerial
    var restored = VehicleValidationService.restoreRideState(db, 101, 777, clock);
    check(restored.allowed() && restored.vehicleHash() == accBikeHash && restored.playerSerial() == 777, "restore mounted state");
    checkPacket(restored.replyPacket(), VehicleValidationService.RESULT_OK, 777, accBikeHash, "restore packet");

    // 4. Scene change to town preserves ride state; scene change to non-town dungeon clears it
    check(!VehicleValidationService.clearRideStateOnSceneChange(db, 101, true, clock), "town scene keeps mount");
    check(
        ("1:" + accBikeHash + ":Vehicle_Account_Bike").equals(readPersistedState(db, 101)),
        "town scene change preserves persisted state");
    check(VehicleValidationService.clearRideStateOnSceneChange(db, 101, false, clock), "dungeon scene clears mount");
    check("0:0:".equals(readPersistedState(db, 101)), "dungeon scene cleared persisted state");
    check(!VehicleValidationService.clearRideStateOnSceneChange(db, 101, false, clock), "already unmounted returns false");

    // 5. Explicit dismount (hash=0) clears persisted state
    VehicleValidationService.validateAndBuild(db, 101, 777, accBikeHash, clock);
    var dismount = VehicleValidationService.validateAndBuild(db, 101, 777, 0, clock);
    check(dismount.allowed() && dismount.vehicleHash() == 0, "explicit dismount succeeds");
    checkPacket(dismount.replyPacket(), VehicleValidationService.RESULT_OK, 777, 0, "dismount packet");
    check("0:0:".equals(readPersistedState(db, 101)), "explicit dismount persisted");
  }

  private static void verifyExpiryAutoDismountAndMoveSpeed(Database db, MutableClock clock)
      throws Exception {
    int timedHash = (int) OpcodeHash.hash("Vehicle_Char_Timed");
    Map<String, Float> staticMultipliers = Map.of("Vehicle_Char_Timed", 1.35f);

    // Unmounted -> 1.0f
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(db, 101)
            == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "unmounted move speed multiplier is 1.0f");

    // Mount timed character vehicle (expires at t=2000; current clock is t=1000)
    var mounted = VehicleValidationService.validateAndBuild(db, 101, 888, timedHash, clock);
    check(mounted.allowed(), "mount active timed character vehicle");

    // Without static config -> conservative fallback 1.0f
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(db, 101)
            == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "mounted without static XML multiplier returns conservative 1.0f");

    // With external static multiplier map -> returns configured multiplier
    check(
        Math.abs(
                VehicleValidationService.queryMoveSpeedMultiplier(db, 101, staticMultipliers, clock)
                    - 1.35f)
            < 1e-6f,
        "mounted with static multiplier map returns configured value");

    // Advance clock past expiry (t=1000 -> t=2500)
    clock.advanceSeconds(1500);

    // Move speed query sees expiry and returns 1.0f
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(db, 101, staticMultipliers, clock)
            == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "expired vehicle move speed query returns 1.0f");

    // restoreRideState detects expiry, atomically dismounts in DB, and returns unmounted outcome
    var restoredAfterExpiry = VehicleValidationService.restoreRideState(db, 101, 999, clock);
    check(restoredAfterExpiry.allowed() && restoredAfterExpiry.vehicleHash() == 0, "expired restore auto-dismounts");
    checkPacket(restoredAfterExpiry.replyPacket(), VehicleValidationService.RESULT_OK, 999, 0, "expired restore packet");
    check("0:0:".equals(readPersistedState(db, 101)), "expired restore persisted dismount state");

    // Mount account vehicle, revoke it from DB, and verify restoreRideState auto-dismounts
    int bikeHash = (int) OpcodeHash.hash("Vehicle_Account_Bike");
    var remount = VehicleValidationService.validateAndBuild(db, 101, 1001, bikeHash, clock);
    check(remount.allowed(), "mount account bike before revocation");
    try (Connection connection = db.open();
        var st = connection.createStatement()) {
      st.execute("DELETE FROM p14_permanent_vehicle WHERE account_id=10 AND vehicle_id='Vehicle_Account_Bike'");
    }
    var restoredAfterRevoke = VehicleValidationService.restoreRideState(db, 101, 1002, clock);
    check(restoredAfterRevoke.allowed() && restoredAfterRevoke.vehicleHash() == 0, "revoked restore auto-dismounts");
    checkPacket(restoredAfterRevoke.replyPacket(), VehicleValidationService.RESULT_OK, 1002, 0, "revoked restore packet");
    check("0:0:".equals(readPersistedState(db, 101)), "revoked restore persisted dismount state");
  }

  private static void verifyTownSceneChangeReclamation(Database db) throws Exception {
    MutableClock townClock = new MutableClock(4000L);
    int timedHash = (int) OpcodeHash.hash("Vehicle_Town_Timed");
    int permHash = (int) OpcodeHash.hash("Vehicle_Town_Perm");
    try (Connection connection = db.open();
        var st = connection.createStatement()) {
      st.execute(
          "INSERT INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (101, 'Vehicle_Town_Timed', 5000)");
      st.execute(
          "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
              + "VALUES (10, 'Vehicle_Town_Perm', 9002)");
    }

    // Active timed vehicle (t=4000 < expire_at=5000) is preserved on town scene change
    var mountTimed = VehicleValidationService.validateAndBuild(db, 101, 1101, timedHash, townClock);
    check(mountTimed.allowed(), "mount active timed vehicle for town scene check");
    check(
        !VehicleValidationService.clearRideStateOnSceneChange(db, 101, true, townClock),
        "active timed vehicle preserved on town scene change");
    check(
        ("1:" + timedHash + ":Vehicle_Town_Timed").equals(readPersistedState(db, 101)),
        "active timed vehicle persisted state unchanged");

    // Exact boundary (expire_at == now == 5000) is reclaimed atomically and idempotently
    townClock.advanceSeconds(1000L);
    check(
        VehicleValidationService.clearRideStateOnSceneChange(db, 101, true, townClock),
        "timed vehicle at expire_at == now cleared on town scene change");
    check("0:0:".equals(readPersistedState(db, 101)), "expired boundary cleared persisted state");
    check(
        !VehicleValidationService.clearRideStateOnSceneChange(db, 101, true, townClock),
        "second town scene change after expiry clear is idempotent");

    // Valid permanent vehicle is preserved; revoked permanent vehicle is reclaimed
    var mountPerm = VehicleValidationService.validateAndBuild(db, 101, 1102, permHash, townClock);
    check(mountPerm.allowed(), "mount permanent vehicle for town scene check");
    check(
        !VehicleValidationService.clearRideStateOnSceneChange(db, 101, true, townClock),
        "valid permanent vehicle preserved on town scene change");
    check(
        ("1:" + permHash + ":Vehicle_Town_Perm").equals(readPersistedState(db, 101)),
        "valid permanent vehicle persisted state unchanged");

    try (Connection connection = db.open();
        var st = connection.createStatement()) {
      st.execute(
          "DELETE FROM p14_permanent_vehicle WHERE account_id=10 AND vehicle_id='Vehicle_Town_Perm'");
    }
    check(
        VehicleValidationService.clearRideStateOnSceneChange(db, 101, true, townClock),
        "revoked permanent vehicle cleared on town scene change");
    check("0:0:".equals(readPersistedState(db, 101)), "revoked permanent cleared persisted state");
    check(
        !VehicleValidationService.clearRideStateOnSceneChange(db, 101, true, townClock),
        "second town scene change after revoke clear is idempotent");
  }

  private static void verifySqlErrorPropagation(Path tmpDir) throws Exception {
    Path brokenDbPath = tmpDir.resolve("broken-vehicle.db");
    try (Database brokenDb = new Database(brokenDbPath.toString())) {
      // Missing game_character table must raise IllegalStateException wrapping SQLException
      int bikeHash = (int) OpcodeHash.hash("Vehicle_Account_Bike");
      boolean threw = false;
      try {
        VehicleValidationService.validateAndBuild(brokenDb, 101, 555, bikeHash);
      } catch (IllegalStateException ex) {
        threw = ex.getCause() instanceof SQLException;
      }
      check(threw, "SQLException must propagate as IllegalStateException, never swallowed");
    } finally {
      Files.deleteIfExists(brokenDbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("vehicle-ride-state-test-");
    Path dbPath = tmpDir.resolve("vehicle.db");
    MutableClock clock = new MutableClock(1000L);
    try (Database db = new Database(dbPath.toString())) {
      seedDatabase(db);
      verifyDualScopeOwnership(db, clock);
      verifyMountPersistRestoreAndDismount(db, clock);
      verifyExpiryAutoDismountAndMoveSpeed(db, clock);
      verifyTownSceneChangeReclamation(db);
      verifySqlErrorPropagation(tmpDir);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
    System.out.println("VehicleRideStateRegression PASS assertions=" + assertions);
  }
}
