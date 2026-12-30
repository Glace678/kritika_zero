/* 【模块职责】定义战令免费轨与付费轨的有限静态奖励表，按 (grade, step) 返回固定金币与道具配置。
 * 【上游入口与下游输出】供 BattlePassRewardService.claimAtomic 只读查询，不访问数据库或修改状态。
 * 【线程模型与不变量】类加载时一次性构建不可变映射表，严格限定 grade∈[1,2]、step∈[1,50]，越界返回 null。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整轨表后运行 build.py、BattlePassRoyalAndReturnRegression 与 PhaseDProgressionRegression。
 */

package org.jfzr.feature;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Immutable finite battle-pass reward track table for free (grade=1) and paid (grade=2) tiers. */
final class BattlePassTrackTable {
  static final int FREE_GRADE = 1;
  static final int PAID_GRADE = 2;
  static final int MAX_GRADE = PAID_GRADE;
  static final int MAX_STEP = 50;

  private static final String ENHANCE_STONE = "Event_Bind_EnhanceStone";
  private static final Map<TrackKey, TrackReward> TRACK = buildTrack();

  private record TrackKey(int grade, int step) {}

  record TrackReward(long gold, Map<String, Integer> items) {}

  private BattlePassTrackTable() {}

  static TrackReward lookup(int grade, int step) {
    if (grade < FREE_GRADE || grade > MAX_GRADE || step < 1 || step > MAX_STEP) {
      return null;
    }
    return TRACK.get(new TrackKey(grade, step));
  }

  private static Map<TrackKey, TrackReward> buildTrack() {
    Map<TrackKey, TrackReward> entries = new HashMap<>(MAX_GRADE * MAX_STEP * 2);
    for (int step = 1; step <= MAX_STEP; step++) {
      entries.put(new TrackKey(FREE_GRADE, step), freeRewardFor(step));
      entries.put(new TrackKey(PAID_GRADE, step), paidRewardFor(step));
    }
    return Collections.unmodifiableMap(entries);
  }

  private static TrackReward freeRewardFor(int step) {
    if (step == MAX_STEP) {
      return new TrackReward(5000L, Map.of(ENHANCE_STONE, 5));
    }
    if (step % 10 == 0) {
      return new TrackReward(2000L, Map.of(ENHANCE_STONE, 3));
    }
    if (step % 5 == 0) {
      return new TrackReward(1000L, Map.of(ENHANCE_STONE, 2));
    }
    return new TrackReward(500L, Map.of(ENHANCE_STONE, 1));
  }

  private static TrackReward paidRewardFor(int step) {
    if (step == MAX_STEP) {
      return new TrackReward(10000L, Map.of(ENHANCE_STONE, 10));
    }
    if (step % 10 == 0) {
      return new TrackReward(5000L, Map.of(ENHANCE_STONE, 6));
    }
    if (step % 5 == 0) {
      return new TrackReward(3000L, Map.of(ENHANCE_STONE, 4));
    }
    return new TrackReward(1500L, Map.of(ENHANCE_STONE, 2));
  }
}
