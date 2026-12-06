package org.jfzr.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.EventConfigurationCodec;
import org.w3c.dom.Element;

public final class LoginConfigurationMigration {
  private LoginConfigurationMigration() {
  }

  public static void apply(Database var0, String var1) {
    try {
      try (Connection var2 = var0.open()) {
        var2.setAutoCommit(false);

        try (Statement var3 = var2.createStatement()) {
          var3.execute(
            "CREATE TABLE IF NOT EXISTS login_configuration_source(message_index INTEGER PRIMARY KEY,source_file TEXT NOT NULL,source_sha256 TEXT NOT NULL,repaired_attribute_count INTEGER NOT NULL,row_count INTEGER NOT NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
          );
          var3.execute(
            "CREATE TABLE IF NOT EXISTS login_configuration_definition(message_index INTEGER NOT NULL,ordinal INTEGER NOT NULL,definition_id TEXT NOT NULL,definition_xml TEXT NOT NULL,PRIMARY KEY(message_index,ordinal))"
          );
          var3.execute(
            "CREATE TABLE IF NOT EXISTS login_configuration_default(field_path TEXT PRIMARY KEY,kind TEXT NOT NULL,value TEXT NOT NULL,evidence TEXT NOT NULL)"
          );
        }

        Map var30 = defaults();

        for (Entry var5 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var30.entrySet())) {
          try (PreparedStatement var6 = var2.prepareStatement(
              "INSERT OR IGNORE INTO login_configuration_default(field_path,kind,value,evidence) VALUES(?,?,?,?)"
            )) {
            var6.setString(1, (String)var5.getKey());
            var6.setString(2, ((LoginConfigurationDao.Default)var5.getValue()).kind());
            var6.setString(3, ((LoginConfigurationDao.Default)var5.getValue()).value());
            var6.setString(4, ((LoginConfigurationDao.Default)var5.getValue()).evidence());
            var6.executeUpdate();
          }
        }

        for (int var32 : List.of(4, 6, 8, 10, 11)) {
          LoginConfigurationSource.Source var33 = LoginConfigurationSource.read(var1, var32);
          boolean var7 = false;

          try (PreparedStatement var8 = var2.prepareStatement("SELECT source_sha256 FROM login_configuration_source WHERE message_index=?")) {
            var8.setInt(1, var32);

            try (ResultSet var9 = var8.executeQuery()) {
              var7 = var9.next() && var33.sha256().equals(var9.getString(1));
            }
          }

          if (!var7) {
            for (Element var39 : var33.records()) {
              EventConfigurationCodec.configurationFromXml(var32, var39, (var1x, var2x) -> LoginConfigurationDao.value(var30, var1x, var2x));
            }

            try (PreparedStatement var36 = var2.prepareStatement("DELETE FROM login_configuration_definition WHERE message_index=?")) {
              var36.setInt(1, var32);
              var36.executeUpdate();
            }

            try (PreparedStatement var37 = var2.prepareStatement(
                "INSERT INTO login_configuration_definition(message_index,ordinal,definition_id,definition_xml) VALUES(?,?,?,?)"
              )) {
              int var40 = 0;

              for (Element var11 : var33.records()) {
                String var12 = QuestRulesDao.read(var11).value("Id");
                if (var12.isBlank()) {
                  throw new IllegalStateException("Configuration Id missing");
                }

                var37.setInt(1, var32);
                var37.setInt(2, var40++);
                var37.setString(3, var12);
                var37.setString(4, QuestRulesDao.xml(var11));
                var37.addBatch();
              }

              var37.executeBatch();
            }

            try (PreparedStatement var38 = var2.prepareStatement(
                "INSERT INTO login_configuration_source(message_index,source_file,source_sha256,repaired_attribute_count,row_count) VALUES(?,?,?,?,?) ON CONFLICT(message_index) DO UPDATE SET source_file=excluded.source_file,source_sha256=excluded.source_sha256,repaired_attribute_count=excluded.repaired_attribute_count,row_count=excluded.row_count,imported_at=CURRENT_TIMESTAMP"
              )) {
              var38.setInt(1, var32);
              var38.setString(2, var33.file());
              var38.setString(3, var33.sha256());
              var38.setInt(4, var33.repairedAttributes());
              var38.setInt(5, var33.records().size());
              var38.executeUpdate();
            }
          }
        }

        var2.commit();
      }
    } catch (Exception var29) {
      throw new IllegalStateException("Current China login configuration import failed", var29);
    }
  }

  private static Map<String, LoginConfigurationDao.Default> defaults() {
    LinkedHashMap var0 = new LinkedHashMap();
    String var1 = "native 014FB830 / 014F49B0 missing-field branches";
    add(
      var0,
      "string",
      "",
      var1,
      "SubName",
      "SecondDesc",
      "DateDesc",
      "EventType",
      "SwfPath",
      "EventBannerShopNpcId",
      "EventBannerShopSaleDateDesc",
      "JumpCashShopTabType"
    );
    add(
      var0,
      "bool",
      "false",
      var1,
      "IsGMEvent",
      "UseSpecialUI",
      "OnTimeNotice",
      "IsRecommend",
      "ActivateCondition.Account",
      "ActivateCondition.IsFatigueEvent",
      "ActivateCondition.IsFirstCashCharge",
      "ActivateCondition.IsMembership",
      "ActivateCondition.IsNewMember",
      "ActivateCondition.IsNomineeOnly",
      "ActivateCondition.IsPvpEvent",
      "ActivateCondition.IsReturnee",
      "ActivateCondition.KeepConnection.IsValid",
      "ActivateCondition.Time.IsValid",
      "IsMainStage"
    );
    add(var0, "int", "0", var1, "MaxContinuousCount", "EndDateTime.Minute");
    add(var0, "int", "-1", var1, "SchoolAttendanceV2Index");
    add(var0, "int", "600", "native 014F49B0 KeepConnection default object", "ActivateCondition.KeepConnection.MaxDailyStackSeconds");
    add(var0, "int2", "-1,-1", "native 014F49B0 Party default object", "ActivateCondition.Party.PartyMemberCount");
    add(var0, "string", "ALL", "native 014F49B0 enum PcType=2; initializer 023573A0", "ActivateCondition.PcType");
    add(var0, "string", "ALL", "native 014F49B0 PortalType=0; initializer 02357180", "ActivateCondition.PortalType");
    add(var0, "string", "NONE", "native 014F49B0 RepeatTerm=0; initializer 02356FB0", "ActivateCondition.RepeatTerm");

    for (String var3 : List.of("StartDateTimeOption1", "EndDateTimeOption1", "StartDateTimeOption2", "EndDateTimeOption2")) {
      for (String var5 : List.of("Year", "Month", "Date", "Hour", "Minute")) {
        add(var0, "int", "-1", "native 014FB830 optional DateTimeInfo default -1", var3 + "." + var5);
      }
    }

    String var6 = "native 014FA580 explicit missing-field branches and empty nested defaults";
    add(
      var0,
      "string",
      "",
      var6,
      "Effects[].SenderName",
      "Effects[].Context",
      "Effects[].FishingDropRuleName",
      "Effects[].NewActionId",
      "Effects[].SubUrlBase",
      "Effects[].TargetActionId"
    );
    add(
      var0,
      "int",
      "0",
      var6,
      "Effects[].ExpirePeriod",
      "Effects[].InfiniteFatigue",
      "Effects[].ResurrectionStoneBonus",
      "Effects[].StageClearRewardBonusCount",
      "Effects[].WeekdayFatigueBonus",
      "Effects[].WeekendFatigueBonus"
    );
    add(
      var0,
      "float",
      "0",
      var6,
      "Effects[].DropProbability",
      "Effects[].EnhancePrice",
      "Effects[].ItemDropRateBonus",
      "Effects[].MonsterExp",
      "Effects[].StageClearExp"
    );
    add(var0, "int", "-1", var6, "Effects[].DefaultFishingFeverPoint");
    add(var0, "int", "6", var6, "Effects[].DiceSize");
    add(var0, "string", "EVENT", "native 014FA580 MailType=1; enum initializer02356E90", "Effects[].MailType");
    add(var0, "string", "", "native 014F9A40 absent Reward object MailType=0; 004888C0 fallback empty string", "Reward.MailType");
    add(var0, "string", "EVENT", "native 014F52A0 existing Reward missing MailType defaults enum1", "Reward.MailTypeWhenRewardExists");
    add(var0, "int2", "0,0", "native 014FA580 MonsterCondition zero-initialized default", "Effects[].MonsterCondition.LevelRange");
    add(var0, "string", "ADD", "native 014FA580 MonsterCondition StageListType=0; initializer023570D0", "Effects[].MonsterCondition.StageListType");
    String var7 = "native 014F83F0 RewardInfo optional-default branches";
    add(
      var0,
      "bool",
      "false",
      var7,
      "Effects[].Rewards[].HideReward",
      "Effects[].Rewards[].RewardCondition.IsNewUser",
      "Effects[].Rewards[].RewardItems[].IsGoodItem"
    );
    add(var0, "int", "0", var7, "Effects[].Rewards[].OidProduct", "Effects[].Rewards[].RewardFatigue", "Effects[].Rewards[].RewardKPoint.KPoint");
    add(var0, "int", "1", var7, "Effects[].Rewards[].RewardLevel");
    add(var0, "string", "", var7, "Effects[].Rewards[].RewardDesc", "Effects[].Rewards[].RewardItems[].RewardDesc", "Effects[].Rewards[].RewardTitle");
    add(var0, "float", "1", "native 014EFE60 PossibilityWeight=0x3F800000", "Effects[].Rewards[].RewardItems[].PossibilityWeight");
    add(
      var0,
      "string",
      "1900-01-01T00:00:00",
      "native 014F83F0 default RewardKPoint DateTime ctor(1900,1,1,0,0,0)",
      "Effects[].Rewards[].RewardKPoint.ExpiredDateTime"
    );
    add(var0, "int2", "-1,-1", "native 014F83F0 RewardCondition default SpentFatigue", "Effects[].Rewards[].RewardCondition.SpentFatigue");

    for (String var9 : List.of(
      "AttendCount",
      "ContinuousAttendCount",
      "InviteeCount",
      "InviteeLevel",
      "KeepConnectionHour",
      "KeepConnectionMinute",
      "Level",
      "PvpBattlePoint",
      "PvpTotalMatchCount",
      "TierAttackPower"
    )) {
      add(var0, "int", "0", "native 014F83F0 zero RewardCondition default", "Effects[].Rewards[].RewardCondition." + var9);
    }

    add(var0, "string", "", "native 014F9A40 PeriodEventReward default", "Reward.Context", "Reward.RewardDesc", "Reward.SenderName");
    add(var0, "int", "0", "native 014F9A40 PeriodEventReward default", "Reward.ExpirePeriod");
    add(var0, "string", "DAY", "native 014F9A40/014F52A0 Condition PeriodType=1; initializer02356FB0", "Reward.Condition.PeriodType");
    add(var0, "int", "1", "native 014F9A40/014F52A0 default NextRewardPeriod", "Reward.Condition.NextRewardPeriod");
    add(
      var0,
      "int",
      "-1",
      "native 014FCF30 RepeatCondition TimeInfo defaults -1",
      "RepeatCondition.EndTime.Hour",
      "RepeatCondition.EndTime.Minute",
      "RepeatCondition.StartTime.Hour",
      "RepeatCondition.StartTime.Minute"
    );
    return var0;
  }

  private static void add(Map<String, LoginConfigurationDao.Default> var0, String var1, String var2, String var3, String... var4) {
    for (String var8 : var4) {
      var0.put(var8, new LoginConfigurationDao.Default(var1, var2, var3));
    }
  }
}
