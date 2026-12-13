package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map.Entry;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.dao.EquipmentDao;

public final class EquipmentMigration {
  private EquipmentMigration() {
  }

  public static void apply(Database var0) {
    apply(var0, null);
  }

  public static void apply(Database var0, String var1) {
    ArrayList var2 = new ArrayList();

    try (Connection var3 = var0.open()) {
      var3.setAutoCommit(false);
      boolean var4 = exists(var3, "character_equipment");

      try (Statement var5 = var3.createStatement()) {
        var5.execute("PRAGMA busy_timeout=5000");
        var5.execute("CREATE TABLE IF NOT EXISTS equipment_meta(key TEXT PRIMARY KEY,value TEXT NOT NULL)");
        var5.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment (character_id INTEGER NOT NULL,slot TEXT NOT NULL,equip_id INTEGER NOT NULL,source TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,instance_id INTEGER,PRIMARY KEY(character_id,slot))"
        );
        var5.execute(
          "CREATE TABLE IF NOT EXISTS item_detail (equip_id INTEGER PRIMARY KEY,item_def_id TEXT NOT NULL,name_key TEXT,name_cn TEXT,icon_path TEXT,mesh_path TEXT,item_level INTEGER,grade TEXT,equip_category TEXT,equip_part TEXT,base_status_id TEXT,drop_model_category TEXT,attack_power REAL,uid_lo INTEGER,uid_mid INTEGER,uid_hi INTEGER,src_file TEXT,note TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)"
        );
        var5.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,created_at TEXT DEFAULT CURRENT_TIMESTAMP)"
        );
        var5.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))"
        );
        var5.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER NOT NULL,status_key TEXT NOT NULL,factor REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(level,status_key))"
        );
        var5.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)");
        var5.execute("CREATE TABLE IF NOT EXISTS class_default_equipment(class_type INTEGER,class_code TEXT,slot TEXT,item_id TEXT,grade TEXT)");
        var5.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL NOT NULL,source TEXT NOT NULL,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)"
        );

        try (InputStream var6 = EquipmentMigration.class.getResourceAsStream("/equipment_defaults.sql")) {
          if (var6 == null) {
            throw new IllegalStateException("Missing equipment_defaults.sql");
          }

          String var7 = new String(var6.readAllBytes(), StandardCharsets.UTF_8);

          for (String var9 : Database.splitStatements(var7)) {
            var5.execute(var9);
          }
        }
      }

      if (!hasColumn(var3, "character_equipment", "instance_id")) {
        try (Statement var40 = var3.createStatement()) {
          var40.execute("ALTER TABLE character_equipment ADD COLUMN instance_id INTEGER");
        }
      }

      if (!hasColumn(var3, "character_inventory", "enhance_level")) {
        try (Statement var41 = var3.createStatement()) {
          var41.execute("ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
        }
      }

      try (Statement var42 = var3.createStatement()) {
        var42.execute("CREATE INDEX IF NOT EXISTS idx_inventory_equipment_definition ON character_inventory(character_id,item_id)");
        var42.execute("CREATE INDEX IF NOT EXISTS idx_equipment_instance ON character_equipment(instance_id)");
        var42.execute("CREATE INDEX IF NOT EXISTS idx_item_detail_definition ON item_detail(item_def_id)");
      }

      if (exists(var3, "ItemInfo")) {
        String[] var43 = new String[]{
          "row_id",
          "Id",
          "Name",
          "Name_cn",
          "IconPath",
          "EquipInfo_MeshPaths",
          "ItemLevel",
          "Grade",
          "EquipInfo_EquipCategory",
          "EquipInfo_EquipPart",
          "EquipInfo_BaseStatusId",
          "DropModelCategory",
          "EquipInfo_Status_key",
          "EquipInfo_Status_value",
          "src_file"
        };
        HashMap var46 = new HashMap();
        java.util.HashSet<String> itemInfoCols = tableColumns(var3, "ItemInfo");
        if (itemInfoCols.contains("EquipInfo_EquipPart") && itemInfoCols.contains("Grade") && itemInfoCols.contains("src_file")) {
          try (Statement idxStmt = var3.createStatement()) {
            idxStmt.execute("CREATE INDEX IF NOT EXISTS idx_iteminfo_part_grade_src ON ItemInfo(EquipInfo_EquipPart,Grade,src_file)");
            idxStmt.execute("CREATE INDEX IF NOT EXISTS idx_iteminfo_src_part ON ItemInfo(src_file,EquipInfo_EquipPart)");
          }
        }

        for (String var10 : var43) {
          var46.put(var10, itemInfoCols.contains(var10) ? "\"" + var10 + "\"" : "NULL");
        }

        try (Statement var49 = var3.createStatement()) {
          String itemInfoSig = "";
          try (ResultSet sigRs = var49.executeQuery("SELECT COALESCE(MAX(_rowid_),0)||':'||COALESCE(MIN(_rowid_),0) FROM ItemInfo")) {
            if (sigRs.next()) itemInfoSig = sigRs.getString(1);
          } catch (Exception ignored) {}
          boolean needDetailSync = true;
          if (!itemInfoSig.isEmpty()) {
            try (PreparedStatement mps = var3.prepareStatement("SELECT value FROM equipment_meta WHERE key='item-detail-sync-sig'");
                 ResultSet mrs = mps.executeQuery()) {
              if (mrs.next() && itemInfoSig.equals(mrs.getString(1))) {
                try (ResultSet hasDetail = var49.executeQuery("SELECT 1 FROM item_detail LIMIT 1")) {
                  if (hasDetail.next()) needDetailSync = false;
                }
              }
            } catch (Exception ignored) {}
          }
          if (needDetailSync) {
            var49.execute(
              "INSERT OR IGNORE INTO item_detail(equip_id,item_def_id,name_key,name_cn,icon_path,mesh_path,item_level,grade,equip_category,equip_part,base_status_id,drop_model_category,attack_power,src_file) SELECT "
                + (String)var46.get("row_id")
                + ","
                + (String)var46.get("Id")
                + ","
                + (String)var46.get("Name")
                + ","
                + (String)var46.get("Name_cn")
                + ","
                + (String)var46.get("IconPath")
                + ","
                + (String)var46.get("EquipInfo_MeshPaths")
                + ",CAST("
                + (String)var46.get("ItemLevel")
                + " AS INTEGER),"
                + (String)var46.get("Grade")
                + ","
                + (String)var46.get("EquipInfo_EquipCategory")
                + ","
                + (String)var46.get("EquipInfo_EquipPart")
                + ","
                + (String)var46.get("EquipInfo_BaseStatusId")
                + ","
                + (String)var46.get("DropModelCategory")
                + ",CASE WHEN "
                + (String)var46.get("EquipInfo_Status_key")
                + "='AttackPower' THEN CAST("
                + (String)var46.get("EquipInfo_Status_value")
                + " AS REAL) END,"
                + (String)var46.get("src_file")
                + " FROM ItemInfo WHERE Id IS NOT NULL AND Id<>'' AND "
                + (String)var46.get("EquipInfo_EquipPart")
                + " IS NOT NULL"
            );
            if (!itemInfoSig.isEmpty()) {
              try (PreparedStatement ups = var3.prepareStatement(
                  "INSERT INTO equipment_meta(key,value) VALUES('item-detail-sync-sig',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value")) {
                ups.setString(1, itemInfoSig);
                ups.executeUpdate();
              }
            }
          }
        }

        boolean hasLegacyAlias = false;
        try (
          Statement chk = var3.createStatement();
          ResultSet chkRs = chk.executeQuery("SELECT 1 FROM character_equipment ce JOIN legacy_equipment_alias la ON ce.equip_id=la.legacy_id LIMIT 1");
        ) {
          hasLegacyAlias = chkRs.next();
        }
        if (hasLegacyAlias) {
          LinkedHashMap var50 = new LinkedHashMap();

          try (
            Statement var53 = var3.createStatement();
            ResultSet var56 = var53.executeQuery("SELECT legacy_id,item_id FROM legacy_equipment_alias");
          ) {
            while (var56.next()) {
              var50.put(var56.getLong(1), var56.getString(2));
            }
          }

          try (PreparedStatement var58 = var3.prepareStatement(
              "UPDATE character_equipment SET equip_id=(SELECT MIN(row_id) FROM ItemInfo WHERE Id=?),instance_id=NULL WHERE equip_id=? AND EXISTS(SELECT 1 FROM ItemInfo WHERE Id=?)"
            )) {
            for (Entry var57 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var50.entrySet())) {
              var58.setString(1, (String)var57.getValue());
              var58.setLong(2, (Long)var57.getKey());
              var58.setString(3, (String)var57.getValue());
              var58.addBatch();
            }
            var58.executeBatch();
          }
        }
      }

      Path var44 = var1 != null && !var1.isBlank() ? Path.of(var1).toAbsolutePath().normalize() : var0.file().getParent().resolve("../../Resource").normalize();
      importLevelFactors(var3, var44.resolve("Common/Database/ItemStatusByLevel.xml"));
      if (exists(var3, "ClassInfo") && hasColumn(var3, "ClassInfo", "DefaultEquipment_key")) {
        boolean needClassDefaults = true;
        try (Statement cdChk = var3.createStatement(); ResultSet cdRs = cdChk.executeQuery("SELECT 1 FROM class_default_equipment LIMIT 1")) {
          if (cdRs.next()) needClassDefaults = false;
        }
        if (needClassDefaults) importClassDefaults(var3);
      }

      if (exists(var3, "ItemInfo")) {
        try (
          Statement var47 = var3.createStatement();
          ResultSet var51 = var47.executeQuery(
            "SELECT DISTINCT ce.character_id FROM character_equipment ce "
            + "WHERE ce.instance_id IS NULL OR NOT EXISTS (SELECT 1 FROM equipment_instance_status eis WHERE eis.instance_id=ce.instance_id) "
            + "ORDER BY ce.character_id"
          );
        ) {
          while (var51.next()) {
            var2.add(var51.getLong(1));
          }
        }
      }

      var3.commit();
    } catch (Exception var37) {
      throw new IllegalStateException("Equipment schema migration failed", var37);
    }

    if (!var2.isEmpty()) {
      EquipmentDao var38 = new EquipmentDao(var0, var1);

      for (long var45 : (java.lang.Iterable<Long>)(java.lang.Iterable<?>)(var2)) {
        var38.snapshot(var45);
      }
    }
  }

  private static void importClassDefaults(Connection var0) throws Exception {
    try (
      Statement var1 = var0.createStatement();
      ResultSet var2 = var1.executeQuery("SELECT ClassType,Id,DefaultEquipment_key,DefaultEquipment_value_key,DefaultEquipment_value_value FROM ClassInfo");
      PreparedStatement var3 = var0.prepareStatement(
        "INSERT INTO class_default_equipment(class_type,class_code,slot,item_id,grade) SELECT ?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM class_default_equipment WHERE class_type=? AND slot=?)"
      );
    ) {
      while (var2.next()) {
        String var4 = var2.getString(3);
        String var5 = var2.getString(4);
        String var6 = var2.getString(5);
        if (var4 != null && var5 != null && var6 != null) {
          String[] var7 = var4.split("\\|");
          String[] var8 = var5.split("\\|");
          String[] var9 = var6.split("\\|");
          if (var7.length == var8.length && var7.length == var9.length) {
            for (int var10 = 0; var10 < var7.length; var10++) {
              var3.setInt(1, var2.getInt(1));
              var3.setString(2, var2.getString(2));
              var3.setString(3, var7[var10]);
              var3.setString(4, var8[var10]);
              var3.setString(5, var9[var10]);
              var3.setInt(6, var2.getInt(1));
              var3.setString(7, var7[var10]);
              var3.executeUpdate();
            }
          }
        }
      }
    }
  }

  private static void importLevelFactors(Connection var0, Path var1) throws Exception {
    if (Files.isRegularFile(var1)) {
      String var2 = var1.toAbsolutePath() + ":" + Files.getLastModifiedTime(var1).toMillis() + ":" + Files.size(var1);

      try (
        PreparedStatement var3 = var0.prepareStatement("SELECT value FROM equipment_meta WHERE key='level-factor-source'");
        ResultSet var4 = var3.executeQuery();
      ) {
        if (var4.next() && var2.equals(var4.getString(1))) {
          return;
        }
      }

      XMLInputFactory var22 = XMLInputFactory.newFactory();
      var22.setProperty("javax.xml.stream.supportDTD", false);
      var22.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

      try (
        InputStream var23 = Files.newInputStream(var1);
        PreparedStatement var5 = var0.prepareStatement(
          "INSERT INTO equipment_level_status(level,status_key,factor,source) VALUES(?,?,?,'ItemStatusByLevel.xml') ON CONFLICT(level,status_key) DO UPDATE SET factor=excluded.factor,source=excluded.source"
        );
      ) {
        XMLStreamReader var6 = var22.createXMLStreamReader(var23);
        int var7 = 0;
        String var8 = null;

        while (var6.hasNext()) {
          if (var6.next() == 1) {
            String var9 = var6.getLocalName();
            String var10 = var6.getAttributeValue(null, "type");
            String var11 = var6.getAttributeValue(null, "value");
            if ("key".equals(var9) && "int".equals(var10)) {
              var7 = Integer.parseInt(var11);
            } else if ("key".equals(var9) && "wstring".equals(var10)) {
              var8 = var11;
            } else if ("value".equals(var9) && "float".equals(var10) && var7 > 0 && var8 != null) {
              var5.setInt(1, var7);
              var5.setString(2, var8);
              var5.setDouble(3, Double.parseDouble(var11));
              var5.addBatch();
            }
          }
        }

        var6.close();
        var5.executeBatch();
      }

      try (PreparedStatement var24 = var0.prepareStatement(
          "INSERT INTO equipment_meta(key,value) VALUES('level-factor-source',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value"
        )) {
        var24.setString(1, var2);
        var24.executeUpdate();
      }
    }
  }

  private static boolean exists(Connection var0, String var1) throws Exception {
    boolean var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        var4 = var3.next();
      }
    }

    return var4;
  }

  private static java.util.HashSet<String> tableColumns(Connection var0, String var1) throws Exception {
    java.util.HashSet<String> cols = new java.util.HashSet<>();
    try (
      Statement var3 = var0.createStatement();
      ResultSet var4 = var3.executeQuery("PRAGMA table_info(" + var1 + ")");
    ) {
      while (var4.next()) {
        cols.add(var4.getString("name"));
      }
    }
    return cols;
  }

  private static boolean hasColumn(Connection var0, String var1, String var2) throws Exception {
    return tableColumns(var0, var1).contains(var2);
  }
}
