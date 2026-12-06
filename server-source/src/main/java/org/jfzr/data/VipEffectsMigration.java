package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class VipEffectsMigration {
  private static final String SOURCE = "VipInfo.xml";

  private VipEffectsMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource")).toAbsolutePath().normalize();
    Path var3 = var2.resolve("Common/Database/VipInfo.xml").normalize();

    try {
      try (Connection var4 = var0.open()) {
        var4.setAutoCommit(false);

        try {
          try (Statement var5 = var4.createStatement()) {
            var5.execute(
              "CREATE TABLE IF NOT EXISTS vip_effect_status (vip_step TEXT NOT NULL, step_level INTEGER NOT NULL, source_min_point INTEGER NOT NULL, status_key TEXT NOT NULL, status_value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(vip_step,step_level,status_key))"
            );
            var5.execute("CREATE TABLE IF NOT EXISTS vip_effect_import_state(source TEXT PRIMARY KEY, imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");

            try (ResultSet var6 = var5.executeQuery("SELECT 1 FROM vip_effect_import_state WHERE source='VipInfo.xml'")) {
              if (var6.next()) {
                var4.commit();
                return;
              }
            }
          }

          Document var36 = factory().newDocumentBuilder().parse(var3.toFile());
          NodeList var37 = var36.getElementsByTagName("VipInfos");
          if (var37.getLength() != 1) {
            throw new IllegalStateException("VipInfo.xml missing VipInfos");
          }

          Element var7 = (Element)var37.item(0);

          try (PreparedStatement var8 = var4.prepareStatement(
              "INSERT OR IGNORE INTO vip_effect_status(vip_step,step_level,source_min_point,status_key,status_value,source) VALUES(?,?,?,?,?,?)"
            )) {
            for (Node var9 = var7.getFirstChild(); var9 != null; var9 = var9.getNextSibling()) {
              if (var9 instanceof Element var10 && var10.getTagName().equals("item")) {
                Element var11 = child(var10, "key");
                Element var12 = child(var10, "value");
                if (var11 != null && var12 != null) {
                  int var13 = Integer.parseInt(var11.getAttribute("value"));
                  Element var14 = child(var12, "VipStepType");
                  if (var14 != null) {
                    Element var15 = child(var12, "StepLevel");
                    if (var15 == null) {
                      throw new IllegalStateException("Missing VIP StepLevel");
                    }

                    Element var16 = child(var12, "Status");
                    if (var16 != null) {
                      NodeList var17 = var16.getElementsByTagName("item");

                      for (int var18 = 0; var18 < var17.getLength(); var18++) {
                        Element var19 = (Element)var17.item(var18);
                        Element var20 = child(var19, "key");
                        Element var21 = child(var19, "value");
                        if (var20 != null && var21 != null) {
                          var8.setString(1, var14.getAttribute("value"));
                          var8.setInt(2, Integer.parseInt(var15.getAttribute("value")));
                          var8.setInt(3, var13);
                          var8.setString(4, var20.getAttribute("value"));
                          double var22 = Double.parseDouble(var21.getAttribute("value"));
                          if (!Double.isFinite(var22) || var20.getAttribute("value").isBlank()) {
                            throw new IllegalArgumentException("Invalid VIP Status");
                          }

                          var8.setDouble(5, var22);
                          var8.setString(6, "VipInfo.xml");
                          var8.addBatch();
                        }
                      }
                    }
                  }
                }
              }
            }

            var8.executeBatch();
          }

          try (Statement var38 = var4.createStatement()) {
            var38.execute("INSERT INTO vip_effect_import_state(source) VALUES('VipInfo.xml')");
          }

          var4.commit();
        } catch (Exception var33) {
          var4.rollback();
          throw var33;
        }
      }
    } catch (Exception var35) {
      throw new IllegalStateException("Import VIP effects failed", var35);
    }
  }

  private static Element child(Element var0, String var1) {
    for (Node var2 = var0.getFirstChild(); var2 != null; var2 = var2.getNextSibling()) {
      if (var2 instanceof Element var3 && var3.getTagName().equals(var1)) {
        return var3;
      }
    }

    return null;
  }

  private static DocumentBuilderFactory factory() throws Exception {
    DocumentBuilderFactory var0 = DocumentBuilderFactory.newInstance();
    var0.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var0.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    var0.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    return var0;
  }
}
