/* 【模块职责】兼容旧 PR861 引用的废弃薄代理，所有隐藏波次编解码均直接转发至 StageDynamicEventPushCodec。
 * 【上游入口与下游输出】仅保留给外部历史调用方平滑迁移；下游 100% 委派至 StageDynamicEventPushCodec。
 * 【线程模型与不变量】无状态纯转发工具类，不持有任何重复编解码实现。
 * 【安全修改指南（供人类与轻量 AI 阅读）】请勿在此类新增协议逻辑，所有修改应在 StageDynamicEventPushCodec 中完成。
 */

package org.jfzr.expansion.l021;

import java.util.List;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;

/**
 * Deprecated thin forwarding proxy to {@link StageDynamicEventPushCodec}.
 *
 * @deprecated Use {@link StageDynamicEventPushCodec} directly.
 */
@Deprecated
public final class StageDynamicEventPushCodec_PR861 {
  public static final int OP_SYNC_MONSTER_WAVE_INFO =
      StageDynamicEventPushCodec.OP_SYNC_MONSTER_WAVE_INFO;
  public static final int OP_CREATE_NPC = StageDynamicEventPushCodec.OP_CREATE_NPC;
  public static final int OP_POP_STAGE_SCHEDULE = StageDynamicEventPushCodec.OP_POP_STAGE_SCHEDULE;
  public static final int OP_SET_POP_STAGE_INFOS =
      StageDynamicEventPushCodec.OP_SET_POP_STAGE_INFOS;
  public static final int OP_SUMMON_NPC_BY_ITEM = StageDynamicEventPushCodec.OP_SUMMON_NPC_BY_ITEM;
  public static final int OP_NOTIFY_INTRUSION = StageDynamicEventPushCodec.OP_NOTIFY_INTRUSION;

  private StageDynamicEventPushCodec_PR861() {}

  public record MonsterWaveInfo(long topPoint, long lastPoint, long lastPlayedDate) {}

  public record PopStageSchedule(
      ContainerPayload startPopStageList, ContainerPayload endPopStageList) {
    public static PopStageSchedule empty() {
      return new PopStageSchedule(
          ContainerPayload.mapOf(List.of()), ContainerPayload.mapOf(List.of()));
    }
  }

  public record CompressedPopStageInfos(
      byte[] buffer, int compressSize, int uncompressSize, byte[] properties) {
    public CompressedPopStageInfos {
      buffer = buffer == null ? new byte[0] : buffer.clone();
      properties = StageDynamicEventWireSupport.normalizeLzmaProperties(properties);
    }

    @Override
    public byte[] buffer() {
      return buffer.clone();
    }

    @Override
    public byte[] properties() {
      return properties.clone();
    }
  }

  public record SummonNpcByItem(
      int result,
      long remainingChallengeCount,
      long reviveLimitCount,
      String playerId,
      String npcId) {}

  public record IntrusionNotice(int intrusionIdHash) {}

  public record CreateNpcSpec(
      String npcId,
      String teamId,
      String defaultActionId,
      String locationId,
      int serial,
      int ownerSerial,
      long hp,
      long maxHp,
      int level,
      float posX,
      float posZ,
      boolean intrusionDropItem) {}

  public static Packet encodeSyncMonsterWaveInfo(MonsterWaveInfo info) {
    StageDynamicEventPushCodec.MonsterWaveInfo mapped =
        info == null
            ? null
            : new StageDynamicEventPushCodec.MonsterWaveInfo(
                info.topPoint(), info.lastPoint(), info.lastPlayedDate());
    return StageDynamicEventPushCodec.encodeSyncMonsterWaveInfo(mapped);
  }

  public static Packet encodePopStageSchedule(PopStageSchedule schedule) {
    StageDynamicEventPushCodec.PopStageSchedule mapped =
        schedule == null
            ? null
            : new StageDynamicEventPushCodec.PopStageSchedule(
                schedule.startPopStageList(), schedule.endPopStageList());
    return StageDynamicEventPushCodec.encodePopStageSchedule(mapped);
  }

  public static Packet encodeSetPopStageInfos(CompressedPopStageInfos infos) {
    StageDynamicEventPushCodec.CompressedPopStageInfos mapped =
        infos == null
            ? null
            : new StageDynamicEventPushCodec.CompressedPopStageInfos(
                infos.buffer(), infos.compressSize(), infos.uncompressSize(), infos.properties());
    return StageDynamicEventPushCodec.encodeSetPopStageInfos(mapped);
  }

  public static Packet encodeSummonNpcByItem(SummonNpcByItem summon) {
    StageDynamicEventPushCodec.SummonNpcByItem mapped =
        summon == null
            ? null
            : new StageDynamicEventPushCodec.SummonNpcByItem(
                summon.result(),
                summon.remainingChallengeCount(),
                summon.reviveLimitCount(),
                summon.playerId(),
                summon.npcId());
    return StageDynamicEventPushCodec.encodeSummonNpcByItem(mapped);
  }

  public static Packet encodeNotifyIntrusion(IntrusionNotice notice) {
    StageDynamicEventPushCodec.IntrusionNotice mapped =
        notice == null ? null : new StageDynamicEventPushCodec.IntrusionNotice(notice.intrusionIdHash());
    return StageDynamicEventPushCodec.encodeNotifyIntrusion(mapped);
  }

  public static Packet encodeCreateNpc(CreateNpcSpec spec) {
    StageDynamicEventPushCodec.CreateNpcSpec mapped =
        spec == null
            ? null
            : new StageDynamicEventPushCodec.CreateNpcSpec(
                spec.npcId(),
                spec.teamId(),
                spec.defaultActionId(),
                spec.locationId(),
                spec.serial(),
                spec.ownerSerial(),
                spec.hp(),
                spec.maxHp(),
                spec.level(),
                spec.posX(),
                spec.posZ(),
                spec.intrusionDropItem());
    return StageDynamicEventPushCodec.encodeCreateNpc(mapped);
  }

  public static PopStageSchedule decodePopStageSchedule(
      byte[] body,
      int keyByteSize,
      int valByteSize,
      boolean hasKeyType16,
      boolean hasValType16) {
    StageDynamicEventPushCodec.PopStageSchedule decoded =
        StageDynamicEventPushCodec.decodePopStageSchedule(
            body, keyByteSize, valByteSize, hasKeyType16, hasValType16);
    return new PopStageSchedule(decoded.startPopStageList(), decoded.endPopStageList());
  }

  public static CompressedPopStageInfos decodeSetPopStageInfos(byte[] body) {
    StageDynamicEventPushCodec.CompressedPopStageInfos decoded =
        StageDynamicEventPushCodec.decodeSetPopStageInfos(body);
    return new CompressedPopStageInfos(
        decoded.buffer(), decoded.compressSize(), decoded.uncompressSize(), decoded.properties());
  }
}
