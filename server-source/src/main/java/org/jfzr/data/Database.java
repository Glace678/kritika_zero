package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Database {
  private static final Logger log = LoggerFactory.getLogger(Database.class);
  private final String jdbcUrl;
  private final Path file;

  private final org.jfzr.balance.SoloBalance solo;
  public org.jfzr.balance.SoloBalance solo() { return solo; }
  public Database(String var1) { this(var1, org.jfzr.balance.SoloBalance.VANILLA); }
  public Database(String var1, org.jfzr.balance.SoloBalance rules) {
    this.solo = java.util.Objects.requireNonNull(rules);
    try {
      this.file = Path.of(var1).toAbsolutePath();
      Path var2 = this.file.getParent();
      if (var2 != null) {
        Files.createDirectories(var2);
      }

      this.jdbcUrl = "jdbc:sqlite:" + this.file;
      Class.forName("org.sqlite.JDBC");

      try (
        Connection var3 = this.open();
        Statement var4 = var3.createStatement();
      ) {
        var4.execute("PRAGMA journal_mode=WAL");
        var4.execute("PRAGMA synchronous=NORMAL");
        var4.execute("PRAGMA foreign_keys=ON");
      }

      log.info("SQLite \u5c31\u7eea: {}", this.file);
    } catch (Exception var11) {
      throw new IllegalStateException("\u6253\u5f00\u6570\u636e\u5e93\u5931\u8d25: " + var1, var11);
    }
  }

  public Connection open() throws SQLException {
    java.util.Properties options = new java.util.Properties();
    options.setProperty("foreign_keys", "true");
    options.setProperty("busy_timeout", "5000");
    options.setProperty("synchronous", "NORMAL");
    options.setProperty("temp_store", "MEMORY");
    options.setProperty("cache_size", "-4096");
    options.setProperty("mmap_size", "16777216");
    return DriverManager.getConnection(this.jdbcUrl, options);
  }

  public Path file() {
    return this.file;
  }

  public void applySchema() {
    String var1;
    try (InputStream var2 = Database.class.getResourceAsStream("/schema.sql")) {
      if (var2 == null) {
        throw new IllegalStateException("classpath \u4e0a\u627e\u4e0d\u5230 schema.sql");
      }

      var1 = new String(var2.readAllBytes(), StandardCharsets.UTF_8);
    } catch (Exception var13) {
      throw new IllegalStateException("\u8bfb\u53d6 schema.sql \u5931\u8d25", var13);
    }

    try {
      try (
        Connection var14 = this.open();
        Statement var3 = var14.createStatement();
      ) {
        for (String var5 : splitStatements(var1)) {
          var3.execute(var5);
        }

        log.info("schema \u5df2\u5e94\u7528");
      }
    } catch (SQLException var11) {
      throw new IllegalStateException("\u5e94\u7528 schema \u5931\u8d25", var11);
    }
  }

  static List<String> splitStatements(String var0) {
    ArrayList var1 = new ArrayList();
    StringBuilder var2 = new StringBuilder();

    for (String var6 : var0.split("\\R")) {
      String var7 = var6;
      int var8 = var6.indexOf("--");
      if (var8 >= 0) {
        var7 = var6.substring(0, var8);
      }

      if (!var7.isBlank()) {
        var2.append(var7).append('\n');
        if (var7.indexOf(59) >= 0) {
          var1.add(var2.toString().trim());
          var2.setLength(0);
        }
      }
    }

    if (!var2.toString().isBlank()) {
      var1.add(var2.toString().trim());
    }

    return var1;
  }
}
