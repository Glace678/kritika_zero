/* 【模块职责】将登录配置 XML 和有出处的默认值转成业务行。
 * 【上游入口与下游输出】LoginBusinessFrames 直接构造 DAO，读取 login_configuration_definition 并按 ordinal 排序。
 * 【线程模型与不变量】每次查询使用独立连接；缺必要字段或类型不符时报错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试 int2 类型和顺序，不猜未确定的默认值。
 */

package org.jfzr.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.EventConfigurationCodec;
import org.jfzr.protocol.EventConfigLiterals;

public final class LoginConfigurationDao {
  private final Database db;

  public LoginConfigurationDao(Database database) {
    this.db = Objects.requireNonNull(database);
  }

  public List<Map<String, Object>> businessRows(int messageIndex) {
    String sql = "SELECT definition_xml FROM login_configuration_definition WHERE message_index=? ORDER BY ordinal";
    try (Connection connection = db.open(); PreparedStatement definitions = connection.prepareStatement(sql)) {
      var defaults = readDefaults(connection);
      var entries = new ArrayList<Map<String, Object>>();
      definitions.setInt(1, messageIndex);
      try (ResultSet rows = definitions.executeQuery()) {
        while (rows.next()) {
          var element = QuestRulesDao.documentText(rows.getString(1)).getDocumentElement();
          entries.add(EventConfigurationCodec.configurationFromXml(
              messageIndex, element, (field, kind) -> value(defaults, field, kind)));
        }
      }
      if (entries.isEmpty()) {
        throw new IllegalStateException("Login configuration not imported for index " + messageIndex);
      }
      return List.copyOf(entries);
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read login configuration business data " + messageIndex, failure);
    }
  }

  private static Map<String, Default> readDefaults(Connection connection) throws java.sql.SQLException {
    String sql = "SELECT field_path,kind,value,evidence FROM login_configuration_default";
    var defaults = new LinkedHashMap<String, Default>();
    try (Statement query = connection.createStatement(); ResultSet rows = query.executeQuery(sql)) {
      while (rows.next()) {
        defaults.put(rows.getString(1), new Default(rows.getString(2), rows.getString(3), rows.getString(4)));
      }
    }
    return defaults;
  }

  public static Object value(Map<String, Default> defaults, String field, String kind) {
    Default row = defaults.get(field);
    if (row == null) {
      throw new IllegalStateException("Unverified missing XML field " + field + " (" + kind + ")");
    }
    if (!row.kind().equals(kind)) {
      throw new IllegalStateException("Default XML kind differs at " + field);
    }
    return switch (kind) {
      case "string" -> row.value();
      case "bool" -> EventConfigLiterals.bool(row.value());
      case "int" -> Long.parseLong(row.value());
      case "float", "double" -> Double.parseDouble(row.value());
      case "int2" -> EventConfigLiterals.integerVector(row.value(), 2);
      default -> throw new IllegalArgumentException("Unknown XML default kind");
    };
  }

  public static record Default(String kind, String value, String evidence) {}
}
