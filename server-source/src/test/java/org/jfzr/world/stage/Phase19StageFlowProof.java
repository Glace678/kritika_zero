// 【职责】用自建关卡证明重名注册、落点浮点容差与缺半径门的回归。
// 【入口】以临时空目录为参数；执行生产目录和 WarpGateTable 入口，不启动游戏。
// 【不变量】分支重复取原登记顺序，反序、未知坐标和过大距离均独立检查。
// 【复核】与生产编译结果及 Netty 房间回归同跑；不能替代 Win11 副本操作。
package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.protocol.WarpGateTable;

public final class Phase19StageFlowProof {
  private static void check(boolean pass, String message) {
    if (!pass) {
      throw new AssertionError(message);
    }
  }

  private static String stage(int level) {
    return """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="Fixture"/><StageType value="Normal"/><StartingSectorId value="A"/>
        <Level value="%d"/><Sectors><item type="Apple::Sdb::Sector"><Id value="A"/>
        <SectorPath value="/Test"/><SectorCenterPosition value="(0,5,0)"/>
        <WarpGates><item><Id value="G"/><Position value="(10,20)"/><Direction value="(1,0,0)"/>
        </item></WarpGates></item></Sectors></item></Stage></allm>
        """.formatted(level);
  }

  private static void registry(Path db, String... files) throws Exception {
    var body = new StringBuilder("<allm><StageList>");
    for (String name : files) {
      body.append("<item type=\"resource\" value=\"/Database/Stage/").append(name).append("\"/>");
    }
    Files.writeString(db.resolve("StageList.xml"), body + "</StageList></allm>");
  }

  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[0]);
    Path db = root.resolve("Common/Database");
    Files.createDirectories(db.resolve("Stage"));
    Files.writeString(db.resolve("Stage/a.xml"), stage(1));
    Files.writeString(db.resolve("Stage/b.xml"), stage(2));
    registry(db, "b.xml", "a.xml");
    var catalog = UniversalStageCatalog.load(root);
    check(catalog.stage("Fixture").level() == 1 && catalog.activeStages().size() == 1, "registry order");
    check(catalog.records().size() == 2, "unregistered definitions discarded");
    registry(db, "a.xml", "b.xml");
    check(UniversalStageCatalog.load(root).stage("Fixture").level() == 2, "reverse registry order");
    WarpGateTable.bindResourceRoot(root.toString());
    var spawn = WarpGateTable.spawn("Fixture", "A", "G");
    check(spawn[0] == 14 && spawn[1] == 5 && spawn[2] == 20, "radius absent; retain fixed margin");
    float[] origin = {12.5f, -30, 1};
    check(StageWaveRuntime.sameLanding(new float[]{Math.nextUp(12.5f), -30, 1}, origin), "round trip");
    check(!StageWaveRuntime.sameLanding(new float[]{12.6f, -30, 1}, origin), "too far");
    check(!StageWaveRuntime.sameLanding(new float[]{Float.NaN, -30, 1}, origin), "non-finite");
    System.out.println("PASS registry order both directions, graph count, portal, landing round-trip/distance/NaN");
  }
}
