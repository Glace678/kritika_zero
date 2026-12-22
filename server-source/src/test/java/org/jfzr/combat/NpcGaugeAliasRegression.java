// 【模块职责】验证韧性从普通原表、具名覆盖和缺别名表三种布局中读取同一份房间数据。
// 【上游入口与下游输出】实际调用 ToughnessEngine 注册和快照，另核对缓存的原表字段。
// 【线程模型与不变量】每次新建独立库与虚构 XML，无玩家记录；同名基础怪优先于别名。
// 【安全修改指南】只改测试临时文件。覆盖不可抹掉基础字段，未知怪不能凭空新增定义。
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class NpcGaugeAliasRegression {
  private static final SoloBalance SOLO = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
  private static final NpcCombatStatsResolver.Stats STATS = new NpcCombatStatsResolver.Stats(
      3000, new DamageFormulaEngine.Actor(1, false, "NORMAL", Map.of()));

  public static void main(String[] args) throws Exception {
    String mode = args[0];
    Path root = Files.createDirectory(Path.of(args[1]));
    resources(root);
    try (var db = new Database(root.resolve("fixture.sqlite").toString(), SOLO)) {
      schema(db, mode);
      var catalog = new ToughnessCatalog(db, root);
      require(catalog.npc(db, "Unknown").isEmpty(), "unknown alias gained a definition");
      var fixture = catalog.npc(db, "Regular");
      require(fixture.equals(Map.of("UseThoughnessGauge", "true", "MaxToughnessGauge", "500")),
          "ordinary identity priority or status lost");
      var engine = new ToughnessEngine();
      engine.configure(db, root, "NORMAL");
      gauge(engine, 1, "Regular", 500);
      if (mode.equals("absent")) {
        require(catalog.npc(db, "Variant").isEmpty(), "absent alias formed a new NPC");
      } else {
        require(catalog.npc(db, "Variant").equals(Map.of("UseThoughnessGauge", "true",
            "MaxToughnessGauge", "705")), "alias did not inherit+overlay");
        gauge(engine, 2, "Variant", 705);
      }
      require(db.openLeaseCounts()[0] == 0, "leaked a SQLite read");
      System.out.println("NPC_GAUGE_ALIAS mode=" + mode + " ordinary=500 alias="
          + (mode.equals("absent") ? "unresolved" : "705") + " leases=0");
    }
  }

  private static void resources(Path root) throws Exception {
    var folder = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(folder.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<rows><item><key value='1'/><value value='100'/></item></rows>");
    Files.writeString(folder.resolve("ArmorGaugeInfo.xml"), "<rows><Id value='A'/></rows>");
    Files.writeString(folder.resolve("ToughnessGaugeInfo.xml"), "<rows><ToughnessGaugeInfo/></rows>");
    Files.writeString(folder.resolve("base.xml"), """
        <rows><item type="Fixture::Npc"><Id value="Regular"/><DefaultStatus>
        <item><key value="UseThoughnessGauge"/><value value="true"/></item>
        <item><key value="MaxToughnessGauge"/><value value="500"/></item>
        </DefaultStatus></item></rows>
        """);
    Files.writeString(folder.resolve("overlay.xml"), """
        <rows><item type="Fixture::NamedNpc"><Id value="Variant"/><DefaultStatus>
        <item><key value="MaxToughnessGauge"/><value value="705"/></item>
        </DefaultStatus></item></rows>
        """);
  }

  private static void schema(Database db, String mode) throws Exception {
    try (var con = db.open(); var st = con.createStatement()) {
      st.execute("CREATE TABLE Npc(Id TEXT,src_file TEXT,_parent_type TEXT)");
      st.execute("INSERT INTO Npc VALUES ('Regular','base.xml','')");
      switch (mode) {
        case "absent" -> { return; }
        case "table", "view" -> {
          st.execute("CREATE TABLE variants(Id TEXT,src_file TEXT,BaseNpcId TEXT)");
          st.execute("INSERT INTO variants VALUES('Variant','overlay.xml','Regular'),"
              + "('Regular','overlay.xml','Regular')");
          st.execute(mode.equals("table") ? "ALTER TABLE variants RENAME TO NamedNpc"
              : "CREATE VIEW NamedNpc AS SELECT * FROM variants");
        }
        default -> throw new IllegalArgumentException(mode);
      }
    }
  }

  private static void gauge(ToughnessEngine e, int serial, String name, int maximum) {
    e.register(serial, name, STATS);
    var v = e.snapshot(serial, System.nanoTime());
    require(v != null && v.nativeGauge() && v.current() == maximum && v.maximum() == maximum, name);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
