// 【模块职责】验证扇区动作目录不让普通对象误触发自动销毁。
// 【上游入口与下游输出】使用自制扇区和 SQLite 内存表，检查真实目录加载路径。
// 【线程模型与不变量】一个进程执有合成表；原文件、协议和正常玩家库都不参与。
// 【安全修改指南】显式保留真实 SQL 缺列失败，任何缺证定时均不可注册。
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.jfzr.world.stage.StageActionCatalog;
import org.jfzr.world.stage.UniversalStageCatalog;

public class SectorActionScopeSmoke {
  private static final String STAGE = "AuthoredRoomRetirement";
  private static final String SECTOR = "Sector01";

  private static void require(boolean condition) {
    if (!condition) {
      throw new AssertionError("Unexpected scripted timer behavior");
    }
  }

  public static void main(String[] args) throws Exception {
    var stages = UniversalStageCatalog.load(Path.of(args[0]), null);
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE Npc(Id,ActionListId,RaceId,Ignorable,AiScript)");
      sql.execute("INSERT INTO Npc VALUES ('AuthoredTimerGuide','AuthoredTimerGuide',"
          + "'Destructibleobject','true','AI_Object')");
      sql.execute("CREATE TABLE ActionInfo(row_id)");
      try {
        StageActionCatalog.compileSector(db, stages, STAGE, SECTOR);
        throw new AssertionError("Actual mismatched SQL schema did not fail");
      } catch (SQLException expected) {
        require(expected.getMessage().contains("ActionType"));
      }
      sql.execute("DROP TABLE ActionInfo");
      sql.execute("CREATE TABLE ActionInfo(row_id, src_file, Id, ActionType, SpeedDependency, PlayTime, NextActionId)");
      sql.execute("INSERT INTO ActionInfo VALUES (1,'Action/AuthoredTimerGuide.xml',"
          + "'BeginGuide','ALL','NONE','15','RemainInteractive')");
      var harmlessObject = StageActionCatalog.compileSector(db, stages, STAGE, SECTOR);
      require(harmlessObject.size() == 0);
      sql.execute("UPDATE ActionInfo SET NextActionId='SelfDestroy'");
      sql.execute("INSERT INTO ActionInfo VALUES (2,'Action/AuthoredTimerGuide.xml',"
          + "'SelfDestroy','PASSIVE','NONE','15','')");
      require(StageActionCatalog.compile(db, stages).size() == 1);
      require(StageActionCatalog.compileSector(db, stages, STAGE, SECTOR).size() == 0);
      System.out.println("scoped terminal mismatch not promoted; original SQL error preserved; "
          + "unwitnessed timer never registered");
    }
  }
}
