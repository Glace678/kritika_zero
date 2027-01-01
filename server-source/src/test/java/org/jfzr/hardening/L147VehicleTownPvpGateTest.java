// 【模块职责】定向验证坐骑校验层的 StageInfo 城镇白名单、dungeonRunId 校验及数据库级 PVP/公会攻城/锦标赛只读门禁。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上覆盖 Phase8GameplayRouter、VehicleValidationService 全部重载与恢复/移速路径。
// 【线程模型与不变量】所有测试数据完全隔离于临时目录，退出前关闭 GameContext/Database/Channel 并清理目录；拒绝路径必须 0 写库、0 广播。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 VehicleRideStore 或 VehicleValidationService 后编译并运行 org.jfzr.hardening.L147VehicleTownPvpGateTest。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L147VehicleTownPvpGateTest {
  private static final String VILLAGE_STAGE = "Ep01Village01";
  private static final String DUNGEON_STAGE = "ReentryStage01";
  private static final String UNKNOWN_STAGE = "UnregisteredArena99";
  private static final String BIKE_ID = "Vehicle_L147_Bike";
  private static final long CHAR_ID = 101L;
  private static final int RIDER_SERIAL = 1001;
  private static final long PEER_CHAR_ID = 102L;
  private static final int PEER_SERIAL = 1002;
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
  private static final Map<String, Float> SPEED_MAP = Map.of(BIKE_ID, 1.45f);

  private static int assertions;

  private L147VehicleTownPvpGateTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l147-vehicle-gate-");
    Path dbPath = root.resolve("l147.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    GameContext ctx = null;
    Database db = null;
    try {
      db = new Database(dbPath.toString(), solo);
      seedFullDatabase(db);
      ServerConfig config = buildConfig(dbPath, root.toString(), solo);
      ctx = constructContext(config, db);

      verifyNonVillageStageBlocked(ctx, db, channels);
      verifyNonBlankDungeonRunIdBlocked(ctx, db, channels);
      verifyActivePvpSiegeTournamentMountBlocked(ctx, db, channels);
      verifyInTxnToctouReCheckRejectsMount(db, dbPath);
      verifyMountedMoveSpeedAndRestoreBlockedInPvp(ctx, db, channels);
      verifyRecoveryAfterPvpSettled(ctx, db, channels);
      verifyTournamentScheduledPendingAllowed(ctx, db, channels);
      verifyRestoreRideStateZeroWriteTxn(db, dbPath, root);
      verifyMissingPvpTablesSilentDegradation(root);

      System.out.println("L147VehicleTownPvpGateTest PASS assertions=" + assertions);
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      deleteRecursively(root);
    }
  }

  private static void verifyNonVillageStageBlocked(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel peerCh = newChannel(channels);

    for (String badStage : new String[] {DUNGEON_STAGE, UNKNOWN_STAGE, "", "   ", null}) {
      Session rider = registerSession(ctx, riderCh, CHAR_ID, RIDER_SERIAL, badStage, true, null);
      registerSession(ctx, peerCh, PEER_CHAR_ID, PEER_SERIAL, badStage, true, null);

      dispatchViaPhase8Router(ctx, rider, rideRequest(bikeHash));
      List<Packet> riderPackets = drainRidePackets(riderCh);
      check(riderPackets.size() == 1, "badStage=" + badStage + " router single reply");
      checkRidePacket(
          riderPackets.get(0),
          VehicleValidationService.RESULT_SCENE_FORBIDDEN,
          RIDER_SERIAL,
          0,
          "badStage=" + badStage + " router rejected");
      check(drainRidePackets(peerCh).isEmpty(), "badStage=" + badStage + " router 0 broadcasts");
      check("NONE".equals(readRideState(db, CHAR_ID)), "badStage=" + badStage + " 0 DB writes");

      var direct =
          VehicleValidationService.handleRideVehicle(
              ctx,
              rider,
              rideRequest(bikeHash),
              true,
              true,
              (sender, pkt) -> Phase8GameplayRouter.broadcastToSameStage(ctx, sender, pkt));
      check(
          !direct.allowed() && direct.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN,
          "badStage=" + badStage + " 6-arg handleRideVehicle rejected");
      drainRidePackets(riderCh);
      check(drainRidePackets(peerCh).isEmpty(), "badStage=" + badStage + " direct 0 broadcasts");
      check("NONE".equals(readRideState(db, CHAR_ID)), "badStage=" + badStage + " direct 0 DB");
      clearSessions(ctx, channels);
    }
  }

  private static void verifyNonBlankDungeonRunIdBlocked(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel peerCh = newChannel(channels);
    Session rider =
        registerSession(ctx, riderCh, CHAR_ID, RIDER_SERIAL, VILLAGE_STAGE, true, "run-stale-01");
    registerSession(ctx, peerCh, PEER_CHAR_ID, PEER_SERIAL, VILLAGE_STAGE, true, null);

    dispatchViaPhase8Router(ctx, rider, rideRequest(bikeHash));
    List<Packet> riderPackets = drainRidePackets(riderCh);
    check(riderPackets.size() == 1, "dungeonRunId non-empty single reply");
    checkRidePacket(
        riderPackets.get(0),
        VehicleValidationService.RESULT_SCENE_FORBIDDEN,
        RIDER_SERIAL,
        0,
        "dungeonRunId non-empty rejected");
    check(drainRidePackets(peerCh).isEmpty(), "dungeonRunId non-empty 0 broadcasts");
    check("NONE".equals(readRideState(db, CHAR_ID)), "dungeonRunId non-empty 0 DB writes");
    check(
        !VehicleValidationService.isAuthorizedTownSession(db, rider),
        "isAuthorizedTownSession false when dungeonRunId non-empty");
    clearSessions(ctx, channels);
  }

  private static void verifyActivePvpSiegeTournamentMountBlocked(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel peerCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, CHAR_ID, RIDER_SERIAL, VILLAGE_STAGE, true, null);
    registerSession(ctx, peerCh, PEER_CHAR_ID, PEER_SERIAL, VILLAGE_STAGE, true, null);

    // 1. pvp_room active (is_playing=1, state='PLAYING')
    execSql(
        db,
        "INSERT INTO pvp_room(room_serial, is_playing, state) VALUES (10, 1, 'PLAYING')",
        "INSERT INTO pvp_room_member(room_serial, character_id) VALUES (10, " + CHAR_ID + ")");
    assertAllMountPathsBlocked(ctx, db, rider, riderCh, peerCh, bikeHash, "pvp_room PLAYING");
    execSql(db, "DELETE FROM pvp_room_member", "DELETE FROM pvp_room");

    // 2. pvp_guild_siege_entry active (state='JOINED')
    execSql(
        db,
        "INSERT INTO pvp_guild_siege_entry(zone_index, character_id, state) VALUES (1, "
            + CHAR_ID
            + ", 'JOINED')");
    assertAllMountPathsBlocked(ctx, db, rider, riderCh, peerCh, bikeHash, "guild_siege JOINED");
    execSql(db, "DELETE FROM pvp_guild_siege_entry");

    // 3. pvp_tournament_match active (red/blue & IN_ROOM/PLAYING/IN_PROGRESS/ACTIVE)
    execSql(
        db,
        "INSERT INTO pvp_tournament_match(match_id, red_character_id, blue_character_id, state) "
            + "VALUES (1, "
            + CHAR_ID
            + ", 999, 'IN_ROOM')");
    assertAllMountPathsBlocked(ctx, db, rider, riderCh, peerCh, bikeHash, "tournament red IN_ROOM");
    execSql(
        db,
        "UPDATE pvp_tournament_match SET red_character_id=999, blue_character_id="
            + CHAR_ID
            + ", state='IN_ROOM' WHERE match_id=1");
    assertAllMountPathsBlocked(ctx, db, rider, riderCh, peerCh, bikeHash, "tournament blue IN_ROOM");
    execSql(
        db,
        "UPDATE pvp_tournament_match SET red_character_id="
            + CHAR_ID
            + ", blue_character_id=999, state='PLAYING' WHERE match_id=1");
    assertAllMountPathsBlocked(ctx, db, rider, riderCh, peerCh, bikeHash, "tournament red PLAYING");
    execSql(db, "UPDATE pvp_tournament_match SET state='IN_PROGRESS' WHERE match_id=1");
    assertAllMountPathsBlocked(ctx, db, rider, riderCh, peerCh, bikeHash, "tournament IN_PROGRESS");
    execSql(
        db,
        "UPDATE pvp_tournament_match SET red_character_id=999, blue_character_id="
            + CHAR_ID
            + ", state='ACTIVE' WHERE match_id=1");
    assertAllMountPathsBlocked(ctx, db, rider, riderCh, peerCh, bikeHash, "tournament blue ACTIVE");
    execSql(db, "DELETE FROM pvp_tournament_match");

    clearSessions(ctx, channels);
  }

  private static void assertAllMountPathsBlocked(
      GameContext ctx,
      Database db,
      Session rider,
      EmbeddedChannel riderCh,
      EmbeddedChannel peerCh,
      int bikeHash,
      String label)
      throws Exception {
    dispatchViaPhase8Router(ctx, rider, rideRequest(bikeHash));
    List<Packet> routerPkts = drainRidePackets(riderCh);
    check(routerPkts.size() == 1, label + " router reply count");
    checkRidePacket(
        routerPkts.get(0),
        VehicleValidationService.RESULT_SCENE_FORBIDDEN,
        RIDER_SERIAL,
        0,
        label + " router blocked");
    check(drainRidePackets(peerCh).isEmpty(), label + " router 0 broadcasts");

    var o4 = VehicleValidationService.validateAndBuild(db, CHAR_ID, RIDER_SERIAL, bikeHash);
    check(
        !o4.allowed() && o4.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN,
        label + " 4-arg validateAndBuild blocked");
    var o5 =
        VehicleValidationService.validateAndBuild(db, CHAR_ID, RIDER_SERIAL, bikeHash, FIXED_CLOCK);
    check(
        !o5.allowed() && o5.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN,
        label + " 5-arg validateAndBuild blocked");
    var o7 =
        VehicleValidationService.validateAndBuild(
            db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
    check(
        !o7.allowed() && o7.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN,
        label + " 7-arg validateAndBuild blocked");
    check("NONE".equals(readRideState(db, CHAR_ID)), label + " 0 DB writes");
  }

  private static void verifyMountedMoveSpeedAndRestoreBlockedInPvp(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, CHAR_ID, RIDER_SERIAL, VILLAGE_STAGE, true, null);

    // Mount cleanly in town first
    var mounted =
        VehicleValidationService.validateAndBuild(
            db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
    check(mounted.allowed(), "initial town mount allowed");
    check(
        Math.abs(
                VehicleValidationService.queryMoveSpeedMultiplier(
                        db, rider, SPEED_MAP, FIXED_CLOCK)
                    - 1.45f)
            < 1e-6f,
        "Session queryMoveSpeedMultiplier returns configured speed in valid town");

    // Dead session in town -> 1.0f
    rider.combatPlayerHp(0.0);
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(db, rider, SPEED_MAP, FIXED_CLOCK)
            == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "Session queryMoveSpeedMultiplier returns 1.0f when dead");
    rider.combatPlayerHp(1000.0);

    // Enter active PVP room while already mounted
    execSql(
        db,
        "INSERT INTO pvp_room(room_serial, is_playing, state) VALUES (20, 1, 'PLAYING')",
        "INSERT INTO pvp_room_member(room_serial, character_id) VALUES (20, " + CHAR_ID + ")");
    assertAllMoveSpeedOverloadsReturnOne(db, rider, "pvp_room");
    var restoredPvp =
        VehicleValidationService.restoreRideState(db, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
    check(restoredPvp.allowed() && restoredPvp.vehicleHash() == 0, "restoreRideState dismounts in pvp");
    check("0:0:".equals(readRideState(db, CHAR_ID)), "restoreRideState cleared DB in pvp");
    execSql(db, "DELETE FROM pvp_room_member", "DELETE FROM pvp_room");

    // Re-mount and test guild siege
    VehicleValidationService.validateAndBuild(
        db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
    execSql(
        db,
        "INSERT INTO pvp_guild_siege_entry(zone_index, character_id, state) VALUES (2, "
            + CHAR_ID
            + ", 'JOINED')");
    assertAllMoveSpeedOverloadsReturnOne(db, rider, "guild_siege");
    var restoredSiege =
        VehicleValidationService.restoreRideState(db, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
    check(
        restoredSiege.allowed() && restoredSiege.vehicleHash() == 0,
        "restoreRideState dismounts in guild siege");
    check("0:0:".equals(readRideState(db, CHAR_ID)), "restoreRideState cleared DB in guild siege");
    execSql(db, "DELETE FROM pvp_guild_siege_entry");

    // Re-mount and test tournament match (IN_ROOM production state)
    VehicleValidationService.validateAndBuild(
        db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
    execSql(
        db,
        "INSERT INTO pvp_tournament_match(match_id, red_character_id, blue_character_id, state) "
            + "VALUES (2, 888, "
            + CHAR_ID
            + ", 'IN_ROOM')");
    assertAllMoveSpeedOverloadsReturnOne(db, rider, "tournament IN_ROOM");
    var restoredTourneyInRoom =
        VehicleValidationService.restoreRideState(db, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
    check(
        restoredTourneyInRoom.allowed() && restoredTourneyInRoom.vehicleHash() == 0,
        "restoreRideState dismounts in tournament IN_ROOM");
    check(
        "0:0:".equals(readRideState(db, CHAR_ID)),
        "restoreRideState cleared DB in tournament IN_ROOM");
    execSql(db, "DELETE FROM pvp_tournament_match");

    // Re-mount and test tournament match (legacy ACTIVE state)
    VehicleValidationService.validateAndBuild(
        db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
    execSql(
        db,
        "INSERT INTO pvp_tournament_match(match_id, red_character_id, blue_character_id, state) "
            + "VALUES (2, 888, "
            + CHAR_ID
            + ", 'ACTIVE')");
    assertAllMoveSpeedOverloadsReturnOne(db, rider, "tournament");
    var restoredTourney =
        VehicleValidationService.restoreRideState(db, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
    check(
        restoredTourney.allowed() && restoredTourney.vehicleHash() == 0,
        "restoreRideState dismounts in tournament");
    check("0:0:".equals(readRideState(db, CHAR_ID)), "restoreRideState cleared DB in tournament");
    execSql(db, "DELETE FROM pvp_tournament_match");

    clearSessions(ctx, channels);
  }

  private static void assertAllMoveSpeedOverloadsReturnOne(
      Database db, Session rider, String label) {
    float d = VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER;
    check(VehicleValidationService.queryMoveSpeedMultiplier(db, CHAR_ID) == d, label + " 2-arg 1.0f");
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(db, CHAR_ID, SPEED_MAP) == d,
        label + " 3-arg 1.0f");
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(db, CHAR_ID, SPEED_MAP, FIXED_CLOCK) == d,
        label + " 4-arg 1.0f");
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(
                db, CHAR_ID, true, SPEED_MAP, FIXED_CLOCK)
            == d,
        label + " 5-arg 1.0f");
    check(
        VehicleValidationService.queryMoveSpeedMultiplier(db, rider, SPEED_MAP, FIXED_CLOCK) == d,
        label + " Session-arg 1.0f");
  }

  private static void verifyRecoveryAfterPvpSettled(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel peerCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, CHAR_ID, RIDER_SERIAL, VILLAGE_STAGE, true, null);
    registerSession(ctx, peerCh, PEER_CHAR_ID, PEER_SERIAL, VILLAGE_STAGE, true, null);

    execSql(
        db,
        "INSERT INTO pvp_room(room_serial, is_playing, state) VALUES (30, 0, 'SETTLED')",
        "INSERT INTO pvp_room_member(room_serial, character_id) VALUES (30, " + CHAR_ID + ")",
        "INSERT INTO pvp_guild_siege_entry(zone_index, character_id, state) VALUES (3, "
            + CHAR_ID
            + ", 'LEFT')",
        "INSERT INTO pvp_tournament_match(match_id, red_character_id, blue_character_id, state) "
            + "VALUES (3, "
            + CHAR_ID
            + ", 777, 'SETTLED')");

    dispatchViaPhase8Router(ctx, rider, rideRequest(bikeHash));
    List<Packet> riderPkts = drainRidePackets(riderCh);
    List<Packet> peerPkts = drainRidePackets(peerCh);
    check(riderPkts.size() == 1, "settled PVP town mount replies to sender");
    checkRidePacket(
        riderPkts.get(0),
        VehicleValidationService.RESULT_OK,
        RIDER_SERIAL,
        bikeHash,
        "settled PVP town mount OK");
    check(peerPkts.size() == 1, "settled PVP town mount broadcasts to same-town peer");
    check(
        ("1:" + bikeHash + ":" + BIKE_ID).equals(readRideState(db, CHAR_ID)),
        "settled PVP town mount persisted");
    check(
        Math.abs(
                VehicleValidationService.queryMoveSpeedMultiplier(
                        db, rider, SPEED_MAP, FIXED_CLOCK)
                    - 1.45f)
            < 1e-6f,
        "settled PVP town speed multiplier restored");
    check(
        Math.abs(
                VehicleValidationService.queryMoveSpeedMultiplier(
                        db, CHAR_ID, SPEED_MAP, FIXED_CLOCK)
                    - 1.45f)
            < 1e-6f,
        "settled PVP 4-arg speed multiplier restored");

    clearSessions(ctx, channels);
  }

  private static void verifyInTxnToctouReCheckRejectsMount(Database db, Path dbPath)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    execSql(db, "DELETE FROM p14_vehicle_ride_state", "DELETE FROM pvp_tournament_match");
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection lockConn = openLockConnection(dbPath)) {
      try (Statement st = lockConn.createStatement()) {
        st.execute(
            "INSERT INTO pvp_tournament_match(match_id, red_character_id, blue_character_id, state) "
                + "VALUES (40, "
                + CHAR_ID
                + ", 777, 'IN_ROOM')");
      }
      Future<VehicleValidationService.RideOutcome> pendingMount =
          pool.submit(
              () ->
                  VehicleValidationService.validateAndBuild(
                      db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK));
      Thread.sleep(150L);
      commitQuietly(lockConn);
      VehicleValidationService.RideOutcome outcome = pendingMount.get(5, TimeUnit.SECONDS);
      check(
          !outcome.allowed() && outcome.result() == VehicleValidationService.RESULT_SCENE_FORBIDDEN,
          "in-txn TOCTOU re-check rejects mount when IN_ROOM commits before WriteTxn");
      check(
          "NONE".equals(readRideState(db, CHAR_ID)),
          "in-txn TOCTOU rejection performs 0 DB writes");
    } finally {
      pool.shutdownNow();
      execSql(db, "DELETE FROM pvp_tournament_match");
    }
  }

  private static void verifyTournamentScheduledPendingAllowed(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, CHAR_ID, RIDER_SERIAL, VILLAGE_STAGE, true, null);
    execSql(db, "DELETE FROM p14_vehicle_ride_state", "DELETE FROM pvp_tournament_match");

    for (String nonActiveState : new String[] {"SCHEDULED", "PENDING", "SETTLED"}) {
      execSql(
          db,
          "DELETE FROM p14_vehicle_ride_state",
          "DELETE FROM pvp_tournament_match",
          "INSERT INTO pvp_tournament_match(match_id, red_character_id, blue_character_id, state) "
              + "VALUES (50, "
              + CHAR_ID
              + ", 777, '"
              + nonActiveState
              + "')");
      check(
          VehicleValidationService.isAuthorizedTownSession(db, rider),
          "tournament state=" + nonActiveState + " keeps town session authorized");
      var mounted =
          VehicleValidationService.validateAndBuild(
              db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
      check(mounted.allowed(), "tournament state=" + nonActiveState + " allows town mount");
      check(
          Math.abs(
                  VehicleValidationService.queryMoveSpeedMultiplier(
                          db, rider, SPEED_MAP, FIXED_CLOCK)
                      - 1.45f)
              < 1e-6f,
          "tournament state=" + nonActiveState + " preserves town speed multiplier");
    }

    execSql(db, "DELETE FROM pvp_tournament_match");
    clearSessions(ctx, channels);
  }

  private static void verifyRestoreRideStateZeroWriteTxn(Database db, Path dbPath, Path root)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);

    // 1. Fresh DB without p14_vehicle_ride_state: restoreRideState must not open WriteTxn or create table.
    Path freshDbPath = root.resolve("restore-readonly-fresh.db");
    try (Database freshDb = new Database(freshDbPath.toString())) {
      freshDb.applySchema();
      try (Connection lockConn = openLockConnection(freshDbPath)) {
        var restored =
            VehicleValidationService.restoreRideState(freshDb, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
        check(
            restored.allowed() && restored.vehicleHash() == 0,
            "fresh DB restoreRideState succeeds under write lock");
        rollbackQuietly(lockConn);
      }
      check(
          !hasTable(freshDb, "p14_vehicle_ride_state"),
          "fresh DB restoreRideState does not create p14_vehicle_ride_state");
    }

    // 2. Unmounted character on existing DB: zero WriteTxn under active write lock.
    execSql(db, "DELETE FROM p14_vehicle_ride_state", "DELETE FROM pvp_tournament_match");
    try (Connection lockConn = openLockConnection(dbPath)) {
      var restoredMissing =
          VehicleValidationService.restoreRideState(db, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
      check(
          restoredMissing.allowed() && restoredMissing.vehicleHash() == 0,
          "unmounted (no row) restoreRideState succeeds under write lock");
      rollbackQuietly(lockConn);
    }

    // 3. Validly mounted character on existing DB: zero WriteTxn under active write lock.
    var mounted =
        VehicleValidationService.validateAndBuild(
            db, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
    check(mounted.allowed(), "mount before readonly restore check");
    try (Connection lockConn = openLockConnection(dbPath)) {
      var restoredValid =
          VehicleValidationService.restoreRideState(db, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
      check(
          restoredValid.allowed() && restoredValid.vehicleHash() == bikeHash,
          "validly mounted restoreRideState succeeds under write lock");
      rollbackQuietly(lockConn);
    }
  }

  private static Connection openLockConnection(Path dbPath) throws Exception {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
    }
    return conn;
  }

  private static void commitQuietly(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("COMMIT");
    }
  }

  private static void rollbackQuietly(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    }
  }

  private static boolean hasTable(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void verifyMissingPvpTablesSilentDegradation(Path root) throws Exception {
    Path minimalDbPath = root.resolve("minimal-no-pvp.db");
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    try (Database minimalDb = new Database(minimalDbPath.toString())) {
      minimalDb.applySchema();
      try (Connection conn = minimalDb.open();
          Statement st = conn.createStatement()) {
        VehicleValidationService.ensureSchema(conn);
        st.execute("INSERT INTO account(id, login, password_hash) VALUES (1, 'min_acc', '')");
        st.execute(
            "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
                + "VALUES ("
                + CHAR_ID
                + ", 1, 0, 'MinHero', 1, 60, 0)");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (1, '"
                + BIKE_ID
                + "', 9002)");
      }
      Session s = new Session("min-sess", null, Stage.GAME);
      s.characterId((int) CHAR_ID);
      s.playerSerial(RIDER_SERIAL);
      s.villageEntry(true);
      s.currentStage(VILLAGE_STAGE);
      s.dungeonRunId(null);
      s.combatPlayerHp(1000.0);

      check(
          VehicleValidationService.isAuthorizedTownSession(minimalDb, s),
          "missing pvp_* and StageInfo tables degrade without throwing");
      var mounted =
          VehicleValidationService.validateAndBuild(
              minimalDb, CHAR_ID, RIDER_SERIAL, bikeHash, true, true, FIXED_CLOCK);
      check(mounted.allowed(), "mount succeeds when pvp_* tables absent");
      check(
          Math.abs(
                  VehicleValidationService.queryMoveSpeedMultiplier(
                          minimalDb, s, SPEED_MAP, FIXED_CLOCK)
                      - 1.45f)
              < 1e-6f,
          "speed query succeeds when pvp_* tables absent");
      var restored =
          VehicleValidationService.restoreRideState(minimalDb, CHAR_ID, RIDER_SERIAL, FIXED_CLOCK);
      check(restored.allowed() && restored.vehicleHash() == bikeHash, "restore succeeds without pvp_*");
    }
  }

  private static void seedFullDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      VehicleValidationService.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT)");
      st.execute("INSERT INTO StageInfo(row_id, Id, StageType) VALUES (1, '" + VILLAGE_STAGE + "', 'VILLAGE')");
      st.execute("INSERT INTO StageInfo(row_id, Id, StageType) VALUES (2, '" + DUNGEON_STAGE + "', 'STAGE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_room("
              + "room_serial INTEGER PRIMARY KEY, is_playing INTEGER NOT NULL, state TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_room_member("
              + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "PRIMARY KEY(room_serial, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry("
              + "zone_index INTEGER NOT NULL, character_id INTEGER NOT NULL, state TEXT NOT NULL, "
              + "PRIMARY KEY(zone_index, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS pvp_tournament_match("
              + "match_id INTEGER PRIMARY KEY, red_character_id INTEGER NOT NULL, "
              + "blue_character_id INTEGER NOT NULL, state TEXT NOT NULL)");
      st.execute("INSERT INTO account(id, login, password_hash) VALUES (1, 'l147_acc', '')");
      st.execute("INSERT INTO account(id, login, password_hash) VALUES (2, 'l147_peer', '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (" + CHAR_ID + ", 1, 0, 'RiderL147', 1, 60, 0)");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES (" + PEER_CHAR_ID + ", 2, 0, 'PeerL147', 1, 60, 0)");
      st.execute(
          "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
              + "VALUES (1, '" + BIKE_ID + "', 9147)");
    }
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void dispatchViaPhase8Router(GameContext ctx, Session session, Packet packet)
      throws Exception {
    Method handleMethod =
        Phase8GameplayRouter.class.getDeclaredMethod(
            "handle", GameContext.class, Session.class, Packet.class);
    handleMethod.setAccessible(true);
    boolean handled = (boolean) handleMethod.invoke(null, ctx, session, packet);
    check(handled, "Phase8GameplayRouter handled 0x1089");
  }

  private static Packet rideRequest(int vehicleHash) {
    byte[] payload = new PacketWriter().u32(0).u32(999999).u32(vehicleHash).toByteArray();
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0; // seq
    int crc = computeEnvelopeCrc(VehicleValidationService.OP_RIDE_VEHICLE, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(VehicleValidationService.OP_RIDE_VEHICLE, body);
  }

  private static int computeEnvelopeCrc(int opcode, byte[] body) {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int v = i << 8;
      for (int b = 0; b < 8; b++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    int[] header = {
      total & 0xFF,
      (total >>> 8) & 0xFF,
      stream & 0xFF,
      (stream >>> 8) & 0xFF,
      opcode & 0xFF,
      (opcode >>> 8) & 0xFF
    };
    for (int h : header) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ h];
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (body[i] & 0xFF)];
    }
    return crc;
  }

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static Session registerSession(
      GameContext ctx,
      EmbeddedChannel ch,
      long charId,
      int serial,
      String stage,
      boolean villageEntry,
      String dungeonRunId) {
    Session s = new Session("l147-" + charId + "-" + serial, ch, Stage.GAME);
    s.account(charId == CHAR_ID ? "l147_acc" : "l147_peer");
    s.accountId(charId == CHAR_ID ? 1L : 2L);
    s.characterId((int) charId);
    s.playerSelected(true);
    s.playerSerial(serial);
    s.villageEntry(villageEntry);
    s.currentStage(stage);
    s.dungeonRunId(dungeonRunId);
    s.combatPlayerHp(1000.0);
    ctx.sessions().add(s);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static void clearSessions(GameContext ctx, List<EmbeddedChannel> channels) {
    for (Session s : List.copyOf(ctx.sessions().byStage(Stage.GAME))) {
      ctx.sessions().remove(s);
    }
    for (EmbeddedChannel ch : channels) {
      drainRidePackets(ch);
    }
  }

  private static List<Packet> drainRidePackets(EmbeddedChannel ch) {
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= bytes.length) {
            int frameLen = (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8);
            if (frameLen < FrameCodec.HEADER_LEN || pos + frameLen > bytes.length) {
              break;
            }
            int op = (bytes[pos + 4] & 0xFF) | ((bytes[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[frameLen - FrameCodec.HEADER_LEN];
            System.arraycopy(bytes, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            if (op == VehicleValidationService.OP_RIDE_VEHICLE) {
              out.add(new Packet(op, body));
            }
            pos += frameLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static String readRideState(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT mounted, vehicle_hash, vehicle_id FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return "NONE";
        }
        return rs.getInt(1) + ":" + rs.getInt(2) + ":" + rs.getString(3);
      }
    }
  }

  private static void checkRidePacket(
      Packet pkt, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(
        pkt != null && pkt.opcode() == VehicleValidationService.OP_RIDE_VEHICLE,
        label + " opcode");
    PacketReader reader = new PacketReader(pkt.body());
    int result = (int) reader.u32();
    int serial = (int) reader.u32();
    int hash = (int) reader.u32();
    check(reader.remaining() == 0, label + " 12-byte body");
    check(result == expectedResult, label + " result=" + result + " expected=" + expectedResult);
    check(serial == expectedSerial, label + " serial=" + serial + " expected=" + expectedSerial);
    check(hash == expectedHash, label + " hash=" + hash + " expected=" + expectedHash);
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1",
        23333,
        23332,
        23331,
        dbPath.toString(),
        resourceRoot,
        ServerConfig.FrameMode.FRAMED,
        4096,
        "TestWorld",
        "COMFORTABLE",
        "127.0.0.1",
        "INFO",
        false,
        65389,
        false,
        false,
        "13",
        false,
        6,
        8,
        30,
        15,
        false,
        "",
        solo);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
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
                } catch (Exception ignored) {
                  // Best-effort temp cleanup.
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
