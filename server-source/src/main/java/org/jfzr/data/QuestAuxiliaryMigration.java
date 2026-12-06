package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class QuestAuxiliaryMigration {
  private QuestAuxiliaryMigration() {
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
        InputStream var5 = QuestAuxiliaryMigration.class.getResourceAsStream("/quest_auxiliary_defaults.sql");
      ) {
        if (var5 == null) {
          throw new IllegalStateException("Missing quest auxiliary schema");
        }

        var3.setAutoCommit(false);

        try {
          for (String var7 : Database.splitStatements(new String(var5.readAllBytes(), StandardCharsets.UTF_8))) {
            var4.execute(var7);
          }

          boolean var26;
          try (ResultSet var27 = var4.executeQuery("SELECT 1 FROM gameplay_import_state WHERE source='quest-title-v1'")) {
            var26 = var27.next();
          }

          if (!var26) {
            byte[] var28 = Files.readAllBytes(var2.resolve("Title/TitleInfo_CN.xml"));
            boolean var8 = var28.length > 1 && (var28[0] & 255) == 255 && (var28[1] & 255) == 254;
            String var9 = new String(var28, var8 ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
            if (var9.startsWith("\ufeff")) {
              var9 = var9.substring(1);
            }

            NodeList var10 = QuestRulesDao.documentText(var9).getElementsByTagName("item");

            try (PreparedStatement var11 = var3.prepareStatement("INSERT OR IGNORE INTO quest_title_definition VALUES(?,?,'Title/TitleInfo_CN.xml')")) {
              for (int var12 = 0; var12 < var10.getLength(); var12++) {
                Element var13 = (Element)var10.item(var12);
                if (var13.getAttribute("type").equals("Apple::Sdb::TitleInfo")) {
                  var11.setString(1, QuestRulesDao.read(var13).value("Id"));
                  var11.setString(2, QuestRulesDao.xml(var13));
                  var11.addBatch();
                }
              }

              var11.executeBatch();
            }

            var4.execute("INSERT INTO gameplay_import_state VALUES('quest-title-v1','Complete CN title definition trees for quest rewards')");
          }

          var3.commit();
        } catch (Exception var21) {
          var3.rollback();
          throw var21;
        }
      }
    } catch (Exception var25) {
      throw new IllegalStateException("Migrate quest auxiliary rewards failed", var25);
    }
  }
}
