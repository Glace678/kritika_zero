package org.jfzr.launcher;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

public final class ExperiencePolicy {
  private ExperiencePolicy() {
  }

  public static int get(Connection var0) throws Exception {
    int var4;
    try (
      PreparedStatement var1 = var0.prepareStatement("SELECT value FROM gameplay_setting WHERE key='progression.experience_multiplier'");
      ResultSet var2 = var1.executeQuery();
    ) {
      int var3 = var2.next() ? Integer.parseInt(var2.getString(1)) : 3;
      validate(var3);
      var4 = var3;
    }

    return var4;
  }

  public static void set(Connection var0, int var1) throws Exception {
    validate(var1);

    try (PreparedStatement var2 = var0.prepareStatement(
        "INSERT INTO gameplay_setting(key,value,source) VALUES('progression.experience_multiplier',?,'ISSUE-081 launcher') ON CONFLICT(key) DO UPDATE SET value=excluded.value"
      )) {
      var2.setString(1, Integer.toString(var1));
      var2.executeUpdate();
    }
  }

  private static void validate(int var0) {
    if (var0 < 1 || var0 > 20) {
      throw new IllegalArgumentException("\u7ecf\u9a8c\u500d\u7387\u5fc5\u987b\u4e3a 1 \u81f3 20 \u7684\u6574\u6570");
    }
  }
}
