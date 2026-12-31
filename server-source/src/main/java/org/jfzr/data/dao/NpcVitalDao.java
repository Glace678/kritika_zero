/* 【模块职责】根据怪物、地图等级和规则得出可选最大生命。
 * 【上游入口与下游输出】NpcVitalSync 调 maximum，从 Npc、npc_vital 系列和 StageInfo 取值。
 * 【线程模型与不变量】一次调用的公式标量来自同一连接；不修改战斗实体当前 HP。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺倍率及不可表示的生命值验证，不能把查询当伤害验证。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.OptionalLong;
import org.jfzr.data.Database;

public final class NpcVitalDao {
  private final Database db;
  static final String MAXIMUM_SQL = """
        SELECT n.RaceId,n.ClassType,n.Rank,n.Ignorable,n.DeltaLevel,n.Level,
               d.hit_counter,d.absolute_hp,d.hp_rate,d.little_hp
          FROM Npc n LEFT JOIN npc_vital_default d ON d.npc_id=n.Id WHERE n.Id=?
         ORDER BY CASE WHEN COALESCE(n._parent_type,'')='' THEN 0 ELSE 1 END,n.row_id LIMIT 1
        """;

  public NpcVitalDao(Database inputDb) {
    this.db = inputDb;
  }

  public OptionalLong maximum(String npc, String stage) {
    try (Connection connection = db.open();
        PreparedStatement query = connection.prepareStatement(MAXIMUM_SQL)) {
      query.setString(1, npc);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return OptionalLong.empty();
        }
        return maximum(connection, stage, rows);
      }
    } catch (SQLException | RuntimeException failure) {
      throw new IllegalStateException("Calculate NPC life failed: " + npc, failure);
    }
  }

  private OptionalLong maximum(Connection connection, String stage, ResultSet npc) throws SQLException {
    if ("Destructibleobject".equals(npc.getString(1))) {
      return explicitLife(npc.getObject(7));
    }
    String ignorable = npc.getString(4);
    if (!"true".equalsIgnoreCase(ignorable) && !"1".equals(ignorable)) {
      return OptionalLong.empty();
    }
    var absolute = explicitLife(npc.getObject(8));
    if (absolute.isPresent()) {
      return absolute;
    }
    int level = npc.getInt(6);
    if (level <= 0) {
      var stageLevel = configuredStageLevel(connection, stage, npc);
      if (stageLevel.isEmpty()) {
        return OptionalLong.empty();
      }
      level = (int) stageLevel.getAsLong();
    }
    double life = readLevelVitalScalar(connection, Math.max(1, level), npc);
    return OptionalLong.of(configuredLife(life));
  }

  private static OptionalLong explicitLife(Object value) {
    if (value instanceof Integer || value instanceof Long) {
      long life = ((Number) value).longValue();
      return life > 0 ? OptionalLong.of(life) : OptionalLong.empty();
    }
    if (value instanceof Number number && number.doubleValue() > 0) {
      return OptionalLong.of(configuredLife(number.doubleValue()));
    }
    return OptionalLong.empty();
  }

  private double readLevelVitalScalar(Connection connection, int level, ResultSet npc) throws SQLException {
    double life = scalar(connection, "SELECT value FROM npc_vital_level WHERE level=? AND kind='Basis'", level);
    life *= scalar(connection, "SELECT rate FROM npc_vital_class WHERE class_type=?", npc.getString(2));
    String rank = npc.getString(3);
    String kind = switch (rank == null ? "" : rank) {
      case "ELITE" -> "EliteRate";
      case "NAMED" -> "NamedRate";
      case "CHAMPION" -> "ChampionRate";
      case "BOSS" -> "BossRate";
      default -> null;
    };
    if (kind != null) {
      life *= rankScalar(connection, level, kind);
    }
    life *= scalar(connection, "SELECT hp_rate FROM npc_vital_race WHERE race_id=?", npc.getString(1));
    life *= npc.getDouble(9);
    if (npc.getInt(10) != 0) {
      life *= scalar(connection, "SELECT value FROM npc_vital_policy WHERE key=?", "little_hp_rate");
    }
    return life;
  }

  private static double rankScalar(Connection connection, int level, String kind) throws SQLException {
    try (var query = connection.prepareStatement("SELECT value FROM npc_vital_level WHERE level=? AND kind=?")) {
      query.setInt(1, level);
      query.setString(2, kind);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing NPC rank HP curve");
        }
        return rows.getDouble(1);
      }
    }
  }

  static long configuredLife(double life) {
    if (!Double.isFinite(life) || life <= 0 || life >= 0x1p63) {
      throw new IllegalStateException("Configured NPC life must be positive and representable");
    }
    return Math.max(1L, (long) life);
  }

  private static double scalar(Connection connection, String scalarKey, Object inputValue)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(scalarKey)) {
      statement.setObject(1, inputValue);

      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing NPC life scalar: " + inputValue);
        }

        return rows.getDouble(1);
      }
    }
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
