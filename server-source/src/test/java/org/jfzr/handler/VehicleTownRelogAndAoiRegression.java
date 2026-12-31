// 【模块职责】端到端无头回归验证城镇坐骑重登恢复、跨城镇保持、AOI 视野外观同步、过期/副本零泄漏及城镇移速缓存闭环。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动真实 GameHandler、StageLoadRouter、TownServiceRouter、CrossStageTransfer 与 VillagePositionStream。
// 【线程模型与不变量】所有状态隔离于独立临时 SQLite 与内存 Channel；测试结束释放资源并删除临时目录；零外部资源依赖。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖场景 A-E；修改城镇载具恢复或移速校验后编译并运行 org.jfzr.handler.VehicleTownRelogAndAoiRegression。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.game.TownTravelSync;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleOtherPlayerNativeCodec;
import org.jfzr.protocol.RoleScenePlayerNativeCodec;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class VehicleTownRelogAndAoiRegression {
  private static final String VILLAGE_A = "Ep01Village01";
  private static final String VILLAGE_B = "Ep01Village02";
  private static final String DUNGEON = "ReentryStage01";
  private static final String BIKE_ID = "Vehicle_Perm_Bike";
  private static final String TIMED_ID = "Vehicle_Char_Timed";
  private static final int OP_STAGE_LOAD_REQUEST = 0xFE97;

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

  private VehicleTownRelogAndAoiRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path root = Files.createTempDirectory("vehicle-town-relog-aoi-");
    Path resources = root.resolve("res");
    Path dbPath = root.resolve("test.db");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    List<EmbeddedChannel> channels = new ArrayList<>();
    GameContext ctx = null;
    Database db = null;
    try {
      writeMinimalResources(resources);
      db = new Database(dbPath.toString(), solo);
      seedDb(db);
      ServerConfig config = buildConfig(dbPath, resources.toString(), solo);
      NpcClassifier.bindSources(resources.toString(), db);
      WaveSpawner.bindResourceRoot(resources.toString());
      ctx = constructContext(config, db);
      var calcKeys =
          ctx.playerStatuses().calculate("WARRIOR", 10, ctx.equipment().snapshot(1L)).values().keySet();
      try (Connection c = db.open();
          var ps =
              c.prepareStatement(
                  "INSERT OR IGNORE INTO role_protocol_status_type(status_key, status_type) VALUES (?, 'Float')")) {
        for (String key : calcKeys) {
          ps.setString(1, key);
          ps.executeUpdate();
        }
      }
      GameHandler handler = new GameHandler(ctx);

      verifyScenarioARelogRestore(ctx, handler, db, channels);
      verifyScenarioBCrossTownPreserve(ctx, handler, db, channels);
      verifyScenarioCAoiPeerSync(ctx, handler, db, channels);
      verifyScenarioDExpiryRevokeAndDungeonZeroLeak(ctx, handler, db, channels);
      verifyScenarioEMoveSpeedCacheAndZeroDdl(ctx, db, root, channels);
      System.out.println("VehicleTownRelogAndAoiRegression PASS assertions=" + assertions);
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
      if (ctx != null) {
        ctx.close();
      } else if (db != null) {
        db.close();
      }
      NpcClassifier.bindDatabase(null);
      deleteRecursively(root);
    }
  }

  private static void verifyScenarioARelogRestore(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh1 = newChannel(channels);
    EmbeddedChannel peerBCh = newChannel(channels);
    Session rider1 = registerVillageSession(ctx, riderCh1, 1, VILLAGE_A, true);
    Session peerB = registerVillageSession(ctx, peerBCh, 2, VILLAGE_A, false);
    StageLoadRouter.onStageLoadRequest(handler, peerB, stageLoadRequest());
    drainAll(peerBCh);

    var mounted = VehicleValidationService.validateAndBuild(db, 1L, rider1.playerSerial(), bikeHash);
    check(mounted.allowed() && mounted.vehicleHash() == bikeHash, "A: player A mounts in village A");
    ctx.sessions().remove(rider1);
    riderCh1.close();

    EmbeddedChannel riderCh2 = newChannel(channels);
    Session rider2 = registerVillageSession(ctx, riderCh2, 1, VILLAGE_A, false);
    StageLoadRouter.onStageLoadRequest(handler, rider2, stageLoadRequest());

    List<Packet> riderPackets = drainPackets(riderCh2);
    Packet identityPkt = firstByOpcode(riderPackets, RoleScenePlayerNativeCodec.OPCODE);
    check(identityPkt != null, "A: relogged player A received 0x1DD9");
    Map<String, Object> playerMap = decodePlayerMap(RoleScenePlayerNativeCodec.decode(identityPkt.body()));
    check(
        asLong(playerMap.get("VehicleHash")) == Integer.toUnsignedLong(bikeHash),
        "A: 0x1DD9 VehicleHash matches mounted bike");
    check(asLong(playerMap.get("VehicleSerial")) == 0L, "A: 0x1DD9 VehicleSerial is 0L");

    List<Packet> peerBRides = filterByOpcode(drainPackets(peerBCh), VehicleValidationService.OP_RIDE_VEHICLE);
    check(peerBRides.size() == 1, "A: online peer B received 0x1089 restore broadcast");
    checkRidePacket(
        peerBRides.get(0),
        VehicleValidationService.RESULT_OK,
        rider2.playerSerial(),
        bikeHash,
        "A: peer B 0x1089");
    clearSessions(ctx, channels);
  }

  private static void verifyScenarioBCrossTownPreserve(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel villageBPeerCh = newChannel(channels);
    Session rider = registerVillageSession(ctx, riderCh, 1, VILLAGE_A, false);
    Session villageBPeer = registerVillageSession(ctx, villageBPeerCh, 2, VILLAGE_B, false);
    StageLoadRouter.onStageLoadRequest(handler, rider, stageLoadRequest());
    StageLoadRouter.onStageLoadRequest(handler, villageBPeer, stageLoadRequest());
    drainAll(riderCh);
    drainAll(villageBPeerCh);

    var mounted = VehicleValidationService.validateAndBuild(db, 1L, rider.playerSerial(), bikeHash);
    check(mounted.allowed(), "B: mount before cross-town transfer");

    TownTravelSync.completeVillageTravel(ctx, rider, VILLAGE_B, "Sector01");
    drainAll(riderCh);
    drainAll(villageBPeerCh);
    check(("1:" + bikeHash + ":" + BIKE_ID).equals(readRideState(db, 1L)), "B: ride state preserved in DB");

    StageLoadRouter.onStageLoadRequest(handler, rider, stageLoadRequest());
    List<Packet> riderPackets = drainPackets(riderCh);
    Packet identityPkt = firstByOpcode(riderPackets, RoleScenePlayerNativeCodec.OPCODE);
    check(identityPkt != null, "B: player A received 0x1DD9 in village B");
    Map<String, Object> playerMap = decodePlayerMap(RoleScenePlayerNativeCodec.decode(identityPkt.body()));
    check(
        asLong(playerMap.get("VehicleHash")) == Integer.toUnsignedLong(bikeHash),
        "B: 0x1DD9 in village B carries VehicleHash");
    check(asLong(playerMap.get("VehicleSerial")) == 0L, "B: 0x1DD9 VehicleSerial is 0L");

    List<Packet> peerRides =
        filterByOpcode(drainPackets(villageBPeerCh), VehicleValidationService.OP_RIDE_VEHICLE);
    check(peerRides.size() == 1, "B: village B peer received 0x1089 sync");
    checkRidePacket(
        peerRides.get(0),
        VehicleValidationService.RESULT_OK,
        rider.playerSerial(),
        bikeHash,
        "B: village B peer 0x1089");
    clearSessions(ctx, channels);
  }

  private static void verifyScenarioCAoiPeerSync(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    Session rider = registerVillageSession(ctx, riderCh, 1, VILLAGE_A, false);
    StageLoadRouter.onStageLoadRequest(handler, rider, stageLoadRequest());
    drainAll(riderCh);

    var mounted = VehicleValidationService.validateAndBuild(db, 1L, rider.playerSerial(), bikeHash);
    check(mounted.allowed(), "C: player A mounted before player C enters");

    EmbeddedChannel viewerCh = newChannel(channels);
    Session viewer = registerVillageSession(ctx, viewerCh, 3, VILLAGE_A, false);
    StageLoadRouter.onStageLoadRequest(handler, viewer, stageLoadRequest());

    List<Packet> viewerPackets = drainPackets(viewerCh);
    int otherIdx = indexByOpcode(viewerPackets, RoleOtherPlayerNativeCodec.OPCODE);
    check(otherIdx >= 0, "C: late-joining player C received 0x5EEB");
    Map<String, Object> otherPlayer =
        decodePlayerMap(RoleOtherPlayerNativeCodec.decode(viewerPackets.get(otherIdx).body()));
    check(
        asLong(otherPlayer.get("VehicleHash")) == Integer.toUnsignedLong(bikeHash),
        "C: 0x5EEB Player.VehicleHash matches player A bike");
    check(asLong(otherPlayer.get("VehicleSerial")) == 0L, "C: 0x5EEB Player.VehicleSerial is 0L");

    List<Packet> viewerRides = filterByOpcode(viewerPackets, VehicleValidationService.OP_RIDE_VEHICLE);
    check(viewerRides.size() == 1, "C: player C received unicast 0x1089 for player A");
    checkRidePacket(
        viewerRides.get(0),
        VehicleValidationService.RESULT_OK,
        rider.playerSerial(),
        bikeHash,
        "C: player C unicast 0x1089");
    int rideIdx = indexByOpcode(viewerPackets, VehicleValidationService.OP_RIDE_VEHICLE);
    check(rideIdx > otherIdx, "C: unicast 0x1089 follows 0x5EEB");
    clearSessions(ctx, channels);
  }

  private static void verifyScenarioDExpiryRevokeAndDungeonZeroLeak(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int timedHash = (int) OpcodeHash.hash(TIMED_ID);
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    long futureExpire = Instant.now().getEpochSecond() + 3600L;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (1, '" + TIMED_ID + "', " + futureExpire + ")");
    }
    var mounted = VehicleValidationService.validateAndBuild(db, 1L, 1001, timedHash);
    check(mounted.allowed(), "D: mount timed vehicle before offline expiry");

    // Simulate offline expiry
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE p14_character_vehicle SET expire_at=1 WHERE character_id=1 AND vehicle_id='"
              + TIMED_ID + "'");
    }

    EmbeddedChannel peerCh = newChannel(channels);
    Session peer = registerVillageSession(ctx, peerCh, 2, VILLAGE_A, false);
    StageLoadRouter.onStageLoadRequest(handler, peer, stageLoadRequest());
    drainAll(peerCh);

    EmbeddedChannel relogCh = newChannel(channels);
    Session relog = registerVillageSession(ctx, relogCh, 1, VILLAGE_A, false);
    StageLoadRouter.onStageLoadRequest(handler, relog, stageLoadRequest());

    Packet identityPkt = firstByOpcode(drainPackets(relogCh), RoleScenePlayerNativeCodec.OPCODE);
    check(identityPkt != null, "D: expired relog received 0x1DD9");
    Map<String, Object> playerMap = decodePlayerMap(RoleScenePlayerNativeCodec.decode(identityPkt.body()));
    check(asLong(playerMap.get("VehicleHash")) == 0L, "D: expired relog 0x1DD9 VehicleHash is 0L");
    check("0:0:".equals(readRideState(db, 1L)), "D: expired relog auto-dismounted DB row");
    check(
        filterByOpcode(drainPackets(peerCh), VehicleValidationService.OP_RIDE_VEHICLE).isEmpty(),
        "D: expired relog sends 0 invalid 0x1089 broadcasts to peer");

    // Dungeon zero-leak check for both 0x1DD9 and 0x5EEB
    check(
        VehicleValidationService.validateAndBuild(db, 1L, relog.playerSerial(), bikeHash).allowed(),
        "D: remount bike before dungeon projection check");
    RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
    CharacterDao.Character ch1 = ctx.characters().findById(1L);
    relog.villageEntry(false);
    RoleBusinessFrames.Scene dungeonScene = frames.scene(relog, new float[] {0f, 0f, 0f});
    RoleBusinessFrames.Snapshot dungeonSnap = frames.snapshot(relog.account(), ch1, false);
    Map<String, Object> dungeonSelf =
        decodePlayerMap(
            RoleScenePlayerNativeCodec.decode(frames.scenePlayer(dungeonSnap, dungeonScene, relog).body()));
    Map<String, Object> dungeonOther =
        decodePlayerMap(
            RoleOtherPlayerNativeCodec.decode(frames.otherPlayer(dungeonSnap, dungeonScene).body()));
    check(asLong(dungeonSelf.get("VehicleHash")) == 0L, "D: dungeon 0x1DD9 VehicleHash is 0L");
    check(asLong(dungeonOther.get("VehicleHash")) == 0L, "D: dungeon 0x5EEB VehicleHash is 0L");
    clearSessions(ctx, channels);
  }

  private static void verifyScenarioEMoveSpeedCacheAndZeroDdl(
      GameContext ctx, Database db, Path root, List<EmbeddedChannel> channels) throws Exception {
    int timedHash = (int) OpcodeHash.hash(TIMED_ID);
    MutableClock vehicleClock = new MutableClock(1000L);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p14_character_vehicle(character_id, vehicle_id, expire_at) "
              + "VALUES (1, '" + TIMED_ID + "', 2000)");
    }
    VehicleValidationService.invalidateMoveSpeedCache(1L);

    EmbeddedChannel riderCh = newChannel(channels);
    Session rider = registerVillageSession(ctx, riderCh, 1, VILLAGE_A, true);
    rider.identityFrameSent(true);
    RoleBusinessFrames.Scene scene =
        new RoleBusinessFrames.Scene(
            rider.playerSerial(), 1, 1, "PLAYER", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, 1, true, true);
    rider.sceneIdentity(scene);
    rider.scenePosition(new float[] {0f, 0f, 0f});
    rider.sceneDirection(new float[] {0f, 0f, 1f});

    Map<String, Float> staticMultipliers = Map.of(TIMED_ID, 1.5f);
    AtomicLong nanoClock = new AtomicLong(1_000_000_000L);
    double unitsPerMetre = 10.0;
    double burstMetres = Double.parseDouble(System.getProperty("jfzr.p14.aoi.burstMetres", "15.0"));
    double maxSpeedMps = Double.parseDouble(System.getProperty("jfzr.p14.aoi.maxSpeedMps", "35.0"));
    VillagePositionStream boostedStream =
        new VillagePositionStream(
            ctx.sessions(),
            (s, p) -> {},
            nanoClock::get,
            unitsPerMetre,
            s ->
                VehicleValidationService.cachedTownMoveSpeedMultiplier(
                    db, s, staticMultipliers, vehicleClock));

    // Seed initial accepted position and exhaust burst budget cleanly
    float burstUnits = (float) (burstMetres * unitsPerMetre);
    float step135 = (float) (maxSpeedMps * 1.35 * unitsPerMetre);
    check(
        VehicleValidationService.validateAndBuild(db, 1L, rider.playerSerial(), timedHash, vehicleClock)
            .allowed(),
        "E: mount timed vehicle at t=1000");
    boostedStream.broadcastPositionSync(rider, new float[] {0f, 0f, 0f}, 1);
    boostedStream.broadcastPositionSync(rider, new float[] {burstUnits, 0f, 0f}, 2);
    nanoClock.addAndGet(1_000_000_000L);
    boostedStream.broadcastPositionSync(rider, new float[] {burstUnits + step135, 0f, 0f}, 3);
    check(
        Math.abs(rider.scenePosition()[0] - (burstUnits + step135)) < 1e-3f,
        "E: mounted 1.35*maxSpeedMps accepted with 1.5f static multiplier");

    // Advance clock past expiry (t=1000 -> t=2500) -> cache drops back to 1.0f -> 1.35*maxSpeedMps rejected
    vehicleClock.advanceSeconds(1500L);
    nanoClock.addAndGet(1_000_000_000L);
    float beforeExpireX = rider.scenePosition()[0];
    boostedStream.broadcastPositionSync(rider, new float[] {beforeExpireX + step135, 0f, 0f}, 4);
    check(
        Math.abs(rider.scenePosition()[0] - beforeExpireX) < 1e-3f,
        "E: expired mount 1.35*maxSpeedMps rejected via O(1) cache expiry");

    // Remount permanent bike with 1.5f map, then explicit dismount -> 1.35*maxSpeedMps rejected
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    Map<String, Float> bikeMultipliers = Map.of(BIKE_ID, 1.5f);
    VillagePositionStream dismountStream =
        new VillagePositionStream(
            ctx.sessions(),
            (s, p) -> {},
            nanoClock::get,
            unitsPerMetre,
            s ->
                VehicleValidationService.cachedTownMoveSpeedMultiplier(
                    db, s, bikeMultipliers, vehicleClock));
    rider.scenePosition(new float[] {0f, 0f, 0f});
    VehicleValidationService.validateAndBuild(db, 1L, rider.playerSerial(), bikeHash, vehicleClock);
    dismountStream.broadcastPositionSync(rider, new float[] {0f, 0f, 0f}, 10);
    dismountStream.broadcastPositionSync(rider, new float[] {burstUnits, 0f, 0f}, 11);
    VehicleValidationService.validateAndBuild(db, 1L, rider.playerSerial(), 0, vehicleClock);
    nanoClock.addAndGet(1_000_000_000L);
    dismountStream.broadcastPositionSync(rider, new float[] {burstUnits + step135, 0f, 0f}, 12);
    check(
        Math.abs(rider.scenePosition()[0] - burstUnits) < 1e-3f,
        "E: dismounted 1.35*maxSpeedMps rejected");

    // Without static map (Map.of()), multiplier stays 1.0f even when mounted
    VehicleValidationService.validateAndBuild(db, 1L, rider.playerSerial(), bikeHash, vehicleClock);
    check(
        VehicleValidationService.cachedTownMoveSpeedMultiplier(db, rider, Map.of(), vehicleClock)
            == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "E: empty static map keeps default 1.0f");

    // Zero-DDL check on fresh DB without p14_vehicle_ride_state
    Path freshDbPath = root.resolve("zero-ddl.db");
    try (Database freshDb = new Database(freshDbPath.toString())) {
      check(
          VehicleValidationService.queryActiveTownVehicleHash(freshDb, 1L, true) == 0,
          "E: queryActiveTownVehicleHash returns 0 on tableless DB");
      check(
          VehicleValidationService.queryMoveSpeedMultiplier(freshDb, 1L)
              == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
          "E: queryMoveSpeedMultiplier returns 1.0f on tableless DB");
      check(!hasTable(freshDb, "p14_vehicle_ride_state"), "E: zero DDL created on read-only queries");
    }
    clearSessions(ctx, channels);
  }

  private static boolean hasTable(Database db, String table) throws Exception {
    try (Connection c = db.open();
        var ps = c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Packet stageLoadRequest() {
    return new Packet(OP_STAGE_LOAD_REQUEST, new PacketWriter().u32(0L).toByteArray());
  }

  private static Session registerVillageSession(
      GameContext ctx, EmbeddedChannel ch, int charId, String village, boolean villageASent) {
    Session s = new Session("relog-" + charId + "-" + System.nanoTime(), ch, Stage.GAME);
    s.account("vehUser" + charId);
    s.accountId(charId);
    var role = ctx.characters().findById(charId);
    if (role != null) {
      s.selectCharacter(role);
    } else {
      s.characterId(charId);
    }
    s.playerSelected(true);
    s.playerSerial(1000 + charId);
    s.currentStage(village);
    s.combatSector("Sector01");
    s.villageEntry(true);
    s.villageASent(villageASent);
    s.identityFrameSent(villageASent);
    s.combatPlayerHp(1000.0);
    ctx.sessions().add(s);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static void clearSessions(GameContext ctx, List<EmbeddedChannel> channels) {
    for (Session s : List.copyOf(ctx.sessions().byStage(Stage.GAME))) {
      ctx.sessions().remove(s);
    }
    for (EmbeddedChannel ch : channels) {
      drainAll(ch);
    }
  }

  private static void drainAll(EmbeddedChannel ch) {
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          int pos = 0;
          while (pos + 2 <= bytes.length) {
            int frameLen = (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8);
            if (frameLen < FrameCodec.HEADER_LEN || pos + frameLen > bytes.length) {
              break;
            }
            int opcode = (bytes[pos + 4] & 0xFF) | ((bytes[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[frameLen - FrameCodec.HEADER_LEN];
            System.arraycopy(bytes, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            packets.add(new Packet(opcode, body));
            pos += frameLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static Packet firstByOpcode(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return p;
      }
    }
    return null;
  }

  private static int indexByOpcode(List<Packet> packets, int opcode) {
    for (int i = 0; i < packets.size(); i++) {
      if (packets.get(i).opcode() == opcode) {
        return i;
      }
    }
    return -1;
  }

  private static List<Packet> filterByOpcode(List<Packet> packets, int opcode) {
    List<Packet> out = new ArrayList<>();
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        out.add(p);
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> decodePlayerMap(NativeWireCodec.Decoded decoded) {
    return (Map<String, Object>) decoded.values().get("Player");
  }

  private static long asLong(Object val) {
    return ((Number) val).longValue();
  }

  private static void checkRidePacket(
      Packet pkt, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(pkt != null && pkt.opcode() == VehicleValidationService.OP_RIDE_VEHICLE, label + " opcode");
    PacketReader reader = new PacketReader(pkt.body());
    int result = (int) reader.u32();
    int serial = (int) reader.u32();
    int hash = (int) reader.u32();
    check(reader.remaining() == 0, label + " 12-byte body");
    check(result == expectedResult, label + " result");
    check(serial == expectedSerial, label + " serial");
    check(hash == expectedHash, label + " hash");
  }

  private static String readRideState(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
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

  private static void writeMinimalResources(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(
        dbDir.resolve("Stage/ReentryStage01.xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
            + "<Id value=\"ReentryStage01\"/><StageType value=\"Normal\"/><StartingSectorId value=\"Sector01\"/>"
            + "<StartingPosition value=\"(0,0)\"/><Level value=\"1\"/>"
            + "<Sectors><item type=\"Apple::Sdb::Sector\">"
            + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/><SectorCenterPosition value=\"(0,0,0)\"/>"
            + "<IsBossSector value=\"true\"/></item></Sectors></item></Stage></allm>");
    Files.writeString(
        dbDir.resolve("Stage/StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings>"
            + "<item><Id value=\"NORMAL\"/><StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate></item>"
            + "</StageDifficultySettings></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/ReentryStage01.xml\"/></StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item></Npc></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"1\"/><value value=\"100\"/></item></Levels></allm>");
    Files.writeString(
        dbDir.resolve("ArmorGaugeInfo.xml"),
        "<allm><Armor><item><Id value=\"SUPER_ARMOR\"/></item></Armor></allm>");
    Files.writeString(
        dbDir.resolve("ToughnessGaugeInfo.xml"),
        "<allm><ToughnessGaugeInfo><item><Id value=\"DEFAULT\"/>"
            + "<ArmorIcons><item><MaxToughnessGaugeValue value=\"100\"/></item></ArmorIcons>"
            + "</item></ToughnessGaugeInfo></allm>");
    Path formulaSrc = Path.of("resource-minimal/Common/Script/Formula");
    if (Files.isDirectory(formulaSrc)) {
      Path formulaDst = resources.resolve("Common/Script/Formula");
      Files.createDirectories(formulaDst);
      try (var files = Files.list(formulaSrc)) {
        for (Path src : files.toList()) {
          if (Files.isRegularFile(src)) {
            Files.copy(src, formulaDst.resolve(src.getFileName()));
          }
        }
      }
    }
  }

  private static void seedDb(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement s = conn.createStatement()) {
      VehicleValidationService.ensureSchema(conn);
      s.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      for (String col : List.of(
          "revive_stone INTEGER NOT NULL DEFAULT 0",
          "revive_stone_daily INTEGER NOT NULL DEFAULT 0",
          "revive_daily_date TEXT",
          "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0",
          "daily_time TEXT")) {
        s.execute("ALTER TABLE game_character ADD COLUMN " + col);
      }
      s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
      seedSchemaTables(s);
      seedDataRows(s);
    }
  }

  private static void seedSchemaTables(Statement s) throws Exception {
    s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT, DefaultActionId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, kind))");
    s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, kind TEXT, lo INTEGER, hi INTEGER, PRIMARY KEY(stage_id, sector_id, kind))");
    s.execute("CREATE TABLE IF NOT EXISTS protocol_frame_sequence(name TEXT, ordinal INTEGER, frame_index INTEGER, PRIMARY KEY(name, ordinal))");
    s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))");
    s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
    s.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(row_id INTEGER PRIMARY KEY, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER NOT NULL DEFAULT 0,updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER DEFAULT 1,pet TEXT DEFAULT '')");
    s.execute("CREATE TABLE IF NOT EXISTS p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,visible INTEGER,PRIMARY KEY(character_id,tab,slot))");
    s.execute("CREATE TABLE IF NOT EXISTS p4_hidden_equipment(character_id INTEGER,selector INTEGER,hidden INTEGER,PRIMARY KEY(character_id,selector))");
    s.execute("CREATE TABLE IF NOT EXISTS tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY,enabled INTEGER NOT NULL DEFAULT 1)");
    s.execute("CREATE TABLE IF NOT EXISTS character_tutorial_state(character_id INTEGER NOT NULL,tutorial_id TEXT NOT NULL,PRIMARY KEY(character_id,tutorial_id))");
    s.execute("CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy(tutorial_id TEXT PRIMARY KEY,suppress_notice INTEGER NOT NULL DEFAULT 0,source TEXT NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY,wire_value INTEGER NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillDetailInfo_MinLevelToLearn INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, BaseStatusId TEXT, ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER, DefaultStage TEXT, DefaultQuest TEXT, Scale TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY, status_type TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY, status_type TEXT, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_title_slot(character_id INTEGER, slot INTEGER, title_id TEXT, PRIMARY KEY(character_id, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER, part_type TEXT, mesh_index INTEGER, color1_index INTEGER, color2_index INTEGER, source TEXT, PRIMARY KEY(character_id, part_type))");
    s.execute("CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT, field_path TEXT, value_type TEXT, value TEXT, PRIMARY KEY(scope, field_path))");
    s.execute("CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS character_protocol_value(character_id INTEGER, scope TEXT, field_path TEXT, value_type TEXT, value TEXT, PRIMARY KEY(character_id, scope, field_path))");
    s.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL, UNIQUE(character_id, title_id))");
    s.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, PRIMARY KEY(character_id, quest_id))");
    s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, NpcId TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT, NpcId TEXT, Position TEXT, Direction TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, _parent_type TEXT, Id TEXT, RaceId TEXT, ClassType TEXT, Rank TEXT, Ignorable TEXT, DeltaLevel TEXT, Level TEXT, AiScript TEXT, HpGaugeLine TEXT, src_file TEXT, Unhitable TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter INTEGER, absolute_hp INTEGER, hp_rate REAL, little_hp REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT, sub INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT, vip_point INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL, reset_time TEXT DEFAULT '06:00:00')");
    s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value REAL NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    s.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
    s.execute("CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY KEY,state TEXT NOT NULL,updated_at INTEGER NOT NULL)");
  }

  private static void seedDataRows(Statement s) throws Exception {
    var groupSlots = org.jfzr.protocol.RoleProtocolDefaults.equipmentGroupSlots();
    for (int idx = 0; idx < groupSlots.size(); idx++) {
      s.execute("INSERT OR IGNORE INTO role_protocol_equipment_group VALUES(" + idx + "," + groupSlots.get(idx) + ")");
    }
    s.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,1,48,0,'GeneralInfo_CN.xml')");
    s.execute("INSERT OR IGNORE INTO fatigue_rule VALUES(1,150,'06:00:00')");
    s.execute("INSERT OR IGNORE INTO vip_scene_step_enum VALUES('NONE',0),('',0),('BRONZE',0)");
    s.execute("INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','50','test'),('novice_join_level','99','test'),('novice_id','NOVICE','test'),('novice_level','1','test'),('novice_capacity','100','test')");
    s.execute("INSERT OR IGNORE INTO stage_combat_power_setting(key, value) VALUES('percent',100.0),('attack_factor',1.0),('primary_step',20.0),('primary_step_bonus',0.03),('primary_linear',0.0005),('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),('critical_Min',0.0),('critical_Max',6.0)");
    s.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement(level, required_rating) VALUES(1,1000.0),(10,1120.8)");
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('capture_stage','ReentryStage01'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false'),('promotion.skill_tab_index','0')");
    s.execute("INSERT OR IGNORE INTO protocol_frame_sequence VALUES('village.data',0,345)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'Ep01Village02','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'ReentryStage01','STAGE','Sector01','(0,0)','(0,0,4,4)','100','200','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(1,0,2)','/Test/V1','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(1,0,2)','/Test/V2','false')");
    s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','3','0','Sector01','(0,0,0)','/Test/S1','true')");
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(1,'StageInfo','1','0'),(2,'StageInfo','2','0')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(1,'WarpGateLinkInfo','1','0','WarpGate01','(1,2)','(0,0,1)','Ep01Village01','Sector01','WarpGate01'),(2,'WarpGateLinkInfo','2','0','WarpGate01','(1,2)','(0,0,1)','Ep01Village02','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','Strength','WARRIOR_ACT','Stand','Stand',0,'','','(1,1,1)')");
    s.execute("INSERT OR IGNORE INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),(2,'CriticalRating','Float',''),(3,'Strength','Float',''),(4,'MaxHp','Float',''),(5,'MaxMp','Float',''),(6,'Defense','Float','')");
    s.execute("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES('scale_x','1.0'),('scale_y','1.0'),('scale_z','1.0'),('object_type','1'),('collision_group','1'),('team','PLAYER'),('direction_x','0.0'),('direction_y','0.0'),('direction_z','1.0')");
    s.execute("INSERT OR IGNORE INTO role_protocol_status_type VALUES('MaxHp','Int64'),('MaxMp','Int64'),('AttackPower','Float'),('CriticalRating','Float'),('Strength','Float'),('Defense','Float')");
    s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
    s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0)");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('ReentryStage01','NORMAL')");
    for (int i = 1; i <= 3; i++) {
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(" + i + ",'vehUser" + i + "','x',0,0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(" + i + "," + i + ",0,'Hero" + i + "',1,10,0,100)");
      s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(" + i + ",1,'Ep01Village01')");
      s.execute("INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(" + i + ",10)");
    }
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'Ep01Village02','NORMAL',3,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO p14_permanent_vehicle(account_id,vehicle_id,source_uid) VALUES(1,'" + BIKE_ID + "',9001)");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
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
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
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
