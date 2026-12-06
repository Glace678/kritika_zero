package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;

public final class InventoryItemBusiness {
  private static final LocalDateTime EPOCH = LocalDateTime.of(1400, 1, 1, 0, 0);
  private static final long NO_LOCK = micros(LocalDateTime.of(1900, 1, 1, 0, 0));
  private static final long NO_EXPIRATION = micros(LocalDateTime.of(9999, 12, 31, 0, 0));
  private static volatile InventoryItemBusiness bound;
  private final Database database;
  private final EquipmentDao equipment;

  private InventoryItemBusiness(Database var1, EquipmentDao var2) {
    this.database = Objects.requireNonNull(var1);
    this.equipment = Objects.requireNonNull(var2);
  }

  public static void bind(Database var0, EquipmentDao var1) {
    bound = new InventoryItemBusiness(var0, var1);
  }

  public static Map<String, Object> inventory(FeatureDb.InvRow var0, int var1) {
    InventoryItemBusiness var2 = bound;
    if (var2 == null) {
      throw new IllegalStateException("InventoryItemBusiness database provider is not bound");
    } else if (var0 != null && var0.id() > 0L && var0.itemId() != null && !var0.itemId().isBlank() && var1 >= 0) {
      return var2.read(var0, var1);
    } else {
      throw new IllegalArgumentException("Invalid inventory instance");
    }
  }

  public static Map<String, Object> inventory(Connection var0, FeatureDb.InvRow var1, int var2) {
    InventoryItemBusiness var3 = bound;
    if (var3 != null && var1 != null && var1.id() > 0L && var2 >= 0) {
      return var3.read(var0, var1, var2);
    } else {
      throw new IllegalArgumentException("Invalid inventory snapshot input");
    }
  }

  public static Map<String, Object> empty() {
    return Map.of("OptionalFlags", 0L, "ItemHash", 0L);
  }

  public static Map<String, Object> equipped(EquipmentSnapshot.Item var0) {
    if (var0 == null) {
      return empty();
    } else {
      Map var1 = NativeItemCodec.basic(
        var0.itemHash(), var0.serial(), var0.stackCount(), var0.grade(), var0.durability(), var0.maxDurability(), var0.status(), NO_LOCK, NO_EXPIRATION
      );
      var1.put("EnhanceLevel", (long)var0.enhanceLevel());
      var1.put("EnhanceFactors", floatEntries(var0.enhanceFactors()));
      return var1;
    }
  }

  private Map<String, Object> read(FeatureDb.InvRow var1, int var2) {
    try {
      Map var4;
      try (Connection var3 = this.database.open()) {
        var4 = this.read(var3, var1, var2);
      }

      return var4;
    } catch (SQLException var8) {
      throw new IllegalStateException("Read authoritative inventory item failed: " + var1.id(), var8);
    }
  }

  private Map<String, Object> read(Connection var1, FeatureDb.InvRow var2, int var3) {
    try (PreparedStatement var4 = var1.prepareStatement(
        "SELECT v.character_id,v.item_id,v.tab,v.grade,v.durability,v.enhance_level,v.expire_time,i.EquipInfo_MaxDurability FROM character_inventory v LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id) WHERE v.id=?"
      )) {
      var4.setLong(1, var2.id());

      try (ResultSet var5 = var4.executeQuery()) {
        if (!var5.next()) {
          return consumedDefinition(var1, var2, var3);
        } else if (var2.itemId().equals(var5.getString("item_id")) && var2.tab() == var5.getInt("tab")) {
          String var27 = var5.getString("grade");
          if (var27 != null && !var27.isBlank()) {
            float var7 = var5.getFloat("durability");
            float var8 = maximum(var5.getString("EquipInfo_MaxDurability"), var7);
            int var9 = ItemHash.of(var2.itemId());
            EquipmentDao.InventoryMetadata var10 = this.equipment.inventoryMetadata(var1, var5.getLong("character_id"), var2.id(), var2.tab(), var9);
            Map var11 = var10 != null && var10.status() != null ? var10.status() : Map.of();
            Map var12 = NativeItemCodec.basic(var9, var2.id(), var3, var27, var7, var8, var11, NO_LOCK, expiration(var5.getString("expire_time")));
            var12.put("EnhanceLevel", (long)var5.getInt("enhance_level"));
            TreeMap var13 = new TreeMap();

            try (PreparedStatement var14 = var1.prepareStatement(
                "SELECT status_key,value FROM equipment_instance_status WHERE instance_id=? AND kind='ENHANCE' ORDER BY status_key"
              )) {
              var14.setLong(1, var2.id());

              try (ResultSet var15 = var14.executeQuery()) {
                while (var15.next()) {
                  var13.put(var15.getString(1), var15.getFloat(2));
                }
              }
            }

            var12.put("EnhanceFactors", floatEntries(var13));
            return var12;
          } else {
            throw new IllegalStateException("Missing persisted inventory grade: " + var2.id());
          }
        } else {
          throw new IllegalStateException("Inventory identity changed: " + var2.id());
        }
      }
    } catch (SQLException var26) {
      throw new IllegalStateException("Read authoritative inventory item failed: " + var2.id(), var26);
    }
  }

  private static Map<String, Object> consumedDefinition(Connection var0, FeatureDb.InvRow var1, int var2) throws SQLException {
    Map var6;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT Grade,EquipInfo_EquipPart FROM ItemInfo WHERE row_id=? AND Id=?")) {
      var3.setLong(1, var1.itemRowId());
      var3.setString(2, var1.itemId());

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalStateException("Missing consumed source definition: " + var1.itemId());
        }

        String var5 = var4.getString("EquipInfo_EquipPart");
        if (var5 != null && !var5.isBlank() && !var5.equals("NONE")) {
          throw new IllegalStateException("Missing equipment instance metadata: " + var1.id());
        }

        var6 = NativeItemCodec.basic(ItemHash.of(var1.itemId()), var1.id(), var2, var4.getString("Grade"), 0.0F, 0.0F, Map.of(), NO_LOCK, NO_EXPIRATION);
      }
    }

    return var6;
  }

  private static List<Map<String, Object>> floatEntries(Map<String, Float> var0) {
    return new TreeMap<String, Float>(var0).entrySet().stream().map(var0x -> Map.<String, Object>of("Key", var0x.getKey(), "Value", var0x.getValue())).toList();
  }

  private static float maximum(String var0, float var1) {
    float var2 = var0 != null && !var0.isBlank() ? Float.parseFloat(var0) : var1;
    if (Float.isFinite(var2) && !(var2 < 0.0F)) {
      return var2;
    } else {
      throw new IllegalArgumentException("Invalid database maximum durability");
    }
  }

  private static long expiration(String var0) {
    if (var0 != null && !var0.isBlank()) {
      LocalDateTime var1 = FeaturePackets.parseExpire(var0);
      if (var1 == null) {
        throw new IllegalArgumentException("Invalid persisted item expiration");
      } else {
        return micros(var1);
      }
    } else {
      return NO_EXPIRATION;
    }
  }

  private static long micros(LocalDateTime var0) {
    return ChronoUnit.MICROS.between(EPOCH, var0);
  }
}
