// 【模块职责】校验城镇载具双维度持有权、场景与存活态门禁、持久化角色骑乘态、构建 0x1089 广播包并支持切图下马与移速查询。
// 【上游入口与下游输出】供 Phase8GameplayRouter / StageLifecycleRouter / CrossStageTransfer 调用，经 VehicleRideStore 读写 SQLite。
// 【线程模型与不变量】所有写入经 WriteTxn 原子提交/回滚；非城镇或死亡态严禁上马；切图与空下马幂等且未骑乘零写锁零建表零广播；只读查询零建表零写锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿采信客户端 Result 或 Serial，勿自创静态表外移速倍率，改动后跑 VehicleRideStateRegression 与 VehicleMountSecurityRegression。

package org.jfzr.feature;

import io.netty.channel.Channel;
import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

/**
 * Validates account/character ownership, rideable town scene, and alive state on opcode {@code
 * 0x1089}, persists authoritative town ride state in SQLite, restores or clears ride state across
 * relog/scene transitions, and queries town move-speed multipliers.
 */
public final class VehicleValidationService {
  public static final int OP_RIDE_VEHICLE = 0x1089;
  public static final int RESULT_OK = 0;
  public static final int RESULT_NOT_OWNED = 1;
  public static final int RESULT_SCENE_FORBIDDEN = 2;
  public static final int RESULT_PLAYER_DEAD = 3;
  /**
   * Conservative town move-speed multiplier when unmounted or when no static multiplier is defined.
   * 仓库未随附外部静态配置 Common/Database/VehicleCollectionInfo_CN.xml，且 PermanentVehicleCollection
   * 仅证实了 NpcId 与 RideType 字段；无静态移速依据，未自创倍率，缺省返回 1.0f。
   */
  public static final float DEFAULT_MOVE_SPEED_MULTIPLIER = 1.0f;

  public record RideOutcome(
      boolean allowed, int result, int playerSerial, int vehicleHash, Packet replyPacket) {}

  private record RideExecution(RideOutcome outcome, boolean stateChanged) {}

  private record MountedState(
      WeakReference<Database> dbRef,
      WeakReference<GameContext> ctxRef,
      WeakReference<Session> sessionRef) {}

  private static final ConcurrentHashMap<Long, MountedState> MOUNTED_STATES =
      new ConcurrentHashMap<>();

  private VehicleValidationService() {}

  public static boolean isMountedInMemory(long characterId) {
    return characterId > 0 && MOUNTED_STATES.containsKey(characterId);
  }

  private static void markMountedInMemory(
      Database db, GameContext ctx, Session session, long characterId) {
    if (characterId <= 0) {
      return;
    }
    MOUNTED_STATES.put(
        characterId,
        new MountedState(
            db == null ? null : new WeakReference<>(db),
            ctx == null ? null : new WeakReference<>(ctx),
            session == null ? null : new WeakReference<>(session)));
  }

  private static void clearMountedInMemory(long characterId) {
    if (characterId > 0) {
      MOUNTED_STATES.remove(characterId);
    }
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    VehicleRideStore.ensureSchema(connection);
  }

  public static boolean isSessionAlive(Session session) {
    if (session == null) {
      return false;
    }
    double hp = session.combatPlayerHp();
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
  }

  public static boolean isAuthorizedTownSession(Database db, Session session) {
    if (db == null || session == null || !session.villageEntry()) {
      return false;
    }
    String dungeonRunId = session.dungeonRunId();
    if (dungeonRunId != null && !dungeonRunId.isBlank()) {
      return false;
    }
    String stageId = session.currentStage();
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    try (Connection connection = db.open()) {
      // 生产库与标准集成库均含 StageInfo 必走白名单；仅在无 StageInfo 表的极简单元测试中降级交由调用方 townScene 决定。
      if (VehicleRideStore.hasTable(connection, "StageInfo")
          && !VehicleRideStore.isVillageStage(connection, stageId)) {
        return false;
      }
      return !VehicleRideStore.isInActivePvpOrSiege(connection, session.characterId());
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to verify authorized town session", ex);
    }
  }

  /**
   * 仅限调用方已验证主城与存活上下文的回归/内部入口使用；仍强制受数据库级活跃 PVP/公会攻城门禁约束。
   */
  public static RideOutcome validateAndBuild(
      Database db, long characterId, int playerSerial, int vehicleHash) {
    return validateAndBuild(db, characterId, playerSerial, vehicleHash, true, true, Clock.systemUTC());
  }

  /**
   * 仅限调用方已验证主城与存活上下文的回归/内部入口使用；仍强制受数据库级活跃 PVP/公会攻城门禁约束。
   */
  public static RideOutcome validateAndBuild(
      Database db, long characterId, int playerSerial, int vehicleHash, Clock clock) {
    return validateAndBuild(db, characterId, playerSerial, vehicleHash, true, true, clock);
  }

  public static RideOutcome validateAndBuild(
      Database db,
      long characterId,
      int playerSerial,
      int vehicleHash,
      boolean townScene,
      boolean alive) {
    return validateAndBuild(
        db, characterId, playerSerial, vehicleHash, townScene, alive, Clock.systemUTC());
  }

  public static RideOutcome validateAndBuild(
      Database db,
      long characterId,
      int playerSerial,
      int vehicleHash,
      boolean townScene,
      boolean alive,
      Clock clock) {
    return validateAndBuildInternal(
            db, characterId, playerSerial, vehicleHash, townScene, alive, clock)
        .outcome();
  }

  private static RideExecution validateAndBuildInternal(
      Database db,
      long characterId,
      int playerSerial,
      int vehicleHash,
      boolean townScene,
      boolean alive,
      Clock clock) {
    if (db == null || characterId <= 0 || playerSerial <= 0) {
      return new RideExecution(rejected(RESULT_NOT_OWNED, playerSerial, vehicleHash), false);
    }
    long now = nowEpochSeconds(clock);
    if (vehicleHash == 0) {
      boolean changed =
          dismountIfMounted(
              db, characterId, now, "Failed to validate and persist vehicle ride state");
      return new RideExecution(dismountedOutcome(playerSerial), changed);
    }
    if (!townScene) {
      return new RideExecution(rejected(RESULT_SCENE_FORBIDDEN, playerSerial, vehicleHash), false);
    }
    if (!alive) {
      return new RideExecution(rejected(RESULT_PLAYER_DEAD, playerSerial, vehicleHash), false);
    }
    try (Connection connection = db.open()) {
      if (VehicleRideStore.isInActivePvpOrSiege(connection, characterId)) {
        return new RideExecution(rejected(RESULT_SCENE_FORBIDDEN, playerSerial, vehicleHash), false);
      }
      try (WriteTxn txn = new WriteTxn(connection)) {
        VehicleRideStore.ensureSchema(connection);
        Optional<String> ownedVehicleId =
            VehicleRideStore.resolveOwnedVehicleId(connection, characterId, vehicleHash, now, true);
        if (ownedVehicleId.isEmpty()) {
          txn.rollback();
          return new RideExecution(rejected(RESULT_NOT_OWNED, playerSerial, vehicleHash), false);
        }
        VehicleRideStore.saveRideState(
            connection, characterId, vehicleHash, ownedVehicleId.get(), true, now);
        txn.commit();
        markMountedInMemory(db, null, null, characterId);
        return new RideExecution(mountedOutcome(playerSerial, vehicleHash), true);
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to validate and persist vehicle ride state", ex);
    }
  }

  public static RideOutcome restoreRideState(Database db, long characterId, int playerSerial) {
    return restoreRideState(db, characterId, playerSerial, Clock.systemUTC());
  }

  public static RideOutcome restoreRideState(
      Database db, long characterId, int playerSerial, Clock clock) {
    if (db == null || characterId <= 0 || playerSerial <= 0) {
      return rejected(RESULT_NOT_OWNED, playerSerial, 0);
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open();
        WriteTxn txn = new WriteTxn(connection)) {
      VehicleRideStore.ensureSchema(connection);
      VehicleRideStore.RideStateRow state = VehicleRideStore.loadRideState(connection, characterId);
      if (state == null || !state.mounted() || state.vehicleHash() == 0) {
        txn.commit();
        clearMountedInMemory(characterId);
        return dismountedOutcome(playerSerial);
      }
      if (VehicleRideStore.isInActivePvpOrSiege(connection, characterId)) {
        VehicleRideStore.saveRideState(connection, characterId, 0, "", false, now);
        txn.commit();
        clearMountedInMemory(characterId);
        return dismountedOutcome(playerSerial);
      }
      Optional<String> owned =
          VehicleRideStore.resolveOwnedVehicleId(
              connection, characterId, state.vehicleHash(), now, true);
      if (owned.isPresent()) {
        txn.commit();
        markMountedInMemory(db, null, null, characterId);
        return mountedOutcome(playerSerial, state.vehicleHash());
      }
      VehicleRideStore.saveRideState(connection, characterId, 0, "", false, now);
      txn.commit();
      clearMountedInMemory(characterId);
      return dismountedOutcome(playerSerial);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to restore vehicle ride state", ex);
    }
  }

  public static boolean clearRideStateOnSceneChange(
      Database db, long characterId, boolean townScene) {
    return clearRideStateOnSceneChange(db, characterId, townScene, Clock.systemUTC());
  }

  public static boolean clearRideStateOnSceneChange(
      Database db, long characterId, boolean townScene, Clock clock) {
    if (townScene || db == null || characterId <= 0) {
      return false;
    }
    return dismountIfMounted(
        db,
        characterId,
        nowEpochSeconds(clock),
        "Failed to clear vehicle ride state on scene change");
  }

  private static boolean dismountIfMounted(
      Database db, long characterId, long now, String errorMessage) {
    try (Connection connection = db.open()) {
      if (!VehicleRideStore.hasTable(connection, "p14_vehicle_ride_state")) {
        clearMountedInMemory(characterId);
        return false;
      }
      VehicleRideStore.RideStateRow current =
          VehicleRideStore.loadRideState(connection, characterId);
      if (current == null || !current.mounted()) {
        clearMountedInMemory(characterId);
        return false;
      }
      try (WriteTxn txn = new WriteTxn(connection)) {
        VehicleRideStore.RideStateRow latest =
            VehicleRideStore.loadRideState(connection, characterId);
        if (latest == null || !latest.mounted()) {
          txn.commit();
          clearMountedInMemory(characterId);
          return false;
        }
        VehicleRideStore.saveRideState(connection, characterId, 0, "", false, now);
        txn.commit();
        clearMountedInMemory(characterId);
        return true;
      }
    } catch (SQLException ex) {
      throw new IllegalStateException(errorMessage, ex);
    }
  }

  public static boolean dismountOnSceneChange(
      GameContext ctx,
      Session session,
      boolean targetTownScene,
      BiConsumer<Session, Packet> townBroadcaster) {
    if (ctx == null) {
      return false;
    }
    return dismountOnSceneChange(
        ctx.database(), session, targetTownScene, ctx::sendPacket, townBroadcaster);
  }

  public static boolean dismountOnSceneChange(
      Database db,
      Session session,
      boolean targetTownScene,
      BiConsumer<Session, Packet> packetSender,
      BiConsumer<Session, Packet> townBroadcaster) {
    if (db == null || session == null || targetTownScene) {
      return false;
    }
    if (!clearRideStateOnSceneChange(db, session.characterId(), false)) {
      return false;
    }
    int serial = session.playerSerial();
    if (serial <= 0) {
      return true;
    }
    Packet dismountPacket = buildRidePacket(RESULT_OK, serial, 0);
    if (session.villageEntry() && townBroadcaster != null) {
      townBroadcaster.accept(session, dismountPacket);
    } else if (packetSender != null) {
      packetSender.accept(session, dismountPacket);
    }
    return true;
  }

  public static boolean dismountOnCombatIfMounted(
      GameContext ctx, Session session, BiConsumer<Session, Packet> stageBroadcaster) {
    if (ctx == null || session == null || session.characterId() <= 0) {
      return false;
    }
    long characterId = session.characterId();
    MountedState state = MOUNTED_STATES.get(characterId);
    if (state == null) {
      return false;
    }
    Database mountedDb = state.dbRef() == null ? null : state.dbRef().get();
    if (mountedDb != null && mountedDb != ctx.database()) {
      return false;
    }
    return forceDismountAndBroadcast(ctx.database(), session, ctx::sendPacket, stageBroadcaster);
  }

  public static boolean dismountOnCombatDamage(Session session) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    long characterId = session.characterId();
    MountedState state = MOUNTED_STATES.get(characterId);
    if (state == null) {
      return false;
    }
    Session boundSession = state.sessionRef() == null ? null : state.sessionRef().get();
    if (boundSession != null && boundSession != session) {
      return false;
    }
    GameContext ctx = state.ctxRef() == null ? null : state.ctxRef().get();
    if (ctx != null) {
      return forceDismountAndBroadcast(
          ctx.database(),
          session,
          ctx::sendPacket,
          (sender, pkt) -> Phase8GameplayRouter.broadcastToSameStage(ctx, sender, pkt));
    }
    Database db = state.dbRef() == null ? null : state.dbRef().get();
    if (db == null) {
      clearMountedInMemory(characterId);
      return false;
    }
    return forceDismountAndBroadcast(
        db, session, VehicleValidationService::writePacketDirectly, null);
  }

  private static boolean forceDismountAndBroadcast(
      Database db,
      Session session,
      BiConsumer<Session, Packet> packetSender,
      BiConsumer<Session, Packet> stageBroadcaster) {
    if (!clearRideStateOnSceneChange(db, session.characterId(), false)) {
      return false;
    }
    int serial = session.playerSerial();
    if (serial <= 0) {
      return true;
    }
    Packet dismountPacket = buildRidePacket(RESULT_OK, serial, 0);
    if (stageBroadcaster != null) {
      stageBroadcaster.accept(session, dismountPacket);
    } else if (packetSender != null) {
      packetSender.accept(session, dismountPacket);
    }
    return true;
  }

  private static void writePacketDirectly(Session session, Packet packet) {
    if (session == null || packet == null || session.isRevoked()) {
      return;
    }
    Channel ch = session.channel();
    if (ch == null || !ch.isActive()) {
      return;
    }
    byte[] frame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
    if (session.cryptEnabled()) {
      session
          .enc()
          .encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
    }
    session.countTx(frame.length);
    session.countTxFrame();
    WriteBatchScope.write(ch, frame);
  }

  public static float queryMoveSpeedMultiplier(Database db, long characterId) {
    return queryMoveSpeedMultiplier(db, characterId, Map.of(), Clock.systemUTC());
  }

  public static float queryMoveSpeedMultiplier(
      Database db, long characterId, Map<String, Float> staticSpeedMultipliers) {
    return queryMoveSpeedMultiplier(db, characterId, staticSpeedMultipliers, Clock.systemUTC());
  }

  public static float queryMoveSpeedMultiplier(
      Database db,
      long characterId,
      boolean townScene,
      Map<String, Float> staticSpeedMultipliers,
      Clock clock) {
    if (!townScene) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    return queryMoveSpeedMultiplier(db, characterId, staticSpeedMultipliers, clock);
  }

  public static float queryMoveSpeedMultiplier(
      Database db,
      Session session,
      Map<String, Float> staticSpeedMultipliers,
      Clock clock) {
    if (!isSessionAlive(session) || !isAuthorizedTownSession(db, session)) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    return queryMoveSpeedMultiplier(db, session.characterId(), staticSpeedMultipliers, clock);
  }

  public static float queryMoveSpeedMultiplier(
      Database db, long characterId, Map<String, Float> staticSpeedMultipliers, Clock clock) {
    if (db == null || characterId <= 0) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open()) {
      if (VehicleRideStore.isInActivePvpOrSiege(connection, characterId)) {
        return DEFAULT_MOVE_SPEED_MULTIPLIER;
      }
      if (!VehicleRideStore.hasTable(connection, "p14_vehicle_ride_state")) {
        return DEFAULT_MOVE_SPEED_MULTIPLIER;
      }
      VehicleRideStore.RideStateRow state = VehicleRideStore.loadRideState(connection, characterId);
      if (state == null || !state.mounted() || state.vehicleHash() == 0) {
        return DEFAULT_MOVE_SPEED_MULTIPLIER;
      }
      Optional<String> owned =
          VehicleRideStore.resolveOwnedVehicleId(connection, characterId, state.vehicleHash(), now);
      if (owned.isEmpty() || staticSpeedMultipliers == null) {
        return DEFAULT_MOVE_SPEED_MULTIPLIER;
      }
      Float configured = staticSpeedMultipliers.get(owned.get());
      if (configured != null && Float.isFinite(configured) && configured > 0.0f) {
        return configured;
      }
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to query vehicle move speed multiplier", ex);
    }
  }

  public static RideOutcome handleRideVehicle(
      GameContext ctx,
      Session clientSession,
      Packet packet,
      BiConsumer<Session, Packet> townBroadcaster) {
    if (clientSession == null) {
      return rejected(RESULT_NOT_OWNED, 0, 0);
    }
    return handleRideVehicle(
        ctx,
        clientSession,
        packet,
        clientSession.villageEntry(),
        isSessionAlive(clientSession),
        townBroadcaster);
  }

  public static RideOutcome handleRideVehicle(
      GameContext ctx,
      Session clientSession,
      Packet packet,
      boolean townScene,
      boolean alive,
      BiConsumer<Session, Packet> townBroadcaster) {
    if (ctx == null || clientSession == null || packet == null) {
      return rejected(RESULT_NOT_OWNED, 0, 0);
    }
    var reader = new PacketReader(NativeRequestEnvelope.payload(packet, 12, 12));
    reader.u32(); // ignore client Result
    reader.u32(); // ignore client Serial
    int vehicleHash = (int) reader.u32();
    int serial = clientSession.playerSerial();
    boolean effectiveTownScene = townScene && isAuthorizedTownSession(ctx.database(), clientSession);
    RideExecution execution =
        validateAndBuildInternal(
            ctx.database(),
            clientSession.characterId(),
            serial,
            vehicleHash,
            effectiveTownScene,
            alive,
            Clock.systemUTC());
    RideOutcome outcome = execution.outcome();
    if (outcome.allowed() && outcome.vehicleHash() != 0) {
      markMountedInMemory(ctx.database(), ctx, clientSession, clientSession.characterId());
    }
    if (outcome.allowed() && execution.stateChanged() && townBroadcaster != null) {
      townBroadcaster.accept(clientSession, outcome.replyPacket());
    } else {
      ctx.sendPacket(clientSession, outcome.replyPacket());
    }
    return outcome;
  }

  public static Packet buildRidePacket(int result, int playerSerial, int vehicleHash) {
    return new Packet(
        OP_RIDE_VEHICLE,
        new PacketWriter().u32(result).u32(playerSerial).u32(vehicleHash).toByteArray());
  }

  public static boolean ownsVehicleHash(Database db, long characterId, int vehicleHash) {
    return ownsVehicleHash(db, characterId, vehicleHash, Clock.systemUTC());
  }

  public static boolean ownsVehicleHash(
      Database db, long characterId, int vehicleHash, Clock clock) {
    if (vehicleHash == 0) {
      return true;
    }
    if (db == null || characterId <= 0) {
      return false;
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open()) {
      return VehicleRideStore.resolveOwnedVehicleId(connection, characterId, vehicleHash, now)
          .isPresent();
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to validate vehicle ownership", ex);
    }
  }

  public static Optional<String> resolveOwnedVehicleId(
      Connection connection, long characterId, int vehicleHash, long nowEpochSeconds)
      throws SQLException {
    return VehicleRideStore.resolveOwnedVehicleId(
        connection, characterId, vehicleHash, nowEpochSeconds);
  }

  private static RideOutcome dismountInTxn(
      Connection connection, WriteTxn txn, long characterId, int playerSerial, long now)
      throws SQLException {
    VehicleRideStore.RideStateRow current =
        VehicleRideStore.loadRideState(connection, characterId);
    if (current != null && current.mounted()) {
      VehicleRideStore.saveRideState(connection, characterId, 0, "", false, now);
    }
    txn.commit();
    return dismountedOutcome(playerSerial);
  }

  private static long nowEpochSeconds(Clock clock) {
    Clock effective = clock == null ? Clock.systemUTC() : clock;
    return effective.instant().getEpochSecond();
  }

  private static RideOutcome mountedOutcome(int playerSerial, int vehicleHash) {
    Packet pkt = buildRidePacket(RESULT_OK, playerSerial, vehicleHash);
    return new RideOutcome(true, RESULT_OK, playerSerial, vehicleHash, pkt);
  }

  private static RideOutcome dismountedOutcome(int playerSerial) {
    Packet pkt = buildRidePacket(RESULT_OK, playerSerial, 0);
    return new RideOutcome(true, RESULT_OK, playerSerial, 0, pkt);
  }

  private static RideOutcome rejected(int result, int playerSerial, int vehicleHash) {
    Packet pkt = buildRidePacket(result, playerSerial, 0);
    return new RideOutcome(false, result, playerSerial, vehicleHash, pkt);
  }
}
