// 【模块职责】定义各类活动配置的字段顺序和有条件的对象结构。
// 【上游入口与下游输出】EventConfigurationCodec 的既有入口和 XML 读取器共享一个类型登记表。
// 【线程模型与不变量】静态初始化先建私有结构登记表，再按原顺序登记；注册后只查不改。
// 【安全修改指南（供人类与轻量 AI 阅读）】增加字段需核对正常 XML 默认值、输出字节及同一启动顺序。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import static org.jfzr.protocol.EventConfigurationCodec.Field;
import static org.jfzr.protocol.EventConfigurationCodec.Shape;
import static org.jfzr.protocol.EventConfigurationCodec.ValueType;
import static org.jfzr.protocol.EventConfigurationCodec.array;
import static org.jfzr.protocol.EventConfigurationCodec.conditional;
import static org.jfzr.protocol.EventConfigurationCodec.integer;
import static org.jfzr.protocol.EventConfigurationCodec.invalid;
import static org.jfzr.protocol.EventConfigurationCodec.map;
import static org.jfzr.protocol.EventConfigurationCodec.object;
import static org.jfzr.protocol.EventConfigurationCodec.sortedStrings;
import static org.jfzr.protocol.EventConfigurationCodec.vector;

final class EventConfigSchema {
  private EventConfigSchema() {}

  private static final Map<EventConfigurationCodec.ValueType, EventConfigurationCodec.Shape>
      SHAPES = new IdentityHashMap<>();
  private static final EventConfigurationCodec.ValueType INT =
      primitive("int", (packetWriter, inputValue) -> packetWriter.u32(integer(inputValue)));
  static final EventConfigurationCodec.ValueType BOOL =
      primitive(
          "bool",
          (inputPacketWriter, localValue) -> {
            if (localValue instanceof Boolean booleanValue) {
              inputPacketWriter.u8(booleanValue ? 1 : 0);
            } else {
              throw invalid("Boolean");
            }
          });
  private static final EventConfigurationCodec.ValueType FLOAT =
      primitive(
          "float",
          (localPacketWriter, value2) -> {
            if (value2 instanceof Number number && Float.isFinite(number.floatValue())) {
              localPacketWriter.f32(number.floatValue());
              return;
            }

            throw invalid("finite float");
          });
  private static final EventConfigurationCodec.ValueType DOUBLE =
      primitive(
          "double",
          (packetWriter2, value3) -> {
            if (value3 instanceof Number currentNumber
                && Double.isFinite(currentNumber.doubleValue())) {
              packetWriter2.f64(currentNumber.doubleValue());
              return;
            }

            throw invalid("finite double");
          });
  static final EventConfigurationCodec.ValueType STRING =
      primitive(
          "string",
          (packetWriter3, value4) -> {
            if (value4 instanceof String text && text.indexOf(0) < 0) {
              packetWriter3
                  .u32((long) (text.length() + 1))
                  .bytes(text.getBytes(StandardCharsets.UTF_16LE))
                  .u16(0);
              return;
            }

            throw invalid("String");
          });
  private static final EventConfigurationCodec.ValueType INT2 = vector(INT, 2);
  private static final EventConfigurationCodec.ValueType STRINGS = array(STRING);
  private static final EventConfigurationCodec.ValueType STRING_SET = sortedStrings();
  private static final EventConfigurationCodec.ValueType DATE_TIME =
      object(f("Year", INT), f("Month", INT), f("Date", INT), f("Hour", INT), f("Minute", INT));
  private static final EventConfigurationCodec.ValueType TIME =
      conditional(
          "IsValid",
          List.of(
              f("StartTime", object(f("Hour", INT), f("Minute", INT))),
              f("EndTime", object(f("Hour", INT), f("Minute", INT)))),
          List.of());
  private static final EventConfigurationCodec.ValueType KEEP_CONNECTION =
      conditional(
          "IsValid", List.of(f("IsShowTimeGauge", BOOL)), List.of(f("MaxDailyStackSeconds", INT)));
  private static final EventConfigurationCodec.ValueType PARTY =
      object(f("PartyMemberCount", INT2), f("ClassInPartyMember", STRING_SET));
  private static final EventConfigurationCodec.ValueType ACTIVATE =
      object(
          f("Day", STRINGS),
          f("Time", TIME),
          f("Class", STRINGS),
          f("KeepConnection", KEEP_CONNECTION),
          f("PcType", STRING),
          f("PcCafeCrms", STRINGS),
          f("PortalType", STRING),
          f("IsReturnee", BOOL),
          f("IsNewMember", BOOL),
          f("IsPvpEvent", BOOL),
          f("IsFatigueEvent", BOOL),
          f("IsNomineeOnly", BOOL),
          f("RepeatTerm", STRING),
          f("IsFirstCashCharge", BOOL),
          f("IsMembership", BOOL),
          f("Party", PARTY),
          f("WorldIdList", STRINGS),
          f("Account", BOOL));
  private static final EventConfigurationCodec.ValueType REWARD_ITEM =
      object(
          f("Id", STRING),
          f("Count", INT),
          f("PossibilityWeight", FLOAT),
          f("IsGoodItem", BOOL),
          f("RewardDesc", STRING));
  private static final EventConfigurationCodec.ValueType REWARD_BUFF =
      object(f("Id", STRING), f("Level", INT));
  private static final EventConfigurationCodec.ValueType REWARD_BY_LEVEL =
      object(f("LevelRange", INT2), f("OidProduct", INT), f("RewardItems", array(REWARD_ITEM)));
  private static final EventConfigurationCodec.ValueType REWARD_CONDITION =
      object(
          f("AttendCount", INT),
          f("ContinuousAttendCount", INT),
          f("InviteeLevel", INT),
          f("InviteeCount", INT),
          f("IsNewUser", BOOL),
          f("KeepConnectionHour", INT),
          f("KeepConnectionMinute", INT),
          f("PvpTotalMatchCount", INT),
          f("PvpBattlePoint", INT),
          f("SpentFatigue", INT2),
          f("Level", INT),
          f("TierAttackPower", INT));
  private static final EventConfigurationCodec.ValueType REWARD =
      object(
          f("OidProduct", INT),
          f("RewardLevel", INT),
          f("RewardDesc", STRING),
          f("HideReward", BOOL),
          f("RewardCondition", REWARD_CONDITION),
          f("RewardItems", array(REWARD_ITEM)),
          f("RewardBuffs", array(REWARD_BUFF)),
          f("RewardItemsByLevel", array(REWARD_BY_LEVEL)),
          f("RewardKPoint", object(f("KPoint", INT), f("ExpiredDateTime", STRING))),
          f("RewardTitle", STRING),
          f("RewardFatigue", INT));
  private static final EventConfigurationCodec.ValueType MONSTER_CONDITION =
      object(
          f("LevelRange", INT2),
          f("Grades", STRINGS),
          f("MonsterIds", STRINGS),
          f("Races", STRINGS),
          f("Regions", STRINGS),
          f("StageListType", STRING),
          f("Stages", STRINGS));
  private static final EventConfigurationCodec.ValueType ITEM_DROP =
      object(
          f("Type", STRING),
          f("StageList", STRINGS),
          f("DropNothingProbablity", DOUBLE),
          f("ItemList", array(object(f("first", DOUBLE), f("second", STRING)))));
  private static final EventConfigurationCodec.ValueType DROP_TABLE =
      object(f("ItemId", STRING), f("Probability", FLOAT), f("Count", INT));
  private static final EventConfigurationCodec.ValueType INTRUSION =
      object(
          f("EventIntrusionId", STRINGS),
          f("EventIntrusionGroupProbability", DOUBLE),
          f("EventIntrusionGroupList", array(object(f("NpcId", STRING), f("RateValue", FLOAT)))));
  private static final EventConfigurationCodec.ValueType EFFECT =
      object(
          f("Type", STRING),
          f("SenderName", STRING),
          f("Context", STRING),
          f("ExpirePeriod", INT),
          f("MailType", STRING),
          f("Rewards", array(REWARD)),
          f("MonsterCondition", MONSTER_CONDITION),
          f("ItemDropInfos", array(ITEM_DROP)),
          f("DropProbability", FLOAT),
          f("DropTable", array(DROP_TABLE)),
          f("MonsterExp", FLOAT),
          f("StageClearExp", FLOAT),
          f("WeekdayFatigueBonus", INT),
          f("WeekendFatigueBonus", INT),
          f("InfiniteFatigue", INT),
          f("ResurrectionStoneBonus", INT),
          f("StageClearRewardBonusCount", INT),
          f("ItemDropRateBonus", FLOAT),
          f("List", map(STRING, FLOAT)),
          f("TargetActionId", STRING),
          f("NewActionId", STRING),
          f("QuestIdsToEnable", STRINGS),
          f("QuestIdsToDisable", STRINGS),
          f("EnhanceTable", map(INT, FLOAT)),
          f("EnhancePrice", FLOAT),
          f("StageClearList", map(STRING, STRING)),
          f("EventIntrusionInfos", array(INTRUSION)),
          f("DiceSize", INT),
          f("FishingDropRuleName", STRING),
          f("DefaultFishingFeverPoint", INT),
          f("RewardLevelByPlayerLevel", map(INT, INT2)),
          f("SubUrlBase", STRING),
          f("WebEventParms", STRINGS));
  static final EventConfigurationCodec.ValueType EVENT = object(eventFields());
  private static final EventConfigurationCodec.ValueType NOTICE_REPEAT =
      object(
          f("DayOfTheWeek", STRINGS),
          f("StartTime", object(f("Hour", INT), f("Minute", INT))),
          f("EndTime", object(f("Hour", INT), f("Minute", INT))));
  static final EventConfigurationCodec.ValueType NOTICE =
      object(
          f("Id", STRING),
          f("EventNoticeLevel", INT),
          f("Desc", STRING),
          f("DurationSecond", INT),
          f("StartDateTime", STRING),
          f("EndDateTime", STRING),
          f("UIEffect", object(f("EventNoticeType", STRING), f("Id", STRING))),
          f("RepeatCondition", NOTICE_REPEAT));
  private static final EventConfigurationCodec.ValueType POP_REPEAT =
      object(f("Type", STRING), f("StartAt", STRING), f("Duration", INT), f("Day", STRINGS));
  static final EventConfigurationCodec.ValueType POP =
      object(
          f("Id", STRING),
          f(
              "ConditionInfos",
              array(
                  object(
                      f("StartDateTime", STRING),
                      f("EndDateTime", STRING),
                      f("RepeatInfo", POP_REPEAT)))),
          f("StageType", STRING),
          f("IsMainStage", BOOL));
  private static final EventConfigurationCodec.ValueType NPC_REPEAT =
      object(
          f("DayOfWeek", STRINGS),
          f("StartTime", object(f("Hour", INT), f("Minute", INT))),
          f("EndTime", object(f("Hour", INT), f("Minute", INT))));
  static final EventConfigurationCodec.ValueType NPC =
      object(
          f("Id", STRING),
          f("VisibleType", STRING),
          f(
              "ConditionInfos",
              array(
                  object(
                      f("StartDateTime", STRING),
                      f("EndDateTime", STRING),
                      f("RepeatInfo", NPC_REPEAT)))));
  private static final EventConfigurationCodec.ValueType PERIOD_REWARD_ITEM =
      object(f("Id", STRING), f("Count", INT), f("RewardDesc", STRING));
  static final EventConfigurationCodec.ValueType PERIOD = object(periodFields());

  static EventConfigurationCodec.ValueType shape(
      EventConfigurationCodec.ValueType valueType,
      String shapeKey,
      List<EventConfigurationCodec.Field> fieldList,
      EventConfigurationCodec.ValueType inputValueType,
      EventConfigurationCodec.ValueType localValueType,
      int shapeIndex,
      String inputShapeKey,
      List<EventConfigurationCodec.Field> inputFieldList) {
    SHAPES.put(
        valueType,
        new EventConfigurationCodec.Shape(
            shapeKey,
            fieldList,
            inputValueType,
            localValueType,
            shapeIndex,
            inputShapeKey,
            inputFieldList));
    return valueType;
  }

  private static EventConfigurationCodec.ValueType primitive(
      String primitiveKey, EventConfigurationCodec.ValueType valueType) {
    return shape(valueType, primitiveKey, List.of(), null, null, 0, null, List.of());
  }

  static EventConfigurationCodec.Field f(
      String fKey, EventConfigurationCodec.ValueType valueType) {
    return new EventConfigurationCodec.Field(fKey, valueType);
  }

  private static EventConfigurationCodec.Field[] eventFields() {
    ArrayList entries = new ArrayList<>(headerFields());
    entries.addAll(
        List.of(
            f("NeedButtonPress", BOOL),
            f("ShowUI", BOOL),
            f("IsGMEvent", BOOL),
            f("UseSpecialUI", BOOL),
            f("SwfPath", STRING),
            f("OnTimeNotice", BOOL),
            f("IsRecommend", BOOL),
            f("EventBannerShopNpcId", STRING),
            f("EventBannerShopSaleDateDesc", STRING),
            f("JumpCashShopTabType", STRING)));

    for (String text :
        List.of(
            "StartDateTime",
            "EndDateTime",
            "StartDateTimeOption1",
            "EndDateTimeOption1",
            "StartDateTimeOption2",
            "EndDateTimeOption2")) {
      entries.add(f(text, DATE_TIME));
    }

    entries.addAll(
        List.of(
            f("LevelRange", INT2),
            f("Class", STRINGS),
            f("Count", INT),
            f("MaxContinuousCount", INT),
            f("ActivateCondition", ACTIVATE),
            f("Effects", array(EFFECT)),
            f("SchoolAttendanceV2Index", INT)));
    return (EventConfigurationCodec.Field[]) entries.toArray(EventConfigurationCodec.Field[]::new);
  }

  private static List<EventConfigurationCodec.Field> headerFields() {
    ArrayList entries = new ArrayList();
    entries.add(f("Order", INT));

    for (String text :
        List.of(
            "Id",
            "Name",
            "SubName",
            "Desc",
            "SecondDesc",
            "DateDesc",
            "Caution",
            "Image",
            "WebLink",
            "EventType")) {
      entries.add(f(text, STRING));
    }

    return entries;
  }

  private static EventConfigurationCodec.Field[] periodFields() {
    ArrayList entries = new ArrayList<>(headerFields());
    entries.addAll(
        List.of(
            f("ShowUI", BOOL),
            f("SwfPath", STRING),
            f("StartDateTime", DATE_TIME),
            f("EndDateTime", DATE_TIME),
            f("LevelRange", INT2),
            f(
                "ActivateCondition",
                object(
                    f(
                        "PeriodCondition",
                        object(
                            f("Type", STRING),
                            f("NextSequencePeriod", INT),
                            f("Conditions", array(object(f("Classes", STRING_SET)))))))),
            f("Effects", array(object(f("Buffs", map(STRING, INT))))),
            f(
                "Reward",
                object(
                    f("RewardDesc", STRING),
                    f("SenderName", STRING),
                    f("Context", STRING),
                    f("ExpirePeriod", INT),
                    f("MailType", STRING),
                    f("Items", array(PERIOD_REWARD_ITEM)),
                    f("Condition", object(f("PeriodType", STRING), f("NextRewardPeriod", INT)))))));
    return (EventConfigurationCodec.Field[]) entries.toArray(EventConfigurationCodec.Field[]::new);
  }


  static Shape lookup(ValueType type) {
    return SHAPES.get(type);
  }
}
