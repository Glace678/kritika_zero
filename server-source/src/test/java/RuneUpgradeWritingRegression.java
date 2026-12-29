// 【模块职责】在新 SQLite 角色上验证钱包、装备、祝福与双录账本落盘任一失败都不能被确认。
// 【上游入口与下游输出】PhaseD 原生套件使用相同服务与库存样本，继续运行正常强化、保护与重试。
// 【线程模型与不变量】触发器只属于本次测试库，失败不能留下金币、石头、符文、保底或账本变化。
// 【修改指南】覆盖钱包、装备、旧祝福表及统一账本落盘位置，不改游戏概率，不读取任何真实玩家行。
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.EnhanceService;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.game.EnhanceSync;

final class RuneUpgradeWritingRegression {
  private RuneUpgradeWritingRegression() {}

  static void check(Database db) throws Exception {
    confirmRollback(db, "UPDATE OF gold ON game_character", "RAISE(IGNORE)", "exactly one row");
    confirmRollback(db, "UPDATE OF enhance_level ON character_inventory", "RAISE(IGNORE)", "exactly one row");
    confirmRollback(db, "INSERT ON solo_enhance_blessing", "RAISE(IGNORE)", "exactly one row");
  }

  static void checkLedgerRollback(Database db) throws Exception {
    confirmRollback(db, "INSERT ON economy_enhance_pity", "RAISE(IGNORE)", "Enhancement progress write failed");
    confirmRollback(db, "INSERT ON economy_double_entry_journal",
        "RAISE(ABORT,'block rune journal')", "block rune journal");
  }

  static void checkNormalBlessingRollback(Database db, EnhanceService service, String triggerEvent)
      throws Exception {
    var before = snapshot(db);
    long blessingMissesBefore = queryOrZero(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10");
    long pityMissesBefore = tableCount(db, "economy_enhance_pity") == 0L
        ? 0L
        : queryOrZero(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=10");
    PhaseDProgressionRegression.exec(db, "CREATE TRIGGER pause_normal_blessing BEFORE " + triggerEvent
        + " BEGIN SELECT RAISE(IGNORE); END");
    try {
      service.apply(1, 0, 0, 4, EnhanceService.MATERIAL);
      throw new AssertionError("Normal enhance acknowledged a missing blessing write: " + triggerEvent
          + "; before=" + before + "; after=" + snapshot(db));
    } catch (SQLException failure) {
      PhaseDProgressionRegression.check(
          failure.getMessage().contains("Enhancement blessing write failed"),
          "report blessing write failure: " + failure.getMessage());
    } finally {
      PhaseDProgressionRegression.exec(db, "DROP TRIGGER pause_normal_blessing");
    }
    PhaseDProgressionRegression.check(snapshot(db).equals(before),
        "rollback normal enhance values on blessing failure: " + triggerEvent);
    PhaseDProgressionRegression.check(
        queryOrZero(db, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=10") == blessingMissesBefore,
        "solo_enhance_blessing misses unchanged after rollback: " + triggerEvent);
    long pityMissesAfter = tableCount(db, "economy_enhance_pity") == 0L
        ? 0L
        : queryOrZero(db, "SELECT misses FROM economy_enhance_pity WHERE instance_id=10");
    PhaseDProgressionRegression.check(pityMissesAfter == pityMissesBefore,
        "economy_enhance_pity misses unchanged after rollback: " + triggerEvent);
  }

  private static long queryOrZero(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private record State(
      long gold, long level, long stones, long runes, long blessings, long pityRows, long journalRows) {}

  private static State snapshot(Database db) throws Exception {
    return new State(
        value(db, "SELECT gold FROM game_character WHERE id=1"),
        value(db, "SELECT enhance_level FROM character_inventory WHERE id=10"),
        value(db, "SELECT stack_count FROM character_inventory WHERE id=14"),
        value(db, "SELECT stack_count FROM character_inventory WHERE id=15"),
        value(db, "SELECT COUNT(*) FROM solo_enhance_blessing WHERE instance_id=10"),
        tableCount(db, "economy_enhance_pity"),
        tableCount(db, "economy_double_entry_journal"));
  }

  private static long tableCount(Database db, String table) throws Exception {
    try (Connection conn = db.open()) {
      if (!StockIdentity.table(conn, table)) {
        return 0L;
      }
    }
    return value(db, "SELECT COUNT(*) FROM " + table);
  }

  private static long value(Database db, String statement) throws Exception {
    return PhaseDProgressionRegression.queryLong(db, statement);
  }

  private static void confirmRollback(Database db, String write, String action, String expectedMsg)
      throws Exception {
    var before = snapshot(db);
    PhaseDProgressionRegression.exec(db, "CREATE TRIGGER pause_rune_write BEFORE " + write
        + " BEGIN SELECT " + action + "; END");
    try {
      EnhanceSync.applyWithRunes(db, 1, 0, 0, 4, "Event_Bind_EnhanceStone",
          Map.of(5, 1), false, new Random(401), List.of());
      throw new AssertionError("Rune upgrade acknowledged a missing write: " + write
          + "; before=" + before + "; after=" + snapshot(db));
    } catch (SQLException failure) {
      PhaseDProgressionRegression.check(
          failure.getMessage().contains(expectedMsg), "report the original rune write: " + failure.getMessage());
    } finally {
      PhaseDProgressionRegression.exec(db, "DROP TRIGGER pause_rune_write");
    }
    PhaseDProgressionRegression.check(snapshot(db).equals(before), "rollback every rune value: " + write);
  }
}
