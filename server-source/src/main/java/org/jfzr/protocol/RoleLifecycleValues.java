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
  private RoleLifecycleValues() {}

  public static List<Map<String, Object>> emptyInventories(Database database) {
    ArrayList entries = new ArrayList();

    try {
      List currentEntries;
      try (Connection connection = database.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT tab_index,slot_count FROM role_protocol_inventory_group ORDER BY tab_index"); ) {
        while (rows.next()) {
          if (rows.getInt(1) != entries.size()) {
            throw new IllegalStateException("Noncontiguous physical inventory tabs");
          }

          ArrayList localEntries = new ArrayList();

          for (int index = 0; index < rows.getInt(2); index++) {
            localEntries.add(Map.of("Item", InventoryItemBusiness.empty()));
          }

          entries.add(Map.of("Value", List.copyOf(localEntries)));
        }

        if (entries.size() != 13) {
          throw new IllegalStateException("Missing native inventory tab containers");
        }

        currentEntries = List.copyOf(entries);
      }

      return currentEntries;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read physical inventory layout failed", sqlFailure);
    }
  }

  public static long sceneVipStep(Database database, String sceneVipStepKey) {
    try {
      long identifier;
      try (Connection connection = database.open();
          PreparedStatement findVipSceneStepEnum =
              connection.prepareStatement(
                  "SELECT wire_value FROM vip_scene_step_enum WHERE tier=?"); ) {
        findVipSceneStepEnum.setString(1, sceneVipStepKey);

        try (ResultSet rows = findVipSceneStepEnum.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalArgumentException("Unknown native VIP scene tier: " + sceneVipStepKey);
          }

          identifier = rows.getLong(1);
        }
      }

      return identifier;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read scene VIP enum failed", sqlFailure);
    }
  }
}
