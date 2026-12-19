/*
 * 【模块职责】对照原 SQL 校验启动出生坐标快照、失败边界与结果独立性。
 * 【上游入口与下游输出】用隔离夹具调用服务端 StageInfoDao；不启动网络或载入玩家资料。
 * 【线程模型与不变量】仅连接来回前后语义等价；每次调用必须返回独立的快照数组。
 * 【安全修改指南】不能以默认零坐标替代缺数据，保留多个父行与矩形回退对照。
 */
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.Database;

public final class StageStartingPositionsRegression {
  private static final List<String> STAGES = List.of("point", "rectangle", "invalid", "absent", "Point");

  private StageStartingPositionsRegression() {}

  public static void main(String[] args) throws Exception {
    Path fixture = Path.of(args[0]).toRealPath().resolve("starting-positions.fixture.db");
    if (Files.exists(fixture)) {
      throw new IllegalArgumentException("Expected a fresh test database");
    }
    StageInfoDao dao;
    List<String> reference;
    try (var db = new Database(fixture.toString())) {
      dao = new StageInfoDao(db);
      try (var connection = db.open(); var sql = connection.createStatement()) {
        populate(sql);
        reference = observe(dao);
        require(reference.get(0).equals("[1.0, 17.0, -2.0]"), "first registered stage and sector");
        require(reference.get(1).equals("[3.0, 7.0, 4.0]"), "rectangle midpoint");
        require(reference.get(2).startsWith("Invalid configured stage spawn:"), "bad tuple rejected");
        require(reference.get(3).startsWith("Unknown stage spawn:"), "missing stage rejected");
        dao.preloadStartingPositions(connection);
      }
    }
    require(reference.equals(observe(dao)), "read-through reached the closed database");
    float[] returned = dao.startingPosition("point");
    returned[0] = -99;
    require(dao.startingPosition("point")[0] == 1f, "mutable result escaped the snapshot");
  }

  private static void populate(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StartingSectorId TEXT,"
        + " StartingPosition TEXT, StartingRectangle TEXT)");
    sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT,"
        + " _parent_row_id TEXT, SectorCenterPosition TEXT)");
    sql.execute("INSERT INTO StageInfo VALUES (1,'point','A','(1,-2)',null),"
        + "(2,'point','B','(-3,4)',null),(3,'rectangle','C',null,'(1,2,5,6)'),"
        + "(4,'invalid','D','(1,2,3)',null)");
    sql.execute("INSERT INTO Sector VALUES(1,'A','StageInfo','1','(0,17,0)'),"
        + "(2,'A','StageInfo','1','(0,90,0)'),(3,'B','StageInfo','2','(0,44,0)'),"
        + "(4,'C','StageInfo','3','(0,7,0)'),(5,'D','StageInfo','4','(0,8,0)')");
  }

  private static List<String> observe(StageInfoDao dao) {
    return STAGES.stream().map(stage -> outcome(dao, stage)).toList();
  }

  private static String outcome(StageInfoDao dao, String stage) {
    try {
      return Arrays.toString(dao.startingPosition(stage));
    } catch (IllegalArgumentException | IllegalStateException refused) {
      return refused.getMessage();
    }
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
