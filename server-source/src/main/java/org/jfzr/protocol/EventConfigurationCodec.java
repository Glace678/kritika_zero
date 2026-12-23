/* 【模块职责】组装登录时下发的活动、弹出关卡和 NPC 渲染配置。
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

import static org.jfzr.protocol.EventConfigSchema.BOOL;
import static org.jfzr.protocol.EventConfigSchema.EVENT;
import static org.jfzr.protocol.EventConfigSchema.NOTICE;
import static org.jfzr.protocol.EventConfigSchema.NPC;
import static org.jfzr.protocol.EventConfigSchema.PERIOD;
import static org.jfzr.protocol.EventConfigSchema.POP;
import static org.jfzr.protocol.EventConfigSchema.STRING;
import static org.jfzr.protocol.EventConfigSchema.f;
import static org.jfzr.protocol.EventConfigSchema.lookup;
import static org.jfzr.protocol.EventConfigSchema.shape;
import static org.jfzr.protocol.EventConfigXmlReader.child;
import static org.jfzr.protocol.EventConfigXmlReader.fromXml;
import static org.jfzr.protocol.EventConfigXmlReader.normalizeDate;
import static org.jfzr.protocol.EventConfigXmlReader.normalizeNestedDateTimes;

public final class EventConfigurationCodec {
  private EventConfigurationCodec() {}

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

  static EventConfigurationCodec.ValueType object(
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

  static EventConfigurationCodec.ValueType conditional(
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

  static EventConfigurationCodec.ValueType array(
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

  static EventConfigurationCodec.ValueType sortedStrings() {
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

  static EventConfigurationCodec.ValueType vector(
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

  static EventConfigurationCodec.ValueType map(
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

  static Map<String, ?> values(Object inputValue) {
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

  static long integer(Object inputValue) {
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

  static IllegalArgumentException invalid(String invalidKey) {
    return new IllegalArgumentException("Native configuration requires " + invalidKey);
  }

  static record Field(String name, EventConfigurationCodec.ValueType type) {}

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

  static record Shape(
      String kind,
      List<EventConfigurationCodec.Field> fields,
      EventConfigurationCodec.ValueType key,
      EventConfigurationCodec.ValueType value,
      int size,
      String flag,
      List<EventConfigurationCodec.Field> conditionalFields) {}

  @FunctionalInterface
  interface ValueType {
    void write(PacketWriter packetWriter, Object inputValue);
  }

  @FunctionalInterface
  public interface XmlDefaults {
    Object missing(String missingKey, String inputMissingKey);
  }
}
