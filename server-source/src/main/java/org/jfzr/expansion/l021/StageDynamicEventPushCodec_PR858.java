/* 【模块职责】提供 L021 竞速倒计时、公会计时、超时强关与 DPS 推帧的 5 项 S2C 逐字节编解码器。
 * 【上游入口与下游输出】AuthoritativeTimeAttackController 调用本类产出 Packet，字段与标签严格对齐 p12_s2c_catalog.tsv。
 * 【线程模型与不变量】纯静态无状态编解码；wstring 以码元计数含空终止符，date_time 固定写 tag16+30425+u64。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更字段顺序或容器头后，运行 build.py 与 L021TimeAttackGuardTest 验证。
 */

package org.jfzr.expansion.l021;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Byte-exact S2C wire codec for L021 time-attack and DPS push frames:
 * {@code 0x2EB7 OnSpecialTimeAttackChange}, {@code 0xE25C StartGuildTimeRecord},
 * {@code 0xF51E ResetGuildTimeRecord}, {@code 0xDF84 PopStageClose}, and
 * {@code 0x4719 DpsStageInfosChange}.
 */
public final class StageDynamicEventPushCodec_PR858 {
  public static final int OP_ON_SPECIAL_TIME_ATTACK_CHANGE = 0x2EB7;
  public static final int OP_START_GUILD_TIME_RECORD = 0xE25C;
  public static final int OP_RESET_GUILD_TIME_RECORD = 0xF51E;
  public static final int OP_POP_STAGE_CLOSE = 0xDF84;
  public static final int OP_DPS_STAGE_INFOS_CHANGE = 0x4719;

  public static final int TAG_END_TIME = 21771;
  public static final int TAG_COMPLETED_TIME = 46619;
  public static final int TAG_DATETIME_TYPE = P12BinaryWireCodec.DATETIME_TYPE_TAG;
  public static final int TAG_CURRENT_POP_STAGE_LIST = 46887;
  public static final int TAG_MAP_TYPE = P12BinaryWireCodec.MAP_TYPE_TAG;
  public static final int TAG_CLOSED_POP_STAGE_LIST = 63833;
  public static final int TAG_ARRAY_TYPE = P12BinaryWireCodec.ARRAY_TYPE_TAG;

  private static final int MAX_CONTAINER_ELEMENTS = 65535;
  private static final long APPLE_EPOCH_SECONDS =
      LocalDate.of(1400, 1, 1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);

  private StageDynamicEventPushCodec_PR858() {}

  public record SpecialTimeAttackChange(
      String timeAttackId,
      int changeType,
      long spentFatigue,
      boolean complete,
      boolean reward,
      long endTimeMicros,
      long completedTimeMicros) {}

  public record PopStageClose(
      Map<String, String> currentPopStages, List<String> closedPopStages) {}

  public record DpsStageInfo(String stageId, long dpsPoint) {}

  /** Converts UTC epoch milliseconds to Apple::DateTime microseconds since 1400-01-01T00:00:00Z. */
  public static long toAppleDateTimeMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    Instant instant = Instant.ofEpochMilli(epochMillis);
    long secondsSince1400 = Math.subtractExact(instant.getEpochSecond(), APPLE_EPOCH_SECONDS);
    return Math.addExact(
        Math.multiplyExact(secondsSince1400, 1_000_000L), instant.getNano() / 1_000L);
  }

  /** Encodes 0x2EB7 OnSpecialTimeAttackChange matching p12_s2c_catalog.tsv L610. */
  public static Packet encodeSpecialTimeAttackChange(SpecialTimeAttackChange payload) {
    if (payload == null) {
      throw new IllegalArgumentException("SpecialTimeAttackChange payload must not be null");
    }
    if (payload.spentFatigue() < 0L || payload.spentFatigue() > 0xFFFFFFFFL) {
      throw new IllegalArgumentException("spentFatigue out of u32 range: " + payload.spentFatigue());
    }
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(safeString(payload.timeAttackId())));
    writer.u32(Integer.toUnsignedLong(payload.changeType()));
    writer.u32(payload.spentFatigue());
    writer.u8(payload.complete() ? 1 : 0);
    writer.u8(payload.reward() ? 1 : 0);
    writer.u16(TAG_END_TIME).u16(TAG_DATETIME_TYPE).u64(payload.endTimeMicros());
    writer.u16(TAG_COMPLETED_TIME).u16(TAG_DATETIME_TYPE).u64(payload.completedTimeMicros());
    return new Packet(OP_ON_SPECIAL_TIME_ATTACK_CHANGE, writer.toByteArray());
  }

  /** Decodes 0x2EB7 OnSpecialTimeAttackChange body bytes. */
  public static SpecialTimeAttackChange decodeSpecialTimeAttackChange(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String timeAttackId = readWideString(reader);
    int changeType = (int) reader.u32();
    long spentFatigue = reader.u32();
    boolean complete = readBool(reader);
    boolean reward = readBool(reader);
    long endTimeMicros = readDateTime(reader, TAG_END_TIME);
    long completedTimeMicros = readDateTime(reader, TAG_COMPLETED_TIME);
    ensureFullyConsumed(reader, OP_ON_SPECIAL_TIME_ATTACK_CHANGE);
    return new SpecialTimeAttackChange(
        timeAttackId, changeType, spentFatigue, complete, reward, endTimeMicros, completedTimeMicros);
  }

  /** Encodes 0xE25C StartGuildTimeRecord (EMPTY) matching p12_s2c_catalog.tsv L436. */
  public static Packet encodeStartGuildTimeRecord() {
    return new Packet(OP_START_GUILD_TIME_RECORD, new byte[0]);
  }

  /** Validates an empty 0xE25C StartGuildTimeRecord body. */
  public static void decodeStartGuildTimeRecord(byte[] body) {
    ensureEmptyBody(body, OP_START_GUILD_TIME_RECORD);
  }

  /** Encodes 0xF51E ResetGuildTimeRecord (EMPTY) matching p12_s2c_catalog.tsv L442. */
  public static Packet encodeResetGuildTimeRecord() {
    return new Packet(OP_RESET_GUILD_TIME_RECORD, new byte[0]);
  }

  /** Validates an empty 0xF51E ResetGuildTimeRecord body. */
  public static void decodeResetGuildTimeRecord(byte[] body) {
    ensureEmptyBody(body, OP_RESET_GUILD_TIME_RECORD);
  }

  /** Encodes 0xDF84 PopStageClose matching p12_s2c_catalog.tsv L868. */
  public static Packet encodePopStageClose(PopStageClose payload) {
    Map<String, String> currentMap =
        payload == null || payload.currentPopStages() == null
            ? Collections.emptyMap()
            : payload.currentPopStages();
    List<String> closedList =
        payload == null || payload.closedPopStages() == null
            ? Collections.emptyList()
            : payload.closedPopStages();
    validateContainerSize(currentMap.size(), "CurrentPopStageList");
    validateContainerSize(closedList.size(), "ClosedPopStageList");

    PacketWriter writer = new PacketWriter();
    writer.u16(TAG_CURRENT_POP_STAGE_LIST).u16(TAG_MAP_TYPE).u32(currentMap.size());
    for (Map.Entry<String, String> entry : currentMap.entrySet()) {
      writer.bytes(RoleListBuilder.wstr(safeString(entry.getKey())));
      writer.bytes(RoleListBuilder.wstr(safeString(entry.getValue())));
    }
    writer.u16(TAG_CLOSED_POP_STAGE_LIST).u16(TAG_ARRAY_TYPE).u32(closedList.size());
    for (String stageId : closedList) {
      writer.bytes(RoleListBuilder.wstr(safeString(stageId)));
    }
    return new Packet(OP_POP_STAGE_CLOSE, writer.toByteArray());
  }

  /** Decodes 0xDF84 PopStageClose body bytes. */
  public static PopStageClose decodePopStageClose(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int currentCount = readContainerCount(reader, TAG_CURRENT_POP_STAGE_LIST, TAG_MAP_TYPE);
    LinkedHashMap<String, String> currentMap = new LinkedHashMap<>(currentCount * 2);
    for (int index = 0; index < currentCount; index++) {
      String key = readWideString(reader);
      String value = readWideString(reader);
      currentMap.put(key, value);
    }
    int closedCount = readContainerCount(reader, TAG_CLOSED_POP_STAGE_LIST, TAG_ARRAY_TYPE);
    List<String> closedList = new ArrayList<>(closedCount);
    for (int index = 0; index < closedCount; index++) {
      closedList.add(readWideString(reader));
    }
    ensureFullyConsumed(reader, OP_POP_STAGE_CLOSE);
    return new PopStageClose(
        Collections.unmodifiableMap(currentMap), Collections.unmodifiableList(closedList));
  }

  /** Encodes 0x4719 DpsStageInfosChange matching p12_s2c_catalog.tsv L72. */
  public static Packet encodeDpsStageInfosChange(DpsStageInfo payload) {
    if (payload == null) {
      throw new IllegalArgumentException("DpsStageInfo payload must not be null");
    }
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(safeString(payload.stageId())));
    writer.u64(payload.dpsPoint());
    return new Packet(OP_DPS_STAGE_INFOS_CHANGE, writer.toByteArray());
  }

  /** Decodes 0x4719 DpsStageInfosChange body bytes. */
  public static DpsStageInfo decodeDpsStageInfosChange(byte[] body) {
    PacketReader reader = new PacketReader(body);
    String stageId = readWideString(reader);
    long dpsPoint = reader.u64();
    ensureFullyConsumed(reader, OP_DPS_STAGE_INFOS_CHANGE);
    return new DpsStageInfo(stageId, dpsPoint);
  }

  private static String safeString(String text) {
    return text == null ? "" : text;
  }

  private static boolean readBool(PacketReader reader) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool wire byte: " + raw);
    }
    return raw == 1;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string code unit count: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string payload");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static long readDateTime(PacketReader reader, int expectedTag) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != TAG_DATETIME_TYPE) {
      throw new IllegalArgumentException(
          "DateTime header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    return reader.u64();
  }

  private static int readContainerCount(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          "Container header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    long count = reader.u32();
    if (count < 0L || count > MAX_CONTAINER_ELEMENTS) {
      throw new IllegalArgumentException("Container count out of bounds: " + count);
    }
    return (int) count;
  }

  private static void validateContainerSize(int size, String name) {
    if (size < 0 || size > MAX_CONTAINER_ELEMENTS) {
      throw new IllegalArgumentException(name + " size out of bounds: " + size);
    }
  }

  private static void ensureEmptyBody(byte[] body, int opcode) {
    if (body != null && body.length > 0) {
      throw new IllegalArgumentException(
          "Expected empty body for opcode 0x"
              + Integer.toHexString(opcode)
              + " but got "
              + body.length
              + " bytes");
    }
  }

  private static void ensureFullyConsumed(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread bytes remaining="
              + reader.remaining()
              + " for opcode 0x"
              + Integer.toHexString(opcode));
    }
  }
}
