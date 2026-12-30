/* 【模块职责】处理练习场木桩召唤/收回（0x4306/0xAD1D）与房间战斗态更新（0x315E/0x8A7B/0x7A82）。
 * 【上游入口与下游输出】P12ProgressionMiscService 派发；校验场景归属、练习场上下文与通关证明后更新房间态。
 * 【线程模型与不变量】WeakHashMap 绑定 StageRoom 生命周期，房间释放即回收；零假计数落库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整木桩上限或数值区间后运行 ActorMiscRoutesRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.jfzr.social.community.SocialBody;

final class ActorPracticeAndCombatService {
  static final int MAX_PRACTICE_NPCS_PER_ROOM = 8;
  static final int MAX_NPC_ID_LENGTH = 64;
  static final int MAX_STAGE_CHAIN_COUNT = 100;

  record PracticeDummy(int serial, int ownerCharacterId, String npcId, long summonedAtMs) {}

  static final class CombatActorFlags {
    volatile boolean overCritical;
    volatile float sicknessRatio;
    volatile int stageClearChain;
  }

  private static final class PracticeRoomState {
    final AtomicInteger serialSeq = new AtomicInteger(1);
    final ConcurrentHashMap<Integer, PracticeDummy> dummies = new ConcurrentHashMap<>();
  }

  private static final Map<StageRoom, PracticeRoomState> PRACTICE_ROOMS = new WeakHashMap<>();
  private static final Map<StageRoom, CombatActorFlags> COMBAT_FLAGS = new WeakHashMap<>();

  private ActorPracticeAndCombatService() {}

  static void summonPracticeNpc(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    String npcId = body.id();
    body.done();
    require(npcId.length() <= MAX_NPC_ID_LENGTH, "practice npcId too long");

    StageRoom room = requirePracticeRoom(stateDao, characterId, clientSession);
    PracticeRoomState state = practiceState(room, true);
    synchronized (state) {
      require(state.dummies.size() < MAX_PRACTICE_NPCS_PER_ROOM, "practice npc limit reached");
      int serial = state.serialSeq.getAndIncrement();
      state.dummies.put(
          serial, new PracticeDummy(serial, characterId, npcId, System.currentTimeMillis()));
    }
    overrides.put("Result", 0);
  }

  static void unsummonPracticeNpc(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    int targetSerial = body.number();
    body.done();
    require(targetSerial >= 0, "invalid practice npc serial");

    StageRoom room = requirePracticeRoom(stateDao, characterId, clientSession);
    PracticeRoomState state = practiceState(room, false);
    require(state != null, "no active practice npcs");
    synchronized (state) {
      if (targetSerial == 0) {
        int removed = removeOwnedDummies(state, characterId);
        require(removed > 0, "no owned practice npcs to unsummon");
        return;
      }
      PracticeDummy existing = state.dummies.get(targetSerial);
      require(existing != null && existing.ownerCharacterId() == characterId,
          "practice npc not found or not owned");
      state.dummies.remove(targetSerial);
    }
  }

  static void changeOverCritical(
      int characterId, Session clientSession, Packet packet) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    boolean enabled = body.bit();
    body.done();

    StageRoom room = requireBoundCombatRoom(characterId, clientSession);
    combatFlags(room, true).overCritical = enabled;
  }

  static void changeSicknessRatio(
      int characterId, Session clientSession, Packet packet) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    float ratio = Float.intBitsToFloat(body.number());
    body.done();
    require(Float.isFinite(ratio) && ratio >= 0.0f && ratio <= 1.0f,
        "sickness ratio out of bounds");

    StageRoom room = requireBoundCombatRoom(characterId, clientSession);
    combatFlags(room, true).sicknessRatio = ratio;
  }

  static void updateChainByStageClear(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet) {
    Packet decoded = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(decoded);
    int chainCount = body.positive();
    body.done();
    require(chainCount <= MAX_STAGE_CHAIN_COUNT, "stage chain count out of bounds");

    StageRoom room = requireBoundCombatRoom(characterId, clientSession);
    boolean cleared = room.combat().settlementDone()
        || hasPersistedStageClear(stateDao, characterId, clientSession.currentStage());
    require(cleared, "stage clear proof required");
    combatFlags(room, true).stageClearChain = chainCount;
  }

  static int activePracticeNpcCount(StageRoom room) {
    PracticeRoomState state = practiceState(room, false);
    return state == null ? 0 : state.dummies.size();
  }

  static CombatActorFlags currentCombatFlags(StageRoom room) {
    return combatFlags(room, false);
  }

  private static StageRoom requireBoundCombatRoom(int characterId, Session clientSession) {
    require(clientSession != null && clientSession.accountId() > 0L, "missing authenticated account");
    require(characterId > 0 && clientSession.characterId() == characterId, "no selected actor");
    require(!clientSession.villageEntry(), "combat route rejected in village");
    int playerSerial = clientSession.playerSerial();
    require(playerSerial > 0, "no player in scene");
    StageRoom room = clientSession.stageRoom();
    require(room != null && room.combat().playerSerial() == playerSerial, "outside bound room");
    return room;
  }

  private static StageRoom requirePracticeRoom(
      P12WaveStateDao stateDao, int characterId, Session clientSession) {
    StageRoom room = requireBoundCombatRoom(characterId, clientSession);
    if (room.practice() != null) {
      return room;
    }
    String stageId = clientSession.currentStage();
    require(isPracticeStage(stateDao, stageId), "practice route requires training room");
    return room;
  }

  private static boolean isPracticeStage(P12WaveStateDao stateDao, String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    String lower = stageId.toLowerCase(Locale.ROOT);
    if (lower.contains("training") || lower.contains("practice")) {
      return true;
    }
    return stateDao.runRead(conn -> queryStageInfoPracticeFlag(conn, stageId));
  }

  private static boolean queryStageInfoPracticeFlag(Connection conn, String stageId)
      throws SQLException {
    if (!tableExists(conn, "StageInfo")) {
      return false;
    }
    String sql =
        "SELECT IsPractice, Practice_Enable FROM StageInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, stageId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        return Boolean.parseBoolean(rows.getString(1)) || Boolean.parseBoolean(rows.getString(2));
      }
    }
  }

  private static boolean hasPersistedStageClear(
      P12WaveStateDao stateDao, int characterId, String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    return stateDao.runRead(conn -> {
      if (!tableExists(conn, "character_stage_clear")) {
        return false;
      }
      String sql =
          "SELECT 1 FROM character_stage_clear WHERE character_id = ? AND stage_id = ? LIMIT 1";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setInt(1, characterId);
        stmt.setString(2, stageId);
        try (ResultSet rows = stmt.executeQuery()) {
          return rows.next();
        }
      }
    });
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int removeOwnedDummies(PracticeRoomState state, int characterId) {
    int removed = 0;
    for (Map.Entry<Integer, PracticeDummy> entry : state.dummies.entrySet()) {
      if (entry.getValue().ownerCharacterId() == characterId
          && state.dummies.remove(entry.getKey(), entry.getValue())) {
        removed++;
      }
    }
    return removed;
  }

  private static PracticeRoomState practiceState(StageRoom room, boolean create) {
    if (room == null) {
      return null;
    }
    synchronized (PRACTICE_ROOMS) {
      PracticeRoomState state = PRACTICE_ROOMS.get(room);
      if (state == null && create) {
        state = new PracticeRoomState();
        PRACTICE_ROOMS.put(room, state);
      }
      return state;
    }
  }

  private static CombatActorFlags combatFlags(StageRoom room, boolean create) {
    if (room == null) {
      return null;
    }
    synchronized (COMBAT_FLAGS) {
      CombatActorFlags flags = COMBAT_FLAGS.get(room);
      if (flags == null && create) {
        flags = new CombatActorFlags();
        COMBAT_FLAGS.put(room, flags);
      }
      return flags;
    }
  }
}
