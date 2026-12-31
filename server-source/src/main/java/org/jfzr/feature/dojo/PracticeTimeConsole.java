// 【模块职责】独立本机匿名双席练习，真实60Hz持有者与可重开的回放。
// 【上下游】控制台命令进入原练习队列；只返回实际帧、快照或已保存的本地幽灵。
// 【线程模型与不变量】单工作线程推进房间；无人查看时暂停，不推进原版或线上记录。
// 【复核】真实默认控制台与自有时间房界面，退出不关闭其他进程。
package org.jfzr.feature.dojo;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.admin.AdminSupport;
import org.jfzr.feature.zenith.TimeTravelBlackboxService;
import org.jfzr.pvp.arena.*;

// 独立单机回环练习，真实 60 Hz 自有所有者。无人查看时暂停，不推进原版/PVP/联机记录。
public final class PracticeTimeConsole implements AutoCloseable {
  final ScheduledThreadPoolExecutor clock = new ScheduledThreadPoolExecutor(1);
  private final PracticeGhostStore gallery;
  private PracticeTimebox room;
  private PracticeDlrTape ghost;
  private long lastView, ghostAt, expected, missed;
  private int x, z, action;
  private static final long STEP = 1_000_000_000L / 60;
  public static final int MAX_LINE_CHARS = 256;
  private static final String LINE_TOO_LONG = "local dojo command too long";

  PracticeTimeConsole(Path dir) throws Exception {
    gallery = new PracticeGhostStore(dir);
    clock.setRemoveOnCancelPolicy(true);
    clock.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    try {
      clock.submit(this::startRoomClock).get();
    } catch (Exception failure) {
      closeFailedStart(failure);
      throw failure;
    }
  }

  private void startRoomClock() {
    newRoom();
    expected = System.nanoTime() + STEP;
    clock.schedule(this::pulse, STEP, TimeUnit.NANOSECONDS);
  }

  private void closeFailedStart(Exception failure) {
    try {
      close();
    } catch (Exception closing) {
      failure.addSuppressed(closing);
    }
  }

  private void newRoom() {
    room = new TimeTravelBlackboxService(600).openLocalPractice();
    ghost = null;
    x = 0;
    z = 0;
    action = 0;
    missed = 0;
    lastView = System.nanoTime();
  }

  private void pulse() {
    long now = System.nanoTime();
    long skip = Math.max(0, (now - expected) / STEP);
    if (now - lastView <= 2_000_000_000L) {
      int input = DuelTimeline.input(x, z, action, 0, 0);
      room.step(input, 0);
      action = 0;
      missed += skip;
    } else {
      x = 0;
      z = 0;
      action = 0;
    }
    expected += STEP * (skip + 1);
    if (!clock.isShutdown()) {
      clock.schedule(this::pulse, Math.max(1, expected - System.nanoTime()), TimeUnit.NANOSECONDS);
    }
  }

  private Object view() {
    var info = new LinkedHashMap<String, Object>();
    info.put("scope", "offline-two-synthetic-seats");
    info.put("hz", 60);
    info.put("tick", room.tick());
    info.put("generation", room.generation());
    info.put("self", Arrays.stream(room.display()).boxed().toList());
    info.put("retained", room.available());
    info.put("missed_clock_slots", missed);
    if (ghost != null) {
      long i = room.tick() - ghostAt;
      if (i >= 0 && i <= ghost.last() - ghost.first()) {
        info.put("ghost", Arrays.stream(ghost.at((int) i)).boxed().toList());
        info.put("ghost_source_tick", ghost.first() + i);
      }
    }
    return info;
  }

  private Object command(String[] w) throws SQLException {
    lastView = System.nanoTime();
    if (w.length == 1 && w[0].equals("view")) {
      return view();
    }
    if (w.length == 1 && w[0].equals("dojo")) {
      newRoom();
      return view();
    }
    if (w.length == 2 && w[0].equals("rewind")) {
      int s = Integer.parseInt(w[1]);
      if (s < 1 || s > 10) {
        throw new IllegalArgumentException("choose 1..10 seconds");
      }
      room.rewindFrames(s * 60);
      x = 0;
      z = 0;
      action = 0;
      ghost = null;
      return view();
    }
    if (w.length == 3 && w[0].equals("move")) {
      int a = Integer.parseInt(w[1]), b = Integer.parseInt(w[2]);
      if (Math.abs((long) a) > 1 || Math.abs((long) b) > 1) {
        throw new IllegalArgumentException("local direction outside range");
      }
      x = a;
      z = b;
      return true;
    }
    if (w.length == 2 && w[0].equals("action")) {
      action =
          switch (w[1]) {
            case "practice" -> DuelTimeline.SKILL;
            case "guard" -> DuelTimeline.PARRY;
            case "dodge" -> DuelTimeline.DODGE;
            default -> throw new IllegalArgumentException("unexpected practice action");
          };
      return true;
    }
    if (w.length == 3 && w[0].equals("ghost")) {
      return tape(w[1], w[2]);
    }
    throw new IllegalArgumentException("unknown local dojo command");
  }

  private Object tape(String op, String name) throws SQLException {
    if (op.equals("save")) {
      int n = room.available();
      if (n == 0) {
        throw new IllegalArgumentException("no observed practice frames yet");
      }
      var data = room.save(n);
      return Map.of("sha256", gallery.save(name, data), "frames", n, "bytes", data.dlr().length);
    }
    if (op.equals("play")) {
      ghost = gallery.load(name);
      ghostAt = room.tick();
      return view();
    }
    throw new IllegalArgumentException("choose ghost save or play");
  }

  Object call(String line) throws InterruptedException, SQLException, TimeoutException {
    if (line == null) {
      throw new IllegalArgumentException("unknown local dojo command");
    }
    if (line.length() > MAX_LINE_CHARS) {
      throw new IllegalArgumentException(LINE_TOO_LONG);
    }
    var pending = new AtomicBoolean(true);
    var f =
        clock.submit(
            () -> {
              if (!pending.compareAndSet(true, false)) {
                return null;
              }
              return command(line.trim().split("\\s+"));
            });
    try {
      return f.get(2, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      pending.set(false);
      f.cancel(false);
      throw e;
    } catch (InterruptedException e) {
      pending.set(false);
      f.cancel(false);
      throw e;
    } catch (ExecutionException e) {
      if (e.getCause() instanceof SQLException failure) {
        throw failure;
      }
      if (e.getCause() instanceof RuntimeException failure) {
        throw failure;
      }
      throw new IllegalStateException("offline practice action failed", e);
    }
  }

  private static String readBoundedLine(BufferedReader in) throws IOException {
    var buf = new StringBuilder();
    boolean tooLong = false;
    int ch;
    while ((ch = in.read()) != -1) {
      if (ch == '\n') {
        break;
      }
      if (ch == '\r') {
        consumeLf(in);
        break;
      }
      if (buf.length() < MAX_LINE_CHARS) {
        buf.append((char) ch);
      } else {
        tooLong = true;
      }
    }
    if (ch == -1 && buf.isEmpty() && !tooLong) {
      return null;
    }
    if (tooLong) {
      throw new IllegalArgumentException(LINE_TOO_LONG);
    }
    return buf.toString();
  }

  private static void consumeLf(BufferedReader in) throws IOException {
    in.mark(1);
    int next = in.read();
    if (next != '\n' && next != -1) {
      in.reset();
    }
  }

  private static String errorJson(String message) {
    var payload = new LinkedHashMap<String, Object>();
    payload.put("ok", false);
    payload.put("error", message);
    return AdminSupport.json(payload);
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1) {
      throw new IllegalArgumentException("provide one dedicated ghost directory");
    }
    try (var svc = new PracticeTimeConsole(Path.of(args[0]));
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      while (respond(svc, in)) {
        System.out.flush();
      }
    }
  }

  private static boolean respond(PracticeTimeConsole service, BufferedReader input) throws IOException, InterruptedException {
    try {
      String line = readBoundedLine(input);
      if (line == null) {
        return false;
      }
      if (!line.isBlank()) {
        System.out.println(AdminSupport.json(Map.of("ok", true, "value", service.call(line))));
      }
    } catch (IllegalArgumentException | IllegalStateException | SQLException | TimeoutException failure) {
      String message = failure.getMessage();
      if (message == null || message.isBlank()) {
        message = failure.getClass().getSimpleName();
      }
      System.out.println(errorJson(message));
    }
    return true;
  }

  public void close() throws SQLException {
    clock.shutdownNow();
    try (gallery) {
      awaitClockStop();
    }
  }

  private void awaitClockStop() {
    try {
      clock.awaitTermination(2, TimeUnit.SECONDS);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting for practice clock", failure);
    }
  }
}
