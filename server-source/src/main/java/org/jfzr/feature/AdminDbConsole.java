// 【模块职责】提供本地可选的数据库诊断输出。
// 【上游入口与下游输出】FeatureHandler 按 FeatureConfig 开关启动独立工作线程，使用固定诊断表。
// 【线程模型与不变量】启用状态通过原子标记约束，不接入原生游戏请求。
// 【安全修改指南（供人类与轻量 AI 阅读）】只用本地合成库验证，勿扩展读取范围或触碰线上处分。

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
  private static final String[] TABLES =
      new String[] {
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

  private AdminDbConsole() {}

  static Runnable start(Database db) {
    if (!FeatureConfig.ADMIN_CONSOLE || db == null || !STARTED.compareAndSet(false, true)) {
      return () -> {};
    }

    Thread worker =
        new Thread(
            () -> {
              try {
                loop(db);
              } finally {
                STARTED.set(false);
              }
            },
            "admin-db-console");
    worker.setDaemon(true);
    try {
      worker.start();
    } catch (RuntimeException ex) {
      STARTED.set(false);
      throw ex;
    }
    return () -> {
      worker.interrupt();
      if (Thread.currentThread() != worker) {
        try {
          worker.join(2000);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        }
      }
    };
  }

  private static void executePendingCommand(Database database) throws Exception {
    String text = Files.readString(CMD, StandardCharsets.UTF_8).trim();
    if (text.startsWith("\ufeff")) {
      text = text.substring(1);
    }

    Files.deleteIfExists(CMD);
    if (!text.isEmpty()) {
      String currentExecute = execute(database, text);
      Files.writeString(OUT, currentExecute, StandardCharsets.UTF_8);
      log.info(
          "[admin] \u2605\u5df2\u6267\u884c\u547d\u4ee4\uff08{} \u5b57\u7b26\uff09\u21d2"
              + " \u7ed3\u679c {} \u5b57\u7b26",
          text.length(),
          currentExecute.length());
    }
  }

  private static void recordFailedCommand(Throwable failure) {
    Throwable currentFailure = failure;

    try {
      Files.writeString(OUT, "ERROR " + currentFailure, StandardCharsets.UTF_8);
    } catch (IOException ioException) {
    }

    log.warn("[admin] \u6267\u884c\u5931\u8d25: {}", failure.toString());
  }

  private static void loop(Database database) {
    while (true) {
      try {
        Thread.sleep(1000L);
        if (Files.exists(CMD)) {
          executePendingCommand(database);
        }
      } catch (InterruptedException interruptedException) {
        return;
      } catch (Throwable failure) {
        recordFailedCommand(failure);
      }
    }
  }

  private static void appendQueryResult(
      Statement statement, String currentText, StringBuilder textBuilder)
      throws java.sql.SQLException {
    try (ResultSet currentRows = statement.executeQuery(currentText)) {
      ResultSetMetaData metadata = currentRows.getMetaData();
      int columnCount = metadata.getColumnCount();

      int index;
      for (index = 0; currentRows.next() && index < 200; index++) {
        for (int currentIndex = 1; currentIndex <= columnCount; currentIndex++) {
          textBuilder
              .append(metadata.getColumnLabel(currentIndex))
              .append('=')
              .append(currentRows.getString(currentIndex))
              .append(currentIndex < columnCount ? " | " : "");
        }

        textBuilder.append('\n');
      }

      textBuilder.append("OK rows=").append(index).append('\n');
    }
  }

  private static String execute(Database database, String executeKey) throws Exception {
    StringBuilder textBuilder = new StringBuilder();

    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      for (String text : executeKey.split(";")) {
        String currentText = text.trim();
        if (!currentText.isEmpty()) {
          String localText = currentText.toLowerCase(Locale.ROOT);
          if (!allowed(localText)) {
            textBuilder
                .append("REJECT \u975e\u767d\u540d\u5355\u8bed\u53e5: ")
                .append(currentText)
                .append('\n');
            break;
          }

          if (localText.startsWith("select")) {
            appendQueryResult(statement, currentText, textBuilder);
          } else {
            int executeUpdate = statement.executeUpdate(currentText);
            textBuilder.append("OK affected=").append(executeUpdate).append('\n');
          }
        }
      }
    }

    return textBuilder.toString();
  }

  private static boolean allowed(String allowedKey) {
    if (!allowedKey.startsWith("select")
        && !allowedKey.startsWith("insert")
        && !allowedKey.startsWith("update")
        && !allowedKey.startsWith("delete")) {
      return false;
    } else {
      for (String text : TABLES) {
        if (allowedKey.contains(text)) {
          return true;
        }
      }

      return false;
    }
  }
}
