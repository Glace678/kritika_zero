// 【模块职责】复核同地图涉水层转换、同层跨砖和离水事件。
// 【上游入口与下游输出】合成导航与新库的静态关卡，通过真实 StageCombatState 运动入口观察房间。
// 【线程模型与不变量】独立 JVM 与 SQLite，比较固定时钟的步伐冷却和实际入口。
// 【安全修改指南】只用正常移动样本，不用真实账号、地图档案或客户端执行文件。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class WaterLayerMotionRegression {
  private static final int ACTOR = 17;
  private static final String MAP = "OwnedWaterLayerFixture";
  private static final String STAGE = "WaterFixture";
  private static final String SECTOR = "Sector01";
  private static final Vec START = new Vec(.65, .35, .5);
  private static final Vec NEIGHBOR = new Vec(1.05, .35, .5);
  private static final Vec LOWER = new Vec(1.30, 0, .5);
  private static final Vec DRY = new Vec(1.45, 0, 1.04);

  private WaterLayerMotionRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Path.of(args[0]);
    Files.createDirectory(work);
    Path resources = Path.of(args[1]).toRealPath();
    checkDecimalNavigation(work);
    Path nav = navigation(work);
    System.setProperty("jfzr.p9.physics", "true");
    System.setProperty("jfzr.p10.fluid", "true");
    System.setProperty("jfzr.p9.waterNav", nav.toString());
    check(WaterZoneInteractionService.load(nav).size() == 3, "fixture navigation not loaded");
    if (args.length > 2 && "stage".equals(args[2])) {
      examineStage(work, resources);
    } else {
      examineRoom();
      examineStage(work, resources);
      beforeFluidOptIn();
      noOptIn(work, resources);
    }
    System.out.println("PASS room layer transition and normal stage motion");
  }

  private static void checkDecimalNavigation(Path work) throws Exception {
    String[] decimals = {"1.118", "-2.119", "4.137", "8.274", "16.548", "-0.0",
        "0.123456789012345", "12345678901234.5", "2.2250738585072014e-308", "1.017e+1"};
    var zones = new java.util.StringJoiner(",", "{\"zones\":[", "]}");
    for (String decimal : decimals) {
      zones.add(zone(0, 1, 0).replace("\"surfaceY\":0.0", "\"surfaceY\":" + decimal));
    }
    Path nav = work.resolve("decimal-surfaces.json");
    Files.writeString(nav, zones.toString());
    var observed = WaterZoneInteractionService.load(nav);
    check(observed.size() == decimals.length, "decimal surfaces missing");
    for (int i = 0; i < decimals.length; i++) {
      long expected = Double.doubleToRawLongBits(Double.parseDouble(decimals[i]));
      long actual = Double.doubleToRawLongBits(observed.get(i).y());
      check(expected == actual, "navigation decimal rounded twice: " + decimals[i]);
    }
  }

  private static Path navigation(Path work) throws Exception {
    String first = zone(0, 1, .35);
    String adjacent = zone(1, 2, .35);
    String lower = zone(1, 2, 0.);
    Path nav = work.resolve("nav.json");
    Files.writeString(nav, "{\"zones\":[" + first + "," + adjacent + "," + lower + "]}");
    return nav;
  }

  private static String zone(int start, int end, double level) {
    return """
        {"map":"OwnedWaterLayerFixture","surfaceY":%s,"limit":0.15,"drag":0.6,
         "depth":[0.11,0.11,0.11,0.11],"polygon":[[%d,0],[%d,0],[%d,1],[%d,1]]}
        """.formatted(level, start, end, end, start);
  }

  private static void examineRoom() {
    var room = new StageCombatState().physics();
    var other = new StageCombatState().physics();
    long start = 1_000_000_000L;
    room.observe(ACTOR, MAP, START, start);
    phase(room.drain(), "enter");
    var across = room.observe(ACTOR, MAP, NEIGHBOR, start + 150_000_000L);
    check(across.position().equals(NEIGHBOR), "same-layer step changed a valid position");
    check(room.drain().isEmpty(), "same-layer neighbor was treated as new entry");
    check(room.drainWaveContacts().isEmpty(), "same-layer movement ignored step timer");
    var landing = room.observe(ACTOR, MAP, LOWER, start + 250_000_000L);
    check(landing.position().equals(LOWER), "lower-layer entry changed a valid position");
    phase(room.drain(), "enter");
    var input = room.drainWaveContacts();
    check(input.size() == 1 && input.getFirst().actor() == ACTOR, "lower-layer foot contact missing");
    check(input.getFirst().result().sample().layer().level() == 0., "contact entered wrong elevation");
    room.observe(ACTOR, MAP, DRY, start + 550_000_000L);
    phase(room.drain(), "exit");
    check(other.waveNormals(16).isEmpty(), "another room acquired water");
    check(other.drain().isEmpty(), "another room acquired stage events");
  }

  private static void examineStage(Path work, Path resources) throws Exception {
    try (var db = new Database(work.resolve("static-sectors.db").toString())) {
      sectors(db);
      var session = session();
      var room = session.stageRoom().combat();
      room.bindCombat(db, resources, session, 1, 1, "NORMAL");
      room.observeMotion(session, normalPosition(NEIGHBOR));
      phase(room.physics().drain(), "enter");
      Thread.sleep(240);
      room.observeMotion(session, normalPosition(LOWER));
      phase(room.physics().drain(), "enter");
      session.leaveStageRoom();
      check(session.stageRoom().combat().physics().drain().isEmpty(), "stage room not isolated");
    }
  }

  private static void beforeFluidOptIn() {
    System.clearProperty("jfzr.p10.fluid");
    var room = new StageCombatState().physics();
    long start = 1_000_000_000L;
    room.observe(ACTOR, MAP, NEIGHBOR, start);
    phase(room.drain(), "enter");
    room.observe(ACTOR, MAP, LOWER, start + 250_000_000L);
    check(room.drain().isEmpty(), "legacy step cadence changed without fluid feature");
  }

  private static void noOptIn(Path work, Path resources) throws Exception {
    System.clearProperty("jfzr.p9.physics");
    try (var db = new Database(work.resolve("disabled-sectors.db").toString())) {
      sectors(db);
      var session = session();
      var room = session.stageRoom().combat();
      room.bindCombat(db, resources, session, 1, 1, "NORMAL");
      room.observeMotion(session, normalPosition(LOWER));
      check(!room.physics().enabled() && room.physics().drain().isEmpty(), "disabled physics changed");
    }
  }

  private static Session session() {
    var session = new Session("owned-water-fixture", null, Stage.GAME);
    session.currentStage(STAGE);
    session.combatSector(SECTOR);
    session.dungeonRunId("single-room-water-fixture");
    session.playerSerial(ACTOR);
    session.identityFrameSent(true);
    session.scenePosition(new float[] {(float) NEIGHBOR.x(), (float) NEIGHBOR.y(), (float) NEIGHBOR.z()});
    session.sceneDirection(new float[] {1, 0, 0});
    return session;
  }

  private static void sectors(Database db) throws SQLException {
    try (var connection = db.open(); var statement = connection.createStatement()) {
      statement.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      statement.execute("""
          CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,Id TEXT,SectorPath TEXT,
          IsBossSector INTEGER,_parent_table TEXT,_parent_row_id INTEGER)
          """);
      statement.execute("INSERT INTO StageInfo VALUES(1,'WaterFixture')");
      statement.execute("""
          INSERT INTO Sector VALUES(1,'Sector01','OwnedWaterLayerFixture.exportedmap',0,'StageInfo',1)
          """);
    }
  }

  private static Packet normalPosition(Vec point) {
    var fields = new PacketWriter().u32(ACTOR);
    fields.f32((float) point.x()).f32((float) point.y()).f32((float) point.z());
    fields.f32(0).f32(0).f32(0);
    return new Packet(2408, fields.toByteArray());
  }

  private static void phase(List<WaterZoneInteractionService.Event> events, String expected) {
    check(events.size() == 1 && expected.equals(events.getFirst().state()),
        "Expected " + expected + ", observed: " + events);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
