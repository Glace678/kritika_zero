import java.nio.file.Files;
import java.util.*;
import org.jfzr.physics.*;

public final class PhysicsAuthorityRegressionTest {
  private static int assertions;

  static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  static void close(double a, double b) {
    check(Math.abs(a - b) < 1e-7, "expected " + b + " got " + a);
  }

  static Vec v(double x, double y, double z) {
    return new Vec(x, y, z);
  }

  static void sweeps() {
    var wall = new SweptColliderCCD.Box(9, v(1, 0, 0), v(1.05, 2, 2));
    var other = new SweptColliderCCD.Box(3, v(2, 0, 0), v(2.1, 2, 2));
    for (double distance : new double[] {3, 4, 8, 16, 32, 64, 128, 1024}) {
      var h =
          SweptColliderCCD.first(v(0, 1, 1), v(distance, 0, 0), v(.2, 0, 0), List.of(other, wall));
      check(h.id() == 9, "nearest");
      close(h.t(), .8 / distance);
      close(h.normal().x(), -1);
      check(
          SweptColliderCCD.first(v(0, 3, 1), v(distance, 0, 0), Vec.ZERO, List.of(wall)) == null,
          "parallel");
      var back = SweptColliderCCD.first(v(3, 1, 1), v(-distance, 0, 0), Vec.ZERO, List.of(wall));
      close(back.t(), 1.95 / distance);
      close(back.normal().x(), 1);
    }
    check(
        SweptColliderCCD.first(v(1, 1, 1), v(-1, 0, 0), Vec.ZERO, List.of(wall)) == null,
        "move out");
    var w = new ServerPhysicsWorld(true, List.of(wall), List.of(), false, e -> {});
    w.observe(2, "x", v(0, 1, 1), 1);
    check(w.observe(2, "x", v(80, 1, 1), 2).position().x() < .8, "clip");
    w.clear();
    check(w.observe(2, "x", v(80, 1, 1), 3).position().x() == 80, "room reset");
  }

  static void knockback() {
    for (double mass : new double[] {1, 35, 70, 120}) {
      for (boolean broken : new boolean[] {true, false}) {
        var h = KnockbackLaunchSolver.impact(v(35, 70, -20), mass, true, broken);
        close(h.deltaVelocity().scale(mass).add(h.absorbed()).minus(v(35, 70, -20)).length(), 0);
        close(h.deltaVelocity().x(), 35 * (broken ? 1 : .12) / mass);
      }
    }

    var m = new KnockbackLaunchSolver.Motion(Vec.ZERO, v(6, 3, 0), 0, false);
    int held = 0;
    for (int i = 0; i < 80; i++) {
      m = KnockbackLaunchSolver.tick(m, .01);
      if (m.apexReached() && m.hold() > 0) {
        held++;
      }
    }
    check(held >= 3, "hang at apex");
    check(m.velocity().x() < .3 && m.velocity().y() < -8, "friction and fall");
    check(FluidDragModel.attenuate(v(10, 0, 0), 1, .72, 1).x() < 5, "drag");
  }

  public static void water() throws Exception {
    var f = Files.createTempFile("p9-nav", ".json");
    Files.writeString(
        f,
        """
            {"version":1,"zones":[{"map":"test","polygon":[[0,0],[8,0],[8,8],[0,8]],
            "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.3,0.6,0.8,0.5]}]}
            """);
    var zones = WaterZoneInteractionService.load(f);
    Files.delete(f);
    var events = new ArrayList<WaterZoneInteractionService.Event>();
    var w = new ServerPhysicsWorld(true, List.of(), zones, true, events::add);
    w.observe(1, "test", v(2, 1, 2), 1);
    check(w.canFish(1, 1), "stationary");
    check(!w.canFish(2, 1), "isolation");
    w.observe(1, "test", v(3, 1, 2), 500000001L);
    w.observe(1, "test", v(4, 1, 2), 700000001L);
    check(!w.canFish(1, 700000002L), "moving");
    w.observe(1, "test", v(4, 2, 2), 900000001L);
    w.observe(1, "test", v(4, .9, 2), 1000000001L);
    check(events.get(0).state().equals("enter"), "arrive");
    check(events.get(1).effect().equals("water_step_walk"), "walk");
    check(events.get(2).effect().equals("water_step_sprint"), "sprint");
    check(events.get(3).state().equals("exit"), "exit");
    check(events.get(4).effect().equals("water_impact_heavy"), "landing");
    check(w.drain().size() == 5 && w.drain().isEmpty(), "consume once");
    var off = new ServerPhysicsWorld(false, List.of(), zones, true, events::add);
    off.observe(1, "test", v(2, 1, 2), 2);
    check(!off.canFish(1, 2) && events.size() == 5, "rollback");
  }

  public static void main(String[] args) throws Exception {
    sweeps();
    knockback();
    water();
    System.out.println("PhysicsAuthorityRegressionTest PASS assertions=" + assertions);
  }
}
