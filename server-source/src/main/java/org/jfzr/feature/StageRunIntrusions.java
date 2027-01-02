// 【模块职责】按当前副本记录奇袭抽取并发放一次性掉落。
// 【上游入口与下游输出】由 StageLobbyStateStore 与现役玩法调用，保留原有协议字段。
// 【线程模型与不变量】每个角色和场次只抽一次；消费必须匹配已记录的怪物。
// 【安全修改指南】用原舞台玩法回归与真实 SQLite 的回滚、重开结果验证。

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.function.DoubleSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.StageLobbyStateStore.IntrusionRunRecord;
import org.jfzr.session.Session;
import static org.jfzr.feature.StageLobbyScenes.isInCombatDungeon;
import static org.jfzr.feature.StageLobbyScenes.resolveStageRunKey;
import static org.jfzr.feature.StageLobbyStateStore.INTRUSION_MISSED_DROP_ID;
import static org.jfzr.feature.StageLobbyStateStore.now;
import static org.jfzr.feature.StageLobbyTables.ensureSchema;
import static org.jfzr.feature.StageLobbyTables.tableExists;

final class StageRunIntrusions {
  private StageRunIntrusions() {}

  private static volatile DoubleSupplier intrusionRollOverride;
  static void setIntrusionRollSupplierForTest(DoubleSupplier supplier) {
    intrusionRollOverride = supplier;
  }

  static double nextIntrusionRoll(SecureRandom fallback) {
    DoubleSupplier override = intrusionRollOverride;
    return override != null ? override.getAsDouble() : fallback.nextDouble();
  }
  static IntrusionRunRecord loadRunIntrusionRecord(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (dao == null || dao.database() == null || characterId <= 0 || !isInCombatDungeon(clientSession)) {
      return null;
    }
    String runKey = resolveStageRunKey(clientSession);
    try (Connection conn = dao.database().open()) {
      if (!tableExists(conn, "g12_stage_intrusion_run")) {
        return null;
      }
      String sql =
          "SELECT character_id, run_key, stage_id, npc_id, drop_id, triggered_at "
              + "FROM g12_stage_intrusion_run WHERE character_id = ? AND run_key = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, runKey);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          return new IntrusionRunRecord(
              rs.getInt(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
              rs.getLong(6));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load run intrusion record", failure);
    }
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
    long now = System.currentTimeMillis();
    String safeDropId = dropId == null ? "" : dropId;
    return Boolean.TRUE.equals(
        dao.runAtomic(
            true,
            conn -> {
              ensureSchema(conn);
              if (hasRunIntrusionRow(conn, characterId, runKey)) {
                return false;
              }
              boolean hit = probability >= 1.0 || rollSupplier.getAsDouble() < probability;
              String persistedNpc = hit ? npcId : "";
              String persistedDrop = hit ? safeDropId : INTRUSION_MISSED_DROP_ID;
              String sql =
                  "INSERT OR IGNORE INTO g12_stage_intrusion_run "
                      + "(character_id, run_key, stage_id, npc_id, drop_id, triggered_at) "
                      + "VALUES (?, ?, ?, ?, ?, ?)";
              try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, characterId);
                ps.setString(2, runKey);
                ps.setString(3, stageId);
                ps.setString(4, persistedNpc);
                ps.setString(5, persistedDrop);
                ps.setLong(6, now);
                return ps.executeUpdate() == 1 && hit;
              }
            }));
  }

  private static boolean hasRunIntrusionRow(Connection conn, int characterId, String runKey)
      throws SQLException {
    String sql =
        "SELECT 1 FROM g12_stage_intrusion_run WHERE character_id = ? AND run_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, runKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static String consumeRunIntrusionDrop(
      P12WaveStateDao dao, int characterId, Session clientSession, String defeatedNpcId) {
    if (defeatedNpcId == null || defeatedNpcId.isBlank()) {
      return "";
    }
    IntrusionRunRecord record = loadRunIntrusionRecord(dao, characterId, clientSession);
    if (record == null
        || !record.triggered()
        || !defeatedNpcId.equals(record.npcId())
        || record.dropId() == null
        || record.dropId().isBlank()) {
      return "";
    }
    String expectedDrop = record.dropId();
    Boolean consumed =
        dao.runAtomic(
            true,
            conn -> {
              String sql =
                  "UPDATE g12_stage_intrusion_run SET drop_id = '' "
                      + "WHERE character_id = ? AND run_key = ? AND npc_id = ? AND drop_id = ?";
              try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, characterId);
                ps.setString(2, record.runKey());
                ps.setString(3, defeatedNpcId);
                ps.setString(4, expectedDrop);
                return ps.executeUpdate() == 1;
              }
            });
    return Boolean.TRUE.equals(consumed) ? expectedDrop : "";
  }

  private static boolean recordRunIntrusion(
      P12WaveStateDao dao, int characterId, String runKey, String stageId, String npcId, String dropId) {
    return claimAndRollRunIntrusion(dao, characterId, runKey, stageId, npcId, dropId, 1.0, () -> 0.0);
  }
}
