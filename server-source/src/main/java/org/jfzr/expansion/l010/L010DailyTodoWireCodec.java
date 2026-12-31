// 【模块职责】编解码 S2C 0x0E58 (ActiveDailyTodoChanged) 及配套每日待办结果/成就包。
// 【上游入口与下游输出】L010DailyTodoResetService 传入角色名与任务快照，输出对齐 p12_s2c_catalog.tsv:L245 的原生包。
// 【线程模型与不变量】纯无状态编解码器；字段标签 12906 与数组类型标签 14652 严格对齐原生协议。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字节布局后跑 L010DailyTodoWorkflowTest 核对 0x0E58 与 0x8F32 逐字节一致。

package org.jfzr.expansion.l010;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;

/** Native wire codec for S2C 0x0E58 ActiveDailyTodoChanged and companion DailyTodo replies. */
public final class L010DailyTodoWireCodec {
  public static final int OPCODE_ACTIVE_DAILY_TODO_CHANGED = 0x0E58;
  public static final int OPCODE_REQUEST_RESET_DAILY_TODO = 0x4719;
  public static final int OPCODE_RESET_DAILY_TODO_RESULT = 0x8671;
  public static final int OPCODE_UPDATE_ACHIEVEMENT = 0x0069;

  public static final int TAG_CHANGE_CONDITIONS = 12906;
  public static final int TYPE_ARRAY = 14652;
  public static final int TYPE_MAP = 52878;
  public static final int TYPE_ACHIEVEMENT = 30598;

  private static final int TYPE_ACTIVE_CONDITION = OpcodeHash.hash16("Apple::ActiveCondition");
  private static final int TYPE_REMAIN_CONDITION =
      OpcodeHash.hash16("Apple::ActiveCondition::RemainConditionInfo");
  private static final int TYPE_REMAIN_ITEM_TRANSFORM =
      OpcodeHash.hash16("Apple::ActiveCondition::RemainItemTransformInfo");
  private static final int TYPE_REMAIN_STAGE_CONDITION =
      OpcodeHash.hash16("Apple::ActiveCondition::RemainStageConditionInfo");

  private static final List<String> PRE_STATUS_EMPTY_ARRAYS =
      List.of(
          "RemainUseItems",
          "RemainKillNpcInfos",
          "RemainPvpConditions",
          "RemainStageIds",
          "RemainEnhance",
          "RemainEquips");
  private static final List<String> POST_STATUS_EMPTY_ARRAYS =
      List.of(
          "RemainBuffs",
          "RemainGeneralConditions",
          "RemainGuildSiegeConditions",
          "RemainRaidConditions");

  private L010DailyTodoWireCodec() {}

  public record ConditionSnapshot(
      String id,
      boolean completable,
      Map<String, Integer> remainingStages,
      int remainAttemptEnhance,
      int remainInheritEnhance) {
    public ConditionSnapshot {
      Objects.requireNonNull(id, "id");
      remainingStages =
          remainingStages == null
              ? Map.of()
              : Collections.unmodifiableMap(new TreeMap<>(remainingStages));
    }

    public static ConditionSnapshot fromState(
        DailyMissionService.State state, DailyMissionRules.Rule rule) {
      var stages = new TreeMap<String, Integer>();
      for (var entry : state.remaining().entrySet()) {
        if (!"*".equals(entry.getKey())) {
          stages.put(entry.getKey(), Math.max(0, entry.getValue()));
        }
      }
      int attempt = 0;
      int inherit = 0;
      if (rule != null && rule.event() == DailyMissionRules.Event.ATTEMPT_ENHANCE) {
        attempt = Math.max(0, state.remaining().getOrDefault("*", 0));
      } else if (rule != null && rule.event() == DailyMissionRules.Event.INHERIT_ENHANCE) {
        inherit = Math.max(0, state.remaining().getOrDefault("*", 0));
      }
      return new ConditionSnapshot(state.id(), state.completable(), stages, attempt, inherit);
    }
  }

  public record DecodedChanged(String playerId, List<ConditionSnapshot> changeConditions) {}

  public static Packet encodeActiveDailyTodoChanged(
      String playerId, List<ConditionSnapshot> conditions) {
    Objects.requireNonNull(playerId, "playerId");
    Objects.requireNonNull(conditions, "conditions");
    if (conditions.size() > 65535) {
      throw new IllegalArgumentException("Oversized ChangeConditions array");
    }
    var writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(playerId));
    writer.u16(TAG_CHANGE_CONDITIONS).u16(TYPE_ARRAY).u32(conditions.size());
    for (int i = 0; i < conditions.size(); i++) {
      writer.fieldTag("item_" + i).u16(TYPE_ACTIVE_CONDITION);
      writeActiveCondition(writer, conditions.get(i));
    }
    return new Packet(OPCODE_ACTIVE_DAILY_TODO_CHANGED, writer.toByteArray());
  }

  public static DecodedChanged decodeActiveDailyTodoChanged(Packet packet) {
    if (packet == null || packet.opcode() != OPCODE_ACTIVE_DAILY_TODO_CHANGED) {
      throw new IllegalArgumentException("Expected 0x0E58 ActiveDailyTodoChanged packet");
    }
    var reader = new PacketReader(packet.body());
    String playerId = QuestCodec.readString(reader);
    expectHeader(reader, TAG_CHANGE_CONDITIONS, TYPE_ARRAY, "ChangeConditions");
    long count = reader.u32();
    if (count > 65535L) {
      throw new IllegalArgumentException("Invalid ChangeConditions size: " + count);
    }
    var out = new ArrayList<ConditionSnapshot>((int) count);
    for (int i = 0; i < count; i++) {
      expectHeader(reader, OpcodeHash.hash16("item_" + i), TYPE_ACTIVE_CONDITION, "item_" + i);
      out.add(readActiveCondition(reader));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Trailing bytes in 0x0E58 payload: " + reader.remaining());
    }
    return new DecodedChanged(playerId, List.copyOf(out));
  }

  public static Packet encodeResetResult(int resultCode) {
    return new Packet(
        OPCODE_RESET_DAILY_TODO_RESULT, new PacketWriter().u32(resultCode).toByteArray());
  }

  public static Packet encodeAchievement(DailyMissionService.Achievement achievement) {
    Objects.requireNonNull(achievement, "achievement");
    return new Packet(
        OPCODE_UPDATE_ACHIEVEMENT,
        new PacketWriter()
            .fieldTag("Achievement")
            .u16(TYPE_ACHIEVEMENT)
            .u32(achievement.dayPoint())
            .u32(achievement.weekPoint())
            .u32(achievement.weekReward())
            .u32(achievement.userResetCount())
            .u8(achievement.weeklyRewardReceived() ? 1 : 0)
            .toByteArray());
  }

  private static void writeActiveCondition(PacketWriter writer, ConditionSnapshot snap) {
    writer.bytes(RoleListBuilder.wstr(snap.id()));
    writer.u32(0L);
    writer.u8(snap.completable() ? 1 : 0);
    writer.u8(0);
    writer.fieldTag("RemainCondition").u16(TYPE_REMAIN_CONDITION);
    writeRemainCondition(writer, snap);
    writer.u64(0L);
  }

  private static void writeRemainCondition(PacketWriter writer, ConditionSnapshot snap) {
    for (String field : PRE_STATUS_EMPTY_ARRAYS) {
      writer.fieldTag(field).u16(TYPE_ARRAY).u32(0L);
    }
    writer.fieldTag("RemainStatus").u16(TYPE_MAP).u32(0L);
    for (String field : POST_STATUS_EMPTY_ARRAYS) {
      writer.fieldTag(field).u16(TYPE_ARRAY).u32(0L);
    }
    writer.fieldTag("RemainItemTransform").u16(TYPE_REMAIN_ITEM_TRANSFORM);
    writer.u32(snap.remainInheritEnhance());
    writer.u32(0L);
    writer.u32(0L);
    writer.u32(0L);
    writer.u32(0L);
    writer.u32(snap.remainAttemptEnhance());

    writer.fieldTag("RemainStageConditions").u16(TYPE_MAP).u32(snap.remainingStages().size());
    int idx = 0;
    for (var entry : snap.remainingStages().entrySet()) {
      writer.bytes(RoleListBuilder.wstr(entry.getKey()));
      writer.fieldTag("item_second_" + idx).u16(TYPE_REMAIN_STAGE_CONDITION);
      writer.bytes(RoleListBuilder.wstr(entry.getKey()));
      writer.u32(entry.getValue());
      writer.u32(0L);
      idx++;
    }
    writer.fieldTag("RemainAutoBattleConditions").u16(TYPE_ARRAY).u32(0L);
  }

  private static ConditionSnapshot readActiveCondition(PacketReader reader) {
    String id = QuestCodec.readString(reader);
    reader.u32();
    boolean completable = reader.u8() != 0;
    reader.u8();
    expectHeader(
        reader, OpcodeHash.hash16("RemainCondition"), TYPE_REMAIN_CONDITION, "RemainCondition");
    for (String field : PRE_STATUS_EMPTY_ARRAYS) {
      expectEmptyContainer(reader, field, TYPE_ARRAY);
    }
    expectEmptyContainer(reader, "RemainStatus", TYPE_MAP);
    for (String field : POST_STATUS_EMPTY_ARRAYS) {
      expectEmptyContainer(reader, field, TYPE_ARRAY);
    }
    expectHeader(
        reader,
        OpcodeHash.hash16("RemainItemTransform"),
        TYPE_REMAIN_ITEM_TRANSFORM,
        "RemainItemTransform");
    int inherit = (int) reader.u32();
    reader.u32();
    reader.u32();
    reader.u32();
    reader.u32();
    int attempt = (int) reader.u32();
    var stages = readStageConditions(reader);
    expectEmptyContainer(reader, "RemainAutoBattleConditions", TYPE_ARRAY);
    reader.u64();
    return new ConditionSnapshot(id, completable, stages, attempt, inherit);
  }

  private static Map<String, Integer> readStageConditions(PacketReader reader) {
    expectHeader(
        reader, OpcodeHash.hash16("RemainStageConditions"), TYPE_MAP, "RemainStageConditions");
    long stageCount = reader.u32();
    var stages = new TreeMap<String, Integer>();
    for (int i = 0; i < stageCount; i++) {
      String key = QuestCodec.readString(reader);
      expectHeader(
          reader,
          OpcodeHash.hash16("item_second_" + i),
          TYPE_REMAIN_STAGE_CONDITION,
          "item_second_" + i);
      String stageId = QuestCodec.readString(reader);
      int clearCount = (int) reader.u32();
      reader.u32();
      if (!key.equals(stageId)) {
        throw new IllegalArgumentException("Stage key mismatch: " + key + " != " + stageId);
      }
      stages.put(stageId, clearCount);
    }
    return stages;
  }

  private static void expectEmptyContainer(PacketReader reader, String field, int typeTag) {
    expectHeader(reader, OpcodeHash.hash16(field), typeTag, field);
    if (reader.u32() != 0L) {
      throw new IllegalArgumentException("Expected empty container for " + field);
    }
  }

  private static void expectHeader(
      PacketReader reader, int expectedField, int expectedType, String label) {
    int actualField = reader.u16();
    int actualType = reader.u16();
    if (actualField != expectedField || actualType != expectedType) {
      throw new IllegalArgumentException(
          "Header mismatch for " + label + ": got (" + actualField + "," + actualType + ")");
    }
  }
}
