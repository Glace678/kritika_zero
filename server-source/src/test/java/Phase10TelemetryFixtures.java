import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.MotionFilter.Dynamics;
import org.jfzr.fairplay.telemetry.MotionFilter.Frame;
import org.jfzr.fairplay.telemetry.ObservationStream.Window;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.fairplay.telemetry.SplitCalibration.Reading;
import org.jfzr.physics.Vec;

/**
 * Reproducible, synthetic marked trajectories, with movement bounds and event windows derived from
 * the user's read-only class and skill tables. A mark summarizes a completed combo; it is not an
 * instruction to send a packet, move a real actor or spend currency. Simulated critical
 * probabilities are explicit scenarios, not production drop rates.
 */
final class Phase10TelemetryFixtures {
  static final int FRAMES = 288;
  static final int CLASSES = 32;
  static final double DEFAULT_DRAG = 0.002;

  record Skill(double intervalSeconds, double attackRate, double growth, int levels) {}

  record Profile(
      String id, double gravity, double jumpHeight, double criticalRate, List<Skill> skills) {
    Dynamics model() {
      return new Dynamics(Math.max(32, 3.0 * gravity), DEFAULT_DRAG, 1.0);
    }

    Window mark(int index, Random random) {
      // Chain a class's own attacks in deterministic rotation, including rank caps.
      Skill skill = skills.get(index % skills.size());
      int levelGain = random.nextInt(skill.levels());
      double interval = skill.intervalSeconds() * (1 + random.nextDouble() * 0.17);
      double critical = random.nextDouble() < criticalRate ? 1.55 : 1;
      double rating = skill.attackRate() + levelGain * skill.growth();
      double damage = rating * critical * (0.94 + 0.12 * random.nextDouble());
      double gold = (45 + jumpHeight) * Math.exp(0.35 * random.nextGaussian());
      return new Window(interval, Math.max(0.01, damage) / interval, gold);
    }

    Vec position(double seconds) {
      double scale = Math.min(6, gravity * 0.28);
      return new Vec(
          scale * (1 - Math.cos(seconds)),
          jumpHeight * 0.48 * (1 - Math.cos(1.6 * seconds)),
          scale * (1 - Math.cos(0.7 * seconds)));
    }

    Vec acceleration(double seconds) {
      double scale = Math.min(6, gravity * 0.28);
      return new Vec(
          scale * Math.cos(seconds),
          jumpHeight * 0.48 * 2.56 * Math.cos(1.6 * seconds),
          scale * 0.49 * Math.cos(0.7 * seconds));
    }
  }

  static final class LossCounters {
    long attempts;
    long lost;
    long retried;
    long stale;
    long received;
    long skipped;
    int minFps = Integer.MAX_VALUE;
    int maxFps;
    int minRtt = Integer.MAX_VALUE;
    int maxRtt;
    double minPivot = Double.POSITIVE_INFINITY;
    final Set<String> classes = new LinkedHashSet<>();
  }

  private Phase10TelemetryFixtures() {}

  static List<Profile> profiles(Path input) throws IOException {
    List<Profile> result = new ArrayList<>();
    for (String row : Files.readAllLines(input)) {
      String[] fields = row.split("\t");
      List<Skill> skills = new ArrayList<>();
      for (String encoded : fields[4].split(";")) {
        String[] values = encoded.split(",");
        skills.add(
            new Skill(
                Double.parseDouble(values[0]),
                Double.parseDouble(values[1]),
                Double.parseDouble(values[2]),
                Integer.parseInt(values[3])));
      }
      result.add(
          new Profile(
              fields[0],
              Double.parseDouble(fields[1]),
              Double.parseDouble(fields[2]),
              Double.parseDouble(fields[3]),
              List.copyOf(skills)));
    }
    if (result.size() != CLASSES
        || result.stream().map(Profile::id).distinct().count() != CLASSES) {
      throw new IllegalArgumentException("Expected 32 distinct profession tables");
    }
    return result;
  }

  static List<Frame> arrivals(Profile profile, Random random, double lossRate, LossCounters stats) {
    List<Frame> queue = new ArrayList<>();
    long timestamp = 0;
    for (int tick = 1; tick <= FRAMES; tick++) {
      int fps = 30 + random.nextInt(211);
      int rtt = 150 + random.nextInt(301);
      stats.attempts++;
      stats.minFps = Math.min(fps, stats.minFps);
      stats.maxFps = Math.max(fps, stats.maxFps);
      stats.minRtt = Math.min(rtt, stats.minRtt);
      stats.maxRtt = Math.max(rtt, stats.maxRtt);
      timestamp += Math.round(1e9 / fps);
      boolean lost = random.nextDouble() < lossRate;
      long delay = rtt * 500_000L + random.nextInt(15_000_001);
      if (lost) {
        stats.lost++;
        if (random.nextBoolean()) {
          continue;
        }
        stats.retried++;
        delay += 1_000_000L * rtt;
      }
      double t = timestamp * 1e-9;
      Vec thrust = profile.acceleration(t);
      Frame skeleton = new Frame(tick, timestamp, timestamp + delay, rtt, Vec.ZERO, thrust);
      double sd = Math.sqrt(skeleton.variance(0));
      Vec error = new Vec(random.nextGaussian(), random.nextGaussian(), random.nextGaussian());
      Vec sample = profile.position(t).add(error.scale(sd));
      queue.add(new Frame(tick, timestamp, timestamp + delay, rtt, sample, thrust));
    }
    queue.sort(Comparator.comparingLong(Frame::receiptNanos));
    return queue;
  }

  static SplitCalibration calibrate(Profile profile, long seed) {
    Random random = new Random(seed);
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer(profile.id);
    int accepted = 0;
    while (accepted < SplitCalibration.SIZE) {
      MotionFilter filter = new MotionFilter(profile.model(), Vec.ZERO, Vec.ZERO, 0);
      List<Frame> arrival =
          arrivals(profile, random, 0.08 * random.nextDouble(), new LossCounters());
      for (Frame frame : arrival) {
        var update = filter.observe(frame);
        if (update.isEmpty()) {
          continue;
        }
        Window mark = profile.mark(accepted, random);
        trainer.add(
            new Reading(
                update.get().squaredDistance(),
                mark.interval(),
                mark.damageRate(),
                mark.goldRate()));
        accepted++;
        if (accepted == SplitCalibration.SIZE) {
          return trainer.freeze();
        }
      }
    }
    throw new AssertionError("Unexpected calibration state");
  }
}
