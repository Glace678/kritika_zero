package org.jfzr.feature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AdminDbConsole {
  private static final Logger log = LoggerFactory.getLogger(AdminDbConsole.class);
  private static final AtomicBoolean STARTED = new AtomicBoolean();
  private static final Path CMD = Paths.get("data", "admin_cmd.txt");
  private static final Path OUT = Paths.get("data", "admin_out.txt");
  private static final String[] TABLES = new String[]{
    "character_inventory",
    "character_cash_storage",
    "cash_product",
    "cash_purchase_log",
    "account",
    "account_vip",
    "feature_state",
    "character_equipment",
    "inventory_tab_map",
    "game_character"
  };

  private AdminDbConsole() {
  }

  static Runnable start(Database db) {
    if (!FeatureConfig.ADMIN_CONSOLE || db == null || !STARTED.compareAndSet(false, true)) return () -> { };
    Thread worker = new Thread(() -> {
      try { loop(db); } finally { STARTED.set(false); }
    }, "admin-db-console");
    worker.setDaemon(true);
    try { worker.start(); }
    catch (RuntimeException ex) { STARTED.set(false); throw ex; }
    return () -> {
      worker.interrupt();
      if (Thread.currentThread() != worker) {
        try { worker.join(2000); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
      }
    };
  }

  private static void loop(Database var0) {
    while (true) {
      try {
        Thread.sleep(1000L);
        if (Files.exists(CMD)) {
          String var6 = Files.readString(CMD, StandardCharsets.UTF_8).trim();
          if (var6.startsWith("\ufeff")) {
            var6 = var6.substring(1);
          }

          Files.deleteIfExists(CMD);
          if (!var6.isEmpty()) {
            String var2 = execute(var0, var6);
            Files.writeString(OUT, var2, StandardCharsets.UTF_8);
            log.info("[admin] \u2605\u5df2\u6267\u884c\u547d\u4ee4\uff08{} \u5b57\u7b26\uff09\u21d2 \u7ed3\u679c {} \u5b57\u7b26", var6.length(), var2.length());
          }
        }
      } catch (InterruptedException var4) {
        return;
      } catch (Throwable var5) {
        Throwable var1 = var5;

        try {
          Files.writeString(OUT, "ERROR " + var1, StandardCharsets.UTF_8);
        } catch (IOException var3) {
        }

        log.warn("[admin] \u6267\u884c\u5931\u8d25: {}", var5.toString());
      }
    }
  }

  private static String execute(Database var0, String var1) throws Exception {
    StringBuilder var2 = new StringBuilder();

    try (
      Connection var3 = var0.open();
      Statement var4 = var3.createStatement();
    ) {
      for (String var8 : var1.split(";")) {
        String var9 = var8.trim();
        if (!var9.isEmpty()) {
          String var10 = var9.toLowerCase(Locale.ROOT);
          if (!allowed(var10)) {
            var2.append("REJECT \u975e\u767d\u540d\u5355\u8bed\u53e5: ").append(var9).append('\n');
            break;
          }

          if (var10.startsWith("select")) {
            try (ResultSet var22 = var4.executeQuery(var9)) {
              ResultSetMetaData var12 = var22.getMetaData();
              int var13 = var12.getColumnCount();

              int var14;
              for (var14 = 0; var22.next() && var14 < 200; var14++) {
                for (int var15 = 1; var15 <= var13; var15++) {
                  var2.append(var12.getColumnLabel(var15)).append('=').append(var22.getString(var15)).append(var15 < var13 ? " | " : "");
                }

                var2.append('\n');
              }

              var2.append("OK rows=").append(var14).append('\n');
            }
          } else {
            int var11 = var4.executeUpdate(var9);
            var2.append("OK affected=").append(var11).append('\n');
          }
        }
      }
    }

    return var2.toString();
  }

  private static boolean allowed(String var0) {
    if (!var0.startsWith("select") && !var0.startsWith("insert") && !var0.startsWith("update") && !var0.startsWith("delete")) {
      return false;
    } else {
      for (String var4 : TABLES) {
        if (var0.contains(var4)) {
          return true;
        }
      }

      return false;
    }
  }
}
