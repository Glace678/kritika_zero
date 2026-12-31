/* 【模块职责】在自建 SQLite 测试库复现附魔扣料与槽位写入必须同时成功。
 * 【上游入口与下游输出】由已有 PhaseDProgressionRegression 调用；只用其同一小型背包样本。
 * 【线程模型与不变量】零行更新不会耗费卷轴、替换旧附魔或发出成功回执；恢复后正好扣一份。
 * 【安全修改指南】故障与重试只作用于当前临时背包表。
 */
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;

final class EnchantWriteReceiptCases {
  private static long quantity(Database db, int item) throws Exception {
    return PhaseDProgressionRegression.queryLong(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE id=" + item);
  }

  static void check(Path folder, boolean replace) throws Exception {
    String operation = replace ? "replace" : "apply";
    Path file = folder.resolve("enchant-" + operation + ".db");
    try (Database db = new Database(file.toString())) {
      PhaseDProgressionRegression.seedBaseSchema(db);
      PhaseDProgressionRegression.seedItemsAndInventory(db);
      EnchantService service = new EnchantService(db);
      if (replace) {
        service.applyEnchant(1, 10, 11, 0, new Random(42));
      }
      verifyWriteAndRetry(db, service, replace, operation);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void verifyWriteAndRetry(Database db, EnchantService service,
      boolean replace, String operation) throws Exception {
    List<EnchantService.EnchantEntry> before = service.queryEnchants(1, 10);
    int scroll = replace ? 12 : 11;
    long initial = quantity(db, scroll);
    String event = replace ? "UPDATE" : "INSERT";
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    PhaseDProgressionRegression.exec(db, "CREATE TRIGGER defer_slot BEFORE " + event
        + " ON character_item_enchants BEGIN SELECT RAISE(IGNORE); END");
    SQLException failure = null;
    try {
      write(service, replace, scroll);
    } catch (SQLException rejected) {
      failure = rejected;
    }
    long after = quantity(db, scroll);
    PhaseDProgressionRegression.check(failure != null && after == initial
        && service.queryEnchants(1, 10).equals(before),
        operation + " falsely acknowledged a skipped slot write; scroll quantity " + initial + " -> " + after);
    PhaseDProgressionRegression.exec(db, "DROP TRIGGER defer_slot");
    var result = write(service, replace, scroll);
    PhaseDProgressionRegression.check(result.remainingScrolls() == initial - 1
        && quantity(db, scroll) == initial - 1 && service.queryEnchants(1, 10).equals(List.of(result.entry())),
        operation + " retry must store the real roll and consume one scroll");
    System.out.println("ENCHANT_WRITE " + operation + " rollback and retry passed");
  }

  private static EnchantService.ApplyResult write(EnchantService service, boolean replace, int scroll)
      throws SQLException {
    Random roll = new Random(19);
    if (replace) {
      return service.replaceEnchant(1, 10, scroll, 0, roll);
    }
    return service.applyEnchant(1, 10, scroll, 0, roll);
  }
}
