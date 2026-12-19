// 【模块职责】检查共享探索布局的真实 Java DAO 入口和现存传送门保护。
// 【上游入口与下游输出】自制地面图与内存 SQLite；输出普通路线与保护拒绝凭证。
// 【线程模型与不变量】一个进程持有合成库；原生地图、玩家库和网络均不修改。
// 【安全修改指南】这是自制关卡冒烟，不能据此证明原版移动或整个探索圣柱。
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.physics.navigation.ExpandedExplorationNav;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class ExplorationSharedLayoutSmoke {
  private static final String STAGE = "owned_demo";
  private static final String SECTOR = "courtyard";
  private static final String MAP = "/Maps/Owned/Workshop.exportedmap";
  private static final String PROP = "jfzr.p14.exploration.";
  private static final String SOURCE = "eae362aa718e910689baf93aa96631e433d6f5b604646886c505f29ab3f7dcc7";

  public static void main(String[] args) throws Exception {
    Path layout = Path.of(args[0]), base = Path.of(args[1]), root = Path.of(args[2]);
    String selected = "284c20bf7c72d2b12973eabc01c59cdbf58f97bfbae171dc5a4ab994ae219cd6";
    var nav = ExpandedExplorationNav.load(layout, selected, SOURCE);
    var before = ExpandedExplorationNav.load(
        base, "90a65d482eb0dcf90feecac37368ff323000c13b6ec77f494935df8b9b9cfe6b",
        SOURCE);
    List<Integer> expected = nav.route(66, 77);
    check(!expected.isEmpty() && !nav.route(77, 66).isEmpty() && before.route(66, 77).isEmpty()
        && nav.route(66, 171).isEmpty(), "client/server paths diverged");
    checkCatalog(root, layout, selected, expected);
    System.out.println(
        "PASS: shared owned TSV, two-way opening, protected split, original-style Stage DAO veto");
    System.out.println(
        "ordinary route=" + expected + "; isolated memory SQL only; no original geometry or movement");
  }

  private static void checkCatalog(Path root, Path layout, String selected,
      List<Integer> expected) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.executeUpdate("CREATE TABLE StageInfo(row_id INTEGER,Id TEXT,StartingSectorId TEXT,"
          + "StartingPosition TEXT,StartingRectangle TEXT)");
      sql.executeUpdate("CREATE TABLE Sector(row_id INTEGER,Id TEXT,_parent_row_id TEXT,_parent_table TEXT,"
          + "SectorCenterPosition TEXT,SectorPath TEXT)");
      sql.executeUpdate("INSERT INTO StageInfo VALUES(1,'owned_demo','courtyard','(2.5,4.5)',NULL)");
      sql.executeUpdate("INSERT INTO Sector VALUES(1,'courtyard','1','StageInfo','(0,0,0)','" + MAP + "')");
      sql.execute("PRAGMA query_only=ON");
      var accepted = stage(root, 70);
      accepted.preloadExploration(db);
      check(accepted.explorationRouteFromSpawn(STAGE, SECTOR, MAP, 13.5, 4.5).isEmpty(), "opt-in not required");
      System.setProperty(PROP + "layout", layout.toString());
      System.setProperty(PROP + "layoutSha256", selected);
      System.setProperty(PROP + "sourceSha256", SOURCE);
      System.setProperty(PROP + "map", MAP);
      System.setProperty(PROP + "millimetresPerUnit", "1000");
      accepted.preloadExploration(db);
      check(accepted.explorationRouteFromSpawn(STAGE, SECTOR, MAP, 13.5, 4.5).equals(expected),
          "normal scoped route differs from client");
      check(accepted.explorationRouteFromSpawn(STAGE, "other", MAP, 13.5, 4.5).isEmpty(), "escaped sector");
      var nearGate = stage(root, 4);
      try {
        nearGate.preloadExploration(db);
        throw new AssertionError("near portal accepted");
      } catch (IllegalStateException expectedVeto) {
        check(expectedVeto.getCause().getMessage().equals("Touches protected native gate"), "wrong portal veto");
      }
    }
  }

  private static StageInfoDao stage(Path root, int gate) throws Exception {
    Path xml = root.resolve("Common/Database/Stage/own.xml");
    Files.writeString(xml, """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="owned_demo"/><StageType value="STAGE"/><StartingSectorId value="courtyard"/>
          <Sectors><item type="Apple::Sdb::Sector">
            <Id value="courtyard"/><SectorPath value="/Maps/Owned/Workshop.exportedmap"/>
            <SectorCenterPosition value="(0,0,0)"/>
            <WarpGates><item><Id value="NativeGate"/><Radius value="1"/>
              <Position value="(%d,4)"/><Direction value="(1,0,0)"/></item></WarpGates>
          </item></Sectors>
        </item></Stage></allm>
        """.formatted(gate));
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(xml));
    System.setProperty(PROP + "stageSha256", HexFormat.of().formatHex(digest));
    return new StageInfoDao(null, new WaveSpawner.View(UniversalStageCatalog.load(root, null)));
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
