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

  private static final String OWNED = "owned-new-board";

  private static String preparationState(Database database) throws SQLException {
    String selection = " WHERE character_id=1 AND run_id='" + OWNED + "'";
    String sql = "SELECT (SELECT count(*) FROM stage_settlement_run" + selection + "),"
        + "(SELECT count(*) FROM stage_settlement_reward" + selection + ")";
    try (var db = database.open(); var query = db.createStatement(); var rows = query.executeQuery(sql)) {
      rows.next();
      return rows.getInt(1) + "/" + rows.getInt(2);
    }
  }

  private static String boardFault(String mode) {
    String onBoard = " ON stage_settlement_run WHEN NEW.run_id='" + OWNED + "' BEGIN ";
    String onReward = " ON stage_settlement_reward WHEN NEW.run_id='" + OWNED + "' BEGIN ";
    return switch (mode) {
      case "board-run" -> "BEFORE INSERT" + onBoard + "SELECT RAISE(IGNORE); END";
      case "board-deleted" -> "AFTER INSERT" + onBoard
          + "DELETE FROM stage_settlement_run WHERE character_id=NEW.character_id AND run_id=NEW.run_id; END";
      case "board-item" -> "BEFORE INSERT" + onReward + "SELECT RAISE(IGNORE); END";
      case "board-primary" -> "BEFORE INSERT" + onReward + "SELECT RAISE(ROLLBACK,'owned original reward failure'); END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static void refuseBoard(Database database, StageSettlementDao cards, String mode) throws Exception {
    try (var db = database.open(); var sql = db.createStatement()) {
      sql.execute("CREATE TRIGGER reject_owned_board " + boardFault(mode));
      String observed = "no refusal";
      int secondary = 0;
      try {
        cards.prepare(1, OWNED, "StCatGold", "NORMAL", "SS", 2);
      } catch (IllegalStateException failure) {
        var primary = failure.getCause();
        observed = primary.getMessage();
        secondary = primary.getSuppressed().length;
      }
      String state = preparationState(database);
      System.out.printf("BOARD_FAULT %s cause=%s secondary=%d rows=%s%n", mode, observed, secondary, state);
      String expected = switch (mode) {
        case "board-run", "board-deleted" -> "Missing settlement board";
        case "board-item" -> "Missing settlement prepared card reward";
        case "board-primary" -> "owned original reward failure";
        default -> throw new IllegalArgumentException(mode);
      };
      if (!state.equals("0/0") || !observed.contains(expected) || (mode.equals("board-primary") && secondary != 1)) {
        throw new AssertionError("Partial board or ignored original cause: " + observed + " / " + state);
      }
      sql.execute("DROP TRIGGER reject_owned_board");
    }
  }

  static void preparationCase(Database database, StageSettlementDao cards, String mode) throws Exception {
    if (!mode.equals("board-normal")) {
      refuseBoard(database, cards, mode);
    }
    var first = cards.prepare(1, OWNED, "StCatGold", "NORMAL", "SS", 2);
    var repeated = cards.prepare(1, OWNED, "StCatGold", "NORMAL", "SS", 2);
    if (!first.equals(repeated) || !first.equals(cards.find(1, OWNED)) || !preparationState(database).equals("1/2")) {
      throw new AssertionError("Restored board and replay must contain one run and two rewards");
    }
    for (var card : first.cards()) {
      var reward = card.rewards().getFirst();
      if (card.rewards().size() != 1 || !"GOLD".equals(reward.kind()) || reward.gold() != 25) {
        throw new AssertionError("Authored gold card changed: " + reward);
      }
    }
    try {
      cards.prepare(1, OWNED, "StCatGold", "NORMAL", "A", 2);
      throw new AssertionError("Reused board accepted a different rank");
    } catch (IllegalStateException refused) {
      if (!(refused.getCause() instanceof IllegalArgumentException)) {
        throw refused;
      }
    }
    System.out.println("BOARD_RETRY " + mode + " 1/2 cards=25,25 replayed once");
  }

  private static final String TOWER = "owned-tower-preparation";

  private static void createTowerFixture(java.sql.Statement sql) throws SQLException {
    sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INT)");
    sql.execute("INSERT INTO game_character VALUES(1,31)");
    sql.execute("CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,membership_expire TEXT)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,ItemLevel INT)");
    sql.execute("INSERT INTO ItemInfo VALUES(1,'OWNED_TOWER_A','TEST',10),(2,'OWNED_TOWER_B','TEST',10)");
    sql.execute("""
        CREATE TABLE stage_settlement_run(character_id INTEGER,run_id TEXT,stage_id TEXT,difficulty TEXT,
        clear_rank TEXT,rule_id TEXT,stage_level INTEGER,vip_active INTEGER,reward_count INTEGER,
        card_count INTEGER,PRIMARY KEY(character_id,run_id))
        """);
    sql.execute("""
        CREATE TABLE stage_settlement_reward(character_id INTEGER,run_id TEXT,card_index INTEGER,
        reward_index INTEGER,reward_type INTEGER,kind TEXT,item_id TEXT,item_row_id INTEGER,
        quantity INTEGER,gold INTEGER,grade TEXT,item_level INTEGER,
        PRIMARY KEY(character_id,run_id,card_index,reward_index))
        """);
    sql.execute("""
        CREATE TABLE solo_run_performance(character_id INTEGER,run_id TEXT,kills INTEGER,hits INTEGER,
        deaths INTEGER,score INTEGER,tier TEXT,PRIMARY KEY(character_id,run_id))
        """);
  }

  private static void invokeTower(Database database) throws Exception {
    Class<?> tower = Class.forName("org.jfzr.combat.TowerSettlement");
    Class<?> reward = Class.forName("org.jfzr.combat.TowerSettlement$Reward");
    var construct = reward.getDeclaredConstructor(String.class, int.class);
    construct.setAccessible(true);
    var items = java.util.List.of(construct.newInstance("OWNED_TOWER_A", 2),
        construct.newInstance("OWNED_TOWER_B", 3));
    var prepare = tower.getDeclaredMethod("prepareTransaction", Database.class, int.class,
        String.class, String.class, String.class, String.class, int.class, java.util.List.class,
        int.class, org.jfzr.balance.RunMetrics.Snapshot.class);
    prepare.setAccessible(true);
    var metrics = new org.jfzr.balance.RunMetrics.Snapshot(5, 2, 1, 90, "TEST", "SS");
    prepare.invoke(null, database, 1, TOWER, "NORMAL", "SS", "OWNED_TOWER_RULE", 10, items, 4, metrics);
  }

  private static String towerState(java.sql.Statement sql) throws SQLException {
    try (var row = sql.executeQuery("""
        SELECT (SELECT count(*) FROM stage_settlement_run),
               (SELECT count(*) FROM stage_settlement_reward),
               (SELECT count(*) FROM solo_run_performance),
               (SELECT coalesce(sum(quantity),0) FROM stage_settlement_reward)
        """)) {
      if (!row.next()) {
        throw new SQLException("Missing owned tower count");
      }
      return row.getInt(1) + "/" + row.getInt(2) + "/" + row.getInt(3) + "/" + row.getInt(4);
    }
  }

  private static String towerFault(String mode) {
    return switch (mode) {
      case "run-ignore" -> "BEFORE INSERT ON stage_settlement_run BEGIN SELECT RAISE(IGNORE); END";
      case "run-deleted" -> """
          AFTER INSERT ON stage_settlement_run BEGIN DELETE FROM stage_settlement_run
          WHERE character_id=NEW.character_id AND run_id=NEW.run_id; END
          """;
      case "performance-ignore" -> "BEFORE INSERT ON solo_run_performance BEGIN SELECT RAISE(IGNORE); END";
      case "performance-deleted" -> """
          AFTER INSERT ON solo_run_performance BEGIN DELETE FROM solo_run_performance
          WHERE character_id=NEW.character_id AND run_id=NEW.run_id; END
          """;
      case "reward-deleted" -> """
          AFTER INSERT ON stage_settlement_reward WHEN NEW.card_index=0 AND NEW.reward_index=0
          BEGIN DELETE FROM stage_settlement_reward WHERE card_index=NEW.card_index
          AND reward_index=NEW.reward_index; END
          """;
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static void verifyTowerFault(Database database, java.sql.Statement sql, String mode) throws Exception {
    sql.execute("CREATE TRIGGER rejected_tower " + towerFault(mode));
    try {
      invokeTower(database);
      throw new AssertionError("False successful tower settlement " + mode + " rows=" + towerState(sql));
    } catch (InvocationTargetException failure) {
      if (!(failure.getCause() instanceof IllegalStateException rejected)
          || !(rejected.getCause() instanceof SQLException)) {
        throw failure;
      }
    }
    if (!towerState(sql).equals("0/0/0/0")) {
      throw new AssertionError("Partial tower preparation persisted " + towerState(sql));
    }
    sql.execute("DROP TRIGGER rejected_tower");
    invokeTower(database);
    invokeTower(database);
    if (!towerState(sql).equals("1/8/1/20")) {
      throw new AssertionError("Ordinary retry or replay duplicated tower preparation " + towerState(sql));
    }
    System.out.println("TOWER_RETRY " + mode + " rows=" + towerState(sql));
  }

  private static void towerPreparation(Path file, String mode) throws Exception {
    if (java.nio.file.Files.exists(file)
        || !file.getParent().getFileName().toString().startsWith("phase22-tower-")) {
      throw new IllegalArgumentException("Fresh isolated synthetic tower fixture only");
    }
    try (var database = new Database(file.toString());
        var db = database.open();
        var sql = db.createStatement()) {
      createTowerFixture(sql);
      verifyTowerFault(database, sql, mode);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && args[0].equals("--tower-fault")) {
      towerPreparation(Path.of(args[1]).toAbsolutePath().normalize(), args[2]);
      return;
    }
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
