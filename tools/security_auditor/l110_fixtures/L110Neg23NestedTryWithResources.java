package org.jfzr.l110.fixtures;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.Database;

/** 负样本 23：多资源嵌套调用 try-with-resources 打开连接，不应误报连接未关闭。 */
public final class L110Neg23NestedTryWithResources {
  public long readPanelSnapshot(Path path, Object config, long charId) throws Exception {
    try (var database = Database.readOnlySnapshot(path, config.toString());
        var connection = database.open()) {
      try (PreparedStatement ps =
          connection.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
        ps.setLong(1, charId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }
  }
}
