// 【模块职责】校验城镇载具双维度持有权、场景与存活态门禁、持久化角色骑乘态、构建 0x1089 广播包并支持切图下马与移速查询。
// 【上游入口与下游输出】供 Phase8GameplayRouter / StageLifecycleRouter / CrossStageTransfer 调用，经 VehicleRideStore 读写 SQLite。
// 【线程模型与不变量】所有写入经 WriteTxn 原子提交/回滚；非城镇或死亡态严禁上马；切图与空下马幂等且未骑乘零写锁零建表零广播；只读查询零建表零写锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿采信客户端 Result 或 Serial，勿自创静态表外移速倍率，改动后跑 VehicleRideStateRegression 与 VehicleMountSecurityRegression。

package org.jfzr.feature;

import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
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

  private record CachedRideEntry(
      WeakReference<Database> dbRef,
      boolean mounted,
      String vehicleId,
      long expireAtEpochSeconds) {}

  private static final ConcurrentHashMap<Long, CachedRideEntry> MOVE_SPEED_CACHE =
      new ConcurrentHashMap<>();

  private VehicleValidationService() {}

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
      cacheUnmounted(db, characterId);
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
        String vehicleId = ownedVehicleId.get();
        long expireAt = resolveExpireAtEpochSeconds(connection, characterId, vehicleId);
        VehicleRideStore.saveRideState(connection, characterId, vehicleHash, vehicleId, true, now);
        txn.commit();
        cacheMounted(db, characterId, vehicleId, expireAt);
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
        cacheUnmounted(db, characterId);
        return dismountedOutcome(playerSerial);
      }
      if (VehicleRideStore.isInActivePvpOrSiege(connection, characterId)) {
        VehicleRideStore.saveRideState(connection, characterId, 0, "", false, now);
        txn.commit();
        cacheUnmounted(db, characterId);
        return dismountedOutcome(playerSerial);
      }
      Optional<String> owned =
          VehicleRideStore.resolveOwnedVehicleId(
              connection, characterId, state.vehicleHash(), now, true);
      if (owned.isPresent()) {
        String vehicleId = owned.get();
        long expireAt = resolveExpireAtEpochSeconds(connection, characterId, vehicleId);
        txn.commit();
        cacheMounted(db, characterId, vehicleId, expireAt);
        return mountedOutcome(playerSerial, state.vehicleHash());
      }
      VehicleRideStore.saveRideState(connection, characterId, 0, "", false, now);
      txn.commit();
      cacheUnmounted(db, characterId);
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
    boolean cleared =
        dismountIfMounted(
            db,
            characterId,
            nowEpochSeconds(clock),
            "Failed to clear vehicle ride state on scene change");
    cacheUnmounted(db, characterId);
    return cleared;
  }

  public static int queryActiveTownVehicleHash(
      Database db, long characterId, boolean townScene) {
    return queryActiveTownVehicleHash(db, characterId, townScene, Clock.systemUTC());
  }

  public static int queryActiveTownVehicleHash(
      Database db, long characterId, boolean townScene, Clock clock) {
    if (!townScene || db == null || characterId <= 0) {
      return 0;
    }
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open()) {
      if (!VehicleRideStore.hasTable(connection, "p14_vehicle_ride_state")
          || VehicleRideStore.isInActivePvpOrSiege(connection, characterId)) {
        return 0;
      }
      VehicleRideStore.RideStateRow state = VehicleRideStore.loadRideState(connection, characterId);
      if (state == null || !state.mounted() || state.vehicleHash() == 0) {
        return 0;
      }
      Optional<String> owned =
          VehicleRideStore.resolveOwnedVehicleId(connection, characterId, state.vehicleHash(), now);
      return owned.isPresent() ? state.vehicleHash() : 0;
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to query active town vehicle hash", ex);
    }
  }

  public static RideOutcome restoreAndSyncTownRide(
      GameContext ctx, Session session, BiConsumer<Session, Packet> townBroadcaster) {
    return restoreAndSyncTownRide(ctx, session, townBroadcaster, Clock.systemUTC());
  }

  public static RideOutcome restoreAndSyncTownRide(
      GameContext ctx, Session session, BiConsumer<Session, Packet> townBroadcaster, Clock clock) {
    if (ctx == null || session == null || !session.villageEntry()) {
      return dismountedOutcome(session == null ? 0 : session.playerSerial());
    }
    int serial = session.playerSerial();
    if (session.characterId() <= 0 || serial <= 0) {
      return dismountedOutcome(serial);
    }
    RideOutcome outcome =
        restoreRideState(ctx.database(), session.characterId(), serial, clock);
    if (outcome.allowed() && outcome.vehicleHash() != 0) {
      if (townBroadcaster != null) {
        townBroadcaster.accept(session, outcome.replyPacket());
      } else {
        ctx.sendPacket(session, outcome.replyPacket());
      }
    }
    return outcome;
  }

  public static Optional<Packet> buildVisiblePeerRidePacket(
      Database db, Session peerSession, Clock clock) {
    if (db == null
        || peerSession == null
        || !peerSession.villageEntry()
        || peerSession.characterId() <= 0
        || peerSession.playerSerial() <= 0) {
      return Optional.empty();
    }
    int activeHash = queryActiveTownVehicleHash(db, peerSession.characterId(), true, clock);
    if (activeHash == 0) {
      return Optional.empty();
    }
    return Optional.of(buildRidePacket(RESULT_OK, peerSession.playerSerial(), activeHash));
  }

  public static void invalidateMoveSpeedCache(long characterId) {
    MOVE_SPEED_CACHE.remove(characterId);
  }

  public static float cachedTownMoveSpeedMultiplier(
      Database db, Session session, Map<String, Float> staticSpeedMultipliers) {
    return cachedTownMoveSpeedMultiplier(db, session, staticSpeedMultipliers, Clock.systemUTC());
  }

  public static float cachedTownMoveSpeedMultiplier(
      Database db, Session session, Map<String, Float> staticSpeedMultipliers, Clock clock) {
    if (db == null
        || session == null
        || !session.villageEntry()
        || session.characterId() <= 0
        || !isSessionAlive(session)) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    String dungeonRunId = session.dungeonRunId();
    if (dungeonRunId != null && !dungeonRunId.isBlank()) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    if (staticSpeedMultipliers == null || staticSpeedMultipliers.isEmpty()) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    long characterId = session.characterId();
    CachedRideEntry entry = MOVE_SPEED_CACHE.get(characterId);
    if (entry == null || entry.dbRef().get() != db) {
      if (!isAuthorizedTownSession(db, session)) {
        return DEFAULT_MOVE_SPEED_MULTIPLIER;
      }
      entry = loadMoveSpeedCacheEntry(db, characterId, clock);
      MOVE_SPEED_CACHE.put(characterId, entry);
    }
    if (!entry.mounted() || entry.vehicleId().isEmpty()) {
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    if (entry.expireAtEpochSeconds() > 0L
        && nowEpochSeconds(clock) >= entry.expireAtEpochSeconds()) {
      cacheUnmounted(db, characterId);
      return DEFAULT_MOVE_SPEED_MULTIPLIER;
    }
    Float configured = staticSpeedMultipliers.get(entry.vehicleId());
    if (configured != null && Float.isFinite(configured) && configured > 0.0f) {
      return configured;
    }
    return DEFAULT_MOVE_SPEED_MULTIPLIER;
  }

  private static boolean dismountIfMounted(
      Database db, long characterId, long now, String errorMessage) {
    try (Connection connection = db.open()) {
      if (!VehicleRideStore.hasTable(connection, "p14_vehicle_ride_state")) {
        return false;
      }
      VehicleRideStore.RideStateRow current =
          VehicleRideStore.loadRideState(connection, characterId);
      if (current == null || !current.mounted()) {
        return false;
      }
      try (WriteTxn txn = new WriteTxn(connection)) {
        VehicleRideStore.RideStateRow latest =
            VehicleRideStore.loadRideState(connection, characterId);
        if (latest == null || !latest.mounted()) {
          txn.commit();
          return false;
        }
        VehicleRideStore.saveRideState(connection, characterId, 0, "", false, now);
        txn.commit();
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
    if (ctx == null || session == null || targetTownScene) {
      return false;
    }
    if (!clearRideStateOnSceneChange(ctx.database(), session.characterId(), false)) {
      return false;
    }
    int serial = session.playerSerial();
    if (serial <= 0) {
      return true;
    }
    Packet dismountPacket = buildRidePacket(RESULT_OK, serial, 0);
    if (session.villageEntry() && townBroadcaster != null) {
      townBroadcaster.accept(session, dismountPacket);
    } else {
      ctx.sendPacket(session, dismountPacket);
    }
    return true;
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

  private static void cacheMounted(
      Database db, long characterId, String vehicleId, long expireAtEpochSeconds) {
    if (db != null && characterId > 0) {
      MOVE_SPEED_CACHE.put(
          characterId,
          new CachedRideEntry(
              new WeakReference<>(db), true, vehicleId == null ? "" : vehicleId, expireAtEpochSeconds));
    }
  }

  private static void cacheUnmounted(Database db, long characterId) {
    if (db != null && characterId > 0) {
      MOVE_SPEED_CACHE.put(
          characterId, new CachedRideEntry(new WeakReference<>(db), false, "", 0L));
    }
  }

  private static CachedRideEntry loadMoveSpeedCacheEntry(
      Database db, long characterId, Clock clock) {
    long now = nowEpochSeconds(clock);
    try (Connection connection = db.open()) {
      if (!VehicleRideStore.hasTable(connection, "p14_vehicle_ride_state")
          || VehicleRideStore.isInActivePvpOrSiege(connection, characterId)) {
        return new CachedRideEntry(new WeakReference<>(db), false, "", 0L);
      }
      VehicleRideStore.RideStateRow state = VehicleRideStore.loadRideState(connection, characterId);
      if (state == null || !state.mounted() || state.vehicleHash() == 0) {
        return new CachedRideEntry(new WeakReference<>(db), false, "", 0L);
      }
      Optional<String> owned =
          VehicleRideStore.resolveOwnedVehicleId(connection, characterId, state.vehicleHash(), now);
      if (owned.isEmpty()) {
        return new CachedRideEntry(new WeakReference<>(db), false, "", 0L);
      }
      String vehicleId = owned.get();
      long expireAt = resolveExpireAtEpochSeconds(connection, characterId, vehicleId);
      return new CachedRideEntry(new WeakReference<>(db), true, vehicleId, expireAt);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to load vehicle move speed cache entry", ex);
    }
  }

  private static long resolveExpireAtEpochSeconds(
      Connection connection, long characterId, String vehicleId) throws SQLException {
    if (vehicleId == null || vehicleId.isEmpty() || isAccountPermanentVehicle(connection, characterId, vehicleId)) {
      return 0L;
    }
    if (!VehicleRideStore.hasTable(connection, "p14_character_vehicle")) {
      return 0L;
    }
    String sql =
        "SELECT expire_at FROM p14_character_vehicle WHERE character_id=? AND vehicle_id=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, vehicleId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }

  private static boolean isAccountPermanentVehicle(
      Connection connection, long characterId, String vehicleId) throws SQLException {
    if (!VehicleRideStore.hasTable(connection, "game_character")) {
      return false;
    }
    long accountId = -1L;
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT account_id FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          accountId = rs.getLong(1);
        }
      }
    }
    if (accountId <= 0) {
      return false;
    }
    if (VehicleRideStore.hasTable(connection, "p14_permanent_vehicle")
        && existsByOwnerAndId(
            connection,
            "SELECT 1 FROM p14_permanent_vehicle WHERE account_id=? AND vehicle_id=? LIMIT 1",
            accountId,
            vehicleId)) {
      return true;
    }
    return VehicleRideStore.hasTable(connection, "p4_account_collection")
        && existsByOwnerAndId(
            connection,
            "SELECT 1 FROM p4_account_collection WHERE account_id=? AND category='VEHICLE' AND collection_id=? LIMIT 1",
            accountId,
            vehicleId);
  }

  private static boolean existsByOwnerAndId(
      Connection connection, String sql, long ownerId, String id) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setString(2, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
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
