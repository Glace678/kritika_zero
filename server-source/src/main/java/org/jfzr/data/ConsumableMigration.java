package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class ConsumableMigration {
  private ConsumableMigration() {
  }

  static boolean adjacentEvidence(Path logs, String filename, String first, String next) throws Exception {
    if (filename == null || filename.isBlank() || first == null || next == null) return false;
    Path name;
    try { name = Path.of(filename); }
    catch (java.nio.file.InvalidPathException ignored) { return false; }
    if (name.isAbsolute() || name.getNameCount() != 1 || filename.contains("/") || filename.contains("\\")) return false;
    Path root = logs.toRealPath();
    Path file = root.resolve(name).normalize();
    if (!root.equals(file.getParent()) || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false;
    try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
        Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) if (first.equals(line)) return next.equals(reader.readLine());
      return false;
    }
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource"))
      .toAbsolutePath()
      .normalize()
      .resolve("Common/Database");

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
        InputStream var5 = ConsumableMigration.class.getResourceAsStream("/consumable_defaults.sql");
      ) {
        if (var5 == null) {
          throw new IllegalStateException("Missing consumable schema");
        }

        var3.setAutoCommit(false);

        try {
          for (String var7 : Database.splitStatements(new String(var5.readAllBytes(), StandardCharsets.UTF_8))) {
            var4.execute(var7);
          }

          Document var64 = QuestRulesDao.document(var2.resolve("GeneralInfo_CN.xml"));
          NodeList var65 = var64.getElementsByTagName("MaxOpenItemPackageStackCount");
          if (var65.getLength() > 0) {
            try (PreparedStatement var8 = var3.prepareStatement(
                "INSERT OR IGNORE INTO gameplay_setting VALUES('consumable.max_package_open',?,'GeneralInfo_CN.xml')"
              )) {
              var8.setString(1, ((Element)var65.item(0)).getAttribute("value"));
              var8.executeUpdate();
            }
          }

          boolean var66;
          try (ResultSet var9 = var4.executeQuery("SELECT 1 FROM gameplay_import_state WHERE source='consumable-rules-v1'")) {
            var66 = var9.next();
          }

          if (!var66) {
            for (String var10 : List.of("ItemInfo", "ItemPackageInfo")) {
              LinkedHashMap var11 = new LinkedHashMap();
              String var12 = var10.equals("ItemInfo") ? " AND UsableInfo_UseEffect IS NOT NULL" : "";

              try (ResultSet var13 = var4.executeQuery("SELECT Id,src_file FROM " + var10 + " WHERE Id<>''" + var12 + " ORDER BY row_id")) {
                while (var13.next()) {
                  var11.putIfAbsent(var13.getString(1), var13.getString(2));
                }
              }

              LinkedHashSet var72 = new LinkedHashSet(var11.values());
              String var14 = var10.equals("ItemInfo") ? "consumable_item_definition" : "consumable_package_definition";

              try (PreparedStatement var15 = var3.prepareStatement("INSERT OR IGNORE INTO " + var14 + " VALUES(?,?,?)")) {
                for (String var17 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var72)) {
                  Path var18 = var2.resolve(var17).normalize();
                  if (!var18.startsWith(var2)) {
                    throw new IllegalArgumentException("Item source escapes database root");
                  }

                  byte[] var19 = Files.readAllBytes(var18);
                  boolean var20 = var19.length > 1 && (var19[0] & 255) == 255 && (var19[1] & 255) == 254;
                  String var21 = new String(var19, var20 ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
                  if (var21.startsWith("\ufeff")) {
                    var21 = var21.substring(1);
                  }

                  NodeList var22 = QuestRulesDao.documentText(var21).getElementsByTagName("item");

                  for (int var23 = 0; var23 < var22.getLength(); var23++) {
                    Element var24 = (Element)var22.item(var23);
                    String var25 = var24.getAttribute("type");
                    if (var25.equals(var10.equals("ItemInfo") ? "Apple::ItemInfo" : "Apple::Sdb::ItemPackageInfo")) {
                      QuestRulesDao.Value var26 = QuestRulesDao.read(var24);
                      String var27 = var26.value("Id");
                      if (var17.equals(var11.get(var27)) && (!var10.equals("ItemInfo") || !var26.child("UsableInfo").empty())) {
                        var15.setString(1, var27);
                        var15.setString(2, QuestRulesDao.xml(var24));
                        var15.setString(3, var17);
                        var15.addBatch();
                      }
                    }
                  }
                }

                var15.executeBatch();
              }
            }

            var4.execute("INSERT INTO gameplay_import_state VALUES('consumable-rules-v1','Canonical complete UsableInfo and ItemPackageInfo trees')");
          }

          try (
            Statement var68 = var3.createStatement();
            ResultSet var69 = var68.executeQuery(
              "SELECT r.*,proof.completion_line FROM consumable_repair_request r JOIN consumable_repair_confirmation proof ON proof.repair_id=r.repair_id LEFT JOIN consumable_repair_event e ON e.repair_id=r.repair_id WHERE e.repair_id IS NULL"
            );
          ) {
            while (var69.next()) {
              Path var70 = var0.file().getParent().resolve("../logs").normalize();
              String var71 = var69.getString("evidence_line");
              String var73 = var69.getString("completion_line");
              if (Files.isDirectory(var70)) {
                if (adjacentEvidence(var70, var69.getString("log_file"), var71, var73)) {
                  long var76;
                  try (PreparedStatement var77 = var3.prepareStatement(
                      "SELECT ch.id FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE a.login=? AND ch.name=? AND NOT EXISTS(SELECT 1 FROM character_inventory WHERE id=?)"
                    )) {
                    var77.setString(1, var69.getString("account_login"));
                    var77.setString(2, var69.getString("character_name"));
                    var77.setLong(3, var69.getLong("inventory_id"));

                    label462:
                    try (ResultSet var79 = var77.executeQuery()) {
                      if (var79.next()) {
                        var76 = var79.getLong(1);
                        break label462;
                      }
                      continue;
                    }
                  }

                  String var78;
                  try (PreparedStatement var80 = var3.prepareStatement("SELECT definition_xml FROM consumable_item_definition WHERE item_id=?")) {
                    var80.setString(1, var69.getString("item_id"));

                    label438:
                    try (ResultSet var84 = var80.executeQuery()) {
                      if (var84.next()) {
                        QuestRulesDao.Value var86 = QuestRulesDao.parse(var84.getString(1)).child("UsableInfo");
                        if (var86.value("UseEffect").equals("ACTIVE_TITLE")) {
                          var78 = var86.child("Params").pairs().get("TitleId");
                          break label438;
                        }
                      }
                      continue;
                    }
                  }

                  if (var78 != null) {
                    try (PreparedStatement var81 = var3.prepareStatement("SELECT 1 FROM quest_title_definition WHERE title_id=?")) {
                      var81.setString(1, var78);

                      label412:
                      try (ResultSet var85 = var81.executeQuery()) {
                        if (var85.next()) {
                          break label412;
                        }
                        continue;
                      }
                    }

                    try (PreparedStatement var82 = var3.prepareStatement(
                        "INSERT OR IGNORE INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)"
                      )) {
                      var82.setLong(1, var76);
                      var82.setString(2, var78);
                      var82.setString(3, "repair:" + var69.getString("repair_id"));
                      var82.executeUpdate();
                    }

                    try (PreparedStatement var83 = var3.prepareStatement(
                        "INSERT INTO consumable_repair_event(repair_id,character_id,title_id,evidence_sha256) VALUES(?,?,?,?)"
                      )) {
                      var83.setString(1, var69.getString("repair_id"));
                      var83.setLong(2, var76);
                      var83.setString(3, var78);
                      var83.setString(
                        4, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((var71 + "\n" + var73).getBytes(StandardCharsets.UTF_8)))
                      );
                      var83.executeUpdate();
                    }
                  }
                }
              }
            }
          }

          var3.commit();
        } catch (Exception var59) {
          var3.rollback();
          throw var59;
        }
      }
    } catch (Exception var63) {
      throw new IllegalStateException("Migrate consumable rules failed", var63);
    }
  }
}
