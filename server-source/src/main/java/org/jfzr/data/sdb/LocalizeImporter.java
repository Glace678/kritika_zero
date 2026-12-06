package org.jfzr.data.sdb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.Map.Entry;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LocalizeImporter {
  private static final Logger log = LoggerFactory.getLogger(LocalizeImporter.class);
  private static final Pattern TEXT_HINT = Pattern.compile(
    "(?i)(name|desc|title|description|tooltip|text|message|lines|content|nickname|word|notice|reason|header|balloon|speech|dialog|label)"
  );
  private static final Set<String> META = Set.of("row_id", "src_file", "_parent_type", "_parent_row_id", "_ordinal");
  public static final String LOCALE_TABLE = "locale_text";
  private final Database db;

  public LocalizeImporter(Database var1) {
    this.db = var1;
  }

  public LocalizeImporter.Report localizeAll() {
    if (!Locale.isLoaded()) {
      log.warn("\u4e2d\u6587\u672c\u5730\u5316\u672a\u8f7d\u5165 \u2014\u2014 \u8df3\u8fc7\u4e2d\u6587\u5bf9\u9f50");
      return new LocalizeImporter.Report(0, 0, 0L, 0);
    } else {
      long var1 = System.currentTimeMillis();
      int[] var3 = new int[]{0, 0};
      long[] var4 = new long[]{0L};
      ArrayList var5 = new ArrayList();

      try (Connection var6 = this.db.open()) {
        this.storeLocaleTable(var6);

        try (
          Statement var7 = var6.createStatement();
          ResultSet var8 = var7.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name");
        ) {
          while (var8.next()) {
            var5.add(var8.getString(1));
          }
        }

        for (String var25 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var5)) {
          try (Connection var9 = this.db.open()) {
            var9.setAutoCommit(false);
            String var10 = this.localizeTable(var9, var25);
            var9.commit();
            if (var10 != null) {
              var3[0]++;
              int var11 = Integer.parseInt(var10.substring(var10.lastIndexOf(35) + 1));
              var3[1] += var11;
              var4[0] += Long.parseLong(var10.substring(0, var10.indexOf(35)));
            }
          } catch (Exception var19) {
            log.debug("\u4e2d\u6587\u5bf9\u9f50 {} \u5931\u8d25: {}", var25, var19.toString());
          }
        }
      } catch (Exception var21) {
        log.error("\u4e2d\u6587\u5bf9\u9f50\u5931\u8d25: {}", var21.toString());
      }

      int var22 = this.localizeStatusDefs();
      LocalizeImporter.Report var24 = new LocalizeImporter.Report(var3[0], var3[1], var4[0] + (long)var22, Locale.size());
      log.info("\u4e2d\u6587\u5bf9\u9f50\u5b8c\u6210\uff1a{}\uff08{} ms\uff09", var24, System.currentTimeMillis() - var1);
      return var24;
    }
  }

  private void storeLocaleTable(Connection var1) throws Exception {
    try (Statement var2 = var1.createStatement()) {
      var2.executeUpdate("CREATE TABLE IF NOT EXISTS locale_text (key TEXT PRIMARY KEY, zh TEXT)");
    }

    var1.setAutoCommit(false);

    try (PreparedStatement var10 = var1.prepareStatement("INSERT INTO locale_text(key, zh) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET zh=excluded.zh")) {
      int var3 = 0;

      for (Entry var5 : Locale.entries().entrySet()) {
        var10.setString(1, (String)var5.getKey());
        var10.setString(2, (String)var5.getValue());
        var10.addBatch();
        if (++var3 % 20000 == 0) {
          var10.executeBatch();
        }
      }

      var10.executeBatch();
    }

    var1.commit();
  }

  private String localizeTable(Connection var1, String var2) throws Exception {
    ArrayList var3 = new ArrayList();

    try (
      Statement var4 = var1.createStatement();
      ResultSet var5 = var4.executeQuery("PRAGMA table_info(" + quote(var2) + ")");
    ) {
      while (var5.next()) {
        var3.add(var5.getString("name"));
      }
    }

    if (var3.isEmpty()) {
      return null;
    } else {
      ArrayList var35 = new ArrayList();
      Iterator var36 = var3.iterator();

      while (true) {
        String var6;
        long var7;
        long var9;
        int var11;
        LinkedHashMap var12;
        while (true) {
          if (!var36.hasNext()) {
            if (var35.isEmpty()) {
              return null;
            }

            int var37 = 0;

            for (LocalizeImporter.Plan var40 : (java.lang.Iterable<LocalizeImporter.Plan>)(java.lang.Iterable<?>)(var35)) {
              String var8 = var40.column() + "_cn";
              if (!var3.contains(var8)) {
                try (Statement var42 = var1.createStatement()) {
                  var42.executeUpdate("ALTER TABLE " + quote(var2) + " ADD COLUMN " + quote(var8) + " TEXT");
                  var37++;
                } catch (Exception var29) {
                  log.debug("\u52a0\u5217 {}.{} \u5931\u8d25: {}", new Object[]{var2, var8, var29.toString()});
                }
              }
            }

            long var39 = 0L;

            for (LocalizeImporter.Plan var43 : (java.lang.Iterable<LocalizeImporter.Plan>)(java.lang.Iterable<?>)(var35)) {
              String var10 = quote(var43.column() + "_cn");
              String var44 = quote(var43.column());
              String var45 = "UPDATE "
                + quote(var2)
                + " SET "
                + var10
                + " = (SELECT m.zh FROM locale_text m WHERE m.key = "
                + quote(var2)
                + "."
                + var44
                + ") WHERE "
                + var44
                + " IN (SELECT key FROM locale_text)";

              try (Statement var47 = var1.createStatement()) {
                var47.executeUpdate(var45);
              }

              if (var43.pipeValues() > 0) {
                this.fillPiped(var1, var43, var10, var44);
              }

              try (
                Statement var48 = var1.createStatement();
                ResultSet var50 = var48.executeQuery("SELECT COUNT(*) FROM " + quote(var2) + " WHERE " + var10 + " IS NOT NULL AND " + var10 + " <> ''");
              ) {
                var39 += var50.next() ? var50.getLong(1) : 0L;
              }
            }

            log.info("  {} : {} \u5217 / {} \u884c", new Object[]{pad(var2), var35.size(), var39});
            return var39 + "#" + var35.size();
          }

          var6 = (String)var36.next();
          if (!META.contains(var6) && !var6.endsWith("_cn") && TEXT_HINT.matcher(var6).find()) {
            var7 = 0L;
            var9 = 0L;
            var11 = 0;
            var12 = new LinkedHashMap();

            try (
              Statement var13 = var1.createStatement();
              ResultSet var14 = var13.executeQuery(
                "SELECT "
                  + quote(var6)
                  + " AS v, COUNT(*) AS n FROM "
                  + quote(var2)
                  + " WHERE "
                  + quote(var6)
                  + " IS NOT NULL AND "
                  + quote(var6)
                  + " <> '' GROUP BY 1"
              );
            ) {
              while (var14.next()) {
                var12.put(var14.getString(1), var14.getLong(2));
              }
              break;
            } catch (Exception var32) {
            }
          }
        }

        for (Entry var49 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var12.entrySet())) {
          var7 += (Long)var49.getValue();
          String var15 = resolve((String)var49.getKey());
          if (var15 != null) {
            var9 += (Long)var49.getValue();
            if (Locale.zh((String)var49.getKey()) == null) {
              var11++;
            }
          }
        }

        if (var9 > 0L) {
          var35.add(new LocalizeImporter.Plan(var2, var6, var7, var9, var11));
        }
      }
    }
  }

  private void fillPiped(Connection var1, LocalizeImporter.Plan var2, String var3, String var4) throws Exception {
    try (
      PreparedStatement var5 = var1.prepareStatement("UPDATE " + quote(var2.table()) + " SET " + var3 + " = ? WHERE " + var4 + " = ? AND " + var3 + " IS NULL");
      Statement var6 = var1.createStatement();
      ResultSet var7 = var6.executeQuery("SELECT " + var4 + " FROM " + quote(var2.table()) + " WHERE " + var4 + " LIKE '%|%' AND " + var4 + " <> '' GROUP BY 1");
    ) {
      int var8 = 0;

      while (var7.next()) {
        String var9 = var7.getString(1);
        if (Locale.zh(var9) == null) {
          String var10 = resolve(var9);
          if (var10 != null) {
            var5.setString(1, var10);
            var5.setString(2, var9);
            var5.addBatch();
            if (++var8 % 2000 == 0) {
              var5.executeBatch();
            }
          }
        }
      }

      var5.executeBatch();
    }
  }

  private int localizeStatusDefs() {
    int var1 = 0;
    String var2 = "UPDATE character_status_def SET cn_name =  (SELECT zh FROM locale_text WHERE key = 'UiAs.Enum.StatusType.StatusType.' || status_key) WHERE (cn_name IS NULL OR cn_name = '') AND EXISTS (SELECT 1 FROM locale_text  WHERE key = 'UiAs.Enum.StatusType.StatusType.' || status_key)";

    try (
      Connection var3 = this.db.open();
      Statement var4 = var3.createStatement();
    ) {
      var1 = var4.executeUpdate(var2);
    } catch (Exception var16) {
      log.warn("\u5c5e\u6027\u4e2d\u6587\u540d\u8865\u9f50\u5931\u8d25: {}", var16.toString());
      return 0;
    }

    try (
      Connection var18 = this.db.open();
      Statement var19 = var18.createStatement();
    ) {
      var1 += this.localizeStatusDefsSnake(var18);
    } catch (Exception var15) {
      log.warn("\u5c5e\u6027\u4e2d\u6587\u540d(SNAKE)\u8865\u9f50\u5931\u8d25: {}", var15.toString());
    }

    if (var1 > 0) {
      log.info("  character_status_def.cn_name : {} \u884c", var1);
    }

    return var1;
  }

  private int localizeStatusDefsSnake(Connection var1) throws Exception {
    int var2 = 0;

    try (
      Statement var3 = var1.createStatement();
      ResultSet var4 = var3.executeQuery("SELECT status_key FROM character_status_def WHERE cn_name IS NULL OR cn_name = ''");
    ) {
      ArrayList var5 = new ArrayList();

      while (var4.next()) {
        var5.add(var4.getString(1));
      }

      try (PreparedStatement var6 = var1.prepareStatement("UPDATE character_status_def SET cn_name = ? WHERE status_key = ?")) {
        int var7 = 0;

        for (String var9 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var5)) {
          String var10 = Locale.zh("UiAs.Enum.StatusType.StatusType." + toSnake(var9));
          if (var10 != null) {
            var6.setString(1, var10);
            var6.setString(2, var9);
            var6.addBatch();
            if (++var7 % 500 == 0) {
              var6.executeBatch();
            }

            var2++;
          }
        }

        var6.executeBatch();
      }
    }

    return var2;
  }

  private static String toSnake(String var0) {
    StringBuilder var1 = new StringBuilder(var0.length() + 4);

    for (int var2 = 0; var2 < var0.length(); var2++) {
      char var3 = var0.charAt(var2);
      if (Character.isUpperCase(var3) && var2 > 0 && Character.isLowerCase(var0.charAt(var2 - 1))) {
        var1.append('_');
      }

      var1.append(Character.toUpperCase(var3));
    }

    return var1.toString();
  }

  private static String resolve(String var0) {
    if (var0 != null && !var0.isEmpty()) {
      String var1 = Locale.zh(var0);
      if (var1 != null) {
        return var1;
      } else if (var0.indexOf(124) < 0) {
        return null;
      } else {
        StringBuilder var2 = null;
        int var3 = 0;

        for (int var4 = 0; var4 <= var0.length(); var4++) {
          if (var4 >= var0.length() || var0.charAt(var4) == '|') {
            String var5 = var0.substring(var3, var4);
            var3 = var4 + 1;
            String var6 = var5.isEmpty() ? "" : Locale.zh(var5);
            if (var6 == null) {
              return null;
            }

            if (var2 == null) {
              var2 = new StringBuilder(var0.length());
            } else {
              var2.append('|');
            }

            var2.append(var6);
          }
        }

        return var2 == null ? null : var2.toString();
      }
    } else {
      return null;
    }
  }

  private static String quote(String var0) {
    return "\"" + var0.replace("\"", "\"\"") + "\"";
  }

  private static String pad(String var0) {
    return var0.length() >= 30 ? var0 : var0 + " ".repeat(30 - var0.length());
  }

  private static record Plan(String table, String column, long rows, long hitRows, int pipeValues) {
  }

  public static record Report(int tables, int columns, long rowsFilled, int localeEntries) {
    @Override
    public String toString() {
      return this.tables
        + " \u8868 / "
        + this.columns
        + " \u5217 / "
        + this.rowsFilled
        + " \u884c\uff08\u672c\u5730\u5316 "
        + this.localeEntries
        + " \u6761\uff09";
    }
  }
}
