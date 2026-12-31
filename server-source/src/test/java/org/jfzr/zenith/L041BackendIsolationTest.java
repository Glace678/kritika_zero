// 【模块职责】验证 PracticeSceneBackend 物理求解与录屏观测分道隔离、优雅排空关闭与全运行时异常回调保底。
// 【上游入口与下游输出】通过反射构造受控 ScenePhysics 桩对象，直接驱动 queue、observe 与 close 验证 I1-I3。
// 【线程模型与不变量】并发压测观测队列与关闭时序，不触碰真实原生库、数据库或游戏房间状态。
// 【安全修改指南】验证入口：javac + java org.jfzr.zenith.L041BackendIsolationTest。
package org.jfzr.zenith;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import jdk.jfr.Recording;
import org.jfzr.physics.authored.PracticeSceneBackend;
import org.jfzr.physics.authored.PracticeSceneRecording;
import org.jfzr.physics.authored.ScenePhysics;
import org.jfzr.physics.authored.ScenePhysics.Contact;
import org.jfzr.physics.authored.ScenePhysics.Control;
import org.jfzr.physics.authored.ScenePhysics.Face;
import org.jfzr.physics.authored.ScenePhysics.Geometry;
import org.jfzr.physics.authored.ScenePhysics.Joint;
import org.jfzr.physics.authored.ScenePhysics.Kind;
import org.jfzr.physics.authored.ScenePhysics.Outcome;
import org.jfzr.physics.authored.ScenePhysics.Shard;
import org.jfzr.physics.authored.ScenePhysics.Vector;

public final class L041BackendIsolationTest {
  private static final String CAPTURE_PROP = "jfzr.p14.capturePaidPractice";
  private static int assertions;

  private L041BackendIsolationTest() {}

  public static void main(String[] args) throws Exception {
    String previousCapture = System.getProperty(CAPTURE_PROP);
    String previousHmacKey = System.getProperty(PracticeSceneRecording.HMAC_KEY_PROP);
    System.setProperty(
        PracticeSceneRecording.HMAC_KEY_PROP, "l041-isolation-recording-hmac-key-0123456789abcdef");
    try {
      verifyObserveDoesNotStarveQueue();
      verifyCloseDrainsInFlightEvaluateAndIsIdempotent();
      verifyRuntimeExceptionStillInvokesCallbackWithNull();
      System.out.println("L041BackendIsolationTest PASS isolation=3/3 assertions=" + assertions);
    } finally {
      if (previousCapture == null) {
        System.clearProperty(CAPTURE_PROP);
      } else {
        System.setProperty(CAPTURE_PROP, previousCapture);
      }
      if (previousHmacKey == null) {
        System.clearProperty(PracticeSceneRecording.HMAC_KEY_PROP);
      } else {
        System.setProperty(PracticeSceneRecording.HMAC_KEY_PROP, previousHmacKey);
      }
    }
  }

  private static void verifyObserveDoesNotStarveQueue() throws Exception {
    System.setProperty(CAPTURE_PROP, "true");
    Outcome validOutcome = validOutcome();
    AtomicInteger evaluateCalls = new AtomicInteger();
    ScenePhysics provider = new ScenePhysics() {
      @Override
      public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        evaluateCalls.incrementAndGet();
        return validOutcome;
      }

      @Override
      public void close() {}
    };

    PracticeSceneBackend backend = newBackend(provider);
    ThreadPoolExecutor nativeLane = readLane(backend, "nativeLane");
    ThreadPoolExecutor recordLane = readLane(backend, "recordLane");
    check(nativeLane != recordLane, "I1: nativeLane 与 recordLane 必须为独立执行器");

    CountDownLatch recordBlocked = new CountDownLatch(1);
    CountDownLatch releaseRecord = new CountDownLatch(1);
    try (Recording jfr = new Recording()) {
      jfr.enable(PracticeSceneRecording.EVENT);
      jfr.start();

      // 占住 recordLane 工作线程，随后从多房间并发灌满其有界队列，验证背压不挤占 nativeLane。
      recordLane.execute(() -> {
        recordBlocked.countDown();
        awaitLatch(releaseRecord, 5);
      });
      check(recordBlocked.await(5, TimeUnit.SECONDS), "I1: recordLane 应进入阻塞态");

      List<Thread> rooms = new ArrayList<>();
      for (int r = 0; r < 6; r++) {
        final int roomId = r;
        Thread t = new Thread(() -> {
          for (int i = 0; i < 8; i++) {
            backend.observe(roomId * 100L + i, validOutcome);
          }
        }, "l041-room-observe-" + r);
        t.start();
        rooms.add(t);
      }
      for (Thread t : rooms) {
        t.join(5_000);
      }
      check(recordLane.getQueue().remainingCapacity() == 0, "I1: recordLane 队列应已打满");

      // 在 recordLane 完全饱和期间，queue() 仍必须正常入队并交付有效求解结果。
      CountDownLatch solveDone = new CountDownLatch(1);
      AtomicReference<Outcome> received = new AtomicReference<>();
      boolean queued = backend.queue(outcome -> {
        received.set(outcome);
        solveDone.countDown();
      });
      check(queued, "I1: 录屏队列占满时 queue() 仍必须入队成功");
      check(solveDone.await(5, TimeUnit.SECONDS), "I1: 录屏队列占满时 queue() 必须按时回调");
      check(received.get() == validOutcome, "I1: queue() 回调必须收到有效求解结果");
      check(evaluateCalls.get() == 1, "I1: observe() 不得触发 provider.evaluate()");
    } finally {
      releaseRecord.countDown();
      backend.close();
    }
  }

  private static void verifyCloseDrainsInFlightEvaluateAndIsIdempotent() throws Exception {
    Outcome validOutcome = validOutcome();
    CountDownLatch evaluateStarted = new CountDownLatch(1);
    CountDownLatch allowEvaluateFinish = new CountDownLatch(1);
    AtomicBoolean evaluateFinished = new AtomicBoolean();
    AtomicBoolean closedWhileEvaluating = new AtomicBoolean();
    AtomicBoolean providerClosed = new AtomicBoolean();
    AtomicInteger providerCloseCount = new AtomicInteger();

    ScenePhysics provider = new ScenePhysics() {
      @Override
      public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        evaluateStarted.countDown();
        awaitLatch(allowEvaluateFinish, 5);
        if (providerClosed.get()) {
          closedWhileEvaluating.set(true);
        }
        evaluateFinished.set(true);
        return validOutcome;
      }

      @Override
      public void close() {
        if (!evaluateFinished.get()) {
          closedWhileEvaluating.set(true);
        }
        providerClosed.set(true);
        providerCloseCount.incrementAndGet();
      }
    };

    PracticeSceneBackend backend = newBackend(provider);
    AtomicBoolean callbackInvoked = new AtomicBoolean();
    boolean queued = backend.queue(outcome -> callbackInvoked.set(true));
    check(queued, "I2: 在途求解任务应成功入队");
    check(evaluateStarted.await(5, TimeUnit.SECONDS), "I2: evaluate() 应已开始执行");

    Thread closer = new Thread(backend::close, "l041-closer");
    closer.start();

    // 等待短暂时间确认 close() 阻塞等待在途求解，且立即拒收新提交。
    Thread.sleep(150);
    check(!providerClosed.get(), "I2: evaluate() 尚未结束时不得提前调用 provider.close()");
    check(closer.isAlive(), "I2: close() 应等待在途 evaluate() 排空");
    check(!backend.queue(outcome -> {}), "I2: close() 发起后必须立即拒收新任务");

    allowEvaluateFinish.countDown();
    closer.join(5_000);
    check(!closer.isAlive(), "I2: 在途 evaluate() 结束后 close() 应按时退出");
    check(evaluateFinished.get(), "I2: 在途 evaluate() 应已完整结束");
    check(providerClosed.get(), "I2: 排空后必须调用 provider.close()");
    check(!closedWhileEvaluating.get(), "I2: provider.close() 必须严格晚于 evaluate() 返回");
    check(!callbackInvoked.get(), "I2: 关闭后不得向房间发布结果");
    check(providerCloseCount.get() == 1, "I2: 首次 close() 应仅释放一次 provider");

    // 重复调用 close() 必须幂等。
    backend.close();
    backend.close();
    check(providerCloseCount.get() == 1, "I2: 重复调用 close() 必须幂等，不得重复关闭 provider");
  }

  private static void verifyRuntimeExceptionStillInvokesCallbackWithNull() throws Exception {
    assertRuntimeExceptionCallback(new ArrayIndexOutOfBoundsException("simulated native bounds error"));
    assertRuntimeExceptionCallback(new NullPointerException("simulated unexpected npe"));
  }

  private static void assertRuntimeExceptionCallback(RuntimeException toThrow) throws Exception {
    ScenePhysics provider = new ScenePhysics() {
      @Override
      public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        throw toThrow;
      }

      @Override
      public void close() {}
    };

    PracticeSceneBackend backend = newBackend(provider);
    try {
      CountDownLatch callbackLatch = new CountDownLatch(1);
      AtomicReference<Outcome> received = new AtomicReference<>(validOutcome());
      boolean queued = backend.queue(outcome -> {
        received.set(outcome);
        callbackLatch.countDown();
      });
      check(queued, "I3: 异常求解任务应成功入队");
      check(callbackLatch.await(5, TimeUnit.SECONDS),
          "I3: 抛出 " + toThrow.getClass().getSimpleName() + " 时仍必须触发回调");
      check(received.get() == null,
          "I3: 抛出 " + toThrow.getClass().getSimpleName() + " 时回调必须收到 null");
    } finally {
      backend.close();
    }
  }

  private static PracticeSceneBackend newBackend(ScenePhysics provider) throws Exception {
    Constructor<PracticeSceneBackend> ctor =
        PracticeSceneBackend.class.getDeclaredConstructor(ScenePhysics.class);
    ctor.setAccessible(true);
    return ctor.newInstance(provider);
  }

  private static ThreadPoolExecutor readLane(PracticeSceneBackend backend, String fieldName)
      throws Exception {
    Field field = PracticeSceneBackend.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (ThreadPoolExecutor) field.get(backend);
  }

  private static Outcome validOutcome() {
    Vector zero = new Vector(0, 0, 0);
    Vector anchor = new Vector(3.2, 1.65, 2.8);
    Vector point = new Vector(3.2, 0.96, 2.84);
    Vector impulse = new Vector(9.0, 0.0, 0.0);
    double ax = point.x() - anchor.x();
    double ay = point.y() - anchor.y();
    double az = point.z() - anchor.z();
    double tx = ay * impulse.z() - az * impulse.y();
    double ty = az * impulse.x() - ax * impulse.z();
    double tz = ax * impulse.y() - ay * impulse.x();
    Vector torque = new Vector(tx, ty, tz);
    Vector angular = new Vector(tx * 1.65, ty * 1.65, tz * 1.65);
    List<Contact> contacts = List.of(
        new Contact(1, Kind.PROP, -1, 0, 0.25, zero, zero, zero, zero, zero),
        new Contact(2, Kind.PROP, -1, 20, 0.50, zero, zero, zero, zero, zero),
        new Contact(3, Kind.MISS, -1, 20, 1.00, zero, zero, zero, zero, zero),
        new Contact(4, Kind.RIG, 1, 20, 0.60, point, impulse, anchor, torque, angular));
    double width = 2.0 * 0.37;
    double height = 2.0 * 0.71;
    double depth = 2.0 * 0.31;
    double slice = width / 20.0;
    List<Shard> shards = new ArrayList<>(20);
    for (int i = 0; i < 20; i++) {
      shards.add(boxShard(i * slice, (i + 1) * slice, 0.0, height, 0.0, depth));
    }
    return new Outcome(contacts, shards);
  }

  private static Shard boxShard(double x0, double x1, double y0, double y1, double z0, double z1) {
    List<Vector> points = List.of(
        new Vector(x0, y0, z0), new Vector(x1, y0, z0),
        new Vector(x1, y1, z0), new Vector(x0, y1, z0),
        new Vector(x0, y0, z1), new Vector(x1, y0, z1),
        new Vector(x1, y1, z1), new Vector(x0, y1, z1));
    List<Face> faces = List.of(
        new Face(0, 2, 1), new Face(0, 3, 2),
        new Face(4, 5, 6), new Face(4, 6, 7),
        new Face(0, 1, 5), new Face(0, 5, 4),
        new Face(2, 3, 7), new Face(2, 7, 6),
        new Face(0, 4, 7), new Face(0, 7, 3),
        new Face(1, 2, 6), new Face(1, 6, 5));
    return new Shard(points, faces);
  }

  private static void awaitLatch(CountDownLatch latch, long seconds) {
    try {
      latch.await(seconds, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
