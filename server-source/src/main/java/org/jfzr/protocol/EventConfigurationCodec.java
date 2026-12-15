/*
 * 【模块职责】组装登录时下发的活动、弹出关卡和 NPC 渲染配置。
 * 【上游入口与下游输出】LoginBusinessFrames 依据业务帧索引调用 eventInfos、popStageInfos 等编码。
 * 【线程模型与不变量】只处理本次目录快照；列表尺寸和压缩属性应匹配内容，不启动活动。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整配置布局后跑 Phase4LocalChecks 与 zenith_native_journey.py。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Map.Entry;
import org.jfzr.feature.FeaturePackets;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class EventConfigurationCodec {
  private static final Map<EventConfigurationCodec.ValueType, EventConfigurationCodec.Shape>
      SHAPES = new IdentityHashMap<>();
  private static final EventConfigurationCodec.ValueType INT =
      primitive("int", (packetWriter, inputValue) -> packetWriter.u32(integer(inputValue)));
  private static final EventConfigurationCodec.ValueType BOOL =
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
  private static final EventConfigurationCodec.ValueType STRING =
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
  private static final EventConfigurationCodec.ValueType EVENT = object(eventFields());
  private static final EventConfigurationCodec.ValueType NOTICE_REPEAT =
      object(
          f("DayOfTheWeek", STRINGS),
          f("StartTime", object(f("Hour", INT), f("Minute", INT))),
          f("EndTime", object(f("Hour", INT), f("Minute", INT))));
  private static final EventConfigurationCodec.ValueType NOTICE =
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
  private static final EventConfigurationCodec.ValueType POP =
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
  private static final EventConfigurationCodec.ValueType NPC =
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
  private static final EventConfigurationCodec.ValueType PERIOD = object(periodFields());

  private EventConfigurationCodec() {}

  private static EventConfigurationCodec.ValueType shape(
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

  private static EventConfigurationCodec.Field f(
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

  public static byte[] eventInfos(List<? extends Map<String, ?>> entries) {
    return encodeArray(EVENT, entries);
  }

  public static byte[] periodEventInfos(List<? extends Map<String, ?>> entries) {
    return encodeArray(PERIOD, entries);
  }

  public static byte[] eventNoticeInfos(List<? extends Map<String, ?>> entries) {
    return encodeArray(NOTICE, entries);
  }

  public static byte[] popStageInfos(List<? extends Map<String, ?>> entries) {
    return encodeArray(POP, entries);
  }

  public static byte[] npcRenderInfos(List<? extends Map<String, ?>> entries) {
    return encodeArray(NPC, entries);
  }

  public static Map<String, Object> configurationFromXml(
      int configurationFromXmlIndex,
      Element element,
      EventConfigurationCodec.XmlDefaults xmlDefaults) {
    EventConfigurationCodec.ValueType valueType =
        switch (configurationFromXmlIndex) {
          case 4 -> EVENT;
          default -> throw invalid("configuration index");
          case 6 -> PERIOD;
          case 8 -> NOTICE;
          case 10 -> POP;
          case 11 -> NPC;
        };
    EventConfigurationCodec.XmlDefaults currentXmlDefaults =
        (inputKey, configurationFromXmlKey) ->
            configurationFromXmlIndex == 6
                    && inputKey.equals("Reward.MailType")
                    && child(element, "Reward") != null
                ? xmlDefaults.missing("Reward.MailTypeWhenRewardExists", configurationFromXmlKey)
                : xmlDefaults.missing(inputKey, configurationFromXmlKey);
    Map lookup = (Map) fromXml(valueType, element, "", currentXmlDefaults);
    if (configurationFromXmlIndex == 8) {
      normalizeDate(lookup, "StartDateTime");
      normalizeDate(lookup, "EndDateTime");
    }

    normalizeNestedDateTimes(lookup);
    return lookup;
  }

  private static void normalizeDate(Map<String, Object> lookup, String normalizeDateKey) {
    if (lookup.get(normalizeDateKey) instanceof String text) {
      LocalDateTime localDateTime = FeaturePackets.parseExpire(text);
      if (localDateTime == null) {
        throw invalid("parsable DateTime");
      } else {
        lookup.put(
            normalizeDateKey,
            localDateTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")));
      }
    } else {
      throw invalid("date string");
    }
  }

  private static void normalizeNestedDateTimes(Object inputValue) {
    if (inputValue instanceof Map lookup) {
      if (lookup.containsKey("ExpiredDateTime")) {
        normalizeDate(lookup, "ExpiredDateTime");
      }

      for (Object currentValue : lookup.values()) {
        normalizeNestedDateTimes(currentValue);
      }
    } else if (inputValue instanceof Collection) {
      for (Object localValue : (Collection) inputValue) {
        normalizeNestedDateTimes(localValue);
      }
    }
  }

  private static Object fromXml(
      ValueType valueType, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    Shape currentShape = SHAPES.get(valueType);
    if (currentShape == null) {
      throw invalid("registered XML shape");
    }
    String currentKind = currentShape.kind();
    return switch (currentKind) {
      case "object", "conditional" ->
          readXmlObject(currentShape, currentKind, element, fromXmlKey, xmlDefaults);
      case "array", "set" ->
          readXmlCollection(currentShape, currentKind, element, fromXmlKey, xmlDefaults);
      case "map" -> readXmlMap(currentShape, element, fromXmlKey, xmlDefaults);
      case "vector" -> readXmlVector(currentShape, element, fromXmlKey, xmlDefaults);
      default -> readXmlScalar(currentKind, element, fromXmlKey, xmlDefaults);
    };
  }

  private static Object readXmlObject(
      Shape currentShape,
      String currentKind,
      Element element,
      String fromXmlKey,
      XmlDefaults xmlDefaults) {
    LinkedHashMap orderedLookup = new LinkedHashMap();
    if (currentKind.equals("conditional")) {
      boolean currentFromXml =
          (Boolean)
              fromXml(
                  BOOL,
                  child(element, currentShape.flag()),
                  join(fromXmlKey, currentShape.flag()),
                  xmlDefaults);
      orderedLookup.put(currentShape.flag(), Boolean.valueOf(currentFromXml));
      if (currentFromXml) {
        for (EventConfigurationCodec.Field currentField : currentShape.conditionalFields()) {
          orderedLookup.put(
              currentField.name(),
              fromXml(
                  currentField.type(),
                  child(element, currentField.name()),
                  join(fromXmlKey, currentField.name()),
                  xmlDefaults));
        }
      }
    }

    for (EventConfigurationCodec.Field localField : currentShape.fields()) {
      orderedLookup.put(
          localField.name(),
          fromXml(
              localField.type(),
              child(element, localField.name()),
              join(fromXmlKey, localField.name()),
              xmlDefaults));
    }

    return orderedLookup;
  }

  private static Object readXmlCollection(
      Shape currentShape,
      String currentKind,
      Element element,
      String fromXmlKey,
      XmlDefaults xmlDefaults) {
    ArrayList entries = new ArrayList();

    for (Element currentElement : children(element)) {
      entries.add(fromXml(currentShape.value(), currentElement, fromXmlKey + "[]", xmlDefaults));
    }

    if (!currentKind.equals("set")) {
      return entries;
    } else {
      TreeSet sortedMembers = new TreeSet();

      for (Object currentValue : entries) {
        sortedMembers.add((String) currentValue);
      }

      return new ArrayList(sortedMembers);
    }
  }

  private static Object readXmlMap(
      Shape currentShape, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    LinkedHashMap currentOrderedLookup = new LinkedHashMap();

    for (Element localElement : children(element)) {
      Element element2 = child(localElement, "key");
      Element element3 = child(localElement, "value");
      if (element2 == null || element3 == null) {
        throw invalid("XML map pair at " + fromXmlKey);
      }

      Object localFromXml =
          fromXml(currentShape.key(), element2, fromXmlKey + "[].key", xmlDefaults);
      Object fromXml2 =
          fromXml(currentShape.value(), element3, fromXmlKey + "[].value", xmlDefaults);
      if (currentOrderedLookup.put(localFromXml, fromXml2) != null) {
        throw invalid("unique XML map key at " + fromXmlKey);
      }
    }

    return currentOrderedLookup;
  }

  private static Object readXmlVector(
      Shape currentShape, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    if (element == null || !element.hasAttribute("value")) {
      return xmlDefaults.missing(fromXmlKey, "int2");
    }
    String text = element.getAttribute("value").trim();
    if (!text.startsWith("(") || !text.endsWith(")")) {
      throw invalid("XML int2");
    }
    String[] parts = text.substring(1, text.length() - 1).split(",");
    if (parts.length != currentShape.size()) {
      throw invalid("XML vector dimension");
    }
    List<Long> entries = new ArrayList<>();
    for (String part : parts) {
      entries.add(Long.parseLong(part.trim()));
    }
    return entries;
  }

  private static Object readXmlScalar(
      String currentKind, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    if (element == null
        || !element.hasAttribute("value")
        || (!currentKind.equals("string") && element.getAttribute("value").isBlank())) {
      return xmlDefaults.missing(fromXmlKey, currentKind);
    }
    String attribute = element.getAttribute("value");

    return switch (currentKind) {
      case "string" -> attribute;
      case "int" -> Long.parseLong(attribute);
      case "float", "double" -> Double.parseDouble(attribute);
      case "bool" -> {
        if (!Set.of("true", "false", "0", "1").contains(attribute)) {
          throw invalid("XML bool");
        }

        yield attribute.equals("true") || attribute.equals("1");
      }
      default -> throw invalid("known XML scalar");
    };
  }

  private static String join(String joinKey, String inputJoinKey) {
    return joinKey.isEmpty() ? inputJoinKey : joinKey + "." + inputJoinKey;
  }

  private static Element child(Element element, String inputKey) {
    if (element == null) {
      return null;
    }
    Element match = namedChild(element, inputKey);
    if (match != null || !element.getAttribute("type").equals("pair")) {
      return match;
    }
    String alias =
        switch (inputKey) {
          case "first" -> "key";
          case "second" -> "value";
          default -> null;
        };
    return alias == null ? null : namedChild(element, alias);
  }

  private static Element namedChild(Element element, String tagName) {
    for (Element currentElement : children(element)) {
      if (currentElement.getTagName().equals(tagName)) {
        return currentElement;
      }
    }
    return null;
  }

  private static List<Element> children(Element element) {
    ArrayList entries = new ArrayList();
    if (element != null) {
      for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element currentElement) {
          entries.add(currentElement);
        }
      }
    }

    return entries;
  }

  public static byte[] compressedConfiguration(
      String compressedConfigurationKey,
      byte[] payload,
      EventConfigurationCodec.RawLzmaCompressor rawLzmaCompressor) {
    if (!Set.of(
            "CompressedSetEventInfos",
            "CompressedPeriodEventInfos",
            "CompressedEventNoticeInfos",
            "CompressedSetPopStageInfos",
            "CompressedNpcRenderInfos")
        .contains(compressedConfigurationKey)) {
      throw invalid("known compressed configuration field");
    } else {
      EventConfigurationCodec.LzmaBlock lzmaBlock =
          Objects.<EventConfigurationCodec.RawLzmaCompressor>requireNonNull(rawLzmaCompressor)
              .compress((byte[]) payload.clone());
      PacketWriter packetWriter = new PacketWriter();
      packetWriter
          .fieldTag(compressedConfigurationKey)
          .u16(39913)
          .fieldTag("Buffer")
          .u16(14652)
          .u32((long) lzmaBlock.data.length)
          .bytes(lzmaBlock.data)
          .u32((long) lzmaBlock.data.length)
          .u32((long) payload.length)
          .bytes(lzmaBlock.properties);
      return packetWriter.toByteArray();
    }
  }

  private static byte[] encodeArray(EventConfigurationCodec.ValueType valueType, List<?> entries) {
    PacketWriter packetWriter = new PacketWriter();
    array(valueType).write(packetWriter, entries);
    return packetWriter.toByteArray();
  }

  private static EventConfigurationCodec.ValueType object(
      EventConfigurationCodec.Field... fieldArray) {
    return shape(
        (packetWriter, inputValue) -> {
          Map lookup = values(inputValue);
          checkFields(lookup, Arrays.asList(fieldArray));

          for (EventConfigurationCodec.Field currentField : fieldArray) {
            currentField.type().write(packetWriter, lookup.get(currentField.name()));
          }
        },
        "object",
        Arrays.asList(fieldArray),
        null,
        null,
        0,
        null,
        List.of());
  }

  private static EventConfigurationCodec.ValueType conditional(
      String conditionalKey,
      List<EventConfigurationCodec.Field> fieldList,
      List<EventConfigurationCodec.Field> inputFieldList) {
    return shape(
        (packetWriter, inputValue) -> {
          Map lookup = values(inputValue);
          Object currentValue = lookup.get(conditionalKey);
          if (currentValue instanceof Boolean booleanValue) {
            ArrayList entries = new ArrayList();
            entries.add(f(conditionalKey, BOOL));
            if (booleanValue) {
              entries.addAll(fieldList);
            }

            entries.addAll(inputFieldList);
            checkFields(lookup, entries);
            BOOL.write(packetWriter, currentValue);
            if (booleanValue) {
              for (EventConfigurationCodec.Field currentField : fieldList) {
                currentField.type().write(packetWriter, lookup.get(currentField.name()));
              }
            }

            for (EventConfigurationCodec.Field localField : inputFieldList) {
              localField.type().write(packetWriter, lookup.get(localField.name()));
            }
          } else {
            throw invalid(conditionalKey);
          }
        },
        "conditional",
        inputFieldList,
        null,
        null,
        0,
        conditionalKey,
        fieldList);
  }

  private static EventConfigurationCodec.ValueType array(
      EventConfigurationCodec.ValueType valueType) {
    return shape(
        (packetWriter, inputValue) -> {
          if (!(inputValue instanceof List entries)) {
            throw invalid("List");
          } else {
            packetWriter.u32((long) entries.size());

            for (Object currentValue : entries) {
              valueType.write(packetWriter, currentValue);
            }
          }
        },
        "array",
        List.of(),
        null,
        valueType,
        0,
        null,
        List.of());
  }

  private static EventConfigurationCodec.ValueType sortedStrings() {
    return shape(
        (packetWriter, inputValue) -> {
          if (!(inputValue instanceof Collection currentValues)) {
            throw invalid("string set");
          } else {
            TreeSet sortedMembers = new TreeSet();

            for (Object currentValue : currentValues) {
              if (!(currentValue instanceof String text)) {
                throw invalid("string set");
              }

              sortedMembers.add(text);
            }

            packetWriter.u32((long) sortedMembers.size());

            for (String currentText :
                (java.lang.Iterable<String>) (java.lang.Iterable<?>) (sortedMembers)) {
              STRING.write(packetWriter, currentText);
            }
          }
        },
        "set",
        List.of(),
        null,
        STRING,
        0,
        null,
        List.of());
  }

  private static EventConfigurationCodec.ValueType vector(
      EventConfigurationCodec.ValueType valueType, int vectorIndex) {
    return shape(
        (packetWriter, inputValue) -> {
          if (inputValue instanceof List entries && entries.size() == vectorIndex) {
            for (Object currentValue : entries) {
              valueType.write(packetWriter, currentValue);
            }

            return;
          }

          throw invalid("vector dimension " + vectorIndex);
        },
        "vector",
        List.of(),
        null,
        valueType,
        vectorIndex,
        null,
        List.of());
  }

  private static EventConfigurationCodec.ValueType map(
      EventConfigurationCodec.ValueType valueType,
      EventConfigurationCodec.ValueType inputValueType) {
    return shape(
        (packetWriter, inputValue) -> {
          if (!(inputValue instanceof Map lookup)) {
            throw invalid("Map");
          } else {
            TreeMap sortedLookup = new TreeMap();
            sortedLookup.putAll(lookup);
            packetWriter.u32((long) sortedLookup.size());

            for (Entry entry :
                (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (sortedLookup.entrySet())) {
              valueType.write(packetWriter, entry.getKey());
              inputValueType.write(packetWriter, entry.getValue());
            }
          }
        },
        "map",
        List.of(),
        valueType,
        inputValueType,
        0,
        null,
        List.of());
  }

  private static Map<String, ?> values(Object inputValue) {
    if (inputValue instanceof Map lookup) {
      for (Object currentValue : lookup.keySet()) {
        if (!(currentValue instanceof String)) {
          throw invalid("String field name");
        }
      }

      return lookup;
    } else {
      throw invalid("object fields");
    }
  }

  private static void checkFields(
      Map<String, ?> lookup, Collection<EventConfigurationCodec.Field> inputValues) {
    HashSet members = new HashSet();

    for (EventConfigurationCodec.Field currentField : inputValues) {
      members.add(currentField.name());
    }

    if (!members.equals(lookup.keySet())) {
      throw new IllegalArgumentException(
          "Fields differ from native schema: expected=" + members + ", actual=" + lookup.keySet());
    }
  }

  private static long integer(Object inputValue) {
    if (!(inputValue instanceof Byte)
        && !(inputValue instanceof Short)
        && !(inputValue instanceof Integer)
        && !(inputValue instanceof Long)) {
      throw invalid("integer");
    } else {
      long identifier = ((Number) inputValue).longValue();
      if (identifier >= -2147483648L && identifier <= 4294967295L) {
        return identifier;
      } else {
        throw invalid("32-bit integer");
      }
    }
  }

  private static IllegalArgumentException invalid(String invalidKey) {
    return new IllegalArgumentException("Native configuration requires " + invalidKey);
  }

  private static record Field(String name, EventConfigurationCodec.ValueType type) {}

  public static record LzmaBlock(byte[] data, byte[] properties) {
    public LzmaBlock(byte[] data, byte[] properties) {
      data = (byte[]) data.clone();
      properties = (byte[]) properties.clone();
      if (properties.length != 5) {
        throw EventConfigurationCodec.invalid("five LZMA properties");
      } else {
        this.data = data;
        this.properties = properties;
      }
    }

    public byte[] data() {
      return (byte[]) this.data.clone();
    }

    public byte[] properties() {
      return (byte[]) this.properties.clone();
    }
  }

  @FunctionalInterface
  public interface RawLzmaCompressor {
    EventConfigurationCodec.LzmaBlock compress(byte[] payload);
  }

  private static record Shape(
      String kind,
      List<EventConfigurationCodec.Field> fields,
      EventConfigurationCodec.ValueType key,
      EventConfigurationCodec.ValueType value,
      int size,
      String flag,
      List<EventConfigurationCodec.Field> conditionalFields) {}

  @FunctionalInterface
  private interface ValueType {
    void write(PacketWriter packetWriter, Object inputValue);
  }

  @FunctionalInterface
  public interface XmlDefaults {
    Object missing(String missingKey, String inputMissingKey);
  }
}
