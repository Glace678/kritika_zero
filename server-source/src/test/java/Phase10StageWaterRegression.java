import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.physics.StagePreloadCache;
import org.jfzr.physics.StagePreloadCache.Sector;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Zone;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Follow a legitimate stationary position through the game's stage motion entry, not a bare patch.
 * Resolve map names from the immutable sector catalog. Copy only the selected static sector keys
 * into a new synthetic database. No account, character, socket, live storage or external writes.
 * All coordinates are taken from the owner's bilinear export and rounded once to game floats.
 */
public final class Phase10StageWaterRegression {
  private static final int ACTOR = 17;

  public static void main(String[] args) throws Exception {
    Path nav = Path.of(args[0]).toRealPath();
    Path catalog = Path.of(args[1]).toRealPath();
    Path resource = Path.of(args[2]).toRealPath();
    System.setProperty("jfzr.p9.physics", "true");
    System.setProperty("jfzr.p10.fluid", "true");
    System.setProperty("jfzr.p9.waterNav", nav.toString());
    var wet = Phase10RoomWaterRegression.selectSites(WaterZoneInteractionService.load(nav));
    var selected = matchingSectors(catalog, wet);
    require(wet.size() == 23 && selected.keySet().equals(wet.keySet()), "Unmapped wet site");

    Path isolated = Files.createTempDirectory("phase10-motion-").resolve("sectors.db");
    try (var database = new Database(isolated.toString())) {
      populate(database, selected.values().stream().toList());
      require(StagePreloadCache.get(database).all().size() == wet.size(), "Ambiguous stage index");
      for (var pair : selected.entrySet()) {
        enter(database, resource, pair.getValue(), wet.get(pair.getKey()));
      }
    }
    System.out.printf(
        "{\"maps\":%d,\"stageMotionEntries\":%d,\"freshRooms\":%d}%n",
        selected.size(), selected.size(), selected.size());
  }

  // Multiple scenes may reuse one map. Pick one real stage/sector in stable lexical order.
  private static Map<String, Sector> matchingSectors(Path source, Map<String, Zone> wet)
      throws SQLException {
    var result = new TreeMap<String, Sector>();
    var order = Comparator.comparing(Sector::stage).thenComparing(Sector::id);
    String url = "jdbc:sqlite:" + source.toUri() + "?mode=ro&immutable=1";
    try (var connection = DriverManager.getConnection(url)) {
      for (var sector : StagePreloadCache.read(connection).all().stream().sorted(order).toList()) {
        if (wet.containsKey(sector.map())) {
          result.putIfAbsent(sector.map(), sector);
        }
      }
    }
    return result;
  }

  private static void populate(Database fixture, List<Sector> examples) throws SQLException {
    try (var connection = fixture.open();
        var schema = connection.createStatement()) {
      schema.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      schema.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,Id TEXT,SectorPath TEXT,"
              + "IsBossSector INTEGER,_parent_table TEXT,_parent_row_id INTEGER)");
      try (var stage = connection.prepareStatement("INSERT INTO StageInfo VALUES(?,?)");
          var sector =
              connection.prepareStatement("INSERT INTO Sector VALUES(?,?,?,?,'StageInfo',?)")) {
        int row = 0;
        for (var entry : examples) {
          row++;
          stage.setInt(1, row);
          stage.setString(2, entry.stage());
          stage.executeUpdate();
          sector.setInt(1, row);
          sector.setString(2, entry.id());
          sector.setString(3, entry.map() + ".exportedmap");
          sector.setBoolean(4, entry.boss());
          sector.setInt(5, row);
          sector.executeUpdate();
        }
      }
    }
  }

  private static void enter(Database fixture, Path resource, Sector sector, Zone zone) {
    var client = new Session("local-motion", null, Stage.GAME);
    client.currentStage(sector.stage());
    client.combatSector(sector.id());
    client.dungeonRunId("single-room");
    client.playerSerial(ACTOR);
    client.identityFrameSent(true);
    var site = Phase10RoomWaterRegression.centre(zone);
    float[] xyz = {(float) site.x(), (float) site.y(), (float) site.z()};
    client.scenePosition(xyz);
    client.sceneDirection(new float[] {1, 0, 0});
    var combat = client.stageRoom().combat();
    combat.bindCombat(fixture, resource, client, 1, 1, "NORMAL");
    combat.observeMotion(client, stationaryMotion(xyz));

    var events = combat.physics().drain();
    require(events.size() == 1 && events.getFirst().state().equals("enter"), "Missing wet entry");
    var event = events.getFirst();
    require(event.serial() == ACTOR && zone.wade(event.point()), "Different actor/site");
    require(event.depth() == zone.depth(event.point()), "Depth differs after float decoding");
    var surface = combat.physics().waveNormals(16);
    require(!surface.isEmpty(), "No live surface at " + sector.map());
    for (var sample : surface) {
      require(sample.layer().map().equals(sector.map()), "Selected a different map");
    }
    client.leaveStageRoom();
    var replacement = client.stageRoom().combat().physics();
    require(replacement != combat.physics(), "Room was reused");
    require(
        replacement.waveNormals(1).isEmpty() && replacement.drain().isEmpty(), "Room state leaked");
  }

  private static Packet stationaryMotion(float[] point) {
    var fields = new PacketWriter().u32(ACTOR);
    for (float coordinate : point) {
      fields.f32(coordinate);
    }
    fields.f32(0).f32(0).f32(0);
    return new Packet(2408, fields.toByteArray());
  }

  private static void require(boolean condition, String failure) {
    if (!condition) {
      throw new AssertionError(failure);
    }
  }
}
