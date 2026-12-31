// 【模块职责】从已有目录生成频道人数、属性与等级分段等展示数据。
// 【上游入口与下游输出】只服务现有大厅业务；入口仍负责授权、路由与异常边界。
// 【线程模型与不变量】一次调用只持有本次数据库连接，不缓存玩家状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】用隔离玩家和正常数据核对展示值；不要更改游戏数值。

package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.IntSupplier;
import org.jfzr.data.Database;

final class LobbyChannelViews {
  private LobbyChannelViews() {}

  static Packet channelList(Database db, IntSupplier onlinePlayers) {
    var entries = new ArrayList<LoginProtocolCodec.Channel>();
    LinkedHashMap<String, LoginProtocolCodec.ChannelProperty> channelPropertyByKey =
        new LinkedHashMap<>();

    try (Connection currentConnection = db.open();
        Statement currentStatement = currentConnection.createStatement();
        ResultSet currentRows =
            currentStatement.executeQuery("SELECT * FROM login_channel ORDER BY number"); ) {
      int asInt = onlinePlayers.getAsInt();

      while (currentRows.next()) {
        String propertyId = currentRows.getString("property_id");
        channelPropertyByKey.computeIfAbsent(propertyId, selectedProperty -> channelProperty(db, selectedProperty));
        entries.add(
            new LoginProtocolCodec.Channel(
                currentRows.getInt("number"),
                currentRows.getString("id"),
                currentRows.getString("title"),
                currentRows.getInt("enabled") != 0,
                currentRows.getInt("capacity"),
                asInt,
                currentRows.getInt("min_pvp_point"),
                currentRows.getInt("max_pvp_point"),
                propertyId,
                new LoginProtocolCodec.Int2(
                    currentRows.getInt("crowded_low"), currentRows.getInt("crowded_high"))));
      }

      if (entries.isEmpty()) {
        throw new IllegalStateException("No configured login channels");
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read channels", sqlFailure);
    }

    return new Packet(
        32267, LoginProtocolCodec.channelList(entries, List.copyOf(channelPropertyByKey.values())));
  }

  static LoginProtocolCodec.ChannelProperty channelProperty(Database db, String key) {
    String sql = "SELECT * FROM ChannelProperty WHERE Id=? ORDER BY row_id LIMIT 1";
    try (Connection connection = db.open();
        PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, key);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing ChannelProperty " + key);
        }
        List<LoginProtocolCodec.Int2> ranges = parseLevelRanges(text(rows.getString("LevelRanges")));
        String regionIds = text(rows.getString("RegionIds"));
        return new LoginProtocolCodec.ChannelProperty(
            key,
            ranges,
            regionIds.isBlank() ? List.of() : List.of(regionIds.split("\\|")),
            Float.parseFloat(text(rows.getString("XpFactor"))),
            text(rows.getString("SwitchingVillageId")),
            number(rows.getString("EnterLevel")));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read channel property", failure);
    }
  }

  static List<LoginProtocolCodec.Int2> parseLevelRanges(String levelRanges) {
    var ranges = new ArrayList<LoginProtocolCodec.Int2>();
    for (String value : levelRanges.split("\\|")) {
      if (value.isBlank()) {
        continue;
      }
      String[] parts = value.replace("(", "").replace(")", "").split(",");
      if (parts.length != 2) {
        throw new IllegalArgumentException("Invalid channel level range " + value);
      }
      ranges.add(new LoginProtocolCodec.Int2(
          Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())));
    }
    return ranges;
  }

  static String text(String textKey) {
    return textKey == null ? "" : textKey;
  }

  static int number(String numberKey) {
    return numberKey != null && !numberKey.isBlank() ? Integer.parseInt(numberKey) : 0;
  }
}
