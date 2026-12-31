/* 【模块职责】严格按 p12_s2c_catalog.tsv:609-610 编解码 0x2B70 与 0x2EB7，复用 Apple::DateTime 微秒语义。
 * 【上游入口与下游输出】供 L024TimeAttackExpiryScheduler 与接线层调用，底层委托 P12BinaryWireCodec 保证逐字节一致。
 * 【线程模型与不变量】无状态纯函数工具类；严禁增删或重排字段，u32 疲劳值与非空字符串在公开入口校验。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 opcodes.csv 与 p12_s2c_catalog.tsv 后运行 L024TimeAttackLifecycleTest。
 */

package org.jfzr.expansion.l024;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleProtocolDefaults;

/** Byte-exact wire codec for PreventLeavingSystem S2C 0x2B70 and 0x2EB7. */
public final class L024SpecialTimeAttackCodec {
  public static final int OP_C2S_REQUEST_REWARD = 0x15A9;
  public static final int OP_C2S_EXPIRE = 0xE2DB;
  public static final int OP_S2C_REWARD_RESULT = 0x2B70;
  public static final int OP_S2C_ON_CHANGE = 0x2EB7;

  public static final int END_TIME_FIELD_TAG = 21771;
  public static final int COMPLETED_TIME_FIELD_TAG = 46619;
  public static final int DATETIME_TYPE_TAG = P12BinaryWireCodec.DATETIME_TYPE_TAG;

  public static final int CHANGE_START = 0;
  public static final int CHANGE_PROGRESS = 1;
  public static final int CHANGE_COMPLETE = 2;
  public static final int CHANGE_REWARD = 3;
  public static final int CHANGE_EXPIRE = 4;
  public static final int CHANGE_DAILY_RESET = 5;

  private static final ZoneId CST_ZONE = ZoneId.of("Asia/Shanghai");
  private static final LocalDateTime APPLE_EPOCH = LocalDateTime.of(1400, 1, 1, 0, 0);
  private static final long MAX_U32 = 0xFFFF_FFFFL;

  /** Typed S2C 0x2B70 SpecialTimeAttackRewardResult payload. */
  public record RewardResult(int result) {}

  /** Typed S2C 0x2EB7 OnSpecialTimeAttackChange payload matching all 7 wire fields. */
  public record ChangeEvent(
      String timeAttackId,
      int changeType,
      long spentFatigue,
      boolean complete,
      boolean reward,
      long endTimeMicros,
      long completedTimeMicros) {
    public ChangeEvent {
      Objects.requireNonNull(timeAttackId, "timeAttackId must not be null");
      if (spentFatigue < 0L || spentFatigue > MAX_U32) {
        throw new IllegalArgumentException("spentFatigue out of u32 range: " + spentFatigue);
      }
      if (endTimeMicros < 0L || completedTimeMicros < 0L) {
        throw new IllegalArgumentException("Apple::DateTime micros must be non-negative");
      }
    }
  }

  private L024SpecialTimeAttackCodec() {}

  /** Converts epoch milliseconds to Apple::DateTime microseconds (1400-01-01 CST epoch), 0 when unset. */
  public static long toAppleDateTimeMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    LocalDateTime cstDateTime = Instant.ofEpochMilli(epochMillis).atZone(CST_ZONE).toLocalDateTime();
    return RoleProtocolDefaults.micros(cstDateTime);
  }

  /** Converts Apple::DateTime microseconds back to epoch milliseconds in CST, 0 when unset. */
  public static long fromAppleDateTimeMicros(long appleMicros) {
    if (appleMicros <= 0L) {
      return 0L;
    }
    LocalDateTime cstDateTime = APPLE_EPOCH.plus(appleMicros, ChronoUnit.MICROS);
    return cstDateTime.atZone(CST_ZONE).toInstant().toEpochMilli();
  }

  /** Encodes S2C 0x2B70 (Result|i32). */
  public static Packet encodeRewardResult(int result) {
    Map<String, Object> fields = new LinkedHashMap<>(2);
    fields.put("Result", result);
    return P12BinaryWireCodec.encodeS2c(OP_S2C_REWARD_RESULT, fields);
  }

  /** Decodes S2C 0x2B70 packet body into a typed RewardResult. */
  public static RewardResult decodeRewardResult(Packet packet) {
    requireOpcode(packet, OP_S2C_REWARD_RESULT);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_S2C_REWARD_RESULT, packet.body());
    int result = ((Number) decoded.get("Result")).intValue();
    return new RewardResult(result);
  }

  /** Encodes S2C 0x2EB7 OnSpecialTimeAttackChange with all 7 catalog fields in exact order. */
  public static Packet encodeOnChange(ChangeEvent event) {
    Objects.requireNonNull(event, "event must not be null");
    Map<String, Object> fields = new LinkedHashMap<>(16);
    fields.put("TimeAttackId", event.timeAttackId());
    fields.put("ChangeType", event.changeType());
    fields.put("SpentFatigue", event.spentFatigue());
    fields.put("IsComplete", event.complete());
    fields.put("IsReward", event.reward());
    fields.put("EndTime", event.endTimeMicros());
    fields.put("CompletedTime", event.completedTimeMicros());
    return P12BinaryWireCodec.encodeS2c(OP_S2C_ON_CHANGE, fields);
  }

  /** Decodes S2C 0x2EB7 packet body into a typed ChangeEvent. */
  public static ChangeEvent decodeOnChange(Packet packet) {
    requireOpcode(packet, OP_S2C_ON_CHANGE);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(OP_S2C_ON_CHANGE, packet.body());
    return new ChangeEvent(
        (String) decoded.get("TimeAttackId"),
        ((Number) decoded.get("ChangeType")).intValue(),
        ((Number) decoded.get("SpentFatigue")).longValue(),
        Boolean.TRUE.equals(decoded.get("IsComplete")),
        Boolean.TRUE.equals(decoded.get("IsReward")),
        ((Number) decoded.get("EndTime")).longValue(),
        ((Number) decoded.get("CompletedTime")).longValue());
  }

  private static void requireOpcode(Packet packet, int expectedOpcode) {
    if (packet == null || packet.body() == null) {
      throw new IllegalArgumentException("Packet and body must not be null");
    }
    if (packet.opcode() != expectedOpcode) {
      throw new IllegalArgumentException(
          String.format(
              "Unexpected opcode: expected 0x%04X, got 0x%04X", expectedOpcode, packet.opcode()));
    }
  }
}
