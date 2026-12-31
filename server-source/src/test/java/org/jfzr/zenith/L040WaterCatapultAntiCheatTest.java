// 【模块职责】验证 L040 水体弹射加速防作弊三层防护：areaContact 冷却节流、水格流速钳制与反冲速度单调性。
// 【上游入口与下游输出】直接驱动 WaterZoneInteractionService、WaterInteraction 与 LiveWaterPatches，断言无正向弹射。
// 【线程模型与不变量】单线程隔离夹具；恢复系统属性，不依赖外部资产或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整水体冷却或反冲钳制常量后须重跑本回归。

package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Event;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.physics.fluid.LiveWaterPatches;
import org.jfzr.physics.fluid.NavTerrain;
import org.jfzr.physics.fluid.ShallowWater;
import org.jfzr.physics.fluid.WaterInteraction;

public final class L040WaterCatapultAntiCheatTest {
  private static int assertions;

  private L040WaterCatapultAntiCheatTest() {}

  public static void main(String[] args) {
    testAreaContactCooldownAndCleanup();
    testPrePumpedFlowCannotAccelerateWadingActor();
    testWaterInteractionFluidSpeedAndImpulseClamp();
    testReactedVelocityGuardsAndDeltaClamp();
    testStillWaterRetainsDragAndSplash();
    System.out.println("L040WaterCatapultAntiCheatTest PASS assertions=" + assertions);
  }

  private static void testAreaContactCooldownAndCleanup() {
    withFluidEnabled(
        () -> {
          var service = new WaterZoneInteractionService(List.of(unitTile("arena", 0, 0)), true, e -> {});
          long t0 = 1_000_000_000L;
          service.update(10, "arena", new Vec(0.5, 1.0, 0.5), t0);

          int accepted = 0;
          for (int i = 0; i < 50; i++) {
            long ts = t0 + 1_000_000L * (i + 1);
            if (service.areaContact(10, new Vec(12.0, 0.0, 0.0), ts).isPresent()) {
              accepted++;
            }
          }
          check(accepted == 1, "50 areaContact calls within 50ms must admit only 1");
          check(service.drainContacts().size() == 1, "only 1 wave contact recorded during burst");

          check(
              service.areaContact(10, new Vec(12.0, 0.0, 0.0), t0 + 500_000L).isEmpty(),
              "backwards timestamp must not bypass areaContact cooldown");
          check(
              service.areaContact(10, new Vec(12.0, 0.0, 0.0), t0 + 175_999_999L).isEmpty(),
              "areaContact before 175ms cooldown elapses must be rejected");
          check(
              service.areaContact(10, new Vec(12.0, 0.0, 0.0), t0 + 176_000_000L).isPresent(),
              "areaContact after 175ms cooldown elapses must be accepted");

          service.forget(10);
          service.update(10, "arena", new Vec(0.5, 1.0, 0.5), t0 + 180_000_000L);
          check(
              service.areaContact(10, new Vec(8.0, 0.0, 0.0), t0 + 181_000_000L).isPresent(),
              "forget must clear per-actor areaContact cooldown");

          service.clear();
          service.update(10, "arena", new Vec(0.5, 1.0, 0.5), t0 + 190_000_000L);
          check(
              service.areaContact(10, new Vec(8.0, 0.0, 0.0), t0 + 191_000_000L).isPresent(),
              "clear must clear per-actor areaContact cooldown");
        });
  }

  private static void testPrePumpedFlowCannotAccelerateWadingActor() {
    withFluidEnabled(
        () -> {
          verifyEntrySpeedNotAmplified(0.40);
          verifyEntrySpeedNotAmplified(0.50);
        });
  }

  private static void verifyEntrySpeedNotAmplified(double targetSpeed) {
    var service = new WaterZoneInteractionService(List.of(unitTile("pump", 0, 0)), false, e -> {});
    long now = 2_000_000_000L;
    // Pump strong +X water flow using multiple actors via areaContact.
    for (int pumper = 1; pumper <= 6; pumper++) {
      service.update(pumper, "pump", new Vec(0.5, 1.0, 0.5), now);
      service.areaContact(pumper, new Vec(12.0, 0.0, 0.0), now + 1_000_000L);
    }
    now += 20_000_000L;

    // Victim wades into the pumped water at targetSpeed over 0.10s.
    double dtSeconds = 0.10;
    double stepX = targetSpeed * dtSeconds;
    service.update(99, "pump", new Vec(0.1 - stepX, 1.0, 0.5), now);
    var sample = service.update(99, "pump", new Vec(0.1, 1.0, 0.5), now + 100_000_000L);
    double observedPlanar = sample.velocity().planar();
    check(Double.isFinite(observedPlanar), "reacted planar velocity must be finite");
    check(
        observedPlanar <= targetSpeed + 1e-12,
        "wading at " + targetSpeed + " m/s must not be accelerated, got " + observedPlanar);
  }

  private static void testWaterInteractionFluidSpeedAndImpulseClamp() {
    ShallowWater patch = new ShallowWater(3, 3, 1.0, 1.0, new double[9]);
    patch.initializeLake(0.5);
    // Inject extreme fluid velocity (200 m/s -> qx = 100 at depth 0.5).
    patch.setCell(1, 1, 0.5, 100.0, 0.0);

    WaterInteraction.Exchange exchange =
        WaterInteraction.contact(
            patch, 1, 1, WaterInteraction.Action.STEP, 80.0, 0.40, 0.0, 1000.0);
    check(Double.isFinite(exchange.reactionX()), "reactionX must be finite");
    check(Double.isFinite(exchange.reactionY()), "reactionY must be finite");

    // Fluid velocity is clamped to 12.0 m/s, so reaction cannot exceed reducedMass * 0.25 * (12 - 0.4).
    double maxExpectedReaction = 80.0 * 12.0;
    check(
        Math.hypot(exchange.reactionX(), exchange.reactionY()) <= maxExpectedReaction + 1e-9,
        "WaterInteraction reaction impulse must not exceed physical upper bound");

    // Feeding this positive reaction into reactedVelocity must still keep planar speed <= 0.40.
    LiveWaterPatches.ContactResult synthetic = new LiveWaterPatches.ContactResult(exchange, null);
    Vec reacted = LiveWaterPatches.reactedVelocity(new Vec(0.40, 0.0, 0.0), synthetic);
    check(Double.isFinite(reacted.planar()), "reacted speed must be finite");
    check(
        reacted.planar() <= 0.40,
        "positive fluid reaction must never accelerate 0.40 m/s actor, got " + reacted.planar());
  }

  private static void testReactedVelocityGuardsAndDeltaClamp() {
    Vec input = new Vec(4.0, -1.5, 0.0);
    check(LiveWaterPatches.reactedVelocity(null, null) == null, "null velocity returns null");
    check(LiveWaterPatches.reactedVelocity(input, null).equals(input), "null contact returns input");

    var nanExchange = new WaterInteraction.Exchange(Double.NaN, 0.0, 0.0, null);
    var nanContact = new LiveWaterPatches.ContactResult(nanExchange, null);
    check(
        LiveWaterPatches.reactedVelocity(input, nanContact).equals(input),
        "non-finite reaction returns input velocity");

    // Huge opposite reaction (-2000 N*s -> -25 m/s) must be clamped to delta <= 6.0 m/s,
    // and resulting speed (|4 - 6| = 2.0) stays <= 4.0 while preserving vertical velocity.
    var hugeReverse = new WaterInteraction.Exchange(-2000.0, 0.0, 0.0, null);
    Vec reversed =
        LiveWaterPatches.reactedVelocity(input, new LiveWaterPatches.ContactResult(hugeReverse, null));
    check(Math.abs(reversed.x() - (-2.0)) < 1e-12, "delta speed clamped to 6.0 m/s");
    check(Math.abs(reversed.y() - (-1.5)) < 1e-12, "vertical velocity preserved");
    check(reversed.planar() <= input.planar(), "planar speed bounded by input");

    // Zero horizontal velocity with positive reaction must remain zero horizontally.
    var forwardPush = new WaterInteraction.Exchange(500.0, 300.0, 0.0, null);
    Vec zeroInput = new Vec(0.0, -2.0, 0.0);
    Vec fromZero =
        LiveWaterPatches.reactedVelocity(
            zeroInput, new LiveWaterPatches.ContactResult(forwardPush, null));
    check(fromZero.planar() == 0.0, "stationary actor must not be accelerated by water");
    check(fromZero.y() == -2.0, "stationary vertical velocity preserved");
  }

  private static void testStillWaterRetainsDragAndSplash() {
    withFluidEnabled(
        () -> {
          var events = new ArrayList<Event>();
          var service =
              new WaterZoneInteractionService(List.of(unitTile("still", 0, 0)), true, events::add);
          long t0 = 3_000_000_000L;
          service.update(7, "still", new Vec(-0.4, 1.0, 0.5), t0);
          var entered = service.update(7, "still", new Vec(0.4, 1.0, 0.5), t0 + 200_000_000L);
          // Input speed is 0.8 / 0.2 = 4.0 m/s; still water reaction + drag must strictly decelerate.
          check(
              entered.velocity().planar() > 0.0 && entered.velocity().planar() < 4.0,
              "still water must decelerate wading actor, got " + entered.velocity().planar());
          check(
              events.size() == 1 && "enter".equals(events.getFirst().state()),
              "still water entry must emit enter event");
          var contacts = service.drainContacts();
          check(
              contacts.size() == 1 && contacts.getFirst().result().exchange().splash() != null,
              "still water entry must produce splash contact");
          check(
              contacts.getFirst().result().exchange().reactionX() < 0.0,
              "still water entry must produce opposing reaction");
        });
  }

  private static Zone unitTile(String map, int x, int z) {
    return new Zone(
        map,
        List.of(
            new Vec(x, 0.5, z),
            new Vec(x + 1, 0.5, z),
            new Vec(x + 1, 0.5, z + 1),
            new Vec(x, 0.5, z + 1)),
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

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError(label);
    }
  }
}
