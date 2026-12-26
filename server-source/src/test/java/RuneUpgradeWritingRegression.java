// 【模块职责】在新 SQLite 角色上验证钱包、装备及祝福落盘任一失败都不能被确认。
// 【上游入口与下游输出】PhaseD 原生套件使用相同服务与库存样本，继续运行正常强化、保护与重试。
// 【线程模型与不变量】触发器只属于本次测试库，失败不能留下金币、石头、符文或等级变化。
// 【修改指南】覆盖三个不同落盘位置，不改游戏概率，不读取任何真实玩家行。
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.game.EnhanceSync;

final class RuneUpgradeWritingRegression {
  private RuneUpgradeWritingRegression() {}

  static void check(Database db) throws Exception {
    confirmRollback(db, "UPDATE OF gold ON game_character");
    confirmRollback(db, "UPDATE OF enhance_level ON character_inventory");
    confirmRollback(db, "INSERT ON solo_enhance_blessing");
  }

  private record State(long gold, long level, long stones, long runes, long blessings) {}

  private static State snapshot(Database db) throws Exception {
    return new State(
        value(db, "SELECT gold FROM game_character WHERE id=1"),
        value(db, "SELECT enhance_level FROM character_inventory WHERE id=10"),
        value(db, "SELECT stack_count FROM character_inventory WHERE id=14"),
        value(db, "SELECT stack_count FROM character_inventory WHERE id=15"),
        value(db, "SELECT COUNT(*) FROM solo_enhance_blessing WHERE instance_id=10"));
  }

  private static long value(Database db, String statement) throws Exception {
    return PhaseDProgressionRegression.queryLong(db, statement);
  }

  private static void confirmRollback(Database db, String write) throws Exception {
    var before = snapshot(db);
    PhaseDProgressionRegression.exec(db, "CREATE TRIGGER pause_rune_write BEFORE " + write
        + " BEGIN SELECT RAISE(IGNORE); END");
    try {
      EnhanceSync.applyWithRunes(db, 1, 0, 0, 4, "Event_Bind_EnhanceStone",
          Map.of(5, 1), false, new Random(401), List.of());
      throw new AssertionError("Rune upgrade acknowledged a missing write: " + write
          + "; before=" + before + "; after=" + snapshot(db));
    } catch (SQLException failure) {
      PhaseDProgressionRegression.check(
          failure.getMessage().contains("exactly one row"), "report the original rune write");
    } finally {
      PhaseDProgressionRegression.exec(db, "DROP TRIGGER pause_rune_write");
    }
    PhaseDProgressionRegression.check(snapshot(db).equals(before), "rollback every rune value: " + write);
  }
}
