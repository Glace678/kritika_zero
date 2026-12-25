/* 【模块职责】验证普通结算查询完整读取领奖板、限制读取语句数并拒绝残缺数据库记录。
 * 【上下游】已有独立临时数据库与合成角色 → 正常 DAO 查询、逐条奖品与属性和读取次数。
 * 【线程模型】只读一个明确调用方持有的快照；不修改角色、报酬、卡片或原始资料。
 * 【修改指南】用同一份真实规则生成的测试结算板运行新旧版本；混入别的角色或局的行绝不能影响结果。 */
package org.jfzr.data.dao;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class StageSettlementHistoryRegression {
  private static final String RUN = "original-draw-Ep01Stage01-8";

  private StageSettlementHistoryRegression() {}

  private static Connection countSelects(Connection db, AtomicInteger statements) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
        (unused, method, args) -> {
          if (method.getName().equals("prepareStatement") && ((String) args[0]).startsWith("SELECT")) {
            statements.incrementAndGet();
          }
          try {
            return method.invoke(db, args);
          } catch (InvocationTargetException failed) {
            throw failed.getCause();
          }
        });
  }

  private static void writeBoard(StageSettlementDao.Run board) {
    if (!board.vip() || board.rewardCount() != 2 || board.cards().size() != 8) {
      throw new AssertionError("Missing original eight-card membership board");
    }
    for (var card : board.cards()) {
      if (card.rewards().size() != board.rewardCount()) {
        throw new AssertionError("A complete card is missing rewards");
      }
      for (var reward : card.rewards()) {
        System.out.println("ROW " + card.index() + ":" + reward.kind() + ":" + reward.itemId() + ":"
            + reward.count() + ":" + reward.gold() + ":" + reward.grade() + ":" + reward.itemLevel() + ":"
            + reward.itemRowId() + ":" + reward.rewardType() + ":" + reward.inventoryId() + ":"
            + new TreeMap<>(reward.statuses()));
      }
    }
  }

  private static void unhealthy(StageSettlementDao owner) {
    try {
      owner.find(8, RUN);
    } catch (IllegalStateException rejected) {
      if (!(rejected.getCause() instanceof SQLException)) {
        throw rejected;
      }
      System.out.println("REFUSED " + rejected.getCause().getMessage());
      return;
    }
    throw new AssertionError("Ordinary find exposed a corrupt board as a successful settlement");
  }

  private static void healthy(Database database, StageSettlementDao owner) throws Exception {
    var statements = new AtomicInteger();
    try (var db = database.open()) {
      var board = StageSettlementHistory.load(countSelects(db, statements), 8, RUN);
      if (!board.equals(owner.find(8, RUN)) || owner.find(7, RUN) != null) {
        throw new AssertionError("Ordinary entry or owner isolation disagrees with saved board");
      }
      writeBoard(board);
      System.out.println("SELECTS " + statements.get());
    }
  }

  public static void main(String[] args) throws Exception {
    try (var db = Database.readOnlySnapshot(Path.of(args[0]), SoloBalance.VANILLA)) {
      var owner = new StageSettlementDao(db);
      if (args[1].equals("healthy")) {
        healthy(db, owner);
      } else {
        unhealthy(owner);
      }
    }
  }
}
