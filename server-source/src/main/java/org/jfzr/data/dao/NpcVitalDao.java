/*
 * 【模块职责】根据怪物、地图等级和规则得出可选最大生命。
 * 【上游入口与下游输出】NpcVitalSync 调 maximum，从 Npc、npc_vital 系列和 StageInfo 取值。
 * 【线程模型与不变量】一次调用的公式标量来自同一连接；不修改战斗实体当前 HP。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺倍率及不可表示的生命值验证，不能把查询当伤害验证。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.OptionalLong;
import org.jfzr.data.Database;

public final class NpcVitalDao {
  private final Database db;

  public NpcVitalDao(Database inputDb) {
    this.db = inputDb;
  }

  public OptionalLong maximum(String maximumKey, String inputMaximumKey) {
    String text =
        "SELECT n.RaceId,n.ClassType,n.Rank,n.Ignorable,n.DeltaLevel,n.Level,d.hit_counter,d.absolute_hp,d.hp_rate,d.little_hp FROM Npc n LEFT JOIN npc_vital_default d ON d.npc_id=n.Id WHERE n.Id=? ORDER BY CASE WHEN COALESCE(n._parent_type,'')='' THEN 0 ELSE 1 END,n.row_id LIMIT 1";

    try (Connection connection = this.db.open();
        PreparedStatement statement = connection.prepareStatement(text); ) {
      OptionalLong optionalLong;

      statement.setString(1, maximumKey);

      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return OptionalLong.empty();
        }

        if ("Destructibleobject".equals(rows.getString(1))) {
          if (rows.getObject(7) instanceof Number number && number.doubleValue() > 0.0) {
            return OptionalLong.of((long) number.doubleValue());
          }

          return OptionalLong.empty();
        }

        if (!"true".equalsIgnoreCase(rows.getString(4)) && !"1".equals(rows.getString(4))) {
          return OptionalLong.empty();
        }

        if (rows.getObject(8) instanceof Number currentNumber
            && currentNumber.doubleValue() > 0.0) {
          return OptionalLong.of((long) currentNumber.doubleValue());
        }

        int localNumber = rows.getInt(6);
        if (localNumber <= 0) {
          OptionalLong stageLevel = configuredStageLevel(connection, inputMaximumKey, rows);
          if (stageLevel.isEmpty()) {
            return OptionalLong.empty();
          }
          localNumber = (int) stageLevel.getAsLong();
        }

        localNumber = Math.max(1, localNumber);
        double currentScalar = readLevelVitalScalar(connection, localNumber, rows);

        optionalLong = OptionalLong.of(configuredLife(currentScalar));
      }

      return optionalLong;
    } catch (Exception failure) {
      throw new IllegalStateException("Calculate NPC life failed: " + maximumKey, failure);
    }
  }

  private double readLevelVitalScalar(Connection connection, int localNumber, ResultSet rows)
      throws Exception {
    double currentScalar =
        scalar(
            connection,
            "SELECT value FROM npc_vital_level WHERE level=? AND kind='Basis'",
            localNumber);
    currentScalar *=
        scalar(
            connection, "SELECT rate FROM npc_vital_class WHERE class_type=?", rows.getString(2));
    String currentText = rows.getString(3);
    String localText = currentText == null ? "" : currentText;

    String text2 =
        switch (localText) {
          case "ELITE" -> "EliteRate";
          case "NAMED" -> "NamedRate";
          case "CHAMPION" -> "ChampionRate";
          case "BOSS" -> "BossRate";
          default -> null;
        };
    if (text2 != null) {
      try (PreparedStatement findNpcVitalLevel =
          connection.prepareStatement(
              "SELECT value FROM npc_vital_level WHERE level=? AND kind=?")) {
        findNpcVitalLevel.setInt(1, localNumber);
        findNpcVitalLevel.setString(2, text2);

        try (ResultSet localRows = findNpcVitalLevel.executeQuery()) {
          if (!localRows.next()) {
            throw new IllegalStateException("Missing NPC rank HP curve");
          }

          currentScalar *= localRows.getDouble(1);
        }
      }
    }

    currentScalar *=
        scalar(connection, "SELECT hp_rate FROM npc_vital_race WHERE race_id=?", rows.getString(1));
    currentScalar *= rows.getDouble(9);
    if (rows.getInt(10) != 0) {
      currentScalar *=
          scalar(connection, "SELECT value FROM npc_vital_policy WHERE key=?", "little_hp_rate");
    }
    return currentScalar;
  }

  static long configuredLife(double life) {
    if (!Double.isFinite(life) || life <= 0 || life >= 0x1p63) {
      throw new IllegalStateException("Configured NPC life must be positive and representable");
    }
    return Math.max(1L, (long) life);
  }

  private static double scalar(Connection connection, String scalarKey, Object inputValue)
      throws Exception {
    double amount;
    try (PreparedStatement statement = connection.prepareStatement(scalarKey)) {
      statement.setObject(1, inputValue);

      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing NPC life scalar: " + inputValue);
        }

        amount = rows.getDouble(1);
      }
    }

    return amount;
  }

  private static OptionalLong configuredStageLevel(
      Connection connection, String inputMaximumKey, ResultSet rows) throws java.sql.SQLException {
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT Level FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findStageInfo.setString(1, inputMaximumKey);

      try (ResultSet currentRows = findStageInfo.executeQuery()) {
        if (!currentRows.next()) {
          return OptionalLong.empty();
        }

        return OptionalLong.of(currentRows.getInt(1) + rows.getInt(5));
      }
    }
  }
}
