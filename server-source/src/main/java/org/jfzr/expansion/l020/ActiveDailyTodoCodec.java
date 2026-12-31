/* 【模块职责】精确编解码 0x0E58 ActiveDailyTodoChanged 协议帧，确保与 p12_s2c_catalog.tsv 第 245 行逐字节一致。
 * 【上游入口与下游输出】L020DailyBattlePassPushModule 调用 encode/decode；底层复用 DailyMissionWire.accepted 与 P12BinaryWireCodec。
 * 【线程模型与不变量】无状态纯编解码器；字段顺序严格为 PlayerId(wstring) + ChangeConditions(array 12906:14652)，解包须消费全部字节。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更布局或标签校验后运行 L020DailyBattlePassPushTest 验证空/非空数组往返及字节一致性。
 */

package org.jfzr.expansion.l020;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

/** Wire codec for 0x0E58 (3672) DailyTodoSystem::ActiveDailyTodoChanged. */
public final class ActiveDailyTodoCodec {
  public static final int OPCODE = 0x0E58;
  public static final int CHANGE_CONDITIONS_TAG = 12906;
  public static final int ACCEPTED_CONDITIONS_TAG = 9665;
  public static final int ARRAY_TYPE_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG;
  public static final int MAP_TYPE_TAG = P12BinaryWireCodec.MAP_TYPE_TAG;
  public static final int ACTIVE_CONDITION_TYPE_TAG = OpcodeHash.hash16("Apple::ActiveCondition");

  private static final int REMAIN_CONDITION_TAG = OpcodeHash.hash16("RemainCondition");
  private static final int REMAIN_CONDITION_TYPE =
      OpcodeHash.hash16("Apple::ActiveCondition::RemainConditionInfo");
  private static final int REMAIN_TRANSFORM_TAG = OpcodeHash.hash16("RemainItemTransform");
  private static final int REMAIN_TRANSFORM_TYPE =
      OpcodeHash.hash16("Apple::ActiveCondition::RemainItemTransformInfo");
  private static final int REMAIN_STAGE_CONDITIONS_TAG = OpcodeHash.hash16("RemainStageConditions");
  private static final int REMAIN_STAGE_COND_TYPE =
      OpcodeHash.hash16("Apple::ActiveCondition::RemainStageConditionInfo");
  private static final int REMAIN_AUTO_BATTLE_TAG = OpcodeHash.hash16("RemainAutoBattleConditions");

  private static final int[][] LEADING_EMPTY_CONTAINERS = {
    {OpcodeHash.hash16("RemainUseItems"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainKillNpcInfos"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainPvpConditions"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainStageIds"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainEnhance"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainEquips"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainStatus"), MAP_TYPE_TAG},
    {OpcodeHash.hash16("RemainBuffs"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainGeneralConditions"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainGuildSiegeConditions"), ARRAY_TYPE_TAG},
    {OpcodeHash.hash16("RemainRaidConditions"), ARRAY_TYPE_TAG},
  };

  private static final int ACCEPTED_SINGLE_HEADER_BYTES = 12;

  private ActiveDailyTodoCodec() {}

  public record DecodedChange(String playerId, List<DailyMissionService.State> conditions) {}

  public static Packet encode(String playerId, List<DailyMissionService.State> changedStates) {
    validatePlayerId(playerId);
    List<DailyMissionService.State> states =
        changedStates == null ? List.of() : changedStates;
    Map<String, Object> fields = new LinkedHashMap<>(4);
    fields.put("PlayerId", playerId);
    if (!states.isEmpty()) {
      List<byte[]> items = new ArrayList<>(states.size());
      for (DailyMissionService.State state : states) {
        items.add(encodeSingleConditionBody(state));
      }
      fields.put("ChangeConditions", ContainerPayload.arrayOf(items, ACTIVE_CONDITION_TYPE_TAG));
    }
    return P12BinaryWireCodec.encodeS2c(OPCODE, fields);
  }

  public static DecodedChange decode(Packet packet) {
    if (packet == null || packet.opcode() != OPCODE) {
      throw new IllegalArgumentException("Expected 0x0E58 packet");
    }
    PacketReader reader = new PacketReader(packet.body());
    String playerId = readWideString(reader);
    expectHeader(reader, CHANGE_CONDITIONS_TAG, ARRAY_TYPE_TAG, "ChangeConditions");
    int count = readBoundedCount(reader);
    List<DailyMissionService.State> conditions = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      expectHeader(
          reader, P12BinaryWireCodec.itemTag16(index), ACTIVE_CONDITION_TYPE_TAG, "item_" + index);
      conditions.add(readActiveCondition(reader));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes in 0x0E58: " + reader.remaining());
    }
    return new DecodedChange(playerId, List.copyOf(conditions));
  }

  static byte[] encodeSingleConditionBody(DailyMissionService.State state) {
    if (state == null) {
      throw new IllegalArgumentException("DailyMissionService.State must not be null");
    }
    Packet accepted = DailyMissionWire.accepted(List.of(state));
    byte[] raw = accepted.body();
    if (raw == null || raw.length < ACCEPTED_SINGLE_HEADER_BYTES) {
      throw new IllegalStateException("Unexpected 0x8F32 accepted payload length");
    }
    PacketReader check = new PacketReader(raw);
    expectHeader(check, ACCEPTED_CONDITIONS_TAG, ARRAY_TYPE_TAG, "AcceptedConditions");
    if (check.u32() != 1L) {
      throw new IllegalStateException("Expected single ActiveCondition element");
    }
    expectHeader(check, P12BinaryWireCodec.itemTag16(0), ACTIVE_CONDITION_TYPE_TAG, "item_0");
    return Arrays.copyOfRange(raw, ACCEPTED_SINGLE_HEADER_BYTES, raw.length);
  }

  private static DailyMissionService.State readActiveCondition(PacketReader reader) {
    String id = readWideString(reader);
    reader.u32(); // Conditions bitmask
    boolean completable = readBool(reader);
    readBool(reader); // IsImmediateCompletable
    Map<String, Integer> remaining = readRemainCondition(reader);
    reader.u64(); // OidActiveCondition
    return new DailyMissionService.State(id, completable, remaining);
  }

  private static Map<String, Integer> readRemainCondition(PacketReader reader) {
    expectHeader(reader, REMAIN_CONDITION_TAG, REMAIN_CONDITION_TYPE, "RemainCondition");
    for (int[] header : LEADING_EMPTY_CONTAINERS) {
      expectHeader(reader, header[0], header[1], "RemainCondition container");
      if (reader.u32() != 0L) {
        throw new IllegalArgumentException("Unexpected non-empty non-stage condition in 0x0E58");
      }
    }
    expectHeader(reader, REMAIN_TRANSFORM_TAG, REMAIN_TRANSFORM_TYPE, "RemainItemTransform");
    for (int i = 0; i < 6; i++) {
      reader.u32();
    }
    Map<String, Integer> stages = readRemainStageConditions(reader);
    expectHeader(reader, REMAIN_AUTO_BATTLE_TAG, ARRAY_TYPE_TAG, "RemainAutoBattleConditions");
    if (reader.u32() != 0L) {
      throw new IllegalArgumentException("Unexpected RemainAutoBattleConditions entries");
    }
    return Collections.unmodifiableMap(stages);
  }

  private static Map<String, Integer> readRemainStageConditions(PacketReader reader) {
    expectHeader(reader, REMAIN_STAGE_CONDITIONS_TAG, MAP_TYPE_TAG, "RemainStageConditions");
    int count = readBoundedCount(reader);
    Map<String, Integer> stages = new LinkedHashMap<>(count);
    for (int index = 0; index < count; index++) {
      String key = readWideString(reader);
      expectHeader(
          reader,
          P12BinaryWireCodec.mapValueTag16(index),
          REMAIN_STAGE_COND_TYPE,
          "RemainStageConditions[" + index + "]");
      readWideString(reader); // StageId
      int clearCount = (int) reader.u32();
      reader.u32(); // EnterCount
      stages.put(key, clearCount);
    }
    return stages;
  }

  private static void validatePlayerId(String playerId) {
    if (playerId == null || playerId.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Invalid PlayerId for 0x0E58");
    }
  }

  private static void expectHeader(
      PacketReader reader, int expectedTag, int expectedType, String label) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(
          "Header mismatch for "
              + label
              + ": got "
              + actualTag
              + ":"
              + actualType
              + ", expected "
              + expectedTag
              + ":"
              + expectedType);
    }
  }

  private static int readBoundedCount(PacketReader reader) {
    long count = reader.u32();
    if (count > 65535L) {
      throw new IllegalArgumentException("Oversized container count in 0x0E58: " + count);
    }
    return (int) count;
  }

  private static boolean readBool(PacketReader reader) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool8 byte in 0x0E58: " + raw);
    }
    return raw == 1;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wstring length in 0x0E58: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wstring in 0x0E58");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
