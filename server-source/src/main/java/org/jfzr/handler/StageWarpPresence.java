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
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.handler.StageSectorRouter.WarpGateState;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class StageWarpPresence {
  private static final int MAX_PERSISTED_GATES_PER_CHARACTER = 16;

  private record Presence(WeakReference<Session> owner, WarpGateState state) {}

  private static final ConcurrentHashMap<Long, Presence> ACTIVE = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Long, Presence> LAST_EXIT = new ConcurrentHashMap<>();
  private static final Set<Database> INITIALIZED_DATABASES =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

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
    if (owner == null) {
      return;
    }
    long characterId = owner.characterId();
    ACTIVE.computeIfPresent(
        characterId, (id, presence) -> presence.owner().get() == owner ? null : presence);
    LAST_EXIT.computeIfPresent(
        characterId, (id, presence) -> presence.owner().get() == owner ? null : presence);
  }

  static void clearCharacter(Database database, Session owner) {
    if (owner == null) {
      return;
    }
    forget(owner);
    long characterId = owner.characterId();
    if (database == null || characterId <= 0L) {
      return;
    }
    try (Connection conn = database.open()) {
      if (!StageSectorRouter.tableExists(conn, "character_location_effect_state")) {
        return;
      }
      try (PreparedStatement ps =
          conn.prepareStatement("DELETE FROM character_location_effect_state WHERE character_id=?")) {
        ps.setLong(1, characterId);
        ps.executeUpdate();
      }
    } catch (SQLException failure) {
      log.warn(
          "[Game] clear warp gate persistence failed char={}: {}",
          characterId,
          failure.getMessage());
    }
  }

  static boolean store(Database database, Session owner, WarpGateState state) {
    if (isConfirmedDuplicate(owner, state)) {
      return true;
    }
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
      LAST_EXIT.remove(state.characterId());
    } else {
      ACTIVE.computeIfPresent(
          state.characterId(), (id, current) -> leaving(current, owner, state) ? null : current);
      LAST_EXIT.put(state.characterId(), new Presence(new WeakReference<>(owner), state));
    }
    return true;
  }

  private static boolean isConfirmedDuplicate(Session owner, WarpGateState state) {
    if (owner == null) {
      return false;
    }
    if (state.stepIn()) {
      return sameConfirmed(ACTIVE.get(state.characterId()), owner, state);
    }
    Presence current = ACTIVE.get(state.characterId());
    if (current != null && leaving(current, owner, state)) {
      return false;
    }
    return sameConfirmed(LAST_EXIT.get(state.characterId()), owner, state);
  }

  private static boolean sameConfirmed(Presence presence, Session owner, WarpGateState state) {
    if (presence == null || presence.owner().get() != owner) {
      return false;
    }
    if (owner.characterId() != state.characterId()
        || !state.stageId().equals(owner.currentStage())
        || !state.sectorId().equals(owner.combatSector())) {
      return false;
    }
    WarpGateState confirmed = presence.state();
    return confirmed.stageId().equals(state.stageId())
        && confirmed.sectorId().equals(state.sectorId())
        && confirmed.gateId().equals(state.gateId())
        && Objects.equals(confirmed.locationEffect(), state.locationEffect());
  }

  private static boolean leaving(Presence current, Session owner, WarpGateState exit) {
    WarpGateState active = current.state();
    return current.owner().get() == owner
        && active.stageId().equals(exit.stageId())
        && active.sectorId().equals(exit.sectorId())
        && active.gateId().equals(exit.gateId());
  }

  private static void persist(Database database, WarpGateState state) throws SQLException {
    try (Connection conn = database.open()) {
      ensureTableOnce(database, conn);
      try (WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
        pruneOtherSectors(conn, state);
        upsertGate(conn, state);
        enforceCharacterLimit(conn, state.characterId());
        txn.commit();
      }
    }
  }

  private static void ensureTableOnce(Database database, Connection conn) throws SQLException {
    if (INITIALIZED_DATABASES.contains(database)) {
      return;
    }
    ensureTable(conn);
    INITIALIZED_DATABASES.add(database);
  }

  private static void ensureTable(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_location_effect_state("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
              + "gate_id TEXT NOT NULL, step_in INTEGER NOT NULL, location_effect TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, stage_id, sector_id, gate_id))");
    }
  }

  private static void pruneOtherSectors(Connection conn, WarpGateState state) throws SQLException {
    String sql =
        "DELETE FROM character_location_effect_state"
            + " WHERE character_id=? AND (stage_id<>? OR sector_id<>?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, state.characterId());
      ps.setString(2, state.stageId());
      ps.setString(3, state.sectorId());
      ps.executeUpdate();
    }
  }

  private static void upsertGate(Connection conn, WarpGateState state) throws SQLException {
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

  private static void enforceCharacterLimit(Connection conn, long characterId) throws SQLException {
    String sql =
        "DELETE FROM character_location_effect_state"
            + " WHERE character_id=? AND rowid NOT IN ("
            + "SELECT rowid FROM character_location_effect_state"
            + " WHERE character_id=? ORDER BY updated_at DESC, rowid DESC LIMIT ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      ps.setInt(3, MAX_PERSISTED_GATES_PER_CHARACTER);
      ps.executeUpdate();
    }
  }
}
