// 【模块职责】比较原有地面掉落和过关选牌入口的单次入账、属主与回执。
// 【上游入口与下游输出】接收新的测试目录，两个生产 JAR 分别运行完全相同的 SQLite 夹具。
// 【线程模型与不变量】只写临时数据库；在扣发/标记之间触发受控错误，原余额与物品须一同回滚。
// 【安全修改指南】不可把合成货币或空卡当作原版掉落分布；本例只验证事务、幂等和角色隔离。
package org.jfzr.data.dao;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.Database;

public final class Phase18RewardTransfersParity {
  private Phase18RewardTransfersParity() {}

  private static void sql(Database db, String... statements) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement()) {
      for (String statement : statements) {
        query.execute(statement);
      }
    }
  }

  private static long scalar(Database db, String statement) throws Exception {
    try (var connection = db.open();
        var query = connection.createStatement();
        var rows = query.executeQuery(statement)) {
      require(rows.next(), "missing fixture row");
      return rows.getLong(1);
    }
  }

  private static void seed(Database db) throws Exception {
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY,character_id INTEGER,run_id,sector_id,"
            + "npc_serial,item_id,quantity,gold,grade,enhance_level,x,y,z,npc_rank,state,inventory_id)",
        "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key,value)",
        "INSERT INTO game_character VALUES(11,10),(22,20)",
        "INSERT INTO monster_ground_loot VALUES(1,11,'run','sector',43,'Gold',1,7,'LOW',0,1,2,3,0,'GROUND',NULL)");
    seedChosenBoard(db);
  }

  private static void seedChosenBoard(Database db) throws Exception {
    var owner = new StageSettlementDao(db, new java.util.Random(42));
    try (var conn = db.open();
        var schema = conn.createStatement()) {
      conn.setAutoCommit(false);
      StageSettlementMigration.createSettlementTables(schema);
      StageSettlementPreparation.insertSettlementRun(
          conn, 11, "run", "test", "NORMAL", "A", "sample", 1, false, 1, 2);
      for (int card = 0; card < 2; card++) {
        var reward = new StageSettlementDao.Reward("GOLD", "Gold", 1, 9 + card, "LOW", 1, 0, 0, null, Map.of());
        StageSettlementHistory.save(owner, conn, 11, "run", card, 0, reward);
      }
      schema.executeUpdate("UPDATE stage_settlement_run SET chosen_index=0 WHERE character_id=11 AND run_id='run'");
      conn.commit();
    }
  }

  private static void ground(Database db) throws Exception {
    var loot = new MonsterLootDao(db, new java.util.Random(42));
    int id = MonsterLootDao.SERIAL_BASE + 1;
    require(loot.claim(22, "run", "sector", id).result() == 2, "denied other owner");
    require(loot.claim(11, "other", "sector", id).result() == 2, "denied other run");
    require(loot.claim(11, "run", "wrong", id).result() == 2, "denied other sector");
    sql(db, "CREATE TRIGGER block_pick BEFORE UPDATE OF state ON monster_ground_loot "
        + "BEGIN SELECT RAISE(ABORT,'fixture late failure'); END");
    boolean failed = false;
    try {
      loot.claim(11, "run", "sector", id);
    } catch (IllegalStateException problem) {
      failed = problem.getCause() != null;
    }
    require(failed && scalar(db, "SELECT gold FROM game_character WHERE id=11") == 10, "early gold committed");
    require(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE state='GROUND'") == 1, "lost pending drop");
    sql(db, "DROP TRIGGER block_pick");
    var first = loot.claim(11, "run", "sector", id);
    var again = loot.claim(11, "run", "sector", id);
    require(first.result() == 0 && !first.replay() && first.afterGold() == 17, "incorrect first pickup");
    require(again.replay() && again.beforeGold() == 17 && again.afterGold() == 17, "duplicate payout");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=22") == 20, "other balance changed");
  }

  private static void groundWrites(Database db, String mode) throws Exception {
    sql(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id,MaxStackCount,MaxPossessionLimit,Grade,InventoryTab,EquipInfo_MaxDurability)",
        "CREATE TABLE inventory_tab_map(code,tab_value,scope)", "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "INSERT INTO ItemInfo VALUES(1,'OwnedGear',10,0,'LOW','BAG',100)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,"
            + "item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level DEFAULT 0)",
        "CREATE TABLE equipment_instance_status(instance_id,kind,status_key,value,source,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE character_quest(character_id,quest_id,state)",
        "CREATE TABLE quest_rule_definition(quest_id,category,level,definition_xml)",
        "INSERT INTO monster_ground_loot VALUES(2,11,'run','sector',43,'OwnedGear',1,0,'HIGH',7,1,2,3,0,'GROUND',NULL)",
        "INSERT INTO monster_ground_status VALUES(2,'owned-bonus',2.5)");
    int prior = mode.equals("topup") ? 2 : 0;
    if (prior > 0) {
      sql(db, "INSERT INTO character_inventory VALUES(5,11,0,0,5,0,'OwnedGear',1,'LOW',100,2,0,1,NULL,0)");
    }
    var loot = new MonsterLootDao(db, new java.util.Random(42));
    int id = MonsterLootDao.SERIAL_BASE + 2;
    String target = switch (mode) {
      case "grade" -> "UPDATE OF grade ON character_inventory";
      case "status", "primary" -> "INSERT ON equipment_instance_status";
      case "insert" -> "INSERT ON character_inventory";
      case "topup" -> "UPDATE OF stack_count ON character_inventory";
      default -> throw new IllegalArgumentException(mode);
    };
    String fault = mode.equals("primary") ? "ROLLBACK,'owned ground metadata primary'" : "IGNORE";
    sql(db, "CREATE TRIGGER refused_ground BEFORE " + target + " BEGIN SELECT RAISE(" + fault + "); END");
    boolean rejected = false;
    try {
      loot.claim(11, "run", "sector", id);
    } catch (IllegalStateException failure) {
      String expected = mode.equals("primary") ? "owned ground metadata primary" : "was not persisted";
      rejected = failure.getCause() != null && failure.getCause().getMessage().contains(expected);
    }
    String state = groundState(db);
    System.out.printf("GROUND_FAULT %s refused=%s state=%s%n", mode, rejected, state);
    require(rejected && state.equals("0/" + prior + "/0/0"), "partial ground transfer or lost cause");
    sql(db, "DROP TRIGGER refused_ground");
    var picked = loot.claim(11, "run", "sector", id);
    var replay = loot.claim(11, "run", "sector", id);
    require(picked.result() == 0 && !picked.replay() && replay.replay()
        && groundState(db).equals("1/" + (prior + 1) + "/1/1"), "ground retry or replay incorrect");
  }

  private static String groundState(Database db) throws Exception {
    long picked = scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE id=2 AND state='PICKED'");
    long items = scalar(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory");
    long grade = scalar(db, "SELECT count(*) FROM character_inventory WHERE grade='HIGH' AND enhance_level=7");
    long status = scalar(db, "SELECT count(*) FROM equipment_instance_status s JOIN character_inventory i "
        + "ON s.instance_id=i.id WHERE i.character_id=11 AND value=2.5");
    return "%d/%d/%d/%d".formatted(picked, items, grade, status);
  }

  private static void cards(Database db) throws Exception {
    var cards = new StageSettlementDao(db, new java.util.Random(42));
    byte[] first = {3, 1, 4};
    require(Arrays.equals(first, cards.saveReceipt(11, "run", 0, first)), "original receipt");
    require(Arrays.equals(first, cards.saveReceipt(11, "run", 0, new byte[]{9})), "first receipt must win");
    require(cards.receipt(22, "run", 0) == null, "receipt scoped by owner");
    long before = scalar(db, "SELECT gold FROM game_character WHERE id=11");
    var replay = cards.claim(11, "run", 0);
    require(replay.replay() && replay.run().cards().getFirst().rewards().getFirst().gold() == 9,
        "replay must return the real stored card");
    require(scalar(db, "SELECT gold FROM game_character WHERE id=11") == before,
        "replayed nonzero reward paid twice");
    require(cards.claim(11, "run", 1).code().equals("ALREADY_CHOSEN"), "other card after selection");
    require(cards.claim(22, "run", 0).code().equals("NOT_PREPARED"), "must not borrow a run");
  }

  public static void cardWrite(Database db, StageSettlementDao cards, String mode) throws Exception {
    if (mode == null) {
      return;
    }
    if (mode.startsWith("board-")) {
      StageSettlementHistoryRegression.preparationCase(db, cards, mode);
      return;
    }
    if (mode.startsWith("solo-")) {
      soloReceipts(db, cards, mode);
      return;
    }
    String row = " WHERE character_id=1 AND run_id='run_cat_xml' AND card_index=0 AND reward_index=0";
    sql(db, "CREATE TABLE equipment_instance_status(instance_id,kind,status_key,value,source,"
            + "PRIMARY KEY(instance_id,kind,status_key))",
        "UPDATE stage_settlement_reward SET grade='HIGH'" + row,
        "INSERT INTO stage_settlement_reward_status VALUES(1,'run_cat_xml',0,0,'owned-bonus',2.5)");
    String target = switch (mode) {
      case "grade" -> "UPDATE OF grade ON character_inventory";
      case "status" -> "INSERT ON equipment_instance_status";
      case "link", "primary" -> "UPDATE OF inventory_id ON stage_settlement_reward";
      default -> throw new IllegalArgumentException(mode);
    };
    String fault = mode.equals("primary") ? "ROLLBACK,'owned storage failure'" : "IGNORE";
    String trigger = "CREATE TRIGGER refused_card_write BEFORE " + target;
    sql(db, trigger + " BEGIN SELECT RAISE(" + fault + "); END");
    boolean rejected = false;
    try {
      cards.claim(1, "run_cat_xml", 0);
    } catch (IllegalStateException failure) {
      var cause = failure.getCause();
      String reason = mode.equals("primary") ? "owned storage failure" : "Missing settlement";
      rejected = cause != null && cause.getMessage().contains(reason);
      if (mode.equals("primary") && rejected) {
        require(cause.getSuppressed().length == 1, "rollback diagnostic did not retain the secondary error");
      }
    }
    String snapshot = cardStoreFrame(db, row);
    System.out.printf("CARD_FAULT %s rejected=%s choice/items/status/link=%s%n", mode, rejected, snapshot);
    require(rejected && snapshot.equals("-1/0/0/0"),
        "ordinary claim committed a partial item or hid its cause");
    sql(db, "DROP TRIGGER refused_card_write");
    var granted = cards.claim(1, "run_cat_xml", 0);
    var repeated = cards.claim(1, "run_cat_xml", 0);
    require(granted.ok() && repeated.ok() && cardStoreFrame(db, row).equals("0/1/1/1"),
        "not exactly one item");
    require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND grade='HIGH'") == 1,
        "restored item grade");
    require(scalar(db, "SELECT count(*) FROM equipment_instance_status s JOIN character_inventory i"
        + " ON s.instance_id=i.id WHERE i.character_id=1 AND s.status_key='owned-bonus' AND value=2.5") == 1,
        "committed card points at the wrong instance status");
    System.out.println("CARD_RETRY " + mode + " 0/1/1/1 grade=HIGH stat=2.5");
  }

  private static void soloReceipts(Database stock, StageSettlementDao vanilla, String mode) throws Exception {
    sql(stock, "UPDATE StageInfo SET Level=1 WHERE Id='StCatGold'",
        "INSERT INTO ItemInfo VALUES(3,'Event_Bind_EnhanceStone','HIGH',1,'MISC',99,0,0)",
        "CREATE TABLE solo_clear_income(character_id,run_id,stage_id,tier,first_clear,gold,cash,bound,"
            + "PRIMARY KEY(character_id,run_id))",
        "CREATE TABLE solo_run_performance(character_id,run_id,tier,PRIMARY KEY(character_id,run_id))",
        "INSERT INTO solo_run_performance VALUES(1,'solo-one','SSS')");
    for (String run : List.of("solo-one", "solo-two")) {
      var board = vanilla.prepare(1, run, "StCatGold", "NORMAL", "SS", 2);
      require(board.cards().getFirst().rewards().getFirst().gold() == 25, "unaltered stored card");
    }
    var policy = new org.jfzr.balance.SoloBalance(true, 4, 2, 3, 2, 150, 0);
    try (var db = new Database(stock.file().toString(), policy)) {
      var claims = new StageSettlementDao(db, new java.util.Random(7));
      if (!mode.equals("solo-normal")) {
        refuseSoloWrite(db, claims, mode);
      }
      require(claims.claim(1, "solo-one", 0).ok(), "first solo claim");
      require(claims.claim(1, "solo-one", 0).replay(), "first solo replay");
      String first = soloState(db);
      require(first.equals("155/40/20/1/1/2"), "first clear: " + first);
      require(claims.claim(1, "solo-two", 0).ok(), "next solo claim");
      require(claims.claim(1, "solo-two", 0).replay(), "next solo replay");
      String total = soloState(db);
      require(total.equals("192/56/28/2/1/4"), "repeat stage: " + total);
      require(scalar(db, "SELECT count(*) FROM solo_clear_income WHERE tier='SSS' AND first_clear=1"
          + " AND gold=30 AND cash=40 AND bound=20") == 1, "first observed performance");
      require(scalar(db, "SELECT count(*) FROM solo_clear_income WHERE tier='SS' AND first_clear=0"
          + " AND gold=12 AND cash=16 AND bound=8") == 1, "stored rank fallback");
      System.out.println("SOLO_RETRY " + mode + " first=" + first + " repeated-stage=" + total);
    }
  }

  private static void refuseSoloWrite(Database db, StageSettlementDao claims, String mode) throws Exception {
    String table = switch (mode) {
      case "solo-income" -> "INSERT ON solo_clear_income";
      case "solo-account" -> "UPDATE OF cash_point ON account";
      default -> throw new IllegalArgumentException(mode);
    };
    sql(db, "CREATE TRIGGER refused_solo BEFORE " + table + " BEGIN SELECT RAISE(IGNORE); END");
    boolean refused = false;
    try {
      claims.claim(1, "solo-one", 0);
    } catch (IllegalStateException failure) {
      String reason = mode.equals("solo-income") ? "Missing settlement solo clear receipt" : "wallet owner";
      refused = failure.getCause() != null && failure.getCause().getMessage().contains(reason);
    }
    String state = soloState(db);
    System.out.println("SOLO_FAULT " + mode + " refused=" + refused + " state=" + state);
    require(refused && state.equals("100/0/0/0/0/0"), "partial or lost solo reward: " + state);
    require(scalar(db, "SELECT count(*) FROM stage_settlement_run WHERE chosen_index IS NOT NULL") == 0,
        "a refused solo receipt marked a board as claimed");
    sql(db, "DROP TRIGGER refused_solo");
  }

  private static String soloState(Database db) throws Exception {
    long gold = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long cash = scalar(db, "SELECT cash_point FROM account WHERE id=1");
    long bound = scalar(db, "SELECT bound_cash_point FROM account WHERE id=1");
    long rows = scalar(db, "SELECT count(*) FROM solo_clear_income WHERE character_id=1");
    long first = scalar(db, "SELECT coalesce(sum(first_clear),0) FROM solo_clear_income WHERE character_id=1");
    long stones = scalar(db, "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
        + " WHERE character_id=1 AND item_id='Event_Bind_EnhanceStone'");
    return gold + "/" + cash + "/" + bound + "/" + rows + "/" + first + "/" + stones;
  }

  private static String cardStoreFrame(Database db, String row) throws Exception {
    long card = scalar(db, "SELECT COALESCE(chosen_index,-1) FROM stage_settlement_run"
        + " WHERE character_id=1 AND run_id='run_cat_xml'");
    long items = scalar(db,
        "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1");
    long stats = scalar(db, "SELECT COUNT(*) FROM equipment_instance_status");
    long links = scalar(db, "SELECT COUNT(*) FROM stage_settlement_reward" + row
        + " AND inventory_id IN (SELECT id FROM character_inventory WHERE character_id=1)");
    return "%d/%d/%d/%d".formatted(card, items, stats, links);
  }

  private static void cardInstanceMetadata(Database db) throws Exception {
    sql(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id,slot_index,tab,item_row_id,"
            + "item_id,stack_count,equipped,option_choice,grade,durability,enhance_level)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id,ItemLevel,EquipInfo_EquipPart,src_file,"
            + "EquipInfo_Status_key,EquipInfo_Status_value)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,attack_power)",
        "INSERT INTO ItemInfo VALUES(1,'fixture',37,'NONE',NULL,NULL,NULL)",
        "INSERT INTO character_inventory VALUES(5,11,0,2,1,'fixture',3,0,NULL,'RARE',8,0)",
        "WITH RECURSIVE n(x) AS (VALUES(1) UNION ALL SELECT x+1 FROM n WHERE x<2048) "
            + "INSERT INTO character_inventory SELECT x+100,11,x,2,1,'fixture',1,0,NULL,'LOW',0,0 FROM n");
    var equipment = new EquipmentDao(db);
    var bag = new org.jfzr.feature.FeatureDb(db).inventory(11);
    int originalTab = bag.stream().filter(item -> item.id() == 5).findFirst().orElseThrow().tab();
    require(bag.size() == 2049, "large ordinary role inventory fixture");
    int item = org.jfzr.protocol.ItemHash.of("fixture");
    var beforeMove = equipment.inventoryMetadata(11, 5, originalTab, item);
    require(beforeMove != null && "RARE".equals(beforeMove.grade()), "original display metadata");
    sql(db, "UPDATE character_inventory SET tab=8 WHERE character_id=11 AND id=5");
    require(equipment.inventoryMetadata(11, 5, originalTab, item) == null, "old tab must not follow a moved item");
    var live = equipment.committedRewardMetadata(11, 5, item);
    require(beforeMove.equals(live), "moved card retains its actual inventory grade");
    require(equipment.committedRewardMetadata(22, 5, item) == null, "do not borrow another role's instance");
    require(equipment.committedRewardMetadata(11, 5, org.jfzr.protocol.ItemHash.of("other")) == null,
        "mismatched item definition");
    sql(db, "UPDATE character_inventory SET equipped=1 WHERE id=5");
    require(equipment.committedRewardMetadata(11, 5, item) == null, "equipped item still uses definition fallback");
  }

  private static void separatedStatusRows() throws Exception {
    String equipmentRows = "<item><key value='A'/><value value='11'/></item>"
        + "<item><value value='99'/></item><item><value value='7'/><key value='B'/></item>";
    String baseRows = "<item><Id value='A'/><ValueRange value='(11,11)'/></item>"
        + "<item><ValueRange value='(99,99)'/></item><item><ValueRange value='(7,7)'/><Id value='B'/></item>"
        + "<item><Id value='random'/><ValueRange value='(1,2)'/></item>";
    String item = "<item type='Apple::ItemInfo'><Id value='selected'/><EquipInfo><Status>"
        + equipmentRows + "</Status></EquipInfo></item>";
    String base = "<item type='Apple::Sdb::BaseStatusOptionDetail'><Id value='selected'/><Statuses>"
        + baseRows + "</Statuses></item>";
    var factory = javax.xml.stream.XMLInputFactory.newDefaultFactory();
    for (String record : List.of(item, base)) {
      var reader = factory.createXMLStreamReader(new java.io.StringReader("<allm>" + record + "</allm>"));
      var values = new java.util.TreeMap<String, Float>();
      try {
        if (record.equals(base)) {
          InventoryStatusSource.readBaseStatusEntries(reader, "selected", values);
        } else {
          InventoryStatusSource.readEquipmentStatusEntries(reader, "selected", values);
        }
      } finally {
        reader.close();
      }
      require(values.equals(java.util.Map.of("A", 11f, "B", 7f)), "status values crossed item rows: " + values);
    }
  }

  private static void priorBoundaries() throws Exception {
    var range = MonsterLootDao.class.getDeclaredMethod("range", String.class);
    var choose = MonsterLootDao.class.getDeclaredMethod("choose", List.class);
    range.setAccessible(true);
    choose.setAccessible(true);
    require(Arrays.equals((int[]) range.invoke(null, "(2,4)"), new int[]{2, 4}), "drop bounds");
    var source = new MonsterLootDao(null, new java.util.Random(42));
    require((int) choose.invoke(source, List.of(0.0, 1.0)) == 1, "zero-weight choice");
  }

  private static void dyeWallet(Database db) throws Exception {
    sql(db, "CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER)",
        "CREATE TABLE account_dye_point(account_id INTEGER PRIMARY KEY,points INTEGER)",
        "CREATE TABLE dye_point_product(oid_product,points)",
        "CREATE TABLE direct_purchase_product(oid_product,discount_price,price,enabled,is_cash_usable)",
        "CREATE TABLE dye_point_purchase(account_id,oid_product,cash_cost,points_added,old_points,new_points)",
        "INSERT INTO account VALUES(11,30),(22,5)",
        "INSERT INTO dye_point_product VALUES(41,7),(42,1),(43,0),(44,2)",
        "INSERT INTO direct_purchase_product VALUES(41,6,10,1,1),(42,0,99,1,1),(43,0,1,1,1),(44,0,1,0,1)");
    var store = new SessionValuesDao(db);
    for (long rejected : new long[] {42, 43, 44, 999}) {
      require(store.buyDye(11, rejected).equals(new SessionValuesDao.DyePurchase(false, 0, 0, 0, 30)),
          "unknown, disabled or unaffordable product changed the wallet");
    }
    require(!store.buyDye(22, 41).success(), "purchase borrowed another player's funds");
    sql(db, "CREATE TRIGGER reject_dye_ledger BEFORE INSERT ON dye_point_purchase "
        + "BEGIN SELECT RAISE(ROLLBACK,'fixture dye receipt unavailable'); END");
    try {
      store.buyDye(11, 41);
      throw new AssertionError("missing dye ledger accepted");
    } catch (IllegalStateException failure) {
      var cause = failure.getCause();
      require(cause != null && cause.getMessage().contains("fixture dye receipt unavailable"),
          "the original dye receipt failure was replaced");
    }
    require(store.dyePoints(11) == 0 && scalar(db, "SELECT cash_point FROM account WHERE id=11") == 30,
        "half-written dye purchase");
    sql(db, "DROP TRIGGER reject_dye_ledger");
    require(store.buyDye(11, 41).equals(new SessionValuesDao.DyePurchase(true, 0, 7, 6, 24)),
        "authored discounted price or dye credit changed");
    require(scalar(db, "SELECT COUNT(*) FROM dye_point_purchase WHERE account_id=11 AND old_points=0 "
        + "AND new_points=7 AND cash_cost=6 AND points_added=7") == 1, "wrong dye receipt");
    require(store.dyePoints(22) == 0 && scalar(db, "SELECT cash_point FROM account WHERE id=22") == 5,
        "unrelated wallet changed");
  }

  private static void fatigueDays(Database db) throws Exception {
    sql(db, "CREATE TABLE character_fatigue(character_id INTEGER PRIMARY KEY,business_day,"
        + "base_spent INTEGER DEFAULT 0,membership_spent INTEGER DEFAULT 0)",
        "CREATE TABLE fatigue_rule(id,base_max)", "INSERT INTO fatigue_rule VALUES(1,90)",
        "CREATE TABLE vip_level_rule(level,tier,sub)", "CREATE TABLE vip_fatigue_rule(vip_step,step_level,bonus)",
        "INSERT INTO vip_level_rule VALUES(2,'A',1)", "INSERT INTO vip_fatigue_rule VALUES('A',1,15)");
    var store = new SessionValuesDao(db);
    var day = java.time.LocalDate.of(2020, 6, 1);
    var regular = new VipEffectsDao.Active(2, "A", false, java.util.Map.of());
    var vip = new VipEffectsDao.Active(2, "A", true, java.util.Map.of());
    require(store.fatigue(11, regular, day).equals(new SessionValuesDao.Fatigue(90, -1, 90, -1, 0)),
        "regular daily allowance changed");
    sql(db, "UPDATE character_fatigue SET base_spent=9,membership_spent=4 WHERE character_id=11");
    require(store.fatigue(11, vip, day).equals(new SessionValuesDao.Fatigue(81, 11, 90, 15, 13)),
        "same day reset spent fatigue");
    require(store.fatigue(11, vip, day.plusDays(1)).equals(new SessionValuesDao.Fatigue(90, 15, 90, 15, 0)),
        "next business day did not reset spending");
    sql(db, "UPDATE character_fatigue SET base_spent=17,membership_spent=3 WHERE character_id=11");
    var afterMidnight = new SessionValuesDao.Fatigue(73, 12, 90, 15, 20);
    require(store.fatigue(11, vip, day).equals(afterMidnight), "late prior-day read erased new-day spending");
    require(store.fatigue(11, vip, day.plusDays(1)).equals(afterMidnight), "current-day retry reset twice");
    require(store.fatigue(11, vip, day.plusDays(2)).equals(new SessionValuesDao.Fatigue(90, 15, 90, 15, 0)),
        "following rollover no longer replenishes the daily allowance");
  }

  private static void generatedStatuses(Database db, String mode) throws Exception {
    sql(db, "CREATE TABLE monster_loot_death(character_id,run_id,sector_id,npc_serial,npc_id)",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id,run_id,sector_id,"
            + "npc_serial,ordinal,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level)",
        "CREATE TABLE monster_ground_status(loot_id,status_key,value)",
        "INSERT INTO monster_ground_status VALUES(99,'unrelated',7.0)");
    String trigger = switch (mode) {
      case "deleted" -> "AFTER INSERT ON monster_ground_status WHEN NEW.status_key='owned-bonus'"
          + " BEGIN DELETE FROM monster_ground_status WHERE loot_id=NEW.loot_id AND status_key=NEW.status_key; END";
      case "rewritten" -> "AFTER INSERT ON monster_ground_status WHEN NEW.status_key='owned-bonus'"
          + " BEGIN UPDATE monster_ground_status SET value=9 WHERE loot_id=NEW.loot_id AND status_key=NEW.status_key; END";
      default -> throw new IllegalArgumentException(mode);
    };
    sql(db, "CREATE TRIGGER owned_status_fault " + trigger);
    try {
      generateOwnedGear(db);
      throw new AssertionError("False successful generated ground status");
    } catch (java.sql.SQLException failure) {
      require(failure.getMessage().contains("Ground loot status was not persisted"), "wrong SQL cause");
    }
    require(scalar(db, "SELECT count(*) FROM monster_loot_death") == 0, "partial death receipt");
    require(scalar(db, "SELECT count(*) FROM monster_ground_loot") == 0, "partial ground item");
    require(scalar(db, "SELECT count(*) FROM monster_ground_status") == 1, "partial rolled attributes");
    sql(db, "DROP TRIGGER owned_status_fault");
    long ground = generateOwnedGear(db);
    require(scalar(db, "SELECT count(*) FROM monster_loot_death") == 1, "normal receipt");
    require(scalar(db, "SELECT count(*) FROM monster_ground_status WHERE loot_id=" + ground) == 3,
        "normal status count");
    require(scalar(db, "SELECT count(*) FROM monster_ground_status WHERE loot_id=" + ground
        + " AND status_key='owned-bonus' AND value=7.25") == 1, "normal exact bonus");
    require(scalar(db, "SELECT count(*) FROM monster_ground_status WHERE loot_id=" + ground
        + " AND status_key='owned-zero' AND value=0") == 1, "normal zero bonus");
    require(scalar(db, "SELECT count(*) FROM monster_ground_status WHERE loot_id=99 AND value=7") == 1,
        "unrelated status changed");
    try (var connection = db.open()) {
      require(GroundLootPersistence.alreadyDropped(connection, 11, "run", "sec", 43), "replay receipt absent");
    }
    System.out.printf("GENERATED_STATUS %s one receipt/one item/three precise statuses%n", mode);
  }

  private static long generateOwnedGear(Database db) throws Exception {
    var item = new MonsterLootDao.Item("OwnedGear", 1, 0, "HIGH",
        Map.of("owned-bonus", 7.25, "owned-speed", 1.5, "owned-zero", -0.0), 7);
    try (var connection = db.open(); var txn = org.jfzr.feature.WriteTxn.withFiveSecondWait(connection)) {
      GroundLootPersistence.recordDeath(connection, 11, "run", "sec", 43, "OwnedNpc");
      var drops = GroundLootPersistence.persistGroundDrops(connection, 11, "run", "sec", 43,
          1, 2, 3, 0, List.of(item));
      require(drops.size() == 1, "normal generated item count");
      long id = scalarGroundId(connection);
      txn.commit();
      return id;
    }
  }

  private static long scalarGroundId(java.sql.Connection connection) throws Exception {
    try (var query = connection.createStatement(); var rows = query.executeQuery("SELECT id FROM monster_ground_loot")) {
      require(rows.next(), "missing generated ground identity");
      return rows.getLong(1);
    }
  }

  private static void groundGoldCap(Path folder) throws Exception {
    try (var db = new Database(folder.resolve("gold-cap.db").toString())) {
      sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
          "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY,character_id INTEGER,run_id,sector_id,"
              + "npc_serial,item_id,quantity,gold,grade,enhance_level,x,y,z,npc_rank,state,inventory_id)",
          "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key,value)",
          "INSERT INTO game_character VALUES(11,2147483640)",
          "INSERT INTO monster_ground_loot VALUES"
              + "(10,11,'run','sector',43,'Gold',1,10,'LOW',0,1,2,3,0,'GROUND',NULL),"
              + "(11,11,'run','sector',43,'Gold',1,7,'LOW',0,1,2,3,0,'GROUND',NULL),"
              + "(12,11,'run','sector',43,'Gold',1," + Long.MAX_VALUE + ",'LOW',0,1,2,3,0,'GROUND',NULL),"
              + "(13,11,'run','sector',43,'Gold',1,-5,'LOW',0,1,2,3,0,'GROUND',NULL)");
      var loot = new MonsterLootDao(db, new java.util.Random(42));
      int overSerial = MonsterLootDao.SERIAL_BASE + 10;
      var over = loot.claim(11, "run", "sector", overSerial);
      require(over.result() == 3 && !over.replay()
          && over.beforeGold() == 2147483640L && over.afterGold() == 2147483640L,
          "over-cap gold pickup must return result 3 without changing gold");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 2147483640L,
          "over-cap gold pickup mutated db balance");
      require(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE id=10 AND state='GROUND'") == 1,
          "over-cap gold pickup did not preserve GROUND state");

      sql(db, "UPDATE game_character SET gold=2147483630 WHERE id=11");
      var retried = loot.claim(11, "run", "sector", overSerial);
      require(retried.result() == 0 && !retried.replay()
          && retried.beforeGold() == 2147483630L && retried.afterGold() == 2147483640L,
          "retry after spending gold must succeed");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 2147483640L,
          "retry db balance mismatch");
      require(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE id=10 AND state='PICKED'") == 1,
          "retry did not mark drop PICKED");

      var boundary = loot.claim(11, "run", "sector", MonsterLootDao.SERIAL_BASE + 11);
      require(boundary.result() == 0 && !boundary.replay()
          && boundary.beforeGold() == 2147483640L && boundary.afterGold() == Integer.MAX_VALUE,
          "exact Integer.MAX_VALUE boundary pickup must succeed");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=11") == Integer.MAX_VALUE,
          "boundary db balance mismatch");
      require(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE id=11 AND state='PICKED'") == 1,
          "boundary drop not marked PICKED");

      var overflow = loot.claim(11, "run", "sector", MonsterLootDao.SERIAL_BASE + 12);
      require(overflow.result() == 3 && !overflow.replay()
          && overflow.beforeGold() == Integer.MAX_VALUE && overflow.afterGold() == Integer.MAX_VALUE,
          "64-bit overflow drop must return result 3");
      require(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE id=12 AND state='GROUND'") == 1,
          "64-bit overflow drop did not remain GROUND");

      boolean negativeRejected = false;
      try {
        loot.claim(11, "run", "sector", MonsterLootDao.SERIAL_BASE + 13);
      } catch (IllegalStateException expected) {
        negativeRejected = true;
      }
      require(negativeRejected, "negative drop gold must throw IllegalStateException");
      require(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE id=13 AND state='GROUND'") == 1,
          "negative drop did not remain GROUND");
    }
  }

  private static void groundPickupFailureFallback(Path folder) throws Exception {
    Path dbPath = folder.resolve("pickup-fallback.db");
    Path resDir = Files.createDirectory(folder.resolve("pickup-res"));
    var config = new org.jfzr.config.ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resDir.toString(), org.jfzr.config.ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    var db = new Database(dbPath.toString(), org.jfzr.balance.SoloBalance.VANILLA);
    var channel = new io.netty.channel.embedded.EmbeddedChannel();
    org.jfzr.game.GameContext ctx = null;
    try {
      db.applySchema();
      sql(db, "INSERT INTO account(id,login,password_hash) VALUES(1,'fallback','x')",
          "INSERT INTO game_character(id,account_id,slot_index,name,gold) VALUES(11,1,0,'fallback',100)",
          "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY,character_id INTEGER,run_id,sector_id,"
              + "npc_serial,item_id,quantity,gold,grade,enhance_level,x,y,z,npc_rank,state,inventory_id)",
          "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER,status_key,value)",
          "INSERT INTO monster_ground_loot VALUES(1,11,'run','sector',43,'Gold',1,50,'LOW',0,1,2,3,0,'GROUND',NULL)",
          "CREATE TRIGGER fail_pickup BEFORE UPDATE OF state ON monster_ground_loot "
              + "BEGIN SELECT RAISE(ABORT,'fixture pickup sqlite failure'); END");
      var ctor = org.jfzr.game.GameContext.class.getDeclaredConstructor(
          org.jfzr.config.ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      ctx = ctor.newInstance(config, db);
      var session = new org.jfzr.session.Session("pickup-fallback", channel, org.jfzr.session.Stage.GAME);
      session.characterId(11);
      session.villageEntry(false);
      session.dungeonRunId("run");
      session.combatSector("sector");
      session.combatPlayerHp(100.0);

      int serial = MonsterLootDao.SERIAL_BASE + 1;
      byte[] request = new org.jfzr.protocol.PacketWriter().u32(serial).toByteArray();
      org.jfzr.game.MonsterLootSync.pickup(ctx, null, session, request);

      channel.runPendingTasks();
      var opcodes = new java.util.ArrayList<Integer>();
      byte[] pickupBody = null;
      for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
        if (!(msg instanceof io.netty.buffer.ByteBuf buf)) {
          continue;
        }
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          for (int off = 0; off + 6 <= bytes.length; ) {
            int len = (bytes[off] & 255) | ((bytes[off + 1] & 255) << 8);
            if (len < 6 || len > bytes.length - off) {
              break;
            }
            int op = (bytes[off + 4] & 255) | ((bytes[off + 5] & 255) << 8);
            opcodes.add(op);
            if (op == 51373) {
              pickupBody = Arrays.copyOfRange(bytes, off + 6, off + len);
            }
            off += len;
          }
        } finally {
          buf.release();
        }
      }
      require(opcodes.equals(List.of(51373)), "expected only 51373 fallback packet, got: " + opcodes);
      require(Arrays.equals(pickupBody, org.jfzr.protocol.GroundLootCodec.result(serial, 2)),
          "fallback 51373 payload must report result 2");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 100L,
          "failed pickup mutated gold");
      require(scalar(db, "SELECT COUNT(*) FROM monster_ground_loot WHERE id=1 AND state='GROUND'") == 1,
          "failed pickup removed ground state");
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
    }
  }

  public static void main(String[] args) throws Exception {
    var folder = Files.createDirectory(Path.of(args[0]));
    try (var db = new Database(folder.resolve("only.db").toString())) {
      if (args.length == 2 && args[1].startsWith("generated-")) {
        generatedStatuses(db, args[1].substring(10));
        return;
      }
      seed(db);
      if (args.length == 2 && args[1].startsWith("ground-")) {
        groundWrites(db, args[1].substring(7));
        return;
      }
      ground(db);
      cards(db);
      cardInstanceMetadata(db);
      separatedStatusRows();
      priorBoundaries();
      fatigueDays(db);
      dyeWallet(db);
    }
    groundGoldCap(folder);
    groundPickupFailureFallback(folder);
    StageLicenseRefreshRegression.run(folder.resolve("license-refresh"));
    System.out.println("ground: owner/run/sector scoped; late failure rolled back; 10->17 exactly once; other=20");
    System.out.println("cards: first receipt retained; replay same; other card/owner rejected; "
        + "weight and bounds intact");
  }
}
