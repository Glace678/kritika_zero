// 【模块职责】管理观战房间状态、角色战斗选择/取消、混沌塔难度校验、掷骰防重摇与城镇木桩峰值持久状态机。
// 【上游入口与下游输出】StageVisitRequests 与 P12CombatStageService 委派调用；读写 g12_* 与 p12_progression_state。
// 【线程模型与不变量】所有状态迁移均先校验合法性与前置状态，非法或截断报文不落库；木桩峰值跨重启单调递增。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更状态机或边界后运行 LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import io.netty.channel.Channel;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLobbyStateStore {
  static final Logger log = LoggerFactory.getLogger(StageLobbyStateStore.class);
  public static final int MAX_CHAOS_DIFFICULTY = 10;
  public static final long MAX_VALID_VILLAGE_DPS = 10_000_000_000L;
  public static final long MAX_ONLINE_VILLAGE_DPS_DELTA = 100_000_000L;
  public static final String KEY_VILLAGE_DPS_PEAK = "village_dps_peak";
  public static final String KEY_VILLAGE_DPS_SESSION = "village_dps_session";
  public static final long WATCHABLE_ROOM_TTL_MS = 30L * 60L * 1000L;
  public static final int DEFAULT_RECHALLENGE_FATIGUE_COST = 1;
  public static final String INTRUSION_MISSED_DROP_ID = "__MISSED__";
  public static final int S2C_WATCH_LOAD_END = 27408;
  public static final int S2C_CHANGE_SECTOR_LOAD_END = 31622;
  public static final int S2C_STAGE_MOVE_FINISHED = 19661;
  private static volatile Clock clock = Clock.systemUTC();
  private static final ConcurrentHashMap<Integer, Session> TRACKED_HOST_SESSIONS =
      new ConcurrentHashMap<>();

  private StageLobbyStateStore() {}

  public static void setIntrusionRollSupplierForTest(DoubleSupplier supplier) {
    StageRunIntrusions.setIntrusionRollSupplierForTest(supplier);
  }

  static double nextIntrusionRoll(SecureRandom fallback) {
    return StageRunIntrusions.nextIntrusionRoll(fallback);
  }

  public record WatchableRoom(
      long roomNumber,
      int hostCharacterId,
      int stageHash,
      String sectorId,
      int difficulty,
      int routeIndex,
      boolean pvp,
      List<Integer> classes) {}

  public record IntrusionRunRecord(
      int characterId, String runKey, String stageId, String npcId, String dropId, long triggeredAt) {
    public boolean triggered() {
      return npcId != null && !npcId.isBlank() && !INTRUSION_MISSED_DROP_ID.equals(dropId);
    }
  }

  public record TransformState(
      int characterId,
      String runKey,
      String stageId,
      int targetSerial,
      String npcId,
      String sourceTable,
      String baseNpcId,
      String npcRank,
      int npcLevel,
      boolean movePosition,
      long updatedAt) {}

  public static void ensureSchema(Connection conn) throws SQLException {
    StageLobbyTables.ensureSchema(conn);
  }

  public static void useClock(Clock customClock) {
    clock = Objects.requireNonNull(customClock, "clock");
  }

  public static void resetClock() {
    clock = Clock.systemUTC();
  }

  public static void observeSession(Session session) {
    if (session != null && session.characterId() > 0) {
      TRACKED_HOST_SESSIONS.put(session.characterId(), session);
    }
  }

  public static void forgetSession(int characterId) {
    if (characterId > 0) {
      TRACKED_HOST_SESSIONS.remove(characterId);
      VillageTrainingDps.forgetCharacter(characterId);
      unregisterSpectator(characterId);
    }
  }

  public static boolean isHostSessionTracked(int characterId) {
    return characterId > 0 && TRACKED_HOST_SESSIONS.containsKey(characterId);
  }

  public static Set<Integer> spectatorsForRoom(long roomNumber) {
    return StageWatchRooms.spectators.ids(roomNumber);
  }

  public static List<Session> spectatorSessionsForRoom(long roomNumber) {
    return StageWatchRooms.spectators.sessions(roomNumber);
  }

  public static void unregisterSpectator(int characterId) {
    StageWatchRooms.spectators.leave(characterId);
  }

  public static void registerWatchableRoom(P12WaveStateDao dao, long room, int host, int stageHash,
      String sector, int difficulty, int route, boolean pvp) {
    StageWatchRooms.register(dao, room, host, stageHash, sector, difficulty, route, pvp);
  }

  public static void registerWatchableRoom(P12WaveStateDao dao, long room, int host, int stageHash,
      String sector, int difficulty, int route, boolean pvp, List<Integer> classes) {
    StageWatchRooms.register(dao, room, host, stageHash, sector, difficulty, route, pvp, classes);
  }

  public static void closeWatchableRoom(P12WaveStateDao dao, long roomNumber) {
    StageWatchRooms.close(dao, roomNumber);
  }

  static void closeAndNotifyWatchers(P12WaveStateDao dao, long room) {
    List<Session> viewers = StageWatchRooms.close(dao, room);
    if (viewers.isEmpty()) {
      return;
    }
    Packet finished = buildStageMoveFinishedPacket(true);
    if (finished != null) {
      for (Session viewer : viewers) {
        sendDirectS2c(viewer, finished);
      }
    }
  }

  static boolean releaseWatchSession(Session owner) {
    StageWatchRooms.spectators.leaveSession(owner);
    return TRACKED_HOST_SESSIONS.remove(owner.characterId(), owner);
  }

  static void handleWatchStage(P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    StageWatchRooms.watch(dao, characterId, null, packet, overrides);
  }

  static void handleWatchStage(P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    StageWatchRooms.watch(dao, characterId, session, packet, overrides);
  }

  static long now() {
    return clock.millis();
  }

  static void handleRoleCombatSelect(
       P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    StageLobbySelections.handleRoleCombatSelect(dao, characterId, packet, overrides);
  }

  static void handleTransformMonster(
       P12WaveStateDao dao, int characterId, Session clientSession, Packet packet, Map<String, Object> overrides) {
    StageMonsterTransforms.handleTransformMonster(dao, characterId, clientSession, packet, overrides);
  }

  public static String resolveCombatTransformNpcId(
       P12WaveStateDao dao, int characterId, Session clientSession, int serial) {
    return StageMonsterTransforms.resolveCombatTransformNpcId(dao, characterId, clientSession, serial);
  }

  public static TransformState loadActiveTransform(
       P12WaveStateDao dao, int characterId, Session clientSession) {
    return StageMonsterTransforms.loadActiveTransform(dao, characterId, clientSession);
  }

  public static IntrusionRunRecord loadRunIntrusionRecord(
       P12WaveStateDao dao, int characterId, Session clientSession) {
    return StageRunIntrusions.loadRunIntrusionRecord(dao, characterId, clientSession);
  }

  static boolean claimAndRollRunIntrusion(
      P12WaveStateDao dao,
      int characterId,
      String runKey,
      String stageId,
      String npcId,
      String dropId,
      double probability,
      DoubleSupplier rollSupplier) {
    return StageRunIntrusions.claimAndRollRunIntrusion(dao, characterId, runKey, stageId, npcId, dropId, probability, rollSupplier);
  }

  public static String consumeRunIntrusionDrop(
       P12WaveStateDao dao, int characterId, Session clientSession, String defeatedNpcId) {
    return StageRunIntrusions.consumeRunIntrusionDrop(dao, characterId, clientSession, defeatedNpcId);
  }

  static void handleRequestRechallenge(
       P12WaveStateDao dao, int characterId, Session clientSession, Map<String, Object> overrides) {
    StageRechallenge.handleRequestRechallenge(dao, characterId, clientSession, overrides);
  }

  static void handleRequestRechallenge(
       GameContext context, P12WaveStateDao dao, int characterId, Session clientSession, Map<String, Object> overrides) {
    StageRechallenge.handleRequestRechallenge(context, dao, characterId, clientSession, overrides);
  }

  static String resolveStageContext( P12WaveStateDao dao, int characterId, Session clientSession) {
    return StageLobbyScenes.resolveStageContext(dao, characterId, clientSession);
  }

  static boolean hasSelectedCombatStage(P12WaveStateDao dao, int characterId) {
    return StageLobbyScenes.hasSelectedCombatStage(dao, characterId);
  }

  static void handleRoleCombatCancel( P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    StageLobbySelections.handleRoleCombatCancel(dao, characterId, overrides);
  }

  static void handleSelectChaosDifficulty( P12WaveStateDao dao, int characterId, Packet packet) {
    StageLobbySelections.handleSelectChaosDifficulty(dao, characterId, packet);
  }

  static void handleRollDice(
       P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    StageLobbySelections.handleRollDice(dao, characterId, packet, overrides);
  }

  static void handleChangeVillageDps(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      ConcurrentHashMap<Integer, Long> peakCache,
      Map<String, Object> overrides) {
    VillageTrainingDps.handleChangeVillageDps(dao, characterId, clientSession, packet, peakCache, overrides);
  }

  static void handleChangeVillageDps(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      ConcurrentHashMap<Integer, Long> peakCache,
      Map<String, Object> overrides) {
    VillageTrainingDps.handleChangeVillageDps(context, dao, characterId, clientSession, packet, peakCache, overrides);
  }

  public static long loadPersistedVillageDps(
       P12WaveStateDao dao, int characterId, ConcurrentHashMap<Integer, Long> peakCache) {
    return VillageTrainingDps.loadPersistedVillageDps(dao, characterId, peakCache);
  }

  public static long loadCurrentVillageDps(P12WaveStateDao dao, int characterId) {
    return VillageTrainingDps.loadCurrentVillageDps(dao, characterId);
  }

  public static void resetVillageDpsSession(P12WaveStateDao dao, int characterId) {
    VillageTrainingDps.resetVillageDpsSession(dao, characterId);
  }

  public static void resetVillageDpsAll(P12WaveStateDao dao, int characterId) {
    VillageTrainingDps.resetVillageDpsAll(dao, characterId);
  }

  static boolean isOnlineSession(Session session) {
    return StageLobbyScenes.isOnlineSession(session);
  }

  public static boolean isValidStageDifficulty(int difficulty) {
    return StageLobbyScenes.isValidStageDifficulty(difficulty);
  }

  static boolean isHostUnavailableForWatch(int hostCharacterId, Session clientSession) {
    Session host = TRACKED_HOST_SESSIONS.get(hostCharacterId);
    if (host == null) {
      return isOnlineSession(clientSession);
    }
    if (host.isRevoked() || host.villageEntry() || StageLobbyScenes.isInTownScene(host)) {
      return true;
    }
    return host.channel() != null && !host.channel().isActive();
  }

  static Packet buildWatchLoadEndPacket(int hostCharacterId) {
    if (!P12BinaryWireCodec.supportsS2c(S2C_WATCH_LOAD_END)) {
      return null;
    }
    Session host = TRACKED_HOST_SESSIONS.get(hostCharacterId);
    float[] startPos = copyVec3OrZero(host == null ? null : host.scenePosition());
    float[] startDir = copyVec3OrZero(host == null ? null : host.sceneDirection());
    return P12BinaryWireCodec.encodeS2c(
        S2C_WATCH_LOAD_END, Map.of("StartPosition", startPos, "StartDirection", startDir));
  }

  static Packet buildChangeSectorLoadEndPacket(Session host) {
    if (host == null || !P12BinaryWireCodec.supportsS2c(S2C_CHANGE_SECTOR_LOAD_END)) {
      return null;
    }
    float[] pos = copyVec3OrZero(host.scenePosition());
    float[] dir = copyVec3OrZero(host.sceneDirection());
    return P12BinaryWireCodec.encodeS2c(
        S2C_CHANGE_SECTOR_LOAD_END,
        Map.of("Serial", host.playerSerial(), "Position", pos, "Direction", dir));
  }

  static Packet buildStageMoveFinishedPacket(boolean removeStage) {
    if (!P12BinaryWireCodec.supportsS2c(S2C_STAGE_MOVE_FINISHED)) {
      return null;
    }
    return P12BinaryWireCodec.encodeS2c(
        S2C_STAGE_MOVE_FINISHED, Map.of("RemoveStage", removeStage));
  }

  static void broadcastToSpectators(long roomNumber, Packet packet) {
    if (roomNumber <= 0L || packet == null) {
      return;
    }
    for (Session spectator : spectatorSessionsForRoom(roomNumber)) {
      sendDirectS2c(spectator, packet);
    }
  }

  private static float[] copyVec3OrZero(float[] source) {
    if (source != null && source.length == 3) {
      return new float[] {source[0], source[1], source[2]};
    }
    return new float[] {0.0F, 0.0F, 0.0F};
  }

  private static void sendDirectS2c(Session target, Packet packet) {
    if (target == null || target.isRevoked() || target.channel() == null || !target.channel().isActive()) {
      return;
    }
    Channel channel = target.channel();
    Runnable sendTask =
        () -> {
          if (!channel.isActive()) {
            return;
          }
          byte[] frame =
              FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
          if (target.cryptEnabled()) {
            target
                .enc()
                .encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
          }
          target.countTx(frame.length);
          target.countTxFrame();
          WriteBatchScope.write(channel, frame);
        };
    if (channel.eventLoop() == null || channel.eventLoop().inEventLoop()) {
      sendTask.run();
    } else {
      channel.eventLoop().execute(sendTask);
    }
  }

  public static int purgeExpiredWatchableRooms(P12WaveStateDao dao, long nowMs) {
    return StageWatchRooms.purgeExpired(dao, nowMs);
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    return StageLobbyTables.tableExists(conn, tableName);
  }

  static boolean hasTableColumn(Connection conn, String tableName, String columnName) throws SQLException {
    return StageLobbyTables.hasTableColumn(conn, tableName, columnName);
  }

  static boolean canShowTeleportGuidePopup(Session session) {
    return StageLobbyScenes.canShowTeleportGuidePopup(session);
  }

  static String resolveTeleportGuideContext(Session session) {
    return StageLobbyScenes.resolveTeleportGuideContext(session);
  }

  static Set<String> tableColumns(Connection conn, String tableName) throws SQLException {
    return StageLobbyTables.tableColumns(conn, tableName);
  }

  static boolean isCombatReadable(Session session) {
    return StageLobbyScenes.isCombatReadable(session);
  }

  public static String resolveStageRunKey(Session session) {
    return StageLobbyScenes.resolveStageRunKey(session);
  }

  static boolean isInCombatDungeon(Session session) {
    return StageLobbyScenes.isInCombatDungeon(session);
  }

  static long parseNonNegativeLong(String raw) {
    return StageLobbyScenes.parseNonNegativeLong(raw);
  }

}
