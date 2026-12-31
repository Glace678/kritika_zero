/* 【模块职责】将 L024SpecialTimeAttackStore 角色状态组装为 RoleDynamicNativeCodec 的 6 字段登录快照。
 * 【上游入口与下游输出】登录构建 DynamicInfo 时调用，输出与 SpecialTimeAttackMission 线格式完全对齐的映射。
 * 【线程模型与不变量】只读无副作用；跨 06:00 CST 业务日、已过期或空态回落默认全空值，布尔字段严格输出 0L/1L。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 RoleDynamicNativeCodec.java:305-314 后运行 L024TimeAttackLifecycleTest。
 */

package org.jfzr.expansion.l024;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.MissionRecord;
import org.jfzr.expansion.l024.L024SpecialTimeAttackStore.Status;
import org.jfzr.feature.DailyGrants;

/** Builds RoleDynamicNativeCodec-aligned 6-field SpecialTimeAttackMission login snapshots. */
public final class L024RoleMissionSnapshotBuilder {
  public static final String MISSION_FIELD_KEY = "SpecialTimeAttackMission";

  public static final String FIELD_TIME_ATTACK_ID = "TimeAttackId";
  public static final String FIELD_SPENT_FATIGUE = "SpentFatigue";
  public static final String FIELD_IS_COMPLETE = "IsComplete";
  public static final String FIELD_IS_REWARD = "IsReward";
  public static final String FIELD_END_TIME = "EndTime";
  public static final String FIELD_COMPLETED_TIME = "CompletedTime";

  /** Immutable 6-field view aligned 1:1 with Apple::SpecialTimeAttackMissionInfo. */
  public record MissionSnapshot(
      String timeAttackId,
      int spentFatigue,
      boolean isComplete,
      boolean isReward,
      long endTimeMicros,
      long completedTimeMicros) {
    public MissionSnapshot {
      Objects.requireNonNull(timeAttackId, "timeAttackId must not be null");
      if (spentFatigue < 0) {
        throw new IllegalArgumentException("spentFatigue must be non-negative: " + spentFatigue);
      }
      if (endTimeMicros < 0L || completedTimeMicros < 0L) {
        throw new IllegalArgumentException("DateTime micros must be non-negative");
      }
    }

    public static MissionSnapshot empty() {
      return new MissionSnapshot("", 0, false, false, 0L, 0L);
    }
  }

  private L024RoleMissionSnapshotBuilder() {}

  /** Builds a login snapshot from persisted L024 store state at the given authoritative clock time. */
  public static MissionSnapshot buildSnapshot(
      L024SpecialTimeAttackStore store, int characterId, long nowMillis) {
    Objects.requireNonNull(store, "store must not be null");
    Optional<MissionRecord> optional = store.find(characterId);
    if (optional.isEmpty()) {
      return MissionSnapshot.empty();
    }
    MissionRecord record = optional.get();
    String currentBusinessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    if (!currentBusinessDay.equals(record.businessDayCst())) {
      return MissionSnapshot.empty();
    }
    if (record.status() == Status.IDLE
        || record.status() == Status.EXPIRED
        || record.timeAttackId().isEmpty()) {
      return MissionSnapshot.empty();
    }
    if (!record.rewarded() && record.endTimeMs() > 0L && nowMillis >= record.endTimeMs()) {
      return MissionSnapshot.empty();
    }
    return new MissionSnapshot(
        record.timeAttackId(),
        record.spentFatigue(),
        record.complete(),
        record.rewarded(),
        L024SpecialTimeAttackCodec.toAppleDateTimeMicros(record.endTimeMs()),
        L024SpecialTimeAttackCodec.toAppleDateTimeMicros(record.completedTimeMs()));
  }

  /** Converts a MissionSnapshot into the exact 6-field map required by RoleDynamicNativeCodec. */
  public static Map<String, Object> toRoleDynamicMap(MissionSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot must not be null");
    Map<String, Object> fields = new LinkedHashMap<>(8);
    fields.put(FIELD_TIME_ATTACK_ID, snapshot.timeAttackId());
    fields.put(FIELD_SPENT_FATIGUE, (long) snapshot.spentFatigue());
    fields.put(FIELD_IS_COMPLETE, snapshot.isComplete() ? 1L : 0L);
    fields.put(FIELD_IS_REWARD, snapshot.isReward() ? 1L : 0L);
    fields.put(FIELD_END_TIME, snapshot.endTimeMicros());
    fields.put(FIELD_COMPLETED_TIME, snapshot.completedTimeMicros());
    return fields;
  }

  /** Writes the 6-field SpecialTimeAttackMission snapshot directly into a DynamicInfo map. */
  public static MissionSnapshot applyToDynamicInfo(
      Map<String, Object> dynamicInfo,
      L024SpecialTimeAttackStore store,
      int characterId,
      long nowMillis) {
    Objects.requireNonNull(dynamicInfo, "dynamicInfo must not be null");
    MissionSnapshot snapshot = buildSnapshot(store, characterId, nowMillis);
    dynamicInfo.put(MISSION_FIELD_KEY, toRoleDynamicMap(snapshot));
    return snapshot;
  }
}
