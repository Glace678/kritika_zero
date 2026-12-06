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

  public LoginConfigurationDao(Database var1) {
    this.db = Objects.requireNonNull(var1);
  }

  public List<Map<String, Object>> businessRows(int var1) {
    try {
      List var22;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT definition_xml FROM login_configuration_definition WHERE message_index=? ORDER BY ordinal");
      ) {
        LinkedHashMap var4 = new LinkedHashMap();

        try (
          Statement var5 = var2.createStatement();
          ResultSet var6 = var5.executeQuery("SELECT field_path,kind,value,evidence FROM login_configuration_default");
        ) {
          while (var6.next()) {
            var4.put(var6.getString(1), new LoginConfigurationDao.Default(var6.getString(2), var6.getString(3), var6.getString(4)));
          }
        }

        ArrayList var20 = new ArrayList();
        var3.setInt(1, var1);

        try (ResultSet var21 = var3.executeQuery()) {
          while (var21.next()) {
            var20.add(
              EventConfigurationCodec.configurationFromXml(
                var1, QuestRulesDao.documentText(var21.getString(1)).getDocumentElement(), (var1x, var2x) -> value(var4, var1x, var2x)
              )
            );
          }
        }

        if (var20.isEmpty()) {
          throw new IllegalStateException("Login configuration not imported for index " + var1);
        }

        var22 = List.copyOf(var20);
      }

      return var22;
    } catch (Exception var19) {
      throw new IllegalStateException("Cannot read login configuration business data " + var1, var19);
    }
  }

  public static Object value(Map<String, LoginConfigurationDao.Default> var0, String var1, String var2) {
    LoginConfigurationDao.Default var3 = (LoginConfigurationDao.Default)var0.get(var1);
    if (var3 == null) {
      throw new IllegalStateException("Unverified missing XML field " + var1 + " (" + var2 + ")");
    } else if (!var3.kind().equals(var2)) {
      throw new IllegalStateException("Default XML kind differs at " + var1);
    } else {
      return switch (var2) {
        case "string" -> var3.value();
        case "bool" -> Boolean.parseBoolean(var3.value());
        case "int" -> Long.parseLong(var3.value());
        case "float", "double" -> Double.parseDouble(var3.value());
        case "int2" -> {
          String[] var6 = var3.value().split(",");
          if (var6.length != 2) {
            throw new IllegalStateException("Invalid native int2 default");
          }

          yield List.of(Long.parseLong(var6[0]), Long.parseLong(var6[1]));
        }
        default -> throw new IllegalArgumentException("Unknown XML default kind");
      };
    }
  }

  public static record Default(String kind, String value, String evidence) {
  }
}
