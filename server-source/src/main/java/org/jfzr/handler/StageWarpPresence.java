// 【模块职责】保存角色普通传送门位置效果，并提供当前会话已确认的门状态。
// 【上游入口与下游输出】房间移动调用 store；成功后才更新内存与回执。
// 【线程模型与不变量】迟到的离门不能抹除另一个门；关闭旧会话不清除重连状态。
// 【安全修改指南】在隔离数据库核对交叠进出、写失败与正常重试。
package org.jfzr.handler;

import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.handler.StageSectorRouter.WarpGateState;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class StageWarpPresence {
  private record Presence(WeakReference<Session> owner, WarpGateState state) {}

  private static final ConcurrentHashMap<Long, Presence> ACTIVE = new ConcurrentHashMap<>();

  private StageWarpPresence() {}

  static WarpGateState active(long characterId, String stage, String sector) {
    Presence presence = ACTIVE.get(characterId);
    if (presence == null) {
      return null;
    }
    Session owner = presence.owner().get();
    WarpGateState state = presence.state();
    if (owner == null
        || owner.characterId() != characterId
        || !state.stageId().equals(owner.currentStage())
        || !state.sectorId().equals(owner.combatSector())) {
      ACTIVE.remove(characterId, presence);
      return null;
    }
    return state.stageId().equals(stage) && state.sectorId().equals(sector) ? state : null;
  }

  static void forget(Session owner) {
    ACTIVE.computeIfPresent(
        (long) owner.characterId(),
        (id, presence) -> presence.owner().get() == owner ? null : presence);
  }

  static boolean store(Database database, Session owner, WarpGateState state) {
    try {
      persist(database, state);
    } catch (SQLException failure) {
      log.warn(
          "[Game] persist warp gate failed char={} gate={}: {}",
          state.characterId(),
          state.gateId(),
          failure.getMessage());
      return false;
    }
    if (state.stepIn()) {
      ACTIVE.put(state.characterId(), new Presence(new WeakReference<>(owner), state));
    } else {
      ACTIVE.computeIfPresent(
          state.characterId(), (id, current) -> leaving(current, owner, state) ? null : current);
    }
    return true;
  }

  private static boolean leaving(Presence current, Session owner, WarpGateState exit) {
    WarpGateState active = current.state();
    return current.owner().get() == owner
        && active.stageId().equals(exit.stageId())
        && active.sectorId().equals(exit.sectorId())
        && active.gateId().equals(exit.gateId());
  }

  private static void persist(Database database, WarpGateState state) throws SQLException {
    try (Connection conn = database.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_location_effect_state("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
              + "gate_id TEXT NOT NULL, step_in INTEGER NOT NULL, location_effect TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, stage_id, sector_id, gate_id))");
      String sql =
          "INSERT INTO character_location_effect_state"
              + "(character_id,stage_id,sector_id,gate_id,step_in,location_effect,updated_at)"
              + " VALUES(?,?,?,?,?,?,?) ON CONFLICT(character_id,stage_id,sector_id,gate_id) DO UPDATE SET"
              + " step_in=excluded.step_in, location_effect=excluded.location_effect, updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, state.characterId());
        ps.setString(2, state.stageId());
        ps.setString(3, state.sectorId());
        ps.setString(4, state.gateId());
        ps.setInt(5, state.stepIn() ? 1 : 0);
        ps.setString(6, state.locationEffect());
        ps.setLong(7, state.updatedAtMillis());
        ps.executeUpdate();
      }
    }
  }
}
