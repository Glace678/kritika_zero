// 【模块职责】验证水域物理边界：极小步长速度钳位、单调时间戳回绕、超大位移与深度非负契约。
// 【上游入口与下游输出】直接驱动 ServerPhysicsWorld、WaterZoneInteractionService 与 FluidDragModel。
// 【线程模型与不变量】单线程隔离夹具，断言零未捕获异常、有限速度及明确非法参数拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅覆盖边界契约，不改动既有基线回归断言。

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.FluidDragModel;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.ShallowWater;

public final class WaterPhysicsBoundaryRegressionTest {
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
            label + ": expected message '" + expectedMessage + "' got '" + ex.getMessage() + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  private static Zone rectZone(String map, double depth) {
    return new Zone(
        map,
        List.of(
            new Vec(0, depth, 0),
            new Vec(8, depth, 0),
            new Vec(8, depth, 8),
            new Vec(0, depth, 8)),
        1.0,
        1.2,
        0.7);
  }

  private static void microsecondBurstAndJitter() {
    var events = new ArrayList<WaterZoneInteractionService.Event>();
    var service = new WaterZoneInteractionService(List.of(rectZone("test", 0.5)), true, events::add);
    long t0 = 1_000_000_000L;
    service.update(1, "test", new Vec(2.0, 1.0, 2.0), t0);

    long t1 = t0 + 1_000L;
    var burst = service.update(1, "test", new Vec(2.05, 1.0, 2.0), t1);
    check(Double.isFinite(burst.velocity().planar()), "burst velocity finite");
    check(burst.velocity().planar() <= 3.125 + 1e-6, "burst planar speed clamped");
    for (var event : events) {
      check(!"water_impact_heavy".equals(event.effect()), "burst must not trigger heavy impact");
    }

    var jitterEvents = new ArrayList<WaterZoneInteractionService.Event>();
    var jitterService =
        new WaterZoneInteractionService(List.of(rectZone("test", 0.5)), true, jitterEvents::add);
    jitterService.update(2, "test", new Vec(2.0, 1.0, 2.0), t0);
    var jitter = jitterService.update(2, "test", new Vec(2.005, 1.0, 2.0), t1);
    check(jitter.velocity().planar() <= 0.5, "micro jitter stays within fishing speed");
    check(jitterService.canFish(2, t1), "micro jitter preserves canFish");
  }

  private static void monotonicTimestampWraparound() {
    var events = new ArrayList<WaterZoneInteractionService.Event>();
    var service = new WaterZoneInteractionService(List.of(rectZone("test", 0.5)), true, events::add);

    long minNear = Long.MIN_VALUE + 10L;
    long maxNear = Long.MAX_VALUE - 10L;
    var first = service.update(1, "test", new Vec(2.0, 1.0, 2.0), minNear);
    var backwards = service.update(1, "test", new Vec(2.5, 1.0, 2.0), maxNear);
    check(backwards == first, "negative wrapped elapsed returns previous sample");

    String previousFluid = System.getProperty("jfzr.p10.fluid");
    System.setProperty("jfzr.p10.fluid", "true");
    try {
      var fluidService =
          new WaterZoneInteractionService(List.of(rectZone("wrap", 0.5)), true, event -> {});
      long beforeWrap = Long.MAX_VALUE - 500_000_000L;
      long afterWrap = Long.MIN_VALUE + 500_000_000L;
      fluidService.update(7, "wrap", new Vec(2.0, 1.0, 2.0), beforeWrap);
      check(fluidService.canFish(7, afterWrap), "canFish valid across sign wraparound");
      var advanced = fluidService.update(7, "wrap", new Vec(2.2, 1.0, 2.0), afterWrap);
      check(advanced.time() == afterWrap, "forward wraparound advances sample");
      check(advanced.velocity().planar() <= 0.5, "forward wraparound speed computed with 1s elapsed");
      check(
          fluidService.canFish(7, afterWrap + 1_000_000_000L),
          "canFish stays valid after wraparound");

      long areaBeforeWrap = Long.MAX_VALUE - 100_000_000L;
      long areaAfterWrap = Long.MIN_VALUE + 100_000_000L;
      fluidService.update(8, "wrap", new Vec(3.0, 1.0, 3.0), areaBeforeWrap);
      var contact = fluidService.areaContact(8, new Vec(2.0, 0.0, 0.0), areaAfterWrap);
      check(contact.isPresent(), "areaContact accepted within 500ms across sign wraparound");
    } finally {
      if (previousFluid == null) {
        System.clearProperty("jfzr.p10.fluid");
      } else {
        System.setProperty("jfzr.p10.fluid", previousFluid);
      }
    }
  }

  private static void extremeDisplacementAtOneNanosecond() {
    var zones = List.of(rectZone("test", 0.5));
    var service = new WaterZoneInteractionService(zones, true, event -> {});
    long t0 = 1_000_000_000L;
    service.update(1, "test", new Vec(2.0, 1.0, 2.0), t0);
    var huge = service.update(1, "test", new Vec(1e300, 1.0, 2.0), t0 + 1L);
    check(Double.isFinite(huge.velocity().x()), "service huge vx finite");
    check(Double.isFinite(huge.velocity().y()), "service huge vy finite");
    check(Double.isFinite(huge.velocity().z()), "service huge vz finite");
    check(huge.velocity().length() <= 64.0 + 1e-9, "service huge speed capped at 64");

    var overflow = service.update(1, "test", new Vec(-1e308, 1.0, 2.0), t0 + 2L);
    check(Double.isFinite(overflow.velocity().length()), "service overflow speed finite");
    check(overflow.velocity().length() <= 64.0 + 1e-9, "service overflow speed capped at 64");

    var world = new ServerPhysicsWorld(true, List.of(), zones, true, event -> {});
    world.observe(2, "test", new Vec(2.0, 1.0, 2.0), t0);
    var response = world.observe(2, "test", new Vec(1e300, 1.0, 2.0), t0 + 1L);
    check(Double.isFinite(response.velocity().x()), "world huge vx finite");
    check(Double.isFinite(response.velocity().y()), "world huge vy finite");
    check(Double.isFinite(response.velocity().z()), "world huge vz finite");
    check(response.velocity().length() <= 64.0 + 1e-9, "world huge speed capped at 64");
  }

  private static void fluidEnergyValidation() {
    expectIllegalArgument(
        () -> FluidDragModel.energy(Vec.ZERO, Double.NaN), "fluid input", "energy NaN depth");
    expectIllegalArgument(
        () -> FluidDragModel.energy(Vec.ZERO, -0.1), "fluid input", "energy negative depth");
    expectIllegalArgument(
        () -> FluidDragModel.energy(null, 0.5), "fluid input", "energy null velocity");
    double zeroDepthEnergy = FluidDragModel.energy(new Vec(2.0, 0.0, 0.0), 0.0);
    check(Double.isFinite(zeroDepthEnergy) && zeroDepthEnergy >= 0.0, "energy zero depth valid");
  }

  private static void fluidEffectAndAttenuateValidation() {
    Vec plunge = new Vec(0.0, -4.0, 0.0);
    expectIllegalArgument(
        () -> FluidDragModel.effect(plunge, Double.NaN), "fluid input", "effect NaN depth");
    expectIllegalArgument(
        () -> FluidDragModel.effect(plunge, Double.POSITIVE_INFINITY),
        "fluid input",
        "effect +Infinity depth");
    expectIllegalArgument(
        () -> FluidDragModel.effect(plunge, Double.NEGATIVE_INFINITY),
        "fluid input",
        "effect -Infinity depth");
    expectIllegalArgument(
        () -> FluidDragModel.effect(plunge, -1.0), "fluid input", "effect negative depth");
    expectIllegalArgument(
        () -> FluidDragModel.effect(null, 0.5), "fluid input", "effect null velocity");
    expectIllegalArgument(
        () -> FluidDragModel.attenuate(null, 0.5, 1.0, 0.1),
        "fluid input",
        "attenuate null velocity");

    check(
        "water_impact_heavy".equals(FluidDragModel.effect(plunge, 0.0)),
        "effect plunge at zero depth stays heavy impact");
    check(
        "water_impact_heavy".equals(FluidDragModel.effect(plunge, 0.5)),
        "effect plunge in water stays heavy impact");
    check(
        "water_step_walk".equals(FluidDragModel.effect(new Vec(1.0, 0.0, 0.0), 0.5)),
        "effect slow wading stays walk");
    check(
        "water_step_sprint".equals(FluidDragModel.effect(new Vec(4.0, 0.0, 0.0), 0.5)),
        "effect fast wading stays sprint");
    Vec damped = FluidDragModel.attenuate(new Vec(4.0, -2.0, 0.0), 0.5, 1.0, 0.1);
    check(damped.x() > 0.0 && damped.x() < 4.0, "attenuate valid velocity damps horizontal speed");
  }

  private static void zoneDepthValidation() {
    expectIllegalArgument(
        () -> rectZone("bad", -5.0), "invalid navigation zone", "zone rejects negative depth");
    var shoreline =
        new Zone(
            "shore",
            List.of(
                new Vec(0, 0.0, 0),
                new Vec(4, 0.2, 0),
                new Vec(4, 0.4, 4),
                new Vec(0, 0.0, 4)),
            1.0,
            1.2,
            0.7);
    check(shoreline.vertices().size() == 4, "shoreline zero depth accepted");
  }

  private static String nestedArrays(int depth) {
    return "[".repeat(depth) + "0" + "]".repeat(depth);
  }

  private static String nestedObjects(int depth) {
    return "{\"a\":".repeat(depth) + "0" + "}".repeat(depth);
  }

  private static List<Zone> loadTempNavJson(String json) throws IOException, SQLException {
    Path file = Files.createTempFile("water-nav-boundary-", ".json");
    try {
      Files.writeString(file, json);
      return WaterZoneInteractionService.load(file);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void expectNavJsonSqlFailure(String json, String expectedFragment, String label)
      throws IOException {
    assertions++;
    try {
      loadTempNavJson(json);
    } catch (SQLException ex) {
      if (ex.getMessage() == null || !ex.getMessage().contains(expectedFragment)) {
        throw new AssertionError(
            label + ": expected SQLException containing '" + expectedFragment + "' got '"
                + ex.getMessage() + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected SQLException");
  }

  private static void deepJsonNestingValidation() throws Exception {
    String shallowJson = "{\"extra\":" + nestedArrays(64) + ",\"zones\":[]}";
    check(loadTempNavJson(shallowJson).isEmpty(), "64-level nested array unknown field accepted");

    String shallowObjJson = "{\"extra\":" + nestedObjects(64) + ",\"zones\":[]}";
    check(loadTempNavJson(shallowObjJson).isEmpty(), "64-level nested object unknown field accepted");

    expectNavJsonSqlFailure(
        "{\"extra\":" + nestedArrays(65) + ",\"zones\":[]}",
        "json nesting too deep",
        "65-level nested array rejected as SQLException");
    expectNavJsonSqlFailure(
        "{\"extra\":" + nestedObjects(65) + ",\"zones\":[]}",
        "json nesting too deep",
        "65-level nested object rejected as SQLException");
    expectNavJsonSqlFailure(
        "{\"extra\":" + nestedArrays(12_000) + ",\"zones\":[]}",
        "json nesting too deep",
        "12000-level nested array rejected without StackOverflowError");
  }

  private static Zone spacedRectZone(String map, double dx, double dz) {
    return new Zone(
        map,
        List.of(
            new Vec(0.0, 0.5, 0.0),
            new Vec(dx, 0.5, 0.0),
            new Vec(dx, 0.5, dz),
            new Vec(0.0, 0.5, dz)),
        1.0,
        1.2,
        0.7);
  }

  private static void degenerateGridSpacingValidation() {
    double[] bed = {0.0, 0.0, 0.0, 0.0};
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 1e-200, 1e-200, bed),
        "Invalid patch geometry",
        "ShallowWater rejects 1e-200 subnormal area");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 5e-4, 0.5, bed),
        "Invalid patch geometry",
        "ShallowWater rejects dx below 1e-3");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 0.5, 5e-4, bed),
        "Invalid patch geometry",
        "ShallowWater rejects dy below 1e-3");
    expectIllegalArgument(
        () -> new ShallowWater(2, 2, 1e200, 1e200, bed),
        "Invalid patch geometry",
        "ShallowWater rejects area overflow");

    Zone tinyZone = spacedRectZone("tiny", 1e-200, 1e-200);
    Zone subMmZone = spacedRectZone("submm", 5e-4, 5e-4);
    expectIllegalArgument(
        () -> NavTerrain.fromZones(List.of(tinyZone)),
        "Malformed rectangular nav-v2 terrain tile",
        "NavTerrain rejects 1e-200 rectangle");
    expectIllegalArgument(
        () -> NavTerrain.fromZones(List.of(subMmZone)),
        "Malformed rectangular nav-v2 terrain tile",
        "NavTerrain rejects sub-millimetre rectangle");

    NavTerrain validTerrain = NavTerrain.fromZones(List.of(spacedRectZone("ok", 0.12, 0.12)));
    check(
        validTerrain.locateZone(tinyZone, 4, 4).isEmpty(),
        "NavTerrain.locateZone returns empty for degenerate tile");

    ShallowWater validWater = new ShallowWater(2, 2, 0.12, 0.12, bed);
    validWater.initializeLake(0.5);
    double work = validWater.impulse(0, 0, 0.05, 0.0);
    check(Double.isFinite(work) && work > 0.0, "valid 0.12m patch impulse produces finite work");
    double dt = validWater.step(0.01);
    check(Double.isFinite(dt) && dt > 0.0, "valid 0.12m patch steps cleanly");

    ShallowWater minWater = new ShallowWater(2, 2, 1e-3, 1e-3, bed);
    minWater.initializeLake(0.5);
    double minWork = minWater.impulse(0, 0, 1e-6, 0.0);
    check(Double.isFinite(minWork) && minWork > 0.0, "minimum 1e-3m patch impulse finite");
  }

  public static void main(String[] args) throws Exception {
    microsecondBurstAndJitter();
    monotonicTimestampWraparound();
    extremeDisplacementAtOneNanosecond();
    fluidEnergyValidation();
    fluidEffectAndAttenuateValidation();
    zoneDepthValidation();
    deepJsonNestingValidation();
    degenerateGridSpacingValidation();
    multiWindowThrashingProtected();
    singleActorEdgeReentryThrottled();
    verticalDropDoesNotEvictOrBlockSubsequentWade();
    clampImpulseOverflowAndBoundaryContracts();
    System.out.println("WaterPhysicsBoundaryRegressionTest PASS assertions=" + assertions);
  }

  private static Zone unitTile(String map, int x, int z, double depth) {
    return new Zone(
        map,
        List.of(
            new Vec(x, depth, z),
            new Vec(x + 1, depth, z),
            new Vec(x + 1, depth, z + 1),
            new Vec(x, depth, z + 1)),
        1.0,
        1.2,
        0.7);
  }

  private static void withFluidEnabled(Runnable test) {
    String previousFluid = System.getProperty("jfzr.p10.fluid");
    System.setProperty("jfzr.p10.fluid", "true");
    try {
      test.run();
    } finally {
      if (previousFluid == null) {
        System.clearProperty("jfzr.p10.fluid");
      } else {
        System.setProperty("jfzr.p10.fluid", previousFluid);
      }
    }
  }

  private static void multiWindowThrashingProtected() {
    withFluidEnabled(
        () -> {
          var zones = new ArrayList<Zone>();
          for (int w = 0; w < 5; w++) {
            zones.add(unitTile("thrash", w * 64, 0, 0.5));
          }
          var events = new ArrayList<WaterZoneInteractionService.Event>();
          var service = new WaterZoneInteractionService(zones, true, events::add);
          long now = 1_000_000_000L;
          for (int round = 0; round < 10; round++) {
            for (int actor = 0; actor < 5; actor++) {
              double baseX = actor * 64.0;
              service.update(actor + 1, "thrash", new Vec(baseX - 0.5, 1.0, 0.5), now);
              now += 1_000_000L;
              service.update(actor + 1, "thrash", new Vec(baseX + 0.5, 1.0, 0.5), now);
              now += 1_000_000L;
            }
          }
          var stats = service.fluidStats().orElseThrow();
          check(stats.evictions() == 0, "five actors alternating within 100ms must not evict");
          check(stats.residentPatches() == 4, "capacity remains saturated at 4 patches");
          long enters = events.stream().filter(e -> "enter".equals(e.state())).count();
          long exits = events.stream().filter(e -> "exit".equals(e.state())).count();
          check(enters == 50 && exits == 45, "all enter and exit events remain published");

          now += 400_000_000L;
          service.update(5, "thrash", new Vec(4 * 64.0 - 0.5, 1.0, 0.5), now);
          now += 20_000_000L;
          service.update(5, "thrash", new Vec(4 * 64.0 + 0.5, 1.0, 0.5), now);
          var afterCooldown = service.fluidStats().orElseThrow();
          check(
              afterCooldown.evictions() == 1,
              "window 5 evicts oldest patch after cooldown and residency elapse");
          check(afterCooldown.residentPatches() == 4, "capacity stays bounded at 4");
        });
  }

  private static void singleActorEdgeReentryThrottled() {
    withFluidEnabled(
        () -> {
          var zones = List.of(unitTile("edge", 0, 0, 0.5));
          var events = new ArrayList<WaterZoneInteractionService.Event>();
          var service = new WaterZoneInteractionService(zones, true, events::add);
          long now = 2_000_000_000L;
          service.update(1, "edge", new Vec(-0.2, 1.0, 0.5), now);
          for (int i = 0; i < 6; i++) {
            now += 15_000_000L;
            service.update(1, "edge", new Vec(0.5, 1.0, 0.5), now);
            now += 15_000_000L;
            service.update(1, "edge", new Vec(-0.2, 1.0, 0.5), now);
          }
          check(events.size() == 12, "edge bounces still emit all enter/exit events");
          check(
              service.drainContacts().size() == 1,
              "rapid edge re-entries within cooldown produce only one fluid contact");
          now += 400_000_000L;
          service.update(1, "edge", new Vec(0.5, 1.0, 0.5), now);
          check(
              service.drainContacts().size() == 1,
              "re-entry after cooldown emits a fresh fluid contact");
          service.forget(1);
          now += 15_000_000L;
          service.update(1, "edge", new Vec(-0.2, 1.0, 0.5), now);
          now += 15_000_000L;
          service.update(1, "edge", new Vec(0.5, 1.0, 0.5), now);
          check(
              service.drainContacts().size() == 1,
              "forget clears per-actor fluid contact cooldown");
        });
  }

  private static void verticalDropDoesNotEvictOrBlockSubsequentWade() {
    withFluidEnabled(
        () -> {
          var zones = new ArrayList<Zone>();
          for (int w = 0; w < 5; w++) {
            zones.add(unitTile("vdrop", w * 64, 0, 0.5));
          }
          var service = new WaterZoneInteractionService(zones, true, event -> {});
          long now = 3_000_000_000L;
          for (int actor = 0; actor < 4; actor++) {
            double baseX = actor * 64.0;
            service.update(actor + 1, "vdrop", new Vec(baseX - 0.5, 1.0, 0.5), now);
            now += 20_000_000L;
            service.update(actor + 1, "vdrop", new Vec(baseX + 0.5, 1.0, 0.5), now);
            now += 20_000_000L;
          }
          service.drainContacts();
          now += 300_000_000L;

          double fifthX = 4 * 64.0 + 0.5;
          service.update(5, "vdrop", new Vec(fifthX, 1.8, 0.5), now);
          for (int i = 0; i < 3; i++) {
            now += 400_000_000L;
            service.update(5, "vdrop", new Vec(fifthX, 1.8, 0.5), now);
            now += 20_000_000L;
            service.update(5, "vdrop", new Vec(fifthX, 1.0, 0.5), now);
          }
          var afterDrop = service.fluidStats().orElseThrow();
          check(afterDrop.evictions() == 0, "vertical drop on 5th window must not evict");
          check(afterDrop.residentPatches() == 4, "all four original patches remain resident");
          check(service.drainContacts().isEmpty(), "vertical drop produces no fluid contact");

          now += 20_000_000L;
          service.update(5, "vdrop", new Vec(fifthX - 1.0, 1.0, 0.5), now);
          now += 20_000_000L;
          service.update(5, "vdrop", new Vec(fifthX, 1.0, 0.5), now);
          var afterHoriz = service.fluidStats().orElseThrow();
          check(service.drainContacts().size() == 1, "subsequent horizontal wade produces impulse");
          check(afterHoriz.evictions() == 1, "horizontal wade admits 5th window after residency");
          check(afterHoriz.residentPatches() == 4, "resident capacity stays bounded at 4");

          now += 20_000_000L;
          service.update(5, "vdrop", new Vec(fifthX - 1.0, 1.0, 0.5), now);
          now += 20_000_000L;
          service.update(5, "vdrop", new Vec(fifthX, 1.0, 0.5), now);
          check(service.drainContacts().isEmpty(), "horizontal wade records actor cooldown");
        });
  }

  private static void clampImpulseOverflowAndBoundaryContracts() {
    expectIllegalArgument(
        () -> ServerPhysicsWorld.clampImpulse(null),
        "null vector",
        "clampImpulse rejects null vector");

    Vec zero = new Vec(0.0, 0.0, 0.0);
    check(ServerPhysicsWorld.clampImpulse(zero).equals(Vec.ZERO), "zero impulse returns ZERO");

    Vec normal = new Vec(3.0, 4.0, 0.0);
    check(ServerPhysicsWorld.clampImpulse(normal).equals(normal), "normal impulse preserved");

    Vec tiny = new Vec(1e-300, 0.0, 0.0);
    check(ServerPhysicsWorld.clampImpulse(tiny).equals(tiny), "tiny non-zero impulse preserved");

    Vec allMax = new Vec(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);
    Vec clampedAllMax = ServerPhysicsWorld.clampImpulse(allMax);
    double expectedDiag = ServerPhysicsWorld.MAX_IMPULSE_SPEED / Math.sqrt(3.0);
    check(clampedAllMax.length() <= ServerPhysicsWorld.MAX_IMPULSE_SPEED + 1e-9,
        "all-axis MAX_VALUE clamped within 64 m/s");
    check(Math.abs(clampedAllMax.length() - ServerPhysicsWorld.MAX_IMPULSE_SPEED) < 1e-9,
        "all-axis MAX_VALUE clamped to exact 64 m/s");
    check(Math.abs(clampedAllMax.x() - expectedDiag) < 1e-9
            && Math.abs(clampedAllMax.y() - expectedDiag) < 1e-9
            && Math.abs(clampedAllMax.z() - expectedDiag) < 1e-9,
        "all-axis MAX_VALUE preserves diagonal direction");

    Vec singleAxisPos = ServerPhysicsWorld.clampImpulse(new Vec(Double.MAX_VALUE, 0.0, 0.0));
    check(singleAxisPos.length() <= ServerPhysicsWorld.MAX_IMPULSE_SPEED + 1e-9,
        "single-axis +MAX_VALUE clamped within 64 m/s");
    check(Math.abs(singleAxisPos.x() - ServerPhysicsWorld.MAX_IMPULSE_SPEED) < 1e-9
            && singleAxisPos.y() == 0.0
            && singleAxisPos.z() == 0.0,
        "single-axis +MAX_VALUE preserves +X direction");

    Vec singleAxisNeg = ServerPhysicsWorld.clampImpulse(new Vec(0.0, -Double.MAX_VALUE, 0.0));
    check(singleAxisNeg.length() <= ServerPhysicsWorld.MAX_IMPULSE_SPEED + 1e-9,
        "single-axis -MAX_VALUE clamped within 64 m/s");
    check(singleAxisNeg.x() == 0.0
            && Math.abs(singleAxisNeg.y() + ServerPhysicsWorld.MAX_IMPULSE_SPEED) < 1e-9
            && singleAxisNeg.z() == 0.0,
        "single-axis -MAX_VALUE preserves -Y direction");
  }
}
