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

  String stageByRowId(long inputDb) {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement("SELECT Id FROM StageInfo WHERE row_id=?"); ) {
        findStageInfo.setLong(1, inputDb);

        try (ResultSet rows = findStageInfo.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 StageInfo.row_id=" + inputDb + " \u5931\u8d25", failure);
    }
  }

  int stageLevel(String stageLevelKey) {
    if (stageLevelKey == null || stageLevelKey.isBlank()) {
      return 0;
    }

    try (Connection connection = this.db.open();
        PreparedStatement findStageInfo =
            connection.prepareStatement("SELECT Level FROM StageInfo WHERE Id=?"); ) {
      int number;

      findStageInfo.setString(1, stageLevelKey);

      try (ResultSet rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }

        String text = rows.getString(1);
        if (text == null) {
          return 0;
        }

        text = text.trim();
        if (text.isEmpty()) {
          return 0;
        }

        try {
          number = (int) Double.parseDouble(text);
        } catch (NumberFormatException numberFormatException) {
          return 0;
        }
      }

      return number;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 StageInfo.Level \u5931\u8d25: " + stageLevelKey, failure);
    }
  }

  int effectiveStageLevel(String stage, long character) {
    String sql =
        "SELECT Level,IsStageLevelByPlayer,(SELECT level FROM game_character WHERE id=?)"
            + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = db.open();
        var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, character);
      statement.setString(2, stage);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }

        if (Boolean.parseBoolean(rows.getString(2))) {
          int actual = rows.getInt(3);
          if (rows.wasNull() || actual < 1) {
            throw new IllegalStateException("Stage level requires a selected character");
          }

          return actual;
        }
        String fixed = rows.getString(1);
        if (fixed == null || fixed.isBlank()) {
          return 0;
        }

        try {
          return (int) Double.parseDouble(fixed.trim());
        } catch (NumberFormatException invalid) {
          return 0;
        }
      }
    } catch (SQLException error) {
      throw new IllegalStateException("Read effective stage level failed", error);
    }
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

    try {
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
      }

      return numbers;
    } catch (Exception failure) {
      throw new IllegalStateException("Read frame sequence failed", failure);
    }
  }
}
