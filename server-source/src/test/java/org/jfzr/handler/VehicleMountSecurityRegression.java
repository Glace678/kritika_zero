// 【模块职责】无头回归验证 0x1089 禁骑场景/死亡态门禁、主城进本自动下马（StageLifecycleRouter 与 CrossStageTransfer）及按 dungeonRunId 广播隔离。
// 【上游入口与下游输出】通过 EmbeddedChannel 驱动真实 GameHandler、Phase8GameplayRouter、StageLifecycleRouter 与 CrossStageTransfer。
// 【线程模型与不变量】所有状态隔离于独立临时 SQLite 与内存 Channel；不依赖外部私有资源或正式库；结束自动清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖 V4_DUNGEON_0X1089_VEHICLE_MOUNT、C1_UNOWNED_EXPIRED_VEHICLE_0X1089、切图自动下马幂等性与跨副本实例广播隔离。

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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class VehicleMountSecurityRegression {
  private static final String VILLAGE_A = "Ep01Village01";
  private static final String VILLAGE_B = "Ep01Village02";
  private static final String DUNGEON = "ReentryStage01";
  private static final String BIKE_ID = "Vehicle_Perm_Bike";
  private static final String EXPIRED_ID = "Vehicle_Char_Expired";
  private static final String UNOWNED_ID = "Vehicle_Not_Owned";

  private static int assertions;

  private VehicleMountSecurityRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path root = Files.createTempDirectory("vehicle-mount-sec-");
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
      GameHandler handler = new GameHandler(ctx);

      verifyDungeonAndDeadMountRejected(ctx, handler, db, channels);
      verifyUnownedExpiredNegativeControlAndTownMount(ctx, handler, db, channels);
      verifyStageLifecycleAutoDismountAndIdempotency(ctx, handler, db, channels);
      verifyCrossStageAutoDismountAndVillagePreserve(ctx, handler, db, channels);
      verifyDungeonRunIdBroadcastIsolation(ctx, channels);
      verifyMoveSpeedTownGate(db);
      System.out.println("VehicleMountSecurityRegression PASS assertions=" + assertions);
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

  private static void verifyDungeonAndDeadMountRejected(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel sameRunPeerCh = newChannel(channels);
    EmbeddedChannel otherRunPeerCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, 1L, 1001, DUNGEON, false, "run-A", 1000.0);
    registerSession(ctx, sameRunPeerCh, 2L, 1002, DUNGEON, false, "run-A", 1000.0);
    registerSession(ctx, otherRunPeerCh, 3L, 1003, DUNGEON, false, "run-B", 1000.0);

    // V4_DUNGEON_0X1089_VEHICLE_MOUNT: 副本会话发 0x1089 即使持有永久坐骑也必须被拒且 0 广播
    dispatch(handler, rider, riderCh, rideRequest(bikeHash));
    List<Packet> riderPackets = drainRidePackets(riderCh);
    check(riderPackets.size() == 1, "V4 dungeon mount sends single rejection to sender");
    checkRidePacket(
        riderPackets.get(0),
        VehicleValidationService.RESULT_SCENE_FORBIDDEN,
        1001,
        0,
        "V4 dungeon mount rejected");
    check(drainRidePackets(sameRunPeerCh).isEmpty(), "V4 dungeon mount emits 0 broadcasts to same run");
    check(drainRidePackets(otherRunPeerCh).isEmpty(), "V4 dungeon mount emits 0 broadcasts to other run");
    check("NONE".equals(readRideState(db, 1L)), "V4 dungeon mount writes no DB ride state");

    // 死亡态在主城发 0x1089 必须被拒且 0 广播
    EmbeddedChannel townPeerCh = newChannel(channels);
    registerSession(ctx, townPeerCh, 2L, 1002, VILLAGE_A, true, null, 1000.0);
    rider.villageEntry(true);
    rider.currentStage(VILLAGE_A);
    rider.dungeonRunId(null);
    rider.combatPlayerHp(0.0);
    dispatch(handler, rider, riderCh, rideRequest(bikeHash));
    List<Packet> deadPackets = drainRidePackets(riderCh);
    check(deadPackets.size() == 1, "dead town mount sends single rejection to sender");
    checkRidePacket(
        deadPackets.get(0),
        VehicleValidationService.RESULT_PLAYER_DEAD,
        1001,
        0,
        "dead town mount rejected");
    check(drainRidePackets(townPeerCh).isEmpty(), "dead town mount emits 0 broadcasts");
    check("NONE".equals(readRideState(db, 1L)), "dead town mount writes no DB ride state");
    clearSessions(ctx, channels);
  }

  private static void verifyUnownedExpiredNegativeControlAndTownMount(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    int expiredHash = (int) OpcodeHash.hash(EXPIRED_ID);
    int unownedHash = (int) OpcodeHash.hash(UNOWNED_ID);

    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel townPeerCh = newChannel(channels);
    EmbeddedChannel otherTownCh = newChannel(channels);
    EmbeddedChannel dungeonPeerCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, 1L, 1001, VILLAGE_A, true, null, 1000.0);
    registerSession(ctx, townPeerCh, 2L, 1002, VILLAGE_A, true, null, 1000.0);
    registerSession(ctx, otherTownCh, 3L, 1003, VILLAGE_B, true, null, 1000.0);
    registerSession(ctx, dungeonPeerCh, 4L, 1004, DUNGEON, false, "run-X", 1000.0);

    // C1_UNOWNED_EXPIRED_VEHICLE_0X1089: 未拥有与已过期坐骑均 100% 拦截且 0 广播
    dispatch(handler, rider, riderCh, rideRequest(unownedHash));
    List<Packet> unownedRes = drainRidePackets(riderCh);
    check(unownedRes.size() == 1, "C1 unowned sends single rejection");
    checkRidePacket(unownedRes.get(0), VehicleValidationService.RESULT_NOT_OWNED, 1001, 0, "C1 unowned");
    check(drainRidePackets(townPeerCh).isEmpty(), "C1 unowned broadcasts 0");

    dispatch(handler, rider, riderCh, rideRequest(expiredHash));
    List<Packet> expiredRes = drainRidePackets(riderCh);
    check(expiredRes.size() == 1, "C1 expired sends single rejection");
    checkRidePacket(expiredRes.get(0), VehicleValidationService.RESULT_NOT_OWNED, 1001, 0, "C1 expired");
    check(drainRidePackets(townPeerCh).isEmpty(), "C1 expired broadcasts 0");

    // 主城存活合法上马 -> 仅向同主城玩家广播
    dispatch(handler, rider, riderCh, rideRequest(bikeHash));
    List<Packet> okRider = drainRidePackets(riderCh);
    List<Packet> okPeer = drainRidePackets(townPeerCh);
    check(okRider.size() == 1, "town mount delivers reply to sender");
    check(okPeer.size() == 1, "town mount broadcasts to same-village peer");
    checkRidePacket(okRider.get(0), VehicleValidationService.RESULT_OK, 1001, bikeHash, "town mount sender");
    checkRidePacket(okPeer.get(0), VehicleValidationService.RESULT_OK, 1001, bikeHash, "town mount peer");
    check(drainRidePackets(otherTownCh).isEmpty(), "town mount does not leak to other village");
    check(drainRidePackets(dungeonPeerCh).isEmpty(), "town mount does not leak to dungeon");
    check(("1:" + bikeHash + ":" + BIKE_ID).equals(readRideState(db, 1L)), "town mount persisted");
    clearSessions(ctx, channels);
  }

  private static void verifyStageLifecycleAutoDismountAndIdempotency(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel townPeerCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, 1L, 1001, VILLAGE_A, true, null, 1000.0);
    registerSession(ctx, townPeerCh, 2L, 1002, VILLAGE_A, true, null, 1000.0);

    // 主城上马
    dispatch(handler, rider, riderCh, rideRequest(bikeHash));
    drainAll(riderCh);
    drainAll(townPeerCh);
    check(("1:" + bikeHash + ":" + BIKE_ID).equals(readRideState(db, 1L)), "mounted before stage entry");

    // 通过 StageLifecycleRouter (0xD20F) 进本 -> 自动清库并向同城同步下马
    dispatch(handler, rider, riderCh, startStage(DUNGEON, 1, true, false));
    check(!rider.villageEntry(), "session transitioned to dungeon");
    check("0:0:".equals(readRideState(db, 1L)), "StageLifecycleRouter cleared persisted ride state");
    List<Packet> riderDismounts = drainRidePackets(riderCh);
    List<Packet> peerDismounts = drainRidePackets(townPeerCh);
    check(riderDismounts.size() == 1, "rider received 0x1089 dismount sync on dungeon entry");
    check(peerDismounts.size() == 1, "town peer received 0x1089 dismount broadcast on dungeon entry");
    checkRidePacket(riderDismounts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "rider dismount");
    checkRidePacket(peerDismounts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "peer dismount");

    // 未骑乘态再次进本（重开）-> 幂等：不写库、不发多余 0x1089
    long updatedBefore = readUpdatedAt(db, 1L);
    Thread.sleep(1100L);
    dispatch(handler, rider, riderCh, startStage(DUNGEON, 2, false, false));
    check(readUpdatedAt(db, 1L) == updatedBefore, "unmounted reentry does not rewrite ride state");
    check(drainRidePackets(riderCh).isEmpty(), "unmounted reentry emits 0 ride packets to rider");
    check(drainRidePackets(townPeerCh).isEmpty(), "unmounted reentry emits 0 ride packets to peer");
    clearSessions(ctx, channels);
  }

  private static void verifyCrossStageAutoDismountAndVillagePreserve(
      GameContext ctx, GameHandler handler, Database db, List<EmbeddedChannel> channels)
      throws Exception {
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    EmbeddedChannel riderCh = newChannel(channels);
    EmbeddedChannel villageBPeerCh = newChannel(channels);
    Session rider = registerSession(ctx, riderCh, 1L, 1001, VILLAGE_A, true, null, 1000.0);
    registerSession(ctx, villageBPeerCh, 2L, 1002, VILLAGE_B, true, null, 1000.0);

    dispatch(handler, rider, riderCh, rideRequest(bikeHash));
    drainAll(riderCh);
    drainAll(villageBPeerCh);

    // 跨图切往另一主城 VILLAGE_B -> 保留骑乘态，不发下马包
    CrossStageTransfer.useCrossStageLink(
        handler,
        rider,
        VILLAGE_A,
        "Sector01",
        "WarpGate01",
        new StageInfoDao.Destination(VILLAGE_B, "Sector01", "WarpGate01"));
    check(rider.villageEntry() && VILLAGE_B.equals(rider.currentStage()), "warped to village B");
    check(("1:" + bikeHash + ":" + BIKE_ID).equals(readRideState(db, 1L)), "village warp keeps mount");
    check(drainRidePackets(riderCh).isEmpty(), "village warp emits no dismount packet");
    drainAll(riderCh);
    StageLifecycleRouter.clearEntryInProgress(rider);

    // 跨图切入副本 DUNGEON -> 自动下马并通知 VILLAGE_B 同城玩家
    CrossStageTransfer.useCrossStageLink(
        handler,
        rider,
        VILLAGE_B,
        "Sector01",
        "WarpGate01",
        new StageInfoDao.Destination(DUNGEON, "Sector01", "WarpGate01"));
    check(!rider.villageEntry() && DUNGEON.equals(rider.currentStage()), "warped to dungeon");
    check("0:0:".equals(readRideState(db, 1L)), "CrossStageTransfer cleared persisted ride state");
    List<Packet> riderDismounts = drainRidePackets(riderCh);
    List<Packet> peerDismounts = drainRidePackets(villageBPeerCh);
    check(riderDismounts.size() == 1, "CrossStageTransfer sent dismount to rider");
    check(peerDismounts.size() == 1, "CrossStageTransfer broadcast dismount to village B peer");
    checkRidePacket(riderDismounts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "cross-stage rider dismount");
    checkRidePacket(peerDismounts.get(0), VehicleValidationService.RESULT_OK, 1001, 0, "cross-stage peer dismount");
    StageLifecycleRouter.clearEntryInProgress(rider);

    // 未骑乘态再次跨图切副本 -> 幂等无写库无广播
    long updatedBefore = readUpdatedAt(db, 1L);
    Thread.sleep(1100L);
    CrossStageTransfer.useCrossStageLink(
        handler,
        rider,
        DUNGEON,
        "Sector01",
        "WarpGate01",
        new StageInfoDao.Destination(DUNGEON, "Sector01", "WarpGate01"));
    check(readUpdatedAt(db, 1L) == updatedBefore, "unmounted cross-stage warp does not rewrite DB");
    check(drainRidePackets(riderCh).isEmpty(), "unmounted cross-stage warp emits 0 ride packets");
    clearSessions(ctx, channels);
  }

  private static void verifyDungeonRunIdBroadcastIsolation(
      GameContext ctx, List<EmbeddedChannel> channels) {
    EmbeddedChannel runA1Ch = newChannel(channels);
    EmbeddedChannel runA2Ch = newChannel(channels);
    EmbeddedChannel runBCh = newChannel(channels);
    EmbeddedChannel runNull1Ch = newChannel(channels);
    EmbeddedChannel runNull2Ch = newChannel(channels);
    EmbeddedChannel townSameNameCh = newChannel(channels);

    Session runA1 = registerSession(ctx, runA1Ch, 1L, 1001, DUNGEON, false, "run-A", 1000.0);
    Session runA2 = registerSession(ctx, runA2Ch, 2L, 1002, DUNGEON, false, "run-A", 1000.0);
    Session runB = registerSession(ctx, runBCh, 3L, 1003, DUNGEON, false, "run-B", 1000.0);
    Session runNull1 = registerSession(ctx, runNull1Ch, 4L, 1004, DUNGEON, false, null, 1000.0);
    Session runNull2 = registerSession(ctx, runNull2Ch, 5L, 1005, DUNGEON, false, null, 1000.0);
    Session townSameName = registerSession(ctx, townSameNameCh, 6L, 1006, DUNGEON, true, null, 1000.0);

    check(Phase8GameplayRouter.shouldReceiveVehicleBroadcast(runA1, runA2), "same dungeonRunId receives");
    check(!Phase8GameplayRouter.shouldReceiveVehicleBroadcast(runA1, runB), "different dungeonRunId isolated");
    check(!Phase8GameplayRouter.shouldReceiveVehicleBroadcast(runNull1, runNull2), "null dungeonRunId fail-closed");
    check(!Phase8GameplayRouter.shouldReceiveVehicleBroadcast(runA1, townSameName), "town vs dungeon isolated");

    Packet dismount = VehicleValidationService.buildRidePacket(0, 1001, 0);
    Phase8GameplayRouter.broadcastToSameStage(ctx, runA1, dismount);
    check(drainRidePackets(runA1Ch).size() == 1, "sender in run-A receives broadcast");
    check(drainRidePackets(runA2Ch).size() == 1, "teammate in same run-A receives broadcast");
    check(drainRidePackets(runBCh).isEmpty(), "player in different run-B receives 0 packets");
    check(drainRidePackets(runNull1Ch).isEmpty(), "player with null runId receives 0 packets");
    check(drainRidePackets(townSameNameCh).isEmpty(), "town session with same stage receives 0 packets");
    clearSessions(ctx, channels);
  }

  private static void verifyMoveSpeedTownGate(Database db) {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1000L), ZoneOffset.UTC);
    int bikeHash = (int) OpcodeHash.hash(BIKE_ID);
    Map<String, Float> speeds = Map.of(BIKE_ID, 1.35f);
    VehicleValidationService.validateAndBuild(db, 1L, 1001, bikeHash, true, true, clock);
    float townSpeed = VehicleValidationService.queryMoveSpeedMultiplier(db, 1L, true, speeds, clock);
    float dungeonSpeed = VehicleValidationService.queryMoveSpeedMultiplier(db, 1L, false, speeds, clock);
    check(Math.abs(townSpeed - 1.35f) < 1e-6f, "town move speed uses configured multiplier");
    check(
        dungeonSpeed == VehicleValidationService.DEFAULT_MOVE_SPEED_MULTIPLIER,
        "non-town move speed forced to 1.0f");
  }

  private static EmbeddedChannel newChannel(List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    return ch;
  }

  private static Session registerSession(
      GameContext ctx,
      EmbeddedChannel channel,
      long charId,
      int serial,
      String stage,
      boolean village,
      String runId,
      double hp) {
    Session session = new Session("veh-" + charId + "-" + serial, channel, Stage.GAME);
    session.account("vehUser" + charId);
    session.accountId(charId);
    var role = ctx.characters().findById(charId);
    if (role != null) {
      session.selectCharacter(role);
    } else {
      session.characterId((int) charId);
    }
    session.playerSelected(true);
    session.playerSerial(serial);
    session.currentStage(stage);
    session.villageEntry(village);
    session.dungeonRunId(runId);
    session.combatPlayerHp(hp);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static void clearSessions(GameContext ctx, List<EmbeddedChannel> channels) {
    for (Session s : List.copyOf(ctx.sessions().byStage(Stage.GAME))) {
      ctx.sessions().remove(s);
    }
    for (EmbeddedChannel ch : channels) {
      drainAll(ch);
    }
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
    int[] header = {total & 0xFF, (total >>> 8) & 0xFF, stream & 0xFF, (stream >>> 8) & 0xFF, opcode & 0xFF, (opcode >>> 8) & 0xFF};
    for (int h : header) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ h];
    }
    for (int i = 0; i < body.length - 2; i++) {
      crc = ((crc << 8) & 0xFFFF) ^ table[(crc >>> 8) ^ (body[i] & 0xFF)];
    }
    return crc;
  }

  private static Packet startStage(String stageId, int difficulty, boolean firstEntry, boolean restart) {
    return new Packet(
        OpcodeCatalog.OP_STAGE_ENTER_MID,
        new PacketWriter()
            .u32(ItemHash.of(stageId))
            .u32(difficulty)
            .u8(firstEntry ? 1 : 0)
            .bytes(RoleListBuilder.wstr(""))
            .u8(restart ? 1 : 0)
            .u8(0)
            .u8(0)
            .u8(0)
            .u32(0)
            .u32(0)
            .toByteArray());
  }

  private static void dispatch(
      GameHandler handler, Session session, EmbeddedChannel channel, Packet packet) {
    channel.eventLoop().execute(() -> handler.onPacket(session, packet));
    channel.runPendingTasks();
  }

  private static List<Packet> drainRidePackets(EmbeddedChannel channel) {
    List<Packet> ride = new ArrayList<>();
    for (Packet pkt : drainAll(channel)) {
      if (pkt.opcode() == VehicleValidationService.OP_RIDE_VEHICLE) {
        ride.add(pkt);
      }
    }
    return ride;
  }

  private static List<Packet> drainAll(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          int len = buf.readableBytes();
          byte[] bytes = new byte[len];
          buf.readBytes(bytes);
          int pos = 0;
          while (pos + 6 <= bytes.length) {
            int frameLen = (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8);
            if (frameLen < 6 || pos + frameLen > bytes.length) {
              break;
            }
            int op = (bytes[pos + 4] & 0xFF) | ((bytes[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[frameLen - 6];
            System.arraycopy(bytes, pos + 6, body, 0, body.length);
            packets.add(new Packet(op, body));
            pos += frameLen;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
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

  private static long readUpdatedAt(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT updated_at FROM p14_vehicle_ride_state WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void checkRidePacket(
      Packet pkt, int expectedResult, int expectedSerial, int expectedHash, String label) {
    check(pkt != null && pkt.opcode() == VehicleValidationService.OP_RIDE_VEHICLE, label + " opcode");
    PacketReader reader = new PacketReader(pkt.body());
    int result = (int) reader.u32();
    int serial = (int) reader.u32();
    int hash = (int) reader.u32();
    check(reader.remaining() == 0, label + " 12-byte body");
    check(result == expectedResult, label + " result=" + result + " expected=" + expectedResult);
    check(serial == expectedSerial, label + " serial=" + serial + " expected=" + expectedSerial);
    check(hash == expectedHash, label + " hash=" + hash + " expected=" + expectedHash);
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
            + "<IsBossSector value=\"true\"/>"
            + "<PopInfos><item type=\"Apple::Sdb::SectorInfo::PopInfo\">"
            + "<NpcId value=\"TestMob\"/><Position value=\"(10,0)\"/><Direction value=\"(0,0,1)\"/>"
            + "</item></PopInfos></item></Sectors></item></Stage></allm>");
    Files.writeString(
        dbDir.resolve("Stage/StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings>"
            + "<item><Id value=\"NORMAL\"/><StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item></StatusIncreaseRate></item>"
            + "<item><Id value=\"CHALLENGE\"/><StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.5\"/></item></StatusIncreaseRate></item>"
            + "</StageDifficultySettings></allm>");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/ReentryStage01.xml\"/></StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestMob.xml"),
        "<allm><Npc><item><Id value=\"TestMob\"/><RaceId value=\"MONSTER\"/><Rank value=\"NORMAL\"/></item></Npc></allm>");
    Files.writeString(
        dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<allm><Levels><item><key value=\"1\"/><value value=\"100\"/></item><item><key value=\"10\"/><value value=\"100\"/></item></Levels></allm>");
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
      s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)");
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
      s.execute("CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, PRIMARY KEY(character_id, run_id, sector_id, npc_serial))");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, ordinal INTEGER NOT NULL, run_serial INTEGER, item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL, grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL, npc_rank INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'GROUND', inventory_id INTEGER, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      s.execute("CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, PRIMARY KEY(loot_id, status_key))");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','Ep01Village01'),('capture_stage','ReentryStage01'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO protocol_frame_sequence VALUES('village.data',0,345)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'Ep01Village01','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'Ep01Village02','VILLAGE','Sector01','(1,2)','(0,0,4,4)','0','0','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'ReentryStage01','STAGE','Sector01','(0,0)','(0,0,4,4)','100','200','1','false','false','0','1','false','','','')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(1,'StageInfo','1','0','Sector01','(1,0,2)','/Test/V1','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(2,'StageInfo','2','0','Sector01','(1,0,2)','/Test/V2','false')");
      s.execute("INSERT OR IGNORE INTO Sector VALUES(3,'StageInfo','3','0','Sector01','(0,0,0)','/Test/S1','true')");
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(1,'Sector','3','Apple::Sdb::Sector','0','TestMob','(10,0)','(0,0,1)','','NPC','')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
      s.execute("INSERT OR IGNORE INTO Npc VALUES(1,'','TestMob','MONSTER','WARRIOR','NORMAL','false','0','1','AI_Mob','','','false')");
      s.execute("INSERT OR IGNORE INTO npc_vital_default VALUES('TestMob',0,100,1.0,0.0)");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('ReentryStage01','NORMAL'),('ReentryStage01','CHALLENGE')");

      for (int i = 1; i <= 6; i++) {
        s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(" + i + ",'vehUser" + i + "','x',0,0)");
        s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(" + i + "," + i + ",0,'Hero" + i + "',1,10,0,100)");
        s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(" + i + ",1,'Ep01Village01')");
      }
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'ReentryStage01','NORMAL',1,0,'TEST'),(1,'ReentryStage01','CHALLENGE',2,0,'TEST')");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'Ep01Village02','NORMAL',3,0,'TEST')");
      s.execute("INSERT OR IGNORE INTO p14_permanent_vehicle(account_id,vehicle_id,source_uid) VALUES(1,'" + BIKE_ID + "',9001)");
      s.execute("INSERT OR IGNORE INTO p14_character_vehicle(character_id,vehicle_id,expire_at) VALUES(1,'" + EXPIRED_ID + "',1)");
    }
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
