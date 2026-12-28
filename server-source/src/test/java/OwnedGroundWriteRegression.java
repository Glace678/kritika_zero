// 【模块职责】沿现有Phase B正常怪物死亡入口核对地面物品、死亡回执和可选单机保底。
// 【上下游】PhaseBSdbDropRegression 提供隔离原创角色与目录；不访问原玩家存档。
// 【线程模型与不变量】触发写失败必须回滚整次死亡，正常重试仅结算一次。
// 【安全修改指南】新增故障保留真实 SQLite 触发及完整重试，不改变数值。
// 该类仅被现有回归入口调用。

import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.protocol.NpcClassifier;

final class OwnedGroundWriteRegression {
  private OwnedGroundWriteRegression() {}

  static void verifyOwnedBossPity(Path tempDir, String mode) throws Exception {
    var solo = new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (var db = new Database(tempDir.resolve("monster_drops.db").toString(), solo)) {
      seedOwnedBossPity(db, mode);
      NpcClassifier.bindDatabase(db);
      var random = new Random(13) {
        @Override public int nextInt(int bound) {
          return bound - 1;
        }
      };
      var drops = new MonsterLootDao(db, random);
      String trigger = switch (mode) {
        case "pity-insert" -> "BEFORE INSERT ON solo_loot_pity WHEN NEW.character_id=1 "
            + "BEGIN SELECT RAISE(IGNORE); END";
        case "pity-update" -> "BEFORE UPDATE ON solo_loot_pity WHEN NEW.character_id=1 "
            + "BEGIN SELECT RAISE(IGNORE); END";
        case "pity-deleted" -> "AFTER INSERT ON solo_loot_pity WHEN NEW.character_id=1 "
            + "BEGIN DELETE FROM solo_loot_pity WHERE character_id=1; END";
        case "pity-rewritten" -> "AFTER INSERT ON solo_loot_pity WHEN NEW.character_id=1 "
            + "BEGIN UPDATE solo_loot_pity SET misses=0 WHERE character_id=1; END";
        default -> throw new IllegalArgumentException(mode);
      };
      PhaseBSdbDropRegression.exec(db, "CREATE TRIGGER owned_pity_fault " + trigger);
      try {
        drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "OwnedBoss", 0, 0, 0);
        throw new AssertionError("False successful solo boss pity");
      } catch (IllegalStateException failure) {
        PhaseBSdbDropRegression.check(failure.getCause() != null
            && failure.getCause().getMessage().contains("Solo loot pity was not persisted"),
            "wrong primary pity persistence error: " + failure.getCause());
      }
      PhaseBSdbDropRegression.check(
          PhaseBSdbDropRegression.receiptCount(db) == 0 && drops.ground(1, "run-retry", "sec1").isEmpty(),
          "partial boss defeat or drops survived");
      PhaseBSdbDropRegression.check(PhaseBSdbDropRegression.queryLong(db, "SELECT count(*) FROM solo_loot_pity WHERE character_id=1")
          == (mode.equals("pity-update") ? 1 : 0), "pity row changed on failed defeat");
      PhaseBSdbDropRegression.exec(db, "DROP TRIGGER owned_pity_fault");
      var first = drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "OwnedBoss", 0, 0, 0);
      PhaseBSdbDropRegression.check(
          !first.isEmpty() && PhaseBSdbDropRegression.receiptCount(db) == 1, "normal boss defeat retry failed");
      PhaseBSdbDropRegression.check(
          drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "OwnedBoss", 0, 0, 0).isEmpty(),
          "ordinary boss defeat replay duplicated items");
      PhaseBSdbDropRegression.check(PhaseBSdbDropRegression.queryLong(db, "SELECT misses FROM solo_loot_pity WHERE character_id=1")
          == (mode.equals("pity-update") ? 6 : 1), "normal boss pity changed or repeated");
      PhaseBSdbDropRegression.check(PhaseBSdbDropRegression.queryLong(db, "SELECT misses FROM solo_loot_pity WHERE character_id=2") == 4,
          "unrelated synthetic character pity changed");
      System.out.printf("BOSS_PITY %s items=%d one receipt replay zero%n", mode, first.size());
    } finally {
      NpcClassifier.bindDatabase(null);
    }
  }

  private static void seedOwnedBossPity(Database db, String mode) throws Exception {
    PhaseBSdbDropRegression.exec(db, "ALTER TABLE game_character ADD COLUMN class_id INTEGER DEFAULT 1",
        "ALTER TABLE ItemInfo ADD COLUMN src_file TEXT",
        "ALTER TABLE ItemInfo ADD COLUMN StatusCondition_key TEXT",
        "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_EquipCategory TEXT",
        "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_LimitLevel TEXT",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT)",
        "CREATE TABLE class_equip_category(class_type INTEGER,category TEXT)",
        "INSERT INTO class_equip_category VALUES(1,'EQUIP')",
        "CREATE TABLE solo_loot_pity(character_id INTEGER PRIMARY KEY,misses INTEGER NOT NULL)",
        "INSERT INTO solo_loot_pity VALUES(2,4)",
        "INSERT INTO Npc(Id,RaceId,Ignorable,AiScript,HpGaugeLine) "
            + "VALUES('OwnedBoss','Goblin','false','AI_Normal','1')");
    if (mode.equals("pity-update")) {
      PhaseBSdbDropRegression.exec(db, "INSERT INTO solo_loot_pity VALUES(1,5)");
    }
    String xml = "<item><Rank value='BOSS'/><ClassType value='WARRIOR'/><Level value='10'/>"
        + "<DropItemWhenDie value='true'/><ItemDropInfo><DropByType value='BY_NPC_ITEM_LIST'/>"
        + "<ItemDropCount value='1'/><DropNothingProbability value='0'/><Items>"
        + "<item><Id value='TestGem'/><Probability value='100'/></item></Items></ItemDropInfo></item>";
    try (var connection = db.open()) {
      for (String table : List.of("monster_loot_npc_definition", "monster_loot_npc")) {
        try (var insert = connection.prepareStatement("INSERT INTO " + table + " VALUES(?,?)")) {
          insert.setString(1, "OwnedBoss");
          insert.setString(2, xml);
          insert.executeUpdate();
        }
      }
    }
  }

  static void verifyIgnoredGroundWrite(Path tempDir, String mode) throws Exception {
    try (var db = new Database(tempDir.resolve("monster_drops.db").toString())) {
      NpcClassifier.bindDatabase(db);
      var drops = new MonsterLootDao(db, new Random(13));
      String target = switch (mode) {
        case "receipt-ignore" -> "BEFORE INSERT ON monster_loot_death WHEN NEW.run_id='run-retry'"
            + " BEGIN SELECT RAISE(IGNORE); END";
        case "receipt-deleted" -> "AFTER INSERT ON monster_loot_death WHEN NEW.run_id='run-retry'"
            + " BEGIN DELETE FROM monster_loot_death WHERE rowid=NEW.rowid; END";
        case "ground-ignore" -> "BEFORE INSERT ON monster_ground_loot WHEN NEW.run_id='run-retry'"
            + " BEGIN SELECT RAISE(IGNORE); END";
        case "ground-deleted" -> "AFTER INSERT ON monster_ground_loot WHEN NEW.run_id='run-retry'"
            + " BEGIN DELETE FROM monster_ground_loot WHERE id=NEW.id; END";
        default -> throw new IllegalArgumentException(mode);
      };
      PhaseBSdbDropRegression.exec(db, "CREATE TRIGGER owned_ignored_ground " + target);
      try {
        drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "Npc_0", 0f, 0f, 0f);
        throw new AssertionError("False successful ground loot receipt or item");
      } catch (IllegalStateException failure) {
        PhaseBSdbDropRegression.check(
            failure.getCause() != null && failure.getCause().getMessage().contains("was not persisted"),
            "wrong primary ground persistence error: " + failure);
      }
      PhaseBSdbDropRegression.check(
          PhaseBSdbDropRegression.receiptCount(db) == 0 && drops.ground(1, "run-retry", "sec1").isEmpty(),
          "partial defeat or ground item survived");
      PhaseBSdbDropRegression.exec(db, "DROP TRIGGER owned_ignored_ground");
      var first = drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "Npc_0", 0f, 0f, 0f);
      PhaseBSdbDropRegression.check(
          !first.isEmpty() && PhaseBSdbDropRegression.receiptCount(db) == 1, "normal defeat retry failed");
      PhaseBSdbDropRegression.check(
          drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "Npc_0", 0f, 0f, 0f).isEmpty(),
          "ordinary defeat replay duplicated items");
      PhaseBSdbDropRegression.check(
          drops.ground(1, "run-retry", "sec1").size() == first.size(), "ground count changed after replay");
      System.out.printf("GROUND_WRITE %s items=%d one receipt replay zero%n", mode, first.size());
    } finally {
      NpcClassifier.bindDatabase(null);
    }
  }

}
