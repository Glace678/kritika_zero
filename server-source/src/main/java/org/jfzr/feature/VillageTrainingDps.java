// 【模块职责】管理城镇训练面板的会话与历史峰值。
// 【上游入口与下游输出】由 StageLobbyStateStore 与现役玩法调用，保留原有协议字段。
// 【线程模型与不变量】接受服务端计算的攻击力，不把客户端上报值作为峰值。
// 【安全修改指南】用原舞台玩法回归与真实 SQLite 的回滚、重开结果验证。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.WaveCharacterState;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;
import static org.jfzr.feature.StageLobbyScenes.isInCombatDungeon;
import static org.jfzr.feature.StageLobbyScenes.isInTownScene;
import static org.jfzr.feature.StageLobbyScenes.parseNonNegativeLong;
import static org.jfzr.feature.StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK;
import static org.jfzr.feature.StageLobbyStateStore.KEY_VILLAGE_DPS_SESSION;
import static org.jfzr.feature.StageLobbyStateStore.MAX_VALID_VILLAGE_DPS;
import static org.jfzr.feature.StageLobbyStateStore.log;

final class VillageTrainingDps {
  private VillageTrainingDps() {}

  private static final long VILLAGE_DPS_WARN_INTERVAL_MS = 30_000L;
  private static final ConcurrentHashMap<Integer, Long> VILLAGE_DPS_WARN_AT =
      new ConcurrentHashMap<>();
  static void handleChangeVillageDps(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      ConcurrentHashMap<Integer, Long> peakCache,
      Map<String, Object> overrides) {
    handleChangeVillageDps(null, dao, characterId, clientSession, packet, peakCache, overrides);
  }

  static void handleChangeVillageDps(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      ConcurrentHashMap<Integer, Long> peakCache,
      Map<String, Object> overrides) {
    if (dao == null || characterId <= 0 || packet == null || packet.bodyLength() < 8
        || !canUpdateVillageDps(clientSession)) {
      overrides.put("Value", loadPersistedVillageDps(dao, characterId, peakCache));
      return;
    }
    long reported = new PacketReader(packet.body()).u64();
    OptionalLong authoritativeOpt =
        context != null
            ? TownCombatPowerSync.computeAuthoritativeCombatPower(
                context, clientSession, context.characters().findById((long) characterId))
            : TownCombatPowerSync.computeAuthoritativeCombatPower(
                dao.database(), clientSession, characterId);
    if (authoritativeOpt.isEmpty()) {
      long existingPeak = loadPersistedVillageDps(dao, characterId, peakCache);
      warnVillageDpsAnomaly(characterId, reported, existingPeak, -1L, "authoritative_unavailable");
      overrides.put("Value", existingPeak);
      return;
    }
    long authoritativePower = authoritativeOpt.getAsLong();
    if (authoritativePower < 0L || authoritativePower > MAX_VALID_VILLAGE_DPS) {
      long existingPeak = loadPersistedVillageDps(dao, characterId, peakCache);
      warnVillageDpsAnomaly(characterId, reported, existingPeak, authoritativePower, "out_of_range");
      overrides.put("Value", existingPeak);
      return;
    }
    long previous = dao.runAtomic(true, conn -> {
      long last = parseNonNegativeLong(WaveCharacterState.readProgressionValue(
          conn, characterId, KEY_VILLAGE_DPS_PEAK, "0"));
      writeScores(conn, characterId, authoritativePower, Math.max(last, authoritativePower));
      return last;
    });
    if (reported != authoritativePower) {
      warnVillageDpsAnomaly(characterId, reported, previous, authoritativePower, "client_mismatch");
    }
    if (peakCache != null) {
      peakCache.merge(characterId, Math.max(previous, authoritativePower), Math::max);
    }
    overrides.put("Value", authoritativePower);
  }

  private static void writeScores(Connection conn, int id, long session, long peak) throws SQLException {
    long now = System.currentTimeMillis();
    writeScore(conn, id, KEY_VILLAGE_DPS_SESSION, session, now);
    writeScore(conn, id, KEY_VILLAGE_DPS_PEAK, peak, now);
  }

  private static void writeScore(Connection conn, int id, String key, long value, long now) throws SQLException {
    WaveCharacterState.writeProgressionValue(conn, id, key, Long.toString(value),
        (int) Math.min(Integer.MAX_VALUE, value), now);
  }

  private static void warnVillageDpsAnomaly(
      int characterId, long reported, long existingPeak, long authoritative, String reason) {
    long now = System.currentTimeMillis();
    Long last = VILLAGE_DPS_WARN_AT.get(characterId);
    if (last != null && now - last < VILLAGE_DPS_WARN_INTERVAL_MS) {
      return;
    }
    if (VILLAGE_DPS_WARN_AT.size() > 4096) {
      VILLAGE_DPS_WARN_AT.clear();
    }
    VILLAGE_DPS_WARN_AT.put(characterId, now);
    log.warn(
        "[village-dps] ignored client-reported 0x140C value char={} reason={} reported={} authoritative={} existingPeak={}",
        characterId,
        reason,
        reported,
        authoritative,
        existingPeak);
  }

  static long loadPersistedVillageDps(
      P12WaveStateDao dao, int characterId, ConcurrentHashMap<Integer, Long> peakCache) {
    if (characterId <= 0) {
      return 0L;
    }
    long persisted = loadVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_PEAK);
    if (peakCache != null) {
      if (persisted > 0L) {
        peakCache.put(characterId, persisted);
      } else {
        peakCache.remove(characterId);
      }
    }
    return persisted;
  }

  static long loadCurrentVillageDps(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    return loadVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_SESSION);
  }

  static void resetVillageDpsSession(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    persistVillageDpsKey(dao, characterId, KEY_VILLAGE_DPS_SESSION, 0L);
  }

  static void resetVillageDpsAll(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      writeScores(conn, characterId, 0L, 0L);
      return null;
    });
  }

  private static long loadVillageDpsKey(P12WaveStateDao dao, int characterId, String key) {
    if (dao == null) {
      return 0L;
    }
    return parseNonNegativeLong(dao.loadProgressionValue(characterId, key, "0"));
  }

  private static void persistVillageDpsKey(
      P12WaveStateDao dao, int characterId, String key, long value) {
    dao.upsertProgressionState(
        characterId, key, Long.toString(value), (int) Math.min(Integer.MAX_VALUE, value));
  }
  private static boolean canUpdateVillageDps(Session session) {
    if (session != null && session.channel() != null) {
      return isInTownScene(session);
    }
    return !isInCombatDungeon(session);
  }

  static void forgetCharacter(int characterId) {
    VILLAGE_DPS_WARN_AT.remove(characterId);
  }
}
