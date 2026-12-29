// 【模块职责】用四种普通礼包分别核对概率、选择、锁定与钥匙消耗规则。
// 【上游入口与下游输出】PhaseDProgressionRegression 在独立临时 SQLite 库运行。
// 【线程模型与不变量】复用同一测试角色；初始物品、奖励、钥匙和落盘数量不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持这些合成规则及每项原有断言，不把它们算作线上掉落。
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;

final class ProgressionGiftBoxesRegression {
  private ProgressionGiftBoxesRegression() {}

  private static void seedDefinitions(Database db) throws Exception {
    PhaseDProgressionRegression.exec(db, "INSERT INTO ItemInfo VALUES"
        + "(20,'Box_Prob','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(21,'Box_Select','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(22,'Box_Lock','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(23,'Box_Keyed','CONSUME_TAB',10,0,'HIGH',0.0,'','1','OPEN_ITEMPACKAGE','0','0',''),"
        + "(24,'Key_Box','CONSUME_TAB',10,0,'LOW',0.0,'','1','','0','0','')");
    String openXml = "<item><UsableInfo><UseEffect type=\"wstring\" value=\"OPEN_ITEMPACKAGE\"/>"
        + "<CooldownCategory type=\"wstring\" value=\"NONE\"/>"
        + "<CanUseInVillage type=\"bool\" value=\"true\"/>"
        + "<Params type=\"associative_array\"><item type=\"pair\">"
        + "<key type=\"wstring\" value=\"ItemPackageId\"/>"
        + "<value type=\"wstring\" value=\"%s\"/></item></Params></UsableInfo></item>";
    PhaseDProgressionRegression.exec(db, "INSERT INTO consumable_item_definition VALUES('Box_Prob','" + String.format(openXml, "Box_Prob") + "'),"
        + "('Box_Select','" + String.format(openXml, "Box_Select") + "'),"
        + "('Box_Lock','" + String.format(openXml, "Box_Lock") + "'),"
        + "('Box_Keyed','" + String.format(openXml, "Box_Keyed") + "')");
  }

  private static void seedPackageRules(Database db) throws Exception {
    PhaseDProgressionRegression.exec(db, "INSERT INTO consumable_package_definition VALUES"
        + "('Box_Prob','<item type=\"Apple::Sdb::ItemPackageInfo\">"
        + "<ItemPackageType type=\"wstring\" value=\"FIREWORK\"/>"
        + "<ItemPackageOpenType type=\"wstring\" value=\"EQUIPMENT\"/><PackageLists type=\"array\">"
        + "<item><RequireItemIds type=\"array\"/><ContainedItems type=\"array\">"
        + "<item><InfoType type=\"wstring\" value=\"Class\"/><Probability type=\"double\" value=\"0\"/>"
        + "<IsJackPot type=\"bool\" value=\"true\"/><ItemIdForClass type=\"array\">"
        + "<item><ClassList type=\"array\"><item type=\"wstring\" value=\"warrior\"/></ClassList>"
        + "<ItemList type=\"array\"><item>"
        + "<Id type=\"wstring\" value=\"Event_Bind_EnhanceStone\"/>"
        + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
        + "</ItemIdForClass></item></ContainedItems></item></PackageLists></item>'),"
        + "('Box_Select','<item type=\"Apple::Sdb::ItemPackageInfo\">"
        + "<ItemPackageType type=\"wstring\" value=\"SELECTION\"/>"
        + "<PackageLists type=\"array\"><item><RequireItemIds type=\"array\"/>"
        + "<SelectionCount type=\"int\" value=\"1\"/>"
        + "<ContainedItems type=\"array\"><item>"
        + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
        + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"Material_Ore\"/>"
        + "<Count type=\"int\" value=\"2\"/></item></ItemList></item>"
        + "</ContainedItems></item></PackageLists></item>'),"
        + "('Box_Lock','<item type=\"Apple::Sdb::ItemPackageInfo\"><PackageLists type=\"array\">"
        + "<item><RequireItemIds type=\"array\"/>"
        + "<RemainLockExpirationRange type=\"int2\" value=\"(1, 2)\"/>"
        + "<ContainedItems type=\"array\"/></item></PackageLists></item>'),"
        + "('Box_Keyed','<item type=\"Apple::Sdb::ItemPackageInfo\"><PackageLists type=\"array\">"
        + "<item><RequireItemIds type=\"array\"><item type=\"wstring\" value=\"Key_Box\"/>"
        + "</RequireItemIds>"
        + "<RequiredGold type=\"int\" value=\"100\"/><LevelRange type=\"int2\" value=\"(1, 60)\"/>"
        + "<ContainedItems type=\"array\"><item>"
        + "<InfoType type=\"wstring\" value=\"DEFAULT\"/><Probability type=\"double\" value=\"1\"/>"
        + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"Material_Ore\"/>"
        + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
        + "</ContainedItems></item></PackageLists></item>')");
  }

  private static void seedInventory(Database db) throws Exception {
    PhaseDProgressionRegression.exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES"
        + "(20,1,10,10,6001,0,'Box_Prob',20,'HIGH',0,1,0,1),(21,1,11,11,6002,0,'Box_Select',21,'HIGH',0,1,0,1),"
        + "(22,1,12,12,6003,0,'Box_Lock',22,'HIGH',0,1,0,1),(23,1,13,13,6004,0,'Box_Keyed',23,'HIGH',0,1,0,1),"
        + "(24,1,14,14,6005,0,'Key_Box',24,'LOW',0,1,0,1)");
  }

  static void verify(Database db) throws Exception {
    seedDefinitions(db);
    seedPackageRules(db);
    seedInventory(db);
    ConsumableUseDao dao = new ConsumableUseDao(db);
    var probRes = dao.use(1, 1, 10, false, false);
    PhaseDProgressionRegression.check(probRes.ok(),
        "FIREWORK/EQUIPMENT/Class/0-weight/IsJackPot box opens: " + probRes.code()
        + " | " + probRes.detail() + " | " + probRes.selectionIssue());
    PhaseDProgressionRegression.check(dao.open(1, 1, 11, false, false, "Box_Select", 1,
        Map.of("Material_Ore", 2)).ok(),
        "selection box opens");
    var lockRes = dao.use(1, 1, 12, false, false);
    PhaseDProgressionRegression.check("UNSUPPORTED_PACKAGE".equals(lockRes.code()) && !lockRes.ok(),
        "lock modifier returns status, no UOE");
    PhaseDProgressionRegression.check(dao.use(1, 1, 13, false, false).ok()
        && PhaseDProgressionRegression.queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=24") == 0,
        "keyed+gold+levelRange box consumes key and opens");
    System.out.println("PASS complex/probability/selectable/keyed gift boxes (0 UOE)");
  }
}
