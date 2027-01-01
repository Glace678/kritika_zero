// 【模块职责】验证 ServerPhysicsWorld 入口向量清洗、单调时间前置守卫、冲量钳制、极值坐标边界及状态清理隔离。
// 【上游入口与下游输出】直接驱动 ServerPhysicsWorld；验证零内部 NPE、状态一致性与有界世界防护。
// 【线程模型与不变量】单线程隔离测试夹具；测试结束恢复所有修改的系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅验证入口边界契约，不修改既有回归断言。

package org.jfzr.zenith;

import java.util.List;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService.Zone;

public final class L037PhysicsWorldSanitizationTest {
  private static int assertions;

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  private static void expectIllegalArgument(Runnable action, String expectedMessage, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      if (!expectedMessage.equals(ex.getMessage())) {
        throw new AssertionError(
            label + ": expected '" + expectedMessage + "' got '" + ex.getMessage() + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  private static Zone waterTile(String map) {
    return new Zone(
        map,
        List.of(
            new Vec(0, 0.5, 0),
            new Vec(8, 0.5, 0),
            new Vec(8, 0.5, 8),
            new Vec(0, 0.5, 8)),
        1.0,
        1.2,
        0.7);
  }

  private static void nullVectorGuards() {
    var enabledWorld = new ServerPhysicsWorld(true, List.of(), List.of(), false, e -> {});
    var disabledWorld = new ServerPhysicsWorld(false, List.of(), List.of(), false, e -> {});
    Vec origin = new Vec(1, 1, 1);

    expectIllegalArgument(
        () -> enabledWorld.blocked(null, origin), "null vector", "enabled blocked null origin");
    expectIllegalArgument(
        () -> enabledWorld.blocked(origin, null), "null vector", "enabled blocked null target");
    expectIllegalArgument(
        () -> disabledWorld.blocked(null, origin), "null vector", "disabled blocked null origin");
    expectIllegalArgument(
        () -> enabledWorld.observe(1, "m", null, 100L), "null vector", "enabled observe null");
    expectIllegalArgument(
        () -> disabledWorld.observe(1, "m", null, 100L), "null vector", "disabled observe null");
    expectIllegalArgument(
        () -> enabledWorld.areaContact(1, null, 100L), "null vector", "enabled areaContact null");
    expectIllegalArgument(
        () -> disabledWorld.areaContact(1, null, 100L),
        "null vector",
        "disabled areaContact null");
    expectIllegalArgument(
        () -> ServerPhysicsWorld.clampImpulse(null), "null vector", "clampImpulse null");
  }

  private static void sanitizeNonFiniteVectors() {
    check(
        ServerPhysicsWorld.sanitizeVector(Double.NaN, 1.0, 2.0).equals(Vec.ZERO),
        "NaN x sanitized to ZERO");
    check(
        ServerPhysicsWorld.sanitizeVector(1.0, Double.POSITIVE_INFINITY, 2.0).equals(Vec.ZERO),
        "+Inf y sanitized to ZERO");
    check(
        ServerPhysicsWorld.sanitizeVector(1.0, 2.0, Double.NEGATIVE_INFINITY).equals(Vec.ZERO),
        "-Inf z sanitized to ZERO");
    Vec valid = ServerPhysicsWorld.sanitizeVector(3.5, -2.0, 4.25);
    check(valid.equals(new Vec(3.5, -2.0, 4.25)), "finite vector preserved");
  }

  private static void monotonicTimestampGuard() {
    var wall = new Box(9, new Vec(1.0, 0.0, 0.0), new Vec(1.05, 2.0, 2.0));
    var world = new ServerPhysicsWorld(true, List.of(wall), List.of(), false, e -> {});

    Vec start = new Vec(0.0, 1.0, 1.0);
    var first = world.observe(1, "m", start, 1_000L);
    check(first.hit() == -1 && first.position().equals(start), "initial observation accepted");

    var backward = world.observe(1, "m", new Vec(5.0, 1.0, 1.0), 900L);
    check(backward.position().equals(start), "regressive timestamp preserves previous position");
    check(backward.velocity().equals(Vec.ZERO), "regressive timestamp returns zero velocity");
    check(backward.hit() == -1, "regressive timestamp does not report swept wall hit");

    var duplicate = world.observe(1, "m", new Vec(5.0, 1.0, 1.0), 1_000L);
    check(duplicate.position().equals(start), "duplicate timestamp preserves previous position");
    check(duplicate.velocity().equals(Vec.ZERO), "duplicate timestamp returns zero velocity");
    check(duplicate.hit() == -1, "duplicate timestamp does not report swept wall hit");

    var forward = world.observe(1, "m", new Vec(5.0, 1.0, 1.0), 2_000L);
    check(forward.hit() == 9 && forward.position().x() < 0.8, "forward timestamp sweeps wall");

    var wrapWorld = new ServerPhysicsWorld(true, List.of(), List.of(), false, e -> {});
    long beforeWrap = Long.MAX_VALUE - 100L;
    long afterWrap = Long.MIN_VALUE + 100L;
    wrapWorld.observe(2, "m", new Vec(0.0, 1.0, 0.0), beforeWrap);
    var wrapped = wrapWorld.observe(2, "m", new Vec(1.0, 1.0, 0.0), afterWrap);
    check(wrapped.position().equals(new Vec(1.0, 1.0, 0.0)), "signed wraparound advances");
  }

  private static void checkClampedEqualAxis(Vec input, String label) {
    Vec clamped = ServerPhysicsWorld.clampImpulse(input);
    double expectedAxis = ServerPhysicsWorld.MAX_IMPULSE_SPEED / Math.sqrt(3.0);
    check(Double.isFinite(clamped.length()), label + " impulse length finite");
    check(
        Math.abs(clamped.length() - ServerPhysicsWorld.MAX_IMPULSE_SPEED) < 1e-9,
        label + " impulse clamped to 64 m/s");
    check(
        Math.abs(clamped.x() - expectedAxis) < 1e-9
            && Math.abs(clamped.y() - expectedAxis) < 1e-9
            && Math.abs(clamped.z() - expectedAxis) < 1e-9,
        label + " impulse preserves equal-axis direction");
  }

  private static void checkFiniteAreaContact(
      ServerPhysicsWorld world, Vec impulse, long now, String label) {
    var contact = world.areaContact(10, impulse, now);
    check(contact.isPresent(), label + " areaContact produces finite contact result");
    var exchange = contact.get().exchange();
    check(
        Double.isFinite(exchange.reactionX())
            && Double.isFinite(exchange.reactionY())
            && Double.isFinite(exchange.fluidWorkJoules()),
        label + " areaContact exchange values are finite");
  }

  private static void areaContactImpulseClamping() {
    Vec normal = ServerPhysicsWorld.clampImpulse(new Vec(3.0, 4.0, 0.0));
    check(normal.equals(new Vec(3.0, 4.0, 0.0)), "normal impulse unchanged");

    Vec oversized = ServerPhysicsWorld.clampImpulse(new Vec(1000.0, 0.0, 0.0));
    check(
        Math.abs(oversized.length() - ServerPhysicsWorld.MAX_IMPULSE_SPEED) < 1e-9,
        "oversized impulse clamped to 64 m/s");
    check(Math.abs(oversized.x() - 64.0) < 1e-9, "oversized impulse preserves direction");

    Vec extreme = ServerPhysicsWorld.clampImpulse(new Vec(1e308, 1e308, 1e308));
    check(Double.isFinite(extreme.length()), "1e308 impulse length finite");
    check(
        Math.abs(extreme.length() - ServerPhysicsWorld.MAX_IMPULSE_SPEED) < 1e-9,
        "1e308 impulse clamped to 64 m/s");

    checkClampedEqualAxis(new Vec(1.5e308, 1.5e308, 1.5e308), "1.5e308");
    checkClampedEqualAxis(
        new Vec(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE), "Double.MAX_VALUE");

    String previousFluid = System.getProperty("jfzr.p10.fluid");
    System.setProperty("jfzr.p10.fluid", "true");
    try {
      var world =
          new ServerPhysicsWorld(
              true,
              List.of(),
              List.of(waterTile("pool")),
              true,
              e -> {},
              ServerPhysicsWorld.DEFAULT_MAX_WORLD_COORD);
      long t0 = 1_000_000_000L;
      world.observe(10, "pool", new Vec(2.0, 1.0, 2.0), t0);
      checkFiniteAreaContact(world, new Vec(1e308, 1e308, 1e308), t0 + 50_000_000L, "clamped");
      checkFiniteAreaContact(
          world,
          new Vec(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE),
          t0 + 250_000_000L,
          "Double.MAX_VALUE");
    } finally {
      if (previousFluid == null) {
        System.clearProperty("jfzr.p10.fluid");
      } else {
        System.setProperty("jfzr.p10.fluid", previousFluid);
      }
    }
  }

  private static void boundedWorldInterceptsExtremeCoordinates() {
    expectIllegalArgument(
        () -> new ServerPhysicsWorld(true, List.of(), List.of(), false, e -> {}, 0.0),
        "invalid maxWorldCoord",
        "zero maxWorldCoord rejected");
    expectIllegalArgument(
        () -> new ServerPhysicsWorld(true, List.of(), List.of(), false, e -> {}, Double.NaN),
        "invalid maxWorldCoord",
        "NaN maxWorldCoord rejected");

    var bounded =
        new ServerPhysicsWorld(
            true,
            List.of(),
            List.of(),
            false,
            e -> {},
            ServerPhysicsWorld.DEFAULT_MAX_WORLD_COORD);
    Vec safeA = new Vec(10.0, 1.0, 10.0);
    Vec safeB = new Vec(20.0, 1.0, 20.0);
    bounded.observe(1, "m", safeA, 100L);
    bounded.observe(2, "m", safeB, 100L);

    expectIllegalArgument(
        () -> bounded.observe(1, "m", new Vec(1e308, 1.0, 1.0), 200L),
        "coordinate out of world bounds",
        "bounded observe rejects 1e308");
    expectIllegalArgument(
        () -> bounded.blocked(safeA, new Vec(1e308, 1.0, 1.0)),
        "coordinate out of world bounds",
        "bounded blocked rejects 1e308 target");
    expectIllegalArgument(
        () -> bounded.blocked(new Vec(-1e308, 1.0, 1.0), safeA),
        "coordinate out of world bounds",
        "bounded blocked rejects -1e308 origin");

    var afterReject = bounded.observe(1, "m", new Vec(11.0, 1.0, 10.0), 100L);
    check(
        afterReject.position().equals(safeA),
        "rejected extreme coordinate does not overwrite actor state");
    var otherActor = bounded.observe(2, "m", new Vec(21.0, 1.0, 20.0), 200L);
    check(
        otherActor.position().equals(new Vec(21.0, 1.0, 20.0)),
        "other actor in same room unaffected by rejected actor");

    String previousPhysics = System.getProperty("jfzr.p9.physics");
    System.setProperty("jfzr.p9.physics", "true");
    try {
      ServerPhysicsWorld configured = ServerPhysicsWorld.configured();
      check(
          configured.maxWorldCoord() == ServerPhysicsWorld.DEFAULT_MAX_WORLD_COORD,
          "configured() enables default 1e6m world bound");
      expectIllegalArgument(
          () -> configured.observe(7, "m", new Vec(1e308, 0.0, 0.0), 1_000L),
          "coordinate out of world bounds",
          "configured() intercepts 1e308 coordinate");
    } finally {
      if (previousPhysics == null) {
        System.clearProperty("jfzr.p9.physics");
      } else {
        System.setProperty("jfzr.p9.physics", previousPhysics);
      }
    }
  }

  private static void removeAndClearStateIsolation() {
    var world = new ServerPhysicsWorld(true, List.of(), List.of(), false, e -> {});
    world.observe(1, "m", new Vec(1.0, 1.0, 1.0), 5_000L);
    world.observe(2, "m", new Vec(2.0, 1.0, 2.0), 5_000L);

    world.remove(1);
    var reentered = world.observe(1, "m", new Vec(3.0, 1.0, 3.0), 100L);
    check(
        reentered.position().equals(new Vec(3.0, 1.0, 3.0)),
        "remove(actor) clears actor timestamp allowing lower timestamp on re-entry");

    var actor2Regressive = world.observe(2, "m", new Vec(9.0, 1.0, 9.0), 4_000L);
    check(
        actor2Regressive.position().equals(new Vec(2.0, 1.0, 2.0)),
        "remove(1) does not clear actor 2 timestamp");

    world.clear();
    var afterClear = world.observe(2, "m", new Vec(9.0, 1.0, 9.0), 10L);
    check(
        afterClear.position().equals(new Vec(9.0, 1.0, 9.0)),
        "clear() resets all actor timestamps");
  }

  public static void main(String[] args) {
    nullVectorGuards();
    sanitizeNonFiniteVectors();
    monotonicTimestampGuard();
    areaContactImpulseClamping();
    boundedWorldInterceptsExtremeCoordinates();
    removeAndClearStateIsolation();
    System.out.println("L037PhysicsWorldSanitizationTest PASS assertions=" + assertions);
  }
}
