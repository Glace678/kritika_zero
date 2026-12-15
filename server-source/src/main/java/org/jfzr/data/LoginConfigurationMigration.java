/*
 * 【模块职责】同步中国区登录 XML 和字段默认值。
 * 【上游入口与下游输出】GameplayMigration 通过 LoginConfigurationSource 按消息索引写定义和来源。
 * 【线程模型与不变量】定义与来源哈希在单事务，摘要一致不重写。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证缺 Id、换源及重跑，不把导入当客户端已经接收。
 */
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
  private LoginConfigurationMigration() {}

  public static void apply(Database database, String applyKey) {
    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);

      try (Statement statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS login_configuration_source(message_index INTEGER PRIMARY"
                + " KEY,source_file TEXT NOT NULL,source_sha256 TEXT NOT"
                + " NULL,repaired_attribute_count INTEGER NOT NULL,row_count INTEGER NOT"
                + " NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS login_configuration_definition(message_index INTEGER NOT"
                + " NULL,ordinal INTEGER NOT NULL,definition_id TEXT NOT NULL,definition_xml TEXT"
                + " NOT NULL,PRIMARY KEY(message_index,ordinal))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS login_configuration_default(field_path TEXT PRIMARY"
                + " KEY,kind TEXT NOT NULL,value TEXT NOT NULL,evidence TEXT NOT NULL)");
      }

      Map lookup = defaults();

      for (Entry entry : (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (lookup.entrySet())) {
        try (PreparedStatement insertLoginConfigurationDefault =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO login_configuration_default(field_path,kind,value,evidence)"
                    + " VALUES(?,?,?,?)")) {
          insertLoginConfigurationDefault.setString(1, (String) entry.getKey());
          insertLoginConfigurationDefault.setString(
              2, ((LoginConfigurationDao.Default) entry.getValue()).kind());
          insertLoginConfigurationDefault.setString(
              3, ((LoginConfigurationDao.Default) entry.getValue()).value());
          insertLoginConfigurationDefault.setString(
              4, ((LoginConfigurationDao.Default) entry.getValue()).evidence());
          insertLoginConfigurationDefault.executeUpdate();
        }
      }

      for (int number : List.of(4, 6, 8, 10, 11)) {
        refreshLoginDefinitions(connection, applyKey, lookup, number);
      }

      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Current China login configuration import failed", failure);
    }
  }

  private static Map<String, LoginConfigurationDao.Default> defaults() {
    LinkedHashMap orderedLookup = new LinkedHashMap();
    addEventHeaderDefaults(orderedLookup);
    addEventDateDefaults(orderedLookup);
    addEventEffectDefaults(orderedLookup);
    addEffectRewardDefaults(orderedLookup);
    addPeriodAndConditionDefaults(orderedLookup);
    return orderedLookup;
  }

  private static void add(
      Map<String, LoginConfigurationDao.Default> defaultByKey,
      String addKey,
      String inputAddKey,
      String localAddKey,
      String... parts) {
    for (String text : parts) {
      defaultByKey.put(text, new LoginConfigurationDao.Default(addKey, inputAddKey, localAddKey));
    }
  }

  private static void refreshLoginDefinitions(
      Connection connection, String applyKey, Map lookup, int number) throws Exception {
    LoginConfigurationSource.Source source = LoginConfigurationSource.read(applyKey, number);
    boolean enabled = false;

    try (PreparedStatement findLoginConfigurationSource =
        connection.prepareStatement(
            "SELECT source_sha256 FROM login_configuration_source WHERE message_index=?")) {
      findLoginConfigurationSource.setInt(1, number);

      try (ResultSet rows = findLoginConfigurationSource.executeQuery()) {
        enabled = rows.next() && source.sha256().equals(rows.getString(1));
      }
    }

    if (!enabled) {
      for (Element element : source.records()) {
        EventConfigurationCodec.configurationFromXml(
            number,
            element,
            (inputApplyKey, localApplyKey) ->
                LoginConfigurationDao.value(lookup, inputApplyKey, localApplyKey));
      }

      try (PreparedStatement deleteLoginConfigurationDefinition =
          connection.prepareStatement(
              "DELETE FROM login_configuration_definition WHERE message_index=?")) {
        deleteLoginConfigurationDefinition.setInt(1, number);
        deleteLoginConfigurationDefinition.executeUpdate();
      }

      insertOrderedLoginRecords(connection, source, number);

      try (PreparedStatement insertLoginConfigurationSource =
          connection.prepareStatement(
              "INSERT INTO"
                  + (" login_configuration_source(message_index,source_file,source_sha256,rep"
                      + "aired_attribute_count,row_count)")
                  + " VALUES(?,?,?,?,?) ON CONFLICT(message_index) DO UPDATE SET"
                  + (" source_file=excluded.source_file,source_sha256=excluded.source_sha256,"
                      + "repaired_attribute_count=excluded.repaired_attribute_count,row_count=ex"
                      + "cluded.row_count,imported_at=CURRENT_TIMESTAMP"))) {
        insertLoginConfigurationSource.setInt(1, number);
        insertLoginConfigurationSource.setString(2, source.file());
        insertLoginConfigurationSource.setString(3, source.sha256());
        insertLoginConfigurationSource.setInt(4, source.repairedAttributes());
        insertLoginConfigurationSource.setInt(5, source.records().size());
        insertLoginConfigurationSource.executeUpdate();
      }
    }
  }

  private static void insertOrderedLoginRecords(
      Connection connection, LoginConfigurationSource.Source source, int number) throws Exception {
    try (PreparedStatement insertLoginConfigurationDefinition =
        connection.prepareStatement(
            "INSERT INTO"
                + " login_configuration_definition(message_index,ordinal,definition_id,definition_xml)"
                + " VALUES(?,?,?,?)")) {
      int currentNumber = 0;

      for (Element currentElement : source.records()) {
        String currentValue = QuestRulesDao.read(currentElement).value("Id");
        if (currentValue.isBlank()) {
          throw new IllegalStateException("Configuration Id missing");
        }

        insertLoginConfigurationDefinition.setInt(1, number);
        insertLoginConfigurationDefinition.setInt(2, currentNumber++);
        insertLoginConfigurationDefinition.setString(3, currentValue);
        insertLoginConfigurationDefinition.setString(4, QuestRulesDao.xml(currentElement));
        insertLoginConfigurationDefinition.addBatch();
      }

      insertLoginConfigurationDefinition.executeBatch();
    }
  }

  private static void addEventHeaderDefaults(
      Map<String, LoginConfigurationDao.Default> orderedLookup) {
    String text = "native 014FB830 / 014F49B0 missing-field branches";
    add(
        orderedLookup,
        "string",
        "",
        text,
        "SubName",
        "SecondDesc",
        "DateDesc",
        "EventType",
        "SwfPath",
        "EventBannerShopNpcId",
        "EventBannerShopSaleDateDesc",
        "JumpCashShopTabType");
    add(
        orderedLookup,
        "bool",
        "false",
        text,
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
        "IsMainStage");
    add(orderedLookup, "int", "0", text, "MaxContinuousCount", "EndDateTime.Minute");
    add(orderedLookup, "int", "-1", text, "SchoolAttendanceV2Index");
    addEventActivationDefaults(orderedLookup);
  }

  private static void addEventActivationDefaults(
      Map<String, LoginConfigurationDao.Default> orderedLookup) {
    add(
        orderedLookup,
        "int",
        "600",
        "native 014F49B0 KeepConnection default object",
        "ActivateCondition.KeepConnection.MaxDailyStackSeconds");
    add(
        orderedLookup,
        "int2",
        "-1,-1",
        "native 014F49B0 Party default object",
        "ActivateCondition.Party.PartyMemberCount");
    add(
        orderedLookup,
        "string",
        "ALL",
        "native 014F49B0 enum PcType=2; initializer 023573A0",
        "ActivateCondition.PcType");
    add(
        orderedLookup,
        "string",
        "ALL",
        "native 014F49B0 PortalType=0; initializer 02357180",
        "ActivateCondition.PortalType");
    add(
        orderedLookup,
        "string",
        "NONE",
        "native 014F49B0 RepeatTerm=0; initializer 02356FB0",
        "ActivateCondition.RepeatTerm");
  }

  private static void addEventDateDefaults(
      Map<String, LoginConfigurationDao.Default> orderedLookup) {
    for (String currentText :
        List.of(
            "StartDateTimeOption1",
            "EndDateTimeOption1",
            "StartDateTimeOption2",
            "EndDateTimeOption2")) {
      for (String localText : List.of("Year", "Month", "Date", "Hour", "Minute")) {
        add(
            orderedLookup,
            "int",
            "-1",
            "native 014FB830 optional DateTimeInfo default -1",
            currentText + "." + localText);
      }
    }
  }

  private static void addEventEffectDefaults(
      Map<String, LoginConfigurationDao.Default> orderedLookup) {
    String text2 = "native 014FA580 explicit missing-field branches and empty nested defaults";
    add(
        orderedLookup,
        "string",
        "",
        text2,
        "Effects[].SenderName",
        "Effects[].Context",
        "Effects[].FishingDropRuleName",
        "Effects[].NewActionId",
        "Effects[].SubUrlBase",
        "Effects[].TargetActionId");
    add(
        orderedLookup,
        "int",
        "0",
        text2,
        "Effects[].ExpirePeriod",
        "Effects[].InfiniteFatigue",
        "Effects[].ResurrectionStoneBonus",
        "Effects[].StageClearRewardBonusCount",
        "Effects[].WeekdayFatigueBonus",
        "Effects[].WeekendFatigueBonus");
    add(
        orderedLookup,
        "float",
        "0",
        text2,
        "Effects[].DropProbability",
        "Effects[].EnhancePrice",
        "Effects[].ItemDropRateBonus",
        "Effects[].MonsterExp",
        "Effects[].StageClearExp");
    add(orderedLookup, "int", "-1", text2, "Effects[].DefaultFishingFeverPoint");
    add(orderedLookup, "int", "6", text2, "Effects[].DiceSize");
    addMailAndMonsterEffectDefaults(orderedLookup);
  }

  private static void addMailAndMonsterEffectDefaults(
      Map<String, LoginConfigurationDao.Default> orderedLookup) {
    add(
        orderedLookup,
        "string",
        "EVENT",
        "native 014FA580 MailType=1; enum initializer02356E90",
        "Effects[].MailType");
    add(
        orderedLookup,
        "string",
        "",
        "native 014F9A40 absent Reward object MailType=0; 004888C0 fallback empty string",
        "Reward.MailType");
    add(
        orderedLookup,
        "string",
        "EVENT",
        "native 014F52A0 existing Reward missing MailType defaults enum1",
        "Reward.MailTypeWhenRewardExists");
    add(
        orderedLookup,
        "int2",
        "0,0",
        "native 014FA580 MonsterCondition zero-initialized default",
        "Effects[].MonsterCondition.LevelRange");
    add(
        orderedLookup,
        "string",
        "ADD",
        "native 014FA580 MonsterCondition StageListType=0; initializer023570D0",
        "Effects[].MonsterCondition.StageListType");
  }

  private static void addEffectRewardDefaults(
      Map<String, LoginConfigurationDao.Default> orderedLookup) {
    String text3 = "native 014F83F0 RewardInfo optional-default branches";
    add(
        orderedLookup,
        "bool",
        "false",
        text3,
        "Effects[].Rewards[].HideReward",
        "Effects[].Rewards[].RewardCondition.IsNewUser",
        "Effects[].Rewards[].RewardItems[].IsGoodItem");
    add(
        orderedLookup,
        "int",
        "0",
        text3,
        "Effects[].Rewards[].OidProduct",
        "Effects[].Rewards[].RewardFatigue",
        "Effects[].Rewards[].RewardKPoint.KPoint");
    add(orderedLookup, "int", "1", text3, "Effects[].Rewards[].RewardLevel");
    add(
        orderedLookup,
        "string",
        "",
        text3,
        "Effects[].Rewards[].RewardDesc",
        "Effects[].Rewards[].RewardItems[].RewardDesc",
        "Effects[].Rewards[].RewardTitle");
    add(
        orderedLookup,
        "float",
        "1",
        "native 014EFE60 PossibilityWeight=0x3F800000",
        "Effects[].Rewards[].RewardItems[].PossibilityWeight");
    add(
        orderedLookup,
        "string",
        "1900-01-01T00:00:00",
        "native 014F83F0 default RewardKPoint DateTime ctor(1900,1,1,0,0,0)",
        "Effects[].Rewards[].RewardKPoint.ExpiredDateTime");
    add(
        orderedLookup,
        "int2",
        "-1,-1",
        "native 014F83F0 RewardCondition default SpentFatigue",
        "Effects[].Rewards[].RewardCondition.SpentFatigue");
  }

  private static void addPeriodAndConditionDefaults(
      Map<String, LoginConfigurationDao.Default> orderedLookup) {
    for (String text4 :
        List.of(
            "AttendCount",
            "ContinuousAttendCount",
            "InviteeCount",
            "InviteeLevel",
            "KeepConnectionHour",
            "KeepConnectionMinute",
            "Level",
            "PvpBattlePoint",
            "PvpTotalMatchCount",
            "TierAttackPower")) {
      add(
          orderedLookup,
          "int",
          "0",
          "native 014F83F0 zero RewardCondition default",
          "Effects[].Rewards[].RewardCondition." + text4);
    }

    add(
        orderedLookup,
        "string",
        "",
        "native 014F9A40 PeriodEventReward default",
        "Reward.Context",
        "Reward.RewardDesc",
        "Reward.SenderName");
    add(
        orderedLookup,
        "int",
        "0",
        "native 014F9A40 PeriodEventReward default",
        "Reward.ExpirePeriod");
    add(
        orderedLookup,
        "string",
        "DAY",
        "native 014F9A40/014F52A0 Condition PeriodType=1; initializer02356FB0",
        "Reward.Condition.PeriodType");
    add(
        orderedLookup,
        "int",
        "1",
        "native 014F9A40/014F52A0 default NextRewardPeriod",
        "Reward.Condition.NextRewardPeriod");
    add(
        orderedLookup,
        "int",
        "-1",
        "native 014FCF30 RepeatCondition TimeInfo defaults -1",
        "RepeatCondition.EndTime.Hour",
        "RepeatCondition.EndTime.Minute",
        "RepeatCondition.StartTime.Hour",
        "RepeatCondition.StartTime.Minute");
  }
}
