import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Zone;

/**
 * Public room-entry validation. Server positions are in metres, input clocks in nanoseconds. Two
 * rooms may share immutable terrain, never momentum or contact queues. No server, client, account
 * or persistent database is involved.
 */
public final class Phase10WorldEntryRegression {
  private static final long START = 1_000_000_000L;
  private static final int ACTOR = 7;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError(label);
    }
  }

  public static void main(String[] args) throws Exception {
    System.clearProperty("jfzr.p10.fluid");
    bvhMatchesLinear();
    check(walk(false) == 2.0, "Default movement changed");
    System.setProperty("jfzr.p10.fluid", "true");
    check(walk(true) < 2.0, "Expected opposite observed impulse");
    fullTerrain(Path.of(args[0]));
    System.out.println(
        "PASS room BVH, motion contact, area contact, room isolation and 23-map projections");
  }

  private static void bvhMatchesLinear() {
    Box nearest = new Box(114, new Vec(2, 0, 0), new Vec(3, 1, 1));
    var boxes = new ArrayList<Box>();
    for (int offset = 0; offset < 80; offset++) {
      boxes.add(new Box(offset, new Vec(20 + offset, 0, 0), new Vec(21 + offset, 1, 1)));
    }
    boxes.add(nearest);
    var large = new ServerPhysicsWorld(true, boxes, List.of(), false, event -> {});
    var scalar = new ServerPhysicsWorld(true, List.of(nearest), List.of(), false, event -> {});
    Vec start = new Vec(0, 0.5, 0.5);
    Vec finish = new Vec(100, 0.5, 0.5);
    check(large.blocked(start, finish) && scalar.blocked(start, finish), "Room collision query");
    large.observe(ACTOR, "ground", start, START);
    scalar.observe(ACTOR, "ground", start, START);
    var indexedHit = large.observe(ACTOR, "ground", finish, START + 100_000_000);
    var simpleHit = scalar.observe(ACTOR, "ground", finish, START + 100_000_000);
    check(indexedHit.equals(simpleHit) && indexedHit.hit() == nearest.id(), "Indexed room hit");
  }

  private static double walk(boolean enabled) {
    Zone zone =
        new Zone(
            "pool",
            List.of(new Vec(0, 0.5, 0), new Vec(2, 0.5, 0), new Vec(2, 0.5, 2), new Vec(0, 0.5, 2)),
            0,
            1.2,
            0.72);
    var world = new ServerPhysicsWorld(true, List.of(), List.of(zone), false, event -> {});
    world.observe(ACTOR, "pool", new Vec(0.5, 0, 1), START);
    long later = START + 500_000_000L;
    var response = world.observe(ACTOR, "pool", new Vec(1.5, 0, 1), later);
    var regular = world.drain();
    check(
        regular.size() == 2
            && regular.get(0).state().equals("enter")
            && regular.get(1).state().equals("step"),
        "Original event order");
    check(response.position().equals(new Vec(1.5, 0, 1)), "No authoritative teleport");
    if (enabled) {
      var exchange = world.drainWaveContacts();
      check(exchange.size() == 1 && exchange.getFirst().actor() == ACTOR, "One actor exchange");
      double expected = 2 + exchange.getFirst().result().exchange().reactionX() / 80;
      check(Math.abs(expected - response.velocity().x()) < 1e-13, "Actor reaction");
      var skill = world.areaContact(ACTOR, new Vec(3, 0, 0), later);
      check(skill.isPresent() && skill.get().exchange().splash() != null, "Approved splash");
      check(world.drainWaveContacts().size() == 1, "Bounded contact journal");
      check(!world.waveNormals(32).isEmpty(), "Normal samples");
    } else {
      check(world.waveNormals(32).isEmpty(), "No default allocation");
    }
    world.remove(ACTOR);
    check(world.areaContact(ACTOR, Vec.ZERO, later).isEmpty(), "Removed actor");
    world.clear();
    check(world.waveNormals(32).isEmpty() && world.drainWaveContacts().isEmpty(), "Room reset");
    return response.velocity().x();
  }

  private static void fullTerrain(Path path) throws Exception {
    var zones = WaterZoneInteractionService.load(path);
    check(zones.size() == 18606, "Wrong nav source");
    System.setProperty("jfzr.p9.physics", "true");
    System.setProperty("jfzr.p9.waterNav", path.toAbsolutePath().toString());
    ServerPhysicsWorld session = ServerPhysicsWorld.configured();
    ServerPhysicsWorld other = ServerPhysicsWorld.configured();
    var maps = zones.stream().map(Zone::map).distinct().toList();
    check(maps.size() == 23, "Missing map IDs");
    int faces = 0;
    for (String map : maps) {
      var projection = session.projectedNavigation(map, List.of());
      faces += projection.mesh().triangles().size();
    }
    check(faces == 37212, "Incomplete projection");
    var site =
        zones.stream().filter(Phase10WorldEntryRegression::wetCentre).findFirst().orElseThrow();
    session.observe(ACTOR, site.map(), centre(site), START);
    check(!session.waveNormals(1).isEmpty(), "Configured room must expose measured water");
    check(other.waveNormals(1).isEmpty(), "Cached terrain must not leak momentum");
    System.out.println(
        "raw_zones=" + zones.size() + " maps=" + maps.size() + " constrained_faces=" + faces);
  }

  private static Vec centre(Zone zone) {
    Vec middle = zone.vertices().get(0).add(zone.vertices().get(2)).scale(0.5);
    return new Vec(middle.x(), zone.y(), middle.z());
  }

  private static boolean wetCentre(Zone zone) {
    return zone.wade(centre(zone)) && zone.depth(centre(zone)) > 0.15;
  }
}
