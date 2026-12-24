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

  static Packet configuration(Database db, int configurationIndex) {
    List entries = new LoginConfigurationDao(db).businessRows(configurationIndex);

    byte[] currentPayload =
        switch (configurationIndex) {
          case 4 -> EventConfigurationCodec.eventInfos(entries);
          default -> throw new IllegalArgumentException("Unknown configuration message index");
          case 6 -> EventConfigurationCodec.periodEventInfos(entries);
          case 8 -> EventConfigurationCodec.eventNoticeInfos(entries);
          case 10 -> EventConfigurationCodec.popStageInfos(entries);
          case 11 -> EventConfigurationCodec.npcRenderInfos(entries);
        };

    String currentText =
        switch (configurationIndex) {
          case 4 -> "CompressedSetEventInfos";
          default -> throw new IllegalArgumentException();
          case 6 -> "CompressedPeriodEventInfos";
          case 8 -> "CompressedEventNoticeInfos";
          case 10 -> "CompressedSetPopStageInfos";
          case 11 -> "CompressedNpcRenderInfos";
        };
    byte[] compressedConfiguration =
        EventConfigurationCodec.compressedConfiguration(
            currentText,
            currentPayload,
            RawLzmaCodec.compressor(new RawLzmaCodec.Properties(3, 0, 2, 16384)));
    if (configurationIndex == 6) {
      compressedConfiguration =
          new PacketWriter()
              .bytes(compressedConfiguration)
              .u32((long) Integer.parseInt(setting(db, "period.event.elapsed.day")))
              .toByteArray();
    }
    char character =
        switch (configurationIndex) {
          case 4 -> '\u6c70';
          default -> throw new IllegalArgumentException();
          case 6 -> '\u8f12';
          case 8 -> '\ud085';
          case 10 -> '\u7eae';
          case 11 -> '\uaf4d';
        };
    return new Packet(character, compressedConfiguration);
  }

  static ZoneId returneeExpiryZone(Database db, ServerConfig config) {
    if (!db.solo().enabled() || config.frameMode() != ServerConfig.FrameMode.FRAMED
        || !Boolean.getBoolean("jfzr.p14.hideExpiredReturneePanel")) {
      return null;
    }
    return ReturneePanel.explicitZone(System.getProperty("jfzr.p14.returneeExpiryZone"));
  }

  static LoginProtocolCodec.Returnee readReturnee(ZoneId returneeExpiryZone, ResultSet currentRows) throws SQLException {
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

  static Map<Integer, LoginProtocolCodec.Attendance> attendance(Database db,
      long attendanceId, String attendanceKey) {
    TreeMap sortedLookup = new TreeMap();

    try {
      try (Connection currentConnection = db.open();
          PreparedStatement findAccountLoginAttendance =
              currentConnection.prepareStatement(
                  "SELECT category,attend_time,attend_count,continue_attend_count FROM account_login_attendance WHERE account_id=? AND kind=? ORDER BY category"); ) {
        findAccountLoginAttendance.setLong(1, attendanceId);
        findAccountLoginAttendance.setString(2, attendanceKey);

        try (ResultSet currentRows = findAccountLoginAttendance.executeQuery()) {
          while (currentRows.next()) {
            sortedLookup.put(
                currentRows.getInt(1),
                new LoginProtocolCodec.Attendance(
                    time(currentRows.getString(2)), currentRows.getInt(3), currentRows.getInt(4)));
          }
        }
      }

      return sortedLookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login attendance", sqlFailure);
    }
  }

  static Map<String, LoginProtocolCodec.Card> cards(Database db, long cardsId) {
    TreeMap sortedLookup = new TreeMap();

    try {
      try (Connection currentConnection = db.open();
          PreparedStatement findAccountLoginCard =
              currentConnection.prepareStatement(
                  "SELECT card_id,count,level,win_count,draw_count,lose_count FROM account_login_card WHERE account_id=? ORDER BY card_id"); ) {
        findAccountLoginCard.setLong(1, cardsId);

        try (ResultSet currentRows = findAccountLoginCard.executeQuery()) {
          while (currentRows.next()) {
            sortedLookup.put(
                currentRows.getString(1),
                new LoginProtocolCodec.Card(
                    currentRows.getInt(2),
                    currentRows.getInt(3),
                    currentRows.getInt(4),
                    currentRows.getInt(5),
                    currentRows.getInt(6)));
          }
        }
      }

      return sortedLookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login cards", sqlFailure);
    }
  }

  static List<LoginProtocolCodec.RedrawCard> redrawCards(Database db, long redrawCardsId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection currentConnection = db.open();
          PreparedStatement findAccountLoginRedrawCard =
              currentConnection.prepareStatement(
                  "SELECT oid_card,card_hash,expiration_time,redraw_count FROM account_login_redraw_card WHERE account_id=? ORDER BY oid_card"); ) {
        findAccountLoginRedrawCard.setLong(1, redrawCardsId);

        try (ResultSet currentRows = findAccountLoginRedrawCard.executeQuery()) {
          while (currentRows.next()) {
            entries.add(
                new LoginProtocolCodec.RedrawCard(
                    currentRows.getLong(1),
                    currentRows.getInt(2),
                    time(currentRows.getString(3)),
                    currentRows.getInt(4)));
          }
        }
      }

      return entries;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read redraw cards", sqlFailure);
    }
  }

  static Map<Integer, Integer> fever(Database db, long feverId) {
    TreeMap sortedLookup = new TreeMap();

    try {
      try (Connection currentConnection = db.open();
          PreparedStatement findAccountItemPackageFever =
              currentConnection.prepareStatement(
                  "SELECT package_id,point FROM account_item_package_fever WHERE account_id=? ORDER BY package_id"); ) {
        findAccountItemPackageFever.setLong(1, feverId);

        try (ResultSet currentRows = findAccountItemPackageFever.executeQuery()) {
          while (currentRows.next()) {
            sortedLookup.put(currentRows.getInt(1), currentRows.getInt(2));
          }
        }
      }

      return sortedLookup;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read package fever", sqlFailure);
    }
  }

  static List<String> nominees(Database db, long nomineesId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection currentConnection = db.open();
          PreparedStatement findAccountEventNominee =
              currentConnection.prepareStatement(
                  "SELECT event_id FROM account_event_nominee WHERE account_id=? ORDER BY event_id"); ) {
        findAccountEventNominee.setLong(1, nomineesId);

        try (ResultSet currentRows = findAccountEventNominee.executeQuery()) {
          while (currentRows.next()) {
            entries.add(currentRows.getString(1));
          }
        }
      }

      return entries;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read event nominees", sqlFailure);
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

  static String setting(Database db, String settingKey) {
    try {
      String currentText;
      try (Connection currentConnection = db.open();
          PreparedStatement findLoginProtocolConfig =
              currentConnection.prepareStatement(
                  "SELECT value FROM login_protocol_config WHERE key=?"); ) {
        findLoginProtocolConfig.setString(1, settingKey);

        try (ResultSet currentRows = findLoginProtocolConfig.executeQuery()) {
          if (!currentRows.next()) {
            throw new IllegalStateException("Missing login config " + settingKey);
          }

          currentText = currentRows.getString(1);
        }
      }

      return currentText;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read login config", sqlFailure);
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
