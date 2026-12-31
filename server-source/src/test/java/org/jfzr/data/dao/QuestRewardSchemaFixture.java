package org.jfzr.data.dao;

import java.sql.SQLException;
import java.sql.Statement;

/** SQLite catalog for the existing quest accept, rollback and selectable-reward suites. */
final class QuestRewardSchemaFixture {
  private QuestRewardSchemaFixture() {}

  static void create(Statement sql, boolean includeStageLicense) throws SQLException {
    createCatalogAndInventory(sql);
    createQuestLedger(sql);
    if (includeStageLicense) {
      createStageLicense(sql);
    }
    createProgression(sql);
  }

  private static void createCatalogAndInventory(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
        + "EquipCategories TEXT)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, "
        + "EquipInfo_MaxDurability REAL, EquipInfo_EquipCategory TEXT)");
    sql.execute("CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    sql.execute("CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)");
    sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, "
        + "scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT NOT NULL, evidence TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
        + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
        + "tab INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
        + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
  }

  private static void createQuestLedger(Statement sql) throws SQLException {
    sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT DEFAULT ''");
    sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT DEFAULT ''");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, "
        + "category TEXT, level INTEGER, definition_xml TEXT, source TEXT DEFAULT 'test')");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_reward_by_level(level INTEGER PRIMARY KEY, "
        + "exp INTEGER, gold INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_reward_event(character_id INTEGER, "
        + "quest_id TEXT, event TEXT, cycle TEXT, selected_item TEXT DEFAULT '', "
        + "PRIMARY KEY(character_id, quest_id, event, cycle))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_counter(character_id INTEGER, "
        + "quest_id TEXT, kind TEXT, target TEXT, required_count INTEGER, remaining_count INTEGER)");
  }

  private static void createStageLicense(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER NOT NULL,"
        + "stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,oid INTEGER NOT NULL,"
        + "license_type INTEGER NOT NULL DEFAULT 0,source TEXT NOT NULL,"
        + "granted_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
        + "PRIMARY KEY(character_id,stage_id,difficulty),UNIQUE(oid))");
  }

  private static void createProgression(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, "
        + "required_exp INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, "
        + "skill_points INTEGER, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER, event_key TEXT, "
        + "amount INTEGER, source TEXT, old_level INTEGER, new_level INTEGER, old_exp INTEGER, "
        + "new_exp INTEGER, old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier INTEGER, "
        + "PRIMARY KEY(character_id, event_key))");
    sql.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, "
        + "CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
    sql.execute("CREATE TABLE Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
        + "SkillType TEXT, SkillDetailInfo_SpToLearn TEXT, SkillDetailInfo_MinLevelToLearn INTEGER, "
        + "SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, "
        + "SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER)");
  }
}
