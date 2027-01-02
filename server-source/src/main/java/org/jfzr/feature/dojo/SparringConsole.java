// 【模块职责】在 JDK 终端里实际操作 20 Hz 自有道场，不登录原版游戏。
// 【上下游】打开经摘要核验的 NPC 索引，读取本机教学命令，逐条输出 JSON 快照／回执。
// 【线程模型与不变量】固定 50 ms 单所有者；step 是虚拟时间，run 才使用单调实钟。
// 【修改指南】只接入已确认的教学命令；禁止把本入口变成网络战斗或原版伤害来源。
package org.jfzr.feature.dojo;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import org.jfzr.admin.AdminSupport;
import org.jfzr.feature.zenith.DojoAndQolService;

public final class SparringConsole {
  private final StockNpcDecisionBook book;
  private final org.jfzr.combat.NativeNpcActionClock clocks;
  private final DojoAndQolService factory = new DojoAndQolService();
  private SparringRoom room;
  private Path replayDir;
  private Path zstd;

  SparringConsole(StockNpcDecisionBook index) {
    book = index;
    String directory = System.getProperty("jfzr.npc.actionDatabase");
    try {
      clocks = directory == null ? null : new org.jfzr.combat.NativeNpcActionClock(Path.of(directory));
    } catch (java.io.IOException absent) {
      throw new IllegalArgumentException("Configured original NPC action directory is unavailable", absent);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 2 && args.length != 4) {
      throw new IllegalArgumentException(
          "SparringConsole PRIVATE_NPC_INDEX SHA256 [NEW_REPLAY_DIR ZSTD]");
    }
    try (var source = new StockNpcDecisionBook(Path.of(args[0]), args[1]);
        var lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      var app = new SparringConsole(source);
      if (args.length == 4) {
        app.replayDir = Path.of(args[2]).toRealPath();
        app.zstd = Path.of(args[3]).toRealPath();
      }
      try {
        app.serve(lines);
      } finally {
        app.abortRecording();
      }
    }
  }

  void abortRecording() {
    if (room != null) {
      room.abortReplay();
    }
  }

  private void serve(BufferedReader in) throws java.io.IOException {
    for (String line; (line = in.readLine()) != null; ) {
      if (line.isBlank()) {
        continue;
      }
      if (line.equals("quit")) {
        return;
      }
      try {
        String[] words = line.trim().split("\\s+");
        Object value = command(words);
        System.out.println(AdminSupport.json(Map.of("ok", true, "value", value)));
      } catch (IllegalArgumentException | IllegalStateException | SQLException error) {
        System.out.println(AdminSupport.json(Map.of("ok", false, "error", errorMessage(error))));
        if (Thread.currentThread().isInterrupted()) {
          return;
        }
      }
    }
  }

  SparringRoom current() {
    return room;
  }

  Object command(String[] w) throws SQLException {
    if (w[0].equals("open")) {
      return open(w);
    }
    if (room == null) {
      throw new IllegalStateException("open a practice room first");
    }
    return switch (w[0]) {
      case "record-start", "record-stop" -> record(w);
      case "spawn" -> spawn(w);
      case "start" -> {
        count(w, 4);
        room.initialPlayer(number(w[1]), number(w[2]), number(w[3]));
        yield true;
      }
      case "wall" -> {
        count(w, 2);
        room.setWall(toggle(w[1]));
        yield true;
      }
      case "walk" -> {
        count(w, 3);
        room.walk(number(w[1]), number(w[2]));
        yield true;
      }
      case "guard" -> {
        count(w, 2);
        room.guard(toggle(w[1]));
        yield true;
      }
      case "dodge" -> {
        count(w, 2);
        yield room.dodge(side(w[1]));
      }
      case "counter" -> {
        count(w, 2);
        yield room.counter(Integer.parseInt(w[1]));
      }
      case "step", "run" -> {
        count(w, 2);
        yield advance(positive(w[1], 600), w[0].equals("run"));
      }
      case "state" -> {
        count(w, 1);
        yield room.snapshot();
      }
      default -> throw new IllegalArgumentException("unknown local practice command");
    };
  }

  private Object record(String[] w) {
    if (replayDir == null) {
      throw new IllegalStateException("select an output directory and zstd when launching");
    }
    try {
      if (w[0].equals("record-stop")) {
        count(w, 1);
        return Map.of("saved_frames", room.finishReplay());
      }
      count(w, 2);
      if (!w[1].matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}")) {
        throw new IllegalArgumentException("invalid local replay ID");
      }
      room.startReplay(replayDir.resolve(w[1] + ".kd2"), zstd);
      return Map.of("recording", w[1], "source_hz", 20);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("could not record this local match", e);
    }
  }

  private Object open(String[] w) {
    if (room != null && room.isRecording()) {
      throw new IllegalStateException("finish the current replay before opening another room");
    }
    count(w, 3);
    var kind =
        switch (w[2]) {
          case "stock-observe" -> SparringRoom.Mode.STOCK_OBSERVE;
          case "authored-practice" -> SparringRoom.Mode.AUTHORED_PRACTICE;
          default ->
              throw new IllegalArgumentException("choose stock-observe or authored-practice");
        };
    room = factory.openSparring(positive(w[1], 120), kind);
    return Map.of("mode", kind.name(), "level", room.level, "step_ns", SparringRoom.STEP_NANOS);
  }

  private Object spawn(String[] w) throws SQLException {
    count(w, 6);
    boolean rear =
        switch (w[2].toLowerCase(Locale.ROOT)) {
          case "front" -> false;
          case "rear" -> true;
          default -> throw new IllegalArgumentException("choose front or rear");
        };
    String[] id = w[1].split(":", 2);
    String source = id.length == 2 ? id[1] : null;
    return room.spawn(book.find(id[0], source), rear, number(w[3]), number(w[4]), number(w[5]), clocks);
  }

  private Object advance(int n, boolean live) {
    if (live && n > 100) {
      throw new IllegalArgumentException("real clock accepts 1..100 frames");
    }
    long start = System.nanoTime(), maximumLate = 0;
    for (int i = 1; i <= n; i++) {
      if (live) {
        maximumLate = Math.max(maximumLate, waitFor(start + i * SparringRoom.STEP_NANOS));
      }
      room.advance();
    }
    var out = new java.util.LinkedHashMap<String, Object>();
    out.put("clock", live ? "monotonic_actual" : "virtual_fixed_step");
    out.put("advanced", n);
    out.put("tick", room.tick);
    out.put("elapsed_ns", System.nanoTime() - start);
    out.put("max_wakeup_late_ns", maximumLate);
    return out;
  }

  static String errorMessage(Throwable error) {
    String message = error.getMessage();
    return message != null ? message : error.getClass().getSimpleName();
  }

  private static long waitFor(long due) {
    long now = System.nanoTime();
    while (due - now > 0L) {
      LockSupport.parkNanos(due - now);
      if (Thread.interrupted()) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("practice owner was interrupted");
      }
      now = System.nanoTime();
    }
    return now - due;
  }

  private static int side(String name) {
    return switch (name) {
      case "left" -> -1;
      case "right" -> 1;
      default -> throw new IllegalArgumentException("left or right");
    };
  }

  private static boolean toggle(String text) {
    return switch (text) {
      case "on" -> true;
      case "off" -> false;
      default -> throw new IllegalArgumentException("on or off");
    };
  }

  private static void count(String[] words, int n) {
    if (words.length != n) {
      throw new IllegalArgumentException("wrong number of local command arguments");
    }
  }

  private static int positive(String input, int max) {
    int n = Integer.parseInt(input);
    if (n < 1 || n > max) {
      throw new IllegalArgumentException("outside practice bound");
    }
    return n;
  }

  private static double number(String in) {
    double v = Double.parseDouble(in);
    if (!Double.isFinite(v)) {
      throw new IllegalArgumentException("non-finite position");
    }
    return v;
  }
}
