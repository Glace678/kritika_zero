// 【模块职责】L070 实弹红队渗透与正向回归测试套件，复现 V-A4 跨主城过期坐骑残留并验证 L070_VehicleExpiryGuard 全链路回收与移速回退。
// 【上游入口与下游输出】独立 main 入口配合隔离临时 SQLite 数据库运行，调用 VehicleValidationService 与 L070_VehicleExpiryGuard 并校验库表及 0x1089 包体。
// 【线程模型与不变量】使用可推进 MutableClock 精确跨越 expire_at 边界；测试结束自动清理临时库目录；断言失败立即抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化 V-A4 基线对照或时钟快进断言，改动后编译运行 org.jfzr.redteam.fuzz.L070_VehicleExpiryFuzzTest。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.redteam.guards.L070_VehicleExpiryGuard;

public final class L070_VehicleExpiryFuzzTest {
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

  private static final long CHAR_EXPIRED_VA4 = 101L;
  private static final long CHAR_TIMED = 102L;
  private static final long CHAR_PERM = 103L;
  private static final long CHAR_UNMOUNTED = 104L;
  private static final int SERIAL_VA4 = 7001;
  private static final int SERIAL_TIMED = 7002;
  private static final int SERIAL_PERM = 7003;
  private static final int SERIAL_UNMOUNTED = 7004;

  private static int assertions;

  private L070_VehicleExpiryFuzzTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void checkRidePacket(
      Packet packet, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(
        packet != null && packet.opcode() == VehicleValidationService.OP_RIDE_VEHICLE,
        label + " opcode 0x1089");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    int serial = (int) reader.u32();
    int hash = (int) reader.u32();
    check(reader.remaining() == 0, label + " exact 12-byte payload");
    check(result == expectedResult, label + " result=" + expectedResult);
    check(serial == expectedSerial, label + " serial=" + expectedSerial);
    check(hash == expectedHash, label + " hash=" + expectedHash);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection connection = db.open();
        var st = connection.createStatement()) {
      VehicleValidationService.ensureSchema(connection);
      st.execute("INSERT INTO account(id, login, password_hash) VALUES (10, 'l070_acc', '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (101, 10, 0, 'VA4Expired', 1, 60, 1000)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (102, 10, 1, 'TimedRider', 2, 60, 1000)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (103, 10, 2, 'PermRider', 3, 60, 1000)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (104, 10, 3, 'FootWalker', 4, 60, 1000)");

      st.execute(
          "INSERT INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (101, 'Vehicle_VA4_Expired', 900)");
      st.execute(
          "INSERT INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (102, 'Vehicle_Timed_Active', 2000)");
      st.execute(
          "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
              + "VALUES (10, 'Vehicle_Perm_Account', 9701)");
    }
  }

  private static void forcePersistMountedState(
      Database db, long characterId, int vehicleHash, String vehicleId, long updatedAt)
      throws Exception {
    try (Connection connection = db.open();
        var ps =
            connection.prepareStatement(
                "INSERT INTO p14_vehicle_ride_state(character_id, vehicle_hash, vehicle_id, mounted, updated_at) "
                    + "VALUES (?, ?, ?, 1, ?) "
                    + "ON CONFLICT(character_id) DO UPDATE SET "
                    + "vehicle_hash=excluded.vehicle_hash, vehicle_id=excluded.vehicle_id, "
                    + "mounted=1, updated_at=excluded.updated_at")) {
      ps.setLong(1, characterId);
      ps.setInt(2, vehicleHash);
      ps.setString(3, vehicleId);
      ps.setLong(4, updatedAt);
      ps.executeUpdate();
    }
  }

  private static int readPersistedMounted(Database db, long characterId) throws Exception {
    try (Connection connection = db.open();
        var ps =
            connection.prepareStatement(
                "SELECT mounted FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void testVA4BaselineAndGuardFix(Database db, MutableClock clock) throws Exception {
    int expiredHash = (int) OpcodeHash.hash("Vehicle_VA4_Expired");
    forcePersistMountedState(db, CHAR_EXPIRED_VA4, expiredHash, "Vehicle_VA4_Expired", 800L);

    boolean legacyCleared =
        VehicleValidationService.clearRideStateOnSceneChange(db, CHAR_EXPIRED_VA4, true, clock);
    check(!legacyCleared, "V-A4 baseline: clearRideStateOnSceneChange(..., true) returns false");
    check(
        readPersistedMounted(db, CHAR_EXPIRED_VA4) == 1,
        "V-A4 baseline: expired mount remains mounted=1 in DB");

    L070_VehicleExpiryGuard.TransferReconcileResult guarded =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_EXPIRED_VA4, SERIAL_VA4, true, clock);
    check(guarded.dismounted(), "L070 guard: expired mount dismounted on town-to-town transfer");
    check(guarded.vehicleHash() == 0, "L070 guard: expired mount vehicleHash resets to 0");
    checkRidePacket(
        guarded.dismountPacket(),
        VehicleValidationService.RESULT_OK,
        SERIAL_VA4,
        0,
        "L070 guard V-A4 dismount packet");
    check(
        readPersistedMounted(db, CHAR_EXPIRED_VA4) == 0,
        "L070 guard: p14_vehicle_ride_state.mounted cleared to 0");
  }

  private static void testActiveTimedAndPermanentRegression(
      Database db, MutableClock clock, Map<String, Float> speedMap) throws Exception {
    int timedHash = (int) OpcodeHash.hash("Vehicle_Timed_Active");
    int permHash = (int) OpcodeHash.hash("Vehicle_Perm_Account");

    var timedMount =
        VehicleValidationService.validateAndBuild(db, CHAR_TIMED, SERIAL_TIMED, timedHash, clock);
    check(timedMount.allowed(), "mount active timed vehicle");
    var permMount =
        VehicleValidationService.validateAndBuild(db, CHAR_PERM, SERIAL_PERM, permHash, clock);
    check(permMount.allowed(), "mount permanent vehicle");

    var timedTransfer =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_TIMED, SERIAL_TIMED, true, clock);
    check(!timedTransfer.dismounted(), "active timed vehicle preserved across town transfer");
    check(timedTransfer.vehicleHash() == timedHash, "active timed vehicle hash preserved");
    check(timedTransfer.dismountPacket() == null, "active timed transfer emits no dismount packet");

    var permTransfer =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_PERM, SERIAL_PERM, true, clock);
    check(!permTransfer.dismounted(), "permanent vehicle preserved across town transfer");
    check(permTransfer.vehicleHash() == permHash, "permanent vehicle hash preserved");
    check(permTransfer.dismountPacket() == null, "permanent transfer emits no dismount packet");

    var timedRestored =
        L070_VehicleExpiryGuard.restoreOnTownEntry(db, CHAR_TIMED, SERIAL_TIMED, clock);
    check(
        timedRestored.allowed() && timedRestored.vehicleHash() == timedHash,
        "restoreOnTownEntry preserves active timed vehicle");
    var permRestored =
        L070_VehicleExpiryGuard.restoreOnTownEntry(db, CHAR_PERM, SERIAL_PERM, clock);
    check(
        permRestored.allowed() && permRestored.vehicleHash() == permHash,
        "restoreOnTownEntry preserves permanent vehicle");

    float timedSpeed =
        L070_VehicleExpiryGuard.effectiveTownMoveSpeedMultiplier(
            db, CHAR_TIMED, true, speedMap, clock);
    check(Math.abs(timedSpeed - 1.35f) < 1e-6f, "active timed town move speed returns 1.35f");
    float permSpeed =
        L070_VehicleExpiryGuard.effectiveTownMoveSpeedMultiplier(
            db, CHAR_PERM, true, speedMap, clock);
    check(Math.abs(permSpeed - 1.40f) < 1e-6f, "permanent town move speed returns 1.40f");
  }

  private static void testClockFastForwardExpiry(
      Database db, MutableClock clock, Map<String, Float> speedMap) throws Exception {
    int timedHash = (int) OpcodeHash.hash("Vehicle_Timed_Active");
    int permHash = (int) OpcodeHash.hash("Vehicle_Perm_Account");

    // Advance from t=1000 past expire_at=2000 to t=2500
    clock.advanceSeconds(1500L);

    float expiredSpeedBeforeTransfer =
        L070_VehicleExpiryGuard.effectiveTownMoveSpeedMultiplier(
            db, CHAR_TIMED, true, speedMap, clock);
    check(
        expiredSpeedBeforeTransfer == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "expired timed vehicle move speed immediately falls back to 1.0f");

    var expiredTransfer =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_TIMED, SERIAL_TIMED, true, clock);
    check(expiredTransfer.dismounted(), "clock fast-forward triggers auto-dismount on transfer");
    check(expiredTransfer.vehicleHash() == 0, "clock fast-forward resets vehicleHash to 0");
    checkRidePacket(
        expiredTransfer.dismountPacket(),
        VehicleValidationService.RESULT_OK,
        SERIAL_TIMED,
        0,
        "clock fast-forward transfer dismount packet");
    check(
        readPersistedMounted(db, CHAR_TIMED) == 0,
        "clock fast-forward clears p14_vehicle_ride_state.mounted");

    // Simulate relog with stale expired ride row -> restoreOnTownEntry auto-reclaims
    forcePersistMountedState(db, CHAR_TIMED, timedHash, "Vehicle_Timed_Active", 1500L);
    var relogOutcome =
        L070_VehicleExpiryGuard.restoreOnTownEntry(db, CHAR_TIMED, SERIAL_TIMED, clock);
    check(
        relogOutcome.allowed() && relogOutcome.vehicleHash() == 0,
        "restoreOnTownEntry auto-dismounts expired vehicle on relog");
    checkRidePacket(
        relogOutcome.replyPacket(),
        VehicleValidationService.RESULT_OK,
        SERIAL_TIMED,
        0,
        "clock fast-forward relog dismount packet");
    check(
        readPersistedMounted(db, CHAR_TIMED) == 0,
        "restoreOnTownEntry clears expired mounted state in DB");

    // Permanent vehicle remains unaffected after clock fast-forward
    var permAfterClock =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_PERM, SERIAL_PERM, true, clock);
    check(
        !permAfterClock.dismounted() && permAfterClock.vehicleHash() == permHash,
        "permanent vehicle remains mounted after clock fast-forward");
  }

  private static void testDungeonAndUnmountedBoundaries(
      Database db, MutableClock clock, Map<String, Float> speedMap) throws Exception {
    // Non-town speed query must always be 1.0f even for valid mounted permanent vehicle
    float dungeonSpeed =
        L070_VehicleExpiryGuard.effectiveTownMoveSpeedMultiplier(
            db, CHAR_PERM, false, speedMap, clock);
    check(
        dungeonSpeed == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "non-town scene move speed is always 1.0f");

    // Entering non-town scene force-dismounts valid permanent vehicle
    var dungeonEntry =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_PERM, SERIAL_PERM, false, clock);
    check(dungeonEntry.dismounted(), "entering dungeon force-dismounts valid vehicle");
    check(dungeonEntry.vehicleHash() == 0, "entering dungeon resets vehicleHash to 0");
    checkRidePacket(
        dungeonEntry.dismountPacket(),
        VehicleValidationService.RESULT_OK,
        SERIAL_PERM,
        0,
        "dungeon entry dismount packet");
    check(
        readPersistedMounted(db, CHAR_PERM) == 0,
        "entering dungeon clears p14_vehicle_ride_state.mounted");

    // Unmounted transfers (both town and non-town) produce no dismount and no redundant packet
    var unmountedTown =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_UNMOUNTED, SERIAL_UNMOUNTED, true, clock);
    check(
        !unmountedTown.dismounted() && unmountedTown.dismountPacket() == null,
        "unmounted town transfer emits no redundant dismount packet");

    var unmountedDungeon =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(
            db, CHAR_UNMOUNTED, SERIAL_UNMOUNTED, false, clock);
    check(
        !unmountedDungeon.dismounted() && unmountedDungeon.dismountPacket() == null,
        "unmounted dungeon transfer emits no redundant dismount packet");
  }

  private static void testTownTransferWithoutSerialSymmetry(Database db, MutableClock clock)
      throws Exception {
    int expiredHash = (int) OpcodeHash.hash("Vehicle_VA4_Expired");
    int permHash = (int) OpcodeHash.hash("Vehicle_Perm_Account");

    // Expired mount + targetTownScene=true + playerSerial=0 -> clears DB, no invalid packet
    forcePersistMountedState(db, CHAR_EXPIRED_VA4, expiredHash, "Vehicle_VA4_Expired", 800L);
    var expiredZeroSerial =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(db, CHAR_EXPIRED_VA4, 0, true, clock);
    check(expiredZeroSerial.dismounted(), "serial=0 town transfer dismounts expired mount");
    check(expiredZeroSerial.vehicleHash() == 0, "serial=0 expired mount vehicleHash resets to 0");
    check(
        expiredZeroSerial.dismountPacket() == null,
        "serial=0 expired mount emits no invalid 0x1089 packet");
    check(
        readPersistedMounted(db, CHAR_EXPIRED_VA4) == 0,
        "serial=0 expired mount clears p14_vehicle_ride_state.mounted to 0");

    // Expired mount + targetTownScene=true + negative playerSerial -> same symmetric cleanup
    forcePersistMountedState(db, CHAR_EXPIRED_VA4, expiredHash, "Vehicle_VA4_Expired", 800L);
    var expiredNegSerial =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(db, CHAR_EXPIRED_VA4, -7, true, clock);
    check(expiredNegSerial.dismounted(), "negative serial town transfer dismounts expired mount");
    check(
        expiredNegSerial.vehicleHash() == 0 && expiredNegSerial.dismountPacket() == null,
        "negative serial expired mount resets hash and emits no packet");
    check(
        readPersistedMounted(db, CHAR_EXPIRED_VA4) == 0,
        "negative serial expired mount clears DB mounted=0");

    // Valid permanent mount + targetTownScene=true + playerSerial<=0 -> preserved, mounted=1
    forcePersistMountedState(db, CHAR_PERM, permHash, "Vehicle_Perm_Account", 1000L);
    var validZeroSerial =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(db, CHAR_PERM, 0, true, clock);
    check(!validZeroSerial.dismounted(), "serial=0 town transfer preserves valid mount");
    check(
        validZeroSerial.vehicleHash() == permHash && validZeroSerial.dismountPacket() == null,
        "serial=0 valid mount keeps hash and emits no dismount packet");
    check(
        readPersistedMounted(db, CHAR_PERM) == 1,
        "serial=0 valid mount preserves p14_vehicle_ride_state.mounted=1");

    // Unmounted + playerSerial=0 -> NO_CHANGE
    var unmountedZeroSerial =
        L070_VehicleExpiryGuard.reconcileTownRideOnTransfer(db, CHAR_UNMOUNTED, 0, true, clock);
    check(
        !unmountedZeroSerial.dismounted()
            && unmountedZeroSerial.vehicleHash() == 0
            && unmountedZeroSerial.dismountPacket() == null,
        "serial=0 unmounted town transfer returns NO_CHANGE");
  }

  private static void testPvpSiegeRestoreAndSpeedFallback(
      Database db, MutableClock clock, Map<String, Float> speedMap) throws Exception {
    int permHash = (int) OpcodeHash.hash("Vehicle_Perm_Account");
    forcePersistMountedState(db, CHAR_PERM, permHash, "Vehicle_Perm_Account", 1000L);
    try (Connection connection = db.open();
        var st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry ("
              + "character_id INTEGER NOT NULL, state TEXT NOT NULL)");
      st.execute(
          "INSERT INTO pvp_guild_siege_entry(character_id, state) VALUES ("
              + CHAR_PERM
              + ", 'JOINED')");
    }

    float siegeSpeed =
        L070_VehicleExpiryGuard.effectiveTownMoveSpeedMultiplier(
            db, CHAR_PERM, true, speedMap, clock);
    check(
        siegeSpeed == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "active PVP/siege town move speed falls back to 1.0f");

    var siegeRestore =
        L070_VehicleExpiryGuard.restoreOnTownEntry(db, CHAR_PERM, SERIAL_PERM, clock);
    check(
        siegeRestore.allowed() && siegeRestore.vehicleHash() == 0,
        "restoreOnTownEntry dismounts valid vehicle during active PVP/siege");
    checkRidePacket(
        siegeRestore.replyPacket(),
        VehicleValidationService.RESULT_OK,
        SERIAL_PERM,
        0,
        "active PVP/siege restore dismount packet");
    check(
        readPersistedMounted(db, CHAR_PERM) == 0,
        "active PVP/siege restore clears p14_vehicle_ride_state.mounted=0");

    try (Connection connection = db.open();
        var st = connection.createStatement()) {
      st.execute("DELETE FROM pvp_guild_siege_entry WHERE character_id=" + CHAR_PERM);
    }
    forcePersistMountedState(db, CHAR_PERM, permHash, "Vehicle_Perm_Account", 1000L);
    float recoveredSpeed =
        L070_VehicleExpiryGuard.effectiveTownMoveSpeedMultiplier(
            db, CHAR_PERM, true, speedMap, clock);
    check(
        Math.abs(recoveredSpeed - 1.40f) < 1e-6f,
        "town move speed restores to 1.40f after leaving PVP/siege");
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l070-vehicle-expiry-fuzz-");
    Path dbPath = tmpDir.resolve("l070-vehicle.db");
    MutableClock clock = new MutableClock(1000L);
    Map<String, Float> speedMap =
        Map.of("Vehicle_Timed_Active", 1.35f, "Vehicle_Perm_Account", 1.40f);
    try (Database db = new Database(dbPath.toString())) {
      seedDatabase(db);
      testVA4BaselineAndGuardFix(db, clock);
      testActiveTimedAndPermanentRegression(db, clock, speedMap);
      testClockFastForwardExpiry(db, clock, speedMap);
      testDungeonAndUnmountedBoundaries(db, clock, speedMap);
      testTownTransferWithoutSerialSymmetry(db, clock);
      testPvpSiegeRestoreAndSpeedFallback(db, clock, speedMap);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
    System.out.println("L070_VehicleExpiryFuzzTest PASS assertions=" + assertions);
  }
}
