// 【模块职责】回归验证 DojoReplayCapture 房间绑定、严格单调帧号、安全采样编码与取消态缓冲归还。
// 【上下游】反射调用包私有的 DojoReplayCapture 与 SparringRoom 内部状态，使用临时目录与轻量伪 zstd 脚本。
// 【线程模型与不变量】所有异常样本与跨房间/乱序帧不得抛出至道场主循环，finish() 快速失败且无缓冲或临时目录泄漏。
// 【修改指南】运行 org.jfzr.zenith.L033DojoReplayCaptureTest 即可独立复验 L033 全部回放录制守卫。
package org.jfzr.zenith;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import org.jfzr.feature.dojo.SparringRoom;
import org.jfzr.runtime.p18.ArenaPacketPool;

public final class L033DojoReplayCaptureTest {
  private static final Class<?> CAPTURE_CLASS;
  private static final Constructor<?> CAPTURE_CTOR;
  private static final Method OBSERVE;
  private static final Method FINISH;
  private static final Method ABORT;
  private static final Field CAPTURE_FRAMES;
  private static final Field CAPTURE_POOL;
  private static final Field CAPTURE_QUEUE;
  private static final Field CAPTURE_WORKER;
  private static final Field ROOM_TICK;
  private static final Field ROOM_PLAYER;
  private static final Field PLAYER_AT;
  private static final Field PLAYER_HP;
  private static final Constructor<?> POINT_CTOR;
  private static final int MAX_DOJO_FRAMES;

  static {
    try {
      CAPTURE_CLASS = Class.forName("org.jfzr.feature.dojo.DojoReplayCapture");
      CAPTURE_CTOR =
          CAPTURE_CLASS.getDeclaredConstructor(SparringRoom.class, Path.class, Path.class);
      CAPTURE_CTOR.setAccessible(true);
      OBSERVE = CAPTURE_CLASS.getDeclaredMethod("observe", SparringRoom.class);
      OBSERVE.setAccessible(true);
      FINISH = CAPTURE_CLASS.getDeclaredMethod("finish");
      FINISH.setAccessible(true);
      ABORT = CAPTURE_CLASS.getDeclaredMethod("abort");
      ABORT.setAccessible(true);
      CAPTURE_FRAMES = CAPTURE_CLASS.getDeclaredField("frames");
      CAPTURE_FRAMES.setAccessible(true);
      CAPTURE_POOL = CAPTURE_CLASS.getDeclaredField("framesPool");
      CAPTURE_POOL.setAccessible(true);
      CAPTURE_QUEUE = CAPTURE_CLASS.getDeclaredField("queue");
      CAPTURE_QUEUE.setAccessible(true);
      CAPTURE_WORKER = CAPTURE_CLASS.getDeclaredField("worker");
      CAPTURE_WORKER.setAccessible(true);
      Field maxFramesField = CAPTURE_CLASS.getDeclaredField("MAX_DOJO_FRAMES");
      maxFramesField.setAccessible(true);
      MAX_DOJO_FRAMES = maxFramesField.getInt(null);
      ROOM_TICK = SparringRoom.class.getDeclaredField("tick");
      ROOM_TICK.setAccessible(true);
      ROOM_PLAYER = SparringRoom.class.getDeclaredField("player");
      ROOM_PLAYER.setAccessible(true);
      Class<?> playerClass = Class.forName("org.jfzr.feature.dojo.DojoPlayerState");
      PLAYER_AT = playerClass.getDeclaredField("at");
      PLAYER_AT.setAccessible(true);
      PLAYER_HP = playerClass.getDeclaredField("hp");
      PLAYER_HP.setAccessible(true);
      Class<?> pointClass = Class.forName("org.jfzr.feature.dojo.DojoSpace$Point");
      POINT_CTOR = pointClass.getDeclaredConstructor(double.class, double.class, double.class);
      POINT_CTOR.setAccessible(true);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private L033DojoReplayCaptureTest() {}

  private static Object newCapture(SparringRoom room, Path target, Path zstd) throws Exception {
    try {
      return CAPTURE_CTOR.newInstance(room, target, zstd);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw e;
    }
  }

  private static void observe(Object capture, SparringRoom room) throws Exception {
    try {
      OBSERVE.invoke(capture, room);
    } catch (InvocationTargetException e) {
      throw new AssertionError("observe() must never throw into dojo loop", e.getCause());
    }
  }

  private static int finish(Object capture) throws Exception {
    try {
      return (Integer) FINISH.invoke(capture);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw e;
    }
  }

  private static void abort(Object capture) throws Exception {
    ABORT.invoke(capture);
  }

  private static Object point(double x, double y, double z) throws Exception {
    return POINT_CTOR.newInstance(x, y, z);
  }

  private static void assertAllPoolSlotsReturned(Object capture, String label) throws Exception {
    ArenaPacketPool pool = (ArenaPacketPool) CAPTURE_POOL.get(capture);
    List<int[][]> borrowed = new ArrayList<>(512);
    for (int i = 0; i < 512; i++) {
      int[][] slot = pool.tryBorrow();
      if (slot == null) {
        throw new AssertionError(label + ": leaked ArenaPacketPool slot at index " + i);
      }
      borrowed.add(slot);
    }
    for (int[][] slot : borrowed) {
      pool.release(slot);
    }
  }

  private static long countTempRecordDirs(Path dir) throws IOException {
    try (var entries = Files.list(dir)) {
      return entries.filter(p -> p.getFileName().toString().startsWith(".p18-record-")).count();
    }
  }

  private static void expectFinishIOException(
      Object capture, Path target, Path dir, String label) throws Exception {
    long start = System.nanoTime();
    try {
      finish(capture);
      throw new AssertionError(label + ": expected IOException from finish()");
    } catch (IOException expected) {
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      if (elapsedMs > 1_500) {
        throw new AssertionError(label + ": finish() blocked too long (" + elapsedMs + "ms)");
      }
    }
    Thread worker = (Thread) CAPTURE_WORKER.get(capture);
    if (worker.isAlive()) {
      throw new AssertionError(label + ": worker still alive after failed finish()");
    }
    if (Files.exists(target)) {
      throw new AssertionError(label + ": failed recording must not publish " + target);
    }
    if (countTempRecordDirs(dir) != 0) {
      throw new AssertionError(label + ": leaked .p18-record-* temp dir");
    }
    assertAllPoolSlotsReturned(capture, label);
  }

  private static void testConstructorValidation(Path root, Path fastZstd) throws Exception {
    Path dir = Files.createDirectory(root.resolve("ctor"));
    try {
      newCapture(null, dir.resolve("null-room.kd2"), fastZstd);
      throw new AssertionError("null room must be rejected");
    } catch (NullPointerException expected) {
      // expected
    }
    var negTickRoom = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    ROOM_TICK.setLong(negTickRoom, -1L);
    try {
      newCapture(negTickRoom, dir.resolve("neg-tick.kd2"), fastZstd);
      throw new AssertionError("negative starting tick must be rejected");
    } catch (IllegalArgumentException expected) {
      // expected
    }
    var negHpRoom = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    PLAYER_HP.setInt(ROOM_PLAYER.get(negHpRoom), -5);
    try {
      newCapture(negHpRoom, dir.resolve("neg-hp.kd2"), fastZstd);
      throw new AssertionError("negative initial player HP must be rejected");
    } catch (IllegalArgumentException expected) {
      // expected
    }
    if (countTempRecordDirs(dir) != 0) {
      throw new AssertionError("constructor validation failure leaked .p18-record-* dir");
    }
  }

  private static void testMidMatchStartSucceeds(Path root, Path fastZstd) throws Exception {
    Path dir = Files.createDirectory(root.resolve("mid-match"));
    Path target = dir.resolve("mid.kd2");
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    for (int i = 0; i < 10; i++) {
      room.advance();
    }
    room.startReplay(target, fastZstd);
    for (int i = 0; i < 15; i++) {
      room.advance();
    }
    int recorded = room.finishReplay();
    if (recorded != 15) {
      throw new AssertionError("expected 15 mid-match frames, got " + recorded);
    }
    if (!Files.isRegularFile(target)) {
      throw new AssertionError("expected published mid-match replay file");
    }
    if (countTempRecordDirs(dir) != 0) {
      throw new AssertionError("leaked temp dir after valid mid-match finish");
    }
  }

  private static void testDuplicateAndRegressingTick(Path root, Path fastZstd) throws Exception {
    Path dir = Files.createDirectory(root.resolve("ticks"));
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path dupTarget = dir.resolve("dup.kd2");
    Object dupCapture = newCapture(room, dupTarget, fastZstd);
    room.advance();
    observe(dupCapture, room);
    observe(dupCapture, room);
    expectFinishIOException(dupCapture, dupTarget, dir, "duplicate-tick");

    var room2 = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path backTarget = dir.resolve("back.kd2");
    Object backCapture = newCapture(room2, backTarget, fastZstd);
    room2.advance();
    observe(backCapture, room2);
    room2.advance();
    observe(backCapture, room2);
    ROOM_TICK.setLong(room2, 1L);
    observe(backCapture, room2);
    expectFinishIOException(backCapture, backTarget, dir, "regressing-tick");

    var room3 = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path zeroTarget = dir.resolve("zero.kd2");
    Object zeroCapture = newCapture(room3, zeroTarget, fastZstd);
    observe(zeroCapture, room3);
    expectFinishIOException(zeroCapture, zeroTarget, dir, "zero-tick");
  }

  private static void testCrossRoomObserve(Path root, Path fastZstd) throws Exception {
    Path dir = Files.createDirectory(root.resolve("cross-room"));
    Path target = dir.resolve("cross.kd2");
    var boundRoom = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    var otherRoom = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Object capture = newCapture(boundRoom, target, fastZstd);
    boundRoom.advance();
    observe(capture, boundRoom);
    otherRoom.advance();
    otherRoom.advance();
    observe(capture, otherRoom);
    expectFinishIOException(capture, target, dir, "cross-room");
  }

  private static void testUnsafeSamplesAndUnknownCollision(Path root, Path fastZstd)
      throws Exception {
    Path dir = Files.createDirectory(root.resolve("samples"));

    var roomUnknown = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path unknownTarget = dir.resolve("unknown-coord.kd2");
    Object unknownCapture = newCapture(roomUnknown, unknownTarget, fastZstd);
    roomUnknown.advance();
    PLAYER_AT.set(ROOM_PLAYER.get(roomUnknown), point(-2147483.648, 0.0, 0.0));
    observe(unknownCapture, roomUnknown);
    expectFinishIOException(unknownCapture, unknownTarget, dir, "unknown-coord-collision");

    var roomBound = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path boundTarget = dir.resolve("oob-coord.kd2");
    Object boundCapture = newCapture(roomBound, boundTarget, fastZstd);
    roomBound.advance();
    PLAYER_AT.set(ROOM_PLAYER.get(roomBound), point(0.0, 1000.001, 0.0));
    observe(boundCapture, roomBound);
    expectFinishIOException(boundCapture, boundTarget, dir, "oob-coord");

    var roomNull = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path nullTarget = dir.resolve("null-point.kd2");
    Object nullCapture = newCapture(roomNull, nullTarget, fastZstd);
    roomNull.advance();
    PLAYER_AT.set(ROOM_PLAYER.get(roomNull), null);
    observe(nullCapture, roomNull);
    expectFinishIOException(nullCapture, nullTarget, dir, "null-point");

    var roomNegHp = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Path negHpTarget = dir.resolve("neg-hp.kd2");
    Object negHpCapture = newCapture(roomNegHp, negHpTarget, fastZstd);
    roomNegHp.advance();
    PLAYER_HP.setInt(ROOM_PLAYER.get(roomNegHp), -1);
    observe(negHpCapture, roomNegHp);
    expectFinishIOException(negHpCapture, negHpTarget, dir, "negative-hp");
  }

  private static void testMaxDojoFramesLimit(Path root, Path fastZstd) throws Exception {
    Path dir = Files.createDirectory(root.resolve("frame-limit"));
    Path target = dir.resolve("limit.kd2");
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Object capture = newCapture(room, target, fastZstd);
    CAPTURE_FRAMES.setInt(capture, MAX_DOJO_FRAMES);
    room.advance();
    observe(capture, room);
    expectFinishIOException(capture, target, dir, "max-dojo-frames");
  }

  private static void testCancelDrainAndFastFinishOnFullQueue(Path root, Path slowZstd)
      throws Exception {
    Path dir = Files.createDirectory(root.resolve("cancel-cleanup"));
    Path target = dir.resolve("full-cancel.kd2");
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Object capture = newCapture(room, target, slowZstd);
    for (int i = 0; i < 620; i++) {
      room.advance();
      observe(capture, room);
    }
    expectFinishIOException(capture, target, dir, "full-queue-fast-finish");

    Path abortTarget = dir.resolve("abort-drain.kd2");
    var room2 = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Object capture2 = newCapture(room2, abortTarget, slowZstd);
    for (int i = 0; i < 200; i++) {
      room2.advance();
      observe(capture2, room2);
    }
    abort(capture2);
    assertAllPoolSlotsReturned(capture2, "abort-drain");
    if (countTempRecordDirs(dir) != 0) {
      throw new AssertionError("abort-drain: leaked .p18-record-* temp dir");
    }

    Path briefZstd =
        writeScript(
            root.resolve("brief-zstd.sh"), "#!/bin/sh\nsleep 0.15\nprintf '\\050\\265\\057\\375'\n");
    Path drainTarget = dir.resolve("drain-cancel.kd2");
    var room3 = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Object capture3 = newCapture(room3, drainTarget, briefZstd);
    for (int i = 0; i < 140; i++) {
      room3.advance();
      observe(capture3, room3);
    }
    observe(capture3, room3);
    Thread worker3 = (Thread) CAPTURE_WORKER.get(capture3);
    worker3.join(3_000);
    if (worker3.isAlive()) {
      abort(capture3);
      throw new AssertionError("drain-cancel: worker did not exit after cancel");
    }
    assertAllPoolSlotsReturned(capture3, "drain-cancel");
    if (countTempRecordDirs(dir) != 0) {
      throw new AssertionError("drain-cancel: leaked .p18-record-* temp dir");
    }
  }

  private static void waitForIdleWorker(Object capture, Thread worker) throws Exception {
    BlockingQueue<?> queue = (BlockingQueue<?>) CAPTURE_QUEUE.get(capture);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline) {
      if (queue.isEmpty() && worker.getState() == Thread.State.WAITING) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError(
        "worker did not reach idle wait state (queueSize="
            + queue.size()
            + ", state="
            + worker.getState()
            + ")");
  }

  private static void testIdleQueueFailureWakesWorkerWithoutAbort(Path root, Path fastZstd)
      throws Exception {
    Path dir = Files.createDirectory(root.resolve("idle-fail"));
    Path target = dir.resolve("idle-fail.kd2");
    var room = new SparringRoom(70, SparringRoom.Mode.AUTHORED_PRACTICE);
    Object capture = newCapture(room, target, fastZstd);
    Thread worker = (Thread) CAPTURE_WORKER.get(capture);
    room.advance();
    observe(capture, room);
    waitForIdleWorker(capture, worker);

    observe(capture, room);
    worker.join(1_000);
    if (worker.isAlive()) {
      abort(capture);
      throw new AssertionError("idle-fail: worker stayed alive after observe() failure");
    }
    assertAllPoolSlotsReturned(capture, "idle-fail");
    if (countTempRecordDirs(dir) != 0) {
      throw new AssertionError("idle-fail: leaked .p18-record-* temp dir");
    }
    if (Files.exists(target)) {
      throw new AssertionError("idle-fail: failed recording must not publish " + target);
    }
    try {
      finish(capture);
      throw new AssertionError("idle-fail: expected IOException from finish()");
    } catch (IOException expected) {
      Throwable cause = expected.getCause();
      if (cause == null
          || cause.getMessage() == null
          || !cause.getMessage().contains("non-monotonic dojo replay tick")) {
        throw new AssertionError("idle-fail: root cause overwritten: " + cause, expected);
      }
    }
  }

  private static Path writeScript(Path path, String body) throws IOException {
    Files.writeString(path, body, StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
    return path;
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l033-dojo-replay-capture-");
    try {
      Path fastZstd =
          writeScript(root.resolve("fast-zstd.sh"), "#!/bin/sh\nprintf '\\050\\265\\057\\375'\n");
      Path slowZstd = writeScript(root.resolve("slow-zstd.sh"), "#!/bin/sh\nexec sleep 30\n");
      testConstructorValidation(root, fastZstd);
      testMidMatchStartSucceeds(root, fastZstd);
      testDuplicateAndRegressingTick(root, fastZstd);
      testCrossRoomObserve(root, fastZstd);
      testUnsafeSamplesAndUnknownCollision(root, fastZstd);
      testMaxDojoFramesLimit(root, fastZstd);
      testCancelDrainAndFastFinishOnFullQueue(root, slowZstd);
      testIdleQueueFailureWakesWorkerWithoutAbort(root, fastZstd);
      System.out.println("L033_DOJO_REPLAY_CAPTURE_OK");
    } finally {
      deleteTree(root);
    }
  }
}
