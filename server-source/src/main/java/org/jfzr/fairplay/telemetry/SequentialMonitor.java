// 【模块职责】为单条匿名观测流累计有限时期的顺序统计。
// 【上游入口与下游输出】ObservationStream 提交职业读数和冻结校准，ReviewFamily 读取 Trace。
// 【线程模型与不变量】Wald 停止后不可复启，Page 独立运行；更新预算须新时期。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查 TELEMETRY_PROOF.md 的误差账，不将似然指数转为玩家罚分。

package org.jfzr.fairplay.telemetry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.jfzr.fairplay.telemetry.SplitCalibration.Interval;
import org.jfzr.fairplay.telemetry.SplitCalibration.Metric;
import org.jfzr.fairplay.telemetry.SplitCalibration.Reading;

/**
 * Finite-epoch review statistics for one anonymous stream. Scores are log2 likelihood ratios, not
 * player penalties. Each sign has a stopped Wald test and a reflected Page test. Never restart a
 * stopped test or extend an epoch without a new error budget. The conditional tail hypotheses and
 * multiplicity accounting are in TELEMETRY_PROOF.md.
 */
public final class SequentialMonitor {
  public static final int HORIZON = 4096;
  public static final int UPPER = 40;
  public static final int LOWER = -10;
  public static final int CHANGE = 52;
  public static final int MAX_PLAYERS = 2000;
  private static final Metric[] CHANNELS = Metric.values();

  public record Trace(Metric metric, boolean upper, int wald, int page, int firstReview, double p) {
    public boolean review() {
      return firstReview != 0;
    }
  }

  private static final class Side {
    private int wald;
    private int page;
    private int topWald;
    private int topPage;
    private int firstReview;

    void add(boolean inTail, int tick) {
      // p0=1/31 and p1=16/31 give log2 increments +4 and -1 exactly.
      int step = inTail ? 4 : -1;
      if (wald < UPPER && wald > LOWER) {
        wald += step;
        topWald = Math.max(wald, topWald);
      }
      page = Math.max(0, page + step);
      topPage = Math.max(page, topPage);
      if (firstReview == 0 && (wald >= UPPER || page >= CHANGE)) {
        firstReview = tick;
      }
    }

    double anytimeP() {
      // The Page path is a maximum over at most HORIZON possible change starts.
      double stopped = Math.scalb(1.0, -topWald);
      double restarted = Math.scalb((double) HORIZON, -topPage);
      double union = 2 * Math.min(stopped, restarted);
      return Math.min(1.0, Math.max(Double.MIN_NORMAL, union));
    }

    void triggerExtremeTail(int tick) {
      wald = Math.max(wald, UPPER);
      topWald = Math.max(topWald, wald);
      page = Math.max(page, CHANGE);
      topPage = Math.max(topPage, page);
      if (firstReview == 0) {
        firstReview = tick;
      }
    }

    Side copy() {
      Side clone = new Side();
      clone.wald = wald;
      clone.page = page;
      clone.topWald = topWald;
      clone.topPage = topPage;
      clone.firstReview = firstReview;
      return clone;
    }

    Trace trace(Metric metric, boolean upper) {
      return new Trace(metric, upper, wald, page, firstReview, anytimeP());
    }
  }

  private final SplitCalibration calibration;
  private final Side[] minus = new Side[CHANNELS.length];
  private final Side[] plus = new Side[CHANNELS.length];
  private final boolean frozen;
  private int count;

  public SequentialMonitor(SplitCalibration calibration) {
    this.calibration = Objects.requireNonNull(calibration);
    this.frozen = false;
    Arrays.setAll(minus, ignored -> new Side());
    Arrays.setAll(plus, ignored -> new Side());
  }

  private SequentialMonitor(SequentialMonitor source) {
    this.calibration = source.calibration;
    this.frozen = true;
    this.count = source.count;
    for (int index = 0; index < CHANNELS.length; index++) {
      this.minus[index] = source.minus[index].copy();
      this.plus[index] = source.plus[index].copy();
    }
  }

  public void add(String profession, Reading reading) {
    if (frozen || !calibration.profession().equals(profession) || count >= HORIZON || reading == null) {
      throw new IllegalStateException("Start a separately budgeted class epoch");
    }
    count++;
    for (Metric metric : CHANNELS) {
      recordChannel(metric, reading.value(metric));
    }
  }

  public void addMotionOnly(String profession, double motion, double interval) {
    if (!calibration.profession().equals(profession) || count >= HORIZON) {
      throw new IllegalStateException("Start a separately budgeted class epoch");
    }
    if (!(motion >= 0 && interval >= 0) || !Double.isFinite(motion + interval)) {
      throw new IllegalArgumentException("Expected finite nonnegative readings");
    }
    count++;
    recordChannel(Metric.MOTION, motion);
    recordChannel(Metric.INTERVAL, interval);
  }

  public void addWindowOnly(
      String profession, double interval, double damageRate, double goldRate) {
    if (frozen || !calibration.profession().equals(profession) || count >= HORIZON) {
      throw new IllegalStateException("Start a separately budgeted class epoch");
    }
    if (!(interval >= 0 && damageRate >= 0 && goldRate >= 0)
        || !Double.isFinite(interval + damageRate + goldRate)) {
      throw new IllegalArgumentException("Expected finite nonnegative readings");
    }
    count++;
    recordChannel(Metric.INTERVAL, interval);
    recordChannel(Metric.DPS, damageRate);
    recordChannel(Metric.YIELD, goldRate);
  }

  public void addMotionOnly(String profession, double motion, double interval) {
    if (frozen || !calibration.profession().equals(profession) || count >= HORIZON) {
      throw new IllegalStateException("Start a separately budgeted class epoch");
    }
    if (!(motion >= 0 && interval >= 0) || !Double.isFinite(motion + interval)) {
      throw new IllegalArgumentException("Expected finite nonnegative readings");
    }
    count++;
    recordChannel(Metric.MOTION, motion);
    recordChannel(Metric.INTERVAL, interval);
  }

  public void addMotionOnly(String profession, double motion) {
    if (frozen || !calibration.profession().equals(profession) || count >= HORIZON) {
      throw new IllegalStateException("Start a separately budgeted class epoch");
    }
    if (!(motion >= 0) || !Double.isFinite(motion)) {
      throw new IllegalArgumentException("Expected finite nonnegative motion");
    }
    count++;
    recordChannel(Metric.MOTION, motion);
  }

  public void addExtremeMotion(
      String profession, double interval, double damageRate, double goldRate) {
    if (frozen || !calibration.profession().equals(profession) || count >= HORIZON) {
      throw new IllegalStateException("Start a separately budgeted class epoch");
    }
    if (!(interval >= 0 && damageRate >= 0 && goldRate >= 0)
        || !Double.isFinite(interval + damageRate + goldRate)) {
      throw new IllegalArgumentException("Expected finite nonnegative readings");
    }
    count++;
    int motionIdx = Metric.MOTION.ordinal();
    minus[motionIdx].add(false, count);
    plus[motionIdx].add(true, count);
    recordChannel(Metric.INTERVAL, interval);
    recordChannel(Metric.DPS, damageRate);
    recordChannel(Metric.YIELD, goldRate);
  }

  public void recordExtremeMotionTail(String profession) {
    if (frozen || !calibration.profession().equals(profession) || count >= HORIZON) {
      throw new IllegalStateException("Start a separately budgeted class epoch");
    }
    count++;
    plus[Metric.MOTION.ordinal()].triggerExtremeTail(count);
  }

  public SequentialMonitor snapshot() {
    return new SequentialMonitor(this);
  }

  private void recordChannel(Metric metric, double observation) {
    int index = metric.ordinal();
    Interval bounds = calibration.interval(metric);
    minus[index].add(observation < bounds.low(), count);
    plus[index].add(observation > bounds.high(), count);
  }

  public List<Trace> traces() {
    List<Trace> result = new ArrayList<>(2 * CHANNELS.length);
    for (Metric channel : CHANNELS) {
      result.add(minus[channel.ordinal()].trace(channel, false));
      result.add(plus[channel.ordinal()].trace(channel, true));
    }
    return List.copyOf(result);
  }

  public boolean review() {
    for (int index = 0; index < CHANNELS.length; index++) {
      if (minus[index].firstReview != 0 || plus[index].firstReview != 0) {
        return true;
      }
    }
    return false;
  }

  public int observations() {
    return count;
  }
}
