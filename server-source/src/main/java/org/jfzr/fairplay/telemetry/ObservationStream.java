// 【模块职责】把回放测量窗与已授权运动样本转换成复核读数。
// 【上游入口与下游输出】离线回放调用 add；将运动创新、间隔、伤害和金币速率交给监视器。
// 【线程模型与不变量】同一所有者串行提交与读取，不持有网络、凭据或持久化句柄。
// 【安全修改指南（供人类与轻量 AI 阅读）】窗口不授予施法或交易许可，检查迟到和空窗不计数。

package org.jfzr.fairplay.telemetry;

import java.util.Optional;
import org.jfzr.fairplay.telemetry.MotionFilter.Frame;
import org.jfzr.fairplay.telemetry.MotionFilter.Innovation;
import org.jfzr.fairplay.telemetry.SplitCalibration.Reading;
import org.jfzr.physics.Vec;

/**
 * Adapter for replayed, authority-computed telemetry. A mark represents one completed measurement
 * window, not a permission to perform a cast or an economy transaction. Inputs are in seconds,
 * damage/s, gold/s. No network, credentials or persistence handles. The owner of the observation
 * epoch serializes add and inspect on the same thread.
 */
public final class ObservationStream {
  public record Window(double interval, double damageRate, double goldRate) {
    public Window {
      if (!(interval >= 0 && damageRate >= 0 && goldRate >= 0)
          || !Double.isFinite(interval + damageRate + goldRate)) {
        throw new IllegalArgumentException("Invalid completed window");
      }
    }
  }

  private final MotionFilter.Dynamics dynamics;
  private MotionFilter filter;
  private final SequentialMonitor monitor;
  private final String profession;
  private long lastEventNanos;
  private long droppedFrames;

  public ObservationStream(
      SplitCalibration calibration,
      MotionFilter.Dynamics dynamics,
      Vec origin,
      Vec velocity,
      long epochNanos) {
    this.dynamics = dynamics;
    profession = calibration.profession();
    monitor = new SequentialMonitor(calibration);
    filter = new MotionFilter(dynamics, origin, velocity, epochNanos);
    lastEventNanos = epochNanos;
  }

  public void resetMotionEpoch(Vec origin, Vec velocity, long epochNanos) {
    filter = new MotionFilter(dynamics, origin, velocity, epochNanos);
    lastEventNanos = epochNanos;
  }

  public Optional<Innovation> add(Frame frame, Window sample) {
    if (monitor.observations() >= SequentialMonitor.HORIZON || sample == null) {
      throw new IllegalStateException("Missing window or exhausted error budget");
    }
    if (frame == null) {
      throw new IllegalArgumentException("Missing motion frame");
    }
    Optional<Innovation> update = filter.observe(frame);
    if (update.isPresent()) {
      lastEventNanos = frame.eventNanos();
      double distance = update.get().squaredDistance();
      monitor.add(
          profession, new Reading(distance, sample.interval, sample.damageRate, sample.goldRate));
    } else if (filter.lastObserveReanchored()) {
      lastEventNanos = frame.eventNanos();
      monitor.addWindowOnly(profession, sample.interval, sample.damageRate, sample.goldRate);
    } else {
      droppedFrames++;
    }
    return update;
  }

  public void addWindowOnly(Window sample) {
    if (monitor.observations() >= SequentialMonitor.HORIZON || sample == null) {
      throw new IllegalStateException("Missing window or exhausted error budget");
    }
    monitor.addWindowOnly(profession, sample.interval, sample.damageRate, sample.goldRate);
  }

  public Optional<Innovation> addMotion(Frame frame, double interval) {
    if (monitor.observations() >= SequentialMonitor.HORIZON) {
      throw new IllegalStateException("Exhausted error budget");
    }
    if (frame == null || !(interval >= 0.0) || !Double.isFinite(interval)) {
      throw new IllegalArgumentException("Invalid motion frame or interval");
    }
    Optional<Innovation> update = filter.observe(frame);
    if (update.isPresent()) {
      lastEventNanos = frame.eventNanos();
      monitor.addMotionOnly(profession, update.get().squaredDistance(), interval);
    } else {
      droppedFrames++;
    }
    return update;
  }

  public Optional<Innovation> addMotionOnly(Frame frame, double intervalSec) {
    return addMotion(frame, intervalSec);
  }

  public Optional<Innovation> observeMotionOnly(Frame frame) {
    if (monitor.observations() == SequentialMonitor.HORIZON) {
      throw new IllegalStateException("Exhausted error budget");
    }
    if (frame == null) {
      throw new IllegalArgumentException("Missing motion frame");
    }
    Optional<Innovation> update = filter.observe(frame);
    if (update.isPresent()) {
      lastEventNanos = frame.eventNanos();
      monitor.addMotionOnly(profession, update.get().squaredDistance());
    } else {
      droppedFrames++;
    }
    return update;
  }

  public Optional<Innovation> addMotion(Frame frame) {
    if (monitor.observations() == SequentialMonitor.HORIZON) {
      throw new IllegalStateException("Exhausted error budget");
    }
    if (frame == null) {
      throw new IllegalArgumentException("Missing motion frame");
    }
    Optional<Innovation> update = filter.observe(frame);
    if (update.isPresent()) {
      double interval = (frame.eventNanos() - lastEventNanos) * 1e-9;
      lastEventNanos = frame.eventNanos();
      monitor.addMotionOnly(profession, update.get().squaredDistance(), interval);
    } else {
      droppedFrames++;
    }
    return update;
  }

  public void resyncFilter(Vec origin, Vec velocity, long epochNanos) {
    filter = new MotionFilter(dynamics, origin, velocity, epochNanos);
    lastEventNanos = epochNanos;
  }

  public void recordExtremeMotionTail() {
    monitor.recordExtremeMotionTail(profession);
  }

  public boolean lastObserveReanchored() {
    return filter.lastObserveReanchored();
  }

  public long lastEventNanos() {
    return filter.lastEventNanos();
  }

  public long lastReceiptNanos() {
    return filter.lastReceiptNanos();
  }

  public long droppedFrames() {
    return droppedFrames;
  }

  public SequentialMonitor monitor() {
    return monitor;
  }
}
