/* 【模块职责】仅向新建测试库内存表投影关卡注册索引；不把共享静态种子交给会写日志的服务数据库类。
 * 【上游入口与下游输出】UniversalStageRegression 传入静态白名单种子；测试使用独立临时目录与只读附加连接。
 * 【线程模型与不变量】单连接、不可变只读附加、摘除后才开始测试；只读关卡相关列，不访问玩家资料。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不可把传入路径改为生产库；脚本要求文件名为 static-only.db。
 */

package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import org.jfzr.data.Database;

final class StageTestDatabase implements AutoCloseable {
  final Database database;
  final Connection connection;

  StageTestDatabase(Path seed, Path output) throws Exception {
    if (!Files.isRegularFile(seed) || Files.isSymbolicLink(seed)
        || !seed.getFileName().toString().equals("static-only.db")) {
      throw new IllegalArgumentException("Expected the isolated static-only test seed");
    }
    String uri = seed.toRealPath().toUri().toASCIIString() + "?mode=ro&immutable=1";
    Path empty = Files.createTempDirectory(output, "stage-regression-").resolve("projection.sqlite");
    database = new Database(empty.toString());
    connection = database.open();
    try (var attach = connection.prepareStatement("ATTACH DATABASE ? AS reference")) {
      attach.setString(1, uri);
      attach.execute();
    }
    try (var sql = connection.createStatement()) {
      sql.execute("PRAGMA temp_store=MEMORY");
      sql.execute("CREATE TEMP TABLE StageInfo AS SELECT row_id, Id FROM reference.StageInfo");
      sql.execute("CREATE TEMP TABLE Sector AS SELECT row_id, _parent_table, _parent_row_id, Id, "
          + "SectorPath FROM reference.Sector");
      sql.execute("CREATE TEMP TABLE PopInfo AS SELECT _parent_table, _parent_type, _parent_row_id, "
          + "_ordinal, NpcId, Position, Direction, LocationId, TeamId, DefaultActionId FROM reference.PopInfo");
      sql.execute("CREATE TEMP TABLE AdditionalNpcPopInfosType AS SELECT row_id, _ordinal, _parent_table, "
          + "_parent_row_id, _parent_type FROM reference.AdditionalNpcPopInfosType");
      sql.execute("CREATE TEMP TABLE AdditionalNpcPopInfo AS SELECT row_id, _ordinal, _parent_table, "
          + "_parent_row_id, _parent_type, Repeat_Count, Repeat_Interval, Condition_DestroyedNpcId "
          + "FROM reference.AdditionalNpcPopInfo");
      sql.execute("CREATE TEMP TABLE PopGroupInfo AS SELECT row_id, _ordinal, _parent_table, "
          + "_parent_row_id, _parent_type, RateValue FROM reference.PopGroupInfo");
      sql.execute("CREATE INDEX temp.wave_group_parent ON AdditionalNpcPopInfosType(_parent_row_id)");
      sql.execute("CREATE INDEX temp.wave_info_parent ON AdditionalNpcPopInfo(_parent_table,_parent_row_id)");
      sql.execute("CREATE INDEX temp.wave_pool_parent ON PopGroupInfo(_parent_row_id)");
      sql.execute("CREATE TABLE gameplay_setting AS SELECT key,value FROM reference.gameplay_setting "
          + "WHERE key='warp_spawn_margin'");
      sql.execute("CREATE TEMP TABLE LocationConditionInfo AS SELECT * FROM reference.LocationConditionInfo");
      sql.execute("CREATE TEMP TABLE SectorSpecificEventInfo AS SELECT * FROM reference.SectorSpecificEventInfo");
      sql.execute("CREATE TEMP TABLE CreateMonsterInfo AS SELECT * FROM reference.CreateMonsterInfo");
      sql.execute("CREATE TEMP TABLE Npc AS SELECT Id,ActionListId,RaceId,Ignorable,AiScript "
          + "FROM reference.Npc");
      sql.execute("CREATE TEMP TABLE ActionInfo AS SELECT row_id,src_file,Id,ActionType,SpeedDependency,"
          + "PlayTime,NextActionId FROM reference.ActionInfo WHERE src_file IN "
          + "(SELECT src_file FROM reference.ActionInfo WHERE Id='SelfDestroy')");
      sql.execute("CREATE INDEX temp.action_script ON ActionInfo(Id,src_file)");
      sql.execute("CREATE INDEX temp.action_row ON ActionInfo(row_id)");
      sql.execute("DETACH DATABASE reference");
      sql.execute("CREATE INDEX temp.stage_identity ON StageInfo(Id)");
      sql.execute("CREATE INDEX temp.sector_parent ON Sector(_parent_row_id, Id)");
      sql.execute("CREATE INDEX temp.sector_row ON Sector(row_id)");
      sql.execute("CREATE INDEX temp.population_parent ON PopInfo(_parent_row_id)");
    }
  }

  @Override
  public void close() throws java.sql.SQLException {
    try {
      connection.close();
    } finally {
      database.close();
    }
  }
}
