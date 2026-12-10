package org.jfzr.data.dao;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class EquipmentDao {
  private static final Logger log = LoggerFactory.getLogger(EquipmentDao.class);
  private final Database db;
  private final Path resourceDatabase;
  private final Map<String, EquipmentDao.DefinitionStatus> xmlCache = new ConcurrentHashMap<>();

  public EquipmentDao(Database var1) {
    this(var1, null);
  }

  public EquipmentDao(Database var1, String var2) {
    this.db = var1;
    Path var3 = var2 != null && !var2.isBlank() ? Path.of(var2).toAbsolutePath().normalize() : var1.file().getParent().resolve("../../Resource").normalize();
    this.resourceDatabase = var3.resolve("Common/Database");
  }

  public Long equipIdOf(long var1, String var3) {
    try {
      Long var7;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT equip_id FROM character_equipment WHERE character_id = ? AND slot = ? LIMIT 1");
      ) {
        var5.setLong(1, var1);
        var5.setString(2, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next() ? var6.getLong(1) : null;
        }
      }

      return var7;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb character_equipment \u5931\u8d25: " + var1 + "/" + var3, var15);
    }
  }

  public Long mainWeaponId(long var1) {
    return this.equipIdOf(var1, "MAIN_WEAPON");
  }

  public List<Integer> equipIds(long var1) {
    ArrayList var3 = new ArrayList();

    try {
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT equip_id FROM character_equipment WHERE character_id = ? ORDER BY CASE slot WHEN 'MAIN_WEAPON' THEN 0 WHEN 'EVENT_WEAPON' THEN 1 ELSE 2 END, slot"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          while (var6.next()) {
            var3.add((int)var6.getLong(1));
          }
        }
      }

      return var3;
    } catch (Exception var15) {
      throw new IllegalStateException("\u8bfb\u89d2\u8272\u88c5\u5907\u5217\u8868\u5931\u8d25: " + var1, var15);
    }
  }

  public EquipmentDao.Detail detail(long var1) {
    try {
      EquipmentDao.Detail var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT equip_id, item_def_id, name_key, name_cn, icon_path, mesh_path, item_level, grade, equip_category, equip_part, drop_model_category, attack_power, uid_lo, uid_mid, uid_hi FROM item_detail WHERE equip_id = ? LIMIT 1"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          if (!var5.next()) {
            return null;
          }

          var6 = new EquipmentDao.Detail(
            var5.getLong(1),
            var5.getString(2),
            var5.getString(3),
            var5.getString(4),
            var5.getString(5),
            var5.getString(6),
            (Integer)var5.getObject(7),
            var5.getString(8),
            var5.getString(9),
            var5.getString(10),
            var5.getString(11),
            (Double)var5.getObject(12),
            (Integer)var5.getObject(13),
            (Integer)var5.getObject(14),
            (Integer)var5.getObject(15)
          );
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb item_detail \u5931\u8d25: " + var1, var14);
    }
  }

  public EquipmentDao.Detail mainWeaponDetail(long var1) {
    Long var3 = this.mainWeaponId(var1);
    return var3 == null ? null : this.detail(var3);
  }

  public String defaultEquipment(int var1, String var2) {
    try {
      String var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT item_id FROM class_default_equipment WHERE class_type = ? AND slot = ? LIMIT 1");
      ) {
        var4.setInt(1, var1);
        var4.setString(2, var2);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getString(1) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u8bfb class_default_equipment \u5931\u8d25: " + var1 + "/" + var2, var14);
    }
  }

  public String mainWeapon(int var1) {
    return this.defaultEquipment(var1, "MAIN_WEAPON");
  }

  public void ensureDefaults(long var1, int var3) {
    try {
      try (Connection var4 = this.db.open(); org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(var4)) {

        try (PreparedStatement var5 = var4.prepareStatement(
            "INSERT OR IGNORE INTO character_equipment(character_id,slot,equip_id,source) SELECT ?,d.slot,i.row_id,'new-character' FROM class_default_equipment d JOIN ItemInfo i ON i.Id=d.item_id WHERE d.class_type=? AND d.slot='MAIN_WEAPON'"
          )) {
          var5.setLong(1, var1);
          var5.setInt(2, var3);
          var5.executeUpdate();
        }

        this.prepareInstances(var4, var1);
        tx.commit();
      }
    } catch (Exception var12) {
      throw new IllegalStateException("Create default equipment failed: " + var1, var12);
    }
  }

  private record CachedGear(long revision,EquipmentSnapshot snapshot){}
  private final java.util.LinkedHashMap<Long,CachedGear> snapshots=new java.util.LinkedHashMap<>(32,.75f,true);
  public synchronized EquipmentSnapshot snapshot(long var1) {
    try {
      EquipmentSnapshot var47;
      var stamp=org.jfzr.feature.SoloGuildProgress.catalog(db)==null?null:org.jfzr.feature.Phase3Gear.revision(db,var1);
      var cached=snapshots.get(var1);if(stamp!=null&&cached!=null&&cached.revision==stamp.sequence())return cached.snapshot;
      try (Connection var3 = this.db.open()) {
        normalizeIfNeeded(var3, var1);
        // This is a read-only WAL snapshot. No mutation follows setAutoCommit(false).
        var3.setAutoCommit(false);
        if (!hasTable(var3, "ItemInfo")) {
          try (PreparedStatement var41 = var3.prepareStatement("SELECT 1 FROM character_equipment WHERE character_id=? LIMIT 1")) {
            var41.setLong(1, var1);

            try (ResultSet var44 = var41.executeQuery()) {
              if (var44.next()) {
                throw new IllegalStateException("Equipped items require imported ItemInfo definitions");
              }
            }
          }

          var3.commit();
          return new EquipmentSnapshot(var1, List.of(), "empty:" + var1, readSlotIndices(var3));
        }

        try (PreparedStatement var39 = var3.prepareStatement("SELECT 1 FROM character_equipment WHERE character_id=? LIMIT 1")) {
          var39.setLong(1, var1);

          try (ResultSet var5 = var39.executeQuery()) {
            if (!var5.next()) {
                  var3.commit();
              return new EquipmentSnapshot(var1, List.of(), "empty:" + var1, readSlotIndices(var3));
            }
          }
        }

        ArrayList var40 = new ArrayList();
        Map var43 = readSlotIndices(var3);
        StringBuilder var6 = new StringBuilder().append(var1);

        try (PreparedStatement var7 = var3.prepareStatement(
            "SELECT e.slot,e.equip_id,e.instance_id,d.item_def_id,d.item_level,d.grade AS definition_grade,d.attack_power,w.panel_attack_power,COALESCE(i.src_file,d.src_file) AS src_file,i.EquipInfo_Status_key,i.EquipInfo_Status_value,i.EquipInfo_BaseStatusId,i.EquipInfo_MaxDurability,v.item_serial,v.item_serial_hi,v.grade,v.durability,v.stack_count,v.enhance_level FROM character_equipment e JOIN item_detail d ON d.equip_id=e.equip_id LEFT JOIN weapon_display_config w ON w.equip_id=e.equip_id JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=d.item_def_id) JOIN character_inventory v ON v.id=e.instance_id WHERE e.character_id=? ORDER BY e.slot"
          )) {
          var7.setLong(1, var1);

          try (ResultSet var8 = var7.executeQuery()) {
            while (var8.next()) {
              String var9 = var8.getString("item_def_id");
              EquipmentDao.DefinitionStatus var10 = this.readXmlStatus(var8.getString("src_file"), var9);
              TreeMap var11 = new TreeMap<>(var10.values());
              mergePairs(var11, var8.getString("EquipInfo_Status_key"), var8.getString("EquipInfo_Status_value"));
              if (var8.getObject("attack_power") instanceof Number var13) {
                var11.put("AttackPower", var13.floatValue());
              }

              int var48 = Math.max(1, var8.getInt("item_level"));
              scaleStatus(var3, var48, var11);
              TreeMap var14 = new TreeMap<>(this.readBaseStatus(var8.getString("EquipInfo_BaseStatusId")).values());
              TreeMap var15 = new TreeMap();
              long var16 = var8.getLong("instance_id");
              readInstanceStatus(var3, var16, var11, var14, var15);
              long var18 = var8.getLong("item_serial_hi") << 32 | var8.getLong("item_serial") & 4294967295L;
              String var20 = var8.getString("grade");
              EquipmentSnapshot.Item var21 = new EquipmentSnapshot.Item(
                var8.getString("slot"),
                var8.getLong("equip_id"),
                var16,
                var9,
                var8.getObject("panel_attack_power") == null ? null : var8.getDouble("panel_attack_power"),
                ItemHash.of(var9),
                var18,
                var48,
                var20 == null ? var8.getString("definition_grade") : var20,
                var8.getFloat("durability"),
                var8.getInt("stack_count"),
                var11,
                var14,
                parseFloat(var8.getString("EquipInfo_MaxDurability"), var8.getFloat("durability")),
                var8.getInt("enhance_level"),
                var15
              );
              var40.add(var21);
              var6.append('|').append(var21).append('|').append(var10.stamp());
            }
          }
        }

        var3.commit();
        byte[] var46 = MessageDigest.getInstance("SHA-256").digest(var6.toString().getBytes(StandardCharsets.UTF_8));
        var47 = new EquipmentSnapshot(var1, var40, HexFormat.of().formatHex(var46), var43);
      }

      if(stamp!=null&&stamp.equals(org.jfzr.feature.Phase3Gear.revision(db,var1))){
        snapshots.put(var1,new CachedGear(stamp.sequence(),var47));if(snapshots.size()>256)snapshots.remove(snapshots.keySet().iterator().next());
      }
      return var47;
    } catch (Exception var38) {
      throw new IllegalStateException("Read equipment snapshot failed: " + var1, var38);
    }
  }

  private void normalizeIfNeeded(Connection c, long who) throws Exception {
    // The shared case (a previously prepared character) never reserves a writer.
    String sql = "SELECT EXISTS(SELECT 1 FROM character_equipment e LEFT JOIN character_inventory i ON i.id=e.instance_id AND i.character_id=e.character_id "
      + "WHERE e.character_id=? AND (i.id IS NULL OR i.equipped=0 OR i.item_row_id<>e.equip_id OR (i.item_serial=0 AND i.item_serial_hi=0))) "
      + "OR EXISTS(SELECT 1 FROM character_inventory i WHERE i.character_id=? AND i.equipped<>0 AND NOT EXISTS("
      + "SELECT 1 FROM character_equipment e WHERE e.character_id=i.character_id AND e.instance_id=i.id)"
      + (hasTable(c,"p3_worn")?" AND NOT EXISTS(SELECT 1 FROM p3_worn f WHERE f.character_id=i.character_id AND f.instance=i.id)":"") + ")";
    try (PreparedStatement p=c.prepareStatement(sql)) {
      p.setLong(1,who);p.setLong(2,who);
      try(ResultSet r=p.executeQuery()){if(r.next() && r.getInt(1)==0)return;}
    }
    try(org.jfzr.feature.WriteTxn tx=new org.jfzr.feature.WriteTxn(c)){
      if(hasTable(c,"ItemInfo"))prepareInstances(c,who); else clearStaleEquipped(c,who);
      tx.commit();
    }
  }

  private static Map<String, Integer> readSlotIndices(Connection var0) throws Exception {
    TreeMap var1 = new TreeMap();
    if (hasTable(var0, "equipment_slot_map")) {
      try (
        Statement var2 = var0.createStatement();
        ResultSet var3 = var2.executeQuery("SELECT slot,slot_index FROM equipment_slot_map WHERE equip_tab='BASIC' AND tab_index=0");
      ) {
        while (var3.next()) {
          var1.put(var3.getString(1), var3.getInt(2));
        }
      }
    } else {
      var1.put("MAIN_WEAPON", 0);
    }

    return var1;
  }

  public Map<String, Float> inventoryBaseStatus(long var1, long var3, int var5) {
    try {
      Map var9;
      try (
        Connection var6 = this.db.open();
        PreparedStatement var7 = var6.prepareStatement(
          "SELECT i.EquipInfo_BaseStatusId FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id WHERE v.character_id=? AND v.id=? AND v.tab=?"
        );
      ) {
        var7.setLong(1, var1);
        var7.setLong(2, var3);
        var7.setInt(3, var5);

        try (ResultSet var8 = var7.executeQuery()) {
          var9 = var8.next() ? Map.copyOf(this.readBaseStatus(var8.getString(1)).values()) : Map.of();
        }
      }

      return var9;
    } catch (Exception var17) {
      throw new IllegalStateException("Read package item BaseStatus failed", var17);
    }
  }

  public List<EquipmentDao.IncreaseStatus> inventoryBaseStatusEntries(long var1, long var3, int var5) {
    try {
      List var29;
      try (
        Connection var6 = this.db.open();
        PreparedStatement var7 = var6.prepareStatement(
          "SELECT i.EquipInfo_BaseStatusId FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id WHERE v.character_id=? AND v.id=? AND v.tab=?"
        );
      ) {
        var7.setLong(1, var1);
        var7.setLong(2, var3);
        var7.setInt(3, var5);

        String var8;
        try (ResultSet var9 = var7.executeQuery()) {
          if (!var9.next()) {
            return List.of();
          }

          var8 = var9.getString(1);
        }

        if (var8 != null && !var8.isBlank()) {
          NodeList var28 = QuestRulesDao.document(this.resourceDatabase.resolve("Item/BaseStatusOptionInfo.xml")).getElementsByTagName("item");

          for (int var10 = 0; var10 < var28.getLength(); var10++) {
            Element var11 = (Element)var28.item(var10);
            if (var11.getAttribute("type").equals("Apple::Sdb::BaseStatusOptionDetail")) {
              QuestRulesDao.Value var12 = QuestRulesDao.read(var11);
              if (var12.value("Id").equals(var8)) {
                ArrayList var13 = new ArrayList();

                for (QuestRulesDao.Value var15 : var12.child("Statuses").children()) {
                  String[] var16 = var15.value("ValueRange").replace("(", "").replace(")", "").split(",");
                  if (var16.length != 2) {
                    throw new IllegalArgumentException("Invalid package BaseStatus range");
                  }

                  float var17 = Float.parseFloat(var16[0].trim());
                  float var18 = Float.parseFloat(var16[1].trim());
                  if (var17 == var18) {
                    String var19 = var15.value("IncreaseType");
                    if (var19.isBlank()) {
                      throw new IllegalArgumentException("Missing package IncreaseType");
                    }

                    String var20 = var15.value("RelativeRate");
                    var13.add(new EquipmentDao.IncreaseStatus(var15.value("Id"), var19, var17, var20.isBlank() ? 1.0F : Float.parseFloat(var20)));
                  }
                }

                return List.copyOf(var13);
              }
            }
          }

          return List.of();
        }

        var29 = List.of();
      }

      return var29;
    } catch (Exception var27) {
      throw new IllegalStateException("Read package IncreaseStatus entries failed", var27);
    }
  }

  public EquipmentDao.InventoryMetadata inventoryMetadata(long var1, long var3, int var5, int var6) {
    try {
      EquipmentDao.InventoryMetadata var8;
      try (Connection var7 = this.db.open()) {
        var8 = this.inventoryMetadata(var7, var1, var3, var5, var6);
      }

      return var8;
    } catch (Exception var12) {
      throw new IllegalStateException("Read inventory metadata failed: " + var3, var12);
    }
  }

  public EquipmentDao.InventoryMetadata inventoryMetadata(Connection var1, long var2, long var4, int var6, int var7) {
    try {
      Object var20;
      try (PreparedStatement var8 = var1.prepareStatement(
          "SELECT v.grade,v.durability,v.item_id,i.ItemLevel,i.EquipInfo_EquipPart,i.src_file,i.EquipInfo_Status_key,i.EquipInfo_Status_value,d.attack_power,v.enhance_level FROM character_inventory v LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id) LEFT JOIN item_detail d ON d.equip_id=i.row_id WHERE v.character_id=? AND v.id=? AND v.tab=? AND v.equipped=0"
        )) {
        var8.setLong(1, var2);
        var8.setLong(2, var4);
        var8.setInt(3, var6);

        try (ResultSet var9 = var8.executeQuery()) {
          if (var9.next() && ItemHash.of(var9.getString("item_id")) == var7) {
            String var10 = var9.getString("grade");
            if (var10 != null && !var10.isBlank()) {
              String var21 = var9.getString("EquipInfo_EquipPart");
              if (var21 != null && !var21.isBlank() && !var21.equals("NONE")) {
                TreeMap var22 = new TreeMap<>(this.readXmlStatus(var9.getString("src_file"), var9.getString("item_id")).values());
                mergePairs(var22, var9.getString("EquipInfo_Status_key"), var9.getString("EquipInfo_Status_value"));
                if (var22.containsKey("AttackPower") && var9.getObject("attack_power") instanceof Number var13) {
                  var22.put("AttackPower", var13.floatValue());
                }

                scaleStatus(var1, Math.max(1, var9.getInt("ItemLevel")), var22);
                readInstanceStatus(var1, var4, var22, new TreeMap<>(), new TreeMap<>());
                return new EquipmentDao.InventoryMetadata(var10, var9.getFloat("durability"), Map.copyOf(var22), var9.getInt("enhance_level"));
              }

              return new EquipmentDao.InventoryMetadata(var10, null, null);
            }

            return null;
          }

          var20 = null;
        }
      }

      return (EquipmentDao.InventoryMetadata)var20;
    } catch (Exception var19) {
      throw new IllegalStateException("Read inventory metadata failed: " + var4, var19);
    }
  }

  private static long replacementInstance(Connection c, long owner, String item, String slot) throws Exception {
    String sql = "SELECT i.id FROM character_inventory i WHERE i.character_id=? AND i.item_id=? AND i.id NOT IN "
        + "(SELECT instance_id FROM character_equipment WHERE instance_id IS NOT NULL AND NOT(character_id=? AND slot=?))"
        + (hasTable(c, "p3_worn") ? " AND NOT EXISTS(SELECT 1 FROM p3_worn w WHERE w.character_id=i.character_id AND w.instance=i.id)" : "")
        + " ORDER BY i.equipped DESC,i.id LIMIT 1";
    try (var q=c.prepareStatement(sql)) {
      q.setLong(1,owner); q.setString(2,item); q.setLong(3,owner); q.setString(4,slot);
      try (var row=q.executeQuery()) { return row.next() ? row.getLong(1) : 0; }
    }
  }

  private void prepareInstances(Connection var1, long var2) throws Exception {
    ArrayList var4 = new ArrayList();

    try (PreparedStatement var5 = var1.prepareStatement(
        "SELECT e.slot,e.equip_id,e.instance_id,d.item_def_id,d.grade,i.EquipInfo_MaxDurability,i.row_id FROM character_equipment e LEFT JOIN item_detail d ON d.equip_id=e.equip_id LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=d.item_def_id) WHERE e.character_id=? ORDER BY e.slot"
      )) {
      var5.setLong(1, var2);

      try (ResultSet var6 = var5.executeQuery()) {
        while (var6.next()) {
          var4.add(
            new Object[]{var6.getString(1), var6.getLong(2), var6.getObject(3), var6.getString(4), var6.getString(5), var6.getString(6), var6.getObject(7)}
          );
        }
      }
    }

    for (Object[] var42 : (java.lang.Iterable<Object[]>)(java.lang.Iterable<?>)(var4)) {
      String var7 = (String)var42[3];
      if (var7 == null || var7.isBlank() || var42[6] == null) {
        throw new IllegalStateException("Unknown equipped definition: " + var2 + "/" + var42[0] + "=" + var42[1]);
      }

      long var8 = var42[2] instanceof Number var10 ? var10.longValue() : 0L;
      boolean var44 = false;
      if (var8 > 0L) {
        try (PreparedStatement var45 = var1.prepareStatement("SELECT 1 FROM character_inventory WHERE id=? AND character_id=? AND item_id=?")) {
          var45.setLong(1, var8);
          var45.setLong(2, var2);
          var45.setString(3, var7);

          try (ResultSet var12 = var45.executeQuery()) {
            var44 = var12.next();
          }
        }
      }

      if (var44) {
        ensureSerial(var1, var8);
        try (var fix=var1.prepareStatement("UPDATE character_inventory SET equipped=1 WHERE id=? AND equipped=0")) {fix.setLong(1,var8);fix.executeUpdate();}
      } else {
        long var46 = var8;
        var8 = 0L;

        var8 = replacementInstance(var1, var2, var7, (String)var42[0]);

        if (var8 == 0L) {
          try (PreparedStatement var47 = var1.prepareStatement(
              "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped) VALUES(?,0,-1,0,0,?,?,?,?,1,1)"
            )) {
            var47.setLong(1, var2);
            var47.setString(2, var7);
            var47.setLong(3, (Long)var42[1]);
            var47.setString(4, (String)var42[4]);
            var47.setDouble(5, (double)parseFloat((String)var42[5], 100.0F));
            var47.executeUpdate();
          }

          try (
            Statement var48 = var1.createStatement();
            ResultSet var52 = var48.executeQuery("SELECT last_insert_rowid()");
          ) {
            var52.next();
            var8 = var52.getLong(1);
          }
        }

        ensureSerial(var1, var8);
        if (var8 > 0L) {
          try (PreparedStatement var49 = var1.prepareStatement("UPDATE character_inventory SET equipped=0 WHERE id=? AND character_id=?")) {
            var49.setLong(1, var46);
            var49.setLong(2, var2);
            var49.executeUpdate();
          }
        }

        try (PreparedStatement var50 = var1.prepareStatement("UPDATE character_equipment SET instance_id=? WHERE character_id=? AND slot=?")) {
          var50.setLong(1, var8);
          var50.setLong(2, var2);
          var50.setString(3, (String)var42[0]);
          var50.executeUpdate();
        }

        try (PreparedStatement var51 = var1.prepareStatement("UPDATE character_inventory SET equipped=1 WHERE id=?")) {
          var51.setLong(1, var8);
          var51.executeUpdate();
        }
      }
    }

    clearStaleEquipped(var1, var2);
  }

  private static void clearStaleEquipped(Connection var0, long var1) throws Exception {
    ArrayList var3 = new ArrayList();

    try (PreparedStatement var4 = var0.prepareStatement(
        "SELECT id FROM character_inventory WHERE character_id=? AND equipped<>0 AND id NOT IN (SELECT instance_id FROM character_equipment WHERE character_id=? AND instance_id IS NOT NULL)" + (hasTable(var0,"p3_worn")?" AND id NOT IN (SELECT instance FROM p3_worn)":"")
      )) {
      var4.setLong(1, var1);
      var4.setLong(2, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        while (var5.next()) {
          var3.add(var5.getLong(1));
        }
      }
    }

    for (long var17 : (java.lang.Iterable<Long>)(java.lang.Iterable<?>)(var3)) {
      try (PreparedStatement var7 = var0.prepareStatement("UPDATE character_inventory SET equipped=0 WHERE id=?")) {
        var7.setLong(1, var17);
        var7.executeUpdate();
      }
    }
  }

  private static void ensureSerial(Connection var0, long var1) throws Exception {
    boolean var3;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT item_serial,item_serial_hi FROM character_inventory WHERE id=?")) {
      var4.setLong(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        var3 = var5.next() && var5.getLong(1) == 0L && var5.getLong(2) == 0L;
      }
    }

    if (var3) {
      if (var1 > 4294967295L) {
        throw new IllegalStateException("Equipment serial namespace exhausted");
      }

      try (PreparedStatement var14 = var0.prepareStatement("UPDATE character_inventory SET item_serial=?,item_serial_hi=? WHERE id=?")) {
        var14.setLong(1, var1);
        var14.setLong(2, 1246124626L);
        var14.setLong(3, var1);
        var14.executeUpdate();
      }
    }
  }

  private static void scaleStatus(Connection var0, int var1, Map<String, Float> var2) throws Exception {
    HashMap var3 = new HashMap();

    try (PreparedStatement var4 = var0.prepareStatement("SELECT status_key,factor FROM equipment_level_status WHERE level=?")) {
      var4.setInt(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        while (var5.next()) {
          var3.put(var5.getString(1), var5.getFloat(2));
        }
      }
    }

    if (!var3.containsKey("AttackPower")) {
      try (PreparedStatement var16 = var0.prepareStatement("SELECT attack_power FROM item_status_by_level WHERE level=?")) {
        var16.setInt(1, var1);

        try (ResultSet var18 = var16.executeQuery()) {
          if (var18.next()) {
            var3.put("AttackPower", var18.getFloat(1));
          }
        }
      }
    }

    for (Entry var19 : var2.entrySet()) {
      Float var6 = (Float)var3.get(var19.getKey());
      if (var6 != null) {
        var19.setValue((Float)var19.getValue() * var6);
      } else {
        log.debug("No level factor for {}; keeping definition value {}", var19.getKey(), var19.getValue());
      }
    }
  }

  private static void readInstanceStatus(Connection var0, long var1, Map<String, Float> var3, Map<String, Float> var4, Map<String, Float> var5) throws Exception {
    try (PreparedStatement var6 = var0.prepareStatement(
        "SELECT kind,status_key,value FROM equipment_instance_status WHERE instance_id=? ORDER BY kind,status_key"
      )) {
      var6.setLong(1, var1);

      try (ResultSet var7 = var6.executeQuery()) {
        while (var7.next()) {
          String var9 = var7.getString(1);

          Map var8 = switch (var9) {
            case "BASE" -> throw new IllegalStateException(
            "BASE deltas are not a full Apple::Item field; persist the resolved final value as STATUS for instance " + var1
          );
            case "ENHANCE" -> var5;
            default -> var3;
          };
          var8.put(var7.getString(2), var7.getFloat(3));
        }
      }
    }
  }

  private static void mergePairs(Map<String, Float> var0, String var1, String var2) {
    if (var1 != null && var2 != null) {
      String[] var3 = var1.split("\\|");
      String[] var4 = var2.split("\\|");
      if (var3.length != var4.length) {
        throw new IllegalStateException("Mismatched item status keys/values");
      } else {
        for (int var5 = 0; var5 < var3.length; var5++) {
          var0.put(var3[var5].trim(), Float.parseFloat(var4[var5].trim()));
        }
      }
    }
  }

  private EquipmentDao.DefinitionStatus readBaseStatus(String var1) throws Exception {
    if (var1 != null && !var1.isBlank()) {
      Path var2 = this.resourceDatabase.resolve("Item/BaseStatusOptionInfo.xml").normalize();
      if (!Files.isRegularFile(var2)) {
        return new EquipmentDao.DefinitionStatus("missing-base", Map.of());
      } else {
        String var3 = Files.getLastModifiedTime(var2).toMillis() + ":" + Files.size(var2);
        String var4 = var2 + "|base|" + var1;
        EquipmentDao.DefinitionStatus var5 = this.xmlCache.get(var4);
        if (var5 != null && var5.stamp().equals(var3)) {
          return var5;
        } else {
          LinkedHashMap var6 = new LinkedHashMap();
          XMLInputFactory var7 = XMLInputFactory.newFactory();
          var7.setProperty("javax.xml.stream.supportDTD", false);
          var7.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

          try (InputStream var8 = Files.newInputStream(var2)) {
            XMLStreamReader var9 = var7.createXMLStreamReader(var8);
            ArrayDeque var10 = new ArrayDeque();
            int var11 = -1;
            boolean var12 = false;
            String var13 = null;

            while (var9.hasNext()) {
              int var14 = var9.next();
              if (var14 == 1) {
                String var15 = var9.getLocalName();
                var10.addLast(var15);
                if ("item".equals(var15) && "Apple::Sdb::BaseStatusOptionDetail".equals(var9.getAttributeValue(null, "type"))) {
                  var11 = var10.size();
                  var12 = false;
                }

                String var16 = var9.getAttributeValue(null, "value");
                if ("Id".equals(var15) && var10.size() == var11 + 1) {
                  var12 = var1.equals(var16);
                }

                if (var12 && "Id".equals(var15) && var10.size() > var11 + 1) {
                  var13 = var16;
                }

                if (var12 && "ValueRange".equals(var15) && var13 != null && var16 != null) {
                  String[] var17 = var16.replace("(", "").replace(")", "").split(",");
                  if (var17.length == 2 && var17[0].trim().equals(var17[1].trim())) {
                    var6.put(var13, Float.parseFloat(var17[0].trim()));
                  }
                }
              } else if (var14 == 2) {
                if (var10.size() == var11) {
                  if (var12) {
                    break;
                  }

                  var11 = -1;
                }

                if (!var10.isEmpty()) {
                  var10.removeLast();
                }
              }
            }

            var9.close();
          }

          EquipmentDao.DefinitionStatus var20 = new EquipmentDao.DefinitionStatus(var3, Map.copyOf(var6));
          this.xmlCache.put(var4, var20);
          return var20;
        }
      }
    } else {
      return new EquipmentDao.DefinitionStatus("no-base", Map.of());
    }
  }

  private EquipmentDao.DefinitionStatus readXmlStatus(String var1, String var2) throws Exception {
    if (var1 != null && !var1.isBlank()) {
      Path var3 = this.resourceDatabase.resolve(var1).normalize();
      if (var3.startsWith(this.resourceDatabase) && Files.isRegularFile(var3)) {
        String var4 = Files.getLastModifiedTime(var3).toMillis() + ":" + Files.size(var3);
        String var5 = var3 + "|" + var2;
        EquipmentDao.DefinitionStatus var6 = this.xmlCache.get(var5);
        if (var6 != null && var6.stamp().equals(var4)) {
          return var6;
        } else {
          LinkedHashMap var7 = new LinkedHashMap();
          XMLInputFactory var8 = XMLInputFactory.newFactory();
          var8.setProperty("javax.xml.stream.supportDTD", false);
          var8.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

          try (InputStream var9 = Files.newInputStream(var3)) {
            XMLStreamReader var10 = var8.createXMLStreamReader(var9);
            ArrayDeque var11 = new ArrayDeque();
            int var12 = -1;
            boolean var13 = false;
            String var14 = null;

            while (var10.hasNext()) {
              int var15 = var10.next();
              if (var15 == 1) {
                String var16 = var10.getLocalName();
                var11.addLast(var16);
                if ("item".equals(var16) && "Apple::ItemInfo".equals(var10.getAttributeValue(null, "type"))) {
                  var12 = var11.size();
                  var13 = false;
                }

                String var17 = var10.getAttributeValue(null, "value");
                if ("Id".equals(var16) && var11.size() == var12 + 1) {
                  var13 = var2.equals(var17);
                }

                if (var13 && var11.contains("EquipInfo") && var11.contains("Status")) {
                  if ("key".equals(var16)) {
                    var14 = var17;
                  }

                  if ("value".equals(var16) && var17 != null && var14 != null) {
                    var7.put(var14, Float.parseFloat(var17));
                  }
                }
              } else if (var15 == 2) {
                if (var11.size() == var12) {
                  if (var13) {
                    break;
                  }

                  var12 = -1;
                }

                if (!var11.isEmpty()) {
                  var11.removeLast();
                }
              }
            }

            var10.close();
          }

          EquipmentDao.DefinitionStatus var20 = new EquipmentDao.DefinitionStatus(var4, Map.copyOf(var7));
          this.xmlCache.put(var5, var20);
          return var20;
        }
      } else {
        return new EquipmentDao.DefinitionStatus("missing:" + var3, Map.of());
      }
    } else {
      return new EquipmentDao.DefinitionStatus("no-xml", Map.of());
    }
  }

  private static float parseFloat(String var0, float var1) {
    return var0 != null && !var0.isBlank() ? Float.parseFloat(var0) : var1;
  }

  private static boolean hasTable(Connection var0, String var1) throws Exception {
    boolean var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        var4 = var3.next();
      }
    }

    return var4;
  }

  private static record DefinitionStatus(String stamp, Map<String, Float> values) {
  }

  public static record Detail(
    long equipId,
    String itemDefId,
    String nameKey,
    String nameCn,
    String iconPath,
    String meshPath,
    Integer itemLevel,
    String grade,
    String equipCategory,
    String equipPart,
    String dropModelCategory,
    Double attackPower,
    Integer uidLo,
    Integer uidMid,
    Integer uidHi
  ) {
    public int[] uid() {
      if (this.itemDefId != null && !this.itemDefId.isBlank()) {
        int var1 = ItemHash.of(this.itemDefId);
        return new int[]{var1 & 65535, var1 >>> 16 & 65535, 0};
      } else {
        return null;
      }
    }
  }

  public static record IncreaseStatus(String id, String increaseType, float value, float relativeRate) {
  }

  public static record InventoryMetadata(String grade, Float durability, Map<String, Float> status, int enhanceLevel) {
    public InventoryMetadata(String var1, Float var2, Map<String, Float> var3) {
      this(var1, var2, var3, 0);
    }
  }
}
