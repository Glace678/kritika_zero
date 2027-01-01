// 【模块职责】端到端验证 PVP/攻城/锦标赛入场下马、受击与施法内存快速短路下马、切图期 0x1089 拒绝及权威移速门禁。
// 【上游入口与下游输出】在隔离临时 SQLite 与 EmbeddedChannel 上驱动 PvpMatchService、PvpPacketHandler、StageTargetDamage、CombatActionRouter、Phase8GameplayRouter 与 FairPlayReportBridge。
// 【线程模型与不变量】所有测试数据完全隔离于临时目录，退出前恢复在线会话供应器并释放通道与数据库；未骑乘受击/施法零 DB 开销。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改坐骑下马门禁或移速接入后编译并运行 org.jfzr.hardening.PvpCombatDismountSpeedGateTest。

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.handler.GameHandler;
import org.jfzr.handler.StageLifecycleRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PvpCombatDismountSpeedGateTest {
  private static final String VILLAGE_STAGE = "Ep01Village01";
  private static final String DUNGEON_STAGE = "ReentryStage01";
  private static final String BIKE_ID = "Vehicle_Gate_Bike";
  private static final int BIKE_HASH = (int) OpcodeHash.hash(BIKE_ID);
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneOffset.UTC);
  private static final Map<String, Float> SPEED_MAP = Map.of(BIKE_ID, 1.45f);

  private static int assertions;

  private PvpCombatDismountSpeedGateTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("pvp-combat-dismount-gate-");
    Path dbPath = root.resolve("gate.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    GameContext ctx = null;
    Database db = null;
    try {
      db = new Database(dbPath.toString(), solo);
      seedBaseDatabase(db);
      ServerConfig cfg = buildConfig(dbPath, resolveResourceRoot(), solo);
      ctx = constructContext(cfg, db);

      verifyPvpStartRoomDismountsParticipants(db, channels);
      verifySiegeEntryDismountsParticipant(db, channels);
      verifyTournamentFinalsDismountsParticipant(db, channels);
      verifyDamagePlayerDismountAndUnmountedZeroDb(ctx, db, dbPath, channels);
      verifySkillCastDismountAndUnmountedZeroDb(ctx, db, dbPath, channels);
      verifyEntryInProgressBlocksMountPacket(ctx, db, channels);
      verifyMoveSpeedAuthorityWiring(db, channels);

      System.out.println("PvpCombatDismountSpeedGateTest PASS assertions=" + assertions);
    } finally {
      PvpMatchService.setOnlineSessionSupplier(null);
      PvpMatchService.setPushListenerForTest(null);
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

  private static void verifyPvpStartRoomDismountsParticipants(
      Database db, List<EmbeddedChannel> channels) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    EmbeddedChannel hostCh = newChannel(channels);
    EmbeddedChannel oppCh = newChannel(channels);
    EmbeddedChannel townCh = newChannel(channels);
    Session host = newTownSession(hostCh, 101, 1001, "pvp_host");
    Session opp = newTownSession(oppCh, 102, 1002, "pvp_opp");
    Session bystander = newTownSession(townCh, 103, 1003, "town_peer");

    mountInTown(db, 101, 1001);
    mountInTown(db, 102, 1002);
    check(readMounted(db, 101) && readMounted(db, 102), "PvP pre-state both mounted");

    List<Packet> pushed = new CopyOnWriteArrayList<>();
    PvpMatchService.setOnlineSessionSupplier(() -> List.of(host, opp, bystander));
    PvpMatchService.setPushListenerForTest((s, p) -> pushed.add(p));
    try {
      int room =
          PvpMatchService.createRoom(
              dao, 101, "pvp_host", "PvpRoom", "1V1", "Arena01", 2, 3, false);
      check(room > 0, "PvP room created");
      check(PvpMatchService.joinRoom(dao, room, 102, "pvp_opp", 2), "PvP opponent joined");
      Map<String, Object> readyOverrides = new HashMap<>();
      PvpMatchService.handlePacket(
          dao, 102, opp, new Packet(PvpMatchService.OP_READY, new byte[0]), readyOverrides);
      check(Integer.valueOf(0).equals(readyOverrides.get("Result")), "OP_READY succeeded");
      Map<String, Object> overrides = new HashMap<>();
      PvpMatchService.handlePacket(
          dao, 101, host, new Packet(PvpMatchService.OP_START_PVP, new byte[0]), overrides);
      check(Integer.valueOf(0).equals(overrides.get("Result")), "OP_START_PVP succeeded");

      check(!host.villageEntry(), "PvP host villageEntry reset to false");
      check(!opp.villageEntry(), "PvP opponent villageEntry reset to false");
      check(bystander.villageEntry(), "town bystander villageEntry unchanged");
      check(!readMounted(db, 101), "PvP host DB mounted=0");
      check(!readMounted(db, 102), "PvP opponent DB mounted=0");
      check(!VehicleValidationService.isMountedInMemory(101), "PvP host memory cleared");
      check(!VehicleValidationService.isMountedInMemory(102), "PvP opponent memory cleared");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, host, SPEED_MAP, FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "PvP host move speed multiplier == 1.0");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, opp, SPEED_MAP, FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "PvP opponent move speed multiplier == 1.0");

      List<Packet> hostPkts = drainRidePackets(hostCh);
      List<Packet> oppPkts = drainRidePackets(oppCh);
      List<Packet> townPkts = drainRidePackets(townCh);
      check(hostPkts.size() >= 1 && containsDismount(hostPkts, 1001), "PvP host got dismount pkt");
      check(oppPkts.size() >= 1 && containsDismount(oppPkts, 1002), "PvP opp got dismount pkt");
      check(
          containsDismount(townPkts, 1001) && containsDismount(townPkts, 1002),
          "town bystander got both dismount broadcasts");
    } finally {
      PvpMatchService.setOnlineSessionSupplier(null);
      PvpMatchService.setPushListenerForTest(null);
      execSql(db, "DELETE FROM pvp_room_member", "DELETE FROM pvp_room");
    }
  }

  private static void verifySiegeEntryDismountsParticipant(
      Database db, List<EmbeddedChannel> channels) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel townCh = newChannel(channels);
    Session rider = newTownSession(riderCh, 201, 2001, "siege_rider");
    Session bystander = newTownSession(townCh, 202, 2002, "siege_peer");

    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS game_guild ("
            + "id INTEGER PRIMARY KEY, name TEXT, level INTEGER NOT NULL, novice INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS guild_member ("
            + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, grade TEXT NOT NULL, "
            + "PRIMARY KEY (guild_id, character_id))",
        "INSERT OR REPLACE INTO game_guild(id, name, level, novice) VALUES (5001, 'SiegeGuild', 10, 0)",
        "INSERT OR REPLACE INTO guild_member(guild_id, character_id, grade) VALUES (5001, 201, 'MASTER')");
    mountInTown(db, 201, 2001);
    check(readMounted(db, 201), "Siege pre-state mounted");

    PvpMatchService.setOnlineSessionSupplier(() -> List.of(rider, bystander));
    try {
      byte[] siegeBody = new PacketWriter().u32(1).u64(5001L).u8(0).toByteArray();
      Map<String, Object> overrides = new HashMap<>();
      PvpMatchService.handlePacket(
          dao,
          201,
          rider,
          new Packet(PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeBody),
          overrides);
      check(Integer.valueOf(0).equals(overrides.get("Result")), "OP_JOIN_SIEGE_ENTRY succeeded");
      check(!rider.villageEntry(), "Siege rider villageEntry reset to false");
      check(!readMounted(db, 201), "Siege rider DB mounted=0");
      check(!VehicleValidationService.isMountedInMemory(201), "Siege rider memory cleared");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, rider, SPEED_MAP, FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "Siege rider move speed multiplier == 1.0");
      check(containsDismount(drainRidePackets(riderCh), 2001), "Siege rider got dismount pkt");
      check(containsDismount(drainRidePackets(townCh), 2001), "Siege town peer got dismount pkt");
    } finally {
      PvpMatchService.setOnlineSessionSupplier(null);
      execSql(
          db,
          "DELETE FROM pvp_guild_siege_entry",
          "DELETE FROM pvp_room_member",
          "DELETE FROM pvp_room");
    }
  }

  private static void verifyTournamentFinalsDismountsParticipant(
      Database db, List<EmbeddedChannel> channels) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel townCh = newChannel(channels);
    Session rider = newTownSession(riderCh, 301, 3001, "tourn_rider");
    Session bystander = newTownSession(townCh, 302, 3002, "tourn_peer");

    try (Connection conn = db.open()) {
      PvpMatchService.ensureSchema(conn);
    }
    long now = System.currentTimeMillis();
    execSql(
        db,
        "INSERT OR REPLACE INTO pvp_tournament_entry("
            + "season_id, character_id, player_name, state, prelim_wins, room_serial, "
            + "reward_claimed, updated_at) "
            + "VALUES (1, 301, 'tourn_rider', 'QUALIFIED_FINALS', 2, 0, 0, "
            + now
            + ")",
        "INSERT OR REPLACE INTO pvp_tournament_match("
            + "match_id, season_id, round_number, slot_index, red_character_id, red_player_name, "
            + "blue_character_id, blue_player_name, room_serial, state, winner_character_id, "
            + "started_at, updated_at) "
            + "VALUES (77, 1, 1, 1, 301, 'tourn_rider', 302, 'tourn_peer', 0, 'SCHEDULED', 0, 0, "
            + now
            + ")");

    mountInTown(db, 301, 3001);
    check(readMounted(db, 301), "Tournament pre-state mounted");

    PvpMatchService.setOnlineSessionSupplier(() -> List.of(rider, bystander));
    try {
      Map<String, Object> overrides = new HashMap<>();
      PvpMatchService.handlePacket(
          dao,
          301,
          rider,
          new Packet(PvpMatchService.OP_JOIN_FINALS_ROOM, new byte[0]),
          overrides);
      check(Integer.valueOf(0).equals(overrides.get("Result")), "OP_JOIN_FINALS_ROOM succeeded");
      check(!rider.villageEntry(), "Tournament rider villageEntry reset to false");
      check(!readMounted(db, 301), "Tournament rider DB mounted=0");
      check(!VehicleValidationService.isMountedInMemory(301), "Tournament rider memory cleared");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(db, rider, SPEED_MAP, FIXED_CLOCK)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "Tournament rider move speed multiplier == 1.0");
      check(containsDismount(drainRidePackets(riderCh), 3001), "Tournament rider got dismount pkt");
      check(
          containsDismount(drainRidePackets(townCh), 3001),
          "Tournament town peer got dismount pkt");
    } finally {
      PvpMatchService.setOnlineSessionSupplier(null);
      execSql(
          db,
          "DELETE FROM pvp_tournament_match",
          "DELETE FROM pvp_tournament_entry",
          "DELETE FROM pvp_room_member",
          "DELETE FROM pvp_room");
    }
  }

  private static void verifyDamagePlayerDismountAndUnmountedZeroDb(
      GameContext ctx, Database db, Path dbPath, List<EmbeddedChannel> channels) throws Exception {
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel peerCh = newChannel(channels);
    Session rider = registerOwnedSession(ctx, riderCh, 101, 1001, VILLAGE_STAGE, true);
    registerOwnedSession(ctx, peerCh, 102, 1002, VILLAGE_STAGE, true);
    rider.actorStatusValues(Map.of("MaxHp", 1000.0));
    rider.combatPlayerHp(1000.0);

    // Mount through handleRideVehicle so ctx + session are bound in memory
    var mountRes =
        VehicleValidationService.handleRideVehicle(
            ctx,
            rider,
            rideRequest(BIKE_HASH),
            (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
    check(mountRes.allowed(), "damage test mount allowed");
    drainRidePackets(riderCh);
    drainRidePackets(peerCh);

    // Invoke StageTargetDamage.damageTarget on player
    Class<?> stdClass = Class.forName("org.jfzr.protocol.StageTargetDamage");
    Method damageTarget =
        stdClass.getDeclaredMethod(
            "damageTarget",
            StageCombatState.class,
            Session.class,
            int.class,
            int.class,
            double.class,
            long.class);
    damageTarget.setAccessible(true);
    double hpAfter =
        (double)
            damageTarget.invoke(
                null, rider.stageRoom().combat(), rider, 1001, 9001, 50.0, 1_000_000_000L);
    check(hpAfter == 950.0, "damagePlayer reduced HP to 950.0");
    check(!readMounted(db, 101), "damagePlayer cleared DB mounted=0");
    check(!VehicleValidationService.isMountedInMemory(101), "damagePlayer cleared memory flag");
    check(
        containsDismount(drainRidePackets(riderCh), 1001),
        "damagePlayer sent dismount pkt to rider");
    check(
        containsDismount(drainRidePackets(peerCh), 1001),
        "damagePlayer broadcast dismount pkt to peer");

    // Unmounted fast-path: hold exclusive SQLite write lock -> damagePlayer must NOT touch DB
    try (Connection lockConn = openWriteLock(dbPath)) {
      double hpAfter2 =
          (double)
              damageTarget.invoke(
                  null, rider.stageRoom().combat(), rider, 1001, 9001, 25.0, 5_000_000_000L);
      check(hpAfter2 == 925.0, "unmounted damagePlayer succeeded under DB write lock (0 DB)");
      check(drainRidePackets(riderCh).isEmpty(), "unmounted damagePlayer emits 0 dismount pkts");
      rollbackLock(lockConn);
    }
    clearSessions(ctx, channels);
  }

  private static void verifySkillCastDismountAndUnmountedZeroDb(
      GameContext ctx, Database db, Path dbPath, List<EmbeddedChannel> channels) throws Exception {
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel peerCh = newChannel(channels);
    Session rider = registerOwnedSession(ctx, riderCh, 101, 1001, VILLAGE_STAGE, true);
    Session peer = registerOwnedSession(ctx, peerCh, 102, 1002, VILLAGE_STAGE, true);
    rider.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    rider.combatPlayerHp(1000.0);
    rider.combatPlayerMp(500.0);

    var mountRes =
        VehicleValidationService.handleRideVehicle(
            ctx,
            rider,
            rideRequest(BIKE_HASH),
            (s, p) -> Phase8GameplayRouter.broadcastToSameStage(ctx, s, p));
    check(mountRes.allowed(), "skill test mount allowed");
    drainRidePackets(riderCh);
    drainRidePackets(peerCh);

    // Transition session into combat state without clearing mount (simulates forged/stale mount)
    rider.villageEntry(false);
    rider.currentStage(DUNGEON_STAGE);
    rider.dungeonRunId("run-skill-gate");
    peer.villageEntry(false);
    peer.currentStage(DUNGEON_STAGE);
    peer.dungeonRunId("run-skill-gate");

    GameHandler gameHandler = new GameHandler(ctx);
    Method applySkill =
        CombatActionRouter.class.getDeclaredMethod(
            "applySkillAndPublishMana", GameHandler.class, Session.class, Packet.class);
    applySkill.setAccessible(true);

    Packet skillPkt = buildUseSkillPacket(12345);
    applySkill.invoke(null, gameHandler, rider, skillPkt);

    check(!readMounted(db, 101), "applySkillAndPublishMana cleared DB mounted=0");
    check(!VehicleValidationService.isMountedInMemory(101), "applySkill cleared memory flag");
    check(
        containsDismount(drainRidePackets(riderCh), 1001),
        "applySkill sent dismount pkt to caster");
    check(
        containsDismount(drainRidePackets(peerCh), 1001),
        "applySkill broadcast dismount pkt to same-run peer");

    // Unmounted fast-path under exclusive DB write lock -> zero DB overhead
    try (Connection lockConn = openWriteLock(dbPath)) {
      applySkill.invoke(null, gameHandler, rider, buildUseSkillPacket(12346));
      check(drainRidePackets(riderCh).isEmpty(), "unmounted skill cast emits 0 dismount pkts");
      rollbackLock(lockConn);
    }
    clearSessions(ctx, channels);
  }

  private static void verifyEntryInProgressBlocksMountPacket(
      GameContext ctx, Database db, List<EmbeddedChannel> channels) throws Exception {
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel peerCh = newChannel(channels);
    Session rider = registerOwnedSession(ctx, riderCh, 101, 1001, VILLAGE_STAGE, true);
    registerOwnedSession(ctx, peerCh, 102, 1002, VILLAGE_STAGE, true);

    Method tryAcquire =
        StageLifecycleRouter.class.getDeclaredMethod("tryAcquireEntry", Session.class);
    Method clearEntry =
        StageLifecycleRouter.class.getDeclaredMethod("clearEntryInProgress", Session.class);
    tryAcquire.setAccessible(true);
    clearEntry.setAccessible(true);

    Method handleMethod =
        Phase8GameplayRouter.class.getDeclaredMethod(
            "handle", GameContext.class, Session.class, Packet.class);
    handleMethod.setAccessible(true);

    check((boolean) tryAcquire.invoke(null, rider), "acquired entry-in-progress");
    check(StageLifecycleRouter.isEntryInProgress(rider), "isEntryInProgress true");
    try {
      boolean handled = (boolean) handleMethod.invoke(null, ctx, rider, rideRequest(BIKE_HASH));
      check(handled, "Phase8GameplayRouter consumed 0x1089 during entry-in-progress");
      List<Packet> riderPkts = drainRidePackets(riderCh);
      check(riderPkts.size() == 1, "entry-in-progress single rejection reply");
      checkRidePacket(
          riderPkts.get(0),
          VehicleValidationService.RESULT_SCENE_FORBIDDEN,
          1001,
          0,
          "entry-in-progress mount rejected with RESULT_SCENE_FORBIDDEN");
      check(drainRidePackets(peerCh).isEmpty(), "entry-in-progress 0 peer broadcasts");
      check(!readMounted(db, 101), "entry-in-progress 0 DB mount writes");
    } finally {
      clearEntry.invoke(null, rider);
    }

    check(!StageLifecycleRouter.isEntryInProgress(rider), "isEntryInProgress cleared");
    boolean handledAfter = (boolean) handleMethod.invoke(null, ctx, rider, rideRequest(BIKE_HASH));
    check(handledAfter, "mount handled after entry-in-progress cleared");
    List<Packet> okPkts = drainRidePackets(riderCh);
    check(okPkts.size() == 1, "mount allowed reply after entry cleared");
    checkRidePacket(
        okPkts.get(0), VehicleValidationService.RESULT_OK, 1001, BIKE_HASH, "town mount ok");
    VehicleValidationService.clearRideStateOnSceneChange(db, 101, false);
    clearSessions(ctx, channels);
  }

  private static void verifyMoveSpeedAuthorityWiring(Database db, List<EmbeddedChannel> channels)
      throws Exception {
    EmbeddedChannel ch = newChannel(channels);
    Session session = newTownSession(ch, 101, 1001, "speed_rider");
    MovementConsistencyValidator.Authority base =
        new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);

    mountInTown(db, 101, 1001);
    var townAuth =
        FairPlayReportBridge.resolveMoveSpeedAuthority(db, session, base, SPEED_MAP, FIXED_CLOCK);
    check(
        Math.abs(townAuth.base() - 600.0 * 1.45) < 1e-3,
        "authorized town mounted scales authority base by 1.45");

    // Non-town (dungeon/combat) -> strictly 1.0x
    session.villageEntry(false);
    var dungeonAuth =
        FairPlayReportBridge.resolveMoveSpeedAuthority(db, session, base, SPEED_MAP, FIXED_CLOCK);
    check(
        Math.abs(dungeonAuth.base() - 600.0) < 1e-6,
        "dungeon authority strictly 1.0x even if DB row still mounted");

    // Town session but in active PvP room -> strictly 1.0x
    session.villageEntry(true);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    int roomSerial =
        PvpMatchService.createRoom(
            dao, 101, "speed_rider", "SpeedRoom", "1V1", "Arena01", 2, 3, false);
    execSql(
        db,
        "UPDATE pvp_room SET is_playing=1, state='PLAYING' WHERE room_serial=" + roomSerial);
    try {
      var pvpAuth =
          FairPlayReportBridge.resolveMoveSpeedAuthority(db, session, base, SPEED_MAP, FIXED_CLOCK);
      check(Math.abs(pvpAuth.base() - 600.0) < 1e-6, "active PvP authority strictly 1.0x");
    } finally {
      execSql(db, "DELETE FROM pvp_room_member", "DELETE FROM pvp_room");
    }

    // End-to-end checkPosition in combat rejects speedhack (> 1.0x authority)
    session.villageEntry(false);
    Signal s1 = FairPlayReportBridge.checkPosition(db, session, new float[] {0f, 0f, 0f}, 1000L);
    check(s1.allowedEvent(), "initial position accepted");
    Signal s2 =
        FairPlayReportBridge.checkPosition(db, session, new float[] {50000f, 0f, 0f}, 1100L);
    check(!s2.allowedEvent(), "speed/teleport violation flagged in combat");

    VehicleValidationService.clearRideStateOnSceneChange(db, 101, false);
  }

  private static void mountInTown(Database db, long charId, int serial) {
    var outcome =
        VehicleValidationService.validateAndBuild(
            db, charId, serial, BIKE_HASH, true, true, FIXED_CLOCK);
    check(outcome.allowed() && outcome.vehicleHash() == BIKE_HASH, "mountInTown char=" + charId);
  }

  private static boolean readMounted(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT mounted FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) != 0;
      }
    }
  }

  private static boolean containsDismount(List<Packet> packets, int serial) {
    for (Packet pkt : packets) {
      if (pkt.opcode() != VehicleValidationService.OP_RIDE_VEHICLE) {
        continue;
      }
      PacketReader r = new PacketReader(pkt.body());
      int result = (int) r.u32();
      int pktSerial = (int) r.u32();
      int hash = (int) r.u32();
      if (result == VehicleValidationService.RESULT_OK && pktSerial == serial && hash == 0) {
        return true;
      }
    }
    return false;
  }

  private static Packet rideRequest(int vehicleHash) {
    byte[] payload = new PacketWriter().u32(0).u32(999999).u32(vehicleHash).toByteArray();
    return wrapNativeEnvelope(VehicleValidationService.OP_RIDE_VEHICLE, payload);
  }

  private static Packet buildUseSkillPacket(int skillHash) {
    byte[] payload =
        new PacketWriter().u32(skillHash).u32(0).u32(0).u32(0).u16(0).toByteArray();
    return wrapNativeEnvelope(0x5212, payload);
  }

  private static Packet wrapNativeEnvelope(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int crc = computeEnvelopeCrc(opcode, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int computeEnvelopeCrc(int opcode, byte[] body) {
    int[] table = new int[256];
    for (int i = 0; i < 256; i++) {
      int r = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        r = (r & 0x8000) != 0 ? ((r << 1) ^ 0x8005) : (r << 1);
      }
      table[i] = r & 0xFFFF;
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
    for (int b : header) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (b & 0xFF)];
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (body[i] & 0xFF)];
    }
    return crc & 0xFFFF;
  }

  private static Session newTownSession(
      EmbeddedChannel ch, int charId, int serial, String account) {
    Session s = new Session("gate-" + charId, ch, Stage.GAME);
    s.account(account);
    s.accountId(charId);
    s.characterId(charId);
    s.playerSelected(true);
    s.playerSerial(serial);
    s.villageEntry(true);
    s.currentStage(VILLAGE_STAGE);
    s.combatPlayerHp(1000.0);
    return s;
  }

  private static Session registerOwnedSession(
      GameContext ctx,
      EmbeddedChannel ch,
      int charId,
      int serial,
      String stage,
      boolean villageEntry) {
    Session s = new Session("owned-" + charId + "-" + serial, ch, Stage.GAME);
    s.account("acc_" + charId);
    s.accountId(charId);
    s.characterId(charId);
    s.playerSelected(true);
    s.playerSerial(serial);
    s.villageEntry(villageEntry);
    s.currentStage(stage);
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

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static List<Packet> drainRidePackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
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

  private static void checkRidePacket(
      Packet pkt, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(
        pkt != null && pkt.opcode() == VehicleValidationService.OP_RIDE_VEHICLE,
        label + " opcode");
    PacketReader r = new PacketReader(pkt.body());
    int result = (int) r.u32();
    int serial = (int) r.u32();
    int hash = (int) r.u32();
    check(result == expectedResult, label + " result=" + result + " expected=" + expectedResult);
    check(serial == expectedSerial, label + " serial=" + serial + " expected=" + expectedSerial);
    check(hash == expectedHash, label + " hash=" + hash + " expected=" + expectedHash);
  }

  private static Connection openWriteLock(Path dbPath) throws Exception {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
    }
    return conn;
  }

  private static void rollbackLock(Connection conn) {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    } catch (Exception ignored) {
    }
  }

  private static void seedBaseDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      VehicleValidationService.ensureSchema(conn);
      PvpMatchService.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo ("
              + "Id TEXT PRIMARY KEY, StageType TEXT NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES ('"
              + VILLAGE_STAGE
              + "', 'VILLAGE')");
      st.execute(
          "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES ('"
              + DUNGEON_STAGE
              + "', 'NORMAL')");
      for (int id : new int[] {101, 102, 103, 201, 202, 301, 302}) {
        st.execute(
            "INSERT OR REPLACE INTO account(id, login, password_hash) VALUES ("
                + id
                + ", 'acc_"
                + id
                + "', '')");
        st.execute(
            "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
                + "VALUES ("
                + id
                + ", "
                + id
                + ", 0, 'Hero_"
                + id
                + "', 1, 70, 0)");
        st.execute(
            "INSERT OR REPLACE INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES ("
                + id
                + ", '"
                + BIKE_ID
                + "', "
                + (9000 + id)
                + ")");
      }
    }
  }

  private static void execSql(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static String resolveResourceRoot() {
    Path candidate = Path.of("..", "resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
      return candidate.toString();
    }
    return Path.of("resource-minimal").toAbsolutePath().normalize().toString();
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

  private static GameContext constructContext(ServerConfig cfg, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(cfg, db);
  }

  private static void check(boolean cond, String msg) {
    assertions++;
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
              });
    }
  }
}
