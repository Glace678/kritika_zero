package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class ProgressionMigration {
  private ProgressionMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource").normalize();

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
        InputStream var5 = ProgressionMigration.class.getResourceAsStream("/progression_defaults.sql");
      ) {
        if (var5 == null) {
          throw new IllegalStateException("Missing progression schema");
        }

        var3.setAutoCommit(false);

        try {
          for (String var7 : Database.splitStatements(new String(var5.readAllBytes(), StandardCharsets.UTF_8))) {
            var4.execute(var7);
          }

          DocumentBuilderFactory var28 = DocumentBuilderFactory.newInstance();
          var28.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
          var28.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
          var28.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "");
          Document var29 = var28.newDocumentBuilder().parse(var2.resolve("Common/Database/ExpTable.xml").toFile());
          Element var8 = (Element)var29.getElementsByTagName("ExpTable").item(0);
          if (var8 == null) {
            throw new IllegalStateException("Missing ordinary ExpTable");
          }

          int var9 = 0;

          try (PreparedStatement var10 = var3.prepareStatement("INSERT OR IGNORE INTO character_exp_curve VALUES(?,?,?)")) {
            for (Node var11 = var8.getFirstChild(); var11 != null; var11 = var11.getNextSibling()) {
              if (var11 instanceof Element) {
                Element var12 = (Element)var11;
                if (var12.getTagName().equals("item")) {
                  long var13 = Long.parseLong(var12.getAttribute("value"));
                  if (var13 <= 0L) {
                    throw new IllegalArgumentException("Invalid experience curve");
                  }

                  var10.setInt(1, ++var9);
                  var10.setLong(2, var13);
                  var10.setString(3, "ExpTable.xml#ExpTable[" + (var9 - 1) + "]");
                  var10.addBatch();
                }
              }
            }

            var10.executeBatch();
          }

          if (var9 == 0) {
            throw new IllegalStateException("Empty experience curve");
          }

          Document var30 = var28.newDocumentBuilder().parse(var2.resolve("Common/Database/GeneralInfo_CN.xml").toFile());
          Element var31 = (Element)var30.getElementsByTagName("MaxLevel").item(0);
          if (var31 == null) {
            throw new IllegalStateException("Missing configured maximum level");
          }

          int var32 = Integer.parseInt(var31.getAttribute("value"));
          if (var32 < 1 || var32 > var9) {
            throw new IllegalStateException("Maximum level outside ordinary curve");
          }

          try (PreparedStatement var33 = var3.prepareStatement("INSERT OR IGNORE INTO gameplay_setting(key,value,source) VALUES(?,?,?)")) {
            var33.setString(1, "progression.max_level");
            var33.setString(2, Integer.toString(var32));
            var33.setString(3, "GeneralInfo_CN.xml#MaxLevel");
            var33.executeUpdate();
          }

          var3.commit();
        } catch (Exception var23) {
          var3.rollback();
          throw var23;
        }
      }
    } catch (Exception var27) {
      throw new IllegalStateException("Import ordinary experience curve failed", var27);
    }
  }
}
