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

public final class SessionValuesMigration {
  private SessionValuesMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource");

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
      ) {
        var3.setAutoCommit(false);

        try {
          var4.execute(
            "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY CHECK(id=1),base_max INTEGER NOT NULL CHECK(base_max>=0),source TEXT NOT NULL)"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT NOT NULL,step_level INTEGER NOT NULL,bonus INTEGER NOT NULL CHECK(bonus>=0),source TEXT NOT NULL,PRIMARY KEY(vip_step,step_level))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,business_day TEXT NOT NULL,base_spent INTEGER NOT NULL DEFAULT 0 CHECK(base_spent>=0),membership_spent INTEGER NOT NULL DEFAULT 0 CHECK(membership_spent>=0))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS account_secondary_password_state(account_id INTEGER PRIMARY KEY,is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY,points INTEGER NOT NULL DEFAULT 0 CHECK(points BETWEEN 0 AND 2147483647))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY,points INTEGER NOT NULL CHECK(points>0),source TEXT NOT NULL)"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS dye_point_purchase(id INTEGER PRIMARY KEY AUTOINCREMENT,account_id INTEGER NOT NULL,oid_product INTEGER NOT NULL,cash_cost INTEGER NOT NULL,points_added INTEGER NOT NULL,old_points INTEGER NOT NULL,new_points INTEGER NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
          );
          var4.execute("CREATE TABLE IF NOT EXISTS session_value_import(source TEXT PRIMARY KEY,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");

          boolean var5;
          try (ResultSet var6 = var4.executeQuery("SELECT 1 FROM session_value_import WHERE source='China session business values v1'")) {
            var5 = var6.next();
          }

          if (!var5) {
            Document var29 = read(var2.resolve("Common/Database/GeneralInfo_CN.xml"));
            NodeList var7 = var29.getElementsByTagName("MaxFatigue");
            if (var7.getLength() != 1) {
              throw new IllegalStateException("Missing China MaxFatigue");
            }

            double var8 = Double.parseDouble(((Element)var7.item(0)).getAttribute("value"));
            if (!Double.isFinite(var8) || var8 < 0.0 || var8 != Math.rint(var8) || var8 > 2.147483647E9) {
              throw new IllegalStateException("Invalid base fatigue");
            }

            try (PreparedStatement var10 = var3.prepareStatement("INSERT OR IGNORE INTO fatigue_rule VALUES(1,?,'GeneralInfo_CN.xml/MaxFatigue')")) {
              var10.setInt(1, (int)var8);
              var10.executeUpdate();
            }

            NodeList var30 = read(var2.resolve("Common/Database/VipInfo.xml")).getElementsByTagName("VipInfos");
            if (var30.getLength() != 1) {
              throw new IllegalStateException("Missing VipInfos");
            }

            try (PreparedStatement var11 = var3.prepareStatement("INSERT OR IGNORE INTO vip_fatigue_rule VALUES(?,?,?,'VipInfo.xml/BonusFatigue')")) {
              for (Node var13 = var30.item(0).getFirstChild(); var13 != null; var13 = var13.getNextSibling()) {
                if (var13 instanceof Element) {
                  Element var12 = (Element)var13;
                  if (var12.getTagName().equals("item")) {
                    Element var14 = child(var12, "value");
                    if (var14 != null) {
                      var11.setString(1, required(var14, "VipStepType"));
                      var11.setInt(2, Integer.parseInt(required(var14, "StepLevel")));
                      var11.setInt(3, Integer.parseInt(required(var14, "BonusFatigue")));
                      var11.addBatch();
                    }
                  }
                }
              }

              var11.executeBatch();
            }

            NodeList var31 = read(var2.resolve("Common/Database/DirectPurchaseProductInfo.xml")).getElementsByTagName("AvatarDyeInfos");
            if (var31.getLength() != 1) {
              throw new IllegalStateException("Missing AvatarDyeInfos");
            }

            try (PreparedStatement var32 = var3.prepareStatement(
                "INSERT OR IGNORE INTO dye_point_product VALUES(?,?,'DirectPurchaseProductInfo.xml/AvatarDyeInfos')"
              )) {
              for (Node var34 = var31.item(0).getFirstChild(); var34 != null; var34 = var34.getNextSibling()) {
                if (var34 instanceof Element) {
                  Element var33 = (Element)var34;
                  if (var33.getTagName().equals("item")) {
                    var32.setLong(1, Long.parseLong(required(child(var33, "Info"), "OidProduct")));
                    var32.setInt(2, Integer.parseInt(required(var33, "DyePoint")));
                    var32.addBatch();
                  }
                }
              }

              var32.executeBatch();
            }

            var4.execute("INSERT INTO session_value_import(source) VALUES('China session business values v1')");
          }

          var3.commit();
        } catch (Exception var25) {
          var3.rollback();
          throw var25;
        }
      }
    } catch (Exception var28) {
      throw new IllegalStateException("Migrate session business values failed", var28);
    }
  }

  private static Document read(Path var0) throws Exception {
    DocumentBuilderFactory var1 = DocumentBuilderFactory.newInstance();
    var1.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var1.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    var1.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    return var1.newDocumentBuilder().parse(var0.toFile());
  }

  private static Element child(Element var0, String var1) {
    if (var0 == null) {
      return null;
    } else {
      for (Node var3 = var0.getFirstChild(); var3 != null; var3 = var3.getNextSibling()) {
        if (var3 instanceof Element var2 && var2.getTagName().equals(var1)) {
          return var2;
        }
      }

      return null;
    }
  }

  private static String required(Element var0, String var1) {
    Element var2 = child(var0, var1);
    if (var2 != null && var2.hasAttribute("value")) {
      return var2.getAttribute("value");
    } else {
      throw new IllegalStateException("Missing " + var1);
    }
  }
}
