package org.jfzr.data.dao;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FrameUidDao {
  private static final Logger log = LoggerFactory.getLogger(FrameUidDao.class);
  private final Database db;

  public FrameUidDao(Database var1) {
    this.db = var1;
  }

  public void ensureSchema() {
    try (
      Connection var1 = this.db.open();
      Statement var2 = var1.createStatement();
    ) {
      var2.executeUpdate(
        "CREATE TABLE IF NOT EXISTS class_frame_uid (class_code TEXT PRIMARY KEY, frame_uid  INTEGER NOT NULL, source     TEXT NOT NULL DEFAULT 'official-frame', note       TEXT)"
      );
    } catch (Exception var9) {
      log.warn("\u5efa class_frame_uid \u5931\u8d25: {}", var9.toString());
    }
  }

  public int frameUidOf(String var1) {
    if (var1 != null && !var1.isBlank()) {
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT frame_uid FROM class_frame_uid WHERE class_code = ? LIMIT 1");
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          if (var4.next()) {
            int var5 = var4.getInt(1);
            return var4.wasNull() ? 0 : var5;
          } else {
            return 0;
          }
        }
      } catch (Exception var13) {
        log.warn("\u67e5 class_frame_uid \u5931\u8d25 {}: {}", var1, var13.toString());
        return 0;
      }
    } else {
      return 0;
    }
  }

  public void put(String var1, int var2, String var3) {
    try (
      Connection var4 = this.db.open();
      PreparedStatement var5 = var4.prepareStatement(
        "INSERT INTO class_frame_uid(class_code, frame_uid, source, note) VALUES(?,?,?,?) ON CONFLICT(class_code) DO UPDATE SET frame_uid=excluded.frame_uid, note=excluded.note"
      );
    ) {
      var5.setString(1, var1);
      var5.setInt(2, var2);
      var5.setString(3, "official-frame");
      var5.setString(4, var3);
      var5.executeUpdate();
    } catch (Exception var12) {
      log.warn("\u5199 class_frame_uid \u5931\u8d25 {}: {}", var1, var12.toString());
    }
  }

  public void ensureDefaultsFromResource(String var1) {
    try {
      try (InputStream var2 = FrameUidDao.class.getResourceAsStream(var1)) {
        if (var2 == null) {
          throw new IllegalStateException("Missing frame UID resource: " + var1);
        }

        String var4;
        try (BufferedReader var3 = new BufferedReader(new InputStreamReader(var2, StandardCharsets.UTF_8))) {
          while ((var4 = var3.readLine()) != null) {
            var4 = var4.trim();
            if (!var4.isEmpty() && !var4.startsWith("#")) {
              String[] var5 = var4.split("\\t", -1);
              if (var5.length >= 2) {
                int var6 = Integer.parseInt(var5[1].trim());
                String var7 = var5.length > 2 ? var5[2].trim() : "resource-config";

                try (
                  Connection var8 = this.db.open();
                  PreparedStatement var9 = var8.prepareStatement("INSERT OR IGNORE INTO class_frame_uid(class_code,frame_uid,source,note) VALUES(?,?,?,?)");
                ) {
                  var9.setString(1, var5[0].trim());
                  var9.setInt(2, var6);
                  var9.setString(3, "official-frame-resource");
                  var9.setString(4, var7);
                  var9.executeUpdate();
                }
              }
            }
          }
        }
      }
    } catch (Exception var20) {
      throw new IllegalStateException("Load frame UID resource failed: " + var1, var20);
    }
  }
}
