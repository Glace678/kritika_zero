/* 【模块职责】兼容旧 PR858 引用的废弃薄代理，所有编解码与时间换算均直接转发至 StageDynamicEventPushCodec。
 * 【上游入口与下游输出】仅保留给外部历史调用方平滑迁移；下游 100% 委派至 StageDynamicEventPushCodec。
 * 【线程模型与不变量】无状态纯转发工具类，不持有任何重复编解码实现。
 * 【安全修改指南（供人类与轻量 AI 阅读）】请勿在此类新增协议逻辑，所有修改应在 StageDynamicEventPushCodec 中完成。
 */

package org.jfzr.expansion.l021;

import java.util.List;
import java.util.Map;
import org.jfzr.protocol.Packet;

/**
 * Deprecated thin forwarding proxy to {@link StageDynamicEventPushCodec}.
 *
 * @deprecated Use {@link StageDynamicEventPushCodec} directly.
 */
@Deprecated
public final class StageDynamicEventPushCodec_PR858 {
  public static final int OP_ON_SPECIAL_TIME_ATTACK_CHANGE =
      StageDynamicEventPushCodec.OP_ON_SPECIAL_TIME_ATTACK_CHANGE;
  public static final int OP_START_GUILD_TIME_RECORD =
      StageDynamicEventPushCodec.OP_START_GUILD_TIME_RECORD;
  public static final int OP_RESET_GUILD_TIME_RECORD =
      StageDynamicEventPushCodec.OP_RESET_GUILD_TIME_RECORD;
  public static final int OP_POP_STAGE_CLOSE = StageDynamicEventPushCodec.OP_POP_STAGE_CLOSE;
  public static final int OP_DPS_STAGE_INFOS_CHANGE =
      StageDynamicEventPushCodec.OP_DPS_STAGE_INFOS_CHANGE;

  public static final int TAG_END_TIME = StageDynamicEventPushCodec.TAG_END_TIME;
  public static final int TAG_COMPLETED_TIME = StageDynamicEventPushCodec.TAG_COMPLETED_TIME;
  public static final int TAG_DATETIME_TYPE = StageDynamicEventPushCodec.TAG_DATETIME_TYPE;
  public static final int TAG_CURRENT_POP_STAGE_LIST =
      StageDynamicEventPushCodec.TAG_CURRENT_POP_STAGE_LIST;
  public static final int TAG_MAP_TYPE = StageDynamicEventPushCodec.TAG_MAP_TYPE;
  public static final int TAG_CLOSED_POP_STAGE_LIST =
      StageDynamicEventPushCodec.TAG_CLOSED_POP_STAGE_LIST;
  public static final int TAG_ARRAY_TYPE = StageDynamicEventPushCodec.TAG_ARRAY_TYPE;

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

  public static long toAppleDateTimeMicros(long epochMillis) {
    return StageDynamicEventPushCodec.toAppleDateTimeMicros(epochMillis);
  }

  public static Packet encodeSpecialTimeAttackChange(SpecialTimeAttackChange payload) {
    if (payload == null) {
      return StageDynamicEventPushCodec.encodeSpecialTimeAttackChange(null);
    }
    return StageDynamicEventPushCodec.encodeSpecialTimeAttackChange(
        new StageDynamicEventPushCodec.SpecialTimeAttackChange(
            payload.timeAttackId(),
            payload.changeType(),
            payload.spentFatigue(),
            payload.complete(),
            payload.reward(),
            payload.endTimeMicros(),
            payload.completedTimeMicros()));
  }

  public static SpecialTimeAttackChange decodeSpecialTimeAttackChange(byte[] body) {
    StageDynamicEventPushCodec.SpecialTimeAttackChange decoded =
        StageDynamicEventPushCodec.decodeSpecialTimeAttackChange(body);
    return new SpecialTimeAttackChange(
        decoded.timeAttackId(),
        decoded.changeType(),
        decoded.spentFatigue(),
        decoded.complete(),
        decoded.reward(),
        decoded.endTimeMicros(),
        decoded.completedTimeMicros());
  }

  public static Packet encodeStartGuildTimeRecord() {
    return StageDynamicEventPushCodec.encodeStartGuildTimeRecord();
  }

  public static void decodeStartGuildTimeRecord(byte[] body) {
    StageDynamicEventPushCodec.decodeStartGuildTimeRecord(body);
  }

  public static Packet encodeResetGuildTimeRecord() {
    return StageDynamicEventPushCodec.encodeResetGuildTimeRecord();
  }

  public static void decodeResetGuildTimeRecord(byte[] body) {
    StageDynamicEventPushCodec.decodeResetGuildTimeRecord(body);
  }

  public static Packet encodePopStageClose(PopStageClose payload) {
    StageDynamicEventPushCodec.PopStageClose mapped =
        payload == null
            ? null
            : new StageDynamicEventPushCodec.PopStageClose(
                payload.currentPopStages(), payload.closedPopStages());
    return StageDynamicEventPushCodec.encodePopStageClose(mapped);
  }

  public static PopStageClose decodePopStageClose(byte[] body) {
    StageDynamicEventPushCodec.PopStageClose decoded =
        StageDynamicEventPushCodec.decodePopStageClose(body);
    return new PopStageClose(decoded.currentPopStages(), decoded.closedPopStages());
  }

  public static Packet encodeDpsStageInfosChange(DpsStageInfo payload) {
    StageDynamicEventPushCodec.DpsStageInfo mapped =
        payload == null
            ? null
            : new StageDynamicEventPushCodec.DpsStageInfo(payload.stageId(), payload.dpsPoint());
    return StageDynamicEventPushCodec.encodeDpsStageInfosChange(mapped);
  }

  public static DpsStageInfo decodeDpsStageInfosChange(byte[] body) {
    StageDynamicEventPushCodec.DpsStageInfo decoded =
        StageDynamicEventPushCodec.decodeDpsStageInfosChange(body);
    return new DpsStageInfo(decoded.stageId(), decoded.dpsPoint());
  }
}
