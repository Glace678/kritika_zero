package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;

public final class RoleLifecycleValues {
  private RoleLifecycleValues() {
  }

  public static List<Map<String, Object>> emptyInventories(Database var0) {
    ArrayList var1 = new ArrayList();

    try {
      List var14;
      try (
        Connection var2 = var0.open();
        Statement var3 = var2.createStatement();
        ResultSet var4 = var3.executeQuery("SELECT tab_index,slot_count FROM role_protocol_inventory_group ORDER BY tab_index");
      ) {
        while (var4.next()) {
          if (var4.getInt(1) != var1.size()) {
            throw new IllegalStateException("Noncontiguous physical inventory tabs");
          }

          ArrayList var5 = new ArrayList();

          for (int var6 = 0; var6 < var4.getInt(2); var6++) {
            var5.add(Map.of("Item", InventoryItemBusiness.empty()));
          }

          var1.add(Map.of("Value", List.copyOf(var5)));
        }

        if (var1.size() != 13) {
          throw new IllegalStateException("Missing native inventory tab containers");
        }

        var14 = List.copyOf(var1);
      }

      return var14;
    } catch (SQLException var13) {
      throw new IllegalStateException("Read physical inventory layout failed", var13);
    }
  }

  public static long sceneVipStep(Database var0, String var1) {
    try {
      long var5;
      try (
        Connection var2 = var0.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT wire_value FROM vip_scene_step_enum WHERE tier=?");
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          if (!var4.next()) {
            throw new IllegalArgumentException("Unknown native VIP scene tier: " + var1);
          }

          var5 = var4.getLong(1);
        }
      }

      return var5;
    } catch (SQLException var13) {
      throw new IllegalStateException("Read scene VIP enum failed", var13);
    }
  }
}
