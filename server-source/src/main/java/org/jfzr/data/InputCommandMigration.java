package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class InputCommandMigration {
  private static final String LEGACY_SOURCE = "native 00B977A0 + OptionController SetDefaultCommands";
  private static final String SOURCE = "InputCommand.xml normalized defaults";

  private InputCommandMigration() {
  }

  public static List<InputCommandMigration.Binding> read(Path var0) throws Exception {
    DocumentBuilderFactory var1 = DocumentBuilderFactory.newInstance();
    var1.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var1.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    var1.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    Document var2 = var1.newDocumentBuilder().parse(var0.toFile());
    Element var3 = var2.getDocumentElement();
    if (!var3.getTagName().equals("commands")) {
      throw new IllegalArgumentException("Unexpected input command root");
    } else {
      ArrayList var4 = new ArrayList();

      for (Node var6 = var3.getFirstChild(); var6 != null; var6 = var6.getNextSibling()) {
        if (var6 instanceof Element var5 && var5.getTagName().equals("item")) {
          String var7 = var5.getAttribute("id");
          String var8 = null;
          ArrayList var9 = new ArrayList();

          for (Node var11 = var5.getFirstChild(); var11 != null; var11 = var11.getNextSibling()) {
            if (var11 instanceof Element) {
              Element var10 = (Element)var11;
              if (var10.getTagName().equals("defaultKey")) {
                var8 = var10.getAttribute("value");
              }

              if (var10.getTagName().equals("func")) {
                var9.add(var10);
              }
            }
          }

          if (var7.isBlank() || var8 == null) {
            throw new IllegalArgumentException("Incomplete input binding: " + var7);
          }

          String[] var15 = var8.split("\\+", -1);
          if (var15.length > 2) {
            throw new IllegalArgumentException("Unsupported key combination: " + var8);
          }

          for (Element var12 : (java.lang.Iterable<Element>)(java.lang.Iterable<?>)(var9)) {
            String var13 = var12.getAttribute("name");
            String var14 = var12.getAttribute("state");
            if (var13.isBlank() || var14.isBlank()) {
              throw new IllegalArgumentException("Incomplete input function: " + var7);
            }

            var4.add(new InputCommandMigration.Binding(var4.size(), var7, var15[0], var13, var14, "", var15.length == 2 ? var15[1] : ""));
          }
        }
      }

      if (var4.isEmpty()) {
        throw new IllegalArgumentException("No default input commands");
      } else {
        return List.copyOf(var4);
      }
    }
  }

  private static void normalizeMissingCommands(Connection c, String defaults) throws java.sql.SQLException {
    String field = "'$.IC.Commands'";
    String sql = "UPDATE account_protocol_option SET json_value=json_set(json_value," + field + ",json(?)),"
        + "source=?,updated_at=CURRENT_TIMESTAMP WHERE source=? AND CASE WHEN json_valid(json_value) "
        + "THEN json_type(json_value)='object' AND (json_type(json_value,'$.IC') IS NULL "
        + "OR json_type(json_value,'$.IC')='object') AND (json_type(json_value," + field + ") IS NULL "
        + "OR (json_type(json_value," + field + ")='array' AND json_array_length(json_value," + field + ")=0)) ELSE 0 END";
    try (PreparedStatement update = c.prepareStatement(sql)) {
      update.setString(1, defaults);
      update.setString(2, "InputCommand.xml normalized defaults");
      update.setString(3, "native 00B977A0 + OptionController SetDefaultCommands");
      update.executeUpdate();
    }
  }

  public static void apply(Database var0, String var1) {
    try {
      try (
        Connection var2 = var0.open();
        Statement var3 = var2.createStatement();
      ) {
        var2.setAutoCommit(false);

        try {
          var3.execute(
            "CREATE TABLE IF NOT EXISTS input_command_default(ordinal INTEGER PRIMARY KEY,binding_id TEXT NOT NULL,key_name TEXT NOT NULL,command_name TEXT NOT NULL,key_state TEXT NOT NULL,active_state TEXT NOT NULL,with_key TEXT NOT NULL,enabled INTEGER NOT NULL DEFAULT 1,source TEXT NOT NULL)"
          );
          var3.execute(
            "CREATE TABLE IF NOT EXISTS input_command_default_source(source_file TEXT PRIMARY KEY,sha256 TEXT NOT NULL,command_count INTEGER NOT NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
          );

          boolean var4;
          try (ResultSet var5 = var3.executeQuery("SELECT 1 FROM input_command_default_source WHERE source_file='AppleMain/UI2/InputCommand.xml'")) {
            var4 = var5.next();
          }

          if (!var4) {
            Path var24 = Path.of(var1).resolve("AppleMain/UI2/InputCommand.xml");
            List var6 = read(var24);

            try (PreparedStatement var7 = var2.prepareStatement("INSERT OR IGNORE INTO input_command_default VALUES(?,?,?,?,?,?,?,1,?)")) {
              for (InputCommandMigration.Binding var9 : (java.lang.Iterable<InputCommandMigration.Binding>)(java.lang.Iterable<?>)(var6)) {
                var7.setInt(1, var9.ordinal());
                var7.setString(2, var9.id());
                var7.setString(3, var9.key());
                var7.setString(4, var9.name());
                var7.setString(5, var9.state());
                var7.setString(6, var9.activeState());
                var7.setString(7, var9.withKey());
                var7.setString(8, "InputCommand.xml normalized defaults");
                var7.addBatch();
              }

              var7.executeBatch();
            }

            try (PreparedStatement var27 = var2.prepareStatement(
                "INSERT INTO input_command_default_source(source_file,sha256,command_count) VALUES('AppleMain/UI2/InputCommand.xml',?,?)"
              )) {
              var27.setString(1, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(var24))));
              var27.setInt(2, var6.size());
              var27.executeUpdate();
            }
          }

          String var25 = commands(var2);

          normalizeMissingCommands(var2, var25);

          var2.commit();
        } catch (Exception var20) {
          var2.rollback();
          throw var20;
        }
      }
    } catch (Exception var23) {
      throw new IllegalStateException("Input command business migration failed", var23);
    }
  }

  private static String commands(Connection var0) throws SQLException {
    String var4;
    try (
      Statement var1 = var0.createStatement();
      ResultSet var2 = var1.executeQuery(
        "SELECT json_group_array(json_object('activeState',active_state,'key',key_name,'name',command_name,'state',key_state,'withKey',with_key)) FROM (SELECT * FROM input_command_default WHERE enabled=1 ORDER BY ordinal)"
      );
    ) {
      if (!var2.next()) {
        throw new IllegalStateException("Missing input binding defaults");
      }

      String var3 = var2.getString(1);
      if (var3 == null || var3.equals("[]")) {
        throw new IllegalStateException("No enabled input binding defaults");
      }

      var4 = var3;
    }

    return var4;
  }

  public static void ensureAccount(Connection var0, long var1) throws SQLException {
    try (PreparedStatement var3 = var0.prepareStatement(
        "INSERT OR IGNORE INTO account_protocol_option(account_id,json_value,source) VALUES(?,json_object('IC',json_object('Commands',json(?)),'OP',json_array(),'Ver',1),?)"
      )) {
      var3.setLong(1, var1);
      var3.setString(2, commands(var0));
      var3.setString(3, "InputCommand.xml normalized defaults");
      var3.executeUpdate();
    }
  }

  public static record Binding(int ordinal, String id, String key, String name, String state, String activeState, String withKey) {
  }
}
