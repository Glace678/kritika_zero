/* 【模块职责】验证 StageInfoDao.verifiedLocation 使用 _parent_row_id=CAST(... AS TEXT) 命中双列复合索引并保持返回行为一致。
 * 【上游入口与下游输出】在隔离临时 SQLite 库与最小关卡 XML 夹具上调用 StageInfoDao.verifiedLocation，核对 EXPLAIN QUERY PLAN 与刷怪顺序。
 * 【线程模型与不变量】单线程隔离测试，不访问真实运行库；结束后清理临时目录与数据库连接。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 StageInfoDao.verifiedLocation 查询或复合索引定义后直接运行 main 入口验证。
 */

package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class L132StageInfoVerifiedLocationIndexTest {
  private static final String STAGE_ID = "L132LocIdxStage";
  private static final String SECTOR_ID = "Sector01";
  private static final String EVENT_ID = "LocEvtIdx01";
  private static final int ACTOR_COUNT = 11;
  private static final long TARGET_SECTOR_ROW_ID = 42L;
  private static final long TARGET_EVENT_ROW_ID = 1001L;

  private L132StageInfoVerifiedLocationIndexTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-verified-location-idx-");
    try {
      Path resources = tempDir.resolve("res");
      Path dbPath = tempDir.resolve("stage.sqlite");
      writeStageFixture(resources);

      UniversalStageCatalog catalog = UniversalStageCatalog.load(resources);
      StageGraph.Sector area = catalog.sector(STAGE_ID, SECTOR_ID);
      require(area != null && area.locations().size() == 1, "夹具关卡扇区或位置事件加载失败");
      StageGraph.LocationEffect event = area.locations().get(0);

      try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
        createIndexedSchemaAndSeed(db);
        StageInfoDao dao = new StageInfoDao(db, new WaveSpawner.View(catalog));
        verifyQueryPlanAndActorOrder(db, dao, event);
        verifyOutOfRangeAndMismatchGuards(db, dao, event);
      }
      System.out.println("PASS L132StageInfoVerifiedLocationIndexTest: all checks passed");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyQueryPlanAndActorOrder(
      Database db, StageInfoDao dao, StageGraph.LocationEffect event) throws Exception {
    List<String> capturedSql = new ArrayList<>();
    try (Connection raw = db.open()) {
      Connection spy = spyPrepareStatement(raw, capturedSql);
      List<WaveSpawner.WaveNpc> actors =
          dao.verifiedLocation(spy, STAGE_ID, SECTOR_ID, event, 10.0, 10.0);

      require(
          actors.size() == ACTOR_COUNT,
          "verifiedLocation 应返回 " + ACTOR_COUNT + " 只怪物，实际: " + actors.size());
      for (int i = 0; i < ACTOR_COUNT; i++) {
        WaveSpawner.WaveNpc actor = actors.get(i);
        String expectedNpc = "LocMob_" + i;
        require(
            expectedNpc.equals(actor.npcId),
            "第 " + i + " 只怪物顺序不匹配，期望 " + expectedNpc + "，实际 " + actor.npcId);
        require(
            actor.x == (float) (10 + i) && actor.z == 10.0f,
            "第 " + i + " 只怪物坐标不匹配，实际 (" + actor.x + "," + actor.z + ")");
      }

      String monsterSql = findCreateMonsterSql(capturedSql);
      require(
          !monsterSql.contains("CAST(m._parent_row_id AS INTEGER)")
              && !monsterSql.contains("CAST(e._parent_row_id AS INTEGER)"),
          "verifiedLocation SQL 不得对 _parent_row_id 使用 CAST AS INTEGER: " + monsterSql);

      String plan = explainQueryPlan(raw, monsterSql, TARGET_SECTOR_ROW_ID, EVENT_ID);
      require(
          plan.contains("idx_ssei_parent (_parent_table=? AND _parent_row_id=?)"),
          "期望命中 idx_ssei_parent 双列复合索引，实际计划: " + plan);
      require(
          plan.contains("idx_cmi_parent (_parent_table=? AND _parent_row_id=?)"),
          "期望命中 idx_cmi_parent 双列复合索引，实际计划: " + plan);
    }
  }

  private static void verifyOutOfRangeAndMismatchGuards(
      Database db, StageInfoDao dao, StageGraph.LocationEffect event) throws Exception {
    try (Connection conn = db.open()) {
      List<WaveSpawner.WaveNpc> outside =
          dao.verifiedLocation(conn, STAGE_ID, SECTOR_ID, event, 50.0, 50.0);
      require(outside.isEmpty(), "越界坐标必须返回空列表");

      try (Statement stmt = conn.createStatement()) {
        stmt.execute("DELETE FROM CreateMonsterInfo WHERE row_id = 5000");
      }
      boolean missingActorFailed = false;
      try {
        dao.verifiedLocation(conn, STAGE_ID, SECTOR_ID, event, 10.0, 10.0);
      } catch (IllegalStateException expected) {
        missingActorFailed = true;
      }
      require(missingActorFailed, "缺失 CreateMonsterInfo 行时必须抛出校验异常");

      try (Statement stmt = conn.createStatement()) {
        stmt.execute("DELETE FROM Sector WHERE row_id = " + TARGET_SECTOR_ROW_ID);
      }
      boolean missingSectorFailed = false;
      try {
        dao.verifiedLocation(conn, STAGE_ID, SECTOR_ID, event, 10.0, 10.0);
      } catch (IllegalStateException expected) {
        missingSectorFailed = true;
      }
      require(missingSectorFailed, "缺失 Sector 行时必须抛出校验异常");
    }
  }

  private static String findCreateMonsterSql(List<String> capturedSql) {
    for (String sql : capturedSql) {
      if (sql != null && sql.contains("CreateMonsterInfo") && sql.contains("SectorSpecificEventInfo")) {
        return sql;
      }
    }
    throw new AssertionError("未捕获到 verifiedLocation 的 CreateMonsterInfo 查询 SQL");
  }

  private static Connection spyPrepareStatement(Connection delegate, List<String> capturedSql) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("prepareStatement".equals(method.getName())
                  && args != null
                  && args.length > 0
                  && args[0] instanceof String sql) {
                capturedSql.add(sql);
              }
              try {
                return method.invoke(delegate, args);
              } catch (InvocationTargetException e) {
                throw e.getTargetException();
              }
            });
  }

  private static String explainQueryPlan(
      Connection conn, String sql, long sectorRowId, String eventId) throws Exception {
    List<String> lines = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setLong(1, sectorRowId);
      ps.setString(2, eventId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          lines.add(rs.getString("detail"));
        }
      }
    }
    return String.join(" | ", lines);
  }

  private static void writeStageFixture(Path resources) throws Exception {
    Path dbDir = resources.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    StringBuilder items = new StringBuilder();
    for (int i = 0; i < ACTOR_COUNT; i++) {
      items.append("          <item><NpcId value=\"LocMob_").append(i)
          .append("\"/><Position value=\"(").append(10 + i)
          .append(",10)\"/><Direction value=\"(0,0,1)\"/></item>\n");
    }
    Files.writeString(
        dbDir.resolve("Stage/" + STAGE_ID + ".xml"),
        "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">\n"
            + "<Id value=\"" + STAGE_ID + "\"/><StageType value=\"Normal\"/>"
            + "<StartingSectorId value=\"" + SECTOR_ID + "\"/>\n"
            + "<StartingPosition value=\"(0,0)\"/><Level value=\"1\"/>\n"
            + "<Sectors><item type=\"Apple::Sdb::Sector\">\n"
            + "  <Id value=\"" + SECTOR_ID + "\"/><SectorPath value=\"/Test/L132LocIdx\"/>"
            + "<SectorCenterPosition value=\"(0,0,0)\"/>\n"
            + "  <SectorSpecificEvents>\n"
            + "    <item type=\"Apple::Sdb::SectorInfo::SectorSpecificEventInfo\">\n"
            + "      <Id value=\"" + EVENT_ID + "\"/>\n"
            + "      <Condition>\n"
            + "        <SpecificConditionType value=\"ENTER_LOCATION\"/>\n"
            + "        <MonsterCount value=\"0\"/>\n"
            + "        <LocationConditions>\n"
            + "          <item><Position value=\"(10,10)\"/><Range value=\"(4,4)\"/><UserCount value=\"1\"/></item>\n"
            + "        </LocationConditions>\n"
            + "      </Condition>\n"
            + "      <Achieve><CreateMonsterInfos>\n"
            + items
            + "      </CreateMonsterInfos></Achieve>\n"
            + "    </item>\n"
            + "  </SectorSpecificEvents>\n"
            + "</item></Sectors></item></Stage></allm>\n");
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
            + STAGE_ID
            + ".xml\"/></StageList></allm>\n");
  }

  private static void createIndexedSchemaAndSeed(Database db) throws Exception {
    try (Connection conn = db.open(); Statement s = conn.createStatement()) {
      s.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      s.execute(
          "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT)");
      s.execute(
          "CREATE TABLE SectorSpecificEventInfo("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, "
              + "Id TEXT, Condition_SpecificConditionType TEXT, Condition_MonsterCount TEXT)");
      s.execute(
          "CREATE TABLE LocationConditionInfo("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, "
              + "Position TEXT, Range TEXT, UserCount TEXT)");
      s.execute(
          "CREATE TABLE CreateMonsterInfo("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, "
              + "NpcId TEXT, Position TEXT, Direction TEXT, DefaultActionId TEXT)");
      s.execute(
          "CREATE INDEX idx_ssei_parent ON SectorSpecificEventInfo(_parent_table, _parent_row_id)");
      s.execute(
          "CREATE INDEX idx_cmi_parent ON CreateMonsterInfo(_parent_table, _parent_row_id)");

      s.execute("INSERT INTO StageInfo VALUES(1, '" + STAGE_ID + "')");
      s.execute("INSERT INTO Sector VALUES(" + TARGET_SECTOR_ROW_ID + ", 'StageInfo', '1', '0', '" + SECTOR_ID + "')");
      s.execute(
          "INSERT INTO SectorSpecificEventInfo VALUES("
              + TARGET_EVENT_ROW_ID + ", 'Sector', '" + TARGET_SECTOR_ROW_ID + "', '0', '"
              + EVENT_ID + "', 'ENTER_LOCATION', '0')");
      s.execute(
          "INSERT INTO LocationConditionInfo VALUES(1, 'SectorSpecificEventInfo', '"
              + TARGET_EVENT_ROW_ID + "', '0', '(10,10)', '(4,4)', '1')");

      seedTargetAndNoiseRows(conn);
      s.execute("ANALYZE");
    }
  }

  private static void seedTargetAndNoiseRows(Connection conn) throws Exception {
    String insertEvent =
        "INSERT INTO SectorSpecificEventInfo VALUES(?, 'Sector', ?, '0', ?, 'ENTER_LOCATION', '0')";
    String insertMonster =
        "INSERT INTO CreateMonsterInfo VALUES(?, 'SectorSpecificEventInfo', ?, ?, ?, ?, '(0,0,1)', '')";
    try (PreparedStatement psEvent = conn.prepareStatement(insertEvent);
        PreparedStatement psMonster = conn.prepareStatement(insertMonster)) {
      // 倒序写入目标事件怪物，验证 CAST(m._ordinal AS INTEGER) 数值排序（如 2 在 10 之前）。
      for (int i = ACTOR_COUNT - 1; i >= 0; i--) {
        psMonster.setLong(1, 5000L + i);
        psMonster.setString(2, Long.toString(TARGET_EVENT_ROW_ID));
        psMonster.setString(3, Integer.toString(i));
        psMonster.setString(4, "LocMob_" + i);
        psMonster.setString(5, "(" + (10 + i) + ",10)");
        psMonster.executeUpdate();
      }
      // 写入其他扇区与事件的噪声数据，确保查询计划依赖双列复合索引而非全表扫描。
      for (int sec = 100; sec < 160; sec++) {
        long eventRow = 2000L + sec;
        psEvent.setLong(1, eventRow);
        psEvent.setString(2, Integer.toString(sec));
        psEvent.setString(3, "NoiseEvt_" + sec);
        psEvent.executeUpdate();
        for (int m = 0; m < 4; m++) {
          psMonster.setLong(1, 10000L + sec * 10L + m);
          psMonster.setString(2, Long.toString(eventRow));
          psMonster.setString(3, Integer.toString(m));
          psMonster.setString(4, "NoiseMob_" + m);
          psMonster.setString(5, "(0,0)");
          psMonster.executeUpdate();
        }
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
