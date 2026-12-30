/* 【模块职责】解析活跃任务规则中的 CreateNpcInfos 动态刷怪与物件清单。
 * 【上游入口与下游输出】QuestSceneDao.dynamicSpawns 调用；只读查询任务规则与原版 SDB Npc 表。
 * 【线程模型与不变量】无共享可变状态，仅使用调用方连接；所有实体与坐标来自原版 SDB 且向量有限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更解析后跑 StageQuestSpawnAndSummonRegression 验证去重与缺表拦截。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;

final class QuestDynamicSpawns {
  private QuestDynamicSpawns() {}

  private record NpcDefaults(String action, String scale) {}

  private record SpawnKey(String npcId, int xBits, int zBits) {}

  static List<QuestSceneDao.DynamicSpawn> read(
      Database db, long characterId, String stageId, String sectorId, int difficulty) {
    if (characterId <= 0L || isBlank(stageId) || isBlank(sectorId)) {
      return List.of();
    }
    QuestDao.Snapshot snapshot = new QuestDao(db).snapshot(characterId);
    if (snapshot.active().isEmpty()) {
      return List.of();
    }
    var spawns = new LinkedHashMap<SpawnKey, QuestSceneDao.DynamicSpawn>();
    try (Connection connection = db.open()) {
      for (QuestDao.Active active : snapshot.active()) {
        if (!QuestDao.ACCEPTED.equals(active.state())) {
          continue;
        }
        QuestRulesDao.Rule rule = QuestRulesDao.find(connection, active.questId());
        if (rule == null || !QuestStageObjectives.difficulty(connection, rule, difficulty)) {
          continue;
        }
        collectRuleSpawns(connection, rule, stageId, sectorId, difficulty, spawns);
      }
      return List.copyOf(spawns.values());
    } catch (IllegalArgumentException invalid) {
      throw invalid;
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest dynamic spawns failed", failure);
    }
  }

  private static void collectRuleSpawns(
      Connection connection,
      QuestRulesDao.Rule rule,
      String stageId,
      String sectorId,
      int difficulty,
      Map<SpawnKey, QuestSceneDao.DynamicSpawn> out)
      throws Exception {
    for (QuestRulesDao.Value entry : rule.root().child("CreateNpcInfos").children()) {
      QuestRulesDao.Value sectorInfo = entry.child("SectorInfo");
      if (!stageId.equals(sectorInfo.value("StageId"))
          || !sectorId.equals(sectorInfo.value("SectorId"))
          || !allowsDifficulty(connection, sectorInfo.value("Difficulty"), difficulty)) {
        continue;
      }
      appendGroup(connection, entry.child("CreateNpcs"), false, out);
      appendGroup(connection, entry.child("CreateMiscs"), true, out);
    }
  }

  private static void appendGroup(
      Connection connection,
      QuestRulesDao.Value group,
      boolean misc,
      Map<SpawnKey, QuestSceneDao.DynamicSpawn> out)
      throws SQLException {
    for (QuestRulesDao.Value item : group.children()) {
      QuestSceneDao.DynamicSpawn spawn = parseItem(connection, item, misc);
      if (spawn == null) {
        continue;
      }
      SpawnKey key = new SpawnKey(
          spawn.npcId(), Float.floatToIntBits(spawn.x()), Float.floatToIntBits(spawn.z()));
      out.putIfAbsent(key, spawn);
    }
  }

  private static QuestSceneDao.DynamicSpawn parseItem(
      Connection connection, QuestRulesDao.Value item, boolean misc) throws SQLException {
    String npcId = item.value("NpcId");
    if (isBlank(npcId)) {
      return null;
    }
    NpcDefaults defaults = readNpcDefaults(connection, npcId);
    if (defaults == null) {
      return null;
    }
    float[] pos = position(item.value("Position"));
    float[] dir = direction(item.value("Direction"));
    String scaleRaw = !isBlank(item.value("Scale")) ? item.value("Scale") : defaults.scale();
    float[] scale = scale(scaleRaw);
    String fallbackTeam = misc ? "MISC" : "NPC";
    String team = isBlank(item.value("TeamId")) ? fallbackTeam : item.value("TeamId");
    String action = !isBlank(item.value("DefaultActionId"))
        ? item.value("DefaultActionId")
        : defaults.action();
    String location = item.value("LocationId");
    return new QuestSceneDao.DynamicSpawn(
        npcId, team, action, location,
        pos[0], pos[1], dir[0], dir[1], dir[2], scale[0], scale[1], scale[2], misc);
  }

  private static NpcDefaults readNpcDefaults(Connection connection, String npcId)
      throws SQLException {
    String sql = "SELECT DefaultActionId, Scale FROM Npc WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, npcId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String action = rows.getString(1);
        String scale = rows.getString(2);
        return new NpcDefaults(action == null ? "" : action, scale == null ? "" : scale);
      }
    }
  }

  private static boolean allowsDifficulty(Connection connection, String key, int difficulty)
      throws SQLException {
    if (isBlank(key) || "NONE".equals(key)) {
      return true;
    }
    try (PreparedStatement query =
        connection.prepareStatement("SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
      query.setString(1, key);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() && difficulty >= rows.getInt(1);
      }
    }
  }

  private static float[] position(String raw) {
    double[] values = finiteVec(raw, "Position");
    if (values.length == 2) {
      return new float[] {(float) values[0], (float) values[1]};
    }
    if (values.length == 3) {
      return new float[] {(float) values[0], (float) values[2]};
    }
    throw new IllegalArgumentException("Invalid quest dynamic spawn Position: " + raw);
  }

  private static float[] direction(String raw) {
    if (isBlank(raw)) {
      return new float[] {0.0F, 0.0F, 1.0F};
    }
    double[] values = finiteVec(raw, "Direction");
    if (values.length == 3) {
      return new float[] {(float) values[0], (float) values[1], (float) values[2]};
    }
    if (values.length == 2) {
      return new float[] {(float) values[0], 0.0F, (float) values[1]};
    }
    throw new IllegalArgumentException("Invalid quest dynamic spawn Direction: " + raw);
  }

  private static float[] scale(String raw) {
    if (isBlank(raw)) {
      return new float[] {1.0F, 1.0F, 1.0F};
    }
    double[] values = finiteVec(raw, "Scale");
    if (values.length == 3) {
      return new float[] {(float) values[0], (float) values[1], (float) values[2]};
    }
    if (values.length == 1) {
      float uniform = (float) values[0];
      return new float[] {uniform, uniform, uniform};
    }
    throw new IllegalArgumentException("Invalid quest dynamic spawn Scale: " + raw);
  }

  private static double[] finiteVec(String raw, String field) {
    double[] values = SdbSectorReader.parseVec(raw);
    if (values == null || values.length == 0) {
      throw new IllegalArgumentException("Missing quest dynamic spawn " + field);
    }
    for (double value : values) {
      if (!Double.isFinite(value)) {
        throw new IllegalArgumentException("Nonfinite quest dynamic spawn " + field);
      }
    }
    return values;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
