/* 【模块职责】无头自包含单测：验证传送门二维近距校验原语、关卡图构造/链接不变量与迷宫/限时任务缺文件守卫。
 * 【上游入口与下游输出】直接驱动 StagePortals、StageGraph、UniversalStageCatalog、ParallelMazeReader 与 SpecialTimeAttackCatalog。
 * 【线程模型与不变量】全部临时 XML 与目录隔离在 /tmp 下并在 finally 清理，不依赖外部私有资源包或数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增门距、图构造或目录完整性规则时同步补齐正反例并重跑本测试。
 */

package org.jfzr.hardening;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.protocol.ItemHash;
import org.jfzr.world.stage.ParallelMazeReader;
import org.jfzr.world.stage.SpecialTimeAttackCatalog;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Endpoint;
import org.jfzr.world.stage.StageGraph.Gate;
import org.jfzr.world.stage.StageGraph.Link;
import org.jfzr.world.stage.StageGraph.Point;
import org.jfzr.world.stage.StageGraph.Sector;
import org.jfzr.world.stage.StageGraph.Vector;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.jfzr.world.stage.WaveDependencies;

public final class L143PortalAndGraphGuardTest {
  private static int checks;

  private L143PortalAndGraphGuardTest() {}

  public static void main(String[] args) throws Exception {
    testWithinGateReach();
    testStageGraphInvariants();
    testStageGraphLinkInvariants();
    testStageGraphReaderLinks();
    testStageGraphReaderLocalEndpoints();
    testStageListReaderBinaryLinks();
    testParallelMazeMissingAndValidSources();
    testSpecialTimeAttackMissingAndValidSources();
    System.out.println("PASS L143PortalAndGraphGuardTest checks=" + checks);
  }

  private static void testWithinGateReach() {
    var gates = Map.of(
        "GateStd", new Gate("GateStd", new Point(10.0, 20.0), new Vector(0, 0, 1), 3.0),
        "GateNullRadius", new Gate("GateNullRadius", new Point(0.0, 0.0), new Vector(0, 0, 1), null),
        "GateZeroRadius", new Gate("GateZeroRadius", new Point(0.0, 0.0), new Vector(0, 0, 1), 0.0),
        "GateNegRadius", new Gate("GateNegRadius", new Point(0.0, 0.0), new Vector(0, 0, 1), -1.0));
    var stage = stageWith("StageReach", "S1", 0, 0, Map.of("S1", sector("S1", gates)));

    check(StagePortals.withinGateReach(stage, "S1", "GateStd", 10.0, 20.0, 0.5),
        "门中心坐标应在可达范围内");
    check(StagePortals.withinGateReach(stage, "S1", "GateStd", 13.0, 24.0, 2.0),
        "欧氏距离恰好等于 radius + tolerance 应通过");
    check(!StagePortals.withinGateReach(stage, "S1", "GateStd", 13.0, 24.1, 2.0),
        "超出 radius + tolerance 的坐标应拒绝");

    double fallback = StagePortals.DEFAULT_GATE_RADIUS;
    check(StagePortals.withinGateReach(stage, "S1", "GateNullRadius", fallback, 0.0, 0.0),
        "缺省半径应按安全正容差兜底");
    check(!StagePortals.withinGateReach(stage, "S1", "GateNullRadius", fallback + 0.5, 0.0, 0.0),
        "缺省半径兜底边界外应拒绝");
    check(StagePortals.withinGateReach(stage, "S1", "GateZeroRadius", fallback + 0.5, 0.0, 0.5),
        "零半径应按安全正容差叠加 tolerance 兜底");
    check(!StagePortals.withinGateReach(stage, "S1", "GateNegRadius", 0.0, 0.0, 5.0),
        "负半径门几何应直接拒绝");

    check(!StagePortals.withinGateReach(stage, "S1", "GateStd", Double.NaN, 20.0, 1.0),
        "NaN x 坐标必须拒绝");
    check(!StagePortals.withinGateReach(stage, "S1", "GateStd", 10.0, Double.POSITIVE_INFINITY, 1.0),
        "Infinity z 坐标必须拒绝");
    check(!StagePortals.withinGateReach(stage, "S1", "GateStd", 10.0, 20.0, Double.NaN),
        "NaN tolerance 必须拒绝");
    check(!StagePortals.withinGateReach(stage, "S1", "GateStd", 10.0, 20.0, -0.1),
        "负 tolerance 必须拒绝");
    check(!StagePortals.withinGateReach(stage, "Unknown", "GateStd", 10.0, 20.0, 1.0),
        "未知扇区必须拒绝");
    check(!StagePortals.withinGateReach(stage, "S1", "UnknownGate", 10.0, 20.0, 1.0),
        "未知门必须拒绝");
    check(!StagePortals.withinGateReach(null, "S1", "GateStd", 10.0, 20.0, 1.0),
        "空 StageGraph 必须拒绝");
  }

  private static void testStageGraphInvariants() {
    var s1 = sector("S1", Map.of());
    var valid = stageWith("StageValid", "S1", 0, 0, Map.of("S1", s1));
    check("S1".equals(valid.start()), "合法 start 扇区应允许构造");

    var emptySectors = stageWith("StageEmpty", "GhostStart", 0, 0, Map.of());
    check(emptySectors.sectors().isEmpty(), "空扇区测试夹具应兼容 start 判空");

    var blankStart = stageWith("StageBlankStart", "", 0, 0, Map.of("S1", s1));
    check("".equals(blankStart.start()), "空 start 测试夹具应允许构造");

    expectThrows(IllegalArgumentException.class,
        () -> stageWith("StageMissingStart", "MissingSector", 0, 0, Map.of("S1", s1)),
        "缺失 start 扇区应拒绝构造");
    expectThrows(IllegalArgumentException.class,
        () -> stageWith("StageNegTime", "S1", -1, 0, Map.of("S1", s1)),
        "负 timeAttackSeconds 应拒绝构造");
    expectThrows(IllegalArgumentException.class,
        () -> stageWith("StageNegDeaths", "S1", 0, -2, Map.of("S1", s1)),
        "负 fatalPlayerDeaths 应拒绝构造");
  }

  private static void testStageGraphLinkInvariants() {
    var e1 = new Endpoint("LinkStage", "S1", "G1");
    var e2 = new Endpoint("LinkStage", "S2", "G2");
    var e3 = new Endpoint("LinkStage", "S2", "G3");

    var valid = new Link(List.of(e1, e2));
    check(valid.endpoints().size() == 2, "合法双端不同端点应允许直接构造 Link");
    expectThrows(NullPointerException.class, () -> new Link(null),
        "null 端点列表应拒绝构造 Link");
    expectThrows(NullPointerException.class, () -> new Link(Arrays.asList(e1, null)),
        "包含 null 元素的端点列表应拒绝构造 Link");
    expectThrows(IllegalArgumentException.class, () -> new Link(List.of()),
        "0 端点列表应拒绝构造 Link");
    expectThrows(IllegalArgumentException.class, () -> new Link(List.of(e1)),
        "单端点列表应拒绝构造 Link");
    expectThrows(IllegalArgumentException.class, () -> new Link(List.of(e1, e2, e3)),
        "3 端点列表应拒绝构造 Link");
    expectThrows(IllegalArgumentException.class, () -> new Link(List.of(e1, e1)),
        "自环端点列表应拒绝构造 Link");
  }

  private static void testStageGraphReaderLinks() throws Exception {
    String twoEndpoints = """
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        <item><StageId value="LinkStage"/><SectorId value="S2"/><WarpGateId value="G2"/></item>
        """;
    var okCatalog = loadTempStageCatalog(stageXml(twoEndpoints));
    check(okCatalog.stage("LinkStage") != null && okCatalog.stage("LinkStage").links().size() == 1,
        "合法双端不同端点链接应解析成功");

    String emptyEndpoints = "";
    expectThrows(IllegalStateException.class,
        () -> loadTempStageCatalog(stageXml(emptyEndpoints)),
        "0 端点 WarpGateLinkInfos 应拒绝加载");

    String singleEndpoint = """
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        """;
    expectThrows(IllegalStateException.class,
        () -> loadTempStageCatalog(stageXml(singleEndpoint)),
        "单端点 WarpGateLinkInfos 应拒绝加载");

    String threeEndpoints = """
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        <item><StageId value="LinkStage"/><SectorId value="S2"/><WarpGateId value="G2"/></item>
        <item><StageId value="LinkStage"/><SectorId value="S2"/><WarpGateId value="G3"/></item>
        """;
    expectThrows(IllegalStateException.class,
        () -> loadTempStageCatalog(stageXml(threeEndpoints)),
        "3 端点 WarpGateLinkInfos 应拒绝加载");

    String selfLoop = """
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        """;
    expectThrows(IllegalStateException.class,
        () -> loadTempStageCatalog(stageXml(selfLoop)),
        "重复自环 WarpGateLinkInfos 应拒绝加载");
  }

  private static void testStageGraphReaderLocalEndpoints() throws Exception {
    String danglingSector = """
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        <item><StageId value="LinkStage"/><SectorId value="MissingSector"/><WarpGateId value="G2"/></item>
        """;
    expectThrows(IllegalStateException.class,
        () -> loadTempStageCatalog(stageXml(danglingSector)),
        "同关悬空扇区端点应在 XML 加载期拒绝");

    String danglingGate = """
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        <item><StageId value="LinkStage"/><SectorId value="S2"/><WarpGateId value="MissingGate"/></item>
        """;
    expectThrows(IllegalStateException.class,
        () -> loadTempStageCatalog(stageXml(danglingGate)),
        "同关悬空门名端点应在 XML 加载期拒绝");

    String crossStage = """
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        <item><StageId value="OtherStage"/><SectorId value="RemoteSector"/><WarpGateId value="RemoteGate"/></item>
        """;
    var crossCatalog = loadTempStageCatalog(stageXml(crossStage));
    check(crossCatalog.stage("LinkStage") != null && crossCatalog.stage("LinkStage").links().size() == 1,
        "合法跨关传送门链接应放行");
  }

  private static void testStageListReaderBinaryLinks() throws Exception {
    String validXml = stageXml("""
        <item><StageId value="LinkStage"/><SectorId value="S1"/><WarpGateId value="G1"/></item>
        <item><StageId value="LinkStage"/><SectorId value="S2"/><WarpGateId value="G2"/></item>
        """);
    var e1 = new Endpoint("LinkStage", "S1", "G1");
    var e2 = new Endpoint("LinkStage", "S2", "G2");

    var okCatalog = loadTempStageCatalogWithBinary(validXml, encodeBinaryStage("LinkStage", e1, e2));
    var binaryStage = okCatalog.references().binary().get("LinkStage");
    check(binaryStage != null && binaryStage.graph().links().size() == 1,
        "二进制 StageList 合法双端链接应正常加载");

    var failure = expectThrows(IllegalStateException.class,
        () -> loadTempStageCatalogWithBinary(validXml, encodeBinaryStage("LinkStage", e1, e1)),
        "二进制 StageList 自环链接应由 Link 构造器拒绝加载");
    check(failure.getCause() instanceof IllegalArgumentException
            && failure.getCause().getMessage().contains("self-loop"),
        "二进制 StageList 自环拒绝的根因应为 self-loop IllegalArgumentException");
  }

  private static void testParallelMazeMissingAndValidSources() throws Exception {
    Path dir = Files.createTempDirectory("l143-maze-guard-");
    try {
      check(ParallelMazeReader.missingPointSources(dir).size() == 2,
          "空目录应报告 2 份缺失的 ParallelMaze 积分源文件");
      expectThrows(IllegalStateException.class,
          () -> ParallelMazeReader.requirePointSources(dir),
          "缺文件时 requirePointSources 应抛出 IllegalStateException");
      expectThrows(IllegalStateException.class,
          () -> ParallelMazeReader.readPointsStrict(dir),
          "缺文件时 readPointsStrict 应抛出 IllegalStateException");

      Path itemDir = dir.resolve("Item");
      Files.createDirectories(itemDir);
      Files.writeString(itemDir.resolve("Consume_CN.xml"), consumeXml(), StandardCharsets.UTF_8);
      check(ParallelMazeReader.missingPointSources(dir).size() == 1,
          "仅存在 Consume_CN.xml 时应报告 1 份缺失文件");
      expectThrows(IllegalStateException.class,
          () -> ParallelMazeReader.readPointsStrict(dir),
          "仅存在部分文件时 readPointsStrict 仍应拒绝");

      Files.writeString(itemDir.resolve("ItemBundleDropInfo.xml"), bundleDropXml(),
          StandardCharsets.UTF_8);
      check(ParallelMazeReader.missingPointSources(dir).isEmpty(),
          "两份积分 XML 齐备时缺失列表应为空");
      ParallelMazeReader.requirePointSources(dir);
      var points = ParallelMazeReader.readPointsStrict(dir);
      check(points.size() == 1 && points.get("BundlePoint10").value() == 10,
          "严格读取应解析出固定积分 10 的有效映射");
    } finally {
      deleteTempDir(dir);
    }
  }

  private static void testSpecialTimeAttackMissingAndValidSources() throws Exception {
    Path dir = Files.createTempDirectory("l143-sta-guard-");
    try {
      var lenient = SpecialTimeAttackCatalog.load(dir, null);
      check(!lenient.hasLoadedSources() && lenient.rules().isEmpty(),
          "离线宽松加载缺失目录应保持兼容且标记 hasLoadedSources=false");
      expectThrows(IllegalStateException.class,
          lenient::requireLoadedSources,
          "空载目录调用 requireLoadedSources 应抛出 IllegalStateException");
      expectThrows(IllegalStateException.class,
          () -> SpecialTimeAttackCatalog.loadStrict(dir, null),
          "缺失资源目录调用 loadStrict 应抛出 IllegalStateException");

      Path preventLeave = dir.resolve("PreventLeave");
      Files.createDirectories(preventLeave);
      Files.writeString(preventLeave.resolve("SpecialTimeAttackInfo.xml"), specialTimeAttackXml(),
          StandardCharsets.UTF_8);

      var strict = SpecialTimeAttackCatalog.loadStrict(dir, null);
      check(strict.hasLoadedSources() && strict.xmlRows() == 1 && strict.rules().containsKey("STA_01"),
          "存在有效 XML 时 loadStrict 应成功并标记已加载来源");
      strict.requireLoadedSources();
    } finally {
      deleteTempDir(dir);
    }
  }

  private static UniversalStageCatalog loadTempStageCatalog(String xml) throws Exception {
    return loadTempStageCatalogWithBinary(xml, null);
  }

  private static UniversalStageCatalog loadTempStageCatalogWithBinary(
      String xml, byte[] stageListRow) throws Exception {
    Path dir = Files.createTempDirectory("l143-stage-link-");
    try {
      Path stageDir = dir.resolve("Common/Database/Stage");
      Files.createDirectories(stageDir);
      Files.writeString(stageDir.resolve("LinkStage.xml"), xml, StandardCharsets.UTF_8);
      Path binaryDb = null;
      if (stageListRow != null) {
        binaryDb = dir.resolve("StageList.db");
        writeStageListDb(binaryDb, "LinkStage", stageListRow);
      }
      return UniversalStageCatalog.load(dir, binaryDb);
    } finally {
      deleteTempDir(dir);
    }
  }

  private static void writeStageListDb(Path dbPath, String stageId, byte[] payload) throws Exception {
    try (var conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        var stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE StageList (Hash INTEGER NOT NULL, SerializedBinary BLOB NOT NULL)");
      try (var insert = conn.prepareStatement(
          "INSERT INTO StageList (Hash, SerializedBinary) VALUES (?, ?)")) {
        insert.setLong(1, ItemHash.of(stageId));
        insert.setBytes(2, payload);
        insert.executeUpdate();
      }
    }
  }

  private static byte[] encodeBinaryStage(String stageId, Endpoint first, Endpoint second) {
    var out = new ByteArrayOutputStream();
    writeUtf16(out, "Apple::Sdb::StageInfo");
    writeUtf16(out, stageId);
    for (int i = 0; i < 4; i++) {
      writeUtf16(out, "");
    }
    out.writeBytes(new byte[13 * Integer.BYTES]);
    writeUtf16(out, "S1");
    writeUtf16(out, "");
    out.writeBytes(new byte[3 * Float.BYTES]);
    writeInt(out, 1);
    writeInt(out, 2);
    writeEndpoint(out, first);
    writeEndpoint(out, second);
    writeInt(out, 1);
    writeMinimalSector(out, "S1");
    return out.toByteArray();
  }

  private static void writeMinimalSector(ByteArrayOutputStream out, String sectorId) {
    writeUtf16(out, sectorId);
    writeUtf16(out, "");
    writeUtf16(out, "");
    out.writeBytes(new byte[4]);
    writeUtf16(out, "");
    writeUtf16(out, "Map1.map");
    out.writeBytes(new byte[12 + 1 + 24 + 12 + 12 + 12 + 4 + 21 + 4]);
    writeUtf16(out, "");
    writeUtf16(out, "");
    out.writeBytes(new byte[4]);
    writeUtf16(out, "");
    out.writeBytes(new byte[4]);
    writeUtf16(out, "");
    out.writeBytes(new byte[48]);
    writeUtf16(out, "");
    writeUtf16(out, "");
    out.writeBytes(new byte[4 + 4 + 20 + 4]);
    writeUtf16(out, "");
    out.writeBytes(new byte[4 + 16 + 4 + 4 + 26]);
    writeUtf16(out, "NORMAL");
  }

  private static void writeEndpoint(ByteArrayOutputStream out, Endpoint endpoint) {
    writeUtf16(out, endpoint.stage());
    writeUtf16(out, endpoint.sector());
    writeUtf16(out, endpoint.gate());
    out.writeBytes(new byte[2 * Integer.BYTES]);
  }

  private static void writeUtf16(ByteArrayOutputStream out, String value) {
    writeInt(out, value.length() + 1);
    out.writeBytes(value.getBytes(StandardCharsets.UTF_16LE));
    out.write(0);
    out.write(0);
  }

  private static void writeInt(ByteArrayOutputStream out, int value) {
    out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
  }

  private static StageGraph stageWith(
      String id, String start, int timeAttackSeconds, int fatalDeaths, Map<String, Sector> sectors) {
    return new StageGraph("fixture", id, "STAGE", "", 1, start, 0, -1, timeAttackSeconds, 0.0,
        fatalDeaths, Set.of(), Map.of(), Map.of(), Set.of("normal"), sectors, List.of());
  }

  private static Sector sector(String id, Map<String, Gate> gates) {
    return new Sector(id, "Map_" + id, false, 0.0, null, gates, List.of(), Map.of(),
        new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of()));
  }

  private static String stageXml(String linkItems) {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Stage><item type="Apple::Sdb::StageInfo">
          <Id value="LinkStage"/>
          <StageType value="STAGE"/>
          <StartingSectorId value="S1"/>
          <Sectors>
            <item type="Apple::Sdb::Sector">
              <Id value="S1"/><SectorPath value="Map1"/><SectorCenterPosition value="(0,0,0)"/>
              <WarpGates><item><Id value="G1"/><Position value="(0,0)"/><Direction value="(0,0,1)"/></item></WarpGates>
            </item>
            <item type="Apple::Sdb::Sector">
              <Id value="S2"/><SectorPath value="Map2"/><SectorCenterPosition value="(0,0,0)"/>
              <WarpGates><item><Id value="G2"/><Position value="(5,0)"/><Direction value="(0,0,1)"/></item></WarpGates>
            </item>
          </Sectors>
          <WarpGateLinkInfos><item><Warpgates>
        """ + linkItems + """
          </Warpgates></item></WarpGateLinkInfos>
        </item></Stage></allm>
        """;
  }

  private static String consumeXml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><Consume><item>
          <Id value="PointItem10"/>
          <AutoPickUp value="true"/>
          <AutoUseWhenPickUp value="true"/>
          <UsableInfo>
            <UseEffect value="PARALLEL_MAZE_POINT"/>
            <Params><item><key value="Value"/><value value="10"/></item></Params>
          </UsableInfo>
        </item></Consume></allm>
        """;
  }

  private static String bundleDropXml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><ItemBundleDropInfo><item>
          <Id value="BundlePoint10"/>
          <ItemDrop>
            <DropCount value="1"/>
            <DropNothingProbability value="0"/>
            <SurelyDropItems><item><ItemId value="PointItem10"/></item></SurelyDropItems>
          </ItemDrop>
        </item></ItemBundleDropInfo></allm>
        """;
  }

  private static String specialTimeAttackXml() {
    return """
        <?xml version="1.0" encoding="utf-8"?>
        <allm><SpecialTimeAttackInfo><item>
          <Id value="STA_01"/>
          <Name value="TestMission"/>
          <Desc value="TestDesc"/>
          <TimeAttackGroup value="GroupA"/>
          <Condition>
            <MissionType value="CLEAR_STAGE"/>
            <LevelRange value="(1,70)"/>
            <SpentFatigue value="0"/>
            <LimitHour value="2"/>
            <TimeAttackLevel value="1"/>
          </Condition>
          <Reward/>
        </item></SpecialTimeAttackInfo></allm>
        """;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    checks++;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T extends Throwable> T expectThrows(
      Class<T> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        checks++;
        return expected.cast(thrown);
      }
      throw new AssertionError(
          message + " (expected " + expected.getSimpleName() + ", got " + thrown + ")", thrown);
    }
    throw new AssertionError(message + " (expected " + expected.getSimpleName() + ", got none)");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
