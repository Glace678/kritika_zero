import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import org.jfzr.admin.AdminSupport;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.MotionFilter.Dynamics;
import org.jfzr.fairplay.telemetry.MotionFilter.Frame;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.fairplay.telemetry.SplitCalibration.Metric;
import org.jfzr.fairplay.telemetry.SplitCalibration.Reading;
import org.jfzr.physics.Vec;

/**
 * Read-only statistical validation. All marks are generated locally, with no production identities.
 * The only database is a fresh query-only SQLite memory fixture. Exact linear noise is a separate
 * goodness-of-fit check, not a fitted player replay.
 */
public final class Phase10TelemetryRegression {
  private static final int PLAYERS = 2000;
  private final List<SequentialMonitor> group = new ArrayList<>();
  private final List<SplitCalibration> banks = new ArrayList<>();
  private final Phase10TelemetryFixtures.LossCounters stats =
      new Phase10TelemetryFixtures.LossCounters();
  private final int[] outside = new int[Metric.values().length];

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path output = Path.of(args[1]);
    Files.createDirectories(output);
    var profiles = Phase10TelemetryFixtures.profiles(Path.of(args[0]));
    var experiment = new Phase10TelemetryRegression();
    experiment.contracts();
    experiment.linearOracle(output);
    experiment.referenceProfiles(profiles);
    experiment.observeCohort(output, profiles);
    experiment.publish(output);
    Phase10TelemetryFaults.run(output, profiles, experiment.banks);
    System.out.println(
        "PASS 2000 legal streams and 10 x "
            + Phase10TelemetryFaults.TRIALS
            + " independent fault streams; anonymous review only");
  }

  private void referenceProfiles(List<Phase10TelemetryFixtures.Profile> profiles) {
    long seed = 202612130000L;
    for (var profile : profiles) {
      banks.add(Phase10TelemetryFixtures.calibrate(profile, seed++));
    }
  }

  private void observeCohort(Path output, List<Phase10TelemetryFixtures.Profile> profiles)
      throws Exception {
    Random random = new Random(0x23525f34L);
    try (var result = new PrintWriter(Files.newBufferedWriter(output.resolve("legal.tsv")))) {
      result.println("profile\tloss\taccepted\tbits_at_12\tbits_final\treview");
      for (int player = 0; player < PLAYERS; player++) {
        int index = player % profiles.size();
        var profile = profiles.get(index);
        double loss = (player % 81) / 1000.0;
        var stream =
            new ObservationStream(banks.get(index), profile.model(), Vec.ZERO, Vec.ZERO, 0);
        double early = trajectory(profile, stream, index, loss, random);
        var monitor = stream.monitor();
        require(monitor.observations() >= 12, "Insufficient legal observations");
        group.add(monitor);
        result.println(
            profile.id()
                + "\t"
                + loss
                + "\t"
                + monitor.observations()
                + "\t"
                + early
                + "\t"
                + Phase10TelemetryFaults.evidence(monitor)
                + "\t"
                + monitor.review());
      }
      require(!result.checkError(), "Incomplete legal replay");
    }
  }

  private double trajectory(
      Phase10TelemetryFixtures.Profile profile,
      ObservationStream stream,
      int index,
      double loss,
      Random random) {
    var queue = Phase10TelemetryFixtures.arrivals(profile, random, loss, stats);
    stats.classes.add(profile.id());
    double early = Double.NaN;
    for (Frame delivery : queue) {
      var mark = profile.mark(stream.monitor().observations(), random);
      var update = stream.add(delivery, mark);
      if (update.isEmpty()) {
        stats.stale++;
        continue;
      }
      var motion = update.get();
      stats.minPivot = Math.min(stats.minPivot, motion.minimumPivot());
      stats.received++;
      stats.skipped += motion.missing();
      var reading =
          new Reading(
              motion.squaredDistance(), mark.interval(), mark.damageRate(), mark.goldRate());
      for (Metric metric : Metric.values()) {
        if (!banks.get(index).interval(metric).contains(reading.value(metric))) {
          outside[metric.ordinal()]++;
        }
      }
      if (stream.monitor().observations() == 12) {
        early = Phase10TelemetryFaults.evidence(stream.monitor());
      }
    }
    return early;
  }

  private void publish(Path output) throws Exception {
    var family = FairPlayEnforcementEngine.reviewTelemetry(group);
    require(group.size() == PLAYERS && stats.classes.size() == 32, "Incomplete population");
    require(
        stats.minPivot > 0 && stats.stale > 0 && stats.retried > 0,
        "No jitter/reordering coverage");
    require(
        stats.minRtt == 150 && stats.maxRtt == 450 && stats.minFps == 30 && stats.maxFps == 240,
        "Range coverage");
    require(
        stats.attempts - stats.lost + stats.retried == stats.received + stats.stale,
        "Packet accounting");
    require(
        family.reviewStreams() == 0
            && family.observed() == 0
            && family.bh() == 0
            && family.by() == 0,
        "Unexpected statistical alert " + family);
    var summary = new LinkedHashMap<String, Object>();
    summary.put("profiles", stats.classes);
    summary.put("players", family.streams());
    summary.put("tested_signed_channels", family.tested());
    summary.put("first_passages", family.observed());
    summary.put("bh", family.bh());
    summary.put("by", family.by());
    summary.put("reviewed", family.reviewStreams());
    summary.put("ban_row_change", verifyLedger(family));
    summary.put("minimum_schur_pivot", stats.minPivot);
    summary.put("fps", List.of(stats.minFps, stats.maxFps));
    summary.put("rtt_ms", List.of(stats.minRtt, stats.maxRtt));
    summary.put("configured_loss", List.of(0, 0.08));
    summary.put("attempts", stats.attempts);
    summary.put("lost", stats.lost);
    summary.put("retried", stats.retried);
    summary.put("accepted", stats.received);
    summary.put("stale", stats.stale);
    summary.put("skipped_sequence_numbers", stats.skipped);
    var coverage = new LinkedHashMap<String, Double>();
    for (Metric metric : Metric.values()) {
      coverage.put(metric.name(), 1.0 - outside[metric.ordinal()] / (double) stats.received);
    }
    summary.put("empirical_split_coverage", coverage);
    Files.writeString(output.resolve("population.json"), AdminSupport.json(summary) + "\n");
    System.out.println(AdminSupport.json(summary));
  }

  private static long verifyLedger(ReviewFamily.Report family) throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        var statement = connection.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
      var receipt = FairPlayBanStore.observeOnly(connection, family);
      require(
          receipt.telemetry().equals(family) && receipt.existingRows() == 0,
          "Unexpected ledger state");
      try (var rows =
          statement.executeQuery("SELECT total_changes(),count(*) FROM sqlite_master")) {
        require(
            rows.next() && rows.getLong(1) == 0 && rows.getLong(2) == 0, "Shadow path wrote state");
      }
      statement.execute("PRAGMA query_only=OFF");
      statement.execute("CREATE TABLE p9_fairplay_bans(id INTEGER PRIMARY KEY)");
      statement.execute("PRAGMA query_only=ON");
      require(
          FairPlayBanStore.observeOnly(connection, family).existingRows() == 0, "Nonempty fixture");
      return receipt.existingRows();
    }
  }

  private static Vec normal(Random random) {
    return new Vec(random.nextGaussian(), random.nextGaussian(), random.nextGaussian());
  }

  private void linearOracle(Path output) throws Exception {
    Random random = new Random(17057561);
    Vec position = normal(random).scale(1e-6);
    Vec velocity = normal(random).scale(1e-6);
    MotionFilter filter = new MotionFilter(new Dynamics(30, 0, 1), Vec.ZERO, Vec.ZERO, 0);
    long clock = 0;
    try (var trace = new PrintWriter(Files.newBufferedWriter(output.resolve("linear.tsv")))) {
      trace.println("ns\tx\ty\tz\tvariance\td2\tpx\tpy\tpz\tvx\tvy\tvz\tpivot");
      for (int tick = 1; tick <= 100_000; tick++) {
        long nanos = 4_500_000L + random.nextInt(28_000_000);
        clock += nanos;
        double dt = nanos * 1e-9;
        Vec dv = normal(random).scale(Math.sqrt(dt));
        // Simulate integrated continuous noise independently of the filter algebra.
        Vec extra = normal(random).scale(Math.sqrt(dt * dt * dt / 12));
        position = position.add(velocity.scale(dt)).add(dv.scale(dt / 2)).add(extra);
        velocity = velocity.add(dv);
        double rtt = 150 + random.nextInt(301);
        long received = clock + 165_000_000;
        var sample = new Frame(tick, clock, received, rtt, position, Vec.ZERO);
        double variance = sample.variance(0);
        Vec measured = position.add(normal(random).scale(Math.sqrt(variance)));
        var reading = new Frame(tick, clock, received, rtt, measured, Vec.ZERO);
        var update = filter.observe(reading).orElseThrow();
        require(update.minimumPivot() > 0, "Non-positive Schur pivot");
        trace.println(
            clock
                + "\t"
                + columns(measured)
                + "\t"
                + variance
                + "\t"
                + update.squaredDistance()
                + "\t"
                + columns(update.position())
                + "\t"
                + columns(update.velocity())
                + "\t"
                + update.minimumPivot());
      }
      require(!trace.checkError(), "Truncated innovation trace");
    }
  }

  private static String columns(Vec vector) {
    return vector.x() + "\t" + vector.y() + "\t" + vector.z();
  }

  private void contracts() {
    var trainer = new SplitCalibration.Trainer("tied");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      trainer.add(new Reading(0, 1, 2, 3));
    }
    var tied = trainer.freeze();
    require(tied.tailProbability(Metric.DPS, 2, true) == 1, "Tied upper rank");
    require(tied.tailProbability(Metric.DPS, 2, false) == 1, "Tied lower rank");
    require(tied.tailProbability(Metric.DPS, 3, true) == 1.0 / 4096, "Plus-one rank");
    var family = ReviewFamily.select(new double[] {0.025, 0.025, 1}, 0.05, false);
    require(family[0] && family[1] && !family[2], "BH step-up and ties");
    var dependent = ReviewFamily.select(new double[] {0.025, 0.025, 1}, 0.05, true);
    require(!dependent[0] && !dependent[1] && !dependent[2], "BY dependence correction");
    var stream = new SequentialMonitor(tied);
    for (int i = 0; i < SequentialMonitor.HORIZON; i++) {
      stream.add("tied", new Reading(0, 1, 2, 3));
    }
    require(!stream.review(), "Exact ties must not count as anomalies");
    try {
      stream.add("tied", new Reading(0, 1, 2, 3));
      throw new AssertionError("Unbudgeted epoch accepted");
    } catch (IllegalStateException expected) {
      require(stream.observations() == SequentialMonitor.HORIZON, "Exhaustion changed state");
    }
    var filter = new MotionFilter(new Dynamics(3, 0, 1), Vec.ZERO, Vec.ZERO, 0);
    var frame = new Frame(1, 1, 17, 210, Vec.ZERO, Vec.ZERO);
    require(
        filter.observe(frame).isPresent() && filter.observe(frame).isEmpty(),
        "Duplicate acceptance");
    invalidMotion(filter);
    motionStabilityContracts();
    staleWindowContracts(tied);
  }

  private void invalidMotion(MotionFilter filter) {
    try {
      filter.observe(new Frame(2, 2, 18, 400, new Vec(Double.MAX_VALUE, 0, 0), Vec.ZERO));
      throw new AssertionError("Overflow not rejected");
    } catch (ArithmeticException expected) {
      var next = new Frame(2, 2, 18, 400, Vec.ZERO, Vec.ZERO);
      require(
          filter.observe(next).orElseThrow().minimumPivot() > 0, "Partial mutation after overflow");
    }
  }

  private void motionStabilityContracts() {
    var dragged = new MotionFilter(new Dynamics(32, 0.002, 1.0), Vec.ZERO, Vec.ZERO, 0);
    var zeroSeq = dragged.observe(new Frame(0, 16_666_667L, 176_666_667L, 160, Vec.ZERO, Vec.ZERO));
    require(zeroSeq.isPresent() && zeroSeq.get().missing() == 0L, "Sequence 0 first frame rejected");
    try {
      dragged.observe(
          new Frame(Long.MAX_VALUE, 33_333_334L, 193_333_334L, 160, Vec.ZERO, Vec.ZERO));
      throw new AssertionError("Long.MAX_VALUE sequence not rejected");
    } catch (IllegalArgumentException expected) {
      var afterMax =
          dragged.observe(new Frame(1, 33_333_334L, 193_333_334L, 160, Vec.ZERO, Vec.ZERO));
      require(afterMax.isPresent() && afterMax.get().missing() == 0L, "Sequence locked by max");
    }
    boolean jumpRejected = false;
    try {
      dragged.observe(
          new Frame(2, 50_000_001L, 210_000_001L, 160, new Vec(1e12, 0, 0), Vec.ZERO));
    } catch (ArithmeticException expected) {
      jumpRejected = true;
    }
    require(jumpRejected, "Adversarial 1e12 jump not rejected before commit");
    for (int step = 3; step <= 12; step++) {
      long eventNanos = step * 16_666_667L;
      var update =
          dragged.observe(
              new Frame(step, eventNanos, eventNanos + 160_000_000L, 160, Vec.ZERO, Vec.ZERO));
      require(
          update.isPresent() && update.get().minimumPivot() > 0,
          "Subsequent normal frame failed after jump at step " + step);
    }
    var highDrag = new MotionFilter(new Dynamics(32, 0.5, 1.0), Vec.ZERO, new Vec(1000, 0, 0), 0);
    for (int step = 1; step <= 10; step++) {
      long eventNanos = step * 50_000_000L;
      var update =
          highDrag.observe(
              new Frame(step, eventNanos, eventNanos + 160_000_000L, 160, Vec.ZERO, Vec.ZERO));
      require(
          update.isPresent() && update.get().minimumPivot() > 0,
          "Semi-implicit drag diverged at step " + step);
    }
  }

  private void staleWindowContracts(SplitCalibration tied) {
    var stream =
        new ObservationStream(tied, new Dynamics(32, 0.002, 1.0), Vec.ZERO, Vec.ZERO, 0);
    var anchor = new Frame(10, 100_000_000L, 260_000_000L, 160, Vec.ZERO, Vec.ZERO);
    require(
        stream.add(anchor, new ObservationStream.Window(1, 2, 3)).isPresent(),
        "Anchor frame not accepted");
    for (int i = 1; i <= 20; i++) {
      var stale = new Frame(5, 50_000_000L, 260_000_000L + i, 160, Vec.ZERO, Vec.ZERO);
      var extreme = new ObservationStream.Window(1, 1e9, 1e6);
      require(stream.add(stale, extreme).isEmpty(), "Stale motion frame unexpectedly accepted");
    }
    require(stream.monitor().observations() == 1, "Stale frames must not consume observation budget");
    require(stream.droppedFrames() == 20L, "Stale frames not tracked in droppedFrames");
    require(!stream.monitor().review(), "Stale frames must not advance review state");
  }
}
