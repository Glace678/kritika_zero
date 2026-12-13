import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.protocol.StageCombatState;

/**
 * Exercise the stage's public room physics with one real wet site per exported map. Coordinates in
 * metres; clock in nanoseconds. A pressure impulse may affect the fluid and the sample velocity,
 * never the character coordinates or another room. No player data or live socket.
 */
public final class Phase10RoomWaterRegression {
  private static final int ACTOR = 17;
  private static final long START = 1_000_000_000L;
  private static final long TICK = 16_666_667L;
  private static final Vec IMPULSE = new Vec(2.5, 0, 0.8);

  private static void require(boolean condition, String fact) {
    if (!condition) {
      throw new AssertionError(fact);
    }
  }

  public static void main(String[] args) throws Exception {
    System.clearProperty("jfzr.p9.waterNav");
    System.clearProperty("jfzr.p9.physics");
    System.setProperty("jfzr.p10.fluid", "true");
    require(!new StageCombatState().physics().enabled(), "Fluid alone cannot activate physics");
    System.setProperty("jfzr.p9.physics", "true");
    require(new StageCombatState().physics().waveNormals(1).isEmpty(), "No terrain supplied");
    Path full = Path.of(args[0]).toRealPath();
    var zones = WaterZoneInteractionService.load(full);
    require(zones.size() == 18_606, "Expected full navigation export");
    System.setProperty("jfzr.p9.waterNav", full.toString());
    var sites = selectSites(zones);
    require(sites.size() == 23, "Expected a wet site on every map");
    var stage = new StageCombatState();
    var observer = new StageCombatState();
    int normals = 0;
    for (var site : sites.values()) {
      normals += checkSite(stage.physics(), site);
      require(observer.physics().waveNormals(1).isEmpty(), "Terrain sharing leaked a wave");
    }
    System.out.printf(
        "{\"maps\":%d,\"inputZones\":%d,\"verifiedNormals\":%d,\"areaContacts\":%d}%n",
        sites.size(), zones.size(), normals, sites.size());
  }

  static Vec centre(Zone tile) {
    Vec point = tile.vertices().getFirst().add(tile.vertices().get(2)).scale(0.5);
    return new Vec(point.x(), tile.y(), point.z());
  }

  static Map<String, Zone> selectSites(List<Zone> zones) {
    Map<String, Zone> sites = new LinkedHashMap<>();
    // Use the original bilinear centre, not a made-up water depth or terrain offset.
    for (var tile : zones) {
      Vec point = centre(tile);
      if (tile.wade(point) && tile.depth(point) > 0.15) {
        sites.putIfAbsent(tile.map(), tile);
      }
    }
    return sites;
  }

  private static int checkSite(ServerPhysicsWorld room, Zone site) {
    Vec point = centre(site);
    room.observe(ACTOR, site.map(), point, START);
    require(room.canFish(ACTOR, START), "Stationary contact: " + site.map());
    var entered = room.drain();
    require(entered.size() == 1 && entered.getFirst().state().equals("enter"), "Wet entry");
    var result = room.areaContact(ACTOR, IMPULSE, START + TICK).orElseThrow();
    require(result.exchange().splash() != null, "No surface response: " + site.map());
    require(
        result.exchange().reactionX() < 0 && result.exchange().reactionY() < 0, "Reaction sign");
    var delivered = room.drainWaveContacts();
    require(
        delivered.size() == 1 && delivered.getFirst().result().equals(result), "Contact journal");
    for (int index = 2; index <= 16; index++) {
      var sample = room.observe(ACTOR, site.map(), point, START + TICK * index);
      require(sample.position().equals(point), "A wave must not change coordinates");
    }
    int count = checkNormals(room, site.map());
    room.remove(ACTOR);
    require(room.areaContact(ACTOR, IMPULSE, START + TICK * 17).isEmpty(), "Stale actor");
    room.clear();
    require(room.waveNormals(1).isEmpty(), "Stale room");
    return count;
  }

  private static int checkNormals(ServerPhysicsWorld room, String map) {
    var normals = room.waveNormals(256);
    require(!normals.isEmpty() && normals.size() <= 256, "Normal count: " + map);
    for (var sample : normals) {
      var normal = sample.normal();
      double length = Math.hypot(normal.vertical(), Math.hypot(normal.x(), normal.y()));
      require(sample.layer().map().equals(map), "Wrong water layer");
      require(Double.isFinite(sample.height()) && sample.depth() >= 0, "Nonphysical surface");
      require(normal.vertical() > 0 && Math.abs(length - 1) < 1e-13, "Not a unit normal");
    }
    return normals.size();
  }
}
