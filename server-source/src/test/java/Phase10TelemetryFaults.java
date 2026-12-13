import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.telemetry.MotionFilter.Frame;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ObservationStream.Window;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SequentialMonitor.Trace;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.fairplay.telemetry.SplitCalibration.Metric;
import org.jfzr.physics.Vec;

/**
 * Synthetic sensor and counter faults. No gameplay packets or live entities. All streams run for
 * the same post-change length; a miss is retained, not censored. Directional first passage is
 * checked separately from family-wide review selection.
 */
final class Phase10TelemetryFaults {
  static final int TRIALS = 192;
  static final int POST_CHANGE = 96;

  private enum Scenario {
    SENSOR_SCATTER(Metric.MOTION, true, 1, 0),
    CONSTANT_SENSOR(Metric.MOTION, false, 1, 0),
    COMPRESSED_TIME(Metric.INTERVAL, false, 0.94, 0),
    EXPANDED_TIME(Metric.INTERVAL, true, 0.87, 0),
    GAIN_BIAS(Metric.DPS, true, 0.82, 0),
    COUNTER_STALL(Metric.DPS, false, 0.74, 0),
    HIGH_YIELD(Metric.YIELD, true, 0.93, 0),
    MISSING_REVENUE(Metric.YIELD, false, 0.71, 0),
    DELAYED_GAIN(Metric.DPS, true, 0.78, 48),
    DELAYED_CLOCK(Metric.INTERVAL, true, 0.68, 48);

    final Metric metric;
    final boolean positive;
    final double mixture;
    final int steady;

    Scenario(Metric metric, boolean positive, double mixture, int steady) {
      this.metric = metric;
      this.positive = positive;
      this.mixture = mixture;
      this.steady = steady;
    }

    Window perturb(Window baseline) {
      return switch (metric) {
        case MOTION -> baseline;
        case DPS -> new Window(baseline.interval(), positive ? 1e9 : 0, baseline.goldRate());
        case INTERVAL -> new Window(positive ? 1e6 : 0, baseline.damageRate(), baseline.goldRate());
        case YIELD -> new Window(baseline.interval(), baseline.damageRate(), positive ? 1e6 : 0);
      };
    }
  }

  private static final class Trial {
    private final Scenario scenario;
    private final Phase10TelemetryFixtures.Profile profile;
    private final SplitCalibration calibration;
    private final ObservationStream stream;
    private final Random random;
    private int tailCount;
    private double earlyEvidence;

    Trial(
        Scenario scenario,
        Phase10TelemetryFixtures.Profile profile,
        SplitCalibration calibration,
        Random random) {
      this.scenario = scenario;
      this.profile = profile;
      this.calibration = calibration;
      this.random = random;
      stream = new ObservationStream(calibration, profile.model(), Vec.ZERO, Vec.ZERO, 0);
    }

    Trace targetEvidence() {
      return stream.monitor().traces().stream()
          .filter(mark -> mark.metric() == scenario.metric && mark.upper() == scenario.positive)
          .findFirst()
          .orElseThrow();
    }

    void apply(int tick) {
      boolean changed = tick > scenario.steady;
      boolean fault = changed && random.nextDouble() < scenario.mixture;
      int rtt = random.nextInt(301) + 150;
      long time = tick * 16_666_667L;
      long arrival = time + 160_000_000L;
      Vec measurement = sensor(tick, fault, rtt);
      Frame frame = new Frame(tick, time, arrival, rtt, measurement, Vec.ZERO);
      Window normal = profile.mark(tick, random);
      Window observed = fault ? scenario.perturb(normal) : normal;
      double energy = stream.add(frame, observed).orElseThrow().squaredDistance();
      if (changed && tail(observed, energy)) {
        tailCount++;
      }
      if (tick == scenario.steady + 12) {
        earlyEvidence = evidence(stream.monitor());
      }
    }

    private boolean tail(Window mark, double motion) {
      double value =
          switch (scenario.metric) {
            case MOTION -> motion;
            case INTERVAL -> mark.interval();
            case DPS -> mark.damageRate();
            case YIELD -> mark.goldRate();
          };
      var limits = calibration.interval(scenario.metric);
      return scenario.positive ? value > limits.high() : value < limits.low();
    }

    private Vec sensor(int tick, boolean fault, int rtt) {
      if (fault && scenario.metric == Metric.MOTION) {
        if (scenario == Scenario.CONSTANT_SENSOR) {
          return Vec.ZERO;
        }
        double sign = tick % 2 == 0 ? 1 : -1;
        return new Vec(sign * 2, 0, 0);
      }
      double jitter = 0.012 + 0.00006 * rtt;
      Vec whiteNoise = new Vec(random.nextGaussian(), random.nextGaussian(), random.nextGaussian());
      return whiteNoise.scale(jitter);
    }
  }

  private Phase10TelemetryFaults() {}

  static double evidence(SequentialMonitor stream) {
    double minimum = 1;
    for (Trace trace : stream.traces()) {
      minimum = Math.min(minimum, trace.p());
    }
    return -Math.log(minimum) / Math.log(2);
  }

  static void run(
      Path output,
      List<Phase10TelemetryFixtures.Profile> profiles,
      List<SplitCalibration> calibration)
      throws IOException {
    Random random = new Random(0x42ac15a5L);
    List<SequentialMonitor> population = new ArrayList<>();
    try (PrintWriter rows =
        new PrintWriter(Files.newBufferedWriter(output.resolve("faults.tsv")))) {
      rows.println(
          "scenario\ttrial\tsteady\tmixture\ttail_fraction\tdelay\tbits_at_12\tbits_final");
      for (Scenario scenario : Scenario.values()) {
        for (int index = 0; index < TRIALS; index++) {
          int group = index % profiles.size();
          Trial trial = new Trial(scenario, profiles.get(group), calibration.get(group), random);
          evaluate(index, trial, rows);
          population.add(trial.stream.monitor());
        }
      }
      if (rows.checkError()) {
        throw new IOException("Fault report incomplete");
      }
    }
    var report = FairPlayEnforcementEngine.reviewTelemetry(population);
    if (report.reviewStreams() != population.size()) {
      throw new AssertionError("Family aggregation missed a synthetic change: " + report);
    }
    Files.writeString(output.resolve("fault_family.txt"), report.toString() + "\n");
  }

  private static void evaluate(int index, Trial trial, PrintWriter rows) {
    Scenario scenario = trial.scenario;
    for (int tick = 1; tick <= scenario.steady + POST_CHANGE; tick++) {
      trial.apply(tick);
    }
    Trace target = trial.targetEvidence();
    int delay = target.firstReview() - scenario.steady;
    double tailFrequency = trial.tailCount / (double) POST_CHANGE;
    rows.println(
        scenario
            + "\t"
            + index
            + "\t"
            + scenario.steady
            + "\t"
            + scenario.mixture
            + "\t"
            + tailFrequency
            + "\t"
            + delay
            + "\t"
            + trial.earlyEvidence
            + "\t"
            + evidence(trial.stream.monitor()));
    if (delay <= 0) {
      throw new AssertionError("Premature or missing signal " + scenario + ": " + target);
    }
  }
}
