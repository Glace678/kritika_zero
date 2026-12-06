package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class ClassActorStatusMigration {
  private ClassActorStatusMigration() {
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
      ) {
        var3.setAutoCommit(false);

        try {
          var4.execute(
            "CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT NOT NULL,status_key TEXT NOT NULL,status_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(class_id,status_key))"
          );
          var4.execute(
            "CREATE TABLE IF NOT EXISTS class_actor_status_source(source_file TEXT PRIMARY KEY,sha256 TEXT NOT NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
          );
          ArrayList var5 = new ArrayList();

          try (ResultSet var6 = var4.executeQuery("SELECT DISTINCT src_file FROM ClassInfo WHERE src_file IS NOT NULL ORDER BY src_file")) {
            while (var6.next()) {
              var5.add(var6.getString(1));
            }
          }

          for (String var7 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var5)) {
            try (PreparedStatement var8 = var3.prepareStatement("SELECT 1 FROM class_actor_status_source WHERE source_file=?")) {
              var8.setString(1, var7);

              label231:
              try (ResultSet var9 = var8.executeQuery()) {
                if (!var9.next()) {
                  break label231;
                }
                continue;
              }
            }

            Path var42 = var2.resolve(var7).normalize();
            if (!var42.startsWith(var2)) {
              throw new IllegalArgumentException("Invalid class source path");
            }

            NodeList var43 = QuestRulesDao.document(var42).getElementsByTagName("item");

            for (int var10 = 0; var10 < var43.getLength(); var10++) {
              Element var11 = (Element)var43.item(var10);
              if (var11.getAttribute("type").equals("Apple::Sdb::ClassInfo")) {
                QuestRulesDao.Value var12 = QuestRulesDao.read(var11);
                String var13 = var12.value("Id");

                for (Entry var15 : var12.child("DefaultStatus").pairs().entrySet()) {
                  String var16 = "String";

                  try (PreparedStatement var17 = var3.prepareStatement("SELECT status_type FROM role_protocol_status_type WHERE status_key=?")) {
                    var17.setString(1, (String)var15.getKey());

                    try (ResultSet var18 = var17.executeQuery()) {
                      if (var18.next()) {
                        var16 = var18.getString(1);
                      }
                    }
                  }

                  try (PreparedStatement var45 = var3.prepareStatement("INSERT OR IGNORE INTO class_actor_status_default VALUES(?,?,?,?,?)")) {
                    var45.setString(1, var13);
                    var45.setString(2, (String)var15.getKey());
                    var45.setString(3, var16);
                    var45.setString(4, (String)var15.getValue());
                    var45.setString(5, var7 + "/DefaultStatus");
                    var45.executeUpdate();
                  }
                }
              }
            }

            try (PreparedStatement var44 = var3.prepareStatement("INSERT INTO class_actor_status_source(source_file,sha256) VALUES(?,?)")) {
              var44.setString(1, var7);
              var44.setString(2, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(var42))));
              var44.executeUpdate();
            }
          }

          var3.commit();
        } catch (Exception var37) {
          var3.rollback();
          throw var37;
        }
      }
    } catch (Exception var40) {
      throw new IllegalStateException("Import class-specific actor defaults failed", var40);
    }
  }
}
