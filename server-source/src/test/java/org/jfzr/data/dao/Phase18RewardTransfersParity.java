// 【模块职责】比较原有地面掉落和过关选牌入口的单次入账、属主与回执。
// 【上游入口与下游输出】接收新的测试目录，两个生产 JAR 分别运行完全相同的 SQLite 夹具。
// 【线程模型与不变量】只写临时数据库；在扣发/标记之间触发受控错误，原余额与物品须一同回滚。
// 【安全修改指南】不可把合成货币或空卡当作原版掉落分布；本例只验证事务、幂等和角色隔离。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.Database;

public final class Phase18RewardTransfersParity {
  private Phase18RewardTransfersParity() {}

  private static void check(boolean okay, String reason) {
    if (!okay) {
      throw new AssertionError(reason);
    }
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement()) {
      for (String statement : statements) {
        query.execute(statement);
      }
    }
  }

  private static long scalar(Database db, String statement) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement();
        var rows = query.executeQuery(statement)) {
      check(rows.next(), "missing fixture row");
      return rows.getLong(1);
    }
  }

  private static void seed(Database db) throws Exception {
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY,character_id INTEGER,run_id,sector_id,"
            + "npc_serial,item_id,quantity,gold,grade,enhance_level,x,y,z,npc_rank,state,inventory_id)",
        "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key,value)",
        "CREATE TABLE stage_settlement_run(character_id INTEGER,run_id,chosen_index INTEGER,stage_id,"
            + "difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count INTEGER)",
        "CREATE TABLE stage_settlement_reward(character_id INTEGER,run_id,card_index,reward_index)",
        "CREATE TABLE stage_settlement_receipt(character_id INTEGER,run_id,card_index INTEGER,body BLOB,"
            + "PRIMARY KEY(character_id,run_id,card_index))",
        "INSERT INTO game_character VALUES(11,10),(22,20)",
        "INSERT INTO monster_ground_loot VALUES(1,11,'run','sector',43,'Gold',1,7,'LOW',0,1,2,3,0,'GROUND',NULL)",
        "INSERT INTO stage_settlement_run VALUES(11,'run',0,'test','NORMAL','A','sample',1,0,0,2)");
  }

  private static void ground(Database db) throws Exception {
    var loot = new MonsterLootDao(db, new java.util.Random(42));
    int id = MonsterLootDao.SERIAL_BASE + 1;
    check(loot.claim(22, "run", "sector", id).result() == 2, "denied other owner");
    check(loot.claim(11, "other", "sector", id).result() == 2, "denied other run");
    check(loot.claim(11, "run", "wrong", id).result() == 2, "denied other sector");
    sql(db, "CREATE TRIGGER block_pick BEFORE UPDATE OF state ON monster_ground_loot "
        + "BEGIN SELECT RAISE(ABORT,'fixture late failure'); END");
    boolean failed = false;
    try {
      loot.claim(11, "run", "sector", id);
    } catch (IllegalStateException problem) {
      failed = problem.getCause() != null;
    }
    check(failed && scalar(db, "SELECT gold FROM game_character WHERE id=11") == 10, "early gold committed");
    check(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE state='GROUND'") == 1, "lost pending drop");
    sql(db, "DROP TRIGGER block_pick");
    var first = loot.claim(11, "run", "sector", id);
    var again = loot.claim(11, "run", "sector", id);
    check(first.result() == 0 && !first.replay() && first.afterGold() == 17, "incorrect first pickup");
    check(again.replay() && again.beforeGold() == 17 && again.afterGold() == 17, "duplicate payout");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=22") == 20, "other balance changed");
  }

  private static void cards(Database db) {
    var cards = new StageSettlementDao(db, new java.util.Random(42));
    byte[] first = {3, 1, 4};
    check(Arrays.equals(first, cards.saveReceipt(11, "run", 0, first)), "original receipt");
    check(Arrays.equals(first, cards.saveReceipt(11, "run", 0, new byte[]{9})), "first receipt must win");
    check(cards.receipt(22, "run", 0) == null, "receipt scoped by owner");
    check(cards.claim(11, "run", 0).replay(), "replayed card");
    check(cards.claim(11, "run", 1).code().equals("ALREADY_CHOSEN"), "other card after selection");
    check(cards.claim(22, "run", 0).code().equals("NOT_PREPARED"), "must not borrow a run");
  }

  private static void priorBoundaries() throws Exception {
    var range = MonsterLootDao.class.getDeclaredMethod("range", String.class);
    var choose = MonsterLootDao.class.getDeclaredMethod("choose", List.class);
    range.setAccessible(true);
    choose.setAccessible(true);
    check(Arrays.equals((int[]) range.invoke(null, "(2,4)"), new int[]{2, 4}), "drop bounds");
    var source = new MonsterLootDao(null, new java.util.Random(42));
    check((int) choose.invoke(source, List.of(0.0, 1.0)) == 1, "zero-weight choice");
  }

  public static void main(String[] args) throws Exception {
    var folder = Files.createDirectory(Path.of(args[0]));
    try (var db = new Database(folder.resolve("only.db").toString())) {
      seed(db);
      ground(db);
      cards(db);
      priorBoundaries();
    }
    System.out.println("ground: owner/run/sector scoped; late failure rolled back; 10->17 exactly once; other=20");
    System.out.println("cards: first receipt retained; replay same; other card/owner rejected; weight and bounds intact");
  }
}
