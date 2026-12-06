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
  private static final Map<EventConfigurationCodec.ValueType, EventConfigurationCodec.Shape> SHAPES = new IdentityHashMap<>();
  private static final EventConfigurationCodec.ValueType INT = primitive("int", (var0, var1) -> var0.u32(integer(var1)));
  private static final EventConfigurationCodec.ValueType BOOL = primitive("bool", (var0, var1) -> {
    if (var1 instanceof Boolean var2) {
      var0.u8(var2 ? 1 : 0);
    } else {
      throw invalid("Boolean");
    }
  });
  private static final EventConfigurationCodec.ValueType FLOAT = primitive("float", (var0, var1) -> {
    if (var1 instanceof Number var2 && Float.isFinite(var2.floatValue())) {
      var0.f32(var2.floatValue());
      return;
    }

    throw invalid("finite float");
  });
  private static final EventConfigurationCodec.ValueType DOUBLE = primitive("double", (var0, var1) -> {
    if (var1 instanceof Number var2 && Double.isFinite(var2.doubleValue())) {
      var0.f64(var2.doubleValue());
      return;
    }

    throw invalid("finite double");
  });
  private static final EventConfigurationCodec.ValueType STRING = primitive("string", (var0, var1) -> {
    if (var1 instanceof String var2 && var2.indexOf(0) < 0) {
      var0.u32((long)(var2.length() + 1)).bytes(var2.getBytes(StandardCharsets.UTF_16LE)).u16(0);
      return;
    }

    throw invalid("String");
  });
  private static final EventConfigurationCodec.ValueType INT2 = vector(INT, 2);
  private static final EventConfigurationCodec.ValueType STRINGS = array(STRING);
  private static final EventConfigurationCodec.ValueType STRING_SET = sortedStrings();
  private static final EventConfigurationCodec.ValueType DATE_TIME = object(f("Year", INT), f("Month", INT), f("Date", INT), f("Hour", INT), f("Minute", INT));
  private static final EventConfigurationCodec.ValueType TIME = conditional(
    "IsValid", List.of(f("StartTime", object(f("Hour", INT), f("Minute", INT))), f("EndTime", object(f("Hour", INT), f("Minute", INT)))), List.of()
  );
  private static final EventConfigurationCodec.ValueType KEEP_CONNECTION = conditional(
    "IsValid", List.of(f("IsShowTimeGauge", BOOL)), List.of(f("MaxDailyStackSeconds", INT))
  );
  private static final EventConfigurationCodec.ValueType PARTY = object(f("PartyMemberCount", INT2), f("ClassInPartyMember", STRING_SET));
  private static final EventConfigurationCodec.ValueType ACTIVATE = object(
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
    f("Account", BOOL)
  );
  private static final EventConfigurationCodec.ValueType REWARD_ITEM = object(
    f("Id", STRING), f("Count", INT), f("PossibilityWeight", FLOAT), f("IsGoodItem", BOOL), f("RewardDesc", STRING)
  );
  private static final EventConfigurationCodec.ValueType REWARD_BUFF = object(f("Id", STRING), f("Level", INT));
  private static final EventConfigurationCodec.ValueType REWARD_BY_LEVEL = object(
    f("LevelRange", INT2), f("OidProduct", INT), f("RewardItems", array(REWARD_ITEM))
  );
  private static final EventConfigurationCodec.ValueType REWARD_CONDITION = object(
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
    f("TierAttackPower", INT)
  );
  private static final EventConfigurationCodec.ValueType REWARD = object(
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
    f("RewardFatigue", INT)
  );
  private static final EventConfigurationCodec.ValueType MONSTER_CONDITION = object(
    f("LevelRange", INT2),
    f("Grades", STRINGS),
    f("MonsterIds", STRINGS),
    f("Races", STRINGS),
    f("Regions", STRINGS),
    f("StageListType", STRING),
    f("Stages", STRINGS)
  );
  private static final EventConfigurationCodec.ValueType ITEM_DROP = object(
    f("Type", STRING), f("StageList", STRINGS), f("DropNothingProbablity", DOUBLE), f("ItemList", array(object(f("first", DOUBLE), f("second", STRING))))
  );
  private static final EventConfigurationCodec.ValueType DROP_TABLE = object(f("ItemId", STRING), f("Probability", FLOAT), f("Count", INT));
  private static final EventConfigurationCodec.ValueType INTRUSION = object(
    f("EventIntrusionId", STRINGS),
    f("EventIntrusionGroupProbability", DOUBLE),
    f("EventIntrusionGroupList", array(object(f("NpcId", STRING), f("RateValue", FLOAT))))
  );
  private static final EventConfigurationCodec.ValueType EFFECT = object(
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
    f("WebEventParms", STRINGS)
  );
  private static final EventConfigurationCodec.ValueType EVENT = object(eventFields());
  private static final EventConfigurationCodec.ValueType NOTICE_REPEAT = object(
    f("DayOfTheWeek", STRINGS), f("StartTime", object(f("Hour", INT), f("Minute", INT))), f("EndTime", object(f("Hour", INT), f("Minute", INT)))
  );
  private static final EventConfigurationCodec.ValueType NOTICE = object(
    f("Id", STRING),
    f("EventNoticeLevel", INT),
    f("Desc", STRING),
    f("DurationSecond", INT),
    f("StartDateTime", STRING),
    f("EndDateTime", STRING),
    f("UIEffect", object(f("EventNoticeType", STRING), f("Id", STRING))),
    f("RepeatCondition", NOTICE_REPEAT)
  );
  private static final EventConfigurationCodec.ValueType POP_REPEAT = object(f("Type", STRING), f("StartAt", STRING), f("Duration", INT), f("Day", STRINGS));
  private static final EventConfigurationCodec.ValueType POP = object(
    f("Id", STRING),
    f("ConditionInfos", array(object(f("StartDateTime", STRING), f("EndDateTime", STRING), f("RepeatInfo", POP_REPEAT)))),
    f("StageType", STRING),
    f("IsMainStage", BOOL)
  );
  private static final EventConfigurationCodec.ValueType NPC_REPEAT = object(
    f("DayOfWeek", STRINGS), f("StartTime", object(f("Hour", INT), f("Minute", INT))), f("EndTime", object(f("Hour", INT), f("Minute", INT)))
  );
  private static final EventConfigurationCodec.ValueType NPC = object(
    f("Id", STRING),
    f("VisibleType", STRING),
    f("ConditionInfos", array(object(f("StartDateTime", STRING), f("EndDateTime", STRING), f("RepeatInfo", NPC_REPEAT))))
  );
  private static final EventConfigurationCodec.ValueType PERIOD_REWARD_ITEM = object(f("Id", STRING), f("Count", INT), f("RewardDesc", STRING));
  private static final EventConfigurationCodec.ValueType PERIOD = object(periodFields());

  private EventConfigurationCodec() {
  }

  private static EventConfigurationCodec.ValueType shape(
    EventConfigurationCodec.ValueType var0,
    String var1,
    List<EventConfigurationCodec.Field> var2,
    EventConfigurationCodec.ValueType var3,
    EventConfigurationCodec.ValueType var4,
    int var5,
    String var6,
    List<EventConfigurationCodec.Field> var7
  ) {
    SHAPES.put(var0, new EventConfigurationCodec.Shape(var1, var2, var3, var4, var5, var6, var7));
    return var0;
  }

  private static EventConfigurationCodec.ValueType primitive(String var0, EventConfigurationCodec.ValueType var1) {
    return shape(var1, var0, List.of(), null, null, 0, null, List.of());
  }

  private static EventConfigurationCodec.Field f(String var0, EventConfigurationCodec.ValueType var1) {
    return new EventConfigurationCodec.Field(var0, var1);
  }

  private static EventConfigurationCodec.Field[] eventFields() {
    ArrayList var0 = new ArrayList<>(headerFields());
    var0.addAll(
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
        f("JumpCashShopTabType", STRING)
      )
    );

    for (String var2 : List.of("StartDateTime", "EndDateTime", "StartDateTimeOption1", "EndDateTimeOption1", "StartDateTimeOption2", "EndDateTimeOption2")) {
      var0.add(f(var2, DATE_TIME));
    }

    var0.addAll(
      List.of(
        f("LevelRange", INT2),
        f("Class", STRINGS),
        f("Count", INT),
        f("MaxContinuousCount", INT),
        f("ActivateCondition", ACTIVATE),
        f("Effects", array(EFFECT)),
        f("SchoolAttendanceV2Index", INT)
      )
    );
    return (EventConfigurationCodec.Field[])var0.toArray(EventConfigurationCodec.Field[]::new);
  }

  private static List<EventConfigurationCodec.Field> headerFields() {
    ArrayList var0 = new ArrayList();
    var0.add(f("Order", INT));

    for (String var2 : List.of("Id", "Name", "SubName", "Desc", "SecondDesc", "DateDesc", "Caution", "Image", "WebLink", "EventType")) {
      var0.add(f(var2, STRING));
    }

    return var0;
  }

  private static EventConfigurationCodec.Field[] periodFields() {
    ArrayList var0 = new ArrayList<>(headerFields());
    var0.addAll(
      List.of(
        f("ShowUI", BOOL),
        f("SwfPath", STRING),
        f("StartDateTime", DATE_TIME),
        f("EndDateTime", DATE_TIME),
        f("LevelRange", INT2),
        f(
          "ActivateCondition",
          object(f("PeriodCondition", object(f("Type", STRING), f("NextSequencePeriod", INT), f("Conditions", array(object(f("Classes", STRING_SET)))))))
        ),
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
            f("Condition", object(f("PeriodType", STRING), f("NextRewardPeriod", INT)))
          )
        )
      )
    );
    return (EventConfigurationCodec.Field[])var0.toArray(EventConfigurationCodec.Field[]::new);
  }

  public static byte[] eventInfos(List<? extends Map<String, ?>> var0) {
    return encodeArray(EVENT, var0);
  }

  public static byte[] periodEventInfos(List<? extends Map<String, ?>> var0) {
    return encodeArray(PERIOD, var0);
  }

  public static byte[] eventNoticeInfos(List<? extends Map<String, ?>> var0) {
    return encodeArray(NOTICE, var0);
  }

  public static byte[] popStageInfos(List<? extends Map<String, ?>> var0) {
    return encodeArray(POP, var0);
  }

  public static byte[] npcRenderInfos(List<? extends Map<String, ?>> var0) {
    return encodeArray(NPC, var0);
  }

  public static Map<String, Object> configurationFromXml(int var0, Element var1, EventConfigurationCodec.XmlDefaults var2) {
    EventConfigurationCodec.ValueType var3 = switch (var0) {
      case 4 -> EVENT;
      default -> throw invalid("configuration index");
      case 6 -> PERIOD;
      case 8 -> NOTICE;
      case 10 -> POP;
      case 11 -> NPC;
    };
    EventConfigurationCodec.XmlDefaults var4 = (var3x, var4x) -> var0 == 6 && var3x.equals("Reward.MailType") && child(var1, "Reward") != null
        ? var2.missing("Reward.MailTypeWhenRewardExists", var4x)
        : var2.missing(var3x, var4x);
    Map var5 = (Map)fromXml(var3, var1, "", var4);
    if (var0 == 8) {
      normalizeDate(var5, "StartDateTime");
      normalizeDate(var5, "EndDateTime");
    }

    normalizeNestedDateTimes(var5);
    return var5;
  }

  private static void normalizeDate(Map<String, Object> var0, String var1) {
    if (var0.get(var1) instanceof String var3) {
      LocalDateTime var4 = FeaturePackets.parseExpire(var3);
      if (var4 == null) {
        throw invalid("parsable DateTime");
      } else {
        var0.put(var1, var4.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")));
      }
    } else {
      throw invalid("date string");
    }
  }

  private static void normalizeNestedDateTimes(Object var0) {
    if (var0 instanceof Map var1) {
      if (var1.containsKey("ExpiredDateTime")) {
        normalizeDate(var1, "ExpiredDateTime");
      }

      for (Object var4 : var1.values()) {
        normalizeNestedDateTimes(var4);
      }
    } else if (var0 instanceof Collection) {
      for (Object var6 : (Collection)var0) {
        normalizeNestedDateTimes(var6);
      }
    }
  }

  private static Object fromXml(EventConfigurationCodec.ValueType var0, Element var1, String var2, EventConfigurationCodec.XmlDefaults var3) {
    EventConfigurationCodec.Shape var4 = SHAPES.get(var0);
    if (var4 == null) {
      throw invalid("registered XML shape");
    } else {
      String var5 = var4.kind();
      if (var5.equals("object") || var5.equals("conditional")) {
        LinkedHashMap var16 = new LinkedHashMap();
        if (var5.equals("conditional")) {
          boolean var20 = (Boolean)fromXml(BOOL, child(var1, var4.flag()), join(var2, var4.flag()), var3);
          var16.put(var4.flag(), Boolean.valueOf(var20));
          if (var20) {
            for (EventConfigurationCodec.Field var30 : var4.conditionalFields()) {
              var16.put(var30.name(), fromXml(var30.type(), child(var1, var30.name()), join(var2, var30.name()), var3));
            }
          }
        }

        for (EventConfigurationCodec.Field var27 : var4.fields()) {
          var16.put(var27.name(), fromXml(var27.type(), child(var1, var27.name()), join(var2, var27.name()), var3));
        }

        return var16;
      } else if (var5.equals("array") || var5.equals("set")) {
        ArrayList var15 = new ArrayList();

        for (Element var24 : children(var1)) {
          var15.add(fromXml(var4.value(), var24, var2 + "[]", var3));
        }

        if (!var5.equals("set")) {
          return var15;
        } else {
          TreeSet var19 = new TreeSet();

          for (Object var29 : var15) {
            var19.add((String)var29);
          }

          return new ArrayList(var19);
        }
      } else if (var5.equals("map")) {
        LinkedHashMap var14 = new LinkedHashMap();

        for (Element var23 : children(var1)) {
          Element var28 = child(var23, "key");
          Element var31 = child(var23, "value");
          if (var28 == null || var31 == null) {
            throw invalid("XML map pair at " + var2);
          }

          Object var32 = fromXml(var4.key(), var28, var2 + "[].key", var3);
          Object var33 = fromXml(var4.value(), var31, var2 + "[].value", var3);
          if (var14.put(var32, var33) != null) {
            throw invalid("unique XML map key at " + var2);
          }
        }

        return var14;
      } else if (var5.equals("vector")) {
        if (var1 != null && var1.hasAttribute("value")) {
          String var13 = var1.getAttribute("value").trim();
          if (var13.startsWith("(") && var13.endsWith(")")) {
            String[] var7 = var13.substring(1, var13.length() - 1).split(",");
            if (var7.length != var4.size()) {
              throw invalid("XML vector dimension");
            } else {
              ArrayList var22 = new ArrayList();

              for (String var12 : var7) {
                var22.add(Long.parseLong(var12.trim()));
              }

              return var22;
            }
          } else {
            throw invalid("XML int2");
          }
        } else {
          return var3.missing(var2, "int2");
        }
      } else if (var1 != null && var1.hasAttribute("value") && (var5.equals("string") || !var1.getAttribute("value").isBlank())) {
        String var6 = var1.getAttribute("value");

        return switch (var5) {
          case "string" -> var6;
          case "int" -> Long.parseLong(var6);
          case "float", "double" -> Double.parseDouble(var6);
          case "bool" -> {
            if (!Set.of("true", "false", "0", "1").contains(var6)) {
              throw invalid("XML bool");
            }

            yield var6.equals("true") || var6.equals("1");
          }
          default -> throw invalid("known XML scalar");
        };
      } else {
        return var3.missing(var2, var5);
      }
    }
  }

  private static String join(String var0, String var1) {
    return var0.isEmpty() ? var1 : var0 + "." + var1;
  }

  private static Element child(Element var0, String var1) {
    if (var0 == null) {
      return null;
    } else {
      for (Element var3 : children(var0)) {
        if (var3.getTagName().equals(var1)) {
          return var3;
        }
      }

      if (var0.getAttribute("type").equals("pair")) {
        String var5 = var1.equals("first") ? "key" : (var1.equals("second") ? "value" : null);
        if (var5 != null) {
          for (Element var4 : children(var0)) {
            if (var4.getTagName().equals(var5)) {
              return var4;
            }
          }
        }
      }

      return null;
    }
  }

  private static List<Element> children(Element var0) {
    ArrayList var1 = new ArrayList();
    if (var0 != null) {
      for (Node var3 = var0.getFirstChild(); var3 != null; var3 = var3.getNextSibling()) {
        if (var3 instanceof Element var2) {
          var1.add(var2);
        }
      }
    }

    return var1;
  }

  public static byte[] compressedConfiguration(String var0, byte[] var1, EventConfigurationCodec.RawLzmaCompressor var2) {
    if (!Set.of("CompressedSetEventInfos", "CompressedPeriodEventInfos", "CompressedEventNoticeInfos", "CompressedSetPopStageInfos", "CompressedNpcRenderInfos")
      .contains(var0)) {
      throw invalid("known compressed configuration field");
    } else {
      EventConfigurationCodec.LzmaBlock var3 = Objects.<EventConfigurationCodec.RawLzmaCompressor>requireNonNull(var2).compress((byte[])var1.clone());
      PacketWriter var4 = new PacketWriter();
      var4.fieldTag(var0)
        .u16(39913)
        .fieldTag("Buffer")
        .u16(14652)
        .u32((long)var3.data.length)
        .bytes(var3.data)
        .u32((long)var3.data.length)
        .u32((long)var1.length)
        .bytes(var3.properties);
      return var4.toByteArray();
    }
  }

  private static byte[] encodeArray(EventConfigurationCodec.ValueType var0, List<?> var1) {
    PacketWriter var2 = new PacketWriter();
    array(var0).write(var2, var1);
    return var2.toByteArray();
  }

  private static EventConfigurationCodec.ValueType object(EventConfigurationCodec.Field... var0) {
    return shape((var1, var2) -> {
      Map var3 = values(var2);
      checkFields(var3, Arrays.asList(var0));

      for (EventConfigurationCodec.Field var7 : var0) {
        var7.type().write(var1, var3.get(var7.name()));
      }
    }, "object", Arrays.asList(var0), null, null, 0, null, List.of());
  }

  private static EventConfigurationCodec.ValueType conditional(String var0, List<EventConfigurationCodec.Field> var1, List<EventConfigurationCodec.Field> var2) {
    return shape((var3, var4) -> {
      Map var5 = values(var4);
      Object var6 = var5.get(var0);
      if (var6 instanceof Boolean var7) {
        ArrayList var8 = new ArrayList();
        var8.add(f(var0, BOOL));
        if (var7) {
          var8.addAll(var1);
        }

        var8.addAll(var2);
        checkFields(var5, var8);
        BOOL.write(var3, var6);
        if (var7) {
          for (EventConfigurationCodec.Field var10 : var1) {
            var10.type().write(var3, var5.get(var10.name()));
          }
        }

        for (EventConfigurationCodec.Field var12 : var2) {
          var12.type().write(var3, var5.get(var12.name()));
        }
      } else {
        throw invalid(var0);
      }
    }, "conditional", var2, null, null, 0, var0, var1);
  }

  private static EventConfigurationCodec.ValueType array(EventConfigurationCodec.ValueType var0) {
    return shape((var1, var2) -> {
      if (!(var2 instanceof List var3)) {
        throw invalid("List");
      } else {
        var1.u32((long)var3.size());

        for (Object var5 : var3) {
          var0.write(var1, var5);
        }
      }
    }, "array", List.of(), null, var0, 0, null, List.of());
  }

  private static EventConfigurationCodec.ValueType sortedStrings() {
    return shape((var0, var1) -> {
      if (!(var1 instanceof Collection var2)) {
        throw invalid("string set");
      } else {
        TreeSet var3 = new TreeSet();

        for (Object var5 : var2) {
          if (!(var5 instanceof String var6)) {
            throw invalid("string set");
          }

          var3.add(var6);
        }

        var0.u32((long)var3.size());

        for (String var8 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var3)) {
          STRING.write(var0, var8);
        }
      }
    }, "set", List.of(), null, STRING, 0, null, List.of());
  }

  private static EventConfigurationCodec.ValueType vector(EventConfigurationCodec.ValueType var0, int var1) {
    return shape((var2, var3) -> {
      if (var3 instanceof List var4 && var4.size() == var1) {
        for (Object var6 : var4) {
          var0.write(var2, var6);
        }

        return;
      }

      throw invalid("vector dimension " + var1);
    }, "vector", List.of(), null, var0, var1, null, List.of());
  }

  private static EventConfigurationCodec.ValueType map(EventConfigurationCodec.ValueType var0, EventConfigurationCodec.ValueType var1) {
    return shape((var2, var3) -> {
      if (!(var3 instanceof Map var4)) {
        throw invalid("Map");
      } else {
        TreeMap var5 = new TreeMap();
        var5.putAll(var4);
        var2.u32((long)var5.size());

        for (Entry var7 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var5.entrySet())) {
          var0.write(var2, var7.getKey());
          var1.write(var2, var7.getValue());
        }
      }
    }, "map", List.of(), var0, var1, 0, null, List.of());
  }

  private static Map<String, ?> values(Object var0) {
    if (var0 instanceof Map var1) {
      for (Object var3 : var1.keySet()) {
        if (!(var3 instanceof String)) {
          throw invalid("String field name");
        }
      }

      return var1;
    } else {
      throw invalid("object fields");
    }
  }

  private static void checkFields(Map<String, ?> var0, Collection<EventConfigurationCodec.Field> var1) {
    HashSet var2 = new HashSet();

    for (EventConfigurationCodec.Field var4 : var1) {
      var2.add(var4.name());
    }

    if (!var2.equals(var0.keySet())) {
      throw new IllegalArgumentException("Fields differ from native schema: expected=" + var2 + ", actual=" + var0.keySet());
    }
  }

  private static long integer(Object var0) {
    if (!(var0 instanceof Byte) && !(var0 instanceof Short) && !(var0 instanceof Integer) && !(var0 instanceof Long)) {
      throw invalid("integer");
    } else {
      long var1 = ((Number)var0).longValue();
      if (var1 >= -2147483648L && var1 <= 4294967295L) {
        return var1;
      } else {
        throw invalid("32-bit integer");
      }
    }
  }

  private static IllegalArgumentException invalid(String var0) {
    return new IllegalArgumentException("Native configuration requires " + var0);
  }

  private static record Field(String name, EventConfigurationCodec.ValueType type) {
  }

  public static record LzmaBlock(byte[] data, byte[] properties) {
    public LzmaBlock(byte[] data, byte[] properties) {
      data = (byte[])data.clone();
      properties = (byte[])properties.clone();
      if (properties.length != 5) {
        throw EventConfigurationCodec.invalid("five LZMA properties");
      } else {
        this.data = data;
        this.properties = properties;
      }
    }

    public byte[] data() {
      return (byte[])this.data.clone();
    }

    public byte[] properties() {
      return (byte[])this.properties.clone();
    }
  }

  @FunctionalInterface
  public interface RawLzmaCompressor {
    EventConfigurationCodec.LzmaBlock compress(byte[] var1);
  }

  private static record Shape(
    String kind,
    List<EventConfigurationCodec.Field> fields,
    EventConfigurationCodec.ValueType key,
    EventConfigurationCodec.ValueType value,
    int size,
    String flag,
    List<EventConfigurationCodec.Field> conditionalFields
  ) {
  }

  @FunctionalInterface
  private interface ValueType {
    void write(PacketWriter var1, Object var2);
  }

  @FunctionalInterface
  public interface XmlDefaults {
    Object missing(String var1, String var2);
  }
}
