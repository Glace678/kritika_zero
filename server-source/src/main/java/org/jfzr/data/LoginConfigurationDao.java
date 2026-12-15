/*
 * 【模块职责】将登录配置 XML 和有出处的默认值转成业务行。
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

public final class LoginConfigurationDao {
  private final Database db;

  public LoginConfigurationDao(Database database) {
    this.db = Objects.requireNonNull(database);
  }

  public List<Map<String, Object>> businessRows(int businessRowsIndex) {
    try {
      List entries;
      try (Connection connection = this.db.open();
          PreparedStatement findLoginConfigurationDefinition =
              connection.prepareStatement(
                  "SELECT definition_xml FROM login_configuration_definition WHERE message_index=? ORDER BY ordinal"); ) {
        LinkedHashMap orderedLookup = new LinkedHashMap();

        try (Statement statement = connection.createStatement();
            ResultSet rows =
                statement.executeQuery(
                    "SELECT field_path,kind,value,evidence FROM login_configuration_default"); ) {
          while (rows.next()) {
            orderedLookup.put(
                rows.getString(1),
                new LoginConfigurationDao.Default(
                    rows.getString(2), rows.getString(3), rows.getString(4)));
          }
        }

        ArrayList currentEntries = new ArrayList();
        findLoginConfigurationDefinition.setInt(1, businessRowsIndex);

        try (ResultSet currentRows = findLoginConfigurationDefinition.executeQuery()) {
          while (currentRows.next()) {
            currentEntries.add(
                EventConfigurationCodec.configurationFromXml(
                    businessRowsIndex,
                    QuestRulesDao.documentText(currentRows.getString(1)).getDocumentElement(),
                    (businessRowsKey, inputBusinessRowsKey) ->
                        value(orderedLookup, businessRowsKey, inputBusinessRowsKey)));
          }
        }

        if (currentEntries.isEmpty()) {
          throw new IllegalStateException(
              "Login configuration not imported for index " + businessRowsIndex);
        }

        entries = List.copyOf(currentEntries);
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Cannot read login configuration business data " + businessRowsIndex, failure);
    }
  }

  public static Object value(
      Map<String, LoginConfigurationDao.Default> defaultByKey,
      String valueKey,
      String inputValueKey) {
    LoginConfigurationDao.Default defaultValue =
        (LoginConfigurationDao.Default) defaultByKey.get(valueKey);
    if (defaultValue == null) {
      throw new IllegalStateException(
          "Unverified missing XML field " + valueKey + " (" + inputValueKey + ")");
    } else if (!defaultValue.kind().equals(inputValueKey)) {
      throw new IllegalStateException("Default XML kind differs at " + valueKey);
    } else {
      return switch (inputValueKey) {
        case "string" -> defaultValue.value();
        case "bool" -> Boolean.parseBoolean(defaultValue.value());
        case "int" -> Long.parseLong(defaultValue.value());
        case "float", "double" -> Double.parseDouble(defaultValue.value());
        case "int2" -> {
          String[] split = defaultValue.value().split(",");
          if (split.length != 2) {
            throw new IllegalStateException("Invalid native int2 default");
          }

          yield List.of(Long.parseLong(split[0]), Long.parseLong(split[1]));
        }
        default -> throw new IllegalArgumentException("Unknown XML default kind");
      };
    }
  }

  public static record Default(String kind, String value, String evidence) {}
}
