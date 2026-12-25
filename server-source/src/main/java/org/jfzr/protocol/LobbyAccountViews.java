// 【模块职责】从 SQLite 读取签到、活动、会员、回归和收藏卡等普通大厅展示。
// 【上游入口与下游输出】只服务现有大厅业务；入口仍负责授权、路由与异常边界。
// 【线程模型与不变量】一次调用只持有本次数据库连接，不缓存玩家状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】用隔离玩家和正常数据核对展示值；不要更改游戏数值。

package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.LoginConfigurationDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.VipLoginPatch;

final class LobbyAccountViews {
  private LobbyAccountViews() {}

  private record EventFrame(int opcode, String field, byte[] payload) {}

  static Packet configuration(Database db, int messageIndex) {
    var rows = new LoginConfigurationDao(db).businessRows(messageIndex);
    var frame = switch (messageIndex) {
      case 4 -> new EventFrame(0x6c70, "CompressedSetEventInfos", EventConfigurationCodec.eventInfos(rows));
      case 6 -> new EventFrame(0x8f12, "CompressedPeriodEventInfos",
          EventConfigurationCodec.periodEventInfos(rows));
      case 8 -> new EventFrame(0xd085, "CompressedEventNoticeInfos",
          EventConfigurationCodec.eventNoticeInfos(rows));
      case 10 -> new EventFrame(0x7eae, "CompressedSetPopStageInfos", EventConfigurationCodec.popStageInfos(rows));
      case 11 -> new EventFrame(0xaf4d, "CompressedNpcRenderInfos", EventConfigurationCodec.npcRenderInfos(rows));
      default -> throw new IllegalArgumentException("Unknown configuration message index");
    };
    var compressor = RawLzmaCodec.compressor(new RawLzmaCodec.Properties(3, 0, 2, 16384));
    byte[] body = EventConfigurationCodec.compressedConfiguration(frame.field(), frame.payload(), compressor);
    if (messageIndex == 6) {
      int elapsed = Integer.parseInt(setting(db, "period.event.elapsed.day"));
      body = new PacketWriter().bytes(body).u32(elapsed).toByteArray();
    }
    return new Packet(frame.opcode(), body);
  }

  static ZoneId returneeExpiryZone(Database db, ServerConfig config) {
    if (!db.solo().enabled() || config.frameMode() != ServerConfig.FrameMode.FRAMED
        || !Boolean.getBoolean("jfzr.p14.hideExpiredReturneePanel")) {
      return null;
    }
    return ReturneePanel.explicitZone(System.getProperty("jfzr.p14.returneeExpiryZone"));
  }

  static LoginProtocolCodec.Returnee readReturnee(
      ZoneId returneeExpiryZone, ResultSet currentRows) throws SQLException {
    boolean stored = currentRows.getInt("is_returnee") != 0;
    String expiration = currentRows.getString("return_expiration");
    if (returneeExpiryZone != null) {
      stored = ReturneePanel.visible(stored, expiration, returneeExpiryZone, Instant.now());
    }
    return new LoginProtocolCodec.Returnee(
        stored,
        time(expiration),
        currentRows.getInt("returnee_grade"),
        currentRows.getInt("yesterday_fatigue_used"),
        currentRows.getInt("return_attend_count"),
        currentRows.getInt("returnee_fatigue_seed_grade"),
        currentRows.getInt("leave_days"));
  }

  static LoginProtocolCodec.Vip readVip(
      ResultSet currentRows, FeatureDb.Vip vip, String[] vipRuleFor) throws SQLException {
    return new LoginProtocolCodec.Vip(
        Math.toIntExact(vip.point()),
        currentRows.getInt("vip_old_point"),
        VipLoginPatch.boostExpire(),
        LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
        vipRuleFor[1],
        currentRows.getInt("vip_received") != 0);
  }

  static Map<Integer, LoginProtocolCodec.Attendance> attendance(Database db, long account, String kind) {
    String sql = "SELECT category,attend_time,attend_count,continue_attend_count FROM account_login_attendance"
        + " WHERE account_id=? AND kind=? ORDER BY category";
    var entries = new TreeMap<Integer, LoginProtocolCodec.Attendance>();
    try (Connection connection = db.open(); PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, account);
      query.setString(2, kind);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          entries.put(rows.getInt(1), new LoginProtocolCodec.Attendance(
              time(rows.getString(2)), rows.getInt(3), rows.getInt(4)));
        }
      }
      return entries;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read login attendance", failure);
    }
  }

  static Map<String, LoginProtocolCodec.Card> cards(Database db, long account) {
    String sql = "SELECT card_id,count,level,win_count,draw_count,lose_count FROM account_login_card"
        + " WHERE account_id=? ORDER BY card_id";
    var entries = new TreeMap<String, LoginProtocolCodec.Card>();
    try (Connection connection = db.open(); PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, account);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          entries.put(rows.getString(1), new LoginProtocolCodec.Card(
              rows.getInt(2), rows.getInt(3), rows.getInt(4), rows.getInt(5), rows.getInt(6)));
        }
      }
      return entries;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read login cards", failure);
    }
  }

  static List<LoginProtocolCodec.RedrawCard> redrawCards(Database db, long account) {
    String sql = "SELECT oid_card,card_hash,expiration_time,redraw_count FROM account_login_redraw_card"
        + " WHERE account_id=? ORDER BY oid_card";
    var entries = new ArrayList<LoginProtocolCodec.RedrawCard>();
    try (Connection connection = db.open(); PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, account);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(new LoginProtocolCodec.RedrawCard(
              rows.getLong(1), rows.getInt(2), time(rows.getString(3)), rows.getInt(4)));
        }
      }
      return entries;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read redraw cards", failure);
    }
  }

  static Map<Integer, Integer> fever(Database db, long account) {
    String sql = "SELECT package_id,point FROM account_item_package_fever WHERE account_id=? ORDER BY package_id";
    var points = new TreeMap<Integer, Integer>();
    try (Connection connection = db.open(); PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, account);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          points.put(rows.getInt(1), rows.getInt(2));
        }
      }
      return points;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read package fever", failure);
    }
  }

  static List<String> nominees(Database db, long account) {
    String sql = "SELECT event_id FROM account_event_nominee WHERE account_id=? ORDER BY event_id";
    var events = new ArrayList<String>();
    try (Connection connection = db.open(); PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, account);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          events.add(rows.getString(1));
        }
      }
      return events;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read event nominees", failure);
    }
  }

  static int profileInt(Database db, long profileIntId, String profileIntKey) {
    if (!Set.of("premium_slots", "kirenos_spent_fatigue").contains(profileIntKey)) {
      throw new IllegalArgumentException("Unknown login profile field");
    }
    try (Connection currentConnection = db.open();
        PreparedStatement findAccountLoginProfile =
            currentConnection.prepareStatement(
                "SELECT " + profileIntKey + " FROM account_login_profile WHERE account_id=?"); ) {
      findAccountLoginProfile.setLong(1, profileIntId);

      try (ResultSet currentRows = findAccountLoginProfile.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalStateException("Missing login profile");
        }

        return currentRows.getInt(1);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login profile", sqlFailure);
    }
  }

  static String setting(Database db, String key) {
    String sql = "SELECT value FROM login_protocol_config WHERE key=?";
    try (Connection connection = db.open(); PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, key);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing login config " + key);
        }
        return rows.getString(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read login config", failure);
    }
  }

  static long now() {
    return LoginProtocolCodec.appleMicroseconds(LocalDateTime.now());
  }

  static long time(String timeKey) {
    LocalDateTime localDateTime = FeaturePackets.parseExpire(timeKey);
    return localDateTime == null ? 0L : LoginProtocolCodec.appleMicroseconds(localDateTime);
  }
}
