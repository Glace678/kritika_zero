package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;

public final class PopStageDao {
  private final Database db;

  public PopStageDao(Database var1) {
    this.db = var1;
  }

  public List<String> selectableStages(int var1) {
    ArrayList var2 = new ArrayList();

    try {
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT DISTINCT Id, IFNULL(RecommandLevel,'') FROM StageInfo WHERE IFNULL(StageType,'')='STAGE' ORDER BY row_id"
        );
        ResultSet var5 = var4.executeQuery();
      ) {
        while (var5.next()) {
          String var6 = var5.getString(1);
          if (var6 != null && !var6.isBlank() && levelInRange(var5.getString(2), var1)) {
            var2.add(var6);
          }
        }
      }

      return var2;
    } catch (Exception var14) {
      throw new IllegalStateException("\u67e5\u53ef\u8fdb\u5165\u5173\u5361\u5931\u8d25: level=" + var1, var14);
    }
  }

  private static boolean levelInRange(String var0, int var1) {
    if (var0 != null && !var0.isBlank()) {
      int var2 = var0.indexOf(40);
      int var3 = var0.lastIndexOf(41);
      if (var2 >= 0 && var3 > var2) {
        String[] var4 = var0.substring(var2 + 1, var3).split(",");
        if (var4.length < 2) {
          return true;
        } else {
          try {
            int var5 = Integer.parseInt(var4[0].trim());
            int var6 = Integer.parseInt(var4[1].trim());
            return var1 >= var5 && var1 <= var6;
          } catch (NumberFormatException var7) {
            return true;
          }
        }
      } else {
        return true;
      }
    } else {
      return true;
    }
  }
}
