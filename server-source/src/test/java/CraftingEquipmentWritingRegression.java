// 【模块职责】回归制作装备的初始强化写入失败和实际回读。
// 【上游入口与下游输出】PhaseDProgressionRegression 的隔离工位调用。
// 【线程模型与不变量】独立测试库；失败时材料、金币与物品实例必须同时回滚。
// 【安全修改指南】保留已存在的配方和普通非装备产物回归。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.economy.CraftingService;

final class CraftingEquipmentWritingRegression {
  private CraftingEquipmentWritingRegression() {}

  static void check(Path tempDir) throws Exception {
    Path source = tempDir.resolve("res/Common/Database");
    String recipe = Files.readString(source.resolve("ShopTest.xml"))
        .replace("OutputItemId value=\"Event_Bind_EnhanceStone\"", "OutputItemId value=\"Sword_Test\"")
        .replace("OutputItemStackCount value=\"2\"", "OutputItemStackCount value=\"1\"");
    Path own = tempDir.resolve("craft-initial-level");
    for (String effect : new String[] {"IGNORE", "REWRITE"}) {
      verify(own.resolve(effect), source, recipe, effect);
    }
  }

  private static void verify(Path own, Path source, String recipe, String effect) throws Exception {
    Path resources = own.resolve("resources"), root = resources.resolve("Common/Database");
    Files.createDirectories(root);
    Files.copy(source.resolve("GeneralInfo_CN.xml"), root.resolve("GeneralInfo_CN.xml"));
    Files.copy(source.resolve("ShopInfoList.xml"), root.resolve("ShopInfoList.xml"));
    Files.writeString(root.resolve("ShopTest.xml"), recipe);
    Path path = own.resolve("ordinary.db");
    try (Database db = new Database(path.toString())) {
      PhaseDProgressionRegression.seedBaseSchema(db);
      PhaseDProgressionRegression.seedItemsAndInventory(db);
      execute(db, "CREATE TABLE FixedNpcInfo(Id TEXT, Shop_table TEXT, Shop_row_id INT)");
      execute(db, "CREATE TABLE ShopInfo(row_id INT, Id TEXT, IsCanonical INT)");
      execute(db, "INSERT INTO FixedNpcInfo VALUES('NPC_Smith','ShopInfo',1)");
      execute(db, "INSERT INTO ShopInfo VALUES(1,'SHOP_TEST',1)");
      execute(db, "UPDATE ItemInfo SET EquipInfo_InitialEnhanceLevel='7' WHERE Id='Sword_Test'");
      CraftingService service = new CraftingService(db, resources);
      String before = snapshot(db);
      String body = effect.equals("IGNORE") ? "BEFORE" : "AFTER";
      String action = effect.equals("IGNORE") ? "SELECT RAISE(IGNORE)"
          : "UPDATE character_inventory SET enhance_level=0 WHERE id=NEW.id";
      execute(db, "CREATE TRIGGER craft_write_fault " + body + " UPDATE OF enhance_level"
          + " ON character_inventory WHEN NEW.item_id='Sword_Test' AND NEW.enhance_level=7"
          + " BEGIN " + action + "; END");
      boolean rejected = false;
      try {
        service.craft(1, "NPC_Smith", 1, 1, 0);
      } catch (SQLException expected) {
        rejected = true;
      }
      PhaseDProgressionRegression.check(rejected && before.equals(snapshot(db)),
          "craft initial level " + effect + " must roll back fee, material and new equipment");
      execute(db, "DROP TRIGGER craft_write_fault");
      var actual = service.craft(1, "NPC_Smith", 1, 1, 0);
      PhaseDProgressionRegression.check(actual.fee() == 500 && actual.wallet() == 49500
          && query(db, "SELECT count(*) FROM character_inventory WHERE item_id='Sword_Test'") == 2
          && query(db, "SELECT count(*) FROM character_inventory WHERE item_id='Sword_Test' AND enhance_level=7") == 1
          && query(db, "SELECT stack_count FROM character_inventory WHERE item_id='Material_Ore'") == 3,
          "normal retry creates one exact +7 item and charges once");
    }
    try (Database reopened = new Database(path.toString())) {
      PhaseDProgressionRegression.check(query(reopened, "SELECT count(*) FROM character_inventory WHERE item_id='Sword_Test' AND enhance_level=7") == 1
          && query(reopened, "SELECT gold FROM game_character WHERE id=1") == 49500, "craft persisted after reopen");
    }
    System.out.println("PASS craft receipt " + effect + " rollback, one retry, persisted +7");
  }

  private static void execute(Database db, String sql) throws Exception {
    PhaseDProgressionRegression.exec(db, sql);
  }

  private static long query(Database db, String sql) throws Exception {
    return PhaseDProgressionRegression.queryLong(db, sql);
  }

  private static String snapshot(Database db) throws SQLException {
    try (var conn = db.open();
         var stmt = conn.createStatement();
         var rows = stmt.executeQuery("SELECT id, character_id, item_serial, item_serial_hi, item_id,"
             + " slot_index, stack_count, enhance_level, (SELECT gold FROM game_character WHERE id=1)"
             + " FROM character_inventory ORDER BY id")) {
      var text = new StringBuilder();
      while (rows.next()) {
        for (int col = 1; col <= 9; col++) {
          text.append(rows.getString(col)).append('|');
        }
        text.append('\n');
      }
      return text.toString();
    }
  }
}
