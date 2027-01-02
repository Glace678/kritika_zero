// 【模块职责】读取原怪物配置、匹配可变身对象并持久化形态。
// 【上游入口与下游输出】由 StageLobbyStateStore 与现役玩法调用，保留原有协议字段。
// 【线程模型与不变量】基础怪物归属不变；两条记录提交后才公布战斗中的新形态。
// 【安全修改指南】用原舞台玩法回归与真实 SQLite 的回滚、重开结果验证。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.WaveCharacterState;
import org.jfzr.feature.StageLobbyStateStore.TransformState;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import static org.jfzr.feature.StageLobbyScenes.collectAliveCombatSerials;
import static org.jfzr.feature.StageLobbyScenes.isCombatReadable;
import static org.jfzr.feature.StageLobbyScenes.isInCombatDungeon;
import static org.jfzr.feature.StageLobbyScenes.isValidStageId;
import static org.jfzr.feature.StageLobbyScenes.resolveStageRunKey;
import static org.jfzr.feature.StageLobbyStateStore.now;
import static org.jfzr.feature.StageLobbyTables.ensureSchema;
import static org.jfzr.feature.StageLobbyTables.tableColumns;
import static org.jfzr.feature.StageLobbyTables.tableExists;

final class StageMonsterTransforms {
  private StageMonsterTransforms() {}

  private static final String[] STATIC_NPC_TABLES = {"Npc", "NamedNpc", "NpcInfo"};
  private static final String[] TRANSFORM_WHITELIST_TABLES = {
    "NpcTransformInfo", "MonsterTransformWhitelist", "NpcTransformMap"
  };
  private record NpcTransformProfile(
      String npcId, String sourceTable, String baseNpcId, String rank, int level, double maxHp) {}

  private record StaticNpcLookup(boolean catalogPresent, NpcTransformProfile profile) {}
  static void handleTransformMonster(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    String npcId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int moveOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    boolean movePos = moveOffset > 0 && moveOffset < body.length && (body[moveOffset] & 0xFF) != 0;
    if (dao == null
        || dao.database() == null
        || characterId <= 0
        || !isInCombatDungeon(clientSession)
        || !isValidStageId(npcId)) {
      rejectTransformMonster(overrides);
      return;
    }
    StaticNpcLookup staticLookup = lookupStaticNpcProfile(dao, npcId);
    boolean liveSession = clientSession.channel() != null;
    if (staticLookup.catalogPresent() && staticLookup.profile() == null) {
      rejectTransformMonster(overrides);
      return;
    }
    if (!staticLookup.catalogPresent() && liveSession) {
      rejectTransformMonster(overrides);
      return;
    }
    int targetSerial =
        resolveTransformTargetSerial(dao, clientSession, npcId, staticLookup, liveSession);
    if (targetSerial < 0) {
      rejectTransformMonster(overrides);
      return;
    }
    applyTransformMonster(dao, characterId, clientSession, targetSerial, npcId, staticLookup.profile(), movePos);
    overrides.put("IsValiationPass", true);
    overrides.put("IsMovePosition", movePos);
    overrides.put("NpcId", npcId);
  }

  static String resolveCombatTransformNpcId(
      P12WaveStateDao dao, int characterId, Session clientSession, int serial) {
    if (serial > 0 && isCombatReadable(clientSession)) {
      String liveForm = clientSession.stageRoom().combat().transformedForm(serial);
      if (liveForm != null && !liveForm.isBlank()) {
        return liveForm;
      }
    }
    TransformState state = loadActiveTransform(dao, characterId, clientSession);
    if (state != null && state.targetSerial() == serial && state.npcId() != null && !state.npcId().isBlank()) {
      return state.npcId();
    }
    return clientSession == null ? null : clientSession.questNpcId(serial);
  }

  static TransformState loadActiveTransform(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (dao == null || dao.database() == null || characterId <= 0 || !isInCombatDungeon(clientSession)) {
      return null;
    }
    String runKey = resolveStageRunKey(clientSession);
    try (Connection conn = dao.database().open()) {
      if (!tableExists(conn, "g12_stage_transform_state")) {
        return null;
      }
      String sql =
          "SELECT character_id, run_key, stage_id, target_serial, npc_id, source_table, "
              + "base_npc_id, npc_rank, npc_level, move_position, updated_at "
              + "FROM g12_stage_transform_state WHERE character_id = ? AND run_key = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, runKey);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          return new TransformState(
              rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getString(5),
              rs.getString(6), rs.getString(7), rs.getString(8), rs.getInt(9), rs.getInt(10) != 0,
              rs.getLong(11));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load active transform state", failure);
    }
  }
  private static StaticNpcLookup lookupStaticNpcProfile(P12WaveStateDao dao, String npcId) {
    try (Connection conn = dao.database().open()) {
      boolean anyTable = false;
      for (String table : STATIC_NPC_TABLES) {
        if (!tableExists(conn, table)) {
          continue;
        }
        anyTable = true;
        NpcTransformProfile found = queryStaticNpcRow(conn, table, npcId);
        if (found != null) {
          return new StaticNpcLookup(true, found);
        }
      }
      return new StaticNpcLookup(anyTable, null);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify static NPC catalog for " + npcId, failure);
    }
  }

  private static NpcTransformProfile queryStaticNpcRow(Connection conn, String table, String npcId)
      throws SQLException {
    Set<String> cols = tableColumns(conn, table);
    String idCol = "";
    if (cols.contains("id")) {
      idCol = "Id";
    } else if (cols.contains("npc_id")) {
      idCol = "npc_id";
    }
    if (idCol.isEmpty()) {
      return null;
    }
    String baseExpr = cols.contains("basenpcid") ? "COALESCE(BaseNpcId, '')" : "''";
    String rankExpr = cols.contains("rank") ? "COALESCE(Rank, '')" : "''";
    String levelExpr = cols.contains("level") ? "COALESCE(Level, 0)" : "0";
    String hpExpr = "0";
    if (cols.contains("maxhp")) {
      hpExpr = "COALESCE(MaxHp, 0)";
    } else if (cols.contains("max_hp")) {
      hpExpr = "COALESCE(max_hp, 0)";
    } else if (cols.contains("hp")) {
      hpExpr = "COALESCE(Hp, 0)";
    }
    String sql =
        "SELECT " + idCol + ", " + baseExpr + ", " + rankExpr + ", " + levelExpr + ", " + hpExpr
            + " FROM " + table + " WHERE " + idCol + " = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, npcId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new NpcTransformProfile(
            rs.getString(1), table, rs.getString(2), rs.getString(3), rs.getInt(4), rs.getDouble(5));
      }
    }
  }

  private static int resolveTransformTargetSerial(
      P12WaveStateDao dao,
      Session clientSession,
      String npcId,
      StaticNpcLookup staticLookup,
      boolean liveSession) {
    List<Integer> alive = collectAliveCombatSerials(clientSession);
    if (!alive.isEmpty()) {
      try (Connection conn = dao.database().open()) {
        for (int serial : alive) {
          String sourceNpcId = clientSession.questNpcId(serial);
          if (isAllowedTransformMapping(conn, sourceNpcId, npcId, staticLookup.profile())) {
            return serial;
          }
        }
        return -1;
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to verify monster transform mapping", failure);
      }
    }
    boolean roomHasTrackedMonsters = hasTrackedCombatMonsters(clientSession);
    if (liveSession || staticLookup.catalogPresent() || roomHasTrackedMonsters) {
      return -1;
    }
    return 0;
  }

  private static boolean isAllowedTransformMapping(
      Connection conn, String sourceNpcId, String targetNpcId, NpcTransformProfile targetProfile)
      throws SQLException {
    if (sourceNpcId == null || sourceNpcId.isBlank() || targetNpcId == null || targetNpcId.isBlank()) {
      return false;
    }
    if (sourceNpcId.equals(targetNpcId)) {
      return true;
    }
    String targetBase = targetProfile == null ? "" : targetProfile.baseNpcId();
    if (!targetBase.isBlank() && sourceNpcId.equals(targetBase)) {
      return true;
    }
    NpcTransformProfile sourceProfile = lookupStaticNpcProfileOnConn(conn, sourceNpcId);
    if (sourceProfile != null && !sourceProfile.baseNpcId().isBlank()) {
      if (targetNpcId.equals(sourceProfile.baseNpcId())
          || (!targetBase.isBlank() && sourceProfile.baseNpcId().equals(targetBase))) {
        return true;
      }
    }
    return hasExplicitTransformWhitelist(conn, sourceNpcId, targetNpcId);
  }

  private static NpcTransformProfile lookupStaticNpcProfileOnConn(Connection conn, String npcId)
      throws SQLException {
    for (String table : STATIC_NPC_TABLES) {
      if (!tableExists(conn, table)) {
        continue;
      }
      NpcTransformProfile found = queryStaticNpcRow(conn, table, npcId);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static boolean hasExplicitTransformWhitelist(
      Connection conn, String sourceNpcId, String targetNpcId) throws SQLException {
    for (String table : TRANSFORM_WHITELIST_TABLES) {
      if (!tableExists(conn, table)) {
        continue;
      }
      Set<String> cols = tableColumns(conn, table);
      String srcCol = firstMatchingColumn(cols, "source_npc_id", "sourcenpcid", "from_npc_id", "fromnpcid");
      String dstCol = firstMatchingColumn(cols, "target_npc_id", "targetnpcid", "to_npc_id", "tonpcid");
      if (srcCol.isEmpty() || dstCol.isEmpty()) {
        continue;
      }
      String sql =
          "SELECT 1 FROM " + table + " WHERE " + srcCol + " = ? AND " + dstCol + " = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, sourceNpcId);
        ps.setString(2, targetNpcId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static String firstMatchingColumn(Set<String> cols, String... candidates) {
    for (String candidate : candidates) {
      if (cols.contains(candidate)) {
        return candidate;
      }
    }
    return "";
  }

  private static void applyTransformMonster(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      int targetSerial,
      String npcId,
      NpcTransformProfile profile,
      boolean movePos) {
    double profileMaxHp = profile == null ? 0.0 : profile.maxHp();
    int npcLevel = profile == null ? 0 : profile.level();
    String stageId = clientSession.currentStage().trim();
    String runKey = resolveStageRunKey(clientSession);
    String sourceTable = profile == null ? "" : profile.sourceTable();
    String baseNpcId = profile == null ? "" : profile.baseNpcId();
    String npcRank = profile == null ? "" : profile.rank();
    long now = System.currentTimeMillis();
    dao.runAtomic(
        true,
        conn -> {
          ensureSchema(conn);
          String sql =
              "INSERT INTO g12_stage_transform_state "
                  + "(character_id, run_key, stage_id, target_serial, npc_id, source_table, "
                  + "base_npc_id, npc_rank, npc_level, move_position, updated_at) "
                  + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                  + "ON CONFLICT(character_id, run_key) DO UPDATE SET stage_id = excluded.stage_id, "
                  + "target_serial = excluded.target_serial, npc_id = excluded.npc_id, "
                  + "source_table = excluded.source_table, base_npc_id = excluded.base_npc_id, "
                  + "npc_rank = excluded.npc_rank, npc_level = excluded.npc_level, "
                  + "move_position = excluded.move_position, updated_at = excluded.updated_at";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setString(2, runKey);
            ps.setString(3, stageId);
            ps.setInt(4, targetSerial);
            ps.setString(5, npcId);
            ps.setString(6, sourceTable);
            ps.setString(7, baseNpcId);
            ps.setString(8, npcRank);
            ps.setInt(9, npcLevel);
            ps.setInt(10, movePos ? 1 : 0);
            ps.setLong(11, now);
            ps.executeUpdate();
          }
          WaveCharacterState.writeProgressionValue(conn, characterId, "active_transform_monster",
              npcId, movePos ? 1 : 0, now);
          return null;
        });
    // Publish the live form only after both persisted views commit together.
    if (targetSerial > 0 && isCombatReadable(clientSession)) {
      clientSession.stageRoom().combat().applyMonsterTransform(targetSerial, npcId, profileMaxHp, npcLevel);
    }
  }
  private static boolean hasTrackedCombatMonsters(Session session) {
    if (!isCombatReadable(session)) {
      return false;
    }
    StageCombatState combat = session.stageRoom().combat();
    return !combat.monsterSerials().isEmpty();
  }
  private static void rejectTransformMonster(Map<String, Object> overrides) {
    overrides.put("IsValiationPass", false);
    overrides.put("IsMovePosition", false);
    overrides.put("NpcId", "");
  }
}
