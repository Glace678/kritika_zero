package org.jfzr.feature.dojo;

import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.util.*;
import org.jfzr.admin.AdminSupport;
import org.jfzr.pvp.arena.*;

// 仅为两个匿名、自建席位生成已知输入。与 C++ 对照不共用中间状态、CRC 或计时。
public final class PracticeTimeboxWitness {
  private static final int[] PHASE_X = {1, 0, -1, 0};
  private static final int[] PHASE_Z = {0, 1, 0, -1};

  private static int word(int t, int seat) {
    int phase = (t / 47 + seat) % 4;
    int x = PHASE_X[phase];
    int z = PHASE_Z[phase];
    int button = 0;
    if (t % 53 == 4 + seat) {
      button = DuelTimeline.PARRY;
    }
    if (t % 79 == 18 + seat) {
      button = DuelTimeline.DODGE;
    }
    if (t % 67 == 13 + seat) {
      button = DuelTimeline.SKILL;
    }
    return DuelTimeline.input(x, z, button, 60 + seat * 6, 14);
  }

  static void expect(boolean value, String what) {
    if (!value) {
      throw new IllegalStateException(what);
    }
  }

  private static long allocations() {
    var warm = new PracticeTimebox();
    for (int i = 1; i <= 2600; i++) {
      warm.step(word(i, 0), word(i, 1));
    }
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    if (!bean.isThreadAllocatedMemorySupported()) {
      return -1;
    }
    bean.setThreadAllocatedMemoryEnabled(true);
    long tid = Thread.currentThread().threadId();
    long before = bean.getThreadAllocatedBytes(tid);
    for (int i = 2601; i <= 3600; i++) {
      warm.step(word(i, 0), word(i, 1));
    }
    return bean.getThreadAllocatedBytes(tid) - before;
  }

  private static long fnv(byte[] bytes, int offset, int length) {
    long h = 0xcbf29ce484222325L;
    for (int i = offset; i < offset + length; i++) {
      h ^= bytes[i] & 255;
      h *= 0x100000001b3L;
    }
    return h;
  }

  private static long[] branch(PracticeTimebox room, byte[] external) {
    int stride = DuelTimeline.BYTES;
    byte[] scratch = new byte[stride];
    long before = System.nanoTime();
    long target = room.rewindFrames(180);
    long latency = System.nanoTime() - before;
    expect(target == 540, "three-second target");
    for (int t = 541; t <= 720; t++) {
      room.step(word(t, 0), word(t, 1));
      room.snapshot(t, scratch, 0);
      expect(
          Arrays.equals(scratch, 0, stride, external, (t - 1) * stride, t * stride),
          "restored all preceding owner history");
    }
    room.rewindFrames(180);
    int differs = 0, positional = 0;
    for (int t = 541; t <= 720; t++) {
      int direction = (t / 20) % 2 == 1 ? 1 : -1;
      int button = t % 31 == 1 ? DuelTimeline.DODGE : 0;
      int alternate = DuelTimeline.input(direction, 1, button, 60, 14);
      room.step(alternate, word(t, 1));
      room.snapshot(t, scratch, 0);
      if (!Arrays.equals(scratch, 0, stride, external, (t - 1) * stride, t * stride)) {
        differs++;
      }
      if (!Arrays.equals(scratch, 56, 72, external, (t - 1) * stride + 56, (t - 1) * stride + 72)) {
        positional++;
      }
    }
    expect(
        differs > 0 && positional > 0,
        "counterfactual must diverge in actually simulated position");
    return new long[] {latency, differs, positional};
  }

  public static void main(String[] args) throws Exception {
    var out = Path.of(args[0]);
    var local = Files.createDirectory(out.resolve("synthetic-vault"));
    int stride = DuelTimeline.BYTES;
    var room = new PracticeTimebox();
    var fresh = new DuelTimeline(1, 2);
    byte[] all = new byte[720 * stride],
        external = new byte[all.length],
        scratch = new byte[stride];
    for (int t = 1; t <= 720; t++) {
      expect(
          room.step(word(t, 0), word(t, 1)) && fresh.advance(word(t, 0), word(t, 1)),
          "accepted fixtures");
      room.snapshot(t, all, (t - 1) * stride);
      fresh.snapshot(external, (t - 1) * stride);
      expect(room.hash(t) == fnv(external, (t - 1) * stride, stride), "independent FNV digest");
    }
    expect(Arrays.equals(all, external), "fresh Java owner agrees byte-for-byte");
    var tape = room.save(600);
    String stored;
    try (var index = new PracticeGhostStore(local)) {
      stored = index.save("calibration-600", tape);
    }
    try (var reopened = new PracticeGhostStore(local)) {
      var loaded = reopened.load("calibration-600");
      expect(Arrays.equals(loaded.dlr(), tape.dlr()), "reopen DLR");
      Files.write(out.resolve("original.dlr"), loaded.dlr(), StandardOpenOption.CREATE_NEW);
      Files.write(
          out.resolve("projection.bin"), loaded.projection(), StandardOpenOption.CREATE_NEW);
    }
    Files.write(
        out.resolve("reference.bin"),
        Arrays.copyOfRange(external, 120 * stride, external.length),
        StandardOpenOption.CREATE_NEW);
    long[] checked = branch(room, external);
    var report = new LinkedHashMap<String, Object>();
    report.put("ticks", 720);
    report.put("states_equal_fresh", 720);
    report.put("state_bytes", stride);
    report.put("export_first", tape.first());
    report.put("export_last", tape.last());
    report.put("dlr_bytes", tape.dlr().length);
    report.put("dlr_sha256", stored);
    report.put("projection_sha256", PracticeGhostStore.hash(tape.projection()));
    report.put(
        "reference_sha256",
        PracticeGhostStore.hash(Files.readAllBytes(out.resolve("reference.bin"))));
    report.put("restored_exact_frames", 180);
    report.put("actual_rewind_ns", checked[0]);
    report.put("different_states", checked[1]);
    report.put("different_positions", checked[2]);
    report.put("observed_fork_generation", room.generation());
    report.put("steady_state_capture_bytes_1000", allocations());
    report.put("sqlite_close_and_reopen", true);
    System.out.println(AdminSupport.json(report));
  }
}
