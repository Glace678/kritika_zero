// 【职责】统一数据库与明文记录的 NPC 判定；缺可选具名表时仍能读取基础记录。
// 【上下游】NpcClassifier 按注册身份查记录，只在表或行实际缺失时回退至归属该条目的 XML。
// 【边界】未知或友方不能变成可刷的敌人；真正的数据库故障继续上报。
// 【复核】Phase19NpcSourceProof、StageWaveOwnerLaneRegression。
package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.protocol.NpcClassifier.Kind;

final class NpcKindSource {
  private static final String BASE = """
      SELECT RaceId,Ignorable,AiScript,HpGaugeLine FROM Npc WHERE Id=? ORDER BY row_id LIMIT 1
      """;
  private static final String NAMED = """
      SELECT n.RaceId,COALESCE(a.Ignorable,n.Ignorable),n.AiScript,n.HpGaugeLine
      FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=? ORDER BY n.row_id LIMIT 1
      """;

  private NpcKindSource() {}

  static Kind fromDatabase(Connection connection, String id) throws SQLException {
    if (!tableExists(connection, "Npc")) {
      return null;
    }
    Kind base = query(connection, BASE, id);
    if (base != null || !tableExists(connection, "NamedNpc")) {
      return base;
    }
    return query(connection, NAMED, id);
  }

  private static boolean tableExists(Connection connection, String name) throws SQLException {
    try (var find = connection.prepareStatement(
        "SELECT 1 FROM sqlite_schema WHERE type IN ('table','view') AND name=? COLLATE NOCASE")) {
      find.setString(1, name);
      try (var rows = find.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static Kind query(Connection connection, String sql, String id) throws SQLException {
    try (var find = connection.prepareStatement(sql)) {
      find.setString(1, id);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String gauge = rows.getString(4);
        return classify(rows.getString(1), rows.getString(2), rows.getString(3),
            gauge != null && !gauge.isBlank());
      }
    }
  }

  static Kind fromXml(String root, String id) {
    var fields = NpcXmlCatalog.fields(root, id);
    if (fields == null) {
      return Kind.UNKNOWN;
    }
    return classify(value(fields, "RaceId"), value(fields, "Ignorable"),
        value(fields, "AiScript"), fields.containsKey("HpGaugeLine"));
  }

  private static String value(Map<String, NpcXmlCatalog.Field> fields, String key) {
    var field = fields.get(key);
    return field == null ? "" : field.value();
  }

  private static Kind classify(String race, String flag, String script, boolean gauge) {
    boolean ignorable = "true".equalsIgnoreCase(flag) || "1".equals(flag);
    if ("Destructibleobject".equals(race)) {
      return ignorable ? Kind.NEUTRAL : Kind.SCENE_OBJECT;
    }
    if (ignorable) {
      return Kind.FRIENDLY;
    }
    boolean prop = "AI_Dummy".equals(script) || "AI_Object".equals(script);
    return prop && !gauge ? Kind.NEUTRAL : Kind.HOSTILE;
  }
}
