// 【模块职责】从已核实的普通直接发射生成时间边界，不增加技能倍率、段数或额外命中。
// 【上游入口与下游输出】NativeLaunchBook 启动期校验投射表和动作时间；SkillCast 在单位攻速下按单调时钟取段。
// 【线程模型与不变量】只保存相对纳秒值，房间状态只存绝对起点；开始可取，结束不可取，错过的间隔不能同帧补刷。
// 【安全修改指南（供人类与轻量 AI 阅读）】非单位攻速、移动弹、未知几何不外推。服务端的本地时间不等于屏幕延迟。
package org.jfzr.combat;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;

record NativeLaunchClock(long first, long period, long end) {
  static final double MIN_ATTACK_SPEED = 0.5d;
  static final double MAX_ATTACK_SPEED = 2.5d;
  static final long MIN_SCALED_PULSE_NANOS = 25_000_000L;

  static NativeLaunchClock from(NativeShotProfile profile, String start, int budget) {
    require(profile.simpleStationary() && budget == profile.contacts());
    long launch = nanos(start);
    long step = nanos(Float.toString(profile.interval()));
    long active = nanos(Float.toString(profile.duration()));
    require(launch >= 0 && launch < 6_000_000_000L && step > 0 && active > 0 && active <= 6_000_000_000L);
    require(step <= active && launch + active <= 6_000_000_000L && step * (budget - 1L) < active);
    return new NativeLaunchClock(launch, step, launch + active);
  }

  NativeLaunchClock scaled(double attackSpeed) {
    if (attackSpeed == 1.0d) {
      return this;
    }
    require(Double.isFinite(attackSpeed) && attackSpeed > 0.0d);
    double clamped = Math.clamp(attackSpeed, MIN_ATTACK_SPEED, MAX_ATTACK_SPEED);
    long scaledFirst = Math.max(0L, Math.round(first / clamped));
    long scaledPeriod = Math.max(MIN_SCALED_PULSE_NANOS, Math.round(period / clamped));
    long scaledEnd = Math.max(scaledFirst + 1L, Math.round(end / clamped));
    return new NativeLaunchClock(scaledFirst, scaledPeriod, scaledEnd);
  }

  private static long nanos(String seconds) {
    require(seconds.matches("[0-9]{1,2}\\.[0-9]{1,9}"));
    return new BigDecimal(seconds).movePointRight(9).longValueExact();
  }

  static void verify(ResultSet row, NativeShotProfile profile) throws SQLException {
    require(profile.simpleStationary());
    require(Float.parseFloat(row.getString("Speed")) == profile.speed());
    require(Float.parseFloat(row.getString("Duration")) == profile.duration());
    require(Float.parseFloat(row.getString("IntervalSeconds")) == profile.interval());
    require(Integer.parseInt(row.getString("PulseCount")) == profile.contacts());
    require(Integer.parseInt(row.getString("TimeToLive")) == profile.ttl());
    require(profile.actionGroup().equals(row.getString("ActionListId")));
    require(profile.action().equals(row.getString("DefaultActionId")));
    require(profile.shape().equals(row.getString("Collision_Type")));
    String vector = row.getString("Collision_Value");
    if (profile.shape().equals("BOX")) {
      require(vector.startsWith("(") && vector.endsWith(")"));
      vector = vector.substring(1, vector.length() - 1);
    }
    var values = Arrays.stream(vector.split(",", -1)).map(String::trim).map(Double::valueOf).toList();
    require(profile.size().equals(values));
  }

  private static void require(boolean value) {
    if (!value) {
      throw new IllegalArgumentException("Missing or ambiguous native launch timing");
    }
  }
}
