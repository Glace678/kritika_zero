// 【模块职责】无头验证 AuthoredPracticeScene 失效视图即时清理与激活窗提前唤醒重调度上限。
// 【上游入口与下游输出】直接驱动 StageRoom 与 AuthoredPracticeScene，不依赖数据库或原生物理库。
// 【线程模型与不变量】单线程确定性事件循环代理；覆盖失活清理、回位不复现、重调度上限与新施法覆盖边界。
// 【安全修改指南】修改 AuthoredPracticeScene 生命周期或重调度策略后须重新编译并运行本单测。
package org.jfzr.zenith;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.util.concurrent.ScheduledFuture;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.SkillCast;
import org.jfzr.game.VerifiedPracticeEntry;
import org.jfzr.game.VerifiedPracticeEntry.Pose;
import org.jfzr.physics.authored.PracticeSceneBackend;
import org.jfzr.physics.authored.ScenePhysics;
import org.jfzr.physics.authored.ScenePhysics.Contact;
import org.jfzr.physics.authored.ScenePhysics.Face;
import org.jfzr.physics.authored.ScenePhysics.Kind;
import org.jfzr.physics.authored.ScenePhysics.Outcome;
import org.jfzr.physics.authored.ScenePhysics.Shard;
import org.jfzr.physics.authored.ScenePhysics.Vector;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.AuthoredPracticeScene;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class L041PracticeSceneStateTest {
  private static final String PRACTICE_STAGE = "RgEvent_Training02";
  private static final String PRACTICE_SECTOR = "Sector01";
  private static final Pose ORIGIN_POSE = new Pose(15.77666f, 0f, 43.20451f, 1f, 0f, 0.02f);
  private static final Pose MOVED_POSE = new Pose(20.0f, 0f, 48.0f, 1f, 0f, 0.02f);
  private static int checks;

  private record ScheduledTask(Runnable task, long delay, TimeUnit unit) {}

  private static final class RecordingLoop {
    final Thread ownerThread = Thread.currentThread();
    final Queue<ScheduledTask> scheduled = new ArrayDeque<>();
    final Queue<Runnable> executed = new ConcurrentLinkedQueue<>();
    final AtomicBoolean active = new AtomicBoolean(true);
    final EventLoop eventLoop;
    final Channel channel;

    RecordingLoop() {
      this.eventLoop = (EventLoop) Proxy.newProxyInstance(
          EventLoop.class.getClassLoader(),
          new Class<?>[] {EventLoop.class},
          (proxy, method, args) -> handleEventLoop(method, args));
      this.channel = (Channel) Proxy.newProxyInstance(
          Channel.class.getClassLoader(),
          new Class<?>[] {Channel.class},
          (proxy, method, args) -> handleChannel(method));
    }

    private Object handleEventLoop(Method method, Object[] args) {
      String name = method.getName();
      if ("inEventLoop".equals(name)) {
        return Thread.currentThread() == ownerThread;
      }
      if ("schedule".equals(name) && args != null && args.length == 3 && args[0] instanceof Runnable runnable) {
        scheduled.add(new ScheduledTask(runnable, (Long) args[1], (TimeUnit) args[2]));
        return dummyFuture();
      }
      if ("execute".equals(name) && args != null && args.length == 1 && args[0] instanceof Runnable runnable) {
        executed.add(runnable);
        return null;
      }
      throw new UnsupportedOperationException("Unexpected EventLoop call: " + name);
    }

    private Object handleChannel(Method method) {
      String name = method.getName();
      if ("isActive".equals(name)) {
        return active.get();
      }
      if ("isRegistered".equals(name)) {
        return true;
      }
      if ("eventLoop".equals(name)) {
        return eventLoop;
      }
      throw new UnsupportedOperationException("Unexpected Channel call: " + name);
    }

    private static ScheduledFuture<?> dummyFuture() {
      return (ScheduledFuture<?>) Proxy.newProxyInstance(
          ScheduledFuture.class.getClassLoader(),
          new Class<?>[] {ScheduledFuture.class},
          (proxy, method, args) -> defaultValue(method.getReturnType()));
    }

    private static Object defaultValue(Class<?> type) {
      if (type == boolean.class) {
        return false;
      }
      if (type == long.class) {
        return 0L;
      }
      if (type == int.class) {
        return 0;
      }
      return null;
    }
  }

  private L041PracticeSceneStateTest() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static Session createPracticeSession(RecordingLoop loop, String runId, Pose pose) throws Exception {
    Session session = new Session("l041-practice-test", loop.channel, Stage.GAME);
    session.account("practice-tester");
    session.accountId(42L);
    session.characterId(77);
    session.playerSerial(1001);
    session.identityFrameSent(true);
    session.combatPlayerHp(1000.0);
    session.currentStage(PRACTICE_STAGE);
    session.combatSector(PRACTICE_SECTOR);
    session.dungeonDifficulty(3);
    session.dungeonRunId(runId);
    session.stageRoom().bindPractice(newRoomProof(session, pose));
    return session;
  }

  private static VerifiedPracticeEntry.RoomProof newRoomProof(Session owner, Pose pose) throws Exception {
    Constructor<VerifiedPracticeEntry.RoomProof> ctor =
        VerifiedPracticeEntry.RoomProof.class.getDeclaredConstructor(Session.class, Pose.class);
    ctor.setAccessible(true);
    return ctor.newInstance(owner, pose);
  }

  private static PracticeSceneBackend newStubBackend(AtomicInteger evalCount, Outcome outcome) throws Exception {
    ScenePhysics stub = new ScenePhysics() {
      @Override
      public Outcome evaluate(Geometry geometry, List<Joint> joints, List<Control> controls) {
        evalCount.incrementAndGet();
        return outcome;
      }

      @Override
      public void close() {}
    };
    Constructor<PracticeSceneBackend> ctor =
        PracticeSceneBackend.class.getDeclaredConstructor(ScenePhysics.class);
    ctor.setAccessible(true);
    return ctor.newInstance(stub);
  }

  private static Outcome sampleOutcome() {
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

  private static void installPaidPractice(
      Session owner, long castId, long practiceStart, long segStartOffset, long segEndOffset) throws Exception {
    StageCombatState combat = owner.stageRoom().combat();
    Field castsField = StageCombatState.class.getDeclaredField("casts");
    castsField.setAccessible(true);
    SkillCast casts = (SkillCast) castsField.get(combat);

    Class<?> segmentClass = Class.forName("org.jfzr.combat.PracticeDoubleSlash$Segment");
    Constructor<?> segCtor = segmentClass.getDeclaredConstructor(long.class, long.class, int.class);
    segCtor.setAccessible(true);
    Object segment = segCtor.newInstance(segStartOffset, segEndOffset, 125);

    Class<?> planClass = Class.forName("org.jfzr.combat.PracticeDoubleSlash$Plan");
    Constructor<?> planCtor = planClass.getDeclaredConstructor(List.class);
    planCtor.setAccessible(true);
    Object plan = planCtor.newInstance(List.of(segment));

    setField(casts, "practicePlan", plan);
    setField(casts, "practiceOwner", owner);
    setField(casts, "practiceRun", owner.dungeonRunId());
    setField(casts, "practiceStart", practiceStart);
    setField(casts, "castingSerial", owner.playerSerial());
    setField(casts, "contacts", List.of(
        new SkillCast.Contact(100.0, "None", "Slash", "F_DoubleSlash", castId, 0)));
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Object getField(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static AuthoredPracticeScene authoredSceneOf(StageRoom room) throws Exception {
    return (AuthoredPracticeScene) getField(room, "authoredScene");
  }

  private static void publishSampleView(
      RecordingLoop loop, Session session, PracticeSceneBackend backend, long castId) throws Exception {
    long now = System.nanoTime();
    installPaidPractice(session, castId, now, -1_000_000L, 5_000_000_000L);
    session.stageRoom().scheduleAuthoredPractice(backend);
    ScheduledTask initial = loop.scheduled.poll();
    check(initial != null, "initial activation task must be scheduled");
    initial.task().run();

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (loop.executed.isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(2);
    }
    Runnable publishTask = loop.executed.poll();
    check(publishTask != null, "backend must dispatch publish callback to owner lane");
    publishTask.run();
  }

  private static void testRoomInvalidationClearsViewAndPreventsResurrection() throws Exception {
    RecordingLoop loop = new RecordingLoop();
    Session session = createPracticeSession(loop, "run-alpha", ORIGIN_POSE);
    AtomicInteger evalCount = new AtomicInteger();
    try (PracticeSceneBackend backend = newStubBackend(evalCount, sampleOutcome())) {
      publishSampleView(loop, session, backend, 1L);
      AuthoredPracticeScene scene = authoredSceneOf(session.stageRoom());
      AuthoredPracticeScene.View initialView = session.stageRoom().authoredPracticeView();
      check(initialView != null && initialView.castId() == 1L && initialView.localGeometry().shards().size() == 20,
          "published 20-shard view should be readable before invalidation");

      // Invalidate room by changing dungeonRunId, then read view()
      session.dungeonRunId("run-beta");
      check(session.stageRoom().authoredPracticeView() == null,
          "view() must return null after dungeonRunId changes");
      check(getField(scene, "observed") == null && getField(scene, "view") == null,
          "view() must immediately clear observed and view references on room mismatch");

      // Return to exact previous dungeonRunId: stale view must NOT reappear
      session.dungeonRunId("run-alpha");
      check(session.stageRoom().authoredPracticeView() == null,
          "stale view must not resurrect after returning to previous dungeonRunId");
    }
  }

  private static void testOriginMoveClearsViewAndPreventsResurrection() throws Exception {
    RecordingLoop loop = new RecordingLoop();
    Session session = createPracticeSession(loop, "run-origin", ORIGIN_POSE);
    AtomicInteger evalCount = new AtomicInteger();
    try (PracticeSceneBackend backend = newStubBackend(evalCount, sampleOutcome())) {
      publishSampleView(loop, session, backend, 2L);
      AuthoredPracticeScene scene = authoredSceneOf(session.stageRoom());
      check(session.stageRoom().authoredPracticeView() != null,
          "view should be visible at original pose");

      // Move off origin pose
      session.stageRoom().bindPractice(newRoomProof(session, MOVED_POSE));
      check(session.stageRoom().authoredPracticeView() == null,
          "view() must return null after moving away from origin pose");
      check(getField(scene, "observed") == null && getField(scene, "view") == null,
          "view() must clear observed and view references after leaving origin pose");

      // Return to exact same origin pose in same settlement epoch: stale view must NOT reappear
      session.stageRoom().bindPractice(newRoomProof(session, ORIGIN_POSE));
      check(session.stageRoom().authoredPracticeView() == null,
          "stale view must not resurrect after returning to original pose");
    }
  }

  private static void testEarlyWakeupRescheduleCapAndPositiveDelayFloor() throws Exception {
    RecordingLoop loop = new RecordingLoop();
    Session session = createPracticeSession(loop, "run-cap", ORIGIN_POSE);
    AtomicInteger evalCount = new AtomicInteger();
    try (PracticeSceneBackend backend = newStubBackend(evalCount, sampleOutcome())) {
      long now = System.nanoTime();
      installPaidPractice(session, 10L, now, TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(10));
      session.stageRoom().scheduleAuthoredPractice(backend);
      AuthoredPracticeScene scene = authoredSceneOf(session.stageRoom());

      ScheduledTask initial = loop.scheduled.poll();
      check(initial != null && initial.unit() == TimeUnit.NANOSECONDS,
          "initial task should be scheduled in nanoseconds");
      check(getField(scene, "pending") != null, "pending ticket should be set after paid()");

      // Simulate 3 early wakeups -> each must reschedule with positive delay >= 1_000ns
      ScheduledTask current = initial;
      for (int attempt = 1; attempt <= 3; attempt++) {
        current.task().run();
        ScheduledTask next = loop.scheduled.poll();
        check(next != null, "early wakeup #" + attempt + " should reschedule");
        check(next.unit() == TimeUnit.NANOSECONDS && next.delay() >= 1_000L,
            "reschedule #" + attempt + " must enforce positive delay floor (>= 1000ns), got " + next.delay());
        check(getField(scene, "pending") != null,
            "pending ticket should remain active during reschedule #" + attempt);
        current = next;
      }

      // 4th early wakeup exceeds MAX_RESCHEDULES (3) -> must stop rescheduling and clear pending
      current.task().run();
      check(loop.scheduled.isEmpty(), "rescheduling must terminate once reschedule cap is reached");
      check(getField(scene, "pending") == null, "pending ticket must be cleared after hitting reschedule cap");
      check(evalCount.get() == 0, "backend must never be invoked when early wakeups hit cap");
    }
  }

  private static void testNewCastOverwriteDoesNotClearNewPendingOrObserved() throws Exception {
    RecordingLoop loop = new RecordingLoop();
    Session session = createPracticeSession(loop, "run-overwrite", ORIGIN_POSE);
    AtomicInteger evalCount = new AtomicInteger();
    try (PracticeSceneBackend backend = newStubBackend(evalCount, sampleOutcome())) {
      long now = System.nanoTime();
      installPaidPractice(session, 20L, now, TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(10));
      session.stageRoom().scheduleAuthoredPractice(backend);
      AuthoredPracticeScene scene = authoredSceneOf(session.stageRoom());

      ScheduledTask cast1Initial = loop.scheduled.poll();
      check(cast1Initial != null, "cast 1 initial task must be scheduled");
      // Trigger one early wakeup for cast 1 so cast 1 has a rescheduled callback in flight
      cast1Initial.task().run();
      ScheduledTask cast1Rescheduled = loop.scheduled.poll();
      check(cast1Rescheduled != null, "cast 1 should queue a rescheduled callback");

      // Now cast 2 arrives and overwrites pending
      installPaidPractice(session, 21L, now, TimeUnit.SECONDS.toNanos(5), TimeUnit.SECONDS.toNanos(10));
      session.stageRoom().scheduleAuthoredPractice(backend);
      Object cast2Pending = getField(scene, "pending");
      ScheduledTask cast2Initial = loop.scheduled.poll();
      check(cast2Pending != null && cast2Initial != null, "cast 2 should replace pending and schedule");

      // Stale cast 1 rescheduled callback fires -> must NOT clear cast 2's pending or queue new tasks
      cast1Rescheduled.task().run();
      check(getField(scene, "pending") == cast2Pending,
          "stale cast 1 callback must not clear cast 2 pending ticket");
      check(loop.scheduled.isEmpty(),
          "stale cast 1 callback must not reschedule after being overwritten");

      // Publish cast 3 and fire stale cast 1 callback again -> must NOT clear cast 3's observed/view
      publishSampleView(loop, session, backend, 22L);
      AuthoredPracticeScene.View cast3View = session.stageRoom().authoredPracticeView();
      check(cast3View != null && cast3View.castId() == 22L, "cast 3 view should be published");
      cast1Rescheduled.task().run();
      check(session.stageRoom().authoredPracticeView() == cast3View
          && getField(scene, "observed") != null,
          "stale cast 1 callback must not clear newer cast observed or view");
    }
  }

  public static void main(String[] args) throws Exception {
    testRoomInvalidationClearsViewAndPreventsResurrection();
    testOriginMoveClearsViewAndPreventsResurrection();
    testEarlyWakeupRescheduleCapAndPositiveDelayFloor();
    testNewCastOverwriteDoesNotClearNewPendingOrObserved();
    System.out.println("L041PracticeSceneStateTest passed (" + checks + " checks)");
  }
}
