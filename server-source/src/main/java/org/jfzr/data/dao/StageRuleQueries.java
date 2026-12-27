// 【模块职责】查询关卡等级、配置、帧与阶段序列
// 【上游入口与下游输出】StageInfoDao 和出生查询按原 SQLite 表读取各项规则。
// 【线程模型与不变量】不缓存可修改状态；严格区分未配置和已配置的零。
// 【安全修改指南（供人类与轻量 AI 阅读）】用缺少配置、合法零和多阶段夹具核对回调结果。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import org.jfzr.data.Database;

final class StageRuleQueries {
  private final Database db;

  StageRuleQueries(Database db) { this.db = db; }

  String stageByRowId(long rowId) {
    try (var connection = db.open();
        var query = connection.prepareStatement("SELECT Id FROM StageInfo WHERE row_id=?")) {
      query.setLong(1, rowId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("查 StageInfo.row_id=" + rowId + " 失败", failure);
    }
  }

  int stageLevel(String stage) {
    if (stage == null || stage.isBlank()) {
      return 0;
    }
    try (var connection = db.open();
        var query = connection.prepareStatement("SELECT Level FROM StageInfo WHERE Id=?")) {
      query.setString(1, stage);
      try (var rows = query.executeQuery()) {
        return rows.next() ? authoredLevel(rows.getString(1)) : 0;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("查 StageInfo.Level 失败: " + stage, failure);
    }
  }

  private static int authoredLevel(String text) {
    if (text == null || text.isBlank()) {
      return 0;
    }
    try {
      return (int) Double.parseDouble(text.trim());
    } catch (NumberFormatException invalid) {
      // Legacy unset or nonnumeric authored levels use the original zero fallback.
      return 0;
    }
  }

  int effectiveStageLevel(String stage, long character) {
    String sql = "SELECT Level,IsStageLevelByPlayer,(SELECT level FROM game_character WHERE id=?)"
        + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setString(2, stage);
      try (var rows = query.executeQuery()) {
        return rows.next() ? effectiveLevel(rows) : 0;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read effective stage level failed", failure);
    }
  }

  private static int effectiveLevel(ResultSet row) throws SQLException {
    if (!Boolean.parseBoolean(row.getString(2))) {
      return authoredLevel(row.getString(1));
    }
    int level = row.getInt(3);
    if (row.wasNull() || level < 1) {
      throw new IllegalStateException("Stage level requires a selected character");
    }
    return level;
  }

  String setting(String key) {
    String result = optionalSetting(key);
    if (result == null) {
      throw new IllegalStateException("Missing gameplay setting: " + key);
    }

    return result;
  }

  String optionalSetting(String optionalSettingKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findGameplaySetting =
            connection.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?"); ) {
      findGameplaySetting.setString(1, optionalSettingKey);

      try (ResultSet rows = findGameplaySetting.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }

      return null;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read gameplay setting failed", sqlFailure);
    }
  }

  int frameIndex(String frameIndexKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findProtocolFrameBinding =
            connection.prepareStatement(
                "SELECT frame_index FROM protocol_frame_binding WHERE key=?"); ) {
      findProtocolFrameBinding.setString(1, frameIndexKey);

      try (ResultSet rows = findProtocolFrameBinding.executeQuery()) {
        if (rows.next()) {
          return rows.getInt(1);
        }
      }

      throw new IllegalStateException("Missing protocol frame binding: " + frameIndexKey);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read protocol frame binding failed", sqlFailure);
    }
  }

  int[] sequence(String sequenceKey) {
    ArrayList<Integer> entries = new ArrayList<>();

    int[] numbers;
    try (Connection connection = this.db.open();
        PreparedStatement findProtocolFrameSequence =
            connection.prepareStatement(
                "SELECT frame_index FROM protocol_frame_sequence WHERE name=? ORDER BY ordinal"); ) {
      findProtocolFrameSequence.setString(1, sequenceKey);

      try (ResultSet rows = findProtocolFrameSequence.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getInt(1));
        }
      }

      if (entries.isEmpty()) {
        throw new IllegalStateException("Missing frame sequence: " + sequenceKey);
      }

      numbers = entries.stream().mapToInt(Integer::intValue).toArray();
    } catch (Exception failure) {
      throw new IllegalStateException("Read frame sequence failed", failure);
    }
    return numbers;
  }
}
